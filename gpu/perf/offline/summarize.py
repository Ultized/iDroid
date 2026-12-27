# SPDX-License-Identifier: GPL-3.0-or-later
"""Summarize completed idroid-offline runs. Times in ms, nearest-rank percentiles."""
import csv
import math
import re
import statistics
import sys
from pathlib import Path


def percentile(values, p):
    return sorted(values)[math.ceil(len(values) * p / 100) - 1]


def summarize(path):
    groups = {}
    with path.open(encoding="utf-8-sig", newline="") as f:
        # Some Android Vulkan drivers send their memory profiler banner to stdout.
        lines = (line for line in f if "[MEMPROF] Memory instrumentation" not in line)
        for row in csv.DictReader(lines):
            key = row["scene"], row["mode"]
            samples = groups.setdefault(key, [])
            if int(row["frame"]) != len(samples) or int(row["wall_ns"]) <= 0:
                raise ValueError(f"{path}: invalid frame in {key}")
            samples.append(tuple(int(row[k]) for k in ("wall_ns", "gpu_ns", "pixels")))
    expected = {(s, m) for s in ("Composite", "Drag", "Scroll") for m in ("full", "retained")}
    if (set(groups) != expected | {("Heap", "256queries")} or
            len({len(groups[k]) for k in expected}) != 1 or len(groups["Heap", "256queries"]) != 200):
        raise ValueError(f"{path}: incomplete replay")
    print(path.name, "     n    p50    p95    p99    max    FPS  late  gpu50  MPix/frame")
    for (scene, mode), samples in groups.items():
        wall, gpu, pixels = zip(*samples)
        times = " ".join(f"{percentile(wall, p) / 1e6:6.3f}" for p in (50, 95, 99, 100))
        print(f"{scene:9} {mode:10} {len(wall):4} {times}", end="")
        if scene == "Heap":
            print(f"   {statistics.median(wall) / 256:.1f} ns/query")
        else:
            print(f" {1e9 / statistics.mean(wall):6.1f} {sum(t*120 > 10**9 for t in wall):5}"
                  f" {statistics.median(gpu) / 1e6:6.3f} {statistics.mean(pixels)/1e6:8.3f}")


def host_log(path):
    """Rates cover the logged windows only. Never pool their medians as raw frames."""
    text = path.read_text(encoding="utf-8", errors="replace")
    display = re.findall(r"the display: (\d+) frames to the app in ([\d.]+) s", text)
    intervals = [(int(n), float(s)) for n, s in display if float(s) > 0]
    if not intervals:
        raise ValueError(f"{path}: no gpu-host delivery intervals")
    total = sum(n for n, _ in intervals)
    seconds = sum(s for _, s in intervals)
    rates = [n / s for n, s in intervals]
    print(f"{path.name}: {total} frames over {len(intervals)} logged intervals "
          f"({seconds:.2f} s), {total/seconds:.2f} frames/s, peak interval {max(rates):.2f}")
    hints = re.findall(r"([\d.]+) ms from swap to picture at the median \(longest ([\d.]+)", text)
    if hints:
        over = sum(float(m) * 120 > 1000 for m, _ in hints)
        print(f"{over}/{len(hints)} intervals with median swap-to-picture > 8.33 ms, "
              f"longest {max(float(t) for _, t in hints):.1f} ms. No per-frame percentiles.")


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit("usage: python summarize.py RUN.csv [gpu-host.log ...]")
    for arg in sys.argv[1:]:
        (host_log if arg.endswith(".log") else summarize)(Path(arg))
