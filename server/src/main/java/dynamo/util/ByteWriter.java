package dynamo.util;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Builds the binary form used on the network and on disk. Numbers are big-endian, and byte arrays have their length first. */
public final class ByteWriter {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    /** Creates an empty writer. */
    public ByteWriter() {}

    /**
     * Writes one byte.
     *
     * @param value the byte, in its lowest 8 bits
     * @return this writer
     */
    public ByteWriter int8(int value) {
        out.write(value);
        return this;
    }

    /**
     * Writes a 4-byte number.
     *
     * @param value the number
     * @return this writer
     */
    public ByteWriter int32(int value) {
        return int8(value >>> 24).int8(value >>> 16).int8(value >>> 8).int8(value);
    }

    /**
     * Writes an 8-byte number.
     *
     * @param value the number
     * @return this writer
     */
    public ByteWriter int64(long value) {
        return int32((int) (value >>> 32)).int32((int) value);
    }

    /**
     * Writes a UUID as 16 bytes.
     *
     * @param value the UUID
     * @return this writer
     */
    public ByteWriter uuid(UUID value) {
        return int64(value.getMostSignificantBits()).int64(value.getLeastSignificantBits());
    }

    /**
     * Writes a byte array with its length first.
     *
     * @param value the bytes
     * @return this writer
     */
    public ByteWriter bytes(byte[] value) {
        int32(value.length);
        out.writeBytes(value);
        return this;
    }

    /**
     * Writes text as UTF-8 with its length first.
     *
     * @param value the text
     * @return this writer
     */
    public ByteWriter text(String value) {
        return bytes(value.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Writes text that may be missing.
     *
     * @param value the text, or null
     * @return this writer
     */
    public ByteWriter optionalText(String value) {
        return value == null ? int8(0) : int8(1).text(value);
    }

    /**
     * Returns the number of bytes written so far.
     *
     * @return the size in bytes
     */
    public int size() {
        return out.size();
    }

    /**
     * Returns everything written so far.
     *
     * @return a new array
     */
    public byte[] toByteArray() {
        return out.toByteArray();
    }
}
