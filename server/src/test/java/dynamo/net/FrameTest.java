package dynamo.net;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.ring.HostPort;
import dynamo.ring.Key;
import dynamo.ring.Node;
import dynamo.ring.RingMap;
import dynamo.ring.TokenAssignment;
import dynamo.versioning.ClockEntryId;
import dynamo.versioning.ObjectVersion;
import dynamo.versioning.VectorClock;
import dynamo.versioning.VersionSet;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Frames and messages in contracts/node-protocol.md. */
class FrameTest {
    private static final UUID ID = new UUID(1, 2);
    private static final Key KEY = Key.of(new byte[] {1, 2, 3});
    private static final Node NODE = new Node(ID, new HostPort("127.0.0.1", 7001), "rack-1");
    private static final VectorClock CLOCK = VectorClock.of(Map.of(new ClockEntryId(ID, 3, 4), 5L));
    private static final VersionSet VERSIONS = VersionSet.of(new ObjectVersion(CLOCK, new byte[] {9, 8}));
    private static final List<Message.KeyDigests> DIGESTS =
            List.of(new Message.KeyDigests(KEY, List.of(VERSIONS.versions().getFirst().digest())));

    private static List<Message> everyMessage() {
        RingMap map = new RingMap(ID, 1, 3, 1, 2,
                Collections.nCopies(16, new TokenAssignment(ID, List.of())), List.of(NODE));
        List<Message> all = new ArrayList<>(List.of(
                new Message.ClientGet(KEY, OptionalInt.empty()),
                new Message.ClientGet(KEY, OptionalInt.of(3)),
                new Message.ClientPut(KEY, CLOCK, new byte[] {7}),
                new Message.CoordinatePut(KEY, VectorClock.empty(), new byte[0]),
                new Message.ReplicaGet(KEY),
                new Message.ReplicaPut(KEY, VERSIONS, null),
                new Message.ReplicaPut(KEY, VERSIONS, ID),
                new Message.Ping(),
                new Message.HintOffer(DIGESTS),
                new Message.TreeCompare(5, 2, List.of(new byte[32], new byte[32])),
                new Message.RangeDigests(5, List.of(0, 1023)),
                new Message.FetchVersions(DIGESTS),
                new Message.Register(NODE),
                new Message.Register(new Node(ID, new HostPort("::1", 7001), null)),
                new Message.RegisterLb(new HostPort("127.0.0.1", 7002)),
                new Message.GetRing(),
                new Message.PushRing(map),
                new Message.PushNodes(7, List.of(NODE)),
                new Message.StartTransfer(3, NODE),
                new Message.TransferChunk(3, List.of(new Message.KeyVersions(KEY, VERSIONS))),
                new Message.AddNode(null),
                new Message.AddNode("rack-2"),
                new Message.RemoveNode(ID, true),
                new Message.RepairToken(3),
                new Message.GetStatus()));
        all.addAll(List.of(
                new Message.Accepted(),
                new Message.Ok(),
                new Message.Pong(ID, 12),
                new Message.Found(VERSIONS),
                new Message.Found(VersionSet.empty()),
                new Message.Stored(CLOCK),
                new Message.Digests(DIGESTS),
                new Message.Positions(List.of(4, 5)),
                new Message.Batch(List.of(new Message.KeyVersions(KEY, VERSIONS))),
                new Message.Ring(map),
                new Message.Nodes(7, List.of(NODE)),
                new Message.Text("{}")));
        for (ErrorCode code : ErrorCode.values()) {
            all.add(new Message.Failure(code, "why"));
        }
        return all;
    }

    @Test
    void everyMessageSurvivesEncoding() throws IOException {
        Set<MessageType> covered = EnumSet.noneOf(MessageType.class);
        for (Message message : everyMessage()) {
            byte[] trace = new byte[Frame.TRACE_BYTES];
            new Random(1).nextBytes(trace);
            ByteArrayOutputStream wire = new ByteArrayOutputStream();
            Frame.write(wire, new Frame.Header(message.type(), 42, 7, 350, trace), message.encode());

            FrameReader.Received received = new FrameReader(in(wire)).next();

            // Byte arrays have no useful equals, so the encoded forms are compared.
            assertEquals(message.type(), received.header().type());
            assertArrayEquals(message.encode(), Message.decode(message.type(), received.body()).encode(),
                    message.type().name());
            assertEquals(42, received.header().requestId());
            assertEquals(7, received.header().ringVersion());
            assertEquals(350, received.header().timeLeftMillis());
            assertArrayEquals(trace, received.header().trace());
            covered.add(message.type());
        }
        assertEquals(EnumSet.allOf(MessageType.class), covered, "every message type is tested");
    }

    @Test
    void decodedMessagesHoldTheSameData() {
        Message.ReplicaPut put = (Message.ReplicaPut) roundTrip(new Message.ReplicaPut(KEY, VERSIONS, ID));
        assertEquals(KEY, put.key());
        assertEquals(VERSIONS, put.versions());
        assertEquals(ID, put.intendedNode());
        assertNull(((Message.ReplicaPut) roundTrip(new Message.ReplicaPut(KEY, VERSIONS, null))).intendedNode());
        Message.Failure failure = (Message.Failure) roundTrip(new Message.Failure(ErrorCode.STALE_RING, "old map"));
        assertEquals(ErrorCode.STALE_RING, failure.code());
        assertEquals("old map", failure.message());
    }

    @Test
    void largeBodiesAreSplitAndOtherMessagesCanComeInBetween() throws IOException {
        byte[] large = new byte[20 * 1024 * 1024];
        new Random(2).nextBytes(large);
        byte[] trace = new byte[Frame.TRACE_BYTES];
        ByteArrayOutputStream one = new ByteArrayOutputStream();
        Frame.write(one, new Frame.Header(MessageType.FOUND, 1, 0, 0, trace), large);
        ByteArrayOutputStream two = new ByteArrayOutputStream();
        Frame.write(two, new Frame.Header(MessageType.OK, 2, 0, 0, trace), new byte[0]);

        byte[] wire = one.toByteArray();
        int firstFrame = 4 + ByteBuffer.wrap(wire).getInt();
        assertEquals(Frame.MAX_LENGTH, firstFrame - 4);
        ByteArrayOutputStream mixed = new ByteArrayOutputStream();
        mixed.write(wire, 0, firstFrame);
        mixed.write(two.toByteArray());
        mixed.write(wire, firstFrame, wire.length - firstFrame);

        FrameReader reader = new FrameReader(in(mixed));
        assertEquals(2, reader.next().header().requestId());
        FrameReader.Received whole = reader.next();
        assertEquals(1, whole.header().requestId());
        assertArrayEquals(large, whole.body());
        assertNull(reader.next(), "the end of the connection");
    }

    @Test
    void rejectsUnknownAndDamagedFrames() throws IOException {
        ByteArrayOutputStream good = new ByteArrayOutputStream();
        Frame.write(good, new Frame.Header(MessageType.PING, 1, 0, 0, new byte[Frame.TRACE_BYTES]), new byte[0]);

        assertProtocolError(good.toByteArray(), 4, 2);      // protocol version
        assertProtocolError(good.toByteArray(), 5, 120);    // type
        assertProtocolError(good.toByteArray(), 6, 2);      // more
        assertProtocolError(good.toByteArray(), 0, 0x7F);   // length
        for (int length = 1; length < good.size(); length++) {
            byte[] cut = Arrays.copyOf(good.toByteArray(), length);
            assertThrows(IOException.class, () -> new FrameReader(new ByteArrayInputStream(cut)).next());
        }
        assertThrows(IllegalArgumentException.class, () -> Message.decode(MessageType.CLIENT_GET, new byte[] {1}));
        assertThrows(IllegalArgumentException.class, () -> Message.decode(MessageType.PING, new byte[] {1}));
    }

    @Test
    void anUnknownFrameClosesTheConnection() throws Exception {
        AtomicInteger handled = new AtomicInteger();
        try (RpcServer server = new RpcServer("test", new HostPort("127.0.0.1", 0), () -> 0L, request -> {
                    handled.incrementAndGet();
                    return new Message.Ok();
                });
                Socket socket = new Socket(server.address().host(), server.address().port())) {
            socket.setSoTimeout(3_000);
            ByteArrayOutputStream bad = new ByteArrayOutputStream();
            Frame.write(bad, new Frame.Header(MessageType.PING, 1, 0, 0, new byte[Frame.TRACE_BYTES]), new byte[0]);
            byte[] bytes = bad.toByteArray();
            bytes[5] = 120;
            socket.getOutputStream().write(bytes);
            assertEquals(-1, socket.getInputStream().read());
            assertEquals(0, handled.get());
        }
    }

    private static void assertProtocolError(byte[] frame, int index, int value) {
        byte[] bad = frame.clone();
        bad[index] = (byte) value;
        assertThrows(ProtocolException.class, () -> new FrameReader(new ByteArrayInputStream(bad)).next());
    }

    private static Message roundTrip(Message message) {
        return Message.decode(message.type(), message.encode());
    }

    private static ByteArrayInputStream in(ByteArrayOutputStream wire) {
        return new ByteArrayInputStream(wire.toByteArray());
    }
}
