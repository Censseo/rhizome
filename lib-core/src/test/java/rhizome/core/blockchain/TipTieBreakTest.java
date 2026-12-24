package rhizome.core.blockchain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.List;

import org.junit.jupiter.api.Test;

import rhizome.adversarial.AdversarialChain;
import rhizome.core.block.BlockHeader;
import rhizome.crypto.Crypto;
import rhizome.crypto.PowAlgorithm;
import rhizome.crypto.PowCosts;
import rhizome.crypto.SHA256Hash;

/**
 * The fork choice, written once in {@link ReorgSupport#wins}, and its tie-break
 * ({@link ReorgSupport#tipWinsTie}): more own work wins, and at equal work the tip with the smaller
 * proof-of-work digest {@code H(hash || nonce)}. In-package because the functions are
 * package-private — they are the one home of the rule, not a public API.
 */
class TipTieBreakTest {

    private static final NetworkParameters SHA = NetworkParameters.testnet();
    private static final NetworkParameters PUFFERFISH =
        NetworkParameters.testnet().toBuilder().powAlgorithm(PowAlgorithm.PUFFERFISH2).build();

    private static final long UPGRADE_HEIGHT = 5;
    private static final PowCosts UPGRADED_COSTS = new PowCosts(0, 10);
    /** PUFFERFISH2 with a scheduled cost upgrade, built as {@code PowUpgradeTest} builds its chain. */
    private static final NetworkParameters UPGRADING = NetworkParameters.testnet().toBuilder()
        .powAlgorithm(PowAlgorithm.PUFFERFISH2)
        .powUpgradeHeight(UPGRADE_HEIGHT)
        .powCostTAfter(UPGRADED_COSTS.costT())
        .powCostMAfter(UPGRADED_COSTS.costM())
        .build();

    private static final int DIFFICULTY = 2;

    private static BlockHeader headerWithNonce(long counter) {
        return headerAt(2, counter);
    }

    private static BlockHeader headerAt(int id, long counter) {
        byte[] nonce = new byte[SHA256Hash.SIZE];
        ByteBuffer.wrap(nonce).putLong(SHA256Hash.SIZE - Long.BYTES, counter);
        return new BlockHeader(id, 1_000L, DIFFICULTY, 1, SHA256Hash.of(new byte[32]), SHA256Hash.of(new byte[] {1}),
            SHA256Hash.of(nonce), SHA256Hash.empty(), 0, -1, List.of());
    }

    private static boolean smaller(SHA256Hash x, SHA256Hash y) {
        return x.toHexString().compareTo(y.toHexString()) < 0;
    }

    private static SHA256Hash digest(NetworkParameters params, BlockHeader header) {
        return header.powDigest(params.powAlgorithm(), params.powCostsAt(header.id()));
    }

    @Test
    void theKeyIsTheValueTheProofOfWorkCheckComputes() {
        // Mined for real, then checked both ways: the digest carries the leading zero bits the
        // nonce check demands, so the tie-break key and the PoW check are one value, not two.
        for (PowAlgorithm algorithm : PowAlgorithm.values()) {
            BlockHeader unmined = headerWithNonce(0);
            SHA256Hash nonce = Miner.mineNonce(unmined.hash(), DIFFICULTY, algorithm);
            BlockHeader mined = new BlockHeader(unmined.id(), unmined.timestamp(), DIFFICULTY, unmined.numTransactions(),
                unmined.lastBlockHash(), unmined.merkleRoot(), nonce, unmined.stateRoot(), unmined.vote(),
                unmined.supply(), unmined.uncles());

            assertTrue(mined.verifyNonce(algorithm), algorithm + ": the mined header must verify");
            assertTrue(Crypto.checkLeadingZeroBits(mined.powDigest(algorithm, PowCosts.DEFAULT), DIFFICULTY),
                algorithm + ": the digest must carry the leading zero bits verifyNonce demands");
        }
    }

    @Test
    void powDigestFollowsTheAlgorithmAndCostsItIsGiven() {
        BlockHeader header = headerWithNonce(7);

        assertEquals(Crypto.concatHashes(header.hash(), header.nonce(), false, false),
            header.powDigest(PowAlgorithm.SHA256, PowCosts.DEFAULT));
        assertEquals(Crypto.concatHashes(header.hash(), header.nonce(), true, false, PowCosts.DEFAULT),
            header.powDigest(PowAlgorithm.PUFFERFISH2, PowCosts.DEFAULT));
        assertNotEquals(header.powDigest(PowAlgorithm.SHA256, PowCosts.DEFAULT),
            header.powDigest(PowAlgorithm.PUFFERFISH2, PowCosts.DEFAULT));
        assertNotEquals(header.powDigest(PowAlgorithm.PUFFERFISH2, PowCosts.DEFAULT),
            header.powDigest(PowAlgorithm.PUFFERFISH2, new PowCosts(0, 9)),
            "the costs are part of the digest");
    }

    @Test
    void theNonceAloneDecidesTheTieBetweenTwoSolutionsOfOneHeader() {
        // Same committed content, so the same hash(): a key that were a function of the hash could
        // not tell them apart. The digest can, and exactly one of the two wins.
        BlockHeader a = headerWithNonce(1);
        BlockHeader b = headerWithNonce(2);
        assertEquals(a.hash(), b.hash());

        assertNotEquals(ReorgSupport.tipWinsTie(SHA, a, b), ReorgSupport.tipWinsTie(SHA, b, a),
            "exactly one of two distinct digests wins, whichever side is asked");
        boolean aWins = Crypto.concatHashes(a.hash(), a.nonce(), false, false).toHexString()
            .compareTo(Crypto.concatHashes(b.hash(), b.nonce(), false, false).toHexString()) < 0;
        assertEquals(aWins, ReorgSupport.tipWinsTie(SHA, a, b), "the smaller digest wins");
    }

    @Test
    void aTipNeverBeatsItself() {
        BlockHeader tip = headerWithNonce(3);
        assertFalse(ReorgSupport.tipWinsTie(SHA, tip, tip));
    }

    @Test
    void theForkChoiceReadsOwnWorkThenTheDigestAndNamesOneWinner() {
        BlockHeader a = headerWithNonce(1);
        BlockHeader b = headerWithNonce(2);
        BlockHeader small = ReorgSupport.tipWinsTie(SHA, a, b) ? a : b;
        BlockHeader large = small == a ? b : a;
        assertBeats(11, large, 10, small, "one more unit of work wins against the better digest");
        assertBeats(11, small, 10, large, "and with it");
        assertBeats(10, small, 10, large, "at equal work the digest decides");
        BigInteger ten = BigInteger.TEN;
        assertFalse(ReorgSupport.wins(SHA, ten, small, ten, small), "a branch does not beat itself");
    }

    /** {@code winner} beats {@code loser} and not the other way round: both nodes read one verdict. */
    private static void assertBeats(long work, BlockHeader winner, long otherWork, BlockHeader loser, String why) {
        BigInteger w = BigInteger.valueOf(work);
        BigInteger o = BigInteger.valueOf(otherWork);
        assertTrue(ReorgSupport.wins(SHA, w, winner, o, loser), why);
        assertFalse(ReorgSupport.wins(SHA, o, loser, w, winner), why + ", asked from the other side");
    }

    @Test
    void theGateWeighsOurOwnBranchFromTheForkUp() {
        AdversarialChain chain = AdversarialChain.testnet().build();
        chain.extendBy(5);
        ChainEngine engine = chain.engine();
        SHA256Hash ours = digest(chain.params(), engine.tipHeader());
        BlockHeader better = null;
        BlockHeader worse = null;
        for (long i = 0; better == null || worse == null; i++) {
            BlockHeader candidate = headerWithNonce(i);
            if (smaller(digest(chain.params(), candidate), ours)) {
                better = candidate;
            } else {
                worse = candidate;
            }
        }
        BigInteger threeBlocks = ReorgSupport.localWorkAboveFork(engine, 3);
        assertEquals(BigInteger.TWO.pow(chain.engine().headerAt(6).difficulty()).multiply(BigInteger.valueOf(3)), threeBlocks);
        BigInteger more = threeBlocks.add(BigInteger.ONE);
        BigInteger less = threeBlocks.subtract(BigInteger.ONE);
        assertTrue(ReorgSupport.headersWin(engine, 3, more, worse), "one unit more");
        assertFalse(ReorgSupport.headersWin(engine, 3, less, better), "one unit less");
        assertTrue(ReorgSupport.headersWin(engine, 3, threeBlocks, better), "equal, and the better digest");
        assertFalse(ReorgSupport.headersWin(engine, 3, threeBlocks, worse), "equal, and the worse one");
        assertTrue(ReorgSupport.headersWin(engine, engine.height(), BigInteger.ONE, worse), "any block extends our tip");
    }

    @Test
    void digestsAreOrderedAsUnsignedValues() {
        // SHA256Hash.compareTo is the signed byte order, under which a digest starting 0x80..0xFF
        // sorts BEFORE one starting 0x00..0x7F. The tie-break must be the unsigned order: two
        // implementations that disagree on this fork the chain.
        BlockHeader low = null;
        BlockHeader high = null;
        for (long i = 0; low == null || high == null; i++) {
            BlockHeader candidate = headerWithNonce(i);
            int first = digest(SHA, candidate).raw()[0] & 0xFF;
            if (first < 0x80 && low == null) {
                low = candidate;
            } else if (first >= 0x80 && high == null) {
                high = candidate;
            }
        }
        assertTrue(ReorgSupport.tipWinsTie(SHA, low, high), "0x00..0x7F must beat 0x80..0xFF");
        assertFalse(ReorgSupport.tipWinsTie(SHA, high, low));
    }

    @Test
    void theTieIsOrderedByTheChainsOwnPowAlgorithm() {
        // Find two nonces whose SHA-256 order and Pufferfish2 order disagree, then require the
        // verdict to follow the algorithm of the parameters it is asked under.
        BlockHeader a = null;
        BlockHeader b = null;
        for (long i = 1; a == null; i++) {
            BlockHeader x = headerWithNonce(i);
            BlockHeader y = headerWithNonce(i + 1_000);
            boolean shaFavoursX = digest(SHA, x).toHexString().compareTo(digest(SHA, y).toHexString()) < 0;
            boolean pufferfishFavoursX =
                digest(PUFFERFISH, x).toHexString().compareTo(digest(PUFFERFISH, y).toHexString()) < 0;
            if (shaFavoursX != pufferfishFavoursX) {
                a = x;
                b = y;
            }
        }
        assertEquals(digest(SHA, a).toHexString().compareTo(digest(SHA, b).toHexString()) < 0,
            ReorgSupport.tipWinsTie(SHA, a, b));
        assertEquals(digest(PUFFERFISH, a).toHexString().compareTo(digest(PUFFERFISH, b).toHexString()) < 0,
            ReorgSupport.tipWinsTie(PUFFERFISH, a, b));
        assertNotEquals(ReorgSupport.tipWinsTie(SHA, a, b), ReorgSupport.tipWinsTie(PUFFERFISH, a, b));
    }

    @Test
    void theTieIsOrderedUnderTheCostsInForceAtEachHeadersOwnHeight() {
        // One header just below the scheduled upgrade, one at it: each digest must be computed under
        // the costs of ITS height, because that is what the PoW check demanded of its nonce. Search
        // for a pair whose verdict differs both from "every header under the genesis costs" and from
        // "every header under the upgraded costs", so a key built on any single cost set fails here.
        BlockHeader below = null;
        BlockHeader atUpgrade = null;
        for (long i = 1; below == null; i++) {
            BlockHeader x = headerAt((int) UPGRADE_HEIGHT - 1, i);
            BlockHeader y = headerAt((int) UPGRADE_HEIGHT, i + 1_000);
            boolean own = smaller(digest(UPGRADING, x), digest(UPGRADING, y));
            boolean allGenesis = smaller(x.powDigest(PowAlgorithm.PUFFERFISH2, PowCosts.DEFAULT),
                y.powDigest(PowAlgorithm.PUFFERFISH2, PowCosts.DEFAULT));
            boolean allUpgraded = smaller(x.powDigest(PowAlgorithm.PUFFERFISH2, UPGRADED_COSTS),
                y.powDigest(PowAlgorithm.PUFFERFISH2, UPGRADED_COSTS));
            if (own != allGenesis && own != allUpgraded) {
                below = x;
                atUpgrade = y;
            }
        }
        assertEquals(PowCosts.DEFAULT, UPGRADING.powCostsAt(below.id()));
        assertEquals(UPGRADED_COSTS, UPGRADING.powCostsAt(atUpgrade.id()));

        boolean belowWins = smaller(digest(UPGRADING, below), digest(UPGRADING, atUpgrade));
        assertEquals(belowWins, ReorgSupport.tipWinsTie(UPGRADING, below, atUpgrade));
        assertEquals(!belowWins, ReorgSupport.tipWinsTie(UPGRADING, atUpgrade, below));
    }
}
