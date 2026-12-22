package dynamo.ring;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The nodes that hold one token (design §2.3).
 *
 * @param primary the node that owns the token and coordinates its writes
 * @param replicas the other nodes that store it, in order
 */
public record TokenAssignment(UUID primary, List<UUID> replicas) {
    /**
     * Copies the list, so the assignment never changes.
     *
     * @param primary the owner
     * @param replicas the other holders
     * @throws IllegalArgumentException if a part is missing
     */
    public TokenAssignment {
        if (primary == null || replicas == null) {
            throw new IllegalArgumentException("A token needs a primary and a list of replicas");
        }
        replicas = List.copyOf(replicas);
    }

    /**
     * Returns every node that holds the token.
     *
     * @return the preference list: the primary, then the replicas
     */
    @JsonIgnore
    public List<UUID> holders() {
        List<UUID> holders = new ArrayList<>(replicas.size() + 1);
        holders.add(primary);
        holders.addAll(replicas);
        return holders;
    }
}
