#!/usr/bin/env bash
# Vendor the upstream IntersectMBO/plutus UPLC conformance corpus (Apache-2.0) —
# a shallow, blobless, sparse clone of just plutus-conformance/test-cases/uplc.
#
# It uses the same .uplc / .uplc.expected file format as the PluC reference
# snapshot, so ConformanceTest runs against it directly via
# -Dpluc.conformance.dir. We vendor it because the PluC snapshot predates the
# VanRossum (PV11) builtins (BLS multiScalarMul, the multi-asset Value ops, the
# full Array set), so it is the authoritative source for their conformance
# vectors. Kept out of the repo (it is large and tracks upstream).
#
# Usage: fetch-plutus-conformance.sh [<dest>] [<revision>]
#
# Without a revision the clone tracks upstream master (what scripts/conformance-upstream.sh
# compares against). With a revision (a full commit sha) the clone is checked out at exactly that
# commit and also carries plutus-core/cost-model/data, so a pinned corpus can be re-vendored with
# the cost parameters its runner uses — e.g. the plutus 1.71.0.0 corpus under
# plutus-uplc/conformance/plutus-1.71.0.0/ (its README names the revision).
set -euo pipefail

dest="${1:-${HOME}/Projects/iohk/plutus-conformance}"
rev="${2:-}"
sub="plutus-conformance/test-cases/uplc"
costs="plutus-core/cost-model/data"

if [ -n "${rev}" ] && ! [[ "${rev}" =~ ^[0-9a-f]{40}$ ]]; then
  echo "✗ revision must be a full 40-hex commit sha, got: ${rev}" >&2
  exit 2
fi

if [ ! -d "${dest}/.git" ]; then
  echo "↓ cloning upstream plutus-conformance → ${dest}"
  git clone --depth 1 --filter=blob:none --sparse \
    https://github.com/IntersectMBO/plutus.git "${dest}"
fi

if [ -n "${rev}" ]; then
  echo "↻ checking out ${rev} in ${dest}"
  git -C "${dest}" sparse-checkout set "${sub}" "${costs}"
  git -C "${dest}" fetch --depth 1 origin "${rev}"
  git -C "${dest}" checkout --detach "${rev}"
  test "$(git -C "${dest}" rev-parse HEAD)" = "${rev}" \
    || { echo "✗ ${dest} is not at ${rev}" >&2; exit 1; }
else
  echo "↻ updating ${dest}"
  git -C "${dest}" sparse-checkout set "${sub}"
  git -C "${dest}" fetch --depth 1 origin master >/dev/null 2>&1 || true
  git -C "${dest}" reset --hard origin/master >/dev/null 2>&1 || true
fi

corpus="${dest}/${sub}/evaluation"
test -d "${corpus}" || { echo "✗ corpus not found at ${corpus}" >&2; exit 1; }
echo "✓ corpus: ${corpus}"
echo "  cases:  $(find "${corpus}" -name '*.uplc' | wc -l | tr -d ' ')"
if [ -n "${rev}" ]; then
  echo "  costs:  ${dest}/${costs}"
fi
