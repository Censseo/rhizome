package rhizome.node;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every environment variable the node reads, its default, and how it rejects nonsense.
 *
 * <p>Ten of these settings were previously pulled straight from {@code System.getenv} deep inside
 * {@code start()}, {@code startHttp()}, {@code startProducerIfConfigured()} and
 * {@code startNetworkLoops()}. They never reached {@code NodeConfig}, so no test could start a node
 * with a prune depth, snap-sync, protectReads, trustXff, a vote or a peer token — setting them
 * required mutating the process environment, which JUnit does not do portably, so nothing did.
 * {@code NodeConfigParsingTest} covered five static parsers and never built a config at all;
 * {@code keepBlocks} and {@code snapshotEveryBlocks} had no coverage whatsoever.
 *
 * <p>Parsing against an accessor rather than the process environment turns all of it into a table.
 */
class NodeConfigFromEnvTest {

    /** An environment that is exactly the given map — anything else reads as unset. */
    private static UnaryOperator<String> env(String... pairs) {
        Map<String, String> values = new java.util.HashMap<>();
        values.put("RHIZOME_NETWORK", "testnet");
        for (int i = 0; i < pairs.length; i += 2) {
            values.put(pairs[i], pairs[i + 1]);
        }
        return values::get;
    }

    @Test
    void anEmptyEnvironmentYieldsTheDocumentedDefaults() {
        NodeConfig c = NodeConfig.fromEnv(env());

        assertEquals("./data", c.dataDir());
        assertEquals(3000, c.apiPort());
        assertEquals("127.0.0.1", c.bindAddress(), "secure by default: loopback (audit H-2)");
        assertEquals(0, c.keepBlocks(), "0 = archive");
        assertEquals(0, c.vote(), "absent = abstain");
        assertEquals(NodeConfig.DEFAULT_SNAPSHOT_EVERY, c.snapshotEveryBlocks());
        assertTrue(c.hostAllowlistEnabled(), "the rebinding allowlist is the default control");
        assertTrue(c.extraAllowedHosts().isEmpty());
        assertFalse(c.allowOpenApi());
        assertFalse(c.allowPrivatePeers());
        assertFalse(c.snapSync());
        assertFalse(c.protectReads());
        assertFalse(c.trustXff());
        assertTrue(c.apiToken().isEmpty());
        assertTrue(c.peerToken().isEmpty());
    }

    /** Every boolean switch the node reads, with the way to observe it on the parsed config. */
    private static final Map<String, Function<NodeConfig, Boolean>> BOOLEAN_SWITCHES = Map.of(
        "RHIZOME_ALLOW_OPEN_API", NodeConfig::allowOpenApi,
        "RHIZOME_ALLOW_PRIVATE_PEERS", NodeConfig::allowPrivatePeers,
        "RHIZOME_SNAP_ALLOW_HTTP", NodeConfig::snapAllowHttp,
        "RHIZOME_PROTECT_READS", NodeConfig::protectReads,
        "RHIZOME_TRUST_XFF", NodeConfig::trustXff);

    @Test
    void everyBooleanSwitchReadsTrueAndFalseCaseInsensitivelyAndUnsetIsFalse() {
        BOOLEAN_SWITCHES.forEach((variable, read) -> {
            for (String on : new String[] {"true", "TRUE", " True "}) {
                assertTrue(read.apply(NodeConfig.fromEnv(env(variable, on))),
                    variable + "='" + on + "' enables it");
            }
            for (String off : new String[] {"false", "FALSE", " False "}) {
                assertFalse(read.apply(NodeConfig.fromEnv(env(variable, off))),
                    variable + "='" + off + "' disables it");
            }
            for (String unset : new String[] {"", " "}) {
                assertFalse(read.apply(NodeConfig.fromEnv(env(variable, unset))),
                    variable + "='" + unset + "' is unset, so the default");
            }
        });
    }

    @Test
    void aBooleanSwitchOtherThanTrueOrFalseIsAStartupErrorNamingTheVariable() {
        // "1", "yes" and "on" used to read false without a word, so RHIZOME_TRUST_XFF=yes behind a
        // proxy left every client sharing one rate-limit identity (H5) and RHIZOME_PROTECT_READS=1
        // left the reads open. A switch the operator meant to flip must either flip or refuse.
        BOOLEAN_SWITCHES.keySet().forEach(variable -> {
            for (String bad : new String[] {"1", "0", "yes", "no", "on", "off", "t", "truee", "enabled"}) {
                var refused = assertThrows(IllegalArgumentException.class,
                    () -> NodeConfig.fromEnv(env(variable, bad)), variable + "=" + bad);
                assertTrue(refused.getMessage().contains(variable), refused.getMessage());
                assertTrue(refused.getMessage().contains(bad),
                    "the message quotes the offending value: " + refused.getMessage());
            }
        });
    }

    @Test
    void anApiOrPeerTokenShorterThanSixteenCharactersIsAStartupError() {
        for (String variable : new String[] {"RHIZOME_API_TOKEN", "RHIZOME_PEER_TOKEN"}) {
            String shortToken = "k".repeat(15);
            var refused = assertThrows(IllegalArgumentException.class,
                () -> NodeConfig.fromEnv(env(variable, shortToken)), variable);
            assertTrue(refused.getMessage().contains(variable), refused.getMessage());
            assertTrue(refused.getMessage().contains("16"), "states the minimum: " + refused.getMessage());
            assertFalse(refused.getMessage().contains(shortToken), "a secret is never echoed");
            // Measured after trimming: padding cannot buy length the secret does not have.
            assertThrows(IllegalArgumentException.class,
                () -> NodeConfig.fromEnv(env(variable, "  " + shortToken + "  ")), variable);
        }
        String ok = "k".repeat(16);
        assertEquals(ok, NodeConfig.fromEnv(env("RHIZOME_API_TOKEN", ok)).apiToken().orElseThrow());
        assertEquals(ok, NodeConfig.fromEnv(env("RHIZOME_PEER_TOKEN", " " + ok + " ")).peerToken().orElseThrow());
    }

    @Test
    void anUnsetOrBlankTokenIsStillNoToken() {
        NodeConfig c = NodeConfig.fromEnv(env("RHIZOME_API_TOKEN", "", "RHIZOME_PEER_TOKEN", " "));
        assertTrue(c.apiToken().isEmpty());
        assertTrue(c.peerToken().isEmpty());
    }

    @Test
    void thePruneDepthIsRefusedBelowTheSafeFloor() {
        // A prune depth under the deepest window the engine reads would drop a body it still
        // needs — mid-reorg, where the failure is unrecoverable. It must fail at boot instead.
        assertThrows(IllegalArgumentException.class,
            () -> NodeConfig.fromEnv(env("RHIZOME_PRUNE", "10")));
        assertThrows(IllegalArgumentException.class,
            () -> NodeConfig.fromEnv(env("RHIZOME_PRUNE", "not-a-number")));
        assertEquals(0, NodeConfig.fromEnv(env("RHIZOME_PRUNE", "0")).keepBlocks(), "0 = archive");
        assertEquals(0, NodeConfig.fromEnv(env("RHIZOME_PRUNE", "-5")).keepBlocks(), "negative = archive");
        assertEquals(100_000, NodeConfig.fromEnv(env("RHIZOME_PRUNE", "100000")).keepBlocks());
    }

    @Test
    void theVoteIsBoundedToTheProtocolDomain() {
        // Out of domain, the producer would mint blocks the consensus gate rejects as INVALID_VOTE.
        for (String bad : new String[] {"3", "-3", "99", "abc"}) {
            assertThrows(IllegalArgumentException.class,
                () -> NodeConfig.fromEnv(env("RHIZOME_VOTE", bad)), "vote " + bad + " is out of domain");
        }
        assertEquals(2, NodeConfig.fromEnv(env("RHIZOME_VOTE", "2")).vote());
        assertEquals(-1, NodeConfig.fromEnv(env("RHIZOME_VOTE", "-1")).vote());
    }

    @Test
    void theHostAllowlistDistinguishesDisabledFromEmpty() {
        // "off" disables the DNS-rebinding control entirely; a list appends to the computed
        // defaults. One Optional<List> would blur the two, and the blurred case fails open.
        NodeConfig off = NodeConfig.fromEnv(env("RHIZOME_ALLOWED_HOSTS", " OFF "));
        assertFalse(off.hostAllowlistEnabled());

        NodeConfig listed = NodeConfig.fromEnv(env("RHIZOME_ALLOWED_HOSTS", "Node.Example.COM:443, , b.test"));
        assertTrue(listed.hostAllowlistEnabled());
        assertEquals(List.of("node.example.com:443", "b.test"), listed.extraAllowedHosts(),
            "entries are trimmed, lower-cased and blank-filtered at parse time");
    }

    @Test
    void thePortAndAdvertisedUrlAreValidated() {
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.fromEnv(env("RHIZOME_PORT", "0")));
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.fromEnv(env("RHIZOME_PORT", "70000")));
        assertThrows(IllegalArgumentException.class,
            () -> NodeConfig.fromEnv(env("RHIZOME_ADVERTISE", "ftp://nope")));
        assertEquals("http://node.example.com:3000",
            NodeConfig.fromEnv(env("RHIZOME_ADVERTISE", "http://node.example.com:3000")).advertisedUrl().orElseThrow());
    }

    @Test
    void anUnknownNetworkIsAHardFailure() {
        // A typo here silently puts the node on the wrong chain, so it must not fall back.
        var refused = assertThrows(IllegalArgumentException.class,
            () -> NodeConfig.fromEnv(k -> "RHIZOME_NETWORK".equals(k) ? "mainnett" : null));
        assertTrue(refused.getMessage().contains("mainnett"), refused.getMessage());
    }

    @Test
    void anAbsentOrBlankNetworkIsAStartupErrorListingTheValidNames() {
        // There is no default network: an absent RHIZOME_NETWORK used to boot the real chain.
        UnaryOperator<String> absent = k -> null;
        for (String blank : new String[] {"", "   "}) {
            UnaryOperator<String> set = k -> "RHIZOME_NETWORK".equals(k) ? blank : null;
            for (UnaryOperator<String> environment : List.of(absent, set)) {
                var refused = assertThrows(IllegalArgumentException.class,
                    () -> NodeConfig.fromEnv(environment), "blank='" + blank + "'");
                assertTrue(refused.getMessage().contains("RHIZOME_NETWORK"), refused.getMessage());
                assertTrue(refused.getMessage().contains("mainnet, testnet, devnet, staging"),
                    "lists the valid names: " + refused.getMessage());
            }
        }
    }

    @Test
    void mainnetIsRefusedWhileItsShippedGenesisAllocationIsProvisional() {
        // genesis/rhizome-mainnet.json is marked provisional: a mainnet process must not boot on
        // a placeholder supply. The refusal reads the marker from the artifact itself.
        var refused = assertThrows(IllegalArgumentException.class,
            () -> NodeConfig.fromEnv(env("RHIZOME_NETWORK", "mainnet")));
        assertTrue(refused.getMessage().contains("provisional"), refused.getMessage());
        assertTrue(refused.getMessage().contains("RHIZOME_SNAPSHOT"),
            "says what to do: " + refused.getMessage());
        assertThrows(IllegalArgumentException.class,
            () -> NodeConfig.fromEnv(env("RHIZOME_NETWORK", "mainnet", "RHIZOME_SNAPSHOT", "  ")),
            "a blank RHIZOME_SNAPSHOT is no operator allocation");
    }

    @Test
    void mainnetWithAnOperatorSnapshotIsAccepted() {
        NodeConfig c = NodeConfig.fromEnv(env("RHIZOME_NETWORK", "mainnet",
            "RHIZOME_SNAPSHOT", "/var/lib/rhizome/genesis.json"));
        assertEquals(rhizome.core.blockchain.NetworkParameters.cleanMainnet().chainId(), c.params().chainId());
        assertEquals("/var/lib/rhizome/genesis.json", c.snapshotPath().orElseThrow());
    }

    @Test
    void theOtherNetworksBootWithoutAnOperatorSnapshot() {
        assertEquals(rhizome.core.blockchain.NetworkParameters.testnet().chainId(),
            NodeConfig.fromEnv(env("RHIZOME_NETWORK", "testnet")).params().chainId());
        assertEquals(rhizome.core.blockchain.NetworkParameters.devnet().chainId(),
            NodeConfig.fromEnv(env("RHIZOME_NETWORK", "devnet")).params().chainId());
        assertEquals(rhizome.core.blockchain.NetworkParameters.staging().chainId(),
            NodeConfig.fromEnv(env("RHIZOME_NETWORK", "staging")).params().chainId());
    }

    @Test
    void peersAreSplitTrimmedAndBlankFiltered() {
        NodeConfig c = NodeConfig.fromEnv(env("RHIZOME_PEERS", " http://a:1 , ,http://b:2 "));
        assertEquals(List.of("http://a:1", "http://b:2"), c.peers());
    }

    @Test
    void aMalformedPeerEntryIsAStartupErrorNamingTheEntry() {
        // PeerRegistry.addSeeds drops an entry that is not an http(s) URL with a host, so
        // "host:3000" (no scheme) used to leave the node running alone — mining a private chain.
        for (String bad : new String[] {"host:3000", "peer.example", "ftp://peer.example", "http://", "https:///x"}) {
            var refused = assertThrows(IllegalArgumentException.class,
                () -> NodeConfig.fromEnv(env("RHIZOME_PEERS", "http://a:1, " + bad + " ,http://b:2")), bad);
            assertTrue(refused.getMessage().contains("RHIZOME_PEERS"), refused.getMessage());
            assertTrue(refused.getMessage().contains(bad), "names the entry: " + refused.getMessage());
        }
    }

    @Test
    void rhizomeSyncIsSnapOrFullAndAnyOtherValueIsAStartupErrorNamingTheVariable() {
        assertTrue(NodeConfig.fromEnv(env("RHIZOME_SYNC", "snap")).snapSync());
        assertTrue(NodeConfig.fromEnv(env("RHIZOME_SYNC", " SNAP ")).snapSync());
        assertFalse(NodeConfig.fromEnv(env()).snapSync(), "unset is a full sync");
        assertFalse(NodeConfig.fromEnv(env("RHIZOME_SYNC", "")).snapSync(), "blank is unset");
        assertFalse(NodeConfig.fromEnv(env("RHIZOME_SYNC", "full")).snapSync());
        // "snapshot" and "snp" used to fall through to a full sync in silence (L10 follow-up).
        for (String typo : new String[] {"snp", "snapshot", "snap1", "fast", "1", "true"}) {
            var refused = assertThrows(IllegalArgumentException.class,
                () -> NodeConfig.fromEnv(env("RHIZOME_SYNC", typo)), typo);
            assertTrue(refused.getMessage().contains("RHIZOME_SYNC"), refused.getMessage());
            assertTrue(refused.getMessage().contains(typo), "quotes the value: " + refused.getMessage());
        }
    }

    @Test
    void plaintextSnapSeedsNeedAnExplicitOptIn() {
        assertFalse(NodeConfig.fromEnv(env("RHIZOME_SYNC", "snap")).snapAllowHttp());
        assertTrue(NodeConfig.fromEnv(env("RHIZOME_SNAP_ALLOW_HTTP", "true")).snapAllowHttp());
    }
}
