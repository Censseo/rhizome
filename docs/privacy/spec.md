# Privacy Layer — Design Analysis

> Feasibility and design analysis for two opt-in privacy features: **stealth addresses** (step 1)
> and **confidential accounts** (step 2).
> **Status**: Design — nothing here is implemented. No consensus rule, wire format or dependency
> has changed.

Evidence tags used throughout: **[code]** was read in this repository; **[ext]** is outside
knowledge recalled without a primary source to hand and must be re-checked before it drives a
decision; **[est]** is an engineering estimate, not a measurement.

## 1. Summary

| | Step 1 — stealth addresses | Step 2 — confidential accounts |
|---|---|---|
| Hides | The link between a recipient's published identity and the address that receives | Transfer amounts and account balances |
| Still public | Sender, amount, timing, each one-time address's balance | Sender, recipient, timing, fee, deposit and withdrawal amounts |
| Consensus surface | One transaction kind with a 34-byte payload | Five transaction kinds, a fourth state domain, a proof verifier |
| New cryptography | Edwards25519 point and scalar arithmetic, raw-scalar Ed25519 signing | Ristretto255, twisted ElGamal, sigma proofs, Bulletproofs, a Fiat-Shamir transcript |
| Effort **[est]** | About 12–18 person-weeks | About 27–48 person-weeks, plus an external audit |
| Main risk | Weak graph privacy while amounts stay public | A soundness bug in hand-written proof code |

Both are feasible and fit the account model. The recommendation is to build step 1, and to run
step 2 as a time-boxed spike (primitives, golden vectors, benchmarks) before committing to its
consensus integration.

Three findings shape everything else:

- **Neither step is post-quantum.** Stealth addresses weaken the §5.9 posture, not merely fail to
  improve it (§2.6).
- **Stealth addresses alone give weak privacy** in an account model with public amounts. Amount and
  timing correlation re-link a careless user (§2.4). The two steps are worth far more together.
- **The supply rule survives untouched.** `supply` is a running header counter that no consensus
  code reconciles against balances **[code]**, so an encrypted pool behaves like box value does
  today (§3.5).

## 2. Step 1 — stealth addresses

### 2.1 What the code allows today

- An address is 25 bytes: `version || RIPEMD160(SHA256(pubkey [|| pqCommitment])) || checksum`
  (`PublicAddress.java`). Any 25 bytes can receive; there is no account-creation cost and no
  minimum balance **[code]**. A one-time address therefore needs no consensus support to *receive*.
- A plain `TRANSFER` (kind 0) has no payload on the wire and excludes `data` from the signed
  preimage (`TransactionImpl.hashContents`, `TransactionDto`) **[code]**. The sender's ephemeral
  key cannot ride in a plain transfer.
- Signing takes a 32-byte seed through BouncyCastle's `Ed25519Signer`
  (`Ed25519Algorithm.java:22-28`) **[code]**. A stealth spending key is a scalar, not a seed, so
  the wallet needs a raw-scalar signer. The output is an ordinary Ed25519 signature, so the single
  verification site (`TransactionImpl.signatureValid`) is unchanged.
- BouncyCastle exposes no public point addition or arbitrary-scalar multiplication. This was
  checked on a 1.78.1 jar found locally, **not** on the pinned 1.85.2, which was not in the Gradle
  cache — re-check before relying on it. Its `rfc7748.X25519Field` (constant-time field
  arithmetic) is public.
- The dashboard's `crypto.js` has BigInt point addition and multiplication but no point
  decompression, and is not constant-time **[code]**.

### 2.2 Protocol

A dual-key scheme on edwards25519, in the style of Monero and ERC-5564, with cofactor clearing and
a one-byte view tag. `B` is the base point, `L` the group order, and
`H_s(dom, x) = SHA-512(dom || x) mod L`.

**Recipient keys**, both derived from the existing 32-byte seed so that backup is unchanged:

- scan key `v = H_s("rhizome/stealth/v1/scan", seed)`, `V = v·B`
- spend key `k = H_s("rhizome/stealth/v1/spend", seed)`, `K = k·B`

The spend key must not be the account's identity key: `K` would then equal a public key already
visible on-chain after the main account's first spend, linking the meta-address to it.

**Sender**, paying meta-address `(V, K)`:

1. Validate `V` and `K` fully (canonical, on-curve, prime-order).
2. `r = H_s("rhizome/stealth/v1/eph", senderSeed || chainId || from || nonce || V || K)`,
   `R = r·B`. Deterministic, so no RNG dependence and the sender can re-derive a payment.
3. `S = 8·r·V`; reject the identity.
4. `t = H_s("rhizome/stealth/v1/derive", S || u32le(0))`; `P = t·B + K`.
5. `viewTag = SHA-256("rhizome/stealth/v1/tag" || S)[0]`.
6. `to = PublicAddress.of(P)` — an ordinary scheme-`0x00` address.

**Recipient**, per announcement `(R, viewTag)`: compute `S' = 8·v·R`, compare the tag, and on a
match compare `PublicAddress.of(t'·B + K)` with `to`. The spending scalar is `x = t + k mod L`.

**Meta-address** (71 bytes): `0x10 || network(1) || flags(1) || V(32) || K(32) || checksum(4)`,
shown as `rhzst:` plus hex. The `0x10` version sits outside the `0x00–0x0F` signature-scheme
range, and the length differs from an address, so the two cannot be confused. The network byte
stops a testnet meta-address being paid on mainnet.

### 2.3 Where the ephemeral key lives

| Option | Consensus change | Payment and announcement atomic | Verdict |
|---|---|---|---|
| New kind `STEALTH_TRANSFER` | One kind, stateless payload check | Yes | **Recommended** |
| Plain transfer, `R` sent off-chain | None | No — and interactive | Defeats the purpose |
| `CALL` to a registry contract that pays and logs `R` | None | Yes | Usable as a zero-fork pilot |
| Data box holding `R` | None | No | Rent forever; rejected |

Recommended kind: `STEALTH_TRANSFER = 10`, transfer semantics, `gasLimit == gasPrice == 0` (the
box and token convention), `data = version(1) || R(32) || viewTag(1)`, exactly 34 bytes — about 214
bytes on the wire against 160 for a plain transfer.

Consensus checks are stateless: exact length, version, and `R` canonical, on-curve and not
small-order. Mixed-order `R` stays legal because scanners multiply by 8. Rejecting undecodable `R`
in consensus guarantees that every announcement a scanner reads is usable.

A stealth payment is visibly flagged as one. That is acceptable: the goal is to unlink identity
from address, and the flag makes the scan index trivial.

Activation follows the token pattern: `stealthActivationHeight` in `NetworkParameters`, an entry in
`canonicalRuleset()`, and mempool parity (`AdmissionParityTest`).

### 2.4 What is and is not hidden

Hidden: that a receiving address belongs to the holder of a given meta-address, and that two
payments to the same meta-address share a recipient.

Not hidden: sender, amount, timing, the balance of each one-time address, and the fact that the
payment is a stealth payment.

Linkage the recipient creates when spending:

- **Consolidation.** A transaction has one sender. Sweeping N one-time addresses to one
  destination links all N permanently.
- **Amount correlation.** Receiving 1 234.5 and forwarding 1 234.5 minus the fee links the two
  hops. This is the dominant residual leak.
- **Change.** The remainder stays at the one-time address; spending it later reuses the same
  `from`, linking both spends.
- **Timing**, and deposits to an exchange that knows its customer.
- **Network layer.** Transactions are flooded to every peer immediately over plain HTTP, with no
  Dandelion stem and no proxy support (`PeerBroadcaster.post`) **[code]**. A well-connected
  observer can map first-seen transactions to IP addresses.

Fees are *not* a problem for native coin: a one-time address pays its own fee from the balance it
just received, so no external funding link is created.

Wallet policy: never auto-consolidate; default to spending a single output; delay spends; warn
before a transaction that links outputs or forwards an exact received amount.

### 2.5 Scanning

Each announcement costs one variable-base scalar multiplication. The view tag lets the scanner
skip the rest 255 times in 256.

| Announcements per day | Java **[est]** | Browser, current BigInt code **[est]** |
|---|---|---|
| 1 000 | Under 0.1 s | About 10 s |
| 100 000 | About 10 s | About 25 min |
| Every transaction at full blocks (about 4.3 × 10⁸) | About 10 CPU-hours | Infeasible |

There is no per-address index for native transactions, and `/address_txs` is a bounded backward
scan **[code]**. Scanning needs a new node-local endpoint,
`GET /stealth/announcements?fromHeight&toHeight`, returning compact rows, backed by an index
written with the block and reversed on `popBlock`. A snapshot-bootstrapped or pruned node lacks
old bodies and must advertise the height its index starts from.

A light wallet may hand its scan key `v` to a node. That node then sees every incoming payment
but cannot spend. Recommend this only for a node the user runs.

### 2.6 Post-quantum consequence

§5.9 relies on addresses hiding the public key until first spend. A stealth output gives that up:
`V` and `K` are published, so an adversary with a quantum computer recovers `v` and `k`, derives
every `S` from on-chain `R` values, and can both **steal every unspent stealth output** and
**retroactively de-anonymise all of them**.

A mitigation exists inside the current rules: the meta-address carries a commitment `Q` to a
post-quantum key, and the one-time address uses scheme `0x01` with
`pqCommitment = SHA-256("rhizome/stealth/v1/pqc" || S || Q)`. Consensus leaves the commitment's
contents unconstrained (WHITEPAPER §5.9), so this is legal today. Funds then survive; privacy is
still lost. It requires the future migration rule to accept this structured preimage.

Whichever way this is decided, WHITEPAPER §5.9 must be amended to state the exposure.

### 2.7 Other security points

- **Address grinding.** Here the sender influences the receiving address. Grinding for a collision
  between `PublicAddress.of(P)` and an address of its own costs about 2⁸⁰ curve operations on a
  160-bit hash — impractical, but lower than the margin elsewhere. A collision would let the
  sender claw a payment back.
- **Scanner spam.** Every stealth transaction costs every scanner one scalar multiplication,
  bounded by block capacity and the fee. A profile-pinned minimum fee for the kind keeps the option
  of raising it.
- **Lying node.** A node can omit announcements; wallets should cross-check and verify balances
  with `/state/proof`.
- `PublicKey.of` performs partial validation plus a small-order list, not a full prime-order check
  **[code]**; the stealth code must not assume more.

### 2.8 Scope

Native coin only. Tokens and boxes are deferred: a one-time address holding only tokens has no
native coin for its fee, and funding it re-creates the link. That needs fee sponsorship, which
does not exist.

## 3. Step 2 — confidential accounts

### 3.1 Scheme

| Candidate | Verdict |
|---|---|
| Zether (ElGamal, epochs) | Rejected — epochs lock accounts; with 5 s blocks an epoch is too short to land a transaction or too long to use |
| Twisted ElGamal on Ristretto255, sigma proofs, Bulletproofs, pending/available split (the Solana Token-2022 construction) | **Recommended** |
| Pedersen commitments with wallet-held openings | Rejected — one bad note makes a recipient's whole pending total unopenable, for the cost of one fee |
| STARK or lattice based, post-quantum | Rejected for now — proofs of roughly 50–200 KB **[ext]** and a prover too heavy for a browser |

With `G` the Ristretto base point and `H` a second generator: the secret key is a scalar `s`, the
public key `P = s⁻¹·H`, and an encryption of `x` is `(C, D) = (x·G + r·H, r·P)`. `C` is a Pedersen
commitment, so range proofs apply to it directly.

A transfer proves, against the sender's current available ciphertext read from state:

1. both amount ciphertexts are well-formed for the sender's and the recipient's keys;
2. the amount, split as a 16-bit low part and a 32-bit high part, is in range;
3. the sender knows `s`, and the balance left after subtracting the amount is non-negative.

The 16/32 split exists so that the recipient can always decrypt with a small discrete-log search.
It caps a transfer at 2⁴⁸ − 1 base units. The whole possible supply is about 2⁴¹·⁴ base units
(`NetworkParameters.java:1129`, 10 000 base units per coin) **[code]**, so the cap never binds.

### 3.2 Data model

One fixed-size record per address in a new state domain (`0x08`), about 214 bytes: the ElGamal
public key, an *available* ciphertext, a *pending* ciphertext, two credit counters, and an
owner-only encrypted balance hint that consensus never trusts. One singleton, `confPool`, holds
the public total in escrow.

| Kind | Purpose | Payload **[ext]** |
|---|---|---|
| 11 `CONF_CONFIGURE` | Register a key, with a proof of knowledge bound to the address | About 134 B |
| 12 `CONF_DEPOSIT` | Public to confidential, public amount, to self | 9 B |
| 13 `CONF_APPLY_PENDING` | Move pending into available | 37 B |
| 14 `CONF_TRANSFER` | Hidden amount to another registered account | About 1.35 KB |
| 15 `CONF_WITHDRAW` | Confidential to public, public amount | About 0.94 KB |

Payload sizes are fixed per kind so that size cannot fingerprint a wallet.

The ElGamal key is derived from the seed under its own domain label and is never the Ed25519
scalar. It doubles as a view key: it decrypts, but spending also needs the Ed25519 signature.

Every proof's Fiat-Shamir transcript binds the chain id, kind, sender, recipient, nonce, both
public keys, the sender's current ciphertext and every ciphertext in the payload.

### 3.3 Stale proofs

In an account model an incoming transfer would change the sender's ciphertext and invalidate a
proof in flight. The pending/available split removes this: incoming credits touch only *pending*,
and *available* changes only through the sender's own transactions — which the existing strictly
sequential nonce already orders. A proof built for nonce `n` is valid exactly when it executes at
nonce `n`.

One race remains: `CONF_APPLY_PENDING` moves whatever is pending at execution time, so the balance
after it cannot be predicted when signing. The wallet waits one block after an apply, and the
mempool refuses a proof-bearing transaction queued behind an unmined apply from the same sender.

Dust credits cost the attacker a fee each, grow state by nothing (pending is one ciphertext), and
only lengthen the victim's history scan.

### 3.4 Proof failure: invalid block, not soft revert

Token operations soft-revert — fee charged, block valid — because the mempool cannot check token
state **[code]**. A proof is different: its validity is a function of the transaction and of state
the mempool can predict. A soft revert would also cascade, since it leaves the sender's ciphertext
unchanged and so invalidates every later proof from that sender in the block.

A bad proof therefore invalidates the block, as a short balance does today. Verification sits in
`executeBlock`, after proof of work, so forcing nodes to verify garbage costs a full block's work.
In the mempool the cheap signature check runs first, and a bad proof from a peer is a ban-score
offence.

### 3.5 Supply integrity

- `CONF_DEPOSIT` moves coin from the ledger into `confPool`; `CONF_WITHDRAW` moves it back. Neither
  mints nor burns, so the header identity `supply = parent + minted − burned` is untouched.
- Fees stay public and are paid from the public balance. The burn is withdrawn from the miner's
  public ledger balance (`Executor.java`, burn site) **[code]**, so this is a requirement, not a
  preference. A confidential-only account needs a small public float.
- **Turnstile.** A withdrawal above `confPool` invalidates the block. A forged proof can create
  value inside the pool but can never extract more than was deposited: public supply stays correct,
  and the loss falls on the last honest withdrawers.
- **Detection is the weak point.** Nobody can check that the encrypted balances sum to `confPool`.
  A beta-period consensus cap on the pool (for example 1 % of supply) bounds the damage.

No consensus code checks that ledger balances plus box value equal `supply`, snap-sync included
**[code]**. That gap predates this work; an auditor tool computing
`ledger + boxes + confPool = supply` would close it for every domain.

### 3.6 Performance

All figures are **[ext]** or **[est]** and must be replaced by measurements before any commitment.

- Optimised native code verifies a transfer in roughly 1.5–2.5 ms.
- A pure-Java port with a hand-written 51-bit-limb field is estimated at 4–10 ms per transfer on
  one core. A `BigInteger` field would be 30–100 times slower and is disqualifying for consensus.
- A separate per-block weight cap, not WASM gas: about 100 transfers per block, a worst case under
  one second on one core against the 5 s block time.
- There is no fee-per-byte rule **[code]**, and a confidential transfer costs roughly 50 times the
  CPU of a plain one. It needs its own consensus fee floor.
- Proving takes an estimated 50–150 ms in Java. In the dashboard's BigInt JavaScript it would take
  5–20 s per transfer.

### 3.7 Integration

A fourth `BlockStateProcessor`, modelled on tokens. The domain list is hard-coded in about eight
places (`inCommitOrder`, the `Executor` dispatch, `collectStateChanges`, `revertStateDomains`,
`BlockStateChanges`, `StateKeys`, `DomainStateAdapter`, `StateSnapshotExporter.DOMAINS`,
`BootstrapTarget`) and a missed site produces no compile error, only a later state-root divergence
**[code]**. A test enumerating the domains should land first.

Contracts are out of scope: the host ABI has exactly twelve functions and no cryptographic ones
**[code]**, so a contract cannot hold or read confidential funds. Confidential native tokens are
deferred, but keying records by `address || assetId` now avoids a migration later.

### 3.8 Privacy

Leaks: sender, recipient, timing, the fee, deposit and withdrawal amounts, and the registration
itself, which flags an account as a confidential user. Because deposits and withdrawals are public,
"deposit X, transfer, withdraw X" links by amount; wallets should bucket deposit amounts and warn
before withdrawing an amount just received.

## 4. How the two steps compose

Together they give "a visible sender paid a hidden amount to a fresh, unlinkable address". The
sender stays visible; hiding it needs a shielded pool, which is out of scope.

Composition is not free, and step 1 should be built with it in mind:

- **Kind numbering.** One allocation for both: `10` for `STEALTH_TRANSFER`, `11–15` for the
  confidential kinds.
- **A one-time address has no public coin for fees** once it holds only confidential funds. Fees
  cannot be sponsored **[code]**. `CONF_WITHDRAW` paying its fee out of the withdrawn amount is
  therefore required for composition, not optional.
- **A one-time address is unregistered.** A confidential transfer to it needs a sender-supplied
  key tweaked from a view key in the meta-address, so the meta-address format should reserve a
  versioned slot for an ElGamal key now.
- **State growth.** Each one-time address holding confidential funds adds a 214-byte record.
- **One arithmetic core.** Ristretto255 is an encoding over edwards25519. Writing the field, point
  and scalar code once, limb-based and vector-tested, serves both steps. Building step 1 on
  BouncyCastle's internal field class instead would be faster but would be rewritten for step 2.
- **Payload versioning.** The stealth payload's version byte lets a later version carry an
  encrypted amount keyed from the same shared secret.

## 5. Implementation

### 5.1 Cryptography

There is no library to pin: BouncyCastle ships no Ristretto, Pedersen or Bulletproofs code. The
precedent is Pufferfish2, ported to pure Java and validated bit-for-bit against golden vectors
from the C reference (`PufferfishTest`) **[code]**. The same method applies: vectors generated
from an independent implementation, checked in, reproduced by both the Java code and the dashboard
JavaScript.

Step 2's proof code belongs in a new module (`lib-zk`) behind a port in `lib-core`, the way
`ContractProcessor` isolates the WASM runtime.

Deployed systems have failed in this exact area. Solana's ZK ElGamal proof program was disabled in
2025 after Fiat-Shamir transcript omissions allowed forged proofs **[ext]**. The defence is
structural: one immutable statement type per proof with a single serialisation routine feeding
both the transcript and the verifier, plus a test that flips every bit of every statement field
and proof element and asserts rejection.

Native-image constraints — no reflection, no runtime code generation — are not an obstacle for
straight-line arithmetic. Native builds are not exercised in CI, so that needs a manual check.

### 5.2 Phasing

| Phase | Content | Effort **[est]** |
|---|---|---|
| 1a | Curve arithmetic, raw-scalar signer, vectors | 3–5 person-weeks |
| 1b | `STEALTH_TRANSFER`, announcement index and endpoint | 4–6 |
| 1c | Wallet CLI and dashboard (scan worker, warnings), adversarial rows | 5–7 |
| 2a | Ristretto, transcript, sigma proofs, Bulletproofs, benchmarks — **go/no-go gate** | 10–18 |
| 2b | Consensus integration on testnet, behind an activation height and a pool cap | 6–10 |
| 2c | Wallet, explorer, adversarial suite, documentation | 11–20 |
| 2d | External audit, then mainnet activation with the cap | 4–8 calendar weeks |

### 5.3 Adversarial catalogue

Both steps need rows in `docs/adversarial/spec.md`, each naming its proof test.

Step 1, in existing families: malformed payload length or version (CODEC); non-canonical,
off-curve and small-order `R` (SIG); mixed-order `R` accepted with an identical shared secret
(SIG); a spend signed with a derived scalar accepted by the unchanged verifier (SIG); replay across
chain id (REPLAY); the kind refused below its activation height in block and mempool (CONS); reorg
across a stealth transfer reverses the index (REORG); meta-address and address confusion, wrong
network byte (WALLET); bounded announcement ranges (API).

Step 2, in a new `CONF` family plus existing ones: forged range proof; statement-field omission;
proof replayed across chain id, nonce, sender or recipient; non-canonical points and scalars; stale
proof after the sender's own apply or transfer; rogue key at registration; dust spam to pending;
withdrawal above `confPool` (SUPPLY); byte-exact reversal of record and pool (REORG); an empty
domain leaving the state root unchanged (STATE); torn commit recovered at boot (PERS); no plaintext
in any API response (API).

## 6. Decisions for the owner

| # | Decision | Recommendation | Trade-off |
|---|---|---|---|
| 1 | Carrier for the ephemeral key | New kind `STEALTH_TRANSFER` | A fork, against a contract-based pilot that needs none |
| 2 | Curve arithmetic for step 1 | Own limb-based implementation, shared with step 2 | More work now, no rewrite later |
| 3 | Post-quantum commitment on stealth outputs | Support it from the first version; amend §5.9 | 32 more bytes per spend; constrains the future migration rule |
| 4 | Tokens and boxes in step 1 | No | Needs fee sponsorship first |
| 5 | Browser scanning | Ship it in a Web Worker; delegate the scan key to a self-run node at volume | Slow at high adoption |
| 6 | Step 2 scheme | Twisted ElGamal with Bulletproofs | Not post-quantum: amounts become readable retroactively |
| 7 | Bad proof | Invalid block | The mempool must predict sender state |
| 8 | Auditor key in consensus | None | No on-chain detection of pool insolvency |
| 9 | Pool cap during beta | Yes, about 1 % of supply | A visible ceiling on confidential use |
| 10 | Emergency stop | No privileged key; a pre-written stricter-only release that refuses new deposits and transfers but keeps withdrawals | Slower than a switch, consistent with the chain having no admin key |
| 11 | Dashboard proving | View and decrypt only at first; prove through the CLI | A WASM prover later would be the dashboard's first build dependency |
| 12 | Network-layer privacy | Treat as a separate track (stem-phase relay, proxy support) | Without it, on-chain privacy leaks at the IP layer |

## 7. Assessment

**Step 1: go.** Small consensus surface, verifiers unchanged, standard construction. Its limits
must be stated plainly to users: it hides who is paid, not how much or when, and it exposes funds
to a future quantum adversary unless outputs are post-quantum committed.

**Step 2: go, conditionally.** The design fits unusually well — nonce ordering removes the
stale-proof problem, header-based supply accounting needs no change, and the supply fits in 42
bits. The risks are a soundness bug in hand-written proof code (silent inflation inside the pool,
bounded by the turnstile and the cap, hard to detect), Java verifier performance (unmeasured), and
audit cost. Run phase 2a as a spike; commit to consensus work only if vectors pass and a transfer
verifies in at most 10 ms on reference hardware; never activate on mainnet without an external
audit and the pool cap.

## 8. Unverified items

- The public API of BouncyCastle 1.85.2 (checked on 1.78.1 only).
- Every performance figure in §2.5 and §3.6.
- Proof and payload sizes in §3.2, and the details of the 2025 Solana incident.
- That an empty new state domain leaves existing state roots unchanged — inferred from the tree
  construction, not tested.
- WHITEPAPER §5.9's capacity table quotes a 90 s block interval while mainnet uses 5 s in
  `NetworkParameters`; signature-size arguments drawn from that table should be recomputed.
