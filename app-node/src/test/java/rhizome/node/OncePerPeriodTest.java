package rhizome.node;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The per-peer clock behind the warnings a peer could otherwise repeat every sync round. */
class OncePerPeriodTest {

    private static final long HOUR = 3_600_000L;

    @Test
    void aKeyIsLetThroughOnceAPeriodAndAgainWhenThePeriodHasPassed() {
        var once = new OncePerPeriod(HOUR, 16);

        assertTrue(once.allow("peer", 1_000));
        assertFalse(once.allow("peer", 1_000 + HOUR - 1), "still inside the hour");
        assertTrue(once.allow("peer", 1_000 + HOUR), "an hour later");
        assertFalse(once.allow("peer", 1_000 + HOUR + 1), "the hour starts again from the last warning");
    }

    @Test
    void keysAreIndependent() {
        var once = new OncePerPeriod(HOUR, 16);

        assertTrue(once.allow("a", 0));
        assertTrue(once.allow("b", 0), "another peer has its own hour");
        assertFalse(once.allow("a", 1));
    }

    /** A table that churns peers cannot grow the clock: past its bound the oldest key is forgotten. */
    @Test
    void theNumberOfKeysKeptIsBounded() {
        var once = new OncePerPeriod(HOUR, 16);
        for (int i = 0; i < 1_000; i++) {
            assertTrue(once.allow("peer-" + i, i));
        }

        assertTrue(once.size() <= 16, "keys kept: " + once.size());
        assertFalse(once.allow("peer-999", 1_000), "the newest keys are still remembered");
        assertTrue(once.allow("peer-0", 1_000), "the oldest was forgotten, so it may warn again");
    }

    /** The key forgotten first, when the table is full, is the one let through longest ago, not the one
     *  seen first: a peer warned again just now is not the one dropped. */
    @Test
    void theKeyForgottenFirstIsTheOneLetThroughLongestAgo() {
        OncePerPeriod once = new OncePerPeriod(100, 2);
        assertTrue(once.allow("a", 0));
        assertTrue(once.allow("b", 10));
        assertTrue(once.allow("a", 100), "the period of a is over");
        assertTrue(once.allow("c", 120), "a third key: the table forgets one");
        assertFalse(once.allow("a", 130), "a, let through at 100, is still remembered");
        assertTrue(once.allow("b", 130), "b, let through at 10, was forgotten first");
    }
}
