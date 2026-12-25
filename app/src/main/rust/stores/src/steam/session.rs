//! The one process-wide Steam session: connect to a CM over WebSocket, log on with the saved
//! refresh token, then answer the store's requests (PICS, depot keys, manifest request codes,
//! CDN servers, free licenses) as blocking calls with timeouts.

use crate::steam::transport::Transport;
use crate::steam::cm_client::{
    CMClientCore, ClientState, OutboundProtoMessage, OutboundServiceCall,
};
use crate::steam::cm_runtime::CMClientRuntime;
use crate::steam::host_access::{TokenAnswer, TokenSource};
use crate::steam::library::Library;
use crate::steam::pb::ccontentserverdirectory::{
    CContentServerDirectoryGetCDNAuthTokenResponse,
    CContentServerDirectoryGetManifestRequestCodeResponse,
    CContentServerDirectoryGetServersForSteamPipeResponse, CContentServerDirectoryServerInfo,
};
use crate::steam::pb::cmsg_client_get_depot_decryption_key::CMsgClientGetDepotDecryptionKeyResponse;
use crate::steam::pb::cmsg_client_pics::{
    CMsgClientPICSAccessTokenResponse, CMsgClientPICSProductInfoResponse, PicsAppInfoReq,
    PicsPackageInfoReq,
};
use crate::steam::pb::cmsg_client_request_free_license::CMsgClientRequestFreeLicenseResponse;
use crate::steam::signin::SavedLogin;
use crate::steam::vdf::KVNode;
use crate::steam::ws_connection::WsConnection;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

pub const REQUEST_TIMEOUT: Duration = Duration::from_secs(30);
const CDN_TOKEN_TIMEOUT: Duration = Duration::from_secs(10);
const STOP_POLL: Duration = Duration::from_millis(100);
const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);
const LOGON_TIMEOUT: Duration = Duration::from_secs(20);
const LICENSE_LIST_TIMEOUT: Duration = Duration::from_secs(10);
const MAX_CM_ATTEMPTS: usize = 4;
const APP_INFO_ATTEMPTS: u32 = 3;
const APP_INFO_PAUSE: Duration = Duration::from_secs(1);
/// A caller cannot be cancelled while it plans, so an answer that took longer is not asked for again.
const APP_INFO_RETRY_WITHIN: Duration = Duration::from_secs(5);
const MAX_RESOLVE_ATTEMPTS: u32 = 4;
const ERESULT_OK: i32 = 1;
/// EResults after which another CM is worth a try (the token itself was not refused).
const RETRY_ON_ANOTHER_CM: [i32; 3] = [20, 48, 3];

pub struct Session {
    runtime: Arc<CMClientRuntime>,
    pub account: String,
    pub steam_id: u64,
    pub ca_bundle_path: String,
    library: Mutex<Option<Arc<Library>>>,
    /// Bumped by [`Session::forget_library`]; a load started before it is not published.
    library_generation: std::sync::atomic::AtomicU64,
}

static SESSION: Mutex<Option<Arc<Session>>> = Mutex::new(None);

fn asks_again(attempt: u32, taken: Duration) -> bool {
    attempt < APP_INFO_ATTEMPTS && taken < APP_INFO_RETRY_WITHIN
}

pub fn eresult_name(eresult: i32) -> &'static str {
    match eresult {
        1 => "OK",
        2 => "Fail",
        3 => "NoConnection",
        5 => "InvalidPassword",
        6 => "LoggedInElsewhere",
        15 => "AccessDenied",
        18 => "AccountNotFound",
        20 => "ServiceUnavailable",
        26 => "Revoked",
        27 => "Expired",
        48 => "TryAnotherCM",
        63 => "AccountLogonDenied",
        84 => "RateLimitExceeded",
        87 => "AccountLoginDeniedThrottle",
        _ => "",
    }
}

/// The live session, if one is logged on.
pub fn current() -> Option<Arc<Session>> {
    let guard = SESSION.lock().expect("session poisoned");
    guard.as_ref().filter(|s| s.is_logged_on()).cloned()
}

/// Logs on with `login` unless a live session exists; returns the live session.
pub fn sign_in(
    login: &SavedLogin,
    ca_bundle_path: &str,
    stop: &dyn Fn() -> bool,
) -> Result<Arc<Session>, String> {
    if let Some(live) = current() {
        return Ok(live);
    }
    sign_out();
    let urls = cm_urls(ca_bundle_path);
    let transport = || -> Box<dyn Transport> { Box::new(WsConnection::new()) };
    let runtime = connect_and_logon(&urls, login, ca_bundle_path, stop, &transport)?;
    let steam_id = runtime.core().steam_id();
    let session = Arc::new(Session {
        runtime,
        account: login.account.clone(),
        steam_id: if steam_id != 0 {
            steam_id
        } else {
            login.steam_id
        },
        ca_bundle_path: ca_bundle_path.to_string(),
        library: Mutex::new(None),
        library_generation: std::sync::atomic::AtomicU64::new(0),
    });
    *SESSION.lock().expect("session poisoned") = Some(Arc::clone(&session));
    Ok(session)
}

/// Logs off and drops the session. Never touches the Steam client's files.
pub fn sign_out() {
    let previous = SESSION.lock().expect("session poisoned").take();
    if let Some(session) = previous {
        session.log_off();
    }
}

fn cm_urls(ca_bundle_path: &str) -> Vec<String> {
    let directory = crate::steam::steam_directory::SteamDirectoryClient::new(ca_bundle_path);
    let result = directory.fetch(0, crate::steam::steam_directory::DEFAULT_TIMEOUT);
    let mut urls: Vec<String> = Vec::new();
    let servers = if result.ok() {
        result.servers
    } else {
        crate::steam::log(&format!("cm directory failed: {}", result.error));
        Vec::new()
    };
    for server in servers
        .into_iter()
        .chain(crate::steam::cm_server_list::hardcoded_fallback_servers())
    {
        let url = server.websocket_url();
        if !url.is_empty() && !urls.contains(&url) {
            urls.push(url);
        }
    }
    urls
}

fn wait_until(timeout: Duration, mut done: impl FnMut() -> bool) -> bool {
    let deadline = Instant::now() + timeout;
    loop {
        if done() {
            return true;
        }
        if Instant::now() >= deadline {
            return false;
        }
        thread::sleep(Duration::from_millis(50));
    }
}

/// Logs on to the first of `urls` that takes it; `cancelled` once `stop` says so, between waits too.
pub(crate) fn connect_and_logon(
    urls: &[String],
    login: &SavedLogin,
    ca_bundle_path: &str,
    stop: &dyn Fn() -> bool,
    transport: &dyn Fn() -> Box<dyn Transport>,
) -> Result<Arc<CMClientRuntime>, String> {
    let mut last_error = "logon_failed: no CM server".to_string();
    for url in urls.iter().take(MAX_CM_ATTEMPTS) {
        if stop() {
            return Err("cancelled".to_string());
        }
        let core = Arc::new(CMClientCore::default());
        let runtime = CMClientRuntime::new(Arc::clone(&core), transport());
        if !ca_bundle_path.is_empty() {
            runtime.set_ca_bundle_path(ca_bundle_path);
        }
        if !runtime.connect(url) {
            last_error = "logon_failed: connect".to_string();
            continue;
        }
        let connected = wait_until(CONNECT_TIMEOUT, || {
            stop() || core.state() == ClientState::Connected
        });
        if stop() {
            runtime.disconnect();
            return Err("cancelled".to_string());
        }
        if !connected {
            runtime.disconnect();
            last_error = "logon_failed: CM did not answer".to_string();
            continue;
        }
        let message =
            core.build_logon_with_refresh_token(&login.token, &login.account, login.steam_id);
        if !core.enqueue_proto_message(message) {
            runtime.disconnect();
            last_error = "logon_failed: connection dropped".to_string();
            continue;
        }
        runtime.flush_outbound();
        let settled = wait_until(LOGON_TIMEOUT, || {
            stop()
                || core.state() == ClientState::LoggedOn
                || core.last_logon_eresult() != 0
                || core.state() == ClientState::Disconnected
        });
        if stop() {
            runtime.disconnect();
            return Err("cancelled".to_string());
        }
        if core.state() == ClientState::LoggedOn {
            crate::steam::log(&format!(
                "logged on steam_id={} cell={}",
                core.steam_id(),
                core.cell_id()
            ));
            wait_until(LICENSE_LIST_TIMEOUT, || stop() || core.license_list().is_some());
            if stop() {
                runtime.disconnect();
                return Err("cancelled".to_string());
            }
            return Ok(runtime);
        }
        let eresult = core.last_logon_eresult();
        runtime.disconnect();
        if !settled {
            last_error = "logon_failed: no logon response".to_string();
            continue;
        }
        if eresult == 0 {
            last_error = "logon_failed: connection dropped".to_string();
            continue;
        }
        last_error = format!("logon_failed: eresult={eresult} {}", eresult_name(eresult))
            .trim_end()
            .to_string();
        crate::steam::log(&last_error);
        if !RETRY_ON_ANOTHER_CM.contains(&eresult) {
            break;
        }
    }
    Err(last_error)
}

/// Runs `fetch` for every target on a few threads; none is started once `stop` says so.
fn fetch_each(
    targets: Vec<usize>,
    stop: &(dyn Fn() -> bool + Sync),
    fetch: &(dyn Fn(usize) -> Option<Vec<u8>> + Sync),
) -> Vec<(usize, Vec<u8>)> {
    let workers = targets.len().clamp(1, 8);
    let queue = Mutex::new(targets.into_iter());
    let results: Mutex<Vec<(usize, Vec<u8>)>> = Mutex::new(Vec::new());
    thread::scope(|scope| {
        for _ in 0..workers {
            scope.spawn(|| loop {
                let next = queue.lock().expect("queue poisoned").next();
                let Some(idx) = next.filter(|_| !stop()) else {
                    return;
                };
                if let Some(buffer) = fetch(idx) {
                    results.lock().expect("results poisoned").push((idx, buffer));
                }
            });
        }
    });
    results.into_inner().expect("results poisoned")
}

fn await_answer(
    rx: &mpsc::Receiver<Option<(i32, Vec<u8>)>>,
    timeout: Duration,
    stop: &dyn Fn() -> bool,
) -> Option<(i32, Vec<u8>)> {
    let deadline = Instant::now() + timeout + Duration::from_secs(1);
    loop {
        match rx.recv_timeout(STOP_POLL) {
            Ok(answer) => return answer,
            Err(mpsc::RecvTimeoutError::Timeout) if !stop() && Instant::now() < deadline => {}
            Err(_) => return None,
        }
    }
}

pub enum KeyResolution {
    Granted(Vec<u8>),
    AccessDenied,
    Cancelled,
    Unavailable,
}

pub enum CodeResolution {
    Code(u64),
    AccessDenied,
    Cancelled,
    Unavailable,
}

impl Session {
    #[cfg(test)]
    pub(crate) fn for_test(runtime: Arc<CMClientRuntime>) -> Session {
        Session {
            runtime,
            account: String::new(),
            steam_id: 0,
            ca_bundle_path: String::new(),
            library: Mutex::new(None),
            library_generation: std::sync::atomic::AtomicU64::new(0),
        }
    }

    pub fn is_logged_on(&self) -> bool {
        self.runtime.core().state() == ClientState::LoggedOn
    }

    fn log_off(&self) {
        let core = self.runtime.core();
        if core.enqueue_proto_message(core.build_logoff()) {
            self.runtime.flush_outbound();
            thread::sleep(Duration::from_millis(500));
        }
        self.runtime.disconnect();
    }

    pub fn core(&self) -> &Arc<CMClientCore> {
        self.runtime.core()
    }

    fn proto_response<F>(&self, timeout: Duration, build: F) -> Option<(i32, Vec<u8>)>
    where
        F: FnOnce(&CMClientCore, u64) -> Option<OutboundProtoMessage>,
    {
        self.proto_response_until(timeout, &|| false, build)
    }

    /// [`Self::proto_response`], given up as soon as `stop` says so.
    fn proto_response_until<F>(
        &self,
        timeout: Duration,
        stop: &dyn Fn() -> bool,
        build: F,
    ) -> Option<(i32, Vec<u8>)>
    where
        F: FnOnce(&CMClientCore, u64) -> Option<OutboundProtoMessage>,
    {
        if !self.is_logged_on() || stop() {
            return None;
        }
        let job_id = self.runtime.next_job_id();
        let message = build(self.runtime.core(), job_id)?;
        let (tx, rx) = mpsc::channel();
        self.runtime.track_job(
            job_id,
            move |job| {
                let _ = tx.send((!job.synthetic_failure).then_some((job.eresult, job.body)));
            },
            Some(timeout),
        );
        if !self.runtime.core().enqueue_wire(message.wire) {
            return None;
        }
        self.runtime.flush_outbound();
        await_answer(&rx, timeout, stop)
    }

    fn service_response<F>(&self, timeout: Duration, build: F) -> Option<(i32, Vec<u8>)>
    where
        F: FnOnce(&CMClientCore, u64) -> Option<OutboundServiceCall>,
    {
        self.service_response_until(timeout, &|| false, build)
    }

    /// [`Self::service_response`], given up as soon as `stop` says so.
    fn service_response_until<F>(
        &self,
        timeout: Duration,
        stop: &dyn Fn() -> bool,
        build: F,
    ) -> Option<(i32, Vec<u8>)>
    where
        F: FnOnce(&CMClientCore, u64) -> Option<OutboundServiceCall>,
    {
        if !self.is_logged_on() {
            return None;
        }
        let job_id = self.runtime.next_job_id();
        let call = build(self.runtime.core(), job_id)?;
        let (tx, rx) = mpsc::channel();
        self.runtime.track_job(
            job_id,
            move |job| {
                let _ = tx.send((!job.synthetic_failure).then_some((job.eresult, job.body)));
            },
            Some(timeout),
        );
        if !self.runtime.core().enqueue_wire(call.wire) {
            return None;
        }
        self.runtime.flush_outbound();
        await_answer(&rx, timeout, stop)
    }

    pub fn pics_access_tokens(
        &self,
        packages: Vec<u32>,
        apps: Vec<u32>,
    ) -> Option<CMsgClientPICSAccessTokenResponse> {
        self.pics_access_tokens_until(packages, apps, &|| false)
    }

    fn pics_access_tokens_until(
        &self,
        packages: Vec<u32>,
        apps: Vec<u32>,
        stop: &dyn Fn() -> bool,
    ) -> Option<CMsgClientPICSAccessTokenResponse> {
        let (eresult, body) = self.proto_response_until(REQUEST_TIMEOUT, stop, |core, job| {
            core.build_pics_access_tokens(packages, apps, job)
        })?;
        if eresult <= 0 {
            return None;
        }
        CMsgClientPICSAccessTokenResponse::deserialize(&body)
    }

    /// PICS product info; large appinfo the CM delivers over HTTP is fetched here.
    pub fn pics_product_info(
        &self,
        packages: Vec<PicsPackageInfoReq>,
        apps: Vec<PicsAppInfoReq>,
    ) -> Option<CMsgClientPICSProductInfoResponse> {
        self.pics_product_info_until(packages, apps, &|| false)
    }

    pub(crate) fn pics_product_info_until(
        &self,
        packages: Vec<PicsPackageInfoReq>,
        apps: Vec<PicsAppInfoReq>,
        stop: &(dyn Fn() -> bool + Sync),
    ) -> Option<CMsgClientPICSProductInfoResponse> {
        let (eresult, body) = self.proto_response_until(Duration::from_secs(60), stop, |core, job| {
            core.build_pics_product_info(packages, apps, false, job)
        })?;
        if eresult <= 0 {
            return None;
        }
        let mut response = CMsgClientPICSProductInfoResponse::deserialize(&body)?;
        if stop() {
            return None;
        }
        self.hydrate_http_appinfo(&mut response, stop);
        if stop() {
            return None;
        }
        Some(response)
    }

    fn hydrate_http_appinfo(
        &self,
        response: &mut CMsgClientPICSProductInfoResponse,
        stop: &(dyn Fn() -> bool + Sync),
    ) {
        if response.http_host.is_empty() {
            return;
        }
        let host = response.http_host.clone();
        let targets: Vec<usize> = response
            .apps
            .iter()
            .enumerate()
            .filter(|(_, app)| !app.missing_token && app.buffer.is_empty() && !app.sha.is_empty())
            .map(|(idx, _)| idx)
            .collect();
        if targets.is_empty() {
            return;
        }
        let apps = &response.apps;
        let results = fetch_each(targets, stop, &|idx| {
            let app = &apps[idx];
            crate::steam::cdn::fetch_appinfo(
                &host,
                app.appid,
                &app.sha,
                &self.ca_bundle_path,
                REQUEST_TIMEOUT,
            )
        });
        for (idx, buffer) in results {
            response.apps[idx].buffer = buffer;
        }
    }

    /// The app's appinfo (`appinfo` node), with its PICS access token. An answer that does not
    /// carry it is asked again, and why is logged. Nothing more is asked once `stop` says so.
    pub fn app_info(&self, app_id: u32, stop: &(dyn Fn() -> bool + Sync)) -> Option<KVNode> {
        let started = Instant::now();
        for attempt in 1..=APP_INFO_ATTEMPTS {
            if stop() {
                break;
            }
            let miss = match self.app_info_once(app_id, stop) {
                Ok(info) => return Some(info),
                Err(miss) => miss,
            };
            crate::steam::log(&format!("appinfo app={app_id} attempt={attempt}: {miss}"));
            if !asks_again(attempt, started.elapsed()) || !self.is_logged_on() {
                break;
            }
            let resume = Instant::now() + APP_INFO_PAUSE;
            while Instant::now() < resume && !stop() {
                thread::sleep(STOP_POLL);
            }
        }
        None
    }

    fn app_info_once(
        &self,
        app_id: u32,
        stop: &(dyn Fn() -> bool + Sync),
    ) -> Result<KVNode, &'static str> {
        let tokens = self.pics_access_tokens_until(Vec::new(), vec![app_id], stop);
        let tokens_answered = tokens.is_some();
        let token = tokens
            .and_then(|r| {
                r.app_access_tokens
                    .iter()
                    .find(|t| t.appid == app_id)
                    .map(|t| t.access_token)
            })
            .unwrap_or(0);
        let response = self
            .pics_product_info_until(
                Vec::new(),
                vec![PicsAppInfoReq {
                    appid: app_id,
                    access_token: token,
                    only_public_obsolete: false,
                }],
                stop,
            )
            .ok_or("no product info answer")?;
        let app = response
            .apps
            .into_iter()
            .find(|a| a.appid == app_id)
            .ok_or("not in the product info answer")?;
        if app.buffer.is_empty() {
            return Err(if app.missing_token && !tokens_answered {
                "no access token answer"
            } else if app.missing_token {
                "access token missing"
            } else if !app.sha.is_empty() {
                "appinfo download over HTTP failed"
            } else {
                "empty appinfo"
            });
        }
        let root = crate::steam::vdf::parse_auto(&app.buffer).ok_or("unreadable appinfo")?;
        Ok(crate::steam::plan::appinfo_root(&root).clone())
    }

    pub fn library(&self) -> Result<Arc<Library>, String> {
        self.library_until(&|| false)
    }

    /// [`Self::library`], whose load is given up once `stop` says so.
    pub fn library_until(&self, stop: &(dyn Fn() -> bool + Sync)) -> Result<Arc<Library>, String> {
        if let Some(lib) = self.library.lock().expect("library poisoned").as_ref() {
            return Ok(Arc::clone(lib));
        }
        let generation = self.library_generation.load(Ordering::Acquire);
        let lib = Arc::new(Library::load(self, stop)?);
        self.publish_library(generation, &lib);
        Ok(lib)
    }

    /// The owned games, loaded once per session.
    pub fn games(&self) -> Result<Vec<crate::steam::library::Game>, String> {
        let generation = self.library_generation.load(Ordering::Acquire);
        let lib = self.library()?;
        if let Some(games) = lib.cached_games() {
            return Ok(games);
        }
        let games = lib.load_games(self)?;
        self.publish_library(generation, &Arc::new(lib.with_games(games.clone())));
        Ok(games)
    }

    fn publish_library(&self, generation: u64, lib: &Arc<Library>) {
        let mut slot = self.library.lock().expect("library poisoned");
        if self.library_generation.load(Ordering::Acquire) == generation {
            *slot = Some(Arc::clone(lib));
        }
    }

    pub fn forget_library(&self) {
        let mut slot = self.library.lock().expect("library poisoned");
        self.library_generation.fetch_add(1, Ordering::AcqRel);
        *slot = None;
    }

    /// `CMsgClientRequestFreeLicense` for one app; true when Steam granted it and the license
    /// list shows the new package.
    pub fn request_free_license(&self, app_id: u32) -> bool {
        let Some((_header, body)) = self.proto_response(Duration::from_secs(20), |core, job| {
            core.build_request_free_license(&[app_id], job)
        }) else {
            return false;
        };
        let Some(response) = CMsgClientRequestFreeLicenseResponse::deserialize(&body) else {
            return false;
        };
        let granted = response.is_granted();
        crate::steam::log(&format!(
            "free license app={app_id} eresult={} packages={:?}",
            response.eresult, response.granted_packageids
        ));
        if !granted {
            return false;
        }
        let packages = response.granted_packageids.clone();
        let core = self.runtime.core();
        let visible = wait_until(Duration::from_secs(8), || {
            core.license_list().is_some_and(|list| {
                packages
                    .iter()
                    .all(|p| list.iter().any(|l| l.package_id == *p))
            })
        });
        self.forget_library();
        visible || packages.is_empty()
    }

    pub fn cdn_servers(&self) -> Option<Vec<CContentServerDirectoryServerInfo>> {
        let (eresult, body) = self.service_response(REQUEST_TIMEOUT, |core, job| {
            core.build_get_cdn_servers_call(0, job)
        })?;
        if eresult != ERESULT_OK {
            return None;
        }
        let servers =
            CContentServerDirectoryGetServersForSteamPipeResponse::deserialize(&body)?.servers;
        let preview = servers
            .iter()
            .take(4)
            .map(|s| s.host.as_str())
            .collect::<Vec<_>>()
            .join(",");
        crate::steam::log(&format!(
            "cdn pool: {} server(s) first=[{preview}]",
            servers.len()
        ));
        Some(servers)
    }

    pub fn depot_key(&self, app_id: u32, depot_id: u32, cancel: &AtomicBool) -> KeyResolution {
        for attempt in 0..MAX_RESOLVE_ATTEMPTS {
            if cancel.load(Ordering::Relaxed) {
                return KeyResolution::Cancelled;
            }
            if attempt > 0 {
                thread::sleep(Duration::from_millis(
                    crate::fetch_tuning::retry_backoff_millis(attempt),
                ));
                if cancel.load(Ordering::Relaxed) {
                    return KeyResolution::Cancelled;
                }
            }
            let Some((header, body)) = self.proto_response(REQUEST_TIMEOUT, |core, job| {
                core.build_get_depot_decryption_key(depot_id, app_id, job)
            }) else {
                continue;
            };
            // An undecodable reply is retried like a missing one.
            let Some(r) = CMsgClientGetDepotDecryptionKeyResponse::deserialize(&body) else {
                continue;
            };
            if r.eresult == ERESULT_OK && r.depot_encryption_key.len() == 32 {
                return KeyResolution::Granted(r.depot_encryption_key);
            }
            crate::steam::log(&format!(
                "depot key refused depot={depot_id} header_eresult={header} body_eresult={}",
                r.eresult
            ));
            return KeyResolution::AccessDenied;
        }
        KeyResolution::Unavailable
    }

    pub fn manifest_code(
        &self,
        app_id: u32,
        depot_id: u32,
        manifest_id: u64,
        cancel: &AtomicBool,
    ) -> CodeResolution {
        self.manifest_code_on_branch(app_id, depot_id, manifest_id, "public", cancel)
    }

    /// [`Self::manifest_code`] for a manifest of another unencrypted branch.
    pub fn manifest_code_on_branch(
        &self,
        app_id: u32,
        depot_id: u32,
        manifest_id: u64,
        branch: &str,
        cancel: &AtomicBool,
    ) -> CodeResolution {
        for attempt in 0..MAX_RESOLVE_ATTEMPTS {
            if cancel.load(Ordering::Relaxed) {
                return CodeResolution::Cancelled;
            }
            if attempt > 0 {
                thread::sleep(Duration::from_millis(
                    crate::fetch_tuning::retry_backoff_millis(attempt),
                ));
                if cancel.load(Ordering::Relaxed) {
                    return CodeResolution::Cancelled;
                }
            }
            let Some((eresult, body)) = self.service_response(REQUEST_TIMEOUT, |core, job| {
                core.build_manifest_request_code_call(app_id, depot_id, manifest_id, branch, job)
            }) else {
                continue;
            };
            if eresult == ERESULT_OK {
                match CContentServerDirectoryGetManifestRequestCodeResponse::deserialize(&body) {
                    Some(r) => return CodeResolution::Code(r.manifest_request_code),
                    None => continue,
                }
            }
            crate::steam::log(&format!(
                "manifest code refused depot={depot_id} eresult={eresult}"
            ));
            return CodeResolution::AccessDenied;
        }
        CodeResolution::Unavailable
    }
}

impl TokenSource for Session {
    fn cdn_token(&self, app_id: u32, depot_id: u32, host: &str, stop: &dyn Fn() -> bool) -> TokenAnswer {
        let Some((eresult, body)) = self.service_response_until(CDN_TOKEN_TIMEOUT, stop, |core, job| {
            core.build_cdn_auth_token_call(app_id, depot_id, host, job)
        }) else {
            return TokenAnswer::NoAnswer;
        };
        if eresult != ERESULT_OK {
            return TokenAnswer::Refused(format!("eresult={eresult} {}", eresult_name(eresult)).trim_end().to_string());
        }
        let Some(answer) = CContentServerDirectoryGetCDNAuthTokenResponse::deserialize(&body) else {
            return TokenAnswer::NoAnswer;
        };
        let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default();
        TokenAnswer::Granted {
            token: answer.token,
            valid_for: Duration::from_secs(answer.expiration_time.into()).checked_sub(now).filter(|d| !d.is_zero()),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn appinfo_is_only_asked_again_after_a_quick_miss() {
        assert!(asks_again(1, Duration::from_secs(1)));
        assert!(!asks_again(1, REQUEST_TIMEOUT));
        assert!(!asks_again(APP_INFO_ATTEMPTS, Duration::ZERO));
    }
}

#[cfg(test)]
mod fetch_tests {
    use super::fetch_each;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering::SeqCst};

    #[test]
    fn no_fetch_is_started_after_a_cancel() {
        let cancelled = AtomicBool::new(false);
        let fetched = AtomicUsize::new(0);
        fetch_each((0..40).collect(), &|| cancelled.load(SeqCst), &|_| {
            fetched.fetch_add(1, SeqCst);
            cancelled.store(true, SeqCst);
            std::thread::sleep(std::time::Duration::from_millis(20));
            None
        });
        assert!(fetched.load(SeqCst) <= 8, "{}", fetched.load(SeqCst));
    }
}
