#!/usr/bin/env bash
# Capture the recurring DEX/CNT operational evidence row after export/load/backfill work.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  cat >&2 <<'EOF'
usage: scripts/dex-cnt-operational-evidence.sh [options] [-- clickhouse-client args...]

Options:
  --network=<net>              Network to verify (default: $NETWORK or mainnet)
  --api-base=<url>             Public API base (default: $PUBLIC_API_BASE or https://sentry-api.kalxas.com)
  --out-dir=<dir>              Evidence directory (default: lode/reports/dex-cnt-operational-<network>-<run-id>)
  --run-id=<id>                Evidence run id (default: UTC timestamp)
  --worker-version=<version>   Deployed Cloudflare Worker version recorded by the operator
                               (default: $WORKER_VERSION). The script also archives /v1/status.
  --timeout=<seconds>          curl timeout per public route (default: 30)
  --require-dex=<DEX>          Require this DEX in ClickHouse, /v1/dex/coverage, and label samples;
                               repeatable for protocol-specific backfill evidence
  --require-orderbook-dex=<DEX>
                               Require this pure order-book DEX in sentry.dex_orderbook_fill,
                               /v1/dex/coverage, filtered /v1/dex/orderbook/fills, and label samples
  --require-dex-order-detail   Require populated public /v1/dex/trades order-detail evidence
  --observatory-screenshot-cmd=<path>
                               Capture a rendered dashboard screenshot by running:
                               <path> <dashboard-url> <out-png>
                               (default: $OBSERVATORY_SCREENSHOT_CMD, optional)
  --require-observatory-screenshot
                               Fail unless a screenshot command captures a non-empty PNG artifact
  --dry-run                    Print the planned operation and exit
  -h, --help                   Show this help

Environment:
  CLICKHOUSE_CLIENT_BIN        Optional clickhouse-client path (default: clickhouse-client).
  CLICKHOUSE_HTTP_URL          Optional ClickHouse HTTP endpoint. When set, curl is used instead of
                               clickhouse-client and clickhouse-client args after -- are rejected.
  CLICKHOUSE_HTTP_TIMEOUT      HTTP query timeout seconds (default: 120).
  CURL_BIN                     Optional curl path (default: curl).
  PUBLIC_API_BASE              Default public API base.
  WORKER_VERSION               Default operator-observed Worker version recorded in evidence.properties.
  OBSERVATORY_SCREENSHOT_CMD   Optional screenshot command path; receives URL and PNG output path.

The command fails closed when ClickHouse DEX/CNT counts are empty, public DEX samples are empty, DEX
coverage has no implemented protocol set, or the existing public evidence guard fails. Keep the
resulting directory with the production reload/backfill notes.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

NETWORK="${NETWORK:-mainnet}"
API_BASE="${PUBLIC_API_BASE:-https://sentry-api.kalxas.com}"
RUN_ID="${RUN_ID:-$(date -u +%Y%m%dT%H%M%SZ)}"
OUT_DIR="${OUT_DIR:-}"
WORKER_VERSION="${WORKER_VERSION:-}"
TIMEOUT="${PUBLIC_API_TIMEOUT:-30}"
REQUIRE_DEX_ORDER_DETAIL=0
REQUIRE_OBSERVATORY_SCREENSHOT=0
OBSERVATORY_SCREENSHOT_CMD="${OBSERVATORY_SCREENSHOT_CMD:-}"
REQUIRED_DEXES=()
REQUIRED_ORDERBOOK_DEXES=()
DRY_RUN=0
CH_ARGS=()

while [ "$#" -gt 0 ]; do
  case "$1" in
    --network=*) NETWORK="${1#--network=}" ;;
    --api-base=*) API_BASE="${1#--api-base=}" ;;
    --out-dir=*) OUT_DIR="${1#--out-dir=}" ;;
    --run-id=*) RUN_ID="${1#--run-id=}" ;;
    --worker-version=*) WORKER_VERSION="${1#--worker-version=}" ;;
    --timeout=*) TIMEOUT="${1#--timeout=}" ;;
    --require-dex=*) REQUIRED_DEXES+=("${1#--require-dex=}") ;;
    --require-orderbook-dex=*) REQUIRED_ORDERBOOK_DEXES+=("${1#--require-orderbook-dex=}") ;;
    --require-dex-order-detail) REQUIRE_DEX_ORDER_DETAIL=1 ;;
    --observatory-screenshot-cmd=*) OBSERVATORY_SCREENSHOT_CMD="${1#--observatory-screenshot-cmd=}" ;;
    --require-observatory-screenshot) REQUIRE_OBSERVATORY_SCREENSHOT=1 ;;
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
case "$WORKER_VERSION" in
  ""|*$'\n'*|*$'\r'*) fail "set --worker-version or WORKER_VERSION to the deployed Worker version" ;;
esac
case "$OBSERVATORY_SCREENSHOT_CMD" in
  *$'\n'*|*$'\r'*) fail "observatory screenshot command path must not contain newlines" ;;
esac
for dex in "${REQUIRED_DEXES[@]}"; do
  case "$dex" in
    ""|*[!A-Z0-9_:-]*) fail "required DEX names must contain only uppercase letters, digits, underscores, colons, or hyphens" ;;
  esac
done
for dex in "${REQUIRED_ORDERBOOK_DEXES[@]}"; do
  case "$dex" in
    ""|*[!A-Z0-9_:-]*) fail "required order-book DEX names must contain only uppercase letters, digits, underscores, colons, or hyphens" ;;
  esac
done

API_BASE="${API_BASE%/}"
if [ -z "$OUT_DIR" ]; then
  OUT_DIR="$ROOT/lode/reports/dex-cnt-operational-${NETWORK}-${RUN_ID}"
fi

CLICKHOUSE_CLIENT_BIN="${CLICKHOUSE_CLIENT_BIN:-clickhouse-client}"
CURL_BIN="${CURL_BIN:-curl}"
CLICKHOUSE_HTTP_TIMEOUT="${CLICKHOUSE_HTTP_TIMEOUT:-120}"

case "$CLICKHOUSE_HTTP_TIMEOUT" in
  ""|*[!0-9]*) fail "CLICKHOUSE_HTTP_TIMEOUT must be a positive integer" ;;
  0) fail "CLICKHOUSE_HTTP_TIMEOUT must be positive" ;;
esac

if [ -n "${CLICKHOUSE_HTTP_URL:-}" ] && [ "${#CH_ARGS[@]}" -gt 0 ]; then
  fail "clickhouse-client args after -- are not supported with CLICKHOUSE_HTTP_URL"
fi

required_dexes_csv() {
  local IFS=,
  printf '%s' "${REQUIRED_DEXES[*]}"
}

required_orderbook_dexes_csv() {
  local IFS=,
  printf '%s' "${REQUIRED_ORDERBOOK_DEXES[*]}"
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
  local required_dexes_csv
  local required_orderbook_dexes_csv
  local clickhouse_http_url
  local clickhouse_args
  required_dexes_csv="$(required_dexes_csv)"
  required_orderbook_dexes_csv="$(required_orderbook_dexes_csv)"
  clickhouse_http_url="$(redact_url_credentials "${CLICKHOUSE_HTTP_URL:-}")"
  clickhouse_args="$(redact_clickhouse_args "${CH_ARGS[@]}")"
  cat <<EOF
network=$NETWORK
run_id=$RUN_ID
api_base=$API_BASE
out_dir=$OUT_DIR
worker_version=$WORKER_VERSION
timeout=$TIMEOUT
required_dexes=$required_dexes_csv
required_orderbook_dexes=$required_orderbook_dexes_csv
require_dex_order_detail=$REQUIRE_DEX_ORDER_DETAIL
require_observatory_screenshot=$REQUIRE_OBSERVATORY_SCREENSHOT
observatory_screenshot_cmd=$OBSERVATORY_SCREENSHOT_CMD
clickhouse_client_bin=$CLICKHOUSE_CLIENT_BIN
clickhouse_http_url=$clickhouse_http_url
clickhouse_args=$clickhouse_args
EOF
}

if [ "$DRY_RUN" = "1" ]; then
  print_plan
  exit 0
fi

command -v node >/dev/null || fail "node is required for JSON evidence validation"
command -v "$CURL_BIN" >/dev/null || fail "curl binary not found: $CURL_BIN"
if [ -z "${CLICKHOUSE_HTTP_URL:-}" ]; then
  command -v "$CLICKHOUSE_CLIENT_BIN" >/dev/null || fail "clickhouse-client binary not found: $CLICKHOUSE_CLIENT_BIN"
fi
if [ -n "$OBSERVATORY_SCREENSHOT_CMD" ]; then
  command -v "$OBSERVATORY_SCREENSHOT_CMD" >/dev/null \
    || fail "observatory screenshot command not found: $OBSERVATORY_SCREENSHOT_CMD"
elif [ "$REQUIRE_OBSERVATORY_SCREENSHOT" = "1" ]; then
  fail "set --observatory-screenshot-cmd or OBSERVATORY_SCREENSHOT_CMD when --require-observatory-screenshot is used"
fi

mkdir -p "$OUT_DIR"

ch_query() {
  local query="$1"
  if [ -n "${CLICKHOUSE_HTTP_URL:-}" ]; then
    "$CURL_BIN" -fsS --max-time "$CLICKHOUSE_HTTP_TIMEOUT" --data-binary "$query" "$CLICKHOUSE_HTTP_URL"
  else
    "$CLICKHOUSE_CLIENT_BIN" "${CH_ARGS[@]}" --query "$query"
  fi
}

metric_value() {
  local file="$1"
  local metric="$2"
  local value
  value="$(awk -F '\t' -v metric="$metric" '$1 == metric { print $2 }' "$file" | tail -n 1)"
  case "$value" in
    ""|*[!0-9]*) fail "ClickHouse metric $metric must be a non-negative integer, got: ${value:-<missing>}" ;;
  esac
  printf '%s' "$value"
}

counts_query="
SELECT 'dex_pool_state' AS metric, count() AS rows
FROM sentry.dex_pool_state FINAL
WHERE network = '${NETWORK}'
UNION ALL
SELECT 'dex_swap', count()
FROM sentry.dex_swap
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

protocol_query="
SELECT dex, sum(rows) AS rows
FROM
(
  SELECT dex, count() AS rows
  FROM sentry.dex_pool_state FINAL
  WHERE network = '${NETWORK}'
  GROUP BY dex
  UNION ALL
  SELECT dex, count() AS rows
  FROM sentry.dex_swap
  WHERE network = '${NETWORK}'
  GROUP BY dex
)
GROUP BY dex
ORDER BY dex
FORMAT TSV"

ch_query "$counts_query" >"$OUT_DIR/clickhouse-row-counts.tsv"
ch_query "$protocol_query" >"$OUT_DIR/clickhouse-dex-protocol-counts.tsv"

orderbook_counts_query="
SELECT 'dex_orderbook_fill' AS metric, count() AS rows
FROM sentry.dex_orderbook_fill
WHERE network = '${NETWORK}'
FORMAT TSV"

orderbook_protocol_query="
SELECT dex, count() AS rows
FROM sentry.dex_orderbook_fill
WHERE network = '${NETWORK}'
GROUP BY dex
ORDER BY dex
FORMAT TSV"

if ch_query "$orderbook_counts_query" >"$OUT_DIR/clickhouse-orderbook-row-counts.tsv" 2>"$OUT_DIR/clickhouse-orderbook-row-counts.err"; then
  cat "$OUT_DIR/clickhouse-orderbook-row-counts.tsv" >>"$OUT_DIR/clickhouse-row-counts.tsv"
else
  if [ "${#REQUIRED_ORDERBOOK_DEXES[@]}" -gt 0 ]; then
    fail "ClickHouse sentry.dex_orderbook_fill row-count query failed while order-book DEX evidence is required"
  fi
  printf 'dex_orderbook_fill\t0\n' >"$OUT_DIR/clickhouse-orderbook-row-counts.tsv"
  cat "$OUT_DIR/clickhouse-orderbook-row-counts.tsv" >>"$OUT_DIR/clickhouse-row-counts.tsv"
fi

if ch_query "$orderbook_protocol_query" >"$OUT_DIR/clickhouse-orderbook-protocol-counts.tsv" 2>"$OUT_DIR/clickhouse-orderbook-protocol-counts.err"; then
  cat "$OUT_DIR/clickhouse-orderbook-protocol-counts.tsv" >>"$OUT_DIR/clickhouse-dex-protocol-counts.tsv"
else
  if [ "${#REQUIRED_ORDERBOOK_DEXES[@]}" -gt 0 ]; then
    fail "ClickHouse sentry.dex_orderbook_fill protocol query failed while order-book DEX evidence is required"
  fi
  : >"$OUT_DIR/clickhouse-orderbook-protocol-counts.tsv"
fi

DEX_POOL_STATE_ROWS="$(metric_value "$OUT_DIR/clickhouse-row-counts.tsv" dex_pool_state)"
DEX_SWAP_ROWS="$(metric_value "$OUT_DIR/clickhouse-row-counts.tsv" dex_swap)"
DEX_ORDERBOOK_FILL_ROWS="$(metric_value "$OUT_DIR/clickhouse-row-counts.tsv" dex_orderbook_fill)"
CNT_ASSET_ROWS="$(metric_value "$OUT_DIR/clickhouse-row-counts.tsv" cnt_asset)"
CNT_CIP26_ROWS="$(metric_value "$OUT_DIR/clickhouse-row-counts.tsv" cnt_cip26)"

[ "$DEX_POOL_STATE_ROWS" != "0" ] || fail "ClickHouse sentry.dex_pool_state has zero rows for $NETWORK"
[ "$DEX_SWAP_ROWS" != "0" ] || fail "ClickHouse sentry.dex_swap has zero rows for $NETWORK"
[ "$CNT_ASSET_ROWS" != "0" ] || fail "ClickHouse sentry.cnt_asset has zero rows for $NETWORK"
[ "$CNT_CIP26_ROWS" != "0" ] || fail "ClickHouse sentry.cnt_asset has zero CIP-26/registry metadata rows for $NETWORK"
[ -s "$OUT_DIR/clickhouse-dex-protocol-counts.tsv" ] || fail "ClickHouse DEX protocol set is empty for $NETWORK"

"$CURL_BIN" -fsS --max-time "$TIMEOUT" "${API_BASE}/v1/dex/pools?network=${NETWORK}&limit=5" -o "$OUT_DIR/public-dex-pools.json"
"$CURL_BIN" -fsS --max-time "$TIMEOUT" "${API_BASE}/v1/dex/pairs?network=${NETWORK}&limit=5" -o "$OUT_DIR/public-dex-pairs.json"
"$CURL_BIN" -fsS --max-time "$TIMEOUT" "${API_BASE}/v1/dex/volume?network=${NETWORK}&limit=5" -o "$OUT_DIR/public-dex-volume.json"
"$CURL_BIN" -fsS --max-time "$TIMEOUT" "${API_BASE}/v1/dex/trades?network=${NETWORK}&limit=5" -o "$OUT_DIR/public-dex-trades-global.json"
"$CURL_BIN" -fsS --max-time "$TIMEOUT" "${API_BASE}/v1/dex/orderbook/fills?network=${NETWORK}&limit=5" -o "$OUT_DIR/public-dex-orderbook-fills.json"
"$CURL_BIN" -fsS --max-time "$TIMEOUT" "${API_BASE}/v1/dex/coverage?network=${NETWORK}" -o "$OUT_DIR/public-dex-coverage.json"
"$CURL_BIN" -fsS --max-time "$TIMEOUT" "${API_BASE}/v1/cnt/tokens?network=${NETWORK}&limit=5" -o "$OUT_DIR/public-cnt-tokens.json"
PUBLIC_CNT_TOKEN_DETAIL_QUERY="$(
  node - "$OUT_DIR/public-cnt-tokens.json" "$NETWORK" <<'NODE'
const fs = require("node:fs");
const [tokensPath, network] = process.argv.slice(2);

function fail(message) {
  console.error(`error: ${message}`);
  process.exit(1);
}

let tokens;
try {
  tokens = JSON.parse(fs.readFileSync(tokensPath, "utf8"));
} catch (error) {
  fail(`CNT tokens evidence is not valid JSON: ${error.message}`);
}
if (!Array.isArray(tokens)) {
  fail(`CNT tokens evidence returned ${Array.isArray(tokens) ? "array" : typeof tokens}, expected array`);
}
const sample = tokens.find((row) => String(row?.policy_id ?? "").trim() !== "");
if (!sample) {
  fail("public /v1/cnt/tokens sample has no row with policy_id for token-detail evidence");
}
const params = new URLSearchParams({
  network,
  policy: String(sample.policy_id ?? "").trim(),
  name: String(sample.asset_name ?? "").trim(),
});
console.log(params.toString());
NODE
)"
"$CURL_BIN" -fsS --max-time "$TIMEOUT" "${API_BASE}/v1/cnt/token?${PUBLIC_CNT_TOKEN_DETAIL_QUERY}" -o "$OUT_DIR/public-cnt-token.json"
"$CURL_BIN" -fsS --max-time "$TIMEOUT" "${API_BASE}/v1/status" -o "$OUT_DIR/public-worker-status.json"
"$CURL_BIN" -fsS --max-time "$TIMEOUT" "${API_BASE}/" -o "$OUT_DIR/public-observatory-index.html"

PUBLIC_OBSERVATORY_SCREENSHOT_CAPTURED=0
PUBLIC_OBSERVATORY_SCREENSHOT_BYTES=0
PUBLIC_OBSERVATORY_SCREENSHOT_SHA256=""
PUBLIC_OBSERVATORY_SCREENSHOT_WIDTH=0
PUBLIC_OBSERVATORY_SCREENSHOT_HEIGHT=0
if [ -n "$OBSERVATORY_SCREENSHOT_CMD" ]; then
  "$OBSERVATORY_SCREENSHOT_CMD" "${API_BASE}/" "$OUT_DIR/public-observatory-screenshot.png"
  [ -s "$OUT_DIR/public-observatory-screenshot.png" ] \
    || fail "observatory screenshot command did not create a non-empty public-observatory-screenshot.png"
  PUBLIC_OBSERVATORY_SCREENSHOT_CAPTURED=1
  PUBLIC_OBSERVATORY_SCREENSHOT_STATS="$(
    node - "$OUT_DIR/public-observatory-screenshot.png" <<'NODE'
const fs = require("node:fs");
const crypto = require("node:crypto");
const path = process.argv[2];
const pngSignature = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
const data = fs.readFileSync(path);
if (data.length < pngSignature.length || !data.subarray(0, pngSignature.length).equals(pngSignature)) {
  console.error("error: observatory screenshot artifact is not a PNG file");
  process.exit(1);
}
let offset = pngSignature.length;
let width = 0;
let height = 0;
let sawIhdr = false;
let sawIend = false;
while (offset + 8 <= data.length) {
  const length = data.readUInt32BE(offset);
  const type = data.subarray(offset + 4, offset + 8).toString("ascii");
  const dataStart = offset + 8;
  const dataEnd = dataStart + length;
  const crcEnd = dataEnd + 4;
  if (!sawIhdr) {
    if (type !== "IHDR") {
      console.error("error: observatory screenshot artifact is missing the PNG IHDR chunk");
      process.exit(1);
    }
  }
  if (crcEnd > data.length) {
    console.error("error: observatory screenshot artifact has an invalid PNG chunk length");
    process.exit(1);
  }
  if (!sawIhdr) {
    if (length !== 13) {
      console.error("error: observatory screenshot artifact has an invalid PNG IHDR chunk");
      process.exit(1);
    }
    width = data.readUInt32BE(dataStart);
    height = data.readUInt32BE(dataStart + 4);
    if (width < 1 || height < 1) {
      console.error("error: observatory screenshot artifact has invalid PNG dimensions");
      process.exit(1);
    }
    sawIhdr = true;
  }
  if (type === "IEND") {
    if (length !== 0) {
      console.error("error: observatory screenshot artifact has an invalid PNG IEND chunk");
      process.exit(1);
    }
    sawIend = true;
    break;
  }
  offset = crcEnd;
}
if (!sawIhdr || !sawIend) {
  console.error("error: observatory screenshot artifact is not a complete PNG file");
  process.exit(1);
}
const bytes = fs.statSync(path).size;
const sha256 = crypto.createHash("sha256").update(data).digest("hex");
console.log(`${bytes}\t${sha256}\t${width}\t${height}`);
NODE
  )"
  IFS=$'\t' read -r \
    PUBLIC_OBSERVATORY_SCREENSHOT_BYTES \
    PUBLIC_OBSERVATORY_SCREENSHOT_SHA256 \
    PUBLIC_OBSERVATORY_SCREENSHOT_WIDTH \
    PUBLIC_OBSERVATORY_SCREENSHOT_HEIGHT <<<"$PUBLIC_OBSERVATORY_SCREENSHOT_STATS"
fi

PUBLIC_DEX_TRADES_PAIR="$(
  node - "$OUT_DIR/public-dex-volume.json" "$OUT_DIR/public-dex-pairs.json" <<'NODE'
const fs = require("node:fs");
const [volumePath, pairsPath] = process.argv.slice(2);

function fail(message) {
  console.error(`error: ${message}`);
  process.exit(1);
}

function readJson(path, label) {
  try {
    return JSON.parse(fs.readFileSync(path, "utf8"));
  } catch (error) {
    fail(`${label} evidence is not valid JSON: ${error.message}`);
  }
}

function validPair(pair) {
  return /^[0-9a-f.|]+$/.test(pair);
}

function pairSide(asset) {
  const raw = String(asset ?? "").toLowerCase();
  return raw === "lovelace" ? "ada" : raw;
}

function pairKey(row) {
  const a = pairSide(row.asset_a);
  const b = pairSide(row.asset_b);
  if (!a || !b) return "";
  return a <= b ? `${a}|${b}` : `${b}|${a}`;
}

const volume = readJson(volumePath, "DEX volume");
if (!Array.isArray(volume)) {
  fail(`DEX volume evidence returned ${Array.isArray(volume) ? "array" : typeof volume}, expected array`);
}
if (volume.length === 0) {
  fail("public /v1/dex/volume sample is empty");
}
for (const row of volume) {
  const pair = String(row?.pair ?? "").toLowerCase();
  if (pair && validPair(pair)) {
    console.log(pair);
    process.exit(0);
  }
}

const pairs = readJson(pairsPath, "DEX pairs");
if (!Array.isArray(pairs)) {
  fail(`DEX pairs evidence returned ${Array.isArray(pairs) ? "array" : typeof pairs}, expected array`);
}
for (const row of pairs) {
  const pair = pairKey(row);
  if (pair && validPair(pair)) {
    console.log(pair);
    process.exit(0);
  }
}
fail("could not derive a valid DEX trade pair from public volume or pairs evidence");
NODE
)"
PUBLIC_DEX_TRADES_PAIR_ENCODED="$(
  node - "$PUBLIC_DEX_TRADES_PAIR" <<'NODE'
console.log(encodeURIComponent(process.argv[2]));
NODE
)"
"$CURL_BIN" -fsS --max-time "$TIMEOUT" "${API_BASE}/v1/dex/trades?network=${NETWORK}&pair=${PUBLIC_DEX_TRADES_PAIR_ENCODED}&limit=5" \
  -o "$OUT_DIR/public-dex-trades.json"

artifact_dex_name() {
  printf '%s' "$1" | tr -c 'A-Za-z0-9_' '_'
}

for dex in "${REQUIRED_DEXES[@]}"; do
  artifact_dex="$(artifact_dex_name "$dex")"
  "$CURL_BIN" -fsS --max-time "$TIMEOUT" "${API_BASE}/v1/dex/pools?network=${NETWORK}&dex=${dex}&limit=200" \
    -o "$OUT_DIR/public-dex-pools-${artifact_dex}.json"
  "$CURL_BIN" -fsS --max-time "$TIMEOUT" "${API_BASE}/v1/dex/pairs?network=${NETWORK}&dex=${dex}&limit=200" \
    -o "$OUT_DIR/public-dex-pairs-${artifact_dex}.json"
  "$CURL_BIN" -fsS --max-time "$TIMEOUT" "${API_BASE}/v1/dex/volume?network=${NETWORK}&dex=${dex}&limit=200" \
    -o "$OUT_DIR/public-dex-volume-${artifact_dex}.json"
done
for dex in "${REQUIRED_ORDERBOOK_DEXES[@]}"; do
  artifact_dex="$(artifact_dex_name "$dex")"
  "$CURL_BIN" -fsS --max-time "$TIMEOUT" "${API_BASE}/v1/dex/orderbook/fills?network=${NETWORK}&dex=${dex}&limit=200" \
    -o "$OUT_DIR/public-dex-orderbook-fills-${artifact_dex}.json"
done

EXPECTED_NETWORK="$NETWORK" EXPECTED_WORKER_VERSION="$WORKER_VERSION" PUBLIC_DEX_TRADES_PAIR="$PUBLIC_DEX_TRADES_PAIR" node - "$OUT_DIR/public-dex-pools.json" "$OUT_DIR/public-dex-pairs.json" "$OUT_DIR/public-dex-volume.json" "$OUT_DIR/public-dex-trades-global.json" "$OUT_DIR/public-dex-trades.json" "$OUT_DIR/public-dex-orderbook-fills.json" "$OUT_DIR/public-dex-coverage.json" "$OUT_DIR/public-cnt-tokens.json" "$OUT_DIR/public-cnt-token.json" "$OUT_DIR/public-worker-status.json" "$OUT_DIR/public-observatory-index.html" <<'NODE' >"$OUT_DIR/public-summary.properties"
const fs = require("node:fs");
const crypto = require("node:crypto");
const [
  poolsPath,
  pairsPath,
  volumePath,
  globalTradesPath,
  tradesPath,
  orderbookFillsPath,
  coveragePath,
  cntPath,
  cntDetailPath,
  statusPath,
  observatoryPath,
] = process.argv.slice(2);

function fail(message) {
  console.error(`error: ${message}`);
  process.exit(1);
}

function readJson(path, label) {
  try {
    return JSON.parse(fs.readFileSync(path, "utf8"));
  } catch (error) {
    fail(`${label} evidence is not valid JSON: ${error.message}`);
  }
}

const pools = readJson(poolsPath, "DEX pools");
if (!Array.isArray(pools)) {
  fail(`DEX pools evidence returned ${Array.isArray(pools) ? "array" : typeof pools}, expected array`);
}
if (pools.length === 0) {
  fail("public /v1/dex/pools sample is empty");
}

const pairs = readJson(pairsPath, "DEX pairs");
if (!Array.isArray(pairs)) {
  fail(`DEX pairs evidence returned ${Array.isArray(pairs) ? "array" : typeof pairs}, expected array`);
}
if (pairs.length === 0) {
  fail("public /v1/dex/pairs sample is empty");
}

const volume = readJson(volumePath, "DEX volume");
if (!Array.isArray(volume)) {
  fail(`DEX volume evidence returned ${Array.isArray(volume) ? "array" : typeof volume}, expected array`);
}
if (volume.length === 0) {
  fail("public /v1/dex/volume sample is empty");
}

const splitPair = (pairLabel) =>
  String(pairLabel ?? "")
    .trim()
    .split("/")
    .map((part) => part.trim())
    .filter(Boolean);
const isShortenedRawFallback = (rawLabel) => {
  const value = String(rawLabel ?? "").trim().toLowerCase();
  return (
    /^[0-9a-f]{6,12}\.\.\.[0-9a-f]{6,12}$/.test(value) ||
    /^[0-9a-f]{6,12}…[0-9a-f]{6,12}$/.test(value) ||
    /^asset1[0-9a-z]{4,}\.\.\.[0-9a-z]{4,}$/.test(value) ||
    /^asset1[0-9a-z]{4,}…[0-9a-z]{4,}$/.test(value)
  );
};
const rawLabelReason = (rawLabel) => {
  const value = String(rawLabel ?? "").trim().toLowerCase();
  if (!value || isShortenedRawFallback(value)) return "";
  if (
    (value.includes("...") || value.includes("…")) &&
    (/^[0-9a-f]*((\.\.\.)|…)[0-9a-f]*$/.test(value) ||
      /^asset1[0-9a-z]*((\.\.\.)|…)[0-9a-z]*$/.test(value))
  ) {
    return "malformed shortened raw fallback";
  }
  if (/^asset1[0-9a-z]{20,}$/.test(value)) return "raw asset fingerprint";
  if (/^[0-9a-f]{40,}\.[0-9a-f]*$/.test(value)) return "full raw asset id";
  if (/^[0-9a-f]{32,}$/.test(value)) return "full raw hex id";
  if (/^[0-9a-f]{6,31}$/.test(value)) return "bare raw hex fragment";
  return "";
};

function validatePairLabelRows(rows, label, sideFields = []) {
  for (let i = 0; i < rows.length; i += 1) {
    const row = rows[i];
    if (typeof row !== "object" || row === null || Array.isArray(row)) {
      fail(`${label} row ${i} is not an object`);
    }
    const pairParts = splitPair(row.pair_label);
    if (pairParts.length !== 2) {
      fail(`${label} row ${i} has malformed pair_label: ${JSON.stringify(row)}`);
    }
    for (const [partIndex, part] of pairParts.entries()) {
      const reason = rawLabelReason(part);
      if (reason) {
        fail(`${label} row ${i} pair_label[${partIndex}] ${reason}: ${JSON.stringify(row)}`);
      }
    }
    const sideLabels = [];
    for (const field of sideFields) {
      if (!(field in row)) continue;
      const sideLabel = String(row[field] ?? "").trim();
      const reason = rawLabelReason(sideLabel);
      if (reason) {
        fail(`${label} row ${i} ${field} ${reason}: ${JSON.stringify(row)}`);
      }
      if (sideLabel) sideLabels.push(sideLabel);
    }
    if (sideLabels.length === 2) {
      const pairSides = pairParts.map((part) => part.toLowerCase()).sort();
      const decodedSides = sideLabels.map((part) => part.toLowerCase()).sort();
      if (pairSides[0] !== decodedSides[0] || pairSides[1] !== decodedSides[1]) {
        fail(
          `${label} row ${i} pair_label sides differ from decoded side labels: `
            + JSON.stringify({ pair_label: row.pair_label, side_labels: sideLabels, row }),
        );
      }
    }
  }
}

validatePairLabelRows(pools, "public /v1/dex/pools archive", ["asset_a_label", "asset_b_label"]);
validatePairLabelRows(pairs, "public /v1/dex/pairs archive", ["asset_a_label", "asset_b_label"]);
validatePairLabelRows(volume, "public /v1/dex/volume archive");

function validateTradeRows(rows, label) {
  if (!Array.isArray(rows)) {
    fail(`${label} evidence returned ${Array.isArray(rows) ? "array" : typeof rows}, expected array`);
  }
  if (rows.length === 0) {
    fail(`${label} sample is empty`);
  }
  const required = [
    "network",
    "dex",
    "pair",
    "pair_label",
    "asset_in",
    "asset_in_label",
    "asset_out",
    "asset_out_label",
    "amount_in",
    "amount_out",
    "tx_id",
  ];
  for (let i = 0; i < rows.length; i += 1) {
    const row = rows[i];
    if (typeof row !== "object" || row === null || Array.isArray(row)) {
      fail(`${label} row ${i} is not an object`);
    }
    if (String(row.network ?? "") !== process.env.EXPECTED_NETWORK) {
      fail(`${label} row ${i} network ${JSON.stringify(row.network)} does not match ${JSON.stringify(process.env.EXPECTED_NETWORK)}`);
    }
    for (const field of required) {
      if (String(row[field] ?? "").trim() === "") {
        fail(`${label} row ${i} is missing ${field}`);
      }
    }
    for (const field of ["amount_in", "amount_out"]) {
      if (!/^[1-9][0-9]*$/.test(String(row[field] ?? ""))) {
        fail(`${label} row ${i} field ${field} must be a positive integer string`);
      }
    }
    const pairParts = splitPair(row.pair_label);
    if (pairParts.length !== 2) {
      fail(`${label} row ${i} has malformed pair_label: ${JSON.stringify(row)}`);
    }
    for (const [partIndex, part] of pairParts.entries()) {
      const reason = rawLabelReason(part);
      if (reason) {
        fail(`${label} row ${i} pair_label[${partIndex}] ${reason}: ${JSON.stringify(row)}`);
      }
    }
    for (const field of ["asset_in_label", "asset_out_label"]) {
      const reason = rawLabelReason(row[field]);
      if (reason) {
        fail(`${label} row ${i} ${field} ${reason}: ${JSON.stringify(row)}`);
      }
    }
    const pairSides = pairParts.map((part) => part.toLowerCase()).sort();
    const decodedSides = [
      String(row.asset_in_label ?? "").trim().toLowerCase(),
      String(row.asset_out_label ?? "").trim().toLowerCase(),
    ].sort();
    if (pairSides[0] !== decodedSides[0] || pairSides[1] !== decodedSides[1]) {
      fail(
        `${label} row ${i} pair_label sides differ from decoded side labels: `
          + JSON.stringify({
            pair_label: row.pair_label,
            asset_in_label: row.asset_in_label,
            asset_out_label: row.asset_out_label,
            row,
          }),
      );
    }
  }
}

const globalTrades = readJson(globalTradesPath, "global DEX trades");
validateTradeRows(globalTrades, "public /v1/dex/trades global");

const trades = readJson(tradesPath, "DEX trades");
validateTradeRows(trades, `public /v1/dex/trades sample for pair ${process.env.PUBLIC_DEX_TRADES_PAIR}`);

const orderbookFills = readJson(orderbookFillsPath, "DEX orderbook fills");
if (!Array.isArray(orderbookFills)) {
  fail(`DEX orderbook fills evidence returned ${Array.isArray(orderbookFills) ? "array" : typeof orderbookFills}, expected array`);
}
validatePairLabelRows(orderbookFills, "public /v1/dex/orderbook/fills archive", ["asset_in_label", "asset_out_label"]);

const cnt = readJson(cntPath, "CNT tokens");
if (!Array.isArray(cnt)) {
  fail(`CNT tokens evidence returned ${Array.isArray(cnt) ? "array" : typeof cnt}, expected array`);
}
if (cnt.length === 0) {
  fail("public /v1/cnt/tokens sample is empty");
}
const cntDetail = readJson(cntDetailPath, "CNT token detail");
if (!Array.isArray(cntDetail)) {
  fail(`CNT token detail evidence returned ${Array.isArray(cntDetail) ? "array" : typeof cntDetail}, expected array`);
}
if (cntDetail.length === 0) {
  fail("public /v1/cnt/token sample is empty");
}
const cntDetailSample = cnt.find((row) => String(row?.policy_id ?? "").trim() !== "");
if (!cntDetailSample) {
  fail("public /v1/cnt/tokens sample has no row with policy_id for token-detail consistency checks");
}
const cntDetailRow = cntDetail.find(
  (row) =>
    String(row?.policy_id ?? "") === String(cntDetailSample?.policy_id ?? "") &&
    String(row?.asset_name ?? "") === String(cntDetailSample?.asset_name ?? "") &&
    String(row?.fingerprint ?? "") === String(cntDetailSample?.fingerprint ?? ""),
);
if (!cntDetailRow) {
  fail(
    "public /v1/cnt/token sample does not contain the selected /v1/cnt/tokens row: "
      + JSON.stringify({ summary: cntDetailSample, detail: cntDetail }),
  );
}
for (const field of ["policy_id", "asset_name", "fingerprint", "ticker", "name", "label"]) {
  if (String(cntDetailRow?.[field] ?? "") !== String(cntDetailSample?.[field] ?? "")) {
    fail(
      `public /v1/cnt/token field ${field} differs from /v1/cnt/tokens: `
        + JSON.stringify({ summary: cntDetailSample, detail: cntDetailRow }),
    );
  }
}
if (Number(cntDetailRow?.decimals ?? 0) !== Number(cntDetailSample?.decimals ?? 0)) {
  fail(
    "public /v1/cnt/token decimals differ from /v1/cnt/tokens: "
      + JSON.stringify({ summary: cntDetailSample, detail: cntDetailRow }),
  );
}

const coverage = readJson(coveragePath, "DEX coverage");
if (typeof coverage !== "object" || coverage === null || Array.isArray(coverage)) {
  fail("DEX coverage evidence is not an object");
}
function dexSet(value, label, field) {
  if (!Array.isArray(value) || value.length === 0) {
    fail(`${label} has no ${field}`);
  }
  return [...new Set(value.map((dex) => String(dex)).filter(Boolean))].sort();
}

const coverageImplementedSet = dexSet(coverage.implemented_dexes, "public /v1/dex/coverage", "implemented_dexes");
const coveragePublicRowSet = dexSet(coverage.public_row_dexes, "public /v1/dex/coverage", "public_row_dexes");
const missingPublicRows = coveragePublicRowSet.filter((dex) => !coverageImplementedSet.includes(dex));
if (missingPublicRows.length !== 0) {
  fail(
    "public /v1/dex/coverage public_row_dexes is not a subset of implemented_dexes: "
      + JSON.stringify({ missing: missingPublicRows, public_row_dexes: coveragePublicRowSet, implemented_dexes: coverageImplementedSet }),
  );
}
const implementedDexes = coverage.implemented_dexes.map((dex) => String(dex)).join(",");
const publicRowDexes = coverage.public_row_dexes.map((dex) => String(dex)).join(",");
const status = readJson(statusPath, "Worker status");
if (typeof status !== "object" || status === null || Array.isArray(status)) {
  fail("Worker status evidence is not an object");
}
if (status.status !== "ok") {
  fail(`Worker status is ${JSON.stringify(status.status)}, expected "ok"`);
}
if (status.service !== "bean-sentry-api") {
  fail(`Worker service is ${JSON.stringify(status.service)}, expected "bean-sentry-api"`);
}
if (typeof status.worker_version !== "string" || status.worker_version.length === 0) {
  fail("Worker status has no worker_version");
}
if (typeof status.app_version !== "string" || status.app_version.length === 0) {
  fail("Worker status has no app_version");
}
if (status.version_source !== "env") {
  fail(`Worker status version_source is ${JSON.stringify(status.version_source)}, expected "env"`);
}
if (status.worker_version !== process.env.EXPECTED_WORKER_VERSION) {
  fail(`Worker status worker_version ${JSON.stringify(status.worker_version)} does not match expected ${JSON.stringify(process.env.EXPECTED_WORKER_VERSION)}`);
}
for (const field of ["git_sha", "deployed_at", "build_id"]) {
  if (typeof status[field] !== "string" || status[field].length === 0) {
    fail(`Worker status has no ${field}`);
  }
}
if (!/^[0-9a-f]{7,64}$/.test(status.git_sha)) {
  fail(`Worker status git_sha is malformed: ${JSON.stringify(status.git_sha)}`);
}
if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$/.test(status.deployed_at)) {
  fail(`Worker status deployed_at is malformed: ${JSON.stringify(status.deployed_at)}`);
}
if (!/^[A-Za-z0-9_.:+-]+$/.test(status.build_id) || status.build_id === "unknown") {
  fail(`Worker status build_id is malformed: ${JSON.stringify(status.build_id)}`);
}
const statusImplementedSet = dexSet(status.implemented_dexes, "public /v1/status", "implemented_dexes");
if (JSON.stringify(statusImplementedSet) !== JSON.stringify(coverageImplementedSet)) {
  fail(
    "public /v1/status implemented_dexes differ from /v1/dex/coverage: "
      + JSON.stringify({ status: statusImplementedSet, coverage: coverageImplementedSet }),
  );
}
const statusPublicRowSet = dexSet(status.public_row_dexes, "public /v1/status", "public_row_dexes");
if (JSON.stringify(statusPublicRowSet) !== JSON.stringify(coveragePublicRowSet)) {
  fail(
    "public /v1/status public_row_dexes differ from /v1/dex/coverage: "
      + JSON.stringify({ status: statusPublicRowSet, coverage: coveragePublicRowSet }),
  );
}
const workerStatusImplementedDexes = status.implemented_dexes.map((dex) => String(dex)).join(",");
const workerStatusPublicRowDexes = status.public_row_dexes.map((dex) => String(dex)).join(",");

const observatoryHtml = fs.readFileSync(observatoryPath, "utf8");
if (observatoryHtml.length === 0) {
  fail("public observatory HTML is empty");
}
for (const marker of [
  'id="mempool"',
  'id="dexpools"',
  'id="dextrades"',
  'id="cnttokens"',
  "/v1/dex/pools",
  "/v1/dex/trades",
  "/v1/cnt/tokens",
]) {
  if (!observatoryHtml.includes(marker)) {
    fail(`public observatory HTML is missing marker ${marker}`);
  }
}
const observatorySha256 = crypto.createHash("sha256").update(observatoryHtml).digest("hex");
console.log(`public_dex_pools_sample_rows=${pools.length}`);
console.log(`public_dex_pairs_sample_rows=${pairs.length}`);
console.log(`public_dex_volume_sample_rows=${volume.length}`);
console.log(`public_dex_trades_global_sample_rows=${globalTrades.length}`);
console.log(`public_dex_trades_sample_rows=${trades.length}`);
console.log(`public_dex_trades_pair=${process.env.PUBLIC_DEX_TRADES_PAIR ?? ""}`);
console.log(`public_dex_orderbook_fills_sample_rows=${orderbookFills.length}`);
console.log(`public_cnt_tokens_sample_rows=${cnt.length}`);
console.log(`public_cnt_token_detail_sample_rows=${cntDetail.length}`);
console.log(`public_cnt_token_detail_fingerprint=${String(cntDetailRow?.fingerprint ?? "")}`);
console.log(`public_observatory_html_bytes=${Buffer.byteLength(observatoryHtml, "utf8")}`);
console.log(`public_observatory_html_sha256=${observatorySha256}`);
console.log(`implemented_dexes=${implementedDexes}`);
console.log(`public_row_dexes=${publicRowDexes}`);
console.log(`worker_status_service=${status.service}`);
console.log(`worker_status_app_version=${status.app_version}`);
console.log(`worker_status_version=${status.worker_version}`);
console.log(`worker_status_version_source=${status.version_source ?? ""}`);
console.log(`worker_status_git_sha=${status.git_sha ?? ""}`);
console.log(`worker_status_deployed_at=${status.deployed_at ?? ""}`);
console.log(`worker_status_build_id=${status.build_id ?? ""}`);
console.log(`worker_status_implemented_dexes=${workerStatusImplementedDexes}`);
console.log(`worker_status_public_row_dexes=${workerStatusPublicRowDexes}`);
NODE

PUBLIC_DEX_POOLS_SAMPLE_ROWS="$(awk -F= '$1 == "public_dex_pools_sample_rows" { print $2 }' "$OUT_DIR/public-summary.properties")"
PUBLIC_DEX_PAIRS_SAMPLE_ROWS="$(awk -F= '$1 == "public_dex_pairs_sample_rows" { print $2 }' "$OUT_DIR/public-summary.properties")"
PUBLIC_DEX_VOLUME_SAMPLE_ROWS="$(awk -F= '$1 == "public_dex_volume_sample_rows" { print $2 }' "$OUT_DIR/public-summary.properties")"
PUBLIC_DEX_TRADES_GLOBAL_SAMPLE_ROWS="$(awk -F= '$1 == "public_dex_trades_global_sample_rows" { print $2 }' "$OUT_DIR/public-summary.properties")"
PUBLIC_DEX_TRADES_SAMPLE_ROWS="$(awk -F= '$1 == "public_dex_trades_sample_rows" { print $2 }' "$OUT_DIR/public-summary.properties")"
PUBLIC_DEX_TRADES_PAIR="$(awk -F= '$1 == "public_dex_trades_pair" { print $2 }' "$OUT_DIR/public-summary.properties")"
PUBLIC_DEX_ORDERBOOK_FILLS_SAMPLE_ROWS="$(awk -F= '$1 == "public_dex_orderbook_fills_sample_rows" { print $2 }' "$OUT_DIR/public-summary.properties")"
PUBLIC_CNT_TOKENS_SAMPLE_ROWS="$(awk -F= '$1 == "public_cnt_tokens_sample_rows" { print $2 }' "$OUT_DIR/public-summary.properties")"
PUBLIC_CNT_TOKEN_DETAIL_SAMPLE_ROWS="$(awk -F= '$1 == "public_cnt_token_detail_sample_rows" { print $2 }' "$OUT_DIR/public-summary.properties")"
PUBLIC_CNT_TOKEN_DETAIL_FINGERPRINT="$(awk -F= '$1 == "public_cnt_token_detail_fingerprint" { print $2 }' "$OUT_DIR/public-summary.properties")"
PUBLIC_OBSERVATORY_HTML_BYTES="$(awk -F= '$1 == "public_observatory_html_bytes" { print $2 }' "$OUT_DIR/public-summary.properties")"
PUBLIC_OBSERVATORY_HTML_SHA256="$(awk -F= '$1 == "public_observatory_html_sha256" { print $2 }' "$OUT_DIR/public-summary.properties")"
IMPLEMENTED_DEXES="$(awk -F= '$1 == "implemented_dexes" { print $2 }' "$OUT_DIR/public-summary.properties")"
PUBLIC_ROW_DEXES="$(awk -F= '$1 == "public_row_dexes" { print $2 }' "$OUT_DIR/public-summary.properties")"
WORKER_STATUS_APP_VERSION="$(awk -F= '$1 == "worker_status_app_version" { print $2 }' "$OUT_DIR/public-summary.properties")"
WORKER_STATUS_VERSION="$(awk -F= '$1 == "worker_status_version" { print $2 }' "$OUT_DIR/public-summary.properties")"
WORKER_STATUS_VERSION_SOURCE="$(awk -F= '$1 == "worker_status_version_source" { print $2 }' "$OUT_DIR/public-summary.properties")"
WORKER_STATUS_GIT_SHA="$(awk -F= '$1 == "worker_status_git_sha" { print $2 }' "$OUT_DIR/public-summary.properties")"
WORKER_STATUS_DEPLOYED_AT="$(awk -F= '$1 == "worker_status_deployed_at" { print $2 }' "$OUT_DIR/public-summary.properties")"
WORKER_STATUS_BUILD_ID="$(awk -F= '$1 == "worker_status_build_id" { print $2 }' "$OUT_DIR/public-summary.properties")"
WORKER_STATUS_IMPLEMENTED_DEXES="$(awk -F= '$1 == "worker_status_implemented_dexes" { print $2 }' "$OUT_DIR/public-summary.properties")"
WORKER_STATUS_PUBLIC_ROW_DEXES="$(awk -F= '$1 == "worker_status_public_row_dexes" { print $2 }' "$OUT_DIR/public-summary.properties")"
CH_PROTOCOL_SET="$(awk -F '\t' '{ print $1 }' "$OUT_DIR/clickhouse-dex-protocol-counts.tsv" | sort -u | paste -sd, -)"
CH_ORDERBOOK_PROTOCOL_SET="$(awk -F '\t' '{ print $1 }' "$OUT_DIR/clickhouse-orderbook-protocol-counts.tsv" | sort -u | paste -sd, -)"
CAPTURED_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
REQUIRED_DEXES_CSV="$(required_dexes_csv)"
REQUIRED_ORDERBOOK_DEXES_CSV="$(required_orderbook_dexes_csv)"

csv_contains() {
  local csv="$1"
  local needle="$2"
  case ",$csv," in
    *,"$needle",*) return 0 ;;
    *) return 1 ;;
  esac
}

for dex in "${REQUIRED_DEXES[@]}"; do
  csv_contains "$CH_PROTOCOL_SET" "$dex" \
    || fail "required DEX $dex is missing from ClickHouse protocol set: ${CH_PROTOCOL_SET:-<empty>}"
  csv_contains "$PUBLIC_ROW_DEXES" "$dex" \
    || fail "required DEX $dex is missing from public /v1/dex/coverage public_row_dexes: ${PUBLIC_ROW_DEXES:-<empty>}"
done
for dex in "${REQUIRED_ORDERBOOK_DEXES[@]}"; do
  csv_contains "$CH_ORDERBOOK_PROTOCOL_SET" "$dex" \
    || fail "required order-book DEX $dex is missing from ClickHouse order-book protocol set: ${CH_ORDERBOOK_PROTOCOL_SET:-<empty>}"
  csv_contains "$PUBLIC_ROW_DEXES" "$dex" \
    || fail "required order-book DEX $dex is missing from public /v1/dex/coverage public_row_dexes: ${PUBLIC_ROW_DEXES:-<empty>}"
done

node - "$OUT_DIR" "$REQUIRED_DEXES_CSV" "$REQUIRED_ORDERBOOK_DEXES_CSV" <<'NODE'
const fs = require("node:fs");
const path = require("node:path");
const [outDir, requiredDexesRaw, requiredOrderbookDexesRaw] = process.argv.slice(2);
const requiredDexes = requiredDexesRaw ? requiredDexesRaw.split(",").filter(Boolean) : [];
const requiredOrderbookDexes = requiredOrderbookDexesRaw ? requiredOrderbookDexesRaw.split(",").filter(Boolean) : [];

function fail(message) {
  console.error(`error: ${message}`);
  process.exit(1);
}

function artifactDexName(dex) {
  return String(dex).replace(/[^A-Za-z0-9_]/g, "_");
}

function readRows(file, label) {
  let parsed;
  try {
    parsed = JSON.parse(fs.readFileSync(file, "utf8"));
  } catch (error) {
    fail(`${label} artifact is not valid JSON: ${error.message}`);
  }
  if (!Array.isArray(parsed)) {
    fail(`${label} artifact returned ${Array.isArray(parsed) ? "array" : typeof parsed}, expected array`);
  }
  return parsed;
}

function splitPair(pairLabel) {
  return String(pairLabel ?? "")
    .trim()
    .split("/")
    .map((part) => part.trim())
    .filter(Boolean);
}

function isShortenedRawFallback(rawLabel) {
  const value = String(rawLabel ?? "").trim().toLowerCase();
  return (
    /^[0-9a-f]{6,12}\.\.\.[0-9a-f]{6,12}$/.test(value) ||
    /^[0-9a-f]{6,12}…[0-9a-f]{6,12}$/.test(value) ||
    /^asset1[0-9a-z]{4,}\.\.\.[0-9a-z]{4,}$/.test(value) ||
    /^asset1[0-9a-z]{4,}…[0-9a-z]{4,}$/.test(value)
  );
}

function rawLabelReason(rawLabel) {
  const value = String(rawLabel ?? "").trim().toLowerCase();
  if (!value || isShortenedRawFallback(value)) return "";
  if (
    (value.includes("...") || value.includes("…")) &&
    (/^[0-9a-f]*((\.\.\.)|…)[0-9a-f]*$/.test(value) ||
      /^asset1[0-9a-z]*((\.\.\.)|…)[0-9a-z]*$/.test(value))
  ) {
    return "malformed shortened raw fallback";
  }
  if (/^asset1[0-9a-z]{20,}$/.test(value)) return "raw asset fingerprint";
  if (/^[0-9a-f]{40,}\.[0-9a-f]*$/.test(value)) return "full raw asset id";
  if (/^[0-9a-f]{32,}$/.test(value)) return "full raw hex id";
  if (/^[0-9a-f]{6,31}$/.test(value)) return "bare raw hex fragment";
  return "";
}

function validateArchivedPairLabels(rows, label, sideFields = []) {
  for (let i = 0; i < rows.length; i += 1) {
    const row = rows[i];
    if (typeof row !== "object" || row === null || Array.isArray(row)) {
      fail(`${label} row ${i} is not an object`);
    }
    const pairParts = splitPair(row.pair_label);
    if (pairParts.length !== 2) {
      fail(`${label} row ${i} has malformed pair_label: ${JSON.stringify(row)}`);
    }
    for (const [partIndex, part] of pairParts.entries()) {
      const reason = rawLabelReason(part);
      if (reason) {
        fail(`${label} row ${i} pair_label[${partIndex}] ${reason}: ${JSON.stringify(row)}`);
      }
    }
    const sideLabels = [];
    for (const field of sideFields) {
      if (!(field in row)) continue;
      const sideLabel = String(row[field] ?? "").trim();
      const reason = rawLabelReason(sideLabel);
      if (reason) {
        fail(`${label} row ${i} ${field} ${reason}: ${JSON.stringify(row)}`);
      }
      if (sideLabel) sideLabels.push(sideLabel);
    }
    if (sideLabels.length === 2) {
      const pairSides = pairParts.map((part) => part.toLowerCase()).sort();
      const decodedSides = sideLabels.map((part) => part.toLowerCase()).sort();
      if (pairSides[0] !== decodedSides[0] || pairSides[1] !== decodedSides[1]) {
        fail(
          `${label} row ${i} pair_label sides differ from decoded side labels: `
            + JSON.stringify({ pair_label: row.pair_label, side_labels: sideLabels, row }),
        );
      }
    }
  }
}

for (const dex of requiredDexes) {
  const artifactDex = artifactDexName(dex);
  const poolRows = readRows(path.join(outDir, `public-dex-pools-${artifactDex}.json`), `archived required DEX ${dex} pools`);
  const pairRows = readRows(path.join(outDir, `public-dex-pairs-${artifactDex}.json`), `archived required DEX ${dex} pairs`);
  const volumeRows = readRows(path.join(outDir, `public-dex-volume-${artifactDex}.json`), `archived required DEX ${dex} volume`);
  if (poolRows.length + pairRows.length === 0) {
    fail(`archived required DEX ${dex} pools/pairs artifacts are empty`);
  }
  if (![...poolRows, ...pairRows].some((row) => String(row?.dex ?? "") === dex)) {
    fail(`archived required DEX ${dex} pools/pairs artifacts returned no matching dex rows`);
  }
  const wrongVolumeRows = volumeRows.filter((row) => String(row?.dex ?? "") !== dex);
  if (wrongVolumeRows.length > 0) {
    fail(`archived required DEX ${dex} volume artifact returned non-matching dex rows: ${JSON.stringify(wrongVolumeRows.slice(0, 3))}`);
  }
  validateArchivedPairLabels(poolRows, `archived required DEX ${dex} pools`, ["asset_a_label", "asset_b_label"]);
  validateArchivedPairLabels(pairRows, `archived required DEX ${dex} pairs`, ["asset_a_label", "asset_b_label"]);
  validateArchivedPairLabels(volumeRows, `archived required DEX ${dex} volume`);
}

for (const dex of requiredOrderbookDexes) {
  const artifactDex = artifactDexName(dex);
  const rows = readRows(
    path.join(outDir, `public-dex-orderbook-fills-${artifactDex}.json`),
    `archived required order-book DEX ${dex} fills`,
  );
  if (rows.length === 0) {
    fail(`archived required order-book DEX ${dex} fills artifact is empty`);
  }
  if (!rows.some((row) => String(row?.dex ?? "") === dex)) {
    fail(`archived required order-book DEX ${dex} fills artifact returned no matching dex rows`);
  }
  validateArchivedPairLabels(rows, `archived required order-book DEX ${dex} fills`, ["asset_in_label", "asset_out_label"]);
}
NODE

PUBLIC_EVIDENCE_ARGS=(
  "--network=$NETWORK"
  "--api-base=$API_BASE"
  "--timeout=$TIMEOUT"
)
if [ "$REQUIRE_DEX_ORDER_DETAIL" = "1" ]; then
  PUBLIC_EVIDENCE_ARGS+=("--require-dex-order-detail")
fi
for dex in "${REQUIRED_DEXES[@]}"; do
  PUBLIC_EVIDENCE_ARGS+=("--require-dex=$dex")
done
for dex in "${REQUIRED_ORDERBOOK_DEXES[@]}"; do
  PUBLIC_EVIDENCE_ARGS+=("--require-orderbook-dex=$dex")
done
"$ROOT/scripts/cip26-public-evidence.sh" "${PUBLIC_EVIDENCE_ARGS[@]}" >"$OUT_DIR/public-route-evidence.txt"
DEX_LABEL_AUDIT_ARGS=(
  "--network=$NETWORK"
  "--api-base=$API_BASE"
  "--limit=200"
  "--timeout=$TIMEOUT"
  "--out=$OUT_DIR/dex-pair-label-audit.json"
)
for dex in "${REQUIRED_DEXES[@]}"; do
  DEX_LABEL_AUDIT_ARGS+=("--require-dex=$dex")
done
for dex in "${REQUIRED_ORDERBOOK_DEXES[@]}"; do
  DEX_LABEL_AUDIT_ARGS+=("--require-dex=$dex")
done
"$ROOT/scripts/dex-pair-label-audit.sh" \
  "${DEX_LABEL_AUDIT_ARGS[@]}" >"$OUT_DIR/dex-pair-label-audit.txt"
"$ROOT/scripts/cnt-label-audit.sh" \
  "--network=$NETWORK" \
  "--api-base=$API_BASE" \
  "--limit=100" \
  "--detail-limit=25" \
  "--timeout=$TIMEOUT" \
  "--out=$OUT_DIR/cnt-label-audit.json" >"$OUT_DIR/cnt-label-audit.txt"

cat >"$OUT_DIR/evidence.properties" <<EOF
network=$NETWORK
run_id=$RUN_ID
captured_at=$CAPTURED_AT
api_base=$API_BASE
worker_version=$WORKER_VERSION
worker_status_app_version=$WORKER_STATUS_APP_VERSION
worker_status_version=$WORKER_STATUS_VERSION
worker_status_version_source=$WORKER_STATUS_VERSION_SOURCE
worker_status_git_sha=$WORKER_STATUS_GIT_SHA
worker_status_deployed_at=$WORKER_STATUS_DEPLOYED_AT
worker_status_build_id=$WORKER_STATUS_BUILD_ID
worker_status_implemented_dexes=$WORKER_STATUS_IMPLEMENTED_DEXES
worker_status_public_row_dexes=$WORKER_STATUS_PUBLIC_ROW_DEXES
dex_pool_state_rows=$DEX_POOL_STATE_ROWS
dex_swap_rows=$DEX_SWAP_ROWS
dex_orderbook_fill_rows=$DEX_ORDERBOOK_FILL_ROWS
cnt_asset_rows=$CNT_ASSET_ROWS
cnt_cip26_rows=$CNT_CIP26_ROWS
clickhouse_protocol_set=$CH_PROTOCOL_SET
clickhouse_orderbook_protocol_set=$CH_ORDERBOOK_PROTOCOL_SET
implemented_dexes=$IMPLEMENTED_DEXES
public_row_dexes=$PUBLIC_ROW_DEXES
public_dex_pools_sample_rows=$PUBLIC_DEX_POOLS_SAMPLE_ROWS
public_dex_pairs_sample_rows=$PUBLIC_DEX_PAIRS_SAMPLE_ROWS
public_dex_volume_sample_rows=$PUBLIC_DEX_VOLUME_SAMPLE_ROWS
public_dex_trades_global_sample_rows=$PUBLIC_DEX_TRADES_GLOBAL_SAMPLE_ROWS
public_dex_trades_sample_rows=$PUBLIC_DEX_TRADES_SAMPLE_ROWS
public_dex_trades_pair=$PUBLIC_DEX_TRADES_PAIR
public_dex_orderbook_fills_sample_rows=$PUBLIC_DEX_ORDERBOOK_FILLS_SAMPLE_ROWS
public_cnt_tokens_sample_rows=$PUBLIC_CNT_TOKENS_SAMPLE_ROWS
public_cnt_token_detail_sample_rows=$PUBLIC_CNT_TOKEN_DETAIL_SAMPLE_ROWS
public_cnt_token_detail_fingerprint=$PUBLIC_CNT_TOKEN_DETAIL_FINGERPRINT
public_observatory_html_bytes=$PUBLIC_OBSERVATORY_HTML_BYTES
public_observatory_html_sha256=$PUBLIC_OBSERVATORY_HTML_SHA256
public_observatory_screenshot_captured=$PUBLIC_OBSERVATORY_SCREENSHOT_CAPTURED
public_observatory_screenshot_bytes=$PUBLIC_OBSERVATORY_SCREENSHOT_BYTES
public_observatory_screenshot_sha256=$PUBLIC_OBSERVATORY_SCREENSHOT_SHA256
public_observatory_screenshot_width=$PUBLIC_OBSERVATORY_SCREENSHOT_WIDTH
public_observatory_screenshot_height=$PUBLIC_OBSERVATORY_SCREENSHOT_HEIGHT
required_dexes=$REQUIRED_DEXES_CSV
required_orderbook_dexes=$REQUIRED_ORDERBOOK_DEXES_CSV
require_dex_order_detail=$REQUIRE_DEX_ORDER_DETAIL
require_observatory_screenshot=$REQUIRE_OBSERVATORY_SCREENSHOT
EOF

SCREENSHOT_ARTIFACT_LINE=""
if [ "$PUBLIC_OBSERVATORY_SCREENSHOT_CAPTURED" = "1" ]; then
  SCREENSHOT_ARTIFACT_LINE="- public-observatory-screenshot.png"
fi

cat >"$OUT_DIR/evidence.md" <<EOF
# DEX/CNT operational evidence

- network: \`$NETWORK\`
- run id: \`$RUN_ID\`
- captured at: \`$CAPTURED_AT\`
- worker version: \`$WORKER_VERSION\`
- public worker status: \`app_version=$WORKER_STATUS_APP_VERSION\`, \`worker_version=$WORKER_STATUS_VERSION\`, \`version_source=$WORKER_STATUS_VERSION_SOURCE\`, \`git_sha=$WORKER_STATUS_GIT_SHA\`, \`deployed_at=$WORKER_STATUS_DEPLOYED_AT\`, \`build_id=$WORKER_STATUS_BUILD_ID\`
- public worker status implemented DEXes: \`$WORKER_STATUS_IMPLEMENTED_DEXES\`
- public worker status row DEXes: \`$WORKER_STATUS_PUBLIC_ROW_DEXES\`
- ClickHouse rows: \`dex_pool_state=$DEX_POOL_STATE_ROWS\`, \`dex_swap=$DEX_SWAP_ROWS\`, \`dex_orderbook_fill=$DEX_ORDERBOOK_FILL_ROWS\`, \`cnt_asset=$CNT_ASSET_ROWS\`, \`cnt_cip26=$CNT_CIP26_ROWS\`
- ClickHouse protocol set: \`$CH_PROTOCOL_SET\`
- ClickHouse order-book protocol set: \`${CH_ORDERBOOK_PROTOCOL_SET:-<none>}\`
- public coverage implemented DEXes: \`$IMPLEMENTED_DEXES\`
- public coverage row DEXes: \`$PUBLIC_ROW_DEXES\`
- public samples: \`dex_pools=$PUBLIC_DEX_POOLS_SAMPLE_ROWS\`, \`dex_pairs=$PUBLIC_DEX_PAIRS_SAMPLE_ROWS\`, \`dex_volume=$PUBLIC_DEX_VOLUME_SAMPLE_ROWS\`, \`dex_trades_global=$PUBLIC_DEX_TRADES_GLOBAL_SAMPLE_ROWS\`, \`dex_trades=$PUBLIC_DEX_TRADES_SAMPLE_ROWS\`, \`dex_trades_pair=$PUBLIC_DEX_TRADES_PAIR\`, \`dex_orderbook_fills=$PUBLIC_DEX_ORDERBOOK_FILLS_SAMPLE_ROWS\`, \`cnt_tokens=$PUBLIC_CNT_TOKENS_SAMPLE_ROWS\`, \`cnt_token_detail=$PUBLIC_CNT_TOKEN_DETAIL_SAMPLE_ROWS\`, \`cnt_token_detail_fingerprint=$PUBLIC_CNT_TOKEN_DETAIL_FINGERPRINT\`
- public observatory HTML: \`bytes=$PUBLIC_OBSERVATORY_HTML_BYTES\`, \`sha256=$PUBLIC_OBSERVATORY_HTML_SHA256\`
- public observatory screenshot: \`captured=$PUBLIC_OBSERVATORY_SCREENSHOT_CAPTURED\`, \`bytes=$PUBLIC_OBSERVATORY_SCREENSHOT_BYTES\`, \`sha256=$PUBLIC_OBSERVATORY_SCREENSHOT_SHA256\`, \`width=$PUBLIC_OBSERVATORY_SCREENSHOT_WIDTH\`, \`height=$PUBLIC_OBSERVATORY_SCREENSHOT_HEIGHT\`
- required DEXes: \`${REQUIRED_DEXES_CSV:-<none>}\`
- required order-book DEXes: \`${REQUIRED_ORDERBOOK_DEXES_CSV:-<none>}\`

Artifacts:

- \`clickhouse-row-counts.tsv\`
- \`clickhouse-dex-protocol-counts.tsv\`
- \`clickhouse-orderbook-row-counts.tsv\`
- \`clickhouse-orderbook-protocol-counts.tsv\`
- \`public-dex-pools.json\`
- \`public-dex-pairs.json\`
- \`public-dex-volume.json\`
- \`public-dex-trades-global.json\`
- \`public-dex-trades.json\`
- \`public-dex-orderbook-fills.json\`
- \`public-dex-coverage.json\`
- \`public-cnt-tokens.json\`
- \`public-cnt-token.json\`
- \`public-worker-status.json\`
- \`public-observatory-index.html\`
$SCREENSHOT_ARTIFACT_LINE
- \`public-dex-pools-<required-dex>.json\`, \`public-dex-pairs-<required-dex>.json\`, and
  \`public-dex-volume-<required-dex>.json\` when \`required_dexes\` is set
- \`public-dex-orderbook-fills-<required-orderbook-dex>.json\` when
  \`required_orderbook_dexes\` is set
- \`public-route-evidence.txt\`
- \`dex-pair-label-audit.json\`
- \`dex-pair-label-audit.txt\`
- \`cnt-label-audit.json\`
- \`cnt-label-audit.txt\`
EOF

echo "✓ DEX/CNT operational evidence: out_dir=$OUT_DIR dex_pool_state=$DEX_POOL_STATE_ROWS dex_swap=$DEX_SWAP_ROWS dex_orderbook_fill=$DEX_ORDERBOOK_FILL_ROWS cnt_asset=$CNT_ASSET_ROWS cnt_cip26=$CNT_CIP26_ROWS implemented_dexes=$IMPLEMENTED_DEXES public_row_dexes=$PUBLIC_ROW_DEXES required_dexes=${REQUIRED_DEXES_CSV:-<none>} required_orderbook_dexes=${REQUIRED_ORDERBOOK_DEXES_CSV:-<none>} worker_version=$WORKER_VERSION worker_status_version=$WORKER_STATUS_VERSION observatory_screenshot=$PUBLIC_OBSERVATORY_SCREENSHOT_CAPTURED"
