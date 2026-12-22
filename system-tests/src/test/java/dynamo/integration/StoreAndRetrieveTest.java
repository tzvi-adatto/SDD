package dynamo.integration;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.TestCluster;
import dynamo.client.Context;
import dynamo.client.DynamoClient;
import dynamo.client.GetResult;
import dynamo.client.InvalidRequestException;
import dynamo.client.ReadFailedException;
import dynamo.ring.Node;
import dynamo.versioning.VersionSet;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The six acceptance scenarios of User Story 1, and a cluster that is too small for its read quorum. */
class StoreAndRetrieveTest {
    private static final Duration SPREAD = Duration.ofSeconds(1);

    @Test
    void inOneProcess() throws Exception {
        try (TestCluster cluster = TestCluster.inOneProcess(3, Map.of())) {
            checkStory(cluster);
        }
    }

    @Test
    void inSeparateProcesses() throws Exception {
        try (TestCluster cluster = TestCluster.inSeparateProcesses(3, Map.of())) {
            checkStory(cluster);
        }
    }

    private static void checkStory(TestCluster cluster) throws Exception {
        try (DynamoClient client = cluster.client()) {
            // Scenario 1: put a new key, then get it.
            byte[] key = bytes("cart-1");
            Context first = client.put(key, Context.empty(), bytes("apple"));
            GetResult found = getWhenSpread(client, key, "apple");
            assertEquals(first, found.context());

            // Scenario 2: update it with the context of the get.
            client.put(key, found.context(), bytes("pear"));
            assertEquals(List.of("pear"), texts(getWhenSpread(client, key, "pear")));

            // Scenario 3: a key that was never stored.
            assertTrue(client.get(bytes("no-such-key")).isEmpty());

            // Scenario 4: too large, or no key.
            assertThrows(InvalidRequestException.class,
                    () -> client.put(bytes("big"), Context.empty(), new byte[1024 * 1024 + 1]));
            assertThrows(InvalidRequestException.class, () -> client.put(new byte[1025], Context.empty(), bytes("x")));
            assertThrows(InvalidRequestException.class, () -> client.put(new byte[0], Context.empty(), bytes("x")));
            assertTrue(client.get(bytes("big")).isEmpty());

            // Scenario 5: after a second, all N nodes hold every key.
            List<byte[]> keys = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                keys.add(bytes("key-" + i));
                client.put(keys.get(i), Context.empty(), bytes("value-" + i));
            }
            Thread.sleep(SPREAD.toMillis());
            for (int i = 0; i < keys.size(); i++) {
                List<Node> holders = cluster.preferenceList(keys.get(i));
                assertEquals(3, holders.size());
                for (Node node : holders) {
                    VersionSet held = cluster.heldBy(node, keys.get(i));
                    assertEquals(1, held.versions().size());
                    assertArrayEquals(bytes("value-" + i), held.versions().getFirst().value());
                }
            }

            // Scenario 6: a put returns a context that the next put can use.
            Context latest = client.put(bytes("chain"), Context.empty(), bytes("0"));
            for (int i = 1; i <= 50; i++) {
                latest = client.put(bytes("chain"), latest, bytes("" + i));
            }
            assertEquals(List.of("50"), texts(getWhenSpread(client, bytes("chain"), "50")));
            for (Node node : cluster.preferenceList(bytes("chain"))) {
                TestCluster.await("one version everywhere", SPREAD,
                        () -> cluster.heldBy(node, bytes("chain")).versions().size() == 1);
            }
        }
    }

    @Test
    void oneNodeAcceptsWritesButCannotAnswerReads() throws Exception {
        try (TestCluster cluster = TestCluster.inOneProcess(1, Map.of()); DynamoClient client = cluster.client()) {
            client.put(bytes("lonely"), Context.empty(), bytes("value"));

            assertThrows(ReadFailedException.class, () -> client.get(bytes("lonely")));
        }
    }

    @Test
    void aWriteQuorumAboveOneWaitsForOtherNodes() throws Exception {
        try (TestCluster cluster = TestCluster.inOneProcess(3, Map.of("cluster.w", "3"));
                DynamoClient client = cluster.client()) {
            client.put(bytes("safe"), Context.empty(), bytes("value"));

            for (Node node : cluster.preferenceList(bytes("safe"))) {
                assertEquals(1, cluster.heldBy(node, bytes("safe")).versions().size(), "stored before the put returned");
            }
        }
    }

    private static GetResult getWhenSpread(DynamoClient client, byte[] key, String value) throws Exception {
        GetResult[] found = new GetResult[1];
        TestCluster.await("the update to spread", SPREAD, () -> {
            found[0] = client.get(key).orElse(null);
            return found[0] != null && texts(found[0]).equals(List.of(value));
        });
        return found[0];
    }

    private static List<String> texts(GetResult result) {
        return result.values().stream().map(value -> new String(value, StandardCharsets.UTF_8)).toList();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
