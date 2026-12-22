package dynamo.versioning;

import java.util.Comparator;
import java.util.UUID;

/**
 * Names a vector clock entry and the node that created it. An ID is never reused (design §3, DU-12).
 *
 * @param nodeId the node that created the entry
 * @param runNumber that node's run number at the time, which goes up every time the node starts
 * @param entryNumber goes up with each entry the node creates in one run, starting at 1
 */
public record ClockEntryId(UUID nodeId, long runNumber, long entryNumber) implements Comparable<ClockEntryId> {
    private static final Comparator<ClockEntryId> ORDER = Comparator.comparing(ClockEntryId::nodeId)
            .thenComparingLong(ClockEntryId::runNumber)
            .thenComparingLong(ClockEntryId::entryNumber);

    /** Orders by node, then run, then entry number. The order has no meaning beyond being the same everywhere. */
    @Override
    public int compareTo(ClockEntryId other) {
        return ORDER.compare(this, other);
    }

    @Override
    public String toString() {
        return nodeId.toString().substring(0, 8) + "." + runNumber + "." + entryNumber;
    }
}
