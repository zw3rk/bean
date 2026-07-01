#!/usr/bin/env bash
# Public-route mempool evidence guard for the sentry collector/R2 lane.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  cat >&2 <<'EOF'
usage: scripts/public-mempool-recheck.sh [options]

Options:
  --network=<net>              Network to check (default: $NETWORK or mainnet)
  --api-base=<url>             Public API base (default: $PUBLIC_API_BASE or https://sentry-api.kalxas.com)
  --out-dir=<dir>              Evidence dir (default: lode/reports/public-mempool-<network>-<run-id>)
  --run-id=<id>                Evidence run id (default: UTC timestamp)
  --timeout=<seconds>          curl timeout per request (default: 30)
  --body-sample-count=<n>      Body samples to fetch when --require-body is set (default: 2)
  --require-rows              Fail unless /v1/mempool returns at least one row
  --require-body              Fail unless body-backed rows exist and body fetches return 200
  --dry-run                   Print the planned operation and exit
  -h, --help                  Show this help

The script writes:
  public-mempool.json
  public-mempool-summary.properties
  tx-body-fetch-list.tsv
  tx-body-samples.tsv
  bodies/<network>/<tx_id>.cbor

It is safe for operators to run from a non-secret host. It only calls public GET routes and records
status, bytes, and SHA-256 for body samples.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

sha256_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

NETWORK="${NETWORK:-mainnet}"
API_BASE="${PUBLIC_API_BASE:-https://sentry-api.kalxas.com}"
RUN_ID="${RUN_ID:-$(date -u +%Y%m%dT%H%M%SZ)}"
OUT_DIR="${OUT_DIR:-}"
TIMEOUT="${PUBLIC_API_TIMEOUT:-30}"
BODY_SAMPLE_COUNT=2
REQUIRE_ROWS=0
REQUIRE_BODY=0
DRY_RUN=0
CURL_BIN="${CURL_BIN:-curl}"

while [ "$#" -gt 0 ]; do
  case "$1" in
    --network=*) NETWORK="${1#--network=}" ;;
    --api-base=*) API_BASE="${1#--api-base=}" ;;
    --out-dir=*) OUT_DIR="${1#--out-dir=}" ;;
    --run-id=*) RUN_ID="${1#--run-id=}" ;;
    --timeout=*) TIMEOUT="${1#--timeout=}" ;;
    --body-sample-count=*) BODY_SAMPLE_COUNT="${1#--body-sample-count=}" ;;
    --require-rows) REQUIRE_ROWS=1 ;;
    --require-body) REQUIRE_BODY=1 ;;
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
case "$BODY_SAMPLE_COUNT" in
  ""|*[!0-9]*) fail "body sample count must be a non-negative integer" ;;
esac
if [ "$REQUIRE_BODY" = "1" ] && [ "$BODY_SAMPLE_COUNT" -eq 0 ]; then
  fail "body sample count must be positive when --require-body is set"
fi

API_BASE="${API_BASE%/}"
if [ -z "$OUT_DIR" ]; then
  OUT_DIR="$ROOT/lode/reports/public-mempool-${NETWORK}-${RUN_ID}"
fi

if [ "$DRY_RUN" = "1" ]; then
  cat <<EOF
network=$NETWORK
api_base=$API_BASE
run_id=$RUN_ID
out_dir=$OUT_DIR
timeout=$TIMEOUT
body_sample_count=$BODY_SAMPLE_COUNT
require_rows=$REQUIRE_ROWS
require_body=$REQUIRE_BODY
curl_bin=$CURL_BIN
EOF
  exit 0
fi

command -v node >/dev/null || fail "node is required for JSON validation"
command -v "$CURL_BIN" >/dev/null || fail "curl binary not found: $CURL_BIN"

mkdir -p "$OUT_DIR/bodies/$NETWORK"

"$CURL_BIN" -fsS --max-time "$TIMEOUT" \
  "${API_BASE}/v1/mempool?network=${NETWORK}" \
  -o "$OUT_DIR/public-mempool.json"

REQUIRE_ROWS="$REQUIRE_ROWS" REQUIRE_BODY="$REQUIRE_BODY" BODY_SAMPLE_COUNT="$BODY_SAMPLE_COUNT" \
  node - "$OUT_DIR/public-mempool.json" "$NETWORK" >"$OUT_DIR/tx-body-fetch-list.tsv" <<'NODE'
const fs = require("node:fs");
const [mempoolPath, network] = process.argv.slice(2);
const requireRows = process.env.REQUIRE_ROWS === "1";
const requireBody = process.env.REQUIRE_BODY === "1";
const sampleCount = Number(process.env.BODY_SAMPLE_COUNT || "2");

function fail(message) {
  console.error(`error: ${message}`);
  process.exit(1);
}

let rows;
try {
  rows = JSON.parse(fs.readFileSync(mempoolPath, "utf8"));
} catch (error) {
  fail(`/v1/mempool response is not valid JSON: ${error.message}`);
}
if (!Array.isArray(rows)) {
  fail(`/v1/mempool returned ${typeof rows}, expected array`);
}
if (requireRows && rows.length === 0) {
  fail("/v1/mempool returned zero rows");
}

const withBody = rows.filter((row) => {
  const tx = String(row?.tx_id ?? "").toLowerCase();
  const haveBody = row?.have_body === true || row?.have_body === 1;
  return haveBody && /^[0-9a-f]{64}$/.test(tx);
});
if (requireBody && withBody.length < sampleCount) {
  fail(`need ${sampleCount} body-backed mempool rows, found ${withBody.length}`);
}

console.log("method\tpath\ttx_id");
for (const row of withBody.slice(0, sampleCount)) {
  const tx = String(row.tx_id).toLowerCase();
  console.log(`GET\t/v1/bodies/${network}/tx/${tx}\t${tx}`);
}

const summary = [
  `network=${network}`,
  `mempool_rows=${rows.length}`,
  `body_backed_rows=${withBody.length}`,
  `selected_body_samples=${Math.min(withBody.length, sampleCount)}`,
  `require_rows=${requireRows ? 1 : 0}`,
  `require_body=${requireBody ? 1 : 0}`,
];
fs.writeFileSync(`${mempoolPath}.summary`, `${summary.join("\n")}\n`);
NODE

mv "$OUT_DIR/public-mempool.json.summary" "$OUT_DIR/public-mempool-summary.properties"

printf 'method\tpath\tstatus\tbody_bytes\tbody_sha256\tfetched_at\ttx_id\n' >"$OUT_DIR/tx-body-samples.tsv"
tail -n +2 "$OUT_DIR/tx-body-fetch-list.tsv" | while IFS=$'\t' read -r method path tx_id; do
  [ -n "$tx_id" ] || continue
  body_file="$OUT_DIR/bodies/$NETWORK/$tx_id.cbor"
  stderr_file="$OUT_DIR/bodies/$NETWORK/$tx_id.stderr"
  set +e
  status="$("$CURL_BIN" -sS --max-time "$TIMEOUT" -w '%{http_code}' \
    -o "$body_file" "${API_BASE}${path}" 2>"$stderr_file")"
  rc=$?
  set -e
  if [ "$rc" -ne 0 ]; then
    status="curl_error_$rc"
  fi
  bytes=0
  sha=""
  if [ -s "$body_file" ]; then
    bytes="$(wc -c <"$body_file" | tr -d ' ')"
    sha="$(sha256_file "$body_file")"
  fi
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
    "$method" "$path" "$status" "$bytes" "$sha" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$tx_id" \
    >>"$OUT_DIR/tx-body-samples.tsv"
done

BODY_OK="$(
  awk -F '\t' '
    NR == 1 { next }
    $3 == "200" && $4 ~ /^[1-9][0-9]*$/ && $5 ~ /^[0-9a-f]{64}$/ { count++ }
    END { print count + 0 }
  ' "$OUT_DIR/tx-body-samples.tsv"
)"

{
  cat "$OUT_DIR/public-mempool-summary.properties"
  printf 'body_samples_ok=%s\n' "$BODY_OK"
  if [ "$REQUIRE_BODY" = "1" ] && [ "$BODY_OK" -lt "$BODY_SAMPLE_COUNT" ]; then
    printf 'verdict=blocked\n'
  else
    printf 'verdict=pass\n'
  fi
} >"$OUT_DIR/summary.properties"

if [ "$REQUIRE_BODY" = "1" ] && [ "$BODY_OK" -lt "$BODY_SAMPLE_COUNT" ]; then
  fail "need $BODY_SAMPLE_COUNT successful body samples, got $BODY_OK"
fi

echo "public mempool recheck ok: out_dir=$OUT_DIR rows=$(grep '^mempool_rows=' "$OUT_DIR/summary.properties" | cut -d= -f2) body_samples_ok=$BODY_OK"
