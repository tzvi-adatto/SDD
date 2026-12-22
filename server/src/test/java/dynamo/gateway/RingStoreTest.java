package dynamo.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.gateway.planner.JoinPlanner;
import dynamo.ring.HostPort;
import dynamo.ring.Node;
import dynamo.ring.RingMap;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The gateway's saved state. */
class RingStoreTest {
    @TempDir
    private Path folder;

    @Test
    void keepsTheMapAndTheHistory() throws IOException {
        RingStore store = RingStore.open(folder);
        assertNull(store.map());
        Node node = new Node(new UUID(0, 1), new HostPort("127.0.0.1", 1), null);
        RingMap map = JoinPlanner.firstMap(new UUID(0, 9), 3, 1, 2, node, 16);
        MembershipChange join = new MembershipChange("2026-01-01T00:00:00Z", MembershipChange.Type.JOIN, node.nodeId(),
                null, 1, MembershipChange.RequestedBy.NODE);
        MembershipChange repair = new MembershipChange("2026-01-02T00:00:00Z", MembershipChange.Type.REPAIR, null, 5, 1,
                MembershipChange.RequestedBy.CONSOLE);

        store.save(map, join);
        store.save(map, repair);

        RingStore reopened = RingStore.open(folder);
        assertEquals(map, reopened.map());
        assertEquals(List.of(join, repair), reopened.history());
        assertTrue(Files.readString(folder.resolve("ring.json")).contains("\"type\":\"join\""));
    }

    @Test
    void refusesADamagedFile() throws IOException {
        Files.writeString(folder.resolve("ring.json"), "{\"map\": 3");

        assertThrows(IOException.class, () -> RingStore.open(folder));
    }
}
