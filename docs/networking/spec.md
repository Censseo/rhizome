# Networking Specification

> Source of truth for the HTTP p2p transport, peer discovery, gossip, sync, and network hardening.
> Extracted from `WHITEPAPER.md` §6.1, §6.3, §6.4, §7.4 and source analysis.
> **Status**: Draft — needs review

## Overview

Transport is **HTTP** (simpler to reason about, GraalVM-native-friendly),
with synchronisation running on its own thread in blocking I/O **off the event loop**. HTTP is the
right fit for request/response, cache-friendly, observable node APIs; the ActiveJ RPC forks that were
tried were non-functional and depended on runtime codegen.

`lib-net` implements `lib-core`'s `PeerSource` abstraction over HTTP, so sync logic never depends on
a transport. The node binds `0.0.0.0` with an unauthenticated `/add_peer`, so **peer handling is
secure-by-default** — most of this spec is the hardening that assumption forces.

## Scope

**Owns**

| Area | Source |
|---|---|
| `PeerSource` over HTTP | [HttpPeerSource.java](../../lib-net/src/main/java/rhizome/net/HttpPeerSource.java) |
| Gossip broadcast | [PeerBroadcaster.java](../../lib-net/src/main/java/rhizome/net/PeerBroadcaster.java) |
| PEX discovery | [PeerDiscovery.java](../../lib-net/src/main/java/rhizome/net/PeerDiscovery.java) |
| Registry / ban list / rate limiting | [PeerRegistry.java](../../lib-net/src/main/java/rhizome/net/PeerRegistry.java), [PeerBanList.java](../../lib-net/src/main/java/rhizome/net/PeerBanList.java), [RateLimiter.java](../../lib-net/src/main/java/rhizome/net/RateLimiter.java) |
| Outbound auth & URL validation | [PeerTokenPolicy.java](../../lib-net/src/main/java/rhizome/net/PeerTokenPolicy.java), [PeerAuth.java](../../lib-net/src/main/java/rhizome/net/PeerAuth.java), [PeerUrls.java](../../lib-net/src/main/java/rhizome/net/PeerUrls.java), [PeerHosts.java](../../lib-net/src/main/java/rhizome/net/PeerHosts.java) |
| Wire JSON, read deadlines | [PeerJson.java](../../lib-net/src/main/java/rhizome/net/PeerJson.java), [BodyReadDeadline.java](../../lib-net/src/main/java/rhizome/net/BodyReadDeadline.java) |
| Sync drivers | [ChainSynchronizer.java](../../lib-core/src/main/java/rhizome/core/blockchain/ChainSynchronizer.java), [HeaderSynchronizer.java](../../lib-core/src/main/java/rhizome/core/blockchain/HeaderSynchronizer.java) |
| Interface declaration | [PeerSource.java](../../lib-core/src/main/java/rhizome/core/blockchain/PeerSource.java) |

**Does not own**

- The work-comparison / fork-choice rules the sync gate applies → [consensus](../consensus/spec.md) C-7
- Snapshot content and root verification → [state](../state/spec.md)
- The inbound HTTP servlet, CSRF/Host gates, aggregate budgets → [node-api](../node-api/spec.md)

## Features

### P-1 — Active gossip *(implemented)*

Accepted blocks and transactions are re-broadcast to peers. Loops terminate because a peer that
already has an item rejects it.

At most one send per peer is in flight: a send queued for a peer that already has one running
waits behind it, so a stalling peer pins one gossip thread, never the pool. Sends waiting behind a
peer's in-flight send are bounded twice: at most 256 per peer (the newest is dropped past that, a
zero-length body included), and at most a quarter of the gossip byte budget (32 MiB, shared by every
peer) per peer, so one stalled peer cannot take the budget a second peer needs. A send that finds the
shared budget full is dropped. A burst of twenty to one peer is delivered in full. A send rejected
because the pool queue is full (256 peers already have a send queued or running) drops that peer's
whole waiting backlog as well, and a peer that leaves the peer set (evicted or removed) loses its
waiting sends: none is started for it, so that peer converges through pull sync. Throughput to a
single peer is therefore at most one send per round trip; gossip to other peers is unaffected.

Each reply feeds the same per-peer failure counter as a transport error, by status:

| Reply | Counter |
|---|---|
| 2xx | success: clears the consecutive-failure count |
| 400 | neither: the peer is up and refused this item (a status body such as already known, `IS_SYNCING`, `NODE_DEGRADED`); honest gossip produces these routinely |
| 429 | neither, singly: a shed, not a fault. The node answers `SUBMIT_THROTTLED` with 429 ("not a validity error, tell the peer to retry"), and the submit budget is shared by every client, so an honest peer can shed gossip it did not cause. A 429 answers at once and pins no thread. A run of 10 consecutive 429s to one peer counts as ONE failure and the run restarts; any other reply, and any transport error, ends the run |
| anything else (5xx, 404, 401, 403, other 4xx, redirect) | failure, exactly like a timeout |

A peer answering every gossip with 429 is therefore evicted after `MAX_FAILURES` runs of ten, that is
after 30 sends; an honest peer that sheds under load and recovers with a 2xx is never evicted. Any
other failing reply is a strike: `MAX_FAILURES` in a row evict a non-seed peer. A 401 comes only
from the `protectReads` bearer gate (without it the operator-token gate covers operator routes only,
and gossip routes are not among them); a 403 comes from the browser
CSRF guard, which fires only on a POST carrying an `Origin` header, and peers send none (the host
allowlist skips gossip routes). A peer that answers every gossip with 400 keeps its slot by design,
at the cost of one fast round trip per send.

A 413 strikes like any other status. The node's own taxonomy never answers 413, so it can only come
from the receiver's body cap, which means the receiver is not taking the item. A peer configured with a
smaller body cap than the block or transaction sent is therefore evicted after `MAX_FAILURES` such
sends in a row; operators should keep the body caps uniform across the network.

The counter is shared with pull sync and PEX, and a single success on any channel resets it. A
peer that serves sync correctly but refuses gossip (for example a build without `/add_transaction`,
answering 404, or a bearer-gated peer answering 401) is therefore evicted after `MAX_FAILURES`
gossip strikes unless a sync success or a 2xx gossip reply lands in between. Such a peer is
expected to be dropped; it can be re-admitted after the usual cooldown.

### P-2 — Peer discovery (PEX) *(implemented)*

Every node serves `/peers`, accepts announcements, and periodically polls its peers, so the network
self-organises from a few seeds. Repeatedly unreachable peers are pruned. The PEX round is
**bounded-parallel** with a bounded pool, capped, subnet-bucketed and ban-scored against
Sybil/eclipse; `/peers` withholds private seed URLs.

### P-3 — Ban-score banning *(implemented)*

A peer accrues points for protocol violations; over a threshold it is banned for a window, and the
score decays over time. The key is the **host** — a peer cannot dodge a ban by rotating port or
path.

- Serving an invalid chain bans on the **first strike**; a too-deep reorg or wrong network costs
  less.
- The peer registry is the **single admission choke point**: a banned host cannot be reintroduced
  via config, `/add_peer`, or PEX.
- The ban list is **fail-closed**.
- **Only a confirmed peer can accrue ban score.** A host that has never answered a well-formed
  protocol exchange is dropped from the registry (with the re-admission cooldown), never banned.
  `/add_peer` is unauthenticated on an open node, so an attacker could otherwise enqueue
  `https://victim.example` — any web server that answers 200 to everything — and its unparseable
  `/block_count` would blocklist the victim's IP for the ban window, renewable indefinitely, so
  this node would later refuse the victim's *honest* node too. Junk from a host that never spoke
  the protocol means wrong address, not misbehaving peer.

### P-4 — Rate and size limits *(implemented)*

- Each client is limited by a fixed window over a **bounded** client table (an unbounded table
  is a memory leak).
- Each POST body is capped.
- The sync client **bounds peer response sizes** — a giant `/total_work` string would be an O(n²)
  `BigInteger`-parse CPU DoS.
- Every outbound peer read is size-bounded, **the PEX `/peers` body included**, so a hostile peer
  cannot OOM the node with a giant response on the automatic discovery round.
- A 64 MiB aggregate cap per sync window.
- A **wall-clock deadline over each whole scalar and bounded read** closes a slow-drip liveness
  drain: 5 s for the scalar fetches (`/block_count`, `/total_work`, `/info`), 30 s for the other
  bounded fetches (`/headers`, `/orphan`, snapshot reads), and PEX's `/peers` read under its own
  deadline. `/sync` is not bounded this way; see the next bullet.
- The `/sync` body is legitimately huge, so it runs under an **idle deadline plus a minimum average
  rate** (8 KiB/s over a sliding 30 s window) instead of a total one: a slow but steady link still
  converges, while a peer that trickles one byte inside each idle window is cut. The body pipeline
  also bounds its wait for each window at 10 minutes; on expiry the fetch is cancelled and read as
  an unavailable peer (retried, never banned), which closes any reorg window the wait was held
  under.
- A peer that throws or returns garbage mid-probe is **dropped rather than crashing the sync pass**.

### P-5 — Headers-first sync *(implemented)*

Initial sync validates the header chain **before downloading any body**, turning the anti-DoS work
gate from a full-block download into a ~150 B/header one.

`HeaderSynchronizer` (subsuming the older block-based one) finds the common ancestor on headers,
downloads the contested range, refuses a peer whose first header above that ancestor is our own at
that height (it lied to the locator, or adopted our tip since, so its "fork" is not one — nothing is
popped, and the refusal is a transport fault that feeds the failure count, never ban score), and validates
statelessly via `HeaderChain`: id continuity, hash
chaining, per-header PoW, difficulty recomputed from header timestamps, median-time-past, the future
bound, and structural uncle limits. It returns the branch's **work** (`Σ 2^difficulty` of its own
headers, nothing for the uncles they commit — see [consensus](../consensus/spec.md) C-7).

Only when that branch wins the fork choice (more work, or equal work and the smaller tip digest) does it
enter **body sync**: fetch bodies in batches, **verify each against its already-validated header** (hash
equality) before execution, with the same restore-on-failure and orphan-registration a reorg always had.
The same function is asked again on the applied chain before the branch is kept.

**The payoff**: a peer that merely *claims* huge total work now costs a bounded header download
(capped per round), after which the work gate refuses it without a single body fetched. A peer
predating `/headers` (404) transparently falls back to the old full-block path — the change is
additive, no wire format changed.

`GET /headers?start=&end=` serves a self-framing binary stream, ~150 B per header versus up to
4 MiB for a full block.

### P-6 — Pruned nodes *(implemented)*

With the body dependency gone (difficulty, median-time, work and vote tallies read only
`headerAt(h)`; nonces are persisted), a node configured with `RHIZOME_PRUNE=N` keeps only the most
recent `N` block bodies plus genesis, all headers, and the transaction index — discarding each body
as it falls out of the window, an amortised O(1) delete in the same write batch as the append
(suspended while a reorg window is open — a restore pops back through bodies the window applied —
and caught up by the first append after it).

`N` is **floored at boot** to at least the deepest history the engine can read (reorg window, uncle
depth, difficulty and median-time windows) plus a margin, so pruning can never remove a body a reorg
still needs.

A pruned node mines, validates, serves every header and its recent bodies, and restarts correctly.
`/sync` for a discarded range answers **410 Gone** with the prune watermark (advertised as
`prunedBelow` on `/info`), and the synchroniser routes deep body requests to an **archive peer**
instead of penalising the pruned one.

### P-7 — Snapshot bootstrap transport *(implemented)*

`RHIZOME_SYNC=snap`. Servers materialise a consistent snapshot periodically
(`RHIZOME_SNAPSHOT_EVERY` blocks) under a point-in-time lock and advertise
`(pivotHeight, stateRoot, chunkCount)` on `GET /state/snapshot/info`, serving chunks by index via
`GET /state/snapshot/chunk`. Header validation during bootstrap is **incremental, in bounded
windows**, each chained from the already-validated prefix, stopping at `pivot + maxReorgDepth` —
never the peer's untrusted advertised height. A peer serving cheap invalid headers is rejected after
a single window rather than by first buffering its whole advertised span (an allocation a hostile
seed could otherwise turn into an OOM before any check ran).

Content and root verification: see [state](../state/spec.md).

### P-8 — Outbound peer-token scoping *(implemented)*

`RHIZOME_PEER_TOKEN` is the bearer token for **outbound** peer requests (gossip `/submit` and
`/add_transaction`, PEX fetch/announce, sync GETs). It is sent **only to the peers named in
`RHIZOME_PEERS`, and only over `https://`** — the peer registry is fed by unauthenticated
`/add_peer` and PEX, so gossip-learned or cleartext-http peers never receive the secret. It is
**never logged**.

Required when nodes run with `RHIZOME_PROTECT_READS`, where a push without the bearer is refused
(401); otherwise optional.

The scoping is structural, not conventional: `PeerTokenPolicy` offers production code exactly two
policies — configured-peers-over-https, and none. There is no trust-all factory and no
`String peerToken` constructor on `HttpPeerSource` / `PeerBroadcaster` / `PeerDiscovery` to reach
one, because a component wired the convenient way would hand the deployment's shared secret to
every gossip-learned peer in cleartext.

### P-9 — SSRF / rebinding defence on outbound connections *(implemented)*

- Added peers must resolve to **routable IPs** (SSRF/rebinding filter on by default, opt-out only
  via `RHIZOME_ALLOW_PRIVATE_PEERS`); 6to4/Teredo are rejected.
- **Every** address a name resolves to must be routable, at admission *and* at pin time — not just
  the first. A record whose first A is public and whose second is `10.x` used to pass both.
- For `http://` peers the connect target is **pinned to the validated IP literal before the dial**;
  `https://` peers are the exception, below.
- `https://` peers keep their **hostname** (an IP literal fails TLS SAN verification), so the dial
  re-resolves and the routability check is best-effort there: a name rebound between validation and
  dial still gets a connection *attempt*. The handshake then fails — no data leaves — but the
  attempt is observable, so an https peer remains a weak internal port-scan oracle. Pinning the IP
  would break every legitimate https peer; the certificate is what binds the connection instead.
- **Redirects are refused.**
- Outbound resolution is DNS-cached with a short TTL **over the already-validated address**, so the
  pin's "connect to a validated IP" property is preserved. The resolver cache is an **access-order
  LRU** — an attacker-influenced hostname key with no cap, reachable before the peer-table capacity
  checks, could otherwise accumulate one permanent entry per distinct resolvable name.
- A **resolver failure is not a verdict on the peer.** Only NXDOMAIN is remembered as a miss (short
  TTL); a timeout, a saturated resolver pool or a SERVFAIL is never cached. A failed refresh serves the
  last validated addresses. On mainnet a name that does not resolve fails the pin with
  `PeerUnavailableException`, a transport failure that feeds the eviction counter and is never a ban.
  IP literals are parsed in place and bypass both the resolver pool and the cache.
- DNS verdicts are computed at **admission time, off the request path**; per-subnet admission
  accounting bounds Sybil.
- Bans and ban checks key on the **address the exchange pinned**: a sync exchange pins its address
  once (`HttpPeerSource.pin`), checks the ban against that address before it connects, and keys
  every penalty for its responses on the same address (`PeerRegistry.isBanned`, `penalize`). A later
  DNS answer never moves a ban onto another address (NET-19, lot L23). For `http://` peers the pinned
  address is the address dialled. An `https://` hostname pins no address: the dial keeps the hostname
  for SNI and certificate checks, so the connection resolves it again, and whoever owns the name
  decides both answers (a certificate for one's own name costs nothing). The address our resolution
  recorded therefore says nothing about the machine that answered, so an https peer's ban check and
  penalties key on its name and port (`PeerBanList.nameKey`) and its offences escalate no address. An
  https peer can no longer get a victim's endpoint or address banned by answering our resolver with
  the victim's address and serving an invalid chain from its own. What it can still do is rotate: a
  fresh name, or the same name on a fresh port, starts with a clean score, and with no address key
  the port-rotation escalation does not reach it. Binding the connection to the recorded address
  needs a connect-time pin that keeps SNI and certificate checks; that is out of scope before the
  testnet.
- Gossip and PEX connects (`PeerExchange.pinnedRequest`) issue no penalty today, so no ban can be
  misbound there. Their outcomes feed only the per-peer failure counter, which is keyed on the peer
  and not on an address. A penalty added to those paths must go through `pin()` first, as the sync
  exchange does.

### P-10 — Sync-round scheduling *(implemented)*

Reshaped without touching consensus order:

- one shared `HttpClient` across rounds;
- a **wall-clock-bounded and fairly-rotated** sync round, so a slow-peer tail cannot starve the
  schedule;
- a body fetch/apply **pipeline** that prefetches the next window while the current one is applied;
- on the headers-first path, each body window is **checked as it arrives** — complete, in height
  order, every body bound by hash and nonce to a header whose proof of work was verified and by Merkle
  root to its own transactions — before any block of it is applied and before the next window is
  requested. An empty or short window fails the exchange (the peer withheld what its own headers
  promised), and a reorg restores the local branch. It fails as a transport fault, which feeds the
  failure count and earns no ban score: an honest peer whose chain shrank since its headers were read
  serves the same window, and a liar gains nothing a cut connection did not already give it. A window
  that is complete but does not match its headers is `PEER_INVALID`. An `INVALID_BLOCK_ID` that reaches the apply is therefore our own height having moved: a
  race, `NO_CHANGE` (REORG-14, REORG-17);
- the deep-fork assessment of a `REORG_TOO_DEEP` peer charges its interval limiter **before** it
  walks the node's own chain above the fork (REORG-17);
- a round that is **skipped while the node's own engine is degraded** (REORG-10): the barrier
  refuses every block whoever serves it, so asking peers would only cost them requests and, read as
  `PEER_INVALID`, ban score. `NODE_DEGRADED` is `NO_CHANGE` on every apply path, and a reorg does
  not pop for a branch a degraded engine would refuse.

The apply stays **strictly serial and in order under the single engine lock**, so the block sequence
and state root are identical. Application is deliberately never parallelised across peers — that
would only waste work and mislabel honest peers `PEER_INVALID`.

### P-11 — Synchronise before serving *(implemented)*

A fresh node sits at genesis, where difficulty is at its floor; a long-offline one sits at an old
tip. `maxReorgDepth + 1` valid blocks pushed onto that tip before the node has compared notes with
anyone make the honest, heavier chain fork deeper than the finality window **measured from the
node's own tip**, and the node then refuses it as `REORG_TOO_DEEP` for good (degraded,
restart-required; a data-directory wipe replays the attack). The blocks cost next to nothing at the
floor, are computed once and work against every new node. The same capture is available through the
sync source: a peer that claims astronomical work but proves a short chain, followed first, has the
same effect.

`InitialSyncGate` (app-node) closes both for the boot window. It has two states and one way
through:

| State | Entered | Left |
|---|---|---|
| **syncing** | at boot, when the node has configured peers (`RHIZOME_PEERS`, i.e. registry seeds) | when a sync round **finishes having reached a seed and caught up to it** — a configured peer that answered with well-formed chain data it could be synced from and was neither `PEER_INVALID`, `INCOMPATIBLE` nor `PEER_PRUNED` (a peer that merely announced itself never counts, and neither does an exchange our own saturated transport refused, `DEFERRED`), with no seed's sync having filled the round's header window — or when `MAX_UNREACHABLE_ROUNDS` (3) rounds that tried every seed, or `MAX_CUT_ROUNDS` (5) rounds that could not, have reached none |
| **synced** | at boot, when the node has no configured peer (solo node, devnet); or by leaving *syncing* | never: the gate does not close again |

While *syncing*:

- `NodeService.submitBlock` — the one entry of `POST /submit`, which is also how peers gossip a
  block — answers **`IS_SYNCING`** and does nothing else: the chain does not move, the block is not
  pooled as an orphan, and it is **not a push fault** (no `PushStrikeTable` strike, so an honest
  peer gossiping early is never shed). The reorg window answers the same status for the same
  reason.
- `BlockProducer.produce` does not mine: a block the node mined on a tip it has not compared with
  the network's is the same lever.
- Peer sync runs, **from the configured seeds only**: a peer that merely announced itself
  (`/add_peer`, PEX) is neither synced from nor counted until the node has left *syncing*, because
  one that answers promptly while the seeds are silent would otherwise choose the node's first
  chain. Every read route, `/add_transaction*`, `/add_peer` and peer discovery are unaffected.

The first rounds are ordered to make the first source followed the right one. Seeds (configured
peers) are tried before discovered ones in **every** round; while the node is *syncing* and has two
or more seeds, they are additionally ranked by the work their **validated** header windows carry
(`HeaderSynchronizer.provenBaseWork`: PoW, continuity and retargeted difficulty checked from the
common ancestor), heaviest first — never by the self-reported `total_work`, which a liar sets for
free. The proof reads headers in chunks of `2 x maxReorgDepth` (240 on mainnet), each validated chunk
standing as trusted history for the next, up to `MAX_HEADER_WINDOW` (20 000) above the common
ancestor and for as long as the seed's share of the ranking's time budget lasts; the first chunk is
always read. The budget is the round budget (60 s), split evenly over the seeds still to rank, so a
slow seed shortens its own proof and never starves the ones behind it; past it a seed ranks as
proving nothing and is still synced, last. What the proof stops short of is not counted: the figure
is a lower bound on the work a seed's chain carries.

**What the ranking bounds.** A hostile seed that claims astronomical work and serves a cheap chain
ranks below an honest seed whose chain carries more work over the prefix that was proven. It ties
the honest seed only if its chain is at least as long as that prefix, and a tie keeps the registry
order, which a hostile seed may happen to hold. The prefix is whatever the seed's share of the budget
bought: never fewer than `2 x maxReorgDepth` headers (240 on mainnet) and never more than
`MAX_HEADER_WINDOW`, so that is what the attacker must mine, not the `maxReorgDepth + 1` blocks that
capture a node that follows the hostile seed first.

**A round adopts at most one header window** (`MAX_HEADER_WINDOW`, 20 000 headers above the fork),
so a fresh or long-offline node behind a seed taller than that is still tens of thousands of blocks
short of it when round 1 ends. Lifting the hold there would hand the attacker the same lever one
window later: the honest block where the window ended is public and the same for every fresh node,
`maxReorgDepth + 1` blocks pre-mined on it fork the honest chain deeper than the finality window, and
round 2 would refuse it as `REORG_TOO_DEEP`. So a round in which a seed's sync adopted blocks
(`EXTENDED` or `REORGED`) and filled the header window — the node's height rose by the whole window,
less `maxReorgDepth` for a reorg, whose window starts at its fork — is a **catching-up** round: it is
progress, not the exit. It keeps the hold whatever else the round reached (a second, shorter seed
answering `NO_CHANGE` does not buy an early opening) and it restarts both counts below, so a long
catch-up is never mistaken for a silent network. The hold lifts in the first round in which no seed
fills the window, which leaves the node at the top of what every seed proved. The signal is evidence,
not a claim: a filled window is a window of blocks whose proof of work the node checked and which it
applied, while the seed's height scalar costs it nothing. A seed that claims a height far above the
node and trickles one block per round therefore fills no window and counts as reached, so it cannot
hold the gate past the bounds; a seed keeps the hold only while the chain it serves still holds a
whole window more than the node, round after round.

Rounds are counted fairly. The round budget (60 s) starts **after** the ranking, so the ranking can
never leave every seed untried; and a round that could not try every seed — cut by that budget, or
with a seed our own saturated transport refused (`DEFERRED`) — says less about whether the seeds
answer, so it counts only against the larger `MAX_CUT_ROUNDS` bound. That bound exists so that a seed
list that eats the budget before an honest seed is tried (a tarpit) cannot hold the node for ever: it
ends the hold after five such rounds, each lasting about the budget. Rounds that tried every seed and
reached none count against `MAX_UNREACHABLE_ROUNDS`.

Timing: the first scheduled round runs one sync period after start (10 s by default), so a node
with configured peers neither takes pushed blocks nor mines for at least that long (plus, with two or
more seeds, up to the 60 s ranking budget before the first seed is synced); if none of its
configured peers answers, the gate opens after 3 rounds (about 30 s at the default period) and the node serves
and mines as before. Both are logged (`first sync round complete` / `no configured peer answered`),
and `GET /stats` reports `initialSyncComplete` (`rhizome_initial_sync_complete` on `/metrics`), so a
miner that is quiet after a restart can be told apart from a broken one.

**Residual.** This is step 1, and it is bounded, not closed:

- If every configured seed is hostile or silent the capture remains possible: a hostile seed that
  answers is followed like any other peer (the ranking only protects against a heavier honest chain
  being answered by a lighter hostile one, and a hostile chain as long as the proven prefix ties it),
  and silent seeds open the gate after the bounds above.
- A seed that answers with nothing to adopt — the node is level with it (`NO_CHANGE`) or past the
  finality window from it (`REORG_TOO_DEEP`) — counts as reached: it is a reference the node has
  compared notes with, and a stale node behind a seed it can adopt from has already been synced.
  A seed that proves a heavier chain but pruned the bodies the node needs (`PEER_PRUNED`) does not
  count, so such a node waits for the bound instead of opening at once; it is then exposed on its
  stale tip like any node whose seeds are silent.
- A seed that lies about its height (claims more than it serves) holds the node only while it keeps
  serving new valid blocks above the node's tip in every round, which costs it real proof of work
  every round; the first round that adopts nothing lifts the hold, or the bounds above do.
- While the seeds are silent, announced peers are not used either, so a node whose seeds are all
  down is quiet for the bound (3 rounds, or 5 for the tarpit case) even when other peers are up.

Recovering automatically a local branch that was never installed (refused today with
`REORG_TOO_DEEP`, repaired by a manual data-directory wipe) is a separate specification and is not
done here.

## Invariants (must never regress)

- Sync logic depends on `PeerSource`, never on a concrete transport.
- The peer registry is the single admission choke point; a banned **host** cannot re-enter via any
  path.
- Every outbound read is size-bounded and deadline-bounded; a misbehaving peer is dropped, not
  propagated as an exception through the sync pass.
- `RHIZOME_PEER_TOKEN` goes only to configured peers, only over `https://`, and is never logged —
  and no API exists that could send it anywhere else.
- For `http://` peers the connect target is pinned to a validated IP literal before the dial;
  `https://` peers keep their hostname (P-9). Redirects refused.
- Ban score is only ever applied to a peer that has answered a well-formed protocol exchange.
- Branches are ranked by the work of their **own blocks**, the same number at the prefilter, the gate and
  the final vote (see [consensus](../consensus/spec.md) C-7).
- Block/body application under sync is serial and in-order under the engine lock — never
  parallelised.
- Sync runs off the event loop, in blocking I/O on its own thread.
- A node with configured peers takes no pushed block and mines nothing until its first sync round
  has reached a seed and caught up to it (or `MAX_UNREACHABLE_ROUNDS` rounds that tried every seed, or `MAX_CUT_ROUNDS`
  rounds that could not, have reached none); the refusal is `IS_SYNCING` and never a push fault (P-11).

## Configuration

| Variable | Purpose |
|---|---|
| `RHIZOME_PEERS` | comma-separated initial peers, each an `http(s)` URL with a host (a malformed entry refuses to start) |
| `RHIZOME_PEER_TOKEN` | outbound bearer token (configured peers, https only; at least 16 characters) |
| `RHIZOME_ADVERTISE` | public URL advertised to peers |
| `RHIZOME_ALLOW_PRIVATE_PEERS` | opt out of the SSRF/private-IP filter |
| `RHIZOME_PRUNE` | keep only the most recent N block bodies |
| `RHIZOME_SYNC` | `snap` to bootstrap from a snapshot pivot |
| `RHIZOME_SNAPSHOT_EVERY` | snapshot materialisation interval (blocks) |

## Open items

Three relay upgrades, in decreasing order of impact — none implemented, all prerequisites for a
sub-5 s target (§6.3):

1. **Compact-block relay (BIP-152 style)** — announce a header plus short transaction IDs; the
   receiver reconstructs from its mempool and requests only missing transactions, so the block on
   the wire shrinks to a few kilobytes regardless of fullness.
2. **Header-first, announce-then-pull** — relay and PoW-check the header immediately and forward it,
   then fetch/reconstruct the body; peers pull a body only if they lack it (`inv`/`getdata`), so
   each node receives a block once rather than from every peer.
3. **Persistent streaming connections** — long-lived links (WebSocket or raw binary) so a header can
   be pushed the instant it is produced, with no per-block TCP/TLS handshake.

The current relay pushes each accepted block **in full** over one-shot HTTP and periodically pulls
ranges over `/sync`.

## References

- `WHITEPAPER.md` §6.1 (transport), §6.3 (propagation and the block-time floor), §6.4 (headers-first
  sync, pruning, snap-sync), §7.3 (resource bounds), §7.4 (network security)
