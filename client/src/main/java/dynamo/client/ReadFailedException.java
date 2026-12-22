package dynamo.client;

/** A get failed. Nothing was changed, so it can be tried again. */
public final class ReadFailedException extends DynamoException {
    ReadFailedException(String message, String traceId, Throwable cause) {
        super(message, traceId, cause);
    }
}
