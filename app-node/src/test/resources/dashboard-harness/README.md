# Dashboard render harness (QuickJS + DOM shim)

Executes the **real** dashboard sources (`app-node/src/main/resources/dashboard/` `crypto.js`,
`tx.js`, `md.js` and `app.js`, unmodified, concatenated in `index.html`'s load order into the one
eval that stands for the page) outside a browser, across the four renders of
`specs/007-emission-observability/quickstart.md` §"Verifying the dashboard without a browser"
(spec SC-009, FR-019/FR-020). This is the constitution's "Local Verification Is the Gate"
applied to the one surface no Java test can reach.

There is **no** Gradle wiring and **no** dependency on purpose: the dashboard must stay a
dependency-free, no-build-step artifact (FR-021), and this harness must never become a build
step that a dashboard change has to satisfy in a browser-shaped way. CI runs it (the `Scripts and
dashboard harness` job of `.github/workflows/ci.yml`, with the runner's own `node`); run it by hand
when you change the dashboard.

## Files

| File | Role |
|---|---|
| `dom-shim.js` | Minimal DOM + browser environment: elements, text nodes, `createElementNS` (so SVG can be exercised at all), scripted `fetch`, deterministic timer queues. Pure ECMAScript. |
| `stubs.js` | The stubbed `/stats`, `/emission`, `/features`… responses for the four states, plus the node's response TEXT for the quantities render. |
| `run.js` | The render driver: fresh shim + fresh app.js per render, boot drained, one poll tick fired, assertions on what is displayed. Engine-agnostic. |
| `address-checksum-vectors.json` | Address checksum vectors shared by three checkers: `BrowserWalletVectorTest` (Java, in Gradle), `run.js` (dashboard `tx.js`) and the faucet's `test_faucet.py`. Only the Java check runs in Gradle; the other two run in CI. |

## Running

From this directory, with either engine:

```bash
qjs run.js                          # QuickJS
node run.js                         # Node (any LTS)
```

Optionally pass the app path explicitly (defaults to `../../../main/resources/dashboard/app.js`
relative to this directory):

```bash
node run.js ../../../main/resources/dashboard/app.js
```

Exit code 0 = every render passes. Failures print `FAIL [<render>] <assertion>`.

## The renders (render 4 has a second shape; render 5 is L15; render 6 is L33)

1. **curve-governing** — figures populated, inline-SVG chart drawn, marker positioned at the
   reported supply, target line present, `role="img"` + name/description + text summary.
2. **geometric-governing** — figures populated, rule labelled textually, distance reads
   "indisponible" (never 0), **no chart** (an empty sample set is a statement).
3. **supply-unavailable** — supply reads "indisponible", never `0`; no chart; page functional.
4. **legacy-node-no-emission-key** and **failed-schedule-fetch** — the two shapes of FR-020:
   a `/stats` without the `emission` key, and a failing `/emission` fetch. Both render the
   page, mark the affected parts unavailable in text, and throw nothing.

5. **quantities-above-2^53** (L15) — a token with a supply of 2^62 and a balance of 2^62 - 1, and a
   transaction whose gas price is 2^62 + 1, as the node writes them: decimal **strings**. The
   wallet's token table (`tokensCard`) and the explorer's transaction detail (`renderTxDetail`,
   both exported by the driver's epilogue, since the shim has no unlocked wallet to reach them
   through the UI) must print every digit. The render first asserts its own premise — a bare JSON
   number that large is rounded by the engine's `JSON.parse`. It guards against a future regression
   to `Number()` on these fields. It is not red against the pre-L15 dashboard: its stubs already
   carry strings, and `String()` of a string is exact, so it passes there too. The protection
   against the pre-L15 writer is the writer tests.

6. **fee-gas-nonce-i64** (L33) — the pure decisions of a signature, exercised through the driver's
   epilogue: a transfer or box/token op defaults its fee to the node's `minFee` and refuses a fee under
   it; a `DEPLOY`/`CALL` carries fee 0 and a gas price that makes `gasLimit × gasPrice` reach `minFee`
   (refused at price 0); an explicit nonce is signed as given, not shifted by a later confirmed read.
   An `I64` register of `0xff..fe` reads `-2` and re-encodes to the bytes the Java encoder writes
   (`BoxPayloadI64VectorTest`).

Accessibility assertions run inside the same renders (T033/SC-006): the SVG carries
`role="img"` with an accessible name and description conveying supply, target, subsidy and
position; an equivalent text summary sits beside it; every figure is labelled; rule and
availability states are conveyed textually, never by colour.

## Notes

- The shim deliberately provides **no** `crypto.subtle`: the dashboard's `CRYPTO_OK` guard is
  false, so the wallet-vault paths the harness cannot honestly exercise are skipped by the
  production code itself — not stubbed out by the harness.
- The chart is motion-free: it is redrawn each poll with the marker at its final transform, so
  there is no transition for `prefers-reduced-motion` to gate and no media query in `app.css`
  (T037 — the requirement holds vacuously). It needs no runtime assertion here.
- The `/emission` fetch happens **once per page load** and is session-cached (research
  Decision 4); render 4b proves a failed fetch is *not* cached and degrades without throwing.
