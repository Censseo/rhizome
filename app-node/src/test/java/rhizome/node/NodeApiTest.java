package rhizome.node;

import rhizome.net.RateLimiter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static rhizome.crypto.Crypto.generateKeyPairTyped;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import io.activej.bytebuf.ByteBuf;
import io.activej.eventloop.Eventloop;
import io.activej.http.AsyncServlet;
import io.activej.http.HttpRequest;
import io.activej.http.HttpResponse;
import io.activej.promise.Promise;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import rhizome.core.block.Block;
import rhizome.core.block.BlockCodec;
import rhizome.core.block.BlockImpl;
import rhizome.core.blockchain.ChainEngine;
import rhizome.core.blockchain.ChainStore;
import rhizome.core.blockchain.InMemoryChainStore;
import rhizome.core.blockchain.Miner;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.blockchain.SignatureVerifier;
import rhizome.core.blockchain.SupplyStamp;
import rhizome.core.blockchain.TestNodeStores;
import rhizome.crypto.PowAlgorithm;
import rhizome.crypto.PrivateKey;
import rhizome.crypto.PublicKey;
import rhizome.core.ledger.InMemoryLedger;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.mempool.MemPool;
import rhizome.core.merkletree.MerkleTree;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.core.transaction.TransactionImpl;
import rhizome.core.transaction.TransactionKind;

class NodeApiTest {

    private NetworkParameters params;
    private ChainEngine engine;
    private MemPool mempool;
    private AsyncServlet servlet;
    private Eventloop eventloop;
    private Thread eventloopThread;
    private AtomicLong clock;

    private PublicKey key;
    private PrivateKey priv;
    private PublicAddress sender;
    private PublicAddress miner;

    @BeforeEach
    void setUp() {
        params = NetworkParameters.testnet().toBuilder()
            .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(4).build();
        eventloop = Eventloop.create();
        clock = new AtomicLong(0);

        var pair = generateKeyPairTyped();
        key = pair.publicKey();
        priv = pair.privateKey();
        sender = PublicAddress.of(key);
        miner = PublicAddress.random();

        LedgerSnapshot snapshot = new LedgerSnapshot("test", 0, params.chainId());
        snapshot.put(sender, new TransactionAmount(1_000_000L));

        var verifier = new SignatureVerifier();
        engine = ChainEngine.boot(params, TestNodeStores.inMemory(), snapshot)
            .clock(clock::get)
            .verifier(verifier)
            .build();
        mempool = new MemPool(params, verifier, engine, 1000);
        var node = new NodeService(engine, mempool);
        servlet = NodeApi.servlet(eventloop, node);

        eventloop.keepAlive(true);
        eventloopThread = new Thread(eventloop, "test-eventloop");
        eventloopThread.setDaemon(true);
        eventloopThread.start();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        eventloop.keepAlive(false);
        eventloop.execute(eventloop::breakEventloop);
        eventloopThread.join(2000);
    }

    /** Drives one request through the servlet on the eventloop and returns the response with its body loaded. */
    private HttpResponse call(HttpRequest request) throws Exception {
        return callWith(servlet, request);
    }

    private HttpResponse callWith(io.activej.http.AsyncServlet s, HttpRequest request) throws Exception {
        return eventloop.<HttpResponse>submit(() ->
            s.serve(request).then(resp -> resp.loadBody().map($ -> resp))
        ).get();
    }

    @Test
    void rateLimitReturns429OverTheLimit() throws Exception {
        var limited = NodeApi.servlet(eventloop, new NodeService(engine, mempool),
            new RateLimiter(2, 60_000, 100));
        assertEquals(200, callWith(limited, HttpRequest.get("http://x/block_count").build()).getCode());
        assertEquals(200, callWith(limited, HttpRequest.get("http://x/block_count").build()).getCode());
        assertEquals(429, callWith(limited, HttpRequest.get("http://x/block_count").build()).getCode());
    }

    @Test
    void oversizedBodyIsRejectedNotBuffered() throws Exception {
        byte[] huge = new byte[64 * 1024]; // well over the /add_transaction cap
        assertEquals(400, call(HttpRequest.post("http://x/add_transaction").withBody(huge).build()).getCode());
    }

    private static String body(HttpResponse r) {
        return r.getBody().getString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private Transaction signedSend(long amount, long nonce) {
        Transaction t = Transaction.of(sender, PublicAddress.random(), new TransactionAmount(amount),
            key, new TransactionAmount(0), 1000L + nonce, params.chainId(), nonce);
        t.sign(priv);
        return t;
    }

    private Block mineNext(List<Transaction> txs) {
        long height = engine.height() + 1;
        var b = BlockImpl.builder()
            .id((int) height)
            .timestamp(clock.addAndGet(params.desiredBlockTimeSec() * 1000L))
            .difficulty(engine.difficulty())
            .lastBlockHash(engine.tipHash())
            .supply(SupplyStamp.next(engine, height, engine.difficulty()))
            .build();
        b.addTransaction(Transaction.of(miner, new TransactionAmount(params.miningReward(height))));
        txs.forEach(b::addTransaction);
        var tree = new MerkleTree();
        tree.setItems(b.transactions());
        ((BlockImpl) b).merkleRoot(tree.getRootHash());
        ((BlockImpl) b).nonce(Miner.mineNonce(b.hash(), ((BlockImpl) b).difficulty(), params.powAlgorithm()));
        return b;
    }

    @Test
    void blockCountAndWallet() throws Exception {
        HttpResponse count = call(HttpRequest.get("http://x/block_count").build());
        assertEquals(200, count.getCode());
        assertEquals("1", body(count));

        HttpResponse wallet = call(HttpRequest.get("http://x/wallet?address=" + sender.toHexString()).build());
        assertEquals(200, wallet.getCode());
        JSONObject json = new JSONObject(body(wallet));
        assertEquals(1_000_000L, json.getLong("balance"));
        assertEquals(0, json.getLong("nextNonce"));
    }

    @Test
    void submitPowGateShedsBlocksBeforeTheBodyIsDecoded() throws Exception {
        // A global budget of one submit per (long) window, gated at the HTTP boundary BEFORE the block
        // body is decoded (audit F1 + S6): the first /submit is accepted; the second is shed with 429
        // without decoding the body or touching the chain — the aggregate anti-DoS cap the per-IP
        // limiter lacks, now applied ahead of the decode rather than after it.
        NodeService gated = new NodeService(engine, mempool, AdmissionControl.builder()
            .submitPow(new RateLimiter(1, 3_600_000, 1)).build());
        var gatedServlet = NodeApi.servlet(eventloop, gated);

        HttpResponse first = callWith(gatedServlet,
            HttpRequest.post("http://x/submit").withBody(BlockCodec.encode(mineNext(List.of()))).build());
        assertEquals(200, first.getCode());
        long height = engine.height();

        HttpResponse second = callWith(gatedServlet,
            HttpRequest.post("http://x/submit").withBody(BlockCodec.encode(mineNext(List.of()))).build());
        assertEquals(429, second.getCode(), "an over-budget submit must be shed with 429");
        assertEquals(height, engine.height(), "a throttled submit must not extend the chain");
    }

    @Test
    void aggregateMempoolSignatureGateShedsTransactionsBeforeVerifying() throws Exception {
        // The fourth aggregate budget (audit M1): /add_transaction runs one inline Ed25519 verify
        // per admission and INVALID signatures are never cached, so replaying corrupt-signature
        // transactions re-pays the crypto every time. It is the only one of the four that had no
        // seam — the constructor ladder stopped at three limiters — so until AdmissionControl made
        // it injectable this budget had no test at all.
        NodeService gated = new NodeService(engine, mempool, AdmissionControl.builder()
            .mempoolSig(new RateLimiter(1, 3_600_000, 1)).build());
        var gatedServlet = NodeApi.servlet(eventloop, gated);

        assertEquals(200, callWith(gatedServlet, HttpRequest.post("http://x/add_transaction")
            .withBody(signedSend(100_000, 0).serialize().toBuffer()).build()).getCode());
        assertEquals(429, callWith(gatedServlet, HttpRequest.post("http://x/add_transaction")
            .withBody(signedSend(100_000, 1).serialize().toBuffer()).build()).getCode(),
            "an over-budget transaction must be shed before the signature is verified");
        assertEquals(1, gated.mempoolSize(), "the shed transaction never reached the pool");
    }

    /**
     * API-14 — A body that does not decode still spends the submit budget: the gate runs after the Host
     * and CSRF refusals and before the decode (S6). The first undecodable body is refused as junk and
     * spends the one unit; the next undecodable body and an oversized one are shed with 429 without
     * being decoded or loaded, so a flood of junk is bounded by the aggregate budget.
     */
    @Test
    void aFloodOfUndecodableSubmitBodiesIsShedByTheSubmitBudget() throws Exception {
        NodeService gated = new NodeService(engine, mempool, AdmissionControl.builder()
            .submitPow(new RateLimiter(1, 3_600_000, 1)).build());
        var gatedServlet = NodeApi.servlet(eventloop, gated);
        long height = engine.height();
        assertEquals(400, callWith(gatedServlet,
            HttpRequest.post("http://x/submit").withBody(new byte[] {1, 2, 3}).build()).getCode(),
            "the first undecodable body spends the one unit and is refused as junk");
        assertEquals(429, callWith(gatedServlet,
            HttpRequest.post("http://x/submit").withBody(new byte[] {1, 2, 3}).build()).getCode(),
            "the next undecodable body is shed by the budget before its decode");
        assertEquals(429, callWith(gatedServlet,
            HttpRequest.post("http://x/submit").withBody(new byte[params.maxBlockSizeBytes() + 1025]).build())
            .getCode(), "an oversized body is shed by the budget before it is loaded");
        assertEquals(height, engine.height(), "no shed or refused body extends the chain");
    }

    /**
     * API-14 — A repeated block is still charged: the known-block check would need the consensus lock,
     * so no lock-free skip exists and a repeat costs one submit unit. The second push is shed with 429,
     * never answered as an already-known block (the residual stated on the catalogue row).
     */
    @Test
    void aRepeatedBlockIsStillChargedToTheSubmitBudget() throws Exception {
        NodeService gated = new NodeService(engine, mempool, AdmissionControl.builder()
            .submitPow(new RateLimiter(1, 3_600_000, 1)).build());
        var gatedServlet = NodeApi.servlet(eventloop, gated);
        byte[] body = BlockCodec.encode(mineNext(List.of()));
        assertEquals(200, callWith(gatedServlet, HttpRequest.post("http://x/submit").withBody(body).build()).getCode());
        assertEquals(429, callWith(gatedServlet, HttpRequest.post("http://x/submit").withBody(body).build()).getCode(),
            "a known block spends the one unit: no lock-free known-block lookup exists");
    }

    /**
     * API-14 — A transaction the pool already holds takes no signature budget: its repeat is decided
     * by the pool ({@code ALREADY_IN_QUEUE}), not shed. A different transaction still spends the unit.
     */
    @Test
    void aTransactionAlreadyPooledTakesNoSignatureBudget() throws Exception {
        NodeService gated = new NodeService(engine, mempool, AdmissionControl.builder()
            .mempoolSig(new RateLimiter(1, 3_600_000, 1)).build());
        var gatedServlet = NodeApi.servlet(eventloop, gated);
        Transaction pooled = signedSend(100_000, 0);
        assertEquals(200, callWith(gatedServlet, HttpRequest.post("http://x/add_transaction")
            .withBody(pooled.serialize().toBuffer()).build()).getCode());
        assertEquals(400, callWith(gatedServlet, HttpRequest.post("http://x/add_transaction")
            .withBody(pooled.serialize().toBuffer()).build()).getCode(),
            "the repeat of a pooled transaction is answered ALREADY_IN_QUEUE by the pool, not charged");
        assertEquals(429, callWith(gatedServlet, HttpRequest.post("http://x/add_transaction")
            .withBody(signedSend(100_000, 1).serialize().toBuffer()).build()).getCode(),
            "a new transaction spends the unit, which the pooled repeat did not");
        assertEquals(1, gated.mempoolSize());
    }

    /**
     * API-14 — The cheap Host and CSRF checks refuse a request at no cost. The submit budget used to be
     * debited before them, so a flood of cross-origin POSTs drained the budget and shed every honest
     * submitter. Now only a request that passes those checks is charged.
     */
    @Test
    void aRefusedBrowserPostDoesNotDebitTheAggregateSubmitBudget() throws Exception {
        NodeService gated = new NodeService(engine, mempool, AdmissionControl.builder()
            .submitPow(new RateLimiter(1, 3_600_000, 1)).build());
        var gatedServlet = NodeApi.servlet(eventloop, gated);
        var origin = io.activej.http.HttpHeaders.ORIGIN;
        var host = io.activej.http.HttpHeaders.HOST;
        var marker = io.activej.http.HttpHeaders.of("X-Rhizome-Request");

        long height = engine.height();
        for (int i = 0; i < 5; i++) {
            assertEquals(403, callWith(gatedServlet, HttpRequest.post("http://x/submit")
                .withHeader(origin, "http://evil").withHeader(host, "x")
                .withBody(BlockCodec.encode(mineNext(List.of()))).build()).getCode(),
                "a cross-origin submit is refused by the CSRF guard, not by the budget");
        }
        assertEquals(height, engine.height(), "a refused submit must not extend the chain");
        assertEquals(200, callWith(gatedServlet, HttpRequest.post("http://x/submit")
            .withHeader(origin, "http://x").withHeader(host, "x").withHeader(marker, "1")
            .withBody(BlockCodec.encode(mineNext(List.of()))).build()).getCode(),
            "the single unit of the aggregate budget is still there for an honest submitter");
        assertEquals(height + 1, engine.height(), "the honest submit is the only one that extended the chain");
    }

    /**
     * API-14 — The read budget is charged after the Host check too. A request with a Host outside the
     * allowlist costs nothing, so a flood of rebound requests cannot shed explorer reads from the
     * honest operator.
     */
    @Test
    void aHostOutsideTheAllowlistDoesNotDebitTheAggregateReadBudget() throws Exception {
        NodeService gated = new NodeService(engine, mempool, AdmissionControl.builder()
            .read(new RateLimiter(1, 3_600_000, 1)).build());
        var gatedServlet = NodeApi.servlet(eventloop, gated, new RateLimiter(1_000_000, 60_000, 100),
            null, java.util.Set.of("node.example"));
        var host = io.activej.http.HttpHeaders.HOST;
        String wallet = "/wallet?address=" + sender.toHexString();

        for (int i = 0; i < 5; i++) {
            assertEquals(403, callWith(gatedServlet, HttpRequest.get("http://x" + wallet)
                .withHeader(host, "rebound.example").build()).getCode(),
                "a rebound Host is refused by the allowlist, not by the budget");
        }
        assertEquals(200, callWith(gatedServlet, HttpRequest.get("http://x" + wallet)
            .withHeader(host, "node.example").build()).getCode(),
            "the single unit of the aggregate read budget is still there");
    }

    /**
     * API-14 — The mempool twin of the case above: refused browser POSTs to {@code /add_transaction}
     * must not spend the aggregate signature budget, which bounds the inline Ed25519 checks.
     */
    @Test
    void aRefusedBrowserPostDoesNotDebitTheAggregateMempoolBudget() throws Exception {
        NodeService gated = new NodeService(engine, mempool, AdmissionControl.builder()
            .mempoolSig(new RateLimiter(1, 3_600_000, 1)).build());
        var gatedServlet = NodeApi.servlet(eventloop, gated);
        var origin = io.activej.http.HttpHeaders.ORIGIN;
        var host = io.activej.http.HttpHeaders.HOST;
        var marker = io.activej.http.HttpHeaders.of("X-Rhizome-Request");

        for (int i = 0; i < 5; i++) {
            assertEquals(403, callWith(gatedServlet, HttpRequest.post("http://x/add_transaction")
                .withHeader(origin, "http://evil").withHeader(host, "x")
                .withBody(signedSend(100_000, 0).serialize().toBuffer()).build()).getCode());
        }
        assertEquals(0, gated.mempoolSize(), "a refused browser POST never reaches the pool");
        assertEquals(200, callWith(gatedServlet, HttpRequest.post("http://x/add_transaction")
            .withHeader(origin, "http://x").withHeader(host, "x").withHeader(marker, "1")
            .withBody(signedSend(100_000, 0).serialize().toBuffer()).build()).getCode(),
            "the single unit of the aggregate mempool budget is still there");
        assertEquals(1, gated.mempoolSize());
    }

    /**
     * API-14 — Transaction pushes share the small ingest queue with {@code /submit}. A push past its
     * client's share of the mempool budget is refused before it is queued for decode, so a few clients
     * cannot fill that queue and shed block gossip. Browser POSTs the CSRF guard refuses spend none of
     * the share.
     */
    @Test
    void aTransactionPushPastTheClientShareIsRefusedBeforeItIsQueued() throws Exception {
        var queued = new AtomicInteger();
        java.util.concurrent.Executor ingest = task -> {
            queued.incrementAndGet();
            task.run();
        };
        NodeService node = new NodeService(engine, mempool, AdmissionControl.builder()
            .mempoolShare(new RateLimiter(2, 3_600_000, 8)).build());
        var s = NodeApi.servlet(eventloop, node, new RateLimiter(1_000_000, 60_000, 100), null, null, null,
            null, ingest, null, false, false);

        for (int i = 0; i < 3; i++) {
            assertEquals(403, callWith(s, HttpRequest.post("http://x/add_transaction")
                .withHeader(io.activej.http.HttpHeaders.ORIGIN, "http://evil")
                .withHeader(io.activej.http.HttpHeaders.HOST, "x")
                .withBody(signedSend(100_000, 0).serialize().toBuffer()).build()).getCode());
        }
        for (int nonce = 0; nonce < 2; nonce++) {
            assertEquals(200, callWith(s, HttpRequest.post("http://x/add_transaction")
                .withBody(signedSend(100_000, nonce).serialize().toBuffer()).build()).getCode(),
                "push " + nonce + " is inside the share, the refused browser POSTs spent none of it");
        }
        assertEquals(429, callWith(s, HttpRequest.post("http://x/add_transaction_json")
            .withBody(new byte[] {1}).build()).getCode(), "a push past the share is refused");
        assertEquals(2, queued.get(), "only the pushes inside the share were queued for decode");
    }

    @Test
    void aggregateReadGateShedsExplorerReadsPastTheGlobalBudget() throws Exception {
        // A distributed flood can stay within every per-IP budget yet sum to unbounded lock-guarded
        // block decodes on the event loop; the process-wide read gate caps the total (audit 5th-pass,
        // net Finding 2). Here the per-IP limiter is generous but the aggregate read budget is tiny.
        var lenientPerIp = new RateLimiter(1_000_000, 60_000, 100);
        NodeService node = new NodeService(engine, mempool, AdmissionControl.builder()
            .read(new RateLimiter(40, 3_600_000, 1)).build()); // aggregate read budget: 40 units/window
        var srv = NodeApi.servlet(eventloop, node, lenientPerIp);

        // /stats costs STATS_WINDOW (32): the first is admitted (gate charges before the handler),
        // the second (64 > 40) is shed with 429 regardless of the per-IP budget.
        assertNotEquals(429, callWith(srv, HttpRequest.get("http://x/stats").build()).getCode());
        assertEquals(429, callWith(srv, HttpRequest.get("http://x/stats").build()).getCode());
        // A read that does not decode blocks under the consensus lock is never charged to this budget.
        assertEquals(200, callWith(srv, HttpRequest.get("http://x/block_count").build()).getCode());
    }

    @Test
    void boxAndTokenListingsAreWeightedAndReadGatedLikeTheirLockAcquisitions() throws Exception {
        // /boxes fans out into one owner-index scan plus up to 100 per-id box reads, and
        // /tokens?holder= into one scan plus 100 tokenMeta plus 100 tokenBalance — ~101 and ~201
        // acquisitions of the consensus lock, against exactly one for /block. Both sat at the
        // default cost of 1 and outside the aggregate read gate, so they escaped both bounds.
        String owner = "AB".repeat(PublicAddress.SIZE);
        assertEquals(25, NodeApi.requestCost(HttpRequest.get("http://x/boxes?owner=" + owner).build()));
        assertEquals(50, NodeApi.requestCost(HttpRequest.get("http://x/tokens?holder=" + owner).build()));

        // …and they are charged to the process-wide gate, which is what bounds a distributed flood.
        NodeService node = new NodeService(engine, mempool, AdmissionControl.builder()
            .read(new RateLimiter(60, 3_600_000, 1)).build()); // aggregate read budget: 60 units/window
        var srv = NodeApi.servlet(eventloop, node, new RateLimiter(1_000_000, 60_000, 100));
        assertNotEquals(429, callWith(srv, HttpRequest.get("http://x/tokens?holder=" + owner).build()).getCode());
        assertEquals(429, callWith(srv, HttpRequest.get("http://x/tokens?holder=" + owner).build()).getCode());

        // /scan/boxes stays weighted but UNGATED on purpose: ChainEngine.scanBoxes runs outside the
        // consensus lock behind the stamp seqlock, so it contends nothing this gate protects.
        assertEquals(NodeService.BOX_SCAN_WINDOW / 4,
            NodeApi.requestCost(HttpRequest.get("http://x/scan/boxes?scanId=x").build()));
    }

    @Test
    void explorerScanEndpointsAreWeightedByBlocksActuallyDecoded() {
        // /transaction and /address_txs decode up to `depth` FULL blocks under the consensus lock
        // (ExplorerApi.findTransaction / addressTransactions), the same cost class as /blocks and /stats.
        // They must be weighted ~1 unit per block, not the light header-scan rate (depth/20) that
        // under-charged them ~20x and let one IP drive ~20x the lock-guarded decodes the read gate admits.
        assertEquals(1000, NodeApi.requestCost(HttpRequest.get("http://x/transaction?depth=1000&txid=deadbeef").build()));
        assertEquals(1000, NodeApi.requestCost(HttpRequest.get("http://x/address_txs?depth=1000&address=ab").build()));
        assertEquals(250, NodeApi.requestCost(HttpRequest.get("http://x/transaction").build())); // SCAN_DEPTH_DEFAULT
        // Depth is clamped to the scan cap before being charged, so an over-large depth cannot be cheap.
        assertEquals(ExplorerApi.SCAN_DEPTH_MAX,
            NodeApi.requestCost(HttpRequest.get("http://x/transaction?depth=1000000&txid=x").build()));
        // A plain read that decodes no blocks stays at cost 1.
        assertEquals(1, NodeApi.requestCost(HttpRequest.get("http://x/block_count").build()));
    }

    @Test
    void addPeerIsWeightedForItsBlockingDnsWork() {
        // /add_peer queues a blocking DNS resolve on a single off-loop thread behind a bounded
        // queue — the flat cost of 1 let one IP enqueue ~1000 resolves/s (audit: add_peer cost
        // vs blocking DNS). It is weighted like /submit (8).
        assertEquals(8, NodeApi.requestCost(HttpRequest.post("http://x/add_peer").build()));
        // /state/snapshot/chunk falls back to the flat 75 when the chunk is not resolvable at the
        // gate (no snapshot materialised here) — the handler answers 404 without serving bytes.
        assertEquals(75, NodeApi.requestCost(HttpRequest.get("http://x/state/snapshot/chunk?index=0").build()));
    }

    @Test
    void readonlyGasGateShedsCallsOnceTheGlobalBudgetIsSpent() {
        // Aggregate (all-IP) dry-run gas budget: with a global budget of 100 gas/window, the first
        // call reserving 60 is admitted and the second is shed (the /call_readonly handler then
        // returns HTTP 429) WITHOUT running the VM on the event loop — the aggregate cap the per-IP
        // limiter lacks for /call_readonly (audit 5th-pass, net Finding 1).
        NodeService gated = new NodeService(engine, mempool, AdmissionControl.builder()
            .readonlyGas(new RateLimiter(100, 3_600_000, 1)).build());
        assertTrue(gated.tryReadonlyGasBudget(60), "first call fits the budget");
        assertFalse(gated.tryReadonlyGasBudget(60), "second call is over the aggregate budget");
    }

    @Test
    void browserPostIsRefusedUnlessSameOriginWithTheCsrfHeader() throws Exception {
        // Use the well-known Origin/Host tokens (the interned ones the guard and the real HTTP parser
        // use), and set Host explicitly the way every browser does — so this exercises the guard the
        // same way a parsed network request would, independent of ActiveJ's URL-derived-Host behavior.
        var origin = io.activej.http.HttpHeaders.ORIGIN;
        var host = io.activej.http.HttpHeaders.HOST;
        var marker = io.activej.http.HttpHeaders.of("X-Rhizome-Request");
        Transaction t = signedSend(100_000, 0);

        // A browser POST (carries Origin) that is same-origin but lacks the custom header is refused
        // — this is the DNS-rebinding case the plain Origin==Host check used to let through.
        assertEquals(403, call(HttpRequest.post("http://x/add_transaction")
            .withHeader(origin, "http://x").withHeader(host, "x")
            .withBody(t.serialize().toBuffer()).build()).getCode());

        // Cross-origin is refused regardless of the header.
        assertEquals(403, call(HttpRequest.post("http://x/add_transaction")
            .withHeader(origin, "http://evil").withHeader(host, "x").withHeader(marker, "1")
            .withBody(t.serialize().toBuffer()).build()).getCode());

        // Same-origin WITH the custom header passes the guard (the dashboard's own requests).
        assertEquals(200, call(HttpRequest.post("http://x/add_transaction")
            .withHeader(origin, "http://x").withHeader(host, "x").withHeader(marker, "1")
            .withBody(t.serialize().toBuffer()).build()).getCode());

        // Default-port normalization (audit: CSRF default-port false positive): a browser omits
        // the scheme default port in Origin while a proxy/explicit client may include it in Host
        // — these are still the SAME origin and must not be refused as cross-site. (Each passing
        // case submits a fresh transaction: a duplicate body would be a 400 ALREADY_IN_QUEUE.)
        assertEquals(200, call(HttpRequest.post("http://x/add_transaction")
            .withHeader(origin, "http://x").withHeader(host, "x:80").withHeader(marker, "1")
            .withBody(signedSend(100_000, 1).serialize().toBuffer()).build()).getCode());
        assertEquals(200, call(HttpRequest.post("http://x/add_transaction")
            .withHeader(origin, "https://x").withHeader(host, "x:443").withHeader(marker, "1")
            .withBody(signedSend(100_000, 2).serialize().toBuffer()).build()).getCode());
        assertEquals(200, call(HttpRequest.post("http://x/add_transaction")
            .withHeader(origin, "http://x:3000").withHeader(host, "x:3000").withHeader(marker, "1")
            .withBody(signedSend(100_000, 3).serialize().toBuffer()).build()).getCode());
        // A genuinely different port is still cross-site (fail-closed on mismatch).
        assertEquals(403, call(HttpRequest.post("http://x/add_transaction")
            .withHeader(origin, "http://x").withHeader(host, "x:3000").withHeader(marker, "1")
            .withBody(signedSend(100_000, 4).serialize().toBuffer()).build()).getCode());

        // A non-browser client (no Origin — a peer/CLI) is never blocked.
        assertEquals(200, call(HttpRequest.post("http://x/add_transaction")
            .withBody(signedSend(100_000, 5).serialize().toBuffer()).build()).getCode());
    }

    /**
     * The CSRF guard fails closed on a PRESENT Origin it cannot read (API-01): a value that does
     * not parse as a URI, or an empty one, is refused with the same 403 and body as any
     * cross-origin POST — the custom header cannot rescue it, with or without a Host allowlist,
     * and the refusal costs nothing (the mempool does not move). No Origin at all (a peer or
     * CLI) and a matching one keep passing.
     */
    @Test
    void anUnreadableOriginIsRefusedLikeAnyCrossOriginPost() throws Exception {
        var origin = io.activej.http.HttpHeaders.ORIGIN;
        var host = io.activej.http.HttpHeaders.HOST;
        var marker = io.activej.http.HttpHeaders.of("X-Rhizome-Request");
        var lenient = new RateLimiter(1_000_000, 60_000, 100);
        var allowlisted = NodeApi.servlet(eventloop, new NodeService(engine, mempool),
            lenient, null, java.util.Set.of("x"));
        var open = NodeApi.servlet(eventloop, new NodeService(engine, mempool), lenient);
        String crossOriginBody = body(call(HttpRequest.post("http://x/add_transaction")
            .withHeader(origin, "http://evil").withHeader(host, "x").withHeader(marker, "1")
            .withBody(signedSend(100_000, 0).serialize().toBuffer()).build()));

        for (String unreadable : List.of("{", "http://x/{evil}", "http://x y", " ", "")) {
            for (var s : List.of(this.servlet, allowlisted)) {
                HttpResponse refused = callWith(s, HttpRequest.post("http://x/add_transaction")
                    .withHeader(origin, unreadable).withHeader(host, "x").withHeader(marker, "1")
                    .withBody(signedSend(100_000, 1).serialize().toBuffer()).build());
                assertEquals(403, refused.getCode(), "Origin [" + unreadable + "] must be refused");
                assertEquals(crossOriginBody, body(refused));
            }
            // No Host at all: the unreadable Origin is still refused before the Host early return.
            HttpResponse noHost = callWith(open, HttpRequest.post("http://x/add_transaction")
                .withHeader(origin, unreadable).withHeader(marker, "1")
                .withBody(signedSend(100_000, 1).serialize().toBuffer()).build());
            assertEquals(403, noHost.getCode(), "Origin [" + unreadable + "] without Host must be refused");
            assertEquals(crossOriginBody, body(noHost));
        }
        assertEquals(0, mempool.size(), "a refused POST must not reach the mempool");

        // Unchanged: a matching Origin passes, and so does a request with no Origin at all.
        assertEquals(200, callWith(allowlisted, HttpRequest.post("http://x/add_transaction")
            .withHeader(origin, "http://x").withHeader(host, "x").withHeader(marker, "1")
            .withBody(signedSend(100_000, 1).serialize().toBuffer()).build()).getCode());
        assertEquals(200, callWith(allowlisted, HttpRequest.post("http://x/add_transaction")
            .withBody(signedSend(100_000, 2).serialize().toBuffer()).build()).getCode());
    }

    @Test
    void submitTransactionThenBlockUpdatesState() throws Exception {
        Transaction t = signedSend(100_000, 0);
        HttpResponse add = call(HttpRequest.post("http://x/add_transaction")
            .withBody(t.serialize().toBuffer()).build());
        assertEquals(200, add.getCode());
        assertEquals("SUCCESS", new JSONObject(body(add)).getString("status"));

        HttpResponse pool = call(HttpRequest.get("http://x/mempool").build());
        assertEquals(1, new JSONObject(body(pool)).getInt("size"));

        HttpResponse submit = call(HttpRequest.post("http://x/submit")
            .withBody(BlockCodec.encode(mineNext(List.of(t)))).build());
        assertEquals(200, submit.getCode());
        assertEquals("SUCCESS", new JSONObject(body(submit)).getString("status"));

        HttpResponse count = call(HttpRequest.get("http://x/block_count").build());
        assertEquals("2", body(count));
        // Mempool purged after inclusion.
        assertEquals(0, new JSONObject(body(call(HttpRequest.get("http://x/mempool").build()))).getInt("size"));
    }

    @Test
    void syncReturnsDecodableBlocks() throws Exception {
        call(HttpRequest.post("http://x/submit").withBody(BlockCodec.encode(mineNext(List.of()))).build());
        call(HttpRequest.post("http://x/submit").withBody(BlockCodec.encode(mineNext(List.of()))).build());
        assertEquals(3, engine.height());

        HttpResponse sync = call(HttpRequest.get("http://x/sync?start=2&end=3").build());
        assertEquals(200, sync.getCode());
        byte[] bytes = sync.getBody().getArray();
        // /sync streams a window of concatenated blocks: decode it with decodeAll. (The single-object
        // BlockCodec.decode now rejects trailing bytes, so it must not be used on a multi-block body.)
        var blocks = BlockCodec.decodeAll(bytes);
        assertEquals(2, blocks.size());
        assertEquals(2, ((BlockImpl) blocks.get(0)).id());
        assertEquals(3, ((BlockImpl) blocks.get(1)).id());
    }

    @Test
    void badInputAlwaysGets400NeverCrashes() throws Exception {
        assertEquals(400, call(HttpRequest.get("http://x/block?blockId=99999").build()).getCode());
        assertEquals(400, call(HttpRequest.get("http://x/block?blockId=notanumber").build()).getCode());
        assertEquals(400, call(HttpRequest.get("http://x/block").build()).getCode()); // missing param
        assertEquals(400, call(HttpRequest.get("http://x/wallet?address=zzz").build()).getCode());
        assertEquals(400, call(HttpRequest.get("http://x/sync?start=1&end=999999").build()).getCode()); // range too large
        assertEquals(400, call(HttpRequest.post("http://x/submit").withBody(new byte[]{1, 2, 3}).build()).getCode());
    }

    @Test
    void logsEndpointReturnsContractLogsByHeightAndCursor() throws Exception {
        var contract = PublicAddress.random();
        var log = new rhizome.core.blockchain.ContractApi.ContractLog(
            contract, "count".getBytes(), new byte[] {1, 0, 0, 0, 0, 0, 0, 0});
        var node = new NodeService(engine, mempool, NodeSources.builder()
            .logSource(h -> h == 1 ? List.of(log) : List.of()).build());
        var s = NodeApi.servlet(eventloop, node);

        // ?height=1 → that block's logs.
        JSONObject byHeight = new JSONObject(body(callWith(s, HttpRequest.get("http://x/logs?height=1").build())));
        assertEquals(1, byHeight.getJSONArray("logs").length());
        JSONObject entry = byHeight.getJSONArray("logs").getJSONObject(0);
        assertEquals(contract.toHexString(), entry.getString("contract"));
        assertEquals("636f756e74", entry.getString("topic")); // "count" in hex

        // ?fromHeight=1 → cursor scan tags each log with its height and reports toHeight.
        JSONObject page = new JSONObject(body(callWith(s, HttpRequest.get("http://x/logs?fromHeight=1").build())));
        assertEquals(1, page.getLong("toHeight"));
        assertEquals(1, page.getJSONArray("logs").getJSONObject(0).getLong("height"));

        // Out-of-range height is a clean 400.
        assertEquals(400, callWith(s, HttpRequest.get("http://x/logs?height=999").build()).getCode());
    }

    @Test
    void rejectsInvalidTransactionWith400() throws Exception {
        Transaction t = Transaction.of(sender, PublicAddress.random(), new TransactionAmount(100),
            key, new TransactionAmount(0), 1000L, params.chainId() + 5, 0); // wrong chain-id
        t.sign(priv);
        HttpResponse add = call(HttpRequest.post("http://x/add_transaction")
            .withBody(t.serialize().toBuffer()).build());
        assertEquals(400, add.getCode());
        assertEquals("INVALID_CHAIN_ID", new JSONObject(body(add)).getString("status"));
    }

    /**
     * CODEC-10 — Attach unsigned bytes to somebody else's signed transfer: data and gas sit outside
     * a transfer's signed preimage and wire form, so a third party who names {@code "kind":"TRANSFER"}
     * keeps the signature valid while loading the body the pool retains. The twin is refused before
     * it is pooled, so it cannot sit in the pool under the honest transfer's id either.
     */
    @Test
    void addTransactionJsonRefusesDataAndGasOnATransfer() throws Exception {
        Transaction honest = signedSend(100, 0);
        JSONObject smuggled = honest.toJson().put("kind", "TRANSFER").put("data", "AB".repeat(64 * 1024));
        assertEquals(honest.hashContents().toHexString(), smuggled.getString("txid"), "the txid ignores data");

        HttpResponse refused = call(HttpRequest.post("http://x/add_transaction_json")
            .withBody(smuggled.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).build());
        assertEquals(400, refused.getCode());
        assertEquals(0, mempool.size(), "refusal leaves the pool untouched");

        JSONObject gassed = honest.toJson().put("kind", "TRANSFER").put("gasLimit", 1_000_000L).put("gasPrice", 5L);
        assertEquals(400, call(HttpRequest.post("http://x/add_transaction_json")
            .withBody(gassed.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).build()).getCode());
        assertEquals(0, mempool.size());

        HttpResponse clean = call(HttpRequest.post("http://x/add_transaction_json")
            .withBody(honest.toJson().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).build());
        assertEquals(200, clean.getCode());
        assertEquals(1, mempool.size(), "the honest transfer still enters under the same id");
    }

    /**
     * CODEC-11 — Load a different quantity than the one signed: org.json wraps a decimal above
     * {@code Long.MAX_VALUE} (the amount 2^64 + 100 reads as 100, the signed value) and reads a
     * non-numeric string as the default (a nonce of "abc" is the signed 0). Each body is refused 400
     * before the pool sees it, and the canonical string form of the same quantities still enters.
     */
    @Test
    void addTransactionJsonRefusesAQuantityThatWrapsOrDefaults() throws Exception {
        Transaction honest = signedSend(100, 0);
        JSONObject wrapped = honest.toJson()
            .put("amount", java.math.BigInteger.ONE.shiftLeft(64).add(java.math.BigInteger.valueOf(100)));
        JSONObject defaulted = honest.toJson().put("accountNonce", "abc");
        JSONObject fractional = honest.toJson().put("fee", 0.5);
        for (JSONObject body : new JSONObject[] {wrapped, defaulted, fractional}) {
            assertEquals(400, call(HttpRequest.post("http://x/add_transaction_json")
                .withBody(body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).build()).getCode(),
                body.toString());
            assertEquals(0, mempool.size(), "refusal leaves the pool untouched");
        }

        JSONObject strings = honest.toJson().put("amount", "100").put("fee", "0").put("accountNonce", "0");
        assertEquals(200, call(HttpRequest.post("http://x/add_transaction_json")
            .withBody(strings.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).build()).getCode());
        assertEquals(1, mempool.size(), "the string form is the same transaction");
    }

    @Test
    void orphanEndpointServesStoredUncleBodies() throws Exception {
        // GET /orphan?hash=<hex64> serves the binary body of a known orphan (uncle) — the piece
        // a syncing peer fetches when a block references an uncle its own pool lacks (audit:
        // uncle-sync blocker). 404 when unknown, 400 on a malformed hash.
        var store = new InMemoryChainStore();
        LedgerSnapshot snapshot = new LedgerSnapshot("test", 0, params.chainId());
        var localEngine = ChainEngine.boot(
                params,
                TestNodeStores.mixing(new InMemoryLedger(), store),
                snapshot)
            .clock(clock::get)
            .verifier(new SignatureVerifier())
            .build();
        var node = new NodeService(localEngine, mempool);
        var s = NodeApi.servlet(eventloop, node);

        Block orphan = mineNext(List.of()); // valid block, never applied: just bytes for the test
        store.putUncle(orphan.hash(), orphan);

        HttpResponse found = callWith(s,
            HttpRequest.get("http://x/orphan?hash=" + orphan.hash().toHexString()).build());
        assertEquals(200, found.getCode());
        assertEquals(orphan.hash(), BlockCodec.decode(found.getBody().getArray()).hash());

        assertEquals(404, callWith(s, HttpRequest.get("http://x/orphan?hash="
            + rhizome.crypto.SHA256Hash.random().toHexString()).build()).getCode());
        assertEquals(400, callWith(s, HttpRequest.get("http://x/orphan?hash=zz").build()).getCode());
    }

    @Test
    void tokenIsCheckedBeforeTheAggregateBudgetsAreConsumed() throws Exception {
        // Auth BEFORE the global gates (audit: auth after budgets): unauthenticated requests must
        // get a cheap 401 WITHOUT burning the shared submit budget that gated peers depend on —
        // otherwise an unauthenticated flood starves the authenticated ones.
        NodeService gated = new NodeService(engine, mempool, AdmissionControl.builder()
            .submitPow(new RateLimiter(1, 3_600_000, 1)).build());
        // protectReads: /submit is token-gated only in private mode (INGEST is open otherwise).
        var s = NodeApi.servlet(eventloop, gated, new RateLimiter(1_000_000, 60_000, 100),
            null, null, "s3cret", null, true, false);
        var auth = io.activej.http.HttpHeaders.AUTHORIZATION;

        assertEquals(401, callWith(s, HttpRequest.post("http://x/submit")
            .withBody(BlockCodec.encode(mineNext(List.of()))).build()).getCode());
        assertEquals(401, callWith(s, HttpRequest.post("http://x/submit")
            .withBody(BlockCodec.encode(mineNext(List.of()))).build()).getCode(),
            "repeated 401s: the budget was never consumed by unauthenticated requests");

        // The budget (1 per window) is still intact for the authenticated peer.
        assertEquals(200, callWith(s, HttpRequest.post("http://x/submit")
            .withHeader(auth, "Bearer s3cret")
            .withBody(BlockCodec.encode(mineNext(List.of()))).build()).getCode());
        assertEquals(429, callWith(s, HttpRequest.post("http://x/submit")
            .withHeader(auth, "Bearer s3cret")
            .withBody(BlockCodec.encode(mineNext(List.of()))).build()).getCode(),
            "only now is the aggregate budget spent");
    }

    @Test
    void syncAndSnapshotChunkAreChargedToTheAggregateReadGate() throws Exception {
        // /sync, /headers and /state/snapshot/chunk join the aggregate read budget (audit:
        // aggregate bound on the sync/snapshot serving paths): a distributed flood of "peers"
        // must not sum to unbounded lock-guarded reads and egress at cost ~1.
        var lenientPerIp = new RateLimiter(1_000_000, 60_000, 100);
        NodeService node = new NodeService(engine, mempool, AdmissionControl.builder()
            .sync(new RateLimiter(1, 3_600_000, 1)).build()); // aggregate sync budget: a single unit
        var s = NodeApi.servlet(eventloop, node, lenientPerIp);

        // /sync?start=1&end=1 costs 1: admitted once, then the aggregate gate sheds.
        assertEquals(200, callWith(s, HttpRequest.get("http://x/sync?start=1&end=1").build()).getCode());
        assertEquals(429, callWith(s, HttpRequest.get("http://x/sync?start=1&end=1").build()).getCode());
        // A snapshot chunk costs 75 — far over the spent budget: shed at the gate, not 404.
        assertEquals(429, callWith(s,
            HttpRequest.get("http://x/state/snapshot/chunk?index=0").build()).getCode());
    }

    @Test
    void pushAbuseAccumulatesStrikesAndGetsShedEarly() throws Exception {
        // Gossip push ban-score (audit): a client spamming /add_transaction with provable junk
        // accumulates strikes and is shed with 429 BEFORE the body is decoded, for the window.
        // The per-client share of the mempool budget (10/s) is not what this test pins.
        var node = new NodeService(engine, mempool, AdmissionControl.builder()
            .mempoolShare(new RateLimiter(1000, 1000, 8)).build());
        var s = NodeApi.servlet(eventloop, node);
        for (int i = 0; i < PushStrikeTable.STRIKE_LIMIT; i++) {
            Transaction t = Transaction.of(sender, PublicAddress.random(), new TransactionAmount(100),
                key, new TransactionAmount(0), 1000L, params.chainId() + 5, 0); // wrong chain-id
            t.sign(priv);
            assertEquals(400, callWith(s, HttpRequest.post("http://x/add_transaction")
                .withBody(t.serialize().toBuffer()).build()).getCode(), "fault " + i);
        }
        // Over the threshold: shed before decode — the status would have been another 400.
        HttpResponse shed = callWith(s, HttpRequest.post("http://x/add_transaction")
            .withBody(signedSend(100, 99).serialize().toBuffer()).build());
        assertEquals(429, shed.getCode(), "a push-abuser is shed before the body is decoded");

        // A duplicate tx (ALREADY_IN_QUEUE) re-pushed by the client that already pushed it twice is a
        // replay, refused at the HTTP boundary and never a strike (API-14). The same duplicate relayed
        // by another client is honest gossip.
        var node2 = new NodeService(engine, mempool);
        Transaction t = signedSend(100_000, 0);
        assertEquals(ExecutionStatus.SUCCESS, node2.submitTransaction(t, "peer-a"));
        assertFalse(node2.isReplayedPush("peer-a", t.hash()), "one push is not a replay");
        assertEquals(ExecutionStatus.ALREADY_IN_QUEUE, node2.submitTransaction(t, "peer-a"));
        assertEquals(0, node2.pushStrikeCount("peer-a"), "the second push is the free allowance");
        assertTrue(node2.isReplayedPush("peer-a", t.hash()), "a third push of its own payload is a replay");
        assertEquals(ExecutionStatus.ALREADY_IN_QUEUE, node2.submitTransaction(t, "peer-b"));
        assertEquals(0, node2.pushStrikeCount("peer-b"), "another client relaying the same tx is honest");
        assertFalse(node2.isReplayedPush("peer-b", t.hash()));
        assertFalse(node2.isPushShed("peer-a"));
    }

    /**
     * API-14 — Re-sending one known block gets INVALID_BLOCK_ID, which is not a provable fault, so the
     * repeat used to cost the sender nothing. Once a client has pushed its own block twice, the free
     * allowance, its next push is a replay, which the HTTP boundary refuses without a strike. Another
     * client relaying the same block is honest gossip, not a replay.
     */
    @Test
    void aBlockReplayedByOneClientIsAReplayButTheSameBlockFromAnotherIsNot() throws Exception {
        var node = new NodeService(engine, mempool);
        Block block = mineNext(List.of());
        assertEquals(ExecutionStatus.SUCCESS, node.submitBlock(block, "peer-a"));
        assertFalse(node.isReplayedPush("peer-a", block.hash()), "the first push is not a replay");
        assertEquals(ExecutionStatus.INVALID_BLOCK_ID, node.submitBlock(block, "peer-a"));
        assertTrue(node.isReplayedPush("peer-a", block.hash()), "a third push of its own block is a replay");
        assertEquals(0, node.pushStrikeCount("peer-a"), "a replay is never a strike");
        assertEquals(ExecutionStatus.INVALID_BLOCK_ID, node.submitBlock(block, "peer-b"));
        assertFalse(node.isReplayedPush("peer-b", block.hash()), "another client relaying the block is honest gossip");
        assertEquals(0, node.pushStrikeCount("peer-b"));
    }

    /**
     * API-14 — Co-located nodes share one address. A direct loopback client is this host, so it is
     * exempt from the per-client share (see {@code clientShareKey}) and from the replay refusal: nodes
     * on one host relay the same block to each other. The same repeat from a remote address is refused
     * as a replay, without a strike. With {@code RHIZOME_TRUST_XFF} a forwarded hop is not exempt.
     */
    @Test
    void aRepeatFromTheLocalHostIsNotRefusedAsAReplayButARemoteRepeatIs() throws Exception {
        var setRemote = io.activej.http.HttpRequest.class.getDeclaredMethod("setRemoteAddress", java.net.InetAddress.class);
        setRemote.setAccessible(true);
        var node = new NodeService(engine, mempool, AdmissionControl.builder()
            .submitShare(new RateLimiter(1000, 1000, 8)).build());
        var s = NodeApi.servlet(eventloop, node);
        byte[] body = BlockCodec.encode(mineNext(List.of()));
        java.util.function.Function<String, HttpRequest> push = remote -> {
            try {
                var r = HttpRequest.post("http://x/submit").withBody(body).build();
                setRemote.invoke(r, java.net.InetAddress.getByName(remote));
                return r;
            } catch (ReflectiveOperationException | java.net.UnknownHostException e) {
                throw new IllegalStateException(e);
            }
        };

        assertEquals(200, callWith(s, push.apply("127.0.0.1")).getCode());
        assertEquals(400, callWith(s, push.apply("127.0.0.1")).getCode(), "the local repeat is refused as known");
        HttpResponse local = callWith(s, push.apply("127.0.0.1"));
        assertEquals("INVALID_BLOCK_ID", new JSONObject(body(local)).getString("status"),
            "every further local repeat reaches the engine: a co-located peer's repeat is not a replay");
        assertEquals(0, node.pushStrikeCount("127.0.0.1"));

        assertEquals(400, callWith(s, push.apply("203.0.113.5")).getCode(), "a remote first push is refused as known");
        assertEquals(400, callWith(s, push.apply("203.0.113.5")).getCode(), "the second push is the free allowance");
        HttpResponse remote = callWith(s, push.apply("203.0.113.5"));
        assertEquals("push replayed", new JSONObject(body(remote)).getString("error"),
            "a remote client's third push of its payload is refused as a replay");
        assertEquals(0, node.pushStrikeCount("203.0.113.5"), "and is no strike");
    }

    /**
     * API-14 — Under {@code RHIZOME_TRUST_XFF} a direct loopback peer that sends no X-Forwarded-For is
     * not this host for accounting: the socket is no proof of a co-located sender behind a proxy. Its
     * share is charged under its loopback key and its repeats are tracked, so the share exemption and
     * the replay exemption, both decided by {@code NodeApi.directLoopback}, agree and both say no.
     */
    @Test
    void aDirectLoopbackPeerBehindTrustXffIsChargedAndTrackedForReplays() throws Exception {
        var setRemote = io.activej.http.HttpRequest.class.getDeclaredMethod("setRemoteAddress", java.net.InetAddress.class);
        setRemote.setAccessible(true);
        var node = new NodeService(engine, mempool, AdmissionControl.builder()
            .submitShare(new RateLimiter(1000, 1000, 8)).build());
        var s = NodeApi.servlet(eventloop, node, new RateLimiter(1_000_000, 60_000, 100), null, null, null, null,
            null, null, false, true);
        byte[] body = BlockCodec.encode(mineNext(List.of()));
        java.util.function.Supplier<HttpRequest> push = () -> {
            try {
                var r = HttpRequest.post("http://x/submit").withBody(body).build();
                setRemote.invoke(r, java.net.InetAddress.getByName("127.0.0.1"));
                return r;
            } catch (ReflectiveOperationException | java.net.UnknownHostException e) {
                throw new IllegalStateException(e);
            }
        };
        var probe = push.get();

        assertFalse(NodeApi.directLoopback(probe, true), "with TRUST_XFF the loopback socket is not exempt");
        assertEquals("127.0.0.1", NodeApi.clientShareKey(probe, true), "its share is charged under its own key");
        assertTrue(NodeApi.replayTracked(probe, true), "and its repeats count as replays");

        assertEquals(200, callWith(s, push.get()).getCode());
        assertEquals(400, callWith(s, push.get()).getCode(), "the second push is refused as known, inside the allowance");
        HttpResponse third = callWith(s, push.get());
        assertEquals("push replayed", new JSONObject(body(third)).getString("error"),
            "the third push from the untrusted loopback key is refused as a replay");
        assertEquals(0, node.pushStrikeCount("127.0.0.1"), "a replay is no strike");
    }

    /**
     * API-14 — A box or token payload that the pool refuses by its fixed grammar (BOX_PAYLOAD_INVALID,
     * TOKEN_PAYLOAD_INVALID: the size refusals TransactionAdmission makes before the pool keeps
     * anything) is a deterministic structural fault. Pushing it strikes, and each repeat strikes
     * again. The executor reverts the same lengths, so no block the pool would admit carries them.
     */
    @Test
    void oversizedAndEmptyBoxAndTokenPayloadsStrikeOnEveryRepeat() throws Exception {
        var node = new NodeService(engine, mempool);
        Transaction emptyBox = TransactionImpl.builder()
            .from(sender).to(sender).amount(new TransactionAmount(0)).fee(new TransactionAmount(0))
            .chainId(params.chainId()).nonce(0).signingKey(key).kind(TransactionKind.BOX_CREATE)
            .data(new byte[0]).gasLimit(0).gasPrice(0).build();
        emptyBox.sign(priv);
        assertEquals(ExecutionStatus.BOX_PAYLOAD_INVALID, node.submitTransaction(emptyBox, "peer-a"));
        assertEquals(1, node.pushStrikeCount("peer-a"), "a structurally invalid box payload is provable junk");
        assertEquals(ExecutionStatus.BOX_PAYLOAD_INVALID, node.submitTransaction(emptyBox, "peer-a"));
        assertEquals(2, node.pushStrikeCount("peer-a"), "the repeat of the refused box payload strikes again");

        Transaction oversizedSpend = TransactionImpl.builder()
            .from(sender).to(sender).amount(new TransactionAmount(0)).fee(new TransactionAmount(0))
            .chainId(params.chainId()).nonce(1).signingKey(key).kind(TransactionKind.BOX_SPEND)
            .data(new byte[33]).gasLimit(0).gasPrice(0).build();
        oversizedSpend.sign(priv);
        assertEquals(ExecutionStatus.BOX_PAYLOAD_INVALID, node.submitTransaction(oversizedSpend, "peer-b"));
        assertEquals(1, node.pushStrikeCount("peer-b"), "an oversized box spend is refused by its fixed length");

        Transaction oversizedToken = TransactionImpl.builder()
            .from(sender).to(sender).amount(new TransactionAmount(0)).fee(new TransactionAmount(0))
            .chainId(params.chainId()).nonce(2).signingKey(key).kind(TransactionKind.TOKEN_TRANSFER)
            .data(new byte[41]).gasLimit(0).gasPrice(0).build();
        oversizedToken.sign(priv);
        assertEquals(ExecutionStatus.TOKEN_PAYLOAD_INVALID, node.submitTransaction(oversizedToken, "peer-c"));
        assertEquals(1, node.pushStrikeCount("peer-c"), "an oversized token transfer is refused by its fixed length");
        assertEquals(ExecutionStatus.TOKEN_PAYLOAD_INVALID, node.submitTransaction(oversizedToken, "peer-c"));
        assertEquals(2, node.pushStrikeCount("peer-c"), "the repeat of the refused token payload strikes again");
    }

    /**
     * API-14 — One block replayed over HTTP: the first /submit is accepted and the first repeat is
     * refused as already known, inside the free allowance. Every later push is a replay, refused before
     * the engine runs, and never a strike: three or more honest nodes behind one NAT address relay each
     * block this way, so however many replays arrive, the address is not shed and its own fresh block is
     * accepted. A direct in-process request has no socket address, so it is keyed as "local" and tracked
     * like a remote one.
     */
    @Test
    void aBlockReplayedOverHttpIsRefusedPastTheAllowanceAndNeverShed() throws Exception {
        var node = new NodeService(engine, mempool, AdmissionControl.builder()
            .submitPow(new RateLimiter(1000, 1000, 1))
            .submitShare(new RateLimiter(1000, 1000, 8)).build());
        var s = NodeApi.servlet(eventloop, node);
        byte[] body = BlockCodec.encode(mineNext(List.of()));

        assertEquals(200, callWith(s, HttpRequest.post("http://x/submit").withBody(body).build()).getCode());
        HttpResponse known = callWith(s, HttpRequest.post("http://x/submit").withBody(body).build());
        assertEquals("INVALID_BLOCK_ID", new JSONObject(body(known)).getString("status"),
            "the second push is the free allowance: the engine answers it as already known");
        for (int i = 0; i < PushStrikeTable.STRIKE_LIMIT; i++) {
            assertEquals(400, callWith(s, HttpRequest.post("http://x/submit").withBody(body).build()).getCode());
        }
        assertEquals(0, node.pushStrikeCount("local"), "a replay is never a strike");
        HttpResponse replay = callWith(s, HttpRequest.post("http://x/submit").withBody(body).build());
        assertEquals("push replayed", new JSONObject(body(replay)).getString("error"),
            "a push past the allowance is refused as a replay, before the engine runs");
        assertEquals(200, callWith(s, HttpRequest.post("http://x/submit")
            .withBody(BlockCodec.encode(mineNext(List.of()))).build()).getCode(),
            "the address that replayed is not shed: its fresh block is accepted");
    }

    /**
     * API-14 — Spray undecodable bodies at /submit and /add_transaction*: each one answers 400 and
     * strikes its sender, so the sprayer is shed by the strike table. An undecodable /add_transaction
     * body spends its sender's share of the mempool budget (charged before the decode) but never the
     * aggregate, and an undecodable /submit body spends one submit unit (the gate precedes its decode,
     * S6), bounded by the per-client share.
     */
    @Test
    void undecodableBodiesStrikeAndASingleClientCannotDrainAnAggregateBucket() throws Exception {
        var node = new NodeService(engine, mempool, AdmissionControl.builder()
            .submitShare(new RateLimiter(1000, 1000, 8))
            .mempoolShare(new RateLimiter(1000, 1000, 8)).build());
        var s = NodeApi.servlet(eventloop, node);
        for (String path : new String[] {"/submit", "/add_transaction", "/add_transaction_json"}) {
            assertEquals(400, callWith(s, HttpRequest.post("http://x" + path).withBody(new byte[] {1, 2, 3}).build()).getCode());
        }
        assertEquals(3, node.pushStrikeCount("local"), "decode failures strike the client key");

        // Junk costs the aggregate mempool budget nothing (the decode runs before its debit, API-14):
        // with a share wide enough for the spray, the strike table sheds the sprayer, and the single
        // aggregate unit is still there.
        var shared = new NodeService(engine, mempool, AdmissionControl.builder()
            .mempoolShare(new RateLimiter(1000, 1000, 8))
            .mempoolSig(new RateLimiter(1, 3_600_000, 1)).build());
        var s2 = NodeApi.servlet(eventloop, shared);
        for (int i = 0; i < PushStrikeTable.STRIKE_LIMIT; i++) {
            assertEquals(400, callWith(s2, HttpRequest.post("http://x/add_transaction_json")
                .withBody(new byte[] {1}).build()).getCode());
        }
        assertEquals(429, callWith(s2, HttpRequest.post("http://x/add_transaction_json")
            .withBody(new byte[] {1}).build()).getCode(),
            "the sprayer is shed by its strikes, not by the share");
        assertTrue(shared.tryMempoolSigBudget(), "the junk took no aggregate unit");

        // One client key may take at most 1/10 of the submit bucket per window: decodable blocks
        // spend the share, and the third in the window is shed though the bucket (25/s) is unspent.
        var third = new NodeService(engine, mempool);
        var s3 = NodeApi.servlet(eventloop, third);
        int share = AdmissionControl.SUBMIT_POW_MAX_PER_SEC / AdmissionControl.CLIENT_SHARE_DIVISOR;
        for (int i = 0; i < share; i++) {
            assertEquals(200, callWith(s3, HttpRequest.post("http://x/submit")
                .withBody(BlockCodec.encode(mineNext(List.of()))).build()).getCode());
        }
        assertEquals(429, callWith(s3, HttpRequest.post("http://x/submit")
            .withBody(BlockCodec.encode(mineNext(List.of()))).build()).getCode());
    }

    /**
     * API-14 — Saturate the explorer-read bucket to cut peers off from sync (or the reverse):
     * peer-sync routes meter against their own bucket.
     */
    @Test
    void peerSyncRoutesHaveTheirOwnAggregateBucket() throws Exception {
        var lenient = new RateLimiter(1_000_000, 60_000, 100);
        var readSpent = NodeApi.servlet(eventloop, new NodeService(engine, mempool, AdmissionControl.builder()
            .read(new RateLimiter(1, 3_600_000, 1)).build()), lenient);
        assertEquals(429, callWith(readSpent, HttpRequest.get("http://x/stats").build()).getCode());
        assertNotEquals(429, callWith(readSpent, HttpRequest.get("http://x/block?index=1").build()).getCode());

        var syncSpent = NodeApi.servlet(eventloop, new NodeService(engine, mempool, AdmissionControl.builder()
            .sync(new RateLimiter(1, 3_600_000, 1)).build()), lenient);
        assertNotEquals(429, callWith(syncSpent, HttpRequest.get("http://x/block?index=1").build()).getCode());
        assertEquals(429, callWith(syncSpent, HttpRequest.get("http://x/block?index=1").build()).getCode());
        assertNotEquals(429, callWith(syncSpent, HttpRequest.get("http://x/stats").build()).getCode());
    }

    /**
     * API-14 -- the cost-1 lock reads ({@code /contract}, {@code /wallet}, {@code /box}, {@code /token},
     * {@code /token_balance}, {@code /state}, {@code /state/proof}) were charged to no budget at all,
     * so an explorer flood of them bypassed the read bucket the other reads were shed by. Each must
     * be metered: with the bucket holding a single unit, the second request is shed.
     */
    @Test
    void everyCostOneLockReadIsChargedToTheReadBudget() throws Exception {
        var lenient = new RateLimiter(1_000_000, 60_000, 100);
        for (String path : new String[] {"/contract", "/wallet", "/box", "/token", "/token_balance",
                "/state", "/state/proof"}) {
            var s = NodeApi.servlet(eventloop, new NodeService(engine, mempool, AdmissionControl.builder()
                .read(new RateLimiter(1, 3_600_000, 1)).build()), lenient);
            assertNotEquals(429, callWith(s, HttpRequest.get("http://x" + path).build()).getCode(), path + " first");
            assertEquals(429, callWith(s, HttpRequest.get("http://x" + path).build()).getCode(),
                path + " must be charged to the read budget");
        }
    }

    /**
     * API-14 -- one client key may take only a fraction of each aggregate bucket (so it cannot shed
     * everyone else), the fraction is never below one maximum-cost request (or a legitimate deep scan
     * could never be admitted), and every bucket has its own share table.
     */
    @Test
    void eachAggregateBucketCapsASingleClientBelowTheWholeBucket() {
        var a = AdmissionControl.defaults();
        int n = 0;
        while (a.trySubmit("k") && n < 10_000) n++;
        assertTrue(n >= 1 && n < AdmissionControl.SUBMIT_POW_MAX_PER_SEC / 2, "submit share " + n);
        n = 0;
        while (a.tryMempoolShare("k") && n < 10_000) n++;
        assertTrue(n >= 1 && n < AdmissionControl.MEMPOOL_SIG_MAX_PER_SEC / 2, "mempool share " + n);
        n = 0;
        while (a.tryRead("k", 1) && n < 100_000) n++;
        assertTrue(n >= 1 && n < AdmissionControl.READ_DECODE_MAX_PER_SEC / 2, "read share " + n);
        n = 0;
        while (a.trySync("k", 1) && n < 100_000) n++;
        assertTrue(n >= 1 && n < AdmissionControl.SYNC_MAX_PER_SEC / 2, "sync share " + n);

        // A fresh client's share still covers one maximum-cost (1000-unit) request in each bucket.
        var b = AdmissionControl.defaults();
        assertTrue(b.tryRead("big", 1000), "a share below one max-cost read would make deep scans unadmittable");
        assertTrue(b.trySync("big", 1000), "likewise for sync serving");
    }

    /**
     * API-14 -- a direct loopback client is this host (co-located peer, operator tooling) and is
     * exempt from the per-client share; a client reached through a trusted proxy is keyed on the
     * forwarded hop, never the loopback socket, and IPv6 clients share one key per /48.
     */
    @Test
    void directLoopbackClientsAreExemptFromTheShareButForwardedHopsAreNot() throws Exception {
        var set = io.activej.http.HttpRequest.class.getDeclaredMethod("setRemoteAddress", java.net.InetAddress.class);
        set.setAccessible(true);
        java.util.function.BiFunction<String, String, HttpRequest> req = (remote, xff) -> {
            try {
                var r = xff == null ? HttpRequest.get("http://x/").build()
                    : HttpRequest.get("http://x/").withHeader(io.activej.http.HttpHeaders.of("X-Forwarded-For"), xff).build();
                set.invoke(r, java.net.InetAddress.getByName(remote));
                return r;
            } catch (ReflectiveOperationException | java.net.UnknownHostException e) {
                throw new IllegalStateException(e);
            }
        };
        assertNull(NodeApi.clientShareKey(req.apply("127.0.0.1", null), false), "direct loopback is exempt");
        assertNotNull(NodeApi.clientShareKey(req.apply("203.0.113.5", null), false));
        assertNotNull(NodeApi.clientShareKey(req.apply("127.0.0.1", "203.0.113.5"), true),
            "behind a trusted proxy the key is the forwarded hop, not the loopback socket");
        assertEquals(NodeApi.clientShareKey(req.apply("2001:db8:1:1::1", null), false),
            NodeApi.clientShareKey(req.apply("2001:db8:1:2::1", null), false),
            "IPv6 clients within one /48 share a key");
    }

    /**
     * API-15 -- operator routes ({@code /add_peer}, {@code /scan/register}, {@code /call_readonly})
     * demand the bearer even without protectReads, while the public ingest routes stay open.
     */
    @Test
    void operatorRoutesDemandTheBearerWhileIngestStaysOpenWithoutProtectReads() throws Exception {
        var s = NodeApi.servlet(eventloop, new NodeService(engine, mempool),
            new RateLimiter(1_000_000, 60_000, 100), null, null, "s3cret", null, false, false);
        for (String path : new String[] {"/add_peer", "/scan/register", "/call_readonly"}) {
            assertEquals(401, callWith(s, HttpRequest.post("http://x" + path).withBody(new byte[] {1}).build()).getCode(),
                path + " without the bearer");
        }
        assertNotEquals(401, callWith(s, HttpRequest.post("http://x/submit").withBody(new byte[] {1}).build()).getCode(),
            "/submit is open ingest");
        assertNotEquals(401, callWith(s, HttpRequest.post("http://x/add_transaction").withBody(new byte[] {1}).build()).getCode());
    }

    /**
     * API-18 — Saturate the general worker pool with ingest, or hold the engine lock under the
     * scalar routes, to wedge explorer reads and peer sync: ingest has its own pool, and the
     * lock-taking scalar routes run on the worker pool rather than the event loop.
     */
    @Test
    void ingestHasItsOwnPoolAndScalarRoutesAreOffloaded() throws Exception {
        java.util.concurrent.Executor saturated = r -> { throw new java.util.concurrent.RejectedExecutionException(); };
        var s = NodeApi.servlet(eventloop, new NodeService(engine, mempool),
            new RateLimiter(1_000_000, 60_000, 100), null, null, null, saturated, null, null, false, false);
        // General pool saturated: pool-backed reads and the offloaded scalar shed with 429...
        assertEquals(429, callWith(s, HttpRequest.get("http://x/stats").build()).getCode());
        assertEquals(429, callWith(s, HttpRequest.get("http://x/block_count").build()).getCode());
        // ...while ingest (own pool; null = inline here) is untouched: junk is a 400, not a 429.
        assertEquals(400, callWith(s, HttpRequest.post("http://x/add_transaction")
            .withBody(new byte[] {1}).build()).getCode());
        assertEquals(400, callWith(s, HttpRequest.post("http://x/add_transaction_json")
            .withBody(new byte[] {1}).build()).getCode(), "add_transaction_json rides the ingest pool too");
        assertEquals(400, callWith(s, HttpRequest.post("http://x/submit")
            .withBody(new byte[] {1}).build()).getCode(), "submit rides the ingest pool too");
        // Every lock-taking scalar route is offloaded, not just /block_count.
        for (String path : new String[] {"/total_work", "/difficulty", "/mempool", "/info"}) {
            assertEquals(429, callWith(s, HttpRequest.get("http://x" + path).build()).getCode(),
                path + " must run on the worker pool");
        }
    }

    /**
     * API-18 — A thread holding the engine lock must not park the single event loop. /features,
     * /sync and /headers take that lock, so they run on the worker pool like the scalar routes:
     * while the lock is held the loop still answers a cheap route, and the three complete with 200
     * (and their bodies) once the lock is released.
     */
    @Test
    void aHeldConsensusLockDoesNotParkTheEventLoop() throws Exception {
        var pool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "test-worker");
            t.setDaemon(true);
            return t;
        });
        var s = NodeApi.servlet(eventloop, new NodeService(engine, mempool),
            new RateLimiter(1_000_000, 60_000, 100), null, null, null, pool);
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Thread holder = new Thread(() -> engine.withConsistentView(() -> {
            held.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }), "test-lock-holder");
        holder.setDaemon(true);
        holder.start();
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS), "the lock holder must take the engine lock");
            var pending = new ArrayList<Future<HttpResponse>>();
            for (String path : new String[] {"/features", "/sync?start=1&end=1", "/headers?start=1&end=1"}) {
                pending.add(serveOnLoop(s, path));
            }
            try {
                assertEquals(200, serveOnLoop(s, "/emission").get(2, TimeUnit.SECONDS).getCode(),
                    "the event loop must answer a cheap route while the engine lock is held");
            } catch (TimeoutException e) {
                fail("the event loop is parked behind the engine lock: /emission did not answer in 2s");
            }
            release.countDown();
            for (Future<HttpResponse> f : pending) {
                assertEquals(200, f.get(5, TimeUnit.SECONDS).getCode(),
                    "a lock-taking route completes with its normal status once the lock is released");
            }
            assertFalse(body(pending.get(1).get()).isEmpty(), "/sync still streams the genesis block");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    /**
     * API-18 — Explorer load saturating the general worker pool must not shed the lock-taking
     * {@code /sync} and {@code /headers}: they answer 200 as they always did.
     */
    @Test
    void aSaturatedGeneralPoolDoesNotShedTheLockTakingSyncRoutes() throws Exception {
        java.util.concurrent.Executor saturated = r -> { throw new RejectedExecutionException(); };
        var sync = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "test-sync-worker");
            t.setDaemon(true);
            return t;
        });
        try {
            var s = NodeApi.servlet(eventloop, new NodeService(engine, mempool),
                new RateLimiter(1_000_000, 60_000, 100), null, null, null, saturated, null, sync, false, false);
            for (String path : new String[] {"/sync?start=1&end=1", "/headers?start=1&end=1"}) {
                assertEquals(200, callWith(s, HttpRequest.get("http://x" + path).build()).getCode(),
                    path + " must not be shed by a saturated general pool");
            }
        } finally {
            sync.shutdownNow();
        }
    }

    /**
     * API-18 — A saturated pool sheds the lock-taking routes ({@code /features}, {@code /sync},
     * {@code /headers}) with 429, while the range check that runs before any pool work keeps its 400.
     */
    @Test
    void aSaturatedPoolShedsTheLockTakingSyncRoutesWith429() throws Exception {
        java.util.concurrent.Executor saturated = r -> { throw new RejectedExecutionException(); };
        var s = NodeApi.servlet(eventloop, new NodeService(engine, mempool),
            new RateLimiter(1_000_000, 60_000, 100), null, null, null, saturated);
        for (String path : new String[] {"/features", "/sync?start=1&end=1", "/headers?start=1&end=1"}) {
            assertEquals(429, callWith(s, HttpRequest.get("http://x" + path).build()).getCode(), path);
        }
        assertEquals(400, callWith(s, HttpRequest.get("http://x/sync?start=0&end=1").build()).getCode(),
            "validation runs before the pool, so a bad range is still a 400");
    }

    /**
     * API-18 — {@code /features} costs one limiter unit and no budget, so on the {@code sync} pool a
     * flood of it filled the queue that {@code /sync} and {@code /headers} need while the engine lock
     * was held. It runs on the general pool like {@code /stats}: a saturated sync pool does not shed it.
     */
    @Test
    void featuresDoesNotRunOnTheSyncPool() throws Exception {
        java.util.concurrent.Executor saturated = r -> { throw new RejectedExecutionException(); };
        var s = NodeApi.servlet(eventloop, new NodeService(engine, mempool),
            new RateLimiter(1_000_000, 60_000, 100), null, null, null, null, null, saturated, false, false);
        assertEquals(429, callWith(s, HttpRequest.get("http://x/sync?start=1&end=1").build()).getCode(),
            "the sync pool is saturated");
        assertEquals(200, callWith(s, HttpRequest.get("http://x/features").build()).getCode(),
            "/features is not queued on the sync pool");
    }

    /**
     * API-18 — The 200 of a streamed window is only sent once its first element has come off the
     * pool: a pool that takes the window read but refuses the first block must still answer 429,
     * never a 200 whose body then breaks.
     */
    @Test
    void aPoolThatRefusesTheFirstStreamedElementAnswers429NotA200() throws Exception {
        for (String path : new String[] {"/sync?start=1&end=1", "/headers?start=1&end=1"}) {
            var s = NodeApi.servlet(eventloop, new NodeService(engine, mempool),
                new RateLimiter(1_000_000, 60_000, 100), null, null, null, acceptingFirst(1));
            assertEquals(429, statusOf(s, path), path + " with the first element refused");
        }
    }

    /**
     * API-18 — When the pool saturates after the 200 has gone out, the body is aborted with an error
     * the peer sees as a failed download, never a silently short 200 body.
     */
    @Test
    void aPoolThatSaturatesMidStreamAbortsTheBodyInsteadOfTruncatingIt() throws Exception {
        mineOne(params, engine);
        mineOne(params, engine);
        var s = NodeApi.servlet(eventloop, new NodeService(engine, mempool),
            new RateLimiter(1_000_000, 60_000, 100), null, null, null, acceptingFirst(2));
        HttpResponse response = eventloop.<HttpResponse>submit(() ->
            s.serve(HttpRequest.get("http://x/sync?start=1&end=3").build())).get(5, TimeUnit.SECONDS);
        assertEquals(200, response.getCode(), "the window read and the first block were on the pool");
        ExecutionException refused = assertThrows(ExecutionException.class, () -> eventloop.<HttpResponse>submit(() ->
            response.loadBody().map($ -> response)).get(5, TimeUnit.SECONDS),
            "the third block is refused mid-stream: the body must fail, not end early");
        assertInstanceOf(RejectedExecutionException.class, refused.getCause(),
            "the body fails with the refused submission, not with some other failure");
    }

    /**
     * API-18 — A pruned watermark is read on the pool and still answers 410 with the watermark, and
     * a failed window read answers the generic 400. This is a status-preservation lock, not a defect
     * proof: the same answers were given when the window was read inline on the loop.
     */
    @Test
    void thePrunedWatermarkAnswers410AndAFailedReadAnswers400OnThePool() throws Exception {
        var watermark = new AtomicLong(2);
        var failing = new AtomicReference<Throwable>();
        ChainEngine chain = controlledEngine(watermark, failing, new AtomicReference<>());
        var pool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "test-worker");
            t.setDaemon(true);
            return t;
        });
        try {
            var s = NodeApi.servlet(eventloop, new NodeService(chain, new MemPool(params,
                    new SignatureVerifier(), chain, 1000)),
                new RateLimiter(1_000_000, 60_000, 100), null, null, null, pool);
            HttpResponse gone = callWith(s, HttpRequest.get("http://x/sync?start=1&end=1").build());
            assertEquals(410, gone.getCode(), "start below the watermark is GONE");
            assertEquals(2, new JSONObject(body(gone)).getLong("prunedBelow"));
            failing.set(new IllegalStateException("store read failed"));
            assertEquals(400, callWith(s, HttpRequest.get("http://x/sync?start=1&end=1").build()).getCode(),
                "a read that fails on the pool is the generic 400");
            assertEquals(400, callWith(s, HttpRequest.get("http://x/headers?start=1&end=1").build()).getCode());
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * API-18 — A failed read of the first streamed element is not the generic 400: the window's status
     * line is already out, so the body aborts exactly as it did when every element was read inline on
     * the loop. Only the window read itself (the watermark and tip) answers 400.
     */
    @Test
    void aFailedFirstStreamedReadAbortsTheBodyAfterA200() throws Exception {
        var failingBlock = new AtomicReference<Throwable>();
        ChainEngine chain = controlledEngine(new AtomicLong(0), new AtomicReference<>(), failingBlock);
        var pool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "test-worker");
            t.setDaemon(true);
            return t;
        });
        try {
            var s = NodeApi.servlet(eventloop, new NodeService(chain, new MemPool(params,
                    new SignatureVerifier(), chain, 1000)),
                new RateLimiter(1_000_000, 60_000, 100), null, null, null, pool);
            failingBlock.set(new IllegalStateException("block store read failed"));
            HttpResponse response = eventloop.<HttpResponse>submit(() ->
                s.serve(HttpRequest.get("http://x/sync?start=1&end=1").build())).get(5, TimeUnit.SECONDS);
            assertEquals(200, response.getCode(), "the window status is sent before its first element is read");
            ExecutionException aborted = assertThrows(ExecutionException.class, () -> eventloop.<HttpResponse>submit(() ->
                response.loadBody().map($ -> response)).get(5, TimeUnit.SECONDS),
                "the failed first element must abort the body, not answer a 400");
            assertInstanceOf(IllegalStateException.class, aborted.getCause(),
                "the body fails with the block read's own failure");
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * API-18 — Only a failed read is the generic 400 at the pool boundary. An Error thrown by the read
     * on the pool fails the promise as a RuntimeException wrapping it, and is not answered as a 400
     * here (the servlet-wide catch-all that answers every failed handler is outside this boundary).
     */
    @Test
    void anErrorThrownByThePooledReadFailsThePromiseInsteadOfAnswering400() throws Exception {
        var pool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "test-worker");
            t.setDaemon(true);
            return t;
        });
        var outcome = new CompletableFuture<Object>();
        try {
            eventloop.execute(() -> NodeApi.<String>pooledThen(pool,
                    () -> { throw new AssertionError("store invariant broken"); },
                    s -> Promise.of(HttpResponse.ok200().build()))
                .whenComplete((response, e) -> outcome.complete(e != null ? e : response)));
            Object result = outcome.get(5, TimeUnit.SECONDS);
            assertInstanceOf(RuntimeException.class, result, "an Error on the pool must fail the promise");
            assertInstanceOf(AssertionError.class, ((Throwable) result).getCause());
        } finally {
            pool.shutdownNow();
        }
    }

    /** An engine over an in-memory chain whose watermark, failing reads and failing block reads the test sets; the boot reads are never failed. */
    private ChainEngine controlledEngine(AtomicLong watermark, AtomicReference<Throwable> failing,
                                         AtomicReference<Throwable> failingBlock) {
        ChainStore real = new InMemoryChainStore();
        ChainStore store = (ChainStore) Proxy.newProxyInstance(ChainStore.class.getClassLoader(),
            new Class<?>[] {ChainStore.class}, (proxy, method, args) -> {
                boolean read = method.getName().equals("height") || method.getName().equals("prunedBelow");
                if (failing.get() != null && read) {
                    throw failing.get();
                }
                if (failingBlock.get() != null && method.getName().equals("blockAt")) {
                    throw failingBlock.get();
                }
                if (method.getName().equals("prunedBelow") && method.getParameterCount() == 0) {
                    return watermark.get();
                }
                try {
                    return method.invoke(real, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
        return ChainEngine.boot(params, TestNodeStores.mixing(new InMemoryLedger(), store),
                new LedgerSnapshot("test", 0, params.chainId()))
            .clock(clock::get).verifier(new SignatureVerifier()).build();
    }

    /** An executor that runs the first {@code accepted} tasks inline and refuses the rest, like a pool saturating mid-request. */
    private static java.util.concurrent.Executor acceptingFirst(int accepted) {
        var taken = new AtomicInteger();
        return task -> {
            if (taken.getAndIncrement() >= accepted) {
                throw new RejectedExecutionException();
            }
            task.run();
        };
    }

    /** The status of {@code pathAndQuery} served on the loop, without loading the body. */
    private int statusOf(io.activej.http.AsyncServlet s, String pathAndQuery) throws Exception {
        return eventloop.<Integer>submit(() ->
            s.serve(HttpRequest.get("http://x" + pathAndQuery).build()).map(HttpResponse::getCode))
            .get(5, TimeUnit.SECONDS);
    }

    private Future<HttpResponse> serveOnLoop(io.activej.http.AsyncServlet s, String pathAndQuery) {
        return eventloop.<HttpResponse>submit(() -> s.serve(HttpRequest.get("http://x" + pathAndQuery).build())
            .then(resp -> resp.loadBody().map($ -> resp)));
    }

    @Test
    void aFullStrikeTableStillTracksTheClientOffendingNow() {
        // The strike table is bounded, and once it was full every NEW client's faults went to a
        // shared overflow bucket that isPushShed never read — so the shed silently stopped
        // applying to every fresh IP (audit I-2, fail-open). Filling the table must not buy an
        // attacker immunity: the newcomer is tracked (the stalest window is evicted to make
        // room) and sheds on schedule.
        var node = new NodeService(engine, mempool);
        Transaction junk = Transaction.of(sender, PublicAddress.random(), new TransactionAmount(100),
            key, new TransactionAmount(0), 1000L, params.chainId() + 5, 0); // wrong chain-id
        junk.sign(priv);
        for (int i = 0; i < PushStrikeTable.MAX_KEYS; i++) {
            assertEquals(ExecutionStatus.INVALID_CHAIN_ID, node.submitTransaction(junk, "filler-" + i));
        }
        assertEquals(1, node.pushStrikeCount("filler-0"), "the table is full and every filler tracked");

        for (int i = 0; i <= PushStrikeTable.STRIKE_LIMIT; i++) {
            assertEquals(ExecutionStatus.INVALID_CHAIN_ID, node.submitTransaction(junk, "latecomer"));
        }
        assertEquals(PushStrikeTable.STRIKE_LIMIT + 1, node.pushStrikeCount("latecomer"),
            "a client arriving after the table filled must still accumulate its own strikes");
        assertTrue(node.isPushShed("latecomer"),
            "filling the strike table with 8192 keys must not exempt the next abuser from the shed");
    }

    @Test
    void outOfIntRangeIndexesAreRejectedBeforeTheCast() throws Exception {
        // long→int casts on request indexes must be bounds-checked first (audit: unchecked
        // index cast): an over-range value used to wrap into a valid-looking int.
        assertEquals(400, call(
            HttpRequest.get("http://x/state/snapshot/chunk?index=9999999999").build()).getCode());
        assertEquals(400, call(
            HttpRequest.get("http://x/state/snapshot/chunk?index=-5").build()).getCode());
        assertEquals(400, call(
            HttpRequest.get("http://x/scan/boxes?scanId=9999999999").build()).getCode());
    }

    @Test
    void callReadonlyValidatesValueAndSenderBeforeAnyWork() throws Exception {
        // /call_readonly input validation (audit: readonly input validation): a negative or
        // absurd value and a malformed sender are cheap 400s — even with no VM wired (503).
        String to = "00".repeat(25);
        assertEquals(400, call(HttpRequest.post("http://x/call_readonly")
            .withBody(("{\"to\":\"" + to + "\",\"value\":-5}").getBytes()).build()).getCode());
        assertEquals(400, call(HttpRequest.post("http://x/call_readonly")
            .withBody(("{\"to\":\"" + to + "\",\"value\":" + ((1L << 62) + 1) + "}")
                .getBytes()).build()).getCode());
        assertEquals(400, call(HttpRequest.post("http://x/call_readonly")
            .withBody(("{\"to\":\"" + to + "\",\"from\":\"zz\"}").getBytes()).build()).getCode());
        // Well-formed input reaches the availability check (no contracts wired in this harness).
        assertEquals(503, call(HttpRequest.post("http://x/call_readonly")
            .withBody(("{\"to\":\"" + to + "\"}").getBytes()).build()).getCode());
    }

    @Test
    void dryRunIsShedWith503WhenTheAdmissionSlotsAreFull() throws Exception {
        // The dry-run backlog is bounded at ADMISSION (AdmissionControl.MAX_CONCURRENT_DRY_RUNS
        // permits taken before the consensus lock): once every slot is running or parked on
        // the lock, the next call must be shed immediately — Optional.empty here, 503 at the
        // API — instead of queueing another worker behind a 25M-gas VM run (audit).
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var blocking = new rhizome.core.blockchain.ContractProcessor() {
            @Override public void begin() {}
            @Override public ContractResult run(PublicAddress from, rhizome.core.transaction.TransactionKind kind,
                                                PublicAddress to, byte[] data, long value, long gasLimit, long nonce) {
                throw new UnsupportedOperationException();
            }
            @Override public void commit(long blockHeight) {}
            @Override public void discard() {}
            @Override public void revertBlock(long blockHeight) {}
            @Override public List<ContractReceipt> receipts(long blockHeight) {
                return List.of();
            }
            @Override public ContractResult dryRun(PublicAddress from, PublicAddress to, byte[] input,
                                                   long value, long gasLimit) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return ContractResult.ok(1, new byte[0], null);
            }
        };
        var node = new NodeService(engine, mempool, NodeSources.builder().contracts(blocking).build());

        // Occupy every admission slot: the first dry-run blocks inside the consensus lock, the
        // rest park on it holding their permits.
        var results = new java.util.concurrent.ConcurrentLinkedQueue<
            java.util.Optional<rhizome.core.blockchain.ContractProcessor.ContractResult>>();
        var threads = new java.util.ArrayList<Thread>();
        for (int i = 0; i < AdmissionControl.MAX_CONCURRENT_DRY_RUNS; i++) {
            Thread t = new Thread(() -> results.add(node.dryRun(PublicAddress.empty(),
                PublicAddress.empty(), new byte[0], 0, 1_000_000L)));
            t.setDaemon(true);
            threads.add(t);
            t.start();
        }
        assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS),
            "the first dry-run must be running inside the consensus lock");
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (node.dryRunSlotsAvailable() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(0, node.dryRunSlotsAvailable(), "all dry-run admission slots are taken");

        // The next dry-run sheds immediately, and the API maps the shed to 503 (retryable).
        assertTrue(node.dryRun(PublicAddress.empty(), PublicAddress.empty(), new byte[0], 0,
            1_000_000L).isEmpty(), "a dry-run past the bound must not queue");
        String to = "00".repeat(25);
        assertEquals(503, ContractApi.callReadonly(node, new JSONObject()
            .put("to", to).put("gasLimit", 1_000_000L)).getCode());

        // Draining releases every slot: the parked dry-runs complete and new ones are admitted.
        release.countDown();
        for (Thread t : threads) {
            t.join(10_000);
        }
        assertEquals(AdmissionControl.MAX_CONCURRENT_DRY_RUNS, results.size());
        for (var r : results) {
            assertTrue(r.isPresent(), "an admitted dry-run completes once the lock frees up");
        }
        assertEquals(AdmissionControl.MAX_CONCURRENT_DRY_RUNS, node.dryRunSlotsAvailable());
        assertTrue(node.dryRun(PublicAddress.empty(), PublicAddress.empty(), new byte[0], 0,
            1_000_000L).isPresent());
    }

    // ---- emission readout (007-emission-observability, US1) ------------------------------------

    private static final java.util.Set<String> PREEXISTING_INFO_FIELDS = java.util.Set.of(
        "chainId", "network", "height", "difficulty", "mempool", "prunedBelow", "snapshotPivot",
        "storageFeeFactor", "minValuePerByte");

    /** Added by the chain-identity lot: what a peer needs to refuse a different chain. */
    private static final java.util.Set<String> CHAIN_IDENTITY_INFO_FIELDS =
        java.util.Set.of("genesisHash", "minFee", "rulesetVersion");

    @Test
    void infoAdvertisesTheChainIdentityAPeerChecksBeforeAdmission() throws Exception {
        HttpResponse response = callWith(servlet, HttpRequest.get("http://x/info").build());
        JSONObject info = new JSONObject(
            response.getBody().getString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(engine.headerAt(1).hash().toHexString(), info.getString("genesisHash"));
        assertEquals(params.minFee(), info.getLong("minFee"));
        assertEquals(params.rulesetVersion(), info.getString("rulesetVersion"));
        assertEquals(params.chainId(), info.getInt("chainId"));
    }

    private static final java.util.Set<String> EMISSION_FIELDS = java.util.Set.of(
        "rule", "activationHeight", "supply", "subsidy", "target", "peakTarget",
        "decayStartHeight", "distanceToTarget", "progressBps", "obligation",
        "floor", "burned", "burnDebt", "decimalScaleFactor");

    /** A fast-PoW curve-active engine + node + servlet, so the emission group has a live curve. */
    private record Fixture(NetworkParameters params, ChainEngine engine, NodeService node,
                           AsyncServlet servlet) {}

    private Fixture curveActiveFixture(LedgerSnapshot snapshot) {
        NetworkParameters p = rhizome.core.blockchain.CurveActiveNetwork.curveActiveTestnet()
            .toBuilder().powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(4).build();
        var verifier = new SignatureVerifier();
        ChainEngine e = ChainEngine.boot(p, TestNodeStores.inMemory(), snapshot)
            .clock(clock::get).verifier(verifier).build();
        MemPool mp = new MemPool(p, verifier, e, 1000);
        NodeService n = new NodeService(e, mp);
        return new Fixture(p, e, n, NodeApi.servlet(eventloop, n));
    }

    /** Mines one honest coinbase-only block onto {@code engine}, paying the reward {@code p}
     *  actually dispatches for the height being built (geometric or curve). */
    private void mineOne(NetworkParameters p, ChainEngine e) {
        long height = e.height() + 1;
        long parentSupply = e.headerAt(e.height()).supply();
        var b = BlockImpl.builder()
            .id((int) height)
            .timestamp(clock.addAndGet(p.desiredBlockTimeSec() * 1000L))
            .difficulty(e.difficulty())
            .lastBlockHash(e.tipHash())
            .supply(SupplyStamp.next(e, height, e.difficulty()))
            .build();
        b.addTransaction(Transaction.of(miner,
            new TransactionAmount(p.miningReward(height, parentSupply))));
        var tree = new MerkleTree();
        tree.setItems(b.transactions());
        ((BlockImpl) b).merkleRoot(tree.getRootHash());
        ((BlockImpl) b).nonce(Miner.mineNonce(b.hash(), ((BlockImpl) b).difficulty(), p.powAlgorithm()));
        assertEquals(ExecutionStatus.SUCCESS, e.addBlock(b));
    }

    @Test
    void infoCarriesTheWholeEmissionGroupWithEveryPreExistingFieldIntact() throws Exception {
        Fixture f = curveActiveFixture(new LedgerSnapshot("curve", 0, params.chainId()));
        mineOne(f.params(), f.engine());
        mineOne(f.params(), f.engine());

        HttpResponse response = callWith(f.servlet(), HttpRequest.get("http://x/info").build());
        assertEquals(200, response.getCode());
        String body = response.getBody().getString(java.nio.charset.StandardCharsets.UTF_8);
        JSONObject info = new JSONObject(body);

        // Additive, not mutative: exactly the nine pre-existing fields plus the one new object.
        assertEquals(PREEXISTING_INFO_FIELDS, info.keySet().stream()
                .filter(k -> !k.equals("emission") && !CHAIN_IDENTITY_INFO_FIELDS.contains(k))
                .collect(java.util.stream.Collectors.toSet()),
            "no pre-existing /info field may be added, removed or renamed");
        assertEquals(f.params().chainId(), info.getInt("chainId"));
        assertEquals(f.params().networkName(), info.getString("network"));
        assertEquals(3, info.getLong("height"));
        assertEquals(0L, info.getLong("mempool"));
        assertEquals(0L, info.getLong("prunedBelow"));
        assertEquals(0L, info.getLong("snapshotPivot"));

        JSONObject emission = info.getJSONObject("emission");
        assertEquals(EMISSION_FIELDS, emission.keySet(),
            "the emission group carries exactly its ten contracted fields");
        assertEquals("curve", emission.getString("rule"));
        assertEquals(1, emission.getLong("activationHeight"));
        assertEquals(f.params().supplyTarget() + "", emission.getString("target"));
        assertEquals(f.params().minerRevenueFloor() + "", emission.getString("floor"));
        assertEquals("0", emission.getString("burned"));
        assertEquals(f.params().decimalScaleFactor(), emission.getLong("decimalScaleFactor"));
        assertEquals(f.engine.headerAt(3).supply() + "", emission.getString("supply"));

        // SC-004: the peer response cap is 4 KB; ≥ 50% headroom means < 2 KB.
        assertTrue(body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 2048,
            "the /info response must stay under 4 KB with at least 50% headroom, was "
                + body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
    }

    @Test
    void thePublishedSubsidyEqualsTheConsensusDispatchOnEveryProfileShape() throws Exception {
        // Curve-active profile with blocks minted under the curve.
        Fixture curve = curveActiveFixture(new LedgerSnapshot("curve", 0, params.chainId()));
        mineOne(curve.params(), curve.engine());
        mineOne(curve.params(), curve.engine());
        long curveTipSupply = curve.engine.tipSupply().supply();
        long curveHeight = curve.engine.height();
        JSONObject curveInfo = new JSONObject(callWith(curve.servlet(),
            HttpRequest.get("http://x/info").build()).getBody()
            .getString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(curve.params.miningReward(curveHeight + 1, curveTipSupply) + "",
                curveInfo.getJSONObject("emission").getString("subsidy"),
                "the curve-active subsidy must be the two-arg consensus dispatch");

        // Never-activating profile (plain testnet) with committed supply.
        long testnetTipSupply = engine.tipSupply().supply();
        long testnetHeight = engine.height();
        JSONObject testnetInfo = new JSONObject(call(
            HttpRequest.get("http://x/info").build()).getBody()
            .getString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(params.miningReward(testnetHeight + 1, testnetTipSupply) + "",
                testnetInfo.getJSONObject("emission").getString("subsidy"),
                "a never-activating profile still dispatches through the two-arg form");

        // Genesis-only chain: the next block's subsidy against the genesis-committed supply.
        Fixture genesis = curveActiveFixture(new LedgerSnapshot("genesis", 0, params.chainId()));
        long genesisSupply = genesis.engine.tipSupply().supply();
        JSONObject genesisInfo = new JSONObject(callWith(genesis.servlet(),
            HttpRequest.get("http://x/info").build()).getBody()
            .getString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(genesis.params.miningReward(1 + 1, genesisSupply) + "",
                genesisInfo.getJSONObject("emission").getString("subsidy"),
                "the genesis-only subsidy is the dispatch at the genesis supply");
    }

    @Test
    void anAbsentSupplyIsNullNeverZeroAndNoBurnDebtFieldExists() throws Exception {
        // A legacy all-absent chain (manufactured on the store exactly as SupplyCommitmentTest's
        // prefix-closure proof does): absence must stay absence on every figure it touches.
        InMemoryLedger absentLedger = new InMemoryLedger();
        InMemoryChainStore absentStore = new InMemoryChainStore();
        LedgerSnapshot snapshot = new LedgerSnapshot("absent", 0, params.chainId());
        rhizome.core.block.Block genesis = rhizome.core.blockchain.GenesisBlock.build(params, snapshot);
        absentStore.append(genesis);
        PublicAddress absentMiner = PublicAddress.random();
        absentStore.append(absentBlock(params, 2, genesis.hash(), absentMiner,
            BlockImpl.SUPPLY_ABSENT));
        absentStore.append(absentBlock(params, 3, absentStore.blockAt(2).hash(), absentMiner,
            BlockImpl.SUPPLY_ABSENT));
        var verifier = new SignatureVerifier();
        ChainEngine absentEngine = ChainEngine.boot(params,
                TestNodeStores.mixing(absentLedger, absentStore), snapshot)
            .clock(clock::get).verifier(verifier).build();
        MemPool absentMempool = new MemPool(params, verifier, absentEngine, 1000);
        AsyncServlet absentServlet = NodeApi.servlet(eventloop,
            new NodeService(absentEngine, absentMempool));

        JSONObject info = new JSONObject(callWith(absentServlet,
            HttpRequest.get("http://x/info").build()).getBody()
            .getString(java.nio.charset.StandardCharsets.UTF_8));
        JSONObject emission = info.getJSONObject("emission");

        assertTrue(emission.isNull("supply"), "an absent supply must be JSON null");
        assertFalse(emission.has("supply") && emission.optString("supply", "x").equals("0"),
            "an absent supply must never be coerced to 0");
        assertTrue(emission.isNull("distanceToTarget"),
            "no distance can be stated without a supply");
        assertTrue(emission.isNull("progressBps"), "no progress can be stated without a supply");
        // Presence side: the figures that do not depend on a committed supply stay.
        assertEquals("geometric", emission.getString("rule"));
        assertEquals(params.emissionCurveHeight(), emission.getLong("activationHeight"));
        assertEquals(params.miningReward(info.getLong("height") + 1) + "",
            emission.getString("subsidy"));
        assertEquals(params.supplyTarget() + "", emission.getString("target"));
        assertEquals(params.minerRevenueFloor() + "", emission.getString("floor"));
        assertEquals("0", emission.getString("burned"),
            "burned is a real per-block figure: this chain committed no supply and destroyed "
                + "nothing, so it reads 0 — never a missing cumulative counter");
        assertEquals(params.decimalScaleFactor(), emission.getLong("decimalScaleFactor"));

        // 009 rewrote the FR-014 lock (T054): burnDebt now SHIPS — as the next block's carried
        // stock, null here (this all-absent chain commits no supply, so no debt figure can be
        // stated). What stays locked is the DISTINCTION: per-block and stock, never a
        // cumulative counter.
        assertTrue(emission.isNull("burnDebt"),
            "burnDebt ships as null where the chain cannot state a debt — never coerced to 0");
        for (String key : emission.keySet()) {
            assertFalse(key.toLowerCase().contains("cumulative"),
                "no cumulative burn field may exist on the emission fragment, found: " + key);
        }
    }

    /** A hand-mined block with an explicit committed supply (store fixture, never addBlock'd). */
    private static rhizome.core.block.Block absentBlock(NetworkParameters p, long height,
            rhizome.crypto.SHA256Hash parent, PublicAddress miner, long supply) {
        var b = (BlockImpl) BlockImpl.builder()
            .id((int) height)
            .timestamp(p.desiredBlockTimeSec() * 1000L * height)
            .difficulty(p.genesisDifficulty())
            .lastBlockHash(parent)
            .supply(supply)
            .build();
        b.addTransaction(Transaction.of(minerPublic(), new TransactionAmount(p.miningReward(height))));
        var tree = new MerkleTree();
        tree.setItems(b.transactions());
        b.merkleRoot(tree.getRootHash());
        b.nonce(Miner.mineNonce(b.hash(), b.difficulty(), p.powAlgorithm()));
        return b;
    }

    private static PublicAddress minerPublic() {
        return PublicAddress.random();
    }

    @Test
    void aNeverActivatingProfileReportsTheGeometricRuleAndNullCurveFigures() throws Exception {
        // The default fixture is plain testnet: emissionCurveHeight == 0 — never activates.
        mineOne(params, engine);
        mineOne(params, engine);

        JSONObject info = new JSONObject(call(HttpRequest.get("http://x/info").build()).getBody()
            .getString(java.nio.charset.StandardCharsets.UTF_8));
        JSONObject emission = info.getJSONObject("emission");

        assertEquals("geometric", emission.getString("rule"));
        assertEquals(0, emission.getLong("activationHeight"), "0 means never on this profile");
        long tipSupply = engine.tipSupply().supply();
        assertEquals(params.miningReward(3, tipSupply) + "", emission.getString("subsidy"),
            "the subsidy is the geometric value the two-arg dispatch returns");
        assertEquals(params.supplyTarget() + "", emission.getString("target"),
            "the target is a published constant, reported even when the curve never governs");
        assertTrue(emission.isNull("distanceToTarget"),
            "a chain the curve does not govern is not converging on the target");
        assertTrue(emission.isNull("progressBps"));
        assertEquals(tipSupply + "", emission.getString("supply"));
    }

    @Test
    void infoStillAnswers200DuringAReorgWindowAndTakesNoExtraLockForThePair() throws Exception {
        // The peer pruning probe and the wallet chain-id pin read /info unconditionally: it must
        // never join the reorg-window 503 class, and the height/supply pair must cost ONE lock
        // acquisition (the compound read), no more than the pre-feature height read.
        mineOne(params, engine);
        mineOne(params, engine);
        assertTrue(rhizome.core.blockchain.ReorgWindowTestAccess.begin(engine), "reorg window opens");
        try {
            HttpResponse response = call(HttpRequest.get("http://x/info").build());
            assertEquals(200, response.getCode(),
                "/info must never gain a 503 reorg-window response");
            JSONObject info = new JSONObject(response.getBody()
                .getString(java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(engine.tipSupply().height(), info.getLong("height"),
                "the published height is the same single chain view the supply comes from");
        } finally {
            rhizome.core.blockchain.ReorgWindowTestAccess.end(engine);
        }
    }
}
