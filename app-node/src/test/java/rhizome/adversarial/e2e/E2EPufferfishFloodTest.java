package rhizome.adversarial.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import rhizome.core.block.Block;
import rhizome.core.block.BlockCodec;
import rhizome.core.block.BlockImpl;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.blockchain.SupplyStamp;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.merkletree.MerkleTree;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.crypto.SHA256Hash;
import rhizome.node.RhizomeNode;

/**
 * End-to-end proof that flooding a real {@link TestNetwork#PUFFERFISH} node's {@code /submit}
 * route stays cheap and safe, whichever side of the PoW gate a flood of forged blocks lands on --
 * the Pufferfish2 twin of {@code E2EEmissionCurveTest
 * #floodingSubmitWithInvalidPowBlocksThatReachTheNegativeCurveBranchLeavesTheNodeHealthy}, but the
 * subject here is the memory-hard PoW gate itself rather than the curve evaluation behind it.
 */
class E2EPufferfishFloodTest {

    @TempDir
    Path tempDir;

    /**
     * A structurally plausible next block whose {@code lastBlockHash} does not name {@code node}'s
     * real tip -- refused at {@code ChainEngine.addBlock}'s parent-linkage check, the cheapest
     * post-checkpoint structural gate, strictly before the difficulty, supply, merkle-root and
     * account-nonce checks that follow it, and long before {@code block.verifyNonce} ever runs
     * (WHITEPAPER §3.5's DoS-armor ordering). Every other field is left as cheap and unremarkable
     * as possible: this candidate never needs to survive past the very first structural gate.
     */
    private static BlockImpl blockWithWrongParentLink(RhizomeNode node, PublicAddress miner) {
        long height = node.engine().height() + 1;
        BlockImpl block = (BlockImpl) BlockImpl.builder()
            .id((int) height)
            .timestamp(node.engine().nextBlockTimestamp(System.currentTimeMillis()))
            .difficulty(node.engine().difficulty())
            .lastBlockHash(SHA256Hash.random()) // wrong parent link -- never the real tip
            .build();
        block.addTransaction(Transaction.of(miner, new TransactionAmount(1L)));
        MerkleTree tree = new MerkleTree();
        tree.setItems(block.transactions());
        block.merkleRoot(tree.getRootHash());
        block.nonce(SHA256Hash.random());
        return block;
    }

    /**
     * A block that is honest in every field {@code ChainEngine.addBlock} checks BEFORE proof of
     * work -- correct id, parent link, timestamp, difficulty, committed supply, merkle root and
     * account nonces -- so it genuinely reaches, and is refused by, the real Pufferfish2 PoW gate
     * itself rather than any cheaper check ahead of it.
     *
     * <p>A uniformly random nonce has a real, non-negligible chance of accidentally satisfying this
     * profile's low test difficulty by luck alone (the same hazard {@code ChainEngineTest
     * #rejectsBadMerkleAndBadPow} documents and works around) -- so this draws fresh random nonces
     * until the candidate is PROVABLY invalid under a real, independent {@code verifyNonce} check,
     * making the "never accepted" assertion below deterministic rather than merely likely.
     */
    private static BlockImpl blockWithWrongNonce(RhizomeNode node, PublicAddress miner) {
        NetworkParameters params = node.engine().params();
        long height = node.engine().height() + 1;
        long parentSupply = node.engine().headerAt(node.engine().height()).supply();
        long honestReward = parentSupply == BlockImpl.SUPPLY_ABSENT
            ? params.miningReward(height)
            : params.miningReward(height, parentSupply);
        BlockImpl block = (BlockImpl) BlockImpl.builder()
            .id((int) height)
            .timestamp(node.engine().nextBlockTimestamp(System.currentTimeMillis()))
            .difficulty(node.engine().difficulty())
            .lastBlockHash(node.engine().tipHash())
            .supply(SupplyStamp.next(node.engine(), height, node.engine().difficulty()))
            .build();
        block.addTransaction(Transaction.of(miner, new TransactionAmount(honestReward)));
        MerkleTree tree = new MerkleTree();
        tree.setItems(block.transactions());
        block.merkleRoot(tree.getRootHash());
        node.engine().stampStateRoot(block);
        do {
            block.nonce(SHA256Hash.random()); // deliberately NOT real proof of work
        } while (block.verifyNonce(params.powAlgorithm(), params.powCostsAt(height)));
        return block;
    }

    private static long median(List<Long> samples) {
        List<Long> sorted = new ArrayList<>(samples);
        Collections.sort(sorted);
        return sorted.get(sorted.size() / 2);
    }

    /**
     * E2E-90 -- Flood a real Pufferfish2 node's {@code /submit} route two ways.
     *
     * <p>The first arm's candidates ({@link #blockWithWrongParentLink}) are cheaply rejectable
     * BEFORE the block's own PoW is ever checked. Verified in the code: {@code ChainEngine.addBlock}
     * checks parent linkage, timestamps, difficulty, committed supply and the merkle root -- all
     * cheap, header/structural comparisons -- strictly before {@code block.verifyNonce} ever runs
     * (WHITEPAPER §3.5's DoS-armor ordering), so none of this arm's memory-hard Pufferfish2 hashing
     * is ever paid for. Two things show it. Each refusal names its gate: the answer is
     * {@code INVALID_LASTBLOCK_HASH}, where a node that checked the proof of work first would say
     * {@code INVALID_NONCE} for 15 of 16 random nonces at this difficulty. And the median cost of
     * such a refusal stays under half of what one real Pufferfish2 hash costs, measured on fresh
     * inputs on THIS run rather than against a fixed millisecond constant, so the bound holds across
     * hardware and shared-box load. Requests the submit throttle answers 429 never reach validation
     * and are left out of both.
     *
     * <p>The second arm's candidates ({@link #blockWithWrongNonce}) are honest in every CHEAP
     * field -- correct parent link, timestamp, difficulty, supply, merkle root -- and differ only in
     * a provably-unmined nonce, so each one reaches the PoW gate and is refused there
     * ({@code INVALID_NONCE}). It does not measure what the gate costs: the node runs in this JVM
     * and shares its PoW cache, and the fixture has already hashed each candidate to prove it
     * invalid.
     *
     * <p>Neither arm ever advances the chain or leaves the node degraded, and -- the positive
     * control -- a genuinely mined block is still accepted afterward and the tip advances normally,
     * proving the flood left the real mining/validation path intact rather than merely idle. Class
     * A1: an ordinary HTTP client submitting arbitrary bytes to a public route, at scale.
     */
    @Test
    void floodingSubmitWithCheapAndPowInvalidPufferfishBlocksLeavesTheNodeHealthyAndStillAbleToMine()
            throws Exception {
        try (TestNetwork network = new TestNetwork(tempDir)) {
            RhizomeNode node = network.node("victim").params(TestNetwork.PUFFERFISH).start();
            int port = node.apiPort();
            long heightBefore = node.engine().height();

            // ---- Arm 1: cheaply rejectable before PoW is ever checked. ----
            int cheapFloodSize = 100;
            int cheapAccepted = 0;
            // A request the node's submit throttle answers 429 never reaches validation, and the node
            // keeps its connection open for a second after such an answer (a refused body is dropped
            // with the connection, not read). This client reads to the close, so a throttled request
            // would add that second to the wall clock: it says nothing about the cheap rejection path,
            // so it is left out. Only the requests that reached validation are timed.
            List<Long> cheapNanos = new ArrayList<>();
            for (int i = 0; i < cheapFloodSize; i++) {
                BlockImpl candidate = blockWithWrongParentLink(node, PublicAddress.random());
                long requestStart = System.nanoTime();
                var response = RawHttp.post(port, "/submit", Map.of(), BlockCodec.encode(candidate));
                if (response.status() == 429) {
                    continue;
                }
                cheapNanos.add(System.nanoTime() - requestStart);
                // The gate that refused is named: with a random nonce at this difficulty, a node that
                // checked the proof of work first would answer INVALID_NONCE for 15 candidates in 16.
                assertTrue(response.body().contains("INVALID_LASTBLOCK_HASH"),
                    "a wrong-parent block must be refused by the parent-link gate, got "
                        + response.status() + " " + response.body());
                if (response.status() == 200) {
                    cheapAccepted++;
                }
            }
            assertTrue(cheapNanos.size() >= 10, "only " + cheapNanos.size() + " of " + cheapFloodSize
                + " cheap candidates got past the submit throttle: too few to say anything");
            assertEquals(0, cheapAccepted,
                "no wrong-parent-link block should ever be accepted");
            assertEquals(heightBefore, node.engine().height(),
                "the cheap-reject flood must not have advanced the chain");
            assertFalse(node.engine().isDegraded(),
                "flooding the cheap pre-PoW rejection path must not degrade the node");

            // ---- Arm 2: reaches the real PoW gate, refused there on a provably wrong nonce. ----
            int powFloodSize = 5;
            int powAccepted = 0;
            int powReached = 0;
            // Arm 1 can leave the submit throttle drained, and a request it answers 429 never reaches
            // the PoW gate, so the arm goes on until powFloodSize candidates got through. The bucket
            // refills with time, not with attempts, and a 429 comes back in milliseconds on a fast
            // machine: the loop is therefore bounded by a deadline and pauses after each 429.
            long powDeadline = System.currentTimeMillis() + TestNetwork.PATIENCE_MS;
            while (powReached < powFloodSize) {
                assertTrue(System.currentTimeMillis() < powDeadline, "the submit throttle never let "
                    + powFloodSize + " wrong-nonce blocks through to the PoW gate within "
                    + TestNetwork.PATIENCE_MS + " ms");
                BlockImpl candidate = blockWithWrongNonce(node, PublicAddress.random());
                var response = RawHttp.post(port, "/submit", Map.of(), BlockCodec.encode(candidate));
                if (response.status() == 429) {
                    Thread.sleep(50);
                    continue;
                }
                powReached++;
                assertTrue(response.body().contains("INVALID_NONCE"),
                    "a wrong-nonce block must be refused by the PoW gate itself, got " + response.status()
                        + " " + response.body());
                if (response.status() == 200) {
                    powAccepted++;
                }
            }
            assertEquals(0, powAccepted,
                "no wrong-nonce block should ever be accepted, no matter how many times the real "
                    + "Pufferfish2 PoW gate is genuinely reached and evaluated underneath it");
            assertEquals(heightBefore, node.engine().height(),
                "the wrong-nonce flood must not have advanced the chain");
            assertFalse(node.engine().isDegraded(),
                "flooding the real PoW gate with wrong nonces must not degrade the node");

            // The discriminating assertion on cost: what one real Pufferfish2 hash costs on THIS run,
            // measured here on fresh inputs, against what a cheap rejection cost. Arm 2 cannot give
            // that figure: this node runs in the test's own process and shares its PoW cache, and
            // blockWithWrongNonce has already hashed each candidate to prove it invalid, so the node
            // answers those from the cache. Arm 1's candidates are never hashed here, so a node that
            // hashed them would pay the full price for each. Medians, so one slow request (a
            // collection, a disk stall) decides nothing.
            NetworkParameters params = node.engine().params();
            BlockImpl probe = blockWithWrongNonce(node, PublicAddress.random());
            List<Long> hashNanos = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                probe.nonce(SHA256Hash.random());
                long hashStart = System.nanoTime();
                probe.verifyNonce(params.powAlgorithm(), params.powCostsAt(probe.id()));
                hashNanos.add(System.nanoTime() - hashStart);
            }
            double hashMillis = median(hashNanos) / 1e6;
            double cheapMillis = median(cheapNanos) / 1e6;
            assertTrue(hashMillis >= 1.0,
                "a real Pufferfish2 hash measured " + hashMillis + "ms on this run, suspiciously "
                    + "small to calibrate the cheap arm against -- it should not be free");
            assertTrue(cheapMillis < hashMillis / 2,
                "a cheaply-rejectable block took " + cheapMillis + "ms at the median, not comfortably "
                    + "under half of the " + hashMillis + "ms one real Pufferfish2 hash costs on this "
                    + "run -- the cheap rejection path may be paying for PoW it should never reach");

            // Positive control: the node still does real, honest work -- and real PoW -- after both floods.
            Block honest = E2EFixtures.mint(node, PublicAddress.random());
            assertEquals(heightBefore + 1, node.engine().height());
            assertEquals(honest.hash(), node.engine().headerAt(node.engine().height()).hash());
            assertFalse(node.engine().isDegraded());
        }
    }
}
