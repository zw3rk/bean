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

The check fails when the public CNT route has no registry-enriched rows. On mainnet it also proves
that the previously reported HOSKY fingerprint is not the primary label and that the PAW/CHICOIN DEX
pair is decoded rather than rendered as short hex fragments.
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
dex_url="${API_BASE}/v1/dex/pools?network=${NETWORK}"

curl -fsS --max-time "$TIMEOUT" "$cnt_url" -o "$TMP/cnt.json"
curl -fsS --max-time "$TIMEOUT" "$dex_url" -o "$TMP/dex.json"

node - "$TMP/cnt.json" "$TMP/dex.json" "$NETWORK" "$REQUIRE_MAINNET_SAMPLES" <<'NODE'
const fs = require("node:fs");

const [cntPath, dexPath, network, requireMainnetSamplesRaw] = process.argv.slice(2);
const requireMainnetSamples = requireMainnetSamplesRaw === "1";
const hoskyFingerprint = "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9";
const pawAsset = "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157";
const chicoinAsset = "be18c25cdb2dbe713131a313d257456664d0f3bc9fc316fd256fcf2f.434849434f494e";

function fail(message) {
  console.error(`error: ${message}`);
  process.exit(1);
}

function readRows(path, label) {
  let parsed;
  try {
    parsed = JSON.parse(fs.readFileSync(path, "utf8"));
  } catch (error) {
    fail(`${label} route did not return valid JSON: ${error.message}`);
  }
  if (!Array.isArray(parsed)) {
    fail(`${label} route returned ${typeof parsed}, expected array`);
  }
  return parsed;
}

function hasRegistryMetadata(row) {
  return Boolean(row && (row.ticker || row.name || Number(row.decimals ?? 0) !== 0));
}

const cntRows = readRows(cntPath, "CNT");
const dexRows = readRows(dexPath, "DEX pools");
if (cntRows.length === 0) {
  fail(`public CNT route is empty for ${network}`);
}
const cip26Rows = cntRows.filter(hasRegistryMetadata);
if (cip26Rows.length === 0) {
  fail(`public CNT route has no registry-enriched rows for ${network}`);
}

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

  const pawChicoin = dexRows.find((row) => row.asset_a === pawAsset && row.asset_b === chicoinAsset);
  if (!pawChicoin) {
    fail("public mainnet DEX route is missing the reported PAW/CHICOIN sample row");
  }
  if (
    pawChicoin.asset_a_label !== "PAW" ||
    pawChicoin.asset_b_label !== "CHICOIN" ||
    pawChicoin.pair_label !== "PAW/CHICOIN"
  ) {
    fail(`PAW/CHICOIN pair labels are not decoded: ${JSON.stringify(pawChicoin)}`);
  }
}

console.log(`✓ public CNT evidence: network=${network} rows=${cntRows.length} cip26_rows=${cip26Rows.length}`);
if (requireMainnetSamples) {
  const hosky = cntRows.find((row) => row.fingerprint === hoskyFingerprint);
  console.log(`✓ public mainnet HOSKY evidence: label=HOSKY ticker=HOSKY supply=${hosky.supply} holders=${hosky.holder_count}`);
  console.log("✓ public mainnet DEX evidence: pair_label=PAW/CHICOIN");
}
NODE
