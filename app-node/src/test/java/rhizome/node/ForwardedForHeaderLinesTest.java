package rhizome.node;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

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
import rhizome.core.mempool.MemPool;
import rhizome.net.RateLimiter;

/**
 * Who a proxied request belongs to when it carries SEVERAL {@code X-Forwarded-For} lines: a proxy
 * that adds its own line (HAProxy's {@code option forwardfor}) instead of overwriting or extending
 * the client's leaves two, and only the proxy's can be believed. Read through the real server,
 * because what becomes of repeated lines is the HTTP library's doing: its header table answers the
 * first one, and other headers of the request can swap them.
 */
class ForwardedForHeaderLinesTest {

    private static final String PROXY_SAW = "203.0.113.5";
    private static final String PROXY_SAW_ANOTHER = "203.0.113.6";

    private Eventloop eventloop;
    private Thread eventloopThread;
    private HttpServer server;
    private NodeService node;
    private int port;

    @BeforeEach
    void setUp() throws Exception {
        NetworkParameters params = NetworkParameters.testnet();
        var verifier = new SignatureVerifier();
        ChainEngine engine = ChainEngine.boot(params, TestNodeStores.inMemory(),
            new LedgerSnapshot("t", 0, params.chainId())).verifier(verifier).build();
        node = new NodeService(engine, new MemPool(params, verifier, engine, 10));
        eventloop = Eventloop.create();
        // One request per client and per minute: the second answer tells whether it is the same client.
        var servlet = NodeApi.servlet(eventloop, node, new RateLimiter(1, 60_000, 100), null, null, null, null,
            false, true);
        try (var probe = new java.net.ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        server = HttpServer.builder(eventloop, servlet)
            .withListenAddress(new InetSocketAddress("127.0.0.1", port)).build();
        eventloop.keepAlive(true);
        eventloopThread = new Thread(eventloop, "forwarded-for-eventloop");
        eventloopThread.setDaemon(true);
        eventloopThread.start();
        eventloop.submit(() -> server.listen()).get();
    }

    @AfterEach
    void tearDown() throws Exception {
        eventloop.submit(() -> server.close()).get();
        eventloop.keepAlive(false);
        eventloop.execute(eventloop::breakEventloop);
        eventloopThread.join(2000);
        node.close();
    }

    @Test
    void aForgedLineBeforeTheProxysOwnDoesNotMakeANewClient() throws Exception {
        assertEquals(200, status("X-Forwarded-For: 198.51.100.1", "X-Forwarded-For: " + PROXY_SAW));
        assertEquals(429, status("X-Forwarded-For: 198.51.100.2", "X-Forwarded-For: " + PROXY_SAW),
            "the client's own line was believed over the proxy's");
    }

    @Test
    void noOtherHeaderOfTheRequestMakesAForgedLineBelieved() throws Exception {
        assertEquals(200, status("X-Forwarded-For: 198.51.100.1", "X-Forwarded-For: " + PROXY_SAW));
        for (int before = 0; before < 12; before++) {
            List<String> lines = new ArrayList<>();
            for (int i = 0; i < before; i++) {
                lines.add("X-Before-" + i + ": 1");
            }
            lines.add("X-Forwarded-For: 198.51.100." + (10 + before));
            lines.add("X-Forwarded-For: " + PROXY_SAW);
            for (int i = 0; i < 20; i++) {
                lines.add("X-After-" + i + ": 1"); // enough to make the table grow, which can swap the two
            }
            assertEquals(429, status(lines.toArray(String[]::new)), before + " headers before the forged line");
        }
    }

    @Test
    void oneLineStillNamesTheClientByItsLastHop() throws Exception {
        assertEquals(200, status("X-Forwarded-For: 198.51.100.1, " + PROXY_SAW));
        assertEquals(429, status("X-Forwarded-For: 198.51.100.2, " + PROXY_SAW));
        assertEquals(200, status("X-Forwarded-For: 198.51.100.1, " + PROXY_SAW_ANOTHER));
    }

    /** The status of one {@code GET /block_count} sent with these header lines, in this order. */
    private int status(String... headerLines) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(5_000);
            String request = "GET /block_count HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n"
                + String.join("\r\n", headerLines) + "\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            String answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            return Integer.parseInt(answer.substring("HTTP/1.1 ".length(), "HTTP/1.1 ".length() + 3));
        }
    }
}
