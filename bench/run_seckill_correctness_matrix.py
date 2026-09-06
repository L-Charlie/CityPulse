#!/usr/bin/env python3
"""Run escalating seckill correctness cases with isolated vouchers."""

import argparse
import json
import os
import subprocess
import time
from pathlib import Path


CASES = (
    {"name": "exact-1k", "stock": 1_000, "iterations": 1_000, "vus": 200, "user_pool": 0},
    {"name": "oversub-5x", "stock": 1_000, "iterations": 5_000, "vus": 500, "user_pool": 0},
    {"name": "duplicate-1k-users", "stock": 20_000, "iterations": 20_000, "vus": 1_000, "user_pool": 1_000},
    {"name": "duplicate-100-users", "stock": 20_000, "iterations": 20_000, "vus": 1_000, "user_pool": 100},
    {"name": "oversub-20x", "stock": 1_000, "iterations": 20_000, "vus": 1_000, "user_pool": 0},
    {"name": "persist-10k", "stock": 10_000, "iterations": 20_000, "vus": 1_000, "user_pool": 0},
    {"name": "persist-20k", "stock": 20_000, "iterations": 50_000, "vus": 2_000, "user_pool": 0},
    {"name": "oversub-100x", "stock": 1_000, "iterations": 100_000, "vus": 2_000, "user_pool": 0},
    {"name": "persist-50k", "stock": 50_000, "iterations": 100_000, "vus": 2_000, "user_pool": 0},
    {"name": "duplicate-1-user-1m", "stock": 1_000_000, "iterations": 1_000_000,
     "vus": 500, "user_pool": 1, "max_duration_seconds": 900},
    {"name": "duplicate-1k-users-1m", "stock": 1_000_000, "iterations": 1_000_000,
     "vus": 500, "user_pool": 1_000, "max_duration_seconds": 900},
    {"name": "persist-100k", "stock": 100_000, "iterations": 100_000,
     "vus": 500, "user_pool": 0, "max_duration_seconds": 900},
)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--project-root", default=".")
    parser.add_argument("--base-url", default="http://localhost:18081")
    parser.add_argument("--token-file", default="tokens.txt")
    parser.add_argument("--output-dir", required=True)
    parser.add_argument("--run-prefix", required=True)
    parser.add_argument("--max-cases", type=int, default=len(CASES))
    parser.add_argument("--drain-timeout-seconds", type=int, default=600)
    args = parser.parse_args()

    root = Path(args.project_root).resolve()
    output = Path(args.output_dir)
    if not output.is_absolute():
        output = root / output
    output.mkdir(parents=True, exist_ok=True)
    results = []

    for case in CASES[:args.max_cases]:
        case_dir = output / case["name"]
        result_path = case_dir / "result.json"
        started = time.time()
        reused_existing = False
        if result_path.exists():
            existing_result = json.loads(result_path.read_text(encoding="utf-8"))
            reused_existing = bool(existing_result.get("passed"))
        if not reused_existing:
            env = os.environ.copy()
            env.update({
                "BASE_URL": args.base_url,
                "MODE": "finite",
                "STOCK": str(case["stock"]),
                "ITERATIONS": str(case["iterations"]),
                "VUS": str(case["vus"]),
                "USER_POOL_SIZE": str(case["user_pool"]),
                "FINITE_MAX_DURATION_SECONDS": str(case.get("max_duration_seconds", 300)),
                "DRAIN_TIMEOUT_SECONDS": str(args.drain_timeout_seconds),
                "TOKEN_FILE": args.token_file,
                "RUN_ID": f"{args.run_prefix}-{case['name']}",
                "OUTPUT_DIR": str(case_dir),
            })
            subprocess.run(
                ["bash", "bench/run_seckill_case.sh"],
                cwd=root,
                env=env,
                check=True,
            )
        result = json.loads(result_path.read_text(encoding="utf-8"))
        results.append({
            "case": case,
            "passed": bool(result.get("passed")),
            "elapsedSeconds": round(time.time() - started, 3),
            "reusedExistingResult": reused_existing,
            "result": result,
        })
        write_summary(output, results, completed=False)
        if not result.get("passed"):
            break

    write_summary(output, results, completed=True)
    if not all(item["passed"] for item in results):
        raise SystemExit("Correctness matrix stopped at the first failed case.")


def write_summary(output, results, completed):
    payload = {
        "completed": completed,
        "allPassed": bool(results) and all(item["passed"] for item in results),
        "executedCases": len(results),
        "plannedCases": len(CASES),
        "stoppedAt": next((item["case"]["name"] for item in results if not item["passed"]), None),
        "results": results,
    }
    (output / "matrix-summary.json").write_text(
        json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8"
    )


if __name__ == "__main__":
    main()
