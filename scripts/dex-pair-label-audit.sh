#!/usr/bin/env bash
# Audit public DEX pair labels for raw-id leaks after DEX reloads or Worker deploys.
set -euo pipefail

usage() {
  cat >&2 <<'EOF'
usage: scripts/dex-pair-label-audit.sh [options]

Options:
  --network=<net>              Network to audit (default: $NETWORK or mainnet)
  --api-base=<url>             Public API base (default: $PUBLIC_API_BASE or https://sentry-api.kalxas.com)
  --limit=<n>                  Rows to sample from /v1/dex/pools, /v1/dex/pairs, /v1/dex/volume,
                               and /v1/dex/orderbook/fills (default: 200)
  --trade-pair-limit=<n>       Candidate pairs to query from /v1/dex/trades (default: 20)
  --trade-limit=<n>            Rows to fetch per candidate pair from /v1/dex/trades (default: 100)
  --timeout=<seconds>          curl timeout per route (default: 30)
  --out=<file>                 Write JSON audit summary to this path
  --require-dex=<DEX>          Require at least one pool/trade sample for this DEX; repeatable
  --allow-empty                Permit both public DEX samples to be empty
  --allow-empty-trades         Permit candidate pairs to return no public trade rows
  -h, --help                   Show this help

The audit rejects naked hex fragments, full raw asset ids/fingerprints, and known pool-NFT/CIP-67
prefixes as primary pair text across public pools, pairs, volume, order-book fills, and sampled
trades. Explicit shortened raw fallbacks such as 000de14...7f05752b1 are accepted and counted so
operators can distinguish nameless assets from missing metadata.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

NETWORK="${NETWORK:-mainnet}"
API_BASE="${PUBLIC_API_BASE:-https://sentry-api.kalxas.com}"
LIMIT="${DEX_PAIR_LABEL_AUDIT_LIMIT:-200}"
TRADE_PAIR_LIMIT="${DEX_PAIR_LABEL_AUDIT_TRADE_PAIR_LIMIT:-20}"
TRADE_LIMIT="${DEX_PAIR_LABEL_AUDIT_TRADE_LIMIT:-100}"
TIMEOUT="${PUBLIC_API_TIMEOUT:-30}"
OUT_FILE=""
ALLOW_EMPTY=0
ALLOW_EMPTY_TRADES=0
REQUIRED_DEXES=()

while [ "$#" -gt 0 ]; do
  case "$1" in
    --network=*) NETWORK="${1#--network=}" ;;
    --api-base=*) API_BASE="${1#--api-base=}" ;;
    --limit=*) LIMIT="${1#--limit=}" ;;
    --trade-pair-limit=*) TRADE_PAIR_LIMIT="${1#--trade-pair-limit=}" ;;
    --trade-limit=*) TRADE_LIMIT="${1#--trade-limit=}" ;;
    --timeout=*) TIMEOUT="${1#--timeout=}" ;;
    --out=*) OUT_FILE="${1#--out=}" ;;
    --require-dex=*) REQUIRED_DEXES+=("${1#--require-dex=}") ;;
    --allow-empty) ALLOW_EMPTY=1 ;;
    --allow-empty-trades) ALLOW_EMPTY_TRADES=1 ;;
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
case "$TRADE_PAIR_LIMIT" in
  ""|*[!0-9]*) fail "trade pair limit must be a positive integer" ;;
  0) fail "trade pair limit must be positive" ;;
esac
case "$TRADE_LIMIT" in
  ""|*[!0-9]*) fail "trade limit must be a positive integer" ;;
  0) fail "trade limit must be positive" ;;
esac
case "$TIMEOUT" in
  ""|*[!0-9]*) fail "timeout must be a positive integer" ;;
  0) fail "timeout must be positive" ;;
esac
for dex in "${REQUIRED_DEXES[@]}"; do
  case "$dex" in
    ""|*[!A-Z0-9_:-]*) fail "required DEX names must contain only uppercase letters, digits, underscores, colons, or hyphens" ;;
  esac
done

API_BASE="${API_BASE%/}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

command -v node >/dev/null || fail "node is required for DEX pair-label audit"

pools_url="${API_BASE}/v1/dex/pools?network=${NETWORK}&limit=${LIMIT}"
pairs_url="${API_BASE}/v1/dex/pairs?network=${NETWORK}&limit=${LIMIT}"
volume_url="${API_BASE}/v1/dex/volume?network=${NETWORK}&limit=${LIMIT}"
orderbook_fills_url="${API_BASE}/v1/dex/orderbook/fills?network=${NETWORK}&limit=${LIMIT}"

curl -fsS --max-time "$TIMEOUT" "$pools_url" -o "$TMP/dex-pools.json"
curl -fsS --max-time "$TIMEOUT" "$pairs_url" -o "$TMP/dex-pairs.json"
curl -fsS --max-time "$TIMEOUT" "$volume_url" -o "$TMP/dex-volume.json"
curl -fsS --max-time "$TIMEOUT" "$orderbook_fills_url" -o "$TMP/dex-orderbook-fills.json"
export PUBLIC_AUDIT_TMP="$TMP"

required_dexes_csv=""
if [ "${#REQUIRED_DEXES[@]}" -gt 0 ]; then
  required_dexes_csv="$(IFS=,; printf '%s' "${REQUIRED_DEXES[*]}")"
fi

node - "$TMP/dex-pools.json" "$TMP/dex-pairs.json" "$TMP/dex-volume.json" "$TMP/dex-orderbook-fills.json" "$NETWORK" "$LIMIT" "$ALLOW_EMPTY" "$ALLOW_EMPTY_TRADES" "$OUT_FILE" "$API_BASE" "$TIMEOUT" "$TRADE_PAIR_LIMIT" "$TRADE_LIMIT" "$required_dexes_csv" <<'NODE'
const childProcess = require("node:child_process");
const fs = require("node:fs");
const path = require("node:path");

const [
  poolsPath,
  pairsPath,
  volumePath,
  orderbookFillsPath,
  network,
  sampleLimitRaw,
  allowEmptyRaw,
  allowEmptyTradesRaw,
  outFile,
  apiBase,
  timeout,
  tradePairLimitRaw,
  tradeLimitRaw,
  requiredDexesRaw,
] = process.argv.slice(2);
const sampleLimit = Number(sampleLimitRaw);
const allowEmpty = allowEmptyRaw === "1";
const allowEmptyTrades = allowEmptyTradesRaw === "1";
const tradePairLimit = Number(tradePairLimitRaw);
const tradeLimit = Number(tradeLimitRaw);
const requiredDexes = requiredDexesRaw ? requiredDexesRaw.split(",").filter(Boolean) : [];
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

function routeUrl(pathname, params) {
  const query = Object.entries(params)
    .filter(([, value]) => value !== undefined && value !== "")
    .map(([key, value]) => `${encodeURIComponent(key)}=${encodeURIComponent(String(value))}`)
    .join("&");
  return `${apiBase}${pathname}?${query}`;
}

function fetchRows(url, label, fileTag) {
  const safeTag = fileTag.replace(/[^A-Za-z0-9_.-]/g, "_");
  const scratchDir = process.env.PUBLIC_AUDIT_TMP || process.env.TMPDIR || "/tmp";
  const out = path.join(scratchDir, `dex-pair-label-audit-${process.pid}-${safeTag}.json`);
  const result = childProcess.spawnSync("curl", ["-fsS", "--max-time", timeout, url, "-o", out], {
    stdio: "pipe",
    encoding: "utf8",
  });
  if (result.status !== 0) {
    fail(`${label} route failed: ${result.stderr || `curl exited ${result.status}`}`);
  }
  try {
    return readRows(out, label);
  } finally {
    try {
      fs.unlinkSync(out);
    } catch {
      // Best effort cleanup only.
    }
  }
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

function sideKey(value) {
  const raw = lower(value);
  return raw === "lovelace" ? "ada" : raw;
}

function pairKeyFromAssets(row) {
  const a = sideKey(row?.asset_a);
  const b = sideKey(row?.asset_b);
  if (!a || !b) return "";
  return a <= b ? `${a}|${b}` : `${b}|${a}`;
}

function candidatePairKey(row) {
  const pair = lower(row?.pair);
  if (/^[0-9a-f.|]+$/.test(pair)) return pair;
  return pairKeyFromAssets(row);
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
  if (
    (value.includes("...") || value.includes("…")) &&
    (/^[0-9a-f]*((\.\.\.)|…)[0-9a-f]*$/.test(value) ||
      /^asset1[0-9a-z]*((\.\.\.)|…)[0-9a-z]*$/.test(value))
  ) {
    return "malformed shortened raw fallback";
  }
  const leakedPrefix = forbiddenPrefixes.find((prefix) => value.startsWith(prefix));
  if (leakedPrefix) return `naked pool-NFT/CIP-67 prefix ${leakedPrefix}`;
  if (/^asset1[0-9a-z]{20,}$/.test(value)) return "raw asset fingerprint";
  if (/^[0-9a-f]{40,}\.[0-9a-f]*$/.test(value)) return "full raw asset id";
  if (/^[0-9a-f]{32,}$/.test(value)) return "full raw hex id";
  if (/^[0-9a-f]{6,31}$/.test(value)) return "bare raw hex fragment";
  return "";
}

function recordDexSample(row, stats) {
  const dex = text(row.dex);
  if (!dex) return;
  stats.dex_samples[dex] = (stats.dex_samples[dex] ?? 0) + 1;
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

function auditPairSideConsistency(row, source, rowIndex, errors) {
  const hasPoolSides = "asset_a_label" in row && "asset_b_label" in row;
  const hasFlowSides = "asset_in_label" in row && "asset_out_label" in row;
  if (!hasPoolSides && !hasFlowSides) return;
  const pair = text(row.pair_label);
  const sideA = hasPoolSides ? text(row.asset_a_label) : text(row.asset_in_label);
  const sideB = hasPoolSides ? text(row.asset_b_label) : text(row.asset_out_label);
  if (!pair || !sideA || !sideB) return;
  const parts = splitPair(pair);
  if (parts.length !== 2) return;
  const pairSides = parts.map((part) => part.toLowerCase()).sort();
  const decodedSides = [sideA.toLowerCase(), sideB.toLowerCase()].sort();
  if (pairSides[0] !== decodedSides[0] || pairSides[1] !== decodedSides[1]) {
    errors.push({
      source,
      row: rowIndex,
      field: "pair_label",
      reason: "pair_label sides differ from decoded side labels",
      label: pair,
      expected: `${sideA}/${sideB}`,
    });
  }
}

function auditRows(rows, source, errors, stats) {
  rows.forEach((row, index) => {
    stats.rows_checked++;
    if ("network" in row && text(row.network) !== network) {
      errors.push({
        source,
        row: index,
        field: "network",
        reason: "row network differs from requested network",
        label: text(row.network),
        expected: network,
      });
    }
    recordDexSample(row, stats);
    auditPairLabel(row, source, index, errors, stats);
    auditPairSideConsistency(row, source, index, errors);
    if ("asset_a_label" in row) auditSideLabel(row, source, index, "asset_a_label", errors, stats);
    if ("asset_b_label" in row) auditSideLabel(row, source, index, "asset_b_label", errors, stats);
    if ("asset_in_label" in row) auditSideLabel(row, source, index, "asset_in_label", errors, stats);
    if ("asset_out_label" in row) auditSideLabel(row, source, index, "asset_out_label", errors, stats);
  });
}

const pools = readRows(poolsPath, "DEX pools");
const pairs = readRows(pairsPath, "DEX pairs");
const volume = readRows(volumePath, "DEX volume");
const orderbookFills = readRows(orderbookFillsPath, "DEX orderbook fills");
if (!allowEmpty && pools.length + pairs.length + volume.length + orderbookFills.length === 0) {
  fail(`public DEX pool/pair/volume/orderbook routes are empty for ${network}`);
}

function fetchTrades(pair, index, dex = "") {
  const url = routeUrl("/v1/dex/trades", { network, pair, dex, limit: tradeLimit });
  const label = dex ? `DEX trades for ${dex} pair ${pair}` : `DEX trades for pair ${pair}`;
  return fetchRows(url, label, `trades-${dex || "all"}-${index}`);
}

const stats = {
  network,
  pools_rows: pools.length,
  pairs_rows: pairs.length,
  volume_rows: volume.length,
  orderbook_fill_rows: orderbookFills.length,
  trade_pairs_queried: 0,
  trade_rows: 0,
  rows_checked: 0,
  checked_labels: 0,
  decoded_labels: 0,
  shortened_raw_fallbacks: 0,
  dex_samples: {},
  required_dex_samples: {},
  errors: [],
};

auditRows(pools, "dex_pools", stats.errors, stats);
auditRows(pairs, "dex_pairs", stats.errors, stats);
auditRows(volume, "dex_volume", stats.errors, stats);
auditRows(orderbookFills, "dex_orderbook_fills", stats.errors, stats);

const candidatePairs = [];
for (const row of [...pairs, ...pools, ...volume]) {
  const pair = candidatePairKey(row);
  if (pair && !candidatePairs.includes(pair)) {
    candidatePairs.push(pair);
  }
}
let globalTradeRows = 0;
for (const [index, pair] of candidatePairs.slice(0, tradePairLimit).entries()) {
  const rows = fetchTrades(pair, index);
  stats.trade_pairs_queried++;
  stats.trade_rows += rows.length;
  globalTradeRows += rows.length;
  auditRows(rows, "dex_trades", stats.errors, stats);
}

for (const dex of requiredDexes) {
  let filteredSampleCount = 0;
  const filteredPools = fetchRows(
    routeUrl("/v1/dex/pools", { network, dex, limit: sampleLimit }),
    `DEX pools for ${dex}`,
    `pools-${dex}`,
  );
  const filteredPairs = fetchRows(
    routeUrl("/v1/dex/pairs", { network, dex, limit: sampleLimit }),
    `DEX pairs for ${dex}`,
    `pairs-${dex}`,
  );
  const filteredVolume = fetchRows(
    routeUrl("/v1/dex/volume", { network, dex, limit: sampleLimit }),
    `DEX volume for ${dex}`,
    `volume-${dex}`,
  );
  const filteredOrderbookFills = fetchRows(
    routeUrl("/v1/dex/orderbook/fills", { network, dex, limit: sampleLimit }),
    `DEX orderbook fills for ${dex}`,
    `orderbook-fills-${dex}`,
  );
  auditRows(filteredPools, `dex_pools:${dex}`, stats.errors, stats);
  auditRows(filteredPairs, `dex_pairs:${dex}`, stats.errors, stats);
  auditRows(filteredVolume, `dex_volume:${dex}`, stats.errors, stats);
  auditRows(filteredOrderbookFills, `dex_orderbook_fills:${dex}`, stats.errors, stats);
  filteredSampleCount += filteredPools.filter((row) => text(row.dex) === dex).length;
  filteredSampleCount += filteredPairs.filter((row) => text(row.dex) === dex).length;
  filteredSampleCount += filteredVolume.filter((row) => text(row.dex) === dex).length;
  filteredSampleCount += filteredOrderbookFills.filter((row) => text(row.dex) === dex).length;

  const filteredCandidatePairs = [];
  for (const row of [...filteredPairs, ...filteredPools, ...filteredVolume]) {
    const pair = candidatePairKey(row);
    if (pair && !filteredCandidatePairs.includes(pair)) {
      filteredCandidatePairs.push(pair);
    }
  }
  for (const [index, pair] of filteredCandidatePairs.slice(0, tradePairLimit).entries()) {
    const rows = fetchTrades(pair, `${dex}-${index}`, dex);
    stats.trade_pairs_queried++;
    stats.trade_rows += rows.length;
    auditRows(rows, `dex_trades:${dex}`, stats.errors, stats);
    filteredSampleCount += rows.filter((row) => text(row.dex) === dex).length;
  }
  stats.required_dex_samples[dex] = filteredSampleCount;
}
if (!allowEmptyTrades && candidatePairs.length > 0 && globalTradeRows === 0) {
  stats.errors.push({
    source: "dex_trades",
    row: -1,
    field: "rows",
    reason: "no trades returned for candidate pairs",
    label: candidatePairs.slice(0, tradePairLimit).join(","),
  });
}
for (const dex of requiredDexes) {
  if (!stats.required_dex_samples[dex]) {
    stats.errors.push({
      source: "dex_samples",
      row: -1,
      field: "dex",
      reason: "required DEX filtered sample missing",
      label: dex,
    });
  }
}
stats.status = stats.errors.length === 0 ? "ok" : "failed";

if (outFile) {
  fs.mkdirSync(path.dirname(outFile), { recursive: true });
  fs.writeFileSync(outFile, `${JSON.stringify(stats, null, 2)}\n`);
}

if (stats.errors.length > 0) {
  for (const error of stats.errors.slice(0, 10)) {
    const expected = error.expected ? ` expected ${JSON.stringify(error.expected)}` : "";
    console.error(
      `error: ${error.source} row ${error.row} ${error.field} ${error.reason}: ${JSON.stringify(error.label)}${expected}`,
    );
  }
  if (stats.errors.length > 10) {
    console.error(`error: plus ${stats.errors.length - 10} more DEX label audit error(s)`);
  }
  process.exit(1);
}

console.log(
  `✓ DEX pair-label audit: network=${network} pools=${stats.pools_rows} pairs=${stats.pairs_rows} ` +
    `volume=${stats.volume_rows} orderbook_fills=${stats.orderbook_fill_rows} ` +
    `trades=${stats.trade_rows} labels=${stats.checked_labels} ` +
    `shortened_raw_fallbacks=${stats.shortened_raw_fallbacks}`,
);
NODE
