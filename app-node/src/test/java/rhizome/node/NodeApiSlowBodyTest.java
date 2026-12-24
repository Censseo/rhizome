package rhizome.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static rhizome.crypto.Crypto.generateKeyPairTyped;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.zip.GZIPOutputStream;

import io.activej.eventloop.Eventloop;
import io.activej.http.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import rhizome.core.blockchain.ChainEngine;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.blockchain.SignatureVerifier;
import rhizome.core.blockchain.TestNodeStores;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.MemPool;
import rhizome.core.transaction.TransactionAmount;
import rhizome.crypto.PowAlgorithm;
import rhizome.crypto.PublicKey;
import rhizome.net.RateLimiter;

/**
 * Real-socket checks for a request body that trickles in and never completes, served by the same
 * HttpServer settings as production (30 s read/write timeout, see RhizomeNode).
 */
class NodeApiSlowBodyTest {

    /** Production value: the server's inactivity timer, which a trickle keeps resetting. */
    private static final Duration READ_WRITE_TIMEOUT = Duration.ofSeconds(30);
    /** One byte per second: far under the inactivity timer, and the body never completes. */
    private static final long DRIP_INTERVAL_MS = 1_000;
    /** About 13 s of drip, past the 10 s body deadline of /add_transaction. */
    private static final int DRIP_BYTES = 13;
    /** Bearer token the test servlet requires on its protected routes (/add_peer). */
    private static final String TOKEN = "slow-body-token";
    /** The 8 KiB cap of the small-body routes (NodeApi SMALL_BODY). */
    private static final int SMALL_BODY_CAP = 8 * 1024;

    private Eventloop eventloop;
    private Thread eventloopThread;
    private HttpServer server;
    private NetworkParameters params;
    private NodeService node;
    private int port;
    /** The ingest pool of the test servlet: it holds each task until a test runs it on the event loop. */
    private final Queue<Runnable> queuedIngest = new ConcurrentLinkedQueue<>();

    @BeforeEach
    void setUp() throws Exception {
        params = NetworkParameters.testnet().toBuilder()
            .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(4).build();
        var pair = generateKeyPairTyped();
        PublicKey key = pair.publicKey();
        LedgerSnapshot snapshot = new LedgerSnapshot("test", 0, params.chainId());
        snapshot.put(PublicAddress.of(key), new TransactionAmount(1_000_000L));
        var verifier = new SignatureVerifier();
        ChainEngine engine = ChainEngine.boot(params, TestNodeStores.inMemory(), snapshot)
            .verifier(verifier).build();
        MemPool mempool = new MemPool(params, verifier, engine, 1000);

        eventloop = Eventloop.create();
        node = new NodeService(engine, mempool);
        var servlet = NodeApi.servlet(eventloop, node,
            new RateLimiter(1000, 1000, 8192), null, null, TOKEN, null, queuedIngest::add, null, false, false);
        port = freePort();
        server = serve(servlet, port);
        eventloop.keepAlive(true);
        eventloopThread = new Thread(eventloop, "slow-body-eventloop");
        eventloopThread.setDaemon(true);
        eventloopThread.start();
        eventloop.submit(() -> server.listen()).get();
    }

    private static int freePort() throws IOException {
        try (var probe = new java.net.ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    /** A server with the production read/write timeout, on this test's event loop; not yet listening. */
    private HttpServer serve(io.activej.http.AsyncServlet servlet, int listenPort) {
        return HttpServer.builder(eventloop, servlet)
            .withListenAddress(new InetSocketAddress("127.0.0.1", listenPort))
            .withReadWriteTimeout(READ_WRITE_TIMEOUT)
            .build();
    }

    @AfterEach
    void tearDown() throws Exception {
        // A queued ingest task holds its exchange open, and the server's close waits for every exchange.
        drainIngest();
        eventloop.submit(() -> server.close()).get();
        eventloop.keepAlive(false);
        eventloop.execute(eventloop::breakEventloop);
        eventloopThread.join(2000);
    }

    /**
     * Announces a 4096-byte body, then sends one byte per second for about 13 s, so the body never
     * completes but never goes idle for the 30 s inactivity timer either. The server must end the
     * exchange at the body deadline: its 408 reply, then the close, while the drip is still going.
     * A socket still open after the drip is a trickled body holding its connection past the bound.
     */
    @Test
    void aTrickledBodyIsDroppedAtItsDeadlineNotAtTheIdleTimeout() throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(head("POST /add_transaction", 4096).getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            drip(out);

            String answer = answerAfterDrip(socket);
            assertTrue(answer.startsWith("HTTP/1.1 408"), "the exchange must end with a 408 answer: " + answer);
        }
    }

    /**
     * A body announced to a route that refuses the request before it reads any body (here /add_peer
     * without its bearer token) must not be left unread: the 401 is answered, and the connection is
     * then closed, rather than kept open for as long as the client trickles the body.
     */
    @Test
    void aTrickledBodyOfARefusedRequestDoesNotKeepItsConnection() throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(head("POST /add_peer", 4096).getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            drip(out);

            String answer = answerAfterDrip(socket);
            assertTrue(answer.startsWith("HTTP/1.1 401"), "the refusal must be answered: " + answer);
        }
    }

    /**
     * A body announced to a path no route claims is never read by any route, so it must not be left
     * unread either: the generic 400 is answered, and the connection is then closed rather than kept
     * open for as long as the client trickles the body.
     */
    @Test
    void aTrickledBodyOfAnUnroutedPathDoesNotKeepItsConnection() throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(head("POST /no-such-route", 4096).getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            drip(out);

            String answer = answerAfterDrip(socket);
            assertTrue(answer.startsWith("HTTP/1.1 400"), "the unrouted path must be answered 400: " + answer);
        }
    }

    /**
     * Announced bodies share one in-flight budget. Each /submit reserves a full block cap before it
     * is read, so the budget admits exactly {@code IN_FLIGHT_BODY_BYTES / cap} of them; the next one
     * must be answered 429 straight away, while its body is still unsent, and no admitted body may
     * be answered.
     */
    @Test
    void aBodyPastTheInFlightBudgetIsRefusedBeforeItIsRead() throws Exception {
        int cap = params.maxBlockSizeBytes() + 1024;
        int admitted = NodeApi.IN_FLIGHT_BODY_BYTES / cap;
        List<Socket> held = new ArrayList<>();
        try {
            for (int i = 0; i <= admitted; i++) {
                Socket socket = new Socket();
                held.add(socket);
                socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
                socket.getOutputStream().write(head("POST /submit", 1024).getBytes(StandardCharsets.ISO_8859_1));
                socket.getOutputStream().flush();
            }
            awaitAnswer(held);

            List<String> answered = new ArrayList<>();
            for (int i = 0; i < held.size(); i++) {
                if (held.get(i).getInputStream().available() > 0) {
                    answered.add(i + " " + statusLine(held.get(i)));
                }
            }
            // The server reads heads in no fixed order, so the refused socket is not necessarily the last.
            // An admitted body never gets its body here, so it can never be answered, late or not.
            assertEquals(1, answered.size(), "only the body past the budget is answered: " + answered);
            assertTrue(answered.get(0).contains(" HTTP/1.1 429 "), "the refused body is answered 429: " + answered);
        } finally {
            for (Socket socket : held) {
                socket.close();
            }
        }
    }

    /**
     * One client holds at most {@code CLIENT_IN_FLIGHT_BODY_BYTES} of request bodies at once, its
     * address read the way every per-client limit reads it (here the right-most X-Forwarded-For hop
     * behind a trusted proxy). Three /submit bodies at the block cap fit; the fourth from the same
     * client is answered 429 at once, a whole answer that names the client's limit, before any of its
     * body is sent, while another client is still admitted. Once the first client's bodies end, it is
     * admitted again: the share is released on every way out of a read, a dropped connection included,
     * and after each answer: more bodies than the share holds, sent one after the other, are all admitted.
     */
    @Test
    void aClientPastItsShareOfTheBodyBudgetIsRefusedWholeWhileAnotherClientIsAdmitted() throws Exception {
        // The client's share of the push rate (API-14) lets a client start a few pushes a second; it is
        // widened here so that the bound under test is the body share, not the rate.
        NodeService proxiedNode = nodeWith(AdmissionControl.builder()
            .submitShare(new RateLimiter(1000, 1000, 8192)).build());
        var servlet = NodeApi.servlet(eventloop, proxiedNode,
            new RateLimiter(1000, 1000, 8192), null, null, TOKEN, null, queuedIngest::add, null, false, true);
        int proxiedPort = freePort();
        HttpServer proxied = serve(servlet, proxiedPort);
        eventloop.submit(() -> proxied.listen()).get();
        int cap = params.maxBlockSizeBytes() + 1024;
        int admitted = NodeApi.CLIENT_IN_FLIGHT_BODY_BYTES / cap;
        List<Socket> held = new ArrayList<>();
        try {
            for (int i = 0; i < admitted; i++) {
                held.add(announce(proxiedPort, "203.0.113.7"));
            }
            Thread.sleep(300);
            for (Socket socket : held) {
                assertEquals(0, socket.getInputStream().available(), "a body within the share is waited for");
            }

            Socket refused = announce(proxiedPort, "203.0.113.7");
            held.add(refused);
            refused.setSoTimeout(5_000);
            String answer = new String(refused.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            assertTrue(answer.startsWith("HTTP/1.1 429 "), "past the share: " + answer);
            int lengthAt = answer.indexOf("Content-Length: ") + "Content-Length: ".length();
            int length = Integer.parseInt(answer.substring(lengthAt, answer.indexOf("\r\n", lengthAt)));
            int bodyAt = answer.indexOf("\r\n\r\n") + 4;
            String body = answer.substring(bodyAt, Math.min(answer.length(), bodyAt + length));
            assertEquals(length, body.length(), "the whole answer arrives before the connection goes: " + answer);
            assertTrue(body.contains("in flight from this client"), "the answer names the client's limit: " + body);

            Socket other = completeSubmit(proxiedPort, "203.0.113.8");
            held.add(other);
            awaitQueued(1);
            drainIngest();

            for (int i = 0; i < admitted; i++) {
                held.get(i).close(); // the client goes away: its reads fail and their reservations end
            }
            long deadline = System.nanoTime() + 5_000_000_000L;
            boolean readmitted = false;
            while (!readmitted && System.nanoTime() < deadline) {
                Socket again = completeSubmit(proxiedPort, "203.0.113.7");
                held.add(again);
                Thread.sleep(100);
                readmitted = queuedIngest.size() == 1;
                if (!readmitted) {
                    assertTrue(statusLine(again).startsWith("HTTP/1.1 429 "), "refused while the share is held");
                }
            }
            assertTrue(readmitted, "the client is admitted again once its bodies have ended");

            drainIngest();
            for (int i = 0; i <= admitted; i++) {
                Socket next = completeSubmit(proxiedPort, "203.0.113.7");
                held.add(next);
                awaitQueued(1);
                drainIngest();
                assertTrue(statusLine(next).startsWith("HTTP/1.1 400 "), "an answered body gives its share back");
            }
        } finally {
            for (Socket socket : held) {
                socket.close();
            }
            drainIngest();
            eventloop.submit(() -> proxied.close()).get();
            proxiedNode.close();
        }
    }

    /** A node like the one of {@link #setUp}, under the given admission budgets. */
    private NodeService nodeWith(AdmissionControl admission) {
        LedgerSnapshot snapshot = new LedgerSnapshot("test", 0, params.chainId());
        var verifier = new SignatureVerifier();
        ChainEngine engine = ChainEngine.boot(params, TestNodeStores.inMemory(), snapshot).verifier(verifier).build();
        return new NodeService(engine, new MemPool(params, verifier, engine, 1000), admission);
    }

    /** Opens a connection through the trusted proxy for {@code client} and announces a 1 KiB /submit body it never sends. */
    private static Socket announce(int toPort, String client) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", toPort), 5_000);
        String head = head("POST /submit", 1024);
        head = head.substring(0, head.length() - 2) + "X-Forwarded-For: " + client + "\r\n\r\n";
        socket.getOutputStream().write(head.getBytes(StandardCharsets.ISO_8859_1));
        socket.getOutputStream().flush();
        return socket;
    }

    /** As {@link #completeSubmit()}, through the trusted proxy for {@code client}. */
    private static Socket completeSubmit(int toPort, String client) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", toPort), 5_000);
        socket.setSoTimeout(5_000);
        String head = head("POST /submit", 1);
        head = head.substring(0, head.length() - 2) + "X-Forwarded-For: " + client + "\r\n\r\n";
        socket.getOutputStream().write((head + "x").getBytes(StandardCharsets.ISO_8859_1));
        socket.getOutputStream().flush();
        return socket;
    }

    /**
     * A /submit body that is read in full is handed to the ingest pool, which holds it queued, and
     * its reservation must last until its handler answers: a queued body still occupies memory. With
     * the budget released at the end of the read, the sixteenth complete body would be admitted and
     * the queue would hold 16 x cap bytes outside the 64 MiB budget. Once the pool runs the queued
     * handlers and they answer, their reservations end and a new body is admitted again.
     */
    @Test
    void aBodyQueuedForIngestHoldsItsReservationUntilItIsAnswered() throws Exception {
        int cap = params.maxBlockSizeBytes() + 1024;
        int admitted = NodeApi.IN_FLIGHT_BODY_BYTES / cap;
        List<Socket> queued = new ArrayList<>();
        try {
            for (int i = 0; i < admitted; i++) {
                queued.add(completeSubmit());
            }
            awaitQueued(admitted);

            Socket refused = completeSubmit();
            queued.add(refused);
            String answer = statusLine(refused);
            assertTrue(answer.startsWith("HTTP/1.1 429 "),
                "a body past the budget is refused while the queued bodies hold it: " + answer);

            drainIngest();
            for (int i = 0; i < admitted; i++) {
                assertTrue(statusLine(queued.get(i)).startsWith("HTTP/1.1 400 "),
                    "a queued body is answered once its handler runs");
            }

            queued.add(completeSubmit());
            awaitQueued(1);
        } finally {
            for (Socket socket : queued) {
                socket.close();
            }
        }
    }

    /**
     * A peer gossips a full-size block with the JDK HttpClient (PeerBroadcaster), which counts a 429
     * as pacing and an IOException as a failed send. The node does not read a refused body (here the
     * per-IP limiter refuses every /submit), so the 4 MiB send stalls until the connection is dropped
     * one grace after the answer. The JDK client reads the answer while it sends, so it still reports
     * the 429, not the reset (each send takes about the grace, 1 s).
     */
    @Test
    void aRefusedFullSizeBlockStillReachesAJdkSenderAsA429() throws Exception {
        int refusingPort = freePort();
        HttpServer refusing = serve(NodeApi.servlet(eventloop, node, new RateLimiter(1, 60_000, 100)), refusingPort);
        eventloop.submit(() -> refusing.listen()).get();
        try {
            var client = java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            var request = java.net.http.HttpRequest.newBuilder(
                    java.net.URI.create("http://127.0.0.1:" + refusingPort + "/submit"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/octet-stream")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(new byte[params.maxBlockSizeBytes()]))
                .build();
            var response = client.send(request, java.net.http.HttpResponse.BodyHandlers.discarding());
            assertEquals(429, response.statusCode(), "the refused block is answered, not turned into a send failure");
        } finally {
            eventloop.submit(() -> refusing.close()).get();
        }
    }

    /**
     * A body with a content coding is answered 415 before its route reads it: ActiveJ would inflate a
     * gzip body on the event loop before the route's cap applies, and no client of this API compresses
     * its body. A second Content-Encoding header counts too, since ActiveJ inflates when any of them is
     * gzip. Identity is no coding at all, so it is accepted.
     */
    @Test
    void aContentEncodedBodyIsRefused415BeforeItsRouteReadsIt() throws Exception {
        byte[] plain = "{\"url\":\"http://127.0.0.1:1/\"}".getBytes(StandardCharsets.UTF_8);

        String gzipped = postWithBearer(gzip(plain), "Content-Encoding: gzip\r\n");
        assertTrue(gzipped.startsWith("HTTP/1.1 415"), "a gzip body is refused, not inflated: " + gzipped);
        String other = postWithBearer(plain, "Content-Encoding: br\r\n");
        assertTrue(other.startsWith("HTTP/1.1 415"), "any coding but identity is refused: " + other);
        String second = postWithBearer(plain, "Content-Encoding: identity\r\nContent-Encoding: gzip\r\n");
        assertTrue(second.startsWith("HTTP/1.1 415"), "a gzip coding in a second header is refused: " + second);
        String identity = postWithBearer(plain, "Content-Encoding: identity\r\n");
        assertTrue(identity.startsWith("HTTP/1.1 200"), "identity is no coding: " + identity);
    }

    /**
     * About 16 KiB of compressed zeros inflates to 16 MiB. ActiveJ's inflater inflates every buffered
     * input buffer whole before the route's cap sees any of it, so such a body cost the event loop
     * 16 MiB of work and allocation per request. It must be answered 415 with none of it inflated:
     * the event loop allocates far less than the inflated size, and no handler is queued.
     */
    @Test
    void aGzipBombIsRefusedWithoutBeingInflated() throws Exception {
        byte[] bomb = gzip(new byte[16 * 1024 * 1024]);
        var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long before = threads.getThreadAllocatedBytes(eventloopThread.threadId());

        String answer;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(5_000);
            ByteArrayOutputStream request = new ByteArrayOutputStream();
            request.write(("POST /submit HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Encoding: gzip\r\n"
                + "Content-Length: " + bomb.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            request.write(bomb);
            socket.getOutputStream().write(request.toByteArray());
            socket.getOutputStream().flush();
            answer = answerAfterDrip(socket);
        }
        long allocated = threads.getThreadAllocatedBytes(eventloopThread.threadId()) - before;

        assertTrue(allocated < 2 * 1024 * 1024,
            "the event loop allocated " + allocated + " bytes for a " + bomb.length + "-byte bomb");
        assertTrue(answer.startsWith("HTTP/1.1 415"), "the bomb is refused 415: " + answer);
        assertTrue(queuedIngest.isEmpty(), "no handler ran for the bomb");
    }

    /**
     * A trickled body with a content coding is dropped like any refused body: the 415 is answered,
     * and the connection is then closed rather than kept open for as long as the client trickles.
     */
    @Test
    void aTrickledEncodedBodyIsAnswered415AndDoesNotKeepItsConnection() throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(("POST /submit HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Encoding: gzip\r\n"
                + "Content-Length: 4096\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            drip(out);

            String answer = answerAfterDrip(socket);
            assertTrue(answer.startsWith("HTTP/1.1 415"), "the encoded body is refused: " + answer);
        }
    }

    private static byte[] gzip(byte[] plain) throws IOException {
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(gz)) {
            out.write(plain);
        }
        return gz.toByteArray();
    }

    /**
     * The small-body cap is exact: a /add_peer body of exactly the cap is read and accepted, one byte
     * more is refused 400 before it is taken into the handler.
     */
    @Test
    void aSmallBodyIsAcceptedAtTheCapAndRefusedOneByteOver() throws Exception {
        String head = "{\"url\":\"http://127.0.0.1:1/\",\"pad\":\"";
        String tail = "\"}";
        String atCap = head + "x".repeat(SMALL_BODY_CAP - head.length() - tail.length()) + tail;
        assertEquals(SMALL_BODY_CAP, atCap.length());

        assertTrue(postWithBearer(atCap).startsWith("HTTP/1.1 200"), "a body of exactly the cap is accepted");
        assertTrue(postWithBearer(atCap + " ").startsWith("HTTP/1.1 400"), "one byte past the cap is refused 400");
    }

    private static String head(String requestLine, int contentLength) {
        return requestLine + " HTTP/1.1\r\n"
            + "Host: 127.0.0.1\r\n"
            + "Content-Length: " + contentLength + "\r\n"
            + "\r\n";
    }

    /** Waits until one of the sockets has an answer to read, or 5 s pass: a refused body is answered at once. */
    private static void awaitAnswer(List<Socket> sockets) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            for (Socket socket : sockets) {
                if (socket.getInputStream().available() > 0) {
                    return;
                }
            }
            Thread.sleep(10);
        }
    }

    /** Runs every queued ingest task on the event loop, as the pool's workers would, and waits for it. */
    private void drainIngest() throws Exception {
        eventloop.submit(() -> {
            Runnable task;
            while ((task = queuedIngest.poll()) != null) {
                task.run();
            }
        }).get();
    }

    /** Waits, for 5 s at most, until the ingest pool holds {@code count} tasks. */
    private void awaitQueued(int count) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (queuedIngest.size() != count && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(count, queuedIngest.size(), "the ingest pool holds the admitted bodies");
    }

    /** Opens a connection and sends a /submit whose one-byte body is complete, so its read finishes. */
    private Socket completeSubmit() throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
        socket.setSoTimeout(5_000);
        socket.getOutputStream().write((head("POST /submit", 1) + "x").getBytes(StandardCharsets.ISO_8859_1));
        socket.getOutputStream().flush();
        return socket;
    }

    /** The status line of the answer on the socket, or a note when none arrives within the socket timeout. */
    private static String statusLine(Socket socket) throws IOException {
        try {
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))
                .readLine();
        } catch (SocketTimeoutException silent) {
            return "no answer";
        }
    }

    /** Sends one byte per second for DRIP_BYTES seconds, stopping early once the server has closed. */
    private static void drip(OutputStream out) throws InterruptedException {
        for (int i = 0; i < DRIP_BYTES; i++) {
            Thread.sleep(DRIP_INTERVAL_MS);
            try {
                out.write('x');
                out.flush();
            } catch (IOException closedByServer) {
                return; // the server ended the exchange: its answer is read below
            }
        }
    }

    /** The whole answer up to end-of-stream; a socket still open at the read timeout fails the test. */
    private static String answerAfterDrip(Socket socket) throws IOException {
        try {
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        } catch (SocketTimeoutException stillOpen) {
            fail("the connection stayed open past the drip, holding its trickled body");
            return null;
        }
    }

    /** POSTs a /add_peer body with the bearer token and returns the raw answer, read to the close. */
    private String postWithBearer(String body) throws IOException {
        return postWithBearer(body.getBytes(StandardCharsets.ISO_8859_1), "");
    }

    /** As above for a raw body, with extra header lines (each ending in CRLF) in the request head. */
    private String postWithBearer(byte[] body, String extraHeaders) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(5_000);
            String head = "POST /add_peer HTTP/1.1\r\n"
                + "Host: 127.0.0.1\r\n"
                + "Authorization: Bearer " + TOKEN + "\r\n"
                + extraHeaders
                + "Connection: close\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "\r\n";
            socket.getOutputStream().write(head.getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().write(body);
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }
}
