package dynamo.obs;

import dynamo.config.Settings;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.exporter.otlp.logs.OtlpGrpcLogRecordExporter;
import io.opentelemetry.exporter.otlp.metrics.OtlpGrpcMetricExporter;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.SdkLoggerProviderBuilder;
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.SdkMeterProviderBuilder;
import io.opentelemetry.sdk.metrics.export.MetricReader;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SdkTracerProviderBuilder;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * One component's connection to the OpenTelemetry Collector (design §10, contracts/telemetry.md). Every component has its
 * own, even when several run in one process. Data is sent in the background. If the Collector is slow or down, data is
 * dropped, and requests are never delayed.
 */
public final class Telemetry implements AutoCloseable {
    /** Bucket edges for request and storage times, in seconds (DU-11). */
    public static final List<Double> LATENCY_EDGES =
            List.of(0.005, 0.010, 0.025, 0.050, 0.100, 0.150, 0.200, 0.250, 0.300, 0.400, 0.500);

    private static final String SCOPE = "dynamo";
    private static final Duration EXPORT_INTERVAL = Duration.ofSeconds(5);
    private static final Duration EXPORT_TIMEOUT = Duration.ofSeconds(3);
    private static final int MAX_WAITING_SPANS = 8192;

    private final SdkMeterProvider meters;
    private final SdkTracerProvider tracers;
    private final SdkLoggerProvider loggers;
    private final String service;
    private final String instanceId;

    private Telemetry(String service, String instanceId, SdkMeterProvider meters, SdkTracerProvider tracers,
            SdkLoggerProvider loggers) {
        this.service = service;
        this.instanceId = instanceId;
        this.meters = meters;
        this.tracers = tracers;
        this.loggers = loggers;
    }

    /**
     * Starts telemetry for one component.
     *
     * @param settings gives the Collector's address and the share of requests to trace
     * @param service the component's kind, such as {@code dynamo-node}
     * @param instanceId tells components of one kind apart; the node ID for nodes
     * @return the telemetry, which must be closed
     */
    public static Telemetry start(Settings settings, String service, String instanceId) {
        Resource resource = resource(service, instanceId);
        SdkMeterProviderBuilder meterBuilder = SdkMeterProvider.builder().setResource(resource);
        SdkTracerProviderBuilder tracerBuilder = SdkTracerProvider.builder().setResource(resource)
                .setSampler(Sampler.parentBased(Sampler.traceIdRatioBased(settings.traceSampleRatio())));
        SdkLoggerProviderBuilder loggerBuilder = SdkLoggerProvider.builder().setResource(resource);
        if (settings.telemetryEndpoint().isEmpty()) {
            // Without any processor, the SDK would not create trace IDs, which error messages still need.
            return new Telemetry(service, instanceId, meterBuilder.build(),
                    tracerBuilder.addSpanProcessor(new DiscardSpans()).build(), loggerBuilder.build());
        }
        ExporterWarnings.quiet();
        String endpoint = settings.telemetryEndpoint().get().toString();
        // No retries: late data is worth less than a quick shutdown and a small memory footprint.
        SdkMeterProvider meters = meterBuilder.registerMetricReader(PeriodicMetricReader.builder(
                        OtlpGrpcMetricExporter.builder().setEndpoint(endpoint).setTimeout(EXPORT_TIMEOUT)
                                .setRetryPolicy(null).build())
                .setInterval(EXPORT_INTERVAL).build()).build();
        // The processors count what they drop, and those counts are exported like any other metric.
        SdkTracerProvider tracers = tracerBuilder.addSpanProcessor(BatchSpanProcessor.builder(
                        OtlpGrpcSpanExporter.builder().setEndpoint(endpoint).setTimeout(EXPORT_TIMEOUT)
                                .setRetryPolicy(null).build())
                .setScheduleDelay(EXPORT_INTERVAL).setMaxQueueSize(MAX_WAITING_SPANS).setMeterProvider(meters)
                .build()).build();
        SdkLoggerProvider loggers = loggerBuilder.addLogRecordProcessor(BatchLogRecordProcessor.builder(
                        OtlpGrpcLogRecordExporter.builder().setEndpoint(endpoint).setTimeout(EXPORT_TIMEOUT)
                                .setRetryPolicy(null).build())
                .setScheduleDelay(EXPORT_INTERVAL).setMeterProvider(meters).build()).build();
        return new Telemetry(service, instanceId, meters, tracers, loggers);
    }

    /**
     * Starts telemetry that hands its data to the caller instead of a Collector. Used by tests.
     *
     * @param service the component's kind
     * @param instanceId tells components of one kind apart
     * @param metrics reads the metrics
     * @param spans receives the spans
     * @return the telemetry, which must be closed
     */
    public static Telemetry forTest(String service, String instanceId, MetricReader metrics, SpanProcessor spans) {
        Resource resource = resource(service, instanceId);
        return new Telemetry(service, instanceId,
                SdkMeterProvider.builder().setResource(resource).registerMetricReader(metrics).build(),
                SdkTracerProvider.builder().setResource(resource).addSpanProcessor(spans).build(),
                SdkLoggerProvider.builder().setResource(resource).build());
    }

    private static final class DiscardSpans implements SpanProcessor {
        @Override
        public void onStart(Context parent, ReadWriteSpan span) {}

        @Override
        public boolean isStartRequired() {
            return false;
        }

        @Override
        public void onEnd(ReadableSpan span) {}

        @Override
        public boolean isEndRequired() {
            return false;
        }
    }

    private static Resource resource(String service, String instanceId) {
        return Resource.getDefault().merge(Resource.create(Attributes.of(
                AttributeKey.stringKey("service.name"), service,
                AttributeKey.stringKey("service.instance.id"), instanceId)));
    }

    /**
     * Returns where to create metrics.
     *
     * @return this component's meter
     */
    public Meter meter() {
        return meters.get(SCOPE);
    }

    /**
     * Returns where to create spans.
     *
     * @return this component's tracer
     */
    public Tracer tracer() {
        return tracers.get(SCOPE);
    }

    /**
     * Creates a histogram for times, with the bucket edges that the SLOs need.
     *
     * @param name the metric's name in contracts/telemetry.md
     * @param description what it measures
     * @return a histogram that records seconds
     */
    public DoubleHistogram latency(String name, String description) {
        return meter().histogramBuilder(name).setUnit("s").setDescription(description)
                .setExplicitBucketBoundariesAdvice(LATENCY_EDGES).build();
    }

    /**
     * Creates this component's event log.
     *
     * @param ringVersion gives the component's current ring version, or 0
     * @return the log
     */
    public EventLog log(LongSupplier ringVersion) {
        return new EventLog(loggers.get(SCOPE), service, instanceId, ringVersion);
    }

    /** Sends what is left, for at most 3 seconds, and stops. */
    @Override
    public void close() {
        CompletableResultCode.ofAll(List.of(tracers.shutdown(), loggers.shutdown(), meters.shutdown()))
                .join(EXPORT_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    }
}
