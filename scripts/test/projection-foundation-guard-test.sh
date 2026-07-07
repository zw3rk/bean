#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

fake_ch="$TMP/clickhouse-client"
cat >"$fake_ch" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

query=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --query)
      shift
      query="${1:-}"
      ;;
  esac
  shift || true
done

printf '%s\n---\n' "$query" >>"${FAKE_PF_QUERY_LOG:?}"
mode="${FAKE_PF_CH_MODE:-good}"

if [[ "$query" == *"cnt_cip26"* ]]; then
  printf 'dex_pool_state\t10\n'
  printf 'dex_swap\t20\n'
  printf 'dex_orderbook_fill\t0\n'
  printf 'cnt_asset\t30\n'
  printf 'cnt_cip26\t12\n'
elif [[ "$query" == *"dex_pool_state_keys"* ]]; then
  case "$mode" in
    key_mismatch)
      printf 'dex_pool_state_keys\t10\t9\n'
      printf 'cnt_asset_keys\t30\t30\n'
      ;;
    *)
      printf 'dex_pool_state_keys\t10\t10\n'
      printf 'cnt_asset_keys\t30\t30\n'
      ;;
  esac
elif [[ "$query" == *"dex_swap_duplicate_groups"* ]]; then
  case "$mode" in
    duplicate_swaps)
      printf 'dex_swap_duplicate_groups\t1\n'
      printf 'dex_orderbook_fill_duplicate_groups\t0\n'
      ;;
    *)
      printf 'dex_swap_duplicate_groups\t0\n'
      printf 'dex_orderbook_fill_duplicate_groups\t0\n'
      ;;
  esac
elif [[ "$query" == *"GROUP BY expanded_source"* && "$query" == *"count() AS rows"* ]]; then
  printf 'cip25\t2\n'
  printf 'cip26\t3\n'
  printf 'cip68\t4\n'
elif [[ "$query" == *"metadata_keys"* ]]; then
  printf 'metadata_keys\t9\t9\n'
elif [[ "$query" == *"missing_decimals"* ]]; then
  case "$mode" in
    missing_cip68_decimals)
      printf 'cip26\t0\n'
      printf 'cip68\t2\n'
      ;;
    *)
      printf 'cip26\t0\n'
      printf 'cip68\t0\n'
      ;;
  esac
elif [[ "$query" == *"orphan_decimals"* ]]; then
  case "$mode" in
    orphan_decimals) printf '2\n' ;;
    *) printf '0\n' ;;
  esac
elif [[ "$query" == *"decimals_source AS source"* ]]; then
  case "$mode" in
    no_cip68_decimals_source) printf 'cip26\t3\n' ;;
    *)
      printf 'cip26\t3\n'
      printf 'cip68\t4\n'
      ;;
  esac
else
  echo "unexpected query: $query" >&2
  exit 2
fi
EOF
chmod +x "$fake_ch"

fake_curl="$TMP/curl"
cat >"$fake_curl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

out=""
url=""
expect_out=0
for arg in "$@"; do
  if [ "$expect_out" = "1" ]; then
    out="$arg"
    expect_out=0
    continue
  fi
  case "$arg" in
    -o) expect_out=1 ;;
    -o*) out="${arg#-o}" ;;
    --output=*) out="${arg#--output=}" ;;
    http://*|https://*) url="$arg" ;;
  esac
done

[ -n "$out" ] || { echo "missing curl output path" >&2; exit 2; }
[ -n "$url" ] || { echo "missing curl URL" >&2; exit 2; }
printf '%s\n' "$url" >>"${FAKE_PF_CURL_LOG:?}"

case "$url" in
  *clickhouse*) echo "unexpected clickhouse HTTP call in fake curl" >&2; exit 3 ;;
  */v1/cnt/tokens*)
    printf '[{"network":"mainnet","policy_id":"aa","asset_name":"bb","fingerprint":"asset1x","ticker":"TOK","name":"Token","decimals":6}]\n' >"$out"
    ;;
  */v1/cnt/token*)
    printf '[{"network":"mainnet","policy_id":"aa","asset_name":"bb","fingerprint":"asset1x","ticker":"TOK","name":"Token","decimals":6}]\n' >"$out"
    ;;
  */v1/dex/pairs*)
    printf '[{"network":"mainnet","pair":"ada|aa.bb","pair_label":"ADA/TOK"}]\n' >"$out"
    ;;
  */v1/dex/pools*)
    printf '[{"network":"mainnet","dex":"MINSWAP_V2","pool_id":"p","pair_label":"ADA/TOK"}]\n' >"$out"
    ;;
  */v1/dex/trades*)
    printf '[{"network":"mainnet","dex":"MINSWAP_V2","pool_id":"p","pair_label":"ADA/TOK","tx_id":"00"}]\n' >"$out"
    ;;
  *)
    echo "unexpected URL: $url" >&2
    exit 4
    ;;
esac

case "${FAKE_PF_CURL_MODE:-good}" in
  slow) printf '200\t9.000000\t42\n' ;;
  *) printf '200\t0.010000\t42\n' ;;
esac
EOF
chmod +x "$fake_curl"

run_guard() {
  FAKE_PF_QUERY_LOG="$TMP/queries.log" \
  FAKE_PF_CURL_LOG="$TMP/curl.log" \
  CLICKHOUSE_CLIENT_BIN="$fake_ch" \
  CURL_BIN="$fake_curl" \
    "$ROOT/scripts/projection-foundation-guard.sh" "$@"
}

out_dir="$TMP/good"
run_guard --network=mainnet --api-base=https://example.test --out-dir="$out_dir" --run-id=test_run \
  >"$TMP/good.out"
grep -F "projection-foundation guard passed: network=mainnet out_dir=$out_dir metadata_status=not_configured" \
  "$TMP/good.out" >/dev/null
grep -F "trim(ticker) != '' OR trim(name) != '' OR decimals != 0" "$TMP/queries.log" >/dev/null
grep -F 'metadata_status=not_configured' "$out_dir/evidence.properties" >/dev/null
grep -F 'dex_pool_state_rows=10' "$out_dir/evidence.properties" >/dev/null
grep -F 'cnt_cip26_rows=12' "$out_dir/evidence.properties" >/dev/null
test -s "$out_dir/public-route-timings.tsv"
grep -F 'https://example.test/v1/cnt/token?network=mainnet&policy=aa&name=bb' "$TMP/curl.log" >/dev/null

if run_guard --network=mainnet --api-base=https://example.test --out-dir="$TMP/no-table" \
  --require-source=cip25 >/dev/null 2>"$TMP/no-table.err"; then
  echo "expected required metadata source without metadata table to fail" >&2
  exit 1
fi
grep -F -- '--require-source/--require-decimals-source requires --metadata-table' "$TMP/no-table.err" >/dev/null

: >"$TMP/queries.log"
metadata_dir="$TMP/metadata"
run_guard --network=mainnet --api-base=https://example.test --out-dir="$metadata_dir" \
  --metadata-table=sentry.cnt_asset_metadata --require-source=cip25 --require-source=cip68 \
  --require-decimals-source=cip26 >"$TMP/metadata.out"
grep -F 'metadata_status=checked' "$metadata_dir/evidence.properties" >/dev/null
grep -F 'FROM sentry.cnt_asset_metadata' "$TMP/queries.log" >/dev/null
grep -F "splitByChar('+', source)" "$TMP/queries.log" >/dev/null
grep -F 'uniqExact(tuple(network, policy_id, asset_name)) AS keys' "$TMP/queries.log" >/dev/null
grep -F 'countIf(decimals_source = ' "$TMP/queries.log" >/dev/null
grep -F 'AS orphan_decimals' "$TMP/queries.log" >/dev/null
grep -F 'decimals_source AS source' "$TMP/queries.log" >/dev/null

# Optional decimals (a source-tagged row with NULL decimals) is CIP-faithful and must NOT fail:
# missing_cip68_decimals reports cip68 rows lacking decimals, yet cip26 decimals_source rows exist
# and there are no orphan decimals, so --require-decimals-source=cip26 passes.
FAKE_PF_CH_MODE=missing_cip68_decimals run_guard --network=mainnet \
  --api-base=https://example.test --out-dir="$TMP/optional-decimals" \
  --metadata-table=sentry.cnt_asset_metadata --require-decimals-source=cip26 \
  >/dev/null 2>"$TMP/optional-decimals.err"

# Capture proof: requiring a decimals source that never appears as a decimals_source must fail.
if FAKE_PF_CH_MODE=no_cip68_decimals_source run_guard --network=mainnet \
  --api-base=https://example.test --out-dir="$TMP/no-decimals-source" \
  --metadata-table=sentry.cnt_asset_metadata --require-decimals-source=cip68 \
  >/dev/null 2>"$TMP/no-decimals-source.err"; then
  echo "expected absent CIP-68 decimals_source to fail" >&2
  exit 1
fi
grep -F 'no rows with decimals_source=cip68' "$TMP/no-decimals-source.err" >/dev/null

# Integrity: a decimals value with no provenance must fail.
if FAKE_PF_CH_MODE=orphan_decimals run_guard --network=mainnet \
  --api-base=https://example.test --out-dir="$TMP/orphan-decimals" \
  --metadata-table=sentry.cnt_asset_metadata --require-decimals-source=cip26 \
  >/dev/null 2>"$TMP/orphan-decimals.err"; then
  echo "expected orphan decimals value to fail" >&2
  exit 1
fi
grep -F 'rows with a decimals value but no decimals_source' "$TMP/orphan-decimals.err" >/dev/null

if FAKE_PF_CH_MODE=duplicate_swaps run_guard --network=mainnet \
  --api-base=https://example.test --out-dir="$TMP/duplicate-swaps" \
  >/dev/null 2>"$TMP/duplicate-swaps.err"; then
  echo "expected duplicate dex_swap groups to fail" >&2
  exit 1
fi
grep -F 'duplicate append-only groups detected for dex_swap_duplicate_groups: 1' \
  "$TMP/duplicate-swaps.err" >/dev/null

if FAKE_PF_CURL_MODE=slow run_guard --network=mainnet --api-base=https://example.test \
  --out-dir="$TMP/slow" --max-route-ms=1000 >/dev/null 2>"$TMP/slow.err"; then
  echo "expected slow public route to fail" >&2
  exit 1
fi
grep -F 'public route cnt-tokens took 9000ms, over max 1000ms' "$TMP/slow.err" >/dev/null

if run_guard --network='mainnet;drop' --api-base=https://example.test --out-dir="$TMP/bad-network" \
  >/dev/null 2>"$TMP/bad-network.err"; then
  echo "expected invalid network to fail" >&2
  exit 1
fi
grep -F 'NETWORK must contain only lowercase letters, digits, underscores, or hyphens' \
  "$TMP/bad-network.err" >/dev/null

echo "projection-foundation-guard-test: ok"
