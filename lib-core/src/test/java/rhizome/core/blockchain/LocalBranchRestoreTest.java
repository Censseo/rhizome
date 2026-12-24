package rhizome.core.blockchain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import rhizome.adversarial.AdversarialChain;
import rhizome.core.block.Block;
import rhizome.core.block.BlockHeader;
import rhizome.core.block.BlockImpl;
import rhizome.core.block.UncleRef;
import rhizome.core.ledger.InMemoryLedger;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.merkletree.MerkleTree;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.core.transaction.TransactionImpl;
import rhizome.crypto.PowAlgorithm;
import rhizome.crypto.SHA256Hash;

/**
 * The restore of a rejected reorg puts the local branch back whole however many peer blocks the
 * window applied and popped in between (lot L49, a follow-up of L01).
 *
 * <p>L01 lets a window pop far past {@code maxReorgDepth} blocks off a peer branch. Everything the
 * restore needs of the LOCAL branch must therefore survive that many peer pops: the proven
 * (hash, nonce) pairs that let it skip the memory-hard PoW, and the uncle bodies the store drops
 * with each popped block. Kept in LRUs shared with the peer branch, both were evicted by the peer
 * pops themselves — after {@code 2 x maxReorgDepth} of them the restore re-hashed PoW for every
 * local block under the engine lock, and the restored blocks' uncle bodies were not persisted
 * again, so no peer could fetch them. In-package: it drives the window and the capture directly.
 */
class LocalBranchRestoreTest {

    private static final int RETAIN = 10;
    /** Peer blocks popped by the restore: past every LRU the engine used to keep, whatever their uncles. */
    private static final int PEER_POPS = 2 * RETAIN + 5;

    private NetworkParameters params;
    private InMemoryChainStore store;
    private ChainEngine engine;
    private AtomicLong clock;

    @BeforeEach
    void setUp() {
        params = NetworkParameters.testnet().toBuilder()
            .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).minDifficulty(3)
            .maxReorgDepth(RETAIN).build();
        clock = new AtomicLong(1_000_000L);
        store = new InMemoryChainStore();
        engine = ChainEngine.boot(params,
                TestNodeStores.mixing(new InMemoryLedger(), store),
                new LedgerSnapshot("t", 0, params.chainId()))
            .clock(clock::get)
            .build();
    }

    private static UncleRef ref(BlockImpl orphan) {
        return new UncleRef(orphan.hash(), orphan.difficulty(),
            ((TransactionImpl) orphan.transactions().get(0)).to());
    }

    /** A mined block at {@code height} on {@code parent}, a coinbase to a fresh address. */
    private BlockImpl mine(long height, SHA256Hash parent, List<UncleRef> uncles) {
        var b = (BlockImpl) BlockImpl.builder().id((int) height)
            .timestamp(clock.addAndGet(90_000L)).difficulty(engine.difficulty())
            .lastBlockHash(parent).uncles(new java.util.ArrayList<>(uncles))
            .supply(SupplyStamp.next(engine, height, engine.difficulty(), uncles)).build();
        b.addTransaction(Transaction.of(PublicAddress.random(),
            new TransactionAmount(params.miningReward(height))));
        var tree = new MerkleTree();
        tree.setItems(b.transactions());
        b.merkleRoot(tree.getRootHash());
        b.nonce(Miner.mineNonce(b.hash(), b.difficulty(), params.powAlgorithm()));
        return b;
    }

    /** Extends the tip with a mined block carrying {@code uncles}, through the normal gate. */
    private BlockImpl extend(List<UncleRef> uncles) {
        BlockImpl b = mine(engine.height() + 1, engine.tipHash(), uncles);
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(b));
        return b;
    }

    /** An orphan sibling of the current tip, pooled so a later block can reference it as an uncle. */
    private BlockImpl pooledSiblingOfTip() {
        long tip = engine.height();
        BlockImpl orphan = mine(tip, engine.blockAt(tip - 1).hash(), List.of());
        engine.registerOrphan(orphan);
        return orphan;
    }

    /** What the synchronizers do to start a reorg: open the window, capture the local branch, pop it. */
    private ReorgSupport.LocalBranch capture(long forkHeight) {
        assertTrue(engine.beginReorgWindow());
        return engine.withConsistentView(() -> ReorgSupport.captureAndPop(engine, forkHeight));
    }

    /** Applies {@code count} peer blocks the way the body apply does: trusted PoW, inside the window. */
    private void applyPeerBlocks(int count, boolean withUncles) {
        for (int i = 0; i < count; i++) {
            List<UncleRef> uncles = List.of();
            if (withUncles && engine.height() >= 2) {
                uncles = List.of(ref(pooledSiblingOfTip()), ref(pooledSiblingOfTip()));
            }
            assertEquals(ExecutionStatus.SUCCESS,
                engine.addValidatedBody(mine(engine.height() + 1, engine.tipHash(), uncles)));
        }
    }

    private void restoreAndCloseWindow(long forkHeight, ReorgSupport.LocalBranch local) {
        try {
            engine.withConsistentView(() -> {
                ReorgSupport.restore(engine, forkHeight, local);
                return null;
            });
        } finally {
            engine.endReorgWindow();
        }
    }

    @Test
    void theUncleBodiesOfTheLocalBranchSurviveMoreThanTwiceTheReorgDepthOfPeerPops() {
        // Local branch h2..h4, h4 citing an orphan sibling of h3. The pool is then churned past its
        // 256 slots, so the only copy of that body left is the store's — which the pop drops.
        extend(List.of());
        extend(List.of());
        BlockImpl uncle = pooledSiblingOfTip();
        BlockImpl nephew = extend(List.of(ref(uncle)));
        for (int i = 0; i < 256; i++) {
            pooledSiblingOfTip();
        }
        assertNotNull(store.uncleAt(uncle.hash()), "the canonical nephew persisted its uncle's body");
        SHA256Hash localTip = engine.tipHash();
        BigInteger localWork = engine.totalWork();

        ReorgSupport.LocalBranch local = capture(1);
        assertNull(store.uncleAt(uncle.hash()), "the store drops an uncle body with the block that cites it");

        // A peer branch whose every block cites two uncles: popping it again pushes
        // 2 x PEER_POPS bodies through whatever the engine keeps aside — more than the
        // 2 x maxReorgDepth x maxUnclesPerBlock the engine used to remember.
        applyPeerBlocks(PEER_POPS, true);
        assertTrue(engine.height() > 1 + 2L * RETAIN, "the window popped far past maxReorgDepth");

        restoreAndCloseWindow(1, local);

        assertEquals(4, engine.height());
        assertEquals(localTip, engine.tipHash(), "the exact local branch is back");
        assertEquals(localWork, engine.totalWork());
        assertEquals(nephew.hash(), engine.blockAt(4).hash());
        assertNull(engine.degradedState());
        assertNotNull(store.uncleAt(uncle.hash()),
            "the restored nephew's uncle body is persisted again, so peers can still fetch it");
        assertEquals(uncle.hash(), store.uncleAt(uncle.hash()).hash());
    }

    @Test
    void theRestoreSkipsThePowItAlreadyProvedAfterMoreThanTwiceTheReorgDepthOfPeerPops() {
        // h2 was applied through the trusted-PoW body path, so its nonce does NOT satisfy the PoW:
        // only the skip can restore it, which makes the skip observable.
        BlockImpl unmined = mine(2, engine.tipHash(), List.of());
        do {
            unmined.nonce(SHA256Hash.random());
        } while (unmined.verifyNonce(params.powAlgorithm()));
        assertEquals(ExecutionStatus.SUCCESS, engine.addValidatedBody(unmined));
        extend(List.of());
        SHA256Hash localTip = engine.tipHash();

        ReorgSupport.LocalBranch local = capture(1);
        applyPeerBlocks(PEER_POPS, false);
        assertTrue(engine.height() > 1 + 2L * RETAIN, "the window popped far past maxReorgDepth");

        restoreAndCloseWindow(1, local);

        assertEquals(3, engine.height());
        assertEquals(localTip, engine.tipHash());
        assertEquals(unmined.nonce(), engine.blockAt(2).nonce(), "the very block that was popped is back");
        assertNull(engine.degradedState(), "the restore did not need a full resync");
    }

    /**
     * Once memory is short the JVM throws one preallocated error object again and again: the apply of
     * the peer's bodies and the restore then fail with the SAME object. Attaching it to itself throws,
     * and the round saw an {@code IllegalArgumentException}, a fault it blames on the peer.
     */
    @Test
    void oneErrorObjectInTheApplyAndInTheRestoreReachesTheRoundAsItIs() {
        var peer = AdversarialChain.on(params).build();
        peer.extendBy(3);
        var error = new OutOfMemoryError("Java heap space");
        boolean[] full = {false};
        ChainStore failing = (ChainStore) Proxy.newProxyInstance(ChainStore.class.getClassLoader(),
            new Class<?>[] {ChainStore.class}, (proxy, m, args) -> {
                if (full[0] && m.getName().equals("append")) {
                    throw error;
                }
                try {
                    return m.invoke(store, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
        clock.set(peer.now());
        engine = ChainEngine.boot(params, TestNodeStores.mixing(new InMemoryLedger(), failing),
            new LedgerSnapshot("t", 0, params.chainId())).clock(clock::get).build();
        extend(List.of());
        full[0] = true;

        assertSame(error, assertThrows(Throwable.class,
            () -> new HeaderSynchronizer(engine).syncFrom(new HeadersPeer(peer.engine()))));
    }

    /** A peer that serves its headers too, so the headers-first path runs. */
    private record HeadersPeer(ChainEngine chain) implements PeerSource {
        @Override public long height() { return chain.height(); }
        @Override public BigInteger totalWork() { return chain.totalWork(); }
        @Override public SHA256Hash blockHash(long height) { return chain.headerAt(height).hash(); }
        @Override public List<Block> blocks(long start, long end) {
            return LongStream.rangeClosed(start, Math.min(end, chain.height())).mapToObj(chain::blockAt).toList();
        }
        @Override public List<BlockHeader> headers(long start, long end) {
            return LongStream.rangeClosed(start, Math.min(end, chain.height())).mapToObj(chain::headerAt).toList();
        }
    }
}
