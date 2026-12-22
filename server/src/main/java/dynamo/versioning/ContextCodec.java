package dynamo.versioning;

import dynamo.util.ByteReader;
import dynamo.util.ByteWriter;
import java.util.Base64;

/**
 * Turns a clock into the context text that clients carry (data-model.md "Context"). Clients must treat the text as
 * opaque. It uses only letters, digits, "-", and "_", so it is safe in an HTTP header.
 */
public final class ContextCodec {
    private static final int FORMAT = 1;

    private ContextCodec() {}

    /**
     * Encodes a clock.
     *
     * @param clock the clock
     * @return the context text
     */
    public static String encode(VectorClock clock) {
        ByteWriter writer = new ByteWriter().int8(FORMAT);
        clock.writeTo(writer);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(writer.toByteArray());
    }

    /**
     * Decodes a context.
     *
     * @param text the context text
     * @return its clock
     * @throws IllegalArgumentException if the text is not a context
     */
    public static VectorClock decode(String text) {
        ByteReader reader = new ByteReader(Base64.getUrlDecoder().decode(text));
        if (reader.int8() != FORMAT) {
            throw new IllegalArgumentException("Unknown context format");
        }
        VectorClock clock = VectorClock.readFrom(reader);
        reader.end();
        return clock;
    }
}
