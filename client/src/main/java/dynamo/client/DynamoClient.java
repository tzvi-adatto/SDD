package dynamo.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.UnresolvedAddressException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Reads and writes keys through a load balancer (contracts/client-library.md). Several threads can share one client. It
 * never sends a write twice, because that can create a conflict. The application decides whether to try again.
 */
public final class DynamoClient implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    /** Longer than the store's own limit of 500 ms, so this ends a call only if nothing answers at all. */
    private static final Duration LIMIT = Duration.ofSeconds(2);

    private final HttpClient http;
    private final URI loadBalancer;

    private DynamoClient(URI loadBalancer) {
        this.loadBalancer = loadBalancer;
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(LIMIT).build();
    }

    /**
     * Creates a client. It connects when it is first used.
     *
     * @param loadBalancer the load balancer's address, such as {@code http://localhost:8080}
     * @return the client, which must be closed
     * @throws IllegalArgumentException if this is not an HTTP address
     */
    public static DynamoClient connect(URI loadBalancer) {
        if (loadBalancer.getHost() == null || !String.valueOf(loadBalancer.getScheme()).matches("https?")) {
            throw new IllegalArgumentException("Expected an address such as http://localhost:8080, not " + loadBalancer);
        }
        return new DynamoClient(loadBalancer);
    }

    /**
     * Reads a key. Right after a put, it may still return the previous value.
     *
     * @param key 1 to 1,024 bytes
     * @return the value or values, or empty if the key was not found
     * @throws InvalidRequestException if the key is not allowed
     * @throws ReadFailedException if too few nodes answered, or the answer was lost
     * @throws UnavailableException if no node or no load balancer could be reached
     */
    public Optional<GetResult> get(byte[] key) {
        HttpResponse<byte[]> response = send(HttpRequest.newBuilder(uri(key)).GET().build(), false);
        if (response.statusCode() == 404 && "NOT_FOUND".equals(errorCode(response))) {
            return Optional.empty();
        }
        JsonNode body = successBody(response, false);
        try {
            List<byte[]> values = new ArrayList<>();
            for (JsonNode version : body.required("versions")) {
                values.add(version.required("value").binaryValue());
            }
            if (!values.isEmpty()) {
                return Optional.of(new GetResult(values, context(body)));
            }
        } catch (IOException | IllegalArgumentException | InvalidRequestException e) {
            throw unclear(false, "The load balancer sent an answer that cannot be read", e);
        }
        throw unclear(false, "The load balancer sent an answer without a value", null);
    }

    /**
     * Stores a value. It replaces every version that the context covers.
     *
     * @param key 1 to 1,024 bytes
     * @param context from the latest get or put of this key, or {@link Context#empty()} for a new key
     * @param value up to 1 MB
     * @return the context for the next put
     * @throws InvalidRequestException if the key, the value, or the context is not allowed; nothing was stored
     * @throws WriteOutcomeUnknownException if the write was not confirmed; it may or may not be stored
     * @throws UnavailableException if no node or no load balancer could be reached; nothing was stored
     */
    public Context put(byte[] key, Context context, byte[] value) {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(key))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(value));
        if (!context.encode().isEmpty()) {
            request.header("X-Dynamo-Context", context.encode());
        }
        JsonNode body = successBody(send(request.build(), true), true);
        try {
            return context(body);
        } catch (IllegalArgumentException | InvalidRequestException e) {
            throw unclear(true, "The load balancer sent an answer that cannot be read", e);
        }
    }

    private static Context context(JsonNode body) {
        String text = body.required("context").asText();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("The context is empty");
        }
        return Context.decode(text);
    }

    private URI uri(byte[] key) {
        StringBuilder path = new StringBuilder("/kv/");
        for (byte b : key) {
            char c = (char) (b & 0xFF);
            if (c < 128 && (Character.isLetterOrDigit(c) || c == '-' || c == '.' || c == '_' || c == '~')) {
                path.append(c);
            } else {
                path.append("%%%02X".formatted((int) c));
            }
        }
        return loadBalancer.resolve(path.toString());
    }

    private HttpResponse<byte[]> send(HttpRequest request, boolean write) {
        CompletableFuture<HttpResponse<byte[]>> call = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            return call.get(LIMIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            throw unclear(write, "The load balancer did not answer within 2 seconds", e);
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw unclear(write, "The thread was interrupted", e);
        } catch (ExecutionException e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException
                        || cause instanceof UnresolvedAddressException) {
                    throw new UnavailableException("Cannot connect to " + loadBalancer, null, e.getCause());
                }
            }
            throw unclear(write, "The connection to the load balancer was lost", e.getCause());
        }
    }

    /** After a failure with an unknown cause, a read can be repeated, but a write may have been stored. */
    private static DynamoException unclear(boolean write, String message, Throwable cause) {
        return unclear(write, message, null, cause);
    }

    private static DynamoException unclear(boolean write, String message, String traceId, Throwable cause) {
        return write ? new WriteOutcomeUnknownException(message, traceId, cause)
                : new ReadFailedException(message, traceId, cause);
    }

    private static JsonNode successBody(HttpResponse<byte[]> response, boolean write) {
        JsonNode body = json(response);
        if (response.statusCode() == 200) {
            return body;
        }
        String message = response.statusCode() + " " + body.path("error").asText() + ": " + body.path("message").asText();
        String traceId = body.path("traceId").asText(null);
        throw switch (errorCode(response)) {
            case "INVALID_REQUEST", "TOO_LARGE" -> new InvalidRequestException(message, traceId, null);
            case "UNAVAILABLE" -> new UnavailableException(message, traceId, null);
            default -> unclear(write, message, traceId, null);
        };
    }

    private static String errorCode(HttpResponse<byte[]> response) {
        return json(response).path("error").asText();
    }

    /** Returns the body, or an empty object if it is not a JSON object. */
    private static JsonNode json(HttpResponse<byte[]> response) {
        try {
            JsonNode body = JSON.readTree(response.body());
            return body.isObject() ? body : JSON.createObjectNode();
        } catch (IOException e) {
            return JSON.createObjectNode();
        }
    }

    /** Closes the connections. Calls in progress fail. */
    @Override
    public void close() {
        http.shutdownNow();
        http.close();
    }
}
