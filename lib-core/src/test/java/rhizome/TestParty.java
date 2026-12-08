package rhizome;

import rhizome.core.ledger.PublicAddress;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.crypto.Crypto;
import rhizome.crypto.PrivateKey;
import rhizome.crypto.PublicKey;

/** Test-only key holder that mints a coinbase or a signed transfer; amounts are base units (10 000 = 1 RHZ). */
record TestParty(PublicKey publicKey, PrivateKey privateKey) {

    static TestParty create() {
        var pair = Crypto.generateKeyPairTyped();
        return new TestParty(pair.publicKey(), pair.privateKey());
    }

    PublicAddress address() {
        return PublicAddress.of(publicKey);
    }

    /** A coinbase paying 50 RHZ to this party. */
    Transaction mine() {
        return Transaction.of(address(), new TransactionAmount(500_000));
    }

    /** A transfer of {@code baseUnits} from this party to {@code to}, signed with this party's key. */
    Transaction send(TestParty to, long baseUnits) {
        return Transaction.of(address(), to.address(), new TransactionAmount(baseUnits), publicKey)
            .sign(privateKey);
    }
}
