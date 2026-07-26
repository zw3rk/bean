#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
CLASSIFIER="$ROOT/scripts/architecture/classify-lode-ownership.sh"

tmp=$(mktemp -d "${TMPDIR:-/tmp}/bean-lode-ownership-test.XXXXXX")
trap 'rm -rf "$tmp"' EXIT

fixture="$tmp/repository"
mkdir -p "$fixture/config/architecture" "$fixture/lode/plan" "$fixture/lode/reports"
git -C "$fixture" init -q
git -C "$fixture" config user.email fixture@example.invalid
git -C "$fixture" config user.name Fixture

printf 'root\n' >"$fixture/lode/README.md"
printf 'index\n' >"$fixture/lode/plan/index.md"
printf 'node\n' >"$fixture/lode/plan/consensus-replay.md"
printf 'index\n' >"$fixture/lode/plan/bean-index-backfill.md"
printf 'relay\n' >"$fixture/lode/plan/relay-wavefront.md"
printf 'mixed\n' >"$fixture/lode/reports/relay-sentry-audit.md"
printf 'shared\n' >"$fixture/lode/reports/split-contract.md"
printf '%s\n' \
  $'path\towner\treason' \
  $'lode/reports/relay-sentry-audit.md\tzw3rk\tmixed-historical-audit' \
  $'lode/reports/split-contract.md\tshared\tcross-repository-contract' \
  >"$fixture/config/architecture/lode-owner-overrides.tsv"
git -C "$fixture" add .
git -C "$fixture" commit -qm fixture

"$CLASSIFIER" --write "$fixture"
"$CLASSIFIER" --check "$fixture"

grep -Fqx $'lode/README.md\treplace\tsplit-coordinator\trepository-local-generated-index' \
  "$fixture/config/architecture/lode-ownership.tsv"
grep -Fqx $'lode/plan/index.md\treplace\tsplit-coordinator\trepository-local-generated-index' \
  "$fixture/config/architecture/lode-ownership.tsv"
grep -Fqx $'lode/plan/consensus-replay.md\tmove\tzw3rk\tdefault-node-or-split-provenance' \
  "$fixture/config/architecture/lode-ownership.tsv"
grep -Fqx $'lode/plan/bean-index-backfill.md\tmove\tkalxas\tpath-subject-kalxas' \
  "$fixture/config/architecture/lode-ownership.tsv"
grep -Fqx $'lode/plan/relay-wavefront.md\tmove\tbitgongjakso\tpath-subject-bitgongjakso' \
  "$fixture/config/architecture/lode-ownership.tsv"
grep -Fqx $'lode/reports/relay-sentry-audit.md\tmove\tzw3rk\tmixed-historical-audit' \
  "$fixture/config/architecture/lode-ownership.tsv"
grep -Fqx $'lode/reports/split-contract.md\tshared\tsplit-coordinator\tcross-repository-contract' \
  "$fixture/config/architecture/lode-ownership.tsv"

printf 'stale\n' >>"$fixture/config/architecture/lode-ownership.tsv"
if "$CLASSIFIER" --check "$fixture" >"$tmp/stale.out" 2>"$tmp/stale.err"; then
  printf 'expected stale generated catalog to fail\n' >&2
  exit 1
fi
grep -Fq 'stale generated catalog' "$tmp/stale.err"

printf '%s\n' $'path\towner\treason' \
  >"$fixture/config/architecture/lode-owner-overrides.tsv"
if "$CLASSIFIER" --write "$fixture" >"$tmp/conflict.out" 2>"$tmp/conflict.err"; then
  printf 'expected mixed-subject path without override to fail\n' >&2
  exit 1
fi
grep -Fq 'mixed-subject path requires exact override' "$tmp/conflict.err"

printf '%s\n' \
  $'path\towner\treason' \
  $'lode/plan/consensus-replay.md\tkalxas\treviewed-subject-correction' \
  $'lode/reports/relay-sentry-audit.md\tzw3rk\tmixed-historical-audit' \
  $'lode/reports/split-contract.md\tshared\tcross-repository-contract' \
  >"$fixture/config/architecture/lode-owner-overrides.tsv"
"$CLASSIFIER" --write "$fixture"
grep -Fqx $'lode/plan/consensus-replay.md\tmove\tkalxas\treviewed-subject-correction' \
  "$fixture/config/architecture/lode-ownership.tsv"

printf 'PASS: lode ownership classifier fixtures\n'
