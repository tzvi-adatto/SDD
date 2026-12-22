package dynamo.ring;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/** A key and its position on the ring. Keys sort by position first, so each token's keys are one continuous range. */
public final class Key implements Comparable<Key> {
    private final byte[] bytes;
    private final RingPosition position;

    private Key(byte[] bytes, RingPosition position) {
        this.bytes = bytes;
        this.position = position;
    }

    /**
     * Creates a key and hashes it with MD5 to find its position (design §1).
     *
     * @param bytes the key's bytes, which must not be changed afterwards
     * @return the key
     */
    public static Key of(byte[] bytes) {
        try {
            ByteBuffer hash = ByteBuffer.wrap(MessageDigest.getInstance("MD5").digest(bytes));
            return new Key(bytes, new RingPosition(hash.getLong(), hash.getLong()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java runtime has MD5", e);
        }
    }

    /**
     * Returns a marker that sorts before every key at a position. It is only for searching, because no key has these
     * bytes and this position.
     *
     * @param position the position
     * @return the marker
     */
    public static Key lowestAt(RingPosition position) {
        return new Key(new byte[0], position);
    }

    /**
     * Returns the key as the client sent it.
     *
     * @return the array itself, which must not be changed
     */
    public byte[] bytes() {
        return bytes;
    }

    /**
     * Returns the key's place on the ring.
     *
     * @return the MD5 hash of the key
     */
    public RingPosition position() {
        return position;
    }

    @Override
    public int compareTo(Key other) {
        int order = position.compareTo(other.position);
        return order != 0 ? order : Arrays.compareUnsigned(bytes, other.bytes);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Key key && Arrays.equals(bytes, key.bytes);
    }

    @Override
    public int hashCode() {
        return Long.hashCode(position.high());
    }

    /** Shows only the position, because keys must not appear in logs. */
    @Override
    public String toString() {
        return "key at %016x".formatted(position.high());
    }
}
