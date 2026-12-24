package rhizome.node;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import rhizome.core.blockchain.BlockProducer;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.crypto.PowAlgorithm;
import rhizome.core.ledger.PublicAddress;

/**
 * Peer exchange: nodes that share a single seed discover each other and form a
 * full mesh, then a block mined by one reaches a node it only learned about
 * through discovery.
 */
class PeerDiscoveryTest {

    @TempDir
    Path tempDir;

    // Instant-mining profile. maxDifficulty is capped low so mining stays feasible even after
    // the retarget: with a 50 ms cadence far under the 90 s target, difficulty legitimately
    // rises (the genesis-timestamp fix, audit L2, no longer masks that), and an uncapped
    // testnet ceiling would let it climb until the miner starves the node's I/O.
    private static final NetworkParameters FAST = NetworkParameters.testnet().toBuilder()
        .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).minDifficulty(3).maxDifficulty(16).build();

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    /** A node with the SSRF filter at its secure default (no allowPrivatePeers opt-in). */
    private RhizomeNode nodeStrict(String name, int port, List<String> seeds) {
        return new RhizomeNode(NodeConfig.defaults(FAST, tempDir.resolve(name).toString(), port)
            .withPeers(seeds).withAdvertisedUrl("http://localhost:" + port));
    }

    @Test
    void loopbackPeersAreNotDiscoveredByDefault() throws Exception {
        // Secure-by-default (audit F4): without the allowPrivatePeers opt-in the SSRF host filter is
        // on, so the loopback PEX mesh that nodesDiscoverEachOtherFromOneSeed forms WITH the opt-in
        // does not form here. Before the fix (filter derived from a loopback selfUrl → off), A would
        // have learned B; now it must not.
        int portA = freePort();
        int portB = freePort();
        String urlA = "http://localhost:" + portA;
        String urlB = "http://localhost:" + portB;
        try (RhizomeNode a = nodeStrict("as", portA, List.of());
             RhizomeNode b = nodeStrict("bs", portB, List.of(urlA))) {
            a.start();
            b.start();
            for (int i = 0; i < 3; i++) {
                b.discoverRound();
                a.discoverRound();
            }
            assertFalse(a.knownPeers().contains(urlB), "A must not learn B's loopback URL by default");
        }
    }

    private NodeConfig config(String name, int port, List<String> seeds, boolean miner) {
        NodeConfig config = NodeConfig.defaults(FAST, tempDir.resolve(name).toString(), port)
            .withPeers(seeds)
            .withAdvertisedUrl("http://localhost:" + port)
            .withAllowPrivatePeers(true); // local dev: PEX-discover peers over loopback (audit F4)
        if (miner) {
            config = config.withMiner(PublicAddress.random()).withBlockIntervalMs(50);
        }
        return config;
    }

    private RhizomeNode node(String name, int port, List<String> seeds, boolean miner) {
        return new RhizomeNode(config(name, port, seeds, miner));
    }

    /** The peers one node must know, and what to fail with when it does not know them. */
    private record Expect(RhizomeNode node, List<String> urls, String message) {}

    private static boolean allKnown(Expect... expected) {
        for (Expect e : expected) {
            if (!e.node().knownPeers().containsAll(e.urls())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Runs PEX rounds on every node until each one knows the peers it must, or fails at the deadline.
     * The rounds repeat the way periodic discovery repeats them in production: the admission queue
     * coalesces duplicate hosts (every node here is on localhost), so an announce that arrives while
     * another admission for that host is in flight is dropped (see PeerAdmissionQueue), and the next
     * round delivers it. A fixed number of rounds would turn that drop into a failure.
     */
    private static void awaitMesh(Expect... expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!allKnown(expected) && System.currentTimeMillis() < deadline) {
            for (Expect e : expected) {
                e.node().discoverRound();
            }
            Thread.sleep(100);
        }
        for (Expect e : expected) {
            assertTrue(e.node().knownPeers().containsAll(e.urls()), e.message());
        }
    }

    @Test
    void nodesDiscoverEachOtherFromOneSeed() throws Exception {
        int portA = freePort();
        int portB = freePort();
        int portC = freePort();
        String urlA = "http://localhost:" + portA;
        String urlB = "http://localhost:" + portB;
        String urlC = "http://localhost:" + portC;

        // A is the miner seed; B and C only know A. C's sync period is long, so the first sync round
        // of C is the one this test drives by hand below. Until that round C is held: it answers every
        // block A pushes with IS_SYNCING (InitialSyncGate), so only gossip after it can grow C past it.
        NodeConfig configC = config("c", portC, List.of(urlA), false).toBuilder().syncPeriodMs(600_000L).build();

        try (RhizomeNode a = node("a", portA, List.of(), true);
             RhizomeNode b = node("b", portB, List.of(urlA), false);
             RhizomeNode c = new RhizomeNode(configC)) {
            a.start();
            b.start();
            c.start();

            // Admission is off-loop and probes the candidate's /info first (chain identity), so the
            // table fills after a PEX round returns: the rounds run until the mesh has formed.
            awaitMesh(new Expect(a, List.of(urlB, urlC), "A should learn B and C"),
                new Expect(b, List.of(urlA, urlC), "B should learn A and C"),
                new Expect(c, List.of(urlA, urlB), "C should learn A and B"));

            // C's first sync round opens its gate. A is stopped for it, so A mines no block that C would
            // have to refuse: C ends the round exactly level with A.
            BlockProducer producer = a.runtime().producer();
            producer.stop();
            c.syncRound();
            assertTrue(c.service().initialSyncComplete(), "C's first sync round must open its gate");
            long synced = c.engine().height();
            assertEquals(a.engine().height(), synced,
                "C's first sync round should bring it level with A, which is stopped at " + a.engine().height()
                    + " (one round covers up to HeaderSynchronizer.MAX_HEADER_WINDOW heights)");

            // A knows C (learned above), so each block A mines from here on is pushed to C, which now
            // takes it. No further sync round runs, so only gossip can move C past the synced height.
            producer.start();
            long deadline = System.currentTimeMillis() + 25_000;
            while (c.engine().height() <= synced && System.currentTimeMillis() < deadline) {
                Thread.sleep(30);
            }
            assertTrue(c.engine().height() > synced, "a block A mines after C's sync should reach C by gossip");
        }
    }
}
