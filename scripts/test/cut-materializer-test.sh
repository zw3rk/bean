#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
# shellcheck source=scripts/test/cut-materializer-fixture.sh
source "$ROOT/scripts/test/cut-materializer-fixture.sh"

RESOLVER="$ROOT/scripts/architecture/resolve-three-owner-cut.sh"
MATERIALIZER="$ROOT/scripts/architecture/materialize-three-owner-rehearsal.sh"
KALXAS="$ROOT/scripts/architecture/materialize-kalxas-rehearsal.sh"
BITGONG="$ROOT/scripts/architecture/materialize-bitgongjakso-rehearsal.sh"
zw3rk="$ROOT/scripts/architecture/materialize-zw3rk-rehearsal.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-cut-materializer-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

expect_failure() {
  local label=$1
  local expected=$2
  shift 2
  local output
  if output=$("$@" 2>&1); then
    fail "$label unexpectedly passed"
  fi
  [[ "$output" == *"$expected"* ]] \
    || fail "$label: expected '$expected', got: $output"
}

for command in "$RESOLVER" "$MATERIALIZER" "$KALXAS" "$BITGONG" "$zw3rk"; do
  [[ -x "$command" ]] || fail "missing executable $command"
done

fixture="$TMP/source"
cut_fixture_new_repository "$fixture"
cut_sha=$(git -C "$fixture" rev-parse HEAD)

"$RESOLVER" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --owner kalxas \
  --overlay config/architecture/kalxas-root-template \
  --output "$TMP/kalxas-resolution-a.tsv"
"$RESOLVER" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --owner kalxas \
  --overlay config/architecture/kalxas-root-template \
  --output "$TMP/kalxas-resolution-b.tsv"
cmp "$TMP/kalxas-resolution-a.tsv" "$TMP/kalxas-resolution-b.tsv" \
  || fail "resolver output is not deterministic"
grep -F $'100755\tblob\towned/bin/run.sh\tkalxas-product/bin/run.sh' \
  "$TMP/kalxas-resolution-a.tsv" >/dev/null \
  || fail "resolver omitted executable mode"
grep -F $'120000\tblob\towned/current-link\tkalxas-product/current-link' \
  "$TMP/kalxas-resolution-a.tsv" >/dev/null \
  || fail "resolver omitted symlink mode"
grep -F $'100644\tblob\tconfig/architecture/kalxas-root-template/README.md\tREADME.md' \
  "$TMP/kalxas-resolution-a.tsv" >/dev/null \
  || fail "resolver omitted root overlay"

printf 'dirty worktree content\n' >"$fixture/owned/current.txt"
"$KALXAS" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --output "$TMP/kalxas-a" \
  --evidence "$TMP/kalxas-a.evidence"
"$KALXAS" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --output "$TMP/kalxas-b" \
  --evidence "$TMP/kalxas-b.evidence"

[[ $(<"$TMP/kalxas-a/kalxas-product/current.txt") == "first revision" ]] \
  || fail "materializer read the dirty worktree instead of the committed CUT_SHA"
[[ -x "$TMP/kalxas-a/kalxas-product/bin/run.sh" ]] \
  || fail "materializer lost executable mode"
[[ -L "$TMP/kalxas-a/kalxas-product/current-link" ]] \
  || fail "materializer lost symlink"
[[ $(readlink "$TMP/kalxas-a/kalxas-product/current-link") == current.txt ]] \
  || fail "materializer changed symlink target"
[[ $(<"$TMP/kalxas-a/README.md") == "kalxas root" ]] \
  || fail "materializer did not apply committed overlay"
[[ $(<"$TMP/kalxas-a/buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt") \
    == "package com.zw3rk.bean.build" ]] \
  || fail "materializer rejected the checked-in root-build Kotlin package"
[[ $(<"$TMP/kalxas-a/presentation_expose/raw/summary.txt") \
    == "committed presentation source" ]] \
  || fail "materializer rejected a legitimate nested raw source path"
[[ $(<"$TMP/kalxas-a/.gitleaksignore") \
    == "fixture-identifiers.properties:generic-api-key:1" ]] \
  || fail "materializer did not preserve the exact root secret-scan baseline"
grep -F $'fixture-identifiers.properties:generic-api-key:1\t01b427e57c78224871d910739929f92ccc2ad86e99eaf8ac590fb904564d2add' \
  "$TMP/kalxas-a/.gitleaksignore.sha256" >/dev/null \
  || fail "materializer did not preserve the fingerprint digest binding"
cmp "$TMP/kalxas-a.evidence/tree.tsv" "$TMP/kalxas-b.evidence/tree.tsv" \
  || fail "materialized tree ledgers differ"
cmp "$TMP/kalxas-a.evidence/tuple.properties" "$TMP/kalxas-b.evidence/tuple.properties" \
  || fail "materialized tuples differ"

"$BITGONG" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --output "$TMP/bitgong" \
  --evidence "$TMP/bitgong.evidence"
"$zw3rk" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --output "$TMP/zw3rk" \
  --evidence "$TMP/zw3rk.evidence"
[[ $(<"$TMP/bitgong/bitgong-product/app.txt") == "bitgong source" ]] \
  || fail "Bitgongjakso wrapper selected the wrong source"
[[ $(<"$TMP/zw3rk/zw3rk-product/node.txt") == "zw3rk source" ]] \
  || fail "zw3rk wrapper selected the wrong source"

expect_failure "existing output" "output already exists" \
  "$KALXAS" --repository "$fixture" --cut-sha "$cut_sha" \
  --output "$TMP/kalxas-a" --evidence "$TMP/new-evidence"
expect_failure "existing evidence" "evidence path already exists" \
  "$KALXAS" --repository "$fixture" --cut-sha "$cut_sha" \
  --output "$TMP/new-output" --evidence "$TMP/kalxas-a.evidence"
expect_failure "relative output" "output path must be absolute" \
  "$KALXAS" --repository "$fixture" --cut-sha "$cut_sha" \
  --output relative-output --evidence "$TMP/relative-evidence"
expect_failure "output inside source" "output path is inside the source repository" \
  "$KALXAS" --repository "$fixture" --cut-sha "$cut_sha" \
  --output "$fixture/rehearsal" --evidence "$TMP/source-evidence"
expect_failure "short SHA" "CUT_SHA must be a full lowercase" \
  "$KALXAS" --repository "$fixture" --cut-sha "${cut_sha:0:12}" \
  --output "$TMP/short" --evidence "$TMP/short.evidence"
expect_failure "missing overlay" "committed overlay is absent" \
  "$MATERIALIZER" --repository "$fixture" --cut-sha "$cut_sha" \
  --owner kalxas --overlay config/architecture/absent-root-template \
  --output "$TMP/missing-overlay" --evidence "$TMP/missing-overlay.evidence"

changed_baseline="$TMP/changed-baseline-source"
git clone -q "$fixture" "$changed_baseline"
git -C "$changed_baseline" config user.name "Changed baseline fixture"
git -C "$changed_baseline" config user.email "changed-baseline@example.invalid"
printf '%s\n' \
  'payment_credential=76543210fedcba9876543210fedcba9876543210fedcba9876543210' \
  >"$changed_baseline/config/architecture/kalxas-root-template/fixture-identifiers.properties"
cut_fixture_commit "$changed_baseline" "fixture: change ignored value at the same coordinate"
changed_baseline_sha=$(git -C "$changed_baseline" rev-parse HEAD)
expect_failure "same-coordinate changed secret" \
  "gitleaks baseline source digest changed" \
  "$KALXAS" --repository "$changed_baseline" --cut-sha "$changed_baseline_sha" \
  --output "$TMP/changed-baseline" \
  --evidence "$TMP/changed-baseline.evidence"

for forbidden_root in build raw; do
  forbidden="$TMP/forbidden-$forbidden_root-source"
  git clone -q "$fixture" "$forbidden"
  git -C "$forbidden" config user.name "Forbidden root fixture"
  git -C "$forbidden" config user.email "forbidden-root@example.invalid"
  mkdir -p "$forbidden/config/architecture/kalxas-root-template/$forbidden_root"
  printf 'must not materialize\n' \
    >"$forbidden/config/architecture/kalxas-root-template/$forbidden_root/content.txt"
  cut_fixture_commit "$forbidden" "fixture: add forbidden root $forbidden_root"
  forbidden_sha=$(git -C "$forbidden" rev-parse HEAD)
  expect_failure "root $forbidden_root destination" \
    "forbidden root component '$forbidden_root'" \
    "$KALXAS" --repository "$forbidden" --cut-sha "$forbidden_sha" \
    --output "$TMP/forbidden-$forbidden_root" \
    --evidence "$TMP/forbidden-$forbidden_root.evidence"
done

unsafe="$TMP/unsafe-source"
git clone -q "$fixture" "$unsafe"
git -C "$unsafe" config user.name "Unsafe fixture"
git -C "$unsafe" config user.email "unsafe@example.invalid"
rm "$unsafe/config/architecture/kalxas-root-template/README.md"
ln -s /etc/passwd "$unsafe/config/architecture/kalxas-root-template/README.md"
cut_fixture_commit "$unsafe" "fixture: add unsafe absolute symlink"
unsafe_sha=$(git -C "$unsafe" rev-parse HEAD)
expect_failure "unsafe symlink" "unsafe symlink target" \
  "$KALXAS" --repository "$unsafe" --cut-sha "$unsafe_sha" \
  --output "$TMP/unsafe" --evidence "$TMP/unsafe.evidence"

secret="$TMP/secret-source"
git clone -q "$fixture" "$secret"
git -C "$secret" config user.name "Secret fixture"
git -C "$secret" config user.email "secret@example.invalid"
printf '%s\n' \
  '[[rules]]' \
  'id = "poisoned-no-match"' \
  'description = "ambient config must not replace the default policy"' \
  "regex = '''THIS_LITERAL_MUST_NEVER_APPEAR_4f320248c9b34f72'''" \
  >"$TMP/poisoned-gitleaks.toml"
printf 'api_key = "Z5D31YJ7r1Qn8VgT2pL9mK4xC6bH0sWa"\n' \
  >"$secret/config/architecture/kalxas-root-template/secret.env"
cut_fixture_commit "$secret" "fixture: add detected secret"
secret_sha=$(git -C "$secret" rev-parse HEAD)
expect_failure "secret scan" "leaks found" \
  env \
  GITLEAKS_CONFIG="$TMP/poisoned-gitleaks.toml" \
  GITLEAKS_CONFIG_TOML="$(<"$TMP/poisoned-gitleaks.toml")" \
  "$KALXAS" --repository "$secret" --cut-sha "$secret_sha" \
  --output "$TMP/secret" --evidence "$TMP/secret.evidence"
[[ ! -e "$TMP/secret" && ! -e "$TMP/secret.evidence" ]] \
  || fail "secret rejection left partial outputs"

fallback="$TMP/fallback-source"
git clone -q "$fixture" "$fallback"
git -C "$fallback" config user.name "Fallback fixture"
git -C "$fallback" config user.email "fallback@example.invalid"
printf 'pluginManagement { includeBuild("../zw3rk") }\n' \
  >"$fallback/config/architecture/kalxas-root-template/settings.gradle.kts"
cut_fixture_commit "$fallback" "fixture: add sibling source fallback"
fallback_sha=$(git -C "$fallback" rev-parse HEAD)
expect_failure "source fallback" "forbidden source/dependency fallback" \
  "$KALXAS" --repository "$fallback" --cut-sha "$fallback_sha" \
  --output "$TMP/fallback" --evidence "$TMP/fallback.evidence"

collision="$TMP/collision-source"
git clone -q "$fixture" "$collision"
git -C "$collision" config user.name "Collision fixture"
git -C "$collision" config user.email "collision@example.invalid"
printf 'collision\n' >"$collision/owned/README.md"
cut_fixture_commit "$collision" "fixture: add case-fold destination collision"
perl -pi -e \
  's/\tkalxas-product\tkalxas\t/\treadme.md\tkalxas\t/' \
  "$collision/config/architecture/kalxas-extraction.paths"
cut_fixture_commit "$collision" "fixture: map owner tree over root template"
collision_sha=$(git -C "$collision" rev-parse HEAD)
expect_failure "case-fold collision" "case-fold-equivalent destination" \
  "$KALXAS" --repository "$collision" --cut-sha "$collision_sha" \
  --output "$TMP/collision" --evidence "$TMP/collision.evidence"

conditional="$TMP/conditional-source"
git clone -q "$fixture" "$conditional"
git -C "$conditional" config user.name "Conditional fixture"
git -C "$conditional" config user.email "conditional@example.invalid"
cut_fixture_make_conditional_commit "$conditional"
conditional_sha=$(git -C "$conditional" rev-parse HEAD)
expect_failure "conditional manifest" "unresolved conditional paths" \
  "$KALXAS" --repository "$conditional" --cut-sha "$conditional_sha" \
  --output "$TMP/conditional" --evidence "$TMP/conditional.evidence"

printf 'PASS: deterministic three-owner snapshot materializers\n'
