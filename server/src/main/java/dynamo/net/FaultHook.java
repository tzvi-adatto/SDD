package dynamo.net;

import dynamo.ring.HostPort;

/**
 * Lets tests delay, drop, or block messages. It works on everything that the {@link RpcClient}s in this process send and
 * receive. In normal use no hook is installed, and nothing changes.
 */
@FunctionalInterface
public interface FaultHook {
    /**
     * One message about to cross the network.
     *
     * @param client the name of the component that sent the request
     * @param server the address the request goes to
     * @param type the type of the request
     * @param reply false for the request itself, true for an answer to it
     */
    record Traffic(String client, HostPort server, MessageType type, boolean reply) {}

    /**
     * What happens to a message.
     *
     * @param drop true to lose the message without telling the sender
     * @param delayMillis how long to hold it back first
     */
    record Effect(boolean drop, long delayMillis) {
        /** Delivers the message normally. */
        public static final Effect NONE = new Effect(false, 0);
        /** Loses the message. */
        public static final Effect DROP = new Effect(true, 0);
    }

    /**
     * Decides what happens to a message.
     *
     * @param traffic the message
     * @return what to do with it
     */
    Effect apply(Traffic traffic);

    /**
     * Replaces the hook for the whole process.
     *
     * @param hook the new hook, or null to go back to normal
     */
    static void install(FaultHook hook) {
        FaultHooks.current = hook == null ? FaultHooks.NORMAL : hook;
    }
}
