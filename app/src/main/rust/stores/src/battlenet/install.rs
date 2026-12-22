// SPDX-License-Identifier: GPL-3.0-or-later
//! Installs or updates a Battle.net game from Blizzard's CDN without the Battle.net app: loose files
//! from the install manifest, and every download-manifest file for the install's tags in local
//! CASC storage, laid out as the Battle.net Agent lays them out.
//!
//!   <game>/<data dir>/data      local storage
//!   <game>/<data dir>/config    the build and CDN configs
//!   <game>/<data dir>/indices   the CDN archive indexes
//!   <game>/<flavor>/…           loose files
//!   <game>/.build.info          which build is installed, one row per product
//!   <game>/<flavor>/.flavor.info

use std::collections::HashMap;
use std::fs::{self, File};
use std::io::{BufReader, BufWriter};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant};

use serde_json::{json, Value};

use super::casc::Writer;
use super::tact::{self, hex, key_from_hex, Config, DownloadManifest, InstallManifest, Key};
use crate::md5_small::md5;
use crate::amazon::install::{Events, Stop};
use crate::fetch_core::{run_fetch, FetchItem, FetchOptions, FetchSink, SinkError};

const REQUEST_TIMEOUT: Duration = Duration::from_secs(90);
const MAX_BATCH: u64 = 16 << 20;
const MAX_GAP: u64 = 256 << 10;
const REPORT_EVERY_MS: u64 = 100;
const SPARE: u64 = 512 << 20;
/// What the build and flavor files need once every payload is already in place.
const METADATA_SPARE: u64 = 16 << 20;

pub struct Request {
    pub product: String,
    pub uid: String,
    pub region: String,
    pub locale: String,
    pub game_dir: PathBuf,
    pub max_workers: usize,
    pub process_workers: usize,
    pub ca_bundle: String,
    pub arm64: bool,
    /// An update: the language the game is installed in is kept or the install stops, never changed.
    pub keep_locale: bool,
}

impl Request {
    pub fn from_json(v: &Value) -> Result<Request, String> {
        let text = |k: &str| v.get(k).and_then(Value::as_str).unwrap_or("").to_string();
        let product = text("product");
        if product.is_empty() || !product.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_') {
            return Err("The install request names no product".into());
        }
        let dir = text("gameDir");
        if !dir.starts_with('/') {
            return Err("The install request names no folder".into());
        }
        let region = text("region").to_ascii_lowercase();
        Ok(Request {
            uid: Some(text("uid")).filter(|u| !u.is_empty()).unwrap_or_else(|| product.clone()),
            product,
            region: if region.is_empty() { "us".into() } else { region },
            locale: Some(text("locale")).filter(|l| l.len() == 4).unwrap_or_else(|| "enUS".into()),
            game_dir: PathBuf::from(dir),
            max_workers: v.get("maxWorkers").and_then(Value::as_u64).unwrap_or(16).clamp(1, 64) as usize,
            process_workers: v.get("processWorkers").and_then(Value::as_u64).unwrap_or(2).clamp(1, 16) as usize,
            ca_bundle: text("caBundle"),
            arm64: v.get("arm64").and_then(Value::as_bool).unwrap_or(false),
            keep_locale: v.get("keepLocale").and_then(Value::as_bool).unwrap_or(false),
        })
    }
}

/// What the version service and the CDN list say about a product.
pub struct Live {
    pub build_config: String,
    pub cdn_config: String,
    pub key_ring: String,
    pub version: String,
    pub product_config: String,
    pub path: String,
    pub config_path: String,
    pub hosts: Vec<String>,
    pub servers: Vec<String>,
    pub servers_field: String,
}

fn version_host(region: &str) -> String {
    if region == "cn" { "https://cn.version.battlenet.com.cn".into() } else { format!("https://{region}.version.battle.net") }
}

fn runtime() -> Result<tokio::runtime::Runtime, String> {
    tokio::runtime::Builder::new_current_thread().enable_all().build().map_err(|e| format!("runtime: {e}"))
}

fn client() -> Result<reqwest::Client, String> {
    reqwest::Client::builder()
        .user_agent(crate::amazon::net::user_agent())
        .connect_timeout(Duration::from_secs(20))
        .read_timeout(Duration::from_secs(60))
        .redirect(no_downgrade())
        .build()
        .map_err(|e| format!("http client: {}", e.without_url()))
}

/// Follows redirects, but never from HTTPS to plain HTTP: the version service's keys are what the
/// CDN's files are checked against, so they must not travel over a downgraded hop.
fn no_downgrade() -> reqwest::redirect::Policy {
    reqwest::redirect::Policy::custom(|attempt| {
        if attempt.previous().len() >= 10 {
            attempt.error("too many redirects")
        } else if attempt.url().scheme() != "https" && attempt.previous().iter().any(|u| u.scheme() == "https") {
            attempt.error("a redirect from HTTPS to HTTP")
        } else {
            attempt.follow()
        }
    })
}

/// The longest one metadata request may take, however slowly its body arrives.
const REQUEST_DEADLINE: Duration = Duration::from_secs(120);

/// What a metadata body may hold, by kind: a version or CDN table, a build or CDN config, a compressed
/// manifest (the encoding file is the largest, a hundred megabytes or so for the biggest games).
pub const TABLE_LIMIT: u64 = 1 << 20;
pub const CONFIG_LIMIT: u64 = 8 << 20;
pub const MANIFEST_LIMIT: u64 = 768 << 20;

async fn request(http: &reqwest::Client, url: &str, limit: u64) -> Result<Vec<u8>, String> {
    let mut response = http.get(url).send().await.map_err(|e| format!("{}", e.without_url()))?;
    let status = response.status().as_u16();
    if status != 200 {
        return Err(format!("HTTP {status}"));
    }
    if response.content_length().is_some_and(|n| n > limit) {
        return Err(format!("the body is longer than the {limit} bytes expected"));
    }
    let mut body = Vec::with_capacity(response.content_length().unwrap_or(0).min(limit).min(64 << 20) as usize);
    while let Some(piece) = response.chunk().await.map_err(|e| format!("{}", e.without_url()))? {
        if body.len() as u64 + piece.len() as u64 > limit {
            return Err(format!("the body is longer than the {limit} bytes expected"));
        }
        body.extend_from_slice(&piece);
    }
    Ok(body)
}

async fn cancel_requested(cancel: &AtomicBool) {
    while !cancel.load(Ordering::SeqCst) {
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
}

/// GETs the first of `urls` that answers, trying each a few times.
pub fn get(urls: &[String], cancel: &AtomicBool, limit: u64) -> Result<Vec<u8>, Stop> {
    get_checked(urls, cancel, limit, &|_| true)
}

/// GETs the first of `urls` whose body `accept`s. A body that fails is the mirror's fault, like an
/// error: the next one is tried. Cancelling stops the request in flight, not just the next one.
pub fn get_checked(urls: &[String], cancel: &AtomicBool, limit: u64, accept: &dyn Fn(&[u8]) -> bool) -> Result<Vec<u8>, Stop> {
    let rt = runtime().map_err(Stop::Failed)?;
    let http = client().map_err(Stop::Failed)?;
    let mut last = String::from("no server");
    for attempt in 0..3 {
        for url in urls {
            if cancel.load(Ordering::SeqCst) {
                return Err(Stop::Cancelled);
            }
            let answer = rt.block_on(async {
                let work = Box::pin(tokio::time::timeout(REQUEST_DEADLINE, request(&http, url, limit)));
                let stop = Box::pin(cancel_requested(cancel));
                match futures_util::future::select(work, stop).await {
                    futures_util::future::Either::Left((done, _)) => Some(done),
                    futures_util::future::Either::Right(_) => None,
                }
            });
            match answer {
                None => return Err(Stop::Cancelled),
                Some(Ok(Ok(body))) if accept(&body) => return Ok(body),
                Some(Ok(Ok(_))) => last = "the file did not match its checksum".into(),
                Some(Ok(Err(e))) => last = e,
                Some(Err(_)) => last = "timed out".into(),
            }
        }
        for _ in 0..(10u32 << attempt) {
            if cancel.load(Ordering::SeqCst) {
                return Err(Stop::Cancelled);
            }
            std::thread::sleep(Duration::from_millis(50));
        }
    }
    Err(Stop::Failed(format!("Blizzard's servers did not answer ({last})")))
}

fn text(body: Vec<u8>) -> String {
    String::from_utf8_lossy(&body).into_owned()
}

/// The live build of `product` on `region`'s own branch. Another region's build is never substituted:
/// the tags, `.build.info` and the install record all name this region.
pub fn live(product: &str, region: &str, cancel: &AtomicBool) -> Result<Live, Stop> {
    let base = version_host(region);
    let versions = tact::bpsv(&text(get(&[format!("{base}/v2/products/{product}/versions")], cancel, TABLE_LIMIT)?));
    let row = versions
        .iter()
        .find(|r| r.get("Region").map(String::as_str) == Some(region))
        .ok_or_else(|| Stop::Failed(format!("Blizzard lists no {region} version of {product}")))?;
    let cdns = tact::bpsv(&text(get(&[format!("{base}/v2/products/{product}/cdns")], cancel, TABLE_LIMIT)?));
    let cdn = cdns
        .iter()
        .find(|r| r.get("Name").map(String::as_str) == Some(region))
        .or_else(|| cdns.iter().find(|r| r.get("Name").map(String::as_str) == Some("us")))
        .or_else(|| cdns.first())
        .ok_or_else(|| Stop::Failed(format!("Blizzard lists no download server for {product}")))?;
    let field = |r: &HashMap<String, String>, k: &str| r.get(k).cloned().unwrap_or_default();
    let hosts: Vec<String> = field(cdn, "Hosts").split_whitespace().map(str::to_string).collect();
    let servers_field = field(cdn, "Servers");
    let mut servers: Vec<String> = servers_field
        .split_whitespace()
        .filter_map(|s| s.split('?').next())
        .map(|s| s.trim_end_matches('/').to_string())
        .filter(|s| s.starts_with("http"))
        .collect();
    servers.sort_by_key(|s| s.starts_with("https"));
    servers.dedup();
    if servers.is_empty() {
        servers = hosts.iter().map(|h| format!("http://{h}")).collect();
    }
    if servers.is_empty() {
        return Err(Stop::Failed("Blizzard lists no download server".into()));
    }
    let build_config = field(row, "BuildConfig");
    let cdn_config = field(row, "CDNConfig");
    if !tact::is_key_hex(&build_config) || !tact::is_key_hex(&cdn_config) {
        return Err(Stop::Failed(format!("Blizzard's version of {product} names no build")));
    }
    Ok(Live {
        build_config,
        cdn_config,
        key_ring: field(row, "KeyRing"),
        version: field(row, "VersionsName"),
        product_config: field(row, "ProductConfig"),
        path: field(cdn, "Path"),
        config_path: Some(field(cdn, "ConfigPath")).filter(|p| !p.is_empty()).unwrap_or_else(|| "tpr/configs/data".into()),
        hosts,
        servers,
        servers_field,
    })
}

fn split(hash: &str) -> String {
    format!("{}/{}/{hash}", &hash[..2], &hash[2..4])
}

impl Live {
    fn urls(&self, kind: &str, hash: &str, suffix: &str) -> Vec<String> {
        self.servers.iter().map(|s| format!("{s}/{}/{kind}/{}{suffix}", self.path, split(hash))).collect()
    }

    /// A build file the version service names by its checksum: the MD5 of a config, the encoded key of
    /// a data blob. The version service answers over HTTPS and the CDN often does not, so a body that
    /// does not match its name is refused and the next mirror tried.
    fn fetch(&self, kind: &str, hash: &str, cancel: &AtomicBool) -> Result<Vec<u8>, Stop> {
        let key = tact::key_from_hex(hash).ok_or_else(|| Stop::Failed(format!("{hash} is not a file key")))?;
        let blob = kind == "data";
        let limit = if blob { MANIFEST_LIMIT } else { CONFIG_LIMIT };
        get_checked(&secure_first(self.urls(kind, hash, "")), cancel, limit, &|body| if blob { tact::blte_verify(body, &key).is_ok() } else { md5(body) == key })
    }

    pub fn product_config(&self, cancel: &AtomicBool) -> Result<Value, Stop> {
        let key = tact::key_from_hex(&self.product_config).ok_or_else(|| Stop::Failed("Blizzard names no product configuration".into()))?;
        let urls: Vec<String> = self.servers.iter().map(|s| format!("{s}/{}/{}", self.config_path, split(&self.product_config))).collect();
        let body = get_checked(&secure_first(urls), cancel, CONFIG_LIMIT, &|body| md5(body) == key)?;
        serde_json::from_slice(&body).map_err(|_| Stop::Failed("The product configuration could not be read".into()))
    }
}

/// The mirrors a metadata request may use: HTTPS ones when the CDN lists any (a request is then
/// never made in the clear), else the list as it is, where the hash check is what vouches for the body.
fn secure_first(urls: Vec<String>) -> Vec<String> {
    let secure: Vec<String> = urls.iter().filter(|u| u.starts_with("https://")).cloned().collect();
    if secure.is_empty() { urls } else { secure }
}

/// The parts of a product configuration an install and a launch follow, for Windows.
pub struct Layout {
    pub subfolder: String,
    pub data_dir: String,
    pub platform_tags: Vec<String>,
    pub extra_tags: Vec<String>,
    pub exe: String,
    pub exe32: String,
    pub exe_arm64: String,
    pub args: Vec<String>,
    pub sso: String,
    pub containerless: bool,
    pub locales: Vec<String>,
    pub folder: String,
}

fn strings(v: Option<&Value>) -> Vec<String> {
    v.and_then(Value::as_array).map(|a| a.iter().filter_map(Value::as_str).map(str::to_string).collect()).unwrap_or_default()
}

pub fn layout(config: &Value) -> Result<Layout, String> {
    let all = config.pointer("/all/config").cloned().unwrap_or(json!({}));
    let win = config.pointer("/platform/win/config").cloned().ok_or("Blizzard has no Windows version of this game")?;
    let game = win.pointer("/binaries/game").cloned().unwrap_or(json!({}));
    let s = |v: &Value, k: &str| v.get(k).and_then(Value::as_str).unwrap_or("").to_string();
    let mut extra = strings(win.get("tags_64bit"));
    extra.extend(strings(all.get("extra_tags")));
    extra.extend(strings(all.get("noigr_tags")));
    let exe_arm64 = s(&game, "relative_path_arm64");
    if !exe_arm64.is_empty() {
        extra.push("arm64".into());
    }
    let args = game
        .get("launch_arguments")
        .or_else(|| win.get("launch_arguments"))
        .or_else(|| all.get("launch_arguments"))
        .map(|v| strings(Some(v)))
        .unwrap_or_default();
    let sso = win
        .pointer("/opaque_product_specific/sso_launch_argument")
        .or_else(|| all.pointer("/opaque_product_specific/sso_launch_argument"))
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    let update = format!("{} {}", s(&all, "update_method"), s(&win, "update_method"));
    let mut platform = strings(win.get("tags"));
    if platform.is_empty() {
        platform.push("Windows".into());
    }
    let folder = win
        .pointer("/form/game_dir/dirname")
        .or_else(|| all.pointer("/form/game_dir/dirname"))
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    Ok(Layout {
        subfolder: s(&all, "shared_container_default_subfolder").trim_matches('/').to_string(),
        data_dir: Some(s(&all, "data_dir")).filter(|d| !d.is_empty()).unwrap_or_else(|| "Data/".into()),
        platform_tags: platform,
        extra_tags: extra,
        exe: Some(s(&game, "relative_path_64")).filter(|p| !p.is_empty()).unwrap_or_else(|| s(&game, "relative_path")),
        exe32: s(&game, "relative_path"),
        exe_arm64,
        args,
        sso,
        containerless: update.contains("containerless"),
        locales: strings(all.get("supported_locales")),
        folder,
    })
}

impl Layout {
    pub fn tag_string(&self, region: &str, locale: &str) -> String {
        let mut common: Vec<String> = self.platform_tags.clone();
        common.extend(self.extra_tags.iter().cloned());
        common.push(format!("{}?", region.to_ascii_uppercase()));
        let common = common.join(" ");
        format!("{common} {locale} speech?:{common} {locale} text?")
    }

    pub fn to_json(&self) -> Value {
        json!({
            "subfolder": self.subfolder, "dataDir": self.data_dir, "exe": self.exe, "exe32": self.exe32, "exeArm64": self.exe_arm64,
            "args": self.args, "sso": self.sso, "containerless": self.containerless, "locales": self.locales,
            "folder": self.folder,
        })
    }
}

/// One encoded file for local storage: where it sits on the CDN (an archive and offset, or a file of
/// its own when `archive` is -1).
#[derive(Clone, Copy)]
struct Item {
    key: Key,
    size: u64,
    archive: i32,
    offset: u64,
    full: bool,
}

struct Loose {
    path: String,
    content: Key,
    encoded: Key,
    size: u64,
    archive: i32,
    offset: u64,
    blob: u64,
}

pub struct Finished {
    pub version: String,
    pub build_config: String,
    pub layout: Layout,
    pub bytes: u64,
    pub files: usize,
    /// The language that was installed: the requested one, or the fallback a new install took.
    pub locale: String,
}

fn cancelled(cancel: &AtomicBool) -> Result<(), Stop> {
    if cancel.load(Ordering::SeqCst) { Err(Stop::Cancelled) } else { Ok(()) }
}

/// Switches an update's record before anything is published. A cancel is read again once the record has
/// been switched, so one accepted while it was is not published over: the files stay as they were and the
/// record stays an update, which a resume finishes.
fn switch_record(ev: &dyn Events, cancel: &AtomicBool) -> Result<(), Stop> {
    cancelled(cancel)?;
    let switched = ev.before_replace();
    cancelled(cancel)?;
    if switched { Ok(()) } else { Err(Stop::Failed("The install record could not be switched to updating".into())) }
}

fn free_bytes(dir: &Path) -> Option<u64> {
    let mut path = dir.to_path_buf();
    while !path.exists() {
        path = path.parent()?.to_path_buf();
    }
    let c = std::ffi::CString::new(path.as_os_str().to_string_lossy().as_bytes()).ok()?;
    let mut st: libc::statvfs = unsafe { std::mem::zeroed() };
    if unsafe { libc::statvfs(c.as_ptr(), &mut st) } != 0 {
        return None;
    }
    Some(st.f_bavail as u64 * st.f_frsize as u64)
}

fn gib(bytes: u64) -> String {
    format!("{:.1} GB", bytes as f64 / 1e9)
}

fn safe_relative(path: &str) -> Option<PathBuf> {
    let mut out = PathBuf::new();
    for part in path.split('/') {
        if part.is_empty() || part == "." {
            continue;
        }
        if part == ".." || part.contains(':') || part.contains('\\') {
            return None;
        }
        out.push(part);
    }
    (!out.as_os_str().is_empty()).then_some(out)
}

fn md5_file(path: &Path, cancel: &AtomicBool) -> Option<Key> {
    use std::io::Read;
    let mut f = File::open(path).ok()?;
    let mut sum = crate::md5_small::Md5::new();
    let mut buf = vec![0u8; 1 << 20];
    loop {
        if cancel.load(Ordering::Relaxed) {
            return None;
        }
        let n = f.read(&mut buf).ok()?;
        if n == 0 {
            break;
        }
        sum.update(&buf[..n]);
    }
    Some(sum.finalize())
}

fn write_atomic(path: &Path, data: &[u8]) -> Result<(), Stop> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| Stop::Failed(format!("Could not create {}: {e}", parent.display())))?;
    }
    let tmp = path.with_extension("droiddeck-tmp");
    fs::write(&tmp, data).and_then(|_| fs::rename(&tmp, path)).map_err(|e| Stop::Failed(format!("Could not write {}: {e}", path.display())))
}

/// Groups blobs that sit close together in one CDN archive into single range requests.
fn batches(items: &[Item]) -> Vec<(i32, u64, u64, Vec<usize>)> {
    let mut order: Vec<usize> = (0..items.len()).filter(|i| items[*i].archive >= 0).collect();
    order.sort_by_key(|i| (items[*i].archive, items[*i].offset));
    let mut out: Vec<(i32, u64, u64, Vec<usize>)> = Vec::new();
    for i in order {
        let it = &items[i];
        let (start, end) = (it.offset, it.offset + it.size);
        if let Some(last) = out.last_mut() {
            if last.0 == it.archive && start >= last.2 && start - last.2 <= MAX_GAP && end - last.1 <= MAX_BATCH {
                last.2 = end;
                last.3.push(i);
                continue;
            }
        }
        out.push((it.archive, start, end, vec![i]));
    }
    for (i, it) in items.iter().enumerate() {
        if it.archive < 0 {
            out.push((-1, 0, 0, vec![i]));
        }
    }
    out
}

struct Counter<'a> {
    events: &'a dyn Events,
    done: AtomicU64,
    total: u64,
    files: AtomicUsize,
    files_total: usize,
    last: AtomicU64,
    started: Instant,
    /// Held while a figure is read and published, so a sample read earlier is never published after a later one.
    publishing: Mutex<()>,
}

impl Counter<'_> {
    fn add(&self, bytes: u64, files: usize) {
        let done = self.done.fetch_add(bytes, Ordering::SeqCst) + bytes;
        self.files.fetch_add(files, Ordering::SeqCst);
        let now = self.started.elapsed().as_millis() as u64;
        let last = self.last.load(Ordering::Relaxed);
        if now >= last + REPORT_EVERY_MS && self.last.compare_exchange(last, now, Ordering::SeqCst, Ordering::Relaxed).is_ok() || done >= self.total {
            let _turn = self.publishing.lock().unwrap_or_else(|e| e.into_inner());
            let done = self.done.load(Ordering::SeqCst);
            let files = self.files.load(Ordering::SeqCst);
            self.events.progress(done.min(self.total), self.total, files as u32, self.files_total as u32);
        }
    }
}

struct StorageSink<'a> {
    items: &'a [Item],
    batches: &'a [(i32, u64, u64, Vec<usize>)],
    writer: &'a Mutex<Writer>,
    counter: &'a Counter<'a>,
}

impl FetchSink for StorageSink<'_> {
    fn process(&self, item: &FetchItem, body: Vec<u8>) -> Result<u64, SinkError> {
        let (archive, start, _, members) = &self.batches[item.id as usize];
        let mut checked = Vec::with_capacity(members.len());
        for &i in members {
            let it = &self.items[i];
            let blob: &[u8] = if *archive >= 0 {
                let from = (it.offset - start) as usize;
                body.get(from..from + it.size as usize).ok_or_else(|| SinkError::Retry(format!("short range for {}", hex(&it.key))))?
            } else {
                &body
            };
            tact::blte_verify(blob, &it.key).map_err(SinkError::Retry)?;
            checked.push((it, blob));
        }
        let mut writer = self.writer.lock().map_err(|_| SinkError::Fatal("storage lock".into()))?;
        let mut bytes = 0u64;
        for (it, blob) in checked {
            writer.append(&it.key, blob, it.full).map_err(SinkError::Fatal)?;
            bytes += blob.len() as u64;
        }
        drop(writer);
        self.counter.add(bytes, members.len());
        Ok(bytes)
    }
}

struct LooseSink<'a> {
    files: &'a [Loose],
    root: &'a Path,
    counter: &'a Counter<'a>,
    cancel: &'a AtomicBool,
    /// Whether the game was told, before its first file was replaced, that it is being updated.
    marked: Mutex<Option<bool>>,
}

/// A writer that stops the decode as soon as the install is cancelled.
struct CancelWriter<'a, W: std::io::Write>(W, &'a AtomicBool);

impl<W: std::io::Write> std::io::Write for CancelWriter<'_, W> {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        if self.1.load(Ordering::SeqCst) {
            // Not Interrupted: write_all retries that kind, and the decode would never stop.
            return Err(std::io::Error::new(std::io::ErrorKind::Other, "cancelled"));
        }
        self.0.write(buf)
    }
    fn flush(&mut self) -> std::io::Result<()> {
        self.0.flush()
    }
}

impl LooseSink<'_> {
    /// Tells the game once, before the first file replaces another, that an update is under way; a
    /// game that cannot be marked is left as it is.
    fn begin_replacing(&self) -> Result<(), SinkError> {
        let mut marked = self.marked.lock().unwrap_or_else(|e| e.into_inner());
        let ok = *marked.get_or_insert_with(|| self.counter.events.before_replace());
        if ok {
            Ok(())
        } else {
            Err(SinkError::Fatal("The install record could not be switched to updating".into()))
        }
    }
}

impl FetchSink for LooseSink<'_> {
    fn process(&self, item: &FetchItem, body: Vec<u8>) -> Result<u64, SinkError> {
        if self.cancel.load(Ordering::SeqCst) {
            return Err(SinkError::Fatal("cancelled".into()));
        }
        let file = &self.files[item.id as usize];
        tact::blte_verify(&body, &file.encoded).map_err(SinkError::Retry)?;
        let relative = safe_relative(&file.path).ok_or_else(|| SinkError::Fatal(format!("unsafe path {}", file.path)))?;
        let dest = self.root.join(relative);
        if let Some(parent) = dest.parent() {
            fs::create_dir_all(parent).map_err(|e| SinkError::Fatal(format!("Could not create {}: {e}", parent.display())))?;
        }
        let tmp = dest.with_file_name(format!(".{}.droiddeck-part", dest.file_name().unwrap_or_default().to_string_lossy()));
        let out = File::create(&tmp).map_err(|e| SinkError::Fatal(format!("Could not write {}: {e}", file.path)))?;
        let mut out = CancelWriter(BufWriter::new(out), self.cancel);
        let decoded = tact::blte_decode(&mut BufReader::new(&body[..]), &mut out);
        let finished = out.0.into_inner().map_err(|e| e.to_string()).and_then(|f| f.sync_all().map_err(|e| e.to_string()));
        let (sum, len) = match decoded {
            Ok(v) => v,
            Err(e) => {
                let _ = fs::remove_file(&tmp);
                if self.cancel.load(Ordering::SeqCst) {
                    return Err(SinkError::Fatal("cancelled".into()));
                }
                return Err(if e.starts_with("write") { SinkError::Fatal(format!("{}: {e}", file.path)) } else { SinkError::Retry(e) });
            }
        };
        if let Err(e) = finished {
            let _ = fs::remove_file(&tmp);
            return Err(SinkError::Fatal(format!("Could not write {}: {e}", file.path)));
        }
        if sum != file.content || len != file.size {
            let _ = fs::remove_file(&tmp);
            return Err(SinkError::Retry(format!("{} does not match the manifest", file.path)));
        }
        if self.cancel.load(Ordering::SeqCst) {
            let _ = fs::remove_file(&tmp);
            return Err(SinkError::Fatal("cancelled".into()));
        }
        if let Err(e) = self.begin_replacing() {
            let _ = fs::remove_file(&tmp);
            return Err(e);
        }
        if self.cancel.load(Ordering::SeqCst) {
            let _ = fs::remove_file(&tmp);
            return Err(SinkError::Fatal("cancelled".into()));
        }
        fs::rename(&tmp, &dest).map_err(|e| SinkError::Fatal(format!("Could not place {}: {e}", file.path)))?;
        self.counter.add(file.blob, 1);
        Ok(file.blob)
    }
}

fn options(req: &Request, label: &str) -> FetchOptions {
    let cores = std::thread::available_parallelism().map(|n| n.get()).unwrap_or(2);
    FetchOptions {
        max_workers: req.max_workers,
        per_host_cap: req.max_workers,
        timeout: REQUEST_TIMEOUT,
        headers: vec![("User-Agent".to_string(), crate::amazon::net::user_agent())],
        ca_bundle_path: req.ca_bundle.clone(),
        process_workers: req.process_workers.max(cores / 2).max(1),
        label: label.to_string(),
        stream: false,
        body_limit: None,
        ..FetchOptions::default()
    }
}

/// An archive index the CDN serves is well under a megabyte or two. The same bytes are reserved against
/// the in-flight budget before the request is sent, so what a body can buffer is what was admitted.
const MAX_INDEX_BYTES: u64 = 8 << 20;

/// The size given to a standalone file nothing listed.
const UNKNOWN_SIZE_GUESS: u64 = 1 << 20;

/// What a standalone file nothing listed may buffer.
const UNKNOWN_BLOB_LIMIT: u64 = 64 << 20;

/// What a standalone request reserves against the in-flight budget, and the most its body may buffer:
/// the listed size with room for the BLTE framing, or a fixed allowance when no size was listed.
fn standalone_reserve(size: u64) -> u64 {
    if size == UNKNOWN_SIZE_GUESS {
        UNKNOWN_BLOB_LIMIT
    } else {
        size.saturating_add(size / 8).saturating_add(1 << 20)
    }
}

fn index_limit(_: &FetchItem) -> Option<u64> {
    Some(MAX_INDEX_BYTES)
}

fn blob_limit(item: &FetchItem) -> Option<u64> {
    Some(item.reserve)
}

fn locate(items: &mut [Item], loose: &mut [Loose], archives: &[String], index_dir: &Path) -> Result<(), Stop> {
    items.sort_by(|a, b| a.key.cmp(&b.key));
    let mut loose_by: HashMap<Key, Vec<usize>> = HashMap::new();
    for (i, l) in loose.iter().enumerate() {
        loose_by.entry(l.encoded).or_default().push(i);
    }
    let mut remaining = items.len() + loose.len();
    for (n, archive) in archives.iter().enumerate() {
        if remaining == 0 {
            break;
        }
        let data = fs::read(index_dir.join(format!("{archive}.index"))).map_err(|e| Stop::Failed(format!("CDN index {archive}: {e}")))?;
        tact::archive_index(&data, |key, size, offset| {
            if let Ok(i) = items.binary_search_by(|it| it.key.cmp(key)) {
                if items[i].archive < 0 {
                    items[i].archive = n as i32;
                    items[i].offset = offset;
                    items[i].size = size;
                    remaining -= 1;
                }
            }
            if let Some(same) = loose_by.remove(key) {
                for i in same {
                    loose[i].archive = n as i32;
                    loose[i].offset = offset;
                    loose[i].blob = size;
                    remaining -= 1;
                }
            }
            remaining > 0
        })
        .map_err(|e| Stop::Failed(format!("CDN index {archive}: {e}")))?;
    }
    Ok(())
}

pub fn run(req: &Request, cancel: &AtomicBool, ev: &dyn Events) -> Result<Finished, Stop> {
    let started = Instant::now();
    ev.status("Asking Blizzard for the build…");
    let live = live(&req.product, &req.region, cancel)?;
    let layout = layout(&live.product_config(cancel)?).map_err(Stop::Failed)?;
    let offered = layout.locales.is_empty() || layout.locales.contains(&req.locale);
    if !offered && req.keep_locale {
        return Err(Stop::Failed(format!("The installed language {} is not offered by this build", req.locale)));
    }
    let locale = if offered { req.locale.clone() } else { "enUS".to_string() };
    let tags = layout.tag_string(&req.region, &locale);
    ev.log(&format!(
        "{} version={} build={} tags=\"{tags}\" containerless={}",
        req.product, live.version, live.build_config, layout.containerless
    ));
    cancelled(cancel)?;

    let build_text = live.fetch("config", &live.build_config, cancel)?;
    let cdn_text = live.fetch("config", &live.cdn_config, cancel)?;
    let build = Config::parse(&text(build_text.clone()));
    let cdn = Config::parse(&text(cdn_text.clone()));
    let install_key = build.encoded("install").ok_or_else(|| Stop::Failed("The build names no install manifest".into()))?;
    let encoding_key = build.encoded("encoding").ok_or_else(|| Stop::Failed("The build names no encoding table".into()))?;

    ev.status("Reading the build's file lists…");
    let install = InstallManifest::parse(
        &tact::blte_decode_bytes(&live.fetch("data", &hex(&install_key), cancel)?).map_err(|e| Stop::Failed(format!("install manifest: {e}")))?,
    )
    .map_err(|e| Stop::Failed(format!("install manifest: {e}")))?;
    let wanted_loose = install.select(&tags);
    let root_key = build.first("root").and_then(key_from_hex);
    let encoding = tact::blte_decode_bytes(&live.fetch("data", &hex(&encoding_key), cancel)?)
        .map_err(|e| Stop::Failed(format!("encoding table: {e}")))?;
    cancelled(cancel)?;
    let mut lookup: Vec<Key> = wanted_loose.iter().map(|e| e.content).collect();
    lookup.extend(root_key);
    let encoded = tact::encoding_lookup(&encoding, &lookup).map_err(|e| Stop::Failed(format!("encoding table: {e}")))?;
    drop(encoding);

    let flavor = if layout.subfolder.is_empty() { req.game_dir.clone() } else { req.game_dir.join(&layout.subfolder) };
    let data_root = req.game_dir.join(layout.data_dir.trim_matches('/'));
    let storage_dir = data_root.join("data");
    let index_dir = data_root.join("indices");

    ev.status("Checking files…");
    let total_loose: u64 = wanted_loose.iter().map(|e| e.size).sum();
    let mut checked = 0u64;
    let mut loose: Vec<Loose> = Vec::new();
    let mut loose_keys: Vec<Key> = Vec::new();
    for (n, entry) in wanted_loose.iter().enumerate() {
        let (ekey, _) = *encoded.get(&entry.content).ok_or_else(|| Stop::Failed(format!("{} is missing from the encoding table", entry.path)))?;
        loose_keys.push(ekey);
        let path = flavor.join(safe_relative(&entry.path).ok_or_else(|| Stop::Failed(format!("unsafe path {}", entry.path)))?);
        let same = fs::metadata(&path).map(|m| m.is_file() && m.len() == entry.size).unwrap_or(false)
            && md5_file(&path, cancel) == Some(entry.content);
        cancelled(cancel)?;
        if !same {
            loose.push(Loose { path: entry.path.clone(), content: entry.content, encoded: ekey, size: entry.size, archive: -1, offset: 0, blob: 0 });
        }
        checked += entry.size;
        ev.checking(checked, total_loose, (n + 1) as u32, wanted_loose.len() as u32);
    }
    loose_keys.sort_unstable();

    let mut items: Vec<Item> = Vec::new();
    let mut reused_bytes = 0u64;
    let writer = if layout.containerless {
        None
    } else {
        let w = Writer::open(&storage_dir).map_err(Stop::Failed)?;
        for (name, values) in &build.values {
            if name == "size" || values.len() != 2 || !tact::is_key_hex(&values[0]) || !tact::is_key_hex(&values[1]) {
                continue;
            }
            if let Some(key) = key_from_hex(&values[1]) {
                let size = build.get(&format!("{name}-size")).last().and_then(|s| s.parse().ok()).unwrap_or(0);
                items.push(Item { key, size, archive: -1, offset: 0, full: true });
            }
        }
        if let Some((rkey, _)) = root_key.and_then(|r| encoded.get(&r)) {
            items.push(Item { key: *rkey, size: 0, archive: -1, offset: 0, full: false });
        }
        let special: Vec<Key> = items.iter().map(|i| i.key).collect();
        let download_key = build.encoded("download").ok_or_else(|| Stop::Failed("The build names no download manifest".into()))?;
        let download_data = tact::blte_decode_bytes(&live.fetch("data", &hex(&download_key), cancel)?)
            .map_err(|e| Stop::Failed(format!("download manifest: {e}")))?;
        let download = DownloadManifest::parse(&download_data).map_err(|e| Stop::Failed(format!("download manifest: {e}")))?;
        let mask = tact::select(&tags, &download.tags, download.count);
        for i in 0..download.count {
            if !tact::selected(&mask, i) {
                continue;
            }
            let key = download.key(i);
            if loose_keys.binary_search(&key).is_ok() || special.contains(&key) {
                continue;
            }
            items.push(Item { key, size: download.size(i), archive: -1, offset: 0, full: false });
        }
        let listed = items.len();
        // What the game already holds still counts toward its installed size, once per distinct file.
        let mut held: HashMap<Key, u64> = HashMap::new();
        for i in items.iter().filter(|i| w.contains(&i.key)) {
            held.entry(i.key).or_insert(i.size);
        }
        reused_bytes = held.values().sum();
        items.retain(|i| !w.contains(&i.key));
        items.sort_by(|a, b| a.key.cmp(&b.key));
        items.dedup_by(|a, b| a.key == b.key);
        ev.log(&format!("storage files={listed} to_fetch={} update={}", items.len(), w.is_update()));
        Some(Mutex::new(w))
    };
    cancelled(cancel)?;

    let archives: Vec<String> = cdn.get("archives").to_vec();
    if !items.is_empty() || loose.iter().any(|l| l.archive < 0) {
        ev.status("Fetching the download indexes…");
        fs::create_dir_all(&index_dir).map_err(|e| Stop::Failed(format!("Could not create the index folder: {e}")))?;
        // A cached index that does not parse (cut short by an interrupted write) is fetched again.
        let usable = |a: &String| fs::read(index_dir.join(format!("{a}.index"))).is_ok_and(|d| tact::archive_index(&d, |_, _, _| false).is_ok());
        let missing: Vec<&String> = archives.iter().filter(|a| !usable(a)).collect();
        if !missing.is_empty() {
            struct IndexSink<'a> {
                names: &'a [&'a String],
                dir: &'a Path,
            }
            impl FetchSink for IndexSink<'_> {
                fn process(&self, item: &FetchItem, body: Vec<u8>) -> Result<u64, SinkError> {
                    let name = self.names[item.id as usize];
                    tact::archive_index(&body, |_, _, _| false).map_err(SinkError::Retry)?;
                    let dest = self.dir.join(format!("{name}.index"));
                    let tmp = self.dir.join(format!("{name}.index.part"));
                    fs::write(&tmp, &body).and_then(|_| fs::rename(&tmp, &dest)).map_err(|e| SinkError::Fatal(format!("{name}.index: {e}")))?;
                    Ok(body.len() as u64)
                }
            }
            let fetch: Vec<FetchItem> = missing
                .iter()
                .enumerate()
                .map(|(n, a)| FetchItem { id: n as u64, urls: live.urls("data", a, ".index"), reserve: MAX_INDEX_BYTES, range: None })
                .collect();
            let log = |line: &str| ev.log(line);
            let done = AtomicUsize::new(0);
            let total = missing.len();
            let outcome = run_fetch(
                fetch,
                &live.servers,
                &FetchOptions { body_limit: Some(index_limit), ..options(req, "battlenet-index") },
                &IndexSink { names: &missing, dir: &index_dir },
                cancel,
                &|_, _| {
                    let n = done.fetch_add(1, Ordering::Relaxed) + 1;
                    ev.checking(n as u64, total as u64, n as u32, total as u32);
                },
                &log,
            );
            cancelled(cancel)?;
            if let Some(e) = outcome.error {
                return Err(Stop::Failed(format!("The download indexes could not be fetched: {e}")));
            }
        }
        locate(&mut items, &mut loose, &archives, &index_dir)?;
        for item in items.iter_mut().filter(|i| i.archive < 0 && i.size == 0) {
            item.size = UNKNOWN_SIZE_GUESS;
        }
        for l in loose.iter_mut().filter(|l| l.archive < 0) {
            l.blob = l.size.max(1);
        }
    }
    cancelled(cancel)?;

    let storage_bytes: u64 = items.iter().map(|i| i.size).sum();
    let loose_bytes: u64 = loose.iter().map(|l| l.blob).sum();
    let total = storage_bytes + loose_bytes;
    ev.sizes(total, checked + storage_bytes + reused_bytes);
    // Disk is spent at the files' decoded size, beside the copies an update replaces; the download
    // totals above stay in encoded bytes.
    let loose_on_disk: u64 = loose.iter().map(|l| l.size.max(l.blob)).sum();
    let needed = storage_bytes + loose_on_disk;
    // A containerless game with nothing left to download only has the build and flavor files to write;
    // a storage game still publishes its replacement indexes beside the old ones.
    let spare = if layout.containerless && loose.is_empty() { METADATA_SPARE } else { SPARE };
    if let Some(free) = free_bytes(&req.game_dir) {
        if free < needed + spare {
            return Err(Stop::Failed(format!("Not enough free space: need {}, only {} free", gib(needed + spare), gib(free))));
        }
    }
    ev.log(&format!(
        "plan storage_files={} storage_bytes={storage_bytes} loose_files={} loose_bytes={loose_bytes} archives={}",
        items.len(),
        loose.len(),
        archives.len()
    ));

    let counter = Counter {
        events: ev,
        done: AtomicU64::new(0),
        total: total.max(1),
        files: AtomicUsize::new(0),
        files_total: items.len() + loose.len(),
        last: AtomicU64::new(0),
        publishing: Mutex::new(()),
        started: Instant::now(),
    };
    ev.status("Downloading…");
    let log = |line: &str| ev.log(line);
    if let Some(writer) = &writer {
        if !items.is_empty() {
            let planned = batches(&items);
            let fetch: Vec<FetchItem> = planned
                .iter()
                .enumerate()
                .map(|(n, (archive, start, end, members))| {
                    if *archive >= 0 {
                        FetchItem {
                            id: n as u64,
                            urls: live.urls("data", &archives[*archive as usize], ""),
                            reserve: end - start,
                            range: Some((*start, end - 1)),
                        }
                    } else {
                        let it = &items[members[0]];
                        FetchItem { id: n as u64, urls: live.urls("data", &hex(&it.key), ""), reserve: standalone_reserve(it.size), range: None }
                    }
                })
                .collect();
            ev.log(&format!("storage requests={}", fetch.len()));
            let sink = StorageSink { items: &items, batches: &planned, writer, counter: &counter };
            let outcome = run_fetch(fetch, &live.servers, &FetchOptions { body_limit: Some(blob_limit), ..options(req, "battlenet") }, &sink, cancel, &|_, _| {}, &log);
            cancelled(cancel)?;
            if let Some(e) = outcome.error {
                return Err(Stop::Failed(format!("The game data did not download: {e}")));
            }
        }
    }
    if !loose.is_empty() {
        fs::create_dir_all(&flavor).map_err(|e| Stop::Failed(format!("Could not create the game folder: {e}")))?;
        let fetch: Vec<FetchItem> = loose
            .iter()
            .enumerate()
            .map(|(n, l)| {
                if l.archive >= 0 {
                    FetchItem {
                        id: n as u64,
                        urls: live.urls("data", &archives[l.archive as usize], ""),
                        reserve: l.blob,
                        range: Some((l.offset, l.offset + l.blob - 1)),
                    }
                } else {
                    FetchItem { id: n as u64, urls: live.urls("data", &hex(&l.encoded), ""), reserve: standalone_reserve(l.blob), range: None }
                }
            })
            .collect();
        let sink = LooseSink { files: &loose, root: &flavor, counter: &counter, cancel, marked: Mutex::new(None) };
        let outcome = run_fetch(fetch, &live.servers, &FetchOptions { body_limit: Some(blob_limit), ..options(req, "battlenet-files") }, &sink, cancel, &|_, _| {}, &log);
        cancelled(cancel)?;
        if let Some(e) = outcome.error {
            return Err(Stop::Failed(format!("The game files did not download: {e}")));
        }
    }

    // The publication boundary: a cancel that came while nothing was left to download still wins, and an
    // update is marked as one before any index or build record changes, whether or not it downloaded.
    switch_record(ev, cancel)?;
    ev.status("Finishing the install…");
    let mut stored = 0;
    if let Some(writer) = writer {
        write_atomic(&data_root.join("config").join(split(&live.build_config)), &build_text)?;
        write_atomic(&data_root.join("config").join(split(&live.cdn_config)), &cdn_text)?;
        stored = writer.into_inner().map_err(|_| Stop::Failed("storage lock".into()))?.finish().map_err(Stop::Failed)?;
    }
    write_build_info(&req.game_dir, req, &live, &tags)?;
    if !layout.subfolder.is_empty() {
        write_atomic(&flavor.join(".flavor.info"), format!("Product Flavor!STRING:0\n{}\n", req.product).as_bytes())?;
    }
    ev.log(&format!("installed {} {} in {:.0}s storage_entries={stored}", req.product, live.version, started.elapsed().as_secs_f64()));
    Ok(Finished { version: live.version, build_config: live.build_config, layout, bytes: checked + storage_bytes + reused_bytes, files: wanted_loose.len(), locale })
}

const BUILD_INFO_HEADER: &str = "Branch!STRING:0|Active!DEC:1|Build Key!HEX:16|CDN Key!HEX:16|Install Key!HEX:16|IM Size!DEC:4|CDN Path!STRING:0|CDN Hosts!STRING:0|CDN Servers!STRING:0|Tags!STRING:0|Armadillo!STRING:0|Last Activated!STRING:0|Version!STRING:0|KeyRing!HEX:16|Product!STRING:0";

/// The `.build.info` table with `row` as `product`'s row. Other products' rows are kept, mapped by
/// column name from whatever layout the table had, so a table another program wrote keeps its values.
fn merge_build_info(old: Option<&str>, row: &str, product: &str) -> String {
    let names = |header: &str| header.split('|').map(|c| c.split('!').next().unwrap_or("").to_string()).collect::<Vec<_>>();
    let new_names = names(BUILD_INFO_HEADER);
    let mut rows: Vec<String> = Vec::new();
    if let Some(text) = old {
        let mut lines = text.lines();
        let old_names = names(lines.next().unwrap_or(""));
        for line in lines.filter(|l| !l.is_empty() && !l.starts_with('#')) {
            let fields: Vec<&str> = line.split('|').collect();
            let value = |name: &str| old_names.iter().position(|n| n == name).and_then(|i| fields.get(i)).copied().unwrap_or("");
            if value("Product") == product {
                continue;
            }
            rows.push(new_names.iter().map(|n| value(n)).collect::<Vec<_>>().join("|"));
        }
    }
    rows.push(row.to_string());
    let mut out = String::from(BUILD_INFO_HEADER);
    out.push('\n');
    for r in rows {
        out.push_str(&r);
        out.push('\n');
    }
    out
}

fn write_build_info(root: &Path, req: &Request, live: &Live, tags: &str) -> Result<(), Stop> {
    let row = [
        req.region.as_str(),
        "1",
        &live.build_config,
        &live.cdn_config,
        "",
        "",
        &live.path,
        &live.hosts.join(" "),
        &live.servers_field,
        tags,
        "",
        "",
        &live.version,
        &live.key_ring,
        &req.product,
    ]
    .join("|");
    let path = root.join(".build.info");
    let old = match fs::read_to_string(&path) {
        Ok(text) => Some(text),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => None,
        Err(e) => return Err(Stop::Failed(format!("Could not read .build.info: {e}"))),
    };
    write_atomic(&path, merge_build_info(old.as_deref(), &row, &req.product).as_bytes())
}

/// The live build and the launch layout of a product, for update checks and for launching a game
/// another program installed.
pub fn describe(product: &str, region: &str) -> Result<Value, String> {
    let cancel = AtomicBool::new(false);
    let stop = |s: Stop| match s {
        Stop::Failed(e) => e,
        Stop::Cancelled => "cancelled".into(),
    };
    let live = live(product, region, &cancel).map_err(stop)?;
    let layout = layout(&live.product_config(&cancel).map_err(stop)?)?;
    Ok(json!({
        "version": live.version, "buildConfig": live.build_config, "cdnConfig": live.cdn_config, "layout": layout.to_json(),
    }))
}

impl Finished {
    pub fn to_json(&self) -> Value {
        json!({
            "version": self.version, "buildConfig": self.build_config, "layout": self.layout.to_json(),
            "totalBytes": self.bytes, "files": self.files, "locale": self.locale,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_standalone_request_reserves_what_its_body_may_buffer() {
        let item = |size| FetchItem { id: 0, urls: Vec::new(), reserve: standalone_reserve(size), range: None };
        assert_eq!(blob_limit(&item(8 << 20)), Some((8 << 20) + (1 << 20) + (1 << 20)));
        assert_eq!(blob_limit(&item(UNKNOWN_SIZE_GUESS)), Some(UNKNOWN_BLOB_LIMIT));
        assert_eq!(index_limit(&item(0)), Some(MAX_INDEX_BYTES));
        assert_eq!(standalone_reserve(u64::MAX), u64::MAX);
    }

    #[test]
    fn batches_merge_neighbours_and_split_far_ones() {
        let item = |archive, offset, size| Item { key: [0; 16], size, archive, offset, full: false };
        let items = vec![item(0, 0, 100), item(0, 100, 50), item(0, 10_000_000, 10), item(1, 0, 5), item(-1, 0, 7)];
        let b = batches(&items);
        assert_eq!(b.len(), 4);
        assert_eq!((b[0].1, b[0].2, b[0].3.len()), (0, 150, 2));
        assert_eq!(b[3].0, -1);
    }

    #[test]
    fn layout_reads_windows_binaries() {
        let config = json!({
            "all": {"config": {"data_dir": "SC2Data/", "launch_arguments": ["-launch"],
                "opaque_product_specific": {"sso_launch_argument": "-sso=1"}, "supported_locales": ["enUS"]}},
            "platform": {"win": {"config": {"tags": ["Windows", "code"], "binaries": {"game": {
                "launch_arguments": ["-launch"], "relative_path": "Support/SC2Switcher.exe",
                "relative_path_64": "Support64/SC2Switcher_x64.exe"}}}}}
        });
        let l = layout(&config).unwrap();
        assert_eq!(l.exe, "Support64/SC2Switcher_x64.exe");
        assert_eq!(l.sso, "-sso=1");
        assert_eq!(l.data_dir, "SC2Data/");
        assert_eq!(l.tag_string("us", "enUS"), "Windows code US? enUS speech?:Windows code US? enUS text?");
    }

    struct Print<'a>(&'a AtomicBool, bool);

    impl Events for Print<'_> {
        fn log(&self, line: &str) {
            println!("log: {line}");
        }
        fn status(&self, text: &str) {
            println!("status: {text}");
            if self.1 && text.starts_with("Downloading") {
                self.0.store(true, Ordering::SeqCst);
            }
        }
        fn checking(&self, _: u64, _: u64, _: u32, _: u32) {}
        fn sizes(&self, pending: u64, total: u64) {
            println!("sizes: pending={pending} total={total}");
        }
        fn progress(&self, done: u64, total: u64, files: u32, files_total: u32) {
            if done == total || files % 500 == 0 {
                println!("progress: {done}/{total} files {files}/{files_total}");
            }
        }
        fn before_replace(&self) -> bool {
            true
        }
    }

    /// Installs DD_BNET_PRODUCT into DD_BNET_DIR from Blizzard's CDN (DD_BNET_PLAN=1 stops after planning).
    #[test]
    #[ignore]
    fn live_install() {
        let product = std::env::var("DD_BNET_PRODUCT").unwrap();
        let req = Request::from_json(&json!({
            "product": product, "uid": std::env::var("DD_BNET_UID").unwrap_or_else(|_| product.clone()),
            "region": "us", "locale": "enUS", "gameDir": std::env::var("DD_BNET_DIR").unwrap(), "maxWorkers": 16,
        }))
        .unwrap();
        let cancel = AtomicBool::new(false);
        let plan = std::env::var("DD_BNET_PLAN").is_ok();
        match run(&req, &cancel, &Print(&cancel, plan)) {
            Ok(done) => println!("done: {}", done.to_json()),
            Err(Stop::Cancelled) if plan => println!("planned"),
            Err(Stop::Cancelled) => panic!("cancelled"),
            Err(Stop::Failed(e)) => panic!("{e}"),
        }
    }

    struct Switching<'a>(&'a AtomicBool, bool, bool);

    impl Events for Switching<'_> {
        fn log(&self, _: &str) {}
        fn status(&self, _: &str) {}
        fn checking(&self, _: u64, _: u64, _: u32, _: u32) {}
        fn sizes(&self, _: u64, _: u64) {}
        fn progress(&self, _: u64, _: u64, _: u32, _: u32) {}
        fn before_replace(&self) -> bool {
            self.0.store(self.1, Ordering::SeqCst);
            self.2
        }
    }

    #[test]
    fn a_cancel_that_comes_while_the_record_is_switched_stops_publication() {
        let cancel = AtomicBool::new(false);
        assert!(matches!(switch_record(&Switching(&cancel, true, true), &cancel), Err(Stop::Cancelled)));
        cancel.store(false, Ordering::SeqCst);
        assert!(matches!(switch_record(&Switching(&cancel, false, true), &cancel), Ok(())));
        assert!(matches!(switch_record(&Switching(&cancel, false, false), &cancel), Err(Stop::Failed(_))));
    }

    #[test]
    fn a_cancelled_decode_stops_instead_of_being_retried_by_write_all() {
        use std::io::Write;
        let cancel = AtomicBool::new(true);
        let mut out = CancelWriter(Vec::new(), &cancel);
        let started = std::time::Instant::now();
        assert!(out.write_all(b"data").is_err());
        assert!(started.elapsed().as_secs() < 5);
        assert!(out.0.is_empty());
    }

    #[test]
    fn metadata_goes_to_https_mirrors_when_there_are_any() {
        let mixed = vec!["http://a/x".to_string(), "https://b/x".to_string()];
        assert_eq!(secure_first(mixed), vec!["https://b/x".to_string()]);
        let plain = vec!["http://a/x".to_string()];
        assert_eq!(secure_first(plain.clone()), plain);
    }

    #[test]
    fn build_info_rows_of_other_layouts_keep_their_values() {
        let old = "Branch!STRING:0|Active!DEC:1|Build Key!HEX:16|CDN Key!HEX:16|Version!STRING:0|Product!STRING:0\n\
                   us|1|aa|bb|1.2.3|wow\n\
                   us|1|cc|dd|9.9|hsb\n";
        let row = "us|1|ee|ff|||/tpr/x|h|s|tags|||2.0|ring|hsb";
        let merged = merge_build_info(Some(old), row, "hsb");
        let lines: Vec<&str> = merged.lines().collect();
        assert_eq!(lines.len(), 3);
        assert_eq!(lines[0], BUILD_INFO_HEADER);
        assert_eq!(lines[1], "us|1|aa|bb|||||||||1.2.3||wow");
        assert_eq!(lines[2], row);
        assert_eq!(merge_build_info(None, row, "hsb").lines().count(), 2);
    }

    #[test]
    fn unsafe_paths_are_refused() {
        assert!(safe_relative("../x").is_none());
        assert!(safe_relative("C:/x").is_none());
        assert_eq!(safe_relative("a//b/./c").unwrap(), PathBuf::from("a/b/c"));
    }
}
