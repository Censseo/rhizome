package rhizome.core.blockchain;

/**
 * Test/simulation access to {@link ChainEngine}'s package-private chain mutation primitives.
 *
 * <p>{@link ChainEngine#popBlock()} is package-private on purpose (audit: unguarded public
 * popBlock): truncating the canonical chain is a synchronizer-only operation, and reducing the
 * visibility makes any future accidental caller a compile error rather than a live chain
 * truncation. Tests and crash-recovery simulations — including those in other modules, which
 * cannot see package-private members — go through this explicit bridge instead, so every
 * non-synchronizer pop is greppable as deliberate.
 *
 * <p>Lives in {@code src/testFixtures} rather than {@code src/main}: it exists for tests, and
 * shipping it in the runtime jar handed production a public entry point to chain truncation —
 * exactly the thing the package-private {@code popBlock} was reduced to prevent. Consumers declare
 * {@code testImplementation testFixtures(project(':lib-core'))}; the same-package access still
 * works because both source sets land on the classpath under {@code rhizome.core.blockchain}.
 */
public final class ChainEngineTestAccess {

    private ChainEngineTestAccess() {
    }

    /** Pops the tip block exactly as {@link ChainEngine#popBlock()} does — tests only. */
    public static void popBlock(ChainEngine engine) {
        engine.popBlock();
    }

    /**
     * Raises the degraded barrier exactly as {@link ChainEngine#markDegraded} does — tests only,
     * for a node whose peers must be shown not to pay for the state it is in. With
     * {@code restartRequired} the mark survives {@link #clearDegraded}, as a torn pop's does.
     */
    public static void markDegraded(ChainEngine engine, String reason, boolean restartRequired) {
        engine.markDegraded(reason, restartRequired);
    }

    /** Lifts a restore-failure mark as a successful full restore does ({@link ChainEngine#clearDegraded}) — tests only. */
    public static void clearDegraded(ChainEngine engine) {
        engine.clearDegraded();
    }

    /** The ring-based median-time-past, read under the engine's lock — tests only. */
    public static long medianTimePast(ChainEngine engine) {
        return engine.medianTimePastForTest();
    }
}
