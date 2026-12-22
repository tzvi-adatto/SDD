package dynamo.versioning;

import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Chooses the clock of a new version (design §3 "Updating the vector clock", DU-12). The rule makes sure that a version
 * looks older than another one only if the writer of the other one had seen it.
 */
public final class ClockAdvancer {
    private ClockAdvancer() {}

    /**
     * Returns the clock for a new version. The coordinator must handle one write per key at a time, from reading the
     * stored versions until the new version is stored.
     *
     * @param context the clock that the client passed back, or the empty clock
     * @param stored every version of the key that this node stores
     * @param nodeId this node
     * @param runNumber this node's current run
     * @param firstContinuable the first entry number that the node may still continue for the key's token, because it has
     *     held the token's data without a break since then; empty if it may not continue any, such as for a substitute
     * @param nextEntryNumber gives a new entry number, different every time
     * @return the context's clock with one entry raised by 1, or with a new entry at 1
     */
    public static VectorClock advance(VectorClock context, VersionSet stored, UUID nodeId, long runNumber,
            OptionalLong firstContinuable, LongSupplier nextEntryNumber) {
        if (firstContinuable.isPresent()) {
            // This run's entries from that number on, newest first.
            Map<ClockEntryId, Long> own = context.entries().subMap(
                    new ClockEntryId(nodeId, runNumber, firstContinuable.getAsLong()),
                    new ClockEntryId(nodeId, runNumber, Long.MAX_VALUE)).reversed();
            VectorClock latest = own.isEmpty() ? VectorClock.empty() : stored.clock();
            for (Map.Entry<ClockEntryId, Long> entry : own.entrySet()) {
                if (latest.counter(entry.getKey()) == entry.getValue()) {
                    return context.with(entry.getKey(), entry.getValue() + 1);
                }
            }
        }
        return context.with(new ClockEntryId(nodeId, runNumber, nextEntryNumber.getAsLong()), 1);
    }
}
