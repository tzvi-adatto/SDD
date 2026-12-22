package dynamo.gateway;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.UUID;

/**
 * One line of the membership history (data-model.md "MembershipChange"). Entries are only ever added.
 *
 * @param time when it happened, in ISO 8601 format
 * @param type what happened
 * @param nodeId the node it is about, or null for a repair
 * @param token the repaired token, or null for anything else
 * @param ringVersion the ring version after the change
 * @param requestedBy who asked for it
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MembershipChange(
        String time, Type type, UUID nodeId, Integer token, long ringVersion, RequestedBy requestedBy) {
    /** The kinds of change. */
    public enum Type {
        /** A new node got tokens. */
        @JsonProperty("join") JOIN,
        /** A running node was removed. */
        @JsonProperty("leave") LEAVE,
        /** A permanently lost node was removed. */
        @JsonProperty("lost") LOST,
        /** A known node returned with another address. */
        @JsonProperty("address-change") ADDRESS_CHANGE,
        /** An administrator started anti-entropy for a token. */
        @JsonProperty("repair") REPAIR
    }

    /** Who can ask for a change. */
    public enum RequestedBy {
        /** The node itself, by registering. */
        @JsonProperty("node") NODE,
        /** An administrator, through the console. */
        @JsonProperty("console") CONSOLE
    }
}
