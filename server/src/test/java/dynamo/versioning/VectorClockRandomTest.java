package dynamo.versioning;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.OptionalLong;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Random histories of one key on three nodes. A version may be dropped only if the writer of a newer version had seen
 * it (FR-010, DU-12).
 */
class VectorClockRandomTest {
    private static final int RUNS = 5_000;
    private static final int STEPS = 40;

    @Test
    void dropsAVersionOnlyWhenANewerWriterHadSeenIt() {
        for (int seed = 0; seed < RUNS; seed++) {
            new History(seed).run();
        }
    }

    /** A write, and every earlier write that its writer had seen. */
    private record Write(int number, ObjectVersion version, BitSet seen) {}

    /** What a client got back from a read or a write. */
    private record Seen(VectorClock context, BitSet writes) {}

    private static final class Node {
        private final UUID id;
        private long run = 1;
        private AtomicLong next = new AtomicLong(1);
        private OptionalLong firstContinuable = OptionalLong.of(1);
        private VersionSet stored = VersionSet.empty();
        private VersionSet onDisk = VersionSet.empty();

        Node(int number) {
            this.id = new UUID(0, number);
        }
    }

    private static final class History {
        private final int seed;
        private final Random random;
        private final List<Node> nodes = List.of(new Node(1), new Node(2), new Node(3));
        private final List<Write> writes = new ArrayList<>();
        private final List<Seen> contexts = new ArrayList<>();

        History(int seed) {
            this.seed = seed;
            this.random = new Random(seed);
            contexts.add(new Seen(VectorClock.empty(), new BitSet()));
        }

        void run() {
            for (int step = 0; step < STEPS; step++) {
                Node node = nodes.get(random.nextInt(nodes.size()));
                switch (random.nextInt(10)) {
                    case 0, 1, 2 -> write(node);
                    case 3, 4 -> read(node, nodes.get(random.nextInt(nodes.size())));
                    case 5, 6 -> sendOneVersion(node, nodes.get(random.nextInt(nodes.size())));
                    case 7 -> node.onDisk = node.stored;
                    case 8 -> crash(node);
                    default -> loseData(node);
                }
            }
            checkEveryPair();
        }

        private void write(Node node) {
            // Contexts are never thrown away, so many are out of date. The first one is empty.
            Seen from = contexts.get(random.nextInt(contexts.size()));
            VectorClock clock = ClockAdvancer.advance(
                    from.context(), node.stored, node.id, node.run, node.firstContinuable, node.next::getAndIncrement);
            int number = writes.size();
            ObjectVersion version = new ObjectVersion(clock, ByteBuffer.allocate(4).putInt(number).array());
            writes.add(new Write(number, version, (BitSet) from.writes().clone()));
            node.stored = node.stored.add(version);
            BitSet seen = (BitSet) from.writes().clone();
            seen.set(number);
            contexts.add(new Seen(clock, seen));
        }

        private void read(Node one, Node two) {
            VersionSet result = one.stored.addAll(two.stored);
            BitSet seen = new BitSet();
            for (ObjectVersion version : result.versions()) {
                Write write = writes.get(ByteBuffer.wrap(version.value()).getInt());
                seen.or(write.seen());
                seen.set(write.number());
            }
            contexts.add(new Seen(result.clock(), seen));
        }

        /** Nodes do not always send all versions together, so the others may be lost on the way. */
        private void sendOneVersion(Node from, Node to) {
            List<ObjectVersion> versions = from.stored.versions();
            if (!versions.isEmpty()) {
                to.stored = to.stored.add(versions.get(random.nextInt(versions.size())));
            }
        }

        private void crash(Node node) {
            node.stored = node.onDisk;
            node.run++;
            node.next = new AtomicLong(1);
            node.firstContinuable = OptionalLong.of(1);
        }

        private void loseData(Node node) {
            node.stored = VersionSet.empty();
            node.onDisk = VersionSet.empty();
            node.firstContinuable = OptionalLong.of(node.next.get());
        }

        private void checkEveryPair() {
            for (Write older : writes) {
                for (Write newer : writes) {
                    if (older == newer) {
                        continue;
                    }
                    VectorClock.Order order = older.version().clock().order(newer.version().clock());
                    boolean dropped = order == VectorClock.Order.OLDER || order == VectorClock.Order.EQUAL;
                    assertEquals(newer.seen().get(older.number()), dropped,
                            "seed " + seed + ": " + older + " against " + newer);
                }
            }
        }
    }
}
