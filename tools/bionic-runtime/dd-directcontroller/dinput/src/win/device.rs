//! Based on Bannerlator's BANNERIN-DInput (The412Banner/Bannerlator, GPL-3.0).
//!
//! The controller wrapper: an IDirectInputDevice8A/W around Wine's own device object for a
//! DroidDeck pad. Every method goes to Wine's device unchanged (objects, capabilities, properties,
//! cooperative level, acquisition, action maps), so the game sees Wine's device exactly. Only the
//! data path differs while the mode is direct:
//!
//! * GetDeviceState: Wine's call first (its checks and error codes: not acquired, input lost,
//!   wrong size), then the buffer is filled again from the pad's ring snapshot, the same bytes at the
//!   same offsets Wine's copy would write (format.rs copy_state over Wine's scaling), plus a button
//!   pressed and released since the previous call (the ring's events show it) as pressed this once.
//! * GetDeviceData: Wine's call first with no buffer (its checks; it empties Wine's own queue, whose
//!   events would be stale), then the events come from this wrapper's queue, filled from the ring's
//!   events: one report per evdev frame, as Wine gets them. A reader more than the ring behind starts
//!   over from the snapshot and the next read says DI_BUFFEROVERFLOW (DirectInput 8).
//! * Poll: Wine's result, plus the frames since the last read queued.
//! * With an event handle set, a watcher thread looks at the ring every millisecond while acquired
//!   and signals the event when something changed (Wine signals on its reports as well). It holds
//!   its own references to the wrapper and to Wine's device until it ends.
//!
//! In Wine mode (the mode file says '0') the data path is Wine's too. A switch is made when the
//! background thread publishes the new mode (mode_changed), under the device's lock, so it is
//! serialised with the data calls (which also look at the mode); it empties the queue of the path
//! being left. A device whose objects are not one of the known layouts, or whose data format this
//! code cannot reproduce, is left to Wine entirely.
//!
//! A device stays bound to the source it was opened on (an app ring slot, or a Steam virtual pad's
//! node and file), taken from the same read of the source table that chose its pad (crate::mapping
//! Binding), so a table change during creation cannot bind it to the replacement. If the pad's source
//! is another one at any later check (the app pad was opened before Steam's virtual pad took pad 0,
//! Steam made a new virtual pad), the device answers through Wine from then on instead of reading
//! the other controller.
//!
//! Force feedback: Wine's DirectInput opens winexinput's &IG_ device for these pads, which has no PID
//! collection, so Wine offers no force feedback on it. Unless DD_DIRECTCONTROLLER_DINPUT_FF=0 or
//! Wine's device has force feedback of its own, this wrapper offers it itself: capabilities, actuator
//! objects, effect types and information, effect objects (win/effect.rs), commands, state and the
//! FFGAIN / AUTOCENTER / FFLOAD properties answer the way Wine's DirectInput answers for a pad with a
//! PID collection (crate::fx), and the effects play on this DLL's effect engine (win/ffrt.rs), whose
//! motor levels go to Wine's xinput. In Wine mode the motors stop and come back with direct mode.
//! While effects play, the background thread checks the exclusive acquisition through Wine every
//! 250 ms (a game that lost the foreground may make no call that would notice).
//!
//! DD_DIRECTCONTROLLER_MEASURE=1 (win/meter.rs): every GetDeviceState answer, in either mode, is
//! compared with what Wine's scaling gives for the ring snapshot; the background thread also compares
//! Wine's own device state with a snapshot at rest.

use alloc::boxed::Box;
use alloc::sync::Arc;
use alloc::vec::Vec;
use core::ffi::c_void;
use core::mem::offset_of;
use core::sync::atomic::{AtomicBool, AtomicU32, Ordering};

use super::com::*;
use super::effect::{self, EffectObj, Rt};
use super::ffi::*;
use super::ffrt;
use super::meter;
use super::rt::{wlen, Lock, Text, W};
use super::sources::{self, Src};
use crate::engine::{classify, EngObj, Engine, Source};
use crate::format::{action_map_format, copy_state, init_user_format, Action, AppObj, DevObj};
use crate::fx::{self, Ctx, FfDev, Kind, Lookup, ObjRef};
use crate::guid::*;
use crate::hid::{PAGE_GENERIC, U_HAT};
use crate::mapping::{self, Binding, Check};
use crate::pad::{canonical, Pad};
use crate::queue::INFINITE;
use crate::ring::{Cursor, Snap};
use crate::scale::ObjProps;

/// Set in DllMain(PROCESS_DETACH): other threads are gone, never wait for them.
pub static DETACHING: AtomicBool = AtomicBool::new(false);

/// The engine owner of each wrapper (its effects are detached by it).
static NEXT_OWNER: AtomicU32 = AtomicU32::new(1);

/// Every live wrapper (for the background thread: mode switches, at-rest checks).
static REGISTRY: Lock<Vec<usize>> = Lock::new(Vec::new());

/// Wine-mode measurement differences: logged when the snapshot has been still this long.
const DIFF_SETTLE_MS: u64 = 1000;

struct State {
    eng: Engine,
    direct: bool,
    forced_wine: bool,
    acquired: bool,
    event: usize,
    /// The source the cursors and the engine's ranges belong to (sources::Src::token).
    token: u32,
    /// The source the device was opened on (from the table read that chose its pad); lost: the pad's
    /// source became another one, Wine's path from then on.
    bound: Binding,
    /// = bound.lost()
    unbound: bool,
    /// The buffered-data reader (GetDeviceData, Poll, the watcher).
    data: Cursor,
    /// GetDeviceState's reader: buttons pressed since the previous call.
    taps: Cursor,
    prev_pressed: u16,
    pad: Pad,
    have_pad: bool,
    size_warned: bool,
    /// Measurement: the snapshot GetDeviceState last saw and since when (Wine-mode differences), the
    /// snapshot the background thread last saw, since when, and its last check.
    diff_id: (u32, u32),
    diff_since: u64,
    rest_id: Option<(u32, u32)>,
    rest_since: u64,
    rest_last: u64,
    /// Force feedback (used while `Proxy::ff_on`).
    ff: FfDev,
    /// The last SetCooperativeLevel Wine accepted asked for DISCL_EXCLUSIVE.
    coop_exclusive: bool,
    /// Exclusively acquired when last looked (a change to not: Wine unacquired it, e.g. the window
    /// lost the foreground, and unloaded its effects).
    ff_excl: bool,
}

#[repr(C)]
pub struct Proxy {
    vtbl_w: *const DevVtbl,
    vtbl_a: *const DevVtbl,
    refs: AtomicU32,
    real_w: P,
    real_a: P,
    /// The pad (= XInput user) this device reads.
    pad: usize,
    guid: Guid,
    version: u32,
    seq: Arc<AtomicU32>,
    name: Text<128>,
    st: Lock<State>,
    /// Bumped to end the watcher (each watcher runs while it equals the value it started with).
    watch_gen: AtomicU32,
    thread: Lock<usize>,
    /// This wrapper offers force feedback itself (decided when the device was opened).
    ff_on: bool,
    owner: u32,
    /// Wine's objects (EnumObjects order: axes, POVs, buttons) for the effect calls.
    objrefs: Vec<ObjRef>,
    /// dwType of the X and Y axes (the actuators), 0 = none.
    act: [u32; 2],
    /// 1 for the game's references (all of them), +1 per live effect object and per background
    /// visit: the memory goes with the last of them.
    internal: AtomicU32,
    /// The game released the device: Wine's objects are gone, effects read it as not acquired.
    released: AtomicBool,
}

unsafe impl Send for Proxy {}
unsafe impl Sync for Proxy {}

/// Steam's overlay event (proton-wine dlls/dinput/dinput_main.c): while it is set, Wine reports
/// every object at its reset value.
fn overlay_active() -> bool {
    static H: core::sync::atomic::AtomicUsize = core::sync::atomic::AtomicUsize::new(0);
    let mut h = H.load(Ordering::Acquire);
    if h == 0 {
        let e = unsafe { CreateEventA(core::ptr::null_mut(), 1, 0, b"__wine_steamclient_GameOverlayActivated\0".as_ptr()) };
        if e.is_null() {
            return false;
        }
        h = match H.compare_exchange(0, e as usize, Ordering::AcqRel, Ordering::Acquire) {
            Ok(_) => e as usize,
            Err(other) => {
                unsafe { CloseHandle(e) };
                other
            }
        };
    }
    unsafe { WaitForSingleObject(h as HANDLE, 0) == WAIT_OBJECT_0 }
}

fn now_ms() -> u64 {
    unsafe { GetTickCount64() }
}

unsafe fn from_w<'a>(this: P) -> &'a Proxy {
    &*(this as *const Proxy)
}

unsafe fn from_a<'a>(this: P) -> &'a Proxy {
    &*((this as *const u8).sub(offset_of!(Proxy, vtbl_a)) as *const Proxy)
}

/// What one look at the pad's ring gave.
struct Look {
    /// None: the pad has no source right now (`pad` is the last state seen).
    snap: Option<Snap>,
    pad: Pad,
    /// The ring's newest event time stamp (measurement only).
    ts: Option<i64>,
}

impl Proxy {
    fn iface_w(&self) -> P {
        &self.vtbl_w as *const _ as P
    }
    fn iface_a(&self) -> P {
        &self.vtbl_a as *const _ as P
    }

    /// Under the pad lock: whether `s` is still the source the device was opened on (crate::mapping
    /// same_source: an app ring the same slot, a Steam virtual pad the same node and file). Another
    /// one unbinds the device for good (said once).
    fn source_matches(&self, st: &mut State, s: &Src) -> bool {
        match st.bound.check((s.kind, s.token)) {
            Check::Same => true,
            Check::Lost { first, was } => {
                st.unbound = true;
                if first {
                    let w = was.map(|(k, _)| sources::kind_text(&k));
                    let now = sources::kind_text(&s.kind);
                    log!(
                        "pad {}: {}: opened on {}, the pad is now {}{}: this device answers through Wine's DirectInput from now on",
                        self.pad,
                        self.name.as_str(),
                        w.as_ref().map_or("?", |t| t.as_str()),
                        now.as_str(),
                        if was.is_some_and(|(k, _)| k == s.kind) { " (a new file)" } else { "" }
                    );
                }
                false
            }
        }
    }

    /// The binding against the pad's current source (no source right now: unchanged).
    fn check_bound(&self, st: &mut State) {
        if !st.unbound {
            sources::with(self.pad, |s, _| self.source_matches(st, s));
        }
    }

    /// Under the pad lock: false if `s` is not the device's source; a new file of its source restarts
    /// the readers and takes its ranges.
    fn follow_source(&self, st: &mut State, s: &Src) -> bool {
        if !self.source_matches(st, s) {
            return false;
        }
        if st.token != s.token {
            st.token = s.token;
            st.eng.ranges = s.ranges;
            st.data.invalidate();
            st.taps.invalidate();
        }
        true
    }

    /// The pad's snapshot (the last one seen if its source is gone for now); None for a device whose
    /// pad is another controller now.
    fn look(&self, st: &mut State, with_ts: bool) -> Option<Look> {
        let r = sources::with(self.pad, |s, last| {
            if !self.follow_source(st, s) {
                return None;
            }
            let snap = sources::snapshot(s, last)?;
            let ts = if with_ts { s.view.newest_event_us() } else { None };
            Some(Look { snap: Some(snap), pad: canonical(snap.pad.buttons, &snap.pad.axes), ts })
        })
        .flatten();
        match r {
            Some(l) => {
                st.pad = l.pad;
                st.have_pad = true;
                Some(l)
            }
            None if st.have_pad && !st.unbound => Some(Look { snap: None, pad: st.pad, ts: None }),
            None => None,
        }
    }

    /// Queue every frame the ring got since the last read (direct mode); signal the game's event if
    /// something changed.
    fn sample(&self, st: &mut State, overlay: bool) {
        if st.eng.user.is_none() {
            return;
        }
        let time = unsafe { GetTickCount() };
        let seq = &self.seq;
        let mut next = || seq.fetch_add(1, Ordering::Relaxed);
        let mut changed = false;
        let mut lost = false;
        sources::with(self.pad, |s, _| {
            if !self.follow_source(st, s) {
                return;
            }
            let State { data, eng, .. } = st;
            let d = data.drain(&s.view, &mut |raw| {
                changed |= eng.sample(&canonical(raw.buttons, &raw.axes), overlay, time, &mut next);
            });
            if d.resynced {
                // first look, a new generation, or lost events: the state as it is now, one report
                changed |= eng.sample(&canonical(data.state.buttons, &data.state.axes), overlay, time, &mut next);
            }
            lost = d.overflow;
        });
        if lost {
            st.eng.queue.mark_overflow();
            static LOST_LOGS: AtomicU32 = AtomicU32::new(0);
            if LOST_LOGS.fetch_add(1, Ordering::Relaxed) < 3 {
                log!("pad {}: {}: the game read buffered data more than the ring (4096 events) late: started over from the pad's state, DI_BUFFEROVERFLOW", self.pad, self.name.as_str());
            }
        }
        if changed && st.event != 0 {
            unsafe { SetEvent(st.event as HANDLE) };
        }
    }

    /// GetDeviceState's look: the snapshot plus the buttons pressed and released since the previous
    /// call (from the ring's events).
    fn look_with_taps(&self, st: &mut State, with_ts: bool) -> Option<(Look, u16)> {
        let mut seen = 0u16;
        let mut fresh = false;
        let mut from = None;
        sources::with(self.pad, |s, _| {
            if !self.follow_source(st, s) {
                return;
            }
            from = Some(s.token);
            let d = st.taps.drain(&s.view, &mut |raw| seen |= canonical(raw.buttons, &raw.axes).pressed);
            fresh = d.resynced;
        });
        let l = self.look(st, with_ts)?;
        // taps drained from one file are no presses on another (the source changed in between)
        let same = from.is_some() && from == Some(st.token);
        let taps = if fresh || !same { 0 } else { seen & !l.pad.pressed & !st.prev_pressed };
        st.prev_pressed = l.pad.pressed;
        Some((l, taps))
    }

    /// The current mode (true = direct), switching if the mode file said the other one (normally done
    /// already when the background thread published it: mode_changed) or the pad's source is another
    /// controller now.
    fn mode(&self, st: &mut State) -> bool {
        self.check_bound(st);
        let want = sources::direct() && !st.unbound;
        if self.ff_on {
            self.ff_follow(st, want);
        }
        if st.forced_wine {
            return false;
        }
        if want != st.direct {
            st.direct = want;
            if want {
                st.data.invalidate();
                st.taps.invalidate();
                if let Some(l) = self.look(st, false) {
                    st.eng.resync(&l.pad, overlay_active());
                    st.prev_pressed = l.pad.pressed;
                } else {
                    st.eng.queue.clear();
                }
            } else {
                // Wine's queue filled while this wrapper answered: those events are stale
                let mut n = INFINITE;
                unsafe { (vt::<DevVtbl>(self.real_w).GetDeviceData)(self.real_w, DIDEVICEOBJECTDATA_SIZE, core::ptr::null_mut(), &mut n, 0) };
            }
            log!("pad {}: {}: DirectInput source -> {}", self.pad, self.name.as_str(), if want { "direct (ring file)" } else { "Wine" });
        }
        st.direct
    }

    unsafe fn get_device_state(&self, real: P, size: u32, data: P) -> HResult {
        let hr = (vt::<DevVtbl>(real).GetDeviceState)(real, size, data);
        if hr < 0 || data.is_null() {
            self.ff_lost_check(hr);
            return hr;
        }
        let mut guard = self.st.lock();
        let st = &mut *guard;
        let direct = self.mode(st);
        let measure = meter::on();
        if !direct && !measure {
            return hr;
        }
        let Some(user) = st.eng.user.clone() else { return hr };
        if user.data_size != size {
            if !st.size_warned {
                st.size_warned = true;
                log!("pad {}: {}: state size {} but the data format says {}; Wine's state kept", self.pad, self.name.as_str(), size, user.data_size);
            }
            return hr;
        }
        let overlay = overlay_active();
        let buf = core::slice::from_raw_parts_mut(data as *mut u8, size as usize);
        let look = if direct {
            self.sample(st, overlay);
            let Some((l, taps)) = self.look_with_taps(st, measure) else { return hr };
            let vals = st.eng.state_values(&l.pad, taps, overlay);
            copy_state(&user, &vals, buf);
            l
        } else {
            let Some(l) = self.look(st, true) else { return hr };
            l
        };
        if measure {
            if let Some(snap) = look.snap {
                self.measure(st, snap, &look, overlay, buf, direct);
            }
        }
        hr
    }

    /// DD_DIRECTCONTROLLER_MEASURE: the answer the game got (`given`) against the snapshot.
    fn measure(&self, st: &mut State, snap: Snap, l: &Look, overlay: bool, given: &[u8], direct: bool) {
        let Some(want) = st.eng.state_bytes(&l.pad, overlay) else { return };
        let same = st.eng.differences(given, &want, |_, _, _| {}) == 0;
        meter::answer(self.pad, st.token, snap.id(), l.ts, same);
        let now = now_ms();
        if snap.id() != st.diff_id {
            st.diff_id = snap.id();
            st.diff_since = now;
            return;
        }
        if !direct && !same && now.saturating_sub(st.diff_since) > DIFF_SETTLE_MS && meter::diff_log() {
            let t = self.diff_text(st, given, &want);
            log!("measure: pad {}: {}: the snapshot is {} ms old but Wine's GetDeviceState still differs:{}", self.pad, self.name.as_str(), now - st.diff_since, t);
        }
    }

    fn diff_text(&self, st: &State, wine: &[u8], ours: &[u8]) -> Text<900> {
        let mut t = Text::<900>::new();
        st.eng.differences(wine, ours, |i, a, b| {
            let _ = core::fmt::Write::write_fmt(&mut t, format_args!(" [{} Wine {} snapshot {}]", obj_name(&st.eng.objs[i]), a, b));
        });
        t
    }

    /// The background thread's at-rest check (about once a second): with the snapshot unchanged for a
    /// second, Wine's own device state against what Wine's scaling gives for it. Wine's GetDeviceState
    /// only copies its state under its lock (no Poll of its own for HID pads, nothing consumed); it
    /// runs only while the device is acquired and has the game's data format.
    fn at_rest(&self) {
        let mut guard = self.st.lock();
        let st = &mut *guard;
        if self.released.load(Ordering::Acquire) || st.forced_wine || st.unbound || !st.acquired {
            return;
        }
        let Some(user) = st.eng.user.clone() else { return };
        let now = now_ms();
        let Some(l) = self.look(st, false) else { return };
        let Some(snap) = l.snap else { return };
        if st.rest_id != Some(snap.id()) {
            st.rest_id = Some(snap.id());
            st.rest_since = now;
            return;
        }
        if now.saturating_sub(st.rest_since) < crate::measure::AT_REST_MS || now.saturating_sub(st.rest_last) < crate::measure::AT_REST_MS {
            return;
        }
        st.rest_last = now;
        let mut wine = alloc::vec![0u8; user.data_size as usize];
        let hr = unsafe { (vt::<DevVtbl>(self.real_w).GetDeviceState)(self.real_w, user.data_size, wine.as_mut_ptr() as P) };
        if hr < 0 {
            return;
        }
        let Some(want) = st.eng.state_bytes(&l.pad, overlay_active()) else { return };
        let agree = st.eng.differences(&wine, &want, |_, _, _| {}) == 0;
        meter::rest(agree);
        if !agree && meter::rest_log() {
            let t = self.diff_text(st, &wine, &want);
            log!("measure: pad {}: {}: at rest for {} ms, Wine's own state differs from the snapshot:{}", self.pad, self.name.as_str(), now - st.rest_since, t);
        }
    }

    unsafe fn get_device_data(&self, real: P, size: u32, data: P, count: *mut u32, flags: u32) -> HResult {
        let mut guard = self.st.lock();
        let st = &mut *guard;
        if !self.mode(st) {
            drop(guard);
            let hr = (vt::<DevVtbl>(real).GetDeviceData)(real, size, data, count, flags);
            self.ff_lost_check(hr);
            return hr;
        }
        if count.is_null() {
            return DIERR_INVALIDPARAM;
        }
        // Wine's checks (not buffered / not acquired / input lost / bad size), and its queue emptied
        let mut n = INFINITE;
        let hr = (vt::<DevVtbl>(real).GetDeviceData)(real, size, core::ptr::null_mut(), &mut n, 0);
        if hr < 0 {
            drop(guard);
            self.ff_lost_check(hr);
            return hr;
        }
        if st.eng.queue.len_cap() == 0 {
            return DI_OK; // not buffered, before DirectInput 8: Wine returns DI_OK and leaves *count
        }
        self.sample(st, overlay_active());
        let pending = st.eng.queue.pending() as u32;
        let take = if *count == INFINITE { pending } else { pending.min(*count) };
        let out = if data.is_null() { None } else { Some(core::slice::from_raw_parts_mut(data as *mut u8, (take as usize) * size as usize)) };
        let mut c = *count;
        let r = st.eng.queue.get(size, out, &mut c, flags, self.version);
        *count = c;
        r
    }

    unsafe fn poll(&self, real: P) -> HResult {
        let hr = (vt::<DevVtbl>(real).Poll)(real);
        if hr < 0 {
            self.ff_lost_check(hr);
            return hr;
        }
        let mut guard = self.st.lock();
        let st = &mut *guard;
        if self.mode(st) {
            self.sample(st, overlay_active());
        }
        hr
    }

    unsafe fn set_data_format(&self, real: P, fmt: P) -> HResult {
        let hr = (vt::<DevVtbl>(real).SetDataFormat)(real, fmt);
        if hr < 0 || fmt.is_null() {
            return hr;
        }
        let f = &*(fmt as *const DIDATAFORMAT);
        let mut app = Vec::with_capacity(f.dwNumObjs as usize);
        if f.dwNumObjs > 0 && f.rgodf.is_null() {
            self.force_wine("a data format without objects");
            return hr;
        }
        for i in 0..f.dwNumObjs as usize {
            let o = &*f.rgodf.add(i);
            app.push(AppObj { guid: if o.pguid.is_null() { None } else { Some(*o.pguid) }, ofs: o.dwOfs, ty: o.dwType });
        }
        let mut st = self.st.lock();
        match init_user_format(&st.eng.dev, f.dwFlags, f.dwDataSize, &app, self.version) {
            Some(u) => st.eng.set_user_format(u),
            None => {
                drop(st);
                self.force_wine("a data format Wine accepted but this wrapper cannot match");
            }
        }
        hr
    }

    unsafe fn set_action_map(&self, real: P, fmt: P, user: P, flags: u32) -> HResult {
        let hr = (vt::<DevVtbl>(real).SetActionMap)(real, fmt, user, flags);
        if hr < 0 || fmt.is_null() {
            return hr;
        }
        let f = &*(fmt as *const DIACTIONFORMAT_HEAD);
        let mut actions = Vec::with_capacity(f.dwNumActions as usize);
        if f.dwNumActions > 0 && f.rgoAction.is_null() {
            self.force_wine("an action map without actions");
            return hr;
        }
        for i in 0..f.dwNumActions as usize {
            let a = &*f.rgoAction.add(i);
            actions.push(Action { flags: a.dwFlags, guid_instance: a.guidInstance, obj_id: a.dwObjID });
        }
        {
            let mut st = self.st.lock();
            let app = action_map_format(&st.eng.dev, &actions, &self.guid);
            match init_user_format(&st.eng.dev, 0x02 /* DIDF_RELAXIS */, f.dwDataSize, &app, self.version) {
                Some(u) => st.eng.set_user_format(u),
                None => {
                    drop(st);
                    self.force_wine("an action map this wrapper cannot reproduce");
                    return hr;
                }
            }
        }
        self.refresh_axis_props();
        self.refresh_buffersize();
        self.refresh_app_data();
        hr
    }

    unsafe fn set_property(&self, real: P, guid: *const Guid, header: P) -> HResult {
        let hr = (vt::<DevVtbl>(real).SetProperty)(real, guid, header);
        if hr < 0 {
            // DIPROP_AUTOCENTER: Wine checked the header, the device being acquired and the value,
            // then refused it only for want of force feedback (device.c:812-1003, 1305-1311)
            if self.ff_on && hr == DIERR_UNSUPPORTED && guid as usize == DIPROP_AUTOCENTER && device_header(header) {
                let v = (*(header as *const DIPROPDWORD)).dwData;
                self.st.lock().ff.autocenter = v;
                return DI_OK;
            }
            return hr;
        }
        match guid as usize {
            DIPROP_RANGE | DIPROP_DEADZONE | DIPROP_SATURATION | DIPROP_CALIBRATIONMODE => self.refresh_axis_props(),
            DIPROP_APPDATA => self.refresh_app_data(),
            DIPROP_BUFFERSIZE => self.refresh_buffersize(),
            DIPROP_FFGAIN if self.ff_on => {
                // Wine keeps the property; the engine follows it while exclusively acquired, and an
                // exclusive Acquire's reset sends it (device.c:1312-1319, joystick_hid.c:1403)
                let g = self.get_dword(DIPROP_FFGAIN, DIPH_DEVICE, 0).unwrap_or(10000);
                self.with_ff(|ff, ctx, be| {
                    ff.gain = g;
                    if ctx.exclusive {
                        ff.apply_gain(be);
                    }
                });
            }
            _ => {}
        }
        hr
    }

    unsafe fn get_property(&self, real: P, guid: *const Guid, header: P) -> HResult {
        let hr = (vt::<DevVtbl>(real).GetProperty)(real, guid, header);
        // Wine checked the header and refused DIPROP_AUTOCENTER / DIPROP_FFLOAD only for want of
        // force feedback (device.c:812-1003, 1084-1135); with dwHow other than DIPH_DEVICE its
        // DIERR_UNSUPPORTED is the header check's and stays
        if !self.ff_on || hr != DIERR_UNSUPPORTED || !device_header(header) {
            return hr;
        }
        let out = header as *mut DIPROPDWORD;
        match guid as usize {
            DIPROP_AUTOCENTER => {
                (*out).dwData = self.st.lock().ff.autocenter;
                DI_OK
            }
            DIPROP_FFLOAD => self.with_ff(|_, ctx, be| {
                if !ctx.exclusive {
                    return DIERR_NOTEXCLUSIVEACQUIRED;
                }
                (*out).dwData = FfDev::load_percent(be);
                DI_OK
            }),
            _ => hr,
        }
    }

    unsafe fn set_coop(&self, real: P, hwnd: P, flags: u32) -> HResult {
        let hr = (vt::<DevVtbl>(real).SetCooperativeLevel)(real, hwnd, flags);
        if hr >= 0 {
            self.st.lock().coop_exclusive = flags & DISCL_EXCLUSIVE != 0;
        }
        hr
    }

    unsafe fn acquire(&self, real: P) -> HResult {
        let hr = (vt::<DevVtbl>(real).Acquire)(real);
        if hr == DI_OK || hr == DI_NOEFFECT {
            {
                let mut guard = self.st.lock();
                let st = &mut *guard;
                st.acquired = true;
                if self.ff_on && st.coop_exclusive {
                    // Wine's acquire sends DISFFC_RESET, which acts only when exclusive
                    // (joystick_hid.c:1213); DI_NOEFFECT: it was acquired already, nothing sent
                    if hr == DI_OK {
                        st.ff.reset(&mut self.rt(), false);
                    }
                    st.ff_excl = true;
                }
            }
            self.update_watcher();
        }
        hr
    }

    unsafe fn unacquire(&self, real: P) -> HResult {
        let was = self.ff_on && {
            let mut guard = self.st.lock();
            self.ff_exclusive(&mut guard)
        };
        let hr = (vt::<DevVtbl>(real).Unacquire)(real);
        {
            let mut guard = self.st.lock();
            let st = &mut *guard;
            st.acquired = false;
            if was {
                // an exclusive Unacquire unloads every effect and resets the device (joystick_hid.c:1215-1229)
                st.ff.reset(&mut self.rt(), true);
            }
            st.ff_excl = false;
        }
        self.update_watcher();
        hr
    }

    // ---- force feedback --------------------------------------------------------------------

    pub(super) fn slot(&self) -> usize {
        self.pad
    }

    fn rt(&self) -> Rt {
        Rt { slot: self.pad, owner: self.owner }
    }

    /// Exclusively acquired right now (Wine's is_exclusively_acquired: the cooperative level Wine
    /// accepted, and Wine's Poll, which only reports its acquisition status). A device that stopped
    /// being acquired behind the game's back (lost foreground, unplugged) had its effects unloaded
    /// by Wine's unacquire; that happens here now.
    fn ff_exclusive(&self, st: &mut State) -> bool {
        if self.released.load(Ordering::Acquire) {
            return false;
        }
        let now = st.coop_exclusive && unsafe { (vt::<DevVtbl>(self.real_w).Poll)(self.real_w) } >= 0;
        if st.ff_excl && !now {
            st.ff.reset(&mut self.rt(), true);
            log!("pad {}: {}: force feedback: the device is no longer acquired; its effects are unloaded", self.pad, self.name.as_str());
        }
        st.ff_excl = now;
        now
    }

    /// A data call failed for want of acquisition: catch a lost exclusive acquisition at once.
    fn ff_lost_check(&self, hr: HResult) {
        if self.ff_on && (hr == DIERR_NOTACQUIRED || hr == DIERR_INPUTLOST) {
            let mut guard = self.st.lock();
            if guard.ff_excl {
                self.ff_exclusive(&mut guard);
            }
        }
    }

    /// Effects follow the mode (the mode file, and the device's binding to its source). Before they
    /// resume, the exclusive acquisition is checked through Wine (lost meanwhile: they are unloaded).
    fn ff_follow(&self, st: &mut State, direct: bool) {
        if st.ff.direct == direct {
            return;
        }
        if direct {
            self.ff_exclusive(st);
        }
        let (stopped, resumed) = st.ff.set_direct(direct, &mut self.rt());
        if stopped == 0 && resumed == 0 {
            return; // the "DirectInput source ->" line says it
        }
        if direct {
            log!("pad {}: {}: force feedback back on the effect engine ({} effect(s) resumed)", self.pad, self.name.as_str(), resumed);
        } else {
            log!("pad {}: {}: force feedback silent while Wine's path has the controller ({} effect(s) stopped)", self.pad, self.name.as_str(), stopped);
        }
    }

    /// Runs `f` on the device's force feedback under its lock, with the live acquisition state and
    /// the current source applied first.
    pub(super) fn with_ff<R>(&self, f: impl FnOnce(&mut FfDev, &Ctx, &mut Rt) -> R) -> R {
        let mut guard = self.st.lock();
        let st = &mut *guard;
        let exclusive = self.ff_exclusive(st);
        self.check_bound(st);
        let direct = sources::direct() && !st.unbound;
        self.ff_follow(st, direct);
        // the acquisition as it is after ff_follow, whose check before resuming effects may have found
        // it lost (and unloaded them): the call must not download or start anything then
        let exclusive = exclusive && st.ff_excl;
        let State { ff, eng, .. } = st;
        let ctx = Ctx { exclusive, objs: &self.objrefs, user: eng.user.as_ref() };
        f(ff, &ctx, &mut self.rt())
    }

    /// GetDeviceInfo: Wine's answer, plus the guidFFDriver Wine gives a device with force feedback
    /// (joystick_hid.c IID_IDirectInputPIDDriver) while this DLL offers it.
    unsafe fn device_info(&self, real: P, inst: P) -> HResult {
        let hr = (vt::<DevVtbl>(real).GetDeviceInfo)(real, inst);
        if hr >= 0 && self.ff_on && !inst.is_null() {
            set_ff_driver(inst, real == self.real_a);
        }
        hr
    }

    unsafe fn get_caps(&self, real: P, caps: P) -> HResult {
        let hr = (vt::<DevVtbl>(real).GetCapabilities)(real, caps);
        if hr < 0 || !self.ff_on || caps.is_null() {
            return hr;
        }
        let c = caps as *mut DIDEVCAPS;
        (*c).dwFlags |= fx::CAPS_FLAGS;
        if (*c).dwSize as usize >= core::mem::size_of::<DIDEVCAPS>() {
            (*c).dwFFSamplePeriod = fx::CAPS_FF_SAMPLE_PERIOD;
            (*c).dwFFMinTimeResolution = fx::CAPS_FF_MIN_TIME_RESOLUTION;
            (*c).dwHardwareRevision = fx::CAPS_HARDWARE_REVISION;
            (*c).dwFFDriverVersion = fx::CAPS_FF_DRIVER_VERSION;
        }
        hr
    }

    /// EnumObjects while this DLL offers force feedback: the objects marked as Wine marks a PID
    /// device's (X / Y actuators, every button an effect trigger), and DIDFT_FFACTUATOR /
    /// DIDFT_FFEFFECTTRIGGER in `flags` answered as Windows does (objects that have it) instead of
    /// Wine's DIERR_INVALIDPARAM (dlls/dinput/device.c dinput_device_EnumObjects takes neither).
    unsafe fn enum_objects(&self, real: P, cb: P, ctx: P, flags: u32) -> HResult {
        if !self.ff_on || cb.is_null() {
            return (vt::<DevVtbl>(real).EnumObjects)(real, cb, ctx, flags);
        }
        let want = flags & (DIDFT_FFACTUATOR | DIDFT_FFEFFECTTRIGGER);
        let c = EnumObjCtx { cb: core::mem::transmute::<P, EnumObjCb>(cb), ctx, act: self.act, want };
        (vt::<DevVtbl>(real).EnumObjects)(real, enum_obj_tramp as *mut c_void, &c as *const EnumObjCtx as P, flags & !want)
    }

    unsafe fn object_info(&self, real: P, inst: P, obj: u32, how: u32) -> HResult {
        let hr = (vt::<DevVtbl>(real).GetObjectInfo)(real, inst, obj, how);
        if hr >= 0 && self.ff_on && !inst.is_null() {
            // dwType / dwFlags sit at the same offsets in every DIDEVICEOBJECTINSTANCE flavour
            let w = inst as *mut u32;
            mark_ff_object(&self.act, w.add(6), w.add(7));
        }
        hr
    }

    unsafe fn create_effect(&self, real: P, guid: *const Guid, params: P, out: *mut P, outer: P) -> HResult {
        if !self.ff_on {
            return (vt::<DevVtbl>(real).CreateEffect)(real, guid, params, out, outer);
        }
        // device.c dinput_device_CreateEffect with joystick_hid.c's effect Initialize
        if out.is_null() {
            return E_POINTER;
        }
        *out = core::ptr::null_mut();
        if guid.is_null() {
            return E_POINTER;
        }
        let kind = match fx::lookup(&*guid) {
            Lookup::Kind(k) => k,
            _ => return DIERR_DEVICENOTREG, // custom, unknown
        };
        let me = self as *const Proxy;
        self.internal.fetch_add(1, Ordering::AcqRel);
        let r = self.with_ff(|ff, ctx, be| {
            let mut o: *mut EffectObj = core::ptr::null_mut();
            let h = ff.add(kind, |h| {
                o = effect::new(me, h);
                o as usize
            });
            if params.is_null() {
                return Ok(o);
            }
            let p = params as *const fx::DIEFFECT;
            let mut flags = if (*p).dwSize == fx::DIEFFECT_SIZE { fx::DIEP_ALLPARAMS } else { fx::DIEP_ALLPARAMS_DX5 };
            if !ctx.exclusive {
                flags |= fx::DIEP_NODOWNLOAD;
            }
            let hr = ff.set_parameters(h, p, flags, ctx, be);
            if hr < 0 {
                ff.remove(h, be);
                return Err((o, hr));
            }
            Ok(o)
        });
        match r {
            Ok(o) => {
                *out = o as P;
                DI_OK
            }
            Err((o, hr)) => {
                effect::free(o);
                Proxy::internal_release(me);
                effect::note(self.pad, hr)
            }
        }
    }

    unsafe fn enum_effects(&self, real: P, cb: P, ctx: P, ty: u32) -> HResult {
        if !self.ff_on {
            return (vt::<DevVtbl>(real).EnumEffects)(real, cb, ctx, ty);
        }
        if cb.is_null() {
            return DIERR_INVALIDPARAM;
        }
        let ansi = real == self.real_a;
        for k in Kind::ALL {
            if !fx::enum_matches(ty, k) {
                continue;
            }
            let mut w: DIEFFECTINFOW = core::mem::zeroed();
            w.dwSize = core::mem::size_of::<DIEFFECTINFOW>() as u32;
            fill_effect_info(&mut w, &k.guid());
            let r = if ansi {
                let mut a: DIEFFECTINFOA = core::mem::zeroed();
                a.dwSize = core::mem::size_of::<DIEFFECTINFOA>() as u32;
                effect_info_wtoa(&w, &mut a);
                (core::mem::transmute::<P, EnumEffectsCb>(cb))(&a as *const DIEFFECTINFOA as P, ctx)
            } else {
                (core::mem::transmute::<P, EnumEffectsCb>(cb))(&w as *const DIEFFECTINFOW as P, ctx)
            };
            if r == DIENUM_STOP {
                return DI_OK;
            }
        }
        DI_OK
    }

    unsafe fn effect_info(&self, real: P, info: P, guid: *const Guid) -> HResult {
        if !self.ff_on {
            return (vt::<DevVtbl>(real).GetEffectInfo)(real, info, guid);
        }
        if info.is_null() {
            return E_POINTER;
        }
        let size = *(info as *const u32) as usize;
        if real == self.real_a {
            // ansi.c: the A struct's size, then the W call into a zeroed W struct, converted whatever it returned
            if size != core::mem::size_of::<DIEFFECTINFOA>() {
                return DIERR_INVALIDPARAM;
            }
            let mut w: DIEFFECTINFOW = core::mem::zeroed();
            w.dwSize = core::mem::size_of::<DIEFFECTINFOW>() as u32;
            let hr = fill_effect_info(&mut w, guid);
            effect_info_wtoa(&w, info as *mut DIEFFECTINFOA);
            return hr;
        }
        if size != core::mem::size_of::<DIEFFECTINFOW>() {
            return DIERR_INVALIDPARAM;
        }
        fill_effect_info(info as *mut DIEFFECTINFOW, guid)
    }

    unsafe fn ff_state(&self, real: P, out: *mut u32) -> HResult {
        if !self.ff_on {
            return (vt::<DevVtbl>(real).GetForceFeedbackState)(real, out);
        }
        if out.is_null() {
            return E_POINTER;
        }
        *out = 0;
        self.with_ff(|ff, ctx, be| {
            if !ctx.exclusive {
                return DIERR_NOTEXCLUSIVEACQUIRED;
            }
            *out = ff.state(be);
            DI_OK
        })
    }

    unsafe fn ff_command(&self, real: P, cmd: u32) -> HResult {
        if !self.ff_on {
            return (vt::<DevVtbl>(real).SendForceFeedbackCommand)(real, cmd);
        }
        if !fx::valid_command(cmd) {
            return DIERR_INVALIDPARAM;
        }
        self.with_ff(|ff, ctx, be| {
            if !ctx.exclusive {
                return DIERR_NOTEXCLUSIVEACQUIRED;
            }
            ff.command(cmd, be);
            DI_OK
        })
    }

    unsafe fn enum_created(&self, real: P, cb: P, ctx: P, flags: u32) -> HResult {
        if !self.ff_on {
            return (vt::<DevVtbl>(real).EnumCreatedEffectObjects)(real, cb, ctx, flags);
        }
        if cb.is_null() || flags != 0 {
            return DIERR_INVALIDPARAM;
        }
        // a snapshot, each held for the callback (which may release it, and commonly does); the
        // references are taken under the lock, which keeps a listed effect from being freed, and only
        // on effects whose count is not 0 yet (one at 0 is in its last Release, waiting for the lock)
        let list: Vec<P> = {
            let st = self.st.lock();
            st.ff.effects.iter().map(|e| e.com as P).filter(|o| effect::try_addref(*o)).collect()
        };
        let f = core::mem::transmute::<P, EnumCreatedCb>(cb);
        let mut go = true;
        for o in &list {
            if go && f(*o, ctx) != DIENUM_CONTINUE {
                go = false;
            }
        }
        for o in &list {
            release(*o);
        }
        DI_OK
    }

    unsafe fn set_event(&self, real: P, h: P) -> HResult {
        let hr = (vt::<DevVtbl>(real).SetEventNotification)(real, h);
        if hr >= 0 {
            self.st.lock().event = h as usize;
            self.update_watcher();
        }
        hr
    }

    fn force_wine(&self, why: &str) {
        let mut st = self.st.lock();
        if !st.forced_wine {
            st.forced_wine = true;
            st.direct = false;
            log!("pad {}: {}: {}; this device stays on Wine's DirectInput", self.pad, self.name.as_str(), why);
        }
    }

    // ---- properties, read back from Wine (the source of truth) ----------------------------

    fn get_dword(&self, prop: usize, how: u32, obj: u32) -> Option<u32> {
        let mut p = DIPROPDWORD { diph: DIPROPHEADER { dwSize: 20, dwHeaderSize: 16, dwObj: obj, dwHow: how }, dwData: 0 };
        let hr = unsafe { (vt::<DevVtbl>(self.real_w).GetProperty)(self.real_w, prop as *const Guid, &mut p as *mut _ as P) };
        if hr >= 0 {
            Some(p.dwData)
        } else {
            None
        }
    }

    fn get_range(&self, prop: usize, obj: u32) -> Option<(i32, i32)> {
        get_range(self.real_w, prop, obj)
    }

    fn refresh_axis_props(&self) {
        let objs: Vec<(u32, bool)> = {
            let st = self.st.lock();
            st.eng.objs.iter().map(|o| (o.dev.ty, !matches!(o.source, Source::Button(_)))).collect()
        };
        let mut got = Vec::with_capacity(objs.len());
        for (ty, value) in &objs {
            if !value {
                got.push(None);
                continue;
            }
            let r = self.get_range(DIPROP_RANGE, *ty);
            let dz = self.get_dword(DIPROP_DEADZONE, DIPH_BYID, *ty);
            let sat = self.get_dword(DIPROP_SATURATION, DIPH_BYID, *ty);
            got.push(Some((r, dz, sat)));
        }
        let mut st = self.st.lock();
        for (o, g) in st.eng.objs.iter_mut().zip(got) {
            if let Some((r, dz, sat)) = g {
                if let Some((lo, hi)) = r {
                    o.props.range_min = lo;
                    o.props.range_max = hi;
                }
                if let Some(d) = dz {
                    o.props.deadzone = d as i32;
                }
                if let Some(s) = sat {
                    o.props.saturation = s as i32;
                }
            }
        }
    }

    fn refresh_buffersize(&self) {
        if let Some(n) = self.get_dword(DIPROP_BUFFERSIZE, DIPH_DEVICE, 0) {
            let mut st = self.st.lock();
            if st.eng.queue.buffersize != n || st.eng.queue.len_cap() != n.min(1024) as usize {
                st.eng.queue.set_buffer_size(n);
            }
        }
    }

    fn refresh_app_data(&self) {
        if self.version < 0x0800 {
            return; // DIPROP_APPDATA is DirectInput 8 only; older versions keep -1
        }
        let tys: Vec<u32> = self.st.lock().eng.objs.iter().map(|o| o.dev.ty).collect();
        let mut got = Vec::with_capacity(tys.len());
        for ty in tys {
            let mut p = DIPROPPOINTER { diph: DIPROPHEADER { dwSize: core::mem::size_of::<DIPROPPOINTER>() as u32, dwHeaderSize: 16, dwObj: ty, dwHow: DIPH_BYID }, uData: 0 };
            let hr = unsafe { (vt::<DevVtbl>(self.real_w).GetProperty)(self.real_w, DIPROP_APPDATA as *const Guid, &mut p as *mut _ as P) };
            got.push(if hr >= 0 { Some(p.uData) } else { None });
        }
        let mut st = self.st.lock();
        for (o, g) in st.eng.objs.iter_mut().zip(got) {
            if let Some(v) = g {
                o.app_data = v;
            }
        }
    }

    // ---- the watcher thread (event notification) ------------------------------------------

    fn update_watcher(&self) {
        let want = {
            let st = self.st.lock();
            st.acquired && st.event != 0 && !st.forced_wine
        };
        if want {
            self.start_watcher();
        } else {
            let _ = self.stop_watcher();
        }
    }

    fn start_watcher(&self) {
        let mut t = self.thread.lock();
        if *t != 0 {
            return;
        }
        let gen = self.watch_gen.fetch_add(1, Ordering::AcqRel).wrapping_add(1);
        // the watcher's own references (the wrapper's memory, Wine's device it polls), dropped when it
        // ends, however long after a stop that stopped waiting for it
        self.internal.fetch_add(1, Ordering::AcqRel);
        unsafe { addref(self.real_w) };
        let arg = Box::into_raw(Box::new(WatchArg { p: self as *const Proxy, gen }));
        let h = unsafe { CreateThread(core::ptr::null_mut(), 0, watch_proc, arg as P, 0, core::ptr::null_mut()) };
        if h.is_null() {
            unsafe {
                drop(Box::from_raw(arg));
                release(self.real_w);
                // never the last internal reference: the game's references hold one
                Proxy::internal_release(self);
            }
            log!("pad {}: no watcher thread; the event is signalled by Wine's reports only", self.pad);
            return;
        }
        *t = h as usize;
    }

    /// Stops the watcher (and any earlier one still running); false if it did not end within 2 s (it
    /// still ends, and drops its own references then).
    fn stop_watcher(&self) -> bool {
        // the generation moves with the handle, under the lock start_watcher holds: a start in between
        // cannot get a generation this stop then ends
        let h = {
            let mut t = self.thread.lock();
            self.watch_gen.fetch_add(1, Ordering::AcqRel);
            core::mem::replace(&mut *t, 0)
        };
        if h == 0 {
            return true;
        }
        let mut ended = true;
        unsafe {
            if !DETACHING.load(Ordering::Acquire) {
                ended = WaitForSingleObject(h as HANDLE, 2000) == WAIT_OBJECT_0;
            }
            CloseHandle(h as HANDLE);
        }
        ended
    }
}

/// What a watcher thread gets: its wrapper (with an internal reference and a reference to Wine's
/// device taken for it) and the watch_gen it runs under.
struct WatchArg {
    p: *const Proxy,
    gen: u32,
}

unsafe extern "system" fn watch_proc(arg: P) -> u32 {
    let a = Box::from_raw(arg as *mut WatchArg);
    let p = &*a.p;
    let mut last_full = 0u64;
    let mut seen: Option<(u32, u32, u32)> = None;
    while p.watch_gen.load(Ordering::Acquire) == a.gen && !p.released.load(Ordering::Acquire) {
        // Wine's Poll: its acquisition state (the game may have lost the foreground)
        let hr = (vt::<DevVtbl>(p.real_w).Poll)(p.real_w);
        p.ff_lost_check(hr);
        let now = GetTickCount64();
        let wseq = sources::with(p.pad, |s, _| (s.token, s.view.write_seq(), s.view.generation()));
        if hr >= 0 && (wseq != seen || now.saturating_sub(last_full) >= 50) {
            seen = wseq;
            last_full = now;
            let mut guard = p.st.lock();
            let st = &mut *guard;
            if st.acquired && p.mode(st) {
                p.sample(st, overlay_active());
            }
        }
        Sleep(1);
    }
    release(p.real_w);
    Proxy::internal_release(a.p);
    0
}

fn obj_name(o: &EngObj) -> Text<24> {
    match o.source {
        Source::Axis(u) => {
            let n = match u {
                0x30 => "X",
                0x31 => "Y",
                0x32 => "Z",
                0x33 => "Rx",
                0x34 => "Ry",
                0x35 => "Rz",
                _ => "?",
            };
            text!(24, "axis {}", n)
        }
        Source::Pov => text!(24, "pov"),
        Source::Button(u) => text!(24, "button {}", u - 1),
    }
}

// ---- force-feedback helpers ------------------------------------------------------------------

type EnumObjCb = unsafe extern "system" fn(*const u8, P) -> BOOL;
type EnumEffectsCb = unsafe extern "system" fn(P, P) -> BOOL;
type EnumCreatedCb = unsafe extern "system" fn(P, P) -> BOOL;

struct EnumObjCtx {
    cb: EnumObjCb,
    ctx: P,
    act: [u32; 2],
    /// DIDFT_FFACTUATOR / DIDFT_FFEFFECTTRIGGER the caller asked for: only objects that have them
    want: u32,
}

/// The marks joystick_hid.c gives a PID device's objects: the actuator axes DIDFT_FFACTUATOR /
/// DIDOI_FFACTUATOR (hid_joystick_enum_objects -> check_pid_axes, :568-576), every button
/// DIDFT_FFEFFECTTRIGGER / DIDOI_FFEFFECTTRIGGER (winebus' trigger button range 0..button count,
/// joystick_hid.c:729-733; the app ignores trigger buttons, as with Wine's own device).
unsafe fn mark_ff_object(act: &[u32; 2], ty: *mut u32, flags: *mut u32) {
    let t = *ty;
    if act.iter().any(|a| *a != 0 && (a & 0x00ff_ffff) == (t & 0x00ff_ffff)) {
        *ty |= DIDFT_FFACTUATOR;
        *flags |= DIDOI_FFACTUATOR;
    }
    if t & DIDFT_BUTTON != 0 {
        *ty |= DIDFT_FFEFFECTTRIGGER;
        *flags |= DIDOI_FFEFFECTTRIGGER;
    }
}

/// EnumObjects' callback in between: each object as Wine lists it, marked as Wine marks a PID
/// device's (mark_ff_object), passed on if it has the DIDFT_FF* bits the caller asked for.
unsafe extern "system" fn enum_obj_tramp(inst: *const u8, ctx: P) -> BOOL {
    let c = &*(ctx as *const EnumObjCtx);
    if inst.is_null() {
        return (c.cb)(inst, c.ctx);
    }
    let size = *(inst as *const u32) as usize;
    if !(32..=1024).contains(&size) {
        return (c.cb)(inst, c.ctx);
    }
    let mut buf = [0u32; 256];
    core::ptr::copy_nonoverlapping(inst, buf.as_mut_ptr() as *mut u8, size);
    let (ty, fl) = buf.split_at_mut(7);
    mark_ff_object(&c.act, &mut ty[6], &mut fl[0]);
    if buf[6] & c.want != c.want {
        return 1; // DIENUM_CONTINUE: not one the caller asked for
    }
    (c.cb)(buf.as_ptr() as *const u8, c.ctx)
}

/// A property header for the whole device (Wine has checked the rest of it when it got this far).
unsafe fn device_header(header: P) -> bool {
    !header.is_null() && (*(header as *const DIPROPHEADER)).dwHow == DIPH_DEVICE
}

/// hid_joystick_get_effect_info for the device's PID collection (crate::fx::info), into `i`.
unsafe fn fill_effect_info(i: *mut DIEFFECTINFOW, guid: *const Guid) -> HResult {
    if guid.is_null() {
        return DIERR_DEVICENOTREG;
    }
    match fx::lookup(&*guid) {
        Lookup::Kind(k) => {
            let n = fx::info(k);
            (*i).guid = k.guid();
            (*i).dwEffType = n.eff_type;
            (*i).dwStaticParams = n.params;
            (*i).dwDynamicParams = n.params;
            let name = k.name().as_bytes();
            for (d, c) in (*i).tszName.iter_mut().zip(name.iter().chain(core::iter::once(&0u8))) {
                *d = *c as u16;
            }
            DI_OK
        }
        Lookup::NotOnDevice => {
            (*i).dwDynamicParams = fx::NOT_ON_DEVICE_PARAMS;
            DIERR_DEVICENOTREG
        }
        Lookup::Unknown => DIERR_DEVICENOTREG,
    }
}

/// ansi.c dieffectinfo_wtoa (the names are ASCII).
unsafe fn effect_info_wtoa(w: &DIEFFECTINFOW, a: *mut DIEFFECTINFOA) {
    (*a).guid = w.guid;
    (*a).dwEffType = w.dwEffType;
    (*a).dwStaticParams = w.dwStaticParams;
    (*a).dwDynamicParams = w.dwDynamicParams;
    for (d, c) in (*a).tszName.iter_mut().zip(w.tszName.iter()) {
        *d = if *c < 0x80 { *c as u8 } else { b'?' };
        if *c == 0 {
            break;
        }
    }
}

fn get_range(real_w: P, prop: usize, obj: u32) -> Option<(i32, i32)> {
    let mut p = DIPROPRANGE { diph: DIPROPHEADER { dwSize: 24, dwHeaderSize: 16, dwObj: obj, dwHow: DIPH_BYID }, lMin: 0, lMax: 0 };
    let hr = unsafe { (vt::<DevVtbl>(real_w).GetProperty)(real_w, prop as *const Guid, &mut p as *mut _ as P) };
    if hr >= 0 {
        Some((p.lMin, p.lMax))
    } else {
        None
    }
}

// ---- recognising a DroidDeck pad -----------------------------------------------------------

/// Wine's own device list and device creation, from the IDirectInput object a device came from.
pub struct Enumerator {
    pub di_w: P,
    pub enum_devices: unsafe extern "system" fn(P, u32, P, P, u32) -> HResult,
    pub create: unsafe extern "system" fn(P, *const Guid, *mut P, P) -> HResult,
}

/// DI8DEVCLASS_GAMECTRL / DIDEVTYPE_JOYSTICK: the same value for both enumerations.
const GAME_CONTROLLERS: u32 = 4;
const DIEDFL_ATTACHEDONLY: u32 = 1;

unsafe extern "system" fn collect_ids(inst: P, ctx: P) -> i32 {
    if !inst.is_null() {
        // guidInstance at 4, guidProduct at 20 (DIDEVICEINSTANCEA and W alike)
        let g = core::ptr::read_unaligned((inst as *const u8).add(4) as *const Guid);
        let p = core::ptr::read_unaligned((inst as *const u8).add(20) as *const Guid);
        (*(ctx as *mut Vec<(Guid, Guid)>)).push((g, p));
    }
    1 // DIENUM_CONTINUE
}

/// A HID device's VID / PID from its guidProduct.
fn vid_pid(product: &Guid) -> Option<(u16, u16)> {
    (product.d4 == PIDVID_D4).then_some(((product.d1 & 0xffff) as u16, (product.d1 >> 16) as u16))
}

/// The device path Wine gives a device (DIPROP_GUIDANDPATH).
unsafe fn device_path(real_w: P) -> Vec<WCHAR> {
    let mut gp: DIPROPGUIDANDPATH = core::mem::zeroed();
    gp.diph = DIPROPHEADER { dwSize: core::mem::size_of::<DIPROPGUIDANDPATH>() as u32, dwHeaderSize: 16, dwObj: 0, dwHow: DIPH_DEVICE };
    if (vt::<DevVtbl>(real_w).GetProperty)(real_w, DIPROP_GUIDANDPATH as *const Guid, &mut gp as *mut _ as P) >= 0 {
        gp.wszPath[..wlen(gp.wszPath.as_ptr(), MAX_PATH)].to_vec()
    } else {
        Vec::new()
    }
}

/// Where device `me` stands among the order candidates (mapping::order_candidate) of Wine's attached
/// game controllers: (k, n). Every other candidate is opened for its path and released again.
unsafe fn order_of(en: &Enumerator, me: &Guid) -> Option<(usize, usize)> {
    let mut ids: Vec<(Guid, Guid)> = Vec::new();
    if (en.enum_devices)(en.di_w, GAME_CONTROLLERS, collect_ids as P, &mut ids as *mut _ as P, DIEDFL_ATTACHEDONLY) < 0 {
        return None;
    }
    let (mut k, mut n, mut found) = (0usize, 0usize, false);
    for (g, product) in &ids {
        let Some((vid, pid)) = vid_pid(product) else { continue };
        if (vid, pid) != (mapping::X360_VID, mapping::X360_PID) {
            continue;
        }
        if g == me {
            found = true;
            k = n;
            n += 1;
            continue;
        }
        let mut dev: P = core::ptr::null_mut();
        if (en.create)(en.di_w, g, &mut dev, core::ptr::null_mut()) < 0 || dev.is_null() {
            continue;
        }
        let serial = match qi(dev, &IID_IDIRECTINPUTDEVICE8W) {
            Some(w) => {
                let s = mapping::serial_from_path(&device_path(w));
                release(w);
                s
            }
            None => None,
        };
        release(dev);
        if serial.is_none() {
            n += 1;
        }
    }
    found.then_some((k, n))
}

/// The pad Wine's device `real_w` (created with instance GUID `inst_guid`) is, how that was decided,
/// and the pad's source identity in the same table read (what the device is bound to); Err(why) for
/// a device left to Wine.
unsafe fn resolve(real_w: P, inst: &DIDEVICEINSTANCEW, path: &[WCHAR], en: &Enumerator) -> Result<(usize, &'static str, Option<mapping::SrcId>), &'static str> {
    let Some((vid, pid)) = vid_pid(&inst.guidProduct) else { return Err("not a HID device") };
    let serial = mapping::serial_from_path(path);
    let candidate = mapping::order_candidate(vid, pid, serial);
    if candidate || serial.is_some() || vid.wrapping_sub(mapping::GENERIC_VID) < 4 {
        sources::refresh(); // a pad that appeared within the last second is in the list now
    }
    let order = if candidate { order_of(en, &inst.guidInstance) } else { None };
    let _ = real_w;
    let set = sources::sources().0;
    let (pad, how) = mapping::map(vid, pid, serial, order, &set)?;
    Ok((pad, how, set.id(pad)))
}

unsafe extern "system" fn collect_object(inst: *const DIDEVICEOBJECTINSTANCEW, ctx: P) -> BOOL {
    let v = &mut *(ctx as *mut Vec<(u32, u32, Guid, u16, u16)>);
    if !inst.is_null() {
        let i = &*inst;
        v.push((i.dwType, i.dwOfs, i.guidType, i.wUsagePage, i.wUsage));
    }
    1 // DIENUM_CONTINUE
}

/// guidFFDriver in a DIDEVICEINSTANCEA (`ansi`) or W, if its dwSize reaches it: after the two GUIDs,
/// dwDevType and the two names (MAX_PATH chars each).
const FF_DRIVER_OFS_A: usize = 4 + 16 + 16 + 4 + 2 * MAX_PATH;
const FF_DRIVER_OFS_W: usize = 4 + 16 + 16 + 4 + 4 * MAX_PATH;

pub unsafe fn set_ff_driver(inst: P, ansi: bool) {
    let ofs = if ansi { FF_DRIVER_OFS_A } else { FF_DRIVER_OFS_W };
    if *(inst as *const u32) as usize >= ofs + 16 {
        core::ptr::write_unaligned((inst as *mut u8).add(ofs) as *mut Guid, IID_IDIRECTINPUTPIDDRIVER);
    }
}

/// The pad Wine's device `dev` is (any device interface, the caller keeps its reference) when this
/// DLL would offer force feedback for it: a pad try_wrap wraps, Wine's device without force feedback
/// of its own, this DLL's force feedback on. For EnumDevices with DIEDFL_FORCEFEEDBACK, which Wine
/// answers from its own devices only.
pub unsafe fn ff_offered(dev: P, en: &Enumerator) -> Option<usize> {
    if !sources::ff_on_init() {
        return None;
    }
    let real_w = qi(dev, &IID_IDIRECTINPUTDEVICE8W)?;
    let r = ff_pad(real_w, en);
    release(real_w);
    r
}

unsafe fn ff_pad(real_w: P, en: &Enumerator) -> Option<usize> {
    let mut inst: DIDEVICEINSTANCEW = core::mem::zeroed();
    inst.dwSize = core::mem::size_of::<DIDEVICEINSTANCEW>() as u32;
    if (vt::<DevVtbl>(real_w).GetDeviceInfo)(real_w, &mut inst as *mut _ as P) < 0 {
        return None;
    }
    let path = device_path(real_w);
    let (pad, _, _) = resolve(real_w, &inst, &path, en).ok()?;
    let mut objs: Vec<(u32, u32, Guid, u16, u16)> = Vec::new();
    for kind in [DIDFT_AXIS, DIDFT_POV, DIDFT_BUTTON] {
        if (vt::<DevVtbl>(real_w).EnumObjects)(real_w, collect_object as *mut c_void, &mut objs as *mut _ as P, kind) < 0 {
            return None;
        }
    }
    classify(&objs).ok()?;
    let mut caps: DIDEVCAPS = core::mem::zeroed();
    caps.dwSize = core::mem::size_of::<DIDEVCAPS>() as u32;
    if (vt::<DevVtbl>(real_w).GetCapabilities)(real_w, &mut caps as *mut _ as P) >= 0 && caps.dwFlags & fx::DIDC_FORCEFEEDBACK != 0 {
        return None; // Wine's own force feedback: Wine lists it itself
    }
    Some(pad)
}

/// Wrap Wine's device `dev` (any device interface, the caller keeps its reference) if it is a
/// DroidDeck pad this code can answer for. Returns our interface (A if `ansi`) with one reference.
pub unsafe fn try_wrap(dev: P, ansi: bool, guid: &Guid, version: u32, seq: &Arc<AtomicU32>, en: &Enumerator) -> Option<P> {
    sources::init();
    let real_w = qi(dev, &IID_IDIRECTINPUTDEVICE8W)?;
    let Some(real_a) = qi(dev, &IID_IDIRECTINPUTDEVICE8A) else {
        release(real_w);
        return None;
    };
    let fail = |why: Option<Text<400>>| {
        if let Some(w) = why {
            log!("{}", w.as_str());
        }
        release(real_a);
        release(real_w);
        None
    };
    let mut inst: DIDEVICEINSTANCEW = core::mem::zeroed();
    inst.dwSize = core::mem::size_of::<DIDEVICEINSTANCEW>() as u32;
    if (vt::<DevVtbl>(real_w).GetDeviceInfo)(real_w, &mut inst as *mut _ as P) < 0 {
        return fail(None);
    }
    let Some((vid, pid)) = vid_pid(&inst.guidProduct) else {
        return fail(None); // not a HID device (keyboard, mouse)
    };
    let name = &inst.tszProductName[..wlen(inst.tszProductName.as_ptr(), MAX_PATH)];
    let path = device_path(real_w);
    let (pad, how, bound) = match resolve(real_w, &inst, &path, en) {
        Ok(x) => x,
        Err(why) => return fail(Some(text!(400, "{} ({:04x}:{:04x}) left to Wine: {}; path {}", W(name), vid, pid, why, W(&path)))),
    };

    let mut objs: Vec<(u32, u32, Guid, u16, u16)> = Vec::new();
    for kind in [DIDFT_AXIS, DIDFT_POV, DIDFT_BUTTON] {
        let hr = (vt::<DevVtbl>(real_w).EnumObjects)(real_w, collect_object as *mut c_void, &mut objs as *mut _ as P, kind);
        if hr < 0 {
            return fail(Some(text!(400, "pad {}: {}: EnumObjects failed {:#x}; left to Wine", pad, W(name), hr)));
        }
    }
    let (layout, sources_of) = match classify(&objs) {
        Ok(x) => x,
        Err(e) => return fail(Some(text!(400, "pad {}: {}: unknown object layout {:?} ({} objects); left to Wine", pad, W(name), e, objs.len()))),
    };
    let mut eobjs = Vec::with_capacity(objs.len());
    for (o, src) in objs.iter().zip(sources_of) {
        let mut props = ObjProps { bit_size: 1, logical_min: 0, logical_max: 1, range_min: 0, range_max: 0, deadzone: 0, saturation: 10000 };
        if !matches!(src, Source::Button(_)) {
            let usage = if matches!(src, Source::Pov) { U_HAT } else { o.4 };
            let Some((bits, lmin, lmax)) = layout.logical(PAGE_GENERIC, usage) else {
                return fail(Some(text!(400, "pad {}: {}: no logical range for usage {:#x}; left to Wine", pad, W(name), usage)));
            };
            if version >= 0x0800 {
                if let Some((wl, wh)) = get_range(real_w, DIPROP_LOGICALRANGE, o.0) {
                    if (wl, wh) != (lmin, lmax) {
                        return fail(Some(text!(400, "pad {}: {}: usage {:#x} logical range {}..{}, expected {}..{} ({}); left to Wine", pad, W(name), usage, wl, wh, lmin, lmax, layout.name())));
                    }
                }
            }
            let (rmin, rmax) = get_range(real_w, DIPROP_RANGE, o.0).unwrap_or((0, 65535));
            let mut d = DIPROPDWORD { diph: DIPROPHEADER { dwSize: 20, dwHeaderSize: 16, dwObj: o.0, dwHow: DIPH_BYID }, dwData: 0 };
            let dz = if (vt::<DevVtbl>(real_w).GetProperty)(real_w, DIPROP_DEADZONE as *const Guid, &mut d as *mut _ as P) >= 0 { d.dwData } else { 0 };
            d.dwData = 10000;
            let sat = if (vt::<DevVtbl>(real_w).GetProperty)(real_w, DIPROP_SATURATION as *const Guid, &mut d as *mut _ as P) >= 0 { d.dwData } else { 10000 };
            props = ObjProps { bit_size: bits, logical_min: lmin, logical_max: lmax, range_min: rmin, range_max: rmax, deadzone: dz as i32, saturation: sat as i32 };
        }
        eobjs.push(EngObj {
            dev: DevObj { ty: o.0, ofs: o.1, guid: object_instance_guid(&o.2) },
            page: o.3,
            usage: o.4,
            source: src,
            props,
            app_data: usize::MAX,
        });
    }
    let is_gamepad = is_gamepad_type(inst.dwDevType, version);
    // the ranges come with the pad's source at the first read (follow_source)
    let mut eng = Engine::new(layout, eobjs, version, is_gamepad, crate::pad::Ranges::APP);
    let mut b = DIPROPDWORD { diph: DIPROPHEADER { dwSize: 20, dwHeaderSize: 16, dwObj: 0, dwHow: DIPH_DEVICE }, dwData: 0 };
    if (vt::<DevVtbl>(real_w).GetProperty)(real_w, DIPROP_BUFFERSIZE as *const Guid, &mut b as *mut _ as P) >= 0 {
        eng.queue.set_buffer_size(b.dwData);
    }
    let direct = sources::direct();
    let nobj = eng.objs.len();

    // force feedback: offered here unless switched off or Wine's device has its own (then it stays
    // Wine's, as before)
    let mut caps: DIDEVCAPS = core::mem::zeroed();
    caps.dwSize = core::mem::size_of::<DIDEVCAPS>() as u32;
    let wine_ff = (vt::<DevVtbl>(real_w).GetCapabilities)(real_w, &mut caps as *mut _ as P) >= 0 && caps.dwFlags & fx::DIDC_FORCEFEEDBACK != 0;
    let setting_on = sources::ff_on();
    let ff_on = !wine_ff && setting_on;
    let mut g = DIPROPDWORD { diph: DIPROPHEADER { dwSize: 20, dwHeaderSize: 16, dwObj: 0, dwHow: DIPH_DEVICE }, dwData: 10000 };
    let gain = if (vt::<DevVtbl>(real_w).GetProperty)(real_w, DIPROP_FFGAIN as *const Guid, &mut g as *mut _ as P) >= 0 { g.dwData } else { 10000 };
    let objrefs: Vec<ObjRef> = objs.iter().map(|o| ObjRef { ty: o.0, ofs: o.1, page: o.3, usage: o.4 }).collect();
    let mut act = [0u32; 2];
    for (a, o) in act.iter_mut().zip(objrefs.iter().filter(|o| o.is_actuator())) {
        *a = o.ty;
    }
    let p = Box::new(Proxy {
        vtbl_w: &VTBL_W,
        vtbl_a: &VTBL_A,
        refs: AtomicU32::new(1),
        real_w,
        real_a,
        pad,
        guid: *guid,
        version,
        seq: seq.clone(),
        name: text!(128, "{}", W(name)),
        st: Lock::new(State {
            eng,
            direct,
            forced_wine: false,
            acquired: false,
            event: 0,
            token: 0,
            bound: Binding::new(bound),
            unbound: false,
            data: Cursor::default(),
            taps: Cursor::default(),
            prev_pressed: 0,
            pad: Pad::NEUTRAL,
            have_pad: false,
            size_warned: false,
            diff_id: (0, 0),
            diff_since: 0,
            rest_id: None,
            rest_since: 0,
            rest_last: 0,
            ff: FfDev::new(gain, direct),
            coop_exclusive: false,
            ff_excl: false,
        }),
        watch_gen: AtomicU32::new(0),
        thread: Lock::new(0),
        ff_on,
        owner: NEXT_OWNER.fetch_add(1, Ordering::Relaxed),
        objrefs,
        act,
        internal: AtomicU32::new(1),
        released: AtomicBool::new(false),
    });
    log!(
        "pad {} ({}): wrapped {} ({:04x}:{:04x}, {} layout, {} objects, DirectInput {:#06x}, {}), source {}; path {}",
        pad,
        how,
        p.name.as_str(),
        vid,
        pid,
        layout.name(),
        nobj,
        version,
        if ansi { "A" } else { "W" },
        if direct { "direct (ring file)" } else { "Wine" },
        W(&path)
    );
    let why = if wine_ff {
        "left to Wine (its device has force feedback)"
    } else if !setting_on {
        "off (DD_DIRECTCONTROLLER_DINPUT_FF=0)"
    } else {
        "offered by this DLL: 11 effect types, X/Y actuators, motor levels to Wine's xinput"
    };
    log!("pad {}: {}: DirectInput force feedback {}", pad, p.name.as_str(), why);
    if ff_on {
        ffrt::start();
    }
    let raw = Box::into_raw(p);
    REGISTRY.lock().push(raw as usize);
    Some(if ansi { (*raw).iface_a() } else { (*raw).iface_w() })
}

// ---- the background thread's visits ----------------------------------------------------------

/// Every live wrapper, each held (an internal reference) until `f` returns.
fn visit(mut f: impl FnMut(&Proxy)) {
    let list: Vec<usize> = {
        let r = REGISTRY.lock();
        r.iter()
            .copied()
            .filter(|p| {
                let p = unsafe { &*(*p as *const Proxy) };
                if p.released.load(Ordering::Acquire) {
                    return false;
                }
                p.internal.fetch_add(1, Ordering::AcqRel);
                true
            })
            .collect()
    };
    for p in list {
        let p = p as *const Proxy;
        f(unsafe { &*p });
        unsafe { Proxy::internal_release(p) };
    }
}

/// The mode file changed (sources::apply_mode, right after it published the mode): every device
/// switches now, under its lock, so the switch is serialised with its data calls: Wine's queue is
/// emptied of what it collected while this DLL answered here, not at the game's next read (which
/// would also drop what came after the switch); effects follow at once.
pub fn mode_changed() {
    visit(|p| {
        let mut st = p.st.lock();
        if !p.released.load(Ordering::Acquire) {
            p.mode(&mut st);
        }
    });
}

/// The background thread, every 250 ms: a device whose effects play on the engine has its exclusive
/// acquisition checked through Wine (Wine unacquires it when the window loses the foreground; a game
/// that makes no call meanwhile would keep its effects playing). Lost: they are unloaded.
pub fn ff_checks() {
    visit(|p| {
        if !p.ff_on {
            return;
        }
        let mut guard = p.st.lock();
        let st = &mut *guard;
        if st.ff_excl && st.ff.direct && st.ff.effects.iter().any(|e| e.play.is_some_and(|pl| !pl.suspended)) {
            p.ff_exclusive(st);
        }
    });
}

/// DD_DIRECTCONTROLLER_MEASURE: the at-rest checks (background thread, about once a second).
pub fn at_rest_checks() {
    visit(|p| p.at_rest());
}

// ---- the vtables -----------------------------------------------------------------------------

fn is_device_a(iid: &Guid) -> bool {
    *iid == IID_IDIRECTINPUTDEVICEA || *iid == IID_IDIRECTINPUTDEVICE2A || *iid == IID_IDIRECTINPUTDEVICE7A || *iid == IID_IDIRECTINPUTDEVICE8A
}

fn is_device_w(iid: &Guid) -> bool {
    *iid == IID_IUNKNOWN || *iid == IID_IDIRECTINPUTDEVICEW || *iid == IID_IDIRECTINPUTDEVICE2W || *iid == IID_IDIRECTINPUTDEVICE7W || *iid == IID_IDIRECTINPUTDEVICE8W
}

unsafe fn query(p: &Proxy, iid: *const Guid, out: *mut P) -> HResult {
    if iid.is_null() || out.is_null() {
        return E_POINTER;
    }
    if is_device_a(&*iid) {
        p.refs.fetch_add(1, Ordering::AcqRel);
        *out = p.iface_a();
        return DI_OK;
    }
    if is_device_w(&*iid) {
        p.refs.fetch_add(1, Ordering::AcqRel);
        *out = p.iface_w();
        return DI_OK;
    }
    E_NOINTERFACE
}

unsafe fn release_proxy(p: &Proxy) -> u32 {
    let n = p.refs.fetch_sub(1, Ordering::AcqRel).wrapping_sub(1);
    if n == 0 {
        {
            // Wine: Release unacquires (unloading the effects of an exclusive device) and its effect
            // objects keep the device alive; here its effects leave the engine (their motors stop)
            // and the objects that are still around read the device as not acquired from now on
            let mut st = p.st.lock();
            if p.ff_on {
                st.ff.detach(&mut p.rt());
                st.ff_excl = false;
            }
            p.released.store(true, Ordering::Release);
        }
        {
            let me = p as *const Proxy as usize;
            REGISTRY.lock().retain(|x| *x != me);
        }
        let watcher_ended = p.stop_watcher();
        let pad = p.pad;
        release(p.real_a);
        release(p.real_w);
        if !watcher_ended {
            log!("pad {}: the watcher thread did not end within 2 s; it frees the wrapper when it does", pad);
        }
        Proxy::internal_release(p);
    }
    n
}

impl Proxy {
    /// Drops an internal reference (the game's references together, one effect object's, a watcher's
    /// or a background visit's); the last one frees the wrapper.
    ///
    /// # Safety
    /// `p` is a live wrapper and the caller owns the reference it drops.
    pub(super) unsafe fn internal_release(p: *const Proxy) {
        if (*p).internal.fetch_sub(1, Ordering::AcqRel) == 1 {
            drop(Box::from_raw(p as *mut Proxy));
        }
    }
}

macro_rules! fwd {
    ($w:ident, $a:ident, $field:ident, ($($arg:ident: $t:ty),*) -> $r:ty) => {
        unsafe extern "system" fn $w(this: P, $($arg: $t),*) -> $r {
            let p = from_w(this);
            (vt::<DevVtbl>(p.real_w).$field)(p.real_w, $($arg),*)
        }
        unsafe extern "system" fn $a(this: P, $($arg: $t),*) -> $r {
            let p = from_a(this);
            (vt::<DevVtbl>(p.real_a).$field)(p.real_a, $($arg),*)
        }
    };
}

macro_rules! own {
    ($w:ident, $a:ident, $method:ident, ($($arg:ident: $t:ty),*) -> $r:ty) => {
        unsafe extern "system" fn $w(this: P, $($arg: $t),*) -> $r {
            let p = from_w(this);
            p.$method(p.real_w, $($arg),*)
        }
        unsafe extern "system" fn $a(this: P, $($arg: $t),*) -> $r {
            let p = from_a(this);
            p.$method(p.real_a, $($arg),*)
        }
    };
}

unsafe extern "system" fn qi_w(this: P, iid: *const Guid, out: *mut P) -> HResult {
    query(from_w(this), iid, out)
}
unsafe extern "system" fn qi_a(this: P, iid: *const Guid, out: *mut P) -> HResult {
    query(from_a(this), iid, out)
}
unsafe extern "system" fn addref_w(this: P) -> u32 {
    from_w(this).refs.fetch_add(1, Ordering::AcqRel) + 1
}
unsafe extern "system" fn addref_a(this: P) -> u32 {
    from_a(this).refs.fetch_add(1, Ordering::AcqRel) + 1
}
unsafe extern "system" fn release_w(this: P) -> u32 {
    release_proxy(from_w(this))
}
unsafe extern "system" fn release_a(this: P) -> u32 {
    release_proxy(from_a(this))
}

own!(caps_w, caps_a, get_caps, (c: P) -> HResult);
own!(enumobj_w, enumobj_a, enum_objects, (cb: P, ctx: P, flags: u32) -> HResult);
own!(getprop_w, getprop_a, get_property, (g: *const Guid, h: P) -> HResult);
own!(setprop_w, setprop_a, set_property, (g: *const Guid, h: P) -> HResult);
own!(acquire_w, acquire_a, acquire, () -> HResult);
own!(unacquire_w, unacquire_a, unacquire, () -> HResult);
own!(state_w, state_a, get_device_state, (size: u32, data: P) -> HResult);
own!(data_w, data_a, get_device_data, (size: u32, data: P, count: *mut u32, flags: u32) -> HResult);
own!(format_w, format_a, set_data_format, (fmt: P) -> HResult);
own!(event_w, event_a, set_event, (h: P) -> HResult);
own!(coop_w, coop_a, set_coop, (hwnd: P, flags: u32) -> HResult);
own!(objinfo_w, objinfo_a, object_info, (inst: P, obj: u32, how: u32) -> HResult);
own!(devinfo_w, devinfo_a, device_info, (inst: P) -> HResult);
fwd!(cpl_w, cpl_a, RunControlPanel, (hwnd: P, flags: u32) -> HResult);
fwd!(init_w, init_a, Initialize, (hinst: P, ver: u32, g: *const Guid) -> HResult);
own!(cefx_w, cefx_a, create_effect, (g: *const Guid, params: P, out: *mut P, outer: P) -> HResult);
own!(enumfx_w, enumfx_a, enum_effects, (cb: P, ctx: P, ty: u32) -> HResult);
own!(fxinfo_w, fxinfo_a, effect_info, (info: P, g: *const Guid) -> HResult);
own!(ffstate_w, ffstate_a, ff_state, (out: *mut u32) -> HResult);
own!(ffcmd_w, ffcmd_a, ff_command, (cmd: u32) -> HResult);
own!(enumcfx_w, enumcfx_a, enum_created, (cb: P, ctx: P, flags: u32) -> HResult);
fwd!(escape_w, escape_a, Escape, (e: P) -> HResult);
own!(poll_w, poll_a, poll, () -> HResult);
fwd!(send_w, send_a, SendDeviceData, (size: u32, data: P, count: *mut u32, flags: u32) -> HResult);
fwd!(enumfile_w, enumfile_a, EnumEffectsInFile, (name: P, cb: P, ctx: P, flags: u32) -> HResult);
fwd!(writefile_w, writefile_a, WriteEffectToFile, (name: P, n: u32, fx: P, flags: u32) -> HResult);
fwd!(buildmap_w, buildmap_a, BuildActionMap, (fmt: P, user: P, flags: u32) -> HResult);
own!(setmap_w, setmap_a, set_action_map, (fmt: P, user: P, flags: u32) -> HResult);
fwd!(image_w, image_a, GetImageInfo, (h: P) -> HResult);

static VTBL_W: DevVtbl = DevVtbl {
    QueryInterface: qi_w,
    AddRef: addref_w,
    Release: release_w,
    GetCapabilities: caps_w,
    EnumObjects: enumobj_w,
    GetProperty: getprop_w,
    SetProperty: setprop_w,
    Acquire: acquire_w,
    Unacquire: unacquire_w,
    GetDeviceState: state_w,
    GetDeviceData: data_w,
    SetDataFormat: format_w,
    SetEventNotification: event_w,
    SetCooperativeLevel: coop_w,
    GetObjectInfo: objinfo_w,
    GetDeviceInfo: devinfo_w,
    RunControlPanel: cpl_w,
    Initialize: init_w,
    CreateEffect: cefx_w,
    EnumEffects: enumfx_w,
    GetEffectInfo: fxinfo_w,
    GetForceFeedbackState: ffstate_w,
    SendForceFeedbackCommand: ffcmd_w,
    EnumCreatedEffectObjects: enumcfx_w,
    Escape: escape_w,
    Poll: poll_w,
    SendDeviceData: send_w,
    EnumEffectsInFile: enumfile_w,
    WriteEffectToFile: writefile_w,
    BuildActionMap: buildmap_w,
    SetActionMap: setmap_w,
    GetImageInfo: image_w,
};

static VTBL_A: DevVtbl = DevVtbl {
    QueryInterface: qi_a,
    AddRef: addref_a,
    Release: release_a,
    GetCapabilities: caps_a,
    EnumObjects: enumobj_a,
    GetProperty: getprop_a,
    SetProperty: setprop_a,
    Acquire: acquire_a,
    Unacquire: unacquire_a,
    GetDeviceState: state_a,
    GetDeviceData: data_a,
    SetDataFormat: format_a,
    SetEventNotification: event_a,
    SetCooperativeLevel: coop_a,
    GetObjectInfo: objinfo_a,
    GetDeviceInfo: devinfo_a,
    RunControlPanel: cpl_a,
    Initialize: init_a,
    CreateEffect: cefx_a,
    EnumEffects: enumfx_a,
    GetEffectInfo: fxinfo_a,
    GetForceFeedbackState: ffstate_a,
    SendForceFeedbackCommand: ffcmd_a,
    EnumCreatedEffectObjects: enumcfx_a,
    Escape: escape_a,
    Poll: poll_a,
    SendDeviceData: send_a,
    EnumEffectsInFile: enumfile_a,
    WriteEffectToFile: writefile_a,
    BuildActionMap: buildmap_a,
    SetActionMap: setmap_a,
    GetImageInfo: image_a,
};
