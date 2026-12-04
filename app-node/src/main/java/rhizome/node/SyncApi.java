package rhizome.node;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;

import io.activej.bytebuf.ByteBuf;
import io.activej.csp.supplier.ChannelSupplier;
import io.activej.csp.supplier.ChannelSuppliers;
import io.activej.http.ContentTypes;
import io.activej.http.HttpHeaderValue;
import io.activej.http.HttpHeaders;
import io.activej.http.HttpRequest;
import io.activej.http.HttpResponse;
import io.activej.promise.Promise;

import rhizome.core.block.BlockCodec;
import rhizome.core.common.Constants;
import rhizome.core.serialization.JsonSink;
import rhizome.core.serialization.JsonSink.Key;

import static rhizome.node.ApiResponses.badRequest;
import static rhizome.node.ApiResponses.errorJson;
import static rhizome.node.ApiResponses.gone;
import static rhizome.node.ApiResponses.json;
import static rhizome.node.ApiResponses.parseLong;

/**
 * Peer-facing sync endpoints: streamed block and header windows plus the
 * materialised state-snapshot advertisement and chunk download (snap sync).
 *
 * <p><b>Reorg window semantics:</b> while the node's canonical chain sits truncated at a
 * fork height (non-atomic reorg, pop → body-apply → restore), the chain-serving endpoints
 * answer 503 + Retry-After instead of serving a truncated view. A peer that read a height
 * just before the pop would otherwise fetch an empty / gapped window after it and read the
 * transient truncation as a protocol violation (PEER_INVALID → ban, testnet campaign S5).
 * A non-200 response is a transport failure on the caller's side — retried, never penalized —
 * and mirrors the write-side doctrine: beginReorgWindow already refuses new-tip addBlock
 * (IS_SYNCING) for the same window, because a node mid-reorg must not act authoritative.
 *
 * <p>Bodies are written with {@link JsonSink} instead of an {@code org.json} tree — see that
 * class's Javadoc. This file's own 404 bodies go through {@link ApiResponses#errorJson};
 * {@link #busyDuringReorg()} keeps its own inline body since it needs an extra
 * {@code Retry-After} header {@code errorJson} does not take. {@code /state/snapshot/info} is
 * the highest-caution body here: it is read by other nodes with typed accessors
 * ({@code HttpPeerSource.snapshotInfo()} — {@code getLong}/{@code getString}/{@code getInt}),
 * preserved exactly below.
 *
 * <p>Every block and header read takes the consensus lock, so the window handlers run on the
 * sync worker pool and their streamed bodies pull each element through it as well: a long lock
 * holder then delays the peer's download without parking the event loop.
 */
final class SyncApi {

    // -- JsonSink field keys, pre-encoded once per call site (see JsonSink's class Javadoc) ----
    private static final Key K_ERROR = Key.of("error");
    private static final Key K_PIVOT_HEIGHT = Key.of("pivotHeight");
    private static final Key K_STATE_ROOT = Key.of("stateRoot");
    private static final Key K_CHUNKS = Key.of("chunks");

    // -- JsonSink size hints (see class javadoc on JsonSink) -------------------------------------
    private static final int ERROR_SIZE_HINT = 96;
    private static final int SNAPSHOT_INFO_SIZE_HINT = 128;

    private SyncApi() {}

    /** 503 for the reorg window: the node has nothing coherent to serve right now. */
    static HttpResponse busyDuringReorg() {
        JsonSink sink = JsonSink.create(ERROR_SIZE_HINT);
        sink.beginObject();
        sink.field(K_ERROR, "reorg in progress; retry shortly");
        sink.endObject();
        return HttpResponse.ofCode(503)
            .withHeader(HttpHeaders.RETRY_AFTER, "5")
            .withHeader(HttpHeaders.CONTENT_TYPE, HttpHeaderValue.ofContentType(ContentTypes.JSON_UTF_8))
            .withHeader(ApiResponses.H_XCTO, "nosniff")
            .withBody(ByteBuf.wrap(sink.array(), 0, sink.length()))
            .build();
    }

    static Promise<HttpResponse> sync(NodeService node, HttpRequest req, Executor pool) {
        if (node.isReorgInProgress()) {
            return Promise.of(busyDuringReorg());
        }
        long start = parseLong(req.getQueryParameter("start"));
        long end = parseLong(req.getQueryParameter("end"));
        if (start < 1 || end < start) {
            return Promise.of(badRequest("invalid range"));
        }
        if (end - start + 1 > Constants.BLOCKS_PER_FETCH) {
            return Promise.of(badRequest("range too large (max " + Constants.BLOCKS_PER_FETCH + ")"));
        }
        // The watermark and the tip height both take the consensus lock, so they are read on the pool.
        return NodeApi.pooledThen(pool, () -> new long[] {node.prunedBelow(), node.blockCount()}, window -> {
            // Pruned node: the requested range dips into bodies we have discarded. Answer 410 GONE
            // with the watermark so the caller sources these blocks (or a snapshot) from an archive.
            long prunedBelow = window[0];
            if (prunedBelow > 0 && start < prunedBelow) {
                return Promise.of(gone(prunedBelow));
            }
            // Stream the window block-by-block instead of buffering it (audit M5): materialising up to
            // BLOCKS_PER_FETCH × MAX_BLOCK_SIZE in a ByteArrayOutputStream and then copying it again via
            // toByteArray() peaked at ~2× the window in memory on the event loop, so a few concurrent
            // full-window /sync requests could OOM the node. Each block is encoded lazily as the response
            // is flushed; the on-the-wire bytes are the identical self-framing concatenation the client
            // (BlockCodec.decodeStreamed) already parses. Bounded to one block in memory at a time.
            return streamWindow(pool, start, Math.min(end, window[1]),
                h -> BlockCodec.encode(node.block(h)));
        });
    }

    /**
     * Streams a self-framing run of block headers ({@link rhizome.core.block.HeaderCodec}),
     * the cheap path a headers-first peer validates before downloading any body. Bounded to
     * {@code BLOCK_HEADERS_PER_FETCH}.
     */
    static Promise<HttpResponse> headers(NodeService node, HttpRequest req, Executor pool) {
        if (node.isReorgInProgress()) {
            return Promise.of(busyDuringReorg());
        }
        long start = parseLong(req.getQueryParameter("start"));
        long end = parseLong(req.getQueryParameter("end"));
        if (start < 1 || end < start) {
            return Promise.of(badRequest("invalid range"));
        }
        if (end - start + 1 > Constants.BLOCK_HEADERS_PER_FETCH) {
            return Promise.of(badRequest("range too large (max " + Constants.BLOCK_HEADERS_PER_FETCH + ")"));
        }
        return NodeApi.pooledThen(pool, node::blockCount, tip -> {
            // Stream header-by-header instead of buffering the whole window and copying it again via
            // toByteArray() (the same ~2×-window-on-the-event-loop pattern the M5 fix removed from
            // /sync). Headers are small, so the impact was modest, but the streaming form is bounded to
            // one header in memory at a time and matches /sync (audit net F3). The wire bytes are the
            // identical self-framing concatenation the client (HeaderCodec.decodeAll) already parses.
            return streamWindow(pool, start, Math.min(end, tip),
                h -> rhizome.core.block.HeaderCodec.encode(node.header(h)));
        });
    }

    /**
     * The 200 response streaming {@code from..to} (inclusive). The first element is handed to the pool
     * before the status line is built, so a saturated pool still answers 429 rather than a 200 with a
     * broken body. A failed read of any element, the first included, aborts the body, as it did when
     * the loop read every element inline; an empty window streams nothing.
     */
    private static Promise<HttpResponse> streamWindow(Executor pool, long from, long to,
                                                      LongFunction<byte[]> encode) {
        if (from > to) {
            return Promise.of(octetStream(pooledWindow(pool, null, from, to, encode)));
        }
        final Promise<ByteBuf> first;
        try {
            first = readElement(pool, from, encode);
        } catch (RejectedExecutionException e) {
            return errorJson(429, "server busy").toPromise();
        }
        return Promise.of(octetStream(pooledWindow(pool, first, from + 1, to, encode)));
    }

    private static HttpResponse octetStream(ChannelSupplier<ByteBuf> body) {
        return HttpResponse.ok200()
            .withHeader(HttpHeaders.CONTENT_TYPE, "application/octet-stream")
            .withBodyStream(body)
            .build();
    }

    /**
     * Supplies {@code first} (already submitted, or {@code null}) and then elements {@code from..to},
     * each read on {@code pool} (inline when it is {@code null}, as in the tests). A refused submission
     * or a failed read fails the supplier, so the body is aborted with an error instead of ending early:
     * the status line is already out by then.
     */
    private static ChannelSupplier<ByteBuf> pooledWindow(Executor pool, Promise<ByteBuf> first, long from, long to,
                                                        LongFunction<byte[]> encode) {
        AtomicReference<Promise<ByteBuf>> head = new AtomicReference<>(first);
        long[] next = {from};
        return ChannelSuppliers.ofAsyncSupplier(() -> {
            Promise<ByteBuf> ready = head.getAndSet(null);
            if (ready != null) {
                return ready;
            }
            long h = next[0];
            if (h > to) {
                return Promise.of(null);
            }
            next[0] = h + 1;
            try {
                return readElement(pool, h, encode);
            } catch (RejectedExecutionException e) {
                return Promise.ofException(e);
            }
        });
    }

    /** Reads element {@code h} on {@code pool}, or inline when it is {@code null}; a refused submission throws. */
    private static Promise<ByteBuf> readElement(Executor pool, long h, LongFunction<byte[]> encode) {
        if (pool == null) {
            try {
                return Promise.of(ByteBuf.wrapForReading(encode.apply(h)));
            } catch (RuntimeException e) {
                return Promise.ofException(e);
            }
        }
        return NodeApi.submit(pool, () -> ByteBuf.wrapForReading(encode.apply(h)));
    }

    /**
     * Advertises the materialised state snapshot ({@code 404} when none has been captured).
     * {@code pivotHeight} (long), {@code stateRoot} (uppercase hex string — mirrors
     * {@code Utils.bytesToHex}'s case) and {@code chunks} (int) are read with typed accessors by
     * {@code HttpPeerSource.snapshotInfo()} ({@code getLong}/{@code getString}/{@code getInt}):
     * the exact type of each field is preserved here.
     */
    static HttpResponse snapshotInfo(NodeService node) {
        var snap = node.materializedSnapshot();
        if (snap == null) {
            return errorJson(404, "no snapshot materialized");
        }
        JsonSink sink = JsonSink.create(SNAPSHOT_INFO_SIZE_HINT);
        sink.beginObject();
        sink.field(K_PIVOT_HEIGHT, snap.pivotHeight());
        sink.hexUpper(K_STATE_ROOT, snap.stateRoot());
        sink.field(K_CHUNKS, snap.chunkCount());
        sink.endObject();
        return json(sink);
    }

    /** One binary snapshot chunk by index (bounds-checked against the current materialisation). */
    static HttpResponse snapshotChunk(NodeService node, HttpRequest req) {
        var snap = node.materializedSnapshot();
        // Bounds-check BEFORE the long→int cast: an out-of-int-range index would silently wrap
        // to a valid-looking negative/positive int (audit: unchecked index cast).
        long rawIndex = parseLong(req.getQueryParameter("index"));
        if (rawIndex < 0 || rawIndex > Integer.MAX_VALUE) {
            return badRequest("index out of range");
        }
        int index = (int) rawIndex;
        if (snap == null || index >= snap.chunkCount()) {
            return errorJson(404, "no such snapshot chunk");
        }
        try {
            return HttpResponse.ok200()
                .withHeader(HttpHeaders.CONTENT_TYPE, "application/octet-stream")
                .withBody(snap.chunkBytes(index))
                .build();
        } catch (java.io.UncheckedIOException e) {
            // Rotation race: materializeSnapshot() closed this snapshot's channel between our
            // materializedSnapshot() read and the chunk read. It is not a client fault (→ not
            // the global mapper's 400): tell the peer to re-read /state/snapshot/info.
            if (e.getCause() instanceof java.nio.channels.ClosedChannelException) {
                return errorJson(404, "snapshot rotated");
            }
            throw e;
        }
    }

    /**
     * The orphan (uncle candidate) body behind a hash: {@code GET /orphan?hash=<hex64>}, binary
     * ({@link BlockCodec}), 404 when unknown. A syncing peer whose chain references an uncle its
     * own orphan pool cannot supply fetches the body here (audit: uncle-sync blocker). Binary
     * like /sync, never JSON — the block may be up to maxBlockSizeBytes.
     */
    static HttpResponse orphan(NodeService node, HttpRequest req) {
        byte[] hash = rhizome.core.common.Utils.hexStringToByteArray(req.getQueryParameter("hash"));
        if (hash.length != 32) {
            return badRequest("hash must be 32 bytes (64 hex chars)");
        }
        var block = node.orphanBlock(rhizome.crypto.SHA256Hash.of(hash));
        if (block == null) {
            return errorJson(404, "no such orphan");
        }
        return HttpResponse.ok200()
            .withHeader(HttpHeaders.CONTENT_TYPE, "application/octet-stream")
            .withBody(BlockCodec.encode(block))
            .build();
    }
}
