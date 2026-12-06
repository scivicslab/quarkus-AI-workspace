package com.scivicslab.aiworkspace.backend.jvm;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.scivicslab.aiworkspace.config.AiWorkspaceConfig;
import com.scivicslab.aiworkspace.model.SessionState;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;

/**
 * {@code stop} signals the process inside the actor and returns; the operating system's notice that the process has
 * exited is told to the actor as a message. So the actor keeps answering while a process is slow to leave, and
 * the state becomes STOPPED only once the process is gone. Real processes ({@code sleep}) are started by the
 * test and adopted; the test JVM itself is never adopted, since stopping it would stop the test.
 */
class ProcessSupervisorStopTest {

    private final ActorSystem system = new ActorSystem("process-supervisor-stop-test");
    private Process child;

    private final List<ActorRef<ProcessSupervisor>> supervisors = new ArrayList<>();

    /**
     * Every instance ends before the system is terminated: the clock must have no tick left for an actor about to be
     * closed, because a tick sent to a closed actor is never answered.
     */
    @AfterEach
    void tearDown() throws Exception {
        if (child != null) {
            child.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
            child.destroyForcibly();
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

    /** Ends the instance and answers when it has recorded that its process is gone. */
    private static void stopAndWait(ActorRef<ProcessSupervisor> sup) throws Exception {
        JvmBackend.stoppedFuture(sup).get(15, TimeUnit.SECONDS);
    }

    private static AiWorkspaceConfig.ToolDefinition tool() {
        return new AiWorkspaceConfig.ToolDefinition("stop-test-tool", "x.jar", 28010, false, false, false,
                List.of(), List.of(), List.of(), null);
    }

    private ActorRef<ProcessSupervisor> adoptedChild(String shellCommand) throws IOException, InterruptedException {
        child = new ProcessBuilder("sh", "-c", "echo ready; " + shellCommand).redirectErrorStream(true).start();
        // The shell's first byte says it is running its command (its trap is installed); reading it is the wait.
        assertThat(child.getInputStream().read()).isGreaterThan(0);
        return track(system.actorOf("supervisor", ProcessSupervisor.adopt(tool(), 28999, child.pid())));
    }

    @Test
    void aStopSentByTellEndsWithTheProcessGoneAndTheStateStopped() throws Exception {
        ActorRef<ProcessSupervisor> sup = adoptedChild("exec sleep 30");
        assertThat(sup.ask(ProcessSupervisor::getState).join()).isEqualTo(SessionState.READY);

        assertThat(JvmBackend.stoppedFuture(sup).get(10, TimeUnit.SECONDS)).isEqualTo(SessionState.STOPPED);

        assertThat(sup.ask(ProcessSupervisor::getState).join()).isEqualTo(SessionState.STOPPED);
        assertThat(child.onExit().get(5, TimeUnit.SECONDS).isAlive()).as("the process exited").isFalse();
    }

    @Test
    void aStopSentByAskReturnsAtOnceAndTheActorAnswersWhileTheProcessIsSlowToLeave() throws Exception {
        ActorRef<ProcessSupervisor> sup = adoptedChild("trap '' TERM; exec sleep 30");

        java.util.concurrent.CompletableFuture<SessionState> stopped = new java.util.concurrent.CompletableFuture<>();
        long begun = System.nanoTime();
        sup.ask(s -> { s.whenState(RestartRun::isFinished, stopped::complete); s.stop(sup); return null; }).join();
        SessionState during = sup.ask(ProcessSupervisor::getState).join();
        long tookMs = (System.nanoTime() - begun) / 1_000_000;

        assertThat(tookMs).as("stop does not wait for the process inside the actor").isLessThan(2_000);
        assertThat(during).as("not stopped while the process still runs").isEqualTo(SessionState.READY);
        assertThat(child.isAlive()).isTrue();

        // It ignores the polite signal: after the wait it is forced, and only then is the instance STOPPED.
        assertThat(stopped.get(15, TimeUnit.SECONDS)).isEqualTo(SessionState.STOPPED);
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
        finished.onExit().get(5, TimeUnit.SECONDS);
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

        ActorRef<ProcessSupervisor> sup = track(system.actorOf("orphaned-port",
                ProcessSupervisor.adopt(tool(), port, finished.pid())));
        assertThat(sup.ask(ProcessSupervisor::getState).join()).isEqualTo(SessionState.READY);

        assertThat(JvmBackend.stoppedFuture(sup).get(10, TimeUnit.SECONDS)).isEqualTo(SessionState.STOPPED);

        assertThat(child.onExit().get(10, TimeUnit.SECONDS).isAlive())
                .as("the process that held the port was ended by the stop").isFalse();
    }

    @Test
    void aStopOfAnInstanceWithNoProcessIsStoppedByTheTimeTheNextMessageIsAnswered() {
        ActorRef<ProcessSupervisor> sup = track(system.actorOf("never-started",
                new ProcessSupervisor(tool(), 28998, Map.of())));
        sup.tell(s -> s.stop(sup));
        assertThat(sup.ask(ProcessSupervisor::getState).join()).isEqualTo(SessionState.STOPPED);
    }

    @Test
    void theTellOfTheResultToAnActorClosedMeanwhileDoesNotFail() throws Exception {
        ActorRef<ProcessSupervisor> sup = adoptedChild("exec sleep 30");
        sup.tell(s -> s.stop(sup)).join();
        supervisors.remove(sup); // a closed actor answers nothing, so tearDown must not wait on it
        sup.close(); // the way a dropped instance goes: the late "stopped" has nowhere to go and is dropped quietly
        assertThat(child.onExit().get(10, TimeUnit.SECONDS).isAlive()).isFalse();
    }

    @Test
    void theAccessUrlTheControllerAnsweredWithIsKeptByTheActor() {
        ActorRef<ProcessSupervisor> sup = track(system.actorOf("registered",
                new ProcessSupervisor(tool(), 28997, Map.of())));
        sup.tell(s -> s.k8sPupsRegistered("/session/abc-stop-test-tool-28997/"));
        assertThat(sup.ask(ProcessSupervisor::getCachedAccessUrl).join()).isEqualTo("/session/abc-stop-test-tool-28997/");
        sup.tell(s -> s.k8sPupsRegistered(null)); // an answer without a URL keeps the one it has
        assertThat(sup.ask(ProcessSupervisor::getCachedAccessUrl).join()).isEqualTo("/session/abc-stop-test-tool-28997/");
    }
}
