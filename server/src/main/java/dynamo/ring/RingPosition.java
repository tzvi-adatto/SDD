package dynamo.ring;

/**
 * A place on the ring: a 128-bit unsigned number (design §1).
 *
 * @param high the first 64 bits
 * @param low the last 64 bits
 */
public record RingPosition(long high, long low) implements Comparable<RingPosition> {
    /**
     * Returns the token that holds this position, which is its first log2(Q) bits.
     *
     * @param q the number of tokens, a power of two and at least 2
     * @return a number from 0 to q − 1
     */
    public int token(int q) {
        return (int) (high >>> (Long.SIZE - Integer.numberOfTrailingZeros(q)));
    }

    /** Orders positions clockwise, starting at 0. */
    @Override
    public int compareTo(RingPosition other) {
        int order = Long.compareUnsigned(high, other.high);
        return order != 0 ? order : Long.compareUnsigned(low, other.low);
    }
}
