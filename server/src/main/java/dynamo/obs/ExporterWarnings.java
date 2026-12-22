package dynamo.obs;

import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Replaces OpenTelemetry's repeated warnings about an unreachable Collector with one short line per run. */
final class ExporterWarnings {
    /** Kept here, because the logging system forgets loggers that nobody holds. */
    private static final Logger LOGGER = Logger.getLogger("io.opentelemetry");

    private static boolean installed;

    private ExporterWarnings() {}

    static synchronized void quiet() {
        if (installed) {
            return;
        }
        installed = true;
        LOGGER.setUseParentHandlers(false);
        LOGGER.addHandler(new Handler() {
            private boolean told;

            @Override
            public synchronized void publish(LogRecord entry) {
                if (entry.getLevel().intValue() < Level.WARNING.intValue() || told) {
                    return;
                }
                told = true;
                System.err.println("WARN  Telemetry is not reaching the Collector, so it is being dropped. The cluster "
                        + "keeps working. Start the monitoring tools, or set telemetry.endpoint to nothing.");
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        });
    }
}
