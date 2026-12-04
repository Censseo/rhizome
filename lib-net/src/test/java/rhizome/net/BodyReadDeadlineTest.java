package rhizome.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

class BodyReadDeadlineTest {

    @Test
    void saturatedPoolRejectsInsteadOfRunningInline() throws Exception {
        // With all 16 workers busy, the next exchange must fail fast with a saturation
        // rejection. Running it inline on the caller (the old CallerRunsPolicy) returned an
        // already-computed result from future.get(), silently disabling the wall-clock deadline
        // exactly under load — an unbounded slow-drip stall (audit). The rejection is a
        // DEDICATED BodyReadSaturatedException: local backpressure is not a peer failure, so
        // callers (PeerDiscovery failure counts, the sync round's ban score) must be able to
        // tell it apart from a genuine transport IOException.
        CountDownLatch started = new CountDownLatch(16);
        CountDownLatch release = new CountDownLatch(1);
        var threads = new ArrayList<Thread>();
        for (int i = 0; i < 16; i++) {
            Thread t = new Thread(() -> {
                try {
                    BodyReadDeadline.call(Duration.ofSeconds(30), new AtomicReference<>(), () -> {
                        started.countDown();
                        release.await();
                        return null;
                    });
                } catch (IOException | InterruptedException ignored) {
                    // torn down by the test: irrelevant
                }
            });
            t.setDaemon(true);
            t.start();
            threads.add(t);
        }
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS), "all workers occupied");
            var ex = assertThrows(BodyReadSaturatedException.class, () ->
                BodyReadDeadline.call(Duration.ofSeconds(1), new AtomicReference<>(), () -> null));
            assertTrue(String.valueOf(ex.getMessage()).contains("saturated"),
                "expected a saturation rejection, got: " + ex.getMessage());
        } finally {
            release.countDown();
            for (Thread t : threads) {
                t.join(5_000);
            }
        }
    }

    @Test
    void idleDeadlineKillsAStalledExchange() {
        // No progress is ever signalled: the idle bound must fire even though the exchange
        // itself "never" returns (slow-drip stall).
        AtomicLong noProgress = new AtomicLong();
        long t0 = System.nanoTime();
        var ex = assertThrows(IOException.class, () ->
            BodyReadDeadline.callIdle(Duration.ofMillis(400), new AtomicReference<>(), noProgress, () -> {
                Thread.sleep(30_000);
                return null;
            }));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(elapsedMs < 10_000, "stalled exchange must hit the idle deadline: " + elapsedMs + "ms");
        assertTrue(String.valueOf(ex.getMessage()).contains("idle"),
            "expected an idle-deadline rejection, got: " + ex.getMessage());
    }

    @Test
    void progressAboveTheMinimumRateKeepsASlowExchangeAlive() throws Exception {
        // Total runtime (~1.2s) far exceeds the 400ms idle bound and spans three rate windows, but
        // 4 KiB every 100ms is ~40 KiB/s, five times the floor: a FIXED whole-exchange deadline
        // would have killed it (the /sync slow-link fix), the rate floor must not.
        AtomicLong progress = new AtomicLong();
        String out = BodyReadDeadline.callIdle(Duration.ofMillis(400), new AtomicReference<>(), progress, () -> {
            for (int i = 0; i < 12; i++) {
                Thread.sleep(100);
                progress.addAndGet(4 * 1024);
            }
            return "done";
        });
        assertEquals("done", out);
    }

    @Test
    void aTrickleThatKeepsTheIdleBoundArmedIsCutByTheMinimumRate() {
        // A byte every 50ms never lets the 400ms idle bound expire, yet averages 20 B/s against a
        // floor of 8 KiB/s: only the rate rule can end it (review finding H3).
        AtomicLong progress = new AtomicLong();
        long t0 = System.nanoTime();
        var ex = assertThrows(IOException.class, () ->
            BodyReadDeadline.callIdle(Duration.ofMillis(400), new AtomicReference<>(), progress, () -> {
                while (true) {
                    Thread.sleep(50);
                    progress.incrementAndGet();
                }
            }));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(elapsedMs < 5_000, "the trickle must be cut near one window, not ride on: " + elapsedMs + "ms");
        assertTrue(String.valueOf(ex.getMessage()).contains("minimum rate"),
            "expected the rate floor to fire, got: " + ex.getMessage());
    }

    @Test
    void aFastStartThatThenTricklesIsCutOnceTheBurstLeavesTheWindow() {
        // 1 MiB up front buys no lasting credit: the rate is the average over the LAST window, so
        // once the burst has slid out of it the trickle that follows is judged on its own.
        AtomicLong progress = new AtomicLong();
        var ex = assertThrows(IOException.class, () ->
            BodyReadDeadline.callIdle(Duration.ofMillis(400), new AtomicReference<>(), progress, () -> {
                progress.addAndGet(1024 * 1024);
                while (true) {
                    Thread.sleep(50);
                    progress.incrementAndGet();
                }
            }));
        assertTrue(String.valueOf(ex.getMessage()).contains("minimum rate"),
            "expected the rate floor to fire after the burst slid out, got: " + ex.getMessage());
    }
}
