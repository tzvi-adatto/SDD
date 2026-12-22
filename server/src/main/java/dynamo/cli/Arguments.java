package dynamo.cli;

import dynamo.config.Settings;
import dynamo.config.SettingsException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** The options after a command's name. */
final class Arguments {
    private final Map<String, String> values;

    private Arguments(Map<String, String> values) {
        this.values = values;
    }

    /** Reads {@code --name value} pairs. Throws {@link SettingsException} for anything else. */
    static Arguments parse(List<String> words, Set<String> allowed) {
        Map<String, String> values = new HashMap<>();
        for (int i = 0; i < words.size(); i += 2) {
            String name = words.get(i);
            if (!name.equals("--config") && !allowed.contains(name)) {
                throw new SettingsException("Unknown option " + name);
            }
            if (i + 1 == words.size() || words.get(i + 1).startsWith("--")) {
                throw new SettingsException("Option " + name + " needs a value");
            }
            if (values.put(name, words.get(i + 1)) != null) {
                throw new SettingsException("Option " + name + " is given twice");
            }
        }
        return new Arguments(values);
    }

    Optional<String> get(String name) {
        return Optional.ofNullable(values.get(name));
    }

    /** Returns the data folder, or {@code otherwise} if the option is missing. Fails if that is null. */
    Path dataDir(String otherwise) {
        String folder = values.getOrDefault("--data-dir", otherwise);
        if (folder == null) {
            throw new SettingsException("Option --data-dir is required. Each component needs its own folder");
        }
        return Path.of(folder);
    }

    /** Loads the settings. {@code --gateway} overrides the file. */
    Settings settings() {
        return settings(Map.of());
    }

    /** Does the same, with more values that win over everything else. */
    Settings settings(Map<String, String> more) {
        Map<String, String> overrides = new HashMap<>();
        get("--gateway").ifPresent(address -> overrides.put("gateway.address", address));
        overrides.putAll(more);
        return Settings.load(get("--config").map(Path::of).orElse(null), overrides);
    }
}
