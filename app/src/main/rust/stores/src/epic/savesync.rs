use std::collections::HashSet;
use std::time::{Duration, Instant};

use serde_json::{json, Value};

use super::manifest;
use super::net::{self, Body, PrefixResult, Request};

const STORAGE_HOST: &str = "https://datastorage-public-service-liveegs.live.use1a.on.epicgames.com";
const MANIFEST_MAGIC: [u8; 4] = manifest::BINARY_MAGIC.to_le_bytes();
const CHUNK_MAGIC: [u8; 4] = [0xa2, 0x3a, 0xfe, 0xb1];
const MAX_JSON_MANIFEST_PROBE: usize = 4 * 1024 * 1024;
const PROBE_CONCURRENCY: usize = 8;
const PROBE_READ_TIMEOUT: Duration = Duration::from_secs(5);
const PROBE_TOTAL_TIMEOUT: Duration = Duration::from_secs(10);

fn base(account_id: &str, app_name: &str) -> String {
    format!(
        "{STORAGE_HOST}/api/v1/access/egstore/savesync/{}/{}/",
        net::percent_encode(account_id),
        net::percent_encode(app_name)
    )
}

pub fn name_of(key: &str, app_name: &str) -> String {
    let norm = key.replace('\\', "/");
    let marker = format!("/{app_name}/");
    if let Some(at) = norm.find(&marker) {
        return key[at + marker.len()..].to_string();
    }
    let lead = format!("{app_name}/");
    if norm.starts_with(&lead) {
        key[lead.len()..].to_string()
    } else {
        key.to_string()
    }
}

pub fn read_listing(answer: &Value, app_name: &str) -> Vec<Value> {
    let Some(files) = answer.get("files").and_then(|f| f.as_object()) else {
        return Vec::new();
    };
    files
        .iter()
        .map(|(key, f)| {
            let modified = super::timefmt::iso_seconds(net::str_of(f, "lastModified"))
                .map(|s| s * 1000)
                .unwrap_or(-1);
            json!({
                "name": name_of(key, app_name),
                "modified": modified,
                "hash": net::str_of(f, "hash"),
                "readLink": net::str_of(f, "readLink"),
            })
        })
        .filter(|f| !net::str_of(f, "name").is_empty())
        .collect()
}

pub fn parse_listing(answer: &Value, app_name: &str) -> Result<Vec<Value>, String> {
    if !answer.get("files").is_some_and(Value::is_object) {
        return Err("Epic cloud list answer is missing files".into());
    }
    Ok(read_listing(answer, app_name))
}

pub fn list(access_token: &str, account_id: &str, app_name: &str) -> Result<Vec<Value>, String> {
    let url = base(account_id, app_name);
    let reply = net::send(Request::get(&url).bearer(access_token))?;
    if reply.status == 404 {
        return Ok(Vec::new());
    }
    if !reply.ok() {
        return Err(format!("Epic cloud list HTTP {}", reply.status));
    }
    let answer = reply.json().ok_or("Epic cloud list could not be read")?;
    parse_listing(&answer, app_name)
}

pub fn write_links(access_token: &str, account_id: &str, app_name: &str, names: &[String]) -> Result<Value, String> {
    let url = base(account_id, app_name);
    let body = json!({ "files": names }).to_string();
    let reply = net::send(Request::post(&url, Body::Json(body)).bearer(access_token))?;
    if !reply.ok() {
        return Err(format!("Epic cloud upload request HTTP {}", reply.status));
    }
    let answer = reply.json().ok_or("Epic cloud upload answer could not be read")?;
    let mut links = serde_json::Map::new();
    if let Some(files) = answer.get("files").and_then(|f| f.as_object()) {
        for (key, f) in files {
            let link = net::str_of(f, "writeLink");
            if !link.is_empty() {
                links.insert(name_of(key, app_name), json!(link));
            }
        }
    }
    Ok(Value::Object(links))
}

#[derive(Debug)]
pub enum WriteLinksResult {
    Links(Value),
    ManifestMode,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CandidateKind {
    Manifest,
    Chunk,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FileKind {
    Plain,
    Manifest,
    Chunk,
}

#[derive(Debug)]
pub struct ClassifiedListing {
    pub mode: &'static str,
    pub plain_files: Vec<Value>,
}

pub fn raw_write_links(access_token: &str, account_id: &str, app_name: &str, names: &[String]) -> Result<WriteLinksResult, String> {
    let deadline = Instant::now() + PROBE_TOTAL_TIMEOUT;
    raw_write_links_with(
        names,
        || list(access_token, account_id, app_name),
        |batch| probe_live_batch(batch, deadline),
        || write_links(access_token, account_id, app_name, names),
    )
}

fn raw_write_links_with(
    names: &[String],
    list_fn: impl FnOnce() -> Result<Vec<Value>, String>,
    mut probe_fn: impl FnMut(&[(&str, CandidateKind)]) -> Result<Vec<FileKind>, String>,
    links_fn: impl FnOnce() -> Result<Value, String>,
) -> Result<WriteLinksResult, String> {
    let files = list_fn()?;
    if find_confirmed_manifest(&files, &mut probe_fn)?.is_some() {
        return Ok(WriteLinksResult::ManifestMode);
    }
    let wanted: HashSet<String> = names.iter().map(|n| normalize_path(n)).collect();
    let matching_chunks: Vec<(&str, &str)> = files
        .iter()
        .filter_map(|f| {
            let name = net::str_of(f, "name");
            if is_chunk_candidate(name) && wanted.contains(&normalize_path(name)) {
                Some((name, net::str_of(f, "readLink")))
            } else {
                None
            }
        })
        .collect();
    if !matching_chunks.is_empty() {
        let mut probe_reqs = Vec::with_capacity(matching_chunks.len());
        for &(name, link) in &matching_chunks {
            if link.is_empty() {
                return Err(format!("Epic cloud listing has no download link for {name}"));
            }
            probe_reqs.push((link, CandidateKind::Chunk));
        }
        let kinds = probe_fn(&probe_reqs)?;
        if kinds.len() != matching_chunks.len() {
            return Err("Epic cloud probe returned an unexpected result count".into());
        }
        for ((name, _), kind) in matching_chunks.iter().zip(kinds) {
            if kind == FileKind::Chunk {
                return Err(format!("Epic cloud upload refused: remote file {name} is an Epic chunk"));
            }
        }
    }
    Ok(WriteLinksResult::Links(links_fn()?))
}

pub fn classify_listing(files: &[Value]) -> Result<ClassifiedListing, String> {
    let deadline = Instant::now() + PROBE_TOTAL_TIMEOUT;
    classify_listing_with(files, |batch| probe_live_batch(batch, deadline))
}

pub fn classify_listing_with(
    files: &[Value],
    mut probe_fn: impl FnMut(&[(&str, CandidateKind)]) -> Result<Vec<FileKind>, String>,
) -> Result<ClassifiedListing, String> {
    if find_confirmed_manifest(files, &mut probe_fn)?.is_some() {
        return Ok(ClassifiedListing {
            mode: "manifest",
            plain_files: Vec::new(),
        });
    }
    let mut chunk_indices = Vec::new();
    let mut chunk_reqs = Vec::new();
    for (idx, f) in files.iter().enumerate() {
        let name = net::str_of(f, "name");
        if is_chunk_candidate(name) {
            let link = net::str_of(f, "readLink");
            if link.is_empty() {
                return Err(format!("Epic cloud listing has no download link for {name}"));
            }
            chunk_indices.push(idx);
            chunk_reqs.push((link, CandidateKind::Chunk));
        }
    }
    let mut excluded = HashSet::new();
    if !chunk_reqs.is_empty() {
        let kinds = probe_fn(&chunk_reqs)?;
        if kinds.len() != chunk_indices.len() {
            return Err("Epic cloud probe returned an unexpected result count".into());
        }
        for (idx, kind) in chunk_indices.into_iter().zip(kinds) {
            if kind == FileKind::Chunk {
                excluded.insert(idx);
            }
        }
    }
    let plain_files = files
        .iter()
        .enumerate()
        .filter(|(idx, _)| !excluded.contains(idx))
        .map(|(_, f)| f.clone())
        .collect();
    Ok(ClassifiedListing {
        mode: "raw",
        plain_files,
    })
}

fn find_confirmed_manifest<'a>(
    files: &'a [Value],
    probe_fn: &mut impl FnMut(&[(&str, CandidateKind)]) -> Result<Vec<FileKind>, String>,
) -> Result<Option<&'a str>, String> {
    let mut candidates: Vec<&Value> = files
        .iter()
        .filter(|f| is_manifest_candidate(net::str_of(f, "name")))
        .collect();
    candidates.sort_by_key(|f| std::cmp::Reverse(normalize_path(net::str_of(f, "name"))));
    for candidate in candidates {
        let name = net::str_of(candidate, "name");
        let link = net::str_of(candidate, "readLink");
        if link.is_empty() {
            return Err(format!("Epic cloud listing has no download link for {name}"));
        }
        let kinds = probe_fn(&[(link, CandidateKind::Manifest)])?;
        let [kind] = kinds.as_slice() else {
            return Err("Epic cloud probe returned an unexpected result count".into());
        };
        if *kind == FileKind::Manifest {
            return Ok(Some(name));
        }
    }
    Ok(None)
}

fn probe_live_batch(requests: &[(&str, CandidateKind)], deadline: Instant) -> Result<Vec<FileKind>, String> {
    if requests.is_empty() {
        return Ok(Vec::new());
    }
    let remaining = || {
        let rem = deadline.saturating_duration_since(Instant::now());
        if rem.is_zero() {
            Err("Epic cloud probe timed out".to_string())
        } else {
            Ok(rem)
        }
    };
    let initial: Vec<(String, usize)> = requests.iter().map(|(url, _)| ((*url).to_string(), 4)).collect();
    let results = net::probe_prefixes(&initial, PROBE_CONCURRENCY, PROBE_READ_TIMEOUT, remaining()?);
    let mut out = Vec::with_capacity(requests.len());
    for ((url, kind), res) in requests.iter().zip(results) {
        let prefix = res?;
        let classified = match (kind, prefix) {
            (_, PrefixResult::Empty) => FileKind::Plain,
            (CandidateKind::Chunk, PrefixResult::Bytes { data, .. }) => {
                if data.starts_with(&CHUNK_MAGIC) {
                    FileKind::Chunk
                } else {
                    FileKind::Plain
                }
            }
            (CandidateKind::Manifest, PrefixResult::Bytes { data, truncated }) => {
                if data.starts_with(&MANIFEST_MAGIC) {
                    FileKind::Manifest
                } else if data.first().is_some_and(|b| *b == b'{' || b.is_ascii_whitespace()) && truncated {
                    let full_req = [((*url).to_string(), MAX_JSON_MANIFEST_PROBE + 1)];
                    let full = net::probe_prefixes(&full_req, 1, PROBE_READ_TIMEOUT, remaining()?)
                        .into_iter()
                        .next()
                        .ok_or("Epic cloud probe returned no result")??;
                    match full {
                        PrefixResult::Empty => FileKind::Plain,
                        PrefixResult::Bytes { truncated: true, .. } => {
                            return Err("Epic cloud manifest probe exceeded size limit".into());
                        }
                        PrefixResult::Bytes { data, truncated: false } => {
                            if data.len() > MAX_JSON_MANIFEST_PROBE {
                                return Err("Epic cloud manifest probe exceeded size limit".into());
                            }
                            if manifest::looks_like_json_manifest(&data) {
                                FileKind::Manifest
                            } else {
                                FileKind::Plain
                            }
                        }
                    }
                } else {
                    FileKind::Plain
                }
            }
        };
        out.push(classified);
    }
    Ok(out)
}

fn normalize_path(name: &str) -> String {
    name.replace('\\', "/").to_ascii_lowercase()
}

pub fn is_manifest_candidate(name: &str) -> bool {
    let norm = normalize_path(name);
    norm.starts_with("manifests/") && norm.ends_with(".manifest")
}

pub fn is_chunk_candidate(name: &str) -> bool {
    let norm = normalize_path(name);
    if norm.ends_with(".chunk") {
        return true;
    }
    ["chunks/", "chunksv2/", "chunksv3/", "chunksv4/", "chunksv5/"]
        .iter()
        .any(|prefix| norm.starts_with(prefix))
}

pub fn latest_manifest<'a>(names: impl IntoIterator<Item = &'a str>) -> Option<String> {
    names
        .into_iter()
        .filter(|name| is_manifest_candidate(name))
        .max_by_key(|name| normalize_path(name))
        .map(str::to_string)
}

pub fn is_mechanical(name: &str) -> bool {
    let norm = normalize_path(name);
    norm.starts_with("manifests/") || is_chunk_candidate(name)
}

pub fn plain_files(files: &[Value]) -> Vec<&Value> {
    files.iter().filter(|f| !is_mechanical(net::str_of(f, "name"))).collect()
}

pub fn cloud_mode(files: &[Value]) -> &'static str {
    if latest_manifest(files.iter().map(|f| net::str_of(f, "name"))).is_some() {
        "manifest"
    } else {
        "raw"
    }
}

pub fn read(link: &str) -> Result<Vec<u8>, String> {
    let reply = net::send(Request::get(link).read_timeout(Duration::from_secs(30)))?;
    if !reply.ok() {
        return Err(format!("Epic cloud download HTTP {}", reply.status));
    }
    Ok(reply.body)
}

pub fn write(link: &str, data: Vec<u8>) -> Result<(), String> {
    let reply = net::send(Request::put(link, Body::Bytes(data)))?;
    if !reply.ok() {
        return Err(format!("Epic cloud upload HTTP {}", reply.status));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_from_keys() {
        assert_eq!(name_of("acc/Fig/Saves/slot1.sav", "Fig"), "Saves/slot1.sav");
        assert_eq!(name_of(r"acc\Fig\Manifests\a.manifest", "Fig"), r"Manifests\a.manifest");
        assert_eq!(name_of("Fig/slot1.sav", "Fig"), "slot1.sav");
        assert_eq!(name_of("slot1.sav", "Fig"), "slot1.sav");
    }

    #[test]
    fn listing() {
        let answer = json!({"files": {
            "acc/Fig/a.sav": {"lastModified": "2024-05-01T10:00:00.000Z", "hash": "abc", "readLink": "https://r/a"},
            "acc/Fig/": {"lastModified": "", "hash": "", "readLink": ""}
        }});
        let files = read_listing(&answer, "Fig");
        assert_eq!(files.len(), 1);
        assert_eq!(files[0]["name"], "a.sav");
        assert_eq!(files[0]["modified"], 1_714_557_600_000i64);
        assert!(read_listing(&json!({}), "Fig").is_empty());
    }

    #[test]
    fn mechanical_files_and_cloud_mode_are_classified() {
        let manifest_files = vec![
            json!({"name": "manifests/2026.01.01-00.00.00.manifest"}),
            json!({"name": "manifests/2026.01.02-00.00.00.manifest"}),
            json!({"name": "ChunksV4/01/abc.chunk"}),
            json!({"name": "loose.sav"}),
        ];
        assert_eq!(cloud_mode(&manifest_files), "manifest");
        assert_eq!(
            latest_manifest(manifest_files.iter().map(|f| net::str_of(f, "name"))),
            Some("manifests/2026.01.02-00.00.00.manifest".into())
        );
        let plain = plain_files(&manifest_files);
        assert_eq!(plain.len(), 1);
        assert_eq!(plain[0]["name"], "loose.sav");
        assert_eq!(cloud_mode(&[json!({"name": "slot0.sav"})]), "raw");
        assert!(is_mechanical("Chunks/00/x"));
        assert!(is_mechanical("ChunksV5/99/y.chunk"));
        assert!(is_mechanical("custom/foo.chunk"));
        assert!(is_mechanical(r"Manifests\A.MANIFEST"));
        assert!(is_mechanical(r"CHUNKSV4\01\abc"));
        assert_eq!(cloud_mode(&[json!({"name": r"Manifests\A.MANIFEST"})]), "manifest");
        assert_eq!(
            latest_manifest([r"manifests\2024.01.01-00.00.00.manifest", "MANIFESTS/2025.01.01-00.00.00.MANIFEST"]).as_deref(),
            Some("MANIFESTS/2025.01.01-00.00.00.MANIFEST")
        );
        assert_eq!(
            read_listing(&json!({"files": {r"acc\Fig\Manifests\a.manifest": {}}}), "Fig")[0]["name"],
            r"Manifests\a.manifest"
        );
        assert_eq!(cloud_mode(&[json!({"name": "ChunksV4/01/abc.chunk"})]), "raw");
        assert!(plain_files(&[json!({"name": "ChunksV4/01/abc.chunk"})]).is_empty());
        assert!(!is_mechanical("Saves/slot0.sav"));
    }

    #[test]
    fn parse_listing_rejects_missing_or_invalid_files_map() {
        assert!(parse_listing(&json!({}), "Fig").is_err());
        assert!(parse_listing(&json!({"files": []}), "Fig").is_err());
        assert!(parse_listing(&json!({"files": null}), "Fig").is_err());
        assert!(parse_listing(&json!({"files": {}}), "Fig").unwrap().is_empty());
    }

    #[test]
    fn raw_write_links_refuses_manifest_cloud() {
        let res = raw_write_links_with(
            &["slot0.sav".into()],
            || Ok(vec![json!({"name": r"Manifests\2026.01.01-00.00.00.MANIFEST", "readLink": "https://r/m"})]),
            |_| Ok(vec![FileKind::Manifest]),
            || panic!("must not request write links in manifest mode"),
        )
        .unwrap();
        assert!(matches!(res, WriteLinksResult::ManifestMode));

        let ok = raw_write_links_with(
            &["slot0.sav".into()],
            || Ok(vec![json!({"name": "slot0.sav"})]),
            |_| panic!("must not probe plain files"),
            || Ok(json!({"slot0.sav": "https://upload"})),
        )
        .unwrap();
        assert!(matches!(ok, WriteLinksResult::Links(links) if links == json!({"slot0.sav": "https://upload"})));
    }

    #[test]
    fn classify_short_circuits_on_newest_manifest_without_probing_chunks() {
        let mut files = vec![
            json!({"name": "manifests/2026.01.02-00.00.00.manifest", "readLink": "https://r/m2"}),
            json!({"name": "manifests/2026.01.01-00.00.00.manifest", "readLink": "https://r/m1"}),
        ];
        for i in 0..300 {
            files.push(json!({"name": format!("ChunksV4/01/c{i}.chunk"), "readLink": format!("https://r/c{i}")}));
        }
        let mut seen = Vec::new();
        let res = classify_listing_with(&files, |batch| {
            for &(url, kind) in batch {
                seen.push((url.to_string(), kind));
            }
            Ok(batch.iter().map(|_| FileKind::Manifest).collect())
        })
        .unwrap();
        assert_eq!(res.mode, "manifest");
        assert!(res.plain_files.is_empty());
        assert_eq!(seen, vec![("https://r/m2".into(), CandidateKind::Manifest)]);
    }

    #[test]
    fn classify_keeps_fake_manifest_and_non_magic_chunks_while_checking_older_manifest() {
        let files = vec![
            json!({"name": r"Manifests\2026.01.02-00.00.00.MANIFEST", "readLink": "https://r/fake"}),
            json!({"name": r"manifests\2026.01.01-00.00.00.manifest", "readLink": "https://r/real"}),
            json!({"name": "ChunksV4/01/c0.chunk", "readLink": "https://r/c0"}),
        ];
        let mut seen = Vec::new();
        let res = classify_listing_with(&files, |batch| {
            Ok(batch
                .iter()
                .map(|&(url, kind)| {
                    seen.push((url.to_string(), kind));
                    if url == "https://r/real" {
                        FileKind::Manifest
                    } else {
                        FileKind::Plain
                    }
                })
                .collect())
        })
        .unwrap();
        assert_eq!(res.mode, "manifest");
        assert_eq!(
            seen,
            vec![
                ("https://r/fake".into(), CandidateKind::Manifest),
                ("https://r/real".into(), CandidateKind::Manifest),
            ]
        );

        let raw_files = vec![
            json!({"name": r"Manifests\fake.MANIFEST", "readLink": "https://r/fake"}),
            json!({"name": "manifests/game.sav", "readLink": "https://r/m-sav"}),
            json!({"name": r"CHUNKSV4\01\real.chunk", "readLink": "https://r/real-chunk"}),
            json!({"name": "Chunks/save.dat", "readLink": "https://r/chunks-save"}),
            json!({"name": "slot.chunk", "readLink": "https://r/slot-chunk"}),
        ];
        let mut raw_seen = Vec::new();
        let raw = classify_listing_with(&raw_files, |batch| {
            Ok(batch
                .iter()
                .map(|&(url, kind)| {
                    raw_seen.push((url.to_string(), kind));
                    if url == "https://r/real-chunk" {
                        FileKind::Chunk
                    } else {
                        FileKind::Plain
                    }
                })
                .collect())
        })
        .unwrap();
        assert_eq!(raw.mode, "raw");
        let kept: Vec<&str> = raw.plain_files.iter().map(|f| net::str_of(f, "name")).collect();
        assert_eq!(kept, vec![r"Manifests\fake.MANIFEST", "manifests/game.sav", "Chunks/save.dat", "slot.chunk"]);
        assert_eq!(raw_seen.len(), 4);
        assert!(raw_seen.iter().all(|(u, _)| u != "https://r/m-sav"));
    }

    #[test]
    fn classify_and_write_links_abort_on_missing_link_or_probe_error() {
        let missing = vec![json!({"name": "ChunksV4/01/c.chunk"})];
        assert!(classify_listing_with(&missing, |_| panic!("must not probe")).unwrap_err().contains("no download link"));

        let files = vec![json!({"name": "manifests/a.manifest", "readLink": "https://r/m"})];
        assert!(classify_listing_with(&files, |_| Err("HTTP 429".into())).unwrap_err().contains("429"));

        let err = raw_write_links_with(
            &["slot0.sav".into()],
            || Ok(files.clone()),
            |_| Err("probe timed out".into()),
            || panic!("must not call write_links on probe failure"),
        );
        assert!(err.is_err());
    }

    #[test]
    fn raw_write_links_refuses_same_name_chunk_and_skips_unrelated_chunks() {
        let files = vec![
            json!({"name": r"CHUNKSV4\01\c.chunk", "readLink": "https://r/c"}),
            json!({"name": "ChunksV4/01/other.chunk", "readLink": "https://r/other"}),
            json!({"name": "slot.chunk", "readLink": "https://r/slot"}),
        ];
        let mut probed = Vec::new();
        let err = raw_write_links_with(
            &["chunksv4/01/c.chunk".into()],
            || Ok(files.clone()),
            |batch| {
                probed.extend(batch.iter().map(|(u, _)| (*u).to_string()));
                Ok(vec![FileKind::Chunk])
            },
            || panic!("must not overwrite confirmed chunk"),
        );
        assert!(err.err().unwrap().contains("Epic chunk"));
        assert_eq!(probed, vec!["https://r/c".to_string()]);

        let mut probed2 = Vec::new();
        let ok = raw_write_links_with(
            &["slot.chunk".into()],
            || Ok(files),
            |batch| {
                probed2.extend(batch.iter().map(|(u, _)| (*u).to_string()));
                Ok(vec![FileKind::Plain])
            },
            || Ok(json!({"slot.chunk": "https://upload"})),
        )
        .unwrap();
        assert_eq!(probed2, vec!["https://r/slot".to_string()]);
        assert!(matches!(ok, WriteLinksResult::Links(links) if links == json!({"slot.chunk": "https://upload"})));
    }

    #[test]
    fn json_manifest_probe_rejects_exact_cap_plus_one_complete_body() {
        use std::io::{Read, Write};
        let pad = " ".repeat(MAX_JSON_MANIFEST_PROBE + 1 - 2);
        let body = format!("{{{pad}}}");
        assert_eq!(body.len(), MAX_JSON_MANIFEST_PROBE + 1);
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = std::thread::spawn(move || {
            for _ in 0..2 {
                let (mut stream, _) = listener.accept().unwrap();
                let mut buf = [0u8; 4096];
                let _ = stream.read(&mut buf);
                let head = format!(
                    "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: {}\r\n\r\n",
                    body.len()
                );
                let _ = stream.write_all(head.as_bytes());
                let _ = stream.write_all(body.as_bytes());
                let _ = stream.flush();
            }
        });
        let url = format!("http://{addr}/m.manifest");
        let files = vec![json!({"name": "manifests/m.manifest", "readLink": url})];
        let err = classify_listing(&files).unwrap_err();
        handle.join().unwrap();
        assert!(err.contains("exceeded size limit"), "unexpected error: {err}");
    }
}
