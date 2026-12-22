package dynamo.net;

/** Holds the installed {@link FaultHook}, because an interface cannot have a changeable field. */
final class FaultHooks {
    static final FaultHook NORMAL = _ -> FaultHook.Effect.NONE;

    static volatile FaultHook current = NORMAL;

    private FaultHooks() {}
}
