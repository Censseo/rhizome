package rhizome.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import rhizome.core.blockchain.NetworkParameters;
import rhizome.crypto.PowAlgorithm;

/**
 * The operator's own seeds go through the identity check that a self-announced peer gets at admission.
 * They used to skip it: a seed left on another release during an upgrade that changes the fork choice
 * was never named in the journal, and the two rules could split the network in silence (RB-07).
 */
class ConfiguredSeedIdentityCheckTest {

    @TempDir
    Path tempDir;

    private static final NetworkParameters FAST = NetworkParameters.testnet().toBuilder()
        .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).minDifficulty(3).maxDifficulty(16).build();

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    /** A seed that answers {@code /info} with {@code body} and nothing else. */
    private static HttpServer seedAnswering(String body) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/info", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static String urlOf(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /**
     * Four configured seeds: one where nothing listens, one that accepts the connection and never
     * answers, one on another ruleset and one on another chain. The probes run on a thread of their
     * own, one seed after the other, so the silent seed holds neither the start nor the seeds after it.
     * The node keeps all four and names the two that differ in a warning: the seed on another ruleset
     * with the words operators already look for, the seed on another chain as another network.
     */
    @Test
    void aConfiguredSeedOnAnotherRulesetOrChainIsNamedAtStartWithoutHoldingTheStart() throws Exception {
        String ours = FAST.rulesetVersion();
        String theirs = (ours.startsWith("F") ? "0" : "F") + ours.substring(1);
        HttpServer otherRuleset = seedAnswering("{\"rulesetVersion\":\"" + theirs + "\"}");
        HttpServer otherChain = seedAnswering("{\"chainId\":" + (FAST.chainId() + 1) + "}");
        List<Socket> held = new ArrayList<>();
        try (ServerSocket silent = new ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))) {
            Thread acceptor = new Thread(() -> {
                try {
                    while (true) {
                        held.add(silent.accept()); // accepted, never answered
                    }
                } catch (Exception closed) {
                    // the test is over
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();
            String dead = "http://127.0.0.1:" + freePort();
            String stalled = "http://127.0.0.1:" + silent.getLocalPort();
            List<String> seeds = List.of(dead, stalled, urlOf(otherRuleset), urlOf(otherChain));
            NodeConfig config = NodeConfig.defaults(FAST, tempDir.resolve("n").toString(), freePort())
                .withAllowPrivatePeers(true).withPeers(seeds);

            var console = new ByteArrayOutputStream();
            PrintStream original = System.out;
            System.setOut(new PrintStream(console, true, StandardCharsets.UTF_8)); // the console appender writes here
            String logged;
            try (RhizomeNode node = new RhizomeNode(config)) {
                node.start();

                long deadline = System.currentTimeMillis() + 60_000;
                while (System.currentTimeMillis() < deadline) {
                    String now = console.toString(StandardCharsets.UTF_8);
                    if (now.contains("configured seed " + urlOf(otherRuleset))
                        && now.contains("configured seed " + urlOf(otherChain))) {
                        break;
                    }
                    Thread.sleep(50);
                }
                assertTrue(node.knownPeers().containsAll(seeds), "every seed is kept: " + node.knownPeers());
            } finally {
                System.setOut(original);
            }
            logged = console.toString(StandardCharsets.UTF_8);

            List<String> ruleset = logged.lines()
                .filter(line -> line.contains("configured seed " + urlOf(otherRuleset))).toList();
            assertEquals(1, ruleset.size(), logged);
            assertTrue(ruleset.get(0).contains(" WARN "), ruleset.get(0));
            // The pattern names the thread: the probes run on their own, not on the thread that starts the node.
            assertTrue(ruleset.get(0).contains("[rhizome-seed-check]"), ruleset.get(0));
            assertTrue(ruleset.get(0).contains("runs a different consensus ruleset (" + theirs + " vs ours " + ours + ")"),
                ruleset.get(0));

            List<String> chain = logged.lines()
                .filter(line -> line.contains("configured seed " + urlOf(otherChain))).toList();
            assertEquals(1, chain.size(), logged);
            assertTrue(chain.get(0).contains(" WARN "), chain.get(0));
            assertTrue(chain.get(0).contains("another network"), chain.get(0));

            assertTrue(logged.lines().noneMatch(line -> line.contains("configured seed " + dead)
                    || line.contains("configured seed " + stalled)),
                "a seed that does not answer is unknown, not a mismatch: " + logged);
        } finally {
            otherRuleset.stop(0);
            otherChain.stop(0);
            for (Socket socket : held) {
                socket.close();
            }
        }
    }
}
