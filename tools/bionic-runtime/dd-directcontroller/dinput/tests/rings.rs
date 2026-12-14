//! The DLL's ring side on the host, against writers that follow DroidDeck's: the app's
//! FakeInputWriter (writePadNow / flushBufferToRing / writeSnapshotLocked, activateRingSlot) and
//! fakeinput_steam.cpp's uinput writer (publish_uinput / flush_uinput), on real files mapped
//! MAP_SHARED like the guest maps them. Covers the snapshot mapping, the pad source rule, buffered data
//! from the ring's events (with lost events and reconnects), the mode file, and force feedback from
//! effect objects to the motor updates handed to Wine's xinput.

use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::os::unix::io::AsRawFd;
use std::path::{Path, PathBuf};
use std::sync::atomic::{fence, AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::Arc;
use std::thread;

use dd_directcontroller_dinput::engine::{EngObj, Engine, Source};
use dd_directcontroller_dinput::ff::{self, Datagram};
use dd_directcontroller_dinput::format::{init_user_format, AppObj, DevObj};
use dd_directcontroller_dinput::fx::{self, Backend, Ctx, FfDev, Kind as FxKind, ObjRef};
use dd_directcontroller_dinput::guid::*;
use dd_directcontroller_dinput::hid::{self, Layout, PAGE_BUTTON, PAGE_GENERIC, U_HAT, U_RX, U_RY, U_X, U_Y, U_Z};
use dd_directcontroller_dinput::pad::{self, canonical, Pad, Ranges};
use dd_directcontroller_dinput::queue::{ObjData, INFINITE};
use dd_directcontroller_dinput::ring::{self, Cursor, Kind, View};
use dd_directcontroller_dinput::scale::ObjProps;

// ---- mapping files ----------------------------------------------------------------------------

extern "C" {
    fn mmap(addr: *mut u8, len: usize, prot: i32, flags: i32, fd: i32, off: i64) -> *mut u8;
}

const PROT_READ: i32 = 1;
const PROT_WRITE: i32 = 2;
const MAP_SHARED: i32 = 1;

fn map(f: &File, len: usize, write: bool) -> *mut u8 {
    let p = unsafe { mmap(std::ptr::null_mut(), len, PROT_READ | if write { PROT_WRITE } else { 0 }, MAP_SHARED, f.as_raw_fd(), 0) };
    assert!(!p.is_null() && p as isize != -1, "mmap");
    p
}

fn tmpdir(tag: &str) -> PathBuf {
    let d = std::env::temp_dir().join(format!("ddc-dinput-{}-{}-{}", tag, std::process::id(), COUNTER.fetch_add(1, Ordering::Relaxed)));
    let _ = fs::remove_dir_all(&d);
    fs::create_dir_all(&d).unwrap();
    d
}

static COUNTER: AtomicU32 = AtomicU32::new(0);

/// A read-only mapping of a ring file, as the DLL makes it.
struct Reader {
    _f: File,
    view: View,
}

impl Reader {
    fn open(path: &Path) -> Reader {
        let f = File::open(path).unwrap();
        let p = map(&f, ring::RING_SIZE, false);
        Reader { _f: f, view: View(p) }
    }
}

// ---- the writers ------------------------------------------------------------------------------

const EV_MSC: u16 = 0x04;
const MSC_SCAN: u16 = 0x04;
const BTN: [u16; 11] = [0x130, 0x131, 0x133, 0x134, 0x136, 0x137, 0x13a, 0x13b, 0x13d, 0x13e, 0x13c];

struct Shared(*mut u8);
unsafe impl Send for Shared {}
unsafe impl Sync for Shared {}

impl Shared {
    fn w32(&self, off: usize, v: u32) {
        unsafe { (*(self.0.add(off) as *const AtomicU32)).store(v, Ordering::Relaxed) }
    }
    fn w64(&self, off: usize, v: u64) {
        unsafe { (*(self.0.add(off) as *const AtomicU64)).store(v, Ordering::Relaxed) }
    }
    fn r64(&self, off: usize) -> u64 {
        unsafe { (*(self.0.add(off) as *const AtomicU64)).load(Ordering::Relaxed) }
    }
    fn header(&self, generation: u64) {
        self.w32(ring::OFF_MAGIC, ring::MAGIC);
        self.w32(ring::OFF_VERSION, ring::VERSION);
        self.w32(ring::OFF_EVENT_SIZE, ring::EVENT_SIZE);
        self.w32(ring::OFF_CAPACITY, ring::CAPACITY);
        self.w64(ring::OFF_GENERATION, generation);
    }
    /// The snapshot as writeSnapshotLocked / flush_uinput store it.
    fn snapshot(&self, buttons: u32, axes: &[i16; 8]) {
        let seq = self.r64(ring::OFF_SNAP_SEQ);
        self.w64(ring::OFF_SNAP_SEQ, seq + 1);
        fence(Ordering::Release);
        self.w32(ring::OFF_SNAP_BUTTONS, buttons);
        for k in 0..4 {
            self.w32(ring::OFF_SNAP_AXES + 4 * k, (axes[2 * k] as u16 as u32) | ((axes[2 * k + 1] as u16 as u32) << 16));
        }
        fence(Ordering::Release);
        self.w64(ring::OFF_SNAP_SEQ, seq + 2);
    }
    fn event(&self, pos: u64, sec: i64, usec: i64, ty: u16, code: u16, value: i32) {
        let o = ring::HEADER_SIZE + (pos % ring::CAPACITY as u64) as usize * 24;
        self.w64(o, sec as u64);
        self.w64(o + 8, usec as u64);
        self.w32(o + 16, ty as u32 | (code as u32) << 16);
        self.w32(o + 20, value as u32);
    }
    fn publish_write_seq(&self, w: u64) {
        fence(Ordering::Release);
        unsafe { (*(self.0.add(ring::OFF_WRITE_SEQ) as *const AtomicU64)).store(w, Ordering::Release) }
    }
}

/// The app's pad state (PadState): what writePadNow is handed.
#[derive(Clone, Copy, Default, PartialEq, Debug)]
struct AppPad {
    /// BUTTON_MAP order; [10] = Guide.
    buttons: [bool; 11],
    qam: bool,
    lx: f32,
    ly: f32,
    rx: f32,
    ry: f32,
    lt: f32,
    rt: f32,
    hat_x: i32,
    hat_y: i32,
}

/// FakeInputWriter for one slot.
struct AppWriter {
    _f: File,
    m: Shared,
    generation: u64,
    ever: bool,
    prev: Option<AppPad>,
    clock_ms: i64,
}

impl AppWriter {
    fn create(path: &Path) -> AppWriter {
        let f = OpenOptions::new().read(true).write(true).create(true).truncate(true).open(path).unwrap();
        f.set_len((ring::RING_SIZE + 64) as u64).unwrap();
        let m = Shared(map(&f, ring::RING_SIZE + 64, true));
        m.header(0);
        let mut w = AppWriter { _f: f, m, generation: 0, ever: false, prev: None, clock_ms: 1_765_000_000_000 };
        w.activate();
        w
    }

    /// activateRingSlot: a new generation (after the first), write_seq 0, a cleared snapshot.
    fn activate(&mut self) {
        if self.ever {
            self.generation += 1;
        }
        self.ever = true;
        self.m.publish_write_seq(0);
        self.m.snapshot(0, &[0; 8]);
        self.m.w64(ring::OFF_GENERATION, self.generation);
        self.prev = None;
    }

    fn stick(v: f32) -> i32 {
        (v * 32767.0) as i32
    }
    fn trigger(v: f32) -> i32 {
        (v * 255.0) as i32
    }

    /// writePadNow: changed buttons (MSC_SCAN + KEY), changed axes, SYN_REPORT, then the flush.
    fn write(&mut self, s: AppPad) {
        let p = self.prev.unwrap_or_default();
        let full = self.prev.is_none();
        let mut ev: Vec<(u16, u16, i32)> = Vec::new();
        for i in 0..11 {
            if full || p.buttons[i] != s.buttons[i] {
                ev.push((EV_MSC, MSC_SCAN, BTN[i] as i32));
                ev.push((ring::EV_KEY, BTN[i], s.buttons[i] as i32));
            }
        }
        let axes = [
            (0x00, Self::stick(s.lx), Self::stick(p.lx)),
            (0x01, Self::stick(s.ly), Self::stick(p.ly)),
            (0x03, Self::stick(s.rx), Self::stick(p.rx)),
            (0x04, Self::stick(s.ry), Self::stick(p.ry)),
            (0x0a, Self::trigger(s.lt), Self::trigger(p.lt)),
            (0x09, Self::trigger(s.rt), Self::trigger(p.rt)),
            (0x10, s.hat_x, p.hat_x),
            (0x11, s.hat_y, p.hat_y),
        ];
        for (code, v, old) in axes {
            if full || v != old {
                ev.push((ring::EV_ABS, code, v));
            }
        }
        if ev.is_empty() && !(full || p.qam != s.qam) {
            return;
        }
        ev.push((ring::EV_SYN, ring::SYN_REPORT, 0));
        self.prev = Some(s);
        // flushBufferToRing
        let mut w = self.m.r64(ring::OFF_WRITE_SEQ);
        self.clock_ms += 1;
        for (ty, code, value) in ev {
            self.m.event(w, self.clock_ms / 1000, (self.clock_ms % 1000) * 1000, ty, code, value);
            w += 1;
        }
        let mut b = 0u32;
        for i in 0..11 {
            b |= (s.buttons[i] as u32) << i;
        }
        b |= (s.qam as u32) << 11;
        let ax = [
            Self::stick(s.lx) as i16,
            Self::stick(s.ly) as i16,
            Self::stick(s.rx) as i16,
            Self::stick(s.ry) as i16,
            Self::trigger(s.rt) as i16,
            Self::trigger(s.lt) as i16,
            s.hat_x as i16,
            s.hat_y as i16,
        ];
        self.m.snapshot(b, &ax);
        self.m.publish_write_seq(w);
    }
}

/// fakeinput's uinput writer (Steam's virtual pad), from a description.
struct UinputWriter {
    _f: File,
    m: Shared,
    buttons: u32,
    axes: [i16; 8],
    pending: Vec<(u16, u16, i32)>,
}

impl UinputWriter {
    /// publish_uinput: the ring header (generation 1) and the description after the events.
    fn create(path: &Path, desc: &[u8]) -> UinputWriter {
        let f = OpenOptions::new().read(true).write(true).create(true).truncate(true).open(path).unwrap();
        f.set_len(ring::UINPUT_FILE_MIN as u64).unwrap();
        let m = Shared(map(&f, ring::UINPUT_FILE_MIN, true));
        m.header(1);
        unsafe { std::ptr::copy_nonoverlapping(desc.as_ptr(), m.0.add(ring::DESC_OFFSET), ring::DESC_SIZE) };
        UinputWriter { _f: f, m, buttons: 0, axes: [0; 8], pending: Vec::new() }
    }

    /// write_uinput + flush_uinput (at SYN_REPORT).
    fn write(&mut self, ty: u16, code: u16, value: i32) {
        self.pending.push((ty, code, value));
        if !(ty == ring::EV_SYN && code == ring::SYN_REPORT) {
            return;
        }
        let mut w = self.m.r64(ring::OFF_WRITE_SEQ);
        for (ty, code, value) in self.pending.drain(..) {
            self.m.event(w, 1_765_000_000, 123_456, ty, code, value);
            w += 1;
            if ty == ring::EV_KEY {
                if let Some(i) = ring::SNAP_BUTTON_CODES.iter().position(|c| *c == code) {
                    if value != 0 {
                        self.buttons |= 1 << i;
                    } else {
                        self.buttons &= !(1 << i);
                    }
                }
            } else if ty == ring::EV_ABS {
                if let Some(i) = ring::snapshot_axis(code) {
                    self.axes[i] = value.clamp(-32768, 32767) as i16;
                }
            }
        }
        self.m.snapshot(self.buttons, &self.axes);
        self.m.publish_write_seq(w);
    }

    /// unpublish_uinput: the old file's generation moves on.
    fn unpublish(&self) {
        let g = self.m.r64(ring::OFF_GENERATION);
        self.m.w64(ring::OFF_GENERATION, g + 1);
    }
}

/// The real description of a Steam virtual pad (".uinput-event16" of a Steam session on the Pocket
/// FIT: "Microsoft X-Box 360 pad 0", 28de:11ff, sticks -32767..32767, triggers 0..255 on Z / RZ).
fn steam_desc() -> Vec<u8> {
    let b = include_bytes!("fixtures/steam-x360-pad-header-and-description.bin");
    b[64..64 + ring::DESC_SIZE].to_vec()
}

// ---- 1. snapshot mapping ----------------------------------------------------------------------

#[test]
fn app_ring_snapshot_maps_to_canonical_order() {
    let d = tmpdir("snap");
    let mut w = AppWriter::create(&d.join("ring0"));
    let r = Reader::open(&d.join("ring0"));
    let mut s = AppPad::default();
    s.buttons[0] = true; // A
    s.buttons[8] = true; // THUMBL
    s.buttons[10] = true; // Guide
    s.qam = true;
    s.lx = -1.0;
    s.ly = 0.5;
    s.lt = 1.0;
    s.rt = 0.5;
    s.hat_y = -1;
    w.write(s);
    let snap = r.view.snapshot(ring::SNAP_ATTEMPTS).unwrap();
    assert_eq!(snap.gen, 0);
    let p = canonical(snap.pad.buttons, &snap.pad.axes);
    assert_eq!(p.pressed, (1 << pad::B_A) | (1 << pad::B_THUMBL) | (1 << pad::B_MODE), "QAM dropped, MODE moved");
    assert_eq!(p.axes[pad::A_LX], -32767);
    assert_eq!(p.axes[pad::A_LY], 16383);
    assert_eq!(p.axes[pad::A_LT], 255, "BRAKE is the left trigger");
    assert_eq!(p.axes[pad::A_RT], 127, "GAS is the right trigger");
    assert_eq!(p.axes[pad::A_HATY], -1);
    // what Wine's gamepad report (and winexinput's on top) holds for it
    let g = hid::gamepad_report(p.pressed, &p.axes, &Ranges::APP);
    assert_eq!(g.axes[(U_X - U_X) as usize], -32767);
    assert_eq!(g.axes[(U_Y - U_X) as usize], -16384, "Y negated, up positive");
    assert_eq!(g.axes[(U_Z - U_X) as usize], 32767, "left trigger on Z");
    assert_eq!(g.hat, 1, "up");
    assert_eq!(g.buttons & 1, 1);
    assert_ne!(g.buttons & (1 << 16), 0, "Guide on the vendor page");
}

#[test]
fn steam_pad_snapshot_and_ranges_from_the_real_description() {
    let d = tmpdir("steamsnap");
    let desc = steam_desc();
    let parsed = ring::Desc::parse(&desc).unwrap();
    assert!(parsed.gamepad);
    assert_eq!((parsed.vendor, parsed.product, parsed.bustype, parsed.version), (0x28de, 0x11ff, 3, 1));
    assert_eq!(parsed.name_str(), "Microsoft X-Box 360 pad 0");
    assert_eq!(parsed.owner_pid, 5351);
    let mut w = UinputWriter::create(&d.join(".uinput-event16"), &desc);
    w.write(ring::EV_KEY, 0x131, 1); // B
    w.write(ring::EV_ABS, 0x02, 200); // ABS_Z: left trigger
    w.write(ring::EV_ABS, 0x05, 10); // ABS_RZ: right trigger
    w.write(ring::EV_ABS, 0x00, 32767);
    w.write(ring::EV_SYN, ring::SYN_REPORT, 0);
    let r = Reader::open(&d.join(".uinput-event16"));
    let snap = r.view.snapshot(ring::SNAP_ATTEMPTS).unwrap();
    let p = canonical(snap.pad.buttons, &snap.pad.axes);
    assert_eq!(p.pressed, 1 << pad::B_B);
    assert_eq!((p.axes[pad::A_LT], p.axes[pad::A_RT], p.axes[pad::A_LX]), (200, 10, 32767));
    let mut info = [(0, 0); pad::ABS_CNT];
    info.copy_from_slice(&parsed.absinfo);
    let g = Ranges::from_absinfo(&parsed.absbits, &info);
    assert_eq!(g.min, [-32767, -32767, -32767, -32767, 0, 0, -1, -1]);
    assert_eq!(g.max, [32767, 32767, 32767, 32767, 255, 255, 1, 1]);
    assert_eq!(hid::gamepad_report(0, &[-32767, 0, 0, 0, 0, 0, 0, 0], &g).axes[0], -32768, "Steam's minimum is SDL's minimum");
    assert_eq!(r.view.newest_event_us(), Some(1_765_000_000_123_456));
}

// ---- 2. the pad source rule -------------------------------------------------------------------

/// What the DLL's source evaluation decides for a FAKE_EVDEV_DIR and app ring paths (win/sources.rs
/// with std::fs in place of Win32): crate::ring's verdicts and rule.
fn sources_in(dir: &Path, app: &[(u32, PathBuf)]) -> Vec<(usize, Kind)> {
    let mut steam: Vec<u32> = fs::read_dir(dir)
        .unwrap()
        .filter_map(|e| ring::uinput_number(e.unwrap().file_name().to_str().unwrap().as_bytes()))
        .collect();
    steam.sort_unstable();
    let mut steam_ok = Vec::new();
    for k in steam {
        if !dir.join(format!("event{}", k)).exists() {
            continue;
        }
        let path = dir.join(format!(".uinput-event{}", k));
        let size = fs::metadata(&path).unwrap().len();
        if size < ring::UINPUT_FILE_MIN as u64 {
            assert!(ring::steam_verdict(size, &View(std::ptr::null()), &[]).is_err());
            continue;
        }
        let f = File::open(&path).unwrap();
        let p = map(&f, ring::UINPUT_FILE_MIN, false);
        let desc = unsafe { std::slice::from_raw_parts(p.add(ring::DESC_OFFSET), ring::DESC_SIZE) };
        if ring::steam_verdict(size, &View(p), desc).is_ok() {
            steam_ok.push(k);
        }
    }
    let mut app_ok = Vec::new();
    for (slot, path) in app {
        let Ok(meta) = fs::metadata(path) else { continue };
        let f = File::open(path).unwrap();
        let p = map(&f, ring::RING_SIZE, false);
        if ring::app_verdict(meta.len(), &View(p)).is_ok() && dir.join(format!("event{}", slot)).exists() {
            app_ok.push(*slot);
        }
    }
    ring::select(&steam_ok, &app_ok)
}

#[test]
fn steam_virtual_pads_win_and_need_a_gamepad_and_a_node() {
    let d = tmpdir("rule");
    let app = vec![(0, d.join("ring0")), (1, d.join("ring1"))];
    let _a0 = AppWriter::create(&app[0].1);
    let _a1 = AppWriter::create(&app[1].1);
    fs::write(d.join("event0"), b"").unwrap();
    // no event1: app slot 1 has no pad
    assert_eq!(sources_in(&d, &app), [(0, Kind::App(0))], "rule B: connected app rings");

    let desc = steam_desc();
    let mut keyboard = desc.clone();
    keyboard[ring::D_KEYBITS + (0x130 / 8)] &= !(1 << (0x130 % 8)); // no BTN_SOUTH: not a gamepad
    let _s17 = UinputWriter::create(&d.join(".uinput-event17"), &keyboard);
    fs::write(d.join("event17"), b"").unwrap();
    let _s18 = UinputWriter::create(&d.join(".uinput-event18"), &desc); // no event18 node
    fs::write(d.join(".uinput-event18.uevent"), b"PRODUCT=3/28de/11ff/1\n").unwrap();
    fs::write(d.join(".uinput-event19"), vec![0u8; 100]).unwrap(); // too small
    fs::write(d.join("event19"), b"").unwrap();
    assert_eq!(sources_in(&d, &app), [(0, Kind::App(0))], "no valid Steam pad yet: still rule B");

    let _s16 = UinputWriter::create(&d.join(".uinput-event16"), &desc);
    fs::write(d.join("event16"), b"").unwrap();
    assert_eq!(sources_in(&d, &app), [(0, Kind::Steam(16))], "rule A");
    fs::write(d.join("event18"), b"").unwrap();
    assert_eq!(sources_in(&d, &app), [(0, Kind::Steam(16)), (1, Kind::Steam(18))], "pads in node order");

    fs::remove_file(d.join("event16")).unwrap();
    fs::remove_file(d.join("event18")).unwrap();
    assert_eq!(sources_in(&d, &app), [(0, Kind::App(0))], "Steam's pads gone: back to rule B");
}

// ---- 3. buffered data from the ring's events --------------------------------------------------

/// The device Wine's DirectInput opens for a DroidDeck pad (winexinput's &IG_ device): X Y RX RY Z
/// (both triggers), a POV, 10 buttons, in c_dfDIJoystick's offsets, buffered.
fn ig_engine(buffer: u32) -> Engine {
    let layout = Layout::XInput;
    let mut objs = Vec::new();
    let ax = [(U_X, 0u32, GUID_XAXIS, 0u32), (U_Y, 1, GUID_YAXIS, 4), (U_RX, 3, GUID_RXAXIS, 12), (U_RY, 4, GUID_RYAXIS, 16), (U_Z, 2, GUID_ZAXIS, 8)];
    for (u, inst, g, ofs) in ax {
        let (b, lo, hi) = layout.logical(PAGE_GENERIC, u).unwrap();
        objs.push(EngObj {
            dev: DevObj { ty: DIDFT_ABSAXIS | (inst << 8), ofs, guid: g },
            page: PAGE_GENERIC,
            usage: u,
            source: Source::Axis(u),
            props: ObjProps { bit_size: b, logical_min: lo, logical_max: hi, range_min: 0, range_max: 65535, deadzone: 0, saturation: 10000 },
            app_data: usize::MAX,
        });
    }
    objs.push(EngObj {
        dev: DevObj { ty: DIDFT_POV, ofs: 32, guid: GUID_POV },
        page: PAGE_GENERIC,
        usage: U_HAT,
        source: Source::Pov,
        props: ObjProps { bit_size: 4, logical_min: 1, logical_max: 8, range_min: 0, range_max: 31500, deadzone: 0, saturation: 10000 },
        app_data: usize::MAX,
    });
    for b in 0..10u32 {
        objs.push(EngObj {
            dev: DevObj { ty: DIDFT_PSHBUTTON | (b << 8), ofs: 48 + b, guid: GUID_BUTTON },
            page: PAGE_BUTTON,
            usage: b as u16 + 1,
            source: Source::Button(b as u16 + 1),
            props: ObjProps { bit_size: 1, logical_min: 0, logical_max: 1, range_min: 0, range_max: 0, deadzone: 0, saturation: 10000 },
            app_data: usize::MAX,
        });
    }
    let mut e = Engine::new(layout, objs, 0x0800, true, Ranges::APP);
    let app: Vec<AppObj> = e.dev.iter().map(|d| AppObj { guid: Some(d.guid), ofs: d.ofs, ty: d.ty }).collect();
    let u = init_user_format(&e.dev, DIDF_ABSAXIS, 80, &app, 0x0800).unwrap();
    e.set_user_format(u);
    e.queue.set_buffer_size(buffer);
    e
}

/// win/device.rs `sample`: every frame since the last drain one report; a fresh / lost start one
/// report of the state then.
fn sample(e: &mut Engine, c: &mut Cursor, v: &View, seq: &mut u32) -> ring::Drained {
    let mut next = || {
        *seq += 1;
        *seq
    };
    let d = c.drain(v, &mut |raw| {
        e.sample(&canonical(raw.buttons, &raw.axes), false, 1000, &mut next);
    });
    if d.resynced {
        e.sample(&canonical(c.state.buttons, &c.state.axes), false, 1000, &mut next);
    }
    if d.overflow {
        e.queue.mark_overflow();
    }
    d
}

fn take(e: &mut Engine) -> (i32, Vec<ObjData>) {
    let sz = std::mem::size_of::<ObjData>();
    let mut buf = vec![0u8; 1100 * sz];
    let mut count = INFINITE;
    let hr = e.queue.get(sz as u32, Some(&mut buf), &mut count, 0, 0x0800);
    (hr, (0..count as usize).map(|i| unsafe { std::ptr::read_unaligned(buf.as_ptr().add(i * sz) as *const ObjData) }).collect())
}

const OFS_A: u32 = 48;

#[test]
fn buffered_data_keeps_every_frame_in_order() {
    let d = tmpdir("data");
    let mut w = AppWriter::create(&d.join("ring0"));
    let r = Reader::open(&d.join("ring0"));
    let mut e = ig_engine(64);
    let mut c = Cursor::default();
    let mut seq = 0;
    w.write(AppPad::default());
    assert!(sample(&mut e, &mut c, &r.view, &mut seq).resynced, "first look: from the snapshot");
    take(&mut e);
    // between two reads: A tapped twice, the stick pushed right in between
    let mut s = AppPad::default();
    for (a, lx) in [(true, 0.0), (false, 0.0), (true, 1.0), (false, 1.0)] {
        s.buttons[0] = a;
        s.lx = lx;
        w.write(s);
    }
    let dr = sample(&mut e, &mut c, &r.view, &mut seq);
    assert_eq!((dr.frames, dr.overflow, dr.resynced), (4, false, false));
    let (hr, evs) = take(&mut e);
    assert_eq!(hr, DI_OK);
    let got: Vec<(u32, u32)> = evs.iter().map(|e| (e.ofs, e.data)).collect();
    assert_eq!(got, vec![(OFS_A, 0x80), (OFS_A, 0), (0, 65535), (OFS_A, 0x80), (OFS_A, 0)]);
    let seqs: Vec<u32> = evs.iter().map(|e| e.seq).collect();
    assert_eq!(seqs[2], seqs[3], "one sequence number per report");
    assert!(seqs.windows(2).all(|x| x[0] <= x[1]));
    // triggers: winexinput's combined Z
    s.lt = 1.0;
    w.write(s);
    sample(&mut e, &mut c, &r.view, &mut seq);
    let (_, evs) = take(&mut e);
    assert_eq!(evs.iter().map(|e| (e.ofs, e.data)).collect::<Vec<_>>(), vec![(8, 0x8000 + 255 * 128)]);
}

#[test]
fn a_reader_more_than_the_ring_behind_starts_over_with_overflow() {
    let d = tmpdir("overrun");
    let mut w = AppWriter::create(&d.join("ring0"));
    let r = Reader::open(&d.join("ring0"));
    let mut e = ig_engine(1024);
    let mut c = Cursor::default();
    let mut seq = 0;
    w.write(AppPad::default());
    sample(&mut e, &mut c, &r.view, &mut seq);
    take(&mut e);
    // 2100 frames of 2 events (stick + SYN): 4200 events, more than the ring holds
    let mut s = AppPad::default();
    for i in 0..2100 {
        s.lx = (i % 2) as f32 * 0.5 - 0.25;
        w.write(s);
    }
    s.buttons[3] = true;
    w.write(s);
    let dr = sample(&mut e, &mut c, &r.view, &mut seq);
    assert!(dr.overflow && dr.resynced && dr.frames == 0);
    let (hr, evs) = take(&mut e);
    assert_eq!(hr, DI_BUFFEROVERFLOW, "DirectInput 8 hears about the lost events");
    assert!(evs.iter().any(|e| e.ofs == OFS_A + 3 && e.data == 0x80), "the state as it is now: Y down");
    assert_eq!(c.state, r.view.snapshot(ring::SNAP_ATTEMPTS).unwrap().pad);
    // and the reader goes on normally
    s.buttons[3] = false;
    w.write(s);
    let dr = sample(&mut e, &mut c, &r.view, &mut seq);
    assert_eq!((dr.frames, dr.overflow), (1, false));
    assert_eq!(take(&mut e).0, DI_OK, "once");
}

#[test]
fn a_reconnect_restarts_the_reader_without_overflow() {
    let d = tmpdir("reconnect");
    let mut w = AppWriter::create(&d.join("ring0"));
    let r = Reader::open(&d.join("ring0"));
    let mut c = Cursor::default();
    let mut s = AppPad::default();
    s.buttons[1] = true;
    w.write(s);
    c.drain(&r.view, &mut |_| {});
    c.drain(&r.view, &mut |_| {});
    w.activate(); // generation 1, write_seq 0, cleared snapshot
    s.buttons[1] = false;
    s.buttons[2] = true;
    w.write(s);
    let dr = c.drain(&r.view, &mut |_| {});
    assert!(dr.resynced && !dr.overflow);
    assert_eq!(c.gen, 1);
    assert_eq!(c.state.buttons, 1 << 2);
}

#[test]
fn a_replaced_steam_pad_file_shows_in_its_generation() {
    let d = tmpdir("unpublish");
    let w = UinputWriter::create(&d.join(".uinput-event16"), &steam_desc());
    let r = Reader::open(&d.join(".uinput-event16"));
    let g = r.view.generation();
    w.unpublish();
    assert_ne!(r.view.generation(), g, "the DLL re-opens a file whose generation moved");
}

#[test]
fn frames_read_while_the_writer_runs_are_ones_it_wrote() {
    use std::cell::Cell;
    let d = tmpdir("race");
    let mut w = AppWriter::create(&d.join("ring0"));
    w.write(AppPad::default());
    let r = Reader::open(&d.join("ring0"));
    let mut c = Cursor::default();
    // the cursor is set before the writer runs, and its first drain comes before the writer can lap
    // it (a handshake after the writer's first frame); the stress phase after that is unsynchronised
    assert!(c.drain(&r.view, &mut |_| {}).resynced);
    let stop = Arc::new(AtomicBool::new(false));
    let step = Arc::new(AtomicU32::new(0)); // 1: the writer wrote its first frame; 2: the reader drained it
    let (st, sp) = (stop.clone(), step.clone());
    let writer = thread::spawn(move || {
        let mut s = AppPad::default();
        let mut i = 0u32;
        while !st.load(Ordering::Relaxed) && i < 60_000 {
            i += 1;
            // the stick counts up; A is down on odd counts: every frame is consistent in itself
            s.lx = ((i % 30000) as f32) / 32767.0;
            s.buttons[0] = i % 2 == 1;
            w.write(s);
            if i == 1 {
                sp.store(1, Ordering::Release);
                while sp.load(Ordering::Acquire) != 2 {
                    thread::yield_now();
                }
            }
        }
        w
    });
    let (bad, last) = (Cell::new(0u64), Cell::new(-1i32));
    let mut check = |raw: &ring::RawPad| {
        let lx = raw.axes[0] as i32;
        let a = raw.buttons & 1 != 0;
        if (lx % 2 == 1) != a && lx != 0 {
            bad.set(bad.get() + 1);
        }
        if lx < last.get() && lx > 100 {
            bad.set(bad.get() + 1);
        }
        last.set(lx);
    };
    while step.load(Ordering::Acquire) != 1 {
        thread::yield_now();
    }
    let first = c.drain(&r.view, &mut check);
    step.store(2, Ordering::Release);
    assert!(first.frames == 1 && !first.resynced, "the synchronised first drain: {:?}", first);
    let (mut frames, mut resyncs) = (first.frames as u64, 0u64);
    for _ in 0..20_000 {
        let dr = c.drain(&r.view, &mut check);
        frames += dr.frames as u64;
        if dr.resynced {
            resyncs += 1;
            last.set(-1);
        }
        if let Some(snap) = r.view.snapshot(ring::SNAP_ATTEMPTS) {
            let lx = snap.pad.axes[0] as i32;
            if (lx % 2 == 1) != (snap.pad.buttons & 1 != 0) && lx != 0 {
                bad.set(bad.get() + 1);
            }
        }
    }
    stop.store(true, Ordering::Relaxed);
    writer.join().unwrap();
    c.drain(&r.view, &mut |_| {});
    eprintln!("race: {} frames, {} resyncs", frames, resyncs);
    assert_eq!(bad.get(), 0, "torn frames or snapshots");
    assert!(frames > 0, "the reader saw frames ({} resyncs)", resyncs);
    assert_eq!(c.state, r.view.snapshot(ring::SNAP_ATTEMPTS).unwrap().pad, "caught up with the snapshot");
}

// ---- 4. the mode file -------------------------------------------------------------------------

#[test]
fn mode_file_first_byte() {
    let d = tmpdir("mode");
    let f = d.join("dd-directcontroller.mode");
    let read = |p: &Path| ring::mode_byte(fs::read(p).ok().and_then(|b| b.first().copied()));
    assert_eq!(read(&f), None, "no file: the mode stays");
    let mut mode = true;
    for (content, want) in [(&b"0\n"[..], false), (b"1\n", true), (b"x", true), (b"", true), (b"0", false)] {
        File::create(&f).unwrap().write_all(content).unwrap();
        if let Some(m) = read(&f) {
            mode = m;
        }
        assert_eq!(mode, want, "after {:?}", content);
    }
}

// ---- 5. force feedback to the motors ----------------------------------------------------------

/// win/effect.rs Rt over a shared engine (pad 2, one owner).
struct Be<'a> {
    en: &'a mut ff::Engine,
    now: u64,
}

const PADN: usize = 2;
const MS: u64 = 1_000_000;

impl Backend for Be<'_> {
    fn upload(&mut self, e: &mut ff::FfEffect) -> Result<(), i32> {
        self.en.upload(PADN, 1, e, true)
    }
    fn erase(&mut self, id: i16) {
        let _ = self.en.erase(PADN, id as i32);
    }
    fn play(&mut self, id: i16, count: i32) {
        let _ = self.en.play(PADN, id as i32, count, self.now);
    }
    fn playing(&mut self, id: i16) -> bool {
        self.en.value(PADN, id as usize, self.now).is_some()
    }
    fn set_gain(&mut self, gain: u16) {
        let _ = self.en.set_gain(PADN, gain);
    }
    fn now(&mut self) -> u64 {
        self.now
    }
    fn load(&mut self) -> usize {
        self.en.effects(PADN)
    }
}

/// The engine thread's turn with a stand-in for Wine's XInputSetState.
fn turn(en: &mut ff::Engine, now: u64, sent: &mut Vec<(u8, u16, u16)>, ok: bool) -> Option<u64> {
    ff::pump(&mut |f| f(en), now, &mut |d: &Datagram| {
        sent.push((d.slot, d.strong, d.weak));
        ok
    })
}

#[test]
fn effects_reach_wines_xinput_as_motor_levels() {
    let objs: Vec<ObjRef> = [(0x0002u32, 0u32, 0x30u16), (0x0102, 4, 0x31)].iter().map(|(ty, ofs, u)| ObjRef { ty: *ty, ofs: *ofs, page: 1, usage: *u }).collect();
    let ctx = Ctx { exclusive: true, objs: &objs, user: None };
    let mut en = ff::Engine::new();
    let t0 = 1_000_000 * MS;
    let mut dev = FfDev::new(10000, true);
    let h = dev.add(FxKind::Constant, |_| 0);
    let mut axes = [0u32, 4];
    let mut dirs = [1i32, 0];
    let mut level = 10000i32.to_le_bytes();
    let p = fx::DIEFFECT {
        dwSize: fx::DIEFFECT_SIZE,
        dwFlags: fx::DIEFF_OBJECTOFFSETS | fx::DIEFF_CARTESIAN,
        dwDuration: fx::INFINITE,
        dwSamplePeriod: 0,
        dwGain: 10000,
        dwTriggerButton: 0xFFFF_FFFF,
        dwTriggerRepeatInterval: 0,
        cAxes: 2,
        rgdwAxes: axes.as_mut_ptr(),
        rglDirection: dirs.as_mut_ptr(),
        lpEnvelope: std::ptr::null_mut(),
        cbTypeSpecificParams: 4,
        lpvTypeSpecificParams: level.as_mut_ptr(),
        dwStartDelay: 0,
    };
    let mut sent = Vec::new();
    {
        let mut be = Be { en: &mut en, now: t0 };
        assert_eq!(unsafe { dev.set_parameters(h, &p, fx::DIEP_ALLPARAMS, &ctx, &mut be) }, DI_OK);
        assert_eq!(dev.start(h, 1, 0, true, &mut be), DI_OK);
    }
    turn(&mut en, t0, &mut sent, true);
    assert_eq!(sent, vec![(PADN as u8, 0xFFFF, 0)], "full constant force on the low-frequency motor of pad 2");
    // unchanged: a refresh only after REFRESH_NS, a step off so Wine's xinput writes a new report
    sent.clear();
    turn(&mut en, t0 + 250 * MS, &mut sent, true);
    assert!(sent.is_empty());
    turn(&mut en, t0 + 500 * MS, &mut sent, true);
    assert_eq!(sent, vec![(PADN as u8, 0xFFFE, 0)]);
    turn(&mut en, t0 + 1000 * MS, &mut sent, true);
    assert_eq!(sent, vec![(PADN as u8, 0xFFFE, 0), (PADN as u8, 0xFFFF, 0)]);
    // Wine's path takes the pad (mode '0'): the motors stop at once
    sent.clear();
    {
        let mut be = Be { en: &mut en, now: t0 + 1100 * MS };
        assert_eq!(dev.set_direct(false, &mut be), (1, 0));
    }
    turn(&mut en, t0 + 1100 * MS, &mut sent, true);
    assert_eq!(sent, vec![(PADN as u8, 0, 0)]);
    // back to direct: it plays again; a failing XInputSetState is retried after the gap
    sent.clear();
    {
        let mut be = Be { en: &mut en, now: t0 + 1200 * MS };
        assert_eq!(dev.set_direct(true, &mut be), (0, 1));
    }
    turn(&mut en, t0 + 1200 * MS, &mut sent, false);
    turn(&mut en, t0 + 1210 * MS, &mut sent, true);
    assert_eq!(sent, vec![(PADN as u8, 0xFFFF, 0)], "held for the gap after the failure");
    turn(&mut en, t0 + 1240 * MS, &mut sent, true);
    assert_eq!(sent.len(), 2, "retried");
    // the device goes away: its effects leave the engine, the motors stop
    sent.clear();
    {
        let mut be = Be { en: &mut en, now: t0 + 1300 * MS };
        dev.detach(&mut be);
    }
    let wake = turn(&mut en, t0 + 1300 * MS, &mut sent, true);
    assert_eq!(sent, vec![(PADN as u8, 0, 0)]);
    assert_eq!(wake, None, "idle afterwards");
}

#[test]
fn a_pad_state_shows_the_same_through_engine_and_report() {
    // the canonical Pad -> Wine values path the DLL uses for GetDeviceState
    let e = ig_engine(0);
    let mut p = Pad::NEUTRAL;
    p.pressed = 1 << pad::B_START;
    p.axes[pad::A_HATX] = 1;
    let b = e.state_bytes(&p, false).unwrap();
    assert_eq!(b[48 + 7], 0x80, "Start is button 8");
    assert_eq!(u32::from_le_bytes([b[32], b[33], b[34], b[35]]), 9000, "POV right");
    assert_eq!(e.differences(&b, &b, |_, _, _| {}), 0);
}
