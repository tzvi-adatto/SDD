package dynamo.net;

import java.util.HashMap;
import java.util.Map;

/** The type byte of a frame (contracts/node-protocol.md "Messages"). Requests are below 64, and replies start at 64. */
public enum MessageType {
    /** A client read, from the load balancer. */
    CLIENT_GET(1, true),
    /** A client write, from the load balancer. */
    CLIENT_PUT(2, true),
    /** A write for the receiver to coordinate. */
    COORDINATE_PUT(3, true),
    /** Asks one node for the versions it holds. */
    REPLICA_GET(4, false),
    /** Stores versions on one node. */
    REPLICA_PUT(5, false),
    /** Checks whether a component answers. */
    PING(6, false),
    /** Offers data held for a node that was down. */
    HINT_OFFER(7, false),
    /** Compares one level of a token's Merkle tree. */
    TREE_COMPARE(8, false),
    /** Asks for the version fingerprints of parts of a token. */
    RANGE_DIGESTS(9, false),
    /** Asks for exact versions. */
    FETCH_VERSIONS(10, false),
    /** A node joins or returns. */
    REGISTER(11, false),
    /** A load balancer asks for the node list. */
    REGISTER_LB(12, false),
    /** Asks for the latest ring map. */
    GET_RING(13, false),
    /** Delivers a new ring map. */
    PUSH_RING(14, false),
    /** Delivers a new node list. */
    PUSH_NODES(15, false),
    /** Tells a node to copy a token to another node. */
    START_TRANSFER(16, true),
    /** Part of a token being copied. */
    TRANSFER_CHUNK(17, false),
    /** The console asks for a new node. */
    ADD_NODE(18, true),
    /** The console asks to remove a node. */
    REMOVE_NODE(19, true),
    /** The console asks to compare one token's copies. */
    REPAIR_TOKEN(20, true),
    /** The console asks for the gateway's status. */
    GET_STATUS(21, false),

    /** The request arrived and is being worked on. Another reply follows. */
    ACCEPTED(64, false),
    /** The request succeeded, and there is nothing to return. */
    OK(65, false),
    /** The answer to a ping. */
    PONG(66, false),
    /** Versions of one key. */
    FOUND(67, false),
    /** A write succeeded. */
    STORED(68, false),
    /** Keys and version fingerprints. */
    DIGESTS(69, false),
    /** Positions in a Merkle tree. */
    POSITIONS(70, false),
    /** Versions of several keys. */
    BATCH(71, false),
    /** A ring map. */
    RING(72, false),
    /** A node list. */
    NODES(73, false),
    /** A result for the console, as JSON. */
    TEXT(74, false),
    /** The request failed. */
    FAILURE(75, false);

    private static final Map<Integer, MessageType> BY_CODE = new HashMap<>();

    static {
        for (MessageType type : values()) {
            BY_CODE.put(type.code, type);
        }
    }

    private final int code;
    private final boolean acceptedFirst;

    MessageType(int code, boolean acceptedFirst) {
        this.code = code;
        this.acceptedFirst = acceptedFirst;
    }

    /**
     * Returns the byte used in a frame.
     *
     * @return a number from 1 to 127
     */
    public int code() {
        return code;
    }

    /**
     * Returns whether the receiver answers {@link #ACCEPTED} before it starts, because the work may take longer than the
     * reply limit (DU-1).
     *
     * @return true for requests that ask the receiver to coordinate other work
     */
    public boolean acceptedFirst() {
        return acceptedFirst;
    }

    /**
     * Finds the type of a frame.
     *
     * @param code the type byte
     * @return the type
     * @throws ProtocolException if no type has this code
     */
    static MessageType of(int code) throws ProtocolException {
        MessageType type = BY_CODE.get(code);
        if (type == null) {
            throw new ProtocolException("Unknown message type " + code);
        }
        return type;
    }
}
