package rhizome.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import rhizome.core.block.Block;
import rhizome.core.block.BlockImpl;
import rhizome.core.blockchain.ChainEngine;
import rhizome.core.blockchain.Miner;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.blockchain.SupplyStamp;
import rhizome.core.blockchain.TestNodeStores;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.mempool.MemPool;
import rhizome.core.merkletree.MerkleTree;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.crypto.PowAlgorithm;
import rhizome.net.PeerRegistry;

/**
 * What {@link NodeService} does with a pushed block while the first-sync hold is closed (review
 * finding H2, step 1): refuse it benignly — the push-fault table untouched, the block not even
 * pooled as an orphan, the chain unmoved — and take blocks normally once the hold is lifted.
 */
class NodeServiceInitialSyncTest {

    private final NetworkParameters params = NetworkParameters.testnet().toBuilder()
        .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(4).minDifficulty(4).build();
    private final AtomicLong clock = new AtomicLong(0);
    private final ChainEngine engine = ChainEngine.boot(params, TestNodeStores.inMemory(),
            new LedgerSnapshot("test", 0, params.chainId()))
        .clock(clock::get).build();
    private final MemPool mempool = new MemPool(params, null, engine, 1000);

    private NodeService nodeWith(PeerRegistry registry) {
        return new NodeService(engine, mempool, NodeSources.builder().peers(registry).build());
    }

    private Block mineNext() {
        long height = engine.height() + 1;
        var block = (BlockImpl) BlockImpl.builder().id((int) height)
            .timestamp(clock.addAndGet(params.desiredBlockTimeSec() * 1000L))
            .difficulty(engine.difficulty()).lastBlockHash(engine.tipHash())
            .supply(SupplyStamp.next(engine, height, engine.difficulty())).build();
        block.addTransaction(Transaction.of(PublicAddress.random(), new TransactionAmount(params.miningReward(height))));
        var tree = new MerkleTree();
        tree.setItems(block.transactions());
        block.merkleRoot(tree.getRootHash());
        block.nonce(Miner.mineNonce(block.hash(), block.difficulty(), params.powAlgorithm()));
        return block;
    }

    private static PeerRegistry registryWithASeed() {
        PeerRegistry registry = new PeerRegistry("http://127.0.0.1:1", 8);
        registry.addSeeds(java.util.List.of("http://127.0.0.1:2"));
        return registry;
    }

    @Test
    void aNodeWithAConfiguredSeedRefusesEveryPushedBlockBenignlyUntilItsFirstRound() {
        NodeService node = nodeWith(registryWithASeed());
        long height = engine.height();
        Block valid = mineNext();

        for (int i = 0; i <= PushStrikeTable.STRIKE_LIMIT; i++) {
            assertEquals(ExecutionStatus.IS_SYNCING, node.submitBlock(valid, "attacker"));
        }

        assertEquals(height, engine.height(), "a refusal must be free");
        assertEquals(0, node.pushStrikeCount("attacker"), "IS_SYNCING is benign, never a push fault");
        assertFalse(node.isPushShed("attacker"));
        assertNull(node.orphanBlock(valid.hash()), "a refused block must not even be pooled");
        assertFalse(node.initialSyncComplete());

        node.noteSyncRoundFinished(true, true, false);

        assertTrue(node.initialSyncComplete());
        assertEquals(ExecutionStatus.SUCCESS, node.submitBlock(valid, "honest"));
        assertEquals(height + 1, engine.height());
    }

    @Test
    void aNodeWithNoSeedServesFromTheFirstInstant() {
        PeerRegistry discoveredOnly = new PeerRegistry("http://127.0.0.1:1", 8);
        discoveredOnly.add("http://127.0.0.1:2"); // learned, not configured: nothing to wait for

        for (NodeService node : new NodeService[] {
                new NodeService(engine, mempool), nodeWith(discoveredOnly), nodeWith(null)}) {
            assertTrue(node.initialSyncComplete());
        }
        assertEquals(ExecutionStatus.SUCCESS, new NodeService(engine, mempool).submitBlock(mineNext()));
    }
}
