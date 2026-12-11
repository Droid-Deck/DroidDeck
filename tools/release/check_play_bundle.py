#!/usr/bin/env python3
"""Fails a Play bundle that still asks for what Play policy disallows. Reasons: docs/play-store.md."""
import re
import sys
import zipfile
from pathlib import Path

FORBIDDEN_PERMISSIONS = {
    "android.permission.REQUEST_INSTALL_PACKAGES",
    "android.permission.MANAGE_EXTERNAL_STORAGE",
    "android.permission.QUERY_ALL_PACKAGES",
    "android.permission.WRITE_SECURE_SETTINGS",
}
FORBIDDEN_COMPONENTS = {
    "com.droiddeck.launcher.update.UpdateWatch",
    "com.droiddeck.launcher.core.WirelessAdbPairingService",
}
FORBIDDEN_ASSETS = {"base/assets/shortcuts.apk"}


def manifest_problems(text):
    problems = []
    for name in re.findall(r'<uses-permission[^>]*android:name="([^"]+)"', text):
        if name in FORBIDDEN_PERMISSIONS:
            problems.append(f"permission {name}")
    for name in re.findall(r'<(?:service|activity|receiver|provider)[^>]*android:name="([^"]+)"', text):
        if name in FORBIDDEN_COMPONENTS:
            problems.append(f"component {name}")
    return problems


def bundle_problems(bundle):
    with zipfile.ZipFile(bundle) as z:
        return [f"asset {n}" for n in z.namelist() if n in FORBIDDEN_ASSETS]


def main(argv):
    if len(argv) != 3:
        print("usage: check_play_bundle.py <merged AndroidManifest.xml> <bundle.aab>", file=sys.stderr)
        return 2
    problems = manifest_problems(Path(argv[1]).read_text(encoding="utf-8")) + bundle_problems(argv[2])
    for p in problems:
        print(f"::error::the Play bundle still carries {p}")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
