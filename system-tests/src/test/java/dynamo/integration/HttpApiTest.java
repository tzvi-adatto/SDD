package dynamo.integration;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dynamo.TestCluster;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The client API in contracts/http-api.md, except {@code r} (Story 5) and the failure errors (Story 2). */
class HttpApiTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final int MAX_VALUE = 1024 * 1024;

    private static TestCluster cluster;

    @BeforeAll
    static void start() throws Exception {
        cluster = TestCluster.inOneProcess(3, Map.of());
    }

    @AfterAll
    static void stop() throws Exception {
        cluster.close();
        HTTP.close();
    }

    @Test
    void putThenGet() throws Exception {
        HttpResponse<String> put = put("cart-1", null, "apple".getBytes(StandardCharsets.UTF_8));
        assertEquals(200, put.statusCode(), put.body());
        assertEquals("application/json", put.headers().firstValue("Content-Type").orElseThrow());
        String context = JSON.readTree(put.body()).get("context").asText();

        JsonNode found = getWhenSpread("cart-1", context);
        assertEquals(1, found.get("versions").size());
        assertEquals("YXBwbGU=", found.get("versions").get(0).get("value").asText());
        assertEquals(context, found.get("context").asText());
    }

    @Test
    void unknownKeysAreNotFound() throws Exception {
        assertError(404, "NOT_FOUND", get("no-such-key"));
    }

    @Test
    void keysAreBytes() throws Exception {
        for (String key : new String[] {"%00%FF%2F%3F", "a+b", "%F0%9F%8D%8E", "a%20b", "~!$&'()*,;=:@", "a%2Fb"}) {
            byte[] value = key.getBytes(StandardCharsets.UTF_8);
            HttpResponse<String> put = put(key, null, value);
            assertEquals(200, put.statusCode(), key + ": " + put.body());
            JsonNode found = getWhenSpread(key, JSON.readTree(put.body()).get("context").asText());
            assertArrayEquals(value, found.get("versions").get(0).get("value").binaryValue());
        }
        assertEquals(404, get("a%2B%20b").statusCode(), "a+b and a%2B%20b are different keys");
        assertEquals(200, get("a%2Bb").statusCode(), "a plus sign stands for itself");
        assertEquals(200, get("%61%20%62").statusCode(), "encoding a letter does not change the key");
    }

    @Test
    void rejectsBadKeysAndPaths() throws Exception {
        assertError(400, "INVALID_REQUEST", get(""));
        assertError(400, "INVALID_REQUEST", put("", null, new byte[] {1}));
        assertError(400, "INVALID_REQUEST", get("a/b"));
        assertError(400, "INVALID_REQUEST", send("GET", "/", null, null));
        assertError(400, "INVALID_REQUEST", send("DELETE", "/kv/a", null, null));
    }

    @Test
    void sizeLimitsAreExactAndNothingIsStored() throws Exception {
        assertEquals(200, put("k".repeat(1024), null, new byte[] {1}).statusCode());
        assertError(413, "TOO_LARGE", put("k".repeat(1025), null, new byte[] {1}));
        assertError(413, "TOO_LARGE", get("k".repeat(1025)));
        assertEquals(200, put("largest", null, new byte[MAX_VALUE]).statusCode());

        assertError(413, "TOO_LARGE", put("too-large", null, new byte[MAX_VALUE + 1]));
        assertError(413, "TOO_LARGE", put("too-large", null, new byte[5 * MAX_VALUE]));
        Thread.sleep(200);
        assertEquals(404, get("too-large").statusCode());
        byte[] key = "too-large".getBytes(StandardCharsets.UTF_8);
        for (var node : cluster.preferenceList(key)) {
            assertTrue(cluster.heldBy(node, key).isEmpty());
        }
    }

    @Test
    void anEmptyValueIsStored() throws Exception {
        HttpResponse<String> put = put("empty", null, new byte[0]);
        JsonNode found = getWhenSpread("empty", JSON.readTree(put.body()).get("context").asText());

        assertEquals("", found.get("versions").get(0).get("value").asText());
    }

    @Test
    void rejectsADamagedContext() throws Exception {
        for (String bad : new String[] {"nonsense!", "AQ", "AQIDBA"}) {
            assertError(400, "INVALID_REQUEST", put("damaged", bad, new byte[] {1}));
        }
        assertEquals(404, get("damaged").statusCode());
    }

    @Test
    void aReadQuorumIsRefusedUntilItIsSupported() throws Exception {
        assertError(400, "INVALID_REQUEST", send("GET", "/kv/a?r=3", null, null));
    }

    @Test
    void errorsCarryTheClientsTraceId() throws Exception {
        String traceId = "0af7651916cd43dd8448eb211c80319c";
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(cluster.uri().resolve("/kv/missing-traced"))
                .header("traceparent", "00-" + traceId + "-b7ad6b7169203331-01").build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(traceId, JSON.readTree(response.body()).get("traceId").asText());
    }

    private static void assertError(int status, String code, HttpResponse<String> response) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        JsonNode body = JSON.readTree(response.body());
        assertEquals(code, body.get("error").asText());
        assertFalse(body.get("message").asText().isBlank());
        assertTrue(body.get("traceId").asText().matches("[0-9a-f]{32}"));
    }

    /** A get right after a put may miss it, so this repeats the get until it returns the expected context. */
    private static JsonNode getWhenSpread(String key, String context) throws Exception {
        JsonNode[] found = new JsonNode[1];
        TestCluster.await("the put of " + key + " to spread", java.time.Duration.ofSeconds(1), () -> {
            HttpResponse<String> response = get(key);
            found[0] = JSON.readTree(response.body());
            return response.statusCode() == 200 && found[0].get("context").asText().equals(context);
        });
        return found[0];
    }

    private static HttpResponse<String> get(String key) throws Exception {
        return send("GET", "/kv/" + key, null, null);
    }

    private static HttpResponse<String> put(String key, String context, byte[] value) throws Exception {
        return send("PUT", "/kv/" + key, context, value);
    }

    private static HttpResponse<String> send(String method, String path, String context, byte[] body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(cluster.uri() + path)).method(method,
                body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        if (context != null) {
            request.header("X-Dynamo-Context", context);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
