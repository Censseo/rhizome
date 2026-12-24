package rhizome.net;

import java.io.InputStream;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import rhizome.core.block.Block;
import rhizome.core.block.BlockCodec;
import rhizome.core.transaction.Transaction;

/**
 * Pushes newly accepted blocks and transactions to peers (active gossip), so the
 * network converges immediately instead of only via periodic pull sync.
 *
 * <p>Fire-and-forget and best-effort: each peer send is independent and its
 * failure is isolated. Re-broadcast loops terminate naturally because a peer
 * that already has an item rejects it (non-SUCCESS) and therefore does not
 * gossip it onward.
 *
 * <p>At most one send per peer is in flight: a send queued for a peer that already has one
 * running waits behind it, so a stalling peer pins one pool thread, never the whole pool. The
 * sends waiting for a peer are bounded per peer, by count and by a share of the byte budget; a
 * peer that leaves the peer set loses its waiting sends. The reply to each send feeds the failure
 * counter as described on {@link #withOutcomeSinks}.
 */
public final class PeerBroadcaster implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PeerBroadcaster.class);

    /** Pool queue slots: each holds the head send of one peer (one per peer with a send in flight).
     *  A head that finds the queue full is dropped with its peer's backlog: gossip is best-effort,
     *  and unbounded accumulation behind slow peers is a memory-exhaustion vector (audit M3). */
    private static final int POOL_QUEUE_SLOTS = 256;
    /** Waiting sends per peer, behind its one in flight: past this count the NEWEST send to that
     *  peer is dropped. It bounds a zero-length body too, which costs no bytes. */
    static final int MAX_QUEUED_SENDS = 256;
    /** A peer's waiting sends hold at most 1/{@code PER_PEER_BYTE_SHARE} of the byte budget: the
     *  shared budget alone lets one stalled peer's backlog take all of it, starving every other peer. */
    private static final long PER_PEER_BYTE_SHARE = 4;
    /** Consecutive 429 replies to one peer that count as one failure; any other reply or transport error ends the run. */
    static final int SHED_STREAK = 10;
    /** Bounded send backlog in BYTES: the count cap alone does not bound memory — each queued
     *  task retains one item body (a block is up to 4 MiB), so 256 queued full blocks would pin
     *  ~1 GiB behind a slow drain. Past this budget new sends are dropped (best-effort, like
     *  the count cap). 32 MiB fits ~8 max-size blocks (or thousands of transactions). */
    private static final long MAX_QUEUED_BYTES = 32L * 1024 * 1024;
    /** Recently broadcast item ids, so an item arriving via several paths is not re-fanned repeatedly. */
    private static final int DEDUP_WINDOW = 2048;
    /** Wall-clock deadline for one whole gossip send (send + full reply-body read): the request
     *  timeout alone ends at the response headers, so a slow-drip peer could otherwise park a
     *  broadcast pool thread in {@code InputStream.read} until the fixed gossip pool starves
     *  (audit F1/F2 pattern). */
    private static final Duration SEND_DEADLINE = Duration.ofSeconds(10);
    /** Cap on the reply body: /submit and /add_transaction answer a tiny JSON status, so
     *  anything larger is a hostile drip, not a peer response worth reading. */
    private static final long MAX_REPLY_BYTES = 64 * 1024;

    private final Supplier<Collection<String>> peers;
    private final boolean blockPrivateHosts;
    private final PeerExchange exchange;
    private final ExecutorService pool;
    private final long maxQueuedBytes;
    private final long maxWaitingBytesPerPeer;
    /** Bytes currently retained by queued/running sends; a send is charged at submit and
     *  released exactly once (when it runs, or when it is dropped). */
    private final AtomicLong queuedBytes = new AtomicLong();
    /** Sends dropped by the byte budget, a per-peer cap, a full queue or a departed peer (observability; tests). */
    private final AtomicLong droppedSends = new AtomicLong();
    /** Decides whether the RHIZOME_PEER_TOKEN secret may be presented to a given peer
     *  (configured + https only); never logged (audit: peer token exfiltration via gossip). */
    private final PeerTokenPolicy tokenPolicy;
    /** Transport failures/successes per peer, fed into the registry's shared failure counter. */
    private volatile Consumer<String> onFailure = p -> { };
    private volatile Consumer<String> onSuccess = p -> { };
    /** Per peer, the sends waiting behind the one in flight. A peer present as a key has a send
     *  queued in the pool or running, so it never has two in flight; guarded by itself. */
    private final Map<String, Deque<QueuedSend>> waitingByPeer = new HashMap<>();
    /** Consecutive 429 replies per peer; any other reply clears it. Pruned to the peer set on each broadcast. */
    private final Map<String, Integer> shedStreak = new ConcurrentHashMap<>();
    private final Set<String> recentlySent = Collections.newSetFromMap(
        Collections.synchronizedMap(new LinkedHashMap<>(DEDUP_WINDOW, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > DEDUP_WINDOW;
            }
        }));

    /** {@code peers} is queried on each broadcast, so it can reflect a live peer set. */
    public PeerBroadcaster(Supplier<Collection<String>> peers, boolean blockPrivateHosts) {
        this(peers, blockPrivateHosts, PeerTokenPolicy.none());
    }

    /** As above, presenting the token only to peers {@code tokenPolicy} trusts. */
    public PeerBroadcaster(Supplier<Collection<String>> peers, boolean blockPrivateHosts,
                           PeerTokenPolicy tokenPolicy) {
        this(peers, blockPrivateHosts, tokenPolicy, new PeerExchange());
    }

    /** As above, sharing the node-wide exchange (one client for sync, PEX and gossip). */
    public PeerBroadcaster(Supplier<Collection<String>> peers, boolean blockPrivateHosts,
                           PeerTokenPolicy tokenPolicy, PeerExchange exchange) {
        this(peers, blockPrivateHosts, tokenPolicy, exchange, MAX_QUEUED_BYTES);
    }

    /** As above, with an explicit queued-bytes budget (package-private for tests). */
    PeerBroadcaster(Supplier<Collection<String>> peers, boolean blockPrivateHosts,
                    PeerTokenPolicy tokenPolicy, PeerExchange exchange, long maxQueuedBytes) {
        this.peers = peers;
        this.blockPrivateHosts = blockPrivateHosts;
        this.tokenPolicy = tokenPolicy;
        this.exchange = exchange;
        this.maxQueuedBytes = maxQueuedBytes;
        this.maxWaitingBytesPerPeer = maxQueuedBytes / PER_PEER_BYTE_SHARE;
        // Bounded queue: newest blocks/txs win, memory stays capped even if several peers are
        // slow/unresponsive. The byte budget (enforced in post()) is the primary bound; on a
        // count-full queue the NEW send is dropped — never the oldest — so a discarded task's
        // byte charge is reclaimed by the rejection handler and the accounting stays exact.
        this.pool = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(POOL_QUEUE_SLOTS),
            r -> {
                Thread t = new Thread(r, "peer-broadcast");
                t.setDaemon(true);
                return t;
            },
            (task, exec) -> {
                if (task instanceof QueuedSend send) {
                    // The rejected send was its peer's head: whatever waits behind it has no
                    // runner left, and the queue is full, so it is dropped with it.
                    send.drop();
                    dropBehind(send.peer);
                }
            });
    }

    /**
     * Wires gossip outcomes into the per-peer failure counter that evicts
     * ({@code PeerRegistry::recordFailure} / {@code recordSuccess}): a peer that only ever times
     * out, or answers an error status, on gossip used to cost a pool thread per send forever and
     * never be dropped.
     *
     * <p>Per reply: a 2xx is the one success. A 400 is a peer refusing one item (already known,
     * {@code IS_SYNCING}, {@code NODE_DEGRADED}): neither a failure nor a success. A 429 is the
     * node's own shed: a single one is neither, but {@code SHED_STREAK} consecutive 429s to one
     * peer count as one failure and the run starts again. Any other status, and any transport
     * error, is a failure. A failure is a strike: {@code MAX_FAILURES} in a row evict a non-seed
     * peer, and a success in between resets the count.
     */
    public PeerBroadcaster withOutcomeSinks(Consumer<String> onFailure, Consumer<String> onSuccess) {
        this.onFailure = onFailure;
        this.onSuccess = onSuccess;
        return this;
    }

    public void broadcastBlock(Block block) {
        if (!firstSeen("b:" + block.hash().toHexString())) {
            return;
        }
        // Encode on the caller, BEFORE anything is queued. Two reasons (audit review):
        //  - the bytes gossiped must be exactly those of the accepted block: BlockImpl is
        //    mutable, so deferring the encode to a pooled task would only be correct by the
        //    convention that no caller mutates afterwards;
        //  - the byte budget / full queue may drop a queued send: if the encode+fan-out were
        //    one pooled task, dropping it would lose the block's propagation to EVERY peer,
        //    and with the dedup id already recorded above it would never be re-gossiped within
        //    the window. With the encode done here, a drop only ever costs ONE peer send.
        post("/submit", BlockCodec.encode(block));
    }

    public void broadcastTransaction(Transaction transaction) {
        if (!firstSeen("t:" + transaction.hashContents().toHexString())) {
            return;
        }
        // Same reasoning as broadcastBlock: encode on the caller so a discarded task only ever
        // costs one peer send, never the whole fan-out.
        post("/add_transaction", transaction.serialize().toBuffer());
    }

    /** True the first time an item id is seen within the dedup window (adds it as a side effect). */
    private boolean firstSeen(String id) {
        return recentlySent.add(id);
    }

    private void post(String path, byte[] body) {
        Collection<String> members = peers.get();
        shedStreak.keySet().retainAll(members);
        for (String peer : members) {
            // Byte-bounded backlog (audit: the count cap alone pinned up to ~1 GiB of block
            // bodies behind a slow drain). Over budget: drop THIS send — gossip is best-effort.
            long size = body.length;
            if (queuedBytes.addAndGet(size) > maxQueuedBytes) {
                queuedBytes.addAndGet(-size);
                droppedSends.incrementAndGet();
                log.debug("broadcast to {} dropped: gossip backlog over {} bytes", peer, maxQueuedBytes);
                continue;
            }
            dispatch(new QueuedSend(peer, path, body, size));
        }
    }

    /**
     * Hands {@code send} to the pool unless one to the same peer is in flight: then it waits behind
     * it, or is dropped (the newest) when that peer's waiting sends already fill the count cap or
     * its byte share.
     */
    private void dispatch(QueuedSend send) {
        synchronized (waitingByPeer) {
            Deque<QueuedSend> waiting = waitingByPeer.get(send.peer);
            if (waiting != null) {
                long waitingBytes = 0;
                for (QueuedSend queued : waiting) {
                    waitingBytes += queued.size;
                }
                if (waiting.size() >= MAX_QUEUED_SENDS || waitingBytes + send.size > maxWaitingBytesPerPeer) {
                    log.debug("broadcast to {} dropped: {} sends already wait for it", send.peer, waiting.size());
                    send.drop();
                } else {
                    waiting.add(send);
                }
                return;
            }
            waitingByPeer.put(send.peer, new ArrayDeque<>());
        }
        pool.execute(send);
    }

    /** The next send waiting for {@code peer}; when none is, the peer has nothing in flight any more. */
    private QueuedSend nextBehind(String peer) {
        synchronized (waitingByPeer) {
            Deque<QueuedSend> waiting = waitingByPeer.get(peer);
            if (waiting == null) {
                return null;
            }
            QueuedSend next = waiting.poll();
            if (next == null) {
                waitingByPeer.remove(peer);
            }
            return next;
        }
    }

    private void dropBehind(String peer) {
        for (QueuedSend next; (next = nextBehind(peer)) != null; ) {
            next.drop();
        }
    }

    /**
     * One queued peer send, charged against {@link #queuedBytes} for as long as it is queued
     * or running. The charge is released exactly once: in the task's {@code finally} when it
     * runs, or by the pool's rejection handler when a full queue discards it. The task the pool
     * runs is the head of its peer's chain: once it has sent, it hands the next send waiting for
     * that peer back to the pool, at the tail of the queue, so a peer with a backlog never holds
     * a pool thread for the whole of it.
     */
    private final class QueuedSend implements Runnable {
        private final String peer;
        private final String path;
        private final byte[] body;
        private final long size;
        private final AtomicBoolean released = new AtomicBoolean();

        QueuedSend(String peer, String path, byte[] body, long size) {
            this.peer = peer;
            this.path = path;
            this.body = body;
            this.size = size;
        }

        @Override
        public void run() {
            try {
                // A peer that left the set (evicted, or removed) is never sent to: its whole backlog
                // goes with this send.
                if (peers.get().contains(peer)) {
                    sendQuietly(peer, path, body);
                } else {
                    drop();
                    dropBehind(peer);
                    shedStreak.remove(peer);
                }
            } finally {
                release();
                // Still under the peer's key until nothing waits: the next head is queued before
                // this task ends, so the peer never has two in flight.
                QueuedSend next = nextBehind(peer);
                if (next != null) {
                    pool.execute(next);
                }
            }
        }

        void drop() {
            release();
            droppedSends.incrementAndGet();
        }

        void release() {
            if (released.compareAndSet(false, true)) {
                queuedBytes.addAndGet(-size);
            }
        }
    }

    /** Queued/running gossip bytes (package-private for tests). */
    long queuedBytes() {
        return queuedBytes.get();
    }

    /** Sends dropped by the byte budget or a full queue (package-private for tests). */
    long droppedSends() {
        return droppedSends.get();
    }

    /** Runs one send inline (package-private for tests). */
    void sendQuietlyForTest(String peer, String path, byte[] body) {
        sendQuietly(peer, path, body);
    }

    private void sendQuietly(String peer, String path, byte[] body) {
        // Pin the peer to a freshly-resolved, validated IP before every send (PeerExchange
        // .pinnedRequest → PeerHosts.pin). Without this, gossip re-resolved the hostname at
        // send time, so a peer admitted with a public IP could flip DNS to 127.0.0.1 /
        // 169.254.169.254 / an RFC1918 host and receive our POSTs — a blind SSRF (audit M1).
        HttpRequest request;
        try {
            request = PeerExchange.pinnedRequest(peer, path, blockPrivateHosts, tokenPolicy, peer)
                .timeout(SEND_DEADLINE)
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        } catch (SecurityException e) {
            log.debug("broadcast to {} refused (non-routable / rebind): {}", peer, e.toString());
            return;
        } catch (rhizome.core.blockchain.PeerUnavailableException e) {
            // Our resolver failed to name the peer: a transport failure, counted like any other.
            log.debug("broadcast to {} failed: {}", peer, e.toString());
            shedStreak.remove(peer);
            onFailure.accept(peer);
            return;
        }
        try {
            // Whole-exchange deadline (BodyReadDeadline, audit F1/F2): with discarding() the
            // reply body is still read AFTER the request timeout stops applying, so a slow-drip
            // peer could hold a broadcast pool thread indefinitely.
            AtomicReference<AutoCloseable> openBody = new AtomicReference<>();
            int status = BodyReadDeadline.call(SEND_DEADLINE, openBody, () -> {
                HttpResponse<InputStream> response = exchange.client().send(request,
                    HttpResponse.BodyHandlers.ofInputStream());
                InputStream in = response.body();
                openBody.set(in); // publish so a deadline expiry can cancel the JDK exchange
                try (in) {
                    // Only a 2xx body is read: the status alone decides a refusal, so an
                    // oversized body on a benign 400 or 429 must not count as a fault.
                    if (response.statusCode() / 100 == 2) {
                        PeerExchange.readBounded(in, MAX_REPLY_BYTES, "broadcast reply");
                    }
                }
                return response.statusCode();
            });
            recordOutcome(peer, status);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (BodyReadSaturatedException e) {
            // LOCAL pool saturation: says nothing about the peer.
            log.debug("broadcast to {} skipped: local body-read pool saturated", peer);
        } catch (Exception e) {
            log.debug("broadcast to {} failed: {}", peer, e.toString());
            shedStreak.remove(peer);
            onFailure.accept(peer);
        }
    }

    /**
     * Feeds the reply status into the failure counter. Only a 2xx is a success.
     *
     * <p>A 400 is a peer speaking the protocol and refusing this one item:
     * {@code ApiResponses.statusResponse} answers 400 for every non-SUCCESS verdict (item already
     * known, {@code IS_SYNCING}, {@code NODE_DEGRADED}...). It is neither a strike nor a reset.
     *
     * <p>A 429 is the node's own shed: {@code ApiResponses} answers {@code SUBMIT_THROTTLED} with
     * 429 as "not a validity error, tell the peer to retry", and the submit budget is shared by every
     * client, so an honest peer can shed gossip it did not cause. A single 429 is neither a strike
     * nor a reset, and it pins no thread. A run of {@code SHED_STREAK} consecutive 429s to one peer
     * is a failure, and the run starts again: a peer answering every gossip with 429 is evicted
     * after {@code MAX_FAILURES} such runs, while a peer that sheds and recovers never is.
     *
     * <p>Any reply other than a 429, and any transport error, ends a shed run. Any other status is a peer that answered
     * without taking the gossip, and strikes like a transport failure: a 5xx, a 404 no node answers
     * on a gossip route, a redirect, a 401, or a 403. A 401 comes only from the {@code protectReads}
     * bearer gate, since gossip routes sit outside the operator-token gate unless every route is
     * gated. A 403 comes from the browser CSRF guard, which fires only on a POST carrying an Origin
     * header, and peers send none; the host allowlist skips gossip routes. A peer answering every
     * gossip that way loses its slot after {@code MAX_FAILURES} in a row; a 2xx in between resets
     * the count, and an evicted peer is re-admitted after the removal cooldown.
     */
    private void recordOutcome(String peer, int status) {
        if (status == 429) {
            if (shedStreak.merge(peer, 1, Integer::sum) >= SHED_STREAK) {
                shedStreak.remove(peer);
                log.debug("broadcast to {} shed {} sends in a row: failure", peer, SHED_STREAK);
                onFailure.accept(peer);
            }
            return;
        }
        shedStreak.remove(peer);
        if (status / 100 == 2) {
            onSuccess.accept(peer);
        } else if (status != 400) {
            log.debug("broadcast to {} failed: HTTP {}", peer, status);
            onFailure.accept(peer);
        }
    }

    @Override
    public void close() {
        pool.shutdownNow();
    }
}
