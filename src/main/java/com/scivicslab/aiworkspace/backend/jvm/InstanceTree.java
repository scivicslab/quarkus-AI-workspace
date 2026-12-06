package com.scivicslab.aiworkspace.backend.jvm;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;

import com.scivicslab.aiworkspace.model.NodeAnnouncement;
import com.scivicslab.aiworkspace.model.SessionState;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;

/**
 * The instances this portal has, held in one place: the children of the actor {@value #ROOT}
 * (ActorNodesForWorkspaceAndPortal_261118_oo01, step 1).
 *
 * <p>Each instance is one {@link ProcessSupervisor} actor named {@code instance-<tool>-<port>}, created with
 * {@code createChild} under {@value #ROOT}. Every question about instances (one tool's, all of them) is
 * answered from that set of children, and nothing keeps a second list of their references.</p>
 *
 * <p>What changes the children, and what reads the set of them, runs as a message to {@value #ROOT}, one at a
 * time. A message to {@value #ROOT} never waits for an instance: it only <em>sends</em> what is to be asked, and
 * the caller waits for the answers on its own thread. An instance that is dropped is closed as well as forgotten,
 * so its actor does not keep running after it leaves the set; see {@link #forget} for how that is done without
 * losing a message sent to it.</p>
 *
 * <p>Not itself an actor and not wrapped in one: it is the portal's handle on the tree.</p>
 */
public final class InstanceTree {

    /** The name of the parent of every instance actor. */
    public static final String ROOT = "instances";

    private static final String PREFIX = "instance-";

    private final ActorSystem system;
    private final ActorRef<Instances> root;

    /** Creates the actor {@value #ROOT} in {@code system}. */
    public InstanceTree(ActorSystem system) {
        this.system = system;
        this.root = system.actorOf(ROOT, new Instances());
    }

    /** The actor name of one instance. */
    static String nameOf(String tool, int port) {
        return PREFIX + tool + "-" + port;
    }

    /**
     * Wraps {@code supervisor} as a child of {@value #ROOT}, named after its tool and port.
     *
     * <p>A finished instance (stopped or failed) already on that port is closed and replaced: that is how a
     * tool is started again on the port it had. A live one (starting or ready) is never replaced.</p>
     *
     * @return the new instance's actor
     * @throws IllegalStateException when a live instance of that tool holds that port
     */
    public ActorRef<ProcessSupervisor> add(ProcessSupervisor supervisor) {
        String name = nameOf(supervisor.getToolName(), supervisor.getPort());
        while (true) {
            Step step = inRoot(() -> {
                ActorRef<ProcessSupervisor> old = system.<ProcessSupervisor>getActor(name);
                if (old == null) return new Step(root.createChild(name, supervisor), null, null);
                // Asked from here, so the answer comes after every message already queued to it; waited for outside.
                return new Step(null, old, listed(old) ? old.ask(ProcessSupervisor::getState) : null);
            });
            if (step.created != null) return step.created;
            SessionState state = step.state == null ? null : step.state.join();
            if (state != null && !finished(state)) {
                throw new IllegalStateException(name + " is " + state + "; a live instance is not replaced");
            }
            // Someone else dropping the same instance owns it until it is closed: forget answers when it is, and
            // the next look finds the name free.
            forget(step.old).join();
        }
    }

    /** What one message to {@value #ROOT} made of adding: the new instance, or the one in its way and its state. */
    private record Step(ActorRef<ProcessSupervisor> created, ActorRef<ProcessSupervisor> old,
                        CompletableFuture<SessionState> state) {}

    /** That tool's instances, in any state, in name order; never null. */
    public List<ActorRef<ProcessSupervisor>> forTool(String tool) {
        return inRoot(() -> children(tool));
    }

    /** Every instance of every tool, in name order. */
    public List<ActorRef<ProcessSupervisor>> all() {
        return inRoot(() -> children(null));
    }

    /**
     * Closes and forgets that tool's instances that have stopped or failed, and returns what is left.
     *
     * <p>A new instance's port is chosen from the instances still there, so the list returned is read after
     * they were forgotten.</p>
     */
    public List<ActorRef<ProcessSupervisor>> dropFinished(String tool) {
        for (Asked<SessionState> a : askEach(tool, ProcessSupervisor::getState)) {
            if (finished(a.answer.join())) forget(a.ref).join();
        }
        return inRoot(() -> children(tool));
    }

    /**
     * Closes and forgets every instance of that tool, whatever its state.
     *
     * <p>Each one is asked its state first, so a {@code stop} already sent to it has run before its actor is
     * closed; closing drops the messages still waiting.</p>
     */
    public void removeAll(String tool) {
        for (Asked<SessionState> a : askEach(tool, ProcessSupervisor::getState)) {
            a.answer.join();
            forget(a.ref).join();
        }
    }

    /**
     * Gives an announcement to the instance it is about: the one on its HTTP port, which must be READY
     * (ActorNodesForWorkspaceAndPortal_261118_oo01, question 11).
     *
     * @return empty when the instance took it, or why it was refused
     */
    public Optional<String> announce(NodeAnnouncement announcement) {
        int port = announcement.httpPort();
        for (Asked<Integer> a : askEach(null, ProcessSupervisor::getPort)) {
            if (a.answer.join() != port) continue;
            SessionState state = askListed(a.ref, ProcessSupervisor::getState);
            if (state == null) continue; // dropped meanwhile
            if (state != SessionState.READY) {
                return Optional.of("the instance on port " + port + " is " + state + ", not READY");
            }
            askListed(a.ref, s -> { s.announce(announcement); return Boolean.TRUE; });
            return Optional.empty();
        }
        return Optional.of("this AI-workspace runs no instance on port " + port);
    }

    /** What the READY instances announced about themselves, in HTTP port order. */
    public List<NodeAnnouncement> announcedNodes() {
        List<NodeAnnouncement> out = new ArrayList<>();
        for (Asked<NodeAnnouncement> a : askEach(null,
                s -> s.getState() == SessionState.READY ? s.getAnnouncement() : null)) {
            NodeAnnouncement n = a.answer.join();
            if (n != null) out.add(n);
        }
        out.sort(Comparator.comparingInt(NodeAnnouncement::httpPort));
        return out;
    }

    /** One instance and the answer it is preparing. */
    private record Asked<R>(ActorRef<ProcessSupervisor> ref, CompletableFuture<R> answer) {}

    /**
     * Sends {@code question} to each of that tool's instances (every tool's when {@code tool} is null), in one
     * message to {@value #ROOT}, and returns at once with the answers to come. Sending is all the message does;
     * the caller waits, so {@value #ROOT} never waits for an instance.
     */
    private <R> List<Asked<R>> askEach(String tool, Function<ProcessSupervisor, R> question) {
        return inRoot(() -> children(tool).stream().map(c -> new Asked<>(c, c.ask(question))).toList());
    }

    /** Asks one instance that is still in the tree; {@code null} when it has been dropped. */
    private <R> R askListed(ActorRef<ProcessSupervisor> c, Function<ProcessSupervisor, R> question) {
        CompletableFuture<R> answer = inRoot(() -> listed(c) ? c.ask(question) : null);
        return answer == null ? null : answer.join();
    }

    /** Whether {@code c} is an instance of the tree that has not been dropped. */
    private boolean listed(ActorRef<ProcessSupervisor> c) {
        return c.isAlive() && root.getNamesOfChildren().contains(c.getName())
                && system.<ProcessSupervisor>getActor(c.getName()) == c;
    }

    private List<ActorRef<ProcessSupervisor>> children(String toolOrNull) {
        String prefix = toolOrNull == null ? PREFIX : PREFIX + toolOrNull + "-";
        return root.getNamesOfChildren().stream()
                // instance-<tool>-<port>: the port is all digits, so "html-saurus" does not take "html-saurus-x"'s
                .filter(n -> n.startsWith(prefix) && (toolOrNull == null || n.substring(prefix.length()).matches("\\d+")))
                .sorted()
                .map(n -> system.<ProcessSupervisor>getActor(n))
                .filter(Objects::nonNull)
                .toList();
    }

    /**
     * Closes one instance's actor and removes it from the tree, in three steps so that no message to it is lost
     * and {@value #ROOT} never waits for it: (1) it stops being found, and a message that finds nothing to
     * handle behind the ones already queued is sent to it; (2) outside {@value #ROOT}, that message is waited for,
     * so everything sent to the instance before it was dropped has been handled (pojo-actor 4.8.0 discards what is
     * still queued when an actor closes, and never answers a message sent to a closed one); (3) it is closed.
     * When another caller is already dropping it, this does nothing and answers with that caller's completion.
     * {@code close} takes the name out of the actor system and, from pojo-actor 4.6.0, out of the parent's
     * children too; the removals after it make sure of both whatever the version.
     */
    private CompletableFuture<Void> forget(ActorRef<ProcessSupervisor> instance) {
        String name = instance.getName();
        CompletableFuture<Void> mine = new CompletableFuture<>();
        record Take(CompletableFuture<Void> alreadyDropping, CompletableFuture<Object> drained) {}
        Take take = inRoot(() -> {
            CompletableFuture<Void> other = dropping.get(name);
            if (other != null) return new Take(other, null);
            // Whoever takes the name out of the children first owns the dropping; a second one would send a second
            // message that the first one's close discards.
            if (system.<ProcessSupervisor>getActor(name) != instance || !root.getNamesOfChildren().remove(name)) {
                return new Take(CompletableFuture.completedFuture(null), null);
            }
            dropping.put(name, mine);
            return new Take(null, instance.isAlive() ? instance.ask(s -> null) : CompletableFuture.completedFuture(null));
        });
        if (take.alreadyDropping != null) return take.alreadyDropping;
        take.drained.join();
        inRoot(() -> {
            if (system.<ProcessSupervisor>getActor(name) == instance) {
                instance.close();
                system.removeActor(name);
                root.getNamesOfChildren().remove(name);
            }
            dropping.remove(name);
            return null;
        });
        mine.complete(null);
        return mine;
    }

    /**
     * The instances being dropped now, by name, each with the future its dropper completes when it is closed. Read
     * and written only inside messages to {@value #ROOT}, so one message at a time touches it.
     */
    private final java.util.Map<String, CompletableFuture<Void>> dropping = new java.util.HashMap<>();

    private static boolean finished(SessionState state) {
        return state == SessionState.STOPPED || state == SessionState.FAILED;
    }

    /** Runs {@code work} as a message to {@value #ROOT} and answers its result, unwrapping its exception. */
    private <R> R inRoot(java.util.function.Supplier<R> work) {
        try {
            return root.ask(i -> work.get()).join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException r) throw r;
            throw e;
        }
    }
}
