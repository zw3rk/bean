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
# Turn cardano-bean's `📊 mem:` self-report lines (FullNodeMain / ProcessMemory, logged every 30s)
# into a CSV for the off-heap-UTxO footprint soak (ADR-0022). The node reads its OWN memory, so
# this works on hardened macOS where `ps -o rss`/`jcmd` are blocked. heap_used is the figure the
# off-heap design keeps flat while the mmap'd UTxO (counted in rss) grows.
#
# Usage:
#   tail -F node.log | scripts/mem-csv.sh > mem.csv      # live (wall-clock timestamps per sample)
#   scripts/mem-csv.sh < node.log > mem.csv              # post-hoc (idx orders the rows)
#
# CSV columns: iso_ts,idx,rss_mib,footprint_mib,heap_used_mib,heap_committed_mib  (n/a where absent)
set -uo pipefail

echo "iso_ts,idx,rss_mib,footprint_mib,heap_used_mib,heap_committed_mib"
idx=0
while IFS= read -r line; do
  case "$line" in
    *"mem:"*) ;;
    *) continue ;;
  esac
  rss=$(sed -n 's/.*rss=\([0-9]*\)MiB.*/\1/p' <<<"$line")
  fp=$(sed -n 's/.*footprint=\([0-9]*\)MiB.*/\1/p' <<<"$line")
  hu=$(sed -n 's/.*heap_used=\([0-9]*\)MiB.*/\1/p' <<<"$line")
  hc=$(sed -n 's/.*heap_committed=\([0-9]*\)MiB.*/\1/p' <<<"$line")
  printf '%s,%d,%s,%s,%s,%s\n' \
    "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$idx" "${rss:-n/a}" "${fp:-n/a}" "${hu:-n/a}" "${hc:-n/a}"
  idx=$((idx + 1))
done
