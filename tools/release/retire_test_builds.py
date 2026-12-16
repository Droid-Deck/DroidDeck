#!/usr/bin/env python3
"""Retire closed test builds after all supported feeds carry a merge or its grace expires."""

from __future__ import annotations

import argparse
import os
import re
import sys
from functools import cache
from http.client import HTTPException
from itertools import chain
from typing import Iterable

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from update_catalog import (  # noqa: E402
    OFFICIAL_CI_REPO, ApiError, GitHub, catalog_branch, current_file, in_preview, previous_catalog, q,
)

TEST_TAG = re.compile(r"^pr-([1-9][0-9]*)(\.0)?$")


def preview_commit(ci: GitHub, ci_repo: str, source_repo: str, branch: str | None) -> str | None:
    catalog = previous_catalog(current_file(ci, ci_repo, "catalog.json", branch))
    if not isinstance(catalog, dict) or catalog.get("schema") != 1:
        return None
    if (str(catalog.get("ciRepo")).lower() != ci_repo.lower()
            or str(catalog.get("sourceRepo")).lower() != source_repo.lower()):
        return None
    preview = catalog.get("preview")
    commit = preview.get("commit") if isinstance(preview, dict) else None
    return commit if isinstance(commit, str) and re.fullmatch(r"[0-9a-fA-F]{7,40}", commit) else None


def retired(pull: dict, source: GitHub, repo: str, *preview_commits: str | None,
            feeds: Iterable[str | None] = ()) -> bool:
    if pull.get("state") == "open":
        return False
    if not pull.get("merged_at"):
        return True
    # With no Preview supplied, in_preview only accepts a merge past its grace period.
    if in_preview(source, repo, pull, None):
        return True
    if not pull.get("merge_commit_sha"):
        return False
    checked = set()
    for commit in chain(preview_commits, feeds):
        if commit not in checked and not in_preview(source, repo, pull, commit):
            return False
        checked.add(commit)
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
    def lookup(branch: str | None) -> str | None:
        try:
            return preview_commit(ci, args.ci_repo, args.source_repo, branch)
        except (ApiError, OSError, HTTPException, ValueError) as error:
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
            if not retired(pull, source, args.source_repo, feeds=map(lookup, branches)):
                print(f"Keeping {tag}: PR #{number} is {'open' if pull.get('state') == 'open' else 'merged, waiting for a Preview on every feed'}")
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
