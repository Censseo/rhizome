package rhizome.core.blockchain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.math.BigInteger;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import rhizome.core.block.Block;
import rhizome.crypto.SHA256Hash;

/**
 * The body pipeline must never wait on a window fetch without a bound: a header-first reorg runs
 * it with the reorg window OPEN and the chain truncated at the fork, so a peer that simply never
 * finishes a window would otherwise keep every new-tip write answering {@code IS_SYNCING} for as
 * long as it likes (review finding H3). On expiry the fetch is cancelled and the wait surfaces as
 * {@link PeerUnavailableException} — the failure the synchronizers already restore from, close the
 * window after, and never ban for.
 */
class BodyPipelineTest {

    /** A peer that serves nothing but whatever {@code blocks} does. */
    private abstract static class FetchOnlyPeer implements PeerSource {
        @Override
        public long height() {
            return 0;
        }

        @Override
        public BigInteger totalWork() {
            return BigInteger.ZERO;
        }

        @Override
        public SHA256Hash blockHash(long height) {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    @Timeout(20)
    void aWindowFetchThatNeverFinishesIsCancelledAndSurfacesAsUnavailable() throws Exception {
        CountDownLatch fetching = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        PeerSource hung = new FetchOnlyPeer() {
            @Override
            public List<Block> blocks(long start, long end) {
                fetching.countDown();
                try {
                    new CountDownLatch(1).await(); // a peer that never finishes the window
                } catch (InterruptedException e) {
                    cancelled.countDown();
                    Thread.currentThread().interrupt();
                }
                return List.of();
            }
        };

        long t0 = System.nanoTime();
        var ex = assertThrows(PeerUnavailableException.class, () -> BodyPipeline.run(
            "test-fetch", hung, 1, 5, Duration.ofMillis(300),
            cause -> fail("a timeout is not a fetch failure the policy classifies: " + cause),
            blocks -> fail("nothing was fetched, nothing may be applied")));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

        assertTrue(fetching.await(0, TimeUnit.SECONDS), "the fetch must have started");
        assertTrue(elapsedMs < 10_000, "the wait must end at its bound, not hang: " + elapsedMs + "ms");
        assertTrue(String.valueOf(ex.getMessage()).contains("1..5"),
            "the reason must name the window that never arrived: " + ex.getMessage());
        assertTrue(cancelled.await(5, TimeUnit.SECONDS),
            "the stuck fetch must be cancelled, not left holding its thread and socket");
    }

    @Test
    @Timeout(20)
    void aWindowThatArrivesWithinTheBoundIsAppliedNormally() {
        PeerSource slowButAlive = new FetchOnlyPeer() {
            @Override
            public List<Block> blocks(long start, long end) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return List.of();
            }
        };
        int[] windows = new int[1];

        boolean ok = BodyPipeline.run("test-fetch", slowButAlive, 1, 5, Duration.ofSeconds(10),
            cause -> fail("unexpected fetch failure: " + cause),
            blocks -> {
                windows[0]++;
                return true;
            });

        assertTrue(ok, "a window delivered inside the bound must not be treated as a failure");
        assertEquals(1, windows[0]);
    }

    @Test
    @Timeout(20)
    void aWindowThatFailsItsCheckIsTheLastOneRequestedAndNothingOfItIsApplied() {
        AtomicInteger requested = new AtomicInteger();
        PeerSource peer = new FetchOnlyPeer() {
            @Override
            public List<Block> blocks(long start, long end) {
                requested.incrementAndGet();
                return List.of();
            }
        };
        int[] checked = new int[2];

        boolean ok = BodyPipeline.run("test-fetch", peer, 1, 450, Duration.ofSeconds(10),
            (start, end, blocks) -> {
                checked[0] = (int) start;
                checked[1] = (int) end;
                return false;
            },
            cause -> fail("unexpected fetch failure: " + cause),
            blocks -> fail("a window that failed its check must not be applied"));

        assertFalse(ok);
        assertEquals(1, checked[0], "the check is told the range the window was asked for");
        assertEquals(200, checked[1]);
        assertEquals(1, requested.get(), "the window after one that failed its check is never requested");
    }
}
