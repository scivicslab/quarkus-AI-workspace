package com.scivicslab.aiworkspace.actor;

import static org.assertj.core.api.Assertions.assertThat;

import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * What the clock does with a tick whose actor has been closed meanwhile (the gap between withdrawing a tick and
 * closing its actor). The clock has two threads of its own; ticks to closed actors must not keep either of them,
 * or every later tick of the whole portal would be late or lost.
 */
class TicksTest {

    private final ActorSystem system = new ActorSystem("ticks-test");

    @AfterEach
    void tearDown() {
        system.terminate();
    }

    @Test
    void ticksSentToClosedActorsDoNotTakeTheClockAwayFromLiveOnes() throws Exception {
        // More closed targets than the clock has threads.
        for (int i = 0; i < 6; i++) {
            ActorRef<Object> gone = system.actorOf("gone-" + i, new Object());
            gone.close();
            Ticks.after(gone, 0, o -> { });
        }

        CompletableFuture<String> alive = new CompletableFuture<>();
        ActorRef<Object> live = system.actorOf("live", new Object());
        Ticks.after(live, 100, o -> alive.complete("tick"));

        assertThat(alive.get(5, TimeUnit.SECONDS)).isEqualTo("tick");
    }

    @Test
    void aRepeatingTickWhoseActorIsClosedWithoutWithdrawingItStopsAndLeavesTheClockFree() throws Exception {
        AtomicInteger beats = new AtomicInteger();
        CompletableFuture<Void> firstBeat = new CompletableFuture<>();
        for (int i = 0; i < 4; i++) {
            ActorRef<Object> repeated = system.actorOf("repeated-" + i, new Object());
            Ticks.every(repeated, 20, o -> { beats.incrementAndGet(); firstBeat.complete(null); });
            firstBeat.get(5, TimeUnit.SECONDS);
            repeated.close(); // the tick is not withdrawn first: it finds the actor closed
        }

        CompletableFuture<String> alive = new CompletableFuture<>();
        ActorRef<Object> live = system.actorOf("live", new Object());
        Ticks.after(live, 100, o -> alive.complete("tick"));

        assertThat(alive.get(5, TimeUnit.SECONDS)).isEqualTo("tick");
    }
}
