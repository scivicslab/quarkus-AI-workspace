package com.scivicslab.aiworkspace.backend.jvm;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.scivicslab.aiworkspace.config.AiWorkspaceConfig;
import com.scivicslab.aiworkspace.model.SessionState;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;

/**
 * {@code stop} signals the process inside the actor and returns; the wait for the process to exit is on a virtual
 * thread, which tells the actor the result. So the actor keeps answering while a process is slow to leave, and
 * the state becomes STOPPED only once the process is gone. Real processes ({@code sleep}) are started by the
 * test and adopted; the test JVM itself is never adopted, since stopping it would stop the test.
 */
class ProcessSupervisorStopTest {

    private final ActorSystem system = new ActorSystem("process-supervisor-stop-test");
    private Process child;

    @AfterEach
    void tearDown() {
        if (child != null) {
            child.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
            child.destroyForcibly();
        }
        system.terminate();
    }

    private static AiWorkspaceConfig.ToolDefinition tool() {
        return new AiWorkspaceConfig.ToolDefinition("stop-test-tool", "x.jar", 28010, false, false, false,
                List.of(), List.of(), List.of(), null);
    }

    private ActorRef<ProcessSupervisor> adoptedChild(String shellCommand) throws IOException, InterruptedException {
        child = new ProcessBuilder("sh", "-c", shellCommand).start();
        Thread.sleep(300); // lets the shell install its trap and exec
        return system.actorOf("supervisor", ProcessSupervisor.adopt(tool(), 28999, child.pid()));
    }

    private static void waitUntil(Supplier<Boolean> done, Duration limit) throws InterruptedException {
        long end = System.nanoTime() + limit.toNanos();
        while (!done.get() && System.nanoTime() < end) Thread.sleep(20);
    }

    @Test
    void aStopSentByTellEndsWithTheProcessGoneAndTheStateStopped() throws Exception {
        ActorRef<ProcessSupervisor> sup = adoptedChild("exec sleep 30");
        assertThat(sup.ask(ProcessSupervisor::getState).join()).isEqualTo(SessionState.READY);

        sup.tell(s -> s.stop(sup));
        waitUntil(() -> sup.ask(ProcessSupervisor::getState).join() == SessionState.STOPPED, Duration.ofSeconds(10));

        assertThat(sup.ask(ProcessSupervisor::getState).join()).isEqualTo(SessionState.STOPPED);
        assertThat(child.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)).as("the process exited").isTrue();
    }

    @Test
    void aStopSentByAskReturnsAtOnceAndTheActorAnswersWhileTheProcessIsSlowToLeave() throws Exception {
        ActorRef<ProcessSupervisor> sup = adoptedChild("trap '' TERM; exec sleep 30");

        long begun = System.nanoTime();
        sup.ask(s -> { s.stop(sup); return null; }).join();
        SessionState during = sup.ask(ProcessSupervisor::getState).join();
        long tookMs = (System.nanoTime() - begun) / 1_000_000;

        assertThat(tookMs).as("stop does not wait for the process inside the actor").isLessThan(2_000);
        assertThat(during).as("not stopped while the process still runs").isEqualTo(SessionState.READY);
        assertThat(child.isAlive()).isTrue();

        // It ignores the polite signal: after the wait it is forced, and only then is the instance STOPPED.
        waitUntil(() -> sup.ask(ProcessSupervisor::getState).join() == SessionState.STOPPED, Duration.ofSeconds(15));
        assertThat(sup.ask(ProcessSupervisor::getState).join()).isEqualTo(SessionState.STOPPED);
        assertThat(child.isAlive()).isFalse();
    }

    /**
     * The incident of 2026-12-06 09:03: the tracked process object was gone while the tool still held its port, so a
     * stop found nothing alive, recorded STOPPED, and the restart that followed timed out on a port still in use.
     * Here the tracked pid belongs to a process that has already exited, and a separate process listens on the port.
     */
    @Test
    void aStopWhoseTrackedProcessIsGoneStillEndsTheProcessHoldingThePort() throws Exception {
        Process finished = new ProcessBuilder("true").start();
        finished.waitFor();
        int port;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        // The class path goes by the environment: a long argument list is not reported by ProcessHandle.Info.
        ProcessBuilder holder = new ProcessBuilder(javaBin,
                "com.scivicslab.aiworkspace.backend.jvm.PortHolder", Integer.toString(port), "x.jar")
                .redirectErrorStream(true);
        holder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        child = holder.start();
        assertThat(child.getInputStream().read()).as("the holder printed its first byte, so it listens").isGreaterThan(0);

        ActorRef<ProcessSupervisor> sup = system.actorOf("orphaned-port",
                ProcessSupervisor.adopt(tool(), port, finished.pid()));
        assertThat(sup.ask(ProcessSupervisor::getState).join()).isEqualTo(SessionState.READY);

        sup.tell(s -> s.stop(sup));
        waitUntil(() -> sup.ask(ProcessSupervisor::getState).join() == SessionState.STOPPED, Duration.ofSeconds(10));

        assertThat(child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
                .as("the process that held the port was ended by the stop").isTrue();
    }

    @Test
    void aStopOfAnInstanceWithNoProcessIsStoppedByTheTimeTheNextMessageIsAnswered() {
        ActorRef<ProcessSupervisor> sup = system.actorOf("never-started",
                new ProcessSupervisor(tool(), 28998, Map.of()));
        sup.tell(s -> s.stop(sup));
        assertThat(sup.ask(ProcessSupervisor::getState).join()).isEqualTo(SessionState.STOPPED);
    }

    @Test
    void theTellOfTheResultToAnActorClosedMeanwhileDoesNotFail() throws Exception {
        ActorRef<ProcessSupervisor> sup = adoptedChild("exec sleep 30");
        sup.tell(s -> s.stop(sup)).join();
        sup.close(); // the way a dropped instance goes: the late "stopped" has nowhere to go and is dropped quietly
        assertThat(child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void theAccessUrlTheControllerAnsweredWithIsKeptByTheActor() {
        ActorRef<ProcessSupervisor> sup = system.actorOf("registered",
                new ProcessSupervisor(tool(), 28997, Map.of()));
        sup.tell(s -> s.k8sPupsRegistered("/session/abc-stop-test-tool-28997/"));
        assertThat(sup.ask(ProcessSupervisor::getCachedAccessUrl).join()).isEqualTo("/session/abc-stop-test-tool-28997/");
        sup.tell(s -> s.k8sPupsRegistered(null)); // an answer without a URL keeps the one it has
        assertThat(sup.ask(ProcessSupervisor::getCachedAccessUrl).join()).isEqualTo("/session/abc-stop-test-tool-28997/");
    }
}
