#!/usr/bin/env bash
# Compare bean/Kalxas DEX pool JSON against a normalized oracle fixture.
#
# The oracle fixture intentionally has the same row shape as `/v1/dex/pools`, so operators can
# generate it from Minswap/TapTools/DexHunter without committing API keys or provider-specific code.
#
# Usage:
#   scripts/dex-pool-differential.sh https://sentry.kalxas.com/v1/dex/pools?network=mainnet oracle-pools.json
set -euo pipefail

if [ "$#" -ne 2 ]; then
  echo "usage: $0 <bean-dex-pools-url> <oracle-pools-json>" >&2
  exit 2
fi

URL="$1"
ORACLE="$2"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

normalize='
  sort_by(.pool_id)
  | map({
      dex,
      pool_id,
      asset_a,
      reserve_a: (.reserve_a | tostring),
      asset_b,
      reserve_b: (.reserve_b | tostring),
      fee_numerator,
      fee_denominator,
      bid_fee_numerator: (.bid_fee_numerator // .fee_numerator),
      bid_fee_denominator: (.bid_fee_denominator // .fee_denominator),
      ask_fee_numerator: (.ask_fee_numerator // .fee_numerator),
      ask_fee_denominator: (.ask_fee_denominator // .fee_denominator)
    })
'

curl -fsS "$URL" > "$TMP/bean.json"
jq "$normalize" "$TMP/bean.json" > "$TMP/bean.norm.json"
jq "$normalize" "$ORACLE" > "$TMP/oracle.norm.json"

if diff -u "$TMP/oracle.norm.json" "$TMP/bean.norm.json"; then
  echo "✓ DEX pool differential matched ${URL}"
else
  echo "✗ DEX pool differential mismatch for ${URL}" >&2
  exit 1
fi
