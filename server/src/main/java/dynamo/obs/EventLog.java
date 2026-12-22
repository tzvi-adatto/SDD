package dynamo.obs;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Writes one JSON record per event (contracts/telemetry.md "Logs"). Records go to the Collector. Warnings and errors are
 * also printed to the terminal. Details must never contain keys or values.
 */
public final class EventLog {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Logger logger;
    private final String service;
    private final String nodeId;
    private final LongSupplier ringVersion;

    EventLog(Logger logger, String service, String nodeId, LongSupplier ringVersion) {
        this.logger = logger;
        this.service = service;
        this.nodeId = nodeId;
        this.ringVersion = ringVersion;
    }

    /**
     * Records something normal.
     *
     * @param event the event's name, such as {@code membership.changed}
     * @param details more facts, without keys or values
     */
    public void info(String event, Map<String, ?> details) {
        write(Severity.INFO, event, details);
    }

    /**
     * Records a problem that the component can handle.
     *
     * @param event the event's name
     * @param details more facts, without keys or values
     */
    public void warn(String event, Map<String, ?> details) {
        write(Severity.WARN, event, details);
    }

    /**
     * Records a problem that needs attention.
     *
     * @param event the event's name
     * @param details more facts, without keys or values
     */
    public void error(String event, Map<String, ?> details) {
        write(Severity.ERROR, event, details);
    }

    private void write(Severity severity, String event, Map<String, ?> details) {
        Instant time = Instant.now();
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("time", time.toString());
        entry.put("level", severity.name());
        entry.put("service", service);
        entry.put("nodeId", nodeId);
        entry.put("ringVersion", ringVersion.getAsLong());
        SpanContext span = Span.current().getSpanContext();
        entry.put("traceId", span.isValid() ? span.getTraceId() : "");
        entry.put("event", event);
        details.forEach(entry::putIfAbsent);
        String json;
        try {
            json = JSON.writeValueAsString(entry);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("The details of " + event + " have no JSON form", e);
        }
        logger.logRecordBuilder().setTimestamp(time).setSeverity(severity).setSeverityText(severity.name())
                .setBody(json).emit();
        if (severity != Severity.INFO) {
            System.err.printf("%-5s %s %s %s%n", severity, service, event, details);
        }
    }
}
