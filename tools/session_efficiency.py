#!/usr/bin/env python3
"""Capture or replay one offline Steam workload. See docs/session-efficiency.md."""

import argparse
import base64
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import signal
import statistics
import subprocess
import sys

CTL = Path(__file__).with_name("droiddeckctl")
PACKAGE = "com.droiddeck.launcher"
HOST = PACKAGE[-15:]


def scheduler(lines, uid, game, host=HOST):
    marks = [{}, {}]
    for line in lines:
        if not line.startswith("T "):
            continue
        _, mark, owner, pid, tid, birth, stamp, cpu, runs, name = line.split(maxsplit=9)
        key = (int(owner), int(pid), int(tid))
        if mark not in ("0", "1") or key in marks[int(mark)]:
            raise ValueError("ambiguous scheduler counter")
        marks[int(mark)][key] = (birth, int(stamp), int(cpu), int(runs), name)
    first, last = marks
    stable = {k for k in first.keys() & last.keys() if first[k][0] == last[k][0]}
    leaders = {(u, p): first[u, p, t][-1] for u, p, t in stable
               if p == t and first[u, p, t][-1] == last[u, p, t][-1]}
    for expected in (host, game):
        if sum(u == uid and name == expected for (u, _), name in leaders.items()) != 1:
            raise ValueError(f"expected one stable {expected} process")
    roles = {}
    for u, p, t in stable:
        name = last[u, p, t][-1]
        if name.startswith("Xwayland:"):
            roles[u, p] = "display"
        elif name.startswith(("AudioTrack", "directaudio-nat")):
            roles.setdefault((u, p), "audio")

    groups, services, threads = {}, {}, []
    for key in sorted(stable):
        u, p, t = key
        proc = leaders.get((u, p))
        if not proc:
            raise ValueError("process leader changed")
        _, then, cpu0, runs0, _ = first[key]
        _, now, cpu1, runs1, name = last[key]
        if now <= then or cpu1 < cpu0 or runs1 < runs0:
            raise ValueError("invalid scheduler delta")
        cpu = 100 * (cpu1 - cpu0) / (now - then)
        runs = 1e9 * (runs1 - runs0) / (now - then)
        if u != uid:
            group = proc
        elif proc == game:
            group = "game"
        elif proc == host:
            group = "host"
        elif proc.startswith("steam"):
            group = "steam"
        elif proc in ("gamescope-wl", "gamescope", "Xwayland", "ddwlrelay"):
            group = "display"
        elif proc in ("libdirectaudior", "libpulseaudio.s"):
            group = "audio"
        elif proc == "linker64":
            group = roles.get((u, p), "other")
        elif proc in ("wineserver", "bash", "python3"):
            group = proc
        else:
            group = "other"
        totals = groups if u == uid else services
        entry = totals.setdefault(group, {"core_pct": 0, "dispatch_s": 0})
        entry["core_pct"] += cpu
        entry["dispatch_s"] += runs
        if u == uid and proc != game:
            threads.append(dict(process=proc, thread=name, core_pct=cpu, dispatch_s=runs))
    if groups["game"]["core_pct"] == 0:
        raise ValueError("no measured game CPU")
    return dict(groups=groups, services=services,
                outside_core_pct=sum(v["core_pct"] for k, v in groups.items() if k != "game"),
                outside_dispatch_s=sum(v["dispatch_s"] for k, v in groups.items() if k != "game"),
                unmatched_threads=len(first.keys() | last.keys()) - len(stable),
                scan_core_pct=sum(t["core_pct"] for t in threads if t["thread"] == "page-cache-list"),
                top=sorted(threads, key=lambda x: -x["core_pct"])[:10])


def display(lines, count, start, end):
    layers = [[] for _ in range(count)]
    current = None
    for line in lines:
        if line.startswith("L "):
            index = int(line[2:])
            if not 0 <= index < count:
                raise ValueError("unexpected layer")
            current = set()
            layers[index].append(current)
        elif current is not None and re.fullmatch(r"\d+\s+\d+\s+\d+", line):
            # The middle column is actual presentation time. The pending fence sentinel is INT64_MAX.
            stamp = int(line.split()[1])
            if 0 < stamp < 2**62:
                current.add(stamp)
    if not layers or len(layers[0]) < 2 or any(len(r) != len(layers[0]) for r in layers):
        raise ValueError("incomplete display samples")
    active = []
    for index, records in enumerate(layers):
        times = sorted(set().union(*records))
        frames = [t for t in times if start <= t < end]
        if frames:
            active.append((index, frames, times, records))
    if len(active) != 1:
        raise ValueError(f"expected one presenting layer, found {len(active)}")
    index, frames, times, records = active[0]
    if (len(frames) < 3 or times[0] >= start or times[-1] < end or
            any(not a & b for a, b in zip(records, records[1:]))):
        raise ValueError("stale or non-overlapping display history")
    if max(b - a for a, b in zip([start] + frames, frames + [end])) > 500_000_000:
        raise ValueError("gap in display history")
    intervals = [(b - a) / 1e6 for a, b in zip(frames, frames[1:])]
    return dict(layer=index, frames=len(frames), fps=len(frames) * 1e9 / (end - start),
                p99_ms=statistics.quantiles(intervals, n=100, method="inclusive")[98])


def usb_joules(samples):
    return sum((a[1] * a[2] + b[1] * b[2]) * (b[0] - a[0]) * .5e-21
               for a, b in zip(samples, samples[1:]))


def phase_watts(samples):
    # Use equal sample counts. The full 16 Hz series has one extra endpoint.
    groups = [samples[offset:-1:4] for offset in range(4)]
    return [usb_joules(group) * 1e9 / (group[-1][0] - group[0][0]) for group in groups]


def analyze(record):
    lines = record["trace"].splitlines()
    power = [list(map(int, line.split()[1:])) for line in lines if line.startswith("W ")]
    if (len(power) < 17 or any(len(row) != 4 for row in power) or
            len(power) != record["seconds"] * 16 + 1 or
            any(not 0 < b[0] - a[0] < 200_000_000 for a, b in zip(power, power[1:]))):
        raise ValueError("missing power samples")
    start, end = power[0][0], power[-1][0]
    seconds = (end - start) * 1e-9
    if abs(seconds - record["seconds"]) > .15:
        raise ValueError("invalid measurement duration")
    host = record.get("package", PACKAGE)[-15:]
    if record["game"] == host:
        raise ValueError("game and launcher must be distinct")
    result = scheduler(lines, record["uid"], record["game"], host)
    flags = []
    try:
        if record.get("endpoint_error"):
            raise ValueError(record["endpoint_error"])
        result.update(display(lines, len(record["layers"]), start, end))
    except ValueError as error:
        flags.append(str(error))
        result.update(layer=None, frames=None, fps=None, p99_ms=None)
    conditions = [line for line in lines if line.startswith("P ")]
    if (len(conditions) != 2 or conditions[0] != conditions[1] or
            not re.fullmatch(r"P \d+( activeModeId=\d+)+", conditions[0])):
        flags.append("panel or brightness changed or unknown")
    if [line for line in lines if line.startswith("Thermal Status:")] != ["Thermal Status: 0"] * 2:
        flags.append("thermal status elevated or unknown")
    if any(battery != 0 for _, _, _, battery in power):
        flags.append("battery current nonzero or unknown")
    if any(uv <= 0 or ua <= 0 for _, uv, ua, _ in power):
        flags.append("missing USB input")
    if result["scan_core_pct"] > 1:
        flags.append("cache scan")
    if result["services"].get("rs.media.module", {}).get("core_pct", 0) > 5:
        flags.append("busy media provider")
    joules = usb_joules(power) if not flags else None
    return dict(**result, flags=flags, seconds=seconds, usb_j=joules,
                usb_w_4hz_by_phase=phase_watts(power) if joules else None,
                usb_w=joules / seconds if joules else None,
                frames_per_usb_j=result["frames"] / joules if joules else None)


def ctl(*args, timeout=60):
    budget = [] if args[0] == "reservation" else ["--new-work-seconds", str(timeout)]
    with subprocess.Popen([sys.executable, str(CTL), *budget, *map(str, args)], stdin=subprocess.DEVNULL,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE, encoding="utf-8",
                          errors="replace", start_new_session=os.name != "nt") as proc:
        try:
            out, _ = proc.communicate(timeout=timeout + 60)
        except (subprocess.TimeoutExpired, KeyboardInterrupt):
            # The controller waits on a separate adb client that inherits the output pipes.
            try:
                if os.name == "nt":
                    subprocess.run(["taskkill.exe", "/F", "/T", "/PID", str(proc.pid)],
                                   capture_output=True, timeout=5)
                else:
                    os.killpg(proc.pid, signal.SIGKILL)
            except (OSError, subprocess.TimeoutExpired):
                pass
            proc.kill()
            raise
        if proc.returncode:
            raise ValueError(f"droiddeckctl {args[0]} failed")
        return out.strip()


def shell(script, timeout=60):
    return ctl("adb", "shell", script, timeout=timeout)


def check_handoff():
    lease = json.loads(ctl("reservation"))["reservation"]
    if lease.get("waiting") or lease.get("handoffRequested"):
        raise ValueError("device handoff requested")


def check_session(appid, package=PACKAGE):
    check_handoff()
    state = json.loads(ctl("state"))
    session = state["session"]
    if session["phase"] != "READY" or (session.get("focus") or {}).get("focusedApp") != appid:
        raise ValueError("expected the requested Steam game in focus")
    foreground = shell("dumpsys activity activities | grep -m1 topResumedActivity")
    if not re.search(rf"(?<![\w.]){re.escape(package)}/", foreground):
        raise ValueError("launcher not in foreground")
    return state["apkCommit"], state.get("lab"), session["id"]


def game_layers(package):
    names = shell("dumpsys SurfaceFlinger --list").splitlines()
    view = re.compile(rf"(?:[0-9a-fA-F]+ )?SurfaceView\[{re.escape(package)}/[^\]]+\]\(BLAST\)#\d+")
    layers = []
    for name in names:
        # Android 16 can wrap the layer name in a state dump. --latency still takes the bare name.
        state = re.fullmatch(r"RequestedLayerState\{(.+?#\d+)(?:\s+[^{}]*)?\}", name)
        if state:
            name = state[1]
        if re.fullmatch(r"droiddeck_wayland_game#\d+", name) or view.fullmatch(name):
            layers.append(name)
    if not 1 <= len(layers) <= 5:
        raise ValueError("no bounded game surface set")
    return sorted(layers)


def script_for(binary, uid, seconds, layers, run_id=None):
    run_id = run_id or secrets.token_hex(12)
    if not re.fullmatch("[a-f0-9]{24}", run_id):
        raise ValueError("invalid probe identifier")
    payload = base64.b64encode(gzip.compress(binary)).decode("ascii")
    digest = hashlib.sha256(binary).hexdigest()
    layer_args = shlex.join(layers)
    queries = "\n".join(f"echo L {i}; dumpsys SurfaceFlinger --latency {shlex.quote(name)}"
                        for i, name in enumerate(layers))
    return f"""set -eu
umask 077
test "$(stat -f -c %t /dev)" = 1021994
tmp=$(mktemp -d /dev/ddscan.{run_id}.XXXXXXXX)
pid=
cleanup_meter() {{
    rm -f "$tmp/sample"
    if [ -n "$pid" ]; then
        wait "$pid" 2>/dev/null || true
    fi
    rm -f "$tmp/meter" "$tmp/display"
    rmdir "$tmp"
}}
trap cleanup_meter EXIT
echo {payload} | base64 -d | gzip -dc > "$tmp/meter"
test "$(sha256sum "$tmp/meter" | cut -d' ' -f1)" = {digest}
chmod 700 "$tmp/meter"
condition() {{
    echo P $(settings get system screen_brightness) $(dumpsys SurfaceFlinger --displays | awk -F '[=,]' '
        /activeModeId=/ {{ print }}
        /^[[:space:]]*activeMode=[{{]id=[0-9]+,/ {{ print "activeModeId=" $3 }}')
    dumpsys thermalservice | grep 'Thermal Status:' || true
}}
sample_layers() {{
    {queries}
}}
condition
if "$tmp/meter" --layers 0 {layer_args} > "$tmp/display"; then
    reader=binder
else
    reader=dumpsys
    sample_layers > "$tmp/display"
fi
echo "READER $reader"
exec 3>"$tmp/sample"
"$tmp/meter" {uid} {seconds} >&3 3>&- &
pid=$!
exec 3>&-
if [ "$reader" = binder ]; then
    "$tmp/meter" --layers {seconds + 1} {layer_args} >> "$tmp/display"
else
    for i in $(seq 1 {2 * seconds + 10}); do
        kill -0 "$pid" 2>/dev/null || break
        sleep .5
        sample_layers >> "$tmp/display"
    done
fi
result=0
wait "$pid" || result=$?
pid=
test "$result" = 0
sample_layers >> "$tmp/display"
condition
cat "$tmp/sample" "$tmp/display"
echo DONE"""


def capture(args):
    if not os.environ.get("ADB_SERIAL") or not os.environ.get("DD_LEASE"):
        raise ValueError("set ADB_SERIAL and DD_LEASE for a reserved device")
    package = os.environ.get("DROIDDECK_PACKAGE", PACKAGE)
    if not re.fullmatch(r"[A-Za-z]\w*(?:\.[A-Za-z]\w*)+", package, re.ASCII) or args.game == package[-15:]:
        raise ValueError("invalid launcher package or game name")
    build, lab, session = check_session(args.appid, package)
    info = shell(f"cmd package list packages -U {package}")
    match = re.search(rf"(?m)^package:{re.escape(package)} uid:(\d+)$", info)
    if not match:
        raise ValueError("missing package UID")
    uid = int(match[1])
    layers = game_layers(package)
    run_id = secrets.token_hex(12)
    script = script_for(args.meter.read_bytes(), uid, args.seconds, layers, run_id)
    command = "su -c " + shlex.quote(script)
    if len(command.encode()) > 24000:
        raise ValueError("probe command too large, use a stripped release binary")
    print(f"Device probe ddscan.{run_id}.* (budget {args.seconds + 100}s). "
          "If interrupted, verify cleanup before release per docs/session-efficiency.md.", file=sys.stderr, flush=True)
    trace = shell(command, timeout=args.seconds + 100)
    if not trace.endswith("\nDONE"):
        raise ValueError("incomplete capture")
    endpoint_error = None
    try:
        if (build, lab, session) != check_session(args.appid, package) or layers != game_layers(package):
            endpoint_error = "build, session or layer set changed"
    except (OSError, ValueError, KeyError, TypeError, subprocess.TimeoutExpired):
        endpoint_error = "session endpoint unverified"
    return dict(build=build, lab=lab, package=package, appid=args.appid, uid=uid, game=args.game, scene=args.scene,
                hud=args.hud, seconds=args.seconds, layers=layers, trace=trace, endpoint_error=endpoint_error)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    take = commands.add_parser("capture", help="measure an already running game on a rooted lab device")
    take.add_argument("output", type=Path, help="new file in a private directory (inherits Windows ACLs)")
    take.add_argument("--meter", required=True, type=Path, help="trusted Android executable built from session_meter.c")
    take.add_argument("--appid", required=True, type=int)
    take.add_argument("--game", required=True, help="exact game process leader comm")
    take.add_argument("--scene", required=True)
    take.add_argument("--hud", required=True, choices=("on", "off"))
    take.add_argument("--seconds", type=int, default=30, metavar="8..120")
    replay = commands.add_parser("replay", help="analyze a local capture without a device")
    replay.add_argument("input", type=Path)
    args = parser.parse_args()
    try:
        if args.command == "capture":
            if not 8 <= args.seconds <= 120 or args.appid <= 0:
                parser.error("invalid duration, app ID or game name")
            if args.output.exists():
                parser.error("choose a new output path")
            record = capture(args)
            with open(args.output, "xb", opener=lambda path, flags: os.open(path, flags, 0o600)) as f:
                f.write(gzip.compress(json.dumps(record).encode()))
        else:
            with gzip.open(args.input, "rt", encoding="utf-8") as f:
                record = json.load(f)
        result = analyze(record)
        metadata = {k: record[k] for k in ("build", "appid", "game", "scene", "hud")}
        print(json.dumps(metadata | {"lab": record.get("lab"), "package": record.get("package", PACKAGE)} | result))
        return 2 if result["flags"] else 0
    except subprocess.TimeoutExpired:
        parser.error("device command timed out")
    except (OSError, ValueError, KeyError, TypeError, EOFError) as e:
        parser.error(str(e))


if __name__ == "__main__":
    sys.exit(main())
