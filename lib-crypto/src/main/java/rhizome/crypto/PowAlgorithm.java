package rhizome.crypto;

/**
 * Proof-of-work hash function used by a chain.
 *
 * The clean Rhizome chain uses {@link #PUFFERFISH2} from genesis. {@link #SHA256}
 * exists for tests and for the low-difficulty testnet and devnet profiles.
 */
public enum PowAlgorithm {
    SHA256,
    PUFFERFISH2
}
