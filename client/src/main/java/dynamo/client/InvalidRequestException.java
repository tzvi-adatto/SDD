package dynamo.client;

/** The request itself is wrong. Nothing was stored, and sending it again will fail again. */
public final class InvalidRequestException extends DynamoException {
    InvalidRequestException(String message, String traceId, Throwable cause) {
        super(message, traceId, cause);
    }
}
