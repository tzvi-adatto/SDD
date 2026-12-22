package dynamo.node.coordinator;

import dynamo.net.Deadline;
import dynamo.net.ErrorCode;
import dynamo.net.Message;
import dynamo.net.RequestFailedException;
import dynamo.obs.RequestMetrics;
import dynamo.obs.RequestMetrics.Operation;
import dynamo.ring.Key;
import dynamo.ring.Node;
import dynamo.ring.RingMap;
import dynamo.versioning.VersionSet;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Coordinates reads (design §4). It asks every node in the preference list, waits for R answers, and drops the versions
 * that another one replaces. Any node can coordinate a read, also one that does not hold the key.
 */
public final class GetCoordinator {
    private final Replicas replicas;
    private final RequestMetrics metrics;
    private final Tracer tracer;

    /**
     * Creates the coordinator.
     *
     * @param replicas the node it runs on
     * @param metrics records latency
     * @param tracer creates its spans
     */
    public GetCoordinator(Replicas replicas, RequestMetrics metrics, Tracer tracer) {
        this.replicas = replicas;
        this.metrics = metrics;
        this.tracer = tracer;
    }

    /**
     * Reads a key.
     *
     * @param key the key
     * @param deadline when the request expires
     * @return every version that no other version replaces; empty if the nodes that answered have none
     * @throws RequestFailedException with {@link ErrorCode#QUORUM_FAILED} if fewer than R nodes answered in time
     */
    public VersionSet get(Key key, Deadline deadline) {
        long start = System.nanoTime();
        RingMap ring = replicas.ring();
        int token = ring.tokenOf(key);
        Span span = tracer.spanBuilder("coordinator.get").setAttribute("dynamo.token", token)
                .setAttribute("dynamo.quorum.required", ring.r()).setAttribute("dynamo.substitute", false).startSpan();
        boolean ok = false;
        try (Scope _ = span.makeCurrent()) {
            Quorum<VersionSet> quorum = new Quorum<>(ring.r());
            for (Node node : ring.preferenceList(token)) {
                quorum.expect(node.nodeId().equals(replicas.nodeId()) ? readHere(key) : replicas
                        .send(node, new Message.ReplicaGet(key), deadline)
                        .thenApply(reply -> ((Message.Found) reply).versions()));
            }
            List<VersionSet> answers = quorum.await(deadline);
            span.setAttribute("dynamo.quorum.answered", answers.size());
            ok = answers.size() >= ring.r();
            if (!ok) {
                throw new RequestFailedException(ErrorCode.QUORUM_FAILED,
                        answers.size() + " of " + ring.r() + " required nodes answered the read");
            }
            VersionSet result = VersionSet.empty();
            for (VersionSet answer : answers) {
                result = result.addAll(answer);
            }
            span.setAttribute("dynamo.versions.returned", result.versions().size());
            return result;
        } finally {
            if (!ok) {
                span.setStatus(StatusCode.ERROR);
            }
            span.end();
            metrics.coordinated(Operation.GET, ok, System.nanoTime() - start);
        }
    }

    /** Reads this node's copy in its own thread, so that a slow disk here does not hold up the other answers. */
    private CompletableFuture<VersionSet> readHere(Key key) {
        CompletableFuture<VersionSet> result = new CompletableFuture<>();
        Thread.ofVirtual().name("local-read").start(Context.current().wrap(() -> {
            try {
                result.complete(replicas.readLocal(key));
            } catch (Exception e) {
                result.completeExceptionally(e);
            }
        }));
        return result;
    }
}
