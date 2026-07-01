#!/usr/bin/env bash
# Fail-closed coordinator preflight for CNT/DEX production evidence lanes.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

usage() {
  cat >&2 <<'EOF'
usage: scripts/cnt-dex-gate-preflight.sh [options]

Options:
  --out-dir=<dir>              Evidence directory (default: lode/reports/cnt-dex-ops-<run-id>)
  --run-id=<id>                Evidence run id (default: UTC timestamp)
  --bundle-dir=<dir>           Redacted operator bundle root (default: $CNT_DEX_OPERATOR_BUNDLE)
  --network=<net>              Network for evidence expectations (default: mainnet)
  --api-base=<url>             Public API base (default: $PUBLIC_API_BASE or bundle/global.properties)
  --require-lane=<lane>        Require only this lane; repeatable. Default requires all lanes.
                               Lanes: worker, wingriders, cip26, mempool, minswap-v2,
                               realtime, full-index, source-inference, taptools, final-landing, all.
                               source-authority is accepted as a backward-compatible alias.
  --report-only                Always exit 0 after writing the matrix
  --dry-run                    Print resolved paths/options and exit
  -h, --help                   Show this help

Environment or bundle inputs:
  CNT_DEX_OPERATOR_BUNDLE=<dir>              Redacted bundle root
  WORKER_VERSION=<version>                   Deployed Worker version
  CLICKHOUSE_HTTP_URL=<url>                  Operator-host ClickHouse HTTP endpoint
  CLICKHOUSE_ROW_COUNTS_FILE=<file>          TSV metric rows from ClickHouse
  SENTRY_COLLECTOR_R2_EVIDENCE=<dir>         Collector/R2/mempool evidence bundle
  MEMPOOL_FEED_MODE=sentry_collector_r2      Feed mode expected after P1 acceptance
  MINSWAP_V2_POOL_PAIRS_URL=<url>            Runtime pool-pairs source URL
  SPLASH_INFERRED_SOURCE_MANIFEST=<file>     Inferred Splash/Spectrum source/protocol manifest
  VYFINANCE_INFERRED_SOURCE_MANIFEST=<file>  Inferred VyFinance source/protocol manifest

Bundle layout is intentionally simple and redacted. The script accepts these common paths:
  global.properties
  clickhouse-row-counts.tsv or clickhouse/row-counts.tsv
  clickhouse-command-transcript.txt or clickhouse/command-transcript.txt
  index-proof.properties
  worker/deploy-evidence.txt, worker/observatory-screenshot.png
  collector-r2/{sentry-fleet-config.txt,collector-logs.txt,coordinator-r2-proof.txt,
                clickhouse-mempool-counts.tsv,public-mempool-evidence.json,
                tx-body-samples.tsv,feed-mode.properties}
  wingriders/{export-manifest.properties,public-route-evidence.txt}
  cip26/{registry-source.properties,public-evidence.txt,cnt-label-audit.json}
  minswap-v2/{pool-pairs-url.txt,runtime-evidence.txt}
  realtime/{stream-frames.txt,pending-order.json,filled-event.json,ui-evidence.html}
  full-index-audits/*.json
  source/{splash-inferred.properties,vyfinance-inferred.properties}

This command validates artifact shape only. It does not run production loads, fetch secrets, claim
public coverage, or treat bundle presence as proof that a lane is complete.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

ts_utc() {
  date -u +%Y%m%dT%H%M%SZ
}

RUN_ID="${RUN_ID:-$(ts_utc)}"
OUT_DIR="${OUT_DIR:-}"
BUNDLE_DIR="${CNT_DEX_OPERATOR_BUNDLE:-}"
NETWORK="${NETWORK:-mainnet}"
API_BASE="${PUBLIC_API_BASE:-}"
REPORT_ONLY=0
DRY_RUN=0
REQUIRE_ALL=1
REQUIRED_LANES=()

while [ "$#" -gt 0 ]; do
  case "$1" in
    --out-dir=*) OUT_DIR="${1#--out-dir=}" ;;
    --run-id=*) RUN_ID="${1#--run-id=}" ;;
    --bundle-dir=*) BUNDLE_DIR="${1#--bundle-dir=}" ;;
    --network=*) NETWORK="${1#--network=}" ;;
    --api-base=*) API_BASE="${1#--api-base=}" ;;
    --require-lane=all)
      REQUIRE_ALL=1
      REQUIRED_LANES=()
      ;;
    --require-lane=*)
      REQUIRE_ALL=0
      REQUIRED_LANES+=("${1#--require-lane=}")
      ;;
    --report-only) REPORT_ONLY=1 ;;
    --dry-run) DRY_RUN=1 ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      usage
      fail "unknown argument: $1"
      ;;
  esac
  shift
done

case "$RUN_ID" in
  ""|*[!A-Za-z0-9_-]*) fail "run id must contain only letters, digits, underscores, or hyphens" ;;
esac
case "$NETWORK" in
  ""|*[!a-z0-9_-]*) fail "network must contain only lowercase letters, digits, underscores, or hyphens" ;;
esac
if [ -n "$BUNDLE_DIR" ] && [ ! -d "$BUNDLE_DIR" ]; then
  fail "operator bundle dir does not exist: $BUNDLE_DIR"
fi
if [ -z "$OUT_DIR" ]; then
  OUT_DIR="$ROOT/lode/reports/cnt-dex-ops-$RUN_ID"
fi

for i in "${!REQUIRED_LANES[@]}"; do
  if [ "${REQUIRED_LANES[$i]}" = "source-authority" ]; then
    REQUIRED_LANES[$i]="source-inference"
  fi
done
for lane in "${REQUIRED_LANES[@]}"; do
  case "$lane" in
    worker|wingriders|cip26|mempool|minswap-v2|realtime|full-index|source-inference|taptools|final-landing) ;;
    *) fail "unknown required lane: $lane" ;;
  esac
done

prop_get() {
  local file="$1"
  local key="$2"
  [ -f "$file" ] || return 1
  awk -F= -v key="$key" '$1 == key { print substr($0, index($0, "=") + 1) }' "$file" | tail -n 1
}

global_prop() {
  [ -n "$BUNDLE_DIR" ] || return 1
  prop_get "$BUNDLE_DIR/global.properties" "$1"
}

value_from_env_or_bundle() {
  local env_name="$1"
  local key="$2"
  local default="${3:-}"
  local value="${!env_name:-}"
  if [ -n "$value" ]; then
    printf '%s' "$value"
    return 0
  fi
  value="$(global_prop "$key" || true)"
  if [ -n "$value" ]; then
    printf '%s' "$value"
    return 0
  fi
  printf '%s' "$default"
}

first_existing_file() {
  local file
  for file in "$@"; do
    if [ -n "$file" ] && [ -s "$file" ]; then
      printf '%s' "$file"
      return 0
    fi
  done
  return 1
}

first_existing_dir() {
  local dir
  for dir in "$@"; do
    if [ -n "$dir" ] && [ -d "$dir" ]; then
      printf '%s' "$dir"
      return 0
    fi
  done
  return 1
}

bundle_file() {
  local rel="$1"
  [ -n "$BUNDLE_DIR" ] || return 1
  [ -s "$BUNDLE_DIR/$rel" ] || return 1
  printf '%s' "$BUNDLE_DIR/$rel"
}

bundle_dir() {
  local rel="$1"
  [ -n "$BUNDLE_DIR" ] || return 1
  [ -d "$BUNDLE_DIR/$rel" ] || return 1
  printf '%s' "$BUNDLE_DIR/$rel"
}

if [ -z "$API_BASE" ]; then
  API_BASE="$(value_from_env_or_bundle PUBLIC_API_BASE public_api_base https://sentry-api.kalxas.com)"
fi
API_BASE="${API_BASE%/}"
WORKER_VERSION="$(value_from_env_or_bundle WORKER_VERSION worker_version "")"
CLICKHOUSE_HTTP_URL="$(value_from_env_or_bundle CLICKHOUSE_HTTP_URL clickhouse_http_url "")"
MEMPOOL_FEED_MODE="$(value_from_env_or_bundle MEMPOOL_FEED_MODE mempool_feed_mode "")"
MINSWAP_V2_POOL_PAIRS_URL="$(value_from_env_or_bundle MINSWAP_V2_POOL_PAIRS_URL minswap_v2_pool_pairs_url "")"

if [ "$DRY_RUN" = "1" ]; then
  cat <<EOF
run_id=$RUN_ID
network=$NETWORK
out_dir=$OUT_DIR
bundle_dir=$BUNDLE_DIR
api_base=$API_BASE
require_all=$REQUIRE_ALL
required_lanes=${REQUIRED_LANES[*]:-}
worker_version=$WORKER_VERSION
clickhouse_http_url=$CLICKHOUSE_HTTP_URL
report_only=$REPORT_ONLY
EOF
  exit 0
fi

mkdir -p "$OUT_DIR/commands"
MATRIX="$OUT_DIR/missing-input-matrix.tsv"
SUMMARY="$OUT_DIR/preflight-summary.properties"
printf 'lane\trequirement\tstatus\tevidence\tnote\n' >"$MATRIX"

lane_is_required() {
  local lane="$1"
  local required
  if [ "$REQUIRE_ALL" = "1" ]; then
    return 0
  fi
  for required in "${REQUIRED_LANES[@]}"; do
    [ "$required" = "$lane" ] && return 0
  done
  return 1
}

REQUIRED_BLOCKERS=0
TOTAL_BLOCKERS=0
REQUIRED_WARNINGS=0
TOTAL_WARNINGS=0

matrix_row() {
  local lane="$1"
  local requirement="$2"
  local status="$3"
  local evidence="$4"
  local note="$5"
  printf '%s\t%s\t%s\t%s\t%s\n' "$lane" "$requirement" "$status" "$evidence" "$note" >>"$MATRIX"
  if [ "$status" = "BLOCKED" ]; then
    TOTAL_BLOCKERS=$((TOTAL_BLOCKERS + 1))
    if lane_is_required "$lane"; then
      REQUIRED_BLOCKERS=$((REQUIRED_BLOCKERS + 1))
    fi
  fi
  if [ "$status" = "WARN" ]; then
    TOTAL_WARNINGS=$((TOTAL_WARNINGS + 1))
    if lane_is_required "$lane"; then
      REQUIRED_WARNINGS=$((REQUIRED_WARNINGS + 1))
    fi
  fi
}

pass_req() {
  matrix_row "$1" "$2" PASS "$3" "$4"
}

block_req() {
  matrix_row "$1" "$2" BLOCKED "$3" "$4"
}

warn_req() {
  matrix_row "$1" "$2" WARN "$3" "$4"
}

require_value() {
  local lane="$1" requirement="$2" value="$3" evidence="$4" note="$5"
  if [ -n "$value" ]; then
    pass_req "$lane" "$requirement" "$evidence" "$note"
  else
    block_req "$lane" "$requirement" "$evidence" "missing"
  fi
}

require_file() {
  local lane="$1" requirement="$2" file="$3" note="$4"
  if [ -n "$file" ] && [ -s "$file" ]; then
    pass_req "$lane" "$requirement" "$file" "$note"
  else
    block_req "$lane" "$requirement" "${file:-<missing>}" "missing or empty"
  fi
}

require_dir() {
  local lane="$1" requirement="$2" dir="$3" note="$4"
  if [ -n "$dir" ] && [ -d "$dir" ]; then
    pass_req "$lane" "$requirement" "$dir" "$note"
  else
    block_req "$lane" "$requirement" "${dir:-<missing>}" "missing directory"
  fi
}

metric_value() {
  local file="$1"
  local metric="$2"
  [ -f "$file" ] || return 1
  awk -F '\t' -v metric="$metric" '$1 == metric { print $2 }' "$file" | tail -n 1
}

positive_metric() {
  local file="$1"
  local metric="$2"
  local value
  value="$(metric_value "$file" "$metric" || true)"
  [[ "$value" =~ ^[1-9][0-9]*$ ]]
}

require_positive_metric() {
  local lane="$1" requirement="$2" file="$3" metric="$4"
  if [ -n "$file" ] && positive_metric "$file" "$metric"; then
    pass_req "$lane" "$requirement" "$file" "$metric=$(metric_value "$file" "$metric")"
  else
    block_req "$lane" "$requirement" "${file:-<missing>}" "missing or zero metric: $metric"
  fi
}

require_positive_any_metric() {
  local lane="$1" requirement="$2" file="$3"
  shift 3
  local metric
  for metric in "$@"; do
    if [ -n "$file" ] && positive_metric "$file" "$metric"; then
      pass_req "$lane" "$requirement" "$file" "$metric=$(metric_value "$file" "$metric")"
      return
    fi
  done
  block_req "$lane" "$requirement" "${file:-<missing>}" \
    "missing or zero metric: $(printf '%s,' "$@" | sed 's/,$//')"
}

candidate_clickhouse_counts() {
  first_existing_file \
    "${CLICKHOUSE_ROW_COUNTS_FILE:-}" \
    "$(bundle_file clickhouse-row-counts.tsv || true)" \
    "$(bundle_file clickhouse/row-counts.tsv || true)"
}

candidate_clickhouse_transcript() {
  first_existing_file \
    "${CLICKHOUSE_COMMAND_TRANSCRIPT:-}" \
    "$(bundle_file clickhouse-command-transcript.txt || true)" \
    "$(bundle_file clickhouse/command-transcript.txt || true)"
}

candidate_index_proof() {
  first_existing_file \
    "${MAINNET_INDEX_PROOF:-}" \
    "$(bundle_file index-proof.properties || true)" \
    "$(bundle_file index/proof.properties || true)"
}

index_proof_ready() {
  local proof="$1"
  local lsm_dir="${MAINNET_LSM_INDEX:-/srv/bean-index/fg/mainnet-lsm-idx}"
  local immutabledb="${MAINNET_IMMUTABLEDB:-/srv/bean-index/fg/mainnet-fg.db}"
  if [ -d "$lsm_dir" ] && [ -d "$immutabledb" ]; then
    return 0
  fi
  if [ -n "$proof" ] && [ -s "$proof" ]; then
    local lsm_ok fg_ok
    lsm_ok="$(prop_get "$proof" mainnet_lsm_idx_exists || true)"
    fg_ok="$(prop_get "$proof" mainnet_fg_db_exists || true)"
    [ "$lsm_ok" = "true" ] && [ "$fg_ok" = "true" ] && return 0
  fi
  return 1
}

require_index_proof() {
  local lane="$1"
  local proof
  proof="$(candidate_index_proof || true)"
  if index_proof_ready "$proof"; then
    pass_req "$lane" "mainnet index proof" "${proof:-local:/srv/bean-index/fg}" "LSM index and ImmutableDB proof present"
  else
    block_req "$lane" "mainnet index proof" "${proof:-/srv/bean-index/fg/mainnet-lsm-idx + mainnet-fg.db}" \
      "need proof of /srv/bean-index/fg/mainnet-lsm-idx and /srv/bean-index/fg/mainnet-fg.db"
  fi
}

sample_body_count() {
  local samples="$1"
  [ -f "$samples" ] || {
    printf '0'
    return
  }
  awk -F '\t' '
    NR == 1 {
      for (i = 1; i <= NF; i++) {
        if ($i == "status") status_col = i
        if ($i == "body_bytes") bytes_col = i
        if ($i == "body_sha256") hash_col = i
        if ($i == "tx_id") tx_col = i
      }
      if (!status_col || !bytes_col || !hash_col || !tx_col) {
        bad_header = 1
      }
      next
    }
    !bad_header {
      if ($status_col == "200" && $bytes_col ~ /^[1-9][0-9]*$/ && $hash_col ~ /^[0-9a-f]{64}$/ && $tx_col ~ /^[0-9a-f]{64}$/) {
        count++
      }
    }
    END { print count + 0 }
  ' "$samples"
}

public_mempool_evidence_passes() {
  local file="$1"
  [ -n "$file" ] && [ -s "$file" ] || return 1

  local verdict body_backed_rows body_samples_ok
  verdict="$(prop_get "$file" verdict || true)"
  body_backed_rows="$(prop_get "$file" body_backed_rows || true)"
  body_samples_ok="$(prop_get "$file" body_samples_ok || true)"
  if [ "$verdict" = "pass" ] \
      && [[ "$body_backed_rows" =~ ^[1-9][0-9]*$ ]] \
      && [[ "$body_samples_ok" =~ ^[0-9]+$ ]] \
      && [ "$body_samples_ok" -ge 2 ]; then
    return 0
  fi

  command -v node >/dev/null 2>&1 || return 1
  node - "$file" <<'NODE'
const fs = require("node:fs");
const [file] = process.argv.slice(2);
let value;
try {
  value = JSON.parse(fs.readFileSync(file, "utf8"));
} catch {
  process.exit(1);
}
const rows = Array.isArray(value) ? value : Array.isArray(value?.rows) ? value.rows : [];
const ok = rows.some((row) => {
  const tx = String(row?.tx_id ?? "").toLowerCase();
  const haveBody = row?.have_body === true || row?.have_body === 1;
  return haveBody && /^[0-9a-f]{64}$/.test(tx);
});
process.exit(ok ? 0 : 1);
NODE
}

inferred_manifest_passes() {
  local file="$1"
  grep -Eiq '(^|")verdict("?)[[:space:]]*[:=][[:space:]]*"?inferred"?' "$file" \
    && grep -Eiq 'authority_kind|authorityKind' "$file" \
    && grep -Eiq 'source_url|source_urls|source_repository|sourceRepository|https?://' "$file" \
    && grep -Eiq 'deployed_.*hash|script_.*hash|validator_.*hash|hash_count|credential' "$file"
}

require_inferred_source_manifest() {
  local lane="$1"
  local protocol="$2"
  local file="$3"
  if [ -n "$file" ] && [ -s "$file" ] && inferred_manifest_passes "$file"; then
    pass_req "$lane" "$protocol inferred source manifest" "$file" "inferred source/protocol shape passes"
  else
    block_req "$lane" "$protocol inferred source manifest" "${file:-<missing>}" \
      "need verdict=inferred, authority_kind, source link, and inferred deployed script/hash evidence"
  fi
}

run_capture() {
  local label="$1"
  shift
  local out="$OUT_DIR/commands/$label.out"
  local err="$OUT_DIR/commands/$label.err"
  local status_file="$OUT_DIR/commands/$label.status"
  local rc
  set +e
  "$@" >"$out" 2>"$err"
  rc=$?
  set -e
  printf '%s\n' "$rc" >"$status_file"
  return 0
}

record_local_gates() {
  run_capture git-status-short git status --short
  run_capture git-left-right-count git rev-list --left-right --count master...HEAD
  run_capture git-merge-count git rev-list --count --merges master..HEAD
  run_capture git-diff-check git diff --check
}

check_worker_lane() {
  local lane="worker"
  local counts transcript deploy_evidence screenshot_artifact
  counts="$(candidate_clickhouse_counts || true)"
  transcript="$(candidate_clickhouse_transcript || true)"
  deploy_evidence="$(first_existing_file \
    "${WORKER_DEPLOY_EVIDENCE:-}" \
    "$(bundle_file worker/deploy-evidence.txt || true)" \
    "$(bundle_file worker/deploy-evidence.properties || true)" \
    "$(bundle_file worker-deploy-evidence.txt || true)" || true)"
  screenshot_artifact="$(first_existing_file \
    "${OBSERVATORY_SCREENSHOT_ARTIFACT:-}" \
    "$(bundle_file worker/observatory-screenshot.png || true)" \
    "$(bundle_file worker/observatory-index.html || true)" \
    "$(bundle_file observatory-screenshot.png || true)" || true)"

  require_value "$lane" "WORKER_VERSION" "$WORKER_VERSION" "WORKER_VERSION or global.properties:worker_version" \
    "deployed Worker version recorded"
  require_value "$lane" "public API base" "$API_BASE" "PUBLIC_API_BASE or global.properties:public_api_base" \
    "public route base recorded"
  require_value "$lane" "CLICKHOUSE_HTTP_URL" "$CLICKHOUSE_HTTP_URL" \
    "CLICKHOUSE_HTTP_URL or global.properties:clickhouse_http_url" "operator-host ClickHouse HTTP endpoint"
  require_file "$lane" "ClickHouse redacted command transcript" "$transcript" \
    "redacted command transcript for row-count/evidence queries"
  require_file "$lane" "Worker deploy evidence" "$deploy_evidence" "Cloudflare/static deploy timestamp and build metadata"
  require_positive_metric "$lane" "ClickHouse dex_pool_state rows" "$counts" dex_pool_state
  require_positive_metric "$lane" "ClickHouse dex_swap rows" "$counts" dex_swap
  require_positive_metric "$lane" "ClickHouse cnt_asset rows" "$counts" cnt_asset
  require_positive_metric "$lane" "ClickHouse cnt_cip26 rows" "$counts" cnt_cip26
  if [ -n "${OBSERVATORY_SCREENSHOT_CMD:-}" ] && command -v "$OBSERVATORY_SCREENSHOT_CMD" >/dev/null 2>&1; then
    pass_req "$lane" "observatory screenshot evidence" "$OBSERVATORY_SCREENSHOT_CMD" "screenshot command available"
  else
    require_file "$lane" "observatory screenshot evidence" "$screenshot_artifact" "screenshot or rendered HTML artifact"
  fi
}

check_wingriders_lane() {
  local lane="wingriders"
  local export_evidence public_evidence counts transcript
  counts="$(candidate_clickhouse_counts || true)"
  transcript="$(candidate_clickhouse_transcript || true)"
  export_evidence="$(first_existing_file \
    "${WINGRIDERS_EXPORT_EVIDENCE:-}" \
    "$(bundle_file wingriders/export-manifest.properties || true)" \
    "$(bundle_file wingriders/filtered/wingriders-v2-backfill.properties || true)" \
    "$(bundle_file wingriders-v2-backfill.properties || true)" || true)"
  public_evidence="$(first_existing_file \
    "${WINGRIDERS_PUBLIC_ROUTE_EVIDENCE:-}" \
    "$(bundle_file wingriders/public-route-evidence.txt || true)" \
    "$(bundle_file wingriders/cip26-public-evidence.txt || true)" || true)"

  require_value "$lane" "WORKER_VERSION dependency" "$WORKER_VERSION" "WORKER_VERSION or global.properties" \
    "P4 starts after deployed Worker version is known"
  require_value "$lane" "CLICKHOUSE_HTTP_URL" "$CLICKHOUSE_HTTP_URL" \
    "CLICKHOUSE_HTTP_URL or global.properties:clickhouse_http_url" "operator-host ClickHouse HTTP endpoint"
  require_file "$lane" "ClickHouse redacted command transcript" "$transcript" \
    "redacted WingRiders load/query transcript"
  require_index_proof "$lane"
  require_file "$lane" "WingRiders filtered/raw export evidence" "$export_evidence" \
    "immutable/raw export or filtered backfill properties"
  require_positive_any_metric "$lane" "ClickHouse WINGRIDERS_V2 pool rows" "$counts" \
    wingriders_v2_dex_pool_state WINGRIDERS_V2_dex_pool_state dex_pool_state_WINGRIDERS_V2 \
    dex_pool_state.WINGRIDERS_V2
  require_positive_any_metric "$lane" "ClickHouse WINGRIDERS_V2 swap rows" "$counts" \
    wingriders_v2_dex_swap WINGRIDERS_V2_dex_swap dex_swap_WINGRIDERS_V2 \
    dex_swap.WINGRIDERS_V2
  require_file "$lane" "WingRiders public route evidence" "$public_evidence" \
    "required before claiming public coverage"
}

check_cip26_lane() {
  local lane="cip26"
  local counts transcript registry_evidence public_evidence label_audit
  counts="$(candidate_clickhouse_counts || true)"
  transcript="$(candidate_clickhouse_transcript || true)"
  registry_evidence="$(first_existing_file \
    "${CIP26_REGISTRY_EVIDENCE:-}" \
    "$(bundle_file cip26/registry-source.properties || true)" \
    "$(bundle_file cip26/source.properties || true)" || true)"
  if [ -n "${REGISTRY_MIRROR:-}" ] && [ -d "$REGISTRY_MIRROR/mappings" ]; then
    registry_evidence="$REGISTRY_MIRROR/mappings"
  fi
  public_evidence="$(first_existing_file \
    "${CIP26_PUBLIC_EVIDENCE:-}" \
    "$(bundle_file cip26/public-evidence.txt || true)" \
    "$(bundle_file cip26/cip26-public-evidence.txt || true)" || true)"
  label_audit="$(first_existing_file \
    "${CNT_LABEL_AUDIT_EVIDENCE:-}" \
    "$(bundle_file cip26/cnt-label-audit.json || true)" \
    "$(bundle_file cnt-label-audit.json || true)" || true)"

  require_file "$lane" "CIP-26 registry mirror provenance" "$registry_evidence" \
    "registry source commit, mapping count, and mapping hash"
  require_value "$lane" "CLICKHOUSE_HTTP_URL" "$CLICKHOUSE_HTTP_URL" \
    "CLICKHOUSE_HTTP_URL or global.properties:clickhouse_http_url" "operator-host ClickHouse HTTP endpoint"
  require_file "$lane" "ClickHouse redacted command transcript" "$transcript" \
    "redacted CIP-26 reload/query transcript"
  require_index_proof "$lane"
  require_positive_metric "$lane" "ClickHouse cnt_cip26 rows" "$counts" cnt_cip26
  require_file "$lane" "CIP-26 public route evidence" "$public_evidence" \
    "public CNT evidence with cip26_rows > 0"
  require_file "$lane" "HOSKY/CNT label audit evidence" "$label_audit" \
    "label audit proving HOSKY and no raw-id regression"
}

collector_dir_candidate() {
  first_existing_dir \
    "${SENTRY_COLLECTOR_R2_EVIDENCE:-}" \
    "$(bundle_dir collector-r2 || true)" \
    "$(bundle_dir mempool || true)"
}

check_mempool_lane() {
  local lane="mempool"
  local collector_dir fleet logs r2_proof counts public_evidence samples feed_file feed_mode sample_count
  collector_dir="$(collector_dir_candidate || true)"
  fleet="$(first_existing_file "$collector_dir/sentry-fleet-config.txt" "$collector_dir/fleet-config.txt" || true)"
  logs="$(first_existing_file "$collector_dir/collector-logs.txt" "$collector_dir/collector.log" || true)"
  r2_proof="$(first_existing_file "$collector_dir/coordinator-r2-proof.txt" "$collector_dir/r2-proof.txt" || true)"
  counts="$(first_existing_file "$collector_dir/clickhouse-mempool-counts.tsv" "$collector_dir/mempool-row-counts.tsv" || true)"
  public_evidence="$(first_existing_file \
    "$collector_dir/public-mempool-evidence.json" \
    "$collector_dir/public-mempool-evidence.txt" \
    "$collector_dir/public-mempool/summary.properties" \
    "$collector_dir/summary.properties" || true)"
  samples="$(first_existing_file "$collector_dir/tx-body-samples.tsv" "$collector_dir/body-samples.tsv" || true)"
  feed_file="$(first_existing_file "$collector_dir/feed-mode.properties" "$(bundle_file feed-mode.properties || true)" || true)"
  if [ -z "$MEMPOOL_FEED_MODE" ] && [ -n "$feed_file" ]; then
    feed_mode="$(prop_get "$feed_file" mempool_feed_mode || true)"
  else
    feed_mode="$MEMPOOL_FEED_MODE"
  fi

  require_dir "$lane" "SENTRY_COLLECTOR_R2_EVIDENCE" "$collector_dir" \
    "redacted sentry/collector/R2 evidence bundle"
  require_file "$lane" "sentry fleet config evidence" "$fleet" "redacted sentry/fly fleet config"
  require_file "$lane" "collector log evidence" "$logs" "collector logs showing tx body capture/upload"
  require_file "$lane" "coordinator/R2 proof" "$r2_proof" "coordinator route or R2 object proof"
  require_positive_metric "$lane" "ClickHouse tx_id_seen rows" "$counts" tx_id_seen
  require_positive_metric "$lane" "ClickHouse tx_body_seen rows" "$counts" tx_body_seen
  if public_mempool_evidence_passes "$public_evidence"; then
    pass_req "$lane" "public mempool evidence" "$public_evidence" \
      "body-backed public /v1/mempool row or passing public recheck summary"
  else
    block_req "$lane" "public mempool evidence" "${public_evidence:-<missing>}" \
      "need at least one 64-hex tx_id with have_body true/1, or verdict=pass body_backed_rows>0 body_samples_ok>=2"
  fi
  sample_count="$(sample_body_count "$samples")"
  if [ "$sample_count" -ge 2 ]; then
    pass_req "$lane" "tx body sample fetches" "$samples" "valid_samples=$sample_count"
  else
    block_req "$lane" "tx body sample fetches" "${samples:-<missing>}" \
      "need at least two 200 body samples with positive bytes and sha256"
  fi
  if [ "$feed_mode" = "sentry_collector_r2" ]; then
    pass_req "$lane" "mempool feed mode" "${feed_file:-MEMPOOL_FEED_MODE}" "mempool_feed_mode=sentry_collector_r2"
  else
    block_req "$lane" "mempool feed mode" "${feed_file:-MEMPOOL_FEED_MODE}" \
      "expected mempool_feed_mode=sentry_collector_r2"
  fi
}

check_minswap_v2_lane() {
  local lane="minswap-v2"
  local url_file runtime_evidence
  url_file="$(first_existing_file "$(bundle_file minswap-v2/pool-pairs-url.txt || true)" || true)"
  if [ -z "$MINSWAP_V2_POOL_PAIRS_URL" ] && [ -n "$url_file" ]; then
    MINSWAP_V2_POOL_PAIRS_URL="$(head -n 1 "$url_file" | tr -d '\r')"
  fi
  runtime_evidence="$(first_existing_file \
    "${MINSWAP_V2_RUNTIME_EVIDENCE:-}" \
    "$(bundle_file minswap-v2/runtime-evidence.txt || true)" \
    "$(bundle_file minswap-v2/runtime-evidence.properties || true)" || true)"

  require_dir "$lane" "P1 collector/R2 dependency" "$(collector_dir_candidate || true)" \
    "Minswap V2 runtime proof starts after P1 evidence"
  require_value "$lane" "MINSWAP_V2_POOL_PAIRS_URL" "$MINSWAP_V2_POOL_PAIRS_URL" \
    "MINSWAP_V2_POOL_PAIRS_URL or minswap-v2/pool-pairs-url.txt" "non-empty pool-pairs URL"
  if [ -n "$runtime_evidence" ] \
      && grep -Fq 'CachedMinswapV2PoolPairResolver' "$runtime_evidence" \
      && grep -Eiq 'refresh|cache_refresh|pool.?pair' "$runtime_evidence"; then
    pass_req "$lane" "sentry-ingest runtime evidence" "$runtime_evidence" \
      "resolver and cache refresh evidence present"
  else
    block_req "$lane" "sentry-ingest runtime evidence" "${runtime_evidence:-<missing>}" \
      "need CachedMinswapV2PoolPairResolver config and cache refresh logs"
  fi
}

check_realtime_lane() {
  local lane="realtime"
  local rt_dir stream pending filled ui body_count
  rt_dir="$(first_existing_dir \
    "${REALTIME_PENDING_FILLED_EVIDENCE:-}" \
    "$(bundle_dir realtime || true)" || true)"
  stream="$(first_existing_file "$rt_dir/stream-frames.txt" || true)"
  pending="$(first_existing_file "$rt_dir/pending-order.json" "$rt_dir/pending_order.json" || true)"
  filled="$(first_existing_file "$rt_dir/filled-event.json" "$rt_dir/filled.json" || true)"
  ui="$(first_existing_file "$rt_dir/ui-evidence.html" "$rt_dir/ui-evidence.png" "$rt_dir/observatory-evidence.html" || true)"
  body_count=0
  if [ -n "$rt_dir" ] && [ -d "$rt_dir" ]; then
    body_count="$(find "$rt_dir" -type f \( -name '*.cbor' -o -name '*.bin' \) | wc -l | tr -d ' ')"
  fi

  require_dir "$lane" "P1 collector/R2 dependency" "$(collector_dir_candidate || true)" \
    "live proof starts after accepted mempool body evidence"
  require_value "$lane" "Minswap V2 runtime dependency" "$MINSWAP_V2_POOL_PAIRS_URL" \
    "MINSWAP_V2_POOL_PAIRS_URL or bundle" "P3 runtime ready before pending/filled proof"
  require_file "$lane" "SSE stream capture" "$stream" "stream-frames.txt from public stream"
  if [ -n "$pending" ] && grep -Fq 'pending_order' "$pending"; then
    pass_req "$lane" "pending_order event" "$pending" "pending_order event archived"
  else
    warn_req "$lane" "pending_order event" "${pending:-<missing>}" \
      "best-effort alpha capture: no organic pending_order observed yet"
  fi
  if [ -n "$filled" ] && grep -Fq 'filled' "$filled"; then
    pass_req "$lane" "filled event" "$filled" "filled event archived"
  else
    warn_req "$lane" "filled event" "${filled:-<missing>}" \
      "best-effort alpha capture: no matching organic filled event observed yet"
  fi
  if [ "$body_count" -ge 2 ]; then
    pass_req "$lane" "pending and spending CBOR bodies" "$rt_dir" "body_artifacts=$body_count"
  else
    warn_req "$lane" "pending and spending CBOR bodies" "${rt_dir:-<missing>}" \
      "best-effort alpha capture: pending/spending tx bodies require an observed organic pair"
  fi
  if [ -n "$ui" ] && [ -s "$ui" ]; then
    pass_req "$lane" "UI replacement evidence" "$ui" "browser/UI evidence for pending replaced by filled"
  else
    warn_req "$lane" "UI replacement evidence" "${ui:-<missing>}" \
      "best-effort alpha capture: UI replacement evidence requires an observed organic pair"
  fi
}

check_full_index_lane() {
  local lane="full-index"
  local audit_dir missing=0 running=0 missing_status=0 failed_status=0 pair name status_name file status_file status_value
  audit_dir="$(first_existing_dir \
    "${FULL_INDEX_AUDIT_DIR:-}" \
    "$(bundle_dir full-index-audits || true)" \
    "$(bundle_dir full-index || true)" || true)"
  require_index_proof "$lane"
  if [ -z "$audit_dir" ]; then
    block_req "$lane" "fail-closed full-index audit artifacts" "${audit_dir:-<missing>}" \
      "need complete mainnet LSM/off-heap audit JSON artifacts"
    return
  fi
  for pair in \
    "muesli-orderbook.json:muesli-orderbook-discovery.status" \
    "muesli-amm-one-side-deposit.json:muesli-amm-one-side-discovery.status" \
    "geniusyield-orderbook.json:geniusyield-orderbook-discovery.status" \
    "splash-spectrum-consumed-order.json:splash-spectrum-consumed-order-discovery.status"; do
    name="${pair%%:*}"
    status_name="${pair#*:}"
    file="$audit_dir/$name"
    status_file="$audit_dir/$status_name"
    if [ ! -s "$file" ]; then
      missing=$((missing + 1))
    elif grep -Fq '"status":"running"' "$file"; then
      running=$((running + 1))
    fi
    if [ ! -s "$status_file" ]; then
      missing_status=$((missing_status + 1))
    else
      status_value="$(tr -d '[:space:]' <"$status_file")"
      if [ "$status_value" != "0" ]; then
        failed_status=$((failed_status + 1))
      fi
    fi
  done
  if [ "$missing" -eq 0 ] && [ "$running" -eq 0 ] && [ "$missing_status" -eq 0 ] && [ "$failed_status" -eq 0 ]; then
    pass_req "$lane" "fail-closed full-index audit artifacts" "$audit_dir" \
      "complete audit JSON artifacts and successful status files present"
  else
    block_req "$lane" "fail-closed full-index audit artifacts" "$audit_dir" \
      "missing_json=$missing running_json=$running missing_status=$missing_status failed_status=$failed_status; need complete mainnet LSM/off-heap audit JSON artifacts"
  fi
}

check_source_inference_lane() {
  local lane="source-inference"
  local splash_manifest vyfinance_manifest
  splash_manifest="$(first_existing_file \
    "${SPLASH_INFERRED_SOURCE_MANIFEST:-}" \
    "${SPLASH_SOURCE_AUTHORITY_MANIFEST:-}" \
    "$(bundle_file source/splash-inferred.properties || true)" \
    "$(bundle_file source/splash-source-authority.properties || true)" \
    "$(bundle_file splash-source-authority.properties || true)" || true)"
  vyfinance_manifest="$(first_existing_file \
    "${VYFINANCE_INFERRED_SOURCE_MANIFEST:-}" \
    "${VYFINANCE_SOURCE_AUTHORITY_MANIFEST:-}" \
    "$(bundle_file source/vyfinance-inferred.properties || true)" \
    "$(bundle_file source/vyfinance-source-authority.properties || true)" \
    "$(bundle_file vyfinance-source-authority.properties || true)" || true)"
  require_inferred_source_manifest "$lane" "Splash/Spectrum" "$splash_manifest"
  require_inferred_source_manifest "$lane" "VyFinance" "$vyfinance_manifest"
}

check_taptools_lane() {
  local lane="taptools"
  local report accepted
  report="$(first_existing_file \
    "${TAPTOOLS_RECONCILIATION_REPORT:-}" \
    "$(bundle_file taptools/reconciliation.properties || true)" \
    "$(bundle_file taptools/reconciliation.md || true)" || true)"
  accepted="$(first_existing_file \
    "$(bundle_file accepted-lanes.properties || true)" \
    "${ACCEPTED_LANES_FILE:-}" || true)"
  require_file "$lane" "accepted lane ledger" "$accepted" "P1-P8 artifact-backed accepted state"
  require_file "$lane" "TapTools reconciliation draft" "$report" "capability table with accepted/blocked/out-of-scope state"
}

check_final_landing_lane() {
  local lane="final-landing"
  local status_file left_right_file merges_file diff_check_status status_rows left right merge_count diff_status
  status_file="$OUT_DIR/commands/git-status-short.out"
  left_right_file="$OUT_DIR/commands/git-left-right-count.out"
  merges_file="$OUT_DIR/commands/git-merge-count.out"
  diff_check_status="$OUT_DIR/commands/git-diff-check.status"

  status_rows="$(wc -l <"$status_file" | tr -d ' ')"
  if [ "$status_rows" = "0" ]; then
    pass_req "$lane" "clean worktree" "$status_file" "git status --short is empty"
  else
    block_req "$lane" "clean worktree" "$status_file" "worktree has $status_rows status rows"
  fi

  read -r left right <"$left_right_file" || true
  if [ "${left:-}" = "0" ] && [ "${right:-}" = "0" ]; then
    pass_req "$lane" "master...HEAD alignment" "$left_right_file" "master and HEAD aligned"
  else
    block_req "$lane" "master...HEAD alignment" "$left_right_file" "expected 0 0, got ${left:-?} ${right:-?}"
  fi

  merge_count="$(cat "$merges_file")"
  if [ "$merge_count" = "0" ]; then
    pass_req "$lane" "no merge commits after master" "$merges_file" "merge_count=0"
  else
    block_req "$lane" "no merge commits after master" "$merges_file" "merge_count=$merge_count"
  fi

  diff_status="$(cat "$diff_check_status")"
  if [ "$diff_status" = "0" ]; then
    pass_req "$lane" "git diff --check" "$OUT_DIR/commands/git-diff-check.out" "whitespace check passed"
  else
    block_req "$lane" "git diff --check" "$OUT_DIR/commands/git-diff-check.err" "git diff --check failed"
  fi
}

record_local_gates
check_worker_lane
check_wingriders_lane
check_cip26_lane
check_mempool_lane
check_minswap_v2_lane
check_realtime_lane
check_full_index_lane
check_source_inference_lane
check_taptools_lane
check_final_landing_lane

LANE_SUMMARY="$OUT_DIR/lane-summary.tsv"
{
  printf 'lane\tstatus\trequirements\tblockers\twarnings\n'
  awk -F '\t' '
    NR == 1 { next }
    {
      seen[$1] = 1
      total[$1]++
      if ($3 == "BLOCKED") blocked[$1]++
      if ($3 == "WARN") warned[$1]++
    }
    END {
      for (lane in seen) {
        status = blocked[lane] ? "BLOCKED" : (warned[lane] ? "WARN" : "READY")
        print lane "\t" status "\t" total[lane] "\t" (blocked[lane] + 0) "\t" (warned[lane] + 0)
      }
    }
  ' "$MATRIX" | sort
} >"$LANE_SUMMARY"

{
  printf 'run_id=%s\n' "$RUN_ID"
  printf 'network=%s\n' "$NETWORK"
  printf 'out_dir=%s\n' "$OUT_DIR"
  printf 'bundle_dir=%s\n' "$BUNDLE_DIR"
  printf 'api_base=%s\n' "$API_BASE"
  printf 'require_all=%s\n' "$REQUIRE_ALL"
  printf 'required_lanes=%s\n' "${REQUIRED_LANES[*]:-all}"
  printf 'total_blockers=%s\n' "$TOTAL_BLOCKERS"
  printf 'required_blockers=%s\n' "$REQUIRED_BLOCKERS"
  printf 'total_warnings=%s\n' "$TOTAL_WARNINGS"
  printf 'required_warnings=%s\n' "$REQUIRED_WARNINGS"
  if [ "$REQUIRED_BLOCKERS" -eq 0 ]; then
    printf 'verdict=pass\n'
  else
    printf 'verdict=blocked\n'
  fi
} >"$SUMMARY"

cat >"$OUT_DIR/README.md" <<EOF
---
type: Report
title: "CNT/DEX ops preflight $RUN_ID"
---

# CNT/DEX ops preflight $RUN_ID

This directory records a fail-closed local preflight for the CNT/DEX remaining-work lanes.

- Matrix: \`missing-input-matrix.tsv\`
- Lane summary: \`lane-summary.tsv\`
- Summary properties: \`preflight-summary.properties\`
- Local command transcripts: \`commands/\`

The gate validates redacted artifact shape only. It does not run production loads, access secrets, or
claim public coverage.
EOF

if [ "$REQUIRED_BLOCKERS" -eq 0 ]; then
  echo "cnt-dex preflight verdict=pass out_dir=$OUT_DIR"
  exit 0
fi

echo "cnt-dex preflight verdict=blocked blockers=$REQUIRED_BLOCKERS out_dir=$OUT_DIR" >&2
if [ "$REPORT_ONLY" = "1" ]; then
  exit 0
fi
exit 1
