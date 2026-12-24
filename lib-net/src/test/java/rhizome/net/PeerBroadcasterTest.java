package rhizome.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import rhizome.core.block.BlockCodec;
import rhizome.core.block.BlockImpl;
import rhizome.crypto.SHA256Hash;

/**
 * The gossip backlog is bounded in BYTES as well as in task count: a queue of 256 tasks each
 * retaining a full block body (up to 4 MiB) would pin ~1 GiB behind a slow drain (audit M3
 * follow-up). Over-budget sends are dropped — gossip is best-effort — and every charged send
 * releases its budget exactly once (on completion or on any drop).
 *
 * <p>Determinism: the server runs on a multi-threaded executor and every accepted send stalls
 * inside the handler until {@link #release} fires in tearDown, so an admitted send holds its
 * byte charge for the whole assertion window and no worker can drain the queue mid-test. The
 * exact-count assertions additionally gate on {@link #arrived} — proof that all 4 pool workers
 * are occupied — so they never depend on task-uptake timing.
 */
class PeerBroadcasterTest {

    private HttpServer server;
    private java.util.concurrent.ExecutorService serverExecutor;
    private String peer;
    private final CountDownLatch release = new CountDownLatch(1);
    /** Counted down by the handler per in-flight send: proves the 4 pool workers are occupied. */
    private final CountDownLatch arrived = new CountDownLatch(4);
    /** Every {@code /submit} the server has received, answered or stalled. */
    private final AtomicInteger received = new AtomicInteger();
    /** Extra servers a test starts (more peers than the one in {@link #setUp}); stopped in tearDown. */
    private final List<HttpServer> extraServers = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        // The default server executor is single-threaded: only ONE stalled send would occupy the
        // handler while the other workers queued on connect — fine for blocking, but the arrived
        // latch needs every worker's send to actually ENTER the handler.
        serverExecutor = Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "broadcaster-test-server");
            t.setDaemon(true);
            return t;
        });
        server = submitServer(new InetSocketAddress("127.0.0.1", 0));
        peer = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Accepts {@code /submit} and stalls it until {@link #release}, so sends stay charged. */
    private HttpServer submitServer(InetSocketAddress address) throws Exception {
        HttpServer submit = HttpServer.create(address, 0);
        submit.setExecutor(serverExecutor);
        submit.createContext("/submit", exchange -> {
            received.incrementAndGet();
            arrived.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] ok = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        submit.start();
        return submit;
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        server.stop(0);
        extraServers.forEach(extra -> extra.stop(0));
        serverExecutor.shutdownNow();
    }

    /** A further peer that stalls every {@code /submit} until {@link #release}, on its own port. */
    private String stalledPeer() throws Exception {
        HttpServer stalled = submitServer(new InetSocketAddress("127.0.0.1", 0));
        extraServers.add(stalled);
        return "http://127.0.0.1:" + stalled.getAddress().getPort();
    }

    /** A further peer that answers every {@code /submit} at once and counts it in {@code hits}. */
    private String answeringPeer(AtomicInteger hits) throws Exception {
        HttpServer answering = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        answering.createContext("/submit", exchange -> {
            exchange.getRequestBody().readAllBytes();
            hits.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        answering.start();
        extraServers.add(answering);
        return "http://127.0.0.1:" + answering.getAddress().getPort();
    }

    private static rhizome.core.block.Block block(int id) {
        return BlockImpl.builder()
            .id(id).timestamp(123456789L).difficulty(4)
            .merkleRoot(SHA256Hash.random())
            .lastBlockHash(SHA256Hash.random())
            .nonce(SHA256Hash.random())
            .build();
    }

    @Test
    void gossipBacklogIsBoundedInBytes() throws Exception {
        var block = block(7);
        long bodySize = BlockCodec.encode(block).length;
        long budget = bodySize * 2 + bodySize / 2; // admits exactly 2 sends of this body
        // Ten distinct stalled peers: one send each, so every send is a head and the shared budget
        // alone decides. (Repeats of one peer would queue behind its head, under the per-peer rules.)
        List<String> peers = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            peers.add(stalledPeer());
        }
        try (var broadcaster = new PeerBroadcaster(() -> peers, false,
                PeerTokenPolicy.none(), new PeerExchange(), budget)) {
            broadcaster.broadcastBlock(block); // the fan-out loop runs on the caller
            // Both counters are charged/dropped on the CALLER thread inside post(), so the
            // exact counts are scheduling-independent; admitted sends cannot release early
            // because the servers stall every send until tearDown.
            assertEquals(8, broadcaster.droppedSends(), "over-budget sends must be dropped");
            assertEquals(2 * bodySize, broadcaster.queuedBytes(),
                "only the admitted sends may hold budget");
        }
    }

    /**
     * NET-12 — Sends waiting behind one peer's in-flight send are capped per peer at
     * {@code MAX_QUEUED_SENDS}, and the newest is the one dropped: one in flight plus 256 waiting
     * are admitted, the 258th send is not. Counted on the caller thread, and the stalled server keeps
     * the head in flight, so the numbers are scheduling-independent.
     */
    @Test
    void sendsWaitingBehindAPeersInFlightSendAreCappedPerPeerAndTheNewestDropped() {
        long admittedBytes = 0;
        try (var broadcaster = new PeerBroadcaster(() -> List.of(peer), false,
                PeerTokenPolicy.none(), new PeerExchange(), Long.MAX_VALUE)) {
            int admitted = 1 + PeerBroadcaster.MAX_QUEUED_SENDS;
            for (int id = 1; id <= admitted + 1; id++) {
                var block = block(id);
                broadcaster.broadcastBlock(block);
                if (id <= admitted) {
                    admittedBytes += BlockCodec.encode(block).length;
                }
            }
            assertEquals(1, broadcaster.droppedSends(), "only the newest send past the per-peer cap is dropped");
            assertEquals(admittedBytes, broadcaster.queuedBytes(),
                "the in-flight and the admitted waiting sends hold budget until they run");
        }
    }

    /**
     * NET-12 — A stalled peer's waiting sends hold at most a quarter of the byte budget, so one stalled
     * peer cannot consume the budget a second peer needs: the second peer's send is admitted, where
     * the shared budget alone would have let the first peer's backlog take all of it.
     */
    @Test
    void aStalledPeersBacklogCannotConsumeTheBudgetOfASecondPeer() throws Exception {
        var first = block(10);
        long bodySize = BlockCodec.encode(first).length;
        String stalledA = stalledPeer();
        String stalledB = stalledPeer();
        AtomicReference<List<String>> targets = new AtomicReference<>(List.of(stalledA));
        try (var broadcaster = new PeerBroadcaster(() -> targets.get(), false,
                PeerTokenPolicy.none(), new PeerExchange(), 4 * bodySize)) {
            // Peer A: block 10 in flight (one body), block 11 admitted (its waiting share is one
            // body), 12 to 14 dropped: the waiting share is a quarter of the budget.
            broadcaster.broadcastBlock(first);
            broadcaster.broadcastBlock(block(11));
            broadcaster.broadcastBlock(block(12));
            broadcaster.broadcastBlock(block(13));
            broadcaster.broadcastBlock(block(14));
            assertEquals(3, broadcaster.droppedSends(), "the first peer's waiting share is one body");
            // Peer B: its send is admitted from the budget A left (A holds two bodies, budget is four).
            targets.set(List.of(stalledB));
            broadcaster.broadcastBlock(block(15));
            assertEquals(3, broadcaster.droppedSends(), "the second peer's send is admitted");
            assertEquals(3 * bodySize, broadcaster.queuedBytes(), "A's two sends and B's one hold budget");
        }
    }

    /**
     * NET-12 — A peer that leaves the peer set (evicted, or removed) loses its waiting backlog: the
     * send already in flight completes, and no send waiting for that peer is ever started.
     */
    @Test
    void aPeerThatLeavesThePeerSetLosesItsWaitingBacklog() throws Exception {
        String stalled = stalledPeer();
        AtomicReference<List<String>> targets = new AtomicReference<>(List.of(stalled));
        try (var broadcaster = new PeerBroadcaster(() -> targets.get(), false,
                PeerTokenPolicy.none(), new PeerExchange(), Long.MAX_VALUE)) {
            for (int id = 1; id <= 3; id++) {
                broadcaster.broadcastBlock(block(id));
            }
            assertTrue(eventually(() -> received.get() >= 1), "the head is in flight");
            targets.set(List.of());
            release.countDown();
            assertTrue(eventually(() -> broadcaster.droppedSends() == 2),
                "the two sends waiting for the departed peer are dropped");
            assertTrue(eventually(() -> broadcaster.queuedBytes() == 0), "every charge is released");
            assertEquals(1, received.get(), "no send waiting for a peer outside the set is started");
        }
    }

    /**
     * NET-12 — A burst of twenty blocks to one peer is delivered in full: the sends behind the one
     * in flight wait for it and none is dropped. The server answers at once here.
     */
    @Test
    void aBurstOfTwentyToOnePeerIsDeliveredInFull() throws Exception {
        release.countDown();
        try (var broadcaster = new PeerBroadcaster(() -> List.of(peer), false)) {
            for (int id = 1; id <= 20; id++) {
                broadcaster.broadcastBlock(block(id));
            }
            assertTrue(eventually(() -> received.get() == 20), "every send of the burst arrives");
            assertEquals(0, broadcaster.droppedSends(), "no send of the burst is dropped");
        }
    }

    @Test
    void countFullQueueDropsNewestAndReclaimsItsBytes() throws Exception {
        // 4 pool threads (blocked on the stalled peers) + 256 queue slots = 260 admitted sends;
        // the rest are rejected by the handler, which must reclaim their byte charge. The peers
        // are 300 distinct loopback addresses of the one server: a peer never has two sends in
        // flight (NET-12), so the same peer repeated would queue behind a single running send.
        // Only this test needs the other 127.x.y.z addresses, so only it rebinds the server to
        // the wildcard address on purpose (the aliases reach only a wildcard bind; the server
        // stalls and answers nothing until teardown); setUp keeps every other test on 127.0.0.1.
        assumeLoopbackAliasesBind();
        server.stop(0);
        server = submitServer(new InetSocketAddress(0));
        var block = block(8);
        long bodySize = BlockCodec.encode(block).length;
        int port = server.getAddress().getPort();
        var peers = IntStream.range(0, 300)
            .mapToObj(i -> "http://127.0." + i / 200 + "." + (i % 200 + 1) + ":" + port)
            .toList();
        try (var broadcaster = new PeerBroadcaster(() -> peers, false,
                PeerTokenPolicy.none(), new PeerExchange(), Long.MAX_VALUE)) {
            broadcaster.broadcastBlock(block);
            // Gate on all 4 workers being occupied by a stalled send: from here on no worker can
            // take a queued task, so the queue contents — and thus the byte charge — are frozen.
            assertTrue(arrived.await(10, TimeUnit.SECONDS), "all 4 pool workers occupied");
            assertEquals(40, broadcaster.droppedSends(), "past 4+256 slots the new send is dropped");
            assertEquals(260 * bodySize, broadcaster.queuedBytes(),
                "exactly the admitted 4 running + 256 queued sends hold budget; "
                    + "rejected sends must not leak their byte charge");
        }
    }

    /**
     * NET-12 — One peer's backlog cannot pin every pool thread: its sends run one at a time, so a
     * stalled peer holds one gossip thread however many blocks queue behind it, and another peer's
     * send still runs at once. On the code before NET-12 the stalled peer's queued sends took all four
     * pool threads, and the second peer's send waited for a release that never came.
     */
    @Test
    void aStalledPeersBacklogCannotPinEveryPoolThread() throws Exception {
        AtomicInteger answered = new AtomicInteger();
        String answering = answeringPeer(answered);
        String stalledPeer = stalledPeer();
        AtomicReference<List<String>> targets = new AtomicReference<>(List.of(stalledPeer));
        try (var broadcaster = new PeerBroadcaster(() -> targets.get(), false,
                PeerTokenPolicy.none(), new PeerExchange(), Long.MAX_VALUE)) {
            for (int id = 1; id <= 6; id++) {
                broadcaster.broadcastBlock(block(id)); // one in flight to the stalled peer, five behind it
            }
            assertTrue(eventually(() -> received.get() >= 1), "the stalled peer's head is in flight");
            targets.set(List.of(answering));
            broadcaster.broadcastBlock(block(7));
            assertTrue(eventually(() -> answered.get() == 1),
                "the second peer's send runs while the stalled peer holds one thread");
        }
    }

    /**
     * NET-12 — A full pool queue rejects a peer's hand-off: the send that would run next is
     * dropped together with the sends waiting behind it, the peer's key is removed rather than
     * left wedged, and a later send to the same peer is still dispatched. A regression guard for
     * the hand-off path, not a RED proof of the 2xx defect.
     */
    @Test
    void aRejectedHandOffDropsThePeersBacklogAndALaterSendStillGoes() throws Exception {
        assumeLoopbackAliasesBind();
        CountDownLatch pinned = new CountDownLatch(4);
        CountDownLatch hold = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch delivered = new CountDownLatch(2);
        List<byte[]> received = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean chainHead = new AtomicBoolean(true);
        ExecutorService threads = Executors.newFixedThreadPool(8);
        HttpServer stall = HttpServer.create(new InetSocketAddress(0), 0);
        stall.setExecutor(threads);
        stall.createContext("/", ex -> {
            pinned.countDown();
            awaitQuietly(hold);
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        HttpServer chain = HttpServer.create(new InetSocketAddress(0), 0);
        chain.setExecutor(threads);
        chain.createContext("/", ex -> {
            received.add(ex.getRequestBody().readAllBytes());
            if (chainHead.compareAndSet(true, false)) {
                pinned.countDown();
                awaitQuietly(gate);
            }
            delivered.countDown();
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        stall.start();
        chain.start();
        String chainPeer = "http://127.0.0.1:" + chain.getAddress().getPort();
        List<String> pinning = new ArrayList<>(List.of(
            "http://127.0.0.2:" + stall.getAddress().getPort(),
            "http://127.0.0.3:" + stall.getAddress().getPort(),
            "http://127.0.0.4:" + stall.getAddress().getPort()));
        pinning.add(chainPeer);
        // 256 peers nothing listens on (refused at once): exactly the queue's 256 slots.
        int refusedPort = server.getAddress().getPort();
        List<String> refused = IntStream.range(0, 256)
            .mapToObj(i -> "http://127.0." + (2 + i / 200) + "." + (i % 200 + 1) + ":" + refusedPort)
            .toList();
        var first = block(1);
        var second = block(2);
        var third = block(3);
        var fourth = block(4);
        var fifth = block(5);
        AtomicReference<List<String>> targets = new AtomicReference<>(pinning);
        try (var broadcaster = new PeerBroadcaster(() -> targets.get(), false,
                PeerTokenPolicy.none(), new PeerExchange(), Long.MAX_VALUE)) {
            broadcaster.broadcastBlock(first);
            assertTrue(pinned.await(10, TimeUnit.SECONDS), "all four pool threads pinned");
            targets.set(refused);
            broadcaster.broadcastBlock(second); // the queue is now full
            targets.set(List.of(chainPeer));
            broadcaster.broadcastBlock(third); // the chain's head is in flight: these wait
            broadcaster.broadcastBlock(fourth);
            // The refused peers stay in the peer set until their queued sends have run: a send to a
            // peer that has left the set is dropped, and this test is about the hand-off only.
            List<String> members = new ArrayList<>(refused);
            members.add(chainPeer);
            targets.set(members);
            gate.countDown(); // the head finishes while the queue is full: its hand-off is rejected
            assertTrue(eventually(() -> broadcaster.droppedSends() == 2),
                "the rejected hand-off drops the next send and the backlog behind it");
            assertEquals(2, broadcaster.droppedSends());

            hold.countDown(); // the pool drains, freeing a slot
            assertTrue(eventually(() -> broadcaster.queuedBytes() == 0), "the refused sends have all run");
            targets.set(List.of(chainPeer));
            broadcaster.broadcastBlock(fifth);
            assertTrue(delivered.await(10, TimeUnit.SECONDS), "a later send to the same peer is still delivered");
            assertEquals(2, received.size(), "only the head and the later send arrive");
            assertTrue(Arrays.equals(received.get(0), BlockCodec.encode(first)), "the head arrives first");
            assertTrue(Arrays.equals(received.get(1), BlockCodec.encode(fifth)),
                "the send after the drop arrives, the dropped ones never do");
            assertTrue(eventually(() -> broadcaster.queuedBytes() == 0),
                "every charge is released once the queue has drained");
        } finally {
            hold.countDown();
            gate.countDown();
            stall.stop(0);
            chain.stop(0);
            threads.shutdownNow();
        }
    }

    /** Polls {@code condition} for up to ten seconds; true when it holds in time. */
    private static boolean eventually(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }

    /**
     * The tests address peers at 127.x.y.z aliases. Linux routes all of 127/8 to loopback, macOS
     * does not by default: there the test is skipped, not failed.
     */
    private static void assumeLoopbackAliasesBind() {
        try (var probe = new ServerSocket()) {
            probe.bind(new InetSocketAddress("127.0.0.2", 0));
        } catch (IOException e) {
            Assumptions.assumeTrue(false, "127.0.0.2 is not a loopback alias on this host: " + e);
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
