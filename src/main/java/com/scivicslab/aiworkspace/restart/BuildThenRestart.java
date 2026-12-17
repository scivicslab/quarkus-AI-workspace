package com.scivicslab.aiworkspace.restart;

import com.scivicslab.aiworkspace.build.BuildJobActor;
import com.scivicslab.pojoactor.core.ActorRef;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Optional;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * The Catalog's "Build and restart": restarts every running instance of a tool once its snapshot
 * build has succeeded, and restarts nothing when the build failed.
 *
 * <p>The server, not the page, starts the restart, so it follows the build even when the browser
 * that asked for it is closed during the minutes the build takes. The build and the restart are the
 * same jobs "Build snapshot" and "Restart all" start ({@code SnapshotBuildService},
 * {@link RestartAllService}); the build job records the restart's id ({@link BuildJobActor#next}),
 * or why there is none ({@link BuildJobActor#nextSkipped}), for the page to follow.</p>
 */
@ApplicationScoped
public class BuildThenRestart {

    private static final Logger LOG = Logger.getLogger(BuildThenRestart.class.getName());

    @Inject
    RestartAllService restartAllService;

    /** Restarts {@code tool}'s instances when {@code build} succeeds. Returns at once. */
    public void restartAfter(ActorRef<BuildJobActor> build, String tool) {
        restartAfter(build, tool, restartAllService::start);
    }

    /**
     * As {@link #restartAfter(ActorRef, String)}, with the restart started by {@code startRestart}
     * ({@link RestartAllService#start} in the application; a stand-in in a test).
     */
    static java.util.concurrent.CompletableFuture<Void> restartAfter(ActorRef<BuildJobActor> build, String tool,
                             Function<String, Optional<ActorRef<BuildJobActor>>> startRestart) {
        // The follow-up is a step of the build job's own actor, run in the message that ends the build. It asks other
        // actors (the guard, the new restart job) and nothing of this one, which is why it takes the job itself.
        return build.tell(j -> j.whenEnded(state -> followUp(j, tool, state, startRestart)));
    }

    private static void followUp(BuildJobActor build, String tool, BuildJobActor.State state,
                                 Function<String, Optional<ActorRef<BuildJobActor>>> startRestart) {
        if (state != BuildJobActor.State.SUCCESS) {
            skip(build, tool, "the build failed, so nothing was restarted");
            return;
        }
        Optional<ActorRef<BuildJobActor>> restart = startRestart.apply(tool);
        if (restart.isEmpty()) {
            skip(build, tool, tool + " is already being restarted");
            return;
        }
        String restartId = restart.get().ask(BuildJobActor::id).join();
        LOG.info("Restart of " + tool + " follows its build (build job " + build.id() + ", restart job " + restartId + ")");
        build.next(restartId);
    }

    /** Records why no restart follows the build, and logs it with the build job's id: only the page showed it before. */
    private static void skip(BuildJobActor build, String tool, String reason) {
        LOG.warning("No restart follows the build of " + tool + " (job " + build.id() + "): " + reason);
        build.nextSkipped(reason);
    }
}
