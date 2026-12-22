package dynamo.storage;

import dynamo.ring.RingPosition;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;

/**
 * Size-tiered compaction (design §2.4): merges files of similar size into one larger file. A version is dropped only if
 * VersionSet drops it, so concurrent versions are always kept.
 */
final class Compactor {
    private static final RingPosition START = new RingPosition(0, 0);

    private Compactor() {}

    /**
     * Picks the files to merge next.
     *
     * @param files the files in use
     * @param count how many files of similar size trigger a merge
     * @return the smallest group of at least {@code count} files within 2× of each other, or an empty list
     */
    static List<SortedFile> pick(List<SortedFile> files, int count) {
        List<SortedFile> bySize = new ArrayList<>(files);
        bySize.sort(Comparator.comparingLong(SortedFile::sizeBytes));
        for (int start = 0; start + count <= bySize.size(); start++) {
            long limit = 2 * bySize.get(start).sizeBytes();
            int end = start;
            while (end < bySize.size() && bySize.get(end).sizeBytes() <= limit) {
                end++;
            }
            if (end - start >= count) {
                return bySize.subList(start, end);
            }
        }
        return List.of();
    }

    /**
     * Merges files into a new one.
     *
     * @param inputs the files to merge, which stay unchanged
     * @param output where to write the new file
     * @return the new file
     * @throws IOException if reading or writing fails
     */
    static SortedFile merge(List<SortedFile> inputs, Path output) throws IOException {
        List<SortedFile.EntryReader> readers = new ArrayList<>();
        long entries = 0;
        for (SortedFile input : inputs) {
            readers.add(input.read(START, null));
            entries += input.entries();
        }
        try (Scan scan = new Scan(List.of(), readers, () -> { })) {
            return SortedFile.write(output, new Iterator<>() {
                @Override
                public boolean hasNext() {
                    return scan.hasNext();
                }

                @Override
                public Entry next() {
                    try {
                        return scan.next();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            }, entries);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }
}
