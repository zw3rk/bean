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
set -euo pipefail

dest="${1:-${HOME}/Projects/iohk/plutus-conformance}"
sub="plutus-conformance/test-cases/uplc"

if [ -d "${dest}/.git" ]; then
  echo "↻ updating ${dest}"
  git -C "${dest}" fetch --depth 1 origin master >/dev/null 2>&1 || true
  git -C "${dest}" reset --hard origin/master >/dev/null 2>&1 || true
else
  echo "↓ cloning upstream plutus-conformance → ${dest}"
  git clone --depth 1 --filter=blob:none --sparse \
    https://github.com/IntersectMBO/plutus.git "${dest}"
  git -C "${dest}" sparse-checkout set "${sub}"
fi

corpus="${dest}/${sub}/evaluation"
test -d "${corpus}" || { echo "✗ corpus not found at ${corpus}" >&2; exit 1; }
echo "✓ corpus: ${corpus}"
echo "  cases:  $(find "${corpus}" -name '*.uplc' | wc -l | tr -d ' ')"
