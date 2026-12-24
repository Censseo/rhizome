package rhizome.adversarial.e2e;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import rhizome.core.blockchain.Contracts;
import rhizome.core.common.Constants;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.transaction.TransactionKind;
import rhizome.crypto.SHA256Hash;
import rhizome.node.RhizomeNode;

/**
 * A reorg abandoned after the victim applied more peer blocks than its undo data retains, on real
 * nodes: RocksDB stores, HTTP between them, the production sync driver.
 *
 * <p>The component proofs in {@code ReorgAttackTest} show the engine restoring itself over
 * in-memory stores, where a missing state root throws. The RocksDB contract, box and token stores
 * do not throw when asked to revert a height whose journal was pruned: they do nothing. So the
 * damage on a real node is quieter than an exception — a contract that outlives the branch that
 * deployed it, a state root that no longer matches the chain — and only an end-to-end comparison
 * of what an observer can read, before and after, can see it.
 *
 * <p>The peer is a real node behind a forwarding proxy: every answer is true, the header chain is
 * served in full, and the second (or third) 200-block body window is answered 503, which is how a
 * peer that opens a reorg of its own looks from outside.
 */
class E2EReorgRetentionTest {

    @TempDir
    Path tempDir;

    /**
     * The peer's branch: far past {@code maxReorgDepth} (120) plus one body window, so that even
     * the first window alone dwarfs the retention.
     */
    private static final int BRANCH = 450;

    /** The first height of the second 200-block body window, which the peer refuses. */
    private static final long SECOND_WINDOW = 2 + Constants.BLOCKS_PER_FETCH;

    /** The first height of the third body window. */
    private static final long THIRD_WINDOW = 2 + 2L * Constants.BLOCKS_PER_FETCH;

    /** Sync rounds are driven by hand, so nothing else touches the victim while it is observed. */
    private static final java.util.function.UnaryOperator<rhizome.node.NodeConfig> MANUAL_SYNC =
        config -> config.toBuilder().syncPeriodMs(600_000L).build();

    /** What an observer can read of a node. */
    private record Observed(long height, SHA256Hash tip, BigInteger work, byte[] stateRoot) {

        static Observed of(RhizomeNode node) {
            return new Observed(node.engine().height(), node.engine().tipHash(),
                node.engine().totalWork(), node.engine().stateRoot());
        }
    }

    /**
     * The victim ended exactly where it started, and is a node that can still work: not degraded,
     * window closed, and willing to take the next block.
     */
    private static void assertRestored(RhizomeNode victim, Observed before) {
        // The victim is held until a configured seed answers, and the round that abandoned the peer's
        // branch also reached the cheap honest seed, so the hold is open here. A round that did not open
        // it would leave the node refusing the mint below with IS_SYNCING: fail on that, not retry.
        assertTrue(victim.service().initialSyncComplete(),
            "the round must open the first-sync hold: its honest seed answered");
        Observed after = Observed.of(victim);
        assertEquals(before.height(), after.height(), "the local branch must be back at its exact height");
        assertEquals(before.tip(), after.tip());
        assertEquals(before.work(), after.work());
        assertArrayEquals(before.stateRoot(), after.stateRoot(),
            "the authenticated state must be the pre-attempt state");
        assertFalse(victim.engine().isDegraded(), "a peer that went away must not leave the node degraded: "
            + victim.engine().degradedState());
        assertFalse(victim.engine().isReorgInProgress(), "the reorg window must be closed again");

        E2EFixtures.mint(victim, PublicAddress.random());
        assertEquals(before.height() + 1, victim.engine().height(), "the restored node must keep working");
    }

    /**
     * REORG-05 — the peer serves every header of a 450-block branch and the first 200-block body
     * window, then answers 503. The victim has by then applied 200 peer blocks over an undo
     * retention of 120 on RocksDB, and must pop all of them again to put its own 3-block branch
     * back. It must end at the same tip, with the same work and the same state root.
     */
    @Test
    void aPeerBranchAbandonedPastTheRetentionLeavesARealNodeExactlyWhereItWas() throws Exception {
        try (TestNetwork network = new TestNetwork(tempDir)) {
            RhizomeNode source = network.node("source").start();
            E2EFixtures.mintEmpty(source, PublicAddress.random(), BRANCH);
            RhizomeNode quiet = network.node("quiet").start();

            try (HostilePeer peer = HostilePeer.builder().forwardsTo(TestNetwork.urlOf(source))
                    .failsSyncFrom(SECOND_WINDOW, 503).start()) {
                RhizomeNode solo = network.node("victim").tweak(MANUAL_SYNC).start();
                E2EFixtures.mintEmpty(solo, PublicAddress.random(), 3);
                RhizomeNode victim = network.reopen("victim")
                    .peers(peer.url(), TestNetwork.urlOf(quiet)).tweak(MANUAL_SYNC).start();
                Observed before = Observed.of(victim);

                victim.syncRound();

                assertTrue(peer.syncRefusals() > 0,
                    "the exchange must have been abandoned mid body download, or this proves nothing");
                assertRestored(victim, before);
            }
        }
    }

    /**
     * REORG-03 — the same abandonment where the abandoned branch carries a contract deployment and
     * a call in its first block. Reverting them is the contract store's undo journal at a height
     * 200 blocks behind the tip: when the journal is gone the RocksDB store reverts nothing and says
     * nothing, so the deployed code would survive the branch that deployed it and the state root
     * would disagree with the chain.
     */
    @Test
    void aContractDeployedOnAnAbandonedBranchIsRevertedExactlyOnARealNode() throws Exception {
        E2EFixtures.Identity deployer = E2EFixtures.Identity.generate();
        Path premine = E2EFixtures.premine(tempDir.resolve("premine.json"),
            TestNetwork.FAST, Map.of(deployer, E2EContractTest.PREMINE));
        PublicAddress contract = Contracts.deriveAddress(deployer.address(), 0);

        try (TestNetwork network = new TestNetwork(tempDir)) {
            RhizomeNode source = network.node("source").snapshot(premine).start();
            RhizomeNode quiet = network.node("quiet").snapshot(premine).start();
            E2EFixtures.mint(source, PublicAddress.random(),
                E2EContractTest.contractTx(deployer, PublicAddress.empty(), TransactionKind.DEPLOY,
                    E2EContractTest.counterWasm(), E2EContractTest.GAS_LIMIT, 0),
                E2EContractTest.contractTx(deployer, contract, TransactionKind.CALL, new byte[0],
                    E2EContractTest.GAS_LIMIT, 1));
            E2EFixtures.mintEmpty(source, PublicAddress.random(), BRANCH - 1);
            assertTrue(source.service().contractCode(contract).length > 0,
                "the peer's branch must really deploy the contract, or this proves nothing");

            try (HostilePeer peer = HostilePeer.builder().forwardsTo(TestNetwork.urlOf(source))
                    .failsSyncFrom(SECOND_WINDOW, 503).start()) {
                RhizomeNode solo = network.node("victim").snapshot(premine).tweak(MANUAL_SYNC).start();
                E2EFixtures.mintEmpty(solo, PublicAddress.random(), 3);
                RhizomeNode victim = network.reopen("victim").snapshot(premine)
                    .peers(peer.url(), TestNetwork.urlOf(quiet)).tweak(MANUAL_SYNC).start();
                Observed before = Observed.of(victim);

                victim.syncRound();

                assertTrue(peer.syncRefusals() > 0,
                    "the exchange must have been abandoned mid body download, or this proves nothing");
                assertRestored(victim, before);
                assertNull(victim.service().contractCode(contract),
                    "the contract outlived the abandoned branch that deployed it");
                assertEquals(0L, victim.engine().nextNonce(deployer.address()),
                    "the deployer's nonce must be free again");
            }
        }
    }

    /**
     * REORG-05 — a pruned node, which also discards block bodies as they fall out of its retention.
     * The peer serves two body windows and then refuses the third, so 400 peer blocks are applied
     * over a 200-block body retention; every pop reads the body it removes, so a store that kept
     * pruning while the window was open would have lost the body of the first block it must pop
     * back past.
     */
    @Test
    void aPrunedNodeStillHoldsEveryBodyItMustPopWhenAPeerBranchIsAbandoned() throws Exception {
        try (TestNetwork network = new TestNetwork(tempDir)) {
            RhizomeNode source = network.node("source").start();
            E2EFixtures.mintEmpty(source, PublicAddress.random(), BRANCH);
            RhizomeNode quiet = network.node("quiet").start();

            try (HostilePeer peer = HostilePeer.builder().forwardsTo(TestNetwork.urlOf(source))
                    .failsSyncFrom(THIRD_WINDOW, 503).start()) {
                RhizomeNode solo = network.node("victim").keepBlocks(200).tweak(MANUAL_SYNC).start();
                E2EFixtures.mintEmpty(solo, PublicAddress.random(), 3);
                RhizomeNode victim = network.reopen("victim").keepBlocks(200)
                    .peers(peer.url(), TestNetwork.urlOf(quiet)).tweak(MANUAL_SYNC).start();
                Observed before = Observed.of(victim);

                victim.syncRound();

                assertTrue(peer.syncRefusals() > 0,
                    "the exchange must have been abandoned mid body download, or this proves nothing");
                assertRestored(victim, before);
            }
        }
    }
}
