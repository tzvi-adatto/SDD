package dynamo.cli;

import java.util.List;

/** A started command. */
public interface Running extends AutoCloseable {
    /**
     * Something that listens for connections.
     *
     * @param component what it is, such as {@code load balancer}
     * @param address where it listens, with the node ID in front for nodes
     */
    record Address(String component, String address) {}

    /**
     * Returns what the command started.
     *
     * @return one entry per component
     */
    List<Address> addresses();

    /** Stops everything cleanly. Nodes write their memtables to disk first. */
    @Override
    void close();
}
