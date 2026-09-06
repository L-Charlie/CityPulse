#!/usr/bin/env python3
"""把一次 wrk/wrk2 原始输出和 /stats/snapshot 合并为一行可审计 CSV。"""

import argparse
import csv
import json
import re
from datetime import datetime, timezone
from pathlib import Path


FIELDS = [
    "timestamp", "label", "script", "target_rps", "concurrency", "repeat", "actual_qps",
    "requests", "dropped_iterations", "p50_ms", "p90_ms", "p99_ms", "p999_ms",
    "socket_connect_errors", "socket_read_errors", "socket_write_errors",
    "socket_timeouts", "non_2xx_3xx", "elapsed_ms", "bloom_reject",
    "caffeine_hit", "caffeine_miss", "redis_query", "cache_miss",
    "logical_expired", "async_refresh", "async_refresh_submit_failed",
    "lock_retry", "lock_exhausted", "db_load", "rate_allowed",
    "rate_rejected", "accept_rate", "accepted_qps", "rejected_qps",
    "limiter_enabled", "limiter_rate", "bloom_enabled", "caffeine_enabled", "redis_enabled"
]


def duration_ms(value):
    match = re.fullmatch(r"([0-9.]+)(us|ms|s)", value.strip())
    if not match:
        return ""
    number = float(match.group(1))
    return number / 1000 if match.group(2) == "us" else number * 1000 if match.group(2) == "s" else number


def regex_value(pattern, text, default=""):
    match = re.search(pattern, text, re.MULTILINE)
    return match.group(1) if match else default


def load_snapshot(path):
    with Path(path).open(encoding="utf-8") as stream:
        payload = json.load(stream)
    return payload.get("data", payload)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--raw", required=True)
    parser.add_argument("--snapshot", required=True)
    parser.add_argument("--output", required=True)
    parser.add_argument("--label", required=True)
    parser.add_argument("--script", required=True)
    parser.add_argument("--target-rps", required=True, type=int)
    parser.add_argument("--concurrency", required=True, type=int)
    parser.add_argument("--repeat", required=True, type=int)
    args = parser.parse_args()

    raw = Path(args.raw).read_text(encoding="utf-8", errors="replace")
    snapshot = load_snapshot(args.snapshot)
    cache = snapshot.get("cache", {})
    rate = snapshot.get("rateLimit", {})
    rate_config = snapshot.get("rateLimitConfig", {})
    layer_config = snapshot.get("cacheLayerConfig", {})
    elapsed_ms = int(snapshot.get("elapsed_ms", 0) or 0)
    elapsed_seconds = elapsed_ms / 1000 if elapsed_ms > 0 else 0
    allowed = int(rate.get("allowed", 0) or 0)
    rejected = int(rate.get("rejected", 0) or 0)

    socket = re.search(
        r"Socket errors: connect (\d+), read (\d+), write (\d+), timeout (\d+)", raw)
    socket_values = socket.groups() if socket else (0, 0, 0, 0)

    row = {
        "timestamp": datetime.now(timezone.utc).isoformat(),
        "label": args.label,
        "script": args.script,
        "target_rps": args.target_rps,
        "concurrency": args.concurrency,
        "repeat": args.repeat,
        "actual_qps": regex_value(r"Requests/sec:\s+([0-9.]+)", raw),
        "requests": regex_value(r"\s(\d+) requests in", raw),
        "p50_ms": duration_ms(regex_value(r"^\s*50(?:\.0+)?%\s+([0-9.]+(?:us|ms|s))", raw)),
        "p90_ms": duration_ms(regex_value(r"^\s*90(?:\.0+)?%\s+([0-9.]+(?:us|ms|s))", raw)),
        "p99_ms": duration_ms(regex_value(r"^\s*99(?:\.0+)?%\s+([0-9.]+(?:us|ms|s))", raw)),
        "p999_ms": duration_ms(regex_value(r"^\s*99\.9(?:0+)?%\s+([0-9.]+(?:us|ms|s))", raw)),
        "socket_connect_errors": socket_values[0],
        "socket_read_errors": socket_values[1],
        "socket_write_errors": socket_values[2],
        "socket_timeouts": socket_values[3],
        "non_2xx_3xx": regex_value(r"Non-2xx or 3xx responses:\s+(\d+)", raw, 0),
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
        "accepted_qps": round(allowed / elapsed_seconds, 3) if elapsed_seconds and allowed + rejected else regex_value(r"Requests/sec:\s+([0-9.]+)", raw),
        "rejected_qps": round(rejected / elapsed_seconds, 3) if elapsed_seconds else 0,
        "limiter_enabled": rate_config.get("enabled", False),
        "limiter_rate": rate_config.get("permitsPerSecond", ""),
        "bloom_enabled": layer_config.get("bloom", ""),
        "caffeine_enabled": layer_config.get("caffeine", ""),
        "redis_enabled": layer_config.get("redis", ""),
    }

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
