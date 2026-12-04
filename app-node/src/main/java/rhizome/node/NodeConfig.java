package rhizome.node;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.ledger.SnapshotLoader;

/**
 * Runtime configuration for a {@link RhizomeNode}.
 *
 * @param params         the network (consensus parameters)
 * @param dataDir        RocksDB directory
 * @param apiPort        HTTP API listen port
 * @param snapshotPath   genesis balance snapshot JSON, or empty for a premine-free chain
 * @param miner          if present, the node mines blocks paying this address
 * @param peers          seed peer base URLs to bootstrap discovery from
 * @param advertisedUrl  how peers should reach this node (empty → http://localhost:apiPort)
 * @param syncPeriodMs   how often to run a sync/discovery round
 * @param blockIntervalMs producer pacing target
 * @param mempoolSize    max pooled transactions
 * @param allowPrivatePeers  opt out of the SSRF host filter so the node may peer over loopback /
 *                       private IPs (local dev / devnets / private-LAN deployments). Off by
 *                       default — secure-by-default (audit F4); the env var
 *                       RHIZOME_ALLOW_PRIVATE_PEERS=true also forces it. Applies uniformly to
 *                       every peer connection attempt: a configured seed peer does NOT bypass the
 *                       filter — it is only exempt from eviction-on-failure (kept as a "trusted
 *                       anchor"), which is not the same as being allowed to connect. A multi-node
 *                       deployment on a private LAN therefore needs this set on every node, seeds
 *                       included (confirmed against a real multi-VM deployment — see
 *                       scripts/local-testnet/TEST-PLAN.md campaign 10).
 * @param bindAddress    HTTP API bind address (env RHIZOME_BIND_ADDRESS). Default 127.0.0.1 —
 *                       secure-by-default (audit H-2): peering still works for outbound sync, and a
 *                       public-facing node must opt in explicitly (bind 0.0.0.0 AND set
 *                       RHIZOME_API_TOKEN, or RHIZOME_ALLOW_OPEN_API=true for a pure relay).
 * @param apiToken       optional bearer token (env RHIZOME_API_TOKEN): when present, the
 *                       state-changing/operator routes require
 *                       {@code Authorization: Bearer <token>} (audit F4). Empty = open API
 *                       (loopback binds only — see {@code bindAddress}). At least
 *                       {@link #MIN_TOKEN_LENGTH} characters when set from the environment.
 */
@lombok.Builder(toBuilder = true)
public record NodeConfig(
    NetworkParameters params,
    String dataDir,
    int apiPort,
    Optional<String> snapshotPath,
    Optional<PublicAddress> miner,
    List<String> peers,
    Optional<String> advertisedUrl,
    long syncPeriodMs,
    long blockIntervalMs,
    int mempoolSize,
    boolean allowPrivatePeers,
    String bindAddress,
    Optional<String> apiToken,

    // ---- previously env-only (RHIZOME_*), read from inside the lifecycle methods -------------
    // These ten settings never reached this record: they were pulled straight from the
    // environment deep inside start(), startHttp(), startProducerIfConfigured() and
    // startNetworkLoops(). The consequence was not untidiness — it was that NO test could start a
    // node with a prune depth, snap-sync, protectReads, trustXff, a vote or a peer token, because
    // the only way to set them was to mutate the process environment, which JUnit does not do
    // portably. PrunedNodeApiTest still works around it by hand-building a RocksDbNodeStore and a
    // servlet instead of a node.

    /** RHIZOME_PRUNE: block bodies to retain, 0 = archive. Floor-checked against the params. */
    int keepBlocks,
    /** RHIZOME_ALLOW_OPEN_API: permits running with no api token where the operator routes are
     *  reachable beyond this host — a non-loopback bind, or a loopback bind named under a public
     *  host behind a reverse proxy (relay posture). Never waives {@link #trustXff}. */
    boolean allowOpenApi,
    /** RHIZOME_PEER_TOKEN: bearer this node presents to its configured peers. At least
     *  {@link #MIN_TOKEN_LENGTH} characters when set from the environment. */
    Optional<String> peerToken,
    /** RHIZOME_SYNC=snap: bootstrap from a peer snapshot instead of replaying every block. */
    boolean snapSync,
    /** RHIZOME_SNAP_ALLOW_HTTP: permits plaintext http:// seeds for snap bootstrap (local testnets
     *  only; a plaintext seed can be impersonated, and snap trusts the seeds' chain). */
    boolean snapAllowHttp,
    /** RHIZOME_PROTECT_READS: gate every route behind the api token, not just the POSTs. */
    boolean protectReads,
    /** RHIZOME_TRUST_XFF: key rate limits on the right-most X-Forwarded-For hop (the one the
     *  proxy appended; everything to its left is client-supplied). DANGEROUS unless the socket is
     *  reachable only from the trusted proxy. REQUIRED, whatever the api token, by a loopback
     *  bind that advertises or allow-lists a non-loopback host (a proxy is presumed). */
    boolean trustXff,
    /** RHIZOME_VOTE: this miner's vote on the votable params, in [-2, 2]. */
    int vote,
    /** RHIZOME_SNAPSHOT_EVERY: blocks between state-snapshot materialisations, 0 = never. */
    long snapshotEveryBlocks,
    /** RHIZOME_ALLOWED_HOSTS=off disables the Host allowlist entirely; the pair keeps "disabled"
     *  distinct from "enabled and empty", which one Optional&lt;List&gt; would blur. */
    boolean hostAllowlistEnabled,
    List<String> extraAllowedHosts) {

    public static NodeConfig defaults(NetworkParameters params, String dataDir, int apiPort) {
        return new NodeConfig(params, dataDir, apiPort, Optional.empty(), Optional.empty(),
            List.of(), Optional.empty(), 10_000L, params.desiredBlockTimeSec() * 1000L, 100_000, false,
            "127.0.0.1", Optional.empty(),
            0, false, Optional.empty(), false, false, false, false, 0, DEFAULT_SNAPSHOT_EVERY,
            true, List.of());
    }

    /** Default cadence of state-snapshot materialisation: about one per day at 5 s blocks. */
    public static final long DEFAULT_SNAPSHOT_EVERY = 17_280L;

    /**
     * The whole configuration from an environment ACCESSOR rather than from {@code System.getenv}.
     *
     * <p>The accessor is the point. Ten of these settings used to be read straight from the
     * process environment deep inside the node's lifecycle methods, so the only way to test a
     * prune depth, snap-sync, protectReads, trustXff, a vote or a peer token was to mutate the
     * environment — which JUnit cannot do portably, and which no test therefore did. Parsing
     * against a function makes every variable, every default and every rejection message a plain
     * table test with no process and no environment mutation.
     *
     * <p>Order matters in one place: the network must resolve first, because the prune floor is
     * checked against its parameters.
     */
    public static NodeConfig fromEnv(java.util.function.UnaryOperator<String> env) {
        NetworkParameters params = parseNetwork(env.apply("RHIZOME_NETWORK"));
        NodeConfig config = defaults(params,
            orDefault(env, "RHIZOME_DATA", "./data"),
            parsePort(orDefault(env, "RHIZOME_PORT", "3000")));

        var b = config.toBuilder();
        present(env, "RHIZOME_SNAPSHOT", v -> b.snapshotPath(Optional.of(v)));
        present(env, "RHIZOME_MINER", v -> b.miner(Optional.of(PublicAddress.of(v))));
        present(env, "RHIZOME_BLOCK_INTERVAL_MS",
            v -> b.blockIntervalMs(parseBlockIntervalMs(v)));
        present(env, "RHIZOME_PEERS", v -> b.peers(parsePeers(v)));
        present(env, "RHIZOME_ADVERTISE", v -> b.advertisedUrl(Optional.of(parseAdvertisedUrl(v))));
        present(env, "RHIZOME_BIND_ADDRESS", v -> b.bindAddress(v.trim()));
        present(env, "RHIZOME_API_TOKEN", v -> b.apiToken(Optional.of(parseToken("RHIZOME_API_TOKEN", v))));
        present(env, "RHIZOME_PEER_TOKEN", v -> b.peerToken(Optional.of(parseToken("RHIZOME_PEER_TOKEN", v))));

        b.keepBlocks(parseKeepBlocks(env.apply("RHIZOME_PRUNE"), params));
        b.allowOpenApi(parseBoolean("RHIZOME_ALLOW_OPEN_API", env.apply("RHIZOME_ALLOW_OPEN_API")));
        // OR-ed, not overridden: the record field is the programmatic switch (tests use it) and the
        // variable is the operator switch. Documented as a deliberate double source.
        boolean privatePeersFromEnv = parseBoolean("RHIZOME_ALLOW_PRIVATE_PEERS", env.apply("RHIZOME_ALLOW_PRIVATE_PEERS"));
        b.allowPrivatePeers(config.allowPrivatePeers() || privatePeersFromEnv);
        b.snapSync(parseSync(env.apply("RHIZOME_SYNC")) == SyncMode.SNAP);
        b.snapAllowHttp(parseBoolean("RHIZOME_SNAP_ALLOW_HTTP", env.apply("RHIZOME_SNAP_ALLOW_HTTP")));
        b.protectReads(parseBoolean("RHIZOME_PROTECT_READS", env.apply("RHIZOME_PROTECT_READS")));
        b.trustXff(parseBoolean("RHIZOME_TRUST_XFF", env.apply("RHIZOME_TRUST_XFF")));
        b.vote(parseVote(env.apply("RHIZOME_VOTE")));
        b.snapshotEveryBlocks(parseSnapshotEvery(env.apply("RHIZOME_SNAPSHOT_EVERY")));

        String hosts = trimmed(env.apply("RHIZOME_ALLOWED_HOSTS"));
        if ("off".equalsIgnoreCase(hosts)) {
            b.hostAllowlistEnabled(false);
        } else if (hosts != null && !hosts.isEmpty()) {
            b.extraAllowedHosts(java.util.Arrays.stream(hosts.split(","))
                .map(h -> h.trim().toLowerCase(java.util.Locale.ROOT))
                .filter(h -> !h.isEmpty()).toList());
        }
        NodeConfig built = b.build();
        refuseProvisionalShippedGenesis(built.params(), built.snapshotPath());
        return built;
    }

    /**
     * Refuses a network whose shipped genesis allocation is still provisional, unless the operator
     * supplies an allocation of their own. The marker is read from the artifact itself (its
     * {@code source} field), not from a flag here: finalising the allocation changes the file and
     * lifts the refusal with no code edit. An operator's {@code RHIZOME_SNAPSHOT} is that operator's
     * responsibility and is not refused here.
     */
    static void refuseProvisionalShippedGenesis(NetworkParameters params, Optional<String> snapshotPath) {
        if (snapshotPath.isPresent() || params.genesisSnapshotResource().isEmpty()) {
            return;
        }
        String resource = params.genesisSnapshotResource().get();
        final String source;
        try {
            source = SnapshotLoader.fromResource(resource).source();
        } catch (IOException e) {
            throw new IllegalStateException("the genesis allocation shipped with this network cannot be read: "
                + resource, e);
        }
        if (source.contains("provisional")) {
            throw new IllegalArgumentException("refusing to start: the genesis allocation shipped for this "
                + "RHIZOME_NETWORK (" + resource + ", source '" + source + "') is provisional and is not a "
                + "launch artifact. Set RHIZOME_SNAPSHOT to a verified genesis allocation, or use "
                + "RHIZOME_NETWORK=staging to rehearse a launch.");
        }
    }

    /** The production accessor. */
    public static NodeConfig fromEnv() {
        return fromEnv(System::getenv);
    }

    /**
     * Safety headroom above the deepest history the engine reads, when pruning. Package-private
     * (not {@code private}) so {@code TestnetProfileMirrorTest} can recompute the exact same
     * {@code RHIZOME_PRUNE} safe floor {@link #parseKeepBlocks} enforces, rather than hand-copying
     * this constant a second time next to the one already mirrored in
     * {@code scripts/local-testnet/tools/ProfileDump.java}.
     */
    static final int PRUNE_MARGIN = 128;

    /**
     * Retention (in blocks) for this node, from {@code RHIZOME_PRUNE}: absent/0 = archive
     * (keep every body). A positive value must be at least the deepest history the engine may
     * read — the reorg window, uncle depth, and the difficulty/median timestamp windows —
     * plus a safety margin, or the node would prune a body it still needs. Enforced here so a
     * misconfiguration fails fast at boot rather than mid-reorg.
     */
    static int parseKeepBlocks(String env, NetworkParameters params) {
        if (env == null || env.isBlank()) {
            return 0;
        }
        int requested;
        try {
            requested = Integer.parseInt(env.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("RHIZOME_PRUNE must be an integer, was: " + env, e);
        }
        if (requested <= 0) {
            return 0; // archive
        }
        int floor = Math.max(Math.max(params.maxReorgDepth(), params.uncleMaxDepth()),
            Math.max(params.difficultyLookback(), params.medianTimeWindow())) + PRUNE_MARGIN;
        if (requested < floor) {
            throw new IllegalArgumentException("RHIZOME_PRUNE=" + requested
                + " is below the safe floor of " + floor + " blocks (reorg/uncle/difficulty/median windows)");
        }
        return requested;
    }

    /**
     * Parses {@code RHIZOME_VOTE} with a clear error and bounds it to the protocol's vote domain
     * (0 abstain, ±1 storageFeeFactor, ±2 minValuePerByte). An out-of-domain value would either
     * crash the producer thread with a raw {@link NumberFormatException} or mint blocks the
     * consensus gate rejects as {@code INVALID_VOTE} (audit: unvalidated config).
     */
    static int parseVote(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0; // abstain
        }
        final int vote;
        try {
            vote = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("RHIZOME_VOTE must be an integer, was: " + raw, e);
        }
        if (vote < -2 || vote > 2) {
            throw new IllegalArgumentException("RHIZOME_VOTE must be in [-2, 2] "
                + "(0 abstain, ±1 storageFeeFactor, ±2 minValuePerByte), was: " + vote);
        }
        return vote;
    }

    /** Blocks between snapshot materialisations, from {@code RHIZOME_SNAPSHOT_EVERY} (default ~1 day). */
    static long parseSnapshotEvery(String env) {
        if (env == null || env.isBlank()) {
            return DEFAULT_SNAPSHOT_EVERY;
        }
        try {
            return Long.parseLong(env.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("RHIZOME_SNAPSHOT_EVERY must be an integer, was: " + env, e);
        }
    }

    /**
     * Parses {@code RHIZOME_PORT} with a clear error and a range check (audit: unvalidated
     * config — a typo'd port previously died with a raw NumberFormatException stack, or bound
     * a nonsense port).
     */
    static int parsePort(String raw) {
        final int port;
        try {
            port = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("RHIZOME_PORT must be an integer, was: " + raw, e);
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("RHIZOME_PORT must be in [1, 65535], was: " + port);
        }
        return port;
    }

    /**
     * Validates {@code RHIZOME_ADVERTISE}: it must be an http(s) URL with a host. A malformed
     * value used to be accepted verbatim and then degrade three things at once, silently
     * (audit I-6): {@link rhizome.net.PeerRegistry}'s self URL (canonicalized to something no peer URL can
     * equal, so the self-pairing refusal stops firing and the node syncs from itself), the
     * address handed to peers by PEX, and the {@code Host} allowlist, which drops it and falls
     * back to the loopback names — locking browsers out of the dashboard over the real hostname.
     */
    static String parseAdvertisedUrl(String raw) {
        String url = raw.trim();
        try {
            java.net.URI uri = java.net.URI.create(url);
            String scheme = uri.getScheme();
            boolean http = "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
            if (http && uri.getHost() != null && !uri.getHost().isEmpty()) {
                return url;
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("RHIZOME_ADVERTISE must be an http(s) URL with a host "
                + "(e.g. https://node.example:3000), was: " + raw, e);
        }
        throw new IllegalArgumentException("RHIZOME_ADVERTISE must be an http(s) URL with a host "
            + "(e.g. https://node.example:3000), was: " + raw);
    }

    /** Parses {@code RHIZOME_BLOCK_INTERVAL_MS} with a clear error and a positivity check. */
    static long parseBlockIntervalMs(String raw) {
        final long interval;
        try {
            interval = Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("RHIZOME_BLOCK_INTERVAL_MS must be an integer, was: " + raw, e);
        }
        if (interval <= 0) {
            throw new IllegalArgumentException("RHIZOME_BLOCK_INTERVAL_MS must be positive, was: " + interval);
        }
        return interval;
    }

    /**
     * Resolves {@code RHIZOME_NETWORK}. There is no default: an absent or blank value is a startup
     * error, because a node that silently joins the real chain is the failure to prevent. An
     * unrecognised value is a hard failure too ({@code RHIZOME_NETWORK=testnett} used to start the
     * node on MAINNET without a word, audit B-4).
     *
     * <p>Delegates the actual name-to-profile resolution to {@link NetworkParameters#byName},
     * the single source of truth for that mapping, so this parser only owns the env-var-specific
     * concerns: the required value and the {@code RHIZOME_NETWORK}-flavoured error message.
     */
    static NetworkParameters parseNetwork(String raw) {
        String name = trimmed(raw);
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException(
                "RHIZOME_NETWORK is required: set it to one of mainnet, testnet, devnet, staging");
        }
        try {
            return NetworkParameters.byName(name);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                "RHIZOME_NETWORK must be one of mainnet, testnet, devnet, staging — was: " + raw, e);
        }
    }

    /** How a node joins the chain, from {@code RHIZOME_SYNC}. */
    enum SyncMode {
        /** Replay every block from genesis: {@code RHIZOME_SYNC} unset, blank or {@code full}. */
        FULL,
        /** {@code RHIZOME_SYNC=snap}: adopt a peer's verified state snapshot on an empty data dir. */
        SNAP
    }

    /**
     * Parses {@code RHIZOME_SYNC}: exactly {@code snap} or {@code full} (case-insensitive, trimmed),
     * unset or blank meaning {@link SyncMode#FULL}. Anything else is refused naming the variable:
     * {@code RHIZOME_SYNC=snp} used to fall through to a full sync in silence.
     */
    static SyncMode parseSync(String raw) {
        String value = trimmed(raw);
        if (value == null || value.isEmpty() || "full".equalsIgnoreCase(value)) {
            return SyncMode.FULL;
        }
        if ("snap".equalsIgnoreCase(value)) {
            return SyncMode.SNAP;
        }
        throw new IllegalArgumentException("RHIZOME_SYNC must be snap or full, was: " + raw);
    }

    private static String trimmed(String raw) {
        return raw == null ? null : raw.trim();
    }

    /**
     * A boolean switch: exactly {@code true} or {@code false}, case-insensitive, surrounding
     * whitespace ignored; unset or blank is the default, {@code false}. Anything else is refused
     * naming the variable. These switches used to read {@code true} only for the literal and
     * {@code false} for everything else, so {@code RHIZOME_TRUST_XFF=yes} or
     * {@code RHIZOME_PROTECT_READS=1} started the node in the opposite posture to the one the
     * operator asked for, without a word (H5 recreated by a typo).
     */
    static boolean parseBoolean(String variable, String raw) {
        String value = trimmed(raw);
        if (value == null || value.isEmpty() || "false".equalsIgnoreCase(value)) {
            return false;
        }
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        throw new IllegalArgumentException(variable + " must be true or false, was: " + raw);
    }

    /** Shortest accepted {@code RHIZOME_API_TOKEN} / {@code RHIZOME_PEER_TOKEN}, in characters. */
    static final int MIN_TOKEN_LENGTH = 16;

    /**
     * A shared bearer secret, trimmed, at least {@link #MIN_TOKEN_LENGTH} characters. A short or
     * guessable token is a closed gate in name only on an internet-facing node. The message names
     * the variable and the minimum, and never echoes the value: it is a secret.
     */
    static String parseToken(String variable, String raw) {
        String token = raw.trim();
        if (token.length() < MIN_TOKEN_LENGTH) {
            throw new IllegalArgumentException(variable + " must be at least " + MIN_TOKEN_LENGTH
                + " characters (generate one with `openssl rand -hex 32`)");
        }
        return token;
    }

    /**
     * {@code RHIZOME_PEERS}: comma-separated seed base URLs, trimmed, blanks skipped. An entry that
     * is not an http(s) URL with a host is refused naming it: {@link rhizome.net.PeerRegistry#addSeeds}
     * drops such an entry without a word, so {@code host:3000} (no scheme) used to leave an isolated
     * node running — possibly mining its own chain — with a peer list that looked configured.
     */
    static List<String> parsePeers(String raw) {
        List<String> peers = java.util.Arrays.stream(raw.split(","))
            .map(String::trim).filter(p -> !p.isEmpty()).toList();
        for (String peer : peers) {
            if (!rhizome.net.PeerId.of(peer).isValid()) {
                throw new IllegalArgumentException("RHIZOME_PEERS entry must be an http(s) URL with a host "
                    + "(e.g. https://seed.example:3000), was: " + peer);
            }
        }
        return peers;
    }

    private static String orDefault(java.util.function.UnaryOperator<String> env, String key, String fallback) {
        String raw = env.apply(key);
        return raw == null || raw.isBlank() ? fallback : raw;
    }

    private static void present(java.util.function.UnaryOperator<String> env, String key,
                                java.util.function.Consumer<String> apply) {
        String raw = env.apply(key);
        if (raw != null && !raw.isBlank()) {
            apply.accept(raw);
        }
    }

    /** The URL peers use to reach this node. */
    public String selfUrl() {
        return advertisedUrl.orElse("http://localhost:" + apiPort);
    }

    // Each of these rebuilt all components positionally. At 22 components that is 176 argument
    // positions per file, several same-typed (dataDir and bindAddress are both String,
    // syncPeriodMs and blockIntervalMs both long), so a transposition compiles silently.
    public NodeConfig withMiner(PublicAddress address) {
        return toBuilder().miner(Optional.of(address)).build();
    }

    public NodeConfig withPeers(List<String> peerUrls) {
        return toBuilder().peers(List.copyOf(peerUrls)).build();
    }

    public NodeConfig withSnapshot(String path) {
        return toBuilder().snapshotPath(Optional.of(path)).build();
    }

    public NodeConfig withBlockIntervalMs(long intervalMs) {
        return toBuilder().blockIntervalMs(intervalMs).build();
    }

    public NodeConfig withAdvertisedUrl(String url) {
        return toBuilder().advertisedUrl(Optional.of(url)).build();
    }

    public NodeConfig withAllowPrivatePeers(boolean allow) {
        return toBuilder().allowPrivatePeers(allow).build();
    }

    public NodeConfig withBindAddress(String address) {
        return toBuilder().bindAddress(address).build();
    }

    public NodeConfig withApiToken(String token) {
        return toBuilder().apiToken(Optional.of(token)).build();
    }
}
