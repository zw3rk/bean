#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# One-shot ingest-box deploy for /v1/mempool have_verified_body (D-cloud verify-and-flag serving
# gate). The panels.ts query reads sentry.tx_identity (the enricher's VERIFIED tx set), so the table
# must exist + be fed BEFORE sentry-api-cf is deployed — this script does the ClickHouse half and
# then the wrangler deploy, in the right order.
#
#   1. apply cloud/sentry-api-cf/schema/tx-identity.sql   (CREATE TABLE, idempotent)
#   2. optionally bootstrap-load a tx_identity.jsonl        (verified rows → sentry.tx_identity)
#   3. verify the table + row count
#   4. wrangler deploy sentry-api-cf                        (opt-in, confirmed)
#
# The CONTINUOUS feed (new verified txs) is the enricher's job: after this, redeploy the JVM enricher
# (EnricherMain, colmena/manual) so its post-quarantine-split output keeps writing tx_identity.jsonl
# (verified only) and whatever ships those rows to ClickHouse also carries sentry.tx_identity. This
# script bootstraps + cuts over; it does not replace the ongoing loader.
#
# Env (ClickHouse write user — NOT the sentry_ro the Worker uses):
#   CLICKHOUSE_HTTP_URL      ClickHouse HTTP endpoint (default: https://intel.kalxas.com/clickhouse)
#   CLICKHOUSE_HTTP_USER     write user (default: sentry_anchor)
#   CLICKHOUSE_HTTP_PASSWORD write password (required; the CLICKHOUSE_WRITE_PASSWORD secret)
#   TX_IDENTITY_JSONL        optional path to a tx_identity.jsonl to bootstrap-load
#   DEPLOY_API               set to 1 to run `wrangler deploy` for sentry-api-cf after the CH steps
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SCHEMA="${REPO_ROOT}/cloud/sentry-api-cf/schema/tx-identity.sql"

CH_URL="${CLICKHOUSE_HTTP_URL:-https://intel.kalxas.com/clickhouse}"
CH_USER="${CLICKHOUSE_HTTP_USER:-sentry_anchor}"
CH_PASS="${CLICKHOUSE_HTTP_PASSWORD:-}"
CURL_BIN="${CURL_BIN:-curl}"

say() { printf '\033[1m%s\033[0m\n' "$*"; }
fail() { printf '\033[31m✗ %s\033[0m\n' "$*" >&2; exit 1; }

[ -f "$SCHEMA" ] || fail "schema not found: $SCHEMA"
[ -n "$CH_PASS" ] || fail "CLICKHOUSE_HTTP_PASSWORD (the write password) is required — export it first."
command -v "$CURL_BIN" >/dev/null 2>&1 || fail "curl not found (set CURL_BIN)"

# POST a query to ClickHouse's HTTP interface as the write user; stdin (if any) is appended (for the
# INSERT ... FORMAT JSONEachRow body). Fails closed on a non-2xx.
ch() {
  local query="$1"
  "$CURL_BIN" -fsS --max-time "${CLICKHOUSE_HTTP_TIMEOUT:-600}" \
    "${CH_URL%/}/?input_format_skip_unknown_fields=1&input_format_defaults_for_omitted_fields=1" \
    -H "X-ClickHouse-User: ${CH_USER}" \
    -H "X-ClickHouse-Key: ${CH_PASS}" \
    --data-binary @<(printf '%s\n' "$query"; [ -n "${2:-}" ] && cat "$2")
}

say "① apply schema → sentry.tx_identity (idempotent)"
ch "$(cat "$SCHEMA")" >/dev/null
say "  ✓ CREATE TABLE IF NOT EXISTS sentry.tx_identity applied"

if [ -n "${TX_IDENTITY_JSONL:-}" ]; then
  [ -f "$TX_IDENTITY_JSONL" ] || fail "TX_IDENTITY_JSONL not found: $TX_IDENTITY_JSONL"
  say "② bootstrap-load verified rows from $TX_IDENTITY_JSONL"
  # tx_identity.jsonl rows are {tx_cbor_sha256, tx_id, decoded}; the post-quarantine-split enricher
  # writes only verified rows. Guard anyway: load only decoded=true (skip_unknown drops `decoded`).
  tmp="$(mktemp)"; trap 'rm -f "$tmp"' EXIT
  grep -F '"decoded":true' "$TX_IDENTITY_JSONL" > "$tmp" || true
  ch "INSERT INTO sentry.tx_identity (tx_id, tx_cbor_sha256) FORMAT JSONEachRow" "$tmp" >/dev/null
  say "  ✓ loaded $(wc -l < "$tmp" | tr -d ' ') verified rows"
fi

say "③ verify"
exists="$(ch "EXISTS TABLE sentry.tx_identity FORMAT TabSeparated")"
[ "$exists" = "1" ] || fail "sentry.tx_identity does not exist after apply"
rows="$(ch "SELECT count() FROM sentry.tx_identity FORMAT TabSeparated")"
say "  ✓ sentry.tx_identity present, ${rows} row(s)"

if [ "${DEPLOY_API:-}" = "1" ]; then
  say "④ wrangler deploy sentry-api-cf"
  ( cd "${REPO_ROOT}/cloud/sentry-api-cf" && wrangler deploy )
  say "  ✓ sentry-api-cf deployed — /v1/mempool now serves have_verified_body"
else
  say "④ SKIPPED wrangler deploy (set DEPLOY_API=1 to run it once the table is fed)"
fi

cat <<'NEXT'

Next (owner, not scripted here):
  • Redeploy the JVM enricher (EnricherMain, colmena/manual) so its post-quarantine-split output
    keeps tx_identity.jsonl verified-only, and ensure the ongoing loader ships those rows into
    sentry.tx_identity (alongside block_contents) — this script only bootstraps + cuts over.
  • Then, if you did not pass DEPLOY_API=1, run: DEPLOY_API=1 scripts/sentry-deploy-verified-body.sh
NEXT
