package rhizome.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import rhizome.core.blockchain.ChainEngine;
import rhizome.core.blockchain.HeaderSynchronizer;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.blockchain.TestNodeStores;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.MemPool;
import rhizome.core.state.InMemoryRootStore;
import rhizome.core.state.InMemorySmtNodeStore;
import rhizome.core.state.StateAccumulator;
import rhizome.crypto.PowAlgorithm;
import rhizome.net.BodyReadDeadline;
import rhizome.net.PeerExchange;
import rhizome.net.PeerRegistry;
import rhizome.net.PeerTokenPolicy;

/**
 * How the first sync round (review finding H2, step 1) is accounted by {@link SyncDriver}, with a
 * real, mining node behind the seeds: a round that was cut short by its budget before it could
 * try every seed says less about whether the seeds answer, so it counts toward opening the hold
 * only against a larger bound; the clock of a round starts after the first-round ranking, not
 * before; and only a configured seed lifts the hold, never a peer that was merely announced
 * (which is not even synced from while the hold lasts), nor a seed that pruned what the node needs.
 */
class SyncDriverInitialRoundTest {

    @TempDir
    Path tempDir;

    private static final NetworkParameters FAST = NetworkParameters.testnet().toBuilder()
        .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).minDifficulty(3).maxDifficulty(16).build();

    /** A finality window the honest chain can outgrow within a window of headers, without mining hundreds of blocks. */
    private static final NetworkParameters SHALLOW = FAST.toBuilder().maxReorgDepth(8).build();

    private static final int HONEST_HEIGHT = 30;

    /**
     * The round budget of the slow-seed test below. Its seeds answer {@code /headers} after
     * {@link #SLOW_HEADERS_MS}, which must exceed the budget: the first header chunk of a seed is always
     * read during the ranking pass, so one slow seed spends at least that delay before the round's clock
     * starts. Both are lower bounds (the delay is a sleep), so under load the seed still outlasts the
     * budget; a budget that was spent by ranking would leave no seed tried, and the test would fail.
     */
    private static final long ROUND_BUDGET_MS = 500L;
    private static final long SLOW_HEADERS_MS = 700L;

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private RhizomeNode honestNode() throws Exception {
        return honestNode(FAST, 20);
    }

    /** A mining node standing in for the honest network, already {@link #HONEST_HEIGHT} blocks tall. */
    private RhizomeNode honestNode(NetworkParameters params, int blockIntervalMs) throws Exception {
        NodeConfig config = NodeConfig.defaults(params, tempDir.resolve("honest").toString(), freePort())
            .withMiner(PublicAddress.random()).withBlockIntervalMs(blockIntervalMs).withAllowPrivatePeers(true);
        RhizomeNode node = new RhizomeNode(config);
        node.start();
        long deadline = System.currentTimeMillis() + 25_000;
        while (node.engine().height() < HONEST_HEIGHT && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(node.engine().height() >= HONEST_HEIGHT, "the honest node must reach its height");
        return node;
    }

    private static String urlOf(RhizomeNode node) {
        return "http://127.0.0.1:" + node.apiPort();
    }

    /** A fresh node at genesis whose peers are {@code seeds} (configured) and {@code announced}. */
    private static final class Victim {
        final ChainEngine engine;
        final PeerRegistry registry = new PeerRegistry("http://127.0.0.1:1", 8);
        final NodeService service;

        Victim(List<String> seeds, List<String> announced) {
            this(FAST, seeds, announced);
        }

        Victim(NetworkParameters params, List<String> seeds, List<String> announced) {
            // The honest node commits a state root in every header, so the victim must derive one too.
            engine = ChainEngine.boot(params, TestNodeStores.inMemory(), new LedgerSnapshot("test", 0, params.chainId()))
                .stateAccumulator(new StateAccumulator(new InMemorySmtNodeStore(), new InMemoryRootStore(),
                    params.maxReorgDepth()))
                .build();
            registry.addSeeds(seeds);
            announced.forEach(registry::add);
            // Built after the seeds are registered: the hold is armed from the configured peers.
            service = new NodeService(engine, new MemPool(params, null, engine, 1000),
                NodeSources.builder().peers(registry).build());
        }

        SyncDriver driver(long roundBudgetMs) {
            return new SyncDriver(engine, registry, service, false, new PeerExchange(),
                PeerTokenPolicy.none(), 10_000L, roundBudgetMs, new HeaderSynchronizer(engine));
        }

        /** A driver whose rounds advance at most {@code window} heights, so the honest node outgrows it. */
        SyncDriver driverWithWindow(long window) {
            return new SyncDriver(engine, registry, service, false, new PeerExchange(),
                PeerTokenPolicy.none(), 10_000L, 60_000L, new HeaderSynchronizer(engine, window));
        }

        SyncDriver driver() {
            return new SyncDriver(engine, registry, service, false, new PeerExchange(),
                PeerTokenPolicy.none(), 10_000L);
        }
    }

    /** Forwards every request to {@code upstream}, counting them and answering {@code /headers} late. */
    private static final class Proxy implements AutoCloseable {
        private final HttpServer server;
        final AtomicInteger requests = new AtomicInteger();

        Proxy(String upstream, long headersDelayMs) throws IOException {
            this(upstream, headersDelayMs, 0);
        }

        /** As above, additionally advertising {@code prunedBelow} on {@code /info} when it is positive. */
        Proxy(String upstream, long headersDelayMs, long prunedBelow) throws IOException {
            this(upstream, headersDelayMs, prunedBelow, false);
        }

        /**
         * As above; with {@code trickle} set the seed claims a million blocks more than it holds and
         * serves one header per range, so each round adopts a single block of the chain it relays.
         */
        Proxy(String upstream, long headersDelayMs, long prunedBelow, boolean trickle) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            HttpClient client = HttpClient.newHttpClient();
            server.createContext("/", exchange -> {
                requests.incrementAndGet();
                try {
                    if (headersDelayMs > 0 && "/headers".equals(exchange.getRequestURI().getPath())) {
                        Thread.sleep(headersDelayMs);
                    }
                    String target = exchange.getRequestURI().toString();
                    if (trickle && "/headers".equals(exchange.getRequestURI().getPath())) {
                        String start = exchange.getRequestURI().getQuery().replaceAll(".*start=(\\d+).*", "$1");
                        target = "/headers?start=" + start + "&end=" + start;
                    }
                    HttpResponse<byte[]> reply = client.send(
                        HttpRequest.newBuilder(URI.create(upstream + target)).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                    byte[] body = reply.body();
                    if (prunedBelow > 0 && "/info".equals(exchange.getRequestURI().getPath())) {
                        body = new JSONObject(new String(body, StandardCharsets.UTF_8))
                            .put("prunedBelow", prunedBelow).toString().getBytes(StandardCharsets.UTF_8);
                    }
                    if (trickle && "/block_count".equals(exchange.getRequestURI().getPath())) {
                        long held = Long.parseLong(new String(body, StandardCharsets.UTF_8).trim());
                        body = String.valueOf(held + 1_000_000).getBytes(StandardCharsets.UTF_8);
                    }
                    exchange.sendResponseHeaders(reply.statusCode(), body.length);
                    exchange.getResponseBody().write(body);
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

    /**
     * A round whose budget is spent before any seed is tried reached nobody because it never
     * looked, not because nobody answered: it counts for less than a round that tried every seed,
     * so the hold survives {@link InitialSyncGate#MAX_UNREACHABLE_ROUNDS} of them, and the first
     * round that is allowed to run syncs and lifts it. The spent budget also stops the ranking
     * pass, so not one request leaves the node.
     */
    @Test
    void roundsCutByTheirBudgetBeforeAnySeedWasTriedDoNotOpenTheHoldAtTheUnreachableBound() throws Exception {
        try (RhizomeNode honest = honestNode();
             Proxy first = new Proxy(urlOf(honest), 0);
             Proxy second = new Proxy(urlOf(honest), 0)) {
            Victim victim = new Victim(List.of(first.url(), second.url()), List.of());
            SyncDriver starved = victim.driver(0);

            for (int round = 0; round <= InitialSyncGate.MAX_UNREACHABLE_ROUNDS; round++) {
                starved.syncRound();
            }

            assertFalse(victim.service.initialSyncComplete(),
                "rounds that never tried a seed opened the hold at the bound of rounds that tried them all");
            assertEquals(0, first.requests.get() + second.requests.get(),
                "a spent budget must stop the ranking pass too");
            assertEquals(1, victim.engine.height());

            victim.driver().syncRound();

            assertTrue(victim.engine.height() >= HONEST_HEIGHT, "the next round must still sync");
            assertTrue(victim.service.initialSyncComplete());
        }
    }

    /**
     * Two seeds that answer {@code /headers} slowly: the ranking pass alone outlasts the round
     * budget. The budget is for the sync itself, so the first seed is still synced and the hold
     * lifted — charging the ranking to it left every seed untried and a reachable network looking
     * dead.
     */
    @Test
    void theRankingPassIsNotChargedToTheRoundBudget() throws Exception {
        try (RhizomeNode honest = honestNode();
             Proxy first = new Proxy(urlOf(honest), SLOW_HEADERS_MS);
             Proxy second = new Proxy(urlOf(honest), SLOW_HEADERS_MS)) {
            // The honest chain stands still. A live producer outgrows a slow /headers answer, and a round
            // that ends more than the finality window behind its seed is catching up: it does not lift the hold.
            honest.runtime().producer().stop();
            Victim victim = new Victim(List.of(first.url(), second.url()), List.of());

            victim.driver(ROUND_BUDGET_MS).syncRound();

            assertTrue(victim.engine.height() >= HONEST_HEIGHT,
                "the ranking ate the round budget: no seed was synced");
            assertTrue(victim.service.initialSyncComplete());
        }
    }

    /**
     * While the hold is closed and seeds are configured, only seeds are synced from: an announced
     * peer (through {@code /add_peer} or PEX) that replies promptly while the operator's seeds are
     * silent would otherwise decide the node's first chain, and a hostile one serving a cheap chain
     * of {@code maxReorgDepth + 1} blocks would capture it before the honest seed answers. The
     * silent seeds open the hold at the bound, and the announced peer is synced from after it.
     */
    @Test
    void anAnnouncedPeerIsNeitherSyncedFromNorCountedWhileEverySeedIsSilent() throws Exception {
        try (RhizomeNode honest = honestNode()) {
            Victim victim = new Victim(List.of("http://127.0.0.1:" + freePort()), List.of(urlOf(honest)));
            SyncDriver driver = victim.driver();

            for (int round = 1; round < InitialSyncGate.MAX_UNREACHABLE_ROUNDS; round++) {
                driver.syncRound();
                assertEquals(1, victim.engine.height(), "an announced peer was synced from during the hold");
                assertFalse(victim.service.initialSyncComplete(), "an announced peer must not lift the hold");
            }
            driver.syncRound();

            assertTrue(victim.service.initialSyncComplete(), "the silent seeds open the hold at the bound");
            driver.syncRound();
            assertTrue(victim.engine.height() >= HONEST_HEIGHT, "after the hold the announced peer is a source");
        }
    }

    /**
     * A seed that proves a heavier chain but has pruned the bodies the node needs gave it nothing
     * to be synced against: it counts as an unreachable seed, so the hold waits for another source
     * and opens only at the bound, never at once.
     */
    @Test
    void aSeedThatPrunedTheBodiesTheNodeNeedsDoesNotLiftTheHold() throws Exception {
        try (RhizomeNode honest = honestNode();
             Proxy pruned = new Proxy(urlOf(honest), 0, 1_000_000)) {
            Victim victim = new Victim(List.of(pruned.url()), List.of());
            SyncDriver driver = victim.driver();

            for (int round = 1; round < InitialSyncGate.MAX_UNREACHABLE_ROUNDS; round++) {
                driver.syncRound();
                assertFalse(victim.service.initialSyncComplete(),
                    "a pruned seed lifted the hold in round " + round);
            }
            driver.syncRound();

            assertTrue(victim.service.initialSyncComplete(), "the bound still opens the hold");
            assertEquals(1, victim.engine.height(), "nothing was synced from the pruned seed");
        }
    }

    /**
     * A seed list that always eats the round budget before every seed is tried (a tarpit) cannot
     * mute the node for ever either: rounds cut short count toward opening the hold, against a
     * larger bound than rounds that tried every seed.
     */
    @Test
    void roundsCutByTheirBudgetOpenTheHoldAtALargerBound() throws Exception {
        try (RhizomeNode honest = honestNode();
             Proxy first = new Proxy(urlOf(honest), 0);
             Proxy second = new Proxy(urlOf(honest), 0)) {
            Victim victim = new Victim(List.of(first.url(), second.url()), List.of());
            SyncDriver starved = victim.driver(0);

            for (int round = 1; round < InitialSyncGate.MAX_CUT_ROUNDS; round++) {
                starved.syncRound();
                assertFalse(victim.service.initialSyncComplete(), "open after only " + round + " cut round(s)");
            }
            starved.syncRound();

            assertTrue(victim.service.initialSyncComplete(), "a tarpit must not hold the node for ever");
            assertEquals(1, victim.engine.height());
        }
    }

    /**
     * A seed taller than one round's header window: round 1 adopts a truncated window and leaves
     * the node tens of blocks short of the seed. That round must not lift the hold (the attacker
     * would push {@code maxReorgDepth + 1} blocks on the honest block where the window ended, and
     * every later round would fork past finality); only a round that leaves the node within the
     * finality window of the seed's tip does. The rounds that moved the node count against no
     * bound, so a long catch-up is never mistaken for a silent network.
     */
    @Test
    void aSeedTallerThanTheHeaderWindowLiftsTheHoldOnlyOnceTheNodeHasCaughtUp() throws Exception {
        long window = 10;
        try (RhizomeNode honest = honestNode(SHALLOW, 100)) {
            Victim victim = new Victim(SHALLOW, List.of(urlOf(honest)), List.of());
            SyncDriver driver = victim.driverWithWindow(window);

            driver.syncRound();

            assertEquals(1 + window, victim.engine.height(), "round 1 must adopt exactly one window");
            assertFalse(victim.service.initialSyncComplete(),
                "a truncated window lifted the hold with the node " + (honest.engine().height() - victim.engine.height())
                    + " blocks behind the seed");
            driver.syncRound();
            assertEquals(1 + 2 * window, victim.engine.height());
            assertFalse(victim.service.initialSyncComplete(), "round 2 left the node outside the seed's finality window");

            long seedHeightBeforeLastRound = 0;
            for (int round = 3; round <= 100 && !victim.service.initialSyncComplete(); round++) {
                seedHeightBeforeLastRound = honest.engine().height();
                driver.syncRound();
            }

            assertTrue(victim.service.initialSyncComplete(), "the hold must lift once the node has caught up");
            assertTrue(victim.engine.height() + SHALLOW.maxReorgDepth() >= seedHeightBeforeLastRound,
                "the hold lifted with the node short of the seed: " + victim.engine.height()
                    + " against " + seedHeightBeforeLastRound);
        }
    }

    /**
     * A seed that claims a height far above the node and serves one block per round, while the chain
     * it relays grows faster than that, held the node for ever: every round moved it, and the claimed
     * height left it outside the finality window. Catching up is now read from what a round proves,
     * a filled header window, so the trickle opens the hold within the round limit.
     */
    @Test
    void aSeedThatClaimsAHeightAndTricklesBlocksCannotHoldTheNodePastTheRoundLimit() throws Exception {
        try (RhizomeNode honest = honestNode();
             Proxy seed = new Proxy(urlOf(honest), 0, 0, true)) {
            Victim victim = new Victim(List.of(seed.url()), List.of());
            SyncDriver driver = victim.driver();

            for (int round = 0; round < InitialSyncGate.MAX_UNREACHABLE_ROUNDS
                    && !victim.service.initialSyncComplete(); round++) {
                driver.syncRound();
            }

            assertTrue(victim.service.initialSyncComplete(), "a trickling seed with a claimed height kept the hold");
            assertTrue(victim.engine.height() > 1, "the seed must have been synced from");
        }
    }

    /**
     * A seed refused by OUR saturated transport was never contacted: it is neither a confirmation,
     * a success nor a seed reached, and it leaves the round a cut one, so the hold survives
     * {@link InitialSyncGate#MAX_UNREACHABLE_ROUNDS} such rounds and opens only at the larger bound
     * of rounds that could not try the seeds.
     */
    @Test
    void aSeedDeferredByOurSaturatedTransportDoesNotLiftTheHoldUntilTheCutRoundBound() throws Exception {
        CountDownLatch occupied = new CountDownLatch(16);
        CountDownLatch release = new CountDownLatch(1);
        List<Thread> hogs = new ArrayList<>();
        try (RhizomeNode honest = honestNode();
             Proxy seed = new Proxy(urlOf(honest), 0)) {
            Victim victim = new Victim(List.of(seed.url()), List.of());
            SyncDriver driver = victim.driver();
            for (int i = 0; i < 16; i++) { // the shared body-read pool has 16 workers: occupy them all
                Thread hog = new Thread(() -> {
                    try {
                        BodyReadDeadline.call(Duration.ofSeconds(30), new AtomicReference<>(), () -> {
                            occupied.countDown();
                            release.await();
                            return null;
                        });
                    } catch (IOException | InterruptedException ignored) {
                        // torn down by the test
                    }
                });
                hog.setDaemon(true);
                hog.start();
                hogs.add(hog);
            }
            try {
                assertTrue(occupied.await(10, TimeUnit.SECONDS), "all workers occupied");

                for (int round = 1; round < InitialSyncGate.MAX_CUT_ROUNDS; round++) {
                    driver.syncRound();
                    assertFalse(victim.service.initialSyncComplete(),
                        "a deferred seed counted as reached or unreachable in round " + round);
                }
                driver.syncRound();

                assertTrue(victim.service.initialSyncComplete(), "the cut-round bound still opens the hold");
                assertEquals(0, seed.requests.get(), "a deferred seed must never have been contacted");
                assertEquals(1, victim.engine.height());
            } finally {
                release.countDown();
                for (Thread hog : hogs) {
                    hog.join(5_000);
                }
            }
        }
    }
}
