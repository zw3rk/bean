#!/usr/bin/env bash
# Load captured bean-sentry data into ClickHouse (lode/plan/bean-sentry-infrastructure.md §3).
# The ingest's events.jsonl and the enricher's block_contents.jsonl / tx_identity.jsonl load
# directly via FORMAT JSONEachRow — the schema column names match the JSON keys.
#
# Usage:
#   config/sentry-clickhouse/load.sh [INGEST_DATA_DIR] [ENRICHED_DIR] [-- extra clickhouse-client args]
# e.g.
#   config/sentry-clickhouse/load.sh sentry-ingest-data sentry-enriched
#   config/sentry-clickhouse/load.sh sentry-ingest-data sentry-enriched -- --host ch.example --secure
set -euo pipefail

DATA="${1:-sentry-ingest-data}"
ENR="${2:-sentry-enriched}"
shift "$(( $# > 2 ? 2 : $# ))" || true
[ "${1:-}" = "--" ] && shift || true
CH=(clickhouse-client "$@")
HERE="$(cd "$(dirname "$0")" && pwd)"

echo "▸ applying schema"
"${CH[@]}" --multiquery < "$HERE/schema.sql"

# The nested per-event payload object is stored as a JSON String.
JSON_OBJ_AS_STR="--input_format_json_read_objects_as_strings=1"

load() { # table file [extra-settings]
  if [ -f "$2" ]; then
    echo "▸ loading $2 → sentry.$1"
    "${CH[@]}" ${3:-} --query "INSERT INTO sentry.$1 FORMAT JSONEachRow" < "$2"
  fi
}

load events         "$DATA/events.jsonl" "$JSON_OBJ_AS_STR"
load block_contents "$ENR/block_contents.jsonl"
load tx_identity    "$ENR/tx_identity.jsonl"
echo "✓ loaded. Try the queries in $HERE/queries.sql"
