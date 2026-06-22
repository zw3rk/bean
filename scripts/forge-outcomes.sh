#!/usr/bin/env bash
# forge-outcomes.sh — annotate each forged block in a forge-metrics.csv with its on-chain fate.
#
# For every forge (hash = last CSV column) it asks Koios block_info whether that hash is on the
# canonical Preview chain (landed) or not (orphaned), and writes a forge-outcomes.csv the
# forge-metrics.R figure reads (the on-chain outcome strip + landing rate).
#
# Usage:  scripts/forge-outcomes.sh [forge-metrics.csv] [forge-outcomes.csv] [koios-base-url]
#         (defaults: forge-metrics.csv, forge-outcomes.csv next to it, Preview Koios)
set -euo pipefail

in="${1:-forge-metrics.csv}"
out="${2:-${in/forge-metrics/forge-outcomes}}"
koios="${3:-https://preview.koios.rest/api/v1}"

[ -f "$in" ] || { echo "forge-outcomes: no such file: $in" >&2; exit 2; }

echo "block,hash,outcome" > "$out"
n=0
land=0
while IFS=, read -r _iso _slot blk rest; do
  [ "$blk" = "block_no" ] && continue
  [ -z "${rest:-}" ] && continue
  hash=$(printf '%s' "$rest" | awk -F, '{print $NF}')
  [ -z "$hash" ] && continue
  v=$(curl -s --max-time 15 -X POST "$koios/block_info" \
        -H 'content-type: application/json' \
        -d "{\"_block_hashes\":[\"$hash\"]}" \
        | jq -r 'if length>0 then "landed" else "orphaned" end' 2>/dev/null || echo unknown)
  echo "$blk,$hash,$v" >> "$out"
  n=$((n + 1))
  [ "$v" = landed ] && land=$((land + 1))
done < "$in"

echo "forge-outcomes: $land/$n landed → $out" >&2
