package dynamo.cli;

import dynamo.config.SettingsException;
import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The program behind {@code bin/dynamo} (contracts/cli-and-config.md "Commands"). */
public final class Main {
    private static final int FAILED_TO_START = 1;
    private static final int BAD_OPTIONS = 2;

    private static final Map<String, Command> COMMANDS = new TreeMap<>(Map.of(
            "cluster", new ClusterCommand(),
            "gateway", new GatewayCommand(),
            "lb", new LbCommand(),
            "node", new NodeCommand()));

    private Main() {}

    /**
     * Starts a command, prints its addresses and "ready", and runs until Ctrl-C.
     *
     * @param args the command and its options
     */
    public static void main(String[] args) {
        Running running;
        try {
            running = start(List.of(args));
        } catch (SettingsException e) {
            System.err.println(e.getMessage());
            System.err.println("Usage: bin/dynamo <" + String.join("|", COMMANDS.keySet()) + "> [--config file] [options]");
            System.exit(BAD_OPTIONS);
            return;
        } catch (Exception e) {
            System.err.println("Could not start: " + (e.getMessage() == null ? e : e.getMessage()));
            System.exit(FAILED_TO_START);
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> stop(running), "stop"));
        printReady(running, System.out);
        // The components run on virtual threads, which do not keep the program alive.
        Thread.ofPlatform().name("main-wait").start(Main::waitForever);
    }

    /**
     * Starts a command in this process.
     *
     * @param args the command and its options
     * @return the running components
     * @throws SettingsException if the command, an option, or a setting cannot be used
     * @throws Exception if a component cannot start; nothing is left running
     */
    public static Running start(List<String> args) throws Exception {
        if (args.isEmpty()) {
            throw new SettingsException("No command given");
        }
        Command command = COMMANDS.get(args.getFirst());
        if (command == null) {
            throw new SettingsException("Unknown command " + args.getFirst());
        }
        return command.start(Arguments.parse(args.subList(1, args.size()), command.options()));
    }

    private static void printReady(Running running, PrintStream out) {
        for (Running.Address address : running.addresses()) {
            out.printf("%-14s %s%n", address.component(), address.address());
        }
        out.println("ready");
        out.flush();
    }

    private static void stop(Running running) {
        int code = 0;
        try {
            running.close();
        } catch (RuntimeException e) {
            System.err.println("Did not stop cleanly: " + e);
            code = 1;
        }
        // Without this, Java reports Ctrl-C as a failure instead of a normal stop.
        Runtime.getRuntime().halt(code);
    }

    private static void waitForever() {
        try {
            Thread.sleep(Long.MAX_VALUE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
