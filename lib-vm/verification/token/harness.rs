// Proof harness for lib-vm/contracts/token.rs — a feasibility spike, NOT part of the build.
// See docs/contracts/formal-verification.md (§8) and ../README.md.
//
// What is verified is the contract's own source text: verify.sh derives `token_model.rs` from the
// checked-in token.rs by three mechanical substitutions (the two crate attributes, the panic
// handler, and the wasm32 `unreachable` trap) and this file supplies everything the contract
// imports from module "env". Nothing in the contract's logic is rewritten or abstracted.
//
// The host model below is the TRUSTED part. It states, in executable form, what the proofs assume
// about the node:
//   - storage_read / storage_write behave as a key/value map (WasmVm.hostFunctions);
//   - a trap discards every write of the frame (WasmContractProcessor.runCall's overlay), which is
//     why `trap()` may simply prune the path;
//   - caller, deployer and value are host-supplied and not forgeable by the contract.
// Storage is modelled LAZILY: a cell springs into existence, with an arbitrary initial value, the
// first time the contract touches its key. The proofs therefore quantify over EVERY initial
// storage, of any size — not over a bounded number of accounts.

mod token_model;

const ADDR: usize = 25;
const KEY_MAX: usize = 1 + 2 * ADDR;
/// Distinct storage keys one call may touch. The model asserts the bound, so it is proved too.
const MAX_CELLS: usize = 3;

/// A 25-byte address packed into two words, so that comparing two of them is two bit-vector
/// equalities for the solver instead of a 25-iteration byte loop. Injective: no information lost.
type Packed = (u128, u128);

fn pack(a: &[u8; ADDR]) -> Packed {
    let mut lo = [0u8; 16];
    let mut hi = [0u8; 16];
    lo.copy_from_slice(&a[0..16]);
    hi[0..9].copy_from_slice(&a[16..25]);
    (u128::from_le_bytes(lo), u128::from_le_bytes(hi))
}

const FLAG: u8 = 0;
const BALANCE: u8 = 1;
const ALLOWANCE: u8 = 2;

/// One storage slot the call touched: its key (kind, and the one or two addresses it names), its
/// value before the call, and its value now. An absent amount reads as zero, as the contract's
/// own `read_u64` defines it.
#[derive(Clone, Copy)]
struct Cell {
    kind: u8,
    a: Packed,
    b: Packed,
    was_present: bool,
    was: u64,
    present: bool,
    now: u64,
}

const EMPTY: Cell = Cell {
    kind: 0, a: (0, 0), b: (0, 0), was_present: false, was: 0, present: false, now: 0,
};

struct Model {
    cells: [Cell; MAX_CELLS],
    used: usize,
    /// Whether the init flag (key [0]) was set before the call.
    initialised: bool,
    caller: [u8; ADDR],
    deployer: [u8; ADDR],
    value: i64,
    input: [u8; 96],
    input_len: i32,
}

static mut M: Model = Model {
    cells: [EMPTY; MAX_CELLS], used: 0, initialised: false,
    caller: [0; ADDR], deployer: [0; ADDR], value: 0, input: [0; 96], input_len: 0,
};

fn m() -> &'static mut Model {
    unsafe { &mut *core::ptr::addr_of_mut!(M) }
}

/// A WASM trap. The node discards the frame's overlay, so no write of this call survives: the
/// path contributes no reachable post-state and is pruned.
pub fn trap() -> ! {
    kani::assume(false);
    loop {}
}

/// The cell for a key, created on first touch with an arbitrary well-formed initial value.
unsafe fn cell(key_ptr: *const u8, key_len: i32) -> &'static mut Cell {
    let model = m();
    let klen = key_len as usize;
    // Storage layout: the contract only ever addresses these three key shapes.
    assert!(klen == 1 || klen == 1 + ADDR || klen == KEY_MAX, "unexpected key length");
    let kind = *key_ptr;
    assert!(
        (klen == 1 && kind == FLAG) || (klen == 1 + ADDR && kind == BALANCE)
            || (klen == KEY_MAX && kind == ALLOWANCE),
        "unexpected key shape"
    );
    let mut a = [0u8; ADDR];
    let mut b = [0u8; ADDR];
    if klen >= 1 + ADDR {
        core::ptr::copy_nonoverlapping(key_ptr.add(1), a.as_mut_ptr(), ADDR);
    }
    if klen == KEY_MAX {
        core::ptr::copy_nonoverlapping(key_ptr.add(1 + ADDR), b.as_mut_ptr(), ADDR);
    }
    let (a, b) = (pack(&a), pack(&b));

    let mut i = 0;
    while i < model.used {
        let c = &model.cells[i];
        if c.kind == kind && c.a == a && c.b == b {
            return &mut model.cells[i];
        }
        i += 1;
    }
    assert!(model.used < MAX_CELLS, "a call touched more distinct keys than the model tracks");

    // First touch: draw the pre-state. The assumptions are the storage well-formedness invariant,
    // which every write re-establishes (see host_storage_write): the flag holds one byte, an
    // amount holds eight, and before init nobody holds anything.
    let was_present: bool = kani::any();
    let was: u64 = kani::any();
    if kind == FLAG {
        kani::assume(was_present == model.initialised);
    }
    if kind == BALANCE && !model.initialised {
        kani::assume(!was_present || was == 0);
    }
    model.cells[model.used] = Cell { kind, a, b, was_present, was, present: was_present, now: was };
    model.used += 1;
    &mut model.cells[model.used - 1]
}

pub unsafe extern "C" fn host_storage_read(key_ptr: *const u8, key_len: i32, out_ptr: *mut u8, out_cap: i32) -> i32 {
    let c = cell(key_ptr, key_len);
    if !c.present {
        return -1;
    }
    if c.kind == FLAG {
        if out_cap >= 1 { *out_ptr = c.now as u8; }
        return 1;
    }
    // The contract always offers the full eight bytes for an amount; the model insists on it
    // rather than modelling a partial copy nobody performs.
    assert!(out_cap == 8, "amount read into a buffer that is not 8 bytes");
    core::ptr::copy_nonoverlapping(c.now.to_le_bytes().as_ptr(), out_ptr, 8);
    8
}

pub unsafe extern "C" fn host_storage_write(key_ptr: *const u8, key_len: i32, val_ptr: *const u8, val_len: i32) {
    let c = cell(key_ptr, key_len);
    c.present = true;
    if c.kind == FLAG {
        assert!(val_len == 1, "ill-formed flag");
        c.now = *val_ptr as u64;
    } else {
        assert!(val_len == 8, "ill-formed amount");
        let mut v = [0u8; 8];
        core::ptr::copy_nonoverlapping(val_ptr, v.as_mut_ptr(), 8);
        c.now = u64::from_le_bytes(v);
    }
}

pub unsafe extern "C" fn host_set_output(_ptr: *const u8, _len: i32) {}

pub unsafe extern "C" fn host_emit_log(_tp: *const u8, _tl: i32, _dp: *const u8, _dl: i32) {}

pub unsafe extern "C" fn host_get_caller(out_ptr: *mut u8, out_cap: i32) -> i32 {
    assert!(out_cap == ADDR as i32);
    core::ptr::copy_nonoverlapping(m().caller.as_ptr(), out_ptr, ADDR);
    ADDR as i32
}

pub unsafe extern "C" fn host_get_deployer(out_ptr: *mut u8, out_cap: i32) -> i32 {
    assert!(out_cap == ADDR as i32);
    core::ptr::copy_nonoverlapping(m().deployer.as_ptr(), out_ptr, ADDR);
    ADDR as i32
}

pub unsafe extern "C" fn host_get_value() -> i64 {
    m().value
}

pub unsafe extern "C" fn host_get_input(out_ptr: *mut u8, out_cap: i32) -> i32 {
    // Bytes past the end of the input are zero in the model (see arbitrary_call), exactly what
    // the contract's zero-initialised buffer holds there — so a full copy is a faithful one.
    assert!(out_cap == 96);
    core::ptr::copy_nonoverlapping(m().input.as_ptr(), out_ptr, 96);
    m().input_len
}

// ---- reading the model back ----

fn was(c: &Cell) -> u128 { if c.was_present { c.was as u128 } else { 0 } }
fn now(c: &Cell) -> u128 { if c.present { c.now as u128 } else { 0 } }

fn le64(buf: &[u8; 96], off: usize) -> u64 {
    let mut b = [0u8; 8];
    b.copy_from_slice(&buf[off..off + 8]);
    u64::from_le_bytes(b)
}

/// (sum of balances before, sum of balances after), over every key the call touched. Untouched
/// balances are unchanged by construction, so the difference IS the change in total supply.
fn supply() -> (u128, u128) {
    let model = m();
    let (mut before, mut after) = (0u128, 0u128);
    let mut i = 0;
    while i < model.used {
        let c = &model.cells[i];
        if c.kind == BALANCE {
            before += was(c);
            after += now(c);
        }
        i += 1;
    }
    (before, after)
}

/// Which entry point the call takes. Splitting the proof per selector keeps each solver query
/// small; the six classes together cover every possible input, the empty one included.
#[derive(Clone, Copy, PartialEq)]
enum Sel { Is(u8), Other }

/// Any caller, any deployer, any attached value, any input of any length, any prior storage.
fn arbitrary_call(initialised: bool, sel: Sel) {
    let model = m();
    model.initialised = initialised;
    model.caller = kani::any();
    model.deployer = kani::any();
    model.value = kani::any();
    model.input = kani::any();
    model.input_len = kani::any();
    kani::assume(model.value >= 0);
    kani::assume(model.input_len >= 0);
    let mut i = 0;
    while i < 96 {
        if (i as i32) >= model.input_len {
            kani::assume(model.input[i] == 0);
        }
        i += 1;
    }
    match sel {
        Sel::Is(k) => kani::assume(model.input_len >= 1 && model.input[0] == k),
        Sel::Other => kani::assume(model.input_len == 0 || model.input[0] > 4),
    }
    token_model::call();
    // Reached only when the call did not trap.
}

/// P1 — conservation. Once initialised, no call of any kind changes the total supply.
fn p1_supply_is_conserved(sel: Sel) {
    arbitrary_call(true, sel);
    let (before, after) = supply();
    assert!(before == after, "total supply changed");
}

/// P2 — emission bound. Before initialisation the supply is zero and only the deployer's `init`
/// can change that; it mints exactly the requested amount, to the deployer, and closes init.
fn p2_only_deployer_mints_once(sel: Sel) {
    arbitrary_call(false, sel);
    let model = m();
    let (before, after) = supply();
    assert!(before == 0);
    if after != 0 {
        assert!(model.input[0] == 0, "minted outside init");
        assert!(model.caller == model.deployer, "minted by a non-deployer");
        assert!(after == le64(&model.input, 1) as u128, "minted a different amount");
        let caller = pack(&model.caller);
        let mut flag_set = false;
        let mut i = 0;
        while i < model.used {
            let c = &model.cells[i];
            if c.kind == FLAG { flag_set = c.present; }
            if c.kind == BALANCE && was(c) != now(c) {
                assert!(c.a == caller, "minted to a third party");
            }
            i += 1;
        }
        assert!(flag_set, "minted without closing init");
    }
}

/// P3 — permissions. A balance only goes down for its owner, or for a spender holding an
/// allowance that is debited by exactly that amount. An allowance only changes by its owner's
/// `approve` or by its spender's own spending.
fn p3_debits_are_authorised(sel: Sel) {
    arbitrary_call(true, sel);
    let model = m();
    let caller = pack(&model.caller);
    let mut i = 0;
    while i < model.used {
        let c = &model.cells[i];
        if c.kind == BALANCE && now(c) < was(c) && c.a != caller {
            // Not the owner: must be transfer_from, with the (owner, caller) allowance debited.
            let debit = was(c) - now(c);
            let mut authorised = false;
            let mut j = 0;
            while j < model.used {
                let al = &model.cells[j];
                if al.kind == ALLOWANCE && al.a == c.a && al.b == caller {
                    authorised = was(al) >= debit && now(al) == was(al) - debit;
                }
                j += 1;
            }
            assert!(authorised, "debit without a matching allowance");
        }
        if c.kind == ALLOWANCE && was(c) != now(c) {
            let by_owner = c.a == caller && sel == Sel::Is(3);
            let by_spender = c.b == caller && sel == Sel::Is(4) && now(c) < was(c);
            assert!(by_owner || by_spender, "allowance changed by a stranger");
        }
        i += 1;
    }
}

/// P4 — non-payable. A call carrying native value never completes, so no coin can be stranded.
fn p4_rejects_attached_value(sel: Sel) {
    arbitrary_call(kani::any(), sel);
    assert!(m().value == 0, "completed with value attached");
}

/// Non-vacuity: pruning the trapped paths must not have emptied the proofs above. Every cover
/// below must be reported SATISFIED. First, each entry point has an execution that completes.
fn reachable_completes(sel: Sel) {
    arbitrary_call(kani::any(), sel);
    kani::cover!(true, "the call completes");
}

/// Second, the three entry points that move tokens have an execution that really does: a mint,
/// a transfer, an allowance spend.
fn reachable_moves_tokens(sel: Sel) {
    arbitrary_call(kani::any(), sel);
    let model = m();
    let mut moved = false;
    let mut i = 0;
    while i < model.used {
        if model.cells[i].kind == BALANCE && was(&model.cells[i]) != now(&model.cells[i]) { moved = true; }
        i += 1;
    }
    kani::cover!(moved, "tokens moved");
}

/// Declares one proof harness per (property, selector class), each with the eight host imports
/// of the contract replaced by the model above.
macro_rules! harnesses {
    ($($module:ident => $sel:expr $(, $extra:ident)?;)*) => { $(
        mod $module {
            use super::*;
            harnesses!(@one p1_supply_is_conserved, $sel);
            harnesses!(@one p2_only_deployer_mints_once, $sel);
            harnesses!(@one p3_debits_are_authorised, $sel);
            harnesses!(@one p4_rejects_attached_value, $sel);
            harnesses!(@one reachable_completes, $sel);
            $(harnesses!(@one $extra, $sel);)?
        }
    )* };
    (@one $property:ident, $sel:expr) => {
        #[kani::proof]
        #[kani::unwind(98)]
        #[kani::stub(token_model::storage_read, host_storage_read)]
        #[kani::stub(token_model::storage_write, host_storage_write)]
        #[kani::stub(token_model::set_output, host_set_output)]
        #[kani::stub(token_model::emit_log, host_emit_log)]
        #[kani::stub(token_model::get_caller, host_get_caller)]
        #[kani::stub(token_model::get_deployer, host_get_deployer)]
        #[kani::stub(token_model::get_value, host_get_value)]
        #[kani::stub(token_model::get_input, host_get_input)]
        fn $property() { super::$property($sel) }
    };
}

harnesses! {
    init => Sel::Is(0), reachable_moves_tokens;
    transfer => Sel::Is(1), reachable_moves_tokens;
    balance_of => Sel::Is(2);
    approve => Sel::Is(3);
    transfer_from => Sel::Is(4), reachable_moves_tokens;
    other => Sel::Other;
}
