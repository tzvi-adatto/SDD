package dynamo.ring;

import java.util.UUID;

/**
 * A storage node as the ring map describes it.
 *
 * @param nodeId the node's permanent ID
 * @param address where the node listens; it may change when the node restarts
 * @param failureDomain a rack or data center name, or null if the node has none (design §7)
 */
public record Node(UUID nodeId, HostPort address, String failureDomain) {
    /**
     * Checks the required parts.
     *
     * @param nodeId the node's permanent ID
     * @param address where the node listens
     * @param failureDomain a rack or data center name, or null
     * @throws IllegalArgumentException if the ID or the address is missing
     */
    public Node {
        if (nodeId == null || address == null) {
            throw new IllegalArgumentException("A node needs an ID and an address");
        }
    }
}
