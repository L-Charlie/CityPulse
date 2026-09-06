#!/usr/bin/env python3
"""Summarize paired k6 rate-limit A/B runs into auditable CSV files."""

import argparse
import csv
import json
import statistics
from pathlib import Path


STAGES = (
    ("baseline_0_5", 0.5),
    ("near_capacity_0_9", 0.9),
    ("overload_1_5", 1.5),
    ("overload_high", None),
    ("recovery_0_5", 0.5),
)
RAW_FIELDS = (
    "repeat", "variant", "stage", "target_rps", "accepted_qps", "rejected_qps",
    "observed_qps", "attainment", "accepted_p99_ms", "rejected_p99_ms",
)
MEDIAN_FIELDS = (
    "variant", "stage", "runs", "target_rps", "median_accepted_qps",
    "median_rejected_qps", "median_observed_qps", "median_attainment",
    "median_accepted_p99_ms", "median_rejected_p99_ms",
)


def load_metadata(path):
    values = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            values[key] = value
    return values


def metric(data, name, key, default=0.0):
    return data.get("metrics", {}).get(name, {}).get("values", {}).get(key, default)


def write_csv(path, fields, rows):
    with path.open("w", newline="", encoding="utf-8-sig") as stream:
        writer = csv.DictWriter(stream, fieldnames=fields)
        writer.writeheader()
        writer.writerows(rows)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", required=True)
    args = parser.parse_args()

    root = Path(args.root).resolve()
    rows = []
    for summary_path in sorted(root.glob("run-*/*/k6-summary.json")):
        repeat = int(summary_path.parents[1].name.removeprefix("run-"))
        variant = summary_path.parent.name
        metadata = load_metadata(summary_path.with_name("metadata.txt"))
        baseline = float(metadata["baseline_capacity"])
        stage_seconds = float(metadata["stage_seconds"])
        high_factor = float(metadata["high_overload_factor"])
        data = json.loads(summary_path.read_text(encoding="utf-8"))

        for stage, factor in STAGES:
            target = baseline * (high_factor if factor is None else factor)
            accepted = float(metric(data, f"accepted_requests{{load_stage:{stage}}}", "count"))
            rejected = float(metric(data, f"rejected_requests{{load_stage:{stage}}}", "count"))
            accepted_qps = accepted / stage_seconds
            rejected_qps = rejected / stage_seconds
            observed_qps = accepted_qps + rejected_qps
            rows.append({
                "repeat": repeat,
                "variant": variant,
                "stage": stage,
                "target_rps": round(target, 3),
                "accepted_qps": round(accepted_qps, 3),
                "rejected_qps": round(rejected_qps, 3),
                "observed_qps": round(observed_qps, 3),
                "attainment": round(observed_qps / target, 4) if target else 0,
                "accepted_p99_ms": round(float(metric(
                    data, f"accepted_latency{{load_stage:{stage}}}", "p(99)"
                )), 3),
                "rejected_p99_ms": round(float(metric(
                    data, f"rejected_latency{{load_stage:{stage}}}", "p(99)"
                )), 3),
            })

    if not rows:
        raise SystemExit(f"no paired rate-limit summaries found under {root}")

    medians = []
    for variant in sorted({row["variant"] for row in rows}):
        for stage, _ in STAGES:
            group = [row for row in rows if row["variant"] == variant and row["stage"] == stage]
            if not group:
                continue
            medians.append({
                "variant": variant,
                "stage": stage,
                "runs": len(group),
                "target_rps": statistics.median(row["target_rps"] for row in group),
                "median_accepted_qps": round(statistics.median(row["accepted_qps"] for row in group), 3),
                "median_rejected_qps": round(statistics.median(row["rejected_qps"] for row in group), 3),
                "median_observed_qps": round(statistics.median(row["observed_qps"] for row in group), 3),
                "median_attainment": round(statistics.median(row["attainment"] for row in group), 4),
                "median_accepted_p99_ms": round(statistics.median(row["accepted_p99_ms"] for row in group), 3),
                "median_rejected_p99_ms": round(statistics.median(row["rejected_p99_ms"] for row in group), 3),
            })

    write_csv(root / "rate-limit-runs.csv", RAW_FIELDS, rows)
    write_csv(root / "rate-limit-medians.csv", MEDIAN_FIELDS, medians)
    print(f"wrote {len(rows)} run-stage rows and {len(medians)} median rows to {root}")


if __name__ == "__main__":
    main()
