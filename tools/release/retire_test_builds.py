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
        value = ci.get(path)
    except ApiError as error:
        if error.status != 404:
            raise
        return None
    if not isinstance(value, dict):
        raise ValueError(f"Invalid response for {path}")
    return value


def tag_target(ci: GitHub, repo: str, tag: str) -> str | None:
    ref = current(ci, f"/repos/{repo}/git/ref/tags/{q(tag)}")
    if ref is None:
        return None
    if ref.get("ref") != f"refs/tags/{tag}" or not isinstance(ref.get("object"), dict):
        raise ValueError(f"Unknown tag identity for {tag}")
    sha = ref["object"].get("sha")
    if not isinstance(sha, str) or not re.fullmatch(r"[0-9a-f]{40}", sha):
        raise ValueError(f"Unknown tag target for {tag}")
    return sha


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


def still_eligible(source: GitHub, pull_path: str, tag: str) -> bool:
    pull = source.get(pull_path)
    if isinstance(pull, dict) and retired(pull):
        return True
    if isinstance(pull, dict) and pull.get("state") == "open":
        print(f"::error::PR reopened during cleanup of {tag}. Check the reopened Build APK run. "
              "If automatic publishing does not restore the build, run PR Release Publish for this PR.")
    else:
        print(f"::warning::Keeping {tag}: PR eligibility unconfirmed")
    return False


def retire_tag(source: GitHub, pull_path: str, ci: GitHub, repo: str, tag: str, target: str) -> bool:
    # A release may be recreated with the same tag and commit. Only a 404 confirms absence.
    if current(ci, f"/repos/{repo}/releases/tags/{q(tag)}") is not None:
        print(f"::warning::Keeping {tag}: could not confirm the release is absent")
        return False
    live = tag_target(ci, repo, tag)
    if live is None:
        print(f"Tag {tag} already absent")
        return True
    if live != target:
        print(f"::warning::Keeping {tag}: its target changed")
        return False
    if not still_eligible(source, pull_path, tag):
        return False
    try:
        ci.request("DELETE", f"/repos/{repo}/git/refs/tags/{q(tag)}")
    except ApiError as error:
        if error.status not in (404, 422) or tag_target(ci, repo, tag) is not None:
            raise
    print(f"Deleted tag {tag}")
    return True


def retire_release(source: GitHub, pull_path: str, ci: GitHub, repo: str, release: dict) -> bool:
    tag = release["tag_name"]
    by_tag = f"/repos/{repo}/releases/tags/{q(tag)}"
    target = tag_target(ci, repo, tag)
    if (not target or not same_release(release, current(ci, by_tag))
            or tag_target(ci, repo, tag) != target or not retired(source.get(pull_path))):
        print(f"Keeping {tag}: release, tag or PR eligibility changed")
        return True
    print(f"Retiring {repo} release {release['id']} for {pull_path}. "
          f"If tag cleanup is interrupted, retry with --resume-tag {tag}@{target}", flush=True)
    ci.request("DELETE", f"/repos/{repo}/releases/{release['id']}")
    return still_eligible(source, pull_path, tag) and retire_tag(source, pull_path, ci, repo, tag, target)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--source-repo", default=os.environ.get("GITHUB_REPOSITORY", "Droid-Deck/DroidDeck"))
    parser.add_argument("--ci-repo", default=OFFICIAL_CI_REPO)
    parser.add_argument("--branch", action="append", default=[], type=str.strip,
                        help="Accepted for compatibility. Catalog branches do not affect retention.")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--pr", type=int, help="only this PR's test build")
    mode.add_argument("--resume-tag", help="retry only a logged pr-N@<tag SHA> after release deletion")
    args = parser.parse_args()
    if "" in args.branch:
        parser.error("--branch must name a branch")
    if args.resume_tag is not None:
        tag, _, target = args.resume_tag.partition("@")
        match = TEST_TAG.fullmatch(tag)
        if not match or not re.fullmatch(r"[0-9a-f]{40}", target):
            parser.error("--resume-tag must be the logged pr-N@<40 lowercase hex digits>")
    source = GitHub(os.environ.get("SOURCE_GITHUB_TOKEN", ""))
    ci = GitHub(os.environ["CI_GITHUB_TOKEN"])
    if args.resume_tag is not None:
        pull_path = f"/repos/{args.source_repo}/pulls/{match.group(1)}"
        try:
            return 0 if retire_tag(source, pull_path, ci, args.ci_repo, tag, target) else 1
        except (ApiError, ValueError, OSError) as e:
            print(f"Cannot complete tag cleanup for {tag}: {e}", file=sys.stderr)
            return 1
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
            if not retire_release(source, pull_path, ci, args.ci_repo, release):
                failed = True
        except (ApiError, ValueError, OSError) as e:
            print(f"{tag}: {e}", file=sys.stderr)
            failed = True
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
