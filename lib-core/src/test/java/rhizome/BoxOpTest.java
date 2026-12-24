package rhizome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static rhizome.crypto.Crypto.generateKeyPairTyped;

import java.util.List;
import java.util.Set;

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import rhizome.core.block.Block;
import rhizome.core.block.BlockImpl;
import rhizome.core.blockchain.Executor;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.box.Box;
import rhizome.core.box.BoxPayload;
import rhizome.core.box.BoxProcessor;
import rhizome.core.box.BoxRegister;
import rhizome.core.box.DefaultBoxProcessor;
import rhizome.core.box.InMemoryBoxStore;
import rhizome.crypto.PrivateKey;
import rhizome.crypto.PublicKey;
import rhizome.crypto.SHA256Hash;
import rhizome.core.ledger.InMemoryLedger;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.core.transaction.TransactionImpl;
import rhizome.core.transaction.TransactionKind;

class BoxOpTest {

    // Small storage period so rent tests reach expiry at reasonable heights.
    private final NetworkParameters params = NetworkParameters.testnet().toBuilder()
        .storagePeriodBlocks(10).storageFeeFactor(1).minValuePerByte(1).build();

    private InMemoryLedger ledger;
    private InMemoryBoxStore boxStore;
    private BoxProcessor boxes;
    private PublicKey senderKey;
    private PrivateKey senderPrivate;
    private PublicAddress sender;
    private PublicAddress miner;

    @BeforeEach
    void setUp() {
        ledger = new InMemoryLedger();
        boxStore = new InMemoryBoxStore();
        boxes = new DefaultBoxProcessor(boxStore, params);
        var pair = generateKeyPairTyped();
        senderKey = pair.publicKey();
        senderPrivate = pair.privateKey();
        sender = PublicAddress.of(senderKey);
        miner = PublicAddress.random();
        ledger.createWallet(sender);
        ledger.deposit(sender, new TransactionAmount(1_000_000L));
    }

    // ---- helpers ----

    private Transaction signedBox(TransactionKind kind, PublicAddress to, byte[] data,
                                  long value, long fee, long nonce) {
        var tx = TransactionImpl.builder()
            .from(sender).to(to).signingKey(senderKey)
            .amount(new TransactionAmount(value)).fee(new TransactionAmount(fee))
            .chainId(params.chainId()).nonce(nonce).timestamp(1234L)
            .kind(kind).data(data).gasLimit(0).gasPrice(0)
            .build();
        tx.sign(senderPrivate);
        return tx;
    }

    private Transaction create(long value, long nonce, BoxRegister... regs) {
        return signedBox(TransactionKind.BOX_CREATE, sender, BoxPayload.encodeCreate(List.of(regs)),
            value, 0, nonce);
    }

    private Transaction update(byte[] boxId, long topup, long nonce, BoxRegister... regs) {
        return signedBox(TransactionKind.BOX_UPDATE, sender, BoxPayload.encodeUpdate(boxId, List.of(regs)),
            topup, 0, nonce);
    }

    private Transaction spend(byte[] boxId, long nonce) {
        return signedBox(TransactionKind.BOX_SPEND, sender, BoxPayload.encodeTarget(boxId), 0, 0, nonce);
    }

    private Transaction collect(byte[] boxId) {
        return collect(boxId, miner);
    }

    private Transaction collect(byte[] boxId, PublicAddress to) {
        return TransactionImpl.builder()
            .kind(TransactionKind.BOX_COLLECT).from(PublicAddress.empty()).to(to)
            .amount(new TransactionAmount(0)).fee(new TransactionAmount(0)).isTransactionFee(false)
            .chainId(params.chainId()).nonce(0).timestamp(1234L)
            .data(BoxPayload.encodeTarget(boxId)).build();
    }

    private Transaction coinbase(long height) {
        return Transaction.of(miner, new TransactionAmount(params.miningReward(height)));
    }

    private Block block(long height, Transaction... txs) {
        var b = BlockImpl.builder().id((int) height).timestamp(5000)
            .difficulty(params.genesisDifficulty()).lastBlockHash(SHA256Hash.empty()).build();
        for (Transaction t : txs) {
            b.addTransaction(t);
        }
        return b;
    }

    private ExecutionStatus execute(Block b) {
        return Executor.executeBlock(b, ledger, (SHA256Hash h) -> false, params, null, null, boxes);
    }

    private ExecutionStatus executeWith(Block b, Set<SHA256Hash> executed) {
        return Executor.executeBlock(b, ledger, executed::contains, params, null, null, boxes);
    }

    // ---- create ----

    @Test
    void createLocksValueAndStoresBox() {
        long start = ledger.getWalletValue(sender).amount();
        assertEquals(ExecutionStatus.SUCCESS,
            execute(block(2, coinbase(2), create(5000, 0, BoxRegister.string("hello")))));

        Box box = boxes.getCommitted(Box.deriveId(sender, 0));
        assertNotNull(box);
        assertEquals(5000, box.value());
        assertEquals(List.of(BoxRegister.string("hello")), box.registers());
        // Value left the ledger into the box.
        assertEquals(start - 5000, ledger.getWalletValue(sender).amount());
    }

    @Test
    void createBelowDustFloorSoftRevertsAndKeepsBlockValid() {
        // A box with one 8-byte register serializes to 82 (header) + 11 = 93 bytes; min value = 93.
        // A box precondition failure is a soft revert (Ethereum-style): the block stays valid, no
        // box is created and the would-be locked value is not debited. Aborting the block instead
        // would let a bad box op poison the mempool and halt production network-wide (audit).
        long before = ledger.getWalletValue(sender).amount();
        assertEquals(ExecutionStatus.SUCCESS,
            execute(block(2, coinbase(2), create(10, 0, BoxRegister.i64(1)))));
        assertNull(boxes.getCommitted(Box.deriveId(sender, 0))); // not created
        assertEquals(before, ledger.getWalletValue(sender).amount()); // nothing locked
    }

    @Test
    void createRejectedBeforeActivationHeight() {
        NetworkParameters gated = params.toBuilder().boxActivationHeight(100).build();
        var status = Executor.executeBlock(block(2, coinbase(2), create(5000, 0)),
            ledger, (SHA256Hash h) -> false, gated, null, null, boxes);
        assertEquals(ExecutionStatus.BOX_UNAVAILABLE, status);
    }

    @Test
    void createRejectedWithoutBoxProcessor() {
        var status = Executor.executeBlock(block(2, coinbase(2), create(5000, 0)),
            ledger, (SHA256Hash h) -> false, params, null, null, null);
        assertEquals(ExecutionStatus.BOX_UNAVAILABLE, status);
    }

    @Test
    void createRejectsNonzeroGas() {
        var tx = TransactionImpl.builder()
            .from(sender).to(sender).signingKey(senderKey)
            .amount(new TransactionAmount(5000)).fee(new TransactionAmount(0))
            .chainId(params.chainId()).nonce(0).timestamp(1L)
            .kind(TransactionKind.BOX_CREATE).data(BoxPayload.encodeCreate(List.of()))
            .gasLimit(1).gasPrice(1).build();
        tx.sign(senderPrivate);
        assertEquals(ExecutionStatus.BOX_PAYLOAD_INVALID, execute(block(2, coinbase(2), tx)));
    }

    // ---- update ----

    @Test
    void updateByOwnerReplacesRegistersAndToppingUpValueWithoutMovingTheRentClock() {
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(5000, 0))));
        byte[] id = Box.deriveId(sender, 0);
        assertEquals(ExecutionStatus.SUCCESS,
            execute(block(7, coinbase(7), update(id, 1000, 1, BoxRegister.i64(99)))));

        Box box = boxes.getCommitted(id);
        assertEquals(6000, box.value());
        assertEquals(List.of(BoxRegister.i64(99)), box.registers());
        // 5 blocks elapsed < one period (10): no period was paid, so the clock stays put (D2).
        assertEquals(2, box.rentPaidHeight());
        assertEquals(2, box.createdHeight());  // creation preserved
    }

    @Test
    void updateByNonOwnerRejected() {
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(5000, 0))));
        byte[] id = Box.deriveId(sender, 0);
        // A different signer tries to update the box.
        var otherPair = generateKeyPairTyped();
        PublicKey otherKey = otherPair.publicKey();
        PrivateKey otherPriv = otherPair.privateKey();
        PublicAddress other = PublicAddress.of(otherKey);
        ledger.createWallet(other);
        ledger.deposit(other, new TransactionAmount(10_000));
        var tx = TransactionImpl.builder().from(other).to(other).signingKey(otherKey)
            .amount(new TransactionAmount(0)).fee(new TransactionAmount(0))
            .chainId(params.chainId()).nonce(0).timestamp(1L)
            .kind(TransactionKind.BOX_UPDATE).data(BoxPayload.encodeUpdate(id, List.of()))
            .build();
        tx.sign(otherPriv);
        // Soft revert: a non-owner update does not invalidate the block; the box is left untouched.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(3, coinbase(3), tx)));
        Box box = boxes.getCommitted(id);
        assertEquals(sender, box.owner());   // ownership unchanged
        assertEquals(5000, box.value());     // value unchanged
    }

    // ---- spend ----

    @Test
    void spendReturnsValueAndDeletesBox() {
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(5000, 0))));
        byte[] id = Box.deriveId(sender, 0);
        long before = ledger.getWalletValue(sender).amount();
        assertEquals(ExecutionStatus.SUCCESS, execute(block(3, coinbase(3), spend(id, 1))));
        assertNull(boxes.getCommitted(id));
        assertEquals(before + 5000, ledger.getWalletValue(sender).amount());
    }

    @Test
    void spendByNonOwnerRejectedAndCannotStealTheDeposit() {
        // The highest-value box authorization gate (audit: no prior negative test): BOX_SPEND releases
        // the full locked deposit to the signer. A non-owner spend must NOT delete the box or move its
        // value to the attacker; it is a soft revert (the block stays valid) with the box untouched.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(5000, 0))));
        byte[] id = Box.deriveId(sender, 0);

        var otherPair = generateKeyPairTyped();
        PublicKey otherKey = otherPair.publicKey();
        PrivateKey otherPriv = otherPair.privateKey();
        PublicAddress other = PublicAddress.of(otherKey);
        ledger.createWallet(other);
        ledger.deposit(other, new TransactionAmount(10_000));
        long attackerBefore = ledger.getWalletValue(other).amount();

        var tx = TransactionImpl.builder().from(other).to(other).signingKey(otherKey)
            .amount(new TransactionAmount(0)).fee(new TransactionAmount(0))
            .chainId(params.chainId()).nonce(0).timestamp(1L)
            .kind(TransactionKind.BOX_SPEND).data(BoxPayload.encodeTarget(id))
            .build();
        tx.sign(otherPriv);

        assertEquals(ExecutionStatus.SUCCESS, execute(block(3, coinbase(3), tx)));
        Box box = boxes.getCommitted(id);
        assertNotNull(box, "a non-owner spend must not delete the box");
        assertEquals(sender, box.owner());
        assertEquals(5000, box.value(), "the locked deposit must remain in the box");
        assertEquals(attackerBefore, ledger.getWalletValue(other).amount(),
            "a non-owner must not receive the box's deposit");
    }

    @Test
    void spendOfNonExistentBoxSoftRevertsAndKeepsBlockValid() {
        // BOX_NOT_FOUND is a soft revert (block stays valid), like a contract precondition failure.
        byte[] ghost = Box.deriveId(sender, 99);
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), spend(ghost, 0))));
        assertNull(boxes.getCommitted(ghost));
    }

    // ---- rent collection ----

    @Test
    void collectBeforeExpirySoftRevertsAndKeepsBlockValid() {
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(5000, 0))));
        byte[] id = Box.deriveId(sender, 0);
        // storagePeriod = 10; at height 11 the box (rentPaid=2) is only 9 blocks old.
        // Soft revert: collecting a not-yet-expired box is a no-op, not a block-invalidating error.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(11, coinbase(11), collect(id))));
        Box box = boxes.getCommitted(id);
        assertEquals(5000, box.value());        // no rent taken
        assertEquals(2, box.rentPaidHeight());  // rent clock untouched
    }

    @Test
    void collectChargesRentPreservingBoxAndPayingMiner() {
        BoxRegister reg = BoxRegister.string("keep-me");
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(5000, 0, reg))));
        byte[] id = Box.deriveId(sender, 0);
        long size = boxes.getCommitted(id).serializedSize();
        long minerBefore = ledger.getWalletValue(miner).amount(); // earned the create block's coinbase
        assertEquals(ExecutionStatus.SUCCESS, execute(block(50, coinbase(50), collect(id))));

        // Every FULL elapsed period is charged (audit M7): rentPaid=2, storagePeriod=10, collect
        // at 50 → 48 elapsed → 4 periods, so rent = 4 × size — a deeply overdue box can no longer
        // shed its debt one period per collect.
        long periods = (50 - 2) / params.storagePeriodBlocks();
        long rent = periods * size;
        Box box = boxes.getCommitted(id);
        assertNotNull(box); // partial charge: box survives
        assertEquals(5000 - rent, box.value());
        assertEquals(List.of(reg), box.registers()); // registers preserved
        // The clock advances by the 4 PAID periods only (D2): 2 + 40 = 42, the 8 blocks of the
        // fifth period stay owed-in-progress instead of being forgiven by a reset to 50.
        assertEquals(2 + periods * params.storagePeriodBlocks(), box.rentPaidHeight());
        // Miner received the rent on top of this block's reward.
        assertEquals(minerBefore + params.miningReward(50) + rent, ledger.getWalletValue(miner).amount());
    }

    @Test
    void partialCollectKeepsTheFractionalRemainderOfTheClock() {
        // Created at 2, collected at 25: 23 blocks elapsed = 2 whole periods (20) + 3 left over.
        // The clock moves to 22, not 25, so the 3 blocks already served count toward the next period.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(5000, 0))));
        byte[] id = Box.deriveId(sender, 0);
        long size = boxes.getCommitted(id).serializedSize();
        assertEquals(ExecutionStatus.SUCCESS, execute(block(25, coinbase(25), collect(id))));
        assertEquals(5000 - 2 * size, boxes.getCommitted(id).value());
        assertEquals(22, boxes.getCommitted(id).rentPaidHeight());

        // 9 blocks past the new clock: not yet collectable.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(31, coinbase(31), collect(id))));
        assertEquals(5000 - 2 * size, boxes.getCommitted(id).value());
        assertEquals(22, boxes.getCommitted(id).rentPaidHeight());

        // 10 blocks past it: due again at 32, where a reset to 25 would only make it due at 35.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(32, coinbase(32), collect(id))));
        assertEquals(5000 - 3 * size, boxes.getCommitted(id).value());
        assertEquals(32, boxes.getCommitted(id).rentPaidHeight());
    }

    @Test
    void collectTakesWholeBoxWhenValueBelowFloor() {
        // Value just above the floor so a single rent charge would drop it below: full collection.
        // size for 0 registers = 82; floor = 82; rent = 82; value 100 -> 100-82=18 < 82 => full.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(100, 0))));
        byte[] id = Box.deriveId(sender, 0);
        long minerBefore = ledger.getWalletValue(miner).amount();
        assertEquals(ExecutionStatus.SUCCESS, execute(block(50, coinbase(50), collect(id))));
        assertNull(boxes.getCommitted(id)); // box destroyed
        assertEquals(minerBefore + params.miningReward(50) + 100, ledger.getWalletValue(miner).amount());
    }

    @Test
    void collectPaysTheRentToTheMinerAndNothingToTheCollectorItNames() {
        // BURN-08: the rent a partial collect charges is miner revenue like the rent an update or
        // a spend charges (and so enters the burn pool), whoever the BOX_COLLECT names as its
        // recipient. Routing it to the named recipient let a miner name another of its own
        // addresses and take the whole rent outside the pool.
        PublicAddress collector = PublicAddress.random();
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(5000, 0))));
        byte[] id = Box.deriveId(sender, 0);
        long size = boxes.getCommitted(id).serializedSize();
        long minerBefore = ledger.getWalletValue(miner).amount();

        assertEquals(ExecutionStatus.SUCCESS, execute(block(50, coinbase(50), collect(id, collector))));

        long rent = ((50 - 2) / params.storagePeriodBlocks()) * size;
        assertEquals(5000 - rent, boxes.getCommitted(id).value());
        assertEquals(minerBefore + params.miningReward(50) + rent, ledger.getWalletValue(miner).amount(),
            "the miner is paid the collected rent on top of the subsidy");
        assertEquals(0, ledger.balanceOrZero(collector), "the named recipient is paid no rent");
    }

    @Test
    void collectOfAnAbandonedBoxPaysItsRentToTheMinerAndReleasesOnlyTheRemainderToTheCollector() {
        // BURN-08: a box that cannot pay its rent and stay above the dust floor is collected whole.
        // The accrued rent is still rent (miner, pooled); only the sub-floor remainder is the box's
        // own coin, released to the collector exactly as a spend releases it to the owner.
        // size 82, floor 82; created at 2 with 100, collected at 12: one period, rent 82, remainder 18.
        PublicAddress collector = PublicAddress.random();
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(100, 0))));
        byte[] id = Box.deriveId(sender, 0);
        long minerBefore = ledger.getWalletValue(miner).amount();

        assertEquals(ExecutionStatus.SUCCESS, execute(block(12, coinbase(12), collect(id, collector))));

        assertNull(boxes.getCommitted(id));
        assertEquals(minerBefore + params.miningReward(12) + 82, ledger.getWalletValue(miner).amount(),
            "the miner is paid the accrued rent");
        assertEquals(18, ledger.balanceOrZero(collector),
            "the collector receives only what is left of the box after its rent");
    }

    @Test
    void collectOfABoxWhoseFloorOverflowsTakesTheWholeBoxInsteadOfWrapping() {
        // The dust floor is size × minValuePerByte. No pinned profile can overflow it (at most
        // 65 536 × 1 000), but the product is a long: a wrapped floor would read as "the box can
        // pay its rent and stay above the floor" and recreate it below a floor it can never meet.
        // Like accruedRent, the floor saturates, so such a box is the abandoned case: the miner
        // takes the rent, the collector the remainder, the box is gone.
        PublicAddress collector = PublicAddress.random();
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(5000, 0))));
        byte[] id = Box.deriveId(sender, 0);
        assertEquals(82, boxes.getCommitted(id).serializedSize());
        long minerBefore = ledger.getWalletValue(miner).amount();

        // 82 × 2^62 = 41 × 2^63 wraps to Long.MIN_VALUE.
        NetworkParameters overflowing = params.toBuilder().minValuePerByte(1L << 62).build();
        BoxProcessor overflowingBoxes = new DefaultBoxProcessor(boxStore, overflowing);
        assertEquals(ExecutionStatus.SUCCESS,
            Executor.executeBlock(block(12, coinbase(12), collect(id, collector)), ledger,
                (SHA256Hash h) -> false, overflowing, null, null, overflowingBoxes));

        assertNull(boxes.getCommitted(id));
        assertEquals(minerBefore + params.miningReward(12) + 82, ledger.getWalletValue(miner).amount(),
            "the miner is paid the accrued rent");
        assertEquals(5000 - 82, ledger.balanceOrZero(collector),
            "the collector receives what is left of the box after its rent");
    }

    @Test
    void updatePaysAccruedRentToTheMinerNotBackToTheOwner() {
        // M7 regression: an UPDATE must pay the rent accrued so far. Create at
        // height 2 (rentPaid=2), update at 42 with topup 0: 40 elapsed / period 10 → 4 periods of
        // rent come OUT of the box and go to the miner; the owner does NOT get them back, so
        // zero-amount updates can no longer keep a box alive for free.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(5000, 0))));
        byte[] id = Box.deriveId(sender, 0);
        long size = boxes.getCommitted(id).serializedSize();
        long ownerBefore = ledger.getWalletValue(sender).amount();
        long minerBefore = ledger.getWalletValue(miner).amount();

        assertEquals(ExecutionStatus.SUCCESS, execute(block(42, coinbase(42), update(id, 0, 1))));
        long rent = ((42 - 2) / params.storagePeriodBlocks()) * size; // 4 periods
        Box box = boxes.getCommitted(id);
        assertEquals(5000 - rent, box.value());
        // The clock advances by the 4 PAID periods (2 + 40); it lands on the update height here
        // only because 40 elapsed blocks are a whole number of periods.
        assertEquals(2 + 4 * params.storagePeriodBlocks(), box.rentPaidHeight());
        assertEquals(ownerBefore, ledger.getWalletValue(sender).amount(),
            "the rent must not return to the owner");
        assertEquals(minerBefore + params.miningReward(42) + rent, ledger.getWalletValue(miner).amount());
    }

    @Test
    void updateWithinOnePeriodPaysNoRent() {
        // An update before any full period elapses charges nothing — and, since no period was
        // paid, leaves the rent clock where it was (D2). Moving the clock up to this height is the
        // loophole updateEveryPeriodMinusOneBlockStillOwesTheWholeRent exploits.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(5000, 0))));
        byte[] id = Box.deriveId(sender, 0);
        assertEquals(ExecutionStatus.SUCCESS, execute(block(11, coinbase(11), update(id, 0, 1))));
        assertEquals(5000, boxes.getCommitted(id).value());
        assertEquals(2, boxes.getCommitted(id).rentPaidHeight());
    }

    @Test
    void updateEveryPeriodMinusOneBlockStillOwesTheWholeRent() {
        // INFL-13: a zero-amount update sent one block short of each period used to charge nothing
        // (no FULL period elapsed) yet reset the clock to the current height, so the box was never
        // collectable and never paid. The clock now advances by whole PAID periods only.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(5000, 0))));
        byte[] id = Box.deriveId(sender, 0);
        long size = boxes.getCommitted(id).serializedSize();
        long period = params.storagePeriodBlocks();
        long minerBefore = ledger.getWalletValue(miner).amount();

        long totalReward = 0;
        long nonce = 1;
        // Heights 11, 20, 29, 38: each is period-1 = 9 blocks after the previous attempt.
        for (long height = 2 + period - 1; height <= 38; height += period - 1) {
            assertEquals(ExecutionStatus.SUCCESS,
                execute(block(height, coinbase(height), update(id, 0, nonce++))));
            totalReward += params.miningReward(height);
        }

        // 36 blocks elapsed since creation: three whole periods were due and have been paid, the
        // sixth block of the fourth stays pending.
        Box box = boxes.getCommitted(id);
        assertEquals(5000 - 3 * size, box.value());
        assertEquals(2 + 3 * period, box.rentPaidHeight());
        assertEquals(minerBefore + totalReward + 3 * size, ledger.getWalletValue(miner).amount(),
            "the miner collects every rent charge");
    }

    @Test
    void updateThatCannotCoverAccruedRentSoftReverts() {
        // A box too poor to pay its accrued rent and stay above the dust floor cannot advance its
        // clock: the op soft-reverts (block stays valid), leaving the box collectable/spendable.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(200, 0))));
        byte[] id = Box.deriveId(sender, 0);
        long size = boxes.getCommitted(id).serializedSize(); // 82 with 0 registers
        // At height 202: 200 elapsed → 20 periods → rent 20*82 = 1640 >> 200.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(202, coinbase(202), update(id, 0, 1))));
        Box box = boxes.getCommitted(id);
        assertEquals(200, box.value());            // untouched
        assertEquals(2, box.rentPaidHeight());     // clock NOT advanced
    }

    @Test
    void spendChargesAccruedRentCappedAtTheBoxValue() {
        // M7 regression: an owner cannot dodge collectors for years and then recover the full
        // deposit. The accrued rent (capped at what the box holds) goes to the miner; the owner
        // gets only the remainder.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(5000, 0))));
        byte[] id = Box.deriveId(sender, 0);
        long size = boxes.getCommitted(id).serializedSize();
        long ownerBefore = ledger.getWalletValue(sender).amount();
        long minerBefore = ledger.getWalletValue(miner).amount();

        // Spend at 62: 60 elapsed → 6 periods → rent 6*size; still below 5000, so partial.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(62, coinbase(62), spend(id, 1))));
        long rent = ((62 - 2) / params.storagePeriodBlocks()) * size;
        assertNull(boxes.getCommitted(id));
        assertEquals(ownerBefore + 5000 - rent, ledger.getWalletValue(sender).amount(),
            "owner recovers the deposit minus the accrued rent");
        assertEquals(minerBefore + params.miningReward(62) + rent, ledger.getWalletValue(miner).amount());
    }

    @Test
    void spendOfADeeplyOverdrawnBoxYieldsNothingAndPaysTheWholeBoxToTheMiner() {
        // Overdue beyond the deposit: the charge is capped at the box value — the box always
        // remains spendable by its owner, but yields nothing; the miner takes the whole deposit.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(200, 0))));
        byte[] id = Box.deriveId(sender, 0);
        long ownerBefore = ledger.getWalletValue(sender).amount();
        long minerBefore = ledger.getWalletValue(miner).amount();
        assertEquals(ExecutionStatus.SUCCESS, execute(block(202, coinbase(202), spend(id, 1))));
        assertNull(boxes.getCommitted(id));
        assertEquals(ownerBefore, ledger.getWalletValue(sender).amount());
        assertEquals(minerBefore + params.miningReward(202) + 200, ledger.getWalletValue(miner).amount());
    }

    @Test
    void collectsCappedPerBlock() {
        NetworkParameters capped = params.toBuilder().maxBoxCollectsPerBlock(1).build();
        // Create two expired boxes.
        assertEquals(ExecutionStatus.SUCCESS, execute(block(2, coinbase(2), create(200, 0), create(200, 1))));
        byte[] id0 = Box.deriveId(sender, 0);
        byte[] id1 = Box.deriveId(sender, 1);
        var status = Executor.executeBlock(block(50, coinbase(50), collect(id0), collect(id1)),
            ledger, (SHA256Hash h) -> false, capped, null, null, boxes);
        assertEquals(ExecutionStatus.BOX_LIMIT_EXCEEDED, status);
    }

    // ---- conservation & reorg ----

    @Test
    void monetaryValueIsConservedAcrossCreateAndSpend() {
        long total = totalMonetary();
        execute(block(2, coinbase(2), create(5000, 0)));
        // Coinbase minted new money; account for it.
        assertEquals(total + params.miningReward(2), totalMonetary());
        byte[] id = Box.deriveId(sender, 0);
        execute(block(3, coinbase(3), spend(id, 1)));
        assertEquals(total + params.miningReward(2) + params.miningReward(3), totalMonetary());
    }

    @Test
    void rollbackRestoresLedgerAndBoxState() {
        long ledgerBefore = ledger.getWalletValue(sender).amount();
        Block b = block(2, coinbase(2), create(5000, 0, BoxRegister.string("data")));
        assertEquals(ExecutionStatus.SUCCESS, execute(b));
        byte[] id = Box.deriveId(sender, 0);
        assertNotNull(boxes.getCommitted(id));

        Executor.rollbackBlock(b, ledger, null, boxes, 2, params);
        boxes.revertBlock(2);

        assertNull(boxes.getCommitted(id));                          // box gone
        assertEquals(ledgerBefore, ledger.getWalletValue(sender).amount()); // value returned
    }

    @Test
    void softRevertedBoxOpKeepsRollbackReceiptsAligned() {
        // Regression for the mempool-poisoning-halt fix: a soft-reverted box op must still emit a
        // (0,0) receipt so rollbackBlock consumes exactly one box receipt per box tx in reverse.
        // Here a failing op (create below the dust floor) precedes a successful one; if the failure
        // emitted no receipt, the reverse walk would misalign and corrupt the reorg (C2 class).
        long ledgerBefore = ledger.getWalletValue(sender).amount();
        Transaction failing = create(10, 0, BoxRegister.i64(1)); // BOX_VALUE_TOO_LOW -> soft revert
        Transaction ok = create(5000, 1, BoxRegister.string("data")); // succeeds
        Block b = block(2, coinbase(2), failing, ok);
        assertEquals(ExecutionStatus.SUCCESS, execute(b));

        assertNull(boxes.getCommitted(Box.deriveId(sender, 0))); // failing op created nothing
        byte[] okId = Box.deriveId(sender, 1);
        assertNotNull(boxes.getCommitted(okId));
        assertEquals(ledgerBefore - 5000, ledger.getWalletValue(sender).amount()); // only the good lock

        Executor.rollbackBlock(b, ledger, null, boxes, 2, params);
        boxes.revertBlock(2);

        assertNull(boxes.getCommitted(okId));                              // fully reverted
        assertEquals(ledgerBefore, ledger.getWalletValue(sender).amount()); // exact inverse
    }

    /** Sum of all ledger balances plus all box values — the invariant collateral. */
    private long totalMonetary() {
        long sum = ledger.getWalletValue(sender).amount();
        if (ledger.hasWallet(miner)) {
            sum += ledger.getWalletValue(miner).amount();
        }
        for (byte[] id : boxes.boxIdsByOwner(sender.toBytes(), null, 1000)) {
            sum += boxes.getCommitted(id).value();
        }
        return sum;
    }
}
