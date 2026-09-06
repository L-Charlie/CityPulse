#!/usr/bin/env python3
"""Run the existing k6 shop matrix until a capacity knee is bounded."""

import argparse
import csv
import json
import math
import os
import subprocess
from pathlib import Path


def rounded_rate(value, resolution):
    return max(resolution, int(round(value / resolution)) * resolution)


def next_higher(rate, multiplier, resolution):
    return max(rate + resolution, rounded_rate(rate * multiplier, resolution))


def midpoint(low, high, resolution):
    candidate = rounded_rate((low + high) / 2, resolution)
    if candidate <= low:
        return low + resolution
    if candidate >= high:
        return high - resolution
    return candidate


def rows_for_target(summary_path, target):
    if not summary_path.exists():
        return []
    with summary_path.open(encoding="utf-8-sig") as stream:
        return [row for row in csv.DictReader(stream)
                if int(float(row["target_rps"])) == target]


def target_passed(capacity_summary, target):
    with capacity_summary.open(encoding="utf-8-sig") as stream:
        for row in csv.DictReader(stream):
            if int(float(row["target_rps"])) == target:
                return row["slo_pass"].lower() == "true", row
    raise RuntimeError(f"target {target} missing from {capacity_summary}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--project-root", default=".")
    parser.add_argument("--label", required=True)
    parser.add_argument("--workload", default="hotset")
    parser.add_argument("--start-rps", type=int, required=True)
    parser.add_argument("--max-rps", type=int, required=True)
    parser.add_argument("--multiplier", type=float, default=1.4)
    parser.add_argument("--resolution-rps", type=int, default=100)
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--duration", default="60s")
    parser.add_argument("--warmup-duration", default="15s")
    parser.add_argument("--base-url", default="http://localhost:18081")
    parser.add_argument("--output-dir", required=True)
    args = parser.parse_args()

    root = Path(args.project_root).resolve()
    output = Path(args.output_dir)
    if not output.is_absolute():
        output = root / output
    output.mkdir(parents=True, exist_ok=True)
    raw_summary = output / "summary.csv"
    capacity_summary = output / "capacity-summary.csv"
    tested = []

    def run(rate):
        existing = rows_for_target(raw_summary, rate)
        if len(existing) < args.repeats:
            sequence = ",".join(
                f"{rate}:{repeat}" for repeat in range(len(existing) + 1, args.repeats + 1))
            env = os.environ.copy()
            env.update({
                "BASE_URL": args.base_url, "LABEL": args.label,
                "WORKLOAD": args.workload, "RATES": str(rate),
                "REPEATS": str(args.repeats), "RUN_SEQUENCE": sequence,
                "DURATION": args.duration, "WARMUP_DURATION": args.warmup_duration,
                "WARMUP_RATE": "target", "OUTPUT_DIR": str(output),
            })
            subprocess.run(["bash", "bench/run_capacity_matrix.sh"], cwd=root,
                           env=env, check=True)
        passed, aggregate = target_passed(capacity_summary, rate)
        tested.append({"targetRps": rate, "passed": passed, "aggregate": aggregate})
        return passed

    start = rounded_rate(args.start_rps, args.resolution_rps)
    if run(start):
        low, high, current = start, None, start
        while current < args.max_rps:
            candidate = min(args.max_rps,
                            next_higher(current, args.multiplier, args.resolution_rps))
            if candidate == current:
                break
            if run(candidate):
                low, current = candidate, candidate
            else:
                high = candidate
                break
    else:
        low, high, current = None, start, start
        while current > args.resolution_rps:
            candidate = rounded_rate(current / args.multiplier, args.resolution_rps)
            if candidate >= current:
                candidate = current - args.resolution_rps
            if run(candidate):
                low = candidate
                break
            high, current = candidate, candidate

    while low is not None and high is not None:
        stopping_width = max(200, math.ceil(low * 0.05 / args.resolution_rps)
                             * args.resolution_rps)
        if high - low <= stopping_width:
            break
        candidate = midpoint(low, high, args.resolution_rps)
        if run(candidate):
            low = candidate
        else:
            high = candidate

    decision = {
        "label": args.label, "workload": args.workload,
        "lastPassingTargetRps": low, "firstFailingTargetRps": high,
        "bounded": low is not None and high is not None, "tested": tested,
    }
    (output / "adaptive-decision.json").write_text(
        json.dumps(decision, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(decision, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
