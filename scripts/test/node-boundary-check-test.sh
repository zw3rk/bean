#!/usr/bin/env bash
# Hermetic positive/negative fixtures for the retained-node boundary gate.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
CLOSURE_CHECKER="$ROOT/scripts/check-local-node-distribution-closure.sh"
DIAGNOSTICS_CHECKER="$ROOT/scripts/check-node-diagnostics-supported-api.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-node-boundary-check.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

write_fixture_jar() {
  local archive=$1
  local input="$TMP/jar-input"
  mkdir -p "$input/com/zw3rk/bean/node"
  printf 'fixture bytecode\n' >"$input/com/zw3rk/bean/node/FullNodeMain.class"
  jar --create --file "$archive" --no-manifest --date=1980-01-01T00:00:02Z \
    -C "$input" .
}

expect_failure() {
  local expected=$1
  shift
  local output
  if output=$("$@" 2>&1); then
    fail "forbidden-JAR fixture unexpectedly passed"
  fi
  [[ "$output" == *"$expected"* ]] \
    || fail "expected '$expected' in forbidden-JAR output: $output"
}

[[ -x "$CLOSURE_CHECKER" ]] || fail "missing distribution-closure checker"
[[ -x "$DIAGNOSTICS_CHECKER" ]] || fail "missing diagnostics API checker"

current_bundle="$TMP/current-bundle"
mkdir -p "$current_bundle/lib"
write_fixture_jar "$current_bundle/lib/node-app-current.jar"
"$CLOSURE_CHECKER" --bundle "$current_bundle" >/dev/null
"$DIAGNOSTICS_CHECKER" "$ROOT" >/dev/null

# The JAR name must be a literal row of config/architecture/zw3rk-node-runtime-forbidden-projects.txt
# — that inventory is what the checker screens against, so a synthetic name would not exercise it.
forbidden_bundle="$TMP/forbidden-bundle"
mkdir -p "$forbidden_bundle/lib"
cp "$current_bundle/lib/node-app-current.jar" \
  "$forbidden_bundle/lib/sentry-domain-1.0.jar"
expect_failure "forbidden module JAR: sentry-domain-1.0.jar" \
  "$CLOSURE_CHECKER" --bundle "$forbidden_bundle"

printf 'PASS: retained node distribution closure and diagnostics API boundary fixtures\n'
