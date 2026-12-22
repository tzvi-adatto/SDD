package dynamo.versioning;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dynamo.util.ByteReader;
import dynamo.util.ByteWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The three VersionSet rules in data-model.md. */
class VersionSetTest {
    private static final ClockEntryId A = new ClockEntryId(new UUID(0, 1), 1, 1);
    private static final ClockEntryId B = new ClockEntryId(new UUID(0, 2), 1, 1);
    private static final ClockEntryId C = new ClockEntryId(new UUID(0, 3), 1, 1);

    @Test
    void keepsConcurrentVersionsAndDropsOlderOnes() {
        ObjectVersion first = version(1, Map.of(A, 1L));
        ObjectVersion left = version(2, Map.of(A, 1L, B, 1L));
        ObjectVersion right = version(3, Map.of(A, 1L, C, 1L));

        VersionSet set = VersionSet.empty().add(first).add(left).add(right);

        assertEquals(List.of(left, right), set.versions().stream().sorted((x, y) -> x.value()[0] - y.value()[0]).toList());
        assertSame(set, set.add(first), "an older version is ignored");
        assertSame(set, set.add(left), "the same version is ignored");
        assertEquals(VectorClock.of(Map.of(A, 1L, B, 1L, C, 1L)), set.clock());
    }

    @Test
    void anyOrderGivesTheSameSet() {
        Random random = new Random(7);
        for (int round = 0; round < 300; round++) {
            List<ObjectVersion> versions = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                VectorClock clock = VectorClock.of(Map.of(
                        A, 1L + random.nextInt(3), B, 1L + random.nextInt(3), C, 1L + random.nextInt(3)));
                // Versions with the same clock are the same version, so they have the same value.
                versions.add(new ObjectVersion(clock, clock.toString().getBytes()));
            }
            VersionSet expected = addAll(versions);
            for (int i = 0; i < 5; i++) {
                Collections.shuffle(versions, random);
                assertEquals(expected, addAll(versions));
                VersionSet left = addAll(versions.subList(0, 6));
                assertEquals(expected, left.addAll(addAll(versions.subList(6, 12))));
            }
        }
    }

    @Test
    void survivesEncoding() {
        VersionSet set = VersionSet.of(version(2, Map.of(A, 1L, B, 1L)), version(3, Map.of(A, 1L, C, 1L)),
                new ObjectVersion(VectorClock.of(Map.of(A, 2L)), new byte[0]));
        ByteWriter writer = new ByteWriter();
        set.writeTo(writer);

        assertEquals(set, VersionSet.readFrom(new ByteReader(writer.toByteArray())));
    }

    @Test
    void digestCoversTheClockAndTheValue() {
        byte[] digest = version(1, Map.of(A, 1L)).digest();

        assertEquals(32, digest.length);
        assertArrayEquals(digest, version(1, Map.of(A, 1L)).digest());
        assertFalse(Arrays.equals(digest, version(2, Map.of(A, 1L)).digest()));
        assertNotEquals(Arrays.toString(digest), Arrays.toString(version(1, Map.of(A, 2L)).digest()));
    }

    @Test
    void aVersionNeedsAClock() {
        assertThrows(IllegalArgumentException.class, () -> new ObjectVersion(VectorClock.empty(), new byte[1]));
    }

    private static VersionSet addAll(List<ObjectVersion> versions) {
        VersionSet set = VersionSet.empty();
        for (ObjectVersion version : versions) {
            set = set.add(version);
        }
        return set;
    }

    private static ObjectVersion version(int value, Map<ClockEntryId, Long> clock) {
        return new ObjectVersion(VectorClock.of(clock), new byte[] {(byte) value});
    }
}
