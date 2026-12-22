package dynamo.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.ring.Key;
import dynamo.versioning.ClockEntryId;
import dynamo.versioning.ObjectVersion;
import dynamo.versioning.VectorClock;
import dynamo.versioning.VersionSet;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The storage engine in design §2.4, checked against a simple in-memory model. */
class StorageEngineTest {
    private static final ClockEntryId A = new ClockEntryId(new UUID(0, 1), 1, 1);
    private static final ClockEntryId B = new ClockEntryId(new UUID(0, 2), 1, 1);

    private final AtomicInteger flushes = new AtomicInteger();
    private final AtomicInteger compactions = new AtomicInteger();

    @TempDir
    private Path folder;

    @Test
    void behavesLikeAMapThroughFlushesCompactionsAndRestarts() throws Exception {
        for (int seed = 0; seed < 5; seed++) {
            Random random = new Random(seed);
            Path data = folder.resolve("run-" + seed);
            TreeMap<Key, VersionSet> model = new TreeMap<>();
            StorageEngine engine = open(data, 20_000);
            for (int step = 0; step < 6_000; step++) {
                Key key = key(random.nextInt(300));
                switch (random.nextInt(100)) {
                    case 0 -> engine.flush();
                    case 1 -> {
                        if (random.nextInt(10) == 0) {
                            engine.close();
                            engine = open(data, 20_000);
                        }
                    }
                    case 2 -> checkScan(engine, model, random.nextInt(16));
                    default -> {
                        if (random.nextBoolean()) {
                            VersionSet versions = randomVersions(random);
                            engine.put(key, versions);
                            model.merge(key, versions, VersionSet::addAll);
                        } else {
                            assertEquals(model.getOrDefault(key, VersionSet.empty()), engine.get(key));
                        }
                    }
                }
            }
            engine.flush();
            engine.awaitIdle();
            for (int i = 0; i < 300; i++) {
                assertEquals(model.getOrDefault(key(i), VersionSet.empty()), engine.get(key(i)));
            }
            for (int token = 0; token < 16; token++) {
                checkScan(engine, model, token);
            }
            assertTrue(engine.fileCount() < 12, "compaction keeps the number of files small: " + engine.fileCount());
            engine.close();
        }
        assertTrue(flushes.get() > 50, "flushes: " + flushes);
        assertTrue(compactions.get() > 10, "compactions: " + compactions);
    }

    @Test
    void keepsConcurrentVersionsFromDifferentFiles() throws Exception {
        try (StorageEngine engine = open(folder, 1 << 20)) {
            Key key = key(1);
            ObjectVersion base = version(Map.of(A, 1L), 1);
            ObjectVersion left = version(Map.of(A, 2L), 2);
            ObjectVersion right = version(Map.of(A, 1L, B, 1L), 3);
            for (ObjectVersion version : List.of(base, left, right, base)) {
                engine.put(key, VersionSet.of(version));
                engine.flush();
            }
            assertEquals(VersionSet.of(left, right), engine.get(key));
            engine.awaitIdle();
            assertEquals(1, engine.fileCount(), "four similar files become one");
            assertEquals(VersionSet.of(left, right), engine.get(key));
        }
    }

    @Test
    void cleansUpLeftoversAndKeepsFlushedData() throws Exception {
        try (StorageEngine engine = open(folder, 1 << 20)) {
            engine.put(key(1), VersionSet.of(version(Map.of(A, 1L), 1)));
        }
        Path leftover = Files.write(folder.resolve("00009999.sorted"), new byte[] {1, 2, 3});
        Path unfinished = Files.write(folder.resolve("files.json.tmp"), new byte[] {1});

        try (StorageEngine engine = open(folder, 1 << 20)) {
            assertEquals(1, engine.get(key(1)).versions().size(), "closing writes the memtable to disk");
            assertFalse(Files.exists(leftover));
            assertFalse(Files.exists(unfinished));
        }
    }

    @Test
    void damagedBlocksAreNeverReturned() throws Exception {
        try (StorageEngine engine = open(folder, 1 << 20)) {
            for (int i = 0; i < 100; i++) {
                engine.put(key(i), VersionSet.of(version(Map.of(A, 1L), i)));
            }
        }
        Path file;
        try (Stream<Path> files = Files.list(folder)) {
            file = files.filter(path -> path.toString().endsWith(".sorted")).findFirst().orElseThrow();
        }
        byte[] bytes = Files.readAllBytes(file);
        bytes[40] ^= 1;
        Files.write(file, bytes);

        try (StorageEngine engine = open(folder, 1 << 20)) {
            int failed = 0;
            for (int i = 0; i < 100; i++) {
                try {
                    assertEquals(i, ByteBuffer.wrap(engine.get(key(i)).versions().getFirst().value()).getInt());
                } catch (CorruptDataException e) {
                    failed++;
                }
            }
            assertTrue(failed > 0);
        }
        bytes[bytes.length - 20] ^= 1;
        Files.write(file, bytes);
        assertThrows(CorruptDataException.class, () -> open(folder, 1 << 20), "a damaged footer");
    }

    @Test
    void handlesLargeValuesAndEmptyOnes() throws Exception {
        try (StorageEngine engine = open(folder, 1 << 20)) {
            byte[] large = new byte[1 << 20];
            new Random(1).nextBytes(large);
            engine.put(key(1), VersionSet.of(new ObjectVersion(VectorClock.of(Map.of(A, 1L)), large)));
            engine.put(key(2), VersionSet.of(new ObjectVersion(VectorClock.of(Map.of(A, 1L)), new byte[0])));
            engine.flush();
            assertEquals(large.length, engine.get(key(1)).versions().getFirst().value().length);
            assertEquals(0, engine.get(key(2)).versions().getFirst().value().length);
        }
    }

    @Test
    void readsAndWritesWorkDuringFlushesAndCompactions() throws Exception {
        try (StorageEngine engine = open(folder, 50_000)) {
            AtomicReference<Throwable> problem = new AtomicReference<>();
            AtomicBoolean done = new AtomicBoolean();
            List<Thread> readers = new ArrayList<>();
            Map<Integer, Long> written = new java.util.concurrent.ConcurrentHashMap<>();
            for (int r = 0; r < 4; r++) {
                int seed = r;
                readers.add(Thread.ofVirtual().start(() -> {
                    Random random = new Random(seed);
                    try {
                        while (!done.get()) {
                            int number = random.nextInt(200);
                            long atLeast = written.getOrDefault(number, 0L);
                            long found = engine.get(key(number)).clock().counter(A);
                            assertTrue(found >= atLeast, "an acknowledged write is never missing");
                        }
                    } catch (Throwable e) {
                        problem.set(e);
                    }
                }));
            }
            Random random = new Random(9);
            for (long counter = 1; counter <= 20_000 && problem.get() == null; counter++) {
                int number = random.nextInt(200);
                engine.put(key(number), VersionSet.of(version(Map.of(A, counter), number)));
                written.put(number, counter);
            }
            done.set(true);
            for (Thread reader : readers) {
                reader.join();
            }
            if (problem.get() != null) {
                throw new AssertionError(problem.get());
            }
            assertTrue(compactions.get() > 2, "compactions: " + compactions);
        }
    }

    private static void checkScan(StorageEngine engine, TreeMap<Key, VersionSet> model, int token) throws IOException {
        Map<Key, VersionSet> found = new TreeMap<>();
        Key previous = null;
        try (Scan scan = engine.scan(token, 16)) {
            while (scan.hasNext()) {
                Entry entry = scan.next();
                assertTrue(previous == null || previous.compareTo(entry.key()) < 0, "keys come in order, each once");
                previous = entry.key();
                found.put(entry.key(), entry.versions());
            }
        }
        Map<Key, VersionSet> expected = new TreeMap<>(model);
        expected.keySet().removeIf(key -> key.position().token(16) != token);
        assertEquals(expected, found);
    }

    private StorageEngine open(Path data, long memtableBytes) throws IOException {
        return StorageEngine.open(data, memtableBytes, 4, new StorageEngine.Listener() {
            @Override
            public void flushed() {
                flushes.incrementAndGet();
            }

            @Override
            public void compacted() {
                compactions.incrementAndGet();
            }

            @Override
            public void failed(String work, Exception problem) {
                throw new AssertionError(work, problem);
            }
        });
    }

    private static VersionSet randomVersions(Random random) {
        long a = random.nextInt(40);
        long b = 1 + random.nextInt(40);
        Map<ClockEntryId, Long> clock = a == 0 ? Map.of(B, b) : Map.of(A, a, B, b);
        // Versions with the same clock are the same version, so the value follows from the clock.
        return VersionSet.of(new ObjectVersion(VectorClock.of(clock), ("" + a + "," + b).repeat(10).getBytes()));
    }

    private static ObjectVersion version(Map<ClockEntryId, Long> clock, int value) {
        return new ObjectVersion(VectorClock.of(clock), ByteBuffer.allocate(100).putInt(value).array());
    }

    private static Key key(int number) {
        return Key.of(("key-" + number).getBytes());
    }
}
