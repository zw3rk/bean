#!/usr/bin/env bash
# Smoke-test the provider-neutral DEX pool differential harness.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

cat > "$TMP/oracle.json" <<'JSON'
[
  {
    "dex": "MINSWAP_V2",
    "pool_id": "p",
    "asset_a": "lovelace",
    "reserve_a": "1",
    "asset_b": "aa.bb",
    "reserve_b": "2",
    "fee_numerator": 30,
    "fee_denominator": 10000,
    "bid_fee_numerator": 30,
    "bid_fee_denominator": 10000,
    "ask_fee_numerator": 40,
    "ask_fee_denominator": 10000
  },
  {
    "dex": "WINGRIDERS_V2",
    "pool_id": "dec347c549f618e80d97682b5b4c6985256503bbb3f3955831f5679cdb8de72f",
    "asset_a": "lovelace",
    "reserve_a": "42875771403",
    "asset_b": "c0ee29a85b13209423b10447d3c2e6a50641a15c57770e27cb9d5073.57696e67526964657273",
    "reserve_b": "1974403497013",
    "fee_numerator": 35,
    "fee_denominator": 10000
  }
]
JSON

cat > "$TMP/bean-match.json" <<'JSON'
[
  {
    "dex": "MINSWAP_V2",
    "pool_id": "p",
    "asset_a": "lovelace",
    "reserve_a": 1,
    "asset_b": "aa.bb",
    "reserve_b": "2",
    "fee_numerator": 30,
    "fee_denominator": 10000,
    "bid_fee_numerator": 30,
    "bid_fee_denominator": 10000,
    "ask_fee_numerator": 40,
    "ask_fee_denominator": 10000,
    "slot_no": 1
  },
  {
    "dex": "WINGRIDERS_V2",
    "pool_id": "dec347c549f618e80d97682b5b4c6985256503bbb3f3955831f5679cdb8de72f",
    "asset_a": "lovelace",
    "reserve_a": 42875771403,
    "asset_b": "c0ee29a85b13209423b10447d3c2e6a50641a15c57770e27cb9d5073.57696e67526964657273",
    "reserve_b": "1974403497013",
    "fee_numerator": 35,
    "fee_denominator": 10000,
    "slot_no": 13596505
  }
]
JSON

cat > "$TMP/bean-mismatch.json" <<'JSON'
[
  {
    "dex": "MINSWAP_V2",
    "pool_id": "p",
    "asset_a": "lovelace",
    "reserve_a": 1,
    "asset_b": "aa.bb",
    "reserve_b": "2",
    "fee_numerator": 30,
    "fee_denominator": 10000,
    "bid_fee_numerator": 30,
    "bid_fee_denominator": 10000,
    "ask_fee_numerator": 40,
    "ask_fee_denominator": 10000
  },
  {
    "dex": "WINGRIDERS_V2",
    "pool_id": "dec347c549f618e80d97682b5b4c6985256503bbb3f3955831f5679cdb8de72f",
    "asset_a": "lovelace",
    "reserve_a": 42875771403,
    "asset_b": "c0ee29a85b13209423b10447d3c2e6a50641a15c57770e27cb9d5073.57696e67526964657273",
    "reserve_b": "1974403497014",
    "fee_numerator": 35,
    "fee_denominator": 10000
  }
]
JSON

"$ROOT/scripts/dex-pool-differential.sh" "file://$TMP/bean-match.json" "$TMP/oracle.json" >/dev/null

if "$ROOT/scripts/dex-pool-differential.sh" "file://$TMP/bean-mismatch.json" "$TMP/oracle.json" >/dev/null 2>&1; then
  echo "expected mismatch to fail" >&2
  exit 1
fi

echo "✓ dex-pool-differential smoke"
