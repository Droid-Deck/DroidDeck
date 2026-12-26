//! One depot from key to files: depot decryption key, manifest request code, the manifest (from
//! the journal when a cancelled run already fetched it), filename decryption, then the writer.

use crate::steam::cdn;
use crate::steam::content_manifest::ContentManifest;
use crate::steam::depot_config::DepotConfigStore;
use crate::steam::depot_writer::{write_depot, DepotWriteOutcome, DepotWriteRequest};
use crate::steam::host_access::CdnAccess;
use crate::steam::pb::ccontentserverdirectory::CContentServerDirectoryServerInfo;
use crate::steam::session::{CodeResolution, KeyResolution, Session};
use std::path::Path;
use std::sync::atomic::AtomicBool;

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum DepotError {
    Cancelled,
    AccessDenied(u32),
    Failed(String),
}

impl DepotError {
    pub fn message(&self) -> String {
        match self {
            DepotError::Cancelled => "cancelled".to_string(),
            DepotError::AccessDenied(depot) => format!("access_denied: depot {depot}"),
            DepotError::Failed(msg) => msg.clone(),
        }
    }
}

pub struct PreparedDepot {
    /// The app the key, request code and content access are asked for.
    pub app_id: u32,
    pub depot_id: u32,
    pub manifest_id: u64,
    pub key: Vec<u8>,
    pub manifest: ContentManifest,
}

impl Drop for PreparedDepot {
    fn drop(&mut self) {
        zeroize::Zeroize::zeroize(&mut self.key);
    }
}

/// Resolves the key and the manifest of `depot_id` (owned by `app_id`, the app the key and
/// request code are asked for).
#[allow(clippy::too_many_arguments)]
pub fn prepare_depot(
    session: &Session,
    access: &CdnAccess<'_>,
    servers: &[CContentServerDirectoryServerInfo],
    journal: Option<&DepotConfigStore>,
    ca_bundle_path: &str,
    app_id: u32,
    depot_id: u32,
    manifest_id: u64,
    cancel: &AtomicBool,
    log: &(dyn Fn(&str) + Sync),
) -> Result<PreparedDepot, DepotError> {
    prepare_depot_on_branch(session, access, servers, journal, ca_bundle_path, app_id, depot_id, manifest_id, "public", cancel, log)
}

/// [`prepare_depot`] for a manifest of another unencrypted branch: its request code is asked for that branch.
#[allow(clippy::too_many_arguments)]
pub fn prepare_depot_on_branch(
    session: &Session,
    access: &CdnAccess<'_>,
    servers: &[CContentServerDirectoryServerInfo],
    journal: Option<&DepotConfigStore>,
    ca_bundle_path: &str,
    app_id: u32,
    depot_id: u32,
    manifest_id: u64,
    branch: &str,
    cancel: &AtomicBool,
    log: &(dyn Fn(&str) + Sync),
) -> Result<PreparedDepot, DepotError> {
    let key = match session.depot_key(app_id, depot_id, cancel) {
        KeyResolution::Granted(key) => key,
        KeyResolution::AccessDenied => return Err(DepotError::AccessDenied(depot_id)),
        KeyResolution::Cancelled => return Err(DepotError::Cancelled),
        KeyResolution::Unavailable => {
            return Err(DepotError::Failed(format!(
                "depot key unavailable for depot {depot_id}"
            )))
        }
    };
    let raw = match journal.and_then(|j| j.read_cached_manifest(depot_id, manifest_id)) {
        Some(raw) => raw,
        None => {
            let servers = cdn::usable_servers(servers);
            let code = match session.manifest_code_on_branch(app_id, depot_id, manifest_id, branch, cancel) {
                CodeResolution::Code(code) => code,
                CodeResolution::AccessDenied => return Err(DepotError::AccessDenied(depot_id)),
                CodeResolution::Cancelled => return Err(DepotError::Cancelled),
                CodeResolution::Unavailable => {
                    return Err(DepotError::Failed(format!(
                        "manifest request code unavailable for depot {depot_id}"
                    )))
                }
            };
            let ca = ca_bundle_path;
            let fetch = |code: u64| {
                cdn::fetch_manifest_with_retry(&servers, access, app_id, depot_id, manifest_id, code, ca, cancel, log)
            };
            let mut fetched = fetch(code);
            if !fetched.ok() && fetched.error != "cancelled" {
                // Request codes rotate every few minutes: one more pass with a fresh one.
                match session.manifest_code_on_branch(app_id, depot_id, manifest_id, branch, cancel) {
                    CodeResolution::Code(fresh) if fresh != code => {
                        fetched = fetch(fresh);
                    }
                    CodeResolution::Cancelled => return Err(DepotError::Cancelled),
                    _ => {}
                }
            }
            if fetched.error == "cancelled" {
                return Err(DepotError::Cancelled);
            }
            if !fetched.ok() {
                return Err(DepotError::Failed(format!(
                    "manifest fetch failed for depot {depot_id}: {}",
                    fetched.error
                )));
            }
            if let Some(journal) = journal {
                let _ = journal.write_cached_manifest(depot_id, manifest_id, &fetched.raw_manifest);
            }
            fetched.raw_manifest
        }
    };
    let forget = || {
        if let Some(journal) = journal {
            journal.remove_cached_manifest(depot_id, manifest_id);
        }
    };
    let Some(mut manifest) = ContentManifest::parse(&raw) else {
        forget();
        return Err(DepotError::Failed(format!(
            "manifest parse failed for depot {depot_id}"
        )));
    };
    if !manifest.decrypt_filenames(&key) {
        forget();
        return Err(DepotError::Failed(format!(
            "filename decryption failed for depot {depot_id}"
        )));
    }
    Ok(PreparedDepot {
        app_id,
        depot_id,
        manifest_id,
        key,
        manifest,
    })
}

#[allow(clippy::too_many_arguments)]
pub fn download_prepared(
    prepared: &PreparedDepot,
    access: &CdnAccess<'_>,
    servers: &[CContentServerDirectoryServerInfo],
    target_dir: &Path,
    ca_bundle_path: &str,
    max_workers: usize,
    process_workers: usize,
    cancel: &AtomicBool,
    progress: &(dyn Fn(u64) + Sync),
    log: &(dyn Fn(&str) + Sync),
) -> DepotWriteOutcome {
    download_prepared_with(prepared, access, servers, target_dir, ca_bundle_path, max_workers, process_workers, false, cancel, progress, log)
}

/// [`download_prepared`], leaving the manifest's symlinks out when `skip_symlinks` (shared storage
/// can't hold them; the export writes them as copies afterwards).
#[allow(clippy::too_many_arguments)]
pub fn download_prepared_with(
    prepared: &PreparedDepot,
    access: &CdnAccess<'_>,
    servers: &[CContentServerDirectoryServerInfo],
    target_dir: &Path,
    ca_bundle_path: &str,
    max_workers: usize,
    process_workers: usize,
    skip_symlinks: bool,
    cancel: &AtomicBool,
    progress: &(dyn Fn(u64) + Sync),
    log: &(dyn Fn(&str) + Sync),
) -> DepotWriteOutcome {
    let request = DepotWriteRequest {
        manifest: &prepared.manifest,
        depot_key: &prepared.key,
        app_id: prepared.app_id,
        access,
        servers,
        target_dir,
        ca_bundle_path,
        max_workers,
        process_workers,
        skip_symlinks,
    };
    write_depot(&request, cancel, progress, log)
}
