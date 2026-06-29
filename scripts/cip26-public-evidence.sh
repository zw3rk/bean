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
  --require-dex=<DEX>          Require public filtered /v1/dex/pools and /v1/dex/pairs evidence
                               for this DEX, and audit filtered /v1/dex/volume rows when present;
                               repeatable for protocol-specific deployment proof
  --require-orderbook-dex=<DEX>
                               Require public filtered /v1/dex/orderbook/fills evidence for this
                               pure order-book DEX; repeatable for MuesliSwap/GeniusYield-shaped proof
  --require-dex-order-detail   Require at least one /v1/dex/trades row with populated order detail
  -h, --help                   Show this help

The check fails when the public CNT route has no registry-enriched rows or when registry-enriched
CNT rows still expose raw identifiers as labels. It also verifies the public DEX coverage claim and
the no-pair public trades route. On mainnet it proves that the previously reported HOSKY fingerprint
is not the primary label on both the token list and token-detail routes, and that the PAW/CHICOIN
DEX pair is decoded on the DEX pool route rather than rendered as short hex fragments. The DEX pairs
and volume routes are aggregate top-N views, so they are checked for raw-label leaks but are not
required to contain that exact single-pool sample.

When --require-dex-order-detail is set, the check also proves the public trades route has at least
one exact order-context row with non-empty order_ref, gross input/output, minimum output, payout,
fee side, and decoded asset labels. When paired with --require-dex, the order-detail proof is filtered
to each required DEX. Leave it unset for aggregate-only protocols.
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
REQUIRE_DEX_ORDER_DETAIL=0
REQUIRED_DEXES=()
REQUIRED_ORDERBOOK_DEXES=()

while [ "$#" -gt 0 ]; do
  case "$1" in
    --network=*) NETWORK="${1#--network=}" ;;
    --api-base=*) API_BASE="${1#--api-base=}" ;;
    --timeout=*) TIMEOUT="${1#--timeout=}" ;;
    --require-mainnet-samples) REQUIRE_MAINNET_SAMPLES=1 ;;
    --no-mainnet-samples) REQUIRE_MAINNET_SAMPLES=0 ;;
    --require-dex=*) REQUIRED_DEXES+=("${1#--require-dex=}") ;;
    --require-orderbook-dex=*) REQUIRED_ORDERBOOK_DEXES+=("${1#--require-orderbook-dex=}") ;;
    --require-dex-order-detail) REQUIRE_DEX_ORDER_DETAIL=1 ;;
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
dex_volume_url="${API_BASE}/v1/dex/volume?network=${NETWORK}&limit=100"
dex_global_trades_url="${API_BASE}/v1/dex/trades?network=${NETWORK}&limit=5"
dex_coverage_url="${API_BASE}/v1/dex/coverage?network=${NETWORK}"

curl -fsS --max-time "$TIMEOUT" "$cnt_url" -o "$TMP/cnt.json"
curl -fsS --max-time "$TIMEOUT" "$dex_pools_url" -o "$TMP/dex-pools.json"
curl -fsS --max-time "$TIMEOUT" "$dex_pairs_url" -o "$TMP/dex-pairs.json"
curl -fsS --max-time "$TIMEOUT" "$dex_volume_url" -o "$TMP/dex-volume.json"
curl -fsS --max-time "$TIMEOUT" "$dex_global_trades_url" -o "$TMP/dex-trades-global.json"
curl -fsS --max-time "$TIMEOUT" "$dex_coverage_url" -o "$TMP/dex-coverage.json"
printf '[]\n' >"$TMP/dex-trades.json"

required_dexes_csv=""
if [ "${#REQUIRED_DEXES[@]}" -gt 0 ]; then
  required_dexes_csv="$(IFS=,; printf '%s' "${REQUIRED_DEXES[*]}")"
fi
required_orderbook_dexes_csv=""
if [ "${#REQUIRED_ORDERBOOK_DEXES[@]}" -gt 0 ]; then
  required_orderbook_dexes_csv="$(IFS=,; printf '%s' "${REQUIRED_ORDERBOOK_DEXES[*]}")"
fi

export API_BASE TMP TIMEOUT
node - "$TMP/cnt.json" "$TMP/dex-pools.json" "$TMP/dex-pairs.json" "$TMP/dex-volume.json" "$TMP/dex-trades-global.json" "$TMP/dex-coverage.json" "$TMP/dex-trades.json" "$NETWORK" "$REQUIRE_MAINNET_SAMPLES" "$REQUIRE_DEX_ORDER_DETAIL" "$required_dexes_csv" "$required_orderbook_dexes_csv" <<'NODE'
const fs = require("node:fs");
const childProcess = require("node:child_process");

const [
  cntPath,
  dexPoolsPath,
  dexPairsPath,
  dexVolumePath,
  dexGlobalTradesPath,
  dexCoveragePath,
  dexTradesPath,
  network,
  requireMainnetSamplesRaw,
  requireDexOrderDetailRaw,
  requiredDexesRaw,
  requiredOrderbookDexesRaw,
] = process.argv.slice(2);
const requireMainnetSamples = requireMainnetSamplesRaw === "1";
const requireDexOrderDetail = requireDexOrderDetailRaw === "1";
const requiredEvidenceDexes = requiredDexesRaw ? requiredDexesRaw.split(",").filter(Boolean) : [];
const requiredOrderbookDexes = requiredOrderbookDexesRaw ? requiredOrderbookDexesRaw.split(",").filter(Boolean) : [];
const hoskyFingerprint = "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9";
const pawAsset = "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157";
const chicoinAsset = "be18c25cdb2dbe713131a313d257456664d0f3bc9fc316fd256fcf2f.434849434f494e";
const requiredProductionDexes = ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3"];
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

function routeUrl(pathname, params) {
  const query = Object.entries(params)
    .filter(([, value]) => value !== undefined && value !== "")
    .map(([key, value]) => `${encodeURIComponent(key)}=${encodeURIComponent(String(value))}`)
    .join("&");
  return `${process.env.API_BASE}${pathname}?${query}`;
}

function fetchRows(url, label, fileTag) {
  const safeTag = fileTag.replace(/[^A-Za-z0-9_.-]/g, "_");
  const out = `${process.env.TMP}/${safeTag}.json`;
  const result = childProcess.spawnSync("curl", ["-fsS", "--max-time", process.env.TIMEOUT, url, "-o", out], {
    stdio: "pipe",
    encoding: "utf8",
  });
  if (result.status !== 0) {
    fail(`${label} route failed: ${result.stderr || `curl exited ${result.status}`}`);
  }
  return readRows(out, label);
}

function text(value) {
  return String(value ?? "").trim();
}

function lower(value) {
  return text(value).toLowerCase();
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
  return Boolean(row && (text(row.ticker) || text(row.name) || Number(row.decimals ?? 0) !== 0));
}

function hasCntDisplayMetadata(row) {
  return Boolean(
    row &&
      (hasRegistryMetadata(row) ||
        text(row.asset_name_label) ||
        asciiAssetNameFromHex(row.asset_name))
  );
}

function pairLabel(row) {
  return String(row?.pair_label ?? "").trim();
}

function splitPair(label) {
  return String(label ?? "")
    .trim()
    .split("/")
    .map((part) => part.trim())
    .filter(Boolean);
}

function isShortenedRawFallback(label) {
  const value = String(label ?? "").trim().toLowerCase();
  return (
    /^[0-9a-f]{6,12}\.\.\.[0-9a-f]{6,12}$/.test(value) ||
    /^[0-9a-f]{6,12}…[0-9a-f]{6,12}$/.test(value) ||
    /^asset1[0-9a-z]{4,}\.\.\.[0-9a-z]{4,}$/.test(value) ||
    /^asset1[0-9a-z]{4,}…[0-9a-z]{4,}$/.test(value)
  );
}

function rawPairLabelReason(label) {
  const value = String(label ?? "").trim().toLowerCase();
  if (!value || isShortenedRawFallback(value)) return "";
  if (
    (value.includes("...") || value.includes("…")) &&
    (/^[0-9a-f]*((\.\.\.)|…)[0-9a-f]*$/.test(value) ||
      /^asset1[0-9a-z]*((\.\.\.)|…)[0-9a-z]*$/.test(value))
  ) {
    return "malformed shortened raw fallback";
  }
  const leakedPrefix = forbiddenPairLabelPrefixes.find((prefix) => value.startsWith(prefix));
  if (leakedPrefix) return `naked pool-NFT/CIP-67 prefix ${leakedPrefix}`;
  if (/^asset1[0-9a-z]{20,}$/.test(value)) return "raw asset fingerprint";
  if (/^[0-9a-f]{40,}\.[0-9a-f]*$/.test(value)) return "full raw asset id";
  if (/^[0-9a-f]{32,}$/.test(value)) return "full raw hex id";
  if (/^[0-9a-f]{6,31}$/.test(value)) return "bare raw hex fragment";
  return "";
}

function cntPrimaryLabelPlaceholderReason(label) {
  const raw = text(label);
  if (!raw) return "missing label despite CNT metadata";
  const value = raw.toLowerCase();
  if (["unknown", "n/a", "na", "none", "null", "-", "--", "?"].includes(value)) {
    return "placeholder label despite CNT metadata";
  }
  return "";
}

function rawCntLabelReason(row, label) {
  const value = lower(label);
  if (!value) return "";
  if (isShortenedRawFallback(value)) return "shortened raw fallback despite CNT metadata";
  const fingerprint = lower(row?.fingerprint);
  const policy = lower(row?.policy_id);
  const assetName = lower(row?.asset_name);
  const assetId = policy ? `${policy}.${assetName}` : "";
  if (fingerprint && value === fingerprint) return "raw asset fingerprint";
  if (assetId && value === assetId) return "full raw asset id";
  if (policy && value === policy) return "raw policy id";
  if (assetName && asciiAssetNameFromHex(assetName) && value === assetName) return "raw asset name hex";
  if (
    (value.includes("...") || value.includes("…")) &&
    (/^[0-9a-f]*((\.\.\.)|…)[0-9a-f]*$/.test(value) ||
      /^asset1[0-9a-z]*((\.\.\.)|…)[0-9a-z]*$/.test(value))
  ) {
    return "malformed shortened raw fallback";
  }
  if (/^asset1[0-9a-z]{20,}$/.test(value)) return "raw asset fingerprint";
  if (/^[0-9a-f]{56}\.[0-9a-f]{0,64}$/.test(value)) return "full raw asset id";
  if (/^[0-9a-f]{32,}$/.test(value)) return "full raw hex id";
  if (/^[0-9a-f]{6,31}$/.test(value)) return "bare raw hex fragment";
  return "";
}

function assertNoLeakedCntLabels(rows) {
  rows.forEach((row, index) => {
    if (!hasCntDisplayMetadata(row)) return;
    const placeholderReason = cntPrimaryLabelPlaceholderReason(row?.label);
    if (placeholderReason) {
      fail(`CNT row ${index} label ${placeholderReason}: ${JSON.stringify(row)}`);
    }
    const labelReason = rawCntLabelReason(row, row?.label);
    if (labelReason) {
      fail(`CNT row ${index} label ${labelReason}: ${JSON.stringify(row)}`);
    }
    if ("asset_name_label" in row && text(row?.asset_name_label)) {
      const assetNameLabelReason = rawCntLabelReason(row, row?.asset_name_label);
      if (assetNameLabelReason) {
        fail(`CNT row ${index} asset_name_label ${assetNameLabelReason}: ${JSON.stringify(row)}`);
      }
    }
  });
}

function assertNoLeakedPrimaryPairLabels(rows, label) {
  rows.forEach((row, index) => {
    const primary = pairLabel(row);
    if (!primary) return;
    const parts = splitPair(primary);
    if (parts.length !== 2) {
      fail(`${label} row ${index} has malformed pair_label: ${JSON.stringify(row)}`);
    }
    if (
      parts[0].toLowerCase().startsWith(reportedRawPairLabelParts[0]) &&
      parts[1].toLowerCase().startsWith(reportedRawPairLabelParts[1])
    ) {
      fail(`${label} row ${index} leaked the reported raw PAW/CHICOIN label class: ${JSON.stringify(row)}`);
    }
    for (const [partIndex, part] of parts.entries()) {
      const reason = rawPairLabelReason(part);
      if (reason) {
        fail(`${label} row ${index} pair_label[${partIndex}] ${reason}: ${JSON.stringify(row)}`);
      }
    }
  });
}

function assertNoLeakedDexSideLabels(rows, label) {
  rows.forEach((row, index) => {
    for (const field of ["asset_a_label", "asset_b_label", "asset_in_label", "asset_out_label"]) {
      if (!(field in row)) continue;
      const value = String(row?.[field] ?? "").trim();
      const reason = rawPairLabelReason(value);
      if (reason) {
        fail(`${label} row ${index} ${field} ${reason}: ${JSON.stringify(row)}`);
      }
    }
  });
}

function assertPairLabelMatchesSideLabels(rows, label) {
  rows.forEach((row, index) => {
    const hasPoolSides = "asset_a_label" in row && "asset_b_label" in row;
    const hasFlowSides = "asset_in_label" in row && "asset_out_label" in row;
    if (!hasPoolSides && !hasFlowSides) return;
    const primary = pairLabel(row);
    const sideA = String(row?.[hasPoolSides ? "asset_a_label" : "asset_in_label"] ?? "").trim();
    const sideB = String(row?.[hasPoolSides ? "asset_b_label" : "asset_out_label"] ?? "").trim();
    if (!primary || !sideA || !sideB) return;
    const parts = splitPair(primary);
    if (parts.length !== 2) return;
    const pairSides = parts.map((part) => part.toLowerCase()).sort();
    const decodedSides = [sideA.toLowerCase(), sideB.toLowerCase()].sort();
    if (pairSides[0] !== decodedSides[0] || pairSides[1] !== decodedSides[1]) {
      fail(
        `${label} row ${index} pair_label sides differ from decoded side labels: `
          + JSON.stringify({ pair_label: primary, asset_a_label: sideA, asset_b_label: sideB, row }),
      );
    }
  });
}

function assertNoLeakedDexLabels(rows, label) {
  assertNoLeakedPrimaryPairLabels(rows, label);
  assertNoLeakedDexSideLabels(rows, label);
  assertPairLabelMatchesSideLabels(rows, label);
}

function assertCoverage(coverage) {
  if (!Array.isArray(coverage.implemented_dexes)) {
    fail(`DEX coverage route is missing implemented_dexes array: ${JSON.stringify(coverage)}`);
  }
  if (!Array.isArray(coverage.public_row_dexes)) {
    fail(`DEX coverage route is missing public_row_dexes array: ${JSON.stringify(coverage)}`);
  }
  const implemented = new Set(coverage.implemented_dexes.map((dex) => String(dex)));
  const publicRows = new Set(coverage.public_row_dexes.map((dex) => String(dex)));
  const publicNotImplemented = [...publicRows].filter((dex) => !implemented.has(dex)).sort();
  if (publicNotImplemented.length > 0) {
    fail(`DEX coverage route public_row_dexes is not a subset of implemented_dexes: ${publicNotImplemented.join(", ")}`);
  }
  const missing = [...requiredProductionDexes, ...requiredEvidenceDexes, ...requiredOrderbookDexes]
    .filter((dex) => !publicRows.has(dex));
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

function assertCntTokenDetail(summaryRow, label) {
  const policy = String(summaryRow?.policy_id ?? "").trim();
  const name = String(summaryRow?.asset_name ?? "").trim();
  if (!policy) {
    fail(`public mainnet ${label} row has no policy_id: ${JSON.stringify(summaryRow)}`);
  }
  const detailRows = fetchRows(
    routeUrl("/v1/cnt/token", { network, policy, name }),
    `CNT token detail for ${label}`,
    `cnt-token-${label}`,
  );
  const detail = detailRows.find((row) => String(row?.fingerprint ?? "") === String(summaryRow?.fingerprint ?? ""));
  if (!detail) {
    fail(`public mainnet CNT token detail route is missing ${label}: ${JSON.stringify(detailRows)}`);
  }
  for (const field of [
    "policy_id",
    "asset_name",
    "fingerprint",
    "ticker",
    "name",
    "label",
    "supply",
    "holder_count",
    "first_mint_slot",
  ]) {
    if (String(detail?.[field] ?? "") !== String(summaryRow?.[field] ?? "")) {
      fail(
        `public mainnet CNT token detail ${label} field ${field} differs from token list: `
          + JSON.stringify({ summary: summaryRow, detail }),
      );
    }
  }
  if (Number(detail?.decimals ?? 0) !== Number(summaryRow?.decimals ?? 0)) {
    fail(
      `public mainnet CNT token detail ${label} decimals differ from token list: `
        + JSON.stringify({ summary: summaryRow, detail }),
    );
  }
  return detail;
}

function pairKeyFromAssets(row) {
  const side = (value) => {
    const text = String(value ?? "").trim().toLowerCase();
    return text === "lovelace" ? "ada" : text;
  };
  const a = side(row?.asset_a);
  const b = side(row?.asset_b);
  if (!a || !b) return "";
  return a <= b ? `${a}|${b}` : `${b}|${a}`;
}

function orderDetailCandidatePairs(pairRows, poolRows) {
  const pairs = [];
  for (const row of [...pairRows, ...poolRows]) {
    const pair = String(row?.pair ?? "").trim().toLowerCase() || pairKeyFromAssets(row);
    if (/^[0-9a-f.|]+$/.test(pair) && !pairs.includes(pair)) {
      pairs.push(pair);
    }
  }
  return pairs.slice(0, 100);
}

function isPositiveIntegerString(value) {
  return /^\d+$/.test(String(value ?? "")) && BigInt(String(value)) > 0n;
}

function assertDexGlobalTrades(rows) {
  if (rows.length === 0) {
    fail(`DEX global trades route is empty for ${network}`);
  }
  const required = [
    "network",
    "dex",
    "pair",
    "pair_label",
    "asset_in",
    "asset_in_label",
    "amount_in",
    "asset_out",
    "asset_out_label",
    "amount_out",
    "tx_id",
  ];
  rows.forEach((row, index) => {
    if (typeof row !== "object" || row === null || Array.isArray(row)) {
      fail(`DEX global trades row ${index} is not an object`);
    }
    if (String(row.network ?? "") !== network) {
      fail(`DEX global trades row ${index} network ${JSON.stringify(row.network)} does not match ${JSON.stringify(network)}`);
    }
    for (const field of required) {
      if (String(row?.[field] ?? "").trim() === "") {
        fail(`DEX global trades row ${index} is missing ${field}`);
      }
    }
    for (const field of ["amount_in", "amount_out"]) {
      if (!isPositiveIntegerString(row?.[field])) {
        fail(`DEX global trades row ${index} ${field} must be a positive integer string`);
      }
    }
  });
  assertNoLeakedDexLabels(rows, "DEX global trades");
}

function decodedAssetLabelError(row, field, labelField, rowIndex) {
  const asset = String(row?.[field] ?? "").trim();
  const label = String(row?.[labelField] ?? "").trim();
  if (!asset) {
    return `DEX trades order-detail row ${rowIndex} is missing ${field}: ${JSON.stringify(row)}`;
  }
  if (!label) {
    return `DEX trades order-detail row ${rowIndex} is missing ${labelField}: ${JSON.stringify(row)}`;
  }
  if (label === asset || /^[0-9a-f]{8,}$/i.test(label)) {
    return `DEX trades order-detail row ${rowIndex} has an undecoded ${labelField}: ${JSON.stringify(row)}`;
  }
  const rawReason = rawPairLabelReason(label);
  if (rawReason) {
    return `DEX trades order-detail row ${rowIndex} ${labelField} ${rawReason}: ${JSON.stringify(row)}`;
  }
  return "";
}

function dexOrderDetailEvidence(rows) {
  const detailRows = rows.filter((row) => String(row?.order_ref ?? "").trim() !== "");
  if (detailRows.length === 0) {
    return { rows: 0, error: "DEX trades route has no populated order_ref rows" };
  }
  for (const [index, row] of detailRows.entries()) {
    ["order_gross_input", "order_gross_output", "order_min_output", "order_payout"].forEach((field) => {
      if (!isPositiveIntegerString(row?.[field])) {
        throw new Error(`DEX trades order-detail row ${index} has invalid ${field}: ${JSON.stringify(row)}`);
      }
    });
    if (BigInt(String(row.order_payout)) < BigInt(String(row.order_min_output))) {
      return {
        rows: 0,
        error: `DEX trades order-detail row ${index} order_payout is below order_min_output: ${JSON.stringify(row)}`,
      };
    }
    const feeSide = String(row?.order_fee_side ?? "").trim();
    if (!feeSide) {
      return { rows: 0, error: `DEX trades order-detail row ${index} is missing order_fee_side: ${JSON.stringify(row)}` };
    }
    const inputLabelError = decodedAssetLabelError(row, "asset_in", "asset_in_label", index);
    if (inputLabelError) return { rows: 0, error: inputLabelError };
    const outputLabelError = decodedAssetLabelError(row, "asset_out", "asset_out_label", index);
    if (outputLabelError) return { rows: 0, error: outputLabelError };
    const pair = String(row?.pair_label ?? "").trim();
    if (!pair || !pair.includes("/")) {
      return { rows: 0, error: `DEX trades order-detail row ${index} is missing decoded pair_label: ${JSON.stringify(row)}` };
    }
    for (const [partIndex, part] of splitPair(pair).entries()) {
      const reason = rawPairLabelReason(part);
      if (reason) {
        return {
          rows: 0,
          error: `DEX trades order-detail row ${index} pair_label[${partIndex}] ${reason}: ${JSON.stringify(row)}`,
        };
      }
    }
    const pairSides = splitPair(pair).map((part) => part.toLowerCase()).sort();
    const decodedSides = [
      String(row?.asset_in_label ?? "").trim().toLowerCase(),
      String(row?.asset_out_label ?? "").trim().toLowerCase(),
    ].sort();
    if (pairSides[0] !== decodedSides[0] || pairSides[1] !== decodedSides[1]) {
      return {
        rows: 0,
        error:
          `DEX trades order-detail row ${index} pair_label sides differ from decoded side labels: `
          + JSON.stringify({
            pair_label: pair,
            asset_in_label: row?.asset_in_label,
            asset_out_label: row?.asset_out_label,
            row,
          }),
      };
    }
  }
  return { rows: detailRows.length, error: "" };
}

function filteredDexEvidence(dex) {
  const poolRows = fetchRows(
    routeUrl("/v1/dex/pools", { network, dex, limit: 200 }),
    `DEX pools for ${dex}`,
    `dex-pools-${dex}`,
  );
  const pairRows = fetchRows(
    routeUrl("/v1/dex/pairs", { network, dex, limit: 200 }),
    `DEX pairs for ${dex}`,
    `dex-pairs-${dex}`,
  );
  const volumeRows = fetchRows(
    routeUrl("/v1/dex/volume", { network, dex, limit: 200 }),
    `DEX volume for ${dex}`,
    `dex-volume-${dex}`,
  );
  if (poolRows.length + pairRows.length === 0) {
    fail(`required DEX ${dex} filtered pools/pairs routes are empty`);
  }
  if (![...poolRows, ...pairRows].some((row) => String(row?.dex ?? "") === dex)) {
    fail(`required DEX ${dex} filtered pools/pairs routes returned no matching dex rows`);
  }
  const wrongVolumeRows = volumeRows.filter((row) => String(row?.dex ?? "") !== dex);
  if (wrongVolumeRows.length > 0) {
    fail(`required DEX ${dex} filtered volume route returned non-matching dex rows: ${JSON.stringify(wrongVolumeRows.slice(0, 3))}`);
  }
  assertNoLeakedDexLabels(poolRows, `DEX pools for ${dex}`);
  assertNoLeakedDexLabels(pairRows, `DEX pairs for ${dex}`);
  assertNoLeakedDexLabels(volumeRows, `DEX volume for ${dex}`);
  return { dex, poolRows, pairRows, volumeRows };
}

function filteredOrderbookDexEvidence(dex) {
  const rows = fetchRows(
    routeUrl("/v1/dex/orderbook/fills", { network, dex, limit: 200 }),
    `DEX orderbook fills for ${dex}`,
    `dex-orderbook-fills-${dex}`,
  );
  if (rows.length === 0) {
    fail(`required order-book DEX ${dex} filtered orderbook fills route is empty`);
  }
  if (!rows.some((row) => String(row?.dex ?? "") === dex)) {
    fail(`required order-book DEX ${dex} filtered orderbook fills route returned no matching dex rows`);
  }
  assertNoLeakedDexLabels(rows, `DEX orderbook fills for ${dex}`);
  return { dex, rows };
}

function requireOrderDetailForRows(dex, pairRows, poolRows) {
  const candidatePairs = orderDetailCandidatePairs(pairRows, poolRows);
  if (candidatePairs.length === 0) {
    fail(`DEX ${dex} filtered pairs/pools routes expose no valid pair keys for order-detail evidence`);
  }
  let lastError = "not checked";
  for (const pair of candidatePairs) {
    const rows = fetchRows(
      routeUrl("/v1/dex/trades", { network, pair, dex, limit: 100 }),
      `DEX trades for ${dex} pair ${pair}`,
      `dex-trades-${dex}-${candidatePairs.indexOf(pair)}`,
    );
    try {
      const evidence = dexOrderDetailEvidence(rows);
      if (evidence.rows > 0) {
        return evidence.rows;
      }
      lastError = evidence.error;
    } catch (error) {
      lastError = error instanceof Error ? error.message : String(error);
    }
  }
  fail(`no ${dex} pair produced populated DEX order-detail evidence; last error: ${lastError}`);
}

function findPawChicoin(rows) {
  return rows.find((row) => row.asset_a === pawAsset && row.asset_b === chicoinAsset);
}

const cntRows = readRows(cntPath, "CNT");
const dexPoolRows = readRows(dexPoolsPath, "DEX pools");
const dexPairRows = readRows(dexPairsPath, "DEX pairs");
const dexVolumeRows = readRows(dexVolumePath, "DEX volume");
const dexGlobalTradeRows = readRows(dexGlobalTradesPath, "DEX global trades");
const dexCoverage = readObject(dexCoveragePath, "DEX coverage");
let dexTradeRows = readRows(dexTradesPath, "DEX trades");
if (cntRows.length === 0) {
  fail(`public CNT route is empty for ${network}`);
}
const cip26Rows = cntRows.filter(hasRegistryMetadata);
if (cip26Rows.length === 0) {
  fail(`public CNT route has no registry-enriched rows for ${network}`);
}
assertNoLeakedCntLabels(cntRows);
assertCoverage(dexCoverage);
assertNoLeakedDexLabels(dexPoolRows, "DEX pools");
assertNoLeakedDexLabels(dexPairRows, "DEX pairs");
assertNoLeakedDexLabels(dexVolumeRows, "DEX volume");
assertDexGlobalTrades(dexGlobalTradeRows);

const requiredDexEvidence = requiredEvidenceDexes.map(filteredDexEvidence);
const requiredOrderbookDexEvidence = requiredOrderbookDexes.map(filteredOrderbookDexEvidence);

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
  assertCntTokenDetail(hosky, "HOSKY");

  assertPawChicoinDecoded(findPawChicoin(dexPoolRows), "DEX pools");
}

let orderDetailRows = 0;
if (requireDexOrderDetail) {
  if (requiredDexEvidence.length > 0) {
    for (const evidence of requiredDexEvidence) {
      orderDetailRows += requireOrderDetailForRows(evidence.dex, evidence.pairRows, evidence.poolRows);
    }
  } else {
    const candidatePairs = orderDetailCandidatePairs(dexPairRows, dexPoolRows);
  if (candidatePairs.length === 0) {
    fail("DEX pairs/pools routes expose no valid pair keys for order-detail evidence");
  }
  let lastError = "not checked";
  for (const pair of candidatePairs) {
    const url = `${process.env.API_BASE}/v1/dex/trades?network=${encodeURIComponent(network)}&pair=${encodeURIComponent(pair)}&limit=100`;
    const out = `${process.env.TMP}/dex-trades-${candidatePairs.indexOf(pair)}.json`;
    const result = require("node:child_process").spawnSync("curl", ["-fsS", "--max-time", process.env.TIMEOUT, url, "-o", out], {
      stdio: "pipe",
      encoding: "utf8",
    });
    if (result.status !== 0) {
      lastError = result.stderr || `curl exited ${result.status}`;
      continue;
    }
    const rows = readRows(out, `DEX trades for pair ${pair}`);
    try {
      const evidence = dexOrderDetailEvidence(rows);
      orderDetailRows = evidence.rows;
      dexTradeRows = rows;
      if (orderDetailRows === 0) {
        lastError = evidence.error;
        continue;
      }
      break;
    } catch (error) {
      lastError = error instanceof Error ? error.message : String(error);
      orderDetailRows = 0;
    }
  }
  if (orderDetailRows === 0) {
    fail(`no pair produced populated DEX order-detail evidence; last error: ${lastError}`);
  }
  }
}

console.log(`✓ public CNT evidence: network=${network} rows=${cntRows.length} cip26_rows=${cip26Rows.length}`);
console.log(
  `✓ public DEX coverage: implemented_dexes=${dexCoverage.implemented_dexes.join(",")} public_row_dexes=${dexCoverage.public_row_dexes.join(",")}`,
);
console.log(`✓ public DEX global trades evidence: rows=${dexGlobalTradeRows.length}`);
for (const evidence of requiredDexEvidence) {
  console.log(`✓ public required DEX evidence: dex=${evidence.dex} pools=${evidence.poolRows.length} pairs=${evidence.pairRows.length} volume=${evidence.volumeRows.length}`);
}
for (const evidence of requiredOrderbookDexEvidence) {
  console.log(`✓ public required order-book DEX evidence: dex=${evidence.dex} fills=${evidence.rows.length}`);
}
if (requireDexOrderDetail) {
  console.log(`✓ public DEX order-detail evidence: rows=${orderDetailRows}`);
}
if (requireMainnetSamples) {
  const hosky = cntRows.find((row) => row.fingerprint === hoskyFingerprint);
  console.log(`✓ public mainnet HOSKY evidence: label=HOSKY ticker=HOSKY supply=${hosky.supply} holders=${hosky.holder_count}`);
  console.log("✓ public mainnet HOSKY detail evidence: label=HOSKY ticker=HOSKY");
  console.log("✓ public mainnet DEX pools evidence: pair_label=PAW/CHICOIN");
  console.log(`✓ public mainnet DEX pairs evidence: checked ${dexPairRows.length} aggregate row(s) for raw-label leaks`);
}
NODE
