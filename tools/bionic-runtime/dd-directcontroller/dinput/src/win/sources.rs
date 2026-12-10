//! The pad sources, the mode file and the background thread.
//!
//! SOURCES (crate::ring::select_for, the same rule as the XInput DLL; pad = XInput user = DirectInput
//! pad 0..3): Steam's virtual pads when there are any, else the app rings; DD_DIRECTCONTROLLER_SOURCE
//! steam = Steam's virtual pads only (with FAKE_EVDEV_DIR), droiddeck = the app rings only.
//! * Steam: "<FAKE_EVDEV_DIR>/.uinput-event<K>", K 16..63 ascending, is one while the file holds a
//!   version-2 ring and a gamepad UinputDescription and fakeinput's node "<FAKE_EVDEV_DIR>/event<K>"
//!   exists; the first four are pads 0..3.
//! * App: FAKE_EVDEV_MEMFD_PATHS slot n is pad n while its ring is valid and "<FAKE_EVDEV_DIR>/event<n>"
//!   exists (no FAKE_EVDEV_DIR: not checked).
//! Files are mapped read-only (Wine maps read-only file views MAP_SHARED: every publish is visible at
//! once) through the first DOS path form that works (kernel32's wine_get_dos_file_name, "\\?\unix\...",
//! "Z:\..."). The sources are worked out once on first use and then at most once a second on the
//! background thread; a game thread only reads the table. A changed set is logged.
//!
//! MODE: DD_DIRECTCONTROLLER_CONTROL names a mode file (unix path) whose first byte is '1' (direct)
//! or '0' (every call to Wine's DirectInput); the background thread reads it every 250 ms. Without the
//! file the mode stays as it is (direct at start). The same thread also checks, every 250 ms, the
//! exclusive acquisition of devices whose effects play, and retries a failed start of the effect
//! engine's thread.
//!
//! DD_DIRECTCONTROLLER_PATHMODE   auto (default) | wine | unix | z
//! DD_DIRECTCONTROLLER_SOURCE     auto (default) | steam | droiddeck (as the XInput DLL)
//! DD_DIRECTCONTROLLER_MEASURE=1  the measurement (crate::measure, win/meter.rs)
//! DD_DIRECTCONTROLLER_DINPUT_FF  0 = no force feedback from this DLL

use alloc::vec::Vec;
use core::ffi::c_void;
use core::fmt::Write;
use core::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicUsize, Ordering};

use super::ffi::*;
use super::rt::{env, env_is, Lock, Text, W};
use crate::mapping::{Sources, SrcId};
use crate::pad::{Ranges, ABS_CNT};
use crate::ring::{self, Kind, Snap, SourcePref, View};

pub const PADS: usize = 4;
const RECHECK_MS: u64 = 1000;
const CTL_POLL_MS: u32 = 250;

#[derive(Clone, Copy, PartialEq, Eq)]
enum PathMode {
    Auto,
    Wine,
    Unix,
    Z,
}

/// What a reader gets for a pad: valid while the pad's lock is held.
#[derive(Clone, Copy)]
pub struct Src {
    pub kind: Kind,
    pub view: View,
    pub ranges: Ranges,
    /// Different for every opened file (a reader's cursors start over when it changes).
    pub token: u32,
}

struct PadSlot {
    src: Option<Src>,
    last: Option<Snap>,
}

static PAD0: Lock<PadSlot> = Lock::new(PadSlot { src: None, last: None });
static PAD1: Lock<PadSlot> = Lock::new(PadSlot { src: None, last: None });
static PAD2: Lock<PadSlot> = Lock::new(PadSlot { src: None, last: None });
static PAD3: Lock<PadSlot> = Lock::new(PadSlot { src: None, last: None });

fn pad_lock(i: usize) -> Option<&'static Lock<PadSlot>> {
    match i {
        0 => Some(&PAD0),
        1 => Some(&PAD1),
        2 => Some(&PAD2),
        3 => Some(&PAD3),
        _ => None,
    }
}

/// An open ring file (owned by the evaluation state; the pad table holds copies of its view).
struct Mapped {
    base: *const c_void,
    view: View,
    gen: u32,
    token: u32,
    ranges: Ranges,
    name: Text<96>,
}

unsafe impl Send for Mapped {}

impl Mapped {
    fn unmap(self) {
        unsafe { UnmapViewOfFile(self.base) };
    }
}

struct Eval {
    app_paths: [Option<Vec<u8>>; PADS],
    dir: Option<Vec<u8>>,
    pref: SourcePref,
    app: [Option<Mapped>; PADS],
    app_logged: [u8; PADS],
    steam: Vec<(u32, Mapped)>,
    /// The kinds in the table, per pad.
    table: [Option<Kind>; PADS],
    /// The source identities in the table (kind, file token), per pad.
    ids: [Option<SrcId>; PADS],
}

static EVAL: Lock<Option<Eval>> = Lock::new(None);
static INIT: AtomicU32 = AtomicU32::new(0); // 0 not yet, 1 running, 2 done
static PATHMODE: AtomicU32 = AtomicU32::new(0);
static WINE_DOS: AtomicUsize = AtomicUsize::new(0);
static TOKEN: AtomicU32 = AtomicU32::new(1);
/// The table as device resolution reads it: the pads and their source identities, published together
/// (one read gives the pad a device is and the identity to bind it to).
static SET: Lock<Sources> = Lock::new(Sources { steam: false, n: 0, pads: [0; 4], ids: [None; 4] });
static SET_GEN: AtomicU32 = AtomicU32::new(0);
static LAST_EVAL: AtomicU64 = AtomicU64::new(0);

pub const MODE_DIRECT: u32 = 1;
pub const MODE_FORWARD: u32 = 2;
static MODE: AtomicU32 = AtomicU32::new(MODE_DIRECT);
static CTL: Lock<Option<Vec<u8>>> = Lock::new(None);
static WATCHING: AtomicBool = AtomicBool::new(false);
static MEASURE: AtomicBool = AtomicBool::new(false);
static FF_ON: AtomicBool = AtomicBool::new(true);

type WineDos = unsafe extern "C" fn(*const u8) -> *mut WCHAR;

fn pathmode() -> PathMode {
    match PATHMODE.load(Ordering::Relaxed) {
        1 => PathMode::Wine,
        2 => PathMode::Unix,
        3 => PathMode::Z,
        _ => PathMode::Auto,
    }
}

fn utf16_to_utf8(w: &[WCHAR]) -> Vec<u8> {
    let n = unsafe { WideCharToMultiByte(CP_UTF8, 0, w.as_ptr(), w.len() as i32, core::ptr::null_mut(), 0, core::ptr::null(), core::ptr::null_mut()) };
    if n <= 0 {
        return Vec::new();
    }
    let mut v = alloc::vec![0u8; n as usize];
    unsafe { WideCharToMultiByte(CP_UTF8, 0, w.as_ptr(), w.len() as i32, v.as_mut_ptr(), n, core::ptr::null(), core::ptr::null_mut()) };
    v
}

/// `prefix` + the unix path with '/' turned into '\', NUL-terminated.
fn dos_prefixed(u: &[u8], prefix: &str) -> Option<Vec<WCHAR>> {
    let n = unsafe { MultiByteToWideChar(CP_UTF8, 0, u.as_ptr(), u.len() as i32, core::ptr::null_mut(), 0) };
    if n <= 0 {
        return None;
    }
    let mut v: Vec<WCHAR> = prefix.encode_utf16().collect();
    let start = v.len();
    v.resize(start + n as usize, 0);
    unsafe { MultiByteToWideChar(CP_UTF8, 0, u.as_ptr(), u.len() as i32, v.as_mut_ptr().add(start), n) };
    for c in v[start..].iter_mut() {
        if *c == b'/' as u16 {
            *c = b'\\' as u16;
        }
    }
    v.push(0);
    Some(v)
}

fn dos_path(u: &[u8], mode: PathMode) -> Option<Vec<WCHAR>> {
    match mode {
        PathMode::Wine => {
            let f = WINE_DOS.load(Ordering::Relaxed);
            if f == 0 {
                return None;
            }
            let mut c: Vec<u8> = u.to_vec();
            c.push(0);
            let f: WineDos = unsafe { core::mem::transmute(f) };
            let p = unsafe { f(c.as_ptr()) };
            if p.is_null() {
                return None;
            }
            let n = super::rt::wlen(p, 32768);
            let mut v = unsafe { core::slice::from_raw_parts(p, n) }.to_vec();
            v.push(0);
            unsafe { HeapFree(GetProcessHeap(), 0, p as *mut c_void) }; // process-heap memory
            Some(v)
        }
        PathMode::Unix => dos_prefixed(u, "\\\\?\\unix"),
        PathMode::Z => dos_prefixed(u, "Z:"),
        PathMode::Auto => None,
    }
}

const ORDER: [PathMode; 3] = [PathMode::Wine, PathMode::Unix, PathMode::Z];

/// The DOS path forms of a unix path to try, in order.
fn forms(u: &[u8]) -> impl Iterator<Item = Vec<WCHAR>> + '_ {
    let pm = pathmode();
    ORDER.iter().filter(move |m| pm == PathMode::Auto || **m == pm).filter_map(move |m| dos_path(u, *m))
}

fn join(dir: &[u8], name: &str) -> Vec<u8> {
    let mut v = dir.to_vec();
    v.push(b'/');
    v.extend_from_slice(name.as_bytes());
    v
}

/// `dir` + "/" + `name` + the decimal number `n`.
fn join_n(dir: &[u8], name: &str, n: u32) -> Vec<u8> {
    let mut v = join(dir, name);
    let mut d = [0u8; 10];
    let mut i = d.len();
    let mut x = n;
    loop {
        i -= 1;
        d[i] = b'0' + (x % 10) as u8;
        x /= 10;
        if x == 0 {
            break;
        }
    }
    v.extend_from_slice(&d[i..]);
    v
}

/// Whether the unix path names an existing file (any path form).
fn exists(u: &[u8]) -> bool {
    forms(u).any(|p| unsafe { GetFileAttributesW(p.as_ptr()) } != INVALID_FILE_ATTRIBUTES)
}

/// Map `len` bytes of the file read-only: Ok((base, file size)), Err(Some(size)) = there but smaller,
/// Err(None) = could not open or map it.
fn map_file(path: &[WCHAR], len: usize) -> Result<(*const c_void, u64), Option<u64>> {
    unsafe {
        let f = CreateFileW(
            path.as_ptr(),
            GENERIC_READ,
            FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
            core::ptr::null_mut(),
            OPEN_EXISTING,
            FILE_ATTRIBUTE_NORMAL,
            core::ptr::null_mut(),
        );
        if f == INVALID_HANDLE_VALUE {
            return Err(None);
        }
        let mut size = 0i64;
        if GetFileSizeEx(f, &mut size) == 0 {
            CloseHandle(f);
            return Err(None);
        }
        if size < len as i64 {
            CloseHandle(f);
            return Err(Some(size.max(0) as u64));
        }
        let m = CreateFileMappingW(f, core::ptr::null_mut(), PAGE_READONLY, 0, 0, core::ptr::null());
        CloseHandle(f);
        if m.is_null() {
            return Err(None);
        }
        let v = MapViewOfFile(m, FILE_MAP_READ, 0, 0, len);
        CloseHandle(m); // the view keeps the section alive
        if v.is_null() {
            return Err(None);
        }
        Ok((v as *const c_void, size as u64))
    }
}

enum Open {
    Ok(Mapped),
    /// There but not a ring this code reads (why).
    Foreign(&'static str),
    Missing,
}

/// Open an app ring (`slot`'s file) or a Steam virtual pad (`steam`): crate::ring's verdicts on what
/// the file holds.
fn open(u: &[u8], steam: bool) -> Open {
    let len = if steam { ring::UINPUT_FILE_MIN } else { ring::RING_SIZE };
    for p in forms(u) {
        let (base, size) = match map_file(&p, len) {
            Ok(x) => x,
            Err(Some(_)) => return Open::Foreign(if steam { "smaller than a uinput ring file" } else { "smaller than a ring" }),
            Err(None) => continue,
        };
        let view = View(base as *const u8);
        let mut name = Text::<96>::new();
        let mut ranges = Ranges::APP;
        let verdict = if steam {
            let mut d = [0u8; ring::DESC_SIZE];
            for (i, b) in d.iter_mut().enumerate() {
                *b = unsafe { core::ptr::read_volatile((base as *const u8).add(ring::DESC_OFFSET + i)) };
            }
            ring::steam_verdict(size, &view, &d).map(|desc| {
                let mut info = [(0i32, 0i32); ABS_CNT];
                info.copy_from_slice(&desc.absinfo);
                ranges = Ranges::from_absinfo(&desc.absbits, &info);
                let _ = write!(name, "\"{}\" {:04x}:{:04x}", desc.name_str(), desc.vendor, desc.product);
            })
        } else {
            let _ = write!(name, "{}", W(&p[..p.len() - 1]));
            ring::app_verdict(size, &view)
        };
        if let Err(why) = verdict {
            unsafe { UnmapViewOfFile(base) };
            return Open::Foreign(why);
        }
        return Open::Ok(Mapped { base, view, gen: view.generation(), token: TOKEN.fetch_add(1, Ordering::Relaxed), ranges, name });
    }
    Open::Missing
}

/// The ".uinput-event<K>" files in `dir`, ascending.
fn list_steam(dir: &[u8]) -> Vec<u32> {
    let mut out = Vec::new();
    // the directory's DOS path, then the pattern: a '*' in a unix name is not one to convert
    for mut p in forms(dir) {
        p.pop();
        if p.last().is_some_and(|c| *c != b'\\' as u16) {
            p.push(b'\\' as u16);
        }
        p.extend(".uinput-event*".encode_utf16());
        p.push(0);
        let mut fd: WIN32_FIND_DATAW = unsafe { core::mem::zeroed() };
        let h = unsafe { FindFirstFileW(p.as_ptr(), &mut fd) };
        if h == INVALID_HANDLE_VALUE {
            if unsafe { GetLastError() } == ERROR_FILE_NOT_FOUND {
                break; // the directory is there, nothing in it matches
            }
            continue;
        }
        loop {
            let n = super::rt::wlen(fd.cFileName.as_ptr(), fd.cFileName.len());
            if let Some(k) = ring::uinput_number(&fd.cFileName[..n]) {
                if fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY == 0 && !out.contains(&k) {
                    out.push(k);
                }
            }
            if unsafe { FindNextFileW(h, &mut fd) } == 0 {
                break;
            }
        }
        unsafe { FindClose(h) };
        break;
    }
    out.sort_unstable();
    out
}

fn now_ms() -> u64 {
    unsafe { GetTickCount64() }
}

/// Read the environment, work out the sources and the mode once, start the background thread.
/// Thread-safe; later callers wait for the first.
pub fn init() {
    if INIT.load(Ordering::Acquire) == 2 {
        return;
    }
    if INIT.compare_exchange(0, 1, Ordering::AcqRel, Ordering::Acquire).is_err() {
        while INIT.load(Ordering::Acquire) != 2 {
            unsafe { Sleep(0) };
        }
        return;
    }
    let pm = if env_is(wide!("DD_DIRECTCONTROLLER_PATHMODE"), "wine") {
        1
    } else if env_is(wide!("DD_DIRECTCONTROLLER_PATHMODE"), "unix") {
        2
    } else if env_is(wide!("DD_DIRECTCONTROLLER_PATHMODE"), "z") {
        3
    } else {
        0
    };
    PATHMODE.store(pm, Ordering::Relaxed);
    let k32 = unsafe { GetModuleHandleW(wide!("kernel32.dll")) };
    if !k32.is_null() {
        let f = unsafe { GetProcAddress(k32, b"wine_get_dos_file_name\0".as_ptr()) };
        WINE_DOS.store(f as usize, Ordering::Relaxed);
    }
    MEASURE.store(env_is(wide!("DD_DIRECTCONTROLLER_MEASURE"), "1"), Ordering::Relaxed);
    let ff = env(wide!("DD_DIRECTCONTROLLER_DINPUT_FF")).map(|w| w.iter().map(|c| if *c < 0x80 { *c as u8 } else { b'?' }).collect::<Vec<u8>>());
    FF_ON.store(crate::ff::ff_enabled(ff.as_deref()), Ordering::Relaxed);
    let mut app_paths: [Option<Vec<u8>>; PADS] = [None, None, None, None];
    let mut mask = 0u32;
    if let Some(paths) = env(wide!("FAKE_EVDEV_MEMFD_PATHS")) {
        ring::parse_paths(&paths, PADS as u32, |slot, p| {
            app_paths[slot as usize] = Some(utf16_to_utf8(p));
            mask |= 1 << slot;
        });
    }
    let dir = env(wide!("FAKE_EVDEV_DIR")).map(|w| utf16_to_utf8(&w)).filter(|d| !d.is_empty());
    let ctl = env(wide!("DD_DIRECTCONTROLLER_CONTROL")).map(|w| utf16_to_utf8(&w)).filter(|d| !d.is_empty());
    let pref = if env_is(wide!("DD_DIRECTCONTROLLER_SOURCE"), "steam") {
        SourcePref::Steam
    } else if env_is(wide!("DD_DIRECTCONTROLLER_SOURCE"), "droiddeck") {
        SourcePref::App
    } else {
        SourcePref::Auto
    };
    let modes = ["auto", "wine", "unix", "z"];
    log!(
        "app rings {:#x} from FAKE_EVDEV_MEMFD_PATHS, pad nodes and Steam's virtual pads in {}, source {}, mode file {}, paths {}{}, force feedback {}, measure {}",
        mask,
        dir.as_deref().and_then(|d| core::str::from_utf8(d).ok()).unwrap_or("(no FAKE_EVDEV_DIR: no Steam pads, nodes not checked)"),
        pref.name(),
        ctl.as_deref().and_then(|d| core::str::from_utf8(d).ok()).unwrap_or("(none: direct only)"),
        modes[pm as usize],
        if WINE_DOS.load(Ordering::Relaxed) == 0 { " (no wine_get_dos_file_name)" } else { "" },
        if FF_ON.load(Ordering::Relaxed) { "on" } else { "off (DD_DIRECTCONTROLLER_DINPUT_FF=0)" },
        if MEASURE.load(Ordering::Relaxed) { "on" } else { "off" }
    );
    *EVAL.lock() = Some(Eval {
        app_paths,
        dir,
        pref,
        app: [None, None, None, None],
        app_logged: [0; PADS],
        steam: Vec::new(),
        table: [None; PADS],
        ids: [None; PADS],
    });
    let have_ctl = ctl.is_some();
    *CTL.lock() = ctl;
    evaluate();
    if have_ctl {
        if let Some(m) = read_mode_file() {
            apply_mode(m);
        }
        log!("start mode: {}", if direct() { "direct" } else { "Wine's DirectInput" });
    }
    if super::meter::on() {
        super::meter::start(direct());
    }
    INIT.store(2, Ordering::Release);
    start_thread();
}

pub fn ff_on() -> bool {
    FF_ON.load(Ordering::Relaxed)
}

/// ff_on after reading the environment.
pub fn ff_on_init() -> bool {
    init();
    ff_on()
}

pub fn measure_on() -> bool {
    MEASURE.load(Ordering::Relaxed)
}

pub fn direct() -> bool {
    MODE.load(Ordering::Acquire) == MODE_DIRECT
}

/// The current sources (pad order) and a counter bumped whenever they change.
pub fn sources() -> (Sources, u32) {
    init();
    (*SET.lock(), SET_GEN.load(Ordering::Acquire))
}

/// Work out the sources again now if the last time is a second or more ago (a device being created
/// may be a pad that appeared since).
pub fn refresh() {
    init();
    if now_ms().saturating_sub(LAST_EVAL.load(Ordering::Relaxed)) >= RECHECK_MS {
        evaluate();
    }
}

/// Runs `f` on pad `i`'s source under the pad's lock (its view stays mapped meanwhile); None without
/// one. `last` is the pad's last good snapshot (kept for a read the writer kept lapping).
pub fn with<R>(i: usize, f: impl FnOnce(&Src, &mut Option<Snap>) -> R) -> Option<R> {
    let l = pad_lock(i)?;
    let mut g = l.lock();
    let PadSlot { src, last } = &mut *g;
    let s = (*src)?;
    Some(f(&s, last))
}

/// The pad's snapshot (the last good one if the writer kept lapping the read).
pub fn snapshot(s: &Src, last: &mut Option<Snap>) -> Option<Snap> {
    match s.view.snapshot(ring::SNAP_ATTEMPTS) {
        Some(n) => {
            *last = Some(n);
            Some(n)
        }
        None => *last,
    }
}

pub(super) fn kind_text(k: &Kind) -> Text<24> {
    match k {
        Kind::App(n) => text!(24, "app ring {}", n),
        Kind::Steam(n) => text!(24, "Steam pad event{}", n),
    }
}

/// Work out the sources (file I/O outside the pad locks) and put a changed set in the table.
fn evaluate() {
    let mut g = EVAL.lock();
    let Some(e) = g.as_mut() else { return };
    LAST_EVAL.store(now_ms(), Ordering::Relaxed);
    let mut retired: Vec<Mapped> = Vec::new();

    // Steam's virtual pads (not looked for with DD_DIRECTCONTROLLER_SOURCE=droiddeck)
    let mut steam_ok: Vec<u32> = Vec::new();
    if let Some(dir) = e.dir.clone().filter(|_| e.pref != SourcePref::App) {
        let found = list_steam(&dir);
        // files that went (or were replaced: the writer bumps the old file's generation when it goes)
        let mut keep = Vec::new();
        for (k, m) in e.steam.drain(..) {
            if found.contains(&k) && m.view.valid() && m.view.generation() == m.gen {
                keep.push((k, m));
            } else {
                retired.push(m);
            }
        }
        e.steam = keep;
        for k in found {
            let node = exists(&join_n(&dir, "event", k));
            let have = e.steam.iter().position(|(n, _)| *n == k);
            if !node {
                if let Some(i) = have {
                    retired.push(e.steam.remove(i).1);
                }
                continue;
            }
            if have.is_none() {
                match open(&join_n(&dir, ".uinput-event", k), true) {
                    Open::Ok(m) => e.steam.push((k, m)),
                    _ => continue,
                }
            }
            steam_ok.push(k);
        }
        e.steam.sort_by_key(|(k, _)| *k);
    }

    // app rings
    let mut app_ok: Vec<u32> = Vec::new();
    for slot in 0..PADS {
        let Some(path) = e.app_paths[slot].clone() else { continue };
        if let Some(m) = &e.app[slot] {
            if !m.view.valid() {
                log!("app ring {}: the file no longer holds a controller ring, re-opening", slot);
                retired.extend(e.app[slot].take());
            }
        }
        if e.app[slot].is_none() {
            match open(&path, false) {
                Open::Ok(m) => {
                    if e.app_logged[slot] != 0 {
                        log!("app ring {} attached: {}", slot, m.name);
                    }
                    e.app_logged[slot] = 0;
                    e.app[slot] = Some(m);
                }
                Open::Foreign(why) => {
                    if e.app_logged[slot] != 2 {
                        log!("app ring {}: {} {}; retrying once a second", slot, core::str::from_utf8(&path).unwrap_or("?"), why);
                        e.app_logged[slot] = 2;
                    }
                }
                Open::Missing => {
                    if e.app_logged[slot] != 1 {
                        log!("app ring {}: {} cannot be opened yet; retrying once a second", slot, core::str::from_utf8(&path).unwrap_or("?"));
                        e.app_logged[slot] = 1;
                    }
                }
            }
        }
        if e.app[slot].is_some() && e.dir.as_ref().map_or(true, |d| exists(&join_n(d, "event", slot as u32))) {
            app_ok.push(slot as u32);
        }
    }

    let list = ring::select_for(e.pref, e.dir.is_some(), &steam_ok, &app_ok);
    let mut table: [Option<Kind>; PADS] = [None; PADS];
    for (p, k) in &list {
        table[*p] = Some(*k);
    }
    // the table: a pad whose source changed gets the new view (readers hold the pad lock)
    let mut ids: [Option<SrcId>; PADS] = [None; PADS];
    for p in 0..PADS {
        let want: Option<Src> = table[p].and_then(|k| {
            let m = match k {
                Kind::App(n) => e.app[n as usize].as_ref(),
                Kind::Steam(n) => e.steam.iter().find(|(x, _)| *x == n).map(|(_, m)| m),
            }?;
            Some(Src { kind: k, view: m.view, ranges: m.ranges, token: m.token })
        });
        ids[p] = want.map(|w| (w.kind, w.token));
        let l = pad_lock(p).unwrap();
        let mut s = l.lock();
        if s.src.map(|x| x.token) != want.map(|x| x.token) {
            s.src = want;
            s.last = None;
        }
    }
    // only now no reader can see a retired view
    for m in retired {
        m.unmap();
    }
    // after the pad table: a device resolved from the old set binds to the old identity and finds the
    // new source at its first check (Wine's path), never the other way round
    if table != e.table || ids != e.ids {
        e.ids = ids;
        *SET.lock() = Sources::from_list(&list).with_ids(ids);
        SET_GEN.fetch_add(1, Ordering::AcqRel);
    }
    if table != e.table {
        e.table = table;
        let mut t = Text::<400>::new();
        if list.is_empty() {
            let _ = match e.pref {
                SourcePref::Steam if e.dir.is_some() => write!(t, "none (no Steam virtual pad; DD_DIRECTCONTROLLER_SOURCE=steam)"),
                SourcePref::App => write!(t, "none (no connected app ring; DD_DIRECTCONTROLLER_SOURCE=droiddeck)"),
                _ => write!(t, "none (no Steam virtual pad, no connected app ring)"),
            };
        }
        for (p, k) in &list {
            let name = match k {
                Kind::Steam(n) => e.steam.iter().find(|(x, _)| x == n).map(|(_, m)| m.name.as_str()).unwrap_or("?"),
                Kind::App(_) => "",
            };
            let _ = write!(t, "{}pad {} = {}{}{}", if *p == list[0].0 { "" } else { ", " }, p, kind_text(k), if name.is_empty() { "" } else { " " }, name);
        }
        log!("sources: {}", t);
        super::meter::flush("source change");
    }
}

/// The mode file's first byte: Some(true) '1', Some(false) '0', None no file or another byte.
fn read_mode_file() -> Option<bool> {
    let path = CTL.lock().clone()?;
    for p in forms(&path) {
        let f = unsafe {
            CreateFileW(p.as_ptr(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, core::ptr::null_mut(), OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, core::ptr::null_mut())
        };
        if f == INVALID_HANDLE_VALUE {
            continue;
        }
        let mut c = 0u8;
        let mut got = 0u32;
        let ok = unsafe { ReadFile(f, &mut c as *mut u8 as *mut c_void, 1, &mut got, core::ptr::null_mut()) };
        unsafe { CloseHandle(f) };
        return ring::mode_byte((ok != 0 && got == 1).then_some(c));
    }
    None
}

fn apply_mode(want_direct: bool) {
    let want = if want_direct { MODE_DIRECT } else { MODE_FORWARD };
    if MODE.load(Ordering::Acquire) == want {
        return;
    }
    super::meter::flush("mode switch");
    MODE.store(want, Ordering::Release);
    log!("mode: {}", if want_direct { "direct (pads from their ring files)" } else { "Wine's DirectInput (every call goes to Wine)" });
    super::meter::start(want_direct);
    super::device::mode_changed();
}

fn start_thread() {
    // Pin this DLL: the thread runs its code until the process ends.
    unsafe {
        let mut m: HMODULE = core::ptr::null_mut();
        if GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_PIN | GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS, start_thread as *const u16, &mut m) == 0 {
            log!("cannot keep the DLL loaded: no background thread; the sources and the mode stay as they started");
            return;
        }
        let h = CreateThread(core::ptr::null_mut(), 0, watch_proc, core::ptr::null_mut(), 0, core::ptr::null_mut());
        if h.is_null() {
            log!("no background thread: the sources and the mode stay as they started");
            return;
        }
        CloseHandle(h);
    }
    WATCHING.store(true, Ordering::Release);
}

unsafe extern "system" fn watch_proc(_arg: *mut c_void) -> u32 {
    let mut next_eval = now_ms() + RECHECK_MS;
    let mut next_rest = now_ms() + RECHECK_MS;
    let have_ctl = CTL.lock().is_some();
    loop {
        Sleep(CTL_POLL_MS);
        if have_ctl {
            if let Some(m) = read_mode_file() {
                apply_mode(m);
            }
        }
        let now = now_ms();
        if now >= next_eval {
            next_eval = now + RECHECK_MS;
            evaluate();
        }
        super::device::ff_checks();
        super::ffrt::retry();
        if super::meter::on() {
            if now >= next_rest {
                next_rest = now + RECHECK_MS;
                super::device::at_rest_checks();
            }
            super::meter::tick();
        }
    }
}
