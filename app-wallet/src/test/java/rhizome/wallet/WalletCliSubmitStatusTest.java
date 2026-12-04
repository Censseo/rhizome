package rhizome.wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import rhizome.core.blockchain.NetworkParameters;

/**
 * Characterises the exit code every submitting command reports for the node's verdict: the line
 * {@code status: <verdict>} is printed, and the command returns 0 only for SUCCESS, 1 otherwise.
 * Each command is driven through its real handler against a stub node, so the verdict-to-code
 * mapping is pinned for all of them, not only for {@code send}.
 */
class WalletCliSubmitStatusTest {

    private static final String TOKEN_ID = "6".repeat(64);
    private static final String BOX_ID = "5".repeat(64);
    private static final String CONTRACT = "00" + "7".repeat(48);

    @Test
    void everySubmittingCommandReturnsZeroOnlyForSuccess(@TempDir Path dir) throws Throwable {
        String keyfile = dir.resolve("wallet.key").toString();
        assertEquals(0, WalletCli.dispatch(new String[] {"keygen", keyfile, "--plaintext"}));
        Path wasm = Files.write(dir.resolve("contract.wasm"), new byte[] {0, 'a', 's', 'm'});
        String to = Wallet.create().address().toHexString(); // sends refuse a bad checksum
        String network = NetworkParameters.testnet().chainId() + "";

        var verdict = new AtomicReference<>("SUCCESS");
        HttpServer node = stub(network, verdict);
        try {
            String url = "http://127.0.0.1:" + node.getAddress().getPort();
            String[][] commands = {
                {"send", url, keyfile, to, "1", "--network", "testnet"},
                {"deploy", url, keyfile, wasm.toString(), "--network", "testnet"},
                {"call", url, keyfile, CONTRACT, "", "--network", "testnet"},
                {"box-create", url, keyfile, "1", "--network", "testnet"},
                {"box-update", url, keyfile, BOX_ID, "--network", "testnet"},
                {"box-spend", url, keyfile, BOX_ID, "--network", "testnet"},
                {"token-mint", url, keyfile, "RZ", "Rhizome", "1000", "6", "--network", "testnet"},
                {"token-transfer", url, keyfile, TOKEN_ID, to, "5", "--network", "testnet"},
                {"token-burn", url, keyfile, TOKEN_ID, "5", "--network", "testnet"},
            };
            for (String[] command : commands) {
                verdict.set("SUCCESS");
                String ok = stdoutOf(() -> assertEquals(0, WalletCli.dispatch(command)));
                assertTrue(ok.contains("status: SUCCESS\n"), command[0] + " prints the SUCCESS verdict: " + ok);

                verdict.set("REJECTED");
                String rejected = stdoutOf(() -> assertEquals(1, WalletCli.dispatch(command), command[0]));
                assertTrue(rejected.contains("status: REJECTED\n"),
                    command[0] + " prints the REJECTED verdict: " + rejected);
            }
        } finally {
            node.stop(0);
        }
    }

    /** A stub node: chain and nonce answers, and a submission answered with the current verdict. */
    private static HttpServer stub(String chainId, AtomicReference<String> verdict) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            String path = ex.getRequestURI().getPath();
            String body = switch (path) {
                case "/info" -> "{\"chainId\":" + chainId + "}";
                case "/wallet" -> "{\"balance\":1000000000000,\"nextNonce\":0}";
                case "/add_transaction" -> "{\"status\":\"" + verdict.get() + "\"}";
                default -> "{}";
            };
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            try (var out = ex.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return server;
    }

    /** Everything {@code action} writes to standard output. */
    private static String stdoutOf(Executable action) throws Throwable {
        PrintStream original = System.out;
        var captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            action.execute();
        } finally {
            System.setOut(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }
}
