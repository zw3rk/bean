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
  local entry=${2-com/zw3rk/bean/node/FullNodeMain.class}
  local input
  input=$(mktemp -d "$TMP/jar-input.XXXXXX")
  mkdir -p "$input/${entry%/*}"
  printf 'fixture bytecode\n' >"$input/$entry"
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
write_fixture_jar "$current_bundle/lib/node-app-0.1.0-cut.0123456789ab.jar"
"$CLOSURE_CHECKER" --bundle "$current_bundle" >/dev/null
"$DIAGNOSTICS_CHECKER" "$ROOT" >/dev/null

# The screen is an allowlist, so the JAR name here is deliberately NOT drawn from any list: any
# module name absent from config/architecture/zw3rk-node-runtime-allowed-modules.tsv is rejected once
# the JAR carries this project's namespace. A denylist could only have caught names it enumerated.
out_of_family_bundle="$TMP/out-of-family-bundle"
mkdir -p "$out_of_family_bundle/lib"
write_fixture_jar "$out_of_family_bundle/lib/never-enumerated-module-1.0.jar" \
  com/zw3rk/bean/example/NeverEnumerated.class
expect_failure "out-of-family node module JAR: never-enumerated-module-1.0.jar" \
  "$CLOSURE_CHECKER" --bundle "$out_of_family_bundle"

# An impostor that borrows an allowed module name is rejected because it does not carry the
# namespace that name promises.
impostor_bundle="$TMP/impostor-bundle"
mkdir -p "$impostor_bundle/lib"
write_fixture_jar "$impostor_bundle/lib/node-app-9.9.9.jar" org/example/Impostor.class
expect_failure "allowlisted module JAR carries no com.zw3rk.bean namespace: node-app-9.9.9.jar" \
  "$CLOSURE_CHECKER" --bundle "$impostor_bundle"

# A dependency JAR that no pinned artifact in gradle/verification-metadata.xml accounts for is
# rejected even though it carries no first-party namespace at all.
unaccounted_bundle="$TMP/unaccounted-bundle"
mkdir -p "$unaccounted_bundle/lib"
write_fixture_jar "$unaccounted_bundle/lib/node-app-0.1.0.jar"
write_fixture_jar "$unaccounted_bundle/lib/unpinned-dependency-1.0.jar" org/example/Unpinned.class
expect_failure "unaccounted runtime JAR: unpinned-dependency-1.0.jar" \
  "$CLOSURE_CHECKER" --bundle "$unaccounted_bundle"

# The realistic shaded-payload hazard: an operator/fork-analysis payload inside a JAR the allowlist
# accepts. A name-based rule cannot see this at all; the content screens must, and must run first.
shaded_bundle="$TMP/shaded-bundle"
mkdir -p "$shaded_bundle/lib"
write_fixture_jar "$shaded_bundle/lib/node-app-0.1.0.jar" \
  com/zw3rk/bean/node/forkoracle/ChainDag.class
expect_failure "forbidden fork utility package in runtime JAR: node-app-0.1.0.jar" \
  "$CLOSURE_CHECKER" --bundle "$shaded_bundle"

shaded_provider_bundle="$TMP/shaded-provider-bundle"
mkdir -p "$shaded_provider_bundle/lib"
write_fixture_jar "$shaded_provider_bundle/lib/node-observability-api-0.1.0.jar" \
  META-INF/services/com.zw3rk.bean.observability.tip.TipEventSinkProviderV1
expect_failure \
  "forbidden optional observability provider in runtime JAR: node-observability-api-0.1.0.jar" \
  "$CLOSURE_CHECKER" --bundle "$shaded_provider_bundle"

# The screen must be entirely data-driven: with either authority absent the checker fails closed
# rather than falling back to names baked into the script.
fixture_root="$TMP/fixture-root"
mkdir -p "$fixture_root/scripts" "$fixture_root/config/architecture" "$fixture_root/gradle"
cp "$CLOSURE_CHECKER" "$fixture_root/scripts/check-local-node-distribution-closure.sh"
FIXTURE_CHECKER="$fixture_root/scripts/check-local-node-distribution-closure.sh"
expect_failure \
  "missing authoritative retained-node closure input: config/architecture/zw3rk-node-runtime-allowed-modules.tsv" \
  "$FIXTURE_CHECKER" --bundle "$current_bundle"
cp "$ROOT/config/architecture/zw3rk-node-runtime-allowed-modules.tsv" \
  "$fixture_root/config/architecture/"
expect_failure \
  "missing authoritative retained-node closure input: config/architecture/zw3rk-artifact-family.tsv" \
  "$FIXTURE_CHECKER" --bundle "$current_bundle"
cp "$ROOT/config/architecture/zw3rk-artifact-family.tsv" "$fixture_root/config/architecture/"
expect_failure \
  "missing authoritative retained-node closure input: gradle/verification-metadata.xml" \
  "$FIXTURE_CHECKER" --bundle "$current_bundle"
cp "$ROOT/gradle/verification-metadata.xml" "$fixture_root/gradle/"
"$FIXTURE_CHECKER" --bundle "$current_bundle" >/dev/null \
  || fail "the data-driven checker rejected a valid bundle once its authorities were restored"

# The allowlist and the published artifact family are one set, enforced in both directions: dropping
# an accepted family library from the allowlist must fail rather than silently narrow the screen.
grep -v '^storage	' "$fixture_root/config/architecture/zw3rk-node-runtime-allowed-modules.tsv" \
  >"$fixture_root/config/architecture/allowed.next"
mv "$fixture_root/config/architecture/allowed.next" \
  "$fixture_root/config/architecture/zw3rk-node-runtime-allowed-modules.tsv"
expect_failure "accepted artifact-family library is not an allowed runtime module: storage" \
  "$FIXTURE_CHECKER" --bundle "$current_bundle"

# …and the other direction: an allowlist library that the artifact family never accepted must fail,
# so the allowlist cannot be widened on its own either.
cp "$ROOT/config/architecture/zw3rk-node-runtime-allowed-modules.tsv" \
  "$fixture_root/config/architecture/"
printf 'zz-not-an-artifact\tlibrary\tinvented\n' \
  >>"$fixture_root/config/architecture/zw3rk-node-runtime-allowed-modules.tsv"
expect_failure \
  "allowed runtime library is not an accepted artifact-family project: zz-not-an-artifact" \
  "$FIXTURE_CHECKER" --bundle "$current_bundle"

printf 'PASS: retained node distribution closure and diagnostics API boundary fixtures\n'
