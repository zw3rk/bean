#!/usr/bin/env bash
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>, zw3rk pte. ltd.
# SPDX-License-Identifier: Apache-2.0
#
# Post-deploy live-ClickHouse smoke gate for the observatory API Worker.
#
# Hits every key ClickHouse-backed endpoint on the LIVE deployed Worker and asserts:
#   1. HTTP 200   — the primary CH query-bug signal; a broken query → 502 from handleRest
#   2. Valid JSON — body is not empty / truncated
#   3. No error envelope — { "error": "..." } means CH rejected the query (Code 184, syntax, etc.)
#   4. Latency under budget — slow full-table scans are caught before users see a 502
#
# Three bugs shipped that shape-only unit tests missed; all three would have been caught here:
#   poolsSql     LEFT JOIN sentry.pool_dim FINAL d  → CH syntax error  → 502
#   dexPairsSql  scanned 10.3M-row cnt_asset twice  → 11s timeout       → 502
#   propagation  argMax alias in outer WHERE         → Code 184 ILLEGAL_AGGREGATION → 502
#
# Usage (standalone):
#   scripts/sentry-api-cf-smoke.sh
#   SMOKE_NET=preview scripts/sentry-api-cf-smoke.sh
#   SENTRY_API_URL=http://localhost:8787 SMOKE_PASS=localpass scripts/sentry-api-cf-smoke.sh
#
# Env:
#   SENTRY_API_URL        Worker base URL   (default: https://sentry-api.kalxas.com)
#   SMOKE_USER            HTTP Basic user   (default: kalxas)
#   SMOKE_PASS            HTTP Basic pass   (default: beta; override when the beta password changes)
#   SMOKE_NET             Network to scope  (default: mainnet)
#   LATENCY_BUDGET        Seconds, standard endpoints  (default: 5)
#   LATENCY_BUDGET_SLOW   Seconds, slow endpoints      (default: 15; /v1/cnt/tokens has a 28s CH budget)
set -euo pipefail

SENTRY_API_URL="${SENTRY_API_URL:-https://sentry-api.kalxas.com}"
SMOKE_USER="${SMOKE_USER:-kalxas}"
SMOKE_PASS="${SMOKE_PASS:-beta}"
SMOKE_NET="${SMOKE_NET:-mainnet}"
LATENCY_BUDGET="${LATENCY_BUDGET:-5}"
LATENCY_BUDGET_SLOW="${LATENCY_BUDGET_SLOW:-15}"

command -v curl >/dev/null || { printf 'error: curl is required on PATH\n' >&2; exit 1; }
command -v jq   >/dev/null || { printf 'error: jq is required on PATH\n'   >&2; exit 1; }

# Build a temp .netrc so credentials NEVER appear on the curl process argv (visible via ps/procfs).
# The file is mode 0600 (mktemp default) and removed on EXIT.
_smoke_host="${SENTRY_API_URL#*://}"
_smoke_host="${_smoke_host%%/*}"
_smoke_host="${_smoke_host%%:*}"     # strip port if present (localhost:8787 → localhost)
_NETRC=$(mktemp)
trap 'rm -f "$_NETRC"' EXIT
printf 'machine %s login %s password %s\n' "$_smoke_host" "$SMOKE_USER" "$SMOKE_PASS" > "$_NETRC"

PASS_COUNT=0
FAIL_COUNT=0

pass_line() {
  PASS_COUNT=$((PASS_COUNT + 1))
  printf '  \033[32mPASS\033[0m  %s\n' "$*"
}

fail_line() {
  FAIL_COUNT=$((FAIL_COUNT + 1))
  printf '  \033[31mFAIL\033[0m  %s\n' "$*" >&2
}

# smoke LABEL URL [latency_budget_secs]
#
# Fetches URL with Basic auth (via .netrc, never on argv), then asserts HTTP 200, valid JSON,
# no error envelope, and elapsed time < latency_budget_secs. All four checks run independently
# so multiple failure modes are reported in a single pass. Function always returns 0; callers
# check FAIL_COUNT for the aggregate result.
smoke() {
  local label="$1"
  local url="$2"
  local budget="${3:-$LATENCY_BUDGET}"
  # Hard ceiling = budget + 5s so curl terminates even if the Worker never responds.
  local hard_ceiling
  hard_ceiling=$(( budget + 5 ))

  local body_tmp
  body_tmp=$(mktemp)

  # Fetch: body → temp file; status code + elapsed → stdout captured in $result.
  local result
  result=$(curl -s \
    --max-time "$hard_ceiling" \
    --netrc-file "$_NETRC" \
    -o "$body_tmp" \
    -w '%{http_code} %{time_total}' \
    "$url" 2>/dev/null) || result="000 999"

  local http_code elapsed
  read -r http_code elapsed <<< "$result"
  elapsed="${elapsed:-999}"  # guard: single-token result (hard timeout) → treat as 999s

  local body
  body=$(cat "$body_tmp" 2>/dev/null || true)
  rm -f "$body_tmp"

  local ok=1

  # 1. HTTP status — 502/503/504 are the CH query-bug class.
  if [ "$http_code" != "200" ]; then
    fail_line "$label: HTTP $http_code (expected 200) — $url"
    ok=0
  fi

  # 2. Valid JSON + 3. No error envelope — { "error": "..." } means CH rejected the query.
  if ! printf '%s' "$body" | jq '.' > /dev/null 2>&1; then
    fail_line "$label: response is not valid JSON — $url"
    ok=0
  elif printf '%s' "$body" | jq -e 'type == "object" and has("error")' > /dev/null 2>&1; then
    local errmsg
    errmsg=$(printf '%s' "$body" | jq -r '.error // "unknown"' 2>/dev/null || printf 'unknown')
    fail_line "$label: CH error envelope — $errmsg — $url"
    ok=0
  fi

  # 4. Latency budget — awk handles float comparison cleanly.
  if awk -v t="$elapsed" -v b="$budget" 'BEGIN { exit (t + 0 < b + 0) ? 0 : 1 }'; then
    : # under budget — pass
  else
    fail_line "$label: ${elapsed}s exceeds ${budget}s latency budget — $url"
    ok=0
  fi

  if [ "$ok" -eq 1 ]; then
    pass_line "$label: HTTP 200, ${elapsed}s (budget: ${budget}s)"
  fi
  return 0
}

# ── smoke checks ──────────────────────────────────────────────────────────────

NET="$SMOKE_NET"
BASE="$SENTRY_API_URL"

printf 'sentry-api-cf-smoke  %s  network=%s\n' "$BASE" "$NET"
printf '  latency budget (default): %ss\n' "$LATENCY_BUDGET"
printf '  latency budget (slow):    %ss  (/v1/cnt/tokens, 28s server-side budget)\n' "$LATENCY_BUDGET_SLOW"
printf '\n'

# [L1] Status — basic liveness + version metadata stamped by the deploy script
smoke "L1 /v1/status"           "$BASE/v1/status"

# [L2] Networks overview — networksSql (global, no network filter; exercises the events table)
smoke "L2 /v1/networks"         "$BASE/v1/networks"

# [P1] Pools panel — poolsSql; had a LEFT JOIN FINAL alias syntax bug (→ 502)
smoke "P1 /v1/pools"            "$BASE/v1/pools?network=$NET"

# [P2] DEX pairs — dexPairsSql; previously scanned 10.3M-row cnt_asset twice (→ 11s, 502)
#      The latency budget here is the primary regression guard for that class of bug.
smoke "P2 /v1/dex/pairs"        "$BASE/v1/dex/pairs?network=$NET"

# [P3] Chain view — chainBlocksSql + chainForksSql + settleDepthSql in parallel
smoke "P3 /v1/chain"            "$BASE/v1/chain?network=$NET"

# [P4] Diffusion panel — diffusionSql (60-min time window; should be fast)
smoke "P4 /v1/diffusion"        "$BASE/v1/diffusion?network=$NET"

# [P5] Propagation panel — propagationRecentSql; had an ILLEGAL_AGGREGATION bug class
#      (argMax alias in outer WHERE) that the scoped-network fix resolved.
smoke "P5 /v1/propagation"      "$BASE/v1/propagation?network=$NET"

# [P6] Sensors panel — sensorsSql (24-hour window)
smoke "P6 /v1/sensors"          "$BASE/v1/sensors?network=$NET"

# [P7] Mempool — mempoolSql (30-minute window; complex WITH chain)
smoke "P7 /v1/mempool"          "$BASE/v1/mempool?network=$NET"

# [P8] CNT tokens leaderboard — cntTokensSql; FINAL scan over the cnt_asset ReplacingMergeTree.
#      The server-side timeout is 28s (CNT_TOKEN_QUERY_TIMEOUT_MS in rest.ts), so we use 15s here
#      to catch a regression before it hits the 28s wall — still leaves margin for a slow but
#      working query. This is the one endpoint with a deliberately higher budget.
smoke "P8 /v1/cnt/tokens"       "$BASE/v1/cnt/tokens?network=$NET" "$LATENCY_BUDGET_SLOW"

# [P9] DEX volume — dexVolumeSql; uses the dex_volume_daily MV (fast aggregated path)
smoke "P9 /v1/dex/volume"       "$BASE/v1/dex/volume?network=$NET"

# ── summary ──────────────────────────────────────────────────────────────────

printf '\n%d passed, %d failed\n' "$PASS_COUNT" "$FAIL_COUNT"

if [ "$FAIL_COUNT" -gt 0 ]; then
  printf '\n\033[31mSMOKE FAILED\033[0m — %d endpoint(s) did not pass; see FAIL lines above\n' \
    "$FAIL_COUNT" >&2
  exit 1
fi

printf '\n\033[32mSMOKE PASSED\033[0m — all %d checks green\n' "$PASS_COUNT"
