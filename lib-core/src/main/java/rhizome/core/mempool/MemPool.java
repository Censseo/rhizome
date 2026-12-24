package rhizome.core.mempool;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;

import rhizome.core.block.Block;
import rhizome.core.blockchain.BlockGasRule;
import rhizome.core.blockchain.FeePolicy;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.blockchain.SignatureVerifier;
import rhizome.crypto.SHA256Hash;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionImpl;

import static rhizome.core.mempool.ExecutionStatus.*;

/**
 * Transaction pool: admits, deduplicates and orders pending transactions, and
 * feeds block building.
 *
 * <p>Admission is where the expensive work happens once, so block validation
 * later is cheap (the one-block-per-second design): the signature is verified
 * through a shared {@link SignatureVerifier}, which caches the result so the
 * block executor gets a cache hit.
 *
 * <p>Correctness rules guarding against common mempool flaws:
 * <ul>
 *   <li><b>Cumulative balance</b> — a sender's total pending spend
 *       (amount + fee across all its queued transactions) must fit its confirmed
 *       balance, not just each transaction individually.</li>
 *   <li><b>Account nonces</b> — transactions are kept per sender ordered by
 *       nonce; block building only emits the contiguous run starting at the
 *       confirmed next nonce, so ordering is unambiguous.</li>
 *   <li><b>Bounded</b> — a hard size cap prevents unbounded memory growth
 *       (a rate limiter that never evicts leaks memory). The cap is in transactions AND in
 *       bytes: a transaction count alone let 128 KiB payloads fill the heap (POOL-12).</li>
 *   <li><b>Priced per byte</b> — selection and eviction rank by fee per serialized byte, never by
 *       the absolute fee. When the pool is full (by count or by bytes), a newcomer displaces only
 *       live transactions paying a strictly lower rate, cheapest first; a gapped newcomer displaces
 *       none. Minimum-fee payload can neither take a block ahead of cheaper-per-byte traffic nor hold
 *       the pool (POOL-13; the admission rule is stated on {@link FeePolicy#underMinFee}).</li>
 * </ul>
 *
 * <p>Thread-safe.
 */
public final class MemPool {

    /** Default per-sender ceiling: no honest account queues this many pending nonces. */
    private static final int DEFAULT_MAX_PER_SENDER = 1024;

    /** Default global byte budget: what the pool may retain in all, whatever the transaction count. */
    public static final long DEFAULT_MAX_BYTES = 64L << 20;

    /** Default per-sender byte budget: about 15 payloads of 128 KiB, far above any honest queue. */
    public static final long DEFAULT_MAX_BYTES_PER_SENDER = 2L << 20;

    /**
     * Parked transactions (outside their sender's contiguous run from its confirmed next nonce, so
     * none is minable now) may hold at most 1 / PARKED_SHARE_DENOMINATOR of the global byte budget,
     * so never-minable dead weight cannot crowd the minable traffic out of the pool by bytes.
     */
    private static final int PARKED_SHARE_DENOMINATOR = 4;

    /**
     * How long a fully parked transaction (its sender's confirmed next nonce is absent, so a
     * nonce gap makes NONE of its queued transactions minable) may occupy the pool before it
     * expires (audit: parked-TTL DoS). Without an expiry, gap transactions — cheap to sign,
     * never executable — could occupy their slots forever, and the capacity eviction
     * ({@code parkedVictim}) only helps when the pool is full. 2 hours is far above
     * any honest nonce-gap resolution time (a missing predecessor is one block away) and far
     * below any practical pool-lifetime goal. Purged lazily on {@code addTransaction} and
     * {@code getTransactionsForBlock}, so expiry costs nothing when the pool is idle. Live
     * (contiguous-nonce) transactions never expire this way.
     */
    static final long PARKED_TTL_MILLIS = 2 * 60 * 60 * 1000L;

    /**
     * Minimum fee increase, in percent, for replace-by-fee: a pooled transaction may be replaced
     * by another from the same sender at the same nonce only if the new fee is at least
     * {@code old + max(1, old / RBF_MIN_BUMP_PERCENT)} — strictly greater, so a replacement always
     * pays the miner more, and large enough that repeated replacement cannot churn the pool for
     * free (each bump compounds). A 0-fee transaction thus needs at least fee 1 to be replaced.
     */
    static final long RBF_MIN_BUMP_PERCENT = 10;

    private final NetworkParameters params;
    private final SignatureVerifier verifier;
    private final AccountView accounts;
    private final int maxSize;
    private final int maxPerSender;
    private final long maxBytes;
    private final long maxBytesPerSender;
    private final long maxParkedBytes;
    private final java.util.function.LongSupplier clock;

    /** Senders in unsigned-address order, the deterministic tie-break of block selection. */
    private static final java.util.Comparator<PublicAddress> ADDRESS_ORDER =
        (a, b) -> java.util.Arrays.compareUnsigned(a.toBytes(), b.toBytes());
    // A sorted map, so eviction scans and selection seeding iterate senders in a stable order
    // without re-sorting all keys on every block build (audit P11).
    private final NavigableMap<PublicAddress, NavigableMap<Long, Transaction>> bySender =
        new TreeMap<>(ADDRESS_ORDER);
    private final Set<SHA256Hash> contentHashes = new HashSet<>();
    /** Where a pooled transaction lives, so eviction is O(log n) instead of scanning the
     *  sender's whole queue (audit perf: O(queue) removal per block transaction). */
    private record Slot(PublicAddress sender, long nonce, long bytes, long price, long weight) {}
    /** Eviction order: lowest rate first, then the highest nonce (a tail before its run), then the address. */
    private static final java.util.Comparator<Slot> CHEAPEST_FIRST = (a, b) -> {
        int byRate = FeePolicy.compareRate(a.price(), a.weight(), b.price(), b.weight());
        if (byRate != 0) {
            return byRate;
        }
        int byNonce = Long.compare(b.nonce(), a.nonce());
        return byNonce != 0 ? byNonce : ADDRESS_ORDER.compare(a.sender(), b.sender());
    };
    /**
     * One sender's retained bytes, the part of them that is parked, the end of its live run
     * ({@code tail}, null when the run is empty) and the confirmed nonce that run starts from
     * ({@code runFrom}). All four are re-derived together by {@link #refreshParked}.
     */
    private static final class Held {
        long bytes;
        long parked;
        Slot tail;
        long runFrom;
    }
    private final Map<SHA256Hash, Slot> slotByHash = new HashMap<>();
    /**
     * The live-run tail of every sender that has one, cheapest first: the only transactions a full
     * pool may displace, because nothing minable sits above them, so no higher nonce is stranded.
     * Kept in step with {@link Held#tail} by {@link #refreshParked} and {@link #remove}.
     */
    private final TreeSet<Slot> tails = new TreeSet<>(CHEAPEST_FIRST);
    /** Admission time (ms, {@link #clock}) per pooled transaction — the parked-TTL reference. */
    private final Map<SHA256Hash, Long> admittedAt = new HashMap<>();
    private final Map<PublicAddress, Held> held = new HashMap<>();
    private final ReentrantLock lock = new ReentrantLock();
    private int size;
    /** Σ {@link Slot#bytes} over the pool; moves only in {@link #addTransaction} and {@link #remove}. */
    private long retainedBytes;
    /** Σ {@link Held#parked} over the senders. */
    private long parkedBytes;

    public MemPool(NetworkParameters params, SignatureVerifier verifier, AccountView accounts, int maxSize) {
        this(params, verifier, accounts, maxSize, Math.min(maxSize, DEFAULT_MAX_PER_SENDER));
    }

    /**
     * As above, but with an explicit per-sender cap: one account cannot occupy more
     * than {@code maxPerSender} pooled transactions, so a single sender cannot flood
     * the whole pool and crowd out everyone else (the global {@code maxSize} bounds
     * total memory; this bounds per-account fairness).
     */
    public MemPool(NetworkParameters params, SignatureVerifier verifier, AccountView accounts,
                   int maxSize, int maxPerSender) {
        this(params, verifier, accounts, maxSize, maxPerSender, System::currentTimeMillis);
    }

    /** As above, with an explicit clock (tests) driving the parked-TTL expiry. */
    public MemPool(NetworkParameters params, SignatureVerifier verifier, AccountView accounts,
                   int maxSize, int maxPerSender, java.util.function.LongSupplier clock) {
        this(params, verifier, accounts, maxSize, maxPerSender, clock,
            DEFAULT_MAX_BYTES, DEFAULT_MAX_BYTES_PER_SENDER);
    }

    /**
     * As above, with explicit byte budgets: {@code maxBytes} for the whole pool and
     * {@code maxBytesPerSender} for one account, both counted by {@link #footprint}. The parked
     * share is derived from {@code maxBytes}. Policy only, never consensus: a refused transaction
     * is a valid one this node declines to hold, and another node may hold it.
     */
    public MemPool(NetworkParameters params, SignatureVerifier verifier, AccountView accounts,
                   int maxSize, int maxPerSender, java.util.function.LongSupplier clock,
                   long maxBytes, long maxBytesPerSender) {
        if (maxBytes <= 0 || maxBytesPerSender <= 0) {
            throw new IllegalArgumentException("byte budgets must be positive");
        }
        this.params = params;
        this.verifier = verifier;
        this.accounts = accounts;
        this.maxSize = maxSize;
        this.maxPerSender = maxPerSender;
        this.clock = clock;
        this.maxBytes = maxBytes;
        this.maxBytesPerSender = maxBytesPerSender;
        this.maxParkedBytes = maxBytes / PARKED_SHARE_DENOMINATOR;
    }

    /**
     * Heap a pooled transaction is billed for: its wire length, which already holds the payload of
     * every kind but TRANSFER. A transfer's wire form omits {@code data} and the JSON decoder refuses
     * it on a transfer, yet a transfer built in process can still carry it (unsigned: the content
     * hash leaves it out) and the pool keeps the object, so that payload is billed too and no byte
     * escapes the budget.
     */
    static long footprint(Transaction tx) {
        return tx.sizeBytes() + (tx.kind().hasPayload() ? 0L : tx.data().length);
    }

    /**
     * Maximum this transaction can debit its sender: value + fee, or value + full gas budget.
     * Overflow saturates to {@link Long#MAX_VALUE} instead of throwing: an overflowing
     * {@code gasLimit*gasPrice} used to escape {@code addTransaction} as an unhandled
     * ArithmeticException (audit M7); now it just reads as "more than any balance" and the
     * caller's balance check rejects it (BALANCE_TOO_LOW).
     */
    private static long maxSpend(Transaction tx) {
        try {
            if (tx.kind().isContract()) {
                return Math.addExact(tx.amount().amount(), Math.multiplyExact(tx.gasLimit(), tx.gasPrice()));
            }
            return Math.addExact(tx.amount().amount(), tx.fee().amount());
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    public ExecutionStatus addTransaction(Transaction transaction) {
        // Structural gates first, before the lock: they are pure (no pool state) and mirror the
        // executor's consensus gates, so a rejected transaction costs no lock acquisition and no
        // pool mutation — the pool's cheapest-first DoS doctrine. See TransactionAdmission.
        ExecutionStatus gate = TransactionAdmission.check(params, accounts, clock, transaction);
        if (gate != SUCCESS) {
            return gate;
        }
        Transaction tx = transaction;
        lock.lock();
        try {
            purgeExpiredParked(); // lazy TTL: gap-parked transactions eventually die (PARKED_TTL_MILLIS)
            SHA256Hash id = transaction.hashContents();
            if (contentHashes.contains(id)) {
                return ALREADY_IN_QUEUE;
            }

            PublicAddress from = tx.from();
            // Sender must have a confirmed wallet, exactly as the block executor requires
            // (SENDER_DOES_NOT_EXIST). Without this, a free signed no-op (amount 0, fee 0)
            // from a fresh keypair is admitted, selected into every candidate block, gets the
            // block rejected at execution, is never purged, and halts production network-wide.
            if (!accounts.senderExists(from)) {
                return SENDER_DOES_NOT_EXIST;
            }
            long confirmedNonce = accounts.confirmedNextNonce(from);
            if (tx.nonce() < confirmedNonce) {
                return INVALID_TRANSACTION_NONCE; // already spent
            }

            NavigableMap<Long, Transaction> pending = bySender.get(from);
            Transaction replaced = null;
            if (pending != null && (replaced = pending.get(tx.nonce())) != null) {
                // Replace-by-fee (RBF_MIN_BUMP_PERCENT): a LIVE pooled transaction (in the sender's
                // contiguous, currently-minable nonce run) may be replaced by one paying strictly
                // more TO THE MINER — compared on FeePolicy.minerRevenue (fee + declared gas
                // budget for calls), the same metric as the admission floor, so a CALL cannot be
                // "replaced" by a tx with a higher plain fee but lower actual revenue (audit
                // follow-up). Without a bump rule a sender whose fee became uncompetitive could
                // never raise it (its only resubmit was rejected as a duplicate), and a free
                // replacement would let anyone churn slots. A PARKED transaction is never
                // replaced here — it expires by TTL or yields to the capacity eviction instead.
                long oldRevenue = FeePolicy.minerRevenue(replaced);
                long required;
                try {
                    required = Math.addExact(oldRevenue, Math.max(1, oldRevenue / RBF_MIN_BUMP_PERCENT));
                } catch (ArithmeticException overflow) {
                    return TRANSACTION_FEE_TOO_LOW; // an astronomical old revenue cannot be bumped
                }
                if (FeePolicy.minerRevenue(tx) < required || !isLive(pending, confirmedNonce, tx.nonce())) {
                    return INVALID_TRANSACTION_NONCE; // duplicate nonce without a sufficient bump
                }
            }
            if (pending != null && pending.size() >= maxPerSender && replaced == null) {
                return QUEUE_FULL; // one sender cannot monopolise the pool
            }

            // Byte budgets, beside the count caps (the count alone let 128 KiB payloads fill the
            // heap — POOL-12). The per-sender one only reads, so like the per-sender count cap it
            // can sit ahead of the signature; the pool-wide ones follow the signature below.
            long cost = footprint(tx);
            long replacedCost = replaced == null ? 0 : slotByHash.get(replaced.hashContents()).bytes();
            Held mine = held.get(from);
            long senderBytes = (mine == null ? 0 : mine.bytes) - replacedCost + cost;
            if (senderBytes > maxBytesPerSender) {
                return QUEUE_FULL; // one sender cannot monopolise the pool's bytes
            }

            // Cumulative spend across this sender's pending set + candidate. A contract
            // transaction can spend its attached value plus the whole gas budget. A replaced
            // transaction's spend is excluded — it leaves the pool in the same insert below.
            // addExact makes the overflow rejection structural (audit: unchecked accumulation):
            // any wrap means the true sum exceeds every possible balance.
            long spend = maxSpend(tx);
            if (pending != null) {
                try {
                    for (Transaction p : pending.values()) {
                        if (p != replaced) {
                            spend = Math.addExact(spend, maxSpend(p));
                        }
                    }
                } catch (ArithmeticException overflow) {
                    return BALANCE_TOO_LOW;
                }
            }
            if (spend < 0 || spend > accounts.confirmedBalance(from)) {
                return BALANCE_TOO_LOW;
            }

            // Signature is verified BEFORE the capacity/eviction step, which is the only step here
            // that mutates the pool: planRoom may displace a parked victim, and if that ran
            // ahead of verification an attacker could evict honest parked transactions for free with
            // a garbage signature — an unauthenticated, zero-cost censorship of a full pool (audit
            // V4). The cheap read-only gates above still run first, so verify only ever pays for a
            // structurally-valid candidate; only the state-changing eviction now sits behind it.
            if (!verifier.verify(transaction)) {
                return INVALID_SIGNATURE;
            }

            // Pool-wide byte budgets, beside the count cap below but plain refusals, checked BEFORE
            // the eviction: a newcomer refused for bytes must not have cost a parked victim its
            // slot. The quarter bills every byte outside the sender's live run, whether or not its
            // front is present: a tiny front would otherwise launder a gapped tail, which turns into
            // dead weight the moment the front is mined. It binds only a newcomer that ADDS parked
            // bytes, so a minable payload is never refused for it. With the parked share capped, a
            // pool full of bytes is mostly full of minable traffic: legitimate saturation.
            long parkedBefore = mine == null ? 0 : mine.parked;
            long parkedAfter = senderBytes - liveBytes(pending, confirmedNonce, tx);
            if (parkedAfter > parkedBefore && parkedBytes - parkedBefore + parkedAfter > maxParkedBytes) {
                return QUEUE_FULL;
            }

            // Capacity, checked after the validity gates AND the signature so eviction runs only for a
            // genuine, authenticated candidate. A full pool no longer blindly rejects: if some sender
            // is fully parked (its confirmed nonce is absent, so NONE of its txs are minable now) that
            // dead weight yields to a more useful newcomer, so honest ready/fee-paying traffic can
            // never be crowded out permanently by parked gap-txs (audit 5th-pass, mempool censorship).
            // If the pool is full of live txs instead, this is legitimate saturation and we still shed
            // the newcomer.
            // Room for the newcomer, planned before anything is removed: pool-wide bytes and the count
            // cap, freed by a parked victim and then by live tails priced below the newcomer (POOL-13).
            List<Transaction> displaced = planRoom(from, tx, confirmedNonce, cost - replacedCost,
                replaced == null && size >= maxSize);
            if (displaced == null) {
                return QUEUE_FULL;
            }
            for (Transaction victim : displaced) {
                remove(victim.hashContents());
            }
            // Re-derive each displaced sender once, not per victim: each read takes the consensus lock.
            displaced.stream().map(Transaction::from).distinct()
                .forEach(s -> refreshParked(s, accounts.confirmedNextNonce(s)));

            if (replaced != null) {
                remove(replaced.hashContents());
            }
            bySender.computeIfAbsent(from, a -> new TreeMap<>()).put(tx.nonce(), transaction);
            contentHashes.add(id);
            slotByHash.put(id, new Slot(from, tx.nonce(), cost, FeePolicy.minerRevenue(tx), weightOf(tx)));
            admittedAt.put(id, clock.getAsLong());
            size++;
            retainedBytes += cost;
            held.computeIfAbsent(from, a -> new Held()).bytes += cost;
            refreshParked(from, confirmedNonce);
            return SUCCESS;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Whether the pooled transaction at {@code nonce} is LIVE: part of the sender's contiguous
     * nonce run starting at the confirmed next nonce, so it is currently minable. Only live
     * transactions are replaceable by fee bump (see {@code addTransaction}).
     */
    private static boolean isLive(NavigableMap<Long, Transaction> pending, long confirmedNonce, long nonce) {
        if (nonce < confirmedNonce) {
            return false;
        }
        return pending.subMap(confirmedNonce, true, nonce, true).size() == nonce - confirmedNonce + 1;
    }

    /**
     * Lazy parked-TTL expiry (PARKED_TTL_MILLIS): drops every transaction whose sender is FULLY
     * parked — its confirmed next nonce absent, so a nonce gap makes none of its queue minable —
     * and that has sat in the pool past the TTL. Live queues are never touched. Runs on
     * {@code addTransaction} and {@code getTransactionsForBlock}, so an idle pool costs nothing.
     *
     * <p>Throttled to at most one full scan per {@link #PURGE_INTERVAL_MS}: each sender check
     * calls {@code confirmedNextNonce}, which takes the consensus lock and reads the nonce store,
     * so an unthrottled per-add scan let a cheap multi-sender flood turn every admission into
     * O(senders) consensus-lock acquisitions (audit follow-up: anti-DoS fix turned amplifier).
     * The TTL is hours; a minute of extra lag changes nothing.
     */
    private static final long PURGE_INTERVAL_MS = 60_000L;
    // Seeded far in the past so the very first call always scans (tests and boot both rely on it).
    private long lastPurgeAt = Long.MIN_VALUE / 2;

    private void purgeExpiredParked() {
        long now = clock.getAsLong();
        if (now - lastPurgeAt < PURGE_INTERVAL_MS) {
            return;
        }
        lastPurgeAt = now;
        for (PublicAddress sender : new ArrayList<>(bySender.keySet())) {
            NavigableMap<Long, Transaction> pending = bySender.get(sender);
            long confirmed = accounts.confirmedNextNonce(sender);
            if (pending.containsKey(confirmed)) {
                continue; // live queue — the TTL only expires never-minable dead weight
            }
            for (Transaction t : new ArrayList<>(pending.values())) {
                Long since = admittedAt.get(t.hashContents());
                if (since != null && now - since >= PARKED_TTL_MILLIS) {
                    remove(t.hashContents());
                }
            }
            refreshParked(sender, confirmed);
        }
    }

    /**
     * Selection and eviction rate: miner revenue per serialized byte (POOL-13), so a 128 KiB payload at
     * the minimum fee ranks far below a small transfer at the same fee. A contract call is weighed by its
     * declared gas budget where that exceeds its bytes, so while the budget is the larger weight its rate
     * is its gas price and the budget cannot buy rank; where the bytes are the larger weight the rate is
     * {@code gasLimit × gasPrice} per byte. A CALL pays the block at least {@code gasPrice × (CALL_BASE +
     * input bytes)} even if it reverts at once, because its input is charged before it runs, so the declared
     * rate is a lower bound of what the block pays per byte for that input. What the rate still does not see
     * is a call whose execution uses less than its gas limit: the rest of the declared budget is never
     * paid. Rates are compared
     * exactly by {@link FeePolicy#compareRate}, never divided. {@code FeePolicy.minerRevenue} stays the
     * metric for the admission floor and RBF, where the total locked value is what matters.
     */
    private static long weightOf(Transaction tx) {
        return tx.kind().isContract() ? Math.max(footprint(tx), tx.gasLimit()) : footprint(tx);
    }

    /** Orders by rate, lowest first: the order in which a full pool gives transactions up. */
    private static int compareRate(Transaction a, Transaction b) {
        return FeePolicy.compareRate(FeePolicy.minerRevenue(a), weightOf(a),
            FeePolicy.minerRevenue(b), weightOf(b));
    }

    /** Orders by rate, highest first, so {@code a} before {@code b} when {@code a} pays more per weight. */
    private static int compareRateDescending(Transaction a, Transaction b) {
        return compareRate(b, a);
    }

    /**
     * Selects up to {@code maxTransactions} transactions for a new block: per sender, the
     * contiguous nonce run starting at the confirmed next nonce, within the confirmed balance.
     *
     * <p>Selection is greedy by revenue RATE (audit M9, then fee-market fix): at each step the
     * highest fee-per-byte rate (POOL-13) <em>currently selectable</em> transaction — the front of
     * some sender's contiguous run — is taken, then that sender's run advances. Ties break by
     * nonce then address, so the result is still a deterministic pure function of pool + chain
     * state. The previous raw-address-order iteration let an attacker grind low-prefix
     * addresses and fill every block with zero-fee transactions, permanently crowding out
     * fee-paying traffic for free; miners now always take the best-paying executable work
     * first — and paying for priority requires a real rate, not a declared-never-paid budget.
     */
    public List<Transaction> getTransactionsForBlock(int maxTransactions) {
        lock.lock();
        try {
            purgeExpiredParked(); // lazy TTL: never select expired gap-parked dead weight
            // Per-sender selection cursor: the next nonce of its contiguous run and the balance
            // still available to that run. Only the cursor's front tx is a selection candidate.
            record Cursor(long nextNonce, long budget) {}
            Map<PublicAddress, Cursor> cursors = new HashMap<>();
            // The candidate frontier: one entry per sender, ordered by priority rate (desc),
            // then nonce, then address — a total order, so the greedy pick is deterministic.
            java.util.PriorityQueue<Map.Entry<PublicAddress, Transaction>> frontier =
                new java.util.PriorityQueue<>(Map.Entry.<PublicAddress, Transaction>comparingByValue(
                    (a, b) -> {
                        Transaction ta = a;
                        Transaction tb = b;
                        int byRate = compareRateDescending(ta, tb);
                        if (byRate != 0) {
                            return byRate;
                        }
                        int byNonce = Long.compare(ta.nonce(), tb.nonce());
                        return byNonce != 0 ? byNonce : java.util.Arrays.compareUnsigned(
                            ta.from().toBytes(), tb.from().toBytes());
                    }).thenComparing(Map.Entry.comparingByKey(ADDRESS_ORDER)));
            for (Map.Entry<PublicAddress, NavigableMap<Long, Transaction>> e : bySender.entrySet()) {
                if (!accounts.senderExists(e.getKey())) {
                    continue; // never select an unexecutable sender (see addTransaction)
                }
                long nonce = accounts.confirmedNextNonce(e.getKey());
                Transaction front = e.getValue().get(nonce);
                if (front != null) {
                    cursors.put(e.getKey(), new Cursor(nonce, accounts.confirmedBalance(e.getKey())));
                    frontier.add(Map.entry(e.getKey(), front));
                }
            }
            List<Transaction> selected = new ArrayList<>(Math.min(maxTransactions, size));
            long blockGas = 0;
            while (selected.size() < maxTransactions && !frontier.isEmpty()) {
                var best = frontier.poll();
                PublicAddress sender = best.getKey();
                Cursor cursor = cursors.get(sender);
                Transaction tx = best.getValue();
                long spend = maxSpend(tx);
                long gasAfter = tx.kind().isContract()
                    ? BlockGasRule.add(params, blockGas, tx.gasLimit()) : blockGas;
                if (spend <= cursor.budget() && gasAfter != BlockGasRule.EXCEEDED) {
                    blockGas = gasAfter;
                    selected.add(tx);
                    NavigableMap<Long, Transaction> pending = bySender.get(sender);
                    Transaction next = pending.get(cursor.nextNonce() + 1);
                    cursors.put(sender, new Cursor(cursor.nextNonce() + 1, cursor.budget() - spend));
                    if (next != null) {
                        frontier.add(Map.entry(sender, next));
                    }
                }
                // Over-budget or over the block gas cap: the sender's run stalls here (its later
                // nonces cannot be selected either), so nothing is re-offered for it — other senders
                // with smaller gas still fill the block.
            }
            return selected;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Drops a block's transactions and any now-stale ones (nonce below the new
     * confirmed next nonce). Call after the chain applies a block.
     */
    public void onBlockApplied(Block block) {
        lock.lock();
        try {
            for (Transaction t : block.transactions()) {
                if (!t.isTransactionFee()) {
                    remove(t.hashContents());
                }
            }
            pruneStale();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Throttle for the parked-candidate scan in {@link #parkedVictim}: each sender check
     * calls {@code confirmedNextNonce}, which takes the consensus lock and reads the nonce store,
     * so an unthrottled per-admission scan let a flood of signed gap-transactions turn every
     * admission into O(pool-senders) consensus-lock acquisitions — with the mempool lock held
     * across the whole scan, so admissions transitively stalled behind multi-second {@code
     * addBlock} executions (audit follow-up: the eviction path needed the same throttle its
     * sibling {@link #purgeExpiredParked} already had). One scan per second is ample: evictions
     * between scans drain the cached candidate list, and each candidate is re-validated live
     * (O(1)) immediately before removal, so a stale cache can never evict a sender that has
     * become live since the scan.
     */
    private static final long PARKED_SCAN_INTERVAL_MS = 1_000L;
    // Seeded far in the past so the very first call always scans (tests and boot both rely on it).
    private long lastParkedScanAt = Long.MIN_VALUE / 2;
    private List<Transaction> parkedCandidates = List.of();

    /**
     * The fully parked victim a newcomer may displace, or null. A parked victim is a slot held by a
     * <em>fully parked</em> sender — one whose confirmed next nonce is absent from its pending set, so
     * none of its queued transactions can be selected into a block now or by any contiguous run. Only
     * the choice is made here: {@link #planRoom} removes it, and only once the whole admission fits.
     *
     * <p>This is the eviction half of the nonce-gap-parking defence (audit 5th-pass): a pool with no
     * eviction and no TTL could be filled once, cheaply and permanently, with individually-valid but
     * never-minable gap transactions, censoring all honest traffic network-wide. A ready or
     * higher-rate newcomer now always displaces that dead weight. A live (progressing) sender is never
     * evicted here, so legitimate saturation still yields {@code QUEUE_FULL}.
     */
    private Transaction parkedVictim(PublicAddress from, Transaction incoming) {
        long now = clock.getAsLong();
        if (now - lastParkedScanAt >= PARKED_SCAN_INTERVAL_MS) {
            lastParkedScanAt = now;
            List<Transaction> candidates = new ArrayList<>();
            for (Map.Entry<PublicAddress, NavigableMap<Long, Transaction>> e : bySender.entrySet()) {
                NavigableMap<Long, Transaction> pending = e.getValue();
                long confirmed = accounts.confirmedNextNonce(e.getKey());
                if (pending.containsKey(confirmed)) {
                    continue; // sender is making progress (front present) — never evict a live queue
                }
                // Fully parked: its deepest (highest-nonce) tx is the furthest from ever being minable.
                candidates.add(pending.lastEntry().getValue());
            }
            parkedCandidates = candidates;
        }
        Transaction victim = null;
        for (Transaction c : parkedCandidates) {
            // Skip candidates already gone from the pool (evicted, expired or replaced since the scan).
            // The lowest rate per byte is elected (POOL-13), as live eviction ranks them.
            if ((victim == null || compareRate(c, victim) < 0) && contentHashes.contains(c.hashContents())) {
                victim = c;
            }
        }
        if (victim == null) {
            return null; // no parked slots — the pool is legitimately full of live transactions
        }
        // Only displace parked dead weight for a newcomer worth more than it: one that is itself ready
        // (immediately minable for its sender) or pays a strictly higher rate per byte than the victim.
        // A gapped, no-higher-rate newcomer cannot churn the pool. Parked dead weight forfeits no block
        // revenue, so a ready newcomer displaces it whatever its rate.
        boolean incomingReady = incoming.nonce() == accounts.confirmedNextNonce(from);
        if (!incomingReady && compareRate(incoming, victim) <= 0) {
            return null;
        }
        // The parked status is cached: re-verify the victim's sender is STILL fully parked (one
        // consensus-lock read, not a scan) so a sender unparked since the scan never loses a live tx.
        Slot victimSlot = slotByHash.get(victim.hashContents());
        if (victimSlot == null) {
            return null;
        }
        NavigableMap<Long, Transaction> victimPending = bySender.get(victimSlot.sender());
        long victimConfirmed = accounts.confirmedNextNonce(victimSlot.sender());
        if (victimPending == null || victimPending.containsKey(victimConfirmed)) {
            return null;
        }
        return victim;
    }

    /**
     * Plans the room a newcomer needs before anything is removed, so a refused newcomer evicts nothing.
     * It needs {@code growth} more bytes than the pool retains, and one slot when {@code needSlot}. A
     * fully parked victim ({@link #parkedVictim}) yields the slot first. Live tails then follow, cheapest
     * first, each only while it pays a strictly lower rate than the newcomer: a run is displaced from its
     * tail, so the transactions below a displaced tail become the tail, are offered next, and nothing
     * above a displaced transaction is stranded. The newcomer's own sender is never displaced. Only a
     * newcomer that is live for its sender (see {@link #reachesLiveRun}) may displace live tails: a gapped
     * one is not minable, so it would take a slot no block can spend and evict one that is.
     *
     * @return the transactions to remove, or null when the newcomer does not fit at its rate
     */
    private List<Transaction> planRoom(PublicAddress from, Transaction incoming, long confirmedNonce,
                                       long growth, boolean needSlot) {
        long excess = retainedBytes + growth - maxBytes;
        List<Transaction> victims = new ArrayList<>();
        if (needSlot) {
            Transaction parked = parkedVictim(from, incoming);
            if (parked != null) {
                victims.add(parked);
                excess -= footprint(parked);
                needSlot = false;
            }
        }
        if ((needSlot || excess > 0) && !reachesLiveRun(from, confirmedNonce, incoming.nonce())) {
            return null; // a gapped newcomer displaces no live transaction
        }
        long price = FeePolicy.minerRevenue(incoming);
        long weight = weightOf(incoming);
        Iterator<Slot> tailsInOrder = tails.iterator();
        Slot nextTail = nextForeignTail(tailsInOrder, from);
        PriorityQueue<Slot> exposed = new PriorityQueue<>(CHEAPEST_FIRST);
        while (needSlot || excess > 0) {
            Slot cand;
            if (nextTail != null && (exposed.isEmpty() || CHEAPEST_FIRST.compare(nextTail, exposed.peek()) < 0)) {
                cand = nextTail;
                nextTail = nextForeignTail(tailsInOrder, from);
            } else if (!exposed.isEmpty()) {
                cand = exposed.poll();
            } else {
                return null; // no live transaction left to displace
            }
            if (FeePolicy.compareRate(cand.price(), cand.weight(), price, weight) >= 0) {
                return null; // the cheapest remaining live transaction is not outbid, so none of them is
            }
            NavigableMap<Long, Transaction> pending = bySender.get(cand.sender());
            victims.add(pending.get(cand.nonce()));
            needSlot = false;
            excess -= cand.bytes();
            if (cand.nonce() > held.get(cand.sender()).runFrom) {
                Transaction below = pending.get(cand.nonce() - 1);
                if (below != null) {
                    exposed.add(slotByHash.get(below.hashContents()));
                }
            }
        }
        return victims;
    }

    /** The first tail, in eviction order, that does not belong to {@code from}; null when none is left. */
    private static Slot nextForeignTail(Iterator<Slot> tailsInOrder, PublicAddress from) {
        while (tailsInOrder.hasNext()) {
            Slot tail = tailsInOrder.next();
            if (!tail.sender().equals(from)) {
                return tail;
            }
        }
        return null;
    }

    /**
     * Whether a newcomer at {@code nonce} would be minable once admitted: it is the sender's confirmed next
     * nonce, or the sender's pending run reaches it with no gap. Only a live newcomer may displace live
     * transactions (POOL-13).
     */
    private boolean reachesLiveRun(PublicAddress sender, long confirmedNonce, long nonce) {
        if (nonce == confirmedNonce) {
            return true;
        }
        NavigableMap<Long, Transaction> pending = bySender.get(sender);
        return pending != null && nonce > confirmedNonce
            && pending.subMap(confirmedNonce, true, nonce, false).size() == nonce - confirmedNonce;
    }

    /**
     * Re-checks every sender's run against the chain as it now stands, without a block to drop.
     * A reorg lowers confirmed nonces and balances through {@code popBlock}, which never reaches
     * {@link #onBlockApplied}; without this the unaffordable runs it strands pin pool slots until
     * the next applied block happens to purge them (POOL-10 only fired from there).
     */
    public void revalidate() {
        lock.lock();
        try {
            pruneStale();
        } finally {
            lock.unlock();
        }
    }

    private void pruneStale() {
        for (PublicAddress sender : new ArrayList<>(bySender.keySet())) {
            NavigableMap<Long, Transaction> pending = bySender.get(sender);
            long confirmed = accounts.confirmedNextNonce(sender);
            for (Transaction t : new ArrayList<>(pending.headMap(confirmed, false).values())) {
                remove(t.hashContents());
            }
            // A live front is not a live run: funds may have moved (a confirmed tx drained the
            // sender), leaving unaffordable txs that would pin pool slots forever. Walk the contiguous
            // run against the confirmed balance and drop from the first unaffordable tx on.
            if (accounts.senderExists(sender)) {
                long budget = accounts.confirmedBalance(sender);
                boolean broke = false;
                for (long n = confirmed; ; n++) {
                    Transaction t = pending.get(n);
                    if (t == null) {
                        break;
                    }
                    long spend = maxSpend(t);
                    if (!broke && spend <= budget) {
                        budget -= spend;
                        continue;
                    }
                    broke = true;
                    remove(t.hashContents());
                }
            }
            refreshParked(sender, confirmed); // the chain moved: re-derive the parked bytes (a no-op once emptied)
        }
    }

    /**
     * Bytes of {@code pending} (null: none) in the contiguous nonce run starting at
     * {@code confirmedNonce}, the minable part of a queue, with {@code extra} standing in at its own
     * nonce. Everything else a sender holds is parked.
     */
    private static long liveBytes(NavigableMap<Long, Transaction> pending, long confirmedNonce, Transaction extra) {
        long live = 0;
        for (long nonce = confirmedNonce; ; nonce++) {
            Transaction t = extra != null && extra.nonce() == nonce ? extra
                : pending == null ? null : pending.get(nonce);
            if (t == null) {
                return live;
            }
            live += footprint(t);
        }
    }

    /**
     * Re-derives how many of a sender's bytes are parked (outside the contiguous run from its
     * confirmed next nonce, so a gap keeps them from being mined) and moves {@link #parkedBytes}
     * with it. The figure is cached because reading the confirmed nonce takes the consensus lock;
     * it is refreshed wherever the pool already holds that nonce: on admission, after a TTL or
     * eviction removal, and when the chain moves ({@link #onBlockApplied}, {@link #revalidate}).
     */
    private void refreshParked(PublicAddress sender, long confirmedNonce) {
        Held account = held.get(sender);
        if (account == null) {
            return;
        }
        NavigableMap<Long, Transaction> pending = bySender.get(sender);
        long parked = account.bytes - liveBytes(pending, confirmedNonce, null);
        parkedBytes += parked - account.parked;
        account.parked = parked;
        if (account.tail != null) {
            tails.remove(account.tail);
        }
        account.tail = liveTail(pending, confirmedNonce);
        if (account.tail != null) {
            tails.add(account.tail);
        }
        account.runFrom = confirmedNonce;
    }

    /** The slot of the highest nonce in the contiguous run from {@code confirmedNonce}, null when there is none. */
    private Slot liveTail(NavigableMap<Long, Transaction> pending, long confirmedNonce) {
        Transaction last = null;
        for (long nonce = confirmedNonce; pending != null && pending.containsKey(nonce); nonce++) {
            last = pending.get(nonce);
        }
        return last == null ? null : slotByHash.get(last.hashContents());
    }

    private void remove(SHA256Hash contentHash) {
        Slot slot = slotByHash.remove(contentHash);
        if (slot == null) {
            return; // unknown (or already evicted) — nothing indexed for this hash
        }
        NavigableMap<Long, Transaction> pending = bySender.get(slot.sender());
        if (pending != null) {
            pending.remove(slot.nonce());
            if (pending.isEmpty()) {
                bySender.remove(slot.sender());
            }
        }
        contentHashes.remove(contentHash);
        admittedAt.remove(contentHash);
        size--;
        // The one place a transaction's bytes leave the pool: every removal path (mined, replaced,
        // evicted, expired, revalidated away) runs through here, so the byte counters cannot drift.
        // Each caller then runs refreshParked for the sender, which re-derives the parked share.
        retainedBytes -= slot.bytes();
        Held account = held.get(slot.sender());
        account.bytes -= slot.bytes();
        if (account.tail != null) {
            tails.remove(account.tail); // else the caller's refreshParked re-derives it
            account.tail = null;
        }
        if (account.bytes == 0) {
            parkedBytes -= account.parked; // else the caller's refreshParked re-derives it
            held.remove(slot.sender());
        }
    }

    /** Bytes the pool retains in all, by {@link #footprint}: the quantity the byte budgets bound. */
    public long retainedBytes() {
        lock.lock();
        try {
            return retainedBytes;
        } finally {
            lock.unlock();
        }
    }

    /** The part of {@link #retainedBytes()} that is parked: outside its sender's live run, so never minable now. */
    public long parkedBytes() {
        lock.lock();
        try {
            return parkedBytes;
        } finally {
            lock.unlock();
        }
    }

    /** Bytes the pool retains for one sender, 0 for a sender with nothing pooled. */
    public long retainedBytes(PublicAddress sender) {
        lock.lock();
        try {
            Held account = held.get(sender);
            return account == null ? 0 : account.bytes;
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try {
            return size;
        } finally {
            lock.unlock();
        }
    }

    public boolean contains(SHA256Hash contentHash) {
        lock.lock();
        try {
            return contentHashes.contains(contentHash);
        } finally {
            lock.unlock();
        }
    }
}
