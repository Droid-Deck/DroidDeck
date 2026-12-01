#!/usr/bin/env python3
"""Pin every recomp in the catalog to its newest matching release.

Installs download the pinned file from github.com/<repo>/releases/download/, which is not rate-limited,
and check it against the sha256 GitHub publishes for the asset. Run with `gh` signed in, or GITHUB_TOKEN set.
"""
import argparse
import json
import os
import re
import subprocess
import sys
import urllib.request

DEFAULT = os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "assets", "recomps", "catalog.json")


def releases(repo):
    token = os.environ.get("GITHUB_TOKEN")
    url = f"https://api.github.com/repos/{repo}/releases?per_page=15"
    if not token:
        out = subprocess.run(["gh", "api", url.removeprefix("https://api.github.com/")], capture_output=True, text=True)
        if out.returncode == 0:
            return json.loads(out.stdout)
    headers = {"Accept": "application/vnd.github+json"} | ({"Authorization": f"Bearer {token}"} if token else {})
    with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=30) as r:
        return json.load(r)


def pick(rels, pattern, prerelease):
    rx = re.compile(pattern, re.IGNORECASE)
    found = []
    for r in rels:
        if r.get("draft"):
            continue
        asset = next((a for a in r.get("assets", []) if rx.search(a["name"])), None)
        if asset:
            found.append((r, asset))
    stable = [f for f in found if prerelease or not f[0].get("prerelease")]
    return (stable or found or [None])[0]


def pin(entry):
    rels = releases(entry["repo"])
    picks = {key: pick(rels, b["asset"], entry.get("prerelease", False)) for key, b in entry.get("builds", {}).items()}
    tags = {p[0]["tag_name"] for p in picks.values() if p}
    if len(tags) != 1:
        raise SystemExit(f"{entry['id']}: builds resolve to releases {sorted(tags) or 'none'}; fix the asset patterns")
    release = next(p[0] for p in picks.values() if p)
    entry["release"] = {"tag": release["tag_name"], "published": release.get("published_at", "")}
    for key, b in entry["builds"].items():
        p = picks[key]
        if not p or p[0]["tag_name"] != release["tag_name"]:
            raise SystemExit(f"{entry['id']} {key}: no asset in {release['tag_name']} matches {b['asset']}")
        b["file"] = p[1]["name"]
        digest = p[1].get("digest") or ""
        if digest.startswith("sha256:"):
            b["sha256"] = digest.split(":", 1)[1]
        else:
            b.pop("sha256", None)
    return release["tag_name"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("catalog", nargs="?", default=DEFAULT)
    parser.add_argument("--check", action="store_true", help="exit 1 when a pin is out of date instead of writing")
    args = parser.parse_args()
    with open(args.catalog, encoding="utf-8") as f:
        catalog = json.load(f)
    before = json.dumps(catalog, sort_keys=True)
    for entry in catalog["recomps"]:
        print(f"{entry['id']}: {pin(entry)}")
    changed = json.dumps(catalog, sort_keys=True) != before
    if args.check:
        sys.exit(1 if changed else 0)
    if changed:
        with open(args.catalog, "w", encoding="utf-8") as f:
            json.dump(catalog, f, indent=2, ensure_ascii=False)
            f.write("\n")


if __name__ == "__main__":
    main()
