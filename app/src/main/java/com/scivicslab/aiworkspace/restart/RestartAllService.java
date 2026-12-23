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
        // Looking the instances up asks other actors and may wait for them, so it runs on a virtual thread of its own
        // (askNow), which may block. It touches the job only by messages to it, so the job's queue stays free.
        job.askNow(j -> {
            run(job, toolName, backend, actors.restartGuard());
            return null;
        });
        return Optional.of(job);
    }

    /**
     * The restart itself. {@code restartAll} returns once it is under way and tells the end to the callback, which
     * records it on the job and releases the tool, whatever the end was.
     */
    static void run(ActorRef<BuildJobActor> job, String toolName, ServiceBackend backend, ActorRef<RestartGuard> guard) {
        job.tell(j -> j.step("restarting"));
        String jobId = job.ask(BuildJobActor::id).join();
        // The start and the end are logged so the log shows whether a restart ran, not only when one failed.
        LOG.info("Restart of " + toolName + " started (job " + jobId + ")");
        try {
            backend.restartAll(toolName, line -> {
                job.tell(j -> j.step(line));
                job.tell(j -> j.append(line));
            }, failure -> {
                if (failure.isEmpty()) {
                    LOG.info("Restart of " + toolName + " done (job " + jobId + ")");
                    job.tell(j -> j.step("done"));
                    job.tell(j -> j.succeeded());
                } else {
                    failed(job, toolName, failure.get(), null);
                }
                guard.tell(g -> g.end(toolName));
            });
        } catch (Exception | Error e) {
            // Looking the instances up failed before anything was under way, so no callback will come.
            failed(job, toolName, e.getMessage() == null ? e.toString() : e.getMessage(), e);
            guard.tell(g -> g.end(toolName));
            if (e instanceof Error err) throw err;
        }
    }

    private static void failed(ActorRef<BuildJobActor> job, String toolName, String message, Throwable cause) {
        // The job is on the person's screen only; the log is the one place that ties the reason to the job and the tool.
        LOG.log(Level.WARNING, "Restart of " + toolName + " failed (job " + job.ask(BuildJobActor::id).join() + "): " + message, cause);
        job.tell(j -> j.append("FAILED: " + message));
        job.tell(j -> j.failed(message));
    }
}
