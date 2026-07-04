#!/usr/bin/env bash
# forge-adoption-ops-gate.sh — read-only gates for FAD-10/FAD-14/FAD-15.
#
# Inputs are the CSVs produced by:
#   scripts/relay-reach-sample.sh       -> reports/relay-reach-trend.csv
#   scripts/darwin2-resource-sample.sh  -> reports/darwin2-resources.csv
#   forge-metrics-<net>.csv             -> wake_ms
#   forge-loop-health-<net>.csv         -> slot leaps, present only when a leap was observed
#
# The script does not sample production itself. It only evaluates the latest collected evidence so a
# release/deploy cannot silently proceed on assumptions.
set -euo pipefail

REPO="${REPO:-$(cd "$(dirname "$0")/.." && pwd -P)}"
REACH_CSV="${RELAY_REACH_CSV:-$REPO/reports/relay-reach-trend.csv}"
DARWIN_CSV="${DARWIN_RESOURCE_CSV:-$REPO/reports/darwin2-resources.csv}"
FORGE_CSV_DIR="${FORGE_CSV_DIR:-$REPO/reports}"
NETS="${FORGE_GATE_NETS:-preview preprod}"

MAX_EVIDENCE_AGE_SECONDS="${MAX_EVIDENCE_AGE_SECONDS:-3600}"
MIN_REACH_WINDOW_BLOCKS="${MIN_REACH_WINDOW_BLOCKS:-3}"
MIN_EXT_PULL_RATIO="${MIN_EXT_PULL_RATIO:-0.90}"
MIN_EXT_PARKED_PEAK="${MIN_EXT_PARKED_PEAK:-1}"

MAX_DARWIN_CPU_PCT="${MAX_DARWIN_CPU_PCT:-90}"
MAX_DARWIN_LOAD1="${MAX_DARWIN_LOAD1:-8}"
MIN_DARWIN_UNUSED_MB="${MIN_DARWIN_UNUSED_MB:-512}"
MAX_DARWIN_SWAP_MB="${MAX_DARWIN_SWAP_MB:-512}"
MAX_JVM_RSS_MB="${MAX_JVM_RSS_MB:-3300}"
MAX_JVM_CPU_PCT="${MAX_JVM_CPU_PCT:-250}"
MAX_JVM_GC_DELTA_MS="${MAX_JVM_GC_DELTA_MS:-1000}"
MAX_JVM_GC_DELTA_COUNT="${MAX_JVM_GC_DELTA_COUNT:-50}"
FORGE_WAKE_WINDOW_ROWS="${FORGE_WAKE_WINDOW_ROWS:-20}"
MAX_FORGE_WAKE_MS="${MAX_FORGE_WAKE_MS:-50}"

fail=0

die_gate() {
  printf 'FAIL %s\n' "$*" >&2
  fail=1
}

ok_gate() {
  printf 'OK   %s\n' "$*"
}

is_num() { [[ "$1" =~ ^-?[0-9]+([.][0-9]+)?$ ]]; }

require_num() {
  local label="$1" value="$2"
  if ! is_num "$value"; then
    die_gate "$label missing/non-numeric: '${value:-<blank>}'"
    return 1
  fi
  return 0
}

num_ge() { awk -v a="$1" -v b="$2" 'BEGIN{ exit !(a+0 >= b+0) }'; }
num_le() { awk -v a="$1" -v b="$2" 'BEGIN{ exit !(a+0 <= b+0) }'; }

epoch_utc() {
  local ts="$1"
  date -u -d "$ts" +%s 2>/dev/null && return 0
  date -u -j -f "%Y-%m-%dT%H:%M:%SZ" "$ts" +%s 2>/dev/null && return 0
  return 1
}

require_fresh_ts() {
  local label="$1" ts="$2" now age then_epoch
  now="${NOW_EPOCH:-$(date -u +%s)}"
  if ! then_epoch="$(epoch_utc "$ts")"; then
    die_gate "$label timestamp is not parseable UTC: ${ts:-<blank>}"
    return 1
  fi
  age=$(( now - then_epoch ))
  if [ "$age" -lt 0 ]; then
    die_gate "$label timestamp is in the future: ts=$ts now_epoch=$now"
    return 1
  fi
  if [ "$age" -gt "$MAX_EVIDENCE_AGE_SECONDS" ]; then
    die_gate "$label evidence stale: age=${age}s max=${MAX_EVIDENCE_AGE_SECONDS}s ts=$ts"
    return 1
  fi
  return 0
}

check_value_le() {
  local label="$1" value="$2" limit="$3" unit="${4:-}"
  if require_num "$label" "$value"; then
    if num_le "$value" "$limit"; then
      ok_gate "$label ${value}${unit} <= ${limit}${unit}"
    else
      die_gate "$label ${value}${unit} above ${limit}${unit}"
    fi
  fi
}

check_value_ge() {
  local label="$1" value="$2" limit="$3" unit="${4:-}"
  if require_num "$label" "$value"; then
    if num_ge "$value" "$limit"; then
      ok_gate "$label ${value}${unit} >= ${limit}${unit}"
    else
      die_gate "$label ${value}${unit} below ${limit}${unit}"
    fi
  fi
}

if [ ! -s "$REACH_CSV" ]; then
  die_gate "missing relay reach evidence: $REACH_CSV"
else
  for net in $NETS; do
    row="$(awk -F, -v n="$net" 'NR > 1 && $2 == n { last=$0 } END { print last }' "$REACH_CSV")"
    if [ -z "$row" ]; then
      die_gate "no relay reach row for net=$net in $REACH_CSV"
      continue
    fi
    IFS=, read -r ts _net window_blocks blocks_ext_pulled ext_pulls _ext_announces _int_pulls ext_parked_peak _ext_peak <<EOF
$row
EOF
    require_fresh_ts "net=$net relay reach" "$ts" || continue
    require_num "net=$net window_blocks" "$window_blocks" || continue
    require_num "net=$net blocks_ext_pulled" "$blocks_ext_pulled" || continue
    require_num "net=$net ext_parked_peak" "$ext_parked_peak" || continue
    ratio="$(awk -v a="$blocks_ext_pulled" -v b="$window_blocks" 'BEGIN{ if (b+0 <= 0) print 0; else printf "%.4f", (a+0)/(b+0) }')"
    zero_blocks="$(( window_blocks - blocks_ext_pulled ))"
    if ! num_ge "$window_blocks" "$MIN_REACH_WINDOW_BLOCKS"; then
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
  prev_row="$(tail -n 2 "$DARWIN_CSV" | head -n 1)"
  IFS=, read -r ts _phys_used phys_unused _compressed swap_mb load1 cpu_pct preview_cpu preview_rss preprod_cpu preprod_rss leios_cpu leios_rss preview_gc_count preview_gc_ms preprod_gc_count preprod_gc_ms leios_gc_count leios_gc_ms <<EOF
$row
EOF
  IFS=, read -r _prev_ts _prev_phys_used _prev_phys_unused _prev_compressed _prev_swap _prev_load _prev_cpu _prev_preview_cpu _prev_preview_rss _prev_preprod_cpu _prev_preprod_rss _prev_leios_cpu _prev_leios_rss prev_preview_gc_count prev_preview_gc_ms prev_preprod_gc_count prev_preprod_gc_ms prev_leios_gc_count prev_leios_gc_ms <<EOF
$prev_row
EOF
  require_fresh_ts "darwin resource" "$ts" || true
  check_value_ge "darwin unused memory" "$phys_unused" "$MIN_DARWIN_UNUSED_MB" "MB"
  check_value_le "darwin swap" "$swap_mb" "$MAX_DARWIN_SWAP_MB" "MB"
  check_value_le "darwin cpu" "$cpu_pct" "$MAX_DARWIN_CPU_PCT" "%"
  check_value_le "darwin load1" "$load1" "$MAX_DARWIN_LOAD1"
  for pair in "preview:$preview_cpu:$preview_rss:$preview_gc_count:$preview_gc_ms:$prev_preview_gc_count:$prev_preview_gc_ms" "preprod:$preprod_cpu:$preprod_rss:$preprod_gc_count:$preprod_gc_ms:$prev_preprod_gc_count:$prev_preprod_gc_ms" "leios:$leios_cpu:$leios_rss:$leios_gc_count:$leios_gc_ms:$prev_leios_gc_count:$prev_leios_gc_ms"; do
    IFS=: read -r net cpu rss gc_count gc_ms prev_gc_count prev_gc_ms <<<"$pair"
    check_value_le "$net CPU" "$cpu" "$MAX_JVM_CPU_PCT" "%"
    check_value_le "$net RSS" "$rss" "$MAX_JVM_RSS_MB" "MB"
    if require_num "$net gc_count" "$gc_count" && require_num "$net gc_ms" "$gc_ms" \
        && require_num "$net previous gc_count" "$prev_gc_count" && require_num "$net previous gc_ms" "$prev_gc_ms"; then
      gc_count_delta="$(awk -v now="$gc_count" -v prev="$prev_gc_count" 'BEGIN{ d=now-prev; if (d<0) d=now; printf "%.0f", d }')"
      gc_ms_delta="$(awk -v now="$gc_ms" -v prev="$prev_gc_ms" 'BEGIN{ d=now-prev; if (d<0) d=now; printf "%.0f", d }')"
      check_value_le "$net GC count delta" "$gc_count_delta" "$MAX_JVM_GC_DELTA_COUNT"
      check_value_le "$net GC ms delta" "$gc_ms_delta" "$MAX_JVM_GC_DELTA_MS" "ms"
    fi
  done
fi

for net in $NETS; do
  metrics_csv="${FORGE_METRICS_CSV:-$FORGE_CSV_DIR/forge-metrics-$net.csv}"
  loop_csv="${FORGE_LOOP_HEALTH_CSV:-$FORGE_CSV_DIR/forge-loop-health-$net.csv}"
  if [ ! -s "$metrics_csv" ]; then
    die_gate "missing forge metrics evidence for net=$net: $metrics_csv"
  else
    wake_result="$(
      awk -F, -v n="$FORGE_WAKE_WINDOW_ROWS" '
        NR > 1 { rows[++c] = $0 }
        END {
          start = c - n + 1
          if (start < 1) start = 1
          max = -1
          bad = ""
          count = 0
          max_ts = ""
          latest_ts = ""
          for (i = start; i <= c; i++) {
            split(rows[i], f, ",")
            v = f[6]
            if (v !~ /^-?[0-9]+([.][0-9]+)?$/) {
              bad = "bad wake_ms in row " i ": " v
              break
            }
            count++
            latest_ts = f[1]
            if (v + 0 > max) {
              max = v + 0
              max_ts = f[1]
            }
          }
          if (bad != "") print "BAD|" bad
          else if (count == 0) print "EMPTY|"
          else printf "OK|%d|%.3f|%s|%s\n", count, max, max_ts, latest_ts
        }' "$metrics_csv"
    )"
    IFS='|' read -r kind count max_wake max_wake_ts latest_ts <<<"$wake_result"
    case "$kind" in
      OK)
        if require_fresh_ts "net=$net forge metrics" "$latest_ts"; then
          if num_le "$max_wake" "$MAX_FORGE_WAKE_MS"; then
            ok_gate "net=$net forge wake max=${max_wake}ms rows=$count <= ${MAX_FORGE_WAKE_MS}ms"
          else
            die_gate "net=$net forge wake max=${max_wake}ms above ${MAX_FORGE_WAKE_MS}ms rows=$count ts=$max_wake_ts"
          fi
        fi
        ;;
      EMPTY) die_gate "net=$net forge metrics has no data rows: $metrics_csv" ;;
      *) die_gate "net=$net forge metrics invalid: $count" ;;
    esac
  fi
  if [ -s "$loop_csv" ] && [ "$(awk 'END{print NR+0}' "$loop_csv")" -gt 1 ]; then
    row="$(tail -n 1 "$loop_csv")"
    IFS=, read -r ts _net from_slot to_slot leaped_slots <<EOF
$row
EOF
    die_gate "net=$net forge loop slot leaps observed: from=$from_slot to=$to_slot leaped=$leaped_slots ts=$ts"
  else
    ok_gate "net=$net forge loop health has no recorded slot leaps"
  fi
done

exit "$fail"
