package rhizome.core.blockchain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import rhizome.core.block.Block;
import rhizome.core.block.BlockCodec;
import rhizome.core.block.BlockImpl;
import rhizome.core.block.UncleRef;
import rhizome.crypto.PowAlgorithm;
import rhizome.crypto.SHA256Hash;
import rhizome.core.ledger.InMemoryLedger;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.merkletree.MerkleTree;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.core.transaction.TransactionImpl;

/**
 * Uncle references (GHOST): block preimage/codec, full uncle validation, work
 * weighting, rewards. Lives in the engine's own package so the tests can drive the
 * package-private trusted-restore path ({@link ChainEngine#restoreBlock}, audit F2).
 */
class BlockUnclesTest {

    /** These blocks were never captured by a reorg: the trusted restore gets no proof of work for them. */
    private static final ChainEngine.RestoreProof NO_PROOF = ChainEngine.RestoreProof.NONE;

    private NetworkParameters params;
    private ChainEngine engine;
    private InMemoryLedger ledger;
    private AtomicLong clock;
    private PublicAddress miner;

    @BeforeEach
    void setUp() {
        params = NetworkParameters.testnet().toBuilder()
            .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).minDifficulty(3).build();
        clock = new AtomicLong(1_000_000L);
        miner = PublicAddress.random();
        ledger = new InMemoryLedger();
        LedgerSnapshot snapshot = new LedgerSnapshot("t", 0, params.chainId());
        engine = ChainEngine.boot(params, TestNodeStores.mixing(ledger, new InMemoryChainStore()), snapshot)
            .clock(clock::get)
            .build();
    }

    /** The coinbase (mining fee) recipient of a block. */
    private static PublicAddress minerOf(Block block) {
        return ((TransactionImpl) block.transactions().get(0)).to();
    }

    /** A reference to an orphan, committing its real difficulty and miner address. */
    private static UncleRef ref(BlockImpl orphan) {
        return new UncleRef(orphan.hash(), orphan.difficulty(), minerOf(orphan));
    }

    /** A mined next block on the current tip, carrying the given uncle references. */
    private BlockImpl mineNext(List<UncleRef> uncles) {
        return mineNextFor(engine, uncles);
    }

    /** A mined next block on {@code e}'s tip, carrying the given uncle references. */
    private BlockImpl mineNextFor(ChainEngine e, List<UncleRef> uncles) {
        return mine(e, e.height() + 1, e.tipHash(), uncles, 7, PublicAddress.random());
    }

    /** A mined block at an arbitrary height/parent with a distinguishing salt (for orphans). */
    private BlockImpl mine(ChainEngine e, long height, SHA256Hash parent, List<UncleRef> uncles,
                           int salt, PublicAddress coinbaseTo) {
        var b = (BlockImpl) BlockImpl.builder().id((int) height)
            .timestamp(clock.addAndGet(1000L + salt)).difficulty(e.difficulty())
            .lastBlockHash(parent).uncles(new java.util.ArrayList<>(uncles))
            .supply(SupplyStamp.next(e, height, e.difficulty(), uncles)).build();
        b.addTransaction(Transaction.of(coinbaseTo, new TransactionAmount(params.miningReward(height))));
        var tree = new MerkleTree();
        tree.setItems(b.transactions());
        b.merkleRoot(tree.getRootHash());
        b.nonce(Miner.mineNonce(b.hash(), b.difficulty(), params.powAlgorithm()));
        return b;
    }

    /** Registers an orphan sibling of the current tip (forks from the tip's parent). */
    private BlockImpl registerOrphanSiblingOfTip() {
        return registerOrphanSiblingOfTip(PublicAddress.random());
    }

    private BlockImpl registerOrphanSiblingOfTip(PublicAddress orphanMiner) {
        long tipHeight = engine.height();
        SHA256Hash grandparent = engine.blockAt(tipHeight - 1).hash();
        BlockImpl orphan = mine(engine, tipHeight, grandparent, List.of(), 500, orphanMiner);
        engine.registerOrphan(orphan);
        return orphan;
    }

    @Test
    void restoreBlockRecoversANephewWhoseUncleIsMissingFromThePool() {
        // audit V5: the restore half of a rejected reorg must re-add our own canonical block even when
        // the bounded orphan pool no longer holds a referenced uncle — a hostile peer can spray cheap
        // siblings to evict it, then force the failed reorg, turning a lost race into a forced full
        // resync. A second engine that shares the chain prefix but never saw the orphan stands in for
        // that churned pool: addBlock rejects the nephew (uncle unknown) but restoreBlock trusts the
        // committed refs (work and rewards derive from them) and recovers it.
        engine.addBlock(mineNext(List.of()));                 // height 2
        BlockImpl orphan = registerOrphanSiblingOfTip();      // orphan sibling at height 2
        PublicAddress uncleMiner = ((TransactionImpl) orphan.transactions().get(0)).to();
        BlockImpl nephew = mineNext(List.of(ref(orphan)));    // height 3 referencing the orphan
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(nephew));

        InMemoryLedger bLedger = new InMemoryLedger();
        ChainEngine b = ChainEngine.boot(
                params,
                TestNodeStores.mixing(bLedger, new InMemoryChainStore()),
                new LedgerSnapshot("t", 0, params.chainId()))
            .clock(clock::get)
            .build();
        assertEquals(ExecutionStatus.SUCCESS, b.addBlock(engine.blockAt(2))); // replay the shared prefix

        // The orphan was never registered on b, so full validation cannot find it...
        assertEquals(ExecutionStatus.INVALID_UNCLES, b.addBlock(nephew));
        // ...but restoreBlock trusts the already-validated refs and recovers the suffix.
        assertEquals(ExecutionStatus.SUCCESS, b.restoreBlock(nephew, NO_PROOF));
        assertEquals(3, b.height());
        // The uncle miner was still paid from the committed reference (reward is ref-derived, not
        // pool-derived), so the restore is exact, not a work/reward-losing shortcut.
        assertTrue(balanceOf(bLedger, uncleMiner) > 0L,
            "uncle reward must be applied from the committed reference on restore");
    }

    @Test
    void restoreBlockStillEnforcesStructuralUncleBounds() {
        // audit F2: the trusted-restore path skips the orphan-POOL checks (audit V5) but must still
        // enforce the pool-free STRUCTURAL bounds the committed refs carry on their own — count cap,
        // distinctness and minDifficulty <= ref.difficulty() <= block.difficulty(). Otherwise a
        // fabricated block fed to the trusted path could mint uncle+nephew rewards and poison
        // totalWork beyond anything a normal addBlock would accept.
        engine.addBlock(mineNext(List.of()));                 // height 2
        BlockImpl orphan = registerOrphanSiblingOfTip();      // orphan sibling at height 2

        InMemoryLedger bLedger = new InMemoryLedger();
        ChainEngine b = ChainEngine.boot(
                params,
                TestNodeStores.mixing(bLedger, new InMemoryChainStore()),
                new LedgerSnapshot("t", 0, params.chainId()))
            .clock(clock::get)
            .build();
        assertEquals(ExecutionStatus.SUCCESS, b.addBlock(engine.blockAt(2))); // shared prefix

        UncleRef good = ref(orphan);
        // Inflated: a ref claiming more difficulty than the nephew block itself carries.
        assertEquals(ExecutionStatus.INVALID_UNCLES, b.restoreBlock(mineNextFor(b,
            List.of(new UncleRef(orphan.hash(), b.difficulty() + 1, minerOf(orphan)))), NO_PROOF));
        // Worthless: a ref below minDifficulty (free "work").
        assertEquals(ExecutionStatus.INVALID_UNCLES, b.restoreBlock(mineNextFor(b,
            List.of(new UncleRef(orphan.hash(), params.minDifficulty() - 1, minerOf(orphan)))), NO_PROOF));
        // Duplicated: the same uncle credited twice.
        assertEquals(ExecutionStatus.INVALID_UNCLES, b.restoreBlock(mineNextFor(b, List.of(good, good)), NO_PROOF));
        // Over the count cap (maxUnclesPerBlock = 2).
        assertEquals(ExecutionStatus.INVALID_UNCLES, b.restoreBlock(mineNextFor(b,
            List.of(good,
                new UncleRef(SHA256Hash.random(), params.minDifficulty(), PublicAddress.random()),
                new UncleRef(SHA256Hash.random(), params.minDifficulty(), PublicAddress.random()))), NO_PROOF));
        // The honest restore still succeeds afterwards — the bounds reject only what addBlock would.
        assertEquals(ExecutionStatus.SUCCESS, b.restoreBlock(mineNextFor(b, List.of(good)), NO_PROOF));
        assertEquals(3, b.height());
    }

    @Test
    void unclesCommitToTheHashAndRoundTripThroughTheCodec() {
        UncleRef u = new UncleRef(SHA256Hash.random(), 5, PublicAddress.random());
        BlockImpl withUncle = mineNext(List.of(u));
        BlockImpl without = mineNext(List.of());
        assertNotEquals(without.hash(), withUncle.hash()); // committed to the hash

        Block decoded = BlockCodec.decode(BlockCodec.encode(withUncle));
        assertEquals(List.of(u), decoded.uncles());
        assertEquals(withUncle.hash(), decoded.hash());
    }

    @Test
    void acceptsBlockReferencingAKnownValidOrphanUncle() {
        engine.addBlock(mineNext(List.of())); // height 2
        BlockImpl orphan = registerOrphanSiblingOfTip(); // orphan at height 2, forks from genesis
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(mineNext(List.of(ref(orphan))))); // height 3
        assertEquals(3, engine.height());
    }

    @Test
    void selectUnclesReturnsEligibleOrphansAndAssembledBlockIsAccepted() {
        engine.addBlock(mineNext(List.of())); // height 2
        BlockImpl orphan = registerOrphanSiblingOfTip(); // orphan at height 2

        List<UncleRef> picked = engine.selectUncles();
        assertEquals(1, picked.size());
        assertEquals(orphan.hash(), picked.get(0).hash());
        assertEquals(orphan.difficulty(), picked.get(0).difficulty());
        assertEquals(minerOf(orphan), picked.get(0).miner());

        // A block carrying exactly the selection is accepted.
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(mineNext(picked)));
        assertEquals(3, engine.height());
        // Once referenced, the orphan is no longer offered for the next block.
        assertTrue(engine.selectUncles().isEmpty());
    }

    @Test
    void uncleMinerIsPaidAndTheRewardIsReversedOnPop() {
        engine.addBlock(mineNext(List.of())); // height 2
        PublicAddress uncleMiner = PublicAddress.random();
        BlockImpl orphan = registerOrphanSiblingOfTip(uncleMiner); // orphan at height 2

        long before = balance(uncleMiner);
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(mineNext(List.of(ref(orphan))))); // height 3
        assertEquals(before + params.uncleReward(3), balance(uncleMiner));

        engine.popBlock(); // reversal must return the uncle miner to its prior balance
        assertEquals(before, balance(uncleMiner));
    }

    @Test
    void uncleWorkIsAddedToTheChainWeight() {
        engine.addBlock(mineNext(List.of())); // height 2
        BlockImpl plain = mineNext(List.of()); // height 3, no uncle
        BigInteger before = engine.totalWork();
        BlockImpl orphan = registerOrphanSiblingOfTip(); // orphan at height 2
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(mineNext(List.of(ref(orphan))))); // height 3 w/ uncle

        // The uncle-bearing tip weighs its own block work plus the uncle's 2^difficulty.
        BigInteger blockWork = BigInteger.TWO.pow(plain.difficulty());
        BigInteger uncleWork = BigInteger.TWO.pow(orphan.difficulty());
        assertEquals(before.add(blockWork).add(uncleWork), engine.totalWork());
    }

    @Test
    void baseWorkExcludesUncleWorkThatTotalWorkIncludes() {
        // The reorg PREFILTER now ranks branches by baseWork() (Σ 2^difficulty, no uncle term), the
        // same metric as the base-only ADOPTION gate — so heavy local uncle work can no longer make a
        // node refuse to even look at a base-heavier peer, the deadlock the two-metric mismatch caused
        // (audit 5th-pass, reorg-gate metric). baseWork must count only own-block work; totalWork adds
        // the validated uncle weight on top; both must revert exactly on pop.
        engine.addBlock(mineNext(List.of())); // height 2
        BlockImpl orphan = registerOrphanSiblingOfTip();
        BigInteger baseBefore = engine.baseWork();
        BigInteger totalBefore = engine.totalWork();
        assertEquals(baseBefore, totalBefore, "no uncles yet -> base == total");

        BlockImpl tip = mineNext(List.of(ref(orphan))); // height 3 with an uncle
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(tip));
        BigInteger blockWork = BigInteger.TWO.pow(tip.difficulty());
        BigInteger uncleWork = BigInteger.TWO.pow(orphan.difficulty());
        assertEquals(baseBefore.add(blockWork), engine.baseWork(), "base gains only own-block work");
        assertEquals(totalBefore.add(blockWork).add(uncleWork), engine.totalWork(), "total adds uncle work");
        assertTrue(engine.baseWork().compareTo(engine.totalWork()) < 0, "uncle work lives only in total");

        engine.popBlock();
        assertEquals(baseBefore, engine.baseWork(), "base work reverts on pop");
        assertEquals(totalBefore, engine.totalWork(), "total work reverts on pop");
    }

    @Test
    void uncleWorkSurvivesPopAndRebuild() {
        engine.addBlock(mineNext(List.of())); // height 2
        BlockImpl orphan = registerOrphanSiblingOfTip();
        engine.addBlock(mineNext(List.of(ref(orphan)))); // height 3 with uncle
        BigInteger withUncle = engine.totalWork();

        engine.popBlock(); // drop height 3
        assertEquals(2, engine.height());
        // Re-add the same shape; the uncle work must return identically.
        engine.registerOrphan(orphan);
        engine.addBlock(mineNext(List.of(ref(orphan))));
        assertEquals(withUncle, engine.totalWork());
    }

    @Test
    void rejectsUncleWithInflatedDifficulty() {
        engine.addBlock(mineNext(List.of())); // height 2
        BlockImpl orphan = registerOrphanSiblingOfTip();
        // Claim a higher difficulty than the orphan actually has: work inflation.
        UncleRef inflated = new UncleRef(orphan.hash(), orphan.difficulty() + 10, minerOf(orphan));
        assertEquals(ExecutionStatus.INVALID_UNCLES, engine.addBlock(mineNext(List.of(inflated))));
        assertEquals(2, engine.height());
    }

    @Test
    void rejectsUncleWithForgedMiner() {
        engine.addBlock(mineNext(List.of())); // height 2
        BlockImpl orphan = registerOrphanSiblingOfTip();
        // Redirect the reward to an address that did not mine the orphan.
        UncleRef forged = new UncleRef(orphan.hash(), orphan.difficulty(), PublicAddress.random());
        assertEquals(ExecutionStatus.INVALID_UNCLES, engine.addBlock(mineNext(List.of(forged))));
        assertEquals(2, engine.height());
    }

    @Test
    void rejectsUnknownUncle() {
        engine.addBlock(mineNext(List.of()));
        assertEquals(ExecutionStatus.INVALID_UNCLES,
            engine.addBlock(mineNext(List.of(new UncleRef(SHA256Hash.random(), 3, PublicAddress.random())))));
        assertEquals(2, engine.height());
    }

    @Test
    void blocksOwnPowIsVerifiedBeforeUncleWork() {
        // Audit 5th-pass (uncle-PoW-before-block-PoW DoS): validateUncles runs a memory-hard PoW hash
        // per referenced uncle, and it used to run BEFORE the block's own PoW — so a PoW-free /submit
        // forced up to maxUnclesPerBlock uncle hashes it was never budgeted for (the submitPowGate sizes
        // for one hash/submit). The block's own PoW must be checked first: a block whose own nonce is
        // invalid is rejected as INVALID_NONCE regardless of its uncle list, so no uncle hashing runs.
        engine.addBlock(mineNext(List.of())); // height 2

        // A block that carries an (unknown, would-be-INVALID_UNCLES) uncle AND an invalid own PoW.
        BlockImpl bad = mineNext(List.of(new UncleRef(SHA256Hash.random(), 3, PublicAddress.random())));
        do { bad.nonce(SHA256Hash.random()); } while (bad.verifyNonce(params.powAlgorithm())); // fails PoW
        // Own-PoW gate fires first -> INVALID_NONCE (before the reorder this returned INVALID_UNCLES).
        assertEquals(ExecutionStatus.INVALID_NONCE, engine.addBlock(bad));
        assertEquals(2, engine.height());
    }

    @Test
    void rejectsUncleThatIsAMainChainBlock() {
        engine.addBlock(mineNext(List.of())); // height 2
        BlockImpl canonical = (BlockImpl) engine.blockAt(2); // the canonical block 2
        engine.registerOrphan(canonical); // even if known, it is on-chain, not an orphan
        assertEquals(ExecutionStatus.INVALID_UNCLES, engine.addBlock(mineNext(List.of(ref(canonical)))));
    }

    @Test
    void rejectsTooManyUncles() {
        assertEquals(ExecutionStatus.INVALID_UNCLES,
            engine.addBlock(mineNext(List.of(
                new UncleRef(SHA256Hash.random(), 3, PublicAddress.random()),
                new UncleRef(SHA256Hash.random(), 3, PublicAddress.random()),
                new UncleRef(SHA256Hash.random(), 3, PublicAddress.random())))));
        assertEquals(1, engine.height());
    }

    @Test
    void rejectsDuplicateUncles() {
        UncleRef u = new UncleRef(SHA256Hash.random(), 3, PublicAddress.random());
        assertEquals(ExecutionStatus.INVALID_UNCLES, engine.addBlock(mineNext(List.of(u, u))));
    }

    @Test
    void unclelessBlocksAreAcceptedAndHashUnchanged() {
        BlockImpl a = mineNext(List.of());
        assertTrue(a.uncles().isEmpty());
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(a));
    }

    private long balance(PublicAddress a) {
        return ledger.hasWallet(a) ? ledger.getWalletValue(a).amount() : 0L;
    }

    private static long balanceOf(InMemoryLedger l, PublicAddress a) {
        return l.hasWallet(a) ? l.getWalletValue(a).amount() : 0L;
    }

    /** A mined block at an explicit difficulty (so an orphan can fall below the nephew's). */
    private static BlockImpl mineAt(ChainEngine e, NetworkParameters p, AtomicLong clk, long height,
                                    SHA256Hash parent, List<UncleRef> uncles, int salt,
                                    PublicAddress coinbaseTo, int difficulty) {
        var b = (BlockImpl) BlockImpl.builder().id((int) height)
            .timestamp(clk.addAndGet(1000L + salt)).difficulty(difficulty)
            .lastBlockHash(parent).uncles(new java.util.ArrayList<>(uncles))
            .supply(SupplyStamp.next(e, height, difficulty, uncles)).build();
        b.addTransaction(Transaction.of(coinbaseTo, new TransactionAmount(p.miningReward(height))));
        var tree = new MerkleTree();
        tree.setItems(b.transactions());
        b.merkleRoot(tree.getRootHash());
        b.nonce(Miner.mineNonce(b.hash(), b.difficulty(), p.powAlgorithm()));
        return b;
    }

    /** A mined block with an explicit timestamp (sub-second gaps, for fast retargets). */
    private static BlockImpl mineAtTs(ChainEngine e, NetworkParameters p, long height, SHA256Hash parent,
                                      List<UncleRef> uncles, PublicAddress coinbaseTo,
                                      int difficulty, long ts) {
        var b = (BlockImpl) BlockImpl.builder().id((int) height).timestamp(ts).difficulty(difficulty)
            .lastBlockHash(parent).uncles(new java.util.ArrayList<>(uncles))
            .supply(SupplyStamp.next(e, height, difficulty, uncles)).build();
        b.addTransaction(Transaction.of(coinbaseTo, new TransactionAmount(p.miningReward(height))));
        var tree = new MerkleTree();
        tree.setItems(b.transactions());
        b.merkleRoot(tree.getRootHash());
        b.nonce(Miner.mineNonce(b.hash(), b.difficulty(), p.powAlgorithm()));
        return b;
    }

    /** A difficulty-5 profile with minDifficulty 3, so orphans of difficulty 3..5 are all eligible. */
    private static NetworkParameters spreadParams() {
        return NetworkParameters.testnet().toBuilder()
            .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(5).minDifficulty(3).build();
    }

    /** A chain of height 2 on {@code p}: orphan siblings of the tip are eligible uncles of height 3. */
    private static ChainEngine spreadEngine(NetworkParameters p, AtomicLong clk) {
        ChainEngine eng = ChainEngine.boot(
                p, TestNodeStores.inMemory(), new LedgerSnapshot("t", 0, p.chainId()))
            .clock(clk::get)
            .build();
        assertEquals(ExecutionStatus.SUCCESS, eng.addBlock(mineAt(eng, p, clk, 2, eng.tipHash(),
            List.of(), 7, PublicAddress.random(), eng.difficulty())));
        return eng;
    }

    /** A mined, NOT yet registered orphan sibling of the tip, at the given difficulty. */
    private static BlockImpl siblingOfTip(ChainEngine eng, NetworkParameters p, AtomicLong clk,
                                          int difficulty) {
        return mineAt(eng, p, clk, eng.height(), eng.blockAt(eng.height() - 1).hash(), List.of(), 500,
            PublicAddress.random(), difficulty);
    }

    /**
     * UNCLE-11: when more orphans are eligible than the block may carry, the producer keeps the
     * heaviest ones. The old pool-order truncation let two floor-difficulty orphans registered
     * first take both slots (maxUnclesPerBlock = 2) ahead of the honest, harder ones.
     */
    @Test
    void selectUnclesKeepsTheHeaviestEligibleOrphansWhenMoreThanTheCapQualify() {
        NetworkParameters p = spreadParams();
        AtomicLong clk = new AtomicLong(3_000_000L);
        ChainEngine eng = spreadEngine(p, clk);

        // The cheap orphans are registered first, so pool order puts them ahead of the heavy ones.
        BlockImpl light1 = siblingOfTip(eng, p, clk, 3);
        BlockImpl light2 = siblingOfTip(eng, p, clk, 3);
        BlockImpl mid = siblingOfTip(eng, p, clk, 4);
        BlockImpl heavy = siblingOfTip(eng, p, clk, 5);
        for (BlockImpl orphan : List.of(light1, light2, mid, heavy)) {
            eng.registerOrphan(orphan);
        }

        assertEquals(List.of(heavy.hash(), mid.hash()),
            eng.selectUncles().stream().map(UncleRef::hash).toList(),
            "the two heaviest eligible orphans, heaviest first, not the first two in pool order");
    }

    /**
     * UNCLE-11: equal work is ordered by hash ascending, so the selection is a pure function of the
     * eligible set. The orphans are registered largest-hash first, which is exactly the order a
     * pool-order truncation would follow.
     */
    @Test
    void selectUnclesBreaksEqualDifficultyTiesByHashNotByPoolOrder() {
        NetworkParameters p = spreadParams();
        AtomicLong clk = new AtomicLong(3_000_000L);
        ChainEngine eng = spreadEngine(p, clk);

        List<BlockImpl> tied = new java.util.ArrayList<>(List.of(
            siblingOfTip(eng, p, clk, 5), siblingOfTip(eng, p, clk, 5), siblingOfTip(eng, p, clk, 5)));
        tied.sort(java.util.Comparator.comparing(BlockImpl::hash));
        for (BlockImpl orphan : tied.reversed()) {
            eng.registerOrphan(orphan);
        }

        assertEquals(List.of(tied.get(0).hash(), tied.get(1).hash()),
            eng.selectUncles().stream().map(UncleRef::hash).toList(),
            "a tie straddling the cap keeps the smallest hashes, in hash order");
    }

    /**
     * UNCLE-11: the selection is a producer choice, not a validation rule. A block carrying any
     * valid subset, here the two lightest of four eligible orphans, is still accepted.
     */
    @Test
    void aBlockCarryingALighterUncleSelectionStillValidates() {
        NetworkParameters p = spreadParams();
        AtomicLong clk = new AtomicLong(3_000_000L);
        ChainEngine eng = spreadEngine(p, clk);

        BlockImpl light1 = siblingOfTip(eng, p, clk, 3);
        BlockImpl light2 = siblingOfTip(eng, p, clk, 3);
        BlockImpl mid = siblingOfTip(eng, p, clk, 4);
        BlockImpl heavy = siblingOfTip(eng, p, clk, 5);
        for (BlockImpl orphan : List.of(light1, light2, mid, heavy)) {
            eng.registerOrphan(orphan);
        }
        assertEquals(List.of(heavy.hash(), mid.hash()),
            eng.selectUncles().stream().map(UncleRef::hash).toList());

        List<UncleRef> lighter = List.of(ref(light1), ref(light2));
        assertEquals(ExecutionStatus.SUCCESS, eng.addBlock(mineAt(eng, p, clk, 3, eng.tipHash(),
            lighter, 7, PublicAddress.random(), eng.difficulty())));
        assertEquals(3, eng.height());
    }

    /**
     * L19 lock: the difficulty threshold {@code selectUncles} applies is the tip's difficulty AT
     * THE CALL — precisely the value that becomes an explicit parameter when the GHOST cluster
     * moves out of the engine. An orphan one bit harder than the old tip must become offerable
     * the moment a retarget raises the tip's difficulty past it; a selection reading a stale
     * (pre-retarget) value would keep excluding it, and would pass every fixed-difficulty test.
     */
    @Test
    void selectUnclesUsesTheTipDifficultyOfTheMoment() {
        NetworkParameters p = NetworkParameters.testnet().toBuilder()
            .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(4).minDifficulty(4).maxDifficulty(64)
            .difficultyLookback(10).desiredBlockTimeSec(1).minBlockTimeSec(0)
            .maxFutureBlockTimeSec(1_000_000).build();
        AtomicLong clk = new AtomicLong(10_000_000L);
        ChainEngine eng = ChainEngine.boot(
                p,
                TestNodeStores.inMemory(),
                new LedgerSnapshot("t", 0, p.chainId()))
            .clock(clk::get)
            .build();

        // Fill the first window fast (1 ms apart) but stop one block short of the boundary:
        // difficulty is still the genesis 4.
        for (long ts = 1; eng.height() < 9; ts++) {
            assertEquals(ExecutionStatus.SUCCESS, eng.addBlock(mineAtTs(eng, p, eng.height() + 1,
                eng.tipHash(), List.of(), PublicAddress.random(), eng.difficulty(), ts)));
        }
        assertEquals(4, eng.difficulty());

        // An orphan one bit harder than the tip is NOT offerable while the tip sits at 4...
        BlockImpl tooHard = mineAt(eng, p, clk, 9, eng.blockAt(8).hash(), List.of(), 500,
            PublicAddress.random(), 5);
        eng.registerOrphan(tooHard);
        assertTrue(eng.selectUncles().isEmpty(),
            "one bit above the tip's difficulty must not be offered");

        // ...and the block closing the first retarget window raises the tip's difficulty past
        // it, so the SAME orphan becomes offerable without re-registration.
        assertEquals(ExecutionStatus.SUCCESS, eng.addBlock(mineAtTs(eng, p, 10, eng.tipHash(),
            List.of(), PublicAddress.random(), eng.difficulty(), 10)));
        assertTrue(eng.difficulty() > 5, "the fast window must have raised difficulty past the orphan");

        // One bit above the RAISED tip difficulty stays excluded: the upper bound tracks the
        // same moment-of-call value.
        BlockImpl stillTooHard = mineAt(eng, p, clk, 10, eng.blockAt(9).hash(), List.of(), 600,
            PublicAddress.random(), eng.difficulty() + 1);
        eng.registerOrphan(stillTooHard);

        List<UncleRef> picked = eng.selectUncles();
        assertEquals(List.of(tooHard.hash()), picked.stream().map(UncleRef::hash).toList(),
            "only orphans within [minDifficulty, tip difficulty] at call time are offered");
    }

    /**
     * Security regression: payUncleRewards scales each uncle/nephew reward to the uncle's proven
     * work (base >>> deficit, audit C1), so the pop MUST reverse the same scaled amount. Reverting
     * the flat base over-subtracted on every reorg touching a sub-difficulty uncle, throwing
     * LedgerException mid-revert (corrupt ledger) or silently destroying coins and forking the
     * state root. This exercises a genuine deficit (>0), which the deficit-0 tests above never hit.
     */
    @Test
    void subDifficultyUncleRewardIsScaledAndExactlyReversedOnPop() {
        NetworkParameters p = NetworkParameters.testnet().toBuilder()
            .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(5).minDifficulty(3).build();
        AtomicLong clk = new AtomicLong(2_000_000L);
        InMemoryLedger led = new InMemoryLedger();
        ChainEngine eng = ChainEngine.boot(
                p,
                TestNodeStores.mixing(led, new InMemoryChainStore()),
                new LedgerSnapshot("t", 0, p.chainId()))
            .clock(clk::get)
            .build();

        // height 2 at difficulty 5
        eng.addBlock(mineAt(eng, p, clk, eng.height() + 1, eng.tipHash(), List.of(), 7,
            PublicAddress.random(), eng.difficulty()));

        // A sub-difficulty (3) orphan sibling of the tip: deficit vs the difficulty-5 nephew.
        PublicAddress uncleMiner = PublicAddress.random();
        SHA256Hash grandparent = eng.blockAt(eng.height() - 1).hash();
        BlockImpl orphan = mineAt(eng, p, clk, eng.height(), grandparent, List.of(), 500, uncleMiner, 3);
        eng.registerOrphan(orphan);

        long nephewHeight = eng.height() + 1;
        int deficit = eng.difficulty() - orphan.difficulty(); // 5 - 3 = 2
        long scaledUncle = p.uncleReward(nephewHeight) >>> deficit;
        long scaledNephew = p.nephewReward(nephewHeight) >>> deficit;
        // The scaling must genuinely reduce the reward, else this test could not distinguish the bug.
        assertTrue(scaledUncle > 0 && scaledUncle < p.uncleReward(nephewHeight));

        long uncleBefore = balanceOf(led, uncleMiner);
        UncleRef uref = new UncleRef(orphan.hash(), orphan.difficulty(), uncleMiner);
        PublicAddress nephewMiner = PublicAddress.random();
        assertEquals(ExecutionStatus.SUCCESS, eng.addBlock(mineAt(eng, p, clk, nephewHeight, eng.tipHash(),
            List.of(uref), 7, nephewMiner, eng.difficulty())));
        assertEquals(uncleBefore + scaledUncle, balanceOf(led, uncleMiner));
        assertEquals(p.miningReward(nephewHeight) + scaledNephew, balanceOf(led, nephewMiner));

        // The pop must reverse EXACTLY the scaled amounts; the flat-base revert threw or corrupted.
        eng.popBlock();
        assertEquals(uncleBefore, balanceOf(led, uncleMiner));
        assertEquals(0L, balanceOf(led, nephewMiner));
    }
}
