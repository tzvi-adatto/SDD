package dynamo.versioning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Comparison and growth of clocks (design §3, §4, DU-12, DU-14). */
class VectorClockTest {
    private static final UUID B = new UUID(0, 0xB);
    private static final UUID C = new UUID(0, 0xC);
    private static final ClockEntryId B1 = new ClockEntryId(B, 1, 1);
    private static final ClockEntryId B2 = new ClockEntryId(B, 1, 2);
    private static final ClockEntryId C1 = new ClockEntryId(C, 1, 1);

    @Test
    void comparesOlderNewerEqualAndConcurrentClocks() {
        VectorClock first = VectorClock.of(Map.of(B1, 1L));
        VectorClock second = VectorClock.of(Map.of(B1, 2L));
        VectorClock branch = VectorClock.of(Map.of(B1, 1L, C1, 1L));

        assertEquals(VectorClock.Order.OLDER, first.order(second));
        assertEquals(VectorClock.Order.NEWER, second.order(first));
        assertEquals(VectorClock.Order.EQUAL, first.order(VectorClock.of(Map.of(B1, 1L))));
        assertEquals(VectorClock.Order.OLDER, first.order(branch), "a missing entry counts as 0");
        assertEquals(VectorClock.Order.CONCURRENT, second.order(branch));
        assertEquals(VectorClock.Order.OLDER, VectorClock.empty().order(first));
    }

    @Test
    void mergeTakesTheHighestCounterOfEachEntry() {
        VectorClock merged = VectorClock.of(Map.of(B1, 3L, C1, 1L)).merge(VectorClock.of(Map.of(B1, 2L, B2, 5L)));

        assertEquals(VectorClock.of(Map.of(B1, 3L, B2, 5L, C1, 1L)), merged);
    }

    @Test
    void countersStartAtOne() {
        assertThrows(IllegalArgumentException.class, () -> VectorClock.of(Map.of(B1, 0L)));
    }

    @Test
    @DisplayName("continues its entry when the context holds its latest counter")
    void continuesAnEntry() {
        Coordinator b = new Coordinator(B, 1);
        VectorClock first = b.write(VectorClock.empty());
        VectorClock second = b.write(first);

        assertEquals(VectorClock.of(Map.of(B1, 1L)), first);
        assertEquals(VectorClock.of(Map.of(B1, 2L)), second);
    }

    @Test
    @DisplayName("starts a new entry when the context is out of date or empty")
    void startsANewEntryForAnOldContext() {
        Coordinator b = new Coordinator(B, 1);
        VectorClock first = b.write(VectorClock.empty());
        VectorClock third = b.write(b.write(first));

        VectorClock fromOldContext = b.write(first);
        assertEquals(VectorClock.of(Map.of(B1, 1L, B2, 1L)), fromOldContext);
        assertEquals(VectorClock.Order.CONCURRENT, third.order(fromOldContext));

        VectorClock fromEmptyContext = b.write(VectorClock.empty());
        assertEquals(VectorClock.Order.CONCURRENT, third.order(fromEmptyContext));
        assertEquals(3, b.stored.versions().size(), "no write is dropped");
    }

    @Test
    @DisplayName("starts a new entry after a restart, after forgetting data, and as a substitute")
    void startsANewEntryWhenItMayHaveForgotten() {
        Coordinator b = new Coordinator(B, 1);
        VectorClock first = b.write(VectorClock.empty());

        Coordinator restarted = new Coordinator(B, 2);
        restarted.stored = b.stored;
        assertEquals(1, restarted.write(first).counter(new ClockEntryId(B, 2, 1)));

        b.firstContinuable = OptionalLong.of(b.next.get());
        assertEquals(1, b.write(first).counter(B2));

        b.firstContinuable = OptionalLong.empty();
        VectorClock latest = b.stored.clock();
        assertEquals(latest.size() + 1, b.write(latest).size());
    }

    @Test
    @DisplayName("uses the highest entry number when it could continue several")
    void continuesTheNewestEntry() {
        Coordinator b = new Coordinator(B, 1);
        VectorClock first = b.write(VectorClock.empty());
        b.write(VectorClock.empty());

        VectorClock merged = b.write(b.stored.clock());

        assertEquals(VectorClock.of(Map.of(B1, 1L, B2, 2L)), merged);
        assertEquals(VectorClock.Order.OLDER, first.order(merged));
    }

    @Test
    @DisplayName("clocks of more than 10 entries keep every entry")
    void neverDropsEntries() {
        VectorClock clock = VectorClock.empty();
        VersionSet stored = VersionSet.empty();
        for (int run = 1; run <= 25; run++) {
            Coordinator b = new Coordinator(B, run);
            b.stored = stored;
            clock = b.write(clock);
            stored = b.stored;
        }
        assertEquals(25, clock.size());
        assertEquals(1, stored.versions().size());
    }

    @Test
    @DisplayName("merging 20 concurrent versions leaves one")
    void mergesManyVersions() {
        Coordinator b = new Coordinator(B, 1);
        for (int i = 0; i < 20; i++) {
            b.write(VectorClock.empty());
        }
        assertEquals(20, b.stored.versions().size());

        b.write(b.stored.clock());

        assertEquals(1, b.stored.versions().size());
    }

    @Test
    void contextSurvivesEncodingAndRejectsDamage() {
        VectorClock clock = VectorClock.of(Map.of(B1, 3L, B2, 1L, C1, Long.MAX_VALUE));
        String text = ContextCodec.encode(clock);

        assertEquals(clock, ContextCodec.decode(text));
        assertEquals(VectorClock.empty(), ContextCodec.decode(ContextCodec.encode(VectorClock.empty())));
        assertTrue(text.matches("[A-Za-z0-9_-]+"), "safe in an HTTP header: " + text);
        for (String bad : new String[] {"", "!!!", "AQ", text + "AAAA", text.substring(0, text.length() - 4), "_" + text}) {
            assertThrows(IllegalArgumentException.class, () -> ContextCodec.decode(bad), bad);
        }
        assertFalse(text.contains("="));
    }

    /** One node writing one key, with the state that a real coordinator passes to ClockAdvancer. */
    private static final class Coordinator {
        private final UUID node;
        private final long run;
        private final AtomicLong next = new AtomicLong(1);
        private VersionSet stored = VersionSet.empty();
        private OptionalLong firstContinuable = OptionalLong.of(1);

        Coordinator(UUID node, long run) {
            this.node = node;
            this.run = run;
        }

        VectorClock write(VectorClock context) {
            VectorClock clock = ClockAdvancer.advance(context, stored, node, run, firstContinuable, next::getAndIncrement);
            stored = stored.add(new ObjectVersion(clock, "v".getBytes(StandardCharsets.UTF_8)));
            return clock;
        }
    }
}
