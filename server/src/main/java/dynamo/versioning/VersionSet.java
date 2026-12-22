package dynamo.versioning;

import dynamo.util.ByteReader;
import dynamo.util.ByteWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The versions of one key that no other version replaces (data-model.md "VersionSet"). Adding the same versions in any
 * order gives an equal set, so reads, writes, repair, transfer, and compaction can all use this one rule. A set never
 * changes; adding returns a new one.
 */
public final class VersionSet {
    private static final VersionSet EMPTY = new VersionSet(List.of());

    private final List<ObjectVersion> versions;

    private VersionSet(List<ObjectVersion> versions) {
        this.versions = versions;
    }

    /**
     * Returns the set with no versions, which means "not found".
     *
     * @return the empty set
     */
    public static VersionSet empty() {
        return EMPTY;
    }

    /**
     * Creates a set by adding versions one by one.
     *
     * @param versions the versions to add
     * @return the set
     */
    public static VersionSet of(ObjectVersion... versions) {
        VersionSet set = EMPTY;
        for (ObjectVersion version : versions) {
            set = set.add(version);
        }
        return set;
    }

    /**
     * Adds a version, and drops every version that is older than it.
     *
     * @param version the version to add
     * @return the new set, or this same set if the version is already covered
     */
    public VersionSet add(ObjectVersion version) {
        List<ObjectVersion> kept = new ArrayList<>(versions.size() + 1);
        for (ObjectVersion existing : versions) {
            switch (version.clock().order(existing.clock())) {
                case EQUAL, OLDER -> {
                    return this;
                }
                case CONCURRENT -> kept.add(existing);
                case NEWER -> { }
            }
        }
        kept.add(version);
        return new VersionSet(List.copyOf(kept));
    }

    /**
     * Adds every version of another set.
     *
     * @param other the other set
     * @return the new set, or this same set if nothing changed
     */
    public VersionSet addAll(VersionSet other) {
        if (versions.isEmpty()) {
            return other;
        }
        VersionSet set = this;
        for (ObjectVersion version : other.versions) {
            set = set.add(version);
        }
        return set;
    }

    /**
     * Returns the versions.
     *
     * @return an unchangeable list, in no particular order
     */
    public List<ObjectVersion> versions() {
        return versions;
    }

    /**
     * Returns whether there are no versions.
     *
     * @return true for the empty set
     */
    public boolean isEmpty() {
        return versions.isEmpty();
    }

    /**
     * Returns the clock that covers every version. A write with this clock as its context replaces all of them.
     *
     * @return the merged clock, which is empty for the empty set
     */
    public VectorClock clock() {
        VectorClock clock = VectorClock.empty();
        for (ObjectVersion version : versions) {
            clock = clock.merge(version.clock());
        }
        return clock;
    }

    /**
     * Estimates the space the versions take.
     *
     * @return the size in bytes
     */
    public long sizeBytes() {
        long size = 0;
        for (ObjectVersion version : versions) {
            size += version.sizeBytes();
        }
        return size;
    }

    /**
     * Writes the set in binary form.
     *
     * @param writer where to write it
     */
    public void writeTo(ByteWriter writer) {
        writer.int32(versions.size());
        versions.forEach(version -> version.writeTo(writer));
    }

    /**
     * Reads a set written by {@link #writeTo}.
     *
     * @param reader where to read it
     * @return the set
     * @throws IllegalArgumentException if the data is damaged
     */
    public static VersionSet readFrom(ByteReader reader) {
        VersionSet set = EMPTY;
        for (ObjectVersion version : reader.list(() -> ObjectVersion.readFrom(reader))) {
            set = set.add(version);
        }
        return set;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof VersionSet set && Set.copyOf(versions).equals(Set.copyOf(set.versions));
    }

    @Override
    public int hashCode() {
        return Set.copyOf(versions).hashCode();
    }

    @Override
    public String toString() {
        return versions.toString();
    }
}
