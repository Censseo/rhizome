# Wallet Specification

> Source of truth for the CLI wallet, key custody, and client-side transaction signing.
> Extracted from README, `WHITEPAPER.md` §7 review passes, and source analysis.
> **Status**: Draft — needs review

## Overview

`app-wallet` is a standalone CLI that talks to a node **over HTTP** and never requires node-side key
custody. It signs locally, submits the signed transaction, and reads results back through the
public API — the same contract the browser wallet honours (see [dashboard](../dashboard/spec.md)).

Key handling is the security-critical part: the wallet is the one place a private key exists at
rest, so keystore encryption, file permissions, memory zeroing, and chain-id pinning are all
first-class requirements rather than conveniences.

## Scope

**Owns**

| Area | Source |
|---|---|
| CLI dispatch | [WalletCli.java](../../app-wallet/src/main/java/rhizome/wallet/WalletCli.java) |
| Key creation, load/save, signing, chain pin | [Wallet.java](../../app-wallet/src/main/java/rhizome/wallet/Wallet.java) |
| Encrypted keystore (scrypt) | [WalletKeystore.java](../../app-wallet/src/main/java/rhizome/wallet/WalletKeystore.java) |
| Node HTTP client | [WalletClient.java](../../app-wallet/src/main/java/rhizome/wallet/WalletClient.java) |

**Does not own**

- Ed25519 / address derivation primitives → [crypto](../crypto/spec.md)
- The routes it calls → [node-api](../node-api/spec.md)
- Browser key custody and in-page signing → [dashboard](../dashboard/spec.md)

## Commands

```bash
./gradlew :app-wallet:run --args="<command> ..."
```

| Group | Commands |
|---|---|
| **Keys** | `keygen <keyfile>`, `address <keyfile>` |
| **Native** | `balance <nodeUrl> <address>`, `send <nodeUrl> <keyfile> <to> <amount> [fee]` |
| **Contracts** | `deploy <nodeUrl> <keyfile> <wasmfile> [gasLimit] [gasPrice]`, `call <nodeUrl> <keyfile> <contract> <hexInput> [gasLimit] [gasPrice]`, `call-readonly` |
| **Boxes** | `box-create`, `box-update`, `box-spend`, `box-show`, `box-list` |
| **Tokens** | `token-mint`, `token-transfer`, `token-burn`, `token-show`, `token-balance`, `token-list` |
| **Register literals** | `bytes`, `bool`, `addr`, `hash`, `str` — typed register arguments for `box-*` |

## Features

### W-1 — Local signing, node-agnostic *(implemented)*

The wallet builds the signed preimage locally — including `chainId` and the account nonce fetched
from the node — signs with Ed25519, and submits. `WalletClient` covers `chainId`, `walletInfo`,
`submit`, `callReadonly`, `token`, `tokenBalance`, `tokensByHolder`, `box`, `boxesByOwner`. Signing
helpers are split per kind: `signedSend`, `signedContract`, `signedBox`, `signedToken`.

### W-2 — Encrypted keystore *(implemented)*

`WalletKeystore` derives the encryption key with **scrypt** (`deriveScryptKey`). A plaintext key
file is still possible but is explicitly gated (`checkPlaintextAllowed`) and carries a **loud
warning**, with **heap zeroing** around the unencrypted material. A passphrase supplied for a file
that is not encrypted is **refused** (`Wallet.load`), so a plaintext key swapped in for an encrypted
one cannot load silently. `keygen` asks for the new passphrase twice on a console and refuses a
mismatch before writing anything (`confirmedPassphrase`).

### W-3 — Key-file permission hygiene *(implemented)*

Key files are written **owner-only** (`writeOwnerOnly`, `restrictToOwner`) and the containing
directory is **fsynced** (`fsyncDirectory`) so a crash cannot leave a partially written key. On
load, the wallet **warns if the file is group- or other-readable**. A `--passphrase-file` or
`--api-token-file` readable by group/other is **refused** on POSIX filesystems (`requireOwnerOnly`).

Key material is read as `char[]`/byte arrays and zeroed rather than held in `String`s
(`seedJsonChars`, `readChars`, `extractPrivateKeySeed`).

### W-4 — Chain-id TOFU pin *(implemented)*

The wallet records a **trust-on-first-use chain-id pin** alongside the key (`TofuPin`,
`readChainIdPin`, `saveChainIdPin`, `chainIdPin`). The first signing command on a key file must **state the network** with `--network <name>` or
`--expect-chain-id <n>`; the node's `/info` answer must match it, and is never itself trusted to
establish the pin. This
defends against a **malicious chain swap** — a node that answers with a different `chainId` would
otherwise get a validly-signed transaction for a network the user did not intend.

**Nonce trust.** The node supplies `nextNonce`, so a hostile node could answer real+1, withhold the
signed transaction and report failure. Wallet-side mitigations: the nonce used is printed with a
notice that the transaction stays valid until that nonce is consumed; `--nonce <n>` re-signs at the
same nonce (a replacement, not a second payment); `--cross-check <url>` refuses on mismatch with a
second node, and that node is never sent the operator's API token. Amounts and fees are
in RHZ (1 RHZ = 10000 base units) while `/info` advertises the node's minimum fee (`minFee`) in base
units, so `minFee` 10 is a fee of `0.001`. `send`'s fee defaults to 0; on a network with a fee floor the
operator must pass `[fee]` at least that high, and a fee over 100 times `minFee` is refused unless
`--force` (a `minFee` typed as RHZ would otherwise pay 10000 times the floor). A `BALANCE_TOO_LOW`
verdict prints the same units reminder on standard error. Deploy and call default to a 5 000 000 gas limit, the dashboard's.

**Pin integrity.** A pin that is not sealed inside the encrypted payload (legacy cleartext beside
the envelope) is treated as absent: a signing command accepts it only when the operator names the
chain again with `--network` or `--expect-chain-id`, which re-pins it inside the payload. Naming the
chain over a sealed pin for that same chain changes nothing and rewrites nothing, so a caller that
passes `--network` on every send (the faucet) needs neither a writable key file nor, for an encrypted
one, a second passphrase prompt: the key file is rewritten only when the pin is missing, unsealed or
for another chain.
RHZ amounts are plain decimals only (no exponent or sign, at most four fractional digits, within `long`).

### W-5 — Recipient address checksum *(implemented)*

`send`, `token-transfer` and the owner of `box-create` enforce the recipient-address checksum, for
every version byte, with `--force` to override. A mistyped address is otherwise an irrecoverable
loss. Contract, box and token addresses carry no checksum, so they need `--force` as well.

### W-9 — Node output and environment switches *(implemented)*

Node-supplied text is printed with its control characters removed, so a body or status cannot move
the cursor or forge an output line. `RHIZOME_WALLET_PLAINTEXT` and `RHIZOME_WALLET_DEBUG` are read
with the node's rule: exactly `true` or `false`, case-insensitive, and anything else is an error that
names the variable. `RHIZOME_API_TOKEN` needs at least 16 characters, the node's minimum.

The same holds on the failure paths. A node answer the wallet cannot read as the JSON it expects (a
string where a number belongs, a malformed body) is a node failure, exit code 2, reported with a fixed
message: org.json quotes the DECODED value in its own message, and a JSON `\u001b` escape decodes
after the control-character filter, so that text is never printed and no cause is chained. The
read-only commands (`call-readonly`, `box-show`, `box-list`, `token-show`, `token-balance`,
`token-list`) print the filtered body whatever the status but exit 1 on a non-2xx answer, so a
script can tell a refusal from an answer.

`RHIZOME_WALLET_PASSPHRASE` can supply the key-file passphrase. It is a last resort, because an
environment variable is readable in `/proc/<pid>/environ`: prefer `--passphrase-file` or the console
prompt. `RHIZOME_EXPECT_CHAIN_ID` is the environment form of `--expect-chain-id`: the wallet refuses
to sign when the node reports another chain id.

### W-6 — Read-only contract queries *(implemented)*

`call-readonly` runs a `CALL` against committed state via `POST /call_readonly` and discards every
write — contract state inspection with no transaction and no fee.

### W-7 — Typed box registers from the CLI *(implemented)*

`box-create` / `box-update` take register literals prefixed by type: `bytes`, `bool`, `addr`,
`hash`, `str` — mapping to `BYTES`, `BOOL`, `ADDRESS`, `HASH32`, `STRING` (plus `I64`). See
[boxes](../boxes/spec.md) B-1.

### W-8 — Token reads print the node's JSON verbatim *(implemented)*

`token-show`, `token-balance` and `token-list` print the node's response unchanged; they parse
nothing. A token's `totalSupply` and `balance` therefore appear as quoted decimal strings
(`"balance":"4611686018427387903"`) — the node writes them that way because a mint amount may reach
2^63-1 ([node-api](../node-api/spec.md) A-18) — and a script that reads the output must parse them as
integers of 64 bits, not as floating-point numbers. `WalletTokenPrecisionIntegrationTest` mints 2^62
through the CLI against a real node and reads the supply and a balance one unit below it back exactly.

## Invariants (must never regress)

- The private key **never** leaves the wallet process — no endpoint, no log, no node call carries it.
- Key files are owner-only and fsynced; plaintext storage requires an explicit opt-in plus a warning.
- Key material is zeroed from the heap after use.
- The chain-id pin is checked before signing; a mismatch must fail, not warn-and-proceed.
- Recipient checksums are enforced by default, whatever the version byte.
- The operator's API token is never sent to a `--cross-check` node.
- The wallet is a pure HTTP client of the public API — it must not require node-side state or
  privileged routes beyond what `RHIZOME_API_TOKEN` gates.

## Open items

- The CLI takes a node URL positionally on every command; there is no config file or environment
  default. Worth considering if command counts grow.

## References

- `README.md` — Wallet section
- `WHITEPAPER.md` §7.4, §7.6 (the eighth/tenth review passes that added the plaintext-key warning,
  heap zeroing, `--expect-chain-id`, and the send checksum)
