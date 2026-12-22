package dynamo.gateway;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dynamo.ring.RingMap;
import dynamo.util.AtomicFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps the ring map and the membership history on the gateway's disk (design §2.5 "Gateway replication"). Both are in one
 * file that is replaced in one step, so they always agree. Used by one thread at a time.
 */
final class RingStore {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path file;
    private RingMap map;
    private final List<MembershipChange> history;

    private record Content(RingMap map, List<MembershipChange> history) {}

    private RingStore(Path file, RingMap map, List<MembershipChange> history) {
        this.file = file;
        this.map = map;
        this.history = new ArrayList<>(history);
    }

    /**
     * Loads the saved map, if there is one.
     *
     * @param folder the gateway's data folder
     * @throws IOException if the file cannot be read or is damaged
     */
    static RingStore open(Path folder) throws IOException {
        Path file = folder.resolve("ring.json");
        if (!Files.exists(file)) {
            return new RingStore(file, null, List.of());
        }
        try {
            Content content = JSON.readValue(Files.readAllBytes(file), Content.class);
            return new RingStore(file, content.map(), content.history());
        } catch (JsonProcessingException e) {
            throw new IOException("The saved ring map " + file + " is damaged: " + e.getOriginalMessage(), e);
        }
    }

    /** Returns the latest map, or null if no node has ever joined. */
    RingMap map() {
        return map;
    }

    List<MembershipChange> history() {
        return List.copyOf(history);
    }

    /**
     * Saves a change. It is safely on disk when this returns, so it can be published.
     *
     * @throws IOException if saving fails; the old map then stays in use
     */
    void save(RingMap newMap, MembershipChange change) throws IOException {
        List<MembershipChange> longer = new ArrayList<>(history);
        longer.add(change);
        AtomicFiles.replace(file, JSON.writeValueAsBytes(new Content(newMap, longer)));
        map = newMap;
        history.add(change);
    }
}
