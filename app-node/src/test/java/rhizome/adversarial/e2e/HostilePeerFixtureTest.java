package rhizome.adversarial.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

import rhizome.net.HttpPeerSource;

/** Guards the lying peer's own envelope: a scenario is only as strong as the reply the client accepts. */
class HostilePeerFixtureTest {

    /**
     * E2E-11 — the default {@code /total_work} body of {@link HostilePeer} must be the envelope the
     * real client accepts. A bare-number default is refused as malformed at the first probe of every
     * round, so a peer built on it never reaches {@code /sync} and its DEFENDED verdict is vacuous.
     */
    @Test
    void theDefaultTotalWorkBodyIsAcceptedByTheRealClient() throws Exception {
        try (HostilePeer peer = HostilePeer.builder().start()) {
            assertEquals(BigInteger.TWO.pow(200), new HttpPeerSource(peer.url()).totalWork(),
                "the fixture's default /total_work is not what HttpPeerSource.totalWork() reads");
        }
    }
}
