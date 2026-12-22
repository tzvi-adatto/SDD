package dynamo.ring;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * A network address.
 *
 * @param host a name or IP address
 * @param port the port; 0 asks the system for any free port when listening
 */
public record HostPort(String host, int port) {
    /**
     * Checks the address.
     *
     * @param host a name or IP address
     * @param port the port
     * @throws IllegalArgumentException if the host is empty or the port is not from 0 to 65535
     */
    public HostPort {
        if (host.isBlank() || port < 0 || port > 65535) {
            throw new IllegalArgumentException("Not an address: " + host + ":" + port);
        }
    }

    /**
     * Reads an address from text.
     *
     * @param text for example {@code 127.0.0.1:7000} or {@code [::1]:7000}
     * @return the address
     * @throws IllegalArgumentException if the text is not a host and a port
     */
    @JsonCreator
    public static HostPort parse(String text) {
        int colon = text.lastIndexOf(':');
        if (colon < 0) {
            throw new IllegalArgumentException("Expected host:port but found \"" + text + "\"");
        }
        String host = text.substring(0, colon);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        try {
            return new HostPort(host, Integer.parseInt(text.substring(colon + 1)));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Expected host:port but found \"" + text + "\"", e);
        }
    }

    /** Returns the form that {@link #parse} reads. */
    @Override
    @JsonValue
    public String toString() {
        return (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
    }
}
