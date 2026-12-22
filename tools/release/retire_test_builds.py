#!/usr/bin/env python3
"""Keep merged PR releases and tags for the full grace period, independently of catalog listings."""

from __future__ import annotations

import argparse
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from update_catalog import OFFICIAL_CI_REPO, ApiError, GitHub, iso_millis, merged_grace_expired, q  # noqa: E402

TEST_TAG = re.compile(r"^pr-([1-9][0-9]*)(\.0)?$")


def retired(pull: dict, now_millis: int | None = None) -> bool:
    if pull.get("state") != "closed" or "merged_at" not in pull:
        return False
    if pull["merged_at"] is None:
        return not pull.get("merged")
    if not pull.get("merge_commit_sha") or not isinstance(pull["merged_at"], str):
        return False
    try:
        merged_at = iso_millis(pull["merged_at"])
    except (ValueError, OverflowError, OSError):
        return False
    # Catalog metadata cannot establish APK signing compatibility for every installed client.
    return merged_grace_expired(merged_at, now_millis)


def current(ci: GitHub, path: str) -> dict | None:
    try:
        return ci.get(path)
    except ApiError as error:
        if error.status != 404:
            raise
        return None


def tag_target(ci: GitHub, repo: str, tag: str) -> str | None:
    ref = current(ci, f"/repos/{repo}/git/ref/tags/{q(tag)}")
    if not isinstance(ref, dict) or ref.get("ref") != f"refs/tags/{tag}" or not isinstance(ref.get("object"), dict):
        return None
    sha = ref["object"].get("sha")
    return sha if isinstance(sha, str) and re.fullmatch(r"[0-9a-f]{40}", sha) else None


def same_release(listed: dict, live: dict | None) -> bool:
    if not isinstance(live, dict) or not listed.get("updated_at") or type(listed.get("id")) is not int:
        return False
    if any(live.get(key) != listed.get(key) for key in ("id", "tag_name", "target_commitish", "updated_at", "body")):
        return False
    for release in (listed, live):
        if not isinstance(release.get("assets"), list) or any(
                not isinstance(a, dict) or type(a.get("id")) is not int for a in release["assets"]):
            return False

    # A republish can reuse the release ID. Asset downloads change counts independently.
    def assets(release):
        return {a["id"]: (a.get("name"), a.get("updated_at"), a.get("digest")) for a in release["assets"]}

    return assets(listed) == assets(live)


def retire_release(source: GitHub, pull_path: str, ci: GitHub, repo: str, release: dict) -> None:
    tag = release["tag_name"]
    by_tag = f"/repos/{repo}/releases/tags/{q(tag)}"
    target = tag_target(ci, repo, tag)
    if (not target or not same_release(release, current(ci, by_tag))
            or tag_target(ci, repo, tag) != target or not retired(source.get(pull_path))):
        print(f"Keeping {tag}: release, tag or PR eligibility changed")
        return
    ci.request("DELETE", f"/repos/{repo}/releases/{release['id']}")

    # GitHub deletes a ref by name. A replacement release can reuse the same tag and commit.
    if (current(ci, by_tag) is not None or tag_target(ci, repo, tag) != target
            or not retired(source.get(pull_path))):
        print(f"Deleted release {tag}, skipping tag cleanup because its state changed")
        return
    try:
        ci.request("DELETE", f"/repos/{repo}/git/refs/tags/{q(tag)}")
    except ApiError as error:
        if error.status not in (404, 422):
            raise
    print(f"Deleted {tag}")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--source-repo", default=os.environ.get("GITHUB_REPOSITORY", "Droid-Deck/DroidDeck"))
    parser.add_argument("--ci-repo", default=OFFICIAL_CI_REPO)
    parser.add_argument("--branch", action="append", default=[], type=str.strip,
                        help="Accepted for compatibility. Catalog branches do not affect retention.")
    parser.add_argument("--pr", type=int, help="only this PR's test build")
    args = parser.parse_args()
    if "" in args.branch:
        parser.error("--branch must name a branch")
    source = GitHub(os.environ.get("SOURCE_GITHUB_TOKEN", ""))
    ci = GitHub(os.environ["CI_GITHUB_TOKEN"])
    failed = False
    for release in ci.get_all(f"/repos/{args.ci_repo}/releases"):
        tag = release.get("tag_name") or ""
        match = TEST_TAG.fullmatch(tag)
        if not match or (args.pr and int(match.group(1)) != args.pr):
            continue
        number = int(match.group(1))
        try:
            pull_path = f"/repos/{args.source_repo}/pulls/{number}"
            if not retired(source.get(pull_path)):
                print(f"Keeping {tag}: PR #{number} is open or its retention period has not expired")
                continue
            retire_release(source, pull_path, ci, args.ci_repo, release)
        except ApiError as e:
            print(f"{tag}: {e}", file=sys.stderr)
            failed = True
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
