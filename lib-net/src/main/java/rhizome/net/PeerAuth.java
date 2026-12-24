package rhizome.net;

import java.net.http.HttpRequest;

/**
 * Optional bearer token attached to OUTBOUND peer-to-peer requests (env
 * {@code RHIZOME_PEER_TOKEN}): when a node runs with {@code RHIZOME_PROTECT_READS}, which
 * gates its routes behind {@code RHIZOME_API_TOKEN}, gossip and sync between operators of the
 * same deployment still need to authenticate, or the cross-node pushes to those gated routes
 * are refused with 401 and the mesh silently stops converging (audit: token-gated node breaks
 * gossip).
 *
 * <p>The token is a shared secret, never logged and never served back: it is only
 * ever written into the {@code Authorization} header of requests this node initiates.
 *
 * <p>Public because the CLI-side node client (in app-wallet) attaches the same bearer to its
 * own requests; the peer-side users go through {@link PeerExchange#pinnedRequest}.
 */
public final class PeerAuth {

    private PeerAuth() {}

    /** Attaches {@code Authorization: Bearer <token>} to the builder when a token is configured. */
    public static HttpRequest.Builder withToken(HttpRequest.Builder builder, String token) {
        if (token != null && !token.isEmpty()) {
            builder.header("Authorization", "Bearer " + token);
        }
        return builder;
    }
}
