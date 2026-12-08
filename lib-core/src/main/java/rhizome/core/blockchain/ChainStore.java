package rhizome.core.blockchain;

import java.util.Map;

import rhizome.core.block.Block;
import rhizome.core.block.BlockHeader;
import rhizome.crypto.SHA256Hash;

/**
 * Append-only view of the chain the engine drives: blocks by height plus an
 * index of executed transaction content-hashes. Implementations must keep the
 * transaction index consistent with append/pop (a popped block's transactions
 * become unknown again).
 *
 * <p>Heights are 1-based; height {@code GenesisBlock.GENESIS_ID} is genesis.
 */
public interface ChainStore {

    /** Number of blocks in the chain (0 when uninitialised). */
    long height();

    /**
     * @throws IllegalArgumentException if no block exists at {@code height} — never seen, or
     *      pruned. Callers that mean to treat "unreadable at this height" as a distinct, expected
     *      outcome (rather than a bug) rely on this specific exception type to do so; a caller
     *      needing to signal something else (e.g. a test asserting a call should not have
     *      happened at all) must throw a different type so the two are not conflated.
     */
    Block blockAt(long height);

    /**
     * The logical header at a height. The engine's derived state (difficulty,
     * median-time, uncle work, votes) depends only on headers, so it reads
     * through here — a store that has pruned the body can still serve the
     * header. The default derives it from the full block; persistent stores
     * override it to read a dedicated header column family.
     *
     * @throws IllegalArgumentException if no header exists at {@code height} — same contract as
     *      {@link #blockAt}.
     */
    default BlockHeader headerAt(long height) {
        return BlockHeader.of(blockAt(height));
    }

    default Block tip() {
        return blockAt(height());
    }

    /**
     * Whether the full body at {@code height} is still stored. A pruned node keeps only
     * recent bodies (plus genesis and every header); an archive node keeps them all.
     */
    default boolean hasBody(long height) {
        return true;
    }

    /**
     * The exclusive upper bound of the pruned range: bodies for heights in
     * {@code (genesis, prunedBelow())} have been discarded (genesis is always retained).
     * {@code 0} means nothing is pruned (an archive node).
     */
    default long prunedBelow() {
        return 0;
    }

    /** Discards block bodies below {@code height} (keeping genesis, headers and the tx index). */
    default void pruneBodiesBelow(long height) {
        // Archive stores keep everything; no-op.
    }

    /**
     * Suspends ({@code true}) or resumes ({@code false}) the store's own discarding of bodies as
     * they fall out of its retention window. The engine suspends it for the whole of a reorg
     * window: the chain may have to be popped back through every block the window applied, and a
     * pop reads the body of the block it removes, so a body pruned while the window ran would make
     * the restore fail. The first append after resuming catches up on what was skipped. Archive
     * stores keep every body and ignore it.
     */
    default void deferBodyPruning(boolean deferred) {
        // Archive stores keep everything; no-op.
    }

    /**
     * Opens a block commit: ledger writes made until the matching {@link #append} or {@link #pop}
     * are staged and flushed atomically with the block/height, so a crash can never leave the ledger
     * a block ahead of the height (audit S3). Persistent stores that co-locate the ledger override
     * this; an in-memory store has no crash to defend against, so the default is a no-op and the
     * ledger writes through immediately.
     */
    default void beginBlockCommit() {
        // no-op for stores whose ledger has no separate durability from the height
    }

    /** Abandons the current block commit's staged ledger writes (a rejected/failed block). */
    default void discardBlockCommit() {
        // no-op; see beginBlockCommit
    }

    /** Appends the next block (must be height()+1), flushing any staged ledger writes atomically. */
    void append(Block block);

    /**
     * As {@link #append(Block)}, also persisting the bodies of the uncles the block references.
     * A store with an atomic batch (RocksDB) overrides this to stage them in the SAME batch: a
     * crash after the block landed and before a separate {@link #putUncle} lost the body, leaving
     * peers syncing past this block unable to fetch it. The default keeps the two-step shape for
     * stores with no crash to defend against.
     */
    default void append(Block block, Map<SHA256Hash, Block> uncleBodies) {
        append(block);
        uncleBodies.forEach(this::putUncle);
    }

    /**
     * Persists the body of an uncle that a canonical block references, so a later
     * restart or orphan-pool eviction can still serve it to peers syncing past
     * that block (audit: uncle-sync blocker). Called by the engine after accepting
     * an uncle-bearing block; the default is a no-op for stores that do not retain
     * uncle bodies.
     */
    default void putUncle(SHA256Hash hash, Block uncle) {}

    /**
     * A previously persisted uncle body by hash, or {@code null} when unknown or
     * not retained (see {@link #putUncle}).
     */
    default Block uncleAt(SHA256Hash hash) { return null; }

    /**
     * Removes the tip block, de-indexes its transactions and drops the bodies of the uncles it
     * referenced (an uncle is referenced by at most one canonical block, so none is shared),
     * flushing staged ledger reverts atomically.
     */
    void pop();

    /** True if a transaction with this content hash is in an applied block. */
    boolean hasTransaction(SHA256Hash contentHash);

    /**
     * The height of the applied block containing this content hash, or {@code null} when
     * unknown — the O(1) txid lookup behind {@code /transaction}, so an explorer query need
     * not decode a window of full blocks (audit perf). Default: unknown (stores without an
     * index fall back to scanning).
     */
    default Long transactionHeight(SHA256Hash contentHash) { return null; }
}
