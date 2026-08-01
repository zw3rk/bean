#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
CHECKER="$ROOT/scripts/check-repository-boundary-contracts.sh"
DEPENDENCY_CHECKER="$ROOT/scripts/check-dependency-direction.sh"
PUBLICATION_CHECKER="$ROOT/scripts/check-local-artifact-publication.sh"
CATALOG_REL=config/architecture/repository-boundary-contracts.tsv
MANIFEST_REL=config/architecture/kalxas-extraction.paths
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-repository-contracts-test.XXXXXX")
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
[[ -x "$DEPENDENCY_CHECKER" ]] || fail "missing dependency-direction checker: $DEPENDENCY_CHECKER"
[[ -x "$PUBLICATION_CHECKER" ]] || fail "missing artifact-publication checker: $PUBLICATION_CHECKER"

if grep -q $'^ARTIFACT-TEST-FIXTURES-V0\t' "$ROOT/$CATALOG_REL"; then
  fail "retired cross-owner test-fixture contract remains in the catalog"
fi

dependency_output=$("$DEPENDENCY_CHECKER" "$ROOT" 2>&1) \
  || fail "dependency-direction authority failed: $dependency_output"
assert_contains "dependency-direction is the testkit-edge authority" "$dependency_output" \
  "✓ dependency direction:"
publication_output=$("$PUBLICATION_CHECKER" "$ROOT" 2>&1) \
  || fail "artifact-publication boundary failed: $publication_output"
assert_contains "publication still excludes private testkit" "$publication_output" \
  "PASS: local artifact publication boundary"

output=$("$CHECKER" "$ROOT" 2>&1) \
  || fail "current repository contract catalog failed: $output"
repeat=$("$CHECKER" "$ROOT" 2>&1) \
  || fail "repeat repository contract catalog failed: $repeat"
[[ "$output" == "$repeat" ]] || fail "checker output is not deterministic"
assert_contains "catalog pass" "$output" \
  $'PASS\tRepository-boundary contract catalog is complete'
assert_contains "catalog hash" "$output" \
  $'CATALOG\tsha256=c64334336e980ac55f9a3212fd75092014bfe87b2e4aba6dfabd94de9db4a76a\trows=48'
assert_contains "catalog scope" "$output" $'SCOPE\tcontracts=48\tcategories=9'
assert_contains "source blockers remain explicit" "$output" \
  $'STATUS\tSOURCE-BLOCKED\tcount=0'
assert_contains "source-ready contracts remain explicit" "$output" \
  $'STATUS\tSOURCE-READY\tcount=42'
assert_contains "deploy blockers remain explicit" "$output" \
  $'STATUS\tDEPLOY-BLOCKED\tcount=6'
assert_contains "deploy-ready contracts remain explicit" "$output" \
  $'STATUS\tDEPLOY-READY\tcount=0'

fixture="$TMP/source"
git clone -q --shared "$ROOT" "$fixture"
catalog="$fixture/$CATALOG_REL"
manifest="$fixture/$MANIFEST_REL"
cp "$ROOT/$CATALOG_REL" "$catalog"
cp "$ROOT/$MANIFEST_REL" "$manifest"
cp "$ROOT/scripts/check-repository-boundary-contracts.sh" \
  "$fixture/scripts/check-repository-boundary-contracts.sh"
git -C "$fixture" add \
  "$CATALOG_REL" \
  "$MANIFEST_REL" \
  scripts/check-repository-boundary-contracts.sh
git -C "$fixture" config user.name "PKG-06B fixture"
git -C "$fixture" config user.email "pkg06b@example.invalid"
if ! git -C "$fixture" diff --cached --quiet; then
  git -C "$fixture" commit -qm "fixture: current contract catalog"
fi
catalog_backup="$TMP/catalog.tsv"
cp "$catalog" "$catalog_backup"

restore_catalog() {
  cp "$catalog_backup" "$catalog"
}

resort_catalog() {
  {
    head -n 1 "$catalog"
    tail -n +2 "$catalog" | LC_ALL=C sort
  } >"$catalog.sorted"
  mv "$catalog.sorted" "$catalog"
}

source_ready_output=$("$CHECKER" --require-source-ready "$fixture" 2>&1) \
  || fail "source readiness rejected the closed catalog: $source_ready_output"
assert_contains "source readiness accepts the closed catalog" "$source_ready_output" \
  $'STATUS\tSOURCE-BLOCKED\tcount=0'

printf '%s\n' \
  $'ARTIFACT-TEST-FIXTURES-V0\tsource-artifact\tzw3rk\trepo:testkit\tkalxas\tartifact:accepted-test-fixtures\t0.x-proposed-fixtures\tlockstep-0.x\trepo:config/architecture/bean-supported-api.tsv\tmanual-versioned\tbash scripts/check-bean-supported-api.sh\tbash scripts/test/bean-supported-api-test.sh\tadditive-fixture-version-then-consumer-migration\tsource:CUT-06:owner=zw3rk:predicate=accepted-test-fixture-family\tD-02B\tSOURCE-BLOCKED' \
  >>"$catalog"
resort_catalog
expect_failure "retired test-fixture contract cannot return" \
  "contract ID is not in the closed PKG-06B scope: ARTIFACT-TEST-FIXTURES-V0" \
  "$CHECKER" "$fixture"
restore_catalog

perl -ni -e 'print unless /^WALLET-REST-MATCHES-V1\t/' "$catalog"
expect_failure "required scope row" \
  "missing required contract ID: WALLET-REST-MATCHES-V1" \
  "$CHECKER" "$fixture"
restore_catalog

sed -n '2p' "$catalog_backup" >>"$catalog"
expect_failure "duplicate ID" "records are not in deterministic byte order" \
  "$CHECKER" "$fixture"
restore_catalog

perl -pi -e 'if ($. == 2) { s/^[^\t]+// }' "$catalog"
expect_failure "missing ID" "empty field 1" "$CHECKER" "$fixture"
restore_catalog

perl -pi -e \
  'if (/^SENTRY-EVENT-V2\t/) { s#repo:sentry-event/src/test/resources/contracts/repository-boundary/jvm-sentry-event-v2[.]cbor#repo:missing/sentry-event.cbor# }' \
  "$catalog"
expect_failure "missing ready fixture" \
  "repository path is not tracked: missing/sentry-event.cbor" \
  "$CHECKER" "$fixture"
restore_catalog

perl -pi -e \
  'if (/^WIRE-MUX-SDU-V1\t/) { chomp; @f = split(/\t/, $_, -1); $f[10] = "bash repo:scripts/not-a-test.sh"; $_ = join("\t", @f) . "\n" }' \
  "$catalog"
expect_failure "missing test command path" \
  "repository path is not tracked: scripts/not-a-test.sh" \
  "$CHECKER" "$fixture"
restore_catalog

perl -pi -e \
  'if (/^WIRE-MUX-SDU-V1\t/) { chomp; @f = split(/\t/, $_, -1); $f[10] = "bash scripts/not-a-real-test.sh"; $f[11] = "bash scripts/not-a-real-test.sh"; $_ = join("\t", @f) . "\n" }' \
  "$catalog"
expect_failure "nonexistent positive and negative command" \
  "command repository path is absent from the current worktree: scripts/not-a-real-test.sh" \
  "$CHECKER" "$fixture"
restore_catalog

perl -pi -e \
  'if (/^DEPLOY-SENTRY-FLY-V1\t/) { s#deploy:PKG-12D:owner=kalxas:predicate=sentry-canary-green#deploy:FAKE-PRODUCER:owner=zw3rk:predicate=x# }' \
  "$catalog"
expect_failure "unauthorized deployment gate" \
  "closed semantic mapping differs for DEPLOY-SENTRY-FLY-V1" \
  "$CHECKER" "$fixture"
restore_catalog

perl -pi -e '
  if (/^(ARTIFACT-BOM-V0|DEPLOY-SENTRY-FLY-V1)\t/) {
    chomp;
    @f = split(/\t/, $_, -1);
    if ($f[0] eq "ARTIFACT-BOM-V0") {
      $f[1] = "deploy-surface";
      $f[13] = "deploy:PKG-12D:owner=kalxas:predicate=sentry-canary-green";
      $f[15] = "DEPLOY-BLOCKED";
    } else {
      $f[1] = "source-artifact";
      $f[13] = "source:landed";
      $f[15] = "SOURCE-READY";
    }
    $_ = join("\t", @f) . "\n";
  }' "$catalog"
resort_catalog
expect_failure "category, gate, and status swap preserves aggregate counts" \
  "closed semantic mapping differs for ARTIFACT-BOM-V0" \
  "$CHECKER" "$fixture"
restore_catalog

perl -pi -e \
  'if (/^WIRE-MUX-SDU-V1\t/) { s#repo:network-mux#repo:network-mux!not-a-path# }' \
  "$catalog"
expect_failure "malformed repository token" \
  "malformed repository token 'repo:network-mux!not-a-path'" \
  "$CHECKER" "$fixture"
restore_catalog

rm "$fixture/scripts/stage-local-node-distribution.sh"
expect_failure "tracked but deleted current worktree path" \
  "repository path is absent from the current worktree: scripts/stage-local-node-distribution.sh" \
  "$CHECKER" "$fixture"
git -C "$fixture" restore scripts/stage-local-node-distribution.sh

perl -pi -e \
  'if (/^DEPLOY-COORDINATOR-CF-V1\t/) { s#deploy:PKG-12B:owner=kalxas:predicate=coordinator-canary-green#-# }' \
  "$catalog"
expect_failure "blocked deployment predicate" \
  "DEPLOY-BLOCKED row requires deploy:PRODUCER:owner=OWNER:predicate=PREDICATE" \
  "$CHECKER" "$fixture"
restore_catalog

printf '%s\n' \
  $'ZZZ-STALE\tsource-wire\tzw3rk\trepo:network-mux\tbitgongjakso\trepo:relay-runtime\tv1\tlockstep-0.x\trepo:cddl/specs/chain-sync.cddl\t-\tgradle :network-mux:test\tgradle :network-mux:test\tcompatible-reader-first\tsource:PKG-06B:owner=zw3rk:predicate=present\tD-02A\tSOURCE-READY' \
  >>"$catalog"
resort_catalog
expect_failure "unknown inventory row" \
  "contract ID is not in the closed PKG-06B scope: ZZZ-STALE" \
  "$CHECKER" "$fixture"

printf 'PASS: PKG-06B repository-boundary contract catalog fixtures\n'
