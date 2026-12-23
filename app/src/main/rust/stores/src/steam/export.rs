//! One `nativeExport` run: download an owned app's depots for a chosen OS and branch straight into a
//! folder, for a port that reads the game's files from there (CyPort runs Cyberpunk 2077's macOS
//! build). Nothing is registered with the Steam client: no app manifest, no library index, no shared
//! depots. A resume journal keyed by the target folder lets a stopped export pick up where it was.
//!
//! Shared storage can't hold symlinks, which macOS `.app` bundles use for their frameworks, so the
//! writer leaves them out and [`materialize_links`] writes each one as a copy of what it points to.

use crate::steam::depot_config::DepotConfigStore;
use crate::steam::depot_downloader::{download_prepared_with, prepare_depot_on_branch, DepotError, PreparedDepot};
use crate::steam::install::{build_plan_for, Events, DEFAULT_MAX_WORKERS, PHASE_DOWNLOADING, PHASE_PREPARING};
use serde_json::{json, Value};
use std::collections::BTreeSet;
use std::fs;
use std::io;
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};

pub const PHASE_LINKS: &str = "links";

pub struct ExportRequest {
    pub app_id: u32,
    pub language: String,
    pub os: String,
    pub branch: String,
    pub target_dir: PathBuf,
    pub journal_dir: PathBuf,
    pub ca_bundle_path: String,
    pub max_workers: usize,
    pub process_workers: usize,
}

fn fail(error: impl Into<String>) -> Value {
    json!({"ok": false, "error": error.into()})
}

fn journal_for(root: &Path, app_id: u32, os: &str, branch: &str, target: &Path) -> PathBuf {
    let key = format!("{os}|{branch}|{}", target.display());
    root.join(format!("export-{app_id}")).join(format!("{:08x}", crc32fast::hash(key.as_bytes())))
}

static BUSY: std::sync::Mutex<Vec<PathBuf>> = std::sync::Mutex::new(Vec::new());

// Held from before the journal is claimed until the export returns, keyed by the folder's canonical path. Folders
// that contain one another count as the same destination.
struct DestinationLock(PathBuf);

impl DestinationLock {
    fn take(target: &Path) -> Option<Self> {
        let key = target.canonicalize().unwrap_or_else(|_| target.to_path_buf());
        let mut busy = BUSY.lock().unwrap_or_else(|e| e.into_inner());
        // A folder inside another export's folder (or around it) is the same files.
        if busy.iter().any(|p| p.starts_with(&key) || key.starts_with(p)) {
            return None;
        }
        busy.push(key.clone());
        Some(DestinationLock(key))
    }
}

impl Drop for DestinationLock {
    fn drop(&mut self) {
        let mut busy = BUSY.lock().unwrap_or_else(|e| e.into_inner());
        busy.retain(|p| p != &self.0);
    }
}

// An export stops when the last owner's journal can't be dropped or the new owner can't be recorded: either would let
// a stale journal vouch for files another build replaced.
fn claim_target(root: &Path, app_id: u32, target: &Path, journal: &Path) -> io::Result<()> {
    let owner = root
        .join(format!("export-{app_id}"))
        .join(format!("owner-{:08x}", crc32fast::hash(target.display().to_string().as_bytes())));
    if let Ok(previous) = fs::read_to_string(&owner) {
        let previous = PathBuf::from(previous.trim());
        if previous != journal && previous.starts_with(root) {
            match fs::symlink_metadata(&previous) {
                Ok(m) if m.is_dir() => fs::remove_dir_all(&previous)?,
                Ok(_) => fs::remove_file(&previous)?,
                Err(e) if e.kind() == io::ErrorKind::NotFound => {}
                Err(e) => return Err(e),
            }
        }
    }
    if let Some(dir) = owner.parent() {
        fs::create_dir_all(dir)?;
    }
    fs::write(&owner, journal.display().to_string())
}

// Whether [path] (or, when it doesn't exist yet, its nearest existing ancestor) resolves inside [root], links followed.
fn confined(root: &Path, path: &Path) -> bool {
    let Ok(root) = root.canonicalize() else { return false };
    let mut at = path;
    loop {
        if fs::symlink_metadata(at).is_ok() {
            return at.canonicalize().map(|c| c.starts_with(&root)).unwrap_or(false);
        }
        match at.parent() {
            Some(parent) => at = parent,
            None => return false,
        }
    }
}

pub fn run(session: &crate::steam::session::Session, req: &ExportRequest, cancel: &AtomicBool, events: &dyn Events) -> Value {
    let log = |line: &str| crate::steam::log(line);
    let cancelled = || cancel.load(Ordering::Relaxed);
    events.progress(0, 0, PHASE_PREPARING);
    let plan = match build_plan_for(session, req.app_id, &req.language, &req.os, &req.branch, true) {
        Ok(plan) => plan,
        Err(err) => return fail(err),
    };
    if let Err(err) = fs::create_dir_all(&req.target_dir) {
        return fail(format!("target: {err}"));
    }
    let Some(all_servers) = session.cdn_servers() else {
        return fail("CDN server request failed");
    };
    let servers: Vec<_> = all_servers
        .iter()
        .filter(|s| s.allowed_app_ids.is_empty() || s.allowed_app_ids.contains(&req.app_id))
        .cloned()
        .collect();
    // One export writes into a folder at a time; two at once could interleave a file's chunks.
    let _busy = match DestinationLock::take(&req.target_dir) {
        Some(lock) => lock,
        None => return fail("another download is writing to this folder".to_string()),
    };
    let journal_path = journal_for(&req.journal_dir, req.app_id, &req.os, &req.branch, &req.target_dir);
    // One journal vouches for a folder at a time: another build written into it (a different branch or OS) makes the
    // last one's records describe files that are no longer there, so that journal goes.
    if let Err(err) = claim_target(&req.journal_dir, req.app_id, &req.target_dir, &journal_path) {
        return fail(format!("journal: {err}"));
    }
    let mut journal = DepotConfigStore::load(journal_path, plan.build_id);
    log(&format!(
        "export app={} os={} branch={} build={} depots={} to {}",
        req.app_id, req.os, req.branch, plan.build_id, plan.depots.len(), req.target_dir.display()
    ));

    let mut prepared: Vec<PreparedDepot> = Vec::new();
    for depot in &plan.depots {
        match prepare_depot_on_branch(
            session, &servers, Some(&journal), &req.ca_bundle_path, req.app_id, depot.depot_id, depot.manifest_id, &req.branch, cancel,
        ) {
            Ok(p) => prepared.push(p),
            Err(DepotError::AccessDenied(id)) if depot.dlc_app_id != 0 => log(&format!("skipping DLC depot {id}: access denied")),
            Err(err) => return fail(err.message()),
        }
        if cancelled() {
            return fail("cancelled");
        }
    }
    let total: u64 = prepared.iter().map(|p| crate::steam::depot_writer::depot_total_bytes(&p.manifest)).sum();
    let base = AtomicU64::new(0);
    events.progress(0, total, PHASE_DOWNLOADING);
    let workers = if req.max_workers == 0 { DEFAULT_MAX_WORKERS } else { req.max_workers };
    let process = if req.process_workers == 0 { crate::steam::install::default_process_workers() } else { req.process_workers };
    let last = std::sync::Mutex::new(std::time::Instant::now());
    for depot in &prepared {
        let bytes = crate::steam::depot_writer::depot_total_bytes(&depot.manifest);
        if cancelled() {
            return fail("cancelled");
        }
        // An export destination can be moved or changed while the job is stopped. The writer
        // reuses verified chunks, so journal completion cannot hide missing files.
        let outcome = download_prepared_with(
            depot, &servers, &req.target_dir, &req.ca_bundle_path, workers, process, true, cancel,
            &|done| {
                let mut at = last.lock().expect("progress poisoned");
                if at.elapsed().as_millis() >= 250 {
                    *at = std::time::Instant::now();
                    events.progress(base.load(Ordering::Relaxed) + done, total, PHASE_DOWNLOADING);
                }
            },
            &log,
        );
        if outcome.cancelled {
            return fail("cancelled");
        }
        if let Some(err) = outcome.error {
            return fail(format!("depot {}: {err}", depot.depot_id));
        }
        base.fetch_add(bytes, Ordering::Relaxed);
        events.progress(base.load(Ordering::Relaxed), total, PHASE_DOWNLOADING);
    }

    events.progress(total, total, PHASE_LINKS);
    let links: Vec<(String, String)> = prepared
        .iter()
        .flat_map(|p| p.manifest.files.iter())
        .filter(|f| !f.linktarget.is_empty())
        .map(|f| (f.filename.replace('\\', "/"), f.linktarget.clone()))
        .collect();
    let materialized = match materialize_links_with_paths(&req.target_dir, &links, cancel) {
        Ok(result) => result,
        // The journal and verified chunks can be reused when retrying the links.
        Err(err) if cancelled() => {
            log(&format!("export: links stopped: {err}"));
            return fail("cancelled");
        }
        Err(err) => return fail(format!("links: {err}")),
    };
    if materialized.skipped > 0 {
        log(&format!("export: {} link(s) point outside the game or nowhere; left out", materialized.skipped));
    }
    let mut written = collect_manifest_paths(&prepared);
    written.extend(materialized.written);
    let files: Vec<String> = written.into_iter().collect();
    journal.discard();
    json!({
        "ok": true,
        "path": req.target_dir.display().to_string(),
        "bytes": total,
        "buildId": plan.build_id,
        "linksCopied": materialized.copied,
        "linksSkipped": materialized.skipped,
        "files": files,
    })
}

fn normalize_rel(raw: &str) -> Option<String> {
    let rel = raw.replace('\\', "/");
    if !crate::steam::depot_writer::path_is_safe(&rel) {
        return None;
    }
    let parts: Vec<String> = Path::new(&rel)
        .components()
        .filter_map(|c| match c {
            Component::Normal(s) => Some(s.to_string_lossy().into_owned()),
            _ => None,
        })
        .collect();
    if parts.is_empty() {
        None
    } else {
        Some(parts.join("/"))
    }
}

fn collect_manifest_paths(prepared: &[PreparedDepot]) -> BTreeSet<String> {
    let mut out = BTreeSet::new();
    for depot in prepared {
        for file in &depot.manifest.files {
            if !file.linktarget.is_empty() {
                continue;
            }
            if let Some(rel) = normalize_rel(&file.filename) {
                out.insert(rel);
            }
        }
    }
    out
}

/// Where a link inside `root` at `link` (relative) pointing at `target` resolves, still relative to
/// `root`; None when it would leave `root` or is absolute.
pub fn resolve_link(link: &str, target: &str) -> Option<PathBuf> {
    if target.starts_with('/') {
        return None;
    }
    let mut out: Vec<String> = Path::new(link).parent().map(|p| p.components().filter_map(|c| match c {
        Component::Normal(s) => Some(s.to_string_lossy().into_owned()),
        _ => None,
    }).collect()).unwrap_or_default();
    for part in target.replace('\\', "/").split('/') {
        match part {
            "" | "." => {}
            ".." => {
                out.pop()?;
            }
            other => out.push(other.to_string()),
        }
    }
    Some(out.iter().collect())
}

fn cancelled_error() -> io::Error {
    io::Error::new(io::ErrorKind::Interrupted, "cancelled")
}

fn copy_tree(from: &Path, to: &Path, rel: &Path, written: &mut Vec<String>, cancel: &AtomicBool) -> io::Result<()> {
    if cancel.load(Ordering::Relaxed) {
        return Err(cancelled_error());
    }
    if from.is_dir() {
        fs::create_dir_all(to)?;
        if let Some(norm) = normalize_rel(&rel.to_string_lossy()) {
            written.push(norm);
        }
        for entry in fs::read_dir(from)? {
            let entry = entry?;
            // A link inside what is copied could lead out of the export; the depot's own links are written separately.
            if entry.file_type()?.is_symlink() {
                continue;
            }
            copy_tree(
                &entry.path(),
                &to.join(entry.file_name()),
                &rel.join(entry.file_name()),
                written,
                cancel,
            )?;
        }
        Ok(())
    } else {
        if let Some(parent) = to.parent() {
            fs::create_dir_all(parent)?;
        }
        let mut input = fs::File::open(from)?;
        let mut output = fs::File::create(to)?;
        let mut buf = vec![0u8; 1 << 20];
        loop {
            if cancel.load(Ordering::Relaxed) {
                return Err(cancelled_error());
            }
            let n = io::Read::read(&mut input, &mut buf)?;
            if n == 0 {
                break;
            }
            io::Write::write_all(&mut output, &buf[..n])?;
        }
        if let Some(norm) = normalize_rel(&rel.to_string_lossy()) {
            written.push(norm);
        }
        Ok(())
    }
}

pub struct MaterializedLinks {
    pub copied: usize,
    pub skipped: usize,
    pub written: BTreeSet<String>,
}

/// Writes each link as a copy of what it points to. A link may point at another link (macOS frameworks:
/// `Foo -> Versions/Current/Foo`, `Current -> A`), so passes repeat until none makes progress. Every link's copy is
/// written afresh into a temporary sibling and then renamed over the old one, so a second export into the same folder
/// (another branch) never keeps a stale copy and a stopped one leaves nothing half-written in a link's place. A link
/// whose target contains the link itself (`alias -> .`) can't be copied finitely and is left out. Returns the links
/// copied and those left out (outside the folder, nowhere, or self-containing); an I/O error or cancellation stops it.
pub fn materialize_links(root: &Path, links: &[(String, String)], cancel: &AtomicBool) -> io::Result<(usize, usize)> {
    let result = materialize_links_with_paths(root, links, cancel)?;
    Ok((result.copied, result.skipped))
}

pub fn materialize_links_with_paths(root: &Path, links: &[(String, String)], cancel: &AtomicBool) -> io::Result<MaterializedLinks> {
    let mut pending: Vec<(&str, PathBuf)> = Vec::new();
    let mut skipped = 0;
    for (link, target) in links {
        match resolve_link(link, target) {
            Some(rel) if crate::steam::depot_writer::path_is_safe(link) && !Path::new(link).starts_with(&rel) => pending.push((link, rel)),
            _ => skipped += 1,
        }
    }
    // A link is copied only once every link inside what it points at has been, so chains resolve to final bytes.
    let mut done: std::collections::HashSet<String> = std::collections::HashSet::new();
    let mut written: BTreeSet<String> = BTreeSet::new();
    let mut copied = 0;
    loop {
        if cancel.load(Ordering::Relaxed) {
            return Err(cancelled_error());
        }
        let before = pending.len();
        let mut i = 0;
        while i < pending.len() {
            let (link, rel) = (pending[i].0, pending[i].1.clone());
            let waits = pending.iter().any(|(other, _)| *other != link && Path::new(other).starts_with(&rel) && !done.contains(*other))
                || pending.iter().any(|(other, _)| *other != link && rel.starts_with(other) && !done.contains(*other));
            let source = root.join(&rel);
            if waits || !source.exists() {
                i += 1;
                continue;
            }
            let dest = root.join(link);
            // A folder inside the export that is itself a link out of it must not carry a copy (or a removal) outside.
            let parent = dest.parent().unwrap_or(root);
            if !confined(root, &source) || !confined(root, parent) {
                pending.remove(i);
                skipped += 1;
                continue;
            }
            // A staging name nothing in the depot has: never delete a path this pass didn't create.
            let base = dest.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
            let temp = (0u32..)
                .map(|n| dest.with_file_name(format!(".{base}.dd-link-{}-{n}", std::process::id())))
                .find(|p| fs::symlink_metadata(p).is_err())
                .expect("a free staging name");
            let mut link_written = Vec::new();
            if let Err(e) = copy_tree(&source, &temp, Path::new(link), &mut link_written, cancel) {
                let _ = fs::remove_dir_all(&temp);
                let _ = fs::remove_file(&temp);
                return Err(e);
            }
            // Whatever is there (a folder, a file, a link) makes way, so a link that became a folder replaces a file.
            let replaced = match fs::symlink_metadata(&dest) {
                Ok(m) if m.is_dir() => fs::remove_dir_all(&dest),
                Ok(_) => fs::remove_file(&dest),
                Err(_) => Ok(()),
            };
            if let Err(e) = replaced.and_then(|_| fs::rename(&temp, &dest)) {
                let _ = fs::remove_dir_all(&temp);
                let _ = fs::remove_file(&temp);
                return Err(e);
            }
            written.extend(link_written);
            done.insert(link.to_string());
            copied += 1;
            pending.remove(i);
        }
        if pending.is_empty() || pending.len() == before {
            break;
        }
    }
    if cancel.load(Ordering::Relaxed) {
        return Err(cancelled_error());
    }
    // A link that couldn't be written now (its target is gone) must not leave an earlier export's copy behind.
    for (link, _) in &pending {
        if cancel.load(Ordering::Relaxed) {
            return Err(cancelled_error());
        }
        let dest = root.join(link);
        if !confined(root, dest.parent().unwrap_or(root)) {
            continue;
        }
        if dest.is_dir() && !fs::symlink_metadata(&dest).map(|m| m.file_type().is_symlink()).unwrap_or(false) {
            fs::remove_dir_all(&dest)?;
        } else if fs::symlink_metadata(&dest).is_ok() {
            fs::remove_file(&dest)?;
        }
    }
    if cancel.load(Ordering::Relaxed) {
        return Err(cancelled_error());
    }
    skipped += pending.len();
    Ok(MaterializedLinks { copied, skipped, written })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resolves_links_inside_the_folder_only() {
        assert_eq!(resolve_link("A.app/Contents/Frameworks/F.framework/F", "Versions/Current/F"),
            Some(PathBuf::from("A.app/Contents/Frameworks/F.framework/Versions/Current/F")));
        assert_eq!(resolve_link("a/b/c", "../d"), Some(PathBuf::from("a/d")));
        assert_eq!(resolve_link("a", "../../etc/passwd"), None);
        assert_eq!(resolve_link("a", "/etc/passwd"), None);
    }

    #[test]
    fn writes_framework_links_as_copies_through_chained_links() {
        let root = std::env::temp_dir().join(format!("dd-export-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let fw = root.join("G.app/Contents/Frameworks/F.framework");
        fs::create_dir_all(fw.join("Versions/A/Resources")).unwrap();
        fs::write(fw.join("Versions/A/F"), b"binary").unwrap();
        fs::write(fw.join("Versions/A/Resources/info.plist"), b"plist").unwrap();
        let base = "G.app/Contents/Frameworks/F.framework";
        let links = vec![
            (format!("{base}/F"), "Versions/Current/F".to_string()),
            (format!("{base}/Resources"), "Versions/Current/Resources".to_string()),
            (format!("{base}/Versions/Current"), "A".to_string()),
            (format!("{base}/Evil"), "../../../../../outside".to_string()),
        ];
        let (copied, skipped) = materialize_links(&root, &links, &AtomicBool::new(false)).unwrap();
        assert_eq!((copied, skipped), (3, 1));
        assert_eq!(fs::read(fw.join("F")).unwrap(), b"binary");
        assert_eq!(fs::read(fw.join("Resources/info.plist")).unwrap(), b"plist");
        assert!(fw.join("Versions/Current/F").is_file());
        assert!(!fs::symlink_metadata(fw.join("F")).unwrap().file_type().is_symlink());
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn refuses_self_containing_links_and_refreshes_old_copies() {
        let root = std::env::temp_dir().join(format!("dd-export2-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(root.join("v/A")).unwrap();
        fs::write(root.join("v/A/bin"), b"new").unwrap();
        fs::create_dir_all(root.join("v/Current")).unwrap();
        fs::write(root.join("v/Current/bin"), b"old").unwrap();
        let links = vec![("v/Current".to_string(), "A".to_string()), ("alias".to_string(), ".".to_string())];
        let (copied, skipped) = materialize_links(&root, &links, &AtomicBool::new(false)).unwrap();
        assert_eq!((copied, skipped), (1, 1));
        assert_eq!(fs::read(root.join("v/Current/bin")).unwrap(), b"new");
        assert!(!root.join("alias").exists());
        assert!(materialize_links(&root, &links, &AtomicBool::new(true)).is_err());
        assert!(materialize_links(&root, &[("x".to_string(), "missing".to_string())], &AtomicBool::new(true)).is_err());
        // A link whose new target is missing drops the copy an earlier export left.
        fs::write(root.join("F"), b"stale").unwrap();
        let (copied, skipped) = materialize_links(&root, &[("F".to_string(), "B".to_string())], &AtomicBool::new(false)).unwrap();
        assert_eq!((copied, skipped), (0, 1));
        assert!(!root.join("F").exists());
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn never_writes_through_a_folder_that_links_out() {
        let base = std::env::temp_dir().join(format!("dd-export3-{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        let (root, outside) = (base.join("T"), base.join("outside"));
        fs::create_dir_all(&root).unwrap();
        fs::create_dir_all(&outside).unwrap();
        fs::write(root.join("payload"), b"p").unwrap();
        fs::write(outside.join("alias"), b"keep").unwrap();
        std::os::unix::fs::symlink(&outside, root.join("data")).unwrap();
        let links = vec![("data/alias".to_string(), "../payload".to_string()), ("data/gone".to_string(), "../missing".to_string())];
        let (copied, skipped) = materialize_links(&root, &links, &AtomicBool::new(false)).unwrap();
        assert_eq!((copied, skipped), (0, 2));
        assert_eq!(fs::read(outside.join("alias")).unwrap(), b"keep");
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn a_folder_link_replaces_a_file_and_skips_links_inside() {
        let base = std::env::temp_dir().join(format!("dd-export5-{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        let (root, outside) = (base.join("T"), base.join("outside"));
        fs::create_dir_all(root.join("A")).unwrap();
        fs::create_dir_all(&outside).unwrap();
        fs::write(root.join("A/bin"), b"a").unwrap();
        fs::write(outside.join("secret"), b"s").unwrap();
        std::os::unix::fs::symlink(&outside, root.join("A/private")).unwrap();
        fs::write(root.join("F"), b"old file").unwrap();
        let (copied, _) = materialize_links(&root, &[("F".to_string(), "A".to_string())], &AtomicBool::new(false)).unwrap();
        assert_eq!(copied, 1);
        assert_eq!(fs::read(root.join("F/bin")).unwrap(), b"a");
        assert!(!root.join("F/private").exists());
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn one_export_at_a_time_per_folder() {
        let dir = std::env::temp_dir().join(format!("dd-export6-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let first = DestinationLock::take(&dir).unwrap();
        assert!(DestinationLock::take(&dir).is_none());
        assert!(DestinationLock::take(&dir.join(".")).is_none());
        fs::create_dir_all(dir.join("sub")).unwrap();
        assert!(DestinationLock::take(&dir.join("sub")).is_none());
        let sibling = std::env::temp_dir().join(format!("dd-export6b-{}", std::process::id()));
        fs::create_dir_all(&sibling).unwrap();
        assert!(DestinationLock::take(&sibling).is_some());
        let _ = fs::remove_dir_all(&sibling);
        drop(first);
        assert!(DestinationLock::take(&dir).is_some());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn another_build_into_the_same_folder_drops_the_last_journal() {
        let base = std::env::temp_dir().join(format!("dd-export4-{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        let target = base.join("game");
        let a = journal_for(&base, 7, "macos", "a", &target);
        let b = journal_for(&base, 7, "macos", "b", &target);
        fs::create_dir_all(a.parent().unwrap()).unwrap();
        fs::write(&a, b"{}").unwrap();
        claim_target(&base, 7, &target, &a).unwrap();
        assert!(a.exists());
        claim_target(&base, 7, &target, &b).unwrap();
        assert!(!a.exists());
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn materialized_links_report_only_written_paths() {
        let root = std::env::temp_dir().join(format!("dd-export7-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(root.join("A/sub")).unwrap();
        fs::write(root.join("A/sub/bin"), b"a").unwrap();
        fs::create_dir_all(root.join("untouched")).unwrap();
        fs::write(root.join("untouched/half"), b"x").unwrap();
        let links = vec![
            ("CopyDir".to_string(), "A".to_string()),
            ("Skipped".to_string(), "missing".to_string()),
        ];
        let result = materialize_links_with_paths(&root, &links, &AtomicBool::new(false)).unwrap();
        assert_eq!((result.copied, result.skipped), (1, 1));
        assert!(result.written.contains("CopyDir"));
        assert!(result.written.contains("CopyDir/sub"));
        assert!(result.written.contains("CopyDir/sub/bin"));
        assert!(!result.written.contains("Skipped"));
        assert!(!result.written.contains("untouched"));
        assert!(!result.written.contains("untouched/half"));
        let _ = fs::remove_dir_all(&root);
    }
}
