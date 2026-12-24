package rhizome.wallet;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.ledger.PublicAddress;
import rhizome.crypto.SignatureScheme;

/** Offline attack cases for the wallet CLI's trust in node answers and operator input. */
class WalletCliHardeningAttackTest {

    /** A bearer token long enough for the node's minimum, used as the operator's API token. */
    private static final String OPERATOR_TOKEN = "operator-token-0123456789";

    /**
     * WALLET-08 — a hostile "testnet" node answers /info with the mainnet chainId; a wallet that
     * pins whatever the node says would sign a mainnet-valid transaction.
     */
    @Test
    void firstContactWithoutAnOperatorStatedNetworkIsRefused() {
        assertThrows(WalletCli.ChainIdMismatchException.class,
            () -> WalletCli.decideChainId(1, null, null));
        String testnet = WalletCli.expectedChainId(null, "testnet", null);
        assertEquals(String.valueOf(NetworkParameters.testnet().chainId()), testnet);
        int mainnetId = NetworkParameters.cleanMainnet().chainId();
        assertThrows(WalletCli.ChainIdMismatchException.class,
            () -> WalletCli.decideChainId(mainnetId, testnet, null),
            "node answering mainnet to a --network testnet request must be refused");
        assertThrows(IllegalArgumentException.class,
            () -> WalletCli.expectedChainId("999", "testnet", null),
            "conflicting --network and --expect-chain-id must be refused");
    }

    /**
     * WALLET-09 — a node answers real+1 and withholds the signed transaction; the second node's
     * nonce exposes it, and --nonce lets the retry re-sign at the same nonce.
     */
    @Test
    void nonceFromAHostileNodeIsCrossCheckedAndOverridable() {
        assertThrows(IllegalArgumentException.class, () -> WalletCli.checkNoncesAgree(8, 7));
        WalletCli.checkNoncesAgree(7, 7);
        assertEquals(7L, WalletCli.parseNonce("7"));
        assertThrows(IllegalArgumentException.class, () -> WalletCli.parseNonce("-1"));
        assertThrows(IllegalArgumentException.class, () -> WalletCli.parseNonce("x"));
    }

    /**
     * WALLET-10 — "1e5" must not send 100000 RHZ; signs, excess precision and long overflow must
     * fail rather than be silently reinterpreted.
     */
    @Test
    void amountsWithExponentSignOrExcessPrecisionAreRefused() {
        assertEquals(15_000L, WalletCli.rhzBaseUnits("1.5"));
        for (String bad : new String[] {"1e5", "1E5", "+1", "-1", ".5", "5.", "1.00001",
                "0x10", " 1", "1 ", "922337203685477.5808", "99999999999999999999999"}) {
            assertThrows(IllegalArgumentException.class, () -> WalletCli.rhzBaseUnits(bad), bad);
        }
    }

    /**
     * WALLET-11 — a group/other-readable passphrase (or API token) file unlocks the wallet for any
     * local user; the CLI refuses it instead of warning.
     */
    @Test
    void secretFileReadableByOthersIsRefused(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("pass");
        Files.writeString(f, "secret\n");
        try {
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r--r--"));
        } catch (UnsupportedOperationException e) {
            return; // non-POSIX filesystem: the check is skipped by design
        }
        var e = assertThrows(IllegalArgumentException.class,
            () -> WalletCli.requireOwnerOnly(f, "passphrase file"));
        assertTrue(e.getMessage().contains("chmod 600"));
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
        WalletCli.requireOwnerOnly(f, "passphrase file");
    }

    /**
     * WALLET-12 — the operator's bearer token rides along to the second node named by
     * --cross-check, a node the operator does not run, so that node learns the token that gates
     * the operator's own node. The cross-check must carry no Authorization header.
     */
    @Test
    void crossCheckNodeNeverReceivesTheOperatorToken(@TempDir Path dir) throws Exception {
        String keyfile = newKey(dir);
        String to = Wallet.create().address().toHexString();
        String testnet = String.valueOf(NetworkParameters.testnet().chainId());
        var primaryAuth = new AtomicReference<String>();
        // One entry per request, null when the header was absent: a node that is never contacted
        // would leave the list empty, and "no token seen" alone would then pass vacuously.
        List<String> secondAuth = Collections.synchronizedList(new ArrayList<>());
        HttpServer primary = serve(primaryAuth, chainAndNonce(testnet, 0));
        HttpServer second = serve(secondAuth::add, chainAndNonce(testnet, 0));
        try {
            assertEquals(0, WalletCli.dispatch(new String[] {"send", url(primary), keyfile, to, "1",
                "--network", "testnet", "--cross-check", url(second), "--api-token", OPERATOR_TOKEN}));
            assertEquals("Bearer " + OPERATOR_TOKEN, primaryAuth.get(),
                "the operator's own node is still presented the token");
            assertFalse(secondAuth.isEmpty(), "the cross-check node was never contacted: nothing is proven");
            assertTrue(secondAuth.stream().allMatch(Objects::isNull),
                "the cross-check node must never receive the operator token");
        } finally {
            primary.stop(0);
            second.stop(0);
        }
    }

    /**
     * WALLET-13 — a key file swapped for a plaintext copy of the same wallet loads silently when
     * the operator supplies a passphrase, because the passphrase is simply ignored. A supplied
     * passphrase must meet an encrypted file or the load is refused.
     */
    @Test
    void plaintextKeyFileIsRefusedWhenAPassphraseWasSupplied(@TempDir Path dir) throws Exception {
        Path keyfile = dir.resolve("swapped.json");
        Wallet.create().save(keyfile, null, true);
        var refused = assertThrows(IOException.class, () -> Wallet.load(keyfile, "s3cret".toCharArray()));
        assertTrue(refused.getMessage().contains("not encrypted"), refused.getMessage());
        assertDoesNotThrow(() -> Wallet.load(keyfile), "a plaintext key with no passphrase stays usable");
        assertDoesNotThrow(() -> Wallet.load(keyfile, new char[0]), "an empty passphrase is no passphrase");
    }

    /**
     * WALLET-14 — a chainId pin kept in cleartext beside an encrypted envelope can be forged by
     * anyone with write access to the key file. A forged pin that matches the node used to be
     * accepted and then sealed, laundering the forgery into an authenticated pin. An unsealed pin
     * must be treated as absent: it is accepted only when the operator names the chain again.
     */
    @Test
    void unsealedPinIsTreatedAsAbsentUnlessTheOperatorNamesTheChain() {
        var unsealed = new Wallet.TofuPin(1, "http://forged.example:7373", false);
        assertThrows(WalletCli.ChainIdMismatchException.class,
            () -> WalletCli.decideChainId(1, null, unsealed),
            "a matching unsealed pin must not be accepted silently");
        assertTrue(WalletCli.decideChainId(1, "1", unsealed).pin(),
            "naming the chain re-pins it deliberately");
        assertFalse(WalletCli.decideChainId(1, null, new Wallet.TofuPin(1, "http://n")).pin(),
            "a sealed matching pin is still left alone");
    }

    /**
     * WALLET-15 — a wallet recipient whose version byte is not a known signature scheme skipped
     * the checksum entirely, so a mistyped address in that version space was sent unchecked and
     * its funds were lost. The checksum must hold for every recipient unless --force is given.
     */
    @Test
    void recipientChecksumIsRequiredWhateverTheVersionByte(@TempDir Path dir) {
        byte unknown = (byte) IntStream.range(0, 256)
            .filter(v -> !SignatureScheme.isKnown((byte) v)).findFirst().getAsInt();
        byte[] raw = new byte[PublicAddress.SIZE];
        raw[0] = unknown;
        String badChecksum = PublicAddress.of(raw).toHexString();
        assertFalse(PublicAddress.of(raw).isValidChecksum(), "fixture must carry a wrong checksum");

        // The key file is absent: a refusal must come before the wallet is read at all.
        Path missing = dir.resolve("absent.key");
        String tokenId = "0".repeat(64);
        var refused = assertThrows(IllegalArgumentException.class, () -> WalletCli.dispatch(new String[] {
            "token-transfer", "http://127.0.0.1:1", missing.toString(), tokenId, badChecksum, "5"}));
        assertTrue(refused.getMessage().contains("checksum"), refused.getMessage());
        assertThrows(IOException.class, () -> WalletCli.dispatch(new String[] {
            "token-transfer", "http://127.0.0.1:1", missing.toString(), tokenId, badChecksum, "5", "--force"}),
            "--force sends anyway: the checksum passes and only the missing key file stops the command");
    }

    /**
     * WALLET-16 — the node's answer is printed to the operator's terminal. An escape byte or a
     * line break in a box body, or an escape sequence in a submit status, would reach the terminal
     * and could rewrite what the operator reads. Node-supplied text must carry no control
     * characters.
     */
    @Test
    void nodeTextIsPrintedWithoutControlCharacters(@TempDir Path dir) throws Throwable {
        String box = "0".repeat(64);
        HttpServer boxNode = serve(new AtomicReference<>(),
            Map.of("/box", "{\"id\":\"a\u001b[2Jb\nc\"}"));
        String printed;
        try {
            printed = stdoutOf(() -> assertEquals(0, WalletCli.dispatch(
                new String[] {"box-show", url(boxNode), box})));
        } finally {
            boxNode.stop(0);
        }
        assertFalse(printed.contains("\u001b"), "an escape byte reached the terminal");
        assertEquals(1, printed.strip().lines().count(), "a line break from the node forged an output line");

        String keyfile = newKey(dir);
        var replies = new HashMap<>(chainAndNonce(String.valueOf(NetworkParameters.testnet().chainId()), 0));
        replies.put("/add_transaction", "{\"status\":\"SUCCESS\\u001b[31m\"}");
        HttpServer sender = serve(new AtomicReference<>(), replies);
        try {
            String status = stdoutOf(() -> assertEquals(1, WalletCli.dispatch(new String[] {
                "send", url(sender), keyfile, Wallet.create().address().toHexString(), "1", "--network", "testnet"})));
            assertFalse(status.contains("\u001b"), "an escape sequence in the status reached the terminal");
        } finally {
            sender.stop(0);
        }
    }

    /**
     * WALLET-17 — keygen asks for the new passphrase once, so a typo seals a freshly generated key
     * behind a passphrase the operator never meant, and the funds are unrecoverable. The passphrase
     * must be typed twice, and a mismatch refuses before anything is written.
     */
    @Test
    void keygenRefusesAPassphraseTypedTwoDifferentWays() {
        assertThrows(IllegalArgumentException.class,
            () -> WalletCli.confirmedPassphrase("correct horse".toCharArray(), "correct hrose".toCharArray()));
        assertArrayEquals("same".toCharArray(),
            WalletCli.confirmedPassphrase("same".toCharArray(), "same".toCharArray()));
    }

    /**
     * WALLET-18 — the wallet read its own switches leniently: RHIZOME_WALLET_PLAINTEXT=yes or
     * RHIZOME_WALLET_DEBUG=on was silently read as off, so the operator got the opposite of the
     * posture asked for without a word. Switches are exactly true or false, and anything else is
     * an error that names the variable.
     */
    @Test
    void walletEnvironmentSwitchesAreStrictBooleans() {
        assertTrue(WalletCli.parseSwitch("RHIZOME_WALLET_DEBUG", "TRUE"));
        assertTrue(WalletCli.parseSwitch("RHIZOME_WALLET_DEBUG", " true "));
        assertFalse(WalletCli.parseSwitch("RHIZOME_WALLET_DEBUG", "False"));
        assertFalse(WalletCli.parseSwitch("RHIZOME_WALLET_DEBUG", null));
        assertFalse(WalletCli.parseSwitch("RHIZOME_WALLET_DEBUG", ""));
        for (String bad : new String[] {"1", "yes", "on", "tru"}) {
            var e = assertThrows(IllegalArgumentException.class,
                () -> WalletCli.parseSwitch("RHIZOME_WALLET_PLAINTEXT", bad), bad);
            assertTrue(e.getMessage().contains("RHIZOME_WALLET_PLAINTEXT"), e.getMessage());
        }
    }

    /**
     * WALLET-19 — a short RHIZOME_API_TOKEN is a shared secret a client can guess. The node refuses
     * a token under 16 characters, but the wallet presented any length, so a weak token passed
     * unremarked. The wallet applies the same minimum, judged after trimming, and never echoes the
     * value it refuses.
     */
    @Test
    void apiTokenFromTheEnvironmentHasTheNodesMinimumLength() {
        assertNull(WalletCli.envApiToken(null));
        assertNull(WalletCli.envApiToken("   "), "a blank token is no token");
        String short15 = "x".repeat(15);
        var e = assertThrows(IllegalArgumentException.class, () -> WalletCli.envApiToken(short15));
        assertTrue(e.getMessage().contains("RHIZOME_API_TOKEN"), e.getMessage());
        assertFalse(e.getMessage().contains(short15), "the message must never echo the secret");
        assertThrows(IllegalArgumentException.class, () -> WalletCli.envApiToken("  " + short15 + "  "),
            "the length is judged after trimming");
        assertEquals("y".repeat(16), WalletCli.envApiToken("y".repeat(16)));
    }

    // ---- helpers for the offline stub node ----

    private static String newKey(Path dir) throws Exception {
        String keyfile = dir.resolve("wallet.key").toString();
        assertEquals(0, WalletCli.dispatch(new String[] {"keygen", keyfile, "--plaintext"}));
        return keyfile;
    }

    /** Replies a node gives for a chainId and a next nonce, with an accepted submission. */
    private static Map<String, String> chainAndNonce(String chainId, long nextNonce) {
        return Map.of("/info", "{\"chainId\":" + chainId + "}",
            "/wallet", "{\"balance\":1000000000000,\"nextNonce\":" + nextNonce + "}",
            "/add_transaction", "{\"status\":\"SUCCESS\"}");
    }

    /** A stub node answering each path with its raw body; records the last Authorization header. */
    private static HttpServer serve(AtomicReference<String> authorization, Map<String, String> bodies)
            throws IOException {
        return serve(authorization::set, bodies);
    }

    /** As above, handing EVERY request's Authorization header (null when absent) to {@code authorizations}. */
    private static HttpServer serve(Consumer<String> authorizations, Map<String, String> bodies)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            authorizations.accept(ex.getRequestHeaders().getFirst("Authorization"));
            ex.getRequestBody().readAllBytes();
            byte[] body = bodies.getOrDefault(ex.getRequestURI().getPath(), "{}")
                .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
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
