#!/usr/bin/env bash
# Run with DroidDeck's debugging tools enabled and a session running the vtest server.
set -euo pipefail
exec python3 - "$(dirname "$0")/../droiddeckctl" "${1:-1}" <<'PY'
import json
import os
import re
import runpy
import shlex
import subprocess
import sys

ctl, compat = sys.argv[1:]
package = os.environ.get("DROIDDECK_PACKAGE") or "com.droiddeck.launcher"
if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_.]*", package):
    sys.exit("Invalid DroidDeck package name")
shared = f"/sdcard/Android/data/{package}/files"
files = f"/data/user/0/{package}/files"


def native(args, serial=None):
    command = [sys.executable, ctl]
    if serial:
        command += ["--serial", serial]
    result = subprocess.run(command + ["native", "--", *args], stdout=subprocess.PIPE, check=True)
    return json.loads(result.stdout)


result = native([
    "/bin/sh", "-c",
    'report=$(/usr/bin/mktemp "$1/.dd-vulkaninfo.XXXXXX") || exit; printf "%s\n" "$report"; shift; exec "$@" >"$report" 2>&1',
    "sh", shared, "/usr/bin/env", "PATH=/usr/local/bin:/usr/bin:/bin", f"DROIDDECK_MALI_COMPAT={compat}", "VN_DEBUG=vtest",
    f"VK_ICD_FILENAMES={files}/venus/virtio_icd.json", f"VTEST_SOCKET_NAME={files}/venus/vtest.sock",
    "vulkaninfo",
])
serial = result["deviceSerial"]
report = result["stdout"]["text"].strip()
if not re.fullmatch(re.escape(shared) + r"/\.dd-vulkaninfo\.[A-Za-z0-9]{6}", report):
    sys.exit(result["stderr"]["text"].strip() or "Could not create the Vulkan report")
adb = runpy.run_path(ctl)["adb_path"](None)
try:
    pulled = subprocess.run([adb, "-s", serial, "exec-out", "cat", shlex.quote(report)])
    status = result["exitCode"]
    sys.exit(pulled.returncode or (status if status >= 0 else 1))
finally:
    native(["/usr/bin/rm", "-f", "--", report], serial)
PY
