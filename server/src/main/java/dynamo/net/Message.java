package dynamo.net;

import dynamo.ring.HostPort;
import dynamo.ring.Key;
import dynamo.ring.Node;
import dynamo.ring.RingMap;
import dynamo.util.ByteReader;
import dynamo.util.ByteWriter;
import dynamo.versioning.VectorClock;
import dynamo.versioning.VersionSet;
import java.util.List;
import java.util.OptionalInt;
import java.util.UUID;

/**
 * Every message between components, with its binary form (contracts/node-protocol.md). Requests come first, then replies.
 * Arrays inside a message must not be changed.
 */
public sealed interface Message {
    /**
     * Returns the type that goes into the frame.
     *
     * @return the message type
     */
    MessageType type();

    /**
     * Writes the fields in order.
     *
     * @param out where to write them
     */
    default void write(ByteWriter out) {}

    /**
     * Returns the body of the frame.
     *
     * @return the encoded fields
     */
    default byte[] encode() {
        ByteWriter out = new ByteWriter();
        write(out);
        return out.toByteArray();
    }

    /**
     * Reads a message.
     *
     * @param type the type from the frame
     * @param body the body from the frame
     * @return the message
     * @throws IllegalArgumentException if the body does not fit the type
     */
    static Message decode(MessageType type, byte[] body) {
        ByteReader in = new ByteReader(body);
        Message message = switch (type) {
            case CLIENT_GET -> new ClientGet(key(in), in.flag() ? OptionalInt.of(in.int32()) : OptionalInt.empty());
            case CLIENT_PUT -> new ClientPut(key(in), VectorClock.readFrom(in), in.bytes());
            case COORDINATE_PUT -> new CoordinatePut(key(in), VectorClock.readFrom(in), in.bytes());
            case REPLICA_GET -> new ReplicaGet(key(in));
            case REPLICA_PUT -> new ReplicaPut(key(in), VersionSet.readFrom(in), in.flag() ? in.uuid() : null);
            case PING -> new Ping();
            case HINT_OFFER -> new HintOffer(digests(in));
            case TREE_COMPARE -> new TreeCompare(in.int32(), in.int32(), in.list(in::bytes));
            case RANGE_DIGESTS -> new RangeDigests(in.int32(), in.list(in::int32));
            case FETCH_VERSIONS -> new FetchVersions(digests(in));
            case REGISTER -> new Register(node(in));
            case REGISTER_LB -> new RegisterLb(HostPort.parse(in.text()));
            case GET_RING -> new GetRing();
            case PUSH_RING -> new PushRing(RingMap.fromJson(in.text()));
            case PUSH_NODES -> new PushNodes(in.int64(), in.list(() -> node(in)));
            case START_TRANSFER -> new StartTransfer(in.int32(), node(in));
            case TRANSFER_CHUNK -> new TransferChunk(in.int32(), keyVersions(in));
            case ADD_NODE -> new AddNode(in.optionalText());
            case REMOVE_NODE -> new RemoveNode(in.uuid(), in.flag());
            case REPAIR_TOKEN -> new RepairToken(in.int32());
            case GET_STATUS -> new GetStatus();
            case ACCEPTED -> new Accepted();
            case OK -> new Ok();
            case PONG -> new Pong(in.uuid(), in.int64());
            case FOUND -> new Found(VersionSet.readFrom(in));
            case STORED -> new Stored(VectorClock.readFrom(in));
            case DIGESTS -> new Digests(digests(in));
            case POSITIONS -> new Positions(in.list(in::int32));
            case BATCH -> new Batch(keyVersions(in));
            case RING -> new Ring(RingMap.fromJson(in.text()));
            case NODES -> new Nodes(in.int64(), in.list(() -> node(in)));
            case TEXT -> new Text(in.text());
            case FAILURE -> new Failure(ErrorCode.of(in.int8()), in.text());
        };
        in.end();
        return message;
    }

    /**
     * A key with the fingerprints of some of its versions.
     *
     * @param key the key
     * @param digests one SHA-256 fingerprint per version
     */
    record KeyDigests(Key key, List<byte[]> digests) {}

    /**
     * A key with some of its versions.
     *
     * @param key the key
     * @param versions the versions
     */
    record KeyVersions(Key key, VersionSet versions) {}

    /**
     * A client read. The reply is {@link Accepted}, then {@link Found}.
     *
     * @param key the key
     * @param r how many answers to wait for, or empty for the cluster's default
     */
    record ClientGet(Key key, OptionalInt r) implements Message {
        @Override
        public MessageType type() {
            return MessageType.CLIENT_GET;
        }

        @Override
        public void write(ByteWriter out) {
            out.bytes(key.bytes()).int8(r.isPresent() ? 1 : 0);
            r.ifPresent(out::int32);
        }
    }

    /**
     * A client write. The reply is {@link Accepted}, then {@link Stored}.
     *
     * @param key the key
     * @param context the clock that the client passed back, or the empty clock
     * @param value the new value
     */
    record ClientPut(Key key, VectorClock context, byte[] value) implements Message {
        @Override
        public MessageType type() {
            return MessageType.CLIENT_PUT;
        }

        @Override
        public void write(ByteWriter out) {
            writePut(out, key, context, value);
        }
    }

    /**
     * A write for the receiver to coordinate. The reply is {@link Accepted}, then {@link Stored}.
     *
     * @param key the key
     * @param context the clock that the client passed back, or the empty clock
     * @param value the new value
     */
    record CoordinatePut(Key key, VectorClock context, byte[] value) implements Message {
        @Override
        public MessageType type() {
            return MessageType.COORDINATE_PUT;
        }

        @Override
        public void write(ByteWriter out) {
            writePut(out, key, context, value);
        }
    }

    /**
     * Asks one node for the versions it holds. The reply is {@link Found}.
     *
     * @param key the key
     */
    record ReplicaGet(Key key) implements Message {
        @Override
        public MessageType type() {
            return MessageType.REPLICA_GET;
        }

        @Override
        public void write(ByteWriter out) {
            out.bytes(key.bytes());
        }
    }

    /**
     * Stores versions on one node. The reply is {@link Ok}.
     *
     * @param key the key
     * @param versions the versions to add
     * @param intendedNode the node that should hold the data if this is a hint, otherwise null
     */
    record ReplicaPut(Key key, VersionSet versions, UUID intendedNode) implements Message {
        @Override
        public MessageType type() {
            return MessageType.REPLICA_PUT;
        }

        @Override
        public void write(ByteWriter out) {
            out.bytes(key.bytes());
            versions.writeTo(out);
            out.int8(intendedNode == null ? 0 : 1);
            if (intendedNode != null) {
                out.uuid(intendedNode);
            }
        }
    }

    /** Checks whether a component answers. The reply is {@link Pong} from a node and {@link Ok} from others. */
    record Ping() implements Message {
        @Override
        public MessageType type() {
            return MessageType.PING;
        }
    }

    /**
     * Offers data held for a node that was down (DU-7). The reply is {@link Digests} with what the node lacks.
     *
     * @param held the keys and fingerprints held for the node
     */
    record HintOffer(List<KeyDigests> held) implements Message {
        @Override
        public MessageType type() {
            return MessageType.HINT_OFFER;
        }

        @Override
        public void write(ByteWriter out) {
            writeDigests(out, held);
        }
    }

    /**
     * Compares part of a token's Merkle tree. The reply is {@link Positions} with what differs.
     *
     * @param token the token
     * @param level the tree level
     * @param hashes the sender's hashes
     */
    record TreeCompare(int token, int level, List<byte[]> hashes) implements Message {
        @Override
        public MessageType type() {
            return MessageType.TREE_COMPARE;
        }

        @Override
        public void write(ByteWriter out) {
            out.int32(token).int32(level).int32(hashes.size());
            hashes.forEach(out::bytes);
        }
    }

    /**
     * Asks for the version fingerprints in parts of a token. The reply is {@link Digests}.
     *
     * @param token the token
     * @param leaves the Merkle tree leaves
     */
    record RangeDigests(int token, List<Integer> leaves) implements Message {
        @Override
        public MessageType type() {
            return MessageType.RANGE_DIGESTS;
        }

        @Override
        public void write(ByteWriter out) {
            out.int32(token).int32(leaves.size());
            leaves.forEach(out::int32);
        }
    }

    /**
     * Asks for exact versions. The reply is {@link Batch}.
     *
     * @param wanted the keys and fingerprints
     */
    record FetchVersions(List<KeyDigests> wanted) implements Message {
        @Override
        public MessageType type() {
            return MessageType.FETCH_VERSIONS;
        }

        @Override
        public void write(ByteWriter out) {
            writeDigests(out, wanted);
        }
    }

    /**
     * A node joins or returns. The reply is {@link Ring}.
     *
     * @param node the node
     */
    record Register(Node node) implements Message {
        @Override
        public MessageType type() {
            return MessageType.REGISTER;
        }

        @Override
        public void write(ByteWriter out) {
            writeNode(out, node);
        }
    }

    /**
     * A load balancer asks for the node list, now and after every change (DU-4). The reply is {@link Nodes}.
     *
     * @param address where the load balancer receives new lists
     */
    record RegisterLb(HostPort address) implements Message {
        @Override
        public MessageType type() {
            return MessageType.REGISTER_LB;
        }

        @Override
        public void write(ByteWriter out) {
            out.text(address.toString());
        }
    }

    /** Asks for the latest ring map. The reply is {@link Ring}. */
    record GetRing() implements Message {
        @Override
        public MessageType type() {
            return MessageType.GET_RING;
        }
    }

    /**
     * Delivers a new ring map. The reply is {@link Ok}.
     *
     * @param map the map
     */
    record PushRing(RingMap map) implements Message {
        @Override
        public MessageType type() {
            return MessageType.PUSH_RING;
        }

        @Override
        public void write(ByteWriter out) {
            out.text(map.toJson());
        }
    }

    /**
     * Delivers a new node list (DU-4). The reply is {@link Ok}.
     *
     * @param ringVersion the ring version the list comes from, so that an older list can be ignored
     * @param nodes every node
     */
    record PushNodes(long ringVersion, List<Node> nodes) implements Message {
        @Override
        public MessageType type() {
            return MessageType.PUSH_NODES;
        }

        @Override
        public void write(ByteWriter out) {
            writeNodes(out, ringVersion, nodes);
        }
    }

    /**
     * Tells a node to copy a token to another node. The reply is {@link Accepted}, then {@link Ok} when it is complete.
     *
     * @param token the token
     * @param target the node that receives the copy
     */
    record StartTransfer(int token, Node target) implements Message {
        @Override
        public MessageType type() {
            return MessageType.START_TRANSFER;
        }

        @Override
        public void write(ByteWriter out) {
            out.int32(token);
            writeNode(out, target);
        }
    }

    /**
     * Part of a token being copied. The reply is {@link Ok}.
     *
     * @param token the token
     * @param items the keys and versions
     */
    record TransferChunk(int token, List<KeyVersions> items) implements Message {
        @Override
        public MessageType type() {
            return MessageType.TRANSFER_CHUNK;
        }

        @Override
        public void write(ByteWriter out) {
            out.int32(token);
            writeKeyVersions(out, items);
        }
    }

    /**
     * The console asks for a new node. The reply is {@link Text}.
     *
     * @param failureDomain the new node's failure domain, or null
     */
    record AddNode(String failureDomain) implements Message {
        @Override
        public MessageType type() {
            return MessageType.ADD_NODE;
        }

        @Override
        public void write(ByteWriter out) {
            out.optionalText(failureDomain);
        }
    }

    /**
     * The console asks to remove a node. The reply is {@link Ok}.
     *
     * @param nodeId the node
     * @param lost whether the administrator says that it is permanently lost (DU-16)
     */
    record RemoveNode(UUID nodeId, boolean lost) implements Message {
        @Override
        public MessageType type() {
            return MessageType.REMOVE_NODE;
        }

        @Override
        public void write(ByteWriter out) {
            out.uuid(nodeId).int8(lost ? 1 : 0);
        }
    }

    /**
     * The console asks to compare one token's copies. The reply is {@link Ok}.
     *
     * @param token the token
     */
    record RepairToken(int token) implements Message {
        @Override
        public MessageType type() {
            return MessageType.REPAIR_TOKEN;
        }

        @Override
        public void write(ByteWriter out) {
            out.int32(token);
        }
    }

    /** The console asks for the gateway's status. The reply is {@link Text}. */
    record GetStatus() implements Message {
        @Override
        public MessageType type() {
            return MessageType.GET_STATUS;
        }
    }

    /** The request arrived and is being worked on. Another reply follows (DU-1). */
    record Accepted() implements Message {
        @Override
        public MessageType type() {
            return MessageType.ACCEPTED;
        }
    }

    /** The request succeeded, and there is nothing to return. */
    record Ok() implements Message {
        @Override
        public MessageType type() {
            return MessageType.OK;
        }
    }

    /**
     * The answer to a ping.
     *
     * @param nodeId the node that answers
     * @param ringVersion its ring version
     */
    record Pong(UUID nodeId, long ringVersion) implements Message {
        @Override
        public MessageType type() {
            return MessageType.PONG;
        }

        @Override
        public void write(ByteWriter out) {
            out.uuid(nodeId).int64(ringVersion);
        }
    }

    /**
     * Versions of one key. The context for the client is the clock of the whole set.
     *
     * @param versions the versions, or the empty set if the key was not found
     */
    record Found(VersionSet versions) implements Message {
        @Override
        public MessageType type() {
            return MessageType.FOUND;
        }

        @Override
        public void write(ByteWriter out) {
            versions.writeTo(out);
        }
    }

    /**
     * A write succeeded.
     *
     * @param context the clock of the new version
     */
    record Stored(VectorClock context) implements Message {
        @Override
        public MessageType type() {
            return MessageType.STORED;
        }

        @Override
        public void write(ByteWriter out) {
            context.writeTo(out);
        }
    }

    /**
     * Keys and version fingerprints.
     *
     * @param items the keys and fingerprints
     */
    record Digests(List<KeyDigests> items) implements Message {
        @Override
        public MessageType type() {
            return MessageType.DIGESTS;
        }

        @Override
        public void write(ByteWriter out) {
            writeDigests(out, items);
        }
    }

    /**
     * Positions in a Merkle tree that differ.
     *
     * @param positions the positions
     */
    record Positions(List<Integer> positions) implements Message {
        @Override
        public MessageType type() {
            return MessageType.POSITIONS;
        }

        @Override
        public void write(ByteWriter out) {
            out.int32(positions.size());
            positions.forEach(out::int32);
        }
    }

    /**
     * Versions of several keys.
     *
     * @param items the keys and versions
     */
    record Batch(List<KeyVersions> items) implements Message {
        @Override
        public MessageType type() {
            return MessageType.BATCH;
        }

        @Override
        public void write(ByteWriter out) {
            writeKeyVersions(out, items);
        }
    }

    /**
     * A ring map.
     *
     * @param map the map
     */
    record Ring(RingMap map) implements Message {
        @Override
        public MessageType type() {
            return MessageType.RING;
        }

        @Override
        public void write(ByteWriter out) {
            out.text(map.toJson());
        }
    }

    /**
     * A node list.
     *
     * @param ringVersion the ring version the list comes from
     * @param nodes every node
     */
    record Nodes(long ringVersion, List<Node> nodes) implements Message {
        @Override
        public MessageType type() {
            return MessageType.NODES;
        }

        @Override
        public void write(ByteWriter out) {
            writeNodes(out, ringVersion, nodes);
        }
    }

    /**
     * A result for the console.
     *
     * @param json the result as JSON
     */
    record Text(String json) implements Message {
        @Override
        public MessageType type() {
            return MessageType.TEXT;
        }

        @Override
        public void write(ByteWriter out) {
            out.text(json);
        }
    }

    /**
     * The request failed.
     *
     * @param code why
     * @param message an explanation for people
     */
    record Failure(ErrorCode code, String message) implements Message {
        @Override
        public MessageType type() {
            return MessageType.FAILURE;
        }

        @Override
        public void write(ByteWriter out) {
            out.int8(code.code()).text(message);
        }
    }

    private static Key key(ByteReader in) {
        return Key.of(in.bytes());
    }

    private static void writePut(ByteWriter out, Key key, VectorClock context, byte[] value) {
        out.bytes(key.bytes());
        context.writeTo(out);
        out.bytes(value);
    }

    private static Node node(ByteReader in) {
        return new Node(in.uuid(), HostPort.parse(in.text()), in.optionalText());
    }

    private static void writeNode(ByteWriter out, Node node) {
        out.uuid(node.nodeId()).text(node.address().toString()).optionalText(node.failureDomain());
    }

    private static void writeNodes(ByteWriter out, long ringVersion, List<Node> nodes) {
        out.int64(ringVersion).int32(nodes.size());
        nodes.forEach(node -> writeNode(out, node));
    }

    private static List<KeyDigests> digests(ByteReader in) {
        return in.list(() -> new KeyDigests(key(in), in.list(in::bytes)));
    }

    private static void writeDigests(ByteWriter out, List<KeyDigests> items) {
        out.int32(items.size());
        for (KeyDigests item : items) {
            out.bytes(item.key().bytes()).int32(item.digests().size());
            item.digests().forEach(out::bytes);
        }
    }

    private static List<KeyVersions> keyVersions(ByteReader in) {
        return in.list(() -> new KeyVersions(key(in), VersionSet.readFrom(in)));
    }

    private static void writeKeyVersions(ByteWriter out, List<KeyVersions> items) {
        out.int32(items.size());
        for (KeyVersions item : items) {
            out.bytes(item.key().bytes());
            item.versions().writeTo(out);
        }
    }
}
