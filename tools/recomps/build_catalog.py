#!/usr/bin/env python3
"""Build DroidDeck's recomp catalog from its curated list, Recomp Launcher's and Recompa's.

Sources, merged in this order (an earlier source wins a field; later ones add builds and credits):
  tools/recomps/curated.json                      DroidDeck's own entries: store ids, data probes, launch args
  https://recomplauncher.com/pc-catalog.json      Recomp Launcher (github.com/elripalda/RecompLauncher):
                                                  Windows and Linux builds of PC recomps and ports
  https://recompa.app/index.json                  Recompa (github.com/kalasyan/recompa): Android APKs

Entries are matched by GitHub repo, then by id. Only builds DroidDeck can run are kept (Linux x86-64 or
arm64, Windows x86-64, Android arm64), and an entry with none is dropped. Every entry lists the catalogs it
came from in "sources", which the Recomps tab shows. Pins use each catalog's tag and sha256; a Linux or Windows
asset that only has a glob is resolved through the releases API when GITHUB_TOKEN or a signed-in `gh` is
available, and otherwise keeps a pattern the app resolves at install time.
"""
import argparse
import json
import os
import re
import subprocess
import sys
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
CURATED = os.path.join(HERE, "curated.json")
OUTPUT = os.path.join(HERE, "..", "..", "app", "src", "main", "assets", "recomps", "catalog.json")
RL_URL = "https://recomplauncher.com/pc-catalog.json"
RECOMPA_URL = "https://recompa.app/index.json"
ORIGINS = {
    "pc": "PC", "n64": "N64", "x360": "Xbox 360", "xbox360": "Xbox 360", "xbox": "Xbox", "ps1": "PS1", "ps2": "PS2",
    "ps3": "PS3", "ps4": "PS4", "switch": "Switch", "snes": "SNES", "nes": "NES", "gc": "GameCube", "wii": "Wii",
    "gba": "GBA", "nds": "DS", "ds": "DS", "3ds": "3DS", "arcade": "Arcade", "dreamcast": "Dreamcast", "saturn": "Saturn",
    "genesis": "Genesis", "megadrive": "Mega Drive", "psp": "PSP", "vita": "Vita", "gb": "Game Boy", "gbc": "Game Boy Color",
}
ARCHIVE = re.compile(r"\.(zip|7z|tar|tgz|tar\.(gz|xz|bz2|zst)|appimage)$", re.I)
ID = re.compile(r"[^a-z0-9-]+")
HUBS = {"io.github.kalasyan.recompa"}


def fetch(url, local=None):
    if local:
        with open(local, encoding="utf-8") as f:
            return json.load(f)
    req = urllib.request.Request(url, headers={"User-Agent": "DroidDeck-catalog-builder"})
    with urllib.request.urlopen(req, timeout=120) as r:
        return json.load(r)


_releases = {}


def releases(repo):
    if repo in _releases:
        return _releases[repo]
    token = os.environ.get("GITHUB_TOKEN")
    path = f"repos/{repo}/releases?per_page=15"
    data = None
    if token:
        req = urllib.request.Request("https://api.github.com/" + path, headers={"Authorization": f"Bearer {token}"})
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                data = json.load(r)
        except Exception:
            data = None
    elif subprocess.run(["gh", "auth", "status"], capture_output=True).returncode == 0:
        out = subprocess.run(["gh", "api", path], capture_output=True, text=True)
        data = json.loads(out.stdout) if out.returncode == 0 else None
    _releases[repo] = data
    return data


def glob_regex(glob):
    return "^" + "".join(".*" if c == "*" else re.escape(c) for c in glob) + "$"


def slug(s):
    return ID.sub("-", s.lower()).strip("-")[:48] or "recomp"


def repo_of(url):
    m = re.match(r"https?://github\.com/([\w.-]+/[\w.-]+?)(?:\.git)?/?$", url or "")
    return m.group(1) if m else None


def first_line(md):
    text = re.sub(r"[`*_#>\[\]]", "", md or "").strip()
    return text.splitlines()[0][:200] if text else ""


def rl_builds(app, resolve):
    out = {}
    assets = app.get("assets") or {}
    files = app.get("files") or {}
    boot = app.get("boot") or {}
    tag = app.get("tag")
    for os_name in ("linux", "windows"):
        glob = assets.get(os_name)
        if not glob or "flatpak" in glob.lower() or not ARCHIVE.search(glob) and not glob.lower().endswith(".exe"):
            continue
        if os_name == "linux":
            key = "linux-arm64" if re.search(r"aarch64|arm64", glob, re.I) else "linux-x64"
            start = boot.get("start_linux") or ""
        else:
            if re.search(r"arm64|aarch64|win32|x86(?!_64|-64)", glob, re.I):
                continue
            key = "windows-x64"
            start = boot.get("start") if (boot.get("start") or "").lower().endswith(".exe") else ""
        build = {"asset": glob_regex(glob)}
        if start and "/" not in start:
            build["entry"] = start
        pinned = files.get(os_name) or {}
        if pinned.get("name"):
            build["file"] = pinned["name"]
            if re.fullmatch(r"[0-9a-f]{64}", pinned.get("sha256") or ""):
                build["sha256"] = pinned["sha256"]
        elif "*" not in glob and tag:
            build["file"] = glob
        elif resolve and tag:
            for r in releases(app["repo"]) or []:
                if r.get("tag_name") != tag:
                    continue
                a = next((a for a in r.get("assets", []) if re.search(build["asset"], a["name"], re.I)), None)
                if a:
                    build["file"] = a["name"]
                    d = a.get("digest") or ""
                    if d.startswith("sha256:"):
                        build["sha256"] = d[7:]
        out[key] = build
    return out


def from_rl(app, resolve):
    if app.get("archived") or app.get("soon") or (app.get("host") or "github") != "github" or not app.get("repo"):
        return None
    boot = app.get("boot") or {}
    if boot.get("kind") in ("installer", "not-a-game", "source"):
        return None
    builds = rl_builds(app, resolve)
    if not builds:
        return None
    files = boot.get("files") or {}
    what = files.get("what") or app.get("needs") or ""
    origin = (app.get("origin") or "").lower()
    entry = {
        "id": slug(app["id"]), "name": app.get("name") or app["id"], "game": app.get("game") or app.get("name") or app["id"],
        "origin": ORIGINS.get(origin, origin.upper()), "type": "recomp" if "recomp" in (app["id"] + app["repo"]).lower() else "port",
        "repo": app["repo"], "license": app.get("license") or "", "art": app.get("icon") or app.get("cover") or "",
        "popularity": int(app.get("downloads") or 0),
        "builds": builds,
        "data": {"kind": "dump", "label": what, "note": app.get("blurb") or ""} if what else {"kind": "none"},
        "sources": ["recomp-launcher"],
    }
    if app.get("tag"):
        entry["release"] = {"tag": app["tag"], "published": app.get("released_at") or ""}
    if app.get("setup_required"):
        steps = app.get("setup_steps") or []
        entry["setup"] = " ".join(steps[:2])[:300] if steps else "Needs a setup step on a PC first."
    return entry


def best_fork(port):
    forks = [f for f in port.get("forks") or [] if ((f.get("release") or {}).get("asset") or {}).get("sha256")
             and f.get("signer_sha256") and f.get("package")]
    return max(forks, key=lambda f: (f.get("downloads") or 0), default=None)


def from_recompa(port):
    req = port.get("requirements") or {}
    if req.get("abi") and "arm64-v8a" not in req["abi"]:
        return None
    if (req.get("min_sdk") or 0) > 34:
        return None
    fork = best_fork(port)
    if not fork or fork["package"] in HUBS:
        return None
    asset = fork["release"]["asset"]
    android = {
        "asset": "^" + re.escape(asset["name"]) + "$", "file": asset["name"], "url": asset["url"], "sha256": asset["sha256"],
        "package": fork["package"], "signer": fork["signer_sha256"],
    }
    data = {"kind": "none"}
    assets = port.get("assets") or []
    if assets:
        a = assets[0]
        data = {"kind": "rom" if port.get("original_platform") not in ("pc", "other") else "dump", "label": a.get("label") or "",
                "sha1": [x["sha1"].lower() for x in a.get("accepted") or [] if re.fullmatch(r"[0-9a-fA-F]{40}", x.get("sha1") or "")],
                "note": first_line(a.get("instructions_md"))}
    origin = (port.get("original_platform") or "").lower()
    return {
        "id": slug(port["id"]), "name": fork.get("name") or port.get("name") or port["id"], "game": port.get("game") or port.get("name") or "",
        "origin": ORIGINS.get(origin, origin.upper() if origin != "other" else ""), "type": port.get("type") or "port",
        "repo": repo_of(port.get("upstream")) or fork["repo"], "license": "", "art": (port.get("art") or {}).get("cover") or "",
        "popularity": int(fork.get("downloads") or 0),
        "release": {"tag": fork["release"].get("tag") or "", "published": fork["release"].get("published_at") or ""},
        "builds": {"android": android}, "data": data, "sources": ["recompa"],
        "android_release": {"tag": fork["release"].get("tag") or "", "published": fork["release"].get("published_at") or ""},
    }


def merge(base, extra):
    for key, build in extra["builds"].items():
        if key not in base["builds"] or key == "android" and "package" not in base["builds"][key]:
            base["builds"][key] = build
            if key == "android":
                base["android_release"] = extra.get("android_release") or extra.get("release")
    for source in extra["sources"]:
        if source not in base.setdefault("sources", ["droiddeck"]):
            base["sources"].append(source)
    if (base.get("data") or {}).get("kind", "none") == "none" and extra["data"].get("kind") != "none":
        base["data"] = extra["data"]
    if "release" not in base and extra.get("release") and "android" not in extra["builds"]:
        base["release"] = extra["release"]
    for field in ("art", "license", "origin"):
        if not base.get(field) and extra.get(field):
            base[field] = extra[field]
    base["popularity"] = max(base.get("popularity", 0), extra.get("popularity", 0))
    if extra.get("setup") and not base.get("setup") and "droiddeck" not in base["sources"]:
        base["setup"] = extra["setup"]


def build(curated, rl, recompa, resolve):
    out, by_repo, by_id = [], {}, {}

    def add(entry):
        key = entry["repo"].lower()
        hit = by_repo.get(key) or by_id.get(entry["id"])
        if hit:
            merge(hit, entry)
            return
        base = entry["id"]
        n = 2
        while entry["id"] in by_id:
            entry["id"] = f"{base[:44]}-{n}"
            n += 1
        out.append(entry)
        by_repo.setdefault(key, entry)
        by_id[entry["id"]] = entry

    for e in curated["recomps"]:
        e = json.loads(json.dumps(e))
        e.setdefault("sources", ["droiddeck"])
        add(e)
    for app in rl.get("apps") or []:
        e = from_rl(app, resolve)
        if e:
            add(e)
    for port in recompa.get("ports") or []:
        e = from_recompa(port)
        if e:
            add(e)
    for e in out:
        if "android_release" in e and e.get("release", {}).get("tag") == e["android_release"].get("tag"):
            del e["android_release"]
        if "release" not in e and "android_release" in e and set(e["builds"]) == {"android"}:
            e["release"] = e.pop("android_release")
    return {
        "schema": 1,
        "sources": {
            "droiddeck": {"name": "DroidDeck", "url": "https://github.com/Droid-Deck/DroidDeck"},
            "recomp-launcher": {"name": "Recomp Launcher", "url": "https://recomplauncher.com",
                                "updated": rl.get("updated", "")},
            "recompa": {"name": "Recompa", "url": "https://recompa.app", "updated": recompa.get("generated_at", "")},
        },
        "recomps": out,
    }


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--recomp-launcher", help="local copy of pc-catalog.json")
    p.add_argument("--recompa", help="local copy of index.json")
    p.add_argument("--no-resolve", action="store_true", help="do not call the releases API for unpinned globs")
    p.add_argument("-o", "--output", default=OUTPUT)
    args = p.parse_args()
    with open(CURATED, encoding="utf-8") as f:
        curated = json.load(f)
    catalog = build(curated, fetch(RL_URL, args.recomp_launcher), fetch(RECOMPA_URL, args.recompa), not args.no_resolve)
    os.makedirs(os.path.dirname(os.path.abspath(args.output)), exist_ok=True)
    with open(args.output, "w", encoding="utf-8") as f:
        json.dump(catalog, f, ensure_ascii=False, separators=(",", ":"))
        f.write("\n")
    counts = {}
    for e in catalog["recomps"]:
        for k in e["builds"]:
            counts[k] = counts.get(k, 0) + 1
    print(f"{len(catalog['recomps'])} entries, builds {counts}, {os.path.getsize(args.output) // 1024} KB", file=sys.stderr)


if __name__ == "__main__":
    main()
