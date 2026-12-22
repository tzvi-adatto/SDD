package dynamo.gateway;

import dynamo.config.Settings;
import dynamo.gateway.planner.JoinPlanner;
import dynamo.net.Deadline;
import dynamo.net.ErrorCode;
import dynamo.net.Message;
import dynamo.net.RequestFailedException;
import dynamo.net.RpcClient;
import dynamo.net.RpcException;
import dynamo.net.RpcServer;
import dynamo.obs.EventLog;
import dynamo.obs.RequestMetrics;
import dynamo.obs.Telemetry;
import dynamo.obs.Tracing;
import dynamo.ring.HostPort;
import dynamo.ring.Node;
import dynamo.ring.RingMap;
import dynamo.util.DataFolder;
import java.io.IOException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Decides which node holds which token, and tells everyone (design §2.5). It is not on the path of reads and writes, so
 * those continue while it is down.
 */
public final class Gateway implements AutoCloseable {
    private static final int PUSH_TIMEOUT_MILLIS = 1_000;
    private static final int PUSH_RETRY_MILLIS = 1_000;

    private final Settings settings;
    private final DataFolder folder;
    private final RingStore store;
    private final Telemetry telemetry;
    private final EventLog log;
    private final RpcClient client;
    private final SecureRandom random = new SecureRandom();
    private final Set<HostPort> loadBalancers = ConcurrentHashMap.newKeySet();
    private RpcServer server;
    private volatile RingMap ring;
    private volatile boolean closed;

    private Gateway(Settings settings, DataFolder folder) throws IOException {
        this.settings = settings;
        this.folder = folder;
        this.store = RingStore.open(folder.path());
        this.ring = store.map();
        checkQuorums();
        this.telemetry = Telemetry.start(settings, "dynamo-gateway", "gateway");
        this.log = telemetry.log(this::ringVersion);
        this.client = new RpcClient("gateway", settings.peerReplyTimeoutMillis(), this::ringVersion,
                Tracing::currentBytes);
        new RequestMetrics(telemetry).watchRingVersion(this::ringVersion);
    }

    /** N, W, and R are fixed when the ring map is first created. */
    private void checkQuorums() throws IOException {
        if (ring != null && (ring.n() != settings.n() || ring.w() != settings.w() || ring.r() != settings.r())) {
            throw new IOException("This cluster was created with N=" + ring.n() + ", W=" + ring.w() + ", R=" + ring.r()
                    + ", which cannot change. The settings say N=" + settings.n() + ", W=" + settings.w() + ", R="
                    + settings.r());
        }
    }

    /**
     * Starts the gateway.
     *
     * @param settings the settings, which include its address
     * @param dataDir the gateway's own data folder
     * @return the running gateway
     * @throws IOException if the folder is in use or damaged, the address cannot be used, or N, W, or R changed
     */
    public static Gateway start(Settings settings, Path dataDir) throws IOException {
        DataFolder folder = DataFolder.open(dataDir);
        Gateway gateway;
        try {
            gateway = new Gateway(settings, folder);
        } catch (IOException | RuntimeException e) {
            folder.close();
            throw e;
        }
        try {
            gateway.server = new RpcServer(
                    "gateway", settings.gatewayAddress(), gateway::ringVersion, request -> gateway.handle(request.message()));
            if (gateway.ring != null) {
                gateway.publish(gateway.ring);
            }
            return gateway;
        } catch (IOException | RuntimeException e) {
            gateway.close();
            throw e;
        }
    }

    private long ringVersion() {
        RingMap current = ring;
        return current == null ? 0 : current.version();
    }

    /**
     * Returns where the gateway listens.
     *
     * @return its TCP address
     */
    public HostPort address() {
        return server.address();
    }

    /**
     * Returns the latest ring map.
     *
     * @return the map, or null if no node has joined yet
     */
    public RingMap ring() {
        return ring;
    }

    private Message handle(Message message) throws IOException {
        return switch (message) {
            case Message.Ping _ -> new Message.Ok();
            case Message.Register register -> new Message.Ring(register(register.node()));
            case Message.RegisterLb register -> {
                loadBalancers.add(register.address());
                yield nodeList(ring);
            }
            case Message.GetRing _ when ring != null -> new Message.Ring(ring);
            case Message.GetRing _ -> throw new RequestFailedException(ErrorCode.INTERNAL, "No node has joined yet");
            default -> throw new RequestFailedException(
                    ErrorCode.INVALID, "The gateway does not handle " + message.type());
        };
    }

    private static Message.Nodes nodeList(RingMap map) {
        return map == null ? new Message.Nodes(0, List.of()) : new Message.Nodes(map.version(), map.members());
    }

    /** Adds a new node, or recognizes a known one by its ID. One change happens at a time. */
    private synchronized RingMap register(Node node) throws IOException {
        RingMap current = ring;
        if (current == null) {
            return change(JoinPlanner.firstMap(UUID.randomUUID(), settings.n(), settings.w(), settings.r(), node,
                    settings.tokensMinPerNode()), MembershipChange.Type.JOIN, node);
        }
        Node known = current.member(node.nodeId()).orElse(null);
        if (known == null) {
            return change(JoinPlanner.join(current, node, settings.tokensMinPerNode(), random.nextLong()),
                    MembershipChange.Type.JOIN, node);
        }
        if (known.address().equals(node.address())) {
            return current;
        }
        // The node restarted. It keeps its tokens and replicas. Its failure domain also stays, because the copies were
        // placed with it in mind.
        List<Node> members = new ArrayList<>(current.members());
        members.replaceAll(member -> member.nodeId().equals(node.nodeId())
                ? new Node(node.nodeId(), node.address(), member.failureDomain()) : member);
        return change(new RingMap(current.clusterId(), current.version() + 1, current.n(), current.w(), current.r(),
                current.tokens(), members), MembershipChange.Type.ADDRESS_CHANGE, node);
    }

    /** Checks and saves a new map before anyone sees it, then publishes it. */
    private RingMap change(RingMap map, MembershipChange.Type type, Node node) throws IOException {
        map.checkPublishable(ring, Set.of());
        store.save(map, new MembershipChange(Instant.now().toString(), type, node.nodeId(), null, map.version(),
                MembershipChange.RequestedBy.NODE));
        ring = map;
        log.info("membership.changed", Map.of("type", type.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-'),
                "member", node.nodeId().toString(), "tokens", map.q(), "nodes", map.members().size()));
        publish(map);
        return map;
    }

    /** Sends a map to every node, and the node list to every load balancer, without waiting for them. */
    private void publish(RingMap map) {
        for (Node node : map.members()) {
            push(map, node.address(), new Message.PushRing(map), true);
        }
        for (HostPort loadBalancer : loadBalancers) {
            push(map, loadBalancer, new Message.PushNodes(map.version(), map.members()), false);
        }
    }

    /**
     * Repeats a push until it arrives or a newer map replaces it. A load balancer is tried only once, because it also asks
     * for the list by itself, and one that has stopped would otherwise be tried forever.
     */
    private void push(RingMap map, HostPort to, Message message, boolean repeat) {
        Thread.ofVirtual().name("gateway-push").start(() -> {
            do {
                try {
                    client.call(to, message, Deadline.after(PUSH_TIMEOUT_MILLIS), PUSH_TIMEOUT_MILLIS);
                    return;
                } catch (RpcException e) {
                    if (!repeat) {
                        loadBalancers.remove(to);
                        return;
                    }
                }
                try {
                    Thread.sleep(PUSH_RETRY_MILLIS);
                } catch (InterruptedException e) {
                    return;
                }
            } while (!closed && ring == map);
        });
    }

    /** Stops the gateway. Its state is already on disk. */
    @Override
    public void close() {
        closed = true;
        if (server != null) {
            server.close();
        }
        client.close();
        telemetry.close();
        folder.close();
    }
}
