package rhizome.wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import rhizome.core.blockchain.NetworkParameters;

/**
 * What the CLI makes of a node's ANSWER, as the operator sees it: the exit code and the two
 * terminal streams. A hostile node must not reach the terminal through a failure path, and a
 * read-only command must tell a script that the node refused it.
 */
class WalletCliNodeAnswerTest {

    private static final String TESTNET = String.valueOf(NetworkParameters.testnet().chainId());
    /** A JSON string whose escape decodes to an ESC byte AFTER the transport's control-character filter. */
    private static final String ESCAPED = "\\u001b[2J\\u001b[1;1Hfake";

    /**
     * A node that answers a number field with a string (or not with JSON at all) makes the JSON
     * getters throw, and org.json quotes the DECODED value in the message. That text is the node's,
     * so no failure path may print it raw or let the JVM print a stack trace.
     */
    @Test
    void aHostileJsonAnswerFailsWithExitTwoAndNothingRawOnTheTerminal(@TempDir Path dir) throws Exception {
        String keyfile = dir.resolve("wallet.key").toString();
        assertEquals(0, WalletCli.run(new String[] {"keygen", keyfile, "--plaintext"}));
        String address = Wallet.create().address().toHexString();

        String[][] cases = {
            // {path the node answers hostilely, its body}
            {"/info", "{\"chainId\":\"" + ESCAPED + "\"}"},
            {"/wallet", "{\"balance\":1,\"nextNonce\":\"" + ESCAPED + "\"}"},
            {"/add_transaction", "{\"status\":[\"" + ESCAPED + "\"]}"},
            {"/info", "{\"chainId\":\"" + ESCAPED},
        };
        for (String[] hostile : cases) {
            var replies = new HashMap<>(chainAndNonce());
            replies.put(hostile[0], hostile[1]);
            HttpServer node = serve(new AtomicInteger(200), replies);
            try {
                String url = url(node);
                var signing = run("send", url, keyfile, address, "1", "--network", "testnet");
                assertQuietFailure("send / " + hostile[0], signing);
                if (hostile[0].equals("/wallet")) {
                    assertQuietFailure("balance / " + hostile[0], run("balance", url, address));
                }
            } finally {
                node.stop(0);
            }
        }
    }

    /**
     * A node that refuses a read ("not found", "slow down") answers with a non-2xx status and a
     * JSON error. The body is still printed, but the exit code says it failed, so a script can tell.
     */
    @Test
    void readOnlyCommandsExitOneWhenTheNodeAnswersAnErrorStatus() throws Exception {
        String id = "0".repeat(64);
        String address = Wallet.create().address().toHexString();
        var status = new AtomicInteger(200);
        HttpServer node = serve(status, Map.of("/box", "{\"error\":\"no \u001b[2Jsuch thing\"}",
            "/boxes", "{\"error\":\"no \u001b[2Jsuch thing\"}",
            "/call_readonly", "{\"error\":\"no \u001b[2Jsuch thing\"}",
            "/token", "{\"error\":\"no \u001b[2Jsuch thing\"}",
            "/token_balance", "{\"error\":\"no \u001b[2Jsuch thing\"}",
            "/tokens", "{\"error\":\"no \u001b[2Jsuch thing\"}"));
        try {
            String url = url(node);
            String[][] commands = {
                {"box-show", url, id},
                {"box-list", url, address},
                {"call-readonly", url, address, ""},
                {"token-show", url, id},
                {"token-balance", url, id, address},
                {"token-list", url, address},
            };
            for (String[] command : commands) {
                status.set(200);
                var ok = run(command);
                assertEquals(0, ok.code(), command[0] + " on a 200: " + ok.err());
                assertTrue(ok.out().contains("no [2Jsuch thing"), command[0] + " prints the body");

                for (int refused : new int[] {404, 429, 500}) {
                    status.set(refused);
                    var failed = run(command);
                    assertEquals(1, failed.code(), command[0] + " on a " + refused);
                    assertTrue(failed.out().contains("no [2Jsuch thing"),
                        command[0] + " still prints the node's answer: " + failed.out());
                    assertFalse(failed.out().contains("\u001b"), command[0] + " printed an escape byte");
                }
            }
        } finally {
            node.stop(0);
        }
    }

    private static void assertQuietFailure(String what, Ran ran) {
        assertEquals(2, ran.code(), what + ": a node failure exits 2; stderr: " + ran.err());
        assertTrue(ran.err().contains("error:"), what + ": one error line is reported: " + ran.err());
        assertFalse(ran.err().contains("\u001b"), what + ": an escape byte reached stderr");
        assertFalse(ran.out().contains("\u001b"), what + ": an escape byte reached stdout");
        assertFalse(ran.err().contains("\tat "), what + ": a stack trace reached stderr: " + ran.err());
        assertFalse(ran.err().contains("Exception"), what + ": an exception dump reached stderr: " + ran.err());
    }

    // ---- helpers for the offline stub node ----

    private record Ran(int code, String out, String err) {}

    /** One CLI invocation as the operator sees it: exit code, stdout and stderr. */
    private static Ran run(String... args) throws Exception {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        try {
            int code = WalletCli.run(args);
            return new Ran(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
    }

    /** Replies a node gives for a chainId and a next nonce, with an accepted submission. */
    private static Map<String, String> chainAndNonce() {
        return Map.of("/info", "{\"chainId\":" + TESTNET + "}",
            "/wallet", "{\"balance\":1000000000000,\"nextNonce\":0}",
            "/add_transaction", "{\"status\":\"SUCCESS\"}");
    }

    /** A stub node answering each path with its raw body under the CURRENT status code. */
    private static HttpServer serve(AtomicInteger status, Map<String, String> bodies) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] body = bodies.getOrDefault(ex.getRequestURI().getPath(), "{}")
                .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status.get(), body.length);
            try (var out = ex.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return server;
    }

    private static String url(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
}
