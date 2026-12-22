//! Based on Bannerlator's BANNERIN-DInput (The412Banner/Bannerlator, GPL-3.0).
//!
//! The IDirectInput wrapper: one object with Wine's interface set (IDirectInput7A/W for
//! dinput.dll, IDirectInput8A/W for dinput8.dll; dlls/dinput/dinput.c), each method forwarded to
//! the same interface of Wine's object, except device creation: a device Wine creates for a
//! DroidDeck pad is handed out wrapped (device.rs). EnumDevicesBySemantics hands its callback the
//! wrapped device too. EnumDevices with DIEDFL_FORCEFEEDBACK also lists the pads this DLL gives
//! force feedback (Wine filters on its own devices' guidFFDriver, which those pads lack); otherwise
//! device lists, GUIDs and every other answer stay Wine's.

use alloc::boxed::Box;
use alloc::sync::Arc;
use alloc::vec::Vec;
use core::mem::offset_of;
use core::sync::atomic::{AtomicU32, Ordering};

use super::com::*;
use super::device;
use super::real::Flavor;
use crate::guid::*;

#[repr(C)]
pub struct DInput {
    v7a: *const DI7Vtbl,
    v7w: *const DI7Vtbl,
    v8a: *const DI8Vtbl,
    v8w: *const DI8Vtbl,
    refs: AtomicU32,
    flavor: Flavor,
    real_a: P,
    real_w: P,
    version: AtomicU32,
    seq: Arc<AtomicU32>,
}

unsafe impl Send for DInput {}
unsafe impl Sync for DInput {}

impl DInput {
    /// Wine's own device list and device creation (for working out which pad a device is), through
    /// the vtable type of the interface `real_w` is (IDirectInput7W's table is one entry shorter).
    fn enumerator(&self) -> device::Enumerator {
        let (enum_devices, create) = match self.flavor {
            Flavor::D7 => {
                let v = unsafe { vt::<DI7Vtbl>(self.real_w) };
                (v.EnumDevices, v.CreateDevice)
            }
            Flavor::D8 => {
                let v = unsafe { vt::<DI8Vtbl>(self.real_w) };
                (v.EnumDevices, v.CreateDevice)
            }
        };
        device::Enumerator { di_w: self.real_w, enum_devices, create }
    }

    fn i7a(&self) -> P {
        &self.v7a as *const _ as P
    }
    fn i7w(&self) -> P {
        &self.v7w as *const _ as P
    }
    fn i8a(&self) -> P {
        &self.v8a as *const _ as P
    }
    fn i8w(&self) -> P {
        &self.v8w as *const _ as P
    }
}

unsafe fn from_7a<'a>(p: P) -> &'a DInput {
    &*((p as *const u8).sub(offset_of!(DInput, v7a)) as *const DInput)
}
unsafe fn from_7w<'a>(p: P) -> &'a DInput {
    &*((p as *const u8).sub(offset_of!(DInput, v7w)) as *const DInput)
}
unsafe fn from_8a<'a>(p: P) -> &'a DInput {
    &*((p as *const u8).sub(offset_of!(DInput, v8a)) as *const DInput)
}
unsafe fn from_8w<'a>(p: P) -> &'a DInput {
    &*((p as *const u8).sub(offset_of!(DInput, v8w)) as *const DInput)
}

/// Wrap Wine's DirectInput object `real` (any of its interfaces; the caller keeps its reference).
/// `version` = the version it was initialised with (0 = not yet: COM creation). Returns our
/// object's IUnknown (its W interface) with one reference, or None.
pub unsafe fn wrap(real: P, flavor: Flavor, version: u32) -> Option<P> {
    let (ia, iw) = match flavor {
        Flavor::D7 => (IID_IDIRECTINPUT7A, IID_IDIRECTINPUT7W),
        Flavor::D8 => (IID_IDIRECTINPUT8A, IID_IDIRECTINPUT8W),
    };
    let real_w = qi(real, &iw)?;
    let Some(real_a) = qi(real, &ia) else {
        release(real_w);
        return None;
    };
    let d = Box::new(DInput {
        v7a: &VTBL_7A,
        v7w: &VTBL_7W,
        v8a: &VTBL_8A,
        v8w: &VTBL_8W,
        refs: AtomicU32::new(1),
        flavor,
        real_a,
        real_w,
        version: AtomicU32::new(version),
        seq: Arc::new(AtomicU32::new(1)),
    });
    let raw = Box::into_raw(d);
    Some(match flavor {
        Flavor::D7 => (*raw).i7w(),
        Flavor::D8 => (*raw).i8w(),
    })
}

unsafe fn query(d: &DInput, iid: *const Guid, out: *mut P) -> HResult {
    if iid.is_null() || out.is_null() {
        return E_POINTER;
    }
    *out = core::ptr::null_mut();
    let iid = &*iid;
    let ours = match d.flavor {
        Flavor::D7 => {
            if *iid == IID_IDIRECTINPUTA || *iid == IID_IDIRECTINPUT2A || *iid == IID_IDIRECTINPUT7A {
                Some(d.i7a())
            } else if *iid == IID_IUNKNOWN || *iid == IID_IDIRECTINPUTW || *iid == IID_IDIRECTINPUT2W || *iid == IID_IDIRECTINPUT7W {
                Some(d.i7w())
            } else {
                None
            }
        }
        Flavor::D8 => {
            if *iid == IID_IDIRECTINPUT8A {
                Some(d.i8a())
            } else if *iid == IID_IUNKNOWN || *iid == IID_IDIRECTINPUT8W {
                Some(d.i8w())
            } else {
                None
            }
        }
    };
    if let Some(p) = ours {
        d.refs.fetch_add(1, Ordering::AcqRel);
        *out = p;
        return DI_OK;
    }
    // anything else (IDirectInputJoyConfig8, ...) is Wine's own interface
    (vt::<UnknownVtbl>(d.real_w).QueryInterface)(d.real_w, iid, out)
}

unsafe fn addref_d(d: &DInput) -> u32 {
    d.refs.fetch_add(1, Ordering::AcqRel) + 1
}

unsafe fn release_d(d: &DInput) -> u32 {
    let n = d.refs.fetch_sub(1, Ordering::AcqRel).wrapping_sub(1);
    if n == 0 {
        release(d.real_a);
        release(d.real_w);
        drop(Box::from_raw(d as *const DInput as *mut DInput));
    }
    n
}

/// After Wine created a device: wrap it if it is a DroidDeck pad.
unsafe fn maybe_wrap(d: &DInput, out: *mut P, ansi: bool, guid: *const Guid) {
    if out.is_null() || (*out).is_null() || guid.is_null() {
        return;
    }
    let version = d.version.load(Ordering::Acquire);
    if version == 0 {
        return;
    }
    if let Some(p) = device::try_wrap(*out, ansi, &*guid, version, &d.seq, &d.enumerator()) {
        release(*out);
        *out = p;
    }
}

unsafe fn initialized(d: &DInput, hr: HResult, version: u32) -> HResult {
    if hr >= 0 {
        let _ = d.version.compare_exchange(0, version, Ordering::AcqRel, Ordering::Acquire);
    }
    hr
}

// ---- EnumDevices with DIEDFL_FORCEFEEDBACK -----------------------------------------------------

const DIEDFL_FORCEFEEDBACK: u32 = 0x100;
/// DIDEVICEINSTANCEW, the largest instance a callback gets (DIDEVICEINSTANCEA is 580 bytes)
const INSTANCE_MAX: usize = 1100;

type EnumDevCb = unsafe extern "system" fn(P, P) -> i32;
type EnumFn = unsafe extern "system" fn(P, u32, P, P, u32) -> HResult;

unsafe extern "system" fn collect_guid(inst: P, ctx: P) -> i32 {
    if !inst.is_null() {
        // guidInstance at offset 4 in DIDEVICEINSTANCEA and W alike
        (*(ctx as *mut Vec<Guid>)).push(core::ptr::read_unaligned((inst as *const u8).add(4) as *const Guid));
    }
    1 // DIENUM_CONTINUE
}

unsafe extern "system" fn collect_inst(inst: P, ctx: P) -> i32 {
    if !inst.is_null() {
        let size = (*(inst as *const u32) as usize).min(INSTANCE_MAX);
        let mut buf = alloc::vec![0u32; INSTANCE_MAX / 4];
        core::ptr::copy_nonoverlapping(inst as *const u8, buf.as_mut_ptr() as *mut u8, size);
        (*(ctx as *mut Vec<Vec<u32>>)).push(buf);
    }
    1
}

/// EnumDevices with DIEDFL_FORCEFEEDBACK: Wine's own force-feedback devices plus the pads this DLL
/// offers force feedback for, in Wine's order (one listing without the flag, filtered after it, so
/// working out which pad a device is never runs inside one of Wine's enumerations).
unsafe fn enum_ff(d: &DInput, real: P, enum_fn: EnumFn, ansi: bool, ty: u32, cb: P, ctx: P, flags: u32) -> HResult {
    let mut wine_ff: Vec<Guid> = Vec::new();
    let hr = enum_fn(real, ty, collect_guid as P, &mut wine_ff as *mut Vec<Guid> as P, flags);
    if hr < 0 {
        return hr;
    }
    let mut all: Vec<Vec<u32>> = Vec::new();
    let hr = enum_fn(real, ty, collect_inst as P, &mut all as *mut Vec<Vec<u32>> as P, flags & !DIEDFL_FORCEFEEDBACK);
    if hr < 0 {
        return hr;
    }
    let en = d.enumerator();
    let app: EnumDevCb = core::mem::transmute::<P, EnumDevCb>(cb);
    let mut ours = 0u32;
    for mut buf in all {
        let inst = buf.as_mut_ptr() as P;
        let guid = core::ptr::read_unaligned((inst as *const u8).add(4) as *const Guid);
        if wine_ff.contains(&guid) {
            if app(inst, ctx) == DIENUM_STOP {
                break;
            }
            continue;
        }
        // guidProduct at offset 20: only HID devices can be DroidDeck pads
        let product = core::ptr::read_unaligned((inst as *const u8).add(20) as *const Guid);
        if product.d4 != PIDVID_D4 {
            continue;
        }
        let mut dev: P = core::ptr::null_mut();
        if (en.create)(en.di_w, &guid, &mut dev, core::ptr::null_mut()) < 0 || dev.is_null() {
            continue;
        }
        let pad = device::ff_offered(dev, &en);
        release(dev);
        if pad.is_none() {
            continue;
        }
        device::set_ff_driver(inst, ansi);
        ours += 1;
        if app(inst, ctx) == DIENUM_STOP {
            break;
        }
    }
    log!("EnumDevices with DIEDFL_FORCEFEEDBACK (type {:#x}, flags {:#x}): {} of Wine's own, {} DroidDeck pad(s) with this DLL's force feedback -> {:#x}", ty, flags, wine_ff.len(), ours, hr);
    hr
}

/// Whether EnumDevices takes the force-feedback path (else it is Wine's call as is).
fn ff_enum_wanted(d: &DInput, cb: P, flags: u32) -> bool {
    flags & DIEDFL_FORCEFEEDBACK != 0 && !cb.is_null() && d.version.load(Ordering::Acquire) != 0 && super::sources::ff_on_init()
}

// ---- IDirectInput7A / 7W ---------------------------------------------------------------------

macro_rules! di7 {
    ($from:ident, $real:ident, $ansi:expr, $qi:ident, $ar:ident, $rel:ident, $cd:ident, $ed:ident, $st:ident, $cpl:ident, $init:ident, $fd:ident, $cdx:ident, $vt:ident) => {
        unsafe extern "system" fn $qi(this: P, iid: *const Guid, out: *mut P) -> HResult {
            query($from(this), iid, out)
        }
        unsafe extern "system" fn $ar(this: P) -> u32 {
            addref_d($from(this))
        }
        unsafe extern "system" fn $rel(this: P) -> u32 {
            release_d($from(this))
        }
        unsafe extern "system" fn $cd(this: P, guid: *const Guid, out: *mut P, outer: P) -> HResult {
            let d = $from(this);
            let hr = (vt::<DI7Vtbl>(d.$real).CreateDevice)(d.$real, guid, out, outer);
            if hr >= 0 {
                maybe_wrap(d, out, $ansi, guid);
            }
            hr
        }
        unsafe extern "system" fn $ed(this: P, ty: u32, cb: P, ctx: P, flags: u32) -> HResult {
            let d = $from(this);
            if ff_enum_wanted(d, cb, flags) {
                return enum_ff(d, d.$real, vt::<DI7Vtbl>(d.$real).EnumDevices, $ansi, ty, cb, ctx, flags);
            }
            (vt::<DI7Vtbl>(d.$real).EnumDevices)(d.$real, ty, cb, ctx, flags)
        }
        unsafe extern "system" fn $st(this: P, guid: *const Guid) -> HResult {
            let d = $from(this);
            (vt::<DI7Vtbl>(d.$real).GetDeviceStatus)(d.$real, guid)
        }
        unsafe extern "system" fn $cpl(this: P, owner: P, flags: u32) -> HResult {
            let d = $from(this);
            (vt::<DI7Vtbl>(d.$real).RunControlPanel)(d.$real, owner, flags)
        }
        unsafe extern "system" fn $init(this: P, hinst: P, version: u32) -> HResult {
            let d = $from(this);
            initialized(d, (vt::<DI7Vtbl>(d.$real).Initialize)(d.$real, hinst, version), version)
        }
        unsafe extern "system" fn $fd(this: P, guid: *const Guid, name: P, out: *mut Guid) -> HResult {
            let d = $from(this);
            (vt::<DI7Vtbl>(d.$real).FindDevice)(d.$real, guid, name, out)
        }
        unsafe extern "system" fn $cdx(this: P, guid: *const Guid, iid: *const Guid, out: *mut P, outer: P) -> HResult {
            let d = $from(this);
            let hr = (vt::<DI7Vtbl>(d.$real).CreateDeviceEx)(d.$real, guid, iid, out, outer);
            if hr >= 0 && !iid.is_null() {
                let i = &*iid;
                let a = *i == IID_IDIRECTINPUTDEVICEA || *i == IID_IDIRECTINPUTDEVICE2A || *i == IID_IDIRECTINPUTDEVICE7A || *i == IID_IDIRECTINPUTDEVICE8A;
                let w = *i == IID_IUNKNOWN || *i == IID_IDIRECTINPUTDEVICEW || *i == IID_IDIRECTINPUTDEVICE2W || *i == IID_IDIRECTINPUTDEVICE7W || *i == IID_IDIRECTINPUTDEVICE8W;
                if a || w {
                    maybe_wrap(d, out, a, guid);
                }
            }
            hr
        }
        static $vt: DI7Vtbl = DI7Vtbl {
            QueryInterface: $qi,
            AddRef: $ar,
            Release: $rel,
            CreateDevice: $cd,
            EnumDevices: $ed,
            GetDeviceStatus: $st,
            RunControlPanel: $cpl,
            Initialize: $init,
            FindDevice: $fd,
            CreateDeviceEx: $cdx,
        };
    };
}

di7!(from_7a, real_a, true, qi7a, ar7a, rel7a, cd7a, ed7a, st7a, cpl7a, init7a, fd7a, cdx7a, VTBL_7A);
di7!(from_7w, real_w, false, qi7w, ar7w, rel7w, cd7w, ed7w, st7w, cpl7w, init7w, fd7w, cdx7w, VTBL_7W);

// ---- IDirectInput8A / 8W ---------------------------------------------------------------------

#[repr(C)]
struct SemCtx {
    cb: P,
    ctx: P,
    d: *const DInput,
    ansi: bool,
}

type SemCb = unsafe extern "system" fn(P, P, u32, u32, P) -> i32;

/// Wine's EnumDevicesBySemantics callback stand-in: the device it made goes to the game wrapped.
unsafe extern "system" fn sem_cb(inst: P, dev: P, flags: u32, remaining: u32, ctx: P) -> i32 {
    let c = &*(ctx as *const SemCtx);
    let app: SemCb = core::mem::transmute(c.cb);
    let mut pass = dev;
    let mut ours: P = core::ptr::null_mut();
    if !dev.is_null() && !inst.is_null() {
        // guidInstance is at offset 4 in DIDEVICEINSTANCEA and W alike: the GUID Wine created it with
        let guid = *((inst as *const u8).add(4) as *const Guid);
        let d = &*c.d;
        let version = d.version.load(Ordering::Acquire);
        if version != 0 {
            if let Some(p) = device::try_wrap(dev, c.ansi, &guid, version, &d.seq, &d.enumerator()) {
                ours = p;
                pass = p;
            }
        }
    }
    let r = app(inst, pass, flags, remaining, c.ctx);
    if !ours.is_null() {
        release(ours); // the game AddRef'd it if it keeps it, as with Wine's own device
    }
    r
}

macro_rules! di8 {
    ($from:ident, $real:ident, $ansi:expr, $qi:ident, $ar:ident, $rel:ident, $cd:ident, $ed:ident, $st:ident, $cpl:ident, $init:ident, $fd:ident, $sem:ident, $cfg:ident, $vt:ident) => {
        unsafe extern "system" fn $qi(this: P, iid: *const Guid, out: *mut P) -> HResult {
            query($from(this), iid, out)
        }
        unsafe extern "system" fn $ar(this: P) -> u32 {
            addref_d($from(this))
        }
        unsafe extern "system" fn $rel(this: P) -> u32 {
            release_d($from(this))
        }
        unsafe extern "system" fn $cd(this: P, guid: *const Guid, out: *mut P, outer: P) -> HResult {
            let d = $from(this);
            let hr = (vt::<DI8Vtbl>(d.$real).CreateDevice)(d.$real, guid, out, outer);
            if hr >= 0 {
                maybe_wrap(d, out, $ansi, guid);
            }
            hr
        }
        unsafe extern "system" fn $ed(this: P, ty: u32, cb: P, ctx: P, flags: u32) -> HResult {
            let d = $from(this);
            if ff_enum_wanted(d, cb, flags) {
                return enum_ff(d, d.$real, vt::<DI8Vtbl>(d.$real).EnumDevices, $ansi, ty, cb, ctx, flags);
            }
            (vt::<DI8Vtbl>(d.$real).EnumDevices)(d.$real, ty, cb, ctx, flags)
        }
        unsafe extern "system" fn $st(this: P, guid: *const Guid) -> HResult {
            let d = $from(this);
            (vt::<DI8Vtbl>(d.$real).GetDeviceStatus)(d.$real, guid)
        }
        unsafe extern "system" fn $cpl(this: P, owner: P, flags: u32) -> HResult {
            let d = $from(this);
            (vt::<DI8Vtbl>(d.$real).RunControlPanel)(d.$real, owner, flags)
        }
        unsafe extern "system" fn $init(this: P, hinst: P, version: u32) -> HResult {
            let d = $from(this);
            initialized(d, (vt::<DI8Vtbl>(d.$real).Initialize)(d.$real, hinst, version), version)
        }
        unsafe extern "system" fn $fd(this: P, guid: *const Guid, name: P, out: *mut Guid) -> HResult {
            let d = $from(this);
            (vt::<DI8Vtbl>(d.$real).FindDevice)(d.$real, guid, name, out)
        }
        unsafe extern "system" fn $sem(this: P, user: P, fmt: P, cb: P, ctx: P, flags: u32) -> HResult {
            let d = $from(this);
            if cb.is_null() {
                return (vt::<DI8Vtbl>(d.$real).EnumDevicesBySemantics)(d.$real, user, fmt, cb, ctx, flags);
            }
            let mut c = SemCtx { cb, ctx, d: d as *const DInput, ansi: $ansi };
            (vt::<DI8Vtbl>(d.$real).EnumDevicesBySemantics)(d.$real, user, fmt, sem_cb as P, &mut c as *mut SemCtx as P, flags)
        }
        unsafe extern "system" fn $cfg(this: P, cb: P, params: P, flags: u32, ctx: P) -> HResult {
            let d = $from(this);
            (vt::<DI8Vtbl>(d.$real).ConfigureDevices)(d.$real, cb, params, flags, ctx)
        }
        static $vt: DI8Vtbl = DI8Vtbl {
            QueryInterface: $qi,
            AddRef: $ar,
            Release: $rel,
            CreateDevice: $cd,
            EnumDevices: $ed,
            GetDeviceStatus: $st,
            RunControlPanel: $cpl,
            Initialize: $init,
            FindDevice: $fd,
            EnumDevicesBySemantics: $sem,
            ConfigureDevices: $cfg,
        };
    };
}

di8!(from_8a, real_a, true, qi8a, ar8a, rel8a, cd8a, ed8a, st8a, cpl8a, init8a, fd8a, sem8a, cfg8a, VTBL_8A);
di8!(from_8w, real_w, false, qi8w, ar8w, rel8w, cd8w, ed8w, st8w, cpl8w, init8w, fd8w, sem8w, cfg8w, VTBL_8W);
