package dynamo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.config.SettingsException;
import dynamo.ring.HostPort;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Reading of commands and options. */
class MainTest {
    @Test
    void rejectsWhatItDoesNotKnow() {
        rejects(() -> Main.start(List.of()), "No command");
        rejects(() -> Main.start(List.of("fly")), "fly");
        rejects(() -> Arguments.parse(List.of("--speed", "9"), Set.of("--data-dir")), "--speed");
        rejects(() -> Arguments.parse(List.of("--data-dir"), Set.of("--data-dir")), "--data-dir");
        rejects(() -> Arguments.parse(List.of("--data-dir", "a", "--data-dir", "b"), Set.of("--data-dir")), "twice");
        rejects(() -> Arguments.parse(List.of(), Set.of()).dataDir(null), "--data-dir");
    }

    @Test
    void theGatewayOptionOverridesTheSetting() {
        Arguments arguments = Arguments.parse(List.of("--gateway", "127.0.0.1:7123"), Set.of("--gateway"));

        assertEquals(new HostPort("127.0.0.1", 7123), arguments.settings().gatewayAddress());
    }

    private static void rejects(org.junit.jupiter.api.function.Executable action, String reason) {
        SettingsException error = assertThrows(SettingsException.class, action);
        assertTrue(error.getMessage().contains(reason), error.getMessage());
    }
}
