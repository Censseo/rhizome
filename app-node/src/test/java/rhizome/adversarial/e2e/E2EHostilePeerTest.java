package rhizome.adversarial.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import rhizome.crypto.SHA256Hash;
import rhizome.net.PeerId;
import rhizome.node.RhizomeNode;

/**
 * A real node meeting a real hostile peer over a real socket.
 *
 * <p>The lie is free and the proof is not — that asymmetry is the whole design of the sync path,
 * and the property under test is that a peer's <em>claims</em> can never cost the victim local
 * state. What the network level adds over the component suites is everything between the claim and
 * the judgement: the response is parsed by the real client, bounded by the real caps, timed by the
 * real deadlines, and the victim is meanwhile mining on its own thread. A defence that holds in
 * isolation and drops the chain under that concurrency is the failure this layer exists to catch.
 *
 * <p>Every scenario asserts the same three things after the encounter: the victim's history is
 * untouched at a settled height, the victim is still producing blocks, and the victim is not
 * degraded. A refusal that costs the node its chain, its liveness or its integrity is not a
 * successful defence.
 */
class E2EHostilePeerTest {

    @TempDir
    Path tempDir;

    private record Untouched(SHA256Hash secondBlock, long height, BigInteger work) {
        static Untouched of(RhizomeNode node) {
            return new Untouched(node.engine().blockAt(2).hash(), node.engine().height(),
                node.engine().totalWork());
        }
    }

    private static void assertSurvivedIntact(RhizomeNode victim, Untouched before)
            throws InterruptedException {
        assertEquals(before.secondBlock(), victim.engine().blockAt(2).hash(),
            "the victim's history was rewritten by a peer that proved nothing");
        assertTrue(victim.engine().height() >= before.height(),
            "the victim lost chain height to a hostile peer");
        assertTrue(victim.engine().totalWork().compareTo(before.work()) >= 0,
            "the victim lost accumulated work");
        assertFalse(victim.engine().isDegraded(),
            "the encounter left the victim degraded, which halts every new-tip write");

        long resumed = victim.engine().height();
        TestNetwork.await(() -> victim.engine().height() > resumed,
            () -> "the victim stopped producing blocks after the encounter");
    }

    /** Adds one peer and waits for its admission to complete before the caller adds another. */
    private static void admit(RhizomeNode node, String peerUrl) throws InterruptedException {
        node.service().addPeer(peerUrl);
        TestNetwork.await(() -> node.knownPeers().contains(peerUrl),
            () -> "peer " + peerUrl + " was never admitted; known: " + node.knownPeers());
    }

    private static void meet(RhizomeNode victim, String peerUrl) throws InterruptedException {
        admit(victim, peerUrl);
        for (int round = 0; round < 4; round++) {
            victim.syncRound();
        }
    }

    /**
     * E2E-11 — the canonical lying peer: it claims a chain thousands of blocks long carrying
     * astronomical work, shares the victim's genesis so the fork probe engages, and then serves a
     * branch that has paid for nothing. The victim must not move a single block.
     */
    @Test
    void aPeerClaimingHugeWorkAndProvingNoneChangesNothing() throws Exception {
        try (TestNetwork network = new TestNetwork(tempDir)) {
            RhizomeNode victim = network.node("victim").mining().blockInterval(150).start();
            TestNetwork.awaitHeight(victim, 5);
            Untouched before = Untouched.of(victim);

            try (HostilePeer liar = HostilePeer.builder()
                    .sharesGenesisWith(victim)
                    .claimsHeight(5_000)
                    .claimsWork(() -> HostilePeer.totalWorkBody(BigInteger.TWO.pow(220).toString()))
                    .serves(() -> HostilePeer.unprovenWindow(2, 33, 30))
                    .start()) {
                meet(victim, liar.url());
                liar.assertReached("/sync");
                assertSurvivedIntact(victim, before);
            }
        }
    }

    /**
     * E2E-12 — the same lie with a malformed branch instead of an unproven one. A window the
     * decoder cannot parse must be contained inside the sync pass rather than escaping as a
     * failure that takes the node with it.
     */
    @Test
    void aPeerServingAnUndecodableBranchIsContainedInsideTheSyncPass() throws Exception {
        try (TestNetwork network = new TestNetwork(tempDir)) {
            RhizomeNode victim = network.node("victim").mining().blockInterval(150).start();
            TestNetwork.awaitHeight(victim, 5);
            Untouched before = Untouched.of(victim);

            byte[] garbage = new byte[4096];
            new java.util.Random(42).nextBytes(garbage);
            try (HostilePeer liar = HostilePeer.builder()
                    .sharesGenesisWith(victim)
                    .claimsHeight(900)
                    .serves(() -> garbage)
                    .start()) {
                meet(victim, liar.url());
                liar.assertReached("/sync");
                assertSurvivedIntact(victim, before);
            }
        }
    }

    /**
     * E2E-13 — an oversized scalar. {@code /total_work} is a number the victim must parse before it
     * can rank the peer, so an unbounded body there is a parse-then-OOM primitive. It has to be
     * refused on size, before the parse.
     */
    @Test
    void aPeerAnsweringWithAnEnormousScalarIsRejectedNotParsed() throws Exception {
        try (TestNetwork network = new TestNetwork(tempDir)) {
            RhizomeNode victim = network.node("victim").mining().blockInterval(150).start();
            TestNetwork.awaitHeight(victim, 5);
            Untouched before = Untouched.of(victim);

            String enormous = "9".repeat(4 * 1024 * 1024);
            try (HostilePeer liar = HostilePeer.builder()
                    .sharesGenesisWith(victim)
                    .claimsWork(() -> HostilePeer.totalWorkBody(enormous))
                    .start()) {
                meet(victim, liar.url());
                liar.assertReached("/total_work");
                assertEquals(0, liar.requests("/block") + liar.requests("/headers") + liar.requests("/sync"),
                    "the victim went on to judge a peer whose scalar it had not bounded");
                assertSurvivedIntact(victim, before);
            }
        }
    }

    /**
     * E2E-14 — a peer that is merely broken, answering 500 to everything. This must read as a
     * transport failure: the victim keeps working and, crucially, does <em>not</em> ban it. Banning
     * on transport errors is how two honest nodes lock each other out of a network.
     */
    @Test
    void aPeerFailingEveryRequestIsNotTreatedAsMisbehaviour() throws Exception {
        try (TestNetwork network = new TestNetwork(tempDir)) {
            RhizomeNode victim = network.node("victim").mining().blockInterval(150).start();
            TestNetwork.awaitHeight(victim, 5);
            Untouched before = Untouched.of(victim);

            try (HostilePeer broken = HostilePeer.builder().failsEverythingWith(500).start()) {
                meet(victim, broken.url());
                broken.assertReached("/total_work");
                assertSurvivedIntact(victim, before);
                assertFalse(victim.banList().isBanned(PeerId.of(broken.url())),
                    "a peer that only fails to answer has not misbehaved and must not be banned");
            }
        }
    }

    /**
     * E2E-15 — a peer that trickles its response forever, one byte every half second. Each byte is
     * progress, so an idle-only timeout would never fire.
     *
     * <p>What reclaims the round here is the scalar deadline: a round opens with
     * {@code /total_work}, a tiny body read under {@code HttpPeerSource.SCALAR_DEADLINE} (5 s,
     * whole-exchange), and this peer drips on every path, so the round ends there and {@code /sync}
     * is never requested. The peer that passes the scalar probes and trickles {@code /sync} instead
     * is the next test's scenario.
     *
     * <p>What this proves is the part that holds for any parked exchange — a node that merely
     * survives by stopping is no better off. The parked round is confined to the sync thread: block
     * production runs on its own and must be entirely unaffected while the exchange hangs. That is
     * asserted directly, by counting the blocks mined during the park.
     */
    @Test
    void aPeerThatDripsForeverParksOnlyItsOwnSyncRoundAndNeverProduction() throws Exception {
        try (TestNetwork network = new TestNetwork(tempDir)) {
            RhizomeNode victim = network.node("victim").mining().blockInterval(150).start();
            TestNetwork.awaitHeight(victim, 5);
            Untouched before = Untouched.of(victim);

            try (HostilePeer slow = HostilePeer.builder().dripsForever().start()) {
                victim.service().addPeer(slow.url());
                TestNetwork.await(() -> victim.knownPeers().contains(slow.url()),
                    () -> "the dripping peer was never admitted");

                long heightAtStart = victim.engine().height();
                long started = System.currentTimeMillis();
                victim.syncRound();
                long elapsed = System.currentTimeMillis() - started;

                slow.assertReached("/total_work");
                assertTrue(elapsed < 2 * PEER_REQUEST_DEADLINE_MS,
                    "the exchange was never reclaimed: the round ran for " + elapsed + " ms");
                assertTrue(victim.engine().height() - heightAtStart >= 10,
                    "block production stalled while a peer exchange hung — the drip reached past "
                        + "the sync thread (mined only "
                        + (victim.engine().height() - heightAtStart) + " blocks in " + elapsed + " ms)");
                assertSurvivedIntact(victim, before);
            }
        }
    }

    /**
     * {@code HttpPeerSource.REQUEST_DEADLINE}: the deadline on one peer request. For {@code /sync}
     * it is the idle bound and also the window of the minimum-rate rule; for the scalar fetches it
     * is only a generous ceiling, the 5 s scalar deadline being what actually ends the round.
     */
    private static final long PEER_REQUEST_DEADLINE_MS = 30_000;

    /**
     * E2E-15 — the peer that passes every scalar probe and only then trickles {@code /sync}, one
     * byte every half second, so each byte is progress and the 30 s idle bound is re-armed forever.
     * Only the minimum average rate can end the exchange, and it has to: the round is the node's
     * single sync thread, and a parked {@code /sync} is what held a reorg window open.
     *
     * <p>The node must keep working while the exchange is parked — mining on its own thread and
     * answering its API — and the round must end near one window rather than ride on the drip,
     * as a transport failure that earns the peer no ban.
     */
    @Test
    void aPeerThatPassesTheProbesAndTricklesSyncIsCutWhileTheNodeKeepsMiningAndAnswering()
            throws Exception {
        try (TestNetwork network = new TestNetwork(tempDir)) {
            RhizomeNode victim = network.node("victim").mining().blockInterval(150).start();
            TestNetwork.awaitHeight(victim, 5);
            Untouched before = Untouched.of(victim);

            try (HostilePeer slow = HostilePeer.builder()
                    .sharesGenesisWith(victim)
                    .claimsHeight(5_000)
                    // The JSON a real node serves: a bare number is refused as malformed, which ends
                    // the round at the probe and would make this scenario never reach /sync.
                    .claimsWork(() -> "{\"totalWork\":\"" + BigInteger.TWO.pow(220) + "\"}")
                    .dripsSyncForever()
                    .start()) {
                admit(victim, slow.url());

                long heightAtStart = victim.engine().height();
                long started = System.currentTimeMillis();
                CompletableFuture<Void> round = CompletableFuture.runAsync(victim::syncRound);

                TestNetwork.await(() -> slow.requests("/sync") > 0,
                    () -> "the round never reached /sync: the scenario did not run");
                int answered = 0;
                while (!round.isDone() && System.currentTimeMillis() - started < 3 * PEER_REQUEST_DEADLINE_MS) {
                    assertEquals(200, RawHttp.get(victim.apiPort(), "/block_count", Map.of()).status(),
                        "the node stopped answering while a peer trickled /sync");
                    answered++;
                    Thread.sleep(500);
                }
                assertTrue(round.isDone(), "the trickled /sync was never cut: the round is still parked after "
                    + (System.currentTimeMillis() - started) + " ms");
                round.get();
                long elapsed = System.currentTimeMillis() - started;

                assertTrue(elapsed < PEER_REQUEST_DEADLINE_MS + 15_000,
                    "the round rode the drip instead of ending near one window: " + elapsed + " ms");
                assertTrue(answered >= 10, "the node was only probed " + answered + " times during the park");
                assertTrue(victim.engine().height() - heightAtStart >= 10,
                    "block production stalled while a peer trickled /sync (mined only "
                        + (victim.engine().height() - heightAtStart) + " blocks in " + elapsed + " ms)");
                assertFalse(victim.banList().isBanned(PeerId.of(slow.url())),
                    "a cut transport is an outage, not misbehaviour, and must not be banned");
                assertSurvivedIntact(victim, before);
            }
        }
    }

    /**
     * E2E-28 — the realistic topology: honest nodes do not meet a liar alone, they meet one while
     * also talking to each other. The liar sits in both their peer sets, claiming a chain that
     * dwarfs theirs, and the property is that it changes nothing — the honest pair still converges
     * on the history they mined between them.
     *
     * <p>This is the composition the single-victim scenarios cannot show. A defence that holds
     * against one hostile peer but lets it poison the fork choice between two honest ones would
     * pass every test above.
     */
    @Test
    void twoHonestNodesConvergeWithEachOtherDespiteALiarInBothPeerSets() throws Exception {
        try (TestNetwork network = new TestNetwork(tempDir)) {
            RhizomeNode alice = network.node("alice").mining().blockInterval(250).start();
            RhizomeNode bob = network.node("bob").mining().blockInterval(250).start();

            TestNetwork.awaitHeight(alice, 6);
            TestNetwork.awaitHeight(bob, 6);

            try (HostilePeer liar = HostilePeer.builder()
                    .sharesGenesisWith(alice)
                    .claimsHeight(10_000)
                    .claimsWork(() -> HostilePeer.totalWorkBody(BigInteger.TWO.pow(230).toString()))
                    .serves(() -> HostilePeer.unprovenWindow(2, 33, 30))
                    .start()) {

                // One admission at a time, each awaited. PeerAdmissionQueue coalesces by HOSTNAME
                // (not by URL) so that an attacker cannot queue unbounded DNS resolutions for one
                // slow host by varying the port — which means that on a single machine, where
                // every node is a port on 127.0.0.1, a second concurrent /add_peer is dropped
                // outright rather than queued. Firing them together silently admits one peer and
                // leaves the scenario testing a topology it never built.
                admit(alice, TestNetwork.urlOf(bob));
                admit(bob, TestNetwork.urlOf(alice));
                admit(alice, liar.url());
                admit(bob, liar.url());

                TestNetwork.syncUntil(java.util.List.of(alice, bob), () -> {
                    long settled = Math.max(2,
                        Math.min(alice.engine().height(), bob.engine().height()) - 2);
                    return alice.engine().blockAt(settled).hash()
                        .equals(bob.engine().blockAt(settled).hash());
                });

                long settled = Math.max(2,
                    Math.min(alice.engine().height(), bob.engine().height()) - 2);
                assertEquals(alice.engine().blockAt(settled).hash(),
                    bob.engine().blockAt(settled).hash(),
                    "the honest pair failed to agree while a liar was in the peer set");
                assertEquals(alice.engine().blockAt(2).hash(), bob.engine().blockAt(2).hash(),
                    "convergence must reach the fork point");
                liar.assertReached("/sync");
                assertFalse(alice.engine().isDegraded() || bob.engine().isDegraded(),
                    "the liar left an honest node degraded");
            }
        }
    }
}
