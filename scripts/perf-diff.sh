#!/usr/bin/env bash
# perf-diff — cross-check bean's block-propagation CDF against a reference produced by a stock
# cardano-node + locli on the SAME devnet (lode/plan/live-performance-framework.md §6/§8 D11; the
# IOG-parity gate). Given bean's blockprop JSON and a reference JSON (both carrying the propagation
# tail at $PERF_DIFF_METRIC, in ms), it gates on a tolerance — diffusion measured by two independent
# implementations is expected to agree within a band, not bit-for-bit.
#
# The devnet leg is OWNER-GATED (needs a running devnet + cardano-node + locli). Procedure:
#   1. run a Conway devnet; record bean with `make node-record OUT=bean.jfr` while a stock
#      cardano-node follows the same blocks with its workbench tracer enabled.
#   2. bean side:   make perf-analyse REC=bean.jfr MODE=blockprop OUT=bean.json
#   3. reference:   reduce the node's logs with locli's block-propagation analysis and transcribe its
#      propagation p99 (ms) into  ref.json:  {"noticedToAdoptedMs":{"p99":<ms>}}
#   4. compare:     scripts/perf-diff.sh bean.json ref.json
#
# Exit: 0 = agree within tolerance · 1 = diverge · 2 = usage / missing field / invalid reference.
set -euo pipefail

TOL="${PERF_DIFF_TOL:-0.25}"                         # allowed |bean-ref|/ref (default 25%)
METRIC="${PERF_DIFF_METRIC:-.noticedToAdoptedMs.p99}" # the propagation tail to compare (ms)

die() {
  echo "perf-diff: $*" >&2
  exit 2
}

[ "$#" -eq 2 ] || die "usage: perf-diff.sh <bean-blockprop.json> <reference.json>"
command -v jq >/dev/null 2>&1 || die "jq not found (run inside the nix dev shell)"

field() { jq -er "$2" "$1" 2>/dev/null || die "missing field $2 in $1"; }

bean="$(field "$1" "$METRIC")"
ref="$(field "$2" "$METRIC")"

# LC_ALL=C so awk parses jq's dot-decimal numbers as floats regardless of the host LC_NUMERIC —
# under a comma locale, awk's strtod would otherwise truncate "230.7" at the dot, skewing the gate.
LC_ALL=C awk -v b="$bean" -v r="$ref" -v tol="$TOL" 'BEGIN {
  if (r + 0 <= 0) { print "perf-diff: reference value is zero/invalid" > "/dev/stderr"; exit 2 }
  d = (b - r) / r; ad = (d < 0 ? -d : d);
  printf "perf-diff: bean=%.3fms  ref=%.3fms  delta=%+.1f%%  (tolerance %.0f%%)\n", b, r, d * 100, tol * 100;
  if (ad <= tol) { print "  VERDICT: agree"; exit 0 }
  print "  VERDICT: DIVERGE"; exit 1
}'
