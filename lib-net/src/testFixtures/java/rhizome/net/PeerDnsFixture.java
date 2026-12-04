package rhizome.net;

import java.net.InetAddress;

/**
 * Test handle on the JVM-wide resolution cache of {@link PeerHosts}, for tests in other modules
 * that must make a peer's name resolve to a different address between two steps of one sync
 * exchange (a DNS flip, lot L23). Lives in the same package as {@link PeerHosts} because that
 * class is package-private.
 */
public final class PeerDnsFixture {

    private PeerDnsFixture() {
    }

    /** Empties the resolution cache, so a test starts from its own DNS answers. */
    public static void reset() {
        PeerHosts.resetCacheForTests();
    }

    /** Makes {@code host} resolve to {@code address} from now on (until the cache is reset or ages out). */
    public static void resolveTo(String host, InetAddress address) {
        PeerHosts.primeCacheForTests(host, address);
    }
}
