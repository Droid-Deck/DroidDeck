#!/usr/bin/env python3
"""Retire closed test builds after all supported feeds carry a merge or its grace expires."""

from __future__ import annotations

import argparse
import base64
import json
import os
import re
import sys
from functools import cache
from http.client import HTTPException
from pathlib import Path
from typing import Iterable, NamedTuple
from urllib.parse import unquote, urlsplit

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from update_catalog import (  # noqa: E402
    MAIN_TAG, OFFICIAL_CI_REPO, SHA256, ApiError, GitHub, catalog_branch, current_file, in_preview, parse_variants, q,
)

TEST_TAG = re.compile(r"^pr-([1-9][0-9]*)(\.0)?$")
MAX_CATALOG_BYTES = 1024 * 1024


class Preview(NamedTuple):
    commit: str
    version_code: int


@cache
def preview_packages() -> frozenset[str]:
    try:
        variants = parse_variants(Path(__file__).with_name("variants.txt").read_text(encoding="utf-8"))
    except RuntimeError as error:
        raise ValueError("Cannot determine the required Preview variants") from error
    return frozenset(package for package, _ in variants)


def valid_asset_url(url: str, repos: set[str], tag: str, name: str) -> bool:
    # Only the host and repository are case insensitive. GitHub may escape the
    # tag or file name differently from the client, including slashes in tags.
    if not isinstance(url, str) or re.search(r"[^a-zA-Z0-9_.!~*'();/:@&=+$,%-]|%(?![a-fA-F0-9]{2})", url):
        return False
    parsed = urlsplit(url)
    prefix, _, suffix = parsed.path.partition("/releases/download/")
    return (parsed.scheme == "https" and parsed.netloc.lower() == "github.com"
            and prefix.removeprefix("/").lower() in repos
            and unquote(suffix, errors="strict") == f"{tag}/{name}")


def valid_release(release: dict, repos: set[str], *, preview: bool = False) -> bool:
    """Match AppUpdates.readPublishedRelease for every supported Android package."""
    if not isinstance(release, dict):
        return False
    commit, version, tag = (release.get(key) for key in ("commit", "versionCode", "tag"))
    apks = release.get("apks", {})
    if (not isinstance(commit, str) or not re.fullmatch(r"[0-9a-fA-F]{7,40}", commit)
            or type(version) is not int or not 0 < version < 2**31
            or not isinstance(tag, str) or len(tag.encode("utf-16-le")) > 2 * 256
            or any(part in ("", ".", "..") for part in tag.split("/"))
            or re.search(r"[\\\x00-\x1f\x7f-\x9f]", tag) or not isinstance(apks, dict)):
        return False
    if preview:
        match = MAIN_TAG.fullmatch(tag)
        if (not match or not commit.lower().startswith(match.group(1))
                or release.get("pr", 0) != 0 or set(apks) != preview_packages()):
            return False
    for package, apk in apks.items():
        if not isinstance(apk, dict):
            return False
        name, size = apk.get("name"), apk.get("size")
        if (apk.get("packageName") != package or type(apk.get("versionCode")) is not int
                or apk["versionCode"] != version or type(size) is not int or not 0 < size <= 2**31
                or not isinstance(name, str) or name in ("", ".", "..") or len(name.encode("utf-16-le")) > 2 * 240
                or re.search(r"[/\\\x00-\x1f\x7f-\x9f]", name)
                or not all(isinstance(apk.get(key), str) and SHA256.fullmatch(apk[key].lower())
                           for key in ("sha256", "signerSha256"))
                or not valid_asset_url(apk.get("url"), repos, tag, name)):
            return False
    return True


def read_preview(ci: GitHub, ci_repo: str, source_repo: str, branch: str | None) -> Preview | None:
    file = current_file(ci, ci_repo, "catalog.json", branch)
    if (not isinstance(file, dict) or file.get("type") != "file" or file.get("path") != "catalog.json"
            or file.get("encoding") != "base64" or type(file.get("size")) is not int
            or not 0 < file["size"] <= MAX_CATALOG_BYTES or not isinstance(file.get("content"), str)
            or len(file["content"]) > 2 * MAX_CATALOG_BYTES):
        return None
    data = base64.b64decode(file["content"].replace("\n", "").replace("\r", ""), validate=True)
    if len(data) != file["size"]:
        return None
    catalog = json.loads(data.decode("utf-8"))
    if not isinstance(catalog, dict) or type(catalog.get("schema")) is not int or catalog["schema"] != 1:
        return None
    if (str(catalog.get("ciRepo")).lower() != ci_repo.lower()
            or str(catalog.get("sourceRepo")).lower() != source_repo.lower()):
        return None
    preview = catalog.get("preview")
    repos = {source_repo.lower(), ci_repo.lower()}
    if not valid_release(preview, repos, preview=True):
        return None
    # Android parses these entries before returning the catalog. They may be
    # missing variants while uploading, but present entries must be readable.
    if catalog.get("stable") is not None and not valid_release(catalog["stable"], repos):
        return None
    for key in ("tests", "previews"):
        releases = catalog.get(key, [])
        if not isinstance(releases, list) or not all(valid_release(row, repos) for row in releases):
            return None
    return Preview(preview["commit"], preview["versionCode"])


def published_test_version(release: dict) -> int | None:
    # The publisher records the APK's versionCode here. A catalog may have
    # already dropped its test row, and PR prose can duplicate a field.
    body = release.get("body")
    if not isinstance(body, str):
        return None
    fields = re.findall(r"(?im)^[ \t]*VersionCode:([^\n]*)", body)
    if len(fields) != 1:
        return None
    value = re.fullmatch(r"(`?)([1-9][0-9]{0,9})\1", fields[0].strip())
    if not value:
        return None
    code = int(value.group(2))
    return code if code < 2**31 else None


def retired(pull: dict, source: GitHub, repo: str, release: dict, feeds: Iterable[Preview | None]) -> bool:
    if pull.get("state") == "open":
        return False
    if not pull.get("merged_at"):
        return True
    # With no Preview supplied, in_preview only accepts a merge past its grace period.
    if in_preview(source, repo, pull, None):
        return True
    required = published_test_version(release)
    if not pull.get("merge_commit_sha") or required is None:
        return False
    checked = set()
    for preview in feeds:
        if preview is None or preview.version_code < required:
            return False
        if preview.commit not in checked and not in_preview(source, repo, pull, preview.commit):
            return False
        checked.add(preview.commit)
    return bool(checked)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--source-repo", default=os.environ.get("GITHUB_REPOSITORY", "Droid-Deck/DroidDeck"))
    parser.add_argument("--ci-repo", default=OFFICIAL_CI_REPO)
    parser.add_argument("--branch", action="append", default=[], type=str.strip,
                        help="Additional client catalog branch to check alongside main and the fork default (repeatable)")
    parser.add_argument("--pr", type=int, help="only this PR's test build")
    args = parser.parse_args()
    if "" in args.branch:
        parser.error("--branch must name a branch")
    source = GitHub(os.environ.get("SOURCE_GITHUB_TOKEN", ""))
    ci = GitHub(os.environ["CI_GITHUB_TOKEN"])
    # Releases and tags are shared by every feed. A missing Preview is evidence
    # to keep the build during the grace period, even when another feed is ready.
    configured = os.environ.get("DROIDDECK_EXTRA_CATALOG_BRANCHES", "").split()
    branches = dict.fromkeys(("main", catalog_branch(args.ci_repo, None), *configured, *args.branch))

    @cache
    def lookup(branch: str | None) -> Preview | None:
        try:
            return read_preview(ci, args.ci_repo, args.source_repo, branch)
        except (ApiError, OSError, HTTPException, ValueError, RecursionError) as error:
            print(f"Cannot check catalog for {branch or 'default branch'}: {error}", file=sys.stderr)
            return None

    failed = False
    for release in ci.get_all(f"/repos/{args.ci_repo}/releases"):
        tag = release.get("tag_name") or ""
        match = TEST_TAG.fullmatch(tag)
        if not match or (args.pr and int(match.group(1)) != args.pr):
            continue
        number = int(match.group(1))
        try:
            pull = source.get(f"/repos/{args.source_repo}/pulls/{number}")
            if not retired(pull, source, args.source_repo, release, map(lookup, branches)):
                reason = "open" if pull.get("state") == "open" else "merged, waiting for a compatible Preview on every feed"
                print(f"Keeping {tag}: PR #{number} is {reason}")
                continue
            ci.request("DELETE", f"/repos/{args.ci_repo}/releases/{release['id']}")
            try:
                ci.request("DELETE", f"/repos/{args.ci_repo}/git/refs/tags/{q(tag)}")
            except ApiError as e:
                if e.status not in (404, 422):
                    raise
            print(f"Deleted {tag}")
        except ApiError as e:
            print(f"{tag}: {e}", file=sys.stderr)
            failed = True
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
