package rhizome.adversarial.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import rhizome.core.block.Block;
import rhizome.core.block.BlockCodec;
import rhizome.core.ledger.PublicAddress;
import rhizome.net.PeerId;
import rhizome.net.PeerRegistry;
import rhizome.node.InitialSyncGate;
import rhizome.node.NodeConfig;
import rhizome.node.RhizomeNode;

/**
 * A node that has not finished its first sync round is not yet a node: it must not take blocks
 * pushed at it, must not mine, and must not let a peer that happens to answer first decide which
 * chain it follows. Real nodes throughout: RocksDB stores, HTTP between them, the production sync
 * driver.
 *
 * <p>The attack is cheap by construction. A fresh node sits at genesis, where difficulty is at its
 * floor, so {@code maxReorgDepth + 1} valid blocks cost next to nothing, are computed once and work
 * against every new node and after every data-directory wipe. Pushed onto the victim's tip they
 * make the honest, heavier chain fork deeper than the finality window measured from the victim's
 * own tip, and {@code REORG_TOO_DEEP} then refuses it for good.
 */
class E2EInitialSyncTest {

    @TempDir
    Path tempDir;

    /** The finality window the forged chain must overshoot by one block. */
    private static final int REORG_DEPTH = TestNetwork.FAST.maxReorgDepth();

    /** Heavier than the forged chain at any difficulty either could have retargeted to. */
    private static final int HONEST_BLOCKS = REORG_DEPTH + 180;

    /** Sync rounds driven by hand: the first round is the moment under test, so nothing else may fire it. */
    private static final java.util.function.UnaryOperator<NodeConfig> MANUAL_SYNC =
        config -> config.toBuilder().syncPeriodMs(600_000L).build();

    /** Solo node holding {@code blocks} empty blocks: a chain a victim can be pointed at. */
    private static RhizomeNode chainOf(TestNetwork network, String name, int blocks) throws Exception {
        RhizomeNode node = network.node(name).start();
        E2EFixtures.mintEmpty(node, PublicAddress.random(), blocks);
        return node;
    }

    /** The {@code initialSyncComplete} field of the node's {@code /stats}. */
    private static boolean initialSyncComplete(RhizomeNode node) {
        return new JSONObject(RawHttp.get(node.apiPort(), "/stats", Map.of()).body()).getBoolean("initialSyncComplete");
    }

    /**
     * What {@code /submit} answers for {@code block}. The aggregate submit budget sheds a fast
     * pusher with 429 ("submit throttled") before the block is even looked at, so a patient
     * attacker simply retries — and so does this. A 429 from the per-client push shed ("push
     * temporarily refused") is a different matter: it only follows push faults, so seeing it means
     * a refusal was counted as one, and the pusher is no longer being answered at all.
     */
    private static RawHttp.Response push(RhizomeNode victim, Block block) throws InterruptedException {
        byte[] body = BlockCodec.encode(block);
        long deadline = System.currentTimeMillis() + TestNetwork.PATIENCE_MS;
        while (System.currentTimeMillis() < deadline) {
            RawHttp.Response reply = RawHttp.post(victim.apiPort(), "/submit", Map.of(), body);
            if (reply.status() != 429) {
                return reply;
            }
            assertFalse(reply.body().contains("push temporarily refused"),
                "the victim shed the pusher: a refusal was counted as a push fault");
            Thread.sleep(50);
        }
        throw new AssertionError("/submit stayed throttled for " + TestNetwork.PATIENCE_MS + " ms");
    }

    /**
     * REORG-16 — an attacker pushes {@code maxReorgDepth + 1} floor-difficulty blocks to a fresh
     * node's {@code /submit} while it starts up, before its first sync round has run. Every one is
     * refused with {@code IS_SYNCING}, the victim's chain does not move, and the first round then
     * takes it to the honest, heavier chain with the node still healthy and serving.
     */
    @Test
    void aFreshNodePushedMaxReorgDepthPlusOneBlocksDuringStartupStillEndsOnTheHonestChain()
            throws Exception {
        try (TestNetwork network = new TestNetwork(tempDir)) {
            RhizomeNode honest = chainOf(network, "honest", HONEST_BLOCKS);
            RhizomeNode forger = chainOf(network, "forger", REORG_DEPTH + 1);

            RhizomeNode victim = network.node("victim").peers(TestNetwork.urlOf(honest))
                .tweak(MANUAL_SYNC).start();
            long genesisHeight = victim.engine().height();

            List<RawHttp.Response> verdicts = new ArrayList<>();
            for (long height = genesisHeight + 1; height <= forger.engine().height(); height++) {
                verdicts.add(push(victim, forger.engine().blockAt(height)));
            }
            assertEquals(genesisHeight, victim.engine().height(),
                "a refusal must be free: the victim's chain moved under pushed blocks");
            assertEquals(REORG_DEPTH + 1, verdicts.size());
            assertTrue(verdicts.stream().allMatch(v -> v.status() == 400 && v.body().contains("IS_SYNCING")),
                "every pushed block must be refused 400 IS_SYNCING before the first round: " + verdicts);

            assertFalse(initialSyncComplete(victim), "/stats must tell the operator the node is still holding");

            victim.syncRound();

            assertFalse(victim.engine().isDegraded(),
                "the victim was captured: " + victim.engine().degradedState());
            assertEquals(honest.engine().tipHash(), victim.engine().tipHash(),
                "the victim must end on the heavier honest chain");
            assertTrue(victim.service().initialSyncComplete(), "the first round must open the gate");
            assertTrue(initialSyncComplete(victim), "/stats must report the hold as lifted");
            E2EFixtures.mint(victim, PublicAddress.random());
            assertEquals(HONEST_BLOCKS + 2L, victim.engine().height(), "the synced node serves again");
        }
    }

    /**
     * REORG-16 — a node with a configured seed does not mine before its first sync round: a block
     * mined on a chain it has not yet compared with the network's is the same cheap capture lever
     * as a pushed one. The round ends the hold, and mining then resumes on the seed's chain.
     */
    @Test
    void aNodeWithAConfiguredSeedDoesNotMineBeforeItsFirstSyncRound() throws Exception {
        try (TestNetwork network = new TestNetwork(tempDir)) {
            RhizomeNode seed = chainOf(network, "seed", 5);
            RhizomeNode miner = network.node("miner").mining().peers(TestNetwork.urlOf(seed))
                .tweak(MANUAL_SYNC).start();
            long genesisHeight = miner.engine().height();

            Thread.sleep(1_000); // ~30 producer rounds at the fixture's 30 ms pacing
            assertEquals(genesisHeight, miner.engine().height(),
                "the producer mined before the first sync round");

            miner.syncRound();

            assertTrue(miner.engine().height() >= seed.engine().height());
            TestNetwork.awaitHeight(miner, seed.engine().height() + 3);
            assertFalse(miner.engine().isDegraded(), String.valueOf(miner.engine().degradedState()));
        }
    }

    /** REORG-16 — control: with no peer configured there is nothing to wait for, so a solo node mines at once. */
    @Test
    void aSoloNodeServesAndMinesFromTheFirstInstant() throws Exception {
        try (TestNetwork network = new TestNetwork(tempDir)) {
            RhizomeNode solo = network.node("solo").mining().start();
            assertTrue(solo.service().initialSyncComplete());
            TestNetwork.awaitHeight(solo, 4);
        }
    }

    /**
     * REORG-16 — peers are configured but none ever answers (a dead seed, a network partition at
     * boot). The node cannot wait for ever: after {@link InitialSyncGate#MAX_UNREACHABLE_ROUNDS}
     * rounds that reached nobody it opens, and not one round sooner.
     */
    @Test
    void seedsThatNeverAnswerOpenTheGateAfterTheBoundedNumberOfRounds() throws Exception {
        try (TestNetwork network = new TestNetwork(tempDir)) {
            String deadSeed = "http://127.0.0.1:" + TestNetwork.freePort();
            RhizomeNode node = network.node("lonely").peers(deadSeed).tweak(MANUAL_SYNC).start();

            for (int round = 1; round < InitialSyncGate.MAX_UNREACHABLE_ROUNDS; round++) {
                assertFalse(node.service().initialSyncComplete(), "open before round " + round);
                node.syncRound();
            }
            assertFalse(node.service().initialSyncComplete(),
                "one round short of the bound the gate must still hold");
            node.syncRound();

            assertTrue(node.service().initialSyncComplete(),
                "the gate must open once the bound is reached");
            E2EFixtures.mint(node, PublicAddress.random());
        }
    }

    /**
     * REORG-19 — the sync source is the other way in. Two seeds, one of them a forger fronting a
     * {@code maxReorgDepth + 1} block chain and <em>claiming</em> an astronomical total work, so it
     * is the one a claim-ranked round would try first. The first round ranks seeds by the work
     * their header windows validate to, so the honest chain is taken first and the forger's
     * lighter one is then a no-op, where taking the forger first would make the honest chain
     * {@code REORG_TOO_DEEP} for ever.
     */
    @Test
    void aSeedClaimingHugeWorkButProvingLessIsNotFollowedBeforeTheHeavierHonestSeed() throws Exception {
        try (TestNetwork network = new TestNetwork(tempDir)) {
            RhizomeNode honest = chainOf(network, "honest", HONEST_BLOCKS);
            RhizomeNode forger = chainOf(network, "forger", REORG_DEPTH + 1);

            // The registry has no order of its own, so draw forger fronts until one is listed
            // ahead of the honest seed: the order a claim-ranked round would have followed.
            HostilePeer front = null;
            String honestUrl = TestNetwork.urlOf(honest);
            while (front == null || !listsFirst(front.url(), honestUrl)) {
                if (front != null) {
                    front.close();
                }
                front = HostilePeer.builder().forwardsTo(TestNetwork.urlOf(forger))
                    .claimsWork(() -> new JSONObject().put("totalWork", BigInteger.TWO.pow(200).toString()).toString())
                    .start();
            }
            try (HostilePeer liar = front) {
                RhizomeNode victim = network.node("victim").peers(liar.url(), honestUrl)
                    .tweak(MANUAL_SYNC).start();

                victim.syncRound();

                liar.assertReached("/headers");
                assertFalse(victim.engine().isDegraded(),
                    "the victim was captured: " + victim.engine().degradedState());
                assertEquals(honest.engine().tipHash(), victim.engine().tipHash(),
                    "the victim must end on the heavier honest chain");
            }
        }
    }

    /** Whether the registry walks {@code first} before {@code second} — the order a sync round sees. */
    private static boolean listsFirst(String first, String second) {
        PeerRegistry registry = new PeerRegistry("http://127.0.0.1:1", 8);
        registry.addSeeds(List.of(first, second));
        List<String> order = registry.snapshot();
        return order.indexOf(PeerId.of(first).canonical()) < order.indexOf(PeerId.of(second).canonical());
    }
}
