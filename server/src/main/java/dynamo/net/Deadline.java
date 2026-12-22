package dynamo.net;

/** The moment a request expires. Each step passes on only the time that is left. */
public final class Deadline {
    private static final Deadline NONE = new Deadline(0, false);

    private final long nanoTime;
    private final boolean limited;

    private Deadline(long nanoTime, boolean limited) {
        this.nanoTime = nanoTime;
        this.limited = limited;
    }

    /**
     * Returns a deadline that never passes, for background work.
     *
     * @return no limit
     */
    public static Deadline none() {
        return NONE;
    }

    /**
     * Returns a deadline in the future.
     *
     * @param millis how far away it is
     * @return the deadline
     */
    public static Deadline after(long millis) {
        return new Deadline(System.nanoTime() + millis * 1_000_000, true);
    }

    static Deadline fromFrame(int timeLeftMillis) {
        return timeLeftMillis == 0 ? NONE : after(timeLeftMillis);
    }

    int toFrame() {
        return limited ? (int) Math.max(1, remainingMillis()) : 0;
    }

    /**
     * Returns the time left, rounded up.
     *
     * @return milliseconds, 0 if the deadline has passed, or {@link Long#MAX_VALUE} if there is no limit
     */
    public long remainingMillis() {
        return limited ? Math.max(0, Math.ceilDiv(nanoTime - System.nanoTime(), 1_000_000)) : Long.MAX_VALUE;
    }

    /**
     * Returns whether the time is up.
     *
     * @return true once the deadline has passed
     */
    public boolean expired() {
        return limited && nanoTime - System.nanoTime() <= 0;
    }
}
