#!/usr/bin/env bash
# Capture no-secret source-authority snapshots for DEXes that are blocked on deployed-source evidence.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  cat >&2 <<'EOF'
usage: scripts/source-authority-recheck.sh [options]

Options:
  --out-dir=<dir>       Evidence directory (default: lode/reports/source-authority-recheck-<run-id>)
  --run-id=<id>         Evidence run id (default: UTC timestamp)
  --timeout=<seconds>   curl timeout per public source (default: 30)
  -h, --help            Show this help

The command archives public source snapshots for the Splash/Spectrum and VyFinance authority gates.
It is a no-secret evidence refresh only; it does not authorize protocol registration or public DEX
coverage.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

RUN_ID="${RUN_ID:-$(date -u +%Y%m%dT%H%M%SZ)}"
OUT_DIR="${OUT_DIR:-}"
TIMEOUT="${PUBLIC_SOURCE_TIMEOUT:-30}"

while [ "$#" -gt 0 ]; do
  case "$1" in
    --out-dir=*) OUT_DIR="${1#--out-dir=}" ;;
    --run-id=*) RUN_ID="${1#--run-id=}" ;;
    --timeout=*) TIMEOUT="${1#--timeout=}" ;;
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

case "$RUN_ID" in
  ""|*[!A-Za-z0-9_-]*) fail "run id must contain only letters, digits, underscores, or hyphens" ;;
esac
case "$TIMEOUT" in
  ""|*[!0-9]*) fail "timeout must be a positive integer" ;;
  0) fail "timeout must be positive" ;;
esac

if [ -z "$OUT_DIR" ]; then
  OUT_DIR="$ROOT/lode/reports/source-authority-recheck-$RUN_ID"
fi

CURL_BIN="${CURL_BIN:-curl}"
NODE_BIN="${NODE_BIN:-node}"
command -v "$CURL_BIN" >/dev/null || fail "curl is required"
command -v "$NODE_BIN" >/dev/null || fail "node is required"

SPLASH_CORE_COMMIT_URL="https://api.github.com/repos/splashprotocol/splash-core/commits/main"
PROTOCOL_SDK_COMMIT_URL="https://api.github.com/repos/splashprotocol/protocol-sdk/commits/main"
SPECTRUM_CONTRACTS_COMMIT_URL="https://api.github.com/repos/spectrum-finance/cardano-dex-contracts/commits/master"
SPECTRUM_SETTINGS_URL="https://spectrum.fi/settings.json"
SPLASH_POOLS_OVERVIEW_URL="https://analytics.splash.trade/platform-api/v1/pools/overview?verified=true&duplicated=false"
VYFI_GITHUB_REPOS_URL="https://api.github.com/orgs/vyfi/repos?per_page=100"
VYFI_CONTRACTS_REGISTRY_TREE_URL="https://api.github.com/repos/VYFI/cardano-contracts-registry/git/trees/master?recursive=1"
VYFI_APP_VERSION_URL="https://app-vyfi-static.s3.amazonaws.com/version.json"
VYFI_LP_URL="https://api-v3.vyfi.io/lp"
VYFI_DEX_DOC_URL="https://docs.vyfi.io/vy-finance-products/dex.md"

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

mkdir -p "$OUT_DIR"
cat >"$OUT_DIR/source-urls.txt" <<EOF
$SPLASH_CORE_COMMIT_URL
$PROTOCOL_SDK_COMMIT_URL
$SPECTRUM_CONTRACTS_COMMIT_URL
$SPECTRUM_SETTINGS_URL
$SPLASH_POOLS_OVERVIEW_URL
$VYFI_GITHUB_REPOS_URL
$VYFI_CONTRACTS_REGISTRY_TREE_URL
$VYFI_APP_VERSION_URL
$VYFI_LP_URL
$VYFI_DEX_DOC_URL
EOF

fetch() {
  local url="$1"
  local out="$2"
  "$CURL_BIN" -fsS --max-time "$TIMEOUT" "$url" -o "$out"
}

sha256_file() {
  "$NODE_BIN" -e 'const crypto = require("node:crypto"); const fs = require("node:fs"); console.log(crypto.createHash("sha256").update(fs.readFileSync(process.argv[1])).digest("hex"));' "$1"
}

fetch "$SPLASH_CORE_COMMIT_URL" "$OUT_DIR/splash-core-commit.json"
fetch "$PROTOCOL_SDK_COMMIT_URL" "$OUT_DIR/protocol-sdk-commit.json"
fetch "$SPECTRUM_CONTRACTS_COMMIT_URL" "$OUT_DIR/spectrum-cardano-dex-contracts-commit.json"
fetch "$VYFI_GITHUB_REPOS_URL" "$OUT_DIR/vyfi-github-repos.json"
fetch "$VYFI_CONTRACTS_REGISTRY_TREE_URL" "$OUT_DIR/vyfi-contracts-registry-tree.json"
fetch "$VYFI_APP_VERSION_URL" "$OUT_DIR/vyfi-app-version.json"

"$CURL_BIN" -fsS --max-time "$TIMEOUT" -D "$OUT_DIR/spectrum-settings.headers" \
  "$SPECTRUM_SETTINGS_URL" -o "$TMP/spectrum-settings.json"
tr -d '\r' <"$OUT_DIR/spectrum-settings.headers" \
  | sed 's/[[:blank:]]*$//' \
  | sed '${/^$/d;}' >"$TMP/spectrum-settings.headers"
mv "$TMP/spectrum-settings.headers" "$OUT_DIR/spectrum-settings.headers"
sha256_file "$TMP/spectrum-settings.json" >"$OUT_DIR/spectrum-settings.sha256"

"$NODE_BIN" - "$TMP/spectrum-settings.json" "$OUT_DIR/spectrum-settings-summary.json" <<'NODE'
const fs = require("node:fs");
const [input, output] = process.argv.slice(2);
const parsed = JSON.parse(fs.readFileSync(input, "utf8"));
const operations = parsed && typeof parsed === "object" ? parsed.operations : undefined;
const operationLikeKeys =
  operations && typeof operations === "object" && !Array.isArray(operations)
    ? Object.keys(operations).length
    : 0;
const summary = {
  top_level_keys: Object.keys(parsed).sort(),
  operation_like_keys: operationLikeKeys,
};
fs.writeFileSync(output, `${JSON.stringify(summary, null, 2)}\n`);
NODE

fetch "$SPLASH_POOLS_OVERVIEW_URL" "$TMP/splash-pools-overview.json"
sha256_file "$TMP/splash-pools-overview.json" >"$OUT_DIR/splash-pools-overview.sha256"

"$NODE_BIN" - "$TMP/splash-pools-overview.json" "$OUT_DIR/splash-pools-overview-summary.json" <<'NODE'
const fs = require("node:fs");
const [input, output] = process.argv.slice(2);
const parsed = JSON.parse(fs.readFileSync(input, "utf8"));
const rows = Array.isArray(parsed)
  ? parsed
  : Array.isArray(parsed?.items)
    ? parsed.items
    : Array.isArray(parsed?.data)
      ? parsed.data
      : Array.isArray(parsed?.pools)
        ? parsed.pools
        : [];
const familyCounts = {};
const credentialCounts = {};
for (const row of rows) {
  const pool = row?.pool && typeof row.pool === "object" ? row.pool : row;
  const poolType = String(pool?.poolType ?? pool?.pool_type ?? pool?.type ?? "unknown").toLowerCase();
  const version = String(pool?.version ?? pool?.poolVersion ?? pool?.pool_version ?? "unknown").toLowerCase();
  const family = `${poolType}:${version}`;
  familyCounts[family] = (familyCounts[family] ?? 0) + 1;
  const credential = pool?.credential ?? pool?.paymentCredential ?? pool?.payment_credential;
  if (typeof credential === "string" && credential) {
    credentialCounts[credential] = (credentialCounts[credential] ?? 0) + 1;
  }
}
const summary = {
  row_count: rows.length,
  family_counts: Object.fromEntries(Object.entries(familyCounts).sort(([a], [b]) => a.localeCompare(b))),
  credential_counts: Object.fromEntries(Object.entries(credentialCounts).sort(([a], [b]) => a.localeCompare(b))),
};
fs.writeFileSync(output, `${JSON.stringify(summary, null, 2)}\n`);
NODE

fetch "$VYFI_LP_URL" "$TMP/vyfi-lp.json"
sha256_file "$TMP/vyfi-lp.json" >"$OUT_DIR/vyfi-lp.sha256"

"$NODE_BIN" - "$TMP/vyfi-lp.json" "$OUT_DIR/vyfi-lp-summary.json" <<'NODE'
const fs = require("node:fs");
const [input, output] = process.argv.slice(2);
const parsed = JSON.parse(fs.readFileSync(input, "utf8"));
const rows = Array.isArray(parsed)
  ? parsed
  : Array.isArray(parsed?.data)
    ? parsed.data
    : Array.isArray(parsed?.pools)
      ? parsed.pools
      : [];
const uniquePoolAddresses = new Set(rows.map((row) => row?.poolValidatorUtxoAddress).filter(Boolean));
const uniqueOrderAddresses = new Set(rows.map((row) => row?.orderValidatorUtxoAddress).filter(Boolean));
const first = rows[0] ?? {};
const summary = {
  row_count: rows.length,
  unique_pool_validator_utxo_addresses: uniquePoolAddresses.size,
  unique_order_validator_utxo_addresses: uniqueOrderAddresses.size,
  first_pair: first.pair ?? "",
  first_pool_address: first.poolValidatorUtxoAddress ?? "",
  first_order_address: first.orderValidatorUtxoAddress ?? "",
  first_lp_token: first["lpPolicyId-assetId"] ?? first.lpToken ?? "",
};
fs.writeFileSync(output, `${JSON.stringify(summary, null, 2)}\n`);
NODE

fetch "$VYFI_DEX_DOC_URL" "$TMP/vyfi-dex-doc.md"
sha256_file "$TMP/vyfi-dex-doc.md" >"$OUT_DIR/vyfi-dex-doc.sha256"

"$NODE_BIN" - "$TMP/vyfi-dex-doc.md" "$OUT_DIR/vyfi-dex-doc-keyword-scan.txt" "$VYFI_DEX_DOC_URL" <<'NODE'
const fs = require("node:fs");
const [input, output, source] = process.argv.slice(2);
const text = fs.readFileSync(input, "utf8");
const patterns = ["validator", "contract", "hash", "source", "github", "manifest", "audit", "script", "policy"];
const lines = text.split(/\r?\n/);
const matches = [];
for (const [index, line] of lines.entries()) {
  for (const pattern of patterns) {
    if (line.toLowerCase().includes(pattern)) {
      matches.push(`${index + 1}:${pattern}`);
      break;
    }
  }
}
fs.writeFileSync(
  output,
  [
    "# VyFinance DEX docs keyword scan",
    "",
    `Source: ${source}`,
    `Patterns: ${patterns.join("|")}`,
    "Format: line:matched-term",
    "",
    ...matches,
  ].join("\n") + "\n"
);
NODE

for artifact in \
  source-urls.txt \
  splash-core-commit.json \
  protocol-sdk-commit.json \
  spectrum-cardano-dex-contracts-commit.json \
  spectrum-settings-summary.json \
  spectrum-settings.headers \
  spectrum-settings.sha256 \
  splash-pools-overview-summary.json \
  splash-pools-overview.sha256 \
  vyfi-app-version.json \
  vyfi-contracts-registry-tree.json \
  vyfi-dex-doc-keyword-scan.txt \
  vyfi-dex-doc.sha256 \
  vyfi-github-repos.json \
  vyfi-lp-summary.json \
  vyfi-lp.sha256
do
  [ -s "$OUT_DIR/$artifact" ] || fail "expected non-empty artifact: $OUT_DIR/$artifact"
done

echo "✓ source-authority recheck evidence: out_dir=$OUT_DIR"
