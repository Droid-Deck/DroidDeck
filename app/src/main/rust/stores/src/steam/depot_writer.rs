//! Writes one depot's files in place under the target folder, the way the Steam client lays them
//! out: no temp files, no space reservation (`fallocate`/zero-fill are slow on Android's FUSE
//! storage), each file trimmed to its exact size with `set_len` once its last chunk lands.
//!
//! Chunk bodies come from the shared fetch core (`crate::fetch_core`), which owns the adaptive
//! request window, host rotation and retries; this module is the sink (decrypt, decompress,
//! Adler-32 check, positioned write). A chunk that appears several times in the manifest is
//! fetched once and written to every place it belongs. On resume, chunks already on disk are
//! read back and checked before anything is fetched.

use crate::fetch_core::{run_fetch_with_access, FetchItem, FetchOptions, FetchSink, SinkError, HOSTS_REFUSED};
use crate::grow_write::{holes_supported, GrowFront};
use crate::steam::cdn;
use crate::steam::content_manifest::{ChunkData, ContentManifest};
use crate::steam::depot_chunk::{process_depot_chunk, steam_adler_hash};
use crate::steam::host_access::CdnAccess;
use crate::steam::pb::ccontentserverdirectory::CContentServerDirectoryServerInfo;
use crate::steam::safe_fs::Root;
use sha1::{Digest, Sha1};
use std::collections::HashMap;
use std::fs::{self, File};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

pub const DEPOT_FILE_FLAG_EXECUTABLE: u32 = 32;
pub const DEPOT_FILE_FLAG_DIRECTORY: u32 = 64;
/// Chunks per fetch-core run. Every chunk carries one URL per CDN host, so batches bound memory on
/// very large depots.
pub const FETCH_BATCH_ITEMS: usize = 8192;
/// Above this many open files a written file's handle is closed and reopened on its next chunk.
pub const MAX_OPEN_FILES: usize = 256;
pub const CHUNK_TIMEOUT: Duration = Duration::from_secs(60);
const FREE_SPACE_MARGIN_BYTES: u64 = 64 * 1024 * 1024;

pub struct DepotWriteRequest<'a> {
    /// Filenames already decrypted (see `ContentManifest::decrypt_filenames`).
    pub manifest: &'a ContentManifest,
    pub depot_key: &'a [u8],
    pub app_id: u32,
    pub access: &'a CdnAccess<'a>,
    pub servers: &'a [CContentServerDirectoryServerInfo],
    pub target_dir: &'a Path,
    pub ca_bundle_path: &'a str,
    pub max_workers: usize,
    pub process_workers: usize,
    /// Leave symlinks out instead of creating them.
    pub skip_symlinks: bool,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct DepotWriteOutcome {
    /// Bytes of the depot that are complete on disk (verified + written).
    pub bytes_done: u64,
    /// Of those, bytes that were already correct on disk.
    pub bytes_verified: u64,
    pub error: Option<String>,
    pub cancelled: bool,
}

impl DepotWriteOutcome {
    pub fn ok(&self) -> bool {
        self.error.is_none() && !self.cancelled
    }

    fn fail(error: impl Into<String>) -> Self {
        Self {
            error: Some(error.into()),
            ..Default::default()
        }
    }
}

pub fn path_is_safe(rel: &str) -> bool {
    if rel.is_empty() || rel.starts_with('/') || rel.starts_with('\\') {
        return false;
    }
    let path = Path::new(rel);
    !path.is_absolute()
        && path
            .components()
            .all(|c| matches!(c, Component::Normal(_) | Component::CurDir))
}

pub fn depot_total_bytes(manifest: &ContentManifest) -> u64 {
    manifest
        .files
        .iter()
        .filter(|f| is_regular(f.flags, &f.linktarget))
        .map(|f| f.size)
        .sum()
}

fn is_regular(flags: u32, linktarget: &str) -> bool {
    linktarget.is_empty() && (flags & DEPOT_FILE_FLAG_DIRECTORY) == 0
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct Target {
    file_idx: u32,
    offset: u64,
}

#[derive(Clone, Debug)]
struct UniqueChunk {
    sha: Vec<u8>,
    crc: u32,
    cb_original: u32,
    cb_compressed: u32,
    targets: Vec<Target>,
}

struct FileSlot {
    handle: Mutex<Option<Arc<File>>>,
    remaining: AtomicUsize,
    size: u64,
    path: PathBuf,
    /// `path` below the install folder, as the manifest names it.
    rel: PathBuf,
    mode: u32,
    front: GrowFront,
}

struct DepotFiles {
    slots: Vec<FileSlot>,
    open_count: AtomicUsize,
    /// The install folder; every file is opened below it without following symlinks.
    root: Root,
}

impl DepotFiles {
    fn acquire(&self, file_idx: usize) -> Result<Arc<File>, String> {
        let slot = &self.slots[file_idx];
        let mut handle = slot.handle.lock().expect("file slot poisoned");
        if let Some(file) = handle.as_ref() {
            return Ok(Arc::clone(file));
        }
        let file = self
            .root
            .open_rw(&slot.rel, slot.mode)
            .map_err(|err| format!("open '{}': {err}", slot.path.display()))?;
        set_file_mode(&file, &slot.path, slot.mode)?;
        let file = Arc::new(file);
        *handle = Some(Arc::clone(&file));
        self.open_count.fetch_add(1, Ordering::Relaxed);
        Ok(file)
    }

    fn release(&self, file_idx: usize) {
        let slot = &self.slots[file_idx];
        if slot
            .handle
            .lock()
            .expect("file slot poisoned")
            .take()
            .is_some()
        {
            self.open_count.fetch_sub(1, Ordering::Relaxed);
        }
    }

    fn write(
        &self,
        file_idx: usize,
        offset: u64,
        data: &[u8],
        cancel: &AtomicBool,
    ) -> Result<(), String> {
        let file = self.acquire(file_idx)?;
        let slot = &self.slots[file_idx];
        slot.front.write_all_at(&file, offset, data, cancel).map_err(|err| {
            format!(
                "write '{}' at {offset}: {err}",
                self.slots[file_idx].path.display()
            )
        })?;
        if slot.remaining.fetch_sub(1, Ordering::AcqRel) == 1 {
            finalize(&file, slot, cancel)?;
            drop(file);
            self.release(file_idx);
        } else if self.open_count.load(Ordering::Relaxed) > MAX_OPEN_FILES {
            drop(file);
            self.release(file_idx);
        }
        Ok(())
    }

    /// Files with nothing left to fetch (zero chunks, or every chunk already correct on disk).
    fn finalize_untouched(&self, idx: usize, cancel: &AtomicBool) -> Result<(), String> {
        let slot = &self.slots[idx];
        let file = self
            .root
            .open_write(&slot.rel, slot.mode)
            .map_err(|err| format!("open '{}': {err}", slot.path.display()))?;
        set_file_mode(&file, &slot.path, slot.mode)?;
        let current = file.metadata().map(|m| m.len()).unwrap_or(u64::MAX);
        if current < slot.size {
            slot.front
                .extend_to(&file, slot.size, cancel)
                .map_err(|err| format!("extend '{}': {err}", slot.path.display()))?;
        }
        if current != slot.size {
            file.set_len(slot.size)
                .map_err(|err| format!("set_len '{}': {err}", slot.path.display()))?;
        }
        Ok(())
    }
}

fn finalize(file: &File, slot: &FileSlot, cancel: &AtomicBool) -> Result<(), String> {
    slot.front
        .extend_to(file, slot.size, cancel)
        .map_err(|err| format!("extend '{}': {err}", slot.path.display()))?;
    file.set_len(slot.size)
        .map_err(|err| format!("set_len '{}': {err}", slot.path.display()))?;
    file.sync_all()
        .map_err(|err| format!("sync '{}': {err}", slot.path.display()))
}

struct ChunkSink<'a> {
    chunks: &'a [UniqueChunk],
    files: &'a DepotFiles,
    depot_key: &'a [u8],
    cancel: &'a AtomicBool,
    done: Vec<AtomicBool>,
}

impl FetchSink for ChunkSink<'_> {
    fn process(&self, item: &FetchItem, body: Vec<u8>) -> Result<u64, SinkError> {
        let Some(chunk) = self.chunks.get(item.id as usize) else {
            return Err(SinkError::Fatal("bad chunk index".to_string()));
        };
        let processed = process_depot_chunk(&body, self.depot_key, chunk.crc, chunk.cb_original);
        if !processed.ok() {
            return Err(SinkError::Retry(processed.error));
        }
        // A chunk's id is the SHA-1 of its decompressed bytes.
        if Sha1::digest(&processed.data).as_slice() != chunk.sha.as_slice() {
            return Err(SinkError::Retry("chunk: SHA-1 mismatch".to_string()));
        }
        let mut credited = 0u64;
        for target in &chunk.targets {
            self.files
                .write(
                    target.file_idx as usize,
                    target.offset,
                    &processed.data,
                    self.cancel,
                )
                .map_err(SinkError::Fatal)?;
            credited += processed.data.len() as u64;
        }
        self.done[item.id as usize].store(true, Ordering::Relaxed);
        Ok(credited)
    }
}

struct Prepared {
    files: DepotFiles,
    chunks: Vec<UniqueChunk>,
    bytes_verified: u64,
    total: u64,
}

/// Layout, free-space check, resume verify pass, and the de-duplicated chunk list still to fetch.
fn prepare(
    request: &DepotWriteRequest<'_>,
    cancel: &AtomicBool,
) -> Result<Prepared, DepotWriteOutcome> {
    let manifest = request.manifest;
    if manifest.metadata.filenames_encrypted {
        return Err(DepotWriteOutcome::fail(
            "manifest filenames are still encrypted",
        ));
    }
    if request.depot_key.len() != 32 {
        return Err(DepotWriteOutcome::fail("bad depot key length"));
    }
    if let Some(bad) = manifest.files.iter().find(|f| !path_is_safe(&f.filename)) {
        return Err(DepotWriteOutcome::fail(format!(
            "unsafe path '{}'",
            bad.filename
        )));
    }
    let root = match Root::open(request.target_dir, true) {
        Ok(root) => root,
        Err(err) => {
            return Err(DepotWriteOutcome::fail(format!(
                "open '{}': {err}",
                request.target_dir.display()
            )))
        }
    };

    let holes = holes_supported(root.path());
    let mut slots = Vec::with_capacity(manifest.files.len());
    let mut existing = Vec::with_capacity(manifest.files.len());
    for file in &manifest.files {
        let path = request.target_dir.join(&file.filename);
        let rel = PathBuf::from(&file.filename);
        let regular = is_regular(file.flags, &file.linktarget);
        let len = if regular {
            root.file_len(&rel).ok().flatten().unwrap_or(0)
        } else {
            0
        };
        existing.push(len);
        slots.push(FileSlot {
            handle: Mutex::new(None),
            remaining: AtomicUsize::new(0),
            size: file.size,
            path,
            rel,
            mode: if (file.flags & DEPOT_FILE_FLAG_EXECUTABLE) != 0 {
                0o755
            } else {
                0o644
            },
            front: GrowFront::new(holes),
        });
    }

    let total = depot_total_bytes(manifest);
    let present: u64 = manifest
        .files
        .iter()
        .zip(&existing)
        .map(|(f, len)| (*len).min(f.size))
        .sum();
    let needed = total.saturating_sub(present);
    if let Some(available) = available_space_bytes(request.target_dir) {
        if available > 0 && available.saturating_add(FREE_SPACE_MARGIN_BYTES) < needed {
            return Err(DepotWriteOutcome::fail(format!(
                "not_enough_space: need {} MiB, have {} MiB",
                needed / (1024 * 1024),
                available / (1024 * 1024)
            )));
        }
    }

    for file in &manifest.files {
        let rel = Path::new(&file.filename);
        let result = if !file.linktarget.is_empty() {
            if request.skip_symlinks {
                Ok(())
            } else {
                root.symlink(rel, &file.linktarget)
                    .map_err(|err| format!("symlink '{}': {err}", file.filename))
            }
        } else if (file.flags & DEPOT_FILE_FLAG_DIRECTORY) != 0 {
            // A record naming the install folder itself ("." or empty) has nothing to create.
            if rel.components().all(|c| matches!(c, std::path::Component::CurDir)) {
                continue;
            }
            root.make_dirs(rel)
                .map_err(|err| format!("mkdir '{}': {err}", file.filename))
        } else {
            Ok(())
        };
        if let Err(err) = result {
            return Err(DepotWriteOutcome::fail(err));
        }
    }

    let verified = verify_existing(
        manifest,
        &slots,
        &existing,
        &root,
        request.process_workers,
        cancel,
    );
    if cancel.load(Ordering::Relaxed) {
        return Err(DepotWriteOutcome {
            cancelled: true,
            ..Default::default()
        });
    }
    let mut bytes_verified = 0u64;
    let mut chunks: Vec<UniqueChunk> = Vec::new();
    let mut by_sha: HashMap<Vec<u8>, usize> = HashMap::new();
    for (file_idx, file) in manifest.files.iter().enumerate() {
        if !is_regular(file.flags, &file.linktarget) {
            continue;
        }
        let mut remaining = 0usize;
        let mut by_offset: Vec<usize> = (0..file.chunks.len()).collect();
        by_offset.sort_by_key(|&idx| file.chunks[idx].offset);
        for chunk_idx in by_offset {
            let chunk = &file.chunks[chunk_idx];
            if verified[file_idx].get(chunk_idx).copied().unwrap_or(false) {
                bytes_verified += chunk.cb_original as u64;
                continue;
            }
            remaining += 1;
            let target = Target {
                file_idx: file_idx as u32,
                offset: chunk.offset,
            };
            match by_sha.get(&chunk.sha) {
                Some(&idx) => chunks[idx].targets.push(target),
                None => {
                    by_sha.insert(chunk.sha.clone(), chunks.len());
                    chunks.push(UniqueChunk {
                        sha: chunk.sha.clone(),
                        crc: chunk.crc,
                        cb_original: chunk.cb_original,
                        cb_compressed: chunk.cb_compressed,
                        targets: vec![target],
                    });
                }
            }
        }
        slots[file_idx]
            .remaining
            .store(remaining, Ordering::Relaxed);
    }
    drop(by_sha);

    let files = DepotFiles {
        slots,
        open_count: AtomicUsize::new(0),
        root,
    };
    for (idx, file) in manifest.files.iter().enumerate() {
        if is_regular(file.flags, &file.linktarget)
            && files.slots[idx].remaining.load(Ordering::Relaxed) == 0
        {
            if let Err(err) = files.finalize_untouched(idx, cancel) {
                if cancel.load(Ordering::Relaxed) {
                    return Err(DepotWriteOutcome {
                        cancelled: true,
                        ..Default::default()
                    });
                }
                return Err(DepotWriteOutcome::fail(err));
            }
        }
    }
    Ok(Prepared {
        files,
        chunks,
        bytes_verified,
        total,
    })
}

/// Writes (or resumes) one depot. `progress` gets the depot's completed bytes; `log` gets the
/// fetch core's lines.
pub fn write_depot(
    request: &DepotWriteRequest<'_>,
    cancel: &AtomicBool,
    progress: &(dyn Fn(u64) + Sync),
    log: &(dyn Fn(&str) + Sync),
) -> DepotWriteOutcome {
    let manifest = request.manifest;
    let servers = cdn::usable_servers(request.servers);
    let Prepared {
        files,
        chunks,
        bytes_verified,
        total,
    } = match prepare(request, cancel) {
        Ok(prepared) => prepared,
        Err(outcome) => return outcome,
    };
    if servers.is_empty() && !chunks.is_empty() {
        return DepotWriteOutcome::fail("no usable CDN server");
    }
    progress(bytes_verified);
    log(&format!(
        "depot={} files={} unique_chunks={} verified_bytes={bytes_verified} total_bytes={total}",
        manifest.metadata.depot_id,
        manifest.files.len(),
        chunks.len()
    ));

    let opts = FetchOptions {
        max_workers: request.max_workers.max(1),
        timeout: CHUNK_TIMEOUT,
        ca_bundle_path: request.ca_bundle_path.to_string(),
        process_workers: request.process_workers.max(1),
        label: format!("steam depot={}", manifest.metadata.depot_id),
        ..Default::default()
    };
    let sink = ChunkSink {
        chunks: &chunks,
        files: &files,
        depot_key: request.depot_key,
        cancel,
        done: chunks.iter().map(|_| AtomicBool::new(false)).collect(),
    };
    let depot_id = manifest.metadata.depot_id;
    let done_before = AtomicU64::new(bytes_verified);
    let mut start = 0usize;
    while start < chunks.len() {
        if cancel.load(Ordering::Relaxed) {
            return DepotWriteOutcome {
                bytes_done: done_before.load(Ordering::Relaxed),
                bytes_verified,
                cancelled: true,
                error: None,
            };
        }
        let open = request.access.open(request.app_id, depot_id, &servers);
        let servers: Vec<_> = open.into_iter().take(cdn::MAX_CDN_HOSTS).map(|i| servers[i].clone()).collect();
        if servers.is_empty() {
            return DepotWriteOutcome {
                bytes_done: done_before.load(Ordering::Relaxed),
                bytes_verified,
                cancelled: false,
                error: Some(request.access.refusal(request.app_id, depot_id)),
            };
        }
        let hosts: Vec<String> = servers.iter().map(cdn::host_key).collect();
        let end = (start + FETCH_BATCH_ITEMS).min(chunks.len());
        let mut items = Vec::with_capacity(end - start);
        for (idx, chunk) in chunks.iter().enumerate().take(end).skip(start) {
            if sink.done[idx].load(Ordering::Relaxed) {
                continue;
            }
            let mut urls = Vec::with_capacity(servers.len());
            for server in &servers {
                match cdn::build_chunk_url(server, depot_id, &chunk.sha) {
                    Ok(url) => urls.push(url),
                    Err(err) => return DepotWriteOutcome::fail(err),
                }
            }
            items.push(FetchItem {
                id: idx as u64,
                urls,
                reserve: chunk.cb_compressed as u64,
                range: None,
            });
        }
        let base = done_before.load(Ordering::Relaxed);
        let batch_progress = |credited: u64, _items: u64| progress(base + credited);
        let access = request.access.for_depot(request.app_id, depot_id, &servers);
        let outcome = run_fetch_with_access(
            items,
            &hosts,
            &opts,
            &sink,
            cancel,
            &batch_progress,
            log,
            &|_: usize| true,
            Some(&access),
        );
        done_before.fetch_add(outcome.bytes_credited, Ordering::Relaxed);
        if outcome.cancelled {
            return DepotWriteOutcome {
                bytes_done: done_before.load(Ordering::Relaxed),
                bytes_verified,
                cancelled: true,
                error: None,
            };
        }
        if outcome.error.as_deref() == Some(HOSTS_REFUSED) {
            // The same batch again, for what is missing, on the servers not tried yet.
            continue;
        }
        if let Some(error) = outcome.error {
            return DepotWriteOutcome {
                bytes_done: done_before.load(Ordering::Relaxed),
                bytes_verified,
                cancelled: false,
                error: Some(error),
            };
        }
        start = end;
    }

    if let Some((idx, _)) = files
        .slots
        .iter()
        .enumerate()
        .find(|(_, s)| s.remaining.load(Ordering::Relaxed) != 0)
    {
        return DepotWriteOutcome::fail(format!(
            "file '{}' incomplete after fetch",
            manifest.files[idx].filename
        ));
    }
    DepotWriteOutcome {
        bytes_done: done_before.load(Ordering::Relaxed),
        bytes_verified,
        error: None,
        cancelled: false,
    }
}

/// Per file, per chunk: is the chunk already correct on disk? Only files that already have bytes
/// are read; a fresh install skips this entirely.
fn verify_existing(
    manifest: &ContentManifest,
    slots: &[FileSlot],
    existing: &[u64],
    root: &Root,
    workers: usize,
    cancel: &AtomicBool,
) -> Vec<Vec<bool>> {
    let mut out: Vec<Vec<bool>> = manifest
        .files
        .iter()
        .map(|f| vec![false; f.chunks.len()])
        .collect();
    let todo: Vec<usize> = (0..manifest.files.len())
        .filter(|&i| existing[i] > 0 && !manifest.files[i].chunks.is_empty())
        .collect();
    if todo.is_empty() {
        return out;
    }
    let queue = Mutex::new(todo.into_iter());
    let results: Mutex<Vec<(usize, Vec<bool>)>> = Mutex::new(Vec::new());
    std::thread::scope(|scope| {
        for _ in 0..workers.clamp(1, 8) {
            scope.spawn(|| {
                crate::priority::background();
                loop {
                    if cancel.load(Ordering::Relaxed) {
                        return;
                    }
                    let next = queue.lock().expect("verify queue poisoned").next();
                    let Some(idx) = next else {
                        return;
                    };
                    let Ok(file) = root.open_read(&slots[idx].rel) else {
                        continue;
                    };
                    let chunks = &manifest.files[idx].chunks;
                    let mut flags = vec![false; chunks.len()];
                    for (flag, chunk) in flags.iter_mut().zip(chunks) {
                        if cancel.load(Ordering::Relaxed) {
                            break;
                        }
                        *flag = existing_chunk_matches(&file, existing[idx], chunk);
                    }
                    results
                        .lock()
                        .expect("verify results poisoned")
                        .push((idx, flags));
                }
            });
        }
    });
    for (idx, flags) in results.into_inner().expect("verify results poisoned") {
        out[idx] = flags;
    }
    out
}

pub fn existing_chunk_matches(file: &File, file_len: u64, chunk: &ChunkData) -> bool {
    if chunk.cb_original == 0 {
        return false;
    }
    let end = chunk.offset.saturating_add(chunk.cb_original as u64);
    if file_len < end {
        return false;
    }
    let mut buf = vec![0u8; chunk.cb_original as usize];
    if pread_exact_at(file, chunk.offset, &mut buf).is_err() {
        return false;
    }
    steam_adler_hash(&buf) == chunk.crc
}

#[cfg(unix)]
fn set_file_mode(file: &File, path: &Path, mode: u32) -> Result<(), String> {
    use std::os::unix::fs::PermissionsExt;
    mode_result(file.set_permissions(fs::Permissions::from_mode(mode)), path)
}

#[cfg(unix)]
fn mode_result(result: std::io::Result<()>, path: &Path) -> Result<(), String> {
    match result {
        Err(err) if !matches!(err.raw_os_error(), Some(libc::EPERM | libc::EOPNOTSUPP)) => {
            Err(format!("chmod '{}': {err}", path.display()))
        }
        _ => Ok(()),
    }
}

#[cfg(not(unix))]
fn set_file_mode(_file: &File, _path: &Path, _mode: u32) -> Result<(), String> {
    Ok(())
}

#[cfg(unix)]
fn pread_exact_at(file: &File, offset: u64, buf: &mut [u8]) -> std::io::Result<()> {
    use std::os::unix::fs::FileExt;
    file.read_exact_at(buf, offset)
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn filesystem(path: &Path) -> Option<libc::statvfs> {
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;
    let c_path = CString::new(path.as_os_str().as_bytes()).ok()?;
    let mut st: libc::statvfs = unsafe { std::mem::zeroed() };
    (unsafe { libc::statvfs(c_path.as_ptr(), &mut st) } == 0).then_some(st)
}

#[cfg(any(target_os = "linux", target_os = "android"))]
pub fn allocation_unit(path: &Path) -> u64 {
    filesystem(path).map_or(1, |st| (st.f_frsize as u64).max(1))
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
pub fn allocation_unit(_path: &Path) -> u64 {
    1
}

#[cfg(any(target_os = "linux", target_os = "android"))]
pub fn available_space_bytes(path: &Path) -> Option<u64> {
    let st = filesystem(path)?;
    Some((st.f_bavail as u64).saturating_mul(st.f_frsize as u64))
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
pub fn available_space_bytes(_path: &Path) -> Option<u64> {
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::steam::host_access::testing::{content_host, ContentHost, FakeSteam};
    use crate::steam::content_manifest::FileMapping;

    #[test]
    fn rejects_unsafe_paths() {
        assert!(path_is_safe("bin/game.exe"));
        assert!(path_is_safe("./a"));
        assert!(!path_is_safe(""));
        assert!(!path_is_safe("/etc/passwd"));
        assert!(!path_is_safe("../x"));
        assert!(!path_is_safe("a/../../x"));
        assert!(!path_is_safe("\\x"));
    }

    #[test]
    fn existing_chunk_check_reads_back_and_compares_adler() {
        let dir = std::env::temp_dir().join(format!(
            "droiddeck_steam_verify_{}",
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir_all(&dir).unwrap();
        let path = dir.join("f.bin");
        fs::write(&path, b"helloworld").unwrap();
        let file = File::open(&path).unwrap();
        let good = ChunkData {
            crc: steam_adler_hash(b"world"),
            offset: 5,
            cb_original: 5,
            ..Default::default()
        };
        let bad = ChunkData {
            crc: steam_adler_hash(b"xxxxx"),
            ..good.clone()
        };
        let past_end = ChunkData {
            offset: 8,
            ..good.clone()
        };
        assert!(existing_chunk_matches(&file, 10, &good));
        assert!(!existing_chunk_matches(&file, 10, &bad));
        assert!(!existing_chunk_matches(&file, 10, &past_end));
        let manifest = ContentManifest {
            files: vec![FileMapping {
                filename: "f.bin".into(),
                size: 10,
                chunks: vec![good.clone(), bad.clone()],
                ..Default::default()
            }],
            ..Default::default()
        };
        let slots = vec![FileSlot {
            handle: Mutex::new(None),
            remaining: AtomicUsize::new(0),
            size: 10,
            path: path.clone(),
            rel: PathBuf::from(path.file_name().unwrap()),
            mode: 0o644,
            front: GrowFront::new(true),
        }];
        let root = Root::open(&dir, false).unwrap();
        let flags = verify_existing(&manifest, &slots, &[10], &root, 2, &AtomicBool::new(false));
        assert_eq!(flags, vec![vec![true, false]]);
        let cancelled = verify_existing(&manifest, &slots, &[10], &root, 2, &AtomicBool::new(true));
        assert_eq!(cancelled, vec![vec![false, false]]);
        let _ = fs::remove_dir_all(&dir);
    }

    fn zip_stored(payload: &[u8]) -> Vec<u8> {
        let mut zip = Vec::new();
        zip.extend_from_slice(&0x0403_4b50u32.to_le_bytes());
        zip.extend_from_slice(&20u16.to_le_bytes());
        zip.extend_from_slice(&[0u8; 8]);
        zip.extend_from_slice(&0u32.to_le_bytes());
        zip.extend_from_slice(&(payload.len() as u32).to_le_bytes());
        zip.extend_from_slice(&(payload.len() as u32).to_le_bytes());
        zip.extend_from_slice(&1u16.to_le_bytes());
        zip.extend_from_slice(&0u16.to_le_bytes());
        zip.push(b'x');
        zip.extend_from_slice(payload);
        zip
    }

    fn encrypted_chunk(key: &[u8; 32], payload: &[u8]) -> Vec<u8> {
        use crate::steam::crypto::{aes256_cbc_encrypt, aes256_ecb_encrypt_block};
        let iv = [9u8; 16];
        let mut out = aes256_ecb_encrypt_block(key, &iv).unwrap().to_vec();
        out.extend(aes256_cbc_encrypt(key, &iv, &zip_stored(payload)).unwrap());
        out
    }

    fn chunk(data: &[u8], offset: u64) -> ChunkData {
        ChunkData {
            sha: Sha1::digest(data).to_vec(),
            crc: steam_adler_hash(data),
            offset,
            cb_original: data.len() as u32,
            cb_compressed: data.len() as u32 + 64,
        }
    }

    #[test]
    fn queues_each_files_chunks_in_offset_order() {
        let dir = std::env::temp_dir().join(format!(
            "droiddeck_steam_order_{}",
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let key = [5u8; 32];
        let manifest = ContentManifest {
            files: vec![FileMapping {
                filename: "big.pak".into(),
                size: 15,
                chunks: vec![chunk(b"three", 10), chunk(b"first", 0), chunk(b"other", 5)],
                ..Default::default()
            }],
            ..Default::default()
        };
        let steam = FakeSteam::new(|_| true);
        let access = CdnAccess::new(&steam, &|_| {});
        let request = DepotWriteRequest {
            manifest: &manifest,
            depot_key: &key,
            app_id: 10,
            access: &access,
            servers: &[],
            target_dir: &dir,
            ca_bundle_path: "",
            max_workers: 1,
            process_workers: 1,
            skip_symlinks: false,
        };
        let prepared = prepare(&request, &AtomicBool::new(false)).unwrap();
        let offsets: Vec<u64> = prepared
            .chunks
            .iter()
            .map(|c| c.targets[0].offset)
            .collect();
        assert_eq!(offsets, vec![0, 5, 10]);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn writes_in_place_dedupes_chunks_and_resumes_from_disk() {
        let dir = std::env::temp_dir().join(format!(
            "droiddeck_steam_write_{}",
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let key = [3u8; 32];
        let manifest = ContentManifest {
            files: vec![
                FileMapping {
                    filename: "bin".into(),
                    flags: DEPOT_FILE_FLAG_DIRECTORY,
                    ..Default::default()
                },
                FileMapping {
                    filename: "bin/game.exe".into(),
                    size: 10,
                    flags: DEPOT_FILE_FLAG_EXECUTABLE,
                    chunks: vec![chunk(b"hello", 0), chunk(b"world", 5)],
                    ..Default::default()
                },
                FileMapping {
                    filename: "data/copy.bin".into(),
                    size: 5,
                    chunks: vec![chunk(b"world", 0)],
                    ..Default::default()
                },
                FileMapping {
                    filename: "empty.txt".into(),
                    ..Default::default()
                },
            ],
            ..Default::default()
        };
        let steam = FakeSteam::new(|_| true);
        let access = CdnAccess::new(&steam, &|_| {});
        let request = DepotWriteRequest {
            manifest: &manifest,
            depot_key: &key,
            app_id: 10,
            access: &access,
            servers: &[],
            target_dir: &dir,
            ca_bundle_path: "",
            max_workers: 4,
            process_workers: 2,
            skip_symlinks: false,
        };
        let cancel = AtomicBool::new(false);
        let prepared = prepare(&request, &cancel).unwrap();
        assert_eq!(prepared.total, 15);
        assert_eq!(prepared.bytes_verified, 0);
        assert_eq!(prepared.chunks.len(), 2);
        assert_eq!(prepared.chunks[1].targets.len(), 2);
        assert!(dir.join("bin").is_dir());
        assert_eq!(fs::metadata(dir.join("empty.txt")).unwrap().len(), 0);

        let sink = ChunkSink {
            chunks: &prepared.chunks,
            files: &prepared.files,
            depot_key: &key,
            cancel: &cancel,
            done: prepared.chunks.iter().map(|_| AtomicBool::new(false)).collect(),
        };
        let item = |id: u64| FetchItem {
            id,
            urls: vec!["x".into()],
            reserve: 0,
            range: None,
        };
        assert!(matches!(
            sink.process(&item(0), b"garbage-garbage-garbage-garbage!".to_vec()),
            Err(SinkError::Retry(_))
        ));
        // Same size and Adler-32 as "hello" would need a collision; a different body of the right
        // size is enough to show the SHA-1 is checked after the Adler-32 one passes.
        let mut wrong = prepared.chunks.clone();
        wrong[0].crc = steam_adler_hash(b"HELLO");
        let wrong_sink = ChunkSink {
            chunks: &wrong,
            files: &prepared.files,
            depot_key: &key,
            cancel: &cancel,
            done: prepared.chunks.iter().map(|_| AtomicBool::new(false)).collect(),
        };
        assert!(matches!(
            wrong_sink.process(&item(0), encrypted_chunk(&key, b"HELLO")),
            Err(SinkError::Retry(e)) if e.contains("SHA-1")
        ));
        assert_eq!(
            sink.process(&item(1), encrypted_chunk(&key, b"world"))
                .unwrap(),
            10
        );
        assert_eq!(fs::read(dir.join("data/copy.bin")).unwrap(), b"world");
        assert_eq!(
            sink.process(&item(0), encrypted_chunk(&key, b"hello"))
                .unwrap(),
            5
        );
        assert_eq!(fs::read(dir.join("bin/game.exe")).unwrap(), b"helloworld");
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = fs::metadata(dir.join("bin/game.exe"))
                .unwrap()
                .permissions()
                .mode();
            assert_eq!(mode & 0o777, 0o755);
        }
        drop(prepared);

        // A completed depot needs no CDN request when all of its output still matches.
        let complete = write_depot(&request, &cancel, &|_| {}, &|_| {});
        assert!(complete.ok());
        assert_eq!(complete.bytes_verified, 15);

        // A resumed run reads back what is on disk and fetches only what is wrong or missing.
        fs::write(dir.join("bin/game.exe"), b"helloWORLD").unwrap();
        let again = prepare(&request, &cancel).unwrap();
        assert_eq!(again.bytes_verified, 10);
        assert_eq!(again.chunks.len(), 1);
        assert_eq!(
            again.chunks[0].targets,
            vec![Target {
                file_idx: 1,
                offset: 5
            }]
        );
        drop(again);
        fs::remove_file(dir.join("data/copy.bin")).unwrap();
        let missing = prepare(&request, &cancel).unwrap();
        assert_eq!(missing.bytes_verified, 5);
        assert_eq!(missing.chunks.len(), 1);
        assert_eq!(missing.chunks[0].targets.len(), 2);
        drop(missing);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_card_that_refuses_file_modes_does_not_fail_the_write() {
        let path = Path::new("/mnt/media_rw/card/game/boot/idmaplist.idm");
        for errno in [libc::EPERM, libc::EOPNOTSUPP] {
            assert_eq!(
                mode_result(Err(std::io::Error::from_raw_os_error(errno)), path),
                Ok(())
            );
        }
        assert_eq!(mode_result(Ok(()), path), Ok(()));
        for errno in [libc::EIO, libc::EROFS, libc::ENOSPC, libc::EACCES] {
            let err = mode_result(Err(std::io::Error::from_raw_os_error(errno)), path).unwrap_err();
            assert!(err.starts_with("chmod '/mnt/media_rw/card/game/boot/idmaplist.idm': "));
        }
    }

    #[test]
    fn a_directory_record_naming_the_install_folder_is_accepted() {
        let dir = std::env::temp_dir().join(format!("droiddeck_steam_dot_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let key = [5u8; 32];
        let manifest = ContentManifest {
            files: vec![
                FileMapping { filename: ".".into(), flags: DEPOT_FILE_FLAG_DIRECTORY, ..Default::default() },
                FileMapping { filename: "sub".into(), flags: DEPOT_FILE_FLAG_DIRECTORY, ..Default::default() },
            ],
            ..Default::default()
        };
        let steam = FakeSteam::new(|_| true);
        let access = CdnAccess::new(&steam, &|_| {});
        let request = DepotWriteRequest {
            manifest: &manifest,
            depot_key: &key,
            app_id: 10,
            access: &access,
            servers: &[],
            target_dir: &dir,
            ca_bundle_path: "",
            max_workers: 1,
            process_workers: 1,
            skip_symlinks: false,
        };
        assert!(prepare(&request, &AtomicBool::new(false)).is_ok());
        assert!(dir.join("sub").is_dir());
        let _ = fs::remove_dir_all(&dir);
    }

    #[cfg(unix)]
    #[test]
    fn refuses_writes_through_a_symlink_out_of_the_install_folder() {
        let base = std::env::temp_dir().join(format!(
            "droiddeck_steam_escape_{}",
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let dir = base.join("game");
        let outside = base.join("outside");
        fs::create_dir_all(&dir).unwrap();
        fs::create_dir_all(&outside).unwrap();
        std::os::unix::fs::symlink(&outside, dir.join("link")).unwrap();
        std::os::unix::fs::symlink(outside.join("x"), dir.join("dangling")).unwrap();
        let root = Root::open(&dir, false).unwrap();
        assert!(root.make_dirs(Path::new("link/sub")).is_err());
        assert!(root.open_rw(Path::new("link/f.bin"), 0o644).is_err());
        assert!(root.open_rw(Path::new("dangling"), 0o644).is_err());
        assert!(!outside.join("sub").exists() && !outside.join("f.bin").exists() && !outside.join("x").exists());
        assert!(root.open_rw(Path::new("sub/f.bin"), 0o644).is_ok());
        let _ = fs::remove_dir_all(&base);
    }

    const APP: u32 = 10;
    const DEPOT: u32 = 11;
    const KEY: [u8; 32] = [3u8; 32];

    fn part(i: usize) -> Vec<u8> {
        format!("part {i:04}").into_bytes()
    }

    /// One file of `parts` chunks, and what a content host sends for each chunk path.
    fn depot(parts: usize) -> (ContentManifest, Arc<HashMap<String, Vec<u8>>>) {
        let chunks: Vec<ChunkData> = (0..parts).map(|i| chunk(&part(i), i as u64 * 9)).collect();
        let bodies = (0..parts)
            .map(|i| {
                let path = format!("/depot/{DEPOT}/chunk/{}", cdn::hex_encode(&chunks[i].sha));
                (path, encrypted_chunk(&KEY, &part(i)))
            })
            .collect();
        let mut manifest = ContentManifest {
            files: vec![FileMapping {
                filename: "game.pak".into(),
                size: parts as u64 * 9,
                chunks,
                ..Default::default()
            }],
            ..Default::default()
        };
        manifest.metadata.depot_id = DEPOT;
        (manifest, Arc::new(bodies))
    }

    fn open_host(bodies: &Arc<HashMap<String, Vec<u8>>>, signed: impl Fn(&str) -> bool + Send + Sync + 'static) -> ContentHost {
        let bodies = Arc::clone(bodies);
        content_host(move |path, query| {
            if signed(query) {
                bodies.get(path).map_or((404, Vec::new()), |b| (200, b.clone()))
            } else {
                (403, Vec::new())
            }
        })
    }

    struct Ran {
        outcome: DepotWriteOutcome,
        lines: Vec<String>,
        file: Option<Vec<u8>>,
    }

    fn run(name: &str, manifest: &ContentManifest, steam: &FakeSteam, hosts: &[&ContentHost], cancel: &AtomicBool) -> Ran {
        let dir = std::env::temp_dir().join(format!("droiddeck_steam_{name}_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let lines = Mutex::new(Vec::new());
        let log = |l: &str| lines.lock().unwrap().push(l.to_string());
        let access = CdnAccess::new(steam, &log);
        let servers: Vec<_> = hosts.iter().map(|h| h.server()).collect();
        let request = DepotWriteRequest {
            manifest,
            depot_key: &KEY,
            app_id: APP,
            access: &access,
            servers: &servers,
            target_dir: &dir,
            ca_bundle_path: "",
            max_workers: 4,
            process_workers: 2,
            skip_symlinks: false,
        };
        let outcome = write_depot(&request, cancel, &|_| {}, &log);
        let file = fs::read(dir.join("game.pak")).ok();
        let _ = fs::remove_dir_all(&dir);
        let lines = lines.into_inner().unwrap();
        assert!(lines.iter().all(|l| !l.contains("secret")), "{lines:?}");
        assert!(outcome.error.as_ref().is_none_or(|e| !e.contains("secret")), "{outcome:?}");
        Ran { outcome, lines, file }
    }

    fn whole(parts: usize) -> Option<Vec<u8>> {
        Some((0..parts).flat_map(part).collect())
    }

    #[test]
    fn a_host_that_wants_a_token_gets_one_and_the_depot_completes() {
        let (manifest, bodies) = depot(40);
        let host = open_host(&bodies, |query| query == "t=secret1");
        let steam = FakeSteam::new(|_| true);
        let ran = run("token", &manifest, &steam, &[&host], &AtomicBool::new(false));
        assert!(ran.outcome.ok(), "{:?} {:?}", ran.outcome, ran.lines);
        assert_eq!(ran.file, whole(40));
        assert_eq!(*steam.asked.lock().unwrap(), [(APP, DEPOT, host.host.clone())]);
        let asked = format!("cdn-refused host={} type=CDN depot=11 status=403 signed=no next=ask-steam", host.host);
        assert_eq!(ran.lines.iter().filter(|l| **l == asked).count(), 1, "{:?}", ran.lines);
    }

    #[test]
    fn a_token_that_runs_out_during_the_download_is_replaced() {
        let (manifest, bodies) = depot(120);
        // Every token is good for 400 ms from its first use, whatever Steam said.
        let first_use: Mutex<HashMap<String, std::time::Instant>> = Mutex::new(HashMap::new());
        let host = open_host(&bodies, move |query| {
            std::thread::sleep(Duration::from_millis(25));
            let mut seen = first_use.lock().unwrap();
            query.starts_with("t=")
                && seen.entry(query.to_string()).or_insert_with(std::time::Instant::now).elapsed()
                    < Duration::from_millis(400)
        });
        for life in [None, Some(Duration::from_millis(400))] {
            let mut steam = FakeSteam::new(|_| true);
            steam.life = life;
            steam.issued.store(if life.is_some() { 1000 } else { 0 }, Ordering::SeqCst);
            let ran = run("expiry", &manifest, &steam, &[&host], &AtomicBool::new(false));
            assert!(ran.outcome.ok(), "{:?} {:?}", ran.outcome, ran.lines);
            assert_eq!(ran.file, whole(120));
            assert!(steam.asked.lock().unwrap().len() > 1);
        }
    }

    #[test]
    fn a_host_that_always_refuses_is_left_out_and_another_serves_the_depot() {
        let (manifest, bodies) = depot(40);
        let refusing = open_host(&bodies, |_| false);
        let no_token = open_host(&bodies, |_| false);
        let good = open_host(&bodies, |query| query.is_empty());
        let mut steam = FakeSteam::new(|_| true);
        let ran = run("one", &manifest, &steam, &[&refusing, &good], &AtomicBool::new(false));
        assert!(ran.outcome.ok(), "{:?} {:?}", ran.outcome, ran.lines);
        assert_eq!(ran.file, whole(40));
        let dropped = format!("cdn-dropped host={} type=CDN depot=11 reason=refused-while-signed status=403", refusing.host);
        assert!(ran.lines.contains(&dropped), "{:?}", ran.lines);
        // At most a full set of requests unsigned and one signed.
        assert!(refusing.hits() <= 12, "{}", refusing.hits());

        steam.grants = |_| false;
        let ran = run("none", &manifest, &steam, &[&no_token, &good], &AtomicBool::new(false));
        assert!(ran.outcome.ok(), "{:?} {:?}", ran.outcome, ran.lines);
        assert!(ran.lines.iter().any(|l| l.contains("reason=steam-refused-access eresult=15 AccessDenied")), "{:?}", ran.lines);
    }

    #[test]
    fn servers_past_the_first_set_are_tried_before_giving_up() {
        let (manifest, bodies) = depot(30);
        let refusing: Vec<ContentHost> = (0..cdn::MAX_CDN_HOSTS).map(|_| open_host(&bodies, |_| false)).collect();
        let good = open_host(&bodies, |query| query.is_empty());
        let hosts: Vec<&ContentHost> = refusing.iter().chain([&good]).collect();
        let steam = FakeSteam::new(|_| true);
        let ran = run("reserve", &manifest, &steam, &hosts, &AtomicBool::new(false));
        assert!(ran.outcome.ok(), "{:?} {:?}", ran.outcome, ran.lines);
        assert_eq!(ran.file, whole(30));
    }

    #[test]
    fn a_depot_every_host_refuses_fails_and_says_so() {
        let (manifest, bodies) = depot(40);
        let hosts = [open_host(&bodies, |_| false), open_host(&bodies, |_| false)];
        let steam = FakeSteam::new(|_| true);
        let ran = run("all", &manifest, &steam, &[&hosts[0], &hosts[1]], &AtomicBool::new(false));
        assert_eq!(
            ran.outcome.error.as_deref(),
            Some("Steam's download servers refused these files (HTTP 403). Servers tried: 2 (refused even with access from Steam: 2)")
        );
        assert!(!ran.outcome.cancelled);
    }

    #[test]
    fn a_cancel_while_steam_is_asked_for_a_token_stops_the_download() {
        let (manifest, bodies) = depot(40);
        let host = open_host(&bodies, |_| false);
        let mut steam = FakeSteam::new(|_| true);
        steam.hangs = true;
        let cancel = AtomicBool::new(false);
        let started = std::time::Instant::now();
        let ran = std::thread::scope(|scope| {
            scope.spawn(|| {
                while steam.asked.lock().unwrap().is_empty() {
                    std::thread::sleep(Duration::from_millis(5));
                }
                cancel.store(true, Ordering::Relaxed);
            });
            run("cancel", &manifest, &steam, &[&host], &cancel)
        });
        assert!(ran.outcome.cancelled, "{:?}", ran.outcome);
        assert_eq!(ran.outcome.error, None);
        assert!(started.elapsed() < Duration::from_secs(3), "{:?}", started.elapsed());
    }

    #[test]
    fn a_download_that_finishes_elsewhere_does_not_wait_for_a_token() {
        let (manifest, bodies) = depot(40);
        let host = open_host(&bodies, |_| false);
        let good = open_host(&bodies, |query| query.is_empty());
        let mut steam = FakeSteam::new(|_| true);
        steam.hangs = true;
        let started = std::time::Instant::now();
        let ran = run("elsewhere", &manifest, &steam, &[&host, &good], &AtomicBool::new(false));
        assert!(ran.outcome.ok(), "{:?} {:?}", ran.outcome, ran.lines);
        assert!(started.elapsed() < Duration::from_secs(3), "{:?}", started.elapsed());
    }

    #[test]
    fn one_object_every_host_refuses_does_not_take_the_hosts_from_another_depot() {
        let (broken, bodies) = depot(40);
        let (mut other, _) = depot(40);
        other.metadata.depot_id = DEPOT + 1;
        let bad = format!("/depot/{DEPOT}/chunk/{}", cdn::hex_encode(&broken.files[0].chunks[7].sha));
        let hosts: Vec<ContentHost> = (0..3)
            .map(|_| {
                let (bodies, bad) = (Arc::clone(&bodies), bad.clone());
                let other_depot = format!("/depot/{}/", DEPOT + 1);
                content_host(move |path, _| {
                    let known = path.replace(&other_depot, &format!("/depot/{DEPOT}/"));
                    match bodies.get(&known) {
                        Some(body) if path != bad => (200, body.clone()),
                        _ => (403, Vec::new()),
                    }
                })
            })
            .collect();
        let servers: Vec<_> = hosts.iter().map(|h| h.server()).collect();
        let steam = FakeSteam::new(|_| true);
        let access = CdnAccess::new(&steam, &|_| {});
        let dir = std::env::temp_dir().join(format!("droiddeck_steam_badobj_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let cancel = AtomicBool::new(false);
        let write = |manifest: &ContentManifest| {
            let request = DepotWriteRequest {
                manifest,
                depot_key: &KEY,
                app_id: APP,
                access: &access,
                servers: &servers,
                target_dir: &dir.join(manifest.metadata.depot_id.to_string()),
                ca_bundle_path: "",
                max_workers: 4,
                process_workers: 2,
                skip_symlinks: false,
            };
            write_depot(&request, &cancel, &|_| {}, &|_| {})
        };
        let refused = write(&broken);
        assert!(refused.error.as_deref().is_some_and(|e| e.contains("Servers tried: 3")), "{refused:?}");
        let served = write(&other);
        let file = fs::read(dir.join((DEPOT + 1).to_string()).join("game.pak")).ok();
        let _ = fs::remove_dir_all(&dir);
        assert!(served.ok(), "{served:?}");
        assert_eq!(file, whole(40));
    }
}
