package rhizome.core.mempool;

public enum ExecutionStatus {
    SENDER_DOES_NOT_EXIST,
    BALANCE_TOO_LOW,
    INVALID_SIGNATURE,
    INVALID_NONCE,
    EXTRA_MINING_FEE,
    INCORRECT_MINING_FEE,
    INVALID_BLOCK_ID,
    NO_MINING_FEE,
    INVALID_DIFFICULTY,
    INVALID_CHAIN_ID,
    INVALID_TRANSACTION_NONCE,
    INVALID_TRANSACTION_TIMESTAMP,
    BLOCK_TIMESTAMP_TOO_OLD,
    BLOCK_TIMESTAMP_TOO_CLOSE,
    BLOCK_TIMESTAMP_IN_FUTURE,
    QUEUE_FULL,
    HEADER_HASH_INVALID,
    EXPIRED_TRANSACTION,
    ALREADY_IN_QUEUE,
    BLOCK_ID_TOO_LARGE,
    INVALID_MERKLE_ROOT,
    INVALID_LASTBLOCK_HASH,
    INVALID_TRANSACTION_COUNT,
    BLOCK_TOO_LARGE,
    INVALID_UNCLES,
    INVALID_TRANSACTION_AMOUNT,
    BALANCE_OVERFLOW,
    CONTRACT_EXECUTION_UNAVAILABLE,
    /** A contract transaction declared a gasLimit above the per-transaction cap, or a block's
     *  contract transactions together exceed the per-block gas ceiling — the consensus bound that
     *  keeps a block's worst-case VM work finite so a mined "poison block" cannot stall every node
     *  under the consensus lock (audit: unbounded consensus gas). */
    GAS_LIMIT_EXCEEDED,
    TRANSACTION_FEE_TOO_LOW,
    WALLET_SIGNATURE_MISMATCH,
    IS_SYNCING,
    // --- data boxes ---
    BOX_UNAVAILABLE,
    BOX_NOT_FOUND,
    BOX_ALREADY_EXISTS,
    BOX_NOT_OWNER,
    BOX_PAYLOAD_INVALID,
    BOX_VALUE_TOO_LOW,
    BOX_NOT_EXPIRED,
    BOX_LIMIT_EXCEEDED,
    // --- native tokens ---
    TOKEN_UNAVAILABLE,
    TOKEN_NOT_FOUND,
    TOKEN_ALREADY_EXISTS,
    TOKEN_PAYLOAD_INVALID,
    TOKEN_INSUFFICIENT_BALANCE,
    // --- authenticated state ---
    INVALID_STATE_ROOT,
    /** A /submit block was dropped without verification because the global submit-PoW budget is
     *  exhausted — an anti-DoS shed, not a validity verdict (audit F1). */
    SUBMIT_THROTTLED,
    /** A block's miner vote is outside the canonical range: 0 (abstain) or ±paramId
     *  (VoteableParams 1/2). The codecs reject this on the wire; this status is the same
     *  rule enforced at the consensus gate for every other ingress path (audit F1). */
    INVALID_VOTE,
    /** The node is degraded (a post-pop peripheral revert or a post-reorg restore failed):
     *  every NEW-tip write is refused until the node restarts into boot recovery (sync rounds
     *  are skipped meanwhile, so no restore lifts it). Not a validity verdict — never a push or
     *  peer fault (audit 17th pass: degraded must be a hard barrier, not just an observable
     *  flag; REORG-10: the sync paths read it as NO_CHANGE). */
    NODE_DEGRADED,
    /** A block's committed {@code supply} header field breaks the accounting identity
     *  (§ supply header commitment): the delta from the parent's committed supply does not equal
     *  {@code Issuance.minted(...)} (wrong delta), the block commits a value while its parent does
     *  not (a mid-chain start — FR-004 prefix closure forbids opting in partway through a chain),
     *  or the block omits supply under a supply-committed parent (a dropped commitment, which
     *  would let one omitting miner permanently kill the feature for the chain). */
    INVALID_SUPPLY,
    SUCCESS
}
