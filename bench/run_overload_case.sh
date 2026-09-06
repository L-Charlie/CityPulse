#!/usr/bin/env bash
set -euo pipefail

K6_BIN="${K6_BIN:-tools/k6/k6}"
BASE_URL="${BASE_URL:-http://localhost:18081}"
BASELINE_CAPACITY="${BASELINE_CAPACITY:?BASELINE_CAPACITY is required}"
LABEL="${LABEL:?LABEL is required}"
OUTPUT_DIR="${OUTPUT_DIR:?OUTPUT_DIR is required}"
STAGE_SECONDS="${STAGE_SECONDS:-30}"
HIGH_OVERLOAD_FACTOR="${HIGH_OVERLOAD_FACTOR:-8.0}"

mkdir -p "$OUTPUT_DIR"
curl -fsS -X POST "$BASE_URL/stats/clear-caffeine" > "$OUTPUT_DIR/prepare.json"
BASE_URL="$BASE_URL" TARGET_RPS=1000 DURATION=30s WORKLOAD=hotset \
  SUMMARY_JSON="$OUTPUT_DIR/warmup-summary.json" \
  "$K6_BIN" run bench/k6_shop_capacity.js > "$OUTPUT_DIR/warmup.txt"
curl -fsS -X POST "$BASE_URL/stats/reset" > "$OUTPUT_DIR/reset.json"
set +e
"$K6_BIN" run -e "BASE_URL=$BASE_URL" -e "BASELINE_CAPACITY=$BASELINE_CAPACITY" \
  -e "STAGE_SECONDS=$STAGE_SECONDS" -e "RAMP_SECONDS=20" -e "TRANSITION_SECONDS=10" \
  -e "HIGH_OVERLOAD_FACTOR=$HIGH_OVERLOAD_FACTOR" \
  -e "SUMMARY_JSON=$OUTPUT_DIR/k6-summary.json" \
  bench/k6_shop_overload.js | tee "$OUTPUT_DIR/k6.txt"
k6_status="${PIPESTATUS[0]}"
set -e
if [[ "$k6_status" -ne 0 && "$k6_status" -ne 99 ]]; then
  echo "k6 overload run failed with unexpected exit status: $k6_status" >&2
  exit "$k6_status"
fi
curl -fsS "$BASE_URL/stats/snapshot" > "$OUTPUT_DIR/snapshot.json"
printf '%s\n' "label=$LABEL" "baseline_capacity=$BASELINE_CAPACITY" \
  "stage_seconds=$STAGE_SECONDS" "ramp_seconds=20" "transition_seconds=10" "k6_exit_status=$k6_status" \
  "high_overload_factor=$HIGH_OVERLOAD_FACTOR" \
  > "$OUTPUT_DIR/metadata.txt"
