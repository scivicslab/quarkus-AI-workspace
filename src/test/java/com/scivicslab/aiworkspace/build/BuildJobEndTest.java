package com.scivicslab.aiworkspace.build;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;

/**
 * What to do when a build job ends is handed to the job ({@link BuildJobActor#whenEnded}), not taken out of
 * it as a future: nothing leaves the job's actor, and what runs, runs inside it, in the order asked for.
 */
class BuildJobEndTest {

    private final ActorSystem system = new ActorSystem("build-job-end-test");

    @AfterEach
    void tearDown() {
        system.terminate();
    }

    @Test
    void theActionsRunOnceAtTheEndInTheOrderTheyWereAskedFor() {
        BuildJobActor job = new BuildJobActor("1", "html-saurus");
        List<String> seen = new ArrayList<>();
        job.whenEnded(s -> seen.add("a:" + s));
        job.whenEnded(s -> seen.add("b:" + s));
        assertThat(seen).as("nothing runs while the job runs").isEmpty();
        job.succeeded();
        job.failed("late"); // a second ending does not run them again
        assertThat(seen).containsExactly("a:SUCCESS", "b:SUCCESS");
    }

    @Test
    void anActionAskedForAfterTheEndRunsAtOnceWithTheEndState() {
        BuildJobActor job = new BuildJobActor("1", "html-saurus");
        job.failed("boom");
        List<BuildJobActor.State> seen = new ArrayList<>();
        job.whenEnded(seen::add);
        assertThat(seen).containsExactly(BuildJobActor.State.FAILED);
    }

    @Test
    void sentByTellTheActionRunsInTheActorWhenTheEndIsTold() throws Exception {
        ActorRef<BuildJobActor> job = system.actorOf("job", new BuildJobActor("1", "html-saurus"));
        java.util.concurrent.CompletableFuture<String> ran = new java.util.concurrent.CompletableFuture<>();
        job.tell(j -> j.whenEnded(s -> ran.complete(s + " on " + Thread.currentThread().isVirtual())));
        assertThat(ran).isNotDone();
        job.tell(BuildJobActor::succeeded);
        assertThat(ran.get(5, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo("SUCCESS on true");
    }

    @Test
    void sentByAskAnEndTheJobAlreadyHadStillRunsTheAction() {
        ActorRef<BuildJobActor> job = system.actorOf("job", new BuildJobActor("1", "html-saurus"));
        job.ask(j -> { j.failed("x"); return null; }).join();
        Boolean ranWithFailed = job.ask(j -> {
            boolean[] ran = {false};
            j.whenEnded(s -> ran[0] = s == BuildJobActor.State.FAILED);
            return ran[0];
        }).join();
        assertThat(ranWithFailed).isTrue();
    }
}
