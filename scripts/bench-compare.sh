#!/usr/bin/env bash
# Compare two replay-benchmark metrics JSON files and gate on a significant regression
# (lode/plan/sync-measurement-harness.md §6). The gate is noise-aware: a slowdown counts as a
# regression only when it exceeds the larger of a fixed threshold (REG_THRESHOLD, default 5%) and
# 2x the baseline's median-absolute-deviation — so run-to-run jitter does not raise false alarms.
#
# Refuses to compare unlike runs (different corpus or validation config), and treats a run that did
# not reach the corpus tip (summary.correct == false) as void: a fast-but-wrong run is not a result.
#
# Exit: 0 = within noise or an improvement · 1 = regression · 2 = usage / incomparable / void.
set -euo pipefail

REG_THRESHOLD="${REG_THRESHOLD:-0.05}"

die() {
  echo "bench-compare: $*" >&2
  exit 2
}

if [ "$#" -ne 2 ]; then
  echo "usage: bench-compare.sh <baseline.json> <candidate.json>" >&2
  exit 2
fi

base="$1"
cand="$2"
[ -f "$base" ] || die "no such file: $base"
[ -f "$cand" ] || die "no such file: $cand"

field() { jq -er "$2" "$1" 2>/dev/null || die "missing field $2 in $1"; }

# Like-for-like only: the same corpus and the same validation configuration.
for key in '.corpus' '.config.validate' '.config.witness' '.config.mempool'; do
  b="$(field "$base" "$key")"
  c="$(field "$cand" "$key")"
  if [ "$b" != "$c" ]; then
    die "incomparable: $key differs (baseline=$b candidate=$c) — compare like-for-like runs"
  fi
done

# A void run is not a measurement.
for f in "$base" "$cand"; do
  ok="$(field "$f" '.summary.correct')"
  [ "$ok" = "true" ] || die "run $f did not reach the corpus tip (correct=false) — measurement void"
done

a="$(field "$base" '.summary.medianBlocksPerSec')"
b="$(field "$cand" '.summary.medianBlocksPerSec')"
mad="$(field "$base" '.summary.madBlocksPerSec')"

# Float math + the verdict gate in awk; awk's exit status is the script's.
awk -v a="$a" -v b="$b" -v mad="$mad" -v thr="$REG_THRESHOLD" '
BEGIN {
  if (a + 0 <= 0) { print "bench-compare: baseline median is zero/invalid" > "/dev/stderr"; exit 2 }
  delta = (b - a) / a
  noise = 2 * mad / a
  gate = (thr > noise) ? thr : noise
  printf "  baseline   %10.3f blocks/s\n", a
  printf "  candidate  %10.3f blocks/s\n", b
  printf "  delta      %+9.1f%%   (gate +/-%.1f%%, noise +/-%.1f%%)\n", delta*100, gate*100, noise*100
  if (delta < -gate)     { print "  VERDICT: REGRESSION"; exit 1 }
  else if (delta > gate) { print "  VERDICT: improvement"; exit 0 }
  else                   { print "  VERDICT: no significant change"; exit 0 }
}'
