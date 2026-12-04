package rhizome.node;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import rhizome.core.mempool.ExecutionStatus;
import rhizome.crypto.SHA256Hash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The push-fault window, on a clock the test controls.
 *
 * <p>The window is a minute long and lived inside {@code NodeService} on
 * {@code System.currentTimeMillis}, so the two properties that define it — a shed EXPIRES, and a
 * fresh window starts from zero rather than from the old count — could only be asserted by
 * sleeping through a minute, and therefore never were. Everything that was covered
 * ({@code NodeApiTest}) pushed real signed transactions through the servlet to move the counter,
 * which is why the bounded-table case needed 8192 of them.
 */
class PushStrikeTableTest {

    /** A clock the test advances by hand. */
    private static final class Ticker {
        final AtomicLong now = new AtomicLong(1_000_000L);
        long get() { return now.get(); }
        void advance(long ms) { now.addAndGet(ms); }
    }

    @Test
    void theShedAppliesOnlyPastTheLimitAndExpiresWithTheWindow() {
        Ticker clock = new Ticker();
        PushStrikeTable table = new PushStrikeTable(clock::get);

        for (int i = 0; i < PushStrikeTable.STRIKE_LIMIT; i++) {
            assertFalse(table.isShed("abuser"), "under the limit, strike " + i);
            table.note("abuser");
        }
        assertTrue(table.isShed("abuser"), "at the limit the client is shed");

        // Mid-window the shed holds, even without new faults.
        clock.advance(PushStrikeTable.WINDOW_MS - 1);
        assertTrue(table.isShed("abuser"));

        // Past the window it lifts, and the next fault counts as the first of a fresh window —
        // not as number 21, which would make one stale burst a permanent shed.
        clock.advance(1);
        assertFalse(table.isShed("abuser"), "the window rolled: the shed must lift");
        assertEquals(0, table.count("abuser"));
        table.note("abuser");
        assertEquals(1, table.count("abuser"), "a rolled window restarts from zero");
        assertFalse(table.isShed("abuser"));
    }

    @Test
    void aFullTableEvictsTheStalestWindowRatherThanFailingOpen() {
        // Overflow used to go to a bucket the shed never read, so 8192 live keys exempted every
        // new IP (audit I-2). The newcomer must be tracked, and the victim must be the stalest
        // window — which is another offender, since honest clients accrue no strikes at all.
        Ticker clock = new Ticker();
        PushStrikeTable table = new PushStrikeTable(clock::get);

        table.note("oldest");                       // window starts here
        clock.advance(1_000);
        for (int i = 1; i < PushStrikeTable.MAX_KEYS; i++) {
            table.note("filler-" + i);              // all newer, none expired
        }
        assertEquals(PushStrikeTable.MAX_KEYS, table.size());

        table.note("latecomer");
        assertEquals(PushStrikeTable.MAX_KEYS, table.size(), "the bound holds");
        assertEquals(1, table.count("latecomer"), "the client offending now is always tracked");
        assertEquals(0, table.count("oldest"), "the stalest window is the one evicted");
        assertEquals(1, table.count("filler-1"), "a newer window survives");

        for (int i = 1; i < PushStrikeTable.STRIKE_LIMIT; i++) {
            table.note("latecomer");
        }
        assertTrue(table.isShed("latecomer"), "filling the table must not exempt the next abuser");
    }

    @Test
    void expiredWindowsAreReclaimedBeforeAnythingIsEvicted() {
        // The cheap path first: when the table is full but every entry is stale, the sweep alone
        // makes room, so no live offender is dropped to admit a new one.
        Ticker clock = new Ticker();
        PushStrikeTable table = new PushStrikeTable(clock::get);
        for (int i = 0; i < PushStrikeTable.MAX_KEYS; i++) {
            table.note("stale-" + i);
        }
        clock.advance(PushStrikeTable.WINDOW_MS);
        table.note("fresh");
        assertEquals(1, table.size(), "a full table of expired windows collapses to the new entry");
        assertEquals(1, table.count("fresh"));
    }

    @Test
    void onlyProvableJunkCounts() {
        // The whitelist is the collateral-damage guard: honest gossip produces non-success
        // statuses constantly (a rebroadcast we already have, an uncle our pool has not seen, a
        // nonce consumed meanwhile), and striking those would throttle honest peers.
        assertTrue(PushStrikeTable.isFault(ExecutionStatus.INVALID_SIGNATURE));
        assertTrue(PushStrikeTable.isFault(ExecutionStatus.INVALID_CHAIN_ID));
        assertTrue(PushStrikeTable.isFault(ExecutionStatus.INVALID_NONCE), "failed PoW");
        assertTrue(PushStrikeTable.isFault(ExecutionStatus.INVALID_SUPPLY),
            "a wrong emission delta is a deterministic structural violation");
        // API-14: the pool's size-refusal verdicts for box/token payloads are structural, so a peer
        // flooding oversized payloads is struck like any other provable junk.
        assertTrue(PushStrikeTable.isFault(ExecutionStatus.BOX_PAYLOAD_INVALID), "a box payload outside its grammar");
        assertTrue(PushStrikeTable.isFault(ExecutionStatus.TOKEN_PAYLOAD_INVALID), "a token payload outside its grammar");

        assertFalse(PushStrikeTable.isFault(ExecutionStatus.SUCCESS));
        assertFalse(PushStrikeTable.isFault(null));
        assertFalse(PushStrikeTable.isFault(ExecutionStatus.ALREADY_IN_QUEUE), "a duplicate is honest");
        assertFalse(PushStrikeTable.isFault(ExecutionStatus.INVALID_UNCLES), "an empty orphan pool");
        assertFalse(PushStrikeTable.isFault(ExecutionStatus.BALANCE_TOO_LOW), "a balance view race");
        assertFalse(PushStrikeTable.isFault(ExecutionStatus.SUBMIT_THROTTLED), "our own shed");
    }

    /**
     * API-14 — Re-send one known payload forever: its repeat answers a non-fault, so the sender paid
     * nothing. Once a client has pushed its own payload twice, the free allowance, its next push is a
     * replay, and a replay never strikes; the same payload relayed by another client is honest gossip;
     * a node-side retry directive is neither a fault nor a replay.
     */
    @Test
    void aRepeatOfItsOwnPayloadIsAReplayButTheSamePayloadFromAnotherClientIsNot() {
        Ticker clock = new Ticker();
        PushStrikeTable table = new PushStrikeTable(clock::get);
        SHA256Hash block = SHA256Hash.random();

        assertFalse(table.isReplay("replayer", block), "a payload never pushed is not a replay");
        table.observe("replayer", block, ExecutionStatus.SUCCESS, true);
        assertFalse(table.isReplay("replayer", block), "the second push is inside the free allowance");
        table.observe("replayer", block, ExecutionStatus.INVALID_BLOCK_ID, true);
        assertTrue(table.isReplay("replayer", block), "the third push of its own payload is a replay");
        table.observe("replayer", block, ExecutionStatus.ALREADY_IN_QUEUE, true);
        assertTrue(table.isReplay("replayer", block), "and so is every later one");
        assertEquals(0, table.count("replayer"), "a replay never strikes");
        assertFalse(table.isShed("replayer"));

        table.observe("relay", block, ExecutionStatus.INVALID_BLOCK_ID, true);
        assertFalse(table.isReplay("relay", block), "another client relaying the same payload is honest");

        table.observe("retrier", block, ExecutionStatus.IS_SYNCING, true);
        table.observe("retrier", block, ExecutionStatus.IS_SYNCING, true);
        table.observe("retrier", block, ExecutionStatus.NODE_DEGRADED, true);
        assertFalse(table.isReplay("retrier", block), "a node-side retry directive is never a replay");
        table.observe("retrier", block, ExecutionStatus.SUCCESS, true);
        assertFalse(table.isReplay("retrier", block), "the first accepted push after the retries is not a repeat");
    }

    /**
     * API-14 — Two honest relays behind one address each push the same block once: that is the free
     * allowance, not a replay. The third identical push, from any relay behind that address, is the
     * replay, and it is no strike: three relays behind one NAT address must not shed it.
     */
    @Test
    void twoRelaysOnOneAddressEachPushingOnceAreFreeButTheThirdPushIsAReplay() {
        PushStrikeTable table = new PushStrikeTable(new Ticker()::get);
        SHA256Hash block = SHA256Hash.random();
        table.observe("203.0.113.5", block, ExecutionStatus.SUCCESS, true);
        assertFalse(table.isReplay("203.0.113.5", block), "two pushes of one payload from one address are free");
        table.observe("203.0.113.5", block, ExecutionStatus.ALREADY_IN_QUEUE, true);
        assertTrue(table.isReplay("203.0.113.5", block), "the third identical push is a replay");
        assertEquals(0, table.count("203.0.113.5"), "which is no strike");
    }

    /**
     * API-14 — The allowance is per (client, payload) pair: two distinct payloads each pushed twice
     * never count toward one another, so the first push of a new payload is never a repeat of an old
     * one.
     */
    @Test
    void twoDistinctPayloadsNeverInteract() {
        PushStrikeTable table = new PushStrikeTable(new Ticker()::get);
        SHA256Hash x = SHA256Hash.random();
        SHA256Hash y = SHA256Hash.random();
        table.observe("client", x, ExecutionStatus.SUCCESS, true);
        table.observe("client", x, ExecutionStatus.ALREADY_IN_QUEUE, true);
        assertFalse(table.isReplay("client", y), "a first push of y is not a repeat of x");
        table.observe("client", y, ExecutionStatus.SUCCESS, true);
        assertFalse(table.isReplay("client", y), "y's second push is still free");
        table.observe("client", y, ExecutionStatus.ALREADY_IN_QUEUE, true);
        assertTrue(table.isReplay("client", y), "y's third push is a replay on its own count");
        assertTrue(table.isReplay("client", x), "x's third push is a replay on its own count");
    }

    /**
     * API-14 — Cycle more distinct known payloads than any per-client count could hold, then re-send
     * the first: a count-bounded memory forgets it and the replay is free forever. The repeat inside
     * the window is a replay however long the cycle is.
     */
    @Test
    void aReplayAfterACycleOfSeventeenPayloadsIsStillAReplay() {
        PushStrikeTable table = new PushStrikeTable(new Ticker()::get);
        SHA256Hash[] cycle = new SHA256Hash[17];
        for (int i = 0; i < cycle.length; i++) {
            cycle[i] = SHA256Hash.random();
            table.observe("cycler", cycle[i], ExecutionStatus.SUCCESS, true);
        }
        assertFalse(table.isReplay("cycler", cycle[0]), "the first repeat of the first payload is inside the allowance");
        table.observe("cycler", cycle[0], ExecutionStatus.INVALID_BLOCK_ID, true);
        assertTrue(table.isReplay("cycler", cycle[0]), "the next repeat of the first payload is a replay inside the window");
    }

    /**
     * API-14 — A repeat outside the window is a first push again: the replay memory covers the same
     * window the strikes count in, so a client that waits a minute is not refused for it.
     */
    @Test
    void aRepeatAfterTheWindowIsAFirstPushAgain() {
        Ticker clock = new Ticker();
        PushStrikeTable table = new PushStrikeTable(clock::get);
        SHA256Hash block = SHA256Hash.random();
        table.observe("client", block, ExecutionStatus.SUCCESS, true);
        table.observe("client", block, ExecutionStatus.ALREADY_IN_QUEUE, true);
        assertTrue(table.isReplay("client", block), "the third push inside the window is a replay");

        clock.advance(PushStrikeTable.WINDOW_MS);
        assertFalse(table.isReplay("client", block), "a push after the window is a first push again");
        table.observe("client", block, ExecutionStatus.ALREADY_IN_QUEUE, true);
        assertFalse(table.isReplay("client", block), "the second push of the new window is free");
        table.observe("client", block, ExecutionStatus.ALREADY_IN_QUEUE, true);
        assertTrue(table.isReplay("client", block), "the third push of the new window is a replay");
    }

    /**
     * API-14 — A repeat one millisecond inside the window is still a replay: the window and the replay
     * memory expire at the same instant, so the boundary is exact on both sides.
     */
    @Test
    void aRepeatJustInsideTheWindowIsStillAReplay() {
        Ticker clock = new Ticker();
        PushStrikeTable table = new PushStrikeTable(clock::get);
        SHA256Hash block = SHA256Hash.random();
        table.observe("client", block, ExecutionStatus.SUCCESS, true);
        table.observe("client", block, ExecutionStatus.ALREADY_IN_QUEUE, true);
        clock.advance(PushStrikeTable.WINDOW_MS - 1);
        assertTrue(table.isReplay("client", block), "a third push at WINDOW_MS - 1 is still a replay");
    }

    /**
     * API-14 — Node-side retry directives are never remembered: an identical push answered IS_SYNCING,
     * NODE_DEGRADED or SUBMIT_THROTTLED costs its sender nothing however often it is repeated.
     */
    @Test
    void nodeSideRetryDirectivesNeverStrike() {
        PushStrikeTable table = new PushStrikeTable(new Ticker()::get);
        SHA256Hash tx = SHA256Hash.random();
        for (int i = 0; i < 5; i++) {
            table.observe("sender", tx, ExecutionStatus.IS_SYNCING, true);
            table.observe("sender", tx, ExecutionStatus.NODE_DEGRADED, true);
            table.observe("sender", tx, ExecutionStatus.SUBMIT_THROTTLED, true);
        }
        assertEquals(0, table.count("sender"), "a node-side retry directive is never a fault");
        assertFalse(table.isReplay("sender", tx), "and never a replay");
    }

    /**
     * API-14 — A capacity answer is not a retry directive: an identical push answered QUEUE_FULL is
     * remembered like any other, so a repeat past the free allowance is a replay. An honest retry of
     * it falls inside that allowance.
     */
    @Test
    void anIdenticalQueueFullPushIsAReplayPastTheAllowance() {
        PushStrikeTable table = new PushStrikeTable(new Ticker()::get);
        SHA256Hash tx = SHA256Hash.random();
        table.observe("sender", tx, ExecutionStatus.QUEUE_FULL, true);
        assertFalse(table.isReplay("sender", tx), "one honest retry after QUEUE_FULL is free");
        table.observe("sender", tx, ExecutionStatus.QUEUE_FULL, true);
        assertTrue(table.isReplay("sender", tx), "a further identical QUEUE_FULL push is a replay");
        assertEquals(0, table.count("sender"));
    }

    /**
     * API-14 — A balance answer is not a retry directive either: BALANCE_TOO_LOW is remembered, so an
     * identical push past the allowance is a replay, while an honest retry stays free.
     */
    @Test
    void anIdenticalBalanceTooLowPushIsAReplayPastTheAllowance() {
        PushStrikeTable table = new PushStrikeTable(new Ticker()::get);
        SHA256Hash tx = SHA256Hash.random();
        table.observe("sender", tx, ExecutionStatus.BALANCE_TOO_LOW, true);
        assertFalse(table.isReplay("sender", tx));
        table.observe("sender", tx, ExecutionStatus.BALANCE_TOO_LOW, true);
        assertTrue(table.isReplay("sender", tx));
        assertEquals(0, table.count("sender"));
    }

    /**
     * API-14 — The replay memory is one bounded structure shared by every client, with its own
     * eviction: {@link PushStrikeTable#REPLAY_MEMORY} pairs in all, the oldest evicted first. A repeat
     * whose first push was evicted by that bound is a first push again. This is the stated bound.
     */
    @Test
    void theReplayMemoryIsBoundedAcrossClientsAndEvictsTheOldestFirst() {
        PushStrikeTable table = new PushStrikeTable(new Ticker()::get);
        SHA256Hash oldest = SHA256Hash.random();
        table.observe("first-client", oldest, ExecutionStatus.SUCCESS, true);
        for (int i = 0; i < PushStrikeTable.REPLAY_MEMORY; i++) {
            table.observe("client-" + i, SHA256Hash.random(), ExecutionStatus.SUCCESS, true);
        }
        table.observe("first-client", oldest, ExecutionStatus.ALREADY_IN_QUEUE, true);
        assertFalse(table.isReplay("first-client", oldest), "the oldest pair fell out of the bound: a first push again");
    }

    /**
     * API-14 — One pair short of the bound the oldest pair is still remembered, so its pushes count on:
     * the eviction above starts exactly at {@link PushStrikeTable#REPLAY_MEMORY}, not one earlier.
     */
    @Test
    void theOldestPairIsStillRememberedOneShortOfTheBound() {
        PushStrikeTable table = new PushStrikeTable(new Ticker()::get);
        SHA256Hash oldest = SHA256Hash.random();
        table.observe("first-client", oldest, ExecutionStatus.SUCCESS, true);
        for (int i = 1; i < PushStrikeTable.REPLAY_MEMORY; i++) {
            table.observe("client-" + i, SHA256Hash.random(), ExecutionStatus.SUCCESS, true);
        }
        assertFalse(table.isReplay("first-client", oldest), "the second push is still inside the allowance");
        table.observe("first-client", oldest, ExecutionStatus.ALREADY_IN_QUEUE, true);
        assertTrue(table.isReplay("first-client", oldest), "REPLAY_MEMORY - 1 others later, the third push is a replay");
    }

    /**
     * API-14 — A push with no outcome (a null status) must not crash the handler. It is neither a
     * fault nor a retry directive, so its pushes are counted like any other: a repeat of that payload
     * by the same client is a replay past the allowance, whatever the outcome.
     */
    @Test
    void aNullOutcomeDoesNotCrashAndItsRepeatsAreCounted() {
        PushStrikeTable table = new PushStrikeTable(new Ticker()::get);
        SHA256Hash payload = SHA256Hash.random();
        table.observe("client", payload, null, true);
        assertFalse(table.isReplay("client", payload), "the second push is free");
        table.observe("client", payload, null, true);
        assertEquals(0, table.count("client"), "a null outcome is not a fault");
        assertTrue(table.isReplay("client", payload), "the third push of its own payload is a replay");
    }

    /**
     * API-14 — An untracked client (a direct loopback peer, whose co-located nodes share its address)
     * never has a repeat taken for a replay, but a provable fault from it still counts.
     */
    @Test
    void aRepeatFromAnUntrackedClientIsNotAReplayButJunkStillStrikes() {
        PushStrikeTable table = new PushStrikeTable(new Ticker()::get);
        SHA256Hash block = SHA256Hash.random();
        table.observe("127.0.0.1", block, ExecutionStatus.SUCCESS, false);
        table.observe("127.0.0.1", block, ExecutionStatus.INVALID_BLOCK_ID, false);
        table.observe("127.0.0.1", block, ExecutionStatus.INVALID_BLOCK_ID, false);
        assertFalse(table.isReplay("127.0.0.1", block), "a repeat from an untracked client is not a replay");
        assertEquals(0, table.count("127.0.0.1"));
        table.observe("127.0.0.1", SHA256Hash.random(), ExecutionStatus.INVALID_SIGNATURE, false);
        assertEquals(1, table.count("127.0.0.1"), "a provable fault from an untracked client still strikes");
    }

    /**
     * API-14 — Honest first pushes never create strike windows, so a burst of them cannot evict an
     * offender's window: the stalest-window eviction only ever touches clients that struck.
     */
    @Test
    void honestFirstPushesDoNotDisplaceAnOffendersWindow() {
        Ticker clock = new Ticker();
        PushStrikeTable table = new PushStrikeTable(clock::get);
        for (int i = 0; i < 3; i++) {
            table.observe("offender", SHA256Hash.random(), ExecutionStatus.INVALID_SIGNATURE, true);
        }
        clock.advance(1);
        for (int i = 0; i < PushStrikeTable.MAX_KEYS + 10; i++) {
            table.observe("honest-" + i, SHA256Hash.random(), ExecutionStatus.SUCCESS, true);
        }
        assertEquals(3, table.count("offender"), "an honest burst must not evict the offender's window");
    }
}
