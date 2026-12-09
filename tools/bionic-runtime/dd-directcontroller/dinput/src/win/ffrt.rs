//! Based on Bannerlator's BANNERIN-DInput (The412Banner/Bannerlator, GPL-3.0).
//!
//! DirectInput force feedback, runtime half: the effect engine (crate::ff) in this process, ticked
//! by one thread, which hands each pad's mixed motor levels to Wine's own xinput: the renamed copy of
//! Wine's xinput1_4 launch.sh puts in system32 / syswow64 as dd-directcontroller-wine-xinput.dll
//! (pad n = XInput user n), so rumble takes DroidDeck's usual path (winebus, fakeinput, the app's
//! vibration). One engine behind a short lock; the thread ticks only while something plays (idle: it
//! waits for a kick with no timeout) and calls XInputSetState with no lock held: Wine's holds its own
//! lock across a synchronous output report, so it is never called from a game thread. The engine's
//! output policy applies (a change of SEND_STEP or more, at most one non-zero update per
//! SEND_GAP_NS while the motors run, a start from off at once, a refresh every REFRESH_NS while they
//! run with one motor a step off so Wine's xinput writes it, a stop at once); failures are logged at
//! most once per FAIL_LOG_NS.

use core::sync::atomic::Ordering::{AcqRel, Acquire, Relaxed, Release};
use core::sync::atomic::{AtomicI64, AtomicU32, AtomicU64, AtomicUsize};

use crate::ff::{self, Datagram, Engine, FfEffect};

use super::ffi::*;
use super::rt::Lock;

pub const WINE_XINPUT: &str = "dd-directcontroller-wine-xinput.dll";

static ENGINE: Lock<Engine> = Lock::new(Engine::new());
/// 0 = no thread, 1 = running, 2 = start failed (retried after `RETRY_AT`, by the next API call or
/// the background thread's `retry`), 3 = starting.
static THREAD: AtomicU32 = AtomicU32::new(0);
static RETRY_AT: AtomicU64 = AtomicU64::new(0);
/// The ticker's auto-reset kick event: made once (by the one starter, state 3) and kept for the
/// process, also across failed starts; 0 until then (a kick before it has nothing to wake).
static KICK: AtomicUsize = AtomicUsize::new(0);
/// Wine's XInputSetState (0 = not loaded yet, 1 = not available).
static SET_STATE: AtomicUsize = AtomicUsize::new(0);
static FAILURES: AtomicU64 = AtomicU64::new(0);
static FAIL_LOGGED: AtomicU64 = AtomicU64::new(0);
static QPF: AtomicI64 = AtomicI64::new(0);

type SetStateFn = unsafe extern "system" fn(u32, *mut XINPUT_VIBRATION) -> u32;

/// A monotonic clock in nanoseconds (QueryPerformanceCounter).
pub fn mono_ns() -> u64 {
    let mut f = QPF.load(Relaxed);
    if f <= 0 {
        unsafe { QueryPerformanceFrequency(&mut f) };
        if f <= 0 {
            return unsafe { GetTickCount64() }.saturating_mul(1_000_000);
        }
        QPF.store(f, Relaxed);
    }
    let mut c = 0i64;
    unsafe { QueryPerformanceCounter(&mut c) };
    // in 64 bits (a 128-bit division pulls compiler-builtins code the ARM64X native view cannot link)
    let (c, f) = (c.max(0) as u64, f as u64);
    (c / f).saturating_mul(1_000_000_000).saturating_add((c % f).saturating_mul(1_000_000_000) / f)
}

fn ensure_thread() {
    match THREAD.load(Acquire) {
        1 | 3 => return,
        2 if mono_ns() < RETRY_AT.load(Relaxed) => return,
        _ => {}
    }
    let cur = THREAD.load(Acquire);
    if (cur == 0 || cur == 2) && THREAD.compare_exchange(cur, 3, AcqRel, Acquire).is_err() {
        return;
    }
    if cur != 0 && cur != 2 {
        return;
    }
    unsafe {
        // Pin this DLL: the ticker runs our code until the process ends, so it must never be unloaded.
        let mut m: HMODULE = core::ptr::null_mut();
        GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_PIN | GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS, ensure_thread as *const u16, &mut m);
        if KICK.load(Acquire) == 0 {
            let ev = CreateEventA(core::ptr::null_mut(), 0, 0, core::ptr::null());
            if !ev.is_null() {
                KICK.store(ev as usize, Release);
            }
        }
        let h = if KICK.load(Acquire) == 0 {
            core::ptr::null_mut()
        } else {
            CreateThread(core::ptr::null_mut(), 0, ticker, core::ptr::null_mut(), 0, core::ptr::null_mut())
        };
        if h.is_null() {
            RETRY_AT.store(mono_ns().wrapping_add(1_000_000_000), Relaxed);
            THREAD.store(2, Release);
            crate::log!("force feedback: no engine thread (retried in 1 s, also without a game call); effects are stored and play once it runs");
            return;
        }
        CloseHandle(h);
    }
    THREAD.store(1, Release);
}

fn kick() {
    let ev = KICK.load(Acquire);
    if ev != 0 {
        unsafe { SetEvent(ev as HANDLE) };
    }
}

fn api<R>(f: impl FnOnce(&mut Engine) -> R) -> R {
    ensure_thread();
    let (r, k) = {
        let mut en = ENGINE.lock();
        let r = f(&mut en);
        (r, en.wants_kick())
    };
    if k {
        kick();
    }
    r
}

/// Stores (or updates, `e.id` >= 0) an effect on pad `slot` for `owner`; `e.id` is set on success.
pub fn upload(slot: usize, owner: u32, e: &mut FfEffect) -> Result<(), i32> {
    api(|en| en.upload(slot, owner, e, true))
}

pub fn erase(slot: usize, id: i32) -> Result<(), i32> {
    api(|en| en.erase(slot, id))
}

/// Plays effect `id` `n` times (0 stops it).
pub fn play(slot: usize, id: i32, n: i32) -> Result<(), i32> {
    let now = mono_ns();
    api(|en| en.play(slot, id, n, now))
}

/// The pad's gain, 0..0xFFFF.
pub fn set_gain(slot: usize, gain: u16) -> Result<(), i32> {
    api(|en| en.set_gain(slot, gain))
}

/// Stops and erases every effect `owner` stored on `slot`.
pub fn detach(slot: usize, owner: u32) {
    api(|en| en.detach(slot, owner));
}

/// Starts the engine thread now (outside any lock of the caller's), so later calls find it running.
pub fn start() {
    ensure_thread();
}

/// The background thread, every 250 ms: a failed start is tried again once due, so effects accepted
/// meanwhile play without waiting for another game call (the thread's first tick plays them).
pub fn retry() {
    if THREAD.load(Acquire) == 2 {
        ensure_thread();
    }
}

/// The engine plays effect `id` right now (also during its replay delay).
pub fn playing(slot: usize, id: i32) -> bool {
    let Ok(i) = usize::try_from(id) else { return false };
    let now = mono_ns();
    ENGINE.lock().value(slot, i, now).is_some()
}

/// Effects stored on `slot` (every owner in this process).
pub fn effects(slot: usize) -> usize {
    ENGINE.lock().effects(slot)
}

/// 1 if the file at `path` is one of the dd-directcontroller DLLs (their marker), not Wine's.
fn file_is_ours(path: &[WCHAR]) -> bool {
    let f = unsafe {
        CreateFileW(path.as_ptr(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, core::ptr::null_mut(), OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, core::ptr::null_mut())
    };
    if f == INVALID_HANDLE_VALUE {
        return false;
    }
    const MARKER: &[u8] = b"dd-directcontroller";
    let mut buf = alloc::vec![0u8; 65536 + MARKER.len()];
    let mut keep = 0usize;
    let mut found = false;
    loop {
        let mut got = 0u32;
        let ok = unsafe { ReadFile(f, buf.as_mut_ptr().add(keep) as *mut core::ffi::c_void, 65536, &mut got, core::ptr::null_mut()) };
        if ok == 0 || got == 0 {
            break;
        }
        let n = keep + got as usize;
        if buf[..n].windows(MARKER.len()).any(|w| w == MARKER) {
            found = true;
            break;
        }
        keep = (MARKER.len() - 1).min(n);
        buf.copy_within(n - keep..n, 0);
    }
    unsafe { CloseHandle(f) };
    found
}

/// Wine's XInputSetState from its renamed xinput1_4 (loaded once, by the ticker: never in DllMain).
fn set_state_fn() -> Option<SetStateFn> {
    let f = SET_STATE.load(Acquire);
    if f > 1 {
        return Some(unsafe { core::mem::transmute::<usize, SetStateFn>(f) });
    }
    if f == 1 {
        return None;
    }
    let name: alloc::vec::Vec<u16> = WINE_XINPUT.encode_utf16().chain(core::iter::once(0)).collect();
    let m = unsafe { LoadLibraryExW(name.as_ptr(), core::ptr::null_mut(), LOAD_LIBRARY_SEARCH_SYSTEM32) };
    if m.is_null() {
        crate::log!("force feedback: {} does not load from system32 (error {}): effects play, but no motor turns", WINE_XINPUT, unsafe { GetLastError() });
        SET_STATE.store(1, Release);
        return None;
    }
    let mut path = [0u16; MAX_PATH];
    let n = (unsafe { GetModuleFileNameW(m, path.as_mut_ptr(), MAX_PATH as u32) } as usize).min(MAX_PATH - 1);
    if n > 0 && file_is_ours(&path[..n + 1]) {
        crate::log!("force feedback: {} is one of our own DLLs, not Wine's xinput: no motor turns", super::rt::W(&path[..n]));
        unsafe { FreeLibrary(m) };
        SET_STATE.store(1, Release);
        return None;
    }
    // Wine's xinput sets itself up (its update thread, the pad list, a desktop process for a program
    // without one) on its first call, not when it loads: one state read per pad does that here, on the
    // ticker, before the first effect.
    let g = unsafe { GetProcAddress(m, b"XInputGetState\0".as_ptr()) };
    if !g.is_null() {
        let get: unsafe extern "system" fn(u32, *mut u8) -> u32 = unsafe { core::mem::transmute(g) };
        let mut st = [0u8; 16];
        for pad in 0..4u32 {
            unsafe { get(pad, st.as_mut_ptr()) };
        }
    }
    let p = unsafe { GetProcAddress(m, b"XInputSetState\0".as_ptr()) };
    if p.is_null() {
        crate::log!("force feedback: {} has no XInputSetState: no motor turns", super::rt::W(&path[..n]));
        SET_STATE.store(1, Release);
        return None;
    }
    crate::log!("force feedback: motor levels go to Wine's xinput {}", super::rt::W(&path[..n]));
    SET_STATE.store(p as usize, Release);
    Some(unsafe { core::mem::transmute::<*mut core::ffi::c_void, SetStateFn>(p) })
}

unsafe extern "system" fn ticker(_arg: *mut core::ffi::c_void) -> u32 {
    // Loading Wine's xinput takes ~0.4 s: done now, when a pad with our force feedback is wrapped, so
    // the first effect plays at once.
    let _ = set_state_fn();
    loop {
        let now = mono_ns();
        let wake = ff::pump(&mut |f| f(&mut ENGINE.lock()), now, &mut |d| match send(d) {
            Ok(()) => true,
            Err(e) => {
                note_failure(d, e, now);
                false
            }
        });
        // Idle: no timeout, the next API call that matters kicks (an auto-reset event: a kick that
        // lands between the tick and the wait makes the wait return at once).
        let ms = match wake {
            None => INFINITE,
            Some(w) => {
                let ns = w.saturating_sub(mono_ns()).max(100_000);
                (ns.div_ceil(1_000_000)).min(u64::from(INFINITE - 1)) as u32
            }
        };
        WaitForSingleObject(KICK.load(Acquire) as HANDLE, ms);
    }
}

/// The pad's motors -> Wine's XInputSetState(pad, {low = strong, high = weak}).
fn send(d: &Datagram) -> Result<(), u32> {
    let Some(f) = set_state_fn() else { return Err(u32::MAX) };
    let mut v = XINPUT_VIBRATION { wLeftMotorSpeed: d.strong, wRightMotorSpeed: d.weak };
    match unsafe { f(d.slot as u32, &mut v) } {
        0 => Ok(()),
        e => Err(e),
    }
}

fn note_failure(d: &Datagram, err: u32, now: u64) {
    if err == u32::MAX {
        return; // no Wine xinput: said once when loading
    }
    let n = FAILURES.fetch_add(1, Relaxed) + 1;
    let last = FAIL_LOGGED.load(Relaxed);
    if n != 1 && now.saturating_sub(last) < ff::FAIL_LOG_NS {
        return;
    }
    FAIL_LOGGED.store(now, Relaxed);
    crate::log!(
        "force feedback: Wine's XInputSetState for pad {} (low {}, high {}) returned {} ({} failure(s) so far; 1167 = no such pad in Wine's xinput)",
        d.slot,
        d.strong,
        d.weak,
        err,
        n
    );
}
