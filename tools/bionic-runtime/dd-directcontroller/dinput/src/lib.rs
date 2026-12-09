//! dd-directcontroller's DirectInput DLLs: dinput8.dll / dinput.dll for DroidDeck-Bionic.
//! Based on Bannerlator's BANNERIN-DInput (The412Banner/Bannerlator, GPL-3.0).
//!
//! The DLLs wrap Wine's own DirectInput (renamed copies of Wine's builtin DLLs launch.sh puts next
//! to them, loaded on first use). Everything is forwarded to it unchanged, except for DroidDeck's
//! pads: a game that creates one gets a wrapper around Wine's device object whose GetDeviceState,
//! GetDeviceData and Poll answer from the pad's ring file (the snapshot DroidDeck keeps in its header
//! for the state, the ring's own events for buffered data), computed the way Wine's own path computes
//! them from the HID report, without Wine's report queue in between. Device lists, objects,
//! properties, cooperative levels and acquisition stay Wine's own. Force feedback is this DLL's own
//! (Wine offers none for these pads); its motor levels go to Wine's xinput. A mode file switches every
//! pad back to Wine's path live.

#![cfg_attr(not(test), no_std)]

extern crate alloc;

pub mod engine;
pub mod ff;
pub mod format;
pub mod fx;
pub mod guid;
pub mod hid;
pub mod mapping;
pub mod measure;
pub mod pad;
pub mod queue;
pub mod ring;
pub mod scale;

#[cfg(all(windows, not(test)))]
pub mod win;
