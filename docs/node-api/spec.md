# Node API Specification

> Source of truth for the node's HTTP surface, configuration, authentication, and request-path
> hardening.
> Extracted from `WHITEPAPER.md` §7.3, §7.4, README and source analysis.
> **Status**: Draft — needs review

## Overview

One ActiveJ HTTP server on `RHIZOME_PORT` (default 3000) serves everything: the P2P protocol, the
explorer/query API, the operator routes, and the embedded dashboard. [NodeApi.java](../../app-node/src/main/java/rhizome/node/NodeApi.java)
is the single `RoutingServlet`; the other `*Api` classes are handler collections it composes, and
[NodeService.java](../../app-node/src/main/java/rhizome/node/NodeService.java) is the facade they
call into.

The critical constraint: **the single event-loop thread runs synchronous work under the consensus
lock**, so every route that can trigger real work sits behind both a per-IP rate limiter and an
aggregate token-bucket gate that sheds with HTTP 429 *before* doing the work.

## Scope

**Owns**

| Area | Source |
|---|---|
| Routing servlet, middleware ordering | [NodeApi.java](../../app-node/src/main/java/rhizome/node/NodeApi.java) |
| Service facade & budgets | [NodeService.java](../../app-node/src/main/java/rhizome/node/NodeService.java) |
| Configuration from environment | [NodeConfig.java](../../app-node/src/main/java/rhizome/node/NodeConfig.java) |
| Node wiring / lifecycle | [RhizomeNode.java](../../app-node/src/main/java/rhizome/node/RhizomeNode.java) |
| Response helpers, guards, log sanitisation | [ApiResponses.java](../../app-node/src/main/java/rhizome/node/ApiResponses.java) |
| Explorer handlers | [ExplorerApi.java](../../app-node/src/main/java/rhizome/node/ExplorerApi.java) |
| Emission fragment & schedule read | [EmissionApi.java](../../app-node/src/main/java/rhizome/node/EmissionApi.java) |
| Contract / log / SSE handlers | [ContractApi.java](../../app-node/src/main/java/rhizome/node/ContractApi.java), [SseLogHub.java](../../app-node/src/main/java/rhizome/node/SseLogHub.java) |
| Box, token, state, sync handlers | [BoxApi.java](../../app-node/src/main/java/rhizome/node/BoxApi.java), [TokenApi.java](../../app-node/src/main/java/rhizome/node/TokenApi.java), [StateApi.java](../../app-node/src/main/java/rhizome/node/StateApi.java), [SyncApi.java](../../app-node/src/main/java/rhizome/node/SyncApi.java) |
| Feature flags / stats / asset serving | [DashboardApi.java](../../app-node/src/main/java/rhizome/node/DashboardApi.java), [StatsWindowService.java](../../app-node/src/main/java/rhizome/node/StatsWindowService.java), [DashboardAssets.java](../../app-node/src/main/java/rhizome/node/DashboardAssets.java) |
| Scan registry | [ScanRegistry.java](../../app-node/src/main/java/rhizome/node/ScanRegistry.java) |

**Does not own**

- Outbound peer requests and peer-token scoping → [networking](../networking/spec.md)
- The dashboard's client-side code → [dashboard](../dashboard/spec.md)
- Domain semantics behind each route → the respective domain specs

## Route inventory

| Group | Routes |
|---|---|
| **P2P protocol** (stay open even with `RHIZOME_API_TOKEN`) | `/block`, `/blocks`, `/block_count`, `/headers`, `/sync`, `/total_work`, `/difficulty`, `/peers`, `/orphan`, `/state/snapshot/info`, `/state/snapshot/chunk` |
| **Ingest** (`INGEST` guard: open even with `RHIZOME_API_TOKEN`; budgeted and strike-tracked instead) | `/add_transaction`, `/add_transaction_json`, `/submit` |
| **Operator** (`OPERATOR` guard: gated by `RHIZOME_API_TOKEN`) | `/add_peer`, `/call_readonly`, `/scan/register`, `/scan/deregister` |
| **Explorer / query** | `/transaction`, `/address_txs`, `/wallet`, `/mempool`, `/stats`, `/metrics`, `/info`, `/features`, `/contract`, `/logs`, `/logs/stream` |
| **Boxes** | `/box`, `/boxes`, `/scan/boxes`, `/scan/list` |
| **Tokens** | `/token`, `/tokens`, `/token_balance` |
| **State** | `/state`, `/state/proof` |
| **Dashboard** | `/`, `/dashboard`, `/dashboard/*` |
| **Documentation** | `/docs/manifest.json`, `/docs/*.md` — the repository markdown bundled at build time, served with the dashboard's security headers; see [dashboard](../dashboard/spec.md) U-8 |

## Features

### A-1 — Environment-variable configuration *(implemented)*

| Variable | Default | Purpose |
|---|---|---|
| `RHIZOME_NETWORK` | **none — required** | `mainnet` (refused while its shipped genesis allocation is provisional, unless `RHIZOME_SNAPSHOT` is set), `testnet` (low difficulty, `minFee = 0`), `devnet`, or `staging` (mainnet-faithful public rehearsal network, chain id 4, real Pufferfish2 PoW, its own pinned genesis at `genesis/rhizome-staging.json` — `genesisDifficulty`/`minDifficulty = 8`, a documented development-box placeholder to be re-measured on the real campaign VMs before a real public launch); absent, blank or any other value is **refused at startup** |
| `RHIZOME_PORT` | `3000` | HTTP API port |
| `RHIZOME_BIND_ADDRESS` | `127.0.0.1` | bind address; binding a public address additionally requires `RHIZOME_API_TOKEN` or `RHIZOME_ALLOW_OPEN_API=true` |
| `RHIZOME_API_TOKEN` | — | bearer token gating state-changing/operator routes; at least 16 characters, a shorter value refuses to start |
| `RHIZOME_PEER_TOKEN` | — | outbound peer bearer token (see [networking](../networking/spec.md) P-8); same 16-character minimum |
| `RHIZOME_ALLOW_OPEN_API` | — | opt out of the operator-route gate: run with no `RHIZOME_API_TOKEN` where those routes are reachable beyond this host (a non-loopback bind, or a loopback bind named under a public host behind a reverse proxy). It never waives `RHIZOME_TRUST_XFF` |
| `RHIZOME_TRUST_XFF` | `false` | key rate limits, push-strike tables and scan ownership on the right-most `X-Forwarded-For` hop. Required, whatever the token, by a loopback-bound node that advertises or allow-lists a non-loopback host (see [operations](../operations/spec.md) O-2) |
| `RHIZOME_ALLOW_PRIVATE_PEERS` | — | opt out of the SSRF/private-IP peer filter |
| `RHIZOME_DATA` | `./data` | RocksDB data directory |
| `RHIZOME_SNAPSHOT` | per-network shipped default | snapshot file seeding the genesis. Unset, the network's own shipped allocation is used: mainnet's is provisional, so mainnet refuses to start without this variable; staging loads its own; testnet/devnet an empty snapshot. Whatever the source, a network profile that pins a genesis supply refuses to boot on a total mismatch (see [consensus](../consensus/spec.md) C-11) — no flag weakens the check |
| `RHIZOME_MINER` | — | reward address (enables block production) |
| `RHIZOME_PEERS` | — | comma-separated initial peers, each an `http(s)://` URL with a host; any other entry refuses to start, naming it; a node with configured peers holds block ingest and mining until its first sync round (A-19) |
| `RHIZOME_ADVERTISE` | — | public URL advertised to peers; must be an `http(s)` URL with a host |
| `RHIZOME_BLOCK_INTERVAL_MS` | block target | producer pacing override (local devnets) |
| `RHIZOME_VOTE` | — | miner's economic-parameter vote |
| `RHIZOME_PRUNE` | — | keep only the most recent N block bodies |
| `RHIZOME_SYNC` | `full` | `snap` for snapshot bootstrap; `full` (the default, also when unset) replays from genesis; any other value refused at startup |
| `RHIZOME_SNAPSHOT_EVERY` | — | snapshot materialisation interval (blocks) |

Parsing is strict. The boolean switches (`RHIZOME_ALLOW_OPEN_API`, `RHIZOME_ALLOW_PRIVATE_PEERS`,
`RHIZOME_SNAP_ALLOW_HTTP`, `RHIZOME_PROTECT_READS`, `RHIZOME_TRUST_XFF`) accept exactly `true` or `false`
(case-insensitive; unset or empty is `false`), the two tokens need at least 16 characters, and every
`RHIZOME_PEERS` entry must be an `http(s)` URL with a host. Anything else is a startup error naming the
variable (the entry, for a peer; never the token's value) — `RHIZOME_TRUST_XFF=yes` must not silently read
as `false` behind a proxy (API-20).

### A-2 — API-token gating *(implemented)*

When `RHIZOME_API_TOKEN` is set, the **operator** routes (`/add_peer`, `/scan/*`, `/call_readonly`)
require `Authorization: Bearer <token>`; **P2P protocol endpoints and the ingest routes stay open**.

> `/submit` and `/add_transaction*` used to be token-gated, which was wrong for any public node: a
> gossip-learned peer never receives `RHIZOME_PEER_TOKEN` (by design, networking P-8), so gating
> ingest stopped gossip converging. Ingest is now defended by what a bearer cannot give: the
> aggregate submit and mempool-signature budgets, a per-client share of each (one client key, the IPv6
> /48 or the IPv4 address, may take at most 1/10 of a bucket per window), and the push-strike table,
> which also counts bodies that fail to *decode* and structurally invalid box/token payloads; a push that
> re-sends a payload the same client already pushed twice (a replay) is refused without a strike. Under
> `RHIZOME_PROTECT_READS` every
> route but the static shell, ingest included, still requires the bearer.
>
> The order of the HTTP-side ingest checks is cheapest first (API-14). The per-IP rate limiter is charged
> before the Host and CSRF refusals, because it is a cheap in-memory counter per client and charging it
> first bounds the flood of refused requests itself. A body with a content coding is refused 415 next
> (A-7). The push-shed, the bearer gate, the Host check and the CSRF check follow; they cost nothing
> against the shared budgets. Then the aggregate submit budget is debited by the middleware, before
> `/submit` decodes its body (S6): a refused request costs it nothing, while an undecodable or oversized
> body spends its unit and earns a strike. `/add_transaction*` debit the mempool-signature budget in two
> steps. The middleware debits the client's share (1/10 of the bucket) at the same point, before the body
> is read and queued for decode on the ingest pool that `/submit` shares, so one client cannot fill that
> queue (64 tasks) and shed block gossip with 429. The aggregate is debited after the body decodes,
> because the pool-held check needs the decoded transaction; a transaction decode is a small, bounded
> allocation, so that ordering is accepted. The aggregate is debited before the engine or the pool runs
> its checks. A transaction the pool already holds takes no aggregate unit, since its repeat is answered
> `ALREADY_IN_QUEUE` without a new verification bound; it still spends its sender's share. A block always
> takes a submit unit, because no lock-free known-block lookup exists. A rejection
> that only the engine or the pool can decide (a wrong parent, a chain id, a fee, a size, a timestamp,
> a merkle root) still debits the budget: the engine-side checks run after the unit is spent, and that
> residual is bounded by the per-client share and the strike table (API-14). A wallet that retries a
> refused push spends the per-IP limiter and the aggregate budget on each retry: an accepted cost.
>
> A replay is a push of a payload (a block or transaction hash) that the same client has already pushed
> twice within the last 60 s. The first and second push of one payload by one client reach the engine or
> the pool (`REPLAY_FREE_PUSHES = 2`), so two honest relays behind one address can each push the same
> block once. The third and every later push is a replay: it is answered 400 `{"error":"push replayed"}`
> after its body decodes and before the engine or the pool runs (for a transaction, before it takes an
> aggregate mempool unit). A replay is never a strike. Three or more honest nodes behind one NAT address
> each relay every item once, and when replays struck, they shed every push from that address within a
> minute, its own freshly mined blocks included. Only provable faults lead to the shed: bodies that do not
> decode and payloads refused as structurally invalid. A replaying client is bounded by its per-client
> share of the submit or mempool budget and by the decode of its body (residual, API-14). A replay of an
> invalid payload is refused as a replay too, so a client that repeats one invalid payload is struck for
> its first two pushes only (residual, API-14). The check comes before a push and the count after it, so
> concurrent identical pushes can pass together, at most one per ingest worker. The replay memory is one
> table shared by every client, bounded at 65 536 (client, payload) pairs with the oldest evicted first,
> so a client that cycles more distinct payloads than that within a window is not refused for the cycle
> (residual, API-14). The same payload relayed by another client is gossip and is not a replay. A direct
> loopback client is this host: its repeats never count as replays,
> because the nodes co-located on a host share its address and relay to one another, and it is exempt from
> the per-client share for the same reason. Both exemptions come from one predicate, `NodeApi.directLoopback`,
> which holds only without `RHIZOME_TRUST_XFF`. With `RHIZOME_TRUST_XFF=true`, a direct loopback peer that
> sends no `X-Forwarded-For` is charged its share under its loopback key and its repeats are tracked as
> replays, because a socket address behind a trusted proxy proves no co-located sender. A forwarded hop is
> never exempt. Provable junk from any client still strikes at once. Node-side retry directives
> (`IS_SYNCING`, `NODE_DEGRADED`, `SUBMIT_THROTTLED`) are never remembered, so they are never replays and
> never strike. `BALANCE_TOO_LOW` and `QUEUE_FULL` are remembered like any other answer: an identical push
> of them past the allowance is refused as a replay. A wallet that retries one of them in a loop is refused
> after two free pushes, without a strike, so co-located nodes behind its NAT address are not shed with it.
> An honest retry within the two free pushes stays free.
>
> Without `RHIZOME_TRUST_XFF` behind a reverse proxy every client arrives as the loopback address, so
> every client gets the loopback exemption: none of them is refused as a replay, and none is held to
> the per-client share (API-16, API-19).

Peer-sync serving routes (`/sync`, `/headers`, `/blocks`, `/block`, `/orphan`,
`/state/snapshot/chunk`) meter against their own aggregate bucket, separate from the explorer-read
bucket (`/stats`, `/metrics`, `/transaction`, `/address_txs`, `/boxes`, `/tokens`, `/contract`,
`/wallet`, `/box`, `/token`, `/token_balance`, `/state`, `/state/proof`), so neither can shed the
other.

### A-3 — Browser-surface hardening: CSRF + DNS-rebinding *(implemented)*

A browser state-changing POST must clear **two** gates:

1. Its `Host` must be one of the node's configured authorities (advertised host plus loopback). A
   rebound page carries the attacker's own hostname, so it is refused **even though rebinding makes
   `Origin == Host` look same-origin**. The Host allowlist is the **load-bearing anti-rebinding
   control**.
2. It must be same-origin **and** carry a non-simple `X-Rhizome-Request` header.

The marker check alone does not stop rebinding, because a same-origin page sets custom headers
freely. The `Host` allowlist also applies to reads.

The guard **fails closed** on an `Origin` it cannot read: a present `Origin` that is empty or does
not parse as a URI (a `{`, a space) is refused with the same 403 as any cross-origin POST, with or
without a `Host` header and with or without an allowlist. A request with no `Origin` header at all
(a peer or CLI client) is never refused by this guard.

### A-4 — Aggregate token-bucket gates *(implemented)*

Because the single event-loop thread runs synchronous work under the consensus lock, three
**aggregate (all-IP)** token-bucket gates sit *above* the per-IP rate limiter, each shedding with
HTTP **429 before doing the work**:

| Gate | Bounds |
|---|---|
| submit budget | submit-triggered memory-hard PoW hashes |
| read-only gas budget | `/call_readonly` VM gas |
| read budget | explorer reads that decode blocks under the lock |

`/submit` debits the submit budget **behind the cheap Host and CSRF refusals and before its body decodes**
(S6): a request those refuse costs no aggregate budget (API-14). An undecodable or oversized `/submit` body
spends its unit and is refused as junk or shed with 429, and earns a strike. `/add_transaction*` debit their
client's share of the mempool-signature budget at the same point, **before the body is queued for decode**
on the ingest pool `/submit` shares, and the aggregate **after the body decodes and before the pool runs its
signature check**, because the pool-held check needs the decoded transaction. A transaction the pool already
holds takes no aggregate mempool-signature unit, only its sender's share. A block always takes a submit unit, even a known one, because checking whether a
block is already known needs the consensus lock and no lock-free lookup exists (residual, API-14). A
rejection that only the engine or the pool can decide (a wrong parent, a chain id, a fee, a size) also takes
its unit: the residual is bounded by the per-client share of each bucket and by the push-strike table
(API-14).

### A-5 — Read-cost weighting *(implemented)*

`/transaction` and `/address_txs` decode up to `depth` full blocks under the consensus lock but were
weighted at the light header-scan rate (`depth/20`), ~20× below the per-block cost the aggregate
read gate was sized for. Both are now weighted by the blocks they **actually decode**, like
`/blocks` and `/stats`.

### A-6 — Prune-aware responses *(implemented)*

Explorer reads answer **410 GONE with the prune watermark** on a discarded height instead of a
generic 400, and their tip-backward scans **clamp to the watermark** rather than reading pruned
bodies. `/sync` for a discarded range answers 410 with the watermark; `prunedBelow` is advertised on
`/info`.

### A-7 — Slow-loris defence *(implemented)*

A read/write **inactivity timeout** closes a client that trickles a request or drains a response
byte by byte, so a pool of stalled sockets cannot occupy the single event-loop thread.

The inactivity timeout does not bound a request body that trickles: every byte resets it. So each
body read on the API also has a **total deadline** (10 s; 20 s for `POST /add_transaction_json`, whose
body is twice the binary size; 30 s for `POST /submit`), after which the request is answered 408 and
its connection is dropped. A body that is refused before its route takes it (a 401, 403, 429 from the
guards, or a path no route claims) is dropped with its connection the same way, one second after its
answer, so a refused trickle does not outlive the answer either. The refused body is not read, so a
sender still writing a large one (a 4 MiB block) stalls until that drop. A peer still gets the answer:
the JDK HttpClient that `PeerBroadcaster` uses reads the response while it sends, so after the drop it
still reports the 429, not a failed send (`NodeApiSlowBodyTest#aRefusedFullSizeBlockStillReachesAJdkSenderAsA429`).

A request that announces a body under any content coding other than `identity`, in any of its
`Content-Encoding` headers, is answered **415** right after the per-IP limiter, before any guard or route
reads its body. ActiveJ inflates a gzip body on the event loop, each buffered input buffer whole, before a
route's cap sees any of it: about 16 KiB of compressed zeros cost 16 MiB of work and allocation per request,
and the in-flight budget below counted only the route's cap. No client of this API compresses a body. The
body is not taken, since taking it starts the inflation: the server discards it as it arrives, and the
connection is dropped one second after the answer, like any other refused body.

The deadline is a delivery rate: a 4 MiB `/submit` block must arrive in 30 s, about 140 KB/s (1.1 Mbit/s).
A peer on a slower uplink cannot deliver a full block at all, and the sender counts the 408 as a failed
send, so a slow but honest peer that keeps trying full blocks can be evicted by its receivers. That
is accepted: a block that large is not expected on the testnet, and the alternative is a connection held
open by a trickle.

All body reads share one **in-flight budget** of 64 MiB, reserved at each route's cap before the read
starts (not at the declared length). A body past the budget is answered **429 "server busy"**
before any of it is read; a gossip sender treats a single 429 as pacing, and only a long streak of them
as one failure (catalogue row NET-12). The reservation is held until the route's handler has
answered, not only until the body is read: a body read in full is still referenced by the handler, and
by the ingest pool's queue while it waits for a worker, so it must count until then. A failed read keeps
its reservation until the body's stream is closed (up to one second after its 408 or 400 answer), so a
timed-out body keeps counting against the budget until it is actually dropped.

One client holds at most **16 MiB** of that budget: three bodies at the 4 MiB block cap, or about 125 at
the transaction cap. The client is the key of every other per-client share (`NodeApi.clientShareKey`):
the IPv4 address or the IPv6 /48, read from the right-most `X-Forwarded-For` hop behind a trusted proxy
(`RHIZOME_TRUST_XFF`, required behind the reference nginx configuration, [operations](../operations/spec.md)
O-2). A direct loopback client, this host itself, is held to the whole budget only, like every other
share. A client past its share is answered **429 "too many request bodies in flight from this client"**
before any of its body is read: a whole answer with its length, and the connection is dropped one second
later, like any refused body. A response already started is never cut for it. A client with nothing in
flight is always within its share, so a body larger than the share still has a way in. Its share comes
back on the same events as the reservation: the handler's answer, or the close of a failed read.

What ordinary clients hold, measured on two nodes of this build (a miner pushing a block every 20 ms,
then every 500 ms, to a node that has it as its only peer; an explorer and a wallet against a third
node): the miner held at most two block bodies at once at the other node (8 MiB, each reserved at the
block cap) and one small announcement; the wallet, which sends one transaction after the other, one
transaction body (130 KiB); the explorer, which only reads, none. Several nodes behind one address share one share: three full block
bodies fit at once, and a fourth is answered 429, which a gossip sender reads as pacing (NET-12); the
block still arrives through the pushes to other nodes, or at the next sync with a miner that others can
dial. The price of a share per address is paid behind a shared address (a router, an operator's address
translation, an IPv6 /48 cut between subscribers): one client there that announces three `/submit`
bodies and sends none keeps its neighbours' blocks out of this node for about 30 s, and can repeat it. A
miner that others cannot dial, so whose blocks leave by push only, needs peers in more than one place.

The trade-off is availability, not memory: five clients (five IPv4 addresses, or five IPv6 /48) that
announce `/submit` bodies and send none still hold the whole budget for up to 30 s each, and can repeat
that, refusing honest gossip (429) for as long as they do. Memory held by request bodies stays bounded
at 64 MiB in total, queued bodies included.

The constants and the reasoning sit in `NodeApi` (`BODY_DEADLINE`, `JSON_TX_BODY_DEADLINE`,
`BLOCK_BODY_DEADLINE`, `IN_FLIGHT_BODY_BYTES`, `CLIENT_IN_FLIGHT_BODY_BYTES`). Proofs: catalogue row API-22.

### A-8 — Feature flags *(implemented)*

`GET /features` reports which optional layers this build has (boxes, tokens, contracts, dry-run), so
the dashboard keeps a page dormant on a node built without a layer.

It reads the state root under the engine lock, so it runs on the general worker pool like `/stats`, not
on the `sync` pool that `/sync` and `/headers` depend on: at its per-IP cost of 1 a flood of it filled
that pool's queue while the lock was held (API-18). It carries no read budget, like `/difficulty`: one
O(1) lock read, where the read budget bounds block decodes and fan-out reads.

### A-9 — Log feed and SSE *(implemented)*

`GET /logs?height=N` (one block), `GET /logs?fromHeight=N` (height-cursor scan whose `toHeight` is
the next cursor), and `GET /logs/stream` (SSE). See [contracts](../contracts/spec.md) V-6 for the
push/cursor contract. Log output is sanitised (`ApiResponses.sanitizeForLog`).

### A-10 — Read-only contract dry run *(implemented)*

`POST /call_readonly` runs a `CALL` against committed state and **discards every write**, executing
against a throwaway state overlay. It pays the same intrinsic `CALL_BASE + input bytes × PER_BYTE` as
a real call, so its `gasUsed` is what the call will use, and is bounded by the aggregate read-only
gas gate.

### A-11 — Scan registry *(implemented)*

`POST /scan/register` / `POST /scan/deregister` / `GET /scan/list` / `GET /scan/boxes`. Scan ids are
**CSPRNG-generated** so an unauthenticated caller cannot enumerate and wipe another app's scans;
per-client caps with LRU eviction bound the registry. Scans are **node-local, not consensus**.

Ownership is the source address **plus** an optional `X-Scan-Owner` secret the client chooses and
sends on all four routes. Send one whenever the node is reached through a NAT, a shared VPN or a
reverse proxy: there every co-tenant arrives with the same address, so address-only ownership let
them list, query and deregister each other's scans. Both halves must match — the same secret from a
different address does not carry ownership either. The node stores only its SHA-256. A client that
sends no header keeps the address-only behaviour, which is all a single-tenant deployment needs.

### A-12 — ActiveJ v7 server defaults *(implemented)*

> Added: 2026-08-09 | Source: feature `001-activej-v7-java25`

The server runs on the **ActiveJ v7.0.0 fork** (pin rationale → [platform](../platform/spec.md)
P-3). v7 ships hardening defaults that sit *underneath* this spec's own bounds. The rule is that
**Rhizome's explicit configuration governs and the v7 defaults are a strict superset** — a backstop
that catches anything a route forgets, never the primary bound.

| Concern | v7 default | What actually governs |
|---|---|---|
| Read/write inactivity timeout | 60 s | The explicit **30 s** `withReadWriteTimeout` on the HTTP server — A-7's slow-loris bound. Tighter than the default, so the default never fires first. |
| Request body ceiling | 100 MB | Per-route body caps (`NodeApi` `withBody`, the collector that replaced `loadBody` for A-7's deadline), all far below 100 MB. No `withMaxBodySize` is set; the ceiling is a backstop for a route that ever ships without a cap. |
| Head parsing | strict RFC 7230 | Already the expected behaviour — malformed request heads answer **400**. |
| `ByteBufPool` retention | changed in v7 | Not reachable. `lib-persistence` abandoned pooled buffers deliberately (leak, audit F12) and uses plain allocations; the single explicit `ByteBuf.recycle()` in the repo is in test code. |

Consequences for the streaming routes, which are the timeout-sensitive ones — `GET /logs/stream`
(SSE), `GET /sync`, `GET /headers`:

- The SSE **15 s heartbeat** is what keeps `/logs/stream` alive across both the 30 s explicit
  timeout and the 60 s v7 default. It is a correctness requirement of the timeout interplay, not a
  cosmetic keep-alive — removing it closes idle streams.
- No `-Dactivej.*` system-property override is set anywhere, and no route relies on an implicit
  timeout or on the 100 MB ceiling as its only bound.

Two long-standing workaround comments were re-verified against v7 and still hold: the interned-header
lookup and the `Promise.ofBlocking` offload path (which swallows `RejectedExecutionException`) in
`NodeApi.java`.

### A-13 — Fail-fast genesis boot *(implemented)*

Genesis validation happens **before the port is bound**, so a misconfigured node never reaches a
half-serving state: the snapshot is resolved (`RHIZOME_SNAPSHOT` → the network's shipped default),
parsed under the decode-time bounds, checked chain-id → signed-range → pinned total, and only then
seeded. Any failure is an exception that ends the process with both totals named in the message;
there is no degraded or "continue anyway" mode for a genesis mismatch.

The refusal is identical on every boot path — fresh data directory, existing data directory
(where it precedes the stored-genesis re-verification, so the operator sees the more actionable
message first), and a boot whose snap-sync bootstrap attempt aborted and fell through. Verified at
the process level, not just in-JVM: the `E2EGenesis*` suites boot real `RhizomeNode` processes and
assert the port is never opened. Exotic snapshot paths (a directory, a writerless FIFO, a symlink
retargeted mid-read) fail cleanly and promptly rather than hanging the boot.

### A-14 — Reorg-window gate on chain-serving reads *(implemented)*

While the engine sits inside a reorg window its canonical chain is truncated at the fork height,
so a route that reads it would serve a view that is momentarily neither the old chain nor the new
one. `/blocks`, `/block`, `/block_count`, `/total_work`, `/stats` (and `/sync`, `/headers` in
`SyncApi`) therefore answer **503 during a reorg** rather than serve it — the read-side mirror of
the write-side doctrine that already fails a new-tip `addBlock` with `IS_SYNCING`. A peer sees a
transport failure it retries and never penalises, instead of a truncated view it could misread as
a protocol violation and ban the node for (testnet campaign S5).

The window is opened by both synchronizers. `HeaderSynchronizer` holds it across its whole pop,
body-apply and restore sequence, which spans network I/O. `ChainSynchronizer`'s full-block fallback
opens it too, but inside the single engine-lock hold that covers its sequence, so there it never
spans a download. Readers that check `isReorgInProgress` get the `503` at once in either case,
instead of queuing on the lock.

The gate is what makes a **multi-read handler** safe. `/stats` joined the set with the supply-aware
subsidy dispatch below: it takes the consensus lock once for the tip height and again for the tip's
parent header, and a reorg landing between the two acquisitions would pair a stale height with a
header from the other branch.

### A-15 — Supply-aware `/stats` subsidy *(implemented)*

`GET /stats` reports the subsidy the way consensus dispatches it ([consensus](../consensus/spec.md)
C-10): the supply-aware `miningReward(height, parentSupply)` when the tip height is curve-active
**and** the parent header commits a supply, the height-only geometric value otherwise — including
at genesis, which has no parent header and pays no coinbase. The field stays a plain JSON number;
no new route, no new field, no unit or format change across the activation boundary.

The parent supply is captured in the **`StatsWindow` cache**, recomputed once per tip movement,
not once per poll — so repeated dashboard polling at a stationary tip takes no extra lock for this
field. The window normally already covers `tip - 1`; a window narrower than two blocks fetches that
one block directly rather than assuming coverage. Display-only: no consensus path reads it (the
rendering contract is [dashboard](../dashboard/spec.md) U-1).

### A-16 — Emission observability surfaces *(implemented)*

007-emission-observability publishes the monetary state and the emission schedule on four surfaces:
two modified additively (`/info`, `/stats`), one new (`/emission`), one existing and reused
unchanged (`/block`). Every monetary value is a JSON **decimal string in base units** (64-bit
quantities must not become JS numbers); heights, counts and basis points are JSON numbers; `rule`
is a string (`"curve"` | `"geometric"`).

**The shared `emission` fragment** (one writer in `EmissionApi`, nested identically under
`/info` and `/stats` so the two routes cannot drift). Thirteen fields: `rule` (the rule governing the
**next** block), `activationHeight` (`0` = never), `supply` (the tip header's committed value —
JSON `null` when not committed, `"0"` is a legal committed value and is never conflated with
absence), `subsidy` (the **next** block's subsidy, dispatched through the consensus
`miningReward(height + 1, supply)` — verifiable from this response alone; distinct from
`/stats.miningReward`, which keeps its pre-existing meaning: the subsidy the **tip's** coinbase
paid), `target` (**the live `S*(h)` for the next block**, not the peak — 008 repointed it so a
consumer that keeps reading `target` always gets the number that actually governs), `peakTarget`
(the constant `S*_peak` — the figure that moved aside), `decayStartHeight` (`H_d`; `0` = never),
`distanceToTarget` (signed `S*(h) − supply`; **may be negative** once the decayed target falls
below supply; `null` when supply is absent **or** the curve does not govern the next block — a
chain the curve does not govern is not converging on the target), `progressBps` (unclamped integer
basis points of `supply/S*(h)` — may legitimately exceed `10000`, and keeps growing past it as the
target decays; nullable under the same conditions as `distanceToTarget`), `obligation` (the next
block's derived burn obligation, `max(0, −raw(supply, S*(h)))` — `"0"` when the curve governs and
the raw value is non-negative, positive once the target is below supply, `null` when the curve
does not govern; **a rate signal only — the enforced clamp is `burnDebt`**, see below), `floor`
(`R_min`, reported beside the subsidy so a flat tail is recognisable as a floor), `burned`
(**009 repointed**: the **tip block's** destroyed amount, `parent.supply + minted(tip) −
tip.supply`, recovered from the two headers; never `null` — `"0"` where nothing was destroyed),
`burnDebt` (**009, new**: the **next** block's carried debt `max(0, supply + minted(h+1) −
S*(h+1))` — the stock standing between supply and the live target; `null` where the curve does
not govern the next block or supply is absent, `"0"` where the curve governs and nothing is owed
— absence is `null`, never `0`), and `decimalScaleFactor` (base units per display unit, present
so the fragment is self-describing).

**The `burned` repoint, with its rationale (009).** The field shipped as the constant `"0"`,
documented as a cumulative total. A genuine cumulative total is **not derivable** — the chain
tracks neither cumulative minted nor cumulative burned — so honouring the old documentation would
require a persisted counter that could not reverse structurally on a reorg, exactly the state 008
and 009 both refuse. Repointing a published field to the quantity that actually governs is this
surface's own precedent (008 repointed `target` from the peak to the live value). The observable
value is unchanged in every case that has ever occurred (`"0"`), but the documented meaning
changes: the fragment now carries the **per-block** burned figure and the **stock** debt — and
deliberately no cumulative counter of either.

**`/info`** (A-15's classification unchanged: per-IP cost 1, `PEER_PROTOCOL`, **no reorg-window
gate, never 503**) sources `height` and `emission.supply` from **one** compound consensus-lock
acquisition (`ChainEngine.tipSupply()`), so a reorg can never tear the pair; the compound read
costs one acquisition — no more than the pre-feature height read — which is what lets `/info` stay
outside the A-14 gate. The whole response stays under the 4 KB peer cap (`HttpPeerSource`
`SCALAR_CAP`) with ≥ 50% headroom. `chainId` and `prunedBelow` keep their exact types (the wallet
and peer pruning probes read them by name).

**`/info` chain identity.** `/info` also carries `genesisHash` (hex hash of block 1), `minFee`
(base units) and `rulesetVersion` (hex SHA-256 over `NetworkParameters.canonicalRuleset()`, the one
canonical encoding of every consensus constant and of the fork-choice rule — adding a consensus field
means adding it there, a reflective test enforces it). Peers read `chainId` and `genesisHash` before admitting a candidate
and refuse a mismatch; a `rulesetVersion` mismatch only logs a warning. A field absent from an
older node's `/info` is treated as unknown and allowed (every pre-launch node is upgraded anyway).

**`/stats`** adds the identical fragment, sourced from the `StatsWindow` cache's tip fields — a
stationary dashboard poll takes no extra consensus lock for it. Its classification (cost
`STATS_WINDOW`, `READ_BUDGET`, A-14 503) is unchanged.

**`GET /emission`** — the schedule read: network name, `rule` (the schedule's
*policy*: `"curve"` when the profile schedules the curve at all), `activationHeight`,
`supplyTarget` (the **peak** — correctly named; the live target is the fragment's `target`),
`coefficient`, `steps`, `floor`, `genesisSupply` (`null` on an unpinned profile),
`decimalScaleFactor`, `burnShareNum` / `burnShareDen` (009: the pinned burn share, decimal
strings, beside the other pinned constants so an independent implementer can reproduce the burn
rule from this route alone; height-invariant, so the memo key is unaffected), `decay` (008: the eight decay constants — `startHeight`, `epochBlocks`,
`num`, `den`, `targetFloor`, `epochsToFloor`, `floorArrivalHeight`, `perEpochReductionBound` —
all decimal strings, so a consumer can reproduce the whole schedule without a second endpoint),
`sampleHeight` (008: the height the samples were drawn at — named so a consumer never has to
infer which live target the samples reflect), and `samples` — **exactly 64** entries on a
curve-scheduling profile, **exactly 0** otherwise (an empty array is the statement "this chain is
not curve-governed", not a failure). Sample `i` sits at `i × ⌊(S* + S*/4) ÷ 64⌋`, so the last
sample lies above `S*` and the flat `R_min` tail is visible; every sampled subsidy passes through
the single clamp site (`miningReward(sampleHeight, supply)` — evaluated against the **live
target** at `sampleHeight`), so the served curve is exactly what a miner is paid at that height —
never negative, never below the floor. Classification: `get("/emission", 1)` — per-IP cost 1,
**no guards, no aggregate budget, no consensus lock, no chain state read on the route**; the
payload is memoized as **one entry keyed by decay-epoch index** (size 1, replaced only when the
index changes — on a profile at the `0` sentinel the index is constant and the payload is
identical for the life of the process, exactly 007's behaviour), so per-request serialization and
per-request curve dispatch stay at zero. A verification test (`EmissionApiTest`) asserts every
served sample equals a direct evaluation of the same profile's dispatch, and that the memo is
replaced across an epoch boundary and served from the memo within one.

**`/blocks`** gains `supply` on each summary entry — emitted only when committed (`>= 0`), with
the same decimal-string encoding `Block.Serializer.writeJsonBody` applies, so a chain that commits
no supply produces summaries with no `supply` key at all. Cost is zero marginal: the handler
already decodes each block in the range; route cost, `BLOCKS_RANGE_MAX` cap, read-budget guard and
the 410-below-watermark behaviour are unchanged.

### A-17 — OpenMetrics-style scrape endpoint *(implemented)*

`GET /metrics` is a text-format projection of the **same** per-tip `StatsWindowService.StatsWindow`
cache `/stats` reads — no new instrumentation, no new counters, no extra consensus-lock
acquisition. It is guarded **exactly like `/stats`**: identical cost (`DashboardApi.STATS_WINDOW`,
the same cache-driven weight `/stats` carries), the same `READ_BUDGET` aggregate gate, the same
A-14 reorg-window gate (**503 while a reorg is in progress**, for the same tear-safety reason —
the handler reads height and the tip's parent supply together), and the same `RHIZOME_PROTECT_READS`
treatment: it is a plain browser/scraper-reachable read (not `PEER_PROTOCOL`), so with
`RHIZOME_PROTECT_READS=true` it is gated behind `RHIZOME_API_TOKEN` like every other non-shell
route, and stays open otherwise. A stationary scraper poll costs the read budget nothing beyond
what `/stats` already costs.

Response is `Content-Type: text/plain; charset=utf-8` (via `ApiResponses.text`, `X-Content-Type-Options:
nosniff`), one `# TYPE <name> gauge` line plus one `<name> <value>` line per metric. Values follow
`/stats`'s own null-vs-value convention: a figure the chain's state cannot support is **omitted**
rather than fabricated as `0` or `-1` (the text exposition format has no null). Metric names
(`DashboardApi.metrics`):

| Metric | Meaning |
|---|---|
| `rhizome_height` | tip block count |
| `rhizome_difficulty` | current difficulty |
| `rhizome_total_work` | cumulative work of the chain's own blocks, uncles not counted, as a float (the exact `BigInteger` detail stays `/stats`-only) |
| `rhizome_peers` | known-peer count |
| `rhizome_mempool_size` | mempool transaction count |
| `rhizome_avg_block_interval_ms` | average interval over the stats window |
| `rhizome_last_block_timestamp_seconds` | tip block timestamp, converted from epoch **milliseconds** to the OpenMetrics **seconds** convention |
| `rhizome_reorg_in_progress` | `1`/`0` |
| `rhizome_degraded` | `1`/`0` — operator-visible degraded marker (e.g. a failed reorg restore) |
| `rhizome_sync_rounds_without_progress` | sync health counter |
| `rhizome_sync_peers_banned` | peers the last sync round skipped as banned |
| `rhizome_sync_eclipsed` | `1`/`0` |
| `rhizome_pruned_below` | prune watermark |
| `rhizome_supply_base_units` | tip committed supply — **omitted** on a chain that has not committed a supply |
| `rhizome_max_reorg_depth` | configured reorg-depth bound |

### A-18 — 64-bit quantities above 2^53 are decimal strings *(implemented)*

> Lot L15 of the pre-testnet hardening. A **deliberate API break** made before any integrator
> exists: a bare JSON number above 2^53 is rounded by a JavaScript `Number` (the dashboard's
> `JSON.parse`, any browser or Node client), so a field that can legitimately exceed 2^53 is
> written as a **decimal string** in base units, never as a number. A-16 already did this for the
> emission surface and `timestamp`/`supply` already were strings on blocks; this closes the
> remaining fields.

The rule is by **range**, not by type: a field is a string when nothing in consensus bounds it below
2^53, and stays a JSON number when something does.

| Field | Routes | Why |
|---|---|---|
| `totalSupply` | `/token`, `/tokens` | a mint amount is chosen by the minter anywhere in `1..2^63-1` |
| `balance` (token) | `/token_balance`, `/tokens?holder=` | a balance is bounded only by the supply it came from |
| `gasPrice` | every transaction object (`/transaction`, `/address_txs`, and the transactions inside `/block`) | consensus requires `value + gasLimit × gasPrice` to be affordable, so a call with `gasLimit = 0` may name any price up to 2^63-1 |

Both JSON writers emit it identically (`JsonSink.fieldLongAsString`, and the `org.json` tree
`Transaction.toJson`), pinned by `JsonWriterEquivalenceTest`, `BoxTokenJsonEquivalenceTest` and
`ExplorerJsonEquivalenceTest`.

Fields that **stay numbers**, and the bound that lets them: native `amount`, `fee`, `balance` and box
`value` (all bounded by the native supply, about 3e12 base units against 2^53 ≈ 9e15), `gasLimit`
(consensus-capped at `maxTxGas`), `accountNonce` (a per-account counter), `decimals`, heights, counts
and sizes. A transaction **carries no token amount**: a token transaction's `amount` is zero and the
token quantity lives in its hex `data` payload, so no transaction field needed converting for it.

**Reading.** Parse these fields with `BigInt` (JavaScript) or `Long.parseLong` / `int()`, never with a
floating-point conversion. `Transaction.fromJson` still accepts every 64-bit field as either a string or a
bare integer, so a submitter that never moved keeps working; a value above 2^63 - 1, a negative, a
non-numeric string or a float is refused 400, never wrapped or read as zero (CODEC-11). The wallet CLI's `token-show`,
`token-balance` and `token-list` print the node's JSON verbatim, so the quantities appear in it as
quoted decimals.

### A-19 — Block ingest hold until the first sync round *(implemented)*

`POST /submit` — the route peers gossip blocks to — answers `{"status":"IS_SYNCING"}` (HTTP 400, like
the reorg window's refusal of the same name) while a node with configured peers has not finished its
first sync round at boot (one that reached a seed without filling its header window: a catch-up
longer than one header window takes several rounds); the producer does not mine either. It is not a push fault: it never counts
toward the `429` push shed. A node with no configured peer is never held. `GET /stats` carries the
state as `initialSyncComplete` (`bool`; `rhizome_initial_sync_complete` on `/metrics`). The state
machine, its bounds for unreachable peers and its residual are specified in
[networking](../networking/spec.md) P-11.

## Known limits (accepted, not defects)

Deployment-shaped gaps that no code change inside the node closes. Stated here so an operator can
decide rather than discover.

- **The per-IP limiter is per *address*, not per user.** The key is the IPv4 address or the IPv6
  `/64`; an attacker holding a `/48` has 65 536 distinct keys, and NAT co-tenants share one. The
  bound that actually holds against a distributed flood is the **aggregate** gate (A-4), which is
  why every expensive route is charged to one before it decodes anything (the one exception is the aggregate
  mempool budget, charged after the transaction decodes; its per-client share is charged before, A-4).
- **Behind a reverse proxy the client identity is off by default.** Every request carries the
  proxy's address unless `RHIZOME_TRUST_XFF=true` keys the identity on the right-most
  `X-Forwarded-For` hop, which is trusted only when the proxy overwrites that header (see
  [operations](../operations/spec.md) O-2). Without the flag all clients share one per-IP budget (a
  single client can exhaust it for everyone) and the address half of scan ownership collapses (A-11
  — send `X-Scan-Owner`). Terminate rate limiting at the proxy, or bind the node where it sees real
  client addresses.
- **Reads are not token-gated by default.** `RHIZOME_API_TOKEN` covers state-changing/operator POSTs
  only; `/stats`, `/wallet?address=…`, `/logs/stream` and the rest stay readable by anything that
  reaches the port. With `RHIZOME_PROTECT_READS=true` every route except the static shell requires
  the token. Chain data is public by design — an SSE stream carries only on-chain events — but a
  *private* explorer is not something this node offers. Put it behind your own authenticating proxy.

## Invariants (must never regress)

- Every route that can trigger PoW hashing, VM gas, or block decoding is metered **before** the work
  — and, for `/submit`, **before the body is decoded** (S6). `/add_transaction*` meter their client's
  share of the mempool budget before the body is queued for decode, and the aggregate after it decodes,
  because the pool-held check needs the decoded transaction (API-14).
- Read weights must match the blocks a handler actually decodes under the lock.
- The `Host` allowlist is the anti-rebinding control; the `X-Rhizome-Request` marker alone is not
  sufficient and must not be relied on as such.
- P2P protocol endpoints stay open under `RHIZOME_API_TOKEN`; only state-changing/operator routes
  are gated.
- Consensus work must be offloaded off the event loop where it can block; sync runs on its own
  thread in blocking I/O.
- A handler that acquires the consensus lock **more than once** per response must sit behind the
  reorg-window gate (A-14); two independent acquisitions must never straddle a reorg.
- `RHIZOME_PEER_TOKEN` is never logged; `/peers` withholds private seed URLs.
- Shutdown closes the HTTP listener before the stores.
- Bounded body sizes and bounded response sizes on every route. No request body is inflated: a
  content-coded body is answered 415 and never taken (A-7).
- A field that can exceed 2^53 is a decimal string on the wire (A-18); adding a 64-bit field to a
  response means deciding which side of that line it sits on.

## References

- `WHITEPAPER.md` §6.1 (transport), §7.3 (resource-exhaustion bounds), §7.4 (network security)
- `README.md` — the operator-facing configuration table
- [platform](../platform/spec.md) P-3 — why the ActiveJ pin is what it is
- Skill: `activej-http-patterns`
