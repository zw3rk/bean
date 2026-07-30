#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
CHECKER="$ROOT/scripts/check-owner-coordinate-conversion.sh"
CONTRACT_REL=config/architecture/owner-root-coordinate-conversion.tsv
ARTIFACT_FAMILY_REL=config/architecture/zw3rk-artifact-family.tsv
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-owner-coordinate-readiness-test.XXXXXX")
TMP=$(cd "$TMP" && pwd -P)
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
  || fail "current coordinate contract failed: $output"
repeat=$("$CHECKER" "$ROOT" 2>&1) \
  || fail "repeat coordinate contract failed: $repeat"
[[ "$output" == "$repeat" ]] || fail "checker output is not deterministic"
assert_contains "source contract counts" "$output" \
  $'COORDINATES\trows=51\tbitgongjakso=30\tkalxas=21\tsha256='
assert_contains "evidence is deferred" "$output" \
  $'EVIDENCE_STATUS\tDEFERRED_NOT_EVALUATED'
assert_contains "source check grants no cut authority" "$output" \
  $'AUTHORITY\tNOT_ARTIFACT_PROOF_NOT_CUT_AUTHORITY'
assert_contains "source conversion pass" "$output" \
  $'PASS\tOwner coordinate source conversion is exact; artifact and cold proof are deferred'

help=$("$CHECKER" --help 2>&1) || fail "checker help failed: $help"
assert_contains "help documents deferred evidence" "$help" \
  "does not evaluate artifact"
assert_contains "help documents no authority" "$help" \
  "grants no authority"

for retired_option in \
  --transition-record \
  --terminal-closure \
  --zw3rk-owner-manifest \
  --bitgongjakso-owner-manifest \
  --kalxas-owner-manifest \
  --acceptance-manifest; do
  expect_failure "$retired_option is rejected" \
    "unknown option: $retired_option" \
    "$CHECKER" "$retired_option" "$TMP/retired-evidence"
done

fixture="$TMP/coordinate-source"
git clone -q --shared "$ROOT" "$fixture"
cp "$ROOT/$CONTRACT_REL" "$fixture/$CONTRACT_REL"
cp "$ROOT/scripts/check-dependency-direction.sh" \
  "$fixture/scripts/check-dependency-direction.sh"
contract="$fixture/$CONTRACT_REL"
artifact_family="$fixture/$ARTIFACT_FAMILY_REL"
build_file="$fixture/bean-wallet/build.gradle.kts"
contract_backup="$TMP/owner-root-coordinate-conversion.tsv"
artifact_family_backup="$TMP/zw3rk-artifact-family.tsv"
build_file_backup="$TMP/bean-wallet-build.gradle.kts"
cp "$contract" "$contract_backup"
cp "$artifact_family" "$artifact_family_backup"
cp "$build_file" "$build_file_backup"

restore_fixture() {
  cp "$contract_backup" "$contract"
  cp "$artifact_family_backup" "$artifact_family"
  cp "$build_file_backup" "$build_file"
}

perl -pi -e \
  'if ($. == 1) { s/required_coordinate/required_artifact/ }' "$contract"
expect_failure "malformed header" "coordinate contract header mismatch" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  'if ($. == 2) { chomp; $_ .= "\tCONVERTED_DUAL_CONTEXT_PENDING_COLD_PROOF\n" }' \
  "$contract"
expect_failure "legacy status column" \
  "coordinate row does not contain exactly eight fields" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  'if ($. == 2) { s/com[.]zw3rk[.]bean:cbor/com.zw3rk.bean:stale/ }' \
  "$contract"
expect_failure "stale coordinate" \
  "coordinate differs from the zw3rk artifact family" \
  "$CHECKER" "$fixture"
restore_fixture

perl -ni -e 'print unless $. == 2' "$contract"
expect_failure "non-51 contract" "expected 51 coordinate rows" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  'if ($. == 2) { s/\timplementation\t/\tapi\t/ }' "$contract"
expect_failure "source frontier mismatch" \
  "coordinate contract differs from the discovered owner frontier" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  'if (/^cbor\t/) { s/\tcbor\tlibrary\t/\tstale-cbor\tlibrary\t/ }' \
  "$artifact_family"
expect_failure "artifact family coordinate mismatch" \
  "coordinate differs from the zw3rk artifact family" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  'if (/^cbor\t/) { s/\taccepted\t/\tproposed\t/ }' \
  "$artifact_family"
expect_failure "non-accepted artifact family member" \
  "zw3rk artifact family contains a non-accepted project: cbor" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  's/implementation[(]zw3rkDependency[(]":cbor"[)][)]/implementation(project(":cbor"))/' \
  "$build_file"
expect_failure "converted helper is required" \
  "coordinate contract differs from the discovered owner frontier" \
  "$CHECKER" "$fixture"
restore_fixture

perl -0pi -e \
  's{implementation\(zw3rkDependency\(":cbor"\)\)}{// implementation(zw3rkDependency(":cbor"))\n    implementation(\n        project(\n            ":cbor"\n        )\n    )}' \
  "$build_file"
expect_failure "commented helper cannot mask a multiline direct project call" \
  "coordinate contract differs from the discovered owner frontier" \
  "$CHECKER" "$fixture"
restore_fixture

cat >>"$build_file" <<'EOF'

// implementation(project(":cbor")) is non-executable diagnostic text.
val coordinateDiagnostic = """implementation(project(":cbor"))"""
EOF
non_code_output=$("$CHECKER" "$fixture" 2>&1) \
  || fail "comments or strings were mistaken for dependency syntax: $non_code_output"
assert_contains "comments and strings preserve the source contract" "$non_code_output" \
  $'PASS\tOwner coordinate source conversion is exact'
restore_fixture

perl -0pi -e \
  's{implementation\(zw3rkDependency\(":cbor"\)\)}{implementation(\n        zw3rkDependency(\n            ":cbor"\n        )\n    )}' \
  "$build_file"
multiline_helper_output=$("$CHECKER" "$fixture" 2>&1) \
  || fail "legitimate multiline helper was rejected: $multiline_helper_output"
assert_contains "multiline helper preserves the source contract" "$multiline_helper_output" \
  $'PASS\tOwner coordinate source conversion is exact'
restore_fixture

printf 'PASS: owner coordinate source contract and deferred-evidence boundary\n'
