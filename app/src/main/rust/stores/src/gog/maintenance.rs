use std::collections::{HashMap, HashSet};
use std::ffi::CString;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::os::unix::fs::FileExt;
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use serde_json::Value;
use crate::fetch_core::{run_fetch, FetchItem, FetchOptions, FetchSink, SinkError};
use super::engine::{
    GogEvents, GogRequest, GogRunResult, http_status_in, is_link_expiry_status, per_host_cap_for,
};
use super::plan::host_key;
use super::{md5_hex, md5_hex_file};

static DELTA_LOCK: Mutex<()> = Mutex::new(());
unsafe extern "C" {
    fn dd_gog_delta(source: *const libc::c_char, patch: *const libc::c_char, target: *const libc::c_char,
        cancel: extern "C" fn(*mut libc::c_void) -> libc::c_int, opaque: *mut libc::c_void) -> libc::c_int;
}
extern "C" fn cancelled(opaque: *mut libc::c_void) -> libc::c_int {
    unsafe { (*(opaque as *const AtomicBool)).load(Ordering::Relaxed) as libc::c_int }
}

fn http_client(read_timeout: std::time::Duration) -> Result<reqwest::Client, String> {
    reqwest::Client::builder()
        .connect_timeout(std::time::Duration::from_secs(20))
        .read_timeout(read_timeout)
        .build().map_err(|e| e.to_string())
}

pub fn inside(root: &Path, relative: &str) -> Result<PathBuf, String> {
    if relative.is_empty() || relative.contains(['\\', ':', '\0']) || relative.split('/').any(|p| p.is_empty() || p == "." || p == "..") { return Err("invalid GOG path".into()); }
    let mut out = root.to_path_buf();
    for component in Path::new(relative).components() {
        let Component::Normal(part) = component else { return Err("GOG path leaves installation".into()) };
        out.push(part);
        if fs::symlink_metadata(&out).map(|m| m.file_type().is_symlink()).unwrap_or(false) {
            return Err("GOG path is a symbolic link".into());
        }
    }
    Ok(out)
}

fn text<'a>(v: &'a Value, key: &str) -> &'a str { v.get(key).and_then(Value::as_str).unwrap_or("") }
fn num(v: &Value, key: &str) -> u64 { v.get(key).and_then(Value::as_u64).unwrap_or(0) }
fn array<'a>(v: &'a Value, key: &str) -> &'a [Value] { v.get(key).and_then(Value::as_array).map(Vec::as_slice).unwrap_or(&[]) }
fn valid_md5(s: &str) -> bool { s.len() == 32 && s.bytes().all(|c| c.is_ascii_hexdigit()) }

fn matches(path: &Path, file: &Value) -> bool {
    if !fs::metadata(path).map(|m| m.is_file() && m.len() == num(file, "size")).unwrap_or(false) { return false; }
    let md5 = text(file, "md5");
    if valid_md5(md5) { return md5_hex_file(path).map(|h| h.eq_ignore_ascii_case(md5)).unwrap_or(false); }
    let sha = text(file, "sha256");
    if sha.len() == 64 {
        use sha2::{Digest, Sha256};
        let Ok(mut input) = File::open(path) else { return false; };
        let mut digest = Sha256::new(); let mut buffer = [0u8; 64 * 1024];
        loop { let Ok(n) = input.read(&mut buffer) else { return false; }; if n == 0 { break; } digest.update(&buffer[..n]); }
        return super::to_hex(&digest.finalize()).eq_ignore_ascii_case(sha);
    }
    let chunks = array(file, "chunks");
    if chunks.is_empty() { return num(file, "size") == 0; }
    let Ok(mut input) = File::open(path) else { return false; };
    chunks.iter().all(|chunk| {
        let size = num(chunk, "size");
        valid_md5(text(chunk, "md5")) && hash_range(&mut input, size).as_deref() == Some(text(chunk, "md5"))
    })
}

fn matches_file_hash(path: &Path, size: u64, md5: &str, sha256: &str) -> bool {
    if !fs::metadata(path).map(|m| m.is_file() && m.len() == size).unwrap_or(false) { return false; }
    if valid_md5(md5) { return md5_hex_file(path).map(|h| h.eq_ignore_ascii_case(md5)).unwrap_or(false); }
    if sha256.len() == 64 {
        use sha2::{Digest, Sha256};
        let Ok(mut input) = File::open(path) else { return false; };
        let mut digest = Sha256::new(); let mut buffer = [0u8; 64 * 1024];
        loop { let Ok(n) = input.read(&mut buffer) else { return false; }; if n == 0 { break; } digest.update(&buffer[..n]); }
        return super::to_hex(&digest.finalize()).eq_ignore_ascii_case(sha256);
    }
    true
}

fn hash_range(input: &mut File, size: u64) -> Option<String> {
    let mut digest = crate::md5_small::Md5::new();
    let mut remaining = size;
    let mut buffer = [0u8; 64 * 1024];
    while remaining > 0 {
        let want = remaining.min(buffer.len() as u64) as usize;
        input.read_exact(&mut buffer[..want]).ok()?;
        digest.update(&buffer[..want]); remaining -= want as u64;
    }
    Some(super::to_hex(&digest.finalize()))
}

#[derive(Clone)]
struct Reuse { path: PathBuf, offset: u64, size: u64 }
type ReuseMap = HashMap<(String, u64), Vec<Reuse>>;

fn reuse_map(root: &Path, files: &[Value]) -> Result<ReuseMap, String> {
    let mut result: ReuseMap = HashMap::new();
    for file in files {
        if text(file, "path").to_lowercase().starts_with(".droiddeck-") { return Err("GOG content overlaps launcher metadata".into()); }
        let path = inside(root, text(file, "path"))?;
        let mut offset: u64 = 0;
        for chunk in array(file, "chunks") {
            let size = num(chunk, "size");
            if valid_md5(text(chunk, "md5")) {
                result.entry((text(chunk, "md5").to_ascii_lowercase(), size)).or_default()
                    .push(Reuse { path: path.clone(), offset, size });
            }
            offset = offset.checked_add(size).ok_or("GOG file size overflow")?;
        }
    }
    Ok(result)
}

fn reusable(chunk: &Value, map: &ReuseMap) -> Option<Reuse> {
    let key = (text(chunk, "md5").to_ascii_lowercase(), num(chunk, "size"));
    map.get(&key)?.iter().find(|old| {
        let Ok(mut file) = File::open(&old.path) else { return false; };
        file.seek(SeekFrom::Start(old.offset)).is_ok() && hash_range(&mut file, old.size).map(|h| h.eq_ignore_ascii_case(&key.0)).unwrap_or(false)
    }).cloned()
}

struct Transfer<'a> {
    runtime: tokio::runtime::Runtime,
    client: reqwest::Client,
    cancel: &'a AtomicBool,
    events: &'a dyn GogEvents,
    wire: u64,
    total: u64,
}

impl Transfer<'_> {
    fn fetch(&mut self, urls: &[String], range: Option<(u64, u64)>, dest: &Path, limit: u64) -> Result<(), String> {
        let mut failure = "GOG download has no URLs".to_string();
        for _ in 0..3 {
            for url in urls {
                if self.cancel.load(Ordering::Relaxed) { return Err("cancelled".into()); }
                let result = self.runtime.block_on(async {
                    let mut request = self.client.get(url).header("User-Agent", "GOG Galaxy");
                    if let Some((start, end)) = range { request = request.header("Range", format!("bytes={start}-{end}")); }
                    let mut response = request.send().await.map_err(|_| "GOG connection failed".to_string())?;
                    let status = response.status().as_u16();
                    if status != if range.is_some() { 206 } else { 200 } { return Err(format!("HTTP {status}")); }
                    let mut output = File::create(dest).map_err(|e| e.to_string())?;
                    let mut size = 0u64;
                    while let Some(bytes) = response.chunk().await.map_err(|_| "GOG connection interrupted".to_string())? {
                        if self.cancel.load(Ordering::Relaxed) { return Err("cancelled".into()); }
                        size += bytes.len() as u64;
                        if limit > 0 && size > limit { return Err("GOG response exceeds expected size".into()); }
                        self.wire += bytes.len() as u64;
                        self.events.on_bytes(self.wire, self.total.max(self.wire));
                        output.write_all(&bytes).map_err(|e| e.to_string())?;
                    }
                    if limit > 0 && size != limit { return Err("GOG download is incomplete".into()); }
                    Ok(())
                });
                match result { Ok(()) => return Ok(()), Err(e) => failure = e }
                if http_status_in(&failure).map(is_link_expiry_status).unwrap_or(false) { return Err(failure); }
            }
        }
        Err(failure)
    }
}

fn urls(links: &Value, product: &str, suffix: &str) -> Vec<String> {
    links.get(product).and_then(Value::as_array).map(|bases| bases.iter().filter_map(Value::as_str).map(|base| {
        if base.contains("{GALAXY_PATH}") { base.replace("{GALAXY_PATH}", suffix) }
        else if let Some((path, query)) = base.split_once('?') { format!("{}{suffix}?{query}", path.trim_end_matches('/').to_string() + "/") }
        else { format!("{}{suffix}", base.trim_end_matches('/').to_string() + "/") }
    }).collect()).unwrap_or_default()
}

fn chunk_path(chunk: &Value) -> Result<String, String> {
    let hash = text(chunk, "compressedMd5");
    if !valid_md5(hash) { return Err("GOG chunk has no valid compressed hash".into()); }
    Ok(super::plan::build_cdn_path(hash))
}

fn download_chunk(transfer: &mut Transfer, links: &Value, product: &str, chunk: &Value, scratch: &Path, output: &mut File) -> Result<(), String> {
    transfer.fetch(&urls(links, product, &chunk_path(chunk)?), None, scratch, num(chunk, "compressedSize"))?;
    if !md5_hex_file(scratch).map(|h| h.eq_ignore_ascii_case(text(chunk, "compressedMd5"))).unwrap_or(false) { return Err("GOG compressed chunk checksum mismatch".into()); }
    let mut raw = File::open(scratch).map_err(|e| e.to_string())?;
    let mut head = [0u8; 1]; raw.read_exact(&mut head).map_err(|e| e.to_string())?;
    raw.seek(SeekFrom::Start(0)).map_err(|e| e.to_string())?;
    let stored = num(chunk, "size") == num(chunk, "compressedSize") && text(chunk, "md5").eq_ignore_ascii_case(text(chunk, "compressedMd5"));
    let input: Box<dyn Read> = if !stored && head[0] == 0x78 { Box::new(flate2::read::ZlibDecoder::new(raw)) } else { Box::new(raw) };
    let mut input = input.take(num(chunk, "size") + 1);
    let mut digest = crate::md5_small::Md5::new();
    let mut size = 0u64;
    let mut buffer = [0u8; 64 * 1024];
    loop {
        let n = input.read(&mut buffer).map_err(|_| "GOG chunk decompression failed")?;
        if n == 0 { break; }
        if transfer.cancel.load(Ordering::Relaxed) { return Err("cancelled".into()); }
        digest.update(&buffer[..n]); size += n as u64;
        output.write_all(&buffer[..n]).map_err(|e| e.to_string())?;
    }
    if size != num(chunk, "size") || !super::to_hex(&digest.finalize()).eq_ignore_ascii_case(text(chunk, "md5")) { return Err("GOG chunk checksum mismatch".into()); }
    Ok(())
}

fn apply_delta(root: &Path, file: &Value, patch: &Value, plan: &Value, stage: &Path, transfer: &mut Transfer) -> Result<(), String> {
    let _guard = DELTA_LOCK.lock().map_err(|_| "GOG delta lock poisoned")?;
    let source = inside(root, &text(patch, "path_source").replace('\\', "/"))?;
    if !md5_hex_file(&source).map(|h| h.eq_ignore_ascii_case(text(patch, "md5_source"))).unwrap_or(false) { return Err("GOG delta source changed".into()); }
    let payload = stage.with_extension("delta");
    let packed = stage.with_extension("packed");
    let mut output = File::create(&payload).map_err(|e| e.to_string())?;
    for chunk in array(patch, "chunks") { download_chunk(transfer, &plan["patchLinks"], text(patch, "product"), chunk, &packed, &mut output)?; }
    drop(output);
    if !md5_hex_file(&payload).map(|h| h.eq_ignore_ascii_case(text(patch, "md5"))).unwrap_or(false) { return Err("GOG delta checksum mismatch".into()); }
    let cpath = |p: &Path| CString::new(p.as_os_str().as_encoded_bytes()).map_err(|_| "invalid path");
    let (s, p, t) = (cpath(&source)?, cpath(&payload)?, cpath(stage)?);
    let code = unsafe { dd_gog_delta(s.as_ptr(), p.as_ptr(), t.as_ptr(), cancelled, transfer.cancel as *const AtomicBool as *mut libc::c_void) };
    let _ = fs::remove_file(payload); let _ = fs::remove_file(packed);
    if code != 0 || !matches(stage, file) || !md5_hex_file(stage).map(|h| h.eq_ignore_ascii_case(text(patch, "md5_target"))).unwrap_or(false) { return Err("GOG delta reconstruction failed".into()); }
    Ok(())
}

struct PendingFileState {
    remaining: usize,
    handle: Option<Arc<File>>,
}

struct PendingFile {
    rel_path: String,
    final_path: PathBuf,
    stage_path: PathBuf,
    size: u64,
    md5: String,
    sha256: String,
    has_chunks: bool,
    state: Mutex<PendingFileState>,
}

struct PendingChunk {
    file_idx: usize,
    offset: u64,
    size: u64,
    compressed_size: u64,
    md5: String,
    compressed_md5: String,
}

struct PendingRange {
    file_idx: usize,
    size: u64,
    remote: String,
}


fn format_fetch_error(err: &str, file_path: Option<&str>, remote: Option<&str>) -> String {
    let base = match http_status_in(err) {
        Some(code) => format!("HTTP {code}"),
        None => err.to_string(),
    };
    match (file_path, remote) {
        (Some(f), Some(r)) => format!("{base} file={f} remote={r}"),
        (Some(f), None) => format!("{base} file={f}"),
        _ => base,
    }
}

fn failing_item_id(err: &str) -> Option<usize> {
    let marker = "item ";
    let pos = err.find(marker)?;
    let digits: String = err[pos + marker.len()..].chars().take_while(|c| c.is_ascii_digit()).collect();
    digits.parse().ok()
}

fn align_urls_to_hosts(items: &mut [FetchItem]) -> Vec<String> {
    let mut hosts: Vec<String> = Vec::new();
    for item in items.iter() {
        for u in &item.urls {
            let key = host_key(u);
            if !hosts.iter().any(|h| h == &key) {
                hosts.push(key);
            }
        }
    }
    if hosts.len() > 1 {
        for item in items.iter_mut() {
            if item.urls.is_empty() { continue; }
            let fallback = item.urls[0].clone();
            let mut aligned = Vec::with_capacity(hosts.len());
            for h in &hosts {
                if let Some(u) = item.urls.iter().find(|u| host_key(u) == *h) {
                    aligned.push(u.clone());
                } else {
                    aligned.push(fallback.clone());
                }
            }
            item.urls = aligned;
        }
    }
    hosts
}

fn finalize_staged_file(
    file: &PendingFile,
    cancel: &AtomicBool,
    done: &AtomicU32,
    applied: &AtomicU64,
    wire: &AtomicU64,
    reused: &AtomicU64,
    files_total: u32,
    total_wire: u64,
    events: &dyn GogEvents,
) -> Result<(), String> {
    if cancel.load(Ordering::Relaxed) { return Err("cancelled".into()); }
    let unhashed_range = !file.has_chunks && !valid_md5(&file.md5) && file.sha256.is_empty();
    let ok = if unhashed_range {
        fs::metadata(&file.stage_path).map(|m| m.len() == file.size).unwrap_or(false)
    } else {
        matches_file_hash(&file.stage_path, file.size, &file.md5, &file.sha256)
    };
    if !ok {
        return Err(format!("GOG target verification failed: {}", file.rel_path));
    }
    if cancel.load(Ordering::Relaxed) { return Err("cancelled".into()); }
    let parent = file.final_path.parent().ok_or("GOG file has no parent")?;
    fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    File::open(&file.stage_path).and_then(|f| f.sync_all()).map_err(|e| e.to_string())?;
    fs::rename(&file.stage_path, &file.final_path).map_err(|e| e.to_string())?;
    let a = applied.fetch_add(file.size, Ordering::Relaxed) + file.size;
    let d = done.fetch_add(1, Ordering::Relaxed) + 1;
    let w = wire.load(Ordering::Relaxed);
    let r = reused.load(Ordering::Relaxed);
    events.on_file_done(&file.rel_path, file.size, false, d, files_total, w, total_wire.max(w));
    events.on_maintenance(w, r, a);
    Ok(())
}

struct ChunkSink<'a> {
    files: &'a [PendingFile],
    chunks: Vec<PendingChunk>,
    cancel: &'a AtomicBool,
    done: &'a AtomicU32,
    applied: &'a AtomicU64,
    wire: &'a AtomicU64,
    reused: &'a AtomicU64,
    files_total: u32,
    total_wire: u64,
    events: &'a dyn GogEvents,
}

impl FetchSink for ChunkSink<'_> {
    fn process(&self, item: &FetchItem, body: Vec<u8>) -> Result<u64, SinkError> {
        let meta = self.chunks.get(item.id as usize).ok_or_else(|| SinkError::Fatal("invalid chunk id".into()))?;
        let raw_len = body.len() as u64;
        if meta.compressed_size > 0 && raw_len != meta.compressed_size {
            return Err(SinkError::Retry("GOG download is incomplete".into()));
        }
        if !md5_hex(&body).eq_ignore_ascii_case(&meta.compressed_md5) {
            return Err(SinkError::Retry("GOG compressed chunk checksum mismatch".into()));
        }
        let stored = meta.size == meta.compressed_size && meta.md5.eq_ignore_ascii_case(&meta.compressed_md5);
        let decompressed = if !stored && body.first().copied() == Some(0x78) {
            let mut decoder = flate2::read::ZlibDecoder::new(&body[..]);
            let mut out = Vec::with_capacity(meta.size.min(16 * 1024 * 1024) as usize);
            let mut limited = (&mut decoder).take(meta.size + 1);
            limited.read_to_end(&mut out).map_err(|_| SinkError::Retry("GOG chunk decompression failed".into()))?;
            out
        } else {
            body
        };
        if decompressed.len() as u64 != meta.size || !md5_hex(&decompressed).eq_ignore_ascii_case(&meta.md5) {
            return Err(SinkError::Retry("GOG chunk checksum mismatch".into()));
        }
        let file = &self.files[meta.file_idx];
        let handle = {
            let mut state = file.state.lock().map_err(|_| SinkError::Fatal("file state poisoned".into()))?;
            if let Some(h) = &state.handle {
                Arc::clone(h)
            } else {
                let f = OpenOptions::new().create(true).truncate(false).write(true).open(&file.stage_path)
                    .map_err(|e| SinkError::Fatal(e.to_string()))?;
                let arc = Arc::new(f);
                state.handle = Some(Arc::clone(&arc));
                arc
            }
        };
        handle.write_all_at(&decompressed, meta.offset).map_err(|e| SinkError::Fatal(e.to_string()))?;
        drop(handle);

        let w = self.wire.fetch_add(raw_len, Ordering::Relaxed) + raw_len;
        self.events.on_bytes(w, self.total_wire.max(w));

        let finished = {
            let mut state = file.state.lock().map_err(|_| SinkError::Fatal("file state poisoned".into()))?;
            state.remaining = state.remaining.saturating_sub(1);
            if state.remaining == 0 {
                if let Some(h) = state.handle.take() {
                    h.set_len(file.size).map_err(|e| SinkError::Fatal(e.to_string()))?;
                }
                true
            } else {
                false
            }
        };
        if finished {
            finalize_staged_file(
                file, self.cancel, self.done, self.applied, self.wire, self.reused,
                self.files_total, self.total_wire, self.events,
            ).map_err(SinkError::Fatal)?;
        }
        Ok(raw_len)
    }
}

struct RangeSink<'a> {
    files: &'a [PendingFile],
    ranges: Vec<PendingRange>,
    cancel: &'a AtomicBool,
    done: &'a AtomicU32,
    applied: &'a AtomicU64,
    wire: &'a AtomicU64,
    reused: &'a AtomicU64,
    files_total: u32,
    total_wire: u64,
    events: &'a dyn GogEvents,
}

impl FetchSink for RangeSink<'_> {
    fn process(&self, _item: &FetchItem, _body: Vec<u8>) -> Result<u64, SinkError> {
        Err(SinkError::Fatal("range sink requires streaming".into()))
    }

    fn on_chunk(&self, item: &FetchItem, offset: u64, data: &[u8]) -> Result<(), SinkError> {
        let meta = self.ranges.get(item.id as usize).ok_or_else(|| SinkError::Fatal("invalid range id".into()))?;
        if meta.size > 0 && offset.saturating_add(data.len() as u64) > meta.size {
            return Err(SinkError::Retry("GOG response exceeds expected size".into()));
        }
        let file = &self.files[meta.file_idx];
        let handle = {
            let mut state = file.state.lock().map_err(|_| SinkError::Fatal("file state poisoned".into()))?;
            if offset == 0 || state.handle.is_none() {
                let f = File::create(&file.stage_path).map_err(|e| SinkError::Fatal(e.to_string()))?;
                let arc = Arc::new(f);
                state.handle = Some(Arc::clone(&arc));
                arc
            } else {
                Arc::clone(state.handle.as_ref().unwrap())
            }
        };
        handle.write_all_at(data, offset).map_err(|e| SinkError::Fatal(e.to_string()))?;
        let w = self.wire.fetch_add(data.len() as u64, Ordering::Relaxed) + data.len() as u64;
        self.events.on_bytes(w, self.total_wire.max(w));
        Ok(())
    }

    fn on_finish(&self, item: &FetchItem, total_len: u64) -> Result<u64, SinkError> {
        let meta = self.ranges.get(item.id as usize).ok_or_else(|| SinkError::Fatal("invalid range id".into()))?;
        if meta.size > 0 && total_len != meta.size {
            return Err(SinkError::Retry("GOG download is incomplete".into()));
        }
        let file = &self.files[meta.file_idx];
        {
            let mut state = file.state.lock().map_err(|_| SinkError::Fatal("file state poisoned".into()))?;
            if let Some(h) = state.handle.take() {
                h.set_len(file.size).map_err(|e| SinkError::Fatal(e.to_string()))?;
            }
        }
        finalize_staged_file(
            file, self.cancel, self.done, self.applied, self.wire, self.reused,
            self.files_total, self.total_wire, self.events,
        ).map_err(SinkError::Fatal)?;
        Ok(total_len)
    }
}

pub fn run(req: &GogRequest, cancel: &AtomicBool, events: &dyn GogEvents) -> GogRunResult {
    let mut result = GogRunResult::default();
    let work = || -> Result<(u64, u32), String> {
        let plan: Value = serde_json::from_str(req.depot_manifests.first().ok_or("missing GOG maintenance plan")?).map_err(|_| "invalid GOG maintenance plan")?;
        let root = fs::canonicalize(&req.install_dir).map_err(|e| e.to_string())?;
        let files = array(&plan, "files");
        let mut seen = HashSet::new();
        let mut components = HashMap::new();
        for file in files {
            let name = text(file, "path"); inside(&root, name)?;
            if name.to_lowercase().starts_with(".droiddeck-") || !seen.insert(name.to_lowercase()) { return Err("ambiguous GOG path".into()); }
            let mut parent = root.clone();
            let mut relative = PathBuf::new();
            for part in name.split('/') {
                relative.push(part);
                let key = relative.to_string_lossy().to_lowercase();
                if let Some(previous) = components.insert(key, relative.clone()) {
                    if previous != relative { return Err("ambiguous GOG directory".into()); }
                }
                if let Ok(entries) = fs::read_dir(&parent) {
                    for entry in entries.flatten() {
                        let actual = entry.file_name().to_string_lossy().into_owned();
                        if actual != part && actual.to_lowercase() == part.to_lowercase() { return Err("existing path differs only by case".into()); }
                    }
                }
                parent.push(part);
            }
        }
        let map = reuse_map(&root, array(&plan, "oldFiles"))?;
        let stages = inside(&root, ".droiddeck-gog/stage")?;
        fs::create_dir_all(&stages).map_err(|e| e.to_string())?;

        let files_total = files.len() as u32;
        let total_wire = num(&plan, "downloadBytes");
        let done = AtomicU32::new(0);
        let reused = AtomicU64::new(0);
        let applied = AtomicU64::new(0);
        let wire = AtomicU64::new(0);

        let mut delta_transfer: Option<Transfer> = None;
        let mut pending_files: Vec<PendingFile> = Vec::new();
        let mut chunk_fetch_items: Vec<FetchItem> = Vec::new();
        let mut chunk_metas: Vec<PendingChunk> = Vec::new();
        let mut range_fetch_items: Vec<FetchItem> = Vec::new();
        let mut range_metas: Vec<PendingRange> = Vec::new();

        for file in files {
            if cancel.load(Ordering::Relaxed) { return Err("cancelled".into()); }
            let rel_path = text(file, "path");
            let path = inside(&root, rel_path)?;
            if file.get("directory").and_then(Value::as_bool).unwrap_or(false) {
                fs::create_dir_all(&path).map_err(|e| e.to_string())?;
                done.fetch_add(1, Ordering::Relaxed);
                continue;
            }
            let file_size = num(file, "size");
            if matches(&path, file) {
                let d = done.fetch_add(1, Ordering::Relaxed) + 1;
                let w = wire.load(Ordering::Relaxed);
                events.on_file_done(rel_path, file_size, true, d, files_total, w, total_wire.max(w));
                continue;
            }
            let stage = stages.join(md5_hex(rel_path.as_bytes()));
            if matches(&stage, file) {
                let pending = PendingFile {
                    rel_path: rel_path.to_string(),
                    final_path: path,
                    stage_path: stage,
                    size: file_size,
                    md5: text(file, "md5").to_string(),
                    sha256: text(file, "sha256").to_string(),
                    has_chunks: !array(file, "chunks").is_empty(),
                    state: Mutex::new(PendingFileState { remaining: 0, handle: None }),
                };
                finalize_staged_file(&pending, cancel, &done, &applied, &wire, &reused, files_total, total_wire, events)?;
                continue;
            }

            let patches = array(&plan, "patches");
            let mut delta_ok = false;
            if !patches.is_empty() {
                let mut start = 0;
                let missing_bytes: u64 = array(file, "chunks").iter().map(|chunk| {
                    let valid = File::open(&stage).ok().map(|mut input| input.seek(SeekFrom::Start(start)).is_ok() &&
                        hash_range(&mut input, num(chunk, "size")).map(|h| h.eq_ignore_ascii_case(text(chunk, "md5"))).unwrap_or(false)).unwrap_or(false);
                    start += num(chunk, "size");
                    if valid || reusable(chunk, &map).is_some() { 0 } else { num(chunk, "compressedSize") }
                }).sum();
                if let Some(patch) = patches.iter().find(|p| text(p, "path_target").replace('\\', "/") == rel_path &&
                    array(p, "chunks").iter().map(|c| num(c, "compressedSize")).sum::<u64>() < missing_bytes)
                {
                    if delta_transfer.is_none() {
                        delta_transfer = Some(Transfer {
                            runtime: tokio::runtime::Builder::new_current_thread().enable_all().build().map_err(|e| e.to_string())?,
                            client: http_client(std::time::Duration::from_secs(60))?,
                            cancel, events, wire: wire.load(Ordering::Relaxed), total: total_wire,
                        });
                    }
                    let tr = delta_transfer.as_mut().unwrap();
                    let before = tr.wire;
                    match apply_delta(&root, file, patch, &plan, &stage, tr) {
                        Ok(()) => {
                            wire.fetch_add(tr.wire.saturating_sub(before), Ordering::Relaxed);
                            delta_ok = true;
                        }
                        Err(e) => {
                            wire.fetch_add(tr.wire.saturating_sub(before), Ordering::Relaxed);
                            if cancel.load(Ordering::Relaxed) || http_status_in(&e).map(is_link_expiry_status).unwrap_or(false) {
                                return Err(e);
                            }
                            events.on_log(&format!("gog: delta fallback file={rel_path} reason={e}"));
                        }
                    }
                }
            }
            if delta_ok {
                let pending = PendingFile {
                    rel_path: rel_path.to_string(),
                    final_path: path,
                    stage_path: stage,
                    size: file_size,
                    md5: text(file, "md5").to_string(),
                    sha256: text(file, "sha256").to_string(),
                    has_chunks: !array(file, "chunks").is_empty(),
                    state: Mutex::new(PendingFileState { remaining: 0, handle: None }),
                };
                finalize_staged_file(&pending, cancel, &done, &applied, &wire, &reused, files_total, total_wire, events)?;
                continue;
            }

            let chunks = array(file, "chunks");
            if chunks.is_empty() && file_size == 0 {
                File::create(&stage).map_err(|e| e.to_string())?;
                let pending = PendingFile {
                    rel_path: rel_path.to_string(),
                    final_path: path,
                    stage_path: stage,
                    size: 0,
                    md5: text(file, "md5").to_string(),
                    sha256: text(file, "sha256").to_string(),
                    has_chunks: false,
                    state: Mutex::new(PendingFileState { remaining: 0, handle: None }),
                };
                finalize_staged_file(&pending, cancel, &done, &applied, &wire, &reused, files_total, total_wire, events)?;
                continue;
            }

            if chunks.is_empty() && file_size > 0 {
                let offset = num(file, "offset");
                let remote = text(file, "remotePath");
                let endpoints = if remote.starts_with("https://") {
                    vec![remote.to_string()]
                } else {
                    urls(&plan["links"], text(file, "product"), remote.trim_start_matches('/'))
                };
                if endpoints.is_empty() { return Err("GOG download has no URLs".into()); }
                let file_idx = pending_files.len();
                pending_files.push(PendingFile {
                    rel_path: rel_path.to_string(),
                    final_path: path,
                    stage_path: stage,
                    size: file_size,
                    md5: text(file, "md5").to_string(),
                    sha256: text(file, "sha256").to_string(),
                    has_chunks: false,
                    state: Mutex::new(PendingFileState { remaining: 1, handle: None }),
                });
                let id = range_metas.len() as u64;
                range_fetch_items.push(FetchItem {
                    id,
                    urls: endpoints,
                    reserve: file_size,
                    range: Some((offset, offset + file_size - 1)),
                });
                range_metas.push(PendingRange { file_idx, size: file_size, remote: remote.to_string() });
                continue;
            }

            // Gen2 chunked file: check existing stage / reusable chunks, queue missing chunks
            let stage_exists = stage.exists();
            let mut stage_io: Option<File> = if stage_exists {
                OpenOptions::new().read(true).write(true).open(&stage).ok()
            } else {
                None
            };
            let mut missing_for_file: Vec<(u64, &Value)> = Vec::new();
            let mut offset = 0u64;
            for chunk in chunks {
                if cancel.load(Ordering::Relaxed) { return Err("cancelled".into()); }
                let csize = num(chunk, "size");
                let valid_stage = if let Some(ref mut f) = stage_io {
                    f.seek(SeekFrom::Start(offset)).is_ok()
                        && hash_range(f, csize).map(|h| h.eq_ignore_ascii_case(text(chunk, "md5"))).unwrap_or(false)
                } else {
                    false
                };
                if valid_stage {
                    reused.fetch_add(csize, Ordering::Relaxed);
                } else if let Some(old) = reusable(chunk, &map) {
                    if stage_io.is_none() {
                        stage_io = Some(OpenOptions::new().create(true).truncate(false).read(true).write(true).open(&stage).map_err(|e| e.to_string())?);
                    }
                    let out = stage_io.as_mut().unwrap();
                    out.seek(SeekFrom::Start(offset)).map_err(|e| e.to_string())?;
                    let mut source = File::open(old.path).map_err(|e| e.to_string())?;
                    source.seek(SeekFrom::Start(old.offset)).map_err(|e| e.to_string())?;
                    let copied = std::io::copy(&mut source.take(old.size), out).map_err(|e| e.to_string())?;
                    if copied != old.size { return Err("GOG reused chunk is incomplete".into()); }
                    reused.fetch_add(old.size, Ordering::Relaxed);
                } else {
                    missing_for_file.push((offset, chunk));
                }
                offset += csize;
            }
            if missing_for_file.is_empty() {
                if let Some(f) = stage_io.take() {
                    f.set_len(file_size).map_err(|e| e.to_string())?;
                }
                let pending = PendingFile {
                    rel_path: rel_path.to_string(),
                    final_path: path,
                    stage_path: stage,
                    size: file_size,
                    md5: text(file, "md5").to_string(),
                    sha256: text(file, "sha256").to_string(),
                    has_chunks: true,
                    state: Mutex::new(PendingFileState { remaining: 0, handle: None }),
                };
                finalize_staged_file(&pending, cancel, &done, &applied, &wire, &reused, files_total, total_wire, events)?;
                continue;
            }
            // Close stage_io so we don't hold thousands of FDs open across pending files
            drop(stage_io);

            let file_idx = pending_files.len();
            let product = text(file, "product");
            let mut file_items = Vec::with_capacity(missing_for_file.len());
            for (chunk_offset, chunk) in missing_for_file {
                let cpath = chunk_path(chunk)?;
                let endpoints = urls(&plan["links"], product, &cpath);
                if endpoints.is_empty() { return Err("GOG download has no URLs".into()); }
                file_items.push((chunk_offset, chunk, endpoints));
            }
            let remaining = file_items.len();
            pending_files.push(PendingFile {
                rel_path: rel_path.to_string(),
                final_path: path,
                stage_path: stage,
                size: file_size,
                md5: text(file, "md5").to_string(),
                sha256: text(file, "sha256").to_string(),
                has_chunks: true,
                state: Mutex::new(PendingFileState { remaining, handle: None }),
            });
            for (chunk_offset, chunk, endpoints) in file_items {
                let id = chunk_metas.len() as u64;
                let csize = num(chunk, "size");
                let compressed_size = num(chunk, "compressedSize");
                chunk_fetch_items.push(FetchItem {
                    id,
                    urls: endpoints,
                    reserve: compressed_size,
                    range: None,
                });
                chunk_metas.push(PendingChunk {
                    file_idx,
                    offset: chunk_offset,
                    size: csize,
                    compressed_size,
                    md5: text(chunk, "md5").to_string(),
                    compressed_md5: text(chunk, "compressedMd5").to_string(),
                });
            }
        }

        let max_workers = req.max_workers.max(1);
        let process_workers = req.process_workers.max(1);
        let log_cb = |line: &str| events.on_log(line);
        let prog_cb = |_bytes: u64, _items_ok: u64| {};

        if !chunk_fetch_items.is_empty() {
            let hosts = align_urls_to_hosts(&mut chunk_fetch_items);
            let per_host_cap = per_host_cap_for(max_workers, hosts.len());
            let opts = FetchOptions {
                max_workers,
                per_host_cap,
                timeout: std::time::Duration::from_secs(60),
                headers: vec![("User-Agent".to_string(), "GOG Galaxy".to_string())],
                ca_bundle_path: req.ca_bundle_path.clone(),
                process_workers,
                label: if req.label.is_empty() { "gog-maintenance".to_string() } else { req.label.clone() },
                stream: false,
                body_limit: Some(|item| (item.reserve > 0).then_some(item.reserve)),
            };
            let sink = ChunkSink {
                files: &pending_files,
                chunks: chunk_metas,
                cancel,
                done: &done,
                applied: &applied,
                wire: &wire,
                reused: &reused,
                files_total,
                total_wire,
                events,
            };
            let outcome = run_fetch(chunk_fetch_items, &hosts, &opts, &sink, cancel, &prog_cb, &log_cb);
            if outcome.cancelled || cancel.load(Ordering::Relaxed) {
                return Err("cancelled".into());
            }
            if let Some(err) = outcome.error {
                let path = failing_item_id(&err)
                    .and_then(|id| sink.chunks.get(id))
                    .or_else(|| sink.chunks.first())
                    .map(|c| pending_files[c.file_idx].rel_path.as_str());
                return Err(format_fetch_error(&err, path, None));
            }
        }

        if !range_fetch_items.is_empty() {
            let hosts = align_urls_to_hosts(&mut range_fetch_items);
            let per_host_cap = per_host_cap_for(max_workers, hosts.len());
            let opts = FetchOptions {
                max_workers,
                per_host_cap,
                timeout: std::time::Duration::from_secs(60),
                headers: vec![("User-Agent".to_string(), "GOG Galaxy".to_string())],
                ca_bundle_path: req.ca_bundle_path.clone(),
                process_workers,
                label: if req.label.is_empty() { "gog-maintenance-gen1".to_string() } else { req.label.clone() },
                stream: true,
                body_limit: None,
            };
            let sink = RangeSink {
                files: &pending_files,
                ranges: range_metas,
                cancel,
                done: &done,
                applied: &applied,
                wire: &wire,
                reused: &reused,
                files_total,
                total_wire,
                events,
            };
            let outcome = run_fetch(range_fetch_items, &hosts, &opts, &sink, cancel, &prog_cb, &log_cb);
            if outcome.cancelled || cancel.load(Ordering::Relaxed) {
                return Err("cancelled".into());
            }
            if let Some(err) = outcome.error {
                let meta = failing_item_id(&err)
                    .and_then(|id| sink.ranges.get(id))
                    .or_else(|| sink.ranges.first());
                let path = meta.map(|m| pending_files[m.file_idx].rel_path.as_str());
                let remote = meta.map(|m| m.remote.as_str());
                return Err(format_fetch_error(&err, path, remote));
            }
        }

        for old in array(&plan, "oldFiles") {
            if cancel.load(Ordering::Relaxed) { return Err("cancelled".into()); }
            if !seen.contains(&text(old, "path").to_lowercase()) {
                let path = inside(&root, text(old, "path"))?;
                if matches(&path, old) { fs::remove_file(path).map_err(|e| e.to_string())?; }
            }
        }
        let final_wire = wire.load(Ordering::Relaxed);
        let final_reused = reused.load(Ordering::Relaxed);
        let final_applied = applied.load(Ordering::Relaxed);
        let final_done = done.load(Ordering::Relaxed);
        events.on_log(&format!("gog: maintenance complete wire={final_wire} reused={final_reused} applied={final_applied}"));
        Ok((final_wire, final_done))
    };
    match work() {
        Ok((bytes, files)) => { result.success = true; result.bytes_written = bytes; result.files_done = files; }
        Err(error) => { result.cancelled = cancel.load(Ordering::Relaxed); result.link_expiry = http_status_in(&error).map(is_link_expiry_status).unwrap_or(false); result.error = error; }
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::{write::ZlibEncoder, Compression};
    use serde_json::json;
    use std::net::TcpListener;
    use std::sync::{Arc, atomic::AtomicU64};

    struct Events;
    impl GogEvents for Events {
        fn on_file_done(&self, _: &str, _: u64, _: bool, _: u32, _: u32, _: u64, _: u64) {}
        fn on_log(&self, _: &str) {}
    }
    struct Temp(PathBuf);
    impl Temp {
        fn new() -> Self {
            let path = std::env::temp_dir().join(format!("gog-maintenance-{}-{}", std::process::id(), std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()));
            fs::create_dir_all(&path).unwrap(); Self(path)
        }
    }
    impl Drop for Temp { fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); } }

    struct Server { base: String, bytes: Arc<AtomicU64>, stop: Arc<AtomicBool>, thread: Option<std::thread::JoinHandle<()>> }
    impl Server {
        fn new(payloads: HashMap<String, Vec<u8>>, range: bool) -> Self {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let base = format!("http://{}", listener.local_addr().unwrap());
            listener.set_nonblocking(true).unwrap();
            let stop = Arc::new(AtomicBool::new(false)); let bytes = Arc::new(AtomicU64::new(0));
            let (stopped, count) = (stop.clone(), bytes.clone());
            let thread = std::thread::spawn(move || {
                while !stopped.load(Ordering::Relaxed) {
                    if let Ok((mut stream, _)) = listener.accept() {
                        stream.set_read_timeout(Some(std::time::Duration::from_secs(2))).unwrap();
                        let mut request = Vec::new(); let mut one = [0u8];
                        while stream.read(&mut one).unwrap_or(0) > 0 { request.push(one[0]); if request.ends_with(b"\r\n\r\n") { break; } }
                        let request = String::from_utf8_lossy(&request);
                        let path = request.split_whitespace().nth(1).unwrap_or("");
                        if let Some(body) = payloads.get(path) {
                            let status = if range { "206 Partial Content" } else { "200 OK" };
                            let _ = write!(stream, "HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", body.len());
                            if stream.write_all(body).is_ok() { count.fetch_add(body.len() as u64, Ordering::Relaxed); }
                        } else { let _ = stream.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"); }
                    } else { std::thread::sleep(std::time::Duration::from_millis(2)); }
                }
            });
            Self { base, bytes, stop, thread: Some(thread) }
        }
    }
    impl Drop for Server { fn drop(&mut self) { self.stop.store(true, Ordering::Relaxed); if let Some(thread) = self.thread.take() { thread.join().unwrap(); } } }

    #[test]
    fn continuing_download_may_exceed_the_read_timeout_in_total() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let server = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            stream.set_read_timeout(Some(std::time::Duration::from_secs(3))).unwrap();
            let mut request = Vec::new(); let mut byte = [0u8];
            while stream.read(&mut byte).unwrap() > 0 { request.push(byte[0]); if request.ends_with(b"\r\n\r\n") { break; } }
            stream.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\n").unwrap();
            for byte in b"abcd" {
                stream.write_all(&[*byte]).unwrap(); stream.flush().unwrap();
                std::thread::sleep(std::time::Duration::from_millis(400));
            }
        });
        let runtime = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
        let client = http_client(std::time::Duration::from_secs(1)).unwrap();
        let body = runtime.block_on(async { client.get(url).send().await.unwrap().bytes().await.unwrap() });
        assert_eq!(&body[..], b"abcd");
        server.join().unwrap();
    }

    fn chunk(data: &[u8]) -> (Value, String, Vec<u8>) {
        let mut encoder = ZlibEncoder::new(Vec::new(), Compression::default()); encoder.write_all(data).unwrap();
        let packed = encoder.finish().unwrap(); let hash = md5_hex(&packed);
        (json!({"md5": md5_hex(data), "size": data.len(), "compressedMd5": hash, "compressedSize": packed.len()}),
            format!("/{}", super::super::plan::build_cdn_path(&hash)), packed)
    }
    fn execute(root: &Path, files: Value, old: Value, server: &Server) -> GogRunResult {
        let plan = json!({"files": files, "oldFiles": old, "patches": [], "links": {"1": [server.base]}, "downloadBytes": 4096});
        run(&GogRequest { install_dir: root.to_string_lossy().into_owned(), depot_manifests: vec![plan.to_string()], ..Default::default() }, &AtomicBool::new(false), &Events)
    }

    #[test]
    fn reuses_moved_and_repeated_chunks_and_downloads_only_missing_bytes() {
        let temp = Temp::new();
        let (a, _, _) = chunk(b"aaaa"); let (b, path, packed) = chunk(b"bbbb");
        fs::write(temp.0.join("archive"), b"aaaaaaaa").unwrap();
        let server = Server::new(HashMap::from([(path, packed.clone())]), false);
        let old = json!([{"path":"archive", "size":8, "md5":md5_hex(b"aaaaaaaa"), "chunks":[a,a]}]);
        let files = json!([{"path":"archive", "size":12, "md5":md5_hex(b"bbbbaaaaaaaa"), "chunks":[b,a,a], "product":"1"}]);
        let result = execute(&temp.0, files, old, &server);
        assert!(result.success, "{}", result.error);
        assert_eq!(fs::read(temp.0.join("archive")).unwrap(), b"bbbbaaaaaaaa");
        assert_eq!(server.bytes.load(Ordering::Relaxed), packed.len() as u64);
        assert_eq!(result.bytes_written, packed.len() as u64);
    }

    #[test]
    fn revalidates_partial_staging_and_preserves_original_until_verified() {
        let temp = Temp::new(); let (a, _, _) = chunk(b"aaaa"); let (b, path, packed) = chunk(b"bbbb");
        let stages = temp.0.join(".droiddeck-gog/stage"); fs::create_dir_all(&stages).unwrap();
        fs::write(temp.0.join("archive"), b"original").unwrap();
        fs::write(stages.join(md5_hex(b"archive")), b"aaaabadd").unwrap();
        let server = Server::new(HashMap::from([(path, packed.clone())]), false);
        let files = json!([{"path":"archive", "size":8, "md5":md5_hex(b"aaaabbbb"), "chunks":[a,b], "product":"1"}]);
        let result = execute(&temp.0, files, json!([]), &server);
        assert!(result.success, "{}", result.error);
        assert_eq!(server.bytes.load(Ordering::Relaxed), packed.len() as u64);
        assert_eq!(fs::read(temp.0.join("archive")).unwrap(), b"aaaabbbb");
    }

    #[test]
    fn unchanged_files_need_no_network_and_obsolete_modified_files_survive() {
        let temp = Temp::new(); let (a, _, _) = chunk(b"aaaa");
        fs::write(temp.0.join("current"), b"aaaa").unwrap();
        fs::write(temp.0.join("obsolete"), b"old").unwrap(); fs::write(temp.0.join("modded"), b"mod").unwrap();
        let server = Server::new(HashMap::new(), false);
        let files = json!([{"path":"current", "size":4, "md5":md5_hex(b"aaaa"), "chunks":[a], "product":"1"}, {"path":"empty", "size":0, "chunks":[], "product":"1"}]);
        let old = json!([{"path":"obsolete", "size":3, "md5":md5_hex(b"old")}, {"path":"modded", "size":3, "md5":md5_hex(b"old")}]);
        let result = execute(&temp.0, files, old, &server);
        assert!(result.success, "{}", result.error);
        assert_eq!(server.bytes.load(Ordering::Relaxed), 0);
        assert!(!temp.0.join("obsolete").exists()); assert!(temp.0.join("modded").exists());
        assert_eq!(fs::metadata(temp.0.join("empty")).unwrap().len(), 0);
    }

    #[test]
    fn gen1_same_size_corruption_is_replaced_using_hash_and_range() {
        let temp = Temp::new(); fs::write(temp.0.join("game"), b"bad!").unwrap();
        let server = Server::new(HashMap::from([("/range".to_string(), b"good".to_vec())]), true);
        let files = json!([{"path":"game", "size":4, "md5":md5_hex(b"good"), "chunks":[], "product":"1", "remotePath":"range", "offset":10}]);
        let result = execute(&temp.0, files, json!([]), &server);
        assert!(result.success, "{}", result.error); assert_eq!(fs::read(temp.0.join("game")).unwrap(), b"good");
        assert_eq!(server.bytes.load(Ordering::Relaxed), 4);
    }

    #[test]
    fn failed_fetches_name_the_file_and_remote_path() {
        let temp = Temp::new(); let missing = Server::new(HashMap::new(), true);
        let ranged = json!([{"path":"support/1/setup.exe", "size":4, "chunks":[], "product":"1", "remotePath":"main.bin", "offset":0}]);
        let result = execute(&temp.0, ranged, json!([]), &missing);
        assert!(result.link_expiry, "{}", result.error);
        assert_eq!(result.error, "HTTP 404 file=support/1/setup.exe remote=main.bin");
        let (a, _, _) = chunk(b"data");
        let chunked = json!([{"path":"Data/pack.dat", "size":4, "md5":md5_hex(b"data"), "chunks":[a], "product":"1"}]);
        let result = execute(&temp.0, chunked, json!([]), &missing);
        assert!(result.link_expiry, "{}", result.error);
        assert_eq!(result.error, "HTTP 404 file=Data/pack.dat");
    }

    #[test]
    fn bad_chunks_never_replace_original_and_expired_links_are_reported() {
        let temp = Temp::new(); fs::write(temp.0.join("game"), b"old!").unwrap();
        let (a, path, mut packed) = chunk(b"new!"); packed[0] ^= 1;
        let server = Server::new(HashMap::from([(path, packed)]), false);
        let files = json!([{"path":"game", "size":4, "md5":md5_hex(b"new!"), "chunks":[a], "product":"1"}]);
        let result = execute(&temp.0, files.clone(), json!([]), &server);
        assert!(!result.success); assert_eq!(fs::read(temp.0.join("game")).unwrap(), b"old!");
        let missing = Server::new(HashMap::new(), false);
        let result = execute(&temp.0, files, json!([]), &missing);
        assert!(result.link_expiry, "{}", result.error);
    }

    #[test]
    fn rejects_traversal_symlinks_and_case_collisions_before_fetching() {
        let temp = Temp::new(); let outside = Temp::new();
        std::os::unix::fs::symlink(&outside.0, temp.0.join("linked")).unwrap();
        for path in ["../escape", "/absolute", "a/./b", "a//b", "linked/game"] { assert!(inside(&temp.0, path).is_err(), "{path}"); }
        let server = Server::new(HashMap::new(), false);
        let result = execute(&temp.0, json!([{"path":"Game"}, {"path":"game"}]), json!([]), &server);
        assert!(!result.success); assert_eq!(server.bytes.load(Ordering::Relaxed), 0);
    }

    #[test]
    fn valid_xdelta_downloads_only_delta_and_corrupt_source_falls_back() {
        let old = b"the old archive contents\n".repeat(4096);
        let mut new = b"the new archive contents\n".to_vec(); new.extend_from_slice(&old); new.extend_from_slice(b"END\n");
        let delta = include_bytes!("fixtures/update.vcdiff");
        let (patch_chunk, patch_url, packed_delta) = chunk(delta);
        let (target_chunk, target_url, packed_target) = chunk(&new);
        for mode in 0..3 {
            let corrupt = mode == 1;
            let temp = Temp::new();
            fs::write(temp.0.join("game"), if corrupt { vec![b'x'; old.len()] } else { old.clone() }).unwrap();
            let (delta_chunk, delta_url, delta_body) = if mode == 2 { chunk(b"unsupported VCDIFF") } else { (patch_chunk.clone(), patch_url.clone(), packed_delta.clone()) };
            let server = Server::new(HashMap::from([(delta_url, delta_body.clone()), (target_url.clone(), packed_target.clone())]), false);
            let plan = json!({"files":[{"path":"game", "product":"1", "size":new.len(), "md5":md5_hex(&new), "chunks":[target_chunk]}],
                "oldFiles":[{"path":"game", "size":old.len(), "md5":md5_hex(&old), "chunks":[]}],
                "patches":[{"path_source":"game", "path_target":"game", "product":"1", "md5_source":md5_hex(&old), "md5_target":md5_hex(&new), "md5":if mode == 2 { md5_hex(b"unsupported VCDIFF") } else { md5_hex(delta) }, "chunks":[delta_chunk]}],
                "links":{"1":[server.base]}, "patchLinks":{"1":[server.base]}, "downloadBytes":packed_target.len()});
            let result = run(&GogRequest {install_dir:temp.0.to_string_lossy().into_owned(), depot_manifests:vec![plan.to_string()], ..Default::default()}, &AtomicBool::new(false), &Events);
            assert!(result.success, "{}", result.error);
            assert_eq!(fs::read(temp.0.join("game")).unwrap(), new);
            assert_eq!(server.bytes.load(Ordering::Relaxed), match mode { 1 => packed_target.len(), 2 => delta_body.len() + packed_target.len(), _ => packed_delta.len() } as u64);
        }
    }

    #[test]
    fn stored_chunks_starting_with_x_are_not_mistaken_for_zlib() {
        let temp = Temp::new(); let raw = b"xyz stored data";
        let hash = md5_hex(raw);
        let path = format!("/{}", super::super::plan::build_cdn_path(&hash));
        let server = Server::new(HashMap::from([(path, raw.to_vec())]), false);
        let result = execute(&temp.0, json!([{"path":"game", "product":"1", "size":raw.len(), "md5":hash,
            "chunks":[{"md5":hash,"compressedMd5":hash,"size":raw.len(),"compressedSize":raw.len()}]}]), json!([]), &server);
        assert!(result.success, "{}", result.error);
        assert_eq!(fs::read(temp.0.join("game")).unwrap(), raw);
    }
}
