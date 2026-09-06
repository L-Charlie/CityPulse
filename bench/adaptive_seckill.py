#!/usr/bin/env python3
"""Bound valid-order capacity using isolated voucher runs."""

import argparse
import json
import math
import os
import statistics
import subprocess
from pathlib import Path

from adaptive_capacity import midpoint, next_higher, rounded_rate


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--project-root", default=".")
    parser.add_argument("--label", default="seckill-capacity")
    parser.add_argument("--start-rps", type=int, required=True)
    parser.add_argument("--max-rps", type=int, required=True)
    parser.add_argument("--duration-seconds", type=int, default=10)
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--multiplier", type=float, default=1.4)
    parser.add_argument("--resolution-rps", type=int, default=50)
    parser.add_argument("--base-url", default="http://localhost:18081")
    parser.add_argument("--token-file", default="tokens.txt")
    parser.add_argument("--output-dir", required=True)
    args = parser.parse_args()

    root = Path(args.project_root).resolve()
    output = Path(args.output_dir)
    if not output.is_absolute():
        output = root / output
    output.mkdir(parents=True, exist_ok=True)
    tested = []

    def run(rate):
        run_results = []
        for repeat in range(1, args.repeats + 1):
            run_dir = output / f"rps-{rate}-run-{repeat}"
            result_path = run_dir / "result.json"
            if not result_path.exists():
                expected = rate * args.duration_seconds
                env = os.environ.copy()
                env.update({
                    "BASE_URL": args.base_url, "MODE": "capacity",
                    "TARGET_RPS": str(rate),
                    "DURATION_SECONDS": str(args.duration_seconds),
                    "STOCK": str(expected + max(100, rate)),
                    "TOKEN_FILE": args.token_file,
                    "RUN_ID": f"{args.label}-{rate}-{repeat}",
                    "OUTPUT_DIR": str(run_dir),
                })
                subprocess.run(["bash", "bench/run_seckill_case.sh"], cwd=root,
                               env=env, check=True)
            run_results.append(json.loads(result_path.read_text(encoding="utf-8")))
        passing_runs = sum(1 for result in run_results if result.get("passed"))
        passed = passing_runs >= math.ceil(args.repeats * 2 / 3)
        tested.append({
            "targetRps": rate, "passingRuns": passing_runs,
            "runs": args.repeats, "passed": passed,
            "medianAcceptedP99Ms": statistics.median(
                float(result.get("acceptedP99Ms") or math.inf) for result in run_results),
            "medianDrainSeconds": statistics.median(
                float(result.get("drainSeconds") or 0) for result in run_results),
        })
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
        stopping_width = max(100, math.ceil(low * 0.05 / args.resolution_rps)
                             * args.resolution_rps)
        if high - low <= stopping_width:
            break
        candidate = midpoint(low, high, args.resolution_rps)
        if run(candidate):
            low = candidate
        else:
            high = candidate

    decision = {
        "label": args.label, "lastPassingTargetRps": low,
        "firstFailingTargetRps": high,
        "bounded": low is not None and high is not None, "tested": tested,
    }
    (output / "adaptive-decision.json").write_text(
        json.dumps(decision, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(decision, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
