use std::time::{Duration, Instant};

const REPORT_EVERY: Duration = Duration::from_millis(200);

pub struct CheckProgress<'a> {
    report: &'a dyn Fn(u64, u64, u32, u32),
    total: u64,
    files_total: u32,
    checked: u64,
    in_file: u64,
    shown: u64,
    files: u32,
    last: Instant,
}

impl<'a> CheckProgress<'a> {
    pub fn start(total: u64, files_total: u32, report: &'a dyn Fn(u64, u64, u32, u32)) -> Self {
        report(0, total, 0, files_total);
        Self { report, total, files_total, checked: 0, in_file: 0, shown: 0, files: 0, last: Instant::now() }
    }

    pub fn read(&mut self, bytes: usize) {
        self.in_file += bytes as u64;
        self.send(false);
    }

    pub fn file_done(&mut self, size: u64) {
        self.checked += size;
        self.in_file = 0;
        self.files += 1;
        self.send(self.files == self.files_total);
    }

    fn send(&mut self, always: bool) {
        if always || self.last.elapsed() >= REPORT_EVERY {
            self.shown = (self.checked + self.in_file).min(self.total).max(self.shown);
            (self.report)(self.shown, self.total, self.files, self.files_total);
            self.last = Instant::now();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::RefCell;

    #[test]
    fn a_single_large_file_reports_before_it_is_finished() {
        let seen = RefCell::new(Vec::new());
        let report = |done, total, files, files_total| seen.borrow_mut().push((done, total, files, files_total));
        let mut progress = CheckProgress::start(100, 1, &report);
        assert_eq!(*seen.borrow(), [(0, 100, 0, 1)]);
        progress.read(10);
        std::thread::sleep(REPORT_EVERY);
        progress.read(30);
        assert_eq!(seen.borrow().last(), Some(&(40, 100, 0, 1)));
        progress.file_done(100);
        assert_eq!(seen.borrow().last(), Some(&(100, 100, 1, 1)));
    }

    #[test]
    fn a_skipped_file_counts_its_whole_size_once() {
        let seen = RefCell::new(Vec::new());
        let report = |done, total, files, files_total| seen.borrow_mut().push((done, total, files, files_total));
        let mut progress = CheckProgress::start(30, 2, &report);
        progress.read(5);
        progress.file_done(10);
        progress.file_done(20);
        assert_eq!(seen.borrow().last(), Some(&(30, 30, 2, 2)));
    }

    #[test]
    fn a_file_larger_than_listed_never_moves_the_progress_back() {
        let seen = RefCell::new(Vec::new());
        let report = |done, total, files, files_total| seen.borrow_mut().push((done, total, files, files_total));
        let mut progress = CheckProgress::start(100, 2, &report);
        std::thread::sleep(REPORT_EVERY);
        progress.read(60);
        std::thread::sleep(REPORT_EVERY);
        progress.file_done(40);
        progress.file_done(60);
        assert!(seen.borrow().contains(&(60, 100, 1, 2)));
        assert!(seen.borrow().windows(2).all(|pair| pair[0].0 <= pair[1].0));
        assert_eq!(seen.borrow().last(), Some(&(100, 100, 2, 2)));
    }
}
