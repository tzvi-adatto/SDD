package dynamo.node.coordinator;

import dynamo.net.Deadline;
import dynamo.net.ErrorCode;
import dynamo.net.Message;
import dynamo.net.RequestFailedException;
import dynamo.net.RpcException;
import dynamo.ring.Key;
import dynamo.ring.Node;
import dynamo.ring.RingMap;
import dynamo.versioning.VectorClock;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import java.io.IOException;
import java.util.concurrent.CompletionException;

/**
 * Handles the requests that the load balancer sends to this node (design §2.4). The node coordinates reads itself. It
 * passes a write to the token's primary, because one coordinator per key creates fewer conflicts.
 */
public final class RequestRouter {
    private final Replicas replicas;
    private final GetCoordinator gets;
    private final PutCoordinator puts;
    private final Tracer tracer;

    /**
     * Creates the router.
     *
     * @param replicas the node it runs on
     * @param gets coordinates reads
     * @param puts coordinates writes for which this node is the primary
     * @param tracer creates its spans
     */
    public RequestRouter(Replicas replicas, GetCoordinator gets, PutCoordinator puts, Tracer tracer) {
        this.replicas = replicas;
        this.gets = gets;
        this.puts = puts;
        this.tracer = tracer;
    }

    /**
     * Handles a client read.
     *
     * @param request the read
     * @param deadline when it expires
     * @return the versions found
     * @throws RequestFailedException if the read fails
     */
    public Message.Found get(Message.ClientGet request, Deadline deadline) {
        if (request.r().isPresent()) {
            throw new RequestFailedException(ErrorCode.INVALID, "A read quorum per request is not supported yet");
        }
        Span span = route(request.key());
        try (Scope _ = span.makeCurrent()) {
            return new Message.Found(gets.get(request.key(), deadline));
        } finally {
            span.end();
        }
    }

    /**
     * Handles a client write.
     *
     * @param request the write
     * @param deadline when it expires
     * @return the clock of the new version
     * @throws RequestFailedException if the write fails; it may then still be stored
     * @throws IOException if this node is the primary and cannot read its own copy
     */
    public Message.Stored put(Message.ClientPut request, Deadline deadline) throws IOException {
        Span span = route(request.key());
        try (Scope _ = span.makeCurrent()) {
            RingMap ring = replicas.ring();
            Node primary = ring.preferenceList(ring.tokenOf(request.key())).getFirst();
            VectorClock clock = primary.nodeId().equals(replicas.nodeId())
                    ? puts.put(request.key(), request.context(), request.value(), deadline)
                    : passOn(primary, request, deadline);
            return new Message.Stored(clock);
        } catch (RequestFailedException | IOException e) {
            span.setStatus(StatusCode.ERROR);
            throw e;
        } finally {
            span.end();
        }
    }

    private Span route(Key key) {
        return tracer.spanBuilder("node.route")
                .setAttribute("dynamo.token", replicas.ring().tokenOf(key)).startSpan();
    }

    private VectorClock passOn(Node primary, Message.ClientPut request, Deadline deadline) {
        try {
            Message reply = replicas.send(primary,
                    new Message.CoordinatePut(request.key(), request.context(), request.value()), deadline).join();
            return ((Message.Stored) reply).context();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RpcException problem) {
                throw new RequestFailedException(
                        ErrorCode.QUORUM_FAILED, "The primary did not confirm the write: " + problem.getMessage());
            }
            throw e;
        }
    }
}
