package dynamo.obs;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongHistogram;
import java.util.List;
import java.util.function.LongSupplier;

/** The metrics of User Story 1 (contracts/telemetry.md "Metrics"). Recording never waits. */
public final class RequestMetrics {
    private static final AttributeKey<String> OPERATION = AttributeKey.stringKey("operation");
    private static final AttributeKey<String> RESULT = AttributeKey.stringKey("result");
    private static final AttributeKey<String> SIZE = AttributeKey.stringKey("size");
    private static final AttributeKey<String> ROLE = AttributeKey.stringKey("role");
    private static final int SMALL_VALUE = 100 * 1024;
    private static final double NANOS = 1e9;

    private final DoubleHistogram requests;
    private final DoubleHistogram coordinated;
    private final LongCounter nodeRequests;
    private final LongHistogram clockEntries;
    private final DoubleHistogram storageReads;
    private final LongCounter flushes;
    private final LongCounter compactions;
    private final Telemetry telemetry;

    /** What a client asked for. */
    public enum Operation {
        /** A read. */
        GET("get"),
        /** A write. */
        PUT("put");

        private final String label;

        Operation(String label) {
            this.label = label;
        }
    }

    /**
     * Creates the metrics of one component. Each component records only the ones it measures.
     *
     * @param telemetry the component's telemetry
     */
    public RequestMetrics(Telemetry telemetry) {
        this.telemetry = telemetry;
        requests = telemetry.latency("dynamo.request.duration", "Time from receiving a request to answering it");
        coordinated = telemetry.latency("dynamo.coordinator.duration", "Time the coordinator needs for a request");
        nodeRequests = telemetry.meter().counterBuilder("dynamo.node.requests")
                .setDescription("Reads and writes that this node handled as a holder of the key").build();
        clockEntries = telemetry.meter().histogramBuilder("dynamo.clock.entries").ofLongs()
                .setDescription("Entries in the vector clock of each new version")
                .setExplicitBucketBoundariesAdvice(List.of(1L, 2L, 5L, 10L, 20L, 50L, 100L)).build();
        storageReads = telemetry.latency("dynamo.storage.read.duration", "Time to read a key from local storage");
        flushes = telemetry.meter().counterBuilder("dynamo.storage.flushes")
                .setDescription("Memtables written to disk").build();
        compactions = telemetry.meter().counterBuilder("dynamo.storage.compactions")
                .setDescription("Merges of sorted files").build();
    }

    /**
     * Records a finished client request at the load balancer.
     *
     * @param operation what the client asked for
     * @param result {@code ok} or an error code in lower case
     * @param valueBytes the size of the largest value sent or returned
     * @param nanos how long it took
     */
    public void request(Operation operation, String result, long valueBytes, long nanos) {
        requests.record(nanos / NANOS, Attributes.of(OPERATION, operation.label, RESULT, result,
                SIZE, valueBytes <= SMALL_VALUE ? "small" : "large"));
    }

    /**
     * Records a finished request at its coordinator.
     *
     * @param operation what the client asked for
     * @param ok whether enough nodes answered
     * @param nanos how long it took
     */
    public void coordinated(Operation operation, boolean ok, long nanos) {
        coordinated.record(nanos / NANOS, Attributes.of(OPERATION, operation.label, RESULT, ok ? "ok" : "failed"));
    }

    /**
     * Counts a read or write on a node that holds the key.
     *
     * @param operation what the node did
     * @param primary whether the node is the token's primary
     */
    public void handled(Operation operation, boolean primary) {
        nodeRequests.add(1, Attributes.of(OPERATION, operation.label, ROLE, primary ? "primary" : "replica"));
    }

    /**
     * Records the clock size of a new version.
     *
     * @param entries the number of entries
     */
    public void clockSize(int entries) {
        clockEntries.record(entries);
    }

    /**
     * Records a read from local storage.
     *
     * @param nanos how long it took
     */
    public void storageRead(long nanos) {
        storageReads.record(nanos / NANOS);
    }

    /** Counts a memtable written to disk. */
    public void flushed() {
        flushes.add(1);
    }

    /** Counts a merge of files. */
    public void compacted() {
        compactions.add(1);
    }

    /**
     * Reports the size of the data that is only in memory.
     *
     * @param bytes gives the current size
     */
    public void watchMemtable(LongSupplier bytes) {
        telemetry.meter().gaugeBuilder("dynamo.storage.memtable.bytes").ofLongs().setUnit("By")
                .setDescription("Data that is only in memory")
                .buildWithCallback(measurement -> measurement.record(bytes.getAsLong()));
    }

    /**
     * Reports the ring version that this component uses.
     *
     * @param version gives the current version
     */
    public void watchRingVersion(LongSupplier version) {
        telemetry.meter().gaugeBuilder("dynamo.ring.version").ofLongs()
                .setDescription("Version of the ring map in use")
                .buildWithCallback(measurement -> measurement.record(version.getAsLong()));
    }
}
