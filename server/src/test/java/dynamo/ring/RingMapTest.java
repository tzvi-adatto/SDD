package dynamo.ring;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/** Placement of keys, and the checks made before a map is published (design §2.2, §2.3). */
class RingMapTest {
    private static final UUID CLUSTER = new UUID(9, 9);
    private static final List<Node> FOUR = List.of(node(1), node(2), node(3), node(4));

    @Test
    void everyKeyMapsToOneTokenBeforeAndAfterQDoubles() {
        RingMap map = map(1, 16, FOUR);
        RingMap doubled = map.doubled();
        assertEquals(32, doubled.q());

        int[] perToken = new int[16];
        for (int i = 0; i < 20_000; i++) {
            Key key = Key.of(("key-" + i).getBytes(StandardCharsets.UTF_8));
            int token = map.tokenOf(key);
            int half = doubled.tokenOf(key);
            assertTrue(token >= 0 && token < 16);
            assertTrue(half == 2 * token || half == 2 * token + 1, "a token splits into 2t and 2t + 1");
            assertEquals(map.preferenceList(token), doubled.preferenceList(half), "a split moves no data");
            perToken[token]++;
        }
        for (int count : perToken) {
            assertTrue(count > 1_000 && count < 1_500, "keys are spread evenly: " + count);
        }
    }

    @Test
    void positionIsTheMd5OfTheKey() {
        // MD5("apple") = 1f3870be274f6c49b3e31a0c6728957f
        RingPosition position = Key.of("apple".getBytes(StandardCharsets.UTF_8)).position();

        assertEquals(0x1f3870be274f6c49L, position.high());
        assertEquals(0xb3e31a0c6728957fL, position.low());
        assertEquals(1, position.token(16));
        assertEquals(0x1f, position.token(256));
        assertTrue(new RingPosition(-1, 0).compareTo(position) > 0, "positions compare as unsigned numbers");
    }

    @Test
    void acceptsAGoodMap() {
        RingMap first = map(1, 16, FOUR);
        assertDoesNotThrow(() -> first.checkPublishable(null, Set.of()));
        assertDoesNotThrow(() -> next(first, tokens -> tokens).checkPublishable(first, Set.of()));
        assertDoesNotThrow(() -> new RingMap(CLUSTER, 2, 3, 1, 2, first.doubled().tokens(), FOUR)
                .checkPublishable(first, Set.of()));
    }

    @Test
    void rejectsBadMaps() {
        RingMap first = map(1, 16, FOUR);
        UUID a = id(1);
        UUID b = id(2);
        UUID c = id(3);
        UUID d = id(4);

        rejects(first, next(first, replace(0, a, b, b)), "twice");
        rejects(first, next(first, replace(0, a, b)), "copies");
        rejects(first, next(first, replace(0, a, b, c, d)), "copies");
        rejects(first, next(first, replace(0, a, b, id(77))), "member");
        rejects(first, next(first, tokens -> tokens.subList(0, 12)), "power of two");
        rejects(first, map(1, 8, FOUR), "at least 16");
        rejects(first, new RingMap(CLUSTER, 1, 3, 1, 2, first.tokens(), FOUR), "version");
        rejects(first, new RingMap(CLUSTER, 3, 3, 1, 2, first.tokens(), FOUR), "version");
        rejects(first, new RingMap(new UUID(1, 2), 2, 3, 1, 2, first.tokens(), FOUR), "cluster");
        rejects(first, new RingMap(CLUSTER, 2, 3, 2, 2, first.tokens(), FOUR), "N, W, and R");

        // Token 0 is held by 1, 2, and 3. Two new holders could make a read with R = 2 miss existing data (DU-2).
        List<Node> five = new ArrayList<>(FOUR);
        five.add(node(5));
        RingMap twoNew = new RingMap(CLUSTER, 2, 3, 1, 2, replace(0, d, id(5), a).apply(first.tokens()), five);
        rejects(first, twoNew, "new holder");
    }

    @Test
    void allowsAMissingCopyOnlyWhenItIsKnown() {
        RingMap first = map(1, 16, FOUR);
        RingMap missing = next(first, replace(5, id(1), id(2)));

        assertThrows(IllegalStateException.class, () -> missing.checkPublishable(first, Set.of()));
        assertDoesNotThrow(() -> missing.checkPublishable(first, Set.of(5)));
    }

    @Test
    void quorumsMustFitN() {
        List<TokenAssignment> tokens = map(1, 16, FOUR).tokens();
        assertThrows(IllegalArgumentException.class, () -> new RingMap(CLUSTER, 1, 3, 0, 2, tokens, FOUR));
        assertThrows(IllegalArgumentException.class, () -> new RingMap(CLUSTER, 1, 3, 1, 4, tokens, FOUR));
    }

    @Test
    void survivesJson() {
        RingMap map = map(4, 16, List.of(new Node(id(1), new HostPort("127.0.0.1", 7001), "rack-1"), node(2), node(3)));

        assertEquals(map, RingMap.fromJson(map.toJson()));
        assertThrows(IllegalArgumentException.class, () -> RingMap.fromJson("{\"version\": 1}"));
    }

    private static void rejects(RingMap previous, RingMap map, String reason) {
        IllegalStateException error =
                assertThrows(IllegalStateException.class, () -> map.checkPublishable(previous, Set.of()));
        assertTrue(error.getMessage().contains(reason), error.getMessage());
    }

    private static RingMap next(RingMap map, UnaryOperator<List<TokenAssignment>> change) {
        return new RingMap(CLUSTER, map.version() + 1, 3, 1, 2, change.apply(map.tokens()), map.members());
    }

    private static UnaryOperator<List<TokenAssignment>> replace(int token, UUID primary, UUID... replicas) {
        return tokens -> {
            List<TokenAssignment> changed = new ArrayList<>(tokens);
            changed.set(token, new TokenAssignment(primary, List.of(replicas)));
            return changed;
        };
    }

    /** Token t is held by the next three of the first nodes, starting at t. */
    private static RingMap map(long version, int q, List<Node> nodes) {
        List<TokenAssignment> tokens = new ArrayList<>();
        for (int t = 0; t < q; t++) {
            int n = nodes.size();
            tokens.add(new TokenAssignment(nodes.get(t % n).nodeId(),
                    List.of(nodes.get((t + 1) % n).nodeId(), nodes.get((t + 2) % n).nodeId())));
        }
        return new RingMap(CLUSTER, version, 3, 1, 2, tokens, nodes);
    }

    private static UUID id(int number) {
        return new UUID(0, number);
    }

    private static Node node(int number) {
        return new Node(id(number), new HostPort("127.0.0.1", 9000 + number), null);
    }
}
