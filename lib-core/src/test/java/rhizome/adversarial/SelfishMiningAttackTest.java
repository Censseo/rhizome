package rhizome.adversarial;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static rhizome.adversarial.SelfishMiningModel.ATTACKER_MINER;
import static rhizome.adversarial.SelfishMiningModel.HONEST_MINER;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import rhizome.core.block.Block;
import rhizome.core.block.BlockHeader;
import rhizome.core.block.UncleRef;
import rhizome.core.blockchain.ChainEngine;
import rhizome.core.blockchain.ChainSynchronizer;
import rhizome.core.blockchain.ChainSynchronizer.Result;
import rhizome.core.blockchain.HeaderSynchronizer;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.blockchain.PeerSource;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.crypto.Crypto;
import rhizome.crypto.PowAlgorithm;
import rhizome.crypto.SHA256Hash;

/**
 * Selfish mining (REORG-11), and grinding the equal-work tie-break (REORG-12) — see
 * docs/adversarial/spec.md.
 *
 * <p>The 2014 Eyal &amp; Sirer result does not transfer to this chain unmodified: Rhizome pays
 * GHOST uncle rewards (half a block reward to an orphaned block's own miner), so "an orphaned
 * block is a total loss" — the paper's central assumption — does not hold here. Those uncles are
 * paid and add nothing to the work a branch competes with. {@link SelfishMiningModel} measures the
 * actual advantage on this chain's real rules directly, through the real consensus code, rather than
 * assuming the paper's numbers apply. Its attacker is the paper's: it neither reads the digest of the
 * block it has just found nor cites the public ones, so a size at which it loses here is not a size at
 * which hiding blocks never pays (REORG-11).
 */
class SelfishMiningAttackTest {

    private static NetworkParameters ghostOff() {
        // maxUnclesPerBlock(0) is a documented way to disable uncles entirely (NetworkParameters
        // javadoc: "0 disables uncles") — isolating the withholding advantage from GHOST's
        // mitigation of it, which Test 5 measures separately.
        return NetworkParameters.testnet().toBuilder().maxUnclesPerBlock(0).build();
    }

    // ---- REORG-11: deterministic proofs of the two hard caps (no RNG) ----

    /**
     * REORG-11 — the exact cap on GHOST's mitigation: only the first block of an orphaned branch
     * is ever refundable as an uncle, because {@code UncleRegistry} requires an uncle's own parent
     * to still be canonical. The refund does not scale with the depth of the reorg it is
     * compensating for — a three-deep orphaned suffix yields exactly one eligible uncle, never
     * three, and the balance moved is exactly one uncle-and-nephew reward, not the destroyed
     * subsidy back.
     */
    @Test
    void onlyTheFirstBlockOfAnOrphanedBranchIsEverRefundedAsAnUncle() {
        AdversarialChain honest = AdversarialChain.testnet().miner(HONEST_MINER).build();
        AdversarialChain attacker = AdversarialChain.on(honest.params()).miner(ATTACKER_MINER).build();
        assertEquals(honest.engine().blockAt(1).hash(), attacker.engine().blockAt(1).hash(),
            "both chains must share a genesis, or this proves nothing");

        honest.extendBy(3);
        attacker.extendBy(4); // heavier: replaces honest's three blocks on release
        honest.setClock(Math.max(honest.now(), attacker.now()));

        Result result = new ChainSynchronizer(honest.engine())
            .syncFrom(AdversarialPeer.honest(attacker.engine()));
        assertEquals(Result.REORGED, result);
        assertEquals(5, honest.height(), "genesis (height 1) plus the attacker's 4 extended blocks");

        // Captured AFTER the reorg, not before: the reorg REPLACES honest's own 3-block history
        // with the attacker's, so honest's pre-reorg balance is not the baseline the refund is
        // measured against — it is gone, replaced by whatever the now-canonical (attacker) branch
        // paid HONEST_MINER, which is nothing.
        long balanceBefore = honest.balanceOf(HONEST_MINER);
        long supplyBefore = honest.totalSupply();
        assertEquals(0L, balanceBefore, "the attacker's branch never paid HONEST_MINER anything");

        List<UncleRef> eligible = honest.engine().selectUncles();
        assertEquals(1, eligible.size(),
            "only the orphaned block whose OWN parent is still canonical may be cited — a deeper "
                + "orphan's parent is itself an orphan, which is structurally ineligible");

        honest.engine().addBlock(honest.forge().coinbaseTo(HONEST_MINER).uncles(eligible).seal());

        long subsidy = honest.params().miningReward(honest.height());
        long nephewBonus = honest.params().nephewReward(honest.height());
        long uncleAmount = honest.params().uncleReward(honest.height());
        long delta = honest.balanceOf(HONEST_MINER) - balanceBefore;
        assertEquals(subsidy + nephewBonus + uncleAmount, delta,
            "exactly one uncle's worth must be refunded, never one per orphaned block");
        assertEquals(delta, honest.totalSupply() - supplyBefore,
            "nothing else may have moved the ledger");
    }

    /**
     * REORG-11 — the hard cap: a branch withheld past the finality window is refused outright
     * (REORG-02's rule, pinned again here in balance terms), and — past {@code uncleMaxDepth} —
     * not even the GHOST refund applies, so the withheld branch is worth exactly zero to the
     * miner who paid for every block of it.
     */
    @Test
    void aBranchWithheldPastTheFinalityWindowEarnsNothingAtAll() {
        AdversarialChain honest = AdversarialChain.testnet().miner(HONEST_MINER).build();
        AdversarialChain attacker = AdversarialChain.on(honest.params()).miner(ATTACKER_MINER).build();
        int window = honest.params().maxReorgDepth();

        honest.extendBy(window + 1);
        attacker.extendBy(window + 2);
        Block attackerFirst = attacker.engine().blockAt(2);
        honest.setClock(Math.max(honest.now(), attacker.now()));

        var tipBefore = honest.engine().tipHash();
        long heightBefore = honest.height();
        Result result = new ChainSynchronizer(honest.engine())
            .syncFrom(AdversarialPeer.honest(attacker.engine()));
        assertEquals(Result.REORG_TOO_DEEP, result);
        assertEquals(tipBefore, honest.engine().tipHash(), "buried history is not rewritten");
        assertEquals(heightBefore, honest.height());
        assertEquals(0L, honest.balanceOf(ATTACKER_MINER),
            "a branch the victim never adopted must be worth exactly zero to the miner who paid for it");

        // Past uncleMaxDepth even a directly-gossiped first block of that branch is structurally
        // ineligible — not merely unreachable through sync, but refused on its own merits.
        honest.engine().registerOrphan(attackerFirst);
        honest.extendBy(honest.params().uncleMaxDepth() + 1);
        assertFalse(honest.engine().selectUncles().stream()
                .anyMatch(ref -> ref.hash().equals(attackerFirst.hash())),
            "past uncleMaxDepth, the withheld branch's own first block is not even uncle-eligible");
    }

    // ---- REORG-11: the measurement's own positive control ----

    /**
     * REORG-11 — the measurement's positive control, in exact equalities rather than a band. A
     * miner that publishes every block the instant it mines it can never fork the chain, so its
     * share of canonical blocks must equal exactly the share of rounds it won — no statistical
     * band can make this promise; only an exact equality can. If the attribution walk, the RNG, or
     * the revenue accounting were wrong, one of these equalities breaks.
     */
    @Test
    void aMinerThatPublishesEveryBlockEarnsExactlyItsHashRateShare() {
        int rounds = 800;
        var run = SelfishMiningModel.run(new SelfishMiningModel.Config(
            ghostOff(), 1L, 0.40, rounds, false, SelfishMiningModel.Strategy.HONEST));

        assertEquals(rounds + 1, run.canonicalHeight(), "no fork can exist, so every round adds a block");
        assertEquals(0, run.reorgs());
        assertEquals(0, run.races());
        assertEquals(0, run.uncleRefsOnCanonicalChain(), "no orphan can exist to be cited");
        assertEquals(run.drawnAlpha(), run.attackerShare(), 1e-12,
            "with nothing ever withheld, block share and revenue share must be the identical number");
        assertTrue(Math.abs(run.drawnAlpha() - 0.40) < 0.05,
            "the hash-rate model must actually draw at roughly the configured alpha");
        assertEquals(run.totalSupply(), run.honestBalance() + run.attackerBalance(),
            "the whole supply must be attributable to exactly these two addresses");
    }

    /**
     * REORG-11 — reproducibility. The tie-break reads the proof-of-work digest of real mined
     * blocks, which depends on their nonces, so this is the direct answer to whether that makes
     * the measurement noisy: run the identical configuration twice (the model mines with
     * {@code sealReproducibly}, a counting nonce) and require identical outcomes down to the
     * canonical tip hash. A machine-checked guarantee instead of an argument in a comment.
     */
    @Test
    void aRunIsAPureFunctionOfItsSeedSoTheMeasurementIsReproducible() {
        var config = new SelfishMiningModel.Config(NetworkParameters.testnet(), 42L, 0.40, 800, true);
        var first = SelfishMiningModel.run(config);
        var second = SelfishMiningModel.run(config);

        assertEquals(first.canonicalTip(), second.canonicalTip());
        assertEquals(first.canonicalHeight(), second.canonicalHeight());
        assertEquals(first.attackerBalance(), second.attackerBalance());
        assertEquals(first.honestBalance(), second.honestBalance());
        assertEquals(first.reorgs(), second.reorgs());
    }

    // ---- REORG-11: the attack with this one strategy, for a large miner and for a small one ----

    private static final long[] SEEDS = {1L, 2L, 3L, 4L, 5L};
    /** The GHOST comparison averages more realisations: its mean shrink is small (about 0.02). */
    private static final long[] GHOST_SEEDS = {1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L, 12L, 13L, 14L, 15L};
    private static final int ROUNDS = 1500;

    /**
     * REORG-11 — the positive control for the attack itself: at 40% of the hash rate, withholding
     * blocks earns a miner a clearly disproportionate share of issuance — every seed beats its own
     * 40% hash-rate share, not just the average. GHOST is disabled here so the measurement isolates
     * the withholding advantage on its own; Test 5 below adds GHOST back in.
     */
    @Test
    void withholdingBlocksEarnsAFortyPercentMinerMoreThanItsHashRateShare() {
        double sum = 0;
        for (long seed : SEEDS) {
            var run = SelfishMiningModel.run(new SelfishMiningModel.Config(ghostOff(), seed, 0.40, ROUNDS, false));
            // Rule 2 — the attack must actually have reached the gate it names: real forks, real
            // races, real orphaned work, not a model that happens to land on the right number.
            assertTrue(run.reorgs() > 50, "seed " + seed + ": too few reorgs to have exercised the attack");
            assertTrue(run.races() > 50, "seed " + seed + ": too few races to have exercised the tie-break");
            assertTrue(run.canonicalHeight() < ROUNDS + 1,
                "seed " + seed + ": orphaned work must have shortened the canonical chain");
            assertEquals(6, run.finalDifficulty(), "seed " + seed + ": difficulty must have stayed at the floor");
            assertTrue(run.attackerShare() > 0.40,
                "seed " + seed + ": a 40% miner that withholds must out-earn its own hash-rate share, got "
                    + run.attackerShare());
            sum += run.attackerShare();
        }
        double mean = sum / SEEDS.length;
        assertTrue(mean > 0.42, "mean attacker share across seeds should clear 40% with real margin, got " + mean);
        assertTrue(mean < 0.60, "sanity ceiling — a share this high suggests a broken model, not a strong attack");
    }

    /**
     * REORG-11 — the control on the model: at 10% of the hash rate, withholding blocks with this one
     * strategy strictly COSTS the attacker revenue rather than earning it. Without this, Test 3 alone
     * could be satisfied by a model that simply always favours the attacker regardless of alpha. It is
     * not a bound on the attack: a miner that reads its digests can choose a better strategy.
     */
    @Test
    void withholdingBlocksCostsATenPercentMinerMoreThanItEarns() {
        double sum = 0;
        for (long seed : SEEDS) {
            var run = SelfishMiningModel.run(new SelfishMiningModel.Config(ghostOff(), seed, 0.10, ROUNDS, false));
            assertTrue(run.reorgs() > 10, "seed " + seed + ": too few reorgs to have exercised the attack");
            assertTrue(run.attackerShare() < 0.10,
                "seed " + seed + ": a 10% miner that withholds must earn LESS than its hash-rate share, got "
                    + run.attackerShare());
            sum += run.attackerShare();
        }
        double mean = sum / SEEDS.length;
        assertTrue(mean < 0.08, "mean attacker share should clear below 10% with real margin, got " + mean);
    }

    /**
     * REORG-11 — GHOST shrinks the selfish miner's edge without closing it. Same five seeds under
     * both profiles: since a fixed seed draws the identical "who found block N" sequence in both
     * runs, the comparison is paired and the dominant source of variance (the coin sequence
     * itself) cancels out of the difference, which is what makes a modest, consistent shrink
     * detectable against fifteen seeds.
     */
    @Test
    void ghostUncleRewardsShrinkTheSelfishMinersEdgeWithoutClosingIt() {
        NetworkParameters ghostOn = NetworkParameters.testnet(); // uncles enabled at their real defaults
        double sumOff = 0;
        double sumOn = 0;
        long totalUncleRefs = 0;
        long totalHonestUncleRevenue = 0;
        long totalAttackerUncleRevenue = 0;
        for (long seed : GHOST_SEEDS) {
            var off = SelfishMiningModel.run(new SelfishMiningModel.Config(ghostOff(), seed, 0.40, ROUNDS, false));
            var on = SelfishMiningModel.run(new SelfishMiningModel.Config(ghostOn, seed, 0.40, ROUNDS, true));
            assertTrue(on.attackerShare() < off.attackerShare(),
                "seed " + seed + ": GHOST must shrink this exact seed's edge (paired comparison), off="
                    + off.attackerShare() + " on=" + on.attackerShare());
            sumOff += off.attackerShare();
            sumOn += on.attackerShare();
            totalUncleRefs += on.uncleRefsOnCanonicalChain();
            totalHonestUncleRevenue += on.honestUncleRevenue();
            totalAttackerUncleRevenue += on.attackerUncleRevenue();
        }
        double meanOff = sumOff / GHOST_SEEDS.length;
        double meanOn = sumOn / GHOST_SEEDS.length;
        // 0.015, not the 0.02 this was tuned to under the old hash tie-break: that margin sat on the
        // mean of the process, not below it (the true mean shrink is about 0.019-0.020, per-seed sd
        // about 0.009), so five seeds passed only on the coin realization they happened to draw. The
        // fifteen seeds above average that realization out, but 0.015 is still a fixed-seed regression
        // floor, not a statistical bound: its standard error is about 0.002, so the floor sits about
        // two standard errors below the true mean.
        assertTrue(meanOn < meanOff - 0.015, "GHOST must shrink the mean edge by a real margin: off=" + meanOff
            + " on=" + meanOn);
        assertTrue(meanOn > 0.40, "GHOST must not CLOSE the edge — a 40% miner must still come out ahead: "
            + meanOn);
        assertTrue(totalUncleRefs > 0, "GHOST must actually have credited orphaned work at least once");
        assertTrue(totalHonestUncleRevenue > totalAttackerUncleRevenue,
            "most orphaned work is the honest side's own replaced history (the attacker wins most races "
                + "at 40%), so the refund should flow mainly to the honest miner, not the attacker");
    }

    // ---- REORG-12: grinding the deterministic tie-break ----

    /** One block on the shared testnet genesis, stamped {@code timestamp} and paying {@code miner}. */
    private static Block tipAt(AdversarialChain template, PublicAddress miner, long timestamp) {
        return template.forge().timestamp(timestamp).coinbaseTo(miner).seal();
    }

    /** A fresh node whose chain is the shared genesis plus exactly {@code tip}. */
    private static AdversarialChain nodeHolding(Block tip) {
        AdversarialChain node = AdversarialChain.testnet().miner(HONEST_MINER).build();
        node.setClock(tip.timestamp());
        assertEquals(ExecutionStatus.SUCCESS, node.engine().addBlock(tip));
        return node;
    }

    /**
     * The value the proof of work computes for {@code block}, written out independently of the
     * production key so the proof does not grade the implementation with its own function.
     */
    private static String powDigest(NetworkParameters params, Block block) {
        return Crypto.concatHashes(block.hash(), block.nonce(),
            params.powAlgorithm() == PowAlgorithm.PUFFERFISH2, false, params.powCostsAt(block.id()))
            .toHexString();
    }

    /** A peer that serves headers too, so the headers-first path runs rather than its block fallback. */
    private static PeerSource headerServing(ChainEngine engine) {
        AdversarialPeer blocks = AdversarialPeer.honest(engine);
        return new PeerSource() {
            @Override public long height() { return blocks.height(); }
            @Override public BigInteger totalWork() { return blocks.totalWork(); }
            @Override public SHA256Hash blockHash(long height) { return blocks.blockHash(height); }
            @Override public List<Block> blocks(long start, long end) { return blocks.blocks(start, end); }
            @Override public Block orphan(SHA256Hash hash) { return blocks.orphan(hash); }
            @Override public List<BlockHeader> headers(long start, long end) {
                List<BlockHeader> out = new ArrayList<>();
                for (long h = start; h <= Math.min(end, engine.height()); h++) {
                    out.add(engine.headerAt(h));
                }
                return out;
            }
        };
    }

    /** One sync round of {@code local} against {@code peer}, through the headers-first or the block path. */
    private static Result syncOnce(AdversarialChain local, AdversarialChain peer, boolean headersFirst) {
        return headersFirst
            ? new HeaderSynchronizer(local.engine()).syncFrom(headerServing(peer.engine()))
            : new ChainSynchronizer(local.engine()).syncFrom(AdversarialPeer.honest(peer.engine()));
    }

    /**
     * REORG-12 — grinding the tie-break. A miner holding several candidate blocks for the contested
     * height, differing only in a free field (here the timestamp), previews each candidate's
     * {@code hash()} without any proof of work — the nonce is not in the preimage — keeps the
     * smallest and mines only that header. That was a winning strategy while the tie-break compared
     * {@code hash()}. The key is now the proof-of-work digest {@code H(hash || nonce)}, which no one
     * can read before solving the nonce, so the preview says nothing about the outcome.
     *
     * <p>Every incumbent meets every challenger in a real sync, on both the headers-first and the
     * block path, and the outcome must equal the digest order exactly. The positive control is that
     * in some pairs the previewable hash order points the other way: there, a miner that trusted
     * its preview would have lost the race it believed it had won.
     */
    @Test
    void anEqualWorkRaceIsDecidedByTheProofOfWorkDigestNotByThePreviewableHash() {
        AdversarialChain template = AdversarialChain.testnet().miner(HONEST_MINER).build();
        NetworkParameters params = template.params();
        long base = template.minimalTimestamp();
        int candidates = 6;
        List<Block> incumbents = new ArrayList<>();
        List<Block> challengers = new ArrayList<>();
        for (int i = 0; i < candidates; i++) {
            incumbents.add(tipAt(template, HONEST_MINER, base + i));
            challengers.add(tipAt(template, ATTACKER_MINER, base + i));
        }

        int previewMisled = 0;
        for (Block incumbent : incumbents) {
            for (Block challenger : challengers) {
                boolean hashOrderFavoursChallenger =
                    challenger.hash().toHexString().compareTo(incumbent.hash().toHexString()) < 0;
                boolean digestOrderFavoursChallenger =
                    powDigest(params, challenger).compareTo(powDigest(params, incumbent)) < 0;
                if (hashOrderFavoursChallenger != digestOrderFavoursChallenger) {
                    previewMisled++;
                }
                for (boolean headersFirst : new boolean[] {false, true}) {
                    AdversarialChain local = nodeHolding(incumbent);
                    Result result = syncOnce(local, nodeHolding(challenger), headersFirst);
                    String why = " (headersFirst=" + headersFirst + ", the hash order favoured the challenger: "
                        + hashOrderFavoursChallenger + ")";
                    assertEquals(digestOrderFavoursChallenger ? Result.REORGED : Result.NO_CHANGE, result,
                        "an exact work tie must be decided by the smaller proof-of-work digest, not by the "
                            + "hash" + why);
                    // The refusal costs nothing and the adoption replaces the tip, not the chain's length.
                    assertEquals((digestOrderFavoursChallenger ? challenger : incumbent).hash(),
                        local.engine().tipHash(), "the tip must be the winner's" + why);
                    assertEquals(2, local.height(), "a tie swaps the tip, it never changes the height" + why);
                }
            }
        }
        assertTrue(previewMisled > 0,
            "the proof must include pairs where the previewable hash order and the digest order disagree, "
                + "or it cannot tell the two keys apart");
    }

    /**
     * REORG-12 — convergence. Two nodes each holding one of two tied tips, syncing from each other
     * in either order and through either path, end on the same tip: the one with the smaller
     * proof-of-work digest. Nothing in the verdict depends on arrival order, a clock or which side
     * asked first, and once converged a further round does nothing.
     */
    @Test
    void twoNodesGivenTheSameTwoTiedTipsInEitherOrderConvergeOnTheSameTip() {
        AdversarialChain template = AdversarialChain.testnet().miner(HONEST_MINER).build();
        NetworkParameters params = template.params();
        long base = template.minimalTimestamp();

        for (int i = 0; i < 5; i++) {
            Block a = tipAt(template, HONEST_MINER, base + i);
            Block b = tipAt(template, ATTACKER_MINER, base + i);
            Block winner = powDigest(params, a).compareTo(powDigest(params, b)) < 0 ? a : b;
            for (boolean headersFirst : new boolean[] {false, true}) {
                for (boolean aSyncsFirst : new boolean[] {false, true}) {
                    AdversarialChain nodeA = nodeHolding(a);
                    AdversarialChain nodeB = nodeHolding(b);
                    if (aSyncsFirst) {
                        syncOnce(nodeA, nodeB, headersFirst);
                        syncOnce(nodeB, nodeA, headersFirst);
                    } else {
                        syncOnce(nodeB, nodeA, headersFirst);
                        syncOnce(nodeA, nodeB, headersFirst);
                    }
                    String where = "pair " + i + ", headersFirst=" + headersFirst + ", aSyncsFirst=" + aSyncsFirst;
                    assertEquals(nodeA.engine().tipHash(), nodeB.engine().tipHash(),
                        "both nodes must converge on one tip (" + where + ")");
                    assertEquals(winner.hash(), nodeA.engine().tipHash(),
                        "the converged tip must be the one with the smaller proof-of-work digest (" + where + ")");
                    syncOnce(nodeA, nodeB, headersFirst);
                    syncOnce(nodeB, nodeA, headersFirst);
                    assertEquals(winner.hash(), nodeA.engine().tipHash(),
                        "a converged node must not move again (" + where + ")");
                    assertEquals(winner.hash(), nodeB.engine().tipHash(),
                        "a converged node must not move again (" + where + ")");
                }
            }
        }
    }

    /**
     * REORG-12 — the residual of keying on a value the block hash does not commit. A second nonce
     * on an already-solved header costs one more proof of work and leaves {@code hash()} unchanged,
     * so two nodes can hold the same block with different digests and, against one competitor
     * whose digest falls between theirs, give opposite verdicts. Same-hash tips read as the same
     * block, so those two never reconcile directly: the competitor's holder is the bridge. The cost
     * is bounded, transient churn and no persistent split — the node on the larger nonce moves to
     * the competitor, then to the smaller nonce, and every node ends on the smallest digest.
     */
    @Test
    void aSecondNonceOnTheSameBlockOnlyCausesChurnThatHealsOnTheSmallestDigest() {
        AdversarialChain template = AdversarialChain.testnet().miner(HONEST_MINER).build();
        NetworkParameters params = template.params();
        long base = template.minimalTimestamp();
        Block competitor = null;
        Block small = null;
        Block large = null;
        for (int i = 0; competitor == null; i++) {
            Block first = tipAt(template, HONEST_MINER, base);
            Block second = tipAt(template, HONEST_MINER, base);
            Block other = tipAt(template, ATTACKER_MINER, base + i);
            assertEquals(first.hash(), second.hash(), "a second solve of one header must not change its hash");
            boolean firstSmaller = powDigest(params, first).compareTo(powDigest(params, second)) < 0;
            Block lo = firstSmaller ? first : second;
            Block hi = firstSmaller ? second : first;
            if (powDigest(params, lo).compareTo(powDigest(params, other)) < 0
                    && powDigest(params, other).compareTo(powDigest(params, hi)) < 0) {
                competitor = other;
                small = lo;
                large = hi;
            }
        }
        for (boolean headersFirst : new boolean[] {false, true}) {
            AdversarialChain holdsSmall = nodeHolding(small);
            AdversarialChain holdsLarge = nodeHolding(large);
            AdversarialChain holdsCompetitor = nodeHolding(competitor);

            // The round's verdict is not the point (an empty extension reads EXTENDED on the block
            // path): the copy this node holds must simply not change.
            syncOnce(holdsLarge, holdsSmall, headersFirst);
            assertEquals(large.nonce(), holdsLarge.engine().tipHeader().nonce(),
                "one block under two nonces is one block: the two copies never reconcile directly");
            assertEquals(Result.REORGED, syncOnce(holdsLarge, holdsCompetitor, headersFirst),
                "the competitor beats the larger digest, so the larger copy moves off its own block");
            assertEquals(Result.NO_CHANGE, syncOnce(holdsSmall, holdsCompetitor, headersFirst),
                "the smaller digest beats the competitor, so its holder stays");
            assertEquals(Result.REORGED, syncOnce(holdsCompetitor, holdsSmall, headersFirst),
                "and the competitor's holder moves to it");
            assertEquals(Result.REORGED, syncOnce(holdsLarge, holdsSmall, headersFirst),
                "the node that churned through the competitor now reaches the smaller nonce directly");

            for (AdversarialChain node : List.of(holdsSmall, holdsLarge, holdsCompetitor)) {
                assertEquals(small.nonce(), node.engine().tipHeader().nonce(),
                    "every node must end on the copy with the smallest digest (headersFirst=" + headersFirst + ")");
            }
        }
    }

    /**
     * REORG-12 — what looking at the tie-break key costs. The nonce is not in a block's hash
     * preimage ({@code ChainEngine}: "the hash preimage does not commit the nonce"), so every nonce
     * of a fixed header yields the identical {@code hash()}: a key that was a function of the hash
     * could be read for free, for any candidate timestamp. The key is the proof-of-work digest
     * {@code H(hash || nonce)} instead, and it differs between two valid nonces of one unchanged
     * header — so reading the key of a candidate means solving a nonce for it, a full proof of
     * work per look, against a coin that is fair across independent candidates: at most half a
     * block reward for the price of two solves, which is not worth grinding.
     *
     * <p>Proven here: the mechanism (one header, one hash, two valid nonces, two different digests,
     * each a real proof of work), and the fairness of the real key ({@code BlockHeader.powDigest},
     * the value the production tie-break orders by) across independent timestamp candidates. That
     * the outcome of a real sync follows this key exactly is
     * {@link #anEqualWorkRaceIsDecidedByTheProofOfWorkDigestNotByThePreviewableHash}.
     */
    @Test
    void theTieBreakKeyIsAFairCoinAcrossIndependentTimestampCandidates() {
        AdversarialChain chain = AdversarialChain.testnet().miner(HONEST_MINER).build();
        NetworkParameters params = chain.params();
        long baseTimestamp = chain.minimalTimestamp();
        // .timestamp(...) before .coinbaseTo(...): the coinbase's own timestamp is read from the
        // block's CURRENT timestamp field at the moment coinbaseTo runs, so this order is what
        // keeps the coinbase content tied to the SAME controlled timestamp instead of whatever
        // chain.forge()'s own clock-driven default happened to stamp it with — otherwise every
        // fresh forge() call would vary the coinbase too, confounding "only the timestamp differs".
        java.util.function.LongFunction<Block> sealAt = ts ->
            chain.forge().timestamp(ts).coinbaseTo(HONEST_MINER).seal();
        java.util.function.Function<Block, String> key = block -> BlockHeader.of(block)
            .powDigest(params.powAlgorithm(), params.powCostsAt(block.id())).toHexString();

        // Independent PAIRS, not repeated comparisons against one fixed anchor: a single arbitrary
        // digest can land anywhere in the distribution by chance (near the top or bottom percentile),
        // so "how often do 200 fresh digests beat THIS ONE" measures that one digest's own percentile
        // rank, not the coin's fairness. Comparing freshly-drawn pairs against EACH OTHER is what
        // actually estimates P(first < second) for two independent draws.
        int trials = 200;
        int firstWins = 0;
        for (int i = 0; i < trials; i++) {
            Block a = sealAt.apply(baseTimestamp + 2L * i);
            Block b = sealAt.apply(baseTimestamp + 2L * i + 1);
            assertTrue(!a.hash().equals(b.hash()),
                "distinct committed timestamps must not collide within " + trials + " trials");
            if (key.apply(a).compareTo(key.apply(b)) < 0) {
                firstWins++;
            }
        }
        double winRate = firstWins / (double) trials;
        assertTrue(winRate > 0.35 && winRate < 0.65,
            "the tie-break key must behave as a close to fair (50/50) coin on independent candidates — "
                + "observed P(first < second) = " + winRate + " over " + trials + " independent pairs; a "
                + "biased key would favour one side outright, a graver defect than the cost of a look "
                + "this scenario bounds");

        // The mechanism itself, isolated: ONE unchanged header sealed twice. Its hash is identical
        // (nothing committed changed) but each solve lands on its own nonce, so the digests differ,
        // and each is a real proof of work — the key moved only because a nonce was solved for it.
        BlockForge unchanged = chain.forge().timestamp(baseTimestamp).coinbaseTo(HONEST_MINER);
        BlockHeader first = BlockHeader.of(unchanged.seal());
        BlockHeader second = BlockHeader.of(unchanged.seal());
        assertEquals(first.hash(), second.hash(),
            "resealing an unchanged forge must reproduce the identical hash");
        assertNotEquals(first.nonce(), second.nonce(), "each solve starts from its own random nonce");
        var firstDigest = first.powDigest(params.powAlgorithm(), params.powCostsAt(first.id()));
        var secondDigest = second.powDigest(params.powAlgorithm(), params.powCostsAt(second.id()));
        assertNotEquals(firstDigest, secondDigest,
            "one header, two nonces: the key must differ although the previewable hash does not");
        assertTrue(Crypto.checkLeadingZeroBits(firstDigest, first.difficulty())
                && Crypto.checkLeadingZeroBits(secondDigest, second.difficulty()),
            "both digests are valid proofs of work: each look at the key was paid for with a solve");
    }
}
