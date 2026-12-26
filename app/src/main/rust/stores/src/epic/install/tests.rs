use std::collections::HashMap;
use std::io::{BufRead, BufReader, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};

use sha1::{Digest, Sha1};

use super::*;
use crate::epic::build_info::Cdn;
use crate::epic::chunk::testing::encode;
use crate::epic::manifest::testing::{build, chunk, TestFile, TestManifest};
use crate::epic::manifest::{guid_text, PartRef};

#[test]
fn rejects_third_party_managed_install_before_manifest_parsing() {
    let request = serde_json::json!({"thirdPartyManagedApp": "EA app"});
    match Request::from_json(&request) {
        Err(error) => assert_eq!(error, "third-party-managed:EA app"),
        Ok(_) => panic!("third-party-managed install was accepted"),
    }
}

#[derive(Default)]
struct Misses {
    seen: AtomicUsize,
    cancel_at: usize,
    cancel: Arc<AtomicBool>,
}

fn serve(files: HashMap<String, Vec<u8>>, hits: Arc<AtomicUsize>, misses: Arc<Misses>) -> String {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let files = Arc::new(files);
    std::thread::spawn(move || {
        for stream in listener.incoming() {
            let Ok(stream) = stream else { continue };
            let files = Arc::clone(&files);
            let hits = Arc::clone(&hits);
            let misses = Arc::clone(&misses);
            std::thread::spawn(move || answer(stream, &files, &hits, &misses));
        }
    });
    format!("http://{addr}")
}

fn answer(mut stream: TcpStream, files: &HashMap<String, Vec<u8>>, hits: &AtomicUsize, misses: &Misses) {
    let mut reader = BufReader::new(stream.try_clone().unwrap());
    let mut first = String::new();
    if reader.read_line(&mut first).is_err() {
        return;
    }
    loop {
        let mut line = String::new();
        match reader.read_line(&mut line) {
            Ok(0) | Err(_) => break,
            Ok(_) if line == "\r\n" => break,
            Ok(_) => {}
        }
    }
    let path = first.split_whitespace().nth(1).unwrap_or("/").split('?').next().unwrap_or("/").to_string();
    hits.fetch_add(1, Ordering::Relaxed);
    let (status, body) = match files.get(&path) {
        Some(b) => ("200 OK", b.clone()),
        None => {
            if misses.seen.fetch_add(1, Ordering::SeqCst) + 1 == misses.cancel_at {
                std::thread::sleep(std::time::Duration::from_millis(300));
                misses.cancel.store(true, Ordering::SeqCst);
            }
            ("404 Not Found", Vec::new())
        }
    };
    let head = format!("HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", body.len());
    let _ = stream.write_all(head.as_bytes());
    let _ = stream.write_all(&body);
    let _ = stream.flush();
}

#[derive(Default)]
struct Recorder {
    logs: Mutex<Vec<String>>,
    replaced: AtomicUsize,
    refuse: bool,
    last_progress: Mutex<(u64, u64)>,
    first_progress: Mutex<Option<(u64, u64)>>,
    sizes: Mutex<(u64, u64)>,
    checks: Mutex<Vec<(u64, u64, u32, u32)>>,
}

impl Events for Recorder {
    fn log(&self, line: &str) {
        self.logs.lock().unwrap().push(line.to_string());
    }
    fn status(&self, _text: &str) {}
    fn checking(&self, done: u64, total: u64, files: u32, files_total: u32) {
        self.checks.lock().unwrap().push((done, total, files, files_total));
    }
    fn sizes(&self, pending: u64, disk: u64) {
        *self.sizes.lock().unwrap() = (pending, disk);
    }
    fn progress(&self, written: u64, total: u64, _f: u32, _ft: u32) {
        self.first_progress.lock().unwrap().get_or_insert((written, total));
        let mut p = self.last_progress.lock().unwrap();
        if written >= p.0 {
            *p = (written, total);
        }
    }
    fn installing(&self, _d: u64, _t: u64, _f: u32, _ft: u32) {}
    fn before_replace(&self) -> bool {
        self.replaced.fetch_add(1, Ordering::SeqCst);
        !self.refuse
    }
}

struct Fixture {
    base: String,
    hits: Arc<AtomicUsize>,
    expected: Vec<(String, Vec<u8>)>,
}

fn pattern(seed: u8, len: usize) -> Vec<u8> {
    (0..len).map(|i| seed.wrapping_mul(31).wrapping_add((i * 7 % 251) as u8)).collect()
}

fn fixture() -> Fixture {
    fixture_missing(false, Arc::new(Misses::default()))
}

fn fixture_missing(last_chunk: bool, misses: Arc<Misses>) -> Fixture {
    let mut c1 = chunk(1, 4096);
    let mut c2 = chunk(2, 2048);
    let mut c3 = chunk(3, 1000);
    let d1 = pattern(1, 4096);
    let d2 = pattern(2, 2048);
    let d3 = pattern(3, 1000);
    c1.sha1 = Some(Sha1::digest(&d1).into());
    c2.sha1 = Some(Sha1::digest(&d2).into());
    c3.sha1 = Some(Sha1::digest(&d3).into());

    let a: Vec<u8> = [&d1[..3000], &d2[100..1100]].concat();
    let c: Vec<u8> = [&d1[3000..], &d3[..]].concat();
    let d: Vec<u8> = d2[..100].to_vec();
    let sha = |b: &[u8]| -> [u8; 20] { Sha1::digest(b).into() };
    let files = vec![
        TestFile {
            path: "a.bin".into(),
            sha1: sha(&a),
            tags: vec![],
            parts: vec![
                PartRef { guid: c1.guid, offset: 0, size: 3000 },
                PartRef { guid: c2.guid, offset: 100, size: 1000 },
            ],
        },
        TestFile {
            path: "b\\c.bin".into(),
            sha1: sha(&c),
            tags: vec!["English".into()],
            parts: vec![
                PartRef { guid: c1.guid, offset: 3000, size: 1096 },
                PartRef { guid: c3.guid, offset: 0, size: 1000 },
            ],
        },
        TestFile {
            path: "d.bin".into(),
            sha1: sha(&d),
            tags: vec![],
            parts: vec![PartRef { guid: c2.guid, offset: 0, size: 100 }],
        },
        TestFile { path: "e.txt".into(), sha1: [0; 20], tags: vec![], parts: vec![] },
        TestFile {
            path: "fr.txt".into(),
            sha1: [0; 20],
            tags: vec!["French".into()],
            parts: vec![PartRef { guid: c3.guid, offset: 0, size: 10 }],
        },
    ];
    let m = TestManifest {
        version: 21,
        build: "9.9".into(),
        exe: "a.bin".into(),
        prereq: Some(("Redist".into(), "redist\\setup.exe".into())),
        chunks: vec![c1.clone(), c2.clone(), c3.clone()],
        files,
        compress: true,
        meta_tail: vec![],
    };
    let manifest_bytes = build(&m);
    let parsed = crate::epic::manifest::parse(&manifest_bytes).unwrap();
    let mut served = HashMap::new();
    served.insert("/Builds/x/test.manifest".to_string(), manifest_bytes);
    for (info, data) in [(&c1, &d1), (&c2, &d2), (&c3, &d3)] {
        if last_chunk && info.guid == c3.guid {
            continue;
        }
        served.insert(format!("/Builds/x/{}", parsed.chunk_path(info)), encode(data, true));
    }
    let hits = Arc::new(AtomicUsize::new(0));
    let base = serve(served, Arc::clone(&hits), misses);
    Fixture {
        base,
        hits,
        expected: vec![
            ("a.bin".into(), a),
            ("b/c.bin".into(), c),
            ("d.bin".into(), d),
            ("e.txt".into(), Vec::new()),
        ],
    }
}

fn request(fx: &Fixture, game: &Path) -> Request {
    Request {
        info: BuildInfo {
            cdns: vec![Cdn { base: fx.base.clone(), dir: "/Builds/x".into(), auth: String::new() }],
            manifest_file: "test.manifest".into(),
            build_version: "9.9".into(),
            deployment_id: "dep".into(),
        },
        game_dir: game.to_path_buf(),
        scratch_dir: None,
        storage_label: "Test storage".into(),
        tags: vec!["English".into(), "en-US".into(), "en".into()],
        max_workers: 4,
        process_workers: 2,
        ca_bundle: String::new(),
        file_list: None,
    }
}

fn temp_game(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("dd-epic-install-{name}-{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    dir
}

#[test]
fn an_update_removes_files_that_left_the_manifest_and_records_the_list() {
    let mut c1 = chunk(1, 4096);
    let mut c2 = chunk(2, 2048);
    let d1 = pattern(1, 4096);
    let d2 = pattern(2, 2048);
    c1.sha1 = Some(Sha1::digest(&d1).into());
    c2.sha1 = Some(Sha1::digest(&d2).into());
    let sha = |b: &[u8]| -> [u8; 20] { Sha1::digest(b).into() };
    let a_bytes = d1.clone();
    let old_bytes = d2[..1000].to_vec();
    let file = |path: &str, sha1: [u8; 20], parts: Vec<PartRef>| -> TestFile {
        TestFile { path: path.into(), sha1, tags: vec![], parts }
    };
    let manifest = |version: &str, files: Vec<TestFile>| -> Vec<u8> {
        build(&TestManifest {
            version: 21,
            build: version.into(),
            exe: "a.bin".into(),
            prereq: None,
            chunks: vec![c1.clone(), c2.clone()],
            files,
            compress: true,
            meta_tail: vec![],
        })
    };
    let v1_files = vec![
        file("a.bin", sha(&a_bytes), vec![PartRef { guid: c1.guid, offset: 0, size: 4096 }]),
        file("old.bin", sha(&old_bytes), vec![PartRef { guid: c2.guid, offset: 0, size: 1000 }]),
    ];
    let v2_files = vec![file("a.bin", sha(&a_bytes), vec![PartRef { guid: c1.guid, offset: 0, size: 4096 }])];

    let mut served = HashMap::new();
    served.insert("/Builds/x/v1.manifest".to_string(), manifest("1.0", v1_files));
    served.insert("/Builds/x/v2.manifest".to_string(), manifest("2.0", v2_files));
    let parsed = crate::epic::manifest::parse(&served["/Builds/x/v1.manifest"]).unwrap();
    for (info, data) in [(&parsed.chunks[0], &d1), (&parsed.chunks[1], &d2)] {
        served.insert(format!("/Builds/x/{}", parsed.chunk_path(info)), encode(data, true));
    }
    let base = serve(served, Arc::new(AtomicUsize::new(0)), Arc::new(Misses::default()));
    let game = temp_game("orphans");
    let list = temp_game("orphans-list").join("installed.files");
    let cancel = AtomicBool::new(false);
    let mk = |manifest_file: &str, build: &str| Request {
        info: BuildInfo {
            cdns: vec![Cdn { base: base.clone(), dir: "/Builds/x".into(), auth: String::new() }],
            manifest_file: manifest_file.into(),
            build_version: build.into(),
            deployment_id: "dep".into(),
        },
        game_dir: game.to_path_buf(),
        scratch_dir: None,
        storage_label: "Test storage".into(),
        tags: vec![],
        max_workers: 4,
        process_workers: 2,
        ca_bundle: String::new(),
        file_list: Some(list.clone()),
    };

    run(&mk("v1.manifest", "1.0"), &cancel, &Recorder::default()).unwrap();
    assert_eq!(fs::read(game.join("old.bin")).unwrap(), old_bytes);
    assert!(fs::read_to_string(&list).unwrap().contains("old.bin"));
    fs::write(game.join("notes.txt"), b"keep me").unwrap();

    let events = Recorder::default();
    let done = run(&mk("v2.manifest", "2.0"), &cancel, &events).unwrap();
    assert_eq!(done.build_version, "2.0");
    assert!(!game.join("old.bin").exists(), "the file that left the manifest is removed");
    assert!(game.join("notes.txt").exists(), "files outside the recorded list are kept");
    assert_eq!(fs::read(game.join("a.bin")).unwrap(), a_bytes, "the unchanged file is untouched");
    assert_eq!(events.replaced.load(Ordering::SeqCst), 1);
    assert!(events.logs.lock().unwrap().iter().any(|l| l.contains("pruned 1 files")));
    assert_eq!(
        fs::read_to_string(&list).unwrap(),
        format!("{}\na.bin\n", install_dir_key(&game)),
    );
    let _ = fs::remove_dir_all(&game);
    let _ = fs::remove_dir_all(list.parent().unwrap());
}

#[test]
fn an_update_that_downloads_removes_the_files_that_left_the_build_too() {
    let mut c1 = chunk(1, 4096);
    let mut c2 = chunk(2, 2048);
    let mut c3 = chunk(3, 2048);
    let d1 = pattern(1, 4096);
    let d2 = pattern(2, 2048);
    let d3 = pattern(3, 2048);
    c1.sha1 = Some(Sha1::digest(&d1).into());
    c2.sha1 = Some(Sha1::digest(&d2).into());
    c3.sha1 = Some(Sha1::digest(&d3).into());
    let sha = |b: &[u8]| -> [u8; 20] { Sha1::digest(b).into() };
    let old_bytes = d2[..1000].to_vec();
    let file = |path: &str, sha1: [u8; 20], parts: Vec<PartRef>| -> TestFile {
        TestFile { path: path.into(), sha1, tags: vec![], parts }
    };
    let v1_files = vec![
        file("a.bin", sha(&d1), vec![PartRef { guid: c1.guid, offset: 0, size: 4096 }]),
        file("old.bin", sha(&old_bytes), vec![PartRef { guid: c2.guid, offset: 0, size: 1000 }]),
    ];
    // 2.0 ships other content in a.bin and no longer ships old.bin.
    let v2_files = vec![file("a.bin", sha(&d3), vec![PartRef { guid: c3.guid, offset: 0, size: 2048 }])];
    let manifest = |version: &str, files: Vec<TestFile>| -> Vec<u8> {
        build(&TestManifest {
            version: 21,
            build: version.into(),
            exe: "a.bin".into(),
            prereq: None,
            chunks: vec![c1.clone(), c2.clone(), c3.clone()],
            files,
            compress: true,
            meta_tail: vec![],
        })
    };
    let mut served = HashMap::new();
    served.insert("/Builds/x/v1.manifest".to_string(), manifest("1.0", v1_files));
    served.insert("/Builds/x/v2.manifest".to_string(), manifest("2.0", v2_files));
    let parsed = crate::epic::manifest::parse(&served["/Builds/x/v1.manifest"]).unwrap();
    for (info, data) in [(&parsed.chunks[0], &d1), (&parsed.chunks[1], &d2), (&parsed.chunks[2], &d3)] {
        served.insert(format!("/Builds/x/{}", parsed.chunk_path(info)), encode(data, true));
    }
    let base = serve(served, Arc::new(AtomicUsize::new(0)), Arc::new(Misses::default()));
    let game = temp_game("orphans-download");
    let list = temp_game("orphans-download-list").join("installed.files");
    let cancel = AtomicBool::new(false);
    let mk = |manifest_file: &str, build: &str| Request {
        info: BuildInfo {
            cdns: vec![Cdn { base: base.clone(), dir: "/Builds/x".into(), auth: String::new() }],
            manifest_file: manifest_file.into(),
            build_version: build.into(),
            deployment_id: "dep".into(),
        },
        game_dir: game.to_path_buf(),
        scratch_dir: None,
        storage_label: "Test storage".into(),
        tags: vec![],
        max_workers: 4,
        process_workers: 2,
        ca_bundle: String::new(),
        file_list: Some(list.clone()),
    };

    run(&mk("v1.manifest", "1.0"), &cancel, &Recorder::default()).unwrap();
    assert_eq!(fs::read(game.join("old.bin")).unwrap(), old_bytes);
    let events = Recorder::default();
    let done = run(&mk("v2.manifest", "2.0"), &cancel, &events).unwrap();
    assert_eq!(done.build_version, "2.0");
    assert_eq!(events.replaced.load(Ordering::SeqCst), 1, "a.bin goes through the swap");
    assert_eq!(fs::read(game.join("a.bin")).unwrap(), d3, "the changed file is replaced");
    assert!(!game.join("old.bin").exists(), "the file that left the build is removed");
    assert!(events.logs.lock().unwrap().iter().any(|l| l.contains("pruned 1 files")));
    assert_eq!(
        fs::read_to_string(&list).unwrap(),
        format!("{}\na.bin\n", install_dir_key(&game)),
    );
    let _ = fs::remove_dir_all(&game);
    let _ = fs::remove_dir_all(list.parent().unwrap());
}

#[test]
fn fresh_install_then_rerun_then_repair() {
    let fx = fixture();
    let game = temp_game("e2e");
    let cancel = AtomicBool::new(false);

    let events = Recorder::default();
    let done = run(&request(&fx, &game), &cancel, &events).unwrap();
    for (path, bytes) in &fx.expected {
        assert_eq!(&fs::read(game.join(path)).unwrap(), bytes, "{path}");
    }
    assert!(!game.join("fr.txt").exists());
    assert_eq!(done.build_version, "9.9");
    assert_eq!(done.launch_exe, "a.bin");
    assert_eq!(done.prereq_path, "redist/setup.exe");
    assert!(done.prereq_read);
    assert_eq!(done.to_json()["args"], serde_json::json!(["-PCStore=EGS", "-log=a b.txt"]));
    assert_eq!(done.deployment_id, "dep");
    assert_eq!(done.disk_bytes, 4000 + 2096 + 100);
    assert_eq!(events.replaced.load(Ordering::SeqCst), 1);
    assert_eq!(*events.last_progress.lock().unwrap(), (6196, 6196));
    assert!(!game.join(BESIDE_CACHE_DIR).exists());
    assert!(!game.join(staging::DIR_NAME).exists());

    let hits_before = fx.hits.load(Ordering::Relaxed);
    let again = Recorder::default();
    run(&request(&fx, &game), &cancel, &again).unwrap();
    assert_eq!(fx.hits.load(Ordering::Relaxed) - hits_before, 1, "only the manifest is fetched");
    assert_eq!(again.sizes.lock().unwrap().0, 0);
    assert_eq!(again.replaced.load(Ordering::SeqCst), 1);
    let checks = again.checks.lock().unwrap().clone();
    assert_eq!(checks.first(), Some(&(0, 6196, 0, checks[0].3)), "the check shows before the first file is read");
    assert_eq!(checks.last(), Some(&(6196, 6196, checks[0].3, checks[0].3)));

    fs::write(game.join("b/c.bin"), b"damaged").unwrap();
    let repair = Recorder::default();
    run(&request(&fx, &game), &cancel, &repair).unwrap();
    assert_eq!(fs::read(game.join("b/c.bin")).unwrap(), fx.expected[1].1);
    assert_eq!(repair.sizes.lock().unwrap().0, 2096 + 0, "the damaged file and the hashless empty file");
    let _ = fs::remove_dir_all(&game);
}

#[test]
fn a_refused_update_switch_replaces_nothing() {
    let fx = fixture();
    let game = temp_game("refuse");
    fs::create_dir_all(&game).unwrap();
    fs::write(game.join("a.bin"), b"old contents").unwrap();
    let cancel = AtomicBool::new(false);
    let events = Recorder { refuse: true, ..Default::default() };
    let err = run(&request(&fx, &game), &cancel, &events).unwrap_err();
    assert!(matches!(err, Stop::Failed(_)), "{err:?}");
    assert_eq!(fs::read(game.join("a.bin")).unwrap(), b"old contents");
    let stage = game.join(staging::DIR_NAME);
    let leftovers = fs::read_dir(&stage).map(|e| e.flatten().filter(|e| e.file_name() != "owner").count()).unwrap_or(0);
    assert_eq!(leftovers, 0);
    let _ = fs::remove_dir_all(&game);
}

#[test]
fn a_cancelled_run_reports_cancel() {
    let fx = fixture();
    let game = temp_game("cancel");
    let cancel = AtomicBool::new(true);
    let events = Recorder::default();
    assert_eq!(run(&request(&fx, &game), &cancel, &events).unwrap_err(), Stop::Cancelled);
    let _ = fs::remove_dir_all(&game);
}

fn kept_c(fx: &Fixture, game: &Path) -> bool {
    let c = &fx.expected[1].1;
    let partial = game.join(staging::DIR_NAME).join(staging::partial_name("b/c.bin", c.len() as u64, Some(Sha1::digest(c).into())));
    partial.is_file() && staging::list_path(&partial).is_file()
}

#[test]
fn a_chunk_that_cannot_be_fetched_fails_and_keeps_written_parts() {
    let misses = Arc::new(Misses::default());
    let fx = fixture_missing(true, Arc::clone(&misses));
    let game = temp_game("fetch-fail");
    let cancel = AtomicBool::new(false);
    let err = run(&request(&fx, &game), &cancel, &Recorder::default()).unwrap_err();
    assert!(matches!(&err, Stop::Failed(m) if m.starts_with("Download failed: ")), "{err:?}");
    assert_eq!(misses.seen.load(Ordering::SeqCst), crate::fetch_core::MAX_ITEM_ATTEMPTS as usize);
    assert!(kept_c(&fx, &game));
    let _ = fs::remove_dir_all(&game);
}

#[test]
fn a_cancel_during_the_last_fetch_attempt_reports_cancel_and_keeps_written_parts() {
    let cancel = Arc::new(AtomicBool::new(false));
    let last = crate::fetch_core::MAX_ITEM_ATTEMPTS as usize;
    let misses = Arc::new(Misses { seen: AtomicUsize::new(0), cancel_at: last, cancel: Arc::clone(&cancel) });
    let fx = fixture_missing(true, Arc::clone(&misses));
    let game = temp_game("fetch-cancel");
    let events = Recorder::default();
    assert_eq!(run(&request(&fx, &game), &cancel, &events).unwrap_err(), Stop::Cancelled);
    assert_eq!(misses.seen.load(Ordering::SeqCst), last);
    assert!(events.logs.lock().unwrap().iter().any(|l| l.contains(&format!("failed after {last} attempts"))));
    assert!(kept_c(&fx, &game));
    let _ = fs::remove_dir_all(&game);
}

fn place_partial(fx: &Fixture, game: &Path, data: &[u8], list: &str) -> PathBuf {
    let stage = staging::recover(game).unwrap();
    let a = &fx.expected[0].1;
    let partial = stage.join(staging::partial_name("a.bin", 4000, Some(Sha1::digest(a).into())));
    fs::write(&partial, data).unwrap();
    fs::write(staging::list_path(&partial), list).unwrap();
    partial
}

fn place_done_c(fx: &Fixture, game: &Path) {
    fs::create_dir_all(game.join("b")).unwrap();
    fs::write(game.join("b/c.bin"), &fx.expected[1].1).unwrap();
}

#[test]
fn a_paused_install_resumes_from_its_written_parts() {
    let fx = fixture();
    let game = temp_game("resume");
    place_done_c(&fx, &game);
    place_partial(&fx, &game, &fx.expected[0].1[..3000], "0\n");
    let stage = game.join(staging::DIR_NAME);
    fs::write(stage.join(staging::partial_name("gone.bin", 9, None)), b"old").unwrap();

    let events = Recorder::default();
    run(&request(&fx, &game), &AtomicBool::new(false), &events).unwrap();
    for (path, bytes) in &fx.expected {
        assert_eq!(&fs::read(game.join(path)).unwrap(), bytes, "{path}");
    }
    assert_eq!(fx.hits.load(Ordering::Relaxed), 2, "the manifest and the one chunk still missing");
    assert_eq!(*events.first_progress.lock().unwrap(), Some((2096 + 3000, 6196)));
    assert_eq!(*events.last_progress.lock().unwrap(), (6196, 6196));
    assert!(events.logs.lock().unwrap().iter().any(|l| l == "resuming a.bin with 3000 of 4000 bytes written"));
    assert!(!stage.exists());
    let _ = fs::remove_dir_all(&game);
}

#[test]
fn a_part_written_out_of_order_is_kept_too() {
    let fx = fixture();
    let game = temp_game("resume-tail");
    place_done_c(&fx, &game);
    let mut data = vec![0u8; 3000];
    data.extend_from_slice(&fx.expected[0].1[3000..]);
    place_partial(&fx, &game, &data, "3000\n");
    let events = Recorder::default();
    run(&request(&fx, &game), &AtomicBool::new(false), &events).unwrap();
    assert_eq!(fs::read(game.join("a.bin")).unwrap(), fx.expected[0].1);
    assert_eq!(*events.first_progress.lock().unwrap(), Some((2096 + 1000, 6196)));
    assert!(!game.join(staging::DIR_NAME).exists());
    let _ = fs::remove_dir_all(&game);
}

#[test]
fn a_partial_that_no_longer_matches_is_dropped() {
    let fx = fixture();
    let game = temp_game("badpartial");
    place_partial(&fx, &game, &fx.expected[0].1[..1234], "1234\n");
    let events = Recorder::default();
    run(&request(&fx, &game), &AtomicBool::new(false), &events).unwrap();
    assert_eq!(fs::read(game.join("a.bin")).unwrap(), fx.expected[0].1);
    assert_eq!(*events.first_progress.lock().unwrap(), Some((0, 6196)));
    assert!(!game.join(staging::DIR_NAME).exists());
    let _ = fs::remove_dir_all(&game);
}

#[test]
fn a_damaged_partial_fails_its_check_and_is_not_kept() {
    let fx = fixture();
    let game = temp_game("damagedpartial");
    place_partial(&fx, &game, &[0u8; 3000], "0\n");
    let err = run(&request(&fx, &game), &AtomicBool::new(false), &Recorder::default()).unwrap_err();
    assert_eq!(err, Stop::Failed("SHA-1 mismatch for a.bin".into()));
    assert!(staging::partials(&game.join(staging::DIR_NAME)).is_empty());
    let retry = Recorder::default();
    run(&request(&fx, &game), &AtomicBool::new(false), &retry).unwrap();
    assert_eq!(fs::read(game.join("a.bin")).unwrap(), fx.expected[0].1);
    let _ = fs::remove_dir_all(&game);
}

#[test]
fn guid_names_are_cache_names() {
    let c = chunk(5, 10);
    assert_eq!(cache::entry_name(&c, 0), guid_text(&c.guid));
    assert_eq!(cache::entry_name(&c, 2), format!("{}.2", guid_text(&c.guid)));
}

#[cfg(unix)]
#[test]
fn prune_orphans_skips_files_behind_a_symlinked_parent() {
    let root = temp_game("prune-symlink-parent");
    let game = root.join("game");
    let outside = root.join("outside");
    let nested = game.join("nested");
    let real = game.join("real");
    fs::create_dir_all(&nested).unwrap();
    fs::create_dir_all(&real).unwrap();
    fs::create_dir_all(&outside).unwrap();
    fs::write(outside.join("keep.bin"), b"outside").unwrap();
    fs::write(real.join("selected.bin"), b"keep").unwrap();
    fs::write(nested.join("old.bin"), b"gone").unwrap();
    fs::write(game.join("local.bin"), b"inside").unwrap();
    std::os::unix::fs::symlink(&outside, game.join("data")).unwrap();
    std::os::unix::fs::symlink(&real, game.join("alias")).unwrap();

    let previous = vec![
        "data/keep.bin".to_string(),
        "alias/selected.bin".to_string(),
        "nested/old.bin".to_string(),
        "local.bin".to_string(),
    ];
    let selected = HashSet::from(["real/selected.bin"]);
    let cancel = AtomicBool::new(false);
    let removed = prune_orphans(&game, &previous, &selected, &cancel, &mut || true, &|_| {}).unwrap();
    assert_eq!(removed, 2);
    assert!(outside.join("keep.bin").exists());
    assert!(real.join("selected.bin").exists());
    assert!(!nested.join("old.bin").exists());
    assert!(!game.join("local.bin").exists());
    let _ = fs::remove_dir_all(&root);
}

#[test]
fn file_list_for_a_different_install_folder_is_ignored() {
    let root = temp_game("file-list-folder-binding");
    let card_dir = root.join("sd/game");
    let internal_dir = root.join("internal/game");
    fs::create_dir_all(&card_dir).unwrap();
    fs::create_dir_all(&internal_dir).unwrap();
    let list = root.join("installs/app.files");
    fs::create_dir_all(list.parent().unwrap()).unwrap();
    fs::write(&list, format!("{}\nold.bin\n", install_dir_key(&card_dir))).unwrap();

    assert_eq!(read_file_list(Some(&list), &card_dir), vec!["old.bin"]);
    assert!(read_file_list(Some(&list), &internal_dir).is_empty());

    fs::write(&list, "old.bin\n").unwrap();
    assert!(read_file_list(Some(&list), &internal_dir).is_empty());
    let _ = fs::remove_dir_all(&root);
}

#[test]
fn prune_orphans_aborts_before_deleting_when_replace_gate_refuses() {
    let root = temp_game("prune-refused");
    fs::create_dir_all(&root).unwrap();
    fs::write(root.join("old.bin"), b"keep").unwrap();
    let ev = Recorder { refuse: true, ..Default::default() };
    let prev = vec!["old.bin".to_string()];
    let cancel = AtomicBool::new(false);
    let err = prune_orphans(&root, &prev, &HashSet::new(), &cancel, &mut || ev.before_replace(), &|_| {}).unwrap_err();
    assert!(matches!(err, Stop::Failed(ref m) if m.contains("updating")), "{err:?}");
    assert_eq!(ev.replaced.load(Ordering::SeqCst), 1);
    assert!(root.join("old.bin").exists());
    let _ = fs::remove_dir_all(&root);
}

#[test]
fn prune_orphans_stops_when_cancelled() {
    let root = temp_game("prune-cancelled");
    fs::create_dir_all(&root).unwrap();
    fs::write(root.join("a.bin"), b"a").unwrap();
    fs::write(root.join("b.bin"), b"b").unwrap();
    let cancel = AtomicBool::new(false);
    let prev = vec!["a.bin".to_string(), "b.bin".to_string()];
    let err = prune_orphans(
        &root,
        &prev,
        &HashSet::new(),
        &cancel,
        &mut || {
            cancel.store(true, Ordering::SeqCst);
            true
        },
        &|_| {},
    )
    .unwrap_err();
    assert_eq!(err, Stop::Cancelled);
    assert!(root.join("a.bin").exists());
    assert!(root.join("b.bin").exists());
    let _ = fs::remove_dir_all(&root);
}

#[cfg(unix)]
#[test]
fn prune_orphans_propagates_deletion_errors_and_retries_idempotently() {
    use std::os::unix::fs::PermissionsExt;

    let root = temp_game("prune-delete-error");
    let locked = root.join("locked");
    fs::create_dir_all(&locked).unwrap();
    fs::write(root.join("first.bin"), b"1").unwrap();
    fs::write(locked.join("stuck.bin"), b"2").unwrap();
    fs::set_permissions(&locked, fs::Permissions::from_mode(0o555)).unwrap();

    let prev = vec!["first.bin".to_string(), "locked/stuck.bin".to_string()];
    let cancel = AtomicBool::new(false);
    let first = prune_orphans(&root, &prev, &HashSet::new(), &cancel, &mut || true, &|_| {});
    fs::set_permissions(&locked, fs::Permissions::from_mode(0o755)).unwrap();

    match first {
        Ok(removed) => {
            assert_eq!(removed, 2);
            assert!(!root.join("first.bin").exists());
            assert!(!locked.join("stuck.bin").exists());
        }
        Err(err) => {
            assert!(matches!(err, Stop::Failed(ref m) if m.contains("locked/stuck.bin")), "{err:?}");
            assert!(!root.join("first.bin").exists());
            assert!(locked.join("stuck.bin").exists());

            let retried = prune_orphans(&root, &prev, &HashSet::new(), &cancel, &mut || true, &|_| {}).unwrap();
            assert_eq!(retried, 1);
            assert!(!locked.join("stuck.bin").exists());
        }
    }
    let _ = fs::remove_dir_all(&root);
}

#[test]
fn safe_relative_rejects_line_breaks() {
    assert!(!safe_relative("save\nnotes.txt"));
    assert!(!safe_relative("save\rnotes.txt"));
    assert!(!safe_relative("save.txt\r"));
    assert!(safe_relative("sub/save-notes.txt"));
}

#[test]
fn prune_orphans_preserves_selected_file_when_another_path_shares_inode() {
    let root = temp_game("prune-same-inode");
    let real = root.join("real");
    let old = root.join("old");
    fs::create_dir_all(&real).unwrap();
    fs::create_dir_all(&old).unwrap();
    fs::write(real.join("selected.bin"), b"keep").unwrap();
    fs::hard_link(real.join("selected.bin"), old.join("alias.bin")).unwrap();

    let prev = vec!["old/alias.bin".to_string()];
    let selected = HashSet::from(["real/selected.bin"]);
    let cancel = AtomicBool::new(false);
    let removed = prune_orphans(&root, &prev, &selected, &cancel, &mut || true, &|_| {}).unwrap();
    assert_eq!(removed, 0);
    assert!(real.join("selected.bin").exists());
    assert!(old.join("alias.bin").exists());
    let _ = fs::remove_dir_all(&root);
}
