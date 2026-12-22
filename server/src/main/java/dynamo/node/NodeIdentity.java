package dynamo.node;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dynamo.util.AtomicFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/**
 * A node's permanent ID and the number of its current run (data-model.md "Node"). Both are part of every vector clock entry
 * the node creates, so an entry ID is never used twice.
 *
 * @param nodeId created on the first start
 * @param runNumber goes up by one on every start
 */
public record NodeIdentity(UUID nodeId, long runNumber) {
    private static final ObjectMapper JSON = new ObjectMapper().enable(
            DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES, DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);

    /**
     * Loads the identity and starts a new run. The new run number is safely on disk when this returns, so the node may
     * accept writes.
     *
     * @param folder the node's data folder
     * @return the identity for this run
     * @throws IOException if the identity cannot be read or saved; guessing a new one could reuse old entry IDs
     */
    public static NodeIdentity startRun(Path folder) throws IOException {
        Path file = folder.resolve("node.json");
        NodeIdentity identity;
        if (Files.exists(file)) {
            try {
                NodeIdentity last = JSON.readValue(Files.readAllBytes(file), NodeIdentity.class);
                identity = new NodeIdentity(last.nodeId, last.runNumber + 1);
            } catch (JsonProcessingException e) {
                throw new IOException("The node identity " + file + " is damaged: " + e.getOriginalMessage(), e);
            }
        } else {
            identity = new NodeIdentity(UUID.randomUUID(), 1);
        }
        AtomicFiles.replace(file, JSON.writeValueAsBytes(identity));
        return identity;
    }
}
