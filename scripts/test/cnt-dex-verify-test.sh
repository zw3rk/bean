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

printf '%s\n---\n' "$query" >>"${FAKE_CH_QUERY_LOG:?}"

if [[ "$query" == *"assets_with_registry_metadata"* || "$query" == *"FROM sentry.cnt_asset FINAL"* && "$query" == *"trim(ticker)"* ]]; then
  if [[ "$query" != *"trim(ticker) != '' OR trim(name) != '' OR decimals != 0"* ]]; then
    echo "metadata predicate must trim ticker/name" >&2
    exit 9
  fi
fi

mode="${FAKE_CH_MODE:-good}"

if [[ "$query" == *"SELECT count() FROM sentry.dex_pool_state WHERE network"* ]]; then
  printf '1\n'
elif [[ "$query" == *"SELECT count() FROM sentry.dex_swap WHERE network"* ]]; then
  printf '1\n'
elif [[ "$query" == *"SELECT count() FROM sentry.dex_orderbook_fill WHERE network"* ]]; then
  printf '1\n'
elif [[ "$query" == *"SELECT count() FROM sentry.cnt_asset WHERE network"* ]]; then
  printf '1\n'
elif [[ "$query" == *"SELECT count()"* && "$query" == *"FROM sentry.cnt_asset FINAL"* && "$query" == *"trim(ticker)"* ]]; then
  case "$mode" in
    no_cip26) printf '0\n' ;;
    *) printf '1\n' ;;
  esac
elif [[ "$query" == *"SELECT count()"* && "$query" == *"FROM"* && "$query" == *"sentry.dex_swap"* && "$query" == *"HAVING count() > 1"* ]]; then
  case "$mode" in
    duplicate_swaps) printf '1\n' ;;
    *) printf '0\n' ;;
  esac
elif [[ "$query" == *"SELECT count()"* && "$query" == *"FROM"* && "$query" == *"sentry.dex_orderbook_fill"* && "$query" == *"HAVING count() > 1"* ]]; then
  case "$mode" in
    duplicate_fills) printf '1\n' ;;
    *) printf '0\n' ;;
  esac
else
  printf 'ok\n'
fi
EOF
chmod +x "$fake_ch"

write_export() {
  local dir="$1"
  mkdir -p "$dir"
  for table in dex_pool_state dex_swap dex_orderbook_fill cnt_asset; do
    printf '{"network":"mainnet"}\n' >"$dir/$table.jsonl"
  done
}

export_dir="$TMP/export"
write_export "$export_dir"

FAKE_CH_QUERY_LOG="$TMP/good.queries" PATH="$TMP:$PATH" CNTDEX="$export_dir" \
  REQUIRE_CIP26_METADATA=1 NETWORK=mainnet \
  "$ROOT/config/sentry-clickhouse/cnt-dex-verify.sh" >"$TMP/good.out"
grep -F 'JSONL vs ClickHouse row counts for mainnet' "$TMP/good.out" >/dev/null
grep -F "trim(ticker) != '' OR trim(name) != '' OR decimals != 0" "$TMP/good.queries" >/dev/null

if FAKE_CH_QUERY_LOG="$TMP/bad-network.queries" PATH="$TMP:$PATH" NETWORK='mainnet;drop' \
  "$ROOT/config/sentry-clickhouse/cnt-dex-verify.sh" >/dev/null 2>"$TMP/bad-network.err"; then
  echo "expected invalid network to fail" >&2
  exit 1
fi
grep -F 'NETWORK must contain only lowercase letters, digits, underscores, or hyphens' \
  "$TMP/bad-network.err" >/dev/null

if FAKE_CH_QUERY_LOG="$TMP/bad-require.queries" PATH="$TMP:$PATH" REQUIRE_CIP26_METADATA=maybe \
  "$ROOT/config/sentry-clickhouse/cnt-dex-verify.sh" >/dev/null 2>"$TMP/bad-require.err"; then
  echo "expected invalid REQUIRE_CIP26_METADATA to fail" >&2
  exit 1
fi
grep -F 'REQUIRE_CIP26_METADATA must be 0 or 1' "$TMP/bad-require.err" >/dev/null

if FAKE_CH_MODE=no_cip26 FAKE_CH_QUERY_LOG="$TMP/no-cip26.queries" PATH="$TMP:$PATH" \
  REQUIRE_CIP26_METADATA=1 NETWORK=mainnet \
  "$ROOT/config/sentry-clickhouse/cnt-dex-verify.sh" >/dev/null 2>"$TMP/no-cip26.err"; then
  echo "expected zero CIP-26 metadata to fail" >&2
  exit 1
fi
grep -F 'no CIP-26 metadata rows found for mainnet' "$TMP/no-cip26.err" >/dev/null
grep -F "trim(ticker) != '' OR trim(name) != '' OR decimals != 0" "$TMP/no-cip26.queries" >/dev/null

if FAKE_CH_MODE=duplicate_swaps FAKE_CH_QUERY_LOG="$TMP/duplicate-swaps.queries" PATH="$TMP:$PATH" \
  NETWORK=mainnet "$ROOT/config/sentry-clickhouse/cnt-dex-verify.sh" \
  >/dev/null 2>"$TMP/duplicate-swaps.err"; then
  echo "expected duplicate dex_swap groups to fail" >&2
  exit 1
fi
grep -F 'duplicate dex_swap groups detected: 1' "$TMP/duplicate-swaps.err" >/dev/null

if FAKE_CH_MODE=duplicate_fills FAKE_CH_QUERY_LOG="$TMP/duplicate-fills.queries" PATH="$TMP:$PATH" \
  NETWORK=mainnet "$ROOT/config/sentry-clickhouse/cnt-dex-verify.sh" \
  >/dev/null 2>"$TMP/duplicate-fills.err"; then
  echo "expected duplicate dex_orderbook_fill groups to fail" >&2
  exit 1
fi
grep -F 'duplicate dex_orderbook_fill groups detected: 1' "$TMP/duplicate-fills.err" >/dev/null

printf '{"network":"mainnet"}\n' >>"$export_dir/dex_swap.jsonl"
if FAKE_CH_QUERY_LOG="$TMP/row-mismatch.queries" PATH="$TMP:$PATH" CNTDEX="$export_dir" \
  NETWORK=mainnet "$ROOT/config/sentry-clickhouse/cnt-dex-verify.sh" \
  >/dev/null 2>"$TMP/row-mismatch.err"; then
  echo "expected row-count mismatch to fail" >&2
  exit 1
fi
grep -F 'row-count mismatch for dex_swap' "$TMP/row-mismatch.err" >/dev/null

echo "✓ cnt-dex-verify smoke"
