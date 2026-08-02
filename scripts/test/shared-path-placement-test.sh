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

help=$("$CHECKER" --help)
for retired_option in \
  --coordinate-transition-record \
  --coordinate-terminal-closure \
  --coordinate-zw3rk-owner-manifest \
  --coordinate-bitgongjakso-owner-manifest \
  --coordinate-kalxas-owner-manifest \
  --coordinate-acceptance-manifest; do
  [[ "$help" != *"$retired_option"* ]] \
    || fail "placement help retains retired evidence option: $retired_option"
  expect_failure "retired placement evidence option $retired_option" \
    "unknown option: $retired_option" \
    "$CHECKER" "$retired_option" "$ROOT"
done

required_coordinator_paths=(
  lode/handoff/2026-07-27-owner-proof-generation-package.md
  lode/handoff/2026-07-28-owner-coordinate-readiness-contract.md
  lode/handoff/2026-07-30-idempotent-local-split-materializer.md
  scripts/architecture/build-r12-census-classes.sh
  scripts/architecture/generate-owner-cold-proof-candidate.sh
  scripts/architecture/package-owner-cold-proof-bundle.sh
  scripts/architecture/run-two-build-artifact-proof.sh
  scripts/architecture/verify-owner-cold-proof-bundle.sh
  scripts/check-owner-coordinate-conversion.sh
  scripts/test/generate-owner-cold-proof-candidate-test.sh
  scripts/test/owner-cold-proof-bundle-test.sh
  scripts/test/owner-coordinate-readiness-test.sh
  scripts/test/package-owner-cold-proof-bundle-test.sh
  scripts/test/r12-census-classes-build-test.sh
  scripts/test/two-build-artifact-proof-test.sh
)
for path in config/architecture/r12-census-class-tasks.txt "${required_coordinator_paths[@]}"; do
  grep -Fqxe \
    "$path"$'\tsplit-coordinator-only\t-\t-\t-\tsplit-coordinator\t-\tREADY' \
    "$ROOT/$CATALOG_REL" \
    || fail "missing split-coordinator-only placement for $path"
done

output=$("$CHECKER" "$ROOT" 2>&1) \
  || fail "current repository placement check failed: $output"
assert_contains "current repository pass" "$output" \
  $'PASS\tShared-path placement is explicit and complete'
assert_contains "base shared-set evidence" "$output" \
  $'BASE_SHARED_SET\tpaths=221\tsha256=feb34b67162005db540898bab68c84ccad52aa72cc215b06d4bf575dd4a4216e'
assert_contains "current expanded set" "$output" \
  $'SHARED_SET\tpaths=224\tsha256=06cd75ff404b1567cff4d2d209b3893a2b8ced1486e30226a5f712facca0e17c'
assert_contains "current placement catalog" "$output" \
  $'PLACEMENT_CATALOG\tsha256=25a890a1224b6c38da65d2be235a2f8c838ff556dd314f10ee5e4bdad9297fde\trows=224'
[[ "$output" != *$'BLOCKED\tNOTICE'* ]] \
  || fail "notice authority is granted: NOTICE is still an explicit blocker"
blocker_count=$(printf '%s\n' "$output" | grep -c $'^BLOCKED\t' || true)
[[ "$blocker_count" == "0" ]] \
  || fail "expected no remaining placement blockers, got $blocker_count"
grep -Fqxe \
  $'config/architecture/owner-root-coordinate-conversion.tsv\tsplit-coordinator-only\t-\t-\t-\tsplit-coordinator\t-\tREADY' \
  "$ROOT/$CATALOG_REL" \
  || fail "coordinate contract is not an exact READY coordinator-only placement"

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
cp "$ROOT/scripts/check-owner-coordinate-conversion.sh" \
  "$fixture/scripts/check-owner-coordinate-conversion.sh"
cp "$ROOT/lode/handoff/2026-07-28-split-metadata-reconciliation.md" \
  "$fixture/lode/handoff/2026-07-28-split-metadata-reconciliation.md"
cp "$ROOT/lode/handoff/2026-07-28-owner-coordinate-readiness-contract.md" \
  "$fixture/lode/handoff/2026-07-28-owner-coordinate-readiness-contract.md"
cp "$ROOT/lode/handoff/2026-07-30-idempotent-local-split-materializer.md" \
  "$fixture/lode/handoff/2026-07-30-idempotent-local-split-materializer.md"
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
  lode/handoff/2026-07-28-owner-coordinate-readiness-contract.md \
  lode/handoff/2026-07-28-split-metadata-reconciliation.md \
  lode/handoff/2026-07-30-idempotent-local-split-materializer.md \
  scripts/check-owner-coordinate-conversion.sh \
  scripts/check-shared-path-placement.sh \
  config/architecture/zw3rk-root-template \
  config/architecture/bitgongjakso-root-template \
  config/architecture/kalxas-root-template
git -C "$fixture" config user.name "CUT-05A fixture"
git -C "$fixture" config user.email "cut05a@example.invalid"
git -C "$fixture" config commit.gpgSign false
if ! git -C "$fixture" diff --cached --quiet; then
  git -C "$fixture" commit -qm "fixture: current shared placement"
fi
cp "$catalog" "$catalog_backup"
cp "$manifest" "$manifest_backup"

cut_ready_output=$("$CHECKER" --require-cut-ready "$fixture" 2>&1) \
  || fail "cut-ready placement unexpectedly failed: $cut_ready_output"
assert_contains "cut-ready placement pass" "$cut_ready_output" \
  $'PASS\tShared-path placement is explicit and complete'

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
