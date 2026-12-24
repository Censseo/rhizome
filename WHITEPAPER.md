# Rhizome — Technical Whitepaper

> Version 0.10 (alpha) · A Java proof-of-work smart-contract chain · WASM contracts, built for memecoins and autonomous agents

## Abstract

Rhizome is a proof-of-work blockchain written in Java, built as a
**smart-contract chain** for cheap token launches and **autonomous AI agents**.
Contracts are **WebAssembly**, executed deterministically on the pure-Java
[Chicory](https://github.com/dylibso/chicory) runtime (no JNI), so any language that
compiles to WASM can target the chain and the node stays GraalVM-native-friendly.

It starts a **clean chain** — new genesis, corrected rules — whose **initial state is an
explicit, pinned allocation**: a fixed total `S₀`, verified against the loaded genesis
snapshot at every boot, currently backed by a small **provisional** artifact pending a
recorded governance decision on its final composition (§8).

Four goals drive the design:

1. **Correctness** — every known class of consensus bug in earlier proof-of-work node
   implementations is closed from the start (§4), validation is ordered so denial of service is expensive, and contract
   state moves atomically with its block (including exact reversal on reorg, §5).
2. **Deterministic, sandboxed contracts** — a metered WASM VM where gas bounds both
   compute (per instruction) and storage, so untrusted code can neither hang a node nor
   escape its sandbox (§5).
3. **Pufferfish2 proof of work** — from genesis, no SHA-256 phase and no algorithm
   switch, ported in pure Java and validated bit-for-bit against a C reference.
4. **Fast cadence** — a 5-second block target paced by difficulty (§3.4), slow enough that few
   blocks are orphaned, with uncle rewards (§9) that repay the miners of those that are.

The node is functional and covered by **531 tests**: consensus, the WASM contract VM
and its persistence, execution, storage, mempool, HTTP API, block production, P2P
synchronisation with reorganisation, GHOST uncles, data boxes (agent-facing on-chain
storage with typed registers, an anti-dust deposit and storage rent), native tokens
(one-transaction fungible-asset launches), an authenticated state root committed in every
header (light-client proofs of any ledger, nonce, box, token or contract entry),
**headers-first sync, pruned nodes, and trust-minimised snapshot bootstrap** (§6.4),
miner-voted economic parameters, and a wallet that deploys and calls contracts and manages
boxes and tokens.

---

## 1. Motivation

Small proof-of-work chains tend to freeze several consensus-level defects into their
history: unchecked `uint64` arithmetic causing monetary inflation, a floating-point
mining reward that diverges between implementations, non-deterministic difficulty
patched with hard-coded exceptions, missing chain-linking validation over the first
thousands of blocks, Ed25519 signature malleability, unbounded network inputs, and
inconsistent locking between the mempool and the blockchain. A chain that has shipped
such defects must replay them forever.

Rhizome makes the opposite choice: **start from a fresh genesis** with each of those
rules correct from the first block. There is no history to replay, so none of those
defects has to be reproduced — and genesis owes no prior chain anything economically
either. Genesis is an **explicit, pinned
allocation**: each network profile fixes a genesis supply `S₀` as a consensus constant,
checked exactly against the loaded snapshot's total at every boot, with no balances
imported from any other chain. The allocation mainnet ships today is **provisional**, pending a
recorded governance decision on its final recipients and amounts (§8).

---

## 2. Architecture overview

The node is assembled with explicit constructors (no reflection-based dependency
injection container), which keeps the dependency graph legible and friendly to GraalVM
native compilation.

```
                +------------------ app-node ------------------+
   HTTP  <----> |  NodeApi (rate limit + bounded body sizes)   |
                |  BlockProducer                                |
                |  ChainSynchronizer (periodic sync + reorg)    |
                +----------|---------------------|--------------+
                           v                     |
        +------ lib-net (p2p transport) ------+  |
        |  HttpPeerSource  PeerBroadcaster    |  |
        |  PeerDiscovery   PeerRegistry/Ban   |  |
        +------------------|------------------+  |
                           v                     v
         +-------------------------- lib-core -------------------------+
         |  ChainEngine  (addBlock/popBlock, nonces, work, difficulty) |
         |  Executor  (transactional apply; dispatches contract txs)   |
         |  MemPool   ·  Difficulty  ·  Merkle  ·  PeerSource (iface)   |
         |  ContractProcessor (interface) <--- implemented by lib-vm   |
         +--------|-----------------|-------------------|--------------+
                  v                 v                   v
  +- lib-crypto (primitives) -+  +- lib-vm (WASM) ---+  +- lib-persistence -+
  |  Ed25519 (keys, signing)  |  |  WasmVm (Chicory, |  |  RocksDbNodeStore: |
  |  Pufferfish2 (PoW)        |  |  gas-metered)     |  |  ChainStore+Ledger |
  |  SHA256/RIPEMD160, hex    |  |  sessions, undo   |  |  +txdb (one DB,    |
  +---------------------------+  |  journals         |  |  atomic WriteBatch)|
                                 +-------------------+  +--------------------+
```

`lib-vm` depends on `lib-core` and implements its `ContractProcessor` interface, so the
consensus core dispatches contracts without ever depending on the WASM runtime.
`lib-net` implements lib-core's `PeerSource` abstraction over HTTP, so sync logic never
depends on a transport. `lib-crypto` holds the primitives (Ed25519, Pufferfish2, hashes,
hex) with BouncyCastle as its only dependency. Gradle multi-module project (Java 25):
`lib-crypto`, `lib-core`, `lib-net`, `lib-vm`, `lib-persistence`, `app-node`,
`app-wallet`.

---

## 3. Consensus model

### 3.1 Block hash preimage

A block's hash commits to its entire header:

```
hash = H( merkleRoot || lastBlockHash || id || difficulty || numTransactions || timestamp )
```

(integers big-endian). Unlike a naive header hash that covers only
`{merkleRoot, lastBlockHash, difficulty, timestamp}`, leaving `id` and the PoW-algorithm
choice *outside* the preimage, **every header field is committed**. A reordered or
re-timestamped block yields a different hash, hence an invalid proof of work. Four optional
fields — the authenticated **state root** (§5.7), the miner's parameter **vote** (§5.8), the
header-committed **circulating supply** (§5.3) and the referenced uncles (§3.7) — are folded
in, in that order, only when present: `stateRoot` (32 bytes, when non-empty), `vote` (4 bytes,
when non-zero), `supply` (8 bytes big-endian, when `>= 0` — the `-1` sentinel means "not
committed"; `0` is itself a legal committed value, e.g. an empty genesis), then the uncle
records. A plain, stateless, abstaining block on a chain that does not commit supply hashes
byte-for-byte as it did before those features existed.

### 3.2 Proof of work — Pufferfish2

Pufferfish2 is a memory-hard key-derivation function (`$PF2$`, `cost_t=0`, `cost_m=8`,
all-zero salt → deterministic), ported in pure Java over HMAC-SHA512 (BouncyCastle) and
**validated bit-for-bit** against a C reference through golden vectors. `verifyNonce`
recomputes the PoW hash and requires `difficulty` leading zero bits. Because difficulty
is bounded at 255, a block claiming an absurd difficulty is rejected in constant time
with no costly allocation.

### 3.3 Difficulty adjustment

Difficulty is **recomputed deterministically from the timestamp history**: the genesis
difficulty, stepped once per completed retarget window (60 blocks on mainnet). Being
derived — never a cached field that goes stale after a `popBlock` — it cannot become
inconsistent across a reorg, the flaw that pushes a cached-difficulty design into
patching it with hard-coded per-height exceptions. The step is **bounded and clamped**, which limits
the leverage of timestamp manipulation (time-warp).

### 3.4 Cadence: one block every five seconds, paced by difficulty

The target is one block every five seconds **on average, paced by difficulty** — the
standard proof-of-work mechanism — not by a per-block time floor. This is a deliberate
reversal of an earlier design that set `minBlockTime = desiredBlockTime`: making the
floor equal the target *starves* the retarget. The producer floors every timestamp to
`parent + minBlockTime`, so a full window then always measures ≈ the desired duration
and difficulty never rises to track hashrate — it stays pinned near `minDifficulty`
regardless of the real hashrate. Proof-of-work cost would collapse to a fixed
`2^minDifficulty`, and an attacker could rewrite history or win the future-bound reward
race for near-free (the chain would be secured by clocks, not work).

So on mainnet **`minBlockTime = 0`**: difficulty does the pacing, which is what makes
each block cost real work, so outpacing the chain requires majority hashrate. The flip
side is honest: at a fast average the block-time distribution is Poisson (bursts and
gaps), and propagation is the binding constraint — see §6.3. **Why 5 s and not 1 s**: at
~200 ms real-world propagation, a 1-second target orphans ≈18% of honest blocks
(`1 − e^(−0.2)`) versus ≈4% at 5 seconds. Uncle rewards (§9) repay the miners of orphans
either way, but an orphan adds nothing to the weight of its chain (§3.7): a high steady orphan
rate favours a selfish miner — whose private chain never races itself — and multiplies
bandwidth and storage. Five seconds keeps near-instant UX
with a comfortable margin; one second becomes viable once compact-block relay exists.

The future bound is kept tight (`maxFutureBlockTime = 15 s`, ≈3 blocks) because divided
by the block time it is the number of blocks an attacker can pre-mine into the future
before release; median-time-past spans ~60 blocks (≈5 minutes) so a few consecutive
blocks cannot drag the chain's notion of past time. The `minBlockTime` rule still exists
as an optional sanity floor for networks that want one, but it must stay well below the
target.

### 3.5 `addBlock` validation order

Cheapest and structural first, proof of work last so an invalid block cannot burn CPU (a
standard denial-of-service lesson):

1. `id` continuity, transaction count non-empty and ≤ max;
2. checkpoint (at a pinned height, only the published hash passes);
3. `lastBlockHash` chains to the tip (checked from block 2 — a chain that
   skips this check over its early blocks can be forked from them);
4. timestamp > median-time-past, ≥ parent + `minBlockTime`, ≤ local clock + future bound;
5. difficulty equals the value recomputed from history;
6. Merkle root matches the block's transactions;
7. account nonces strictly sequential per sender;
8. the block's **own** proof of work;
9. uncle validation — structural limits plus each referenced orphan's (memory-hard)
   PoW. Deliberately **after** step 8: a submitted block triggers up to `maxUnclesPerBlock`
   memory-hard uncle hashes, so gating them behind the block's own proven work stops a
   PoW-free `/submit` from forcing that hashing as a cheap event-loop amplifier;
10. the `Executor` applies the transactions transactionally.

All public engine methods are serialised on a single lock: one writer at a time, and
reads see consistent state (unlocked getters produce torn reads of a multi-word
cumulative-work value, and opposed mempool↔blockchain lock orders deadlock under
load).

### 3.6 Merkle tree

The tree **preserves insertion order** of transactions: the root commits to the *order*,
not just the *set*. Sorting (as a naive implementation does — mutating the caller's block
in place) would make `[t0,t1]` and `[t1,t0]` share a root, hence a block hash and its
PoW, while nonce validation is order-dependent: the same hash could be accepted or
rejected depending on the order a node received, splitting consensus. A naive
Merkle implementation is also easily wrong for an odd leaf count.
Duplicating the last transaction (CVE-2012-2459) stays neutralised by the Executor's
content-hash deduplication.

### 3.7 Fork choice and finality

Fork choice is objective and reads two things, in this order:

1. **Own work.** The branch whose own blocks carry more work wins (`2^difficulty` per block, summed
   as `BigInteger`). The uncles a branch cites are paid (§9) and count for nothing here.
2. **The digest of the tip.** At exactly equal work, the branch whose tip has the smaller
   proof-of-work digest wins.

Every node computes the verdict from the headers of the two branches alone, so **two nodes that see
the same two branches always choose the same one**. The rule is written once (`ReorgSupport.wins`)
and is asked at every step that chooses: the gate on headers and the final vote once the bodies have
applied, on both synchronisation paths.

**Why uncles do not count.** A rule that also weighs uncles needs the bodies to know which citations
are genuine, so a gate on headers and a vote on bodies end up ranking by two measures, and nothing
makes the two agree: a branch longer by one block and a branch that cites three uncles refused each
other at every round. In 400 random trials the earlier rule, which weighed uncles, left two nodes on
different branches 85 times; this rule never did. Weighing uncles also hands races to the miner that
hides its blocks, since it can cite the public block it races against and carry its work. The price of
leaving them out: orphaned work does not defend the chain, so a private chain needs a little less than
half of the hash rate to outgrow the public one.

**Why the digest, on an exact tie.** Without a second step an exact tie is never resolved, because
both sides refuse to move. That is not a corner case: two branches at the same height and difficulty
tie by construction, so every ordinary one-block race between miners is one, and with a difficulty
floor two equal-rate camps can hold the tie indefinitely (measured in the local-testnet campaign:
camps split for hours, and past the finality window the loser could never rejoin at all). The digest
is `H(hash ‖ nonce)`, the value the PoW check itself computes, compared as an unsigned 256-bit
number. Both nodes already hold it, so the camps converge in a single round and the outcome cannot
oscillate — the winner is canonical everywhere afterwards, and a re-sync is a quiet no-op. The key is
the digest and not the block hash on purpose: the hash excludes the nonce, so a miner could vary the
timestamp, preview the hash of every variant for free, keep the smallest and solve a single nonce,
choosing the outcome of the race for the price of one block. A candidate's digest is known only once
its nonce is solved, so each look at the key costs a full proof of work against a fair coin — two
solves for at most half a block reward, which is not worth grinding.

The tiebreak costs a reorg on the losing side of every tie, including one the node itself just mined.
That is the price of converging in one round instead of waiting for the next block to break the tie,
and it is bounded: a tie is depth-1 in the common case, and the replaced blocks are kept as orphans, so
their miners can still be paid as uncles (§9).

**What it does not prevent.** A miner can hide the blocks it finds and release them at the right moment
(selfish mining). The finder of a block reads its digest before anyone else, so it can publish at once a
block that would probably lose a race at equal height, and hide one that would probably win. Hiding can
pay, no rule here prevents it, and no size of miner is known below which it never pays. The difficulty
is checked once per retarget window (60 blocks on mainnet, §3.3), moves only by doubling or halving, and
does not count uncles: when hidden blocks slow the main chain a little, it can stay where it is or
halve, depending on where the pace already stood. This paper gives no figure for the gain, because none
has been confirmed by an independent calculation. What the tests show is in the
[adversarial protocol](docs/adversarial/spec.md), REORG-11.

One residual is accepted. The verdict is a function of the two headers as each node holds them, and the
nonce is not part of `hash()`: a miner that solves a second nonce for an already-solved header — one more
proof of work, inside the price above — can hand `(B, n1)` to some nodes and `(B, n2)` to others, and those
nodes give opposite verdicts against a competitor `C` whose digest lies between theirs. Two tips with the
same hash read as one block, so the two groups never reconcile directly; they meet through the holders of
`C`, and every node ends on the smallest digest. That is transient, depth-1 churn that heals itself, not a
split, and each extra nonce costs a full proof of work.

A peer's branch is judged on the part one round reads, at most 20 000 headers above the fork: a
longer one is adopted in several rounds.

Synchronisation is hardened against hostile peers:

- **Finality window** — a reorg deeper than `maxReorgDepth` (120 blocks, ≈10 minutes)
  is refused outright: buried history cannot be rewritten, whatever work is claimed.
- **No free rollbacks** — before any local mutation, a bounded prefix of the peer's
  branch is fetched and **validated statelessly** (id continuity, hash chaining from the
  fork point, per-block PoW, and the fork choice above on the verified work). A peer that merely
  *claims* huge work therefore costs a bounded download, never a pop/restore cycle. The fork
  point is checked too, not taken on the peer's word: a peer whose first header above the claimed
  fork is our own header at that height lied to the locator and is refused before any pop.
- **One measure of work** — a chain's work is that of its own blocks (`Σ 2^difficulty`), the
  same number wherever it appears: the "should I even look?" prefilter, the choice itself, the
  figure a node reports to its peers and to its operator. Headers alone prove it, so a
  cheaply-mined branch gains nothing by padding its headers with fake uncle references. The figure
  a peer reports can only turn that peer away, never win. A structurally valid branch that is
  merely *lighter* is a lost fork race, not a protocol violation, so the peer is left connected
  rather than banned.
- **Restore on failure** — if the stateful apply still fails, the local chain is
  restored exactly. "Fails" includes *abandoning*: the body download runs inside the reorg
  window, so a peer that becomes unavailable mid-stream (see below) leaves the chain popped
  to the fork with only a partial peer branch applied. That path restores too, before the
  failure propagates — otherwise a transport hiccup would silently drop the node's own
  branch, locally mined blocks included.
- **A reorging node serves no chain** — while its window is open a node answers `503`
  + `Retry-After` on the chain routes instead of a truncated view, and a peer reads that as
  *unavailable, retry* rather than as a protocol violation. Transport failures never earn ban
  score; only protocol violations do. Nor does a too-deep reorg: a branch past the finality
  window is a fork, not misbehaviour, and scoring it locked forked camps into a renewed
  mutual ban that prevented the natural heal.

---

## 4. Consensus failure modes closed by design

Rhizome is built so that none of the following can occur. Each is a known failure mode of
earlier proof-of-work node implementations, and several have caused real inflation,
chain splits or denial-of-service incidents in production.

| # | Failure mode | Rhizome |
|---|---|---|
| 4.1 | **Ledger `uint64` underflow → inflation.** A `withdraw` that does `value -= amt` with no `value >= amt` check accepts transactions the sender cannot afford, network-wide. | Checked arithmetic in the ledger itself; underflow **and** overflow rejected with full rollback. |
| 4.2 | **Floating-point mining reward → cross-implementation fork.** A reward computed by successive `*= 2.0/3.0` then truncated, compared by strict equality — any rounding drift splits the chain. | Integer-only reward table by height; never recomputed in floating point. |
| 4.3 | **Non-deterministic difficulty, stale after reorg.** After a pop, difficulty is recomputed only when `numBlocks % LOOKBACK == 0` — otherwise it keeps the popped chain's value (which in turn invites hard-coded per-height exceptions). | Difficulty is a pure deterministic function of prior headers, recomputed after every add **and** pop, never read from a stored field. |
| 4.4 | **Merkle sort mutates the block.** Sorting the caller's transaction list in place during validation means transaction order is not committed by PoW; odd leaf counts are also easy to get structurally wrong. | Order-preserving Merkle on a copy; order committed in the block hash (§3.6). |
| 4.5 | **Incomplete block hash.** A preimage that omits `id` and `numTransactions`, with the PoW algorithm chosen from an uncommitted `id`. | Full-header preimage (§3.1); single algorithm from genesis, no uncommitted switch. |
| 4.6 | **Weak anti-replay.** A content hash with no account nonce and no chain-id, and an anti-replay key that includes the signature, so Ed25519 malleability allows double execution. | Transactions identified by the **signature-free** content hash; **account nonce + chain-id** in the signed preimage. |
| 4.7 | **Weak time validation.** "Future" bounded by a Sybil-manipulable network-median time; median-time-past over only 10 blocks (miners can push future timestamps to reject honest blocks). | Future bounded by the **local clock**; wider MTP window; single algorithm; documented. |
| 4.8 | **Missing chain-linking.** `lastBlockHash` left unchecked over the early blocks → massive forks. | `lastBlockHash` and expected `id` validated from block 2, before any execution; covered by a two-node fork test. |
| 4.9 | **Deadlock + unlocked shared state.** Opposed lock orders (mempool↔blockchain) deadlock; getters read `BigInt` work without a lock (torn reads). Lock-ordering and memory-safety patches dominate the fix history of such nodes. | Chain state behind a single lock order; no unsynchronised getter over mutated state. |
| 4.10 | **Unbounded network inputs (DoS).** Trusted `numTransactions` with no bound (heap over-read/OOM); handlers without `return` after `end()` disabled range/rate guards (`/sync` amplification); remote divide-by-zero; unbounded Pufferfish cache; costly PoW computed before cheap checks. | Bounded bodies and response sizes; range endpoints hard-bounded before work; per-client rate limiting; PoW checked last; bounded caches (§5, §7). |

---

## 5. Transaction model and execution

### 5.1 Transaction

A transaction commits, in its signed preimage, to the `chainId` **and** a per-sender
**account nonce**. The chain-id prevents cross-network replay; the sequential nonce
prevents replay and ordering ambiguity within a network. A transaction's identity for
deduplication is its **signature-free content hash** — immune to Ed25519 malleability.

Amounts and fees are integers (base units, scale 10 000 → "RHZ"). They are conceptually
**unsigned**: any negative amount or fee is rejected, because a negative withdrawal
would mint money for the sender and a negative deposit would drive the recipient's
balance below zero.

A transaction has a **kind**: `TRANSFER` (the default, unchanged), the contract kinds
`DEPLOY` (install contract code) and `CALL` (invoke a contract), the data-box kinds
`BOX_CREATE`/`BOX_UPDATE`/`BOX_SPEND`/`BOX_COLLECT` (§5.5), or the native-token kinds
`TOKEN_MINT`/`TOKEN_TRANSFER`/`TOKEN_BURN` (§5.6). Every non-transfer kind carries a
variable-length `data` payload and the gas fields (`gasLimit`, `gasPrice`) in its signed
preimage and wire format, so a transfer is byte-for-byte what it was before contracts
existed; the box and token kinds reuse that same suffix with the gas fields pinned to zero
(they run no VM). Every transaction is self-delimiting on the wire, so a block still packs
variable-length transactions back to back, and the whole block is bounded by
`maxBlockSizeBytes` (§5.4).

### 5.2 Transactional execution

The `Executor` validates then applies a block's transactions:

1. **Structural pass** (no state touched): exactly one coinbase whose amount equals the
   expected reward at that height (integer, never a floating-point compare); every other
   transaction targets this chain, has a valid signature whose key matches the sender
   address, is not a duplicate (in-block or already executed), and has amount/fee ≥ 0.
2. **Application pass** (transactional): balances go through a **checked-arithmetic**
   ledger. Insufficient balance (underflow) and 64-bit overflow are both rejected
   cleanly with **full rollback** — unchecked `uint64` arithmetic is how a
   careless ledger lets a withdrawal below zero wrap around and inflate balances.

Money is conserved: each transaction is debited then credited, and the coinbase is
pinned to the height's reward.

### 5.3 Economics

**The supply-targeted logarithmic curve.** The block subsidy is a function of the chain's own
header-committed circulating supply and of the chain's height: `R(S, h) = c · ln(S*(h)/S)`,
evaluated in integer-only arithmetic so independent implementations cannot disagree and fork the
chain (the fix for a `double`-based reward). `S*(h)` is the supply target — a function of
height alone (below), pinned at its peak `S*_peak` (mainnet: `2 997 924 580 000` base units —
299 792 458 RHZ, the speed of light in km/s as an exact SI integer) until the scheduled decay
starts; `c` is a calibration coefficient fixing the convergence timescale. As circulating supply
`S` rises toward `S*(h)` the reward falls logarithmically and reaches exactly zero once
`⌊c · ln(S*(h)/S)⌋` truncates to `0`; above it the raw value mirrors negative and the clamp (below)
pays the floor instead — supply asymptotes rather than being forbidden to exceed the target.

This corrects a second common risk beyond floating point: a purely height-based decay
schedule is blind to the chain's actual monetary state — a schedule tuned for one launch
allocation keeps minting on the same clock even if the real circulating supply ends up far from
what the schedule assumed. A supply-targeted rule self-corrects: it always measures distance from
the real target, read from the header the chain already carries (feature 01's committed `supply`
field), never from an assumption baked in at genesis.

**The decaying supply target `S*(h)`.** A fixed target is itself blind to time: it asks a chain
that has already converged to keep minting the full logarithmic tail forever. The target therefore
decays, on a schedule fixed by five per-network constants (never voted, never
environment-configurable): the peak `S*_peak`, a decay-start height `H_d` (`0` = never — the
`powUpgradeHeight` polarity), an epoch length `E` in blocks, a per-epoch ratio `num/den`, and a
floor `S*_floor`. The schedule is:

```text
targetAt(h):
    if H_d <= 0 or h < H_d:  return S*_peak          (exact; no arithmetic)
    e = (h − H_d) / E                                  (completed epochs, floor division)
    if e >= E_f:             return S*_floor
    t = S*_peak
    repeat e times:  t = t * num / den                (checked multiply, then floor division)
                     if t <= S*_floor: return S*_floor
    return t
```

where `E_f` (epochs to the floor) is the smallest `e ≥ 0` with `T(e) ≤ S*_floor` computed by this
same iteration — never the continuous closed form `ln 2 / ln(den/num)`, which disagrees by one
step at the shipped calibration (554 vs the exact 555). The target is a pure function of height:
total, non-increasing, strictly positive, costing at most `E_f` iterations, identical on every
node, and needing no rollback code on a reorg. The bound is slack rather than tight: the
recurrence above is tabulated at construction (556 entries on mainnet), so evaluation is an array
read, and only a calibration needing more than 65 536 epochs iterates at all. Evaluation against
the live target never
regenerates the emission table: `raw(S, T) = raw_peak(⌊S × S*_peak / T⌋)` — the peak-generated
table evaluated at the scaled argument, the product computed with an arbitrary-precision
intermediate and narrowed with a checked conversion that throws (never wraps). Measured against a
table regenerated at `T`, the scaled evaluation agrees to within ±1 base unit (research.md
Decision 1); the short-circuit `T == S*_peak` makes every pre-decay evaluation bit-for-bit the
pre-feature arithmetic.

**Generation (build time, integer-only).** The curve is a stepped table of `N` uniform positions
over `(0, S*]`, generated once when a network's parameters are constructed, from three published
constants — `S*`, `c`, `N` — never shipped as data, never voted, never derived at runtime. For
step `i ∈ [1, N]`: position `S_i = i · ⌊S*/N⌋`, value `table[i] = ⌊c · ln(S*/S_i)⌋`.

`ln` of the ratio `S*/S_i` is computed by a fixed-point successive-squaring algorithm, entirely in
arbitrary-precision integer arithmetic (`BigInteger`), never floating point:

1. Scale the ratio to a 64-bit fixed-point mantissa (`⌊ratio · 2^64⌋`) and read its integer
   `log2` directly off the scaled value's bit length — the mantissa now sits in `[1, 2)`.
2. Extract 63 fractional bits of `log2` by repeated squaring: square the mantissa and floor back
   to the 64-bit scale; if it overflows back into `[2, 4)`, emit a `1` fractional bit and halve
   the mantissa back into `[1, 2)`, else emit `0`. Every truncation in this loop floors — the one
   place a naive port most often disagrees bit-for-bit.
3. Convert `log2 → ln` by multiplying the accumulated fixed-point `log2` value by the published
   constant `LN2_Q62 = ⌊ln 2 · 2^62⌋ = 3 196 577 161 300 663 914` (since `ln x = log2 x · ln 2`),
   then multiply by `c` and floor-shift back to an integer.

The final value is asserted to fit in a `long` (throws otherwise — a misconfigured profile fails
at construction, never mints garbage). Below the first step (`S < S_1`, including `0`) the curve
holds `table[1]` (a monotone extension, unreachable on a well-formed chain since supply never
falls below the pinned genesis supply `S₀`).

**Evaluation (per block, O(1), no `BigInteger`).** One implicit point beyond the table,
`S_(N+1) = S*` with `table[N+1] = 0` (exact — `ln(S*/S*) = 0`), is what the last real segment
`[S_N, S*)` interpolates against. This closes a gap a literal step-only reading leaves open
whenever `N` does not divide `S*` evenly (the mainnet case — `S*/256` has a remainder): without
it, the curve is undefined on the stretch between the last generated step and the target itself.
With it, the curve is continuous and reaches exactly zero at `S*` by construction, not special
case:

- `S < S_1` → `table[1]` (below-floor extension).
- `S_i ≤ S < S_{i+1}` (using the implicit point above for `i = N`) → linear interpolation with an
  explicit floor toward negative infinity (the table is non-increasing, so a segment's slope can
  be negative — truncation-toward-zero division rounds the wrong way here):
  `raw(S) = table[i] + ⌊(table[i+1] − table[i]) · (S − S_i) / (S_{i+1} − S_i)⌋`.
- `S ≥ S*` → the negative branch, by ratio mirroring on the same table:
  `raw(S) = −(interp(U) + 1)`, where `U = ⌊S* · S* / S⌋` (a 128-bit-safe intermediate — `S*`
  squared overflows a 64-bit `long`) — **except** exactly at `S = S*`, where `U = S*` and
  `raw(S*) = 0` exactly (`ln(1) = 0` is an exact integer; nothing was truncated away, so no
  correction is needed). The `+ 1` correction elsewhere is not decorative: `interp(U)` is already
  the *floor* of a magnitude the table truncated at generation and/or interpolation time, and
  negating that floor as-is would recreate the same "floors to zero" stretch the positive side
  truncates across — collapsing the negative branch to exactly `0` across a wide band immediately
  above `S*`, rather than the strictly negative, total function the design requires. `raw()`
  wants `⌊−trueValue⌋` (the *ceiling* of the truncated magnitude), which is `interp(U) + 1` in
  every case but the one exact-integer point above. `U < S*` always holds, so `interp(U)` is
  always in range, and the function is total and monotone non-increasing over the entire `long`
  domain.

**Clamping and dispatch.** Consensus never pays below the miner revenue floor — a single clamp site
applies `max(R_min, raw(S))` where the reward enters the block/uncle/nephew computation. `R_min`
(800 base units on mainnet, see the calibration record) is the consensus-guaranteed minimum subsidy:
at every curve-active height and every supply the scheduled base reward is `≥ R_min > 0`, and from
`S ≈ 0.9669 × S*` onward — the last ~3.3 % of the approach and everything beyond it — the schedule
is a flat `R_min` (the floor is not an edge case, it is the endgame regime). The raw, unclamped
value stays observable for tests (and a later feature's burn accounting); only the clamped value is
ever minted, and uncle/nephew rewards floor *through* this base — there is no second clamp site.
Height gates *which* rule governs: below a per-network activation height (`0` =
never scheduled — the same polarity as the Pufferfish2 cost-upgrade height, §3.2) the legacy
geometric rule below applies unchanged; at or above it, the curve applies. The shipped schedule:
**mainnet activates at height 1** — heights are 1-based and genesis (height 1, `GenesisBlock.
GENESIS_ID`) pays no coinbase at all, so height 2 is the first block that pays any coinbase, and
activation at height 1 means the curve already governs by the time that first coinbase is paid: it
pays the calibrated curve value rather than a geometric leftover; mainnet is pre-launch, so nothing
already-mined is being reinterpreted. **devnet activates at height 1** too —
`scripts/local-testnet/start.sh` runs devnet, and a local network an operator actually watches must
mint under the same rule mainnet mints under to be representative. **testnet never activates**
(`0`) — it is the test-shaped profile, not a deployed network with operators to notify, and keeping
it inactive exercises the retained geometric rule below and keeps the existing test suite's reward
baseline deterministic.

**Calibration record (mainnet).** Calibrated for a `τ ≈ 20`-year convergence timescale against
the provisional genesis supply `S₀ = 1 000 000 000 000` base units (100M RHZ, feature 02):

| Quantity | Value |
|---|---|
| Peak supply target `S*_peak` | `2 997 924 580 000` base units (299 792 458 RHZ) |
| Coefficient `c` | `23 750` base units |
| Table steps `N` | `256` |
| Relaxation time `τ_blocks = S*/c` | `126 228 403` blocks ≈ 20.0003 years |
| Decay schedule | start `H_d = 126 144 000` (20 years at 5 s, one relaxation time `τ`); epoch `E = 1 576 800` blocks (one quarter); ratio `799/800` = **0.4991 %/year**; floor `S*_floor = 1 498 962 290 000` = `S*/2` (149 896 229 RHZ) |
| Epochs to floor / arrival | `E_f = 555` (measured by the normative iteration; the closed form's 554 is the documented off-by-one), `H_f = 1 001 268 000` — 138.8 years after decay starts |
| Per-epoch subsidy reduction `D` | `30` base units (`⌈c · ln(800/799)⌉ = ⌈29.7⌉`) — the maximum amount one completed epoch can reduce the subsidy by at a fixed supply; measured worst case at this calibration is exactly `30`, at `S₀` |
| Burn needed for the supply to track the target | ≈`2 003 538` RHZ/year — the target's fall (`≈1 498 962`) PLUS the floor's own tail issuance (`504 576`), because a record that omitted the floor's minting would understate the required flow. At feature 08's shipped 50 % burn share that is ≈4.0M RHZ/year of fee flow — **not met at launch** and not met for a long time; the burn rule itself is normative below, but it is inert until the chain carries real economic traffic |
| Launch reward `R₀ = c · ln(S*/S₀)` | `26 075` base units ≈ 2.6075 RHZ/block — ≈6.1% below the geometric schedule's 2.7777 RHZ/block launch reward, inside the 10% least-surprise band (SC-004) |
| Miner revenue floor `R_min` | `800` base units (0.08 RHZ) ≈ `R₀/32.6` — from the low-subsidy security analysis (feature 05): rewriting the `maxReorgDepth = 120`-block finality window at `minDifficulty = 16` costs `120 × 2^16 = 7 864 320` hashes, so under feature 03's zero clamp the subsidy reaching the truncation band collapses honest hashrate's revenue reason to zero exactly when the chain carries the most value. The floor keeps the protocol-guaranteed security budget `≥ 800` base units/block (≈ 1 382 RHZ/day) forever. Crossover at `S ≈ 0.9669 × S*` (`ln(S*/S) = R_min/c ≈ 0.0337`); from there on the schedule is a flat `R_min` |
| Tail emission (consequence, deliberate) | Under the floor issuance never terminates: supply crosses `S*` and keeps growing until feature 08's burn counterbalances it. An **uncle-free** block mints exactly `R_min` ≈ 504 576 RHZ/year ≈ **0.168 % of `S*` per year**; that is the floor of the rate, not a cap. Uncle and nephew rewards derive from the floored base (§3.6), so a block carrying the maximum `maxUnclesPerBlock = 2` uncles at zero difficulty deficit mints `R_min · (1 + 2 · (1/2 + 1/32)) = 2.0625 · R_min`, and the tail rate is bounded by **0.347 % of `S*` per year** in the worst case. Below `S*` this uncle contribution was always part of issuance; what the floor changes is that it no longer vanishes above `S*` (feature 03's zero clamp made every term zero there). The cap becomes a soft attractor supply slowly drifts above — permanent, rate-bounded security funding in exchange (research.md Decision 3/5) |
| Terminal supply (raw curve only) | `S* − 127 289 756` base units (≈ `S* −` 12 729 RHZ) — the first supply at which `⌊c · ln(S*/S)⌋` truncates to exactly `0`; found by exhaustive search over the generated table, not a closed form (the continuous first-order estimate `S*(1 − e^(−1/c))` only approximates it). Under the floor this is a property of `raw()` alone and no longer a supply the chain stops at: the *minted* reward is `R_min` long before this point (from the crossover above) and stays there. |
| Reorg continuity — two separately named bounds | Two chain tips whose committed supply diverged within a 120-block reorg window (the maximum reorg depth, §3.7) mint rewards that differ by at most the SUM of two independently published terms, stated separately so neither is mistaken for the other: **(1) the curve's interpolation term — ≤ 1 base unit** (the continuous first-order estimate `(c/S₀) · ΔS` is negligible, but two evaluations landing in different interpolation segments each carry independent floor rounding, which can compound to exactly one base unit — never more, exhaustively verified — even where the continuous estimate rounds to zero); and **(2) the per-epoch decay term — ≤ `D = 30` base units**, the headroom a reorg window that spans a decay-epoch boundary can contribute. Note `≤`, not `<`, in both: the proven bounds are inclusive |

`N = 256` uniform steps keep interpolation fidelity comfortably under one base unit across the
economically reachable domain `[S₀, S*]`, at 2 KiB of generated constants — the table *is* the
consensus definition (there is no separate "true" continuous curve at consensus to approximate;
the interpolation error bound is an economics-fidelity figure, not a tolerance against some other
ground truth).

**Cadence coupling (retained warning).** Like the geometric schedule's decay epoch below, `τ` is
denominated in *blocks*, not wall-clock time: `τ_blocks` is derived from `τ` years and
`desiredBlockTimeSec`, never hardcoded, so a future cadence change forces `c` to be recalibrated
alongside it — the same class of bug the geometric schedule's cadence-relative calibration test
(`emissionScheduleIsCalibratedForTheBlockCadence`) has always guarded against, now guarding the
curve too.

**Reproducibility.** The generation and evaluation algorithm above is the complete, normative
specification — an independent implementation that follows it exactly reproduces every value
bit-for-bit. `lib-core/src/test/resources/emission/curve-vectors.json` is the published
implementer-facing artifact for the peak curve: the header constants plus 327 `(supply → rawReward)`
pairs — every step boundary, both domain edges, a dense sweep of `[S₀, S*]`, the truncation region,
and negative-branch samples, all 64-bit quantities as decimal strings (never bare JSON numbers,
which lose precision above 2^53 for a JS consumer). Its sibling
`lib-core/src/test/resources/emission/target-decay-vectors.json` pins the decaying target the same
way: the decay constants and derived values in its header, `(height → target)` pairs across the
peak plateau, the decay-start boundary, the epoch boundaries and the floor arrival, and
`(height, supply → rawReward)` pairs for the decayed evaluation. An implementation passes iff
every vector matches exactly. Both artifacts are test vectors — nothing in the node reads them at
runtime.

**The native coin burn (normative; feature 08).** At every curve-active height the block
destroys `burned(h) = min(⌊pool(B) × βₙ/β_d⌋, debt(h))` base units, where:

- **pool(B)** is every base unit the block credits the block miner that was **not freshly
  minted** — declared transfer, box and token fees, contract gas revenue (`gasUsed × gasPrice`,
  charged on revert too), and box storage rent — the rent a `BOX_COLLECT` charges included, paid
  to the miner whichever recipient the collect names — accumulated at the credit sites in
  application order, identical on every node. Excluded by construction: the coinbase subsidy,
  uncle and nephew rewards, box released value (the remainder of an abandoned box credited to
  the `BOX_COLLECT` collector, never its rent), contract
  native payouts, and a successful call's attached value. The pool is never persisted, never
  published, never in the state root.
- **βₙ/β_d** is a pinned per-network fraction — mainnet `1/2`; guards `0 ≤ βₙ < β_d` refuse a
  profile at construction. A 100 % share is refused as a calibration: it is the empty-block
  failure mode (every mined fee burns itself, so no rational miner includes transactions).
- **debt(h) = max(0, parentSupply + minted(h) − S*(h))** is the **carried burn debt** — derived,
  a pure function of the parent header and the height. Nothing is accumulated, nothing is
  committed, nothing is persisted: what a block does not burn stays in supply and reappears in
  the next block's debt, so a reorg needs no debt rollback code.
- Exactly one floor division, at one site; per-transaction amounts are untouched.

The committed supply identity becomes `block.supply = parent.supply + minted(h) − burned(h)`,
with `burned(h)` **recoverable from two headers** (`parent.supply + minted(h) − block.supply`) —
so no header field, no wire change, no codec change and no prefix-closure rule are added.
Enforcement splits like the state root: a header-only bound
`0 ≤ parent.supply + minted(h) − block.supply ≤ debt(h)` runs pre-PoW in both gates through one
shared rule (`SupplyGate` — the three duplicated 002-era gates collapsed onto it), collapsing to
exact equality wherever `debt = 0`; the exact identity is checked post-execution, beside the
state-root check, with the block fully rolled back before rejection (a documented, bounded
relaxation of the cheapest-first invariant — the pool is execution-dependent, and the inflation
direction stays pre-PoW). Application is ONE withdrawal from the miner after the uncle rewards;
reversal rides the existing ledger undo journal, and the journal-less fallback re-derives the
identical burn from the block's own committed values — apply and rollback are exact inverses at
every reorg depth to `maxReorgDepth = 120`. Destroyed coin has no ledger entry, no burn address,
no state-root record.

**Floor safety (structural).** `burned ≤ pool` by construction, and the pool excludes every
minted term, so miner revenue never falls below `R_min` — feature 05's clamp remains the only
clamp — and adding a fee-paying transaction is strictly profitable (the kept fraction
`(β_d − βₙ)/β_d` is strictly positive; a 1-base-unit fee at `β = 1/2` rounds to a 0 gain, so
"strictly" holds from the second base unit on). Burn-funded subsidy manipulation stays
unprofitable below full hashrate: the guard `c ≤ S*_floor` bounds the raw reward's rise from a
burn of ΔS at `≤ ΔS`, so an attacker with hashrate share α recovers at most `α·ΔS` — strictly
less than it cost for every α < 1.

**Honest bound: a soft attractor, not a peg.** Nothing forces supply to track the falling
target. At the shipped calibration supply must fall ≈`2 003 538` RHZ/year to track `S*(h)`; at
`β = 1/2` that requires ≈`4 007 076` RHZ/year of burn-pool flow (≈`10 977` RHZ/day): fees,
contract gas revenue and box rent, collected rent included. That is a requirement, not a measured
flow; against a launch subsidy of ≈`45 100` RHZ/day the burn is inert until the chain carries real
economic traffic, and converges only once fee flow is a meaningful fraction of the subsidy. The
target is a soft attractor the mechanism pushes supply toward, never a cap and never a peg.

**The legacy geometric rule (below activation).** Retained for every block below an activation
height, and permanently on a profile that never schedules one (testnet), the subsidy decays
geometrically (×2/3) once per epoch, in integer arithmetic, so issuance stays bounded and
deterministic. Total issuance is
the geometric series `epochBlocks × initialReward × 3 ≈ 100M RHZ`.

The decay epoch is denominated in *blocks*, so its real-time length depends on the block rate.
A 666 666-block epoch, tuned for a 90 s block, spans about 1.9 years — but only **38 days at
5 s/block**. Left unscaled, the whole subsidy would drain in a few years, with the first epoch
alone (a third of all coins) emitted in ~5 weeks — a launch-fairness and mining-incentive
collapse, even though the *total* supply is unaffected. Rhizome therefore rescales both knobs by
the cadence ratio (×18 = 90/5) so the **real-time schedule is preserved** regardless of block
rate:

| | Reference (90 s) | Naïve at 5 s | **Rhizome (5 s)** |
|---|---|---|---|
| `rewardEpochBlocks` | 666 666 | 666 666 | **~12 000 000** |
| `initialReward` | 50 RHZ | 50 RHZ | **2.7777 RHZ** |
| Epoch in real time | ~1.9 yr | 38 days | **~1.9 yr** |
| Subsidy dry-up | ~decades | ~few years | **~decades** |
| Emission at launch | 48 000 RHZ/day | 864 000 RHZ/day | **48 000 RHZ/day** |
| Total issuance | ~100M RHZ | ~100M RHZ | **~100M RHZ** |

Per-block rewards are small because there are 17 280 blocks per day; daily and total
emission match the intended economics.

**Fees and mempool policy.** Fees are consensus-*optional* — a block may include a zero-fee
transaction and still be valid — but relaying and block-building enforce a mempool policy that
keeps spam expensive. On mainnet every admitted transaction must promise the miner at least
`minFee` (10 base units = 0.001 RHZ; for a contract `CALL` the declared gas budget
`gasLimit × gasPrice` counts toward the floor), while testnet sets `minFee = 0` so local devnets
transact with unfunded fees. The block builder then fills a block **greedily by miner revenue** —
fronting each sender's ready nonce run, with deterministic tie-breaks — rather than in raw
address order, so a fee market forms under contention instead of first-come ordering.

**Committed circulating supply.** A header may additionally commit the circulating supply as of
that block — the running total of everything minted so far, and the curve's sole input (above).
What changes is that the running total becomes an observable, verifiable fact carried in the
header itself, rather than a quantity only obtainable by replaying every block from genesis. Each
block commits `supply = parent.supply + minted(block)`, where `minted(block)` is the dispatched
`miningReward(h, parentSupply)` — geometric below activation, curve value at or above it — plus,
for each referenced uncle, its work-scaled uncle and nephew reward (§3.7's `>>>`-shift scaling) — one
formula (`Issuance.minted`), checked both in the structural pass of `addBlock` (§3.5) and,
header-only, in `HeaderChain.validate`
before a single byte of the block body is downloaded. Genesis commits
`supply = LedgerSnapshot.totalSupply()`, the sum of seeded balances — 0 for testnet/devnet's
default empty snapshot; on mainnet, the pinned, non-zero `S₀` of the shipped allocation (§8),
checked against the loaded snapshot before this figure is ever committed. The commitment is
prefix-closed (§7.1): a chain commits supply at every height from
genesis or at none, so there is no mid-chain opt-in and no silently dropped commitment. Because
the figure lives entirely in the header, a reorg needs no supply-specific rollback of its own —
the popped-to header's committed value already is the correct supply at that height.

### 5.4 Smart contracts

Contracts are **WebAssembly**, run on the pure-Java [Chicory](https://github.com/dylibso/chicory)
runtime — no JNI, no native dependency, deterministic across nodes because every node
executes the same interpreter. A contract imports a small host ABI from module `env` —
`storage_read`, `storage_write`, `set_output`, `emit_log`, the call context
(`get_caller`, `get_input`, `get_value`, `get_self`), and `call_contract` — and exports
a `call` entry point; the WASM sandbox denies it any other I/O. Reference contracts
(real Rust→WASM, driven through consensus in the tests) exercise the whole ABI: a
fungible token (`contracts/token.rs` — mint, transfer, allowances via
`approve`/`transfer_from`, `transfer`/`approve` events; `transfer_from` *traps* on an
insufficient allowance or balance so composing contracts observe the failure), a
self-contained constant-product AMM (`contracts/amm.rs`), a token-backed AMM pair
(`contracts/pair.rs`) that pulls and pays two real tokens via `call_contract` along
`x*y=k`, and a fair-launch launchpad (`contracts/launchpad.rs`) that sells the token it
holds for attached native coin, reverting when it cannot deliver so the buyer's coin
only moves when tokens do. Rounding out the suite, an **agent wallet**
(`contracts/agent_wallet.rs`) is account abstraction for autonomous agents: a contract
account whose owner drives arbitrary calls through it (`exec` — the wallet is the
callee's caller, so it owns tokens and positions), and can grant **session keys** —
other addresses allowed to move at most a capped amount of one token out of the wallet,
decremented per spend and revocable at any time. An AI agent operates with its own key
inside a hard budget; it never holds the treasury's keys.

**Cross-contract calls.** `call_contract(addr, input) -> output | -1` lets a contract
drive another (a callee sees the calling *contract* as its caller). Each call frame runs
against its own store overlay, flushed into the parent frame only on success — so a
failed sub-call leaves no trace, and a caller that reverts after a successful sub-call
discards the sub-call's writes with its own: nested state is atomic with the top-level
call. Gas is shared across frames (true forwarded gas — a sub-call cannot resurrect a
spent budget), call depth is bounded (8), and reentrancy is refused outright — a callee
already on the call stack returns failure to the caller instead of executing, closing
the classic DeFi exploit class by construction. Logs from sub-frames survive only if
every enclosing frame succeeds, each stamped with its emitting contract.

**Event logs.** `emit_log(topic, data)` records an event during a call — the channel
autonomous agents watch to react to on-chain state. Logs are gas-metered, kept only when
the call succeeds, and never read back by contract code, so they carry no consensus weight
beyond the gas paid. The processor collects each block's logs (dropping them exactly on a
reorg, like contract state), and the node exposes them three ways: `GET /logs?height=N`
(one block), a height-cursor scan `GET /logs?fromHeight=N` whose `toHeight` is the next
cursor, and **live push over Server-Sent Events** at `GET /logs/stream` — one heartbeat
comment per applied block (a natural keepalive at the 5-second cadence, whatever path
the block arrived by: submit, gossip, sync or local production) and one `data:` event
per log, with the block height as the SSE event id. A subscriber that cannot keep up is
disconnected rather than buffered without bound, and resumes exactly where it left off
via the `fromHeight` cursor — push for liveness, cursor for correctness.

**Gas.** Every executed instruction is charged via the interpreter's execution listener,
and every host call is charged on top, so a contract that loops forever is aborted
deterministically at the same step on every node rather than hanging one. Out-of-gas is a
clean, identical failure everywhere. Every call — and every read-only dry run — also pays an
intrinsic `CALL_BASE + input bytes × PER_BYTE` before dispatch (500 plus one per input byte), so a
call that fails *before* metering begins (an unknown contract, or a gas limit too small to run a
single instruction) still costs the validator that runs it and can never be a free, repeatable
load, and a call that reverts at once still pays for the input bytes it made every node carry: the
mempool ranks a call by its gas price per byte, and the block pays the miner `gasUsed × gasPrice`,
so a call pays at least `gasPrice × (500 + input bytes)` however it ends. A gas limit below that
intrinsic cost fails as out of gas, consuming the whole limit and changing no state.

**Deploy and call.** A `DEPLOY` installs code at a deterministic address —
`SHA-256(deployer ‖ nonce)[:25]`, so addresses are predictable and collision-free. A
`CALL` runs the target's `call` export with the transaction's input and any attached
value. The consensus core never depends on the WASM runtime: the `Executor` invokes a
`ContractProcessor` **interface** (implemented in the VM module), so lib-core stays free
of Chicory.

**Fees and atomicity.** The caller must be able to afford `value + gasLimit × gasPrice`.
It always pays `gasUsed × gasPrice` to the miner — even on revert or out-of-gas, the work
was done (Ethereum-style) — while the value transfer and the contract's storage writes
apply only on success. A reverted contract call is still *included* in its block and pays
gas, but does not invalidate the block; only an unaffordable or malformed contract
transaction fails the block. Contract storage is staged in a per-block session that
flushes to the store only when the block is accepted, and a per-block **undo journal**
(each written key's prior value) plus **receipts** (gas used, success) let a reorg reverse
both the contract state and the contract-transaction ledger effects **exactly** when a
block is popped — so contract state moves atomically with its block.

**Bounds.** Contract payloads are variable length, so a block is capped at
`maxBlockSizeBytes` (4 MiB) — checked before any expensive work — and the block builder
stops adding transactions before crossing it, so a payload-laden block can never be a
download or storage denial of service.

### 5.5 Data boxes

Contract key/value storage is anonymous and untyped — good for a contract's private
bookkeeping, poor as a place for an **autonomous agent to keep information other parties
can find, read and prove**. Rhizome adds a **data box**: a first-class, addressable state
object, inspired by Ergo's extended-UTXO box but adapted to this chain's account model and
WASM contracts rather than replacing them. It is the substrate for agent memory,
directories, and oracles.

**The object.** A box has a **stable 32-byte id** = `SHA-256(creator ‖ nonce ‖ "rzbox")`
— derived once from the creating account and its nonce (the domain suffix keeps it
disjoint from a contract address), so an agent references "its memory" or "the oracle box"
permanently. It carries an **owner** (an account or a contract), a **value** in base units
locked into the box, its `createdHeight` and `rentPaidHeight`, and up to **six typed
registers**: `BYTES`, `I64`, `BOOL`, `ADDRESS` (25-byte reference), `HASH32` (content hash
of an off-chain blob), and `STRING` (UTF-8). The protocol validates each register's shape
against its tag but attaches no meaning to the value — tags are annotations for readers
(agents, indexers, wallets). A box serializes to at most **64 KiB**.

This is deliberately **not** Ergo's design in two ways, both because Rhizome's constraints
differ. First, the id is **stable and the content mutable**, where an Ergo box is
content-addressed (its id changes on every update, forcing the ecosystem into a singleton-
NFT pattern to give an oracle a durable identity); with no authenticated-state leaf to
commit yet, Rhizome has nothing to gain from content-addressing and everything to gain from
a permanent handle. Second, a box is guarded by its **owner** — an account signature, or the
approval of the controlling contract — not by a script language: Rhizome already has a
Turing-complete guard (WASM), so Ergo's "self-replicating box" becomes simply "a box owned
by a contract," whose transition rules the contract enforces. The 64-KiB ceiling (versus
Ergo's 4 KiB) follows from the same reasoning: Ergo's limit bounds the size of its AVL+
inclusion proofs (the box *is* the leaf) and of script execution contexts, neither of which
applies here — the real bounds are the transaction wire cap (128 KiB) and the 4-MiB block.
Larger objects use a `HASH32` register over off-chain data, or chunk across boxes.

**Lifecycle.** Four transaction kinds operate on boxes, all deterministic (no VM, no gas —
paid by the ordinary fee):

- `BOX_CREATE` locks `value` into a new box at the derived id. The value **leaves the
  ledger** into the box (the chain's total money is now account balances *plus* box values).
- `BOX_UPDATE` (owner only) replaces the registers, optionally tops up the value, and
  settles the rent accrued so far first (below), advancing the rent clock by the periods paid
  — so touching a box keeps it alive at a real cost, never for free.
- `BOX_SPEND` (owner only) destroys the box and returns its value to the owner, less any
  accrued rent (capped at what the box holds).
- `BOX_COLLECT` charges storage rent (below).

**Anti-dust.** A box must lock at least `size × minValuePerByte`, so writing data on-chain
costs in proportion to the state it occupies from the moment of creation — essential when
the writers are programs. The locked value is a **refundable deposit**, returned on spend,
not a fee.

**Storage rent.** Rent accrues at `storageFeeFactor × size` for every **full `storagePeriodBlocks`
period** elapsed since the box's rent clock, and is charged out of the box's locked value **to the
block miner** — never back to the owner — on **every** operation that touches the box (`BOX_UPDATE`,
`BOX_SPEND` and the permissionless `BOX_COLLECT`), each settling all periods accrued so far. The
clock advances by the **whole periods paid** (`rentPaidHeight += ⌊elapsed / period⌋ × period`),
never to the current height: the part of a period already served is carried, not forgiven. This
closes three loopholes: an active owner touching the box for free with one zero-value update per
period (storing state permanently for nothing), an update one block short of every period that
charges nothing yet would reset the clock and keep the box uncollectable forever, and a deeply
overdue box shedding its debt one period at a time. After `storagePeriodBlocks` a box becomes
collectable: a collect recreates it with reduced value, its registers, owner and id preserved and
its rent clock advanced by the periods charged. If the charge would drop the value below the dust
floor, the whole box is collected and destroyed instead: **abandoned state is garbage-collected
economically**, and the collected rent gives miners a revenue stream that outlives the block
subsidy. A box funded at the minimum is recycled after roughly one storage period. Rent collection
is an *opportunity*, never an obligation; a block without it is valid.

`BOX_COLLECT` is **unsigned and self-authorized**, like the coinbase: the block producer
mints it, crediting the rent to the miner, so no private key is needed to run the
collector. The rent goes to the block miner whichever recipient the collect names, so it is
pooled for the burn (§5.3) like the rent of an update or a spend. It is bounded per block
(`maxBoxCollectsPerBlock`) and drawn from a rent-ordered **expiry index**, so selecting
collectable boxes is O(1) per box rather than a scan. Because a collect only ever touches an
already-expired box and credits the miner, plus at most the remainder of an abandoned box to a
named recipient, an unsigned, permissionless collect can neither steal nor forge.

**Data inputs.** A contract reads any box through a `box_read(id)` host call — the box is
**not consumed** (Ergo's data-input idea) and reads see boxes written earlier in the same
block. This is the contention-free oracle pattern: an oracle agent updates its box each
tick; any number of consumer contracts read it in the same block without racing for it, at
a flat cost, with no cross-contract call.

**Persistence and reorg.** Boxes live in RocksDB with owner and rent-expiry secondary
indexes and a **persisted per-block undo journal** — unlike the contract store's in-memory
journals, so box state is exactly restorable on a reorg even after a restart. A box op's
ledger effects (value locked or released) are reversed from per-block receipts, so a popped
block rewinds both box state and balances exactly, atomically with the block.

**Observability and tooling.** Box lifecycle events (`box.created`/`updated`/`spent`/
`collected`) ride the same feed as contract logs — `GET /logs` and the live SSE stream — so
an agent watches state changes with the machinery it already uses. `GET /box?id=` reads a
box and `GET /boxes?owner=` lists an account's boxes. For richer queries, a **declarative
scan** (EIP-1 style) registers a composable predicate over the owner and registers
(`equals`/`contains`, combined with `and`/`or`) at `POST /scan/register`, then
`GET /scan/boxes` returns the matching boxes in bounded, cursor-paged windows — using the
owner index when the predicate is owner-anchored, a full-table page otherwise; scans are
node-local, not consensus. Contract state is queryable without a transaction via a
**read-only dry run**, `POST /call_readonly`, which runs a `CALL` against committed state
and discards every write. The wallet gains `box-create`/`update`/`spend`/`show`/`list` and
`call-readonly`. Together with the agent wallet (§5.4), an agent on Rhizome has identity,
funds, **persistent addressable memory**, and real-time observability — the full on-chain
loop.

Boxes are committed in the **authenticated state root** (§5.7), so a light client can prove
a box against a block header without trusting a node.

### 5.6 Native tokens

A token launch should cost one transaction, not a contract deploy. Rhizome supports
fungible tokens two ways: as WASM contracts (`token.rs`, §5.4 — for tokens that need custom
logic) and, for the common case, as a **protocol-level native asset** with no contract and
no gas. This follows Ergo's native-token idea, but in Rhizome's account model rather than
Ergo's boxes: a token is an account-based balance map, not a value carried inside UTXOs —
which fits a chain whose ledger is already account-based and whose boxes are single-owner
cells, not multi-input/output UTXOs.

**The asset.** A token has a **unique 32-byte id** = `SHA-256(minter ‖ nonce ‖ "rztoken")`
(unforgeable and non-repeating, like a box id or contract address), a minter, a symbol and
name, decimals, and a current total supply. Balances are a per-`(token, address)` map held
alongside the native RHZ ledger — not inside boxes.

**Lifecycle.** Three deterministic transaction kinds, gas-free, paid by the ordinary fee:

- `TOKEN_MINT` creates a token — deriving its id from the minter and nonce, recording its
  metadata, and crediting the whole initial supply to the recipient. There is no way to mint
  the same id twice (the nonce never repeats), so supply is fixed at issuance unless the
  token is later burned.
- `TOKEN_TRANSFER` moves an amount of a token from the sender to `to`, checked against the
  sender's token balance.
- `TOKEN_BURN` destroys the sender's tokens, reducing total supply.

A token op moves **no RHZ** — the token amount lives in the payload and the RHZ `amount`
field must be zero; only the fee moves, to the miner. Balances live in the token store with
a **persisted per-block undo journal**, so a reorg reverses token state (and the fee)
exactly, atomically with the block — the same guarantee boxes and contracts get. Minter and
holder indexes back the queries `GET /token?id=` (metadata + supply), `GET /token_balance`,
and `GET /tokens?minter=`/`?holder=`; token lifecycle events (`token.minted`/`transferred`/
`burned`) join the log/SSE feed; and the wallet gains `token-mint`/`transfer`/`burn`/`show`/
`balance`/`list`. Reducing a memecoin launch to a single ~fee-priced transaction is the
"cheap token launches" goal, met without giving up the composability of contract tokens for
the cases that need it.

### 5.7 Authenticated state root

Every block header commits a 32-byte **state root** — an authenticated commitment to the
whole value state (the native ledger, all data boxes, and all token metadata and balances)
— so a **light client can prove any single state entry against a header** it trusts,
without holding or trusting a full node. This is the property Ergo buys with its AVL+ tree;
Rhizome uses a **sparse Merkle tree** keyed by `H(domain ‖ rawKey)`, whose leaf commits
`H(value)`. Nodes are **content-addressed** (a node is keyed by its own hash), which makes
them immutable and dedup naturally, and — the useful part — leaves every old root
resolvable, so reorg reversal is journal-free: reverting a block just moves the current root
back to the previous block's (kept per height in a small store).

**Determinism.** The root is a function of the binding *set* alone — independent of the
order changes are applied within a block — because a leaf commits its full key and sits at
its shortest unique prefix (proven by an order-independence test over shuffled inserts).
That means the node collecting a block's ledger/box/token changes need not canonicalise
their order; any node re-deriving the block arrives at the same root.

**Production and validation.** A block a node produces is applied to compute the resulting
root, which is stamped into the header *before* the proof-of-work is solved, so the PoW
binds it (the header hash commits the state root when set — a stateless block, produced
without the accumulator, hashes exactly as before). Every receiving node re-derives the root
by applying the block and **rejects a header whose committed root doesn't match**, rolling
the block back fully (ledger, box, token and accumulator state) — a state-root mismatch is a
first-class block-invalidity, exercised by a tamper test. On a reorg the root rewinds with
the block.

**Light-client proofs.** `GET /state` returns the current root; `GET /state/proof?domain=…&
key=…` returns the value hash and the sibling hashes along the path. A client re-derives the
SMT key from `(domain, rawKey)` and folds the siblings to check it against a root it already
trusts — the stateless verifier is a few lines and needs nothing else. A genesis seed commits
the snapshot balances so block 2 builds on them.

Committed today: **the full state** — ledger balances, **account nonces**, boxes, token
metadata/balances, and **contract code and key/value storage** — so a light client can prove
any of them against a header (`GET /state/proof?domain=…` covers all seven domains). The
account-nonce domain (§6.5) was added so a snapshot-bootstrapped node obtains replay-protection
state **verifiably** rather than on trust — the one deliberate change it makes to every root,
free while the chain is pre-launch. This root is what makes **snapshot bootstrap**
trust-minimised: a new node rebuilds a recent state tree and accepts it only when it reproduces
the root committed in a proof-of-work-validated header (§6.4).

### 5.8 Miner-voted parameters

The box economic parameters are not frozen: miners **vote** to adjust them within bounds,
without a hard fork. Each block header carries an `int` **vote** (committed in the header hash
only when cast, so an abstaining block is unchanged): `±1` for the storage-rent factor, `±2`
for the anti-dust `minValuePerByte`. At each **voting-epoch** boundary the engine tallies that
epoch's votes and moves a parameter one bounded step when the net vote exceeds half the epoch
— the change taking effect the next epoch. Both parameters are **floored at 1**: the vote can
lower the storage-rent factor or the anti-dust `minValuePerByte` but never to 0, since a
majority voting either to zero would make permanent on-chain storage free — unbounded state
bloat that the voters, who do not carry the storage cost, would not internalise. The current
values are **derived from chain
history** (like difficulty): kept as a per-epoch-boundary snapshot recomputed from the epoch's
block votes, so a reorg across a boundary simply drops that snapshot and restores the previous
values — reorg-safe with no reversible tally. The box processor reads the live values at
execution time, so every node validates a block with the parameters in force at its height;
`GET /info` reports them, and a miner sets its vote with `RHIZOME_VOTE`. Only economic
parameters are votable (not supply or the PoW) — governance over fees, not money.

### 5.9 Post-quantum posture

**Rhizome is not quantum-resistant, and does not claim to be.** Transactions are authorised by
Ed25519, which Shor's algorithm breaks outright on a cryptographically relevant quantum computer
(CRQC). This section states what is exposed, what is not, and what the chain does *today* so that
a migration remains possible later.

**What breaks.** Only the signature scheme. Every other cryptographic component is either already
quantum-safe or degrades gracefully:

| Component | Primitive | Under a CRQC |
| --- | --- | --- |
| Transaction authorisation | Ed25519 | **Broken** (Shor) |
| Proof of work | Pufferfish2 → SHA-256 | Grover's quadratic speedup, largely consumed by error-correction overhead and the fact that Grover does not parallelise; memory-hardness penalises it further |
| Merkle tree, txids, state root | SHA-256 | ~128-bit security |
| Address body | RIPEMD-160 | ~80-bit preimage security |
| Peer authentication | Bearer tokens (symmetric) | Unaffected |
| Block authentication | Proof of work only — blocks are **not signed** | Unaffected |

The blast radius inside the code is correspondingly small: there is exactly **one** signature
verification site in production code (`TransactionImpl.signatureValid`). Rhizome has no validator
keys, no signed peer handshake and no signed snapshots, so a scheme migration touches the
transaction format and nothing else in consensus.

**What the account model costs us.** Addresses are hashes of public keys, so an address that has
never spent does not reveal its key. But Rhizome is account-based: the balance stays at the same
address after a spend, and every transaction publishes `signingKey` on-chain permanently. **From
its first outgoing transaction, an account is exposed forever.** This is structurally weaker than
a UTXO chain, where value migrates to a fresh change address. There is no code fix for it; the
mitigation is migrating before a CRQC exists.

**Why we are not switching schemes now.** Signature agility is cheap; post-quantum signatures are
not. Against the 4 MiB block cap and the 90-second target interval:

| Scheme | Signature | Public key | Transaction | Tx/block | Tx/s |
| --- | ---: | ---: | ---: | ---: | ---: |
| Ed25519 (current) | 64 | 32 | 159 B | 25 000 | 277.8 |
| FN-DSA-512 (FIPS 206, draft) | 666 | 897 | 1 626 B | 2 579 | 28.7 |
| ML-DSA-44 (FIPS 204) | 2 420 | 1 312 | 3 795 B | 1 105 | 12.3 |
| SLH-DSA-128s (FIPS 205) | 7 856 | 32 | 7 951 B | 527 | 5.9 |

A migration costs a factor of 10 to 23 in throughput, and the binding constraint moves from
`MAX_TRANSACTIONS_PER_BLOCK` to `MAX_BLOCK_SIZE_BYTES`. Meanwhile the threat is not imminent:
digital signatures — unlike encryption — face no "harvest now, decrypt later" attack, since a
signature only becomes forgeable *after* a CRQC exists. The regulatory clock is the nearer one:
NIST IR 8547 deprecates elliptic-curve signatures after 2030 and disallows them after 2035.

**What we do today: buy agility, not migration.** Three format decisions, each costing a byte or a
hash, that would be a hard fork to retrofit once a live chain has frozen the wire format:

1. **A signature-scheme discriminant.** One byte leads every transaction on the wire and selects
   the signature/public-key widths (`SignatureScheme`). Widths are derived from the scheme, never
   read from a length field, so a hostile transaction can pick a scheme but never an allocation
   size. Codes `0x02..0x0F` are reserved for the NIST schemes; an unknown code is **rejected**, not
   defaulted to Ed25519 — defaulting would read the following fields at the wrong widths and split
   consensus.

2. **A checksummed version byte in the address.** The same discriminant is the address's leading
   byte, and the checksum covers it: `SHA256(SHA256(version ‖ body))[0:4]`. Covering only the body
   — the original layout — would let one body validate under several version bytes, which becomes a
   downgrade primitive the moment the byte means anything.

3. **A post-quantum key pre-commitment.** Scheme `ED25519_PQC` (`0x01`) derives its address as
   `RIPEMD160(SHA256(pubkey ‖ pqCommitment))`, where `pqCommitment` is a 32-byte digest of the
   holder's chosen post-quantum public key. Spending still uses Ed25519, so the cost today is 32
   bytes and one hash — no new cryptography. What it buys is a migration path: when a post-quantum
   scheme activates, the holder reveals a key hashing to a commitment recorded *before* any quantum
   adversary existed. This is Bitcoin's BIP-360 Pay-to-Merkle-Root idea reduced to the single
   spending path Rhizome needs. The commitment's contents are deliberately unconstrained by
   consensus — fixing the key format now would defeat the point of committing before it is chosen.

**Why the signature already covers the scheme.** The signed preimage contains `from`; `from` is the
address derived from the public key *under its scheme* (the scheme being the version byte, folded
into the checksum); and both mempool admission and `Executor` pass 1 enforce that `from` really is
that derived address. A signature therefore transitively commits to the scheme and to any
post-quantum commitment: re-labelling a signed transaction under another scheme leaves the
signature valid but changes the address recomputed from the key, and the transaction is rejected.
**No scheme field belongs in the preimage** — adding one would change every existing txid for no
security gain.

**What is deliberately left undone.** No post-quantum signature scheme is implemented, and none
should be until a scheme is chosen and its throughput cost is accepted at the network level via a
coordinated activation height (the mechanism already used for `powUpgradeHeight` and
`consensusV2Height`). Two problems have no answer in this design and are recorded as open:
migrating accounts whose keys are *already* exposed needs a proof of knowledge of the old private
key that a quantum adversary cannot front-run (zk-STARK approaches exist and are hash-based, hence
themselves quantum-safe); and abandoned accounts cannot be migrated at all, because migration
cannot be passive. Implementation security remains the nearer risk, and takes priority.

---

## 6. Networking and performance

### 6.1 Transport and protocol

**HTTP** transport (simple to reason about, native-friendly),
with synchronisation running on its own thread in blocking I/O off the event loop. HTTP
is the right fit for request/response, cache-friendly, observable node APIs; the ActiveJ
RPC forks that were tried were non-functional and depended on runtime codegen.

- **Active gossip** — accepted blocks and transactions are re-broadcast to peers; loops
  terminate because a peer that already has an item rejects it.
- **Peer discovery (PEX)** — every node serves `/peers`, accepts announcements, and
  periodically polls its peers, so the network self-organises from a few seeds.
  Repeatedly unreachable peers are pruned.
- **Ban-score banning** — a peer accrues points for protocol violations; over a
  threshold it is banned for a window (score decays over time). The key is the **host**
  (a peer cannot dodge a ban by rotating port or path). Serving an invalid chain bans on
  the first strike; a too-deep reorg or wrong network cost less. The peer registry is
  the single admission choke point: a banned host cannot be reintroduced via config,
  `/add_peer`, or PEX.
- **Rate and size limits** — each client is limited by a fixed window (bounded client
  table, so a flood of distinct clients cannot leak memory), each POST body is capped, and the sync
  client **bounds peer response sizes** (a giant `/total_work` string would be an
  O(n²) BigInteger-parse CPU DoS).
- **Headers-first sync** — initial synchronisation validates the header chain before
  downloading any body (`/headers`), which turns the anti-DoS work gate from a full-block
  download into a ~150 B/header one; pruned nodes and snapshot bootstrap build on the same
  machinery (`/state/snapshot/*`). See §6.4.

### 6.2 Performance stack (target: 1 block/s)

Three principles govern the infrastructure choices: raw throughput, no runtime code
generation (so GraalVM native compilation stays viable), and a disciplined concurrency
model.

- **Fixed-layout binary codec** — manual `ByteBuffer` big-endian serialisation replaces
  runtime-codegen serializers (ActiveJ/Fory): deterministic, fast, and native-friendly.
- **RocksDB storage** — one database with column families (chain, ledger, txdb); append
  and pop are atomic `WriteBatch`es, so a crash never leaves half-written state. Chosen
  over iq80 LevelDB (pure-Java, slower) and LMDB for its write throughput and atomic
  batches. A block's **ledger** writes ride that same append/pop batch (they buffer in a
  read-your-writes overlay during execution and flush with the block and height), so the
  ledger can never end a block ahead of, or behind, the chain height. The other state
  stores — boxes, tokens, contracts and the sparse-Merkle root — are separate databases
  committed just before the height; if a process crash lands between them and the height,
  boot **reconciliation** rewinds any store found ahead of the chain height back down to it
  via its per-block undo journal (bounded by the reorg window), so the node comes up at one
  consistent height rather than wedging on the next block's state-root check. (Full
  power-loss durability across the independent state databases additionally needs a per-store
  fsync; process-crash consistency is complete without it.)
- **Parallel, cached signature verification** — signatures are verified once at mempool
  admission and cached, so block execution gets a cache hit; batches verify in parallel.
  Measured ≈140 blocks/s with a warm cache versus ≈6.6 sequentially — the single change
  that makes a fast block cadence realistic under load.

GraalVM native compilation is a standing design constraint (no runtime codegen; JNI for
RocksDB declared; reflection kept to compile-time Lombok plus registrable `org.json`),
even though `native-image` is not installed in the current development environment.

### 6.3 Block propagation and the block-time floor

At a fast cadence, **propagation latency — not CPU — is the binding constraint**.
Verification is fast (§6.2), but a block must reach most of a global network before the
next is found, or the two collide into an orphan. Orphans waste work, raise the effective
reorg rate, and favour the best-connected miners (centralisation). The floor is physical:
even an optimal relay needs roughly a few hundred milliseconds to a couple of seconds to
cover a worldwide peer graph. This is precisely why the mainnet target is **5 seconds**
rather than 1: at ~200 ms propagation the expected orphan rate is ≈4% (versus ≈18% at a
1-second target), and uncle rewards (§9) repay what little is orphaned.

The current relay is deliberately simple — a node **pushes each accepted block in full**
to its peers over one-shot HTTP, and periodically pulls ranges over `/sync`. Three
upgrades bring it in line with fast-chain practice, in decreasing order of impact:

1. **Compact-block relay (BIP-152 style).** Announce a header plus short transaction IDs;
   the receiver reconstructs the block from its mempool and requests only the few missing
   transactions. Because transactions are gossiped continuously, the block on the wire
   shrinks to a few kilobytes regardless of how full it is — propagation cost becomes
   size-independent.
2. **Header-first, announce-then-pull.** Relay and PoW-check the header immediately and
   forward it, then fetch/reconstruct the body; peers pull a body only if they lack it
   (`inv`/`getdata`), so each node receives a block once rather than from every peer.
3. **Persistent streaming connections.** Keep long-lived links to peers (WebSocket or a
   raw binary channel) so a header can be pushed the instant it is produced, with no
   per-block TCP/TLS handshake — the "streaming" that matters for inter-node relay.

A reference point: **Alephium** does not run a fast single chain at all. Its per-chain
block time is 64 s (16 s after Rhône, 8 s after Danube); throughput comes from **sharding
and a two-dimensional DAG (BlockFlow)** — many parallel chains, each slow enough that
propagation is a small fraction of its interval. Its WebSocket block streaming is a
*client-facing* API, not the inter-node mechanism. The lesson is that a robust fast chain
either keeps the per-chain interval well above propagation time (a few seconds), or
parallelises (sharding / a GHOST-style fork choice that credits orphaned work), rather
than pushing a single longest chain below its own propagation latency. Rhizome takes
the first way: the 5-second interval keeps propagation a small fraction of the
cadence, and uncle rewards (§9) repay whatever is still orphaned. Dropping toward
1 s remains possible later, contingent on the relay upgrades above.

### 6.4 Headers-first sync, pruned nodes, and snapshot bootstrap

Initial sync happens in two phases: **validate the header chain first, download bodies
second**. A block header carries its whole proof-of-work preimage plus its uncle
references, so a `BlockHeader` verifies its own PoW without the body — headers are the
canonical hash carrier, and `BlockImpl.hash()` delegates to them, so the two can never
diverge. Nodes serve `GET /headers?start=&end=` (a self-framing binary stream, ~150 B per
header versus up to 4 MiB for a full block).

**The state machine.** The synchroniser (`HeaderSynchronizer`, subsuming the older
block-based one) finds the common ancestor on headers, then downloads the contested range's
headers and validates them **statelessly** (`HeaderChain`): id continuity, hash chaining,
per-header PoW, the difficulty recomputed from header timestamps, median-time-past, the
future bound, and structural uncle limits. It returns the branch's **work** — each header's
`2^difficulty`, and nothing for the uncles it commits (§3.7). Only when that branch wins the fork
choice does the synchroniser enter body sync: fetch bodies in batches, **verify each against its
already-validated header** (hash equality) before execution, with the same restore-on-failure and
orphan-registration a reorg always had, and ask the fork choice once more on the applied chain
before keeping it. Whether an uncle was eligible is checked body by body, because it decides who is
paid; it never decides which branch wins.

The payoff is the anti-DoS gate. Previously a peer that merely *claimed* huge total work
cost us a full-block download before we could refute it; now it costs a bounded **header**
download (capped per round), after which the work gate refuses it without a single body
fetched. A peer that predates `/headers` (a 404) transparently falls back to the old
full-block path — the change is additive, no wire format changed.

For this to work the engine had to stop reading historical **bodies** for its derived state.
Difficulty, median-time, work and vote tallies now read only `headerAt(h)`; account
nonces — the one piece of derived state at transaction granularity — are **persisted** in a
`nonces` column family, advanced in lockstep with the chain and watermarked by height, so a
restart rebuilds derived state in `O(headers)` and never re-reads a body (§6.5).

**Synchronise before serving.** A fresh or long-offline node sits at a tip where proof of work is
cheap, and `maxReorgDepth + 1` blocks pushed onto it before it has compared notes with anyone would
make the honest chain fork past its finality window for good. A node with configured peers therefore
takes no pushed block and mines nothing until its first sync round has reached one of them and caught
up to it, and ranks those seeds by validated header work rather than claimed work. The protection
needs one honest, reachable seed: if every configured seed is hostile or silent the capture stays
possible, and recovering a node that was captured is a separate piece of work (networking P-11,
adversarial REORG-16/19/20 for the bounds and the residual).

**Pruned nodes.** With the body dependency gone, a node configured with `RHIZOME_PRUNE=N`
keeps only the most recent `N` block bodies (plus genesis, all headers, and the transaction
index), discarding each body as it falls out of the window — an amortised `O(1)` delete in
the same write batch as the append. `N` is floored at boot to at least the deepest history
the engine can read (reorg window, uncle depth, difficulty and median-time windows) plus a
margin, so pruning can never remove a body a reorg still needs. A pruned node mines,
validates, serves every header and its recent bodies, and restarts correctly; `/sync` for a
discarded range answers **410 Gone** with the prune watermark (advertised on `/info`), and
the synchroniser routes deep body requests to an archive peer instead of penalising the
pruned one.

**Snapshot bootstrap (snap-sync).** A brand-new node can skip replaying history entirely.
Its trust reduces to exactly what full validation gives, in four steps (the model is Ergo's
bootstrap §8, adapted to a sparse-Merkle root):

1. **Genesis is built locally** from the network parameters and balance snapshot — chain
   identity is never taken from a peer.
2. **The header chain** from genesis up to the pivot's finality depth is validated under
   full PoW, so the state root committed in the pivot header carries the chain's accumulated
   work. Validation is **incremental, in bounded windows** — each window is checked chaining
   from the already-validated prefix — and stops at `pivot + maxReorgDepth`, never the peer's
   untrusted advertised height. A peer serving cheap invalid headers is therefore rejected
   after a single window rather than by first buffering its whole advertised span (an
   allocation a hostile seed could otherwise turn into an OOM before any check ran).
3. The node picks a **pivot** buried at least `maxReorgDepth` under the peer tip. Because
   every node refuses reorgs deeper than that (§3.7), the imported state can never be forced
   to unwind — no "de-import" path is ever needed.
4. It downloads the state **snapshot** at the pivot and rebuilds the sparse-Merkle tree from
   it, accepting the state **only when it reproduces the pivot header's committed root**.
   Any tampered, dropped or duplicated entry changes the rebuilt root and the whole import is
   refused with the stores untouched.

The snapshot itself is a flat per-domain dump — for each of the seven state domains, a paged
run of `(rawKey, value)` chunks. Unlike Ergo's AVL+ manifest-and-subtree scheme, **it
carries no tree structure**: the sparse-Merkle root is a function of the binding *set* alone
(§5.7), so the importer can insert chunks in any order and the single final root equality
verifies the lot. Servers **materialise** a consistent snapshot periodically
(`RHIZOME_SNAPSHOT_EVERY` blocks) under a point-in-time lock and advertise
`(pivotHeight, stateRoot, chunkCount)` on `GET /state/snapshot/info`, serving chunks by index.
Secondary indexes (box owner/expiry, token minter/holder) are **recomputed locally** from the
verified values, never transferred — an untrusted index cannot be smuggled in. After import
the node holds genesis, headers to the pivot (body-less, marked pruned), and the full pivot
state; ordinary headers-first sync then pulls only the body suffix above the pivot. A
snap-synced node is a first-class citizen from the first block: it validates, serves, and
proves state entries against the root like any other.

### 6.5 Account nonces as authenticated state

Sequential per-account nonces are the replay-protection rule, and they are the only derived
state computed at *transaction* granularity rather than from headers. Two needs converge on
persisting them. **Pruning:** without historical bodies a node cannot reconstruct nonces at
boot, so they live in a persistent store, updated on every add and pop and watermarked by the
height through which they are current — a persistent store reports the tip, so a restart (even
a pruned node's, even a chain that has never seen an account transaction) reads no body;
reconstructing nonces from bodies that lie below the prune watermark is refused loudly rather
than silently under-counting. **Snapshot bootstrap:** a bootstrapped node must obtain nonces
*verifiably*, or it could not validate the next block's nonce rule. So the account nonce is a
committed state domain (`ACCOUNT_NONCE`, key = address, value = next nonce): each sender's
`max(txNonce)+1` over the block is folded into the state root, derived from block content
(sequentiality already checked) so producer and validators agree. This is the chantier's one
consensus change — it alters every state root, hence must land while the chain is pre-launch;
after launch the same change would need a height-activated fork.

---

## 7. Security model

Defended vectors: double-spend (in-block / already-executed, via the signature-free
content hash), signature malleability, sender spoofing, cross-chain and nonce replay,
inflated reward, **negative amounts** (money minting), **balance overflow**, timestamp
and difficulty (time-warp) manipulation, deep reorg (finality), lying peer (claimed but
unproven work), transaction-layer censorship, block/request flooding, and network DoS
(bounded bodies, ban-score). This section is the consolidated security reference; the
history below records nine successive review passes and the invariants they established.

### 7.1 Load-bearing invariants (must never regress)

- **No value moves without the owner's key.** Identity is the **signature-free**
  `hashContents` (Ed25519-malleability-immune); `PublicAddress.of(signingKey) == from` is
  bound at both mempool admission and consensus; `chainId` + a strictly-increasing account
  nonce sit in the signed preimage (cross-network + replay protection). The one
  self-authorised transaction, permissionless `BOX_COLLECT`, is pinned to `from == empty`,
  `fee == 0`, `amount == 0` and is block-minted only, so it can never name a funded sender.
- **Validity is a pure function of balance, never of ledger key-presence.** An absent
  wallet reads as balance 0 on every path, so a 0-balance "phantom" key left by any
  apply-then-rollback cannot make a zero-cost transaction valid on one node and invalid on
  another (the state root already treats a 0 balance as absent).
- **Checked ledger arithmetic.** Every credit uses `Math.addExact`, every debit guards
  `>= 0`; negative amount/fee is rejected at both admission and consensus; a failed
  transaction rolls the block back exactly (apply/rollback are exact inverses for
  transfers, contracts, boxes, tokens, and scaled GHOST uncle rewards).
- **Integer-only determinism.** The mining reward is an integer table by height; difficulty
  is a pure function of stored header timestamps (recomputed after every add *and* pop,
  never read from a field); GHOST uncle rewards scale by `>>>` shifts. No consensus quantity
  is ever a floating-point comparison.
- **Merkle second-preimage** is neutralised by 0x00/0x01 domain separation, a committed
  `numTransactions`, and the Executor's load-bearing in-block content-hash dedup
  (CVE-2012-2459 shape).
- **Authenticated state root.** A sparse-Merkle commitment to the full state (ledger, boxes,
  tokens, contract code/storage, account nonces) is in every header, stamped by the producer
  and revalidated by every node with full rollback on mismatch; the root is order-independent
  (a function of the binding *set*), so it can never fork on map iteration order.
- **Codec round-trip fidelity.** Every codec (binary wire form and JSON) must decode a block or
  transaction to one whose hash equals the original: a hash-committed field can never be silently
  dropped on one path. This is load-bearing because the miner `vote`, `stateRoot` and the
  committed `supply` enter the header preimage only when non-zero / non-empty / `>= 0`
  respectively, so a decoder that omits one produces a body whose recomputed hash no longer
  matches the mined header — rejected by every peer, and hashing differently across the two wire
  forms (a latent split). Pinned by a decode(encode(b)).hash() round-trip test over non-zero
  votes, non-empty uncles, and both a committed and an absent supply.

### 7.2 Determinism and fork resistance

The largest residual fork risk in a metered-VM chain is **node-local nondeterminism**, so
the VM is deterministic by construction: scalar float, `V128`, and vector-float lanes are
rejected at deploy (matched anywhere in the opcode name, so the integer↔float conversions
cannot slip a prefix filter); gas is integer/saturating; the WASM call-depth cap, per-instance
and **tree-wide** linear-memory caps, table count/aggregate caps and a **tree-wide live-locals**
reservation are fixed network constants (not `-Xmx`/`-Xss`-dependent), reserved *before* the
runtime allocates — and declared locals are bounded straight from the raw code bytes *before*
the parser can eagerly expand them into memory, so neither a many-group parse-time blow-up nor a
locals×depth recursion can OOM one node while another reverts (a heap-dependent fork);
`OutOfMemoryError`/`StackOverflowError` normalise to a deterministic full-gas out-of-gas.
Gas that feeds the fee — and hence the state root — is charged identically on every node:
notably the module-parse cost is levied on **every** call, cache hit or miss, so a warm/cold
module cache cannot change `gasUsed`. Call context (`caller`, `self`, `value`, `deployer`)
is host-supplied per frame and unspoofable; the reentrancy guard and per-frame atomic
overlay make a rewritten block leave no contract residue. The **WASM GC** proposal is rejected
wholesale at validation — reference/array/struct types and their function-body, global-init and
element-segment encodings alike — because Chicory 1.7.5's GC opcodes allocate on the JVM heap
outside every gas and memory budget: `array.new_default(len)` was a one-gas, node-heap-dependent
OOM and `array.copy`/`fill` an O(n) memcpy for one gas, either of which would diverge `gasUsed`
(or OOM one node while another reverts) and fork the chain.

### 7.3 Resource-exhaustion bounds

Every unbounded surface is capped. **Memory:** bounded collections throughout (orphan pool,
mempool, module cache, Pufferfish cache, rate-limiter, peer/ban tables), decode-time bounds
on all counts/lengths, and windowed (not whole-span) streaming for `/sync`, `/headers` and
snapshot bootstrap. **CPU / event loop:** the memory-hard PoW is verified **last** (block's
own PoW before the memory-hard uncle checks); and, because the single event-loop thread runs
synchronous work under the consensus lock, three **aggregate** (all-IP) token-bucket gates
sit above the per-IP rate limiter, each shedding with HTTP 429 before doing the work — one
bounding submit-triggered PoW hashes, one bounding `/call_readonly` VM gas, one bounding the
explorer reads that decode blocks under the lock. **Transaction layer:** a per-sender cap
plus eviction of *fully-parked* (nonce-gapped, never-minable) transactions in favour of ready
or higher-rate ones; a full pool also displaces its cheapest live run tails, per serialized byte,
for a newcomer that strictly outbids them, while a gapped newcomer displaces no live transaction
(POOL-13). That eviction runs only *after* the newcomer's signature verifies, so
it is never a free unauthenticated lever — so the pool cannot be cheaply and permanently stuffed
to censor honest traffic. The pool is bounded in **bytes** as well as in transactions, since a
count alone let 128 KiB payloads fill the heap: 64 MiB in all, 2 MiB per sender, and a quarter of
the whole for parked (nonce-gapped) bytes, a live sender's gapped tail included, all refused
before any eviction so a refusal never costs a victim its slot. Each box and token payload is also
size-checked at pool admission by its kind (`BOX_PAYLOAD_INVALID`, `TOKEN_PAYLOAD_INVALID`): pool
policy, refusing only the lengths the processors always soft-revert. **Consensus VM work** is bounded by a **block gas ceiling**: a
contract transaction's `gasLimit` is otherwise limited only by affordability, and at
`gasPrice = 0` (valid at consensus — the min-fee floor is a mempool-only policy) a free call
can name an arbitrary limit, so a miner could put a `loop … br 0` call with a 10¹¹ limit in a
block they mine, clear PoW, and force every validating node to run those billions of
instructions synchronously under the consensus lock. Two network constants close this: a
per-transaction cap (`maxTxGas`) and a per-block declared-gas total (`maxBlockGas`), both
checked in `executeBlock`'s cheap structural pass **before any instruction runs**, so a
"poison block" is rejected rather than executed. This is the consensus-side twin of the
read-only VM gas cap that already bounded `/call_readonly`. **Storage** growth is gas-priced
and reorg-reversible via the persistent undo journal. **Request path:** `/add_transaction` is
metered by the same per-IP cost and aggregate-admission gate as `/submit`, charged *before* the
body is decoded. A read/write inactivity timeout closes a client that drains a response byte by
byte, and every request body has a total deadline from the start of its read (10 s, 20 s for the JSON
transaction form, 30 s for `/submit`): a body still incomplete at the deadline is answered 408 and
its connection dropped, so a trickle that never trips the inactivity timer still ends. Refused bodies
are dropped with their connection too, and all bodies share one 64 MiB in-flight budget, of which one
client holds at most 16 MiB; past either, a body is answered 429 before it is read. So neither a flood of cheap submissions, nor a pool of
stalled sockets or trickled bodies, can occupy the single event-loop thread or pin unbounded memory
(`docs/node-api/spec.md` A-7).

### 7.4 Network

The node binds `0.0.0.0` with an unauthenticated `/add_peer`, so peer handling is
secure-by-default: added peers must resolve to routable IPs (SSRF/rebinding filter on by
default, opt-out only), the connect target is re-pinned to the validated literal on every
send, redirects are refused, PEX is capped, subnet-bucketed and ban-scored (Sybil/eclipse),
every outbound peer read is size-bounded (the PEX `/peers` body included, so a hostile peer
cannot OOM the node with a giant response on the automatic discovery round), a peer that
throws or returns garbage mid-probe is dropped rather than crashing the sync pass,
and a browser state-changing POST must clear two gates (CSRF + DNS-rebinding): its `Host`
must be one of the node's configured authorities (advertised host plus loopback — a rebound
page carries the attacker's own hostname, so it is refused even though rebinding makes
`Origin == Host` look same-origin), *and* it must be same-origin and carry a non-simple
`X-Rhizome-Request` header. The Host allowlist is the load-bearing anti-rebinding control:
the marker check alone does not stop rebinding, because a same-origin page sets custom headers
freely. Outbound peer resolution is pinned per send and DNS-cached with a short TTL over the
already-validated address, so the pin's "connect to a validated IP" property is preserved.
BouncyCastle is pinned to a patched release. Snapshot bootstrap is pinned to a PoW-validated
pivot root and rebuilds secondary indexes locally, so no untrusted state or index is ever adopted.

### 7.5 Contract sandbox

Untrusted WASM is sandboxed by the runtime (no I/O beyond the host ABI) and bounded by gas on
compute (per instruction), memory, and storage, so it can neither hang a node nor escape; a
variable-length payload cannot bloat a block past `maxBlockSizeBytes`; and a reorg reverses
contract state and contract-transaction ledger effects exactly. The bundled templates
(token, AMM, launchpad, agent wallet…) are hardened too: deployer-bound `init` (no mempool
front-run), swap slippage floors, real LP-share accounting, native `transfer_value` for
recoverable proceeds, and `checked_*` arithmetic throughout.

### 7.6 Residual

The irreducible residual is the **51% attack**: an adversary with a sustained majority of
hash power can reorg within the finality window, which bounds only its depth — nothing in any
PoW chain removes it entirely. **Coinbase maturity** (a UTXO concept) does not apply to the
balance-based ledger — the reward is immediately fungible with no distinct coinbase coin to
mature — and the orphaned-reward risk is already covered by the finality window.

Two engineering residuals are documented rather than closed. Height-advancing writes are now
**fsynced** (`sync(true)`) in every store, and each store commits its own mutations and undo
journal in one atomic `WriteBatch`, so an individual database survives power loss; what remains
is that the independent databases share **no single cross-store atomic commit** — a power cut
landing between two stores' commits is reconciled at boot (any peripheral store left ahead of the
chain height is rewound, §6.2) rather than prevented. And the
**account-nonce domain keeps one permanent leaf per account** that has ever transacted: unlike
the ledger domain it cannot self-prune at zero balance without reopening replay (a re-funded
account would accept its old nonces again), so an attacker cycling a fixed principal through
fresh accounts grows that domain by one leaf per hop. The growth is bounded — economically by
the optional minimum-fee floor (each nonce-creating hop then costs a real fee) and by block
space — rather than eliminated; the floor is off by default and is a per-operator policy knob.

Eleven parallel-subsystem review passes hardened this model: from the first (negative-amount
minting, deposit-overflow rollback) through consensus-fork classes (unscaled uncle-reward
rollback, heap-dependent VM OOM, cache-dependent gas, phantom-wallet validity, reorg-gate
work-metric mismatch), theft and liveness (unsigned `BOX_COLLECT` drain, mempool-poisoning
and nonce-gap censorship), and DoS amplifiers (submit/readonly/read aggregate gates). The
sixth pass closed the last heap-dependent VM vectors — a many-group WASM parse-time OOM
(now bounded from the raw bytes ahead of the parse) and a locals×depth allocation fork (now a
tree-wide live-locals reservation) — an unbounded PEX `/peers` body, mempool eviction ahead of
signature verification, and an orphan-pool eviction that could force a full resync (a rejected
reorg now restores its own suffix by trusting the already-validated uncle references its blocks
commit, instead of re-checking the churnable pool). A **seventh** pass swept the same subsystems
for subtle residuals and closed a **torn multi-store commit** (the ledger could momentarily lead
the chain height — it now rides the atomic append/pop batch, with a boot reconciliation that
rewinds any peripheral store left ahead, §6.2), a **fork-choice metric slip** (a reorg now adopts
by one total and is guarded so it can never lower the chain's total work, §3.7), a rollback that threw on an absent wallet mid-reorg, a WASM allocation ceiling that bounded
only a growable table's minimum rather than its aggregate maximum, and a handful of smaller
order/encoding guards (total-order hash comparison, header-id and fixed-length codec checks,
submit-budget gate ahead of block decode, per-byte `transfer_value` gas). It also **locked the
nonce-domain invariant** — replay protection is a per-account monotonic counter (one committed
leaf per account, not an unbounded `(address, nonce)` seen-set), bounded against fresh-account
cycling by the minimum-fee floor (the residual above). Alongside, a dozen consensus-invariant-preserving
**performance residuals** were removed with byte-identical outputs (difficulty and median-time
memoised incrementally, digest and codec buffers reused, streamed block decode made linear, the
boot header-backfill sweep skipped in `O(1)`). An **eighth** pass — a full security-and-optimisation
sweep — caught the one load-bearing regression the codec-fidelity invariant (§7.1) now guards: the
binary block decoder silently dropped the miner `vote`, so a voted block re-hashed differently than it
was mined (rejected network-wide) and hashed differently again as JSON than as binary (a latent split),
with the copy constructor dropping `vote` and `stateRoot` the same way. It also hardened the browser
surface (a `Host` allowlist that actually stops DNS-rebinding, where the prior marker-only check did
not; `/peers` withholding private seed URLs; CSPRNG scan ids so an unauthenticated caller cannot
enumerate and wipe another app's scans), the wallet (a loud warning and heap-zeroing around an
unencrypted key), and the VM: `get_deployer` now charges the storage-read base and caches, the
alternate `ContractExecutor` entry runs on the bounded stack, and — the subtler consensus item — a
`memory.grow` that overshoots the instance cap reserves **zero** tree-wide pages instead of the full
requested amount (WASM grow is all-or-nothing), so a failed grow can no longer strand phantom pages
that revert a later legitimate grow. Alongside it removed another tranche of consensus-invariant-preserving
**performance residuals** with byte-identical outputs — value-equality `byte[]` keys replacing
hex-`String` keys across the sparse-Merkle overlay, the contract session/host stores and the WASM
module cache (dropping a per-call SHA-256 of the whole module on every cache hit), a reused
`ThreadLocal` digest and a memoised transaction content-hash on the validation path, per-field
`ByteBuffer` allocations removed from hashing — and reshaped the sync layer without touching consensus
order: one shared `HttpClient` across rounds, a short-TTL DNS cache over the already-validated address,
a wall-clock-bounded and fairly-rotated sync round so a slow-peer tail cannot starve the schedule, a
bounded-parallel PEX round, and a body fetch/apply **pipeline** that prefetches the next window while
the current one is applied — the apply staying strictly serial and in order under the single engine
lock, so the block sequence and state root are identical (application is deliberately never
parallelised across peers, which would only waste work and mislabel honest peers `PEER_INVALID`).
A **ninth** pass — a fresh full-subsystem sweep — closed the last unbounded consensus surface: a
contract transaction's `gasLimit` was bounded only by affordability, so at `gasPrice = 0` a miner
could seal a block carrying a free 10¹¹-gas loop that cleared PoW and then forced every node to run
those instructions synchronously under the consensus lock — a liveness DoS disproportionate to the
attacker's hash power. A per-transaction (`maxTxGas`) and per-block (`maxBlockGas`) gas ceiling,
checked in the structural pass before any instruction runs (and mirrored at mempool admission), now
bounds a valid block's worst-case VM work — the consensus-side twin of the read-only VM cap (§7.3).
It also made **chain reorganisation atomic**: a reorg is a multi-call pop→apply→restore sequence, and
because it ran outside any single engine-lock hold while the block producer (its own thread) and
`/submit` (the event loop) both append at `height+1`, an interleaved add could collide on block-id
continuity and, worst case, make the restore path throw and silently truncate the chain to the fork
height. The bounded small-reorg path now runs the whole sequence under one `withConsistentView` hold
(the branch is prefetched, so no network I/O happens under the lock); the header-first path — which
streams up to `MAX_HEADER_WINDOW` bodies and cannot hold the lock across that I/O — makes its
capture/pop and restore/adopt phases individually atomic, so restore can never race an append and a
forward-apply race becomes a clean, self-healing abort (§3.5/§4.9 single-writer restored). Alongside
it corrected a **read-DoS amplifier** — the `/transaction` and `/address_txs` explorer scans decode up
to `depth` full blocks under the consensus lock but were weighted at the light header-scan rate
(`depth/20`), ~20× below the per-block cost the aggregate read gate was sized for, so both are now
weighted by the blocks they actually decode like `/blocks` and `/stats` — bounded the **DNS resolver
cache** (an attacker-influenced hostname key with no cap, reachable before the peer-table capacity
checks, could accumulate one permanent entry per distinct resolvable name; now an access-order LRU),
and removed an **O(n²) `transfer_value` reserved-balance rescan** (a running per-contract total,
unwound exactly on a frame revert, replaces a full scan of the shared transfer list per call — O(1),
byte-identical to the sum it replaced). It also closed a handful of smaller items: a box/token
transaction is now refused at mempool admission below its activation height (the executor's gate was
admission-asymmetric, so on a delayed-activation network a premature box/token tx would be selected
into and invalidate every candidate block); the explorer reads answer `410 GONE` with the prune
watermark on a discarded height instead of a generic `400`, and their tip-backward scans clamp to the
watermark rather than reading pruned bodies; `box_read` charges its gas before touching guest memory
like every other host function; and the runtime logging backend was moved onto a patched release.
Every fix carries a regression test; a
dependency bump is validated by the same suite (one caught a silent CSRF-guard fail-open from a
library header-lookup change).

A **tenth** pass — consensus-fork and DoS fixes with crash-atomic stores — metered
`call_contract`'s callee-address length (a 10⁵× underpriced DoS lever), folded WASM function
*parameters* into the tree-wide locals budget and capped them at deploy (another heap-dependent
OOM fork), and **persisted the contract and box receipts** so a reorg after a restart reverses
cleanly instead of crashing mid-rollback. It made the persistence layer crash-atomic — `WriteBatch`
commits for each store's mutations and undo journal, fsynced height-advancing writes, double-apply
journal guards — bounded the vote field at consensus, and hardened the network path (a wall-clock
deadline over each scalar and bounded peer read, and an idle-plus-minimum-rate bound on `/sync`, closing slow-drip liveness drains; a bounded PEX pool;
admission-time DNS verdicts off the request path; per-subnet admission accounting; a fail-closed
ban list; 6to4/Teredo SSRF rejection; a 64 MiB aggregate cap per sync window) and the API, crypto
and wallet (optional `RHIZOME_BIND_ADDRESS`/`RHIZOME_API_TOKEN`, per-client scan-registry caps with
LRU eviction, a `Host` allowlist on reads, Ed25519 small-order/non-canonical key rejection,
`--expect-chain-id` confirmation against a malicious chain swap). Node shutdown now closes the HTTP listener first and closes the stores under the engine
lock, because the newly fsynced writes had widened a close-time race that could abort the JVM.

An **eleventh** pass tightened economics and the last VM fork surface. It rejected the entire
**WASM GC** family at validation (§7.2), charged an intrinsic `CALL_BASE` on every call and dry run
(§5.4), and reworked **box storage rent** so accrued rent is charged out of the box to the miner on
every touch — `BOX_UPDATE`, `BOX_SPEND` and `BOX_COLLECT` — closing the free-re-arm loophole (§5.5).
It **floored** the votable `storageFeeFactor` and `minValuePerByte` at 1 (§5.8), since a majority
could otherwise vote permanent state free, and gave the mempool a **fee market**: a mainnet `minFee`
of 0.001 RHZ (testnet 0, contract gas budgets counting toward the floor) with greedy
revenue-ordered block selection (§5.3). The request path gained a pre-decode admission gate on
`/add_transaction` symmetric to `/submit` and a read/write inactivity timeout against slow-loris
trickle (§7.3, later bounded by a total per-body deadline and an in-flight budget, A-7); the wallet enforces the recipient-address checksum on sends (with `--force` to
override); and `close()` waits out the network scheduler rather than closing a store under it (a
RocksDB use-after-free that had been aborting the JVM in integration tests).

---

## 8. Snapshot seeding

Mainnet's genesis is an **explicit, pinned allocation**. Each
network profile carries a fixed genesis supply `S₀` (`NetworkParameters.genesisSupply`, a
consensus constant like `chainId` — never miner-voted, never environment-configured, never
derived from the snapshot) which genesis construction checks exactly against the loaded
snapshot's total: mismatch refuses the boot, before any balance is seeded, naming both the
pinned and the actual total. The check runs on every path that builds or re-verifies genesis —
fresh initialisation and an existing data directory's reboot alike — from the one place genesis
is built, so no call site can drift from another.

Mainnet pins `S₀` **non-zero**, because the planned logarithmic emission curve (a future
feature) is undefined at `S₀ = 0`. It ships a checked-in, classpath-loaded allocation artifact
(`genesis/rhizome-mainnet.json`, existing `LedgerSnapshot` JSON format) as its boot
input when no `RHIZOME_SNAPSHOT` override is given (the node refuses mainnet on it while it is marked provisional) — recomputable and auditable by anyone from the
published JSON alone (parse, sum, recompute the commitment, compare). **The shipped allocation
is provisional**: a single balance at the unspendable empty address, `S₀ = 100M RHZ` — about
33.4% of the peak supply target `S*_peak = 299 792 458 RHZ` — chosen as the calibration
anchor whose launch emission lands closest to today's rate, pending a recorded governance
decision on the real recipients and amounts. Governance ratification replaces the artifact and
the pin together, in lockstep; a regression test recomputes the shipped artifact's total on
every build and fails if it no longer equals the pin.

Testnet and devnet leave `S₀` **unpinned** — a distinguished sentinel outside the consensus
range, not a network-id special case — so their existing empty-by-default genesis and the many
test suites that boot a funded snapshot under a borrowed profile are unaffected: the equality
check runs only where a profile actually pins something.

The `genesisCommitment` hashes `chainId || snapshotCommitment`, so two different networks never
share a genesis even with an equal (or empty) snapshot total. `PandaniteLedgerDumper` remains in
the tree, unused, as a tool for reading a foreign Pandanite LevelDB ledger; mainnet's genesis
does not use it.

---

## 9. Status and roadmap

**Done** — crypto & Pufferfish2; consensus model & Executor; chain engine
(`addBlock`/`popBlock`, nonces, work, difficulty); RocksDB storage; mempool; HTTP API;
block production; synchronisation + reorg by cumulative work; wallet CLI; gossip & peer
discovery; hardening (checkpoints, finality, bounded rate limiting, ban-score, block-size
cap); eleven parallel-subsystem security-review passes (§7); the **WASM smart-contract layer** — a Chicory-backed
metered VM, a persistent contract store, `DEPLOY`/`CALL` transactions with gas fees,
atomic per-block contract state with exact reorg reversal, and wallet `deploy`/`call`
commands; and the **data-box layer** (§5.5) — stable-id, typed-register storage objects
with an anti-dust deposit, permissionless miner-collected storage rent, read-only
`box_read` data inputs for contracts, a persisted per-block undo journal for exact reorg
reversal, owner/expiry indexes, `GET /box`+`/boxes`, box lifecycle events on the log/SSE
feed, and wallet `box-*` commands; **native tokens** (§5.6) — `TOKEN_MINT`/`TRANSFER`/`BURN`
with unique ids, minter/holder indexes, reorg-safe balances, `GET /token(s)` and wallet
`token-*` commands; the **authenticated state root** (§5.7) — a sparse-Merkle commitment
to the full state (ledger, boxes, tokens and contract code/storage) in every header, stamped
by the producer and validated by every node with full rollback on mismatch, reorg-safe, with
`GET /state`+`/state/proof` and a stateless light-client verifier; and **miner-voted
parameters** (§5.8) — a header vote, per-epoch tally and reorg-safe derived params for the box
fee/dust factors; and **headers-first sync, pruning and snapshot bootstrap** (§6.4) — a
first-class `BlockHeader`/`HeaderCodec`, a stateless `HeaderChain` validator, a
`HeaderSynchronizer` whose work gate refuses a lying peer on headers alone, persisted account
nonces plus an `ACCOUNT_NONCE` state domain (§6.5) so the engine's derived state is header-only,
configurable body pruning (`RHIZOME_PRUNE`) with a `/sync` 410 and a `prunedBelow` advert, and
trust-minimised snap-sync (`RHIZOME_SYNC=snap`) — periodic per-domain snapshot materialisation,
`/state/snapshot/*`, and a bootstrap that adopts a peer's state at a buried pivot only when it
reproduces a PoW-validated header's root. **531 tests, 0 failures.**

**Uncles.** A fast single chain orphans blocks because propagation takes a meaningful
fraction of the interval (§6.3), and the miner of an orphan would lose everything, which
favours the best-connected miners. A block therefore cites the orphans it knows and their miners
are paid. Uncles are a matter of pay only: they add nothing to the weight of the chain that cites
them (§3.7). It is implemented end to end:

- **Uncle references.** Each block may carry up to `maxUnclesPerBlock` (2) uncle
  references. A reference commits the uncle's hash, difficulty *and* miner address; all
  three are checked against the real orphan at admission, so the reward can neither be
  inflated nor redirected.
- **Orphan pool.** A bounded LRU of valid off-chain blocks (PoW-gated), fed from blocks
  that lose a reorg and from siblings submitted to the node.
- **Validation.** An uncle must be recent (within `uncleMaxDepth`, 7), fork from a recent
  main-chain block, not be the canonical block at its height, and not have been referenced
  already — no double-crediting.
- **Selection.** The
  block assembler cites eligible orphans automatically when producing a block, the
  heaviest first (descending difficulty, then hash) when more qualify than the cap
  allows — a producer's choice, not a validation rule.
- **Rewards.** An included uncle pays its miner a fraction of the block reward
  (`uncleRewardNum/uncleRewardDen`, default 1/2) and the nephew a bonus per uncle
  (`miningReward/nephewRewardDivisor`, default 1/32), each **scaled to the uncle's proven
  work**: the base amount is halved once for every bit the uncle's difficulty falls short
  of the including (nephew) block's difficulty (`base × 2^(uncleDifficulty − nephewDifficulty)`,
  an exact integer shift). An uncle mined at the chain's contemporaneous difficulty earns
  the full fraction; a much easier orphan earns essentially nothing. This keeps issuance
  matched to work — a *flat* reward would let a miner staple cheap minimum-difficulty
  orphans onto a real high-difficulty block and roughly double emission for negligible
  hashing — while remaining deterministic and derivable from the committed uncle and
  nephew difficulties alone, so reorg reversal is exact. Both are fresh issuance, but every
  uncle is a real proof-of-work block and its reward is proportional to that work, so
  nothing is minted without matching work.

**Autonomous-agent primitives.** Contract event logs are implemented (see §5):
contracts `emit_log`, the processor collects them per block reorg-safely, and the node
serves them by height, by a pollable height cursor, and by live SSE push at
`/logs/stream` (§5.4) — so agents follow on-chain state in real time. **Persistent
addressable memory** is covered by data boxes (§5.5): typed-register storage objects an
agent creates, updates and proves, read contention-free by any contract via `box_read`,
kept honest by an anti-dust deposit and storage rent that recycles the memory of dead
agents. Account abstraction is covered by the agent wallet (§5.4): contract accounts with
owner-driven `exec` and revocable, per-token-capped session keys — and any of that state is
provable to a light client against the authenticated root (§5.7), which a snap-synced or
pruned agent node can rely on without holding history (§6.4). The remaining protocol-level
work is gas sponsorship (a third party paying a transaction's gas).

**Memecoin primitives.** Native tokens (§5.6) make a fungible-asset launch a single
gas-free transaction — `TOKEN_MINT`/`TRANSFER`/`BURN`, unique unforgeable ids, minter and
holder indexes, reorg-safe balances — for the common case that needs no custom logic. Token
balances and metadata are committed in the authenticated state root (§5.7), so a light
client can prove a holding against a header. For the cases that need custom logic, three
reference contracts are implemented and tested through consensus: a fungible token (mint,
transfer, `transfer` logs), a constant-product AMM
(`x*y=k` with a 0.3% fee, `swap` logs, exact integer math verified against the same
formula in the test), and a fair-launch launchpad — a fixed-price, first-come sale where
a buyer's attached native coin only moves when the tokens are delivered (the launchpad
checks its own token balance through a `call_contract` output round-trip and reverts
otherwise). Composition rests on `call_contract` (§5): per-frame savepoints, forwarded
gas, bounded depth and reentrancy refusal, additionally proven by a router contract
driving the token through consensus. The token-backed AMM pair completes the suite: the
token grew allowances (`approve`/`transfer_from`), and the pair pulls the input leg and
pays the output leg on two real token contracts atomically — an unauthorised swap
unwinds both legs.

**Environment-dependent** — GraalVM native build (`native-image` not installed in the
current dev environment); a public multi-node testnet.

**Pending governance** — the mainnet genesis allocation (§8) ships today as a provisional,
placeholder artifact; its final recipients and amounts are a recorded, still-open governance
decision, ratified before launch by replacing the artifact and its pinned total together.

**Later** — DeFi use cases, cross-chain protocols and a bridge; optional sharding
(parallel chains) if per-chain throughput becomes the limit.

---

## 10. References

- Design lineage: [Ergo](https://github.com/ergoplatform/ergo) — the extended-UTXO
  **box** model (adapted to account-based **data boxes**, §5.5), the **authenticated
  state root** with light-client proofs (an AVL+ tree there, a sparse Merkle tree here,
  §5.7), and the **buried-pivot snapshot bootstrap** (Ergo's §8 bootstrapping, adapted to
  an order-independent sparse-Merkle root with flat per-domain dumps rather than an AVL+
  manifest, §6.4). The EIP-1 wallet **scan** predicate model informs `/scan` (§5.5).
