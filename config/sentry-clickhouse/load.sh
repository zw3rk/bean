#!/usr/bin/env bash
# Load captured bean-sentry data into ClickHouse (lode/plan/bean-sentry-infrastructure.md §3).
# The ingest's events.jsonl and the enricher's block_contents.jsonl / tx_identity.jsonl load
# directly via FORMAT JSONEachRow — the schema column names match the JSON keys.
#
# Usage:
#   config/sentry-clickhouse/load.sh [INGEST_DATA_DIR] [ENRICHED_DIR] [FORKS_DIR] [VALIDATED_DIR] [CNT_DEX_DIR] [-- extra clickhouse-client args]
# e.g.
#   config/sentry-clickhouse/load.sh sentry-ingest-data sentry-enriched sentry-forks sentry-validated
#   config/sentry-clickhouse/load.sh sentry-ingest-data sentry-enriched sentry-forks sentry-validated sentry-cnt-dex -- --host ch.example --secure
set -euo pipefail

pos=()
while [ "$#" -gt 0 ] && [ "${1:-}" != "--" ] && [ "${#pos[@]}" -lt 5 ]; do
  pos+=("$1")
  shift
done

DATA="${pos[0]:-sentry-ingest-data}"
ENR="${pos[1]:-sentry-enriched}"
FORKS="${pos[2]:-sentry-forks}"
VALID="${pos[3]:-sentry-validated}"
CNTDEX="${pos[4]:-sentry-cnt-dex}"
[ "${1:-}" = "--" ] && shift || true
CH=(clickhouse-client "$@")
HERE="$(cd "$(dirname "$0")" && pwd)"

echo "▸ applying schema"
"${CH[@]}" --multiquery < "$HERE/schema.sql"

# The nested per-event payload object is stored as a JSON String.
JSON_OBJ_AS_STR="--input_format_json_read_objects_as_strings=1"
JSON_DEFAULTS="--input_format_defaults_for_omitted_fields=1"

load() { # table file [extra-settings]
  if [ -f "$2" ]; then
    echo "▸ loading $2 → sentry.$1"
    if [ -n "${3:-}" ]; then
      "${CH[@]}" "$3" --query "INSERT INTO sentry.$1 FORMAT JSONEachRow" < "$2"
    else
      "${CH[@]}" --query "INSERT INTO sentry.$1 FORMAT JSONEachRow" < "$2"
    fi
  fi
}

load events         "$DATA/events.jsonl" "$JSON_OBJ_AS_STR"
load block_contents "$ENR/block_contents.jsonl"
load tx_identity    "$ENR/tx_identity.jsonl"
# Workstream C fork-resolution outputs (forktracker fork_events.jsonl / fork_branch.jsonl).
load fork_events    "$FORKS/fork_events.jsonl"
load fork_branch    "$FORKS/fork_branch.jsonl"
# Quarantined validator outputs (ADR-0025). The deep dry-run validator (sentry-validator) emits the
# tx-level tx_validation_result; the param-free block-level SentryValidator emits block_validation_result
# + tx_double_spend. All three load via JSONEachRow (keys match the schema columns).
load tx_validation_result    "$VALID/tx_validation_result.jsonl"
load block_validation_result "$VALID/block_validation_result.jsonl"
load tx_double_spend         "$VALID/tx_double_spend.jsonl"
# CNT/DEX analytics produced by `gradle :bean-index:cntDexExport`. The exporter overwrites its
# JSONL files atomically; operators should still avoid re-loading the same dex_swap file into an
# already-populated ClickHouse table because sentry.dex_swap is append-only.
load dex_pool_state "$CNTDEX/dex_pool_state.jsonl" "$JSON_DEFAULTS"
load dex_pair_summary "$CNTDEX/dex_pair_summary.jsonl" "$JSON_DEFAULTS"
load dex_pool_public_top "$CNTDEX/dex_pool_public_top.jsonl" "$JSON_DEFAULTS"
load dex_swap       "$CNTDEX/dex_swap.jsonl" "$JSON_DEFAULTS"
load dex_orderbook_fill "$CNTDEX/dex_orderbook_fill.jsonl" "$JSON_DEFAULTS"
load cnt_asset      "$CNTDEX/cnt_asset.jsonl" "$JSON_DEFAULTS"
load cnt_asset_public_top "$CNTDEX/cnt_asset_public_top.jsonl" "$JSON_DEFAULTS"
echo "✓ loaded. Try the queries in $HERE/queries.sql"
