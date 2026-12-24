package rhizome.core.blockchain;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import rhizome.core.block.Block;
import rhizome.core.block.BlockHeader;
import rhizome.core.block.BlockImpl;
import rhizome.core.block.UncleRef;
import rhizome.core.common.StoreWriteException;
import rhizome.crypto.SHA256Hash;
import rhizome.core.ledger.Ledger;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.merkletree.MerkleTree;
import rhizome.core.transaction.Transaction;

import static rhizome.core.mempool.ExecutionStatus.*;

/**
 * The chain engine: accepts blocks, maintains the ledger, account nonces,
 * cumulative work and difficulty, and can pop blocks for reorgs.
 *
 * <p>Validation order for {@link #addBlock} (cheap and structural first, the
 * expensive proof-of-work after them so invalid blocks cannot burn CPU — a known
 * DoS lesson). The degraded barrier and the reorg-window guard come first: the degraded
 * barrier is skipped only by the restore path, the reorg-window guard by the restore and
 * trusted-PoW paths:
 * <ol>
 *   <li>id continuity, transaction count, vote bound, serialized size, static checkpoint</li>
 *   <li>lastBlockHash chains to the tip (checked from block 2 — a naive
 *       design that skips this check forks repeatedly)</li>
 *   <li>timestamp above median-time-past, the minimum spacing after the parent, and
 *       not too far past the local clock</li>
 *   <li>difficulty equals the value recomputed from chain history (never a
 *       stored field that can go stale after a pop)</li>
 *   <li>supply header commitment (header-only arithmetic)</li>
 *   <li>merkle root matches the transactions</li>
 *   <li>proof-of-work under the network's algorithm (skipped only where the caller
 *       has already proven it)</li>
 *   <li>account nonces strictly sequential per sender</li>
 *   <li>uncle references (after the block's own proof of work)</li>
 *   <li>{@link Executor} applies transactions transactionally, then the state root is checked</li>
 * </ol>
 *
 * <h2>Concurrency: three tiers, not one</h2>
 *
 * <p>This javadoc used to say "all public methods are serialised on a single lock". That is the
 * doctrine — unlocked getters produce torn reads of a BigInteger total work — but it
 * was not true of about a dozen methods, and a blanket claim that is false in places is worse than
 * an accurate one, because it stops anyone from asking which places. There are three tiers:
 *
 * <ol>
 *   <li><b>Serialised on the engine lock.</b> Every mutator ({@link #addBlock}, {@code popBlock},
 *       {@link #stampStateRoot}, {@link #runExclusive}, {@link #withConsistentView}) and every
 *       getter that reads the ledger, the store or a derived cache ({@link #height},
 *       {@link #tipHash}, {@link #blockAt}, {@link #headerAt}, {@link #tipSupply},
 *       {@link #difficulty}, {@link #totalWork}, {@link #nextNonce}, {@link #confirmedBalance},
 *       {@link #box}, {@link #tokenBalance}, {@link #voteableParams}, {@link #stateRoot}, …).
 *       One writer at a time; readers see a consistent snapshot. Every private method reachable
 *       from here carries {@code assert lock.isHeldByCurrentThread()}, so an unlocked caller fails
 *       loudly under {@code -ea} instead of silently racing.</li>
 *   <li><b>Deliberately lock-free, seqlock-guarded.</b> {@link #scanBoxes}, {@link #boxEvents} and
 *       {@link #tokenEvents} go through {@code readOutsideStamp}: they read the box/token stores
 *       without the lock and fall back to it only if a {@code stampStateRoot} dry-run overlapped
 *       the read (see {@code stampVersion}). This is the one intentional exception, and it exists
 *       because these are the scan-shaped reads that would otherwise hold the consensus lock for a
 *       whole window of entries.</li>
 *   <li><b>Lock-free by construction.</b> {@link #isReorgInProgress}, {@link #degradedState},
 *       {@link #isDegraded}, {@link #boxesEnabled}, {@link #tokensEnabled}, {@link #params},
 *       {@link #nowMillis} and {@link #setOnBlockApplied} touch only atomics, volatiles or final
 *       fields. They need no lock and must not take one — {@code isDegraded} and
 *       {@code isReorgInProgress} are polled from paths that must never block behind a block
 *       application, which is the whole reason they are atomics.</li>
 * </ol>
 */
public final class ChainEngine implements rhizome.core.mempool.AccountView {

    private static final Logger log = LoggerFactory.getLogger(ChainEngine.class);

    private final NetworkParameters params;
    private final Ledger ledger;
    private final ChainStore store;
    private final LongSupplier nowMillis;
    private final SignatureVerifier verifier;
    private final ContractProcessor contractProcessor;
    private final rhizome.core.box.BoxProcessor boxProcessor;
    private final rhizome.core.token.TokenProcessor tokenProcessor;
    /**
     * The same three instances as the typed fields above, in commit order. The typed fields serve
     * the domain-specific read paths and the state-change translation; this list serves every
     * lifecycle walk, so the order those walks use is a single value rather than five hand-written
     * statement sequences. Pinned by {@code StateDomainOrderTest}.
     */
    private final java.util.List<BlockStateProcessor> stateDomains;
    private final rhizome.core.state.StateAccumulator stateAccumulator;
    private LedgerSnapshot genesisSnapshot;
    /** The GHOST uncle machinery (orphan pool, orphan-PoW cache, admission/selection/validation
     *  rules) — extracted so the engine owns only the lock; every call happens under it
     *  (see {@link UncleRegistry}). */
    private final UncleRegistry uncles;
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * Message for the {@code assert lock.isHeldByCurrentThread()} guarding every method in tier 1
     * of the class javadoc. Assertions rather than a runtime check: the whole statement is elided
     * without {@code -ea}, so the consensus path pays nothing in production or in a GraalVM native
     * image, while every test run (Gradle enables assertions by default) executes the check on
     * every block applied, popped, restored and stamped.
     *
     * <p>Before this, the repo contained no lock-assertion primitive at all: the discipline that
     * "these run under the lock" lived entirely in prose, and the only way to find a private mutator
     * called from an unlocked path was to read every caller.
     */
    private static final String LOCK_REQUIRED =
        "engine lock must be held: this mutates or reads state guarded by it";

    /** Next expected account nonce per sender; persisted, updated incrementally on add/pop. */
    private final NonceStore nonceStore;

    private BigInteger totalWork = BigInteger.ZERO;
    // Base-only cumulative work (Σ 2^difficulty, no uncle/GHOST term) — the same metric the reorg
    // ADOPTION gate uses (HeaderChain / *Synchronizer.localWorkAboveFork). totalWork adds validated
    // uncle work on top; keeping the base total lets the sync PREFILTER compare like-with-like so an
    // uncle-inflated local total can't make a node refuse to even look at a base-heavier peer, while a
    // peer's self-reported totalWork (an upper bound on its base work) still can't trick it into a
    // pop/restore — that stays gated on validated base work (audit 5th-pass, reorg-gate metric).
    private BigInteger baseWork = BigInteger.ZERO;
    private int currentDifficulty;

    /** Uncle work credited per block height, so a pop subtracts exactly what an add added. */
    private final Map<Long, BigInteger> uncleWorkByHeight = new HashMap<>();

    /**
     * The highest height the stores no longer promise to hold the undo data of — journals,
     * receipts, state root: {@code popBlock} refuses to pop at or below it, so the lowest block it
     * can still pop is {@code undoPrunedThrough + 1}. A prune runs with a cutoff and drops what is
     * below it; the cutoff itself may survive, but nothing promises it, so the cutoff is recorded
     * as it stands. Raised only by {@link #pruneTipIndexedRetention} (so it stands still while a
     * reorg window suspends the prunes, which is what lets a window pop past {@code maxReorgDepth}
     * blocks) and set at boot to the higher of {@code height - maxReorgDepth} and the highest
     * cutoff the ledger recorded for its journal prune ({@link Ledger#journalsPrunedBelow}), which
     * survives a tip that shrank.
     * Guarded by the engine lock.
     */
    private long undoPrunedThrough;
    private volatile java.util.function.LongConsumer onBlockApplied;

    /**
     * Votable box params established at each completed voting-epoch boundary (height →
     * {storageFeeFactor, minValuePerByte}). The current values are the last entry (or the
     * defaults); recomputed at each boundary from that epoch's block votes and simply
     * dropped on a pop, so it is reorg-safe without a reversible tally.
     */
    private final java.util.TreeMap<Long, long[]> voteParamsByBoundary = new java.util.TreeMap<>();
    /**
     * Memoised difficulty at each completed retarget boundary (audit P1). Difficulty is piecewise
     * constant between boundaries and each boundary's value is a pure function of two stored header
     * timestamps, so the full O(height/lookback) fold in {@link #computeDifficultyFromChain} need run
     * only for boundaries not yet cached — amortised O(1) per add instead of O(height) (which made
     * initial sync O(height²)). Entries above the tip are dropped on pop, since a reorg can rewrite a
     * boundary's timestamps; boundaries buried past the reorg window are immutable, so their cached
     * value is exact. The memoised value is byte-identical to the full fold — no consensus quantity moves.
     */
    private final java.util.TreeMap<Long, Integer> difficultyByBoundary = new java.util.TreeMap<>();
    /**
     * Ring of the last {@code medianTimeWindow} header timestamps in ascending height order (audit P6).
     * Maintained incrementally on add/pop and rebuilt at boot, so {@link #medianTimePast} sorts a small
     * {@code long[]} copy instead of re-reading and re-boxing the whole window from the store on every
     * {@code addBlock} and {@code nextBlockTimestamp}. It holds exactly the heights the store-read
     * version would ({@code [max(genesis, tip-W+1), tip]}), so the median is byte-identical — pinned by
     * an equivalence test over a random add/pop/reorg walk.
     */
    private final java.util.ArrayDeque<Long> mtpWindow = new java.util.ArrayDeque<>();

    /**
     * Open while a synchronizer runs a NON-atomic reorg (HeaderSynchronizer's pop → body-apply →
     * restore/adopt sequence, which streams up to MAX_HEADER_WINDOW bodies with interleaved
     * network I/O and so cannot hold the engine lock across it). ChainSynchronizer's full-block
     * fallback opens it too, but inside one engine-lock hold that covers its whole sequence, so
     * there the window never spans a download; readers that check {@code isReorgInProgress} get
     * their quick 503 (or stand down) instead of queuing on the lock meanwhile. During that
     * window the chain sits truncated at the fork height: a gossiped, submitted or
     * locally-produced block accepted at forkHeight+1 would be destroyed by the restore (honest
     * PoW lost), and readers would be served the truncated tip. New-tip {@link #addBlock}
     * therefore fails fast with IS_SYNCING while the window is open; the synchronizer's own paths
     * (restoreBlock / addValidatedBody) bypass the guard. The window is opened UNDER the engine
     * lock (inside the synchronizer's capture+pop {@link #withConsistentView}) and closed in
     * try/finally after the restore/adopt — never held across downloads.
     */
    private final java.util.concurrent.atomic.AtomicBoolean reorgWindowOpen =
        new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * What {@link #restoreBlock} may rely on to put back blocks this node itself held canonical,
     * captured by the reorg that popped them and OWNED by that capture — never by the engine. The
     * engine used to keep both maps in LRUs fed by every pop, so the peer blocks a window applies
     * and pops again evicted the local branch's entries before its restore ran: past
     * {@code 2 x maxReorgDepth} peer pops the restore re-hashed every block's PoW under the lock
     * and no longer persisted their uncle bodies (lot L49). A capture lives exactly as long as its
     * reorg attempt, so nothing here outlives it or is shared with the peer branch.
     *
     * @param provenNonces block hash to the nonce that proved its work when it was first accepted:
     *                     the restore skips the memory-hard PoW ONLY for a block whose header is
     *                     identical to a captured one — the hash commits every header field except
     *                     the nonce, so the exact proven (hash, nonce) pair is required, and a
     *                     restore of any other block (mutated, fabricated) falls back to the full
     *                     check. PoW validity is tip-independent, so re-hashing is pure waste (up
     *                     to maxReorgDepth Pufferfish2 hashes per rejected reorg, under the lock).
     * @param uncleBodies  the bodies of the uncles the captured blocks cite, which the store drops
     *                     with each popped block and a hostile peer may have churned out of the
     *                     orphan pool (audit V5): offered again when the restore re-appends them
     */
    record RestoreProof(Map<SHA256Hash, SHA256Hash> provenNonces, Map<SHA256Hash, Block> uncleBodies) {

        /** No proof: the block gets every check, PoW included, and its uncle bodies come from the pool alone. */
        static final RestoreProof NONE = new RestoreProof(Map.of(), Map.of());
    }

    /**
     * Observable degraded-state marker (audit: silent restore failure). Set when a post-reorg
     * restore of the local branch fails — the node is then shorter than it started and needs a
     * full resync; cleared when a restore completes and the chain is whole again. Volatile-read
     * getter so an API layer can relay the condition; the failure is also logged and thrown.
     */
    private final java.util.concurrent.atomic.AtomicReference<String> degradedState =
        new java.util.concurrent.atomic.AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicBoolean degradedRestartRequired =
        new java.util.concurrent.atomic.AtomicBoolean();

    private ChainEngine(NetworkParameters params, Ledger ledger, ChainStore store,
                        NonceStore nonceStore,
                        LongSupplier nowMillis, SignatureVerifier verifier,
                        ContractProcessor contractProcessor,
                        rhizome.core.box.BoxProcessor boxProcessor,
                        rhizome.core.token.TokenProcessor tokenProcessor,
                        rhizome.core.state.StateAccumulator stateAccumulator) {
        this.params = params;
        this.ledger = ledger;
        this.store = store;
        this.nonceStore = nonceStore;
        this.nowMillis = nowMillis;
        this.verifier = verifier;
        // Null means "this node has no such domain". Normalize it once, here, to the absent
        // singleton: every downstream site then talks to a processor instead of guarding against a
        // null one, and "absent" is expressed by available() rather than by identity. Boot never
        // passes null deliberately — a domain is absent because no setter named it — but this
        // constructor is the last line of defence and normalizes anyway.
        this.contractProcessor = contractProcessor == null ? ContractProcessor.NONE : contractProcessor;
        this.boxProcessor = boxProcessor == null ? rhizome.core.box.BoxProcessor.NONE : boxProcessor;
        this.tokenProcessor =
            tokenProcessor == null ? rhizome.core.token.TokenProcessor.NONE : tokenProcessor;
        this.stateAccumulator = stateAccumulator;
        this.stateDomains = BlockStateProcessor.inCommitOrder(
            this.contractProcessor, this.boxProcessor, this.tokenProcessor);
        // Let the VM bound transfer_value by the contract's committed balance (audit T4).
        this.contractProcessor.useNativeBalance(a ->
            ledger.hasWallet(a) ? ledger.getWalletValue(a).amount() : 0L);
        this.uncles = new UncleRegistry(params);
    }

    /**
     * Starts building a chain engine over one node database.
     *
     * <p>This replaced eight positional {@code init} overloads. They had grown one parameter at a
     * time, so the optional half of the argument list was a fixed order of nullable slots —
     * verifier, contracts, boxes, tokens, accumulator — and the common call passed a run of five
     * {@code null}s to reach the one it wanted. A {@code null} in the wrong slot is not a compile
     * error and not a runtime one either: it silently disables a consensus domain, and the engine
     * comes up refusing every token (or box, or contract) transaction as unsupported. Two of the
     * overloads had also converged on the same arity, resolved only by the static type of the
     * second argument. Naming each optional part removes both failure modes, and a domain the
     * caller never names is now absent because it was never named, not because a {@code null}
     * landed in its position.
     *
     * <p>The head is {@code (params, stores, snapshot)}: the three views must come from ONE
     * database — see {@link NodeStores}. The overloads that took a loose {@code (ledger, store)}
     * pair are gone; a test that deliberately mixes backends says so through
     * {@code TestNodeStores.mixing} in this module's test fixtures, which production cannot
     * reference.
     *
     * @param params  the network's consensus parameters
     * @param stores  the chain store, ledger and nonce store of one node database
     * @param snapshot the genesis ledger snapshot this chain starts from
     */
    public static Boot boot(NetworkParameters params, NodeStores stores, LedgerSnapshot snapshot) {
        return new Boot(params, stores, snapshot);
    }

    /**
     * The only way to construct a {@link ChainEngine}. Required state is in
     * {@link ChainEngine#boot}; everything below is optional and named.
     *
     * <p>Every setter rejects {@code null}. Absence is expressed by not calling the setter, so
     * {@code .tokens(maybeNull)} cannot quietly produce a chain without native tokens — the exact
     * accident the positional form allowed. A domain left unnamed resolves to its absent
     * singleton, and {@link Executor} then rejects that domain's transactions by
     * {@code available()} rather than ignoring them.
     */
    public static final class Boot {

        private final NetworkParameters params;
        private final NodeStores stores;
        private final LedgerSnapshot snapshot;

        private SHA256Hash expectedGenesisHash;
        private LongSupplier nowMillis = System::currentTimeMillis;
        private SignatureVerifier verifier;
        private ContractProcessor contractProcessor;
        private rhizome.core.box.BoxProcessor boxProcessor;
        private rhizome.core.token.TokenProcessor tokenProcessor;
        private rhizome.core.state.StateAccumulator stateAccumulator;

        private Boot(NetworkParameters params, NodeStores stores, LedgerSnapshot snapshot) {
            this.params = java.util.Objects.requireNonNull(params, "params");
            this.stores = java.util.Objects.requireNonNull(stores, "stores");
            this.snapshot = java.util.Objects.requireNonNull(snapshot, "snapshot");
        }

        /**
         * The genesis hash this chain must produce from {@code snapshot}. Set it when joining an
         * existing network, where a snapshot that hashes to anything else is the wrong chain and
         * must fail at boot rather than fork on block 2. Unset means "brand-new network": whatever
         * genesis the snapshot yields is the chain's genesis by definition.
         */
        public Boot expectedGenesis(SHA256Hash expectedGenesisHash) {
            this.expectedGenesisHash =
                java.util.Objects.requireNonNull(expectedGenesisHash, "expectedGenesisHash");
            return this;
        }

        /** The clock consensus reads. Defaults to {@code System::currentTimeMillis}; tests pin it. */
        public Boot clock(LongSupplier nowMillis) {
            this.nowMillis = java.util.Objects.requireNonNull(nowMillis, "nowMillis");
            return this;
        }

        /** A shared {@link SignatureVerifier}, for cached and parallel signature checks. */
        public Boot verifier(SignatureVerifier verifier) {
            this.verifier = java.util.Objects.requireNonNull(verifier, "verifier");
            return this;
        }

        /** Enables contract transactions. Unset, they are rejected as unsupported. */
        public Boot contracts(ContractProcessor contractProcessor) {
            this.contractProcessor =
                java.util.Objects.requireNonNull(contractProcessor, "contractProcessor");
            return this;
        }

        /** Enables data-box transactions. Unset, they are rejected as unsupported. */
        public Boot boxes(rhizome.core.box.BoxProcessor boxProcessor) {
            this.boxProcessor = java.util.Objects.requireNonNull(boxProcessor, "boxProcessor");
            return this;
        }

        /** Enables native-token transactions. Unset, they are rejected as unsupported. */
        public Boot tokens(rhizome.core.token.TokenProcessor tokenProcessor) {
            this.tokenProcessor =
                java.util.Objects.requireNonNull(tokenProcessor, "tokenProcessor");
            return this;
        }

        /** Commits an authenticated state root in each header. Unset, headers carry none. */
        public Boot stateAccumulator(rhizome.core.state.StateAccumulator stateAccumulator) {
            this.stateAccumulator =
                java.util.Objects.requireNonNull(stateAccumulator, "stateAccumulator");
            return this;
        }

        /**
         * Boots the chain: on an empty store, verifies the snapshot against
         * {@link #expectedGenesis}, seeds the ledger and appends genesis. On a non-empty store,
         * verifies the stored genesis matches and rebuilds derived state (difficulty, work,
         * nonces).
         */
        public ChainEngine build() {
            ChainEngine engine = new ChainEngine(params, stores.ledger(), stores.chainStore(),
                stores.nonceStore(), nowMillis, verifier, contractProcessor, boxProcessor,
                tokenProcessor, stateAccumulator);
            engine.genesisSnapshot = snapshot;
            ChainStore store = stores.chainStore();
            // An explicit expectedGenesis wins; otherwise the profile's own pin (null = unpinned).
            // Enforced here, on every boot, so no caller can forget it — and on a non-empty store
            // too, where a pinned profile must never keep running over a different genesis.
            SHA256Hash pin = expectedGenesisHash != null ? expectedGenesisHash : params.expectedGenesisHash();
            if (store.height() == 0) {
                Block genesis = GenesisBlock.initChain(stores.ledger(), params, snapshot, pin);
                store.append(genesis);
            } else if (!GenesisBlock.matches(store.blockAt(GenesisBlock.GENESIS_ID), params, snapshot)) {
                throw new IllegalStateException("Stored genesis does not match network parameters and snapshot");
            } else if (pin != null && !store.blockAt(GenesisBlock.GENESIS_ID).hash().equals(pin)) {
                throw new IllegalStateException("Stored genesis does not match the network's pinned genesis hash "
                    + pin.toHexString());
            }
            checkEmissionScheduleConsistency(params, store);
            // Under the lock even though nothing else can see the engine yet: these three are tier-1
            // methods, and "except at boot" is an exception every future reader would have to
            // rediscover. One uncontended acquisition, once per process.
            engine.runExclusive(() -> {
                engine.reconcilePeripheralStores();
                engine.rebuildDerivedState();
                engine.seedGenesisStateRoot();
            });
            return engine;
        }

        /**
         * Boot-time consistency check (006-emission-fork-activation, data-model.md's boot-time
         * consistency verdict table): a stored tip minted under a DIFFERENT emission schedule
         * than the one now in force must refuse to boot rather than silently extend into a chain
         * no fresh peer can sync. Reads headers only — no body, no ledger state — before the
         * engine's exclusive lock is ever taken. Seven ordered verdicts, first match wins:
         *
         * <ol>
         *   <li>Tip is genesis — nothing minted yet, SKIP.</li>
         *   <li>Tip or parent header unavailable (snapshot bootstrap, pruned prefix) — an
         *       unverifiable tip is not a wrong tip, SKIP.</li>
         *   <li>Parent supply absent AND the curve is scheduled ({@code emissionCurveHeight > 0})
         *       — a prefix-closed supply-less chain can never begin committing under a scheduled
         *       curve, so the schedule is unsatisfiable, REFUSE. Evaluated before rule 4, which
         *       it would otherwise fall through.</li>
         *   <li>Parent AND tip supply both absent, curve never scheduled — a legitimately
         *       supply-less chain, SKIP.</li>
         *   <li>Parent supply absent but the tip commits one anyway (curve never scheduled) —
         *       the same mid-chain-opt-in {@code checkSupply} rejects at add-time
         *       (FR-004 prefix closure), REFUSE. {@code SUPPLY_ABSENT} (-1) is a sentinel, never a
         *       real accounting quantity, so it must never reach rule 6's arithmetic below.</li>
         *   <li>{@code tip.supply() != parent.supply() + Issuance.minted(...)} — the stored tip
         *       was minted under a different rule than the one now in force, REFUSE.</li>
         *   <li>Otherwise, PASS.</li>
         * </ol>
         */
        private static void checkEmissionScheduleConsistency(NetworkParameters params, ChainStore store) {
            long tipHeight = store.height();
            if (tipHeight <= GenesisBlock.GENESIS_ID) {
                return; // Rule 1.
            }
            BlockHeader tip;
            BlockHeader parent;
            try {
                tip = store.headerAt(tipHeight);
                parent = store.headerAt(tipHeight - 1);
            } catch (IllegalArgumentException e) {
                // ChainStore#blockAt's documented contract for a missing-or-pruned height —
                // anything else is a real bug and must not be swallowed here.
                return; // Rule 2: an unverifiable tip is not a wrong tip.
            }
            long parentSupply = parent.supply();
            long tipSupply = tip.supply();
            if (parentSupply == BlockImpl.SUPPLY_ABSENT) {
                if (params.emissionCurveHeight() > 0) {
                    throw new IllegalStateException(bootRefusalMessage(params, tipHeight,
                        "no committed parent supply to schedule the curve against",
                        "the chain can never satisfy the scheduled emission curve — recreate the "
                            + "data directory under the current network parameters"));
                }
                if (tipSupply == BlockImpl.SUPPLY_ABSENT) {
                    return; // Rule 4.
                }
                // Rule 5: a supply-less parent whose child commits a real supply anyway broke
                // prefix closure somewhere the ordinary addBlock path never saw it happen (a
                // manufactured or corrupted store) -- REFUSE here rather than falling through to
                // rule 6, which would otherwise feed the SUPPLY_ABSENT sentinel (-1) into
                // Math.addExact as if it were a real committed supply.
                throw new IllegalStateException(bootRefusalMessage(params, tipHeight,
                    "parent commits no supply but the tip commits " + tipSupply,
                    "the stored tip broke supply prefix-closure — recreate the data directory "
                        + "under the current network parameters"));
            }
            // Rule 6 is the ONE supply rule (SupplyGate, 009-native-coin-burn: OI-4's collapse) —
            // the same verdict the addBlock gate and header sync enforce. The boot-refusal
            // message below is preserved verbatim: network, both height-gated emission
            // constants, expected, found, remedy.
            SupplyGate.Verdict verdict = SupplyGate.check(params, tipHeight, parentSupply,
                tipSupply, tip.difficulty(), tip.uncles());
            if (verdict == SupplyGate.Verdict.OK) {
                return; // Rule 7: PASS.
            }
            if (verdict == SupplyGate.Verdict.OVERFLOW) {
                // Mirrors checkSupply's own guard: an overflowing identity can never be satisfied
                // by any legal long, so it is rejected rather than crashing boot (FR-014 -- checked
                // arithmetic never wraps, and a boot refusal must never surface a raw stack trace).
                throw new IllegalStateException(bootRefusalMessage(params, tipHeight,
                    "the accounting identity overflows for the stored parent supply",
                    "the stored tip cannot be verified against the emission schedule now in force "
                        + "— recreate the data directory under the current network parameters"));
            }
            long expected = Math.addExact(parentSupply,
                Issuance.minted(params, tipHeight, parentSupply, tip.difficulty(), tip.uncles()));
            throw new IllegalStateException(bootRefusalMessage(params, tipHeight,
                "expected supply " + expected + ", found " + tipSupply,
                "the stored tip was minted under a different emission schedule than the one "
                    + "now in force — recreate the data directory under the current network "
                    + "parameters"));
        }

        /** Consensus quantities and the network name only — no data-directory path, no stack
         *  trace text, no secret (FR-014). The message names BOTH height-gated emission
         *  constants — the curve activation height and the decay-start height — so an operator
         *  whose tip was minted under a different schedule can tell at a glance which consensus
         *  constant moved (008 T021, FR-024); rule 6 itself already covers the decay's behaviour
         *  through {@code Issuance.minted}'s dispatch, so the message is the only change. */
        private static String bootRefusalMessage(NetworkParameters params, long tipHeight,
                String detail, String remedy) {
            return "Stored chain tip at height " + tipHeight + " on network '" + params.networkName()
                + "' (emissionCurveHeight=" + params.emissionCurveHeight()
                + ", decayStartHeight=" + params.decayStartHeight()
                + ") is inconsistent with the emission rule now in force: " + detail + ". Remedy: "
                + remedy + ".";
        }
    }

    /**
     * Boot recovery for a torn multi-store commit (audit S3) or a torn popBlock revert (audit:
     * revert-path tear). A block's state commits in program order — contract, box, token
     * processors, then the state accumulator, then the atomic block/height/ledger batch last —
     * and a pop lands the height/ledger batch FIRST and reverts the peripherals SECOND, so any
     * crash, in either direction, leaves the peripheral stores one (or, on a power loss, more)
     * block AHEAD of the chain height with their undo journals still present. Rewind each back
     * down to the chain height using its per-block undo journal, so the node comes up at one
     * consistent height instead of wedging on the next block's state-root check. Bounded by the
     * reorg window: journals older than that are gone (a deeper tear is unrecoverable —
     * impossible on a clean process crash, only on a power loss without per-store fsync).
     *
     * <p>Processor {@code revertBlock} is a no-op when there is no journal at that height, so sweeping
     * the window is safe on a normal (untorn) boot; the accumulator's is not, so it is driven by its
     * exact committed height.
     */
    private void reconcilePeripheralStores() {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        long chainHeight = store.height();
        if (stateAccumulator != null) {
            for (long h = stateAccumulator.committedHeight(); h > chainHeight; h--) {
                stateAccumulator.revertBlock(h);
            }
        }
        // The ledger's undo journal rewinds the same way: a torn commit (or a power loss leaving
        // the ledger a block ahead) must not leave ledger mutations without their block. No-op
        // when the height has no journal, so sweeping the window is safe on a normal boot (audit:
        // one undo protocol, and a journal for the ledger).
        for (long h = chainHeight + params.maxReorgDepth(); h > chainHeight; h--) {
            ledger.revertBlock(h);
        }
        long scanTop = chainHeight + params.maxReorgDepth();
        for (long h = scanTop; h > chainHeight; h--) {
            revertStateDomains(h);
        }
    }

    /**
     * Seeds the state accumulator with the genesis ledger (the snapshot balances) at
     * height {@link GenesisBlock#GENESIS_ID}, so block 2's state root builds on it. Only
     * supported from genesis: enabling the accumulator on an already-populated chain would
     * need a full replay, which is rejected here rather than committing a wrong root.
     */
    /**
     * Undoes {@code height} in every per-block state domain, in the canonical order.
     *
     * <p>Replaces four byte-identical hand-written triplets (boot reconciliation, the two addBlock
     * state-root rejections, and popBlock), whose only relationship to Executor's commit order was
     * a comment. The state accumulator is deliberately NOT in this walk: its revertBlock throws on
     * an unjournalled height where a processor's is a documented no-op, and its position differs
     * per site — first during reconciliation, last in popBlock, absent from the stampStateRoot undo
     * because that path uses dryApply. Folding it in would change three orderings silently and turn
     * a fail-loud into a fail-silent.
     */
    private void revertStateDomains(long height) {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        for (BlockStateProcessor domain : stateDomains) {
            domain.revertBlock(height);
        }
    }

    private void seedGenesisStateRoot() {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        if (stateAccumulator == null || stateAccumulator.isSeeded()) {
            return;
        }
        if (store.height() > GenesisBlock.GENESIS_ID) {
            throw new IllegalStateException(
                "state accumulator must be enabled from genesis (chain already at height " + store.height() + ")");
        }
        List<rhizome.core.state.StateChange> changes = new ArrayList<>();
        for (var e : genesisSnapshot.balances().entrySet()) {
            long bal = e.getValue().amount();
            if (bal != 0) {
                changes.add(rhizome.core.state.StateChange.set(
                    rhizome.core.state.StateKeys.LEDGER, e.getKey().toBytes(),
                    BlockStateChanges.longBytesBE(bal)));
            }
        }
        stateAccumulator.applyBlock(GenesisBlock.GENESIS_ID, changes);
    }

    public ExecutionStatus addBlock(Block block) {
        return addBlock(block, null, false);
    }

    /**
     * Re-applies a block that was already canonical on this node — the restore half of a rejected
     * reorg. It is validated exactly like {@link #addBlock} EXCEPT that its uncle references are
     * trusted rather than re-checked against the orphan pool: those uncles passed full validation
     * when the block was first accepted, but the pool is a bounded LRU that a hostile peer can churn
     * (spraying cheap orphans) so a referenced uncle may have been evicted meanwhile. Re-deriving the
     * uncle work from the block's own committed references — instead of failing the restore and
     * throwing "a full resync is required" — lets an honest node recover its own suffix without the
     * orphan pool being a remote liveness lever (audit V5). Uncle rewards come from the same committed
     * references (via the Executor), so they are applied identically with or without the pool.
     *
     * <p>The block's own PoW is ALSO not re-verified when the block's header is identical to one
     * the reorg captured before popping it (audit: restore re-hashes): that exact (hash, nonce)
     * pair proved its work when first accepted, and PoW validity is tip-independent.
     * {@link RestoreProof#provenNonces} membership is the gate — any other block (mutated or
     * fabricated) misses it and gets the full memory-hard check. Only the PoW is skipped: id
     * continuity, timestamps, difficulty, merkle root, nonces, the uncle structural bounds and the
     * full state re-application all still run.
     *
     * <p>Package-private (audit F2): only the in-package synchronizers may drive the trusted path,
     * and even they get the pool-free STRUCTURAL bounds on the committed refs (count cap,
     * distinctness, difficulty range — see {@link #uncleWorkFromRefs}), so a fabricated block can
     * never mint uncle work a normal {@link #addBlock} would have rejected.
     */
    ExecutionStatus restoreBlock(Block block, RestoreProof proof) {
        return addBlock(block, proof, false);
    }

    /**
     * Applies a body during headers-first sync whose proof of work is ALREADY proven — its hash equals
     * a header that {@link HeaderChain#validate} PoW-verified (memory-hard Pufferfish2). Skips only the
     * redundant re-run of that same memory-hard hash in {@link #addBlock}; every other check (merkle
     * root, account nonces, difficulty, uncles, state root, executor) runs in full. PoW is the single
     * most expensive validation step, so not re-hashing every synced body roughly halves body-sync CPU.
     *
     * <p><b>Caller contract (audit P4):</b> the caller MUST have confirmed {@code block.hash()} equals
     * an already-PoW-validated header for this height before calling this — otherwise it accepts
     * unproven work. Only {@link HeaderSynchronizer#applyBodies} does so, immediately after its
     * hash-equality check against the {@code HeaderChain}-validated branch. Package-private so no
     * external caller can reach the PoW-skipping path.
     */
    ExecutionStatus addValidatedBody(Block block) {
        return addBlock(block, null, true);
    }

    /**
     * @param restore the proof of a trusted restore (see {@link #restoreBlock}), or {@code null}
     *                for a block that arrives like any other
     */
    private ExecutionStatus addBlock(Block block, RestoreProof restore, boolean trustedPow) {
        boolean trustedRestore = restore != null;
        lock.lock();
        try {
            // Degraded barrier (audit 17th pass): after a failed post-pop peripheral revert or a
            // failed post-reorg restore, the local state is suspect — a peripheral store may sit
            // AHEAD of the height (its receipts would be silently overwritten by a new block at
            // that height, destroying the journal boot recovery needs), or the chain is shorter
            // than it was. Refuse every NEW-tip write — gossip, /submit, production and
            // peer-branch adoption alike — instead of entrenching state boot recovery has not
            // repaired. Only the trusted RESTORE path bypasses the barrier: it re-applies this
            // node's own already-canonical suffix and clears the flag on success
            // (ChainSynchronizer.restore), so the barrier cannot wedge recovery — and a degraded
            // node refusing work is exactly the fail-loud signal that a restart is required.
            if (!trustedRestore && isDegraded()) {
                return NODE_DEGRADED;
            }
            // Reorg-window guard (audit: non-atomic reorg window). Checked UNDER the lock, and the
            // window is opened under the same lock (HeaderSynchronizer's phase 1 runs begin inside
            // the capture+pop withConsistentView), so no new-tip block can slip between the window
            // opening and the first pop: while a non-atomic reorg holds the chain truncated at the
            // fork height, refuse NEW tip blocks (gossip, /submit, local production) instead of
            // accepting one the restore would destroy. The window CLOSES outside the lock (finally,
            // after the restore/adopt view completes), which can only delay an acceptance by one
            // IS_SYNCING retry — benign, never a lost block. The trusted paths bypass the guard:
            // restoreBlock re-adds our own suffix and addValidatedBody applies the proven branch —
            // both driven by the synchronizer that opened the window.
            if (!trustedRestore && !trustedPow && reorgWindowOpen.get()) {
                return IS_SYNCING;
            }
            Block b = block;
            long height = store.height();

            if (b.id() != height + 1) {
                return INVALID_BLOCK_ID;
            }
            if (block.transactions().isEmpty()
                || block.transactions().size() > params.maxTransactionsPerBlock()) {
                return INVALID_TRANSACTION_COUNT; // must at least carry a coinbase
            }
            // One canonical vote rule at the consensus gate, not just in the codecs (audit F1):
            // BlockDto/HeaderCodec already reject |vote| > 2 on the wire, but a block arriving via
            // JSON or the local producer must meet the same bound before its vote can reach the
            // epoch tally. Cheap and structural, so it runs with the other pre-PoW checks.
            if (Math.abs((long) b.vote()) > 2) {
                return INVALID_VOTE;
            }
            // Bound the block's serialized size (cheap, before any expensive work) so a
            // block laden with contract payloads cannot be a download/storage DoS.
            if (block.serializedSize() > params.maxBlockSizeBytes()) {
                return BLOCK_TOO_LARGE;
            }
            // Static checkpoint: at a pinned height, only the published hash passes.
            SHA256Hash checkpoint = params.checkpoints().get(height + 1);
            if (checkpoint != null && !block.hash().equals(checkpoint)) {
                return HEADER_HASH_INVALID;
            }
            // Parent linkage and pacing need only the parent HEADER — a snap-synced node
            // holds headers (not bodies) below its pivot, and this path must still work.
            BlockHeader parent = store.headerAt(height);
            if (!b.lastBlockHash().equals(parent.hash())) {
                return INVALID_LASTBLOCK_HASH;
            }
            if (b.timestamp() <= medianTimePast()) {
                return BLOCK_TIMESTAMP_TOO_OLD;
            }
            // Consensus rate limit: a block must be at least minBlockTimeSec after its
            // parent. Enforced by every node, so it caps block production for everyone
            // (majority miner included), unlike the producer's local pacing.
            if (b.timestamp() < parent.timestamp() + params.minBlockTimeSec() * 1000L) {
                return BLOCK_TIMESTAMP_TOO_CLOSE;
            }
            // Not on a trusted restore: this block was canonical here a moment ago, so it met the bound
            // when it arrived. The wall clock is the one input of this method that can move backwards
            // (a time server's correction), and refusing our own branch over it left the node
            // truncated and degraded (REORG-24).
            if (!trustedRestore
                    && b.timestamp() > nowMillis.getAsLong() + params.maxFutureBlockTimeSec() * 1000L) {
                return BLOCK_TIMESTAMP_IN_FUTURE;
            }
            if (b.difficulty() != currentDifficulty) {
                return INVALID_DIFFICULTY;
            }
            // Supply accounting (§ supply header commitment, FR-003/FR-004/FR-006): cheap,
            // header-only integer arithmetic reading only `parent` (never ledger state), so it
            // sits with the other structural checks -- after difficulty, well before
            // merkle/nonces/PoW (DoS armor ordering, WHITEPAPER §3.5).
            ExecutionStatus supplyStatus = checkSupply(b, parent);
            if (supplyStatus != SUCCESS) {
                return supplyStatus;
            }
            if (!computeMerkleRoot(block).equals(b.merkleRoot())) {
                return INVALID_MERKLE_ROOT;
            }
            // Proof of work, verified last so an invalid block can't burn CPU (a known DoS lesson) — unless
            // the caller already proved it: a headers-first-synced body whose hash equals a header
            // HeaderChain.validate PoW-verified carries the same memory-hard proof, so re-hashing it is
            // pure waste (audit P4). trustedPow is reachable only via addValidatedBody, whose contract
            // pins that hash-equality guarantee. On the trusted-restore path the same skip applies when
            // the block's header is identical to a block the reorg captured before popping it — hash
            // match PLUS the proven nonce (the hash preimage does not commit the nonce). Anything else
            // re-checks in full.
            boolean powAlreadyProven = trustedPow
                || (trustedRestore && b.nonce().equals(restore.provenNonces().get(block.hash())));
            if (!powAlreadyProven && !block.verifyNonce(params.powAlgorithm(), params.powCostsAt(b.id()))) {
                return INVALID_NONCE;
            }
            // Account-nonce sequencing is body work: up to maxTransactionsPerBlock nonceStore reads
            // per block, so it runs only once the block's own PoW is proven (an unmined spray of
            // 25 000-sender blocks used to cost 25 000 reads each before the hash was ever checked).
            ExecutionStatus nonceCheck = checkAccountNonces(block);
            if (nonceCheck != SUCCESS) {
                return nonceCheck;
            }

            // Structural uncle checks (GHOST): bounded count, distinct, none is the parent, and each
            // referenced orphan is PoW-verified (memory-hard) for its work weight. Deliberately AFTER
            // the block's OWN PoW: a submitted block triggers up to maxUnclesPerBlock memory-hard uncle
            // hashes, and running them before line-277 let a PoW-free /submit force ~3x the hashing the
            // submitPowGate budgets (one own hash) — an event-loop DoS under the consensus lock. Gating
            // uncle verification behind the block's proven work means an attacker must do real PoW
            // before any uncle hashing runs, so it is no longer a cheap amplifier (audit 5th-pass,
            // consensus/crypto Finding: uncle-PoW-before-block-PoW).
            BigInteger uncleWork;
            if (trustedRestore) {
                // Trust our own previously-validated block's uncle refs (the pool may have been
                // churned since, audit V5) — but still enforce the pool-free STRUCTURAL bounds the
                // committed refs carry on their own (audit F2): count cap, distinct hashes and
                // minDifficulty <= ref.difficulty() <= block.difficulty(). A fabricated block passed
                // to this trusted path can then never inflate uncle work/rewards beyond what a
                // normal addBlock would accept.
                uncleWork = uncles.uncleWorkFromRefs(b);
                if (uncleWork == null) {
                    return INVALID_UNCLES;
                }
            } else {
                uncleWork = uncles.validateUncles(b, store);
                if (uncleWork == null) {
                    return INVALID_UNCLES;
                }
            }

            java.util.Set<PublicAddress> touched = stateAccumulator == null ? null : new java.util.HashSet<>();
            // Open a block commit: the ledger writes below stage in the store and flush atomically with
            // the block/height in store.append, so a crash can never leave the ledger ahead of the
            // height (audit S3). Every exit before append must discard the staged writes, so the whole
            // mutation runs under a finally.
            store.beginBlockCommit();
            boolean appended = false;
            try {
                ExecutionStatus status;
                try {
                    status = Executor.executeBlock(
                        block, ledger, store::hasTransaction, params, verifier,
                        contractProcessor, boxProcessor, tokenProcessor, touched, parent.supply()).status();
                } catch (RuntimeException | Error e) {
                    unwindFailedExecution(b.id(), e);
                    throw e;
                }
                if (status != SUCCESS) {
                    return status;
                }

                // Authenticated state root: fold this block's state changes into the accumulator
                // and require the resulting root to equal the header's. On mismatch the block was
                // fully applied, so undo it (ledger + processors + accumulator) before rejecting.
                if (stateAccumulator != null) {
                    long height2 = b.id();
                    byte[] newRoot;
                    try {
                        newRoot = stateAccumulator.applyBlock(height2, collectStateChanges(block, touched, height2));
                    } catch (RuntimeException | Error e) {
                        unwindFailedCommit(block, height2, parent.supply(), e);
                        throw e;
                    }
                    if (!java.util.Arrays.equals(newRoot, b.stateRoot().toBytes())) {
                        stateAccumulator.revertBlock(height2);
                        Executor.rollbackBlock(block, ledger, contractProcessor, boxProcessor, height2,
                            params, parent.supply());
                        revertStateDomains(height2);
                        return INVALID_STATE_ROOT;
                    }
                } else if (!java.util.Arrays.equals(b.stateRoot().toBytes(),
                        rhizome.crypto.SHA256Hash.empty().toBytes())) {
                    // No accumulator to recompute the root, yet the block commits a non-empty one we
                    // cannot verify. Accepting it blindly would fork this node from every validating
                    // node (audit M6: state-root validation must not depend on local configuration),
                    // so refuse a block whose committed state we are unable to check.
                    Executor.rollbackBlock(block, ledger, contractProcessor, boxProcessor, b.id(),
                        params, parent.supply());
                    revertStateDomains(b.id());
                    return INVALID_STATE_ROOT;
                }

                // Nonce updates are derived purely from the block, so stage them BEFORE the
                // append: they flush in the SAME atomic batch as the block/height/ledger instead
                // of one synced put per sender after it (audit perf: per-sender fsync). On a
                // failed append the staged values are discarded, exactly as they were previously
                // never written.
                try {
                    commitAccountNonces(block);
                    nonceStore.markSyncedThrough(b.id()); // nonces now reflect this new tip
                    // Flushes the staged ledger + nonce writes + block + height + the referenced uncle
                    // bodies in one batch. Bodies are persisted BEFORE the bounded orphan pool's LRU
                    // can evict them (audit: uncle-sync blocker): a block carries only UncleRefs, so
                    // peers syncing past this height fetch the bodies from us (PeerSource.orphan →
                    // orphanBlock). On a trusted restore the pool may have lost the body, so the
                    // bodies the reorg captured with the block are re-offered here.
                    store.append(block, uncleBodiesFor(block, restore));
                } catch (RuntimeException | Error e) {
                    unwindFailedCommit(block, b.id(), parent.supply(), e);
                    throw e;
                }
                appended = true;
                // Slide the median-time window forward: the new tip enters, the oldest leaves (P6).
                mtpWindow.addLast(b.timestamp());
                if (mtpWindow.size() > params.medianTimeWindow()) {
                    mtpWindow.removeFirst();
                }
                totalWork = totalWork.add(BlockWork.of(b.difficulty())).add(uncleWork);
                baseWork = baseWork.add(BlockWork.of(b.difficulty()));
                uncleWorkByHeight.put((long) b.id(), uncleWork);
                currentDifficulty = computeDifficultyFromChain();
                applyVotingAt(b.id()); // tally this epoch's votes if a boundary; effective next block
                // Every retention prune below is tip-indexed: it drops what lies deeper than
                // maxReorgDepth behind this block. While a reorg window is open that is exactly
                // wrong — the synchronizer has applied up to MAX_HEADER_WINDOW peer blocks above
                // the fork before it decides adoption, and a failed exchange must pop every one of
                // them again (ReorgSupport.restore), which needs the undo data of all of them, not
                // of the last maxReorgDepth. So the prunes wait: at most MAX_HEADER_WINDOW heights
                // of undo data stay retained during a window. Each prune takes a cutoff height, so
                // the first block applied with the window closed drops everything past the
                // retention in one go and the node is back to keeping maxReorgDepth.
                if (!reorgWindowOpen.get()) {
                    pruneRetentionOf(b.id());
                }
                if (onBlockApplied != null) {
                    onBlockApplied.accept(b.id()); // fast/non-blocking by contract (see setter)
                }
                return SUCCESS;
            } finally {
                if (!appended) {
                    store.discardBlockCommit(); // drop the staged (and possibly rolled-back) ledger writes
                }
            }
        } catch (RuntimeException | Error e) {
            degradeIfAStoreRefusedAWrite(e);
            throw e;
        } finally {
            lock.unlock();
        }
    }

    /**
     * The retention prune of a block that already stands: its failure is logged, not thrown, because
     * {@code addBlock} would then report as failed a block the chain holds. Nothing is lost: each
     * prune takes a cutoff height, so a later one drops what this one left (PERS-15).
     */
    private void pruneRetentionOf(long tip) {
        try {
            pruneTipIndexedRetention(tip);
        } catch (RuntimeException e) {
            log.error("retention prune after block {} failed; the block stands and a later prune covers it", tip, e);
            degradeIfAStoreRefusedAWrite(e);
        }
    }

    /**
     * Marks the node degraded, restart required, when {@code failure} comes from a store that refused
     * a write ({@link StoreWriteException}: a full disk, an I/O error). The unwind may well have
     * succeeded and the chain be exact, but the store takes no further write in this process, so
     * every later block would fail on a node that looks healthy. A restart-required mark already set
     * by a failed unwind keeps its own, more precise reason.
     */
    private void degradeIfAStoreRefusedAWrite(Throwable failure) {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof StoreWriteException) {
                if (!(isDegraded() && degradedRestartRequired.get())) {
                    markDegraded("a store refused a write (" + t.getMessage() + ") — restart required, once the"
                        + " disk is checked; new-tip blocks are refused until then", true);
                }
                log.error("node degraded: {}", degradedState.get(), failure);
                return;
            }
        }
    }

    /** The bodies of {@code block}'s uncles that this node holds: the live pool, else the restore's captured copy. */
    private Map<SHA256Hash, Block> uncleBodiesFor(Block block, RestoreProof restore) {
        Map<SHA256Hash, Block> bodies = new HashMap<>();
        for (UncleRef ref : block.uncles()) {
            Block body = uncles.pooled(ref.hash());
            if (body == null && restore != null) {
                body = restore.uncleBodies().get(ref.hash());
            }
            if (body != null) {
                bodies.put(ref.hash(), body);
            }
        }
        return bodies;
    }

    /**
     * A throwable between the domain commit (Executor.executeBlock commits contract/box/token
     * batches at {@code height}) and the atomic append: those stores sit AT {@code height} with
     * their journals while the chain is at height-1, and the next block at {@code height} would
     * die on "already has a journal" forever. Undo them exactly as the state-root rejection does.
     * If the undo itself fails the peripherals are ahead of the chain for good, so mark the node
     * degraded restart-required (boot reconciliation rewinds them), as a torn pop does. The caller
     * rethrows {@code cause}.
     */
    private void unwindFailedCommit(Block block, long height, long parentSupply, Throwable cause) {
        try {
            if (stateAccumulator != null && stateAccumulator.committedHeight() >= height) {
                stateAccumulator.revertBlock(height);
            }
            Executor.rollbackBlock(block, ledger, contractProcessor, boxProcessor, height, params, parentSupply);
            revertStateDomains(height);
            // Idempotent (sets each sender back to the block's own lowest nonce) whether or not
            // commitAccountNonces got that far; a staged (RocksDB) nonce write is discarded anyway.
            revertAccountNonces(block);
            nonceStore.markSyncedThrough(height - 1);
        } catch (RuntimeException | Error revertFailure) {
            cause.addSuppressed(revertFailure);
            markDegraded("commit of block " + height + " failed (" + cause.getMessage() + ") and its"
                + " rollback failed too (" + revertFailure.getMessage() + ") — a peripheral store is"
                + " ahead of the chain height; new-tip blocks are refused until the node restarts"
                + " into boot recovery", true);
        }
    }

    /**
     * {@code Executor.executeBlock} threw. It has already undone its own ledger ops and dropped
     * every open session, but a domain whose commit had already succeeded stands AT {@code height}
     * with its journal while the chain is at height-1 — the next block at that height would die on
     * "already has a journal" forever. This is the executor-side twin of {@link #unwindFailedCommit},
     * which covers a failure AFTER the executor returned.
     *
     * <p>{@code revertBlock} of a height a domain never committed is a no-op, so the walk needs no
     * record of how far the commit loop got, and it also cleans up the domain whose own commit
     * threw halfway. The ledger is deliberately left alone: the executor reverted exactly the ops
     * it applied, and replaying {@code Executor.rollbackBlock} would revert them a second time.
     * If the revert itself fails a domain is ahead of the chain for good, so mark the node degraded
     * restart-required (boot reconciliation rewinds it). The caller rethrows {@code cause}.
     *
     * <p>Every caller runs under the lock with {@code height == store.height() + 1}. A height at or
     * below the tip belongs to a standing block, whose journals this walk would consume, so it is
     * never reverted here.
     */
    private void unwindFailedExecution(long height, Throwable cause) {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        if (height <= store.height()) {
            return;
        }
        try {
            revertStateDomains(height);
        } catch (RuntimeException | Error revertFailure) {
            cause.addSuppressed(revertFailure);
            markDegraded("execution of block " + height + " failed (" + cause.getMessage() + ") and the"
                + " rollback of its committed state domains failed too (" + revertFailure.getMessage()
                + ") — a state domain is ahead of the chain height; new-tip blocks are refused until"
                + " the node restarts into boot recovery", true);
        }
    }

    /**
     * The producer's dry run threw AFTER {@code Executor.executeBlock} succeeded: the candidate's
     * ledger ops are applied, its domains committed and journaled at {@code height} (the live
     * stores, not an overlay — {@code store.discardBlockCommit} drops only the staged ledger
     * writes). Undo them the way a rejected block is undone, so the next stamp and the block that
     * finally lands at this height do not die on "already has a journal".
     *
     * <p>{@code reverting} says the failure came from that very undo ({@code rollbackBlock} or
     * {@code revertStateDomains} at the end of the dry run): replaying it would revert the ledger a
     * second time, so the stores are in an unknown state and only boot recovery can repair them.
     * Likewise if this unwind fails. Either way the node is marked degraded restart-required. The
     * caller rethrows {@code cause}.
     */
    private void unwindFailedStamp(Block candidate, long height, long parentSupply, boolean reverting,
                                   Throwable cause) {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        if (!reverting) {
            try {
                Executor.rollbackBlock(candidate, ledger, contractProcessor, boxProcessor, height, params,
                    parentSupply);
                revertStateDomains(height);
                return;
            } catch (RuntimeException | Error revertFailure) {
                cause.addSuppressed(revertFailure);
            }
        }
        markDegraded("dry run of block " + height + " failed (" + cause.getMessage() + ") and its state could"
            + " not be rolled back — a state domain may be ahead of the chain height; new-tip blocks are"
            + " refused until the node restarts into boot recovery", true);
    }

    /**
     * Called with the height of every successfully applied block — whatever the entry
     * path (API submit, gossip, sync, local producer). Runs while the engine lock is
     * held, so the listener must be fast and non-blocking (e.g. hand off to a queue or
     * an event loop); it must not call back into the engine.
     */
    public void setOnBlockApplied(java.util.function.LongConsumer listener) {
        this.onBlockApplied = listener;
    }

    /**
     * Removes the tip block (never genesis), reverting ledger and nonces. Package-private
     * (audit: unguarded public popBlock): truncating the canonical chain is a
     * synchronizer-only operation — tests and recovery simulations use
     * {@code ChainEngineTestAccess.popBlock(engine)}, which lives in this module's test fixtures
     * (not in {@code src/main}, so it is absent from the runtime jar).
     * <p>Crash-consistency ordering (audit: revert-path tear): the height/ledger batch lands
     * FIRST, the peripheral reverts (contract, box, token, state) SECOND. A crash before the
     * pop leaves every store at the old height (staged ledger writes are discarded); a crash
     * during the peripheral phase leaves those stores AHEAD of the height with their undo
     * journals still present — the exact torn-commit shape {@link #reconcilePeripheralStores}
     * rewinds at boot. Reverting the peripherals BEFORE the pop instead consumed each store's
     * journal and receipts while the chain still sat at the old height: a reverse-direction
     * tear no recovery pass could detect, wedging the node on its fork or silently diverging
     * its state.
     * <p>Refuses BEFORE it changes anything — an {@link IllegalStateException}, node not marked
     * degraded — when the undo data of the tip is gone ({@link #undoDataGone}). Past retention the
     * ledger would be reverted by arithmetic, the domains' journal-less {@code revertBlock} would
     * no-op, and the state accumulator would then either throw on its missing root, leaving the
     * node half unwound and degraded, or, while its amortised prune lags, not notice at all.
     */
    void popBlock() {
        lock.lock();
        try {
            long height = store.height();
            if (height <= GenesisBlock.GENESIS_ID) {
                throw new IllegalStateException("Cannot pop genesis");
            }
            String gone = undoDataGone(height);
            if (gone != null) {
                throw new IllegalStateException(
                    "Cannot pop block " + height + ": its undo data is gone (" + gone + ")");
            }
            Block tip = store.tip();
            // Stage the ledger reversals so store.pop() flushes them atomically with the height
            // decrement — the pop is then atomic for the ledger too (audit S3). rollbackBlock only
            // READS the peripherals' receipts (still present at this point: they are dropped by
            // the revert phase below, after the height has moved).
            store.beginBlockCommit();
            boolean popped = false;
            try {
                // The parent's committed supply feeds the journal-less burn re-derivation
                // (009 T041): the parent is this pop's own chain context, read before it moves.
                Executor.rollbackBlock(tip, ledger, contractProcessor, boxProcessor, height, params,
                    store.headerAt(height - 1).supply());
                // Stage the nonce reversals BEFORE the pop so they flush in the same atomic batch
                // as the height decrement (audit perf: per-sender fsync) — derived purely from the
                // popped tip, so on a failed pop they are discarded, as they were previously never
                // written.
                revertAccountNonces(tip);
                nonceStore.markSyncedThrough(height - 1); // nonces now reflect the tip after the pop
                store.pop(); // flushes the staged ledger + nonce reversals + height decrement in one batch
                popped = true;
            } finally {
                if (!popped) {
                    store.discardBlockCommit();
                }
            }
            // The height has moved: FIRST bring the in-memory view down to H-1 so it always
            // agrees with the store, even if a peripheral revert below fails (audit 17th pass:
            // throwing out of popBlock with the memory bookkeeping skipped left totalWork, the
            // MTP window and currentDifficulty describing a chain that no longer existed).
            // Slide the median-time window back one block (P6): the popped tip leaves the window, and a
            // lower height re-enters at the front when the chain is still taller than the window.
            mtpWindow.removeLast();
            if (height - params.medianTimeWindow() >= GenesisBlock.GENESIS_ID) {
                mtpWindow.addFirst(store.headerAt(height - params.medianTimeWindow()).timestamp());
            }
            // Drop any memoised retarget-boundary difficulty at or above the popped height: the block
            // (hence a boundary's timestamps) may be rewritten by the reorg, so those cached values are
            // no longer trusted and are recomputed on demand. Buried boundaries below stay valid (P1).
            difficultyByBoundary.tailMap(height, true).clear();
            // Drop the vote tally established at this height (if it was an epoch boundary),
            // restoring the previous epoch's params — reorg-safe without a reversible tally.
            if (voteParamsByBoundary.remove(height) != null) {
                syncVoteableHolder();
            }
            BigInteger uncleWork = uncleWorkByHeight.remove(height);
            totalWork = totalWork.subtract(BlockWork.of(tip.difficulty()));
            baseWork = baseWork.subtract(BlockWork.of(tip.difficulty()));
            if (uncleWork != null) {
                totalWork = totalWork.subtract(uncleWork);
            }
            currentDifficulty = computeDifficultyFromChain();
            // THEN revert the peripheral stores (each restores from its own journal and drops
            // journal + receipts in one atomic unit). A failure here is a recoverable tear: the
            // ledger, height and in-memory state all agree at H-1, and every peripheral not yet
            // reverted is AHEAD of the height with its journal intact — exactly the direction
            // reconcilePeripheralStores rewinds at boot. Mark the node degraded restart-required:
            // the addBlock barrier then refuses every new-tip write until the operator restarts
            // into boot recovery (a restore never rewinds the torn peripheral, so it cannot
            // clear the mark).
            try {
                revertStateDomains(height); // undo this block's contract/box/token changes
                if (stateAccumulator != null) {
                    stateAccumulator.revertBlock(height); // move the state root back one block
                }
            } catch (RuntimeException e) {
                markDegraded("peripheral revert failed after popping block " + height
                    + " (" + e.getMessage() + ") — a peripheral store is ahead of the chain"
                    + " height; new-tip blocks are refused until the node restarts into boot"
                    + " recovery (a restore cannot clear this mark)", true);
                throw e;
            }
        } catch (RuntimeException | Error e) {
            degradeIfAStoreRefusedAWrite(e);
            throw e;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Whether {@code depth} pops from the current tip can ALL be done: the undo data of every
     * height from {@code tip - depth + 1} up is held and genesis is not reached. Answers from
     * {@link #undoDataGone} for the lowest of them, so it reads availability, never a depth measured
     * from the tip — a tip that has shrunk below an earlier retention floor can be within
     * {@code maxReorgDepth} of a fork and still unable to reach it. Pure and cheap (two lookups):
     * the synchronizers ask it before their first pop, because a pop loop that meets the floor
     * half way leaves the node truncated there with its captured local branch lost.
     * Package-private like {@link #popBlock}, for the same reason.
     */
    boolean canPop(long depth) {
        lock.lock();
        try {
            long lowest = store.height() - depth + 1; // the deepest block the run would pop
            return depth <= 0 || (lowest > GenesisBlock.GENESIS_ID && undoDataGone(lowest) == null);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Why {@code height} can no longer be popped, or {@code null} when its undo data is held. Two
     * independent facts, both read as AVAILABILITY rather than as a depth from the current tip —
     * a reorg window legitimately pops far more than {@code maxReorgDepth} blocks off a peer
     * branch, because it suspends the prunes (see {@link #addBlock}):
     * <ul>
     *   <li>{@link #undoPrunedThrough}: the highest cutoff any retention prune has run with. The
     *       ledger and every state domain journal only blocks that mutate, so an absent journal
     *       cannot be told from "nothing to undo"; the cutoff is what says it was dropped.</li>
     *   <li>the state root of {@code height - 1}, the one per-height record that exists for every
     *       block, which {@code StateAccumulator.revertBlock} needs. It is never what refuses a
     *       pop the cutoff allows on a healthy node, but it is the only evidence on a node whose
     *       history was never held (a snapshot-bootstrapped one).</li>
     * </ul>
     */
    private String undoDataGone(long height) {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        if (height <= undoPrunedThrough) {
            return "retention has dropped the journals and state roots of every height through "
                + undoPrunedThrough;
        }
        if (stateAccumulator != null && stateAccumulator.rootAt(height - 1) == null) {
            return "no state root is recorded at height " + (height - 1);
        }
        return null;
    }

    public long height() {
        lock.lock();
        try {
            return store.height();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Runs {@code action} while holding the engine lock: any in-flight block application
     * has finished and no new one can start until it returns. Used at shutdown to quiesce
     * writers before the underlying stores are closed — closing a native store handle while
     * another thread is inside a write corrupts the native heap (observed as a JVM abort
     * once writes became fsynced, audit F3).
     */
    public void runExclusive(Runnable action) {
        lock.lock();
        try {
            action.run();
        } finally {
            lock.unlock();
        }
    }

    // ---- reorg window (non-atomic synchronizer reorgs) ----

    /**
     * Opens the reorg window: while open, new-tip {@link #addBlock} fails fast (IS_SYNCING) and the
     * block producer stands down. Called by an in-package synchronizer UNDER the engine lock —
     * atomically with the capture+pop phase of a non-atomic pop → body-apply → restore/adopt
     * sequence — and closed in try/finally after the restore/adopt (outside the lock, which can
     * only delay an acceptance by one IS_SYNCING retry). NEVER held across downloads (the body
     * apply runs outside the lock by design).
     *
     * <p>An open window also suspends every tip-indexed retention prune — the engine's own, the
     * state domains', the accumulator's, the ledger journal's and the store's body discard — so a
     * restore can pop back through everything the window applied; see {@link #addBlock}.
     *
     * @return false if a window was already open (defensive; sync runs on a single thread).
     */
    boolean beginReorgWindow() {
        if (!reorgWindowOpen.compareAndSet(false, true)) {
            return false;
        }
        store.deferBodyPruning(true); // the store's own body prune is a retention prune too (see addBlock)
        return true;
    }

    /** Closes the reorg window opened by {@link #beginReorgWindow()}. */
    void endReorgWindow() {
        reorgWindowOpen.set(false);
        store.deferBodyPruning(false);
    }

    /** Whether a non-atomic reorg window is open (the chain may sit truncated at a fork height). */
    public boolean isReorgInProgress() {
        return reorgWindowOpen.get();
    }

    // ---- degraded state (restore failure after a rejected reorg, or a failed post-pop revert) ----

    /**
     * Marks the node degraded: local state is suspect and every NEW-tip {@link #addBlock} is
     * refused with {@code NODE_DEGRADED}. Three causes, two healing paths (audit 17th-pass
     * counter-review): a restore failure ({@code restartRequired = false}) heals when a later
     * full restore succeeds and calls {@link #clearDegraded}; a torn pop
     * ({@code restartRequired = true} — a peripheral store sits AHEAD of the chain height)
     * is only rewound by boot recovery, so the mark survives every restore until the operator
     * restarts the node; a store that refused a write (PERS-15) takes no more of them until it is
     * opened again, so its mark is restart-required too. Since REORG-10 no restore follows a mark
     * in a running node: the synchronizers decline to pop for a degraded engine and the node skips
     * its sync rounds, so the first path is in practice a restart as well.
     */
    void markDegraded(String reason, boolean restartRequired) {
        if (restartRequired) {
            // Set BEFORE the reason so a concurrent clearDegraded never observes a
            // restart-required mark as clearable — and never unset here: a later
            // restore-failure mark must not downgrade a torn pop to restore-clearable.
            degradedRestartRequired.set(true);
        }
        degradedState.set(reason);
    }

    /**
     * Clears the degraded marker once the local branch is fully restored (chain whole again).
     * A no-op when the mark demands a restart: the restore re-applied the suffix but never
     * rewound the torn peripheral — only boot recovery ({@code reconcilePeripheralStores})
     * does, so the barrier stays up until the operator restarts.
     */
    void clearDegraded() {
        if (degradedRestartRequired.get()) {
            log.warn("refusing to clear the degraded marker ({}): the cause requires a node"
                + " restart into boot recovery", degradedState.get());
            return;
        }
        degradedState.set(null);
    }

    /** The degraded-state reason, or {@code null} when the node is healthy. */
    public String degradedState() {
        return degradedState.get();
    }

    /**
     * Whether the node is in a degraded state. This is a HARD barrier, not just an observable
     * flag: while set, {@code addBlock} refuses new-tip writes and the block producer stands
     * down, so the node does NOT progress at all — not even by direct extension (audit 17th
     * pass). Fail-loud by design: the only external signal is the {@code degraded} field of
     * {@code /stats}, which supervision must alert on (otherwise a frozen node goes
     * unnoticed), and restart-required marks only clear via an operator restart into boot
     * recovery.
     */
    public boolean isDegraded() {
        return degradedState.get() != null;
    }

    public SHA256Hash tipHash() {
        lock.lock();
        try {
            return store.headerAt(store.height()).hash();
        } finally {
            lock.unlock();
        }
    }

    /**
     * The tip's header, read under one lock hold — {@link #tipHash}'s nonce-bearing counterpart,
     * for the fork-choice tie-break, which orders tips by their proof-of-work digest and so
     * needs the nonce a bare hash does not carry.
     */
    public BlockHeader tipHeader() {
        lock.lock();
        try {
            return store.headerAt(store.height());
        } finally {
            lock.unlock();
        }
    }

    /** Block at the given height (1-based). Throws if out of range. */
    public Block blockAt(long height) {
        lock.lock();
        try {
            return store.blockAt(height);
        } finally {
            lock.unlock();
        }
    }

    /** Logical header at the given height (1-based); served without the body for headers-first sync. */
    public BlockHeader headerAt(long height) {
        lock.lock();
        try {
            return store.headerAt(height);
        } finally {
            lock.unlock();
        }
    }

    /**
     * The tip's compound emission view, read under <b>one</b> lock acquisition — the
     * {@link #nextBlockTimestamp} shape. Every emission-observability surface reports these
     * figures together, and reading them as separate accessors would let a reorg land between
     * the calls and serve a torn view (the same class of read node-api A-14 exists to prevent).
     *
     * <p>009 T058 widened it to carry everything the tip block's <b>burned</b> figure needs:
     * the parent header's committed supply and the tip's difficulty/uncles (the
     * {@link Issuance#minted} inputs), so {@code burned = parent.supply + minted(tip) −
     * tip.supply} is recoverable from this one view without a second acquisition. Still ONE
     * lock acquisition: the tip and its parent are two array reads under the same hold, so
     * {@code /info} keeps its per-IP cost 1 outside the A-14 503 class, and the no-tear
     * guarantee holds for the whole fragment.
     *
     * <p>{@code supply} is the tip header's committed value, or {@link BlockImpl#SUPPLY_ABSENT}
     * on a chain that commits none — the sentinel is passed through, never coerced to {@code 0}.
     * {@code parentSupply} is {@link BlockImpl#SUPPLY_ABSENT} at genesis (no parent) or when the
     * parent commits none.
     */
    public TipSupply tipSupply() {
        lock.lock();
        try {
            long h = store.height();
            BlockHeader tip = store.headerAt(h);
            long parentSupply = h > GenesisBlock.GENESIS_ID
                ? store.headerAt(h - 1).supply()
                : BlockImpl.SUPPLY_ABSENT;
            return new TipSupply(h, tip.supply(), parentSupply, tip.difficulty(), tip.uncles());
        } finally {
            lock.unlock();
        }
    }

    /** The compound tip read of {@link #tipSupply()}: every field from one chain view. */
    public record TipSupply(long height, long supply, long parentSupply, int difficulty,
                            List<UncleRef> uncles) {}

    /** Exclusive upper bound of pruned block bodies ({@code 0} = archive node). See {@link ChainStore#prunedBelow()}. */
    public long prunedBelow() {
        lock.lock();
        try {
            return store.prunedBelow();
        } finally {
            lock.unlock();
        }
    }

    /**
     * A timestamp acceptable for the next block: the caller's {@code preferred}
     * time, bumped above the median-time-past floor if a fast cadence would
     * otherwise put it too early. Used by the block producer.
     */
    public long nextBlockTimestamp(long preferred) {
        lock.lock();
        try {
            long tipFloor = store.headerAt(store.height()).timestamp() + params.minBlockTimeSec() * 1000L;
            return Math.max(Math.max(preferred, medianTimePast() + 1), tipFloor);
        } finally {
            lock.unlock();
        }
    }

    public int difficulty() {
        lock.lock();
        try {
            return currentDifficulty;
        } finally {
            lock.unlock();
        }
    }

    public BigInteger totalWork() {
        lock.lock();
        try {
            return totalWork;
        } finally {
            lock.unlock();
        }
    }

    /** Base-only cumulative work (Σ 2^difficulty, no uncle term) — the reorg adoption-gate metric. */
    public BigInteger baseWork() {
        lock.lock();
        try {
            return baseWork;
        } finally {
            lock.unlock();
        }
    }

    /** Next expected account nonce for a sender (0 for a fresh account). */
    public long nextNonce(rhizome.core.ledger.PublicAddress sender) {
        lock.lock();
        try {
            return nonceStore.next(sender);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public long confirmedNextNonce(rhizome.core.ledger.PublicAddress sender) {
        return nextNonce(sender);
    }

    @Override
    public long confirmedBalance(rhizome.core.ledger.PublicAddress sender) {
        lock.lock();
        try {
            return ledger.hasWallet(sender) ? ledger.getWalletValue(sender).amount() : 0L;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean senderExists(rhizome.core.ledger.PublicAddress sender) {
        lock.lock();
        try {
            return ledger.hasWallet(sender);
        } finally {
            lock.unlock();
        }
    }

    /**
     * The height of the applied block containing {@code contentHash}, or {@code null} — the
     * O(1) txid index lookup used by {@code /transaction} to avoid decoding a window of full
     * blocks on the read path (audit perf).
     */
    public Long transactionHeight(rhizome.crypto.SHA256Hash contentHash) {
        lock.lock();
        try {
            return store.transactionHeight(contentHash);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public long confirmedHeight() {
        return height();
    }

    public NetworkParameters params() {
        return params;
    }

    /** Current wall-clock (ms) from the engine's time source — the reference for the future-block bound. */
    public long nowMillis() {
        return nowMillis.getAsLong();
    }

    /**
     * Runs {@code action} while holding the engine lock, so it sees one point-in-time view
     * across the chain, ledger, nonces and processor state — no block can land mid-read.
     * Used to capture a consistent state-snapshot export (the whole dump must correspond to
     * a single {@code (height, stateRoot)} pair). Keep the action bounded: block application
     * stalls while it runs.
     */
    public <T> T withConsistentView(java.util.function.Supplier<T> action) {
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Stamp-in-progress version counter (a seqlock) guarding the deliberately lock-free
     * box/token readers below. {@link #stampStateRoot} increments it at entry (odd = a
     * commit-then-revert dry-run is mutating the live box/token stores) and again at exit
     * (even). A reader that observes an odd starting value, or a value that changed across
     * its read, redoes the read under the engine lock — so those readers can never observe
     * the phantom, never-committed state a stamp briefly commits before rolling back
     * (audit review: torn reads through the lock-free API paths), while a reader racing no
     * stamp pays only two volatile reads and stays off the consensus lock.
     */
    private final java.util.concurrent.atomic.AtomicLong stampVersion =
        new java.util.concurrent.atomic.AtomicLong();

    /** Runs {@code read}, falling back to the engine lock iff a stamp overlapped it (see above). */
    private <T> T readOutsideStamp(java.util.function.Supplier<T> read) {
        long v = stampVersion.get();
        if ((v & 1L) == 0L) {
            T result = read.get();
            if (stampVersion.get() == v) {
                return result; // no stamp overlapped — the lock-free read saw committed state only
            }
        }
        lock.lock();
        try {
            return read.get();
        } finally {
            lock.unlock();
        }
    }

    // ---- data boxes ----

    /** Whether the data-box layer is wired (box transactions and queries active). */
    public boolean boxesEnabled() {
        return boxProcessor.available();
    }

    /** Whether the native-token layer is wired. */
    public boolean tokensEnabled() {
        return tokenProcessor.available();
    }

    /** The box at {@code id} from committed state, or {@code null} (none / boxes disabled). */
    public rhizome.core.box.Box box(byte[] id) {
        lock.lock();
        try {
            return boxProcessor.getCommitted(id);
        } finally {
            lock.unlock();
        }
    }

    /** Box ids owned by {@code owner}, paginated after {@code afterId} (null = start). */
    public java.util.List<byte[]> boxIdsByOwner(byte[] owner, byte[] afterId, int limit) {
        lock.lock();
        try {
            return boxProcessor.boxIdsByOwner(owner, afterId, limit);
        } finally {
            lock.unlock();
        }
    }

    /** Evaluates a box scan predicate over committed state (owner-index fast path when anchored). */
    public rhizome.core.box.BoxProcessor.ScanPage scanBoxes(
            rhizome.core.box.ScanPredicate predicate, byte[] afterId, int limit, int window) {
        if (!boxProcessor.available()) {
            return new rhizome.core.box.BoxProcessor.ScanPage(java.util.List.of(), null);
        }
        // No engine lock on the fast path: the scan reads only committed box state (thread-safe),
        // so it does not contend with block production — unless a stampStateRoot dry-run is
        // mid-flight, which readOutsideStamp detects via the stamp seqlock and falls back to the lock.
        return readOutsideStamp(() -> boxProcessor.scan(predicate, afterId, limit, window));
    }

    /** Rent-collectable box ids at the next block height, lowest expiry first (block producer). */
    public java.util.List<byte[]> collectableBoxIds(long height, int limit) {
        lock.lock();
        try {
            return boxProcessor.collectableBoxIds(height, limit);
        } finally {
            lock.unlock();
        }
    }

    /** Box lifecycle events emitted by the block at {@code height} (for the agent event feed). */
    public java.util.List<rhizome.core.box.BoxProcessor.BoxEvent> boxEvents(long height) {
        return !boxProcessor.available()
            ? java.util.List.of()
            // Lock-free unless a stamp is committing-then-reverting phantom events for this
            // height (readOutsideStamp falls back to the engine lock in that window).
            : readOutsideStamp(() -> boxProcessor.events(height));
    }

    // ---- native tokens ----

    /** Committed metadata for {@code tokenId}, or {@code null} (none / tokens disabled). */
    public rhizome.core.token.TokenMeta tokenMeta(rhizome.core.token.TokenId tokenId) {
        lock.lock();
        try {
            return tokenProcessor.meta(tokenId);
        } finally {
            lock.unlock();
        }
    }

    /** Committed balance of {@code key.tokenId()} held by {@code key.address()}. */
    public long tokenBalance(rhizome.core.token.TokenBalanceKey key) {
        lock.lock();
        try {
            return tokenProcessor.balance(key);
        } finally {
            lock.unlock();
        }
    }

    /** Token ids minted by {@code minter}, paginated after {@code afterId} (null = start). */
    public java.util.List<rhizome.core.token.TokenId> tokenIdsByMinter(byte[] minter,
                                                                        rhizome.core.token.TokenId afterId, int limit) {
        lock.lock();
        try {
            return tokenProcessor.tokenIdsByMinter(minter, afterId, limit);
        } finally {
            lock.unlock();
        }
    }

    /** Token ids {@code address} holds, paginated after {@code afterId} (null = start). */
    public java.util.List<rhizome.core.token.TokenId> tokenIdsByHolder(byte[] address,
                                                                        rhizome.core.token.TokenId afterId, int limit) {
        lock.lock();
        try {
            return tokenProcessor.tokenIdsByHolder(address, afterId, limit);
        } finally {
            lock.unlock();
        }
    }

    /** Token lifecycle events emitted by the block at {@code height}. */
    public java.util.List<rhizome.core.token.TokenProcessor.TokenEvent> tokenEvents(long height) {
        return !tokenProcessor.available()
            ? java.util.List.of()
            // Same stamp seqlock as boxEvents: never expose phantom, never-committed events.
            : readOutsideStamp(() -> tokenProcessor.events(height));
    }

    // ---- miner-voted parameters ----

    /** The votable box params (storageFeeFactor, minValuePerByte) currently in effect. */
    public long[] voteableParams() {
        lock.lock();
        try {
            return currentVoteParams();
        } finally {
            lock.unlock();
        }
    }

    /** Current votable params: the last epoch-boundary values, or the network defaults. */
    private long[] currentVoteParams() {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        var e = voteParamsByBoundary.lastEntry();
        return e != null ? e.getValue().clone()
            : new long[] {params.storageFeeFactor(), params.minValuePerByte()};
    }

    /** Pushes the current votable params into the box processor's holder (read at execution). */
    private void syncVoteableHolder() {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        var holder = boxProcessor.voteableParams();
        if (holder != null) {
            long[] p = currentVoteParams();
            holder.set(p[0], p[1]);
        }
    }

    /**
     * At a voting-epoch boundary, tallies that epoch's block votes and moves each votable
     * parameter one bounded step if its net vote exceeds half the epoch. Effective from the
     * next block, so the just-executed boundary block still used the previous values.
     */
    private void applyVotingAt(long height) {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        long epoch = params.votingEpochLength();
        if (epoch <= 0 || height < epoch || height % epoch != 0) {
            return;
        }
        long netSff = 0;
        long netMvb = 0;
        for (long h = height - epoch + 1; h <= height; h++) {
            int vote = store.headerAt(h).vote();
            int paramId = Math.abs(vote);
            int dir = Integer.signum(vote);
            if (paramId == VoteableParams.STORAGE_FEE_FACTOR) {
                netSff += dir;
            } else if (paramId == VoteableParams.MIN_VALUE_PER_BYTE) {
                netMvb += dir;
            }
        }
        long threshold = epoch / 2;
        long[] cur = currentVoteParams();
        long sff = adjust(cur[0], netSff, threshold, params.storageFeeFactorStep(),
            params.storageFeeFactorMin(), params.storageFeeFactorMax());
        long mvb = adjust(cur[1], netMvb, threshold, params.minValuePerByteStep(),
            params.minValuePerByteMin(), params.minValuePerByteMax());
        voteParamsByBoundary.put(height, new long[] {sff, mvb});
        syncVoteableHolder();
    }

    private static long adjust(long value, long netVotes, long threshold, long step, long min, long max) {
        if (netVotes > threshold) {
            return Math.min(max, value + step);
        }
        if (netVotes < -threshold) {
            return Math.max(min, value - step);
        }
        return value;
    }

    /**
     * Every retention prune of a block that stands, keyed to the chain tip — see the call site in
     * {@link #addBlock} for why none of them runs while a reorg window is open. Each takes a cutoff
     * height rather than a count, so skipping any number of blocks and calling again drops exactly
     * what the skipped calls would have.
     */
    private void pruneTipIndexedRetention(long tip) {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        // Recorded BEFORE the stores drop anything, and only ever raised: it is the engine's own
        // memory of what the prunes below have discarded, which popBlock consults instead of
        // guessing from the tip (see undoDataGone).
        undoPrunedThrough = Math.max(undoPrunedThrough, tip - params.maxReorgDepth());
        // The ledger's undo journal prunes on the same height schedule as the box/token/
        // contract journals: retained at least maxReorgDepth deep, dropped below (audit:
        // one undo protocol). A ledger without a journal is a no-op.
        // It runs FIRST: the ledger records this cutoff durably with its delete, and boot reads
        // that record back as the floor, so it must land before any other store drops anything.
        long ledgerCutoff = tip - params.maxReorgDepth();
        if (ledgerCutoff > 0) {
            ledger.pruneJournals(ledgerCutoff);
        }
        // A legal reorg pops at most maxReorgDepth blocks, so uncle-work for heights older
        // than that is never subtracted again — evict it instead of retaining one BigInteger
        // per height for the life of the process (audit: unbounded derived-state growth).
        long uncleWorkFloor = tip - params.maxReorgDepth();
        if (uncleWorkFloor > 0) {
            uncleWorkByHeight.keySet().removeIf(h -> h < uncleWorkFloor);
        }
        pruneDerivedStateCaches(tip); // bound vote/difficulty memo growth (audit)
        // Domain retention prunes ONLY here, on a block that stands: the stampStateRoot
        // dry run and the state-root rejections in addBlock commit domains at this height and
        // then revert them, so a commit-time prune would key retention to a commit
        // attempt rather than the chain tip and delete the oldest in-window receipts a
        // max-depth reorg still needs (see BlockStateProcessor.pruneToChainTip).
        for (BlockStateProcessor domain : stateDomains) {
            domain.pruneToChainTip(tip);
        }
        if (stateAccumulator != null) {
            stateAccumulator.pruneToChainTip(tip); // same rule: roots prune only for a standing tip
        }
    }

    /**
     * Bounds the two per-boundary derived-state memos (audit: unbounded growth — one entry per
     * retarget/voting boundary for the life of the process, ~300k/yr at mainnet constants).
     *
     * <p>{@code difficultyByBoundary}: cached values are byte-identical recomputations from
     * immutable buried headers, so any resume point yields the same fold — entries below the
     * reorg window are simply dropped; a post-reorg refold then stays window-sized (the pop path
     * already clears entries at/above the popped height, which a reorg may rewrite).
     *
     * <p>{@code voteParamsByBoundary}: values are NOT recomputable without the tally, so the
     * prune must preserve pop correctness. A pop-run from the current tip reaches at most
     * {@code maxReorgDepth} down, so it can only remove boundaries in {@code (tip-mrd, tip]};
     * popping boundary H falls back to the previous boundary H-epoch, which lies strictly above
     * {@code tip-mrd-epoch}. Keeping every key above that cutoff therefore preserves every
     * reachable tally and fallback. The single floor entry at/below the cutoff is retained as
     * belt-and-braces: it is the live base value a boundary case would read.
     */
    private void pruneDerivedStateCaches(long tip) {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        long mrd = params.maxReorgDepth();
        // Difficulty memo: keep the window's boundaries PLUS the single floor entry below the
        // cutoff — the ideal resume point for the fold. Without it, a lookback wider than the
        // reorg depth would leave the map empty and force a genesis-length refold per add. The
        // floor entry is immutable sealed history (a legal reorg can never reach it), so its
        // cached value is exact; popBlock's tailMap clear remains the only invalidator needed.
        long diffCutoff = tip - mrd;
        var resume = difficultyByBoundary.floorEntry(diffCutoff);
        difficultyByBoundary.headMap(diffCutoff, true).clear();
        if (resume != null) {
            difficultyByBoundary.put(resume.getKey(), resume.getValue());
        }
        long epoch = params.votingEpochLength();
        if (epoch > 0) {
            long cutoff = tip - mrd - epoch;
            var base = voteParamsByBoundary.floorEntry(cutoff);
            voteParamsByBoundary.headMap(cutoff, true).clear();
            if (base != null) {
                voteParamsByBoundary.put(base.getKey(), base.getValue());
            }
        }
    }

    /** Test hook: current sizes of the two per-boundary memos (pruning assertions). */
    int[] derivedCacheSizesForTest() {
        lock.lock();
        try {
            return new int[] {difficultyByBoundary.size(), voteParamsByBoundary.size()};
        } finally {
            lock.unlock();
        }
    }

    // ---- authenticated state root ----

    /** The current authenticated state root (32 bytes), or {@code null} if the accumulator is off. */
    public byte[] stateRoot() {
        if (stateAccumulator == null) {
            return null;
        }
        lock.lock();
        try {
            return stateAccumulator.root();
        } finally {
            lock.unlock();
        }
    }

    /** A membership proof for a state entry at the current root, or {@code null} if absent / off. */
    public rhizome.core.state.StateProof stateProof(byte domain, byte[] rawKey) {
        if (stateAccumulator == null) {
            return null;
        }
        lock.lock();
        try {
            return stateAccumulator.prove(domain, rawKey);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Stamps {@code candidate}'s <b>committed supply and state root</b> from one dry-run
     * execution, so the producer can mine a header that commits both (009 T051, FR-037: both
     * committed values provably describe the same execution of the same candidate — they cannot
     * drift because neither is computed anywhere else). Tentatively applies the block to execute
     * it, reads the burn the execution performed, stamps
     * {@code supply = parent.supply + minted - burned}, folds the state changes into the
     * accumulator, then rolls the application back — the block is re-applied for real when
     * submitted through {@link #addBlock}. Producer order: assemble → dry-run → stamp → mine.
     *
     * <p>A no-op when there is nothing to stamp: a supply-less parent (legacy all-absent chain)
     * keeps the candidate supply-less too (FR-004 prefix closure), and an absent accumulator
     * skips the root (the supply stamp still runs — committing chains need it, and the exact
     * value now requires executing the block).
     *
     * @return {@code SUCCESS} when the candidate carries every value it needs (stamped, or
     *     nothing to stamp); otherwise the verdict {@link #addBlock} would refuse the candidate
     *     with — {@code IS_SYNCING} while a reorg window is open, {@code INVALID_BLOCK_ID} or
     *     {@code INVALID_LASTBLOCK_HASH} when the candidate no longer extends the tip, else the
     *     executor's — and the header is left unstamped. The caller must not mine a refused candidate: the proof of
     *     work would be spent on a block no node accepts.
     */
    public ExecutionStatus stampStateRoot(Block candidate) {
        lock.lock();
        try {
            // A reorg window is open: the chain sits truncated at a fork height, so stamping a
            // candidate on it is wasted work whose block addBlock would refuse anyway. Skip.
            if (reorgWindowOpen.get()) {
                return IS_SYNCING;
            }
            // The producer assembles outside this lock, so a block that landed since then leaves a
            // candidate that no longer extends the tip: its height is the standing tip's own (or
            // lower), and executing it would collide with that block's journals and unwind THEIR
            // domain state. Refuse it before any store is touched, with the verdicts addBlock gives.
            long tip = store.height();
            if (candidate.id() != tip + 1) {
                return INVALID_BLOCK_ID;
            }
            BlockHeader parent = store.headerAt(tip);
            if (!candidate.lastBlockHash().equals(parent.hash())) {
                return INVALID_LASTBLOCK_HASH;
            }
            long parentSupply = parent.supply();
            boolean supplyNeeded = parentSupply != BlockImpl.SUPPLY_ABSENT
                && ((BlockImpl) candidate).supply() == BlockImpl.SUPPLY_ABSENT;
            boolean rootNeeded = stateAccumulator != null;
            if (!supplyNeeded && !rootNeeded) {
                return SUCCESS;
            }
            // Stage this dry-run's ledger writes in the overlay so they never touch the column
            // family and are dropped wholesale by discardBlockCommit — a producer-only
            // apply-then-revert that leaves zero ledger residue even if the process dies
            // mid-stamp (audit S3). Staged BEFORE the stamp window opens: if this throws, the
            // version was never bumped and the outer finally still releases the lock.
            store.beginBlockCommit();
            // Mark the stamp window for the lock-free box/token readers: the executeBlock below
            // commits this candidate's box/token mutations to the live stores before they are
            // reverted, so readOutsideStamp must fall back to the engine lock until the rollback
            // completes (odd = stamp in flight; back to even when the stores are clean again).
            // No store mutation happens between beginBlockCommit and this increment, so
            // lock-free readers cannot observe a dirty store outside the window.
            stampVersion.incrementAndGet();
            try {
                var b = (BlockImpl) candidate;
                java.util.Set<PublicAddress> touched = new java.util.HashSet<>();
                Executor.BlockOutcome outcome;
                try {
                    outcome = Executor.executeBlock(candidate, ledger, store::hasTransaction, params,
                        verifier, contractProcessor, boxProcessor, tokenProcessor, touched, parentSupply);
                } catch (RuntimeException | Error e) {
                    unwindFailedExecution(b.id(), e);
                    throw e;
                }
                if (outcome.status() != SUCCESS) {
                    return outcome.status(); // invalid block; header left unstamped, addBlock would reject it
                }
                long h = b.id();
                boolean reverting = false;
                try {
                    if (supplyNeeded) {
                        long minted = Issuance.minted(params, h, parentSupply, b.difficulty(), b.uncles());
                        b.supply(Math.subtractExact(Math.addExact(parentSupply, minted), outcome.burned()));
                    }
                    if (rootNeeded) {
                        byte[] root = stateAccumulator.dryApply(collectStateChanges(candidate, touched, h));
                        b.stateRoot(SHA256Hash.of(root));
                    }
                    reverting = true;
                    Executor.rollbackBlock(candidate, ledger, contractProcessor, boxProcessor, h, params,
                        parentSupply);
                    revertStateDomains(h);
                    return SUCCESS;
                } catch (RuntimeException | Error e) {
                    unwindFailedStamp(candidate, h, parentSupply, reverting, e);
                    throw e;
                }
            } finally {
                store.discardBlockCommit(); // drop the dry-run's staged ledger writes
                stampVersion.incrementAndGet(); // stamp window closed — stores are clean again
            }
        } catch (RuntimeException | Error e) {
            degradeIfAStoreRefusedAWrite(e);
            throw e;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Gathers a block's committed effects into state-accumulator changes.
     *
     * <p>The five statements below ARE the emission order the state root commits to; each
     * translation lives in {@link BlockStateChanges}, where it can be asserted without an engine.
     * This order is deliberately not the domain commit order — see that class.
     */
    private List<rhizome.core.state.StateChange> collectStateChanges(
            Block block, java.util.Set<PublicAddress> touched, long height) {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        List<rhizome.core.state.StateChange> changes = new ArrayList<>();
        BlockStateChanges.ledger(ledger, touched, changes);
        BlockStateChanges.nonces(block, changes);
        BlockStateChanges.box(boxProcessor, height, changes);
        BlockStateChanges.token(tokenProcessor, height, changes);
        BlockStateChanges.contract(contractProcessor, height, changes);
        return changes;
    }


    // ---- derived state ----

    private void rebuildDerivedState() {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        totalWork = BigInteger.ZERO;
        baseWork = BigInteger.ZERO;
        uncleWorkByHeight.clear();
        voteParamsByBoundary.clear();
        difficultyByBoundary.clear(); // recomputed from headers by computeDifficultyFromChain (P1)
        long height = store.height();
        // Work, uncle weight and votes are recomputed from headers alone. Account nonces are
        // persisted and maintained incrementally, so they are reconstructed from the bodies
        // only for the heights the nonce store has not yet synced — a fresh column family
        // (one-time migration from a full archive) or a transient in-memory store at boot. A
        // persistent store that advanced in lockstep reports the tip, so a normal restart —
        // even a pruned node's, even one that has never seen an account transaction — reads no
        // body at all.
        long nonceSynced = nonceStore.syncedThroughHeight();
        long backfillFrom = Math.max(GenesisBlock.GENESIS_ID + 1, nonceSynced + 1);
        if (backfillFrom <= height && backfillFrom < store.prunedBelow()) {
            // The nonces we must rebuild live in bodies that have been pruned — an
            // inconsistent store (a pruned node whose nonces were not persisted). Fail loudly
            // rather than dying later on a missing body or, worse, undercounting nonces.
            // prunedBelow() is the EXCLUSIVE upper bound of the pruned range, so the body *at*
            // prunedBelow() is retained: backfillFrom == prunedBelow() is rebuildable and must not
            // trip this guard (audit S8, off-by-one — was <=).
            throw new IllegalStateException(
                "cannot rebuild account nonces from pruned bodies (synced through " + nonceSynced
                    + ", pruned below " + store.prunedBelow() + ")");
        }
        for (long h = GenesisBlock.GENESIS_ID + 1; h <= height; h++) {
            BlockHeader header = store.headerAt(h);
            if (h >= backfillFrom) {
                commitAccountNonces(store.blockAt(h));
            }
            // Uncle work is recomputed from the committed uncle difficulties, so the
            // cumulative weight is restored exactly even with an empty orphan pool.
            BigInteger uncleWork = uncleWorkOf(header);
            uncleWorkByHeight.put(h, uncleWork);
            totalWork = totalWork.add(BlockWork.of(header.difficulty())).add(uncleWork);
            baseWork = baseWork.add(BlockWork.of(header.difficulty()));
            applyVotingAt(h); // replay epoch tallies so the votable params are restored
        }
        if (height > nonceSynced) {
            nonceStore.markSyncedThrough(height); // persist the catch-up so the next restart skips it
        }
        // Evict uncle-work below the reorg horizon, mirroring the addBlock path: the rebuild loop above
        // populated one BigInteger per height genesis->tip, but a legal reorg pops at most maxReorgDepth
        // blocks, so older entries are never subtracted again. Without this a fresh boot at height H
        // holds O(H) BigIntegers until the next addBlock prunes them (audit S10, benign but unbounded).
        long uncleWorkFloor = height - params.maxReorgDepth();
        if (uncleWorkFloor > 0) {
            uncleWorkByHeight.keySet().removeIf(h -> h < uncleWorkFloor);
        }
        // A restarted node can only promise what its stores still hold (reconcilePeripheralStores has
        // just rewound any store left ahead of the chain). That is NOT the last maxReorgDepth heights
        // of the current tip: every prune ran with a cutoff keyed to the tip it stood on, so after the
        // tip shrank (an adopted shorter branch, a restart inside a reorg window) the stores have
        // dropped more than height - maxReorgDepth says. The ledger keeps the highest cutoff its
        // journal prune ran with, written with the delete and before any other store prunes, so it
        // is the floor the process that wrote the stores held; height - maxReorgDepth stays as the
        // lower bound, for a store that never recorded one.
        undoPrunedThrough = Math.max(Math.max(0, height - params.maxReorgDepth()), ledger.journalsPrunedBelow());
        currentDifficulty = computeDifficultyFromChain();
        rebuildMtpWindow(); // repopulate the median-time ring from headers (P6)
        syncVoteableHolder();
        pruneDerivedStateCaches(height); // the boot replay repopulated one entry per boundary
    }

    /** Sum of 2^difficulty over a header's referenced uncles (from committed difficulties). */
    private static BigInteger uncleWorkOf(BlockHeader header) {
        BigInteger work = BigInteger.ZERO;
        for (rhizome.core.block.UncleRef uncle : header.uncles()) {
            work = work.add(BlockWork.of(uncle.difficulty()));
        }
        return work;
    }

    /**
     * Recomputes the current difficulty purely from stored block timestamps:
     * genesis difficulty stepped through every completed retarget window. Being
     * derived (never cached across mutations without recompute) it cannot go
     * stale after a pop — the flaw that pushes a naive design into hardcoding
     * a difficulty exception for a range of heights.
     */
    private int computeDifficultyFromChain() {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        int lookback = params.difficultyLookback();
        long height = store.height();
        if (height < lookback) {
            return params.genesisDifficulty(); // no completed retarget window yet
        }
        long lastBoundary = (height / lookback) * lookback; // highest completed boundary <= height
        // Resume the fold from the highest already-cached boundary (or genesis) rather than replaying
        // it from height 1 on every add/pop. Cached boundaries are immutable buried history; a pop
        // clears any that were above the new tip, so this never returns a stale value (audit P1).
        var floor = difficultyByBoundary.floorEntry(lastBoundary);
        long fromBoundary = floor == null ? 0 : floor.getKey();
        int difficulty = floor == null ? params.genesisDifficulty() : floor.getValue();
        for (long boundary = fromBoundary + lookback; boundary <= lastBoundary; boundary += lookback) {
            // The window arithmetic is shared with HeaderChain (see Retarget); only the memo
            // policy below is the engine's own. store::headerAt, not this::headerAt — the public
            // accessor takes the engine lock.
            difficulty = Retarget.stepWindow(params, store::headerAt, difficulty, boundary);
            difficultyByBoundary.put(boundary, difficulty); // cache every boundary so floorEntry advances
        }
        return difficulty;
    }

    private long medianTimePast() {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        int size = mtpWindow.size();
        if (size == 0) {
            return 0; // no chain yet (defensive; the ring holds >= genesis whenever height >= 1)
        }
        long[] ts = new long[size];
        int i = 0;
        for (long t : mtpWindow) {
            ts[i++] = t;
        }
        java.util.Arrays.sort(ts);
        return ts[size / 2];
    }

    /** The median-time window, rebuilt from headers (boot / reorg base). Ascending height order. */
    private void rebuildMtpWindow() {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        mtpWindow.clear();
        long height = store.height();
        long lo = Math.max(GenesisBlock.GENESIS_ID, height - params.medianTimeWindow() + 1);
        for (long h = lo; h <= height; h++) {
            mtpWindow.addLast(store.headerAt(h).timestamp());
        }
    }

    /** Test hook (audit P6): the ring-based median, compared in tests to a fresh store computation. */
    long medianTimePastForTest() {
        lock.lock();
        try {
            return medianTimePast();
        } finally {
            lock.unlock();
        }
    }

    // ---- supply accounting ----

    /**
     * Supply accounting gate (§ supply header commitment, FR-003/FR-004): prefix-closed and
     * exact. Reads {@code parent} ONLY -- never ledger state -- so it stays in the cheap
     * structural pass, before merkle/nonces/PoW.
     *
     * <p>The rule itself lives in {@link SupplyGate} — the ONE copy (009-native-coin-burn:
     * registry OI-4's three byte-for-byte duplicates collapse onto it, and the burn feature
     * changes the rule in that one place). This caller only maps the neutral verdict to its own
     * failure surface, {@link ExecutionStatus#INVALID_SUPPLY}.
     */
    private ExecutionStatus checkSupply(Block b, BlockHeader parent) {
        SupplyGate.Verdict verdict = SupplyGate.check(params, b.id(), parent.supply(),
            b.supply(), b.difficulty(), b.uncles());
        return verdict == SupplyGate.Verdict.OK ? SUCCESS : INVALID_SUPPLY;
    }

    // ---- account nonces ----

    private ExecutionStatus checkAccountNonces(Block block) {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        Map<rhizome.core.ledger.PublicAddress, Long> expected = new HashMap<>();
        for (Transaction tx : block.transactions()) {
            if (tx.isTransactionFee() || isSelfAuthorized(tx)) {
                continue;
            }
            long want = expected.computeIfAbsent(tx.from(), a -> nonceStore.next(a));
            if (tx.nonce() != want) {
                return INVALID_TRANSACTION_NONCE;
            }
            expected.put(tx.from(), want + 1);
        }
        return SUCCESS;
    }

    /** Self-authorized txs (coinbase and permissionless rent collection) carry no account nonce. */
    static boolean isSelfAuthorized(Transaction tx) {
        return tx.kind() == rhizome.core.transaction.TransactionKind.BOX_COLLECT;
    }

    private void commitAccountNonces(Block block) {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        for (Transaction tx : block.transactions()) {
            if (!tx.isTransactionFee() && !isSelfAuthorized(tx)) {
                nonceStore.set(tx.from(), Math.max(nonceStore.next(tx.from()), tx.nonce() + 1));
            }
        }
    }

    private void revertAccountNonces(Block block) {
        assert lock.isHeldByCurrentThread() : LOCK_REQUIRED;

        Map<rhizome.core.ledger.PublicAddress, Long> lowest = new HashMap<>();
        for (Transaction tx : block.transactions()) {
            if (!tx.isTransactionFee() && !isSelfAuthorized(tx)) {
                lowest.merge(tx.from(), tx.nonce(), Math::min);
            }
        }
        // The block's lowest nonce for a sender becomes the next-expected again; set(_, 0)
        // clears the entry (that sender's first transaction is being undone).
        lowest.forEach(nonceStore::set);
    }

    static SHA256Hash computeMerkleRoot(Block block) {
        var tree = new MerkleTree();
        tree.setItems(block.transactions());
        return tree.getRootHash();
    }

    /**
     * Remembers a valid off-chain block so a later block may reference it as an uncle.
     * Only blocks with valid proof of work are retained (no free pool spam). The admission
     * rules live in {@link UncleRegistry}.
     */
    public void registerOrphan(Block block) {
        lock.lock();
        try {
            uncles.registerOrphan(block, store);
        } finally {
            lock.unlock();
        }
    }

    /**
     * The full body of a known orphan by hash: the live pool first, then the store's
     * persisted uncle bodies (surviving a restart or an LRU eviction — audit:
     * uncle-sync blocker). Served to syncing peers via {@link PeerSource#orphan}
     * and used by the synchronizers' on-demand uncle fetch. {@code null} when unknown.
     */
    public Block orphanBlock(SHA256Hash hash) {
        lock.lock();
        try {
            return uncles.orphanBlock(hash, store);
        } finally {
            lock.unlock();
        }
    }

    /**
     * The uncle references a block at height {@code height} would include when
     * produced now: eligible orphans from the pool, up to {@code maxUnclesPerBlock},
     * each committing the orphan's real difficulty. Empty when nothing qualifies.
     * The eligibility cap is the tip's difficulty at the moment of the call —
     * {@code currentDifficulty} passes to {@link UncleRegistry#selectUncles} explicitly.
     */
    public List<UncleRef> selectUncles() {
        lock.lock();
        try {
            return uncles.selectUncles(store, currentDifficulty);
        } finally {
            lock.unlock();
        }
    }

    /** Test hook: current size of the orphan-PoW verify-once cache (bounded-LRU assertions). */
    int verifiedOrphanPowCacheSizeForTest() {
        lock.lock();
        try {
            return uncles.verifiedOrphanPowCacheSizeForTest();
        } finally {
            lock.unlock();
        }
    }
}
