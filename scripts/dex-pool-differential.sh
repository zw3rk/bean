#!/usr/bin/env bash
# Compare bean/Kalxas DEX pool JSON against a normalized oracle fixture.
#
# The oracle fixture intentionally has the same row shape as `/v1/dex/pools`, so operators can
# generate it from Minswap/TapTools/DexHunter without committing API keys or provider-specific code.
#
# Usage:
#   scripts/dex-pool-differential.sh https://sentry.kalxas.com/v1/dex/pools?network=mainnet oracle-pools.json
set -euo pipefail

fail() {
  echo "error: $*" >&2
  exit 1
}

if [ "$#" -ne 2 ]; then
  echo "usage: $0 <bean-dex-pools-url> <oracle-pools-json>" >&2
  exit 2
fi

URL="$1"
ORACLE="$2"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
CURL_TIMEOUT="${DEX_POOL_DIFF_TIMEOUT:-30}"

command -v curl >/dev/null || fail "curl is required"
command -v jq >/dev/null || fail "jq is required"
[ -r "$ORACLE" ] || fail "oracle pools JSON is not readable: $ORACLE"

# shellcheck disable=SC2016
normalize='
  def required_string($field):
    .[$field] as $value
    | if ($value | type) == "string" and ($value | length) > 0
      then $value
      else error("missing " + $field)
      end;
  def required_uint($field):
    .[$field] as $value
    | if $value != null and (($value | tostring) | test("^[0-9]+$"))
      then ($value | tostring)
      else error("missing " + $field)
      end;
  def required_positive_uint($field):
    .[$field] as $value
    | if $value != null and (($value | tostring) | test("^[1-9][0-9]*$"))
      then ($value | tostring)
      else error("missing " + $field)
      end;
  def optional_uint_or($field; $fallback):
    if has($field) and .[$field] != null
    then
      .[$field] as $value
      | if (($value | tostring) | test("^[0-9]+$"))
        then ($value | tostring)
        else error("invalid " + $field)
        end
    else $fallback
    end;
  def optional_positive_uint_or($field; $fallback):
    if has($field) and .[$field] != null
    then
      .[$field] as $value
      | if (($value | tostring) | test("^[1-9][0-9]*$"))
        then ($value | tostring)
        else error("invalid " + $field)
        end
    else $fallback
    end;
  if type != "array" then error("payload is not an array")
  elif length == 0 then error("payload is empty")
  else .
  end
  | map(
      required_string("dex") as $dex
      | required_string("pool_id") as $pool_id
      | required_string("asset_a") as $asset_a
      | required_uint("reserve_a") as $reserve_a
      | required_string("asset_b") as $asset_b
      | required_uint("reserve_b") as $reserve_b
      | required_uint("fee_numerator") as $fee_numerator
      | required_positive_uint("fee_denominator") as $fee_denominator
      | {
          dex: $dex,
          pool_id: $pool_id,
          asset_a: $asset_a,
          reserve_a: $reserve_a,
          asset_b: $asset_b,
          reserve_b: $reserve_b,
          fee_numerator: $fee_numerator,
          fee_denominator: $fee_denominator,
          bid_fee_numerator: optional_uint_or("bid_fee_numerator"; $fee_numerator),
          bid_fee_denominator: optional_positive_uint_or("bid_fee_denominator"; $fee_denominator),
          ask_fee_numerator: optional_uint_or("ask_fee_numerator"; $fee_numerator),
          ask_fee_denominator: optional_positive_uint_or("ask_fee_denominator"; $fee_denominator)
        }
    )
  | sort_by(.pool_id)
'

curl -fsS --max-time "$CURL_TIMEOUT" "$URL" >"$TMP/bean.json"
jq -e "$normalize" "$TMP/bean.json" >"$TMP/bean.norm.json" \
  || fail "bean DEX pool payload is invalid"
jq -e "$normalize" "$ORACLE" >"$TMP/oracle.norm.json" \
  || fail "oracle DEX pool payload is invalid"

if diff -u "$TMP/oracle.norm.json" "$TMP/bean.norm.json"; then
  echo "✓ DEX pool differential matched ${URL}"
else
  echo "✗ DEX pool differential mismatch for ${URL}" >&2
  exit 1
fi
