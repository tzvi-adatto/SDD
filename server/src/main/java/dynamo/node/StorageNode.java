package dynamo.node;

import dynamo.config.Settings;
import dynamo.net.Deadline;
import dynamo.net.ErrorCode;
import dynamo.net.Message;
import dynamo.net.RequestFailedException;
import dynamo.net.RpcClient;
import dynamo.net.RpcException;
import dynamo.net.RpcServer;
import dynamo.node.coordinator.GetCoordinator;
import dynamo.node.coordinator.PutCoordinator;
import dynamo.node.coordinator.Replicas;
import dynamo.node.coordinator.RequestRouter;
import dynamo.obs.EventLog;
import dynamo.obs.RequestMetrics;
import dynamo.obs.RequestMetrics.Operation;
import dynamo.obs.Telemetry;
import dynamo.obs.Tracing;
import dynamo.ring.HostPort;
import dynamo.ring.Key;
import dynamo.ring.Node;
import dynamo.ring.RingMap;
import dynamo.storage.StorageEngine;
import dynamo.util.AtomicFiles;
import dynamo.util.DataFolder;
import dynamo.versioning.ClockAdvancer;
import dynamo.versioning.VectorClock;
import dynamo.versioning.VersionSet;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * One storage node (design §2). It stores the tokens that the gateway gives it, answers other nodes, and coordinates
 * requests from the load balancer.
 */
public final class StorageNode implements AutoCloseable {
    private static final HostPort ANY_LOCAL_PORT = new HostPort("127.0.0.1", 0);
    private static final int REGISTER_TIMEOUT_MILLIS = 5_000;
    private static final int REGISTER_ATTEMPTS = 10;

    private final DataFolder folder;
    private final Telemetry telemetry;
    private final EventLog log;
    private final RequestMetrics metrics;
    private final Tracer tracer;
    private final NodeIdentity identity;
    private final TokenTenure tenure;
    private final StorageEngine storage;
    private final RpcClient client;
    private final RequestRouter router;
    private final PutCoordinator puts;
    private final Replicas replicas = new LocalReplicas();
    private RpcServer server;
    private volatile RingMap ring;

    private StorageNode(Settings settings, DataFolder folder, NodeIdentity identity) throws IOException {
        this.folder = folder;
        this.identity = identity;
        this.tenure = new TokenTenure(identity.nodeId());
        this.telemetry = Telemetry.start(settings, "dynamo-node", identity.nodeId().toString());
        this.log = telemetry.log(this::ringVersion);
        this.metrics = new RequestMetrics(telemetry);
        this.tracer = telemetry.tracer();
        try {
            this.storage = StorageEngine.open(folder.path().resolve("store"), settings.memtableBytes(),
                    settings.compactionFiles(), new StorageListener());
        } catch (IOException | RuntimeException e) {
            telemetry.close();
            throw e;
        }
        this.client = new RpcClient(identity.nodeId().toString(), settings.peerReplyTimeoutMillis(), this::ringVersion,
                Tracing::currentBytes);
        this.puts = new PutCoordinator(replicas, metrics, tracer);
        this.router = new RequestRouter(replicas, new GetCoordinator(replicas, metrics, tracer), puts, tracer);
        metrics.watchMemtable(storage::memoryBytes);
        metrics.watchRingVersion(this::ringVersion);
    }

    /**
     * Starts a node and joins it to the cluster.
     *
     * @param settings the settings, which include the gateway's address
     * @param dataDir the node's own data folder
     * @param failureDomain a rack or data center name, or null
     * @return the node, once it has its ring map and answers requests
     * @throws IOException if the folder is in use or damaged, or the gateway does not answer
     */
    public static StorageNode start(Settings settings, Path dataDir, String failureDomain) throws IOException {
        DataFolder folder = DataFolder.open(dataDir);
        StorageNode node;
        try {
            node = new StorageNode(settings, folder, NodeIdentity.startRun(folder.path()));
        } catch (IOException | RuntimeException e) {
            folder.close();
            throw e;
        }
        try {
            node.loadSavedRing();
            node.server = new RpcServer("node", ANY_LOCAL_PORT, node::ringVersion, node::handle);
            node.register(settings.gatewayAddress(), failureDomain);
            return node;
        } catch (IOException | RuntimeException e) {
            node.close();
            throw e;
        }
    }

    private Path ringFile() {
        return folder.path().resolve("ring.json");
    }

    private void loadSavedRing() throws IOException {
        if (Files.exists(ringFile())) {
            try {
                RingMap saved = RingMap.fromJson(Files.readString(ringFile(), StandardCharsets.UTF_8));
                tenure.update(saved);
                ring = saved;
            } catch (IllegalArgumentException e) {
                throw new IOException("The saved ring map " + ringFile() + " is damaged: " + e.getMessage(), e);
            }
        }
    }

    /** Registering twice has the same effect as once, so a lost reply is no problem. */
    private void register(HostPort gateway, String failureDomain) throws IOException {
        Message request = new Message.Register(new Node(identity.nodeId(), server.address(), failureDomain));
        RpcException problem = null;
        for (int attempt = 0; attempt < REGISTER_ATTEMPTS; attempt++) {
            try {
                Message reply = client.call(
                        gateway, request, Deadline.after(REGISTER_TIMEOUT_MILLIS), REGISTER_TIMEOUT_MILLIS);
                useRing(((Message.Ring) reply).map());
                return;
            } catch (RpcException e) {
                problem = e;
                if (e.kind() == RpcException.Kind.REFUSED) {
                    break;
                }
                pause();
            }
        }
        throw new IOException("Cannot register with the gateway at " + gateway + ": " + problem.getMessage(), problem);
    }

    private static void pause() {
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Saves a newer map and puts it into use. An older one is ignored. */
    private synchronized void useRing(RingMap map) throws IOException {
        RingMap current = ring;
        if (current != null && !current.clusterId().equals(map.clusterId())) {
            throw new IOException("This node's data belongs to cluster " + current.clusterId()
                    + ", but the gateway runs cluster " + map.clusterId());
        }
        if (current != null && map.version() <= current.version()) {
            return;
        }
        AtomicFiles.replace(ringFile(), map.toJson().getBytes(StandardCharsets.UTF_8));
        // The order matters: a node must not continue a clock entry for a token that it has just received.
        tenure.update(map);
        ring = map;
        log.info("ring.updated", Map.of("tokens", map.q(), "nodes", map.members().size()));
    }

    private long ringVersion() {
        RingMap current = ring;
        return current == null ? 0 : current.version();
    }

    /**
     * Returns the node's permanent ID.
     *
     * @return the ID
     */
    public UUID nodeId() {
        return identity.nodeId();
    }

    /**
     * Returns where the node listens.
     *
     * @return its TCP address
     */
    public HostPort address() {
        return server.address();
    }

    /**
     * Returns the ring map in use.
     *
     * @return the latest map this node knows
     */
    public RingMap ring() {
        return ring;
    }

    private Message handle(RpcServer.Request request) throws IOException {
        try (Scope _ = Tracing.fromBytes(request.trace()).makeCurrent()) {
            return switch (request.message()) {
                case Message.Ping _ -> new Message.Pong(identity.nodeId(), ringVersion());
                case Message.PushRing push -> {
                    useRing(push.map());
                    yield new Message.Ok();
                }
                case Message message when ring == null ->
                        throw new RequestFailedException(ErrorCode.INTERNAL, "The node is still starting");
                case Message.GetRing _ -> new Message.Ring(ring);
                case Message.ClientGet get -> router.get(get, request.deadline());
                case Message.ClientPut put -> router.put(put, request.deadline());
                case Message.CoordinatePut put ->
                        new Message.Stored(puts.put(put.key(), put.context(), put.value(), request.deadline()));
                case Message.ReplicaGet get -> {
                    checkHeld(get.key());
                    yield new Message.Found(replicas.readLocal(get.key()));
                }
                case Message.ReplicaPut put -> {
                    if (put.intendedNode() != null) {
                        throw new RequestFailedException(ErrorCode.INVALID, "Hints are not supported yet");
                    }
                    checkHeld(put.key());
                    replicas.writeLocal(put.key(), put.versions());
                    yield new Message.Ok();
                }
                default -> throw new RequestFailedException(
                        ErrorCode.INVALID, "A node does not handle " + request.message().type());
            };
        }
    }

    private void checkHeld(Key key) {
        RingMap current = ring;
        if (!current.holds(identity.nodeId(), current.tokenOf(key))) {
            throw new RequestFailedException(
                    ErrorCode.NOT_RESPONSIBLE, "This node does not hold token " + current.tokenOf(key));
        }
    }

    /** Stops answering, writes the memtable to disk, and stops. */
    @Override
    public void close() {
        if (server != null) {
            server.close();
        }
        client.close();
        storage.close();
        telemetry.close();
        folder.close();
    }

    /** Gives the coordinators access to this node's data and to the other nodes. */
    private final class LocalReplicas implements Replicas {
        @Override
        public UUID nodeId() {
            return identity.nodeId();
        }

        @Override
        public RingMap ring() {
            return ring;
        }

        @Override
        public VersionSet readLocal(Key key) throws IOException {
            Span span = tracer.spanBuilder("storage.read").startSpan();
            long start = System.nanoTime();
            try {
                return storage.get(key);
            } catch (IOException e) {
                span.setStatus(StatusCode.ERROR);
                throw e;
            } finally {
                metrics.storageRead(System.nanoTime() - start);
                metrics.handled(Operation.GET, isPrimary(key));
                span.end();
            }
        }

        @Override
        public void writeLocal(Key key, VersionSet versions) {
            Span span = tracer.spanBuilder("storage.write").startSpan();
            try {
                storage.put(key, versions);
            } finally {
                metrics.handled(Operation.PUT, isPrimary(key));
                span.end();
            }
        }

        private boolean isPrimary(Key key) {
            RingMap current = ring;
            return current.tokens().get(current.tokenOf(key)).primary().equals(identity.nodeId());
        }

        @Override
        public VectorClock advance(Key key, VectorClock context, VersionSet stored) {
            return ClockAdvancer.advance(context, stored, identity.nodeId(), identity.runNumber(),
                    tenure.firstContinuable(key), tenure::nextEntryNumber);
        }

        @Override
        public CompletableFuture<Message> send(Node to, Message message, Deadline deadline) {
            String name = switch (message) {
                case Message.ReplicaGet _ -> "replica.get";
                case Message.ReplicaPut _ -> "replica.put";
                default -> "node.forward";
            };
            Span span = tracer.spanBuilder(name).setSpanKind(SpanKind.CLIENT)
                    .setAttribute("dynamo.substitute", false).startSpan();
            try (Scope _ = span.makeCurrent()) {
                return client.send(to.address(), message, deadline).whenComplete((_, problem) -> {
                    if (problem != null) {
                        span.setStatus(StatusCode.ERROR);
                    }
                    span.end();
                });
            }
        }
    }

    private final class StorageListener implements StorageEngine.Listener {
        @Override
        public void flushed() {
            metrics.flushed();
        }

        @Override
        public void compacted() {
            metrics.compacted();
        }

        @Override
        public void failed(String work, Exception problem) {
            log.error("storage.failed", Map.of("work", work, "problem", String.valueOf(problem)));
        }
    }
}
