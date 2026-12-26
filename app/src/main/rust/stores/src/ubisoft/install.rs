use std::collections::HashMap;
use std::io::{Read, Seek, SeekFrom};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::{Duration, Instant};

use futures_util::stream::{self, StreamExt};
use serde_json::{json, Value as Json};
use sha1::{Digest, Sha1};

use super::demux::Demux;
use super::manifest::{self, File};
use super::service::{Downloads, Ownership};
use crate::amazon::install::{cancelled, until_cancelled, Events, ReplaceGate, Stop};
use crate::grow_write::{is_cancel, probe_holes, GrowFront};
use crate::steam::depot_writer::{allocation_unit, available_space_bytes};

const SIGN_BATCH: usize = 200;
const WINDOW: usize = 16;
const TRIES: usize = 4;

pub struct Request {
    pub ticket: String,
    pub session_id: String,
    pub product_id: u32,
    pub manifest: String,
    pub folder: PathBuf,
    pub language: String,
}

impl Request {
    pub fn from_json(v: &Json) -> Result<Self, String> {
        let s = |k: &str| v.get(k).and_then(|x| x.as_str()).unwrap_or("").to_string();
        let product_id = v.get("productId").and_then(|x| x.as_u64()).ok_or("no product id")? as u32;
        let folder = PathBuf::from(s("folder"));
        if s("ticket").is_empty() || folder.as_os_str().is_empty() {
            return Err("The install request is incomplete".into());
        }
        Ok(Request { ticket: s("ticket"), session_id: s("sessionId"), product_id, manifest: s("manifest"), folder, language: s("language") })
    }
}

pub struct Done {
    pub files: usize,
    pub bytes: u64,
    pub chunks: Vec<manifest::Chunk>,
    pub setup: Json,
    pub language: String,
}

pub fn chunks_json(chunks: &[manifest::Chunk]) -> Json {
    Json::Array(chunks.iter().map(|c| json!({ "id": c.id, "tags": c.tags })).collect())
}

pub fn setup_json(m: &manifest::Manifest) -> Json {
    json!({
        "installRuns": m.install_runs.iter().map(|(exe, args, what)| json!({ "exe": exe, "arguments": args, "description": what })).collect::<Vec<_>>(),
        "registry": m.registry.iter().map(|r| json!({ "key": r.key, "number": r.number, "values": r.values.iter().map(|(n, v)| json!({ "name": n, "value": v })).collect::<Vec<_>>() })).collect::<Vec<_>>(),
    })
}

impl Done {
    pub fn to_json(&self) -> Json {
        json!({ "files": self.files, "bytes": self.bytes, "chunks": chunks_json(&self.chunks), "setup": self.setup.clone(), "language": self.language })
    }
}

pub fn safe_path(root: &Path, name: &str) -> Result<PathBuf, String> {
    let unsafe_path = || format!("The manifest names an unsafe path: {name}");
    let mut out = root.to_path_buf();
    for component in Path::new(name.trim_start_matches('/')).components() {
        match component {
            Component::Normal(part) => out.push(part),
            Component::CurDir => {}
            _ => return Err(unsafe_path()),
        }
    }
    if out == root {
        return Err(unsafe_path());
    }
    Ok(out)
}

fn names_the_folder(name: &str) -> bool {
    Path::new(name.trim_start_matches('/')).components().all(|c| c == Component::CurDir)
}

fn sha1(b: &[u8]) -> Vec<u8> {
    Sha1::digest(b).to_vec()
}

/// The slice as served and as unpacked must both match the manifest, so a bad proxy or a truncated body never lands in the game.
pub fn checked(method: u64, raw: &[u8], s: &manifest::Slice) -> Result<Vec<u8>, String> {
    if let Some(n) = s.download_size {
        if raw.len() as u32 != n {
            return Err(format!("a slice is {} bytes, the manifest says {n}", raw.len()));
        }
    }
    if !s.download_sha1.is_empty() && sha1(raw) != s.download_sha1 {
        return Err("a slice failed its download checksum".into());
    }
    let out = manifest::decompress(method, raw)?;
    if s.size != 0 && out.len() as u32 != s.size {
        return Err(format!("a slice unpacked to {} bytes, the manifest says {}", out.len(), s.size));
    }
    if s.content_sha1.len() == 20 && sha1(&out) != s.content_sha1 {
        return Err("a slice failed its content checksum".into());
    }
    Ok(out)
}

/// Whether a file of the right size already holds every slice the manifest lists for it; a file that cannot be checked is fetched again.
fn already_installed(path: &Path, f: &File, cancel: &AtomicBool) -> Result<bool, Stop> {
    if f.slices.iter().any(|s| s.content_sha1.len() != 20 || s.size == 0) {
        return Ok(false);
    }
    let Ok(mut file) = std::fs::File::open(path) else { return Ok(false) };
    let mut buf = Vec::new();
    for s in &f.slices {
        cancelled(cancel)?;
        buf.resize(s.size as usize, 0);
        if file.seek(SeekFrom::Start(s.offset)).is_err() || file.read_exact(&mut buf).is_err() || sha1(&buf) != s.content_sha1 {
            return Ok(false);
        }
    }
    Ok(true)
}

fn slice_hash(s: &manifest::Slice) -> String {
    manifest::hex_upper(if s.download_sha1.is_empty() { &s.content_sha1 } else { &s.download_sha1 })
}

struct Job {
    file: usize,
    slice: usize,
    path: String,
}

fn client() -> Result<reqwest::Client, String> {
    reqwest::Client::builder()
        .connect_timeout(Duration::from_secs(20))
        .read_timeout(Duration::from_secs(30))
        .timeout(Duration::from_secs(120))
        .build()
        .map_err(|e| e.to_string())
}

async fn fetch(client: &reqwest::Client, urls: &[String]) -> Result<Vec<u8>, String> {
    let mut last = String::from("no URL");
    for attempt in 0..TRIES {
        for u in urls {
            match client.get(u).send().await {
                Ok(r) if r.status().is_success() => match r.bytes().await {
                    Ok(b) => return Ok(b.to_vec()),
                    Err(e) => last = e.to_string(),
                },
                Ok(r) => last = format!("HTTP {}", r.status().as_u16()),
                Err(e) => last = e.to_string(),
            }
        }
        tokio::time::sleep(Duration::from_millis(500 << attempt)).await;
    }
    Err(format!("a slice could not be downloaded ({last})"))
}

/// A Demux login holding a download_service connection for one product. Ubisoft drops idle sockets
/// while slices download, so signing reconnects and retries when the connection is gone.
struct Session {
    d: Demux,
    dl: Downloads,
}

const RECONNECTS: usize = 4;

impl Session {
    /// Opens a session, retrying a few times: Demux drops a connection now and then right after another closes.
    async fn open(req: &Request) -> Result<(Self, Vec<super::service::Owned>), String> {
        let mut last = String::new();
        for attempt in 0..3u32 {
            if attempt > 0 {
                tokio::time::sleep(Duration::from_secs(2 << attempt)).await;
            }
            match Self::open_once(req).await {
                Ok(s) => return Ok(s),
                Err(e) => last = e,
            }
        }
        Err(last)
    }

    async fn open_once(req: &Request) -> Result<(Self, Vec<super::service::Owned>), String> {
        let mut d = Demux::connect(&req.ticket).await?;
        let (mut own, owned) = Ownership::open(&mut d, &req.ticket, &req.session_id).await?;
        let token = own.token(&mut d, req.product_id).await?;
        let dl = Downloads::open(&mut d, &token).await?;
        Ok((Session { d, dl }, owned))
    }

    async fn sign(&mut self, req: &Request, paths: &[String], events: &dyn Events) -> Result<Vec<Vec<String>>, String> {
        let mut last = String::new();
        for attempt in 0..=RECONNECTS {
            if attempt > 0 {
                events.log(&format!("ubisoft: reconnecting after: {last}"));
                tokio::time::sleep(Duration::from_millis(500 << attempt.min(4))).await;
                match Session::open(req).await {
                    Ok((fresh, _)) => *self = fresh,
                    Err(e) => {
                        last = e;
                        continue;
                    }
                }
            }
            match self.dl.sign(&mut self.d, req.product_id, paths).await {
                Ok(urls) => return Ok(urls),
                Err(e) if e.contains("does not own") => return Err(e),
                Err(e) => last = e,
            }
        }
        Err(last)
    }
}

/// The manifest of an install, without downloading the game.
pub fn chunks(req: &Request) -> Result<manifest::Manifest, String> {
    let rt = tokio::runtime::Builder::new_current_thread().enable_all().build().map_err(|e| e.to_string())?;
    rt.block_on(async {
        let (mut sess, owned) = Session::open(req).await?;
        let manifest_id = if req.manifest.is_empty() {
            owned.iter().find(|o| o.product_id == req.product_id).map(|o| o.manifest.clone()).unwrap_or_default()
        } else {
            req.manifest.clone()
        };
        if manifest_id.is_empty() {
            return Err("Ubisoft lists no download for this game".to_string());
        }
        let client = client()?;
        struct Quiet;
        impl Events for Quiet {
            fn log(&self, _: &str) {}
            fn status(&self, _: &str) {}
            fn checking(&self, _: u64, _: u64, _: u32, _: u32) {}
            fn sizes(&self, _: u64, _: u64) {}
            fn progress(&self, _: u64, _: u64, _: u32, _: u32) {}
            fn before_replace(&self) -> bool { false }
        }
        let urls = sess.sign(req, &[format!("manifests/{manifest_id}.manifest")], &Quiet).await?;
        let raw = fetch(&client, urls.first().map(|v| v.as_slice()).unwrap_or_default()).await?;
        let language = if req.language.is_empty() { "en-US" } else { req.language.as_str() };
        let mut owned_ids: Vec<u32> = owned.iter().filter(|o| o.owned).map(|o| o.product_id).collect();
        owned_ids.push(req.product_id);
        Ok(manifest::parse_owned(&manifest::decode(&raw)?, language, &owned_ids)?)
    })
}

pub fn run(req: &Request, cancel: &AtomicBool, events: &dyn Events) -> Result<Done, Stop> {
    let rt = tokio::runtime::Builder::new_current_thread().enable_all().build().map_err(|e| Stop::Failed(e.to_string()))?;
    let done = rt.block_on(until_cancelled(cancel, install(req, cancel, events)));
    rt.shutdown_background();
    done
}

struct Part {
    file: std::fs::File,
    front: GrowFront,
}

impl Part {
    fn create(path: &Path, holes: bool) -> std::io::Result<Part> {
        Ok(Part { file: std::fs::File::create(path)?, front: GrowFront::new(holes) })
    }

    fn write(&self, offset: u64, data: &[u8], cancel: &AtomicBool) -> std::io::Result<()> {
        self.front.write_all_at(&self.file, offset, data, cancel)
    }

    fn finish(self, size: u64, cancel: &AtomicBool) -> std::io::Result<()> {
        if self.file.metadata()?.len() < size {
            self.front.extend_to(&self.file, size, cancel)?;
        }
        self.file.sync_all()
    }
}

fn needs_room(probed: Option<bool>) -> bool {
    probed != Some(true)
}

fn room_for(needed: u64, available: Option<u64>) -> Result<(), String> {
    match available {
        Some(free) if free < needed => {
            Err(format!("Not enough space: need {} MiB, have {} MiB", needed.div_ceil(1024 * 1024), free / (1024 * 1024)))
        }
        _ => Ok(()),
    }
}

fn on_disk(sizes: impl Iterator<Item = u64>, unit: u64) -> u64 {
    sizes.fold(0, |sum, size| sum.saturating_add(size.div_ceil(unit.max(1)).saturating_mul(unit.max(1))))
}

struct LeftOut {
    name: String,
    path: PathBuf,
    size: u64,
}

fn left_out(folder: &Path, names: &[String]) -> Vec<LeftOut> {
    names
        .iter()
        .filter_map(|name| {
            let path = safe_path(folder, name).ok()?;
            let size = std::fs::metadata(&path).ok().filter(|md| md.is_file())?.len();
            Some(LeftOut { name: name.clone(), path, size })
        })
        .collect()
}

fn remove_left_out(files: &[LeftOut], gate: &ReplaceGate, events: &dyn Events) -> Result<(), Stop> {
    for f in files {
        allowed(&f.name, gate, events)?;
        if std::fs::remove_file(&f.path).is_ok() {
            events.log(&format!("ubisoft: removed {}, which this install leaves out", f.name));
        }
    }
    Ok(())
}

fn allowed(name: &str, gate: &ReplaceGate, events: &dyn Events) -> Result<(), Stop> {
    if gate.allow(events) {
        return Ok(());
    }
    Err(Stop::Failed(format!("Could not finish {name}: the install record could not be updated")))
}

fn put_in_place(part: &Path, path: &Path, name: &str, gate: &ReplaceGate, events: &dyn Events) -> Result<(), Stop> {
    allowed(name, gate, events)?;
    std::fs::rename(part, path).map_err(|e| Stop::Failed(format!("Could not finish {name}: {e}")))
}

fn unwritten(name: &str, e: std::io::Error) -> Stop {
    if is_cancel(&e) {
        Stop::Cancelled
    } else {
        Stop::Failed(format!("Could not write {name}: {e}"))
    }
}

async fn install(req: &Request, cancel: &AtomicBool, events: &dyn Events) -> Result<Done, Stop> {
    let fail = Stop::Failed;
    events.status("Connecting to Ubisoft");
    let (mut sess, owned) = Session::open(req).await.map_err(fail)?;
    let manifest_id = if req.manifest.is_empty() {
        owned.iter().find(|o| o.product_id == req.product_id).map(|o| o.manifest.clone()).unwrap_or_default()
    } else {
        req.manifest.clone()
    };
    if manifest_id.is_empty() {
        return Err(Stop::Failed("Ubisoft lists no download for this game".into()));
    }
    let client = client().map_err(fail)?;

    events.status("Reading the game's file list");
    let urls = sess.sign(req, &[format!("manifests/{manifest_id}.manifest")], events).await.map_err(fail)?;
    let raw = fetch(&client, urls.first().map(|v| v.as_slice()).unwrap_or_default()).await.map_err(fail)?;
    let decoded = manifest::decode(&raw).map_err(fail)?;
    let language = if req.language.is_empty() { "en-US" } else { req.language.as_str() };
    let mut owned_ids: Vec<u32> = owned.iter().filter(|o| o.owned).map(|o| o.product_id).collect();
    owned_ids.push(req.product_id);
    let m = manifest::parse_owned(&decoded, language, &owned_ids).map_err(fail)?;
    events.log(&format!("ubisoft: manifest {manifest_id} files={} chunks={} skipped={} compression={}", m.files.len(), m.chunks.len(), m.skipped.len(), m.compression));
    let left_out = left_out(&req.folder, &m.skipped);

    std::fs::create_dir_all(&req.folder).map_err(|e| Stop::Failed(format!("Could not create the game folder: {e}")))?;
    let total: u64 = m.files.iter().map(|f| f.size).sum();
    let files_total = m.files.len() as u32;
    let mut pending: Vec<usize> = Vec::new();
    let mut done_bytes = 0u64;
    let mut done_files = 0u32;
    for (i, f) in m.files.iter().enumerate() {
        cancelled(cancel)?;
        if f.dir && names_the_folder(&f.name) {
            done_files += 1;
            continue;
        }
        let path = safe_path(&req.folder, &f.name).map_err(fail)?;
        if f.dir {
            std::fs::create_dir_all(&path).map_err(|e| Stop::Failed(e.to_string()))?;
            done_files += 1;
            continue;
        }
        if std::fs::metadata(&path).map(|md| md.len() == f.size).unwrap_or(false) && already_installed(&path, f, cancel)? {
            done_bytes += f.size;
            done_files += 1;
            continue;
        }
        pending.push(i);
    }
    let pending_bytes: u64 = pending.iter().map(|&i| m.files[i].size).sum();
    events.sizes(pending_bytes, total);
    events.log(&format!("ubisoft: {} of {} files to fetch, {pending_bytes} bytes", pending.len(), m.files.len()));

    let bucketed = match pending.iter().flat_map(|&i| m.files[i].slices.first()).next() {
        None => true,
        Some(s) => {
            let h = slice_hash(s);
            let probe = sess.sign(req, &[manifest::slice_path(true, &h), manifest::slice_path(false, &h)], events).await.map_err(fail)?;
            let mut v3 = true;
            for (layout, list) in [true, false].into_iter().zip(probe.iter()) {
                if let Some(u) = list.first() {
                    if client.get(u).send().await.map(|r| r.status().is_success()).unwrap_or(false) {
                        v3 = layout;
                        break;
                    }
                }
            }
            v3
        }
    };

    let probed = probe_holes(&req.folder);
    let holes = probed.unwrap_or(true);
    let mut parts: HashMap<usize, Part> = HashMap::new();
    let mut remaining: HashMap<usize, usize> = HashMap::new();
    let mut jobs = Vec::new();
    for &i in &pending {
        let f: &File = &m.files[i];
        let path = safe_path(&req.folder, &f.name).map_err(fail)?;
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent).map_err(|e| Stop::Failed(e.to_string()))?;
        }
        let part = path.with_extension(format!("{}part", path.extension().map(|e| format!("{}.", e.to_string_lossy())).unwrap_or_default()));
        let part = Part::create(&part, holes).map_err(|e| Stop::Failed(format!("Could not write {}: {e}", f.name)))?;
        parts.insert(i, part);
        remaining.insert(i, f.slices.len());
        for (si, s) in f.slices.iter().enumerate() {
            jobs.push(Job { file: i, slice: si, path: manifest::slice_path(bucketed, &slice_hash(s)) });
        }
    }

    let unit = allocation_unit(&req.folder);
    let needed = on_disk(pending.iter().map(|&i| m.files[i].size), unit);
    let freed = on_disk(left_out.iter().map(|f| f.size), unit);
    if needs_room(probed) {
        room_for(needed.saturating_sub(freed), available_space_bytes(&req.folder)).map_err(fail)?;
    }

    let gate = ReplaceGate::new();
    cancelled(cancel)?;
    remove_left_out(&left_out, &gate, events)?;
    if needs_room(probed) && !left_out.is_empty() {
        room_for(needed, available_space_bytes(&req.folder)).map_err(fail)?;
    }
    let progress = AtomicU64::new(done_bytes);
    let mut finished_files = done_files;
    let mut last_report = Instant::now();
    events.status("Downloading");
    for batch in jobs.chunks(SIGN_BATCH) {
        cancelled(cancel)?;
        let paths: Vec<String> = batch.iter().map(|j| j.path.clone()).collect();
        let signed = sess.sign(req, &paths, events).await.map_err(fail)?;
        let mut slices = stream::iter(batch.iter().zip(signed.into_iter()))
            .map(|(job, urls)| {
                let client = &client;
                let m = &m;
                async move {
                    let s = &m.files[job.file].slices[job.slice];
                    let raw = fetch(client, &urls).await?;
                    let out = checked(m.compression, &raw, s).map_err(|e| format!("{}: {e}", m.files[job.file].name))?;
                    Ok::<_, String>((job.file, job.slice, out))
                }
            })
            .buffer_unordered(WINDOW);
        while let Some(r) = slices.next().await {
            cancelled(cancel)?;
            let (fi, si, data) = r.map_err(fail)?;
            let s = &m.files[fi].slices[si];
            parts[&fi].write(s.offset, &data, cancel).map_err(|e| unwritten(&m.files[fi].name, e))?;
            progress.fetch_add(data.len() as u64, Ordering::Relaxed);
            let left = remaining.get_mut(&fi).unwrap();
            *left -= 1;
            if *left == 0 {
                parts.remove(&fi).unwrap().finish(m.files[fi].size, cancel).map_err(|e| unwritten(&m.files[fi].name, e))?;
                let path = safe_path(&req.folder, &m.files[fi].name).map_err(fail)?;
                let part = path.with_extension(format!("{}part", path.extension().map(|e| format!("{}.", e.to_string_lossy())).unwrap_or_default()));
                put_in_place(&part, &path, &m.files[fi].name, &gate, events)?;
                finished_files += 1;
            }
            if last_report.elapsed() > Duration::from_millis(250) {
                events.progress(progress.load(Ordering::Relaxed), total, finished_files, files_total);
                last_report = Instant::now();
            }
        }
    }
    for i in pending.iter().copied().filter(|i| m.files[*i].slices.is_empty()) {
        let path = safe_path(&req.folder, &m.files[i].name).map_err(fail)?;
        parts.remove(&i).unwrap().finish(m.files[i].size, cancel).map_err(|e| unwritten(&m.files[i].name, e))?;
        let part = path.with_extension(format!("{}part", path.extension().map(|e| format!("{}.", e.to_string_lossy())).unwrap_or_default()));
        put_in_place(&part, &path, &m.files[i].name, &gate, events)?;
        finished_files += 1;
    }
    events.progress(total, total, finished_files, files_total);
    Ok(Done { files: m.files.len(), bytes: total, chunks: m.chunks.clone(), setup: setup_json(&m), language: m.language.clone() })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn refuses_paths_that_leave_the_folder() {
        let root = Path::new("/games/x");
        assert!(safe_path(root, "../evil").is_err());
        assert!(safe_path(root, "a/../../evil").is_err());
        assert_eq!(safe_path(root, "/bin/game.exe").unwrap(), root.join("bin/game.exe"));
        assert!(safe_path(root, "./../evil").is_err());
    }

    #[test]
    fn accepts_names_that_start_in_the_current_folder() {
        let root = Path::new("/games/x");
        assert_eq!(safe_path(root, "./alut.dll").unwrap(), root.join("alut.dll"));
        assert_eq!(safe_path(root, "./bin/./game.exe").unwrap(), root.join("bin/game.exe"));
        assert_eq!(safe_path(root, "alut.dll").unwrap(), root.join("alut.dll"));
    }

    #[test]
    fn refuses_names_without_a_file_name() {
        let root = Path::new("/games/x");
        for name in [".", "./", "/./", "", "/"] {
            assert!(safe_path(root, name).is_err(), "{name:?}");
        }
    }

    #[test]
    fn a_directory_entry_may_name_the_game_folder_itself() {
        for name in ["", "/", ".", "./", "/./"] {
            assert!(names_the_folder(name), "{name:?}");
        }
        for name in ["bin", "./bin", "..", "./..", "a/.."] {
            assert!(!names_the_folder(name), "{name:?}");
        }
    }

    #[test]
    fn a_cancel_stops_a_download_that_stopped_moving() {
        let server = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/slice", server.local_addr().unwrap());
        let cancel = AtomicBool::new(false);
        let rt = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
        let started = Instant::now();
        let result = std::thread::scope(|scope| {
            scope.spawn(|| {
                let _quiet = server.accept().unwrap();
                cancel.store(true, Ordering::SeqCst);
                std::thread::sleep(Duration::from_secs(2));
            });
            let http = client().unwrap();
            rt.block_on(until_cancelled(&cancel, async { fetch(&http, &[url]).await.map_err(Stop::Failed) })).map(|_| started.elapsed())
                .map_err(|stop| (stop, started.elapsed()))
        });
        let (stop, took) = result.unwrap_err();
        assert_eq!(stop, Stop::Cancelled);
        assert!(took < Duration::from_secs(2), "{took:?}");
    }

    #[test]
    fn work_that_finishes_is_not_reported_as_cancelled() {
        let rt = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
        let cancel = AtomicBool::new(false);
        assert_eq!(rt.block_on(until_cancelled(&cancel, async { Ok(7) })), Ok(7));
        assert_eq!(rt.block_on(until_cancelled::<u8>(&cancel, async { Err(Stop::Failed("x".into())) })), Err(Stop::Failed("x".into())));
    }

    #[test]
    fn a_cancel_stops_the_check_of_a_file_on_disk() {
        let data = b"slice".to_vec();
        let dir = std::env::temp_dir().join(format!("ubisoft-check-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("game.exe");
        std::fs::write(&path, &data).unwrap();
        let slice = manifest::Slice { size: 5, download_size: None, download_sha1: Vec::new(), content_sha1: sha1(&data), offset: 0 };
        let whole = File { name: "game.exe".into(), size: 5, dir: false, slices: vec![slice.clone()] };
        let changed = File { slices: vec![manifest::Slice { content_sha1: vec![0; 20], ..slice }], ..whole.clone() };
        let cancel = AtomicBool::new(false);
        let before = (already_installed(&path, &whole, &cancel), already_installed(&path, &changed, &cancel));
        cancel.store(true, Ordering::SeqCst);
        let after = already_installed(&path, &whole, &cancel);
        std::fs::remove_file(&path).unwrap();
        std::fs::remove_dir(&dir).unwrap();
        assert_eq!(before, (Ok(true), Ok(false)));
        assert_eq!(after, Err(Stop::Cancelled));
    }

    #[test]
    fn a_part_only_grows_as_its_slices_arrive_where_files_cannot_keep_holes() {
        let dir = std::env::temp_dir().join(format!("ubisoft-part-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("data.part");
        let cancel = AtomicBool::new(false);
        let part = Part::create(&path, false).unwrap();
        let created = std::fs::metadata(&path).unwrap().len();
        part.write(3, b"late", &cancel).unwrap();
        part.write(0, b"abc", &cancel).unwrap();
        let written = std::fs::metadata(&path).unwrap().len();
        part.finish(9, &cancel).unwrap();
        let data = std::fs::read(&path).unwrap();
        let kept = [true, false].map(|holes| {
            let part = Part::create(&path, holes).unwrap();
            part.write(0, b"longer", &cancel).unwrap();
            part.finish(3, &cancel).unwrap();
            std::fs::read(&path).unwrap()
        });
        let stopped = Part::create(&path, false).unwrap();
        cancel.store(true, Ordering::SeqCst);
        let stop = stopped.finish(1 << 40, &cancel).map_err(|e| unwritten("data", e));
        let left = std::fs::metadata(&path).unwrap().len();
        std::fs::remove_file(&path).unwrap();
        std::fs::remove_dir(&dir).unwrap();
        assert_eq!((created, written), (0, 7));
        assert_eq!(data, b"abclate\0\0");
        assert_eq!(kept, [b"longer", b"longer"]);
        assert_eq!((stop, left), (Err(Stop::Cancelled), 0));
    }

    #[test]
    fn a_download_that_cannot_fit_is_refused_before_it_starts() {
        const MIB: u64 = 1024 * 1024;
        assert_eq!(Err("Not enough space: need 3 MiB, have 2 MiB".to_string()), room_for(3 * MIB, Some(2 * MIB)));
        assert_eq!(Ok(()), room_for(3 * MIB, Some(3 * MIB)));
        assert_eq!(Err("Not enough space: need 3 MiB, have 0 MiB".to_string()), room_for(3 * MIB, Some(0)));
        assert_eq!(Ok(()), room_for(3 * MIB, None));
    }

    #[test]
    fn small_files_count_as_the_space_they_take() {
        assert_eq!(on_disk([1, 131072, 131073, 0].into_iter(), 131072), 4 * 131072);
        assert_eq!(on_disk([5, 7].into_iter(), 0), 12);
        assert!(allocation_unit(&std::env::temp_dir()) > 1);
        assert_eq!(allocation_unit(Path::new("/nonexistent-droiddeck-card")), 1);
    }

    #[test]
    fn the_record_changes_before_the_first_file_is_put_in_place_or_removed() {
        struct Record(AtomicU64, bool);
        impl Events for Record {
            fn log(&self, _: &str) {}
            fn status(&self, _: &str) {}
            fn checking(&self, _: u64, _: u64, _: u32, _: u32) {}
            fn sizes(&self, _: u64, _: u64) {}
            fn progress(&self, _: u64, _: u64, _: u32, _: u32) {}
            fn before_replace(&self) -> bool {
                self.0.fetch_add(1, Ordering::SeqCst);
                self.1
            }
        }
        let dir = std::env::temp_dir().join(format!("dd-ubi-replace-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let (part, old, new) = (dir.join("part"), dir.join("old"), dir.join("new"));
        let mut seen = Vec::new();
        for allowed in [false, true] {
            let events = Record(AtomicU64::new(0), allowed);
            let gate = ReplaceGate::new();
            for target in [&new, &old, &old] {
                std::fs::write(&part, "next").unwrap();
                if target == &old {
                    std::fs::write(&old, "last").unwrap();
                } else {
                    let _ = std::fs::remove_file(&new);
                }
                let ok = put_in_place(&part, target, "data", &gate, &events).is_ok();
                seen.push((ok, std::fs::read_to_string(target).unwrap_or_default(), events.0.load(Ordering::SeqCst)));
            }
            let gate = ReplaceGate::new();
            let names = ["old".to_string(), "gone".to_string(), "../old".to_string()];
            let found = left_out(&dir, &names);
            assert_eq!(vec![("old", 4)], found.iter().map(|f| (f.name.as_str(), f.size)).collect::<Vec<_>>());
            assert!(remove_left_out(&[], &gate, &events).is_ok());
            assert_eq!(allowed, remove_left_out(&found, &gate, &events).is_ok());
            assert_eq!((!allowed, 2), (old.exists(), events.0.load(Ordering::SeqCst)));
        }
        for f in [&part, &old, &new] {
            let _ = std::fs::remove_file(f);
        }
        std::fs::remove_dir(&dir).unwrap();
        let (next, last) = ("next".to_string(), "last".to_string());
        assert_eq!(seen, [
            (false, String::new(), 1), (false, last.clone(), 1), (false, last, 1),
            (true, next.clone(), 1), (true, next.clone(), 1), (true, next, 1),
        ]);
    }

    #[test]
    fn space_is_checked_unless_the_card_is_known_to_hold_gaps_for_free() {
        assert!(needs_room(Some(false)));
        assert!(needs_room(probe_holes(std::path::Path::new("/nonexistent-droiddeck-card"))));
        assert!(!needs_room(Some(true)));
    }

    #[test]
    fn checks_a_slice_as_served_and_unpacked() {
        let data = b"slice".to_vec();
        let ok = manifest::Slice { size: 5, download_size: Some(5), download_sha1: sha1(&data), content_sha1: Vec::new(), offset: 0 };
        assert_eq!(checked(0, &data, &ok).unwrap(), data);
        let bad = manifest::Slice { download_sha1: vec![0; 20], ..ok.clone() };
        assert!(checked(0, &data, &bad).is_err());
        let short = manifest::Slice { download_size: Some(4), ..ok };
        assert!(checked(0, &data, &short).is_err());
    }
}
