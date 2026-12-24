# Transactions Specification

> Source of truth for the transaction model, ledger arithmetic, execution, and mempool policy.
> Extracted from `WHITEPAPER.md` §5.1–5.3, §6.5 and source analysis.
> **Status**: Draft — needs review

## Overview

A transaction commits, in its **signed preimage**, to the `chainId` and a per-sender **account
nonce**. Its identity for deduplication is the **signature-free content hash**, immune to Ed25519
malleability. The `Executor` applies a block's transactions in two passes — a structural pass that
touches no state, then a transactional application pass over a checked-arithmetic ledger with full
rollback.

This domain owns *what a transaction is and what it does to balances and nonces*. The per-kind
semantics of contract, box and token transactions live in their own domains; this spec owns the
envelope, the signature/nonce/replay rules, the ledger, execution ordering, fees, and the mempool.

## Scope

**Owns**

| Area | Source |
|---|---|
| Transaction model, kinds, signature, codecs | [core/transaction/](../../lib-core/src/main/java/rhizome/core/transaction/) |
| Ledger (checked arithmetic, snapshots) | [core/ledger/](../../lib-core/src/main/java/rhizome/core/ledger/) |
| Transactional apply/rollback | [Executor.java](../../lib-core/src/main/java/rhizome/core/blockchain/Executor.java) |
| Mempool admission, eviction, fee market | [MemPool.java](../../lib-core/src/main/java/rhizome/core/mempool/MemPool.java), [AccountView.java](../../lib-core/src/main/java/rhizome/core/mempool/AccountView.java) |
| Block selection by miner revenue | [BlockAssembler.java](../../lib-core/src/main/java/rhizome/core/blockchain/BlockAssembler.java) |
| Account nonces | [NonceStore.java](../../lib-core/src/main/java/rhizome/core/blockchain/NonceStore.java), [InMemoryNonceStore.java](../../lib-core/src/main/java/rhizome/core/blockchain/InMemoryNonceStore.java) |
| Cached parallel signature verification | [SignatureVerifier.java](../../lib-core/src/main/java/rhizome/core/blockchain/SignatureVerifier.java) |
| Addresses | [PublicAddress.java](../../lib-core/src/main/java/rhizome/core/ledger/PublicAddress.java) |

**Does not own**

- `DEPLOY`/`CALL` execution → [contracts](../contracts/spec.md)
- `BOX_*` execution → [boxes](../boxes/spec.md); `TOKEN_*` execution → [tokens](../tokens/spec.md)
- Block validity ordering and the emission schedule → [consensus](../consensus/spec.md)
- Ed25519 primitives → [crypto](../crypto/spec.md)

## Features

### T-1 — Transaction envelope and kinds *(implemented)*

Ten kinds: `TRANSFER` (default), the contract kinds `DEPLOY` / `CALL`, the box kinds `BOX_CREATE` /
`BOX_UPDATE` / `BOX_SPEND` / `BOX_COLLECT`, and the token kinds `TOKEN_MINT` / `TOKEN_TRANSFER` /
`TOKEN_BURN`.

Every non-transfer kind carries a variable-length `data` payload plus `gasLimit` / `gasPrice` in
its signed preimage and wire format, so **a transfer is byte-for-byte what it was before contracts
existed**. Box and token kinds reuse that same suffix with the gas fields pinned to zero (they run
no VM). Every transaction is self-delimiting on the wire, so a block packs variable-length
transactions back to back, bounded by `maxBlockSizeBytes`; the transaction wire cap is 128 KiB.

Amounts and fees are integers in base units (`decimalScaleFactor` = 10 000 → "RHZ") and are
conceptually **unsigned**: any negative amount or fee is rejected — a negative withdrawal would
mint money for the sender, a negative deposit would drive the recipient below zero.

In a transaction's **JSON** form (`Transaction.toJson` and the `JsonSink` writer, kept byte-equivalent
by `JsonWriterEquivalenceTest`) `timestamp` and `gasPrice` are decimal strings, because a 64-bit
value above 2^53 would be rounded by a JavaScript `Number`: nothing bounds a `gasPrice` below that
(`value + gasLimit × gasPrice` only has to be affordable, so `gasLimit = 0` allows any price).
`amount`, `fee`, `gasLimit` and `accountNonce` stay numbers — bounded by the supply, by `maxTxGas` and
by being a counter. `fromJson` reads every 64-bit field (`timestamp`, `amount`, `fee`, `accountNonce`,
`gasLimit`, `gasPrice`) either way and strictly: a JSON integer or a decimal string in `[0, 2^63 - 1]`,
and anything else — above the range (org.json would wrap it), negative, non-numeric (org.json would
read it as the default), a float, a boolean, a null — is refused with 400, never defaulted or wrapped
(CODEC-11). `chainId` gets the same rule over `[0, 2^31 - 1]`. The kind and the raw `data` / gas fields are
judged before the hex payload is decoded. A token transaction's `amount` is zero;
its token quantity is in `data` and appears in no JSON number. See [node-api](../node-api/spec.md) A-18.

### T-2 — Replay protection: chain-id + account nonce *(implemented)*

The signed preimage commits `chainId` (prevents cross-network replay) and a strictly-sequential
per-sender **account nonce** (prevents replay and ordering ambiguity within a network). A content
hash with neither, whose anti-replay key includes the *signature*, lets Ed25519 malleability
produce a second identity for one spend and allow double execution.

Replay protection is a per-account **monotonic counter** — one committed leaf per account, not an
unbounded `(address, nonce)` seen-set.

### T-3 — Two-pass transactional execution *(implemented)*

1. **Structural pass** (no state touched): exactly one coinbase whose amount equals the expected
   reward for that block (integer, never a floating-point compare) — the emission rule in force
   decides what "expected" means, and once the supply curve is active
   ([consensus](../consensus/spec.md) C-10) that is a function of the **parent header's committed
   supply**, not of height alone. A parent that commits no supply under an active curve is a
   rejection, not a fallback to the geometric value. Every other transaction targets
   this chain, has a valid signature whose key matches the sender address, is not a duplicate
   (in-block or already executed), and has amount/fee ≥ 0. Gas ceilings (`maxTxGas`,
   `maxBlockGas`) are checked here, **before any instruction runs**.
2. **Application pass** (transactional): balances go through a **checked-arithmetic** ledger.
   Insufficient balance (underflow) and 64-bit overflow are both rejected cleanly with **full
   rollback** — unchecked `uint64` arithmetic lets an underflowing withdrawal inflate balances
   (§4.1).

Money is conserved: each transaction is debited then credited, and the coinbase is pinned to the
block's scheduled reward.

### T-4 — Persisted account nonces *(implemented)*

Nonces are the only derived state computed at *transaction* granularity rather than from headers.
They live in a persistent `nonces` column family, updated on every add and pop and **watermarked by
height**, so a restart (even a pruned node's, even a chain that has never seen an account
transaction) reads no body. Reconstructing nonces from bodies below the prune watermark is refused
loudly rather than silently under-counting.

They are also a committed state domain (`ACCOUNT_NONCE`, key = address, value = next nonce) so a
snapshot-bootstrapped node obtains replay-protection state **verifiably**. Each sender's
`max(txNonce)+1` over the block is folded into the state root, derived from block content
(sequentiality already checked) so producer and validators agree.

> This is the one deliberate consensus change of the headers-first chantier — it alters every state
> root, hence must land while the chain is pre-launch; after launch it would need a
> height-activated fork.

### T-5 — Fee market and mempool policy *(implemented)*

Fees are consensus-**optional** — a block may include a zero-fee transaction and still be valid —
but relaying and block-building enforce a mempool policy that keeps spam expensive:

- Mainnet `minFee` = 10 base units (0.001 RHZ); for a contract `CALL` the declared gas budget
  `gasLimit × gasPrice` counts toward the floor. Testnet sets `minFee = 0` so local devnets
  transact with unfunded fees.
- The block builder fills greedily **by miner revenue per serialized byte** — fronting each sender's
  ready nonce run, with deterministic tie-breaks — rather than in raw address order, so a fee market
  forms under contention instead of first-come ordering. A contract call is weighed by its declared
  gas budget where that exceeds its bytes. Where the gas budget is the larger weight its rate is its
  gas price, so the budget buys no rank; where the bytes are larger it is `gasLimit × gasPrice` per
  byte. A call's input bytes are part of its intrinsic gas (`CALL_BASE + input bytes × PER_BYTE`, see
  [contracts](../contracts/spec.md) V-2), so even a call that reverts at once pays the block at least
  `gasPrice × (500 + input bytes)`: the declared rate is a lower bound of what the block pays per byte
  for the input. What the rate does not see is a call that uses less than its gas limit. Rates are
  compared exactly in integers (POOL-13).

### T-6 — Mempool DoS resistance *(implemented)*

- A per-sender cap, plus eviction of **fully-parked** (nonce-gapped, never-minable) transactions in
  favour of ready or higher-rate ones — so the pool cannot be cheaply and permanently stuffed to
  censor honest traffic. The parked victim is the lowest rate per byte; a ready newcomer displaces it
  whatever its rate, a gapped one only when it pays strictly more per byte.
- A full pool (by count or by bytes) displaces **live** transactions too: a newcomer takes the
  cheapest live run tails it strictly outbids per serialized byte, a tail before its run's front, and
  a front only when the newcomer also outbids it. The whole displacement is planned before anything is
  removed, so a refused newcomer evicts nothing. A **gapped** newcomer, not minable at once, displaces
  no live transaction at all (POOL-13).
- That eviction runs **only after the newcomer's signature verifies**, so it is never a free
  unauthenticated lever.
- The pool is bounded in **bytes** as well as in transactions (a count alone let 128 KiB payloads
  fill the heap): a transaction is billed its wire length, plus the `data` of a transfer, whose
  wire form omits it. Defaults, fixed in `MemPool` with no environment variable: 64 MiB in all,
  2 MiB per sender, and a quarter of the global budget for **parked** bytes: those outside the
  sender's contiguous nonce run from its confirmed next nonce, a live sender's gapped tail
  included, so a tiny front cannot launder a tail that is parked once the front is mined. A refusal
  is `QUEUE_FULL`. The per-sender budget is checked beside the per-sender count cap; the global and
  parked ones after the signature and **before** any eviction, so a refused newcomer never evicts
  anyone. Replace-by-fee is billed for the bytes it adds. Pool policy only: no block rule depends
  on it.
- A box/token transaction is refused at admission below its activation height (the executor's gate
  was admission-asymmetric, so on a delayed-activation network a premature box/token tx would be
  selected into and invalidate every candidate block).
- A box or token payload is refused at admission (`BOX_PAYLOAD_INVALID` / `TOKEN_PAYLOAD_INVALID`)
  when its length is one the processors can never apply, though the codec admits up to 128 KiB of
  `data` for every kind but a transfer: exactly 32 bytes for a spend, exactly 40 for a token transfer
  or burn, at most the registers a box of `maxBoxSizeBytes` holds for a create or update, at most the
  longest symbol and name for a mint, each with the shortest decodable length as a floor. The bounds
  are `BoxPayload.admissibleLength` and `TokenPayload.admissibleLength`, derived from the decoders, so
  the largest legal payload of every kind still pools and is applied; a refused one is a payload the
  processor soft-reverts in a block. Pool policy only: no block rule depends on it. Contract kinds
  keep the codec's cap, bounded by the byte budget above.
- Gas ceilings are mirrored at admission.

### T-7 — Cached parallel signature verification *(implemented)*

Signatures are verified once at mempool admission and cached, so block execution gets a cache hit;
batches verify in parallel. Measured **≈140 blocks/s warm versus ≈6.6 sequentially** — the single
change that makes a fast block cadence realistic under load. The transaction content-hash is
memoised on the validation path and hashing reuses a `ThreadLocal` digest.

## Invariants (must never regress)

- **No value moves without the owner's key.** Identity is the signature-free `hashContents`;
  `PublicAddress.of(signingKey) == from` is bound at **both** mempool admission and consensus;
  `chainId` + strictly-increasing account nonce sit in the signed preimage.
- The one self-authorised transaction, permissionless `BOX_COLLECT`, is pinned to `from == empty`,
  `fee == 0`, `amount == 0` and is **block-minted only**, so it can never name a funded sender.
- **Validity is a pure function of balance, never of ledger key-presence.** An absent wallet reads
  as balance 0 on every path, so a 0-balance "phantom" key left by any apply-then-rollback cannot
  make a zero-cost transaction valid on one node and invalid on another.
- **Checked ledger arithmetic** — every credit uses `Math.addExact`, every debit guards `>= 0`;
  negative amount/fee rejected at admission *and* consensus; apply/rollback are exact inverses for
  transfers, contracts, boxes, tokens, and scaled GHOST uncle rewards. Reward reversal derives its
  uncle and nephew bases from the block's **own validated coinbase amount**, never from a fresh
  schedule lookup — the only formulation that stays exact once the subsidy is a function of the
  parent's committed supply rather than of height (`LedgerReversalExactnessTest`).
- Amounts and fees are integers; no floating-point anywhere on the value path.
- Transaction order within a block is committed by the Merkle root and is load-bearing for nonce
  validation — see [consensus](../consensus/spec.md) C-9.

## Open items

- **Gas sponsorship** (a third party paying a transaction's gas) is the remaining protocol-level
  agent primitive (§9).
- Residual: the `ACCOUNT_NONCE` domain keeps one permanent leaf per account that has ever
  transacted — unlike the ledger domain it cannot self-prune at zero balance without reopening
  replay. Growth is bounded economically by the `minFee` floor and by block space, not eliminated;
  the floor is a per-operator policy knob.

## References

- `WHITEPAPER.md` §5.1 (transaction), §5.2 (execution), §5.3 (economics, fee market), §6.5
  (nonces as authenticated state), §7.1 (invariants), §7.3 (transaction-layer bounds)
- `WHITEPAPER.md` §4.1, §4.6 — the failure modes this design avoids
