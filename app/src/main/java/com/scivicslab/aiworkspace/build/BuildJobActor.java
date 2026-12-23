package com.scivicslab.aiworkspace.build;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.Consumer;

/**
 * One snapshot build: how far it has got, and what it has printed.
 *
 * <p>A plain object with no knowledge of threads. One actor owns it, so the fields below are
 * ordinary fields and the log is an ordinary {@link ArrayDeque}: the virtual thread running the
 * build and the HTTP request asking about it both reach this through the same actor, one at a
 * time ({@code ActorBasedState_260907_oo01}).
 */
public class BuildJobActor {

    /** How the build ended, or that it has not. */
    public enum State { RUNNING, SUCCESS, FAILED }

    /** How many lines of the build's output are kept. */
    private static final int MAX_LOG_LINES = 500;

    private final String id;
    private final String tool;

    private State state = State.RUNNING;
    private String step = "queued";
    private String resultFile;
    private String error;
    private final Deque<String> log = new ArrayDeque<>();
    /** What to do when the job ends, in the order it was asked for; emptied once they have run. */
    private final List<Consumer<State>> afterEnd = new ArrayList<>();
    /** The job started after this one ended (Build and restart: the restart), or null. */
    private String nextJobId;
    /** Why no job was started after this one, when one was meant to be, or null. */
    private String nextSkipped;

    public BuildJobActor(String id, String tool) {
        this.id = id;
        this.tool = tool;
    }

    public String id()         { return id; }
    public String tool()       { return tool; }
    public State state()       { return state; }
    public String step()       { return step; }
    public String resultFile() { return resultFile; }
    public String error()      { return error; }
    public String nextJobId()  { return nextJobId; }
    public String nextSkipped(){ return nextSkipped; }

    /**
     * Asks for {@code action} to run with the end state (SUCCESS or FAILED) when the job ends, or at once when it
     * already has. It runs inside this job's actor, so it must not wait: it starts the follow-up and returns, and
     * the follow-up tells this actor what it did.
     */
    public void whenEnded(Consumer<State> action) {
        if (state != State.RUNNING) action.accept(state);
        else afterEnd.add(action);
    }

    private void ended() {
        List<Consumer<State>> actions = List.copyOf(afterEnd);
        afterEnd.clear();
        for (Consumer<State> a : actions) a.accept(state);
    }

    /** Records the job that was started because this one ended, so a reader can follow it. */
    public void next(String jobId)           { this.nextJobId = jobId; }

    /** Records why no job was started after this one, though one was meant to be. */
    public void nextSkipped(String why)      { this.nextSkipped = why; }

    public void step(String step)             { this.step = step; }
    public void resultFile(String resultFile) { this.resultFile = resultFile; }

    /** Records that the build finished, with the jar it produced. */
    public void succeeded() {
        this.state = State.SUCCESS;
        ended();
    }

    /** Records that the build stopped, with why. */
    public void failed(String error) {
        this.state = State.FAILED;
        this.error = error;
        ended();
    }

    /** @return the last {@code n} log lines, oldest first. */
    public List<String> tail(int n) {
        int skip = Math.max(0, log.size() - n);
        return log.stream().skip(skip).toList();
    }

    /** Adds one line, dropping the oldest once the buffer is full. */
    public void append(String line) {
        log.addLast(line);
        while (log.size() > MAX_LOG_LINES) log.removeFirst();
    }
}
