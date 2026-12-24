package rhizome.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.ledger.PublicAddress;
import rhizome.crypto.PowAlgorithm;
import rhizome.net.PeerId;

/**
 * A peer whose branch forks below the finality window is refused without a ban score (E2E-19), and the
 * refusal used to be a debug line: during a split, the operator of a node on the losing side saw
 * nothing in the journal. The first refusal of a peer is now a warning that names the runbook; the
 * repeats of the same peer within the hour stay at debug level, so a split does not flood the journal.
 */
class SyncDriverReorgHorizonWarningTest {

    @TempDir
    Path tempDir;

    private static final NetworkParameters SHALLOW = NetworkParameters.testnet().toBuilder()
        .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).minDifficulty(3).maxDifficulty(16)
        .maxReorgDepth(8).build();

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static void awaitHeight(RhizomeNode node, long target, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (node.engine().height() < target && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
    }

    /**
     * E2E-19 — Both chains are mined first and then stop, A ahead of B by less than twice its work (past
     * that, B marks itself degraded and stops syncing), so that each of three rounds of B meets A's branch
     * past finality. A is an announced peer, not a seed: a seed is exempt from every ban score, so only an
     * announced peer shows that the refusal earns none (three strikes of an invalid chain would ban it).
     */
    @Test
    void aPeerPastTheFinalityWindowIsAWarningNamingTheRunbookOnceAnHour() throws Exception {
        NodeConfig mineA = NodeConfig.defaults(SHALLOW, tempDir.resolve("a").toString(), freePort())
            .withAllowPrivatePeers(true).withMiner(PublicAddress.random()).withBlockIntervalMs(30);
        try (RhizomeNode soloA = new RhizomeNode(mineA)) {
            soloA.start();
            awaitHeight(soloA, 16, 30_000);
        }
        NodeConfig mineB = NodeConfig.defaults(SHALLOW, tempDir.resolve("b").toString(), freePort())
            .withAllowPrivatePeers(true).withMiner(PublicAddress.random()).withBlockIntervalMs(30);
        try (RhizomeNode soloB = new RhizomeNode(mineB)) {
            soloB.start();
            awaitHeight(soloB, 12, 30_000);
            assertTrue(soloB.engine().height() - 1 > SHALLOW.maxReorgDepth(), "the fork must be past finality");
        }
        int portA = freePort();
        NodeConfig serveA = NodeConfig.defaults(SHALLOW, tempDir.resolve("a").toString(), portA)
            .withAllowPrivatePeers(true);
        try (RhizomeNode nodeA = new RhizomeNode(serveA)) {
            nodeA.start();
            String peerA = "http://localhost:" + portA;

            var console = new ByteArrayOutputStream();
            PrintStream original = System.out;
            System.setOut(new PrintStream(console, true, StandardCharsets.UTF_8)); // the console appender writes here
            NodeConfig serveB = NodeConfig.defaults(SHALLOW, tempDir.resolve("b").toString(), freePort())
                .withAllowPrivatePeers(true);
            boolean banned;
            boolean kept;
            try (RhizomeNode nodeB = new RhizomeNode(serveB)) {
                nodeB.start();
                assertTrue(nodeA.engine().totalWork().compareTo(nodeB.engine().totalWork()) >= 0,
                    "A claims at least B's work, so B's rounds reach the fork choice");
                nodeB.service().addPeer(peerA); // the /add_peer path: admission runs off-loop
                long admitted = System.currentTimeMillis() + 10_000;
                while (!nodeB.knownPeers().contains(peerA) && System.currentTimeMillis() < admitted) {
                    Thread.sleep(20);
                }
                nodeB.syncRound();
                nodeB.syncRound();
                nodeB.syncRound();
                long deadline = System.currentTimeMillis() + 10_000;
                while (!console.toString(StandardCharsets.UTF_8).contains("RB-01")
                    && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20); // the appender is asynchronous
                }
                Thread.sleep(200);
                assertTrue(nodeB.engine().degradedState() == null, "B is not degraded, so every round synced");
                banned = nodeB.banList().isBanned(PeerId.of(peerA));
                kept = nodeB.knownPeers().contains(peerA);
            } finally {
                System.setOut(original);
            }
            String logged = console.toString(StandardCharsets.UTF_8);
            List<String> warnings = logged.lines()
                .filter(line -> line.contains("past the reorg horizon") && line.contains(" WARN ")).toList();
            assertEquals(1, warnings.size(), "one warning for three refused rounds: " + logged);
            String warning = warnings.get(0);
            assertTrue(warning.contains("Peer " + peerA + " is past the reorg horizon (finality); nothing to adopt"),
                "the words of RB-01, with the peer: " + warning);
            assertTrue(warning.contains("RB-01"), "the runbook to read: " + warning);
            assertFalse(banned, "a peer past finality is never scored into a ban");
            assertTrue(kept, "and it stays in the peer table");
        }
    }
}
