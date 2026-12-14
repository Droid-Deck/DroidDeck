//! Which depots to install: what the Steam client picks for a Windows game run through Proton
//! (DroidDeck maps Proton globally), from the app's PICS appinfo.
//!
//! - `config.oslist` empty or containing `windows`;
//! - `config.osarch` empty or `64`; depots marked `32` only when the set has no `64` depot;
//! - `config.language` empty or the client language (english when the game has no depot for the
//!   requested language but has english ones);
//! - `config.lowviolence` depots skipped;
//! - DLC depots (`dlcappid`) only when that DLC is owned;
//! - `depotfromapp` / `sharedinstall` depots are shared depots of another app (e.g. 228980
//!   Steamworks Common Redistributables) and go into that app's folder;
//! - the public branch's manifest gid, and the app's public `buildid`.

use crate::steam::vdf::KVNode;
use serde_json::{json, Value};
use std::collections::HashSet;

#[derive(Clone, Debug, Default, Eq, PartialEq)]
pub struct PlannedDepot {
    pub depot_id: u32,
    pub manifest_id: u64,
    pub size: u64,
    pub download: u64,
    pub dlc_app_id: u32,
}

#[derive(Clone, Debug, Default, Eq, PartialEq)]
pub struct SharedRef {
    pub depot_id: u32,
    pub from_app_id: u32,
}

#[derive(Clone, Debug, Default, Eq, PartialEq)]
pub struct SharedDepot {
    pub depot_id: u32,
    pub from_app_id: u32,
    pub manifest_id: u64,
    pub size: u64,
    pub download: u64,
    pub from_name: String,
    pub from_install_dir: String,
    pub from_build_id: u64,
}

#[derive(Clone, Debug, Default, Eq, PartialEq)]
pub struct AppPlan {
    pub app_id: u32,
    pub name: String,
    pub install_dir: String,
    pub build_id: u64,
    /// The language written to the app manifest (the requested one, or english, see above).
    pub language: String,
    /// The app ships a Linux build (`common.oslist`). The client installs it, not these Windows
    /// depots, unless the game is mapped to a Proton; the caller checks that mapping.
    pub linux_build: bool,
    /// `common.osarch` names arm64: on an arm64 device the client runs that Linux build natively.
    pub linux_arm64: bool,
    pub depots: Vec<PlannedDepot>,
    pub shared_refs: Vec<SharedRef>,
    pub shared: Vec<SharedDepot>,
}

impl AppPlan {
    pub fn install_bytes(&self) -> u64 {
        self.depots.iter().map(|d| d.size).sum::<u64>()
            + self.shared.iter().map(|d| d.size).sum::<u64>()
    }

    pub fn download_bytes(&self) -> u64 {
        self.depots.iter().map(|d| d.download).sum::<u64>()
            + self.shared.iter().map(|d| d.download).sum::<u64>()
    }

    pub fn to_json(&self) -> Value {
        json!({
            "ok": true,
            "appId": self.app_id,
            "name": self.name,
            "installDir": self.install_dir,
            "buildId": self.build_id,
            "language": self.language,
            "linuxBuild": self.linux_build,
            "linuxArm64": self.linux_arm64,
            "downloadBytes": self.download_bytes(),
            "installBytes": self.install_bytes(),
            "depots": self.depots.iter().map(|d| json!({
                "depotId": d.depot_id,
                "manifestId": d.manifest_id.to_string(),
                "size": d.size,
                "dlcAppId": d.dlc_app_id,
            })).collect::<Vec<_>>(),
            "shared": self.shared.iter().map(|d| json!({
                "depotId": d.depot_id,
                "fromAppId": d.from_app_id,
                "manifestId": d.manifest_id.to_string(),
                "size": d.size,
            })).collect::<Vec<_>>(),
        })
    }
}

/// `appinfo` as PICS delivers it: either the `appinfo` node itself or a root holding it.
pub fn appinfo_root(root: &KVNode) -> &KVNode {
    if root.name.eq_ignore_ascii_case("appinfo") {
        root
    } else {
        root.child("appinfo").unwrap_or(root)
    }
}

fn str_at(node: &KVNode, path: &[&str]) -> String {
    let mut cur = node;
    for key in path {
        match cur.child(key) {
            Some(next) => cur = next,
            None => return String::new(),
        }
    }
    if cur.is_object() {
        String::new()
    } else {
        cur.as_string("")
    }
}

fn uint_at(node: &KVNode, path: &[&str]) -> u64 {
    str_at(node, path).trim().parse().unwrap_or(0)
}

pub fn app_name(appinfo: &KVNode) -> String {
    str_at(appinfo, &["common", "name"])
}

pub fn app_type(appinfo: &KVNode) -> String {
    str_at(appinfo, &["common", "type"])
}

pub fn app_install_dir(appinfo: &KVNode) -> String {
    str_at(appinfo, &["config", "installdir"])
}

pub fn public_build_id(appinfo: &KVNode) -> u64 {
    uint_at(appinfo, &["depots", "branches", "public", "buildid"])
}

pub fn branch_build_id(appinfo: &KVNode, branch: &str) -> u64 {
    uint_at(appinfo, &["depots", "branches", branch, "buildid"])
}

/// The app's branches other than password-protected ones, for a picker: name, build, last update, description.
pub fn branches(appinfo: &KVNode) -> Vec<Value> {
    branches_for(appinfo, None)
}

/// [`branches`] that have a manifest for at least one of `os`'s depots: an old Windows-only patch is no use to a port
/// that runs the macOS build. The public branch is always kept.
pub fn branches_for(appinfo: &KVNode, os: Option<&str>) -> Vec<Value> {
    let Some(depots) = appinfo.child("depots") else {
        return Vec::new();
    };
    let Some(node) = depots.child("branches") else {
        return Vec::new();
    };
    let serves = |branch: &str| {
        let Some(os) = os else { return true };
        branch == "public"
            || depots.children.iter().any(|d| {
                d.name.parse::<u32>().is_ok() && os_ok(d.child("config"), os) && branch_manifest(d, branch).is_some()
            })
    };
    node.children
        .iter()
        .filter(|b| b.is_object() && str_at(b, &["pwdrequired"]) != "1" && serves(&b.name))
        .map(|b| {
            json!({
                "name": b.name,
                "buildId": uint_at(b, &["buildid"]),
                "updated": uint_at(b, &["timeupdated"]),
                "description": str_at(b, &["description"]),
            })
        })
        .collect()
}

/// Free to play / free app, as appinfo marks it.
pub fn is_free(appinfo: &KVNode) -> bool {
    str_at(appinfo, &["common", "freetogame"]) == "1"
        || str_at(appinfo, &["extended", "isfreeapp"]) == "1"
}

/// Public manifest gid, size and download size of one depot entry (new layout
/// `manifests.public { gid size download }`, or the old `manifests.public "<gid>"` + `maxsize`).
pub fn public_manifest(depot: &KVNode) -> Option<(u64, u64, u64)> {
    branch_manifest(depot, "public")
}

/// [`public_manifest`] for any unencrypted branch (`manifests.<branch>`).
pub fn branch_manifest(depot: &KVNode, branch: &str) -> Option<(u64, u64, u64)> {
    let public = depot.child("manifests")?.child(branch)?;
    if public.is_object() {
        let gid = uint_at(public, &["gid"]);
        if gid == 0 {
            return None;
        }
        let size = uint_at(public, &["size"]);
        let download = uint_at(public, &["download"]);
        Some((gid, size, download))
    } else {
        let gid = public.as_uint(0);
        if gid == 0 {
            return None;
        }
        Some((gid, uint_at(depot, &["maxsize"]), 0))
    }
}

/// A depot for every OS, or one whose `oslist` names `os` ("windows", "macos", "linux" or
/// "android"). An untagged depot is the Windows build's, so an Android plan takes only depots that
/// name Android.
fn os_ok(config: Option<&KVNode>, os: &str) -> bool {
    let oslist = config.map(|c| str_at(c, &["oslist"])).unwrap_or_default();
    if oslist.trim().is_empty() {
        return !os.eq_ignore_ascii_case("android");
    }
    oslist.split(',').any(|o| o.trim().eq_ignore_ascii_case(os))
}

fn arch_of(config: Option<&KVNode>) -> String {
    config
        .map(|c| str_at(c, &["osarch"]).trim().to_string())
        .unwrap_or_default()
}

fn language_of(config: Option<&KVNode>) -> String {
    config
        .map(|c| str_at(c, &["language"]).trim().to_ascii_lowercase())
        .unwrap_or_default()
}

fn low_violence(config: Option<&KVNode>) -> bool {
    config.is_some_and(|c| str_at(c, &["lowviolence"]) == "1")
}

struct Candidate<'a> {
    depot_id: u32,
    node: &'a KVNode,
    arch: String,
    language: String,
}

/// Applies the osarch preference and the language choice to a candidate set.
fn narrow<'a>(mut set: Vec<Candidate<'a>>, language: &str) -> Vec<Candidate<'a>> {
    if set.iter().any(|c| c.arch == "64") {
        set.retain(|c| c.arch != "32");
    }
    set.retain(|c| c.arch.is_empty() || c.arch == "64" || c.arch == "32");
    set.retain(|c| c.language.is_empty() || c.language == language);
    set
}

/// The language to install: the requested one when the game has a depot for it (or has no
/// language-tagged depots at all), else english when the game has english depots.
pub fn effective_language(appinfo: &KVNode, requested: &str) -> String {
    let requested = requested.trim().to_ascii_lowercase();
    let requested = if requested.is_empty() {
        "english".to_string()
    } else {
        requested
    };
    let Some(depots) = appinfo.child("depots") else {
        return requested;
    };
    let tags: HashSet<String> = depots
        .children
        .iter()
        .filter(|d| d.name.parse::<u32>().is_ok())
        .map(|d| language_of(d.child("config")))
        .filter(|l| !l.is_empty())
        .collect();
    language_from(&tags, requested)
}

fn language_from(tags: &HashSet<String>, requested: String) -> String {
    if tags.is_empty() || tags.contains(&requested) || !tags.contains("english") {
        requested
    } else {
        "english".to_string()
    }
}

/// Plans the app's own depots and lists the shared depots it references (resolved later with
/// [`resolve_shared`] from the owning apps' appinfo).
pub fn plan_app(
    app_id: u32,
    appinfo: &KVNode,
    owned_apps: &HashSet<u32>,
    owned_depots: Option<&HashSet<u32>>,
    language: &str,
) -> Result<AppPlan, String> {
    plan_app_for(app_id, appinfo, owned_apps, owned_depots, language, "windows", "public")
}

/// [`plan_app`] for another OS's build (a port that runs a game's macOS build) or another
/// unencrypted branch (an older version a port was made for).
pub fn plan_app_for(
    app_id: u32,
    appinfo: &KVNode,
    owned_apps: &HashSet<u32>,
    owned_depots: Option<&HashSet<u32>>,
    language: &str,
    os: &str,
    branch: &str,
) -> Result<AppPlan, String> {
    let appinfo = appinfo_root(appinfo);
    let os = if os.trim().is_empty() { "windows" } else { os.trim() };
    let branch = if branch.trim().is_empty() { "public" } else { branch.trim() };
    let mut plan = AppPlan {
        app_id,
        name: app_name(appinfo),
        install_dir: app_install_dir(appinfo),
        build_id: branch_build_id(appinfo, branch),
        linux_build: str_at(appinfo, &["common", "oslist"])
            .split(',')
            .any(|os| os.trim().eq_ignore_ascii_case("linux")),
        linux_arm64: {
            let arch = str_at(appinfo, &["common", "osarch"]).to_ascii_lowercase();
            arch.contains("arm64") || arch.contains("aarch64")
        },
        ..Default::default()
    };
    if plan.install_dir.is_empty() {
        return Err("appinfo has no installdir".to_string());
    }
    if !crate::steam::register::is_plain_name(&plan.install_dir) {
        return Err("appinfo installdir is not a plain folder name".to_string());
    }
    let Some(depots) = appinfo.child("depots") else {
        return Err("appinfo has no depots".to_string());
    };

    let mut own: Vec<Candidate> = Vec::new();
    let mut shared: Vec<Candidate> = Vec::new();
    for depot in &depots.children {
        let Ok(depot_id) = depot.name.parse::<u32>() else {
            continue;
        };
        if !depot.is_object() {
            continue;
        }
        let config = depot.child("config");
        if !os_ok(config, os) || low_violence(config) {
            continue;
        }
        let dlc = uint_at(depot, &["dlcappid"]) as u32;
        if dlc != 0 && !owned_apps.contains(&dlc) {
            continue;
        }
        let from_app = uint_at(depot, &["depotfromapp"]) as u32;
        let shared_install = str_at(depot, &["sharedinstall"]) == "1";
        let is_shared = from_app != 0 || shared_install;
        if !is_shared && owned_depots.is_some_and(|owned| !owned.contains(&depot_id)) {
            continue;
        }
        let candidate = Candidate {
            depot_id,
            node: depot,
            // Android depots name arm64 or armv7, which the 32/64-bit choice below knows nothing of.
            arch: if os.eq_ignore_ascii_case("android") { String::new() } else { arch_of(config) },
            language: language_of(config),
        };
        if is_shared {
            shared.push(candidate);
        } else if branch_manifest(depot, branch).is_some() {
            // Only a depot with a public manifest can be installed, so only those take part in
            // the language and architecture choice.
            own.push(candidate);
        }
    }

    let requested = language.trim().to_ascii_lowercase();
    let requested = if requested.is_empty() {
        "english".to_string()
    } else {
        requested
    };
    let tags: HashSet<String> = own
        .iter()
        .map(|c| c.language.clone())
        .filter(|l| !l.is_empty())
        .collect();
    let language = language_from(&tags, requested);
    plan.language = language.clone();

    for candidate in narrow(own, &language) {
        let Some((manifest_id, size, download)) = branch_manifest(candidate.node, branch) else {
            continue;
        };
        plan.depots.push(PlannedDepot {
            depot_id: candidate.depot_id,
            manifest_id,
            size,
            download,
            dlc_app_id: uint_at(candidate.node, &["dlcappid"]) as u32,
        });
    }
    for candidate in narrow(shared, &language) {
        let from_app = uint_at(candidate.node, &["depotfromapp"]) as u32;
        if from_app == 0 || from_app == app_id {
            continue;
        }
        plan.shared_refs.push(SharedRef {
            depot_id: candidate.depot_id,
            from_app_id: from_app,
        });
    }
    if plan.depots.is_empty() {
        crate::steam::log(&format!(
            "plan app={app_id} os={os} branch={branch}: no depot; depots seen={} owned_known={} owned={:?}",
            depots.children.iter().filter(|d| d.name.parse::<u32>().is_ok()).map(|d| d.name.clone()).collect::<Vec<_>>().join(","),
            owned_depots.is_some(),
            depots
                .children
                .iter()
                .filter_map(|d| d.name.parse::<u32>().ok())
                .filter(|id| owned_depots.is_some_and(|owned| owned.contains(id)))
                .collect::<Vec<_>>()
        ));
        if os != "windows" {
            return Err(format!("no_{os}_depot"));
        }
        // The client installs the Linux build of a game that has no Windows depot.
        return Err(if plan.linux_build {
            "linux_build".to_string()
        } else {
            "no installable Windows depot".to_string()
        });
    }
    Ok(plan)
}

/// Fills [`AppPlan::shared`] from the owning apps' appinfo (`lookup(from_app_id)`); a shared
/// depot without a public manifest there is left out. Fails when an owning app's appinfo could
/// not be fetched, so a plan never goes ahead without a shared depot it may need.
pub fn resolve_shared(
    plan: &mut AppPlan,
    lookup: &dyn Fn(u32) -> Option<KVNode>,
) -> Result<(), String> {
    plan.shared.clear();
    let mut cache: Vec<(u32, Option<KVNode>)> = Vec::new();
    for shared_ref in plan.shared_refs.clone() {
        let pos = match cache
            .iter()
            .position(|(id, _)| *id == shared_ref.from_app_id)
        {
            Some(pos) => pos,
            None => {
                cache.push((shared_ref.from_app_id, lookup(shared_ref.from_app_id)));
                cache.len() - 1
            }
        };
        let Some(info) = cache[pos].1.as_ref() else {
            return Err(format!(
                "appinfo unavailable for shared app {}",
                shared_ref.from_app_id
            ));
        };
        let info = appinfo_root(info);
        let Some(depot) = info
            .child("depots")
            .and_then(|d| d.child(&shared_ref.depot_id.to_string()))
        else {
            continue;
        };
        let Some((manifest_id, size, download)) = public_manifest(depot) else {
            continue;
        };
        let install_dir = app_install_dir(info);
        if !crate::steam::register::is_plain_name(&install_dir) {
            continue;
        }
        plan.shared.push(SharedDepot {
            depot_id: shared_ref.depot_id,
            from_app_id: shared_ref.from_app_id,
            manifest_id,
            size,
            download,
            from_name: app_name(info),
            from_install_dir: install_dir,
            from_build_id: public_build_id(info),
        });
    }
    Ok(())
}

#[cfg(test)]
pub mod tests {
    use super::*;

    /// Shaped like Brawlhalla's (291550) appinfo. Depot 291551/228988 gids and sizes and the
    /// build ids are the captured install's; `download` values and depots 291552-291556 are made
    /// up for the selection rules.
    pub const BRAWLHALLA: &str = r#""appinfo"
{
	"appid"		"291550"
	"common"
	{
		"name"		"Brawlhalla"
		"type"		"Game"
		"freetogame"		"1"
	}
	"config"
	{
		"installdir"		"Brawlhalla"
	}
	"depots"
	{
		"228988"
		{
			"config"
			{
				"oslist"		"windows"
			}
			"depotfromapp"		"228980"
			"sharedinstall"		"1"
		}
		"291551"
		{
			"config"
			{
				"oslist"		"windows"
			}
			"manifests"
			{
				"public"
				{
					"gid"		"4224536525702420323"
					"size"		"1565156559"
					"download"		"1521899507"
				}
			}
		}
		"291552"
		{
			"config"
			{
				"oslist"		"macos"
			}
			"manifests"
			{
				"public"
				{
					"gid"		"11"
					"size"		"5"
				}
			}
		}
		"291553"
		{
			"config"
			{
				"oslist"		"windows"
				"osarch"		"32"
			}
			"manifests"
			{
				"public"
				{
					"gid"		"12"
					"size"		"5"
				}
			}
		}
		"291554"
		{
			"config"
			{
				"oslist"		"windows"
				"osarch"		"64"
				"language"		"german"
			}
			"manifests"
			{
				"public"
				{
					"gid"		"13"
					"size"		"7"
				}
			}
		}
		"291555"
		{
			"config"
			{
				"lowviolence"		"1"
			}
			"manifests"
			{
				"public"		"14"
			}
			"maxsize"		"9"
		}
		"291556"
		{
			"dlcappid"		"291560"
			"manifests"
			{
				"public"
				{
					"gid"		"15"
					"size"		"3"
				}
			}
		}
		"branches"
		{
			"public"
			{
				"buildid"		"26465982"
			}
		}
	}
}
"#;

    pub const REDIST: &str = r#""appinfo"
{
	"appid"		"228980"
	"common"
	{
		"name"		"Steamworks Common Redistributables"
		"type"		"Config"
	}
	"config"
	{
		"installdir"		"Steamworks Shared"
	}
	"depots"
	{
		"228988"
		{
			"config"
			{
				"oslist"		"windows"
			}
			"manifests"
			{
				"public"
				{
					"gid"		"6645201662696499616"
					"size"		"29212173"
					"download"		"29212496"
				}
			}
		}
		"branches"
		{
			"public"
			{
				"buildid"		"24098430"
			}
		}
	}
}
"#;

    pub fn parse(text: &str) -> KVNode {
        crate::steam::vdf::parse_text(text.as_bytes()).unwrap()
    }

    #[test]
    fn picks_windows_64bit_language_and_shared_depots_like_the_client() {
        let info = parse(BRAWLHALLA);
        let mut plan = plan_app(291550, &info, &HashSet::new(), None, "english").unwrap();
        assert_eq!(plan.name, "Brawlhalla");
        assert_eq!(plan.install_dir, "Brawlhalla");
        assert_eq!(plan.build_id, 26465982);
        assert_eq!(plan.language, "english");
        let ids: Vec<u32> = plan.depots.iter().map(|d| d.depot_id).collect();
        // 291552 macOS, 291553 32-bit (a 64-bit depot exists), 291554 german, 291555 low
        // violence and 291556 unowned DLC are all left out.
        assert_eq!(ids, vec![291551]);
        assert_eq!(plan.depots[0].manifest_id, 4224536525702420323);
        assert_eq!(plan.depots[0].size, 1565156559);
        assert_eq!(
            plan.shared_refs,
            vec![SharedRef {
                depot_id: 228988,
                from_app_id: 228980
            }]
        );
        resolve_shared(&mut plan, &|app| (app == 228980).then(|| parse(REDIST))).unwrap();
        assert_eq!(plan.shared.len(), 1);
        let shared = &plan.shared[0];
        assert_eq!(shared.manifest_id, 6645201662696499616);
        assert_eq!(shared.size, 29212173);
        assert_eq!(shared.from_install_dir, "Steamworks Shared");
        assert_eq!(shared.from_build_id, 24098430);
        // BytesToStage of the captured install = game depot + shared depot.
        assert_eq!(plan.install_bytes(), 1594368732);
        let json = plan.to_json();
        assert_eq!(json["depots"][0]["manifestId"], "4224536525702420323");
        assert_eq!(json["shared"][0]["fromAppId"], 228980);
    }

    #[test]
    fn owned_dlc_german_and_32bit_fallback() {
        let info = parse(BRAWLHALLA);
        let owned: HashSet<u32> = [291560].into_iter().collect();
        let plan = plan_app(291550, &info, &owned, None, "german").unwrap();
        let ids: Vec<u32> = plan.depots.iter().map(|d| d.depot_id).collect();
        assert_eq!(ids, vec![291551, 291554, 291556]);
        assert_eq!(plan.depots[2].dlc_app_id, 291560);

        let only32 = parse(
            r#""appinfo" { "config" { "installdir" "X" } "depots" { "1" { "config" { "osarch" "32" } "manifests" { "public" "5" } "maxsize" "10" } } }"#,
        );
        let plan = plan_app(1, &only32, &HashSet::new(), None, "english").unwrap();
        assert_eq!(plan.depots[0].depot_id, 1);
        assert_eq!(plan.depots[0].manifest_id, 5);
        assert_eq!(plan.depots[0].size, 10);
    }

    #[test]
    fn unsupported_language_falls_back_to_english_depots() {
        let info = parse(
            r#""appinfo" { "config" { "installdir" "X" } "depots" {
                "1" { "manifests" { "public" { "gid" "1" "size" "1" } } }
                "2" { "config" { "language" "english" } "manifests" { "public" { "gid" "2" "size" "1" } } }
                "3" { "config" { "language" "german" } "manifests" { "public" { "gid" "3" "size" "1" } } } } }"#,
        );
        let plan = plan_app(9, &info, &HashSet::new(), None, "koreana").unwrap();
        assert_eq!(plan.language, "english");
        let ids: Vec<u32> = plan.depots.iter().map(|d| d.depot_id).collect();
        assert_eq!(ids, vec![1, 2]);
        assert!(plan_app(
            9,
            &parse(r#""appinfo" { "depots" { } }"#),
            &HashSet::new(),
            None,
            "english"
        )
        .is_err());
    }

    #[test]
    fn skips_depots_the_licenses_do_not_grant() {
        let info = parse(
            r#""appinfo" { "config" { "installdir" "X" } "depots" {
                "11" { "config" { "oslist" "windows" } "manifests" { "public" { "gid" "1" "size" "1" } } }
                "12" { "config" { "oslist" "windows" } "manifests" { "public" { "gid" "2" "size" "1" } } }
                "13" { "config" { "oslist" "windows" } "depotfromapp" "228980" "sharedinstall" "1" } } }"#,
        );
        let owned: HashSet<u32> = [11].into_iter().collect();
        let plan = plan_app(10, &info, &HashSet::new(), Some(&owned), "english").unwrap();
        let ids: Vec<u32> = plan.depots.iter().map(|d| d.depot_id).collect();
        assert_eq!(ids, vec![11]);
        assert_eq!(plan.shared_refs.len(), 1);
        let all = plan_app(10, &info, &HashSet::new(), None, "english").unwrap();
        assert_eq!(all.depots.len(), 2);
    }

    #[test]
    fn flags_a_linux_build() {
        let info = parse(
            r#""appinfo" { "common" { "oslist" "windows,linux" } "config" { "installdir" "X" } "depots" {
                "1" { "config" { "oslist" "windows" } "manifests" { "public" { "gid" "1" "size" "1" } } } } }"#,
        );
        let plan = plan_app(1, &info, &HashSet::new(), None, "english").unwrap();
        assert!(plan.linux_build);
        assert!(!plan.linux_arm64);
        let arm = parse(
            r#""appinfo" { "common" { "oslist" "windows,linux" "osarch" "arm64" } "config" { "installdir" "X" } "depots" {
                "1" { "config" { "oslist" "windows" } "manifests" { "public" { "gid" "1" "size" "1" } } } } }"#,
        );
        assert!(plan_app(1, &arm, &HashSet::new(), None, "english").unwrap().linux_arm64);
    }

    /// Shaped like Cyberpunk 2077's (1091500): Windows and macOS depots, a language pack per OS, and an
    /// older `2_5_old` branch a port was made for. Ids are the real ones; gids and sizes are made up.
    const MAC_AND_WINDOWS: &str = r#""appinfo" { "common" { "oslist" "windows,macos" } "config" { "installdir" "Cyberpunk 2077" } "depots" {
        "1091501" { "config" { "oslist" "windows" } "manifests" { "public" { "gid" "11" "size" "100" "download" "90" } "2_5_old" { "gid" "21" "size" "99" } } }
        "1091502" { "config" { "oslist" "windows" "language" "german" } "manifests" { "public" { "gid" "12" "size" "5" } } }
        "1460472" { "config" { "oslist" "macos" } "manifests" { "public" { "gid" "31" "size" "65" "download" "62" } "2_5_old" { "gid" "41" "size" "64" "download" "61" } } }
        "1460473" { "config" { "oslist" "macos" "language" "german" } "manifests" { "public" { "gid" "32" "size" "5" } } }
        "branches" { "public" { "buildid" "27201887" } "2_5_old" { "buildid" "20000000" "description" "Patch 2.5" } "beta" { "buildid" "1" "pwdrequired" "1" } } } }"#;

    /// Shaped like a Steam Frame build: an untagged depot (the Windows build's) beside one named Android.
    #[test]
    fn plans_only_depots_named_android() {
        let info = parse(
            r#""appinfo" { "common" { "oslist" "windows,android" } "config" { "installdir" "Game" } "depots" {
            "1" { "manifests" { "public" { "gid" "1" "size" "10" } } }
            "2" { "config" { "oslist" "windows" } "manifests" { "public" { "gid" "2" "size" "20" } } }
            "3" { "config" { "oslist" "android" } "manifests" { "public" { "gid" "3" "size" "30" "download" "25" } } }
            "branches" { "public" { "buildid" "9" } } } }"#,
        );
        let android = plan_app_for(7, &info, &HashSet::new(), None, "english", "android", "public").unwrap();
        assert_eq!(android.depots.iter().map(|d| d.depot_id).collect::<Vec<_>>(), vec![3]);
        let windows = plan_app(7, &info, &HashSet::new(), None, "english").unwrap();
        assert_eq!(windows.depots.iter().map(|d| d.depot_id).collect::<Vec<_>>(), vec![1, 2]);
        let none = parse(r#""appinfo" { "config" { "installdir" "G" } "depots" { "1" { "manifests" { "public" { "gid" "1" "size" "1" } } } } }"#);
        assert!(plan_app_for(7, &none, &HashSet::new(), None, "english", "android", "public").unwrap_err().contains("no_android_depot"));
    }

    #[test]
    fn plans_another_os_and_branch_for_an_export() {
        let info = parse(MAC_AND_WINDOWS);
        let windows = plan_app(1091500, &info, &HashSet::new(), None, "english").unwrap();
        assert_eq!(windows.depots.iter().map(|d| d.depot_id).collect::<Vec<_>>(), vec![1091501]);
        let mac = plan_app_for(1091500, &info, &HashSet::new(), None, "english", "macos", "public").unwrap();
        assert_eq!(mac.depots.iter().map(|d| (d.depot_id, d.manifest_id)).collect::<Vec<_>>(), vec![(1460472, 31)]);
        assert_eq!((mac.download_bytes(), mac.build_id), (62, 27201887));
        let old = plan_app_for(1091500, &info, &HashSet::new(), None, "german", "macos", "2_5_old").unwrap();
        assert_eq!(old.depots.iter().map(|d| (d.depot_id, d.manifest_id)).collect::<Vec<_>>(), vec![(1460472, 41)]);
        assert_eq!(old.build_id, 20000000);
        assert!(plan_app_for(1091500, &info, &HashSet::new(), None, "english", "linux", "public").unwrap_err().contains("no_linux_depot"));
        let names: Vec<String> = branches(appinfo_root(&info)).iter().map(|b| b["name"].as_str().unwrap().to_string()).collect();
        assert_eq!(names, vec!["public", "2_5_old"]);
        let linux: Vec<String> = branches_for(appinfo_root(&info), Some("linux")).iter().map(|b| b["name"].as_str().unwrap().to_string()).collect();
        assert_eq!(linux, vec!["public"]);
        let info2 = parse(&MAC_AND_WINDOWS.replace(r#""1460472" { "config" { "oslist" "macos" } "manifests" { "public" { "gid" "31" "size" "65" "download" "62" } "2_5_old" { "gid" "41" "size" "64" "download" "61" } } }"#,
            r#""1460472" { "config" { "oslist" "macos" } "manifests" { "public" { "gid" "31" "size" "65" "download" "62" } } }"#));
        let mac: Vec<String> = branches_for(appinfo_root(&info2), Some("macos")).iter().map(|b| b["name"].as_str().unwrap().to_string()).collect();
        assert_eq!(mac, vec!["public"]);
    }
}
