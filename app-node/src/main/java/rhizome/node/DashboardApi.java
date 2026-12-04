package rhizome.node;

import io.activej.http.HttpHeader;
import io.activej.http.HttpHeaders;
import io.activej.http.HttpResponse;

import rhizome.core.block.BlockImpl;
import rhizome.core.serialization.JsonSink;
import rhizome.core.serialization.JsonSink.Key;

import static rhizome.node.ApiResponses.json;
import static rhizome.node.ApiResponses.text;

/**
 * Browser-facing dashboard endpoints: the embedded SPA assets (with their
 * security headers) plus the {@code /stats} overview and {@code /features}
 * capability discovery the UI bootstraps from.
 *
 * <p>Bodies are written with {@link JsonSink} instead of an {@code org.json} tree — see that
 * class's Javadoc. The size-hint constants below are allocation hints only: {@link JsonSink}
 * grows its buffer automatically, so an under-estimate just costs a doubling, not a correctness
 * bug.
 */
final class DashboardApi {

    // Security headers for the browser-facing dashboard. The SPA loads only same-origin
    // scripts/styles (no inline <script>), talks only to its own node (fetch + SSE), and
    // uses inline style attributes — hence 'unsafe-inline' for style only. frame-ancestors
    // 'none' + X-Frame-Options DENY block clickjacking; a restrictive CSP contains any
    // injected markup and stops an attacker's inline script from reading wallet keys.
    private static final HttpHeader H_CSP = HttpHeaders.of("Content-Security-Policy");
    private static final HttpHeader H_XFO = HttpHeaders.of("X-Frame-Options");
    private static final HttpHeader H_REFERRER = HttpHeaders.of("Referrer-Policy");
    private static final String DASHBOARD_CSP =
        "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; "
        + "script-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";

    /** How many recent blocks the /stats aggregates cover (block time, tx rate). */
    static final int STATS_WINDOW = 32;

    // -- JsonSink field keys, pre-encoded once per call site (see JsonSink's class Javadoc) ----
    private static final Key K_CHAIN_ID = Key.of("chainId");
    private static final Key K_NETWORK = Key.of("network");
    private static final Key K_HEIGHT = Key.of("height");
    private static final Key K_TIP_HASH = Key.of("tipHash");
    private static final Key K_DIFFICULTY = Key.of("difficulty");
    private static final Key K_TOTAL_WORK = Key.of("totalWork");
    private static final Key K_MEMPOOL = Key.of("mempool");
    private static final Key K_PEERS = Key.of("peers");
    private static final Key K_DESIRED_BLOCK_TIME_SEC = Key.of("desiredBlockTimeSec");
    private static final Key K_DECIMAL_SCALE_FACTOR = Key.of("decimalScaleFactor");
    private static final Key K_MINING_REWARD = Key.of("miningReward");
    private static final Key K_MAX_REORG_DEPTH = Key.of("maxReorgDepth");
    private static final Key K_LAST_BLOCK_TIMESTAMP = Key.of("lastBlockTimestamp");
    private static final Key K_AVG_BLOCK_INTERVAL_MS = Key.of("avgBlockIntervalMs");
    private static final Key K_WINDOW_BLOCKS = Key.of("windowBlocks");
    private static final Key K_WINDOW_TX_COUNT = Key.of("windowTxCount");
    private static final Key K_STORAGE_PERIOD_BLOCKS = Key.of("storagePeriodBlocks");
    private static final Key K_STORAGE_FEE_FACTOR = Key.of("storageFeeFactor");
    private static final Key K_MIN_VALUE_PER_BYTE = Key.of("minValuePerByte");
    private static final Key K_MAX_BOX_REGISTERS = Key.of("maxBoxRegisters");
    private static final Key K_STATE_ROOT = Key.of("stateRoot");
    private static final Key K_DEGRADED = Key.of("degraded");
    private static final Key K_REORG_IN_PROGRESS = Key.of("reorgInProgress");
    private static final Key K_INITIAL_SYNC_COMPLETE = Key.of("initialSyncComplete");
    private static final Key K_SYNC_ROUNDS_WITHOUT_PROGRESS = Key.of("syncRoundsWithoutProgress");
    private static final Key K_SYNC_PEERS_BANNED = Key.of("syncPeersBanned");
    private static final Key K_SYNC_ECLIPSED = Key.of("syncEclipsed");
    private static final Key K_SYNC_PROGRESS = Key.of("syncProgress");
    private static final Key K_PHASE = Key.of("phase");
    private static final Key K_DONE = Key.of("done");
    private static final Key K_TOTAL = Key.of("total");
    private static final Key K_TARGET_HEIGHT = Key.of("targetHeight");

    private static final Key K_DASHBOARD = Key.of("dashboard");
    private static final Key K_CONTRACTS = Key.of("contracts");
    private static final Key K_CONTRACT_QUERY = Key.of("contractQuery");
    private static final Key K_LOG_STREAM = Key.of("logStream");
    private static final Key K_AGENTS = Key.of("agents");
    private static final Key K_BOXES = Key.of("boxes");
    private static final Key K_TOKENS = Key.of("tokens");

    // -- JsonSink size hints (see class javadoc) -----------------------------------------------
    private static final int STATS_SIZE_HINT = 1024;
    private static final int FEATURES_SIZE_HINT = 192;
    // 15 metric lines, each carrying a "# TYPE ... gauge" comment line above the sample.
    private static final int METRICS_SIZE_HINT = 1024;

    private DashboardApi() {}

    static HttpResponse asset(DashboardAssets.Asset asset) {
        return HttpResponse.ok200()
            .withHeader(HttpHeaders.CONTENT_TYPE, asset.contentType())
            .withHeader(H_CSP, DASHBOARD_CSP)
            .withHeader(H_XFO, "DENY")
            .withHeader(ApiResponses.H_XCTO, "nosniff")
            .withHeader(H_REFERRER, "no-referrer")
            .withBody(asset.bytes())
            .build();
    }

    /**
     * One-call network overview for the dashboard: chain identity, tip state and
     * aggregates over the last {@link #STATS_WINDOW} blocks (average block interval,
     * transaction count). Everything here is already public via other endpoints —
     * this only saves the UI a request storm.
     */
    static HttpResponse stats(NodeService node) {
        long height = node.blockCount();
        var params = node.params();
        // The window aggregate (decodes STATS_WINDOW blocks) is cached by tip height in NodeService, so
        // repeated dashboard polls at the same tip don't re-decode the blocks.
        var window = node.statsWindow(STATS_WINDOW);
        long windowStart = window.windowStart();
        long txCount = window.txCount();
        long firstTs = window.firstTs();
        long lastTs = window.lastTs();
        long spanBlocks = height - windowStart;
        long avgIntervalMs = spanBlocks > 0 ? (lastTs - firstTs) / spanBlocks : 0;

        JsonSink sink = JsonSink.create(STATS_SIZE_HINT);
        sink.beginObject();
        sink.field(K_CHAIN_ID, node.chainId());
        sink.field(K_NETWORK, node.networkName());
        sink.field(K_HEIGHT, height);
        // The branch this node is on. Height, difficulty and (on a metastable split) total
        // work are all equal across camps mining at the same rate — the tip is the only
        // field that differs, so it is what makes a silent split observable.
        sink.hexUpper(K_TIP_HASH, node.tipHash().toBytes());
        sink.field(K_DIFFICULTY, node.difficulty());
        // totalWork stays a JSON STRING: it's a BigInteger that can exceed 2^53, and the
        // dashboard reads it with JS BigInt(s.totalWork) — DashboardApiTest asserts getString.
        sink.field(K_TOTAL_WORK, node.totalWork().toString());
        sink.field(K_MEMPOOL, node.mempoolSize());
        sink.field(K_PEERS, node.knownPeers().size());
        sink.field(K_DESIRED_BLOCK_TIME_SEC, params.desiredBlockTimeSec());
        sink.field(K_DECIMAL_SCALE_FACTOR, params.decimalScaleFactor());
        // Dispatch the way consensus dispatches (006-emission-fork-activation): when the curve
        // governs this height AND the parent header's supply is committed, report the
        // supply-aware reward the tip's coinbase actually paid; otherwise the geometric value.
        // Genesis (height == GENESIS_ID) has no parent header, so StatsWindowService reports
        // SUPPLY_ABSENT there — note that emissionCurveActiveAt(GENESIS_ID) can still be true
        // (mainnet/devnet schedule from height 1, i.e. genesis itself), but the
        // parentSupply == SUPPLY_ABSENT guard below falls back to the geometric value regardless,
        // since genesis pays no coinbase to look up. Sourced from the window cache (gated by tip
        // height, same as the aggregate above) rather than a fresh NodeService.header() call, so
        // repeated dashboard polls at the same tip don't re-take the engine lock for this field.
        long parentSupply = window.parentSupply();
        long miningReward = params.emissionCurveActiveAt(height) && parentSupply != BlockImpl.SUPPLY_ABSENT
            ? params.miningReward(height, parentSupply)
            : params.miningReward(height);
        sink.field(K_MINING_REWARD, miningReward);
        sink.field(K_MAX_REORG_DEPTH, params.maxReorgDepth());
        sink.field(K_LAST_BLOCK_TIMESTAMP, lastTs);
        sink.field(K_AVG_BLOCK_INTERVAL_MS, avgIntervalMs);
        sink.field(K_WINDOW_BLOCKS, height - windowStart + 1);
        sink.field(K_WINDOW_TX_COUNT, txCount);
        // Box economics the UI needs to build BOX_* transactions client-side.
        sink.field(K_STORAGE_PERIOD_BLOCKS, params.storagePeriodBlocks());
        sink.field(K_STORAGE_FEE_FACTOR, node.voteableParams()[0]);
        sink.field(K_MIN_VALUE_PER_BYTE, node.voteableParams()[1]);
        sink.field(K_MAX_BOX_REGISTERS, params.maxBoxRegisters());
        byte[] stateRoot = node.stateRoot();
        if (stateRoot == null) {
            sink.fieldNull(K_STATE_ROOT);
        } else {
            sink.hexLower(K_STATE_ROOT, stateRoot);
        }
        // Operator-visible degraded marker (e.g. failed reorg restore); null when healthy.
        String degraded = node.degradedState();
        if (degraded == null) {
            sink.fieldNull(K_DEGRADED);
        } else {
            sink.field(K_DEGRADED, degraded);
        }
        // A normal reorg window also pauses block production — distinguishable from degraded.
        sink.field(K_REORG_IN_PROGRESS, node.isReorgInProgress());
        // A node with configured peers takes no pushed block and mines nothing until its first sync
        // round has run (networking P-11): false is why a fresh miner is quiet after a restart.
        sink.field(K_INITIAL_SYNC_COMPLETE, node.initialSyncComplete());
        // Sync observability (testnet campaign S5): rounds with neither sync progress nor a
        // height advance, how many peers the last round skipped as banned, and whether it had
        // any usable sync source at all. A node wedged at a height with healthy peers shows a
        // climbing rounds-without-progress here in seconds instead of in a log post-mortem (a
        // gossip-fed healthy node stays at 0). syncEclipsed is reported separately because the
        // usual eclipse empties the registry (bans evict) rather than filling it with banned
        // entries, so the peer counts alone cannot tell it apart from a node still bootstrapping.
        sink.field(K_SYNC_ROUNDS_WITHOUT_PROGRESS, node.syncHealth().roundsWithoutProgress());
        sink.field(K_SYNC_PEERS_BANNED, node.syncHealth().peersSkippedBanned());
        sink.field(K_SYNC_ECLIPSED, node.syncHealth().eclipsed());
        // A catch-up round's position (header validation, then body apply), null otherwise: the
        // header phase leaves the height frozen for minutes while one core verifies proofs of work.
        var progress = node.syncProgress();
        if (progress == null) {
            sink.fieldNull(K_SYNC_PROGRESS);
        } else {
            sink.name(K_SYNC_PROGRESS);
            sink.beginObject();
            sink.field(K_PHASE, progress.phase());
            sink.field(K_DONE, progress.done());
            sink.field(K_TOTAL, progress.total());
            sink.field(K_TARGET_HEIGHT, progress.targetHeight());
            sink.endObject();
        }
        // The emission fragment, sourced from the SAME window cache as everything height-bound
        // above (window.height()/window.tipSupply() are one captured tip view) — so a stationary
        // dashboard poll takes no extra consensus lock for it, and the fragment is byte-identical
        // to the one /info serves (EmissionApi's single writer, spec FR-013).
        EmissionApi.writeEmissionFragment(sink, params, new EmissionApi.TipView(
            window.height(), window.tipSupply(), window.parentSupply(), window.tipDifficulty(),
            window.tipUncles()));
        sink.endObject();
        return json(sink);
    }

    /**
     * OpenMetrics/Prometheus-scrapeable projection of the SAME per-tip {@link
     * StatsWindowService.StatsWindow} cache /stats reads — a pure text rendering of values
     * /stats already exposes, so a scraper's poll costs the read budget nothing beyond what
     * /stats already costs: no new instrumentation, no new counters, no extra locking.
     *
     * <p>Null-vs-value follows /stats's own convention ({@code degraded}/{@code stateRoot}):
     * a figure the chain's state cannot support is omitted rather than fabricated as {@code 0}
     * or {@code -1} — {@code rhizome_supply_base_units} is absent on a chain that has not
     * committed a supply (the OpenMetrics analogue of a JSON {@code null}, since the text
     * exposition format has no null).
     */
    static HttpResponse metrics(NodeService node) {
        long height = node.blockCount();
        var params = node.params();
        // Same cache /stats reads (gated by tip height in NodeService) — a stationary scrape
        // re-decodes nothing.
        var window = node.statsWindow(STATS_WINDOW);
        long spanBlocks = height - window.windowStart();
        long avgIntervalMs = spanBlocks > 0 ? (window.lastTs() - window.firstTs()) / spanBlocks : 0;

        StringBuilder out = new StringBuilder(METRICS_SIZE_HINT);
        gauge(out, "rhizome_height", height);
        gauge(out, "rhizome_difficulty", node.difficulty());
        // Exact BigInteger detail stays only on /stats; here it is a float, as scrapers expect.
        gauge(out, "rhizome_total_work", node.totalWork().doubleValue());
        gauge(out, "rhizome_peers", node.knownPeers().size());
        gauge(out, "rhizome_mempool_size", node.mempoolSize());
        gauge(out, "rhizome_avg_block_interval_ms", avgIntervalMs);
        // Block timestamps are epoch milliseconds; the OpenMetrics convention is seconds.
        gauge(out, "rhizome_last_block_timestamp_seconds", window.lastTs() / 1000.0);
        gauge(out, "rhizome_reorg_in_progress", node.isReorgInProgress() ? 1 : 0);
        gauge(out, "rhizome_degraded", node.degradedState() != null ? 1 : 0);
        gauge(out, "rhizome_initial_sync_complete", node.initialSyncComplete() ? 1 : 0);
        gauge(out, "rhizome_sync_rounds_without_progress", node.syncHealth().roundsWithoutProgress());
        gauge(out, "rhizome_sync_peers_banned", node.syncHealth().peersSkippedBanned());
        gauge(out, "rhizome_sync_eclipsed", node.syncHealth().eclipsed() ? 1 : 0);
        gauge(out, "rhizome_pruned_below", node.prunedBelow());
        if (window.tipSupply() != BlockImpl.SUPPLY_ABSENT) {
            gauge(out, "rhizome_supply_base_units", window.tipSupply());
        }
        gauge(out, "rhizome_max_reorg_depth", params.maxReorgDepth());
        return text(out.toString());
    }

    private static void gauge(StringBuilder out, String name, long value) {
        out.append("# TYPE ").append(name).append(" gauge\n")
            .append(name).append(' ').append(value).append('\n');
    }

    private static void gauge(StringBuilder out, String name, double value) {
        out.append("# TYPE ").append(name).append(" gauge\n")
            .append(name).append(' ').append(value).append('\n');
    }

    /**
     * Capability discovery for the dashboard, so the UI enables pages by what this
     * node actually supports (the boxes/tokens pages activate themselves from these
     * flags — a node built without those layers keeps them dormant).
     */
    static HttpResponse features(NodeService node, SseLogHub sse) {
        boolean contracts = node.dryRunAvailable();
        JsonSink sink = JsonSink.create(FEATURES_SIZE_HINT);
        sink.beginObject();
        sink.field(K_DASHBOARD, true);
        sink.field(K_CONTRACTS, contracts);
        sink.field(K_CONTRACT_QUERY, contracts);
        sink.field(K_LOG_STREAM, sse != null);
        sink.field(K_AGENTS, contracts);
        sink.field(K_BOXES, node.boxesAvailable());
        sink.field(K_TOKENS, node.tokensAvailable());
        sink.field(K_STATE_ROOT, node.stateRoot() != null);
        sink.endObject();
        return json(sink);
    }
}
