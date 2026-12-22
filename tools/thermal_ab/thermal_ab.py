#!/usr/bin/env python3
"""Heat A/B runs on a rooted Android device over adb.

  thermal_ab.py cool --below 45            wait until the hottest CPU zone is under 45 C
  thermal_ab.py sample NAME --seconds 180  sample temperatures, clocks and load into runs/NAME.csv and summarise
  thermal_ab.py fps LAYER --seconds 15     frames on screen for a SurfaceFlinger layer whose name contains LAYER
  thermal_ab.py summary runs/*.csv         one line per run

Method that gave repeatable numbers: kill every other app, cool to the same start temperature, cold-launch, load the
same save and scene, settle 20 s, sample 180 s, and measure fps in the same window. Keep the device's in-game settings
identical between runs and compare at equal frame rates (cap both) before reading heat differences. The device's
serial comes from ANDROID_SERIAL; it must have `su`.
"""
import argparse
import csv
import os
import re
import statistics
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
REMOTE = "/data/local/tmp/thermal_ab_sampler.sh"


def adb(*args, check=True):
    out = subprocess.run(["adb", *args], capture_output=True, text=True)
    if check and out.returncode != 0:
        sys.exit(out.stderr.strip() or f"adb {' '.join(args)} failed")
    return out.stdout


def su(command):
    return adb("shell", "su", "-c", command)


def push_sampler():
    adb("push", os.path.join(HERE, "sampler.sh"), REMOTE)


def sample(name, seconds, interval, out_dir):
    push_sampler()
    remote = f"/data/local/tmp/thermal_ab_{name}.csv"
    su(f"sh {REMOTE} {remote} {seconds} {interval}")
    os.makedirs(out_dir, exist_ok=True)
    local = os.path.join(out_dir, f"{name}.csv")
    with open(local, "w") as f:
        f.write(su(f"cat {remote}"))
    print(summarise(local))


def cool(below, timeout):
    push_sampler()
    deadline = time.time() + timeout
    while time.time() < deadline:
        su(f"sh {REMOTE} /data/local/tmp/thermal_ab_cool.csv 2 1")
        rows = su("cat /data/local/tmp/thermal_ab_cool.csv").strip().splitlines()
        last = rows[-1].split(",") if len(rows) > 1 else []
        if len(last) > 1 and last[1].isdigit() and int(last[1]) < below * 1000:
            print(f"cool: {int(last[1]) / 1000:.1f} C")
            return
        time.sleep(4)
    sys.exit("timed out cooling")


def fps(layer, seconds):
    ts = ["shell", "dumpsys", "SurfaceFlinger", "--timestats"]
    adb(*ts, "-clear", "-enable")
    start = time.monotonic()
    time.sleep(seconds)
    dump = adb(*ts, "-dump")
    elapsed = time.monotonic() - start
    adb(*ts, "-disable")
    best = None
    for part in re.split(r"^displayRefreshRate = ", dump.replace("\r\n", "\n"), flags=re.M)[1:]:
        name = re.search(r"^layerName = (.*)$", part, re.M)
        frames = re.search(r"^totalFrames = (\d+)", part, re.M)
        hist = re.search(r"^present2present histogram is as below:\n(.*)", part, re.M)
        if not (name and frames and hist) or layer not in name.group(1):
            continue
        bins = {int(a): int(b) for a, b in re.findall(r"(\d+)ms=(\d+)", hist.group(1)) if int(b)}
        if best is None or int(frames.group(1)) > best[0]:
            best = (int(frames.group(1)), bins, name.group(1))
    if best is None:
        sys.exit(f"no frames for a layer containing {layer!r}")
    count, bins, name = best
    total = sum(bins.values()) or 1
    slow = 100 * sum(v for k, v in bins.items() if k >= 33) / total
    print(f"{name}: {count / elapsed:.1f} fps over {elapsed:.0f} s, {slow:.0f}% of frames at 33 ms or more")


def summarise(path):
    with open(path) as f:
        rows = list(csv.DictReader(f))[1:]
    if not rows:
        return f"{path}: no rows"

    def col(key, div=1):
        return [int(r[key]) / div for r in rows if r.get(key, "").lstrip("-").isdigit()]

    cpu, gpu, xo = col("cpu_temp", 1000), col("gpu_temp", 1000), col("xo_temp", 1000)
    clocks = [k for k in rows[0] if k.startswith("f_")]
    clock_text = "/".join(f"{statistics.mean(col(k, 1000)):.0f}" for k in clocks)
    name = os.path.splitext(os.path.basename(path))[0]
    gpu_text = f"gpu {statistics.mean(col('gpu_mhz')):.0f} MHz busy {statistics.mean(col('gpu_busy')):.0f}%" if col("gpu_mhz") else ""
    return (f"{name:22} cpu {cpu[0]:.1f}->{cpu[-1]:.1f} (avg {statistics.mean(cpu):.1f}, max {max(cpu):.1f}) "
            f"gpu avg {statistics.mean(gpu):.1f} | board {xo[0]:.1f}->{xo[-1]:.1f} | "
            f"load {statistics.mean(col('cpu_util')):.0f}% clocks {clock_text} MHz {gpu_text}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("sample")
    p.add_argument("name")
    p.add_argument("--seconds", type=int, default=180)
    p.add_argument("--interval", type=int, default=2)
    p.add_argument("--out", default="runs")
    p = sub.add_parser("cool")
    p.add_argument("--below", type=int, default=45)
    p.add_argument("--timeout", type=int, default=600)
    p = sub.add_parser("fps")
    p.add_argument("layer")
    p.add_argument("--seconds", type=int, default=15)
    p = sub.add_parser("summary")
    p.add_argument("csv", nargs="+")
    args = parser.parse_args()
    if args.command == "sample":
        sample(args.name, args.seconds, args.interval, args.out)
    elif args.command == "cool":
        cool(args.below, args.timeout)
    elif args.command == "fps":
        fps(args.layer, args.seconds)
    else:
        for path in args.csv:
            print(summarise(path))


if __name__ == "__main__":
    main()
