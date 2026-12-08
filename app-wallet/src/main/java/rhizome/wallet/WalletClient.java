package rhizome.wallet;

import org.json.JSONObject;

import rhizome.core.ledger.PublicAddress;
import rhizome.core.transaction.Transaction;
import rhizome.net.PeerJson;

/** Talks to a node's HTTP API on the wallet's behalf (query state, submit transfers). */
public final class WalletClient {

    private final NodeHttpClient http;

    public WalletClient(String baseUrl) {
        this(baseUrl, null);
    }

    /**
     * As above, presenting {@code bearerToken} ({@code Authorization: Bearer ...}) to a node
     * whose operator routes are gated by {@code RHIZOME_API_TOKEN} — without it the wallet's
     * submits/dry-runs are 401-refused. Nullable. The transport strips it (with a warning)
     * from cleartext http to a non-loopback host rather than leak the secret.
     */
    public WalletClient(String baseUrl, String bearerToken) {
        this.http = new NodeHttpClient(baseUrl, bearerToken);
    }

    public record WalletInfo(long balance, long nextNonce) {}

    public int chainId() {
        // PeerJson: the node is remote-controlled input — depth-bound before the recursive
        // org.json parser runs, same rule as for peer bodies (a hostile node is still a
        // network peer even though the blast radius here is only this CLI's stack).
        return parsed("/info", () -> PeerJson.parseObject(get("/info").body()).getInt("chainId"));
    }

    /** The node's minimum fee in base units, or 0 when it advertises none. */
    public long minFee() {
        return parsed("/info", () -> PeerJson.parseObject(get("/info").body()).optLong("minFee", 0));
    }

    public WalletInfo walletInfo(PublicAddress address) {
        return parsed("/wallet", () -> {
            JSONObject json = PeerJson.parseObject(get("/wallet?address=" + address.toHexString()).body());
            return new WalletInfo(json.getLong("balance"), json.getLong("nextNonce"));
        });
    }

    /** Submits a signed transaction; returns the node's status string (SUCCESS or a rejection). */
    public String submit(Transaction transaction) {
        byte[] body = transaction.serialize().toBuffer();
        String status = parsed("/add_transaction", () -> PeerJson.parseObject(
            wrap(() -> http.postBinary("/add_transaction", body)).body()).getString("status"));
        // Decoded JSON escapes can carry control characters the transport filter never sees.
        return NodeHttpClient.printable(status);
    }

    /** Raw JSON of a read-only contract call (dry run) against committed state, with the status. */
    public NodeHttpClient.Reply callReadonly(PublicAddress contract, byte[] input) {
        JSONObject body = new JSONObject().put("to", contract.toHexString());
        if (input.length > 0) {
            body.put("input", rhizome.core.common.Utils.bytesToHex(input));
        }
        return wrap(() -> http.postJson("/call_readonly", body.toString()));
    }

    /** Raw JSON of a token's metadata by id, with the status. */
    public NodeHttpClient.Reply token(String tokenIdHex) {
        return get("/token?id=" + query(tokenIdHex));
    }

    /** Raw JSON of a token balance for an address, with the status. */
    public NodeHttpClient.Reply tokenBalance(String tokenIdHex, PublicAddress address) {
        return get("/token_balance?id=" + query(tokenIdHex) + "&address=" + address.toHexString());
    }

    /** Raw JSON of the tokens held by an address, with the status. */
    public NodeHttpClient.Reply tokensByHolder(PublicAddress holder) {
        return get("/tokens?holder=" + holder.toHexString());
    }

    /** Raw JSON of a box by id (or the node's error JSON) with the status, for the box CLI to print. */
    public NodeHttpClient.Reply box(String boxIdHex) {
        return get("/box?id=" + query(boxIdHex));
    }

    /**
     * Percent-encodes a caller-supplied query value. The CLI already validates ids as 32-byte hex
     * (audit BAS-2), but this method is public API: without encoding, a value containing {@code &}
     * would append parameters of its own to the node request, and one containing a space or CRLF
     * would fail late inside {@code URI.create}. Addresses go through {@code toHexString} and need
     * no encoding.
     */
    private static String query(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Raw JSON of the boxes owned by an address, with the status. */
    public NodeHttpClient.Reply boxesByOwner(PublicAddress owner) {
        return get("/boxes?owner=" + owner.toHexString());
    }

    private NodeHttpClient.Reply get(String path) {
        return wrap(() -> http.get(path));
    }

    /**
     * Runs a read of the node's JSON. org.json quotes the DECODED offending value in its exception
     * message, and a JSON unicode escape for ESC decodes after the transport's control-character
     * filter, so the failure would carry the node's text to the terminal. The message is therefore
     * fixed and no cause is chained (a debug stack trace would print the cause's message too).
     */
    private static <T> T parsed(String path, java.util.function.Supplier<T> read) {
        try {
            return read.get();
        } catch (org.json.JSONException e) {
            throw new WalletException("node answered " + path + " with JSON the wallet cannot read", null);
        }
    }

    /** Maps transport failures onto the wallet's own exception type. */
    private static <T> T wrap(java.util.function.Supplier<T> request) {
        try {
            return request.get();
        } catch (NodeHttpClient.NodeUnavailableException e) {
            throw new WalletException(e.getMessage(), e.getCause());
        }
    }

    public static final class WalletException extends RuntimeException {
        public WalletException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
