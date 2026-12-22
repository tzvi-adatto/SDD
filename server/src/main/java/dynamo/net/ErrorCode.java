package dynamo.net;

/** Why a request between components failed (contracts/node-protocol.md "Error replies"). */
public enum ErrorCode {
    /** The sender's ring map is older than the receiver's. */
    STALE_RING(1),
    /** The receiver does not hold the key's token. */
    NOT_RESPONSIBLE(2),
    /** Too few nodes answered. */
    QUORUM_FAILED(3),
    /** The request is malformed, so sending it again cannot help. */
    INVALID(4),
    /** Something unexpected went wrong on the receiver. */
    INTERNAL(5);

    private final int code;

    ErrorCode(int code) {
        this.code = code;
    }

    int code() {
        return code;
    }

    static ErrorCode of(int code) {
        for (ErrorCode error : values()) {
            if (error.code == code) {
                return error;
            }
        }
        throw new IllegalArgumentException("Unknown error code " + code);
    }
}
