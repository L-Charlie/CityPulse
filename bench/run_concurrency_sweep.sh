#!/usr/bin/env bash
set -euo pipefail

# 闭环并发扫描只用于解释连接池/排队拐点；主容量结论应使用 run_capacity_matrix.sh。
WRK_BIN="${WRK_BIN:-wrk}"
BASE_URL="${BASE_URL:-http://localhost:8081}"
SCRIPT="${SCRIPT:-bench/shop_hotset.lua}"
LABEL="${LABEL:-full-cache-concurrency}"
CONCURRENCIES="${CONCURRENCIES:-1,4,8,12,16,20,24,32,40,64,96,128}"
REPEATS="${REPEATS:-3}"
THREADS="${THREADS:-4}"
DURATION="${DURATION:-60s}"
WARMUP_DURATION="${WARMUP_DURATION:-15s}"
RUN_ID="${RUN_ID:-$(date +%Y%m%d-%H%M%S)}"
OUTPUT_DIR="${OUTPUT_DIR:-docs/benchmark-results/${RUN_ID}-${LABEL}}"

command -v "$WRK_BIN" >/dev/null 2>&1 || { echo "找不到 $WRK_BIN" >&2; exit 2; }
[[ -f "$SCRIPT" ]] || { echo "找不到 $SCRIPT" >&2; exit 2; }
mkdir -p "$OUTPUT_DIR"
SUMMARY="$OUTPUT_DIR/summary.csv"

IFS=',' read -r -a C_LIST <<< "$CONCURRENCIES"
for concurrency in "${C_LIST[@]}"; do
  run_threads="$THREADS"
  if (( concurrency < run_threads )); then
    run_threads="$concurrency"
  fi
  for repeat in $(seq 1 "$REPEATS"); do
    prefix="$OUTPUT_DIR/c-${concurrency}-run-${repeat}"
    echo "[$LABEL] concurrency=${concurrency} run=${repeat}/${REPEATS}"
    "$WRK_BIN" -t"$run_threads" -c"$concurrency" -d"$WARMUP_DURATION" \
      -s "$SCRIPT" "$BASE_URL" > "${prefix}-warmup.txt"
    curl -fsS -X POST "$BASE_URL/stats/reset" > "${prefix}-reset.json"
    "$WRK_BIN" -t"$run_threads" -c"$concurrency" -d"$DURATION" --latency \
      -s "$SCRIPT" "$BASE_URL" | tee "${prefix}-wrk.txt"
    curl -fsS "$BASE_URL/stats/snapshot" > "${prefix}-snapshot.json"
    python3 bench/parse_benchmark_result.py \
      --raw "${prefix}-wrk.txt" \
      --snapshot "${prefix}-snapshot.json" \
      --output "$SUMMARY" \
      --label "$LABEL" \
      --script "$SCRIPT" \
      --target-rps 0 \
      --concurrency "$concurrency" \
      --repeat "$repeat"
  done
done

echo "完成。原始证据与汇总表：$OUTPUT_DIR"
