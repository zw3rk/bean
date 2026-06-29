#!/usr/bin/env bash
# Audit public CNT labels for raw-id leaks after CNT reloads or Worker deploys.
set -euo pipefail

usage() {
  cat >&2 <<'EOF'
usage: scripts/cnt-label-audit.sh [options]

Options:
  --network=<net>                    Network to audit (default: $NETWORK or mainnet)
  --api-base=<url>                   Public API base (default: $PUBLIC_API_BASE or https://sentry-api.kalxas.com)
  --limit=<n>                        Rows to sample from /v1/cnt/tokens (default: 100)
  --detail-limit=<n>                 Rows to re-fetch through /v1/cnt/token (default: 25)
  --timeout=<seconds>                curl timeout per route (default: 30)
  --out=<file>                       Write JSON audit summary to this path
  --require-fingerprint=<fp>:<label> Require a fingerprint row with this primary label; repeatable
  --require-mainnet-samples          Require the known mainnet HOSKY sample
  --no-mainnet-samples               Do not require the known mainnet HOSKY sample
  --allow-empty                      Permit the public CNT sample to be empty
  --allow-no-registry                Permit zero registry-enriched rows
  -h, --help                         Show this help

The audit rejects raw fingerprints, full asset ids, and bare hex fragments as primary CNT labels when
registry metadata, printable asset-name bytes, or shortened raw fallbacks should be used. It also
checks sampled /v1/cnt/token detail rows so the leaderboard and entity route stay consistent.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

NETWORK="${NETWORK:-mainnet}"
API_BASE="${PUBLIC_API_BASE:-https://sentry-api.kalxas.com}"
LIMIT="${CNT_LABEL_AUDIT_LIMIT:-100}"
DETAIL_LIMIT="${CNT_LABEL_AUDIT_DETAIL_LIMIT:-25}"
TIMEOUT="${PUBLIC_API_TIMEOUT:-30}"
OUT_FILE=""
ALLOW_EMPTY=0
ALLOW_NO_REGISTRY=0
REQUIRE_MAINNET_SAMPLES="auto"
REQUIRED_FINGERPRINTS=()

while [ "$#" -gt 0 ]; do
  case "$1" in
    --network=*) NETWORK="${1#--network=}" ;;
    --api-base=*) API_BASE="${1#--api-base=}" ;;
    --limit=*) LIMIT="${1#--limit=}" ;;
    --detail-limit=*) DETAIL_LIMIT="${1#--detail-limit=}" ;;
    --timeout=*) TIMEOUT="${1#--timeout=}" ;;
    --out=*) OUT_FILE="${1#--out=}" ;;
    --require-fingerprint=*) REQUIRED_FINGERPRINTS+=("${1#--require-fingerprint=}") ;;
    --require-mainnet-samples) REQUIRE_MAINNET_SAMPLES=1 ;;
    --no-mainnet-samples) REQUIRE_MAINNET_SAMPLES=0 ;;
    --allow-empty) ALLOW_EMPTY=1 ;;
    --allow-no-registry) ALLOW_NO_REGISTRY=1 ;;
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
case "$DETAIL_LIMIT" in
  ""|*[!0-9]*) fail "detail limit must be a non-negative integer" ;;
esac
case "$TIMEOUT" in
  ""|*[!0-9]*) fail "timeout must be a positive integer" ;;
  0) fail "timeout must be positive" ;;
esac
for required in "${REQUIRED_FINGERPRINTS[@]}"; do
  case "$required" in
    *:*)
      fingerprint="${required%%:*}"
      label="${required#*:}"
      case "$fingerprint" in
        asset1[0-9a-z]*) ;;
        *) fail "required fingerprint must start with asset1: $required" ;;
      esac
      [ -n "$label" ] || fail "required fingerprint label must not be empty: $required"
      ;;
    *) fail "required fingerprint must use <fingerprint>:<label>: $required" ;;
  esac
done

if [ "$REQUIRE_MAINNET_SAMPLES" = "auto" ]; then
  if [ "$NETWORK" = "mainnet" ]; then
    REQUIRE_MAINNET_SAMPLES=1
  else
    REQUIRE_MAINNET_SAMPLES=0
  fi
fi
if [ "$REQUIRE_MAINNET_SAMPLES" = "1" ]; then
  REQUIRED_FINGERPRINTS+=("asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9:HOSKY")
fi

API_BASE="${API_BASE%/}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

command -v node >/dev/null || fail "node is required for CNT label audit"
command -v curl >/dev/null || fail "curl is required for CNT label audit"

tokens_url="${API_BASE}/v1/cnt/tokens?network=${NETWORK}&limit=${LIMIT}"
curl -fsS --max-time "$TIMEOUT" "$tokens_url" -o "$TMP/cnt-tokens.json"
export PUBLIC_AUDIT_TMP="$TMP"

required_fingerprints_csv=""
if [ "${#REQUIRED_FINGERPRINTS[@]}" -gt 0 ]; then
  required_fingerprints_csv="$(IFS=,; printf '%s' "${REQUIRED_FINGERPRINTS[*]}")"
fi

node - "$TMP/cnt-tokens.json" "$NETWORK" "$ALLOW_EMPTY" "$ALLOW_NO_REGISTRY" "$OUT_FILE" "$API_BASE" "$TIMEOUT" "$DETAIL_LIMIT" "$required_fingerprints_csv" <<'NODE'
const childProcess = require("node:child_process");
const fs = require("node:fs");
const path = require("node:path");

const [
  tokensPath,
  network,
  allowEmptyRaw,
  allowNoRegistryRaw,
  outFile,
  apiBase,
  timeout,
  detailLimitRaw,
  requiredFingerprintsRaw,
] = process.argv.slice(2);
const allowEmpty = allowEmptyRaw === "1";
const allowNoRegistry = allowNoRegistryRaw === "1";
const detailLimit = Number(detailLimitRaw);
const requiredFingerprints = requiredFingerprintsRaw
  ? requiredFingerprintsRaw.split(",").filter(Boolean).map((entry) => {
      const separator = entry.indexOf(":");
      return { fingerprint: entry.slice(0, separator), label: entry.slice(separator + 1) };
    })
  : [];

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
    fail(`${label} route returned ${Array.isArray(parsed) ? "array" : typeof parsed}, expected array`);
  }
  return parsed;
}

function text(value) {
  return String(value ?? "").trim();
}

function lower(value) {
  return text(value).toLowerCase();
}

function integerString(value) {
  const raw = text(value);
  return /^[0-9]+$/.test(raw) ? raw.replace(/^0+(?=\d)/, "") : "";
}

function groupDigits(raw) {
  return raw.replace(/\B(?=(\d{3})+(?!\d))/g, ",");
}

function decimalString(raw, decimals) {
  const padded = raw.padStart(decimals + 1, "0");
  const whole = padded.slice(0, -decimals);
  const frac = padded.slice(-decimals);
  return `${groupDigits(whole)}.${frac}`;
}

function supplyEvidence(row) {
  const raw = integerString(row?.supply);
  if (!raw) {
    return { raw: text(row?.supply), raw_display: text(row?.supply), adjusted: "", display: text(row?.supply) };
  }
  const decimals = Number(row?.decimals ?? 0);
  const rawDisplay = groupDigits(raw);
  if (!Number.isInteger(decimals) || decimals <= 0) {
    return { raw, raw_display: rawDisplay, adjusted: "", display: rawDisplay };
  }
  const adjusted = decimalString(raw, decimals);
  return { raw, raw_display: rawDisplay, adjusted, display: `${adjusted} (raw ${rawDisplay})` };
}

function asciiAssetNameFromHex(hex) {
  const raw = lower(hex);
  if (!raw || raw.length % 2 !== 0 || !/^[0-9a-f]+$/.test(raw)) return "";
  const bytes = raw.match(/../g).map((part) => Number.parseInt(part, 16));
  if (bytes.length >= 4) {
    const cip67Label = bytes.slice(0, 4);
    const isCip67Prefix =
      cip67Label[0] === 0x00 &&
      (cip67Label[1] === 0x0d || cip67Label[1] === 0x14) &&
      cip67Label.every((byte) => Number.isInteger(byte));
    if (isCip67Prefix) {
      bytes.splice(0, 4);
    }
  }
  if (bytes.length === 0) return "";
  if (!bytes.every((byte) => byte >= 0x20 && byte <= 0x7e)) return "";
  return String.fromCharCode(...bytes);
}

function hasRegistryMetadata(row) {
  return Boolean(text(row?.ticker) || text(row?.name) || Number(row?.decimals ?? 0) !== 0);
}

function betterLabel(row) {
  return (
    text(row?.ticker) ||
    text(row?.name) ||
    text(row?.asset_name_label) ||
    asciiAssetNameFromHex(row?.asset_name)
  );
}

function shortHash(value, prefix = 7, suffix = 6) {
  const raw = text(value);
  if (raw.length <= prefix + suffix + 3) return raw;
  return `${raw.slice(0, prefix)}...${raw.slice(-suffix)}`;
}

function expectedLabel(row) {
  return betterLabel(row) || shortHash(row?.fingerprint || row?.policy_id || "?", 7, 6);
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

function rawLabelReason(row, label) {
  const value = lower(label);
  if (!value) return "missing label";
  if (isShortenedRawFallback(value)) return "";
  const fingerprint = lower(row?.fingerprint);
  const policy = lower(row?.policy_id);
  const assetName = lower(row?.asset_name);
  const assetId = policy && assetName !== "" ? `${policy}.${assetName}` : "";
  if (fingerprint && value === fingerprint) return "raw asset fingerprint";
  if (assetId && value === assetId) return "full raw asset id";
  if (policy && value === policy) return "raw policy id";
  if (/^asset1[0-9a-z]{20,}$/.test(value)) return "raw asset fingerprint";
  if (/^[0-9a-f]{40,}\.[0-9a-f]*$/.test(value)) return "full raw asset id";
  if (/^[0-9a-f]{32,}$/.test(value)) return "full raw hex id";
  if (/^[0-9a-f]{6,31}$/.test(value)) return "bare raw hex fragment";
  return "";
}

function auditRow(row, source, rowIndex, errors, stats) {
  stats.rows_checked++;
  if ("network" in row && text(row?.network) !== network) {
    errors.push({
      source,
      row: rowIndex,
      field: "network",
      reason: "row network differs from requested network",
      label: text(row?.network),
      expected: network,
    });
  }
  const policy = lower(row?.policy_id);
  const assetName = lower(row?.asset_name);
  const fingerprint = lower(row?.fingerprint);
  const holderCount = text(row?.holder_count);
  const firstMintSlot = text(row?.first_mint_slot);
  const decimals = Number(row?.decimals ?? 0);
  if (!/^[0-9a-f]{56}$/.test(policy)) {
    errors.push({
      source,
      row: rowIndex,
      field: "policy_id",
      reason: "policy_id must be 56 hex characters",
      label: text(row?.policy_id),
    });
  }
  if (!/^[0-9a-f]*$/.test(assetName) || assetName.length % 2 !== 0) {
    errors.push({
      source,
      row: rowIndex,
      field: "asset_name",
      reason: "asset_name must be even-length hex",
      label: text(row?.asset_name),
    });
  }
  if (!/^asset1[0-9a-z]+$/.test(fingerprint)) {
    errors.push({
      source,
      row: rowIndex,
      field: "fingerprint",
      reason: "fingerprint must be an asset1 id",
      label: text(row?.fingerprint),
    });
  }
  if (!integerString(row?.supply)) {
    errors.push({ source, row: rowIndex, field: "supply", reason: "supply must be an integer string" });
  }
  if (!holderCount) {
    errors.push({
      source,
      row: rowIndex,
      field: "holder_count",
      reason: "holder_count is required",
    });
  } else if (!/^[0-9]+$/.test(holderCount)) {
    errors.push({
      source,
      row: rowIndex,
      field: "holder_count",
      reason: "holder_count must be an integer",
      label: holderCount,
    });
  }
  if (!firstMintSlot) {
    errors.push({
      source,
      row: rowIndex,
      field: "first_mint_slot",
      reason: "first_mint_slot is required",
    });
  } else if (!/^[0-9]+$/.test(firstMintSlot)) {
    errors.push({
      source,
      row: rowIndex,
      field: "first_mint_slot",
      reason: "first_mint_slot must be an integer",
      label: firstMintSlot,
    });
  }
  if (!Number.isInteger(decimals) || decimals < 0) {
    errors.push({
      source,
      row: rowIndex,
      field: "decimals",
      reason: "decimals must be a non-negative integer",
      label: text(row?.decimals),
    });
  }
  if (hasRegistryMetadata(row)) stats.registry_rows++;
  if (betterLabel(row)) stats.rows_with_better_label++;

  const label = text(row?.label);
  const reason = rawLabelReason(row, label);
  if (reason) {
    errors.push({ source, row: rowIndex, field: "label", reason, label, fingerprint: text(row?.fingerprint) });
    return;
  }
  if (isShortenedRawFallback(label)) {
    stats.shortened_raw_fallbacks++;
  } else {
    stats.decoded_labels++;
  }

  const expected = expectedLabel(row);
  if (betterLabel(row) && label !== expected) {
    errors.push({
      source,
      row: rowIndex,
      field: "label",
      reason: "label does not follow ticker/name/printable-name priority",
      label,
      expected,
      fingerprint: text(row?.fingerprint),
    });
  }

  const supply = supplyEvidence(row);
  if (supply.adjusted) {
    stats.decimal_adjusted_supply_rows++;
  }
  if (stats.examples.length < 5) {
    stats.examples.push({
      source,
      fingerprint: text(row?.fingerprint),
      label,
      ticker: text(row?.ticker),
      name: text(row?.name),
      decimals: row?.decimals ?? 0,
      supply: supply.raw,
      supply_display: supply.display,
    });
  }
}

function validPolicyAndName(row) {
  return /^[0-9a-f]{56}$/.test(lower(row?.policy_id)) && /^[0-9a-f]*$/.test(lower(row?.asset_name));
}

function tokenIdentity(row) {
  const fingerprint = lower(row?.fingerprint);
  if (fingerprint) return fingerprint;
  const policy = lower(row?.policy_id);
  const assetName = lower(row?.asset_name);
  if (policy) return `${policy}.${assetName}`;
  return "";
}

function auditDuplicateTokenIdentities(rows, source, errors) {
  const seen = new Map();
  rows.forEach((row, index) => {
    const identity = tokenIdentity(row);
    if (!identity) return;
    if (seen.has(identity)) {
      errors.push({
        source,
        row: index,
        field: "fingerprint",
        reason: "duplicate token identity in route sample",
        label: identity,
        expected: `first seen at row ${seen.get(identity)}`,
      });
      return;
    }
    seen.set(identity, index);
  });
}

function fetchDetail(row, index) {
  const policy = lower(row?.policy_id);
  const name = lower(row?.asset_name);
  const url =
    `${apiBase}/v1/cnt/token?network=${encodeURIComponent(network)}` +
    `&policy=${encodeURIComponent(policy)}&name=${encodeURIComponent(name)}`;
  const scratchDir = process.env.PUBLIC_AUDIT_TMP || process.env.TMPDIR || "/tmp";
  const out = path.join(scratchDir, `cnt-label-audit-detail-${process.pid}-${index}.json`);
  const result = childProcess.spawnSync("curl", ["-fsS", "--max-time", timeout, url, "-o", out], {
    stdio: "pipe",
    encoding: "utf8",
  });
  if (result.status !== 0) {
    fail(`CNT detail route failed for ${policy}.${name}: ${result.stderr || `curl exited ${result.status}`}`);
  }
  try {
    return readRows(out, `CNT detail ${policy}.${name}`);
  } finally {
    try {
      fs.unlinkSync(out);
    } catch {
      // Best effort cleanup only.
    }
  }
}

function compareDetailRow(summaryRow, detailRow, rowIndex, errors) {
  for (const field of [
    "policy_id",
    "asset_name",
    "fingerprint",
    "supply",
    "holder_count",
    "first_mint_slot",
    "ticker",
    "name",
    "asset_name_label",
    "label",
  ]) {
    if (text(summaryRow?.[field]) !== text(detailRow?.[field])) {
      errors.push({
        source: "cnt_token",
        row: rowIndex,
        field,
        reason: "detail route differs from leaderboard row",
        label: text(detailRow?.[field]),
        expected: text(summaryRow?.[field]),
      });
    }
  }
  if (Number(summaryRow?.decimals ?? 0) !== Number(detailRow?.decimals ?? 0)) {
    errors.push({
      source: "cnt_token",
      row: rowIndex,
      field: "decimals",
      reason: "detail route differs from leaderboard row",
      label: text(detailRow?.decimals),
      expected: text(summaryRow?.decimals),
    });
  }
}

const tokens = readRows(tokensPath, "CNT tokens");
const stats = {
  network,
  token_rows: tokens.length,
  detail_rows: 0,
  detail_queries: 0,
  rows_checked: 0,
  registry_rows: 0,
  rows_with_better_label: 0,
  decoded_labels: 0,
  shortened_raw_fallbacks: 0,
  decimal_adjusted_supply_rows: 0,
  required_fingerprints: [],
  examples: [],
  errors: [],
};

if (!allowEmpty && tokens.length === 0) {
  stats.errors.push({ source: "cnt_tokens", row: -1, field: "rows", reason: "public CNT tokens route is empty" });
}

tokens.forEach((row, index) => auditRow(row, "cnt_tokens", index, stats.errors, stats));
auditDuplicateTokenIdentities(tokens, "cnt_tokens", stats.errors);

const detailCandidates = tokens.filter(validPolicyAndName).slice(0, detailLimit);
for (const [index, row] of detailCandidates.entries()) {
  const detailRows = fetchDetail(row, index);
  stats.detail_queries++;
  stats.detail_rows += detailRows.length;
  if (detailRows.length === 0) {
    stats.errors.push({
      source: "cnt_token",
      row: index,
      field: "rows",
      reason: "detail route returned no rows for leaderboard asset",
      label: text(row?.fingerprint),
    });
    continue;
  }
  if (detailRows.length > 1) {
    stats.errors.push({
      source: "cnt_token",
      row: index,
      field: "rows",
      reason: "detail route returned multiple rows for leaderboard asset",
      label: text(row?.fingerprint),
    });
  }
  auditDuplicateTokenIdentities(detailRows, "cnt_token", stats.errors);
  compareDetailRow(row, detailRows[0], index, stats.errors);
  detailRows.forEach((detailRow, detailIndex) => {
    auditRow(detailRow, "cnt_token", detailIndex, stats.errors, stats);
  });
}

if (!allowNoRegistry && stats.registry_rows === 0) {
  stats.errors.push({
    source: "cnt_tokens",
    row: -1,
    field: "registry_rows",
    reason: "public CNT routes have no registry-enriched rows",
  });
}

for (const required of requiredFingerprints) {
  const row = tokens.find((candidate) => text(candidate?.fingerprint) === required.fingerprint);
  if (!row) {
    stats.errors.push({
      source: "required_fingerprint",
      row: -1,
      field: "fingerprint",
      reason: "required fingerprint missing",
      label: required.fingerprint,
    });
    continue;
  }
  const supply = supplyEvidence(row);
  const evidence = {
    fingerprint: required.fingerprint,
    expected_label: required.label,
    label: text(row?.label),
    ticker: text(row?.ticker),
    name: text(row?.name),
    decimals: row?.decimals ?? 0,
    supply: supply.raw,
    raw_supply_display: supply.raw_display,
    adjusted_supply: supply.adjusted,
    supply_display: supply.display,
  };
  stats.required_fingerprints.push(evidence);
  if (evidence.label !== required.label) {
    stats.errors.push({
      source: "required_fingerprint",
      row: -1,
      field: "label",
      reason: "required fingerprint has wrong primary label",
      label: evidence.label,
      expected: required.label,
      fingerprint: required.fingerprint,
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
      `error: ${error.source} row ${error.row} ${error.field} ${error.reason}: ${JSON.stringify(error.label ?? "")}${expected}`,
    );
  }
  if (stats.errors.length > 10) {
    console.error(`error: plus ${stats.errors.length - 10} more CNT label audit error(s)`);
  }
  process.exit(1);
}

console.log(
  `✓ CNT label audit: network=${network} tokens=${stats.token_rows} detail_rows=${stats.detail_rows} ` +
    `registry_rows=${stats.registry_rows} labels=${stats.decoded_labels} ` +
    `shortened_raw_fallbacks=${stats.shortened_raw_fallbacks}`,
);
NODE
