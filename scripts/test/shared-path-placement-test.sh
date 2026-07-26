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
  $'BASE_SHARED_SET\tpaths=168\tsha256=0694cbd65432ddcbef06422cf80b06b7e8c4eafb652b5ceb279a4b7822f86fcd'
assert_contains "current expanded set" "$output" \
  $'SHARED_SET\tpaths=171\tsha256=e7b6dfadd399c88ed3ef3f7d8cf44cc2eedebc0392f41f98452c21c93277f59e'
assert_contains "current placement catalog" "$output" \
  $'PLACEMENT_CATALOG\tsha256=4fdbc8477ad9ebcb3e2a270fc939672ab39cb8f479b46a2e4e614c0479a9bee7\trows=171'
assert_contains "notice authority remains explicit" "$output" \
  $'BLOCKED\tNOTICE\towner-specific-notice-wording'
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
git -C "$fixture" add \
  "$CATALOG_REL" \
  "$MANIFEST_REL" \
  scripts/check-shared-path-placement.sh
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

perl -pi -e \
  's/^NOTICE\towner-root-generated\tbitgongjakso,zw3rk,kalxas\tNOTICE\towner-specific\tall-owners\towner-specific-notice-wording\tBLOCKED$/NOTICE\towner-root-generated\tbitgongjakso,zw3rk,kalxas\tNOTICE\towner-specific\tall-owners\t-\tREADY/' \
  "$catalog"
expect_failure "notice authority cannot be silently promoted" \
  "NOTICE must remain BLOCKED on owner-specific-notice-wording" \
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
