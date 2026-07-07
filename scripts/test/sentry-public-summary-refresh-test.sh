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
multi=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --query)
      shift
      query="${1:-}"
      ;;
    --multiquery) multi=1 ;;
  esac
  shift || true
done

if [ "$multi" = "1" ]; then
  cat >/dev/null
  printf 'multiquery\n---\n' >>"${FAKE_REFRESH_QUERY_LOG:?}"
  exit 0
fi

[ -n "$query" ] || { echo "missing query" >&2; exit 2; }
printf '%s\n---\n' "$query" >>"${FAKE_REFRESH_QUERY_LOG:?}"
EOF
chmod +x "$fake_ch"

FAKE_REFRESH_QUERY_LOG="$TMP/queries.log" \
CLICKHOUSE_CLIENT_BIN="$fake_ch" \
  "$ROOT/scripts/sentry-public-summary-refresh.sh" \
    --network=mainnet --top-limit=123 --apply-schema >"$TMP/out"

grep -F 'refresh: apply schema' "$TMP/out" >/dev/null
grep -F 'sentry public summaries refreshed: network=mainnet top_limit=123' "$TMP/out" >/dev/null
grep -F 'INSERT INTO sentry.cnt_asset_public_top' "$TMP/queries.log" >/dev/null
grep -F 'INSERT INTO sentry.dex_pair_summary' "$TMP/queries.log" >/dev/null
grep -F 'INSERT INTO sentry.dex_pool_public_top' "$TMP/queries.log" >/dev/null
grep -F "WHERE a.network = 'mainnet'" "$TMP/queries.log" >/dev/null
grep -F 'WHERE rank <= 123' "$TMP/queries.log" >/dev/null
grep -F "'' AS dex" "$TMP/queries.log" >/dev/null
grep -F 'dex AS dex_filter' "$TMP/queries.log" >/dev/null

if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/sentry-public-summary-refresh.sh" \
  --network='mainnet;drop' >/dev/null 2>"$TMP/bad-network.err"; then
  echo "expected invalid network to fail" >&2
  exit 1
fi
grep -F 'network must contain only lowercase letters' "$TMP/bad-network.err" >/dev/null

"$ROOT/scripts/sentry-public-summary-refresh.sh" --network=preview --top-limit=177 --dry-run \
  >"$TMP/dry-run.out"
grep -F 'network=preview' "$TMP/dry-run.out" >/dev/null
grep -F 'top_limit=177' "$TMP/dry-run.out" >/dev/null

if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/sentry-public-summary-refresh.sh" \
  --network=mainnet --top-limit=99 >/dev/null 2>"$TMP/bad-limit.err"; then
  echo "expected too-small top limit to fail" >&2
  exit 1
fi
grep -F 'top limit must be at least 100' "$TMP/bad-limit.err" >/dev/null

echo "sentry-public-summary-refresh-test: ok"
