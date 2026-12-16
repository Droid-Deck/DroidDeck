//! Which pad a Wine DirectInput device is.
//!
//! fakeinput presents DroidDeck's app pads as Xbox 360 pads (045e:028e, FAKE_EVDEV_IDENTITY=xbox360)
//! with the serial "0000000000NN" (EVIOCGUNIQ, NN = the app slot), and Steam's virtual pads as Xbox
//! 360 pads too (FAKE_EVDEV_STEAM_PAD_AS_X360) with an empty serial. Wine's DirectInput opens the
//! HID device winexinput makes for an Xbox pad, whose path may not carry the serial at all. So:
//!
//! * a serial in the device path (an app pad): pad NN, if the app rings are the sources and NN is one;
//! * no serial: the k-th such 045e:028e device in Wine's own device list is the k-th source; with
//!   one pad and one source, that one;
//! * the generic pad identity (1234:5678 + slot, without FAKE_EVDEV_IDENTITY): that app slot;
//! * anything else is not a DroidDeck pad and stays Wine's.
//!
//! A wrapped device is bound to the source identity of its pad in the same table read the pad was
//! chosen from (`Sources::ids`), so a change of the table between choosing and wrapping cannot bind
//! it to the replacement; from then on `Binding` checks the pad's source before every read.

use crate::ring::Kind;

pub const X360_VID: u16 = 0x045e;
pub const X360_PID: u16 = 0x028e;
pub const GENERIC_VID: u16 = 0x1234;
pub const GENERIC_PID: u16 = 0x5678;

/// The slot a device path names with fakeinput's serial ("&0000000000NN&", '&', '#' or '\'
/// around it), 0..3.
pub fn serial_from_path<C: Copy + Into<u32>>(path: &[C]) -> Option<u32> {
    let p: alloc::vec::Vec<u8> = path.iter().map(|c| { let v = (*c).into(); if v < 0x80 { v as u8 } else { b'?' } }).collect();
    let sep = |c: u8| c == b'&' || c == b'#' || c == b'\\';
    let mut i = 0;
    while i + 14 <= p.len() {
        if sep(p[i]) && p[i + 1..i + 11].iter().all(|c| *c == b'0') && p[i + 11].is_ascii_digit() && p[i + 12].is_ascii_digit() && sep(p[i + 13]) {
            let n = ((p[i + 11] - b'0') * 10 + (p[i + 12] - b'0')) as u32;
            if n < 4 {
                return Some(n);
            }
        }
        i += 1;
    }
    None
}

/// A pad's source identity: its kind and the token of the opened file (win/sources.rs Src::token).
pub type SrcId = (Kind, u32);

/// The pads that are sources now, in pad order (crate::ring::select).
#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub struct Sources {
    /// Steam's virtual pads (rule A) or the app rings (rule B).
    pub steam: bool,
    pub n: usize,
    /// Pad indices in order.
    pub pads: [usize; 4],
    /// Each pad's source identity in this table, by pad index.
    pub ids: [Option<SrcId>; 4],
}

impl Sources {
    pub fn from_list(list: &[(usize, Kind)]) -> Sources {
        let mut s = Sources { steam: list.first().is_some_and(|(_, k)| matches!(k, Kind::Steam(_))), n: 0, pads: [0; 4], ids: [None; 4] };
        for (p, _) in list.iter().take(4) {
            s.pads[s.n] = *p;
            s.n += 1;
        }
        s
    }

    /// The same table with each pad's source identity.
    pub fn with_ids(mut self, ids: [Option<SrcId>; 4]) -> Sources {
        self.ids = ids;
        self
    }

    /// The source identity of `pad` in this table.
    pub fn id(&self, pad: usize) -> Option<SrcId> {
        self.ids.get(pad).copied().flatten()
    }

    pub fn list(&self) -> &[usize] {
        &self.pads[..self.n]
    }

    fn has(&self, pad: usize) -> bool {
        self.list().contains(&pad)
    }
}

/// A device that is a candidate for the order rule: an Xbox 360 id and no serial in its path.
pub fn order_candidate(vid: u16, pid: u16, serial: Option<u32>) -> bool {
    (vid, pid) == (X360_VID, X360_PID) && serial.is_none()
}

/// The pad Wine's device is, and why; Err(why) for a device left to Wine. `order` = (k, n): the
/// device is the k-th of n order candidates in Wine's device list (None: not found there).
pub fn map(vid: u16, pid: u16, serial: Option<u32>, order: Option<(usize, usize)>, src: &Sources) -> Result<(usize, &'static str), &'static str> {
    if vid.wrapping_sub(GENERIC_VID) < 4 && pid.wrapping_sub(GENERIC_PID) == vid.wrapping_sub(GENERIC_VID) {
        let slot = vid.wrapping_sub(GENERIC_VID) as usize;
        return if !src.steam && src.has(slot) { Ok((slot, "generic pad id = app slot")) } else { Err("generic pad id of a slot that is no source") };
    }
    if (vid, pid) != (X360_VID, X360_PID) {
        return Err("not a DroidDeck pad id");
    }
    if let Some(s) = serial {
        let s = s as usize;
        if src.steam {
            return Err("an app pad while Steam's virtual pads are the sources");
        }
        return if src.has(s) { Ok((s, "serial in the device path")) } else { Err("its serial names no connected app slot") };
    }
    if src.n == 0 {
        return Err("no pad source");
    }
    match order {
        Some((_, 1)) if src.n == 1 => Ok((src.pads[0], "the only pad and the only source")),
        Some((k, _)) if k < src.n => Ok((src.pads[k], "k-th serial-less 045e:028e device = k-th source")),
        Some(_) => Err("more serial-less 045e:028e devices than sources"),
        None if src.n == 1 => Ok((src.pads[0], "the only source (device not in Wine's list)")),
        None => Err("not in Wine's device list, several sources"),
    }
}

/// Whether `now` is still the source `bound`: an app ring is the same slot (its generation moves
/// in the same file when the pad reconnects), a Steam virtual pad the same node and file (Steam
/// makes a new file for a new pad).
pub fn same_source(bound: SrcId, now: SrcId) -> bool {
    bound.0 == now.0 && (matches!(bound.0, Kind::App(_)) || bound.1 == now.1)
}

/// What a check of a device's binding found.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Check {
    Same,
    /// The pad's source is another one now; `first` = this check found it (the device was bound to
    /// `was`). Lost for good.
    Lost { first: bool, was: Option<SrcId> },
}

/// An open device's binding to the source of its pad when it was resolved.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct Binding {
    bound: Option<SrcId>,
    lost: bool,
}

impl Binding {
    /// `bound` = the pad's identity in the table the pad was chosen from (None: the first source a
    /// check sees binds it).
    pub fn new(bound: Option<SrcId>) -> Binding {
        Binding { bound, lost: false }
    }

    pub fn lost(&self) -> bool {
        self.lost
    }

    /// The pad's source as it is now.
    pub fn check(&mut self, now: SrcId) -> Check {
        if self.lost {
            return Check::Lost { first: false, was: self.bound };
        }
        match self.bound {
            None => {
                self.bound = Some(now);
                Check::Same
            }
            Some(b) if same_source(b, now) => Check::Same,
            Some(_) => {
                self.lost = true;
                Check::Lost { first: true, was: self.bound }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use alloc::vec::Vec;

    fn w(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    #[test]
    fn serial_in_paths() {
        assert_eq!(serial_from_path(&w("\\\\?\\hid#vid_045e&pid_028e#1&000000000002&0#{4d1e55b2}")), Some(2));
        assert_eq!(serial_from_path(&w("\\\\?\\hid#vid_045e&pid_028e&ig_00#1&2d595ca7&0&0000#{4d1e55b2}")), None);
        assert_eq!(serial_from_path(&w("x&000000000009&y")), None, "slots 0..3 only");
    }

    #[test]
    fn steam_pads_map_by_order() {
        let src = Sources::from_list(&[(0, Kind::Steam(16)), (1, Kind::Steam(17))]);
        assert_eq!(map(X360_VID, X360_PID, None, Some((1, 2)), &src), Ok((1, "k-th serial-less 045e:028e device = k-th source")));
        assert!(map(X360_VID, X360_PID, None, Some((2, 3)), &src).is_err());
        assert!(map(X360_VID, X360_PID, Some(0), Some((0, 1)), &src).is_err(), "app pad visible next to Steam's");
        assert!(map(X360_VID, X360_PID, None, None, &src).is_err());
        let one = Sources::from_list(&[(0, Kind::Steam(16))]);
        assert_eq!(map(X360_VID, X360_PID, None, Some((0, 1)), &one).unwrap().0, 0);
        assert_eq!(map(X360_VID, X360_PID, None, None, &one).unwrap().0, 0);
    }

    #[test]
    fn app_pads_by_serial_or_order() {
        let src = Sources::from_list(&[(1, Kind::App(1)), (3, Kind::App(3))]);
        assert_eq!(map(X360_VID, X360_PID, Some(3), None, &src).unwrap().0, 3);
        assert!(map(X360_VID, X360_PID, Some(0), None, &src).is_err(), "slot 0 is no source");
        assert_eq!(map(X360_VID, X360_PID, None, Some((1, 2)), &src).unwrap().0, 3, "second serial-less device = second source");
        assert_eq!(map(GENERIC_VID + 1, GENERIC_PID + 1, None, None, &src).unwrap().0, 1);
        assert!(map(GENERIC_VID + 1, GENERIC_PID + 2, None, None, &src).is_err());
        assert!(map(0x28de, 0x11ff, None, Some((0, 1)), &src).is_err());
        assert!(map(X360_VID, X360_PID, None, Some((0, 1)), &Sources::default()).is_err());
    }

    /// win/device.rs try_wrap: the pad and its identity come from one table read; the binding is
    /// checked against the pad's source before every read.
    fn resolve_and_bind(src: &Sources, serial: Option<u32>, order: Option<(usize, usize)>) -> (usize, Binding) {
        let (pad, _) = map(X360_VID, X360_PID, serial, order, src).unwrap();
        (pad, Binding::new(src.id(pad)))
    }

    #[test]
    fn a_device_is_bound_to_the_source_of_the_table_it_was_resolved_from() {
        let app = Sources::from_list(&[(0, Kind::App(0))]).with_ids([Some((Kind::App(0), 5)), None, None, None]);
        let steam = Sources::from_list(&[(0, Kind::Steam(16))]).with_ids([Some((Kind::Steam(16), 9)), None, None, None]);
        // the app pad (serial 0) resolved from the app table; Steam's virtual pad takes pad 0 before
        // the wrapper is made: the binding is still the app ring's, the first check finds Steam's
        let (pad, mut b) = resolve_and_bind(&app, Some(0), None);
        assert_eq!(pad, 0);
        assert_eq!(b.check(steam.id(0).unwrap()), Check::Lost { first: true, was: Some((Kind::App(0), 5)) }, "swapped during creation: Wine");
        assert_eq!(b.check(app.id(0).unwrap()), Check::Lost { first: false, was: Some((Kind::App(0), 5)) }, "for good, said once");
        assert!(b.lost());
        // unchanged: stays bound; an app ring re-opened (another token) is the same slot
        let (_, mut b) = resolve_and_bind(&app, Some(0), None);
        assert_eq!(b.check((Kind::App(0), 5)), Check::Same);
        assert_eq!(b.check((Kind::App(0), 6)), Check::Same, "app ring: the slot is the identity");
        // a Steam device: the same node in a new file is a new pad
        let (_, mut b) = resolve_and_bind(&steam, None, Some((0, 1)));
        assert_eq!(b.check((Kind::Steam(16), 9)), Check::Same);
        assert!(matches!(b.check((Kind::Steam(16), 10)), Check::Lost { first: true, .. }));
        // a table without identities: the first source seen binds
        let mut b = Binding::new(Sources::from_list(&[(0, Kind::App(0))]).id(0));
        assert_eq!(b.check((Kind::App(0), 1)), Check::Same);
        assert!(matches!(b.check((Kind::Steam(16), 2)), Check::Lost { first: true, .. }));
    }
}
