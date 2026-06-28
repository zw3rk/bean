#!/usr/bin/env bash
# Verify CNT/DEX ClickHouse tables after loading `:bean-index:cntDexExport` output.
#
# Usage:
#   NETWORK=mainnet config/sentry-clickhouse/cnt-dex-verify.sh [-- extra clickhouse-client args]
#   NETWORK=mainnet config/sentry-clickhouse/cnt-dex-verify.sh -- --host 10.0.40.1 --port 9000
#   NETWORK=mainnet CNTDEX=sentry-cnt-dex config/sentry-clickhouse/cnt-dex-verify.sh -- --host 10.0.40.1
#   NETWORK=mainnet REQUIRE_CIP26_METADATA=1 config/sentry-clickhouse/cnt-dex-verify.sh -- --host 10.0.40.1
set -euo pipefail

NETWORK="${NETWORK:-mainnet}"
CNTDEX="${CNTDEX:-}"
REQUIRE_CIP26_METADATA="${REQUIRE_CIP26_METADATA:-0}"
[ "${1:-}" = "--" ] && shift || true
CH=(clickhouse-client "$@")

case "$NETWORK" in
  (""|*[!a-z0-9_-]*)
    echo "NETWORK must contain only lowercase letters, digits, underscores, or hyphens" >&2
    exit 2
    ;;
esac
case "$REQUIRE_CIP26_METADATA" in
  0|1) ;;
  *)
    echo "REQUIRE_CIP26_METADATA must be 0 or 1" >&2
    exit 2
    ;;
esac

if [ -n "$CNTDEX" ]; then
  echo "▸ JSONL vs ClickHouse row counts for ${NETWORK}"
  for table in dex_pool_state dex_swap dex_orderbook_fill cnt_asset; do
    file="$CNTDEX/$table.jsonl"
    if [ -f "$file" ]; then
      file_rows="$(wc -l < "$file" | tr -d ' ')"
      ch_rows="$("${CH[@]}" --query "SELECT count() FROM sentry.${table} WHERE network = '${NETWORK}'")"
      printf '%-15s file=%s clickhouse=%s\n' "$table" "$file_rows" "$ch_rows"
      if [ "$file_rows" != "$ch_rows" ]; then
        echo "row-count mismatch for $table" >&2
        exit 1
      fi
    fi
  done
fi

q() {
  echo "▸ $1"
  "${CH[@]}" --query "$2"
}

q "CNT/DEX row counts for ${NETWORK}" "
SELECT 'dex_pool_state FINAL' AS table, count() AS rows FROM sentry.dex_pool_state FINAL WHERE network = '${NETWORK}'
UNION ALL SELECT 'dex_swap', count() FROM sentry.dex_swap WHERE network = '${NETWORK}'
UNION ALL SELECT 'dex_orderbook_fill', count() FROM sentry.dex_orderbook_fill WHERE network = '${NETWORK}'
UNION ALL SELECT 'cnt_asset FINAL', count() FROM sentry.cnt_asset FINAL WHERE network = '${NETWORK}'
FORMAT PrettyCompact"

q "latest DEX pool/swap slots for ${NETWORK}" "
SELECT 'dex_pool_state FINAL' AS table, max(slot_no) AS max_slot, max(block_no) AS max_block FROM sentry.dex_pool_state FINAL WHERE network = '${NETWORK}'
UNION ALL SELECT 'dex_swap', max(slot_no), max(block_no) FROM sentry.dex_swap WHERE network = '${NETWORK}'
UNION ALL SELECT 'dex_orderbook_fill', max(slot_no), max(block_no) FROM sentry.dex_orderbook_fill WHERE network = '${NETWORK}'
FORMAT PrettyCompact"

q "CNT asset freshness for ${NETWORK}" "
SELECT count() AS assets, max(updated_at) AS newest_update FROM sentry.cnt_asset WHERE network = '${NETWORK}'
FORMAT PrettyCompact"

q "CNT registry metadata coverage for ${NETWORK}" "
SELECT count() AS assets_with_registry_metadata
FROM sentry.cnt_asset FINAL
WHERE network = '${NETWORK}' AND (trim(ticker) != '' OR trim(name) != '' OR decimals != 0)
FORMAT PrettyCompact"

if [ "$REQUIRE_CIP26_METADATA" = "1" ]; then
  metadata_rows="$("${CH[@]}" --query "
SELECT count()
FROM sentry.cnt_asset FINAL
WHERE network = '${NETWORK}' AND (trim(ticker) != '' OR trim(name) != '' OR decimals != 0)
")"
  if [ "$metadata_rows" = "0" ]; then
    echo "no CIP-26 metadata rows found for $NETWORK; rerun cntDexExport with --cip26-dir" >&2
    exit 1
  fi
fi

q "duplicate dex_swap rows that would inflate volume" "
SELECT network, dex, pool_id, tx_id, slot_no, order_ref, count() AS copies
FROM sentry.dex_swap
WHERE network = '${NETWORK}'
GROUP BY network, dex, pool_id, tx_id, slot_no, order_ref
HAVING copies > 1
ORDER BY copies DESC, slot_no DESC
LIMIT 20
FORMAT PrettyCompact"

duplicate_swaps="$("${CH[@]}" --query "
SELECT count()
FROM
(
  SELECT network, dex, pool_id, tx_id, slot_no, order_ref
  FROM sentry.dex_swap
  WHERE network = '${NETWORK}'
  GROUP BY network, dex, pool_id, tx_id, slot_no, order_ref
  HAVING count() > 1
)")"
if [ "$duplicate_swaps" != "0" ]; then
  echo "duplicate dex_swap groups detected: $duplicate_swaps" >&2
  exit 1
fi

q "duplicate dex_orderbook_fill rows that would inflate fills" "
SELECT network, dex, tx_id, order_ref, fill_index, max(slot_no) AS max_slot, count() AS copies
FROM sentry.dex_orderbook_fill
WHERE network = '${NETWORK}'
GROUP BY network, dex, tx_id, order_ref, fill_index
HAVING copies > 1
ORDER BY copies DESC, max_slot DESC
LIMIT 20
FORMAT PrettyCompact"

duplicate_fills="$("${CH[@]}" --query "
SELECT count()
FROM
(
  SELECT network, dex, tx_id, order_ref, fill_index
  FROM sentry.dex_orderbook_fill
  WHERE network = '${NETWORK}'
  GROUP BY network, dex, tx_id, order_ref, fill_index
  HAVING count() > 1
)")"
if [ "$duplicate_fills" != "0" ]; then
  echo "duplicate dex_orderbook_fill groups detected: $duplicate_fills" >&2
  exit 1
fi

q "daily volume rows for ${NETWORK}" "
SELECT network, pair, day, toString(ada_volume) AS ada_volume, trades
FROM sentry.dex_volume_daily
WHERE network = '${NETWORK}'
ORDER BY day DESC, ada_volume DESC
LIMIT 20
FORMAT PrettyCompact"
