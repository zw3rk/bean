#!/usr/bin/env bash
# Audit public DEX pair labels for raw-id leaks after DEX reloads or Worker deploys.
set -euo pipefail

usage() {
  cat >&2 <<'EOF'
usage: scripts/dex-pair-label-audit.sh [options]

Options:
  --network=<net>              Network to audit (default: $NETWORK or mainnet)
  --api-base=<url>             Public API base (default: $PUBLIC_API_BASE or https://sentry-api.kalxas.com)
  --limit=<n>                  Rows to sample from /v1/dex/pools and /v1/dex/pairs (default: 200)
  --timeout=<seconds>          curl timeout per route (default: 30)
  --out=<file>                 Write JSON audit summary to this path
  --allow-empty                Permit both public DEX samples to be empty
  -h, --help                   Show this help

The audit rejects naked hex fragments, full raw asset ids/fingerprints, and known pool-NFT/CIP-67
prefixes as primary pair text. Explicit shortened raw fallbacks such as 000de14...7f05752b1 are
accepted and counted so operators can distinguish nameless assets from missing metadata.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

NETWORK="${NETWORK:-mainnet}"
API_BASE="${PUBLIC_API_BASE:-https://sentry-api.kalxas.com}"
LIMIT="${DEX_PAIR_LABEL_AUDIT_LIMIT:-200}"
TIMEOUT="${PUBLIC_API_TIMEOUT:-30}"
OUT_FILE=""
ALLOW_EMPTY=0

while [ "$#" -gt 0 ]; do
  case "$1" in
    --network=*) NETWORK="${1#--network=}" ;;
    --api-base=*) API_BASE="${1#--api-base=}" ;;
    --limit=*) LIMIT="${1#--limit=}" ;;
    --timeout=*) TIMEOUT="${1#--timeout=}" ;;
    --out=*) OUT_FILE="${1#--out=}" ;;
    --allow-empty) ALLOW_EMPTY=1 ;;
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
case "$LIMIT" in
  ""|*[!0-9]*) fail "limit must be a positive integer" ;;
  0) fail "limit must be positive" ;;
esac
case "$TIMEOUT" in
  ""|*[!0-9]*) fail "timeout must be a positive integer" ;;
  0) fail "timeout must be positive" ;;
esac

API_BASE="${API_BASE%/}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

command -v node >/dev/null || fail "node is required for DEX pair-label audit"

pools_url="${API_BASE}/v1/dex/pools?network=${NETWORK}&limit=${LIMIT}"
pairs_url="${API_BASE}/v1/dex/pairs?network=${NETWORK}&limit=${LIMIT}"

curl -fsS --max-time "$TIMEOUT" "$pools_url" -o "$TMP/dex-pools.json"
curl -fsS --max-time "$TIMEOUT" "$pairs_url" -o "$TMP/dex-pairs.json"

node - "$TMP/dex-pools.json" "$TMP/dex-pairs.json" "$NETWORK" "$ALLOW_EMPTY" "$OUT_FILE" <<'NODE'
const fs = require("node:fs");
const path = require("node:path");

const [poolsPath, pairsPath, network, allowEmptyRaw, outFile] = process.argv.slice(2);
const allowEmpty = allowEmptyRaw === "1";
const forbiddenPrefixes = ["000de140", "0014df10"];

function fail(message) {
  console.error(`error: ${message}`);
  process.exit(1);
}

function readRows(file, label) {
  let parsed;
  try {
    parsed = JSON.parse(fs.readFileSync(file, "utf8"));
  } catch (error) {
    fail(`${label} route did not return valid JSON: ${error.message}`);
  }
  if (!Array.isArray(parsed)) {
    fail(`${label} route returned ${typeof parsed}, expected array`);
  }
  return parsed;
}

function text(value) {
  return String(value ?? "").trim();
}

function lower(value) {
  return text(value).toLowerCase();
}

function splitPair(label) {
  return text(label)
    .split("/")
    .map((part) => part.trim())
    .filter(Boolean);
}

function isShortenedRawFallback(label) {
  const value = lower(label);
  return (
    /^[0-9a-f]{6,12}\.\.\.[0-9a-f]{6,12}$/.test(value) ||
    /^[0-9a-f]{6,12}…[0-9a-f]{6,12}$/.test(value) ||
    /^asset1[0-9a-z]{4,}\.\.\.[0-9a-z]{4,}$/.test(value) ||
    /^asset1[0-9a-z]{4,}…[0-9a-z]{4,}$/.test(value)
  );
}

function rawLabelReason(label) {
  const value = lower(label);
  if (!value) return "missing label";
  if (isShortenedRawFallback(value)) return "";
  const leakedPrefix = forbiddenPrefixes.find((prefix) => value.startsWith(prefix));
  if (leakedPrefix) return `naked pool-NFT/CIP-67 prefix ${leakedPrefix}`;
  if (/^asset1[0-9a-z]{20,}$/.test(value)) return "raw asset fingerprint";
  if (/^[0-9a-f]{40,}\.[0-9a-f]*$/.test(value)) return "full raw asset id";
  if (/^[0-9a-f]{32,}$/.test(value)) return "full raw hex id";
  if (/^[0-9a-f]{6,16}$/.test(value)) return "bare raw hex fragment";
  return "";
}

function auditSideLabel(row, source, rowIndex, field, errors, stats) {
  const label = text(row[field]);
  const reason = rawLabelReason(label);
  if (reason) {
    errors.push({ source, row: rowIndex, field, reason, label, pair_label: text(row.pair_label) });
    return;
  }
  stats.checked_labels++;
  if (isShortenedRawFallback(label)) {
    stats.shortened_raw_fallbacks++;
  } else {
    stats.decoded_labels++;
  }
}

function auditPairLabel(row, source, rowIndex, errors, stats) {
  const pair = text(row.pair_label);
  if (!pair) {
    errors.push({ source, row: rowIndex, field: "pair_label", reason: "missing pair_label", label: "" });
    return;
  }
  const parts = splitPair(pair);
  if (parts.length !== 2) {
    errors.push({ source, row: rowIndex, field: "pair_label", reason: "pair_label must have two sides", label: pair });
    return;
  }
  parts.forEach((part, partIndex) => {
    const reason = rawLabelReason(part);
    if (reason) {
      errors.push({
        source,
        row: rowIndex,
        field: `pair_label[${partIndex}]`,
        reason,
        label: part,
        pair_label: pair,
      });
      return;
    }
    stats.checked_labels++;
    if (isShortenedRawFallback(part)) {
      stats.shortened_raw_fallbacks++;
    } else {
      stats.decoded_labels++;
    }
  });
}

function auditRows(rows, source, errors, stats) {
  rows.forEach((row, index) => {
    stats.rows_checked++;
    auditPairLabel(row, source, index, errors, stats);
    if ("asset_a_label" in row) auditSideLabel(row, source, index, "asset_a_label", errors, stats);
    if ("asset_b_label" in row) auditSideLabel(row, source, index, "asset_b_label", errors, stats);
  });
}

const pools = readRows(poolsPath, "DEX pools");
const pairs = readRows(pairsPath, "DEX pairs");
if (!allowEmpty && pools.length + pairs.length === 0) {
  fail(`public DEX pool/pair routes are empty for ${network}`);
}

const stats = {
  network,
  pools_rows: pools.length,
  pairs_rows: pairs.length,
  rows_checked: 0,
  checked_labels: 0,
  decoded_labels: 0,
  shortened_raw_fallbacks: 0,
  errors: [],
};

auditRows(pools, "dex_pools", stats.errors, stats);
auditRows(pairs, "dex_pairs", stats.errors, stats);
stats.status = stats.errors.length === 0 ? "ok" : "failed";

if (outFile) {
  fs.mkdirSync(path.dirname(outFile), { recursive: true });
  fs.writeFileSync(outFile, `${JSON.stringify(stats, null, 2)}\n`);
}

if (stats.errors.length > 0) {
  for (const error of stats.errors.slice(0, 10)) {
    console.error(
      `error: ${error.source} row ${error.row} ${error.field} ${error.reason}: ${JSON.stringify(error.label)}`,
    );
  }
  if (stats.errors.length > 10) {
    console.error(`error: plus ${stats.errors.length - 10} more DEX label audit error(s)`);
  }
  process.exit(1);
}

console.log(
  `✓ DEX pair-label audit: network=${network} pools=${stats.pools_rows} pairs=${stats.pairs_rows} ` +
    `labels=${stats.checked_labels} shortened_raw_fallbacks=${stats.shortened_raw_fallbacks}`,
);
NODE
