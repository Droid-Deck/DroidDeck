use std::time::Duration;

use serde_json::{json, Value};
use sha1::{Digest, Sha1 as Sha1Hasher};

use super::manifest::{self, FileEntry, PartRef};
use super::net::{self, Body, Request};
use super::saveformat::safe_save_path;

const STORAGE_HOST: &str = "https://datastorage-public-service-liveegs.live.use1a.on.epicgames.com";

fn base(account_id: &str, app_name: &str) -> String {
    format!(
        "{STORAGE_HOST}/api/v1/access/egstore/savesync/{}/{}/",
        net::percent_encode(account_id),
        net::percent_encode(app_name)
    )
}

pub fn name_of(key: &str, app_name: &str) -> String {
    let marker = format!("/{app_name}/");
    if let Some(at) = key.find(&marker) {
        return key[at + marker.len()..].to_string();
    }
    let lead = format!("{app_name}/");
    key.strip_prefix(&lead).unwrap_or(key).to_string()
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
    Ok(read_listing(&answer, app_name))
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

#[derive(Debug)]
pub struct AssembledFile {
    pub name: String,
    pub content: Vec<u8>,
    /// Lowercase hex of the manifest hash, empty when the manifest carried none.
    pub sha1: String,
}

const MAX_ASSEMBLED_BYTES: u64 = 512 * 1024 * 1024;

/// Builds save files from per-chunk contents supplied by `chunk_of`, joining each file's
/// parts in manifest order and checking its SHA-1 when the manifest carries one.
pub fn assemble(
    files: &[FileEntry],
    mut chunk_of: impl FnMut(&PartRef) -> Result<Vec<u8>, String>,
) -> Result<Vec<AssembledFile>, String> {
    assemble_limited(files, MAX_ASSEMBLED_BYTES, &mut chunk_of)
}

pub fn assemble_limited(
    files: &[FileEntry],
    max_total_bytes: u64,
    mut chunk_of: impl FnMut(&PartRef) -> Result<Vec<u8>, String>,
) -> Result<Vec<AssembledFile>, String> {
    let mut out = Vec::with_capacity(files.len());
    let mut total = 0u64;
    for file in files {
        if !safe_save_path(&file.path) {
            return Err(format!("manifest lists an unsafe save path: {}", file.path));
        }
        let mut content = Vec::new();
        for part in &file.parts {
            let data = chunk_of(part)?;
            let start = part.offset as usize;
            let end = start
                .checked_add(part.size as usize)
                .ok_or_else(|| format!("save file {} part range overflows", file.path))?;
            let slice = data.get(start..end).ok_or_else(|| {
                format!(
                    "save file {} needs bytes {}..{} but chunk {} holds {}",
                    file.path,
                    start,
                    end,
                    manifest::guid_text(&part.guid),
                    data.len()
                )
            })?;
            total = total
                .checked_add(slice.len() as u64)
                .filter(|&n| n <= max_total_bytes)
                .ok_or_else(|| format!("assembled saves exceed {max_total_bytes} bytes"))?;
            content.extend_from_slice(slice);
        }
        if content.len() as u64 != file.size {
            return Err(format!(
                "save file {} assembled to {} bytes, manifest says {}",
                file.path,
                content.len(),
                file.size
            ));
        }
        let sha1 = match file.sha1 {
            Some(expected) => {
                let got: [u8; 20] = Sha1Hasher::digest(&content).into();
                if got != expected {
                    return Err(format!("save file {} does not match its SHA-1", file.path));
                }
                manifest::sha1_hex(&expected)
            }
            None => String::new(),
        };
        out.push(AssembledFile { name: file.path.clone(), content, sha1 });
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_from_keys() {
        assert_eq!(name_of("acc/Fig/Saves/slot1.sav", "Fig"), "Saves/slot1.sav");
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
    fn assemble_checks_bounds_size_budget_and_sha1() {
        let entry = FileEntry {
            path: "slot0.sav".into(),
            sha1: Some(Sha1Hasher::digest(b"hello").into()),
            tags: Vec::new(),
            parts: vec![PartRef { guid: [1, 2, 3, 4], offset: 0, size: 5 }],
            size: 5,
        };
        assert!(assemble(&[entry.clone()], |_| Err("missing".into())).is_err());
        assert!(assemble(&[entry.clone()], |_| Ok(b"hi".to_vec())).is_err());
        let mut wrong_sha = entry.clone();
        wrong_sha.sha1 = Some([0; 20]);
        assert!(assemble(&[wrong_sha], |_| Ok(b"hello".to_vec())).is_err());
        let mut wrong_size = entry.clone();
        wrong_size.size = 6;
        assert!(assemble(&[wrong_size], |_| Ok(b"hello".to_vec())).is_err());
        assert!(assemble_limited(&[entry.clone()], 4, |_| Ok(b"hello".to_vec())).is_err());
        let mut no_sha = entry;
        no_sha.sha1 = None;
        let got = assemble(&[no_sha], |_| Ok(b"hello".to_vec())).unwrap();
        assert_eq!(got[0].content, b"hello");
        assert!(got[0].sha1.is_empty());
    }
}
