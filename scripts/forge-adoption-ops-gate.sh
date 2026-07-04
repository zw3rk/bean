#!/usr/bin/env bash
# forge-adoption-ops-gate.sh — read-only gates for FAD-10/FAD-14/FAD-15.
#
# Inputs are the CSVs produced by:
#   scripts/relay-reach-sample.sh       -> reports/relay-reach-trend.csv
#   scripts/darwin2-resource-sample.sh  -> reports/darwin2-resources.csv
#
# The script does not sample production itself. It only evaluates the latest collected evidence so a
# release/deploy cannot silently proceed on assumptions.
set -euo pipefail

REPO="${REPO:-$(cd "$(dirname "$0")/.." && pwd -P)}"
REACH_CSV="${RELAY_REACH_CSV:-$REPO/reports/relay-reach-trend.csv}"
DARWIN_CSV="${DARWIN_RESOURCE_CSV:-$REPO/reports/darwin2-resources.csv}"
NETS="${FORGE_GATE_NETS:-preview preprod}"

MIN_REACH_WINDOW_BLOCKS="${MIN_REACH_WINDOW_BLOCKS:-3}"
MIN_EXT_PULL_RATIO="${MIN_EXT_PULL_RATIO:-0.90}"
MIN_EXT_PARKED_PEAK="${MIN_EXT_PARKED_PEAK:-1}"

MAX_DARWIN_CPU_PCT="${MAX_DARWIN_CPU_PCT:-90}"
MAX_DARWIN_LOAD1="${MAX_DARWIN_LOAD1:-8}"
MIN_DARWIN_UNUSED_MB="${MIN_DARWIN_UNUSED_MB:-512}"
MAX_DARWIN_SWAP_MB="${MAX_DARWIN_SWAP_MB:-512}"
MAX_JVM_RSS_MB="${MAX_JVM_RSS_MB:-3300}"

fail=0

die_gate() {
  printf 'FAIL %s\n' "$*" >&2
  fail=1
}

ok_gate() {
  printf 'OK   %s\n' "$*"
}

num_ge() { awk -v a="$1" -v b="$2" 'BEGIN{ exit !(a+0 >= b+0) }'; }
num_le() { awk -v a="$1" -v b="$2" 'BEGIN{ exit !(a+0 <= b+0) }'; }

if [ ! -s "$REACH_CSV" ]; then
  die_gate "missing relay reach evidence: $REACH_CSV"
else
  for net in $NETS; do
    row="$(awk -F, -v n="$net" 'NR > 1 && $2 == n { last=$0 } END { print last }' "$REACH_CSV")"
    if [ -z "$row" ]; then
      die_gate "no relay reach row for net=$net in $REACH_CSV"
      continue
    fi
    IFS=, read -r ts _net window_blocks blocks_ext_pulled ext_pulls ext_announces int_pulls ext_parked_peak ext_peak <<EOF
$row
EOF
    ratio="$(awk -v a="${blocks_ext_pulled:-0}" -v b="${window_blocks:-0}" 'BEGIN{ if (b+0 <= 0) print 0; else printf "%.4f", (a+0)/(b+0) }')"
    zero_blocks="$(( ${window_blocks:-0} - ${blocks_ext_pulled:-0} ))"
    if ! num_ge "${window_blocks:-0}" "$MIN_REACH_WINDOW_BLOCKS"; then
      die_gate "net=$net reach window too small: window_blocks=${window_blocks:-0} min=$MIN_REACH_WINDOW_BLOCKS"
    elif ! num_ge "$ratio" "$MIN_EXT_PULL_RATIO"; then
      die_gate "net=$net external-pull ratio $ratio below $MIN_EXT_PULL_RATIO (zero_ext_pull_blocks=$zero_blocks, ts=$ts)"
    elif ! num_ge "${ext_parked_peak:-0}" "$MIN_EXT_PARKED_PEAK"; then
      die_gate "net=$net ext_parked_peak=${ext_parked_peak:-0} below $MIN_EXT_PARKED_PEAK (ts=$ts)"
    else
      ok_gate "net=$net relay reach ratio=$ratio window_blocks=$window_blocks zero_ext_pull_blocks=$zero_blocks ext_pulls=$ext_pulls ext_parked_peak=$ext_parked_peak ts=$ts"
    fi
  done
fi

if [ ! -s "$DARWIN_CSV" ]; then
  die_gate "missing darwin resource evidence: $DARWIN_CSV"
else
  row="$(tail -n 1 "$DARWIN_CSV")"
  IFS=, read -r ts phys_used phys_unused compressed swap_mb load1 cpu_pct preview_cpu preview_rss preprod_cpu preprod_rss leios_cpu leios_rss <<EOF
$row
EOF
  if ! num_ge "${phys_unused:-0}" "$MIN_DARWIN_UNUSED_MB"; then
    die_gate "darwin unused memory ${phys_unused:-0}MB below ${MIN_DARWIN_UNUSED_MB}MB (ts=$ts)"
  else
    ok_gate "darwin unused memory ${phys_unused}MB >= ${MIN_DARWIN_UNUSED_MB}MB"
  fi
  if ! num_le "${swap_mb:-0}" "$MAX_DARWIN_SWAP_MB"; then
    die_gate "darwin swap ${swap_mb:-0}MB above ${MAX_DARWIN_SWAP_MB}MB (ts=$ts)"
  else
    ok_gate "darwin swap ${swap_mb}MB <= ${MAX_DARWIN_SWAP_MB}MB"
  fi
  if ! num_le "${cpu_pct:-0}" "$MAX_DARWIN_CPU_PCT"; then
    die_gate "darwin cpu ${cpu_pct:-0}% above ${MAX_DARWIN_CPU_PCT}% (ts=$ts)"
  else
    ok_gate "darwin cpu ${cpu_pct}% <= ${MAX_DARWIN_CPU_PCT}%"
  fi
  if ! num_le "${load1:-0}" "$MAX_DARWIN_LOAD1"; then
    die_gate "darwin load1 ${load1:-0} above ${MAX_DARWIN_LOAD1} (ts=$ts)"
  else
    ok_gate "darwin load1 ${load1} <= ${MAX_DARWIN_LOAD1}"
  fi
  for pair in "preview:$preview_rss" "preprod:$preprod_rss" "leios:$leios_rss"; do
    net="${pair%%:*}"
    rss="${pair##*:}"
    if [ -n "$rss" ] && ! num_le "$rss" "$MAX_JVM_RSS_MB"; then
      die_gate "$net RSS ${rss}MB above ${MAX_JVM_RSS_MB}MB (ts=$ts)"
    elif [ -n "$rss" ]; then
      ok_gate "$net RSS ${rss}MB <= ${MAX_JVM_RSS_MB}MB"
    else
      die_gate "$net JVM not observed in darwin resource sample (ts=$ts)"
    fi
  done
fi

exit "$fail"
