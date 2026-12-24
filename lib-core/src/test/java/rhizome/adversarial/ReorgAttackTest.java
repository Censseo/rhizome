package rhizome.adversarial;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import rhizome.core.block.Block;
import rhizome.core.block.BlockHeader;
import rhizome.core.block.BlockImpl;
import rhizome.core.blockchain.ChainEngine;
import rhizome.core.blockchain.ChainEngineTestAccess;
import rhizome.core.blockchain.ChainSynchronizer;
import rhizome.core.blockchain.ChainSynchronizer.Result;
import rhizome.core.blockchain.HeaderSynchronizer;
import rhizome.core.blockchain.Miner;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.blockchain.PeerSource;
import rhizome.core.blockchain.PeerUnavailableException;
import rhizome.core.blockchain.SupplyStamp;
import rhizome.core.blockchain.TestNodeStores;
import rhizome.core.common.Constants;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.merkletree.MerkleTree;
import rhizome.core.state.InMemoryRootStore;
import rhizome.core.state.InMemorySmtNodeStore;
import rhizome.core.state.PruneCadence;
import rhizome.core.state.StateAccumulator;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.crypto.PowAlgorithm;
import rhizome.crypto.SHA256Hash;

/**
 * History rewriting, and the exact depth at which it stops (REORG family — see
 * docs/adversarial/spec.md).
 *
 * <p>This is where the protocol names its irreducible residual honestly. A majority of hash power
 * <em>can</em> rewrite recent history; no proof-of-work chain removes that. What Rhizome bounds is
 * the <em>depth</em>: past {@code maxReorgDepth} a heavier branch is refused whatever work it
 * claims, so buried history is final by rule rather than by economics.
 *
 * <p>A bound is only meaningful if both of its sides are pinned, which is why REORG-02 is proved
 * twice over: the window is genuinely open at its documented depth (a node that refused everything
 * would look "secure" while being unable to follow the real chain) and genuinely shut one block
 * deeper. REORG-03 then proves the refusal costs the victim nothing — no pop, no lost work.
 */
class ReorgAttackTest {

    /** A network whose finality window is small enough to probe exhaustively. */
    private static final int WINDOW = 3;

    private static NetworkParameters params() {
        return NetworkParameters.testnet().toBuilder().maxReorgDepth(WINDOW).build();
    }

    /**
     * Two chains on identical parameters and an identical (empty) genesis ledger, so they share a
     * genesis block and fork at height 1. No account is funded: a funded snapshot would give each
     * chain its own genesis hash and the peer would read as INCOMPATIBLE rather than as a fork.
     */
    private static AdversarialChain node() {
        return AdversarialChain.on(params()).build();
    }

    /**
     * Puts the victim's clock where the attacker's branch was actually mined. Each fixture drives
     * its own clock, so a longer attacker branch ends up stamped past the victim's "now" — and the
     * stateless gate would then refuse it as a future-dated branch (BLOCK_TIMESTAMP_IN_FUTURE)
     * rather than on the depth rule these scenarios are about. A withheld branch is by definition
     * released after it was mined, so this is the honest reading of the attack, not a weakening of
     * the test: TIME-01 covers the future bound on its own terms.
     */
    private static void releaseBranchTo(AdversarialChain victim, AdversarialChain attacker) {
        victim.setClock(Math.max(victim.now(), attacker.now()));
    }

    /**
     * REORG-02 — the open side of the bound, and REORG-01's residual made visible. A withheld
     * branch that is heavier and forks exactly {@code maxReorgDepth} blocks back <em>is</em>
     * adopted: within the window, more proven work wins, which is the property that makes the
     * chain converge at all.
     */
    @Test
    void aHeavierWithheldBranchForkingExactlyAtTheWindowIsAdopted() {
        AdversarialChain victim = node();
        AdversarialChain attacker = node();
        assertEquals(victim.engine().blockAt(1).hash(), attacker.engine().blockAt(1).hash(),
            "both nodes must share a genesis, or this is not a fork");

        victim.extendBy(WINDOW);            // height 1 + 3 = 4, so the fork at height 1 is depth 3
        attacker.extendBy(WINDOW + 2);      // strictly heavier
        releaseBranchTo(victim, attacker);

        SHA256Hash attackerTip = attacker.engine().tipHash();
        Result result = new ChainSynchronizer(victim.engine())
            .syncFrom(AdversarialPeer.honest(attacker.engine()));

        assertEquals(Result.REORGED, result);
        assertEquals(attackerTip, victim.engine().tipHash(), "the heavier branch became canonical");
        assertEquals(WINDOW + 3, victim.height());
    }

    /**
     * REORG-02 — one block deeper, the same attack is refused outright. Note what is <em>not</em>
     * compared: the branch is heavier by real, proven work and is still refused. Depth is the rule,
     * not work.
     */
    @Test
    void oneBlockPastTheWindowTheSameHeavierBranchIsRefused() {
        AdversarialChain victim = node();
        AdversarialChain attacker = node();

        victim.extendBy(WINDOW + 1);        // fork at height 1 is now depth 4 > maxReorgDepth
        attacker.extendBy(WINDOW + 4);      // and heavier still
        releaseBranchTo(victim, attacker);

        SHA256Hash tipBefore = victim.engine().tipHash();
        long heightBefore = victim.height();
        java.math.BigInteger workBefore = victim.engine().totalWork();

        Result result = new ChainSynchronizer(victim.engine())
            .syncFrom(AdversarialPeer.honest(attacker.engine()));

        assertEquals(Result.REORG_TOO_DEEP, result);
        assertEquals(tipBefore, victim.engine().tipHash(), "buried history is not rewritten");
        assertEquals(heightBefore, victim.height());
        assertEquals(workBefore, victim.engine().totalWork());
    }

    /**
     * REORG-03 — refusing must be free. A branch the node will not adopt must cost it no local
     * mutation at all: the deep-fork peer is a fork, not misbehaviour, so the node keeps its chain,
     * keeps its work, and stays able to extend immediately.
     */
    @Test
    void aRefusedDeepReorgLeavesTheNodeAbleToKeepMiningItsOwnBranch() {
        AdversarialChain victim = node();
        AdversarialChain attacker = node();

        victim.extendBy(WINDOW + 1);
        attacker.extendBy(WINDOW + 4);
        releaseBranchTo(victim, attacker);

        assertEquals(Result.REORG_TOO_DEEP, new ChainSynchronizer(victim.engine())
            .syncFrom(AdversarialPeer.honest(attacker.engine())));

        long heightAfterRefusal = victim.height();
        victim.extendBy(1);
        assertEquals(heightAfterRefusal + 1, victim.height(),
            "the refusal left no degraded state or open reorg window behind");
        assertTrue(victim.engine().totalWork().signum() > 0);
    }
    // ---- retention: a reorg applies far more peer blocks than the undo structures keep ----

    /**
     * Undo retention of the nodes below. Deliberately small, so that a single peer body window
     * (200 blocks) is many times the depth every undo structure keeps behind the tip.
     */
    private static final int RETAIN = 10;

    private static final NetworkParameters RETAIN_PARAMS = NetworkParameters.testnet().toBuilder()
        .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).minDifficulty(3)
        .maxReorgDepth(RETAIN).build();

    /** A node that keeps authenticated state roots, as every real node does, and its accumulator. */
    private record StatefulNode(ChainEngine engine, StateAccumulator accumulator) {

        static StatefulNode boot() {
            StateAccumulator accumulator =
                new StateAccumulator(new InMemorySmtNodeStore(), new InMemoryRootStore(), RETAIN);
            ChainEngine engine = ChainEngine.boot(RETAIN_PARAMS, TestNodeStores.inMemory(),
                    new LedgerSnapshot("t", 0, RETAIN_PARAMS.chainId()))
                .clock(() -> 100_000_000_000L)
                .stateAccumulator(accumulator)
                .build();
            return new StatefulNode(engine, accumulator);
        }

        /** Mines and applies {@code count} coinbase-only blocks paying {@code miner}. */
        void mine(PublicAddress miner, AtomicLong clock, int count) {
            for (int i = 0; i < count; i++) {
                long h = engine.height() + 1;
                var b = (BlockImpl) BlockImpl.builder().id((int) h)
                    .timestamp(clock.addAndGet(90_000)).difficulty(engine.difficulty())
                    .lastBlockHash(engine.tipHash())
                    .supply(SupplyStamp.next(engine, h, engine.difficulty())).build();
                b.addTransaction(Transaction.of(miner, new TransactionAmount(RETAIN_PARAMS.miningReward(h))));
                var tree = new MerkleTree();
                tree.setItems(b.transactions());
                b.merkleRoot(tree.getRootHash());
                engine.stampStateRoot(b);
                b.nonce(Miner.mineNonce(b.hash(), b.difficulty(), RETAIN_PARAMS.powAlgorithm()));
                assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(b));
            }
        }
    }

    /** A peer over an engine: serves its headers whole and its bodies until it goes away. */
    private static class LeavingPeer implements PeerSource {
        private final ChainEngine e;
        private final long unavailableFrom;
        private final boolean servesHeaders;

        /** @param unavailableFrom a body request starting past this height gets a 503 */
        LeavingPeer(ChainEngine e, long unavailableFrom, boolean servesHeaders) {
            this.e = e;
            this.unavailableFrom = unavailableFrom;
            this.servesHeaders = servesHeaders;
        }

        @Override public long height() { return e.height(); }
        @Override public BigInteger totalWork() { return e.totalWork(); }
        @Override public SHA256Hash blockHash(long h) { return e.blockAt(h).hash(); }

        @Override public List<Block> blocks(long start, long end) {
            if (start > unavailableFrom) {
                throw new PeerUnavailableException("503 after the first body window", null);
            }
            List<Block> out = new ArrayList<>();
            for (long h = start; h <= Math.min(end, e.height()); h++) {
                out.add(body(h));
            }
            return out;
        }

        Block body(long height) {
            return e.blockAt(height);
        }

        @Override public List<BlockHeader> headers(long start, long end) {
            if (!servesHeaders) {
                return null; // predates /headers: the synchronizer falls back to full blocks
            }
            List<BlockHeader> out = new ArrayList<>();
            for (long h = start; h <= Math.min(end, e.height()); h++) {
                out.add(e.headerAt(h));
            }
            return out;
        }
    }

    /** What an observer can read of a node, to compare before and after an attempt on it. */
    private record Snapshot(long height, SHA256Hash tip, BigInteger work, byte[] stateRoot) {
        static Snapshot of(ChainEngine e) {
            return new Snapshot(e.height(), e.tipHash(), e.totalWork(), e.stateRoot());
        }

        void assertUnchangedIn(ChainEngine e) {
            assertEquals(height, e.height(), "the local branch must be back at its exact height");
            assertEquals(tip, e.tipHash());
            assertEquals(work, e.totalWork());
            assertArrayEquals(stateRoot, e.stateRoot(), "the authenticated state must be the pre-attempt state");
            assertNull(e.degradedState(), "a peer that went away must not leave the node degraded");
            assertFalse(e.isReorgInProgress(), "the reorg window must be closed again");
        }
    }

    /**
     * REORG-05 — a peer serves the whole header chain and the first 200-block body window of a
     * branch that dwarfs the undo retention, then answers 503. The reorg window has by then applied
     * 200 peer blocks over a retention of {@value #RETAIN}; restoring the victim means popping every
     * one of them, which needs the undo data of heights that retention alone would long have
     * dropped. Without that data the pop dies on a missing state root, and the victim stays on the
     * peer's partial branch, degraded, its own branch lost. It must instead end exactly where it
     * started: same tip, same work, same state root, not degraded, window closed.
     */
    @Test
    void aLongPeerBranchAbandonedMidBodyStillRestoresTheLocalBranch() {
        AtomicLong clock = new AtomicLong(1000);
        StatefulNode local = StatefulNode.boot();
        local.mine(PublicAddress.random(), clock, 2);       // local branch h2..h3, fork at genesis

        StatefulNode peer = StatefulNode.boot();
        peer.mine(PublicAddress.random(), clock, 3 * Constants.BLOCKS_PER_FETCH);
        Snapshot before = Snapshot.of(local.engine());

        var dyingLate = new LeavingPeer(peer.engine(), Constants.BLOCKS_PER_FETCH, true);
        PeerUnavailableException outcome = assertThrows(PeerUnavailableException.class,
            () -> new HeaderSynchronizer(local.engine()).syncFrom(dyingLate),
            "a transport failure must stay a transport failure: retried, never PEER_INVALID");
        assertEquals(0, outcome.getSuppressed().length, "the restore itself must not have failed");

        before.assertUnchangedIn(local.engine());
    }

    /**
     * REORG-05 — the same abandonment on the full-block fallback, which a hostile peer can force
     * simply by refusing {@code /headers}. The branch is fetched whole before anything is popped, so
     * the exchange cannot be cut short; it fails instead on a body that no longer matches its own
     * header (a coinbase swapped under an untouched Merkle root) 58 blocks into the apply, which is
     * past the retention. Every block before it was applied and must be unwound.
     */
    @Test
    void aBranchRefusedPastTheRetentionOnTheBlockFallbackStillRestoresTheLocalBranch() {
        AtomicLong clock = new AtomicLong(1000);
        StatefulNode local = StatefulNode.boot();
        local.mine(PublicAddress.random(), clock, 2);

        StatefulNode peer = StatefulNode.boot();
        peer.mine(PublicAddress.random(), clock, 70);
        Snapshot before = Snapshot.of(local.engine());

        long tampered = 60;
        var lyingLate = new LeavingPeer(peer.engine(), Long.MAX_VALUE, false) {
            @Override Block body(long height) {
                Block honest = super.body(height);
                return height == tampered ? withForeignCoinbase(honest) : honest;
            }
        };
        assertEquals(Result.PEER_INVALID, new ChainSynchronizer(local.engine()).syncFrom(lyingLate));

        before.assertUnchangedIn(local.engine());
    }

    /**
     * REORG-24 — Leave a reorg half way while the victim's clock steps back (a time server's
     * correction, a suspended machine). The restore re-adds the node's own blocks, and the
     * "too far in the future" check used to refuse the ones it had accepted minutes earlier: the
     * node lost its branch, was marked degraded and needed a full resync. The check polices what
     * others send; a block that was canonical here a moment ago has already passed it.
     */
    @Test
    void aClockThatStepsBackDuringAReorgStillRestoresTheLocalBranch() {
        AdversarialChain victim = AdversarialChain.on(params()).miner(PublicAddress.random()).build();
        AdversarialChain peer = AdversarialChain.on(params()).miner(PublicAddress.random()).build();
        victim.extendBy(WINDOW);
        peer.extendBy(WINDOW + 2);
        long now = Math.max(victim.now(), peer.now());
        victim.setClock(now);
        SHA256Hash tip = victim.engine().tipHash();
        BigInteger work = victim.engine().totalWork();

        long stepBack = 3_600_000L; // past maxFutureBlockTimeSec, so every local block is "in the future"
        var leaving = new LeavingPeer(peer.engine(), 0, true) {
            @Override public List<Block> blocks(long start, long end) {
                victim.setClock(now - stepBack); // the bodies are fetched with the local branch popped
                return super.blocks(start, end);
            }
        };
        assertThrows(PeerUnavailableException.class,
            () -> new HeaderSynchronizer(victim.engine()).syncFrom(leaving));

        assertEquals(WINDOW + 1, victim.height());
        assertEquals(tip, victim.engine().tipHash(), "the exact local branch is back");
        assertEquals(work, victim.engine().totalWork());
        assertNull(victim.engine().degradedState());
    }

    /** A copy of {@code b} whose coinbase pays someone else under the original header (same hash and nonce). */
    private static Block withForeignCoinbase(Block b) {
        var src = (BlockImpl) b;
        var copy = (BlockImpl) BlockImpl.builder().id(src.id()).timestamp(src.timestamp())
            .difficulty(src.difficulty()).lastBlockHash(src.lastBlockHash()).merkleRoot(src.merkleRoot())
            .stateRoot(src.stateRoot()).vote(src.vote()).supply(src.supply())
            .uncles(src.uncles()).build();
        copy.addTransaction(Transaction.of(PublicAddress.random(),
            new TransactionAmount(RETAIN_PARAMS.miningReward(src.id()))));
        copy.nonce(src.nonce());
        return copy;
    }

    /**
     * REORG-03 — the suspension that makes the restores above possible must not be a leak. A peer
     * branch much longer than the retention is adopted whole (the same exchange, completed): while
     * the window ran, the undo data of every height it applied was held; the first block applied
     * after the window closes drops everything beyond the retention at once, and the node is back
     * to keeping exactly {@value #RETAIN} heights behind its tip, and can keep mining.
     */
    @Test
    void theRetentionIsBackToTheReorgDepthOnceTheWindowClosesAndTheNextBlockLands() {
        AtomicLong clock = new AtomicLong(1000);
        StatefulNode local = StatefulNode.boot();
        local.mine(PublicAddress.random(), clock, 2);

        StatefulNode peer = StatefulNode.boot();
        peer.mine(PublicAddress.random(), clock, 3 * Constants.BLOCKS_PER_FETCH);

        assertEquals(Result.REORGED, new HeaderSynchronizer(local.engine())
            .syncFrom(new LeavingPeer(peer.engine(), Long.MAX_VALUE, true)));
        assertEquals(peer.engine().tipHash(), local.engine().tipHash());
        assertNotNull(local.accumulator().rootAt(2),
            "the window held the undo data of the heights it applied (bounded by MAX_HEADER_WINDOW)");

        local.mine(PublicAddress.random(), clock, 1);

        long tip = local.engine().height();
        assertNull(local.accumulator().rootAt(2), "the first block after the window drops the held heights");
        assertNull(local.accumulator().rootAt(tip - RETAIN - 1));
        assertNotNull(local.accumulator().rootAt(tip - RETAIN), "…down to exactly the reorg depth");
        assertNotNull(local.accumulator().rootAt(tip));
        assertEquals(tip, local.engine().height());
        assertNull(local.engine().degradedState());
    }

    // ---- the backstop: a pop never starts what the undo data cannot finish ----

    /**
     * REORG-18 — a pop that reaches below the undo retention refuses before it changes anything.
     * The node keeps {@value #RETAIN} heights of undo data behind its tip, so it can unwind exactly
     * that many blocks; the next pop used to run anyway. The ledger was reverted by arithmetic, the
     * box, token and contract domains reverted nothing (a missing journal reads as "nothing to
     * undo"), the height moved, and the state accumulator either died afterwards on its missing root
     * (node degraded, half unwound) or, while its amortised prune had not yet caught up, did not
     * notice at all. This is the second case: the roots still linger, the journals are gone.
     */
    @Test
    void aPopPastTheUndoRetentionRefusesBeforeChangingAnything() {
        refusesTheFirstPopBelowTheRetention(3 * RETAIN);
    }

    /**
     * REORG-18 — the same refusal when the accumulator's roots are gone as well: the tip sits
     * exactly where the amortised root prune has just run, so the state root of the height below
     * the oldest poppable block no longer exists. Before the guard, this pop mutated the ledger and
     * the height and only then threw {@code no state root recorded}, leaving the node degraded.
     */
    @Test
    void aPopPastTheRetentionRefusesBeforeTheStateRootIsFoundMissing() {
        refusesTheFirstPopBelowTheRetention(RETAIN + (int) PruneCadence.INTERVAL - 1);
    }

    private static void refusesTheFirstPopBelowTheRetention(int blocks) {
        AtomicLong clock = new AtomicLong(1000);
        StatefulNode node = StatefulNode.boot();
        PublicAddress miner = PublicAddress.random();
        node.mine(miner, clock, blocks);
        for (int i = 0; i < RETAIN; i++) {
            ChainEngineTestAccess.popBlock(node.engine()); // every pop inside the retention is legal
        }

        Snapshot before = Snapshot.of(node.engine());
        long balanceBefore = node.engine().confirmedBalance(miner);
        IllegalStateException refusal = assertThrows(IllegalStateException.class,
            () -> ChainEngineTestAccess.popBlock(node.engine()));
        assertTrue(refusal.getMessage().contains("undo data"),
            "the refusal must name the missing undo data, not die inside a half-done revert: "
                + refusal.getMessage());

        before.assertUnchangedIn(node.engine());
        assertEquals(balanceBefore, node.engine().confirmedBalance(miner),
            "no ledger mutation may precede the refusal");
        node.mine(miner, clock, 1);
        assertEquals(before.height() + 1, node.engine().height(), "the node can still extend its chain");
    }
}
