package rhizome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static rhizome.crypto.Crypto.generateKeyPairTyped;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.junit.jupiter.api.Test;

import rhizome.core.block.Block;
import rhizome.core.block.BlockImpl;
import rhizome.core.blockchain.ContractProcessor;
import rhizome.core.blockchain.Executor;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.blockchain.SignatureVerifier;
import rhizome.core.box.Box;
import rhizome.core.box.BoxPayload;
import rhizome.core.box.BoxProcessor;
import rhizome.core.box.BoxRegister;
import rhizome.core.box.DefaultBoxProcessor;
import rhizome.core.box.InMemoryBoxStore;
import rhizome.core.box.ScanPredicate;
import rhizome.core.token.DefaultTokenProcessor;
import rhizome.core.token.InMemoryTokenStore;
import rhizome.core.token.TokenBalanceKey;
import rhizome.core.token.TokenId;
import rhizome.core.token.TokenMeta;
import rhizome.core.token.TokenPayload;
import rhizome.core.token.TokenProcessor;
import rhizome.crypto.PrivateKey;
import rhizome.crypto.PublicKey;
import rhizome.crypto.SHA256Hash;
import rhizome.core.ledger.InMemoryLedger;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.AccountView;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.mempool.MemPool;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.core.transaction.TransactionImpl;
import rhizome.core.transaction.TransactionKind;
import rhizome.core.transaction.dto.TransactionDto;

/**
 * Locks the parity between the two sides of the admission policy: {@link MemPool} admits a
 * transaction exactly when {@link Executor} accepts it in a block, on the boundary
 * transactions — fee exactly at the floor and strictly below it, gas limit exactly at the
 * ceiling, a future nonce — so the two copies of the fee rule ({@code minerRevenue} + the
 * floor condition) can be fused into one policy without either side silently changing. A
 * divergence here means either a pool-admitted transaction would reject every candidate
 * block (production halt) or the pool drops consensus-valid work at the boundary.
 */
class AdmissionParityTest {

    private static final NetworkParameters FLOORED =
        NetworkParameters.testnet().toBuilder().minFee(10L).build();

    /** Pool side: adjustable confirmed state, like MemPoolTest's. */
    private static final class MutableAccounts implements AccountView {
        final Map<PublicAddress, Long> nonces = new HashMap<>();
        final Map<PublicAddress, Long> balances = new HashMap<>();
        long height = Long.MAX_VALUE;
        public long confirmedNextNonce(PublicAddress s) { return nonces.getOrDefault(s, 0L); }
        public long confirmedBalance(PublicAddress s) { return balances.getOrDefault(s, 0L); }
        public boolean senderExists(PublicAddress s) { return balances.containsKey(s); }
        public long confirmedHeight() { return height; }
    }

    private static final class KeyHolder {
        final PublicKey key;
        final PrivateKey priv;
        final PublicAddress address;
        KeyHolder() {
            var pair = generateKeyPairTyped();
            key = pair.publicKey();
            priv = pair.privateKey();
            address = PublicAddress.of(key);
        }
    }

    private static Transaction transfer(KeyHolder sender, NetworkParameters params,
                                        long amount, long fee, long nonce) {
        Transaction t = Transaction.of(sender.address, PublicAddress.random(),
            new TransactionAmount(amount), sender.key, new TransactionAmount(fee),
            1_000L + nonce, params.chainId(), nonce);
        t.sign(sender.priv);
        return t;
    }

    private static Transaction call(KeyHolder sender, NetworkParameters params,
                                    long nonce, long gasLimit, long gasPrice) {
        Transaction t = TransactionImpl.builder()
            .from(sender.address).to(PublicAddress.random())
            .amount(new TransactionAmount(0)).fee(new TransactionAmount(0))
            .chainId(params.chainId()).nonce(nonce).signingKey(sender.key)
            .kind(TransactionKind.CALL)
            .data(new byte[] {1, 2, 3}).gasLimit(gasLimit).gasPrice(gasPrice)
            .build();
        t.sign(sender.priv);
        return t;
    }

    private static Transaction boxCreate(KeyHolder sender, NetworkParameters params, long nonce) {
        Transaction t = TransactionImpl.builder()
            .from(sender.address).to(PublicAddress.random())
            .amount(new TransactionAmount(0)).fee(new TransactionAmount(0))
            .chainId(params.chainId()).nonce(nonce).signingKey(sender.key)
            .kind(TransactionKind.BOX_CREATE)
            .data(new byte[] {1, 2, 3}).gasLimit(5).gasPrice(0)
            .build();
        t.sign(sender.priv);
        return t;
    }

    private static final ContractProcessor CONTRACT_STUB = new ContractProcessor() {
        @Override public void begin() {}
        @Override public ContractResult run(PublicAddress from, TransactionKind kind, PublicAddress to,
                                            byte[] data, long value, long gasLimit, long nonce) {
            return ContractResult.ok(0, new byte[0], null);
        }
        @Override public void commit(long blockHeight) {}
        @Override public void discard() {}
        @Override public void revertBlock(long blockHeight) {}
        @Override public List<ContractReceipt> receipts(long blockHeight) { return List.of(); }
    };

    private static final BoxProcessor BOX_STUB = new BoxProcessor() {
        @Override public void begin() {}
        @Override public BoxResult run(TransactionKind kind, PublicAddress from, PublicAddress to,
                                       long amount, long nonce, byte[] data, long height) {
            return BoxResult.fail(ExecutionStatus.BOX_NOT_FOUND);
        }
        @Override public void commit(long blockHeight) {}
        @Override public void discard() {}
        @Override public void revertBlock(long blockHeight) {}
        @Override public List<BoxReceipt> receipts(long blockHeight) { return List.of(); }
        @Override public Box get(byte[] boxId) { return null; }
        @Override public Box getCommitted(byte[] boxId) { return null; }
        @Override public List<byte[]> collectableBoxIds(long height, int limit) { return List.of(); }
        @Override public List<byte[]> boxIdsByOwner(byte[] owner, byte[] afterId, int limit) { return List.of(); }
        @Override public ScanPage scan(ScanPredicate predicate, byte[] afterId, int limit, int window) {
            return new ScanPage(List.of(), null);
        }
    };

    /** Asserts the pool and the executor agree on this boundary transaction. */
    private static void assertParity(NetworkParameters params, Transaction tx, long senderBalance) {
        // Pool side: a fresh pool over the same confirmed state.
        MutableAccounts accounts = new MutableAccounts();
        accounts.balances.put(tx.from(), senderBalance);
        MemPool pool = new MemPool(params, new SignatureVerifier(), accounts, 100);
        boolean poolAccepted = pool.addTransaction(tx) == ExecutionStatus.SUCCESS;

        // Executor side: a fresh ledger, one candidate block at height 2 (consensusV2 active).
        InMemoryLedger ledger = new InMemoryLedger();
        ledger.createWallet(tx.from());
        ledger.deposit(tx.from(), new TransactionAmount(senderBalance));
        PublicAddress miner = PublicAddress.random();
        var b = BlockImpl.builder().id(2).timestamp(5_000L).difficulty(params.genesisDifficulty())
            .lastBlockHash(SHA256Hash.empty()).build();
        b.addTransaction(Transaction.of(miner, new TransactionAmount(params.miningReward(2))));
        b.addTransaction(tx);
        boolean executorAccepted = Executor.executeBlock(b, ledger, h -> false, params,
            null, CONTRACT_STUB, BOX_STUB, null) == ExecutionStatus.SUCCESS;

        assertEquals(executorAccepted, poolAccepted,
            "pool admission and executor acceptance must agree on " + tx.kind()
                + " amount=" + tx.amount().amount() + " fee=" + tx.fee().amount()
                + " gasLimit=" + tx.gasLimit() + " gasPrice=" + tx.gasPrice());
    }

    @Test
    void feeFloorBoundaryAgrees() {
        KeyHolder sender = new KeyHolder();
        assertParity(FLOORED, transfer(sender, FLOORED, 0, 10, 0), 1_000_000L); // exactly at the floor
        assertParity(FLOORED, transfer(sender, FLOORED, 0, 9, 0), 1_000_000L);  // one under
        assertParity(FLOORED, transfer(sender, FLOORED, 0, 0, 0), 1_000_000L);  // free
    }

    @Test
    void contractGasBudgetCountsTowardTheFloorAgree() {
        KeyHolder sender = new KeyHolder();
        // minerRevenue = gasLimit × gasPrice (contract fee is reserved at 0): 10 reaches the floor exactly.
        assertParity(FLOORED, call(sender, FLOORED, 0, 10, 1), 1_000_000L);
        assertParity(FLOORED, call(sender, FLOORED, 0, 9, 1), 1_000_000L);
    }

    @Test
    void futureNonceAgrees() {
        // A gapped nonce is admitted (parked) and is structurally valid to the executor —
        // nonce sequentiality is the engine's rule, not the executor's.
        KeyHolder sender = new KeyHolder();
        assertParity(FLOORED, transfer(sender, FLOORED, 0, 10, 5), 1_000_000L);
    }

    @Test
    void gasCeilingBoundaryAgrees() {
        NetworkParameters ceiling = NetworkParameters.testnet();
        KeyHolder sender = new KeyHolder();
        long balance = 1_000_000_000_000L;
        assertParity(ceiling, call(sender, ceiling, 0, ceiling.maxTxGas(), 1), balance);
        assertParity(ceiling, call(sender, ceiling, 0, ceiling.maxTxGas() + 1, 1), balance);
    }

    @Test
    void reservedGasFieldsAgree() {
        // A box op carrying gas fields is refused by both — the pool as a structural admission
        // rule, the executor as a payload rule. Both reject; the parity is what is pinned.
        KeyHolder sender = new KeyHolder();
        assertParity(NetworkParameters.testnet(), boxCreate(sender, NetworkParameters.testnet(), 0), 1_000_000L);
    }

    /**
     * POOL-09 — Make every honest miner assemble an invalid block by filling the pool with
     * max-gas CALLs: six at {@code maxTxGas} exceed the 5x block gas cap, which only validation
     * enforced, so selection kept producing a block every node rejected.
     */
    @Test
    void selectionNeverExceedsTheBlockGasCap() {
        NetworkParameters p = NetworkParameters.testnet();
        int n = (int) (p.maxBlockGas() / p.maxTxGas()) + 1;
        MutableAccounts accounts = new MutableAccounts();
        MemPool pool = new MemPool(p, new SignatureVerifier(), accounts, 100);
        InMemoryLedger ledger = new InMemoryLedger();
        for (int i = 0; i < n; i++) {
            KeyHolder k = new KeyHolder();
            accounts.balances.put(k.address, 1_000_000L);
            ledger.createWallet(k.address);
            ledger.deposit(k.address, new TransactionAmount(1_000_000L));
            assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(call(k, p, 0, p.maxTxGas(), 0)));
        }
        List<Transaction> selected = pool.getTransactionsForBlock(100);
        assertEquals(n - 1, selected.size(), "the sixth max-gas call must be left in the pool");
        assertEquals(n, pool.size(), "skipping selects nothing away: the call stays pooled");

        var b = BlockImpl.builder().id(2).timestamp(5_000L).difficulty(p.genesisDifficulty())
            .lastBlockHash(SHA256Hash.empty()).build();
        b.addTransaction(Transaction.of(PublicAddress.random(), new TransactionAmount(p.miningReward(2))));
        selected.forEach(b::addTransaction);
        assertEquals(ExecutionStatus.SUCCESS, Executor.executeBlock(b, ledger, h -> false, p,
            null, CONTRACT_STUB, BOX_STUB, null));
    }

    /**
     * INFL-11 — Outrank all traffic for free with a contract tx whose {@code fee} field counted as
     * miner revenue but was never debited: both the pool and the executor refuse a non-zero fee.
     */
    @Test
    void contractFeeFieldIsRefusedByPoolAndExecutor() {
        NetworkParameters p = NetworkParameters.testnet();
        KeyHolder k = new KeyHolder();
        Transaction t = TransactionImpl.builder()
            .from(k.address).to(PublicAddress.random())
            .amount(new TransactionAmount(0)).fee(new TransactionAmount(Long.MAX_VALUE))
            .chainId(p.chainId()).nonce(0).signingKey(k.key)
            .kind(TransactionKind.CALL)
            .data(new byte[] {1, 2, 3}).gasLimit(1_000).gasPrice(0)
            .build();
        t.sign(k.priv);

        MutableAccounts accounts = new MutableAccounts();
        accounts.balances.put(k.address, 1_000_000L);
        MemPool pool = new MemPool(p, new SignatureVerifier(), accounts, 100);
        assertEquals(ExecutionStatus.INVALID_TRANSACTION_AMOUNT, pool.addTransaction(t));
        assertEquals(0, pool.size());

        InMemoryLedger ledger = new InMemoryLedger();
        ledger.createWallet(k.address);
        ledger.deposit(k.address, new TransactionAmount(1_000_000L));
        var b = BlockImpl.builder().id(2).timestamp(5_000L).difficulty(p.genesisDifficulty())
            .lastBlockHash(SHA256Hash.empty()).build();
        b.addTransaction(Transaction.of(PublicAddress.random(), new TransactionAmount(p.miningReward(2))));
        b.addTransaction(t);
        assertEquals(ExecutionStatus.INVALID_TRANSACTION_AMOUNT, Executor.executeBlock(b, ledger, h -> false, p,
            null, CONTRACT_STUB, BOX_STUB, null));
        assertEquals(1_000_000L, ledger.getWalletValue(k.address).amount(), "refusal moved no value");
    }

    // ---- per-kind payload caps (POOL-16) ----

    /** The executor's side of the payload tests: a funded ledger under the real box and token processors. */
    private static final class Chain {
        final NetworkParameters params;
        final InMemoryLedger ledger = new InMemoryLedger();
        final BoxProcessor boxes;
        final TokenProcessor tokens;
        final PublicAddress miner = PublicAddress.random();
        int height = 1;

        Chain(NetworkParameters params, KeyHolder sender) {
            this.params = params;
            boxes = new DefaultBoxProcessor(new InMemoryBoxStore(), params);
            tokens = new DefaultTokenProcessor(new InMemoryTokenStore(), params);
            ledger.createWallet(sender.address);
            ledger.deposit(sender.address, new TransactionAmount(PAYLOAD_BALANCE));
        }

        /** Executes one block of {@code txs}; a soft-reverted box or token op still returns SUCCESS. */
        ExecutionStatus apply(Transaction... txs) {
            height++;
            var b = BlockImpl.builder().id(height).timestamp(5_000L).difficulty(params.genesisDifficulty())
                .lastBlockHash(SHA256Hash.empty()).build();
            b.addTransaction(Transaction.of(miner, new TransactionAmount(params.miningReward(height))));
            for (Transaction t : txs) {
                b.addTransaction(t);
            }
            return Executor.executeBlock(b, ledger, h -> false, params, null, null, boxes, tokens);
        }
    }

    private static final long PAYLOAD_BALANCE = 10_000_000L;

    /**
     * A gas-less box or token transaction. {@code to} is the sender, who then owns the box it creates
     * and holds the token it mints; only a transfer needs another recipient, a self-transfer being a no-op.
     */
    private static Transaction payloadTx(KeyHolder sender, NetworkParameters params, TransactionKind kind,
                                         byte[] data, long amount, long nonce) {
        Transaction t = TransactionImpl.builder()
            .from(sender.address)
            .to(kind == TransactionKind.TOKEN_TRANSFER ? PublicAddress.random() : sender.address)
            .amount(new TransactionAmount(amount)).fee(new TransactionAmount(0))
            .chainId(params.chainId()).nonce(nonce).signingKey(sender.key)
            .kind(kind).data(data).gasLimit(0).gasPrice(0)
            .build();
        t.sign(sender.priv);
        return t;
    }

    /** What a fresh pool over a funded sender, at this transaction's nonce, says about {@code tx}. */
    private static ExecutionStatus poolVerdict(NetworkParameters params, Transaction tx) {
        MutableAccounts accounts = new MutableAccounts();
        accounts.balances.put(tx.from(), PAYLOAD_BALANCE);
        accounts.nonces.put(tx.from(), tx.nonce());
        return new MemPool(params, new SignatureVerifier(), accounts, 100).addTransaction(tx);
    }

    private static byte[] withLength(byte[] payload, int length) {
        return java.util.Arrays.copyOf(payload, length); // truncates, or pads with zero bytes
    }

    /** Both profiles the box cap is read from: the default, and a small one that moves every bound. */
    private static List<NetworkParameters> boxCapProfiles() {
        return List.of(NetworkParameters.testnet(),
            NetworkParameters.testnet().toBuilder().maxBoxSizeBytes(300).build());
    }

    /**
     * POOL-16 — Carry the 128 KiB wire cap on a box create: the pool kept whatever the codec
     * admitted for every kind but a transfer, though a box payload is the register count plus
     * registers that must fit the box cap. The pool now refuses a CREATE payload past the largest
     * one the processor can apply, and still admits that largest one, which the executor applies.
     */
    @Test
    void boxCreatePayloadIsCappedAtTheLargestOneTheBoxCapAdmits() {
        for (NetworkParameters p : boxCapProfiles()) {
            KeyHolder sender = new KeyHolder();
            // Box.HEADER_SIZE already counts the register-count byte, the first byte of the payload.
            int largest = p.maxBoxSizeBytes() - Box.HEADER_SIZE + 1;
            byte[] atCap = BoxPayload.encodeCreate(List.of(BoxRegister.bytes(new byte[largest - 4])));
            byte[] pastCap = BoxPayload.encodeCreate(List.of(BoxRegister.bytes(new byte[largest - 3])));
            assertEquals(largest, atCap.length);
            assertEquals(largest + 1, pastCap.length);

            Transaction fits = payloadTx(sender, p, TransactionKind.BOX_CREATE, atCap, 1_000_000L, 0);
            assertEquals(ExecutionStatus.SUCCESS, poolVerdict(p, fits), "cap " + p.maxBoxSizeBytes());
            Chain chain = new Chain(p, sender);
            assertEquals(ExecutionStatus.SUCCESS, chain.apply(fits));
            Box stored = chain.boxes.getCommitted(Box.deriveId(sender.address, 0));
            assertNotNull(stored, "the largest legal payload is applied by the executor");
            assertEquals(p.maxBoxSizeBytes(), stored.serializedSize());

            for (byte[] oversized : List.of(pastCap, new byte[TransactionDto.MAX_DATA])) {
                Transaction tx = payloadTx(sender, p, TransactionKind.BOX_CREATE, oversized, 1_000_000L, 0);
                assertEquals(ExecutionStatus.BOX_PAYLOAD_INVALID, poolVerdict(p, tx), "len " + oversized.length);
                Chain refusing = new Chain(p, sender);
                assertEquals(ExecutionStatus.SUCCESS, refusing.apply(tx), "a soft revert keeps the block valid");
                assertNull(refusing.boxes.getCommitted(Box.deriveId(sender.address, 0)),
                    "the executor never applies it, so the pool has no reason to keep it");
            }
            assertEquals(ExecutionStatus.BOX_PAYLOAD_INVALID,
                poolVerdict(p, payloadTx(sender, p, TransactionKind.BOX_CREATE, new byte[0], 1_000_000L, 0)),
                "an empty payload has no register count to decode");
        }
    }

    /** POOL-16 — As above for an update: the 32-byte box id, then the same registers. */
    @Test
    void boxUpdatePayloadIsCappedAtTheLargestOneTheBoxCapAdmits() {
        for (NetworkParameters p : boxCapProfiles()) {
            KeyHolder sender = new KeyHolder();
            byte[] id = Box.deriveId(sender.address, 0);
            int largest = 32 + p.maxBoxSizeBytes() - Box.HEADER_SIZE + 1;
            byte[] atCap = BoxPayload.encodeUpdate(id, List.of(BoxRegister.bytes(new byte[largest - 36])));
            byte[] pastCap = BoxPayload.encodeUpdate(id, List.of(BoxRegister.bytes(new byte[largest - 35])));
            assertEquals(largest, atCap.length);
            assertEquals(largest + 1, pastCap.length);
            Transaction create = payloadTx(sender, p, TransactionKind.BOX_CREATE,
                BoxPayload.encodeCreate(List.of(BoxRegister.i64(1))), 1_000_000L, 0);

            Transaction fits = payloadTx(sender, p, TransactionKind.BOX_UPDATE, atCap, 0, 1);
            assertEquals(ExecutionStatus.SUCCESS, poolVerdict(p, fits), "cap " + p.maxBoxSizeBytes());
            Chain chain = new Chain(p, sender);
            chain.apply(create);
            assertEquals(ExecutionStatus.SUCCESS, chain.apply(fits));
            assertEquals(p.maxBoxSizeBytes(), chain.boxes.getCommitted(id).serializedSize(),
                "the largest legal payload is applied by the executor");

            for (byte[] oversized : List.of(pastCap, new byte[TransactionDto.MAX_DATA])) {
                Transaction tx = payloadTx(sender, p, TransactionKind.BOX_UPDATE, oversized, 0, 1);
                assertEquals(ExecutionStatus.BOX_PAYLOAD_INVALID, poolVerdict(p, tx), "len " + oversized.length);
                Chain refusing = new Chain(p, sender);
                refusing.apply(create);
                int before = refusing.boxes.getCommitted(id).serializedSize();
                assertEquals(ExecutionStatus.SUCCESS, refusing.apply(tx));
                assertEquals(before, refusing.boxes.getCommitted(id).serializedSize(),
                    "the executor never applies it, so the pool has no reason to keep it");
            }
            assertEquals(ExecutionStatus.BOX_PAYLOAD_INVALID,
                poolVerdict(p, payloadTx(sender, p, TransactionKind.BOX_UPDATE, new byte[32], 0, 1)),
                "an update needs its register count after the box id");
        }
    }

    /** POOL-16 — A spend names a box by its 32-byte id and nothing else: any other length is junk. */
    @Test
    void boxSpendPayloadIsExactlyABoxId() {
        NetworkParameters p = NetworkParameters.testnet();
        KeyHolder sender = new KeyHolder();
        byte[] id = Box.deriveId(sender.address, 0);
        Transaction create = payloadTx(sender, p, TransactionKind.BOX_CREATE,
            BoxPayload.encodeCreate(List.of(BoxRegister.i64(1))), 1_000_000L, 0);

        Transaction exact = payloadTx(sender, p, TransactionKind.BOX_SPEND, BoxPayload.encodeTarget(id), 0, 1);
        assertEquals(ExecutionStatus.SUCCESS, poolVerdict(p, exact));
        Chain chain = new Chain(p, sender);
        chain.apply(create);
        assertEquals(ExecutionStatus.SUCCESS, chain.apply(exact));
        assertNull(chain.boxes.getCommitted(id), "the exact id is applied: the box is spent");

        for (int length : new int[] {0, 31, 33, TransactionDto.MAX_DATA}) {
            Transaction tx = payloadTx(sender, p, TransactionKind.BOX_SPEND,
                withLength(BoxPayload.encodeTarget(id), length), 0, 1);
            assertEquals(ExecutionStatus.BOX_PAYLOAD_INVALID, poolVerdict(p, tx), "len " + length);
            Chain refusing = new Chain(p, sender);
            refusing.apply(create);
            assertEquals(ExecutionStatus.SUCCESS, refusing.apply(tx));
            assertNotNull(refusing.boxes.getCommitted(id), "the executor never applies it: the box stays");
        }
    }

    /** POOL-16 — A token transfer or burn is a 32-byte token id and an 8-byte amount, exactly. */
    @Test
    void tokenTransferAndBurnPayloadsAreExactlyAnIdAndAnAmount() {
        NetworkParameters p = NetworkParameters.testnet();
        KeyHolder sender = new KeyHolder();
        TokenId token = TokenMeta.deriveId(sender.address, 0);
        Transaction mint = payloadTx(sender, p, TransactionKind.TOKEN_MINT,
            TokenPayload.encodeMint(1_000, 2, "TKNA", "Token"), 0, 0);
        byte[] legal = TokenPayload.encodeAmount(token, 10);

        for (TransactionKind kind : List.of(TransactionKind.TOKEN_TRANSFER, TransactionKind.TOKEN_BURN)) {
            Transaction exact = payloadTx(sender, p, kind, legal, 0, 1);
            assertEquals(ExecutionStatus.SUCCESS, poolVerdict(p, exact), kind.name());
            Chain chain = new Chain(p, sender);
            chain.apply(mint);
            assertEquals(ExecutionStatus.SUCCESS, chain.apply(exact));
            assertEquals(990, chain.tokens.balance(TokenBalanceKey.of(token, sender.address)),
                kind + ": the exact payload is applied by the executor");

            for (int length : new int[] {0, 39, 41, TransactionDto.MAX_DATA}) {
                Transaction tx = payloadTx(sender, p, kind, withLength(legal, length), 0, 1);
                assertEquals(ExecutionStatus.TOKEN_PAYLOAD_INVALID, poolVerdict(p, tx), kind + " len " + length);
                Chain refusing = new Chain(p, sender);
                refusing.apply(mint);
                assertEquals(ExecutionStatus.SUCCESS, refusing.apply(tx));
                assertEquals(1_000, refusing.tokens.balance(TokenBalanceKey.of(token, sender.address)),
                    kind + ": the executor never applies it");
            }
        }
    }

    /**
     * POOL-16 — A mint is amount, decimals and two length-prefixed strings. The largest legal one
     * carries the longest symbol and name the profile allows; one byte more, or the 128 KiB wire
     * cap, is a payload the decoder refuses whatever the strings say.
     */
    @Test
    void tokenMintPayloadIsBoundedBySymbolAndNameLimits() {
        for (NetworkParameters p : List.of(NetworkParameters.testnet(),
                NetworkParameters.testnet().toBuilder().maxTokenSymbolBytes(4).maxTokenNameBytes(8).build())) {
            KeyHolder sender = new KeyHolder();
            byte[] atCap = TokenPayload.encodeMint(1_000, 18,
                "S".repeat(p.maxTokenSymbolBytes()), "N".repeat(p.maxTokenNameBytes()));
            assertEquals(8 + 1 + 1 + p.maxTokenSymbolBytes() + 1 + p.maxTokenNameBytes(), atCap.length);

            Transaction fits = payloadTx(sender, p, TransactionKind.TOKEN_MINT, atCap, 0, 0);
            assertEquals(ExecutionStatus.SUCCESS, poolVerdict(p, fits), "symbol cap " + p.maxTokenSymbolBytes());
            Chain chain = new Chain(p, sender);
            assertEquals(ExecutionStatus.SUCCESS, chain.apply(fits));
            assertNotNull(chain.tokens.meta(TokenMeta.deriveId(sender.address, 0)),
                "the largest legal payload is applied by the executor");

            byte[] oneSymbolByteTooMany = TokenPayload.encodeMint(1_000, 18,
                "S".repeat(p.maxTokenSymbolBytes() + 1), "N".repeat(p.maxTokenNameBytes()));
            byte[] justMinimal = TokenPayload.encodeMint(1, 0, "", "");
            for (byte[] junk : List.of(oneSymbolByteTooMany, withLength(atCap, atCap.length + 1),
                    withLength(justMinimal, justMinimal.length - 1), new byte[TransactionDto.MAX_DATA])) {
                Transaction tx = payloadTx(sender, p, TransactionKind.TOKEN_MINT, junk, 0, 0);
                assertEquals(ExecutionStatus.TOKEN_PAYLOAD_INVALID, poolVerdict(p, tx), "len " + junk.length);
                Chain refusing = new Chain(p, sender);
                assertEquals(ExecutionStatus.SUCCESS, refusing.apply(tx));
                assertNull(refusing.tokens.meta(TokenMeta.deriveId(sender.address, 0)),
                    "the executor never applies it, so the pool has no reason to keep it");
            }
            assertEquals(ExecutionStatus.SUCCESS,
                poolVerdict(p, payloadTx(sender, p, TransactionKind.TOKEN_MINT, justMinimal, 0, 0)),
                "the smallest legal mint is admitted");
        }
    }

    /**
     * POOL-16 — The caps are for the kinds whose payload has a fixed grammar. A contract call or
     * deploy keeps the codec's 128 KiB, since a contract's input has no layout the pool can bound.
     */
    @Test
    void contractKindsKeepTheWireCapOnTheirPayload() {
        NetworkParameters p = NetworkParameters.testnet();
        KeyHolder sender = new KeyHolder();
        for (TransactionKind kind : List.of(TransactionKind.CALL, TransactionKind.DEPLOY)) {
            Transaction tx = payloadTx(sender, p, kind, new byte[TransactionDto.MAX_DATA], 0, 0);
            assertEquals(ExecutionStatus.SUCCESS, poolVerdict(p, tx), kind.name());
        }
    }
}
