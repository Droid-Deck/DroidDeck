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
            pull = source.get(f"/repos/{args.source_repo}/pulls/{number}")
            if not retired(pull):
                print(f"Keeping {tag}: PR #{number} is open or its retention period has not expired")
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
