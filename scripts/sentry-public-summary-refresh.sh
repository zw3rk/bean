#!/usr/bin/env bash
# Refresh small public summary tables used by sentry-api hot list routes.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  cat >&2 <<'EOF'
usage: scripts/sentry-public-summary-refresh.sh [options] [-- clickhouse-client args...]

Options:
  --network=<net>       Network to refresh (default: $NETWORK or mainnet)
  --top-limit=<n>       Rows per public list/scope to materialize; must be >= Worker max 100 (default: 1000)
  --apply-schema        Apply config/sentry-clickhouse/schema.sql before refresh
  --dry-run             Print resolved options and SQL labels, do not execute
  -h, --help            Show this help

Environment:
  CLICKHOUSE_CLIENT_BIN Optional clickhouse-client path (default: clickhouse-client)

The script is append/replace-by-rank safe for the small public ReplacingMergeTree tables. Worker
queries read these tables with FINAL and rank limits, so repeated refreshes replace rank rows without
request-time scans over cnt_asset or dex_pool_state.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

NETWORK="${NETWORK:-mainnet}"
TOP_LIMIT="${TOP_LIMIT:-1000}"
APPLY_SCHEMA=0
DRY_RUN=0
CH_ARGS=()

while [ "$#" -gt 0 ]; do
  case "$1" in
    --network=*) NETWORK="${1#--network=}" ;;
    --top-limit=*) TOP_LIMIT="${1#--top-limit=}" ;;
    --apply-schema) APPLY_SCHEMA=1 ;;
    --dry-run) DRY_RUN=1 ;;
    -h|--help)
      usage
      exit 0
      ;;
    --)
      shift
      CH_ARGS=("$@")
      break
      ;;
    *)
      usage
      fail "unknown argument: $1"
      ;;
  esac
  shift
done

case "$NETWORK" in
  ""|*[!a-z0-9_-]*) fail "network must contain only lowercase letters, digits, underscores, or hyphens" ;;
esac
case "$TOP_LIMIT" in
  ""|*[!0-9]*) fail "top limit must be a positive integer" ;;
  0) fail "top limit must be positive" ;;
esac
[ "$TOP_LIMIT" -ge 100 ] || fail "top limit must be at least 100 (the Worker public list max)"

CLICKHOUSE_CLIENT_BIN="${CLICKHOUSE_CLIENT_BIN:-clickhouse-client}"
CH=("$CLICKHOUSE_CLIENT_BIN" "${CH_ARGS[@]}")

quote_sql() {
  printf '%s' "$1" | sed "s/'/''/g"
}

NET_SQL="$(quote_sql "$NETWORK")"

print_plan() {
  cat <<EOF
network=$NETWORK
top_limit=$TOP_LIMIT
apply_schema=$APPLY_SCHEMA
clickhouse_client_bin=$CLICKHOUSE_CLIENT_BIN
EOF
}

run_sql() {
  local label="$1"
  local sql="$2"
  echo "refresh: $label"
  if [ "$DRY_RUN" = "1" ]; then
    return
  fi
  "${CH[@]}" --query "$sql"
}

if [ "$DRY_RUN" = "1" ]; then
  print_plan
else
  command -v "$CLICKHOUSE_CLIENT_BIN" >/dev/null || fail "clickhouse-client binary not found: $CLICKHOUSE_CLIENT_BIN"
fi

if [ "$APPLY_SCHEMA" = "1" ]; then
  echo "refresh: apply schema"
  if [ "$DRY_RUN" != "1" ]; then
    "${CH[@]}" --multiquery <"$ROOT/config/sentry-clickhouse/schema.sql"
  fi
fi

run_sql "cnt_asset_public_top" "
INSERT INTO sentry.cnt_asset_public_top
  (network, rank, policy_id, asset_name, fingerprint, supply, holder_count, first_mint_slot,
   ticker, decimals, name, metadata_sources, name_source, ticker_source, decimals_source)
SELECT network, toUInt32(rank) AS rank, policy_id, asset_name, fingerprint, supply,
       holder_count, first_mint_slot, ticker, decimals, name, metadata_sources,
       name_source, ticker_source, decimals_source
FROM (
  SELECT row_number() OVER (ORDER BY a.holder_count DESC, a.supply DESC, a.policy_id, a.asset_name) AS rank,
         a.network AS network, a.policy_id AS policy_id, a.asset_name AS asset_name,
         a.fingerprint AS fingerprint, a.supply AS supply, a.holder_count AS holder_count,
         a.first_mint_slot AS first_mint_slot,
         if(m.policy_id = '', a.ticker, ifNull(nullIf(m.ticker, ''), a.ticker)) AS ticker,
         if(m.policy_id = '', a.decimals, ifNull(m.decimals, a.decimals)) AS decimals,
         if(m.policy_id = '', a.name, ifNull(nullIf(m.name, ''), a.name)) AS name,
         if(m.policy_id = '', '', ifNull(m.metadata_sources, '')) AS metadata_sources,
         if(m.policy_id = '', '', ifNull(m.name_source, '')) AS name_source,
         if(m.policy_id = '', '', ifNull(m.ticker_source, '')) AS ticker_source,
         if(m.policy_id = '', '', ifNull(m.decimals_source, '')) AS decimals_source
  FROM sentry.cnt_asset FINAL AS a
  LEFT JOIN sentry.cnt_asset_metadata FINAL AS m
    ON m.network = a.network AND m.policy_id = a.policy_id AND m.asset_name = a.asset_name
  WHERE a.network = '$NET_SQL'
)
WHERE rank <= $TOP_LIMIT"

run_sql "dex_pair_summary" "
INSERT INTO sentry.dex_pair_summary
  (network, dex, rank, asset_a, asset_b, pool_count, reserve_a, reserve_b, dec_a, dec_b,
   dec_a_approx, dec_b_approx, price_ab, price_ba, price_approx)
WITH pairs AS (
  SELECT network, '' AS dex, asset_a, asset_b, count() AS pool_count,
         sum(reserve_a) AS reserve_a_raw, sum(reserve_b) AS reserve_b_raw
  FROM sentry.dex_pool_state FINAL
  WHERE network = '$NET_SQL'
  GROUP BY network, asset_a, asset_b
  UNION ALL
  SELECT network, dex, asset_a, asset_b, count() AS pool_count,
         sum(reserve_a) AS reserve_a_raw, sum(reserve_b) AS reserve_b_raw
  FROM sentry.dex_pool_state FINAL
  WHERE network = '$NET_SQL'
  GROUP BY network, dex, asset_a, asset_b
),
dec AS (
  SELECT network, concat(policy_id, '.', asset_name) AS asset_id, any(decimals) AS decimals
  FROM sentry.cnt_asset
  WHERE (network, policy_id, asset_name) IN (
    SELECT network, substring(a, 1, 56), substring(a, 58)
    FROM (SELECT network, asset_a AS a FROM pairs UNION ALL SELECT network, asset_b FROM pairs)
    WHERE a NOT IN ('lovelace', 'ada') AND position(a, '.') > 0
  )
  GROUP BY network, asset_id
)
SELECT network, dex, toUInt32(rank) AS rank, asset_a, asset_b, pool_count,
       reserve_a_raw AS reserve_a, reserve_b_raw AS reserve_b, dec_a, dec_b,
       dec_a_approx, dec_b_approx, price_ab, price_ba, price_approx
FROM (
  SELECT p.network AS network, p.dex AS dex,
         row_number() OVER (
           PARTITION BY p.network, p.dex
           ORDER BY p.pool_count DESC, p.reserve_a_raw DESC, p.asset_a, p.asset_b
         ) AS rank,
         p.asset_a AS asset_a, p.asset_b AS asset_b, p.pool_count AS pool_count,
         p.reserve_a_raw AS reserve_a_raw, p.reserve_b_raw AS reserve_b_raw,
         if(p.asset_a IN ('lovelace', 'ada'), 6, ta.decimals) AS dec_a,
         if(p.asset_b IN ('lovelace', 'ada'), 6, tb.decimals) AS dec_b,
         if(p.asset_a NOT IN ('lovelace', 'ada') AND ta.asset_id = '', 1, 0) AS dec_a_approx,
         if(p.asset_b NOT IN ('lovelace', 'ada') AND tb.asset_id = '', 1, 0) AS dec_b_approx,
         if(p.reserve_a_raw > 0,
            (toFloat64(p.reserve_b_raw) / pow(10.0, if(p.asset_b IN ('lovelace', 'ada'), 6.0, toFloat64(ifNull(tb.decimals, 0))))) /
            (toFloat64(p.reserve_a_raw) / pow(10.0, if(p.asset_a IN ('lovelace', 'ada'), 6.0, toFloat64(ifNull(ta.decimals, 0))))),
            0.0) AS price_ab,
         if(p.reserve_b_raw > 0,
            (toFloat64(p.reserve_a_raw) / pow(10.0, if(p.asset_a IN ('lovelace', 'ada'), 6.0, toFloat64(ifNull(ta.decimals, 0))))) /
            (toFloat64(p.reserve_b_raw) / pow(10.0, if(p.asset_b IN ('lovelace', 'ada'), 6.0, toFloat64(ifNull(tb.decimals, 0))))),
            0.0) AS price_ba,
         if((p.asset_a NOT IN ('lovelace', 'ada') AND ta.asset_id = '') OR
            (p.asset_b NOT IN ('lovelace', 'ada') AND tb.asset_id = ''), 1, 0) AS price_approx
  FROM pairs p
  LEFT JOIN dec ta ON ta.network = p.network AND ta.asset_id = p.asset_a
  LEFT JOIN dec tb ON tb.network = p.network AND tb.asset_id = p.asset_b
)
WHERE rank <= $TOP_LIMIT"

run_sql "dex_pool_public_top" "
INSERT INTO sentry.dex_pool_public_top
  (network, dex_filter, rank, dex, pool_id, asset_a, reserve_a, asset_b, reserve_b,
   fee_numerator, fee_denominator, bid_fee_numerator, bid_fee_denominator,
   ask_fee_numerator, ask_fee_denominator, slot_no, block_no, tx_id)
WITH pool_rows AS (
  SELECT network, '' AS dex_filter, dex, pool_id, asset_a, reserve_a, asset_b, reserve_b,
         fee_numerator, fee_denominator, bid_fee_numerator, bid_fee_denominator,
         ask_fee_numerator, ask_fee_denominator, slot_no, block_no, tx_id
  FROM sentry.dex_pool_state FINAL
  WHERE network = '$NET_SQL'
  UNION ALL
  SELECT network, dex AS dex_filter, dex, pool_id, asset_a, reserve_a, asset_b, reserve_b,
         fee_numerator, fee_denominator, bid_fee_numerator, bid_fee_denominator,
         ask_fee_numerator, ask_fee_denominator, slot_no, block_no, tx_id
  FROM sentry.dex_pool_state FINAL
  WHERE network = '$NET_SQL'
)
SELECT network, dex_filter, toUInt32(rank) AS rank, dex, pool_id, asset_a, reserve_a,
       asset_b, reserve_b, fee_numerator, fee_denominator, bid_fee_numerator,
       bid_fee_denominator, ask_fee_numerator, ask_fee_denominator, slot_no, block_no, tx_id
FROM (
  SELECT *,
         row_number() OVER (
           PARTITION BY network, dex_filter
           ORDER BY reserve_a DESC, pool_id
         ) AS rank
  FROM pool_rows
)
WHERE rank <= $TOP_LIMIT"

echo "sentry public summaries refreshed: network=$NETWORK top_limit=$TOP_LIMIT"
