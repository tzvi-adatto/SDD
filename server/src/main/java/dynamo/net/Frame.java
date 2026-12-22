package dynamo.net;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;

/**
 * The unit sent over TCP (contracts/node-protocol.md "Frame"). A message whose body is too large for one frame is sent in
 * several frames with the same request ID (DU-17). {@link FrameReader} does the reverse.
 */
public final class Frame {
    /** The most bytes after the length field: 8 MB. */
    public static final int MAX_LENGTH = 8 * 1024 * 1024;

    /** The size of the trace context: trace ID, span ID, and flags. */
    public static final int TRACE_BYTES = 25;

    static final int PROTOCOL_VERSION = 1;
    static final int HEADER_BYTES = 1 + 1 + 1 + 8 + 8 + 4 + TRACE_BYTES;
    static final int MAX_BODY = MAX_LENGTH - HEADER_BYTES;

    private Frame() {}

    /**
     * Everything in a frame except the body.
     *
     * @param type what the body holds
     * @param requestId chosen by the sender; replies repeat it
     * @param ringVersion the sender's ring version, or 0 if it has no ring map
     * @param timeLeftMillis how long until the request expires, or 0 for no limit
     * @param trace the trace context, {@link #TRACE_BYTES} long; all zeros if there is no trace
     */
    public record Header(MessageType type, long requestId, long ringVersion, int timeLeftMillis, byte[] trace) {}

    /**
     * Writes a whole message, split into as many frames as it needs.
     *
     * @param out where to write
     * @param header the message's header
     * @param body the encoded message
     * @throws IOException if writing fails
     */
    public static void write(OutputStream out, Header header, byte[] body) throws IOException {
        for (int part = 0; part < parts(body); part++) {
            writePart(out, header, body, part);
        }
    }

    static int parts(byte[] body) {
        return Math.max(1, Math.ceilDiv(body.length, MAX_BODY));
    }

    static void writePart(OutputStream out, Header header, byte[] body, int part) throws IOException {
        int start = part * MAX_BODY;
        int length = Math.min(MAX_BODY, body.length - start);
        ByteBuffer buffer = ByteBuffer.allocate(4 + HEADER_BYTES);
        buffer.putInt(HEADER_BYTES + length)
                .put((byte) PROTOCOL_VERSION)
                .put((byte) header.type().code())
                .put((byte) (part < parts(body) - 1 ? 1 : 0))
                .putLong(header.requestId())
                .putLong(header.ringVersion())
                .putInt(header.timeLeftMillis())
                .put(header.trace());
        out.write(buffer.array());
        out.write(body, start, length);
    }
}
