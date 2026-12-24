package rhizome.node;

import rhizome.net.RateLimiter;

import java.nio.charset.StandardCharsets;

import io.activej.async.exception.AsyncTimeoutException;
import io.activej.bytebuf.ByteBuf;
import io.activej.bytebuf.ByteBufs;
import io.activej.csp.supplier.ChannelSupplier;
import io.activej.csp.supplier.ChannelSuppliers;
import io.activej.http.AsyncServlet;
import io.activej.http.HttpHeader;
import io.activej.http.HttpHeaders;
import io.activej.http.HttpRequest;
import io.activej.http.HttpResponse;
import io.activej.http.MalformedHttpException;
import io.activej.http.RoutingServlet;
import io.activej.promise.Promise;
import io.activej.promise.Promises;
import io.activej.promise.SettablePromise;
import io.activej.reactor.Reactor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import rhizome.core.block.Block;
import rhizome.core.block.BlockCodec;
import rhizome.core.common.Constants;
import rhizome.core.serialization.JsonSink;
import rhizome.core.serialization.JsonSink.Key;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.dto.TransactionDto;

import static io.activej.http.HttpMethod.GET;
import static io.activej.http.HttpMethod.POST;
import static rhizome.node.ApiResponses.badRequest;
import static rhizome.node.ApiResponses.errorJson;
import static rhizome.node.ApiResponses.guarded;
import static rhizome.node.ApiResponses.guardedAsync;
import static rhizome.node.ApiResponses.guardedResponse;
import static rhizome.node.ApiResponses.json;
import static rhizome.node.ApiResponses.notFound;
import static rhizome.node.ApiResponses.ok;
import static rhizome.node.ApiResponses.parseJson;
import static rhizome.node.ApiResponses.statusResponse;
import static rhizome.node.ApiResponses.text;

/**
 * HTTP API of the node, over ActiveJ HTTP: the routing table plus the
 * cross-cutting middleware (per-client rate limiting, aggregate read budgets,
 * the browser CSRF/rebinding guard and last-resort error mapping). The
 * handlers themselves live in the per-domain classes: {@link DashboardApi},
 * {@link ExplorerApi}, {@link SyncApi}, {@link BoxApi}, {@link TokenApi},
 * {@link StateApi} and {@link ContractApi}.
 *
 * <p>Robustness rules (each a failure mode common in earlier node designs): every
 * handler always produces a response (bad input → 400, never a crash or a hung
 * connection), range endpoints are hard-bounded before any work, and binary
 * payloads use the fixed-layout codec.
 */
public final class NodeApi {

    private static final Logger log = LoggerFactory.getLogger(NodeApi.class);

    private static final int SMALL_BODY = 8 * 1024;                 // tx / peer announcements
    // A single transaction body may be a contract deploy/call carrying up to MAX_DATA
    // bytes of payload (plus the kind tag and gas fields), so size the cap for that.
    private static final int TX_BODY = TransactionDto.MAX_FIXED_SIZE + 1 + 20 + TransactionDto.MAX_DATA + 1024;
    // The JSON form of the same transaction hex-encodes the payload (2 chars per byte), so a
    // deploy/call near MAX_DATA is ~2x the binary size; capping it at SMALL_BODY rejected JSON
    // transactions whose binary equivalent passes (audit: JSON/binary tx cap asymmetry).
    private static final int JSON_TX_BODY =
        TransactionDto.MAX_FIXED_SIZE + 2 * TransactionDto.MAX_DATA + 2048;
    // Total time a body may take to arrive, from the start of its read. The server's read/write
    // timeout is an inactivity timer, so a body trickled one byte at a time never trips it; these
    // bound the whole exchange (audit L27). 10 s is ~13 KB/s for a maximal binary transaction body;
    // the JSON form is twice that size, so it gets 20 s (~13 KB/s too); a 4 MiB block gets 30 s,
    // ~140 KB/s. A client below those rates is refused 408 by design.
    private static final java.time.Duration BODY_DEADLINE = java.time.Duration.ofSeconds(10);
    private static final java.time.Duration JSON_TX_BODY_DEADLINE = java.time.Duration.ofSeconds(20);
    private static final java.time.Duration BLOCK_BODY_DEADLINE = java.time.Duration.ofSeconds(30);
    // Time a refused or timed-out body keeps its connection so the answer can be written first.
    private static final java.time.Duration BODY_DROP_GRACE = java.time.Duration.ofSeconds(1);
    // Request-body bytes reserved at once across this node's API (per servlet): 64 MiB. Each body
    // reserves its route's full cap, not its declared length: fifteen /submit bodies at the 4 MiB
    // block cap, or ~8 000 small bodies. A body past it is 429 "server busy", the shed answer that
    // gossip senders already treat as pacing. One client holds at most CLIENT_IN_FLIGHT_BODY_BYTES of
    // it, so five clients that announce bodies and send none still hold the whole budget for up to
    // one deadline each, and can repeat that, refusing honest /submit gossip for as long as they do
    // (availability trade-off, A-7 in docs/node-api/spec.md).
    static final int IN_FLIGHT_BODY_BYTES = 64 * 1024 * 1024;
    // One client's share of that budget: 16 MiB, three bodies at the 4 MiB block cap or about 125 at
    // the transaction cap. The client is the key of every other per-client share (clientShareKey: the
    // IPv4 address or the IPv6 /48, the right-most X-Forwarded-For hop behind a trusted proxy); a
    // direct loopback client, this host itself, is held to the whole budget only. Measured on two
    // nodes (A-7 in docs/node-api/spec.md): a mining peer held at most two block bodies at once at the
    // node it pushes to, half of the share; a wallet one transaction body; an explorer none. Past it
    // the body is answered 429 before any of it is read, as past the whole budget.
    static final int CLIENT_IN_FLIGHT_BODY_BYTES = 16 * 1024 * 1024;

    // Well-known ActiveJ header tokens: the HTTP parser interns incoming Origin/Host under these, and
    // a custom HttpHeaders.of("Origin"/"Host") token no longer matches them (it did in 6.0-beta2, but
    // 6.0-rc2 tightened the lookup; v7.0.0 keeps the interned lookup) — so reading the CSRF/rebinding
    // guard's Origin/Host through of(...) silently returned null and fail-opened. Use the interned
    // constants so the guard sees the values (re-verified on v7.0.0 via NodeApiHardeningFlagsTest).
    private static final HttpHeader H_ORIGIN = HttpHeaders.ORIGIN;
    private static final HttpHeader H_HOST = HttpHeaders.HOST;
    /** Non-simple header the dashboard sends on every state-changing POST; forces a CORS preflight
     *  a cross-site/rebinding page cannot satisfy, so its POST is blocked by the browser. */
    private static final HttpHeader H_RZ_REQUEST = HttpHeaders.of("X-Rhizome-Request");
    /** Optional scan-ownership secret; see {@link ScanRegistry.Owner} and {@link #scanOwner}. */
    private static final HttpHeader H_SCAN_OWNER = HttpHeaders.of("X-Scan-Owner");
    /** Cap on the accepted secret: it is only ever hashed, and an unauthenticated route must not
     *  let a caller push arbitrary bytes through SHA-256. Anything longer is truncated, which
     *  costs the caller nothing — it is their own opaque token. */
    private static final int SCAN_OWNER_MAX_CHARS = 256;

    /** Rate-limit cost of a /call_readonly, which runs the VM up to its readonly gas cap. */
    static final int CALL_READONLY_COST = 25;
    /**
     * Rate-limit cost of a /submit. Accepting a block runs consensus validation and, for a
     * plausible recent sibling, one memory-hard Pufferfish2 hash (registerOrphan) — far dearer than
     * a flat read. Weighted so a single IP cannot drive thousands of block validations/hashes per
     * window (audit H3); still generous for honest block propagation (~1 block / few seconds).
     */
    static final int SUBMIT_COST = 8;

    /**
     * Rate-limit cost of an /add_transaction(JSON). Every admission runs one Ed25519 verification
     * inline on the event-loop thread (~100 µs), and invalid signatures are never cached, so a
     * replayed corrupt-signature tx re-pays the crypto each time — far dearer than a flat read
     * (audit M1). Paired with the aggregate {@code tryMempoolSigBudget} gate, which
     * {@link #admitTransaction} debits.
     */
    static final int TX_SUBMIT_COST = 4;

    /**
     * Fallback rate-limit cost of serving a state-snapshot chunk, charged when the actual
     * chunk size cannot be resolved at the gate (no snapshot materialised, or a missing /
     * malformed / out-of-range index the handler will reject cheaply). When the chunk IS
     * resolvable the cost is proportional to its size — see {@link #snapshotChunkCost}
     * (audit F3).
     */
    private static final int SNAPSHOT_CHUNK_COST = 75;

    /**
     * Egress granularity of the snapshot-chunk cost model: one rate-limit unit per 64 KiB
     * of chunk served, so at the default 1000 units/s an IP is bounded to ~62 MiB/s of
     * snapshot egress instead of ~200 MiB/s under the old flat cost (audit F3).
     */
    private static final long CHUNK_COST_UNIT_BYTES = 64L * 1024;

    /** Floor of the byte-proportional snapshot-chunk cost (lookup + response overhead). */
    private static final int SNAPSHOT_CHUNK_MIN_COST = 2;

    /**
     * Rate-limit cost of an /add_peer: admission queues a blocking DNS resolve (ban check,
     * routability, subnet bucket) on a single off-loop thread behind a bounded queue, so the
     * flat cost of 1 let one IP enqueue ~1000 resolves/s against a ~5 s/thread drain rate.
     * Weighted like /submit so the admission queue sees bounded arrivals (audit: add_peer
     * cost vs blocking DNS).
     */
    static final int ADD_PEER_COST = 8;

    /**
     * Rate-limit cost of an /orphan fetch: a lock-guarded orphan-pool / uncle-store read plus
     * a full-block binary egress, for an unauthenticated P2P caller — weighted like the other
     * block-serving reads (~1 unit per block) with a small surcharge for the hash-keyed lookup.
     */
    static final int ORPHAN_COST = 2;

    /**
     * Rate-limit cost of a /boxes listing: one owner-index scan plus up to {@code limit} (capped
     * at 100) per-id box reads, every one of them taking the consensus lock
     * ({@code ChainEngine.boxIdsByOwner} / {@code ChainEngine.box}). At the flat cost of 1 that was
     * ~101 lock acquisitions for the price of one /block, which takes exactly one — the widest
     * cost/work gap left in the table. Weighted at the project's own rate of ~1 unit per 4 bounded
     * reads, the same rule that gives /scan/boxes its BOX_SCAN_WINDOW/4.
     *
     * <p>Charged for the worst case rather than for {@code limit}, deliberately: /scan/boxes does
     * the same, and the only real caller (the dashboard) uses the default.
     */
    static final int BOXES_COST = 25;

    /**
     * Rate-limit cost of a /tokens listing. Worse than /boxes: the limit is hard-coded at 100 and
     * not client-controllable, and the {@code holder=} form does a third lock-guarded read per
     * token — one index scan + 100 tokenMeta + 100 tokenBalance, so ~201 lock acquisitions.
     * Weighted at the same ~1-unit-per-4-reads rate.
     */
    static final int TOKENS_COST = 50;

    // -- JsonSink field keys, pre-encoded once per call site (see JsonSink's class Javadoc) ----
    private static final Key K_TOTAL_WORK = Key.of("totalWork");
    private static final Key K_SIZE = Key.of("size");
    private static final Key K_CHAIN_ID = Key.of("chainId");
    private static final Key K_NETWORK = Key.of("network");
    private static final Key K_GENESIS_HASH = Key.of("genesisHash");
    private static final Key K_MIN_FEE = Key.of("minFee");
    private static final Key K_RULESET_VERSION = Key.of("rulesetVersion");
    private static final Key K_HEIGHT = Key.of("height");
    private static final Key K_DIFFICULTY = Key.of("difficulty");
    private static final Key K_MEMPOOL = Key.of("mempool");
    private static final Key K_PRUNED_BELOW = Key.of("prunedBelow");
    private static final Key K_SNAPSHOT_PIVOT = Key.of("snapshotPivot");
    private static final Key K_STORAGE_FEE_FACTOR = Key.of("storageFeeFactor");
    private static final Key K_MIN_VALUE_PER_BYTE = Key.of("minValuePerByte");
    private static final Key K_PEERS = Key.of("peers");
    private static final Key K_STATUS = Key.of("status");
    private static final Key K_SCAN_ID = Key.of("scanId");
    private static final Key K_REMOVED = Key.of("removed");

    // -- JsonSink size hints (see class javadoc on JsonSink) -------------------------------------
    private static final int TOTAL_WORK_SIZE_HINT = 96;
    private static final int MEMPOOL_SIZE_HINT = 32;
    private static final int INFO_SIZE_HINT = 768;
    private static final int PEERS_BASE_SIZE_HINT = 64;
    private static final int PEER_ENTRY_SIZE_HINT = 48;
    private static final int STATUS_OK_SIZE_HINT = 32;
    private static final int SCAN_ID_SIZE_HINT = 32;
    private static final int REMOVED_SIZE_HINT = 32;

    private NodeApi() {}

    /** Servlet with a default, lenient rate limiter (for tests and simple embeds). */
    public static AsyncServlet servlet(Reactor reactor, NodeService node) {
        return servlet(reactor, node, new RateLimiter(1000, 1000, 8192));
    }

    /**
     * Node servlet wrapped with a per-client rate limiter (429 over the limit)
     * and per-endpoint request-body size caps (memory-bounded parsing), on top
     * of the always-responds robustness rules.
     */
    public static AsyncServlet servlet(Reactor reactor, NodeService node, RateLimiter limiter) {
        return servlet(reactor, node, limiter, null);
    }

    /** As above, with an optional SSE hub backing {@code GET /logs/stream}. */
    public static AsyncServlet servlet(Reactor reactor, NodeService node, RateLimiter limiter, SseLogHub sse) {
        return servlet(reactor, node, limiter, sse, null);
    }

    /**
     * As above, with an optional allowlist of legitimate {@code Host} authorities (host or host:port)
     * for the DNS-rebinding defense on state-changing POSTs. When non-null and non-empty, a browser POST
     * is refused unless its {@code Host} is in the set — this is what actually stops rebinding, since a
     * rebound page carries the attacker's own hostname as Host (audit S-2). Pass {@code null} to keep the
     * Origin/marker-only behavior (tests and simple embeds that don't know their public host).
     */
    public static AsyncServlet servlet(Reactor reactor, NodeService node, RateLimiter limiter, SseLogHub sse,
                                       java.util.Set<String> allowedHosts) {
        return servlet(reactor, node, limiter, sse, allowedHosts, null);
    }

    /**
     * As above, with an optional bearer token ({@code RHIZOME_API_TOKEN}) gating the
     * state-changing/operator routes. Pass {@code null} to leave every route open (the
     * historical default for a localhost-bound node).
     */
    public static AsyncServlet servlet(Reactor reactor, NodeService node, RateLimiter limiter, SseLogHub sse,
                                       java.util.Set<String> allowedHosts, String apiToken) {
        return servlet(reactor, node, limiter, sse, allowedHosts, apiToken, null);
    }

    /**
     * As above, additionally running the consensus-heavy handlers (block/tx ingest, VM dry-run,
     * lock-guarded explorer reads) on a bounded {@code blocking} worker pool instead of the
     * event-loop thread. Without it every PoW check, Ed25519 verify, VM execution and RocksDB
     * fsync runs on the single HTTP loop: one valid-but-heavy block, or one max-gas dry-run,
     * freezes every route (including SSE and peer heartbeats) for its whole duration (audit:
     * eventloop blocked by consensus work). Pass {@code null} to run inline (tests). The
     * sync endpoints run on the {@code sync} pool of the wider overload, and their streamed bodies
     * pull each block or header through it: every one of those reads takes the consensus lock, so
     * on the loop a long lock holder would park every route.
     */
    public static AsyncServlet servlet(Reactor reactor, NodeService node, RateLimiter limiter, SseLogHub sse,
                                       java.util.Set<String> allowedHosts, String apiToken,
                                       java.util.concurrent.Executor blocking) {
        return servlet(reactor, node, limiter, sse, allowedHosts, apiToken, blocking, false, false);
    }

    /**
     * As above, with two opt-in hardening flags (env-only; both default off):
     *
     * <p>{@code protectReads} ({@code RHIZOME_PROTECT_READS}) extends the bearer-token gate to
     * EVERY route, not just the state-changing POSTs — the "private node / private explorer"
     * switch (audit: no read protection). Without it a token-configured node still serves
     * {@code /stats}, balances and {@code /logs/stream} to anyone who can reach the port. With
     * it, peering requires every peer to present a matching bearer (via their
     * {@code RHIZOME_PEER_TOKEN} to this node), so it suits private clusters, not public relays.
     * The static SPA/docs shell ({@code /}, {@code /dashboard/*}, {@code /docs/*}) stays open:
     * a browser cannot attach a bearer to a plain navigation, and the shell is static content
     * with no chain data. Note the embedded SPA holds no bearer (it never sends one), so under
     * protectReads its own API fetches are refused: use a private node with an external client.
     *
     * <p>{@code trustXff} ({@code RHIZOME_TRUST_XFF}) keys rate limits, push-strike tables and
     * scan ownership on the RIGHT-most {@code X-Forwarded-For} hop (the one the trusted proxy appended) instead of the socket address —
     * required when the node sits behind a reverse proxy, without which every client shares the
     * proxy's budget and scan namespace (audit: no reverse-proxy support). DANGEROUS when the
     * port is directly reachable: clients could then spoof the header and evade per-IP limits.
     * Only enable it when the socket can ONLY be reached from the trusted proxy.
     */
    public static AsyncServlet servlet(Reactor reactor, NodeService node, RateLimiter limiter, SseLogHub sse,
                                       java.util.Set<String> allowedHosts, String apiToken,
                                       java.util.concurrent.Executor blocking,
                                       boolean protectReads, boolean trustXff) {
        return servlet(reactor, node, limiter, sse, allowedHosts, apiToken, blocking, blocking, blocking,
            protectReads, trustXff);
    }

    /**
     * As above, with a separate {@code ingest} executor for {@code /submit} and
     * {@code /add_transaction*}. Sharing one pool let a flood of ingest (each a PoW hash or an
     * Ed25519 verify, all serialised on the engine lock anyway) occupy every worker and shed the
     * explorer reads, peer sync and the scalar routes behind them with 429. A small dedicated
     * pool bounds ingest concurrency to what the lock can use and leaves the general pool free.
     *
     * <p>{@code sync} serves the lock-taking {@code /sync} and {@code /headers}. It is its own pool for
     * the same reason as {@code ingest}: explorer load on {@code blocking} must not shed the routes
     * that answered 200 before the move off the loop.
     */
    public static AsyncServlet servlet(Reactor reactor, NodeService node, RateLimiter limiter, SseLogHub sse,
                                       java.util.Set<String> allowedHosts, String apiToken,
                                       java.util.concurrent.Executor blocking,
                                       java.util.concurrent.Executor ingest,
                                       java.util.concurrent.Executor sync,
                                       boolean protectReads, boolean trustXff) {
        int maxBlockBody = node.params().maxBlockSizeBytes() + 1024;
        RequestBodyBudget bodies = new RequestBodyBudget(IN_FLIGHT_BODY_BYTES, CLIENT_IN_FLIGHT_BODY_BYTES);
        DashboardAssets dashboard = DashboardAssets.load();
        DocsAssets docs = DocsAssets.load();

        RoutingServlet routing = RoutingServlet.builder(reactor)
            // ---- embedded dashboard SPA ----
            .with(GET, "/", req -> ok(DashboardApi.asset(dashboard.index())))
            .with(GET, "/dashboard", req -> ok(DashboardApi.asset(dashboard.index())))
            .with(GET, "/dashboard/*", req -> guarded(() -> {
                DashboardAssets.Asset a = dashboard.get(req.getRelativePath());
                return a == null ? notFound("no such asset") : DashboardApi.asset(a);
            }))
            // ---- the node's own documentation (markdown + manifest, rendered by the SPA) ----
            .with(GET, "/docs/*", req -> guarded(() -> {
                DashboardAssets.Asset a = docs.get(req.getRelativePath());
                return a == null ? notFound("no such document") : DashboardApi.asset(a);
            }))
            // ---- dashboard/explorer API ----
            // Guarded like /blocks, /block, /block_count and /total_work below: stats() reads
            // the tip height and then, separately, the tip's parent header (006-emission-fork-
            // activation's supply-aware reward dispatch) -- two independent lock acquisitions a
            // reorg can land between, so an in-progress reorg must 503 rather than let a stale
            // height's parent lookup throw (testnet campaign S5's failure mode, applied here).
            .with(GET, "/stats", req -> offload(blocking, () -> whenNotReorging(node, () -> DashboardApi.stats(node))))
            // Same wrapping as /stats: a pure text projection of the identical cached window, so
            // it needs the same reorg-window guard (avoids a torn height/parent-header read) and
            // the same worker-pool offload (the window recompute decodes STATS_WINDOW blocks).
            .with(GET, "/metrics", req -> offload(blocking, () -> whenNotReorging(node, () -> DashboardApi.metrics(node))))
            // One O(1) engine-lock read (the state root), like /difficulty: no read budget. It is kept off
            // the sync pool, where a flood of it at cost 1 would fill the queue /sync and /headers need.
            .with(GET, "/features", req -> offload(blocking, () -> DashboardApi.features(node, sse)))
            // Chain-state-free constants + curve samples: no consensus lock, no store read, so
            // it is plain `ok` like /difficulty — but it MUST be classified in RoutePolicy all
            // the same (RoutePolicyCompletenessTest fails until it is). 008 T032: the payload
            // is memoized on the service (one entry keyed by decay-epoch index); this call
            // serves the memoized bytes and is where the at-most-once-per-epoch rebuild fires,
            // off the consensus lock, preserving 007's zero-per-request-serialization property.
            .with(GET, "/emission", req -> ok(EmissionApi.emissionSchedule(node.emissionSchedulePayload())))
            .with(GET, "/blocks", req -> offload(blocking, () -> whenNotReorging(node, () -> ExplorerApi.blocks(node, req))))
            .with(GET, "/block", req -> offload(blocking, () -> whenNotReorging(node, () -> ExplorerApi.block(node, req))))
            .with(GET, "/transaction", req -> offload(blocking, () -> ExplorerApi.findTransaction(node, req)))
            .with(GET, "/address_txs", req -> offload(blocking, () -> ExplorerApi.addressTransactions(node, req)))
            .with(GET, "/contract", req -> offload(blocking, () -> ExplorerApi.contractInfo(node, req)))
            .with(GET, "/wallet", req -> offload(blocking, () -> ExplorerApi.wallet(node, req)))
            // ---- chain scalars ----
            // /block_count and /total_work are what peers read first in a sync round; during a
            // reorg window they answer 503 like the other chain routes so a peer never sees the
            // "height before the pop, headers after it" inconsistency (testnet campaign S5).
            // These read chain state under the engine lock, so they are offloaded: run inline they
            // parked the single event loop behind any long lock holder (a block apply, a reorg).
            .with(GET, "/block_count", req -> offload(blocking, () -> whenNotReorging(node, () -> text(String.valueOf(node.blockCount())))))
            .with(GET, "/total_work", req -> offload(blocking, () -> whenNotReorging(node, () -> totalWorkResponse(node))))
            .with(GET, "/difficulty", req -> offload(blocking, () -> text(String.valueOf(node.difficulty()))))
            .with(GET, "/mempool", req -> offload(blocking, () -> mempoolResponse(node)))
            .with(GET, "/info", req -> offload(blocking, () -> infoResponse(node)))
            // ---- peer registry ----
            .with(GET, "/peers", req -> ok(peersResponse(node)))
            .with(POST, "/add_peer", req -> withBody(req, clientShareKey(req, trustXff), SMALL_BODY, BODY_DEADLINE, bodies, body -> Promise.of(guardedResponse(() -> {
                String url = parseJson(body.getString(StandardCharsets.UTF_8)).getString("url");
                node.addPeer(url);
                return statusOkResponse();
            }))))
            // ---- boxes / scans ----
            .with(GET, "/box", req -> offload(blocking, () -> BoxApi.box(node, req)))
            .with(GET, "/boxes", req -> offload(blocking, () -> BoxApi.boxes(node, req)))
            .with(POST, "/scan/register", req -> withBody(req, clientShareKey(req, trustXff), SMALL_BODY, BODY_DEADLINE, bodies, body -> Promise.of(guardedResponse(() -> {
                int id = node.registerScan(scanOwner(req, trustXff), rhizome.core.box.ScanPredicate.fromJson(
                    parseJson(body.getString(StandardCharsets.UTF_8))));
                return scanIdResponse(id);
            }))))
            .with(POST, "/scan/deregister", req -> withBody(req, clientShareKey(req, trustXff), SMALL_BODY, BODY_DEADLINE, bodies, body -> Promise.of(guardedResponse(() -> {
                int id = parseJson(body.getString(StandardCharsets.UTF_8)).getInt("scanId");
                return removedResponse(node.deregisterScan(scanOwner(req, trustXff), id));
            }))))
            .with(GET, "/scan/list", req -> offload(blocking, () -> BoxApi.scanList(node, scanOwner(req, trustXff))))
            .with(GET, "/scan/boxes", req -> offload(blocking, () -> BoxApi.scanBoxes(node, scanOwner(req, trustXff), req)))
            // ---- tokens ----
            .with(GET, "/token", req -> offload(blocking, () -> TokenApi.token(node, req)))
            .with(GET, "/token_balance", req -> offload(blocking, () -> TokenApi.tokenBalance(node, req)))
            .with(GET, "/tokens", req -> offload(blocking, () -> TokenApi.tokens(node, req)))
            // ---- authenticated state ----
            .with(GET, "/state", req -> offload(blocking, () -> StateApi.state(node)))
            .with(GET, "/state/proof", req -> offload(blocking, () -> StateApi.stateProof(node, req)))
            .with(GET, "/state/snapshot/info", req -> guarded(() -> SyncApi.snapshotInfo(node)))
            // Chunk reads are disk I/O (file-backed spool) — off the event loop like /orphan.
            .with(GET, "/state/snapshot/chunk", req -> offload(blocking, () -> SyncApi.snapshotChunk(node, req)))
            // ---- contract logs / dry run ----
            .with(GET, "/logs", req -> offload(blocking, () -> ContractApi.logs(node, req)))
            .with(GET, "/logs/stream", req -> guarded(() -> ContractApi.logStream(sse, clientKey(req, trustXff), clientSubnetKey(req, trustXff))))
            .with(POST, "/call_readonly", req -> withBody(req, clientShareKey(req, trustXff), TX_BODY, BODY_DEADLINE, bodies, body -> offload(blocking, () ->
                ContractApi.callReadonly(node, parseJson(body.getString(StandardCharsets.UTF_8))))))
            // ---- peer sync / gossip ingest ----
            .with(GET, "/sync", req -> guardedAsync(() -> SyncApi.sync(node, req, sync)))
            .with(GET, "/headers", req -> guardedAsync(() -> SyncApi.headers(node, req, sync)))
            .with(GET, "/orphan", req -> offload(blocking, () -> SyncApi.orphan(node, req)))
            // The client key and the replay flag are read here, on the reactor, not on the ingest pool.
            .with(POST, "/add_transaction_json", req -> {
                String client = clientKey(req, trustXff);
                boolean tracked = replayTracked(req, trustXff);
                return withBody(req, clientShareKey(req, trustXff), JSON_TX_BODY, JSON_TX_BODY_DEADLINE, bodies, body -> offload(ingest, () -> {
                    Transaction t = decodeOrStrike(node, client,
                        () -> Transaction.of(parseJson(body.getString(StandardCharsets.UTF_8))));
                    return admitTransaction(node, t, client, tracked);
                }));
            })
            .with(POST, "/add_transaction", req -> {
                String client = clientKey(req, trustXff);
                boolean tracked = replayTracked(req, trustXff);
                return withBody(req, clientShareKey(req, trustXff), TX_BODY, BODY_DEADLINE, bodies, body -> offload(ingest, () -> {
                    Transaction t = decodeOrStrike(node, client,
                        () -> Transaction.of(TransactionDto.fromBuffer(body.getArray())));
                    return admitTransaction(node, t, client, tracked);
                }));
            })
            .with(POST, "/submit", req -> {
                String client = clientKey(req, trustXff);
                boolean tracked = replayTracked(req, trustXff);
                return withBody(req, clientShareKey(req, trustXff), maxBlockBody, BLOCK_BODY_DEADLINE, bodies, body -> offload(ingest, () -> {
                    Block block = decodeOrStrike(node, client, () -> BlockCodec.decode(body.getArray()));
                    if (tracked && node.isReplayedPush(client, block.hash())) {
                        return replayRefused();
                    }
                    return statusResponse(node.submitBlock(block, client, tracked));
                }));
            })
            .build();

        return request -> {
            // Resolve the path the ROUTER will dispatch on, once, and classify every gate below
            // against it. request.getPath() is the raw slice and does NOT agree with the router
            // (see routingKey): classifying on it let "/submit/" reach the block-ingest handler
            // while missing the bearer gate, the push shed and the submit budget. The route is
            // resolved once here and shared by the cost and by every guard below — the table is
            // the only place a path literal is allowed to classify a request.
            String path = routingKey(request);
            RoutePolicy.Route route = RoutePolicy.lookup(request, path);
            int cost = requestCost(node, request, path, route);
            String client = clientKey(request, trustXff);
            if (!limiter.allow(client, cost)) {
                return refused(request, errorJson(429, "rate limited"));
            }
            // A content-coded body is refused before anything takes it: takeBodyStream inflates a gzip body
            // on the event loop, each buffered input buffer whole, before any route cap or budget applies
            // (16 KiB of zeros became 16 MiB). No client of this API compresses its body.
            if (encodedBody(request)) {
                return refused(request, errorJson(415, "content encoding not supported"));
            }
            // Early shed of push-abusers (audit: gossip push ban-score): a client that kept
            // feeding invalid blocks / corrupt-signature transactions is refused BEFORE the
            // token check and the body decode, for the strike window. A per-client-key shed
            // like the limiter above — never an aggregate gate, so honest peers are unaffected.
            if (RoutePolicy.guarded(route, RoutePolicy.Guard.PUSH_SHED) && node.isPushShed(client)) {
                return refused(request, errorJson(429, "push temporarily refused"));
            }
            // Optional bearer-token gate (RHIZOME_API_TOKEN) on the state-changing/operator
            // routes, checked BEFORE the aggregate gates below are consumed: an unauthenticated
            // flood must not burn the shared submit/mempool budgets that gated (authenticated)
            // peers depend on — a 401 is cheap, a global budget is not (audit: auth after
            // budgets). The P2P protocol endpoints stay open so peering keeps working (audit F4).
            // With protectReads (RHIZOME_PROTECT_READS) EVERY route is gated instead — the
            // private-node/private-explorer switch (audit: no read protection) — except the
            // static SPA/docs shell, which a plain browser navigation cannot bear a token for.
            if (apiToken != null && isTokenProtectedRoute(route, protectReads) && !bearerMatches(request, apiToken)) {
                return refused(request, errorJson(401, "unauthorized"));
            }
            String share = clientShareKey(request, trustXff);
            // DNS-rebinding Host check for ALL browser-reachable requests when an allowlist is
            // configured — not just POSTs: a rebound page can otherwise READ every data endpoint
            // (/stats, /wallet, /logs, …) through the attacker's hostname (audit F6). The P2P
            // protocol endpoints fail open (peers send whatever Host) so peering isn't broken;
            // a missing Host header also fails open (HTTP/1.0 / non-browser CLI clients).
            if (allowedHosts != null && !allowedHosts.isEmpty() && !RoutePolicy.guarded(route, RoutePolicy.Guard.PEER_PROTOCOL)) {
                String host = request.getHeader(H_HOST);
                if (host != null && !host.isEmpty()
                    && !allowedHosts.contains(host.toLowerCase(java.util.Locale.ROOT))) {
                    return refused(request, errorJson(403, "host not allowed"));
                }
            }
            // CSRF / DNS-rebinding guard on state-changing requests. A browser attaches an Origin
            // header on every POST, so any POST carrying an Origin is browser-originated. Such a
            // request is refused unless it is (a) same-origin AND (b) carries the non-simple
            // X-Rhizome-Request header. (a) blocks classic cross-site POSTs; (b) blocks DNS
            // rebinding, which defeats (a) by making Origin==Host — a rebinding page cannot set a
            // custom header without a CORS preflight this node never grants (no Access-Control-*
            // response), so the browser blocks the request. Peer and CLI clients send no Origin and
            // are unaffected, so P2P submit/gossip keeps working.
            if (request.getMethod() == POST && isForbiddenBrowserPost(request, allowedHosts)) {
                return refused(request, errorJson(403, "cross-origin request refused"));
            }
            // Aggregate (all-IP) budget for the explorer reads that decode blocks under the consensus
            // lock: the per-IP limiter above cannot stop a distributed flood from summing past it, so a
            // process-wide bucket bounds the total lock-guarded decode work on the event-loop thread
            // (audit 5th-pass, net Finding 2). Shed over-budget reads before they touch the store. Charged
            // after the cheap Host and CSRF refusals, which cost nothing and must not shed honest readers
            // (API-14).
            if (RoutePolicy.guarded(route, RoutePolicy.Guard.READ_BUDGET) && !node.tryReadBudget(share, cost)) {
                return refused(request, errorJson(429, "read budget exceeded"));
            }
            if (RoutePolicy.guarded(route, RoutePolicy.Guard.SYNC_BUDGET) && !node.trySyncBudget(share, cost)) {
                return refused(request, errorJson(429, "sync budget exceeded"));
            }
            // Aggregate submit gate, consumed after the cheap Host and CSRF refusals and BEFORE the
            // /submit handler decodes the block body (audit S6, API-14). The decode (up to
            // maxBlockSizeBytes, ~25 000 tx allocations) and the memory-hard PoW hash it triggers both
            // run on the event-loop thread; the per-IP limiter cannot stop a distributed flood from
            // summing past it. An undecodable body spends this unit too, which the strike table punishes.
            if (RoutePolicy.guarded(route, RoutePolicy.Guard.SUBMIT_BUDGET) && !node.trySubmitBudget(share)) {
                return refused(request, errorJson(429, "submit throttled"));
            }
            // The client's share of the mempool-signature budget, charged here so a push past it is never
            // queued for decode on the ingest pool /submit shares. The aggregate needs the decoded
            // transaction, since a pooled one takes none of it, so the handler debits it (admitTransaction).
            if (RoutePolicy.guarded(route, RoutePolicy.Guard.MEMPOOL_BUDGET) && !node.tryMempoolShareBudget(share)) {
                return refused(request, errorJson(429, "transaction throttled"));
            }
            // A path no route claims reads no body: drop an announced one with the connection.
            if (route == null) {
                dropAnnouncedBody(request);
            }
            // Convert any handler failure (incl. body-size overflow) into a clean, generic
            // response; the detail is logged server-side only, never reflected to the client
            // (audit L3 — reflected exception text leaks internal detail for reconnaissance).
            return routing.serve(request).map(r -> r, e -> {
                log.debug("request handling failed: {}", ApiResponses.sanitizeForLog(e.toString()));
                return badRequest("bad request");
            });
        };
    }

    // ---- response bodies (JsonSink) ------------------------------------------------------------
    //
    // /total_work, /info and /peers are the highest-caution bodies in this file: they are read by
    // OTHER NODES over the sync/gossip protocol and by the wallet CLI with STRICT typed parsing,
    // not just by the dashboard — see each method's javadoc for the exact consumer and read.

    /** {@code totalWork} stays a JSON STRING (mirrors {@code DashboardApi#stats}): it is a
     *  {@code BigInteger} that can exceed 2^53, and {@code HttpPeerSource.totalWork()} does a
     *  strict {@code getString("totalWork")} read on it. */
    private static HttpResponse totalWorkResponse(NodeService node) {
        JsonSink sink = JsonSink.create(TOTAL_WORK_SIZE_HINT);
        sink.beginObject();
        sink.field(K_TOTAL_WORK, node.totalWork().toString());
        sink.endObject();
        return json(sink);
    }

    private static HttpResponse mempoolResponse(NodeService node) {
        JsonSink sink = JsonSink.create(MEMPOOL_SIZE_HINT);
        sink.beginObject();
        sink.field(K_SIZE, node.mempoolSize());
        sink.endObject();
        return json(sink);
    }

    /**
     * Peer/wallet identity and sync scalars. {@code chainId} stays a JSON NUMBER:
     * {@code WalletClient.chainId()} does a strict {@code getInt("chainId")} read that rejects a
     * quoted string. {@code prunedBelow} stays a JSON NUMBER too: {@code HttpPeerSource.prunedBelow()}
     * reads it with {@code optLong("prunedBelow", 0)}, and {@code PrunedNodeApiTest} asserts
     * {@code getLong} on it directly.
     *
     * <p>The {@code emission} object is additive; its {@code height}-dependent figures come from
     * ONE compound consensus-lock acquisition ({@link NodeService#tipSupply()}), so a reorg can
     * never tear {@code height} from {@code emission.supply} — and /info still never answers
     * 503 for a reorg window (the peer pruning probe depends on that).
     */
    private static HttpResponse infoResponse(NodeService node) {
        JsonSink sink = JsonSink.create(INFO_SIZE_HINT);
        var tip = node.tipSupply();
        sink.beginObject();
        sink.field(K_CHAIN_ID, node.chainId());
        sink.field(K_NETWORK, node.networkName());
        sink.field(K_GENESIS_HASH, node.genesisHash());
        sink.field(K_MIN_FEE, node.params().minFee());
        sink.field(K_RULESET_VERSION, node.rulesetVersion());
        sink.field(K_HEIGHT, tip.height());
        sink.field(K_DIFFICULTY, node.difficulty());
        sink.field(K_MEMPOOL, node.mempoolSize());
        sink.field(K_PRUNED_BELOW, node.prunedBelow());
        sink.field(K_SNAPSHOT_PIVOT, node.snapshotPivot());
        sink.field(K_STORAGE_FEE_FACTOR, node.voteableParams()[0]);
        sink.field(K_MIN_VALUE_PER_BYTE, node.voteableParams()[1]);
        EmissionApi.writeEmissionFragment(sink, node.params(), new EmissionApi.TipView(
            tip.height(), tip.supply(), tip.parentSupply(), tip.difficulty(), tip.uncles()));
        sink.endObject();
        return json(sink);
    }

    /** {@code peers} stays a JSON array of STRINGS: {@code PeerDiscovery#fetchPeersPinned} reads
     *  it with {@code getJSONArray("peers")} and stringifies each element. */
    private static HttpResponse peersResponse(NodeService node) {
        java.util.List<String> peers = node.publicPeers();
        JsonSink sink = JsonSink.create(PEERS_BASE_SIZE_HINT + peers.size() * PEER_ENTRY_SIZE_HINT);
        sink.beginObject();
        sink.name(K_PEERS);
        sink.beginArray();
        for (String peer : peers) {
            sink.value(peer);
        }
        sink.endArray();
        sink.endObject();
        return json(sink);
    }

    private static HttpResponse statusOkResponse() {
        JsonSink sink = JsonSink.create(STATUS_OK_SIZE_HINT);
        sink.beginObject();
        sink.field(K_STATUS, "OK");
        sink.endObject();
        return json(sink);
    }

    private static HttpResponse scanIdResponse(int id) {
        JsonSink sink = JsonSink.create(SCAN_ID_SIZE_HINT);
        sink.beginObject();
        sink.field(K_SCAN_ID, id);
        sink.endObject();
        return json(sink);
    }

    private static HttpResponse removedResponse(boolean removed) {
        JsonSink sink = JsonSink.create(REMOVED_SIZE_HINT);
        sink.beginObject();
        sink.field(K_REMOVED, removed);
        sink.endObject();
        return json(sink);
    }

    // ---- middleware: cost model, budgets and the browser guard ----

    /**
     * Reorg-window gate for the chain-serving routes (/blocks, /block, /block_count,
     * /total_work — plus /sync and /headers in {@link SyncApi}): while the node's canonical
     * chain sits truncated at a fork height it must not serve the chain as authoritative —
     * the same doctrine the write side already enforces (beginReorgWindow → new-tip addBlock
     * fails IS_SYNCING). A peer reads these routes during a reorg window and gets a
     * transport failure (retried, never penalized) instead of a truncated view it could
     * misread as a protocol violation and ban the node for (testnet campaign S5).
     */
    private static HttpResponse whenNotReorging(NodeService node,
                                                java.util.function.Supplier<HttpResponse> serve) {
        if (node.isReorgInProgress()) {
            return SyncApi.busyDuringReorg();
        }
        return serve.get();
    }

    /**
     * Reads a request body of at most {@code cap} bytes within {@code deadline} of the read's start,
     * then hands it to {@code handler}. The {@code budget} is reserved for {@code cap}, the most the
     * body can buffer, in total and in the share of {@code client} ({@code null}: this host, no share). The reservation ends when the handler's answer settles, not when the read does:
     * the finished body stays referenced by the handler, and by the ingest pool's queue while it waits
     * for a worker, so releasing it at the end of the read would let the queue hold bodies outside the
     * budget. When the read itself fails, the reservation ends when its stream is closed: a timed-out
     * collection is not cancelled, so until the close it keeps buffering and must still count. Past the
     * budget the request is answered 429 before anything is read.
     *
     * <p>The body is taken off the connection and collected here rather than through
     * {@code loadBody}, because only the stream's own close can end an exchange whose body is still
     * arriving: the server's read/write timeout is an inactivity timer, so a body trickled one byte
     * at a time kept its connection and buffer for as long as it trickled. At the deadline the
     * request is answered 408 and its stream is closed (see {@link #dropAfterResponse}), which
     * drops the connection. A content-coded body never reaches this method: the middleware answers it
     * 415 before any route runs, because {@code takeBodyStream} inflates a gzip body, each buffered
     * input buffer whole, before this cap sees any of it.
     */
    private static Promise<HttpResponse> withBody(HttpRequest req, String client, int cap,
                                                  java.time.Duration deadline, RequestBodyBudget budget,
                                                  io.activej.async.function.AsyncFunctionEx<ByteBuf, HttpResponse> handler) {
        // A body that is refused or fails is closed, not left unread: an unread body keeps buffering
        // in the connection up to the server's own body ceiling, outside this budget.
        ChannelSupplier<ByteBuf> stream = req.takeBodyStream();
        RequestBodyBudget.Grant grant = budget.tryAcquire(client, cap);
        if (grant != RequestBodyBudget.Grant.GRANTED) {
            // A whole answer before any byte of the body is read; the connection goes one grace later.
            String why = grant == RequestBodyBudget.Grant.CLIENT_FULL
                ? "too many request bodies in flight from this client" : "server busy";
            dropAfterResponse(stream, new MalformedHttpException(why));
            return errorJson(429, why).toPromise();
        }
        Promise<ByteBuf> body = ChannelSupplier.collect(stream, new ByteBufs(), (bufs, buf) -> {
            if (bufs.remainingBytes() + buf.readRemaining() > cap) {
                bufs.recycle();
                buf.recycle();
                throw new MalformedHttpException("request body exceeds " + cap + " bytes");
            }
            bufs.add(buf);
        }, ByteBufs::takeRemaining);
        Promise<ByteBuf> read = Promises.timeout(deadline, body);
        read.whenException(e -> dropAfterResponse(stream, e, () -> budget.release(client, cap)));
        return read.then(buf -> {
            Promise<HttpResponse> answer;
            try {
                answer = handler.apply(buf);
            } catch (Exception e) {
                budget.release(client, cap);
                throw e;
            }
            return answer.whenComplete(() -> budget.release(client, cap));
        }, e -> e instanceof AsyncTimeoutException
            ? errorJson(408, "request body timeout").toPromise()
            : Promise.ofException(e));
    }

    /**
     * Answers a request the guards refuse before its route takes the body. The body is dropped with
     * the connection (see {@link #dropAnnouncedBody}): left unread, a trickled body would hold its
     * connection past every body deadline.
     */
    private static Promise<HttpResponse> refused(HttpRequest req, HttpResponse answer) {
        if (encodedBody(req)) {
            return answerThenDrop(answer).toPromise();
        }
        dropAnnouncedBody(req);
        return answer.toPromise();
    }

    /** Drops the body of a request that announces one and that no route will read. */
    private static void dropAnnouncedBody(HttpRequest req) {
        if (announcesBody(req)) {
            dropAfterResponse(req.takeBodyStream(), new MalformedHttpException("request not read"));
        }
    }

    private static boolean announcesBody(HttpRequest req) {
        String length = req.getHeader(HttpHeaders.CONTENT_LENGTH);
        return req.getHeader(HttpHeaders.TRANSFER_ENCODING) != null || (length != null && !length.equals("0"));
    }

    /**
     * Whether a request announces a body under a content coding other than identity. Every
     * Content-Encoding header counts, because ActiveJ inflates the body when any of them is gzip.
     */
    private static boolean encodedBody(HttpRequest req) {
        boolean[] coded = {false};
        req.forEachHeader(HttpHeaders.CONTENT_ENCODING, value -> {
            coded[0] = !value.toString().trim().equalsIgnoreCase("identity");
            return !coded[0];
        });
        return coded[0] && announcesBody(req);
    }

    /**
     * {@code answer}, for a request whose body must not be taken: takeBodyStream would inflate it. The
     * body stays with ActiveJ, which discards it as it arrives, and the answer's own body fails one
     * {@code BODY_DROP_GRACE} after it is written, which drops the connection as {@link #dropAfterResponse}
     * does. Its Content-Length lets the client read the whole answer before that failure.
     */
    private static HttpResponse answerThenDrop(HttpResponse answer) {
        var response = HttpResponse.ofCode(answer.getCode());
        answer.forEachHeader((header, value) -> {
            response.withHeader(header, value);
            return true;
        });
        ByteBuf body = answer.takeBody();
        return response
            .withHeader(HttpHeaders.CONTENT_LENGTH, String.valueOf(body.readRemaining()))
            .withBodyStream(ChannelSuppliers.concat(ChannelSuppliers.ofValue(body),
                ChannelSuppliers.ofPromise(Promises.delay(BODY_DROP_GRACE,
                    ChannelSuppliers.<ByteBuf>ofException(new MalformedHttpException("request not read"))))))
            .build();
    }

    /**
     * Closes a body stream that will not be read further, once the response answering it has had
     * {@code BODY_DROP_GRACE} to leave: closing the stream drops the connection, and a response
     * written to a dropped connection never reaches the client. A response that misses the grace
     * is only lost as a reset, never a safety problem.
     */
    private static void dropAfterResponse(ChannelSupplier<ByteBuf> stream, Exception reason) {
        dropAfterResponse(stream, reason, () -> { });
    }

    /** As above, then runs {@code released} once the stream is closed: the close ends the read's budget. */
    private static void dropAfterResponse(ChannelSupplier<ByteBuf> stream, Exception reason, Runnable released) {
        Promises.delay(BODY_DROP_GRACE, reason).whenResult(e -> {
            stream.closeEx(e);
            released.run();
        });
    }

    /**
     * Runs a consensus-heavy handler on the bounded worker pool (when wired) instead of the
     * event-loop thread, mapping failures to the same generic 400 as {@code guarded}. A full
     * worker queue sheds the request with 429 rather than queueing unbounded latency.
     */
    private static Promise<HttpResponse> offload(java.util.concurrent.Executor blocking,
                                                 java.util.concurrent.Callable<HttpResponse> job) {
        if (blocking == null) {
            return guarded(job);
        }
        return pooledThen(blocking, job, response -> Promise.of(response));
    }

    /**
     * Runs {@code read} on {@code pool} and then {@code respond} on the reactor with its result, so
     * work that takes the consensus lock stays off the event loop while the response (a streamed
     * body, say) is still built where it is written. A saturated pool answers 429 and a failed read
     * the generic 400. {@code null} runs both inline (tests).
     */
    static <T> Promise<HttpResponse> pooledThen(java.util.concurrent.Executor pool,
                                                java.util.concurrent.Callable<T> read,
                                                java.util.function.Function<T, Promise<HttpResponse>> respond) {
        if (pool == null) {
            return guardedAsync(() -> respond.apply(read.call()));
        }
        final Promise<java.util.Optional<T>> value;
        try {
            // A failed read becomes an empty result, so only an Exception is the 400; an Error is not
            // caught here, and submit wraps it in a RuntimeException that fails the promise.
            value = submit(pool, () -> {
                try {
                    return java.util.Optional.of(read.call());
                } catch (Exception e) {
                    log.debug("request rejected: {}", ApiResponses.sanitizeForLog(e.toString()));
                    return java.util.Optional.<T>empty();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return errorJson(429, "server busy").toPromise();
        }
        return value.then(v -> v.isEmpty()
            ? badRequest("bad request").toPromise()
            : guardedAsync(() -> respond.apply(v.get())));
    }

    /**
     * Runs {@code read} on {@code pool} and completes the returned promise on the reactor with its
     * result, or with its failure. Submits explicitly rather than via Promise.ofBlocking: ofBlocking
     * catches RejectedExecutionException itself and completes the promise exceptionally (→ 500), so
     * a saturated pool could never be told apart from a failed read. A refused task throws
     * RejectedExecutionException here, on the reactor, and the caller decides what that means: a 429
     * before the response, an aborted body once streaming has started. The external-task counter
     * keeps the eventloop alive while the job runs, as ofBlocking does.
     */
    static <T> Promise<T> submit(java.util.concurrent.Executor pool, java.util.concurrent.Callable<T> read) {
        SettablePromise<T> result = new SettablePromise<>();
        Reactor reactor = Reactor.getCurrentReactor();
        reactor.startExternalTask();
        try {
            pool.execute(() -> {
                try {
                    T value = read.call();
                    reactor.execute(() -> result.set(value));
                } catch (Throwable t) {
                    reactor.execute(() ->
                        result.setException(t instanceof Exception e ? e : new RuntimeException(t)));
                } finally {
                    reactor.completeExternalTask();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            reactor.completeExternalTask();
            throw e;
        }
        return result;
    }

    /**
     * True when a browser-originated POST must be refused. A request carrying an {@code Origin} is
     * browser-originated (browsers attach Origin to every POST); it is allowed only when it is
     * same-origin ({@code Origin} authority == {@code Host}) AND carries the {@code X-Rhizome-Request}
     * header. The same-origin check stops classic cross-site POSTs; the custom-header requirement
     * stops DNS rebinding at the Host layer: when {@code allowedHosts} is configured, the request's
     * {@code Host} must be one of the node's legitimate authorities — a rebound page carries the
     * attacker's own hostname as Host, so it is rejected even though Origin==Host makes it look
     * same-origin (the marker/CORS-preflight reasoning alone does NOT stop rebinding, since a
     * same-origin page sets custom headers freely — audit S-2). The Origin+marker check remains the
     * cross-site layer. Requests with no {@code Origin} header (peers, CLI — not browsers, so not a
     * CSRF vector) are always allowed, as are requests with a readable {@code Origin} and no
     * {@code Host}. A PRESENT {@code Origin} that is empty or does not parse is refused like any
     * cross-origin request (fail closed), with or without a {@code Host} and with or without an
     * allowlist.
     */
    private static boolean isForbiddenBrowserPost(HttpRequest request, java.util.Set<String> allowedHosts) {
        try {
            String origin = request.getHeader(H_ORIGIN);
            if (origin == null) {
                return false; // not a browser request
            }
            // A present Origin must be readable before anything else: an unreadable one is refused even
            // when no Host is sent (empty parses as a relative URI, so it is refused explicitly).
            if (origin.isEmpty()) {
                return true;
            }
            java.net.URI originUri = java.net.URI.create(origin);
            String host = request.getHeader(H_HOST);
            if (host == null || host.isEmpty()) {
                return false;
            }
            // Host allowlist: the load-bearing anti-rebinding control when configured. A rebound page's
            // Host is the attacker's hostname, absent from the node's legitimate authorities → refuse.
            if (allowedHosts != null && !allowedHosts.isEmpty()
                && !allowedHosts.contains(host.toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
            if (!originMatchesHost(originUri, host)) {
                return true; // cross-site
            }
            // Same-origin (or rebound to look same-origin): require the custom header.
            String marker = request.getHeader(H_RZ_REQUEST);
            return marker == null || marker.isEmpty();
        } catch (RuntimeException e) {
            return true; // an Origin that cannot be read is refused, never waved through
        }
    }

    /**
     * Same-origin test for the CSRF guard: the Origin's host must equal the {@code Host} header's
     * host, comparing EFFECTIVE ports — a browser omits the scheme's default port in {@code Origin}
     * ({@code http://h} for {@code http://h:80}, {@code https://h} for {@code https://h:443}) while
     * a proxy or explicit client may still send {@code Host: h:80}. A literal authority string
     * comparison rejected those same-origin requests as cross-site (audit: CSRF default-port false
     * positive). A missing port on either side resolves to the Origin scheme's default; any
     * unparseable shape fails closed (refused as cross-site).
     */
    private static boolean originMatchesHost(java.net.URI origin, String hostHeader) {
        String originHost = origin.getHost();
        if (originHost == null || originHost.isEmpty()) {
            return false;
        }
        String scheme = origin.getScheme();
        int defaultPort = "http".equalsIgnoreCase(scheme) ? 80
            : "https".equalsIgnoreCase(scheme) ? 443 : -1;
        int originPort = origin.getPort() >= 0 ? origin.getPort() : defaultPort;
        if (hostHeader == null || hostHeader.isEmpty()) {
            return false;
        }
        // Split host[:port], keeping IPv6 brackets: the port separator is the LAST ':' only
        // when it follows any ']' (or there is no bracket) and is trailed by digits.
        String host = hostHeader;
        int hostPort = defaultPort;
        int colon = hostHeader.lastIndexOf(':');
        if (colon > hostHeader.indexOf(']')) {
            String port = hostHeader.substring(colon + 1);
            boolean digits = !port.isEmpty();
            for (int i = 0; i < port.length(); i++) {
                digits &= Character.isDigit(port.charAt(i));
            }
            if (!digits) {
                return false; // a non-numeric port is not a same-origin Host — fail closed
            }
            try {
                hostPort = Integer.parseInt(port);
            } catch (NumberFormatException e) {
                return false; // out-of-int-range port — fail closed
            }
            host = hostHeader.substring(0, colon);
        }
        return originHost.equalsIgnoreCase(host) && originPort == hostPort;
    }

    /**
     * The path the ROUTER matches on — which is <em>not</em> {@link HttpRequest#getPath()}.
     *
     * <p>ActiveJ dispatches on percent-DECODED path segments and treats the first EMPTY segment as
     * "serve at the node reached so far" ({@code UrlParser.pollUrlPart} feeding
     * {@code RoutingServlet.tryServe}), while {@code getPath()} returns the raw, undecoded slice.
     * Every policy predicate in this file compares a path against route literals, so classifying on
     * the raw slice missed requests the router happily dispatched: {@code POST /submit/},
     * {@code /submit//x}, {@code /%73ubmit} and {@code /submit&x} all reach the {@code /submit}
     * handler while failing {@code "/submit".equals(path)} — escaping the bearer gate, the push
     * shed, the aggregate submit budget and the request cost alike. Normalising once, here, closes
     * the whole class rather than the four spellings.
     *
     * <p>The decoding mirrors {@code UrlParser.urlParse} exactly: {@code +} becomes a space,
     * {@code %XX} decodes (a truncated or non-hex escape is a hard failure), and {@code &} or
     * {@code #} terminate the segment.
     *
     * @return the decoded path the router will dispatch on, or {@code null} when a segment carries
     *         bad percent-encoding — the router answers 400 itself in that case, so no handler runs
     *         and every caller can safely treat it as "no route".
     */
    static String routingKey(HttpRequest request) {
        String raw;
        try {
            raw = request.getPath();
        } catch (RuntimeException e) {
            return null;
        }
        if (raw.isEmpty() || raw.charAt(0) != '/') {
            return null;
        }
        StringBuilder key = new StringBuilder(raw.length());
        int pos = 0;
        while (pos < raw.length()) {
            int start = pos + 1;
            int nextSlash = raw.indexOf('/', start);
            int end = nextSlash < 0 ? raw.length() : nextSlash;
            String segment = decodeSegment(raw, start, end);
            if (segment == null) {
                return null; // bad percent-encoding: the router rejects the request with 400
            }
            if (segment.isEmpty()) {
                break; // an empty segment ends the walk — the router serves at this node
            }
            key.append('/').append(segment);
            pos = end;
        }
        return key.isEmpty() ? "/" : key.toString();
    }

    /**
     * One path segment, decoded the way {@code UrlParser.urlParse} decodes it. Returns {@code null}
     * for a truncated ({@code "%4"}) or non-hex ({@code "%zz"}) escape, matching the parser's own
     * null return that {@code tryServe} turns into a 400.
     */
    private static String decodeSegment(String raw, int start, int end) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(end - start);
        int i = start;
        while (i < end) {
            char c = raw.charAt(i);
            if (c == '&' || c == '#') {
                break; // the parser ends the segment here
            }
            if (c == '+') {
                out.write(' ');
                i++;
            } else if (c == '%') {
                if (i + 2 >= end) {
                    return null; // parser guard: (pos + 2 < limit) fails, then b == '%' -> null
                }
                int hi = hexDigit(raw.charAt(i + 1));
                int lo = hexDigit(raw.charAt(i + 2));
                if (hi < 0 || lo < 0) {
                    return null; // decodeHex throws, the parser catches it and returns null
                }
                out.write((hi << 4) + lo);
                i += 3;
            } else {
                out.write(c & 0xFF);
                i++;
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    /**
     * Rate-limit cost of a request. Cheap endpoints cost 1; the deep chain scans and the VM
     * dry-run cost proportionally more so a single client cannot drive orders of magnitude more
     * work than the flat per-request budget implies (audit M2).
     */
    static int requestCost(HttpRequest request) {
        return requestCost(null, request);
    }

    /**
     * As {@link #requestCost(HttpRequest)}, with the node available so byte-sized responses
     * (the state-snapshot chunk) can be charged proportionally to the bytes they will serve.
     */
    static int requestCost(NodeService node, HttpRequest request) {
        String path = routingKey(request);
        return requestCost(node, request, path, RoutePolicy.lookup(request, path));
    }

    /**
     * As above, against a {@link #routingKey(HttpRequest)} and a {@link RoutePolicy.Route} the
     * caller already resolved — the middleware resolves both once per request and hands the same
     * values to every classifier.
     */
    private static int requestCost(NodeService node, HttpRequest request, String path, RoutePolicy.Route route) {
        if (path == null) {
            return 1; // unroutable: the router rejects it before any handler work
        }
        if ("/transaction".equals(path) || "/address_txs".equals(path)) {
            int depth = ExplorerApi.SCAN_DEPTH_DEFAULT;
            try {
                String d = request.getQueryParameter("depth");
                if (d != null && !d.isEmpty()) {
                    depth = Integer.parseInt(d.trim());
                }
            } catch (RuntimeException ignored) {
                // malformed depth: the handler will reject it; charge the default cost
            }
            depth = Math.max(1, Math.min(depth, ExplorerApi.SCAN_DEPTH_MAX));
            // These two scans decode up to `depth` FULL blocks from RocksDB under the consensus lock
            // (ExplorerApi.findTransaction / addressTransactions call node.block(h) per height, worst
            // case a never-matching txid/address running the whole depth) — the same cost class as
            // /blocks and /stats, which are weighted ~1 unit per block decoded. The old depth/20
            // (SCAN_COST_PER_BLOCKS, a light header-scan rate) under-weighted them ~20x, so one IP
            // could drive ~20x the lock-guarded block decodes/s the aggregate readGate was sized to
            // admit. Weight by the blocks actually read (audit: explorer full-block scans under-weighted).
            return depth;
        }
        // /sync and /headers were left at cost 1 by the M2 fix, yet they are the heaviest read
        // endpoints: /sync reads and buffers up to BLOCKS_PER_FETCH full blocks (each up to
        // MAX_BLOCK_SIZE) and /headers does up to BLOCK_HEADERS_PER_FETCH block reads. Weight both
        // by their requested range so one IP cannot drive hundreds of full-block reads per token
        // (audit: unweighted amplification on the block-serving paths).
        if ("/sync".equals(path)) {
            return rangeCost(request, 1, Constants.BLOCKS_PER_FETCH); // full-block reads: ~1 per block
        }
        if ("/headers".equals(path)) {
            return rangeCost(request, ExplorerApi.SCAN_COST_PER_BLOCKS, Constants.BLOCK_HEADERS_PER_FETCH);
        }
        // The explorer read endpoints also fully decode blocks from RocksDB under the consensus lock
        // (ChainEngine.blockAt), yet were left at cost 1 by the M2 weighting pass. /blocks serves up to
        // BLOCKS_RANGE_MAX full blocks and /stats reads STATS_WINDOW of them per call, so at cost 1 one
        // IP could drive tens of thousands of lock-guarded block decodes/s, contending block production
        // and sync. Weight them by the blocks they actually read (audit 5th-pass, net Finding 2).
        if ("/blocks".equals(path)) {
            return rangeCost(request, 1, ExplorerApi.BLOCKS_RANGE_MAX); // full-block reads: ~1 unit per block
        }
        // /logs was left at cost 1, yet its fromHeight cursor scan walks up to LOG_SCAN_WINDOW
        // heights × 3 event sources (contract + box + token) per call (audit F2). Weight the
        // cursor scan by its bounded span — the /logs request carries no end parameter, so the
        // served span is the window cap itself; a single-height lookup stays at cost 1. Not added
        // to the aggregate read gate below: the event sources are per-height map/store reads, not
        // full-block decodes under the consensus lock, so the readGate's rationale does not apply.
        if ("/logs".equals(path)) {
            try {
                String height = request.getQueryParameter("height");
                if (height != null && !height.isEmpty()) {
                    return 1;
                }
            } catch (RuntimeException ignored) {
                // malformed query: the handler rejects it; charge the bounded-scan cost
            }
            return NodeService.LOG_SCAN_WINDOW;
        }
        // Everything else is a flat weight declared in RoutePolicy; an unmatched path costs 1.
        if (route != null && route.cost() != RoutePolicy.Cost.DYNAMIC) {
            return route.cost();
        }
        // /state/snapshot/chunk serves a ~MiB-scale binary chunk (the peer-side fetch cap is
        // 16 MiB); a flat per-request cost is a bandwidth amplifier (audit F3). Charge
        // proportionally to the chunk's actual size when it is resolvable at the gate.
        if ("/state/snapshot/chunk".equals(path)) {
            return snapshotChunkCost(node, request);
        }
        // /scan/boxes examines up to BOX_SCAN_WINDOW boxes per call (bounded store reads, no
        // consensus lock but real disk I/O) — leaving it at cost 1 let a client drive ~512k
        // reads/s inside its 1000 req/s budget (audit: scan cost under-weighted). Weight it like
        // the /logs cursor scan (~1 unit per 4 reads), so the same budget admits ~7 scans/s.

        // /boxes and /tokens fan one request out into ~101 and ~201 CONSENSUS-LOCKED store reads
        // (see the constants). They sat at the default cost of 1 — cheaper per lock acquisition
        // than any other read in the table — because nothing ties registering a route to weighting
        // it (audit: unclassified routes fall through to 1).
        return 1;
    }

    /**
     * The state-changing/operator routes gated by {@code RHIZOME_API_TOKEN} when configured
     * (audit F4). The P2P protocol endpoints ({@code /sync}, {@code /headers}, {@code /blocks},
     * {@code /peers}, {@code /block_count}, {@code /total_work}) deliberately stay open so
     * peering keeps working. Note {@code /submit} and {@code /add_transaction*} are NOT gated
     * ({@link RoutePolicy.Guard#INGEST}): gossip-learned peers never hold the token, so gating
     * them stops convergence; they are defended by their budgets and the push-strike table.
     *
     * <p>With {@code protectReads} it instead gates EVERY route (any method) — the
     * RHIZOME_PROTECT_READS private-node switch: the read surface (stats, balances, SSE logs) is
     * otherwise public by design even with a token configured (audit: no read protection). The
     * static SPA/docs shell is EXEMPT ({@link RoutePolicy.Guard#SPA_SHELL}): a browser cannot
     * attach a bearer to a plain navigation, so gating {@code /} or {@code /dashboard/app.js}
     * would make the embedded explorer unreachable (audit 17th pass). The shell is static content
     * identical for every client; the SPA's own fetches ({@code /stats}, {@code /blocks}, …) carry
     * the bearer and stay gated.
     *
     * <p>An unroutable path ({@code route == null}) is gated under protectReads and ungated
     * otherwise, exactly as before: the router answers 400/404 for it either way.
     */
    private static boolean isTokenProtectedRoute(RoutePolicy.Route route, boolean protectReads) {
        if (protectReads) {
            // Private node: everything but the static shell, including a path that matches no
            // route (the router answers 404 for it either way).
            return !RoutePolicy.guarded(route, RoutePolicy.Guard.SPA_SHELL);
        }
        return RoutePolicy.guarded(route, RoutePolicy.Guard.OPERATOR);
    }

    /** Constant-time check of {@code Authorization: Bearer <token>} against the configured token. */
    private static boolean bearerMatches(HttpRequest request, String token) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.startsWith("Bearer ")) {
            return false;
        }
        // MessageDigest.isEqual: a naive equals() short-circuits on the first mismatch and leaks
        // the correct prefix via timing (audit F4).
        return java.security.MessageDigest.isEqual(
            header.substring("Bearer ".length()).getBytes(StandardCharsets.UTF_8),
            token.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Rate-limit cost of a start/end range request: its block span divided by {@code blocksPerUnit}.
     * A range that is missing, malformed, or larger than {@code maxRange} does no block-reading work
     * (the handler rejects it with 400 before touching the store), so it stays at the flat cost of 1
     * — only ranges the endpoint will actually serve are weighted by their span.
     */
    private static int rangeCost(HttpRequest request, int blocksPerUnit, int maxRange) {
        long start;
        long end;
        try {
            start = Long.parseLong(request.getQueryParameter("start").trim());
            end = Long.parseLong(request.getQueryParameter("end").trim());
        } catch (RuntimeException e) {
            return 1; // malformed/missing: the handler rejects it, charge the default
        }
        long range = end - start + 1;
        if (range < 1 || range > maxRange) {
            return 1; // out of range: rejected cheaply, no store reads
        }
        return (int) Math.max(1, range / blocksPerUnit);
    }

    /**
     * Rate-limit cost of serving one state-snapshot chunk, proportional to the bytes actually
     * served: {@code ceil(chunkBytes / 64 KiB)} floored at {@link #SNAPSHOT_CHUNK_MIN_COST}, so
     * the per-IP token budget maps to a bounded egress rate (audit F3 — a flat cost let one IP
     * pull ~200 MiB/s at the default 1000 units/s). Falls back to the flat
     * {@link #SNAPSHOT_CHUNK_COST} when the chunk is not resolvable at the gate — no snapshot
     * materialised, or a missing/malformed/out-of-range index — because the handler then
     * answers 404/400 without serving any chunk bytes. Only the chunk's recorded length is
     * read here (the in-RAM spool index); the chunk bytes themselves are never touched at
     * the gate.
     */
    private static int snapshotChunkCost(NodeService node, HttpRequest request) {
        var snap = node == null ? null : node.materializedSnapshot();
        if (snap == null) {
            return SNAPSHOT_CHUNK_COST; // 404 path: flat
        }
        long index;
        try {
            String raw = request.getQueryParameter("index");
            if (raw == null) {
                return SNAPSHOT_CHUNK_COST; // the handler rejects it cheaply
            }
            index = Long.parseLong(raw.trim());
        } catch (RuntimeException e) {
            return SNAPSHOT_CHUNK_COST; // malformed: the handler rejects it cheaply
        }
        if (index < 0 || index >= snap.chunkCount()) {
            return SNAPSHOT_CHUNK_COST; // 400/404 path: flat
        }
        long units = (snap.chunkLength((int) index) + CHUNK_COST_UNIT_BYTES - 1)
            / CHUNK_COST_UNIT_BYTES;
        return (int) Math.min(Integer.MAX_VALUE, Math.max(SNAPSHOT_CHUNK_MIN_COST, units));
    }

    /**
     * The identity a scan request acts under: the client key, honouring the trusted-proxy XFF hop,
     * plus the optional {@code X-Scan-Owner} secret that makes ownership independent of the source
     * address (audit B-5). A header rather than a query parameter: the value is a capability, and
     * query strings end up in access logs, proxies and browser history.
     */
    private static ScanRegistry.Owner scanOwner(HttpRequest request, boolean trustXff) {
        String secret;
        try {
            secret = request.getHeader(H_SCAN_OWNER);
        } catch (RuntimeException e) {
            secret = null;
        }
        if (secret != null && secret.length() > SCAN_OWNER_MAX_CHARS) {
            secret = secret.substring(0, SCAN_OWNER_MAX_CHARS);
        }
        return ScanRegistry.Owner.of(clientKey(request, trustXff), secret);
    }

    /**
     * Runs a push-body decode; a failure records a push strike for the client before rethrowing
     * (the 400 comes from the caller's guard). Without it junk bodies died at decode, never
     * reached submit*, and so never struck (audit: decode failures free).
     */
    private static <T> T decodeOrStrike(NodeService node, String client, java.util.function.Supplier<T> decode) {
        try {
            return decode.get();
        } catch (RuntimeException e) {
            node.notePushFault(client);
            throw e;
        }
    }

    /**
     * Charges the aggregate mempool-signature budget for a decoded transaction, then submits it. The
     * client's share was charged by the middleware before the decode. A replay is refused first (see
     * {@link #replayRefused}). A transaction the pool already holds is answered {@code ALREADY_IN_QUEUE}
     * without a fresh verification bound, so it takes no aggregate unit (API-14); every other one is
     * charged before the pool verifies its signature.
     */
    private static HttpResponse admitTransaction(NodeService node, Transaction t, String client, boolean tracked) {
        if (tracked && node.isReplayedPush(client, t.hash())) {
            return replayRefused();
        }
        if (!node.isPooled(t) && !node.tryMempoolSigBudget()) {
            return errorJson(429, "transaction throttled");
        }
        return statusResponse(node.submitTransaction(t, client, tracked));
    }

    /**
     * The answer to a push its client already made past the free allowance ({@link PushStrikeTable#isReplay}),
     * given before the engine or the pool runs and without a strike. A 400, which a gossip sender takes as
     * a refusal of the one item, not a 429 it would count toward pacing.
     */
    private static HttpResponse replayRefused() {
        return errorJson(400, "push replayed");
    }

    /**
     * Whether this request is a direct loopback client: this host itself, with no trusted proxy in
     * front of it. A forwarded hop is never this host, so it is never exempt. This is the ONE predicate
     * behind both the per-client share exemption ({@link #clientShareKey}) and the replay exemption
     * ({@link #replayTracked}), so the two cannot disagree. Co-located nodes share this address and
     * relay one another's blocks, which is why they are exempt. Safe only while loopback means this
     * host: assemble() refuses a loopback bind that names a non-loopback host (RHIZOME_ADVERTISE /
     * RHIZOME_ALLOWED_HOSTS) without TRUST_XFF, token or no token, and with TRUST_XFF the key is the
     * forwarded hop, never loopback. That refusal is a textual heuristic, not a guarantee — a proxy
     * fronting a node that names no public host (Host allowlist off) is not detected, and all its
     * clients would arrive here as this exempt loopback host.
     */
    static boolean directLoopback(HttpRequest request, boolean trustXff) {
        try {
            java.net.InetAddress addr = clientAddress(request, trustXff);
            return !trustXff && addr != null && addr.isLoopbackAddress();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Whether a push's repeats count as replays: every client except a direct loopback one (see
     * {@link #directLoopback}), whose co-located peers relay one another's blocks under one address.
     */
    static boolean replayTracked(HttpRequest request, boolean trustXff) {
        return !directLoopback(request, trustXff);
    }

    /**
     * Key for the per-client share of each aggregate bucket: the IPv6 /48 (a site allocation of
     * 2^16 /64s, so rotating /64s buys no extra share) or the IPv4 address. {@code null} for a direct
     * loopback client, which is exempt from the share (see {@link #directLoopback}).
     */
    static String clientShareKey(HttpRequest request, boolean trustXff) {
        if (directLoopback(request, trustXff)) {
            return null;
        }
        try {
            java.net.InetAddress addr = clientAddress(request, trustXff);
            if (addr != null && addr.getAddress().length == 16) {
                return clientSubnetKey(request, trustXff);
            }
        } catch (RuntimeException e) {
            // fall through to the plain key
        }
        return clientKey(request, trustXff);
    }

    /**
     * The client key. When {@code trustXff}, the RIGHT-most
     * {@code X-Forwarded-For} hop replaces the socket address — for nodes only reachable
     * through a trusted reverse proxy (audit: no reverse-proxy support). The header value is
     * parsed as an IP LITERAL ONLY (never via a DNS lookup, which a spoofed hostname would
     * otherwise trigger on the event loop); anything unparsable falls back to the socket
     * address, so a forged header can only miskey its own sender, never target a victim's
     * budget.
     */
    private static String clientKey(HttpRequest request, boolean trustXff) {
        // getRemoteAddress() runs a checkNotNull under ActiveJ's CHECKS flag, so a
        // request with no live connection (tests, in-process calls) throws instead
        // of returning null; treat any such request as a single "local" bucket.
        try {
            java.net.InetAddress addr = clientAddress(request, trustXff);
            if (addr == null) {
                return "local";
            }
            byte[] b = addr.getAddress();
            if (b.length == 16) {
                // Key IPv6 clients by their /64 prefix: a single allocation hands out 2^64
                // addresses, so keying by the full address would let one host spray the
                // client table and (pre-fail-closed) evade the limiter (audit M1).
                StringBuilder sb = new StringBuilder("v6:");
                for (int i = 0; i < 8; i++) {
                    sb.append(Character.forDigit((b[i] >> 4) & 0xF, 16)).append(Character.forDigit(b[i] & 0xF, 16));
                }
                return sb.toString();
            }
            return addr.getHostAddress();
        } catch (RuntimeException e) {
            return "local";
        }
    }

    /**
     * Aggregate key one tier up from {@link #clientKey}: the IPv6 /48 (first 6 bytes of the
     * address) — the typical ISP/site allocation, which hands out 2^16 /64s — or the IPv4 /24.
     * The per-client SSE cap keys on the /64 (or the full v4 address), so rotating inside the
     * site allocation could still exhaust the global subscriber cap: ~64 IPv4 addresses suffice
     * at 4 streams each against a 256-slot hub, and a /48 trivially so. This second tier bounds
     * the site in aggregate on both families (audit F5; v4 gap closed in the SSE-cap pass).
     */
    private static String clientSubnetKey(HttpRequest request, boolean trustXff) {
        try {
            java.net.InetAddress addr = clientAddress(request, trustXff);
            if (addr == null) {
                return "local";
            }
            byte[] b = addr.getAddress();
            if (b.length == 16) {
                StringBuilder sb = new StringBuilder("v6net:");
                for (int i = 0; i < 6; i++) {
                    sb.append(Character.forDigit((b[i] >> 4) & 0xF, 16)).append(Character.forDigit(b[i] & 0xF, 16));
                }
                return sb.toString();
            }
            return "v4net:" + (b[0] & 0xFF) + "." + (b[1] & 0xFF) + "." + (b[2] & 0xFF);
        } catch (RuntimeException e) {
            return "local";
        }
    }

    private static final HttpHeader H_X_FORWARDED_FOR = HttpHeaders.of("X-Forwarded-For");

    /**
     * The address identifying this request's client: the socket address, or — when
     * {@code trustXff} and an {@code X-Forwarded-For} header is present — the RIGHT-most hop of
     * that header (the one our own proxy appended; everything left of it is client-supplied), resolved by {@link #resolveXffHop} as an IP LITERAL only (never a hostname,
     * so no DNS lookup can be triggered on the event loop by a spoofed header). An absent or
     * unparsable hop falls back to the socket address: a client can then only miskey itself.
     *
     * <p>So do SEVERAL {@code X-Forwarded-For} lines, which a proxy produces when it adds its own
     * instead of overwriting the client's (HAProxy's {@code option forwardfor}). ActiveJ's header
     * table does not keep their order — {@code getHeader} answers the first, and the request's other
     * headers can swap them when the table grows — so nothing here tells the proxy's line from a
     * forged one, and believing either would let a client choose its own identity (API-24).
     */
    static java.net.InetAddress clientAddress(HttpRequest request, boolean trustXff) { // package-private for tests
        java.net.InetAddress socket = request.getRemoteAddress();
        if (!trustXff) {
            return socket;
        }
        String xff = null;
        try {
            for (var header : request.getHeaders()) {
                if (H_X_FORWARDED_FOR.equals(header.getKey())) {
                    if (xff != null) {
                        return socket;
                    }
                    xff = header.getValue().toString();
                }
            }
        } catch (RuntimeException e) {
            return socket;
        }
        return resolveXffHop(socket, xff);
    }

    /**
     * The XFF right-most hop resolved to an address, or {@code socket} when the header is absent or
     * carries no usable literal (package-private for tests). IPv4 hops are parsed octet-by-octet
     * with a 0..255 range check and built via {@link java.net.InetAddress#getByAddress(byte[])}:
     * a dotted quad with an overflowing octet ({@code 300.1.1.1}) is NOT an IPv4 literal, and
     * handing it to {@code getByName} would fall back to a BLOCKING resolver lookup of it as a
     * hostname — seconds of event-loop stall per spoofed request, a worse DoS than the
     * rate-limit evasion this flag exists to prevent (audit 17th pass). A value containing
     * {@code ':'} reaches {@code getByName} only when its shape is an IPv6 literal (optionally
     * bracketed, see {@link #isIpv6LiteralShape}); any other value containing {@code ':'} keeps the
     * socket address, because {@code getByName} hands a value whose first character is not a hex
     * digit or {@code ':'} (such as the port-suffixed {@code proxy.example.com:443}) to the platform
     * resolver.
     */
    static java.net.InetAddress resolveXffHop(java.net.InetAddress socket, String xff) {
        if (xff == null) {
            return socket;
        }
        try {
            // Right-most: a proxy that appends ($proxy_add_x_forwarded_for) puts the address it
            // actually saw LAST; the left side is whatever the client chose to send.
            int comma = xff.lastIndexOf(',');
            String first = (comma < 0 ? xff : xff.substring(comma + 1)).trim();
            if (first.indexOf(':') >= 0) {
                // IPv6 literal only. getByName hands a value whose first character is not a hex digit
                // or ':' to the name service (a port-suffixed name such as "proxy:443"), so only the
                // literal shape reaches it.
                return isIpv6LiteralShape(first) ? java.net.InetAddress.getByName(first) : socket;
            }
            byte[] v4 = parseIpv4Literal(first);
            if (v4 == null) {
                return socket; // hostname or junk: never resolved (no DNS on the loop)
            }
            return java.net.InetAddress.getByAddress(v4);
        } catch (RuntimeException | java.net.UnknownHostException e) {
            return socket;
        }
    }

    /** Whether an XFF hop containing ':' is shaped like an IPv6 literal, optionally bracketed. */
    static boolean isIpv6LiteralShape(String hop) {
        String v = hop.startsWith("[") && hop.endsWith("]") ? hop.substring(1, hop.length() - 1) : hop;
        if (v.isEmpty() || (Character.digit(v.charAt(0), 16) < 0 && v.charAt(0) != ':')) {
            return false;
        }
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (Character.digit(c, 16) < 0 && c != ':' && c != '.') {
                return false;
            }
        }
        return true;
    }

    /**
     * Parses {@code a.b.c.d} — four decimal octets, each 0..255 — into 4 bytes, or returns
     * {@code null} when the value is not a valid dotted quad. Leading zeros parse as decimal
     * ({@code 010.0.0.1} → {@code 10.0.0.1}), exactly like the JDK literal parser; hex and
     * shorthand forms are rejected.
     */
    static byte[] parseIpv4Literal(String s) { // package-private for tests
        byte[] out = new byte[4];
        int start = 0;
        for (int i = 0; i < 4; i++) {
            int end = i < 3 ? s.indexOf('.', start) : s.length();
            if (end < 0 || end - start < 1 || end - start > 3) {
                return null; // missing dot, or an empty / over-long octet
            }
            int value = 0;
            for (int j = start; j < end; j++) {
                char c = s.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                value = value * 10 + (c - '0');
            }
            if (value > 255) {
                return null; // octet overflow: not a literal — getByName would DNS-resolve it
            }
            out[i] = (byte) value;
            start = end + 1;
        }
        return out;
    }
}
