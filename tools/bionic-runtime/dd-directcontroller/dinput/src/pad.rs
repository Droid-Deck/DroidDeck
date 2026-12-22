//! The pad state the DirectInput side computes from: canonical button and axis order (the order
//! Bannerlator's code uses, kept so its Wine models carry over), the conversion from DroidDeck's ring
//! snapshot order, and the axis ranges Wine's SDL bus sees for a pad.
//!
//! DroidDeck's rings (FakeInputWriter.writeSnapshotLocked, fakeinput_steam.cpp flush_uinput) keep
//! buttons in BUTTON_MAP order A B X Y TL TR SELECT START THUMBL THUMBR MODE (bit 11 = QAM, app
//! rings only) and axes X Y RX RY GAS (right trigger) BRAKE (left trigger) HAT0X HAT0Y, raw evdev
//! values. Canonical: buttons A B X Y TL TR SELECT START MODE THUMBL THUMBR (ascending key code),
//! axes X Y RX RY BRAKE GAS HAT0X HAT0Y.

pub const BUTTONS: usize = 11;
pub const AXES: usize = 8;

pub const B_A: usize = 0;
pub const B_B: usize = 1;
pub const B_X: usize = 2;
pub const B_Y: usize = 3;
pub const B_TL: usize = 4;
pub const B_TR: usize = 5;
pub const B_SELECT: usize = 6;
pub const B_START: usize = 7;
pub const B_MODE: usize = 8;
pub const B_THUMBL: usize = 9;
pub const B_THUMBR: usize = 10;

pub const A_LX: usize = 0;
pub const A_LY: usize = 1;
pub const A_RX: usize = 2;
pub const A_RY: usize = 3;
pub const A_LT: usize = 4;
pub const A_RT: usize = 5;
pub const A_HATX: usize = 6;
pub const A_HATY: usize = 7;

/// DroidDeck snapshot bit i -> canonical button (QAM, bit 11, has none).
const DD_BUTTON: [usize; BUTTONS] = [B_A, B_B, B_X, B_Y, B_TL, B_TR, B_SELECT, B_START, B_THUMBL, B_THUMBR, B_MODE];
/// DroidDeck snapshot axis i -> canonical axis.
const DD_AXIS: [usize; AXES] = [A_LX, A_LY, A_RX, A_RY, A_RT, A_LT, A_HATX, A_HATY];

/// One pad state in canonical order.
#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub struct Pad {
    /// Bit = canonical button index.
    pub pressed: u16,
    /// Raw evdev values, canonical order.
    pub axes: [i32; AXES],
}

impl Pad {
    pub const NEUTRAL: Pad = Pad { pressed: 0, axes: [0; AXES] };
}

/// A DroidDeck ring state (snapshot order) in canonical order.
pub fn canonical(buttons: u32, axes: &[i16; AXES]) -> Pad {
    let mut p = Pad::NEUTRAL;
    for (i, c) in DD_BUTTON.iter().enumerate() {
        if buttons & (1 << i) != 0 {
            p.pressed |= 1 << c;
        }
    }
    for (i, c) in DD_AXIS.iter().enumerate() {
        p.axes[*c] = axes[i] as i32;
    }
    p
}

/// No axis at this raw joystick position (an axis code with no canonical meaning).
pub const NO_AXIS: u8 = 0xff;

/// The evdev axis ranges (EVIOCGABS) Wine's SDL bus scales each canonical axis by, and the order of
/// SDL's raw joystick axes (the present ABS codes in ascending order, hats skipped) as canonical axes.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct Ranges {
    pub min: [i32; AXES],
    pub max: [i32; AXES],
    pub joy: [u8; 6],
}

// evdev ABS codes
pub const ABS_X: u16 = 0x00;
pub const ABS_Y: u16 = 0x01;
pub const ABS_Z: u16 = 0x02;
pub const ABS_RX: u16 = 0x03;
pub const ABS_RY: u16 = 0x04;
pub const ABS_RZ: u16 = 0x05;
pub const ABS_GAS: u16 = 0x09;
pub const ABS_BRAKE: u16 = 0x0a;
pub const ABS_HAT0X: u16 = 0x10;
pub const ABS_HAT0Y: u16 = 0x11;
pub const ABS_HAT3Y: u16 = 0x17;
pub const ABS_CNT: usize = 0x40;

impl Ranges {
    /// An app ring as fakeinput presents it to a game (EVIOCGABS: sticks -32768..32767, triggers
    /// 0..255 on ABS_Z / ABS_RZ, hats -1..1), so SDL's raw axes are X Y Z(LT) RX RY RZ(RT).
    pub const APP: Ranges = Ranges {
        min: [-32768, -32768, -32768, -32768, 0, 0, -1, -1],
        max: [32767, 32767, 32767, 32767, 255, 255, 1, 1],
        joy: [A_LX as u8, A_LY as u8, A_LT as u8, A_RX as u8, A_RY as u8, A_RT as u8],
    };

    /// A uinput pad (Steam's virtual pad) from its description: the absinfo of each axis and the
    /// order of its ABS codes.
    pub fn from_absinfo(absbits: &[u8; 8], absinfo: &[(i32, i32); ABS_CNT]) -> Ranges {
        let has = |c: u16| absbits[(c / 8) as usize] & (1 << (c % 8)) != 0;
        let lt = if has(ABS_Z) || !has(ABS_BRAKE) { ABS_Z } else { ABS_BRAKE };
        let rt = if has(ABS_RZ) || !has(ABS_GAS) { ABS_RZ } else { ABS_GAS };
        let codes = [ABS_X, ABS_Y, ABS_RX, ABS_RY, lt, rt, ABS_HAT0X, ABS_HAT0Y];
        let mut r = Ranges { min: [0; AXES], max: [0; AXES], joy: [NO_AXIS; 6] };
        for (i, c) in codes.iter().enumerate() {
            r.min[i] = absinfo[*c as usize].0;
            r.max[i] = absinfo[*c as usize].1;
        }
        let mut k = 0;
        for c in 0..ABS_CNT as u16 {
            if (ABS_HAT0X..=ABS_HAT3Y).contains(&c) || !has(c) {
                continue;
            }
            if k == r.joy.len() {
                break;
            }
            r.joy[k] = match c {
                ABS_X => A_LX as u8,
                ABS_Y => A_LY as u8,
                ABS_Z | ABS_BRAKE => A_LT as u8,
                ABS_RX => A_RX as u8,
                ABS_RY => A_RY as u8,
                ABS_RZ | ABS_GAS => A_RT as u8,
                _ => NO_AXIS,
            };
            k += 1;
        }
        r
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dd_order_becomes_canonical() {
        // DD bits: THUMBL (8), THUMBR (9), MODE (10), QAM (11)
        let p = canonical((1 << 8) | (1 << 10) | (1 << 11), &[1, 2, 3, 4, 200, 100, -1, 1]);
        assert_eq!(p.pressed, (1 << B_THUMBL) | (1 << B_MODE), "QAM has no canonical button");
        assert_eq!(p.axes, [1, 2, 3, 4, 100, 200, -1, 1], "GAS is the right trigger, BRAKE the left");
        let all = canonical(0x7ff, &[0; AXES]);
        assert_eq!(all.pressed, 0x7ff);
        assert_eq!(canonical(1 << 9, &[0; AXES]).pressed, 1 << B_THUMBR);
    }

    #[test]
    fn steam_pad_ranges_from_its_description() {
        let mut bits = [0u8; 8];
        let mut info = [(0, 0); ABS_CNT];
        for (c, mn, mx) in [(ABS_X, -32767, 32767), (ABS_Y, -32767, 32767), (ABS_Z, 0, 255), (ABS_RX, -32767, 32767), (ABS_RY, -32767, 32767), (ABS_RZ, 0, 255), (ABS_HAT0X, -1, 1), (ABS_HAT0Y, -1, 1)] {
            bits[(c / 8) as usize] |= 1 << (c % 8);
            info[c as usize] = (mn, mx);
        }
        let r = Ranges::from_absinfo(&bits, &info);
        assert_eq!(r.min, [-32767, -32767, -32767, -32767, 0, 0, -1, -1]);
        assert_eq!(r.max, [32767, 32767, 32767, 32767, 255, 255, 1, 1]);
        assert_eq!(r.joy, Ranges::APP.joy, "same ABS codes as an app ring: same raw order");
    }

    #[test]
    fn gas_and_brake_pads_use_those_codes() {
        let mut bits = [0u8; 8];
        let mut info = [(0, 0); ABS_CNT];
        for (c, mx) in [(ABS_X, 10), (ABS_Y, 10), (ABS_GAS, 1023), (ABS_BRAKE, 511)] {
            bits[(c / 8) as usize] |= 1 << (c % 8);
            info[c as usize] = (0, mx);
        }
        let r = Ranges::from_absinfo(&bits, &info);
        assert_eq!((r.max[A_LT], r.max[A_RT]), (511, 1023));
        assert_eq!(r.joy, [A_LX as u8, A_LY as u8, A_RT as u8, A_LT as u8, NO_AXIS, NO_AXIS]);
    }
}
