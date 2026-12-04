package rhizome.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.UnknownHostException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import rhizome.core.blockchain.PeerUnavailableException;

/**
 * The DNS resolution cache must stay bounded. Its key is an attacker-influenced hostname (peers
 * arrive via the unauthenticated {@code /add_peer} and PEX, each resolved before the capacity/dedup
 * checks), so an unbounded cache would let a stream of distinct resolvable names accumulate one
 * permanent entry each and exhaust the heap — a regression of the "every unbounded surface is capped"
 * invariant. This drives many distinct dotted-quad literals (parsed without any DNS lookup) through
 * the resolver and asserts the cache does not grow past its cap.
 */
class PeerHostsCacheBoundTest {

    /**
     * The resolution cache is process-wide, so without this every assertion below would be about
     * whatever the previously-run test class left in it — and this class in particular sweeps
     * 6000 entries through a 4096-entry LRU, evicting every name any other class primed.
     */
    @BeforeEach
    void clearResolutionCache() {
        PeerHosts.resetCacheForTests();
    }

    @Test
    void dnsCacheStaysBoundedUnderManyDistinctHosts() {
        assertEquals(0, PeerHosts.cachedEntryCount(),
            "each test starts from an empty cache, not from its predecessor's leftovers");
        int distinct = 6_000; // comfortably above the 4096 cap
        for (int i = 0; i < distinct; i++) {
            String literal = "10." + ((i >> 16) & 0xFF) + "." + ((i >> 8) & 0xFF) + "." + (i & 0xFF);
            try {
                PeerHosts.resolveAll(literal); // an IPv4 literal is parsed directly, no network lookup
            } catch (UnknownHostException e) {
                // A dotted-quad literal never fails to resolve; ignore defensively.
            }
        }
        int cached = PeerHosts.cachedEntryCount();
        assertTrue(cached <= 4_096,
            "DNS cache grew unbounded: " + cached + " entries after " + distinct + " distinct hosts");
        assertTrue(cached < distinct, "cache should have evicted, not retained every distinct host");
    }

    /**
     * NET-14 — the cap holds for hostnames too. Literals never enter the cache (see
     * {@link #ipLiteralsNeverEnterTheResolutionCache}), so the sweep above no longer exercises it: this
     * one fills the same LRU with distinct names and checks it still stops at the cap.
     */
    @Test
    void dnsCacheStaysBoundedUnderManyDistinctResolvedNames() {
        for (int i = 0; i < 6_000; i++) {
            PeerHosts.primeCacheForTests("name-" + i + ".bound.test", InetAddress.getLoopbackAddress());
        }
        int cached = PeerHosts.cachedEntryCount();
        assertTrue(cached <= 4_096,
            "DNS cache grew unbounded: " + cached + " entries after 6000 distinct names");
    }

    @Test
    void failedResolutionsAreCachedWithAShortTtl() {
        // Without negative caching, every lookup of an unresolvable (attacker-supplied) name
        // blocks on the resolver again — including on the GET /peers request path before the
        // registry verdict caching landed (audit F3). The miss must be remembered briefly, in
        // the same bounded LRU. The test resolver answers the ".nxdomain.invalid" suffix with the
        // JDK's "no such name" failure, so the verdict does not depend on the machine's DNS.
        String host = "never-registered-" + Long.toHexString(System.nanoTime()) + HangingTestResolverProvider.NXDOMAIN_SUFFIX;
        assertFalse(PeerHosts.isCachedNegative(host));
        assertThrows(UnknownHostException.class, () -> PeerHosts.resolveAll(host));
        assertTrue(PeerHosts.isCachedNegative(host), "the miss should be cached (short TTL)");
        // A second lookup throws again — now served from the cache, not the resolver.
        assertThrows(UnknownHostException.class, () -> PeerHosts.resolveAll(host));
        assertEquals(1, HangingTestResolverProvider.lookupsOf(host), "the second lookup stayed off the resolver");
        assertTrue(PeerHosts.cachedEntryCount() <= 4_096, "negatives share the same bounded LRU");
    }

    /**
     * NET-14 — a resolver that never answers costs the caller at most the 3 s lookup deadline, then
     * fails as an unknown host. {@link HangingTestResolverProvider} makes {@code *.hang.invalid}
     * block until interrupted.
     */
    @Test
    void aHangingResolverIsCutOffAtTheLookupDeadline() {
        String host = "parked-" + Long.toHexString(System.nanoTime()) + HangingTestResolverProvider.HANG_SUFFIX;
        long start = System.nanoTime();
        UnknownHostException e = assertTimeoutPreemptively(java.time.Duration.ofSeconds(8),
            () -> assertThrows(UnknownHostException.class, () -> PeerHosts.resolveAll(host)));
        long tookMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(tookMs >= 2_900 && tookMs < 6_000, "cut off at ~3 s, took " + tookMs + " ms");
        assertTrue(e.getMessage().contains("timed out"), e.getMessage());
        // A timeout is the resolver failing, not the name being absent: it is not negative-cached
        // (only NXDOMAIN is remembered), so the next lookup asks again.
        assertFalse(PeerHosts.isCachedNegative(host), "a timeout must not be remembered as NXDOMAIN");
    }

    /**
     * NET-14 — only NXDOMAIN is a verdict on the name. A resolver that fails (SERVFAIL, a temporary
     * failure) says nothing about the peer, so the next call asks again instead of answering
     * "no such host" from the cache for the next 30 seconds.
     */
    @Test
    void aServerFailureIsNotNegativeCached() {
        String host = "flaky-" + Long.toHexString(System.nanoTime()) + HangingTestResolverProvider.SERVFAIL_SUFFIX;
        assertThrows(UnknownHostException.class, () -> PeerHosts.resolveAll(host));
        assertFalse(PeerHosts.isCachedNegative(host), "a SERVFAIL is not an NXDOMAIN verdict");
        assertThrows(UnknownHostException.class, () -> PeerHosts.resolveAll(host));
    }

    /**
     * NET-14 — when a refresh fails, the last validated addresses are still served: the stale
     * positive entry is not voided by a transient resolver failure. The refresh is retried after the
     * short negative interval, not on every call.
     */
    @Test
    void aStalePositiveEntryIsServedWhenTheRefreshFails() throws UnknownHostException {
        String host = "stale-" + Long.toHexString(System.nanoTime()) + HangingTestResolverProvider.SERVFAIL_SUFFIX;
        PeerHosts.primeCacheForTests(host, InetAddress.getByName("93.184.216.34"));
        PeerHosts.expireCacheEntryForTests(host);
        assertEquals("93.184.216.34", PeerHosts.resolveFirst(host).getHostAddress(),
            "a failed refresh serves the stale positive entry");
        assertEquals(1, HangingTestResolverProvider.lookupsOf(host), "the refresh was attempted once");
        assertEquals("93.184.216.34", PeerHosts.resolveFirst(host).getHostAddress());
        assertEquals(1, HangingTestResolverProvider.lookupsOf(host), "the stale entry is not re-resolved on every call");
        assertFalse(PeerHosts.isCachedNegative(host), "the validated entry was not replaced by a negative one");
    }

    /**
     * NET-14 — IP literals are parsed in place and never enter the resolver pool or the cache, so a
     * flood of literals cannot take cache space or a resolver slot from a hostname lookup.
     */
    @Test
    void ipLiteralsNeverEnterTheResolutionCache() throws UnknownHostException {
        assertEquals(InetAddress.getByName("10.1.2.3"), PeerHosts.resolveFirst("10.1.2.3"));
        assertEquals(InetAddress.getByName("2001:db8::1"), PeerHosts.resolveFirst("[2001:db8::1]"));
        assertEquals("http://93.184.216.34:3000", PeerHosts.pin("http://93.184.216.34:3000", true));
        assertEquals(0, PeerHosts.cachedEntryCount(), "a literal is never cached");
    }

    /**
     * NET-14 — a resolution failure is a local fault, not a verdict on the peer. On mainnet the pin
     * refuses such a peer with {@link PeerUnavailableException}, a transport failure that is counted
     * like a timeout and never banned, instead of the {@link SecurityException} a non-routable address
     * earns. Off mainnet the hostname is kept, as before.
     */
    @Test
    void aResolutionFailureSurfacesAsAPeerUnavailableNotAPeerVerdict() {
        String servfail = "pin-" + Long.toHexString(System.nanoTime()) + HangingTestResolverProvider.SERVFAIL_SUFFIX;
        String nxdomain = "pin-" + Long.toHexString(System.nanoTime()) + HangingTestResolverProvider.NXDOMAIN_SUFFIX;
        assertThrows(PeerUnavailableException.class, () -> PeerHosts.pin("https://" + servfail + ":3000", true));
        assertThrows(PeerUnavailableException.class, () -> PeerHosts.pin("http://" + nxdomain + ":3000", true));
        assertEquals("http://" + nxdomain + ":3000", PeerHosts.pin("http://" + nxdomain + ":3000", false),
            "off mainnet an unresolvable host is kept as it is");
    }
}
