#!/usr/bin/env bash
# Verify public Sentry API evidence after a CIP-26 CNT reload.
set -euo pipefail

usage() {
  cat >&2 <<'EOF'
usage: scripts/cip26-public-evidence.sh [options]

Options:
  --network=<net>              Network to verify (default: $NETWORK or mainnet)
  --api-base=<url>             Public API base (default: $PUBLIC_API_BASE or https://sentry-api.kalxas.com)
  --timeout=<seconds>          curl timeout per route (default: 30)
  --require-mainnet-samples    Require the known mainnet HOSKY and PAW/CHICOIN samples
  --no-mainnet-samples         Do not require the known mainnet samples
  -h, --help                   Show this help

The check fails when the public CNT route has no registry-enriched rows. It also verifies the public
DEX coverage claim. On mainnet it proves that the previously reported HOSKY fingerprint is not the
primary label and that the PAW/CHICOIN DEX pair is decoded on the DEX pool route rather than
rendered as short hex fragments. The DEX pairs route is an aggregate top-N view, so it is checked for
raw-label leaks but is not required to contain that exact single-pool sample.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

NETWORK="${NETWORK:-mainnet}"
API_BASE="${PUBLIC_API_BASE:-https://sentry-api.kalxas.com}"
TIMEOUT="${PUBLIC_API_TIMEOUT:-30}"
REQUIRE_MAINNET_SAMPLES="auto"

while [ "$#" -gt 0 ]; do
  case "$1" in
    --network=*) NETWORK="${1#--network=}" ;;
    --api-base=*) API_BASE="${1#--api-base=}" ;;
    --timeout=*) TIMEOUT="${1#--timeout=}" ;;
    --require-mainnet-samples) REQUIRE_MAINNET_SAMPLES=1 ;;
    --no-mainnet-samples) REQUIRE_MAINNET_SAMPLES=0 ;;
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
case "$TIMEOUT" in
  ""|*[!0-9]*) fail "timeout must be a positive integer" ;;
  0) fail "timeout must be positive" ;;
esac

if [ "$REQUIRE_MAINNET_SAMPLES" = "auto" ]; then
  if [ "$NETWORK" = "mainnet" ]; then
    REQUIRE_MAINNET_SAMPLES=1
  else
    REQUIRE_MAINNET_SAMPLES=0
  fi
fi

API_BASE="${API_BASE%/}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

command -v node >/dev/null || fail "node is required for public JSON evidence validation"

cnt_url="${API_BASE}/v1/cnt/tokens?network=${NETWORK}"
dex_pools_url="${API_BASE}/v1/dex/pools?network=${NETWORK}"
dex_pairs_url="${API_BASE}/v1/dex/pairs?network=${NETWORK}"
dex_coverage_url="${API_BASE}/v1/dex/coverage?network=${NETWORK}"

curl -fsS --max-time "$TIMEOUT" "$cnt_url" -o "$TMP/cnt.json"
curl -fsS --max-time "$TIMEOUT" "$dex_pools_url" -o "$TMP/dex-pools.json"
curl -fsS --max-time "$TIMEOUT" "$dex_pairs_url" -o "$TMP/dex-pairs.json"
curl -fsS --max-time "$TIMEOUT" "$dex_coverage_url" -o "$TMP/dex-coverage.json"

node - "$TMP/cnt.json" "$TMP/dex-pools.json" "$TMP/dex-pairs.json" "$TMP/dex-coverage.json" "$NETWORK" "$REQUIRE_MAINNET_SAMPLES" <<'NODE'
const fs = require("node:fs");

const [cntPath, dexPoolsPath, dexPairsPath, dexCoveragePath, network, requireMainnetSamplesRaw] = process.argv.slice(2);
const requireMainnetSamples = requireMainnetSamplesRaw === "1";
const hoskyFingerprint = "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9";
const pawAsset = "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157";
const chicoinAsset = "be18c25cdb2dbe713131a313d257456664d0f3bc9fc316fd256fcf2f.434849434f494e";
const requiredDexes = ["MINSWAP_V1", "MINSWAP_V2"];
const forbiddenPairLabelPrefixes = ["000de140", "0014df10"];
const reportedRawPairLabelParts = ["7ccb5f1c63", "be18c25cdb"];

function fail(message) {
  console.error(`error: ${message}`);
  process.exit(1);
}

function readJson(path, label) {
  let parsed;
  try {
    parsed = JSON.parse(fs.readFileSync(path, "utf8"));
  } catch (error) {
    fail(`${label} route did not return valid JSON: ${error.message}`);
  }
  return parsed;
}

function readRows(path, label) {
  const parsed = readJson(path, label);
  if (!Array.isArray(parsed)) {
    fail(`${label} route returned ${typeof parsed}, expected array`);
  }
  return parsed;
}

function readObject(path, label) {
  const parsed = readJson(path, label);
  if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) {
    fail(`${label} route returned ${Array.isArray(parsed) ? "array" : typeof parsed}, expected object`);
  }
  return parsed;
}

function hasRegistryMetadata(row) {
  return Boolean(row && (row.ticker || row.name || Number(row.decimals ?? 0) !== 0));
}

function pairLabel(row) {
  return String(row?.pair_label ?? "").trim();
}

function assertNoLeakedPrimaryPairLabels(rows, label) {
  rows.forEach((row, index) => {
    const primary = pairLabel(row);
    if (!primary) return;
    const parts = primary.split("/").map((part) => part.toLowerCase());
    if (
      parts.length === 2 &&
      parts[0].startsWith(reportedRawPairLabelParts[0]) &&
      parts[1].startsWith(reportedRawPairLabelParts[1])
    ) {
      fail(`${label} row ${index} leaked the reported raw PAW/CHICOIN label class: ${JSON.stringify(row)}`);
    }
    const leakedPrefix = parts.find((part) =>
      forbiddenPairLabelPrefixes.some((prefix) => part.startsWith(prefix)),
    );
    if (leakedPrefix) {
      fail(`${label} row ${index} leaked a pool-NFT/CIP-67 prefix in pair_label: ${JSON.stringify(row)}`);
    }
  });
}

function assertCoverage(coverage) {
  if (!Array.isArray(coverage.implemented_dexes)) {
    fail(`DEX coverage route is missing implemented_dexes array: ${JSON.stringify(coverage)}`);
  }
  const implemented = new Set(coverage.implemented_dexes.map((dex) => String(dex)));
  const missing = requiredDexes.filter((dex) => !implemented.has(dex));
  if (missing.length > 0) {
    fail(`DEX coverage route is missing required production protocol(s): ${missing.join(", ")}`);
  }
}

function assertPawChicoinDecoded(row, label) {
  if (!row) {
    fail(`public mainnet ${label} route is missing the reported PAW/CHICOIN sample row`);
  }
  if (
    row.asset_a_label !== "PAW" ||
    row.asset_b_label !== "CHICOIN" ||
    row.pair_label !== "PAW/CHICOIN"
  ) {
    fail(`PAW/CHICOIN ${label} labels are not decoded: ${JSON.stringify(row)}`);
  }
}

function findPawChicoin(rows) {
  return rows.find((row) => row.asset_a === pawAsset && row.asset_b === chicoinAsset);
}

const cntRows = readRows(cntPath, "CNT");
const dexPoolRows = readRows(dexPoolsPath, "DEX pools");
const dexPairRows = readRows(dexPairsPath, "DEX pairs");
const dexCoverage = readObject(dexCoveragePath, "DEX coverage");
if (cntRows.length === 0) {
  fail(`public CNT route is empty for ${network}`);
}
const cip26Rows = cntRows.filter(hasRegistryMetadata);
if (cip26Rows.length === 0) {
  fail(`public CNT route has no registry-enriched rows for ${network}`);
}
assertCoverage(dexCoverage);
assertNoLeakedPrimaryPairLabels(dexPoolRows, "DEX pools");
assertNoLeakedPrimaryPairLabels(dexPairRows, "DEX pairs");

if (requireMainnetSamples) {
  const hosky = cntRows.find((row) => row.fingerprint === hoskyFingerprint);
  if (!hosky) {
    fail(`public mainnet CNT route is missing reported HOSKY fingerprint ${hoskyFingerprint}`);
  }
  if (hosky.label !== "HOSKY" || hosky.ticker !== "HOSKY" || hosky.name !== "HOSKY Token") {
    fail(`HOSKY registry label is not active: ${JSON.stringify(hosky)}`);
  }
  if (!/^\d+$/.test(String(hosky.supply)) || !/^\d+$/.test(String(hosky.holder_count))) {
    fail(`HOSKY supply/holder evidence is not numeric: ${JSON.stringify(hosky)}`);
  }

  assertPawChicoinDecoded(findPawChicoin(dexPoolRows), "DEX pools");
}

console.log(`✓ public CNT evidence: network=${network} rows=${cntRows.length} cip26_rows=${cip26Rows.length}`);
console.log(`✓ public DEX coverage: implemented_dexes=${dexCoverage.implemented_dexes.join(",")}`);
if (requireMainnetSamples) {
  const hosky = cntRows.find((row) => row.fingerprint === hoskyFingerprint);
  console.log(`✓ public mainnet HOSKY evidence: label=HOSKY ticker=HOSKY supply=${hosky.supply} holders=${hosky.holder_count}`);
  console.log("✓ public mainnet DEX pools evidence: pair_label=PAW/CHICOIN");
  console.log(`✓ public mainnet DEX pairs evidence: checked ${dexPairRows.length} aggregate row(s) for raw-label leaks`);
}
NODE
