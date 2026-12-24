package rhizome.adversarial;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static rhizome.crypto.Crypto.generateKeyPairTyped;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import rhizome.core.block.BlockImpl;
import rhizome.core.blockchain.ChainEngine;
import rhizome.core.blockchain.ChainEngineTestAccess;
import rhizome.core.blockchain.ChainStore;
import rhizome.core.blockchain.InMemoryChainStore;
import rhizome.core.blockchain.Miner;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.blockchain.SupplyStamp;
import rhizome.core.blockchain.TestNodeStores;
import rhizome.core.box.Box;
import rhizome.core.box.BoxPayload;
import rhizome.core.box.BoxRegister;
import rhizome.core.box.BoxStore;
import rhizome.core.box.DefaultBoxProcessor;
import rhizome.core.box.InMemoryBoxStore;
import rhizome.core.common.StoreWriteException;
import rhizome.core.ledger.InMemoryLedger;
import rhizome.core.ledger.Ledger;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.merkletree.MerkleTree;
import rhizome.core.state.InMemoryRootStore;
import rhizome.core.state.InMemorySmtNodeStore;
import rhizome.core.state.RootStore;
import rhizome.core.state.SmtNodeStore;
import rhizome.core.state.StateAccumulator;
import rhizome.core.token.DefaultTokenProcessor;
import rhizome.core.token.InMemoryTokenStore;
import rhizome.core.token.TokenMeta;
import rhizome.core.token.TokenPayload;
import rhizome.core.token.TokenStore;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.core.transaction.TransactionImpl;
import rhizome.core.transaction.TransactionKind;
import rhizome.crypto.PowAlgorithm;
import rhizome.crypto.SHA256Hash;

/**
 * Attacks on the commit sequence of {@code addBlock}: what a rejected or failing block may leave
 * behind in the peripheral stores. In-memory stores, so the failure injection is deterministic.
 */
class CommitFailureAttackTest {

    private static final int REORG_DEPTH = 10;

    private NetworkParameters params;
    private StateAccumulator accumulator;
    private ChainEngine engine;
    private AtomicLong clock;
    private PublicAddress miner;
    /** Whether an injected fault is a store refusing a write (a full disk), or any other exception. */
    private boolean faultsAreRefusedWrites;
    /** Whether the injected store faults are JVM errors rather than exceptions. */
    private boolean faultsAreErrors;
    /** When set, the one object every injected fault throws, as the JVM does once memory is short. */
    private OutOfMemoryError theOnlyError;

    @BeforeEach
    void setUp() {
        params = NetworkParameters.testnet().toBuilder()
            .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).minDifficulty(3)
            .maxReorgDepth(REORG_DEPTH).build();
        accumulator = new StateAccumulator(new InMemorySmtNodeStore(), new InMemoryRootStore(), REORG_DEPTH);
        clock = new AtomicLong(1_000_000L);
        miner = PublicAddress.random();
        engine = bootOver(new InMemoryLedger(), new InMemoryChainStore());
    }

    private ChainEngine bootOver(Ledger ledger, ChainStore chain) {
        var snapshot = new LedgerSnapshot("t", 0, params.chainId());
        snapshot.put(PublicAddress.of(generateKeyPairTyped().publicKey()), new TransactionAmount(1_000_000L));
        return ChainEngine.boot(params, TestNodeStores.mixing(ledger, chain), snapshot)
            .clock(clock::get).stateAccumulator(accumulator).build();
    }

    /** A coinbase-only block on the tip, state root stamped, mined. */
    private BlockImpl mine() {
        long height = engine.height() + 1;
        var b = (BlockImpl) BlockImpl.builder().id((int) height).timestamp(clock.addAndGet(1000))
            .difficulty(engine.difficulty()).lastBlockHash(engine.tipHash())
            .supply(SupplyStamp.next(engine, height, engine.difficulty())).build();
        b.addTransaction(Transaction.of(miner, new TransactionAmount(params.miningReward(height))));
        var tree = new MerkleTree();
        tree.setItems(b.transactions());
        b.merkleRoot(tree.getRootHash());
        engine.stampStateRoot(b);
        b.nonce(Miner.mineNonce(b.hash(), b.difficulty(), params.powAlgorithm()));
        return b;
    }

    /**
     * PERS-08 — Feed a block with a wrong state root exactly at the state-root prune cadence. The
     * accumulator used to prune root(H - maxReorgDepth) inside the commit attempt, before the engine
     * compared the root, so the REJECTED block still deleted a root the reorg window needs and a
     * later reorg of exactly maxReorgDepth died on "no state root recorded". Roots now prune only
     * once a block stands.
     */
    @Test
    void aStateRootRejectionAtThePruneCadenceDoesNotEatTheReorgWindow() {
        // Prune is first due when height - maxReorgDepth reaches PruneCadence.INTERVAL (32).
        while (engine.height() < 32 + REORG_DEPTH - 1) {
            assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(mine()));
        }
        BlockImpl bad = mine();
        bad.stateRoot(SHA256Hash.of(new byte[] {9}));
        bad.nonce(Miner.mineNonce(bad.hash(), bad.difficulty(), params.powAlgorithm()));
        assertEquals(ExecutionStatus.INVALID_STATE_ROOT, engine.addBlock(bad));

        long tip = engine.height();
        for (int i = 0; i < REORG_DEPTH; i++) {
            ChainEngineTestAccess.popBlock(engine); // throws "no state root recorded" pre-fix
        }
        assertEquals(tip - REORG_DEPTH, engine.height());
        assertNotNull(accumulator.rootAt(engine.height()));
        assertArrayEquals(accumulator.rootAt(engine.height()), engine.stateRoot());
    }

    /**
     * PERS-09 — Make the atomic block append fail (disk error, injected store fault) AFTER the
     * executor has committed the block's box state at that height. The box store used to stay at
     * height H with its journal while the chain sat at H-1, so the next valid block at H died on
     * "already has a journal at height H" and the node never advanced. The commit failure now
     * unwinds the domain commits.
     */
    @Test
    void aFailedAppendAfterTheDomainCommitLeavesNoJournalAndTheNextBlockApplies() {
        var pair = generateKeyPairTyped();
        var sender = PublicAddress.of(pair.publicKey());
        var snapshot = new LedgerSnapshot("t", 0, params.chainId());
        snapshot.put(sender, new TransactionAmount(10_000_000L));
        var boxStore = new rhizome.core.box.InMemoryBoxStore();
        var failing = new FailingAppendStore(new InMemoryChainStore());
        accumulator = new StateAccumulator(new InMemorySmtNodeStore(), new InMemoryRootStore(), REORG_DEPTH);
        engine = ChainEngine.boot(params, TestNodeStores.mixing(new InMemoryLedger(), failing), snapshot)
            .clock(clock::get).stateAccumulator(accumulator)
            .boxes(new rhizome.core.box.DefaultBoxProcessor(boxStore, params)).build();

        var tx = rhizome.core.transaction.TransactionImpl.builder().from(sender).to(sender)
            .signingKey(pair.publicKey()).amount(new TransactionAmount(5_000)).fee(new TransactionAmount(0))
            .chainId(params.chainId()).nonce(0).timestamp(clock.get())
            .kind(rhizome.core.transaction.TransactionKind.BOX_CREATE)
            .data(rhizome.core.box.BoxPayload.encodeCreate(
                java.util.List.of(rhizome.core.box.BoxRegister.string("memory"))))
            .gasLimit(0).gasPrice(0).build();
        tx.sign(pair.privateKey());
        BlockImpl block = withTx(tx);

        byte[] rootBefore = engine.stateRoot();
        failing.failNextAppend = true;
        assertThrows(IllegalStateException.class, () -> engine.addBlock(block));
        assertEquals(1, engine.height());
        assertArrayEquals(rootBefore, engine.stateRoot(), "state root unwound with the domains");
        assertNull(boxStore.get(rhizome.core.box.Box.deriveId(sender, 0)), "box commit unwound");

        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(block), "the same block now applies");
        assertEquals(2, engine.height());
    }

    /**
     * PERS-12 — Make ONE state domain's commit throw after an EARLIER domain already committed the
     * same block (a store fault on the token domain after the box domain journaled its mutations).
     * The executor's abort only drops open sessions, so the box domain used to stand at height H
     * with its journal while the chain sat at H-1: the next valid block at H died on "already has a
     * journal" and the node never advanced. The failure now unwinds every domain, and the node is
     * not degraded because the unwind succeeded.
     */
    @Test
    void aDomainCommitFailingAfterAnEarlierDomainCommittedUnwindsBothAndTheBlockLandsOnRetry() {
        var rig = new DomainRig(new InMemoryLedger());
        rig.tokenCommitFails.set(true);

        assertThrows(IllegalStateException.class, () -> engine.addBlock(rig.block));
        rig.assertPreBlockState();

        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(rig.block), "the same block now applies");
        assertEquals(2, engine.height());
        assertNotNull(rig.boxStore.get(rig.boxId), "control: the box commit is real once the block stands");
        assertNotNull(engine.tokenMeta(rig.tokenId), "control: the token commit is real once the block stands");
    }

    /**
     * PERS-12 — The producer's dry run commits the candidate's domain state at tip+1 before it
     * reverts it, so a store fault between two domain commits there left the earlier domain
     * committed at the candidate's height: the producer died on "already has a journal" at every
     * later stamp, and the block that finally landed there hit the same wall.
     */
    @Test
    void aDomainCommitFailingDuringTheStampDryRunUnwindsEveryDomain() {
        var rig = new DomainRig(new InMemoryLedger());
        rig.tokenCommitFails.set(true);

        assertThrows(IllegalStateException.class, () -> engine.stampStateRoot(rig.block));
        rig.assertPreBlockState();

        assertEquals(ExecutionStatus.SUCCESS, engine.stampStateRoot(rig.block), "the dry run now runs");
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(rig.block), "and the stamped block lands");
    }

    /**
     * PERS-12 — The same hole one step later: every domain committed and the ledger's own journal
     * write then threw. All three domains stood at height H with journals and nothing unwound them.
     */
    @Test
    void aLedgerJournalFailureAfterEveryDomainCommittedUnwindsEveryDomain() {
        var ledgerJournalFails = new AtomicBoolean();
        var rig = new DomainRig(faulty(Ledger.class, new InMemoryLedger(), "applyBlock", ledgerJournalFails));
        ledgerJournalFails.set(true);

        assertThrows(IllegalStateException.class, () -> engine.addBlock(rig.block));
        rig.assertPreBlockState();

        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(rig.block), "the same block now applies");
        assertEquals(2, engine.height());
    }

    /**
     * PERS-12 — When the unwind itself fails, the box domain stays at height H for good, so the
     * failure must not be swallowed into a node that merely looks fine: it is marked degraded
     * restart-required (boot reconciliation rewinds the store) and every new-tip block is refused.
     */
    @Test
    void anUnwindThatFailsTooMarksTheNodeDegradedInsteadOfLeavingItHalfApplied() {
        var rig = new DomainRig(new InMemoryLedger());
        rig.tokenCommitFails.set(true);
        rig.boxRevertFails.set(true);

        var failure = assertThrows(IllegalStateException.class, () -> engine.addBlock(rig.block));
        assertEquals(1, failure.getSuppressed().length, "the revert failure rides on the original one");
        assertTrue(engine.isDegraded());
        assertEquals(ExecutionStatus.NODE_DEGRADED, engine.addBlock(rig.block));
        assertEquals(1, engine.height());
    }

    /**
     * PERS-12 — The producer's dry run keeps working AFTER the executor committed the candidate's
     * domains: it folds the block's changes into the state accumulator before reverting. A store
     * fault there (the accumulator's node store) used to escape with the box and token domains,
     * and the ledger's journal, standing at the candidate's height, so every later stamp and the
     * block that finally landed there died on "already has a journal" and the node never advanced.
     */
    @Test
    void aFailureAfterTheDryRunExecutedUnwindsEveryDomain() {
        var rig = new DomainRig(new InMemoryLedger());
        rig.smtGetFails.set(true);

        assertThrows(IllegalStateException.class, () -> engine.stampStateRoot(rig.block));
        rig.assertPreBlockState();

        assertEquals(ExecutionStatus.SUCCESS, engine.stampStateRoot(rig.block), "the dry run now runs");
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(rig.block), "and the stamped block lands");
        assertEquals(2, engine.height());
    }

    /**
     * PERS-12 — The degraded barrier on the stamp path: the dry run's executor failed with the box
     * domain already committed, and that domain's revert fails too. The node must say so instead of
     * looking healthy with a box journal one block ahead of its chain.
     */
    @Test
    void anUnwindThatFailsDuringTheStampMarksTheNodeDegraded() {
        var rig = new DomainRig(new InMemoryLedger());
        rig.tokenCommitFails.set(true);
        rig.boxRevertFails.set(true);

        var failure = assertThrows(IllegalStateException.class, () -> engine.stampStateRoot(rig.block));
        assertEquals(1, failure.getSuppressed().length, "the revert failure rides on the original one");
        assertTrue(engine.isDegraded());
        assertEquals(1, engine.height());
    }

    /**
     * PERS-12 — The same barrier one step later in the dry run: the accumulator step failed after
     * every domain committed, and the unwind's own box revert fails too.
     */
    @Test
    void anUnwindThatFailsAfterTheDryRunExecutedMarksTheNodeDegraded() {
        var rig = new DomainRig(new InMemoryLedger());
        rig.smtGetFails.set(true);
        rig.boxRevertFails.set(true);

        var failure = assertThrows(IllegalStateException.class, () -> engine.stampStateRoot(rig.block));
        assertEquals(1, failure.getSuppressed().length, "the revert failure rides on the original one");
        assertTrue(engine.isDegraded());
        assertEquals(1, engine.height());
    }

    /**
     * PERS-12 — The undo at the END of a successful dry run is a store call too. When the box
     * domain's revert fails there, the candidate's box stands one block ahead of the chain, and
     * replaying the ledger rollback would revert it twice: the node is marked degraded instead.
     */
    @Test
    void aRevertFailingAtTheEndOfTheDryRunMarksTheNodeDegraded() {
        var rig = new DomainRig(new InMemoryLedger());
        rig.boxRevertFails.set(true);

        assertThrows(IllegalStateException.class, () -> engine.stampStateRoot(rig.block));
        assertTrue(engine.isDegraded());
        assertEquals(1, engine.height());
    }

    /**
     * PERS-12 — A JVM error (out of memory, a stack overflow) in the state accumulator, after every
     * domain committed. Only exceptions were unwound at this step and at the append below, so an
     * error left the domains one block ahead of the chain on a node that looked healthy.
     */
    @Test
    void aJvmErrorInTheStateAccumulatorUnwindsEveryDomain() {
        var rig = new DomainRig(new InMemoryLedger());
        faultsAreErrors = true;
        rig.smtGetFails.set(true);

        assertThrows(OutOfMemoryError.class, () -> engine.addBlock(rig.block));
        rig.assertPreBlockState();

        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(rig.block), "the same block now applies");
    }

    /** PERS-12 — The same JVM error one step later, in the append of the block. */
    @Test
    void aJvmErrorInTheAppendUnwindsEveryDomain() {
        var appendFails = new AtomicBoolean();
        var rig = new DomainRig(new InMemoryLedger(),
            faulty(ChainStore.class, new InMemoryChainStore(), "append", appendFails));
        faultsAreErrors = true;
        appendFails.set(true);

        assertThrows(OutOfMemoryError.class, () -> engine.addBlock(rig.block));
        rig.assertPreBlockState();

        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(rig.block), "the same block now applies");
    }

    /** PERS-12 — A JVM error in the unwind itself: the node must not look healthy with a domain ahead. */
    @Test
    void aJvmErrorInTheUnwindMarksTheNodeDegraded() {
        var rig = new DomainRig(new InMemoryLedger());
        faultsAreErrors = true;
        rig.smtGetFails.set(true);
        rig.boxRevertFails.set(true);

        var failure = assertThrows(OutOfMemoryError.class, () -> engine.addBlock(rig.block));
        assertEquals(1, failure.getSuppressed().length, "the revert failure rides on the original one");
        assertTrue(engine.isDegraded());
        assertEquals(1, engine.height());
    }

    /**
     * PERS-12 — The same error OBJECT in the commit and in its unwind. Once memory is short the JVM
     * throws one preallocated {@code OutOfMemoryError} again and again; attaching it to itself throws,
     * so the mark that follows was skipped and the node looked healthy with a domain ahead.
     */
    @Test
    void oneErrorObjectInTheCommitAndInItsUnwindStillMarksTheNodeDegraded() {
        var rig = new DomainRig(new InMemoryLedger());
        theOnlyError = new OutOfMemoryError("Java heap space");
        rig.smtGetFails.set(true);
        rig.boxRevertFails.set(true);

        assertSame(theOnlyError, assertThrows(Throwable.class, () -> engine.addBlock(rig.block)));
        assertTrue(engine.isDegraded());
        assertEquals(1, engine.height());
    }

    /** PERS-12 — The same object once more, when the executor's own commit loop is what failed. */
    @Test
    void oneErrorObjectInTheExecutionAndInItsUnwindStillMarksTheNodeDegraded() {
        var rig = new DomainRig(new InMemoryLedger());
        theOnlyError = new OutOfMemoryError("Java heap space");
        rig.tokenCommitFails.set(true);
        rig.boxRevertFails.set(true);

        assertSame(theOnlyError, assertThrows(Throwable.class, () -> engine.addBlock(rig.block)));
        assertTrue(engine.isDegraded());
        assertEquals(1, engine.height());
    }

    /** PERS-12 — And in the producer's dry run. */
    @Test
    void oneErrorObjectInTheDryRunAndInItsUnwindStillMarksTheNodeDegraded() {
        var rig = new DomainRig(new InMemoryLedger());
        theOnlyError = new OutOfMemoryError("Java heap space");
        rig.smtGetFails.set(true);
        rig.boxRevertFails.set(true);

        assertSame(theOnlyError, assertThrows(Throwable.class, () -> engine.stampStateRoot(rig.block)));
        assertTrue(engine.isDegraded());
        assertEquals(1, engine.height());
    }

    /**
     * PERS-12 — The same object in the executor and in the clean-up of its own ledger operations:
     * the caller must still see the JVM error, not an {@code IllegalArgumentException} about it.
     */
    @Test
    void oneErrorObjectInTheExecutorAndInItsCleanUpReachesTheCallerAsItIs() {
        var ledgerRevertFails = new AtomicBoolean();
        var rig = new DomainRig(faulty(Ledger.class, new InMemoryLedger(), "revertDeposit", ledgerRevertFails));
        theOnlyError = new OutOfMemoryError("Java heap space");
        rig.tokenCommitFails.set(true);
        ledgerRevertFails.set(true);

        assertSame(theOnlyError, assertThrows(Throwable.class, () -> engine.addBlock(rig.block)));
        assertEquals(1, engine.height());
    }

    /**
     * PERS-15 — Fail the write that makes the block's new state nodes durable (a disk that fills
     * up). The flush sat outside the {@code try} that discards the batch, so the batch stayed open
     * and every later block died on "a batch is already open" until a restart, on a node that said
     * it was healthy. The batch is discarded with the block.
     */
    @Test
    void aStateBatchThatCannotBeFlushedIsDiscardedAndTheBlockLandsOnRetry() {
        var nodes = new BatchingNodeStore();
        bootOver(nodes, new InMemoryRootStore(), new InMemoryChainStore());
        BlockImpl block = mine();
        byte[] rootBefore = engine.stateRoot();
        nodes.failNextFlush = true;

        assertThrows(IllegalStateException.class, () -> engine.addBlock(block));
        assertEquals(1, engine.height());
        assertArrayEquals(rootBefore, engine.stateRoot());

        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(block), "no batch may be left open");
        assertEquals(2, engine.height());
    }

    /**
     * PERS-15 — The same fault named for what it is: the store refused the write. The unwind
     * succeeds and the chain is exact, but RocksDB takes no further write in this process, so the
     * node says so (degraded, restart required) instead of failing block after block in silence.
     */
    @Test
    void aBlockWhoseStoreWriteIsRefusedLeavesTheNodeDegradedUntilARestart() {
        faultsAreRefusedWrites = true;
        var nodes = new BatchingNodeStore();
        bootOver(nodes, new InMemoryRootStore(), new InMemoryChainStore());
        BlockImpl block = mine();
        byte[] rootBefore = engine.stateRoot();
        nodes.failNextFlush = true;

        assertThrows(StoreWriteException.class, () -> engine.addBlock(block));

        assertEquals(1, engine.height());
        assertArrayEquals(rootBefore, engine.stateRoot(), "the block is unwound all the same");
        assertDegradedUntilRestart();
        assertEquals(ExecutionStatus.NODE_DEGRADED, engine.addBlock(block));
    }

    /** PERS-15 — The refused write met in the producer's dry run, which commits the domains for real. */
    @Test
    void aStampWhoseStoreWriteIsRefusedLeavesTheNodeDegradedUntilARestart() {
        faultsAreRefusedWrites = true;
        var rig = new DomainRig(new InMemoryLedger());
        rig.tokenCommitFails.set(true);

        assertThrows(StoreWriteException.class, () -> engine.stampStateRoot(rig.block));

        assertNull(rig.boxStore.get(rig.boxId), "the dry run is unwound all the same");
        assertDegradedUntilRestart();
    }

    /** PERS-15 — The refused write met by a pop: the block still stands, and the node says so. */
    @Test
    void aPopWhoseStoreWriteIsRefusedLeavesTheBlockStandingAndTheNodeDegraded() {
        faultsAreRefusedWrites = true;
        var popFails = new AtomicBoolean();
        bootOver(new InMemorySmtNodeStore(), new InMemoryRootStore(),
            faulty(ChainStore.class, new InMemoryChainStore(), "pop", popFails));
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(mine()));
        SHA256Hash tip = engine.tipHash();
        popFails.set(true);

        assertThrows(StoreWriteException.class, () -> ChainEngineTestAccess.popBlock(engine));

        assertEquals(tip, engine.tipHash());
        assertDegradedUntilRestart();
    }

    /**
     * PERS-15 — Fail a retention prune after the block was stored. It used to leave
     * {@code addBlock} as an exception although the block stood, so the caller counted a failure
     * for a block the chain held. The block is accepted, the failure is logged, and the next
     * prune covers what this one left.
     */
    @Test
    void aPruneThatFailsAfterTheBlockStandsDoesNotFailTheBlock() {
        var pruneFails = new AtomicBoolean();
        engine = bootOver(faulty(Ledger.class, new InMemoryLedger(), "pruneJournals", pruneFails),
            new InMemoryChainStore());
        while (engine.height() < REORG_DEPTH + 1) {
            assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(mine()));
        }
        long height = engine.height();
        pruneFails.set(true);

        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(mine()));
        assertFalse(pruneFails.get(), "the fault must have been met");
        assertEquals(height + 1, engine.height());
        assertFalse(engine.isDegraded(), "a prune is maintenance: its failure alone is only logged");
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(mine()));
    }

    /** PERS-15 — The same prune failing because the store refuses the write: the block stands, the node is degraded. */
    @Test
    void aPruneWhoseStoreWriteIsRefusedKeepsTheBlockAndDegradesTheNode() {
        faultsAreRefusedWrites = true;
        var pruneFails = new AtomicBoolean();
        engine = bootOver(faulty(Ledger.class, new InMemoryLedger(), "pruneJournals", pruneFails),
            new InMemoryChainStore());
        while (engine.height() < REORG_DEPTH + 1) {
            assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(mine()));
        }
        BlockImpl block = mine();
        pruneFails.set(true);

        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(block));
        assertEquals(block.hash(), engine.tipHash());
        assertDegradedUntilRestart();
    }

    /**
     * PERS-14 — Stamp a STALE candidate: the producer assembles outside the engine lock, so a peer
     * block can land between its assembly and its stamp, leaving a candidate whose height is the new
     * tip's own. The dry run executed it anyway, the ledger refused the duplicate journal, and the
     * unwind then reverted every state domain AT THAT HEIGHT — the standing block's box, token and
     * contract journals — while the chain, the ledger and the state root kept the block. The stamp
     * now refuses a candidate that does not extend the tip before it touches any store.
     */
    @Test
    void aStaleCandidateStampedAtTheTipHeightLeavesTheStandingBlockIntact() {
        var rig = new DomainRig(new InMemoryLedger());
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(rig.block));
        long balance = engine.confirmedBalance(rig.sender);
        byte[] root = engine.stateRoot();

        BlockImpl stale = staleCandidate(rig.block);
        assertEquals(ExecutionStatus.INVALID_BLOCK_ID, engine.stampStateRoot(stale));

        assertEquals(2, engine.height(), "the chain did not move");
        assertEquals(rig.block.hash(), engine.tipHash());
        assertFalse(engine.isDegraded());
        assertNotNull(rig.boxStore.get(rig.boxId), "the standing block's box survives");
        assertNotNull(engine.tokenMeta(rig.tokenId), "the standing block's token survives");
        assertEquals(balance, engine.confirmedBalance(rig.sender), "the ledger is untouched");
        assertArrayEquals(root, engine.stateRoot());

        ChainEngineTestAccess.popBlock(engine); // the standing block's journals are still there to revert
        assertNull(rig.boxStore.get(rig.boxId), "and the pop reverts them");
        assertNull(engine.tokenMeta(rig.tokenId));
    }

    /**
     * A view of {@code inner} whose {@code method} throws exactly once after {@code armed} is set:
     * an injected store fault at a chosen call, every other call passing straight through.
     */
    private <T> T faulty(Class<T> type, T inner, String method, AtomicBoolean armed) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
            (proxy, m, args) -> {
                if (m.getName().equals(method) && armed.compareAndSet(true, false)) {
                    if (theOnlyError != null) {
                        throw theOnlyError;
                    }
                    throw faultsAreErrors ? new OutOfMemoryError("injected " + method + " failure") : injected(method);
                }
                try {
                    return m.invoke(inner, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            }));
    }

    private IllegalStateException injected(String method) {
        return faultsAreRefusedWrites
            ? new StoreWriteException("injected " + method + " failure", new java.io.IOException("No space left on device"))
            : new IllegalStateException("injected " + method + " failure");
    }

    /** A node store with the batch rule of the RocksDB one: a batch that is neither flushed nor discarded stays open. */
    private final class BatchingNodeStore implements SmtNodeStore {
        private final InMemorySmtNodeStore inner = new InMemorySmtNodeStore();
        private boolean open;
        boolean failNextFlush;

        @Override public byte[] get(byte[] hash) { return inner.get(hash); }
        @Override public void put(byte[] hash, byte[] node) { inner.put(hash, node); }
        @Override public void beginBatch() {
            if (open) {
                throw new IllegalStateException("a batch is already open");
            }
            open = true;
        }
        @Override public void flushBatch() {
            if (failNextFlush) {
                failNextFlush = false;
                throw injected("flushBatch");
            }
            open = false;
        }
        @Override public void discardBatch() { open = false; }
    }

    /** Replaces {@code engine} and {@code accumulator} with ones over the given stores. */
    private void bootOver(SmtNodeStore nodes, RootStore roots, ChainStore chain) {
        accumulator = new StateAccumulator(nodes, roots, REORG_DEPTH);
        engine = bootOver(new InMemoryLedger(), chain);
    }

    /** The barrier of a refused write: nothing more is taken, and only a restart lifts it. */
    private void assertDegradedUntilRestart() {
        assertTrue(engine.isDegraded(), "a store that refuses a write must not leave a node that looks healthy");
        assertTrue(engine.degradedState().contains("restart required"), engine.degradedState());
        ChainEngineTestAccess.clearDegraded(engine);
        assertTrue(engine.isDegraded(), "a restored branch does not repair a store");
    }

    /**
     * An engine wired with the box and token domains over in-memory stores, and one mined block
     * that writes to BOTH (a box, then a token mint): the box domain commits before the token one.
     * Replaces {@code engine} and {@code accumulator} of the enclosing test.
     */
    private final class DomainRig {
        final InMemoryBoxStore boxStore = new InMemoryBoxStore();
        final AtomicBoolean tokenCommitFails = new AtomicBoolean();
        final AtomicBoolean boxRevertFails = new AtomicBoolean();
        final AtomicBoolean smtGetFails = new AtomicBoolean();
        final byte[] boxId;
        final rhizome.core.token.TokenId tokenId;
        final BlockImpl block;
        final PublicAddress sender;
        private final long senderBalance;
        private final byte[] rootBefore;
        private final SHA256Hash tipBefore;

        DomainRig(Ledger ledger) {
            this(ledger, new InMemoryChainStore());
        }

        DomainRig(Ledger ledger, ChainStore chain) {
            var pair = generateKeyPairTyped();
            sender = PublicAddress.of(pair.publicKey());
            var snapshot = new LedgerSnapshot("t", 0, params.chainId());
            snapshot.put(sender, new TransactionAmount(10_000_000L));
            TokenStore tokenStore = faulty(TokenStore.class, new InMemoryTokenStore(), "applyBlock",
                tokenCommitFails);
            accumulator = new StateAccumulator(
                faulty(SmtNodeStore.class, new InMemorySmtNodeStore(), "get", smtGetFails),
                new InMemoryRootStore(), REORG_DEPTH);
            engine = ChainEngine.boot(params, TestNodeStores.mixing(ledger, chain), snapshot)
                .clock(clock::get).stateAccumulator(accumulator)
                .boxes(new DefaultBoxProcessor(faulty(BoxStore.class, boxStore, "revertBlock", boxRevertFails),
                    params))
                .tokens(new DefaultTokenProcessor(tokenStore, params)).build();

            boxId = Box.deriveId(sender, 0);
            tokenId = TokenMeta.deriveId(sender, 1);
            Transaction createBox = accountTx(pair, TransactionKind.BOX_CREATE, 5_000,
                BoxPayload.encodeCreate(java.util.List.of(BoxRegister.string("memory"))), 0);
            Transaction mint = accountTx(pair, TransactionKind.TOKEN_MINT, 0,
                TokenPayload.encodeMint(1_000, 2, "TKNA", "Token"), 1);
            block = withTx(createBox, mint);

            senderBalance = engine.confirmedBalance(sender);
            rootBefore = engine.stateRoot();
            tipBefore = engine.tipHash();
        }

        private Transaction accountTx(rhizome.crypto.Crypto.KeyPair pair, TransactionKind kind, long amount,
                                      byte[] data, long nonce) {
            var tx = TransactionImpl.builder().from(sender).to(sender).signingKey(pair.publicKey())
                .amount(new TransactionAmount(amount)).fee(new TransactionAmount(0))
                .chainId(params.chainId()).nonce(nonce).timestamp(clock.get()).kind(kind).data(data)
                .gasLimit(0).gasPrice(0).build();
            tx.sign(pair.privateKey());
            return tx;
        }

        /** Every domain, the ledger, the nonces, the root and the chain equal what they were before the block. */
        void assertPreBlockState() {
            assertEquals(1, engine.height(), "the chain did not move");
            assertEquals(tipBefore, engine.tipHash());
            assertFalse(engine.isDegraded(), "the unwind succeeded, so the node is not degraded");
            assertNull(boxStore.get(boxId), "box domain unwound");
            assertNull(engine.tokenMeta(tokenId), "token domain unwound");
            assertEquals(senderBalance, engine.confirmedBalance(sender), "ledger unwound");
            assertEquals(0, engine.confirmedBalance(miner), "no coinbase left behind");
            assertEquals(0, engine.nextNonce(sender), "account nonces unwound");
            assertArrayEquals(rootBefore, engine.stateRoot(), "state root unwound");
        }
    }

    /**
     * An unmined candidate assembled on the parent of {@code standing} before {@code standing} landed:
     * the same height, the standing block's parent, a coinbase for another miner, no stamp.
     */
    private BlockImpl staleCandidate(BlockImpl standing) {
        var b = (BlockImpl) BlockImpl.builder().id(standing.id()).timestamp(clock.addAndGet(1000))
            .difficulty(engine.difficulty()).lastBlockHash(standing.lastBlockHash()).build();
        b.addTransaction(Transaction.of(PublicAddress.random(),
            new TransactionAmount(params.miningReward(standing.id()))));
        var tree = new MerkleTree();
        tree.setItems(b.transactions());
        b.merkleRoot(tree.getRootHash());
        return b;
    }

    private BlockImpl withTx(Transaction... txs) {
        long height = engine.height() + 1;
        var b = (BlockImpl) BlockImpl.builder().id((int) height).timestamp(clock.addAndGet(1000))
            .difficulty(engine.difficulty()).lastBlockHash(engine.tipHash())
            .supply(SupplyStamp.next(engine, height, engine.difficulty())).build();
        b.addTransaction(Transaction.of(miner, new TransactionAmount(params.miningReward(height))));
        for (Transaction tx : txs) {
            b.addTransaction(tx);
        }
        var tree = new MerkleTree();
        tree.setItems(b.transactions());
        b.merkleRoot(tree.getRootHash());
        engine.stampStateRoot(b);
        b.nonce(Miner.mineNonce(b.hash(), b.difficulty(), params.powAlgorithm()));
        return b;
    }

    /** A chain store whose next append throws, to inject a failure after the domain commit. */
    private static final class FailingAppendStore implements rhizome.core.blockchain.ChainStore {
        private final rhizome.core.blockchain.ChainStore inner;
        volatile boolean failNextAppend;

        FailingAppendStore(rhizome.core.blockchain.ChainStore inner) { this.inner = inner; }

        @Override public long height() { return inner.height(); }
        @Override public rhizome.core.block.Block blockAt(long h) { return inner.blockAt(h); }
        @Override public void append(rhizome.core.block.Block block) {
            if (failNextAppend) {
                failNextAppend = false;
                throw new IllegalStateException("injected append failure");
            }
            inner.append(block);
        }
        @Override public void pop() { inner.pop(); }
        @Override public boolean hasTransaction(SHA256Hash h) { return inner.hasTransaction(h); }
        @Override public Long transactionHeight(SHA256Hash h) { return inner.transactionHeight(h); }
        @Override public rhizome.core.block.Block uncleAt(SHA256Hash h) { return inner.uncleAt(h); }
    }
}
