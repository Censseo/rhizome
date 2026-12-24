package rhizome;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.ByteBuffer;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

import rhizome.core.block.Block;
import rhizome.core.block.BlockCodec;
import rhizome.core.block.BlockImpl;
import rhizome.core.block.HeaderCodec;
import rhizome.core.block.UncleRef;
import rhizome.core.block.dto.BlockDto;
import rhizome.core.common.Constants;
import rhizome.crypto.SHA256Hash;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.merkletree.MerkleTree;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.core.transaction.dto.TransactionDto;

/**
 * Regression guard for the decode-time OOM (H1/H2): attacker-controlled count and
 * uncle-difficulty fields must be rejected BEFORE any collection is pre-sized or
 * {@code BigInteger.pow} is called, so a tiny crafted header cannot allocate gigabytes.
 */
class CodecBoundsTest {

    private static byte[] header(int numTransactions, int uncleCountField, Integer singleUncleDifficulty) {
        int records = singleUncleDifficulty != null ? 1 : 0;
        ByteBuffer b = ByteBuffer.allocate(HeaderCodec.FIXED_PREFIX + records * HeaderCodec.UNCLE_SIZE);
        b.putInt(1);                 // id
        b.putLong(0L);               // timestamp
        b.putInt(0);                 // difficulty
        b.putInt(numTransactions);   // numTransactions
        b.put(new byte[32]);         // lastBlockHash
        b.put(new byte[32]);         // merkleRoot
        b.put(new byte[32]);         // nonce
        b.put(new byte[32]);         // stateRoot
        b.putInt(0);                 // vote
        b.putLong(-1L);              // supply (absent)
        b.putInt(uncleCountField);   // uncleCount
        if (singleUncleDifficulty != null) {
            b.put(new byte[32]);            // uncle hash
            b.putInt(singleUncleDifficulty); // uncle difficulty
            b.put(new byte[25]);            // uncle miner
        }
        return b.array();
    }

    @Test
    void wellFormedHeaderDecodes() {
        assertDoesNotThrow(() -> HeaderCodec.decode(header(0, 0, null)));
    }

    /**
     * One malformed prefix field, four decoders, one verdict.
     *
     * <p>The header prefix is byte-identical across HeaderCodec, BlockDto and BlockCodec, but each
     * used to validate it with its own bound set — only HeaderCodec bounded {@code id}, so the same
     * malformed height was rejected on the /headers path and accepted on /submit and on the way
     * into RocksDB. The per-shape tests in this file could not catch that, because each drives one
     * decoder: a suite organised the way the duplication is organised locks the asymmetry in rather
     * than exposing it. This one asserts the decoders agree.
     *
     * <p>A header with no uncles and a block with no transactions and no uncles are the same 156
     * bytes, which is exactly the property being tested, so one buffer drives all three binary
     * paths.
     */
    @Test
    void everyDecoderRejectsTheSameMalformedPrefix() {
        // Offsets into the shared prefix: id(0) timestamp(4) difficulty(12) numTransactions(16)
        // lastBlockHash(20) merkleRoot(52) nonce(84) stateRoot(116) vote(148).
        int[][] malformed = {
            {0, 0}, {0, -1}, {0, Integer.MIN_VALUE},                 // id: a height is positive
            {12, Constants.MAX_DIFFICULTY + 1}, {12, -1},            // difficulty
            {16, Integer.MAX_VALUE}, {16, -1},                       // numTransactions
            {148, 3}, {148, -3}, {148, Integer.MIN_VALUE},           // vote
        };
        for (int[] field : malformed) {
            byte[] bytes = header(0, 0, null);
            ByteBuffer.wrap(bytes).putInt(field[0], field[1]);
            String what = "offset " + field[0] + " = " + field[1];

            assertThrows(IllegalArgumentException.class, () -> HeaderCodec.decode(bytes),
                "HeaderCodec must reject " + what);
            assertThrows(IllegalArgumentException.class, () -> BlockCodec.decode(bytes),
                "BlockCodec must reject " + what + " — same bytes, same verdict");
            assertThrows(IllegalArgumentException.class,
                () -> BlockDto.readFrom(ByteBuffer.wrap(bytes)),
                "BlockDto must reject " + what + " — it is the storage and /submit path");
        }
    }

    @Test
    void aWellFormedPrefixDecodesOnEveryPath() {
        // The negative case above is only meaningful if the same buffer is accepted everywhere.
        byte[] bytes = header(0, 0, null);
        assertDoesNotThrow(() -> HeaderCodec.decode(bytes));
        assertDoesNotThrow(() -> BlockCodec.decode(bytes));
        assertDoesNotThrow(() -> BlockDto.readFrom(ByteBuffer.wrap(bytes)));
    }

    @Test
    void rejectsHugeTransactionCount() {
        assertThrows(IllegalArgumentException.class, () -> HeaderCodec.decode(header(Integer.MAX_VALUE, 0, null)));
        assertThrows(IllegalArgumentException.class, () -> HeaderCodec.decode(header(-1, 0, null)));
    }

    @Test
    void rejectsTrailingBytesAfterHeader() {
        // Single-object decode must consume the whole buffer: a valid header with one extra byte is
        // a non-canonical wire form and must be rejected, not silently accepted (audit L2).
        byte[] wellFormed = header(0, 0, null);
        byte[] withTrailer = java.util.Arrays.copyOf(wellFormed, wellFormed.length + 1);
        assertDoesNotThrow(() -> HeaderCodec.decode(wellFormed));
        assertThrows(IllegalArgumentException.class, () -> HeaderCodec.decode(withTrailer));
    }

    private static byte[] headerWithVote(int vote) {
        byte[] h = header(0, 0, null);
        ByteBuffer.wrap(h).putInt(148, vote); // vote field: after id+ts+diff+numTx + four 32-byte hashes
        return h;
    }

    @Test
    void rejectsOutOfRangeVote() {
        // Canonical votes are 0 (abstain) or ±1/±2 (VoteableParams). An out-of-range wire int must be
        // rejected at decode so it never reaches the vote tally or the header preimage (audit V6e).
        assertDoesNotThrow(() -> HeaderCodec.decode(headerWithVote(0)));
        assertDoesNotThrow(() -> HeaderCodec.decode(headerWithVote(2)));
        assertDoesNotThrow(() -> HeaderCodec.decode(headerWithVote(-2)));
        assertThrows(IllegalArgumentException.class, () -> HeaderCodec.decode(headerWithVote(3)));
        assertThrows(IllegalArgumentException.class, () -> HeaderCodec.decode(headerWithVote(Integer.MIN_VALUE)));
    }

    private static byte[] headerWithSupply(long supply) {
        byte[] h = header(0, 0, null);
        // supply field: right after vote (offset 148, 4 bytes) -> offset 152, 8 bytes.
        ByteBuffer.wrap(h).putLong(152, supply);
        return h;
    }

    @Test
    void rejectsOutOfRangeSupply() {
        // -1 (absent) and any non-negative value round-trip; anything below the sentinel must be
        // rejected before it can reach consensus arithmetic (contracts/wire-format.md #1).
        assertDoesNotThrow(() -> HeaderCodec.decode(headerWithSupply(-1L)));
        assertDoesNotThrow(() -> HeaderCodec.decode(headerWithSupply(0L)));
        assertDoesNotThrow(() -> HeaderCodec.decode(headerWithSupply(Long.MAX_VALUE)));
        assertThrows(IllegalArgumentException.class, () -> HeaderCodec.decode(headerWithSupply(-2L)));
        assertThrows(IllegalArgumentException.class, () -> HeaderCodec.decode(headerWithSupply(Long.MIN_VALUE)));
    }

    @Test
    void everyDecoderRejectsOutOfRangeSupply() {
        // One malformed field, three binary ingress paths, one verdict — the same parity as
        // everyDecoderRejectsTheSameMalformedPrefix, extended to the new field.
        for (long supply : new long[] { -2L, Long.MIN_VALUE }) {
            byte[] bytes = headerWithSupply(supply);
            String what = "supply = " + supply;
            assertThrows(IllegalArgumentException.class, () -> HeaderCodec.decode(bytes),
                "HeaderCodec must reject " + what);
            assertThrows(IllegalArgumentException.class, () -> BlockCodec.decode(bytes),
                "BlockCodec must reject " + what);
            assertThrows(IllegalArgumentException.class,
                () -> BlockDto.readFrom(ByteBuffer.wrap(bytes)),
                "BlockDto must reject " + what);
        }
    }

    @Test
    void rejectsHugeUncleCount() {
        assertThrows(IllegalArgumentException.class, () -> HeaderCodec.decode(header(0, Integer.MAX_VALUE, null)));
        assertThrows(IllegalArgumentException.class, () -> HeaderCodec.decode(header(0, -1, null)));
    }

    @Test
    void rejectsHugeUncleDifficulty() {
        assertThrows(IllegalArgumentException.class, () -> HeaderCodec.decode(header(0, 1, Integer.MAX_VALUE)));
        assertThrows(IllegalArgumentException.class, () -> HeaderCodec.decode(header(0, 1, -1)));
    }

    @Test
    void blockCodecRejectsOutOfRangeUncleDifficulty() {
        // The full-block codec now bounds uncle difficulty like HeaderCodec (codec parity): a valid
        // difficulty round-trips, an out-of-range one is rejected at decode before it could reach
        // BigInteger.TWO.pow in validateUncles.
        assertDoesNotThrow(() -> BlockCodec.decode(BlockCodec.encode(blockWithUncleDifficulty(5))));
        assertThrows(IllegalArgumentException.class,
            () -> BlockCodec.decode(BlockCodec.encode(blockWithUncleDifficulty(Integer.MAX_VALUE))));
        assertThrows(IllegalArgumentException.class,
            () -> BlockCodec.decode(BlockCodec.encode(blockWithUncleDifficulty(-1))));
    }

    private static BlockImpl blockWithUncleDifficulty(int uncleDifficulty) {
        var b = (BlockImpl) BlockImpl.builder().id(2).timestamp(5000).difficulty(4)
            .lastBlockHash(SHA256Hash.empty())
            .uncles(java.util.List.of(new UncleRef(SHA256Hash.random(), uncleDifficulty, PublicAddress.random())))
            .build();
        b.addTransaction(Transaction.of(PublicAddress.random(), new TransactionAmount(50)));
        MerkleTree tree = new MerkleTree();
        tree.setItems(b.transactions());
        b.merkleRoot(tree.getRootHash());
        b.nonce(SHA256Hash.empty());
        return b;
    }

    @Test
    void blockDtoRejectsHugeTransactionCount() {
        ByteBuffer b = ByteBuffer.allocate(BlockDto.BUFFER_SIZE);
        b.putInt(1);                 // id
        b.putLong(0L);               // timestamp
        b.putInt(0);                 // difficulty
        b.putInt(Integer.MAX_VALUE); // numTransactions (poison)
        b.put(new byte[32]);         // lastBlockHash
        b.put(new byte[32]);         // merkleRoot
        b.put(new byte[32]);         // nonce
        b.put(new byte[32]);         // stateRoot
        b.putInt(0);                 // vote
        b.flip();
        assertThrows(IllegalArgumentException.class, () -> BlockDto.readFrom(b));
        // Sanity: the constant the bound uses is the consensus tx cap.
        assertThrows(IllegalArgumentException.class,
            () -> HeaderCodec.decode(header(Constants.MAX_TRANSACTIONS_PER_BLOCK + 1, 0, null)));
    }

    // ---- JSON-decode parity with the binary codecs (audit F5, F1) ----

    /** A minimal valid JSON block, produced by the block's own toJson so every required key exists. */
    private static JSONObject jsonBlock() {
        var b = (BlockImpl) BlockImpl.builder().id(2).timestamp(5000).difficulty(4)
            .lastBlockHash(SHA256Hash.empty()).build();
        b.addTransaction(Transaction.of(PublicAddress.random(), new TransactionAmount(50)));
        MerkleTree tree = new MerkleTree();
        tree.setItems(b.transactions());
        b.merkleRoot(tree.getRootHash());
        b.nonce(SHA256Hash.empty());
        return b.toJson();
    }

    private static JSONObject uncleJson(int difficulty) {
        return new JSONObject()
            .put("hash", SHA256Hash.random().toHexString())
            .put("difficulty", difficulty)
            .put("miner", PublicAddress.random().toHexString());
    }

    @Test
    void boxReceiptCodecRoundTripsAndRejectsGarbage() {
        // The persisted form of a block's box receipts (audit F7): an exact round-trip, and a
        // corrupt count rejected before any allocation — the same guard as the box journal codec.
        java.util.List<rhizome.core.box.BoxProcessor.BoxReceipt> receipts = java.util.List.of(
            new rhizome.core.box.BoxProcessor.BoxReceipt(
                rhizome.core.transaction.TransactionKind.BOX_CREATE, 5000, 0, 0),
            new rhizome.core.box.BoxProcessor.BoxReceipt(
                rhizome.core.transaction.TransactionKind.BOX_COLLECT, 0, 42, 7));
        org.junit.jupiter.api.Assertions.assertEquals(receipts,
            rhizome.core.box.BoxReceiptCodec.decode(rhizome.core.box.BoxReceiptCodec.encode(receipts)));
        // count = 2 but no records follow: rejected, not new ArrayList on a bogus count.
        assertThrows(IllegalStateException.class,
            () -> rhizome.core.box.BoxReceiptCodec.decode(new byte[] {0, 0, 0, 2, 0}));
    }

    @Test
    void blockFromJsonEnforcesBinaryCodecBounds() {
        // The JSON decode path must reject exactly what BlockDto/HeaderCodec/BlockCodec reject on
        // the wire, so a JSON-sourced block cannot carry fields a binary peer never accepts.
        JSONObject base = jsonBlock();
        assertDoesNotThrow(() -> Block.of(new JSONObject(base.toString())));

        // difficulty in [0, MAX_DIFFICULTY], as BlockDto.readFrom enforces.
        JSONObject badDifficulty = new JSONObject(base.toString());
        badDifficulty.put("difficulty", Constants.MAX_DIFFICULTY + 1);
        assertThrows(IllegalArgumentException.class, () -> Block.of(badDifficulty));
        JSONObject negativeDifficulty = new JSONObject(base.toString());
        negativeDifficulty.put("difficulty", -1);
        assertThrows(IllegalArgumentException.class, () -> Block.of(negativeDifficulty));

        // vote: 0 (abstain) or ±paramId only — the same canonical rule as the codecs (audit F1).
        JSONObject badVote = new JSONObject(base.toString());
        badVote.put("vote", 3);
        assertThrows(IllegalArgumentException.class, () -> Block.of(badVote));

        // uncle count capped, as BlockCodec/HeaderCodec cap it.
        JSONObject tooManyUncles = new JSONObject(base.toString());
        JSONArray uncles = new JSONArray();
        for (int i = 0; i < Constants.MAX_UNCLES_PER_BLOCK + 1; i++) {
            uncles.put(uncleJson(1));
        }
        tooManyUncles.put("uncles", uncles);
        assertThrows(IllegalArgumentException.class, () -> Block.of(tooManyUncles));

        // uncle difficulty in [0, MAX_DIFFICULTY].
        JSONObject badUncleDifficulty = new JSONObject(base.toString());
        badUncleDifficulty.put("uncles",
            new JSONArray().put(uncleJson(Constants.MAX_DIFFICULTY + 1)));
        assertThrows(IllegalArgumentException.class, () -> Block.of(badUncleDifficulty));

        // A single in-range uncle still decodes.
        JSONObject oneUncle = new JSONObject(base.toString());
        oneUncle.put("uncles", new JSONArray().put(uncleJson(5)));
        assertDoesNotThrow(() -> Block.of(oneUncle));
    }

    @Test
    void transactionFromJsonEnforcesPayloadCap() {
        // TransactionDto.readFrom caps payloads at MAX_DATA; the JSON path must match (audit F5).
        JSONObject tx = new JSONObject()
            .put("to", "00".repeat(25))
            .put("amount", 1L)
            .put("timestamp", "1")
            .put("fee", 0L)
            .put("from", "00".repeat(25))
            .put("signingKey", "00".repeat(32))
            .put("signature", "00".repeat(64))
            .put("kind", "CALL")
            .put("gasLimit", 1L)
            .put("gasPrice", 1L)
            .put("data", "00".repeat(TransactionDto.MAX_DATA + 1));
        assertThrows(IllegalArgumentException.class, () -> Transaction.of(tx));
        // Exactly at the cap passes the bound.
        tx.put("data", "00".repeat(TransactionDto.MAX_DATA));
        assertDoesNotThrow(() -> Transaction.of(tx));
    }

    /**
     * CODEC-10 — Attach unsigned bytes to a transfer through the JSON form. A transfer's wire form
     * and signed preimage hold no {@code data}, gas limit or gas price, so a JSON body that names
     * {@code "kind":"TRANSFER"} and adds them smuggles up to 128 KiB past the binary decoder's
     * canonicality, and anyone can attach them to somebody else's signed transfer without breaking
     * its signature. The JSON decoder refuses all three, and each other kind keeps carrying them.
     */
    @Test
    void transactionFromJsonRefusesDataAndGasOnATransfer() {
        JSONObject transfer = new JSONObject()
            .put("to", "00".repeat(25))
            .put("amount", 1L)
            .put("timestamp", "1")
            .put("fee", 0L)
            .put("from", "00".repeat(25))
            .put("signingKey", "00".repeat(32))
            .put("signature", "00".repeat(64))
            .put("kind", "TRANSFER");
        // Naming the default kind with no payload is the same transaction as naming nothing.
        assertDoesNotThrow(() -> Transaction.of(transfer));
        assertDoesNotThrow(() -> Transaction.of(new JSONObject(transfer.toString())
            .put("gasLimit", 0L).put("gasPrice", 0L).put("data", "")));

        for (var smuggled : new JSONObject[] {
                new JSONObject(transfer.toString()).put("data", "00"),
                new JSONObject(transfer.toString()).put("data", "00".repeat(TransactionDto.MAX_DATA)),
                new JSONObject(transfer.toString()).put("gasLimit", 1L),
                new JSONObject(transfer.toString()).put("gasPrice", 1L)}) {
            assertThrows(IllegalArgumentException.class, () -> Transaction.of(smuggled));
        }

        // Every other kind still carries its payload and gas fields.
        var call = new JSONObject(transfer.toString())
            .put("kind", "CALL").put("gasLimit", 1L).put("gasPrice", 1L).put("data", "00");
        assertDoesNotThrow(() -> Transaction.of(call));
    }

    /** A payload-bearing body: every field {@code fromJson} reads is present, in canonical form. */
    private static JSONObject callBody() {
        return new JSONObject()
            .put("to", "00".repeat(25))
            .put("amount", 1L)
            .put("timestamp", "1")
            .put("fee", 0L)
            .put("accountNonce", 1L)
            .put("from", "00".repeat(25))
            .put("signingKey", "00".repeat(32))
            .put("signature", "00".repeat(64))
            .put("kind", "CALL")
            .put("gasLimit", 1L)
            .put("gasPrice", 1L)
            .put("data", "00");
    }

    /** A bare JSON token written verbatim: org.json's own writer would print 1.0d as {@code 1}. */
    private static org.json.JSONString literal(String token) {
        return () -> token;
    }

    /** What the node sees: the body as text, parsed back, so a number is read as a client's literal is. */
    private static JSONObject wire(JSONObject body) {
        return new JSONObject(body.toString());
    }

    /**
     * CODEC-11 — Smuggle a different quantity than the one signed through the JSON form: org.json
     * hands back a {@code BigInteger} for a decimal above {@code Long.MAX_VALUE} whose
     * {@code longValue()} wraps (2^64 + 5 reads as 5, so the signature still verifies), and
     * {@code optLong} reads a non-numeric string as the default (a nonce or gas price of "abc" is 0).
     * Every 64-bit field is a JSON integer or a decimal string in [0, 2^63 - 1], and anything else —
     * past the range, negative, non-numeric, a float, a boolean, a null — is refused. Both accepted
     * forms read the same value.
     */
    @Test
    void transactionFromJsonReadsEveryQuantityStrictly() {
        BigInteger past = BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE);
        BigInteger wraps = BigInteger.ONE.shiftLeft(64).add(BigInteger.valueOf(5)); // longValue() == 5
        for (String field : new String[] {"timestamp", "amount", "fee", "accountNonce", "gasLimit", "gasPrice"}) {
            for (Object bad : new Object[] {
                    past, past.toString(), wraps, wraps.toString(),
                    -1L, "-1", "-0",
                    "abc", "", " 1", "+1", "1e3", "0x10", "\u0663",
                    1.5d, literal("1.0"), literal("1E3"), literal("1e20"), "1.5", "1.0",
                    true, JSONObject.NULL, new JSONArray(), new JSONObject()}) {
                JSONObject body = wire(callBody().put(field, bad));
                assertThrows(IllegalArgumentException.class, () -> Transaction.of(body), field + " = " + bad);
            }

            Transaction asNumber = Transaction.of(wire(callBody().put(field, Long.MAX_VALUE)));
            Transaction asString = Transaction.of(wire(callBody().put(field, Long.toString(Long.MAX_VALUE))));
            assertEquals(Long.toString(Long.MAX_VALUE), String.valueOf(asNumber.toJson().get(field)), field);
            assertEquals(Long.toString(Long.MAX_VALUE), String.valueOf(asString.toJson().get(field)), field);
            assertEquals("0", String.valueOf(Transaction.of(wire(callBody().put(field, "0"))).toJson().get(field)), field);
        }

        // chainId is 32 bits wide: 2^32 + 1 used to wrap to 1, "abc" to 0, and neither is a chain id.
        for (Object bad : new Object[] {4_294_967_297L, "4294967297", 2_147_483_648L, "abc", -1L, 1.5d, true}) {
            JSONObject body = wire(callBody().put("chainId", bad));
            assertThrows(IllegalArgumentException.class, () -> Transaction.of(body), "chainId = " + bad);
        }
        assertEquals(7, Transaction.of(wire(callBody().put("chainId", "7"))).chainId());
        assertEquals(Integer.MAX_VALUE, Transaction.of(wire(callBody().put("chainId", Integer.MAX_VALUE))).chainId());

        // An absent optional field is still zero; an absent required one is still the JSONException.
        for (String optional : new String[] {"accountNonce", "chainId", "gasLimit", "gasPrice"}) {
            JSONObject body = callBody();
            body.remove(optional);
            Transaction read = Transaction.of(wire(body));
            assertEquals("0", String.valueOf(read.toJson().get(optional)), optional);
        }
        for (String required : new String[] {"timestamp", "fee", "amount"}) {
            JSONObject body = callBody();
            body.remove(required);
            assertThrows(org.json.JSONException.class, () -> Transaction.of(wire(body)), required);
        }
    }

    /**
     * CODEC-11 — The cheap judgements run before the expensive decode: a body that names a kind
     * and carries a payload is refused on its raw strings, so 256 KiB of hex is never decoded to
     * find out. The refusal names the rule it applied, which a hex decoder tripping first would not.
     */
    @Test
    void transactionFromJsonJudgesTheKindAndThePayloadLengthBeforeDecodingTheHex() {
        // Not hex at all: the decoder would reject it, so the message tells which gate answered.
        String junk = "ZZ".repeat(TransactionDto.MAX_DATA + 1);

        var transferWithJunk = wire(callBody().put("kind", "TRANSFER").put("gasLimit", 0L).put("gasPrice", 0L)
            .put("data", "ZZ"));
        assertThrowsMessage("carries no data or gas", () -> Transaction.of(transferWithJunk));

        var gassedTransferWithJunk = wire(callBody().put("kind", "TRANSFER").put("data", junk));
        assertThrowsMessage("carries no data or gas", () -> Transaction.of(gassedTransferWithJunk));

        var unknownKindWithJunk = wire(callBody().put("kind", "NOPE").put("data", junk));
        assertThrowsMessage("NOPE", () -> Transaction.of(unknownKindWithJunk));

        var overlong = wire(callBody().put("data", junk));
        assertThrowsMessage("contract data length out of range", () -> Transaction.of(overlong));

        var atTheCap = wire(callBody().put("data", "00".repeat(TransactionDto.MAX_DATA)));
        assertEquals(TransactionDto.MAX_DATA, Transaction.of(atTheCap).data().length);
    }

    private static void assertThrowsMessage(String expected, org.junit.jupiter.api.function.Executable decode) {
        var e = assertThrows(IllegalArgumentException.class, decode);
        assertTrue(e.getMessage().contains(expected), () -> "refused for another reason: " + e.getMessage());
    }

    /**
     * CODEC-09 — Relay-malleate a coinbase or rent-collection transaction: its signature and signing
     * key bytes are not hashed into the txid, so non-zero junk there mints unlimited wire twins.
     */
    @Test
    void selfAuthorizedTransactionsMustCarryZeroSignatureAndKeyBytes() {
        byte[] coinbase = rhizome.core.transaction.Transaction
            .of(rhizome.core.ledger.PublicAddress.random(), new rhizome.core.transaction.TransactionAmount(5))
            .serialize().toBuffer();
        TransactionDto.fromBuffer(coinbase); // clean encoding still decodes
        byte[] junkSig = coinbase.clone();
        junkSig[1] = 1; // first signature byte (scheme byte is offset 0)
        assertThrows(IllegalArgumentException.class, () -> TransactionDto.fromBuffer(junkSig));
        byte[] junkKey = coinbase.clone();
        junkKey[1 + 64] = 1; // first signing-key byte
        assertThrows(IllegalArgumentException.class, () -> TransactionDto.fromBuffer(junkKey));

        byte[] collect = rhizome.core.transaction.TransactionImpl.builder()
            .kind(rhizome.core.transaction.TransactionKind.BOX_COLLECT)
            .from(rhizome.core.ledger.PublicAddress.empty()).to(rhizome.core.ledger.PublicAddress.random())
            .amount(new rhizome.core.transaction.TransactionAmount(0))
            .fee(new rhizome.core.transaction.TransactionAmount(0))
            .data(new byte[32]).build().serialize().toBuffer();
        TransactionDto.fromBuffer(collect);
        byte[] collectJunkKey = collect.clone();
        collectJunkKey[1 + 64] = 1;
        assertThrows(IllegalArgumentException.class, () -> TransactionDto.fromBuffer(collectJunkKey));
    }

    private static rhizome.core.transaction.TransactionImpl collect(
            rhizome.crypto.SignatureScheme scheme, byte[] commitment) {
        return rhizome.core.transaction.TransactionImpl.builder()
            .kind(rhizome.core.transaction.TransactionKind.BOX_COLLECT)
            .from(PublicAddress.empty()).to(PublicAddress.of(new byte[PublicAddress.SIZE]))
            .amount(new TransactionAmount(0))
            .fee(new TransactionAmount(0))
            .timestamp(1000L)
            .scheme(scheme).pqCommitment(commitment)
            .data(new byte[32]).build();
    }

    private static Block blockOf(Transaction collect) {
        var b = (BlockImpl) BlockImpl.builder().id(2).timestamp(5000).difficulty(4)
            .lastBlockHash(SHA256Hash.empty()).build();
        b.addTransaction(Transaction.of(PublicAddress.random(), new TransactionAmount(50)));
        b.addTransaction(collect);
        MerkleTree tree = new MerkleTree();
        tree.setItems(b.transactions());
        b.merkleRoot(tree.getRootHash());
        b.nonce(SHA256Hash.empty());
        return b;
    }

    /**
     * CODEC-09 — Re-encode a rent-collection transaction under the post-quantum scheme with 32
     * arbitrary commitment bytes. Neither is in the txid, the Merkle leaf or the block hash and the
     * derived sender stays the empty address, so the twin validates wherever the original does while
     * adding up to 32 bytes per collect to what a node stores and serves. Every decoder must refuse
     * the twin; the same logical transaction has exactly one wire form.
     */
    @Test
    void boxCollectMustUseTheDefaultSchemeOnEveryDecoder() throws java.io.IOException {
        byte[] commitment = new byte[rhizome.crypto.SignatureScheme.COMMITMENT_SIZE];
        java.util.Arrays.fill(commitment, (byte) 0x5a);
        var clean = collect(rhizome.crypto.SignatureScheme.ED25519, null);
        var twin = collect(rhizome.crypto.SignatureScheme.ED25519_PQC, commitment);

        // The premise: the twin is indistinguishable to every hash consensus commits to.
        org.junit.jupiter.api.Assertions.assertEquals(clean.hash(), twin.hash());
        org.junit.jupiter.api.Assertions.assertEquals(clean.hashContents(), twin.hashContents());
        org.junit.jupiter.api.Assertions.assertEquals(PublicAddress.empty(), twin.from());
        assertDoesNotThrow(() -> TransactionDto.fromBuffer(clean.serialize().toBuffer()));

        // Binary transaction decoder.
        assertThrows(IllegalArgumentException.class, () -> TransactionDto.fromBuffer(twin.serialize().toBuffer()));

        // Binary block decoders: single block, concatenated blocks, streamed blocks.
        assertDoesNotThrow(() -> BlockCodec.decode(BlockCodec.encode(blockOf(clean))));
        byte[] twinBlock = BlockCodec.encode(blockOf(twin));
        assertThrows(IllegalArgumentException.class, () -> BlockCodec.decode(twinBlock));
        assertThrows(IllegalArgumentException.class, () -> BlockCodec.decodeAll(twinBlock));
        assertThrows(IllegalArgumentException.class, () -> BlockCodec.decodeStreamed(
            new java.io.ByteArrayInputStream(twinBlock), 4, twinBlock.length));

        // JSON transaction and block decoders: the scheme fields are optional on the wire, so the
        // JSON path would otherwise accept what the binary path refuses (CODEC-04 parity).
        assertDoesNotThrow(() -> Transaction.of(clean.toJson()));
        assertThrows(IllegalArgumentException.class, () -> Transaction.of(twin.toJson()));
        assertDoesNotThrow(() -> Block.of(blockOf(clean).toJson()));
        JSONObject twinBlockJson = blockOf(twin).toJson();
        assertThrows(IllegalArgumentException.class, () -> Block.of(twinBlockJson));
    }
}
