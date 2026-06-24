#!/usr/bin/env bash
# Refresh sentry.pool_dim tickers (#10): run the enrichment (Koios for mainnet/preprod + on-chain
# metadata anchors for preview & any Koios gaps) and load the result into ClickHouse in one shot.
# Idempotent — sentry.pool_dim is a ReplacingMergeTree keyed by (network, pool_id, valid_from_epoch),
# so re-running only refreshes tickers. Designed to be the single command a cron / systemd timer
# invokes, e.g. hourly on the intel box:
#   0 * * * *  ROPASS=<sentry_ro password> config/sentry-clickhouse/pool-dim-refresh.sh
#
# Usage:
#   ROPASS=<sentry_ro password> config/sentry-clickhouse/pool-dim-refresh.sh [-- extra clickhouse-client args]
# e.g.
#   ROPASS=… config/sentry-clickhouse/pool-dim-refresh.sh -- --host ch.example --secure
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
[ "${1:-}" = "--" ] && shift || true
CH=(clickhouse-client "$@")

TMP="$(mktemp)"
trap 'rm -f "$TMP"' EXIT

echo "▸ resolving pool tickers (koios + on-chain anchors)"
node "$HERE/pool-dim.mjs" "$TMP"

echo "▸ loading → sentry.pool_dim"
"${CH[@]}" --input_format_skip_unknown_fields=1 \
  --query "INSERT INTO sentry.pool_dim FORMAT JSONEachRow" < "$TMP"

echo "✓ pool_dim refreshed"
