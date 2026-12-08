//! Based on Bannerlator's BANNERIN-DInput (The412Banner/Bannerlator, GPL-3.0).
//!
//! Wine's own DirectInput, loaded from the renamed copy of its builtin DLL launch.sh puts next to
//! ours (system32 / syswow64): dd-directcontroller-wine-dinput8.dll for dinput8.dll,
//! dd-directcontroller-wine-dinput.dll for dinput.dll. Loaded on first use, never unloaded (it owns
//! every object we hand out). A copy that turns out to be one of our own DLLs is refused.
//!
//! DD_DIRECTCONTROLLER_DINPUT_WINE8 / _WINE7   other DLL names (diagnosis and tests)

use core::ffi::c_void;
use core::sync::atomic::{AtomicU32, AtomicUsize, Ordering};

use super::ffi::*;
use super::rt::{env, W};
use crate::guid::*;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Flavor {
    /// dinput.dll (DirectInput 3 to 7)
    D7,
    /// dinput8.dll
    D8,
}

impl Flavor {
    pub fn dll(&self) -> &'static str {
        match self {
            Flavor::D7 => "dinput.dll",
            Flavor::D8 => "dinput8.dll",
        }
    }
}

pub const WINE_DINPUT8: &str = "dd-directcontroller-wine-dinput8.dll";
pub const WINE_DINPUT: &str = "dd-directcontroller-wine-dinput.dll";

/// The file carries our log prefix (only our DLLs do).
fn is_ours(path: &[WCHAR]) -> bool {
    let f = unsafe {
        CreateFileW(path.as_ptr(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, core::ptr::null_mut(), OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, core::ptr::null_mut())
    };
    if f == INVALID_HANDLE_VALUE {
        return false;
    }
    let marker = super::log::PREFIX.as_bytes();
    let mut buf = alloc::vec![0u8; 65536 + marker.len()];
    let mut keep = 0usize;
    let mut found = false;
    loop {
        let mut got = 0u32;
        let ok = unsafe { ReadFile(f, buf.as_mut_ptr().add(keep) as *mut c_void, 65536, &mut got, core::ptr::null_mut()) };
        if ok == 0 || got == 0 {
            break;
        }
        let n = keep + got as usize;
        if buf[..n].windows(marker.len()).any(|w| w == marker) {
            found = true;
            break;
        }
        keep = (marker.len() - 1).min(n);
        buf.copy_within(n - keep..n, 0);
    }
    unsafe { CloseHandle(f) };
    found
}

pub type DirectInput8CreateFn = unsafe extern "system" fn(P, u32, *const Guid, *mut P, P) -> HResult;
pub type DirectInputCreateExFn = unsafe extern "system" fn(P, u32, *const Guid, *mut P, P) -> HResult;
pub type DllGetClassObjectFn = unsafe extern "system" fn(*const Guid, *const Guid, *mut P) -> HResult;
type P = *mut c_void;

pub struct RealDll {
    pub module: HMODULE,
    pub create: usize,
    pub get_class: usize,
}

struct Slot {
    state: AtomicU32, // 0 not tried, 1 loading, 2 done
    module: AtomicUsize,
    create: AtomicUsize,
    get_class: AtomicUsize,
}

static D7: Slot = Slot { state: AtomicU32::new(0), module: AtomicUsize::new(0), create: AtomicUsize::new(0), get_class: AtomicUsize::new(0) };
static D8: Slot = Slot { state: AtomicU32::new(0), module: AtomicUsize::new(0), create: AtomicUsize::new(0), get_class: AtomicUsize::new(0) };

fn load(flavor: Flavor, s: &Slot) {
    let (default, var, create_name): (&str, *const u16, &[u8]) = match flavor {
        Flavor::D8 => (WINE_DINPUT8, wide!("DD_DIRECTCONTROLLER_DINPUT_WINE8"), b"DirectInput8Create\0"),
        Flavor::D7 => (WINE_DINPUT, wide!("DD_DIRECTCONTROLLER_DINPUT_WINE7"), b"DirectInputCreateEx\0"),
    };
    let mut name: alloc::vec::Vec<u16> = env(var).unwrap_or_else(|| default.encode_utf16().collect());
    name.push(0);
    let mut m = unsafe { LoadLibraryExW(name.as_ptr(), core::ptr::null_mut(), LOAD_LIBRARY_SEARCH_SYSTEM32) };
    if m.is_null() {
        m = unsafe { LoadLibraryExW(name.as_ptr(), core::ptr::null_mut(), 0) };
    }
    let shown = W(&name[..name.len() - 1]);
    if m.is_null() {
        log!("{}: Wine's DirectInput ({}) did not load; DirectInput is unavailable in this process", flavor.dll(), shown);
        return;
    }
    let mut path = [0u16; MAX_PATH];
    let n = (unsafe { GetModuleFileNameW(m, path.as_mut_ptr(), MAX_PATH as u32) } as usize).min(MAX_PATH - 1);
    if m == super::exports::module() || (n > 0 && is_ours(&path[..n + 1])) {
        log!("{}: {} is one of our own DLLs, not Wine's DirectInput; DirectInput is unavailable in this process", flavor.dll(), W(&path[..n]));
        unsafe { FreeLibrary(m) };
        return;
    }
    let c = unsafe { GetProcAddress(m, create_name.as_ptr()) };
    let g = unsafe { GetProcAddress(m, b"DllGetClassObject\0".as_ptr()) };
    log!(
        "{}: forwarding to Wine's DirectInput {}{}{}",
        flavor.dll(),
        W(&path[..n.min(MAX_PATH)]),
        if c.is_null() { " (no create entry point!)" } else { "" },
        if g.is_null() { " (no DllGetClassObject!)" } else { "" }
    );
    s.module.store(m as usize, Ordering::Relaxed);
    s.create.store(c as usize, Ordering::Relaxed);
    s.get_class.store(g as usize, Ordering::Relaxed);
}

/// Wine's DirectInput for `flavor`, loaded on first use (None if it cannot be loaded).
pub fn get(flavor: Flavor) -> Option<RealDll> {
    let s = match flavor {
        Flavor::D7 => &D7,
        Flavor::D8 => &D8,
    };
    if s.state.load(Ordering::Acquire) != 2 {
        if s.state.compare_exchange(0, 1, Ordering::AcqRel, Ordering::Acquire).is_ok() {
            load(flavor, s);
            s.state.store(2, Ordering::Release);
        } else {
            while s.state.load(Ordering::Acquire) != 2 {
                unsafe { Sleep(0) };
            }
        }
    }
    let m = s.module.load(Ordering::Relaxed);
    if m == 0 {
        return None;
    }
    Some(RealDll { module: m as HMODULE, create: s.create.load(Ordering::Relaxed), get_class: s.get_class.load(Ordering::Relaxed) })
}
