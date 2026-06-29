#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

fake_curl="$TMP/curl"
cat >"$fake_curl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

out=""
headers=""
url=""
expect_out=0
expect_headers=0
for arg in "$@"; do
  if [ "$expect_out" = "1" ]; then
    out="$arg"
    expect_out=0
    continue
  fi
  if [ "$expect_headers" = "1" ]; then
    headers="$arg"
    expect_headers=0
    continue
  fi
  case "$arg" in
    -o|--output) expect_out=1 ;;
    -o*) out="${arg#-o}" ;;
    --output=*) out="${arg#--output=}" ;;
    -D|--dump-header) expect_headers=1 ;;
    -D*) headers="${arg#-D}" ;;
    --dump-header=*) headers="${arg#--dump-header=}" ;;
    http://*|https://*) url="$arg" ;;
  esac
done

[ -n "$out" ] || { echo "missing curl -o output" >&2; exit 2; }
[ -n "$url" ] || { echo "missing curl URL" >&2; exit 2; }
printf '%s\n' "$url" >>"${FAKE_SOURCE_AUTH_CURL_LOG:?}"
case "${FAKE_SOURCE_AUTH_FAIL_URL:-}" in
  *"$url"*) echo "forced curl failure for $url" >&2; exit 9 ;;
esac

if [ -n "$headers" ]; then
  printf 'HTTP/2 200 \r\netag: W/"test" \r\n\r\n' >"$headers"
fi

case "$url" in
  https://api.github.com/repos/splashprotocol/splash-core/commits/main)
    printf '{"sha":"splash-core-sha"}\n' >"$out"
    ;;
  https://api.github.com/repos/splashprotocol/protocol-sdk/commits/main)
    printf '{"sha":"protocol-sdk-sha"}\n' >"$out"
    ;;
  https://api.github.com/repos/spectrum-finance/cardano-dex-contracts/commits/master)
    printf '{"sha":"spectrum-contracts-sha"}\n' >"$out"
    ;;
  https://spectrum.fi/settings.json)
    printf '{"operations":{"swap":{},"deposit":{}}}\n' >"$out"
    ;;
  'https://analytics.splash.trade/platform-api/v1/pools/overview?verified=true&duplicated=false')
    printf '[{"pool":{"poolType":"cfmm","version":"v1"}},{"pool":{"poolType":"cfmm","version":"v1"}},{"pool":{"poolType":"weighted","version":"v2"}}]\n' >"$out"
    ;;
  'https://api.github.com/orgs/vyfi/repos?per_page=100')
    printf '[{"name":"cardano-token-registry","fork":true},{"name":"policyIDs","fork":true}]\n' >"$out"
    ;;
  'https://api.github.com/repos/VYFI/cardano-contracts-registry/git/trees/master?recursive=1')
    printf '{"sha":"tree-sha","tree":[{"path":"projects/minswap.json"}]}\n' >"$out"
    ;;
  https://app-vyfi-static.s3.amazonaws.com/version.json)
    printf '{"version":"1.0.159","dateUpdated":"2025-11-07T50:40:24.220Z"}\n' >"$out"
    ;;
  https://api-v3.vyfi.io/lp)
    printf '[{"pair":"ADA/USDA","poolValidatorUtxoAddress":"pool1","orderValidatorUtxoAddress":"order1","lpPolicyId-assetId":"lp1"},{"pair":"ADA/VYFI","poolValidatorUtxoAddress":"pool2","orderValidatorUtxoAddress":"order2","lpPolicyId-assetId":"lp2"}]\n' >"$out"
    ;;
  https://docs.vyfi.io/vy-finance-products/dex.md)
    printf 'Contracts overview\nNo validator hash manifest here\nsource mention only\n' >"$out"
    ;;
  *)
    echo "unexpected URL: $url" >&2
    exit 3
    ;;
esac
EOF
chmod +x "$fake_curl"

run_recheck() {
  FAKE_SOURCE_AUTH_CURL_LOG="$TMP/curl.log" \
  CURL_BIN="$fake_curl" \
    "$ROOT/scripts/source-authority-recheck.sh" "$@"
}

out_dir="$TMP/source-authority"
run_recheck --run-id=test-run --out-dir="$out_dir" --timeout=7 >"$TMP/good.out"

grep -F "✓ source-authority recheck evidence: out_dir=$out_dir" "$TMP/good.out" >/dev/null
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
  test -s "$out_dir/$artifact"
done

grep -F 'https://api.github.com/repos/splashprotocol/splash-core/commits/main' "$TMP/curl.log" >/dev/null
grep -F 'https://docs.vyfi.io/vy-finance-products/dex.md' "$TMP/curl.log" >/dev/null
grep -F 'etag: W/"test"' "$out_dir/spectrum-settings.headers" >/dev/null
if node - "$out_dir/spectrum-settings.headers" <<'NODE'
const fs = require("node:fs");
process.exit(fs.readFileSync(process.argv[2]).includes(13) ? 0 : 1);
NODE
then
  echo "expected normalized header artifact without carriage returns" >&2
  exit 1
fi
if node - "$out_dir/spectrum-settings.headers" <<'NODE'
const fs = require("node:fs");
process.exit(/[ \t]\n/.test(fs.readFileSync(process.argv[2], "utf8")) ? 0 : 1);
NODE
then
  echo "expected normalized header artifact without trailing blanks" >&2
  exit 1
fi
if [ -z "$(tail -n 1 "$out_dir/spectrum-settings.headers")" ]; then
  echo "expected normalized header artifact without a trailing blank line" >&2
  exit 1
fi
jq -e '.operation_like_keys == 2' "$out_dir/spectrum-settings-summary.json" >/dev/null
jq -e '.row_count == 3 and .family_counts["cfmm:v1"] == 2 and .family_counts["weighted:v2"] == 1' \
  "$out_dir/splash-pools-overview-summary.json" >/dev/null
jq -e '.row_count == 2 and .unique_pool_validator_utxo_addresses == 2 and .first_pair == "ADA/USDA"' \
  "$out_dir/vyfi-lp-summary.json" >/dev/null
grep -F '1:contract' "$out_dir/vyfi-dex-doc-keyword-scan.txt" >/dev/null

if run_recheck --run-id='bad/run' --out-dir="$TMP/bad-run" >/dev/null 2>"$TMP/bad-run.err"; then
  echo "expected invalid run id to fail" >&2
  exit 1
fi
grep -F 'run id must contain only letters, digits, underscores, or hyphens' "$TMP/bad-run.err" >/dev/null

if FAKE_SOURCE_AUTH_FAIL_URL='https://api-v3.vyfi.io/lp' \
  run_recheck --run-id=curl-fails --out-dir="$TMP/curl-fails" >/dev/null 2>"$TMP/curl-fails.err"; then
  echo "expected curl failure to propagate" >&2
  exit 1
fi
grep -F 'forced curl failure for https://api-v3.vyfi.io/lp' "$TMP/curl-fails.err" >/dev/null

echo "source-authority-recheck-test: ok"
