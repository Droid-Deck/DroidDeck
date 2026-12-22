#!/usr/bin/env python3
"""Compare first WebGL pixel reads in an isolated, windowed Chromium on PanVK."""

import argparse
import json
import math
import os
import select
import shutil
import signal
import subprocess
import sys
import tempfile
import time


PROBE = """
(async () => {
    const frame = () => new Promise(requestAnimationFrame);
    await frame();
    await frame();
    const canvas = document.createElement("canvas");
    canvas.width = 1280;
    canvas.height = 720;
    document.body.append(canvas);
    const gl = canvas.getContext("webgl2", {alpha: false, depth: false, antialias: false});
    if (!gl) throw Error("No WebGL 2 context");
    let lost = false;
    canvas.addEventListener("webglcontextlost", () => { lost = true; });
    const colors = [[224,48,80], [32,180,96], [32,112,224], [232,176,32]];
    const pixel = new Uint8Array(4);
    const result = {reads: 0, mismatches: 0, first: null, batches: [], callbacks: []};
    let previous;
    gl.enable(gl.SCISSOR_TEST);
    for (let n = 0; n < 120; n++) {
        await frame();
        if (lost || gl.isContextLost()) throw Error("WebGL context lost");
        if (document.hidden) throw Error("Page hidden");
        const start = performance.now();
        if (previous !== undefined) result.callbacks.push(start - previous);
        previous = start;
        for (let i = 0; i < 4; i++) {
            const expected = colors[(i + 2 * (n % 2)) % 4];
            gl.scissor(i * 320, 0, 320, 720);
            gl.clearColor(...expected.map(c => c / 255), 1);
            gl.clear(gl.COLOR_BUFFER_BIT);
            if (n % 2) gl.flush();
            else gl.finish();
            pixel.fill(77);
            gl.readPixels(i * 320 + 120, 345, 1, 1, gl.RGBA, gl.UNSIGNED_BYTE, pixel);
            if (gl.isContextLost()) throw Error("WebGL context lost");
            if (gl.getError() !== gl.NO_ERROR) throw Error("Read failed");
            result.reads++;
            if (pixel[3] !== 255 || expected.some((c, j) => Math.abs(c - pixel[j]) > 1)) {
                result.mismatches++;
                if (!result.first) result.first = {frame: n, strip: i, expected: [...expected, 255], got: [...pixel]};
            }
        }
        result.batches.push(performance.now() - start);
    }
    return result;
})()
"""


def command(binary, profile, enabled):
    args = [binary, "--user-data-dir=" + str(profile), "--no-first-run", "--no-default-browser-check",
            "--disable-sync", "--disable-background-networking", "--proxy-server=http://127.0.0.1:9",
            "--remote-debugging-pipe", "--ozone-platform=x11", "--use-gl=angle", "--use-angle=vulkan",
            "--use-vulkan=native"]
    if enabled:
        args.append("--enable-features=Vulkan,VulkanFromANGLE")
    else:
        args.extend(["--enable-features=Vulkan", "--disable-features=VulkanFromANGLE"])
    return args + ["about:blank"]


class Pipe:
    def __init__(self, proc):
        self.proc = proc
        self.deadline = time.monotonic() + 35
        self.pending = b""
        self.sequence = 0

    def call(self, method, params=None, session=None):
        self.sequence += 1
        msg = dict(id=self.sequence, method=method, params=params or {})
        if session:
            msg["sessionId"] = session
        self.proc.stdin.write(json.dumps(msg).encode() + b"\0")
        self.proc.stdin.flush()
        while time.monotonic() < self.deadline:
            if b"\0" not in self.pending:
                if not select.select([self.proc.stdout], [], [], max(0, self.deadline - time.monotonic()))[0]:
                    break
                block = os.read(self.proc.stdout.fileno(), 65536)
                if not block:
                    raise RuntimeError("Chromium closed the debugging pipe")
                self.pending += block
                continue
            message, self.pending = self.pending.split(b"\0", 1)
            reply = json.loads(message)
            if reply.get("id") == self.sequence:
                if "error" in reply:
                    raise RuntimeError(method + " failed")
                return reply["result"]
        raise TimeoutError("Timed out waiting for " + method)


def check_backend(gpu):
    renderer = (gpu.get("auxAttributes") or {}).get("glRenderer") or ""
    status = gpu["featureStatus"]
    if not all(term in renderer.lower() for term in ("angle", "vulkan", "mali", "panvk")) or "zink" in renderer.lower():
        raise RuntimeError("Expected ANGLE Vulkan on PanVK, got " + renderer)
    if status.get("vulkan") != "enabled_on" or any(status.get(k) != "enabled" for k in ("gpu_compositing", "webgl")):
        raise RuntimeError("Vulkan, GPU compositing and hardware WebGL are required")
    return renderer


def gpu_pid(pipe):
    processes = pipe.call("SystemInfo.getProcessInfo")["processInfo"]
    ids = [p["id"] for p in processes if p["type"].lower() == "gpu"]
    if len(ids) != 1:
        raise RuntimeError("Expected one GPU process")
    return ids[0]


def timing_ms(samples, expected):
    if (not isinstance(samples, list) or len(samples) != expected or
            any(type(t) not in (int, float) or not math.isfinite(t) or t < 0 for t in samples)):
        raise RuntimeError("Incomplete WebGL timings")
    times = sorted(samples)
    return {"count": len(times), "p95": round(times[math.ceil(len(times) * .95) - 1], 2),
            "max": round(times[-1], 2), "over100": sum(t > 100 for t in times)}


def probe_error(details):
    description = (details.get("exception") or {}).get("description") or ""
    first = description.partition("\n")[0]
    for reason in ("No WebGL 2 context", "Page hidden", "WebGL context lost", "Read failed"):
        if first == "Error: " + reason:
            return "WebGL probe did not complete: " + reason
    return "WebGL probe did not complete"


def measure(pipe):
    while True:
        targets = pipe.call("Target.getTargets")["targetInfos"]
        target = next((t for t in targets if t["type"] == "page" and t["url"] == "about:blank"), None)
        if target:
            break
        time.sleep(.1)
    session = pipe.call("Target.attachToTarget", {"targetId": target["targetId"], "flatten": True})["sessionId"]
    version = pipe.call("Browser.getVersion")["product"]
    pid = gpu_pid(pipe)
    response = pipe.call("Runtime.evaluate", {"expression": PROBE, "awaitPromise": True, "returnByValue": True}, session)
    if "exceptionDetails" in response:
        raise RuntimeError(probe_error(response["exceptionDetails"] or {}))
    result = response["result"]["value"]
    result["browser"] = version
    result["renderer"] = check_backend(pipe.call("SystemInfo.getInfo")["gpu"])
    if pid != gpu_pid(pipe):
        raise RuntimeError("Chromium restarted its GPU process")
    if (result["reads"] != 480 or type(result["mismatches"]) is not int
            or not 0 <= result["mismatches"] <= result["reads"]):
        raise RuntimeError("Incomplete pixel checks")
    batches = result.pop("batches", None)
    if not isinstance(batches, list):
        raise RuntimeError("Incomplete WebGL timings")
    result["timingMs"] = {
        "finishBatch": timing_ms(batches[::2], 60),
        "flushBatch": timing_ms(batches[1::2], 60),
        "callbackInterval": timing_ms(result.pop("callbacks", None), 119),
    }
    return result


def probe(binary, enabled):
    with tempfile.TemporaryDirectory(prefix="dd-webgl-") as profile:
        args = command(binary, profile, enabled)
        # Chromium's debugging pipe uses descriptors 3 and 4. Keep stdout out of the protocol.
        proc = subprocess.Popen(["/bin/sh", "-c", 'exec "$@" 3<&0 4>&1 </dev/null >/dev/null', "probe", *args],
                                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                start_new_session=True)
        with proc:
            try:
                pipe = Pipe(proc)
                result = measure(pipe)
                pipe.call("Browser.close")
            finally:
                try:
                    proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    os.killpg(proc.pid, signal.SIGTERM)
                    try:
                        proc.wait(timeout=3)
                    except subprocess.TimeoutExpired:
                        os.killpg(proc.pid, signal.SIGKILL)
        if proc.returncode:
            raise RuntimeError("Chromium exited with status %s" % proc.returncode)
        return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--control", action="store_true", help="explicitly disable VulkanFromANGLE")
    args = parser.parse_args()
    binary = shutil.which("chromium")
    if not binary or not os.environ.get("DISPLAY"):
        parser.error("Run inside a KDE session with Chromium and Xwayland available")
    try:
        result = probe(binary, not args.control)
    except (OSError, RuntimeError, ValueError, KeyError, TypeError) as e:
        print("Inconclusive:", e, file=sys.stderr)
        return 2
    print(json.dumps(dict(requestedVulkanFromANGLE=not args.control, **result)))
    return int(result["mismatches"] > 0)


if __name__ == "__main__":
    sys.exit(main())
