#!/usr/bin/env bash
# Read-only guard for projection-foundation staging/public evidence.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  cat >&2 <<'EOF'
usage: scripts/projection-foundation-guard.sh [options] [-- clickhouse-client args...]

Options:
  --network=<net>                    Network to verify (default: $NETWORK or mainnet)
  --api-base=<url>                   Public API base (default: $PUBLIC_API_BASE or https://sentry-api.kalxas.com)
  --out-dir=<dir>                    Evidence directory (default: lode/reports/projection-foundation-<run-id>)
  --run-id=<id>                      Evidence run id (default: UTC timestamp)
  --timeout=<seconds>                Public route curl timeout (default: 30)
  --max-route-ms=<ms>                Fail public smoke probes above this wall time (default: 5000)
  --metadata-table=<db.table>        Optional merged source-bearing token metadata table to verify
  --require-source=<source>          Require non-zero metadata rows whose compact source tag contains
                                     this source; repeatable
  --require-decimals-source=<source> Require metadata rows containing this source to have decimals_source;
                                     repeatable. Do not use for CIP-68 until schema/parser tests prove it.
  --dry-run                          Print resolved options and exit
  -h, --help                         Show this help

Environment:
  CLICKHOUSE_CLIENT_BIN              Optional clickhouse-client path (default: clickhouse-client)
  CLICKHOUSE_HTTP_URL                Optional ClickHouse HTTP endpoint. When set, curl is used and
                                     clickhouse-client args after -- are rejected.
  CLICKHOUSE_HTTP_TIMEOUT            HTTP ClickHouse query timeout seconds (default: 120)
  CURL_BIN                           Optional curl path (default: curl)
  PUBLIC_API_AUTH                    Optional HTTP basic auth (user:password) for the public API smoke

The guard is read-only. It checks current CNT/DEX table counts, key coverage, duplicate append-only
rows, optional merged source-bearing metadata rows, missing decimals-source counts, bounded route
timings, and public smoke probes. It does not claim PF-62/PF-63 complete; operators must archive the
output directory and link it from lode before accepted-state docs change.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

ts_utc() {
  date -u +%Y%m%dT%H%M%SZ
}

NETWORK="${NETWORK:-mainnet}"
API_BASE="${PUBLIC_API_BASE:-https://sentry-api.kalxas.com}"
RUN_ID="${RUN_ID:-$(ts_utc)}"
OUT_DIR="${OUT_DIR:-}"
TIMEOUT="${PUBLIC_API_TIMEOUT:-30}"
MAX_ROUTE_MS="${MAX_ROUTE_MS:-5000}"
METADATA_TABLE="${METADATA_TABLE:-}"
DRY_RUN=0
REQUIRED_SOURCES=()
REQUIRED_DECIMALS_SOURCES=()
CH_ARGS=()

while [ "$#" -gt 0 ]; do
  case "$1" in
    --network=*) NETWORK="${1#--network=}" ;;
    --api-base=*) API_BASE="${1#--api-base=}" ;;
    --out-dir=*) OUT_DIR="${1#--out-dir=}" ;;
    --run-id=*) RUN_ID="${1#--run-id=}" ;;
    --timeout=*) TIMEOUT="${1#--timeout=}" ;;
    --max-route-ms=*) MAX_ROUTE_MS="${1#--max-route-ms=}" ;;
    --metadata-table=*) METADATA_TABLE="${1#--metadata-table=}" ;;
    --require-source=*) REQUIRED_SOURCES+=("${1#--require-source=}") ;;
    --require-decimals-source=*) REQUIRED_DECIMALS_SOURCES+=("${1#--require-decimals-source=}") ;;
    --dry-run) DRY_RUN=1 ;;
    -h|--help)
      usage
      exit 0
      ;;
    --)
      shift
      CH_ARGS=("$@")
      break
      ;;
    *)
      usage
      fail "unknown argument: $1"
      ;;
  esac
  shift
done

case "$NETWORK" in
  ""|*[!a-z0-9_-]*) fail "NETWORK must contain only lowercase letters, digits, underscores, or hyphens" ;;
esac
case "$RUN_ID" in
  ""|*[!A-Za-z0-9_-]*) fail "run id must contain only letters, digits, underscores, or hyphens" ;;
esac
case "$TIMEOUT" in
  ""|*[!0-9]*) fail "timeout must be a positive integer" ;;
  0) fail "timeout must be positive" ;;
esac
case "$MAX_ROUTE_MS" in
  ""|*[!0-9]*) fail "max route ms must be a positive integer" ;;
  0) fail "max route ms must be positive" ;;
esac
if [ -n "$METADATA_TABLE" ]; then
  case "$METADATA_TABLE" in
    *.*) ;;
    *) fail "metadata table must be qualified as db.table" ;;
  esac
  case "$METADATA_TABLE" in
    *[!A-Za-z0-9_.]*) fail "metadata table contains unsupported characters: $METADATA_TABLE" ;;
  esac
fi
for source in "${REQUIRED_SOURCES[@]}" "${REQUIRED_DECIMALS_SOURCES[@]}"; do
  case "$source" in
    ""|*[!a-z0-9_-]*) fail "metadata source names must contain only lowercase letters, digits, underscores, or hyphens" ;;
  esac
done
if { [ "${#REQUIRED_SOURCES[@]}" -gt 0 ] || [ "${#REQUIRED_DECIMALS_SOURCES[@]}" -gt 0 ]; } \
    && [ -z "$METADATA_TABLE" ]; then
  fail "--require-source/--require-decimals-source requires --metadata-table"
fi
if [ -n "${CLICKHOUSE_HTTP_URL:-}" ] && [ "${#CH_ARGS[@]}" -gt 0 ]; then
  fail "clickhouse-client args after -- are not supported with CLICKHOUSE_HTTP_URL"
fi

API_BASE="${API_BASE%/}"
if [ -z "$OUT_DIR" ]; then
  OUT_DIR="$ROOT/lode/reports/projection-foundation-$RUN_ID"
fi
CURL_BIN="${CURL_BIN:-curl}"
# Optional HTTP basic auth for the public API smoke (the beta surface is gated). Format: user:password.
PUBLIC_API_AUTH="${PUBLIC_API_AUTH:-}"
CLICKHOUSE_CLIENT_BIN="${CLICKHOUSE_CLIENT_BIN:-clickhouse-client}"
CLICKHOUSE_HTTP_TIMEOUT="${CLICKHOUSE_HTTP_TIMEOUT:-120}"
case "$CLICKHOUSE_HTTP_TIMEOUT" in
  ""|*[!0-9]*) fail "CLICKHOUSE_HTTP_TIMEOUT must be a positive integer" ;;
  0) fail "CLICKHOUSE_HTTP_TIMEOUT must be positive" ;;
esac

join_csv() {
  local IFS=,
  printf '%s' "$*"
}

redact_url_credentials() {
  printf '%s' "$1" \
    | sed -E \
      -e 's#^([A-Za-z][A-Za-z0-9+.-]*://)[^/@]+@#\1<redacted>@#' \
      -e 's#([?&](password|token|access_key|secret_key|secret|api_key)=)[^&]*#\1<redacted>#g'
}

redact_clickhouse_args() {
  local redacted=()
  local redact_next=0
  local arg
  for arg in "$@"; do
    if [ "$redact_next" = "1" ]; then
      redacted+=("<redacted>")
      redact_next=0
      continue
    fi
    case "$arg" in
      --password|--pass|--token|--access_key|--secret_key|--secret|--api_key)
        redacted+=("$arg")
        redact_next=1
        ;;
      --password=*|--pass=*|--token=*|--access_key=*|--secret_key=*|--secret=*|--api_key=*)
        redacted+=("${arg%%=*}=<redacted>")
        ;;
      *)
        redacted+=("$arg")
        ;;
    esac
  done
  local IFS=' '
  printf '%s' "${redacted[*]}"
}

print_plan() {
  cat <<EOF
network=$NETWORK
api_base=$API_BASE
run_id=$RUN_ID
out_dir=$OUT_DIR
timeout=$TIMEOUT
max_route_ms=$MAX_ROUTE_MS
metadata_table=$METADATA_TABLE
required_sources=$(join_csv "${REQUIRED_SOURCES[@]}")
required_decimals_sources=$(join_csv "${REQUIRED_DECIMALS_SOURCES[@]}")
clickhouse_client_bin=$CLICKHOUSE_CLIENT_BIN
clickhouse_http_url=$(redact_url_credentials "${CLICKHOUSE_HTTP_URL:-}")
clickhouse_args=$(redact_clickhouse_args "${CH_ARGS[@]}")
EOF
}

if [ "$DRY_RUN" = "1" ]; then
  print_plan
  exit 0
fi

command -v "$CURL_BIN" >/dev/null || fail "curl binary not found: $CURL_BIN"
command -v node >/dev/null || fail "node is required for JSON smoke validation"
if [ -z "${CLICKHOUSE_HTTP_URL:-}" ]; then
  command -v "$CLICKHOUSE_CLIENT_BIN" >/dev/null || fail "clickhouse-client binary not found: $CLICKHOUSE_CLIENT_BIN"
fi

mkdir -p "$OUT_DIR"
TIMINGS="$OUT_DIR/public-route-timings.tsv"
PROPS="$OUT_DIR/evidence.properties"
printf 'route\thttp_code\ttime_ms\tbytes\turl\n' >"$TIMINGS"

ch_query() {
  local query="$1"
  if [ -n "${CLICKHOUSE_HTTP_URL:-}" ]; then
    printf '%s' "$query" | "$CURL_BIN" -fsS --max-time "$CLICKHOUSE_HTTP_TIMEOUT" --data-binary @- "$CLICKHOUSE_HTTP_URL"
  else
    "$CLICKHOUSE_CLIENT_BIN" "${CH_ARGS[@]}" --query "$query"
  fi
}

run_ch_query() {
  local label="$1"
  local query="$2"
  printf '%s\n' "$query" >"$OUT_DIR/clickhouse-$label.sql"
  ch_query "$query" >"$OUT_DIR/clickhouse-$label.tsv"
}

metric_value() {
  local file="$1"
  local metric="$2"
  awk -F '\t' -v metric="$metric" '$1 == metric { print $2 }' "$file" | tail -n 1
}

assert_nonzero_metric() {
  local file="$1"
  local metric="$2"
  local value
  value="$(metric_value "$file" "$metric")"
  case "$value" in
    ""|*[!0-9]*) fail "metric $metric must be a non-negative integer, got: ${value:-<missing>}" ;;
    0) fail "metric $metric is zero" ;;
  esac
}

row_counts_query="
SELECT 'dex_pool_state' AS metric, count() AS rows
FROM sentry.dex_pool_state FINAL
WHERE network = '${NETWORK}'
UNION ALL
SELECT 'dex_swap', count()
FROM sentry.dex_swap
WHERE network = '${NETWORK}'
UNION ALL
SELECT 'dex_orderbook_fill', count()
FROM sentry.dex_orderbook_fill
WHERE network = '${NETWORK}'
UNION ALL
SELECT 'cnt_asset', count()
FROM sentry.cnt_asset FINAL
WHERE network = '${NETWORK}'
UNION ALL
SELECT 'cnt_cip26', count()
FROM sentry.cnt_asset FINAL
WHERE network = '${NETWORK}' AND (trim(ticker) != '' OR trim(name) != '' OR decimals != 0)
FORMAT TSV"

key_coverage_query="
SELECT 'dex_pool_state_keys' AS metric,
       count() AS rows,
       uniqExact(tuple(network, dex, pool_id)) AS keys
FROM sentry.dex_pool_state FINAL
WHERE network = '${NETWORK}'
UNION ALL
SELECT 'cnt_asset_keys',
       count(),
       uniqExact(tuple(network, policy_id, asset_name))
FROM sentry.cnt_asset FINAL
WHERE network = '${NETWORK}'
FORMAT TSV"

append_duplicates_query="
SELECT 'dex_swap_duplicate_groups' AS metric, count() AS groups
FROM
(
  SELECT network, dex, pool_id, tx_id, slot_no, order_ref
  FROM sentry.dex_swap
  WHERE network = '${NETWORK}'
  GROUP BY network, dex, pool_id, tx_id, slot_no, order_ref
  HAVING count() > 1
)
UNION ALL
SELECT 'dex_orderbook_fill_duplicate_groups', count()
FROM
(
  SELECT network, dex, tx_id, order_ref, fill_index
  FROM sentry.dex_orderbook_fill
  WHERE network = '${NETWORK}'
  GROUP BY network, dex, tx_id, order_ref, fill_index
  HAVING count() > 1
)
FORMAT TSV"

run_ch_query row-counts "$row_counts_query"
run_ch_query key-coverage "$key_coverage_query"
run_ch_query append-duplicates "$append_duplicates_query"

assert_nonzero_metric "$OUT_DIR/clickhouse-row-counts.tsv" dex_pool_state
assert_nonzero_metric "$OUT_DIR/clickhouse-row-counts.tsv" dex_swap
assert_nonzero_metric "$OUT_DIR/clickhouse-row-counts.tsv" cnt_asset
assert_nonzero_metric "$OUT_DIR/clickhouse-row-counts.tsv" cnt_cip26

while IFS=$'\t' read -r metric rows keys; do
  [ -n "$metric" ] || continue
  case "$rows:$keys" in
    *[!0-9]*:*) fail "key coverage rows for $metric must be numeric: ${rows:-<missing>}" ;;
    *:*[!0-9]*) fail "key coverage keys for $metric must be numeric: ${keys:-<missing>}" ;;
  esac
  [ "$rows" = "$keys" ] || fail "key coverage mismatch for $metric: rows=$rows keys=$keys"
done <"$OUT_DIR/clickhouse-key-coverage.tsv"

while IFS=$'\t' read -r metric groups; do
  [ -n "$metric" ] || continue
  case "$groups" in
    ""|*[!0-9]*) fail "duplicate group metric $metric must be numeric, got: ${groups:-<missing>}" ;;
  esac
  [ "$groups" = "0" ] || fail "duplicate append-only groups detected for $metric: $groups"
done <"$OUT_DIR/clickhouse-append-duplicates.tsv"

metadata_status="not_configured"
if [ -n "$METADATA_TABLE" ]; then
  metadata_status="checked"
  metadata_source_counts_query="
SELECT expanded_source AS source, count() AS rows
FROM
(
  SELECT arrayJoin(arrayFilter(x -> x != '', splitByChar('+', source))) AS expanded_source
  FROM ${METADATA_TABLE}
  WHERE network = '${NETWORK}'
)
GROUP BY expanded_source
ORDER BY expanded_source
FORMAT TSV"
  metadata_key_coverage_query="
SELECT 'metadata_keys' AS metric,
       count() AS rows,
       uniqExact(tuple(network, policy_id, asset_name)) AS keys
FROM ${METADATA_TABLE}
WHERE network = '${NETWORK}'
FORMAT TSV"
  metadata_missing_decimals_query="
SELECT expanded_source AS source,
       countIf(decimals_source = '' OR decimals_source IS NULL) AS missing_decimals
FROM
(
  SELECT arrayJoin(arrayFilter(x -> x != '', splitByChar('+', source))) AS expanded_source,
         decimals_source
  FROM ${METADATA_TABLE}
  WHERE network = '${NETWORK}'
)
WHERE expanded_source IN ('cip26', 'cip68')
GROUP BY expanded_source
ORDER BY expanded_source
FORMAT TSV"

  metadata_decimals_source_counts_query="
SELECT decimals_source AS source, count() AS rows
FROM ${METADATA_TABLE}
WHERE network = '${NETWORK}' AND decimals_source != ''
GROUP BY decimals_source
ORDER BY decimals_source
FORMAT TSV"
  metadata_orphan_decimals_query="
SELECT countIf(decimals IS NOT NULL AND (decimals_source = '' OR decimals_source IS NULL)) AS orphan_decimals
FROM ${METADATA_TABLE}
WHERE network = '${NETWORK}'
FORMAT TSV"

  run_ch_query metadata-source-counts "$metadata_source_counts_query"
  run_ch_query metadata-key-coverage "$metadata_key_coverage_query"
  run_ch_query metadata-missing-decimals "$metadata_missing_decimals_query"
  run_ch_query metadata-decimals-source-counts "$metadata_decimals_source_counts_query"
  run_ch_query metadata-orphan-decimals "$metadata_orphan_decimals_query"

  while IFS=$'\t' read -r metric rows keys; do
    [ -n "$metric" ] || continue
    case "$rows:$keys" in
      *[!0-9]*:*) fail "metadata key coverage rows must be numeric: ${rows:-<missing>}" ;;
      *:*[!0-9]*) fail "metadata key coverage keys must be numeric: ${keys:-<missing>}" ;;
    esac
    [ "$rows" = "$keys" ] || fail "metadata key coverage mismatch: rows=$rows keys=$keys"
    [ "$rows" != "0" ] || fail "metadata table has zero rows for $NETWORK"
  done <"$OUT_DIR/clickhouse-metadata-key-coverage.tsv"

  source_rows() {
    local source="$1"
    awk -F '\t' -v source="$source" '$1 == source { print $2 }' "$OUT_DIR/clickhouse-metadata-source-counts.tsv" | tail -n 1
  }
  source_missing_decimals() {
    local source="$1"
    awk -F '\t' -v source="$source" '$1 == source { print $2 }' "$OUT_DIR/clickhouse-metadata-missing-decimals.tsv" | tail -n 1
  }
  decimals_source_rows() {
    local source="$1"
    awk -F '\t' -v source="$source" '$1 == source { print $2 }' "$OUT_DIR/clickhouse-metadata-decimals-source-counts.tsv" | tail -n 1
  }
  for source in "${REQUIRED_SOURCES[@]}"; do
    rows="$(source_rows "$source")"
    case "$rows" in
      ""|*[!0-9]*|0) fail "metadata source $source has no rows in $METADATA_TABLE for $NETWORK" ;;
    esac
  done
  # Integrity: a decimals VALUE must always carry a provenance. Absent decimals (CIP-26 leaves the
  # field optional; CIP-68 not yet parsed) are legitimately NULL with an empty decimals_source and are
  # NOT a failure — requiring every source-tagged row to have decimals would contradict the CIP.
  orphan_decimals="$(tail -n 1 "$OUT_DIR/clickhouse-metadata-orphan-decimals.tsv" 2>/dev/null)"
  case "${orphan_decimals:-0}" in
    ""|*[!0-9]*) fail "metadata orphan-decimals metric must be numeric: ${orphan_decimals:-<missing>}" ;;
    0) ;;
    *) fail "metadata table $METADATA_TABLE has $orphan_decimals rows with a decimals value but no decimals_source for $NETWORK" ;;
  esac
  # Capture proof: the claimed decimals source must actually appear as a decimals_source somewhere.
  for source in "${REQUIRED_DECIMALS_SOURCES[@]}"; do
    dec_rows="$(decimals_source_rows "$source")"
    case "$dec_rows" in
      ""|*[!0-9]*|0) fail "metadata table $METADATA_TABLE has no rows with decimals_source=$source for $NETWORK (decimals from this source not captured)" ;;
    esac
  done
fi

fetch_route() {
  local label="$1"
  local url="$2"
  local out="$OUT_DIR/public-$label.json"
  local stats="$OUT_DIR/public-$label.curl.tsv"
  local status http_code seconds bytes ms
  local auth_args=()
  [ -n "$PUBLIC_API_AUTH" ] && auth_args=(--user "$PUBLIC_API_AUTH")
  set +e
  "$CURL_BIN" -sS --max-time "$TIMEOUT" ${auth_args[@]+"${auth_args[@]}"} \
    -w '%{http_code}\t%{time_total}\t%{size_download}\n' \
    -o "$out" "$url" >"$stats"
  status=$?
  set -e
  [ "$status" = "0" ] || fail "public route $label failed with curl status $status: $url"
  IFS=$'\t' read -r http_code seconds bytes <"$stats"
  [ "$http_code" = "200" ] || fail "public route $label returned HTTP $http_code: $url"
  ms="$(awk -v seconds="$seconds" 'BEGIN { printf "%.0f", seconds * 1000 }')"
  printf '%s\t%s\t%s\t%s\t%s\n' "$label" "$http_code" "$ms" "$bytes" "$url" >>"$TIMINGS"
  awk -v label="$label" -v ms="$ms" -v max="$MAX_ROUTE_MS" 'BEGIN {
    if (ms > max) {
      printf "error: public route %s took %sms, over max %sms\n", label, ms, max > "/dev/stderr";
      exit 1;
    }
  }'
}

fetch_route cnt-tokens "${API_BASE}/v1/cnt/tokens?network=${NETWORK}&limit=5"
fetch_route dex-pairs "${API_BASE}/v1/dex/pairs?network=${NETWORK}&limit=5"
fetch_route dex-pools "${API_BASE}/v1/dex/pools?network=${NETWORK}&limit=5"
fetch_route dex-trades "${API_BASE}/v1/dex/trades?network=${NETWORK}&limit=5"

cnt_detail_query="$(
  node - "$OUT_DIR/public-cnt-tokens.json" "$NETWORK" <<'NODE'
const fs = require("node:fs");
const [path, network] = process.argv.slice(2);
function fail(message) {
  console.error(`error: ${message}`);
  process.exit(1);
}
let rows;
try {
  rows = JSON.parse(fs.readFileSync(path, "utf8"));
} catch (error) {
  fail(`CNT tokens route did not return valid JSON: ${error.message}`);
}
if (!Array.isArray(rows) || rows.length === 0) {
  fail("CNT tokens route returned no rows");
}
const sample = rows.find((row) => String(row?.policy_id ?? "").trim() !== "");
if (!sample) {
  fail("CNT tokens route has no row with policy_id for detail smoke");
}
const params = new URLSearchParams({
  network,
  policy: String(sample.policy_id ?? "").trim(),
  name: String(sample.asset_name ?? "").trim(),
});
console.log(params.toString());
NODE
)"
fetch_route cnt-token "${API_BASE}/v1/cnt/token?${cnt_detail_query}"

node - "$OUT_DIR/public-cnt-token.json" "$OUT_DIR/public-dex-pairs.json" "$OUT_DIR/public-dex-pools.json" "$OUT_DIR/public-dex-trades.json" <<'NODE'
const fs = require("node:fs");
for (const path of process.argv.slice(2)) {
  let rows;
  try {
    rows = JSON.parse(fs.readFileSync(path, "utf8"));
  } catch (error) {
    console.error(`error: public route artifact is not valid JSON: ${path}: ${error.message}`);
    process.exit(1);
  }
  if (!Array.isArray(rows) || rows.length === 0) {
    console.error(`error: public route artifact has no rows: ${path}`);
    process.exit(1);
  }
}
NODE

max_observed_ms="$(awk -F '\t' 'NR > 1 && $3 > max { max = $3 } END { print max + 0 }' "$TIMINGS")"

{
  printf 'network=%s\n' "$NETWORK"
  printf 'run_id=%s\n' "$RUN_ID"
  printf 'metadata_table=%s\n' "$METADATA_TABLE"
  printf 'metadata_status=%s\n' "$metadata_status"
  printf 'required_sources=%s\n' "$(join_csv "${REQUIRED_SOURCES[@]}")"
  printf 'required_decimals_sources=%s\n' "$(join_csv "${REQUIRED_DECIMALS_SOURCES[@]}")"
  printf 'dex_pool_state_rows=%s\n' "$(metric_value "$OUT_DIR/clickhouse-row-counts.tsv" dex_pool_state)"
  printf 'dex_swap_rows=%s\n' "$(metric_value "$OUT_DIR/clickhouse-row-counts.tsv" dex_swap)"
  printf 'dex_orderbook_fill_rows=%s\n' "$(metric_value "$OUT_DIR/clickhouse-row-counts.tsv" dex_orderbook_fill)"
  printf 'cnt_asset_rows=%s\n' "$(metric_value "$OUT_DIR/clickhouse-row-counts.tsv" cnt_asset)"
  printf 'cnt_cip26_rows=%s\n' "$(metric_value "$OUT_DIR/clickhouse-row-counts.tsv" cnt_cip26)"
  printf 'max_route_ms=%s\n' "$MAX_ROUTE_MS"
  printf 'max_observed_route_ms=%s\n' "$max_observed_ms"
} >"$PROPS"

echo "projection-foundation guard passed: network=$NETWORK out_dir=$OUT_DIR metadata_status=$metadata_status"
