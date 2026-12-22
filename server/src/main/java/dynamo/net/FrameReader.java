package dynamo.net;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/** Reads messages from one connection and puts split ones back together. Used by one thread. */
final class FrameReader {
    /** Stops a broken or hostile peer from filling the memory with unfinished messages. */
    private static final long MAX_UNFINISHED = 512L * 1024 * 1024;

    private final DataInputStream in;
    private final Map<Long, ByteArrayOutputStream> unfinished = new HashMap<>();
    private long unfinishedBytes;

    /** A complete message. */
    record Received(Frame.Header header, byte[] body) {}

    FrameReader(InputStream in) {
        this.in = new DataInputStream(in);
    }

    /**
     * Waits for the next complete message.
     *
     * @return the message, or null if the other side closed the connection between messages
     * @throws ProtocolException if the data is not a valid frame
     * @throws IOException if the connection fails in the middle of a frame
     */
    Received next() throws IOException {
        while (true) {
            int first = in.read();
            if (first < 0) {
                return null;
            }
            int length = first << 24 | in.readUnsignedByte() << 16 | in.readUnsignedShort();
            if (length < Frame.HEADER_BYTES || length > Frame.MAX_LENGTH) {
                throw new ProtocolException("Impossible frame length " + length);
            }
            int version = in.readUnsignedByte();
            if (version != Frame.PROTOCOL_VERSION) {
                throw new ProtocolException("Unknown protocol version " + version);
            }
            MessageType type = MessageType.of(in.readUnsignedByte());
            int more = in.readUnsignedByte();
            if (more > 1) {
                throw new ProtocolException("The More field must be 0 or 1, not " + more);
            }
            long requestId = in.readLong();
            long ringVersion = in.readLong();
            int timeLeft = in.readInt();
            byte[] trace = new byte[Frame.TRACE_BYTES];
            in.readFully(trace);
            byte[] body = new byte[length - Frame.HEADER_BYTES];
            in.readFully(body);
            if (more == 0 && !unfinished.containsKey(requestId)) {
                return new Received(new Frame.Header(type, requestId, ringVersion, timeLeft, trace), body);
            }
            unfinishedBytes += body.length;
            if (unfinishedBytes > MAX_UNFINISHED) {
                throw new ProtocolException("Too much unfinished data");
            }
            unfinished.computeIfAbsent(requestId, _ -> new ByteArrayOutputStream()).writeBytes(body);
            if (more == 0) {
                byte[] whole = unfinished.remove(requestId).toByteArray();
                unfinishedBytes -= whole.length;
                return new Received(new Frame.Header(type, requestId, ringVersion, timeLeft, trace), whole);
            }
        }
    }
}
