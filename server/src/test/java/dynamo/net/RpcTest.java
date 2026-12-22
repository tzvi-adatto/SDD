package dynamo.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.ring.HostPort;
import dynamo.ring.Key;
import dynamo.versioning.ClockEntryId;
import dynamo.versioning.ObjectVersion;
import dynamo.versioning.VectorClock;
import dynamo.versioning.VersionSet;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Requests and replies over real connections, including the limits in contracts/node-protocol.md "Timing". */
class RpcTest {
    private static final HostPort ANY = new HostPort("127.0.0.1", 0);
    private static final Key KEY = Key.of(new byte[] {1});

    private final RpcClient client = new RpcClient("client", 100, () -> 3L, () -> new byte[Frame.TRACE_BYTES]);

    @AfterEach
    void stop() {
        FaultHook.install(null);
        client.close();
    }

    @Test
    void manyRequestsShareOneConnectionAndRepliesArriveInAnyOrder() throws Exception {
        try (RpcServer server = server(request -> {
            int token = ((Message.RepairToken) request.message()).token();
            assertEquals(3, request.ringVersion());
            assertTrue(request.deadline().remainingMillis() <= 5_000);
            Thread.sleep(50 - token % 50);
            return new Message.Text(String.valueOf(token));
        })) {
            List<CompletableFuture<Message>> replies = new ArrayList<>();
            for (int i = 0; i < 500; i++) {
                replies.add(client.send(server.address(), new Message.RepairToken(i), Deadline.after(5_000)));
            }
            for (int i = 0; i < 500; i++) {
                assertEquals(new Message.Text(String.valueOf(i)), replies.get(i).get());
            }
            assertEquals(1, server.openConnections());
        }
    }

    @Test
    void acceptedLetsACoordinatorTakeLongerThanTheReplyLimit() throws Exception {
        try (RpcServer server = server(request -> {
            Thread.sleep(300);
            return new Message.Found(VersionSet.empty());
        })) {
            Message slowButAccepted = client.call(
                    server.address(), new Message.ClientGet(KEY, OptionalInt.empty()), Deadline.after(2_000));
            assertInstanceOf(Message.Found.class, slowButAccepted);

            long start = System.nanoTime();
            RpcException missed = assertThrows(RpcException.class,
                    () -> client.call(server.address(), new Message.ReplicaGet(KEY), Deadline.after(2_000)));
            assertEquals(RpcException.Kind.NO_REPLY, missed.kind());
            assertTrue(System.nanoTime() - start < 250_000_000, "gives up after about 100 ms");

            assertInstanceOf(Message.Found.class,
                    client.send(server.address(), new Message.ReplicaGet(KEY), Deadline.after(2_000)).get(),
                    "a late reply still counts for a sender that keeps waiting");
        }
    }

    @Test
    void stopsWaitingAtTheDeadline() throws Exception {
        try (RpcServer server = server(_ -> {
            Thread.sleep(3_000);
            return new Message.Ok();
        })) {
            long start = System.nanoTime();
            RpcException late = assertThrows(RpcException.class, () -> client.call(
                    server.address(), new Message.ClientGet(KEY, OptionalInt.empty()), Deadline.after(200)));
            assertEquals(RpcException.Kind.NO_REPLY, late.kind());
            assertTrue(System.nanoTime() - start < 1_000_000_000);
        }
    }

    @Test
    void tellsAnUndeliveredRequestApartFromAnUnansweredOne() throws Exception {
        HostPort nobody;
        try (ServerSocket socket = new ServerSocket(0)) {
            nobody = new HostPort("127.0.0.1", socket.getLocalPort());
        }
        assertEquals(RpcException.Kind.NOT_SENT, failure(nobody).kind());

        try (RpcServer server = server(_ -> new Message.Ok())) {
            FaultHook.install(traffic -> traffic.reply() ? FaultHook.Effect.DROP : FaultHook.Effect.NONE);
            assertEquals(RpcException.Kind.NO_REPLY, failure(server.address()).kind());
            FaultHook.install(_ -> FaultHook.Effect.DROP);
            assertEquals(RpcException.Kind.NO_REPLY, failure(server.address()).kind());
            FaultHook.install(_ -> new FaultHook.Effect(false, 20));
            assertEquals(new Message.Ok(), client.call(server.address(), new Message.Ping(), Deadline.after(1_000)));
        }
    }

    @Test
    void passesOnErrorsAndHidesUnexpectedOnes() throws Exception {
        try (RpcServer server = server(request -> {
            if (request.message() instanceof Message.GetRing) {
                throw new RequestFailedException(ErrorCode.NOT_RESPONSIBLE, "not mine");
            }
            throw new IOException("secret detail");
        })) {
            RpcException refused = assertThrows(RpcException.class,
                    () -> client.call(server.address(), new Message.GetRing(), Deadline.after(1_000)));
            assertEquals(ErrorCode.NOT_RESPONSIBLE, refused.code());
            RpcException internal = failure(server.address());
            assertEquals(ErrorCode.INTERNAL, internal.code());
            assertTrue(!internal.getMessage().contains("secret"));
        }
    }

    @Test
    void reconnectsAfterTheServerRestarts() throws Exception {
        HostPort address;
        try (RpcServer first = server(_ -> new Message.Ok())) {
            address = first.address();
            client.call(address, new Message.Ping(), Deadline.after(1_000));
        }
        try (RpcServer second = new RpcServer("server", address, () -> 0L, _ -> new Message.Text("second"))) {
            Message reply = null;
            for (int attempt = 0; reply == null && attempt < 20; attempt++) {
                try {
                    reply = client.call(second.address(), new Message.Ping(), Deadline.after(1_000));
                } catch (RpcException e) {
                    Thread.sleep(20); // The client has not noticed the closed connection yet.
                }
            }
            assertEquals(new Message.Text("second"), reply);
        }
    }

    @Test
    void carriesBodiesLargerThanOneFrame() throws Exception {
        byte[] value = new byte[1024 * 1024];
        VersionSet many = VersionSet.empty();
        for (int i = 1; i <= 12; i++) {
            many = many.add(new ObjectVersion(
                    VectorClock.of(Map.of(new ClockEntryId(new UUID(0, i), 1, 1), 1L)), value));
        }
        VersionSet versions = many;
        try (RpcServer server = server(_ -> new Message.Found(versions))) {
            Message reply = client.call(server.address(), new Message.ReplicaGet(KEY), Deadline.after(5_000), 5_000);
            assertEquals(versions, ((Message.Found) reply).versions());
        }
    }

    private RpcException failure(HostPort to) {
        return assertThrows(RpcException.class, () -> client.call(to, new Message.Ping(), Deadline.after(1_000)));
    }

    private static RpcServer server(RpcServer.Handler handler) throws IOException {
        return new RpcServer("server", ANY, () -> 0L, handler);
    }
}
