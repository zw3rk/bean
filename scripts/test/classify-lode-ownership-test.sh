#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
CLASSIFIER="$ROOT/scripts/architecture/classify-lode-ownership.sh"

tmp=$(mktemp -d "${TMPDIR:-/tmp}/bean-lode-ownership-test.XXXXXX")
trap 'rm -rf "$tmp"' EXIT

fixture="$tmp/repository"
mkdir -p \
  "$fixture/config/architecture" \
  "$fixture/lode/handoff" \
  "$fixture/lode/plan" \
  "$fixture/lode/reports/preview-lsm-smoke" \
  "$fixture/lode/runbooks"
git -C "$fixture" init -q
git -C "$fixture" config user.email fixture@example.invalid
git -C "$fixture" config user.name Fixture
git -C "$fixture" config commit.gpgSign false

printf 'root\n' >"$fixture/lode/README.md"
printf 'index\n' >"$fixture/lode/plan/index.md"
printf 'node\n' >"$fixture/lode/plan/consensus-replay.md"
printf 'index\n' >"$fixture/lode/plan/bean-index-backfill.md"
printf 'relay\n' >"$fixture/lode/plan/relay-wavefront.md"
printf 'index evidence\n' >"$fixture/lode/reports/preview-lsm-smoke/evidence.tsv"
printf 'mixed\n' >"$fixture/lode/reports/relay-sentry-audit.md"
printf 'shared\n' >"$fixture/lode/reports/split-contract.md"
printf 'owner proof\n' >"$fixture/lode/handoff/owner-proof-generation.md"
printf 'operator\n' >"$fixture/lode/runbooks/connect-to-preview.md"
printf 'mixed correctness and operations\n' \
  >"$fixture/lode/runbooks/fork-choice-differential.md"
printf '%s\n' \
  $'path\towner\treason' \
  $'lode/handoff/owner-proof-generation.md\tshared\tcross-repository-owner-proof-generation-contract' \
  $'lode/reports/relay-sentry-audit.md\tzw3rk\tmixed-historical-audit' \
  $'lode/reports/split-contract.md\tshared\tcross-repository-contract' \
  $'lode/runbooks/connect-to-preview.md\tbitgongjakso\toperator-integration-runbook' \
  $'lode/runbooks/fork-choice-differential.md\tshared\tzw3rk-correctness-and-bitgongjakso-operator-contract' \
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
grep -Fqx $'lode/reports/preview-lsm-smoke/evidence.tsv\tmove\tkalxas\tpath-subject-kalxas' \
  "$fixture/config/architecture/lode-ownership.tsv"
grep -Fqx $'lode/reports/relay-sentry-audit.md\tmove\tzw3rk\tmixed-historical-audit' \
  "$fixture/config/architecture/lode-ownership.tsv"
grep -Fqx $'lode/reports/split-contract.md\tshared\tsplit-coordinator\tcross-repository-contract' \
  "$fixture/config/architecture/lode-ownership.tsv"
grep -Fqx $'lode/handoff/owner-proof-generation.md\tshared\tsplit-coordinator\tcross-repository-owner-proof-generation-contract' \
  "$fixture/config/architecture/lode-ownership.tsv"
grep -Fqx $'lode/runbooks/connect-to-preview.md\tmove\tbitgongjakso\toperator-integration-runbook' \
  "$fixture/config/architecture/lode-ownership.tsv"
grep -Fqx $'lode/runbooks/fork-choice-differential.md\tshared\tsplit-coordinator\tzw3rk-correctness-and-bitgongjakso-operator-contract' \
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
  $'lode/handoff/owner-proof-generation.md\tshared\tcross-repository-owner-proof-generation-contract' \
  $'lode/plan/consensus-replay.md\tkalxas\treviewed-subject-correction' \
  $'lode/reports/relay-sentry-audit.md\tzw3rk\tmixed-historical-audit' \
  $'lode/reports/split-contract.md\tshared\tcross-repository-contract' \
  $'lode/runbooks/connect-to-preview.md\tbitgongjakso\toperator-integration-runbook' \
  $'lode/runbooks/fork-choice-differential.md\tshared\tzw3rk-correctness-and-bitgongjakso-operator-contract' \
  >"$fixture/config/architecture/lode-owner-overrides.tsv"
"$CLASSIFIER" --write "$fixture"
grep -Fqx $'lode/plan/consensus-replay.md\tmove\tkalxas\treviewed-subject-correction' \
  "$fixture/config/architecture/lode-ownership.tsv"

printf 'PASS: lode ownership classifier fixtures\n'
