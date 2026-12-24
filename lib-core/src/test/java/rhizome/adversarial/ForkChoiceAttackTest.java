package rhizome.adversarial;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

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
import rhizome.crypto.SHA256Hash;

/**
 * Attacks on the choice between two valid branches (REORG-26, and the race of REORG-11 — see
 * docs/adversarial/spec.md). While the uncles a branch cites counted in one vote and not in the
 * other, two camps could refuse each other for good, and a hidden branch won every race by citing
 * the public block it competed with. One order now decides everywhere: more own work, then the
 * smaller digest of the tip. Uncles are paid and never weighed.
 */
class ForkChoiceAttackTest {

    /** Forks drawn by the random test: a few seconds' worth. */
    private static final int CASES = 3_000;

    /** Short retarget windows, so branches of random pace also differ in difficulty; the cap keeps mining cheap. */
    private static final NetworkParameters PARAMS = NetworkParameters.testnet().toBuilder()
        .genesisDifficulty(4).minDifficulty(3).maxDifficulty(8).difficultyLookback(4).build();

    /**
     * A frozen view of a chain: what a peer serves of it, unmoved by what its node does next, so two
     * nodes can judge each other's branch at the same instant. Without headers = the full-block path.
     */
    private static final class Branch implements PeerSource {
        private final List<Block> chain = new ArrayList<>();
        private final Map<SHA256Hash, Block> uncles = new HashMap<>();
        private BigInteger claimedWork;
        private final boolean servesHeaders;
        private int bodies;
        private int uncleBodies;
        /** Runs once, after the gate said yes and before the reorg takes the lock. */
        private Runnable beforeTheReorg = () -> { };

        Branch(ChainEngine engine, boolean servesHeaders) {
            for (long h = 1; h <= engine.height(); h++) {
                Block block = engine.blockAt(h);
                chain.add(block);
                block.uncles().forEach(ref -> uncles.put(ref.hash(), engine.orphanBlock(ref.hash())));
            }
            this.claimedWork = engine.totalWork();
            this.servesHeaders = servesHeaders;
        }

        private List<Block> range(long start, long end) {
            return chain.subList((int) start - 1, (int) Math.min(end, chain.size()));
        }

        private void gatePassed() {
            Runnable once = beforeTheReorg;
            beforeTheReorg = () -> { };
            once.run();
        }

        @Override public long height() { return chain.size(); }
        @Override public BigInteger totalWork() { return claimedWork; }
        @Override public SHA256Hash blockHash(long height) { return chain.get((int) height - 1).hash(); }

        @Override public long prunedBelow() {
            gatePassed();
            return 0;
        }

        @Override public Block orphan(SHA256Hash hash) {
            gatePassed();
            uncleBodies++;
            return uncles.get(hash);
        }

        @Override public List<Block> blocks(long start, long end) {
            bodies += range(start, end).size();
            return List.copyOf(range(start, end));
        }

        @Override public List<BlockHeader> headers(long start, long end) {
            return servesHeaders ? range(start, end).stream().map(BlockHeader::of).toList() : null;
        }
    }

    /** {@code Σ 2^difficulty} over the chain's own blocks. */
    private static BigInteger ownWork(ChainEngine engine) {
        BigInteger work = BigInteger.ZERO;
        for (long h = 2; h <= engine.height(); h++) {
            work = work.add(BigInteger.TWO.pow(engine.headerAt(h).difficulty()));
        }
        return work;
    }

    /** {@code Σ 2^difficulty} over the uncles the chain cites. */
    private static BigInteger uncleWork(ChainEngine engine) {
        BigInteger work = BigInteger.ZERO;
        for (long h = 2; h <= engine.height(); h++) {
            for (UncleRef uncle : engine.headerAt(h).uncles()) {
                work = work.add(BigInteger.TWO.pow(uncle.difficulty()));
            }
        }
        return work;
    }

    /** The tip both nodes must end on, worked out here from the headers alone. */
    private static SHA256Hash bestTip(AdversarialChain a, AdversarialChain b) {
        int byWork = ownWork(a.engine()).compareTo(ownWork(b.engine()));
        int order = byWork != 0 ? -byWork : digest(a).compareTo(digest(b));
        return (order <= 0 ? a : b).engine().tipHash();
    }

    private static BigInteger digest(AdversarialChain chain) {
        BlockHeader tip = chain.engine().tipHeader();
        return new BigInteger(1, tip.powDigest(chain.params().powAlgorithm(), chain.params().powCostsAt(tip.id())).raw());
    }

    /** An address drawn from {@code random}, so a chain built from one seed is the same to the last digest. */
    private static PublicAddress address(Random random) {
        byte[] bytes = new byte[PublicAddress.SIZE];
        random.nextBytes(bytes);
        return PublicAddress.of(bytes);
    }

    /**
     * Adds one block citing every eligible orphan. {@code raced}: a second miner lost the race for this
     * height, and its block waits to be cited.
     */
    private static void mine(AdversarialChain chain, boolean raced, Random random) {
        List<UncleRef> uncles = chain.engine().selectUncles();
        Block block = (uncles.isEmpty() ? chain.forge() : chain.forge().uncles(uncles)).sealReproducibly();
        Block loser = raced ? chain.forge().coinbaseTo(address(random)).sealReproducibly() : null;
        assertEquals(ExecutionStatus.SUCCESS, chain.engine().addBlock(block));
        if (loser != null) {
            chain.engine().registerOrphan(loser);
        }
    }

    /** A camp of {@code blocks} blocks on the shared genesis, {@code uncles} of them cited along the way. */
    private static AdversarialChain camp(int blocks, int uncles) {
        AdversarialChain camp = AdversarialChain.testnet().miner(PublicAddress.random()).build();
        Random random = new Random();
        for (int i = 0; i < blocks; i++) {
            mine(camp, i % 3 == 0 && i / 3 < uncles, random);
        }
        return camp;
    }

    private static Result sync(AdversarialChain node, Branch peer) {
        return peer.servesHeaders
            ? new HeaderSynchronizer(node.engine()).syncFrom(peer)
            : new ChainSynchronizer(node.engine()).syncFrom(peer);
    }

    /** Both nodes judge the other's branch as it stands now, on the later of the two clocks. */
    private static void meet(AdversarialChain a, AdversarialChain b, boolean headersFirst) {
        long now = Math.max(a.now(), b.now());
        a.setClock(now);
        b.setClock(now);
        Branch ofA = new Branch(a.engine(), headersFirst);
        Branch ofB = new Branch(b.engine(), headersFirst);
        sync(a, ofB);
        sync(b, ofA);
    }

    private static String where(boolean headersFirst, boolean restarted) {
        return (headersFirst ? "headers first" : "full blocks") + (restarted ? ", restarted" : "");
    }

    /** Ten blocks and three uncles against eleven plain blocks. */
    private static void assertTheLongerCampWinsInOneRound(boolean headersFirst, boolean restarted) {
        String where = where(headersFirst, restarted);
        AdversarialChain uncles = camp(10, 3);
        AdversarialChain longer = camp(11, 0);
        assertTrue(ownWork(longer.engine()).compareTo(ownWork(uncles.engine())) > 0, "more own work here");
        assertTrue(ownWork(uncles.engine()).add(uncleWork(uncles.engine())).compareTo(ownWork(longer.engine())) > 0,
            "more work there once the uncles are counted, or this proves nothing");
        if (restarted) {
            uncles = uncles.restarted();
            longer = longer.restarted();
        }
        SHA256Hash winner = longer.engine().tipHash();
        for (int round = 1; round <= 2; round++) {
            meet(uncles, longer, headersFirst);
            assertEquals(winner, uncles.engine().tipHash(), where + ", round " + round);
            assertEquals(winner, longer.engine().tipHash(), where + ", round " + round);
        }
        assertEquals(longer.engine().totalWork(), uncles.engine().totalWork(), where);
    }

    /** REORG-26 — ten blocks citing three uncles against eleven plain ones, on both sync paths. */
    @Test
    void twoCampsOneLongerAndOneWithMoreUnclesMeetInOneRound() {
        assertTheLongerCampWinsInOneRound(true, false);
        assertTheLongerCampWinsInOneRound(false, false);
    }

    /** REORG-26 — the same split after both nodes restarted, with empty orphan pools. */
    @Test
    void theSameSplitMeetsInOneRoundAfterARestart() {
        assertTheLongerCampWinsInOneRound(true, true);
        assertTheLongerCampWinsInOneRound(false, true);
    }

    /** REORG-26 — equal own work: the digest decides, also against the branch that cites uncles. */
    @Test
    void atEqualOwnWorkTheUnclesOfABranchDecideNothing() {
        for (boolean headersFirst : new boolean[] {true, false}) {
            AdversarialChain uncles;
            AdversarialChain plain;
            do {
                uncles = camp(6, 2);
                plain = camp(6, 0);
            } while (digest(plain).compareTo(digest(uncles)) > 0);
            SHA256Hash winner = plain.engine().tipHash();

            meet(uncles, plain, headersFirst);
            assertEquals(winner, uncles.engine().tipHash(), where(headersFirst, false));
            assertEquals(winner, plain.engine().tipHash(), where(headersFirst, false));
        }
    }

    /**
     * REORG-26 — two nodes that see the same two branches always choose the same one. Random forks
     * off a random shared prefix: lengths, uncles, pace (hence difficulty) and restarts all vary, one
     * case in three is mined until its two branches hold equal own work, and both nodes judge at the
     * same instant, so a refusal on both sides and a swap would both show. The expected tip is worked
     * out here, from the headers. Seed fixed and proofs of work reproducible: case {@code i} is the same
     * on every run.
     */
    @Test
    void twoNodesThatSeeTheSameTwoBranchesAlwaysChooseTheSameOne() {
        Random random = new Random(20_261_224L);
        int ties = 0;
        int unclesDisagree = 0;
        for (int i = 0; i < CASES; i++) {
            boolean headersFirst = i % 2 == 0;
            AdversarialChain a = AdversarialChain.on(PARAMS).miner(address(random)).build();
            AdversarialChain b = AdversarialChain.on(PARAMS).miner(address(random)).build();
            for (int shared = random.nextInt(4); shared > 0; shared--) {
                mine(a, random.nextInt(4) == 0, random);
                assertEquals(ExecutionStatus.SUCCESS, copyTip(a, b));
            }
            grow(a, random, 1 + random.nextInt(9));
            grow(b, random, 1 + random.nextInt(9));
            for (int tries = 0; i % 3 == 0 && tries < 20 && !ownWork(a.engine()).equals(ownWork(b.engine())); tries++) {
                grow(ownWork(a.engine()).compareTo(ownWork(b.engine())) < 0 ? a : b, random, 1);
            }
            BigInteger workA = ownWork(a.engine());
            BigInteger workB = ownWork(b.engine());
            ties += workA.equals(workB) ? 1 : 0;
            int withUncles = workA.add(uncleWork(a.engine())).compareTo(workB.add(uncleWork(b.engine())));
            unclesDisagree += withUncles != 0 && Integer.signum(withUncles) != Integer.signum(workA.compareTo(workB)) ? 1 : 0;
            if (random.nextInt(4) == 0) {
                a = a.restarted();
            }
            if (random.nextInt(4) == 0) {
                b = b.restarted();
            }
            String where = "case " + i + ", " + where(headersFirst, false);
            SHA256Hash expected = bestTip(a, b);
            meet(a, b, headersFirst);
            assertEquals(expected, a.engine().tipHash(), where);
            assertEquals(expected, b.engine().tipHash(), where);
            assertEquals(a.engine().totalWork(), b.engine().totalWork(), where);
            assertFalse(a.engine().isDegraded() || b.engine().isDegraded(), where);
        }
        assertTrue(ties >= CASES / 5, "too few exact ties to prove anything: " + ties);
        assertTrue(unclesDisagree >= CASES / 5, "too few cases where the uncles point the other way: " + unclesDisagree);
    }

    /** Hands {@code from}'s newest block, and the uncles it cites, to {@code to}. */
    private static ExecutionStatus copyTip(AdversarialChain from, AdversarialChain to) {
        to.setClock(from.now());
        Block tip = from.engine().blockAt(from.height());
        tip.uncles().forEach(ref -> to.engine().registerOrphan(from.engine().orphanBlock(ref.hash())));
        return to.engine().addBlock(tip);
    }

    /** Blocks at a random pace, some of them raced: the pace moves the difficulty of the next window. */
    private static void grow(AdversarialChain chain, Random random, int blocks) {
        for (int i = 0; i < blocks; i++) {
            chain.setClock(chain.now() + random.nextInt(4) * 60_000L);
            mine(chain, random.nextInt(3) == 0, random);
        }
    }

    /**
     * REORG-26 — a branch that loses is refused at the gate, whatever total its peer claims: not one body
     * on the first path, no uncle body on either.
     */
    @Test
    void aBranchThatLosesIsRefusedBeforeAnythingIsPopped() {
        for (boolean headersFirst : new boolean[] {true, false}) {
            AdversarialChain longer = camp(11, 0);
            AdversarialChain uncles = camp(10, 3);
            longer.setClock(Math.max(longer.now(), uncles.now()));
            Branch lighter = new Branch(uncles.engine(), headersFirst);
            lighter.claimedWork = BigInteger.TWO.pow(200); // an honest figure would stop it before the gate
            SHA256Hash ours = longer.engine().tipHash();

            assertEquals(Result.NO_CHANGE, sync(longer, lighter), where(headersFirst, false));
            assertEquals(ours, longer.engine().tipHash(), where(headersFirst, false));
            assertEquals(0, lighter.uncleBodies, where(headersFirst, false));
            assertTrue(!headersFirst || lighter.bodies == 0, "refused on the headers alone");
        }
    }

    /**
     * REORG-26 — our own block lands between the gate and the reorg: the branch the gate let in no
     * longer wins, so the final vote puts ours back, on both sync paths.
     */
    @Test
    void theFinalVoteAsksAgainWhenOurBranchGrewSinceTheGate() {
        for (boolean headersFirst : new boolean[] {true, false}) {
            AdversarialChain ours = camp(6, 0);
            AdversarialChain theirs = camp(7, 2);
            ours.setClock(Math.max(ours.now(), theirs.now()));
            Branch peer = new Branch(theirs.engine(), headersFirst);
            peer.beforeTheReorg = () -> ours.extendBy(2);

            assertEquals(Result.NO_CHANGE, sync(ours, peer), where(headersFirst, false));
            assertTrue(peer.bodies > 0, "the branch passed the gate, or this proves nothing");
            assertEquals(9, ours.height(), "eight blocks of our own on the genesis");
            assertEquals(ours.miner(), ours.engine().blockAt(9).transactions().get(0).to());
            assertFalse(ours.engine().isDegraded(), "a refused branch is not a fault of ours");
        }
    }

    /**
     * REORG-26 — our own block lands between the gate and the reorg and only evens the work: the final
     * vote reads the digest like the gate does, instead of leaving the tie to whoever is applied last.
     */
    @Test
    void theFinalVoteReadsTheDigestWhenOurBranchCaughtUpSinceTheGate() {
        for (boolean headersFirst : new boolean[] {true, false}) {
            boolean oursWon = false;
            boolean theirsWon = false;
            for (int i = 0; i < 40; i++) {
                AdversarialChain ours = camp(6, 0);
                AdversarialChain theirs = camp(7, 2);
                ours.setClock(Math.max(ours.now(), theirs.now()));
                SHA256Hash[] expected = new SHA256Hash[1];
                Branch peer = new Branch(theirs.engine(), headersFirst);
                peer.beforeTheReorg = () -> {
                    ours.extendBy(1);
                    assertEquals(ownWork(theirs.engine()), ownWork(ours.engine()), "an exact tie, or this proves nothing");
                    expected[0] = bestTip(ours, theirs);
                };
                sync(ours, peer);
                assertEquals(expected[0], ours.engine().tipHash(), where(headersFirst, false));
                theirsWon |= expected[0].equals(theirs.engine().tipHash());
                oursWon |= !expected[0].equals(theirs.engine().tipHash());
            }
            assertTrue(oursWon && theirsWon, "both outcomes must be seen");
        }
    }

    /**
     * REORG-11 — hide a block, let the public chain find one, hide a second that cites the public one
     * as an uncle, and show both when the public chain finds its second. While uncle work was compared
     * before the digest, that citation won every such race; the race is a coin toss again.
     */
    @Test
    void citingThePublicBlockNoLongerWinsARaceAtEqualHeight() {
        int races = 60;
        int won = 0;
        PublicAddress honest = PublicAddress.empty();
        for (int i = 0; i < races; i++) {
            AdversarialChain open = AdversarialChain.testnet().miner(honest).build();
            AdversarialChain hidden = AdversarialChain.testnet().miner(honest).build();
            hidden.setClock(hidden.now() + i + 1);
            hidden.engine().addBlock(hidden.forge().sealReproducibly());
            open.engine().addBlock(open.forge().sealReproducibly());
            hidden.engine().registerOrphan(open.engine().blockAt(2));
            hidden.setClock(open.now() + i + 1);
            List<UncleRef> cited = hidden.engine().selectUncles();
            assertEquals(1, cited.size(), "the hidden branch cites the public block");
            assertEquals(ExecutionStatus.SUCCESS,
                hidden.engine().addBlock(hidden.forge().uncles(cited).sealReproducibly()));
            open.engine().addBlock(open.forge().sealReproducibly());
            open.setClock(Math.max(open.now(), hidden.now()));

            sync(open, new Branch(hidden.engine(), true));
            won += open.engine().tipHash().equals(hidden.engine().tipHash()) ? 1 : 0;
        }
        assertTrue(won > races / 4 && won < 3 * races / 4, "a fair race, not a certain one: " + won + " of " + races);
    }
}
