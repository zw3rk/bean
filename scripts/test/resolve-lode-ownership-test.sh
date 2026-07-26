#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
CLASSIFIER="$ROOT/scripts/architecture/classify-lode-ownership.sh"
RESOLVER="$ROOT/scripts/architecture/resolve-lode-ownership.sh"
HEADER=$'record\tdisposition\tmatch\tsource\tdestination\tauthority\tresolver\tpredicate\tdeadline'

tmp=$(mktemp -d "${TMPDIR:-/tmp}/bean-resolve-lode-ownership-test.XXXXXX")
trap 'rm -rf "$tmp"' EXIT

fixture="$tmp/repository"
mkdir -p "$fixture/config/architecture" "$fixture/lode/plan" "$fixture/lode/reports"
git -C "$fixture" init -q
git -C "$fixture" config user.email fixture@example.invalid
git -C "$fixture" config user.name Fixture

printf 'root\n' >"$fixture/lode/README.md"
printf 'node\n' >"$fixture/lode/plan/consensus-replay.md"
printf 'index\n' >"$fixture/lode/plan/bean-index-backfill.md"
printf 'relay\n' >"$fixture/lode/plan/relay-wavefront.md"
printf 'shared\n' >"$fixture/lode/reports/split-contract.md"
printf '%s\n' \
  $'path\towner\treason' \
  $'lode/reports/split-contract.md\tshared\tcross-repository-contract' \
  >"$fixture/config/architecture/lode-owner-overrides.tsv"

{
  printf '%s\n' "$HEADER"
  printf '%s\n' \
    $'classify\tconditional\tliteral\tlode/README.md\t-\tsplit-coordinator\tPKG-06C\treviewed\tbefore-cut' \
    $'classify\tconditional\tliteral\tlode/plan/bean-index-backfill.md\t-\tsplit-coordinator\tPKG-06C\treviewed\tbefore-cut' \
    $'classify\tconditional\tliteral\tlode/plan/consensus-replay.md\t-\tsplit-coordinator\tPKG-06C\treviewed\tbefore-cut' \
    $'classify\tconditional\tliteral\tlode/plan/relay-wavefront.md\t-\tsplit-coordinator\tPKG-06C\treviewed\tbefore-cut' \
    $'classify\tgenerated/shared-contract\tliteral\tlode/reports/split-contract.md\t-\tsplit-coordinator\t-\t-\t-' \
    | LC_ALL=C sort
} >"$fixture/config/architecture/kalxas-extraction.paths"
printf '%s\n' "$HEADER" \
  >"$fixture/config/architecture/bitgongjakso-extraction.paths"
printf '%s\n' "$HEADER" \
  >"$fixture/config/architecture/zw3rk-bean-retained.paths"

git -C "$fixture" add .
git -C "$fixture" commit -qm fixture
"$CLASSIFIER" --write "$fixture"
"$RESOLVER" --write "$fixture"
"$RESOLVER" --check "$fixture"

grep -Fqx \
  $'classify\trepository-global-replacement\tliteral\tlode/README.md\t-\tsplit-coordinator\t-\t-\t-' \
  "$fixture/config/architecture/kalxas-extraction.paths"
grep -Fqx \
  $'classify\tkalxas-moved\tliteral\tlode/plan/bean-index-backfill.md\tlode/plan/bean-index-backfill.md\tkalxas\t-\t-\t-' \
  "$fixture/config/architecture/kalxas-extraction.paths"
grep -Fqx \
  $'classify\tbitgongjakso-moved\tliteral\tlode/plan/relay-wavefront.md\tlode/plan/relay-wavefront.md\tbitgongjakso\t-\t-\t-' \
  "$fixture/config/architecture/bitgongjakso-extraction.paths"
grep -Fqx \
  $'classify\tzw3rk-retained\tliteral\tlode/plan/consensus-replay.md\tlode/plan/consensus-replay.md\tzw3rk\t-\t-\t-' \
  "$fixture/config/architecture/zw3rk-bean-retained.paths"
grep -Fqx \
  $'classify\tgenerated/shared-contract\tliteral\tlode/reports/split-contract.md\t-\tsplit-coordinator\t-\t-\t-' \
  "$fixture/config/architecture/kalxas-extraction.paths"

printf '%s\n' \
  $'path\towner\treason' \
  $'lode/reports/split-contract.md\tzw3rk\tsilently-reowned' \
  >"$fixture/config/architecture/lode-owner-overrides.tsv"
"$CLASSIFIER" --write "$fixture"
if "$RESOLVER" --write "$fixture" >"$tmp/reowned.out" 2>"$tmp/reowned.err"; then
  printf 'expected silently re-owned shared contract to fail\n' >&2
  exit 1
fi
grep -Fq 'existing shared contract is not declared shared in catalog' "$tmp/reowned.err"

printf 'PASS: resolved lode ownership fixtures\n'
