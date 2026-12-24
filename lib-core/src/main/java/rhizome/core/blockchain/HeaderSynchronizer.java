package rhizome.core.blockchain;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongFunction;

import rhizome.core.block.Block;
import rhizome.core.block.BlockHeader;
import rhizome.core.block.BlockImpl;
import rhizome.core.common.Constants;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.crypto.SHA256Hash;

/**
 * Headers-first synchroniser. It subsumes {@link ChainSynchronizer}: before any
 * local state is touched, it downloads and validates the peer's <em>headers</em>
 * over the contested range ({@link HeaderChain}) and requires their proven
 * cumulative work to strictly exceed our own branch. A peer that merely
 * <em>claims</em> huge work therefore costs us a bounded header download
 * (~150 B/block) instead of full blocks (up to 4 MiB each) — the anti-DoS gate,
 * far cheaper than before. Only once the headers prove the work do we download
 * bodies, each verified against its validated header before execution.
 *
 * <p>A peer that predates the {@code /headers} endpoint answers {@code null} from
 * {@link PeerSource#headers}; the synchroniser transparently falls back to the full-block
 * {@link ChainSynchronizer} for that peer (D7).
 */
public final class HeaderSynchronizer {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(HeaderSynchronizer.class);

    /** Max heights advanced in one round, so a hostile "I'm at height 10^9" peer costs a bounded download. */
    static final long MAX_HEADER_WINDOW = 20_000;

    /**
     * {@link #provenBaseWork} validates the peer's headers in chunks of this many finality windows
     * and checks its clock between chunks: a validation cannot be interrupted, so the chunk is the
     * granularity of the time budget, and the first chunk (2 x {@code maxReorgDepth} verifications
     * per seed, 240 on mainnet) is the least a ranking always reads.
     */
    static final int PROOF_CHUNK_DEPTHS = 2;

    private final ChainEngine engine;
    private final ChainSynchronizer fallback;
    /** Heights one round may advance: {@link #MAX_HEADER_WINDOW}, narrower only where a test must outgrow it. */
    private final long maxHeaderWindow;
    /**
     * A refused deep branch is flagged to the operator when its header-proven work above the fork
     * exceeds this multiple of ours. 2x because a plain longer branch is the ordinary, benign
     * outcome of a partition; a branch with twice the work we hold since the fork is what a
     * stranded minority looks like, and past it no amount of waiting heals the node by itself.
     */
    static final int DEEP_FORK_WORK_MARGIN = 2;

    /** At most one deep-fork assessment (a header download plus PoW validation) per this interval. */
    static final long DEEP_FORK_ASSESS_INTERVAL_MS = 60_000;

    private final java.util.concurrent.atomic.AtomicLong nextDeepForkAssessmentMillis =
        new java.util.concurrent.atomic.AtomicLong();

    /** Retarget memo for the stateless header-chain gate — see {@link DifficultyMemo}, shared with
     *  ChainSynchronizer (self-invalidating by boundary-header hash, guarded by its own monitor). */
    private final DifficultyMemo difficultyMemo = new DifficultyMemo();

    /**
     * Headers validated between two progress reports, and the smallest window that reports at all.
     * Pufferfish2 verifies a header in ~18 ms on one core, so a 16 000-header catch-up spent ~7 min
     * in one silent validation: height frozen, no log line, one core busy, and the node looked
     * wedged (staging devbox, 2026-12-08).
     */
    static final int PROGRESS_CHUNK = 1000;

    /** At most one progress log line per this interval; every report still reaches the listener. */
    private static final long PROGRESS_LOG_INTERVAL_NANOS = 10_000_000_000L;

    /**
     * Where a long round stands, for the operator: {@code phase} is {@code headers} while the peer's
     * header window is validated and {@code bodies} while its blocks are applied, {@code done} of
     * {@code total} heights above the fork, toward {@code targetHeight}.
     */
    public record Progress(String phase, long done, long total, long targetHeight) {}

    private final int progressChunk;
    /** Receives each report of a long round, then {@code null} when the round with that peer ends. */
    private volatile Consumer<Progress> progressListener = p -> { };
    /** Sync thread only: a race costs at most one extra log line. */
    private long lastProgressLogNanos;
    private boolean reported;

    public HeaderSynchronizer(ChainEngine engine) {
        this(engine, MAX_HEADER_WINDOW);
    }

    /**
     * As above with the per-round window given, so a test can build a chain taller than the window
     * without mining {@link #MAX_HEADER_WINDOW} blocks. The full-block fallback keeps its own cap.
     */
    public HeaderSynchronizer(ChainEngine engine, long maxHeaderWindow) {
        this(engine, maxHeaderWindow, PROGRESS_CHUNK);
    }

    /** As above with the progress slice given, so a test sees a long round without mining 1000 blocks. */
    public HeaderSynchronizer(ChainEngine engine, long maxHeaderWindow, int progressChunk) {
        if (maxHeaderWindow < 1) {
            throw new IllegalArgumentException("maxHeaderWindow must be positive: " + maxHeaderWindow);
        }
        if (progressChunk < 1) {
            throw new IllegalArgumentException("progressChunk must be positive: " + progressChunk);
        }
        this.engine = engine;
        this.maxHeaderWindow = maxHeaderWindow;
        this.progressChunk = progressChunk;
        this.fallback = new ChainSynchronizer(engine);
    }

    /** Sets who hears a long round's progress (the node's /stats); replaces any earlier listener. */
    public void onProgress(Consumer<Progress> listener) {
        this.progressListener = listener;
    }

    /** Heights one round may advance at most: a round that advanced this far may have more to come. */
    public long maxHeaderWindow() {
        return maxHeaderWindow;
    }

    public ChainSynchronizer.Result syncFrom(PeerSource peer) {
        try {
            return syncFromOrThrow(peer);
        } catch (LocalSaturationException e) {
            // A LOCAL bound (transport backpressure) stopped the exchange before it reached the
            // peer — not misbehaviour: no ban score, no PEER_INVALID. Retried next round.
            log.debug("sync deferred: local exchange saturated; will retry next round");
            return ChainSynchronizer.Result.DEFERRED;
        } finally {
            if (reported) {
                reported = false;
                progressListener.accept(null);
            }
        }
    }

    /**
     * The cumulative work {@code peer} PROVES, without touching local state: the work of our
     * own chain up to the common ancestor plus the work its header window above the ancestor
     * validates to ({@link HeaderChain}: PoW, continuity and retargeted difficulty all checked).
     * Never the peer's self-reported {@code total_work}, which costs a lie nothing — this is what
     * ranks sync sources when the first one followed decides whether the node can still reach the
     * honest chain (review finding H2). Peers' figures compare with each other because each is a
     * whole-chain total, whatever the ancestor.
     *
     * <p>The window is the one a sync would read, up to the round's header window above the
     * ancestor ({@link #MAX_HEADER_WINDOW} by default), validated in chunks of {@link #PROOF_CHUNK_DEPTHS} finality windows (each chunk
     * vouching for the next as trusted history) for as long as {@code hasTime} holds; the first chunk
     * is always read. What the loop stops short of — for want of time, or because the transport
     * failed ({@link PeerUnavailableException}, {@link LocalSaturationException}) — is simply not
     * counted, so the figure is a lower bound on the work the peer's chain carries, and a junk chain
     * ranks level with an honest one only if it is as long as the prefix that was proven: the
     * budget, not a fixed cap, sets how long the attacker must mine.
     *
     * <p>{@link BigInteger#ZERO} for a peer that proves nothing usable — no {@code /headers}, a
     * foreign genesis, a fork past {@code maxReorgDepth}, an invalid window, or unreachable while
     * the common ancestor is located — which ranks it last without condemning it: the real sync
     * decides what to do with it.
     */
    public BigInteger provenBaseWork(PeerSource peer, BooleanSupplier hasTime) {
        try {
            Long forkLong = findCommonAncestor(peer);
            if (forkLong == null || forkLong < GenesisBlock.GENESIS_ID
                    || engine.height() - forkLong > engine.params().maxReorgDepth()) {
                return BigInteger.ZERO;
            }
            long fork = forkLong;
            BigInteger work = engine.totalWork().subtract(ReorgSupport.localWorkAboveFork(engine, fork));
            long windowEnd = Math.min(peer.height(), fork + maxHeaderWindow);
            long chunk = PROOF_CHUNK_DEPTHS * (long) engine.params().maxReorgDepth();
            List<BlockHeader> proven = new ArrayList<>();
            while (fork + proven.size() < windowEnd && (proven.isEmpty() || hasTime.getAsBoolean())) {
                long done = fork + proven.size();
                List<BlockHeader> branch;
                try {
                    branch = fetchHeaders(peer, done + 1, Math.min(windowEnd, done + chunk));
                } catch (PeerUnavailableException | LocalSaturationException e) {
                    // Transport trouble is not an invalid window: the proof stops where it stands.
                    log.debug("proof of {}'s work cut short at height {}: {}", peer.describe(), done, e.toString());
                    break;
                }
                if (branch == null) {
                    return BigInteger.ZERO;
                }
                HeaderChain.Result validated = difficultyMemo.validate(engine.params(),
                    h -> h <= fork ? engine.headerAt(h) : proven.get((int) (h - fork - 1)),
                    done, branch, engine.nowMillis());
                if (!validated.valid()) {
                    return BigInteger.ZERO;
                }
                proven.addAll(branch);
                work = work.add(validated.work());
            }
            return work;
        } catch (RuntimeException e) {
            log.debug("could not prove {}'s work: {}", peer.describe(), e.toString());
            return BigInteger.ZERO;
        }
    }

    private ChainSynchronizer.Result syncFromOrThrow(PeerSource peer) {
        // Prefilter: a peer that does not even claim our work cannot win the fork choice, whatever its
        // headers say. The claim costs a lie nothing, so it only ever turns a peer away; what adopts a
        // branch is the work its headers prove. A node that still counts uncles claims more than its own
        // work, never less, so it is not skipped by mistake. STRICTLY less: a peer at exactly our work
        // may still win on the digest of its tip.
        BigInteger peerTotal = peer.totalWork();
        if (peerTotal.compareTo(engine.totalWork()) < 0) {
            return ChainSynchronizer.Result.NO_CHANGE;
        }
        try {
            // peerTotal is read ONCE per round and carried down to the deep-fork assessment: no extra
            // round-trip, and no second answer that could contradict the first.
            ChainSynchronizer.Result result = headersFirstSync(peer, peerTotal);
            if (result == null) {
                // Older peer without /headers: fall back to the full-block path.
                return fallback.syncFrom(peer);
            }
            return result;
        } catch (LocalSaturationException e) {
            throw e; // local backpressure, not a peer fault: syncFrom maps it to DEFERRED
        }
    }

    /**
     * The headers-first pass, or {@code null} when the first header probe answered null — the
     * peer predates {@code /headers} — and the caller must fall back to full-block sync.
     */
    private ChainSynchronizer.Result headersFirstSync(PeerSource peer, BigInteger peerTotal) {
        long localHeightAtProbe = engine.height();
        Long forkLong;
        try {
            forkLong = findCommonAncestor(peer); // first call touches peer.headers → may fall back
        } catch (LocalSaturationException e) {
            throw e; // local backpressure, not a peer fault: syncFrom maps it to DEFERRED
        } catch (PeerUnavailableException e) {
            // Transport failure while probing (e.g. the peer answered 503 because it is itself
            // mid-reorg and has nothing coherent to serve): NOT invalid — the peer gave us no
            // data to judge. Re-throw so the sync round logs it at DEBUG and retries next
            // round, never a ban (testnet campaign S5: a transiently-truncated chain used to
            // read as PEER_INVALID and eclipse an honest peer).
            throw e;
        } catch (RuntimeException e) {
            // A peer that throws or returns an empty/garbage response while we probe for the common
            // ancestor is invalid, exactly like the fetch phases below — it must not propagate out of
            // the sync pass (audit V6c).
            return ChainSynchronizer.Result.PEER_INVALID;
        }
        if (forkLong == null) {
            return null; // peer lacks /headers: syncFrom falls back to full blocks
        }
        long forkHeight = forkLong;
        if (forkHeight < GenesisBlock.GENESIS_ID) {
            return ChainSynchronizer.Result.INCOMPATIBLE; // genesis mismatch: different network
        }
        long depth = engine.height() - forkHeight;
        if (depth > engine.params().maxReorgDepth()) {
            // Refused by rule — but never silently: a node stranded on a minority branch must tell
            // its operator (finality-window capture). The verdict stays REORG_TOO_DEEP: no ban.
            assessDeepFork(peer, forkHeight, peerTotal);
            return ChainSynchronizer.Result.REORG_TOO_DEEP;
        }
        if (!engine.canPop(depth)) {
            // Inside the finality window, yet the undo data of the blocks the reorg would pop is gone
            // (the tip shrank below an earlier retention floor): refused here, before any header or body
            // is fetched, rather than after popping down to the floor. Not a deep fork with more work —
            // nothing to assess — and still no ban.
            return ChainSynchronizer.Result.REORG_TOO_DEEP;
        }

        long windowEnd = Math.min(peer.height(), forkHeight + maxHeaderWindow);
        if (windowEnd <= forkHeight) {
            return ChainSynchronizer.Result.NO_CHANGE;
        }

        // --- Header gate: no local mutation until the peer has PROVEN more work in valid headers ---
        List<BlockHeader> branch = fetchHeaders(peer, forkHeight + 1, windowEnd);
        if (branch == null) {
            return ChainSynchronizer.Result.PEER_INVALID;
        }
        if (ReorgSupport.forkPointIsFalse(engine, forkHeight, localHeightAtProbe, branch)) {
            throw ReorgSupport.falseForkPoint(peer, forkHeight); // nothing popped, no PoW checked
        }
        HeaderChain.Result validated = validateReporting(peer, forkHeight, branch);
        if (!validated.valid()) {
            return ChainSynchronizer.Result.PEER_INVALID;
        }
        if (!ReorgSupport.headersWin(engine, forkHeight, validated.work(), branch.get(branch.size() - 1))) {
            // A structurally valid branch (PoW, continuity and difficulty all held) that loses the fork
            // race: NOT a protocol violation, whatever total the peer claimed. PEER_INVALID here banned
            // honest peers on the first strike and entrenched a split; NO_CHANGE keeps the peer (audit
            // 5th-pass). An equal-work branch lands here or below by the digest of its tip, the same
            // verdict on both sides, so two mining camps of equal rate meet in one round (campaign S7).
            return ChainSynchronizer.Result.NO_CHANGE;
        }

        // The headers prove the peer wins, but if it has pruned the bodies we need there
        // is nothing to download here — leave it for an archive peer rather than banning it.
        if (forkHeight + 1 < peer.prunedBelow()) {
            return ChainSynchronizer.Result.PEER_PRUNED;
        }

        // --- Bodies: fetch, verify each against its validated header, apply ---
        if (forkHeight == engine.height()) {
            ExecutionStatus[] rejected = new ExecutionStatus[1];
            if (applyBodies(peer, forkHeight, branch, rejected)) {
                return ChainSynchronizer.Result.EXTENDED;
            }
            // Gossip or the local producer landing this height first is a race, not misbehaviour: the
            // bodies arrived contiguous from the fork, so INVALID_BLOCK_ID means our height moved.
            return ChainSynchronizer.isApplyRace(rejected[0])
                ? ChainSynchronizer.Result.NO_CHANGE : ChainSynchronizer.Result.PEER_INVALID;
        }
        return reorg(peer, forkHeight, branch);
    }

    /**
     * Validates a REORG_TOO_DEEP peer's headers (the same bounded window as a normal sync) and,
     * when they prove more than {@link #DEEP_FORK_WORK_MARGIN}x our work above the fork, marks the
     * node degraded with an operator-readable reason (surfaced on /stats) and logs at ERROR.
     * Never reorgs and never penalises the peer. Cheap gates first: skipped when already degraded,
     * skipped unless the peer's self-reported total could even beat our work, then
     * rate-limited — and only a request the limiter admits walks our own chain above the fork to
     * learn whether that total could permit the margin.
     * A failed download or invalid headers is silent here: the caller's verdict is unchanged.
     */
    private void assessDeepFork(PeerSource peer, long forkHeight, BigInteger peerTotal) {
        if (engine.degradedState() != null) {
            return;
        }
        // The bar below is never under our own work, so a peer that cannot even claim that much is
        // turned away before it spends the interval or earns a walk of our own chain.
        if (peerTotal.compareTo(engine.totalWork()) <= 0) {
            return;
        }
        long now = engine.nowMillis();
        long next = nextDeepForkAssessmentMillis.get();
        if (now < next || !nextDeepForkAssessmentMillis.compareAndSet(next, now + DEEP_FORK_ASSESS_INTERVAL_MS)) {
            return;
        }
        // Charged to the interval above, not free: the fork may sit as deep as the chain is long, and
        // localWorkAboveFork reads one header per height above it.
        BigInteger localAbove = ReorgSupport.localWorkAboveFork(engine, forkHeight);
        // peerTotal >= shared + peerAbove, so peerAbove > margin * localAbove implies this bound.
        BigInteger bar = engine.totalWork().add(localAbove.multiply(BigInteger.valueOf(DEEP_FORK_WORK_MARGIN - 1)));
        if (peerTotal.compareTo(bar) <= 0) {
            return;
        }
        try {
            long windowEnd = Math.min(peer.height(), forkHeight + maxHeaderWindow);
            if (windowEnd <= forkHeight) {
                return;
            }
            List<BlockHeader> branch = fetchHeaders(peer, forkHeight + 1, windowEnd);
            if (branch == null) {
                return;
            }
            HeaderChain.Result validated = difficultyMemo.validate(
                engine.params(), engine::headerAt, forkHeight, branch, engine.nowMillis());
            if (!validated.valid()
                || validated.work().compareTo(localAbove.multiply(BigInteger.valueOf(DEEP_FORK_WORK_MARGIN))) <= 0) {
                return;
            }
            String ratio = new java.math.BigDecimal(validated.work())
                .divide(new java.math.BigDecimal(localAbove), 2, java.math.RoundingMode.HALF_UP).toPlainString();
            String reason = "deep fork with more work: " + peer.describe() + ", fork height " + forkHeight
                + ", work ratio " + ratio + "x";
            // restartRequired: only the operator heals this (resync / wipe) — a later benign restore
            // must not clear it silently.
            engine.markDegraded(reason, true);
            log.error("{} — refusing to reorg past maxReorgDepth {}; this node is likely stranded on a "
                + "minority branch and needs operator attention", reason, engine.params().maxReorgDepth());
        } catch (LocalSaturationException | PeerUnavailableException e) {
            // transport trouble: retried next interval, nothing to flag
        } catch (RuntimeException e) {
            log.debug("deep-fork assessment of {} failed: {}", peer.describe(), e.toString());
        }
    }

    /**
     * Highest height at which our header and the peer's agree — the shared block-locator search
     * (exponential probes to bracket the fork, then a binary search inside, O(log height) peer
     * round-trips instead of one per block — audit M2), with the peer's hash read through the
     * headers transport, ~150 B per probe. The full-block fallback runs the same locator over
     * peer.blockHash — see {@link AncestorLocator}. A slow/hostile peer can no longer tie up the
     * sync thread for height×timeout by never matching.
     */
    private Long findCommonAncestor(PeerSource peer) {
        return AncestorLocator.findCommonAncestor(engine.height(), peer.height(),
            h -> engine.headerAt(h).hash(), h -> peerHeaderHash(peer, h));
    }

    /** The peer's header hash at {@code h}, or {@code null} — the peer predates {@code /headers}
     *  — which aborts the locator so the caller falls back to full-block sync. */
    private static rhizome.crypto.SHA256Hash peerHeaderHash(PeerSource peer, long h) {
        List<BlockHeader> one = peer.headers(h, h);
        if (one == null) {
            return null;
        }
        if (one.isEmpty()) {
            throw new IllegalStateException("peer returned no header at " + h);
        }
        return one.get(0).hash();
    }

    /** Fetches headers [from..to] in bounded batches; null on any transport/decode failure. */
    private List<BlockHeader> fetchHeaders(PeerSource peer, long from, long to) {
        List<BlockHeader> out = new ArrayList<>();
        try {
            for (long start = from; start <= to; start += Constants.BLOCK_HEADERS_PER_FETCH) {
                long end = Math.min(to, start + Constants.BLOCK_HEADERS_PER_FETCH - 1);
                List<BlockHeader> batch = peer.headers(start, end);
                if (batch == null) {
                    // The probes above answered, so this peer serves /headers — a null RANGE
                    // fetch is an inconsistent response, junk rather than "unsupported".
                    return null;
                }
                out.addAll(batch);
            }
        } catch (LocalSaturationException e) {
            throw e; // local backpressure, not a peer fault: null would read as PEER_INVALID
        } catch (PeerUnavailableException e) {
            throw e; // transport failure: retried next round, never PEER_INVALID (see headersFirstSync)
        } catch (RuntimeException e) {
            return null;
        }
        return out;
    }

    /**
     * {@link DifficultyMemo#validate} over {@code branch} in slices of {@link #progressChunk}
     * headers, each validated slice standing as trusted history for the next (the {@link
     * #provenBaseWork} pattern), with a progress report between slices. Same checks in the same
     * order against one clock reading, same total work, the first rejection unchanged. An empty
     * branch is refused here as {@link HeaderChain#validate} refuses it: no slice would run, and "no
     * header rejected" is not a proven branch (REORG-23).
     */
    private HeaderChain.Result validateReporting(PeerSource peer, long forkHeight, List<BlockHeader> branch) {
        if (branch.isEmpty()) {
            return HeaderChain.Result.reject(HeaderChain.Rejection.DISCONTINUOUS_ID, forkHeight + 1);
        }
        long now = engine.nowMillis();
        long target = forkHeight + branch.size();
        LongFunction<BlockHeader> trusted =
            h -> h <= forkHeight ? engine.headerAt(h) : branch.get((int) (h - forkHeight - 1));
        BigInteger work = BigInteger.ZERO;
        for (int from = 0; from < branch.size(); from += progressChunk) {
            report(peer, "headers", from, branch.size(), target);
            int to = Math.min(branch.size(), from + progressChunk);
            HeaderChain.Result slice = difficultyMemo.validate(
                engine.params(), trusted, forkHeight + from, branch.subList(from, to), now);
            if (!slice.valid()) {
                return slice;
            }
            work = work.add(slice.work());
        }
        report(peer, "headers", branch.size(), branch.size(), target);
        return HeaderChain.Result.ok(work);
    }

    /**
     * Hands a long round's position to the listener and logs it, the first and last report of a
     * phase always and the others at most every {@link #PROGRESS_LOG_INTERVAL_NANOS}. A window
     * shorter than {@link #progressChunk} reports nothing: it is over before anyone could read it.
     */
    private void report(PeerSource peer, String phase, long done, long total, long targetHeight) {
        if (total < progressChunk) {
            return;
        }
        reported = true;
        progressListener.accept(new Progress(phase, done, total, targetHeight));
        long now = System.nanoTime();
        if (done == 0 || done == total || now - lastProgressLogNanos >= PROGRESS_LOG_INTERVAL_NANOS) {
            lastProgressLogNanos = now;
            log.info("Sync from {}: {} {}/{}, target height {}", peer.describe(), phase, done, total, targetHeight);
        }
    }

    private boolean applyBodies(PeerSource peer, long forkHeight, List<BlockHeader> branch,
                                ExecutionStatus[] rejected) {
        long target = forkHeight + branch.size();
        report(peer, "bodies", 0, branch.size(), target);
        return BodyPipeline.run("rhizome-body-fetch", peer, forkHeight + 1, forkHeight + branch.size(),
            BodyPipeline.FETCH_TIMEOUT,
            (start, end, blocks) -> windowIsTheProvenBranch(forkHeight, branch, start, end, blocks),
            cause -> {
                if (cause instanceof LocalSaturationException saturated) {
                    throw saturated; // local backpressure, not a peer fault (see fetchHeaders)
                }
                if (cause instanceof PeerUnavailableException unavailable) {
                    // Transport failure mid-body (the peer 503'd because it is itself reorging):
                    // not invalid, retried next round — never a ban.
                    throw unavailable;
                }
                // Anything else is a transport/decode failure fetching this window: abort the
                // sync with a false verdict rather than propagate (was a bare RuntimeException).
            },
            blocks -> {
                for (Block block : blocks) {
                    // The header for this block was PoW-verified by HeaderChain.validate and the body
                    // was bound to it as its window arrived (windowIsTheProvenBranch), so the body's
                    // work is already proven — apply it without re-running the memory-hard PoW hash
                    // (audit P4). Every other check runs.
                    // On INVALID_UNCLES the missing orphan bodies are fetched from the peer and the
                    // apply retried once (audit: uncle-sync blocker); applyBodies holds no lock, so
                    // the fetch is legal network I/O here.
                    ExecutionStatus applyStatus =
                        ChainSynchronizer.applyWithUncleFetch(engine, peer, block, engine::addValidatedBody);
                    if (applyStatus != ExecutionStatus.SUCCESS) {
                        log.warn("body apply rejected at height {}: {}", block.id(), applyStatus);
                        rejected[0] = applyStatus;
                        return false;
                    }
                }
                if (!blocks.isEmpty()) {
                    report(peer, "bodies", blocks.get(blocks.size() - 1).id() - forkHeight, branch.size(), target);
                }
                return true;
            });
    }

    /**
     * Whether a body window that has just arrived is exactly the validated branch over
     * {@code [start..end]}: complete (an empty or short window is the peer withholding what its own
     * headers promised, a failure and not a smaller success, thrown as a transport fault because an
     * honest peer whose chain shrank serves the same), in height order, and every body bound
     * to its header by hash and by nonce, and its transactions to the header's Merkle root. The hash
     * does not commit the nonce, and addValidatedBody skips PoW: a body carrying a forged nonce under
     * a proven header would be persisted. Nor does the hash commit the transactions, only their root
     * and count: a swapped list under an intact header would pass until its block executed. Checked
     * before any block of the window is executed and before the next window is requested, so a
     * peer cannot make the node run, or fetch and hold, blocks whose work is not the proven
     * branch's. The bodies then reach the apply contiguous from {@code forkHeight + 1}, so an
     * INVALID_BLOCK_ID there can only mean our own height moved under the apply — the one
     * rejection {@link ChainSynchronizer#isApplyRace} may read as a race.
     */
    private static boolean windowIsTheProvenBranch(long forkHeight, List<BlockHeader> branch,
                                                   long start, long end, List<Block> blocks) {
        if (blocks.size() < end - start + 1) {
            // What an honest peer whose chain shrank since its headers were read serves (its /sync stops
            // at its tip), and no more than a cut connection buys a liar: a transport fault, not a strike.
            throw new PeerUnavailableException("peer served " + blocks.size() + " of blocks " + start + ".."
                + end + " its headers proved", null);
        }
        if (blocks.size() != end - start + 1) {
            return false;
        }
        for (int i = 0; i < blocks.size(); i++) {
            Block block = blocks.get(i);
            BlockHeader header = branch.get((int) (start + i - forkHeight - 1));
            if (block.id() != start + i
                || !block.hash().equals(header.hash())
                || !block.nonce().equals(header.nonce())
                || !ChainEngine.computeMerkleRoot(block).equals(block.merkleRoot())) {
                return false; // body does not match its validated header
            }
        }
        return true;
    }

    private ChainSynchronizer.Result reorg(PeerSource peer, long forkHeight, List<BlockHeader> branch) {
        // Unlike ChainSynchronizer's small bounded reorg, the header path applies up to
        // MAX_HEADER_WINDOW bodies with interleaved network I/O (applyBodies pipelines fetch+apply), so
        // the whole sequence cannot run under the engine lock — that would stall every lock-guarded API
        // read and the producer for the entire multi-thousand-block download. Instead the two MUTATION
        // phases each run atomically under withConsistentView, with the I/O apply between them holding no
        // lock. The block producer (own thread) and /submit (event loop) both add at engine.height()+1 —
        // where we pop to — so an interleave during the forward apply just fails an addValidatedBody and
        // drops us to the restore path; making capture+pop and restore/adopt each atomic means restore
        // re-adds the local branch with no interleave and so can never throw "full resync required" and
        // silently truncate the chain (audit: reorg atomicity). A forward-apply race is thus self-healing:
        // the reorg aborts, the original tip is restored intact, and the next round retries.
        //
        // Reorg window (audit: non-atomic reorg window): phase 2 applies bodies OUTSIDE the lock
        // while the chain sits truncated at forkHeight. The engine guard (beginReorgWindow) makes
        // new-tip addBlock from gossip//submit and local production fail fast (IS_SYNCING) for the
        // whole window instead of accepting a block at forkHeight+1 that restore() would destroy —
        // honest PoW is never sacrificed to an aborted reorg. The window is opened UNDER the engine
        // lock, atomically with phase 1's capture+pop below: between "window opens" and "chain
        // truncated" no new-tip block can land (previously the CAS ran outside the lock, so a block
        // accepted in that gap had to be rescued by the restore — the very race the guard exists to
        // prevent). It is closed in finally AFTER the restore/adopt view completes, and never held
        // across the header download, which already completed above (only the body apply streams,
        // by design).
        ReorgSupport.LocalBranch[] captured = new ReorgSupport.LocalBranch[1];
        boolean[] opened = new boolean[1];
        ChainSynchronizer.Result early;
        try {
            early = engine.withConsistentView(() -> {
                // The maxReorgDepth check is RE-DONE here, inside the same atomic view as the pop:
                // the earlier check ran outside the lock, and a concurrent local extension (the block
                // producer or /submit adding k blocks between the two) would otherwise make the actual
                // reorg k blocks deeper than the finality window we validated (audit review: finality
                // TOCTOU). The availability of the undo data it pops rides on the same check
                // (ReorgSupport.tooDeep).
                if (ReorgSupport.tooDeep(engine, forkHeight)) {
                    return ChainSynchronizer.Result.REORG_TOO_DEEP; // window never opened
                }
                // Nothing is popped for a branch a degraded engine would refuse block by block; the
                // window never opens either (ChainSynchronizer.reorg says why, REORG-10).
                if (engine.isDegraded()) {
                    return ChainSynchronizer.Result.NO_CHANGE;
                }
                if (!engine.beginReorgWindow()) {
                    return ChainSynchronizer.Result.NO_CHANGE; // a window is already open (defensive)
                }
                opened[0] = true;
                // The capture-and-pop shared with the full-block path — one sequence, one order:
                // the captured work and tip are what the final vote compares against, and
                // it must be the state as it was atomically with the pop, not a raced tip.
                captured[0] = ReorgSupport.captureAndPop(engine, forkHeight);
                return null; // phase 1 complete, window open — phases 2/3 run outside this view
            });
        } catch (RuntimeException | Error phase1Failure) {
            // A pop that throws mid-phase-1 must not leave the just-opened window armed forever
            // (every new-tip addBlock would fail fast IS_SYNCING from then on). Close it before
            // propagating; the partially popped chain is the same state a failed reorg's restore
            // recovers from.
            if (opened[0]) {
                engine.endReorgWindow();
            }
            throw phase1Failure;
        }
        if (early != null) {
            return early;
        }
        try {
            return applyAndAdopt(peer, forkHeight, branch, captured[0]);
        } finally {
            engine.endReorgWindow();
        }
    }

    private ChainSynchronizer.Result applyAndAdopt(PeerSource peer, long forkHeight,
                                                   List<BlockHeader> branch,
                                                   ReorgSupport.LocalBranch local) {
        // Phase 2 — fetch and apply the peer bodies. Network I/O, so deliberately OUTSIDE the lock.
        boolean applied;
        try {
            applied = applyBodies(peer, forkHeight, branch, new ExecutionStatus[1]);
        } catch (RuntimeException | Error abandoned) {
            // applyBodies RE-THROWS the failures that are not the peer's protocol fault — local
            // transport saturation, and (since the reorg-window 503) a peer that goes mid-reorg
            // while we stream its bodies. Those escape phase 2 with the chain already popped to
            // the fork and the local branch held only in this frame: without the restore below
            // the node would keep a PARTIAL peer branch that never faced the phase-3 vote,
            // and would silently drop its own branch — locally mined blocks no peer holds
            // included — with no degraded marker to show for it. Put the chain back exactly as
            // phase 1 found it, then let the failure propagate (retried next round, never a ban).
            try {
                engine.withConsistentView(() -> {
                    ReorgSupport.restore(engine, forkHeight, local);
                    return null;
                });
            } catch (RuntimeException | Error restoreFailure) {
                // restore() already marked the engine degraded and logged; keep the original
                // cause as the thrown one so the round still reads "unavailable, retry".
                Failures.attach(abandoned, restoreFailure);
            }
            throw abandoned;
        }

        // Phase 3 — adopt or restore, atomically so restore cannot race a producer/submit add.
        return engine.withConsistentView(() -> {
            if (!applied) {
                ReorgSupport.restore(engine, forkHeight, local);
                return ChainSynchronizer.Result.PEER_INVALID;
            }
            // The fork choice once more, now that the bodies applied, against the branch as it was popped:
            // our own could have grown between the gate and phase 1. The same function on the same kind
            // of facts, so a branch the gate let in is only refused here when ours changed since.
            if (!ReorgSupport.wins(engine.params(), engine.totalWork(), engine.tipHeader(),
                    local.totalWork(), local.tip())) {
                ReorgSupport.restore(engine, forkHeight, local);
                return ChainSynchronizer.Result.NO_CHANGE;
            }
            // The branch we replaced is valid work that lost the fork race; keep its blocks as
            // orphans so a later block can cite them as uncles and pay their miners.
            for (Block block : local.blocks()) {
                engine.registerOrphan(block);
            }
            return ChainSynchronizer.Result.REORGED;
        });
    }
}
