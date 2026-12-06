package com.scivicslab.aiworkspace.backend.jvm;

import static org.assertj.core.api.Assertions.assertThat;

import com.scivicslab.aiworkspace.config.AiWorkspaceConfig;
import com.scivicslab.aiworkspace.model.SessionState;
import com.scivicslab.aiworkspace.spi.ServiceException;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A restart of every instance of a tool is carried by messages: each instance is told to stop and tells the run when it
 * has, the port is looked at by a message the clock repeats, the new instance tells the run when it is ready, and the
 * limit on each wait is a message too. Nothing in the run sleeps, so these tests only wait for the run's one answer.
 */
class RestartRunTest {

    private final ActorSystem system = new ActorSystem("restart-run-test");
    private final List<Process> children = new ArrayList<>();

    private final List<ActorRef<ProcessSupervisor>> supervisors = new ArrayList<>();

    /**
     * Ends every process and every instance before the system is terminated: the clock must have no tick left for an
     * actor that is about to be closed, because a tick sent to a closed actor is never answered.
     */
    @AfterEach
    void tearDown() throws Exception {
        for (Process p : children) {
            p.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        }
        for (ActorRef<ProcessSupervisor> s : supervisors) {
            JvmBackend.stoppedFuture(s).get(10, TimeUnit.SECONDS);
        }
        system.terminate();
    }

    private ActorRef<ProcessSupervisor> track(ActorRef<ProcessSupervisor> ref) {
        supervisors.add(ref);
        return ref;
    }

    private static AiWorkspaceConfig.ToolDefinition tool() {
        return new AiWorkspaceConfig.ToolDefinition("restart-test-tool", "x.jar", 28010, false, false, false,
                List.of(), List.of(), List.of(), null);
    }

    /** An instance whose process is {@code sleep 60}, adopted as a running one. */
    private ActorRef<ProcessSupervisor> running(String name, int port) throws IOException {
        Process p = new ProcessBuilder("sleep", "60").start();
        children.add(p);
        ActorRef<ProcessSupervisor> ref = track(system.actorOf(name, ProcessSupervisor.adopt(tool(), port, p.pid())));
        ref.tell(s -> s.watchAdopted(ref)).join();
        return ref;
    }

    private JvmBackend.Running instance(String name, int port) throws IOException {
        return new JvmBackend.Running(running(name, port), port, Map.of("memo", "m" + port));
    }

    /** A backend whose ports are free when told so, and whose new instances are the given ones in turn. */
    private static final class Stub implements RestartRun.Steps {
        final List<String> started = new ArrayList<>();
        final List<ActorRef<ProcessSupervisor>> next;
        boolean portFree = true;

        Stub(List<ActorRef<ProcessSupervisor>> next) { this.next = new ArrayList<>(next); }

        @Override public boolean isPortFree(int port) { return portFree; }

        @Override public ActorRef<ProcessSupervisor> startInstance(String tool, Map<String, String> params) {
            started.add(params.get("port") + ":" + params.get("memo"));
            return next.remove(0);
        }
    }

    private CompletableFuture<Optional<String>> start(Stub stub, List<JvmBackend.Running> running, List<String> lines,
                                                      long portMs, long readyMs) {
        CompletableFuture<Optional<String>> end = new CompletableFuture<>();
        ActorRef<RestartRun> run = system.actorOf("run-" + System.nanoTime(),
                new RestartRun(stub, "restart-test-tool", running, lines::add, end::complete, portMs, readyMs));
        run.tell(r -> r.next(run));
        return end;
    }

    @Test
    void everyInstanceIsStoppedThenStartedAgainInPortOrderAndTheEndIsTold() throws Exception {
        JvmBackend.Running a = instance("old-a", 28011);
        JvmBackend.Running b = instance("old-b", 28012);
        Stub stub = new Stub(List.of(running("new-a", 28011), running("new-b", 28012)));
        List<String> lines = new ArrayList<>();

        Optional<String> failure = start(stub, List.of(a, b), lines, 5_000, 5_000).get(20, TimeUnit.SECONDS);

        assertThat(failure).isEmpty();
        assertThat(stub.started).containsExactly("28011:m28011", "28012:m28012");
        assertThat(lines).containsExactly(
                "[1/2] restart-test-tool:28011 stopping", "[1/2] restart-test-tool:28011 starting", "[1/2] restart-test-tool:28011 ready",
                "[2/2] restart-test-tool:28012 stopping", "[2/2] restart-test-tool:28012 starting", "[2/2] restart-test-tool:28012 ready");
        assertThat(a.ref().ask(ProcessSupervisor::getState).join()).isEqualTo(SessionState.STOPPED);
        assertThat(b.ref().ask(ProcessSupervisor::getState).join()).isEqualTo(SessionState.STOPPED);
    }

    @Test
    void aPortThatIsNeverFreedEndsTheRunWithThatReasonAndStartsNothing() throws Exception {
        JvmBackend.Running a = instance("old-a", 28011);
        Stub stub = new Stub(List.of());
        stub.portFree = false;

        Optional<String> failure = start(stub, List.of(a), new ArrayList<>(), 600, 5_000).get(20, TimeUnit.SECONDS);

        assertThat(failure).hasValueSatisfying(why -> assertThat(why).contains("28011", "port is still in use"));
        assertThat(stub.started).isEmpty();
    }

    @Test
    void anInstanceThatFailsToStartEndsTheRunAndLeavesTheOthersAlone() throws Exception {
        JvmBackend.Running a = instance("old-a", 28011);
        JvmBackend.Running b = instance("old-b", 28012);
        // An instance that was never started: its state is STOPPED, which the run takes as "did not start again".
        ActorRef<ProcessSupervisor> dead = track(system.actorOf("dead", new ProcessSupervisor(tool(), 28011, Map.of())));
        Stub stub = new Stub(List.of(dead));

        Optional<String> failure = start(stub, List.of(a, b), new ArrayList<>(), 5_000, 5_000).get(20, TimeUnit.SECONDS);

        assertThat(failure).hasValueSatisfying(why -> assertThat(why).contains("did not start again"));
        assertThat(b.ref().ask(ProcessSupervisor::getState).join()).isEqualTo(SessionState.READY);
    }

    @Test
    void anInstanceThatIsNeverReadyEndsTheRunWhenItsLimitComes() throws Exception {
        JvmBackend.Running a = instance("old-a", 28011);
        // Starting and never ready: nothing opens its port, so it stays STARTING for longer than the limit.
        ActorRef<ProcessSupervisor> slow = track(system.actorOf("slow", new ProcessSupervisor(tool(), 28011, Map.of())));
        slow.tell(s -> s.start(slow));
        Stub stub = new Stub(List.of(slow));

        Optional<String> failure = start(stub, List.of(a), new ArrayList<>(), 5_000, 700).get(20, TimeUnit.SECONDS);

        assertThat(failure).hasValueSatisfying(why -> assertThat(why).contains("was not ready within"));
    }
}
