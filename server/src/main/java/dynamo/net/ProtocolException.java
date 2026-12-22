package dynamo.net;

import java.io.IOException;

/** The other side sent something that is not a valid frame. The connection must be closed. */
public final class ProtocolException extends IOException {
    ProtocolException(String message) {
        super(message);
    }
}
