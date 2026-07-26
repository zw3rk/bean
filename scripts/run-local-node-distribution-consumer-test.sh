#!/usr/bin/env bash
# Bitgong consumer proof: exercise one already verified and extracted node over its public wire.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
DISTRIBUTION=
GRADLE=${GRADLE:-gradle}

usage() {
  printf '%s\n' \
    'usage: scripts/run-local-node-distribution-consumer-test.sh' \
    '       --distribution VERIFIED_EXTRACTED_NODE [--gradle GRADLE_EXECUTABLE]'
}

while (($#)); do
  case "$1" in
    --distribution)
      shift
      DISTRIBUTION=${1-}
      ;;
    --gradle)
      shift
      GRADLE=${1-}
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      printf '✗ unknown argument: %s\n' "$1" >&2
      usage >&2
      exit 2
      ;;
  esac
  shift
done

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

[[ -n "$DISTRIBUTION" && -d "$DISTRIBUTION" ]] \
  || fail "--distribution must name a verified extracted node directory"
DISTRIBUTION=$(cd "$DISTRIBUTION" && pwd -P)
[[ -x "$DISTRIBUTION/bin/cardano-bean" ]] \
  || fail "distribution lacks executable bin/cardano-bean"
[[ -n "$GRADLE" ]] || fail "--gradle must not be empty"
command -v "$GRADLE" >/dev/null 2>&1 \
  || fail "Gradle is unavailable; run inside the Nix dev shell"

cd "$ROOT"
"$GRADLE" --no-daemon :tx-fuzzer:distributionTest \
  -PnodeDistribution="$DISTRIBUTION" --max-workers=1 --console=plain

printf 'PASS: Bitgong consumed the external node distribution over local N2C: %s\n' \
  "$DISTRIBUTION"
