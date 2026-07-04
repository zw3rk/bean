#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# darwin2-resource-sample.sh — one READ-ONLY resource sample of the darwin-2
# block-producer box, appended to reports/darwin2-resources.csv. Meant to run
# periodically (launchd, every ~2 min) so we watch the CPU + memory trend over
# hours/days — the box is 16 GB and memory-tight, and we run three producer JVMs
# on it (preview :3001, preprod :3002, leios :3003).
#
# Same shape as relay-reach-sample.sh: this runs on the DEV BOX, `ssh`es to
# darwin-2 to sample read-only, and appends a local CSV under reports/. We sample
# FROM here because macOS LaunchAgents can't be loaded over SSH (no Aqua session
# — see ops/darwin-2/README.md), so the periodic driver (launchd) lives here.
#
# It NEVER kills/pkills/restarts anything. Per-JVM lookup is strictly
# port→pid (lsof -iTCP:LISTEN) — never a `pgrep -f <marker>` that could
# self-match or over-match a sibling JVM.
#
# Box metrics come from `top -l 2` (the SECOND sample, so CPU% is an instantaneous
# delta rather than the cumulative-since-boot first sample) + `sysctl vm.swapusage`.
# Per-JVM %CPU + RSS come from `ps -o %cpu=,rss=`.
#
# CSV row:
#   ts_utc,phys_used_mb,phys_unused_mb,compressed_mb,swap_mb,load1,cpu_pct,
#   preview_cpu,preview_rss_mb,preprod_cpu,preprod_rss_mb,leios_cpu,leios_rss_mb,
#   preview_gc_count,preview_gc_ms,preprod_gc_count,preprod_gc_ms,leios_gc_count,leios_gc_ms
# (a JVM that is down leaves its two cells empty.)
#
# Usage: scripts/darwin2-resource-sample.sh
# ─────────────────────────────────────────────────────────────────────────────
set -uo pipefail

REPO="${REPO:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)}"
OUT="$REPO/reports/darwin2-resources.csv"
HOST="${DARWIN2_HOST:-darwin-2}"

mkdir -p "$REPO/reports"
[ -f "$OUT" ] || echo "ts_utc,phys_used_mb,phys_unused_mb,compressed_mb,swap_mb,load1,cpu_pct,preview_cpu,preview_rss_mb,preprod_cpu,preprod_rss_mb,leios_cpu,leios_rss_mb,preview_gc_count,preview_gc_ms,preprod_gc_count,preprod_gc_ms,leios_gc_count,leios_gc_ms" >"$OUT"

TS=$(date -u +%Y-%m-%dT%H:%M:%SZ)

# One combined read-only capture over a single SSH round-trip, emitted as tagged
# lines we parse locally (both boxes are macOS, same tools). `net:port` mapping is
# preview 3001 / preprod 3002 / leios 3003. The remote loop expands on darwin-2,
# hence the single-quoted string (SC2016 is exactly the intent).
# shellcheck disable=SC2016
REMOTE_CMD='
  T=$(mktemp)
  top -l 2 -n 0 >"$T" 2>/dev/null
  echo "TOP_PHYSMEM:$(grep "^PhysMem:" "$T" | tail -1)"
  echo "TOP_LOAD:$(grep "^Load Avg:" "$T" | tail -1)"
  echo "TOP_CPU:$(grep "^CPU usage:" "$T" | tail -1)"
  rm -f "$T"
  echo "SWAP:$(sysctl -n vm.swapusage)"
  for np in preview:3001 preprod:3002 leios:3003; do
    net=${np%%:*}; port=${np##*:}
    pid=$(lsof -nP -iTCP:"$port" -sTCP:LISTEN -t 2>/dev/null | head -1)
    if [ -n "$pid" ]; then
      echo "JVM_$net:$(ps -o %cpu=,rss= -p "$pid" 2>/dev/null | tr -s " ")"
      if command -v jstat >/dev/null 2>&1; then
        gc=$(jstat -gcutil "$pid" 2>/dev/null | awk "NR==1 { for (i=1; i<=NF; i++) idx[\$i]=i; next } NR==2 { c=0; t=0; if (\"YGC\" in idx) c += \$(idx[\"YGC\"]); if (\"FGC\" in idx) c += \$(idx[\"FGC\"]); if (\"CGC\" in idx) c += \$(idx[\"CGC\"]); if (\"GCT\" in idx) t = \$(idx[\"GCT\"]); else { if (\"YGCT\" in idx) t += \$(idx[\"YGCT\"]); if (\"FGCT\" in idx) t += \$(idx[\"FGCT\"]); if (\"CGCT\" in idx) t += \$(idx[\"CGCT\"]); } printf \"%.0f %.0f\", c, t * 1000 }")
        echo "JVMGC_$net:$gc"
      else
        echo "JVMGC_$net:"
      fi
    else
      echo "JVM_$net:"
      echo "JVMGC_$net:"
    fi
  done
'

RAW=$(ssh -o ConnectTimeout=15 "$HOST" "$REMOTE_CMD" 2>/dev/null)
if [ -z "$RAW" ]; then
  echo "darwin2-resource-sample $TS: ERROR — no data from $HOST (ssh failed?)" >&2
  exit 1
fi

# Normalize a top/sysctl size token ("13G" / "2333M" / "42.81M" / "512K") to MB.
to_mb() {
  awk -v v="$1" 'BEGIN{
    if (v == "") { print ""; exit }
    u = substr(v, length(v), 1); n = substr(v, 1, length(v)-1) + 0
    if      (u == "G") printf "%.0f", n * 1024
    else if (u == "T") printf "%.0f", n * 1024 * 1024
    else if (u == "M") printf "%.0f", n
    else if (u == "K") printf "%.0f", n / 1024
    else               printf "%.0f", v + 0
  }'
}

# Pull one tagged line back out of the capture.
line_for() { printf '%s\n' "$RAW" | grep "^$1:" | head -1 | sed "s/^$1://"; }

PHYS=$(line_for TOP_PHYSMEM)
LOAD=$(line_for TOP_LOAD)
CPU=$(line_for TOP_CPU)
SWAP=$(line_for SWAP)

# PhysMem: "13G used (1059M wired, 112M compressor), 2333M unused."
PHYS_USED=$(to_mb "$(printf '%s' "$PHYS" | grep -oE '[0-9.]+[KMGT]? used' | awk '{print $1}')")
PHYS_UNUSED=$(to_mb "$(printf '%s' "$PHYS" | grep -oE '[0-9.]+[KMGT]? unused' | awk '{print $1}')")
COMPRESSED=$(to_mb "$(printf '%s' "$PHYS" | grep -oE '[0-9.]+[KMGT]? compressor' | awk '{print $1}')")

# swapusage: "total = 1024.00M  used = 42.81M  free = 981.19M  (encrypted)"
SWAP_USED=$(to_mb "$(printf '%s' "$SWAP" | grep -oE 'used = [0-9.]+[KMGT]?' | awk '{print $3}')")

# Load Avg: "1.77, 2.01, 2.53"  → 1-minute load.
LOAD1=$(printf '%s' "$LOAD" | grep -oE 'Load Avg: [0-9.]+' | awk '{print $3}')

# CPU usage: "... 95.15% idle" → overall busy % = 100 - idle.
IDLE=$(printf '%s' "$CPU" | grep -oE '[0-9.]+% idle' | awk '{print $1+0}')
CPU_PCT=$(awk -v i="${IDLE:-}" 'BEGIN{ if (i=="") { print "" } else { printf "%.1f", 100 - i } }')

# Per-JVM: "<cpu> <rss_kb>" (macOS ps RSS is in KB); empty ⇒ node down.
jvm_cpu() { printf '%s\n' "$RAW" | grep "^JVM_$1:" | head -1 | sed "s/^JVM_$1://" | awk '{print $1}'; }
jvm_rss_mb() {
  printf '%s\n' "$RAW" | grep "^JVM_$1:" | head -1 | sed "s/^JVM_$1://" |
    awk '{ if ($2 != "") printf "%.0f", $2/1024 }'
}
jvm_gc_count() { printf '%s\n' "$RAW" | grep "^JVMGC_$1:" | head -1 | sed "s/^JVMGC_$1://" | awk '{print $1}'; }
jvm_gc_ms() { printf '%s\n' "$RAW" | grep "^JVMGC_$1:" | head -1 | sed "s/^JVMGC_$1://" | awk '{print $2}'; }

PREVIEW_CPU=$(jvm_cpu preview);  PREVIEW_RSS=$(jvm_rss_mb preview)
PREPROD_CPU=$(jvm_cpu preprod);  PREPROD_RSS=$(jvm_rss_mb preprod)
LEIOS_CPU=$(jvm_cpu leios);      LEIOS_RSS=$(jvm_rss_mb leios)
PREVIEW_GC_COUNT=$(jvm_gc_count preview); PREVIEW_GC_MS=$(jvm_gc_ms preview)
PREPROD_GC_COUNT=$(jvm_gc_count preprod); PREPROD_GC_MS=$(jvm_gc_ms preprod)
LEIOS_GC_COUNT=$(jvm_gc_count leios);     LEIOS_GC_MS=$(jvm_gc_ms leios)

echo "$TS,$PHYS_USED,$PHYS_UNUSED,$COMPRESSED,$SWAP_USED,$LOAD1,$CPU_PCT,$PREVIEW_CPU,$PREVIEW_RSS,$PREPROD_CPU,$PREPROD_RSS,$LEIOS_CPU,$LEIOS_RSS,$PREVIEW_GC_COUNT,$PREVIEW_GC_MS,$PREPROD_GC_COUNT,$PREPROD_GC_MS,$LEIOS_GC_COUNT,$LEIOS_GC_MS" >>"$OUT"
echo "darwin2-resource-sample $TS: phys_used=${PHYS_USED}M unused=${PHYS_UNUSED}M compressed=${COMPRESSED}M swap=${SWAP_USED}M load1=${LOAD1} cpu=${CPU_PCT}% | preview=${PREVIEW_CPU}%/${PREVIEW_RSS}M gc=${PREVIEW_GC_COUNT}/${PREVIEW_GC_MS}ms preprod=${PREPROD_CPU}%/${PREPROD_RSS}M gc=${PREPROD_GC_COUNT}/${PREPROD_GC_MS}ms leios=${LEIOS_CPU}%/${LEIOS_RSS}M gc=${LEIOS_GC_COUNT}/${LEIOS_GC_MS}ms"
