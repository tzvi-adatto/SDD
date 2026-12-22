package dynamo.storage;

import dynamo.ring.Key;
import dynamo.versioning.VersionSet;
import java.io.IOException;
import java.util.Iterator;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Reads entries from several sources in key order. Each key appears once, with its versions from every source combined.
 * A scan shows the data as it was at some moment after it started. It must be closed. Used by one thread.
 */
public final class Scan implements AutoCloseable {
    private final PriorityQueue<Source> sources;
    private final Runnable onClose;

    /** One sorted input, positioned at its next entry. */
    private interface Source {
        Entry peek();

        void advance() throws IOException;
    }

    Scan(List<Iterator<Entry>> memtables, List<SortedFile.EntryReader> files, Runnable onClose) {
        this.onClose = onClose;
        this.sources = new PriorityQueue<>(
                Math.max(1, memtables.size() + files.size()), (a, b) -> a.peek().key().compareTo(b.peek().key()));
        memtables.forEach(items -> add(new Source() {
            private Entry next = items.hasNext() ? items.next() : null;

            @Override
            public Entry peek() {
                return next;
            }

            @Override
            public void advance() {
                next = items.hasNext() ? items.next() : null;
            }
        }));
        files.forEach(file -> add(new Source() {
            @Override
            public Entry peek() {
                return file.peek();
            }

            @Override
            public void advance() throws IOException {
                file.advance();
            }
        }));
    }

    private void add(Source source) {
        if (source.peek() != null) {
            sources.add(source);
        }
    }

    /**
     * Returns whether there is another entry.
     *
     * @return false at the end
     */
    public boolean hasNext() {
        return !sources.isEmpty();
    }

    /**
     * Reads the next entry.
     *
     * @return the entry
     * @throws CorruptDataException if a checksum fails
     * @throws IOException if reading fails
     */
    public Entry next() throws IOException {
        Key key = sources.element().peek().key();
        VersionSet versions = VersionSet.empty();
        while (!sources.isEmpty() && sources.peek().peek().key().equals(key)) {
            Source source = sources.poll();
            versions = versions.addAll(source.peek().versions());
            source.advance();
            add(source);
        }
        return new Entry(key, versions);
    }

    /** Lets replaced files be deleted. */
    @Override
    public void close() {
        onClose.run();
    }
}
