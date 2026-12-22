package dynamo.config;

import dynamo.ring.HostPort;
import java.io.IOException;
import java.io.Reader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.function.Function;

/**
 * The settings in contracts/cli-and-config.md. They are checked once at startup and never change afterwards.
 */
public final class Settings {
    private static final Map<String, String> DEFAULTS = defaultValues();

    private final Map<String, String> values;
    private final int n;
    private final int w;
    private final int r;
    private final int requestTimeoutMillis;
    private final int peerReplyTimeoutMillis;
    private final int tokensMinPerNode;
    private final int valueMaxBytes;
    private final int keyMaxBytes;
    private final long memtableBytes;
    private final int compactionFiles;
    private final HostPort lbHttpAddress;
    private final HostPort gatewayAddress;
    private final Optional<URI> telemetryEndpoint;
    private final double traceSampleRatio;

    private Settings(Map<String, String> values) {
        this.values = values;
        n = whole("cluster.n", 1, 100);
        w = whole("cluster.w", 1, n);
        r = whole("cluster.r", 1, n);
        peerReplyTimeoutMillis = whole("peer.reply.timeout.ms", 1, 60_000);
        requestTimeoutMillis = whole("request.timeout.ms", peerReplyTimeoutMillis, 600_000);
        whole("peer.down.after.misses", 1, 1_000);
        whole("peer.ping.interval.ms", 1, 3_600_000);
        tokensMinPerNode = whole("ring.tokens.min.per.node", 1, 4_096);
        whole("transfer.retry.interval.ms", 1, Integer.MAX_VALUE);
        valueMaxBytes = whole("value.max.bytes", 1, 64 * 1024 * 1024);
        keyMaxBytes = whole("key.max.bytes", 1, 64 * 1024);
        memtableBytes = whole("storage.memtable.bytes", 1, Integer.MAX_VALUE);
        compactionFiles = whole("storage.compaction.files", 2, 1_000);
        whole("handoff.check.interval.ms", 1, Integer.MAX_VALUE);
        whole("repair.interval.ms", 1, Integer.MAX_VALUE);
        whole("background.read.p99.limit.ms", 1, 60_000);
        lbHttpAddress = read("lb.http.address", HostPort::parse);
        read("console.http.address", HostPort::parse);
        gatewayAddress = read("gateway.address", HostPort::parse);
        telemetryEndpoint = read("telemetry.endpoint", Settings::endpoint);
        traceSampleRatio = read("telemetry.trace.sample.ratio", Settings::ratio);
    }

    private static Map<String, String> defaultValues() {
        Map<String, String> defaults = new LinkedHashMap<>();
        defaults.put("cluster.n", "3");
        defaults.put("cluster.w", "1");
        defaults.put("cluster.r", "2");
        defaults.put("request.timeout.ms", "500");
        defaults.put("peer.reply.timeout.ms", "100");
        defaults.put("peer.down.after.misses", "3");
        defaults.put("peer.ping.interval.ms", "1000");
        defaults.put("ring.tokens.min.per.node", "16");
        defaults.put("transfer.retry.interval.ms", "60000");
        defaults.put("value.max.bytes", "1048576");
        defaults.put("key.max.bytes", "1024");
        defaults.put("storage.memtable.bytes", "67108864");
        defaults.put("storage.compaction.files", "4");
        defaults.put("handoff.check.interval.ms", "10000");
        defaults.put("repair.interval.ms", "600000");
        defaults.put("background.read.p99.limit.ms", "50");
        defaults.put("lb.http.address", "127.0.0.1:8080");
        defaults.put("console.http.address", "127.0.0.1:8081");
        defaults.put("gateway.address", "127.0.0.1:7000");
        defaults.put("telemetry.endpoint", "http://localhost:4317");
        defaults.put("telemetry.trace.sample.ratio", "1.0");
        return Collections.unmodifiableMap(defaults);
    }

    /**
     * Returns every setting with its default.
     *
     * @return an unchangeable map from name to value
     */
    public static Map<String, String> defaults() {
        return DEFAULTS;
    }

    /**
     * Reads the settings. Anything not given keeps its default.
     *
     * @param file a Java properties file, or null for none
     * @param overrides values from command options, which win over the file
     * @return the checked settings
     * @throws SettingsException if the file cannot be read, a name is unknown, or a value is not allowed
     */
    public static Settings load(Path file, Map<String, String> overrides) {
        Map<String, String> values = new LinkedHashMap<>(DEFAULTS);
        if (file != null) {
            Properties properties = new Properties();
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                properties.load(reader);
            } catch (IOException | IllegalArgumentException e) {
                throw new SettingsException("Cannot read the settings file " + file + ": " + e);
            }
            properties.stringPropertyNames().forEach(name -> put(values, name, properties.getProperty(name)));
        }
        overrides.forEach((name, value) -> put(values, name, value));
        return new Settings(values);
    }

    private static void put(Map<String, String> values, String name, String value) {
        if (!DEFAULTS.containsKey(name)) {
            throw new SettingsException("Unknown setting \"" + name + "\"");
        }
        values.put(name, value.strip());
    }

    private int whole(String name, int min, int max) {
        return read(name, text -> {
            int value = Integer.parseInt(text);
            if (value < min || value > max) {
                throw new IllegalArgumentException("must be from " + min + " to " + max);
            }
            return value;
        });
    }

    private <T> T read(String name, Function<String, T> parser) {
        String text = values.get(name);
        try {
            return parser.apply(text);
        } catch (NumberFormatException e) {
            throw new SettingsException("Setting " + name + " is \"" + text + "\", which is not a number");
        } catch (IllegalArgumentException e) {
            throw new SettingsException("Setting " + name + " is \"" + text + "\": " + e.getMessage());
        }
    }

    private static Optional<URI> endpoint(String text) {
        if (text.isEmpty()) {
            return Optional.empty();
        }
        URI uri = URI.create(text);
        if (uri.getHost() == null || uri.getScheme() == null || !uri.getScheme().matches("https?")) {
            throw new IllegalArgumentException("expected an address such as http://localhost:4317");
        }
        return Optional.of(uri);
    }

    private static double ratio(String text) {
        double value = Double.parseDouble(text);
        if (!(value >= 0 && value <= 1)) {
            throw new IllegalArgumentException("must be from 0 to 1");
        }
        return value;
    }

    /**
     * Returns the number of copies of each token.
     *
     * @return {@code cluster.n}
     */
    public int n() {
        return n;
    }

    /**
     * Returns the acknowledgements a write needs.
     *
     * @return {@code cluster.w}
     */
    public int w() {
        return w;
    }

    /**
     * Returns the answers a read needs by default.
     *
     * @return {@code cluster.r}
     */
    public int r() {
        return r;
    }

    /**
     * Returns the limit for a whole read or write.
     *
     * @return {@code request.timeout.ms}
     */
    public int requestTimeoutMillis() {
        return requestTimeoutMillis;
    }

    /**
     * Returns the limit for a peer's first reply.
     *
     * @return {@code peer.reply.timeout.ms}
     */
    public int peerReplyTimeoutMillis() {
        return peerReplyTimeoutMillis;
    }

    /**
     * Returns the average number of tokens per node below which Q doubles.
     *
     * @return {@code ring.tokens.min.per.node}
     */
    public int tokensMinPerNode() {
        return tokensMinPerNode;
    }

    /**
     * Returns the largest value that can be stored.
     *
     * @return {@code value.max.bytes}
     */
    public int valueMaxBytes() {
        return valueMaxBytes;
    }

    /**
     * Returns the largest key that can be used.
     *
     * @return {@code key.max.bytes}
     */
    public int keyMaxBytes() {
        return keyMaxBytes;
    }

    /**
     * Returns the memtable size that triggers a flush.
     *
     * @return {@code storage.memtable.bytes}
     */
    public long memtableBytes() {
        return memtableBytes;
    }

    /**
     * Returns how many files of similar size trigger a merge.
     *
     * @return {@code storage.compaction.files}
     */
    public int compactionFiles() {
        return compactionFiles;
    }

    /**
     * Returns where the client API listens.
     *
     * @return {@code lb.http.address}
     */
    public HostPort lbHttpAddress() {
        return lbHttpAddress;
    }

    /**
     * Returns the gateway's TCP address.
     *
     * @return {@code gateway.address}
     */
    public HostPort gatewayAddress() {
        return gatewayAddress;
    }

    /**
     * Returns where telemetry is sent.
     *
     * @return {@code telemetry.endpoint}, or empty if export is off
     */
    public Optional<URI> telemetryEndpoint() {
        return telemetryEndpoint;
    }

    /**
     * Returns the share of requests to trace.
     *
     * @return {@code telemetry.trace.sample.ratio}, from 0 to 1
     */
    public double traceSampleRatio() {
        return traceSampleRatio;
    }
}
