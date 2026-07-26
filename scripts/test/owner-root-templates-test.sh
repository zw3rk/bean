#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
CHECKER="$ROOT/scripts/check-owner-root-templates.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-owner-roots-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

assert_contains() {
  local label=$1
  local haystack=$2
  local needle=$3
  [[ "$haystack" == *"$needle"* ]] \
    || fail "$label: expected '$needle', got: $haystack"
}

expect_failure() {
  local label=$1
  local expected=$2
  shift 2
  local output
  if output=$("$@" 2>&1); then
    fail "$label unexpectedly passed"
  fi
  assert_contains "$label" "$output" "$expected"
}

[[ -x "$CHECKER" ]] || fail "missing executable checker: $CHECKER"

output=$("$CHECKER" "$ROOT" 2>&1) \
  || fail "current owner root templates failed: $output"
repeat=$("$CHECKER" "$ROOT" 2>&1) \
  || fail "repeat owner root templates failed: $repeat"
[[ "$output" == "$repeat" ]] || fail "checker output is not deterministic"
assert_contains "owner root pass" "$output" \
  $'PASS\tOwner root overlays are structurally complete'
assert_contains "zw3rk project scope" "$output" \
  $'OWNER\tzw3rk\tprojects=18\treadiness=STRUCTURAL_ROOT_ONLY_NOT_MATERIALIZED'
assert_contains "Bitgongjakso project scope" "$output" \
  $'OWNER\tbitgongjakso\tprojects=8\treadiness=BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK'
assert_contains "Kalxas project scope" "$output" \
  $'OWNER\tkalxas\tprojects=12\treadiness=BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK'
assert_contains "legal assembly blocker" "$output" \
  $'LEGAL\tshared-inputs=3\treadiness=BLOCKED_OWNER_SPECIFIC_NOTICE_ASSEMBLY'

fixture="$TMP/source"
git clone -q --shared "$ROOT" "$fixture"

restore_fixture() {
  cp "$ROOT/config/architecture/module-layers.tsv" \
    "$fixture/config/architecture/module-layers.tsv"
  cp "$ROOT/LICENSE" "$fixture/LICENSE"
  cp "$ROOT/NOTICE" "$fixture/NOTICE"
  cp "$ROOT/config/license-header.txt" "$fixture/config/license-header.txt"
  cp "$ROOT/scripts/check-owner-root-templates.sh" \
    "$fixture/scripts/check-owner-root-templates.sh"
  for owner in zw3rk bitgongjakso kalxas; do
    rm -rf "$fixture/config/architecture/$owner-root-template"
    cp -R "$ROOT/config/architecture/$owner-root-template" \
      "$fixture/config/architecture/$owner-root-template"
  done
}

restore_fixture

settings="$fixture/config/architecture/bitgongjakso-root-template/settings.gradle.kts"
perl -pi -e 's/, "node-ops-tools"//' "$settings"
expect_failure "missing owner project" \
  "bitgongjakso settings project set mismatch: missing=node-ops-tools foreign=-" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e 's/\)$/, "bean-index")/' "$settings"
expect_failure "foreign owner project" \
  "bitgongjakso settings project set mismatch: missing=- foreign=bean-index" \
  "$CHECKER" "$fixture"
restore_fixture

printf '\nif (System.getenv("OPTIONAL") != null) include("bean-index")\n' >>"$settings"
expect_failure "conditional project" \
  "bitgongjakso settings contains conditional or environment-dependent project syntax" \
  "$CHECKER" "$fixture"
restore_fixture

printf '\n// The Gradle settings name only the two current whole-project roots.\n' \
  >>"$fixture/config/architecture/bitgongjakso-root-template/README.md"
expect_failure "stale provisional scope claim" \
  "bitgongjakso root contains stale provisional project-scope claim" \
  "$CHECKER" "$fixture"
restore_fixture

printf '\nrepositories { mavenLocal() }\n' \
  >>"$fixture/config/architecture/kalxas-root-template/gradle.properties"
expect_failure "local dependency fallback" \
  "kalxas root contains forbidden dependency fallback syntax" \
  "$CHECKER" "$fixture"
restore_fixture

printf '\nlive-deploy:\n\tfly deploy\n' \
  >>"$fixture/config/architecture/kalxas-root-template/Makefile"
expect_failure "actionable live target" \
  "kalxas root contains an actionable publish/deploy/live target" \
  "$CHECKER" "$fixture"
restore_fixture

rm "$fixture/config/architecture/zw3rk-root-template/AGENTS.md"
expect_failure "missing policy root" \
  "zw3rk template path set differs: missing=AGENTS.md extra=-" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  's/rootProject[.]name = "kalxas-cardano-data"/rootProject.name = "wrong-root"/' \
  "$fixture/config/architecture/kalxas-root-template/settings.gradle.kts"
expect_failure "wrong root identity" \
  "kalxas settings has wrong rootProject.name" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e 's/BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK/READY/' \
  "$fixture/config/architecture/bitgongjakso-root-template/README.md"
expect_failure "missing downstream readiness blocker" \
  "bitgongjakso README lacks exact readiness blocker" \
  "$CHECKER" "$fixture"
restore_fixture

rm "$fixture/config/license-header.txt"
expect_failure "missing shared legal input" \
  "required shared legal input is absent: config/license-header.txt" \
  "$CHECKER" "$fixture"

printf 'PASS: CUT-05B owner root overlay fixtures\n'
