package rhizome.node;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

import rhizome.core.block.BlockImpl;
import rhizome.core.blockchain.ChainEngine;
import rhizome.core.blockchain.CurveActiveNetwork;
import rhizome.core.blockchain.HonestBlockMiner;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.mempool.ExecutionStatus;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.crypto.PowAlgorithm;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Assembling a node without starting one.
 *
 * <p>Everything asserted here used to require a listening socket, because the whole graph was
 * built inside {@code start()}: the exposure refusal (audit H-2), the Host-allowlist discovery
 * (audit F9) and the store lifecycle could only be reached by a test willing to take a port, and
 * two postures could not be compared in one JVM at all — which is why none of them were covered.
 * Splitting {@code assemble()} out is what turns them into plain calls; the third test below is
 * the one that says so out loud, by assembling twice on the same port.
 */
class NodeAssemblyTest {

    @TempDir
    Path tempDir;

    /** Cheap PoW: nothing here mines, but genesis still has to be accepted. */
    private static final NetworkParameters FAST = NetworkParameters.testnet().toBuilder()
        .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).minDifficulty(3).maxDifficulty(16).build();

    private NodeConfig config(String dir) {
        return NodeConfig.defaults(FAST, tempDir.resolve(dir).toString(), 3000)
            .withAdvertisedUrl("http://localhost:3000");
    }

    /** The loopback bind {@link #config} gives, advertised under a public name: a proxy is presumed. */
    private NodeConfig proxied(String dir) {
        return config(dir).toBuilder().advertisedUrl(java.util.Optional.of("https://node.example.org")).build();
    }

    @Test
    void anOpenBindWithoutATokenIsRefusedBeforeAnythingIsOpened() throws IOException {
        // The secure-by-default gate: binding a non-loopback address with no API token leaves the
        // state-changing routes open to the network. It must refuse, and it must refuse BEFORE
        // opening a store — otherwise the refusal leaves a locked data directory behind.
        NodeConfig exposed = config("exposed").toBuilder().bindAddress("0.0.0.0").build();
        assertThrows(IllegalStateException.class, () -> RhizomeNode.assemble(exposed));
        assertFalse(Files.exists(tempDir.resolve("exposed")),
            "the refusal must precede the stores, or it leaves a RocksDB LOCK behind");

        // Either explicit opt-out makes the same posture legal: a token, or the relay override.
        try (NodeComponents withToken = RhizomeNode.assemble(
                exposed.toBuilder().apiToken(java.util.Optional.of("s3cret")).build())) {
            assertNotNull(withToken.engine());
        }
        try (NodeComponents relay = RhizomeNode.assemble(
                config("relay").toBuilder().bindAddress("0.0.0.0").allowOpenApi(true).build())) {
            assertNotNull(relay.engine());
        }
    }

    /**
     * API-16 — Front a token-less loopback node with a reverse proxy: every client collapses onto
     * 127.0.0.1 (one shared identity) and the operator routes are open through the proxy.
     */
    @Test
    void aLoopbackNodeAdvertisedPubliclyWithNoTokenNeedsTrustXffAndAnExplicitOptIn() throws IOException {
        NodeConfig proxied = proxied("proxied");
        assertThrows(IllegalStateException.class, () -> RhizomeNode.assemble(proxied));
        assertThrows(IllegalStateException.class, () -> RhizomeNode.assemble(config("proxied2").toBuilder()
            .extraAllowedHosts(java.util.List.of("node.example.org:443")).build()));
        assertFalse(Files.exists(tempDir.resolve("proxied")), "refusal precedes the stores");

        try (NodeComponents c = RhizomeNode.assemble(proxied.toBuilder().trustXff(true).allowOpenApi(true).build())) {
            assertNotNull(c.engine());
        }
        // Loopback names alone are not a proxy.
        try (NodeComponents c = RhizomeNode.assemble(config("lo").toBuilder()
                .advertisedUrl(java.util.Optional.of("http://127.0.0.1:3000"))
                .extraAllowedHosts(java.util.List.of("localhost:3000")).build())) {
            assertNotNull(c.engine());
        }
    }

    /**
     * L28 — The open proxied posture is covered by the startup "unauthenticated" warning. A token-less
     * loopback node advertised under a public name, with ALLOW_OPEN_API and TRUST_XFF, serves the
     * operator routes to every caller of the proxy; the warning must cover it, not only a non-loopback
     * bind. The emitted text is not captured (the repo has no log-capture pattern): this test pins the
     * shared predicate that both warning sites in RhizomeNode consult; the proxy wording itself, in
     * assemble(), is not asserted.
     */
    @Test
    void operatorRoutesOpenCoversTheOpenProxiedPosture() {
        NodeConfig openProxied = proxied("open-proxied").toBuilder().trustXff(true).allowOpenApi(true).build();
        assertTrue(RhizomeNode.operatorRoutesOpen(openProxied));
        assertTrue(RhizomeNode.operatorRoutesOpen(
            config("open-bind").toBuilder().bindAddress("0.0.0.0").allowOpenApi(true).build()));
        assertFalse(RhizomeNode.operatorRoutesOpen(
            openProxied.toBuilder().apiToken(java.util.Optional.of("s3cret")).build()));
        assertFalse(RhizomeNode.operatorRoutesOpen(config("closed")));
    }

    /**
     * API-19 — Put a reverse proxy in front of a loopback node that has an API token but no
     * {@code RHIZOME_TRUST_XFF}: the token closes the operator routes and does nothing for the
     * client identity, so the whole Internet is one rate-limit bucket and one strike table.
     */
    @Test
    void aTokenDoesNotStandInForTrustXffBehindAProxy() {
        NodeConfig tokened = proxied("tokened").toBuilder().apiToken(java.util.Optional.of("s3cret")).build();
        IllegalStateException refused = assertThrows(IllegalStateException.class,
            () -> RhizomeNode.assemble(tokened));
        assertTrue(refused.getMessage().contains("RHIZOME_TRUST_XFF"), refused.getMessage());
        assertTrue(refused.getMessage().contains("one identity"), "names the shared-identity exposure");
        assertFalse(refused.getMessage().contains("RHIZOME_ALLOW_OPEN_API")
            || refused.getMessage().contains("RHIZOME_API_TOKEN"),
            "the token is present and the open-routes exposure is not the one that applies: " + refused.getMessage());
        // Accepting open routes is not accepting a shared identity: the opt-out does not waive it.
        assertThrows(IllegalStateException.class,
            () -> RhizomeNode.assemble(tokened.toBuilder().allowOpenApi(true).build()));
        assertFalse(Files.exists(tempDir.resolve("tokened")), "refusal precedes the stores");
    }

    /**
     * API-19 — Set {@code RHIZOME_TRUST_XFF} behind a reverse proxy but no API token: the identity
     * is now the real client's, and {@code /add_peer}, {@code /scan/register} and
     * {@code /call_readonly} are still open to the world through the proxy.
     */
    @Test
    void trustXffDoesNotStandInForATokenBehindAProxyUnlessTheOpenApiIsAccepted() {
        NodeConfig forwarded = proxied("forwarded").toBuilder().trustXff(true).build();
        IllegalStateException refused = assertThrows(IllegalStateException.class,
            () -> RhizomeNode.assemble(forwarded));
        assertTrue(refused.getMessage().contains("RHIZOME_API_TOKEN")
            && refused.getMessage().contains("RHIZOME_ALLOW_OPEN_API"), refused.getMessage());
        assertTrue(refused.getMessage().contains("operator routes"), "names the open-routes exposure");
        assertFalse(refused.getMessage().contains("RHIZOME_TRUST_XFF") || refused.getMessage().contains("one identity"),
            "TRUST_XFF is set and the shared-identity exposure is not the one that applies: " + refused.getMessage());
        assertFalse(Files.exists(tempDir.resolve("forwarded")), "refusal precedes the stores");
    }

    /**
     * API-19 — The whole posture matrix of a loopback node named under a public host: it starts
     * exactly when {@code RHIZOME_TRUST_XFF} is set AND the operator routes are either gated by a
     * token or explicitly left open, and each refusal names the exposure(s) that apply.
     */
    @Test
    void aProxiedLoopbackNodeStartsOnlyWithTrustXffAndATokenOrTheOpenApiOptIn() throws IOException {
        for (int mask = 0; mask < 8; mask++) {
            boolean token = (mask & 1) != 0;
            boolean xff = (mask & 2) != 0;
            boolean open = (mask & 4) != 0;
            NodeConfig node = proxied("matrix-" + mask).toBuilder().trustXff(xff).allowOpenApi(open)
                .apiToken(token ? java.util.Optional.of("s3cret") : java.util.Optional.empty()).build();
            String posture = "token=" + token + " trustXff=" + xff + " allowOpenApi=" + open;
            if (xff && (token || open)) {
                try (NodeComponents c = RhizomeNode.assemble(node)) {
                    assertNotNull(c.engine(), posture);
                }
            } else {
                IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> RhizomeNode.assemble(node), posture);
                assertEquals(!xff, refused.getMessage().contains("one identity"), posture);
                assertEquals(!token && !open, refused.getMessage().contains("operator routes"), posture);
            }
        }
    }

    @Test
    void theHostAllowlistIsComputedAtAssemblyAndCarriesTheAdvertisedName() throws IOException {
        try (NodeComponents c = RhizomeNode.assemble(
                config("hosts").toBuilder().advertisedUrl(java.util.Optional.of("http://node.example:3000"))
                    .extraAllowedHosts(java.util.List.of("proxy.example")).trustXff(true).allowOpenApi(true).build())) {
            assertTrue(c.allowedHosts().contains("node.example:3000"), "the advertised authority");
            assertTrue(c.allowedHosts().contains("localhost:3000"), "the loopback names");
            assertTrue(c.allowedHosts().contains("proxy.example"), "the operator's extra authority");
        }
        // "off" is a distinct posture, not an empty list of names.
        try (NodeComponents off = RhizomeNode.assemble(
                config("hosts-off").toBuilder().hostAllowlistEnabled(false).build())) {
            assertEquals(java.util.Set.of(), off.allowedHosts());
        }
    }

    @Test
    void assemblyBindsNoPortAndReleasesItsStores() throws IOException {
        // Two graphs on the SAME api port, alive at the same time: the port is a start() concern,
        // and nothing here reaches the network. Before the split this test could not be written.
        try (NodeComponents first = RhizomeNode.assemble(config("a"));
             NodeComponents second = RhizomeNode.assemble(config("b"))) {
            assertEquals(1, first.engine().height(), "the genesis block");
            assertEquals(1, second.engine().height(), "the genesis block");
        }
        // And closing really does release the RocksDB locks: re-assembling the same data
        // directory is the only proof that works, since the lock is held by the process.
        try (NodeComponents reopened = RhizomeNode.assemble(config("a"))) {
            assertEquals(1, reopened.engine().height(), "the genesis block");
        }
    }

    @Test
    void aFailedAssemblyReleasesTheStoresItHadAlreadyOpened() throws IOException {
        // The stores open one at a time, so a failure on the third leaves two holding their
        // RocksDB LOCK for the life of the process — and the next attempt then fails for a
        // reason that has nothing to do with the actual cause. Forced here by planting a regular
        // file where the contract store's directory belongs.
        Path dir = tempDir.resolve("partial");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("contracts"), "not a directory");

        NodeConfig config = config("partial");
        assertThrows(Exception.class, () -> RhizomeNode.assemble(config),
            "a store that cannot open must fail the assembly");

        // The proof: the main store, opened before the failure, was released. Without the unwind
        // this second attempt fails on the LOCK instead of on the planted file.
        Files.delete(dir.resolve("contracts"));
        assertDoesNotThrow(() -> {
            try (NodeComponents c = RhizomeNode.assemble(config)) {
                assertEquals(1, c.engine().height(), "the genesis block");
            }
        });
    }

    /** Mines and applies an honest next block, correct under either dispatch arity. */
    private static void mineOnto(NetworkParameters params, ChainEngine engine, AtomicLong clock,
            PublicAddress miner) {
        long height = engine.height() + 1;
        long parentSupply = engine.headerAt(engine.height()).supply();
        long ts = clock.addAndGet(params.desiredBlockTimeSec() * 1000L);
        Transaction coinbase = Transaction.of(miner,
            new TransactionAmount(params.miningReward(height, parentSupply)));
        BlockImpl b = HonestBlockMiner.mineNext(params, engine, ts, coinbase);
        assertEquals(ExecutionStatus.SUCCESS, engine.addBlock(b));
    }

    @Test
    void anEmissionScheduleInconsistentDataDirectoryRefusesToBootWithAReadableMessage() throws IOException {
        // 006-emission-fork-activation US4/FR-014: a data directory minted under one emission
        // schedule, reopened under a DIFFERENT one, must refuse assembly (before a port is ever
        // bound -- assemble() itself never listens, see this class's javadoc) with a message
        // naming the network and activation height, no data-directory path, no stack trace text.
        NetworkParameters neverActivating = CurveActiveNetwork.curveActiveTestnet().toBuilder()
            .powAlgorithm(PowAlgorithm.SHA256).genesisDifficulty(3).minDifficulty(3).maxDifficulty(16)
            .emissionCurveHeight(0L).build();
        NodeConfig neverConfig = NodeConfig.defaults(neverActivating,
                tempDir.resolve("schedule").toString(), 3000)
            .withAdvertisedUrl("http://localhost:3000");

        try (NodeComponents c = RhizomeNode.assemble(neverConfig)) {
            mineOnto(neverActivating, c.engine(), new AtomicLong(1_000_000L), PublicAddress.random());
        }

        NetworkParameters activated = neverActivating.toBuilder().emissionCurveHeight(1L).build();
        NodeConfig activatedConfig = NodeConfig.defaults(activated,
                tempDir.resolve("schedule").toString(), 3000)
            .withAdvertisedUrl("http://localhost:3000");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> RhizomeNode.assemble(activatedConfig));
        String message = ex.getMessage();
        assertTrue(message.contains(activated.networkName()), "message must name the network: " + message);
        assertTrue(message.contains(Long.toString(activated.emissionCurveHeight())),
            "message must name the activation height: " + message);
        assertFalse(message.contains(tempDir.toString()),
            "message must not contain the data-directory path: " + message);
    }
}
