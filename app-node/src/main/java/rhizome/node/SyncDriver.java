package rhizome.node;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import rhizome.core.blockchain.ChainEngine;
import rhizome.core.blockchain.ChainSynchronizer;
import rhizome.core.blockchain.HeaderSynchronizer;
import rhizome.core.blockchain.PeerProtocolException;
import rhizome.net.HttpPeerSource;
import rhizome.net.PeerExchange;
import rhizome.net.PeerRegistry;
import rhizome.net.PeerTokenPolicy;

/**
 * The node's periodic multi-peer sync round, extracted from RhizomeNode (archi-review lot L22,
 * constat 20): the round loop over all known peers, the per-round outcome accounting that feeds
 * {@code /stats}, the stall/eclipse counters and the ban scoring. The scheduler that arms it and
 * the object graph it drives stay in RhizomeNode; this class owns only the round itself, its
 * budget and its policy constants.
 *
 * <p>Single-threaded by design (the scheduler runs it on one thread); the cursor, counters and
 * report flags carry no synchronization.
 */
final class SyncDriver {

    private static final Logger log = LoggerFactory.getLogger(SyncDriver.class);

    // Ban-score costs per sync outcome. Serving an invalid chain (bad PoW, broken
    // continuity, claimed-heavy-proved-light) is a protocol violation, but the signal
    // most exposed to races — a peer mid-reorg can transiently serve a chain that reads
    // as invalid — must not ban on the first strike: PENALTY_INVALID = 34 of 100 takes
    // three strikes, and the address-wide escalation in PeerBanList keeps port-rotation
    // attacks compensated (testnet campaign S5: one transient PEER_INVALID during a
    // reorg eclipsed a healthy node). REORG_TOO_DEEP carries NO penalty at all: a branch
    // past the reorg horizon is not misbehaviour — on a forked network the losing camp
    // legitimately diverges deeper than finality — and scoring it accumulated +25/strike
    // to a 1 h ban, renewed hourly, a permanent mutual lock that prevented the natural
    // heal (testnet campaign replay: two equal-rate mining camps stayed locked for hours).
    // A genesis mismatch is usually just a misconfigured wrong-network node.
    static final int BAN_THRESHOLD = 100;
    private static final int PENALTY_INVALID = 34;
    private static final int PENALTY_INCOMPATIBLE = 10;

    /** Wall-clock budget for one sync round: past this, remaining peers are left for the next round so
     *  one slow (but not-yet-timed-out) peer, or a long tail of them, cannot starve later peers or delay
     *  the schedule (audit net #2). A single in-progress sync is never cut — the check is between peers,
     *  so a legitimate long catch-up from a good peer still completes. The ranking pass of the rounds
     *  that precede the node's first opening (see {@link #rankSeedsByProvenWork}) gets the same budget
     *  again, spent before this one starts. */
    private static final long SYNC_ROUND_BUDGET_MS = 60_000L;

    /**
     * Consecutive rounds without any sync progress (no EXTENDED/REORGED from any peer)
     * before a WARN is emitted, and the re-emission period for an ongoing stall. At the
     * default ~10 s sync period, 6 rounds ≈ 1 minute: an operator sees a stalled sync in
     * minutes, not in a 12-minute log post-mortem (testnet campaign S5).
     */
    private static final long PROGRESS_WARN_ROUNDS = 6;

    /**
     * A peer past the reorg horizon is refused every round for as long as the split lasts, and the
     * operator of a node on the losing side must hear of it: the first refusal of a peer is a warning
     * that names the runbook, its repeats within this period stay at debug level.
     */
    static final long REORG_HORIZON_WARN_PERIOD_MS = 60 * 60 * 1000L;

    /** Peers whose horizon warning was given in the last period; bounded well above the peer table. */
    private final OncePerPeriod horizonWarnings = new OncePerPeriod(REORG_HORIZON_WARN_PERIOD_MS, 1024);

    private final ChainEngine engine;
    // One for the driver's lifetime: its DifficultyMemo is synchronized and self-invalidating, and
    // a fresh synchronizer per round threw the memo away, re-folding difficulty from genesis.
    private final HeaderSynchronizer synchronizer;
    private final PeerRegistry registry;
    private final NodeService service;
    private final boolean blockPrivatePeers;
    private final PeerExchange exchange;
    private final PeerTokenPolicy peerTokenPolicy;
    private final long syncPeriodMs;
    private final long roundBudgetMs;

    /** Rotates the per-round starting peer (single sync thread, so no synchronization needed). */
    private long syncRoundCursor;

    /** Height at the start of the previous round: a height advance between ROUND STARTS resets the
     *  stall counter (see syncRound). Initialised to -1 so the first round counts as progressing. */
    private long lastObservedHeight = -1;

    /** Consecutive rounds with neither sync progress nor a height advance (single sync thread). */
    private long roundsWithoutProgress;

    /** Whether the previous round found every known peer banned (single sync thread). */
    private boolean eclipsedReported;

    SyncDriver(ChainEngine engine, PeerRegistry registry, NodeService service,
               boolean blockPrivatePeers, PeerExchange exchange, PeerTokenPolicy peerTokenPolicy,
               long syncPeriodMs) {
        this(engine, registry, service, blockPrivatePeers, exchange, peerTokenPolicy, syncPeriodMs,
            SYNC_ROUND_BUDGET_MS, new HeaderSynchronizer(engine));
    }

    /**
     * As above with the round budget and the synchronizer given, for tests that must exhaust the
     * budget without waiting a minute or outgrow the header window without mining 20 000 blocks.
     */
    SyncDriver(ChainEngine engine, PeerRegistry registry, NodeService service,
               boolean blockPrivatePeers, PeerExchange exchange, PeerTokenPolicy peerTokenPolicy,
               long syncPeriodMs, long roundBudgetMs, HeaderSynchronizer synchronizer) {
        this.roundBudgetMs = roundBudgetMs;
        this.engine = engine;
        this.synchronizer = synchronizer;
        this.registry = registry;
        this.service = service;
        this.blockPrivatePeers = blockPrivatePeers;
        this.exchange = exchange;
        this.peerTokenPolicy = peerTokenPolicy;
        this.syncPeriodMs = syncPeriodMs;
        synchronizer.onProgress(service::recordSyncProgress);
    }

    /** One sync round across all known peers; peer failures are isolated. */
    void syncRound() {
        // A degraded engine refuses every block with NODE_DEGRADED whoever serves it, and only an
        // operator restart lifts the barrier: a round would fetch from every peer to be refused by
        // the node itself, and the verdicts would land on the peers — answered, so confirmed and
        // credited a success, or struck (REORG-10). Nothing is asked and nothing is recorded; the
        // operator signal is the degraded field of /stats, not a round counter.
        if (engine.isDegraded()) {
            log.debug("Sync round skipped: node is degraded ({})", engine.degradedState());
            return;
        }
        List<String> peers = registry.snapshot();
        int n = peers.size();
        if (n == 0) {
            // NOT a quiet round to skip: an empty registry is the DEEPEST eclipse there is, and it
            // is also the SHAPE the eclipse actually takes in production — PeerRegistry.penalize
            // evicts a peer the moment its ban lands, so "every peer banned" almost never means "a
            // registry full of banned entries" (the state peersSkippedBanned counts) and almost
            // always means "a registry emptied by evictions". Returning here without publishing
            // froze /stats on the previous round's counters and emitted no WARN in exactly the
            // state the metric exists to surface (review follow-up to the S5 fix).
            publishRoundOutcome(engine.height(), 0, 0, 0, false);
            service.noteSyncRoundFinished(false, true, false);
            return;
        }
        // The round's progress baseline: on a healthy gossip-fed network, sync rounds
        // legitimately do nothing (peers PUSH blocks, so heights advance without any
        // EXTENDED/REORGED). "No progress" only means something when the HEIGHT is also
        // frozen — the exact S5 shape (a wedged node keeps 9 healthy peers, extends none,
        // and no block arrives from anywhere). The height is compared BETWEEN round starts
        // (not within one round, which lasts milliseconds): blocks land between rounds, so
        // a node whose chain advances at all — by any path — never counts a stalled round.
        long heightAtRoundStart = engine.height();
        int peersTried = 0;
        int peersSkippedBanned = 0;
        boolean progressed = false;
        // Seeds first, every round: they are the operator's trusted anchors, so a tarpit among the
        // discovered peers must never eat the budget before an anchor is tried. The discovered
        // peers rotate behind them, and the cursor RESUMES where a budget-cut round stopped (a
        // flat +1 let the same slow peers be first again and starve the tail forever).
        List<String> ordered = new ArrayList<>(n);
        List<String> others = new ArrayList<>(n);
        for (String p : peers) {
            (registry.isSeed(p) ? ordered : others).add(p);
        }
        int seedCount = ordered.size();
        int m = others.size();
        int start = m == 0 ? 0 : (int) Math.floorMod(syncRoundCursor, (long) m);
        for (int i = 0; i < m; i++) {
            ordered.add(others.get((start + i) % m));
        }
        boolean holding = seedCount > 0 && !service.initialSyncComplete();
        if (holding && seedCount > 1) {
            rankSeedsByProvenWork(ordered.subList(0, seedCount));
        }
        // Until the node has synced once, only the operator's seeds are sources: a peer that merely
        // announced itself (/add_peer, PEX) and answers promptly while the seeds are silent would
        // otherwise decide the node's first chain (review finding H2).
        int limit = holding ? seedCount : n;
        // Taken AFTER the ranking, which has a budget of its own: charged to this one, a slow
        // ranking left every seed untried and the round reading as "nobody answered".
        long deadline = System.currentTimeMillis() + roundBudgetMs;
        boolean reachedSeed = false;
        boolean everySeedTried = true;
        // A seed whose sync filled the round's header window has proven more chain than one round
        // adopts: the round is progress, not the exit from the hold.
        boolean catchingUp = false;
        syncRoundCursor++; // a completed round rotates by one; a cut round overrides below
        for (int i = 0; i < limit; i++) {
            if (System.currentTimeMillis() >= deadline) {
                log.debug("Sync round budget reached; deferring {} of {} peers to the next round", limit - i, limit);
                syncRoundCursor = syncRoundCursor - 1 + Math.max(0, i - seedCount);
                everySeedTried = i >= seedCount;
                break;
            }
            String peerUrl = ordered.get(i);
            HttpPeerSource source = source(peerUrl);
            String dialled = null;
            try {
                // The exchange pins its address first: the ban check and every penalty of this exchange
                // judge the pinned address, never a later resolution of the name (lot L23). An https name
                // re-resolves on the dial, so it pins nothing and its penalties book on the name (NET-19).
                dialled = source.pin();
                // Seeds are trusted anchors: they can never be penalized directly (PeerRegistry.penalize
                // exempts them), so a seed seen as banned can only be a COLLATERAL ban of its address —
                // which must not blind the node to its operator-configured anchor (testnet campaign S5).
                if (!registry.isSeed(peerUrl) && registry.isBanned(peerUrl, dialled)) {
                    peersSkippedBanned++;
                    continue;
                }
                peersTried++;
                long heightBefore = engine.height();
                ChainSynchronizer.Result result = synchronizer.syncFrom(source);
                if (result == ChainSynchronizer.Result.DEFERRED) {
                    // Our own exchange cap stopped it before the peer was reached: no information
                    // about the peer, so neither a confirmation, a success nor a reached seed, and a
                    // seed left untried makes the round a cut one for the first-sync hold.
                    log.debug("Sync from {} deferred: local exchange saturated", peerUrl);
                    everySeedTried &= !registry.isSeed(peerUrl);
                    continue;
                }
                // Any Result at all means the peer answered well-formed protocol data, so it is
                // a real Rhizome node and from here on it can earn ban score — including for the
                // PEER_INVALID case just below (a node that speaks the protocol and lies IS
                // misbehaving). Only the malformed-data path can still see an unconfirmed peer;
                // see penalize (audit B-3).
                registry.markConfirmed(peerUrl);
                registry.recordSuccess(peerUrl);
                // Only a configured seed that did not serve a wrong network, an invalid chain or
                // bodies it has pruned is a reference to have synced against: it alone lets the node
                // leave its first-sync hold, so a peer that merely announced itself cannot buy an
                // early opening.
                reachedSeed |= registry.isSeed(peerUrl)
                    && result != ChainSynchronizer.Result.PEER_INVALID
                    && result != ChainSynchronizer.Result.INCOMPATIBLE
                    && result != ChainSynchronizer.Result.PEER_PRUNED;
                switch (result) {
                    case EXTENDED, REORGED -> {
                        progressed = true;
                        service.onChainSynced();
                        log.info("Synced from {}: {} -> height {}", peerUrl, result, engine.height());
                        // A round adopts at most one header window: a seed taller than that leaves the
                        // node on an honest block with the rest of the chain still to come, exactly
                        // where maxReorgDepth + 1 pushed blocks would lock it out of it (review H2). Only a
                        // filled window says so: that many blocks the node verified, where a claimed height
                        // costs the seed nothing. A reorg's window starts at its fork, at most maxReorgDepth
                        // below where this sync started.
                        long fullWindow = synchronizer.maxHeaderWindow()
                            - (result == ChainSynchronizer.Result.REORGED ? engine.params().maxReorgDepth() : 0);
                        catchingUp |= holding && engine.height() - heightBefore >= fullWindow;
                    }
                    case PEER_INVALID -> penalize(peerUrl, dialled, PENALTY_INVALID, "served an invalid chain");
                    case REORG_TOO_DEEP -> {
                        // Deliberately NO ban score: a branch past the reorg horizon is not
                        // misbehaviour (the peer cannot help how deep its fork is), and scoring
                        // it locked forked camps into a mutual 1 h ban, renewed hourly — the
                        // permanent split the replay measured (see the constant comment). But it is
                        // a split this node cannot heal alone, so it must reach the operator: a
                        // warning per peer and per hour, the repeats at debug level.
                        if (horizonWarnings.allow(peerUrl, engine.nowMillis())) {
                            log.warn("Peer {} is past the reorg horizon (finality); nothing to adopt. Its branch "
                                + "forks too far below this node's tip to be followed (finality window: {} "
                                + "blocks), and the peer will not follow this node either: see RB-01 in "
                                + "docs/operations/runbooks.md (said once an hour per peer)",
                                ApiResponses.sanitizeForLog(peerUrl, 256), engine.params().maxReorgDepth());
                        } else {
                            log.debug("Peer {} is past the reorg horizon (finality); nothing to adopt",
                                peerUrl);
                        }
                    }
                    case INCOMPATIBLE -> penalize(peerUrl, dialled, PENALTY_INCOMPATIBLE, "wrong network / genesis");
                    case PEER_PRUNED ->
                        log.debug("Peer {} pruned the bodies we need; trying another source", peerUrl);
                    case NO_CHANGE, DEFERRED -> { /* healthy, nothing to do (DEFERRED is handled above) */ }
                }
            } catch (rhizome.core.blockchain.PeerUnavailableException e) {
                // Transport failures are not misbehaviour (no ban score), but they DO feed the same
                // per-peer failure counter PEX uses, so a tarpit that answers PEX yet stalls sync is
                // evicted after three consecutive failures instead of costing a round slot forever.
                // A seed accumulates the count but is never evicted (PeerRegistry.recordFailure).
                log.debug("Peer {} unavailable: {}", peerUrl, e.getMessage());
                if (registry.recordFailure(peerUrl)) {
                    log.debug("dropped unreachable peer {} after repeated sync failures", peerUrl);
                }
            } catch (PeerProtocolException e) {
                // Malformed protocol data (junk scalars, absurd snapshot chunk counts) is a
                // protocol violation like serving an invalid chain — penalize accordingly.
                // Caught as the PORT type: any transport adapter speaks this vocabulary.
                penalize(peerUrl, dialled, PENALTY_INVALID, "served malformed protocol data");
            } catch (Throwable e) {
                // Every Error is fatal-by-doctrine here: a HostFault is a LOCAL store/infra
                // failure surfaced from contract execution (see HostFault), and a JVM Error
                // (OutOfMemoryError, NoClassDefFoundError, ...) means this node is unhealthy
                // regardless of which peer happened to trigger it. Rethrow so the round aborts
                // and guarded() logs the full stack as an error — the scheduler boundary keeps
                // the sync loop alive. Only exceptions (bad peer data, per-peer handling bugs)
                // are isolated to the peer that caused them.
                if (e instanceof Error err) {
                    throw err;
                }
                log.warn("Sync from {} failed: {}", peerUrl, e.toString());
            }
        }
        publishRoundOutcome(heightAtRoundStart, n, peersTried, peersSkippedBanned, progressed);
        service.noteSyncRoundFinished(reachedSeed, everySeedTried, catchingUp);
    }

    private HttpPeerSource source(String peerUrl) {
        return new HttpPeerSource(peerUrl, blockPrivatePeers, exchange, peerTokenPolicy);
    }

    /**
     * Orders the seeds of the node's first round by the work their VALIDATED header windows carry,
     * heaviest first (the sort is stable, so equals keep their order). The first source followed
     * decides whether a fresh node can still reach the honest chain: one that claims astronomical
     * work but proves a short, cheap chain, followed first, leaves every honest chain forking past
     * the finality window from the node's own tip (review finding H2) — so the claim, which costs
     * the liar nothing, is never what ranks. Costs the header window of each seed
     * ({@link HeaderSynchronizer#provenBaseWork}), on the rounds that precede the first opening only,
     * under a time budget of its own split evenly over the seeds still to rank: a slow seed can
     * shorten the window it proves but never starve the ones behind it. Discovered peers stay behind
     * the seeds, unranked.
     */
    private void rankSeedsByProvenWork(List<String> seeds) {
        Map<String, BigInteger> proven = new HashMap<>();
        long deadline = System.currentTimeMillis() + roundBudgetMs;
        for (int i = 0; i < seeds.size(); i++) {
            String seed = seeds.get(i);
            long now = System.currentTimeMillis();
            // Past the ranking's own budget a seed ranks as proving nothing: still synced, last.
            if (now >= deadline) {
                proven.put(seed, BigInteger.ZERO);
                continue;
            }
            long seedDeadline = now + (deadline - now) / (seeds.size() - i);
            proven.put(seed, synchronizer.provenBaseWork(source(seed), () -> System.currentTimeMillis() < seedDeadline));
        }
        seeds.sort(Comparator.comparing(proven::get).reversed());
    }

    /**
     * The round's verdict, observable before the next one starts: a healthy-but-idle round is
     * indistinguishable from a wedged one by height alone (S5: 12 min, 9 healthy peers, zero log
     * lines). Publishes the counters so /stats surfaces the difference in seconds, and says it
     * out loud when a round is doing nothing by construction. Called on EVERY round, the
     * no-peer-at-all one included — that path used to return early and publish nothing.
     */
    private void publishRoundOutcome(long heightAtRoundStart, int peersKnown, int peersTried,
                                     int peersSkippedBanned, boolean progressed) {
        if (progressed || heightAtRoundStart != lastObservedHeight) {
            roundsWithoutProgress = 0;
        } else {
            roundsWithoutProgress++;
        }
        lastObservedHeight = heightAtRoundStart;
        // Eclipsed = this round had no usable sync source at all: either the registry is empty
        // (bans evict, so this is the common shape) or every peer in it was skipped as banned.
        boolean eclipsed = peersTried == 0 && (peersKnown == 0 || peersSkippedBanned == peersKnown);
        service.recordSyncRound(peersKnown, peersTried, peersSkippedBanned,
            roundsWithoutProgress, eclipsed);
        if (eclipsed) {
            if (!eclipsedReported) {
                log.warn("sync eclipsed: no usable sync source this round ({} known peer(s), {} skipped "
                    + "as banned), so nothing can catch up until a ban expires or a peer is discovered",
                    peersKnown, peersSkippedBanned);
                eclipsedReported = true;
            } else if (roundsWithoutProgress > 0 && roundsWithoutProgress % PROGRESS_WARN_ROUNDS == 0) {
                log.warn("sync still eclipsed after {} stalled round(s): {} known peer(s), {} skipped "
                    + "as banned; nothing can catch up", roundsWithoutProgress, peersKnown, peersSkippedBanned);
            }
        } else {
            eclipsedReported = false;
        }
        if (!eclipsed && roundsWithoutProgress > 0
                && roundsWithoutProgress % PROGRESS_WARN_ROUNDS == 0) {
            log.warn("no sync progress and no height advance for {} rounds (~{} s): {} peer(s) tried "
                + "this round, {} peer(s) skipped as banned",
                roundsWithoutProgress, roundsWithoutProgress * syncPeriodMs / 1000,
                peersTried, peersSkippedBanned);
        }
    }

    /**
     * Applies ban score for misbehaviour — but only to a peer that has proven it speaks the
     * protocol. {@code /add_peer} is unauthenticated on an open node, so an attacker could point
     * us at any public host: a plain web server answering 200 to everything raises
     * PeerProtocolException, which used to be worth an immediate ban of the VICTIM's resolved IP
     * (100 points = the threshold), renewable for as long as the attacker kept re-adding it — a
     * remote blocklisting primitive that would also refuse the victim's honest node later
     * (audit B-3). An unconfirmed host is treated as what it is, a wrong address: dropped from
     * the registry, which also arms the 5-minute host re-admission cooldown.
     */
    private void penalize(String peerUrl, String dialled, int points, String reason) {
        if (!registry.isConfirmed(peerUrl)) {
            registry.remove(peerUrl);
            log.debug("Dropped unconfirmed peer {} ({}) — not a protocol-speaking node, not banned",
                peerUrl, reason);
            return;
        }
        if (registry.penalize(peerUrl, points, dialled)) {
            log.warn("Banned peer {} ({})", peerUrl, reason);
        } else {
            log.debug("Penalized peer {} +{} ({})", peerUrl, points, reason);
        }
    }
}
