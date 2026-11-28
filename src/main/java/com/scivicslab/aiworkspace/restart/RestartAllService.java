package com.scivicslab.aiworkspace.restart;

import com.scivicslab.aiworkspace.actor.AiWorkspaceActorSystem;
import com.scivicslab.aiworkspace.build.BuildJobActor;
import com.scivicslab.aiworkspace.spi.ServiceBackend;
import com.scivicslab.pojoactor.core.ActorRef;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Restarts every running instance of a tool in the background, and reports how far it got.
 *
 * <p>Restarting waits for each instance to stop and become ready again, which takes as long as the
 * tool takes to start, so it runs on a virtual thread and returns a job at once. The job is a
 * {@link BuildJobActor}, the same record a snapshot build keeps, so it is read through the same
 * {@code GET /api/tool/{name}/build-status/{jobId}} ({@code SnapshotBuildService#get}).</p>
 */
@ApplicationScoped
public class RestartAllService {

    private static final Logger LOG = Logger.getLogger(RestartAllService.class.getName());

    @Inject
    ServiceBackend backend;

    @Inject
    AiWorkspaceActorSystem actors;

    /**
     * Starts restarting {@code toolName}'s instances.
     *
     * @return the job, already running; empty when that tool is already being restarted
     */
    public Optional<ActorRef<BuildJobActor>> start(String toolName) {
        // Tools being restarted now are the guard actor's: a second request for one of them is refused here.
        if (!actors.restartGuard().ask(g -> g.begin(toolName)).join()) {
            return Optional.empty();
        }
        ActorRef<BuildJobActor> job = actors.newBuildJob(UUID.randomUUID().toString(), toolName);
        Thread.ofVirtual().name("restart-all-" + toolName)
                .start(() -> run(job, toolName, backend, actors.restartGuard()));
        return Optional.of(job);
    }

    /** The restart itself; the tool is released in {@code finally}, whatever ends it. */
    static void run(ActorRef<BuildJobActor> job, String toolName, ServiceBackend backend, ActorRef<RestartGuard> guard) {
        try {
            job.tell(j -> j.step("restarting"));
            backend.restartAll(toolName, line -> {
                job.tell(j -> j.step(line));
                job.tell(j -> j.append(line));
            });
            job.tell(j -> j.step("done"));
            job.tell(j -> j.succeeded());
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.toString() : e.getMessage();
            // The job is on the person's screen only; the log is the one place that ties the reason to the job and the tool.
            LOG.log(Level.WARNING, "Restart of " + toolName + " failed (job " + job.ask(BuildJobActor::id).join() + "): " + message, e);
            job.tell(j -> j.append("FAILED: " + message));
            job.tell(j -> j.failed(message));
        } finally {
            guard.tell(g -> g.end(toolName));
        }
    }
}
