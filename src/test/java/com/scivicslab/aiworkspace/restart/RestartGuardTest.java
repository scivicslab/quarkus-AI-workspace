package com.scivicslab.aiworkspace.restart;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;

/**
 * The double-start guard of "Restart all": one request for a tool wins, the others are refused until it ends.
 * It lives in an actor's state, so the check and the mark are one message ({@code RestartAllService} used a
 * {@code HashSet} under {@code synchronized}).
 */
class RestartGuardTest {

    private final ActorSystem system = new ActorSystem("restart-guard-test");
    private final ActorRef<RestartGuard> guard = system.actorOf("restart-guard", new RestartGuard());

    @AfterEach
    void tearDown() {
        system.terminate();
    }

    @Test
    void thePlainObjectRefusesASecondBeginUntilTheFirstEnds() {
        RestartGuard g = new RestartGuard();
        assertThat(g.begin("html-saurus")).isTrue();
        assertThat(g.begin("html-saurus")).isFalse();
        assertThat(g.begin("frame-viewer")).as("another tool is not blocked").isTrue();
        g.end("html-saurus");
        assertThat(g.begin("html-saurus")).isTrue();
    }

    @Test
    void ofManyRequestsSentByAskAtOnceExactlyOneWins() {
        List<CompletableFuture<Boolean>> answers = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            CompletableFuture<Boolean> a = new CompletableFuture<>();
            Thread.ofVirtual().start(() -> a.complete(guard.ask(g -> g.begin("html-saurus")).join()));
            answers.add(a);
        }
        long wins = answers.stream().map(CompletableFuture::join).filter(b -> b).count();
        assertThat(wins).isEqualTo(1);
    }

    @Test
    void anEndSentByTellReopensTheToolForTheNextRequest() {
        assertThat(guard.ask(g -> g.begin("html-saurus")).join()).isTrue();
        guard.tell(g -> g.end("html-saurus")); // not waited for: the next ask is handled after it
        assertThat(guard.ask(g -> g.begin("html-saurus")).join()).isTrue();
    }
}
