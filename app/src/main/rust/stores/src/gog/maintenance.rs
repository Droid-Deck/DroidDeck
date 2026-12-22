use std::collections::{HashMap, HashSet};
use std::ffi::CString;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::os::unix::fs::FileExt;
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;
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
fn valid_sha256(s: &str) -> bool { s.len() == 64 && s.bytes().all(|c| c.is_ascii_hexdigit()) }

fn matches(path: &Path, file: &Value) -> bool {
    if !fs::metadata(path).map(|m| m.is_file() && m.len() == num(file, "size")).unwrap_or(false) { return false; }
    let md5 = text(file, "md5");
    if !md5.is_empty() {
        return valid_md5(md5) && md5_hex_file(path).map(|h| h.eq_ignore_ascii_case(md5)).unwrap_or(false);
    }
    let sha = text(file, "sha256");
    if !sha.is_empty() {
        if !valid_sha256(sha) { return false; }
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
        valid_md5(text(chunk, "md5"))
            && hash_range(&mut input, size)
                .map(|h| h.eq_ignore_ascii_case(text(chunk, "md5")))
                .unwrap_or(false)
    })
}

fn matches_file_hash(path: &Path, size: u64, md5: &str, sha256: &str, chunks: &[(u64, String)]) -> bool {
    if !fs::metadata(path).map(|m| m.is_file() && m.len() == size).unwrap_or(false) { return false; }
    if !md5.is_empty() {
        return valid_md5(md5) && md5_hex_file(path).map(|h| h.eq_ignore_ascii_case(md5)).unwrap_or(false);
    }
    if !sha256.is_empty() {
        if !valid_sha256(sha256) { return false; }
        use sha2::{Digest, Sha256};
        let Ok(mut input) = File::open(path) else { return false; };
        let mut digest = Sha256::new(); let mut buffer = [0u8; 64 * 1024];
        loop { let Ok(n) = input.read(&mut buffer) else { return false; }; if n == 0 { break; } digest.update(&buffer[..n]); }
        return super::to_hex(&digest.finalize()).eq_ignore_ascii_case(sha256);
    }
    if !chunks.is_empty() {
        let Ok(mut input) = File::open(path) else { return false; };
        return chunks.iter().all(|(csize, cmd5)| {
            valid_md5(cmd5) && hash_range(&mut input, *csize).map(|h| h.eq_ignore_ascii_case(cmd5)).unwrap_or(false)
        });
    }
    true
}

fn file_chunks(file: &Value) -> Vec<(u64, String)> {
    array(file, "chunks")
        .iter()
        .map(|c| (num(c, "size"), text(c, "md5").to_string()))
        .collect()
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

struct ProgressState {
    done: u32,
    wire: u64,
    reused: u64,
    applied: u64,
}

struct Progress<'a> {
    state: Mutex<ProgressState>,
    files_total: u32,
    total_wire: u64,
    events: &'a dyn GogEvents,
}

impl<'a> Progress<'a> {
    fn new(files_total: u32, total_wire: u64, events: &'a dyn GogEvents) -> Self {
        Self {
            state: Mutex::new(ProgressState { done: 0, wire: 0, reused: 0, applied: 0 }),
            files_total,
            total_wire,
            events,
        }
    }

    fn add_wire(&self, delta: u64) {
        let mut s = self.state.lock().expect("progress poisoned");
        s.wire = s.wire.saturating_add(delta);
        self.events.on_bytes(s.wire, self.total_wire.max(s.wire));
    }

    fn add_reused(&self, delta: u64) {
        let mut s = self.state.lock().expect("progress poisoned");
        s.reused = s.reused.saturating_add(delta);
    }

    fn dir_done(&self) {
        let mut s = self.state.lock().expect("progress poisoned");
        s.done = s.done.saturating_add(1);
    }

    fn file_skipped(&self, rel_path: &str, size: u64) {
        let mut s = self.state.lock().expect("progress poisoned");
        s.done = s.done.saturating_add(1);
        self.events.on_file_done(rel_path, size, true, s.done, self.files_total, s.wire, self.total_wire.max(s.wire));
    }

    fn file_applied(&self, rel_path: &str, size: u64) {
        let mut s = self.state.lock().expect("progress poisoned");
        s.applied = s.applied.saturating_add(size);
        s.done = s.done.saturating_add(1);
        self.events.on_file_done(rel_path, size, false, s.done, self.files_total, s.wire, self.total_wire.max(s.wire));
        self.events.on_maintenance(s.wire, s.reused, s.applied);
    }

    fn snapshot(&self) -> (u64, u64, u64, u32) {
        let s = self.state.lock().expect("progress poisoned");
        (s.wire, s.reused, s.applied, s.done)
    }
}

struct Transfer<'a> {
    runtime: tokio::runtime::Runtime,
    client: reqwest::Client,
    cancel: &'a AtomicBool,
    progress: &'a Progress<'a>,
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
                        self.progress.add_wire(bytes.len() as u64);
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
}

struct PendingFile {
    rel_path: String,
    stage_path: PathBuf,
    size: u64,
    md5: String,
    sha256: String,
    chunks: Vec<(u64, String)>,
    state: Mutex<PendingFileState>,
}

const MAX_UNDECLARED_CHUNK_BODY: u64 = 64 * 1024 * 1024;

fn chunk_body_limit(compressed_size: u64, uncompressed_size: u64) -> u64 {
    if compressed_size > 0 {
        compressed_size
    } else {
        uncompressed_size
            .saturating_add(uncompressed_size / 100)
            .saturating_add(4096)
            .min(MAX_UNDECLARED_CHUNK_BODY)
    }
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
    let mut host_order: Vec<String> = Vec::new();
    let mut max_per_host: HashMap<String, usize> = HashMap::new();
    for item in items.iter_mut() {
        let mut deduped: Vec<String> = Vec::with_capacity(item.urls.len());
        let mut counts: HashMap<String, usize> = HashMap::new();
        for u in item.urls.drain(..) {
            if u.is_empty() || deduped.iter().any(|seen| seen == &u) {
                continue;
            }
            let key = host_key(&u);
            if !host_order.iter().any(|h| h == &key) {
                host_order.push(key.clone());
            }
            *counts.entry(key).or_insert(0) += 1;
            deduped.push(u);
        }
        for (k, count) in counts {
            let entry = max_per_host.entry(k).or_insert(0);
            if count > *entry {
                *entry = count;
            }
        }
        item.urls = deduped;
    }
    if host_order.is_empty() {
        return Vec::new();
    }
    let mut hosts: Vec<String> = Vec::new();
    let max_depth = max_per_host.values().copied().max().unwrap_or(0);
    for round in 0..max_depth {
        for h in &host_order {
            if max_per_host.get(h).copied().unwrap_or(0) > round {
                hosts.push(h.clone());
            }
        }
    }
    if hosts.len() > 1 {
        for item in items.iter_mut() {
            if item.urls.is_empty() {
                continue;
            }
            let mut aligned = vec![String::new(); hosts.len()];
            let mut placed: HashMap<String, usize> = HashMap::new();
            for u in item.urls.drain(..) {
                let key = host_key(&u);
                let want_occ = placed.entry(key.clone()).or_insert(0);
                let mut seen_occ = 0usize;
                if let Some((slot, _)) = hosts.iter().enumerate().find(|(_, h)| {
                    if *h == &key {
                        let matched = seen_occ == *want_occ;
                        seen_occ += 1;
                        matched
                    } else {
                        false
                    }
                }) {
                    aligned[slot] = u;
                    *want_occ += 1;
                }
            }
            item.urls = aligned;
        }
    }
    hosts
}

fn finalize_staged_file(
    root: &Path,
    file: &PendingFile,
    cancel: &AtomicBool,
    progress: &Progress<'_>,
) -> Result<(), String> {
    if cancel.load(Ordering::Relaxed) { return Err("cancelled".into()); }
    if !matches_file_hash(&file.stage_path, file.size, &file.md5, &file.sha256, &file.chunks) {
        return Err(format!("GOG target verification failed: {}", file.rel_path));
    }
    if cancel.load(Ordering::Relaxed) { return Err("cancelled".into()); }
    let final_path = inside(root, &file.rel_path)?;
    let parent = final_path.parent().ok_or("GOG file has no parent")?;
    fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    let final_path = inside(root, &file.rel_path)?;
    File::open(&file.stage_path).and_then(|f| f.sync_all()).map_err(|e| e.to_string())?;
    fs::rename(&file.stage_path, &final_path).map_err(|e| e.to_string())?;
    progress.file_applied(&file.rel_path, file.size);
    Ok(())
}

struct ChunkSink<'a> {
    root: &'a Path,
    files: &'a [PendingFile],
    chunks: Vec<PendingChunk>,
    cancel: &'a AtomicBool,
    progress: &'a Progress<'a>,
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
        let file = &self.files[meta.file_idx];
        let stage_handle = OpenOptions::new()
            .create(true)
            .truncate(false)
            .write(true)
            .open(&file.stage_path)
            .map_err(|e| SinkError::Fatal(e.to_string()))?;
        let mut digest = crate::md5_small::Md5::new();
        let mut written = 0u64;
        if !stored && body.first().copied() == Some(0x78) {
            let mut decoder = flate2::read::ZlibDecoder::new(&body[..]).take(meta.size + 1);
            let mut buf = [0u8; 64 * 1024];
            loop {
                let n = decoder.read(&mut buf).map_err(|_| SinkError::Retry("GOG chunk decompression failed".into()))?;
                if n == 0 {
                    break;
                }
                if self.cancel.load(Ordering::Relaxed) {
                    return Err(SinkError::Fatal("cancelled".into()));
                }
                let next_written = written.saturating_add(n as u64);
                if next_written > meta.size {
                    return Err(SinkError::Retry("GOG chunk checksum mismatch".into()));
                }
                digest.update(&buf[..n]);
                stage_handle.write_all_at(&buf[..n], meta.offset + written).map_err(|e| SinkError::Fatal(e.to_string()))?;
                written = next_written;
            }
        } else {
            if raw_len != meta.size {
                return Err(SinkError::Retry("GOG chunk checksum mismatch".into()));
            }
            digest.update(&body);
            stage_handle.write_all_at(&body, meta.offset).map_err(|e| SinkError::Fatal(e.to_string()))?;
            written = raw_len;
        }
        if written != meta.size || !super::to_hex(&digest.finalize()).eq_ignore_ascii_case(&meta.md5) {
            return Err(SinkError::Retry("GOG chunk checksum mismatch".into()));
        }

        let finished = {
            let mut state = file.state.lock().map_err(|_| SinkError::Fatal("file state poisoned".into()))?;
            state.remaining = state.remaining.saturating_sub(1);
            state.remaining == 0
        };
        if finished {
            stage_handle.set_len(file.size).map_err(|e| SinkError::Fatal(e.to_string()))?;
        }
        drop(stage_handle);
        if finished {
            finalize_staged_file(self.root, file, self.cancel, self.progress).map_err(SinkError::Fatal)?;
        }
        Ok(raw_len)
    }

    fn on_rx(&self, bytes: u64) {
        self.progress.add_wire(bytes);
    }
}

struct RangeSink<'a> {
    root: &'a Path,
    files: &'a [PendingFile],
    ranges: Vec<PendingRange>,
    cancel: &'a AtomicBool,
    progress: &'a Progress<'a>,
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
        let handle = if offset == 0 {
            File::create(&file.stage_path).map_err(|e| SinkError::Fatal(e.to_string()))?
        } else {
            OpenOptions::new()
                .create(true)
                .truncate(false)
                .write(true)
                .open(&file.stage_path)
                .map_err(|e| SinkError::Fatal(e.to_string()))?
        };
        handle.write_all_at(data, offset).map_err(|e| SinkError::Fatal(e.to_string()))?;
        Ok(())
    }

    fn on_rx(&self, bytes: u64) {
        self.progress.add_wire(bytes);
    }

    fn on_finish(&self, item: &FetchItem, total_len: u64) -> Result<u64, SinkError> {
        let meta = self.ranges.get(item.id as usize).ok_or_else(|| SinkError::Fatal("invalid range id".into()))?;
        if meta.size > 0 && total_len != meta.size {
            return Err(SinkError::Retry("GOG download is incomplete".into()));
        }
        let file = &self.files[meta.file_idx];
        let handle = OpenOptions::new()
            .create(true)
            .truncate(false)
            .write(true)
            .open(&file.stage_path)
            .map_err(|e| SinkError::Fatal(e.to_string()))?;
        handle.set_len(file.size).map_err(|e| SinkError::Fatal(e.to_string()))?;
        drop(handle);
        finalize_staged_file(self.root, file, self.cancel, self.progress).map_err(SinkError::Fatal)?;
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
        let mut components: HashMap<String, PathBuf> = HashMap::new();
        let mut listings: HashMap<PathBuf, Option<HashMap<String, Vec<String>>>> = HashMap::new();
        let mut present: HashMap<PathBuf, bool> = HashMap::from([(root.clone(), true)]);
        for file in files {
            if cancel.load(Ordering::Relaxed) { return Err("cancelled".into()); }
            let name = text(file, "path");
            if name.is_empty() || name.contains(['\\', ':', '\0']) { return Err("invalid GOG path".into()); }
            let lowered = name.to_lowercase();
            if lowered.starts_with(".droiddeck-") || !seen.insert(lowered) { return Err("ambiguous GOG path".into()); }
            let mut parent = root.clone();
            let mut relative = PathBuf::new();
            for part in name.split('/') {
                if part.is_empty() || part == "." || part == ".." { return Err("invalid GOG path".into()); }
                relative.push(part);
                let key = relative.to_string_lossy().to_lowercase();
                let child = parent.join(part);
                if let Some(previous) = components.get(&key) {
                    if previous != &relative { return Err("ambiguous GOG directory".into()); }
                } else {
                    components.insert(key, relative.clone());
                    let parent_present = present.get(&parent).copied().unwrap_or(false);
                    let child_present = if parent_present {
                        let listing = listings.entry(parent.clone()).or_insert_with(|| {
                            fs::read_dir(&parent).ok().map(|entries| {
                                let mut by_lower: HashMap<String, Vec<String>> = HashMap::new();
                                for entry in entries.flatten() {
                                    let actual = entry.file_name().to_string_lossy().into_owned();
                                    by_lower.entry(actual.to_lowercase()).or_default().push(actual);
                                }
                                by_lower
                            })
                        });
                        if let Some(by_lower) = listing.as_ref() {
                            if let Some(names) = by_lower.get(&part.to_lowercase()) {
                                if names.iter().any(|actual| actual.as_str() != part) {
                                    return Err("existing path differs only by case".into());
                                }
                                if !names.is_empty() {
                                    if fs::symlink_metadata(&child).map(|m| m.file_type().is_symlink()).unwrap_or(false) {
                                        return Err("GOG path is a symbolic link".into());
                                    }
                                    true
                                } else {
                                    false
                                }
                            } else {
                                false
                            }
                        } else {
                            match fs::symlink_metadata(&child) {
                                Ok(meta) => {
                                    if meta.file_type().is_symlink() {
                                        return Err("GOG path is a symbolic link".into());
                                    }
                                    true
                                }
                                Err(_) => false,
                            }
                        }
                    } else {
                        false
                    };
                    present.insert(child.clone(), child_present);
                }
                parent = child;
            }
        }
        let map = reuse_map(&root, array(&plan, "oldFiles"))?;
        let stages = inside(&root, ".droiddeck-gog/stage")?;
        fs::create_dir_all(&stages).map_err(|e| e.to_string())?;

        let files_total = files.len() as u32;
        let total_wire = num(&plan, "downloadBytes");
        let progress = Progress::new(files_total, total_wire, events);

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
                progress.dir_done();
                continue;
            }
            let file_size = num(file, "size");
            if matches(&path, file) {
                progress.file_skipped(rel_path, file_size);
                continue;
            }
            let stage = stages.join(md5_hex(rel_path.as_bytes()));
            if matches(&stage, file) {
                let pending = PendingFile {
                    rel_path: rel_path.to_string(),
                    stage_path: stage,
                    size: file_size,
                    md5: text(file, "md5").to_string(),
                    sha256: text(file, "sha256").to_string(),
                    chunks: file_chunks(file),
                    state: Mutex::new(PendingFileState { remaining: 0 }),
                };
                finalize_staged_file(&root, &pending, cancel, &progress)?;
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
                            cancel, progress: &progress,
                        });
                    }
                    let tr = delta_transfer.as_mut().unwrap();
                    match apply_delta(&root, file, patch, &plan, &stage, tr) {
                        Ok(()) => {
                            delta_ok = true;
                        }
                        Err(e) => {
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
                    stage_path: stage,
                    size: file_size,
                    md5: text(file, "md5").to_string(),
                    sha256: text(file, "sha256").to_string(),
                    chunks: file_chunks(file),
                    state: Mutex::new(PendingFileState { remaining: 0 }),
                };
                finalize_staged_file(&root, &pending, cancel, &progress)?;
                continue;
            }

            let chunks = array(file, "chunks");
            if chunks.is_empty() && file_size == 0 {
                File::create(&stage).map_err(|e| e.to_string())?;
                let pending = PendingFile {
                    rel_path: rel_path.to_string(),
                    stage_path: stage,
                    size: 0,
                    md5: text(file, "md5").to_string(),
                    sha256: text(file, "sha256").to_string(),
                    chunks: Vec::new(),
                    state: Mutex::new(PendingFileState { remaining: 0 }),
                };
                finalize_staged_file(&root, &pending, cancel, &progress)?;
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
                    stage_path: stage,
                    size: file_size,
                    md5: text(file, "md5").to_string(),
                    sha256: text(file, "sha256").to_string(),
                    chunks: Vec::new(),
                    state: Mutex::new(PendingFileState { remaining: 1 }),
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
                    progress.add_reused(csize);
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
                    progress.add_reused(old.size);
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
                    stage_path: stage,
                    size: file_size,
                    md5: text(file, "md5").to_string(),
                    sha256: text(file, "sha256").to_string(),
                    chunks: file_chunks(file),
                    state: Mutex::new(PendingFileState { remaining: 0 }),
                };
                finalize_staged_file(&root, &pending, cancel, &progress)?;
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
                stage_path: stage,
                size: file_size,
                md5: text(file, "md5").to_string(),
                sha256: text(file, "sha256").to_string(),
                chunks: file_chunks(file),
                state: Mutex::new(PendingFileState { remaining }),
            });
            for (chunk_offset, chunk, endpoints) in file_items {
                let id = chunk_metas.len() as u64;
                let csize = num(chunk, "size");
                let compressed_size = num(chunk, "compressedSize");
                chunk_fetch_items.push(FetchItem {
                    id,
                    urls: endpoints,
                    reserve: chunk_body_limit(compressed_size, csize),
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
            let per_host_cap = per_host_cap_for(max_workers, crate::fetch_core::distinct_host_count(&hosts));
            let opts = FetchOptions {
                max_workers,
                per_host_cap,
                timeout: std::time::Duration::from_secs(60),
                headers: vec![("User-Agent".to_string(), "GOG Galaxy".to_string())],
                ca_bundle_path: req.ca_bundle_path.clone(),
                process_workers,
                label: if req.label.is_empty() { "gog-maintenance".to_string() } else { req.label.clone() },
                stream: false,
                body_limit: Some(|item| Some(item.reserve)),
                read_idle_timeout: Some(std::time::Duration::from_secs(60)),
                require_partial_range: false,
                sticky_status: Some(is_link_expiry_status),
            };
            let sink = ChunkSink {
                root: &root,
                files: &pending_files,
                chunks: chunk_metas,
                cancel,
                progress: &progress,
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
            let per_host_cap = per_host_cap_for(max_workers, crate::fetch_core::distinct_host_count(&hosts));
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
                read_idle_timeout: Some(std::time::Duration::from_secs(60)),
                require_partial_range: true,
                sticky_status: Some(is_link_expiry_status),
            };
            let sink = RangeSink {
                root: &root,
                files: &pending_files,
                ranges: range_metas,
                cancel,
                progress: &progress,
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
        let (final_wire, final_reused, final_applied, final_done) = progress.snapshot();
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
        let linked_result = execute(&temp.0, json!([{"path":"linked/game"}]), json!([]), &server);
        assert!(!linked_result.success); assert!(linked_result.error.contains("symbolic link"), "{}", linked_result.error);
        let data = temp.0.join("Data"); fs::create_dir_all(&data).unwrap();
        fs::write(data.join("Part0.bin"), b"x").unwrap();
        let existing_case = execute(&temp.0, json!([{"path":"Data/part0.bin"}]), json!([]), &server);
        assert!(!existing_case.success); assert!(existing_case.error.contains("case"), "{}", existing_case.error);
        use std::os::unix::fs::PermissionsExt;
        let opaque = temp.0.join("Opaque");
        fs::create_dir_all(&opaque).unwrap();
        std::os::unix::fs::symlink(&outside.0, opaque.join("linked")).unwrap();
        fs::set_permissions(&opaque, fs::Permissions::from_mode(0o300)).unwrap();
        let opaque_result = execute(&temp.0, json!([{"path":"Opaque/linked/game"}]), json!([]), &server);
        fs::set_permissions(&opaque, fs::Permissions::from_mode(0o700)).unwrap();
        assert!(!opaque_result.success); assert!(opaque_result.error.contains("symbolic link"), "{}", opaque_result.error);
        let plan = json!({"files": [{"path":"a/./b"}], "oldFiles": [], "patches": [], "links": {}, "downloadBytes": 0});
        let cancelled = run(&GogRequest { install_dir: temp.0.to_string_lossy().into_owned(), depot_manifests: vec![plan.to_string()], ..Default::default() }, &AtomicBool::new(true), &Events);
        assert!(!cancelled.success); assert!(cancelled.cancelled);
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

    #[test]
    fn align_urls_retains_same_host_fallbacks_and_keeps_host_eligibility_disjoint() {
        let mut items = vec![
            FetchItem {
                id: 0,
                urls: vec![
                    "https://cdn-a.example/p1/a1".into(),
                    "https://cdn-b.example/p1/b1".into(),
                    "https://cdn-a.example/p1/a2".into(),
                    "https://cdn-a.example/p1/a1".into(),
                ],
                reserve: 1,
                range: None,
            },
            FetchItem {
                id: 1,
                urls: vec!["https://cdn-b.example/p2/b1".into()],
                reserve: 1,
                range: None,
            },
        ];
        let hosts = align_urls_to_hosts(&mut items);
        assert_eq!(
            hosts,
            vec!["https://cdn-a.example", "https://cdn-b.example", "https://cdn-a.example"]
        );
        assert_eq!(
            items[0].urls,
            vec![
                "https://cdn-a.example/p1/a1",
                "https://cdn-b.example/p1/b1",
                "https://cdn-a.example/p1/a2",
            ]
        );
        assert_eq!(items[1].urls, vec!["", "https://cdn-b.example/p2/b1", ""]);
    }

    #[test]
    fn same_host_fallback_url_succeeds_after_primary_and_mirror_fail() {
        let temp = Temp::new();
        let (c, path, packed) = chunk(b"fallback-ok");
        let bad_listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let bad_base = format!("http://{}", bad_listener.local_addr().unwrap());
        bad_listener.set_nonblocking(true).unwrap();
        let good_listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let good_base = format!("http://{}", good_listener.local_addr().unwrap());
        good_listener.set_nonblocking(true).unwrap();
        let stop = Arc::new(AtomicBool::new(false));
        let stop_bad = stop.clone();
        let bad_t = std::thread::spawn(move || {
            while !stop_bad.load(Ordering::Relaxed) {
                if let Ok((mut s, _)) = bad_listener.accept() {
                    let mut req = Vec::new(); let mut b = [0u8];
                    while s.read(&mut b).unwrap_or(0) > 0 { req.push(b[0]); if req.ends_with(b"\r\n\r\n") { break; } }
                    let _ = s.write_all(b"HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                } else { std::thread::sleep(std::time::Duration::from_millis(2)); }
            }
        });
        let stop_good = stop.clone();
        let ok_path = format!("/ok{path}");
        let body_clone = packed.clone();
        let good_t = std::thread::spawn(move || {
            while !stop_good.load(Ordering::Relaxed) {
                if let Ok((mut s, _)) = good_listener.accept() {
                    let mut req = Vec::new(); let mut b = [0u8];
                    while s.read(&mut b).unwrap_or(0) > 0 { req.push(b[0]); if req.ends_with(b"\r\n\r\n") { break; } }
                    let line = String::from_utf8_lossy(&req);
                    let target = line.split_whitespace().nth(1).unwrap_or("");
                    if target == ok_path {
                        let _ = write!(s, "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", body_clone.len());
                        let _ = s.write_all(&body_clone);
                    } else {
                        let _ = s.write_all(b"HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                    }
                } else { std::thread::sleep(std::time::Duration::from_millis(2)); }
            }
        });
        let plan = json!({
            "files": [{"path":"game", "product":"1", "size":11, "md5":md5_hex(b"fallback-ok"), "chunks":[c]}],
            "oldFiles": [], "patches": [],
            "links": {"1": [format!("{good_base}/bad/{{GALAXY_PATH}}"), format!("{bad_base}/{{GALAXY_PATH}}"), format!("{good_base}/ok/{{GALAXY_PATH}}")]},
            "downloadBytes": packed.len()
        });
        let result = run(&GogRequest { install_dir: temp.0.to_string_lossy().into_owned(), depot_manifests: vec![plan.to_string()], ..Default::default() }, &AtomicBool::new(false), &Events);
        stop.store(true, Ordering::Relaxed);
        bad_t.join().unwrap();
        good_t.join().unwrap();
        assert!(result.success, "{}", result.error);
        assert_eq!(fs::read(temp.0.join("game")).unwrap(), b"fallback-ok");
    }

    #[test]
    fn finalize_verifies_chunks_without_file_hash_and_revalidates_destination_root() {
        let temp = Temp::new();
        let outside = Temp::new();
        let stage = temp.0.join("stage.bin");
        fs::write(&stage, b"bad!").unwrap();
        let progress = Progress::new(1, 4, &Events);
        let cancel = AtomicBool::new(false);
        let pending_corrupt = PendingFile {
            rel_path: "sub/file.bin".into(),
            stage_path: stage.clone(),
            size: 4,
            md5: String::new(),
            sha256: String::new(),
            chunks: vec![(4, md5_hex(b"good"))],
            state: Mutex::new(PendingFileState { remaining: 0 }),
        };
        assert!(finalize_staged_file(&temp.0, &pending_corrupt, &cancel, &progress).is_err());
        assert!(!temp.0.join("sub/file.bin").exists());

        fs::write(&stage, b"good").unwrap();
        std::os::unix::fs::symlink(&outside.0, temp.0.join("sub")).unwrap();
        assert!(finalize_staged_file(&temp.0, &pending_corrupt, &cancel, &progress).is_err());
        assert!(!outside.0.join("file.bin").exists());
    }

    #[test]
    fn gen1_range_rejects_http_200_even_with_matching_length() {
        let temp = Temp::new();
        let server = Server::new(HashMap::from([("/range".to_string(), b"xxxx".to_vec())]), false);
        let files = json!([{"path":"game", "size":4, "chunks":[], "product":"1", "remotePath":"range", "offset":10}]);
        let result = execute(&temp.0, files, json!([]), &server);
        assert!(!result.success);
        assert!(!temp.0.join("game").exists());
    }

    #[test]
    fn sticky_link_expiry_survives_subsequent_502_retries() {
        let temp = Temp::new();
        let (c, _, _) = chunk(b"data");
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        listener.set_nonblocking(true).unwrap();
        let stop = Arc::new(AtomicBool::new(false));
        let stop_t = stop.clone();
        let hits = Arc::new(AtomicU64::new(0));
        let hits_t = hits.clone();
        let t = std::thread::spawn(move || {
            while !stop_t.load(Ordering::Relaxed) {
                if let Ok((mut s, _)) = listener.accept() {
                    let mut req = Vec::new(); let mut b = [0u8];
                    while s.read(&mut b).unwrap_or(0) > 0 { req.push(b[0]); if req.ends_with(b"\r\n\r\n") { break; } }
                    let n = hits_t.fetch_add(1, Ordering::Relaxed);
                    let status = if n == 0 { "403 Forbidden" } else { "502 Bad Gateway" };
                    let _ = write!(s, "HTTP/1.1 {status}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                } else { std::thread::sleep(std::time::Duration::from_millis(2)); }
            }
        });
        let plan = json!({
            "files": [{"path":"Data/pack.dat", "product":"1", "size":4, "md5":md5_hex(b"data"), "chunks":[c]}],
            "oldFiles": [], "patches": [], "links": {"1": [base]}, "downloadBytes": 4
        });
        let result = run(&GogRequest { install_dir: temp.0.to_string_lossy().into_owned(), depot_manifests: vec![plan.to_string()], ..Default::default() }, &AtomicBool::new(false), &Events);
        stop.store(true, Ordering::Relaxed);
        t.join().unwrap();
        assert!(!result.success);
        assert!(hits.load(Ordering::Relaxed) >= 2);
        assert!(result.link_expiry, "expected link_expiry=true, got err={}", result.error);
        assert_eq!(result.error, "HTTP 403 file=Data/pack.dat");
    }

    #[test]
    fn undeclared_compressed_size_allows_valid_zlib_larger_than_decoded_size() {
        let temp = Temp::new();
        let (mut c, path, packed) = chunk(b"tiny");
        assert!(packed.len() > 4);
        c.as_object_mut().unwrap().remove("compressedSize");
        let server = Server::new(HashMap::from([(path, packed)]), false);
        let files = json!([{"path":"small", "size":4, "md5":md5_hex(b"tiny"), "chunks":[c], "product":"1"}]);
        let result = execute(&temp.0, files, json!([]), &server);
        assert!(result.success, "{}", result.error);
        assert_eq!(fs::read(temp.0.join("small")).unwrap(), b"tiny");
    }

    #[test]
    fn transport_error_logs_do_not_leak_signed_url() {
        let temp = Temp::new();
        let (c, _, _) = chunk(b"data");
        let secret = "top-secret-gog-token-987654";
        let logs: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(Vec::new()));
        struct Capture(Arc<Mutex<Vec<String>>>);
        impl GogEvents for Capture {
            fn on_file_done(&self, _: &str, _: u64, _: bool, _: u32, _: u32, _: u64, _: u64) {}
            fn on_log(&self, line: &str) { self.0.lock().unwrap().push(line.to_string()); }
        }
        // Closed local port triggers immediate connection refused transport error.
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        drop(listener);
        let plan = json!({
            "files": [{"path":"game", "product":"1", "size":4, "md5":md5_hex(b"data"), "chunks":[c]}],
            "oldFiles": [], "patches": [],
            "links": {"1": [format!("http://{addr}/{{GALAXY_PATH}}?token={secret}")]},
            "downloadBytes": 4
        });
        let result = run(
            &GogRequest { install_dir: temp.0.to_string_lossy().into_owned(), depot_manifests: vec![plan.to_string()], ..Default::default() },
            &AtomicBool::new(false),
            &Capture(logs.clone()),
        );
        assert!(!result.success);
        assert!(!result.error.contains(secret), "error leaked URL: {}", result.error);
        for line in logs.lock().unwrap().iter() {
            assert!(!line.contains(secret), "log leaked URL: {line}");
        }
    }

    #[test]
    fn progress_notifications_remain_monotonic_under_parallel_updates() {
        struct Monotonic {
            last_wire: Mutex<u64>,
            last_applied: Mutex<u64>,
            last_done: Mutex<u32>,
        }
        impl GogEvents for Monotonic {
            fn on_bytes(&self, done: u64, _: u64) {
                let mut prev = self.last_wire.lock().unwrap();
                assert!(done >= *prev, "wire regressed: {done} < {}", *prev);
                *prev = done;
            }
            fn on_file_done(&self, _: &str, _: u64, _: bool, files_done: u32, _: u32, bytes_done: u64, _: u64) {
                let mut d = self.last_done.lock().unwrap();
                assert!(files_done >= *d, "done regressed: {files_done} < {}", *d);
                *d = files_done;
                let mut w = self.last_wire.lock().unwrap();
                assert!(bytes_done >= *w, "wire regressed in on_file_done: {bytes_done} < {}", *w);
                *w = bytes_done;
            }
            fn on_maintenance(&self, wire: u64, _: u64, applied: u64) {
                let mut a = self.last_applied.lock().unwrap();
                assert!(applied >= *a, "applied regressed: {applied} < {}", *a);
                *a = applied;
                let mut w = self.last_wire.lock().unwrap();
                assert!(wire >= *w, "wire regressed in on_maintenance: {wire} < {}", *w);
                *w = wire;
            }
            fn on_log(&self, _: &str) {}
        }
        let ev = Monotonic { last_wire: Mutex::new(0), last_applied: Mutex::new(0), last_done: Mutex::new(0) };
        let progress = Progress::new(64, 6400, &ev);
        std::thread::scope(|s| {
            for t in 0..8 {
                let p = &progress;
                s.spawn(move || {
                    for i in 0..8 {
                        p.add_wire(100);
                        p.file_applied(&format!("f-{t}-{i}"), 100);
                    }
                });
            }
        });
        assert_eq!(progress.snapshot(), (6400, 0, 6400, 64));
    }

    #[test]
    fn gen1_rejects_malformed_sha256_before_publishing() {
        let temp = Temp::new();
        fs::write(temp.0.join("data.bin"), b"keep").unwrap();
        let mut routes = HashMap::new();
        routes.insert("/main.bin".into(), b"ABCD".to_vec());
        let server = Server::new(routes, true);
        let plan = serde_json::json!({
            "downloadBytes": 4,
            "links": { "1": [format!("{}/{{GALAXY_PATH}}", server.base)] },
            "files": [{ "path": "data.bin", "size": 4, "offset": 10, "md5": "", "sha256": "not-a-valid-sha256", "product": "1", "remotePath": "main.bin", "chunks": [] }],
            "oldFiles": [], "patches": []
        });
        let result = run(
            &GogRequest { install_dir: temp.0.to_string_lossy().into_owned(), depot_manifests: vec![plan.to_string()], ..Default::default() },
            &AtomicBool::new(false),
            &Events,
        );
        assert!(!result.success);
        assert_eq!(fs::read(temp.0.join("data.bin")).unwrap(), b"keep");
    }

    #[test]
    fn wire_bytes_count_partial_attempts_as_chunks_are_read() {
        let temp = Temp::new();
        let (c, path, packed) = chunk(b"partial-disconnect-payload");
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        listener.set_nonblocking(true).unwrap();
        let stop = Arc::new(AtomicBool::new(false));
        let stop_flag = stop.clone();
        let full = packed.clone();
        let partial_len = (full.len() / 2).max(1);
        let thread = std::thread::spawn(move || {
            let mut hits = 0usize;
            while !stop_flag.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((mut s, _)) => {
                        let mut buf = [0u8; 2048];
                        let _ = s.read(&mut buf);
                        hits += 1;
                        let header = format!(
                            "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                            full.len()
                        );
                        let _ = s.write_all(header.as_bytes());
                        if hits == 1 {
                            let _ = s.write_all(&full[..partial_len]);
                            let _ = s.flush();
                        } else {
                            let _ = s.write_all(&full);
                            let _ = s.flush();
                        }
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => std::thread::sleep(std::time::Duration::from_millis(5)),
                    Err(_) => break,
                }
            }
        });
        struct WireCapture(Arc<Mutex<Vec<u64>>>);
        impl GogEvents for WireCapture {
            fn on_bytes(&self, done: u64, _: u64) { self.0.lock().unwrap().push(done); }
            fn on_file_done(&self, _: &str, _: u64, _: bool, _: u32, _: u32, _: u64, _: u64) {}
            fn on_log(&self, _: &str) {}
        }
        let observed = Arc::new(Mutex::new(Vec::new()));
        let plan = serde_json::json!({
            "downloadBytes": packed.len(),
            "links": { "1": [format!("{base}/{{GALAXY_PATH}}")] },
            "files": [{ "path": "a.bin", "size": 26, "md5": md5_hex(b"partial-disconnect-payload"), "product": "1", "chunks": [c] }],
            "oldFiles": [], "patches": []
        });
        let result = run(
            &GogRequest { install_dir: temp.0.to_string_lossy().into_owned(), depot_manifests: vec![plan.to_string()], ..Default::default() },
            &AtomicBool::new(false),
            &WireCapture(observed.clone()),
        );
        stop.store(true, Ordering::Relaxed);
        thread.join().unwrap();
        assert!(result.success, "{}: {}", result.error, path);
        let expected_total = (partial_len + packed.len()) as u64;
        assert_eq!(result.bytes_written, expected_total);
        let samples = observed.lock().unwrap();
        assert!(samples.contains(&(partial_len as u64)), "expected partial read progress {partial_len} in {samples:?}");
        assert_eq!(*samples.last().unwrap(), expected_total);
    }
}
