#!/usr/bin/env bash
# Proves the properties in harness.rs about lib-vm/contracts/token.rs, and binds the result to
# the exact source and binary by hash. A feasibility spike — not wired into the Gradle build.
#
#   ./verify.sh            prove the checked-in contract, then (re)write token.proof.lock
#   ./verify.sh --check    no prover needed: is token.proof.lock still about today's files?
#   ./verify.sh --buggy    apply buggy/self_transfer.patch and show the proof REFUSING it
#
# Needs: kani 0.68.0 (cargo install --locked kani-verifier && cargo kani setup). The optional
# rebuild step needs rustup, which resolves the compiler pinned in contracts/rust-toolchain.toml.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
contracts="$here/../../contracts"
fixtures="$here/../../src/test/resources"
lock="$here/token.proof.lock"
mode="${1:-prove}"

sha() { sha256sum "$1" | cut -d' ' -f1; }
locked() { awk -v k="$1" '$1 == k { print $2 }' "$2"; }

# The pair the proof is about, as contracts.lock records it — the same file the build already
# trusts to say "this .wasm is what this .rs compiles to".
lock_rs="$(awk '$1 == "token" { print $2 }' "$contracts/contracts.lock")"
lock_wasm="$(awk '$1 == "token" { print $3 }' "$contracts/contracts.lock")"

if [ "$mode" = "--check" ]; then
    fail=0
    check() { # name, recorded, actual
        if [ "$2" != "$3" ]; then echo "STALE  $1: proof is about $2, file is $3"; fail=1; fi
    }
    check source  "$(locked source_sha256  "$lock")" "$(sha "$contracts/token.rs")"
    check wasm    "$(locked wasm_sha256    "$lock")" "$(sha "$fixtures/token.wasm")"
    check harness "$(locked harness_sha256 "$lock")" "$(sha "$here/harness.rs")"
    check driver  "$(locked driver_sha256  "$lock")" "$(sha "$here/verify.sh")"
    check contracts.lock:source "$(locked source_sha256 "$lock")" "$lock_rs"
    check contracts.lock:wasm   "$(locked wasm_sha256   "$lock")" "$lock_wasm"
    [ "$fail" = 0 ] && echo "token.proof.lock matches token.rs, token.wasm, the harness and contracts.lock"
    exit "$fail"
fi

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
src="$contracts/token.rs"
if [ "$mode" = "--buggy" ]; then
    cp "$src" "$work/token.rs"
    patch -s "$work/token.rs" "$here/buggy/self_transfer.patch"
    src="$work/token.rs"
fi

# The contract cannot be compiled for the prover's host target as written: it is a no_std wasm32
# cdylib. These substitutions are the whole difference between what is proved and what is shipped;
# the line-count guard below refuses a source they no longer describe.
#   - the two crate attributes and the panic handler go (the harness crate is the root);
#   - the wasm `unreachable` trap becomes the model's trap;
#   - the eight host imports become `pub`, so the harness can name them to replace them.
sed -e '/^#!\[no_std\]$/d' -e '/^#!\[no_main\]$/d' \
    -e '/^#\[panic_handler\]$/d' \
    -e '/^fn panic(_: &core::panic::PanicInfo) -> ! { core::arch::wasm32::unreachable() }$/d' \
    -e 's|core::arch::wasm32::unreachable()|crate::trap()|' \
    -e 's/^    fn \(storage_read\|storage_write\|set_output\|emit_log\|get_caller\|get_deployer\|get_value\|get_input\)(/    pub fn \1(/' \
    "$src" > "$work/token_model.rs"
changed="$(diff "$src" "$work/token_model.rs" | grep -c '^[<>]' || true)"
if [ "$changed" != 22 ] || grep -q 'wasm32' "$work/token_model.rs"; then
    echo "the source no longer matches the substitutions this script knows ($changed changed lines)" >&2
    exit 2
fi
cp "$here/harness.rs" "$work/harness.rs"

log="$work/kani.log"
start=$(date +%s)
set +e
(cd "$work" && kani harness.rs -Z stubbing -j "${KANI_JOBS:-3}" --output-format terse) > "$log" 2>&1
status=$?
set -e
elapsed=$(( $(date +%s) - start ))
grep -E '^Verification failed for|^Failed Checks|^Complete - ' "$log" || true
echo "kani exit $status after ${elapsed}s"

if [ "$mode" = "--buggy" ]; then
    if [ "$status" = 0 ]; then echo "ERROR: the buggy contract was accepted" >&2; exit 1; fi
    echo "the buggy contract was refused, as it must be"
    exit 0
fi
[ "$status" = 0 ] || { tail -40 "$log" >&2; exit "$status"; }

# The proofs prune trapped paths, so an over-strong assumption could make them vacuous. Nine
# reachability harnesses guard against that: every entry point must have a completing execution,
# and init / transfer / transfer_from one that moves tokens. Each carries exactly one cover.
covers="$(grep -cE '^ \*\* [0-9]+ of 1 cover properties satisfied' "$log" || true)"
met="$(grep -cE '^ \*\* 1 of 1 cover properties satisfied' "$log" || true)"
if [ "$covers" != 9 ] || [ "$met" != 9 ]; then
    echo "vacuity guard: only $met of $covers reachability covers satisfied (9 expected)" >&2
    exit 1
fi

# Source <-> binary: rebuild with the pinned compiler and compare with the checked-in bytes.
rebuilt="not attempted (no rustup)"
if command -v rustup > /dev/null; then
    (cd "$contracts" && rustc --target wasm32-unknown-unknown --crate-type=cdylib \
        -C opt-level=3 -C strip=debuginfo -o "$work/token.wasm" token.rs)
    cmp -s "$work/token.wasm" "$fixtures/token.wasm" || { echo "rebuilt token.wasm differs from the fixture" >&2; exit 1; }
    rebuilt="byte-identical with $(cd "$contracts" && rustc --version)"
fi
[ "$(sha "$contracts/token.rs")" = "$lock_rs" ] && [ "$(sha "$fixtures/token.wasm")" = "$lock_wasm" ] \
    || { echo "contracts.lock does not describe token.rs / token.wasm" >&2; exit 1; }

cat > "$lock" <<EOF
# What was proved about token, and about exactly which bytes. Generated by verify.sh — do not
# hand-edit. \`./verify.sh --check\` re-reads it without a prover; \`./verify.sh\` regenerates it.
contract        token
source_sha256   $(sha "$contracts/token.rs")
wasm_sha256     $(sha "$fixtures/token.wasm")
harness_sha256  $(sha "$here/harness.rs")
driver_sha256   DRIVER
properties      p1_supply_is_conserved p2_only_deployer_mints_once p3_debits_are_authorised p4_rejects_attached_value
result          $(grep -E '^Complete - ' "$log")
prover          $(kani --version | tr '\n' ' ')
rebuild         $rebuilt
EOF
# The driver's own hash is recorded last: it cannot contain itself, and the lock is not its input.
sed -i "s/^driver_sha256   DRIVER$/driver_sha256   $(sha "$here/verify.sh")/" "$lock"
cat "$lock"
