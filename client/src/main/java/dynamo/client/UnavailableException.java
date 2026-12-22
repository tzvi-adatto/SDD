package dynamo.client;

/** No node could be reached. Nothing was stored, so it can be tried again later with the same context. */
public final class UnavailableException extends DynamoException {
    UnavailableException(String message, String traceId, Throwable cause) {
        super(message, traceId, cause);
    }
}
