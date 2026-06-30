#!/usr/bin/env bash
# Capture no-secret public mempool route evidence for the currently deployed Sentry API.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  cat >&2 <<'EOF'
usage: scripts/public-mempool-recheck.sh [options]

Options:
  --network=<net>              Network to verify (default: $NETWORK or mainnet)
  --api-base=<url>             Public API base (default: $PUBLIC_API_BASE or https://sentry-api.kalxas.com)
  --out-dir=<dir>              Evidence directory (default: lode/reports/public-mempool-recheck-<run-id>)
  --run-id=<id>                Evidence run id (default: UTC timestamp)
  --timeout=<seconds>          curl timeout per public route (default: 30)
  --require-rows               Fail unless /v1/mempool returns at least one row
  --require-body               Fail unless at least one row has have_body=true/1
  --max-age-seconds=<seconds>  Fail unless the freshest last_seen is at most this old
  --capture-at=<utc>           UTC capture timestamp for deterministic tests (default: current UTC)
  -h, --help                   Show this help

The command archives /v1/status, /v1/mempool, and a validated summary. It is no-secret route evidence
only. Deterministic mainnet body capture and live pending/filled order proof still require the
collector/R2 sentry-fleet evidence bundle or, as a fallback, a controlled-node evidence bundle.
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
TIMEOUT="${PUBLIC_API_TIMEOUT:-30}"
REQUIRE_ROWS=0
REQUIRE_BODY=0
MAX_AGE_SECONDS=""
CAPTURE_AT=""

while [ "$#" -gt 0 ]; do
  case "$1" in
    --network=*) NETWORK="${1#--network=}" ;;
    --api-base=*) API_BASE="${1#--api-base=}" ;;
    --out-dir=*) OUT_DIR="${1#--out-dir=}" ;;
    --run-id=*) RUN_ID="${1#--run-id=}" ;;
    --timeout=*) TIMEOUT="${1#--timeout=}" ;;
    --require-rows) REQUIRE_ROWS=1 ;;
    --require-body) REQUIRE_BODY=1 ;;
    --max-age-seconds=*) MAX_AGE_SECONDS="${1#--max-age-seconds=}" ;;
    --capture-at=*) CAPTURE_AT="${1#--capture-at=}" ;;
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
if [ -n "$MAX_AGE_SECONDS" ]; then
  case "$MAX_AGE_SECONDS" in
    ""|*[!0-9]*) fail "max-age-seconds must be a positive integer" ;;
    0) fail "max-age-seconds must be positive" ;;
  esac
fi
if [ -z "$CAPTURE_AT" ]; then
  CAPTURE_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
fi

API_BASE="${API_BASE%/}"
if [ -z "$OUT_DIR" ]; then
  OUT_DIR="$ROOT/lode/reports/public-mempool-recheck-$RUN_ID"
fi

CURL_BIN="${CURL_BIN:-curl}"
NODE_BIN="${NODE_BIN:-node}"
command -v "$CURL_BIN" >/dev/null || fail "curl is required"
command -v "$NODE_BIN" >/dev/null || fail "node is required"

mkdir -p "$OUT_DIR"

"$CURL_BIN" -fsS --max-time "$TIMEOUT" "$API_BASE/v1/status" \
  -o "$OUT_DIR/status.json"
"$CURL_BIN" -fsS --max-time "$TIMEOUT" "$API_BASE/v1/mempool?network=$NETWORK" \
  -o "$OUT_DIR/public-mempool.json"

"$NODE_BIN" - "$OUT_DIR/status.json" "$OUT_DIR/public-mempool.json" "$OUT_DIR/public-mempool-summary.json" \
  "$NETWORK" "$REQUIRE_ROWS" "$REQUIRE_BODY" "${MAX_AGE_SECONDS:-}" "$CAPTURE_AT" <<'NODE'
const fs = require("node:fs");

const [
  statusPath,
  mempoolPath,
  summaryPath,
  network,
  requireRowsRaw,
  requireBodyRaw,
  maxAgeSecondsRaw,
  captureAt,
] = process.argv.slice(2);

function fail(message) {
  console.error(`error: ${message}`);
  process.exit(1);
}

function readJson(path, label) {
  try {
    return JSON.parse(fs.readFileSync(path, "utf8"));
  } catch (error) {
    fail(`${label} did not contain valid JSON: ${error.message}`);
  }
}

function parseObservedAt(value, label) {
  if (typeof value !== "string" || value.trim() === "") {
    fail(`${label} must be a non-empty timestamp string`);
  }
  const trimmed = value.trim();
  const normalized = /[zZ]|[+-]\d\d:?\d\d$/.test(trimmed)
    ? trimmed
    : `${trimmed.replace(" ", "T")}Z`;
  const ms = Date.parse(normalized);
  if (!Number.isFinite(ms)) {
    fail(`${label} is not parseable as UTC time: ${JSON.stringify(value)}`);
  }
  return { raw: trimmed, ms };
}

function numberField(value, label) {
  const n = Number(value);
  if (!Number.isFinite(n) || n < 0) {
    fail(`${label} must be a non-negative number`);
  }
  return n;
}

function boolishBody(value) {
  return value === true || value === 1 || value === "1";
}

const status = readJson(statusPath, "status route");
if (typeof status !== "object" || status === null || Array.isArray(status)) {
  fail("status route must return an object");
}
const rows = readJson(mempoolPath, "mempool route");
if (!Array.isArray(rows)) {
  fail("mempool route must return an array");
}

const requireRows = requireRowsRaw === "1";
const requireBody = requireBodyRaw === "1";
const maxAgeSeconds = maxAgeSecondsRaw ? Number(maxAgeSecondsRaw) : undefined;
const capture = parseObservedAt(captureAt, "capture-at");
let bodyRows = 0;
let freshest;

rows.forEach((row, index) => {
  if (typeof row !== "object" || row === null || Array.isArray(row)) {
    fail(`mempool row ${index + 1} must be an object`);
  }
  if (typeof row.tx_id !== "string" || !/^[0-9a-fA-F]{64}$/.test(row.tx_id)) {
    fail(`mempool row ${index + 1} tx_id must be a 64-character hex string`);
  }
  parseObservedAt(row.first_seen, `mempool row ${index + 1} first_seen`);
  const lastSeen = parseObservedAt(row.last_seen, `mempool row ${index + 1} last_seen`);
  numberField(row.size_bytes ?? 0, `mempool row ${index + 1} size_bytes`);
  numberField(row.sensors ?? 0, `mempool row ${index + 1} sensors`);
  if (boolishBody(row.have_body)) {
    bodyRows += 1;
  }
  if (!freshest || lastSeen.ms > freshest.ms) {
    freshest = lastSeen;
  }
});

if (requireRows && rows.length === 0) {
  fail("mempool route returned zero rows but --require-rows was set");
}
if (requireBody && bodyRows === 0) {
  fail("mempool route returned no body-captured rows but --require-body was set");
}
let freshestAgeSeconds = null;
if (freshest) {
  freshestAgeSeconds = Math.floor((capture.ms - freshest.ms) / 1000);
  if (freshestAgeSeconds < 0) {
    fail(`freshest mempool row is in the future at capture time ${JSON.stringify(captureAt)}`);
  }
  if (maxAgeSeconds !== undefined && freshestAgeSeconds > maxAgeSeconds) {
    fail(`freshest mempool row age ${freshestAgeSeconds}s exceeds ${maxAgeSeconds}s`);
  }
}

const summary = {
  network,
  capture_at: capture.raw,
  row_count: rows.length,
  body_rows: bodyRows,
  id_only_rows: rows.length - bodyRows,
  freshest_last_seen: freshest?.raw ?? "",
  freshest_age_seconds: freshestAgeSeconds,
  status_worker_version: String(status.worker_version ?? ""),
  status_git_sha: String(status.git_sha ?? ""),
};
fs.writeFileSync(summaryPath, `${JSON.stringify(summary, null, 2)}\n`);
NODE

for artifact in \
  status.json \
  public-mempool.json \
  public-mempool-summary.json
do
  [ -s "$OUT_DIR/$artifact" ] || fail "expected non-empty artifact: $OUT_DIR/$artifact"
done

rows="$("$NODE_BIN" -e 'const fs = require("node:fs"); const j = JSON.parse(fs.readFileSync(process.argv[1], "utf8")); console.log(j.row_count);' "$OUT_DIR/public-mempool-summary.json")"
body_rows="$("$NODE_BIN" -e 'const fs = require("node:fs"); const j = JSON.parse(fs.readFileSync(process.argv[1], "utf8")); console.log(j.body_rows);' "$OUT_DIR/public-mempool-summary.json")"
echo "✓ public mempool recheck evidence: network=$NETWORK rows=$rows body_rows=$body_rows out_dir=$OUT_DIR"
