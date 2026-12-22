package dynamo.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.ring.HostPort;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The settings in contracts/cli-and-config.md. */
class SettingsTest {
    @TempDir
    private Path folder;

    @Test
    void defaultsMatchTheContract() throws IOException {
        Settings settings = Settings.load(null, Map.of());

        assertEquals(3, settings.n());
        assertEquals(1, settings.w());
        assertEquals(2, settings.r());
        assertEquals(500, settings.requestTimeoutMillis());
        assertEquals(100, settings.peerReplyTimeoutMillis());
        assertEquals(1024 * 1024, settings.valueMaxBytes());
        assertEquals(1024, settings.keyMaxBytes());
        assertEquals(new HostPort("127.0.0.1", 8080), settings.lbHttpAddress());

        // Every row of the contract's table, so that the two cannot drift apart.
        Path contract = Path.of("..", "specs", "001-dynamo-kv-store", "contracts", "cli-and-config.md");
        Map<String, String> documented = new java.util.TreeMap<>();
        for (String line : Files.readAllLines(contract)) {
            String[] cells = line.split("\\|");
            if (cells.length > 3 && cells[1].strip().matches("`[a-z]+(\\.[a-z0-9]+)+`")) {
                documented.put(cells[1].strip().replace("`", ""), cells[2].strip());
            }
        }
        assertTrue(documented.size() > 15, "found " + documented.size());
        assertEquals(documented, new java.util.TreeMap<>(Settings.defaults()));
    }

    @Test
    void optionsOverrideTheFile() throws IOException {
        Path file = write("cluster.n=5\ncluster.w = 2\n# a comment\ngateway.address=127.0.0.1:7100\n");

        Settings settings = Settings.load(file, Map.of("gateway.address", "127.0.0.1:7200"));

        assertEquals(5, settings.n());
        assertEquals(2, settings.w());
        assertEquals(new HostPort("127.0.0.1", 7200), settings.gatewayAddress());
    }

    @Test
    void namesTheProblem() throws IOException {
        rejects("cluster.m=3", "cluster.m");
        rejects("cluster.n=three", "cluster.n");
        rejects("cluster.n=0", "cluster.n");
        rejects("cluster.w=4", "cluster.w");
        rejects("cluster.r=0", "cluster.r");
        rejects("cluster.n=2\ncluster.r=3", "cluster.r");
        rejects("value.max.bytes=-1", "value.max.bytes");
        rejects("lb.http.address=8080", "lb.http.address");
        rejects("gateway.address=127.0.0.1:70000", "gateway.address");
        rejects("telemetry.trace.sample.ratio=1.5", "telemetry.trace.sample.ratio");
        rejects("telemetry.endpoint=localhost", "telemetry.endpoint");
        rejects("request.timeout.ms=50", "request.timeout.ms");

        SettingsException missing = assertThrows(
                SettingsException.class, () -> Settings.load(folder.resolve("none.properties"), Map.of()));
        assertTrue(missing.getMessage().contains("none.properties"));
    }

    @Test
    void anEmptyEndpointTurnsExportOff() throws IOException {
        assertTrue(Settings.load(write("telemetry.endpoint=\n"), Map.of()).telemetryEndpoint().isEmpty());
    }

    private void rejects(String text, String name) throws IOException {
        Path file = write(text);
        SettingsException error = assertThrows(SettingsException.class, () -> Settings.load(file, Map.of()), text);
        assertTrue(error.getMessage().contains(name), error.getMessage());
    }

    private Path write(String text) throws IOException {
        return Files.writeString(folder.resolve("dynamo.properties"), text);
    }
}
