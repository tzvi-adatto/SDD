package dynamo.versioning;

import dynamo.util.ByteReader;
import dynamo.util.ByteWriter;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * One version of a value. It never changes after it is created, so callers must not change the value's array.
 */
public final class ObjectVersion {
    private final VectorClock clock;
    private final byte[] value;

    /**
     * Creates a version.
     *
     * @param clock its clock, which needs at least one entry
     * @param value its value, which may be empty
     * @throws IllegalArgumentException if the clock is empty
     */
    public ObjectVersion(VectorClock clock, byte[] value) {
        if (clock.size() == 0) {
            throw new IllegalArgumentException("A stored version needs a clock");
        }
        this.clock = clock;
        this.value = value;
    }

    /**
     * Returns the clock.
     *
     * @return a clock with at least one entry
     */
    public VectorClock clock() {
        return clock;
    }

    /**
     * Returns the value.
     *
     * @return the array itself, which must not be changed
     */
    public byte[] value() {
        return value;
    }

    /**
     * Calculates a fingerprint of the clock and the value. Nodes compare fingerprints instead of sending whole values.
     *
     * @return 32 bytes (SHA-256)
     */
    public byte[] digest() {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            ByteWriter writer = new ByteWriter();
            clock.writeTo(writer);
            sha.update(writer.toByteArray());
            return sha.digest(value);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java runtime has SHA-256", e);
        }
    }

    /**
     * Estimates the space this version takes.
     *
     * @return the size in bytes
     */
    public long sizeBytes() {
        return value.length + 40L * clock.size() + 8;
    }

    void writeTo(ByteWriter writer) {
        clock.writeTo(writer);
        writer.bytes(value);
    }

    static ObjectVersion readFrom(ByteReader reader) {
        return new ObjectVersion(VectorClock.readFrom(reader), reader.bytes());
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ObjectVersion version
                && clock.equals(version.clock)
                && java.util.Arrays.equals(value, version.value);
    }

    @Override
    public int hashCode() {
        return clock.hashCode();
    }

    @Override
    public String toString() {
        return clock + " (" + value.length + " bytes)";
    }
}
