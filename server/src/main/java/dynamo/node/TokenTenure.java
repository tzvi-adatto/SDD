package dynamo.node;

import dynamo.ring.Key;
import dynamo.ring.RingMap;
import java.util.Arrays;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Remembers how long this node has held each token without a break (design §3 "Updating the vector clock"). A node may
 * continue only the clock entries that it created since it last got the token, because it may have forgotten what it did
 * before. It also hands out entry numbers.
 */
public final class TokenTenure {
    private static final long NOT_HELD = 0;

    private final UUID nodeId;
    private final AtomicLong nextEntry = new AtomicLong(1);

    /** For each token, the first entry number that may be continued. Replaced as a whole. */
    private volatile long[] firstContinuable = {NOT_HELD};

    /**
     * Creates the record for a new run. No token is held until {@link #update} is called.
     *
     * @param nodeId this node
     */
    public TokenTenure(UUID nodeId) {
        this.nodeId = nodeId;
    }

    /**
     * Follows a change of the ring map. Tokens that the node still holds keep their record, also when they were split.
     * Must be called before requests use the new map.
     *
     * @param map the new map, with at least as many tokens as before
     */
    public synchronized void update(RingMap map) {
        long[] old = firstContinuable;
        long[] updated = new long[map.q()];
        int split = map.q() / old.length;
        for (int token = 0; token < updated.length; token++) {
            if (map.holds(nodeId, token)) {
                long before = old[token / split];
                updated[token] = before == NOT_HELD ? nextEntry.get() : before;
            }
        }
        firstContinuable = updated;
    }

    /**
     * Records that data of a token may be missing, so no earlier entry may be continued. Must be called before the data is
     * dropped.
     *
     * @param key any key of the token
     */
    public synchronized void interrupt(Key key) {
        long[] updated = firstContinuable.clone();
        int token = key.position().token(updated.length);
        if (updated[token] != NOT_HELD) {
            updated[token] = nextEntry.get();
            firstContinuable = updated;
        }
    }

    /**
     * Returns the first entry number that the node may still continue for a key. Call this after reading the key's stored
     * versions, so that data dropped in the meantime is noticed.
     *
     * @param key the key
     * @return the entry number, or empty if the node does not hold the key's token
     */
    public OptionalLong firstContinuable(Key key) {
        long[] current = firstContinuable;
        long first = current.length < 2 ? NOT_HELD : current[key.position().token(current.length)];
        return first == NOT_HELD ? OptionalLong.empty() : OptionalLong.of(first);
    }

    /**
     * Returns a number for a new clock entry.
     *
     * @return a different number every time in this run
     */
    public long nextEntryNumber() {
        return nextEntry.getAndIncrement();
    }

    @Override
    public String toString() {
        return Arrays.stream(firstContinuable).filter(first -> first != NOT_HELD).count() + " tokens held";
    }
}
