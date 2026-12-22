package dynamo.util;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Reads what {@link ByteWriter} wrote. Every method throws {@link IllegalArgumentException} if the data is cut off or
 * impossible, so damaged input never causes another kind of failure.
 */
public final class ByteReader {
    private final ByteBuffer in;

    /**
     * Creates a reader at the start of an array.
     *
     * @param data the bytes to read
     */
    public ByteReader(byte[] data) {
        this.in = ByteBuffer.wrap(data);
    }

    /**
     * Reads one byte.
     *
     * @return a number from 0 to 255
     */
    public int int8() {
        return checked(in::get) & 0xFF;
    }

    /**
     * Reads a 4-byte number.
     *
     * @return the number
     */
    public int int32() {
        return checked(in::getInt);
    }

    /**
     * Reads an 8-byte number.
     *
     * @return the number
     */
    public long int64() {
        return checked(in::getLong);
    }

    /**
     * Reads a UUID.
     *
     * @return the UUID
     */
    public UUID uuid() {
        return new UUID(int64(), int64());
    }

    /**
     * Reads a byte array that has its length first.
     *
     * @return a new array
     */
    public byte[] bytes() {
        int length = int32();
        if (length < 0 || length > in.remaining()) {
            throw new IllegalArgumentException("Impossible length " + length);
        }
        byte[] value = new byte[length];
        in.get(value);
        return value;
    }

    /**
     * Reads text that has its length first.
     *
     * @return the text
     */
    public String text() {
        return new String(bytes(), StandardCharsets.UTF_8);
    }

    /**
     * Reads text that may be missing.
     *
     * @return the text, or null
     */
    public String optionalText() {
        return flag() ? text() : null;
    }

    /**
     * Reads a yes or no byte.
     *
     * @return true for 1 and false for 0
     */
    public boolean flag() {
        int value = int8();
        if (value > 1) {
            throw new IllegalArgumentException("Expected 0 or 1 but found " + value);
        }
        return value == 1;
    }

    /**
     * Reads a list that has its size first.
     *
     * @param <T> the type of the items
     * @param item reads one item
     * @return the items in order
     */
    public <T> List<T> list(Supplier<T> item) {
        int size = int32();
        // Every item takes at least one byte, so a larger size cannot be right.
        if (size < 0 || size > in.remaining()) {
            throw new IllegalArgumentException("Impossible list size " + size);
        }
        List<T> items = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            items.add(item.get());
        }
        return items;
    }

    /**
     * Returns whether anything is left.
     *
     * @return true if there is more to read
     */
    public boolean hasMore() {
        return in.hasRemaining();
    }

    /** Checks that nothing is left over. */
    public void end() {
        if (in.hasRemaining()) {
            throw new IllegalArgumentException(in.remaining() + " unexpected bytes at the end");
        }
    }

    private static <T> T checked(Supplier<T> read) {
        try {
            return read.get();
        } catch (BufferUnderflowException e) {
            throw new IllegalArgumentException("The data is cut off", e);
        }
    }
}
