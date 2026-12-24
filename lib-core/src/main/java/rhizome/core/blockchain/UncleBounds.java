package rhizome.core.blockchain;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import rhizome.core.block.UncleRef;
import rhizome.crypto.SHA256Hash;

/**
 * The structural bounds on the uncle references of a block, readable from its header alone.
 *
 * <p>Two paths need them and must agree exactly: header-first sync checks a peer's headers before it
 * has any bodies, and {@code ChainEngine.restoreBlock} re-checks a block it already trusted. Full
 * validation checks the same range against the orphan pool.
 *
 * <p>The difficulty range is the load-bearing part: the reward of an uncle is scaled to its committed
 * difficulty, so without an upper bound a reference could claim more than the uncle proved. The
 * nephew's own difficulty is that bound, and a value outside {@code [minDifficulty, nephewDifficulty]}
 * is rejected by every path, so it can never split the chain.
 *
 * <p>Eligibility against the orphan pool — that an uncle is a real, recent, not-already-credited
 * block — is NOT here: it needs the bodies, so header validation defers it to full validation.
 */
final class UncleBounds {

    private UncleBounds() {
    }

    /**
     * Whether {@code uncles} are structurally valid: not too many for one block, no hash repeated
     * within the block, every difficulty inside {@code [minDifficulty, nephewDifficulty]}.
     */
    static boolean hold(List<UncleRef> uncles, int nephewDifficulty, NetworkParameters params) {
        if (uncles.size() > params.maxUnclesPerBlock()) {
            return false;
        }
        Set<SHA256Hash> seen = new HashSet<>();
        for (UncleRef ref : uncles) {
            int d = ref.difficulty();
            if (!seen.add(ref.hash()) || d < params.minDifficulty() || d > nephewDifficulty) {
                return false;
            }
        }
        return true;
    }
}
