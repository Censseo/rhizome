package rhizome.wallet;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import rhizome.core.blockchain.Contracts;
import rhizome.core.common.Constants;
import rhizome.core.common.Helpers;
import rhizome.core.common.Utils;
import rhizome.core.blockchain.NetworkParameters;
import rhizome.core.token.TokenId;
import rhizome.core.ledger.PublicAddress;
import rhizome.core.transaction.Transaction;
import rhizome.core.transaction.TransactionAmount;
import rhizome.core.transaction.TransactionKind;

/**
 * Command-line wallet.
 *
 * <pre>
 *   keygen  &lt;keyfile&gt;                              generate a key pair, print the address
 *   address &lt;keyfile&gt;                              print the address of a key file
 *   balance &lt;nodeUrl&gt; &lt;address&gt;                    query a wallet's balance and next nonce
 *   send    &lt;nodeUrl&gt; &lt;keyfile&gt; &lt;to&gt; &lt;amount&gt; [fee]  build, sign and submit a transfer (amounts in RHZ)
 *
 * Flags on every command that signs:
 *   --passphrase-file &lt;path&gt;   key-file passphrase from a file (else console prompt, else
 *                               RHIZOME_WALLET_PASSPHRASE — last resort, visible in /proc/&lt;pid&gt;/environ)
 *   --expect-chain-id &lt;n&gt;      abort if the node reports a different chainId (or set
 *                               RHIZOME_EXPECT_CHAIN_ID); overrides the TOFU pin, rewriting the
 *                               key file only if the pin is missing, unsealed or another chain's
 *   --plaintext                 keygen only: permit an UNENCRYPTED key file in non-interactive
 *                               mode (or set RHIZOME_WALLET_PLAINTEXT=true)
 *   --overwrite                 keygen only: overwrite an EXISTING key file (the old key is
 *                               destroyed)
 *   --force                     send to a recipient address with an invalid checksum anyway
 *   --api-token &lt;token&gt;           bearer token for a node gated by RHIZOME_API_TOKEN (or set
 *                               RHIZOME_API_TOKEN); never sent in cleartext to a non-loopback host
 *
 * First use of a key file requires {@code --network <name>} or {@code --expect-chain-id <n>}; the
 * node's own /info answer is never trusted to establish the pin. Also: {@code --nonce <n>},
 * {@code --cross-check <url>}, {@code --api-token-file <path>}.
 *
 * Chain-id pinning (trust on first use, once the operator named the network): the first send/deploy/call/... records the node's
 * chainId and URL in the key file; any later node reporting a different chainId aborts the
 * command, so a hostile node cannot replay your signature onto another chain (audit F2). On an
 * encrypted key file the pin is sealed INSIDE the encrypted payload — writing it requires the
 * passphrase, so it cannot be forged with mere file write access. Read-only commands
 * (balance, *-show, *-list, call-readonly) never touch the pin.
 * </pre>
 */
public final class WalletCli {

    private WalletCli() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            usage();
            System.exit(2);
        }
        System.exit(run(args));
    }

    /**
     * One invocation to its exit code, failures reported as a line on stderr. Package-visible so a
     * test can drive the error paths without forking a process.
     */
    static int run(String[] args) throws Exception {
        int code;
        boolean debug = false;
        try {
            // The wallet's own switches are read up front, like the node's: a malformed one stops
            // the command before anything runs, and the debug switch is known for the error path.
            debug = envSwitch("RHIZOME_WALLET_DEBUG");
            envSwitch("RHIZOME_WALLET_PLAINTEXT");
            code = dispatch(args);
        } catch (ChainIdMismatchException e) {
            // A node (or an explicit expectation) the key file is not pinned to: the signature
            // could be replayed onto another chain, so the command refuses and exits 1.
            System.err.println("ERROR: " + NodeHttpClient.printable(e.getMessage()));
            code = 1;
        } catch (IllegalArgumentException | java.io.IOException | WalletClient.WalletException e) {
            // Bad CLI input and unreachable/hostile nodes are ordinary outcomes, not crashes: a
            // raw stack trace buries the one line that matters (audit INF-7). Nothing sensitive
            // rides in these messages — amounts, addresses and paths only, never the passphrase
            // or the seed — and RHIZOME_WALLET_DEBUG=true restores the full trace for diagnosis.
            String message = e.getMessage() == null ? e.toString() : e.getMessage();
            System.err.println("error: " + NodeHttpClient.printable(message));
            if (debug) {
                e.printStackTrace();
            }
            code = 2;
        }
        // main is the ONLY site that calls System.exit: every command reports its outcome as a
        // returned code, so the exit plumbing is testable without forking a process.
        return code;
    }

    @FunctionalInterface
    private interface Handler {
        int run(String[] args) throws Exception;
    }

    /**
     * The consensus parameters the CLI's pre-flight bounds are read from, so a rule the node
     * enforces has ONE definition rather than a copy here kept in step by a comment.
     *
     * <p>Any network instance serves, because every bound taken from it is network-invariant:
     * {@code maxTxGas} and the three mint-metadata limits are identical across mainnet, testnet
     * and devnet. That has to be true for a single instance to be sound, so it is not assumed —
     * {@code WalletCliProtocolBoundsTest} asserts it over all three, and fails the build if a
     * future network diverges. At that point these bounds stop being constants and the CLI has to
     * learn which network it is talking to; the test is what forces that conversation instead of
     * letting the wallet quietly refuse transactions the node would have accepted.
     *
     * <p>The bounds are checked BEFORE any network call by design (a checksum typo should not
     * cost a passphrase prompt and a scrypt round), which is why they cannot simply be fetched
     * from the node being addressed.
     */
    private static final NetworkParameters PROTOCOL = NetworkParameters.cleanMainnet();

    /**
     * The one place a command name is bound to its handler — a table, not a switch, so the
     * binding is data and every command is reachable from its name in exactly one line. Each
     * handler starts with its own arity gate (before any network I/O) and returns its exit
     * code; {@code WalletCliDispatchTest} pins both properties offline.
     */
    private static final Map<String, Handler> COMMANDS = Map.ofEntries(
        Map.entry("keygen", WalletCli::keygen),
        Map.entry("address", WalletCli::address),
        Map.entry("balance", WalletCli::balance),
        Map.entry("send", WalletCli::send),
        Map.entry("deploy", WalletCli::deploy),
        Map.entry("call", WalletCli::call),
        Map.entry("box-create", WalletCli::boxCreate),
        Map.entry("box-update", WalletCli::boxUpdate),
        Map.entry("box-spend", WalletCli::boxSpend),
        Map.entry("box-show", WalletCli::boxShow),
        Map.entry("box-list", WalletCli::boxList),
        Map.entry("call-readonly", WalletCli::callReadonly),
        Map.entry("token-mint", WalletCli::tokenMint),
        Map.entry("token-transfer", WalletCli::tokenTransfer),
        Map.entry("token-burn", WalletCli::tokenBurn),
        Map.entry("token-show", WalletCli::tokenShow),
        Map.entry("token-balance", WalletCli::tokenBalance),
        Map.entry("token-list", WalletCli::tokenList)
    );

    /**
     * Dispatches one CLI invocation to its handler. Returns the process exit code; the handler's
     * outcome (0, or 1 when a submitted transaction did not report SUCCESS) is the return value,
     * never a {@code System.exit} inside the command body. Package-visible for testing (same
     * pattern as {@link #gasParam}).
     */
    static int dispatch(String[] args) throws Exception {
        Handler handler = COMMANDS.get(args[0]);
        if (handler == null) {
            System.err.println("Unknown command: " + args[0]);
            usage();
            return 2;
        }
        return handler.run(args);
    }

    /** Prints the node's verdict and returns the command's exit code: 0 for SUCCESS, 1 otherwise. */
    private static int reportStatus(String status) {
        System.out.println("status: " + status);
        if ("BALANCE_TOO_LOW".equals(status)) {
            System.err.println("hint: amount and fee are in RHZ (1 RHZ = 10000 base units); "
                + "`balance` shows the balance in both");
        }
        return "SUCCESS".equals(status) ? 0 : 1;
    }

    /** Prints a read-only answer and returns 0 for a 2xx status, 1 otherwise, so a script sees a refusal. */
    private static int printReply(NodeHttpClient.Reply reply) {
        System.out.println(reply.body());
        return reply.ok() ? 0 : 1;
    }

    private static int keygen(String[] args) throws Exception {
        require(args, 2, "keygen <keyfile> [--passphrase-file <path>] [--plaintext] [--overwrite]");
        Wallet wallet = Wallet.create();
        // Existing key files are refused unless --overwrite is given: re-running keygen on a live
        // path would silently destroy a spendable private key. The flag is deliberately NOT
        // --force (which send uses for checksum bypass) so a reflex --force never destroys a key.
        wallet.save(Path.of(args[1]), keygenPassphrase(args), hasFlag(args, "--plaintext"),
            hasFlag(args, "--overwrite"));
        System.out.println("Created wallet " + args[1]);
        System.out.println("Address: " + wallet.address().toHexString());
        return 0;
    }

    private static int address(String[] args) throws Exception {
        require(args, 2, "address <keyfile> [--passphrase-file <path>]");
        System.out.println(Wallet.load(Path.of(args[1]), passphraseFromFlag(args)).address().toHexString());
        return 0;
    }

    private static int balance(String[] args) {
        require(args, 3, "balance <nodeUrl> <address>");
        warnIfInsecureNodeUrl(args[1]);
        var info = walletClient(args).walletInfo(PublicAddress.of(args[2]));
        System.out.printf("balance: %s RHZ (%d base units)%n",
            Helpers.toRHZ(info.balance()), info.balance());
        System.out.println("nextNonce: " + info.nextNonce());
        return 0;
    }

    private static int send(String[] args) throws Exception {
        require(args, 5, "send <nodeUrl> <keyfile> <to> <amount> [fee] [--network <name>|--expect-chain-id <n>] [--nonce <n>] [--cross-check <url>] [--passphrase-file <path>]");
        warnIfInsecureNodeUrl(args[1]);
        WalletClient client = walletClient(args);
        Wallet wallet = Wallet.load(Path.of(args[2]), passphraseFromFlag(args));
        PublicAddress to = checkedRecipient(args[3], args);
        TransactionAmount amount = new TransactionAmount(rhzBaseUnits(args[4]));
        TransactionAmount fee = args.length >= 6 && !args[5].startsWith("--")
            ? new TransactionAmount(rhzBaseUnits(args[5])) : new TransactionAmount(0);
        echoRhz("amount", amount.amount());
        echoFee(client, args, fee.amount());

        int chainId = verifiedChainId(client, args, wallet);
        long nonce = nonceFor(client, wallet, args);
        Transaction tx = wallet.signedSend(to, amount, fee, chainId, nonce, System.currentTimeMillis());

        String status = client.submit(tx);
        System.out.println("txid: " + tx.hashContents().toHexString());
        return reportStatus(status);
    }

    /**
     * The nonce to sign with. The node supplies it, so a hostile node can answer real+1, withhold
     * the signed transaction and report failure; the user then resends at the real nonce and the
     * withheld one pays a second time once it lands. Mitigations that need no consensus change:
     * {@code --cross-check <url>} refuses when a second node disagrees, {@code --nonce <n>} lets a
     * retry re-sign at the SAME nonce (so the two transactions replace rather than add), and the
     * nonce is always printed with the notice that the transaction stays valid until it is consumed.
     */
    private static long nonceFor(WalletClient client, Wallet wallet, String[] args) {
        String override = flag(args, "--nonce");
        long nonce;
        if (override != null) {
            nonce = parseNonce(override);
        } else {
            nonce = client.walletInfo(wallet.address()).nextNonce();
            String other = flag(args, "--cross-check");
            if (other != null) {
                // No bearer token: the second node is not the operator's, and the token gates the
                // operator's own node. Nothing here names a token for it.
                long second = new WalletClient(other).walletInfo(wallet.address()).nextNonce();
                checkNoncesAgree(nonce, second);
            }
        }
        System.err.println("nonce: " + nonce + " — the signed transaction stays valid until this nonce "
            + "is consumed on chain; if submission fails or is unconfirmed, retry with --nonce "
            + nonce + " (replaces, never duplicates).");
        return nonce;
    }

    static long parseNonce(String text) {
        try {
            long n = Long.parseLong(text.trim());
            if (n >= 0) {
                return n;
            }
        } catch (NumberFormatException e) {
            // fall through to the shared message
        }
        throw new IllegalArgumentException("invalid nonce: " + text);
    }

    static void checkNoncesAgree(long primary, long second) {
        if (primary != second) {
            throw new IllegalArgumentException("nodes disagree on the nonce (" + primary + " vs "
                + second + " from --cross-check); refusing to sign.");
        }
    }

    private static final long DEFAULT_GAS_LIMIT = 5_000_000L;
    private static final long DEFAULT_GAS_PRICE = 1L;
    /** Protocol ceiling on one transaction's gas: the node rejects anything above it, so the CLI
     *  fails fast instead of signing a doomed transaction. Read from the parameters, not copied
     *  (see {@link #PROTOCOL}). */
    private static final long MAX_GAS_LIMIT = PROTOCOL.maxTxGas();
    /** Sanity ceiling on the gas price in base units: bounded so {@code gasLimit × gasPrice}
     *  can never overflow the long arithmetic the fee check uses. */
    private static final long MAX_GAS_PRICE = 100_000_000_000L;

    /**
     * Parses a gasLimit/gasPrice CLI argument, failing fast with a clear message on a
     * non-numeric, non-positive or absurd value (audit): a negative or overflowing gas value
     * used to be SIGNED here and only rejected by the node after submission. The bounds mirror
     * the protocol's (maxTxGas; overflow-safe fee product), like {@link #rhzBaseUnits} mirrors
     * the amount rules. Package-visible for testing (same pattern as {@link #decideChainId}).
     */
    static long gasParam(String text, String name, long max) {
        final long value;
        try {
            value = Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid " + name + ": " + text);
        }
        if (value <= 0 || value > max) {
            throw new IllegalArgumentException("invalid " + name + ": " + text
                + " (must be between 1 and " + max + ")");
        }
        return value;
    }

    /**
     * Parses the optional trailing {@code [gasLimit] [gasPrice]} positionals starting at
     * {@code firstGasIndex}, applying the defaults for any not present. Only the contiguous
     * token prefix PRECEDING the first flag token ({@code --...}) is considered: everything
     * from the first {@code --*} on belongs to the flags, so a flag's VALUE can never be
     * swallowed as a positional — {@code deploy u k w --expect-chain-id 7} must not read
     * {@code gasPrice=7}, and {@code ... --passphrase-file p} must not fail with
     * "invalid gasPrice: p" (audit: flag values leaking into gas positionals).
     * Package-visible for testing (same pattern as {@link #gasParam}).
     */
    static long[] gasParams(String[] args, int firstGasIndex) {
        int positionals = args.length;
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("--")) {
                positionals = i;
                break;
            }
        }
        long gasLimit = positionals > firstGasIndex
            ? gasParam(args[firstGasIndex], "gasLimit", MAX_GAS_LIMIT) : DEFAULT_GAS_LIMIT;
        long gasPrice = positionals > firstGasIndex + 1
            ? gasParam(args[firstGasIndex + 1], "gasPrice", MAX_GAS_PRICE) : DEFAULT_GAS_PRICE;
        return new long[] {gasLimit, gasPrice};
    }

    private static int deploy(String[] args) throws Exception {
        require(args, 4, "deploy <nodeUrl> <keyfile> <wasmfile> [gasLimit] [gasPrice] [--network <name>|--expect-chain-id <n>] [--nonce <n>] [--cross-check <url>] [--passphrase-file <path>]");
        warnIfInsecureNodeUrl(args[1]);
        WalletClient client = walletClient(args);
        Wallet wallet = Wallet.load(Path.of(args[2]), passphraseFromFlag(args));
        byte[] code = Files.readAllBytes(Path.of(args[3]));
        long[] gas = gasParams(args, 4);
        long gasLimit = gas[0];
        long gasPrice = gas[1];

        long nonce = nonceFor(client, wallet, args);
        Transaction tx = wallet.signedContract(TransactionKind.DEPLOY, PublicAddress.empty(),
            code, 0, gasLimit, gasPrice, verifiedChainId(client, args, wallet), nonce, System.currentTimeMillis());
        String status = client.submit(tx);
        System.out.println("contract: " + Contracts.deriveAddress(wallet.address(), nonce).toHexString());
        return reportStatus(status);
    }

    private static int call(String[] args) throws Exception {
        require(args, 5, "call <nodeUrl> <keyfile> <contract> <hexInput> [gasLimit] [gasPrice] [--network <name>|--expect-chain-id <n>] [--nonce <n>] [--cross-check <url>] [--passphrase-file <path>]");
        warnIfInsecureNodeUrl(args[1]);
        WalletClient client = walletClient(args);
        Wallet wallet = Wallet.load(Path.of(args[2]), passphraseFromFlag(args));
        PublicAddress contract = PublicAddress.of(args[3]);
        byte[] input = args[4].isEmpty() ? new byte[0] : Utils.hexStringToByteArray(args[4]);
        long[] gas = gasParams(args, 5);
        long gasLimit = gas[0];
        long gasPrice = gas[1];

        long nonce = nonceFor(client, wallet, args);
        Transaction tx = wallet.signedContract(TransactionKind.CALL, contract,
            input, 0, gasLimit, gasPrice, verifiedChainId(client, args, wallet), nonce, System.currentTimeMillis());
        String status = client.submit(tx);
        System.out.println("txid: " + tx.hashContents().toHexString());
        return reportStatus(status);
    }

    // ---- data boxes ----

    private static int boxCreate(String[] args) throws Exception {
        require(args, 4, "box-create <nodeUrl> <keyfile> <value> [--owner <addr>] [--fee <fee>] [--reg <type>:<val>]... [--network <name>|--expect-chain-id <n>] [--nonce <n>] [--cross-check <url>] [--passphrase-file <path>]");
        warnIfInsecureNodeUrl(args[1]);
        WalletClient client = walletClient(args);
        Wallet wallet = Wallet.load(Path.of(args[2]), passphraseFromFlag(args));
        long value = rhzBaseUnits(args[3]);
        long fee = flagRhz(args, "--fee");
        PublicAddress owner = flag(args, "--owner") != null
            ? checkedRecipient(flag(args, "--owner"), args) : wallet.address();
        byte[] data = rhizome.core.box.BoxPayload.encodeCreate(parseRegisters(args));
        echoRhz("value", value);
        echoFee(client, args, fee);

        long nonce = nonceFor(client, wallet, args);
        var tx = wallet.signedBox(TransactionKind.BOX_CREATE, owner, data, value, fee,
            verifiedChainId(client, args, wallet), nonce, System.currentTimeMillis());
        String status = client.submit(tx);
        System.out.println("box: " + Utils.bytesToHex(rhizome.core.box.Box.deriveId(wallet.address(), nonce)));
        return reportStatus(status);
    }

    private static int boxUpdate(String[] args) throws Exception {
        require(args, 4, "box-update <nodeUrl> <keyfile> <boxId> [--topup <amt>] [--fee <fee>] [--reg <type>:<val>]... [--network <name>|--expect-chain-id <n>] [--nonce <n>] [--cross-check <url>] [--passphrase-file <path>]");
        warnIfInsecureNodeUrl(args[1]);
        WalletClient client = walletClient(args);
        Wallet wallet = Wallet.load(Path.of(args[2]), passphraseFromFlag(args));
        byte[] boxId = idBytes(args[3], "boxId");
        long topup = flagRhz(args, "--topup");
        long fee = flagRhz(args, "--fee");
        byte[] data = rhizome.core.box.BoxPayload.encodeUpdate(boxId, parseRegisters(args));
        echoRhz("topup", topup);
        echoFee(client, args, fee);

        long nonce = nonceFor(client, wallet, args);
        var tx = wallet.signedBox(TransactionKind.BOX_UPDATE, wallet.address(), data, topup, fee,
            verifiedChainId(client, args, wallet), nonce, System.currentTimeMillis());
        String status = client.submit(tx);
        System.out.println("box: " + args[3]);
        return reportStatus(status);
    }

    private static int boxSpend(String[] args) throws Exception {
        require(args, 4, "box-spend <nodeUrl> <keyfile> <boxId> [--fee <fee>] [--network <name>|--expect-chain-id <n>] [--nonce <n>] [--cross-check <url>] [--passphrase-file <path>]");
        warnIfInsecureNodeUrl(args[1]);
        WalletClient client = walletClient(args);
        Wallet wallet = Wallet.load(Path.of(args[2]), passphraseFromFlag(args));
        byte[] boxId = idBytes(args[3], "boxId");
        long fee = flagRhz(args, "--fee");
        byte[] data = rhizome.core.box.BoxPayload.encodeTarget(boxId);
        echoFee(client, args, fee);

        long nonce = nonceFor(client, wallet, args);
        var tx = wallet.signedBox(TransactionKind.BOX_SPEND, wallet.address(), data, 0, fee,
            verifiedChainId(client, args, wallet), nonce, System.currentTimeMillis());
        String status = client.submit(tx);
        System.out.println("box: " + args[3]);
        return reportStatus(status);
    }

    private static int boxShow(String[] args) {
        require(args, 3, "box-show <nodeUrl> <boxId>");
        warnIfInsecureNodeUrl(args[1]);
        return printReply(walletClient(args).box(hexId(args[2], "boxId")));
    }

    private static int boxList(String[] args) {
        require(args, 3, "box-list <nodeUrl> <ownerAddr>");
        warnIfInsecureNodeUrl(args[1]);
        return printReply(walletClient(args).boxesByOwner(PublicAddress.of(args[2])));
    }

    private static int callReadonly(String[] args) {
        require(args, 4, "call-readonly <nodeUrl> <contract> <hexInput>");
        warnIfInsecureNodeUrl(args[1]);
        byte[] input = args[3].isEmpty() ? new byte[0] : Utils.hexStringToByteArray(args[3]);
        return printReply(walletClient(args).callReadonly(PublicAddress.of(args[2]), input));
    }

    // ---- native tokens ----

    private static int tokenMint(String[] args) throws Exception {
        require(args, 7, "token-mint <nodeUrl> <keyfile> <symbol> <name> <amount> <decimals> [--fee <fee>] [--network <name>|--expect-chain-id <n>] [--nonce <n>] [--cross-check <url>] [--passphrase-file <path>]");
        warnIfInsecureNodeUrl(args[1]);
        WalletClient client = walletClient(args);
        Wallet wallet = Wallet.load(Path.of(args[2]), passphraseFromFlag(args));
        String symbol = tokenText(args[3], "symbol", MAX_TOKEN_SYMBOL_BYTES);
        String name = tokenText(args[4], "name", MAX_TOKEN_NAME_BYTES);
        long amount = tokenAmount(args[5]);
        int decimals = tokenDecimals(args[6]);
        long fee = flagRhz(args, "--fee");
        byte[] data = rhizome.core.token.TokenPayload.encodeMint(amount, decimals, symbol, name);
        System.err.println("mint: " + amount + " units of " + symbol
            + " (" + name + "), " + decimals + " decimals");
        echoFee(client, args, fee);

        long nonce = nonceFor(client, wallet, args);
        var tx = wallet.signedToken(TransactionKind.TOKEN_MINT, wallet.address(), data, fee,
            verifiedChainId(client, args, wallet), nonce, System.currentTimeMillis());
        String status = client.submit(tx);
        System.out.println("token: " + rhizome.core.token.TokenMeta.deriveId(wallet.address(), nonce));
        return reportStatus(status);
    }

    private static int tokenTransfer(String[] args) throws Exception {
        require(args, 6, "token-transfer <nodeUrl> <keyfile> <tokenId> <to> <amount> [--fee <fee>] [--network <name>|--expect-chain-id <n>] [--nonce <n>] [--cross-check <url>] [--passphrase-file <path>]");
        // Validate the recipient BEFORE loading the wallet: a checksum typo should not cost a
        // passphrase prompt and a scrypt round to discover.
        PublicAddress recipient = checkedRecipient(args[4], args);
        // Validate the token id and amount BEFORE the passphrase prompt too — same reason.
        String tokenId = hexId(args[3], "tokenId");
        long amount = tokenAmount(args[5]);
        Wallet wallet = Wallet.load(Path.of(args[2]), passphraseFromFlag(args));
        return submitTokenAmount(args, wallet, TransactionKind.TOKEN_TRANSFER, recipient, tokenId, amount);
    }

    private static int tokenBurn(String[] args) throws Exception {
        require(args, 5, "token-burn <nodeUrl> <keyfile> <tokenId> <amount> [--fee <fee>] [--network <name>|--expect-chain-id <n>] [--nonce <n>] [--cross-check <url>] [--passphrase-file <path>]");
        String tokenId = hexId(args[3], "tokenId");
        long amount = tokenAmount(args[4]);
        Wallet wallet = Wallet.load(Path.of(args[2]), passphraseFromFlag(args));
        return submitTokenAmount(args, wallet, TransactionKind.TOKEN_BURN, wallet.address(), tokenId, amount);
    }

    /** The wallet is loaded/decrypted ONCE by the caller — a second load here would re-prompt for the passphrase and re-run scrypt. */
    private static int submitTokenAmount(String[] args, Wallet wallet, TransactionKind kind,
                                          PublicAddress to, String tokenIdHex, long amount) throws Exception {
        warnIfInsecureNodeUrl(args[1]);
        WalletClient client = walletClient(args);
        byte[] data = rhizome.core.token.TokenPayload.encodeAmount(
            rhizome.core.token.TokenId.of(idBytes(tokenIdHex, "tokenId")), amount);
        long fee = flagRhz(args, "--fee");
        System.err.println("amount: " + amount + " units of token " + tokenIdHex);
        echoFee(client, args, fee);

        long nonce = nonceFor(client, wallet, args);
        var tx = wallet.signedToken(kind, to, data, fee, verifiedChainId(client, args, wallet), nonce, System.currentTimeMillis());
        String status = client.submit(tx);
        System.out.println("token: " + tokenIdHex);
        return reportStatus(status);
    }

    private static int tokenShow(String[] args) {
        require(args, 3, "token-show <nodeUrl> <tokenId>");
        warnIfInsecureNodeUrl(args[1]);
        return printReply(walletClient(args).token(hexId(args[2], "tokenId")));
    }

    private static int tokenBalance(String[] args) {
        require(args, 4, "token-balance <nodeUrl> <tokenId> <address>");
        warnIfInsecureNodeUrl(args[1]);
        return printReply(walletClient(args)
            .tokenBalance(hexId(args[2], "tokenId"), PublicAddress.of(args[3])));
    }

    private static int tokenList(String[] args) {
        require(args, 3, "token-list <nodeUrl> <holderAddr>");
        warnIfInsecureNodeUrl(args[1]);
        return printReply(walletClient(args).tokensByHolder(PublicAddress.of(args[2])));
    }

    /** Collects {@code --reg <type>:<value>} pairs, in order, into box registers. */
    private static java.util.List<rhizome.core.box.BoxRegister> parseRegisters(String[] args) {
        var registers = new java.util.ArrayList<rhizome.core.box.BoxRegister>();
        for (int i = 0; i < args.length - 1; i++) {
            if (!"--reg".equals(args[i])) {
                continue;
            }
            String spec = args[i + 1];
            int sep = spec.indexOf(':');
            if (sep < 0) {
                throw new IllegalArgumentException("register must be <type>:<value>, got " + spec);
            }
            String type = spec.substring(0, sep);
            String value = spec.substring(sep + 1);
            registers.add(switch (type) {
                case "bytes" -> rhizome.core.box.BoxRegister.bytes(Utils.hexStringToByteArray(value));
                case "i64" -> rhizome.core.box.BoxRegister.i64(Long.parseLong(value));
                case "bool" -> rhizome.core.box.BoxRegister.bool(Boolean.parseBoolean(value));
                case "addr" -> new rhizome.core.box.BoxRegister(
                    rhizome.core.box.BoxRegisterType.ADDRESS, PublicAddress.of(value).toBytes());
                case "hash" -> new rhizome.core.box.BoxRegister(
                    rhizome.core.box.BoxRegisterType.HASH32, Utils.hexStringToByteArray(value));
                case "str" -> rhizome.core.box.BoxRegister.string(value);
                default -> throw new IllegalArgumentException("unknown register type: " + type);
            });
        }
        return registers;
    }

    /** The token after {@code name} in {@code args}, or null if absent. */
    private static String flag(String[] args, String name) {
        for (int i = 0; i < args.length - 1; i++) {
            if (name.equals(args[i])) {
                return args[i + 1];
            }
        }
        return null;
    }

    /**
     * A node client for the command's {@code <nodeUrl>} (always args[1]), presenting the
     * configured API token so the wallet works against a node whose operator routes are gated
     * by {@code RHIZOME_API_TOKEN} — otherwise every submit/dry-run is 401-refused (audit:
     * wallet cannot authenticate).
     */
    private static WalletClient walletClient(String[] args) {
        if (flag(args, "--api-token") != null) {
            System.err.println("WARNING: --api-token on the command line is visible to every local "
                + "user in `ps`; prefer RHIZOME_API_TOKEN or --api-token-file <path>.");
        }
        return new WalletClient(args[1], apiToken(args));
    }

    /** The bearer token for a token-gated node: {@code --api-token <token>}, else the
     *  {@code RHIZOME_API_TOKEN} env var; null when neither is set (open node). */
    private static String apiToken(String[] args) {
        String token = flag(args, "--api-token");
        String file = flag(args, "--api-token-file");
        if (file != null) {
            Path tokenFile = Path.of(file);
            try {
                requireOwnerOnly(tokenFile, "api token file");
                token = Files.readString(tokenFile);
            } catch (java.io.IOException e) {
                throw new IllegalArgumentException("cannot read --api-token-file " + file);
            }
        }
        if (token == null || token.isEmpty()) {
            token = envApiToken(System.getenv("RHIZOME_API_TOKEN"));
        }
        return token == null || token.isEmpty() ? null : token.trim();
    }

    /** True when {@code name} appears anywhere in {@code args} (a boolean flag). */
    private static boolean hasFlag(String[] args, String name) {
        for (String a : args) {
            if (name.equals(a)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Parses a recipient address and enforces its 4-byte checksum, whatever the version byte: a
     * mistyped but well-formed address has no corresponding key, so value sent to it is unspendable
     * forever (audit M10). An unknown version byte used to skip the check, which left that space
     * open to the same typo. {@code --force} sends anyway.
     */
    private static PublicAddress checkedRecipient(String hex, String[] args) {
        PublicAddress addr = PublicAddress.of(hex);
        if (!addr.isValidChecksum() && !hasFlag(args, "--force")) {
            throw new IllegalArgumentException("recipient address has an invalid checksum "
                + "(likely a typo — funds would be unspendable); pass --force to send anyway");
        }
        return addr;
    }

    /** An RHZ-denominated flag value in base units, or 0 if absent. */
    private static long flagRhz(String[] args, String name) {
        String v = flag(args, name);
        return v == null ? 0 : rhzBaseUnits(v);
    }

    /**
     * Parses an RHZ-denominated amount into base units exactly. {@code Double.parseDouble} rounds
     * (e.g. 2.675 parses to 2.67499…), so the signed amount could silently differ from what the
     * operator typed (audit F6). Rejects negatives, magnitudes past the long range, and precision
     * finer than one base unit, exactly.
     */
    static long rhzBaseUnits(String text) {
        // Plain decimal only: BigDecimal would accept "1e5" (100000 RHZ) and a leading sign.
        if (!text.matches("[0-9]+(\\.[0-9]+)?")) {
            throw new IllegalArgumentException("invalid RHZ amount: " + text
                + " (plain digits with an optional fraction; no sign or exponent)");
        }
        final BigDecimal scaled;
        try {
            scaled = new BigDecimal(text).multiply(BigDecimal.valueOf(Constants.DECIMAL_SCALE_FACTOR));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid RHZ amount: " + text);
        }
        if (scaled.signum() < 0 || scaled.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) > 0) {
            throw new IllegalArgumentException("invalid RHZ amount: " + text);
        }
        try {
            return scaled.longValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("amount has more precision than one base unit: " + text);
        }
    }

    /** Byte length of a box id / token id: both are SHA-256 derived (Box.deriveId, TokenMeta.deriveId). */
    private static final int ID_BYTES = TokenId.SIZE;
    /** Protocol bounds on mint metadata, read from the parameters rather than copied. */
    private static final int MAX_TOKEN_SYMBOL_BYTES = PROTOCOL.maxTokenSymbolBytes();
    private static final int MAX_TOKEN_NAME_BYTES = PROTOCOL.maxTokenNameBytes();
    private static final int MAX_TOKEN_DECIMALS = PROTOCOL.maxTokenDecimals();

    /**
     * Validates a 32-byte box/token id given as hex and returns it unchanged. Unvalidated ids used
     * to flow straight into the node's query string — where a {@code &} silently injected extra
     * query parameters — and into fixed-size payload buffers, where anything but exactly 32 bytes
     * raised a bare {@code BufferOverflowException} or produced a payload the node would reject
     * after signing (audit BAS-2). Package-visible for testing (same pattern as {@link #gasParam}).
     */
    static String hexId(String text, String name) {
        if (text == null || text.length() != ID_BYTES * 2) {
            throw new IllegalArgumentException("invalid " + name + ": expected " + (ID_BYTES * 2)
                + " hex characters, got " + (text == null ? "none" : text.length()));
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) {
                throw new IllegalArgumentException("invalid " + name + ": not hex: " + text);
            }
        }
        return text;
    }

    /** The validated id as raw bytes, for the payload encoders. */
    static byte[] idBytes(String text, String name) {
        return Utils.hexStringToByteArray(hexId(text, name));
    }

    /**
     * Parses a native-token amount (integer units of the token, not RHZ). Rejects non-numeric,
     * zero and negative values: a raw {@code Long.parseLong} let a mistyped {@code -5} be SIGNED
     * and only bounce at the node, where the rejection reason is invisible to the operator
     * (audit BAS-1). The node's rule is {@code amount > 0} (TokenPayload.decodeAmount/decodeMint).
     */
    static long tokenAmount(String text) {
        final long value;
        try {
            value = Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid token amount: " + text);
        }
        if (value <= 0) {
            throw new IllegalArgumentException("invalid token amount: " + text
                + " (must be a positive whole number of token units)");
        }
        return value;
    }

    /**
     * Parses a mint's decimals. Bounded to the protocol range: {@code encodeMint} narrows it with
     * a {@code (byte)} cast, so an out-of-range value used to be silently TRUNCATED into a
     * different token than the operator asked for (audit BAS-1).
     */
    static int tokenDecimals(String text) {
        final int value;
        try {
            value = Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid decimals: " + text);
        }
        if (value < 0 || value > MAX_TOKEN_DECIMALS) {
            throw new IllegalArgumentException("invalid decimals: " + text
                + " (must be between 0 and " + MAX_TOKEN_DECIMALS + ")");
        }
        return value;
    }

    /**
     * Bounds a mint's symbol/name by UTF-8 BYTE length — the unit the payload's single length byte
     * and the node's limits both use. {@code encodeMint} casts that length to a byte, so an
     * over-long string used to wrap around into a corrupt payload rather than fail (audit BAS-1).
     */
    static String tokenText(String value, String what, int maxBytes) {
        int bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (bytes == 0 || bytes > maxBytes) {
            throw new IllegalArgumentException("invalid token " + what + ": " + value
                + " (must be 1 to " + maxBytes + " bytes in UTF-8, got " + bytes + ")");
        }
        return value;
    }

    /**
     * Echoes the exact parsed amount to stderr before anything is signed, so the operator sees
     * precisely what will be submitted (audit F6).
     */
    /** A fee above this multiple of the node's minimum fee is refused unless {@code --force}. */
    static final long FEE_SANITY_FACTOR = 100;

    /**
     * Whether {@code fee} is far above the node's floor. Both are in base units here; the slip this
     * catches is typing the node's {@code minFee} (base units) where the wallet expects RHZ, which
     * pays 10000 times the floor. No floor advertised ({@code minFee} 0) means nothing to compare.
     */
    static boolean feeIsImplausible(long fee, long minFee) {
        return minFee > 0 && fee / FEE_SANITY_FACTOR > minFee;
    }

    /** Echoes the fee, and refuses one far above the node's minimum unless {@code --force}. */
    private static void echoFee(WalletClient client, String[] args, long fee) {
        echoRhz("fee", fee);
        long minFee = client.minFee();
        if (feeIsImplausible(fee, minFee) && !hasFlag(args, "--force")) {
            throw new IllegalArgumentException("fee " + Helpers.toRHZ(fee) + " RHZ is more than "
                + FEE_SANITY_FACTOR + " times the node's minimum fee of " + minFee + " base units ("
                + Helpers.toRHZ(minFee) + " RHZ). Fees are in RHZ, not base units; "
                + "pass --force to pay it anyway");
        }
    }

    private static void echoRhz(String label, long baseUnits) {
        System.err.println(label + ": " + Helpers.toRHZ(baseUnits)
            + " RHZ (" + baseUnits + " base units)");
    }

    /**
     * The key-file passphrase from {@code --passphrase-file <path>}, or null to fall back to the
     * console prompt / env var inside {@link Wallet} (audit F3). A trailing newline is stripped so
     * the file can be produced by {@code echo} or an editor; the wallet wipes the array after use.
     * The passphrase never transits through an immutable String: the file bytes are decoded
     * straight into a {@code char[]} and the byte buffer is wiped (audit F4).
     */
    private static char[] passphraseFromFlag(String[] args) throws java.io.IOException {
        String path = flag(args, "--passphrase-file");
        if (path == null) {
            return null;
        }
        Path passFile = Path.of(path);
        requireOwnerOnly(passFile, "passphrase file");
        byte[] bytes = Files.readAllBytes(passFile);
        try {
            // CR/LF are single bytes in UTF-8, so trailing-newline stripping is safe at byte level.
            int end = bytes.length;
            while (end > 0 && (bytes[end - 1] == '\n' || bytes[end - 1] == '\r')) {
                end--;
            }
            return WalletKeystore.utf8Decode(bytes, end);
        } finally {
            java.util.Arrays.fill(bytes, (byte) 0);
        }
    }

    /**
     * Refuses a secret file readable by group/other: such a passphrase or token unlocks the wallet
     * (or the node's operator routes) for any local user. Skipped where POSIX permissions are
     * unsupported, so non-POSIX filesystems keep working.
     */
    static void requireOwnerOnly(Path file, String what) {
        try {
            var perms = Files.getPosixFilePermissions(file);
            if (perms.contains(java.nio.file.attribute.PosixFilePermission.GROUP_READ)
                || perms.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_READ)) {
                throw new IllegalArgumentException(what + " " + file + " is readable by group/other "
                    + "users; run `chmod 600 " + file + "` and retry.");
            }
        } catch (UnsupportedOperationException | java.io.IOException e) {
            // Non-POSIX filesystem or unreadable metadata: nothing to check here; the read that
            // follows reports a genuinely missing file.
        }
    }

    /**
     * The chainId the wallet will sign for, enforcing trust-on-first-use: the key file records
     * the chainId (and node URL) of the first node it ever signed with, and any later node
     * reporting a DIFFERENT chainId is refused — the node's /info answer is unauthenticated, so
     * without pinning a hostile/MITM'd node can steer the signature onto another chain and
     * replay it there (audit F2). {@code --expect-chain-id} (or {@code RHIZOME_EXPECT_CHAIN_ID})
     * overrides the pin and re-pins it when that changes something (see {@link #decideChainId});
     * a sealed pin that already names the chain is not rewritten. First contact pins and
     * announces the chainId on stderr.
     * Read-only commands (balance, *-show, *-list, call-readonly) never touch the pin.
     */
    private static int verifiedChainId(WalletClient client, String[] args, Wallet wallet)
            throws java.io.IOException {
        int nodeChainId = client.chainId();
        String expected = expectedChainId(flag(args, "--expect-chain-id"),
            flag(args, "--network"), System.getenv("RHIZOME_EXPECT_CHAIN_ID"));
        Path keyFile = Path.of(args[2]);
        // The pin comes from the LOADED wallet: on an encrypted key file it is sealed inside
        // the GCM payload, so reading it requires the passphrase already resolved at load
        // (a legacy cleartext pin next to the envelope is still surfaced by load).
        Wallet.TofuPin pin = wallet.chainIdPin();
        // A mismatch aborts signing: ChainIdMismatchException propagates to main, which prints
        // the reason and exits 1.
        ChainIdDecision decision = decideChainId(nodeChainId, expected, pin);
        if (decision.pin()) {
            // Persisting the (re-)pin on an encrypted key file re-seals the payload, which
            // needs the passphrase — re-resolve it through the same helper used at load. If it
            // is not resolvable the command FAILS before signing: a first-use/override pin that
            // cannot be persisted would leave the wallet silently unpinned (TOFU downgrade),
            // which is worse than aborting (an already-correct pin never reaches this branch).
            char[] pinPass = passphraseFromFlag(args);
            try {
                wallet.saveChainIdPin(keyFile, nodeChainId, args[1], pinPass);
            } finally {
                if (pinPass != null) {
                    java.util.Arrays.fill(pinPass, '\0');
                }
            }
            if (pin == null) {
                System.err.println("pinned chainId " + nodeChainId + " (node " + args[1] + ") in "
                    + keyFile + " — first use: a different chainId from any future node will "
                    + "abort signing (override with --network / --expect-chain-id).");
            } else if (pin != null && !pin.sealed()) {
                System.err.println("migrated the chainId pin of " + keyFile + " INSIDE the "
                    + "encrypted payload — until now it sat beside the envelope in cleartext, "
                    + "where anyone able to write the file could have forged it (audit BAS-3).");
            }
        }
        return decision.chainId();
    }

    /**
     * The operator's chainId expectation as text: {@code --expect-chain-id}, else the profile named
     * by {@code --network}, else the env var; null when none. Naming both flags with different
     * chainIds is refused rather than silently preferring one.
     */
    static String expectedChainId(String expectFlag, String network, String env) {
        String fromNetwork = network == null ? null
            : String.valueOf(NetworkParameters.byName(network).chainId());
        if (fromNetwork != null && expectFlag != null && !expectFlag.equals(fromNetwork)) {
            throw new IllegalArgumentException("--network " + network + " is chainId " + fromNetwork
                + " but --expect-chain-id says " + expectFlag);
        }
        if (expectFlag != null) {
            return expectFlag;
        }
        return fromNetwork != null ? fromNetwork : env;
    }

    /** Outcome of the TOFU chainId check: the chainId to sign with, and whether to (re-)pin it. */
    record ChainIdDecision(int chainId, boolean pin) {}

    /** The node answered a chainId the operator (or the TOFU pin) did not agree to sign for. */
    static final class ChainIdMismatchException extends RuntimeException {
        ChainIdMismatchException(String message) {
            super(message);
        }
    }

    /**
     * Pure TOFU decision, split out for testing: explicit expectation > existing pin > first
     * contact. An explicit expectation that MATCHES the node overrides the pin, and re-pins only
     * when that changes something (no pin, an unsealed pin, or a pin for another chain): a sealed
     * pin for the same chain is left alone, so a caller that names the network on every send needs
     * neither a writable key file nor the passphrase twice. A pin that differs from the node's
     * answer, with no expectation, is a hard failure.
     */
    static ChainIdDecision decideChainId(int nodeChainId, String expected, Wallet.TofuPin pin) {
        if (expected != null && !expected.isEmpty()) {
            if (Integer.parseInt(expected) != nodeChainId) {
                throw new ChainIdMismatchException("node reports chainId " + nodeChainId + " but "
                    + expected + " was expected (--expect-chain-id / RHIZOME_EXPECT_CHAIN_ID); "
                    + "refusing to sign.");
            }
            return new ChainIdDecision(nodeChainId,
                pin == null || !pin.sealed() || pin.chainId() != nodeChainId);
        }
        if (pin == null || !pin.sealed()) {
            // The node's /info is unauthenticated: pinning whatever it answers lets a hostile
            // "testnet" node steer the first signature onto mainnet. The operator must say which
            // network they mean. An UNSEALED pin (legacy cleartext metadata beside an encrypted
            // envelope) is treated the same way: anyone with write access to the key file can forge
            // it, so it is no evidence of an earlier first use (audit BAS-3). Naming the chain
            // re-pins it, and that is the only path that moves it inside the sealed payload.
            String why = pin == null
                ? "first use of this keyfile"
                : "this keyfile's chainId pin is not sealed (cleartext beside the encrypted envelope, "
                    + "forgeable by anyone with write access to the file)";
            throw new ChainIdMismatchException(why + ": state which network you mean with --network "
                + "<mainnet|testnet|devnet|staging> or --expect-chain-id <n> (the node reports chainId "
                + nodeChainId + " but its answer is not trusted to pin); refusing to sign.");
        }
        if (pin.chainId() != nodeChainId) {
            throw new ChainIdMismatchException("node reports chainId " + nodeChainId
                + " but this keyfile is pinned to chainId " + pin.chainId()
                + (pin.nodeUrl() != null && !pin.nodeUrl().isEmpty()
                    ? " (first seen at " + pin.nodeUrl() + ")" : "")
                + "; signing could replay the transaction onto a different chain. Pass "
                + "--expect-chain-id " + nodeChainId + " to override and re-pin.");
        }
        return new ChainIdDecision(nodeChainId, false);
    }

    private static boolean insecureSchemeWarned;

    /**
     * Loud stderr warning, once per invocation, when the node URL is plain {@code http://} and not
     * loopback: the node's /info and /wallet answers are then unauthenticated in transit, yet the
     * wallet signs the chainId and nonce they return (audit F2).
     */
    private static void warnIfInsecureNodeUrl(String nodeUrl) {
        if (insecureSchemeWarned || nodeUrl == null) {
            return;
        }
        String u = nodeUrl.toLowerCase(java.util.Locale.ROOT);
        if (!u.startsWith("http://")) {
            return;
        }
        String rest = u.substring("http://".length());
        String host = rest.split("[/:]")[0];
        boolean loopback = "localhost".equals(host) || "127.0.0.1".equals(host)
            || "::1".equals(host) || rest.startsWith("[::1]");
        if (loopback) {
            return;
        }
        insecureSchemeWarned = true;
        System.err.println("WARNING: node URL " + nodeUrl + " is plain http:// — chainId, nonce and"
            + " balance answers are unauthenticated and can be rewritten in transit; the wallet signs"
            + " what the node tells it. Use https:// (or loopback) and pass --expect-chain-id (audit F2).");
    }

    /**
     * A boolean environment switch, read with the node's rule (NodeConfig): exactly {@code true} or
     * {@code false}, case-insensitive, surrounding whitespace ignored; unset or blank is false.
     * Anything else is refused, naming the variable, rather than read as false.
     */
    static boolean parseSwitch(String name, String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty() || "false".equalsIgnoreCase(value)) {
            return false;
        }
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        throw new IllegalArgumentException(name + " must be true or false, was: " + raw);
    }

    /** {@link #parseSwitch} applied to the environment variable {@code name}. */
    static boolean envSwitch(String name) {
        return parseSwitch(name, System.getenv(name));
    }

    /** Shortest {@code RHIZOME_API_TOKEN} the wallet presents, in characters: the node's own minimum. */
    static final int MIN_TOKEN_LENGTH = 16;

    /**
     * The bearer token from {@code RHIZOME_API_TOKEN}: null when unset or blank, otherwise trimmed
     * and at least {@link #MIN_TOKEN_LENGTH} characters, the rule the node applies to its own token.
     * The refusal names the variable and never echoes the value, which is a secret.
     */
    static String envApiToken(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String token = raw.trim();
        if (token.length() < MIN_TOKEN_LENGTH) {
            throw new IllegalArgumentException("RHIZOME_API_TOKEN must be at least " + MIN_TOKEN_LENGTH
                + " characters (generate one with `openssl rand -hex 32`)");
        }
        return token;
    }

    /**
     * The passphrase a new key is sealed with. On a console it is typed twice, so a typo cannot
     * seal the key behind a passphrase nobody meant (see {@link #confirmedPassphrase}). Given
     * {@code --passphrase-file}, or with no console, the source is used as is; null leaves the
     * choice to {@link Wallet}'s environment and plaintext rules.
     */
    private static char[] keygenPassphrase(String[] args) throws java.io.IOException {
        char[] fromFile = passphraseFromFlag(args);
        java.io.Console console = System.console();
        if (fromFile != null || console == null) {
            return fromFile;
        }
        char[] typed = console.readPassword("new wallet passphrase (empty = plaintext key file): ");
        char[] repeated = console.readPassword("repeat the new wallet passphrase: ");
        char[] first = typed == null ? new char[0] : typed;
        char[] second = repeated == null ? new char[0] : repeated;
        try {
            return confirmedPassphrase(first, second);
        } catch (IllegalArgumentException e) {
            java.util.Arrays.fill(first, '\0');
            throw e;
        } finally {
            java.util.Arrays.fill(second, '\0');
        }
    }

    /**
     * The typed passphrase when both entries agree; refused otherwise, so keygen writes nothing.
     * Package-visible for testing (same pattern as {@link #gasParam}).
     */
    static char[] confirmedPassphrase(char[] first, char[] second) {
        if (!java.util.Arrays.equals(first, second)) {
            throw new IllegalArgumentException("the two passphrases differ; no key was written. "
                + "Run keygen again and type the same passphrase twice.");
        }
        return first;
    }

    /**
     * Fails on a command with too few positionals. Throws rather than exiting so the arity gate
     * is testable offline; {@link #main} turns the resulting {@link IllegalArgumentException}
     * into exit code 2, the same code the exit-based gate used.
     */
    private static void require(String[] args, int n, String usage) {
        if (args.length < n) {
            throw new IllegalArgumentException("usage: " + usage);
        }
    }

    private static void usage() {
        System.err.println("""
            rhizome wallet
              keygen  <keyfile>
              address <keyfile>
              balance <nodeUrl> <address>
              send    <nodeUrl> <keyfile> <to> <amount> [fee]
              deploy  <nodeUrl> <keyfile> <wasmfile> [gasLimit] [gasPrice]
              call    <nodeUrl> <keyfile> <contract> <hexInput> [gasLimit] [gasPrice]
              box-create <nodeUrl> <keyfile> <value> [--owner <addr>] [--fee <fee>] [--reg <type>:<val>]...
              box-update <nodeUrl> <keyfile> <boxId> [--topup <amt>] [--fee <fee>] [--reg <type>:<val>]...
              box-spend  <nodeUrl> <keyfile> <boxId> [--fee <fee>]
              box-show   <nodeUrl> <boxId>
              box-list   <nodeUrl> <ownerAddr>
              call-readonly <nodeUrl> <contract> <hexInput>
              token-mint     <nodeUrl> <keyfile> <symbol> <name> <amount> <decimals> [--fee <fee>]
              token-transfer <nodeUrl> <keyfile> <tokenId> <to> <amount> [--fee <fee>]
              token-burn     <nodeUrl> <keyfile> <tokenId> <amount> [--fee <fee>]
              token-show     <nodeUrl> <tokenId>
              token-balance  <nodeUrl> <tokenId> <address>
              token-list     <nodeUrl> <holderAddr>
              register types: bytes:<hex> i64:<n> bool:<true|false> addr:<hex> hash:<hex> str:<text>
              flags (all commands that sign):
                --passphrase-file <path>  key-file passphrase from a file; else console prompt;
                                          else RHIZOME_WALLET_PASSPHRASE (last resort: env vars are
                                          visible in /proc/<pid>/environ)
                --network <name>          REQUIRED on a keyfile's first signing command (unless
                                          --expect-chain-id): mainnet|testnet|devnet|staging; the
                                          node's chainId must match or signing is refused
                --expect-chain-id <n>     abort if the node reports a different chainId
                                          (or set RHIZOME_EXPECT_CHAIN_ID); overrides the keyfile's
                                          chainId pin, rewriting the keyfile only if the pin is
                                          missing, unsealed or another chain's
                --nonce <n>               sign at this nonce instead of the node's answer (retry
                                          a failed send at the SAME nonce: replaces, no double pay)
                --cross-check <url>       second node; refuse to sign if its nonce differs
                --plaintext               keygen only: permit an UNENCRYPTED key file when
                                          non-interactive (or set RHIZOME_WALLET_PLAINTEXT=true)
                --overwrite               keygen only: overwrite an EXISTING key file (the old
                                          key is destroyed)
                --force                   sends only: ignore a bad recipient checksum, or pay a
                                          fee over 100 times the node's minimum
                --api-token-file <path>   bearer token from an owner-only file (or set
                                          RHIZOME_API_TOKEN); --api-token <token> works but is
                                          visible in `ps` and warns
              amounts and fees are in RHZ (1 RHZ = 10000 base units). Fee defaults to 0; /info
                                          advertises the node's minimum fee (minFee) in BASE UNITS,
                                          so minFee 10 is 0.001 RHZ: pass [fee] at least that high.
              chain-id pinning: the first signing command records the node's chainId+URL in the
                                          keyfile (trust on first use); a different chainId later
                                          aborts signing. Read-only commands never pin.""");
    }
}
