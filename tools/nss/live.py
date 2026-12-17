"""Summarize overlapping SurfaceFlinger --latency snapshots for one layer."""

import argparse
import csv
import itertools
import statistics
from pathlib import Path


def intervals(lines):
    snapshots = []
    for line in lines:
        fields = line.split()
        if len(fields) == 2:
            snapshots.append(set())
        elif len(fields) == 3:
            present = int(fields[1])
            if 0 < present < 2**63 - 1:
                snapshots[-1].add(present)
    if len(snapshots) < 2 or not all(snapshots):
        raise ValueError("No active layer")
    for prev, curr in itertools.pairwise(snapshots):
        if not prev & curr or max(curr) <= max(prev):
            raise ValueError("Layer stalled or frame history wrapped")
    start = max(snapshots[0])
    times = sorted(t for t in set.union(*snapshots) if t >= start)
    return [b - a for a, b in itertools.pairwise(times)]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("traces", type=Path, nargs="+")
    parser.add_argument("--csv", type=Path, required=True)
    args = parser.parse_args()
    with args.csv.open("w", newline="") as output:
        writer = csv.writer(output, lineterminator="\n")
        writer.writerow(["trace", "interval_ns"])
        for path in args.traces:
            samples = intervals(path.read_text().splitlines())
            writer.writerows((path.stem, t) for t in samples)
            p95 = statistics.quantiles(samples, n=100, method="inclusive")[94]
            print(
                f"{path.stem}: {len(samples)} intervals, {sum(samples) / 1e9:.2f} s, "
                f"{1e9 / statistics.mean(samples):.2f} Hz, p95 {p95 / 1e6:.2f} ms"
            )
