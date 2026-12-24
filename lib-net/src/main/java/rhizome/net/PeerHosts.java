package rhizome.net;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import rhizome.core.blockchain.PeerUnavailableException;

/**
 * Shared host classification and DNS-pinning for outbound peer traffic.
 *
 * <p>Two jobs, both anti-SSRF:
 * <ul>
 *   <li>{@link #isPubliclyRoutable} / {@link #isRoutable} decide whether a host may be
 *       contacted at all (used at peer admission and before each fetch on mainnet).</li>
 *   <li>{@link #pin} resolves a base URL's host once and rewrites it to the resolved IP
 *       literal, so the connection goes to the exact address we validated — a later DNS
 *       flip (rebinding) cannot redirect it to an internal service. The node API is not
 *       virtual-hosted, so dropping the hostname in favour of the IP is safe — EXCEPT for
 *       {@code https://}, where the hostname must survive for TLS hostname verification
 *       (the certificate then provides the anti-rebinding binding instead).</li>
 * </ul>
 *
 * <p>Resolution goes through a short-TTL cache ({@link #resolveAll}) so admitting and then
 * fetching from one peer does not re-hit the resolver several times per round (admission alone
 * did up to three lookups; discovery pinned twice per peer). This does NOT weaken the anti-rebinding
 * guarantee: pinning's security property is "connect to a validated IP", which a short cache of
 * already-validated addresses preserves — the cached entry is the exact address set we classify and
 * pin to. FAILED resolutions are cached too, but with a much shorter TTL ({@link #NEGATIVE_TTL_NANOS}),
 * so a spray of unresolvable names cannot force a blocking resolver round-trip per call while an
 * honestly-mistyped name is retried soon after. The full address array is cached so the
 * all-addresses routability check and the first-address pin/subnet/ban keys stay consistent.
 *
 * <p>Only NXDOMAIN is remembered as a failure: a timeout, a saturated pool or a SERVFAIL says nothing
 * about the name, so it is never negative-cached, and a refresh that fails serves the last validated
 * addresses. A resolution failure that reaches a peer exchange is a {@link PeerUnavailableException}
 * (a transport fault), never a {@link SecurityException} (a verdict on the address).
 */
final class PeerHosts {

    private PeerHosts() {}

    /** How long a successful DNS resolution is reused before re-resolving. */
    private static final long CACHE_TTL_NANOS = 60L * 1_000_000_000L;

    /** How long a remembered NXDOMAIN is reused: long enough to keep repeated lookups of an
     *  unresolvable (attacker-supplied) name off the blocking resolver, short enough that a
     *  newly-registered name is retried promptly (audit F3). The same interval paces the refresh of a
     *  stale positive entry whose lookup keeps failing. */
    private static final long NEGATIVE_TTL_NANOS = 30L * 1_000_000_000L;

    /**
     * Hard cap on distinct hostnames cached at once. The cache key is an attacker-influenced
     * hostname (peers arrive via the unauthenticated {@code /add_peer} and PEX, and every
     * admission resolves the host before the capacity/dedup checks), so without a bound a stream
     * of distinct resolvable names — e.g. {@code *.evil.example} behind one wildcard record — would
     * accumulate one permanent entry each and exhaust the heap. Access-order LRU eviction keeps the
     * live working set (the actual peer table is itself bounded well below this) while restoring the
     * §7.3 "every unbounded surface is capped" invariant.
     */
    private static final int MAX_ENTRIES = 4_096;

    /** A cached resolution; {@code addrs == null} marks a cached FAILURE (negative entry). */
    private record CacheEntry(InetAddress[] addrs, long expiresAtNanos) {}

    /**
     * The resolution cache. Static on purpose — one JVM has one resolver, one TTL policy and one
     * eviction bound, and every {@code PeerHosts} entry point is a static utility called from
     * PeerRegistry, PeerBanList, PeerDiscovery, PeerBroadcaster and HttpPeerSource. Making it
     * per-node would give two nodes in one process two views of DNS for no gain.
     *
     * <p>What it lacked was a way to put it back. It is the only mutable state in this class, it is
     * written by {@link #primeCacheForTests} and by every real resolution, and nothing ever cleared
     * it — so in a test JVM (one fork per module) a primed name, a cached negative or a 6000-entry
     * eviction sweep from one test class was visible to every class that ran after it. Nothing fails
     * today because each test happens to prime and assert inside one method, but the coupling is
     * real: {@code PeerHostsCacheBoundTest} evicts every entry any other class primed.
     * {@link #resetCacheForTests} is that missing handle.
     */
    private static final Map<String, CacheEntry> DNS_CACHE = Collections.synchronizedMap(
        new LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> eldest) {
                return size() > MAX_ENTRIES;
            }
        });

    /**
     * All addresses {@code host} resolves to, via a short-TTL cache. Mirrors
     * {@link InetAddress#getAllByName}; {@link InetAddress#getByName} returns the first of these, so
     * callers needing a single address use {@code resolveAll(host)[0]}. Successes are cached for
     * {@link #CACHE_TTL_NANOS}. An NXDOMAIN is cached for the shorter {@link #NEGATIVE_TTL_NANOS};
     * any other failure is thrown without being cached. When a refresh fails, the last successful
     * addresses are returned and retried after {@link #NEGATIVE_TTL_NANOS}. An IP literal is parsed
     * in place and never reaches the resolver pool or the cache.
     */
    static InetAddress[] resolveAll(String host) throws UnknownHostException {
        InetAddress literal = ipLiteral(host);
        if (literal != null) {
            return new InetAddress[] {literal};
        }
        String key = host.toLowerCase(Locale.ROOT);
        long now = System.nanoTime();
        CacheEntry cached = DNS_CACHE.get(key);
        if (cached != null && cached.expiresAtNanos() - now > 0) {
            if (cached.addrs() == null) {
                throw new UnknownHostException(host); // cached NXDOMAIN (short TTL)
            }
            return cached.addrs();
        }
        try {
            InetAddress[] addrs = lookupWithDeadline(host);
            DNS_CACHE.put(key, new CacheEntry(addrs, now + CACHE_TTL_NANOS));
            return addrs;
        } catch (UnknownHostException e) {
            if (cached != null && cached.addrs() != null) {
                // A failed refresh does not void a validated address: keep serving it, retry later.
                DNS_CACHE.put(key, new CacheEntry(cached.addrs(), now + NEGATIVE_TTL_NANOS));
                return cached.addrs();
            }
            if (isNxdomain(e)) {
                // Remember the miss briefly in the same bounded LRU: without it, every call for an
                // absent name blocks on the resolver again (audit F3).
                DNS_CACHE.put(key, new CacheEntry(null, now + NEGATIVE_TTL_NANOS));
            }
            throw e;
        }
    }

    /** The address {@code host} spells out, or null for a hostname. Bracketed IPv6 is accepted. */
    private static InetAddress ipLiteral(String host) {
        String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        try {
            return InetAddress.ofLiteral(h);
        } catch (IllegalArgumentException notALiteral) {
            return null;
        }
    }

    /** True only for the resolver's "no such name" answer (NXDOMAIN), the one failure that is a verdict
     *  on the name. Our own timeout, saturation and interrupt messages never match. A resolver that
     *  words it differently is merely not negative-cached: a retry, never a wrong verdict. */
    private static boolean isNxdomain(UnknownHostException e) {
        String message = String.valueOf(e.getMessage());
        return message.endsWith("Name or service not known")
            || message.endsWith("nodename nor servname provided, or not known");
    }

    /** Hard wall-clock bound on one blocking lookup: the JDK resolver can sit in a ~5 s (or worse)
     *  timeout per name, and an attacker-chosen hostname must not hold a caller that long. */
    private static final long LOOKUP_TIMEOUT_MS = 3_000L;

    /**
     * Small dedicated resolver pool. Callers (sync, gossip, PEX, admission) used to block on
     * {@code getAllByName} in their own threads; a name that never answers parked all of them. Four
     * daemon threads and a short bounded queue cap the resolver concurrency, and a saturated pool
     * fails the lookup (negative-cached by the caller) instead of queueing without bound.
     */
    private static final java.util.concurrent.ExecutorService RESOLVER =
        new java.util.concurrent.ThreadPoolExecutor(4, 4, 30L, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "rhizome-dns");
                t.setDaemon(true);
                return t;
            },
            new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    private static InetAddress[] lookupWithDeadline(String host) throws UnknownHostException {
        java.util.concurrent.Future<InetAddress[]> f;
        try {
            f = RESOLVER.submit(() -> InetAddress.getAllByName(host));
        } catch (java.util.concurrent.RejectedExecutionException saturated) {
            throw new UnknownHostException(host + " (resolver saturated)");
        }
        try {
            return f.get(LOOKUP_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException timeout) {
            f.cancel(true);
            throw new UnknownHostException(host + " (lookup timed out)");
        } catch (InterruptedException e) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            throw new UnknownHostException(host + " (interrupted)");
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof UnknownHostException uhe) {
                throw uhe;
            }
            throw new UnknownHostException(host + " (" + e.getCause() + ")");
        }
    }

    /** The first resolved address for {@code host} (cached), matching {@link InetAddress#getByName}. */
    static InetAddress resolveFirst(String host) throws UnknownHostException {
        return resolveAll(host)[0];
    }

    /**
     * Every address {@code host} resolves to, or null when it is blank or does not resolve. Admission
     * resolves once through this and judges that one answer for routability, subnet and ban key.
     */
    static InetAddress[] resolvedOrNull(String host) {
        if (host == null || host.isBlank()) {
            return null;
        }
        try {
            InetAddress[] addrs = resolveAll(host);
            return addrs.length == 0 ? null : addrs;
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /** The literal of the first of {@code addrs} (scope id stripped), or null when there is none. */
    static String literalOf(InetAddress[] addrs) {
        if (addrs == null) {
            return null;
        }
        String ip = addrs[0].getHostAddress();
        int scope = ip.indexOf('%');
        return scope >= 0 ? ip.substring(0, scope) : ip;
    }

    /** Visible for testing: number of cached DNS entries (bounded by {@link #MAX_ENTRIES}). */
    static int cachedEntryCount() {
        return DNS_CACHE.size();
    }

    /**
     * Visible for testing: empties the resolution cache, so a test class establishes its own DNS
     * answers instead of inheriting whatever ran before it in the same JVM. Every test that reads
     * or primes cache state calls this in {@code @BeforeEach}.
     */
    static void resetCacheForTests() {
        DNS_CACHE.clear();
    }

    /** Visible for testing: seed the resolution cache for {@code host}. Lets a test exercise the
     *  all-addresses rules ({@link #isPubliclyRoutable}, {@link #pin}) without depending on a live
     *  resolver that hands back several A records, one of them private. */
    static void primeCacheForTests(String host, InetAddress... addrs) {
        DNS_CACHE.put(host.toLowerCase(Locale.ROOT),
            new CacheEntry(addrs.clone(), System.nanoTime() + CACHE_TTL_NANOS));
    }

    /** Visible for testing: ages {@code host}'s cached entry past its TTL, keeping its addresses, so
     *  the next resolution has to refresh it. */
    static void expireCacheEntryForTests(String host) {
        DNS_CACHE.computeIfPresent(host.toLowerCase(Locale.ROOT),
            (k, e) -> new CacheEntry(e.addrs(), System.nanoTime() - 1));
    }

    /** Visible for testing: true if {@code host} currently holds a live cached NEGATIVE resolution. */
    static boolean isCachedNegative(String host) {
        CacheEntry cached = DNS_CACHE.get(host.toLowerCase(Locale.ROOT));
        return cached != null && cached.addrs() == null && cached.expiresAtNanos() - System.nanoTime() > 0;
    }

    /** True only if every address {@code host} resolves to is globally routable unicast. */
    static boolean isPubliclyRoutable(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        try {
            return allRoutable(resolveAll(host));
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /** True only if every address in {@code addrs} is globally routable unicast; false when there are none. */
    static boolean allRoutable(InetAddress[] addrs) {
        if (addrs == null) {
            return false;
        }
        for (InetAddress a : addrs) {
            if (!isRoutable(a)) {
                return false;
            }
        }
        return addrs.length > 0;
    }

    /**
     * True if {@code a} is a globally routable unicast address. Rejects loopback, any-local,
     * link-local (incl. 169.254.169.254 metadata), IPv4 private (RFC1918) and CGNAT
     * (100.64/10), IPv6 unique-local (fc00::/7), the IPv6 transition tunnels 6to4 (2002::/16)
     * and Teredo (2001::/32) — both embed an inner IPv4 address that would bypass the
     * v4-private filter (audit F10) — and multicast. Also rejected (audit: SSRF range gaps):
     * the NAT64 well-known prefix 64:ff9b::/96 and the deprecated v4-compatible ::/96 (both
     * embed an inner v4 address), the IETF-protocol block 192.0.0.0/24, the benchmark range
     * 198.18.0.0/15 and the reserved 240.0.0.0/4. An IPv4-mapped IPv6 address (::ffff:a.b.c.d)
     * is classified by its embedded v4 address, so the v4 rules cannot be dodged by encoding.
     */
    static boolean isRoutable(InetAddress a) {
        if (a.isLoopbackAddress() || a.isAnyLocalAddress() || a.isLinkLocalAddress()
            || a.isSiteLocalAddress() || a.isMulticastAddress()) {
            return false;
        }
        byte[] b = a.getAddress();
        if (b.length == 4) {
            return isRoutableV4(b, 0);
        }
        if ((b[0] & 0xFE) == 0xFC) {
            return false; // fc00::/7 unique-local IPv6
        }
        if ((b[0] & 0xFF) == 0x20 && (b[1] & 0xFF) == 0x02) {
            return false; // 2002::/16 6to4 tunnel (embeds a v4 address)
        }
        if ((b[0] & 0xFF) == 0x20 && (b[1] & 0xFF) == 0x01
            && b[2] == 0 && b[3] == 0) {
            return false; // 2001:0000::/32 Teredo tunnel (embeds a v4 address)
        }
        if ((b[0] & 0xFF) == 0x00 && (b[1] & 0xFF) == 0x64
            && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B
            && isZero(b, 4, 12)) {
            return false; // 64:ff9b::/96 NAT64 well-known prefix (embeds a v4 address)
        }
        if (isZero(b, 0, 10) && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
            // ::ffff:a.b.c.d v4-mapped: classify the embedded v4 address — a mapped loopback,
            // private, CGNAT or reserved target must be refused exactly like its v4 form
            // (the JDK usually hands these back as Inet4Address, but a raw 16-byte
            // Inet6Address — e.g. built with getByAddress — bypasses the v4 checks without this).
            return isRoutableV4(b, 12);
        }
        if (isZero(b, 0, 12)) {
            return false; // ::/96 deprecated v4-compatible (loopback/any-local already refused above)
        }
        return true;
    }

    /** v4 blocked ranges: loopback, any-local, link-local, RFC1918, CGNAT, IETF 192.0.0.0/24,
     *  benchmark 198.18.0.0/15, multicast and reserved 240/4. {@code q[offset..offset+3]} is the
     *  address — either a whole Inet4Address or the tail of a v4-mapped IPv6 one. */
    private static boolean isRoutableV4(byte[] q, int offset) {
        int b0 = q[offset] & 0xFF;
        int b1 = q[offset + 1] & 0xFF;
        int b2 = q[offset + 2] & 0xFF;
        if (b0 == 127 || b0 == 0) {
            return false; // 127/8 loopback, 0/8 "this host on this network"
        }
        if (b0 == 10 || (b0 == 172 && b1 >= 16 && b1 <= 31) || (b0 == 192 && b1 == 168)) {
            return false; // RFC1918 private
        }
        if (b0 == 169 && b1 == 254) {
            return false; // link-local (incl. 169.254.169.254 cloud metadata)
        }
        if (b0 == 100 && b1 >= 64 && b1 <= 127) {
            return false; // 100.64.0.0/10 carrier-grade NAT
        }
        if (b0 == 192 && b1 == 0 && b2 == 0) {
            return false; // 192.0.0.0/24 IETF protocol assignments
        }
        if (b0 == 198 && (b1 & 0xFE) == 18) {
            return false; // 198.18.0.0/15 benchmarking (RFC 2544)
        }
        if (b0 >= 224) {
            return false; // 224/4 multicast, 240/4 reserved (incl. 255.255.255.255 broadcast)
        }
        return true;
    }

    private static boolean isZero(byte[] b, int from, int toExclusive) {
        for (int i = from; i < toExclusive; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /** Subnet bucket key for eclipse-resistant diversity: /16 (v4) or /32 (v6); host string if unresolved.
     *  v6 is /32, not /48: an ISP hands a customer a /48 or /56, so a /48 bucket let one allocation
     *  holder mint 2^16 distinct buckets and fill the table one bucket at a time. */
    static String subnetKey(String host) {
        return subnetKey(host, resolvedOrNull(host));
    }

    /** As {@link #subnetKey(String)}, over the addresses {@code host} already resolved to (null if it did not). */
    static String subnetKey(String host, InetAddress[] addrs) {
        if (host == null) {
            return "host:";
        }
        if (addrs == null) {
            return "host:" + host;
        }
        byte[] b = addrs[0].getAddress();
        if (b.length == 4) {
            return "v4:" + (b[0] & 0xFF) + "." + (b[1] & 0xFF);
        }
        return String.format("v6:%02x%02x:%02x%02x", b[0], b[1], b[2], b[3]);
    }

    /**
     * Resolves the base URL's host and returns an equivalent URL with the resolved IP literal
     * in place of the hostname, pinning the connection to the validated address (anti-rebinding).
     * When {@code blockPrivate} is set, a host that resolves to a non-routable address is refused with
     * a {@link SecurityException}, and a host that fails to resolve with a {@link PeerUnavailableException}:
     * the failure is the resolver's, not a verdict on the peer, so it is a transport fault that is
     * never banned. When it is not set (dev/testnet), an unresolvable host is left untouched so local
     * hostnames keep working.
     *
     * <p>{@code https://} URLs are validated (resolution + routability) but returned with the
     * ORIGINAL hostname: an IP literal would fail TLS SAN verification. The dial re-resolves,
     * so the private-host check is best-effort for https — a rebound IP fails the handshake
     * (no data leaks) but the attempt itself can reach the internal network.
     *
     * <p>Every resolved address is checked, not just the pinned first one (audit B-1): the dial
     * picks its own address from the record for https (and the JDK may fail over to the next one
     * generally), so a name whose FIRST A record is public and whose second is {@code 10.x} used
     * to pass admission and still direct a connection attempt at the internal network. This is
     * the same all-addresses rule {@link #isPubliclyRoutable} applies at peer admission, so a
     * peer that was admitted also pins — one verdict, one place.
     */
    static String pin(String baseUrl, boolean blockPrivate) {
        return pinTo(baseUrl, blockPrivate).url();
    }

    /** A pinned dial target: the URL to connect to, and the IP it is pinned to (null when the dial
     *  is not pinned to a validated address: the permissive unresolved case, and an https hostname). */
    record Pinned(String url, String dialledIp) {}

    /**
     * True when a dial to {@code uri} resolves its host again instead of going to the address
     * {@link #pinTo} validated: an https hostname, kept for TLS. Whoever owns the name decides both
     * answers, so the address we resolved says nothing about the machine the connection reached.
     */
    static boolean reResolvesOnDial(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && ipLiteral(uri.getHost()) == null;
    }

    /** As {@link #pin}, also reporting the address the connection is made to, so the registry can bind
     *  bans to it (lot L23). An https hostname reports none: the dial re-resolves it and may reach any
     *  address its owner chooses, so a ban bound to ours could land on a victim (NET-19). */
    static Pinned pinTo(String baseUrl, boolean blockPrivate) {
        URI uri;
        try {
            uri = URI.create(baseUrl);
        } catch (IllegalArgumentException e) {
            if (blockPrivate) {
                throw new SecurityException("malformed peer URL: " + baseUrl);
            }
            return new Pinned(baseUrl, null);
        }
        String host = uri.getHost();
        if (host == null) {
            if (blockPrivate) {
                throw new SecurityException("peer URL has no host: " + baseUrl);
            }
            return new Pinned(baseUrl, null);
        }
        InetAddress[] addrs;
        try {
            addrs = resolveAll(host);
        } catch (UnknownHostException e) {
            if (blockPrivate) {
                throw new PeerUnavailableException("peer host did not resolve: " + host, e);
            }
            return new Pinned(baseUrl, null); // permissive (dev/testnet): keep the hostname
        }
        if (addrs.length == 0) {
            if (blockPrivate) {
                throw new SecurityException("peer host resolves to no address: " + host);
            }
            return new Pinned(baseUrl, null);
        }
        if (blockPrivate) {
            // ALL addresses, not just the pinned first one: the https dial re-resolves and may
            // use any of them, so a public first record must not vouch for a private second one
            // (audit B-1). Same rule as isPubliclyRoutable at admission.
            for (InetAddress a : addrs) {
                if (!isRoutable(a)) {
                    throw new SecurityException("peer host " + host + " resolves to a non-routable "
                        + "address (" + addrs.length + " address(es) returned)");
                }
            }
        }
        InetAddress addr = addrs[0];
        // https keeps the HOSTNAME: TLS endpoint identification matches the certificate's SAN
        // against the host actually dialed, so rewriting to an IP literal fails the handshake
        // for every https peer (audit: DNS pinning breaks TLS). The anti-rebinding guarantee
        // is preserved by the certificate itself — a rebound IP cannot present a valid cert
        // for the hostname — and the routability check above still ran, so only the rewrite
        // is skipped. Documented best-effort caveat: the dial RE-RESOLVES the hostname, so
        // with blockPrivate set a rebind to a private IP is still ATTEMPTED (the TLS
        // handshake then fails — no data can leave — but the connection attempt itself can
        // reach the internal network, a port-scan oracle). Accepted trade-off: pinning the
        // IP would break every legitimate https peer. Cleartext http:// keeps the
        // IP-literal pin.
        String ip = addr.getHostAddress();
        int scope = ip.indexOf('%');
        if (scope >= 0) {
            ip = ip.substring(0, scope);
        }
        if ("https".equalsIgnoreCase(uri.getScheme())) {
            // The dial resolves the name again, so no address it reaches is known: none is reported (NET-19).
            return new Pinned(baseUrl, reResolvesOnDial(uri) ? null : ip);
        }
        String literal = (addr instanceof Inet6Address) ? "[" + ip + "]" : ip;
        int port = uri.getPort();
        return new Pinned(uri.getScheme() + "://" + literal + (port >= 0 ? ":" + port : ""), ip);
    }
}
