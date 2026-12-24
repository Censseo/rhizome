package rhizome.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import rhizome.core.blockchain.ChainEngine;
import rhizome.core.blockchain.ChainEngineTestAccess;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.blockchain.TestNodeStores;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.MemPool;
import rhizome.core.state.InMemoryRootStore;
import rhizome.core.state.InMemorySmtNodeStore;
import rhizome.core.state.StateAccumulator;
import rhizome.crypto.PowAlgorithm;
import rhizome.net.PeerBanList;
import rhizome.net.PeerDnsFixture;
import rhizome.net.PeerExchange;
import rhizome.net.PeerRegistry;
import rhizome.net.PeerTokenPolicy;

/**
 * NET-12 wiring: the pull-sync loop must feed transport failures into the registry's shared
 * consecutive-failure counter, so a peer that never answers sync is evicted after three rounds
 * instead of costing a round slot forever. {@code PeerFailureCounterTest} proves the counter; this
 * proves {@code SyncDriver} reports to it.
 *
 * <p>REORG-10 is the same wiring read the other way round: a node whose OWN engine is degraded must
 * charge its peers nothing — no ban score, no failure count, no request — however honest they are.
 */
class SyncDriverFailureEvictionTest {

    @TempDir
    Path tempDir;

    private static final NetworkParameters FAST = NetworkParameters.testnet().toBuilder()
        .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).minDifficulty(3).maxDifficulty(16).build();

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Test
    void aPeerThatNeverAnswersSyncIsEvictedAfterThreeFailedRounds() throws Exception {
        int deadPort = freePort(); // nothing listens: connection refused
        String peer = "http://127.0.0.1:" + deadPort;
        NodeConfig config = NodeConfig.defaults(FAST, tempDir.resolve("n").toString(), freePort())
            .withAllowPrivatePeers(true);
        try (RhizomeNode node = new RhizomeNode(config)) {
            node.start();
            node.service().addPeer(peer); // admission runs off-loop
            long deadline = System.currentTimeMillis() + 10_000;
            while (!node.knownPeers().contains(peer) && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(node.knownPeers().contains(peer), "peer admitted");

            node.syncRound();
            node.syncRound();
            assertTrue(node.knownPeers().contains(peer), "two consecutive failures do not evict");

            node.syncRound();
            assertFalse(node.knownPeers().contains(peer), "the third consecutive failure evicts the peer");
        }
    }

    /** NET-12 — a sync round the peer answers clears its count: failures must be CONSECUTIVE to evict. */
    @Test
    void aSuccessfulSyncRoundResetsTheFailureCount() throws Exception {
        int peerPort = freePort();
        String peer = "http://127.0.0.1:" + peerPort;
        NodeConfig config = NodeConfig.defaults(FAST, tempDir.resolve("a").toString(), freePort())
            .withAllowPrivatePeers(true).toBuilder().syncPeriodMs(600_000L).build();
        try (RhizomeNode node = new RhizomeNode(config)) {
            node.start();
            node.service().addPeer(peer);
            long deadline = System.currentTimeMillis() + 10_000;
            while (!node.knownPeers().contains(peer) && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(node.knownPeers().contains(peer), "peer admitted");

            node.syncRound();
            node.syncRound(); // two failures while the peer is down
            NodeConfig peerConfig = NodeConfig.defaults(FAST, tempDir.resolve("b").toString(), peerPort)
                .withAllowPrivatePeers(true).toBuilder().syncPeriodMs(600_000L).build();
            try (RhizomeNode up = new RhizomeNode(peerConfig)) {
                up.start();
                node.syncRound(); // answered: the count resets
            }
            node.syncRound();
            node.syncRound(); // two more failures: four in all, but only two consecutive
            assertTrue(node.knownPeers().contains(peer), "a success in between keeps the peer");
        }
    }

    /** An honest mining node: the peer a degraded victim would otherwise strike, already at {@link #HONEST_HEIGHT}. */
    private RhizomeNode honestNode() throws Exception {
        NodeConfig config = NodeConfig.defaults(FAST, tempDir.resolve("honest").toString(), freePort())
            .withMiner(PublicAddress.random()).withBlockIntervalMs(20).withAllowPrivatePeers(true);
        RhizomeNode node = new RhizomeNode(config);
        node.start();
        long deadline = System.currentTimeMillis() + 25_000;
        while (node.engine().height() < HONEST_HEIGHT && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(node.engine().height() >= HONEST_HEIGHT, "the honest node must reach its height");
        return node;
    }

    private static final int HONEST_HEIGHT = 5;

    /** Forwards every request to {@code upstream}, counting them: what a round asks of a peer. */
    private static final class CountingProxy implements AutoCloseable {
        private final HttpServer server;
        final AtomicInteger requests = new AtomicInteger();

        CountingProxy(String upstream) throws IOException {
            this(upstream, false);
        }

        /** As above, answering every {@code /sync} with an empty window when {@code emptyBodies} is set. */
        CountingProxy(String upstream, boolean emptyBodies) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            HttpClient client = HttpClient.newHttpClient();
            server.createContext("/", exchange -> {
                requests.incrementAndGet();
                try {
                    if (emptyBodies && "/sync".equals(exchange.getRequestURI().getPath())) {
                        exchange.sendResponseHeaders(200, -1);
                        return;
                    }
                    HttpResponse<byte[]> reply = client.send(
                        HttpRequest.newBuilder(URI.create(upstream + exchange.getRequestURI())).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                    exchange.sendResponseHeaders(reply.statusCode(), reply.body().length);
                    exchange.getResponseBody().write(reply.body());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    exchange.close();
                }
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    /** A fresh node at genesis, with a real ban list, whose one peer is {@code peerUrl} (announced, not a seed). */
    private static final class Victim {
        final ChainEngine engine;
        final PeerRegistry registry = new PeerRegistry("http://127.0.0.1:1", 8,
            new PeerBanList(SyncDriver.BAN_THRESHOLD, 60 * 60 * 1000L, 4096));
        final SyncDriver driver;

        Victim(String peerUrl) {
            // The honest node commits a state root in every header, so the victim must derive one too.
            engine = ChainEngine.boot(FAST, TestNodeStores.inMemory(), new LedgerSnapshot("test", 0, FAST.chainId()))
                .stateAccumulator(new StateAccumulator(new InMemorySmtNodeStore(), new InMemoryRootStore(),
                    FAST.maxReorgDepth()))
                .build();
            registry.add(peerUrl);
            NodeService service = new NodeService(engine, new MemPool(FAST, null, engine, 1000),
                NodeSources.builder().peers(registry).build());
            driver = new SyncDriver(engine, registry, service, false, new PeerExchange(),
                PeerTokenPolicy.none(), 10_000L);
        }
    }

    /**
     * REORG-10 — a degraded engine refuses every block with {@code NODE_DEGRADED}, which used to read
     * as an invalid chain: three rounds banned an honest peer for the node's own fault. The round is
     * now skipped outright, so the peer is not even asked, and nothing about it moves: not its ban
     * score, not its consecutive-failure count, not its confirmation. The count and the score are
     * read through their effect, since neither is exposed: with two failures on record, one more must
     * still evict (a round that answered would have cleared them), and a 66-point strike must still
     * stay under the 100-point threshold (it would not after one 34-point strike per round).
     */
    @Test
    void aDegradedNodeSyncingAnHonestPeerLeavesItsScoreFailuresAndBanStateUntouched() throws Exception {
        try (RhizomeNode honest = honestNode();
             CountingProxy peer = new CountingProxy("http://127.0.0.1:" + honest.apiPort())) {
            Victim victim = new Victim(peer.url());
            assertFalse(victim.registry.recordFailure(peer.url()));
            assertFalse(victim.registry.recordFailure(peer.url()));
            ChainEngineTestAccess.markDegraded(victim.engine, "peripheral revert failed", true);

            for (int round = 0; round < 4; round++) {
                victim.driver.syncRound();
            }

            assertEquals(0, peer.requests.get(), "a degraded node must not fetch from anyone");
            assertEquals(1, victim.engine.height(), "genesis only: nothing was applied");
            assertTrue(victim.registry.snapshot().contains(peer.url()), "the honest peer was dropped");
            assertFalse(victim.registry.isBanned(peer.url(), "127.0.0.1"),
                "the honest peer was banned for our own state");
            assertFalse(victim.registry.isConfirmed(peer.url()), "a skipped round has not talked to the peer");
            assertFalse(victim.registry.penalize(peer.url(), 66, "127.0.0.1"),
                "the peer already carries score from a degraded node's rounds");
            assertTrue(victim.registry.recordFailure(peer.url()),
                "the third consecutive failure must still evict: a degraded round reset the count");
        }
    }

    /** REORG-10 — the skip lasts only as long as the barrier: a node that is whole again syncs the next round. */
    @Test
    void aNodeWhoseBarrierLiftsSyncsFromThePeerAgain() throws Exception {
        try (RhizomeNode honest = honestNode();
             CountingProxy peer = new CountingProxy("http://127.0.0.1:" + honest.apiPort())) {
            Victim victim = new Victim(peer.url());
            ChainEngineTestAccess.markDegraded(victim.engine, "failed to restore local branch", false);

            victim.driver.syncRound();
            assertEquals(0, peer.requests.get());

            ChainEngineTestAccess.clearDegraded(victim.engine);
            victim.driver.syncRound();

            assertTrue(victim.engine.height() >= HONEST_HEIGHT, "the healed node must catch up");
            assertTrue(peer.requests.get() > 0);
            assertTrue(victim.registry.isConfirmed(peer.url()));
        }
    }

    /**
     * An empty body window under headers that proved the work is what an honest peer whose chain
     * shrank since its headers were read serves (its {@code /sync} stops at its tip), so it fails the
     * exchange as a transport fault: no ban score, however often it recurs, and a peer that keeps
     * doing it is evicted by the consecutive-failure count instead.
     */
    @Test
    void aPeerServingEmptyBodyWindowsIsEvictedByTheFailureCountNeverBanned() throws Exception {
        try (RhizomeNode honest = honestNode();
             CountingProxy peer = new CountingProxy("http://127.0.0.1:" + honest.apiPort(), true)) {
            Victim victim = new Victim(peer.url());

            victim.driver.syncRound();
            victim.driver.syncRound();
            assertTrue(victim.registry.snapshot().contains(peer.url()), "two failed rounds do not evict");
            victim.driver.syncRound();

            assertFalse(victim.registry.snapshot().contains(peer.url()), "the third consecutive failure evicts");
            assertFalse(victim.registry.isBanned(peer.url(), "127.0.0.1"), "an empty window earned ban score");
            assertEquals(1, victim.engine.height(), "nothing of an empty window was applied");
        }
    }

    /** The peer name the DNS-flip tests resolve, then move between two loopback aliases. */
    private static final String FLIP_HOST = "flip-peer.test";
    private static final String LOOPBACK_A = "127.0.0.1";
    private static final String LOOPBACK_B = "127.0.0.2";
    private static final String LOOPBACK_C = "127.0.0.3";

    /**
     * NET-19 -- a penalty after a name flip MID-exchange books against the address the exchange pinned.
     * The name is admitted at 127.0.0.1 (A), flips to 127.0.0.2 (B) before the exchanges, and flips
     * again to 127.0.0.3 (C) while the third round is in flight. The round dials and strikes B, so the
     * third strike must ban B: not A (the admission-time address) and not C (a fresh resolution of the
     * name). Regression guard for the sync path: it fails both when the penalty re-resolves the name
     * (the pin argument dropped, which bans C) and when it keys on the admission-time address (which
     * bans A). The spec-named red proof of the registry is PeerFailureCounterTest.
     */
    @Test
    void aPenaltyAfterANameFlipMidExchangeBansTheAddressTheConnectionWasMadeTo() throws Exception {
        PeerDnsFixture.reset();
        try (JunkPeer peer = new JunkPeer()) {
            String url = peer.url(FLIP_HOST);
            PeerDnsFixture.resolveTo(FLIP_HOST, InetAddress.getByName(LOOPBACK_A));
            Victim victim = new Victim(url);
            victim.registry.markConfirmed(url);
            PeerDnsFixture.resolveTo(FLIP_HOST, InetAddress.getByName(LOOPBACK_B));

            victim.driver.syncRound();
            victim.driver.syncRound();
            peer.flipNameOnNextRequest(FLIP_HOST, InetAddress.getByName(LOOPBACK_C));
            victim.driver.syncRound();

            // Probed by address literal: a ban is also mirrored onto the peer's NAME (audit L1), which
            // would read as banned at every address, so each address's own endpoint is checked.
            assertTrue(victim.registry.isBanned(peer.endpoint(LOOPBACK_B), LOOPBACK_B),
                "the address the connection was made to is banned");
            assertFalse(victim.registry.isBanned(peer.endpoint(LOOPBACK_A), LOOPBACK_A),
                "the admission-time address is not");
            assertFalse(victim.registry.isBanned(peer.endpoint(LOOPBACK_C), LOOPBACK_C),
                "the address the name flipped to mid-exchange is not");
        } finally {
            PeerDnsFixture.reset();
        }
    }

    /**
     * NET-19 -- an honest-address guard: the name is admitted at 127.0.0.1 and flips to 127.0.0.2 before
     * any exchange, the peer there misbehaves three times, and the ban must land on 127.0.0.2 alone.
     * The admission-time address that a flip leaves behind must never carry the offence.
     */
    @Test
    void aNameFlippedBeforeTheExchangeBansOnlyTheAddressItIsDialledAt() throws Exception {
        PeerDnsFixture.reset();
        try (JunkPeer peer = new JunkPeer()) {
            String url = peer.url(FLIP_HOST);
            PeerDnsFixture.resolveTo(FLIP_HOST, InetAddress.getByName(LOOPBACK_A));
            Victim victim = new Victim(url);
            victim.registry.markConfirmed(url);
            PeerDnsFixture.resolveTo(FLIP_HOST, InetAddress.getByName(LOOPBACK_B));

            for (int round = 0; round < 3; round++) {
                victim.driver.syncRound();
            }

            assertTrue(victim.registry.isBanned(peer.endpoint(LOOPBACK_B), LOOPBACK_B), "the offending address is banned");
            assertFalse(victim.registry.isBanned(peer.endpoint(LOOPBACK_A), LOOPBACK_A),
                "the admission-time address is not");
        } finally {
            PeerDnsFixture.reset();
        }
    }

    /**
     * A peer that answers every request with a body that is not protocol data, bound to the wildcard
     * address so the same port answers on every loopback alias. A name flip can be armed to fire on the
     * next request, which is how a DNS change lands between an exchange's pin and its penalty.
     */
    private static final class JunkPeer implements AutoCloseable {
        private final HttpServer server;
        private final AtomicBoolean flipOnNext = new AtomicBoolean();
        private volatile String flipHost;
        private volatile InetAddress flipTo;

        JunkPeer() throws IOException {
            server = HttpServer.create(new InetSocketAddress(0), 0);
            server.createContext("/", exchange -> {
                try {
                    if (flipOnNext.compareAndSet(true, false)) {
                        PeerDnsFixture.resolveTo(flipHost, flipTo);
                    }
                    byte[] junk = "not protocol data".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, junk.length);
                    exchange.getResponseBody().write(junk);
                } finally {
                    exchange.close();
                }
            });
            server.start();
        }

        String url(String host) {
            return "http://" + host + ":" + server.getAddress().getPort();
        }

        /** The endpoint a connection to {@code ip} on this port is keyed on, as a literal-host URL. */
        String endpoint(String ip) {
            return "http://" + ip + ":" + server.getAddress().getPort();
        }

        void flipNameOnNextRequest(String host, InetAddress to) {
            flipHost = host;
            flipTo = to;
            flipOnNext.set(true);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
