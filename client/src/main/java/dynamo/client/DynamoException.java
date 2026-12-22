package dynamo.client;

import java.util.Optional;

/** A call that did not succeed. The subclasses say what the application can do next. */
public abstract class DynamoException extends RuntimeException {
    private final String traceId;

    DynamoException(String message, String traceId, Throwable cause) {
        super(message, cause);
        this.traceId = traceId;
    }

    /**
     * Returns the ID under which the monitoring tools show the request.
     *
     * @return the trace ID, or empty if the load balancer did not send one
     */
    public Optional<String> traceId() {
        return Optional.ofNullable(traceId);
    }
}
