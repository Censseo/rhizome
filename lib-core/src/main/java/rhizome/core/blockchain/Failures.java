package rhizome.core.blockchain;

/** How the failure of a clean-up is recorded on the failure it was cleaning up after. */
final class Failures {

    private Failures() {
    }

    /**
     * {@code cause.addSuppressed(second)}, except when both are one object. Once memory is short the JVM
     * throws the same preallocated {@code OutOfMemoryError} again and again, and attaching an error to
     * itself throws {@code IllegalArgumentException}: the caller lost the real error, and in
     * {@link ChainEngine} the degraded mark that follows was never set (PERS-12).
     */
    static void attach(Throwable cause, Throwable second) {
        if (second != cause) {
            cause.addSuppressed(second);
        }
    }
}
