package com.scivicslab.aiworkspace.restart;

import static org.assertj.core.api.Assertions.assertThat;

import com.scivicslab.aiworkspace.build.BuildJobActor;
import com.scivicslab.aiworkspace.spi.ServiceBackend;
import com.scivicslab.aiworkspace.spi.ServiceException;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * "Restart all" leaves a trace in the log when it fails, and the tool is released from the guard however the run ends
 * (a tool left marked as restarting refuses every later request for it).
 */
class RestartAllServiceTest {

    /** An Error, not an Exception: the run releases the tool and then lets it go on to the thread's handler. */
    private static final class Fatal extends Error {
        Fatal() { super("fatal"); }
    }

    private final ActorSystem system = new ActorSystem("restart-all-test");
    private final ActorRef<RestartGuard> guard = system.actorOf("restart-guard", new RestartGuard());
    private final Logger log = Logger.getLogger(RestartAllService.class.getName());
    /** Warnings and worse: what a failure leaves. */
    private final List<LogRecord> records = new CopyOnWriteArrayList<>();
    /** Lines below warning: the start and the end of every restart. */
    private final List<LogRecord> infos = new CopyOnWriteArrayList<>();
    private final Handler handler = new Handler() {
        @Override public void publish(LogRecord r) {
            (r.getLevel().intValue() >= Level.WARNING.intValue() ? records : infos).add(r);
        }
        @Override public void flush() { }
        @Override public void close() { }
    };

    @BeforeEach
    void listen() {
        log.addHandler(handler);
    }

    @AfterEach
    void tearDown() {
        log.removeHandler(handler);
        system.terminate();
    }

    private interface Restart {
        /** Returns the reason the restart ended with, or null when it succeeded; may throw as the lookup before it can. */
        String run(java.util.function.Consumer<String> progress) throws Exception;
    }

    private static ServiceBackend backend(Restart restart) {
        return (ServiceBackend) Proxy.newProxyInstance(ServiceBackend.class.getClassLoader(), new Class<?>[] {ServiceBackend.class},
                (proxy, method, args) -> {
                    if (!method.getName().equals("restartAll")) throw new UnsupportedOperationException(method.getName());
                    @SuppressWarnings("unchecked")
                    java.util.function.Consumer<String> progress = (java.util.function.Consumer<String>) args[1];
                    @SuppressWarnings("unchecked")
                    java.util.function.Consumer<java.util.Optional<String>> done =
                            (java.util.function.Consumer<java.util.Optional<String>>) args[2];
                    done.accept(java.util.Optional.ofNullable(restart.run(progress)));
                    return null;
                });
    }

    /** Marks the tool as restarting, as {@code start} does, and runs on this thread. */
    private ActorRef<BuildJobActor> run(String tool, Restart restart) {
        assertThat(guard.ask(g -> g.begin(tool)).join()).isTrue();
        ActorRef<BuildJobActor> job = system.actorOf("job-" + tool, new BuildJobActor("job-1", tool));
        try {
            RestartAllService.run(job, tool, backend(restart), guard);
        } catch (Fatal expected) {
            // the Error reaches the thread's handler in the application
        }
        return job;
    }

    private boolean reopened(String tool) {
        return guard.ask(g -> g.begin(tool)).join();
    }

    @Test
    @DisplayName("a failed restart is logged with its tool, its job and its reason, and the job says the same")
    void aFailureIsLogged() {
        ActorRef<BuildJobActor> job = run("html-saurus", p -> { throw new ServiceException("port 28001 did not come back"); });

        assertThat(records).hasSize(1);
        LogRecord r = records.get(0);
        assertThat(r.getLevel()).isEqualTo(Level.WARNING);
        assertThat(r.getMessage()).contains("html-saurus", "job-1", "port 28001 did not come back");
        assertThat(r.getThrown()).isInstanceOf(ServiceException.class);
        assertThat(job.ask(BuildJobActor::state).join()).isEqualTo(BuildJobActor.State.FAILED);
        assertThat(job.ask(BuildJobActor::error).join()).isEqualTo("port 28001 did not come back");
    }

    @Test
    @DisplayName("an exception without a message is logged by its type")
    void aFailureWithoutAMessageIsLoggedByItsType() {
        run("html-saurus", p -> { throw new IllegalStateException(); });
        assertThat(records).hasSize(1);
        assertThat(records.get(0).getMessage()).contains("IllegalStateException");
    }

    @Test
    @DisplayName("a restart that succeeds logs no warning")
    void successLogsNothing() {
        ActorRef<BuildJobActor> job = run("html-saurus", p -> { p.accept("restarted 28001"); return null; });
        assertThat(records).isEmpty();
        assertThat(job.ask(BuildJobActor::state).join()).isEqualTo(BuildJobActor.State.SUCCESS);
    }

    @Test
    @DisplayName("a restart logs its start and its end with its tool and its job")
    void startAndEndAreLogged() {
        run("html-saurus", p -> null);
        assertThat(infos).extracting(LogRecord::getMessage).containsExactly(
                "Restart of html-saurus started (job job-1)",
                "Restart of html-saurus done (job job-1)");
    }

    @Test
    @DisplayName("a failed restart logs its start, but no end line")
    void aFailureLogsItsStartOnly() {
        run("html-saurus", p -> { throw new ServiceException("boom"); });
        assertThat(infos).extracting(LogRecord::getMessage).containsExactly(
                "Restart of html-saurus started (job job-1)");
    }

    @Test
    @DisplayName("the tool is released after a success")
    void releasedAfterSuccess() {
        run("html-saurus", p -> null);
        assertThat(reopened("html-saurus")).isTrue();
    }

    @Test
    @DisplayName("the tool is released after a checked failure")
    void releasedAfterAServiceException() {
        run("html-saurus", p -> { throw new ServiceException("boom"); });
        assertThat(reopened("html-saurus")).isTrue();
    }

    @Test
    @DisplayName("the tool is released after an unchecked exception")
    void releasedAfterARuntimeException() {
        run("html-saurus", p -> { throw new IllegalStateException("boom"); });
        assertThat(reopened("html-saurus")).isTrue();
    }

    @Test
    @DisplayName("the tool is released even when an Error ends the run")
    void releasedAfterAnError() {
        run("html-saurus", p -> { throw new Fatal(); });
        assertThat(reopened("html-saurus")).isTrue();
    }

    @Test
    @DisplayName("a restart that ends with a reason is logged and the tool is released")
    void aReasonToldAtTheEndIsLogged() {
        ActorRef<BuildJobActor> job = run("html-saurus", p -> "html-saurus:28001 was stopped but its port is still in use");

        assertThat(records).hasSize(1);
        assertThat(records.get(0).getMessage()).contains("html-saurus", "job-1", "its port is still in use");
        assertThat(job.ask(BuildJobActor::state).join()).isEqualTo(BuildJobActor.State.FAILED);
        assertThat(reopened("html-saurus")).isTrue();
    }

    @Test
    @DisplayName("while a restart runs the tool stays refused, and another tool is not affected")
    void refusedWhileRunning() {
        assertThat(guard.ask(g -> g.begin("html-saurus")).join()).isTrue();
        assertThat(guard.ask(g -> g.begin("html-saurus")).join()).isFalse();
        assertThat(guard.ask(g -> g.begin("quarkus-chat-ui")).join()).isTrue();
    }
}
