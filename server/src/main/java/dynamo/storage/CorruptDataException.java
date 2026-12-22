package dynamo.storage;

import java.io.IOException;

/** Stored data does not match its checksum, so it must not be used (design §7). */
public final class CorruptDataException extends IOException {
    CorruptDataException(String message) {
        super(message);
    }
}
