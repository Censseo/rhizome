package rhizome.net;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Test-JVM resolver with scripted failures, so DNS outcomes do not depend on the machine's network.
 * Names ending in {@code .hang.invalid} block until interrupted, as a resolver that never answers
 * would; {@code .servfail.invalid} fails the way a temporary resolver failure does, and
 * {@code .nxdomain.invalid} fails with the JDK's "no such name" answer. Every other lookup goes to the
 * JDK's built-in resolver unchanged. Registered through {@code META-INF/services} on the lib-net test
 * classpath only.
 */
public final class HangingTestResolverProvider extends InetAddressResolverProvider {

    static final String HANG_SUFFIX = ".hang.invalid";
    static final String SERVFAIL_SUFFIX = ".servfail.invalid";
    static final String NXDOMAIN_SUFFIX = ".nxdomain.invalid";

    private static final Map<String, AtomicInteger> LOOKUPS = new ConcurrentHashMap<>();

    /** How many times the resolver was asked about {@code host}, as the JDK passed it. */
    static int lookupsOf(String host) {
        AtomicInteger n = LOOKUPS.get(host);
        return n == null ? 0 : n.get();
    }

    @Override
    public InetAddressResolver get(Configuration configuration) {
        InetAddressResolver builtin = configuration.builtinResolver();
        return new InetAddressResolver() {
            @Override
            public Stream<InetAddress> lookupByName(String host, LookupPolicy policy) throws UnknownHostException {
                LOOKUPS.computeIfAbsent(host, h -> new AtomicInteger()).incrementAndGet();
                if (host.endsWith(HANG_SUFFIX)) {
                    try {
                        Thread.sleep(Long.MAX_VALUE);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new UnknownHostException(host);
                }
                if (host.endsWith(SERVFAIL_SUFFIX)) {
                    throw new UnknownHostException(host + ": Temporary failure in name resolution");
                }
                if (host.endsWith(NXDOMAIN_SUFFIX)) {
                    throw new UnknownHostException(host + ": Name or service not known");
                }
                return builtin.lookupByName(host, policy);
            }

            @Override
            public String lookupByAddress(byte[] addr) throws UnknownHostException {
                return builtin.lookupByAddress(addr);
            }
        };
    }

    @Override
    public String name() {
        return "rhizome-hanging-test-resolver";
    }
}
