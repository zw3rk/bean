#!/usr/bin/env bash
# Test the perf-diff propagation cross-check gate on synthetic blockprop JSON: it must agree when
# bean is within tolerance of the reference, diverge when outside, and refuse an invalid reference.
# Run by `make lint` (no JVM, no devnet needed).
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
diff_sh="$here/../perf-diff.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

mk() { # mk <file> <p99-ms>
  cat >"$tmp/$1" <<JSON
{"analysis":"blockprop","noticedToAdoptedMs":{"count":10,"p50":100.0,"p90":180.0,"p99":$2,"max":$2}}
JSON
}

mk ref.json 200.0
mk near.json 230.0 # +15% — within the default 25% tolerance
mk far.json 320.0  # +60% — diverges
echo '{"noticedToAdoptedMs":{"p99":0.0}}' >"$tmp/zero.json"

fail=0
expect() { # expect <label> <want-exit> <bean-file> <ref-file>
  local label="$1" want="$2" got=0
  "$diff_sh" "$tmp/$3" "$tmp/$4" >/dev/null 2>&1 || got=$?
  if [ "$got" -eq "$want" ]; then
    echo "  ✓ $label (exit $got)"
  else
    echo "  ✗ $label: expected exit $want, got $got"
    fail=1
  fi
}

echo "perf-diff gate:"
expect "agree within tolerance" 0 near.json ref.json
expect "diverge beyond tolerance" 1 far.json ref.json
expect "invalid reference refused" 2 near.json zero.json

# Usage error: a single argument must exit 2.
usage_got=0
"$diff_sh" "$tmp/near.json" >/dev/null 2>&1 || usage_got=$?
if [ "$usage_got" -eq 2 ]; then
  echo "  ✓ usage error (one arg) (exit 2)"
else
  echo "  ✗ usage error (one arg): expected exit 2, got $usage_got"
  fail=1
fi

if [ "$fail" -ne 0 ]; then
  echo "perf-diff-test: FAILED" >&2
  exit 1
fi
echo "perf-diff-test: PASSED"
