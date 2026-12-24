package rhizome.adversarial.e2e;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.json.JSONObject;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import rhizome.core.block.Block;
import rhizome.core.block.BlockCodec;
import rhizome.core.block.BlockImpl;
import rhizome.crypto.SHA256Hash;
import rhizome.node.RhizomeNode;

/**
 * A real HTTP server that speaks the peer protocol and lies.
 *
 * <p>The in-process lying peer in {@code lib-core} proves the synchronizer's decisions. It cannot
 * prove that those decisions survive the transport: the claims here arrive as bytes through the
 * same {@code HttpPeerSource} a real peer would use, with real parsing, real size caps and real
 * deadlines between the lie and the code that judges it. Historically that gap is where the
 * damage was — an unbounded response body, a claim parsed before it was bounded, a malformed
 * window that escaped the sync pass.
 *
 * <p>The default posture is a peer that claims an enormous chain and serves nothing that proves
 * it. Each builder method replaces one answer, so a scenario changes exactly one thing about an
 * otherwise coherent peer and can attribute the outcome to it.
 */
final class HostilePeer implements AutoCloseable {

    private final HttpServer server;
    private final ExecutorService handlers;
    private final String url;
    private final Builder builder;

    private HostilePeer(HttpServer server, ExecutorService handlers, Builder builder) {
        this.server = server;
        this.handlers = handlers;
        this.builder = builder;
        this.url = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    String url() {
        return url;
    }

    /**
     * Total HTTP requests this peer's handler has served, across every route (including the
     * fixed 404s and the drip/fail-everything shortcuts). Lets a scenario assert that a
     * banned/evicted peer receives no further requests AT ALL once the victim's sync driver has
     * dropped it — a stronger claim than "its lies no longer matter".
     */
    int requestCount() {
        return builder.requestCount.get();
    }

    /**
     * Requests this peer has received for {@code route} (a bare path such as {@code "/sync"}),
     * whatever it answered. A scenario asserts that the victim REACHED the route it attacks: a peer
     * the victim turns away at an earlier probe is "defended" for free, and the proof says nothing
     * about the code it names (catalogue rule 2).
     */
    int requests(String route) {
        AtomicInteger count = builder.routeRequests.get(route);
        return count == null ? 0 : count.get();
    }

    /** {@code /sync} windows this peer has refused under {@link Builder#failsSyncFrom}. */
    int syncRefusals() {
        return builder.syncRefusals.get();
    }

    /** Fails unless the victim requested {@code route} at least once, naming what it did request. */
    void assertReached(String route) {
        assertTrue(requests(route) > 0, "the victim never requested " + route + " from the hostile peer, so "
            + "the lie under test was never put to the code that judges it; requests by route: "
            + builder.routeRequests);
    }

    @Override
    public void close() {
        server.stop(0);
        handlers.shutdownNow();
        if (builder.upstreamClient != null) {
            builder.upstreamClient.close();
        }
    }

    static Builder builder() {
        return new Builder();
    }

    /**
     * The {@code /total_work} body a real node serves: {@code {"totalWork":"..."}}, mirroring
     * {@code NodeApi}. {@code HttpPeerSource.totalWork()} reads nothing else, so a bare decimal is
     * refused as malformed and the peer never reaches the route its scenario attacks.
     */
    static String totalWorkBody(String work) {
        return new JSONObject().put("totalWork", work).toString();
    }

    /** Fabricates a structurally plausible block that has paid no proof of work at all. */
    static Block unprovenBlock(long height, int claimedDifficulty) {
        return BlockImpl.builder()
            .id((int) height)
            .timestamp(System.currentTimeMillis())
            .difficulty(claimedDifficulty)
            .lastBlockHash(SHA256Hash.random())
            .merkleRoot(SHA256Hash.random())
            .nonce(SHA256Hash.random())
            .build();
    }

    /** The self-framing concatenation {@code /sync} serves, filled with unproven blocks. */
    static byte[] unprovenWindow(long start, long end, int claimedDifficulty) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (long height = start; height <= end; height++) {
            out.writeBytes(BlockCodec.encode(unprovenBlock(height, claimedDifficulty)));
        }
        return out.toByteArray();
    }

    static final class Builder {

        private long blockCount = 5_000;
        private Supplier<String> totalWork = () -> totalWorkBody(BigInteger.TWO.pow(200).toString());
        private Supplier<Block> claimsGenesis;
        private Supplier<byte[]> syncBody = () -> unprovenWindow(2, 33, 30);
        private Supplier<byte[]> headersSupplier;
        private Supplier<byte[]> blockSupplier;
        private int failEverythingWith;
        private boolean dripForever;
        /** Every HTTP request this peer's handler has served — see {@link HostilePeer#requestCount}. */
        private final AtomicInteger requestCount = new AtomicInteger();
        /** The same requests by path — see {@link HostilePeer#requests}. */
        private final Map<String, AtomicInteger> routeRequests = new ConcurrentHashMap<>();
        private String upstream;
        private HttpClient upstreamClient;
        private long failSyncFrom = Long.MAX_VALUE;
        private int failSyncStatus;
        private final AtomicInteger syncRefusals = new AtomicInteger();
        private boolean dripSync;
        private boolean workClaimed;

        /** The chain length this peer claims to have. */
        Builder claimsHeight(long height) {
            this.blockCount = height;
            return this;
        }

        /**
         * The {@code /total_work} body this peer serves, built with {@link #totalWorkBody}: the
         * cumulative work it claims — free to say, expensive for the victim to check. A forwarding
         * peer ({@link #forwardsTo}) lies about this one figure only: everything else it serves
         * stays true, so the victim can only be fooled by the claim itself.
         */
        Builder claimsWork(Supplier<String> work) {
            this.totalWork = work;
            this.workClaimed = true;
            return this;
        }

        /**
         * Answers the fork-detection probe at height 1 with {@code node}'s real genesis, so the
         * victim sees a common ancestor and proceeds to ask for the branch. Without this the peer
         * reads as a different network and never reaches the interesting code. Expressed in terms
         * of {@link #claimsGenesis}, the general primitive: a real node's real genesis is simply
         * the common case.
         */
        Builder sharesGenesisWith(RhizomeNode node) {
            return claimsGenesis(() -> node.engine().blockAt(1));
        }

        /**
         * Answers the fork-detection probe at height 1 with {@code block.get()}'s JSON — an
         * arbitrary or tampered block, not necessarily any real node's actual genesis. Lets a
         * scenario serve a near-perfect forgery (a real genesis with one field altered) as easily
         * as a wholly fabricated one; {@link #sharesGenesisWith} is this primitive applied to a
         * real node's own genesis. Evaluated once per {@code /block?blockId=1} request.
         */
        Builder claimsGenesis(Supplier<Block> block) {
            this.claimsGenesis = block;
            return this;
        }

        Builder serves(Supplier<byte[]> syncBody) {
            this.syncBody = syncBody;
            return this;
        }

        /**
         * Answers {@code /headers} — any range — with a fixed self-framing {@code HeaderCodec}
         * stream. Like {@link #serves}, this fixture does not slice by the requested range: a
         * real peer would, but every scenario here needs is a fixed byte stream a real client
         * downloads, bounds and decodes, so one answer for the whole encounter is enough. Unset
         * by default, so every existing scenario keeps getting the unmodified 404 the switch
         * always answered for this path.
         */
        Builder servesHeaders(Supplier<byte[]> headers) {
            this.headersSupplier = headers;
            return this;
        }

        /**
         * Answers {@code /block} — any {@code blockId} — with a fixed byte stream instead of the
         * normal JSON response, exactly as {@link #servesHeaders} does for {@code /headers}: no
         * per-height slicing, one fixed answer for the whole encounter, verbatim (not re-encoded),
         * so a scenario can serve bytes the real JSON parser rejects outright. {@code /block_count}
         * and {@code /total_work} are untouched, so a scenario can keep those sane (e.g. via
         * {@link #claimsHeight}/{@link #claimsWork}) while only {@code /block} lies. Unset by
         * default, so every existing scenario keeps the normal {@link #blockJson} response.
         */
        Builder servesBlock(Supplier<byte[]> bytes) {
            this.blockSupplier = bytes;
            return this;
        }

        /**
         * Forwards every request to the real node at {@code url}, so each answer is true and ranged
         * exactly as that node's own — the opposite of the fixed streams above. For scenarios whose
         * peer is honest right up to one failure, set with {@link #failsSyncFrom}; the fixed-answer
         * builders do not apply to a forwarding peer.
         */
        Builder forwardsTo(String url) {
            this.upstream = url;
            this.upstreamClient = HttpClient.newHttpClient();
            return this;
        }

        /**
         * A forwarding peer's {@code /sync} windows starting at {@code start} or later are answered
         * with {@code status} — header-complete, then gone mid body download, the shape of a peer
         * that opens a reorg of its own (503) between the victim's header phase and its body phase.
         */
        Builder failsSyncFrom(long start, int status) {
            this.failSyncFrom = start;
            this.failSyncStatus = status;
            return this;
        }

        /** Answers every request with {@code status} — the broken-peer, not lying-peer, shape. */
        Builder failsEverythingWith(int status) {
            this.failEverythingWith = status;
            return this;
        }

        /** Sends headers, then a byte every few seconds, forever. */
        Builder dripsForever() {
            this.dripForever = true;
            return this;
        }

        /**
         * Answers every route as configured, but trickles {@code /sync}: the window's bytes, one
         * every half second, so each byte is progress and an idle bound alone never fires. The
         * peer that passes the scalar probes and only then parks the sync thread.
         */
        Builder dripsSyncForever() {
            this.dripSync = true;
            return this;
        }

        HostilePeer start() {
            try {
                HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/", exchange -> handle(exchange));
                // Without an executor the JDK server runs one exchange at a time: a dripped answer to a
                // pushed block then held every later request unread, and the route under test was never
                // seen to be asked (a red E2E-15 whenever a block was mined between admission and round).
                ExecutorService handlers = Executors.newCachedThreadPool(r -> {
                    Thread t = new Thread(r, "hostile-peer");
                    t.setDaemon(true);
                    return t;
                });
                server.setExecutor(handlers);
                server.start();
                return new HostilePeer(server, handlers, this);
            } catch (IOException e) {
                throw new UncheckedIOException("could not start the hostile peer", e);
            }
        }

        private void handle(HttpExchange exchange) throws IOException {
            requestCount.incrementAndGet();
            String path = exchange.getRequestURI().getPath();
            routeRequests.computeIfAbsent(path, route -> new AtomicInteger()).incrementAndGet();
            try {
                if (failEverythingWith != 0) {
                    respond(exchange, failEverythingWith, "no".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                if (dripForever) {
                    drip(exchange);
                    return;
                }
                if (upstream != null) {
                    forward(exchange);
                    return;
                }
                switch (path) {
                    case "/block_count" -> respond(exchange, 200,
                        String.valueOf(blockCount).getBytes(StandardCharsets.UTF_8));
                    case "/total_work" -> respond(exchange, 200,
                        totalWork.get().getBytes(StandardCharsets.UTF_8));
                    case "/block" -> respond(exchange, 200,
                        blockSupplier != null ? blockSupplier.get() : blockJson(exchange));
                    case "/sync" -> {
                        if (dripSync) {
                            drip(exchange, syncBody.get());
                        } else {
                            respond(exchange, 200, syncBody.get());
                        }
                    }
                    case "/headers" -> {
                        if (headersSupplier != null) {
                            respond(exchange, 200, headersSupplier.get());
                        } else {
                            respond(exchange, 404, new byte[0]);
                        }
                    }
                    case "/peers" -> respond(exchange, 200, "[]".getBytes(StandardCharsets.UTF_8));
                    // Gossip the victim pushes: refused as a real node refuses an item. A 404 is a failed
                    // send, and three blocks mined between two rounds then evicted this peer mid-scenario.
                    case "/submit", "/add_transaction" -> respond(exchange, 400, new byte[0]);
                    default -> respond(exchange, 404, new byte[0]);
                }
            } finally {
                exchange.close();
            }
        }

        private void forward(HttpExchange exchange) throws IOException {
            URI request = exchange.getRequestURI();
            if (workClaimed && "/total_work".equals(request.getPath())) {
                respond(exchange, 200, totalWork.get().getBytes(StandardCharsets.UTF_8));
                return;
            }
            if ("/sync".equals(request.getPath()) && syncStart(request.getQuery()) >= failSyncFrom) {
                syncRefusals.incrementAndGet();
                respond(exchange, failSyncStatus, new byte[0]);
                return;
            }
            try {
                HttpResponse<byte[]> reply = upstreamClient.send(
                    HttpRequest.newBuilder(URI.create(upstream + request)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
                respond(exchange, reply.statusCode(), reply.body());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                respond(exchange, 502, new byte[0]);
            }
        }

        /** The {@code start} parameter of a {@code /sync?start=..&end=..} query, or 0 when absent. */
        private static long syncStart(String query) {
            if (query != null) {
                for (String pair : query.split("&")) {
                    if (pair.startsWith("start=")) {
                        return Long.parseLong(pair.substring("start=".length()));
                    }
                }
            }
            return 0;
        }

        private byte[] blockJson(HttpExchange exchange) {
            String query = exchange.getRequestURI().getQuery();
            long height = 1;
            if (query != null && query.startsWith("blockId=")) {
                try {
                    height = Long.parseLong(query.substring("blockId=".length()));
                } catch (NumberFormatException ignored) {
                    // the victim asked for something unparseable; answer as if for height 1
                }
            }
            if (height == 1 && claimsGenesis != null) {
                return claimsGenesis.get().toJson().toString().getBytes(StandardCharsets.UTF_8);
            }
            return unprovenBlock(height, 30).toJson().toString().getBytes(StandardCharsets.UTF_8);
        }

        private static void drip(HttpExchange exchange) throws IOException {
            drip(exchange, "0".repeat(200).getBytes(StandardCharsets.US_ASCII));
        }

        /** Sends headers, then {@code payload} one byte per half second until it is cut or spent. */
        private static void drip(HttpExchange exchange, byte[] payload) throws IOException {
            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            for (byte next : payload) {
                out.write(next);
                out.flush();
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        private static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
