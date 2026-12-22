package dynamo.gateway.planner;

import dynamo.ring.Node;
import dynamo.ring.RingMap;
import dynamo.ring.TokenAssignment;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

/**
 * Decides which tokens a new node gets (design §2.3, §2.5). It has no state and does no input or output: the same map,
 * node, and seed always give the same plan.
 */
public final class JoinPlanner {
    private final List<List<UUID>> holders;
    private final Map<UUID, String> domains = new HashMap<>();
    private final int n;
    private final UUID newNode;
    private final int nodeCount;
    private final Random random;

    private JoinPlanner(RingMap map, Node newNode, long seed) {
        this.holders = new ArrayList<>(map.tokens().stream().map(TokenAssignment::holders).toList());
        this.n = map.n();
        this.newNode = newNode.nodeId();
        this.nodeCount = map.members().size() + 1;
        this.random = new Random(seed);
        map.members().forEach(this::rememberDomain);
        rememberDomain(newNode);
    }

    /** Nodes without a label all count as one domain. */
    private void rememberDomain(Node node) {
        domains.put(node.nodeId(), node.failureDomain() == null ? "" : node.failureDomain());
    }

    /**
     * Makes the first map of a cluster. The first node gets every token.
     *
     * @param clusterId the new cluster's ID
     * @param n the number of copies
     * @param w the acknowledgements a write needs
     * @param r the answers a read needs
     * @param node the first node
     * @param minTokensPerNode Q doubles while a node would have fewer tokens than this
     * @return the map, with version 1
     */
    public static RingMap firstMap(UUID clusterId, int n, int w, int r, Node node, int minTokensPerNode) {
        RingMap map = new RingMap(clusterId, 1, n, w, r,
                Collections.nCopies(RingMap.FIRST_Q, new TokenAssignment(node.nodeId(), List.of())), List.of(node));
        return doubleUntilEnough(map, 1, minTokensPerNode);
    }

    /**
     * Adds a node. It takes about Q ÷ (number of nodes) primary tokens at random, and then replicas from the nodes that
     * hold the most. No token gets more than one new holder, which is always the new node.
     *
     * @param map the current map
     * @param node the new node, which must not be a member yet
     * @param minTokensPerNode Q doubles while the average would be below this
     * @param seed decides the random choices
     * @return the new map, with the next version
     */
    public static RingMap join(RingMap map, Node node, int minTokensPerNode, long seed) {
        RingMap larger = doubleUntilEnough(map, map.members().size() + 1, minTokensPerNode);
        JoinPlanner planner = new JoinPlanner(larger, node, seed);
        planner.stealPrimaries();
        if (planner.nodeCount <= map.n()) {
            planner.copyEverything();
        } else {
            planner.takeReplicas();
        }
        List<Node> members = new ArrayList<>(map.members());
        members.add(node);
        List<TokenAssignment> tokens = planner.holders.stream()
                .map(nodes -> new TokenAssignment(nodes.getFirst(), nodes.subList(1, nodes.size()))).toList();
        return new RingMap(map.clusterId(), map.version() + 1, map.n(), map.w(), map.r(), tokens, members);
    }

    private static RingMap doubleUntilEnough(RingMap map, int nodeCount, int minTokensPerNode) {
        RingMap larger = map;
        while (larger.q() < (long) minTokensPerNode * nodeCount) {
            larger = larger.doubled();
        }
        return larger;
    }

    private void stealPrimaries() {
        int share = Math.round((float) holders.size() / nodeCount);
        List<Integer> candidates = new ArrayList<>();
        for (int token = 0; token < holders.size(); token++) {
            candidates.add(token);
        }
        Collections.shuffle(candidates, random);
        if (nodeCount > n) {
            // Tokens whose copies would end up in fewer failure domains go last. The order is otherwise still random.
            candidates.sort((a, b) -> Boolean.compare(spreadChange(a, 0) < 0, spreadChange(b, 0) < 0));
        }
        for (int token : candidates.subList(0, share)) {
            List<UUID> nodes = new ArrayList<>(holders.get(token));
            UUID donor = nodes.set(0, newNode);
            if (nodes.size() < Math.min(n, nodeCount)) {
                nodes.add(donor); // The donor's copy is still needed (DU-15).
            }
            holders.set(token, nodes);
        }
    }

    /** With at most N nodes, every node holds every token. */
    private void copyEverything() {
        for (int token = 0; token < holders.size(); token++) {
            if (!holders.get(token).contains(newNode)) {
                List<UUID> nodes = new ArrayList<>(holders.get(token));
                nodes.add(newNode);
                holders.set(token, nodes);
            }
        }
    }

    private void takeReplicas() {
        Map<UUID, Integer> replicaCounts = new HashMap<>();
        holders.forEach(nodes -> nodes.subList(1, nodes.size()).forEach(node -> replicaCounts.merge(node, 1, Integer::sum)));
        List<Integer> candidates = new ArrayList<>();
        for (int token = 0; token < holders.size(); token++) {
            if (!holders.get(token).contains(newNode)) {
                candidates.add(token);
            }
        }
        Collections.shuffle(candidates, random);
        int target = (int) ((long) holders.size() * (n - 1) / nodeCount);
        for (int taken = 0; taken < target; taken++) {
            int bestToken = -1;
            int bestPlace = -1;
            int bestChange = 0;
            int bestCount = 0;
            for (int token : candidates) {
                List<UUID> nodes = holders.get(token);
                for (int place = 1; place < nodes.size(); place++) {
                    int change = spreadChange(token, place);
                    int count = replicaCounts.get(nodes.get(place));
                    // Failure domains come first, then the node with the most replicas.
                    if (bestToken < 0 || change > bestChange || (change == bestChange && count > bestCount)) {
                        bestToken = token;
                        bestPlace = place;
                        bestChange = change;
                        bestCount = count;
                    }
                }
            }
            if (bestToken < 0) {
                return;
            }
            List<UUID> nodes = new ArrayList<>(holders.get(bestToken));
            replicaCounts.merge(nodes.set(bestPlace, newNode), -1, Integer::sum);
            holders.set(bestToken, nodes);
            candidates.remove((Integer) bestToken);
        }
    }

    /** Returns how many failure domains a token gains or loses if the new node replaces the holder in one place. */
    private int spreadChange(int token, int place) {
        Set<String> others = new HashSet<>();
        List<UUID> nodes = holders.get(token);
        for (int i = 0; i < nodes.size(); i++) {
            if (i != place) {
                others.add(domains.get(nodes.get(i)));
            }
        }
        int before = others.contains(domains.get(nodes.get(place))) ? 0 : 1;
        int after = others.contains(domains.get(newNode)) ? 0 : 1;
        return after - before;
    }
}
