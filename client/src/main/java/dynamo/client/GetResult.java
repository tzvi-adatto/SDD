package dynamo.client;

import java.util.List;

/**
 * What a key holds.
 *
 * @param values one value, or several if clients wrote at the same time, in no particular order
 * @param context covers all the values; a {@code put} with it replaces all of them
 */
public record GetResult(List<byte[]> values, Context context) {
    /**
     * Copies the list, so the result never changes.
     *
     * @param values the values
     * @param context covers all the values
     */
    public GetResult {
        values = List.copyOf(values);
    }

    /**
     * Returns whether the application has to merge.
     *
     * @return true if there is more than one value
     */
    public boolean hasConflict() {
        return values.size() > 1;
    }
}
