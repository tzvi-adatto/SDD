package dynamo;

import dynamo.cli.Main;
import dynamo.cli.Running;
import dynamo.client.DynamoClient;
import dynamo.net.Deadline;
import dynamo.net.FaultHook;
import dynamo.net.Frame;
import dynamo.net.Message;
import dynamo.net.RpcClient;
import dynamo.net.RpcException;
import dynamo.ring.HostPort;
import dynamo.ring.Key;
import dynamo.ring.Node;
import dynamo.ring.RingMap;
import dynamo.versioning.VersionSet;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

/**
 * A real cluster for tests: a gateway, a load balancer, and storage nodes. Components run through the same commands that
 * people use, either in this process, where {@link FaultHook} can disturb their messages, or as separate processes, which
 * can be killed. Every component uses a free port, so tests do not disturb a running cluster.
 */
public final class TestCluster implements AutoCloseable {
    private static final Duration READY_LIMIT = Duration.ofSeconds(30);

    private final boolean separateProcesses;
    private final Path folder;
    private final Path config;
    private final List<Component> nodes = new ArrayList<>();
    private final RpcClient probe = new RpcClient("test", 2_000, () -> 0L, () -> new byte[Frame.TRACE_BYTES]);
    private Component gateway;
    private Component loadBalancer;

    /** A started command. */
    public interface Component extends AutoCloseable {
        /**
         * Returns what the command printed.
         *
         * @return the addresses
         */
        List<Running.Address> addresses();

        /** Stops at once, without saving anything. Only separate processes can do this. */
        default void kill() {
            throw new UnsupportedOperationException("Only a separate process can be killed");
        }

        /** Stops cleanly. */
        @Override
        void close();
    }

    private TestCluster(boolean separateProcesses, Map<String, String> settings) throws IOException {
        this.separateProcesses = separateProcesses;
        this.folder = Files.createTempDirectory("dynamo-test-");
        StringBuilder text = new StringBuilder("""
                gateway.address=127.0.0.1:0
                lb.http.address=127.0.0.1:0
                telemetry.endpoint=
                """);
        settings.forEach((name, value) -> text.append(name).append('=').append(value).append('\n'));
        this.config = Files.writeString(folder.resolve("test.properties"), text);
    }

    /**
     * Starts a cluster inside this process and waits until it is ready.
     *
     * @param nodes how many storage nodes to start
     * @param settings settings that differ from their defaults
     * @return the cluster
     * @throws Exception if it does not start
     */
    public static TestCluster inOneProcess(int nodes, Map<String, String> settings) throws Exception {
        return new TestCluster(false, settings).start(nodes);
    }

    /**
     * Starts a cluster with {@code bin/dynamo}, one process per component, and waits until it is ready.
     *
     * @param nodes how many storage nodes to start
     * @param settings settings that differ from their defaults
     * @return the cluster
     * @throws Exception if it does not start
     */
    public static TestCluster inSeparateProcesses(int nodes, Map<String, String> settings) throws Exception {
        return new TestCluster(true, settings).start(nodes);
    }

    private TestCluster start(int count) throws Exception {
        try {
            gateway = run("gateway", "--data-dir", folder.resolve("gateway").toString());
            for (int i = 1; i <= count; i++) {
                addNode();
            }
            loadBalancer = run("lb", "--data-dir", folder.resolve("lb").toString(), "--gateway", gatewayAddress());
            awaitSameRing();
            return this;
        } catch (Exception | AssertionError e) {
            close();
            throw e;
        }
    }

    /**
     * Starts another storage node with a new data folder.
     *
     * @return the node
     * @throws Exception if it does not start
     */
    public Component addNode() throws Exception {
        Component node = run("node", "--data-dir", folder.resolve("node-" + (nodes.size() + 1)).toString(),
                "--gateway", gatewayAddress());
        nodes.add(node);
        return node;
    }

    private Component run(String... words) throws Exception {
        List<String> args = new ArrayList<>(List.of(words));
        args.addAll(List.of("--config", config.toString()));
        return separateProcesses ? new SeparateProcess(args) : new InThisProcess(args);
    }

    private String gatewayAddress() {
        return gateway.addresses().getFirst().address();
    }

    /**
     * Returns the running nodes in the order they were started.
     *
     * @return the nodes
     */
    public List<Component> nodes() {
        return nodes;
    }

    /**
     * Returns where the load balancer answers clients.
     *
     * @return for example {@code http://127.0.0.1:8080}
     */
    public URI uri() {
        return URI.create(loadBalancer.addresses().getFirst().address());
    }

    /**
     * Creates a client for this cluster.
     *
     * @return a client, which must be closed
     */
    public DynamoClient client() {
        return DynamoClient.connect(uri());
    }

    /**
     * Returns the gateway's ring map.
     *
     * @return the latest map
     * @throws RpcException if the gateway does not answer
     */
    public RingMap ring() throws RpcException {
        return ringOf(HostPort.parse(gatewayAddress()));
    }

    private RingMap ringOf(HostPort address) throws RpcException {
        return ((Message.Ring) probe.call(address, new Message.GetRing(), Deadline.after(5_000))).map();
    }

    /**
     * Asks one node directly for the versions it holds.
     *
     * @param node the node
     * @param key the key
     * @return its versions
     * @throws RpcException if the node does not answer
     */
    public VersionSet heldBy(Node node, byte[] key) throws RpcException {
        return ((Message.Found) probe.call(
                node.address(), new Message.ReplicaGet(Key.of(key)), Deadline.after(5_000))).versions();
    }

    /**
     * Returns the nodes that should hold a key.
     *
     * @param key the key
     * @return its preference list
     * @throws RpcException if the gateway does not answer
     */
    public List<Node> preferenceList(byte[] key) throws RpcException {
        RingMap ring = ring();
        return ring.preferenceList(ring.tokenOf(Key.of(key)));
    }

    /** Waits until every node uses the gateway's latest ring map. */
    private void awaitSameRing() throws Exception {
        await("every node to have the latest ring map", READY_LIMIT, () -> {
            RingMap latest = ring();
            for (Node node : latest.members()) {
                if (ringOf(node.address()).version() != latest.version()) {
                    return false;
                }
            }
            return true;
        });
    }

    /**
     * Waits for something to become true.
     *
     * @param what describes it in the error message
     * @param limit how long to wait
     * @param condition the check, which is repeated
     * @throws Exception if the check fails with an error after the limit
     */
    public static void await(String what, Duration limit, Callable<Boolean> condition) throws Exception {
        long end = System.nanoTime() + limit.toNanos();
        while (true) {
            Exception problem = null;
            try {
                if (condition.call()) {
                    return;
                }
            } catch (Exception e) {
                problem = e;
            }
            if (System.nanoTime() > end) {
                throw new AssertionError("Waited " + limit.toMillis() + " ms for " + what, problem);
            }
            Thread.sleep(10);
        }
    }

    /** Stops everything, removes the fault hook, and deletes the data. */
    @Override
    public void close() throws IOException {
        FaultHook.install(null);
        probe.close();
        if (loadBalancer != null) {
            loadBalancer.close();
        }
        nodes.forEach(Component::close);
        if (gateway != null) {
            gateway.close();
        }
        Files.walkFileTree(folder, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException problem) throws IOException {
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static final class InThisProcess implements Component {
        private final Running running;

        InThisProcess(List<String> args) throws Exception {
            this.running = Main.start(args);
        }

        @Override
        public List<Running.Address> addresses() {
            return running.addresses();
        }

        @Override
        public void close() {
            running.close();
        }
    }

    private static final class SeparateProcess implements Component {
        private final Process process;
        private final List<Running.Address> addresses = new ArrayList<>();

        SeparateProcess(List<String> args) throws IOException {
            List<String> command = new ArrayList<>();
            command.add(Path.of(System.getProperty("dynamo.root", ".."), "bin", "dynamo").toString());
            command.addAll(args);
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            BufferedReader output =
                    new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            List<String> lines = new ArrayList<>();
            String line;
            while ((line = output.readLine()) != null && !line.equals("ready")) {
                lines.add(line);
                String[] parts = line.split(" {2,}", 2);
                if (parts.length == 2) {
                    addresses.add(new Running.Address(parts[0], parts[1].strip()));
                }
            }
            if (line == null) {
                throw new IOException("bin/dynamo " + args + " stopped: " + lines);
            }
            Thread.ofVirtual().start(() -> output.lines().forEach(System.err::println));
        }

        @Override
        public List<Running.Address> addresses() {
            return addresses;
        }

        @Override
        public void kill() {
            process.destroyForcibly();
            waitForExit();
        }

        @Override
        public void close() {
            process.destroy();
            if (!waitForExit()) {
                kill();
            }
        }

        private boolean waitForExit() {
            try {
                return process.waitFor(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }
}
