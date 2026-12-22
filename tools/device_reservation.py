"""Cross-host device leases. Only adb shell and Android's toybox are required."""
from __future__ import annotations

import argparse
import base64
import concurrent.futures
import hashlib
import json
import os
import random
import secrets
import shlex
import socket
import subprocess
import sys
import threading
from contextlib import contextmanager
import time

from adb_device import DeviceResolutionError, devices, resolve_serial, unavailable


class LeaseError(DeviceResolutionError):
    code = "DEVICE_RESERVED"


class OnlineBusy(LeaseError):
    code = "ONLINE_ELSEWHERE"


class UnconfirmedClaim(DeviceResolutionError):
    code = "RESERVATION_UNCONFIRMED"

    def __init__(self, serial, token):
        super().__init__("ADB lost the claim response. Reconnect to this device and use the returned lease "
                         "as DD_LEASE with hold or release. Do not assume ownership until confirmed.")
        self.serial = serial
        self.token = token


ROOT = "/data/local/tmp/droiddeck-reservations"
STANDARD = "com.droiddeck.launcher"
CONTROL = f"/sdcard/Android/data/{STANDARD}/files/.dd-personal"
WORKERS = """workers=$(ps -A -o PID,NAME | awk '$2 ~ /^com[.]droiddeck[.].*:g[0-9]+$/ {printf "%s,", $1}')
sessions=$(dumpsys activity services SessionService | awk '/ServiceRecord.*com[.]droiddeck[.].*session[.]SessionService/ {printf "%s,", $2}')"""
SNAPSHOT = f"""set -e
read up rest < /proc/uptime
boot=$(cat /proc/sys/kernel/random/boot_id)
[ -n "$boot" ]
{WORKERS}
echo "${{up%%.*}} $boot $(date +%s) pids:$workers$sessions"
if [ -f {ROOT}/state ]; then cat {ROOT}/state; else echo empty; fi
echo
if [ -f {CONTROL} ]; then
    echo "control:$(settings get global boot_count)"
    cat {CONTROL}
fi"""
HARDWARE = """soc=$(getprop ro.soc.model)
echo "${soc:-unknown}"
getprop ro.build.version.release
awk '/^MemTotal:/ {print int($2/1024)}' /proc/meminfo
dumpsys display | grep -c 'DisplayDeviceInfo{.*uniqueId="local:'
gpu=$(dumpsys SurfaceFlinger | grep -m1 'GLES:' | cut -d, -f2)
echo "${gpu:-unknown}"
df -k /data | tail -1 | awk '{print $4}'
command -v su || echo no
"""


def shell(adb, serial, script):
    try:
        result = subprocess.run([adb, "-s", serial, "shell", script], capture_output=True,
                                encoding="utf-8", timeout=12)
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise DeviceResolutionError(str(exc)) from exc
    if result.returncode:
        raise DeviceResolutionError(result.stderr.strip() or f"{serial}: reservation command failed")
    return result.stdout.strip()


def snapshot(adb, serial):
    lines = shell(adb, serial, SNAPSHOT).splitlines()
    now, boot, wall, workers = lines[0].split()
    revision = lines[1]
    state = {} if revision == "empty" else json.loads(lines[2])
    if state.get("boot") != boot:
        state = {"boot": boot}
    now = int(now)
    state["workers"] = workers.removeprefix("pids:").strip(",").split(",") if workers != "pids:" else []
    state["queue"] = [q for q in state.get("queue", []) if q["until"] > now]
    if state.get("lease", {}).get("until", 0) <= now:
        state.pop("lease", None)
    suffix = [line for line in lines[2 if revision == "empty" else 3:] if line]
    if suffix:
        if len(suffix) != 2 or not suffix[0].startswith("control:"):
            raise LeaseError("Incomplete personal reservation")
        apply_control(state, now, int(suffix[0].split(":")[1]), suffix[1])
    elif state.get("lease", {}).get("generation"):
        state.pop("lease")  # Personal policy removed, e.g. app data was cleared.
    if not online_claim(state) or state["online"].get("pending", now + 1) <= now:
        state.pop("online", None)
    return revision, state, now, int(wall)


def apply_control(state, now, boot, raw):
    control = json.loads(raw)
    if (not isinstance(control, dict) or type(control.get("until", 0)) is not int
            or not isinstance(control.get("generation", ""), str)):
        raise LeaseError("Invalid personal reservation")
    state["_control"] = raw
    state["_generation"] = control.get("generation", "")
    lease = state.get("lease", {})
    if lease.get("generation", "") != state["_generation"]:
        state.pop("lease", None)
        state.pop("releasedWorkers", None)
        lease = {}
    until = control.get("until", 0) if control.get("boot") == boot else 0
    request = control.get("request")
    if control.get("blocked") or control.get("forever") or until > now or request:
        if request and request == lease.get("claim") and not control.get("blocked"):
            state["_requested"] = True
        else:
            state.pop("lease", None)
            state["_personal"] = {"blocked": bool(control.get("blocked")), "until": until}


def online_claim(state):
    """The claim outlives its lease while a session runs: Steam stays signed in until that ends."""
    claim = state.get("online")
    if claim and (claim["id"] == state.get("lease", {}).get("id") or state.get("workers")):
        return claim
    return None


def take_claim(state, claim, key):
    # Another owner's claim only counts while its session runs, so the commit checks that again on the device.
    state["_inherited"] = claim.get("id", key) != key
    state["online"] = dict(claim, id=key, owner=state["lease"]["owner"], purpose=state["lease"].get("purpose", ""))


def encode(data):
    return base64.b64encode(json.dumps(data, separators=(",", ":")).encode()).decode()


def watermark(state):
    lease = state.get("lease", {})
    display = {k: lease[k] for k in ("until", "hidden", "human", "pr", "beat", "claim", "generation") if k in lease}
    display["waiting"] = len(state["queue"])
    if lease:
        task = " ".join(lease.get("purpose", "").split()) or ("Personal use" if lease.get("human") else "Testing")
        pr = lease.get("pr")
        if pr and f"#{pr}" not in task.split():
            task = f"#{pr} · {task}"
        # Existing APKs render the mirror's owner field. The lease keeps the real owner.
        display["owner"] = task if len(task) <= 48 else task[:47].rstrip() + "…"
    return display


def commit(adb, serial, revision, state, package, sampled):
    # Never hold the device lock across a network round trip. Compare revisions inside flock.
    mirrors = " ".join(shlex.quote(f"/sdcard/Android/data/{name}/files") for name in sorted({package, STANDARD}))
    label = state.get("lease", {})
    deadline = int(label.get("until", sampled + 6))
    deadline = min(deadline, state.get("_deadline", deadline))
    display = watermark(state)
    persistent = {k: v for k, v in state.items() if not k.startswith("_")}
    expected = shlex.quote(state.get("_control", ""))
    session = f"""{WORKERS}
if [ -z "$workers$sessions" ]; then echo retry; exit 0; fi""" if state.get("_inherited") else ""
    script = f"""set -e
mkdir -p {ROOT}
cd {ROOT}
(
flock -x 9
control() {{ if [ -f {CONTROL} ]; then cat {CONTROL}; fi; }}
if [ "$(control)" != {expected} ]; then echo retry; exit 0; fi
read up rest < /proc/uptime
if [ "${{up%%.*}}" -gt {sampled + 5} ] || [ "${{up%%.*}}" -ge {deadline} ]; then
    echo retry
    exit 0
fi
rev=empty
if [ -f state ]; then read rev < state; fi
if [ "$rev" != {shlex.quote(revision)} ] || [ "$(cat /proc/sys/kernel/random/boot_id)" != {shlex.quote(state['boot'])} ]; then
    echo retry
    exit 0
fi
{session}
echo {secrets.token_hex(12)} > next
echo {encode(persistent)} | base64 -d >> next
mv next state
for dir in {mirrors}; do
if [ -d "$dir" ]; then
    (settings get global boot_count > "$dir/.dd-lease-next" &&
     echo {encode(display)} | base64 -d >> "$dir/.dd-lease-next" &&
     mv "$dir/.dd-lease-next" "$dir/.dd-lease") 2>/dev/null || echo mirror-unavailable
fi
done
echo saved
) 9>>lock
am broadcast -a com.droiddeck.launcher.RESERVATION_CHANGED -n {STANDARD}/.ui.ReservationRefresh >/dev/null 2>&1 || true
am broadcast --receiver-registered-only -a com.droiddeck.launcher.RESERVATION_CHANGED -p {shlex.quote(package)} >/dev/null 2>&1 || true
if [ "$(if [ -f {CONTROL} ]; then cat {CONTROL}; fi)" != {expected} ]; then echo changed; fi"""
    reply = shell(adb, serial, script)
    if reply.startswith("retry"):
        return False
    if reply.endswith("saved\nchanged"):
        # A local action raced the mirror or broadcast. Never grant a stale token.
        _, current, now, wall = snapshot(adb, serial)
        if label and current.get("lease", {}).get("id") != label["id"]:
            raise LeaseError(f"Reservation changed on device: {public(current, now, wall)}")
        state.update(current)
        return True
    if not reply.endswith("saved"):
        raise LeaseError("Device did not confirm reservation update")
    if "mirror-unavailable" in reply:
        print("Reservation saved, watermark unavailable", file=sys.stderr)
    return True


def public(state, now, wall):
    lease = state.get("lease")
    result = {"status": "available", "waiting": [q["owner"] for q in state["queue"]]}
    online = online_claim(state)
    if online:
        result["online"] = {k: online[k] for k in ("owner", "purpose", "since")}
        result["online"].update(leaseEnded=online["id"] != (lease or {}).get("id"), confirmed="pending" not in online)
    if "_personal" in state:
        hold = state["_personal"]
        result.update(status="human", human=True, owner="Personal use", agentsDisabled=hold["blocked"])
        if hold["until"] > now:
            result.update(remaining=hold["until"] - now, expiresAt=wall + hold["until"] - now)
        return result
    if set(state.get("workers", [])) - set(state.get("releasedWorkers", [])):
        result["status"] = "check-active-session"
    if lease:
        result.update({k: v for k, v in lease.items() if k not in ("id", "until", "hidden", "beat", "generation", "claim")})
        if state.get("_requested"):
            result["handoffRequested"] = True
        result.update(status="human" if lease["human"] else "reserved", remaining=lease["until"] - now,
                      expiresAt=wall + lease["until"] - now, heartbeatAge=now - lease["beat"],
                      hiddenSeconds=max(0, lease.get("hidden", 0) - now))
    return result


def change(state, now, wall, key, action, *, info=None, seconds=900, queue=False, adopt=False, package="",
           attempt="", baseline=None):
    lease = state.get("lease")
    line = state["queue"]
    online = state.get("online")
    if (action in ("online", "confirm-online", "withdraw-online") and online and "pending" not in online
            and online.get("package", package) != package):
        raise LeaseError(f"Steam is already online in {online['package']} on this device. Take that offline first.")
    if action == "cancel":
        state["queue"] = [q for q in line if q["id"] != key]
    elif action == "reserve":
        if "_personal" in state:
            return False
        if not adopt and public(state, now, wall)["status"] == "check-active-session":
            return False
        if lease or (line and line[0]["id"] != key):
            if queue:
                entry = next((q for q in line if q["id"] == key), None)
                if entry is None and len(line) < 16:
                    entry = {"id": key, "owner": info["owner"]}
                    line.append(entry)
                if entry is not None:
                    entry["until"] = now + 45
            return False
        state["queue"] = [q for q in line if q["id"] != key]
        state.pop("releasedWorkers", None)
        state["lease"] = dict(info, id=key, startedAt=wall, until=now + seconds, beat=now,
                              generation=state.get("_generation", ""), claim=secrets.token_hex(12))
        claim = state.pop("online", None)
        if claim and "pending" not in claim:
            take_claim(state, claim, key)
    elif not lease or lease["id"] != key:
        raise LeaseError(f"Reservation missing, expired or owned by another session: {public(state, now, wall)}")
    elif action == "admit" and (line or state.get("_requested") or "_personal" in state):
        raise LeaseError("Device handoff requested. Release before starting new work.")
    elif action == "admit":
        # The original lease must cover dispatch and the command even if a handoff stops renewal.
        if lease["until"] - now < seconds + 20:
            raise LeaseError("Reservation ending soon. Use hold before starting new work.")
    elif action == "online":
        if state.get("_requested"):
            raise LeaseError("Device handoff requested. Release instead of going online.")
        claim = state.get("online")
        if not claim or "pending" in claim:
            claim = {"since": wall, "package": package, "pending": now + 60, "attempt": attempt}
        take_claim(state, claim, key)
    elif action == "withdraw-online":
        claim = state.get("online", {})
        if "pending" in claim and claim["attempt"] == attempt:
            state.pop("online")
    elif action == "signing-out":
        if "online" in state:
            state["online"]["before"] = baseline
    elif action == "confirm-online":
        claim = state.get("online", {})
        if claim.get("id") != key or ("pending" in claim and claim["attempt"] != attempt):
            raise LeaseError("The online claim expired before it was confirmed. Retry.")
        state["_deadline"] = claim.pop("pending", now + 6)
    elif action == "offline":
        state.pop("online", None)
    elif action == "release":
        state.pop("lease")
        state["releasedWorkers"] = list(state.get("workers", []))
        if state.pop("_requested", False):
            state["_personal"] = {"until": 0, "blocked": False}
    else:
        lease["beat"] = now
        if action == "hide":
            lease["hidden"] = now + seconds
        elif action in ("touch", "hold"):
            if not state.get("_requested"):
                lease["until"] = max(lease["until"], now + seconds)
        else:
            raise ValueError(action)
    return True


def update(adb, serial, package, token, action, **options):
    key = hashlib.sha256(token.encode()).hexdigest()
    for _ in range(8):
        revision, state, now, wall = snapshot(adb, serial)
        acquired = change(state, now, wall, key, action, package=package, **options)
        if state.get("_requested") and acquired:
            print("Personal handoff requested. Finish current work and release now. Lease will not renew.", file=sys.stderr)
        if "_personal" in state and action == "reserve":
            return None
        if not acquired and not options.get("queue"):
            return None
        try:
            saved = commit(adb, serial, revision, state, package, now)
        except DeviceResolutionError as exc:
            if action != "reserve" or not acquired:
                raise
            try:
                _, current, now, wall = snapshot(adb, serial)
                if current.get("lease", {}).get("id") == key:
                    return public(current, now, wall)
            except (DeviceResolutionError, ValueError, IndexError):
                pass
            raise UnconfirmedClaim(serial, token) from exc
        if saved:
            return public(state, now, wall) if acquired else None
        time.sleep(random.uniform(.04, .25))
    raise LeaseError(f"Concurrent reservation changes on {serial}, retry")


def probe(adb, group):
    for serial in group["transports"]:
        try:
            _, state, now, wall = snapshot(adb, serial)
            soc, android, ram, displays, gpu, free, root = shell(adb, serial, HARDWARE).splitlines()
            status = public(state, now, wall)
            return dict(group, serial=serial, soc=soc, android=android, ramMiB=int(ram),
                        screens=int(displays), gpu=gpu.strip(), freeMiB=int(free) // 1024,
                        suPresent=root != "no", reservation=status)
        except (DeviceResolutionError, ValueError, IndexError) as exc:
            error = str(exc)
    return dict(group, reservation={"status": "unknown", "error": error})


def fleet(adb):
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
        return list(pool.map(lambda group: probe(adb, group), devices(adb)))


def online_elsewhere(adb, serial):
    """Online claims on the other connected devices, and the devices that could not be asked."""
    key = hashlib.sha256(os.getenv("DD_LEASE", "").encode()).hexdigest()

    def ask(group):
        for transport in group["transports"] * 2:
            try:
                _, state, now, wall = snapshot(adb, transport)
                return online_claim(state), dict(public(state, now, wall).get("online", {}), device=group.get("model"))
            except (DeviceResolutionError, ValueError, IndexError):
                pass
        return None, None

    others = [g for g in devices(adb) if serial not in g["transports"]]
    if not others:
        return [], []
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
        answers = list(pool.map(ask, others))
    # The caller's own claim shows up here when one of this device's transports could not be identified.
    held = [shown for claim, shown in answers if claim and claim["id"] != key]
    return held, [g.get("model") or g["transports"][0] for g, (_, shown) in zip(others, answers) if shown is None]


def online_refusal(held, unchecked=()):
    if not held:
        error = OnlineBusy(f"{', '.join(unchecked)} did not answer and could be the online device. Reconnect it, or "
                           "check it yourself and add --ignore-unreachable.")
        error.code = "ONLINE_UNCHECKED"
        return error
    claim = held[0]
    ended = ", lease ended but its session still runs" if claim["leaseEnded"] else ""
    return OnlineBusy(f"{claim['device']} is the online device ({claim['owner']}: {claim['purpose']}{ended}). "
                      "Steam allows one device in a game per account, so stay offline until it is done: "
                      "`droiddeckctl steam offline`, or wait with `steam online --wait SECONDS`.")


def claim_online(adb, serial, package, wait=0, ignore_unreachable=False):
    """Claim, look again, then confirm. Two devices claiming at once both see the other and both step back.

    An unconfirmed claim expires, so losing the connection halfway does not leave one behind.
    """
    current = snapshot(adb, serial)[1].get("online")
    if current and "pending" not in current and guard(adb, serial, package, "online")["online"]["confirmed"]:
        return unavailable(adb)
    deadline = time.monotonic() + wait
    while True:
        held, unchecked = online_elsewhere(adb, serial)
        if not held and (ignore_unreachable or not unchecked):
            attempt = secrets.token_hex(8)
            guard(adb, serial, package, "online", attempt=attempt)
            held, unchecked = online_elsewhere(adb, serial)
            if not held and (ignore_unreachable or not unchecked):
                guard(adb, serial, package, "confirm-online", attempt=attempt)
                return unchecked + unavailable(adb)
            left = guard(adb, serial, package, "withdraw-online", attempt=attempt)
            if left.get("online", {}).get("confirmed"):
                return unavailable(adb)  # Another command under this lease confirmed the claim meanwhile.
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise online_refusal(held, unchecked)
        time.sleep(min(remaining, random.uniform(4, 9)))


def matches(group, args):
    return ("serial" in group and group["screens"] >= (2 if args.dual_screen else 1)
            and args.soc.lower() in group["soc"].lower() and args.gpu.lower() in group["gpu"].lower()
            and (not args.root or group["suPresent"]) and group["freeMiB"] >= args.min_free)


def reserve(adb, args, package):
    token = secrets.token_urlsafe(24)
    queued = set()
    try:
        return acquire(adb, args, package, token, queued)
    finally:
        for serial in queued:
            try:
                update(adb, serial, package, token, "cancel")
            except (DeviceResolutionError, ValueError, IndexError):
                pass  # A disconnected waiter's queue position expires on the device.


def acquire(adb, args, package, token, queued):
    host = os.getenv("DD_HOST_LABEL") or socket.gethostname()
    owner = f"{args.agent}@{host}/{args.session or secrets.token_hex(3)}"
    try:
        branch = subprocess.run(["git", "branch", "--show-current"], capture_output=True, text=True).stdout.strip()
    except OSError:
        branch = ""
    info = dict(owner=owner[:96], branch=branch[:100], purpose=args.purpose[:140], pr=args.pr, human=args.human)
    deadline = time.monotonic() + args.wait
    while True:
        target = args.serial or (None if args.any else os.getenv("ADB_SERIAL") or os.getenv("ANDROID_SERIAL"))
        if target:
            selected = resolve_serial(adb, target)
            groups = [probe(adb, {"transports": [selected]})]
        else:
            groups = fleet(adb)
        candidates = sorted((g for g in groups if matches(g, args)),
                            key=lambda g: (g["screens"], g["suPresent"], -g["freeMiB"]))
        for group in candidates:
            if group["reservation"]["status"] == "check-active-session" and not (target and args.adopt):
                continue
            serial = group["serial"]
            queue = args.wait > 0 and bool(target)
            if queue:
                queued.add(serial)
            status = update(adb, serial, package, token, "reserve", info=info, seconds=args.minutes * 60,
                            adopt=bool(target and args.adopt), queue=queue)
            if status:
                queued.discard(serial)
                return {"deviceSerial": serial, "reservation": status, "lease": token}
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise LeaseError(f"No matching free device: {[(g.get('model'), g['reservation']) for g in groups]}")
        time.sleep(min(remaining, random.uniform(4, 7)))


def minutes(value):
    number = int(value)
    if not 1 <= number <= 240:
        raise argparse.ArgumentTypeError("duration must be 1 to 240 minutes")
    return number


def add_commands(commands):
    take = commands.add_parser("reserve", help="claim one matching device, export lease as DD_LEASE")
    take.add_argument("--any", action="store_true", help="ignore ADB environment defaults")
    take.add_argument("--dual-screen", action="store_true")
    take.add_argument("--root", action="store_true", help="require su on PATH")
    take.add_argument("--soc", default="")
    take.add_argument("--gpu", default="")
    take.add_argument("--min-free", type=int, default=0, help="minimum free MiB")
    take.add_argument("--purpose", required=True)
    take.add_argument("--agent", default="agent")
    take.add_argument("--session")
    take.add_argument("--pr", type=int)
    take.add_argument("--human", action="store_true")
    take.add_argument("--adopt", action="store_true", help="explicit target only, after checking unowned game workers")
    take.add_argument("--minutes", type=minutes, default=15)
    take.add_argument("--wait", type=int, default=0, help="seconds to wait")
    commands.add_parser("release", help="release your device")
    commands.add_parser("reservation", help="show device ownership without touching the app")
    commands.add_parser("hold", help="extend your lease").add_argument("--minutes", type=minutes, default=30)
    commands.add_parser("hide", help="temporarily hide watermark for captures").add_argument(
        "--minutes", type=minutes, default=5)
    commands.add_parser("install", help="update APK under lease").add_argument("apk")
    commands.add_parser("adb", help="run device adb under lease").add_argument("arguments", nargs=argparse.REMAINDER)


def guard(adb, serial, package, action="touch", seconds=900, **options):
    return update(adb, serial, package, os.getenv("DD_LEASE", ""), action, seconds=seconds, **options)


def bounded_shell(adb, serial, command, seconds, *, capture=False):
    revision, state, now, wall = snapshot(adb, serial)
    key = hashlib.sha256(os.getenv("DD_LEASE", "").encode()).hexdigest()
    change(state, now, wall, key, "admit", seconds=seconds)
    # Check the original snapshot on the device immediately before dispatch, including after a host sleep.
    latest = state["lease"]["until"] - seconds - 5
    script = f"""set -e
test "$(cat /proc/sys/kernel/random/boot_id)" = {shlex.quote(state['boot'])}
read revision < {ROOT}/state
test "$revision" = {shlex.quote(revision)}
test "$(if [ -f {CONTROL} ]; then cat {CONTROL}; fi)" = {shlex.quote(state.get('_control', ''))}
read up rest < /proc/uptime
test "${{up%%.*}}" -le {latest}
exec timeout -k 3 {seconds} sh -c {shlex.quote(command)}"""
    try:
        return subprocess.run([adb, "-s", serial, "shell", script], stdin=subprocess.DEVNULL,
                              capture_output=capture, timeout=seconds + 10)
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise DeviceResolutionError("No completion confirmation from bounded device command") from exc


@contextmanager
def working(adb, serial, package):
    guard(adb, serial, package)
    stop = threading.Event()

    def heartbeat():
        while not stop.wait(60):
            try:
                guard(adb, serial, package)
            except DeviceResolutionError as exc:
                print(f"Reservation renewal failed: {exc}", file=sys.stderr)
                if isinstance(exc, LeaseError):
                    return

    thread = threading.Thread(target=heartbeat, daemon=True)
    thread.start()
    try:
        yield
    finally:
        stop.set()
        thread.join()
