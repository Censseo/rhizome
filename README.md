# Rhizome

A Java proof-of-work blockchain with **WebAssembly smart contracts** (via the pure-Java
[Chicory](https://github.com/dylibso/chicory) runtime), with corrected consensus rules and
Pufferfish2 proof of work — built for cheap token launches and autonomous agents. See [`WHITEPAPER.md`](WHITEPAPER.md) for the design.

Status: functional, tested node with a smart-contract VM (799 tests). Requires JDK 25 (Gradle
9.6.1 toolchain, source/target 25).

## Build & test

```bash
./gradlew build
./gradlew test
./gradlew :app-node:releaseSmoke   # end-to-end user journey against the packaged node + wallet
./gradlew releaseCheck             # the release gate — docs/operations/runbooks.md RB-07
```

## Run a node

Configured via environment variables:

| Variable | Default | Purpose |
|---|---|---|
| `RHIZOME_NETWORK` | **none — required** | `mainnet` (supply-targeted emission curve active from height 1 — genesis pays no coinbase, so height 2 is the first paid block and it's already curve-governed — with the supply target decaying to half from height 126,144,000, one quarter-year epoch, 0.4991 %/year), `testnet` (low difficulty, 90 s target, curve never active — the legacy geometric schedule governs every block; built for tests driving controlled clocks), `devnet` (low difficulty on mainnet's real 5 s target, curve active from height 1 like mainnet — use this for a local node you actually run and watch; the decay is scheduled only on mainnet) or `staging` (a public, multi-VM dress rehearsal of mainnet's own tuning — chain id 4; `PUFFERFISH2` PoW, the real 5 s target, fee floor, emission curve activation height, decay schedule and burn share are all inherited unchanged from mainnet, so this network exercises mainnet's actual launch parameters. Only the identity, a separate pinned genesis allocation (`genesis/rhizome-staging.json`, deliberately not mainnet's, so a staging launch never claims to carry the real allocation) and the difficulty floor diverge: `genesisDifficulty`/`minDifficulty` are pinned at 8, a **development-box placeholder** sized for an early campaign topology, not a measurement of real campaign hardware — it must be re-measured on the actual campaign VMs and the floor re-derived before any real public launch, since the genesis difficulty is baked into the genesis block's hash and can never change afterward without every operator wiping their data directory). Unset, blank or anything else is **refused at startup**: a typo must not silently start you on mainnet. `mainnet` also refuses to start while its shipped genesis allocation is the provisional artifact (`genesis/rhizome-mainnet.json`, `source` `genesis-allocation:provisional`); it starts only with an operator `RHIZOME_SNAPSHOT` |
| `RHIZOME_PORT` | `3000` | HTTP API port |
| `RHIZOME_BIND_ADDRESS` | `127.0.0.1` | HTTP API bind address. Loopback by default; binding a public address additionally requires `RHIZOME_API_TOKEN`, or `RHIZOME_ALLOW_OPEN_API=true` to accept that `/add_peer` and the other operator routes are open to the network |
| `RHIZOME_API_TOKEN` | — | when set, operator routes (`/add_peer`, `/scan/register`, `/scan/deregister`, `/call_readonly`) require `Authorization: Bearer <token>`; P2P protocol endpoints stay open, and so do the gossip ingest routes `/submit` and `/add_transaction*`, which are budgeted rather than token-gated. With `RHIZOME_PROTECT_READS=true` every route except the static shell requires the token. At least **16 characters** — a shorter value refuses to start (generate one with `openssl rand -hex 32`). The same 16-character minimum applies to `RHIZOME_PEER_TOKEN` |
| `RHIZOME_ALLOW_OPEN_API` | — | explicit opt-in to running with **no** `RHIZOME_API_TOKEN` where the operator routes would be reachable beyond this host — a non-loopback bind, or a loopback bind advertised (or allow-listed) under a public name behind a reverse proxy. It is the pure-relay posture where `/add_peer` and every other operator route is open to the network. Prefer setting a token; this exists for relays that intentionally carry no privileged surface. It accepts open operator routes and never waives `RHIZOME_TRUST_XFF` |
| `RHIZOME_PEER_TOKEN` | — | bearer token for *outbound* peer-to-peer requests (gossip `/submit` & `/add_transaction`, PEX fetch/announce, sync GETs), sent **only to the peers of `RHIZOME_PEERS` and only over `https://`** — the peer registry is fed by unauthenticated `/add_peer`/PEX, so gossip-learned or cleartext-http peers never receive the secret. Required when your nodes run with `RHIZOME_PROTECT_READS` (configure those peers with `https://` URLs), since every route then demands the token and cross-node pushes and sync reads are refused (401) without it; otherwise optional. Never logged |
| `RHIZOME_DATA` | `./data` | RocksDB data directory |
| `RHIZOME_PRUNE` | — (archive) | keep only the most recent N block bodies instead of every one. Refused at startup below the safe floor — the deepest history the engine may still need to read (reorg window, uncle depth, difficulty/median-timestamp windows) plus a safety margin — so a misconfiguration fails fast at boot rather than mid-reorg |
| `RHIZOME_SYNC` | `full` | Exactly `snap` or `full`; unset means `full`, and any other value refuses startup. `snap` on an **empty** data directory adopts a peer's verified state snapshot at a buried pivot instead of replaying full history from genesis, falling back to a normal full sync if no configured peer offers a usable one |
| `RHIZOME_SNAP_ALLOW_HTTP` | `false` | `true` lets `RHIZOME_SYNC=snap` use plaintext `http://` seeds (local testnets only). By default snap uses `https://` seeds only, needs at least two reachable seeds unless exactly one is configured (then it warns loudly), and refuses a seed whose header chain, validated to its tip, proves less work than the other seeds report (checkpoints and the pinned genesis hash are enforced too) |
| `RHIZOME_SNAPSHOT_EVERY` | `17280` (~1 day at 5 s blocks) | blocks between state-snapshot materialisations, `0` = never. Not to be confused with `RHIZOME_SNAPSHOT` below, which is the one-time genesis balance file, not the recurring state snapshot |
| `RHIZOME_SNAPSHOT` | per-network (below) | path to a `LedgerSnapshot` JSON file seeding the genesis; overrides the network's default when set. Unset default is per network: mainnet's shipped allocation artifact is provisional, so mainnet refuses to start without this variable (a pinned, non-zero genesis supply `S₀` is checked against whatever snapshot is loaded); staging loads its own shipped allocation; testnet and devnet default to an empty snapshot, unchanged. Devnet's emission curve is calibrated against mainnet's `S₀` (both activate the curve from height 1), so a devnet run with the default empty genesis mints against an uncalibrated `S₀ = 0`; point `RHIZOME_SNAPSHOT` at the mainnet allocation artifact for mainnet-faithful reward figures |
| `RHIZOME_MINER` | — | reward address (enables block production) |
| `RHIZOME_VOTE` | `0` (abstain) | this miner's vote on the votable economic parameters, an integer in `[-2, 2]`: `±1` votes `storageFeeFactor`, `±2` votes `minValuePerByte`. Refused at startup outside that range, so a typo cannot mint blocks consensus itself would reject as an invalid vote |
| `RHIZOME_PEERS` | — | comma-separated initial peers, each an `http(s)://` URL with a host (e.g. `https://seed.example:3000`). An entry that is not — `host:3000`, with no scheme, is the usual one — refuses to start, naming it, instead of being dropped and leaving an isolated node. A node with configured peers takes no pushed block and mines nothing until its first sync round has reached one of them and caught up to it (or 3 rounds that tried them all, or 5 that could not, have reached none). If every configured peer is hostile or silent that protection is gone — see [networking](docs/networking/spec.md) P-11. |
| `RHIZOME_ALLOW_PRIVATE_PEERS` | `false` | opt out of the SSRF filter that otherwise refuses loopback/private-IP peers (local dev, devnets, and any private-LAN deployment only). Applies uniformly to **every** peer connection attempt, configured `RHIZOME_PEERS` seeds included — a seed at a private IP does not bypass it; it just stays registered as a trusted anchor while every actual sync/broadcast to it keeps failing until this is set |
| `RHIZOME_ADVERTISE` | — | public URL advertised to peers; must be an `http(s)` URL with a host (a malformed value used to silently break self-pairing refusal, PEX and the `Host` allowlist) |
| `RHIZOME_PROTECT_READS` | `false` | with `RHIZOME_API_TOKEN`, extends the bearer gate to **every** route (reads included) — the private-node/private-explorer switch. The static SPA/docs shell (`/`, `/dashboard/*`, `/docs/*`) stays open so a browser can load the explorer; the SPA's own API fetches carry the token. Peering then requires every peer to present the token (see `RHIZOME_PEER_TOKEN`), so this suits private clusters, not public relays |
| `RHIZOME_TRUST_XFF` | `false` | key rate limits, push-strike tables and scan ownership on the right-most `X-Forwarded-For` hop (the one the trusted proxy appended) instead of the socket address — required behind a reverse proxy. The hop is accepted only as an IP literal (parsed without any DNS lookup, so a spoofed header cannot stall the event loop). **Dangerous when the port is directly reachable** — clients could spoof the header to evade per-IP limits; enable only when the socket can solely be reached from the trusted proxy. **Required behind a reverse proxy, whatever the token**: a loopback-bound node that advertises (or allow-lists) a non-loopback host refuses to start without it, because every proxied client would otherwise arrive from `127.0.0.1` and share one rate-limit bucket and strike table (a token does not fix that, and this flag does not close the operator routes — with no `RHIZOME_API_TOKEN` that node also needs `RHIZOME_ALLOW_OPEN_API=true`) |
| `RHIZOME_ALLOWED_HOSTS` | loopback + advertised + LAN addresses | comma-separated extra `Host` authorities for the DNS-rebinding guard (e.g. a reverse proxy's public name or a Docker/NAT address, each as `name` or `name:port`); the literal value `off` disables the Host allowlist entirely (only the Origin/marker CSRF guard remains — not recommended) |
| `RHIZOME_BLOCK_INTERVAL_MS` | block target | producer pacing override (local devnets). Pacing only — it does **not** move the retarget target, so pacing far below the network's `desiredBlockTimeSec` makes every window look too fast and difficulty runs away until the chain stalls. Use `RHIZOME_NETWORK=devnet`, whose target already is 5 s, instead of pacing a testnet at 5 s |

The boolean switches (`RHIZOME_ALLOW_OPEN_API`, `RHIZOME_ALLOW_PRIVATE_PEERS`, `RHIZOME_SNAP_ALLOW_HTTP`,
`RHIZOME_PROTECT_READS`, `RHIZOME_TRUST_XFF`) take exactly `true` or `false`, case-insensitive; unset or empty
is `false`. Anything else (`1`, `yes`, `on`) refuses to start, naming the variable — a typo never reads as
the opposite posture.

```bash
RHIZOME_NETWORK=devnet RHIZOME_MINER=<address> ./gradlew :app-node:run
```

### Node health signals

`GET /stats` exposes two operator fields:

- `reorgInProgress` (`bool`) — a reorg window is open (pop → body-apply → restore, up to
  one header window of 20 000 blocks). The headers-first sync opens it for the whole sequence,
  and the full-block fallback (for a peer without `/headers`) opens it for the length of its
  engine-lock hold. While it is open the node keeps serving the pre-reorg tip, rejects incoming
  tip blocks with `IS_SYNCING`, answers the chain-serving reads with `503` at once rather than
  queuing on the lock, and **block production pauses** — a miner that stops producing during a
  deep resync is usually in this state, not broken.
- `degraded` (`string|null`) — set when chain integrity is suspect: a reorg restore *failed*,
  a peripheral store failed to revert during a pop, or a store refused a write (a full disk, an
  I/O error: the text says "a store refused a write"). This is a hard barrier, not a hint:
  the node refuses every new-tip block (including direct extension) and pauses production,
  so **it stops progressing entirely**. Sync rounds are skipped while it lasts — no peer is
  asked for blocks the node would refuse, and none is penalised for the refusal — so it only
  heals via an operator restart (boot recovery rewinds the peripheral stores of a torn pop).
  `null` means healthy — alert on non-null, otherwise a frozen node goes unnoticed.

`/stats` also carries `initialSyncComplete` (`bool`), which is a start-up signal, not a fault: a node
with `RHIZOME_PEERS` takes no pushed block and **mines nothing** until its first sync round has
reached one of them and caught up to it (or 3 rounds that tried every peer, 5 that could not, have
reached none), so a miner that is quiet for its first 10-30 seconds after a restart (longer while it
catches up with a long chain) shows `false` until then. It never
goes back to `false`. See [networking](docs/networking/spec.md) P-11.

Snapshot spools (`rhizome-snapshot-*.chunks`) live under `$RHIZOME_DATA/snapshots` — not the
OS temp dir, which is commonly a tmpfs — and stale spools from an unclean shutdown are swept
at startup.

## Join the public staging testnet

`RHIZOME_NETWORK=staging` (see the table above) exists to rehearse a real launch: a public,
multi-VM network running mainnet's actual tuning — same PoW, same 5 s target, same fee floor,
same emission curve and decay schedule, same burn share — before mainnet itself exists. It is
a **dress rehearsal, not a permanent network**: its difficulty floor is a development-box
placeholder pending re-measurement on real campaign hardware, and once its genesis is
published it cannot be retuned without every operator wiping their data directory, so treat it
as disposable infrastructure that may be reset or replaced.

`scripts/local-testnet/deploy/` has the artifacts for standing up a node on real infrastructure
instead of a laptop: a systemd unit (`rhizome-node.service`, plus `node.env.example` for the
`RHIZOME_*` variables it loads), the container build (`app-node/Dockerfile`), and an nginx
reverse-proxy template (`nginx-rhizome.conf.example`) for TLS termination in front of a
loopback-bound node — read its header comment before enabling `RHIZOME_TRUST_XFF` (which that
proxy posture requires), since an `X-Forwarded-For` proxy config that appends instead of overwrites
defeats that flag entirely.
Before trusting a node you're about to peer with (yours or someone else's),
`scripts/local-testnet/deploy/verify-genesis.sh` checks its `/info` chain id/network name and
its block-1 hash against values you supply, so a misconfigured or wrong-network peer is caught
before it ever reaches your `RHIZOME_PEERS`.

A standalone faucet for handing out staging-network test coins lives under
`scripts/local-testnet/faucet/` (`faucet.py`, stdlib-only Python, plus its own `README.md`) —
deliberately not a node route or a dashboard page, so mainnet binaries never carry a code path
for holding a signing key. It gates drips behind a hashcash-style proof-of-work challenge,
a per-address cooldown and a daily budget.

Be aware this tooling is freshly built and has not yet been exercised on a real multi-machine
deployment — the systemd unit passes `systemd-analyze verify` and the nginx template passes
`nginx -t` only offline (neither has run on a live host with real certificates), and no public
staging network is live yet. The pre-deploy checks are in `docs/operations/runbooks.md` RB-08. Treat all of the above as a starting point to validate on
your own infrastructure, not a turnkey, already-proven deployment.

## Dashboard

Every node embeds a web dashboard, served on the API port — open
`http://localhost:3000/` in a browser. No build step, no external assets, works
offline against your own node:

- **Dashboard** — live network stats (height, difficulty, block time, mempool,
  peers, reward) and a live contract-event feed (SSE).
- **Explorer** — browse blocks, transactions and addresses; search by height,
  txid or address.
- **Wallet** — keys are generated and stored **in the browser** (localStorage)
  and transactions are signed locally in JS (Ed25519); the node never sees a
  private key. The wallet code is, however, served by the node you open: only
  import a key into the dashboard of a node you control (the page warns when
  it is not loaded from localhost). Each signature asks for confirmation, and
  a wallet is pinned to the chainId of its first signing.
- **Contrats** — bundled contract templates (token, AMM, launchpad, agent
  wallet…) with their Rust sources, one-click deploy, typed call builder, and
  read-only queries (`POST /contract/query`) that execute the VM against a
  throwaway state overlay.
- **Agents IA** — deploy and manage agent wallets: init/exec, grant/revoke
  capped session keys, inspect sessions, watch grant/spend events live.
- **Boxes** — browse, create, update, spend and rent-collect data boxes with
  typed registers; the minimum locked value is computed client-side from the
  node's `minValuePerByte`. Native tokens (mint/transfer/burn, holdings) live
  in the Wallet page. Both activate from the `GET /features` flags, so a node
  built without those layers keeps the pages dormant.
- **Docs** — this README, the whitepaper and every module spec, bundled into the
  binary at build time and rendered in the browser, with cross-document links and
  full-text search across the whole corpus. A node documents itself offline.

A quick local playground:

```bash
RHIZOME_NETWORK=devnet RHIZOME_MINER=<address> ./gradlew :app-node:run
# then open http://localhost:3000/
```

## Wallet

```bash
./gradlew :app-wallet:run --args="keygen  <keyfile>"
./gradlew :app-wallet:run --args="address <keyfile>"
./gradlew :app-wallet:run --args="balance <nodeUrl> <address>"
./gradlew :app-wallet:run --args="send    <nodeUrl> <keyfile> <to> <amount> [fee]"
./gradlew :app-wallet:run --args="deploy  <nodeUrl> <keyfile> <wasmfile> [gasLimit] [gasPrice]"
./gradlew :app-wallet:run --args="call    <nodeUrl> <keyfile> <contract> <hexInput> [gasLimit] [gasPrice]"
```

Signing commands (`send`, `deploy`, `call`, `box-*`, `token-*`) take extra flags:

- `--network <mainnet|testnet|devnet|staging>` (or `--expect-chain-id <n>`) is **required the
  first time a key file signs**: the node's own `/info` answer is no longer trusted to pin the
  chain. Later runs use the pin sealed in the key file; naming the same network again leaves the
  key file untouched.
- `--nonce <n>` re-signs at a given nonce (retry a failed send without risking a double payment);
  `--cross-check <url>` refuses to sign if a second node reports a different nonce. The operator's
  API token is never sent to that second node.
- `--api-token-file <path>` or `RHIZOME_API_TOKEN` supply the bearer token (`--api-token` still
  works but is visible in `ps` and warns). `RHIZOME_API_TOKEN` needs at least 16 characters, the
  node's own minimum. Passphrase and token files must not be readable by group/other (`chmod 600`).
- Every recipient address must carry a valid checksum. `--force` sends to one that does not.
  Contract, box and token addresses carry no checksum, so sending to one also needs `--force`.
- `RHIZOME_WALLET_PLAINTEXT` and `RHIZOME_WALLET_DEBUG` take exactly `true` or `false`; any other
  value is an error that names the variable. A passphrase on a plaintext key file is refused, so
  a swapped-in plaintext key cannot pass silently.
- Amounts and fees are in RHZ (1 RHZ = 10000 base units), while `/info` advertises `minFee` in
  base units: `minFee` 10 is a fee of `0.001`. `send`'s fee defaults to 0; pass `[fee]` on a network
  with a fee floor. A fee over 100 times `minFee` is refused unless `--force`, so a `minFee` typed
  as RHZ cannot be paid by mistake.
