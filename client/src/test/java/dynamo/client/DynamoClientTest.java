package dynamo.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** The contract in contracts/client-library.md, against a load balancer that answers whatever the test wants. */
class DynamoClientTest {
    private static final byte[] KEY = "cart 1/ü".getBytes(StandardCharsets.UTF_8);
    private static final String CONTEXT = "AQAAAAA";

    private final AtomicInteger requests = new AtomicInteger();
    private volatile Answer answer;
    private HttpServer server;
    private DynamoClient client;

    private interface Answer {
        void to(HttpExchange exchange) throws IOException;
    }

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            answer.to(exchange);
        });
        server.start();
        client = DynamoClient.connect(uri(server.getAddress().getPort()));
    }

    @AfterEach
    void stop() {
        client.close();
        server.stop(0);
    }

    @Test
    void returnsTheValueAndItsContext() {
        answer = json(200, "{\"versions\":[{\"value\":\"YXBwbGU=\"}],\"context\":\"" + CONTEXT + "\"}");

        GetResult result = client.get(KEY).orElseThrow();

        assertArrayEquals("apple".getBytes(StandardCharsets.UTF_8), result.values().getFirst());
        assertEquals(CONTEXT, result.context().encode());
        assertFalse(result.hasConflict());
    }

    @Test
    void returnsEveryVersionOfAConflict() {
        answer = json(200, "{\"versions\":[{\"value\":\"YQ==\"},{\"value\":\"\"}],\"context\":\"" + CONTEXT + "\"}");

        GetResult result = client.get(KEY).orElseThrow();

        assertTrue(result.hasConflict());
        assertEquals(2, result.values().size());
        assertEquals(0, result.values().get(1).length, "an empty value is a normal value");
    }

    @Test
    void notFoundIsEmptyAndNotAnError() {
        answer = json(404, "{\"error\":\"NOT_FOUND\",\"message\":\"no\",\"traceId\":\"t\"}");

        assertTrue(client.get(KEY).isEmpty());
    }

    @Test
    void sendsTheKeyTheValueAndTheContext() {
        List<String> seen = new ArrayList<>();
        answer = exchange -> {
            seen.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath());
            seen.add(String.valueOf(exchange.getRequestHeaders().getFirst("X-Dynamo-Context")));
            seen.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            json(200, "{\"context\":\"AQAAAAB\"}").to(exchange);
        };

        Context next = client.put(KEY, Context.decode(CONTEXT), "pear".getBytes(StandardCharsets.UTF_8));
        client.put(new byte[] {0, -1}, Context.empty(), new byte[0]);

        assertEquals("AQAAAAB", next.encode());
        assertEquals(List.of("PUT /kv/cart%201%2F%C3%BC", CONTEXT, "pear", "PUT /kv/%00%FF", "null", ""), seen);
    }

    @Test
    void eachErrorHasItsOwnException() {
        throwsFor(InvalidRequestException.class, 400, "INVALID_REQUEST");
        throwsFor(InvalidRequestException.class, 413, "TOO_LARGE");
        throwsFor(UnavailableException.class, 503, "UNAVAILABLE");
        answer = error(503, "READ_FAILED");
        assertThrows(ReadFailedException.class, () -> client.get(KEY));
        answer = error(504, "WRITE_OUTCOME_UNKNOWN");
        DynamoException unknown = assertThrows(WriteOutcomeUnknownException.class, this::put);
        assertEquals("trace-1", unknown.traceId().orElseThrow());
        assertThrows(InvalidRequestException.class, () -> Context.decode("not a context!"));
    }

    @Test
    void anAnswerItCannotUnderstandIsAFailure() {
        for (Answer bad : List.of(json(200, "{"), json(200, "{\"versions\":[]}"), json(200, "[]"),
                json(200, "{\"versions\":[{\"value\":\"%\"}],\"context\":\"not a context\"}"), json(500, "oops"), json(302, ""), error(503, "SOMETHING_NEW"))) {
            answer = bad;
            assertThrows(ReadFailedException.class, () -> client.get(KEY));
            assertThrows(WriteOutcomeUnknownException.class, this::put);
        }
    }

    @Test
    void aLostConnectionIsAFailureAndAWriteIsNeverSentTwice() {
        answer = HttpExchange::close;

        assertThrows(WriteOutcomeUnknownException.class, this::put);
        assertEquals(1, requests.get());
        assertThrows(ReadFailedException.class, () -> client.get(KEY));
    }

    @Test
    void anErrorIsNotRetried() {
        answer = error(503, "UNAVAILABLE");

        assertThrows(UnavailableException.class, () -> client.get(KEY));
        assertThrows(UnavailableException.class, this::put);
        assertEquals(2, requests.get(), "each call sends one request");
    }

    @Test
    void givesUpAfterTwoSeconds() {
        answer = _ -> sleep(4_000);
        assertTakesTwoSeconds(() -> assertThrows(ReadFailedException.class, () -> client.get(KEY)));
        assertTakesTwoSeconds(() -> assertThrows(WriteOutcomeUnknownException.class, this::put));
        // The status arrives, but the rest of the answer does not.
        answer = exchange -> {
            exchange.sendResponseHeaders(200, 100);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            sleep(4_000);
        };
        assertTakesTwoSeconds(() -> assertThrows(ReadFailedException.class, () -> client.get(KEY)));
        assertEquals(3, requests.get());
    }

    @Test
    void anUnreachableLoadBalancerIsUnavailable() throws IOException {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        try (DynamoClient nobody = DynamoClient.connect(uri(port))) {
            assertThrows(UnavailableException.class, () -> nobody.get(KEY));
            assertThrows(UnavailableException.class, () -> nobody.put(KEY, Context.empty(), new byte[0]));
        }
    }

    @Test
    void aConnectionLostInTheMiddleOfAWriteIsNotCalledUnavailable() throws Exception {
        try (ServerSocket raw = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
                DynamoClient cut = DynamoClient.connect(uri(raw.getLocalPort()))) {
            Thread.ofVirtual().start(() -> {
                try (Socket socket = raw.accept()) {
                    socket.getInputStream().read();
                } catch (IOException e) {
                    // The test is over.
                }
            });
            assertThrows(WriteOutcomeUnknownException.class, () -> cut.put(KEY, Context.empty(), new byte[100_000]));
        }
    }

    @Test
    void severalThreadsCanShareOneClient() throws Exception {
        answer = exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            String text = java.util.Base64.getEncoder().encodeToString(
                    exchange.getRequestURI().getRawPath().substring(4).getBytes(StandardCharsets.UTF_8));
            json(200, body.length > 0 ? "{\"context\":\"" + CONTEXT + "\"}"
                    : "{\"versions\":[{\"value\":\"" + text + "\"}],\"context\":\"" + CONTEXT + "\"}").to(exchange);
        };
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> calls = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                String key = "key-" + i;
                calls.add(threads.submit(() -> {
                    client.put(key.getBytes(StandardCharsets.UTF_8), Context.empty(), new byte[] {1});
                    byte[] value = client.get(key.getBytes(StandardCharsets.UTF_8)).orElseThrow().values().getFirst();
                    assertEquals(key, new String(value, StandardCharsets.UTF_8));
                }));
            }
            for (Future<?> call : calls) {
                call.get();
            }
        }
        assertEquals(400, requests.get());
    }

    private void put() {
        client.put(KEY, Context.empty(), new byte[] {1});
    }

    private void throwsFor(Class<? extends DynamoException> expected, int status, String code) {
        answer = error(status, code);
        assertThrows(expected, () -> client.get(KEY));
        assertThrows(expected, this::put);
    }

    private static void assertTakesTwoSeconds(Executable call) {
        long start = System.nanoTime();
        try {
            call.execute();
        } catch (Throwable e) {
            throw new AssertionError(e);
        }
        double seconds = (System.nanoTime() - start) / 1e9;
        assertTrue(seconds > 1.8 && seconds < 3, "took " + seconds + " seconds");
    }

    private static Answer error(int status, String code) {
        return json(status, "{\"error\":\"" + code + "\",\"message\":\"why\",\"traceId\":\"trace-1\"}");
    }

    private static Answer json(int status, String body) {
        return exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        };
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static URI uri(int port) {
        return URI.create("http://127.0.0.1:" + port);
    }
}
