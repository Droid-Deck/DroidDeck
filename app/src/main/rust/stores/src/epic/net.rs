use std::sync::OnceLock;
use std::time::Duration;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

pub const USER_AGENT_PRODUCT: &str = "DroidDeck";

static APP_VERSION: OnceLock<String> = OnceLock::new();

pub fn set_app_version(version: &str) {
    let clean: String = version.trim().chars().filter(|c| !c.is_control()).collect();
    if !clean.is_empty() {
        let _ = APP_VERSION.set(clean);
    }
}

pub fn user_agent() -> String {
    let version = APP_VERSION
        .get()
        .map(String::as_str)
        .unwrap_or(crate::stores_jni::VERSION);
    format!("{USER_AGENT_PRODUCT}/{version}")
}

pub const EPIC_LAUNCHER_USER_AGENT: &str =
    "EpicGamesLauncher/15.17.1-22692490+++Portal+Release-Live Windows/10.0.19041.1.256.64bit";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Method {
    Get,
    Post,
    Put,
}

pub enum Body {
    Empty,
    Form(Vec<(String, String)>),
    Json(String),
    Bytes(Vec<u8>),
}

pub struct Request<'a> {
    pub method: Method,
    pub url: &'a str,
    pub bearer: Option<&'a str>,
    pub basic: Option<(&'a str, &'a str)>,
    pub body: Body,
    pub read_timeout: Duration,
    pub agent: Option<&'static str>,
}

impl<'a> Request<'a> {
    pub fn get(url: &'a str) -> Self {
        Request {
            method: Method::Get,
            url,
            bearer: None,
            basic: None,
            body: Body::Empty,
            read_timeout: Duration::from_secs(30),
            agent: None,
        }
    }

    pub fn post(url: &'a str, body: Body) -> Self {
        Request {
            method: Method::Post,
            body,
            ..Request::get(url)
        }
    }

    pub fn put(url: &'a str, body: Body) -> Self {
        Request {
            method: Method::Put,
            body,
            ..Request::get(url)
        }
    }

    pub fn agent(mut self, agent: &'static str) -> Self {
        self.agent = Some(agent);
        self
    }

    pub fn bearer(mut self, token: &'a str) -> Self {
        self.bearer = Some(token);
        self
    }

    pub fn basic(mut self, user: &'a str, password: &'a str) -> Self {
        self.basic = Some((user, password));
        self
    }

    pub fn read_timeout(mut self, timeout: Duration) -> Self {
        self.read_timeout = timeout;
        self
    }
}

pub struct Reply {
    pub status: u16,
    pub body: Vec<u8>,
}

impl Reply {
    pub fn ok(&self) -> bool {
        (200..300).contains(&self.status)
    }

    pub fn text(&self) -> String {
        String::from_utf8_lossy(&self.body).into_owned()
    }

    pub fn json(&self) -> Option<serde_json::Value> {
        if self.body.iter().all(|b| b.is_ascii_whitespace()) {
            return Some(serde_json::Value::Object(Default::default()));
        }
        serde_json::from_slice(&self.body).ok()
    }
}

const CONNECT_TIMEOUT: Duration = Duration::from_secs(30);
const WHOLE_REQUEST_CAP: Duration = Duration::from_secs(600);

pub fn send(request: Request<'_>) -> Result<Reply, String> {
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .map_err(|e| format!("runtime: {e}"))?;
    runtime.block_on(send_async(request))
}

#[derive(Debug, PartialEq, Eq)]
pub enum PrefixResult {
    Bytes { data: Vec<u8>, truncated: bool },
    Empty,
}

pub fn probe_prefixes(
    requests: &[(String, usize)],
    concurrency: usize,
    read_timeout: Duration,
    total_timeout: Duration,
) -> Vec<Result<PrefixResult, String>> {
    if requests.is_empty() {
        return Vec::new();
    }
    let runtime = match tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
    {
        Ok(rt) => rt,
        Err(e) => {
            let msg = format!("runtime: {e}");
            return (0..requests.len()).map(|_| Err(msg.clone())).collect();
        }
    };
    runtime.block_on(probe_prefixes_async(requests, concurrency, read_timeout, total_timeout))
}

async fn probe_prefixes_async(
    requests: &[(String, usize)],
    concurrency: usize,
    read_timeout: Duration,
    total_timeout: Duration,
) -> Vec<Result<PrefixResult, String>> {
    let client = match reqwest::Client::builder()
        .user_agent(user_agent())
        .connect_timeout(CONNECT_TIMEOUT.min(read_timeout))
        .read_timeout(read_timeout)
        .timeout(total_timeout.max(read_timeout))
        .no_gzip()
        .build()
    {
        Ok(client) => client,
        Err(e) => {
            let msg = format!("http client: {}", e.without_url());
            return (0..requests.len()).map(|_| Err(msg.clone())).collect();
        }
    };
    let semaphore = Arc::new(tokio::sync::Semaphore::new(concurrency.max(1)));
    let cancelled = Arc::new(AtomicBool::new(false));
    let mut set = tokio::task::JoinSet::new();
    for (idx, (url, limit)) in requests.iter().enumerate() {
        let client = client.clone();
        let permit_pool = semaphore.clone();
        let cancelled = cancelled.clone();
        let url = url.clone();
        let limit = *limit;
        set.spawn(async move {
            let Ok(_permit) = permit_pool.acquire_owned().await else {
                return (idx, Err("Epic cloud probe cancelled".to_string()));
            };
            if cancelled.load(Ordering::Acquire) {
                return (idx, Err("Epic cloud probe cancelled".to_string()));
            }
            let res = probe_one(&client, &url, limit).await;
            if res.is_err() {
                cancelled.store(true, Ordering::Release);
            }
            (idx, res)
        });
    }
    let mut out: Vec<Option<Result<PrefixResult, String>>> = (0..requests.len()).map(|_| None).collect();
    let mut aborted = false;
    let timed = tokio::time::timeout(total_timeout, async {
        while let Some(joined) = set.join_next().await {
            match joined {
                Ok((idx, res)) => {
                    let failed = res.is_err();
                    out[idx] = Some(res);
                    if failed {
                        cancelled.store(true, Ordering::Release);
                        set.abort_all();
                        aborted = true;
                        break;
                    }
                }
                Err(_) => {}
            }
        }
    })
    .await;
    if timed.is_err() {
        cancelled.store(true, Ordering::Release);
        set.abort_all();
    }
    let fallback = if aborted {
        "Epic cloud probe cancelled"
    } else {
        "Epic cloud probe timed out"
    };
    out.into_iter()
        .map(|slot| slot.unwrap_or_else(|| Err(fallback.into())))
        .collect()
}

async fn probe_one(client: &reqwest::Client, url: &str, limit: usize) -> Result<PrefixResult, String> {
    use reqwest::header::{ACCEPT_ENCODING, CONTENT_ENCODING, CONTENT_RANGE, RANGE};
    let mut use_range = limit > 0;
    let mut retried_without_range = false;
    loop {
        let mut builder = client.get(url).header(ACCEPT_ENCODING, "identity");
        if use_range {
            builder = builder.header(RANGE, format!("bytes=0-{}", limit.saturating_sub(1)));
        }
        let mut response = builder.send().await.map_err(describe)?;
        let status = response.status().as_u16();
        let content_encoding = response
            .headers()
            .get(CONTENT_ENCODING)
            .and_then(|v| v.to_str().ok())
            .map(|v| v.trim().to_ascii_lowercase());
        let identity_encoding = content_encoding
            .as_deref()
            .is_none_or(|enc| enc.is_empty() || enc == "identity");

        if status == 206 {
            if !use_range {
                return Err("Epic cloud probe received unexpected HTTP 206".into());
            }
            if !identity_encoding {
                if !retried_without_range {
                    use_range = false;
                    retried_without_range = true;
                    continue;
                }
                return Err("Epic cloud probe received encoded partial response".into());
            }
            let range_header = response
                .headers()
                .get(CONTENT_RANGE)
                .and_then(|v| v.to_str().ok())
                .ok_or("Epic cloud probe missing Content-Range")?;
            let (start, end, total) = parse_content_range(range_header)
                .ok_or("Epic cloud probe invalid Content-Range")?;
            if start != 0 {
                return Err("Epic cloud probe returned non-zero range offset".into());
            }
            let range_len = end.checked_sub(start).and_then(|d| d.checked_add(1)).ok_or("Epic cloud probe invalid Content-Range")?;
            if range_len < limit as u64 {
                if total.is_none() && !retried_without_range {
                    use_range = false;
                    retried_without_range = true;
                    continue;
                }
                if total.is_none() || total.is_some_and(|t| t > range_len) {
                    return Err("Epic cloud probe returned an incomplete range".into());
                }
            }
            let expected = range_len.min(limit as u64) as usize;
            let mut data = Vec::with_capacity(expected);
            let mut saw_extra = false;
            while let Some(chunk) = response.chunk().await.map_err(describe)? {
                if chunk.is_empty() {
                    continue;
                }
                if data.len() < limit {
                    let take = (limit - data.len()).min(chunk.len());
                    data.extend_from_slice(&chunk[..take]);
                    if chunk.len() > take {
                        saw_extra = true;
                        break;
                    }
                } else {
                    saw_extra = true;
                    break;
                }
            }
            if data.len() < expected {
                return Err("Epic cloud probe response was truncated".into());
            }
            let truncated = saw_extra
                || match total {
                    Some(t) => (data.len() as u64) < t,
                    None => range_len >= limit as u64,
                };
            return if data.is_empty() {
                Ok(PrefixResult::Empty)
            } else {
                Ok(PrefixResult::Bytes { data, truncated })
            };
        }

        if status == 200 {
            if !identity_encoding {
                return Err("Epic cloud probe received unsupported Content-Encoding".into());
            }
            let content_length = response.content_length();
            let mut data = Vec::with_capacity(limit.min(4096));
            let mut saw_extra = false;
            while let Some(chunk) = response.chunk().await.map_err(describe)? {
                if chunk.is_empty() {
                    continue;
                }
                if data.len() < limit {
                    let take = (limit - data.len()).min(chunk.len());
                    data.extend_from_slice(&chunk[..take]);
                    if chunk.len() > take {
                        saw_extra = true;
                        break;
                    }
                } else {
                    saw_extra = true;
                    break;
                }
            }
            if !saw_extra {
                if let Some(expected_len) = content_length {
                    if expected_len != data.len() as u64 {
                        return Err("Epic cloud probe response was truncated".into());
                    }
                }
                return if data.is_empty() {
                    Ok(PrefixResult::Empty)
                } else {
                    Ok(PrefixResult::Bytes { data, truncated: false })
                };
            }
            return Ok(PrefixResult::Bytes { data, truncated: true });
        }

        if status == 416 && use_range {
            let range_header = response
                .headers()
                .get(CONTENT_RANGE)
                .and_then(|v| v.to_str().ok())
                .unwrap_or("");
            if is_empty_content_range(range_header) {
                return Ok(PrefixResult::Empty);
            }
            if !retried_without_range {
                use_range = false;
                retried_without_range = true;
                continue;
            }
        }

        return Err(format!("Epic cloud probe HTTP {status}"));
    }
}

fn is_empty_content_range(header: &str) -> bool {
    let mut parts = header.trim().split_ascii_whitespace();
    matches!(
        (parts.next(), parts.next(), parts.next()),
        (Some(unit), Some("*/0"), None) if unit.eq_ignore_ascii_case("bytes")
    )
}

fn parse_content_range(header: &str) -> Option<(u64, u64, Option<u64>)> {
    let mut parts = header.trim().split_ascii_whitespace();
    let unit = parts.next()?;
    let spec = parts.next()?;
    if parts.next().is_some() || !unit.eq_ignore_ascii_case("bytes") {
        return None;
    }
    let (range, total_str) = spec.split_once('/')?;
    let total = if total_str == "*" {
        None
    } else {
        Some(total_str.parse::<u64>().ok()?)
    };
    let (start_str, end_str) = range.split_once('-')?;
    let start = start_str.parse::<u64>().ok()?;
    let end = end_str.parse::<u64>().ok()?;
    if start > end {
        return None;
    }
    if let Some(t) = total {
        if end >= t {
            return None;
        }
    }
    Some((start, end, total))
}

async fn send_async(request: Request<'_>) -> Result<Reply, String> {
    use reqwest::header::{ACCEPT, AUTHORIZATION, CONTENT_TYPE};
    let client = reqwest::Client::builder()
        .user_agent(request.agent.map(str::to_string).unwrap_or_else(user_agent))
        .connect_timeout(CONNECT_TIMEOUT)
        .read_timeout(request.read_timeout)
        .timeout(WHOLE_REQUEST_CAP)
        .build()
        .map_err(|e| format!("http client: {}", e.without_url()))?;
    let mut builder = match request.method {
        Method::Get => client.get(request.url),
        Method::Post => client.post(request.url),
        Method::Put => client.put(request.url),
    };
    if let Some(token) = request.bearer {
        builder = builder.header(AUTHORIZATION, format!("Bearer {token}"));
    }
    if let Some((user, password)) = request.basic {
        let pair = format!("{user}:{password}");
        builder = builder.header(AUTHORIZATION, format!("Basic {}", base64(pair.as_bytes())));
    }
    builder = match request.body {
        Body::Empty => builder,
        Body::Form(pairs) => builder
            .header(CONTENT_TYPE, "application/x-www-form-urlencoded")
            .header(ACCEPT, "application/json")
            .body(form_encode(&pairs)),
        Body::Json(text) => builder
            .header(CONTENT_TYPE, "application/json")
            .header(ACCEPT, "application/json")
            .body(text),
        Body::Bytes(bytes) => builder
            .header(CONTENT_TYPE, "application/octet-stream")
            .body(bytes),
    };
    let response = builder.send().await.map_err(describe)?;
    let status = response.status().as_u16();
    let body = response.bytes().await.map_err(describe)?.to_vec();
    Ok(Reply { status, body })
}

fn describe(err: reqwest::Error) -> String {
    let kind = if err.is_timeout() {
        "timed out"
    } else if err.is_connect() {
        "could not connect"
    } else if err.is_body() || err.is_decode() {
        "body could not be read"
    } else {
        "request failed"
    };
    format!("{kind}: {}", err.without_url())
}

pub fn percent_encode(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for b in text.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push('%');
            out.push(HEX_UPPER[(b >> 4) as usize] as char);
            out.push(HEX_UPPER[(b & 15) as usize] as char);
        }
    }
    out
}

const HEX_UPPER: &[u8; 16] = b"0123456789ABCDEF";

pub fn form_encode(pairs: &[(String, String)]) -> String {
    pairs
        .iter()
        .map(|(k, v)| format!("{}={}", percent_encode(k), percent_encode(v)))
        .collect::<Vec<_>>()
        .join("&")
}

pub fn base64(data: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for group in data.chunks(3) {
        let b0 = group[0] as u32;
        let b1 = group.get(1).copied().unwrap_or(0) as u32;
        let b2 = group.get(2).copied().unwrap_or(0) as u32;
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[(n >> 18) as usize & 63] as char);
        out.push(TABLE[(n >> 12) as usize & 63] as char);
        out.push(if group.len() > 1 { TABLE[(n >> 6) as usize & 63] as char } else { '=' });
        out.push(if group.len() > 2 { TABLE[n as usize & 63] as char } else { '=' });
    }
    out
}

pub fn origin(url: &str) -> String {
    let after_scheme = url.find("://").map(|i| i + 3).unwrap_or(0);
    let end = url[after_scheme..]
        .find(['/', '?', '#'])
        .map(|i| after_scheme + i)
        .unwrap_or(url.len());
    url[..end].to_string()
}

pub fn str_of<'v>(value: &'v serde_json::Value, key: &str) -> &'v str {
    value.get(key).and_then(|v| v.as_str()).unwrap_or("")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn percent_encoding_keeps_only_unreserved() {
        assert_eq!(percent_encode("abc-_.~XYZ09"), "abc-_.~XYZ09");
        assert_eq!(percent_encode("a b+c/d=e&f"), "a%20b%2Bc%2Fd%3De%26f");
        assert_eq!(percent_encode("é"), "%C3%A9");
    }

    #[test]
    fn form_values_are_encoded() {
        let body = form_encode(&[
            ("grant_type".into(), "refresh_token".into()),
            ("refresh_token".into(), "a+b/c=".into()),
        ]);
        assert_eq!(body, "grant_type=refresh_token&refresh_token=a%2Bb%2Fc%3D");
    }

    #[test]
    fn base64_matches_rfc4648_vectors() {
        assert_eq!(base64(b""), "");
        assert_eq!(base64(b"f"), "Zg==");
        assert_eq!(base64(b"fo"), "Zm8=");
        assert_eq!(base64(b"foo"), "Zm9v");
        assert_eq!(base64(b"foobar"), "Zm9vYmFy");
    }

    #[test]
    fn origin_is_scheme_and_host() {
        assert_eq!(origin("https://cdn.example.com/Builds/x?y=1"), "https://cdn.example.com");
        assert_eq!(origin("https://cdn.example.com"), "https://cdn.example.com");
    }

    #[test]
    fn user_agent_names_droiddeck() {
        assert!(user_agent().starts_with("DroidDeck/"));
    }

    fn spawn_http_sequence(replies: Vec<(&'static str, Vec<(&'static str, String)>, Vec<u8>, u64)>) -> (String, std::thread::JoinHandle<()>) {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = std::thread::spawn(move || {
            for (status, headers, body, delay_ms) in replies {
                let (mut stream, _) = listener.accept().unwrap();
                let mut buf = [0u8; 4096];
                let _ = stream.read(&mut buf);
                if delay_ms > 0 {
                    std::thread::sleep(Duration::from_millis(delay_ms));
                }
                let mut head = format!("HTTP/1.1 {status}\r\nConnection: close\r\n");
                for (k, v) in headers {
                    head.push_str(&format!("{k}: {v}\r\n"));
                }
                head.push_str("\r\n");
                let _ = stream.write_all(head.as_bytes());
                let _ = stream.write_all(&body);
                let _ = stream.flush();
            }
        });
        (format!("http://{addr}/item"), handle)
    }

    #[test]
    fn probe_handles_206_range_and_validation() {
        let (url, h) = spawn_http_sequence(vec![(
            "206 Partial Content",
            vec![("Content-Range", "bytes 0-3/100".into()), ("Content-Length", "4".into())],
            vec![0x0c, 0xc0, 0xbe, 0x44],
            0,
        )]);
        let res = probe_prefixes(&[(url, 4)], 2, Duration::from_secs(2), Duration::from_secs(4));
        h.join().unwrap();
        assert_eq!(res, vec![Ok(PrefixResult::Bytes { data: vec![0x0c, 0xc0, 0xbe, 0x44], truncated: true })]);

        let (url, h) = spawn_http_sequence(vec![(
            "206 Partial Content",
            vec![("Content-Range", "bytes 1-4/100".into()), ("Content-Length", "4".into())],
            vec![1, 2, 3, 4],
            0,
        )]);
        let res = probe_prefixes(&[(url, 4)], 1, Duration::from_secs(2), Duration::from_secs(4));
        h.join().unwrap();
        assert!(res[0].as_ref().unwrap_err().contains("non-zero"));

        let (url, h) = spawn_http_sequence(vec![(
            "206 Partial Content",
            vec![("Content-Range", "bytes 0-1/10".into()), ("Content-Length", "2".into())],
            vec![1, 2],
            0,
        )]);
        let res = probe_prefixes(&[(url, 4)], 1, Duration::from_secs(2), Duration::from_secs(4));
        h.join().unwrap();
        assert!(res[0].as_ref().unwrap_err().contains("incomplete range"));

        let (url, h) = spawn_http_sequence(vec![(
            "206 Partial Content",
            vec![("Content-Range", "bytes 0-3/100".into()), ("Content-Length", "4".into())],
            vec![1, 2],
            0,
        )]);
        let res = probe_prefixes(&[(url, 4)], 1, Duration::from_secs(2), Duration::from_secs(4));
        h.join().unwrap();
        assert!(res[0].is_err());

        let (url, h) = spawn_http_sequence(vec![(
            "206 Partial Content",
            vec![("Content-Length", "4".into())],
            vec![1, 2, 3, 4],
            0,
        )]);
        let res = probe_prefixes(&[(url, 4)], 1, Duration::from_secs(2), Duration::from_secs(4));
        h.join().unwrap();
        assert!(res[0].as_ref().unwrap_err().contains("Content-Range"));
    }

    #[test]
    fn probe_handles_200_416_429_and_timeout() {
        let big = vec![0x42u8; 64 * 1024];
        let (url, h) = spawn_http_sequence(vec![(
            "200 OK",
            vec![("Content-Length", big.len().to_string())],
            big,
            0,
        )]);
        let res = probe_prefixes(&[(url, 4)], 1, Duration::from_secs(2), Duration::from_secs(4));
        h.join().unwrap();
        assert_eq!(res, vec![Ok(PrefixResult::Bytes { data: vec![0x42; 4], truncated: true })]);

        let (url, h) = spawn_http_sequence(vec![(
            "200 OK",
            vec![("Content-Length", "2".into())],
            b"hi".to_vec(),
            0,
        )]);
        let res = probe_prefixes(&[(url, 4)], 1, Duration::from_secs(2), Duration::from_secs(4));
        h.join().unwrap();
        assert_eq!(res, vec![Ok(PrefixResult::Bytes { data: b"hi".to_vec(), truncated: false })]);

        let (url, h) = spawn_http_sequence(vec![(
            "200 OK",
            vec![("Content-Length", "10".into())],
            b"hi".to_vec(),
            0,
        )]);
        let res = probe_prefixes(&[(url, 4)], 1, Duration::from_secs(2), Duration::from_secs(4));
        h.join().unwrap();
        let err = res[0].as_ref().unwrap_err();
        assert!(err.contains("truncated") || err.contains("body could not be read"), "unexpected error: {err}");

        let (url, h) = spawn_http_sequence(vec![(
            "416 Range Not Satisfiable",
            vec![("Content-Range", "bytes */0".into())],
            Vec::new(),
            0,
        )]);
        let res = probe_prefixes(&[(url, 4)], 1, Duration::from_secs(2), Duration::from_secs(4));
        h.join().unwrap();
        assert_eq!(res, vec![Ok(PrefixResult::Empty)]);

        let (url, h) = spawn_http_sequence(vec![
            (
                "416 Range Not Satisfiable",
                vec![("Content-Range", "bytes */12".into())],
                Vec::new(),
                0,
            ),
            (
                "200 OK",
                vec![("Content-Length", "3".into())],
                b"abc".to_vec(),
                0,
            ),
        ]);
        let res = probe_prefixes(&[(url, 4)], 1, Duration::from_secs(2), Duration::from_secs(4));
        h.join().unwrap();
        assert_eq!(res, vec![Ok(PrefixResult::Bytes { data: b"abc".to_vec(), truncated: false })]);

        let (url, h) = spawn_http_sequence(vec![(
            "429 Too Many Requests",
            vec![("Content-Length", "0".into())],
            Vec::new(),
            0,
        )]);
        let res = probe_prefixes(&[(url, 4)], 1, Duration::from_secs(2), Duration::from_secs(4));
        h.join().unwrap();
        assert!(res[0].as_ref().unwrap_err().contains("HTTP 429"));

        let (url, h) = spawn_http_sequence(vec![(
            "200 OK",
            vec![("Content-Length", "4".into())],
            b"slow".to_vec(),
            400,
        )]);
        let res = probe_prefixes(&[(url, 4)], 1, Duration::from_secs(2), Duration::from_millis(80));
        assert!(res[0].as_ref().unwrap_err().contains("timed out"));
        let _ = h.join();
    }

    #[test]
    fn probe_rejects_ambiguous_206_encoded_200_retries_gzip_206_and_cancels_after_429() {
        use flate2::{write::GzEncoder, Compression};
        use std::io::{Read, Write};
        use std::sync::atomic::AtomicUsize;

        let (url, h) = spawn_http_sequence(vec![
            (
                "206 Partial Content",
                vec![("Content-Range", "bytes 0-1/*".into()), ("Content-Length", "2".into())],
                vec![0x0c, 0xc0],
                0,
            ),
            (
                "200 OK",
                vec![("Content-Length", "4".into())],
                vec![0x0c, 0xc0, 0xbe, 0x44],
                0,
            ),
        ]);
        let res = probe_prefixes(&[(url, 4)], 1, Duration::from_secs(2), Duration::from_secs(4));
        h.join().unwrap();
        assert_eq!(res, vec![Ok(PrefixResult::Bytes { data: vec![0x0c, 0xc0, 0xbe, 0x44], truncated: false })]);

        let (url, h) = spawn_http_sequence(vec![(
            "200 OK",
            vec![("Content-Encoding", "br".into()), ("Content-Length", "4".into())],
            vec![0x1b, 0x02, 0x00, 0x00],
            0,
        )]);
        let res = probe_prefixes(&[(url, 4)], 1, Duration::from_secs(2), Duration::from_secs(4));
        h.join().unwrap();
        assert!(res[0].as_ref().unwrap_err().contains("Content-Encoding"));

        let mut enc = GzEncoder::new(Vec::new(), Compression::default());
        enc.write_all(&[0x0c, 0xc0, 0xbe, 0x44]).unwrap();
        let gz = enc.finish().unwrap();
        let (url, h) = spawn_http_sequence(vec![
            (
                "206 Partial Content",
                vec![
                    ("Content-Encoding", "gzip".into()),
                    ("Content-Range", format!("bytes 0-{}/{}", gz.len() - 1, gz.len())),
                    ("Content-Length", gz.len().to_string()),
                ],
                gz,
                0,
            ),
            (
                "200 OK",
                vec![("Content-Length", "4".into())],
                vec![0x0c, 0xc0, 0xbe, 0x44],
                0,
            ),
        ]);
        let res = probe_prefixes(&[(url, 4)], 1, Duration::from_secs(2), Duration::from_secs(4));
        h.join().unwrap();
        assert_eq!(res, vec![Ok(PrefixResult::Bytes { data: vec![0x0c, 0xc0, 0xbe, 0x44], truncated: false })]);

        let hits = Arc::new(AtomicUsize::new(0));
        let hits_srv = hits.clone();
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let addr = listener.local_addr().unwrap();
        let stop = Arc::new(AtomicBool::new(false));
        let stop_srv = stop.clone();
        let srv = std::thread::spawn(move || {
            while !stop_srv.load(Ordering::Acquire) {
                match listener.accept() {
                    Ok((mut stream, _)) => {
                        hits_srv.fetch_add(1, Ordering::AcqRel);
                        let mut buf = [0u8; 4096];
                        let _ = stream.read(&mut buf);
                        let body = "HTTP/1.1 429 Too Many Requests\r\nConnection: close\r\nContent-Length: 0\r\n\r\n";
                        let _ = stream.write_all(body.as_bytes());
                        let _ = stream.flush();
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        std::thread::sleep(Duration::from_millis(5));
                    }
                    Err(_) => break,
                }
            }
        });
        let url = format!("http://{addr}/item");
        let reqs: Vec<(String, usize)> = (0..4).map(|i| (format!("{url}/{i}"), 4)).collect();
        let res = probe_prefixes(&reqs, 1, Duration::from_secs(2), Duration::from_secs(4));
        stop.store(true, Ordering::Release);
        srv.join().unwrap();
        assert_eq!(hits.load(Ordering::Acquire), 1);
        assert!(res[0].as_ref().unwrap_err().contains("HTTP 429"));
        assert!(res[1..].iter().all(|r| r.as_ref().unwrap_err().contains("cancelled")));
    }
}
