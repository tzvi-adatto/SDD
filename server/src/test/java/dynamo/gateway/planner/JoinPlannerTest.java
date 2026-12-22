package dynamo.gateway.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.ring.HostPort;
import dynamo.ring.Node;
import dynamo.ring.RingMap;
import dynamo.ring.TokenAssignment;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Token placement when nodes join (design §2.3, §2.5). */
class JoinPlannerTest {
    private static final UUID CLUSTER = new UUID(9, 9);

    @Test
    void everyJoinFollowsThePublishingRules() {
        for (int seed = 0; seed < 20; seed++) {
            List<RingMap> maps = grow(33, 3, seed, null);
            RingMap previous = null;
            for (RingMap map : maps) {
                // One primary per token, no node twice, enough copies, and at most one new holder per token.
                map.checkPublishable(previous, Set.of());
                previous = map;
            }
        }
    }

    @Test
    void qDoublesAtTheSecondThirdFifthAndNinthNode() {
        List<Integer> sizes = grow(9, 3, 1, null).stream().map(RingMap::q).toList();

        assertEquals(List.of(16, 32, 64, 64, 128, 128, 128, 128, 256), sizes);
    }

    @Test
    void theNewNodeTakesItsShareOfPrimariesAndReplicas() {
        for (int seed = 0; seed < 20; seed++) {
            List<RingMap> maps = grow(33, 3, seed, null);
            for (int count = 2; count <= 33; count++) {
                RingMap map = maps.get(count - 1);
                UUID newest = map.members().getLast().nodeId();
                long primaries = map.tokens().stream().filter(token -> token.primary().equals(newest)).count();
                assertEquals(Math.round((double) map.q() / count), primaries);
                if (count > 3) {
                    long[] replicas = map.members().stream().mapToLong(node -> replicas(map, node.nodeId())).toArray();
                    long most = java.util.Arrays.stream(replicas).max().orElseThrow();
                    long least = java.util.Arrays.stream(replicas).min().orElseThrow();
                    assertTrue(most - least <= 2, "replicas are spread evenly: " + least + " to " + most);
                }
            }
        }
    }

    @Test
    void donorsStayOnWhileThereAreFewerThanNNodes() {
        List<RingMap> maps = grow(3, 3, 4, null);
        for (RingMap map : maps) {
            for (TokenAssignment token : map.tokens()) {
                assertEquals(map.members().size(), token.holders().size(), "every node holds every token");
            }
        }
    }

    @Test
    void joinsMoveNothingBetweenExistingNodes() {
        List<RingMap> maps = grow(20, 3, 5, null);
        for (int i = 3; i < maps.size(); i++) {
            RingMap before = maps.get(i - 1);
            RingMap after = maps.get(i);
            UUID newest = after.members().getLast().nodeId();
            int split = after.q() / before.q();
            for (int token = 0; token < after.q(); token++) {
                Set<UUID> added = new HashSet<>(after.tokens().get(token).holders());
                added.removeAll(before.tokens().get(token / split).holders());
                assertTrue(added.isEmpty() || added.equals(Set.of(newest)));
            }
        }
    }

    @Test
    void theSameSeedGivesTheSamePlan() {
        assertEquals(grow(12, 3, 7, null), grow(12, 3, 7, null));
        assertNotEquals(grow(12, 3, 7, null).getLast(), grow(12, 3, 8, null).getLast());
    }

    @Test
    void spreadsCopiesAcrossFailureDomains() {
        List<RingMap> maps = grow(12, 3, 2, List.of("a", "b", "c"));
        RingMap map = maps.getLast();
        long spread = map.tokens().stream().filter(token -> token.holders().stream()
                .map(id -> map.member(id).orElseThrow().failureDomain()).distinct().count() == 3).count();

        assertEquals(map.q(), spread, "nodes joined one rack at a time, so every token can use three racks");
    }

    @Test
    void worksWithOtherReplicaCounts() {
        for (int n : new int[] {1, 2, 5}) {
            RingMap previous = null;
            for (RingMap map : grow(12, n, 3, null)) {
                map.checkPublishable(previous, Set.of());
                previous = map;
            }
        }
    }

    private static long replicas(RingMap map, UUID node) {
        return map.tokens().stream().filter(token -> token.replicas().contains(node)).count();
    }

    /** Returns the map after each join. Domains are used in turn, or not at all if null. */
    private static List<RingMap> grow(int nodes, int n, long seed, List<String> domains) {
        List<RingMap> maps = new ArrayList<>();
        for (int i = 1; i <= nodes; i++) {
            String domain = domains == null ? null : domains.get(i % domains.size());
            Node node = new Node(new UUID(0, i), new HostPort("127.0.0.1", 9000 + i), domain);
            maps.add(maps.isEmpty()
                    ? JoinPlanner.firstMap(CLUSTER, n, 1, Math.min(2, n), node, 16)
                    : JoinPlanner.join(maps.getLast(), node, 16, seed * 1000 + i));
        }
        return maps;
    }
}
