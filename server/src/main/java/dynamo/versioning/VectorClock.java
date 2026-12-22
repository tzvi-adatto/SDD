package dynamo.versioning;

import dynamo.util.ByteReader;
import dynamo.util.ByteWriter;
import java.util.Collections;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Records which writes a version is based on (design §3, §4). It maps entries to counters, and a missing entry counts as
 * 0. Clocks never change after they are created, and entries are never dropped (DU-14).
 */
public final class VectorClock {
    /** How one clock relates to another. */
    public enum Order {
        /** Every counter is the same. */
        EQUAL,
        /** The other clock covers this one, so this version can be dropped. */
        OLDER,
        /** This clock covers the other one. */
        NEWER,
        /** Neither covers the other, so both versions are kept. */
        CONCURRENT
    }

    private static final VectorClock EMPTY = new VectorClock(new TreeMap<>());

    private final TreeMap<ClockEntryId, Long> entries;

    private VectorClock(TreeMap<ClockEntryId, Long> entries) {
        this.entries = entries;
    }

    /**
     * Returns the clock with no entries, which stands for "new key" in a context.
     *
     * @return the empty clock
     */
    public static VectorClock empty() {
        return EMPTY;
    }

    /**
     * Creates a clock.
     *
     * @param entries the counter of each entry
     * @return the clock
     * @throws IllegalArgumentException if a counter is below 1
     */
    public static VectorClock of(Map<ClockEntryId, Long> entries) {
        entries.values().forEach(VectorClock::checkCounter);
        return new VectorClock(new TreeMap<>(entries));
    }

    /**
     * Returns the counter of one entry.
     *
     * @param id the entry
     * @return its counter, or 0 if this clock does not have it
     */
    public long counter(ClockEntryId id) {
        return entries.getOrDefault(id, 0L);
    }

    /**
     * Returns every entry with its counter.
     *
     * @return a sorted map that cannot be changed
     */
    public SortedMap<ClockEntryId, Long> entries() {
        return Collections.unmodifiableSortedMap(entries);
    }

    /**
     * Returns the number of entries.
     *
     * @return 0 for the empty clock
     */
    public int size() {
        return entries.size();
    }

    /**
     * Compares two clocks.
     *
     * @param other the clock to compare with
     * @return how this clock relates to {@code other}
     */
    public Order order(VectorClock other) {
        boolean lower = isLowerSomewhere(other);
        boolean higher = other.isLowerSomewhere(this);
        if (lower) {
            return higher ? Order.CONCURRENT : Order.OLDER;
        }
        return higher ? Order.NEWER : Order.EQUAL;
    }

    private boolean isLowerSomewhere(VectorClock other) {
        for (Map.Entry<ClockEntryId, Long> entry : other.entries.entrySet()) {
            if (counter(entry.getKey()) < entry.getValue()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns a copy with one entry set.
     *
     * @param id the entry
     * @param counter its new counter, at least 1
     * @return the new clock
     */
    public VectorClock with(ClockEntryId id, long counter) {
        TreeMap<ClockEntryId, Long> copy = new TreeMap<>(entries);
        copy.put(id, checkCounter(counter));
        return new VectorClock(copy);
    }

    /**
     * Returns the smallest clock that covers both clocks.
     *
     * @param other the other clock
     * @return a clock with the highest counter of each entry
     */
    public VectorClock merge(VectorClock other) {
        TreeMap<ClockEntryId, Long> copy = new TreeMap<>(entries);
        other.entries.forEach((id, counter) -> copy.merge(id, counter, Math::max));
        return new VectorClock(copy);
    }

    /**
     * Writes the clock in binary form.
     *
     * @param writer where to write it
     */
    public void writeTo(ByteWriter writer) {
        writer.int32(entries.size());
        entries.forEach((id, counter) -> writer
                .uuid(id.nodeId()).int64(id.runNumber()).int64(id.entryNumber()).int64(counter));
    }

    /**
     * Reads a clock written by {@link #writeTo}.
     *
     * @param reader where to read it
     * @return the clock
     * @throws IllegalArgumentException if the data is damaged
     */
    public static VectorClock readFrom(ByteReader reader) {
        TreeMap<ClockEntryId, Long> entries = new TreeMap<>();
        reader.list(() -> {
            ClockEntryId id = new ClockEntryId(reader.uuid(), reader.int64(), reader.int64());
            if (!entries.isEmpty() && entries.lastKey().compareTo(id) >= 0) {
                throw new IllegalArgumentException("Clock entries are repeated or out of order");
            }
            return entries.put(id, checkCounter(reader.int64()));
        });
        return new VectorClock(entries);
    }

    private static long checkCounter(long counter) {
        if (counter < 1) {
            throw new IllegalArgumentException("A clock counter starts at 1, not " + counter);
        }
        return counter;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof VectorClock clock && entries.equals(clock.entries);
    }

    @Override
    public int hashCode() {
        return entries.hashCode();
    }

    @Override
    public String toString() {
        return entries.toString();
    }
}
