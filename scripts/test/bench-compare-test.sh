#!/usr/bin/env bash
# Test the bench-compare regression gate on synthetic metrics JSON: it must flag a real regression,
# pass run-to-run noise and improvements, and refuse void or unlike-for-like comparisons. Run by
# `make lint` (no JVM, no real benchmark data needed).
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
compare="$here/../bench-compare.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# A baseline: 100 blocks/s, tight spread (MAD 1 ⇒ noise gate 2%), correct.
cat >"$tmp/base.json" <<'JSON'
{"corpus":"c","config":{"validate":"none","witness":"serial","mempool":"off"},
 "summary":{"medianBlocksPerSec":100.0,"madBlocksPerSec":1.0,"correct":true}}
JSON

mk() { # mk <file> <median> <mad> <correct> <validate>
  cat >"$tmp/$1" <<JSON
{"corpus":"c","config":{"validate":"$5","witness":"serial","mempool":"off"},
 "summary":{"medianBlocksPerSec":$2,"madBlocksPerSec":$3,"correct":$4}}
JSON
}

fail=0
expect() { # expect <label> <expected-exit> <candidate-file>
  local label="$1" want="$2" cand="$3" got=0
  "$compare" "$tmp/base.json" "$tmp/$cand" >/dev/null 2>&1 || got=$?
  if [ "$got" -eq "$want" ]; then
    echo "  ✓ $label (exit $got)"
  else
    echo "  ✗ $label: expected exit $want, got $got" >&2
    fail=1
  fi
}

mk regression.json   80.0  1.0 true  none   # -20% ≫ 5% gate
mk noise.json        101.0 1.0 true  none   # +1% < gate
mk improvement.json  130.0 1.0 true  none   # +30% ≫ gate
mk incorrect.json    130.0 1.0 false none   # faster but void
mk mismatch.json     100.0 1.0 true  enforce # different config

echo "bench-compare gate:"
expect "regression flagged"            1 regression.json
expect "noise ignored"                 0 noise.json
expect "improvement accepted"          0 improvement.json
expect "void run refused"              2 incorrect.json
expect "config mismatch refused"       2 mismatch.json
expect "missing candidate refused"     2 does-not-exist.json

if [ "$fail" -ne 0 ]; then
  echo "bench-compare-test: FAILED" >&2
  exit 1
fi
echo "bench-compare-test: PASSED"
