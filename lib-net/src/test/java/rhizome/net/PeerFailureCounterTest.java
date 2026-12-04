package rhizome.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import rhizome.core.block.Block;
import rhizome.core.block.BlockImpl;
import rhizome.crypto.SHA256Hash;

/** The per-peer transport-failure counter shared by PEX, pull sync and gossip. */
class PeerFailureCounterTest {

    /**
     * NET-12 — Tarpit a peer on sync or gossip while it keeps answering PEX: transport failures
     * from any channel feed the one counter that evicts, and a seed is never evicted by it.
     */
    @Test
    void transportFailuresFromAnyChannelEvictAfterThreeButNeverASeed() {
        PeerRegistry registry = new PeerRegistry(null, 16);
        String peer = "http://127.0.0.1:4001";
        String seed = "http://127.0.0.1:4002";
        registry.add(peer);
        registry.addSeeds(List.of(seed));

        assertFalse(registry.recordFailure(peer));
        assertFalse(registry.recordFailure(peer));
        registry.recordSuccess(peer); // a success resets the CONSECUTIVE count
        assertFalse(registry.recordFailure(peer));
        assertFalse(registry.recordFailure(peer));
        assertTrue(registry.recordFailure(peer), "third consecutive failure evicts");
        assertFalse(registry.snapshot().contains(peer));

        for (int i = 0; i < 10; i++) {
            assertFalse(registry.recordFailure(seed), "a seed accumulates the count but is never evicted");
        }
        assertTrue(registry.snapshot().contains(seed));
        assertFalse(registry.recordFailure("http://127.0.0.1:4999"), "an unknown peer is ignored");
    }

    /** NET-12 — gossip send failures reach the sink and evict the peer. */
    @Test
    void gossipOutcomesFeedTheSharedCounter() {
        PeerRegistry registry = new PeerRegistry(null, 16);
        String dead = "http://127.0.0.1:1"; // nothing listens: connection refused
        registry.add(dead);
        try (PeerBroadcaster b = new PeerBroadcaster(registry::snapshot, false)
                .withOutcomeSinks(registry::recordFailure, registry::recordSuccess)) {
            for (int i = 0; i < PeerRegistry.MAX_FAILURES && registry.snapshot().contains(dead); i++) {
                b.sendQuietlyForTest(dead, "/submit", new byte[] {1});
            }
        }
        assertFalse(registry.snapshot().contains(dead), "repeated gossip failures evict the peer");
    }

    /**
     * NET-14 -- a gossip send to a name our resolver cannot answer is a transport failure, counted
     * like a timeout: the peer is not refused silently (which would hide the failure) and is not
     * banned. The resolver failure is local, so it must not read as the peer's misbehaviour.
     */
    @Test
    void anUnresolvableGossipTargetIsATransportFailureNotABan() {
        PeerRegistry registry = new PeerRegistry(null, 16);
        String unresolved = "http://gossip-target-" + Long.toHexString(System.nanoTime())
            + HangingTestResolverProvider.NXDOMAIN_SUFFIX + ":3000";
        registry.add(unresolved);
        try (PeerBroadcaster b = new PeerBroadcaster(registry::snapshot, true)
                .withOutcomeSinks(registry::recordFailure, registry::recordSuccess)) {
            b.sendQuietlyForTest(unresolved, "/submit", new byte[] {1});
        }
        assertEquals(1, registry.failureCount(unresolved), "the failed send counts against the peer");
        assertFalse(registry.isBanned(unresolved, null), "a resolver failure is never a ban");
    }

    /**
     * NET-14 — Flip a peer's DNS after admission so its ban lands on (and is checked against) a
     * different address than the one that misbehaved: bans key on the IP the connection was pinned
     * to, handed in by the caller, and never resolve a name again.
     */
    @Test
    void banKeysOnTheDialledIpNotOnAFreshResolution() {
        PeerBanList bans = new PeerBanList(100, 60_000L, 64);
        PeerId a = PeerId.of("http://never-resolves-a.invalid:3000");
        PeerId b = PeerId.of("http://never-resolves-b.invalid:3000");
        assertTrue(bans.misbehave(a, 100, "203.0.113.7"));
        assertTrue(bans.isBanned(a, "203.0.113.7"));
        assertTrue(bans.isBanned(b, "203.0.113.7"), "same dialled endpoint, different name: still banned");
        assertFalse(bans.isBanned(b, "203.0.113.8"), "a different dialled address is a different endpoint");
    }

    /**
     * NET-19 -- the ban key must be the IP the connection was actually made to, not the admission-time
     * IP and never a fresh resolution. Admitted at .7, DNS flips to .9, the peer is contacted at .9 and
     * misbehaves: the ban lands on .9 (the address that misbehaved), and the admission-time .7 is left alone.
     */
    @Test
    void theRegistryBansTheAddressTheConnectionWasMadeToAfterADnsFlip() throws Exception {
        PeerHosts.resetCacheForTests();
        PeerBanList bans = new PeerBanList(100, 60_000L, 64);
        PeerRegistry registry = new PeerRegistry(null, 16, bans);
        String url = "http://flip-ban.test:3000";

        PeerHosts.primeCacheForTests("flip-ban.test", InetAddress.getByName("203.0.113.7"));
        assertTrue(registry.add(url));
        PeerHosts.primeCacheForTests("flip-ban.test", InetAddress.getByName("203.0.113.9"));
        String contacted = new HttpPeerSource(url, false).pin();
        assertTrue(registry.penalize(url, 100, contacted));
        assertTrue(bans.isBanned(PeerId.of("http://203.0.113.9:3000")), "the address actually contacted is banned");
        assertFalse(bans.isBanned(PeerId.of("http://203.0.113.7:3000")), "the admission-time address is not");
        PeerHosts.resetCacheForTests();
    }

    /**
     * NET-19 -- a penalty is keyed on the address its offending connection was made to, not on the
     * address a later connect to the same peer pinned: a dial at .9 (the offence), then an honest dial
     * at .8 after the flip, and the penalty for the first must ban .9 and leave .8 alone.
     * Regression guard, not a red proof: the admission-time address is the offending one here, so it
     * passes on a penalty keyed on admission too. It guards against a shared per-peer address slot
     * that a later pin of the same peer would overwrite.
     */
    @Test
    void aPenaltyBansTheAddressTheOffendingConnectionWasMadeTo() throws Exception {
        PeerHosts.resetCacheForTests();
        PeerBanList bans = new PeerBanList(100, 60_000L, 64);
        PeerRegistry registry = new PeerRegistry(null, 16, bans);
        String url = "http://pin-order.test:3000";

        PeerHosts.primeCacheForTests("pin-order.test", InetAddress.getByName("203.0.113.9"));
        assertTrue(registry.add(url));
        String offending = new HttpPeerSource(url, false).pin();
        PeerHosts.primeCacheForTests("pin-order.test", InetAddress.getByName("203.0.113.8"));
        String later = new HttpPeerSource(url, false).pin();
        assertEquals("203.0.113.8", later);
        assertTrue(registry.penalize(url, 100, offending));
        assertTrue(bans.isBanned(PeerId.of("http://203.0.113.9:3000")), "the address that served the offence");
        assertFalse(bans.isBanned(PeerId.of("http://203.0.113.8:3000")), "the honest later address is not banned");
        PeerHosts.resetCacheForTests();
    }

    /**
     * NET-19 -- the ban check before a connect must judge the address the connect will dial. The name
     * flips to an address already banned for another name's offence before anything is contacted: the
     * check made before the connect must refuse it, not read the admission-time address.
     */
    @Test
    void aBanCheckBeforeTheConnectSeesTheAddressTheConnectWillDial() throws Exception {
        PeerHosts.resetCacheForTests();
        PeerBanList bans = new PeerBanList(100, 60_000L, 64);
        PeerRegistry registry = new PeerRegistry(null, 16, bans);
        String url = "http://check-flip.test:3000";

        PeerHosts.primeCacheForTests("check-flip.test", InetAddress.getByName("203.0.113.7"));
        assertTrue(registry.add(url));
        assertTrue(bans.misbehave(PeerId.of("http://alias-of-banned.test:3000"), 100, "203.0.113.9"));
        PeerHosts.primeCacheForTests("check-flip.test", InetAddress.getByName("203.0.113.9"));
        assertTrue(registry.isBanned(url, new HttpPeerSource(url, false).pin()),
            "the check must see the address the connect will dial");
        PeerHosts.resetCacheForTests();
    }

    /**
     * NET-19 -- admission judges the address the peer will be dialled at: a name that resolves to an
     * address already banned for another name's offence is refused outright, so a ban cannot be
     * reached by admitting a fresh name that points at it.
     */
    @Test
    void aNameResolvingToABannedAddressIsRefusedAtAdmission() throws Exception {
        PeerHosts.resetCacheForTests();
        PeerBanList bans = new PeerBanList(100, 60_000L, 64);
        PeerRegistry registry = new PeerRegistry(null, 16, bans);
        assertTrue(bans.misbehave(PeerId.of("http://alias-of-banned.test:3000"), 100, "203.0.113.9"));

        PeerHosts.primeCacheForTests("fresh-name.test", InetAddress.getByName("203.0.113.9"));
        assertFalse(registry.add("http://fresh-name.test:3000"), "the banned address is refused at admission");
        PeerHosts.primeCacheForTests("fresh-name.test", InetAddress.getByName("203.0.113.7"));
        assertTrue(registry.add("http://fresh-name.test:3000"), "an honest address is admitted");
        PeerHosts.resetCacheForTests();
    }

    /**
     * NET-19 -- a peer admitted at an honest host's address, whose name later flips to an attacker's
     * address and misbehaves there, must not blacklist the honest host: the ban lands on the address
     * the attacker was contacted at, so the honest node stays admissible.
     */
    @Test
    void anHonestAddressIsNotBannedForAnotherNamesMisbehaviour() throws Exception {
        PeerHosts.resetCacheForTests();
        PeerBanList bans = new PeerBanList(100, 60_000L, 64);
        PeerRegistry registry = new PeerRegistry(null, 16, bans);
        String attacker = "http://evil-flip.test:3000";

        PeerHosts.primeCacheForTests("evil-flip.test", InetAddress.getByName("203.0.113.7"));
        assertTrue(registry.add(attacker));
        PeerHosts.primeCacheForTests("evil-flip.test", InetAddress.getByName("203.0.113.9"));
        assertTrue(registry.penalize(attacker, 100, new HttpPeerSource(attacker, false).pin()));

        PeerHosts.primeCacheForTests("honest-host.test", InetAddress.getByName("203.0.113.7"));
        String honest = "http://honest-host.test:3000";
        assertTrue(registry.add(honest), "the honest host sharing the attacker's old address is still admitted");
        assertFalse(registry.isBanned(honest, new HttpPeerSource(honest, false).pin()));
        PeerHosts.resetCacheForTests();
    }

    /**
     * NET-19 -- an https dial keeps the hostname and resolves it again, so the address our own
     * resolution answered is not the one the connection reached: whoever owns the name can answer us
     * with a victim's address and serve its chain from its own. Every penalty therefore books on the
     * name alone. Three names-on-ports struck to a ban each, all resolving to the victim, must leave
     * the victim's endpoint unbanned, and its address unescalated by the rotation.
     */
    @Test
    void anHttpsPenaltyBooksOnTheNameAndBlamesNoAddress() throws Exception {
        PeerHosts.resetCacheForTests();
        PeerBanList bans = new PeerBanList(100, 60_000L, 64);
        PeerRegistry registry = new PeerRegistry(null, 16, bans);
        PeerHosts.primeCacheForTests("evil-tls.test", InetAddress.getByName("203.0.113.7"));

        for (int port : new int[] {3000, 3001, 3002}) {
            String attacker = "https://evil-tls.test:" + port;
            assertTrue(registry.add(attacker));
            String pinned = new HttpPeerSource(attacker, false).pin();
            assertNull(pinned, "an https dial is not pinned to the address we resolved");
            assertTrue(registry.penalize(attacker, 100, pinned));
            assertTrue(registry.isBanned(attacker, pinned), "the name that misbehaved is banned");
        }

        assertFalse(bans.isBanned(PeerId.of("http://203.0.113.7:3000"), "203.0.113.7"),
            "the victim's endpoint was banned for a connection it never served");
        assertFalse(bans.isBanned(PeerId.of("http://203.0.113.7:4000"), "203.0.113.7"),
            "the victim's address was escalated for names it does not own");
        PeerHosts.resetCacheForTests();
    }

    /**
     * NET-12 -- a successful gossip send clears the consecutive-failure count, so only CONSECUTIVE
     * failures evict. A regression guard, not a RED proof: it passes on the code before NET-12 too.
     */
    @Test
    void aSuccessfulGossipSendClearsTheFailureCount() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.start();
        try {
            String live = "http://127.0.0.1:" + server.getAddress().getPort();
            PeerRegistry registry = new PeerRegistry(null, 16);
            assertTrue(registry.add(live));
            registry.recordFailure(live);
            registry.recordFailure(live);
            assertEquals(2, registry.failureCount(live));
            try (PeerBroadcaster b = new PeerBroadcaster(registry::snapshot, false)
                    .withOutcomeSinks(registry::recordFailure, registry::recordSuccess)) {
                b.sendQuietlyForTest(live, "/submit", new byte[] {1});
            }
            assertEquals(0, registry.failureCount(live), "a good gossip exchange resets the count");
        } finally {
            server.stop(0);
        }
    }

    /** A peer that answers every request with {@code status.get()} and a small JSON status body. */
    private static HttpServer peerAnswering(AtomicInteger status) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            byte[] reply = "{\"status\":\"IS_SYNCING\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status.get(), reply.length);
            ex.getResponseBody().write(reply);
            ex.close();
        });
        server.start();
        return server;
    }

    private static String urlOf(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static Block block(int id) {
        return BlockImpl.builder()
            .id(id).timestamp(123456789L).difficulty(4)
            .merkleRoot(SHA256Hash.random())
            .lastBlockHash(SHA256Hash.random())
            .nonce(SHA256Hash.random())
            .build();
    }

    /**
     * NET-12 — Answer every gossip with a server error, a 404 no node answers on a gossip route, a
     * gate refusal (401, 403), a redirect, or another 4xx refusal: a peer that replies but never
     * takes a block is not a working peer, so every non-2xx reply other than the benign 400 and a
     * single 429 shed strikes the same counter a transport failure does, and the usual strike count
     * evicts it. (A run of 429s is covered by the shed-streak tests.)
     */
    @Test
    void aPeerAnsweringOutsideTheProtocolIsEvictedAfterTheUsualStrikeCount() throws Exception {
        AtomicInteger status = new AtomicInteger();
        HttpServer server = peerAnswering(status);
        try {
            String peer = urlOf(server);
            for (int faulty : new int[] {500, 503, 404, 401, 403, 409, 413, 302}) {
                status.set(faulty);
                PeerRegistry registry = new PeerRegistry(null, 16);
                assertTrue(registry.add(peer));
                try (PeerBroadcaster b = new PeerBroadcaster(registry::snapshot, false)
                        .withOutcomeSinks(registry::recordFailure, registry::recordSuccess)) {
                    for (int strike = 1; strike < PeerRegistry.MAX_FAILURES; strike++) {
                        b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                        assertEquals(strike, registry.failureCount(peer), faulty + " is a strike");
                        assertTrue(registry.snapshot().contains(peer));
                    }
                    b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                }
                assertFalse(registry.snapshot().contains(peer),
                    faulty + " on every send evicts the peer after " + PeerRegistry.MAX_FAILURES);
            }
        } finally {
            server.stop(0);
        }
    }

    /** NET-12 — any 2xx reply is the one success: it clears the CONSECUTIVE strike count. */
    @Test
    void aSuccessBetweenServerErrorsResetsTheConsecutiveCount() throws Exception {
        AtomicInteger status = new AtomicInteger(500);
        HttpServer server = peerAnswering(status);
        try {
            String peer = urlOf(server);
            PeerRegistry registry = new PeerRegistry(null, 16);
            assertTrue(registry.add(peer));
            try (PeerBroadcaster b = new PeerBroadcaster(registry::snapshot, false)
                    .withOutcomeSinks(registry::recordFailure, registry::recordSuccess)) {
                for (int success : new int[] {200, 202, 204, 299}) {
                    status.set(500);
                    b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                    b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                    assertEquals(2, registry.failureCount(peer), "the strikes before " + success);

                    status.set(success);
                    b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                    assertEquals(0, registry.failureCount(peer), success + " resets the count");
                }
                status.set(500);
                b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                assertEquals(1, registry.failureCount(peer), "the earlier strikes did not carry over");
                assertTrue(registry.snapshot().contains(peer));
            }
        } finally {
            server.stop(0);
        }
    }

    /**
     * NET-12 — A healthy peer that merely refuses a block (400 with a status body: {@code
     * IS_SYNCING}, already known, {@code NODE_DEGRADED}) is up and speaking the protocol. Honest
     * gossip produces these routinely, so they are neither a strike nor a success: the count stays
     * where it was.
     */
    @Test
    void aBenignRefusalIsNeitherAStrikeNorAReset() throws Exception {
        AtomicInteger status = new AtomicInteger();
        HttpServer server = peerAnswering(status);
        try {
            String peer = urlOf(server);
            PeerRegistry registry = new PeerRegistry(null, 16);
            assertTrue(registry.add(peer));
            registry.recordFailure(peer);
            registry.recordFailure(peer);
            try (PeerBroadcaster b = new PeerBroadcaster(registry::snapshot, false)
                    .withOutcomeSinks(registry::recordFailure, registry::recordSuccess)) {
                status.set(400);
                for (int i = 0; i < 2 * PeerRegistry.MAX_FAILURES; i++) {
                    b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                }
                assertEquals(2, registry.failureCount(peer), "400 must not move the count");
                assertTrue(registry.snapshot().contains(peer), "400 must not evict");
            }
        } finally {
            server.stop(0);
        }
    }

    /**
     * NET-12 — A 429 is the node's own shed, not a fault: {@code SUBMIT_THROTTLED} is answered 429
     * with "tell the peer to retry", and a peer whose submit budget other clients spent sends the
     * same status to honest gossip. A short run of them is neither a strike nor a reset, as a 400
     * refusal is, so a healthy peer shedding gossip keeps its slot and its count.
     */
    @Test
    void aShedRunShorterThanTheStreakIsNeitherAStrikeNorAReset() throws Exception {
        AtomicInteger status = new AtomicInteger();
        HttpServer server = peerAnswering(status);
        try {
            String peer = urlOf(server);
            PeerRegistry registry = new PeerRegistry(null, 16);
            assertTrue(registry.add(peer));
            registry.recordFailure(peer);
            registry.recordFailure(peer);
            try (PeerBroadcaster b = new PeerBroadcaster(registry::snapshot, false)
                    .withOutcomeSinks(registry::recordFailure, registry::recordSuccess)) {
                status.set(429);
                for (int i = 0; i < 2 * PeerRegistry.MAX_FAILURES; i++) {
                    b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                }
                assertEquals(2, registry.failureCount(peer), "429 must not move the count");
                assertTrue(registry.snapshot().contains(peer), "429 must not evict");
            }
        } finally {
            server.stop(0);
        }
    }

    /**
     * NET-12 — A peer that answers every gossip with 429 is not a healthy peer that sheds: each run
     * of {@code SHED_STREAK} consecutive 429s records one failure, so {@code MAX_FAILURES} such
     * runs evict it, and not one send earlier.
     */
    @Test
    void aPeerAnsweringEverySendWith429IsEvictedAfterThreeShedStreaks() throws Exception {
        AtomicInteger status = new AtomicInteger(429);
        HttpServer server = peerAnswering(status);
        try {
            String peer = urlOf(server);
            PeerRegistry registry = new PeerRegistry(null, 16);
            assertTrue(registry.add(peer));
            try (PeerBroadcaster b = new PeerBroadcaster(registry::snapshot, false)
                    .withOutcomeSinks(registry::recordFailure, registry::recordSuccess)) {
                for (int streak = 1; streak < PeerRegistry.MAX_FAILURES; streak++) {
                    for (int i = 0; i < PeerBroadcaster.SHED_STREAK; i++) {
                        b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                    }
                    assertEquals(streak, registry.failureCount(peer), "one failure per full shed streak");
                    assertTrue(registry.snapshot().contains(peer));
                }
                for (int i = 0; i < PeerBroadcaster.SHED_STREAK - 1; i++) {
                    b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                }
                assertTrue(registry.snapshot().contains(peer), "a streak one send short is not yet a strike");
                b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
            }
            assertFalse(registry.snapshot().contains(peer),
                "429 on every send evicts the peer after " + PeerRegistry.MAX_FAILURES + " shed streaks");
        } finally {
            server.stop(0);
        }
    }

    /**
     * NET-12 — A 2xx ends a shed streak: a peer that sheds under load and recovers is never evicted,
     * however many 429s it answers in total, because no run of consecutive sheds ever reaches the
     * streak length.
     */
    @Test
    void shedRepliesInterleavedWithSuccessesNeverEvict() throws Exception {
        AtomicInteger status = new AtomicInteger();
        HttpServer server = peerAnswering(status);
        try {
            String peer = urlOf(server);
            PeerRegistry registry = new PeerRegistry(null, 16);
            assertTrue(registry.add(peer));
            try (PeerBroadcaster b = new PeerBroadcaster(registry::snapshot, false)
                    .withOutcomeSinks(registry::recordFailure, registry::recordSuccess)) {
                for (int round = 0; round < 5 * PeerRegistry.MAX_FAILURES; round++) {
                    status.set(429);
                    for (int i = 0; i < PeerBroadcaster.SHED_STREAK - 1; i++) {
                        b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                    }
                    status.set(200);
                    b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                }
                assertEquals(0, registry.failureCount(peer), "every 2xx ends the shed streak");
                assertTrue(registry.snapshot().contains(peer), "a recovering shedder keeps its slot");
            }
        } finally {
            server.stop(0);
        }
    }

    /**
     * NET-12 — The shed streak counts CONSECUTIVE 429s: a benign refusal (400) between two full
     * runs of sheds restarts the run, so neither run reaches the streak length.
     */
    @Test
    void aRefusalBetweenTwoShedRunsRestartsTheStreak() throws Exception {
        AtomicInteger status = new AtomicInteger();
        HttpServer server = peerAnswering(status);
        try {
            String peer = urlOf(server);
            PeerRegistry registry = new PeerRegistry(null, 16);
            assertTrue(registry.add(peer));
            try (PeerBroadcaster b = new PeerBroadcaster(registry::snapshot, false)
                    .withOutcomeSinks(registry::recordFailure, registry::recordSuccess)) {
                for (int run = 0; run < 2; run++) {
                    status.set(429);
                    for (int i = 0; i < PeerBroadcaster.SHED_STREAK - 1; i++) {
                        b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                    }
                    status.set(400);
                    b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                }
                assertEquals(0, registry.failureCount(peer), "no run of sheds reached the streak length");
                assertTrue(registry.snapshot().contains(peer));
            }
        } finally {
            server.stop(0);
        }
    }

    /**
     * NET-12 — A transport failure ends a shed run as any other non-429 outcome does: nine 429s, a truncated
     * 2xx reply, then nine more 429s make one strike (the failure), not two. A run that carried over
     * the transport failure would reach the streak length again on its first send of the second run.
     */
    @Test
    void aTransportFailureEndsAShedRun() throws Exception {
        AtomicInteger status = new AtomicInteger(429);
        AtomicBoolean truncate = new AtomicBoolean();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            if (truncate.getAndSet(false)) {
                ex.sendResponseHeaders(200, 1024); // promises a body it never sends: a transport error
            } else {
                ex.sendResponseHeaders(status.get(), -1);
            }
            ex.close();
        });
        server.start();
        try {
            String peer = urlOf(server);
            PeerRegistry registry = new PeerRegistry(null, 16);
            assertTrue(registry.add(peer));
            try (PeerBroadcaster b = new PeerBroadcaster(registry::snapshot, false)
                    .withOutcomeSinks(registry::recordFailure, registry::recordSuccess)) {
                for (int i = 0; i < PeerBroadcaster.SHED_STREAK - 1; i++) {
                    b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                }
                truncate.set(true);
                b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                assertEquals(1, registry.failureCount(peer), "the truncated reply is a transport failure");
                for (int i = 0; i < PeerBroadcaster.SHED_STREAK - 1; i++) {
                    b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                }
                assertEquals(1, registry.failureCount(peer), "the transport failure ended the shed run");
            }
        } finally {
            server.stop(0);
        }
    }

    /**
     * NET-12 — The status alone decides a reply: a benign refusal (400) whose body is larger than
     * the reply cap is still neither a strike nor a reset. Reading an oversized body must not turn
     * a refusal into a fault.
     */
    @Test
    void aBenignRefusalWithAnOversizedBodyIsStillNeitherAStrikeNorAReset() throws Exception {
        byte[] oversized = new byte[128 * 1024]; // above the 64 KiB reply cap
        AtomicInteger status = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ex.sendResponseHeaders(status.get(), oversized.length);
            ex.getResponseBody().write(oversized);
            ex.close();
        });
        server.start();
        try {
            String peer = urlOf(server);
            PeerRegistry registry = new PeerRegistry(null, 16);
            assertTrue(registry.add(peer));
            registry.recordFailure(peer);
            registry.recordFailure(peer);
            try (PeerBroadcaster b = new PeerBroadcaster(registry::snapshot, false)
                    .withOutcomeSinks(registry::recordFailure, registry::recordSuccess)) {
                status.set(400);
                for (int i = 0; i < 2 * PeerRegistry.MAX_FAILURES; i++) {
                    b.sendQuietlyForTest(peer, "/submit", new byte[] {1});
                }
                assertEquals(2, registry.failureCount(peer), "400 with a large body must not move the count");
                assertTrue(registry.snapshot().contains(peer), "400 with a large body must not evict");
            }
        } finally {
            server.stop(0);
        }
    }

    /**
     * NET-12 — Hold a gossip thread per send on one peer: two sends queued for the same peer never
     * overlap on the wire (the second waits for the first), and the one that waited is still
     * delivered, not dropped.
     */
    @Test
    void twoSendsToOnePeerNeverOverlapAndBothArrive() throws Exception {
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        CountDownLatch overlapped = new CountDownLatch(1);
        CountDownLatch delivered = new CountDownLatch(2);
        // A multi-threaded server: the default executor would serialise the handlers itself and
        // hide an overlap the client side created.
        ExecutorService serverThreads = Executors.newFixedThreadPool(4);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverThreads);
        server.createContext("/", ex -> {
            int now = active.incrementAndGet();
            maxActive.accumulateAndGet(now, Math::max);
            if (now > 1) {
                overlapped.countDown();
            } else {
                // Give a concurrent second send the chance to show itself.
                try {
                    overlapped.await(300, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            active.decrementAndGet();
            ex.sendResponseHeaders(200, -1);
            ex.close();
            delivered.countDown();
        });
        server.start();
        try (PeerBroadcaster b = new PeerBroadcaster(() -> List.of(urlOf(server)), false)) {
            b.broadcastBlock(block(1));
            b.broadcastBlock(block(2));
            assertTrue(delivered.await(10, TimeUnit.SECONDS), "the send that waited is still delivered");
            assertEquals(1, maxActive.get(), "never two sends in flight to one peer");
        } finally {
            server.stop(0);
            serverThreads.shutdownNow();
        }
    }
}
