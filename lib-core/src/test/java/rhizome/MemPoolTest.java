package rhizome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static rhizome.crypto.Crypto.generateKeyPairTyped;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.blockchain.SignatureVerifier;
import rhizome.crypto.PrivateKey;
import rhizome.crypto.PublicKey;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.AccountView;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.mempool.MemPool;
import rhizome.core.token.TokenPayload;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.core.transaction.TransactionImpl;
import rhizome.core.transaction.TransactionKind;
import rhizome.core.transaction.dto.TransactionDto;

class MemPoolTest {

    private final NetworkParameters params = NetworkParameters.testnet();
    private SignatureVerifier verifier;
    private MutableAccounts accounts;
    private MemPool mempool;

    private PublicKey key;
    private PrivateKey priv;
    private PublicAddress sender;

    /** Adjustable confirmed state for tests. */
    private static final class MutableAccounts implements AccountView {
        final Map<PublicAddress, Long> nonces = new HashMap<>();
        final Map<PublicAddress, Long> balances = new HashMap<>();
        long height = Long.MAX_VALUE; // default: past any activation, so box/token admission is not gated
        public long confirmedNextNonce(PublicAddress s) { return nonces.getOrDefault(s, 0L); }
        public long confirmedBalance(PublicAddress s) { return balances.getOrDefault(s, 0L); }
        public boolean senderExists(PublicAddress s) { return balances.containsKey(s); }
        public long confirmedHeight() { return height; }
    }

    @BeforeEach
    void setUp() {
        verifier = new SignatureVerifier();
        accounts = new MutableAccounts();
        mempool = new MemPool(params, verifier, accounts, 100);

        var pair = generateKeyPairTyped();
        key = pair.publicKey();
        priv = pair.privateKey();
        sender = PublicAddress.of(key);
        accounts.balances.put(sender, 1_000_000L);
    }

    private Transaction send(long amount, long fee, long nonce) {
        Transaction t = Transaction.of(sender, PublicAddress.random(), new TransactionAmount(amount),
            key, new TransactionAmount(fee), 1000L + nonce, params.chainId(), nonce);
        t.sign(priv);
        return t;
    }

    @Test
    void admitsValidTransactionAndWarmsVerifierCache() {
        Transaction t = send(100, 1, 0);
        assertEquals(ExecutionStatus.SUCCESS, mempool.addTransaction(t));
        assertEquals(1, mempool.size());
        assertTrue(mempool.contains(t.hashContents()));
        // Admission verified the signature -> block validation is a cache hit.
        assertTrue(verifier.isCached(t));
    }

    @Test
    void rejectsDuplicate() {
        Transaction t = send(100, 1, 0);
        assertEquals(ExecutionStatus.SUCCESS, mempool.addTransaction(t));
        assertEquals(ExecutionStatus.ALREADY_IN_QUEUE, mempool.addTransaction(t));
    }

    @Test
    void rejectsWrongChainId() {
        Transaction t = Transaction.of(sender, PublicAddress.random(), new TransactionAmount(100),
            key, new TransactionAmount(1), 1000L, params.chainId() + 9, 0);
        t.sign(priv);
        assertEquals(ExecutionStatus.INVALID_CHAIN_ID, mempool.addTransaction(t));
    }

    private Transaction contractCall(long nonce, long gasLimit, long gasPrice) {
        Transaction t = rhizome.core.transaction.TransactionImpl.builder()
            .from(sender).to(PublicAddress.random())
            .amount(new TransactionAmount(0)).fee(new TransactionAmount(0))
            .chainId(params.chainId()).nonce(nonce).signingKey(key)
            .kind(rhizome.core.transaction.TransactionKind.CALL)
            .data(new byte[] {1, 2, 3}).gasLimit(gasLimit).gasPrice(gasPrice)
            .build();
        t.sign(priv);
        return t;
    }

    @Test
    void admitsContractCallWithinGasBudget() {
        // Sender balance is 1_000_000; a gas budget within it is admitted.
        assertEquals(ExecutionStatus.SUCCESS, mempool.addTransaction(contractCall(0, 100_000, 1)));
        assertEquals(1, mempool.size());
    }

    @Test
    void rejectsContractCallWhoseGasBudgetExceedsBalance() {
        // gasLimit * gasPrice = 2_000_000 > balance 1_000_000.
        assertEquals(ExecutionStatus.BALANCE_TOO_LOW, mempool.addTransaction(contractCall(0, 1_000_000, 2)));
        assertEquals(0, mempool.size());
    }

    private Transaction boxCreate(long nonce) {
        Transaction t = TransactionImpl.builder()
            .from(sender).to(PublicAddress.random())
            .amount(new TransactionAmount(0)).fee(new TransactionAmount(0))
            .chainId(params.chainId()).nonce(nonce).signingKey(key)
            .kind(rhizome.core.transaction.TransactionKind.BOX_CREATE)
            .data(new byte[] {1, 2, 3}).gasLimit(0).gasPrice(0)
            .build();
        t.sign(priv);
        return t;
    }

    private Transaction tokenMint(long nonce) {
        Transaction t = TransactionImpl.builder()
            .from(sender).to(PublicAddress.random())
            .amount(new TransactionAmount(0)).fee(new TransactionAmount(0))
            .chainId(params.chainId()).nonce(nonce).signingKey(key)
            .kind(rhizome.core.transaction.TransactionKind.TOKEN_MINT)
            .data(TokenPayload.encodeMint(1, 0, "T", "Token")).gasLimit(0).gasPrice(0)
            .build();
        t.sign(priv);
        return t;
    }

    @Test
    void rejectsBoxTransactionBeforeItsActivationHeight() {
        // A box tx submitted before boxActivationHeight would be selected into candidate blocks and
        // hard-fail the executor (BOX_UNAVAILABLE), halting production. The pool must refuse it until
        // the chain reaches activation, mirroring the executor's gate (audit: activation asymmetry).
        NetworkParameters activated = params.toBuilder().boxActivationHeight(100).build();
        MutableAccounts acc = new MutableAccounts();
        acc.balances.put(sender, 1_000_000L);
        MemPool pool = new MemPool(activated, verifier, acc, 100);

        acc.height = 50; // next block 51 < 100: too early
        assertEquals(ExecutionStatus.BOX_UNAVAILABLE, pool.addTransaction(boxCreate(0)));
        assertEquals(0, pool.size());

        acc.height = 99; // next block 100 == activation: now includable
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(boxCreate(0)));
        assertEquals(1, pool.size());
    }

    @Test
    void activationGateDoesNotOverflowTheConfirmedHeightSentinel() {
        // AccountView.confirmedHeight() uses Long.MAX_VALUE as the "past every activation"
        // sentinel. The admission gate must judge the NEXT block subtractively
        // (confirmedHeight < activation - 1); any activeAt(confirmedHeight + 1) form overflows
        // the sentinel to Long.MIN_VALUE and REFUSES a domain that activated long ago — the
        // pool would drop valid box/token traffic forever. The sentinel must admit.
        NetworkParameters activated = params.toBuilder()
            .boxActivationHeight(100).tokenActivationHeight(100).build();
        MutableAccounts acc = new MutableAccounts();
        acc.balances.put(sender, 1_000_000L);
        MemPool pool = new MemPool(activated, verifier, acc, 100);
        acc.height = Long.MAX_VALUE; // the sentinel itself

        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(boxCreate(0)),
            "a box tx at the sentinel is past activation and must be admitted");
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(tokenMint(1)),
            "a token tx at the sentinel is past activation and must be admitted");
        assertEquals(2, pool.size());
    }

    @Test
    void rejectsNegativeAmountAndFeeAtAdmission() {
        // Defence-in-depth: negative-value transactions are refused before pooling,
        // never mind the consensus-level guard.
        assertEquals(ExecutionStatus.INVALID_TRANSACTION_AMOUNT, mempool.addTransaction(send(-100, 0, 0)));
        assertEquals(ExecutionStatus.INVALID_TRANSACTION_AMOUNT, mempool.addTransaction(send(0, -100, 0)));
        assertEquals(0, mempool.size());
    }

    @Test
    void rejectsBadSignature() {
        Transaction t = send(100, 1, 0);
        ((TransactionImpl) t).amount(new TransactionAmount(999)); // tamper post-sign
        assertEquals(ExecutionStatus.INVALID_SIGNATURE, mempool.addTransaction(t));
    }

    @Test
    void configuredMinFeeRejectsFreeTransactionsBoundingNonceDomainGrowth() {
        // Audit S7: the ACCOUNT_NONCE state domain keeps a permanent leaf for every account that has
        // ever sent a transaction — unlike the ledger domain it cannot self-prune at zero balance
        // without reintroducing replay. The bound on an attacker cycling a fixed principal through
        // fresh accounts to bloat that domain is the minFee floor: with it configured, a zero-fee
        // transfer is refused at admission, so every nonce-creating hop costs a real fee.
        NetworkParameters withFloor = params.toBuilder().minFee(10L).build();
        MemPool floored = new MemPool(withFloor, verifier, accounts, 100);
        assertEquals(ExecutionStatus.TRANSACTION_FEE_TOO_LOW, floored.addTransaction(send(100, 0, 0)));
        assertEquals(ExecutionStatus.TRANSACTION_FEE_TOO_LOW, floored.addTransaction(send(100, 9, 0)));
        assertEquals(ExecutionStatus.SUCCESS, floored.addTransaction(send(100, 10, 0)));

        // The floor is off by default (0): the same free transfer is admitted. This is the residual —
        // the lever exists but must be turned on to charge for nonce-domain growth.
        assertEquals(ExecutionStatus.SUCCESS, mempool.addTransaction(send(100, 0, 0)));
    }

    @Test
    void rejectsStaleNonce() {
        accounts.nonces.put(sender, 5L);
        assertEquals(ExecutionStatus.INVALID_TRANSACTION_NONCE, mempool.addTransaction(send(100, 1, 4)));
    }

    @Test
    void enforcesCumulativeBalanceNotPerTransaction() {
        accounts.balances.put(sender, 150L);
        // Each fits alone (100 <= 150), but together 100+100 > 150.
        assertEquals(ExecutionStatus.SUCCESS, mempool.addTransaction(send(100, 0, 0)));
        assertEquals(ExecutionStatus.BALANCE_TOO_LOW, mempool.addTransaction(send(100, 0, 1)));
    }

    @Test
    void rejectsAndNeverSelectsTransactionFromNonexistentSender() {
        // Regression: a free signed no-op (amount 0, fee 0) from a fresh unfunded keypair used to
        // be admitted and selected into every candidate block, get the block rejected at execution
        // (SENDER_DOES_NOT_EXIST), never be purged, and halt production network-wide.
        var freshPair = generateKeyPairTyped();
        var freshKey = freshPair.publicKey();
        var freshPriv = freshPair.privateKey();
        var freshAddr = PublicAddress.of(freshKey);
        Transaction poison = Transaction.of(freshAddr, PublicAddress.random(), new TransactionAmount(0),
            freshKey, new TransactionAmount(0), 1000L, params.chainId(), 0);
        poison.sign(freshPriv);
        assertEquals(ExecutionStatus.SENDER_DOES_NOT_EXIST, mempool.addTransaction(poison));
        assertEquals(0, mempool.size());
        assertEquals(0, mempool.getTransactionsForBlock(10).size());
    }

    @Test
    void enforcesSizeBound() {
        MemPool small = new MemPool(params, verifier, accounts, 2);
        assertEquals(ExecutionStatus.SUCCESS, small.addTransaction(send(1, 0, 0)));
        assertEquals(ExecutionStatus.SUCCESS, small.addTransaction(send(1, 0, 1)));
        assertEquals(ExecutionStatus.QUEUE_FULL, small.addTransaction(send(1, 0, 2)));
    }

    @Test
    void enforcesPerSenderCapSoOneAccountCannotFloodThePool() {
        // Global room for 100, but one sender is capped at 3: its 4th is refused
        // while a different sender is still admitted.
        MemPool pool = new MemPool(params, verifier, accounts, 100, 3);
        for (int i = 0; i < 3; i++) {
            assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(send(1, 0, i)));
        }
        assertEquals(ExecutionStatus.QUEUE_FULL, pool.addTransaction(send(1, 0, 3)));

        var otherPair = generateKeyPairTyped();
        var otherKey = otherPair.publicKey();
        var otherPriv = otherPair.privateKey();
        var other = PublicAddress.of(otherKey);
        accounts.balances.put(other, 1_000_000L);
        Transaction fromOther = Transaction.of(other, PublicAddress.random(), new TransactionAmount(1),
            otherKey, new TransactionAmount(0), 1000L, params.chainId(), 0);
        fromOther.sign(otherPriv);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(fromOther));
    }

    /** A funded, independent sender for the parking-eviction tests. */
    private Transaction fromFreshSender(PublicAddress[] out, long fee, long nonce) {
        var pair = generateKeyPairTyped();
        var k = pair.publicKey();
        var p = pair.privateKey();
        var addr = PublicAddress.of(k);
        accounts.balances.put(addr, 1_000_000L);
        out[0] = addr;
        Transaction t = Transaction.of(addr, PublicAddress.random(), new TransactionAmount(1),
            k, new TransactionAmount(fee), 1000L + nonce, params.chainId(), nonce);
        t.sign(p);
        return t;
    }

    @Test
    void declaredGasBudgetDoesNotBuySelectionPriority() {
        // Fee-market fix: a contract CALL's gasLimit is an upper bound it never pays in full
        // (only gasUsed × gasPrice is charged; an instant reverter pays CALL_BASE plus its input bytes), so ordering
        // on total miner revenue let a reverter declaring a huge budget crowd out every block
        // for the price of a temporarily locked balance. Selection must use the revenue RATE:
        // this CALL locks 1_000_000 of budget at a rate of 1 per gas unit, so the transfer paying
        // 1_000 over its few hundred bytes (a rate above 1 per byte) goes first — while the admission
        // floor still counts the locked total (both admitted). POOL-13: rates are per byte, so the
        // transfer's fee is raised from the 100 of the absolute-fee era to stay above the call's rate.
        MemPool pool = new MemPool(params, verifier, accounts, 100);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(contractCall(0, 1_000_000, 1)));
        PublicAddress[] h = new PublicAddress[1];
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(fromFreshSender(h, 1_000, 0)));

        List<Transaction> one = pool.getTransactionsForBlock(1);
        assertEquals(1, one.size());
        assertEquals(h[0], ((TransactionImpl) one.get(0)).from(),
            "a declared-but-unpaid gas budget must not outrank real per-unit fees");
        List<Transaction> both = pool.getTransactionsForBlock(10);
        assertEquals(2, both.size(), "both transactions are minable — just correctly ordered");
    }

    @Test
    void selectionPrioritizesHigherFeeOverAddressOrder() {
        // M9 regression: block assembly must take the best-paying executable transaction first,
        // not iterate senders in raw address order — otherwise grinding a low-prefix address let
        // zero-fee spam crowd out fee-paying traffic in every block for free.
        MemPool pool = new MemPool(params, verifier, accounts, 100);
        PublicAddress[] a = new PublicAddress[1];
        PublicAddress[] b = new PublicAddress[1];
        // Two funded senders: one paying 0 fee, one paying 100. Retry until the zero-fee sender
        // sorts BEFORE the fee-payer in unsigned-address order, so the old address-order
        // iteration would have picked it first (the exact attack shape).
        Transaction freeTx;
        Transaction paidTx;
        do {
            freeTx = fromFreshSender(a, 0, 0);
            paidTx = fromFreshSender(b, 100, 0);
        } while (java.util.Arrays.compareUnsigned(a[0].toBytes(), b[0].toBytes()) >= 0);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(freeTx));
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(paidTx));

        List<Transaction> selected = pool.getTransactionsForBlock(10);
        assertEquals(2, selected.size());
        assertEquals(b[0], ((TransactionImpl) selected.get(0)).from(),
            "the fee-paying transaction must be selected before the zero-fee one (audit M9)");
        // And with room for only one transaction, the free one is crowded out entirely.
        List<Transaction> one = pool.getTransactionsForBlock(1);
        assertEquals(1, one.size());
        assertEquals(b[0], ((TransactionImpl) one.get(0)).from());
    }

    @Test
    void selectionStillRespectsPerSenderNonceOrder() {
        // Within one sender the contiguous nonce run must stay in order even when a LATER nonce
        // pays more: nonce 1 (fee 100) can only follow nonce 0 (fee 0), never leapfrog it.
        MemPool pool = new MemPool(params, verifier, accounts, 100);
        Transaction first = send(1, 0, 0);
        Transaction second = send(1, 100, 1);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(second));
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(first));
        List<Transaction> selected = pool.getTransactionsForBlock(10);
        assertEquals(2, selected.size());
        assertEquals(0, ((TransactionImpl) selected.get(0)).nonce());
        assertEquals(1, ((TransactionImpl) selected.get(1)).nonce());
    }

    @Test
    void readyTransactionDisplacesParkedDeadWeightWhenPoolIsFull() {
        // Audit 5th-pass (nonce-gap parking censorship): the pool must not be permanently fillable with
        // individually-valid but never-minable gap transactions. Here `sender` parks 3 txs above an
        // unfilled gap at nonce 0 (confirmedNextNonce==0), so none is selectable and the pool is full.
        MemPool pool = new MemPool(params, verifier, accounts, 3);
        for (int nonce = 1; nonce <= 3; nonce++) {
            assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(send(1, 1, nonce)));
        }
        assertEquals(3, pool.size());
        assertEquals(0, pool.getTransactionsForBlock(10).size(), "parked txs are unminable");

        // An honest sender's ready tx (nonce == its confirmed next) must be admitted by reclaiming a
        // parked slot, not shed with QUEUE_FULL.
        PublicAddress[] h = new PublicAddress[1];
        Transaction ready = fromFreshSender(h, 1, 0);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(ready));
        assertTrue(pool.contains(ready.hashContents()));

        List<Transaction> selected = pool.getTransactionsForBlock(10);
        assertEquals(1, selected.size(), "the pool is no longer censored");
        assertEquals(h[0], ((TransactionImpl) selected.get(0)).from());
    }

    @Test
    void parkedNewcomerCannotChurnAFullParkedPool() {
        // A gapped, no-higher-fee newcomer must NOT evict parked dead weight — otherwise attackers
        // could churn each other's slots. Only a ready or strictly-higher-fee tx reclaims a slot.
        MemPool pool = new MemPool(params, verifier, accounts, 3);
        for (int nonce = 1; nonce <= 3; nonce++) {
            assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(send(1, 1, nonce)));
        }
        PublicAddress[] h = new PublicAddress[1];
        Transaction gappedSameFee = fromFreshSender(h, 1, 5); // gap at its front, fee == victim's
        assertEquals(ExecutionStatus.QUEUE_FULL, pool.addTransaction(gappedSameFee));
        assertEquals(3, pool.size());
    }

    /**
     * A ready-nonce, high-fee newcomer whose {@code from}/{@code signingKey} match (so it passes the
     * cheap gates) but whose signature was made by a DIFFERENT key, so it fails verification.
     */
    private Transaction readyButInvalidSig(PublicAddress[] out, long fee) {
        var pair = generateKeyPairTyped();
        var k = pair.publicKey();
        var addr = PublicAddress.of(k);
        accounts.balances.put(addr, 1_000_000L);
        out[0] = addr;
        Transaction t = Transaction.of(addr, PublicAddress.random(), new TransactionAmount(1),
            k, new TransactionAmount(fee), 1000L, params.chainId(), 0); // nonce 0 == confirmed next -> ready
        var wrong = generateKeyPairTyped();
        t.sign(wrong.privateKey()); // wrong key -> bad sig
        return t;
    }

    @Test
    void invalidSignatureNewcomerCannotEvictParkedVictimsFromAFullPool() {
        // audit V4: eviction (the only pool-mutating step in addTransaction) must run only for an
        // authenticated candidate. Fill the pool with honest parked dead weight, then submit a
        // ready-nonce, HIGH-fee newcomer with a garbage signature — exactly the shape that would win
        // parkedVictim. It must be rejected for the bad signature WITHOUT evicting a victim.
        MemPool pool = new MemPool(params, verifier, accounts, 3);
        List<Transaction> parked = new java.util.ArrayList<>();
        for (int nonce = 1; nonce <= 3; nonce++) {
            Transaction t = send(1, 1, nonce);
            assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(t));
            parked.add(t);
        }
        assertEquals(3, pool.size());

        PublicAddress[] a = new PublicAddress[1];
        Transaction badReady = readyButInvalidSig(a, 100); // ready + fee 100 > victim fee 1
        assertEquals(ExecutionStatus.INVALID_SIGNATURE, pool.addTransaction(badReady));

        assertEquals(3, pool.size(), "no victim may be evicted for an unverified transaction");
        for (Transaction t : parked) {
            assertTrue(pool.contains(t.hashContents()),
                "parked victim must survive an invalid-signature newcomer");
        }
    }

    @Test
    void selectsContiguousNonceRunInOrder() {
        mempool.addTransaction(send(100, 0, 0));
        mempool.addTransaction(send(100, 0, 1));
        mempool.addTransaction(send(100, 0, 3)); // gap at 2

        List<Transaction> selected = mempool.getTransactionsForBlock(10);
        assertEquals(2, selected.size()); // stops at the gap
        assertEquals(0, ((TransactionImpl) selected.get(0)).nonce());
        assertEquals(1, ((TransactionImpl) selected.get(1)).nonce());
    }

    @Test
    void selectionRespectsMaxAndBalance() {
        for (int i = 0; i < 5; i++) {
            mempool.addTransaction(send(100, 0, i));
        }
        assertEquals(3, mempool.getTransactionsForBlock(3).size());
    }

    @Test
    void onBlockAppliedRemovesIncludedAndStale() {
        Transaction t0 = send(100, 0, 0);
        Transaction t1 = send(100, 0, 1);
        mempool.addTransaction(t0);
        mempool.addTransaction(t1);
        assertEquals(2, mempool.size());

        // Simulate the chain confirming nonce 0..0 (next becomes 1) in a block.
        var block = (rhizome.core.block.BlockImpl) rhizome.core.block.Block.empty();
        block.addTransaction(t0);
        accounts.nonces.put(sender, 1L);
        mempool.onBlockApplied(block);

        assertEquals(1, mempool.size());
        assertFalse(mempool.contains(t0.hashContents()));
        assertTrue(mempool.contains(t1.hashContents()));
    }

    @Test
    void parkedTransactionsExpireAfterTheTtl() {
        // A fully parked queue (gap at the confirmed nonce) is never minable; it must expire after
        // PARKED_TTL_MILLIS instead of occupying its slots forever. Purge is lazy: it runs on
        // addTransaction / getTransactionsForBlock.
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        MemPool pool = new MemPool(params, verifier, accounts, 100, 1024, clock::get);
        // sender parks nonces 1..3 above a gap at nonce 0.
        for (int nonce = 1; nonce <= 3; nonce++) {
            assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(send(1, 1, nonce)));
        }
        assertEquals(3, pool.size());

        clock.addAndGet(2 * 60 * 60 * 1000L); // exactly the TTL
        assertEquals(0, pool.getTransactionsForBlock(10).size(), "expired parked txs are purged on toBlock");
        assertEquals(0, pool.size());

        // A live queue (contiguous from the confirmed nonce) never expires, even past the TTL.
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(send(1, 1, 0)));
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(send(1, 1, 1)));
        clock.addAndGet(2 * 60 * 60 * 1000L);
        assertEquals(2, pool.getTransactionsForBlock(10).size(), "live transactions have no TTL");
    }

    @Test
    void parkedQueueSurvivesBelowTheTtl() {
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        MemPool pool = new MemPool(params, verifier, accounts, 100, 1024, clock::get);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(send(1, 1, 2))); // gap at 0..1
        clock.addAndGet(2 * 60 * 60 * 1000L - 1); // one ms before expiry
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(send(1, 1, 3)),
            "an add below the TTL must not purge the parked queue");
        assertEquals(2, pool.size());
    }

    @Test
    void replaceByFeeBumpsALiveTransaction() {
        // RBF: a live (contiguous-nonce) pooled tx can be replaced at the same sender+nonce when
        // the new fee is >= old + max(1, old/10). Here old fee 100 → at least 110 required.
        assertEquals(ExecutionStatus.SUCCESS, mempool.addTransaction(send(100, 100, 0)));
        assertEquals(ExecutionStatus.INVALID_TRANSACTION_NONCE, mempool.addTransaction(send(100, 109, 0)),
            "a bump below +10% is rejected as before");
        assertEquals(ExecutionStatus.INVALID_TRANSACTION_NONCE, mempool.addTransaction(send(100, 100, 0)),
            "an equal fee is rejected as before");

        Transaction bumped = send(100, 110, 0);
        assertEquals(ExecutionStatus.SUCCESS, mempool.addTransaction(bumped),
            "a bump to exactly +10% replaces");
        assertEquals(1, mempool.size(), "the old transaction left the pool");
        assertTrue(mempool.contains(bumped.hashContents()));

        // The bumped transaction is the one selected for the block.
        List<Transaction> selected = mempool.getTransactionsForBlock(10);
        assertEquals(1, selected.size());
        assertEquals(110L, ((TransactionImpl) selected.get(0)).fee().amount());
    }

    @Test
    void replaceByFeeRequiresAPositiveFeeToReplaceAFreeOne() {
        // max(1, old/10): a 0-fee transaction needs at least fee 1 to be replaced.
        assertEquals(ExecutionStatus.SUCCESS, mempool.addTransaction(send(100, 0, 0)));
        assertEquals(ExecutionStatus.INVALID_TRANSACTION_NONCE, mempool.addTransaction(send(100, 0, 0)));
        assertEquals(ExecutionStatus.SUCCESS, mempool.addTransaction(send(100, 1, 0)));
        assertEquals(1, mempool.size());
    }

    @Test
    void replaceByFeeRefusesToReplaceAParkedTransaction() {
        // Only LIVE transactions are replaceable: a gapped (parked) one is not — it expires by
        // TTL or yields to the capacity eviction, so an attacker cannot churn parked slots by fee.
        assertEquals(ExecutionStatus.SUCCESS, mempool.addTransaction(send(100, 100, 2))); // gap at 0..1
        assertEquals(ExecutionStatus.INVALID_TRANSACTION_NONCE, mempool.addTransaction(send(100, 1_000, 2)),
            "even a much higher fee must not replace a parked transaction");
        assertEquals(1, mempool.size());
        assertTrue(mempool.getTransactionsForBlock(10).isEmpty(), "the parked original is still unminable");
    }

    /**
     * POOL-10 — Pin pool slots forever with live-looking but unfunded transactions: fund A, park
     * a run of nonces, then confirm a transaction that drains A. The front nonce is present, so the
     * run read as "live" forever; onBlockApplied must re-check the run against the balance.
     */
    @Test
    void drainedSenderRunIsPurgedWhenABlockIsApplied() {
        accounts.balances.put(sender, 1_000L);
        Transaction first = send(100, 0, 0);
        assertEquals(ExecutionStatus.SUCCESS, mempool.addTransaction(first));
        for (int n = 1; n <= 4; n++) {
            assertEquals(ExecutionStatus.SUCCESS, mempool.addTransaction(send(100, 0, n)));
        }
        // Nonce 0 confirms and the confirmed balance collapses to 250: nonces 1, 2 stay affordable.
        accounts.nonces.put(sender, 1L);
        accounts.balances.put(sender, 250L);
        mempool.onBlockApplied(blockOf(first));
        assertEquals(2, mempool.size(), "only the unaffordable tail (nonces 3, 4) is dropped");
        assertEquals(2, mempool.getTransactionsForBlock(10).size());

        // Fully drained: the whole remaining run goes.
        accounts.balances.put(sender, 50L);
        mempool.onBlockApplied(blockOf());
        assertEquals(0, mempool.size(), "an unaffordable live run must not pin slots");
    }

    /**
     * POOL-11 — Pin pool slots through a reorg: the unaffordable run a pop strands (balance back
     * below the run's cost) is purged by {@code revalidate}, which the sync loop runs once a
     * reorg settles, without waiting for some later block to apply.
     */
    @Test
    void drainedSenderRunIsPurgedWhenTheChainReorganizes() {
        accounts.balances.put(sender, 1_000L);
        for (int n = 0; n < 4; n++) {
            assertEquals(ExecutionStatus.SUCCESS, mempool.addTransaction(send(100, 0, n)));
        }
        // A reorg replaces a branch that credited the sender: no block applies, balance collapses.
        accounts.balances.put(sender, 250L);
        assertEquals(4, mempool.size(), "nothing re-checks the pool until revalidate runs");
        mempool.revalidate();
        assertEquals(2, mempool.size(), "only the affordable prefix (nonces 0, 1) survives");
        assertEquals(2, mempool.getTransactionsForBlock(10).size());
    }

    /** A transfer from {@code from} paying exactly {@code fee}: the small end of the fee market. */
    private Transaction payTransfer(Account from, long nonce, long fee) {
        Transaction t = Transaction.of(from.address(), PublicAddress.random(), new TransactionAmount(1),
            from.key(), new TransactionAmount(fee), 1000L + nonce, params.chainId(), nonce);
        t.sign(from.priv());
        return t;
    }

    /** A pool whose consensus floor is 10, with explicit byte budgets. */
    private MemPool flooredPool(int maxSize, long maxBytes, long maxBytesPerSender) {
        return new MemPool(params.toBuilder().minFee(10).build(), verifier, accounts, maxSize, 1024,
            System::currentTimeMillis, maxBytes, maxBytesPerSender);
    }

    /**
     * POOL-13 — Fill a block at a per-transaction price: selection ranked by the absolute fee, so a
     * 30 KiB payload paying 100 outranked a transfer paying 50 although it pays a few thousandths
     * per byte, and 31 payloads of 128 KiB at the minimum fee filled a 4 MiB block ahead of anything
     * cheaper per byte. Selection now ranks by fee per serialized byte.
     */
    @Test
    void selectionRanksByFeePerByteNotByAbsoluteFee() {
        MemPool pool = new MemPool(params, verifier, accounts, 100);
        Transaction heavy = boxTx(fundedAccount(), 0, 100, new byte[30 << 10]);
        Transaction light = payTransfer(fundedAccount(), 0, 50);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(heavy));
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(light));

        List<Transaction> one = pool.getTransactionsForBlock(1);
        assertEquals(light.hashContents(), one.get(0).hashContents(),
            "the transfer pays more per byte; the payload pays more in total only");
        assertEquals(2, pool.getTransactionsForBlock(2).size(), "the payload is still minable, just behind");
    }

    /**
     * POOL-13 — Starve small transactions behind minimum-fee payload: the byte budget (POOL-12) bounds
     * what the pool retains, so payloads at the minimum fee from a few accounts filled it, and every
     * honest transfer was refused QUEUE_FULL until blocks drained it. A newcomer paying a higher rate
     * per byte now displaces the cheapest live tail instead.
     */
    @Test
    void largeMinimumFeePayloadCannotStarveSmallTransactions() {
        byte[] payload = new byte[30 << 10];
        Account a = fundedAccount();
        Account b = fundedAccount();
        long each = billed(boxTx(a, 0, 10, payload));
        // Eight payloads fill the pool by bytes, leaving less than one transfer of slack.
        MemPool pool = flooredPool(10_000, 8 * each + 50, 4 * each + 50);
        for (long nonce = 0; nonce < 4; nonce++) {
            for (Account attacker : List.of(a, b)) {
                assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(boxTx(attacker, nonce, 10, payload)));
            }
        }
        assertEquals(8 * each, pool.retainedBytes());

        Transaction small = payTransfer(fundedAccount(), 0, 10); // the same minimum fee, far fewer bytes
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(small),
            "an honest transfer is not refused behind payload that pays less per byte");
        assertEquals(8, pool.size(), "exactly one payload made room");
        assertEquals(7 * each + billed(small), pool.retainedBytes(), "the victim's bytes were released");
    }

    /**
     * POOL-13 — Evict from the middle of a run: the pool's lowest-rate transaction here is a's front,
     * but a's tail sits above it in the same run, so evicting the front would strand the tail. The
     * cheapest TAIL goes instead, and a newcomer that outbids only the front cannot reach it.
     */
    @Test
    void evictionTakesTheTailOfARunNeverItsMiddle() {
        byte[] payload = new byte[30 << 10];
        Account a = fundedAccount();
        Account b = fundedAccount();
        long each = billed(boxTx(a, 0, 10, payload));
        MemPool pool = flooredPool(10_000, 3 * each + 50, 3 * each + 50);
        Transaction aFront = boxTx(a, 0, 10, payload); // rate 10: the lowest in the pool
        Transaction aTail = boxTx(a, 1, 100, payload); // rate 100: above the front, in the same run
        Transaction bOnly = boxTx(b, 0, 30, payload); // rate 30: the cheapest tail
        for (Transaction t : List.of(aFront, aTail, bOnly)) {
            assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(t));
        }

        Transaction newcomer = boxTx(fundedAccount(), 0, 50, payload); // rate 50: above the front, below a's tail
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(newcomer));
        assertFalse(pool.contains(bOnly.hashContents()), "the cheapest tail is the victim");
        assertTrue(pool.contains(aFront.hashContents()), "a front beneath a higher tail is never taken");
        assertTrue(pool.contains(aTail.hashContents()));
    }

    /**
     * POOL-13 — Full by COUNT yields the cheapest live transaction to a higher bidder: a ready
     * newcomer paying more per byte than the lowest live transaction takes its slot, where a full
     * pool of live traffic used to refuse every newcomer.
     */
    @Test
    void aPoolFullByCountYieldsItsCheapestLiveTransactionToAHigherBidder() {
        MemPool pool = new MemPool(params, verifier, accounts, 2);
        Transaction cheap = payTransfer(fundedAccount(), 0, 10);
        Transaction dear = payTransfer(fundedAccount(), 0, 30);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(cheap));
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(dear));

        Transaction higher = payTransfer(fundedAccount(), 0, 20);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(higher));
        assertFalse(pool.contains(cheap.hashContents()), "the cheapest live transaction yields");
        assertTrue(pool.contains(dear.hashContents()));
        assertEquals(2, pool.size());
    }

    /**
     * POOL-13 — Equal pay evicts nobody: a newcomer at the same rate as the cheapest live
     * transaction of a full pool is refused, so an honest transaction cannot churn another one out.
     */
    @Test
    void anEqualRateNewcomerEvictsNobody() {
        MemPool pool = new MemPool(params, verifier, accounts, 1);
        Transaction incumbent = payTransfer(fundedAccount(), 0, 10);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(incumbent));
        assertEquals(ExecutionStatus.QUEUE_FULL, pool.addTransaction(payTransfer(fundedAccount(), 0, 10)));
        assertTrue(pool.contains(incumbent.hashContents()));
        assertEquals(1, pool.size());
    }

    /**
     * POOL-13 — A newcomer displaces as many tails as it needs, or none: a 60 KiB payload bidding above
     * two cheap 30 KiB tails takes both, while with only one cheaper tail to spare it takes nothing,
     * and the pool stays exactly as it was (the byte budget is planned before anything is removed).
     */
    @Test
    void aNewcomerDisplacesAsManyTailsAsItNeedsOrNone() {
        byte[] payload = new byte[30 << 10];
        byte[] large = new byte[60 << 10];
        Account a = fundedAccount();
        Account b = fundedAccount();
        Account c = fundedAccount();
        long each = billed(boxTx(a, 0, 10, payload));
        MemPool pool = flooredPool(10_000, 3 * each + 50, 3 * each + 50);
        Transaction cheapA = boxTx(a, 0, 10, payload);
        Transaction dearB = boxTx(b, 0, 2_000, payload); // above the newcomer's rate per byte: not displaceable
        Transaction cheapC = boxTx(c, 0, 10, payload);
        for (Transaction t : List.of(cheapA, dearB, cheapC)) {
            assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(t));
        }
        Transaction newcomer = boxTx(fundedAccount(), 0, 1_000, large);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(newcomer));
        assertFalse(pool.contains(cheapA.hashContents()));
        assertFalse(pool.contains(cheapC.hashContents()));
        assertTrue(pool.contains(dearB.hashContents()));
        assertEquals(billed(dearB) + billed(newcomer), pool.retainedBytes(), "both victims' bytes released");

        MemPool scarce = flooredPool(10_000, 3 * each + 50, 3 * each + 50);
        Transaction onlyCheap = boxTx(a, 0, 10, payload);
        Transaction dearC = boxTx(c, 0, 2_000, payload);
        assertEquals(ExecutionStatus.SUCCESS, scarce.addTransaction(onlyCheap));
        assertEquals(ExecutionStatus.SUCCESS, scarce.addTransaction(boxTx(b, 0, 2_000, payload)));
        assertEquals(ExecutionStatus.SUCCESS, scarce.addTransaction(dearC));
        assertEquals(ExecutionStatus.QUEUE_FULL, scarce.addTransaction(boxTx(fundedAccount(), 0, 1_000, large)),
            "one cheaper tail cannot make room for a newcomer that needs two");
        assertTrue(scarce.contains(onlyCheap.hashContents()), "a refused newcomer evicts nothing");
        assertEquals(3 * each, scarce.retainedBytes());
    }

    /**
     * POOL-13 — A gapped newcomer displaces no live transaction: it is not minable at once, so the
     * slot it takes is one no block can spend, and when the pool is full it may not evict a transaction
     * that is. A ready newcomer at the same rate does evict.
     */
    @Test
    void aGappedNewcomerDisplacesNoLiveTransaction() {
        MemPool pool = new MemPool(params, verifier, accounts, 2);
        Transaction h = payTransfer(fundedAccount(), 0, 10);
        Transaction h2 = payTransfer(fundedAccount(), 0, 10);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(h));
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(h2));

        Transaction gapped = payTransfer(fundedAccount(), 5, 1000); // nonce 5 over a gap at 0
        assertEquals(ExecutionStatus.QUEUE_FULL, pool.addTransaction(gapped));
        assertTrue(pool.contains(h.hashContents()), "a gapped newcomer evicts no live transaction");
        assertTrue(pool.contains(h2.hashContents()), "a gapped newcomer evicts no live transaction");
        assertEquals(2, pool.size());

        Transaction ready = payTransfer(fundedAccount(), 0, 1000);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(ready));
        assertTrue(pool.contains(ready.hashContents()));
        assertEquals(2, pool.size());
    }

    /**
     * POOL-13 — A parked victim is chosen by rate per byte, as selection is: the parked transaction with
     * the lowest absolute fee is a small one at a high rate, so a gapped newcomer that outbids the big
     * low-rate payload displaces the payload and keeps the small transaction.
     */
    @Test
    void aParkedVictimIsChosenByRateNotByAbsoluteFee() {
        MemPool pool = new MemPool(params, verifier, accounts, 2);
        Transaction smallParked = payTransfer(fundedAccount(), 5, 50); // lowest fee, high rate
        Transaction bigParked = boxTx(fundedAccount(), 5, 100, new byte[30 << 10]); // lowest rate
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(smallParked));
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(bigParked));

        Transaction gapped = payTransfer(fundedAccount(), 5, 80); // outbids the payload per byte
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(gapped));
        assertFalse(pool.contains(bigParked.hashContents()), "the lowest-rate parked transaction yields");
        assertTrue(pool.contains(smallParked.hashContents()));
    }

    /**
     * POOL-13 — A run gives up its tail before its front, and its front only when the newcomer also outbids
     * the front: displacing the tail exposes the front, which is offered next, and taken only if the
     * newcomer still needs the room and pays more per byte than it.
     */
    @Test
    void aRunsTailIsDisplacedBeforeItsFront() {
        byte[] payload = new byte[30 << 10];
        Account a = fundedAccount();
        long each = billed(boxTx(a, 0, 10, payload));
        byte[] large = new byte[60 << 10];

        MemPool tailAlone = flooredPool(10_000, 2 * each + 50, 2 * each + 50);
        Transaction front = boxTx(a, 0, 10, payload);
        Transaction tail = boxTx(a, 1, 30, payload);
        assertEquals(ExecutionStatus.SUCCESS, tailAlone.addTransaction(front));
        assertEquals(ExecutionStatus.SUCCESS, tailAlone.addTransaction(tail));
        assertEquals(ExecutionStatus.SUCCESS, tailAlone.addTransaction(boxTx(fundedAccount(), 0, 50, payload)));
        assertFalse(tailAlone.contains(tail.hashContents()), "the tail makes the room alone");
        assertTrue(tailAlone.contains(front.hashContents()), "the front stays when the tail was enough");

        MemPool outbid = flooredPool(10_000, 2 * each + 50, 2 * each + 50);
        Transaction front2 = boxTx(a, 0, 10, payload);
        Transaction tail2 = boxTx(a, 1, 30, payload);
        assertEquals(ExecutionStatus.SUCCESS, outbid.addTransaction(front2));
        assertEquals(ExecutionStatus.SUCCESS, outbid.addTransaction(tail2));
        Transaction newcomer = boxTx(fundedAccount(), 0, 1_000, large);
        assertEquals(ExecutionStatus.SUCCESS, outbid.addTransaction(newcomer));
        assertFalse(outbid.contains(tail2.hashContents()));
        assertFalse(outbid.contains(front2.hashContents()), "the front goes too when the newcomer outbids it");
        assertEquals(billed(newcomer), outbid.retainedBytes(), "both victims' bytes released");
    }

    /**
     * POOL-13 — A newcomer that outbids a run's tail but not its front cannot make room: the tail's
     * displacement would expose a front the newcomer does not outbid, so the admission is refused and the
     * run stays whole.
     */
    @Test
    void aRunIsNotBrokenByANewcomerThatCannotOutbidItsFront() {
        byte[] payload = new byte[30 << 10];
        Account a = fundedAccount();
        long each = billed(boxTx(a, 0, 10, payload));
        MemPool pool = flooredPool(10_000, 2 * each + 50, 2 * each + 50);
        Transaction front = boxTx(a, 0, 100, payload); // rate above the newcomer
        Transaction tail = boxTx(a, 1, 30, payload); // rate below the newcomer
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(front));
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(tail));

        Transaction newcomer = boxTx(fundedAccount(), 0, 100, new byte[60 << 10]);
        assertEquals(ExecutionStatus.QUEUE_FULL, pool.addTransaction(newcomer));
        assertTrue(pool.contains(front.hashContents()));
        assertTrue(pool.contains(tail.hashContents()), "a refused newcomer evicts no part of the run");
        assertEquals(2 * each, pool.retainedBytes());
    }

    /** A funded account with its own keys, for the byte-budget tests that need several senders. */
    private record Account(PublicKey key, PrivateKey priv, PublicAddress address) {}

    private Account fundedAccount() {
        var pair = generateKeyPairTyped();
        Account account = new Account(pair.publicKey(), pair.privateKey(), PublicAddress.of(pair.publicKey()));
        accounts.balances.put(account.address(), 1_000_000L);
        return account;
    }

    /**
     * A contract call carrying {@code data} on the wire: gas-less and fee-less (a contract's fee field
     * is reserved). The one kind that still carries the codec's whole 128 KiB, since a box or token
     * payload is capped at admission by its own grammar.
     */
    private Transaction callTx(Account from, long nonce, byte[] data) {
        Transaction t = TransactionImpl.builder()
            .from(from.address()).to(PublicAddress.random())
            .amount(new TransactionAmount(0)).fee(new TransactionAmount(0))
            .chainId(params.chainId()).nonce(nonce).signingKey(from.key())
            .timestamp(1000L + nonce)
            .kind(TransactionKind.CALL)
            .data(data).gasLimit(0).gasPrice(0)
            .build();
        t.sign(from.priv());
        return t;
    }

    /**
     * A box create carrying {@code data}, for the tests that need the payload to carry a fee. A box
     * payload is capped by the box size, so it stays under 64 KiB.
     */
    private Transaction boxTx(Account from, long nonce, long fee, byte[] data) {
        Transaction t = TransactionImpl.builder()
            .from(from.address()).to(PublicAddress.random())
            .amount(new TransactionAmount(0)).fee(new TransactionAmount(fee))
            .chainId(params.chainId()).nonce(nonce).signingKey(from.key())
            .timestamp(1000L + nonce)
            .kind(TransactionKind.BOX_CREATE)
            .data(data).gasLimit(0).gasPrice(0)
            .build();
        t.sign(from.priv());
        return t;
    }

    private Transaction transferBy(Account from, long nonce) {
        Transaction t = Transaction.of(from.address(), PublicAddress.random(), new TransactionAmount(1),
            from.key(), new TransactionAmount(1), 1000L + nonce, params.chainId(), nonce);
        t.sign(from.priv());
        return t;
    }

    /** The bytes a pooled transaction must be billed, written out independently of the pool. */
    private static long billed(Transaction t) {
        return t.sizeBytes() + (t.kind() == TransactionKind.TRANSFER ? t.data().length : 0);
    }

    private MemPool budgetedPool(int maxSize, long maxBytes, long maxBytesPerSender) {
        return new MemPool(params, verifier, accounts, maxSize, 1024, System::currentTimeMillis,
            maxBytes, maxBytesPerSender);
    }

    /**
     * POOL-12 — Exhaust the node's heap through the pool: park 1024 nonce-gapped transactions of
     * 128 KiB per account (about 131 MiB each), relayed to every node, because the pool capped
     * transactions and not bytes. One sender now stops at its byte budget, whatever the count cap,
     * and the refusals leave no trace.
     */
    @Test
    void oneSendersGappedMaxPayloadsStopAtTheByteBudgetNotTheCountCap() {
        MemPool pool = new MemPool(params, verifier, accounts, 100_000); // the node's own count caps
        Account attacker = fundedAccount();
        byte[] payload = new byte[TransactionDto.MAX_DATA];
        long each = billed(callTx(attacker, 1, payload));
        long fits = MemPool.DEFAULT_MAX_BYTES_PER_SENDER / each;
        assertTrue(fits > 1 && fits < 1024, "the scenario needs the byte budget, not the count cap, to bind");

        for (long nonce = 1; nonce <= 1024; nonce++) { // nonce 0 is never sent: every one is parked
            assertEquals(nonce <= fits ? ExecutionStatus.SUCCESS : ExecutionStatus.QUEUE_FULL,
                pool.addTransaction(callTx(attacker, nonce, payload)), "nonce " + nonce);
        }
        assertEquals((int) fits, pool.size());
        assertEquals(fits * each, pool.retainedBytes(), "retained bytes stay bounded and exact");
        assertEquals(fits * each, pool.retainedBytes(attacker.address()));
        assertEquals(fits * each, pool.parkedBytes());

        // The refusal is local to the attacker: an honest sender is still served.
        Account honest = fundedAccount();
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(transferBy(honest, 0)));
    }

    /**
     * POOL-12 — As above, across senders: every account stays inside its own budget, yet together
     * they would exceed the pool's. The global byte budget refuses the newcomer, and does so
     * BEFORE any eviction: a refusal must not have already evicted a parked victim (POOL-04).
     */
    @Test
    void theGlobalByteBudgetRefusesBeforeItEvictsAnyone() {
        // 1 MiB overall, 512 KiB per sender, room for 11 transactions: the pool is full by count too.
        MemPool pool = budgetedPool(11, 1L << 20, 512L << 10);
        byte[] payload = new byte[100_000];
        Account a = fundedAccount();
        Account b = fundedAccount();
        long each = billed(callTx(a, 0, payload));
        for (long nonce = 0; nonce < 5; nonce++) {
            assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(callTx(a, nonce, payload)));
            assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(callTx(b, nonce, payload)));
        }
        assertEquals(ExecutionStatus.QUEUE_FULL, pool.addTransaction(callTx(a, 5, payload)),
            "a sixth payload would take its sender past 512 KiB");

        Account parker = fundedAccount();
        Transaction parked = transferBy(parker, 5); // gapped: dead weight an eviction would pick
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(parked));
        long before = pool.retainedBytes();
        assertEquals(10 * each + billed(parked), before);

        // A ready, funded newcomer is within its own budget but the pool's bytes are spent.
        Account c = fundedAccount();
        assertEquals(ExecutionStatus.QUEUE_FULL, pool.addTransaction(callTx(c, 0, payload)));
        assertTrue(pool.contains(parked.hashContents()), "the refusal must not have evicted the parked victim");
        assertEquals(before, pool.retainedBytes());
        assertEquals(11, pool.size());
    }

    /**
     * POOL-14 — Park gapped, never-mined transactions up to the whole byte budget, so the minable
     * traffic finds no room. Fully parked senders hold at most a quarter of the budget between
     * them; a sender that becomes minable leaves that quarter.
     */
    @Test
    void parkedDeadWeightIsCappedToAQuarterOfTheGlobalByteBudget() {
        MemPool pool = budgetedPool(100_000, 1L << 20, 512L << 10); // parked cap: 256 KiB
        byte[] payload = new byte[100_000];
        Account a = fundedAccount();
        long each = billed(callTx(a, 1, payload));
        assertTrue(2 * each <= (1L << 20) / 4 && 3 * each > (1L << 20) / 4,
            "the scenario needs exactly two parked payloads to fit the quarter");

        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(callTx(a, 1, payload)));
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(callTx(a, 2, payload)));
        assertEquals(ExecutionStatus.QUEUE_FULL, pool.addTransaction(callTx(a, 3, payload)),
            "a third parked payload exceeds the quarter");
        Account b = fundedAccount();
        assertEquals(ExecutionStatus.QUEUE_FULL, pool.addTransaction(callTx(b, 1, payload)),
            "the quarter is shared by every parked sender, not granted to each");
        assertEquals(2 * each, pool.parkedBytes());

        // A minable payload is not dead weight: the quarter does not bind it.
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(callTx(b, 0, payload)));
        assertEquals(2 * each, pool.parkedBytes());

        // The missing predecessor arrives: a's whole queue turns minable and leaves the quarter.
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(callTx(a, 0, new byte[10])));
        assertEquals(0, pool.parkedBytes());
        Account c = fundedAccount();
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(callTx(c, 1, payload)));
        assertEquals(each, pool.parkedBytes());
        assertTrue(pool.parkedBytes() <= pool.retainedBytes());
    }

    /**
     * POOL-14 — Launder gapped payloads through a live front: a tiny transaction at the confirmed
     * nonce makes its sender read as minable, so a tail past a gap would escape the quarter at
     * admission, then turn into dead weight the moment the front is mined. The tail is billed to
     * the quarter whether or not a front is present, so mining the front changes nothing and the
     * honest, ready newcomer that follows still finds room.
     */
    @Test
    void aLiveFrontDoesNotLaunderAGappedTailPastTheQuarter() {
        long budget = 1L << 20;
        MemPool pool = budgetedPool(100_000, budget, 512L << 10); // parked cap: 256 KiB
        byte[] payload = new byte[100_000];
        Account first = fundedAccount();
        Account second = fundedAccount();
        long each = billed(callTx(first, 2, payload));
        assertTrue(2 * each <= budget / 4 && 3 * each > budget / 4,
            "the scenario needs exactly two gapped payloads to fit the quarter");

        for (Account attacker : List.of(first, second)) {
            assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(callTx(attacker, 0, new byte[10])));
        }
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(callTx(first, 2, payload)));
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(callTx(first, 3, payload)));
        for (long nonce = 4; nonce < 8; nonce++) {
            assertEquals(ExecutionStatus.QUEUE_FULL, pool.addTransaction(callTx(first, nonce, payload)),
                "the front is live but nonce 1 is missing, so nonce " + nonce + " is gapped");
        }
        for (long nonce = 2; nonce < 8; nonce++) {
            assertEquals(ExecutionStatus.QUEUE_FULL, pool.addTransaction(callTx(second, nonce, payload)),
                "the quarter is shared by every sender's gapped tail");
        }

        // Both fronts are mined: each sender is now fully parked, yet the quarter holds.
        for (Account attacker : List.of(first, second)) {
            Transaction front = callTx(attacker, 0, new byte[10]);
            accounts.nonces.put(attacker.address(), 1L);
            pool.onBlockApplied(blockOf(front));
        }
        assertEquals(2 * each, pool.parkedBytes());
        assertTrue(pool.parkedBytes() <= budget / 4);

        Account honest = fundedAccount();
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(callTx(honest, 0, payload)),
            "a ready payload finds room: the dead weight cannot have taken the budget");
    }

    /**
     * POOL-15 — The capacity eviction is the one removal the random mix of the invariant test cannot
     * reach (its pool never fills by count): a parked victim evicted for a ready newcomer releases
     * its bytes, global, per sender and parked, and no others.
     */
    @Test
    void anEvictedParkedVictimReleasesItsBytes() {
        MemPool pool = new MemPool(params, verifier, accounts, 3);
        Account parker = fundedAccount();
        Account other = fundedAccount();
        Transaction deep = boxTx(parker, 2, 0, new byte[3000]);
        Transaction shallow = boxTx(parker, 1, 5, new byte[2000]);
        Transaction gapped = boxTx(other, 1, 5, new byte[1000]);
        for (Transaction t : List.of(shallow, deep, gapped)) {
            assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(t));
        }
        assertEquals(billed(shallow) + billed(deep) + billed(gapped), pool.parkedBytes());

        Account ready = fundedAccount();
        Transaction newcomer = boxTx(ready, 0, 5, new byte[500]);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(newcomer));

        assertFalse(pool.contains(deep.hashContents()), "the lowest-fee parked tail is the victim");
        assertEquals(billed(shallow), pool.retainedBytes(parker.address()));
        assertEquals(billed(shallow) + billed(gapped), pool.parkedBytes());
        assertEquals(billed(shallow) + billed(gapped) + billed(newcomer), pool.retainedBytes());
    }

    /**
     * POOL-15 — A parked-TTL expiry that takes only the older half of a sender's queue releases
     * exactly those bytes: the sender stays parked with what is left, and the figure follows.
     */
    @Test
    void aPartialParkedExpiryReleasesOnlyTheExpiredBytes() {
        var clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        MemPool pool = new MemPool(params, verifier, accounts, 100, 1024, clock::get,
            MemPool.DEFAULT_MAX_BYTES, MemPool.DEFAULT_MAX_BYTES_PER_SENDER);
        Account parker = fundedAccount();
        Transaction old = callTx(parker, 1, new byte[4000]);
        Transaction recent = callTx(parker, 2, new byte[3000]);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(old));
        clock.addAndGet(90 * 60 * 1000L);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(recent));
        clock.addAndGet(45 * 60 * 1000L); // the old one is 2 h 15 min old, the recent one 45 min

        pool.getTransactionsForBlock(1); // runs the lazy purge
        assertFalse(pool.contains(old.hashContents()));
        assertTrue(pool.contains(recent.hashContents()));
        assertEquals(billed(recent), pool.retainedBytes());
        assertEquals(billed(recent), pool.parkedBytes());
    }

    /**
     * POOL-12 — Grow a pooled transaction past the budget by replace-by-fee: a live transaction
     * swapped for a larger one that pays 10% more. The replacement is billed for the
     * bytes it adds, against the sender's budget and the pool's, and the original survives a refusal.
     */
    @Test
    void replaceByFeeCannotGrowARetainedTransactionPastTheBudgets() {
        // Box payloads: the largest fee-paying payload is capped by the box size, under 64 KiB.
        MemPool pool = budgetedPool(100, 90L << 10, 60L << 10);
        Account a = fundedAccount();
        Account b = fundedAccount();
        Transaction original = boxTx(a, 0, 0, new byte[36 << 10]);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(original));
        // b's tail pays more per byte than the fee-1 newcomer below, so that newcomer cannot displace it (POOL-13).
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(boxTx(b, 0, 1000, new byte[45 << 10])));
        long bytesOfB = pool.retainedBytes(b.address());

        Transaction tooBigForTheSender = boxTx(a, 0, 1, new byte[62 << 10]);
        assertEquals(ExecutionStatus.QUEUE_FULL, pool.addTransaction(tooBigForTheSender));
        Transaction tooBigForThePool = boxTx(a, 0, 1, new byte[52 << 10]); // sender fine, pool not
        assertEquals(ExecutionStatus.QUEUE_FULL, pool.addTransaction(tooBigForThePool));
        assertTrue(pool.contains(original.hashContents()), "a refused replacement leaves the original");
        assertEquals(billed(original), pool.retainedBytes(a.address()));

        // Net of the 36 KiB it replaces the swap fits; billed gross it would not (74 > 60 KiB).
        Transaction fits = boxTx(a, 0, 1, new byte[38 << 10]);
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(fits));
        assertFalse(pool.contains(original.hashContents()));
        assertEquals(billed(fits), pool.retainedBytes(a.address()), "the replaced bytes were released");
        assertEquals(billed(fits) + bytesOfB, pool.retainedBytes());
    }

    /**
     * POOL-12 — Smuggle bytes past the budget in a transfer's {@code data}: the wire form of a
     * transfer has no payload, and the content hash leaves it out, but a transfer built in process
     * can carry up to 128 KiB the pool would retain (the JSON decoder refuses them, CODEC-10, so
     * this is the second line). Those bytes are billed like any payload's.
     */
    @Test
    void aTransfersUnsignedDataIsBilledEvenThoughItIsNotOnTheWire() {
        MemPool pool = budgetedPool(100, 1L << 20, 150_000);
        Account a = fundedAccount();
        Transaction bloated = TransactionImpl.builder()
            .from(a.address()).to(PublicAddress.random())
            .amount(new TransactionAmount(1)).fee(new TransactionAmount(1))
            .chainId(params.chainId()).nonce(0).signingKey(a.key()).timestamp(1000L)
            .data(new byte[100_000]).build();
        bloated.sign(a.priv());
        assertEquals(TransactionKind.TRANSFER, bloated.kind());

        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(bloated));
        assertEquals(bloated.sizeBytes() + 100_000L, pool.retainedBytes());
        Transaction second = TransactionImpl.builder()
            .from(a.address()).to(PublicAddress.random())
            .amount(new TransactionAmount(1)).fee(new TransactionAmount(1))
            .chainId(params.chainId()).nonce(1).signingKey(a.key()).timestamp(1001L)
            .data(new byte[100_000]).build();
        second.sign(a.priv());
        assertEquals(ExecutionStatus.QUEUE_FULL, pool.addTransaction(second));
    }

    /**
     * POOL-15 — Wedge the pool shut through its own bookkeeping: a removal path that forgets to
     * release bytes leaves phantom bytes that grow with every add-and-remove cycle until the budget
     * refuses everyone. After a random mix of add, replace, expire, mine and revalidate, the
     * counters, global and per sender and parked, equal what the pooled transactions add up to.
     * The mix never evicts: the pool's 24-transaction cap is four senders at their six-transaction
     * cap, so a full pool refuses every newcomer at the per-sender check before any eviction runs.
     * POOL-15's deterministic test covers the eviction path.
     */
    @Test
    void retainedByteCountersEqualTheRecomputedSumAfterAnyMixOfOperations() {
        var clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        MemPool pool = new MemPool(params, verifier, accounts, 24, 6, clock::get, 160L << 10, 64L << 10);
        var random = new java.util.Random(0x5EEDL);
        List<Account> senders = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            senders.add(fundedAccount());
        }
        Map<rhizome.crypto.SHA256Hash, Transaction> everSubmitted = new java.util.LinkedHashMap<>();
        Map<String, Integer> lost = new HashMap<>();

        for (int step = 0; step < 1500; step++) {
            Map<rhizome.crypto.SHA256Hash, Transaction> before = pooled(pool, everSubmitted);
            String op;
            int roll = random.nextInt(100);
            Account who = senders.get(random.nextInt(senders.size()));
            long confirmed = accounts.confirmedNextNonce(who.address());
            if (roll < 55) {
                op = "add";
                Transaction t = randomTx(random, who, confirmed + random.nextInt(8), random.nextInt(60));
                everSubmitted.put(t.hashContents(), t);
                pool.addTransaction(t);
            } else if (roll < 70 && !before.isEmpty()) {
                op = "replace";
                Transaction old = new java.util.ArrayList<>(before.values()).get(random.nextInt(before.size()));
                Account owner = senders.stream().filter(x -> x.address().equals(old.from())).findFirst().orElseThrow();
                Transaction t = randomTx(random, owner, old.nonce(), old.fee().amount() * 2 + 2);
                everSubmitted.put(t.hashContents(), t);
                pool.addTransaction(t);
            } else if (roll < 80) {
                op = "expire";
                clock.addAndGet(3 * 60 * 60 * 1000L);
                pool.getTransactionsForBlock(1);
            } else if (roll < 92) {
                op = "mine";
                List<Transaction> selected = pool.getTransactionsForBlock(1 + random.nextInt(6));
                for (Transaction t : selected) {
                    accounts.nonces.put(t.from(), t.nonce() + 1);
                }
                pool.onBlockApplied(blockOf(selected.toArray(Transaction[]::new)));
            } else {
                op = "revalidate";
                if (random.nextBoolean()) {
                    accounts.balances.put(who.address(), (long) random.nextInt(200)); // drained by a confirmed spend
                } else if (confirmed > 0) {
                    accounts.nonces.put(who.address(), confirmed - 1); // a reorg lowered the nonce
                }
                pool.revalidate();
                accounts.balances.put(who.address(), 1_000_000L); // the sender is funded again for the next step
            }

            Map<rhizome.crypto.SHA256Hash, Transaction> after = pooled(pool, everSubmitted);
            before.keySet().removeAll(after.keySet());
            lost.merge(op, before.size(), Integer::sum);
            assertCountersMatch(pool, after.values(), senders, "step " + step + " (" + op + ")");
        }
        for (String path : List.of("add", "replace", "expire", "mine", "revalidate")) {
            assertTrue(lost.getOrDefault(path, 0) > 0, "the mix never exercised removal by " + path);
        }
    }

    private Map<rhizome.crypto.SHA256Hash, Transaction> pooled(MemPool pool,
            Map<rhizome.crypto.SHA256Hash, Transaction> everSubmitted) {
        Map<rhizome.crypto.SHA256Hash, Transaction> in = new java.util.LinkedHashMap<>();
        everSubmitted.forEach((hash, t) -> {
            if (pool.contains(hash)) {
                in.put(hash, t);
            }
        });
        return in;
    }

    /** A transfer carrying unsigned data, or a box create carrying a payload, of random size. */
    private Transaction randomTx(java.util.Random random, Account from, long nonce, long fee) {
        byte[] data = new byte[random.nextInt(24 << 10)];
        long timestamp = 1000L + random.nextInt(1_000_000);
        var builder = TransactionImpl.builder()
            .from(from.address()).to(PublicAddress.random())
            .amount(new TransactionAmount(0)).fee(new TransactionAmount(fee))
            .chainId(params.chainId()).nonce(nonce).signingKey(from.key()).timestamp(timestamp)
            .data(data);
        if (random.nextBoolean()) {
            builder.kind(TransactionKind.BOX_CREATE).data(new byte[Math.max(1, data.length)]).gasLimit(0).gasPrice(0);
        }
        Transaction t = builder.build();
        t.sign(from.priv());
        return t;
    }

    private void assertCountersMatch(MemPool pool, java.util.Collection<Transaction> pooled,
                                     List<Account> senders, String when) {
        assertEquals(pooled.size(), pool.size(), when);
        assertEquals(pooled.stream().mapToLong(MemPoolTest::billed).sum(), pool.retainedBytes(), when);
        long parked = 0;
        for (Account sender : senders) {
            List<Transaction> mine = pooled.stream().filter(t -> t.from().equals(sender.address())).toList();
            long bytes = mine.stream().mapToLong(MemPoolTest::billed).sum();
            assertEquals(bytes, pool.retainedBytes(sender.address()), when);
            Map<Long, Transaction> byNonce = new HashMap<>();
            mine.forEach(t -> byNonce.put(t.nonce(), t));
            long live = 0; // the contiguous run from the confirmed nonce is minable, the rest is parked
            for (long nonce = accounts.confirmedNextNonce(sender.address()); byNonce.containsKey(nonce); nonce++) {
                live += billed(byNonce.get(nonce));
            }
            parked += bytes - live;
        }
        assertEquals(parked, pool.parkedBytes(), when);
        assertTrue(pool.retainedBytes() <= 160L << 10, when);
    }

    /** The budgets are inert for honest traffic: small transfers, a few of them parked. */
    @Test
    void honestSmallTrafficIsUnaffectedByTheByteBudgets() {
        MemPool pool = new MemPool(params, verifier, accounts, 100_000);
        long expected = 0;
        List<Account> honest = List.of(fundedAccount(), fundedAccount(), fundedAccount());
        for (long nonce = 0; nonce < 100; nonce++) {
            for (Account a : honest) {
                Transaction t = transferBy(a, nonce);
                assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(t));
                expected += billed(t);
            }
        }
        Transaction parked = transferBy(honest.get(0), 150); // one nonce gap is a normal thing
        assertEquals(ExecutionStatus.SUCCESS, pool.addTransaction(parked));
        expected += billed(parked);

        assertEquals(301, pool.size());
        assertEquals(expected, pool.retainedBytes());
        assertEquals(billed(parked), pool.parkedBytes(), "only the gapped transaction is billed to the quarter");
    }

    private rhizome.core.block.Block blockOf(Transaction... txs) {
        var b = rhizome.core.block.BlockImpl.builder().id(2).timestamp(5_000L)
            .difficulty(params.genesisDifficulty()).lastBlockHash(rhizome.crypto.SHA256Hash.empty()).build();
        for (Transaction t : txs) {
            b.addTransaction(t);
        }
        return b;
    }
}
