//! DroidDeck's controller ring files, read side (the layout of ../src/dd_directcontroller_ring.h,
//! FakeInputWriter.java and fakeinput_steam.cpp FakeInputRingHeader / UinputDescription).
//!
//! A ring file is a 64-byte header, then 4096 events of 24 bytes ({i64 sec, i64 usec, u16 type,
//! u16 code, i32 value}, an evdev frame per publish ending in SYN_REPORT). The header carries a
//! snapshot of the whole pad under a sequence counter. A writer stores a publish's events, then the
//! snapshot (seq + 1, fence, fields, fence, seq + 2), then a fence and write_seq; app rings restart
//! at write_seq 0 with a cleared snapshot and the next generation when a pad (re)connects.
//! A Steam virtual pad's file (".uinput-event<K>") has its UinputDescription right after the events.
//!
//! ORDERING: shared words are read with acquire loads and the data words of a snapshot are bracketed
//! by full fences (dmb ish / mfence): these DLLs also run as x86 code under FEX, which does not always
//! give plain loads TSO but does turn a fence into a barrier. Only 32-bit loads are used: on i386 a
//! 64-bit atomic load is a locked cmpxchg8b, which writes and so faults on a read-only view. The low
//! halves of write_seq, snapshot_seq and generation are enough to see changes; positions in the ring
//! are compared with wrapping 32-bit arithmetic.

use alloc::vec::Vec;
use core::sync::atomic::{fence, AtomicU32, Ordering};

pub const MAGIC: u32 = 0x4649_4252;
pub const VERSION: u32 = 2;
pub const EVENT_SIZE: u32 = 24;
pub const CAPACITY: u32 = 4096;
pub const HEADER_SIZE: usize = 64;
/// Header + events: what a reader maps.
pub const RING_SIZE: usize = HEADER_SIZE + (CAPACITY * EVENT_SIZE) as usize;

pub const OFF_MAGIC: usize = 0;
pub const OFF_VERSION: usize = 4;
pub const OFF_EVENT_SIZE: usize = 8;
pub const OFF_CAPACITY: usize = 12;
pub const OFF_WRITE_SEQ: usize = 16;
pub const OFF_GENERATION: usize = 24;
pub const OFF_SNAP_SEQ: usize = 32;
pub const OFF_SNAP_BUTTONS: usize = 40;
pub const OFF_SNAP_AXES: usize = 44;

/// The UinputDescription after a Steam virtual pad's events.
pub const DESC_OFFSET: usize = RING_SIZE;
pub const DESC_SIZE: usize = 1824;
pub const DESC_MAGIC: u32 = 0x4649_5544;
/// A uinput ring file is at least this big (ring + description).
pub const UINPUT_FILE_MIN: usize = DESC_OFFSET + DESC_SIZE;
pub const D_MAGIC: usize = 0;
pub const D_OWNER_PID: usize = 4;
pub const D_BUSTYPE: usize = 8;
pub const D_VENDOR: usize = 10;
pub const D_PRODUCT: usize = 12;
pub const D_VERSION: usize = 14;
pub const D_NAME: usize = 20;
pub const D_NAME_LEN: usize = 80;
pub const D_EVBITS: usize = 164;
pub const D_KEYBITS: usize = 168;
pub const D_ABSBITS: usize = 264;
pub const D_ABSINFO: usize = 288;
/// struct input_absinfo: value, minimum, maximum, fuzz, flat, resolution (i32 each).
pub const D_ABSINFO_SIZE: usize = 24;

/// Steam's virtual pads: ".uinput-event<K>" for K in this range (fakeinput UINPUT_EVENT_BASE..LIMIT).
pub const UINPUT_FIRST: u32 = 16;
pub const UINPUT_LAST: u32 = 63;

pub const EV_SYN: u16 = 0x00;
pub const EV_KEY: u16 = 0x01;
pub const EV_ABS: u16 = 0x03;
pub const SYN_REPORT: u16 = 0x00;
pub const BTN_SOUTH: u16 = 0x130;

/// Snapshot button bits (FakeInputWriter.BUTTON_MAP, fakeinput kSnapshotButtons).
pub const SNAP_BUTTON_CODES: [u16; 11] = [0x130, 0x131, 0x133, 0x134, 0x136, 0x137, 0x13a, 0x13b, 0x13d, 0x13e, 0x13c];
/// Snapshot axes (fakeinput kSnapshotAxisCodes).
pub const SNAP_AXIS_CODES: [u16; 8] = [0x00, 0x01, 0x03, 0x04, 0x09, 0x0a, 0x10, 0x11];

/// Snapshot read attempts before falling back to the last good copy.
pub const SNAP_ATTEMPTS: u32 = 64;
/// A reader whose copy of the events may have been overwritten while it read them: the writer may be
/// storing up to this many events past the published write_seq (one flush: 32 for the app, 64 for
/// fakeinput's uinput writer).
pub const WRITE_AHEAD: u32 = 64;

/// A read-only view of at least RING_SIZE bytes of a ring file. Copyable: only a pointer; whoever
/// maps the file keeps it mapped while views are in use.
#[derive(Clone, Copy)]
pub struct View(pub *const u8);

unsafe impl Send for View {}
unsafe impl Sync for View {}

/// The pad as the ring holds it: snapshot order (see crate::pad).
#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub struct RawPad {
    pub buttons: u32,
    pub axes: [i16; 8],
}

/// A consistent snapshot.
#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub struct Snap {
    /// Low half of snapshot_seq (even).
    pub seq: u32,
    /// Low half of the generation.
    pub gen: u32,
    pub pad: RawPad,
}

impl Snap {
    pub fn id(&self) -> (u32, u32) {
        (self.seq, self.gen)
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub struct RawEvent {
    pub sec: i64,
    pub usec: i64,
    pub ty: u16,
    pub code: u16,
    pub value: i32,
}

impl View {
    #[inline(always)]
    pub fn ld(&self, off: usize) -> u32 {
        // SAFETY: `off` is a 4-aligned offset inside the RING_SIZE mapping (constants above or an
        // event offset derived from a position modulo CAPACITY); an atomic load never writes.
        unsafe { (*(self.0.add(off) as *const AtomicU32)).load(Ordering::Acquire) }
    }

    /// A version-2 ring header of the size this code reads.
    pub fn valid(&self) -> bool {
        self.ld(OFF_MAGIC) == MAGIC && self.ld(OFF_VERSION) == VERSION && self.ld(OFF_EVENT_SIZE) == EVENT_SIZE && self.ld(OFF_CAPACITY) == CAPACITY
    }

    pub fn generation(&self) -> u32 {
        self.ld(OFF_GENERATION)
    }

    /// Low half of write_seq: events [0, write_seq) were published.
    pub fn write_seq(&self) -> u32 {
        self.ld(OFF_WRITE_SEQ)
    }

    /// A consistent copy of the snapshot in at most `attempts` tries (None: the writer kept lapping).
    pub fn snapshot(&self, attempts: u32) -> Option<Snap> {
        for _ in 0..attempts {
            let s1 = self.ld(OFF_SNAP_SEQ);
            if s1 & 1 != 0 {
                core::hint::spin_loop();
                continue;
            }
            fence(Ordering::SeqCst);
            let gen = self.ld(OFF_GENERATION);
            let buttons = self.ld(OFF_SNAP_BUTTONS);
            let mut w = [0u32; 4];
            for (k, x) in w.iter_mut().enumerate() {
                *x = self.ld(OFF_SNAP_AXES + 4 * k);
            }
            fence(Ordering::SeqCst);
            if self.ld(OFF_SNAP_SEQ) != s1 {
                core::hint::spin_loop();
                continue;
            }
            let mut axes = [0i16; 8];
            for k in 0..4 {
                axes[2 * k] = (w[k] & 0xffff) as u16 as i16;
                axes[2 * k + 1] = (w[k] >> 16) as u16 as i16;
            }
            return Some(Snap { seq: s1, gen, pad: RawPad { buttons, axes } });
        }
        None
    }

    /// The event at ring position `pos` (any position; the caller checks it was not overwritten).
    pub fn event(&self, pos: u32) -> RawEvent {
        let o = HEADER_SIZE + (pos % CAPACITY) as usize * EVENT_SIZE as usize;
        let q = |i: usize| self.ld(o + 4 * i);
        let w = [q(0), q(1), q(2), q(3), q(4), q(5)];
        RawEvent {
            sec: (w[0] as u64 | (w[1] as u64) << 32) as i64,
            usec: (w[2] as u64 | (w[3] as u64) << 32) as i64,
            ty: (w[4] & 0xffff) as u16,
            code: (w[4] >> 16) as u16,
            value: w[5] as i32,
        }
    }

    /// The time stamp (unix microseconds, as the writer stored it) of the newest published event.
    pub fn newest_event_us(&self) -> Option<i64> {
        let w = self.write_seq();
        if w == 0 {
            return None;
        }
        let e = self.event(w.wrapping_sub(1));
        Some(e.sec.wrapping_mul(1_000_000).wrapping_add(e.usec))
    }
}

/// fakeinput's snapshot_abs_code: a uinput pad's triggers on ABS_Z / ABS_RZ are the snapshot's
/// BRAKE / GAS.
pub fn snapshot_axis(code: u16) -> Option<usize> {
    let c = match code {
        0x02 => 0x0a,
        0x05 => 0x09,
        c => c,
    };
    SNAP_AXIS_CODES.iter().position(|a| *a == c)
}

impl RawPad {
    /// Apply one event (as fakeinput's writers update their snapshot); true for SYN_REPORT, the end
    /// of a frame.
    pub fn apply(&mut self, e: &RawEvent) -> bool {
        match e.ty {
            EV_KEY => {
                if let Some(i) = SNAP_BUTTON_CODES.iter().position(|c| *c == e.code) {
                    if e.value != 0 {
                        self.buttons |= 1 << i;
                    } else {
                        self.buttons &= !(1 << i);
                    }
                }
                false
            }
            EV_ABS => {
                if let Some(i) = snapshot_axis(e.code) {
                    self.axes[i] = e.value.clamp(-32768, 32767) as i16;
                }
                false
            }
            EV_SYN => e.code == SYN_REPORT,
            _ => false,
        }
    }
}

/// What one drain did.
#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub struct Drained {
    /// SYN_REPORT frames handed to the callback.
    pub frames: u32,
    /// The cursor started over from the snapshot (first use, a new generation, or `overflow`).
    pub resynced: bool,
    /// Events were lost: the reader fell more than the ring behind (or the writer overtook the copy).
    pub overflow: bool,
}

/// One reader's position in a ring and the pad state its events have built so far. The events are
/// the buffered-data journal: every frame since the last drain, in order.
#[derive(Clone, Debug, Default)]
pub struct Cursor {
    pub valid: bool,
    pub gen: u32,
    pub pos: u32,
    pub state: RawPad,
    buf: Vec<RawEvent>,
}

impl Cursor {
    pub fn invalidate(&mut self) {
        self.valid = false;
    }

    /// Start over at the ring's current end, with the snapshot as the state: the snapshot and the
    /// position belong together when write_seq reads the same before and after it (else the writer
    /// published in between, and the snapshot would hold frames the next drain replays: a release
    /// and press of a button already down would be queued again; tried again, SNAP_ATTEMPTS times).
    /// The snapshot holds at least every event before the position (the writer stores it before it
    /// publishes write_seq). What it can still hold beyond it: the one publish whose snapshot is
    /// stored but whose write_seq is not yet; its events carry absolute values, so replaying them
    /// over the snapshot changes nothing unless that publish has several frames.
    pub fn resync(&mut self, v: &View) -> bool {
        for _ in 0..SNAP_ATTEMPTS {
            let gen = v.generation();
            let w = v.write_seq();
            let Some(s) = v.snapshot(SNAP_ATTEMPTS) else { break };
            fence(Ordering::SeqCst);
            if v.generation() != gen || s.gen != gen {
                break;
            }
            if v.write_seq() != w {
                core::hint::spin_loop();
                continue;
            }
            self.gen = gen;
            self.pos = w;
            self.state = s.pad;
            self.valid = true;
            return true;
        }
        self.valid = false;
        false
    }

    /// Every frame published since the last drain, in order, to `frame` (the state after it).
    pub fn drain(&mut self, v: &View, frame: &mut dyn FnMut(&RawPad)) -> Drained {
        let mut out = Drained::default();
        let gen = v.generation();
        if !self.valid || gen != self.gen {
            out.resynced = self.resync(v);
            return out;
        }
        let w = v.write_seq();
        let avail = w.wrapping_sub(self.pos);
        if avail == 0 {
            return out;
        }
        if avail > CAPACITY - WRITE_AHEAD {
            out.overflow = true;
            out.resynced = self.resync(v);
            return out;
        }
        self.buf.clear();
        for i in 0..avail {
            self.buf.push(v.event(self.pos.wrapping_add(i)));
        }
        fence(Ordering::SeqCst);
        if v.generation() != gen {
            out.resynced = self.resync(v);
            return out;
        }
        if v.write_seq().wrapping_sub(self.pos) > CAPACITY - WRITE_AHEAD {
            out.overflow = true;
            out.resynced = self.resync(v);
            return out;
        }
        for e in self.buf.iter() {
            if self.state.apply(e) {
                out.frames += 1;
                frame(&self.state);
            }
        }
        self.pos = w;
        out
    }
}

/// A Steam virtual pad's UinputDescription, the parts used here.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct Desc {
    pub owner_pid: i32,
    pub bustype: u16,
    pub vendor: u16,
    pub product: u16,
    pub version: u16,
    pub name: [u8; D_NAME_LEN],
    pub gamepad: bool,
    pub absbits: [u8; 8],
    /// (minimum, maximum) per ABS code.
    pub absinfo: [(i32, i32); crate::pad::ABS_CNT],
}

fn u16_at(b: &[u8], o: usize) -> u16 {
    u16::from_le_bytes([b[o], b[o + 1]])
}

fn u32_at(b: &[u8], o: usize) -> u32 {
    u32::from_le_bytes([b[o], b[o + 1], b[o + 2], b[o + 3]])
}

fn bit(bits: &[u8], n: u16) -> bool {
    bits.get((n / 8) as usize).is_some_and(|b| b & (1 << (n % 8)) != 0)
}

impl Desc {
    /// The description from its DESC_SIZE bytes, None without its magic.
    pub fn parse(b: &[u8]) -> Option<Desc> {
        if b.len() < DESC_SIZE || u32_at(b, D_MAGIC) != DESC_MAGIC {
            return None;
        }
        let ev = &b[D_EVBITS..D_EVBITS + 4];
        let keys = &b[D_KEYBITS..D_KEYBITS + 96];
        let mut absbits = [0u8; 8];
        absbits.copy_from_slice(&b[D_ABSBITS..D_ABSBITS + 8]);
        let mut name = [0u8; D_NAME_LEN];
        name.copy_from_slice(&b[D_NAME..D_NAME + D_NAME_LEN]);
        let mut absinfo = [(0i32, 0i32); crate::pad::ABS_CNT];
        for (c, a) in absinfo.iter_mut().enumerate() {
            let o = D_ABSINFO + c * D_ABSINFO_SIZE;
            *a = (u32_at(b, o + 4) as i32, u32_at(b, o + 8) as i32);
        }
        Some(Desc {
            owner_pid: u32_at(b, D_OWNER_PID) as i32,
            bustype: u16_at(b, D_BUSTYPE),
            vendor: u16_at(b, D_VENDOR),
            product: u16_at(b, D_PRODUCT),
            version: u16_at(b, D_VERSION),
            name,
            // fakeinput is_gamepad
            gamepad: bit(ev, EV_KEY) && bit(ev, EV_ABS) && bit(keys, BTN_SOUTH) && bit(&absbits, 0),
            absbits,
            absinfo,
        })
    }

    pub fn name_str(&self) -> &str {
        let n = self.name.iter().position(|c| *c == 0).unwrap_or(D_NAME_LEN);
        core::str::from_utf8(&self.name[..n]).unwrap_or("?")
    }
}

/// Whether a Steam virtual pad file is a source (with its node; the caller checks that): at least
/// UINPUT_FILE_MIN bytes, a version-2 ring, a UinputDescription of a gamepad. `desc` = its
/// DESC_SIZE bytes at DESC_OFFSET.
pub fn steam_verdict(file_size: u64, v: &View, desc: &[u8]) -> Result<Desc, &'static str> {
    if file_size < UINPUT_FILE_MIN as u64 {
        return Err("smaller than a uinput ring file");
    }
    if !v.valid() {
        return Err("not a version-2 controller ring");
    }
    let d = Desc::parse(desc).ok_or("no uinput description")?;
    if !d.gamepad {
        return Err("not a gamepad");
    }
    Ok(d)
}

/// Whether an app ring file holds a ring this code reads (with its node, a source).
pub fn app_verdict(file_size: u64, v: &View) -> Result<(), &'static str> {
    if file_size < RING_SIZE as u64 {
        return Err("smaller than a ring");
    }
    if !v.valid() {
        return Err("not a version-2 controller ring");
    }
    Ok(())
}

/// The mode file's first byte: Some(true) = '1' direct, Some(false) = '0' Wine's DirectInput, None
/// = no file or another byte (the mode stays as it is).
pub fn mode_byte(b: Option<u8>) -> Option<bool> {
    match b {
        Some(b'1') => Some(true),
        Some(b'0') => Some(false),
        _ => None,
    }
}

/// K of a ".uinput-event<K>" file name (exactly that, K in UINPUT_FIRST..=UINPUT_LAST).
pub fn uinput_number<C: Copy + Into<u32>>(name: &[C]) -> Option<u32> {
    const P: &[u8] = b".uinput-event";
    if name.len() <= P.len() || name.len() > P.len() + 2 {
        return None;
    }
    if !name.iter().zip(P.iter()).all(|(a, b)| (*a).into() == *b as u32) {
        return None;
    }
    let mut k = 0u32;
    for c in &name[P.len()..] {
        let d = (*c).into();
        if !(b'0' as u32..=b'9' as u32).contains(&d) {
            return None;
        }
        k = k * 10 + (d - b'0' as u32);
    }
    if name.len() == P.len() + 2 && name[P.len()].into() == b'0' as u32 {
        return None;
    }
    (UINPUT_FIRST..=UINPUT_LAST).contains(&k).then_some(k)
}

/// FAKE_EVDEV_MEMFD_PATHS ("<slot>=<unix path>;..."), the grammar of dd_directcontroller_ring.h
/// DDC_DEFINE_PARSE_PATHS: up to three digits, '=', a non-empty path up to ';', slots 0..max-1; a
/// later entry for a slot replaces an earlier one. Calls `take(slot, path)` per accepted entry.
pub fn parse_paths<C: Copy + Into<u32>>(s: &[C], max: u32, mut take: impl FnMut(u32, &[C])) {
    for entry in s.split(|c| (*c).into() == b';' as u32) {
        let mut slot = 0u32;
        let mut digits = 0usize;
        while digits < entry.len() && digits < 3 {
            let d = entry[digits].into();
            if !(b'0' as u32..=b'9' as u32).contains(&d) {
                break;
            }
            slot = slot * 10 + (d - b'0' as u32);
            digits += 1;
        }
        if digits == 0 || digits + 1 >= entry.len() || entry[digits].into() != b'=' as u32 || slot >= max {
            continue;
        }
        take(slot, &entry[digits + 1..]);
    }
}

/// Where a pad's state comes from.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Kind {
    /// An app ring, FAKE_EVDEV_MEMFD_PATHS slot n.
    App(u32),
    /// Steam's virtual pad ".uinput-event<K>".
    Steam(u32),
}

/// The pad source rule (the same in the XInput DLL): Steam's virtual pads when there are any (the
/// first four valid ones, in node order, as pads 0..3), else the connected app rings (pad n = slot
/// n). `steam` = the valid virtual pads' K in ascending order, `app` = the connected app slots.
/// Returns (pad index, kind) in pad order.
pub fn select(steam: &[u32], app: &[u32]) -> Vec<(usize, Kind)> {
    if !steam.is_empty() {
        return steam_pads(steam);
    }
    app.iter().filter(|s| **s < 4).map(|s| (*s as usize, Kind::App(*s))).collect()
}

fn steam_pads(steam: &[u32]) -> Vec<(usize, Kind)> {
    steam.iter().take(4).enumerate().map(|(i, k)| (i, Kind::Steam(*k))).collect()
}

/// DD_DIRECTCONTROLLER_SOURCE: auto (default) | steam | droiddeck, as in the XInput DLL.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum SourcePref {
    /// Steam's virtual pads when there are any, else the app rings (`select`).
    Auto,
    /// Steam's virtual pads only, also while there are none (with FAKE_EVDEV_DIR; without one there
    /// can be none, and the app rings are the sources, as in the XInput DLL).
    Steam,
    /// The app rings only (Steam's virtual pads are not looked for).
    App,
}

impl SourcePref {
    pub fn name(self) -> &'static str {
        match self {
            SourcePref::Auto => "auto",
            SourcePref::Steam => "steam",
            SourcePref::App => "droiddeck",
        }
    }
}

/// `select` under DD_DIRECTCONTROLLER_SOURCE; `have_dir` = FAKE_EVDEV_DIR is set.
pub fn select_for(pref: SourcePref, have_dir: bool, steam: &[u32], app: &[u32]) -> Vec<(usize, Kind)> {
    match pref {
        SourcePref::App => select(&[], app),
        SourcePref::Steam if have_dir => steam_pads(steam),
        _ => select(steam, app),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::string::String;

    #[test]
    fn uinput_names() {
        let n = |s: &str| uinput_number(s.as_bytes());
        assert_eq!(n(".uinput-event16"), Some(16));
        assert_eq!(n(".uinput-event63"), Some(63));
        assert_eq!(n(".uinput-event64"), None);
        assert_eq!(n(".uinput-event15"), None);
        assert_eq!(n(".uinput-event16.uevent"), None);
        assert_eq!(n(".uinput-event016"), None);
        assert_eq!(n(".uinput-event"), None);
        assert_eq!(n("event16"), None);
        let w: Vec<u16> = ".uinput-event20".encode_utf16().collect();
        assert_eq!(uinput_number(&w), Some(20));
    }

    #[test]
    fn path_grammar_is_the_xinput_dlls() {
        let mut got: Vec<(u32, String)> = Vec::new();
        let s = b"0=/a/ring0;1=/b;x=/c;2=;12=/d;1=/e;003=/f;4=/mouse;=/g";
        parse_paths(s, 4, |slot, p| got.push((slot, String::from_utf8(p.to_vec()).unwrap())));
        assert_eq!(got, [(0, "/a/ring0".into()), (1, "/b".into()), (1, "/e".into()), (3, "/f".into())]);
    }

    #[test]
    fn rule_a_wins_over_rule_b() {
        assert_eq!(select(&[16, 17], &[0, 1]), [(0, Kind::Steam(16)), (1, Kind::Steam(17))]);
        assert_eq!(select(&[], &[1, 2]), [(1, Kind::App(1)), (2, Kind::App(2))]);
        assert_eq!(select(&[16, 18, 19, 20, 21], &[]).len(), 4, "first four");
        assert_eq!(select(&[], &[]), []);
    }

    #[test]
    fn source_override_is_the_xinput_dlls() {
        let (s, a) = (&[16u32, 17][..], &[0u32, 1][..]);
        let app = [(0, Kind::App(0)), (1, Kind::App(1))];
        let steam = [(0, Kind::Steam(16)), (1, Kind::Steam(17))];
        assert_eq!(select_for(SourcePref::App, true, s, a), app, "droiddeck: the app rings, Steam pads or not");
        assert_eq!(select_for(SourcePref::Steam, true, s, a), steam);
        assert_eq!(select_for(SourcePref::Steam, true, &[], a), [], "steam with FAKE_EVDEV_DIR: no fallback to the app rings");
        assert_eq!(select_for(SourcePref::Steam, false, &[], a), app, "steam without FAKE_EVDEV_DIR: there can be no Steam pad");
        assert_eq!(select_for(SourcePref::Auto, true, s, a), steam);
        assert_eq!(select_for(SourcePref::Auto, true, &[], a), app, "auto: the app rings while there is no Steam pad");
    }

    #[test]
    fn events_apply_like_the_writers_snapshot() {
        let mut p = RawPad::default();
        let ev = |ty, code, value| RawEvent { sec: 0, usec: 0, ty, code, value };
        assert!(!p.apply(&ev(EV_KEY, 0x13c, 1)));
        assert_eq!(p.buttons, 1 << 10, "MODE is snapshot bit 10");
        p.apply(&ev(EV_ABS, 0x02, 255));
        p.apply(&ev(EV_ABS, 0x05, 7));
        assert_eq!((p.axes[5], p.axes[4]), (255, 7), "ABS_Z -> BRAKE, ABS_RZ -> GAS");
        p.apply(&ev(EV_ABS, 0x00, 99999));
        assert_eq!(p.axes[0], 32767);
        assert!(!p.apply(&ev(4, 4, 0x130)), "EV_MSC ignored");
        assert!(p.apply(&ev(EV_SYN, SYN_REPORT, 0)));
    }
}
