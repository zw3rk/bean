#!/usr/bin/env bash
# Deploy the public sentry API Worker with status-route metadata.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

fail() {
  echo "error: $*" >&2
  exit 1
}

require_value() {
  local name="$1"
  local value="$2"
  case "$value" in
    ""|*$'\n'*|*$'\r'*) fail "$name must be non-empty and single-line" ;;
  esac
}

command -v wrangler >/dev/null || fail "wrangler is required on PATH"

# Detect --dry-run in the forwarded args so the post-deploy smoke is skipped automatically
# when the deploy script is called in test/local mode (no actual deployment took place).
_dry_run=0
for _arg in "$@"; do
  if [ "$_arg" = "--dry-run" ]; then _dry_run=1; break; fi
done

git_sha="${WORKER_GIT_SHA:-$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || true)}"
short_sha="$(git -C "$ROOT" rev-parse --short=12 HEAD 2>/dev/null || true)"
[ -n "$short_sha" ] || short_sha="$(printf '%s' "$git_sha" | cut -c1-12)"
deployed_at="${WORKER_DEPLOYED_AT:-$(date -u +%Y-%m-%dT%H:%M:%SZ)}"
build_stamp="$(printf '%s' "$deployed_at" | tr -cd '0-9')"
[ -n "$build_stamp" ] || build_stamp="$(date -u +%Y%m%d%H%M%S)"

worker_version="${WORKER_VERSION:-0.1.0+${short_sha}}"
build_id="${WORKER_BUILD_ID:-sentry-api-cf-${build_stamp}-${short_sha}}"

require_value WORKER_VERSION "$worker_version"
require_value WORKER_GIT_SHA "$git_sha"
require_value WORKER_DEPLOYED_AT "$deployed_at"
require_value WORKER_BUILD_ID "$build_id"

case "$git_sha" in
  [0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]*) ;;
  *) fail "WORKER_GIT_SHA must be lowercase hex, not unknown or free-form text" ;;
esac
case "$git_sha" in
  *[!0-9a-f]*) fail "WORKER_GIT_SHA must be lowercase hex, not unknown or free-form text" ;;
esac
if [ "${#git_sha}" -gt 64 ]; then
  fail "WORKER_GIT_SHA must be at most 64 hex characters"
fi
case "$build_id" in
  unknown|*[!A-Za-z0-9_.:+-]*) fail "WORKER_BUILD_ID must contain only letters, digits, dot, underscore, colon, plus, or hyphen" ;;
esac

case "$deployed_at" in
  [0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9]Z) ;;
  *) fail "WORKER_DEPLOYED_AT must be UTC ISO-8601 like 2026-06-28T12:00:00Z" ;;
esac

cat >&2 <<EOF
deploy metadata:
  WORKER_VERSION=$worker_version
  WORKER_GIT_SHA=$git_sha
  WORKER_DEPLOYED_AT=$deployed_at
  WORKER_BUILD_ID=$build_id
EOF

cd "$ROOT/cloud/sentry-api-cf"
wrangler deploy \
  --keep-vars \
  --var "WORKER_VERSION:$worker_version" \
  --var "WORKER_GIT_SHA:$git_sha" \
  --var "WORKER_DEPLOYED_AT:$deployed_at" \
  --var "WORKER_BUILD_ID:$build_id" \
  "$@"

# Post-deploy live-CH smoke gate (scripts/sentry-api-cf-smoke.sh).
# Hits every key ClickHouse-backed endpoint and asserts HTTP 200, valid JSON, no error envelope,
# and latency under budget — catching the three bug classes that shape-only unit tests missed
# (poolsSql syntax error, dexPairsSql full-table scan timeout, ILLEGAL_AGGREGATION on alias).
# Skipped automatically when --dry-run is in the forwarded args (test/local mode).
# Set SKIP_SMOKE=1 to bypass manually (e.g. during a planned CH maintenance window).
if [ "$_dry_run" = "1" ]; then
  printf 'sentry-api-cf-smoke: skipped (--dry-run)\n' >&2
elif [ "${SKIP_SMOKE:-0}" = "1" ]; then
  printf 'sentry-api-cf-smoke: skipped (SKIP_SMOKE=1)\n' >&2
else
  exec "$ROOT/scripts/sentry-api-cf-smoke.sh"
fi
