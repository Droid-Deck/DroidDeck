//! Based on Bannerlator's BANNERIN-DInput (The412Banner/Bannerlator, GPL-3.0).
//!
//! The HID report Wine's DirectInput reads for a DroidDeck pad, rebuilt from the ring state.
//!
//! The bionic Proton layer reads pads only through winebus' SDL bus (no udev bus), and SDL reads
//! fakeinput's evdev devices with the axis ranges fakeinput's EVIOCGABS gives (crate::pad::Ranges:
//! the app rings' fixed ranges, a Steam virtual pad's own absinfo). Every step between the ring state
//! and the HID report is reproduced from the sources (the runtime pack's SDL2 is the imagefs build
//! Bannerlator ships):
//!
//! * SDL 2.32.6, src/joystick/linux/SDL_sysjoystick.c `AxisCorrect` (no dead zones:
//!   SDL_LINUX_JOYSTICK_DEADZONES is unset) and `HandleHat`, src/joystick/SDL_gamecontroller.c
//!   `HandleJoystickAxis` (the float mapping of a full-range axis onto a 0..32767 trigger).
//! * proton-wine dlls/winebus.sys/bus_sdl.c: a mapped controller (`hid_device_add_gamepad`, hid.c)
//!   puts LEFTX/LEFTY/RIGHTX/RIGHTY on X/Y/RX/RY (Y negated: `-value - 1`, "match XUSB / GIP"),
//!   the triggers on Z/RZ (0..32767), the d-pad on hat 0 and on buttons 11..14, buttons 1..10 for
//!   A B X Y LB RB Back Start LS RS and the Guide button on the vendor page (no DirectInput object).
//!   An unmapped one ("Map Controllers" 0) is SDL's raw joystick: SDL axis i (the present ABS codes
//!   in ascending order, Ranges::joy) on usage X, Y, Z, RX, RY, RZ in order, SDL's button and hat
//!   numbering.
//! * proton-wine dlls/winexinput.sys/main.c: the XInput-compatible HID device DirectInput opens
//!   instead when the Joysticks registry value is "override" (16-bit axes, Z = both triggers).
//!
//! Hat values (winebus hid.c hatswitch_compose): 0 centred, 1 up, then clockwise to 8 up-left.

use crate::scale::mul_div;
use crate::pad::*;

pub const PAGE_GENERIC: u16 = 0x01;
pub const PAGE_BUTTON: u16 = 0x09;
pub const U_X: u16 = 0x30;
pub const U_Y: u16 = 0x31;
pub const U_Z: u16 = 0x32;
pub const U_RX: u16 = 0x33;
pub const U_RY: u16 = 0x34;
pub const U_RZ: u16 = 0x35;
pub const U_HAT: u16 = 0x39;

/// Which HID device Wine's DirectInput opened for the pad.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Layout {
    /// winebus' mapped gamepad (every identity but the Classic DirectInput pad).
    Gamepad,
    /// SDL's raw joystick (the Classic DirectInput pad identity).
    Joystick,
    /// winexinput.sys' XInput HID device (registry "override").
    XInput,
}

impl Layout {
    pub fn name(&self) -> &'static str {
        match self {
            Layout::Gamepad => "gamepad",
            Layout::Joystick => "joystick",
            Layout::XInput => "xinput-hid",
        }
    }

    pub fn button_count(&self) -> usize {
        match self {
            Layout::Gamepad => 14,
            Layout::Joystick => 11,
            Layout::XInput => 10,
        }
    }

    /// The generic-page axis usages, in the order the HID descriptor lists them.
    pub fn axes(&self) -> &'static [u16] {
        match self {
            Layout::Gamepad => &[U_X, U_Y, U_RX, U_RY, U_Z, U_RZ],
            Layout::Joystick => &[U_X, U_Y, U_Z, U_RX, U_RY, U_RZ],
            Layout::XInput => &[U_X, U_Y, U_RX, U_RY, U_Z],
        }
    }

    /// (bit size, logical min, logical max) of an input value, as Wine's hidparse reports them.
    pub fn logical(&self, page: u16, usage: u16) -> Option<(u32, i32, i32)> {
        if page != PAGE_GENERIC {
            return None;
        }
        if usage == U_HAT {
            return Some((4, 1, 8));
        }
        if !self.axes().contains(&usage) {
            return None;
        }
        Some(match self {
            Layout::Gamepad if usage == U_Z || usage == U_RZ => (32, 0, 32767),
            Layout::Gamepad | Layout::Joystick => (32, -32768, 32767),
            // LOGICAL_MAXIMUM(2, 0xffff) is a signed item: -1 (Wine's "bogus" range)
            Layout::XInput => (16, 0, -1),
        })
    }
}

/// SDL 2.32.6 AxisCorrect without dead zones: floorf((v - min) * scale + AXIS_MIN + 0.5f), with
/// scale = 65535.0f / (max - min), in single precision like SDL, then clamped.
pub fn sdl_axis(v: i32, min: i32, max: i32) -> i32 {
    if min == max {
        return v.clamp(-32768, 32767);
    }
    let value_range = (max - min) as f32;
    let output_range = (32767 - -32768) as f32;
    let scale = output_range / value_range;
    let x = (v - min) as f32 * scale + (-32768i32) as f32 + 0.5f32;
    let t = x as i32; // truncation toward zero, then floor
    let f = if (t as f32) > x { t - 1 } else { t };
    f.clamp(-32768, 32767)
}

/// SDL 2.32.6 HandleJoystickAxis for a full-range axis bound to a trigger (output 0..32767):
/// value = 0 + (int)(((float)(v + 32768) / 65535) * 32767).
pub fn sdl_trigger(v: i32) -> i32 {
    let normalized = (v - -32768) as f32 / (32767 - -32768) as f32;
    (normalized * (32767 - 0) as f32) as i32
}

/// winebus hatswitch_compose for x, y in -1..1.
pub fn hat_compose(x: i32, y: i32) -> u32 {
    match (x.signum(), y.signum()) {
        (0, 0) => 0,
        (0, -1) => 1,
        (1, -1) => 2,
        (1, 0) => 3,
        (1, 1) => 4,
        (0, 1) => 5,
        (-1, 1) => 6,
        (-1, 0) => 7,
        _ => 8,
    }
}

/// The input report fields DirectInput reads (raw values, as HidP_GetUsageValue returns them).
#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub struct Report {
    /// Logical values by generic usage X, Y, Z, RX, RY, RZ (index usage - 0x30).
    pub axes: [i32; 6],
    pub hat: u32,
    /// Bit n = button usage n + 1 on the button page.
    pub buttons: u32,
}

impl Report {
    /// The raw bits of a value field (two's complement cut to its size).
    pub fn raw(&self, layout: Layout, usage: u16) -> u32 {
        if usage == U_HAT {
            return self.hat & 0xf;
        }
        let v = self.axes[(usage - U_X) as usize];
        match layout {
            Layout::XInput => v as u32 & 0xffff,
            _ => v as u32,
        }
    }

    pub fn button(&self, usage: u16) -> bool {
        usage >= 1 && usage <= 32 && self.buttons & (1 << (usage - 1)) != 0
    }
}

fn idx(usage: u16) -> usize {
    (usage - U_X) as usize
}

/// The pad's d-pad as hat x/y (SDL HandleHat on a digital hat: <0, 0, >0).
fn hat_xy(axes: &[i32; AXES]) -> (i32, i32) {
    (axes[A_HATX].signum(), axes[A_HATY].signum())
}

/// winebus' mapped gamepad report (bus_sdl.c set_report_from_controller_event).
pub fn gamepad_report(pressed: u16, axes: &[i32; AXES], g: &Ranges) -> Report {
    let ax = |a: usize| sdl_axis(axes[a], g.min[a], g.max[a]);
    let trig = |a: usize| sdl_trigger(ax(a));
    let mut r = Report::default();
    r.axes[idx(U_X)] = ax(A_LX);
    r.axes[idx(U_Y)] = -ax(A_LY) - 1;
    r.axes[idx(U_RX)] = ax(A_RX);
    r.axes[idx(U_RY)] = -ax(A_RY) - 1;
    r.axes[idx(U_Z)] = trig(A_LT);
    r.axes[idx(U_RZ)] = trig(A_RT);
    let (hx, hy) = hat_xy(axes);
    r.hat = hat_compose(hx, hy);
    const ORDER: [usize; 10] = [B_A, B_B, B_X, B_Y, B_TL, B_TR, B_SELECT, B_START, B_THUMBL, B_THUMBR];
    for (bit, b) in ORDER.iter().enumerate() {
        if pressed & (1 << b) != 0 {
            r.buttons |= 1 << bit;
        }
    }
    if hy < 0 {
        r.buttons |= 1 << 10; // DPAD_UP
    }
    if hx > 0 {
        r.buttons |= 1 << 11; // DPAD_RIGHT
    }
    if hy > 0 {
        r.buttons |= 1 << 12; // DPAD_DOWN
    }
    if hx < 0 {
        r.buttons |= 1 << 13; // DPAD_LEFT
    }
    if pressed & (1 << B_MODE) != 0 {
        r.buttons |= 1 << 16; // Guide: vendor page, no DirectInput object
    }
    r
}

/// SDL's raw joystick report (bus_sdl.c set_report_from_joystick_event): SDL axis i = the present
/// evdev axes in code order (Ranges::joy; X, Y, Z = left trigger, RX, RY, RZ = right trigger for
/// DroidDeck's pads) on usages X, Y, Z, RX, RY, RZ; SDL button i = canonical button i (key code order).
pub fn joystick_report(pressed: u16, axes: &[i32; AXES], g: &Ranges) -> Report {
    let mut r = Report::default();
    for (k, a) in g.joy.iter().enumerate() {
        let a = *a as usize;
        r.axes[k] = if a < AXES { sdl_axis(axes[a], g.min[a], g.max[a]) } else { 0 };
    }
    let (hx, hy) = hat_xy(axes);
    r.hat = hat_compose(hx, hy);
    r.buttons = (pressed & 0x7ff) as u32;
    r
}

/// winexinput.sys translate_report_to_xinput_state over the mapped gamepad report.
pub fn xinput_report(pressed: u16, axes: &[i32; AXES], ranges: &Ranges) -> Report {
    let g = gamepad_report(pressed, axes, ranges);
    // scale_value(v, caps, 0, 65535) over the gamepad's 32-bit -32768..32767 caps
    let full = |v: i32| mul_div(v.wrapping_sub(-32768), 65535, 32767 - -32768);
    let byte = |v: i32| mul_div(v, 255, 32767);
    let mut r = Report::default();
    r.axes[idx(U_X)] = full(g.axes[idx(U_X)]) & 0xffff;
    r.axes[idx(U_Y)] = full(g.axes[idx(U_Y)].wrapping_neg().wrapping_sub(1)) & 0xffff;
    r.axes[idx(U_RX)] = full(g.axes[idx(U_RX)]) & 0xffff;
    r.axes[idx(U_RY)] = full(g.axes[idx(U_RY)].wrapping_neg().wrapping_sub(1)) & 0xffff;
    let lt = byte(g.axes[idx(U_Z)]) as u32;
    let rt = byte(g.axes[idx(U_RZ)]) as u32;
    r.axes[idx(U_Z)] = (0x8000u32.wrapping_add(lt.wrapping_sub(rt).wrapping_mul(128)) & 0xffff) as i32;
    r.hat = if (1..=8).contains(&g.hat) { g.hat } else { 0 };
    r.buttons = g.buttons & 0x3ff;
    r
}

pub fn report(layout: Layout, pressed: u16, axes: &[i32; AXES], ranges: &Ranges) -> Report {
    match layout {
        Layout::Gamepad => gamepad_report(pressed, axes, ranges),
        Layout::Joystick => joystick_report(pressed, axes, ranges),
        Layout::XInput => xinput_report(pressed, axes, ranges),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// SDL's own float expression, evaluated with std's floorf as a cross-check.
    fn sdl_axis_ref(v: i32, min: i32, max: i32) -> i32 {
        let scale = 65535f32 / (max - min) as f32;
        let x = ((v - min) as f32 * scale + -32768f32 + 0.5f32).floor() as i32;
        x.clamp(-32768, 32767)
    }

    #[test]
    fn sdl_axis_matches_floorf_everywhere() {
        for v in -32768..=32767 {
            assert_eq!(sdl_axis(v, -32768, 32767), sdl_axis_ref(v, -32768, 32767), "stick {v}");
            assert_eq!(sdl_axis(v, -32768, 32767), v, "sticks pass through unchanged");
        }
        for v in 0..=255 {
            assert_eq!(sdl_axis(v, 0, 255), sdl_axis_ref(v, 0, 255), "trigger {v}");
            assert_eq!(sdl_axis(v, 0, 255), v * 257 - 32768);
        }
        assert_eq!(sdl_axis(0, -1, 1), sdl_axis_ref(0, -1, 1));
    }

    #[test]
    fn trigger_mapping_ends_and_midpoint() {
        assert_eq!(sdl_trigger(sdl_axis(0, 0, 255)), 0);
        assert_eq!(sdl_trigger(sdl_axis(255, 0, 255)), 32767);
        let mid = sdl_trigger(sdl_axis(128, 0, 255));
        assert!((16447..=16448).contains(&mid), "{mid}");
    }

    #[test]
    fn gamepad_report_maps_like_winebus() {
        let mut axes = [0i32; AXES];
        axes[A_LX] = 1000;
        axes[A_LY] = -2000; // up
        axes[A_RX] = 32767;
        axes[A_RY] = -32768;
        axes[A_LT] = 255;
        axes[A_RT] = 0;
        axes[A_HATX] = 1;
        axes[A_HATY] = -1;
        let r = gamepad_report((1 << B_A) | (1 << B_SELECT) | (1 << B_MODE), &axes, &Ranges::APP);
        assert_eq!(r.axes[idx(U_X)], 1000);
        assert_eq!(r.axes[idx(U_Y)], 1999, "up is positive on the gamepad's Y");
        assert_eq!(r.axes[idx(U_RX)], 32767);
        assert_eq!(r.axes[idx(U_RY)], 32767);
        assert_eq!(r.axes[idx(U_Z)], 32767);
        assert_eq!(r.axes[idx(U_RZ)], 0);
        assert_eq!(r.hat, 2, "up-right");
        assert_eq!(r.buttons, 1 | (1 << 6) | (1 << 10) | (1 << 11) | (1 << 16));
    }

    #[test]
    fn joystick_report_is_sdl_raw_order() {
        let mut axes = [0i32; AXES];
        axes[A_RX] = 123;
        axes[A_RY] = -456;
        axes[A_LT] = 255;
        axes[A_RT] = 1;
        let r = joystick_report(0x7ff, &axes, &Ranges::APP);
        assert_eq!(r.axes[idx(U_Z)], 32767, "SDL axis 2 = ABS_Z = the left trigger");
        assert_eq!(r.axes[idx(U_RX)], 123);
        assert_eq!(r.axes[idx(U_RY)], -456);
        assert_eq!(r.axes[idx(U_RZ)], 1 * 257 - 32768);
        assert_eq!(r.buttons, 0x7ff);
        assert_eq!(r.hat, 0);
    }

    #[test]
    fn steam_pad_ranges_scale_like_sdl() {
        let mut g = Ranges::APP;
        for a in [A_LX, A_LY, A_RX, A_RY] {
            g.min[a] = -32767;
        }
        let mut axes = [0i32; AXES];
        axes[A_LX] = -32767;
        axes[A_RX] = 32767;
        axes[A_LY] = 32767;
        let r = gamepad_report(0, &axes, &g);
        assert_eq!(r.axes[idx(U_X)], -32768, "Steam's -32767 is SDL's minimum");
        assert_eq!(r.axes[idx(U_RX)], 32767);
        assert_eq!(r.axes[idx(U_Y)], -32768);
        assert_eq!(r.axes[idx(U_X)], sdl_axis_ref(-32767, -32767, 32767));
        for v in [-20000, -1, 0, 1, 12345] {
            assert_eq!(gamepad_report(0, &[v, 0, 0, 0, 0, 0, 0, 0], &g).axes[idx(U_X)], sdl_axis_ref(v, -32767, 32767), "{v}");
        }
    }

    #[test]
    fn xinput_report_like_winexinput() {
        let mut axes = [0i32; AXES];
        axes[A_LY] = 100; // down
        axes[A_LT] = 255;
        let r = xinput_report(1 << B_B, &axes, &Ranges::APP);
        assert_eq!(r.axes[idx(U_X)], 32768);
        assert_eq!(r.axes[idx(U_Y)], 32868, "down is larger, like Windows' HID gamepad");
        assert_eq!(r.axes[idx(U_Z)], 0x8000 + 255 * 128);
        assert_eq!(r.buttons, 2);
        assert_eq!(r.raw(Layout::XInput, U_Y), 32868);
    }
}
