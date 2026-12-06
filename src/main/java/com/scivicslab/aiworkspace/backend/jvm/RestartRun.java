package com.scivicslab.aiworkspace.backend.jvm;

import com.scivicslab.aiworkspace.actor.Ticks;
import com.scivicslab.aiworkspace.model.SessionState;
import com.scivicslab.aiworkspace.spi.ServiceException;
import com.scivicslab.pojoactor.core.ActorRef;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * One "Restart all" of a tool's instances, one instance after another: stop it, wait for its port to be free,
 * start it again, wait for it to be ready.
 *
 * <p>Every wait here is a message. The instance is asked to tell this actor when it reaches a state
 * ({@link ProcessSupervisor#whenState}); the port is looked at by a message the clock repeats; the limit on each wait
 * is a message the clock sends once. Each of those carries the number of the step it belongs to, so one that
 * arrives after its step is over (the instance told us, and the limit fires later anyway) is ignored.</p>
 */
final class RestartRun {

    /** How often a stopped instance's port is looked at. */
    private static final long PORT_CHECK_INTERVAL_MS = 200;

    /** What the run needs of the backend: to look at a port, and to start an instance. */
    interface Steps {
        boolean isPortFree(int port);

        ActorRef<ProcessSupervisor> startInstance(String tool, Map<String, String> params) throws ServiceException;
    }

    private final Steps backend;
    private final long portReleaseMs;
    private final long readyMs;
    private final String tool;
    private final List<JvmBackend.Running> running;
    private final Consumer<String> progress;
    private final Consumer<Optional<String>> done;

    private int index = -1;
    /** Number of the step now waiting; a message carrying another number is a late one. */
    private int step = 0;
    private boolean finished = false;
    private String clock;
    private String lookClock;
    private ActorRef<ProcessSupervisor> starting;

    RestartRun(Steps backend, String tool, List<JvmBackend.Running> running,
               Consumer<String> progress, Consumer<Optional<String>> done, long portReleaseMs, long readyMs) {
        this.backend = backend;
        this.portReleaseMs = portReleaseMs;
        this.readyMs = readyMs;
        this.tool = tool;
        this.running = List.copyOf(running);
        this.progress = progress;
        this.done = done;
    }

    static boolean isFinished(SessionState state) {
        return state == SessionState.STOPPED || state == SessionState.FAILED;
    }

    private String label() {
        return "[" + (index + 1) + "/" + running.size() + "] " + tool + ":" + running.get(index).port();
    }

    /** Begins the next instance, or ends the run when there is none. */
    void next(ActorRef<RestartRun> self) {
        index++;
        if (index == running.size()) {
            end(self, Optional.empty());
            return;
        }
        JvmBackend.Running r = running.get(index);
        progress.accept(label() + " stopping");
        int mine = ++step;
        r.ref().tell(s -> {
            s.whenState(RestartRun::isFinished, st -> self.tell(x -> x.stopped(self, mine, st)));
            s.stop(r.ref());
        });
        limit(self, mine, portReleaseMs, tool + " was asked to stop but is still running");
    }

    /** The instance has recorded that its process is gone. */
    void stopped(ActorRef<RestartRun> self, int forStep, SessionState state) {
        if (forStep != step || finished) return;
        Ticks.cancel(clock);
        int mine = ++step;
        // The port is looked at from the first moment and then at every interval; the limit is the same one.
        self.tell(x -> x.lookAtPort(self, mine));
        limit(self, mine, portReleaseMs,
            tool + ":" + running.get(index).port() + " was stopped but its port is still in use");
    }

    void lookAtPort(ActorRef<RestartRun> self, int forStep) {
        if (forStep != step || finished) return;
        if (backend.isPortFree(running.get(index).port())) {
            started(self);
            return;
        }
        // Not free yet: look again after an interval.
        lookClock = Ticks.after(self, PORT_CHECK_INTERVAL_MS, x -> x.lookAtPort(self, forStep));
    }

    /** The port is free: starts the instance again and waits for it to be ready. */
    private void started(ActorRef<RestartRun> self) {
        Ticks.cancel(clock);
        JvmBackend.Running r = running.get(index);
        Map<String, String> params = new HashMap<>(r.params());
        params.put("port", Integer.toString(r.port()));
        progress.accept(label() + " starting");
        try {
            starting = backend.startInstance(tool, params);
        } catch (ServiceException e) {
            end(self, Optional.of(e.getMessage()));
            return;
        }
        if (starting == null) {
            end(self, Optional.of(tool + ":" + r.port() + " did not start again (an instance was reused)"));
            return;
        }
        int mine = ++step;
        starting.tell(s -> s.whenState(
            st -> st == SessionState.READY || isFinished(st),
            st -> self.tell(x -> x.ready(self, mine, st))));
        limit(self, mine, readyMs,
            tool + ":" + r.port() + " was not ready within " + (readyMs / 1000) + " seconds");
    }

    void ready(ActorRef<RestartRun> self, int forStep, SessionState state) {
        if (forStep != step || finished) return;
        Ticks.cancel(clock);
        if (state != SessionState.READY) {
            end(self, Optional.of(tool + ":" + running.get(index).port() + " did not start again (" + state + ")"));
            return;
        }
        progress.accept(label() + " ready");
        next(self);
    }

    /** The limit on the wait of step {@code forStep}: when it is still the one waiting, the run fails with {@code why}. */
    private void limit(ActorRef<RestartRun> self, int forStep, long ms, String why) {
        Ticks.cancel(clock);
        clock = Ticks.after(self, ms, x -> x.timedOut(self, forStep, why));
    }

    void timedOut(ActorRef<RestartRun> self, int forStep, String why) {
        if (forStep != step || finished) return;
        end(self, Optional.of(why));
    }

    private void end(ActorRef<RestartRun> self, Optional<String> failure) {
        finished = true;
        Ticks.cancel(clock);
        Ticks.cancel(lookClock);
        done.accept(failure);
        // Closed by a message of its own, queued behind any tick that was already on its way: a tick sent to a
        // closed actor is never answered, and the clock's thread that sent it would wait for that for good.
        self.tell(x -> self.close());
    }
}
