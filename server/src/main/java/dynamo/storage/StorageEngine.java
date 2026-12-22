package dynamo.storage;

import dynamo.ring.Key;
import dynamo.ring.RingPosition;
import dynamo.versioning.VersionSet;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * One node's data (design §2.4). Writes go into a memtable. A full memtable is written to a sorted file in the background,
 * and similar files are merged in the background. Writes in the memtable are lost in a crash, which is an accepted risk.
 * Many threads can use an engine at once.
 */
public final class StorageEngine implements AutoCloseable {
    /** Full memtables that may wait for the disk before writes have to wait too. This limits memory use. */
    private static final int MAX_WAITING = 4;
    private static final long RETRY_MILLIS = 1_000;

    private final FileList fileList;
    private final long memtableBytes;
    private final int compactionFiles;
    private final Listener listener;

    /** Writers hold the read side while they add to the memtable, so a switch never loses a write. */
    private final ReentrantReadWriteLock switching = new ReentrantReadWriteLock();
    /** Protects the steps that change which files are in use. */
    private final ReentrantLock filesChanging = new ReentrantLock();
    /** Protects {@link #closed} and {@link #compacting}, and tells the background threads about new work. */
    private final ReentrantLock state = new ReentrantLock();
    private final Condition changed = state.newCondition();

    private final Thread flusher;
    private final Thread compactor;
    private volatile View view;
    private boolean closed;
    private boolean compacting;

    /** Everything a read has to look at. Replaced as a whole. */
    private record View(Memtable active, List<Memtable> waiting, List<SortedFile> files) {}

    /** Hears about background work. */
    public interface Listener {
        /** A memtable was written to disk. */
        void flushed();

        /** Files were merged. */
        void compacted();

        /**
         * Background work failed and will be tried again.
         *
         * @param work what failed, {@code flush} or {@code compaction}
         * @param problem why
         */
        void failed(String work, Exception problem);
    }

    private StorageEngine(FileList fileList, List<SortedFile> files, long memtableBytes, int compactionFiles,
            Listener listener) {
        this.fileList = fileList;
        this.memtableBytes = memtableBytes;
        this.compactionFiles = compactionFiles;
        this.listener = listener;
        this.view = new View(new Memtable(), List.of(), files);
        this.flusher = Thread.ofPlatform().daemon().name("storage-flush").start(this::flushInBackground);
        this.compactor = Thread.ofPlatform().daemon().name("storage-compact").start(this::compactInBackground);
    }

    /**
     * Opens the data in a folder, or starts with an empty one. Only one engine may use a folder at a time.
     *
     * @param folder the data folder
     * @param memtableBytes the memtable size that triggers a flush
     * @param compactionFiles how many files of similar size trigger a merge
     * @param listener hears about background work
     * @return the engine
     * @throws CorruptDataException if a file's structure is damaged
     * @throws IOException if the folder cannot be used
     */
    public static StorageEngine open(Path folder, long memtableBytes, int compactionFiles, Listener listener)
            throws IOException {
        FileList.Loaded loaded = FileList.load(folder);
        List<SortedFile> files = new ArrayList<>();
        try {
            for (Path file : loaded.files()) {
                files.add(SortedFile.open(file));
            }
        } catch (IOException | RuntimeException e) {
            files.forEach(SortedFile::release);
            throw e;
        }
        return new StorageEngine(loaded.list(), List.copyOf(files), memtableBytes, compactionFiles, listener);
    }

    /**
     * Adds versions to a key. Versions that are already covered change nothing.
     *
     * @param key the key
     * @param versions the versions
     * @throws IllegalStateException if the engine is closed
     */
    public void put(Key key, VersionSet versions) {
        boolean full;
        switching.readLock().lock();
        try {
            Memtable active = view.active();
            if (active == null) {
                throw new IllegalStateException("The storage engine is closed");
            }
            active.add(key, versions);
            full = active.sizeBytes() >= memtableBytes;
        } finally {
            switching.readLock().unlock();
        }
        if (full) {
            waitForRoom();
            switchMemtable(memtableBytes);
        }
    }

    /** Waits while the disk is too far behind. */
    private void waitForRoom() {
        state.lock();
        try {
            while (view.waiting().size() >= MAX_WAITING && !closed) {
                changed.awaitUninterruptibly();
            }
        } finally {
            state.unlock();
        }
    }

    /** Starts a new memtable if the current one has at least this size and is not empty. */
    private void switchMemtable(long minimumBytes) {
        switching.writeLock().lock();
        try {
            View old = view;
            if (old.active() == null || old.active().isEmpty() || old.active().sizeBytes() < minimumBytes) {
                return;
            }
            view = new View(new Memtable(), with(old.waiting(), old.active()), old.files());
        } finally {
            switching.writeLock().unlock();
        }
        signal();
    }

    private void signal() {
        state.lock();
        try {
            changed.signalAll();
        } finally {
            state.unlock();
        }
    }

    /**
     * Finds every version stored for a key.
     *
     * @param key the key
     * @return its versions, or the empty set
     * @throws CorruptDataException if a checksum fails; damaged data is never returned
     * @throws IOException if reading fails
     */
    public VersionSet get(Key key) throws IOException {
        View current = acquire();
        try {
            VersionSet versions = current.active() == null ? VersionSet.empty() : current.active().get(key);
            for (Memtable memtable : current.waiting()) {
                versions = versions.addAll(memtable.get(key));
            }
            // Every file is checked, because concurrent versions can be in different files.
            for (SortedFile file : current.files().reversed()) {
                versions = versions.addAll(file.get(key));
            }
            return versions;
        } finally {
            current.files().forEach(SortedFile::release);
        }
    }

    /**
     * Reads every key of one token in order.
     *
     * @param token the token
     * @param q the number of tokens
     * @return the entries; the caller must close the scan
     * @throws IOException if reading fails
     */
    public Scan scan(int token, int q) throws IOException {
        int shift = Long.SIZE - Integer.numberOfTrailingZeros(q);
        RingPosition from = new RingPosition((long) token << shift, 0);
        RingPosition to = token == q - 1 ? null : new RingPosition((long) (token + 1) << shift, 0);
        View current = acquire();
        try {
            List<Iterator<Entry>> memtables = new ArrayList<>();
            if (current.active() != null) {
                memtables.add(current.active().iterator(from, to));
            }
            for (Memtable memtable : current.waiting()) {
                memtables.add(memtable.iterator(from, to));
            }
            List<SortedFile.EntryReader> readers = new ArrayList<>();
            for (SortedFile file : current.files()) {
                readers.add(file.read(from, to));
            }
            return new Scan(memtables, readers, () -> current.files().forEach(SortedFile::release));
        } catch (IOException | RuntimeException e) {
            current.files().forEach(SortedFile::release);
            throw e;
        }
    }

    /** Returns the current view with all its files in use, so that a compaction cannot close them. */
    private View acquire() {
        while (true) {
            View current = view;
            int acquired = 0;
            while (acquired < current.files().size() && current.files().get(acquired).acquire()) {
                acquired++;
            }
            if (acquired == current.files().size()) {
                return current;
            }
            // A compaction replaced the view in the meantime.
            current.files().subList(0, acquired).forEach(SortedFile::release);
            if (current == view) {
                throw new IllegalStateException("The storage engine is closed");
            }
        }
    }

    /**
     * Writes everything in memory to disk, and waits until that is done.
     *
     * @throws IllegalStateException if the engine is closed first
     */
    public void flush() {
        switchMemtable(0);
        state.lock();
        try {
            while (!view.waiting().isEmpty()) {
                if (!flusher.isAlive()) {
                    throw new IllegalStateException("The storage engine closed before it could write everything");
                }
                changed.awaitUninterruptibly();
            }
        } finally {
            state.unlock();
        }
    }

    /**
     * Returns the size of the data that is only in memory.
     *
     * @return the size in bytes
     */
    public long memoryBytes() {
        View current = view;
        long size = current.active() == null ? 0 : current.active().sizeBytes();
        for (Memtable memtable : current.waiting()) {
            size += memtable.sizeBytes();
        }
        return size;
    }

    int fileCount() {
        return view.files().size();
    }

    /** Waits until no flush or compaction is running or due. Used by tests. */
    void awaitIdle() {
        state.lock();
        try {
            while (!view.waiting().isEmpty() || compacting || !Compactor.pick(view.files(), compactionFiles).isEmpty()) {
                changed.awaitUninterruptibly();
            }
        } finally {
            state.unlock();
        }
    }

    private void flushInBackground() {
        while (true) {
            Memtable next;
            state.lock();
            try {
                while (view.waiting().isEmpty()) {
                    if (closed) {
                        return;
                    }
                    changed.awaitUninterruptibly();
                }
                next = view.waiting().getFirst();
            } finally {
                state.unlock();
            }
            try {
                SortedFile file = SortedFile.write(fileList.newFile(), next.iterator(), next.count());
                replaceFiles(List.of(), file, next);
                listener.flushed();
            } catch (IOException | RuntimeException e) {
                // The data stays in memory, so nothing is lost while the disk is full, for example.
                listener.failed("flush", e);
                if (retryLater()) {
                    return;
                }
            }
            signal();
        }
    }

    private void compactInBackground() {
        while (true) {
            List<SortedFile> inputs;
            state.lock();
            try {
                compacting = false;
                changed.signalAll();
                while ((inputs = Compactor.pick(view.files(), compactionFiles)).isEmpty() && !closed) {
                    changed.awaitUninterruptibly();
                }
                if (closed) {
                    return;
                }
                compacting = true;
            } finally {
                state.unlock();
            }
            try {
                replaceFiles(inputs, Compactor.merge(inputs, fileList.newFile()), null);
                listener.compacted();
            } catch (IOException | RuntimeException e) {
                listener.failed("compaction", e);
                if (retryLater()) {
                    return;
                }
            }
        }
    }

    /** Puts a new file into use instead of some old ones, or instead of a memtable. */
    private void replaceFiles(List<SortedFile> old, SortedFile added, Memtable flushed) throws IOException {
        filesChanging.lock();
        try {
            List<SortedFile> files = new ArrayList<>(view.files());
            files.removeAll(old);
            files.add(added);
            try {
                fileList.replace(files);
            } catch (IOException e) {
                added.deleteWhenUnused();
                added.release();
                throw e;
            }
            switching.writeLock().lock();
            try {
                List<Memtable> waiting = new ArrayList<>(view.waiting());
                waiting.remove(flushed);
                view = new View(view.active(), List.copyOf(waiting), List.copyOf(files));
            } finally {
                switching.writeLock().unlock();
            }
        } finally {
            filesChanging.unlock();
        }
        old.forEach(SortedFile::deleteWhenUnused);
        old.forEach(SortedFile::release);
    }

    /** Waits before another try. Returns true if the engine was closed. */
    private boolean retryLater() {
        state.lock();
        try {
            long left = RETRY_MILLIS * 1_000_000;
            while (left > 0 && !closed) {
                left = changed.awaitNanos(left);
            }
            return closed;
        } catch (InterruptedException e) {
            return true;
        } finally {
            state.unlock();
        }
    }

    private static <T> List<T> with(List<T> items, T last) {
        List<T> all = new ArrayList<>(items);
        all.add(last);
        return List.copyOf(all);
    }

    /** Writes everything in memory to disk, then stops. Data that cannot be written is lost, as in a crash. */
    @Override
    public void close() {
        switching.writeLock().lock();
        try {
            View old = view;
            if (old.active() == null) {
                return;
            }
            view = new View(null, old.active().isEmpty() ? old.waiting() : with(old.waiting(), old.active()), old.files());
        } finally {
            switching.writeLock().unlock();
        }
        state.lock();
        try {
            closed = true;
            changed.signalAll();
        } finally {
            state.unlock();
        }
        join(flusher);
        join(compactor);
        signal();
        view.files().forEach(SortedFile::release);
    }

    private static void join(Thread thread) {
        boolean interrupted = false;
        while (true) {
            try {
                thread.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
