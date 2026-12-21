# Contract proofs — feasibility spike

The executed half of [docs/contracts/formal-verification.md](../../docs/contracts/formal-verification.md).
Nothing here is wired into the Gradle build, and nothing existing was modified: the contract
sources, their binaries and `contracts.lock` are untouched.

```
token/harness.rs                 the properties, and the model of the host they are proved against
token/verify.sh                  derive the prover's view of token.rs, prove, bind the result by hash
token/token.proof.lock           what was proved, about which bytes — generated
token/buggy/self_transfer.patch  a two-line bug the proof must refuse
```

```bash
cargo install --locked kani-verifier && cargo kani setup   # once: Kani 0.68.0, CBMC 6.11.0

cd lib-vm/verification/token
./verify.sh            # ~5 min on 4 cores: 33 harnesses, then rewrites token.proof.lock
./verify.sh --check    # instant, no prover: is the lock still about today's files?
./verify.sh --buggy    # ~5 min: the proof refuses the patched contract
```

## What is proved

For **one arbitrary call** to `token.wasm`'s source — any caller, any deployer, any attached
value, any input of any length, any prior storage of any size:

| | |
|---|---|
| P1 | once initialised, no call changes the sum of all balances |
| P2 | before `init` the supply is zero; only the deployer's `init` creates supply — the requested amount, to the deployer, closing `init` behind it |
| P3 | a balance only decreases for its owner, or for a spender whose allowance decreases by exactly that amount; an allowance only changes by its owner (`approve`) or its spender (`transfer_from`) |
| P4 | a call carrying native value never completes |
| — | no panic, no out-of-bounds access, no arithmetic overflow, on any path |
| — | the contract addresses three key shapes only, and at most three distinct keys per call |

The assumptions on the pre-state — values are well-formed, every balance is zero before `init` —
are re-established by every write, which the model asserts. So each property holds by induction
over any sequence of calls. The induction is closed because `token.wasm` does not import
`call_contract`: no foreign code runs in the middle of a call.

Each property is split into six harnesses, one per method selector plus "anything else, the empty
input included". The split only keeps each solver query small; together the six cover every input.

## What is assumed

- **The host model** in `harness.rs`. Storage is a key/value map; a trap discards the frame's
  writes; caller, deployer and value come from the host. Each point restates Java that was read
  (`WasmVm.hostFunctions`, `WasmContractProcessor.runCall`), not Java that was proved.
- **The substitutions** `verify.sh` applies so a host-target prover can read a `no_std` wasm32
  cdylib: the two crate attributes and the panic handler are dropped, the `unreachable` trap
  becomes the model's, and the eight host imports become `pub`. The script refuses a source they
  no longer describe.
- **The toolchains**: Kani, CBMC and its SAT solver are sound; rustc 1.94.1 and LLVM compile
  `token.rs` faithfully. `verify.sh` rebuilds the binary and compares it byte for byte with the
  checked-in one, which establishes *which* binary the proof is about — not that the compiler
  was right.

Kani leaves no proof certificate. What stands in for one is the replayable recipe: every input is
named by hash in `token.proof.lock`, and anyone can run it again.

## Why storage is modelled lazily

A cell comes into existence, holding an arbitrary value, the first time the contract touches its
key. Untouched keys are unchanged by construction, so "the sum over touched balances is unchanged"
*is* "the total supply is unchanged" — for a ledger of any size, not for a bounded number of
accounts.

Trapped paths are pruned (`kani::assume(false)`), which is sound because the node discards a
trapped frame, and dangerous because an over-strong assumption would prune everything. The
`reachable_*` harnesses are the guard: every entry point must still have a completing execution,
and `init`, `transfer` and `transfer_from` one that really moves tokens.

## The bug

`buggy/self_transfer.patch` reads the recipient's balance before writing the sender's. On a
transfer to oneself the debit is then overwritten by the stale balance plus the amount: anyone
can mint. The patched contract compiles, and passes every existing contract test — none of them
transfers to self. `./verify.sh --buggy` fails P1 on `transfer` and `transfer_from`.
