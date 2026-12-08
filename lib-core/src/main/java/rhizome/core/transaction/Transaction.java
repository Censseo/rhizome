package rhizome.core.transaction;

import org.json.JSONObject;

import rhizome.crypto.PrivateKey;
import rhizome.crypto.PublicKey;
import rhizome.crypto.SHA256Hash;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.serialization.JsonSink;
import rhizome.core.serialization.JsonSink.Key;
import rhizome.core.transaction.dto.TransactionDto;

public sealed interface Transaction permits TransactionImpl {

    public static Transaction of(JSONObject json){
        return serializer().fromJson(json);
    }

    public static Transaction of(Transaction transaction) {
        var transactionImpl = (TransactionImpl) transaction;
        return TransactionImpl.builder()
                .from(transactionImpl.from())
                .to(transactionImpl.to())
                .amount(transactionImpl.amount())
                .isTransactionFee(transactionImpl.isTransactionFee())
                .timestamp(transactionImpl.timestamp())
                .fee(transactionImpl.fee())
                .chainId(transactionImpl.chainId())
                .nonce(transactionImpl.nonce())
                .signingKey(transactionImpl.signingKey())
                .signature(transactionImpl.signature())
                .kind(transactionImpl.kind())
                .data(transactionImpl.data())
                .gasLimit(transactionImpl.gasLimit())
                .gasPrice(transactionImpl.gasPrice())
                .scheme(transactionImpl.scheme())
                .pqCommitment(transactionImpl.pqCommitment())
                .build();
    }

    public static Transaction of(TransactionDto transactionDto) {
        return serializer().deserialize(transactionDto);
    }

    public static Transaction of(PublicAddress from, PublicAddress to, TransactionAmount amount, PublicKey signingKey, TransactionAmount fee) {
        return TransactionImpl.builder()
                .from(from)
                .to(to)
                .amount(amount)
                .isTransactionFee(false)
                .timestamp(System.currentTimeMillis())
                .fee(fee)
                .signingKey(signingKey)
                .build();
    }

    public static Transaction of(PublicAddress from, PublicAddress to, TransactionAmount amount, PublicKey signingKey, TransactionAmount fee, long timestamp) {
        return TransactionImpl.builder()
                .from(from)
                .to(to)
                .amount(amount)
                .isTransactionFee(false)
                .timestamp(timestamp)
                .fee(fee)
                .signingKey(signingKey)
                .build();
    }

    public static Transaction of(PublicAddress from, PublicAddress to, TransactionAmount amount, PublicKey signingKey) {
        return TransactionImpl.builder()
                .from(from)
                .to(to)
                .amount(amount)
                .isTransactionFee(false)
                .timestamp(System.currentTimeMillis())
                .signingKey(signingKey)
                .build();
    }

    public static Transaction of(PublicAddress to, TransactionAmount amount) {
        return TransactionImpl.builder()
                .to(to)
                .amount(amount)
                .isTransactionFee(true)
                .timestamp(System.currentTimeMillis())
                .build();
    }

    /** Full clean-chain factory: chain-id and account nonce are part of the signed preimage. */
    public static Transaction of(PublicAddress from, PublicAddress to, TransactionAmount amount, PublicKey signingKey,
            TransactionAmount fee, long timestamp, int chainId, long nonce) {
        return TransactionImpl.builder()
                .from(from)
                .to(to)
                .amount(amount)
                .isTransactionFee(false)
                .timestamp(timestamp)
                .fee(fee)
                .chainId(chainId)
                .nonce(nonce)
                .signingKey(signingKey)
                .build();
    }

    public TransactionDto serialize();
    default TransactionDto serialize(Transaction transaction) {
        return serializer().serialize(transaction);
    }

    /** Exact serialized byte length without building the wire form (see TransactionImpl#sizeBytes). */
    public int sizeBytes();

    public JSONObject toJson();
    default JSONObject toJson(Transaction transaction) {
        return serializer().toJson(transaction);
    }

    /** Key/value pairs only — no surrounding braces. See {@link #writeJson(JsonSink)}. */
    public void writeJsonBody(JsonSink sink);
    default void writeJsonBody(JsonSink sink, Transaction transaction) {
        serializer().writeJsonBody(sink, transaction);
    }

    /**
     * Same field set, types and conditions as {@link #toJson()}, written directly into
     * {@code sink} instead of building an {@code org.json} tree first — see {@code JsonSink}'s
     * class Javadoc for why. {@code toJson()} stays: {@link #of(JSONObject)} still parses the
     * tree form, and {@code JsonWriterEquivalenceTest} uses it as the equivalence-test oracle
     * this writer is checked against.
     */
    default void writeJson(JsonSink sink) {
        sink.beginObject();
        writeJsonBody(sink);
        sink.endObject();
    }

    public Transaction sign(PrivateKey privateKey);
    public boolean signatureValid();

    /**
     * Whether {@code from} really is the address of {@code signingKey} under the declared signature
     * scheme — see {@link TransactionImpl#senderBindingValid()}. Enforced identically by mempool
     * admission and by consensus validation; the two must never diverge, which is why the derivation
     * lives in one place rather than being open-coded at each call site.
     */
    public boolean senderBindingValid();
    public SHA256Hash hashContents();
    public SHA256Hash hash();
    public PublicAddress from();
    public PublicAddress to();

    // The rest of a transaction's signed content. These were readable only through a
    // (TransactionImpl) downcast — 36 of them in production code, every one a pure read, three of
    // them in lib-persistence reaching down to lib-core's implementation class. Each is already on
    // the sole implementation; declaring them here is purely additive.
    public TransactionAmount amount();
    public TransactionAmount fee();
    public boolean isTransactionFee();
    public long timestamp();
    public int chainId();
    public long nonce();
    public PublicKey signingKey();
    public TransactionSignature signature();
    public rhizome.crypto.SignatureScheme scheme();
    public byte[] pqCommitment();
    public TransactionKind kind();
    public byte[] data();
    public long gasLimit();
    public long gasPrice();

    /**
     * Get instance of the serializer
     * @return
     */
    static TransactionSerializer serializer(){
        return TransactionSerializer.instance;
    }

    /**
     * Serializes the Transaction
     */
    static class TransactionSerializer {

        static final String TO = "to";
        static final String AMOUNT = "amount";
        static final String TIMESTAMP = "timestamp";
        static final String FEE = "fee";
        static final String TXID = "txid";
        static final String FROM = "from";
        static final String SIGNING_KEY = "signingKey";
        static final String SIGNATURE = "signature";
        static final String CHAIN_ID = "chainId";
        static final String NONCE = "accountNonce";
        static final String KIND = "kind";
        static final String DATA = "data";
        static final String GAS_LIMIT = "gasLimit";
        static final String GAS_PRICE = "gasPrice";
        static final String SIG_SCHEME = "sigScheme";
        static final String PQ_COMMITMENT = "pqCommitment";

        /** ASCII digits only: {@code Long.parseLong} alone would accept "+1" and non-ASCII digits. */
        private static final java.util.regex.Pattern DECIMAL = java.util.regex.Pattern.compile("[0-9]+");

        // Pre-encoded "name": keys for the JsonSink writer (see JsonSink's class Javadoc for why
        // these are built once per call site rather than encoded per response). Names mirror the
        // String constants above field-for-field, so NONCE's key stays "accountNonce".
        static final Key K_TO = Key.of(TO);
        static final Key K_AMOUNT = Key.of(AMOUNT);
        static final Key K_TIMESTAMP = Key.of(TIMESTAMP);
        static final Key K_FEE = Key.of(FEE);
        static final Key K_TXID = Key.of(TXID);
        static final Key K_FROM = Key.of(FROM);
        static final Key K_SIGNING_KEY = Key.of(SIGNING_KEY);
        static final Key K_SIGNATURE = Key.of(SIGNATURE);
        static final Key K_CHAIN_ID = Key.of(CHAIN_ID);
        static final Key K_NONCE = Key.of(NONCE);
        static final Key K_KIND = Key.of(KIND);
        static final Key K_DATA = Key.of(DATA);
        static final Key K_GAS_LIMIT = Key.of(GAS_LIMIT);
        static final Key K_GAS_PRICE = Key.of(GAS_PRICE);
        static final Key K_SIG_SCHEME = Key.of(SIG_SCHEME);
        static final Key K_PQ_COMMITMENT = Key.of(PQ_COMMITMENT);

        static TransactionSerializer instance = new TransactionSerializer();

        public TransactionDto serialize(Transaction transaction) {
            var transactionImpl = (TransactionImpl) transaction;
            return new TransactionDto(
                transactionImpl.scheme(),
                transactionImpl.signature(),
                transactionImpl.signingKey(),
                transactionImpl.pqCommitment(),
                transactionImpl.timestamp(),
                transactionImpl.to(),
                transactionImpl.amount().amount(),
                transactionImpl.fee().amount(),
                transactionImpl.isTransactionFee(),
                transactionImpl.chainId(),
                transactionImpl.nonce(),
                transactionImpl.kind().code(),
                transactionImpl.gasLimit(),
                transactionImpl.gasPrice(),
                transactionImpl.data()
            );
        }

        public Transaction deserialize(TransactionDto transactionDto) {
            return TransactionImpl.builder()
                // `from` is derived, never read off the wire: under scheme agility it is the only
                // field that binds the public key, the scheme and the post-quantum commitment
                // together, so deriving it here makes a binary-decoded transaction consistent by
                // construction (the JSON path reads `from` and is checked by senderBindingValid).
                .from(transactionDto.isTransactionFee ? PublicAddress.empty()
                    : PublicAddress.of(transactionDto.signingKey, transactionDto.scheme, transactionDto.pqCommitment))
                .scheme(transactionDto.scheme)
                .pqCommitment(transactionDto.pqCommitment)
                .to(transactionDto.to)
                .amount(new TransactionAmount(transactionDto.amount))
                .isTransactionFee(transactionDto.isTransactionFee)
                .timestamp(transactionDto.timestamp)
                .fee(new TransactionAmount(transactionDto.fee))
                .chainId(transactionDto.chainId)
                .nonce(transactionDto.nonce)
                .signingKey(transactionDto.signingKey)
                .signature(transactionDto.signature)
                .kind(rhizome.core.transaction.TransactionKind.fromCode(transactionDto.kind))
                .gasLimit(transactionDto.gasLimit)
                .gasPrice(transactionDto.gasPrice)
                .data(transactionDto.data)
                .build();
        }
    
        public JSONObject toJson(Transaction transaction) {
            var transactionImpl = (TransactionImpl) transaction;    
            JSONObject result = new JSONObject();
            result.put(TO, transactionImpl.to().toHexString());
            result.put(AMOUNT, transactionImpl.amount().amount());
            result.put(TIMESTAMP, Long.toString(transactionImpl.timestamp()));
            result.put(FEE, transactionImpl.fee().amount());
            result.put(CHAIN_ID, transactionImpl.chainId());
            result.put(NONCE, transactionImpl.nonce());

            if (transactionImpl.kind().hasPayload()) {
                result.put(KIND, transactionImpl.kind().name());
                result.put(GAS_LIMIT, transactionImpl.gasLimit());
                // Decimal string like timestamp: nothing bounds a price below 2^53 (gasLimit 0 makes
                // any price affordable), and a JS Number would silently round it.
                result.put(GAS_PRICE, Long.toString(transactionImpl.gasPrice()));
                result.put(DATA, rhizome.core.common.Utils.bytesToHex(transactionImpl.data()));
            }

            if (!transactionImpl.isTransactionFee()) {
                result.put(TXID, transactionImpl.hashContents().toHexString());
                result.put(FROM, transactionImpl.from().toHexString());
                result.put(SIGNING_KEY, transactionImpl.signingKey().toHexString());
                result.put(SIGNATURE, transactionImpl.signature().toHexString());
                // Emitted only when non-default, so the JSON of an ordinary Ed25519 transaction is
                // byte-for-byte what it was before scheme agility existed and no API consumer
                // (dashboard, explorer, wallet CLI) has to learn a new field to keep working.
                if (transactionImpl.scheme() != rhizome.crypto.SignatureScheme.ED25519) {
                    result.put(SIG_SCHEME, transactionImpl.scheme().name());
                    result.put(PQ_COMMITMENT,
                        rhizome.core.common.Utils.bytesToHex(transactionImpl.pqCommitment()));
                }
            } else {
                result.put(TXID, transactionImpl.hashContents().toHexString());
                result.put(FROM, "");
            }

            return result;
        }

        /**
         * Same field set, types and conditions as {@link #toJson(Transaction)} above, written
         * directly into {@code sink} instead of building an {@code org.json} tree — see
         * {@code JsonWriterEquivalenceTest} for the byte-level equivalence proof.
         */
        public void writeJsonBody(JsonSink sink, Transaction transaction) {
            var transactionImpl = (TransactionImpl) transaction;
            sink.hexUpper(K_TO, transactionImpl.to().toBytes());
            sink.field(K_AMOUNT, transactionImpl.amount().amount());
            sink.fieldLongAsString(K_TIMESTAMP, transactionImpl.timestamp());
            sink.field(K_FEE, transactionImpl.fee().amount());
            sink.field(K_CHAIN_ID, transactionImpl.chainId());
            sink.field(K_NONCE, transactionImpl.nonce());

            if (transactionImpl.kind().hasPayload()) {
                sink.field(K_KIND, transactionImpl.kind().name());
                sink.field(K_GAS_LIMIT, transactionImpl.gasLimit());
                sink.fieldLongAsString(K_GAS_PRICE, transactionImpl.gasPrice());
                sink.hexUpper(K_DATA, transactionImpl.data());
            }

            if (!transactionImpl.isTransactionFee()) {
                sink.hexUpper(K_TXID, transactionImpl.hashContents().toBytes());
                sink.hexUpper(K_FROM, transactionImpl.from().toBytes());
                // PublicKey.toHexString() returns "" when no key is present (the unsigned
                // BOX_COLLECT minted by BlockAssembler) rather than hex of the zero-filled
                // encoding toBytes() falls back to — the two disagree in that one case, so
                // toBytes() cannot be fed to hexUpper() unconditionally here.
                if (transactionImpl.signingKey().isPresent()) {
                    sink.hexUpper(K_SIGNING_KEY, transactionImpl.signingKey().toBytes());
                } else {
                    sink.field(K_SIGNING_KEY, "");
                }
                sink.hexUpper(K_SIGNATURE, transactionImpl.signature().toBytes());
                // Emitted only when non-default, so the JSON of an ordinary Ed25519 transaction is
                // byte-for-byte what it was before scheme agility existed and no API consumer
                // (dashboard, explorer, wallet CLI) has to learn a new field to keep working.
                if (transactionImpl.scheme() != rhizome.crypto.SignatureScheme.ED25519) {
                    sink.field(K_SIG_SCHEME, transactionImpl.scheme().name());
                    sink.hexUpper(K_PQ_COMMITMENT, transactionImpl.pqCommitment());
                }
            } else {
                sink.hexUpper(K_TXID, transactionImpl.hashContents().toBytes());
                sink.field(K_FROM, "");
            }
        }

        public Transaction fromJson(JSONObject json) {
            var builder = TransactionImpl.builder()
                .timestamp(quantity(json, TIMESTAMP, true, Long.MAX_VALUE))
                .fee(new TransactionAmount(quantity(json, FEE, true, Long.MAX_VALUE)))
                .chainId((int) quantity(json, CHAIN_ID, false, Integer.MAX_VALUE))
                .nonce(quantity(json, NONCE, false, Long.MAX_VALUE))
                .to(PublicAddress.of(json.getString(TO)));

            var kind = rhizome.core.transaction.TransactionKind.TRANSFER;
            if (json.has(KIND)) {
                // Cheapest first: the kind, the gas fields and the raw payload string are judged
                // before the payload (up to 128 KiB of hex) is decoded, so a body that is going to
                // be refused costs no allocation.
                kind = rhizome.core.transaction.TransactionKind.valueOf(json.getString(KIND));
                long gasLimit = quantity(json, GAS_LIMIT, false, Long.MAX_VALUE);
                long gasPrice = quantity(json, GAS_PRICE, false, Long.MAX_VALUE);
                String hex = json.optString(DATA, "");
                // Canonicality parity with the wire: a transfer's wire form and signed preimage hold
                // no data or gas, so a JSON body that names the kind and adds them smuggles unsigned
                // bytes the pool would retain (a third party can graft them onto someone else's
                // signed transfer without breaking its signature). Zero values are what an absent
                // field decodes to, so only a payload is refused.
                if (!kind.hasPayload() && (!hex.isEmpty() || gasLimit != 0 || gasPrice != 0)) {
                    throw new IllegalArgumentException("a " + kind + " carries no data or gas: data "
                        + hex.length() + " hex digits, gasLimit " + gasLimit + ", gasPrice " + gasPrice);
                }
                // Canonicality parity with TransactionDto.readFrom (audit F5): the payload cap the
                // binary codec enforces on the wire must hold on the JSON path too, so a JSON-sourced
                // transaction cannot smuggle a payload a binary peer would have rejected. Two hex
                // digits per byte, so the cap is exact on the string before it is decoded.
                if (hex.length() > 2 * TransactionDto.MAX_DATA) {
                    throw new IllegalArgumentException(
                        "contract data length out of range: " + hex.length() / 2);
                }
                byte[] data = rhizome.core.common.Utils.hexStringToByteArray(hex);
                builder.kind(kind)
                    .gasLimit(gasLimit)
                    .gasPrice(gasPrice)
                    .data(data);
            }

        
            if (json.getString("from").isEmpty()) {
                builder.amount(new TransactionAmount(quantity(json, AMOUNT, true, Long.MAX_VALUE)))
                    .isTransactionFee(true);
            } else {
                // Scheme agility on the JSON path, with the same canonicality parity the payload cap
                // gets (audit F5): an absent field means Ed25519, an unknown scheme name is rejected
                // rather than defaulted, and the commitment width must match the scheme — otherwise a
                // JSON-sourced transaction could name a shape a binary peer would have refused.
                rhizome.crypto.SignatureScheme scheme = json.has(SIG_SCHEME)
                    ? parseScheme(json.getString(SIG_SCHEME))
                    : rhizome.crypto.SignatureScheme.ED25519;
                byte[] commitment = rhizome.core.common.Utils.hexStringToByteArray(
                    json.optString(PQ_COMMITMENT, ""));
                if (commitment.length != scheme.commitmentBytes()) {
                    throw new IllegalArgumentException(scheme + " requires a "
                        + scheme.commitmentBytes() + "-byte post-quantum commitment, got " + commitment.length);
                }
                // Same rule as TransactionDto.readFrom: rent collection is self-authorized, so a
                // non-default scheme (and the commitment it carries) is pure wire malleability.
                if (kind == rhizome.core.transaction.TransactionKind.BOX_COLLECT
                        && scheme != rhizome.crypto.SignatureScheme.ED25519) {
                    throw new IllegalArgumentException("self-authorized transaction must use "
                        + rhizome.crypto.SignatureScheme.ED25519 + ", got " + scheme);
                }
                builder.from(PublicAddress.of(json.getString(FROM)))
                    .signature(TransactionSignature.of(json.getString(SIGNATURE)))
                    .amount(new TransactionAmount(quantity(json, AMOUNT, true, Long.MAX_VALUE)))
                    .isTransactionFee(false)
                    .scheme(scheme)
                    .pqCommitment(commitment)
                    .signingKey(PublicKey.of(json.getString(SIGNING_KEY)));
            }
            
            return builder.build();
        }

        /**
         * Reads one quantity strictly: a JSON integer or a decimal string, in {@code [0, max]}, and
         * nothing else. org.json's {@code getLong}/{@code optLong} would wrap a decimal above
         * {@code Long.MAX_VALUE} (a {@code BigInteger} narrowed by {@code longValue()}) and read a
         * non-numeric string as the default, so the node would load a value other than the one the
         * sender signed. {@code String.valueOf} renders every integer type as its plain decimal, and
         * a float, boolean, null, array or object never renders as plain digits, so one digit check
         * refuses them all (a signed value too: no quantity here is negative). An absent optional
         * key is zero; an absent required key is the usual {@code JSONException}.
         */
        private static long quantity(JSONObject json, String key, boolean required, long max) {
            Object raw = required ? json.get(key) : json.opt(key);
            if (raw == null) {
                return 0;
            }
            String text = String.valueOf(raw);
            if (!DECIMAL.matcher(text).matches()) {
                throw new IllegalArgumentException(key + " must be a non-negative integer, a JSON number or a decimal string");
            }
            long value;
            try {
                value = Long.parseLong(text); // all digits, so this only fails past Long.MAX_VALUE
            } catch (NumberFormatException overflow) {
                throw new IllegalArgumentException(key + " out of range, at most " + max, overflow);
            }
            if (value > max) {
                throw new IllegalArgumentException(key + " out of range, at most " + max);
            }
            return value;
        }

        /**
         * Resolves a scheme name from JSON, failing closed on anything unrecognised.
         * {@code valueOf} would throw {@link IllegalArgumentException} anyway; this wraps it so the
         * message names the offending value the way the binary decoder's does.
         */
        private static rhizome.crypto.SignatureScheme parseScheme(String name) {
            try {
                return rhizome.crypto.SignatureScheme.valueOf(name);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("unknown signature scheme: " + name, e);
            }
        }
    }
}
