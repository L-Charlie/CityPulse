#!/usr/bin/env bash
set -euo pipefail

# 开放模型固定到达率容量扫描。标准 wrk 不支持该模型，因此主容量结论使用 k6。
K6_BIN="${K6_BIN:-tools/k6/k6}"
BASE_URL="${BASE_URL:-http://localhost:8081}"
SCRIPT="${SCRIPT:-bench/k6_shop_capacity.js}"
WORKLOAD="${WORKLOAD:-hotset}"
LABEL="${LABEL:-full-cache-hotset}"
RATES="${RATES:-500,1000,2000,4000,8000,16000}"
REPEATS="${REPEATS:-3}"
# 可显式指定 rate:repeat 序列，便于采用交错/随机化分块，降低时间漂移对单一档位的污染。
RUN_SEQUENCE="${RUN_SEQUENCE:-}"
DURATION="${DURATION:-60s}"
WARMUP_DURATION="${WARMUP_DURATION:-15s}"
# 可设为 target，让每个档位先按自身目标速率预热，避免从低速瞬间阶跃造成冷态抖动。
WARMUP_RATE="${WARMUP_RATE:-500}"
PRE_ALLOCATED_VUS="${PRE_ALLOCATED_VUS:-200}"
MAX_VUS="${MAX_VUS:-2000}"
COOLDOWN_DURATION="${COOLDOWN_DURATION:-0}"
CACHE_PREP="${CACHE_PREP:-hot}"
ALLOW_UNOPTIMIZED_JVM="${ALLOW_UNOPTIMIZED_JVM:-false}"
RUN_ID="${RUN_ID:-$(date +%Y%m%d-%H%M%S)}"
OUTPUT_DIR="${OUTPUT_DIR:-docs/benchmark-results/${RUN_ID}-${LABEL}}"

[[ -x "$K6_BIN" ]] || { echo "找不到可执行 k6: $K6_BIN；先运行 bash bench/install_k6.sh" >&2; exit 2; }
[[ -f "$SCRIPT" ]] || { echo "找不到 k6 脚本: $SCRIPT" >&2; exit 2; }
case "$WORKLOAD" in hotset|mixed|random|hotspot|nonexist50) ;; *) echo "WORKLOAD 只能是 hotset、mixed、random、hotspot 或 nonexist50" >&2; exit 2 ;; esac

mkdir -p "$OUTPUT_DIR"
SUMMARY="$OUTPUT_DIR/summary.csv"
META="$OUTPUT_DIR/metadata.txt"
PREFLIGHT="$OUTPUT_DIR/preflight-snapshot.json"

curl -fsS "$BASE_URL/stats/snapshot" > "$PREFLIGHT"
python3 - "$PREFLIGHT" "$ALLOW_UNOPTIMIZED_JVM" <<'PY'
import json
import sys

snapshot_path, allow_unoptimized = sys.argv[1], sys.argv[2].lower() == "true"
with open(snapshot_path, encoding="utf-8-sig") as f:
    payload = json.load(f)
jvm = payload.get("data", {}).get("benchmarkJvm", {})
if jvm.get("intellijLaunchOptimizationDetected") and not allow_unoptimized:
    print(
        "拒绝压测：Java 进程带有 -XX:TieredStopAtLevel=1。"
        "请在 IntelliJ Run Configuration 中关闭 launch optimization 后重启。",
        file=sys.stderr,
    )
    raise SystemExit(3)
PY

{
  echo "run_id=$RUN_ID"
  echo "label=$LABEL"
  echo "base_url=$BASE_URL"
  echo "script=$SCRIPT"
  echo "workload=$WORKLOAD"
  echo "rates=$RATES"
  echo "repeats=$REPEATS"
  echo "run_sequence=${RUN_SEQUENCE:-default_grouped_by_rate}"
  echo "duration=$DURATION"
  echo "pre_allocated_vus=$PRE_ALLOCATED_VUS"
  echo "max_vus=$MAX_VUS"
  echo "cooldown_duration=$COOLDOWN_DURATION"
  echo "cache_prep=$CACHE_PREP"
  echo "allow_unoptimized_jvm=$ALLOW_UNOPTIMIZED_JVM"
  date --iso-8601=seconds
  "$K6_BIN" version
} > "$META"

run_k6() {
  local rate="$1" duration="$2" summary_json="$3" raw_output="$4"
  BASE_URL="$BASE_URL" TARGET_RPS="$rate" DURATION="$duration" WORKLOAD="$WORKLOAD" \
    PRE_ALLOCATED_VUS="$PRE_ALLOCATED_VUS" MAX_VUS="$MAX_VUS" SUMMARY_JSON="$summary_json" \
    "$K6_BIN" run "$SCRIPT" | tee "$raw_output"
}

RUN_ITEMS=()
if [[ -n "$RUN_SEQUENCE" ]]; then
  IFS=',' read -r -a RUN_ITEMS <<< "$RUN_SEQUENCE"
else
  IFS=',' read -r -a RATE_LIST <<< "$RATES"
  for rate in "${RATE_LIST[@]}"; do
    for repeat in $(seq 1 "$REPEATS"); do
      RUN_ITEMS+=("${rate}:${repeat}")
    done
  done
fi

for item in "${RUN_ITEMS[@]}"; do
    rate="${item%%:*}"
    repeat="${item##*:}"
    [[ "$rate" =~ ^[0-9]+$ && "$repeat" =~ ^[0-9]+$ ]] || {
      echo "RUN_SEQUENCE 项必须是 rate:repeat，当前为: $item" >&2
      exit 2
    }
    prefix="$OUTPUT_DIR/rps-${rate}-run-${repeat}"
    current_warmup_rate="$WARMUP_RATE"
    if [[ "$WARMUP_RATE" == "target" ]]; then
      current_warmup_rate="$rate"
    fi
    echo "[$LABEL] target=${rate}RPS run=${repeat}/${REPEATS}"

    case "$CACHE_PREP" in
      hot)
        # expireAfterWrite caches are not refreshed by reads. Without a fresh
        # write here, entries created in an earlier matrix block can expire in
        # the middle of a formal run and silently turn a hot-cache capacity
        # test into a Redis fallback/expiry test.
        curl -fsS -X POST "$BASE_URL/stats/clear-caffeine" > "${prefix}-prepare.json"
        run_k6 "$current_warmup_rate" "$WARMUP_DURATION" "${prefix}-warmup-summary.json" "${prefix}-warmup.txt"
        ;;
      cold) curl -fsS -X POST "$BASE_URL/stats/clear-cache" > "${prefix}-prepare.json" ;;
      logical-expired)
        curl -fsS "$BASE_URL/shop/1" > "${prefix}-seed-shop.json"
        curl -fsS -X POST "$BASE_URL/stats/cache-runs/expire-shop/1" > "${prefix}-expire.json"
        curl -fsS -X POST "$BASE_URL/stats/clear-caffeine" > "${prefix}-prepare.json"
        ;;
      none) ;;
      *) echo "CACHE_PREP 只能是 hot、cold、logical-expired 或 none" >&2; exit 2 ;;
    esac

    curl -fsS -X POST "$BASE_URL/stats/reset" > "${prefix}-reset.json"
    run_k6 "$rate" "$DURATION" "${prefix}-k6-summary.json" "${prefix}-k6.txt"
    curl -fsS "$BASE_URL/stats/snapshot" > "${prefix}-snapshot.json"

    python3 bench/parse_k6_result.py \
      --summary "${prefix}-k6-summary.json" \
      --snapshot "${prefix}-snapshot.json" \
      --output "$SUMMARY" \
      --label "$LABEL" \
      --script "$SCRIPT:$WORKLOAD" \
      --target-rps "$rate" \
      --repeat "$repeat" \
      --duration "$DURATION"

    if [[ "$COOLDOWN_DURATION" != "0" ]]; then
      echo "[$LABEL] cooldown=${COOLDOWN_DURATION}s"
      sleep "$COOLDOWN_DURATION"
    fi
done

python3 bench/summarize_capacity.py --input "$SUMMARY" --output "$OUTPUT_DIR/capacity-summary.csv"
echo "完成。原始证据与汇总表：$OUTPUT_DIR"
