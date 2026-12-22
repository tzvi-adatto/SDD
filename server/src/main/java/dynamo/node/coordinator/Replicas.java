package dynamo.node.coordinator;

import dynamo.net.Deadline;
import dynamo.net.Message;
import dynamo.ring.Key;
import dynamo.ring.Node;
import dynamo.ring.RingMap;
import dynamo.versioning.VectorClock;
import dynamo.versioning.VersionSet;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** What coordinators need from the node they run on. */
public interface Replicas {
    /**
     * Returns this node's ID.
     *
     * @return the ID
     */
    UUID nodeId();

    /**
     * Returns the ring map in use.
     *
     * @return the latest map this node knows
     */
    RingMap ring();

    /**
     * Reads this node's own copy.
     *
     * @param key the key
     * @return the stored versions
     * @throws IOException if reading fails
     */
    VersionSet readLocal(Key key) throws IOException;

    /**
     * Adds versions to this node's own copy.
     *
     * @param key the key
     * @param versions the versions
     */
    void writeLocal(Key key, VersionSet versions);

    /**
     * Chooses the clock of a new version. The caller must handle one write per key at a time.
     *
     * @param key the key
     * @param context the clock that the client passed back
     * @param stored the key's versions on this node, read just before
     * @return the new clock
     */
    VectorClock advance(Key key, VectorClock context, VersionSet stored);

    /**
     * Sends a request to another node.
     *
     * @param to the node
     * @param message the request
     * @param deadline when to stop waiting
     * @return completes with the reply, or fails
     */
    CompletableFuture<Message> send(Node to, Message message, Deadline deadline);
}
