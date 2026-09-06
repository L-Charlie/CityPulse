#!/usr/bin/env python3
"""把 k6 handleSummary JSON 和 /stats/snapshot 合并为现有容量 CSV。"""

import argparse
import csv
import json
import re
from datetime import datetime, timezone
from pathlib import Path

from parse_benchmark_result import FIELDS, load_snapshot


def metric(data, name, key, default=0):
    return data.get("metrics", {}).get(name, {}).get("values", {}).get(key, default)


def duration_seconds(value):
    """Parse the simple k6 duration forms used by this project (for example 60s or 2m)."""
    match = re.fullmatch(r"\s*(\d+(?:\.\d+)?)\s*(ms|s|m|h)\s*", value)
    if not match:
        raise argparse.ArgumentTypeError(f"unsupported duration: {value}")
    amount = float(match.group(1))
    return amount * {"ms": 0.001, "s": 1, "m": 60, "h": 3600}[match.group(2)]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--summary", required=True)
    parser.add_argument("--snapshot", required=True)
    parser.add_argument("--output", required=True)
    parser.add_argument("--label", required=True)
    parser.add_argument("--script", required=True)
    parser.add_argument("--target-rps", required=True, type=int)
    parser.add_argument("--repeat", required=True, type=int)
    parser.add_argument("--duration", required=True, type=duration_seconds)
    args = parser.parse_args()

    data = json.loads(Path(args.summary).read_text(encoding="utf-8"))
    snapshot = load_snapshot(args.snapshot)
    cache = snapshot.get("cache", {})
    rate = snapshot.get("rateLimit", {})
    rate_config = snapshot.get("rateLimitConfig", {})
    layer_config = snapshot.get("cacheLayerConfig", {})
    elapsed_ms = int(snapshot.get("elapsed_ms", 0) or 0)
    allowed = int(rate.get("allowed", 0) or 0)
    rejected = int(rate.get("rejected", 0) or 0)
    steady_requests = metric(data, "steady_http_reqs", "count", None)
    steady_window = steady_requests is not None
    requests = int(steady_requests if steady_window else metric(data, "http_reqs", "count", 0))
    non_2xx = int(metric(
        data,
        "steady_non_2xx_3xx" if steady_window else "non_2xx_3xx",
        "count",
        0,
    ))
    latency_metric = "steady_http_req_duration" if steady_window else "http_req_duration"
    # k6's metric `rate` uses the entire process/scenario wall-clock span. VU
    # initialization and graceful teardown make that span vary between runs,
    # so it is not the throughput of the configured constant-arrival window.
    # Divide completed requests by that fixed window; dropped_iterations still
    # exposes arrivals that k6 could not start.
    window_qps = requests / args.duration if args.duration > 0 else 0
    if steady_window:
        expected_requests = round(args.target_rps * args.duration)
        dropped_iterations = max(0, expected_requests - requests)
    else:
        dropped_iterations = int(metric(data, "dropped_iterations", "count", 0))

    row = {field: 0 for field in FIELDS}
    row.update({
        "timestamp": datetime.now(timezone.utc).isoformat(),
        "label": args.label,
        "script": args.script,
        "target_rps": args.target_rps,
        "concurrency": int(metric(data, "vus_max", "max", 0)),
        "repeat": args.repeat,
        "actual_qps": window_qps,
        "requests": requests,
        "dropped_iterations": dropped_iterations,
        "p50_ms": metric(data, latency_metric, "p(50)", metric(data, latency_metric, "med", "")),
        "p90_ms": metric(data, latency_metric, "p(90)", ""),
        "p99_ms": metric(data, latency_metric, "p(99)", ""),
        "p999_ms": metric(data, latency_metric, "p(99.9)", ""),
        "non_2xx_3xx": non_2xx,
        "elapsed_ms": elapsed_ms,
        "bloom_reject": cache.get("bloomReject", 0),
        "caffeine_hit": cache.get("caffeineHit", 0),
        "caffeine_miss": cache.get("caffeineMiss", 0),
        "redis_query": cache.get("redisQuery", 0),
        "cache_miss": cache.get("cacheMiss", 0),
        "logical_expired": cache.get("logicalExpired", 0),
        "async_refresh": cache.get("asyncRefresh", 0),
        "async_refresh_submit_failed": cache.get("asyncRefreshSubmitFailed", 0),
        "lock_retry": cache.get("lockRetry", 0),
        "lock_exhausted": cache.get("lockExhausted", 0),
        "db_load": cache.get("dbLoad", 0),
        "rate_allowed": allowed,
        "rate_rejected": rejected,
        "accept_rate": rate.get("acceptRate", "1.0000"),
        "accepted_qps": round(allowed / args.duration, 3) if allowed + rejected else window_qps,
        "rejected_qps": round(rejected / args.duration, 3) if rejected else 0,
        "limiter_enabled": rate_config.get("enabled", False),
        "limiter_rate": rate_config.get("permitsPerSecond", ""),
        "bloom_enabled": layer_config.get("bloom", ""),
        "caffeine_enabled": layer_config.get("caffeine", ""),
        "redis_enabled": layer_config.get("redis", ""),
    })

    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    write_header = not output.exists() or output.stat().st_size == 0
    with output.open("a", newline="", encoding="utf-8-sig") as stream:
        writer = csv.DictWriter(stream, fieldnames=FIELDS)
        if write_header:
            writer.writeheader()
        writer.writerow(row)


if __name__ == "__main__":
    main()
