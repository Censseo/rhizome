# Operations Runbooks

> Companion to [operations](spec.md): step-by-step procedures for the incidents an operator of a
> Rhizome deployment actually hits. Each runbook follows the same shape — **Symptom → Confirm →
> Act → Verify → Escalate** — so it stays scannable under pressure. Field names below (`/stats`,
> `/metrics`) are exact and cross-checked against
> [DashboardApi.java](../../app-node/src/main/java/rhizome/node/DashboardApi.java) and
> [SyncDriver.java](../../app-node/src/main/java/rhizome/node/SyncDriver.java); do not rename them
> when acting on this document.

## RB-01 — Node stuck past the reorg horizon (`REORG_TOO_DEEP`) / stranded on a minority branch

**Symptom**

- Height is stalled; `/stats`' `syncRoundsWithoutProgress` (or `/metrics`'
  `rhizome_sync_rounds_without_progress`) is climbing, past
  `SyncDriver.PROGRESS_WARN_ROUNDS` (6 consecutive rounds) worth of WARN log lines.
  Field nuance (2026-09-28 campaign-11 partition): a node that keeps **mining** through the
  split shows this counter staying `0` — its own blocks count as height progress. The reliable
  symptom is the horizon line below plus a persistently divergent tip, not this counter.
- The node's logs contain the warning `"is past the reorg horizon (finality); nothing to adopt"`,
  which names the peer and this runbook — the exact message `SyncDriver` logs for a peer whose chain
  the engine judged `REORG_TOO_DEEP` ([consensus](spec.md) C-7's finality window, `maxReorgDepth`).
  It is a warning once an hour per peer, and the repeats in between are at debug level: a journal
  that stays quiet for the next hour does not mean the split has healed. It is printed
  for a peer that claims at least as much work as this node has, and the claim is not proved: one
  unknown peer in this line proves nothing. Go through **Confirm** before any action.
- Crucially: **`syncPeersBanned` (`/stats`) / `rhizome_sync_peers_banned` (`/metrics`) stays
  `0`.** This is deliberate, not a bug to chase — `REORG_TOO_DEEP` carries **no** ban score by
  design (`SyncDriver.PENALTY_INVALID`'s own comment: a branch past the reorg horizon is not
  misbehaviour, the peer cannot help how deep its fork is; scoring it locked two forked mining
  camps into a mutual renewed-hourly ban in a past campaign replay). If you see ban counts
  climbing alongside this symptom, you are looking at a **different** condition — re-check
  against RB-02/RB-03 before following this runbook further.
- **This entire symptom set was reproduced for real**, not just reasoned about from source, by
  `scripts/local-testnet/suite-deep-reorg.sh` against `staging` (`scripts/local-testnet/TEST-PLAN.md`
  campaign 9): two camps mined past `maxReorgDepth` (128 blocks each past a fork at height 21), a
  cross-camp heal attempt correctly failed to reconverge, ban counts stayed at `0` on both sides,
  `degraded` stayed `null` throughout, and both camps kept mining uninterrupted. The destructive
  recovery below (wipe + resync) was also exercised there — a freshly wiped node came back up and
  caught up via ordinary full sync (no snapshot provider was configured in that mini-campaign, so
  `RHIZOME_SYNC=snap` fell back silently, per `SnapshotBootstrap`'s own documented behaviour).
  Reproduced again on real multi-machine infrastructure by campaign 11 (2026-09-28): a 30-minute
  transport cut between the three OVH seed VMs and two devbox benches drove ~200+ blocks of fork
  depth past the horizon with `syncPeersBanned=0` and `degraded=null` on the isolated side, and
  the recovery below was executed end-to-end on the two confirmed-minority benches (CONFIRM by
  cumulative work across independent peers → wipe → full resync, converged in ~90 s).

**Confirm**

1. This is a **network** split, not a fault local to this one node. Query `/stats` (or `/info`)
   on **at least two other, independently operated peers** and compare `height`, `tipHash`, and
   the chain's cumulative work (`/total_work`) against this node's own. A genuine
   `REORG_TOO_DEEP` situation shows two (or more) camps that each internally agree with their own
   peers but disagree with the other camp by more than `maxReorgDepth` (120 blocks on
   mainnet/staging) since their last common ancestor.
2. Confirm this node's own chain integrity is intact: `/stats`' `degraded` must be `null`. If
   `degraded` is non-null, this is RB-02, not RB-01 — a `REORG_TOO_DEEP` peer response is a
   perfectly healthy outcome for a node whose own state is sound.
3. Determine which side of the split this node is on by **cumulative work**
   ([consensus](../consensus/spec.md) C-7: `/total_work` counts the chain's own blocks and no
   uncles, and it is the number the nodes choose by) — not by height alone, and not by asking the node itself, which cannot see the other
   branch's true weight past its own reorg window. Corroborate with multiple independent peers,
   not just one.

**Act**

- **Do not "fix" a healthy node that is honestly on the minority side of a fork race.** A
  structurally valid but lighter branch is a lost fork race, not a protocol violation — the node
  stays connected to its peers and keeps mining on its own view exactly as designed. Forcing a
  change here on the basis of a single alarming metric, without confirming the split first, risks
  discarding a node that is actually the *majority* side while chasing a peer's honest divergence.
- If the split is **transient** and within the finality window (most partitions in this repo's
  own local-campaign history healed on their own — see `scripts/local-testnet/TEST-PLAN.md` S7),
  wait: sync rounds retry every `syncPeriodMs`, and a reconnection under 120 blocks of divergence
  heals with a normal `REORGED` result, no operator action needed.
- If the split is **confirmed genuinely past the finality window** (step 3 above corroborated
  across multiple independent peers) and this node's branch is the confirmed loser by cumulative
  work, the only recovery today is destructive, and deliberately so — see
  [spec.md](spec.md) Known limits: wipe `RHIZOME_DATA` and
  resync from a peer on the canonical branch (`RHIZOME_SYNC=snap` for a fast bootstrap, or full
  replay). There is no non-destructive rewind-to-height recovery; do not attempt to hand-edit
  `RHIZOME_DATA`.

**Verify**

- After resync: `/info` reports the expected `chainId`/`network`; height converges with the
  confirmed-canonical peers within one sync round; `syncRoundsWithoutProgress` resets to `0`;
  `degraded` stays `null` throughout.

**Escalate**

- If **multiple** nodes across the fleet independently report `REORG_TOO_DEEP` against each
  other — a real, sustained split between two clusters of peers, not one node's isolated
  divergence — escalate to whoever owns fleet-wide network health. This is a partition or
  connectivity event, not a per-node fault: resyncing minority nodes one at a time treats the
  symptom, and if the underlying partition (firewall, routing, a `RHIZOME_PEERS`
  misconfiguration splitting the seed set into two disjoint groups) is not fixed, freshly-resynced
  nodes can re-diverge.

## RB-02 — `degraded` is non-null

**Symptom**: `/stats`' `degraded` field (or `/metrics`' `rhizome_degraded == 1`) is a non-null
string.

**Confirm**

- Read the string itself, and treat README.md's ["Node health signals"](../../README.md)
  section as the authoritative definition of what `degraded` means — do not invent a different
  reading of it here. In short: it means a reorg **restore** failed, a peripheral store failed
  to revert during a pop, or a store refused a write. This is a **hard barrier**, not a hint — the
  node refuses every new-tip block (including a direct extension of its own chain) and pauses
  production, so it stops progressing entirely until addressed.
- If the string names a store that failed ("a store refused a write (…)", or a commit, a dry run or
  a rollback that failed with "box store … failed", "state node batch write failed" and the like),
  check the disk first (`df` on the `RHIZOME_DATA` volume, then the kernel log for I/O errors): a
  restart on a disk that is still full brings the same mark back at the next block. Free space or
  enlarge the volume (RB-04), then restart: the boot recovery finds the state exact.
- Distinguish this from `reorgInProgress == true` (RB-01-adjacent): a reorg window simply being
  *open* is normal and self-clears; `degraded` non-null means a reorg **failed partway through**.

**Act**

- Restart the node process. Sync rounds are skipped while `degraded` is non-null (the node would
  only fetch blocks it refuses, and the peers would pay for it), so no later restore can lift a
  restore-failure mark; and a torn pop only heals through boot recovery, which rewinds the
  peripheral state that was left inconsistent. A restart is the only remedy this deployment shape
  has today.

**Verify**

- After restart: `/stats`' `degraded` is `null`; height advances again; if `RHIZOME_MINER` is
  configured, block production resumes.

**Escalate**

- **Recurrence itself is the signal worth escalating, not the individual event.** A restart heals
  one occurrence; a node that goes `degraded` repeatedly is telling you the restart is masking an
  underlying problem the restart does not fix — a flaky disk under RocksDB, resource exhaustion
  mid-pop, or a genuine reorg-reversal defect. Treat a second occurrence within a short window as
  paging-worthy rather than another routine restart.

## RB-03 — Eclipsed / low peer count

**Symptom**: `/stats`' `syncEclipsed` (or `/metrics`' `rhizome_sync_eclipsed == 1`) is true, peer
count is near zero, and logs carry `SyncDriver`'s `"sync eclipsed: no usable sync source this
round"` WARN.

**Confirm**

1. **Is the SSRF/private-peer filter refusing peers this deployment legitimately intends to use?**
   Added peers must resolve to routable IPs by default
   ([networking](../networking/spec.md) P-9); a private/local-network deployment (RFC1918
   addresses among peers) needs `RHIZOME_ALLOW_PRIVATE_PEERS=true` or every such peer is silently
   refused at admission. Check whether the peers this node is missing are private-range
   addresses.
2. **Is a reverse proxy or firewall blocking inbound peer traffic?** Note that P2P protocol
   routes (`/sync`, `/headers`, `/peers`, `/block_count`, `/total_work`, …) intentionally bypass
   the browser-facing CSRF/`Host`-allowlist guards
   ([node-api](../node-api/spec.md) A-3's `isPeerProtocolRequest` fails open for these), so a
   misconfigured `RHIZOME_ALLOWED_HOSTS` is an unlikely cause of a peering failure specifically —
   look instead at the proxy's own upstream rules, or a firewall/security-group not admitting
   inbound connections on `RHIZOME_PORT` from other nodes at all.
3. **Has this node's outbound address been banned by its peers?** Check whether the registry
   emptied through evictions rather than staying full of banned entries — `SyncDriver`'s own
   comment on `peersSkippedBanned` notes evictions are the common shape, so an empty peer list is
   consistent with "every known peer's ban already expired the entry," not necessarily a live
   attack.

**Act**

- If private peers are legitimately needed (a local/private deployment): set
  `RHIZOME_ALLOW_PRIVATE_PEERS=true` and restart. **Local/private deployments only** — leave this
  unset on any node reachable from the public internet (`node.env.example`'s own guidance).
- If behind a reverse proxy: confirm `nginx-rhizome.conf.example`'s `X-Forwarded-For` handling
  ([spec.md](spec.md) O-2)
  is actually in place, and that `RHIZOME_ALLOWED_HOSTS` includes the proxy's advertised hostname.
- Seed the node with known-good peers: `RHIZOME_PEERS` (requires a restart) or `POST /add_peer`
  if the node is reachable and the request carries the bearer token when
  `RHIZOME_API_TOKEN` is set ([node-api](../node-api/spec.md) A-2). **Configured seed peers do
  NOT bypass the private-IP filter** — a seed at an RFC1918 address is registered as a trusted
  anchor either way, but every actual connection to it still goes through
  `RHIZOME_ALLOW_PRIVATE_PEERS` like any other peer, so on a private-LAN deployment the flag must
  be set on every node, seeds included (confirmed against a real 3-VM deployment — see
  `scripts/local-testnet/TEST-PLAN.md` campaign 10).

**Verify**

- `/stats`' peer count rises above zero; `syncEclipsed` returns to false; height resumes
  advancing (either by push or by the next periodic sync round).

**Escalate**

- If the eclipse persists after confirming the SSRF/`Host` settings are correct and seed peers
  are independently reachable (e.g. `curl` a peer's `/block_count` from the same host), escalate
  — this points at a network-level block (firewall, DNS, routing) outside anything `NodeConfig`
  or the reverse-proxy template controls.

## RB-04 — Disk filling up / enabling pruning

**Symptom**: disk usage on the `RHIZOME_DATA` volume approaching capacity.

**Confirm**

- `df` the filesystem `RHIZOME_DATA` lives on.
- Check whether the node is running in **archive mode** — `RHIZOME_PRUNE` unset or `0` keeps
  every block body forever, and is the default; this is by far the largest driver of open-ended
  growth for a long-lived node.

**Act**

- Set `RHIZOME_PRUNE` to a positive number of blocks and restart. The value is **not** a free
  choice: `NodeConfig.parseKeepBlocks` enforces a safe floor derived from the network's own
  consensus windows —

  ```
  floor = max(maxReorgDepth, uncleMaxDepth, difficultyLookback, medianTimeWindow) + PRUNE_MARGIN(128)
  ```

  — which on mainnet/staging (`maxReorgDepth = 120`) is **248** blocks (the exact figure
  `scripts/local-testnet/profiles/staging.env`'s `PRUNE_FLOOR` mirrors). **The node refuses to
  start** with a `RHIZOME_PRUNE` value below that floor for its profile, naming the floor in the
  startup exception, rather than silently pruning a body the engine still needs mid-reorg — do
  not iterate downward by trial and error; read the refusal message, it already names the exact
  number to use as a minimum.

**Verify**

- Node boots successfully; `/info`'s `prunedBelow` reflects the configured retention; explorer
  reads below the watermark answer `410 GONE` with the watermark
  ([node-api](../node-api/spec.md) A-6) instead of erroring generically or serving stale data.

**Escalate**

- Pruning bodies is a **partial** mitigation, not a hard bound on total disk use — state stores,
  indexes and periodic snapshots (`RHIZOME_SNAPSHOT_EVERY`) still grow. If disk pressure continues
  after pruning is correctly configured, escalate rather than lowering `RHIZOME_PRUNE` further
  (it is already floored) or disabling snapshot materialisation blindly (other nodes may depend
  on this node's snapshots for `RHIZOME_SYNC=snap` bootstrapping).

## RB-05 — Rotating `RHIZOME_API_TOKEN` / `RHIZOME_PEER_TOKEN`

The two variables are, in a fleet running with `RHIZOME_PROTECT_READS`, **the same shared
secret**: `RHIZOME_PEER_TOKEN` is what a node presents on outbound requests, and `RHIZOME_API_TOKEN`
is what a peer's inbound gate compares an incoming bearer against — so every node's
`RHIZOME_PEER_TOKEN` is set to that same value ([node-api](../node-api/spec.md) A-2,
[networking](../networking/spec.md) P-8). The node's token check
(`NodeApi.bearerMatches`) compares against exactly **one** configured value — there is **no
dual-accept grace window** for "old token OR new token" during a rotation. Rotation must
therefore be treated as an explicit, ordered procedure, not a per-node rolling restart done
casually.

**What does and does not break mid-rotation.** Only the `Guard.OPERATOR` routes — `/add_peer`,
`/scan/register`, `/scan/deregister`, `/call_readonly` — are gated by the bearer token in the
default posture. The P2P protocol routes (`/sync`, `/headers`, `/block_count`, `/total_work`,
`/peers`, `/blocks`, `/block`, `/info`, `/state/snapshot/*`) carry `Guard.PEER_PROTOCOL` and
**stay open regardless of token state**, and the ingest routes `/submit` and `/add_transaction*`
(`Guard.INGEST`) are not token-gated either, so gossip keeps flowing through a rotation
([node-api](../node-api/spec.md) A-2). Under `RHIZOME_PROTECT_READS` every route is gated, and
then two nodes that disagree on the token refuse each other's requests with `401` (silently
dropped, not banned — a token mismatch is not a protocol violation) until the rotation is
finished: do not run that posture through a rotation without finishing it quickly.

**New values.** A new `RHIZOME_API_TOKEN` or `RHIZOME_PEER_TOKEN` must be at least 16 characters,
and a boolean switch must be exactly `true` or `false` (case-insensitive). A node whose environment
still writes `1` or `yes` refuses to boot, and the error names the variable; fix the value and
restart.

**Procedure**

1. Generate the new shared token value once (e.g. `openssl rand -hex 32`, per
   `node.env.example`'s own guidance for the initial value).
2. For each node, in turn, update **both** `RHIZOME_API_TOKEN` and `RHIZOME_PEER_TOKEN` to the new
   value **in the same edit and the same restart**. Never split them across two restarts — a node
   whose `RHIZOME_PEER_TOKEN` is rotated before its `RHIZOME_API_TOKEN` (or vice versa) briefly
   presents a token its peers do not expect while also rejecting the token they still send it,
   which only widens the mismatch window without buying anything.
3. Restart nodes one at a time (a rolling restart), not all simultaneously — the P2P protocol
   routes staying open (see above) is exactly what makes a rolling restart safe rather than an
   all-at-once cutover strictly necessary. Do not stretch the rollout out unnecessarily long,
   though: every node still on the old token is, for the duration, isolated from every
   already-rotated node's pushes.
4. After the **last** node is rotated, confirm the fleet has re-converged: check each node's logs
   for `401`s on push routes settling out (under `RHIZOME_PROTECT_READS` only; the default posture
   does not gate push routes), and `/stats` sync rounds returning `EXTENDED`/`REORGED`
   again rather than relying on stale pull-cached state (`NO_CHANGE` from a peer that is actually
   behind is the symptom of a still-mismatched pair).
5. Discard the old token value once every node confirms the new one. There is no grace window to
   maintain deliberately — the rolling restart itself *is* the whole bridge, carried by
   pull-sync while it is in progress.

**Verify**

- Every node's `/stats` shows peer counts and sync progress consistent with pre-rotation; no
  node's logs show ongoing `401` responses from peers that have already been rotated.

**Escalate**

- If a node cannot be reached to complete its rotation step (offline, unreachable operator),
  escalate before leaving the fleet split for an extended period — the longer the split persists,
  the longer push-based propagation stays degraded to pull-sync latency for every node still on
  the old value.

## RB-06 — Faucet drained or abused

**Symptom**: the faucet's global daily budget is exhausted unusually fast, or `/drip` requests
show a pattern consistent with abuse (many distinct addresses funded in a short window, a single
IP retrying rapidly despite the per-IP cap).

**Confirm**

- `GET /status` on the faucet (not the node — this is the faucet's own route, default
  `http://127.0.0.1:8085/status` unless `--host`/`--port` were overridden) reports
  `dailyBudgetBaseUnits`, `dailyBudgetSpentBaseUnits`, `dailyBudgetRemainingBaseUnits`,
  `nodeReachable`, `dripBaseUnits`, `cooldownSeconds`, `ipDailyCap` and `powDifficultyBits` — no
  secrets are exposed (no key path, wallet binary path, or passphrase file path). Confirm the
  daily budget is genuinely exhausted (`dailyBudgetRemainingBaseUnits == 0`) rather than the node
  itself being unreachable (`nodeReachable == false`, a different, node-side problem — check the
  node, not the faucet, in that case).
- Per [faucet/README.md](../../scripts/local-testnet/faucet/README.md)'s own honest limitation:
  **none of the faucet's per-request controls (proof-of-work, per-address cooldown, per-IP daily
  cap) stop a determined attacker with many IP addresses and some CPU.** The real backstop is
  always the global daily budget, combined with the fact that this is worthless test-network
  money. A drained budget from a distributed source is the control working as designed, not a
  gap to patch reactively.

**Act — options, from least to most disruptive**

1. **Tighten per-address/per-IP limits without stopping the service**: restart the faucet process
   with a lower `--ip-daily-cap`/`RHIZOME_FAUCET_IP_DAILY_CAP`, a longer
   `--cooldown-seconds`/`RHIZOME_FAUCET_COOLDOWN_SECONDS`, a lower
   `--drip-rhz`/`RHIZOME_FAUCET_DRIP_RHZ`, a lower
   `--daily-budget-rhz`/`RHIZOME_FAUCET_DAILY_BUDGET_RHZ`, or a higher
   `--pow-difficulty-bits`/`RHIZOME_FAUCET_POW_DIFFICULTY_BITS` (raises the CPU cost of each
   `/drip` attempt). All of these are process-startup flags/env vars, not runtime-mutable — a
   restart is required to change any of them (state such as spent-budget and cooldowns is
   persisted to `--state-file` across the restart, so this does **not** reset the current day's
   spend or any address's cooldown).
2. **Pause the faucet entirely without affecting the node**: since `faucet.py` is a fully
   separate OS process from `rhizome-node` — it holds its own key, listens on its own port, and
   only ever talks to the node the way any external client does — simply stopping it (`Ctrl-C`,
   `systemctl stop rhizome-faucet` if deployed as a unit, or `kill` the process) removes the
   funding surface with **zero** effect on node health, peering, or block production. This is the
   correct choice for a suspected active drain in progress: stop first, tune limits second, then
   restart.

**Verify**

- Faucet `GET /status` reflects the new configuration (`ipDailyCap`, `cooldownSeconds`,
  `dailyBudgetBaseUnits`, `powDifficultyBits` match what was set); if paused, the faucet's port no
  longer accepts connections while the node's own `/stats`/`/metrics` are unaffected (confirming
  the two processes really are independent, as designed).

**Escalate**

- If tightened limits do not slow the drain (consistent with the README's own acknowledged
  limitation — a distributed attacker is not meaningfully rate-limited by per-IP controls),
  escalate the decision to pause the faucet for an extended period, or to fund it more
  conservatively per top-up, to whoever owns the staging deployment's operating budget — this is
  a policy call about acceptable test-network spend, not something a limit tweak alone resolves.

## RB-07 — Cutting a release

Not an incident, but the one procedure where a skipped step ships to every operator at once.
The gate is `./gradlew releaseCheck`; the pipeline that runs it and publishes is
[.github/workflows/release.yml](../../.github/workflows/release.yml), triggered by a `v*` tag.

**Before tagging**

1. Bump `version` in [gradle.properties](../../gradle.properties) — the single source of the
   release version — and commit it. The tag must be `v<version>`; the pipeline refuses any other.
2. If the release moves or introduces a consensus activation height, O-8 of
   [operations](spec.md) applies: the new `rulesetVersion` (`/info`) is what every seed operator
   must confirm before the chain reaches that height.
3. Run the gate locally if the tag is not going through CI:

   ```bash
   ./gradlew releaseCheck
   ```

   It is `build` (lint and every test, which already includes the adversarial protocol gate and
   its suites), the slow adversarial bucket (`:app-node:periodicAdversarial`), and
   `:app-node:releaseSmoke` — a black-box user journey over the **packaged** node and wallet
   (`ReleaseSmokeTest`: mining, sync, a payment relayed through a non-mining node, a contract, a
   token, a box, a clean restart, a from-genesis resync).

**Upgrading a node that runs an older binary**

A node running a binary without this fix must not be restarted once its chain is long; deploying
this build recovers it. The fix is the bound on range deletions in each store: the older binary
replays all of them from its log at boot, with a memory cost in their count squared, and a node with
a long chain is killed for memory at every start. So replace the binary first and restart once, onto
this build; do not restart the old one, not even to change a setting.

**A release that changes how nodes choose between two branches**

The line `forkChoice=` of the ruleset names that rule. When a release changes it, every node of the
network must change together: miners, seeds and plain relays.

An old node and a new one still accept each other, exchange blocks and agree as long as there is one
chain. When there are two branches, they can choose differently: the earlier rule also counted the work
of the uncles a branch cites, this one counts only the branch's own blocks.

- After an ordinary race (two blocks at the same height), each can stay on its own block until the next
  one arrives. That settles itself.
- After a network cut, the old node can stay on the branch with more uncles and the new one on the
  longer branch. Neither bans the other and neither shows an error: each believes it is right. They
  agree again only when one branch leads under both rules. If that takes more than `maxReorgDepth`
  blocks, they never agree again, and the losing side must be wiped and synced afresh (RB-01).

What to do:

1. Announce one time to every operator. Stop **all** the nodes, miners first.
2. Install the new binary everywhere, then start the seeds, then the others, the miners last.
3. On each node, check the first log line (`build=<version>+<commit>`) and `/info` `rulesetVersion`: all
   the values must be equal. A node checks the seeds of its own configuration once when it starts, and a
   peer that announces itself when it arrives, and names one on another release in a warning
   (`runs a different consensus ruleset`). Do not wait for that line to find a forgotten node: it comes
   only from a node that lists the forgotten one as a seed, or that the forgotten one announces itself
   to, and a seed is checked only when the node that lists it starts.
4. Check that `tipHash` is the same on all nodes before you start the miners.

The data on disk needs no conversion: the total is computed from the headers at each start. The figure
`rhizome_total_work` (and `/stats` `totalWork`) drops once, at the upgrade, by the work of the uncles it
used to count. That is not a loss of blocks: `height` does not move. An alert on a falling total must be
silenced for the upgrade. Going back to the earlier binary needs no conversion either: it counts the
uncles again, and the figure rises by the same amount.

Do not start a node from a snapshot (`RHIZOME_SYNC=snap`) while the seeds run different builds. The new
node checks the work its seed proves against the figures the other seeds report; an older seed reports
the work of the uncles its blocks cite on top of their own, and when that is more than about a seventh
of the work, an honest seed is refused.

**Build and certify the artifacts**

```bash
commit="$(git rev-parse HEAD)"
./gradlew :app-node:nativeImage -PbuildCommit="$commit"
./gradlew :app-node:releaseSmoke releaseBundle -PbuildCommit="$commit" \
    -PreleaseNodeBinary=app-node/build/native/rhizome-node
```

`-PreleaseNodeBinary` makes the journey run against the native binary and makes `releaseBundle`
ship that same file, so what is published is what was exercised. `build/release/` then holds the
node and wallet archives, the native binary and `SHA256SUMS`. `-PbuildCommit` is the commit the
node announces at boot; CI takes it from `GITHUB_SHA`, and a build given neither reads `dev`.

**Verify — as an operator would**

- `sha256sum -c SHA256SUMS` in the download directory.
- The node's first log line names its build: `Rhizome node started: build=<version>+<commit>`.
  A node whose line disagrees with the release it is supposed to run is not on that release.
- `/info` `rulesetVersion` matches the value published with the release.

**Escalate**: a red `releaseCheck` is not overridden by tagging anyway. `ReleaseSmokeTest`
failing while `build` is green means the packaging is broken, not the code — look at the
launcher, the staged resources (`stageDocs`, `stageContractTemplates`, `stageBuildInfo`) and, for
the native binary, `reachability-metadata.json`.

## RB-08 — Pre-deploy checks for the systemd unit, the nginx template and the genesis check

Not an incident. Run these on the target host before the node is enabled or nginx is reloaded.
The repo's own files are checked offline (no live service manager needed), but only the host
shows the real certificates, the real binary path and the real `/etc/nginx/nginx.conf`.

1. **Install the binary and the env file first** (see the header of
   [rhizome-node.service](../../scripts/local-testnet/deploy/rhizome-node.service)): the binary at
   `/usr/local/bin/rhizome-node`, and `/etc/rhizome/node.env` at mode `0600`, owned `root:root`.

2. **systemd unit** — copy it into place, then verify it:

   ```bash
   sudo install -o root -g root -m 0644 scripts/local-testnet/deploy/rhizome-node.service \
       /etc/systemd/system/rhizome-node.service
   systemd-analyze verify /etc/systemd/system/rhizome-node.service
   ```

   Expected: no output and exit status 0. A line saying `not executable` means step 1 is not done.
   If you deploy the faucet too, run the same command on
   [rhizome-faucet.service](../../scripts/local-testnet/deploy/rhizome-faucet.service).

3. **nginx template** — the http-level zones must exist before the site file is loaded. Add these
   four lines inside `http { }` in `/etc/nginx/nginx.conf`, before the `sites-enabled` include:

   ```nginx
   server_tokens off;
   limit_conn_zone $binary_remote_addr zone=rhz_conn:10m;
   limit_conn_zone $binary_remote_addr zone=rhz_sse:1m;
   limit_req_zone $binary_remote_addr zone=rhz_req:10m rate=50r/s;
   ```

   Obtain the certificate for `server_name` first (the template refers to its paths), then:

   ```bash
   sudo install -o root -g root -m 0644 scripts/local-testnet/deploy/nginx-rhizome.conf.example \
       /etc/nginx/sites-available/rhizome
   sudo ln -sfn ../sites-available/rhizome /etc/nginx/sites-enabled/rhizome
   sudo nginx -t
   ```

   Expected: `syntax is ok` and `test is successful`, exit status 0. On nginx 1.25.1 and later, two
   warnings that `listen ... http2` is deprecated are expected and are not an error. Reload only
   after this passes: `sudo systemctl reload nginx`.

4. **Genesis and configuration check** — after the node is up, from any machine that can reach it:

   ```bash
   scripts/local-testnet/deploy/verify-genesis.sh https://<node-host> \
       --network <published network name> --chain-id <published chainId> \
       --genesis-hash <published block-1 hash>
   ```

   Expected: every line `OK`, exit status 0. This is a configuration check, not an integrity proof.
   Take the expected values from a source other than the node being checked (the project's published
   values, not the node's own `/info`), or a match proves only that the node agrees with itself. The
   token is refused over plain `http://` to a non-loopback host (exit status 1, nothing sent).

5. **Repo-side offline tests** (from a checkout, no host needed):

   ```bash
   python3 -I -m unittest discover -s scripts/local-testnet/deploy -p 'test_*.py'
   ```

## RB-09 — Opening a public test network

Not an incident. A new network has little hash power, and anyone can rent much more than it has.

**Before the announcement**: keep two or three reserve miners ready, installed, synced and stopped,
on machines other than the seeds. Why: a rented burst raises the difficulty by up to 4 bits per
window of 60 blocks, and once it leaves, the difficulty falls only after the remaining miners have
found 60 more blocks at the high price (POW-10). Nothing is lost but the pace, and only hash power
brings it back. Simulated with 160 H/s of honest hash power, about three small nodes:

| Rented hash power | Then one block every | Normal pace returns after |
|---|---|---|
| 10 times the honest one, for 13 min | 51 s | 0.8 h |
| 50 times, for 10 min | 205 s | 3.6 h |
| 200 times, for 8 min | 819 s | 14 h |

**Symptom**: the height advances, but blocks arrive minutes apart while every node is healthy and in
sync. **Confirm**: `difficulty` on `/info` is several bits above its usual value. **Act**: start the
reserve miners, and leave them on until the difficulty is back; twice the hash power halves the wait.
Do not wipe or restart the nodes: the chain is sound. **Verify**: the difficulty falls at the next
multiple of 60 blocks.
