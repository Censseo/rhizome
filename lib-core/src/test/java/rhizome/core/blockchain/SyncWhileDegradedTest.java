package rhizome.core.blockchain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;

import org.junit.jupiter.api.Test;

import rhizome.core.block.Block;
import rhizome.core.block.BlockHeader;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.crypto.PowAlgorithm;
import rhizome.crypto.SHA256Hash;

/**
 * REORG-10 — what both synchronizers make of a node whose own engine is degraded. A degraded engine
 * refuses every new-tip block with {@code NODE_DEGRADED} (the barrier of
 * {@code DegradedBarrierTest}); that refusal is about the node, never about the peer that served the
 * block, so it must not read as {@code PEER_INVALID} — which strikes, and after three strikes bans,
 * the honest peers a node degraded by its own fault syncs from. A reorg must not even pop: the
 * barrier would refuse every block of the branch, and the restore that follows would silently lift a
 * restore-failure mark the operator is meant to see. In-package for the degraded marker.
 */
class SyncWhileDegradedTest {

    private static final NetworkParameters PARAMS = NetworkParameters.testnet().toBuilder()
        .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).minDifficulty(3).build();

    private final AtomicLong clock = new AtomicLong(1000);

    private static ChainEngine engine() {
        return ChainEngine.boot(PARAMS, TestNodeStores.inMemory(), new LedgerSnapshot("t", 0, PARAMS.chainId()))
            .clock(() -> 100_000_000_000L)
            .build();
    }

    /** Mines {@code count} coinbase-only blocks for {@code miner} onto {@code engine}. */
    private void mine(ChainEngine engine, PublicAddress miner, int count) {
        for (int i = 0; i < count; i++) {
            long height = engine.height() + 1;
            Transaction coinbase = Transaction.of(miner, new TransactionAmount(PARAMS.miningReward(height)));
            Block block = HonestBlockMiner.mineNext(PARAMS, engine, clock.addAndGet(90_000), coinbase);
            assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(block));
        }
    }

    /** A {@link PeerSource} reading straight from an engine. */
    private record EnginePeer(ChainEngine engine) implements PeerSource {
        public long height() { return engine.height(); }
        public BigInteger totalWork() { return engine.totalWork(); }
        public SHA256Hash blockHash(long h) { return engine.blockAt(h).hash(); }
        public List<Block> blocks(long start, long end) {
            List<Block> out = new ArrayList<>();
            for (long h = start; h <= Math.min(end, engine.height()); h++) {
                out.add(engine.blockAt(h));
            }
            return out;
        }
        public List<BlockHeader> headers(long start, long end) {
            List<BlockHeader> out = new ArrayList<>();
            for (long h = start; h <= Math.min(end, engine.height()); h++) {
                out.add(engine.headerAt(h));
            }
            return out;
        }
    }

    /** A peer that extends the node's own chain: both hold heights 1..3, the peer goes on to 8. */
    private ChainEngine[] peerAheadOfTheSameChain() {
        ChainEngine peer = engine();
        mine(peer, PublicAddress.random(), 7);        // heights 2..8
        ChainEngine local = engine();
        for (long h = 2; h <= 3; h++) {
            assertEquals(ExecutionStatus.SUCCESS, local.addBlock(peer.blockAt(h)));
        }
        return new ChainEngine[] {local, peer};
    }

    /** A peer on a heavier fork: both hold heights 1..2, the node mined 2 more, the peer 6. */
    private ChainEngine[] peerOnAHeavierFork() {
        ChainEngine peer = engine();
        mine(peer, PublicAddress.random(), 1);        // height 2, shared
        ChainEngine local = engine();
        assertEquals(ExecutionStatus.SUCCESS, local.addBlock(peer.blockAt(2)));
        mine(local, PublicAddress.random(), 2);       // heights 3..4, the node's own
        mine(peer, PublicAddress.random(), 6);        // heights 3..8, the peer's, heavier
        return new ChainEngine[] {local, peer};
    }

    private static void assertNothingChanged(ChainEngine local, long height, SHA256Hash tip, BigInteger work,
                                             String degradedState) {
        assertEquals(height, local.height());
        assertEquals(tip, local.tipHash());
        assertEquals(work, local.totalWork());
        assertEquals(degradedState, local.degradedState(), "the operator's marker must stand as it was");
        assertFalse(local.isReorgInProgress());
    }

    private void assertExtensionIsNotAPeerFault(BiFunction<ChainEngine, PeerSource, ChainSynchronizer.Result> sync) {
        ChainEngine[] pair = peerAheadOfTheSameChain();
        ChainEngine local = pair[0];
        local.markDegraded("restore failed", false);
        SHA256Hash tip = local.tipHash();
        BigInteger work = local.totalWork();

        ChainSynchronizer.Result result = sync.apply(local, new EnginePeer(pair[1]));

        assertEquals(ChainSynchronizer.Result.NO_CHANGE, result,
            "the barrier refusing the peer's block says nothing about the peer");
        assertNothingChanged(local, 3, tip, work, "restore failed");
    }

    private void assertReorgIsNotAPeerFault(BiFunction<ChainEngine, PeerSource, ChainSynchronizer.Result> sync) {
        ChainEngine[] pair = peerOnAHeavierFork();
        ChainEngine local = pair[0];
        local.markDegraded("restore failed", false);
        long height = local.height();
        SHA256Hash tip = local.tipHash();
        BigInteger work = local.totalWork();

        ChainSynchronizer.Result result = sync.apply(local, new EnginePeer(pair[1]));

        assertEquals(ChainSynchronizer.Result.NO_CHANGE, result,
            "a degraded node neither strikes the peer nor pops its own chain for a branch it cannot apply");
        assertNothingChanged(local, height, tip, work, "restore failed");
        assertTrue(local.isDegraded());
    }

    @Test
    void theHeaderPathReadsADegradedRefusalOfAnExtensionAsNoChange() {
        assertExtensionIsNotAPeerFault((engine, peer) -> new HeaderSynchronizer(engine).syncFrom(peer));
    }

    @Test
    void theBlockPathReadsADegradedRefusalOfAnExtensionAsNoChange() {
        assertExtensionIsNotAPeerFault((engine, peer) -> new ChainSynchronizer(engine).syncFrom(peer));
    }

    @Test
    void theHeaderPathDoesNotPopForAReorgADegradedNodeCannotApply() {
        assertReorgIsNotAPeerFault((engine, peer) -> new HeaderSynchronizer(engine).syncFrom(peer));
    }

    @Test
    void theBlockPathDoesNotPopForAReorgADegradedNodeCannotApply() {
        assertReorgIsNotAPeerFault((engine, peer) -> new ChainSynchronizer(engine).syncFrom(peer));
    }

    /** The control: the very same peers are followed by a healthy node, so the cases above test the barrier. */
    @Test
    void theSamePeersAreFollowedByAHealthyNode() {
        ChainEngine[] extension = peerAheadOfTheSameChain();
        assertEquals(ChainSynchronizer.Result.EXTENDED,
            new HeaderSynchronizer(extension[0]).syncFrom(new EnginePeer(extension[1])));

        ChainEngine[] fork = peerOnAHeavierFork();
        assertEquals(ChainSynchronizer.Result.REORGED,
            new HeaderSynchronizer(fork[0]).syncFrom(new EnginePeer(fork[1])));
        assertEquals(fork[1].tipHash(), fork[0].tipHash());
    }
}
