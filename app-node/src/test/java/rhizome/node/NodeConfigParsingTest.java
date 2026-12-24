package rhizome.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Environment config parsing guards (audit: unvalidated config): numeric env vars must fail
 * fast with a clear message, and the miner vote must be bounded to the protocol's vote domain,
 * instead of dying with a raw NumberFormatException or minting INVALID_VOTE blocks. Boolean
 * switches, bearer tokens and the peer list fail the same way rather than reading as a weaker
 * posture than the operator asked for.
 */
class NodeConfigParsingTest {

    @Test
    void voteParsesInsideTheProtocolDomain() {
        assertEquals(0, NodeConfig.parseVote("0"));
        assertEquals(1, NodeConfig.parseVote(" 1 "));
        assertEquals(-2, NodeConfig.parseVote("-2"));
        assertEquals(2, NodeConfig.parseVote("2"));
    }

    @Test
    void voteRejectsJunkAndOutOfDomainValues() {
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseVote("yes"));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseVote("3"));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseVote("-3"));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseVote("99999999999"));
    }

    @Test
    void portParsesAndIsRangeChecked() {
        assertEquals(3000, NodeConfig.parsePort("3000"));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parsePort("abc"));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parsePort("0"));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parsePort("70000"));
    }

    @Test
    void blockIntervalParsesAndMustBePositive() {
        assertEquals(1000L, NodeConfig.parseBlockIntervalMs("1000"));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseBlockIntervalMs("fast"));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseBlockIntervalMs("0"));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseBlockIntervalMs("-100"));
    }

    @Test
    void networkNamesResolveAndATypoIsRefused() {
        // A typo used to fall through to MAINNET in silence: RHIZOME_NETWORK=testnett mined the
        // wrong chain and dialled mainnet peers (audit B-4). Absent/blank used to mean mainnet too;
        // there is no default network any more, so it is refused the same way.
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseNetwork(null));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseNetwork("  "));
        assertEquals(rhizome.core.blockchain.NetworkParameters.testnet().chainId(),
            NodeConfig.parseNetwork(" TestNet ").chainId());
        assertEquals(rhizome.core.blockchain.NetworkParameters.devnet().chainId(),
            NodeConfig.parseNetwork("devnet").chainId());
        assertEquals(rhizome.core.blockchain.NetworkParameters.staging().chainId(),
            NodeConfig.parseNetwork("staging").chainId());
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseNetwork("testnett"));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseNetwork("main"));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseNetwork("regtest"));
        // A near-miss typo on the newer profile must be refused the same way (audit B-4).
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseNetwork("stagingg"));
    }

    @Test
    void advertisedUrlMustBeAnHttpUrlWithAHost() {
        // A malformed RHIZOME_ADVERTISE was accepted verbatim and then silently degraded the
        // self-pairing refusal, PEX and the Host allowlist (audit I-6).
        assertEquals("https://node.example:3000", NodeConfig.parseAdvertisedUrl(" https://node.example:3000 "));
        assertEquals("http://10.0.0.5:3000", NodeConfig.parseAdvertisedUrl("http://10.0.0.5:3000"));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseAdvertisedUrl("node.example:3000"));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseAdvertisedUrl("ftp://node.example"));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseAdvertisedUrl("http://"));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parseAdvertisedUrl("http://[oops"));
    }

    @Test
    void stateRetentionMustCoverTheReorgDepth() {
        // retainDepth < maxReorgDepth: a reorg past the retained roots could not rebuild the
        // state tree — fail fast at the wiring site (audit: retainDepth below maxReorgDepth).
        RhizomeNode.checkStateRetention(64, 64);
        RhizomeNode.checkStateRetention(128, 64);
        assertThrows(IllegalStateException.class, () -> RhizomeNode.checkStateRetention(63, 64));
    }

    @Test
    void booleanParsesOnlyTrueAndFalseAndTheUnsetDefaultIsFalse() {
        assertTrue(NodeConfig.parseBoolean("RHIZOME_TRUST_XFF", "true"));
        assertTrue(NodeConfig.parseBoolean("RHIZOME_TRUST_XFF", " TRUE "));
        assertFalse(NodeConfig.parseBoolean("RHIZOME_TRUST_XFF", "False"));
        assertFalse(NodeConfig.parseBoolean("RHIZOME_TRUST_XFF", null));
        assertFalse(NodeConfig.parseBoolean("RHIZOME_TRUST_XFF", ""));
        var refused = assertThrows(IllegalArgumentException.class,
            () -> NodeConfig.parseBoolean("RHIZOME_TRUST_XFF", "yes"));
        assertTrue(refused.getMessage().contains("RHIZOME_TRUST_XFF"), refused.getMessage());
        assertTrue(refused.getMessage().contains("yes"), refused.getMessage());
    }

    @Test
    void tokenMustReachTheMinimumLengthAfterTrimming() {
        assertEquals(16, NodeConfig.MIN_TOKEN_LENGTH, "the minimum the README and node.env.example state");
        assertEquals("0123456789abcdef", NodeConfig.parseToken("RHIZOME_API_TOKEN", " 0123456789abcdef "));
        var refused = assertThrows(IllegalArgumentException.class,
            () -> NodeConfig.parseToken("RHIZOME_PEER_TOKEN", "0123456789abcde"));
        assertTrue(refused.getMessage().contains("RHIZOME_PEER_TOKEN"), refused.getMessage());
        assertFalse(refused.getMessage().contains("0123456789abcde"), "the secret is never echoed");
    }

    @Test
    void peersMustAllBeHttpUrlsWithAHost() {
        assertEquals(java.util.List.of("https://a.example:3000", "http://b:1"),
            NodeConfig.parsePeers(" https://a.example:3000 , ,http://b:1,"));
        var refused = assertThrows(IllegalArgumentException.class,
            () -> NodeConfig.parsePeers("https://a.example, host:3000"));
        assertTrue(refused.getMessage().contains("host:3000"), refused.getMessage());
    }

    @Test
    void theActivationHeightIsNotReachableFromConfiguration() {
        // 006-emission-fork-activation FR-001, §Security "configuration as an attack surface":
        // emissionCurveHeight is a consensus constant per network, never environment-configurable.
        // Sweep every RHIZOME_* variable NodeConfig.fromEnv reads and confirm none of them moves it.
        String minerAddress = "00" + "DD".repeat(24); // 25-byte PublicAddress literal, test-only

        java.util.Map<String, String> everyOtherVar = new java.util.HashMap<>();
        everyOtherVar.put("RHIZOME_DATA", "/tmp/rhizome-config-sweep");
        everyOtherVar.put("RHIZOME_PORT", "4000");
        everyOtherVar.put("RHIZOME_SNAPSHOT", "/tmp/does-not-need-to-exist-for-parsing.json");
        everyOtherVar.put("RHIZOME_MINER", minerAddress);
        everyOtherVar.put("RHIZOME_BLOCK_INTERVAL_MS", "2000");
        everyOtherVar.put("RHIZOME_PEERS", "https://peer-a.example,https://peer-b.example");
        everyOtherVar.put("RHIZOME_ADVERTISE", "https://self.example:4000");
        everyOtherVar.put("RHIZOME_BIND_ADDRESS", "0.0.0.0");
        everyOtherVar.put("RHIZOME_API_TOKEN", "sweep-api-token-0123456789");
        everyOtherVar.put("RHIZOME_PEER_TOKEN", "sweep-peer-token-0123456789");
        everyOtherVar.put("RHIZOME_PRUNE", "1000");
        everyOtherVar.put("RHIZOME_ALLOW_OPEN_API", "true");
        everyOtherVar.put("RHIZOME_ALLOW_PRIVATE_PEERS", "true");
        everyOtherVar.put("RHIZOME_SYNC", "snap");
        everyOtherVar.put("RHIZOME_PROTECT_READS", "true");
        everyOtherVar.put("RHIZOME_TRUST_XFF", "true");
        everyOtherVar.put("RHIZOME_VOTE", "1");
        everyOtherVar.put("RHIZOME_SNAPSHOT_EVERY", "500");
        everyOtherVar.put("RHIZOME_ALLOWED_HOSTS", "self.example");

        java.util.Map<String, rhizome.core.blockchain.NetworkParameters> networks = java.util.Map.of(
            "testnet", rhizome.core.blockchain.NetworkParameters.testnet(),
            "devnet", rhizome.core.blockchain.NetworkParameters.devnet(),
            "staging", rhizome.core.blockchain.NetworkParameters.staging());

        for (var entry : networks.entrySet()) {
            String networkName = entry.getKey();
            long expectedHeight = entry.getValue().emissionCurveHeight();

            java.util.Map<String, String> minimal = new java.util.HashMap<>();
            minimal.put("RHIZOME_NETWORK", networkName);
            long minimalHeight = NodeConfig.fromEnv(minimal::get).params().emissionCurveHeight();

            java.util.Map<String, String> everything = new java.util.HashMap<>(everyOtherVar);
            everything.put("RHIZOME_NETWORK", networkName);
            long fullHeight = NodeConfig.fromEnv(everything::get).params().emissionCurveHeight();

            assertEquals(expectedHeight, minimalHeight,
                "network=" + networkName + " must ship its own emissionCurveHeight unmodified");
            assertEquals(expectedHeight, fullHeight,
                "network=" + networkName + ": setting every other RHIZOME_* variable must not move "
                    + "emissionCurveHeight");
        }

        // Mainnet boots only with an operator allocation (its shipped one is provisional), so it is
        // swept here with RHIZOME_SNAPSHOT set, which every other variable above already is.
        java.util.Map<String, String> mainnet = new java.util.HashMap<>(everyOtherVar);
        mainnet.put("RHIZOME_NETWORK", "mainnet");
        assertEquals(rhizome.core.blockchain.NetworkParameters.cleanMainnet().emissionCurveHeight(),
            NodeConfig.fromEnv(mainnet::get).params().emissionCurveHeight(),
            "mainnet must ship its own emissionCurveHeight unmodified");
    }
}
