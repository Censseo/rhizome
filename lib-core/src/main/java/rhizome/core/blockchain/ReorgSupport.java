package rhizome.core.blockchain;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import rhizome.core.block.Block;
import rhizome.core.block.BlockHeader;
import rhizome.core.block.UncleRef;
import rhizome.core.blockchain.ChainEngine.RestoreProof;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.crypto.SHA256Hash;

/**
 * The local-side mechanics of a reorg, shared by both synchronizers.
 *
 * <p>Both paths run the same sequence against the local chain: capture the branch above the
 * fork together with the GHOST total and the tip — the three facts the later fork-choice
 * comparison and a failed reorg's restore need — then pop to the fork; apply the peer branch;
 * and either adopt it or restore the captured branch exactly. The copies drifted on exactly
 * the detail that matters: the header path once captured its tip outside the view that
 * popped, so a raced producer block made the GHOST tiebreak compare against a tip that no
 * longer existed. One capture-and-pop, one restore, one local-work fold — and one tie-break
 * ({@link #tipWinsTie}), which both gates and both GHOST votes of both synchronizers call.
 *
 * <p>All calls run inside the caller's {@code withConsistentView}, so capture and pop are
 * atomic with each other and restore cannot race a producer/submit add.
 */
final class ReorgSupport {

    private ReorgSupport() {
    }

    /**
     * The local chain state a reorg must be able to put back: captured before anything is popped.
     * {@code proof} is what {@link ChainEngine#restoreBlock} needs of these blocks and cannot read
     * back once they are popped — owned by the capture, so the peer blocks a window applies and
     * pops again cannot evict it (lot L49).
     */
    record LocalBranch(BigInteger totalWork, BlockHeader tip, List<Block> blocks, RestoreProof proof) {}

    /**
     * Whether a reorg to {@code forkHeight} must be refused as {@code REORG_TOO_DEEP}: the local
     * branch above it is deeper than the finality window, or its pops could not all be done because
     * the undo data of the lowest of them is gone ({@link ChainEngine#canPop}) — a tip that has
     * shrunk below an earlier retention floor is within {@code maxReorgDepth} of a fork it still
     * cannot reach. Asked before the first pop: a pop loop that met the floor half way would leave
     * the node truncated there with the captured local branch lost. Not atomic by itself; the
     * callers that pop re-ask it inside the same consistent view as the pop.
     */
    static boolean tooDeep(ChainEngine engine, long forkHeight) {
        long depth = engine.height() - forkHeight;
        return depth > engine.params().maxReorgDepth() || !engine.canPop(depth);
    }

    /**
     * Captures the local branch above {@code forkHeight} — uncle-inclusive total, tip, the blocks
     * themselves, and the restore proof (their proven nonces and the bodies of the uncles they cite)
     * — then pops to the fork. The capture must precede the pop: once the blocks are gone, the total
     * and tip they carried cannot be re-read, the store has dropped their uncle bodies, and a failed
     * reorg must restore all of it exactly.
     *
     * <p>Memory is bounded: callers refuse a branch deeper than {@code maxReorgDepth} before they
     * capture ({@link #tooDeep}, inside the same consistent view), so the proof holds at most
     * {@code maxReorgDepth} nonces and {@code maxReorgDepth x maxUnclesPerBlock} uncle bodies, each
     * under {@code maxUncleBodyBytes}, and only for the length of the reorg attempt.
     */
    static LocalBranch captureAndPop(ChainEngine engine, long forkHeight) {
        // Uncle-inclusive chain weight before we touch anything — the authoritative GHOST metric (§3.7).
        BigInteger total = engine.totalWork();
        // The tip is captured alongside the total: the GHOST vote breaks an exact-total tie by
        // comparing tips (see tipWinsTie), and it must compare the state as it was atomically
        // with the pop, not a tip that the producer raced past.
        BlockHeader tip = engine.tipHeader();
        List<Block> branch = new ArrayList<>();
        Map<SHA256Hash, SHA256Hash> provenNonces = new HashMap<>();
        Map<SHA256Hash, Block> uncleBodies = new HashMap<>();
        for (long h = forkHeight + 1; h <= engine.height(); h++) {
            Block block = engine.blockAt(h);
            branch.add(block);
            provenNonces.put(block.hash(), block.nonce());
            for (UncleRef ref : block.uncles()) {
                Block body = engine.orphanBlock(ref.hash()); // pool or store: the pop drops the store's
                if (body != null) {
                    uncleBodies.put(ref.hash(), body);
                }
            }
        }
        while (engine.height() > forkHeight) {
            engine.popBlock();
        }
        return new LocalBranch(total, tip, branch, new RestoreProof(provenNonces, uncleBodies));
    }

    /**
     * Puts the captured local branch back after a rejected reorg: pop whatever the failed apply
     * left, then re-add each captured block with {@code restoreBlock} and the branch's own proof —
     * not {@code addBlock}: these blocks were canonical here, so their uncle refs were already fully validated;
     * re-checking them against the orphan pool would let a hostile peer that churned the pool
     * (evicting a referenced uncle) turn a rejected reorg into a forced full resync (audit V5).
     * Any OTHER failure is still a genuine invariant breach: re-adding a just-canonical block
     * must otherwise succeed, so it fails loud (degraded marker + exception) instead of
     * silently leaving the node permanently shorter (audit: restore self-truncation) — the
     * marker clears once a restore fully succeeds.
     */
    static void restore(ChainEngine engine, long forkHeight, LocalBranch local) {
        while (engine.height() > forkHeight) {
            engine.popBlock();
        }
        for (Block block : local.blocks()) {
            ExecutionStatus status = engine.restoreBlock(block, local.proof());
            if (status != ExecutionStatus.SUCCESS) {
                String reason = "failed to restore local branch at " + block.id()
                    + " after a rejected reorg: " + status + " — a full resync is required";
                engine.markDegraded(reason, false); // a later full restore genuinely heals this
                throw new IllegalStateException(reason);
            }
        }
        engine.clearDegraded(); // the local branch is whole again
    }

    /**
     * Whether the fork the peer led the locator to claim is false: the first header it serves above
     * {@code forkHeight} is our own header at that height. The locator answers the HIGHEST height
     * where the two chains agree, so the next header of a real branch always differs; one that
     * repeats ours means the peer lied to the locator to place the fork below the real one — at
     * tip - {@code maxReorgDepth} — so that a reorg to it pops and re-executes our own blocks every
     * round, a cost the peer never pays because the prefix it re-serves is already ours (REORG-04).
     * Header-only, so it runs before any PoW check and before any pop.
     *
     * <p>{@code localHeightAtProbe} is our height when the locator ran: only a fork claimed BELOW
     * our tip then can be a lie. A fork claimed at the tip is an extension, and the block above it
     * may have reached us since (gossip, the producer) — the peer serving that same block is a
     * race, not misbehaviour (REORG-14).
     */
    static boolean forkPointIsFalse(ChainEngine engine, long forkHeight, long localHeightAtProbe,
                                    List<BlockHeader> branch) {
        return forkHeight < localHeightAtProbe && !branch.isEmpty()
            && branch.get(0).hash().equals(engine.headerAt(forkHeight + 1).hash());
    }

    /**
     * The failure a false fork point ends the exchange with. An honest peer serves the same answer
     * when it adopts our tip between the locator and the fetch (the equal-work tie it loses on the
     * digest), so it costs the peer the failure count a transport fault costs, never ban score;
     * repeated, that count evicts it.
     */
    static PeerUnavailableException falseForkPoint(PeerSource peer, long forkHeight) {
        return new PeerUnavailableException(peer.describe() + " served our own block above the fork it claimed at "
            + forkHeight, null);
    }

    /**
     * Local PoW above the fork, base work only — the symmetric counterpart of the branch total
     * {@link HeaderChain#validate} returns (each block's own {@code 2^difficulty}, deliberately NOT
     * the uncle work, audit M4: committed uncle refs are unverified at this stateless stage, so
     * counting them would let a cheap branch inflate its claimed work ~3× and force a pop/restore
     * cycle before the fakes are rejected). Read from HEADERS, not bodies (audit F4), so a pruned
     * node whose fork sits below the watermark answers the gate instead of throwing.
     */
    static BigInteger localWorkAboveFork(ChainEngine engine, long forkHeight) {
        BigInteger work = BigInteger.ZERO;
        for (long h = forkHeight + 1; h <= engine.height(); h++) {
            work = work.add(BlockWork.of(engine.headerAt(h).difficulty()));
        }
        return work;
    }

    /**
     * The fork-choice tie-break for an EXACT tie — equal base work above the fork and equal
     * uncle-inclusive totals — written once for every place that breaks one: the candidate tip
     * wins iff its proof-of-work digest {@code H(hash || nonce)} is the smaller, compared as an
     * unsigned 256-bit value. Equal digests (the same header) never win.
     *
     * <p>The key is the digest, not {@code hash()}: the hash excludes the nonce, so a miner can
     * vary a free header field (the timestamp), compute the hash of every variant without any
     * proof of work, keep the smallest and solve a single nonce — choosing the tie's outcome for
     * the price of one block. The digest of a candidate is known only once its nonce is solved, so
     * each look at the key costs a proof of work and the tie stays a fair coin that cannot be
     * improved on for less than the work it is paid in (REORG-12). It is also what
     * {@link BlockHeader#verifyNonce} checks, so every node derives it from the header alone, under
     * the algorithm and costs of the header's own height: no wall clock, no first-seen, the same
     * verdict on every node in either arrival order.
     */
    static boolean tipWinsTie(NetworkParameters params, BlockHeader candidate, BlockHeader incumbent) {
        return Arrays.compareUnsigned(powDigest(params, candidate), powDigest(params, incumbent)) < 0;
    }

    private static byte[] powDigest(NetworkParameters params, BlockHeader header) {
        return header.powDigest(params.powAlgorithm(), params.powCostsAt(header.id())).raw();
    }
}
