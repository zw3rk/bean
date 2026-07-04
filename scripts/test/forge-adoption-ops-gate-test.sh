#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

now_epoch=1783123800 # 2026-07-04T00:10:00Z

write_reach() {
  local dir="$1"
  cat >"$dir/reports/relay-reach-trend.csv" <<'CSV'
ts_utc,network,window_blocks,blocks_ext_pulled,ext_pulls,ext_announces,int_pulls,ext_parked_peak,ext_peak
2026-07-04T00:09:00Z,preview,4,4,8,8,2,2,3
2026-07-04T00:09:00Z,preprod,4,4,7,7,2,2,3
CSV
}

write_darwin() {
  local dir="$1"
  local latest_preview_gc_ms="${2-100}"
  local latest_cpu="${3-30.0}"
  cat >"$dir/reports/darwin2-resources.csv" <<CSV
ts_utc,phys_used_mb,phys_unused_mb,compressed_mb,swap_mb,load1,cpu_pct,preview_cpu,preview_rss_mb,preprod_cpu,preprod_rss_mb,leios_cpu,leios_rss_mb,preview_gc_count,preview_gc_ms,preprod_gc_count,preprod_gc_ms,leios_gc_count,leios_gc_ms
2026-07-04T00:08:00Z,9000,2500,100,0,2.0,25.0,20.0,1000,25.0,1100,30.0,1200,5,50,10,100,15,150
2026-07-04T00:09:00Z,9100,2400,100,0,2.5,$latest_cpu,25.0,1000,30.0,1100,35.0,1200,10,$latest_preview_gc_ms,20,200,30,300
CSV
}

write_relay_resources() {
  local dir="$1"
  local relays_hwm="${2-118}"
  local relays_rss="${3-112}"
  cat >"$dir/reports/relay-resources.csv" <<CSV
ts_utc,app,process_group,machine,region,vm_hwm_mb,vm_rss_mb
2026-07-04T00:09:00Z,bean-relays,relays,machine-relays,nrt,$relays_hwm,$relays_rss
2026-07-04T00:09:00Z,bean-relays,leios,machine-leios,nrt,96,90
CSV
}

write_forge_metrics() {
  local dir="$1"
  local net="$2"
  local wake="${3:-20}"
  cat >"$dir/reports/forge-metrics-$net.csv" <<CSV
ts_iso,slot,block_no,pool,total_ms,wake_ms,work_ms,sigma_ms,vrf_ms,kes_ms,enc_ms,append_ms,residual_ms,hash
2026-07-04T00:08:30Z,100,10,pool,30,10,20.000,1.000,1.000,15.000,1.000,1.000,1.000,aaaaaaaa
2026-07-04T00:09:30Z,101,11,pool,40,$wake,20.000,1.000,1.000,15.000,1.000,1.000,1.000,bbbbbbbb
CSV
}

write_inputs() {
  local dir="$1"
  local preview_wake="${2-20}"
  local preview_gc_ms="${3-100}"
  local host_cpu="${4-30.0}"
  mkdir -p "$dir/reports"
  write_reach "$dir"
  write_relay_resources "$dir"
  write_darwin "$dir" "$preview_gc_ms" "$host_cpu"
  write_forge_metrics "$dir" preview "$preview_wake"
  write_forge_metrics "$dir" preprod 25
}

run_gate() {
  local dir="$1"
  shift
  env \
    REPO="$dir" \
    FORGE_GATE_NETS="preview preprod" \
    NOW_EPOCH="$now_epoch" \
    MAX_EVIDENCE_AGE_SECONDS=600 \
    "$@" bash "$repo_root/scripts/forge-adoption-ops-gate.sh"
}

case_dir="$tmp/pass"
write_inputs "$case_dir"
run_gate "$case_dir" >"$case_dir.out" 2>&1
grep -q "OK   net=preview forge wake" "$case_dir.out"
grep -q "OK   process_group=relays relay resources" "$case_dir.out"

case_dir="$tmp/high-wake"
write_inputs "$case_dir" 75
if run_gate "$case_dir" >"$case_dir.out" 2>&1; then
  echo "expected high wake_ms gate failure" >&2
  exit 1
fi
grep -q "forge wake max=75.000ms above" "$case_dir.out"

case_dir="$tmp/weak-reach"
write_inputs "$case_dir"
awk 'BEGIN{FS=OFS=","} NR==3 {$4=2} {print}' \
  "$case_dir/reports/relay-reach-trend.csv" >"$case_dir/reports/relay-reach-trend.csv.tmp"
mv "$case_dir/reports/relay-reach-trend.csv.tmp" "$case_dir/reports/relay-reach-trend.csv"
if run_gate "$case_dir" >"$case_dir.out" 2>&1; then
  echo "expected weak relay reach gate failure" >&2
  exit 1
fi
grep -q "net=preprod external-pull ratio 0.5000 below" "$case_dir.out"

case_dir="$tmp/no-parked"
write_inputs "$case_dir"
awk 'BEGIN{FS=OFS=","} NR==2 {$8=0} {print}' \
  "$case_dir/reports/relay-reach-trend.csv" >"$case_dir/reports/relay-reach-trend.csv.tmp"
mv "$case_dir/reports/relay-reach-trend.csv.tmp" "$case_dir/reports/relay-reach-trend.csv"
if run_gate "$case_dir" >"$case_dir.out" 2>&1; then
  echo "expected no external parked peer gate failure" >&2
  exit 1
fi
grep -q "net=preview ext_parked_peak=0 below" "$case_dir.out"

case_dir="$tmp/stale-reach"
write_inputs "$case_dir"
awk 'BEGIN{FS=OFS=","} NR==2 {$1="2026-07-03T00:00:00Z"} {print}' \
  "$case_dir/reports/relay-reach-trend.csv" >"$case_dir/reports/relay-reach-trend.csv.tmp"
mv "$case_dir/reports/relay-reach-trend.csv.tmp" "$case_dir/reports/relay-reach-trend.csv"
if run_gate "$case_dir" >"$case_dir.out" 2>&1; then
  echo "expected stale relay reach gate failure" >&2
  exit 1
fi
grep -q "net=preview relay reach evidence stale" "$case_dir.out"

case_dir="$tmp/missing-reach"
write_inputs "$case_dir"
rm "$case_dir/reports/relay-reach-trend.csv"
if run_gate "$case_dir" >"$case_dir.out" 2>&1; then
  echo "expected missing relay reach evidence failure" >&2
  exit 1
fi
grep -q "missing relay reach evidence" "$case_dir.out"

case_dir="$tmp/missing-relay-resource"
write_inputs "$case_dir"
rm "$case_dir/reports/relay-resources.csv"
if run_gate "$case_dir" >"$case_dir.out" 2>&1; then
  echo "expected missing relay resource evidence failure" >&2
  exit 1
fi
grep -q "missing relay resource evidence" "$case_dir.out"

case_dir="$tmp/missing-relay-group"
write_inputs "$case_dir"
awk -F, '$3 != "leios"' "$case_dir/reports/relay-resources.csv" \
  >"$case_dir/reports/relay-resources.csv.tmp"
mv "$case_dir/reports/relay-resources.csv.tmp" "$case_dir/reports/relay-resources.csv"
if run_gate "$case_dir" >"$case_dir.out" 2>&1; then
  echo "expected missing leios relay resource row failure" >&2
  exit 1
fi
grep -q "no relay resource row for process_group=leios" "$case_dir.out"

case_dir="$tmp/high-relay-rss"
write_inputs "$case_dir"
write_relay_resources "$case_dir" 180 175
if run_gate "$case_dir" >"$case_dir.out" 2>&1; then
  echo "expected high relay RSS/HWM gate failure" >&2
  exit 1
fi
grep -Eq "relay Vm(HWM|RSS) 1[78][05]MB above" "$case_dir.out"

case_dir="$tmp/missing-net"
write_inputs "$case_dir"
awk -F, '$2 != "preprod"' "$case_dir/reports/relay-reach-trend.csv" \
  >"$case_dir/reports/relay-reach-trend.csv.tmp"
mv "$case_dir/reports/relay-reach-trend.csv.tmp" "$case_dir/reports/relay-reach-trend.csv"
if run_gate "$case_dir" >"$case_dir.out" 2>&1; then
  echo "expected missing per-net relay reach row failure" >&2
  exit 1
fi
grep -q "no relay reach row for net=preprod" "$case_dir.out"

case_dir="$tmp/small-window"
write_inputs "$case_dir"
awk 'BEGIN{FS=OFS=","} NR==2 {$3=2; $4=2} {print}' \
  "$case_dir/reports/relay-reach-trend.csv" >"$case_dir/reports/relay-reach-trend.csv.tmp"
mv "$case_dir/reports/relay-reach-trend.csv.tmp" "$case_dir/reports/relay-reach-trend.csv"
if run_gate "$case_dir" >"$case_dir.out" 2>&1; then
  echo "expected small relay reach window failure" >&2
  exit 1
fi
grep -q "net=preview reach window too small" "$case_dir.out"

case_dir="$tmp/slot-leap"
write_inputs "$case_dir"
cat >"$case_dir/reports/forge-loop-health-preview.csv" <<'CSV'
ts_iso,network,from_slot,to_slot,leaped_slots
2026-07-04T00:09:30Z,preview,100,105,4
CSV
if run_gate "$case_dir" >"$case_dir.out" 2>&1; then
  echo "expected slot-leap gate failure" >&2
  exit 1
fi
grep -q "forge loop slot leaps observed" "$case_dir.out"

case_dir="$tmp/high-gc"
write_inputs "$case_dir" 20 2000
if run_gate "$case_dir" >"$case_dir.out" 2>&1; then
  echo "expected high GC delta gate failure" >&2
  exit 1
fi
grep -q "preview GC ms delta 1950ms above" "$case_dir.out"

case_dir="$tmp/blank-resource"
write_inputs "$case_dir" 20 100 ""
if run_gate "$case_dir" >"$case_dir.out" 2>&1; then
  echo "expected blank resource field gate failure" >&2
  exit 1
fi
grep -q "darwin cpu missing/non-numeric" "$case_dir.out"

echo "forge-adoption-ops-gate-test: PASS"
