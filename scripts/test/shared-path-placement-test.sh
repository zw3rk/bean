#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
CHECKER="$ROOT/scripts/check-shared-path-placement.sh"
CATALOG_REL=config/architecture/shared-path-placement.tsv
MANIFEST_REL=config/architecture/kalxas-extraction.paths
CANONICAL_CONTRACT_REL=config/architecture/repository-boundary-contracts.tsv
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-shared-path-placement-test.XXXXXX")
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
  || fail "current repository placement check failed: $output"
assert_contains "current repository pass" "$output" \
  $'PASS\tShared-path placement is explicit and complete'
assert_contains "base shared-set evidence" "$output" \
  $'BASE_SHARED_SET\tpaths=193\tsha256=282eeb23912d3cec36f2d4c2b1f28b2d41e17a1c2feeec4003d935f159877a3d'
assert_contains "current expanded set" "$output" \
  $'SHARED_SET\tpaths=196\tsha256=39517b5d6d9ae54a65a865bc5116c914270a7a6294f7340f8e25cb65f707acb7'
assert_contains "current placement catalog" "$output" \
  $'PLACEMENT_CATALOG\tsha256=964d177b472f3a75bdbefeccb9e1e6ff5f69d901b0d8f0b53686eb6b6c51fe83\trows=196'
[[ "$output" != *$'BLOCKED\tNOTICE'* ]] \
  || fail "notice authority is granted: NOTICE is still an explicit blocker"
blocker_count=$(printf '%s\n' "$output" | grep -c $'^BLOCKED\t' || true)
[[ "$blocker_count" == "2" ]] \
  || fail "expected exactly two remaining placement blockers, got $blocker_count"
assert_contains "coordinate conversion remains explicit" "$output" \
  $'BLOCKED\tconfig/architecture/owner-root-coordinate-conversion.tsv\tcoordinate-conversion-and-cold-owner-proof'
assert_contains "coordinator archive remains explicit" "$output" \
  $'BLOCKED\tconfig/architecture/shared-path-placement.tsv\tdurable-coordinator-archive-path'

fixture="$TMP/source"
git clone -q --shared "$ROOT" "$fixture"
catalog="$fixture/$CATALOG_REL"
catalog_backup="$TMP/catalog.tsv"
manifest="$fixture/$MANIFEST_REL"
manifest_backup="$TMP/manifest.paths"
cp "$ROOT/$CATALOG_REL" "$catalog"
cp "$ROOT/$MANIFEST_REL" "$manifest"
cp "$ROOT/scripts/check-shared-path-placement.sh" \
  "$fixture/scripts/check-shared-path-placement.sh"
for path in \
  scripts/architecture/finalize-zw3rk-source.sh \
  scripts/architecture/rename-no-replace.c \
  scripts/test/zw3rk-source-finalization-test.sh; do
  mkdir -p "$fixture/$(dirname "$path")"
  cp "$ROOT/$path" "$fixture/$path"
done
for owner in zw3rk bitgongjakso kalxas; do
  rm -rf "$fixture/config/architecture/$owner-root-template"
  cp -R "$ROOT/config/architecture/$owner-root-template" \
    "$fixture/config/architecture/$owner-root-template"
done
git -C "$fixture" add -f \
  config/architecture/zw3rk-root-template/buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt \
  config/architecture/bitgongjakso-root-template/buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt \
  config/architecture/kalxas-root-template/buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt
git -C "$fixture" add \
  "$CATALOG_REL" \
  "$MANIFEST_REL" \
  scripts/check-shared-path-placement.sh \
  scripts/architecture/finalize-zw3rk-source.sh \
  scripts/architecture/rename-no-replace.c \
  scripts/test/zw3rk-source-finalization-test.sh \
  config/architecture/zw3rk-root-template \
  config/architecture/bitgongjakso-root-template \
  config/architecture/kalxas-root-template
git -C "$fixture" config user.name "CUT-05A fixture"
git -C "$fixture" config user.email "cut05a@example.invalid"
if ! git -C "$fixture" diff --cached --quiet; then
  git -C "$fixture" commit -qm "fixture: current shared placement"
fi
cp "$catalog" "$catalog_backup"
cp "$manifest" "$manifest_backup"

expect_failure "cut-ready rejects authority blockers" \
  "--require-cut-ready rejects 2 blocked or planned placements" \
  "$CHECKER" --require-cut-ready "$fixture"

restore_fixture() {
  cp "$catalog_backup" "$catalog"
  cp "$manifest_backup" "$manifest"
  rm -f "$fixture/$CANONICAL_CONTRACT_REL"
}

resort_catalog() {
  {
    head -n 1 "$catalog"
    tail -n +2 "$catalog" | LC_ALL=C sort
  } >"$catalog.sorted"
  mv "$catalog.sorted" "$catalog"
}

perl -ni -e 'print unless /^NOTICE\t/' "$catalog"
expect_failure "missing placement row" "missing placement row for NOTICE" \
  "$CHECKER" "$fixture"
restore_fixture

sed -n '2p' "$catalog_backup" >>"$catalog"
expect_failure "duplicate placement row" "records are not in deterministic byte order" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e 'if (/^LICENSE\t/) { s/LICENSE/LICE\x0BNSE/ }' "$catalog"
expect_failure "literal control byte" "literal C0 or DEL byte is forbidden" \
  "$CHECKER" "$fixture"
restore_fixture

printf '%s\n' \
  $'not-tracked.txt\tsplit-coordinator-only\t-\t-\t-\tsplit-coordinator\t-\tREADY' \
  >>"$catalog"
resort_catalog
expect_failure "stale placement row" \
  "placement row is not a generated/shared-contract path: not-tracked.txt" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  's/^LICENSE\towner-root-copy\tbitgongjakso,zw3rk,kalxas\tLICENSE\t-\tsplit-coordinator\t-\tREADY$/LICENSE\towner-root-copy\tzw3rk\tLICENSE\t-\tsplit-coordinator\t-\tREADY/' \
  "$catalog"
expect_failure "legal file must reach every root" \
  "split-coordinator owner-root placement requires all three destination roots" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  's#^config/architecture/bean-supported-api[.]tsv\towner-root-copy\tzw3rk\t#config/architecture/bean-supported-api.tsv\towner-root-copy\tkalxas\t#' \
  "$catalog"
expect_failure "owner authority must match destination root" \
  "authority zw3rk is incompatible with destination roots kalxas" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  's#^config/architecture/zw3rk-artifact-family[.]tsv\towner-root-copy\tzw3rk\tconfig/architecture/zw3rk-artifact-family[.]tsv\t#config/architecture/zw3rk-artifact-family.tsv\towner-root-copy\tzw3rk\tconfig/architecture/bean-supported-api.tsv\t#' \
  "$catalog"
expect_failure "owner destinations are injective" \
  "duplicate owner-root destination zw3rk:config/architecture/bean-supported-api.tsv" \
  "$CHECKER" "$fixture"
restore_fixture

perl -ni -e 'print unless m{^config/architecture/kalxas-root-template/NOTICE\t}' "$catalog"
expect_failure "owner NOTICE delivery cannot be dropped" \
  "missing placement row for config/architecture/kalxas-root-template/NOTICE" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  's{^NOTICE\tsplit-coordinator-only\t-\t-\t-\tsplit-coordinator\t-\tREADY$}{NOTICE\towner-root-copy\tbitgongjakso,zw3rk,kalxas\tNOTICE\t-\tsplit-coordinator\t-\tREADY}' \
  "$catalog"
expect_failure "source notice cannot claim owner roots" \
  "duplicate owner-root destination bitgongjakso:NOTICE" \
  "$CHECKER" "$fixture"
restore_fixture

placement_header=$(head -n 1 "$catalog")
printf '%s\n' "$placement_header" >"$fixture/$CANONICAL_CONTRACT_REL"
expect_failure "placement schema cannot masquerade as PKG-06B contracts" \
  "repository-boundary-contracts.tsv cannot use the shared-path placement schema" \
  "$CHECKER" "$fixture"
restore_fixture

printf 'fixture\n' >"$fixture/new-shared.txt"
git -C "$fixture" add new-shared.txt
printf '%s\n' \
  $'classify\tgenerated/shared-contract\tliteral\tnew-shared.txt\t-\tsplit-coordinator\t-\t-\t-' \
  >>"$manifest"
{
  head -n 1 "$manifest"
  tail -n +2 "$manifest" | LC_ALL=C sort
} >"$manifest.sorted"
mv "$manifest.sorted" "$manifest"
expect_failure "new shared path fails closed" \
  "missing placement row for new-shared.txt" \
  "$CHECKER" "$fixture"

printf 'PASS: shared-path placement catalog closes the generated/shared-contract set\n'
