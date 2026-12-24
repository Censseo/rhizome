package rhizome.node;

import io.activej.http.HttpMethod;
import io.activej.http.HttpRequest;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.activej.http.HttpMethod.GET;
import static io.activej.http.HttpMethod.POST;

/**
 * What each HTTP route costs the node and which cross-cutting checks apply to it — declared once,
 * as data.
 *
 * <p>This policy used to live in five hand-maintained lists of path literals inside the middleware
 * ({@code requestCost}, {@code isConsensusLockRead}, {@code isTokenProtectedRoute},
 * {@code isPeerProtocolRequest}, and a since-removed SPA-shell check), each with a permissive
 * fallthrough. Nothing
 * tied registering a route to classifying it, so a route omitted from a list was not a compile
 * error, not a test failure, and not visible in review — it simply became free, or ungated, or
 * Host-checked on the wrong side. Two of the 41 routes had drifted that way: {@code /boxes} and
 * {@code /tokens} sat at the default cost of 1 while fanning out into ~101 and ~201 consensus-locked
 * store reads.
 *
 * <p>{@code RoutePolicyCompletenessTest} asserts this table and the servlet's routing table describe
 * exactly the same set of routes, so adding a route without classifying it fails the build.
 *
 * <p>Costs are in rate-limiter units. The project's weighting rule is roughly one unit per four
 * bounded store reads, which is where {@code /scan/boxes} gets {@code BOX_SCAN_WINDOW / 4} and
 * {@code /boxes} and {@code /tokens} get 25 and 50. Routes whose work depends on the request carry
 * {@link Cost#DYNAMIC} and are priced by {@code NodeApi.requestCost}.
 */
final class RoutePolicy {

    private RoutePolicy() {
    }

    /** A cross-cutting check the middleware applies to a route. */
    enum Guard {
        /**
         * Operator surface, gated by RHIZOME_API_TOKEN even when protectReads is off:
         * {@code /add_peer}, {@code /scan/*}, {@code /call_readonly}. Nothing a gossiping peer
         * legitimately sends belongs here.
         */
        OPERATOR,
        /**
         * Public ingest: {@code /submit} and {@code /add_transaction*}. Deliberately NOT
         * token-gated: a token-posture node must keep receiving gossip from peers that cannot hold
         * its token (gossip-learned peers never receive RHIZOME_PEER_TOKEN, by design), so the
         * defence here is the budgets and the strike table, not a bearer — each ingest route
         * therefore carries a SUBMIT or MEMPOOL budget and PUSH_SHED. Gated only under protectReads.
         */
        INGEST,
        /**
         * Static SPA/docs content: exempt from protectReads, since a navigation carries no
         * bearer. Covers {@code GET /}, {@code /dashboard} and {@code /docs} (no trailing slash —
         * ActiveJ hangs a wildcard route off the node itself, so both reach the same static
         * handler as the {@code /dashboard/*}/{@code /docs/*} trees), and the asset trees
         * themselves.
         */
        SPA_SHELL,
        /**
         * Exempt from the Host allowlist — peers legitimately send arbitrary Host headers. The
         * P2P protocol surface: endpoints a peer's sync/PEX/gossip clients call. They fail open
         * on the Host-allowlist check (audit F6) because peers send whatever Host (and no Origin)
         * — gating them would break peering. Everything else (the browser-reachable data
         * endpoints) is Host-checked when an allowlist is configured.
         */
        PEER_PROTOCOL,
        /**
         * Charged against the process-wide aggregate read budget (NodeService.tryReadBudget) so a
         * distributed flood can't sum past the per-IP limiter and pin the event loop / contend
         * the consensus lock (audit 5th-pass, net Finding 2). The family: the browser-facing
         * explorer reads ({@code /stats}, {@code /blocks}, {@code /block}, {@code /transaction},
         * {@code /address_txs}), which fully decode blocks from RocksDB under the consensus lock;
         * the peer-serving heavyweights {@code /sync}, {@code /headers} and
         * {@code /state/snapshot/chunk}, which run the same lock-guarded store reads per block
         * served and amplify egress by up to hundreds of blocks (or ~16 MiB) per request; and the
         * box/token listings {@code /boxes} and {@code /tokens}, which fan one request into ~101
         * and ~201 lock-guarded store reads. Deliberately NOT here: {@code /scan/boxes} and
         * {@code /logs} — the former runs OUTSIDE the consensus lock behind the stamp seqlock,
         * the latter does per-height map/store reads rather than lock-guarded block decodes; this
         * budget bounds lock contention specifically, not store I/O in general.
         */
        READ_BUDGET,
        /**
         * Charged against the peer-sync serving bucket (NodeService.trySyncBudget), separate from
         * {@link #READ_BUDGET} so explorer reads and peer catch-up cannot shed each other:
         * {@code /sync}, {@code /headers}, {@code /blocks}, {@code /block}, {@code /orphan},
         * {@code /state/snapshot/chunk}.
         */
        SYNC_BUDGET,
        /**
         * Charged against the aggregate submit budget by the middleware, after the Host and CSRF
         * refusals and before the {@code /submit} body decodes (audit S6, API-14). A refused request
         * costs nothing; an undecodable one spends its unit and earns a strike. PUSH_SHED still
         * applies first.
         */
        SUBMIT_BUDGET,
        /**
         * Charged against the mempool-signature budget in two steps. The middleware debits the
         * client's share after the Host and CSRF refusals and before the transaction is queued for
         * decode, so one client cannot fill the ingest queue {@code /submit} shares. The
         * {@code /add_transaction} handlers debit the aggregate in {@code NodeApi.admitTransaction}
         * after the body decodes (the pool-held check needs the decoded transaction) and before the
         * pool verifies the signature. A transaction the pool already holds takes no aggregate unit
         * (API-14).
         */
        MEMPOOL_BUDGET,
        /**
         * Subject to the push-abuse early shed: the two tx ingests plus {@code /submit}, refused
         * BEFORE the token check and the body decode for the strike window of a client that kept
         * feeding invalid blocks / corrupt-signature transactions (audit: gossip push ban-score).
         * A per-client-key shed, never an aggregate gate, so honest peers are unaffected.
         */
        PUSH_SHED,
    }

    /** Flat rate-limit cost, or {@link #DYNAMIC} when the request itself determines it. */
    static final class Cost {
        static final int DYNAMIC = -1;

        private Cost() {
        }
    }

    record Route(HttpMethod method, String path, int cost, Set<Guard> guards) {
        Route {
            guards = guards.isEmpty() ? Set.of() : EnumSet.copyOf(guards);
        }

        boolean has(Guard g) {
            return guards.contains(g);
        }

        /** "/dashboard/*" matches "/dashboard" and everything under it. */
        boolean wildcard() {
            return path.endsWith("/*");
        }

        String base() {
            return wildcard() ? path.substring(0, path.length() - 2) : path;
        }
    }

    private static Route get(String path, int cost, Guard... guards) {
        return new Route(GET, path, cost, guards.length == 0 ? Set.of() : EnumSet.of(guards[0], guards));
    }

    private static Route post(String path, int cost, Guard... guards) {
        return new Route(POST, path, cost, guards.length == 0 ? Set.of() : EnumSet.of(guards[0], guards));
    }

    /**
     * Every route the node serves. Order is the servlet's registration order, purely for reading;
     * lookup is by (method, path).
     */
    static final List<Route> ROUTES = List.of(
        get("/", 1, Guard.SPA_SHELL),
        get("/dashboard", 1, Guard.SPA_SHELL),
        get("/dashboard/*", 1, Guard.SPA_SHELL),
        get("/docs/*", 1, Guard.SPA_SHELL),
        get("/stats", DashboardApi.STATS_WINDOW, Guard.READ_BUDGET),
        // Same cache, same cost as /stats: a pure text-rendering projection of the identical
        // per-tip StatsWindow, so it costs the read budget nothing beyond what /stats already
        // costs. Browser/scraper-reachable like /stats (not PEER_PROTOCOL), so it stays
        // Host-checked when an allowlist is configured.
        get("/metrics", DashboardApi.STATS_WINDOW, Guard.READ_BUDGET),
        get("/features", 1),
        // The /features shape: a constants read with no chain state behind it — per-IP cost 1,
        // no guards, no aggregate budget (007-emission-observability).
        get("/emission", 1),
        get("/blocks", Cost.DYNAMIC, Guard.SYNC_BUDGET, Guard.PEER_PROTOCOL),
        get("/block", 1, Guard.SYNC_BUDGET, Guard.PEER_PROTOCOL),
        get("/transaction", Cost.DYNAMIC, Guard.READ_BUDGET),
        get("/address_txs", Cost.DYNAMIC, Guard.READ_BUDGET),
        get("/contract", 1, Guard.READ_BUDGET),
        get("/wallet", 1, Guard.READ_BUDGET),
        get("/block_count", 1, Guard.PEER_PROTOCOL),
        get("/total_work", 1, Guard.PEER_PROTOCOL),
        get("/difficulty", 1),
        get("/mempool", 1),
        get("/info", 1, Guard.PEER_PROTOCOL),
        get("/peers", 1, Guard.PEER_PROTOCOL),
        post("/add_peer", NodeApi.ADD_PEER_COST, Guard.OPERATOR, Guard.PEER_PROTOCOL),
        get("/box", 1, Guard.READ_BUDGET),
        get("/boxes", NodeApi.BOXES_COST, Guard.READ_BUDGET),
        post("/scan/register", 1, Guard.OPERATOR),
        post("/scan/deregister", 1, Guard.OPERATOR),
        get("/scan/list", 1),
        // Weighted but NOT read-gated on purpose: ChainEngine.scanBoxes runs outside the consensus
        // lock behind the stamp seqlock, so it contends nothing that budget protects.
        get("/scan/boxes", NodeService.BOX_SCAN_WINDOW / 4),
        get("/token", 1, Guard.READ_BUDGET),
        get("/token_balance", 1, Guard.READ_BUDGET),
        get("/tokens", NodeApi.TOKENS_COST, Guard.READ_BUDGET),
        get("/state", 1, Guard.READ_BUDGET),
        get("/state/proof", 1, Guard.READ_BUDGET),
        get("/state/snapshot/info", 1, Guard.PEER_PROTOCOL),
        get("/state/snapshot/chunk", Cost.DYNAMIC, Guard.SYNC_BUDGET, Guard.PEER_PROTOCOL),
        // Weighted by its bounded cursor scan, ungated for the same reason as /scan/boxes: these
        // are per-height map reads, not lock-guarded block decodes.
        get("/logs", Cost.DYNAMIC),
        get("/logs/stream", 1),
        post("/call_readonly", NodeApi.CALL_READONLY_COST, Guard.OPERATOR),
        get("/sync", Cost.DYNAMIC, Guard.SYNC_BUDGET, Guard.PEER_PROTOCOL),
        get("/headers", Cost.DYNAMIC, Guard.SYNC_BUDGET, Guard.PEER_PROTOCOL),
        get("/orphan", NodeApi.ORPHAN_COST, Guard.SYNC_BUDGET, Guard.PEER_PROTOCOL),
        post("/add_transaction_json", NodeApi.TX_SUBMIT_COST,
            Guard.INGEST, Guard.PUSH_SHED, Guard.MEMPOOL_BUDGET, Guard.PEER_PROTOCOL), // aggregate debited by admitTransaction
        post("/add_transaction", NodeApi.TX_SUBMIT_COST,
            Guard.INGEST, Guard.PUSH_SHED, Guard.MEMPOOL_BUDGET, Guard.PEER_PROTOCOL), // aggregate debited by admitTransaction
        post("/submit", NodeApi.SUBMIT_COST,
            Guard.INGEST, Guard.PUSH_SHED, Guard.SUBMIT_BUDGET, Guard.PEER_PROTOCOL));

    private static final Map<String, Map<HttpMethod, Route>> EXACT = index();
    private static final List<Route> WILDCARDS = ROUTES.stream()
        .filter(Route::wildcard)
        // Longest prefix first, so a nested wildcard would win over its ancestor.
        .sorted((a, b) -> Integer.compare(b.base().length(), a.base().length()))
        .toList();

    private static Map<String, Map<HttpMethod, Route>> index() {
        Map<String, Map<HttpMethod, Route>> byPath = new LinkedHashMap<>();
        for (Route r : ROUTES) {
            if (!r.wildcard()) {
                byPath.computeIfAbsent(r.path(), p -> new java.util.EnumMap<>(HttpMethod.class))
                    .put(r.method(), r);
            }
        }
        return byPath;
    }

    /**
     * The route a request will be dispatched to, or {@code null} when nothing matches.
     *
     * <p>{@code path} must be a {@code NodeApi.routingKey}, i.e. the decoded path the ActiveJ
     * router itself matches on — not {@code HttpRequest.getPath()}.
     */
    static Route lookup(HttpMethod method, String path) {
        if (path == null) {
            return null;
        }
        Map<HttpMethod, Route> byMethod = EXACT.get(path);
        if (byMethod != null && byMethod.containsKey(method)) {
            return byMethod.get(method);
        }
        for (Route r : WILDCARDS) {
            if (r.method() == method && (path.equals(r.base()) || path.startsWith(r.base() + "/"))) {
                return r;
            }
        }
        return null;
    }

    static Route lookup(HttpRequest request, String path) {
        return lookup(request.getMethod(), path);
    }

    /** Whether {@code route} carries {@code guard}; an unmatched route carries none. */
    static boolean guarded(Route route, Guard guard) {
        return route != null && route.has(guard);
    }
}
