use std::time::Duration;

use serde_json::{json, Value};

use super::net::{self, Body, Request};

const STORAGE_HOST: &str = "https://datastorage-public-service-liveegs.live.use1a.on.epicgames.com";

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

pub fn raw_write_links(access_token: &str, account_id: &str, app_name: &str, names: &[String]) -> Result<Value, String> {
    raw_write_links_with(
        || list(access_token, account_id, app_name),
        || write_links(access_token, account_id, app_name, names),
    )
}

fn raw_write_links_with(
    list_fn: impl FnOnce() -> Result<Vec<Value>, String>,
    links_fn: impl FnOnce() -> Result<Value, String>,
) -> Result<Value, String> {
    let files = list_fn()?;
    if cloud_mode(&files) != "raw" {
        return Err("Epic cloud changed to manifest mode".into());
    }
    links_fn()
}

fn normalize_path(name: &str) -> String {
    name.replace('\\', "/").to_ascii_lowercase()
}

pub fn latest_manifest<'a>(names: impl IntoIterator<Item = &'a str>) -> Option<String> {
    names
        .into_iter()
        .filter(|name| {
            let norm = normalize_path(name);
            norm.starts_with("manifests/") && norm.ends_with(".manifest")
        })
        .max_by_key(|name| normalize_path(name))
        .map(str::to_string)
}

pub fn is_mechanical(name: &str) -> bool {
    let norm = normalize_path(name);
    if norm.starts_with("manifests/") || norm.ends_with(".chunk") {
        return true;
    }
    ["chunks/", "chunksv2/", "chunksv3/", "chunksv4/", "chunksv5/"]
        .iter()
        .any(|prefix| norm.starts_with(prefix))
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
        let manifest_err = raw_write_links_with(
            || Ok(vec![json!({"name": r"Manifests\2026.01.01-00.00.00.MANIFEST"})]),
            || panic!("must not request write links in manifest mode"),
        )
        .unwrap_err();
        assert!(manifest_err.contains("manifest mode"));

        let ok = raw_write_links_with(
            || Ok(vec![json!({"name": "slot0.sav"})]),
            || Ok(json!({"slot0.sav": "https://upload"})),
        )
        .unwrap();
        assert_eq!(ok, json!({"slot0.sav": "https://upload"}));
    }
}
