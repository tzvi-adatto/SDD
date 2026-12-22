package dynamo.net;

/** Thrown while handling a request to answer it with an error. */
public final class RequestFailedException extends RuntimeException {
    private final ErrorCode code;

    /**
     * Creates the error.
     *
     * @param code what the sender receives
     * @param message an explanation for people, without keys or values
     */
    public RequestFailedException(ErrorCode code, String message) {
        super(message, null, false, false);
        this.code = code;
    }

    /**
     * Returns what the sender receives.
     *
     * @return the error code
     */
    public ErrorCode code() {
        return code;
    }
}
