#!/usr/bin/env bash
#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# RSS / JVM-heap sampler for the off-heap UTxO gates (ADR-0022 / lode/plan/utxo-lsm-engine.md).
# Records the bean node process's resident set size (whole-process RSS, which INCLUDES mmap'd UTxO
# runs and reclaimable page cache) and the JVM heap used/committed, into a CSV timeseries. The
# off-heap engine's gate is "RSS bounded by config, not by chain length" — this is the instrument
# that measures it during a long Preview/Preprod or from-genesis sync.
#
# RSS is the footprint claim's headline number; heap_used is what GC actually churns (the off-heap
# design's whole point is to keep heap_used flat while the UTxO grows). Plotting both over a multi-
# epoch sync is the acceptance evidence.
#
# Usage:
#   scripts/rss-sample.sh [OUT.csv]            # daemon: sample every INTERVAL s until killed
#   scripts/rss-sample.sh --once [OUT.csv]     # append a single sample line and exit
#
# Env:
#   BEAN_PID   the java PID to sample (default: autodetect the bean node-app process)
#   INTERVAL   seconds between samples in daemon mode (default 30)
#   OUT        output CSV path (default artifacts/mem-$(date).csv); positional arg overrides
#
# CSV columns: iso_ts,uptime_s,pid,rss_kb,heap_used_kb,heap_committed_kb
# heap_* are -1 when jcmd is unavailable or the JVM declines the request (still records RSS).
set -uo pipefail

ONCE=0
if [ "${1:-}" = "--once" ]; then ONCE=1; shift; fi
OUT="${1:-${OUT:-artifacts/mem-$(date -u +%Y%m%d-%H%M%S).csv}}"
INTERVAL="${INTERVAL:-30}"

# Locate the bean JVM. Prefer an explicit BEAN_PID; else the youngest java process whose command
# line names the node entrypoint (FullNodeMain / FromGenesisSyncMain / node-app / com.zw3rk.bean).
find_pid() {
  if [ -n "${BEAN_PID:-}" ]; then printf '%s' "$BEAN_PID"; return 0; fi
  pgrep -f 'FullNodeMain|FromGenesisSyncMain|node-app|com[.]zw3rk[.]bean' 2>/dev/null \
    | while read -r p; do
        # skip this script / pgrep itself and any non-java matches
        case "$(ps -o comm= -p "$p" 2>/dev/null)" in
          *java*) printf '%s\n' "$p" ;;
        esac
      done | tail -n1
}

# RSS in KiB for a pid (macOS + Linux: ps reports rss in KiB). Empty if the pid is gone.
rss_kb() { ps -o rss= -p "$1" 2>/dev/null | tr -d ' '; }

# JVM heap used/committed in KiB via `jcmd <pid> GC.heap_info`, parsed from the "used"/"committed"
# K/M/G figures on the first (whole-heap) line. -1/-1 when jcmd is missing or the request fails.
heap_kb() {
  local pid="$1" info
  command -v jcmd >/dev/null 2>&1 || { printf '%s\n' "-1 -1"; return; }
  info="$(jcmd "$pid" GC.heap_info 2>/dev/null)" || { printf '%s\n' "-1 -1"; return; }
  # Sum every "<n><K|M|G> used" / "committed" token → robust across collectors (G1/Parallel/Serial),
  # whose heap_info phrasing differs but always reports used/committed with a unit suffix.
  awk '
    function kb(tok,   n,u) { n=tok+0; u=substr(tok,length(tok)); if(u=="M")n*=1024; else if(u=="G")n*=1048576; return n }
    { for (i=1;i<=NF;i++) {
        if ($i=="used" && i>1 && $(i-1) ~ /[0-9]+[KMG]?$/) u+=kb($(i-1))
        if ($i=="committed" && i>1 && $(i-1) ~ /[0-9]+[KMG]?$/) c+=kb($(i-1))
      } }
    END { printf "%d %d\n", (u?u:-1), (c?c:-1) }' <<<"$info"
}

sample() {
  local pid ts rss heap used committed
  pid="$(find_pid)"
  [ -n "$pid" ] || { echo "rss-sample: no bean JVM found (set BEAN_PID)" >&2; return 1; }
  ts="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  rss="$(rss_kb "$pid")"
  [ -n "$rss" ] || { echo "rss-sample: pid $pid gone" >&2; return 1; }
  heap="$(heap_kb "$pid")"; used="${heap% *}"; committed="${heap#* }"
  printf '%s,%s,%s,%s,%s,%s\n' "$ts" "$SECONDS" "$pid" "$rss" "$used" "$committed" >>"$OUT"
}

mkdir -p "$(dirname "$OUT")"
[ -s "$OUT" ] || echo "iso_ts,uptime_s,pid,rss_kb,heap_used_kb,heap_committed_kb" >"$OUT"

if [ "$ONCE" -eq 1 ]; then
  sample
  exit $?
fi

echo "rss-sample: writing $OUT every ${INTERVAL}s (Ctrl-C to stop)" >&2
while true; do
  sample || true
  sleep "$INTERVAL"
done
