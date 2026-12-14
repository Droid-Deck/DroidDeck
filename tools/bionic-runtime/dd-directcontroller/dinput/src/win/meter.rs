//! DD_DIRECTCONTROLLER_MEASURE=1, the runtime half (crate::measure has the counting): one window for
//! the whole process behind a short lock (no file I/O or logging under it, so a game thread only adds
//! to counters), summed up by the background thread every 10 s and at once on a mode switch or a
//! change of sources. Windows in which nothing happened write no line.

use core::sync::atomic::{AtomicBool, AtomicU32, Ordering};

use super::ffi::*;
use super::rt::{Lock, Text};
use crate::measure::{Target, Window, WINDOW_MS};

struct Meter {
    w: Window,
    start_ms: u64,
    direct: bool,
    targets: [Target; 4],
}

static M: Lock<Meter> = Lock::new(Meter { w: Window::EMPTY, start_ms: 0, direct: true, targets: [Target { id: None, t0_us: 0, delivered: false }; 4] });
static STARTED: AtomicBool = AtomicBool::new(false);
static DIFF_LOGS: AtomicU32 = AtomicU32::new(0);
static REST_LOGS: AtomicU32 = AtomicU32::new(0);

pub fn on() -> bool {
    super::sources::measure_on()
}

/// Unix microseconds (the clock the ring writers stamp their events with).
pub fn now_us() -> i64 {
    let mut ft = 0u64;
    unsafe { GetSystemTimePreciseAsFileTime(&mut ft) };
    crate::measure::filetime_to_unix_us(ft)
}

fn now_ms() -> u64 {
    unsafe { GetTickCount64() }
}

/// A new window from now in this mode.
pub fn start(direct: bool) {
    if !on() {
        return;
    }
    let mut m = M.lock();
    m.w = Window::EMPTY;
    m.start_ms = now_ms();
    m.direct = direct;
    if !STARTED.swap(true, Ordering::AcqRel) {
        drop(m);
        log!("measure on: GetDeviceState answers against the ring snapshot (axes within 1/4096 of their range, buttons and POVs exact), a summary every 10 s");
    }
}

/// One GetDeviceState answer for pad `pad` from ring `src` (sources::Src::token; see
/// crate::measure::Target::answer).
pub fn answer(pad: usize, src: u32, id: (u32, u32), ts: Option<i64>, matches: bool) {
    let now = now_us();
    let mut m = M.lock();
    let Meter { w, targets, .. } = &mut *m;
    if let Some(t) = targets.get_mut(pad) {
        t.answer(w, src, id, ts, now, matches);
    }
}

/// One at-rest comparison of Wine's own state with the snapshot.
pub fn rest(agree: bool) {
    let mut m = M.lock();
    m.w.checks += 1;
    if agree {
        m.w.agree += 1;
    }
}

/// True for the first three Wine-path differences of the process worth a log line.
pub fn diff_log() -> bool {
    DIFF_LOGS.fetch_add(1, Ordering::Relaxed) < 3
}

/// True for the first three at-rest disagreements of the process.
pub fn rest_log() -> bool {
    REST_LOGS.fetch_add(1, Ordering::Relaxed) < 3
}

/// Write the window's line (if anything happened) and start a new one in the same mode.
pub fn flush(_why: &str) {
    if !on() || !STARTED.load(Ordering::Acquire) {
        return;
    }
    let (w, ms, direct) = {
        let mut m = M.lock();
        let w = m.w;
        let ms = now_ms().saturating_sub(m.start_ms);
        m.w = Window::EMPTY;
        m.start_ms = now_ms();
        (w, ms, m.direct)
    };
    if w.is_empty() {
        return;
    }
    let mut t = Text::<400>::new();
    w.summary(ms, direct, &mut t);
    log!("{}", t);
}

/// The background thread, every 250 ms: the 10 s summary when due.
pub fn tick() {
    if !STARTED.load(Ordering::Acquire) {
        return;
    }
    let due = now_ms().saturating_sub(M.lock().start_ms) >= WINDOW_MS;
    if due {
        flush("window");
    }
}
