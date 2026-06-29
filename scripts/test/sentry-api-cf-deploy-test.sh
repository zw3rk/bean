#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

bin="$TMP/bin"
mkdir -p "$bin"
cat >"$bin/wrangler" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
{
  printf 'pwd=%s\n' "$PWD"
  for arg in "$@"; do
    printf 'arg=%s\n' "$arg"
  done
} >"${WRANGLER_CAPTURE:?}"
EOF
chmod +x "$bin/wrangler"

capture="$TMP/explicit.args"
WRANGLER_CAPTURE="$capture" \
PATH="$bin:$PATH" \
WORKER_VERSION="cf-version-123" \
WORKER_GIT_SHA="188ae5b37" \
WORKER_DEPLOYED_AT="2026-06-28T12:00:00Z" \
WORKER_BUILD_ID="wrangler-build-7" \
  "$ROOT/scripts/sentry-api-cf-deploy.sh" --dry-run --outdir "$TMP/out" >"$TMP/explicit.out" 2>"$TMP/explicit.err"

grep -F "pwd=$ROOT/cloud/sentry-api-cf" "$capture" >/dev/null
grep -F 'arg=deploy' "$capture" >/dev/null
grep -F 'arg=--var' "$capture" >/dev/null
grep -F 'arg=WORKER_VERSION:cf-version-123' "$capture" >/dev/null
grep -F 'arg=WORKER_GIT_SHA:188ae5b37' "$capture" >/dev/null
grep -F 'arg=WORKER_DEPLOYED_AT:2026-06-28T12:00:00Z' "$capture" >/dev/null
grep -F 'arg=WORKER_BUILD_ID:wrangler-build-7' "$capture" >/dev/null
grep -F 'arg=--dry-run' "$capture" >/dev/null
grep -F "arg=$TMP/out" "$capture" >/dev/null
grep -F 'WORKER_VERSION=cf-version-123' "$TMP/explicit.err" >/dev/null

default_capture="$TMP/default.args"
expected_sha="$(git -C "$ROOT" rev-parse --short=12 HEAD)"
expected_full_sha="$(git -C "$ROOT" rev-parse HEAD)"
WRANGLER_CAPTURE="$default_capture" PATH="$bin:$PATH" \
  "$ROOT/scripts/sentry-api-cf-deploy.sh" --dry-run >"$TMP/default.out" 2>"$TMP/default.err"

grep -F 'arg=--keep-vars' "$default_capture" >/dev/null
grep -F "arg=WORKER_VERSION:0.1.0+$expected_sha" "$default_capture" >/dev/null
grep -F "arg=WORKER_GIT_SHA:$expected_full_sha" "$default_capture" >/dev/null
grep -E '^arg=WORKER_DEPLOYED_AT:[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$' "$default_capture" >/dev/null
grep -E "^arg=WORKER_BUILD_ID:sentry-api-cf-[0-9]{14}-$expected_sha$" "$default_capture" >/dev/null

if WRANGLER_CAPTURE="$TMP/bad-date.args" PATH="$bin:$PATH" \
  WORKER_DEPLOYED_AT="not-a-date" \
  "$ROOT/scripts/sentry-api-cf-deploy.sh" --dry-run >"$TMP/bad-date.out" 2>"$TMP/bad-date.err"; then
  echo "expected invalid WORKER_DEPLOYED_AT to fail" >&2
  exit 1
fi
grep -F 'WORKER_DEPLOYED_AT must be UTC ISO-8601' "$TMP/bad-date.err" >/dev/null

if WRANGLER_CAPTURE="$TMP/unknown-git.args" PATH="$bin:$PATH" \
  WORKER_GIT_SHA="unknown" \
  "$ROOT/scripts/sentry-api-cf-deploy.sh" --dry-run >"$TMP/unknown-git.out" 2>"$TMP/unknown-git.err"; then
  echo "expected unknown WORKER_GIT_SHA to fail" >&2
  exit 1
fi
grep -F 'WORKER_GIT_SHA must be lowercase hex' "$TMP/unknown-git.err" >/dev/null

if WRANGLER_CAPTURE="$TMP/bad-git.args" PATH="$bin:$PATH" \
  WORKER_GIT_SHA="test-sha" \
  "$ROOT/scripts/sentry-api-cf-deploy.sh" --dry-run >"$TMP/bad-git.out" 2>"$TMP/bad-git.err"; then
  echo "expected malformed WORKER_GIT_SHA to fail" >&2
  exit 1
fi
grep -F 'WORKER_GIT_SHA must be lowercase hex' "$TMP/bad-git.err" >/dev/null

if WRANGLER_CAPTURE="$TMP/bad-build.args" PATH="$bin:$PATH" \
  WORKER_BUILD_ID="bad build" \
  "$ROOT/scripts/sentry-api-cf-deploy.sh" --dry-run >"$TMP/bad-build.out" 2>"$TMP/bad-build.err"; then
  echo "expected malformed WORKER_BUILD_ID to fail" >&2
  exit 1
fi
grep -F 'WORKER_BUILD_ID must contain only letters' "$TMP/bad-build.err" >/dev/null

if WRANGLER_CAPTURE="$TMP/bad-version.args" PATH="$bin:$PATH" \
  WORKER_VERSION=$'bad\nversion' \
  "$ROOT/scripts/sentry-api-cf-deploy.sh" --dry-run >"$TMP/bad-version.out" 2>"$TMP/bad-version.err"; then
  echo "expected multiline WORKER_VERSION to fail" >&2
  exit 1
fi
grep -F 'WORKER_VERSION must be non-empty and single-line' "$TMP/bad-version.err" >/dev/null

echo "sentry-api-cf-deploy-test: ok"
