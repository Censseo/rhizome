package rhizome.core.blockchain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static rhizome.crypto.Crypto.generateKeyPairTyped;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import rhizome.core.block.Block;
import rhizome.core.block.BlockImpl;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.AccountView;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.mempool.MemPool;
import rhizome.core.merkletree.MerkleTree;
import rhizome.core.state.InMemoryRootStore;
import rhizome.core.state.InMemorySmtNodeStore;
import rhizome.core.state.StateAccumulator;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.crypto.Crypto.KeyPair;
import rhizome.crypto.PowAlgorithm;
import rhizome.crypto.SHA256Hash;

/**
 * What {@link ChainEngine#stampStateRoot} reports, and what the producer does with it. The
 * stamp is the producer's own dry run of its candidate: when it refuses — a reorg window opened
 * under it, or an execution verdict — {@code addBlock} would refuse the same block, so mining it
 * only spends proof of work on a block no node, this one included, accepts. In-package so the test
 * can open the package-private reorg window.
 */
class StampRefusalTest {

    private static final int EASY = 3;
    /** Far beyond what a test can grind: a producer that mines the candidate never returns. */
    private static final int UNSOLVABLE = 40;

    private NetworkParameters params;
    private ChainEngine engine;
    private AtomicLong clock;
    private PublicAddress miner;
    private KeyPair pair;
    private PublicAddress sender;

    private void boot(int difficulty) {
        params = NetworkParameters.testnet().toBuilder()
            .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(difficulty).minDifficulty(EASY).build();
        clock = new AtomicLong(1_000_000L);
        miner = PublicAddress.random();
        pair = generateKeyPairTyped();
        sender = PublicAddress.of(pair.publicKey());
        var snapshot = new LedgerSnapshot("t", 0, params.chainId());
        snapshot.put(sender, new TransactionAmount(1_000_000L));
        var accumulator = new StateAccumulator(new InMemorySmtNodeStore(), new InMemoryRootStore(),
            params.maxReorgDepth());
        engine = ChainEngine.boot(params, TestNodeStores.inMemory(), snapshot)
            .clock(clock::get).stateAccumulator(accumulator).build();
    }

    /** An unmined, unstamped candidate on the tip: the coinbase plus {@code extra}. */
    private BlockImpl candidate(Transaction... extra) {
        long height = engine.height() + 1;
        var b = (BlockImpl) BlockImpl.builder().id((int) height).timestamp(clock.addAndGet(1000L))
            .difficulty(engine.difficulty()).lastBlockHash(engine.tipHash())
            .supply(SupplyStamp.next(engine, height, engine.difficulty())).build();
        b.addTransaction(Transaction.of(miner, new TransactionAmount(params.miningReward(height))));
        for (Transaction tx : extra) {
            b.addTransaction(tx);
        }
        var tree = new MerkleTree();
        tree.setItems(b.transactions());
        b.merkleRoot(tree.getRootHash());
        return b;
    }

    private Transaction transfer(long amount) {
        Transaction tx = Transaction.of(sender, PublicAddress.random(), new TransactionAmount(amount),
            pair.publicKey(), new TransactionAmount(0), clock.get(), params.chainId(), 0);
        tx.sign(pair.privateKey());
        return tx;
    }

    @Test
    void anHonestCandidateIsStampedAndReportedSuccess() {
        boot(EASY);
        BlockImpl b = candidate(transfer(10_000));

        assertEquals(ExecutionStatus.SUCCESS, engine.stampStateRoot(b));

        b.nonce(Miner.mineNonce(b.hash(), b.difficulty(), params.powAlgorithm()));
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(b), "the stamp is the root addBlock recomputes");
    }

    @Test
    void aCandidateTheExecutorRefusesReportsItsVerdictAndTheChainStandsStill() {
        boot(EASY);
        BlockImpl b = candidate(transfer(5_000_000L)); // more than the sender holds
        byte[] rootBefore = engine.stateRoot();

        assertEquals(ExecutionStatus.BALANCE_TOO_LOW, engine.stampStateRoot(b));

        assertEquals(SHA256Hash.empty(), b.stateRoot(), "a refused candidate is left unstamped");
        assertEquals(1, engine.height());
        assertEquals(1_000_000L, engine.confirmedBalance(sender), "the dry run left no residue");
        assertArrayEquals(rootBefore, engine.stateRoot());
    }

    @Test
    void aStampOverAnOpenReorgWindowReportsIsSyncing() {
        boot(EASY);
        BlockImpl b = candidate();
        assertTrue(engine.beginReorgWindow());
        try {
            assertEquals(ExecutionStatus.IS_SYNCING, engine.stampStateRoot(b));
            assertEquals(SHA256Hash.empty(), b.stateRoot(), "nothing was stamped");
        } finally {
            engine.endReorgWindow();
        }
    }

    @Test
    void aCandidateThatDoesNotExtendTheTipIsRefusedBeforeAnyStoreIsTouched() {
        boot(EASY);
        BlockImpl wrongParent = candidate();
        BlockImpl stale = candidate();
        BlockImpl onTheTip = candidate();
        wrongParent.lastBlockHash(SHA256Hash.of(new byte[] {7}));
        stale.id((int) engine.height()); // assembled before the tip's own block landed
        byte[] rootBefore = engine.stateRoot();

        assertEquals(ExecutionStatus.INVALID_LASTBLOCK_HASH, engine.stampStateRoot(wrongParent));
        assertEquals(ExecutionStatus.INVALID_BLOCK_ID, engine.stampStateRoot(stale));
        assertEquals(SHA256Hash.empty(), wrongParent.stateRoot(), "a refused candidate is left unstamped");
        assertEquals(SHA256Hash.empty(), stale.stateRoot(), "a refused candidate is left unstamped");
        assertArrayEquals(rootBefore, engine.stateRoot());

        assertEquals(ExecutionStatus.SUCCESS, engine.stampStateRoot(onTheTip), "control: a candidate on the tip");
    }

    /**
     * PERS-13 — Open the reorg window (a header sync round) between the producer's stand-down
     * check and its dry run. The stamp is skipped, the candidate keeps an empty state root, and the
     * producer used to grind proof of work on that block anyway: a block every node refuses
     * ({@code IS_SYNCING} here, {@code INVALID_STATE_ROOT} elsewhere). At an unsolvable difficulty a
     * producer that mines it never returns, so a bounded {@code produce()} is the proof it did not.
     */
    @Test
    void aProducerDoesNotMineACandidateItsOwnStampRefused() {
        boot(UNSOLVABLE);
        var mempool = new MemPool(params, new SignatureVerifier(), engine, 100);
        var windowOpened = new AtomicBoolean();
        // Read once, inside produce(), after its stand-down guards and before its stamp.
        var producer = new BlockProducer(engine, mempool, miner, () -> {
            if (windowOpened.compareAndSet(false, true)) {
                engine.beginReorgWindow();
            }
            return clock.addAndGet(90_000L);
        });
        try {
            Optional<Block> produced = assertTimeoutPreemptively(Duration.ofSeconds(5), producer::produce,
                "the producer ground proof of work on a candidate its own stamp refused");
            assertTrue(produced.isEmpty());
            assertEquals(1, engine.height());
        } finally {
            engine.endReorgWindow();
        }
    }

    /**
     * PERS-13 — The executor's verdict refuses the producer's own candidate. A mempool that trusts a
     * view overstating the sender's balance selects a transfer the ledger cannot fund, the dry run
     * answers {@code BALANCE_TOO_LOW}, and the producer used to grind proof of work on the unstamped
     * candidate anyway.
     */
    @Test
    void aProducerDoesNotMineACandidateTheExecutorRefuses() {
        boot(UNSOLVABLE);
        AccountView overstated = new AccountView() {
            @Override public long confirmedNextNonce(PublicAddress a) { return engine.confirmedNextNonce(a); }
            @Override public long confirmedBalance(PublicAddress a) { return Long.MAX_VALUE; }
            @Override public boolean senderExists(PublicAddress a) { return engine.senderExists(a); }
        };
        var mempool = new MemPool(params, new SignatureVerifier(), overstated, 100);
        assertEquals(ExecutionStatus.SUCCESS, mempool.addTransaction(transfer(5_000_000L)));
        var producer = new BlockProducer(engine, mempool, miner, () -> clock.addAndGet(90_000L));

        Optional<Block> produced = assertTimeoutPreemptively(Duration.ofSeconds(5), producer::produce,
            "the producer ground proof of work on a candidate the executor refuses");

        assertTrue(produced.isEmpty());
        assertEquals(1, engine.height());
        assertEquals(1_000_000L, engine.confirmedBalance(sender), "the dry run left no residue");
    }
}
