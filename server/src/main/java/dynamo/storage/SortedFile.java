package dynamo.storage;

import dynamo.ring.Key;
import dynamo.ring.RingPosition;
import dynamo.util.ByteReader;
import dynamo.util.ByteWriter;
import dynamo.versioning.VersionSet;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32C;

/**
 * A sorted file that never changes (data-model.md "Storage files"). It holds data blocks, then an index with the first key
 * of each block, then a Bloom filter, then a footer. Each part has a CRC32C checksum, which is checked on every read.
 *
 * <p>Reads and compaction can overlap, so users are counted. The file is closed, and deleted if a compaction replaced it,
 * only when nobody uses it any more.
 */
final class SortedFile {
    private static final int BLOCK_BYTES = 16 * 1024;
    private static final int CHECKSUM_BYTES = 4;
    private static final long MAGIC = 0x44594E414D4F3031L; // "DYNAMO01"
    private static final int FOOTER_BYTES = 8 + 4 + 8 + 4 + 8 + 8;

    private final Path path;
    private final FileChannel channel;
    private final long sizeBytes;
    private final long entries;
    private final List<Block> index;
    private final BloomFilter filter;
    private final AtomicInteger users = new AtomicInteger(1);
    private volatile boolean deleteWhenUnused;

    private record Block(Key firstKey, long offset, int length) {}

    private SortedFile(Path path, FileChannel channel, long sizeBytes, long entries, List<Block> index,
            BloomFilter filter) {
        this.path = path;
        this.channel = channel;
        this.sizeBytes = sizeBytes;
        this.entries = entries;
        this.index = index;
        this.filter = filter;
    }

    /**
     * Writes a new file and opens it. It is safely on disk when this returns.
     *
     * @param path the file to create
     * @param items the entries in key order, at least one, each key once
     * @param expected about how many entries there are, used to size the Bloom filter
     * @throws IOException if writing fails; an incomplete file may be left behind
     */
    static SortedFile write(Path path, Iterator<Entry> items, long expected) throws IOException {
        try (FileChannel out = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE)) {
            BloomFilter filter = new BloomFilter(expected);
            ByteWriter index = new ByteWriter();
            ByteWriter block = new ByteWriter();
            Key firstKey = null;
            long offset = 0;
            long count = 0;
            while (items.hasNext()) {
                Entry entry = items.next();
                if (firstKey == null) {
                    firstKey = entry.key();
                }
                block.bytes(entry.key().bytes());
                entry.versions().writeTo(block);
                filter.add(entry.key().position());
                count++;
                if (block.size() >= BLOCK_BYTES || !items.hasNext()) {
                    index.bytes(firstKey.bytes()).int64(offset).int32(block.size());
                    offset += writeChecked(out, block.toByteArray());
                    block = new ByteWriter();
                    firstKey = null;
                }
            }
            byte[] indexBytes = index.toByteArray();
            byte[] filterBytes = filter.toBytes();
            byte[] footer = new ByteWriter().int64(offset).int32(indexBytes.length)
                    .int64(offset + indexBytes.length + CHECKSUM_BYTES).int32(filterBytes.length)
                    .int64(count).int64(MAGIC).toByteArray();
            writeChecked(out, indexBytes);
            writeChecked(out, filterBytes);
            writeChecked(out, footer);
            out.force(true);
        }
        return open(path);
    }

    private static int writeChecked(FileChannel out, byte[] data) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(data.length + CHECKSUM_BYTES).put(data).putInt(checksum(data)).flip();
        while (buffer.hasRemaining()) {
            out.write(buffer);
        }
        return buffer.limit();
    }

    private static int checksum(byte[] data) {
        CRC32C crc = new CRC32C();
        crc.update(data);
        return (int) crc.getValue();
    }

    /**
     * Opens a file and reads its index and Bloom filter into memory.
     *
     * @throws CorruptDataException if the footer, index, or filter is damaged
     * @throws IOException if the file cannot be read
     */
    static SortedFile open(Path path) throws IOException {
        FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
        try {
            long size = channel.size();
            ByteReader footer = new ByteReader(
                    readChecked(path, channel, size - FOOTER_BYTES - CHECKSUM_BYTES, FOOTER_BYTES));
            long indexOffset = footer.int64();
            int indexLength = footer.int32();
            long filterOffset = footer.int64();
            int filterLength = footer.int32();
            long entries = footer.int64();
            if (footer.int64() != MAGIC) {
                throw new CorruptDataException(path.getFileName() + " is not a data file");
            }
            ByteReader indexReader = new ByteReader(readChecked(path, channel, indexOffset, indexLength));
            List<Block> index = new ArrayList<>();
            while (indexReader.hasMore()) {
                index.add(new Block(Key.of(indexReader.bytes()), indexReader.int64(), indexReader.int32()));
            }
            BloomFilter filter = new BloomFilter(ByteBuffer.wrap(readChecked(path, channel, filterOffset, filterLength)));
            return new SortedFile(path, channel, size, entries, index, filter);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    private static byte[] readChecked(Path path, FileChannel channel, long offset, int length) throws IOException {
        if (offset < 0 || length < 0) {
            throw new CorruptDataException(path.getFileName() + " is cut off");
        }
        ByteBuffer buffer = ByteBuffer.allocate(length + CHECKSUM_BYTES);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, offset + buffer.position()) < 0) {
                throw new CorruptDataException(path.getFileName() + " is cut off");
            }
        }
        byte[] data = new byte[length];
        buffer.flip().get(data);
        if (buffer.getInt() != checksum(data)) {
            throw new CorruptDataException("A checksum failed in " + path.getFileName() + " at byte " + offset);
        }
        return data;
    }

    /** Finds a key's versions, or returns the empty set. */
    VersionSet get(Key key) throws IOException {
        if (!filter.mayContain(key.position())) {
            return VersionSet.empty();
        }
        int block = lastBlockStartingAtOrBefore(key);
        if (block < 0) {
            return VersionSet.empty();
        }
        ByteReader reader = readBlock(block);
        while (reader.hasMore()) {
            boolean found = java.util.Arrays.equals(reader.bytes(), key.bytes());
            VersionSet versions = VersionSet.readFrom(reader);
            if (found) {
                return versions;
            }
        }
        return VersionSet.empty();
    }

    private int lastBlockStartingAtOrBefore(Key key) {
        int low = 0;
        int high = index.size() - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            if (index.get(middle).firstKey().compareTo(key) <= 0) {
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return high;
    }

    private ByteReader readBlock(int number) throws IOException {
        Block block = index.get(number);
        return new ByteReader(readChecked(path, channel, block.offset(), block.length()));
    }

    /** Returns the entries from one position up to, but not including, another. Null means the end of the ring. */
    EntryReader read(RingPosition from, RingPosition to) throws IOException {
        return new EntryReader(from, to);
    }

    /** Reads entries in order. Unlike an iterator, it can throw an {@link IOException}. */
    final class EntryReader {
        private final RingPosition to;
        private int nextBlock;
        private ByteReader block;
        private Entry next;

        private EntryReader(RingPosition from, RingPosition to) throws IOException {
            this.to = to;
            this.nextBlock = Math.max(0, lastBlockStartingAtOrBefore(Key.lowestAt(from)));
            do {
                advance();
            } while (next != null && next.key().position().compareTo(from) < 0);
        }

        /** Returns the next entry without moving on, or null at the end. */
        Entry peek() {
            return next;
        }

        void advance() throws IOException {
            while (block == null || !block.hasMore()) {
                if (nextBlock >= index.size()) {
                    next = null;
                    return;
                }
                block = readBlock(nextBlock++);
            }
            Key key = Key.of(block.bytes());
            VersionSet versions = VersionSet.readFrom(block);
            next = to != null && key.position().compareTo(to) >= 0 ? null : new Entry(key, versions);
        }
    }

    String name() {
        return path.getFileName().toString();
    }

    long sizeBytes() {
        return sizeBytes;
    }

    long entries() {
        return entries;
    }

    /** Starts using the file. Returns false if it was already closed. */
    boolean acquire() {
        int count;
        do {
            count = users.get();
            if (count == 0) {
                return false;
            }
        } while (!users.compareAndSet(count, count + 1));
        return true;
    }

    /** Stops using the file. The last user closes it. */
    void release() {
        if (users.decrementAndGet() > 0) {
            return;
        }
        try {
            channel.close();
            if (deleteWhenUnused) {
                Files.deleteIfExists(path);
            }
        } catch (IOException e) {
            // The file is no longer in the file list, so the next start deletes it.
        }
    }

    /** Deletes the file once nobody uses it. The engine's own use must still be released. */
    void deleteWhenUnused() {
        deleteWhenUnused = true;
    }
}
