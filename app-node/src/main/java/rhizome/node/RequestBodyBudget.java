package rhizome.node;

import java.util.HashMap;
import java.util.Map;

/**
 * Bounds the request-body bytes that concurrent API exchanges may reserve at once, in total and per
 * client. Each body is reserved for the cap of its route before it is read and released when its
 * handler has answered (or its failed read's stream is closed), so a flood of slow, large or queued
 * bodies cannot pin more memory than {@code capacity} in total, and one client cannot hold more than
 * its share of it. Not thread-safe by design: the API runs on one event loop.
 */
final class RequestBodyBudget {

    /** The answer of {@link #tryAcquire(String, long)}. */
    enum Grant { GRANTED, CLIENT_FULL, SERVER_FULL }

    private final long capacity;
    private final long perClient;
    private long reserved;
    /** Bytes held by each client that holds some: an entry goes with its last byte, so the map never
     *  holds more entries than there are bodies in flight. */
    private final Map<String, Long> byClient = new HashMap<>();

    /** A budget with no share per client: {@code capacity} is the only bound. */
    RequestBodyBudget(long capacity) {
        this(capacity, capacity);
    }

    RequestBodyBudget(long capacity, long perClient) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        if (perClient <= 0) {
            throw new IllegalArgumentException("a client's share must be positive: " + perClient);
        }
        this.capacity = capacity;
        this.perClient = perClient;
    }

    /** Reserves {@code bytes} if they fit in what is left; returns false and reserves nothing otherwise. */
    boolean tryAcquire(long bytes) {
        return tryAcquire(null, bytes) == Grant.GRANTED;
    }

    /**
     * Reserves {@code bytes} for {@code client} if they fit in what is left of the whole budget and,
     * for a client that already holds some, in what is left of its share. A client with nothing in
     * flight always passes its share, so a body larger than the share still has a way in, bounded by
     * the whole budget. {@code null} is no client (this host itself): the whole budget alone applies.
     * Nothing is reserved unless the answer is {@link Grant#GRANTED}.
     */
    Grant tryAcquire(String client, long bytes) {
        if (bytes < 0) {
            return Grant.SERVER_FULL;
        }
        long held = reservedBy(client);
        if (held > 0 && bytes > perClient - held) {
            return Grant.CLIENT_FULL;
        }
        if (bytes > capacity - reserved) {
            return Grant.SERVER_FULL;
        }
        reserved += bytes;
        if (client != null && held + bytes > 0) {
            byClient.put(client, held + bytes);
        }
        return Grant.GRANTED;
    }

    /** Returns {@code bytes} previously reserved by a successful {@link #tryAcquire(long)}. */
    void release(long bytes) {
        release(null, bytes);
    }

    /** Returns {@code bytes} previously reserved for {@code client} by {@link #tryAcquire(String, long)}. */
    void release(String client, long bytes) {
        if (bytes < 0 || bytes > reserved) {
            throw new IllegalArgumentException("releasing " + bytes + " with only " + reserved + " reserved");
        }
        if (client != null) {
            long held = reservedBy(client);
            if (bytes > held) {
                throw new IllegalArgumentException("a client releasing " + bytes + " with only " + held + " reserved");
            }
            if (held == bytes) {
                byClient.remove(client);
            } else {
                byClient.put(client, held - bytes);
            }
        }
        reserved -= bytes;
    }

    long reserved() {
        return reserved;
    }

    /** Bytes {@code client} holds now; 0 for {@code null}, which is held to no share. */
    long reservedBy(String client) {
        return client == null ? 0 : byClient.getOrDefault(client, 0L);
    }

    /** Clients holding some of the budget now. */
    int clientsHolding() {
        return byClient.size();
    }
}
