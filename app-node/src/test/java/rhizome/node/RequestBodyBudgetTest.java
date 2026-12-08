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
    }
}
