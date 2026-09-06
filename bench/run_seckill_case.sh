#!/usr/bin/env bash
set -euo pipefail

K6_BIN="${K6_BIN:-tools/k6/k6}"
BASE_URL="${BASE_URL:-http://localhost:18081}"
MODE="${MODE:-capacity}"
TARGET_RPS="${TARGET_RPS:-100}"
DURATION_SECONDS="${DURATION_SECONDS:-10}"
ITERATIONS="${ITERATIONS:-1000}"
VUS="${VUS:-100}"
PRE_ALLOCATED_VUS="${PRE_ALLOCATED_VUS:-200}"
MAX_VUS="${MAX_VUS:-3000}"
USER_POOL_SIZE="${USER_POOL_SIZE:-0}"
FINITE_MAX_DURATION_SECONDS="${FINITE_MAX_DURATION_SECONDS:-300}"
STOCK="${STOCK:-2000}"
TOKEN_FILE="${TOKEN_FILE:-tokens.txt}"
RUN_ID="${RUN_ID:-seckill-$(date +%Y%m%d-%H%M%S)}"
OUTPUT_DIR="${OUTPUT_DIR:-docs/benchmark-results/${RUN_ID}}"
DRAIN_TIMEOUT_SECONDS="${DRAIN_TIMEOUT_SECONDS:-120}"

[[ "$MODE" == "capacity" || "$MODE" == "finite" ]] || { echo "MODE must be capacity or finite" >&2; exit 2; }
[[ -x "$K6_BIN" ]] || { echo "k6 not found: $K6_BIN" >&2; exit 2; }
[[ -f "$TOKEN_FILE" ]] || { echo "token file not found: $TOKEN_FILE" >&2; exit 2; }
if (( USER_POOL_SIZE > 0 && STOCK < USER_POOL_SIZE )); then
  echo "duplicate-user mode requires STOCK >= USER_POOL_SIZE for deterministic classification" >&2
  exit 3
fi

if (( USER_POOL_SIZE > 0 )); then
  required_tokens="$USER_POOL_SIZE"
elif [[ "$MODE" == "capacity" ]]; then
  required_tokens=$((TARGET_RPS * DURATION_SECONDS))
else
  required_tokens="$ITERATIONS"
fi
available_tokens="$(awk 'NF { count++ } END { print count+0 }' "$TOKEN_FILE")"
(( available_tokens >= required_tokens )) || {
  echo "insufficient tokens: required=$required_tokens available=$available_tokens" >&2
  exit 3
}
if [[ "$MODE" == "capacity" ]] && (( STOCK < required_tokens )); then
  echo "capacity mode requires STOCK >= target arrivals ($required_tokens)" >&2
  exit 3
fi
token_file_absolute="$(realpath "$TOKEN_FILE")"

mkdir -p "$OUTPUT_DIR"
prepare_json="$OUTPUT_DIR/prepare.json"
summary_json="$OUTPUT_DIR/k6-summary.json"
raw_output="$OUTPUT_DIR/k6.txt"
status_json="$OUTPUT_DIR/final-status.json"
result_json="$OUTPUT_DIR/result.json"

curl -fsS -X POST --get \
  --data-urlencode "runId=$RUN_ID" \
  --data-urlencode "stock=$STOCK" \
  "$BASE_URL/stats/seckill-runs" > "$prepare_json"

voucher_id="$(python3 - "$prepare_json" <<'PY'
import json, sys
payload = json.load(open(sys.argv[1], encoding="utf-8-sig"))
if not payload.get("success"):
    raise SystemExit(payload.get("errorMsg", "prepare failed"))
print(payload["data"]["voucherId"])
PY
)"

curl -fsS -X POST "$BASE_URL/stats/reset" > "$OUTPUT_DIR/reset.json"

"$K6_BIN" run \
  -e "BASE_URL=$BASE_URL" -e "VOUCHER_ID=$voucher_id" -e "MODE=$MODE" \
  -e "TARGET_RPS=$TARGET_RPS" -e "DURATION_SECONDS=$DURATION_SECONDS" \
  -e "ITERATIONS=$ITERATIONS" -e "VUS=$VUS" \
  -e "PRE_ALLOCATED_VUS=$PRE_ALLOCATED_VUS" -e "MAX_VUS=$MAX_VUS" \
  -e "USER_POOL_SIZE=$USER_POOL_SIZE" \
  -e "FINITE_MAX_DURATION_SECONDS=$FINITE_MAX_DURATION_SECONDS" \
  -e "TOKEN_FILE=$token_file_absolute" -e "SUMMARY_JSON=$summary_json" \
  bench/k6_seckill.js | tee "$raw_output"

drain_start="$(date +%s)"
stable_polls=0
while true; do
  curl -fsS "$BASE_URL/stats/seckill-runs/$voucher_id" > "$status_json"
  read -r expected persisted failed <<< "$(python3 - "$status_json" <<'PY'
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8-sig"))["data"]
expected = int(d.get("orderedSetSize") or 0)
persisted = int(d.get("databaseOrders") or 0)
failed = int(d.get("orderPersistFailed") or 0)
print(expected, persisted, failed)
PY
)"
  if (( persisted == expected && failed == 0 )); then
    stable_polls=$((stable_polls + 1))
  else
    stable_polls=0
  fi
  now="$(date +%s)"
  elapsed=$((now - drain_start))
  (( stable_polls >= 3 )) && break
  (( elapsed < DRAIN_TIMEOUT_SECONDS )) || break
  sleep 1
done

drain_seconds=$(( $(date +%s) - drain_start ))
python3 bench/parse_seckill_result.py \
  --summary "$summary_json" --status "$status_json" --output "$result_json" \
  --mode "$MODE" --stock "$STOCK" --target-rps "$TARGET_RPS" \
  --duration-seconds "$DURATION_SECONDS" --iterations "$ITERATIONS" \
  --user-pool-size "$USER_POOL_SIZE" \
  --drain-seconds "$drain_seconds"

echo "completed: $OUTPUT_DIR"
