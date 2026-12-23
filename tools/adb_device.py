#!/usr/bin/env python3
"""Resolve one authorized Android device, collapsing transports for the same device."""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys


class DeviceResolutionError(RuntimeError):
    pass


def _run(adb: str, *args: str, timeout: int = 15) -> subprocess.CompletedProcess[str]:
    try:
        return subprocess.run(
            [adb, *args], capture_output=True, text=True, check=False, timeout=timeout
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise DeviceResolutionError(str(exc)) from exc


def _device_lines(adb: str) -> list[tuple[str, dict[str, str]]]:
    result = _run(adb, "devices", "-l")
    if result.returncode != 0:
        raise DeviceResolutionError(result.stderr.strip() or "adb devices failed")
    devices = []
    for line in result.stdout.splitlines()[1:]:
        match = re.match(r"^(.+?)\s+device((?:\s+\S+:\S+)*)\s*$", line)
        if match:
            details = dict(item.split(":", 1) for item in match.group(2).split())
            devices.append((match.group(1), details))
    return devices


def unavailable(adb: str) -> list[str]:
    """Transports ADB still lists but cannot use. They may be stale entries of a device it reaches another way.

    Only used for a warning, so a failed lookup lists nothing.
    """
    try:
        result = _run(adb, "devices")
    except DeviceResolutionError:
        return []
    found = []
    for words in map(str.split, result.stdout.splitlines()[1:]):
        if len(words) > 1 and words[-1] in ("offline", "unauthorized", "authorizing", "connecting"):
            found.append(" ".join(words[:-1]))
    return found


def _device_list(adb: str) -> list[str]:
    return [serial for serial, _ in _device_lines(adb)]


def _identity(adb: str, serial: str) -> str | None:
    for prop in ("ro.serialno", "ro.boot.serialno"):
        try:
            result = _run(adb, "-s", serial, "shell", "getprop", prop)
        except DeviceResolutionError:
            return None
        value = result.stdout.strip()
        if result.returncode == 0 and value and value.lower() not in {"unknown", "null", "0"}:
            return value
    return None


def _rank(serial: str) -> tuple[int, str]:
    if "_adb-tls-connect._tcp" in serial:
        return (0, serial)
    if not re.search(r":\d+$", serial):
        return (1, serial)
    return (2, serial)


def _answers(adb: str, serial: str) -> bool:
    try:
        result = _run(adb, "-s", serial, "shell", "echo", "ok", timeout=8)
    except DeviceResolutionError:
        return False
    return result.returncode == 0 and result.stdout.strip() == "ok"


def devices(adb: str) -> list[dict]:
    """Each physical device once, with every ADB transport that reaches it."""
    lines = _device_lines(adb)
    groups: dict[str, dict] = {}
    for serial, details in lines:
        identity = _identity(adb, serial)
        key = f"device:{identity}" if identity else f"transport:{serial}"
        group = groups.setdefault(key, {"serialno": identity, "model": details.get("model"),
                                        "product": details.get("product"), "transports": []})
        group["transports"].append(serial)
    for group in groups.values():
        group["transports"].sort(key=_rank)
    return list(groups.values())


def _describe(group: dict) -> str:
    name = group.get("model") or group.get("product") or "unknown model"
    return f"{name} via {', '.join(group['transports'])}"


def _pick(adb: str, transports: list[str]) -> str:
    ranked = sorted(transports, key=_rank)
    if len(ranked) == 1:
        return ranked[0]
    for serial in ranked:
        if _answers(adb, serial):
            return serial
    raise DeviceResolutionError(f"None of the ADB transports for this device answer: {', '.join(ranked)}")


def _by_model(adb: str, wanted: str) -> str | None:
    """A device named by part of its model or product name instead of a serial, e.g. Retroid or Thor."""
    needle = wanted.casefold().replace(" ", "_")
    found = [g for g in devices(adb)
             if needle in (g.get("model") or "").casefold() or needle in (g.get("product") or "").casefold()]
    if not found:
        return None
    if len(found) > 1:
        raise DeviceResolutionError(f"'{wanted}' matches {len(found)} devices: " + "; ".join(map(_describe, found)))
    return _pick(adb, found[0]["transports"])


def resolve_serial(adb: str, explicit: str | None = None, *, log: bool = False) -> str:
    selected = explicit or os.environ.get("ADB_SERIAL") or os.environ.get("ANDROID_SERIAL")
    if selected:
        result = _run(adb, "-s", selected, "get-state")
        if result.returncode != 0 or result.stdout.strip() != "device":
            serial = _by_model(adb, selected) if not re.search(r"[:.]", selected) else None
            if serial is None:
                known = "; ".join(map(_describe, devices(adb))) or "none"
                raise DeviceResolutionError(f"ADB serial '{selected}' is not an authorized device (devices: {known})")
        else:
            serial = selected
    else:
        found = devices(adb)
        if not found:
            raise DeviceResolutionError("No authorized Android device found; set ADB_SERIAL or ANDROID_SERIAL")
        if len(found) != 1:
            detail = "; ".join(map(_describe, found))
            raise DeviceResolutionError(
                f"{len(found)} Android devices are connected ({detail}); pick one with --serial <serial or model>, "
                "ADB_SERIAL or ANDROID_SERIAL"
            )
        aliases = found[0]["transports"]
        serial = _pick(adb, aliases)
        if log and len(aliases) > 1:
            print(f"Collapsed {len(aliases)} ADB transports for one device.", file=sys.stderr)

    if log:
        print(f"Resolved ADB serial: {serial}", file=sys.stderr)
    return serial


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default=os.environ.get("ADB", "adb"))
    parser.add_argument("--serial", help="Explicit ADB serial or part of a model name; defaults to ADB_SERIAL or ANDROID_SERIAL")
    args = parser.parse_args()
    try:
        print(resolve_serial(args.adb, args.serial, log=True))
        return 0
    except DeviceResolutionError as exc:
        print(f"adb-device: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
