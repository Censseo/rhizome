package rhizome.node;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The hold a node keeps on block ingest and mining until its first sync round at boot has run
 * (review finding H2, step 1).
 *
 * <p>A fresh or long-offline node sits at a tip where proof of work is cheap: at genesis the
 * difficulty is at its floor. {@code maxReorgDepth + 1} valid blocks pushed on that tip before the
 * node has compared notes with anyone make the honest, heavier chain fork deeper than the finality
 * window measured from the node's own tip, and {@code REORG_TOO_DEEP} then refuses it for good. So
 * until the node has synced once, {@link NodeService#submitBlock} answers {@code IS_SYNCING} and
 * {@code BlockProducer} does not mine. Pushing is the attacker's lever and mining the node's own
 * way of building the same junk tip; sync itself is never held, it is what ends the hold.
 *
 * <p>The state machine has two states and one way through:
 * <ul>
 *   <li><b>syncing</b> — the initial state when the node has configured peers (seeds). Left when a
 *       sync round finishes having reached a seed without filling its header window (a round adopts
 *       at most one window, so a node far behind a seed takes several: a round that fills it is
 *       progress, keeps the hold and restarts the counts), or when a bounded number of rounds have
 *       reached none, so a dead or tarpitting seed list cannot mute a node for ever: {@link
 *       #MAX_UNREACHABLE_ROUNDS} rounds that tried every seed, or the larger {@link #MAX_CUT_ROUNDS}
 *       rounds that could not (cut by their budget, or a seed deferred by our own saturated
 *       transport). A cut round says less about whether the seeds answer, so it counts for less.
 *       Filling a window takes a window of blocks whose proof of work the node checked and which it
 *       applied, so an answering seed cannot keep the hold with a height it only claims, nor by
 *       trickling blocks: it keeps it only for as long as the chain it serves still holds a whole
 *       window more than the node, round after round;</li>
 *   <li><b>synced</b> — the initial state of a node with no configured peer (a solo node, a
 *       devnet), which has nothing to wait for. Terminal: the gate never closes again.</li>
 * </ul>
 *
 * <p>This is step 1 only. If every configured seed is hostile or silent the capture stays
 * possible: a hostile seed that answers is followed like any other, and a silent one opens the
 * gate after the bounds above. Recovering a local branch that was never installed is a separate
 * piece of work.
 */
public final class InitialSyncGate {

    private static final Logger log = LoggerFactory.getLogger(InitialSyncGate.class);

    /**
     * Consecutive sync rounds that reached no seed before the gate opens anyway. Three rounds is
     * about half a minute at the default 10 s period: enough for seeds booted together to come up
     * and answer, short enough that a miner whose seeds are all down is not muted for the whole
     * outage.
     */
    public static final int MAX_UNREACHABLE_ROUNDS = 3;

    /**
     * Rounds that reached no seed and could not try them all before the gate opens anyway: a seed
     * that eats the 60 s round budget (a tarpit) before an honest one is tried leaves round after
     * round inconclusive, and the hold must still end. Larger than {@link #MAX_UNREACHABLE_ROUNDS}
     * because such a round proves less, and each lasts about the budget: five of them are at least
     * five minutes.
     */
    public static final int MAX_CUT_ROUNDS = 5;

    private volatile boolean open;
    private int unreachableRounds;
    private int cutRounds;

    /** @param peersConfigured whether the node has configured peers: without any it is synced at once */
    InitialSyncGate(boolean peersConfigured) {
        this.open = !peersConfigured;
        if (peersConfigured) {
            log.info("holding block ingest and mining until the first sync round completes");
        }
    }

    /** True once the node may take pushed blocks and mine. */
    public boolean isOpen() {
        return open;
    }

    /**
     * Records the end of one sync round. {@code reachedSeed} is true when at least one configured
     * peer answered with well-formed chain data that it could be synced from, whatever it then
     * turned out to hold: a seed with nothing to adopt (the node is level with it, or past the
     * finality window from it) is still a reference the node has compared notes with. A seed that
     * pruned the bodies the node needs gave it nothing to compare against and does not count.
     * {@code everySeedTried} is false when the round ended before it had tried every seed.
     * {@code catchingUp} is true when a seed's sync filled the round's header window (a round adopts
     * at most one): the seed has proven more chain than the node holds, and may hold more still, so
     * the round keeps the hold and restarts both counts.
     */
    synchronized void roundFinished(boolean reachedSeed, boolean everySeedTried, boolean catchingUp) {
        if (open) {
            return;
        }
        if (catchingUp) {
            unreachableRounds = 0;
            cutRounds = 0;
        } else if (reachedSeed) {
            open = true;
            log.info("first sync round complete: serving and mining");
        } else if (everySeedTried ? ++unreachableRounds >= MAX_UNREACHABLE_ROUNDS : ++cutRounds >= MAX_CUT_ROUNDS) {
            open = true;
            log.warn("no configured peer answered in {} sync rounds that tried every seed or {} that could "
                + "not: serving and mining without having synced", unreachableRounds, cutRounds);
        }
    }
}
