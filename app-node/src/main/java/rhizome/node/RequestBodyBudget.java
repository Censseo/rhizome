package rhizome.node;

/**
 * Bounds the request-body bytes that concurrent API exchanges may reserve at once. Each body is
 * reserved for the cap of its route before it is read and released when its handler has answered
 * (or its failed read's stream is closed), so a flood of slow, large or queued bodies cannot pin more
 * memory than {@code capacity} in total. Not
 * thread-safe by design: the API runs on one event loop.
 */
final class RequestBodyBudget {

    private final long capacity;
    private long reserved;

    RequestBodyBudget(long capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        this.capacity = capacity;
    }

    /** Reserves {@code bytes} if they fit in what is left; returns false and reserves nothing otherwise. */
    boolean tryAcquire(long bytes) {
        if (bytes < 0 || bytes > capacity - reserved) {
            return false;
        }
        reserved += bytes;
        return true;
    }

    /** Returns {@code bytes} previously reserved by a successful {@link #tryAcquire}. */
    void release(long bytes) {
        if (bytes < 0 || bytes > reserved) {
            throw new IllegalArgumentException("releasing " + bytes + " with only " + reserved + " reserved");
        }
        reserved -= bytes;
    }

    long reserved() {
        return reserved;
    }
}
