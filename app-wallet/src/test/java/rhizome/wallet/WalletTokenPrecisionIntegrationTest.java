package rhizome.wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.common.Constants;
import rhizome.core.transaction.TransactionAmount;
import rhizome.core.ledger.LedgerSnapshot;
import rhizome.core.ledger.PublicAddress;
import rhizome.crypto.PowAlgorithm;
import rhizome.node.NodeConfig;
import rhizome.node.RhizomeNode;

/**
 * L15: a token quantity is chosen by its minter anywhere up to 2^63-1, past the 2^53 a JS
 * {@code Number} holds, so the node serves it as a decimal string. This drives the real CLI
 * ({@code token-mint}, {@code token-transfer}, then {@code token-show} / {@code token-balance} /
 * {@code token-list}) against a real mining node and checks that a supply of 2^62 and a balance one
 * unit away from it come back digit for digit — the two figures a rounded number could not tell apart.
 */
class WalletTokenPrecisionIntegrationTest {

    private static final long SUPPLY = 1L << 62;
    private static final String SUPPLY_TEXT = "4611686018427387904";
    private static final String BOB_TEXT = "4611686018427387903";

    @TempDir
    Path tempDir;

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    /** Runs one CLI command in-process and returns what it printed on stdout. */
    private static String cli(String... args) throws Exception {
        PrintStream original = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try (PrintStream sink = new PrintStream(captured, true, StandardCharsets.UTF_8)) {
            System.setOut(sink);
            assertEquals(0, WalletCli.dispatch(args), String.join(" ", args));
        } finally {
            System.setOut(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    /** The one JSON line a read command printed. The node logs on the same stdout while it mines, so
     *  the capture can hold log lines too; they never start with a brace. */
    private static String cliJson(String... args) throws Exception {
        for (String l : cli(args).split("\\R")) {
            if (l.startsWith("{")) {
                return l;
            }
        }
        throw new AssertionError("no JSON line printed by " + String.join(" ", args));
    }

    private static String line(String output, String prefix) {
        for (String l : output.split("\\R")) {
            if (l.startsWith(prefix)) {
                return l.substring(prefix.length()).trim();
            }
        }
        throw new AssertionError("no '" + prefix + "' line in:\n" + output);
    }

    @Test
    void aSupplyOfTwoPow62RoundTripsExactlyThroughTheWalletCli() throws Exception {
        NetworkParameters params = NetworkParameters.testnet().toBuilder()
            .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).build();

        String aliceKey = tempDir.resolve("alice.key").toString();
        assertEquals(0, WalletCli.dispatch(new String[] {"keygen", aliceKey, "--plaintext"}));
        PublicAddress alice = Wallet.load(Path.of(aliceKey)).address();
        PublicAddress bob = Wallet.create().address(); // a checksummed recipient: sends check it

        LedgerSnapshot snapshot = new LedgerSnapshot("test", 0, params.chainId());
        snapshot.put(alice, new TransactionAmount(1000 * Constants.DECIMAL_SCALE_FACTOR));
        Path snapFile = tempDir.resolve("snapshot.json");
        Files.writeString(snapFile, snapshot.toJson().toString(), StandardCharsets.UTF_8);

        int port = freePort();
        NodeConfig config = NodeConfig.defaults(params, tempDir.resolve("data").toString(), port)
            .withSnapshot(snapFile.toString())
            .withMiner(PublicAddress.random())
            .withBlockIntervalMs(50);

        try (RhizomeNode node = new RhizomeNode(config)) {
            node.start();
            String url = "http://127.0.0.1:" + port;
            WalletClient client = new WalletClient(url);

            String minted = cli("token-mint", url, aliceKey, "BIG", "Big supply", Long.toString(SUPPLY), "0",
                "--network", "testnet");
            assertEquals("SUCCESS", line(minted, "status:"));
            String tokenId = line(minted, "token:").toLowerCase();

            awaitToken(client, tokenId);
            String shown = cliJson("token-show", url, tokenId);
            assertEquals(SUPPLY_TEXT, new JSONObject(shown).getString("totalSupply"));
            assertTrue(shown.contains("\"totalSupply\":\"" + SUPPLY_TEXT + "\""),
                "token-show prints the quantity as a quoted decimal: " + shown);

            String balance = cliJson("token-balance", url, tokenId, alice.toHexString());
            assertEquals(SUPPLY_TEXT, new JSONObject(balance).getString("balance"));

            // Moving all but one unit leaves two balances that differ only below the digits a
            // 53-bit mantissa keeps: both must survive as written.
            String sent = cli("token-transfer", url, aliceKey, tokenId, bob.toHexString(), BOB_TEXT,
                "--network", "testnet");
            assertEquals("SUCCESS", line(sent, "status:"));
            awaitBalance(client, tokenId, bob, BOB_TEXT);

            assertEquals(BOB_TEXT, new JSONObject(cliJson("token-balance", url, tokenId, bob.toHexString()))
                .getString("balance"));
            assertEquals("1", new JSONObject(cliJson("token-balance", url, tokenId, alice.toHexString()))
                .getString("balance"));

            JSONObject listed = new JSONObject(cliJson("token-list", url, bob.toHexString()))
                .getJSONArray("tokens").getJSONObject(0);
            assertEquals(BOB_TEXT, listed.getString("balance"));
            assertEquals(SUPPLY_TEXT, listed.getString("totalSupply"));
        }
    }

    private static void awaitToken(WalletClient client, String tokenId) throws Exception {
        long deadline = System.currentTimeMillis() + 25_000;
        while (!client.token(tokenId).body().contains("totalSupply")) {
            assertTrue(System.currentTimeMillis() < deadline, "the mint never confirmed");
            Thread.sleep(50);
        }
    }

    private static void awaitBalance(WalletClient client, String tokenId, PublicAddress who, String expected)
            throws Exception {
        long deadline = System.currentTimeMillis() + 25_000;
        while (!client.tokenBalance(tokenId, who).body().contains("\"" + expected + "\"")) {
            assertTrue(System.currentTimeMillis() < deadline, "the transfer never confirmed");
            Thread.sleep(50);
        }
    }
}
