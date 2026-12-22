package dynamo.config;

/** A setting or option that cannot be used. The program stops with exit code 2. */
public final class SettingsException extends RuntimeException {
    /**
     * Creates the error.
     *
     * @param message names the setting and says what is wrong
     */
    public SettingsException(String message) {
        super(message);
    }
}
