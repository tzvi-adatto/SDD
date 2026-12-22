package dynamo.obs;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import java.nio.ByteBuffer;
import java.util.HexFormat;
import java.util.function.UnaryOperator;

/** Carries the trace context between components, so that one request makes one trace (design §10). */
public final class Tracing {
    private static final int TRACE_ID_BYTES = 16;
    private static final int SPAN_ID_BYTES = 8;
    private static final HexFormat HEX = HexFormat.of();

    private static final TextMapGetter<UnaryOperator<String>> HEADERS = new TextMapGetter<>() {
        @Override
        public String get(UnaryOperator<String> headers, String name) {
            return headers.apply(name);
        }
    };

    private Tracing() {}

    /**
     * Returns the calling thread's trace context in the form used by TCP frames.
     *
     * @return trace ID, span ID, and flags; all zeros if there is no trace
     */
    public static byte[] currentBytes() {
        SpanContext span = Span.current().getSpanContext();
        ByteBuffer bytes = ByteBuffer.allocate(TRACE_ID_BYTES + SPAN_ID_BYTES + 1);
        if (span.isValid()) {
            bytes.put(span.getTraceIdBytes()).put(span.getSpanIdBytes()).put(span.getTraceFlags().asByte());
        }
        return bytes.array();
    }

    /**
     * Reads the trace context of a TCP frame.
     *
     * @param bytes what {@link #currentBytes} returned on the sender
     * @return a context to use as the parent of new spans
     */
    public static Context fromBytes(byte[] bytes) {
        SpanContext span = SpanContext.createFromRemoteParent(
                HEX.formatHex(bytes, 0, TRACE_ID_BYTES),
                HEX.formatHex(bytes, TRACE_ID_BYTES, TRACE_ID_BYTES + SPAN_ID_BYTES),
                TraceFlags.fromByte(bytes[TRACE_ID_BYTES + SPAN_ID_BYTES]),
                TraceState.getDefault());
        return span.isValid() ? Context.root().with(Span.wrap(span)) : Context.root();
    }

    /**
     * Reads the standard {@code traceparent} header of an HTTP request.
     *
     * @param headers returns a header's value, or null
     * @return a context to use as the parent of new spans
     */
    public static Context fromHttp(UnaryOperator<String> headers) {
        return W3CTraceContextPropagator.getInstance().extract(Context.root(), headers, HEADERS);
    }
}
