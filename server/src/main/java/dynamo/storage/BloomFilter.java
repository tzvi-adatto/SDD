package dynamo.storage;

import dynamo.ring.RingPosition;
import java.nio.ByteBuffer;

/** A compact test for "this key is definitely not here". About 1 in 100 other keys passes by mistake. */
final class BloomFilter {
    private static final int BITS_PER_KEY = 10;
    private static final int PROBES = 7;

    private final long[] bits;

    /** Creates an empty filter for about this many keys. */
    BloomFilter(long keys) {
        this.bits = new long[(int) Math.min(1 << 27, Math.max(1, Math.ceilDiv(keys * BITS_PER_KEY, Long.SIZE)))];
    }

    BloomFilter(ByteBuffer data) {
        this.bits = new long[data.remaining() / Long.BYTES];
        data.asLongBuffer().get(bits);
    }

    /** Positions are MD5 hashes, so both halves are already evenly spread. */
    void add(RingPosition position) {
        for (int probe = 0; probe < PROBES; probe++) {
            long bit = bit(position, probe);
            bits[(int) (bit >>> 6)] |= 1L << bit;
        }
    }

    boolean mayContain(RingPosition position) {
        for (int probe = 0; probe < PROBES; probe++) {
            long bit = bit(position, probe);
            if ((bits[(int) (bit >>> 6)] & 1L << bit) == 0) {
                return false;
            }
        }
        return true;
    }

    private long bit(RingPosition position, int probe) {
        return Long.remainderUnsigned(position.high() + probe * (position.low() | 1), (long) bits.length * Long.SIZE);
    }

    byte[] toBytes() {
        ByteBuffer buffer = ByteBuffer.allocate(bits.length * Long.BYTES);
        buffer.asLongBuffer().put(bits);
        return buffer.array();
    }
}
