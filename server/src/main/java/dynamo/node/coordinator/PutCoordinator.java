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
import dynamo.versioning.ObjectVersion;
import dynamo.versioning.VectorClock;
import dynamo.versioning.VersionSet;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Coordinates writes (design §3). It gives the new version its clock, stores it, and sends it to every node in the
 * preference list. It answers after W acknowledgements, and the rest of the copies follow in the background.
 */
public final class PutCoordinator {
    private static final int LOCKS = 1024;

    private final Replicas replicas;
    private final RequestMetrics metrics;
    private final Tracer tracer;

    /** Keys share locks, which only means that two keys sometimes wait for each other. */
    private final ReentrantLock[] keyLocks = new ReentrantLock[LOCKS];

    /**
     * Creates the coordinator.
     *
     * @param replicas the node it runs on
     * @param metrics records latency and clock sizes
     * @param tracer creates its spans
     */
    public PutCoordinator(Replicas replicas, RequestMetrics metrics, Tracer tracer) {
        this.replicas = replicas;
        this.metrics = metrics;
        this.tracer = tracer;
        for (int i = 0; i < LOCKS; i++) {
            keyLocks[i] = new ReentrantLock();
        }
    }

    /**
     * Stores a value.
     *
     * @param key the key
     * @param context the clock that the client passed back, or the empty clock
     * @param value the new value
     * @param deadline when the request expires
     * @return the clock of the new version
     * @throws RequestFailedException with {@link ErrorCode#NOT_RESPONSIBLE} if this node does not hold the key, or with
     *     {@link ErrorCode#QUORUM_FAILED} if fewer than W nodes acknowledged in time; the write may then still be stored
     * @throws IOException if this node cannot read its own copy; nothing was stored
     */
    public VectorClock put(Key key, VectorClock context, byte[] value, Deadline deadline) throws IOException {
        long start = System.nanoTime();
        RingMap ring = replicas.ring();
        int token = ring.tokenOf(key);
        if (!ring.holds(replicas.nodeId(), token)) {
            throw new RequestFailedException(ErrorCode.NOT_RESPONSIBLE, "This node does not hold token " + token);
        }
        Span span = tracer.spanBuilder("coordinator.put").setAttribute("dynamo.token", token)
                .setAttribute("dynamo.quorum.required", ring.w()).setAttribute("dynamo.substitute", false).startSpan();
        boolean ok = false;
        try (Scope _ = span.makeCurrent()) {
            VersionSet version = VersionSet.of(storeNewVersion(key, context, value));
            metrics.clockSize(version.clock().size());

            Quorum<Message> quorum = new Quorum<>(ring.w());
            quorum.expect(CompletableFuture.completedFuture(new Message.Ok())); // This node's own copy.
            for (Node node : ring.preferenceList(token)) {
                if (!node.nodeId().equals(replicas.nodeId())) {
                    quorum.expect(replicas.send(node, new Message.ReplicaPut(key, version, null), deadline));
                }
            }
            int answered = quorum.await(deadline).size();
            span.setAttribute("dynamo.quorum.answered", answered);
            ok = answered >= ring.w();
            if (!ok) {
                throw new RequestFailedException(ErrorCode.QUORUM_FAILED,
                        answered + " of " + ring.w() + " required nodes acknowledged the write");
            }
            return version.clock();
        } finally {
            if (!ok) {
                span.setStatus(StatusCode.ERROR);
            }
            span.end();
            metrics.coordinated(Operation.PUT, ok, System.nanoTime() - start);
        }
    }

    /** The lock covers everything from reading the old versions to storing the new one, as ClockAdvancer requires. */
    private ObjectVersion storeNewVersion(Key key, VectorClock context, byte[] value) throws IOException {
        ReentrantLock lock = keyLocks[Math.floorMod(key.hashCode(), LOCKS)];
        lock.lock();
        try {
            VectorClock clock = replicas.advance(key, context, replicas.readLocal(key));
            ObjectVersion version = new ObjectVersion(clock, value);
            replicas.writeLocal(key, VersionSet.of(version));
            return version;
        } finally {
            lock.unlock();
        }
    }
}
