package rhizome.node;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The first-sync hold (review finding H2, step 1) as a state machine: two states, one way
 * through. The node-level proofs live in {@code E2EInitialSyncTest}.
 */
class InitialSyncGateTest {

    @Test
    void aNodeWithNoConfiguredPeerIsSyncedFromTheStart() {
        assertTrue(new InitialSyncGate(false).isOpen());
    }

    @Test
    void aNodeWithConfiguredPeersHoldsUntilARoundReachesOne() {
        InitialSyncGate gate = new InitialSyncGate(true);
        assertFalse(gate.isOpen());

        gate.roundFinished(true, true, false);

        assertTrue(gate.isOpen());
    }

    @Test
    void roundsThatReachNobodyOpenTheGateOnlyAtTheBound() {
        InitialSyncGate gate = new InitialSyncGate(true);
        for (int round = 1; round < InitialSyncGate.MAX_UNREACHABLE_ROUNDS; round++) {
            gate.roundFinished(false, true, false);
            assertFalse(gate.isOpen(), "open after only " + round + " unreachable round(s)");
        }

        gate.roundFinished(false, true, false);

        assertTrue(gate.isOpen());
    }

    @Test
    void roundsCutBeforeEverySeedWasTriedOpenTheGateOnlyAtTheirOwnLargerBound() {
        InitialSyncGate gate = new InitialSyncGate(true);
        for (int round = 1; round < InitialSyncGate.MAX_CUT_ROUNDS; round++) {
            gate.roundFinished(false, false, false);
            assertFalse(gate.isOpen(), "open after only " + round + " cut round(s)");
        }

        gate.roundFinished(false, false, false);

        assertTrue(gate.isOpen());
        assertTrue(InitialSyncGate.MAX_CUT_ROUNDS > InitialSyncGate.MAX_UNREACHABLE_ROUNDS,
            "a round that could not try every seed proves less, so it must count for less");
    }

    @Test
    void theTwoKindsOfRoundAreCountedApartAndNeverAddUp() {
        InitialSyncGate gate = new InitialSyncGate(true);
        for (int round = 1; round < InitialSyncGate.MAX_UNREACHABLE_ROUNDS; round++) {
            gate.roundFinished(false, true, false);
        }
        for (int round = 1; round < InitialSyncGate.MAX_CUT_ROUNDS; round++) {
            gate.roundFinished(false, false, false);
        }

        assertFalse(gate.isOpen(), "one round short of each bound must still hold");
    }

    @Test
    void aCutRoundThatReachedASeedOpensTheGateAtOnce() {
        InitialSyncGate gate = new InitialSyncGate(true);

        gate.roundFinished(true, false, false);

        assertTrue(gate.isOpen());
    }

    @Test
    void aRoundThatOnlyMovedTheNodeTowardASeedKeepsTheHoldAndRestartsBothCounts() {
        InitialSyncGate gate = new InitialSyncGate(true);
        for (int round = 1; round < InitialSyncGate.MAX_UNREACHABLE_ROUNDS; round++) {
            gate.roundFinished(false, true, false);
        }
        for (int round = 1; round < InitialSyncGate.MAX_CUT_ROUNDS; round++) {
            gate.roundFinished(false, false, false);
        }

        // A catch-up round may also have reached another, shorter seed: still not the exit.
        gate.roundFinished(true, true, true);
        assertFalse(gate.isOpen(), "a round that left the node short of a seed lifted the hold");

        for (int round = 1; round < InitialSyncGate.MAX_UNREACHABLE_ROUNDS; round++) {
            gate.roundFinished(false, true, false);
        }
        for (int round = 1; round < InitialSyncGate.MAX_CUT_ROUNDS; round++) {
            gate.roundFinished(false, false, false);
        }
        assertFalse(gate.isOpen(), "the counts must have restarted: progress is not a silent network");

        gate.roundFinished(true, true, false);

        assertTrue(gate.isOpen());
    }

    @Test
    void anOpenGateNeverClosesAgain() {
        InitialSyncGate gate = new InitialSyncGate(true);
        gate.roundFinished(true, true, false);

        gate.roundFinished(false, true, false);

        assertTrue(gate.isOpen());
    }
}
