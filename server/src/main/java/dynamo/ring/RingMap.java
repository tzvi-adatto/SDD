package dynamo.ring;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Which nodes hold each token (design §2.5). The gateway makes every map, and each change raises the version by one.
 * A map never changes after it is created, so requests can use it without locks.
 */
public final class RingMap {
    /** The number of tokens in a new cluster. */
    public static final int FIRST_Q = 16;

    private static final ObjectMapper JSON = new ObjectMapper().enable(
            DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES, DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);

    private final UUID clusterId;
    private final long version;
    private final int n;
    private final int w;
    private final int r;
    private final List<TokenAssignment> tokens;
    private final Map<UUID, Node> members;

    /**
     * Creates a map.
     *
     * @param clusterId the cluster's ID, created once
     * @param version goes up by one with every change
     * @param n the number of copies of each token
     * @param w the acknowledgements a write needs, from 1 to N
     * @param r the answers a read needs by default, from 1 to N
     * @param tokens the holders of each token, in token order
     * @param members every node in the cluster
     * @throws IllegalArgumentException if W or R does not fit N, or a part is missing
     */
    @JsonCreator
    public RingMap(@JsonProperty("clusterId") UUID clusterId, @JsonProperty("version") long version,
            @JsonProperty("n") int n, @JsonProperty("w") int w, @JsonProperty("r") int r,
            @JsonProperty("tokens") List<TokenAssignment> tokens, @JsonProperty("members") List<Node> members) {
        if (clusterId == null || tokens == null || members == null) {
            throw new IllegalArgumentException("The ring map is incomplete");
        }
        if (w < 1 || w > n || r < 1 || r > n) {
            throw new IllegalArgumentException("W and R must be from 1 to N, but N=" + n + ", W=" + w + ", R=" + r);
        }
        this.clusterId = clusterId;
        this.version = version;
        this.n = n;
        this.w = w;
        this.r = r;
        this.tokens = List.copyOf(tokens);
        Map<UUID, Node> byId = new LinkedHashMap<>();
        members.forEach(node -> byId.put(node.nodeId(), node));
        this.members = byId;
    }

    /**
     * Returns the cluster's ID.
     *
     * @return the ID
     */
    @JsonProperty
    public UUID clusterId() {
        return clusterId;
    }

    /**
     * Returns the version of this map.
     *
     * @return a number that goes up by one with every change
     */
    @JsonProperty
    public long version() {
        return version;
    }

    /**
     * Returns the number of copies of each token.
     *
     * @return N
     */
    @JsonProperty
    public int n() {
        return n;
    }

    /**
     * Returns the acknowledgements a write needs.
     *
     * @return W
     */
    @JsonProperty
    public int w() {
        return w;
    }

    /**
     * Returns the answers a read needs by default.
     *
     * @return R
     */
    @JsonProperty
    public int r() {
        return r;
    }

    /**
     * Returns the holders of every token.
     *
     * @return an unchangeable list in token order
     */
    @JsonProperty
    public List<TokenAssignment> tokens() {
        return tokens;
    }

    /**
     * Returns every node in the cluster.
     *
     * @return the nodes in the order they joined
     */
    @JsonProperty
    public List<Node> members() {
        return List.copyOf(members.values());
    }

    /**
     * Returns the number of tokens.
     *
     * @return Q
     */
    public int q() {
        return tokens.size();
    }

    /**
     * Finds a member by its ID.
     *
     * @param nodeId the ID
     * @return the node, or empty if it is not a member
     */
    public Optional<Node> member(UUID nodeId) {
        return Optional.ofNullable(members.get(nodeId));
    }

    /**
     * Finds the token of a key.
     *
     * @param key the key
     * @return a number from 0 to Q − 1
     */
    public int tokenOf(Key key) {
        return key.position().token(q());
    }

    /**
     * Returns the nodes that hold a token.
     *
     * @param token the token
     * @return the primary, then the replicas
     */
    public List<Node> preferenceList(int token) {
        return tokens.get(token).holders().stream().map(members::get).toList();
    }

    /**
     * Returns whether a node holds a token.
     *
     * @param nodeId the node
     * @param token the token
     * @return true if it is the primary or a replica
     */
    public boolean holds(UUID nodeId, int token) {
        return tokens.get(token).holders().contains(nodeId);
    }

    /**
     * Splits every token in half. Both halves keep the same holders, so no data moves (design §2.3).
     *
     * @return a map with twice as many tokens and the same version
     */
    public RingMap doubled() {
        List<TokenAssignment> halves = new ArrayList<>(2 * tokens.size());
        for (TokenAssignment token : tokens) {
            halves.add(token);
            halves.add(token);
        }
        return new RingMap(clusterId, version, n, w, r, halves, members());
    }

    /**
     * Checks the rules in data-model.md "RingMap". The gateway calls this before it publishes a map.
     *
     * @param previous the map that this one replaces, or null for the first map
     * @param incomplete tokens that may have too few copies, because a copy is being rebuilt or was postponed (DU-18)
     * @throws IllegalStateException if a rule is broken; the message says which
     */
    public void checkPublishable(RingMap previous, Set<Integer> incomplete) {
        check(Integer.bitCount(q()) == 1, "The number of tokens must be a power of two, not " + q());
        check(q() >= FIRST_Q, "There must be at least " + FIRST_Q + " tokens, not " + q());
        int copies = Math.min(n, members.size());
        for (int token = 0; token < q(); token++) {
            List<UUID> holders = tokens.get(token).holders();
            check(new HashSet<>(holders).size() == holders.size(), "Token " + token + " lists a node twice");
            check(members.keySet().containsAll(holders), "Token " + token + " is held by a node that is not a member");
            check(holders.size() == copies || (holders.size() < copies && incomplete.contains(token)),
                    "Token " + token + " has " + holders.size() + " copies instead of " + copies);
        }
        if (previous == null) {
            return;
        }
        check(clusterId.equals(previous.clusterId), "The map belongs to another cluster");
        check(version == previous.version + 1, "The version must be " + (previous.version + 1) + ", not " + version);
        check(n == previous.n && w == previous.w && r == previous.r, "N, W, and R cannot change");
        check(q() >= previous.q(), "The number of tokens cannot shrink");
        int split = q() / previous.q();
        for (int token = 0; token < q(); token++) {
            Set<UUID> added = new HashSet<>(tokens.get(token).holders());
            added.removeAll(previous.tokens.get(token / split).holders());
            check(added.size() <= 1, "Token " + token + " has more than one new holder");
        }
    }

    private static void check(boolean rule, String problem) {
        if (!rule) {
            throw new IllegalStateException(problem);
        }
    }

    /**
     * Returns the map as JSON, the form used on disk and between components.
     *
     * @return the JSON text
     */
    public String toJson() {
        try {
            return JSON.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("A ring map always has a JSON form", e);
        }
    }

    /**
     * Reads a map from JSON.
     *
     * @param json the text from {@link #toJson}
     * @return the map
     * @throws IllegalArgumentException if the text is not a ring map
     */
    public static RingMap fromJson(String json) {
        try {
            return JSON.readValue(json, RingMap.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Not a ring map: " + e.getOriginalMessage(), e);
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof RingMap map && version == map.version && n == map.n && w == map.w && r == map.r
                && clusterId.equals(map.clusterId) && tokens.equals(map.tokens) && members().equals(map.members());
    }

    @Override
    public int hashCode() {
        return Objects.hash(clusterId, version);
    }

    @Override
    public String toString() {
        return "ring map version " + version + " with " + q() + " tokens and " + members.size() + " nodes";
    }
}
