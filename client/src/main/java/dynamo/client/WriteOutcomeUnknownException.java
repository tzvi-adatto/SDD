package dynamo.client;

/** A put was not confirmed, but it may be stored. Get the key to see whether the new value is there. If it is not, it may
 * still appear later. */
public final class WriteOutcomeUnknownException extends DynamoException {
    WriteOutcomeUnknownException(String message, String traceId, Throwable cause) {
        super(message, traceId, cause);
    }
}
