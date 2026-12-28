package com.scivicslab.aiworkspace.backend.jvm;

import com.scivicslab.aiworkspace.spi.ServiceException;
import com.scivicslab.aiworkspace.config.AiWorkspaceConfig;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link JvmBackend} port selection in range mode: reserved fixed ports
 * (28001-28009), reuse of a running reserved instance, fall-forward to the dynamic pool
 * (28010+), and explicit ports, which are used as asked or refused. The OS port probe is stubbed via {@code isPortFree}
 * so decisions are deterministic without touching the network.
 */
class JvmBackendPortTest {

    /** Backend whose port-availability probe is driven by an explicit occupied-set. */
    static class TestBackend extends JvmBackend {
        final Set<Integer> occupied = new HashSet<>();
        @Override
        boolean isPortFree(int port) { return !occupied.contains(port); }
        @Override
        long pidOn(int port) { return occupied.contains(port) ? 4242L : -1; }
    }

    private TestBackend backend;
    private ActorSystem actorSystem;

    @BeforeEach
    void setUp() {
        System.setProperty("ai-workspace.port-range", "28000-28099");
        backend = new TestBackend();
        // Which instances exist lives in an actor now, and the producer normally creates it. This
        // test builds the backend directly, so it supplies one (ActorBasedState_260907_oo01).
        actorSystem = new ActorSystem("jvm-backend-test");
        backend.instances = new InstanceTree(actorSystem);
        // config.jvm()==null makes initialize() set the range then return before the port scan.
        backend.initialize(AiWorkspaceConfig.defaultConfig());
    }

    @AfterEach
    void tearDown() {
        System.clearProperty("ai-workspace.port-range");
        if (actorSystem != null) actorSystem.terminate();
    }

    private static AiWorkspaceConfig.ToolDefinition tool(String name, int port, boolean fixedPort) {
        return new AiWorkspaceConfig.ToolDefinition(
            name, name + ".jar", port, false, fixedPort, false,
            List.of(), List.of(), List.of(), null);
    }

    @Test
    @DisplayName("reserved tool uses its reserved port when free")
    void fixedPort_free_usesReservedPort() throws Exception {
        int port = backend.choosePort(tool("html-saurus", 28001, true), Map.of());
        assertEquals(28001, port);
    }

    @Test
    @DisplayName("reserved tool falls forward to the pool (28010+) when its reserved port is taken")
    void fixedPort_taken_fallsForwardToPool() throws Exception {
        backend.occupied.add(28001);
        int port = backend.choosePort(tool("html-saurus", 28001, true), Map.of());
        assertEquals(28010, port); // first free pool port
    }

    @Test
    @DisplayName("reserved tool falls forward when an instance holds its port before it listens")
    void fixedPort_heldByInstance_fallsForwardToPool() throws Exception {
        AiWorkspaceConfig.ToolDefinition def = tool("html-saurus", 28001, true);
        backend.instances.add(ProcessSupervisor.adopt(def, 28001, 12345L));
        // Nothing listens on 28001 yet (occupied is empty), but the instance holds it.
        assertEquals(28010, backend.choosePort(def, Map.of()));
    }

    @Test
    @DisplayName("non-fixed tool is placed in the dynamic pool starting at 28010")
    void nonFixed_usesPool() throws Exception {
        int port = backend.choosePort(tool("quarkus-chat-ui", 28100, false), Map.of());
        assertEquals(28010, port);
    }

    @Test
    @DisplayName("pool skips occupied ports")
    void pool_skipsOccupied() throws Exception {
        backend.occupied.add(28010);
        backend.occupied.add(28011);
        int port = backend.choosePort(tool("quarkus-chat-ui", 28100, false), Map.of());
        assertEquals(28012, port);
    }

    @Test
    @DisplayName("explicit free port is honored (additional instance of a reserved tool)")
    void explicitPort_free_isHonored() throws Exception {
        int port = backend.choosePort(tool("html-saurus", 28001, true), Map.of("port", "28050"));
        assertEquals(28050, port);
    }

    @Test
    @DisplayName("explicit taken port is refused, naming the process that holds it")
    void explicitPort_taken_isRefused() {
        backend.occupied.add(28050);
        for (boolean fixedPort : new boolean[]{true, false}) {
            ServiceException e = assertThrows(ServiceException.class,
                () -> backend.choosePort(tool("a-tool", 28001, fixedPort), Map.of("port", "28050")));
            assertTrue(e.getMessage().contains("port 28050 is in use by PID 4242"), e.getMessage());
        }
    }

    @Test
    @DisplayName("explicit port held by an instance that does not listen yet is refused")
    void explicitPort_heldByInstance_isRefused() {
        AiWorkspaceConfig.ToolDefinition def = tool("a-tool", 28001, false);
        backend.instances.add(ProcessSupervisor.adopt(def, 28050, 12345L));
        ServiceException e = assertThrows(ServiceException.class,
            () -> backend.choosePort(def, Map.of("port", "28050")));
        assertTrue(e.getMessage().contains("port 28050 is held by an instance"), e.getMessage());
    }

    @Test
    @DisplayName("a port that is not a port number is refused; a blank one means automatic")
    void explicitPort_invalid_isRefused_blankIsAutomatic() throws Exception {
        AiWorkspaceConfig.ToolDefinition def = tool("a-tool", 28100, false);
        for (String bad : List.of("28o12", "0", "70000")) {
            ServiceException e = assertThrows(ServiceException.class,
                () -> backend.choosePort(def, Map.of("port", bad)));
            assertTrue(e.getMessage().contains("'" + bad + "' is not a port number"), e.getMessage());
        }
        assertEquals(28010, backend.choosePort(def, Map.of("port", " ")));
    }

    @Test
    @DisplayName("liveInstanceOn returns null when no instance is registered")
    void liveInstanceOn_empty_null() {
        assertNull(backend.liveInstanceOn("html-saurus", 28001));
    }

    @Test
    @DisplayName("liveInstanceOn returns the READY instance on the reserved port (reuse basis)")
    void liveInstanceOn_adopted_returnsInstance() {
        AiWorkspaceConfig.ToolDefinition def = tool("html-saurus", 28001, true);
        // No watching threads are started here: this test only asks which instance is on a port.
        backend.instances.add(ProcessSupervisor.adopt(def, 28001, 12345L));

        assertNotNull(backend.liveInstanceOn("html-saurus", 28001));
        assertNull(backend.liveInstanceOn("html-saurus", 28002));
        assertNull(backend.liveInstanceOn("code-raptor", 28001));
    }
}
