# Operations Specification

> Source of truth for running Rhizome node(s) — and the faucet that funds a public test
> network — as a real deployment: network profile selection, reverse-proxy/TLS hardening,
> telemetry surfaces, disk/pruning, key custody and backup posture, token rotation, and the
> upgrade procedure across a consensus activation height.
> Extracted from `README.md`, `NodeConfig.java`, `scripts/local-testnet/deploy/`,
> `scripts/local-testnet/profiles/`, `scripts/local-testnet/faucet/`, and source analysis.
> **Status**: Draft — needs review

## Overview

Every other domain spec in this tree describes what a *single* node does. This one describes
what an *operator* does with one or more of them: which network profile to boot, how to put a
node safely behind a reverse proxy, what to watch, what to back up, how to rotate a shared
secret across a fleet without splitting it, and how to carry the fleet across a consensus
activation height without forking it by accident. `scripts/local-testnet/deploy/` is the
reference deployment shape this spec documents — a single mainnet-faithful `staging` network
(chainId 4, [consensus](../consensus/spec.md) C-10/C-11 unchanged from mainnet, its own pinned
genesis allocation and its own difficulty floor) rehearsed on one development box before any
real multi-VM campaign exists. Where the harness could only exercise a property in a
single-box degraded form, this spec says so plainly (Known limits) rather than claiming
coverage the campaign never had.

## Scope

**Owns**

| Area | Source |
|---|---|
| Network profile selection & `RHIZOME_NETWORK` | [NetworkParameters.java](../../lib-core/src/main/java/rhizome/core/blockchain/NetworkParameters.java), [NodeConfig.java](../../app-node/src/main/java/rhizome/node/NodeConfig.java) |
| Deployment artifacts (systemd units, env file, reverse proxy) | [scripts/local-testnet/deploy/](../../scripts/local-testnet/deploy/) |
| Genesis identity verification | [verify-genesis.sh](../../scripts/local-testnet/deploy/verify-genesis.sh) |
| Telemetry surfaces (`/stats`, `/metrics`) | [DashboardApi.java](../../app-node/src/main/java/rhizome/node/DashboardApi.java) |
| Sync health accounting | [SyncDriver.java](../../app-node/src/main/java/rhizome/node/SyncDriver.java) |
| Disk retention (`RHIZOME_PRUNE`) | [NodeConfig.java](../../app-node/src/main/java/rhizome/node/NodeConfig.java) |
| Testnet faucet (a separate process, not a node route) | [scripts/local-testnet/faucet/](../../scripts/local-testnet/faucet/) |
| Local multi-node test harness & its five newest batteries | [scripts/local-testnet/](../../scripts/local-testnet/) |
| Step-by-step incident procedures | [runbooks.md](runbooks.md) |

**Does not own**

- What each route/field *means* — the node-facing behaviour behind every setting here belongs
  to the domain that implements it: token gating and CSRF/rebinding →
  [node-api](../node-api/spec.md); the SSRF/private-peer filter, peer tokens, ban scoring →
  [networking](../networking/spec.md); the reorg/finality window and activation-height
  mechanism itself → [consensus](../consensus/spec.md); RocksDB column families and undo
  journals → [persistence](../persistence/spec.md). This spec is the operator-facing *how*, not
  a restatement of those domains' *what*.
- The exploit-scenario catalogue → [adversarial](../adversarial/spec.md); this spec cites
  specific scenarios where a deployment choice exists *because* of one, but does not duplicate
  the catalogue.

## Features

### O-1 — Network profile selection *(implemented)*

`RHIZOME_NETWORK` selects one of exactly four profiles through
`NetworkParameters.byName(String)` — `mainnet`, `testnet`, `devnet`, or `staging`. There is no
default: an absent or blank value is a hard startup failure, as is any other value (a typo must
never silently start an operator on mainnet). `mainnet` is also refused while its shipped genesis
allocation is provisional, unless an operator supplies `RHIZOME_SNAPSHOT`. `staging` (chainId 4)
is the mainnet-faithful public network this deployment shape targets: it derives from
`cleanMainnet().toBuilder()` and changes only its identity, its own pinned genesis allocation
(`lib-core/src/main/resources/genesis/rhizome-staging.json`, already compiled into the jar/native
image — no separate fetch or mount needed, and `RHIZOME_SNAPSHOT` should normally stay unset for
it) and its difficulty floor (`genesisDifficulty`/`minDifficulty` = 8, see O-9's sibling note in
Known limits). Every other consensus constant (PUFFERFISH2, 5 s block target, 120-block finality
window, the emission curve's activation height, decay schedule and burn share) is mainnet's,
unchanged, because this profile exists to rehearse mainnet's tuning, not to diverge from it.

### O-2 — Reverse-proxy TLS termination and `RHIZOME_TRUST_XFF` *(implemented)*

The documented posture: bind the node to loopback (`RHIZOME_BIND_ADDRESS=127.0.0.1`, the
default) and put [nginx-rhizome.conf.example](../../scripts/local-testnet/deploy/nginx-rhizome.conf.example)
in front for TLS termination — never bind the node's own port non-loopback with
`RHIZOME_TRUST_XFF=true`, which would let any client forge the header the node trusts to key
rate limits, push-strike tables and scan ownership (see [node-api](../node-api/spec.md)
Known limits and README's own words on the flag). The one rule the reference nginx config exists
to enforce: the node reads the **right-most** `X-Forwarded-For` hop (`NodeApi.resolveXffHop` takes
the text after the last comma), so the only hop that counts is the one the proxy wrote last. That is
why the node's own port must be reachable only from the proxy: anything the client sent sits to
the left and is ignored. The reference config overwrites the header with `$remote_addr`. nginx's
shorthand `$proxy_add_x_forwarded_for` also ends with the real client address, so it would be read
correctly, but it still forwards the client's own text to the node; overwriting keeps that text out
entirely. A proxy that adds its hop as a second header line (HAProxy's `option forwardfor`) is not
read at all when the client sent a line of its own: the HTTP library does not keep the order of the
two, so the node keys such a request on the proxy's address (API-24). Never configure the node to read the *left-most* hop: that is the one value a client can
forge, defeating `RHIZOME_TRUST_XFF` while looking safe. `RHIZOME_ALLOWED_HOSTS` must additionally
list the proxy's advertised hostname, or the DNS-rebinding `Host` allowlist
([node-api](../node-api/spec.md) A-3) refuses traffic the proxy itself forwards legitimately.

Behind that proxy `RHIZOME_TRUST_XFF=true` is **required**, not a tuning option. A loopback-bound
node whose `RHIZOME_ADVERTISE` or `RHIZOME_ALLOWED_HOSTS` names a non-loopback host is presumed to
sit behind a proxy, and `RhizomeNode.assemble` refuses to start it for two independent exposures:

- **Shared identity** — without `RHIZOME_TRUST_XFF` every client arrives from `127.0.0.1`, so one
  client drains the single rate-limit bucket and trips the push-strike table for everyone, and the
  SSE stream table is shared by the whole Internet. An API token does not fix this, so the flag is
  required **whatever the token**.
- **Open operator routes** — without `RHIZOME_API_TOKEN`, `/add_peer`, `/scan/register` and
  `/call_readonly` are open to the world through the proxy. `RHIZOME_TRUST_XFF` does not fix this,
  so a token-less proxied node additionally needs the explicit `RHIZOME_ALLOW_OPEN_API=true`, which
  accepts open operator routes and never waives the first exposure.

The refusal names whichever exposure applies (both, when both do). It is a textual check on those
two settings, not a probe of the network: a node that names no public host — the `Host` allowlist
switched `off`, nothing advertised — is not recognised as proxied (adversarial scenarios API-16
and API-19).

### O-3 — Deployment artifacts *(implemented, staging-shaped; checked offline, not run on a live host)*

[node.env.example](../../scripts/local-testnet/deploy/node.env.example) is the field-by-field
mirror of `NodeConfig`'s own defaults and validation — "if they and this file ever disagree,
they win" is stated in the file's own header. Copy it to `/etc/rhizome/node.env` (mode `0600`,
owned `root:root`, since it can hold bearer tokens and systemd reads `EnvironmentFile` as root), fill in the values marked REQUIRED for a
publicly reachable node, and drive it with
[rhizome-node.service](../../scripts/local-testnet/deploy/rhizome-node.service) (systemd
`EnvironmentFile=`, no leading `-` — a missing env file is a misconfiguration that must refuse
to start, not a silent mainnet boot). The systemd unit passes `systemd-analyze verify` (systemd 252),
and the nginx template passes `nginx -t` on nginx 1.28 with stub certificates. Neither has been
enabled, started or reloaded on a host with real certificates. Run the pre-deploy checks in
[runbooks](runbooks.md) RB-08 on the target machine before trusting either in production (see each
file's own header comment for exactly what was and was not checked).

[verify-genesis.sh](../../scripts/local-testnet/deploy/verify-genesis.sh) checks that a
deployed node's `/info` (`chainId`, `network`) and block-1 hash (`/block?blockId=1`) match
caller-supplied expected values — never hard-coded in the script, so it verifies any of the
repo's pinned networks, not only `staging` — before an operator trusts it or adds it as a peer.
It is a configuration check, not an integrity proof: the expected values and the answer both come
from the operator's own inputs and the node under test, so it shows the node announces what the
operator wrote down, not that the chain is genuine. The `--token` is sent only over `https://` or
to a loopback address, and the node's output is stripped of control characters before printing.

**Unit flags checked against the script.**
[rhizome-faucet.service](../../scripts/local-testnet/deploy/rhizome-faucet.service) passes
`--node-url`, `--key-file`, `--state-file`, `--port`, `--wallet-bin` and `--network`, all of which
are `faucet.py`'s real flags ([faucet/README.md](../../scripts/local-testnet/faucet/README.md)).
Its install paths are assumptions, and it has been checked with `systemd-analyze verify` only, not
run on a host. Before first start it needs the one-time chain-id pin described in that README.

### O-4 — Telemetry: `/stats` and `/metrics` *(implemented)*

`GET /stats` is the JSON operator surface: `height`, `tipHash`, `difficulty`, `peers`,
`mempool`, `avgBlockIntervalMs`, `reorgInProgress` (bool), `initialSyncComplete` (bool — false
while a node with configured peers still holds block ingest and mining until its first sync round,
[networking](../networking/spec.md) P-11), `degraded` (string|null — see
README's "Node health signals" section, restated verbatim in
[runbooks.md](runbooks.md) RB-02 rather than re-defined), `syncRoundsWithoutProgress`,
`syncPeersBanned`, `syncProgress` (object|null — while a sync round from one peer covers at least
1000 heights: `phase` (`headers` while the peer's headers are verified, `bodies` while its blocks
are applied), `done`, `total` and `targetHeight`; the same position is logged at INFO at most every
10 s. During `headers` the height stays frozen for minutes with one core busy: a node catching up,
not a wedged one), `prunedBelow`, plus the emission fragment
([node-api](../node-api/spec.md) A-16). `GET /metrics` is a pure OpenMetrics/Prometheus text
rendering of the **same** per-tip cache `/stats` reads (`DashboardApi.metrics`) — a scraper's
poll costs the read budget nothing beyond what `/stats` already costs, no new instrumentation,
no new lock. Same cost/guard classification as `/stats`
(`STATS_WINDOW` cost, `READ_BUDGET` gate, [node-api](../node-api/spec.md) A-14's reorg-window
503). Exported gauges: `rhizome_height`, `rhizome_difficulty`, `rhizome_total_work` (own
blocks, uncles not counted; a `double` — the exact `BigInteger` detail stays JSON-only on `/stats`), `rhizome_peers`,
`rhizome_mempool_size`, `rhizome_avg_block_interval_ms`, `rhizome_last_block_timestamp_seconds`,
`rhizome_reorg_in_progress` (0/1), `rhizome_degraded` (0/1 — the *string* is `/stats`-only;
`/metrics` collapses it to a boolean gauge, since OpenMetrics gauges carry no string payload),
`rhizome_sync_rounds_without_progress`, `rhizome_sync_peers_banned`, `rhizome_sync_eclipsed`
(0/1), `rhizome_pruned_below`, `rhizome_supply_base_units` (**omitted**, not `0`, on a chain
that has not committed a supply — the null-vs-value convention `/stats` already follows for
`degraded`/`stateRoot`), `rhizome_max_reorg_depth`.

A healthy node's `/metrics` scrape, in `monitor.sh`'s own convention (see
[monitor.sh](../../scripts/local-testnet/monitor.sh)): `rhizome_reorg_in_progress == 0`,
`rhizome_degraded == 0`, `rhizome_sync_eclipsed == 0`, `rhizome_sync_rounds_without_progress`
low and not climbing, `rhizome_height` advancing between scrapes at roughly the network's block
target, and — for the operator's own disk, which no gauge here reports — `df` on the
`RHIZOME_DATA` volume comfortably clear of capacity (see O-5; nothing under `/metrics` or
`/stats` reports free disk, so that check stays external to the node).

### O-5 — Disk retention and pruning *(implemented)*

`RHIZOME_PRUNE` (absent or `0` = archive, keep every body forever — the default, and by far the
largest driver of unbounded disk growth) sets how many recent block bodies a node retains.
`NodeConfig.parseKeepBlocks` enforces a documented safe floor rather than letting an operator
guess a value the engine cannot actually run on:

```
floor = max(maxReorgDepth, uncleMaxDepth, difficultyLookback, medianTimeWindow) + PRUNE_MARGIN(128)
```

(`NodeConfig.PRUNE_MARGIN`, package-private specifically so `TestnetProfileMirrorTest` and
`scripts/local-testnet/tools/ProfileDump.java` recompute the identical floor rather than each
hand-copying the constant). On mainnet/staging (`maxReorgDepth = 120`) that floor is **248**
blocks — the exact figure `profiles/staging.env`'s `PRUNE_FLOOR` mirrors. A `RHIZOME_PRUNE`
value below the floor for the running profile is a **startup refusal**
(`IllegalArgumentException` naming the floor), not a silently-corrupting prune of a body the
engine still needs mid-reorg. Reads below the resulting watermark answer `410 GONE` rather than
a generic error ([node-api](../node-api/spec.md) A-6), and `prunedBelow` is advertised on
`/info`.

### O-6 — Backup and key custody *(operational doctrine)*

**Chain data is disposable.** `RHIZOME_DATA` (RocksDB) is reconstructible from any honest peer
— full replay from genesis, or `RHIZOME_SYNC=snap` against a peer serving a recent state
snapshot — so it is not something this deployment shape backs up. The one operational cost of
losing it is resync time, not data loss.

**Key material is not.** The only artifacts that cannot be regenerated if lost are: any signing
key (a miner's `RHIZOME_MINER` key, the faucet's `--key-file`, any operator/wallet key), and any
shared bearer secret (`RHIZOME_API_TOKEN`, `RHIZOME_PEER_TOKEN`) that gates a running
deployment. None of these belong in `RHIZOME_DATA`, none belong in a snapshot, and — per O-8 —
the faucet's key must never be committed to this git repository. Back these up the way any
private-key material is backed up (offline, encrypted, access-logged); this spec does not
prescribe a specific mechanism, only the boundary: back up keys and tokens, never bother backing
up the chain data itself.

### O-7 — Faucet as a separate, unprivileged process *(implemented)*

[faucet.py](../../scripts/local-testnet/faucet/faucet.py) is deliberately **not** a node route
and **not** a dashboard page (its own docstring: a node route would ship a signing-key surface
into every mainnet binary forever; a dashboard page would ship the key to every browser that
loads it — the dashboard's whole design property is that neither the node nor any page it
serves ever sees a private key). It holds exactly one key, talks to a node the same way any
wallet does (shelling out to `app-wallet`'s `send`), and persists its own rate-limit state to a
JSON file so a restart cannot reset a cooldown or refill the daily budget. Its abuse controls —
per-address cooldown, per-IP daily cap, a hashcash-style proof-of-work challenge on `/drip` — are
stated in its own README as friction, not an identity system; the actual backstop is the global
daily budget (`--daily-budget-rhz`), which bounds the faucet's total loss regardless of how
requests were distributed, combined with the fact that this is test-network money with no value
outside the network it was minted on. `GET /status` reports `dailyBudgetBaseUnits`,
`dailyBudgetSpentBaseUnits`, `dailyBudgetRemainingBaseUnits`, `nodeReachable`, `faucetAddress`
and the current rate-limit constants — no secrets (no key path, wallet binary path, or
passphrase file path). Since it is a fully separate OS process from the node, stopping it never
touches node health — see [runbooks.md](runbooks.md) RB-06.

### O-8 — Upgrade procedure across a consensus activation height *(operational doctrine)*

A Rhizome upgrade that moves or introduces a consensus activation height (`powUpgradeHeight`,
`consensusV2Height`, `boxActivationHeight`, `tokenActivationHeight`,
`emissionCurveHeight`/the decay schedule's `decayStartHeight`, or a new one on the same
mechanism — see [consensus](../consensus/spec.md) C-10, WHITEPAPER §5 "coordinated activation
height") is **a binary swap, not a data migration**: these constants are compiled into
`NetworkParameters` per network profile, not read from an environment variable or a config file,
so upgrading means installing a new build of the node binary — `RHIZOME_DATA` is untouched and
needs no conversion.

The one thing that must happen **before** the chain reaches the activation height, on **every**
node whose vote or blocks the fleet must trust: agreement that they are all running a binary
whose `NetworkParameters` states the *same* height for the *same* rule. A fleet split between an
old binary (rule inactive at that height) and a new one (rule active) does not fail loudly —
each side keeps validating internally-consistent blocks under its own rule and the two branches
diverge exactly at the boundary height, the shape
[E2E-91](../adversarial/spec.md) exercises directly
(`E2EActivationSkewTest#nodesWithSkewedConsensusV2HeightsDivergeExactlyAtTheEarlierBoundaryAndTheStricterNodeNeverAdoptsTheRefusedBlock`).
The procedure is therefore: stage the new binary on every node ahead of the target height,
confirm that the whole seed set is on the new build — remotely by `/info` `rulesetVersion`,
which changes with any consensus constant, and on each host by the boot log line
`Rhizome node started: build=<version>+<commit>` or the release's `SHA256SUMS`
([runbooks.md](runbooks.md) RB-07) — *then* let
the chain progress past the activation height — never the reverse order.

### O-9 — Single-machine test harness scope *(implemented, single-box)*

`scripts/local-testnet/` is a real multi-node harness (up to 30 full RocksDB nodes, real HTTP,
real PoW at test-scaled difficulty) but it has run only on one shared development box, never
across real, separately-networked VMs. Five batteries were added specifically to close gaps a
single-box run cannot otherwise exercise, and each states its own remaining single-box gap in
its own header comment rather than claiming multi-VM coverage it does not have:

- **`suite-tls.sh`** — builds its own TLS-terminating relay (a Python byte relay,
  `tools/tls_proxy.py`, since none of nginx/caddy/socat/stunnel is installed on the authoring
  box) and its own `RHIZOME_TRUST_XFF`/peer-token nodes to exercise paths the main campaign
  skips entirely (it runs plaintext `http://`, no token — TLS and `RHIZOME_PEER_TOKEN` are
  explicitly out of that campaign's scope). Its own noted limit: certificates are disposable and
  generated on the fly (never committed, never rotated, no real public CA), and "another
  machine" for its XFF-03 case is simulated only by a second network interface on the *same*
  host — proving unreachability from a genuinely separate host needs a second physical/VM node.
- **`suite-dos.sh`** — floods a live node's `/submit` with PoW-free blocks from the *same*
  machine that also observes the result, so the measured throughput is a floor, not a ceiling: a
  real distributed attacker also evades the per-IP limiter and the per-client push-strike table
  that, here, end up throttling the test's own flood after a few dozen rejections.
- **`suite-clock.sh`** — the first battery to skew a real process's OS clock (via `LD_PRELOAD`
  `libfaketime`, never the shared machine's real clock) rather than a JVM-internal clock seam or
  a forged-but-honestly-clocked block; falls back to a documented `SKIP` verdict (never a false
  `PASS`) when neither a system `faketime` nor an offline-extractable one is available.
- **`suite-deep-reorg.sh`** — the only battery that has ever actually driven two camps past
  `maxReorgDepth` (120 blocks) from a common fork point, proving `REORG_TOO_DEEP` heals cleanly
  with **no** ban score post-fix. Its partition is PEX-seeding restriction only (`start.sh -p
  <lo>-<hi>`) — no real firewall — and it accelerates block cadence to make the depth reachable
  in minutes; a real multi-VM campaign would add a genuine network cut, asymmetric
  latency/bandwidth between camps, and the network's real 5 s cadence (~10–11 minutes per camp
  at nominal cadence, uncontended).
- **`suite-soak.sh`** — reduces the existing `monitor.sh` + `sim-tx.sh` + `sim-contract.sh` CSVs
  into first-class PASS/FAIL/METRIC verdicts over a **bounded, short** run (minutes, sized for a
  shared machine); it explicitly cannot surface a slow leak (heap, file descriptors, super-linear
  RocksDB growth) that only shows up after hours or days of continuous operation, and shares
  every other single-box caveat (`suite-net.sh`/`suite-pow.sh`/`suite-bootstrap.sh`'s: loopback
  latency is optimistic, no real cross-machine disk/CPU contention).

`scripts/local-testnet/profiles/*.env` (`devnet.env`, `staging.env`) are checked-in mirrors of
the live `NetworkParameters` constants for each profile, regenerated by
`scripts/local-testnet/tools/ProfileDump.java` and consumed by `TestnetProfileMirrorTest` so the
mirror cannot silently drift from the source of truth it mirrors.

## Invariants (must never regress)

- A node with `RHIZOME_TRUST_XFF=true` must never bind a non-loopback address directly reachable
  by anything other than its own trusted reverse proxy — the flag trusts the *right-most* hop of
  the `X-Forwarded-For` header, which the proxy appends, and a directly-reachable port lets any
  client forge that hop.
- The faucet's signing key must never appear in this git repository, in a build artifact, or in
  a log line — `faucet.py` checks its key file's permission bits at startup and warns (never
  refuses) on an over-permissive mode, but the boundary itself — key outside the working tree,
  outside version control — is an operator responsibility this spec states as absolute.
- `RHIZOME_PRUNE` is refused at startup below its computed safe floor; nothing in this
  deployment shape may bypass that check to save disk.
- A shared bearer token (`RHIZOME_API_TOKEN`/`RHIZOME_PEER_TOKEN`) rotation must never be
  verified as "done" from a single node's perspective — convergence only holds once **every**
  node in the trust set presents the same value, and the node config supports no dual-accept
  grace window ([runbooks.md](runbooks.md) RB-05).
- Startup refuses an `RHIZOME_API_TOKEN` or `RHIZOME_PEER_TOKEN` shorter than 16 characters, and a
  boolean switch that is not `true` or `false` (case-insensitive): a deployment that still writes
  `1` or `yes` refuses to boot, and the error names the variable.
- A consensus activation height is a compiled-in constant; upgrading across one requires the
  **whole seed set** to be running a binary that agrees on that height before the chain reaches
  it, never after.
- Chain data (`RHIZOME_DATA`) is always reconstructible from a peer and is never the thing this
  spec asks an operator to back up; key material and shared tokens are the only artifacts that
  are not reconstructible and are the only things this spec asks to be backed up.
- A single-box test-harness result is never represented as multi-VM/multi-host coverage; each
  battery in `scripts/local-testnet/` states its own remaining single-box gap rather than
  omitting it.

## Known limits (accepted, not defects)

- **No non-destructive `REORG_TOO_DEEP` recovery exists.** A node stranded past the reorg
  finality window on a confirmed minority branch has exactly one recovery path today: wipe
  `RHIZOME_DATA` and resync (full replay or `RHIZOME_SYNC=snap`) from a peer serving the
  canonical branch — see [runbooks.md](runbooks.md) RB-01. A non-destructive rewind-to-height
  feature would touch the consensus lock and reorg machinery days before a real launch; it is
  deliberately out of scope here rather than rushed in.
- **`staging()`'s `genesisDifficulty = 8` is a development-box placeholder, not a measurement of
  real campaign hardware.** It is derived from a `Pufferfish2Benchmark` run on the single shared
  development box this session used (measured single-thread ≈ 54.6 H/s, 16-thread aggregate ≈
  392.4 H/s at ~45% parallel efficiency — memory-hard PoW scales sub-linearly with cores), then
  margined against a generously estimated campaign aggregate hashrate. `genesisDifficulty` is
  part of the genesis block's hash preimage — it cannot change after this profile's genesis is
  published without forcing every operator to wipe their data directory. **Before any real
  public `staging` launch, `Pufferfish2Benchmark` must be re-run on the actual campaign VMs and
  this floor re-derived**, not inherited from a development box's numbers (see
  `NetworkParameters.staging()`'s own Javadoc for the full derivation).
- **This session's entire harness ran on one shared development box, never real, separately
  networked VMs.** Every "multi-node" property this spec or its runbooks describe as tested —
  TLS termination, `RHIZOME_TRUST_XFF` behind a proxy, a genuine network partition, disk/CPU
  contention between independently-loaded machines — was validated in a *single-box degraded
  form* (a Python byte-relay instead of a real TLS terminator; a PEX-seeding restriction instead
  of a firewall cut; every peer sharing one page cache, one disk, one clock). See each battery's
  own header comment (O-9) for exactly what it could and could not prove on this hardware, and
  treat this spec's "implemented" tags as "implemented and exercised in single-box degraded
  form," not "validated at multi-VM scale."
- **Four residual risks are accepted by design, not pending fixes — an operator should expect
  them rather than file them as bugs.** All four are catalogued and reasoned about in
  [adversarial](../adversarial/spec.md):
  - **`REORG-01`** — a sustained majority-hashrate attacker can rewrite recent history. Irreducible
    in any proof-of-work chain; bounded in depth by `maxReorgDepth` (120 blocks, ≈10 min at the 5 s
    target) the same way it is on mainnet. A low-hashrate testnet makes this *cheaper* to
    demonstrate than mainnet ever will be — expect it to be shown off against `staging`, and do not
    read that as a staging-specific defect.
  - **`POOL-08`** — the account-nonce state domain grows without bound if one principal is cycled
    through endless fresh accounts; each account ever transacted leaves one permanent leaf. Bounded
    only economically, by `minFee` and block space, never structurally.
  - **`PERS-06`** — there is no single atomic commit across the node's separate on-disk stores; a
    power cut between two stores' own commits is reconciled at boot (the store left ahead of chain
    height is rewound), not prevented outright. Ordinary process shutdown is unaffected — this is a
    power-loss/crash concern specifically.
  - **`E2E-60`** — a crafted resource response sized well under the node's declared cap can still
    exhaust a *small* deployment's heap during the genesis-snapshot fallback path, because the
    fallback buffers rather than streams. Root-caused to two independent causes (buffering
    overhead, and `org.json`'s DOM-parse memory multiplier), partially mitigated, not eliminated —
    do not run a node's heap sized down near the fallback path's practical ceiling on an untrusted
    network.

  None of the four block a `staging` launch; all four are why this document says "accepted," not
  "closed."

## References

- `README.md` — the authoritative `RHIZOME_*` configuration table and "Node health signals"
- `WHITEPAPER.md` §5 (coordinated activation height mechanism), §6 (networking)
- [consensus](../consensus/spec.md) C-7 (finality window), C-10/C-11 (activation heights, genesis
  pin)
- [node-api](../node-api/spec.md) A-2/A-3 (token gating, CSRF/rebinding), A-14 (reorg-window
  gate), Known limits (`X-Forwarded-For`)
- [networking](../networking/spec.md) P-8 (`RHIZOME_PEER_TOKEN` scoping), P-9 (SSRF/private-peer
  filter)
- [adversarial](../adversarial/spec.md) — `E2E-91` (activation-height skew), `POW-08`, `TIME-06`,
  `GENESIS-04`
- `scripts/local-testnet/TEST-PLAN.md` — the local campaign's own stated scope and out-of-scope
  list
