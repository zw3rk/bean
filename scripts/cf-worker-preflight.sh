#!/usr/bin/env bash
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>, zw3rk pte. ltd.
# SPDX-License-Identifier: Apache-2.0
#
# Post-deploy preflight smoke for the Cloudflare Worker stack.
#
# Catches misconfigured deploys in the fail-open class the coordinator D1 fix addressed:
#   - Coordinator bearer/capability auth gates are live (AUTH_TOKEN is set and enforced)
#   - Observatory API deploy stamped its version metadata (WORKER_GIT_SHA is lowercase hex)
#   - Observatory SPA carries its Content-Security-Policy header (F3 _headers deployed)
#
# All probes are READ-ONLY; no state is written or uploaded.
#
# Usage:
#   scripts/cf-worker-preflight.sh [EXPECTED_SHA]
#
# Args:
#   EXPECTED_SHA  Optional: assert the deployed git_sha has this as a prefix (full or short, lowercase hex)
#
# Env (with defaults):
#   COORDINATOR_URL   coordinator Worker base (default: https://coordinator.kalxas.com)
#   SENTRY_API_URL    observatory API Worker base (default: https://sentry-api.kalxas.com)
#   SENTRY_SPA_URL    observatory SPA base (default: https://sentry.kalxas.com)
#   TIMEOUT           curl timeout per probe in seconds (default: 20)
set -euo pipefail

COORDINATOR_URL="${COORDINATOR_URL:-https://coordinator.kalxas.com}"
SENTRY_API_URL="${SENTRY_API_URL:-https://sentry-api.kalxas.com}"
SENTRY_SPA_URL="${SENTRY_SPA_URL:-https://sentry.kalxas.com}"
TIMEOUT="${TIMEOUT:-20}"
EXPECTED_SHA="${1:-}"

PASS_COUNT=0
FAIL_COUNT=0

# A body-store key that passes parseBodyStoreKey (raw/<net>/<kind>/<64-hex>) — needed to reach the
# PUT capability/sig check. Slashes in query-string values are valid per RFC 3986 and decoded
# correctly by WHATWG URLSearchParams.get(), matching the do-smoke.sh pattern.
PUT_KEY="raw/mainnet/tx/0000000000000000000000000000000000000000000000000000000000000000"
# Far-future Unix epoch (year 2286) so the capability is never "expired" — ensuring the 403 is
# the "bad signature" branch, not the "expired" one. Both prove AUTH_TOKEN is enforced, but
# "bad signature" is the stronger assertion (HMAC gate is live, not just expiry window).
PUT_EXP="9999999999"

# ── helpers ─────────────────────────────────────────────────────────────────

pass_line() {
  PASS_COUNT=$((PASS_COUNT + 1))
  printf '  \033[32mPASS\033[0m  %s\n' "$*"
}

fail_line() {
  FAIL_COUNT=$((FAIL_COUNT + 1))
  printf '  \033[31mFAIL\033[0m  %s\n' "$*" >&2
}

# http_get_code URL [curl-opts...]
# Fetches URL and prints the HTTP status code; prints "000" on a connection error.
http_get_code() {
  local url="$1"
  shift
  curl -s -o /dev/null --max-time "$TIMEOUT" -w '%{http_code}' "$@" "$url" || printf '000'
}

# ── coordinator checks ───────────────────────────────────────────────────────

check_coordinator() {
  local url="$COORDINATOR_URL"
  local code
  printf '\ncoordinator: %s\n' "$url"

  # [C1] Health route — basic liveness gate.
  code="$(http_get_code "$url/v1/health")"
  if [ "$code" = "200" ]; then
    pass_line "GET /v1/health → 200"
  else
    fail_line "GET /v1/health → expected 200, got $code"
  fi

  # [C2] Unauthenticated claim → 401 (D1 fail-closed bearer gate).
  # Without AUTH_TOKEN set the authGate returns 503; 200 means the endpoint is open. Both 503 and
  # 200 are failures — only 401 proves AUTH_TOKEN is set and the bearer check is enforced.
  code="$(http_get_code "$url/v1/bodies/claim" --request POST)"
  if [ "$code" = "401" ]; then
    pass_line "POST /v1/bodies/claim (no bearer) → 401 (auth gate live)"
  else
    fail_line "POST /v1/bodies/claim (no bearer) → expected 401, got $code (auth gate missing or misconfigured)"
  fi

  # [C3] PUT with a bad/dev HMAC signature → 403 (capability gate live).
  # The dummy key passes parseBodyStoreKey so execution reaches the sig check. AUTH_TOKEN is a real
  # secret so HMAC-SHA256(AUTH_TOKEN, key\nexp) ≠ "dev". A 200 would mean AUTH_TOKEN is unset; a 400
  # would mean the key is malformed and the gate was never reached.
  code="$(http_get_code \
    "$url/v1/bodies/put?key=${PUT_KEY}&exp=${PUT_EXP}&sig=dev" \
    --request PUT --data-binary '')"
  if [ "$code" = "403" ]; then
    pass_line "PUT /v1/bodies/put (bad sig) → 403 (capability gate live)"
  else
    fail_line "PUT /v1/bodies/put (bad sig) → expected 403, got $code (capability gate missing or misconfigured)"
  fi
}

# ── observatory API checks ───────────────────────────────────────────────────

check_sentry_api() {
  local url="$SENTRY_API_URL"
  local code status_tmp body git_sha
  printf '\nobservatory API: %s\n' "$url"

  # [A1] Health route — basic liveness gate.
  code="$(http_get_code "$url/v1/health")"
  if [ "$code" = "200" ]; then
    pass_line "GET /v1/health → 200"
  else
    fail_line "GET /v1/health → expected 200, got $code"
  fi

  # [A2] Status route → git_sha is lowercase hex (scripts/sentry-api-cf-deploy.sh stamped metadata).
  # A null/missing/non-hex git_sha means the deploy omitted WORKER_GIT_SHA or used the wrong deploy
  # script (the raw `wrangler deploy` path that does not inject version variables).
  status_tmp="$(mktemp)"
  code="$(curl -s -o "$status_tmp" --max-time "$TIMEOUT" -w '%{http_code}' "$url/v1/status" || printf '000')"
  body="$(cat "$status_tmp")"
  rm -f "$status_tmp"

  if [ "$code" != "200" ]; then
    fail_line "GET /v1/status → expected 200, got $code"
  else
    # Extract git_sha from the JSON without requiring jq. The deploy script enforces all-lowercase-hex
    # so a bare [0-9a-f]+ match is both necessary and sufficient. A null or absent sha won't match.
    git_sha="$(printf '%s' "$body" | grep -oE '"git_sha":"[0-9a-f]+"' | sed 's/"git_sha":"//;s/"//' || true)"
    if [ -z "$git_sha" ]; then
      fail_line "GET /v1/status → git_sha null/non-hex (deploy missing WORKER_GIT_SHA or wrong deploy path)"
    else
      pass_line "GET /v1/status → 200, git_sha=${git_sha} (metadata stamped)"

      # [A3] Optional: assert the deployed sha begins with the expected prefix (full or short sha).
      if [ -n "$EXPECTED_SHA" ]; then
        case "$git_sha" in
          "${EXPECTED_SHA}"*)
            pass_line "git_sha prefix-matches expected: ${EXPECTED_SHA}"
            ;;
          *)
            fail_line "git_sha mismatch: expected prefix ${EXPECTED_SHA}, got ${git_sha}"
            ;;
        esac
      fi
    fi
  fi
}

# ── observatory SPA checks ───────────────────────────────────────────────────

check_sentry_spa() {
  local url="$SENTRY_SPA_URL"
  local code csp header_tmp
  printf '\nobservatory SPA: %s\n' "$url"

  # [S1] Root → 200 + [S2] carries Content-Security-Policy (F3).
  # Workers Static Assets applies the public/_headers file to static asset responses; absence means
  # the SPA assets were not rebuilt/re-deployed after F3 landed (or the _headers file is missing).
  header_tmp="$(mktemp)"
  code="$(curl -s -o /dev/null -D "$header_tmp" --max-time "$TIMEOUT" -w '%{http_code}' "$url/" || printf '000')"
  csp="$(grep -i '^content-security-policy:' "$header_tmp" || true)"
  rm -f "$header_tmp"

  if [ "$code" = "200" ]; then
    pass_line "GET / → 200"
  else
    fail_line "GET / → expected 200, got $code"
  fi

  if [ -n "$csp" ]; then
    pass_line "GET / carries Content-Security-Policy header (F3 deployed)"
  else
    fail_line "GET / missing Content-Security-Policy header (_headers not deployed or SPA not rebuilt after F3)"
  fi

  # TODO [A1-CADDY]: Once the Caddy CF-allowlist gate (A1) is deployed, uncomment:
  # code="$(http_get_code "https://ingest.kalxas.com/clickhouse" --request POST)"
  # if [ "$code" = "403" ]; then
  #   pass_line "POST /clickhouse (no CF origin header) → 403 (Caddy CF-allowlist gate live)"
  # else
  #   fail_line "POST /clickhouse (no CF origin header) → expected 403, got $code (A1 not deployed)"
  # fi
}

# ── main ─────────────────────────────────────────────────────────────────────

printf 'cf-worker-preflight — deployed Cloudflare Worker smoke\n'
printf '  coordinator : %s\n' "$COORDINATOR_URL"
printf '  sentry API  : %s\n' "$SENTRY_API_URL"
printf '  sentry SPA  : %s\n' "$SENTRY_SPA_URL"
[ -z "$EXPECTED_SHA" ] || printf '  expected SHA: %s\n' "$EXPECTED_SHA"

check_coordinator
check_sentry_api
check_sentry_spa

printf '\n%d passed, %d failed\n' "$PASS_COUNT" "$FAIL_COUNT"

if [ "$FAIL_COUNT" -gt 0 ]; then
  printf '\nPREFLIGHT FAILED — %d check(s) did not pass; see FAIL lines above\n' "$FAIL_COUNT" >&2
  exit 1
fi

printf '\nPREFLIGHT PASSED — all %d checks green\n' "$PASS_COUNT"
