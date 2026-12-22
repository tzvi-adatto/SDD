package dynamo.lb;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dynamo.config.Settings;
import dynamo.net.Deadline;
import dynamo.net.ErrorCode;
import dynamo.net.Message;
import dynamo.net.RequestFailedException;
import dynamo.net.RpcClient;
import dynamo.net.RpcException;
import dynamo.net.RpcServer;
import dynamo.obs.RequestMetrics;
import dynamo.obs.RequestMetrics.Operation;
import dynamo.obs.Telemetry;
import dynamo.obs.Tracing;
import dynamo.ring.HostPort;
import dynamo.ring.Key;
import dynamo.ring.Node;
import dynamo.util.DataFolder;
import dynamo.versioning.ContextCodec;
import dynamo.versioning.ObjectVersion;
import dynamo.versioning.VectorClock;
import dynamo.versioning.VersionSet;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The HTTP entrance for clients (contracts/http-api.md). It checks requests and passes each one to an arbitrary node
 * (design §2.4). It knows the nodes from the gateway but never sees the ring map.
 */
public final class LoadBalancer implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY_PATH = "/kv/";
    private static final int BACKLOG = 1024;
    private static final int GATEWAY_TIMEOUT_MILLIS = 5_000;
    private static final int REFRESH_MILLIS = 5_000;
    private static final int GATEWAY_ATTEMPTS = 10;
    /** How much of a body that is too large is read before answering, so that the sender gets to see the answer. */
    private static final long MAX_DISCARDED = 64L * 1024 * 1024;

    static {
        // Without this, the JDK's HTTP server can hold back the end of an answer for 40 ms.
        System.setProperty("sun.net.httpserver.nodelay", "true");
    }

    private final Settings settings;
    private final DataFolder folder;
    private final Telemetry telemetry;
    private final RequestMetrics metrics;
    private final RpcClient client;
    private final ExecutorService httpThreads = Executors.newVirtualThreadPerTaskExecutor();
    private RpcServer updates;
    private HttpServer http;
    private Thread refresher;
    private volatile NodeList nodes = new NodeList(0, List.of());

    private record NodeList(long ringVersion, List<Node> nodes) {}

    private LoadBalancer(Settings settings, DataFolder folder) {
        this.settings = settings;
        this.folder = folder;
        this.telemetry = Telemetry.start(settings, "dynamo-lb", "lb-" + ProcessHandle.current().pid());
        this.metrics = new RequestMetrics(telemetry);
        this.client = new RpcClient("lb", settings.peerReplyTimeoutMillis(), () -> 0, Tracing::currentBytes);
    }

    /**
     * Starts a load balancer.
     *
     * @param settings the settings, which include its HTTP address and the gateway's address
     * @param dataDir the load balancer's own data folder
     * @return the running load balancer
     * @throws IOException if the folder or the address cannot be used, or the gateway does not answer
     */
    public static LoadBalancer start(Settings settings, Path dataDir) throws IOException {
        LoadBalancer balancer = new LoadBalancer(settings, DataFolder.open(dataDir));
        try {
            balancer.updates = new RpcServer("lb", new HostPort("127.0.0.1", 0), () -> 0, balancer::handleUpdate);
            balancer.getNodesFromGateway();
            balancer.refresher = Thread.ofVirtual().name("lb-refresh").start(balancer::refreshNodes);
            balancer.startHttp();
            return balancer;
        } catch (IOException | RuntimeException e) {
            balancer.close();
            throw e;
        }
    }

    private void startHttp() throws IOException {
        HostPort address = settings.lbHttpAddress();
        try {
            http = HttpServer.create(new InetSocketAddress(address.host(), address.port()), BACKLOG);
        } catch (IOException e) {
            throw new IOException("Cannot listen on " + address + ": " + e.getMessage(), e);
        }
        http.setExecutor(httpThreads);
        http.createContext("/", this::answer);
        http.start();
    }

    /**
     * Returns where clients connect.
     *
     * @return the HTTP address with the real port
     */
    public HostPort address() {
        return new HostPort(settings.lbHttpAddress().host(), http.getAddress().getPort());
    }

    /**
     * Returns the ring version of the node list in use.
     *
     * @return the version, or 0 if there are no nodes yet
     */
    public long nodeListVersion() {
        return nodes.ringVersion();
    }

    private Message handleUpdate(RpcServer.Request request) {
        return switch (request.message()) {
            case Message.Ping _ -> new Message.Ok();
            case Message.PushNodes push -> {
                useNodes(push.ringVersion(), push.nodes());
                yield new Message.Ok();
            }
            default -> throw new RequestFailedException(
                    ErrorCode.INVALID, "The load balancer does not handle " + request.message().type());
        };
    }

    private synchronized void useNodes(long ringVersion, List<Node> list) {
        if (ringVersion > nodes.ringVersion()) {
            nodes = new NodeList(ringVersion, List.copyOf(list));
        }
    }

    private void askGateway() throws RpcException {
        Message.Nodes list = (Message.Nodes) client.call(settings.gatewayAddress(),
                new Message.RegisterLb(updates.address()), Deadline.after(GATEWAY_TIMEOUT_MILLIS), GATEWAY_TIMEOUT_MILLIS);
        useNodes(list.ringVersion(), list.nodes());
    }

    private void getNodesFromGateway() throws IOException {
        RpcException problem = null;
        for (int attempt = 0; attempt < GATEWAY_ATTEMPTS; attempt++) {
            try {
                askGateway();
                return;
            } catch (RpcException e) {
                problem = e;
                if (!sleep(500)) {
                    break;
                }
            }
        }
        throw new IOException(
                "Cannot register with the gateway at " + settings.gatewayAddress() + ": " + problem.getMessage(), problem);
    }

    /** Registers again from time to time, because a restarted gateway does not remember its load balancers. */
    private void refreshNodes() {
        while (sleep(REFRESH_MILLIS)) {
            try {
                askGateway();
            } catch (RpcException e) {
                // The gateway is down. The current list keeps working.
            }
        }
    }

    private static boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            return false;
        }
    }

    /** An answer to the client other than success. */
    private static final class HttpError extends Exception {
        private final int status;
        private final String code;

        HttpError(int status, String code, String message) {
            super(message, null, false, false);
            this.status = status;
            this.code = code;
        }

        static HttpError invalid(String message) {
            return new HttpError(400, "INVALID_REQUEST", message);
        }

        static HttpError tooLarge(String message) {
            return new HttpError(413, "TOO_LARGE", message);
        }
    }

    /** A successful answer. */
    private record Success(byte[] body, long largestValue) {}

    private void answer(HttpExchange exchange) {
        long start = System.nanoTime();
        Operation operation = exchange.getRequestMethod().equals("PUT") ? Operation.PUT : Operation.GET;
        Span span = telemetry.tracer().spanBuilder("lb.request").setSpanKind(SpanKind.SERVER)
                .setParent(Tracing.fromHttp(exchange.getRequestHeaders()::getFirst))
                .setAttribute("http.request.method", exchange.getRequestMethod()).startSpan();
        String result = "ok";
        long valueBytes = 0;
        try (exchange; Scope _ = span.makeCurrent()) {
            int status = 200;
            byte[] body;
            try {
                Key key = readKey(exchange);
                Success success;
                if (operation == Operation.PUT) {
                    VectorClock context = readContext(exchange);
                    byte[] value = readValue(exchange);
                    valueBytes = value.length;
                    start = System.nanoTime(); // A slow sender is not the store's delay.
                    success = put(key, context, value);
                } else {
                    success = get(key, exchange);
                    valueBytes = success.largestValue();
                }
                body = success.body();
            } catch (HttpError e) {
                status = e.status;
                result = e.code.toLowerCase(java.util.Locale.ROOT);
                if (status >= 500) {
                    span.setStatus(StatusCode.ERROR, e.code);
                }
                body = JSON.writeValueAsBytes(JSON.createObjectNode().put("error", e.code).put("message", e.getMessage())
                        .put("traceId", span.getSpanContext().getTraceId()));
            }
            metrics.request(operation, result, valueBytes, System.nanoTime() - start);
            span.setAttribute("http.response.status_code", status);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        } catch (IOException e) {
            span.setStatus(StatusCode.ERROR, "The client closed the connection");
        } finally {
            span.end();
        }
    }

    private Key readKey(HttpExchange exchange) throws HttpError, IOException {
        String path = exchange.getRequestURI().getRawPath();
        String method = exchange.getRequestMethod();
        if (!path.startsWith(KEY_PATH) || !(method.equals("GET") || method.equals("PUT"))) {
            throw HttpError.invalid("Use GET or PUT with the path /kv/{key}");
        }
        byte[] key = decodeKey(path.substring(KEY_PATH.length()));
        if (key.length == 0) {
            throw HttpError.invalid("The key is empty");
        }
        if (key.length > settings.keyMaxBytes()) {
            discardBody(exchange);
            throw HttpError.tooLarge("The key has " + key.length + " bytes, and the limit is " + settings.keyMaxBytes());
        }
        return Key.of(key);
    }

    private static byte[] decodeKey(String segment) throws HttpError {
        ByteArrayOutputStream key = new ByteArrayOutputStream();
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c == '%') {
                if (i + 2 >= segment.length() || Character.digit(segment.charAt(i + 1), 16) < 0
                        || Character.digit(segment.charAt(i + 2), 16) < 0) {
                    throw HttpError.invalid("The key has a broken percent code");
                }
                key.write(Character.digit(segment.charAt(i + 1), 16) << 4 | Character.digit(segment.charAt(i + 2), 16));
                i += 2;
            } else if (c == '/') {
                throw HttpError.invalid("The key must be one path segment. Write a slash as %2F");
            } else if (c > 126) {
                throw HttpError.invalid("The key must be percent-encoded");
            } else {
                key.write(c);
            }
        }
        return key.toByteArray();
    }

    private static VectorClock readContext(HttpExchange exchange) throws HttpError {
        String context = exchange.getRequestHeaders().getFirst("X-Dynamo-Context");
        if (context == null) {
            return VectorClock.empty();
        }
        try {
            return ContextCodec.decode(context.strip());
        } catch (IllegalArgumentException e) {
            throw HttpError.invalid("The context cannot be read. Pass it back exactly as it was returned");
        }
    }

    private byte[] readValue(HttpExchange exchange) throws HttpError, IOException {
        byte[] value = exchange.getRequestBody().readNBytes(settings.valueMaxBytes() + 1);
        if (value.length > settings.valueMaxBytes()) {
            discardBody(exchange);
            throw HttpError.tooLarge("The value is over the limit of " + settings.valueMaxBytes() + " bytes");
        }
        return value;
    }

    private static void discardBody(HttpExchange exchange) throws IOException {
        InputStream body = exchange.getRequestBody();
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        int count;
        while (total < MAX_DISCARDED && (count = body.read(buffer)) >= 0) {
            total += count;
        }
    }

    private Success get(Key key, HttpExchange exchange) throws HttpError, IOException {
        String query = exchange.getRequestURI().getRawQuery();
        if (query != null && (query.equals("r") || query.startsWith("r=") || query.contains("&r="))) {
            throw HttpError.invalid("Choosing R for one request is not supported yet");
        }
        VersionSet versions = ((Message.Found) forward(new Message.ClientGet(key, OptionalInt.empty()))).versions();
        if (versions.isEmpty()) {
            throw new HttpError(404, "NOT_FOUND", "The nodes that answered have no value for this key");
        }
        long largest = 0;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        try (JsonGenerator json = JSON.createGenerator(body)) {
            json.writeStartObject();
            json.writeArrayFieldStart("versions");
            for (ObjectVersion version : versions.versions()) {
                json.writeStartObject();
                json.writeBinaryField("value", version.value());
                json.writeEndObject();
                largest = Math.max(largest, version.value().length);
            }
            json.writeEndArray();
            json.writeStringField("context", ContextCodec.encode(versions.clock()));
            json.writeEndObject();
        }
        return new Success(body.toByteArray(), largest);
    }

    private Success put(Key key, VectorClock context, byte[] value) throws HttpError, IOException {
        VectorClock stored = ((Message.Stored) forward(new Message.ClientPut(key, context, value))).context();
        return new Success(
                JSON.writeValueAsBytes(JSON.createObjectNode().put("context", ContextCodec.encode(stored))), value.length);
    }

    /**
     * Passes a request to a random node. If the request certainly did not arrive, the next node is tried. A read is also
     * tried again if a node does not answer, because it changes nothing. A write is not, because it may have been stored.
     */
    private Message forward(Message request) throws HttpError {
        Deadline deadline = Deadline.after(settings.requestTimeoutMillis());
        boolean isPut = request instanceof Message.ClientPut;
        List<Node> candidates = new ArrayList<>(nodes.nodes());
        Collections.shuffle(candidates, ThreadLocalRandom.current());
        boolean delivered = false;
        for (Node node : candidates) {
            if (deadline.expired()) {
                break;
            }
            try {
                return client.call(node.address(), request, deadline);
            } catch (RpcException e) {
                if (e.kind() == RpcException.Kind.REFUSED && e.code() == ErrorCode.INVALID) {
                    throw HttpError.invalid(e.getMessage());
                }
                delivered |= e.kind() != RpcException.Kind.NOT_SENT;
                if (e.kind() == RpcException.Kind.REFUSED || (delivered && isPut)) {
                    break;
                }
            }
        }
        if (!delivered) {
            throw new HttpError(503, "UNAVAILABLE", "No node could be reached. Nothing was stored");
        }
        throw isPut
                ? new HttpError(504, "WRITE_OUTCOME_UNKNOWN", "The write was not confirmed in time, but it may be stored")
                : new HttpError(503, "READ_FAILED", "Too few nodes answered in time");
    }

    /** Stops accepting requests and stops. */
    @Override
    public void close() {
        if (http != null) {
            http.stop(0);
        }
        if (refresher != null) {
            refresher.interrupt();
        }
        if (updates != null) {
            updates.close();
        }
        client.close();
        httpThreads.close();
        telemetry.close();
        folder.close();
    }
}
