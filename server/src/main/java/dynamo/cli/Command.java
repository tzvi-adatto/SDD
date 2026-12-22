package dynamo.cli;

import java.util.Set;

/** One command of {@code bin/dynamo}. */
interface Command {
    /** Returns the options it accepts besides {@code --config}, such as {@code --data-dir}. */
    Set<String> options();

    /**
     * Starts the component and returns once it is ready.
     *
     * @throws dynamo.config.SettingsException if an option or setting cannot be used
     * @throws Exception if it cannot start; nothing is left running
     */
    Running start(Arguments arguments) throws Exception;
}
