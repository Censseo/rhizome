package rhizome.node;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import rhizome.core.mempool.ExecutionStatus;
import rhizome.crypto.SHA256Hash;

/**
 * Gossip ban-score for the PUSH paths: a bounded, windowed strike count per client.
 *
 * <p>The pull-sync ban list only punishes what this node fetches, never what is pushed at it, so a
 * peer spamming {@code /submit} with invalid blocks or {@code /add_transaction} with
 * corrupt-signature transactions accumulated no score at all (audit: gossip push ban-score). Once
 * a client reaches {@link #STRIKE_LIMIT} faults in a window the HTTP boundary sheds that client's next push with
 * 429 <em>before decoding the body</em>, for the rest of the window. The peer is NOT evicted from
 * the registry — honest pull-sync is unaffected.
 *
 * <p>The table is bounded because its key is attacker-influenced, and the bound is where this
 * gets subtle. Overflow used to be metered into a shared bucket that the shed never consulted, so
 * once 8192 keys were live the shed silently stopped applying to every new IP (audit I-2,
 * fail-open). Consulting that bucket instead would have been worse: shedding every untracked
 * client hands an attacker a global push-path DoS for the price of filling the table, the same
 * eclipse lever {@code PeerBanList} refuses for its own overflow. Evicting the stalest window has
 * neither failure mode, and the victim is another recent offender — honest first pushes never
 * create a window at all (see {@link #observe}), so they cannot displace one.
 *
 * <p>Replays are the other way a push can be free forever: re-sending a known block or transaction
 * answers {@code INVALID_BLOCK_ID} or {@code ALREADY_IN_QUEUE}, which are not faults, so one client
 * could make the engine or the pool re-check it indefinitely (API-14). A push of a payload the same
 * client already pushed {@link #REPLAY_FREE_PUSHES} times within the window is a replay (see
 * {@link #isReplay}): the HTTP boundary refuses it before the engine or the pool runs. A replay is
 * never a strike, because three or more honest nodes behind one NAT address each relay every item
 * once, and striking that would shed their own fresh blocks too; a replaying client is bounded by its
 * per-client share of the aggregate budgets instead. The same payload from another client is honest
 * gossip and is not a replay, nor are repeats from a direct loopback client, which is this host and
 * shares its address with its co-located peers. The replay memory is bounded across all clients by
 * {@link #REPLAY_MEMORY}, so a client that cycles more distinct payloads than that within one window
 * escapes the refusal; that residual is bounded by the same per-client share.
 */
final class PushStrikeTable {

    /** Push faults a client may commit per rolling window before the early shed applies. */
    static final int STRIKE_LIMIT = 20;
    static final long WINDOW_MS = 60_000L;
    static final int MAX_KEYS = 8_192;
    /**
     * (client, payload) pairs remembered for replay detection, across every client. Each pair is kept
     * for {@link #WINDOW_MS} after its first push, and when the memory is full the oldest pair is
     * evicted first. A replay cycle longer than this bound escapes its refusal (see the class javadoc).
     */
    static final int REPLAY_MEMORY = 65_536;
    /**
     * Pushes of one payload by one client that reach the engine or the pool within the window: the
     * first and the second. A third or later push is refused as a replay, without a strike. Two lets
     * two honest co-located relays each push the same block once; from a third such relay behind the
     * same address the item is refused, and it has already arrived through the first two.
     */
    static final int REPLAY_FREE_PUSHES = 2;

    /**
     * Outcomes that tell the sender to retry the same payload later, which are node-side conditions
     * (the node is syncing, degraded, or shedding) and so never a replay: they are not remembered, and
     * an honest retry of a block answered IS_SYNCING is never counted against its sender. A
     * BALANCE_TOO_LOW or QUEUE_FULL answer is not in this set, so an identical repeat of it is counted
     * like any other push and refused past the {@link #REPLAY_FREE_PUSHES} allowance, which covers an
     * honest retry.
     */
    private static final Set<ExecutionStatus> RETRY_LATER = Set.of(
        ExecutionStatus.IS_SYNCING,
        ExecutionStatus.NODE_DEGRADED,
        ExecutionStatus.SUBMIT_THROTTLED);

    private static final class Strikes {
        volatile long windowStart;
        int count;
        Strikes(long windowStart) { this.windowStart = windowStart; }
    }

    /** A payload one client pushed; the replay memory's key. */
    private record Replay(String client, SHA256Hash payload) {}

    /** When a remembered pair was first pushed, and how many times it has been pushed since. */
    private static final class Seen {
        final long firstPush;
        int pushes = 1;
        Seen(long firstPush) { this.firstPush = firstPush; }
    }

    private final Map<String, Strikes> strikes = new ConcurrentHashMap<>();
    /**
     * The remembered (client, payload) pairs, in first-push order, guarded by its own monitor. Kept
     * apart from {@link #strikes} so honest first pushes never create or displace a strike window.
     */
    private final LinkedHashMap<Replay, Seen> replays = new LinkedHashMap<>();
    private final LongSupplier clock;

    PushStrikeTable() {
        this(System::currentTimeMillis);
    }

    /**
     * @param clock wall-clock source in milliseconds. Injectable because the window is the whole
     *              behaviour and it is a minute long: without a clock seam, "the count resets when
     *              the window rolls" can only be asserted by sleeping through it, so it never was.
     */
    PushStrikeTable(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * True for a push outcome that is PROVABLE junk — an explicit whitelist, never a prefix match.
     * Honest gossip routinely produces non-success statuses that must NOT strike on their own: a
     * rebroadcast block we already have ({@code INVALID_BLOCK_ID} / {@code INVALID_LASTBLOCK_HASH}),
     * an uncle reference our pool has not seen ({@code INVALID_UNCLES} — normal for a node with an
     * empty orphan pool, exactly the condition the sync path now fetches around), a nonce consumed
     * meanwhile or an insufficient RBF bump ({@code INVALID_TRANSACTION_NONCE}), clock drift
     * ({@code INVALID_TRANSACTION_TIMESTAMP}, {@code BLOCK_TIMESTAMP_TOO_OLD/TOO_CLOSE}), a state
     * root our accumulator config disagrees on ({@code INVALID_STATE_ROOT}), a balance view race
     * ({@code BALANCE_TOO_LOW}), a duplicate tx ({@code ALREADY_IN_QUEUE}) or an anti-DoS shed
     * ({@code SUBMIT_THROTTLED}). Striking those would throttle honest peers (audit collateral).
     * A repeat of one of them by the SAME client is a replay, refused but not a fault: see
     * {@link #isReplay}. The listed statuses are all deterministic structural violations no valid
     * block/tx produces.
     */
    static boolean isFault(ExecutionStatus status) {
        return status != null && FAULT_STATUSES.contains(status);
    }

    private static final Set<ExecutionStatus> FAULT_STATUSES = Set.of(
        ExecutionStatus.INVALID_SIGNATURE,
        ExecutionStatus.INVALID_NONCE,               // failed PoW
        ExecutionStatus.INVALID_CHAIN_ID,
        ExecutionStatus.INVALID_DIFFICULTY,
        ExecutionStatus.INVALID_MERKLE_ROOT,
        ExecutionStatus.INVALID_TRANSACTION_COUNT,
        ExecutionStatus.BLOCK_TOO_LARGE,
        ExecutionStatus.BLOCK_ID_TOO_LARGE,
        ExecutionStatus.INVALID_TRANSACTION_AMOUNT,
        ExecutionStatus.TRANSACTION_FEE_TOO_LOW,
        ExecutionStatus.INVALID_VOTE,
        ExecutionStatus.HEADER_HASH_INVALID,
        // § supply header commitment: a wrong accounting delta, a mid-chain start or a dropped
        // commitment are all deterministic structural violations no valid block produces — the
        // same provable-junk bar as every other entry here.
        ExecutionStatus.INVALID_SUPPLY,
        // Size and grammar of a box/token payload (TransactionAdmission, L07): a function of the
        // kind, the length and the pinned parameters alone, so no valid transaction produces them.
        // The block-level BOX_PAYLOAD_INVALID (DefaultBoxProcessor) measures Box.serializedSize, which
        // is HEADER_SIZE plus the payload's registers alone, so it is payload-determined too.
        ExecutionStatus.BOX_PAYLOAD_INVALID,
        ExecutionStatus.TOKEN_PAYLOAD_INVALID);

    /**
     * True when {@code clientKey} has reached {@link #STRIKE_LIMIT} faults inside the
     * current window: the HTTP boundary should shed its next push with 429 before decoding the
     * body, for the rest of the window.
     */
    boolean isShed(String clientKey) {
        Strikes s = strikes.get(clientKey);
        if (s == null) {
            return false;
        }
        long now = clock.getAsLong();
        synchronized (s) {
            if (now - s.windowStart >= WINDOW_MS) {
                return false; // stale window: the next fault starts a fresh count
            }
            return s.count >= STRIKE_LIMIT;
        }
    }

    /**
     * Records one provable fault against {@code clientKey} that carries no payload to remember, such
     * as a body that failed to decode.
     */
    void note(String clientKey) {
        Strikes s = entry(clientKey);
        synchronized (s) {
            strike(s);
        }
    }

    /**
     * Records one push outcome from {@code clientKey}, for the payload {@code payload} (the block or
     * transaction hash). A provable-junk {@code status} strikes, as {@link #note} does; nothing else
     * does. The push is also remembered for {@link #isReplay}, unless it is a retry directive or
     * {@code replayTracked} is false: a direct loopback client is this host, whose co-located peers
     * relay one another's blocks under one address.
     */
    void observe(String clientKey, SHA256Hash payload, ExecutionStatus status, boolean replayTracked) {
        if (status != null && RETRY_LATER.contains(status)) {
            return;
        }
        if (replayTracked) {
            recordPush(clientKey, payload, clock.getAsLong());
        }
        if (isFault(status)) {
            Strikes s = entry(clientKey);
            synchronized (s) {
                strike(s);
            }
        }
    }

    /**
     * True when {@code clientKey} already pushed {@code payload} {@link #REPLAY_FREE_PUSHES} times
     * within {@link #WINDOW_MS}, so this push is a replay (API-14). The caller refuses it before the
     * engine or the pool runs, and the refusal is no strike: three or more honest nodes behind one
     * address relay each item this way. Checked before a push and counted after it, so concurrent
     * pushes of one pair can each pass: the slack is the ingest pool's workers.
     */
    boolean isReplay(String clientKey, SHA256Hash payload) {
        synchronized (replays) {
            Seen seen = replays.get(new Replay(clientKey, payload));
            return seen != null && clock.getAsLong() - seen.firstPush < WINDOW_MS
                && seen.pushes >= REPLAY_FREE_PUSHES;
        }
    }

    /**
     * Counts one push of {@code payload} by {@code clientKey} at {@code now}. Expired pairs are dropped
     * from the eldest end first, since the map is kept in first-push order.
     */
    private void recordPush(String clientKey, SHA256Hash payload, long now) {
        synchronized (replays) {
            Iterator<Seen> firstPushes = replays.values().iterator();
            while (firstPushes.hasNext() && now - firstPushes.next().firstPush >= WINDOW_MS) {
                firstPushes.remove();
            }
            Replay key = new Replay(clientKey, payload);
            Seen seen = replays.get(key);
            if (seen != null) {
                seen.pushes++;
                return;
            }
            if (replays.size() >= REPLAY_MEMORY) {
                replays.remove(replays.keySet().iterator().next());
            }
            replays.put(key, new Seen(now));
        }
    }

    /** Counts one strike, rolling the window if it expired. Caller holds {@code s}'s monitor. */
    private void strike(Strikes s) {
        long now = clock.getAsLong();
        if (now - s.windowStart >= WINDOW_MS) {
            s.windowStart = now;
            s.count = 0;
        }
        s.count++;
    }

    /** The entry for {@code clientKey}, created (and room made in the table) when it is new. */
    private Strikes entry(String clientKey) {
        long now = clock.getAsLong();
        Strikes s = strikes.get(clientKey);
        if (s == null) {
            // Check-and-insert under one monitor (the PeerBanList discipline): a lock-free size()
            // check racing computeIfAbsent lets concurrent faults push the table past its bound.
            synchronized (strikes) {
                s = strikes.get(clientKey);
                if (s == null) {
                    if (strikes.size() >= MAX_KEYS) {
                        // Table full: reclaim expired windows first, then make room by dropping
                        // the STALEST window. The client offending right now is always tracked,
                        // so its next fault sheds. See the class javadoc for why neither
                        // fail-open nor shed-the-untracked is acceptable here.
                        strikes.values().removeIf(w -> now - w.windowStart >= WINDOW_MS);
                        if (strikes.size() >= MAX_KEYS) {
                            evictStalest();
                        }
                    }
                    s = strikes.computeIfAbsent(clientKey, k -> new Strikes(now));
                }
            }
        }
        return s;
    }

    /** Drops the entry whose window started longest ago, freeing exactly one slot. Called only
     *  under the {@link #strikes} monitor, and only when the table is full and nothing expired —
     *  the same O(n) cost the sweep just above already pays in that state. */
    private void evictStalest() {
        String stalestKey = null;
        long stalest = Long.MAX_VALUE;
        for (var e : strikes.entrySet()) {
            if (e.getValue().windowStart < stalest) {
                stalest = e.getValue().windowStart;
                stalestKey = e.getKey();
            }
        }
        if (stalestKey != null) {
            strikes.remove(stalestKey);
        }
    }

    /** Strikes recorded for {@code clientKey} in the current window; 0 once the window rolls. */
    int count(String clientKey) {
        Strikes s = strikes.get(clientKey);
        if (s == null) {
            return 0;
        }
        synchronized (s) {
            return clock.getAsLong() - s.windowStart >= WINDOW_MS ? 0 : s.count;
        }
    }

    /** Tracked keys, for tests and diagnostics. */
    int size() {
        return strikes.size();
    }
}
