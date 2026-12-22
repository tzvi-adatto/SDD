package dynamo.storage;

import dynamo.ring.Key;
import dynamo.ring.RingPosition;
import dynamo.versioning.VersionSet;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * The sorted in-memory map that takes every write (data-model.md "Storage files"). Many threads can use it at once. Its
 * contents are lost in a crash, because there is no write-ahead log (design §2.4).
 */
final class Memtable {
    /** A rough cost of one map entry besides its data. */
    private static final int ENTRY_OVERHEAD = 100;

    private final ConcurrentSkipListMap<Key, VersionSet> entries = new ConcurrentSkipListMap<>();
    private final LongAdder size = new LongAdder();

    /** Adds versions to a key. */
    void add(Key key, VersionSet versions) {
        while (true) {
            VersionSet old = entries.putIfAbsent(key, versions);
            if (old == null) {
                size.add(ENTRY_OVERHEAD + key.bytes().length + versions.sizeBytes());
                return;
            }
            VersionSet merged = old.addAll(versions);
            if (merged == old) {
                return;
            }
            if (entries.replace(key, old, merged)) {
                size.add(merged.sizeBytes() - old.sizeBytes());
                return;
            }
        }
    }

    VersionSet get(Key key) {
        return entries.getOrDefault(key, VersionSet.empty());
    }

    long sizeBytes() {
        return size.sum();
    }

    int count() {
        return entries.size();
    }

    boolean isEmpty() {
        return entries.isEmpty();
    }

    /** Returns every entry in key order. */
    Iterator<Entry> iterator() {
        return entries(entries);
    }

    /** Returns the entries from one position up to, but not including, another. Null means the end of the ring. */
    Iterator<Entry> iterator(RingPosition from, RingPosition to) {
        Map<Key, VersionSet> rest = entries.tailMap(Key.lowestAt(from), true);
        return entries(to == null ? rest : entries.subMap(Key.lowestAt(from), true, Key.lowestAt(to), false));
    }

    private static Iterator<Entry> entries(Map<Key, VersionSet> map) {
        Iterator<Map.Entry<Key, VersionSet>> inner = map.entrySet().iterator();
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                return inner.hasNext();
            }

            @Override
            public Entry next() {
                Map.Entry<Key, VersionSet> entry = inner.next();
                return new Entry(entry.getKey(), entry.getValue());
            }
        };
    }
}
