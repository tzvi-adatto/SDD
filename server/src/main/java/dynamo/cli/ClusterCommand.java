package dynamo.cli;

import dynamo.config.Settings;
import dynamo.config.SettingsException;
import dynamo.gateway.Gateway;
import dynamo.lb.LoadBalancer;
import dynamo.node.StorageNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** {@code bin/dynamo cluster}: runs a whole cluster in one process. */
final class ClusterCommand implements Command {
    private static final Pattern NODE_FOLDER = Pattern.compile("node-([1-9][0-9]{0,5})");
    private static final int MAX_NODES = 1_000;
    private static final long READY_LIMIT_NANOS = 30_000_000_000L;

    @Override
    public Set<String> options() {
        return Set.of("--nodes", "--data-dir");
    }

    @Override
    public Running start(Arguments arguments) throws Exception {
        Settings settings = arguments.settings();
        Path dataDir = arguments.dataDir("./data");
        Set<Integer> numbers = nodesToStart(dataDir, nodeCount(arguments));

        List<AutoCloseable> parts = new ArrayList<>();
        List<Running.Address> addresses = new ArrayList<>();
        try {
            Gateway gateway = Gateway.start(settings, dataDir.resolve("gateway"));
            parts.add(gateway);
            Settings joined = arguments.settings(Map.of("gateway.address", gateway.address().toString()));
            List<StorageNode> nodes = new ArrayList<>();
            for (int number : numbers) {
                StorageNode node = StorageNode.start(joined, dataDir.resolve("node-" + number), null);
                parts.add(node);
                nodes.add(node);
            }
            LoadBalancer balancer = LoadBalancer.start(joined, dataDir.resolve("lb"));
            parts.add(balancer);
            awaitSameRing(gateway, nodes, balancer);

            addresses.add(new Running.Address("load balancer", "http://" + balancer.address()));
            addresses.add(new Running.Address("gateway", gateway.address().toString()));
            nodes.forEach(node -> addresses.add(NodeCommand.address(node)));
            return new RunningParts(parts, addresses);
        } catch (Exception e) {
            new RunningParts(parts, addresses).close();
            throw e;
        }
    }

    private static int nodeCount(Arguments arguments) {
        String text = arguments.get("--nodes").orElse("3");
        try {
            int count = Integer.parseInt(text);
            if (count >= 1 && count <= MAX_NODES) {
                return count;
            }
        } catch (NumberFormatException e) {
            // Reported below.
        }
        throw new SettingsException("Option --nodes is \"" + text + "\" but must be from 1 to " + MAX_NODES);
    }

    /** Returns the nodes that already have data, plus new ones up to the wanted count. */
    private static Set<Integer> nodesToStart(Path dataDir, int wanted) throws IOException {
        Set<Integer> numbers = new TreeSet<>();
        if (Files.isDirectory(dataDir)) {
            try (Stream<Path> folders = Files.list(dataDir)) {
                folders.map(folder -> NODE_FOLDER.matcher(folder.getFileName().toString())).filter(Matcher::matches)
                        .forEach(match -> numbers.add(Integer.parseInt(match.group(1))));
            }
        }
        for (int number = 1; numbers.size() < wanted; number++) {
            numbers.add(number);
        }
        return numbers;
    }

    /** Waits until no component uses an old map, so that the first request already works. */
    private static void awaitSameRing(Gateway gateway, List<StorageNode> nodes, LoadBalancer balancer)
            throws IOException, InterruptedException {
        long end = System.nanoTime() + READY_LIMIT_NANOS;
        long latest = gateway.ring().version();
        while (balancer.nodeListVersion() != latest
                || nodes.stream().anyMatch(node -> node.ring().version() != latest)) {
            if (System.nanoTime() > end) {
                throw new IOException("The nodes did not all receive the ring map within 30 seconds");
            }
            Thread.sleep(10);
        }
    }
}
