package dynamo.obs;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.config.Settings;
import dynamo.net.Frame;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Scope;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Trace context over HTTP and TCP, and behavior without a Collector. */
class TracingTest {
    @Test
    void survivesATcpFrame() {
        assertArrayEquals(new byte[Frame.TRACE_BYTES], Tracing.currentBytes());
        assertFalse(Span.fromContext(Tracing.fromBytes(new byte[Frame.TRACE_BYTES])).getSpanContext().isValid());

        try (Telemetry telemetry = Telemetry.start(Settings.load(null, Map.of("telemetry.endpoint", "")), "test", "1")) {
            Span span = telemetry.tracer().spanBuilder("request").startSpan();
            try (Scope _ = span.makeCurrent()) {
                SpanContext received = Span.fromContext(Tracing.fromBytes(Tracing.currentBytes())).getSpanContext();
                assertEquals(span.getSpanContext().getTraceId(), received.getTraceId());
                assertEquals(span.getSpanContext().getSpanId(), received.getSpanId());
                assertTrue(received.isSampled());
            }
        }
    }

    @Test
    void readsTheStandardHttpHeader() {
        Map<String, String> headers = Map.of("traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-00");
        SpanContext parent = Span.fromContext(Tracing.fromHttp(headers::get)).getSpanContext();

        assertEquals("0af7651916cd43dd8448eb211c80319c", parent.getTraceId());
        assertFalse(parent.isSampled(), "the client decided not to record this trace");
        assertFalse(Span.fromContext(Tracing.fromHttp(_ -> "nonsense")).getSpanContext().isValid());
    }

    @Test
    void aMissingCollectorDelaysNothing() {
        Settings settings = Settings.load(null, Map.of("telemetry.endpoint", "http://127.0.0.1:9"));
        long start = System.nanoTime();
        try (Telemetry telemetry = Telemetry.start(settings, "test", "1")) {
            for (int i = 0; i < 20_000; i++) {
                telemetry.tracer().spanBuilder("request").startSpan().end();
            }
            telemetry.log(() -> 1).info("test.event", Map.of("number", 1));
            assertTrue(System.nanoTime() - start < 2_000_000_000L, "creating spans never waits");
        }
        assertTrue(System.nanoTime() - start < 6_000_000_000L, "closing gives up after 3 seconds");
    }
}
