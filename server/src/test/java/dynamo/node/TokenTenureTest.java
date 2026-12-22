package dynamo.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.gateway.planner.JoinPlanner;
import dynamo.ring.HostPort;
import dynamo.ring.Key;
import dynamo.ring.Node;
import dynamo.ring.RingMap;
import java.io.IOException;
import java.nio.file.Path;
import java.util.OptionalLong;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Which clock entries a node may continue (design §3, DU-12), and its saved identity. */
class TokenTenureTest {
    private static final Node A = new Node(new UUID(0, 1), new HostPort("127.0.0.1", 1), null);
    private static final Node B = new Node(new UUID(0, 2), new HostPort("127.0.0.1", 2), null);

    @TempDir
    private Path folder;

    @Test
    void entriesCreatedBeforeGettingATokenCannotBeContinued() {
        TokenTenure tenure = new TokenTenure(B.nodeId());
        RingMap one = JoinPlanner.firstMap(new UUID(9, 9), 3, 1, 2, A, 16);
        tenure.update(one);
        Key key = Key.of(new byte[] {7});
        assertEquals(OptionalLong.empty(), tenure.firstContinuable(key), "B does not hold anything yet");

        tenure.nextEntryNumber();
        tenure.nextEntryNumber();
        RingMap two = JoinPlanner.join(one, B, 16, 1);
        tenure.update(two);
        assertEquals(OptionalLong.of(3), tenure.firstContinuable(key), "only entries from now on");

        RingMap three = JoinPlanner.join(two, new Node(new UUID(0, 3), new HostPort("127.0.0.1", 3), null), 16, 2);
        tenure.update(three);
        assertEquals(OptionalLong.of(3), tenure.firstContinuable(key), "a split keeps the record");

        tenure.interrupt(key);
        assertEquals(OptionalLong.of(3), tenure.firstContinuable(key), "no entry was created in between");
        tenure.nextEntryNumber();
        tenure.interrupt(key);
        assertEquals(OptionalLong.of(4), tenure.firstContinuable(key), "lost data means starting over");
    }

    @Test
    void everyStartIsANewRun() throws IOException {
        NodeIdentity first = NodeIdentity.startRun(folder);
        NodeIdentity second = NodeIdentity.startRun(folder);

        assertEquals(first.nodeId(), second.nodeId());
        assertEquals(first.runNumber() + 1, second.runNumber());
        assertNotEquals(first.nodeId(), NodeIdentity.startRun(java.nio.file.Files.createDirectories(folder.resolve("other"))).nodeId());
        assertTrue(java.nio.file.Files.exists(folder.resolve("node.json")));
    }
}
