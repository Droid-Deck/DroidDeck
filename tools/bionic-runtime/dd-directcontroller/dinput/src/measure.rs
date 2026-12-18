//! DD_DIRECTCONTROLLER_MEASURE=1: how far behind the pad the game's DirectInput answers are, in
//! either mode, for comparing direct mode with Wine's path (the XInput DLL counts the same way and
//! writes the same line).
//!
//! Per pad the "target" is the latest ring snapshot (its ring + seq + generation) seen; T0 is the time stamp of
//! the ring's newest event when the target changed (the writers' wall clock; outside now - 10 s ..
//! now + 1 s the time the change was first seen instead). Each GetDeviceState answer is compared
//! with what Wine's scaling gives for the target (buttons and POVs exact, axes within
//! axis_tolerance): the first answer that matches a target not yet delivered is one lag sample
//! (now - T0); a target replaced by a newer one before any answer matched it counts as replaced; an
//! answer that does not match the current target counts as behind. Separately, about once a second
//! per pad at rest (snapshot unchanged for 1 s) Wine's own device state is compared with the target:
//! "at rest Wine agrees".

use core::fmt::Write;

/// Lag histogram: 1 ms buckets 0..254, bucket 255 = 255 ms or more.
pub const BUCKETS: usize = 256;
pub const WINDOW_MS: u64 = 10_000;
pub const AT_REST_MS: u64 = 1_000;
/// A time stamp further than this from now is not trusted (the change's first-seen time instead).
pub const T0_PAST_US: i64 = 10_000_000;
pub const T0_FUTURE_US: i64 = 1_000_000;

/// One summary window (every pad of the process).
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct Window {
    pub calls: u64,
    pub changes: u64,
    pub seen: u64,
    pub replaced: u64,
    pub behind: u64,
    pub checks: u64,
    pub agree: u64,
    pub hist: [u32; BUCKETS],
    pub max_us: u64,
}

impl Default for Window {
    fn default() -> Self {
        Window::EMPTY
    }
}

impl Window {
    pub const EMPTY: Window = Window { calls: 0, changes: 0, seen: 0, replaced: 0, behind: 0, checks: 0, agree: 0, hist: [0; BUCKETS], max_us: 0 };

    pub fn is_empty(&self) -> bool {
        self.calls == 0 && self.changes == 0 && self.checks == 0
    }

    pub fn lag(&mut self, us: i64) {
        let us = us.max(0) as u64;
        self.hist[((us / 1000) as usize).min(BUCKETS - 1)] += 1;
        self.max_us = self.max_us.max(us);
        self.seen += 1;
    }

    /// The bucket (whole ms, lower bound) holding the nearest-rank `num/den` percentile; 0 without
    /// samples.
    pub fn percentile(&self, num: u64, den: u64) -> u32 {
        let n: u64 = self.hist.iter().map(|c| *c as u64).sum();
        if n == 0 {
            return 0;
        }
        let rank = (n * num).div_ceil(den).max(1);
        let mut acc = 0u64;
        for (b, c) in self.hist.iter().enumerate() {
            acc += *c as u64;
            if acc >= rank {
                return b as u32;
            }
        }
        (BUCKETS - 1) as u32
    }

    /// "measure: dinput <s.d> s <direct|wine>: <calls> calls (<n>/s), <changes> changes, <seen> seen
    /// (lag ms median <a>, p90 <b>, max <c.d>), <replaced> replaced before seen, <p.d> % calls behind,
    /// at rest Wine agrees <same>/<checks>"
    pub fn summary(&self, elapsed_ms: u64, direct: bool, out: &mut impl Write) {
        let ms = elapsed_ms.max(1);
        let rate = (self.calls * 1000 + ms / 2) / ms;
        let tenths = |num: u64, den: u64| if den == 0 { 0 } else { (num * 10 + den / 2) / den };
        let behind = tenths(self.behind * 100, self.calls);
        let max_tenths = (self.max_us + 50) / 100;
        let _ = write!(
            out,
            "measure: dinput {}.{} s {}: {} calls ({}/s), {} changes, {} seen (lag ms median {}, p90 {}, max {}.{}), {} replaced before seen, {}.{} % calls behind, at rest Wine agrees {}/{}",
            (elapsed_ms + 50) / 1000,
            (elapsed_ms + 50) / 100 % 10,
            if direct { "direct" } else { "wine" },
            self.calls,
            rate,
            self.changes,
            self.seen,
            self.percentile(1, 2),
            self.percentile(9, 10),
            max_tenths / 10,
            max_tenths % 10,
            self.replaced,
            behind / 10,
            behind % 10,
            self.agree,
            self.checks
        );
    }
}

/// T0 for a target first seen at `now_us`, from the ring's newest event time stamp.
pub fn t0(ts: Option<i64>, now_us: i64) -> i64 {
    match ts {
        Some(t) if t >= now_us - T0_PAST_US && t <= now_us + T0_FUTURE_US => t,
        _ => now_us,
    }
}

/// The latest snapshot of one pad and whether an answer delivered it yet.
#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub struct Target {
    /// (ring, seq, generation): an app ring and a Steam ring can both be at the same seq and
    /// generation with different snapshots.
    pub id: Option<(u32, u32, u32)>,
    pub t0_us: i64,
    pub delivered: bool,
}

impl Target {
    /// One GetDeviceState answer: the snapshot `id` of ring `src` read with it (`ts` = the newest
    /// event's time stamp then), whether the answer matches it.
    pub fn answer(&mut self, w: &mut Window, src: u32, id: (u32, u32), ts: Option<i64>, now_us: i64, matches: bool) {
        self.see(w, src, id, ts, now_us);
        w.calls += 1;
        if matches {
            if !self.delivered {
                self.delivered = true;
                w.lag(now_us - self.t0_us);
            }
        } else {
            w.behind += 1;
        }
    }

    /// The snapshot as seen now (a new one, or one of another ring, replaces the target).
    pub fn see(&mut self, w: &mut Window, src: u32, id: (u32, u32), ts: Option<i64>, now_us: i64) {
        let id = (src, id.0, id.1);
        if self.id == Some(id) {
            return;
        }
        if self.id.is_some() && !self.delivered {
            w.replaced += 1;
        }
        self.id = Some(id);
        self.t0_us = t0(ts, now_us);
        self.delivered = false;
        w.changes += 1;
    }
}

/// The largest difference between two values of an axis (DIPROP_RANGE `min`..`max`) still counted
/// as the same: 1/4096 of the range (15 of the default 0..65535), at least 1.
pub fn axis_tolerance(min: i32, max: i32) -> i64 {
    ((max as i64 - min as i64).abs() / 4096).max(1)
}

/// FILETIME (100 ns since 1601) as unix microseconds.
pub fn filetime_to_unix_us(ft: u64) -> i64 {
    (ft / 10) as i64 - 11_644_473_600_000_000
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::string::String;

    #[test]
    fn matcher_counts_lag_replaced_and_behind() {
        let mut w = Window::EMPTY;
        let mut t = Target::default();
        let now = 1_000_000_000_000i64;
        // target A appears 5 ms after its event; Wine answers it 7 ms later
        t.answer(&mut w, 1, (2, 1), Some(now - 5_000), now, false);
        t.answer(&mut w, 1, (2, 1), None, now + 7_000, true);
        t.answer(&mut w, 1, (2, 1), None, now + 8_000, true);
        assert_eq!((w.calls, w.changes, w.seen, w.behind, w.replaced), (3, 1, 1, 1, 0));
        assert_eq!(w.hist[12], 1, "lag = 7 ms + the 5 ms before it was seen");
        // B replaced by C before any answer matched it
        t.answer(&mut w, 1, (4, 1), Some(now + 20_000), now + 21_000, false);
        t.answer(&mut w, 1, (6, 1), Some(now + 30_000), now + 31_000, true);
        assert_eq!((w.changes, w.replaced, w.seen, w.behind), (3, 1, 2, 2));
        assert_eq!(w.hist[1], 1);
        // a time stamp from another clock: the first-seen time
        t.answer(&mut w, 1, (6, 2), Some(5), now + 40_000, true);
        assert_eq!(w.hist[0], 1);
        // another ring at the same seq and generation is another target: its first match is a sample
        t.answer(&mut w, 2, (6, 2), Some(now + 50_000), now + 53_000, true);
        assert_eq!((w.changes, w.seen), (5, 4));
        assert_eq!(w.hist[3], 1);
        assert_eq!(t0(Some(now + 2_000_000), now), now);
        assert_eq!(t0(Some(now - 9_000_000), now), now - 9_000_000);
    }

    #[test]
    fn histogram_percentiles_and_max() {
        let mut w = Window::EMPTY;
        for ms in 1..=10 {
            w.lag(ms * 1000 + 400);
        }
        w.lag(400_000);
        assert_eq!(w.percentile(1, 2), 6, "rank 6 of 11");
        assert_eq!(w.percentile(9, 10), 10, "rank 10 of 11");
        assert_eq!(w.hist[255], 1);
        assert_eq!(w.max_us, 400_000);
        assert_eq!(Window::EMPTY.percentile(1, 2), 0);
    }

    #[test]
    fn summary_line_format() {
        let mut w = Window::EMPTY;
        w.calls = 600;
        w.changes = 40;
        w.replaced = 3;
        w.behind = 61;
        w.checks = 9;
        w.agree = 8;
        w.lag(4_200);
        w.lag(12_345);
        let mut s = String::new();
        w.summary(10_012, true, &mut s);
        assert_eq!(s, "measure: dinput 10.0 s direct: 600 calls (60/s), 40 changes, 2 seen (lag ms median 4, p90 12, max 12.3), 3 replaced before seen, 10.2 % calls behind, at rest Wine agrees 8/9");
        let mut e = String::new();
        Window::EMPTY.summary(2_550, false, &mut e);
        assert_eq!(e, "measure: dinput 2.6 s wine: 0 calls (0/s), 0 changes, 0 seen (lag ms median 0, p90 0, max 0.0), 0 replaced before seen, 0.0 % calls behind, at rest Wine agrees 0/0");
    }

    #[test]
    fn tolerance_and_clock() {
        assert_eq!(axis_tolerance(0, 65535), 15);
        assert_eq!(axis_tolerance(-100, 100), 1);
        assert_eq!(filetime_to_unix_us(116_444_736_000_000_000), 0);
    }
}
