#!/usr/bin/env bash
# perf-diff-devnet — orchestrate the bean ↔ (cardano-node + locli) block-propagation PARITY gate
# (lode/plan/live-performance-framework.md §6 / D11; full procedure: lode/runbooks/perf-diff-parity.md).
#
# The comparison itself is scripts/perf-diff.sh; this wires the two inputs into one command:
#   • bean side  (AUTOMATED here): a bean .jfr recording → blockprop JSON (the perfAnalyse task).
#   • reference  (OWNER-GATED):     a stock cardano-node + locli over the SAME blocks → REF_JSON,
#       a tiny {"noticedToAdoptedMs":{"p99":<ms>}} transcribed from locli's propagation report.
#
# Capture the bean recording with `make node-record PROFILE=live OUT=run.jfr` (against the devnet or
# Preview), and produce REF_JSON per the runbook (locli is a Haskell build from cardano-node/bench/
# locli driven by the workbench log pipeline — hence owner-gated, like fork-choice-diff/soak).
#
#   BEAN_JFR=run.jfr REF_JSON=locli-ref.json [OUT=bean-blockprop.json] scripts/perf-diff-devnet.sh
#
# Exit: 0 = agree within tolerance · 1 = diverge · 2 = usage / missing input.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$here/.."

die() {
  echo "perf-diff-devnet: $*" >&2
  exit 2
}

BEAN_JFR="${BEAN_JFR:-}"
REF_JSON="${REF_JSON:-}"
OUT="${OUT:-bean-blockprop.json}"

[ -n "$BEAN_JFR" ] || die "set BEAN_JFR=<recording.jfr> (capture: make node-record PROFILE=live OUT=run.jfr)"
[ -f "$BEAN_JFR" ] || die "no such recording: $BEAN_JFR"
[ -n "$REF_JSON" ] || die "set REF_JSON=<locli-derived reference> — the owner-gated leg; see lode/runbooks/perf-diff-parity.md"
[ -f "$REF_JSON" ] || die "no such reference: $REF_JSON"
command -v gradle >/dev/null 2>&1 || die "gradle not found — run inside the nix dev shell (make perf-diff-devnet)"

# 1. bean side — reduce the recording to a blockprop JSON (same task `make perf-analyse` runs).
echo "▶ analysing bean recording $BEAN_JFR → $OUT (blockprop)" >&2
( cd "$root" \
    && gradle :node-ops-perf:perfAnalyse \
         -Dbean.perf.rec="$BEAN_JFR" -Dbean.perf.mode=blockprop -Dbean.perf.out="$OUT" \
         --console=plain -q )
[ -f "$root/$OUT" ] || [ -f "$OUT" ] || die "perfAnalyse produced no $OUT"
bean_json="$OUT"; [ -f "$bean_json" ] || bean_json="$root/$OUT"

# 2. gate bean's propagation tail against the locli reference (the comparison, already implemented).
echo "▶ gating bean blockprop vs the locli reference (perf-diff)" >&2
exec "$here/perf-diff.sh" "$bean_json" "$REF_JSON"
