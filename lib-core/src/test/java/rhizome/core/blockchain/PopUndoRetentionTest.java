package rhizome.core.blockchain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import rhizome.core.block.Block;
import rhizome.core.block.BlockHeader;
import rhizome.core.block.BlockImpl;
import rhizome.core.ledger.InMemoryLedger;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.merkletree.MerkleTree;
import rhizome.core.state.InMemoryRootStore;
import rhizome.core.state.InMemorySmtNodeStore;
import rhizome.core.state.StateAccumulator;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.crypto.PowAlgorithm;
import rhizome.crypto.SHA256Hash;

/**
 * Which pops {@code ChainEngine.popBlock} accepts — the positive side of the guard that refuses a
 * pop whose undo data is gone (REORG-18 proves the refusal itself). The guard reads availability,
 * not a depth measured from the current tip, so these cases pin what it must keep allowing: a pop
 * inside the retention, a reorg window that pops far more than {@code maxReorgDepth} blocks off a
 * peer branch because it suspended the prunes, and a restarted node, whose stores promise only
 * the last {@code maxReorgDepth} heights. The same question asked up front — {@code canPop}, and
 * the synchronizers that refuse a reorg whose pops cannot all be done before making the first.
 * In-package for the window ({@code beginReorgWindow}, {@code addValidatedBody}).
 */
class PopUndoRetentionTest {

    private static final int RETAIN = 10;

    private static final NetworkParameters PARAMS = NetworkParameters.testnet().toBuilder()
        .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).minDifficulty(3)
        .maxReorgDepth(RETAIN).build();

    private final AtomicLong clock = new AtomicLong(1000);
    private final PublicAddress miner = PublicAddress.random();

    /** The stores of one node, kept apart from its engine so a second engine can boot over them. */
    private record Node(InMemoryLedger ledger, InMemoryChainStore chain, InMemoryNonceStore nonces,
                        InMemorySmtNodeStore smtNodes, InMemoryRootStore roots) {

        static Node fresh() {
            return new Node(new InMemoryLedger(), new InMemoryChainStore(), new InMemoryNonceStore(),
                new InMemorySmtNodeStore(), new InMemoryRootStore());
        }

        /** An engine over these stores, keeping authenticated state roots as every real node does. */
        ChainEngine boot() {
            return ChainEngine.boot(PARAMS, TestNodeStores.mixing(ledger, chain, nonces),
                    new LedgerSnapshot("t", 0, PARAMS.chainId()))
                .clock(() -> 100_000_000_000L)
                .stateAccumulator(new StateAccumulator(smtNodes, roots, RETAIN))
                .build();
        }
    }

    /** Mines {@code count} coinbase-only blocks onto {@code engine} while its window is closed. */
    private void mine(ChainEngine engine, int count) {
        for (int i = 0; i < count; i++) {
            long h = engine.height() + 1;
            var b = (BlockImpl) BlockImpl.builder().id((int) h)
                .timestamp(clock.addAndGet(90_000)).difficulty(engine.difficulty())
                .lastBlockHash(engine.tipHash())
                .supply(SupplyStamp.next(engine, h, engine.difficulty())).build();
            b.addTransaction(Transaction.of(miner, new TransactionAmount(PARAMS.miningReward(h))));
            var tree = new MerkleTree();
            tree.setItems(b.transactions());
            b.merkleRoot(tree.getRootHash());
            engine.stampStateRoot(b);
            b.nonce(Miner.mineNonce(b.hash(), b.difficulty(), PARAMS.powAlgorithm()));
            assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(b));
        }
    }

    /** Pops {@code count} blocks, each of which must be accepted. */
    private static void pop(ChainEngine engine, int count) {
        for (int i = 0; i < count; i++) {
            long height = engine.height();
            engine.popBlock();
            assertEquals(height - 1, engine.height());
        }
    }

    /** The next pop must be refused and must leave the engine exactly as it found it. */
    private void assertNextPopIsRefused(ChainEngine engine) {
        long height = engine.height();
        var tip = engine.tipHash();
        var work = engine.totalWork();
        byte[] root = engine.stateRoot();
        long balance = engine.confirmedBalance(miner);

        IllegalStateException refusal = assertThrows(IllegalStateException.class, engine::popBlock);

        assertTrue(refusal.getMessage().contains("undo data"), refusal.getMessage());
        assertEquals(height, engine.height());
        assertEquals(tip, engine.tipHash());
        assertEquals(work, engine.totalWork());
        assertArrayEquals(root, engine.stateRoot());
        assertEquals(balance, engine.confirmedBalance(miner));
        assertFalse(engine.isDegraded(), "a refusal changed nothing, so it must not degrade the node");
    }

    @Test
    void theLastBlockInsideTheRetentionIsStillPoppable() {
        ChainEngine engine = Node.fresh().boot();
        mine(engine, 3 * RETAIN);

        pop(engine, RETAIN);
        assertNextPopIsRefused(engine);
    }

    /**
     * A reorg window pops everything it applied, however long: 30 peer blocks over a retention of
     * 10, popped from a tip that is 30 heights above the fork. Below the fork the engine's own
     * retention is still what it was when the window opened, so exactly {@value #RETAIN} more pops
     * succeed and the next is refused — the floor did not move with the window's tip.
     */
    @Test
    void aReorgWindowPopsEverythingItAppliedThenStopsWhereTheRetentionDid() {
        Node peerStores = Node.fresh();
        ChainEngine peer = peerStores.boot();
        mine(peer, 5 * RETAIN);                       // heights 2..51

        ChainEngine local = Node.fresh().boot();
        for (long h = 2; h <= 2 * RETAIN + 1; h++) {  // heights 2..21, window closed: prunes run
            assertEquals(ExecutionStatus.SUCCESS, local.addBlock(peer.blockAt(h)));
        }
        long forkTip = local.height();

        assertTrue(local.beginReorgWindow());
        try {
            for (long h = forkTip + 1; h <= peer.height(); h++) {
                assertEquals(ExecutionStatus.SUCCESS, local.addValidatedBody(peer.blockAt(h)));
            }
            assertEquals(peer.height(), local.height());

            pop(local, 3 * RETAIN);                   // all of the window, three times the retention
            assertEquals(forkTip, local.height());
            pop(local, RETAIN);                       // and the retention the node held before it
            assertNextPopIsRefused(local);
        } finally {
            local.endReorgWindow();
        }
    }

    @Test
    void aRestartedNodeKeepsOnlyWhatItsStoresPromise() {
        Node stores = Node.fresh();
        mine(stores.boot(), 3 * RETAIN);

        ChainEngine restarted = stores.boot();

        pop(restarted, RETAIN);
        assertNextPopIsRefused(restarted);
    }

    /**
     * The retention floor is the engine's own memory, so on a node whose stores lost a root it
     * knows nothing of (a snapshot-bootstrapped node never held its history) the missing state
     * root is the only evidence: the very first pop, well inside the floor, must refuse.
     */
    @Test
    void aMissingStateRootRefusesAPopTheFloorWouldAllow() {
        Node stores = Node.fresh();
        mine(stores.boot(), 3 * RETAIN);
        ChainEngine restarted = stores.boot();

        stores.roots().deleteRoot(restarted.height() - 1);

        assertNextPopIsRefused(restarted);
    }

    /**
     * The floor is only ever raised: when the chain shrinks and regrows, the prune that follows
     * runs with a lower cutoff than an earlier one, and lowering the floor to it would let a pop
     * reach heights whose journals were already dropped.
     */
    @Test
    void theRetentionFloorNeverFallsWhenTheChainShrinksAndRegrows() {
        ChainEngine engine = Node.fresh().boot();
        mine(engine, 3 * RETAIN);                     // tip 31, floor 21

        pop(engine, RETAIN / 2);                      // tip 26
        mine(engine, 1);                              // tip 27, whose own prune cutoff is only 17

        pop(engine, 6);                               // down to 21, the floor, still held
        assertNextPopIsRefused(engine);
    }

    /**
     * A restart must not forget a floor the tip has shrunk below: the stores pruned against the
     * highest tip they saw, not the one the node restarts at. Tip 31 (floor 21) cut back to 24 —
     * what an adopted shorter branch, or a restart inside a reorg window, leaves — then booted
     * again over the same stores. A floor booted from the height alone (24 - 10 = 14) would let a
     * reorg pop heights 21..15, whose ledger and contract journals the prune at 31 already dropped.
     */
    @Test
    void aRestartAfterTheTipShrankKeepsTheFloorThePrunesReached() {
        Node stores = Node.fresh();
        ChainEngine engine = stores.boot();
        mine(engine, 3 * RETAIN);                     // tip 31, floor 21
        pop(engine, 7);                               // tip 24, the floor stays at 21

        ChainEngine restarted = stores.boot();

        assertTrue(restarted.canPop(3), "heights 22..24 are held");
        assertFalse(restarted.canPop(4), "height 21 is the floor the prunes reached before the restart");
        pop(restarted, 3);
        assertNextPopIsRefused(restarted);
    }

    @Test
    void canPopAnswersWhatPopBlockWouldDoWithoutPoppingAnything() {
        ChainEngine engine = Node.fresh().boot();
        mine(engine, 3 * RETAIN);                     // tip 31, floor 21
        long tip = engine.height();
        byte[] root = engine.stateRoot();

        assertTrue(engine.canPop(0), "popping nothing is always possible");
        assertTrue(engine.canPop(RETAIN), "heights 22..31 are held");
        assertFalse(engine.canPop(RETAIN + 1), "height 21 is the floor itself");
        assertFalse(engine.canPop(tip), "genesis is never popped");
        assertEquals(tip, engine.height());
        assertArrayEquals(root, engine.stateRoot());

        pop(engine, RETAIN / 2);                      // tip 26, the floor stays at 21
        assertTrue(engine.canPop(RETAIN / 2), "heights 22..26 are held");
        assertFalse(engine.canPop(RETAIN / 2 + 1),
            "the answer reads the floor, not a depth from the tip: 6 is inside maxReorgDepth, height 21 is not held");
    }

    @Test
    void canPopRefusesWhereOnlyTheStateRootIsMissing() {
        Node stores = Node.fresh();
        mine(stores.boot(), 3 * RETAIN);
        ChainEngine restarted = stores.boot();

        stores.roots().deleteRoot(restarted.height() - 3);

        assertTrue(restarted.canPop(2));
        assertFalse(restarted.canPop(3), "popping height tip-2 needs the root at tip-3");
    }

    /** A {@link PeerSource} reading straight from an engine, noting what a reorg asks of it. */
    private static final class CountingPeer implements PeerSource {
        private final ChainEngine engine;
        private final ChainEngine local;
        final AtomicInteger bodyFetches = new AtomicInteger();
        volatile boolean windowSeenOpen;

        CountingPeer(ChainEngine engine, ChainEngine local) {
            this.engine = engine;
            this.local = local;
        }

        private void probe() {
            windowSeenOpen |= local.isReorgInProgress();
        }

        public long height() { return engine.height(); }
        public BigInteger totalWork() { return engine.totalWork(); }
        public SHA256Hash blockHash(long h) { probe(); return engine.blockAt(h).hash(); }
        public List<Block> blocks(long start, long end) {
            probe();
            bodyFetches.incrementAndGet();
            List<Block> out = new ArrayList<>();
            for (long h = start; h <= Math.min(end, engine.height()); h++) {
                out.add(engine.blockAt(h));
            }
            return out;
        }
        public List<BlockHeader> headers(long start, long end) {
            probe();
            List<BlockHeader> out = new ArrayList<>();
            for (long h = start; h <= Math.min(end, engine.height()); h++) {
                out.add(engine.headerAt(h));
            }
            return out;
        }
    }

    private record Shrunk(ChainEngine local, CountingPeer peer) {}

    /**
     * A node whose tip has shrunk below an earlier retention floor, facing a heavier peer branch.
     * Both chains share heights up to {@code forkHeight}; the local node mined on to 31 (floor 21)
     * and was then cut back to 24 — what adopting a heavier but SHORTER branch leaves behind. A fork
     * at 20 is then only 4 deep, well inside {@code maxReorgDepth}, yet its pops need the undo data
     * of height 21, which the stores no longer promise. The peer then mined 12 blocks above the fork
     * — more work than the local blocks above it, so the branch would win if it could be applied.
     */
    private Shrunk shrunkNodeFacingAHeavierPeer(long forkHeight) {
        ChainEngine peer = Node.fresh().boot();
        mine(peer, (int) forkHeight - 1);             // heights 2..fork
        ChainEngine local = Node.fresh().boot();
        for (long h = 2; h <= forkHeight; h++) {
            assertEquals(ExecutionStatus.SUCCESS, local.addBlock(peer.blockAt(h)));
        }
        mine(local, 3 * RETAIN + 1 - (int) forkHeight); // on to 31: the floor is 21
        pop(local, 7);                                // tip 24, the floor stays at 21
        mine(peer, 12);
        return new Shrunk(local, new CountingPeer(peer, local));
    }

    private static void assertRefusedBeforeTheFirstPop(Shrunk scenario,
                                                       Function<PeerSource, ChainSynchronizer.Result> sync) {
        ChainEngine local = scenario.local();
        long height = local.height();
        var tip = local.tipHash();
        var work = local.totalWork();
        byte[] root = local.stateRoot();

        assertEquals(ChainSynchronizer.Result.REORG_TOO_DEEP, sync.apply(scenario.peer()));

        assertEquals(height, local.height());
        assertEquals(tip, local.tipHash());
        assertEquals(work, local.totalWork());
        assertArrayEquals(root, local.stateRoot());
        assertEquals(0, scenario.peer().bodyFetches.get(), "no body is fetched for a reorg that cannot be completed");
        assertFalse(scenario.peer().windowSeenOpen, "the reorg window never opened");
        assertFalse(local.isReorgInProgress());
        assertFalse(local.isDegraded());
    }

    @Test
    void theHeaderPathRefusesAReorgItsPopsCannotCompleteBeforeThePopsBegin() {
        Shrunk scenario = shrunkNodeFacingAHeavierPeer(20);

        assertRefusedBeforeTheFirstPop(scenario, new HeaderSynchronizer(scenario.local())::syncFrom);
    }

    @Test
    void theBlockPathRefusesAReorgItsPopsCannotCompleteBeforeThePopsBegin() {
        Shrunk scenario = shrunkNodeFacingAHeavierPeer(20);

        assertRefusedBeforeTheFirstPop(scenario, new ChainSynchronizer(scenario.local())::syncFrom);
    }

    @Test
    void theHeaderPathStillReorgsToTheLowestForkTheFloorAllows() {
        Shrunk scenario = shrunkNodeFacingAHeavierPeer(21);

        assertEquals(ChainSynchronizer.Result.REORGED,
            new HeaderSynchronizer(scenario.local()).syncFrom(scenario.peer()));
        assertEquals(scenario.peer().engine.tipHash(), scenario.local().tipHash());
    }

    @Test
    void theBlockPathStillReorgsToTheLowestForkTheFloorAllows() {
        Shrunk scenario = shrunkNodeFacingAHeavierPeer(21);

        assertEquals(ChainSynchronizer.Result.REORGED,
            new ChainSynchronizer(scenario.local()).syncFrom(scenario.peer()));
        assertEquals(scenario.peer().engine.tipHash(), scenario.local().tipHash());
    }
}
