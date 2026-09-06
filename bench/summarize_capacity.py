#!/usr/bin/env python3
"""按 target_rps 聚合三轮中位数，并根据 SLO 标记容量拐点。"""

import argparse
import csv
import statistics
import math
from collections import defaultdict
from pathlib import Path


def number(row, key):
    try:
        return float(row.get(key, 0) or 0)
    except ValueError:
        return 0.0


def required_number(row, key):
    try:
        value = row.get(key, "")
        return float(value) if value not in (None, "") else float("inf")
    except ValueError:
        return float("inf")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--input", required=True)
    parser.add_argument("--output")
    parser.add_argument("--p99-slo-ms", type=float, default=100)
    parser.add_argument("--max-error-rate", type=float, default=0.001)
    parser.add_argument("--min-attainment", type=float, default=0.98)
    args = parser.parse_args()

    with Path(args.input).open(encoding="utf-8-sig") as stream:
        rows = list(csv.DictReader(stream))

    groups = defaultdict(list)
    for row in rows:
        groups[int(float(row["target_rps"]))].append(row)

    result = []
    for target in sorted(groups):
        runs = groups[target]
        qps = statistics.median(number(r, "actual_qps") for r in runs)
        p99 = statistics.median(required_number(r, "p99_ms") for r in runs)
        requests = statistics.median(number(r, "requests") for r in runs)
        # 429 是令牌桶的预期拒绝，不计入系统错误；其他非 2xx/3xx 和 socket 错误计入。
        unexpected_non_2xx = statistics.median(
            max(0, number(r, "non_2xx_3xx") - number(r, "rate_rejected")) for r in runs)
        socket_errors = statistics.median(
            sum(number(r, key) for key in (
                "socket_connect_errors", "socket_read_errors",
                "socket_write_errors", "socket_timeouts")) for r in runs)
        error_rate = (unexpected_non_2xx + socket_errors) / requests if requests else 1.0
        attainment = qps / target if target else 0
        passing_runs = 0
        for run in runs:
            run_requests = number(run, "requests")
            run_errors = max(0, number(run, "non_2xx_3xx") - number(run, "rate_rejected"))
            run_errors += sum(number(run, key) for key in (
                "socket_connect_errors", "socket_read_errors",
                "socket_write_errors", "socket_timeouts"))
            run_error_rate = run_errors / run_requests if run_requests else 1.0
            run_attainment = number(run, "actual_qps") / target if target else 0
            if (required_number(run, "p99_ms") <= args.p99_slo_ms
                    and run_error_rate <= args.max_error_rate
                    and run_attainment >= args.min_attainment):
                passing_runs += 1
        required_passing_runs = math.ceil(len(runs) * 2 / 3)
        passed = passing_runs >= required_passing_runs
        result.append({
            "target_rps": target,
            "runs": len(runs),
            "passing_runs": passing_runs,
            "median_actual_qps": round(qps, 3),
            "attainment": round(attainment, 4),
            "median_dropped_iterations": round(statistics.median(number(r, "dropped_iterations") for r in runs), 3),
            "median_p99_ms": round(p99, 3),
            "error_rate": round(error_rate, 6),
            "median_db_load": round(statistics.median(number(r, "db_load") for r in runs), 3),
            "median_redis_query": round(statistics.median(number(r, "redis_query") for r in runs), 3),
            "median_rate_rejected": round(statistics.median(number(r, "rate_rejected") for r in runs), 3),
            "slo_pass": passed,
        })

    output = Path(args.output) if args.output else Path(args.input).with_name("capacity-summary.csv")
    with output.open("w", newline="", encoding="utf-8-sig") as stream:
        writer = csv.DictWriter(stream, fieldnames=result[0].keys() if result else ["target_rps"])
        writer.writeheader()
        writer.writerows(result)

    last_contiguous_pass = None
    first_failure = None
    passed_after_failure = False
    for row in result:
        if row["slo_pass"] and first_failure is None:
            last_contiguous_pass = row["target_rps"]
        elif row["slo_pass"]:
            passed_after_failure = True
        elif not row["slo_pass"] and first_failure is None:
            first_failure = row["target_rps"]

    print(f"summary={output}")
    print(f"curve_monotonic={not passed_after_failure}")
    if passed_after_failure:
        print("max_contiguous_slo_target_rps=None")
        print("first_failed_target_rps=None")
        print(f"non_monotonic_failure_target_rps={first_failure}")
        print("knee_interval=invalid_non_monotonic_curve")
    else:
        print(f"max_contiguous_slo_target_rps={last_contiguous_pass}")
        print(f"first_failed_target_rps={first_failure}")
    if not passed_after_failure and last_contiguous_pass and first_failure:
        print(f"knee_interval=[{last_contiguous_pass}, {first_failure}]")


if __name__ == "__main__":
    main()
