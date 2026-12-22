package dynamo.net;

/** A request to another component did not get a useful answer. */
public final class RpcException extends Exception {
    /** What is known about the request. */
    public enum Kind {
        /** It was certainly not delivered, so it is safe to send it elsewhere. */
        NOT_SENT,
        /** It may or may not have been handled. */
        NO_REPLY,
        /** The other side refused it or failed. */
        REFUSED
    }

    private final Kind kind;
    private final ErrorCode code;

    private RpcException(Kind kind, ErrorCode code, String message) {
        super(message, null, false, false);
        this.kind = kind;
        this.code = code;
    }

    static RpcException notSent(String message) {
        return new RpcException(Kind.NOT_SENT, null, message);
    }

    static RpcException noReply(String message) {
        return new RpcException(Kind.NO_REPLY, null, message);
    }

    static RpcException refused(Message.Failure failure) {
        return new RpcException(Kind.REFUSED, failure.code(), failure.code() + ": " + failure.message());
    }

    /**
     * Returns what is known about the request.
     *
     * @return the kind of failure
     */
    public Kind kind() {
        return kind;
    }

    /**
     * Returns the error that the other side sent.
     *
     * @return the code, or null unless the kind is {@link Kind#REFUSED}
     */
    public ErrorCode code() {
        return code;
    }
}
