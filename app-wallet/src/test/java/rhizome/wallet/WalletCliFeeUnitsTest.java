package rhizome.wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import rhizome.core.blockchain.NetworkParameters;

/**
 * The wallet counts amounts and fees in RHZ while a node advertises {@code minFee} in base units
 * (1 RHZ = 10000 base units). Typing the advertised {@code minFee} as the fee therefore pays 10000
 * times the floor; the wallet refuses a fee over 100 times the floor unless {@code --force}, and
 * reminds the operator of the units when the node answers {@code BALANCE_TOO_LOW}.
 */
class WalletCliFeeUnitsTest {

    private static final long MIN_FEE_BASE_UNITS = 10;

    @Test
    void feeFarAboveTheFloorIsImplausibleAndTheFloorItselfIsNot() {
        assertTrue(WalletCli.feeIsImplausible(100_000, MIN_FEE_BASE_UNITS), "10 RHZ against a floor of 10 base units");
        assertTrue(WalletCli.feeIsImplausible(1_100, MIN_FEE_BASE_UNITS), "110 times the floor");
        assertFalse(WalletCli.feeIsImplausible(1_000, MIN_FEE_BASE_UNITS), "exactly 100 times the floor");
        assertFalse(WalletCli.feeIsImplausible(10, MIN_FEE_BASE_UNITS), "the floor itself");
        assertFalse(WalletCli.feeIsImplausible(100_000, 0), "no floor advertised, nothing to compare");
    }

    @Test
    void aFeeTypedInBaseUnitsIsRefusedBeforeAnythingIsSubmitted(@TempDir Path dir) throws Throwable {
        Harness h = new Harness(dir, "SUCCESS");
        try {
            // "10" is the node's minFee in base units, read as 10 RHZ: 10000 times the floor.
            var e = assertThrows(IllegalArgumentException.class,
                () -> WalletCli.dispatch(h.send("1", "10")));
            assertTrue(e.getMessage().contains("Fees are in RHZ, not base units"), e.getMessage());
            assertTrue(e.getMessage().contains("minimum fee of 10 base units (0.001 RHZ)"), e.getMessage());
            assertEquals(0, h.submissions.get(), "a refused fee reaches no submit");
        } finally {
            h.node.stop(0);
        }
    }

    @Test
    void theFloorInRhzIsAcceptedAndForceOverridesTheRefusal(@TempDir Path dir) throws Throwable {
        Harness h = new Harness(dir, "SUCCESS");
        try {
            assertEquals(0, WalletCli.dispatch(h.send("1", "0.001")), "minFee 10 is 0.001 RHZ");
            assertEquals(1, h.submissions.get());
            assertEquals(0, WalletCli.dispatch(h.send("1", "10", "--force")), "an explicit override pays it");
            assertEquals(2, h.submissions.get());
        } finally {
            h.node.stop(0);
        }
    }

    @Test
    void aBalanceTooLowVerdictRemindsTheOperatorOfTheUnits(@TempDir Path dir) throws Throwable {
        Harness h = new Harness(dir, "BALANCE_TOO_LOW");
        try {
            String err = stderrOf(() -> assertEquals(1, WalletCli.dispatch(h.send("1000", "0.001"))));
            assertTrue(err.contains("hint: amount and fee are in RHZ (1 RHZ = 10000 base units)"), err);
        } finally {
            h.node.stop(0);
        }
    }

    /** A stub node advertising a floor of {@code MIN_FEE_BASE_UNITS}, counting the submissions it sees. */
    private static final class Harness {
        final AtomicInteger submissions = new AtomicInteger();
        final HttpServer node;
        final String url;
        final String keyfile;
        final String to = Wallet.create().address().toHexString();

        Harness(Path dir, String verdict) throws Exception {
            keyfile = dir.resolve("wallet.key").toString();
            assertEquals(0, WalletCli.dispatch(new String[] {"keygen", keyfile, "--plaintext"}));
            int chainId = NetworkParameters.testnet().chainId();
            var answer = new AtomicReference<>(verdict);
            node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            node.createContext("/", ex -> {
                ex.getRequestBody().readAllBytes();
                String body = switch (ex.getRequestURI().getPath()) {
                    case "/info" -> "{\"chainId\":" + chainId + ",\"minFee\":" + MIN_FEE_BASE_UNITS + "}";
                    case "/wallet" -> "{\"balance\":1000000000000,\"nextNonce\":0}";
                    case "/add_transaction" -> {
                        submissions.incrementAndGet();
                        yield "{\"status\":\"" + answer.get() + "\"}";
                    }
                    default -> "{}";
                };
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, bytes.length);
                try (var out = ex.getResponseBody()) {
                    out.write(bytes);
                }
            });
            node.start();
            url = "http://127.0.0.1:" + node.getAddress().getPort();
        }

        String[] send(String amount, String fee, String... extra) {
            String[] base = {"send", url, keyfile, to, amount, fee, "--network", "testnet"};
            String[] all = java.util.Arrays.copyOf(base, base.length + extra.length);
            System.arraycopy(extra, 0, all, base.length, extra.length);
            return all;
        }
    }

    /** Everything {@code action} writes to standard error. */
    private static String stderrOf(Executable action) throws Throwable {
        PrintStream original = System.err;
        var captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            action.execute();
        } finally {
            System.setErr(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }
}
