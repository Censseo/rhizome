package rhizome.release;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The release gate's end-to-end proof: one complete user journey against the PACKAGED artifacts.
 *
 * <p>Every other network-level test in this module assembles {@code RhizomeNode} from the test
 * classpath. That proves the code; it does not prove the thing a release ships. This test is a
 * black box over the launchers themselves — the node's {@code installDist} script or, with
 * {@code -PreleaseNodeBinary}, the GraalVM binary, and the wallet CLI's script — configured only
 * through environment variables and command lines, observed only through HTTP, the wallet's
 * output and the node's log. A missing resource in the jar, a reachability-metadata gap in the
 * native image, a launcher that no longer starts or a wallet that no longer agrees with the node
 * about the wire format all fail here and nowhere earlier.
 *
 * <p>It is one test on purpose: each step is the precondition of the next, exactly as it is for
 * the operator and the user it stands in for. Run it with {@code ./gradlew :app-node:releaseSmoke};
 * the plain {@code test} task excludes it because it needs the installed distributions.
 */
class ReleaseSmokeTest {

    /** Generous on purpose: real mining and JVM start-ups on a shared CI or development box. */
    private static final Duration PATIENCE = Duration.ofSeconds(180);

    /** Devnet's decimal scale: 1 RHZ is 10 000 base units. */
    private static final long RHZ = 10_000;

    /**
     * Gas limit for the deploy and the calls: the wallet's default (10M at price 1) reserves
     * 1 000 RHZ, far more than a miner a few blocks old holds.
     */
    private static final String GAS = "500000";

    /** The counter contract's output after two committed calls, as a dry run reports the third. */
    private static final String THIRD_COUNT = "0300000000000000";

    private static final String NODE_LAUNCHER = required("release.node");
    private static final String WALLET_LAUNCHER = required("release.wallet");
    private static final String COUNTER_WASM = required("release.counterWasm");
    private static final String VERSION = required("release.version");

    /** A log line at DEBUG under the logback.xml pattern: time, bracketed thread, level. */
    private static final Pattern DEBUG_LINE = Pattern.compile("^\\d{2}:\\d{2}:\\d{2}\\.\\d{3} \\[[^\\]]*\\] DEBUG ");

    @TempDir
    Path tmp;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final Map<String, Process> running = new LinkedHashMap<>();

    /** A declared node: its identity outlives the process, so it can be stopped and restarted. */
    private record Node(String name, int port, Map<String, String> env) {
        String url() {
            return "http://127.0.0.1:" + port;
        }
    }

    @AfterEach
    void stopEveryNode() throws InterruptedException {
        for (Process process : running.values()) {
            process.destroy();
        }
        for (Process process : running.values()) {
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        }
    }

    @Test
    void thePackagedNodeAndWalletCarryACompleteUserJourney() throws Exception {
        String miner = keygen("miner");
        String bob = keygen("bob");

        // Two nodes; only `a` mines, `b` follows it.
        Node a = start(new Node("a", freePort(),
            Map.of("RHIZOME_MINER", miner, "RHIZOME_BLOCK_INTERVAL_MS", "1000")));
        Node b = start(new Node("b", freePort(), Map.of("RHIZOME_PEERS", a.url())));

        // The artifact under test is the build being released, on the network it was asked for.
        assertTrue(log(a).contains("build=" + VERSION + "+"),
            "node did not announce build " + VERSION + " at boot:\n" + tail(a));
        JSONObject infoA = json(a, "/info");
        JSONObject infoB = json(b, "/info");
        assertEquals("rhizome-devnet", infoA.getString("network"));
        assertEquals(infoA.getString("genesisHash"), infoB.getString("genesisHash"));
        assertEquals(infoA.getString("rulesetVersion"), infoB.getString("rulesetVersion"));

        // Mining pays the miner, and the follower converges on the miner's chain.
        await("the miner is paid", () -> account(a, miner).getLong("balance") >= 100 * RHZ);
        awaitSameTip(a, b);

        // A payment handed to the NON-mining node reaches the miner, is mined, and syncs back.
        String sent = wallet("send", b.url(), key("miner"), bob, "5", "--network", "devnet");
        assertTrue(sent.contains("status: SUCCESS"), sent);
        await("the payment confirms on both nodes", () -> account(a, bob).getLong("balance") == 5 * RHZ
            && account(b, bob).getLong("balance") == 5 * RHZ);

        // A contract is deployed and called twice; a token is minted; a box is created.
        String contract = field(wallet("deploy", a.url(), key("miner"), COUNTER_WASM, GAS), "contract");
        awaitNonce(a, miner, 2);
        wallet("call", a.url(), key("miner"), contract, "", GAS);
        awaitNonce(a, miner, 3);
        wallet("call", a.url(), key("miner"), contract, "", GAS);
        awaitNonce(a, miner, 4);
        String token = field(wallet("token-mint", a.url(), key("miner"), "SMK", "Smoke", "1000", "2"), "token");
        awaitNonce(a, miner, 5);
        String box = field(wallet("box-create", a.url(), key("miner"), "1", "--reg", "str:hello"), "box");

        // All of it executed identically on the node that only followed.
        awaitNonce(b, miner, 6);
        assertEquals(THIRD_COUNT, counterDryRun(b, contract));
        assertTrue(wallet("token-balance", b.url(), token, miner).contains("1000"));
        assertTrue(wallet("box-show", b.url(), box).contains("hello"));

        // The operator surfaces a release ships inside the artifact are actually in it.
        assertEquals(200, status(a, "/"), "dashboard");
        assertEquals(200, status(a, "/metrics"), "metrics");
        assertTrue(json(a, "/stats").isNull("degraded"), "node reports itself degraded");

        // A malformed request is refused with the generic 400; its detail is logged at DEBUG only.
        assertEquals(400, status(a, "/wallet?address=zz"), "malformed address");

        // A clean shutdown loses nothing, and the restarted node resumes mining.
        long heightBeforeStop = height(a);
        stop(a);
        start(a);
        assertTrue(height(a) >= heightBeforeStop,
            "restart lost blocks: " + height(a) + " < " + heightBeforeStop);
        assertEquals(5 * RHZ, account(a, bob).getLong("balance"));
        assertEquals(THIRD_COUNT, counterDryRun(a, contract));
        await("mining resumes after the restart", () -> height(a) > heightBeforeStop);

        // A node with an empty data directory replays the whole chain to the same state.
        Node c = start(new Node("c", freePort(), Map.of("RHIZOME_PEERS", a.url())));
        awaitSameTip(a, c);
        assertEquals(5 * RHZ, account(c, bob).getLong("balance"));
        assertEquals(THIRD_COUNT, counterDryRun(c, contract));

        // The packaged node logs at INFO: a DEBUG line in the operator's log is a release defect.
        for (Node node : List.of(a, b, c)) {
            assertNoDebugLines(node);
        }
    }

    // ---- the node, as a process ----------------------------------------------------------------

    private Node start(Node node) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(NODE_LAUNCHER);
        Map<String, String> env = isolated(builder.environment());
        env.put("RHIZOME_NETWORK", "devnet");
        env.put("RHIZOME_PORT", String.valueOf(node.port()));
        env.put("RHIZOME_DATA", tmp.resolve("data-" + node.name()).toString());
        env.put("RHIZOME_ALLOW_PRIVATE_PEERS", "true");
        env.put("APP_NODE_OPTS", "-Xmx384m");
        env.putAll(node.env());
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile(node).toFile()));
        Process process = builder.start();
        running.put(node.name(), process);
        await(node.name() + " answers /info", () -> {
            if (!process.isAlive()) {
                fail("node " + node.name() + " exited with " + process.exitValue() + ":\n" + tail(node));
            }
            return status(node, "/info") == 200;
        });
        return node;
    }

    /** SIGTERM, and the shutdown must complete: a release whose node cannot stop cleanly is not one. */
    private void stop(Node node) throws InterruptedException {
        Process process = running.remove(node.name());
        process.destroy();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("node " + node.name() + " did not shut down on SIGTERM:\n" + tail(node));
        }
    }

    /** The child sees this JDK and none of the caller's RHIZOME_* configuration. */
    private static Map<String, String> isolated(Map<String, String> env) {
        env.keySet().removeIf(name -> name.startsWith("RHIZOME_"));
        env.put("JAVA_HOME", System.getProperty("java.home"));
        return env;
    }

    private Path logFile(Node node) {
        return tmp.resolve(node.name() + ".log");
    }

    private String log(Node node) throws IOException {
        return Files.readString(logFile(node), StandardCharsets.UTF_8);
    }

    private void assertNoDebugLines(Node node) throws IOException {
        String log = log(node);
        // A positive control: a silent or broken logback.xml would pass the absence check vacuously.
        assertTrue(log.contains("API allowed Host authorities"),
            node.name() + " logged no INFO startup line, so its logging is not live:\n" + tail(node));
        String debug = log.lines().filter(line -> DEBUG_LINE.matcher(line).find()).findFirst().orElse(null);
        assertNull(debug, node.name() + " logged at DEBUG:\n" + debug);
    }

    private String tail(Node node) {
        try {
            List<String> lines = Files.readAllLines(logFile(node), StandardCharsets.UTF_8);
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 40), lines.size()));
        } catch (IOException e) {
            return "(no log: " + e + ")";
        }
    }

    // ---- the wallet, as a command line ---------------------------------------------------------

    private String wallet(String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(WALLET_LAUNCHER);
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command);
        isolated(builder.environment());
        builder.redirectErrorStream(true);
        Path out = Files.createTempFile(tmp, "wallet", ".out");
        builder.redirectOutput(out.toFile());
        Process process = builder.start();
        process.getOutputStream().close();
        if (!process.waitFor(PATIENCE.toSeconds(), TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("wallet " + List.of(args) + " hung");
        }
        String output = Files.readString(out, StandardCharsets.UTF_8);
        assertEquals(0, process.exitValue(), "wallet " + List.of(args) + " failed:\n" + output);
        return output;
    }

    private String key(String name) {
        return tmp.resolve(name + ".key").toString();
    }

    private String keygen(String name) throws Exception {
        return field(wallet("keygen", key(name), "--plaintext"), "Address");
    }

    /** The value of a {@code name: value} line of wallet output. */
    private static String field(String output, String name) {
        Matcher matcher = Pattern.compile("^" + name + ": (\\S+)", Pattern.MULTILINE).matcher(output);
        assertTrue(matcher.find(), "no '" + name + ":' line in wallet output:\n" + output);
        return matcher.group(1);
    }

    private String counterDryRun(Node node, String contract) throws Exception {
        String output = wallet("call-readonly", node.url(), contract, "");
        return new JSONObject(output.substring(output.indexOf('{'))).getString("output");
    }

    // ---- the node, over HTTP -------------------------------------------------------------------

    private HttpResponse<String> get(Node node, String path) throws IOException, InterruptedException {
        // 30 s, not 10: a node whose disk stalls answers late, and that is not what this journey tests.
        return http.send(HttpRequest.newBuilder(URI.create(node.url() + path))
            .timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The status of a GET, or -1 while nothing listens there yet. */
    private int status(Node node, String path) throws InterruptedException {
        try {
            return get(node, path).statusCode();
        } catch (IOException e) {
            return -1;
        }
    }

    private JSONObject json(Node node, String path) throws IOException, InterruptedException {
        HttpResponse<String> response = get(node, path);
        assertEquals(200, response.statusCode(), node.name() + " " + path + ": " + response.body());
        return new JSONObject(response.body());
    }

    private JSONObject account(Node node, String address) throws IOException, InterruptedException {
        return json(node, "/wallet?address=" + address);
    }

    private long height(Node node) throws IOException, InterruptedException {
        return json(node, "/info").getLong("height");
    }

    private void awaitNonce(Node node, String address, long nonce) throws Exception {
        await(address + " reaches nonce " + nonce + " on " + node.name(),
            () -> account(node, address).getLong("nextNonce") >= nonce);
    }

    /** Both nodes report one tip and one state root in the same observation. */
    private void awaitSameTip(Node x, Node y) throws Exception {
        await(x.name() + " and " + y.name() + " converge", () -> {
            JSONObject sx = json(x, "/stats");
            JSONObject sy = json(y, "/stats");
            return sx.getLong("height") > 1
                && sx.getString("tipHash").equals(sy.getString("tipHash"))
                && sx.getString("stateRoot").equals(sy.getString("stateRoot"));
        });
    }

    private void await(String what, Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + PATIENCE.toNanos();
        while (!condition.call()) {
            if (System.nanoTime() > deadline) {
                StringBuilder logs = new StringBuilder();
                for (String name : running.keySet()) {
                    logs.append("\n--- ").append(name).append(" ---\n")
                        .append(tail(new Node(name, 0, Map.of())));
                }
                fail("timed out waiting until " + what + logs);
            }
            Thread.sleep(250);
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String required(String property) {
        String value = System.getProperty(property);
        if (value == null) {
            throw new IllegalStateException("-D" + property + " is not set: run this test through "
                + "./gradlew :app-node:releaseSmoke, which provides the packaged launchers");
        }
        return value;
    }
}
