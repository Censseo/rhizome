package rhizome.persistence.rocksdb;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.RocksDBException;

import rhizome.core.block.BlockImpl;
import rhizome.core.blockchain.ChainEngine;
import rhizome.core.blockchain.Miner;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.blockchain.SupplyStamp;
import rhizome.core.common.StoreWriteException;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.merkletree.MerkleTree;
import rhizome.core.state.StateAccumulator;
import rhizome.core.token.TokenBalanceKey;
import rhizome.core.token.TokenId;
import rhizome.core.token.TokenStore;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.crypto.PowAlgorithm;
import rhizome.crypto.SHA256Hash;

/**
 * A write that RocksDB itself refuses, over the real stores (PERS-15): each store reports it as a
 * {@link StoreWriteException}, and a node that meets one says it is degraded and is exact again
 * after a restart.
 */
class StoreWriteFailureTest {

    @TempDir
    Path dir;

    /**
     * Makes RocksDB refuse every synced write of {@code store} from now on, as it does once an
     * append to its log has failed: "sync without a log" is an argument it rejects in the write
     * path itself, so the failure is a genuine {@link RocksDBException}, met before anything lands.
     */
    private static void refuseWrites(RocksDbStore store, boolean refuse) {
        store.writeOptions.setDisableWAL(refuse);
    }

    private static void assertRefused(String what, Executable write) {
        StoreWriteException failure = assertThrows(StoreWriteException.class, write, what);
        assertTrue(failure.getCause() instanceof RocksDBException, what + ": " + failure.getCause());
    }

    @Test
    void everyStoreReportsARefusedWriteByItsType() throws Exception {
        byte[] row = new byte[8];
        try (var node = new RocksDbNodeStore(dir.resolve("node").toString());
             var boxes = new RocksDbBoxStore(dir.resolve("boxes").toString());
             var tokens = new RocksDbTokenStore(dir.resolve("tokens").toString());
             var contracts = new RocksDbContractStore(dir.resolve("contracts").toString());
             var state = new RocksDbStateStore(dir.resolve("state").toString())) {
            var params = NetworkParameters.testnet().toBuilder()
                .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).minDifficulty(3).build();
            ChainEngine engine = ChainEngine.boot(params, node, new LedgerSnapshot("t", 0, params.chainId()))
                .clock(() -> 1_000_000L).build();
            // The row each revert finds: without one it is a no-op that writes nothing.
            boxes.applyBlock(2, List.of(), row);
            contracts.applyBlock(2, List.of(), row);
            var key = TokenBalanceKey.of(TokenId.of(new byte[32]), PublicAddress.random());
            tokens.applyBlock(2, List.of(new TokenStore.TokenOp.BalanceSet(key, 5)));

            for (RocksDbStore store : List.of(node, boxes, tokens, contracts, state)) {
                refuseWrites(store, true);
            }

            assertRefused("block append", () -> node.chainStore().append(coinbaseOnly(engine, params, 2_000L)));
            assertRefused("block pop", () -> node.chainStore().pop());
            assertRefused("body prune", () -> node.chainStore().pruneBodiesBelow(5));
            assertRefused("uncle", () -> node.chainStore().putUncle(SHA256Hash.random(), engine.blockAt(1)));
            assertRefused("ledger journal prune", () -> node.ledger().pruneJournals(5));
            assertRefused("box apply", () -> boxes.applyBlock(3, List.of(), row));
            assertRefused("box revert", () -> boxes.revertBlock(2));
            assertRefused("box receipts", () -> boxes.putReceipts(3, row));
            assertRefused("box prune", () -> boxes.pruneJournals(5));
            assertRefused("token apply", () -> tokens.applyBlock(3, List.of()));
            assertRefused("token revert", () -> tokens.revertBlock(2));
            assertRefused("token prune", () -> tokens.pruneJournals(5));
            assertRefused("contract apply", () -> contracts.applyBlock(3, List.of(), row));
            assertRefused("contract revert", () -> contracts.revertBlock(2));
            assertRefused("contract receipts", () -> contracts.deleteReceipts(2));
            assertRefused("contract prune", () -> contracts.pruneThrough(5));
            assertRefused("state root", () -> state.putRoot(2, new byte[32]));
            assertRefused("state root revert", () -> state.deleteRoot(2));
            assertRefused("state root prune", () -> state.pruneBelow(5));
            state.beginBatch();
            state.put(new byte[32], row);
            assertRefused("state nodes", state::flushBatch);
            state.discardBatch();

            for (RocksDbStore store : List.of(node, boxes, tokens, contracts, state)) {
                refuseWrites(store, false); // close() syncs
            }
        }
    }

    /**
     * The whole path: the state store refuses the block's node batch, the engine unwinds the block
     * and is degraded; the same directories opened again hold the chain and the state exactly, and
     * the block lands.
     */
    @Test
    void aNodeWhoseStateStoreRefusesAWriteIsDegradedAndExactAfterARestart() throws Exception {
        var params = NetworkParameters.testnet().toBuilder()
            .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).minDifficulty(3).build();
        var snapshot = new LedgerSnapshot("t", 0, params.chainId());
        snapshot.put(PublicAddress.random(), new TransactionAmount(1_000L));
        var clock = new AtomicLong(1_000_000L);
        BlockImpl block;
        byte[] root;
        try (var node = new RocksDbNodeStore(dir.resolve("node").toString());
             var state = new RocksDbStateStore(dir.resolve("state").toString())) {
            ChainEngine engine = boot(params, node, state, snapshot, clock);
            assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(coinbaseOnly(engine, params, clock.addAndGet(1_000))));
            root = engine.stateRoot();
            block = coinbaseOnly(engine, params, clock.addAndGet(1_000));

            refuseWrites(state, true);
            assertThrows(StoreWriteException.class, () -> engine.addBlock(block));
            assertEquals(2, engine.height());
            assertTrue(engine.degradedState().contains("restart required"), engine.degradedState());
            assertEquals(ExecutionStatus.NODE_DEGRADED, engine.addBlock(block));
            refuseWrites(state, false);
        }
        try (var node = new RocksDbNodeStore(dir.resolve("node").toString());
             var state = new RocksDbStateStore(dir.resolve("state").toString())) {
            ChainEngine engine = boot(params, node, state, snapshot, clock);
            assertEquals(2, engine.height());
            assertArrayEquals(root, engine.stateRoot());
            assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(block));
        }
    }

    private static ChainEngine boot(NetworkParameters params, RocksDbNodeStore node, RocksDbStateStore state,
                                    LedgerSnapshot snapshot, AtomicLong clock) {
        return ChainEngine.boot(params, node, snapshot).clock(clock::get)
            .stateAccumulator(new StateAccumulator(state, state, params.maxReorgDepth())).build();
    }

    private static BlockImpl coinbaseOnly(ChainEngine engine, NetworkParameters params, long timestamp) {
        long height = engine.height() + 1;
        var block = (BlockImpl) BlockImpl.builder().id((int) height).timestamp(timestamp)
            .difficulty(engine.difficulty()).lastBlockHash(engine.tipHash())
            .supply(SupplyStamp.next(engine, height, engine.difficulty())).build();
        block.addTransaction(Transaction.of(PublicAddress.random(), new TransactionAmount(params.miningReward(height))));
        var tree = new MerkleTree();
        tree.setItems(block.transactions());
        block.merkleRoot(tree.getRootHash());
        engine.stampStateRoot(block);
        block.nonce(Miner.mineNonce(block.hash(), block.difficulty(), params.powAlgorithm()));
        return block;
    }
}
