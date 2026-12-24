package rhizome.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RequestBodyBudgetTest {

    @Test
    void aReservationThatFitsIsGrantedAndCountedUntilReleased() {
        var budget = new RequestBodyBudget(100);

        assertTrue(budget.tryAcquire(60));
        assertEquals(60, budget.reserved());

        budget.release(60);
        assertEquals(0, budget.reserved());
    }

    @Test
    void aReservationPastTheCapacityIsRefusedAndReservesNothing() {
        var budget = new RequestBodyBudget(100);
        assertTrue(budget.tryAcquire(70));

        assertFalse(budget.tryAcquire(31), "70 + 31 exceeds the 100-byte budget");
        assertEquals(70, budget.reserved());
    }

    @Test
    void exactlyTheCapacityIsGrantedAndNothingMoreIsLeft() {
        var budget = new RequestBodyBudget(100);

        assertTrue(budget.tryAcquire(100));
        assertFalse(budget.tryAcquire(1));
    }

    @Test
    void releasingFreesRoomForLaterBodies() {
        var budget = new RequestBodyBudget(100);
        assertTrue(budget.tryAcquire(100));
        budget.release(100);

        assertTrue(budget.tryAcquire(100), "a settled body must give its room back");
    }

    @Test
    void releasingMoreThanWasReservedIsRefused() {
        var budget = new RequestBodyBudget(100);
        assertTrue(budget.tryAcquire(10));

        assertThrows(IllegalArgumentException.class, () -> budget.release(11));
    }

    @Test
    void aNonPositiveCapacityIsRefusedAtConstruction() {
        assertThrows(IllegalArgumentException.class, () -> new RequestBodyBudget(0));
        assertThrows(IllegalArgumentException.class, () -> new RequestBodyBudget(100, 0));
    }

    // ---- a client's share ----

    @Test
    void aClientPastItsShareIsRefusedWhileAnotherClientIsGranted() {
        var budget = new RequestBodyBudget(100, 40);
        assertEquals(RequestBodyBudget.Grant.GRANTED, budget.tryAcquire("a", 30));

        assertEquals(RequestBodyBudget.Grant.CLIENT_FULL, budget.tryAcquire("a", 11), "30 + 11 exceeds a's 40");
        assertEquals(RequestBodyBudget.Grant.GRANTED, budget.tryAcquire("b", 40), "b has a share of its own");
        assertEquals(70, budget.reserved());
        assertEquals(30, budget.reservedBy("a"));
    }

    @Test
    void theWholeBudgetIsStillTheOuterBound() {
        var budget = new RequestBodyBudget(100, 40);
        assertEquals(RequestBodyBudget.Grant.GRANTED, budget.tryAcquire("a", 40));
        assertEquals(RequestBodyBudget.Grant.GRANTED, budget.tryAcquire("b", 40));

        assertEquals(RequestBodyBudget.Grant.SERVER_FULL, budget.tryAcquire("c", 21));
        assertEquals(0, budget.reservedBy("c"), "a refused body reserves nothing");
    }

    /** A body larger than a share still has a route: a client with nothing in flight gets it, within the whole budget. */
    @Test
    void aClientWithNothingInFlightIsGrantedOneBodyLargerThanItsShare() {
        var budget = new RequestBodyBudget(100, 40);

        assertEquals(RequestBodyBudget.Grant.GRANTED, budget.tryAcquire("a", 60));
        assertEquals(RequestBodyBudget.Grant.CLIENT_FULL, budget.tryAcquire("a", 1));
    }

    @Test
    void releasingGivesTheClientItsRoomBackAndForgetsAClientWithNothingInFlight() {
        var budget = new RequestBodyBudget(100, 40);
        assertEquals(RequestBodyBudget.Grant.GRANTED, budget.tryAcquire("a", 40));
        budget.release("a", 40);

        assertEquals(0, budget.clientsHolding(), "no entry is kept for a client with nothing in flight");
        assertEquals(RequestBodyBudget.Grant.GRANTED, budget.tryAcquire("a", 40));
        assertThrows(IllegalArgumentException.class, () -> budget.release("a", 41));
        assertThrows(IllegalArgumentException.class, () -> budget.release("b", 1), "b holds nothing");
    }

    /** No key (a direct loopback client, this host itself) is held to no share, only to the whole budget. */
    @Test
    void aBodyWithoutAClientKeyIsHeldToTheWholeBudgetOnly() {
        var budget = new RequestBodyBudget(100, 40);

        assertEquals(RequestBodyBudget.Grant.GRANTED, budget.tryAcquire(null, 40));
        assertEquals(RequestBodyBudget.Grant.GRANTED, budget.tryAcquire(null, 40));
        assertEquals(RequestBodyBudget.Grant.SERVER_FULL, budget.tryAcquire(null, 40));
        budget.release(null, 80);
        assertEquals(0, budget.reserved());
    }
}
