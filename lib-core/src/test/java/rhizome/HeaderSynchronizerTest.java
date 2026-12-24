package rhizome;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import rhizome.core.block.Block;
import rhizome.core.block.BlockHeader;
import rhizome.core.block.BlockImpl;
import rhizome.core.blockchain.ChainEngine;
import rhizome.core.blockchain.ChainStore;
import rhizome.core.blockchain.ChainSynchronizer;
import rhizome.core.blockchain.HeaderSynchronizer;
import rhizome.core.blockchain.InMemoryChainStore;
import rhizome.core.blockchain.LocalSaturationException;
import rhizome.core.blockchain.Miner;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.blockchain.PeerSource;
import rhizome.core.blockchain.PeerUnavailableException;
import rhizome.core.blockchain.SupplyStamp;
import rhizome.core.blockchain.TestNodeStores;
import rhizome.crypto.PowAlgorithm;
import rhizome.crypto.SHA256Hash;
import rhizome.core.ledger.InMemoryLedger;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.merkletree.MerkleTree;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;

/**
 * The headers-first synchroniser: it extends and reorgs like the old block-based one,
 * but a peer that lies about its total work is refused after downloading only headers —
 * never a block — and a peer without the /headers endpoint transparently falls back to
 * full-block sync.
 */
class HeaderSynchronizerTest {

    private static final NetworkParameters PARAMS = NetworkParameters.testnet().toBuilder()
        .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(4).minDifficulty(4).build();

    private static ChainEngine newEngine() {
        return newEngine(new InMemoryChainStore());
    }

    private static ChainEngine newEngine(ChainStore store) {
        return ChainEngine.boot(
                PARAMS,
                TestNodeStores.mixing(new InMemoryLedger(), store),
                new LedgerSnapshot("t", 0, PARAMS.chainId()))
            .clock(() -> 100_000_000_000L)
            .build();
    }

    /** A fresh engine over {@code store} holding {@code source}'s chain up to {@code height}. */
    private static ChainEngine prefixOf(ChainEngine source, long height, ChainStore store) {
        ChainEngine copy = newEngine(store);
        for (long h = 2; h <= height; h++) {
            assertEquals(ExecutionStatus.SUCCESS, copy.addBlock(source.blockAt(h)));
        }
        return copy;
    }

    private static void mine(ChainEngine engine, PublicAddress miner, AtomicLong clock, int count) {
        for (int i = 0; i < count; i++) {
            long h = engine.height() + 1;
            var b = (BlockImpl) BlockImpl.builder().id((int) h)
                .timestamp(clock.addAndGet(90_000)).difficulty(engine.difficulty())
                .lastBlockHash(engine.tipHash())
                .supply(SupplyStamp.next(engine, h, engine.difficulty())).build();
            b.addTransaction(Transaction.of(miner, new TransactionAmount(PARAMS.miningReward(h))));
            var tree = new MerkleTree();
            tree.setItems(b.transactions());
            b.merkleRoot(tree.getRootHash());
            b.nonce(Miner.mineNonce(b.hash(), b.difficulty(), PARAMS.powAlgorithm()));
            assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(b));
        }
    }

    /** A {@link PeerSource} reading straight from an engine (in-process, no HTTP). */
    static class EnginePeer implements PeerSource {
        final ChainEngine e;
        int blockFetches = 0;
        long prunedBelow = 0;
        EnginePeer(ChainEngine e) { this.e = e; }
        @Override public long height() { return e.height(); }
        @Override public BigInteger totalWork() { return e.totalWork(); }
        @Override public long prunedBelow() { return prunedBelow; }
        @Override public SHA256Hash blockHash(long h) { return e.blockAt(h).hash(); }
        @Override public List<Block> blocks(long start, long end) {
            blockFetches++;
            List<Block> out = new ArrayList<>();
            for (long h = start; h <= Math.min(end, e.height()); h++) out.add(e.blockAt(h));
            return out;
        }
        @Override public List<BlockHeader> headers(long start, long end) {
            List<BlockHeader> out = new ArrayList<>();
            for (long h = start; h <= Math.min(end, e.height()); h++) out.add(e.headerAt(h));
            return out;
        }
        @Override public Block orphan(SHA256Hash hash) { return e.orphanBlock(hash); }
    }

    /** Mines and gossips an orphan sibling of the current tip (not part of the canonical chain). */
    private static BlockImpl mineOrphan(ChainEngine engine, PublicAddress miner, AtomicLong clock) {
        long tipHeight = engine.height();
        SHA256Hash grandparent = engine.blockAt(tipHeight - 1).hash();
        var orphan = (BlockImpl) BlockImpl.builder().id((int) tipHeight)
            .timestamp(clock.addAndGet(500)).difficulty(engine.difficulty())
            .lastBlockHash(grandparent).uncles(new ArrayList<>()).build();
        orphan.addTransaction(Transaction.of(miner, new TransactionAmount(PARAMS.miningReward(tipHeight))));
        var tree = new MerkleTree();
        tree.setItems(orphan.transactions());
        orphan.merkleRoot(tree.getRootHash());
        orphan.nonce(Miner.mineNonce(orphan.hash(), orphan.difficulty(), PARAMS.powAlgorithm()));
        engine.registerOrphan(orphan);
        return orphan;
    }

    /** Mines the next canonical block citing {@code orphan} as an uncle (protocol-incentivised). */
    private static BlockImpl mineNephew(ChainEngine engine, BlockImpl orphan, AtomicLong clock) {
        long height = engine.height() + 1;
        var ref = new rhizome.core.block.UncleRef(orphan.hash(), orphan.difficulty(),
            ((rhizome.core.transaction.TransactionImpl) orphan.transactions().get(0)).to());
        var b = (BlockImpl) BlockImpl.builder().id((int) height)
            .timestamp(clock.addAndGet(1000)).difficulty(engine.difficulty())
            .lastBlockHash(engine.tipHash()).uncles(new ArrayList<>(List.of(ref)))
            .supply(SupplyStamp.next(engine, height, engine.difficulty(), List.of(ref))).build();
        b.addTransaction(Transaction.of(PublicAddress.random(),
            new TransactionAmount(PARAMS.miningReward(height))));
        var tree = new MerkleTree();
        tree.setItems(b.transactions());
        b.merkleRoot(tree.getRootHash());
        b.nonce(Miner.mineNonce(b.hash(), b.difficulty(), PARAMS.powAlgorithm()));
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(b));
        return b;
    }

    @Test
    void extendsFromHeavierPeer() {
        ChainEngine peer = newEngine();
        mine(peer, PublicAddress.random(), new AtomicLong(0), 5);

        ChainEngine local = newEngine();
        ChainSynchronizer.Result r = new HeaderSynchronizer(local).syncFrom(new EnginePeer(peer));

        assertEquals(ChainSynchronizer.Result.EXTENDED, r);
        assertEquals(6, local.height());
        assertEquals(peer.totalWork(), local.totalWork());
        assertTrue(local.tipHash().equals(peer.tipHash()));
    }

    @Test
    void extendsAcrossMultipleBodyWindowsInOrder() {
        // More than BLOCKS_PER_FETCH (200) blocks, so applyBodies pipelines across at least two fetch
        // windows: the "prefetch next window while applying current" path must apply every body in the
        // right order and reach the exact peer tip (the pipeline overlaps I/O but must not reorder or
        // drop blocks).
        ChainEngine peer = newEngine();
        mine(peer, PublicAddress.random(), new AtomicLong(0), 250);

        ChainEngine local = newEngine();
        ChainSynchronizer.Result r = new HeaderSynchronizer(local).syncFrom(new EnginePeer(peer));

        assertEquals(ChainSynchronizer.Result.EXTENDED, r);
        assertEquals(251, local.height());
        assertEquals(peer.totalWork(), local.totalWork());
        assertTrue(local.tipHash().equals(peer.tipHash()));
        // Spot-check bodies landed at the right heights (in-order apply across the window boundary).
        for (long h = 2; h <= 251; h += 37) {
            assertEquals(peer.blockAt(h).hash(), local.blockAt(h).hash(), "block " + h + " must match");
        }
    }

    /**
     * A long window is validated slice by slice and reports as it goes: a 16 000-header catch-up
     * spent ~7 min in one silent validation on the staging devbox (2026-12-08), height frozen and no
     * log line, and looked wedged. The slices must still adopt exactly the peer's chain, every slice
     * and every applied body window must report in order, and the round must end by clearing it.
     */
    @Test
    void aLongRoundReportsHeaderThenBodyProgressAndClearsItAtTheEnd() {
        ChainEngine peer = newEngine();
        mine(peer, PublicAddress.random(), new AtomicLong(0), 250);
        ChainEngine local = newEngine();
        HeaderSynchronizer sync = new HeaderSynchronizer(local, 20_000, 100);
        List<HeaderSynchronizer.Progress> seen = new ArrayList<>();
        sync.onProgress(seen::add);

        assertEquals(ChainSynchronizer.Result.EXTENDED, sync.syncFrom(new EnginePeer(peer)));
        assertEquals(peer.tipHash(), local.tipHash());

        List<String> steps = seen.stream()
            .map(p -> p == null ? "end" : p.phase() + " " + p.done() + "/" + p.total() + " -> " + p.targetHeight())
            .toList();
        assertEquals(List.of(
            "headers 0/250 -> 251", "headers 100/250 -> 251", "headers 200/250 -> 251", "headers 250/250 -> 251",
            "bodies 0/250 -> 251", "bodies 200/250 -> 251", "bodies 250/250 -> 251",
            "end"), steps);
    }

    /** A short window reports nothing: it is over before anyone could read it. */
    @Test
    void aShortRoundReportsNothing() {
        ChainEngine peer = newEngine();
        mine(peer, PublicAddress.random(), new AtomicLong(0), 5);
        ChainEngine local = newEngine();
        HeaderSynchronizer sync = new HeaderSynchronizer(local, 20_000, 100);
        List<HeaderSynchronizer.Progress> seen = new ArrayList<>();
        sync.onProgress(seen::add);

        assertEquals(ChainSynchronizer.Result.EXTENDED, sync.syncFrom(new EnginePeer(peer)));
        assertEquals(List.of(), seen);
    }

    @Test
    void reorgsToAHeavierBranch() {
        ChainEngine local = newEngine();
        mine(local, PublicAddress.random(), new AtomicLong(0), 3); // local: genesis + 3

        ChainEngine peer = newEngine();
        mine(peer, PublicAddress.random(), new AtomicLong(0), 6); // peer: genesis + 6, heavier

        ChainSynchronizer.Result r = new HeaderSynchronizer(local).syncFrom(new EnginePeer(peer));

        assertEquals(ChainSynchronizer.Result.REORGED, r);
        assertEquals(7, local.height());
        assertTrue(local.tipHash().equals(peer.tipHash()));
    }

    /**
     * Our chain of {@code shared} blocks above genesis, built over {@code localStore}, and a peer
     * holding exactly those blocks plus {@code extra} more: a heavier peer that merely extends us.
     */
    private static ChainEngine[] localAndExtendingPeer(int shared, int extra, ChainStore localStore) {
        AtomicLong clock = new AtomicLong(0);
        PublicAddress miner = PublicAddress.random();
        ChainEngine local = newEngine(localStore);
        mine(local, miner, clock, shared);
        ChainEngine peer = prefixOf(local, local.height(), new InMemoryChainStore());
        mine(peer, miner, clock, extra);
        return new ChainEngine[] {local, peer};
    }

    /**
     * A peer that lies to the locator: its single-height probes above {@code lieAbove} are answered
     * from {@code decoy}, a different branch, so the search places the fork at {@code lieAbove} —
     * below the real one. Its range fetches stay truthful, so the headers it then serves above the
     * claimed fork are, for a peer that really extends us, our own.
     */
    private static EnginePeer locatorLiar(ChainEngine peer, ChainEngine decoy, long lieAbove) {
        return new EnginePeer(peer) {
            @Override public List<BlockHeader> headers(long start, long end) {
                return start == end && start > lieAbove
                    ? List.of(decoy.headerAt(start)) : super.headers(start, end);
            }
        };
    }

    /**
     * REORG-04 — a peer lies to the locator and places the fork three blocks below our tip although
     * it merely extends our chain, hoping the victim pops its own blocks and re-executes them from
     * the peer. The first header it serves above the claimed fork is our own header at that height,
     * so the claim is refused on that one comparison: nothing is popped, no body is fetched, no PoW
     * is checked, and no state moves. An honest peer that adopted our tip mid-exchange serves the same
     * header, so the refusal is a transport fault (the failure count), not PEER_INVALID (a strike).
     */
    @Test
    void aPeerLyingToTheLocatorCannotPopTheLocalChain() {
        ChainSynchronizerTest.PopCountingStore store = new ChainSynchronizerTest.PopCountingStore();
        ChainEngine[] chains = localAndExtendingPeer(10, 3, store);
        ChainEngine local = chains[0];
        ChainEngine decoy = newEngine();
        mine(decoy, PublicAddress.random(), new AtomicLong(0), (int) chains[1].height() - 1);
        EnginePeer liar = locatorLiar(chains[1], decoy, local.height() - 3);
        long height = local.height();
        SHA256Hash tip = local.tipHash();
        BigInteger work = local.totalWork();
        byte[] stateRoot = local.stateRoot();

        assertThrows(PeerUnavailableException.class, () -> new HeaderSynchronizer(local).syncFrom(liar));

        assertEquals(0, store.pops, "a false fork point must never cost the victim a pop");
        assertEquals(0, liar.blockFetches, "no body is downloaded for a refused fork point");
        assertEquals(height, local.height());
        assertEquals(tip, local.tipHash());
        assertEquals(work, local.totalWork());
        assertArrayEquals(stateRoot, local.stateRoot());
    }

    /**
     * REORG-04 — the counterpart: the same fork depth, but a REAL fork. Both chains share eight blocks
     * and then diverge, the locator is honest, and the peer's first header above the fork differs
     * from ours, so the heavier branch is adopted — popping exactly the three blocks above the fork.
     */
    @Test
    void anHonestPeerWithARealForkAboveGenesisStillReorgs() {
        ChainEngine base = newEngine();
        AtomicLong clock = new AtomicLong(0);
        mine(base, PublicAddress.random(), clock, 7); // heights 2..8, shared
        ChainSynchronizerTest.PopCountingStore store = new ChainSynchronizerTest.PopCountingStore();
        ChainEngine local = prefixOf(base, base.height(), store);
        mine(local, PublicAddress.random(), new AtomicLong(clock.get()), 3); // 9..11
        ChainEngine peer = prefixOf(base, base.height(), new InMemoryChainStore());
        mine(peer, PublicAddress.random(), new AtomicLong(clock.get()), 5);  // 9..13, heavier

        ChainSynchronizer.Result r = new HeaderSynchronizer(local).syncFrom(new EnginePeer(peer));

        assertEquals(ChainSynchronizer.Result.REORGED, r);
        assertEquals(3, store.pops, "only the blocks above the real fork are popped");
        assertEquals(peer.tipHash(), local.tipHash());
        assertEquals(peer.height(), local.height());
    }

    /**
     * REORG-04 / REORG-14 — the identical-prefix check must not mistake a race for a lie. The peer
     * extends our tip honestly, the locator puts the fork AT our tip, and while the header window is
     * fetched gossip delivers the very block the peer serves first. Our tip then sits above the
     * claimed fork and equals the peer's header there, but that block arrived after the fork was
     * claimed: an honest peer is not struck for it.
     */
    @Test
    void aPeerServingTheBlockGossipJustDeliveredIsNotALiar() {
        ChainEngine[] chains = localAndExtendingPeer(5, 2, new InMemoryChainStore());
        ChainEngine local = chains[0];
        long tip = local.height();
        EnginePeer racing = new EnginePeer(chains[1]) {
            @Override public List<BlockHeader> headers(long start, long end) {
                if (start != end && local.height() == tip) {
                    assertEquals(ExecutionStatus.SUCCESS, local.addBlock(e.blockAt(tip + 1))); // gossip wins
                }
                return super.headers(start, end);
            }
        };

        ChainSynchronizer.Result r = new HeaderSynchronizer(local).syncFrom(racing);

        assertNotEquals(ChainSynchronizer.Result.PEER_INVALID, r, "a race with gossip is not a peer fault");
        assertEquals(chains[1].tipHash(), local.tipHash());
    }

    /**
     * REORG-04 — the honest twin of the locator lie, which the equal-work tie produces: our tip and the
     * peer's are rivals of equal work, the locator meets the peer still on its own, and the peer then
     * adopts ours, as the loser of the digest tie-break does, before the window is fetched. Its first
     * header above the fork is our own, exactly what a liar serves. Nothing is popped, and the exchange
     * fails as a transport fault, which feeds the failure count, never as PEER_INVALID, a strike
     * toward a ban.
     */
    @Test
    void aPeerThatAdoptedOurTipBetweenTheProbeAndTheFetchIsNotStruck() {
        ChainEngine base = newEngine();
        AtomicLong clock = new AtomicLong(0);
        mine(base, PublicAddress.random(), clock, 5);
        ChainSynchronizerTest.PopCountingStore store = new ChainSynchronizerTest.PopCountingStore();
        ChainEngine local = prefixOf(base, base.height(), store);
        mine(local, PublicAddress.random(), new AtomicLong(clock.get()), 1);
        ChainEngine rival = prefixOf(base, base.height(), new InMemoryChainStore());
        mine(rival, PublicAddress.random(), new AtomicLong(clock.get()), 1); // same height, same work
        long fork = base.height();
        EnginePeer adopting = new EnginePeer(rival) {
            @Override public List<BlockHeader> headers(long start, long end) {
                List<BlockHeader> served = super.headers(start, end);
                if (start == fork && !e.tipHash().equals(local.tipHash())) { // the locator has met the fork
                    rhizome.core.blockchain.ChainEngineTestAccess.popBlock(e);
                    assertEquals(ExecutionStatus.SUCCESS, e.addBlock(local.blockAt(fork + 1)));
                }
                return served;
            }
        };

        assertThrows(PeerUnavailableException.class, () -> new HeaderSynchronizer(local).syncFrom(adopting));

        assertEquals(0, store.pops, "the race must not cost the node a pop");
        assertEquals(0, adopting.blockFetches, "no body is downloaded for a refused fork point");
    }

    @Test
    void peerLyingAboutTotalWorkCostsOnlyHeaders() {
        ChainEngine local = newEngine();
        mine(local, PublicAddress.random(), new AtomicLong(0), 5); // real work W

        ChainEngine peer = newEngine();
        mine(peer, PublicAddress.random(), new AtomicLong(0), 2); // only 2 blocks of real work

        // The peer claims enormous work but can only serve its 2 light headers.
        EnginePeer liar = new EnginePeer(peer) {
            @Override public BigInteger totalWork() { return e.totalWork().add(BigInteger.TWO.pow(200)); }
        };

        ChainSynchronizer.Result r = new HeaderSynchronizer(local).syncFrom(liar);

        // The peer served structurally VALID headers that simply prove less work — it loses the
        // fork race but committed no protocol violation, so it is left alone (NO_CHANGE), not banned as
        // PEER_INVALID (audit 5th-pass, reorg-gate metric: don't ban a peer that merely claims more than it
        // proves). Local is still untouched and no body was downloaded.
        assertEquals(ChainSynchronizer.Result.NO_CHANGE, r);
        assertEquals(6, local.height(), "local chain untouched");
        assertEquals(0, liar.blockFetches, "gate rejected on headers alone — no body downloaded");
    }

    /**
     * REORG-23 — a peer that answers the locator's probes with our own headers up to {@code agreeUpTo},
     * claims a taller chain, then serves an empty list for the header window above the fork.
     */
    private static PeerSource emptyWindowPeer(ChainEngine ours, long agreeUpTo, BigInteger claimedWork) {
        return new EnginePeer(ours) {
            @Override public long height() { return ours.height() + 3; }
            @Override public BigInteger totalWork() { return claimedWork; }
            @Override public List<BlockHeader> headers(long start, long end) {
                return start == end && start <= agreeUpTo ? List.of(ours.headerAt(start)) : List.of();
            }
        };
    }

    /** The empty window is refused as an invalid chain, for free: no body asked for, nothing moved. */
    private static void assertEmptyWindowIsRefused(ChainEngine ours, long agreeUpTo, BigInteger claimedWork) {
        long height = ours.height();
        SHA256Hash tip = ours.tipHash();
        EnginePeer peer = (EnginePeer) emptyWindowPeer(ours, agreeUpTo, claimedWork);

        assertEquals(ChainSynchronizer.Result.PEER_INVALID, new HeaderSynchronizer(ours).syncFrom(peer));

        assertEquals(0, peer.blockFetches, "no body may be requested for a branch of no headers");
        assertEquals(height, ours.height());
        assertEquals(tip, ours.tipHash());
    }

    private static ChainEngine chainOfSix() {
        ChainEngine engine = newEngine();
        mine(engine, PublicAddress.random(), new AtomicLong(0), 5);
        return engine;
    }

    /**
     * REORG-23 — more work claimed than ours, fork at our tip: the slices validated an empty branch as
     * "valid, work 0", so the round read {@code EXTENDED} at an unchanged height and counted as progress.
     */
    @Test
    void anEmptyHeaderWindowFromAPeerClaimingMoreWorkIsNotProgress() {
        ChainEngine ours = chainOfSix();
        assertEmptyWindowIsRefused(ours, ours.height(), ours.totalWork().add(BigInteger.TEN));
    }

    /** REORG-23 — exactly our work claimed: the tie-break then read the last header of an empty branch and threw. */
    @Test
    void anEmptyHeaderWindowFromAPeerClaimingOurExactWorkIsRefusedNotThrown() {
        ChainEngine ours = chainOfSix();
        assertEmptyWindowIsRefused(ours, ours.height(), ours.totalWork());
    }

    /** REORG-23 — fork claimed below our tip: refused too, and nothing is popped. */
    @Test
    void anEmptyHeaderWindowAboveAForkBelowOurTipIsRefused() {
        ChainEngine ours = chainOfSix();
        assertEmptyWindowIsRefused(ours, ours.height() - 2, ours.totalWork().add(BigInteger.TEN));
    }

    @Test
    void skipsPeerThatHasPrunedTheNeededBodies() {
        ChainEngine peer = newEngine();
        mine(peer, PublicAddress.random(), new AtomicLong(0), 11); // peer height 12

        EnginePeer pruned = new EnginePeer(peer);
        pruned.prunedBelow = 6; // bodies below 6 discarded

        ChainEngine local = newEngine(); // fresh: needs bodies from height 2 up
        ChainSynchronizer.Result r = new HeaderSynchronizer(local).syncFrom(pruned);

        assertEquals(ChainSynchronizer.Result.PEER_PRUNED, r);
        assertEquals(1, local.height(), "nothing applied");
        assertEquals(0, pruned.blockFetches, "did not even attempt to download pruned bodies");
    }

    @Test
    void syncsFromPrunedPeerWhenTheNeededRangeIsRetained() {
        ChainEngine peer = newEngine();
        AtomicLong peerClock = new AtomicLong(0);
        PublicAddress peerMiner = PublicAddress.random();
        mine(peer, peerMiner, peerClock, 10); // peer height 11

        // Local catches up fully while the peer is still an archive.
        ChainEngine local = newEngine();
        assertEquals(ChainSynchronizer.Result.EXTENDED, new HeaderSynchronizer(local).syncFrom(new EnginePeer(peer)));
        assertEquals(11, local.height());

        // The peer advances (same clock) and then prunes below 6; local only needs the tail (12..13).
        mine(peer, peerMiner, peerClock, 2);
        EnginePeer prunedPeer = new EnginePeer(peer);
        prunedPeer.prunedBelow = 6;

        ChainSynchronizer.Result r = new HeaderSynchronizer(local).syncFrom(prunedPeer);
        assertEquals(ChainSynchronizer.Result.EXTENDED, r);
        assertEquals(13, local.height());
        assertTrue(local.tipHash().equals(peer.tipHash()));
    }

    @Test
    void localSaturationDuringHeaderProbeIsNotPeerInvalid() {
        // Same rule as ChainSynchronizerTest.localSaturationDuringSyncIsNotPeerInvalid, on the
        // headers-first path: a LocalSaturationException out of the /headers probe is LOCAL
        // backpressure (our bounded body-read pool full), not a peer fault — DEFERRED, retried
        // next round, never the ban-score-earning PEER_INVALID (nor NO_CHANGE, which says the peer
        // answered).
        ChainEngine peer = newEngine();
        mine(peer, PublicAddress.random(), new AtomicLong(0), 5);
        EnginePeer saturated = new EnginePeer(peer) {
            @Override public List<BlockHeader> headers(long start, long end) {
                throw new LocalSaturationException("local body-read pool saturated", null);
            }
        };

        ChainEngine local = newEngine();
        ChainSynchronizer.Result r = new HeaderSynchronizer(local).syncFrom(saturated);

        assertEquals(ChainSynchronizer.Result.DEFERRED, r,
            "local transport backpressure must not be read as a peer fault (PEER_INVALID)");
        assertEquals(1, local.height(), "genesis only: nothing was applied");
    }

    @Test
    void fallsBackToBlockSyncForPeerWithoutHeaders() {
        ChainEngine peer = newEngine();
        mine(peer, PublicAddress.random(), new AtomicLong(0), 4);

        // A peer predating /headers: headers() answers null, so the synchroniser must fall back.
        EnginePeer legacy = new EnginePeer(peer) {
            @Override public List<BlockHeader> headers(long start, long end) {
                return null;
            }
        };

        ChainEngine local = newEngine();
        ChainSynchronizer.Result r = new HeaderSynchronizer(local).syncFrom(legacy);

        assertEquals(ChainSynchronizer.Result.EXTENDED, r);
        assertEquals(5, local.height());
        assertTrue(local.tipHash().equals(peer.tipHash()));
        assertTrue(legacy.blockFetches > 0, "fallback path downloads full blocks");
    }

    // ---- metastable-split regression (testnet campaign S7) ----
    //
    // Two branches of EXACTLY equal own work above the fork (same heights, constant difficulty). The
    // reorg gate used to treat the tie as a loss for the peer, so a healed partition stayed split for
    // as long as the miners kept heights equal (measured: 6+ minutes). The digest of the tip decides,
    // whatever uncles either branch cites.

    /** Local and peer fork at height 2 (different miners), then both mine blocks up to height 4:
     *  h2, h3, and an h4 that either carries one of their own orphans as an uncle
     *  ({@code localGetsAnUncleToo}) or is plain. The peer ALWAYS cites one uncle. */
    private static ChainEngine[] equalWorkFork(boolean localGetsAnUncleToo) {
        AtomicLong clock = new AtomicLong(1000);
        PublicAddress minerA = PublicAddress.random();
        PublicAddress minerB = PublicAddress.random();

        ChainEngine local = newEngine();
        mine(local, minerA, clock, 2); // h2, h3
        if (localGetsAnUncleToo) {
            BlockImpl orphan = mineOrphan(local, minerA, clock);
            mineNephew(local, orphan, clock); // h4 cites the uncle
        } else {
            mine(local, minerA, clock, 1); // h4, plain
        }

        ChainEngine peer = newEngine();
        mine(peer, minerB, clock, 2); // h2, h3
        BlockImpl peerOrphan = mineOrphan(peer, minerB, clock);
        mineNephew(peer, peerOrphan, clock); // h4 cites the uncle

        return new ChainEngine[] {local, peer};
    }

    @Test
    void equalWorkIsDecidedByTheDigestEvenAgainstTheBranchThatCitesAnUncle() {
        // S7: equal heights, equal own work, and only the peer's branch cites an uncle. While uncle
        // work broke the tie the peer always won; now the uncle is paid and decides nothing. Search
        // for a pair where the plain branch has the smaller digest, so the two rules disagree.
        ChainEngine local;
        ChainEngine peer;
        do {
            ChainEngine[] engines = equalWorkFork(false);
            local = engines[0];
            peer = engines[1];
        } while (digest(local).compareTo(digest(peer)) > 0);
        assertEquals(peer.height(), local.height());
        SHA256Hash plain = local.tipHash();

        assertEquals(ChainSynchronizer.Result.NO_CHANGE, new HeaderSynchronizer(local).syncFrom(new EnginePeer(peer)),
            "the uncle does not move the branch with the smaller digest");
        assertEquals(ChainSynchronizer.Result.REORGED, new HeaderSynchronizer(peer).syncFrom(new EnginePeer(local)),
            "and the branch that cites it leaves");
        assertEquals(plain, local.tipHash());
        assertEquals(plain, peer.tipHash());
    }

    private static BigInteger digest(ChainEngine engine) {
        BlockHeader tip = engine.tipHeader();
        return new BigInteger(1, tip.powDigest(engine.params().powAlgorithm(), engine.params().powCostsAt(tip.id())).raw());
    }

    @Test
    void equalWorkResolvesDeterministically() {
        // Anti-thrash + convergence (testnet campaign S5/S7 replay): two equal-rate camps hold
        // EXACTLY equal work, each with one uncle. The deterministic tiebreak (smaller PoW digest wins)
        // must converge both sides in one round — each side reaches the same verdict — and a
        // re-sync afterwards must be a quiet NO_CHANGE (no pop/restore oscillation).
        ChainEngine[] engines = equalWorkFork(true);
        ChainEngine a = engines[0], b = engines[1];
        assertEquals(b.totalWork(), a.totalWork(), "the S7 shape: equal work");

        EnginePeer bView = new EnginePeer(b);
        ChainSynchronizer.Result r = new HeaderSynchronizer(a).syncFrom(bView);
        EnginePeer aView = new EnginePeer(a);
        ChainSynchronizer.Result r2 = new HeaderSynchronizer(b).syncFrom(aView);

        // Whichever branch won, both nodes now agree on one tip (the deterministic verdict is
        // the same on both sides), and exactly one side did the reorg work.
        assertEquals(a.tipHash(), b.tipHash(),
            "the deterministic tiebreak converges both camps on the same branch");
        int reorgs = (r == ChainSynchronizer.Result.REORGED ? 1 : 0)
            + (r2 == ChainSynchronizer.Result.REORGED ? 1 : 0);
        assertEquals(1, reorgs, "exactly the losing camp reorgs (the winning camp keeps its branch)");

        // Anti-thrash: once converged, another round from both sides must do nothing and must
        // not download a single body.
        ChainSynchronizer.Result after1 = new HeaderSynchronizer(a).syncFrom(new EnginePeer(b));
        ChainSynchronizer.Result after2 = new HeaderSynchronizer(b).syncFrom(new EnginePeer(a));
        assertEquals(ChainSynchronizer.Result.NO_CHANGE, after1);
        assertEquals(ChainSynchronizer.Result.NO_CHANGE, after2);
        assertEquals(a.tipHash(), b.tipHash(), "converged state is stable");
    }

    @Test
    void theTiebreakAlsoConvergesViaTheLegacyBlockFallback() {
        // The ChainSynchronizer fallback (legacy peers without /headers) applies the same
        // deterministic tiebreak: through the fallback path, the equal-work camps
        // must also converge on one tip instead of staying split.
        ChainEngine[] engines = equalWorkFork(true);
        ChainEngine a = engines[0], b = engines[1];
        assertEquals(a.totalWork(), b.totalWork());

        EnginePeer legacyB = new EnginePeer(b) {
            @Override public List<BlockHeader> headers(long start, long end) {
                return null;
            }
        };
        new HeaderSynchronizer(a).syncFrom(legacyB);
        EnginePeer legacyA = new EnginePeer(a) {
            @Override public List<BlockHeader> headers(long start, long end) {
                return null;
            }
        };
        new HeaderSynchronizer(b).syncFrom(legacyA);

        assertEquals(a.tipHash(), b.tipHash(),
            "the legacy full-block path converges on the same deterministic branch");
    }

    @Test
    void aPeerThatGoesUnavailableMidBodyLeavesTheLocalBranchIntact() {
        // Review follow-up to the reorg-window 503. The body download runs INSIDE the reorg
        // window: the chain is already popped to the fork and the local branch is held only in
        // the synchronizer's frame. applyBodies re-throws a transport failure (rather than
        // returning false) so it is never read as PEER_INVALID — but that re-throw skipped the
        // restore on its way out, leaving the node truncated at the fork with a PARTIAL peer
        // branch that never faced the final vote, and its own blocks — including any it mined
        // that no peer holds — silently gone. The failure must propagate AND the chain must be
        // exactly what it was.
        //
        // Not a corner case since the 503 gate: a peer entering its own reorg mid-stream is the
        // expected way for this to fire, and equal-work tips now reorg by construction.
        ChainEngine local = newEngine();
        AtomicLong clock = new AtomicLong(1000);
        PublicAddress minerA = PublicAddress.random();
        mine(local, minerA, clock, 2); // fork at h1, local branch = h2..h3

        ChainEngine peerEngine = newEngine();
        mine(peerEngine, PublicAddress.random(), clock, 4); // strictly heavier: h2..h5

        long heightBefore = local.height();
        SHA256Hash tipBefore = local.tipHash();
        BigInteger workBefore = local.totalWork();

        // Answers the header gate in full, then dies on the first BODY fetch — the exact shape of
        // a peer that opens its own reorg window between our header phase and our body phase.
        EnginePeer dyingMidBody = new EnginePeer(peerEngine) {
            @Override public List<Block> blocks(long start, long end) {
                throw new rhizome.core.blockchain.PeerUnavailableException("503 mid-body", null);
            }
        };

        org.junit.jupiter.api.Assertions.assertThrows(
            rhizome.core.blockchain.PeerUnavailableException.class,
            () -> new HeaderSynchronizer(local).syncFrom(dyingMidBody),
            "a transport failure must stay a transport failure: retried, never PEER_INVALID");

        assertEquals(heightBefore, local.height(), "the local branch must be restored, not dropped");
        assertEquals(tipBefore, local.tipHash(), "…to the exact tip it had before the attempt");
        assertEquals(workBefore, local.totalWork(), "…with its work intact");
        org.junit.jupiter.api.Assertions.assertFalse(local.isReorgInProgress(),
            "the reorg window must be closed, so the chain accepts new tips again");
    }

    /** A copy of {@code b} with a nonce that fails PoW (same hash: the nonce is not in it). */
    private static Block withBadNonce(Block b) {
        var src = (BlockImpl) b;
        var copy = (BlockImpl) BlockImpl.builder().id(src.id()).timestamp(src.timestamp())
            .difficulty(src.difficulty()).lastBlockHash(src.lastBlockHash()).merkleRoot(src.merkleRoot())
            .stateRoot(src.stateRoot()).vote(src.vote()).supply(src.supply())
            .uncles(src.uncles()).build();
        src.transactions().forEach(copy::addTransaction);
        byte[] raw = src.nonce().toBytes();
        do {
            raw[0]++;
            copy.nonce(SHA256Hash.of(raw));
        } while (copy.verifyNonce(PARAMS.powAlgorithm()));
        return copy;
    }

    /**
     * REORG-13 — a peer serves bodies whose hash matches the PoW-validated headers but whose
     * nonce is forged: addValidatedBody skips PoW, so the body must be bound to the header's
     * nonce here or the forged nonce is persisted as the canonical block's.
     */
    @Test
    void aBodyWithAForgedNonceUnderAValidatedHeaderIsRefused() {
        ChainEngine peerEngine = newEngine();
        mine(peerEngine, PublicAddress.random(), new AtomicLong(0), 3);
        ChainEngine local = newEngine();
        EnginePeer forger = new EnginePeer(peerEngine) {
            @Override public List<Block> blocks(long start, long end) {
                List<Block> out = new ArrayList<>();
                for (Block b : super.blocks(start, end)) out.add(withBadNonce(b));
                return out;
            }
        };
        assertEquals(ChainSynchronizer.Result.PEER_INVALID, new HeaderSynchronizer(local).syncFrom(forger));
        assertEquals(1, local.height(), "no forged-nonce body was applied");
    }

    /**
     * REORG-14 — gossip (or the local producer) adding the very height the sync is fetching makes
     * the body apply fail INVALID_BLOCK_ID; that is a race with ourselves, not peer misbehaviour,
     * so it must not read as PEER_INVALID (which strikes an honest peer toward a ban).
     */
    @Test
    void aBodyApplyThatLostARaceToGossipIsNoChangeNotAPeerFault() {
        ChainEngine peerEngine = newEngine();
        mine(peerEngine, PublicAddress.random(), new AtomicLong(0), 3);
        ChainEngine local = newEngine();
        EnginePeer racing = new EnginePeer(peerEngine) {
            @Override public List<Block> blocks(long start, long end) {
                if (local.height() == 1) {
                    assertEquals(ExecutionStatus.SUCCESS, local.addBlock(e.blockAt(2))); // gossip wins
                }
                return super.blocks(start, end);
            }
        };
        assertEquals(ChainSynchronizer.Result.NO_CHANGE, new HeaderSynchronizer(local).syncFrom(racing));
    }

    @Test
    void aMalformedBodyWindowIsThePeersFaultAndNeverEscapesTheSyncPass() {
        // The headers-first and full-block paths classify a failed body fetch DIFFERENTLY, and
        // that disagreement is deliberate: the full-block path propagates every RuntimeException
        // to its caller, this one propagates only the two typed transport signals and treats
        // anything else as a bad peer. Only the two typed cases were pinned, so the divergence
        // itself was untested — swapping this path onto the other policy broke no test.
        ChainEngine peerEngine = newEngine();
        mine(peerEngine, PublicAddress.random(), new AtomicLong(0), 5);
        ChainEngine local = newEngine();

        EnginePeer garbageBodies = new EnginePeer(peerEngine) {
            @Override public List<Block> blocks(long start, long end) {
                throw new IllegalStateException("undecodable body window");
            }
        };

        assertEquals(ChainSynchronizer.Result.PEER_INVALID,
            new HeaderSynchronizer(local).syncFrom(garbageBodies),
            "a malformed body window is a verdict about the peer, not an exception for the round");
        assertEquals(1, local.height(), "nothing was applied from the failed window");
    }

    @Test
    void localBackpressureMidBodyIsNotAPeerFaultOnTheHeadersPath() {
        // The other side of the same policy: LocalSaturation is OUR bound, so it must reach
        // syncFrom unwrapped (the pipeline hands it back as an ExecutionException cause) and map
        // to DEFERRED — never a ban for a peer that did nothing wrong.
        ChainEngine peerEngine = newEngine();
        mine(peerEngine, PublicAddress.random(), new AtomicLong(0), 5);
        ChainEngine local = newEngine();

        EnginePeer saturated = new EnginePeer(peerEngine) {
            @Override public List<Block> blocks(long start, long end) {
                throw new LocalSaturationException("local exchange cap", null);
            }
        };

        assertEquals(ChainSynchronizer.Result.DEFERRED,
            new HeaderSynchronizer(local).syncFrom(saturated));
        assertEquals(1, local.height());
    }

    @Test
    void peerServingAForgedEmissionHeaderIsRejectedBeforeAnyBodyFetch() {
        // US3/SC-004: a peer whose header branch commits a wrong supply delta must be caught by
        // the stateless header gate -- PEER_INVALID -- without ever fetching a block body. The
        // forged header keeps everything else self-consistent (same id/timestamp/difficulty/
        // lastBlockHash, freshly re-mined PoW) so the ONLY thing wrong with it is the committed
        // supply -- an unrelated check (broken chain, bad PoW) must not be what catches it.
        ChainEngine peer = newEngine();
        mine(peer, PublicAddress.random(), new AtomicLong(0), 5); // peer height 6

        BlockHeader realTip = peer.headerAt(peer.height());
        BlockHeader realParent = peer.headerAt(peer.height() - 1);
        long forgedSupply = Math.addExact(realTip.supply(), 1); // over-committed by one base unit

        var forgedTip = (BlockImpl) BlockImpl.builder().id((int) realTip.id())
            .timestamp(realTip.timestamp()).difficulty(realTip.difficulty())
            .lastBlockHash(realParent.hash()).merkleRoot(realTip.merkleRoot())
            .supply(forgedSupply).build();
        forgedTip.nonce(Miner.mineNonce(forgedTip.hash(), forgedTip.difficulty(), PARAMS.powAlgorithm()));
        BlockHeader forgedHeader = BlockHeader.of(forgedTip);

        EnginePeer forger = new EnginePeer(peer) {
            @Override public List<BlockHeader> headers(long start, long end) {
                List<BlockHeader> out = new ArrayList<>(super.headers(start, end));
                for (int i = 0; i < out.size(); i++) {
                    if (out.get(i).id() == forgedHeader.id()) {
                        out.set(i, forgedHeader); // only the tip header is forged
                    }
                }
                return out;
            }
        };

        ChainEngine local = newEngine();
        ChainSynchronizer.Result r = new HeaderSynchronizer(local).syncFrom(forger);

        assertEquals(ChainSynchronizer.Result.PEER_INVALID, r,
            "a forged emission delta must be scored exactly like any other structural header fault");
        assertEquals(1, local.height(), "nothing was applied");
        assertEquals(0, forger.blockFetches,
            "the header gate must reject before a single body is downloaded");
    }

    // ---- ranking sync sources by validated work (review finding H2, step 1) ----

    private static final int SHALLOW_DEPTH = 10;
    /** The time a ranking is given when time is no object. */
    private static final java.util.function.BooleanSupplier FOREVER = () -> true;
    private static final NetworkParameters SHALLOW = PARAMS.toBuilder().maxReorgDepth(SHALLOW_DEPTH).build();

    private static ChainEngine newShallowEngine() {
        return ChainEngine.boot(SHALLOW, TestNodeStores.inMemory(), new LedgerSnapshot("t", 0, SHALLOW.chainId()))
            .clock(() -> 100_000_000_000L)
            .build();
    }

    @Test
    void provenWorkRanksAHeavierChainAboveALighterOneWhateverItClaims() {
        ChainEngine honest = newEngine();
        mine(honest, PublicAddress.random(), new AtomicLong(0), 30);
        ChainEngine light = newEngine();
        mine(light, PublicAddress.random(), new AtomicLong(0), 5);
        EnginePeer liar = new EnginePeer(light) {
            @Override public BigInteger totalWork() { return e.totalWork().add(BigInteger.TWO.pow(200)); }
        };

        ChainEngine local = newEngine();
        HeaderSynchronizer sync = new HeaderSynchronizer(local);
        EnginePeer honestPeer = new EnginePeer(honest);

        assertTrue(sync.provenBaseWork(honestPeer, FOREVER).compareTo(sync.provenBaseWork(liar, FOREVER)) > 0,
            "the claim is free, the proof is not: the honest chain must outrank the liar");
        assertEquals(local.totalWork(), sync.provenBaseWork(new EnginePeer(local), FOREVER),
            "a peer on our own chain proves exactly our work");
        assertEquals(1, local.height(), "probing is read-only");
        assertEquals(0, honestPeer.blockFetches + liar.blockFetches, "probing never fetches a body");
    }

    /**
     * The proof of a seed's work counts the chain below the common ancestor, not our own branch above
     * it. A node that has a branch of its own then reads, for a seed that forks below that branch,
     * exactly the work of the seed's chain, and ranks it under a seed on our own chain when its branch
     * is the shorter. Every other test of the ranking starts from a fresh node, whose branch above
     * any ancestor is empty, so they cannot tell a subtraction of that branch from an addition.
     */
    @Test
    void theProvenWorkOfASeedThatForksBelowOurOwnBranchIsTheWorkOfItsChain() {
        ChainEngine shared = newEngine();
        AtomicLong clock = new AtomicLong(0);
        mine(shared, PublicAddress.random(), clock, 6);
        ChainEngine local = prefixOf(shared, shared.height(), new InMemoryChainStore());
        ChainEngine fork = prefixOf(shared, shared.height(), new InMemoryChainStore());
        mine(local, PublicAddress.random(), new AtomicLong(clock.get()), 4); // our own branch
        mine(fork, PublicAddress.random(), new AtomicLong(clock.get() + 1), 3); // the seed's, shorter
        HeaderSynchronizer sync = new HeaderSynchronizer(local);

        BigInteger forkProven = sync.provenBaseWork(new EnginePeer(fork), FOREVER);
        assertEquals(fork.totalWork(), forkProven, "the seed proves what its own chain carries");
        assertTrue(sync.provenBaseWork(new EnginePeer(local), FOREVER).compareTo(forkProven) > 0,
            "a seed on our own, longer chain ranks first");
    }

    @Test
    void aPeerThatProvesNothingUsableRanksAtZero() {
        ChainEngine peer = newEngine();
        mine(peer, PublicAddress.random(), new AtomicLong(0), 5);
        ChainEngine local = newEngine();
        HeaderSynchronizer sync = new HeaderSynchronizer(local);

        EnginePeer legacy = new EnginePeer(peer) {
            @Override public List<BlockHeader> headers(long start, long end) { return null; }
        };
        EnginePeer silent = new EnginePeer(peer) {
            @Override public List<BlockHeader> headers(long start, long end) {
                throw new PeerUnavailableException("503", null);
            }
        };
        EnginePeer garbled = new EnginePeer(peer) {
            @Override public List<BlockHeader> headers(long start, long end) {
                List<BlockHeader> out = new ArrayList<>(super.headers(start, end));
                if (out.size() > 1) {
                    out.remove(1); // a hole in the window: continuity broken
                }
                return out;
            }
        };

        assertEquals(BigInteger.ZERO, sync.provenBaseWork(legacy, FOREVER), "no /headers: nothing proven");
        assertEquals(BigInteger.ZERO, sync.provenBaseWork(silent, FOREVER), "unreachable: nothing proven");
        assertEquals(BigInteger.ZERO, sync.provenBaseWork(garbled, FOREVER), "an invalid window proves nothing");
    }

    @Test
    void aHostileChainLongerThanTwoFinalityWindowsStillRanksBelowALongerHonestOne() {
        // REORG-19, the boundary the first cut left open: a window capped at two finality windows
        // cannot tell a junk chain of 2 x maxReorgDepth + 1 blocks from the honest one, ties it and
        // keeps its place at the head of the order. The proof must read past it.
        ChainEngine honest = newShallowEngine();
        mine(honest, PublicAddress.random(), new AtomicLong(0), 8 * SHALLOW_DEPTH);
        ChainEngine junk = newShallowEngine();
        mine(junk, PublicAddress.random(), new AtomicLong(0), 2 * SHALLOW_DEPTH + 1);
        HeaderSynchronizer sync = new HeaderSynchronizer(newShallowEngine());

        assertTrue(sync.provenBaseWork(new EnginePeer(honest), FOREVER)
                .compareTo(sync.provenBaseWork(new EnginePeer(junk), FOREVER)) > 0,
            "a junk chain past two finality windows must still prove less than the honest one");
    }

    @Test
    void provenWorkStopsAtTheChunkWhereTheTimeRanOutAndTheFirstChunkIsAlwaysRead() {
        // The time budget bounds the ranking, and the bound is stated on both sides: a junk chain
        // exactly as long as the proven prefix ties the honest one (what the attacker must mine,
        // and no less), one block shorter than the prefix does not, and a budget that is already
        // spent still reads the first chunk (2 x maxReorgDepth headers) and no more.
        ChainEngine honest = newShallowEngine();
        mine(honest, PublicAddress.random(), new AtomicLong(0), 8 * SHALLOW_DEPTH);
        ChainEngine junkAsLong = newShallowEngine();
        mine(junkAsLong, PublicAddress.random(), new AtomicLong(0), 2 * SHALLOW_DEPTH);
        ChainEngine junkShorter = newShallowEngine();
        mine(junkShorter, PublicAddress.random(), new AtomicLong(0), 2 * SHALLOW_DEPTH - 1);
        HeaderSynchronizer sync = new HeaderSynchronizer(newShallowEngine());
        java.util.function.BooleanSupplier spent = () -> false;

        BigInteger onlyTheFirstChunk = sync.provenBaseWork(new EnginePeer(honest), spent);
        BigInteger oneChunkThenSpent = sync.provenBaseWork(new EnginePeer(honest), new java.util.function.BooleanSupplier() {
            int calls;
            @Override public boolean getAsBoolean() { return calls++ == 0; }
        });
        BigInteger everyChunk = sync.provenBaseWork(new EnginePeer(honest), FOREVER);

        assertEquals(onlyTheFirstChunk, sync.provenBaseWork(new EnginePeer(honest) {
            @Override public long height() { return 1 + 2L * SHALLOW_DEPTH; }
        }, FOREVER), "a spent budget must still read the first chunk, and no more");
        assertTrue(oneChunkThenSpent.compareTo(onlyTheFirstChunk) > 0, "time left must buy a further chunk");
        assertTrue(everyChunk.compareTo(oneChunkThenSpent) > 0, "and so on to the end of the window");
        assertEquals(onlyTheFirstChunk, sync.provenBaseWork(new EnginePeer(junkAsLong), spent),
            "a junk chain as long as the proven prefix ties");
        assertTrue(onlyTheFirstChunk.compareTo(sync.provenBaseWork(new EnginePeer(junkShorter), spent)) > 0,
            "a junk chain shorter than the proven prefix loses");
    }

    @Test
    void aTransportFailureAfterTheFirstChunkKeepsTheWorkAlreadyProven() {
        // A transient 503 (or our own saturated pool) on chunk 2 or later stops the proof where it
        // stands: what was validated stays counted, the figure being a lower bound. Discarding it
        // ranked an honest seed that blipped below a hostile one with a short junk chain.
        ChainEngine honest = newShallowEngine();
        mine(honest, PublicAddress.random(), new AtomicLong(0), 8 * SHALLOW_DEPTH);
        ChainEngine junk = newShallowEngine();
        mine(junk, PublicAddress.random(), new AtomicLong(0), SHALLOW_DEPTH);
        HeaderSynchronizer sync = new HeaderSynchronizer(newShallowEngine());
        BigInteger onlyTheFirstChunk = sync.provenBaseWork(new EnginePeer(honest), () -> false);
        // The locator probes single headers; every range fetch is a chunk, the first of which ends here.
        long firstChunkEnd = 1 + 2L * SHALLOW_DEPTH;

        for (RuntimeException failure : List.of(new PeerUnavailableException("503", null),
                new LocalSaturationException("local body-read pool saturated", null))) {
            EnginePeer blipping = new EnginePeer(honest) {
                @Override public List<BlockHeader> headers(long start, long end) {
                    if (end > start && start > firstChunkEnd) {
                        throw failure;
                    }
                    return super.headers(start, end);
                }
            };

            BigInteger proven = sync.provenBaseWork(blipping, FOREVER);

            assertEquals(onlyTheFirstChunk, proven, failure.getClass().getSimpleName()
                + " after the first chunk must keep the chunk that was proven");
            assertTrue(proven.compareTo(sync.provenBaseWork(new EnginePeer(junk), FOREVER)) > 0,
                "a seed that blipped must still outrank a short junk chain");
        }
    }

    @Test
    void aWindowNarrowerThanThePeersChainAdvancesOnlyThatManyHeightsPerRound() {
        ChainEngine peer = newEngine();
        mine(peer, PublicAddress.random(), new AtomicLong(0), 30);
        ChainEngine local = newEngine();
        HeaderSynchronizer sync = new HeaderSynchronizer(local, 7);

        assertEquals(ChainSynchronizer.Result.EXTENDED, sync.syncFrom(new EnginePeer(peer)));
        assertEquals(1 + 7, local.height(), "a round must stop at the window");
        assertEquals(ChainSynchronizer.Result.EXTENDED, sync.syncFrom(new EnginePeer(peer)));
        assertEquals(1 + 2 * 7, local.height(), "the next round continues from there");
    }

    @Test
    void aFreshNodeThatFollowsTheHeaviestProvenSourceFirstStillReachesTheHonestChain() {
        // The probe of review finding H2 at the engine, converted: the junk chain is
        // maxReorgDepth + 1 blocks, the honest chain heavier. Followed junk-first, the honest chain
        // forks past the finality window and is refused for good; ranked by proven work it is
        // followed first, and the junk chain is then a loser.
        ChainEngine honest = newShallowEngine();
        mine(honest, PublicAddress.random(), new AtomicLong(0), 4 * SHALLOW_DEPTH);
        ChainEngine junk = newShallowEngine();
        mine(junk, PublicAddress.random(), new AtomicLong(0), SHALLOW_DEPTH + 1);
        EnginePeer honestPeer = new EnginePeer(honest);
        EnginePeer junkPeer = new EnginePeer(junk) {
            @Override public BigInteger totalWork() { return e.totalWork().add(BigInteger.TWO.pow(200)); }
        };

        ChainEngine victim = newShallowEngine();
        HeaderSynchronizer sync = new HeaderSynchronizer(victim);
        List<EnginePeer> sources = new ArrayList<>(List.of(junkPeer, honestPeer));
        sources.sort(java.util.Comparator.comparing((EnginePeer peer) -> sync.provenBaseWork(peer, FOREVER)).reversed());

        assertEquals(List.of(honestPeer, junkPeer), sources);
        for (EnginePeer source : sources) {
            sync.syncFrom(source);
        }

        assertEquals(honest.tipHash(), victim.tipHash(), "the victim must end on the heavier honest chain");
        assertTrue(victim.degradedState() == null, "the victim must not be degraded: " + victim.degradedState());
    }

    // ---- the cost of header sync is charged to the peer that imposes it (REORG-17) ----

    /**
     * REORG-17 — a body window is verified as it arrives, before any block of it is executed and
     * before the next window is requested: a peer that serves one forged body inside a window
     * cannot make the node execute the blocks ahead of it, nor fetch and hold the window after it.
     */
    @Test
    void aBodyWindowThatFailsVerificationAppliesNothingAndTheNextWindowIsNeverFetched() {
        ChainEngine peerEngine = newEngine();
        mine(peerEngine, PublicAddress.random(), new AtomicLong(0), 250); // two body windows
        ChainEngine local = newEngine();
        AtomicInteger windowsServed = new AtomicInteger();
        EnginePeer forger = new EnginePeer(peerEngine) {
            @Override public List<Block> blocks(long start, long end) {
                windowsServed.incrementAndGet();
                List<Block> out = new ArrayList<>();
                for (Block b : super.blocks(start, end)) out.add(b.id() == 152 ? withBadNonce(b) : b);
                return out;
            }
        };

        assertEquals(ChainSynchronizer.Result.PEER_INVALID, new HeaderSynchronizer(local).syncFrom(forger));

        assertEquals(1, local.height(), "no block of a window that fails verification is executed");
        assertEquals(1, windowsServed.get(), "the window after an unproven one is never requested");
    }

    /**
     * A copy of {@code b} that keeps every header field, nonce and the hash they give, and pays its
     * coinbase to someone else: the header hash commits the Merkle root and the transaction count,
     * never the transactions themselves, so the copy matches the header it was cut from.
     */
    private static Block withSwappedCoinbase(Block b) {
        var src = (BlockImpl) b;
        var copy = (BlockImpl) BlockImpl.builder().id(src.id()).timestamp(src.timestamp())
            .difficulty(src.difficulty()).lastBlockHash(src.lastBlockHash()).merkleRoot(src.merkleRoot())
            .stateRoot(src.stateRoot()).vote(src.vote()).supply(src.supply())
            .uncles(src.uncles()).nonce(src.nonce()).build();
        copy.addTransaction(Transaction.of(PublicAddress.random(), new TransactionAmount(PARAMS.miningReward(src.id()))));
        return copy;
    }

    /**
     * REORG-17 — the cheapest forgery under a proven header is a swapped transaction list: hash,
     * nonce and every header field intact. The window check binds the Merkle root to the
     * transactions too, so it is caught as the window arrives, not after the node executed the
     * blocks ahead of it and fetched a second window.
     */
    @Test
    void aBodyWindowWithSwappedTransactionsUnderAProvenHeaderIsRefusedBeforeAnythingRuns() {
        ChainEngine peerEngine = newEngine();
        mine(peerEngine, PublicAddress.random(), new AtomicLong(0), 250); // two body windows
        ChainEngine local = newEngine();
        AtomicInteger windowsServed = new AtomicInteger();
        EnginePeer forger = new EnginePeer(peerEngine) {
            @Override public List<Block> blocks(long start, long end) {
                windowsServed.incrementAndGet();
                List<Block> out = new ArrayList<>();
                for (Block b : super.blocks(start, end)) out.add(b.id() == 152 ? withSwappedCoinbase(b) : b);
                return out;
            }
        };

        assertEquals(ChainSynchronizer.Result.PEER_INVALID, new HeaderSynchronizer(local).syncFrom(forger));

        assertEquals(1, local.height(), "no block ahead of the forgery is executed");
        assertEquals(1, windowsServed.get(), "the window after a forged one is never requested");
    }

    /**
     * REORG-17 — a peer whose headers prove the work and whose body window then comes back empty
     * has promised blocks it does not deliver: a failed exchange, not a silent extension. An honest
     * peer whose chain shrank since its headers were read serves the same window, so the failure is
     * a transport fault (the failure count), not PEER_INVALID (a strike).
     */
    @Test
    void anEmptyBodyWindowIsAFailureNotASilentShortSuccess() {
        ChainEngine peerEngine = newEngine();
        mine(peerEngine, PublicAddress.random(), new AtomicLong(0), 5);
        ChainEngine local = newEngine();
        EnginePeer withholding = new EnginePeer(peerEngine) {
            @Override public List<Block> blocks(long start, long end) {
                return List.of();
            }
        };

        assertThrows(PeerUnavailableException.class, () -> new HeaderSynchronizer(local).syncFrom(withholding));
        assertEquals(1, local.height());
    }

    /**
     * REORG-17 — the same on the reorg path, where it costs a pop: a window one block short of the
     * headers' promise fails the exchange and the local branch comes back exactly, instead of the
     * node adopting a truncated branch it never saw complete.
     */
    @Test
    void aTruncatedBodyWindowFailsAReorgAndTheLocalBranchIsRestored() {
        ChainEngine local = newEngine();
        mine(local, PublicAddress.random(), new AtomicLong(0), 3);
        ChainEngine peerEngine = newEngine();
        mine(peerEngine, PublicAddress.random(), new AtomicLong(0), 6); // heavier, forks at genesis
        SHA256Hash tipBefore = local.tipHash();
        long heightBefore = local.height();
        EnginePeer truncating = new EnginePeer(peerEngine) {
            @Override public List<Block> blocks(long start, long end) {
                List<Block> window = super.blocks(start, end);
                return window.subList(0, window.size() - 1);
            }
        };

        assertThrows(PeerUnavailableException.class, () -> new HeaderSynchronizer(local).syncFrom(truncating));

        assertEquals(heightBefore, local.height());
        assertEquals(tipBefore, local.tipHash(), "the local branch is restored exactly");
        assertFalse(local.isReorgInProgress());
    }

    /**
     * REORG-17 — INVALID_BLOCK_ID is a race with ourselves only when our height moved under the
     * apply (gossip or the producer got there first; see the REORG-14 test above). A block missing
     * from the window, with our height exactly where the sync left it, is the peer's fault: the short
     * window fails the exchange before anything is applied, as a transport fault, never as our race.
     */
    @Test
    void aBlockMissingFromAWindowIsThePeersFaultWhenOurHeightDidNotMove() {
        ChainEngine peerEngine = newEngine();
        mine(peerEngine, PublicAddress.random(), new AtomicLong(0), 5);
        ChainEngine local = newEngine();
        EnginePeer skipping = new EnginePeer(peerEngine) {
            @Override public List<Block> blocks(long start, long end) {
                return super.blocks(start + 1, end); // the first block of the window is left out
            }
        };

        assertThrows(PeerUnavailableException.class, () -> new HeaderSynchronizer(local).syncFrom(skipping));
        assertEquals(1, local.height());
    }

    /** {@code store} behind a proxy that counts every {@code headerAt} read into {@code reads}. */
    private static ChainStore countingHeaderReads(ChainStore store, AtomicInteger reads) {
        return (ChainStore) java.lang.reflect.Proxy.newProxyInstance(
            ChainStore.class.getClassLoader(), new Class<?>[] {ChainStore.class},
            (proxy, method, args) -> {
                if (method.getName().equals("headerAt")) {
                    reads.incrementAndGet();
                }
                try {
                    return method.invoke(store, args);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    throw e.getCause();
                }
            });
    }

    private static ChainEngine newShallowEngine(ChainStore store) {
        return ChainEngine.boot(SHALLOW, TestNodeStores.mixing(new InMemoryLedger(), store),
                new LedgerSnapshot("t", 0, SHALLOW.chainId()))
            .clock(() -> 100_000_000_000L)
            .build();
    }

    /**
     * REORG-17 — the deep-fork assessment's limiter is charged BEFORE the walk of the node's own
     * chain above the fork: a peer that claims enough work and a fork at genesis gets one walk per
     * interval, not one per request. The second request inside the interval reads only what the
     * locator reads.
     */
    @Test
    void theDeepForkLimiterIsChargedBeforeTheNodeWalksItsOwnChain() {
        AtomicInteger headerReads = new AtomicInteger();
        ChainEngine victim = newShallowEngine(countingHeaderReads(new InMemoryChainStore(), headerReads));
        mine(victim, PublicAddress.random(), new AtomicLong(0), 40); // 39 above a fork at genesis
        ChainEngine light = newShallowEngine(new InMemoryChainStore());
        mine(light, PublicAddress.random(), new AtomicLong(0), 10);
        EnginePeer claimsEnormousWork = new EnginePeer(light) {
            @Override public BigInteger totalWork() { return e.totalWork().add(BigInteger.TWO.pow(200)); }
        };
        HeaderSynchronizer sync = new HeaderSynchronizer(victim);

        assertEquals(ChainSynchronizer.Result.REORG_TOO_DEEP, sync.syncFrom(claimsEnormousWork));
        int firstRequest = headerReads.getAndSet(0);
        assertEquals(ChainSynchronizer.Result.REORG_TOO_DEEP, sync.syncFrom(claimsEnormousWork));
        int secondRequest = headerReads.get();

        assertTrue(firstRequest >= 39, "the first request in an interval pays for the walk: " + firstRequest);
        assertTrue(secondRequest < 20,
            "a request inside the interval must not walk the local chain: " + secondRequest + " header reads");
        assertNull(victim.degradedState(), "a lighter branch raises no flag");
    }

    /**
     * REORG-17 — refusal is free on the cheap bound too: a deep-fork peer that cannot even claim
     * more than our work is turned away before the limiter is charged, so it cannot use up the
     * interval a stranded-node assessment needs.
     */
    @Test
    void aPeerThatCannotClaimMoreThanOurWorkDoesNotUseUpTheDeepForkInterval() {
        ChainEngine victim = newShallowEngine(new InMemoryChainStore());
        mine(victim, PublicAddress.random(), new AtomicLong(0), 30);
        ChainEngine light = newShallowEngine(new InMemoryChainStore());
        mine(light, PublicAddress.random(), new AtomicLong(0), 5);
        EnginePeer tooLightToMatter = new EnginePeer(light) {
            @Override public BigInteger totalWork() { return victim.totalWork(); }
        };
        ChainEngine heavy = newShallowEngine(new InMemoryChainStore());
        mine(heavy, PublicAddress.random(), new AtomicLong(0), 80); // far past twice our work
        HeaderSynchronizer sync = new HeaderSynchronizer(victim);

        assertEquals(ChainSynchronizer.Result.REORG_TOO_DEEP, sync.syncFrom(tooLightToMatter));
        assertNull(victim.degradedState());
        assertEquals(ChainSynchronizer.Result.REORG_TOO_DEEP, sync.syncFrom(new EnginePeer(heavy)));

        assertNotNull(victim.degradedState(),
            "the stranded-node assessment still runs in the same interval: the light peer did not spend it");
    }

    /**
     * REORG-17 — the other side of the cheap bound, pinned as the intended trade: the walk that
     * learns the margin needs the limiter first, so a claim even one unit above our work (under
     * the margin, so it earns no flag) uses up the interval, and a heavy peer asking in the same
     * interval waits for the next one.
     */
    @Test
    void aPeerClaimingJustAboveOurWorkUsesUpTheDeepForkIntervalForTheNextAssessment() {
        ChainEngine victim = newShallowEngine(new InMemoryChainStore());
        mine(victim, PublicAddress.random(), new AtomicLong(0), 30);
        ChainEngine light = newShallowEngine(new InMemoryChainStore());
        mine(light, PublicAddress.random(), new AtomicLong(0), 5);
        EnginePeer barelyAbove = new EnginePeer(light) {
            @Override public BigInteger totalWork() { return victim.totalWork().add(BigInteger.ONE); }
        };
        ChainEngine heavy = newShallowEngine(new InMemoryChainStore());
        mine(heavy, PublicAddress.random(), new AtomicLong(0), 80);
        HeaderSynchronizer sync = new HeaderSynchronizer(victim);

        assertEquals(ChainSynchronizer.Result.REORG_TOO_DEEP, sync.syncFrom(barelyAbove));
        assertEquals(ChainSynchronizer.Result.REORG_TOO_DEEP, sync.syncFrom(new EnginePeer(heavy)));

        assertNull(victim.degradedState(), "the heavy peer's assessment waits for the next interval");
    }
}
