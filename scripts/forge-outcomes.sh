#!/usr/bin/env bash
# forge-outcomes.sh — classify each forged block's on-chain fate (landed / why-orphaned).
#
# For every forge in a forge-metrics.csv (slot=col2, block_no=col3, hash=last col) it asks Koios:
#   1. is our hash on the canonical Preview chain?  → landed
#   2. otherwise, which block won our height?  blocks?block_height=eq.<height> returns the canonical
#      winner; comparing its slot to ours tells us *why* we lost:
#        · winner's slot == ours        → slot_battle   (two blocks for the same slot; we lost the
#                                                         VRF/lower-cert tiebreak)
#        · winner's slot != ours        → height_battle (a competing fork won the height at a
#                                                         different slot — our chain was shorter)
#        · height not yet on chain       → unknown      (too recent to judge)
#
# Writes a forge-outcomes.csv (block,hash,outcome) the forge-metrics.R figure colours by.
#
# Usage:  scripts/forge-outcomes.sh [forge-metrics.csv] [forge-outcomes.csv] [koios-base-url]
set -euo pipefail

in="${1:-forge-metrics.csv}"
out="${2:-${in/forge-metrics/forge-outcomes}}"
koios="${3:-https://preview.koios.rest/api/v1}"

[ -f "$in" ] || { echo "forge-outcomes: no such file: $in" >&2; exit 2; }

# Incremental: landed / slot_battle / height_battle are terminal (a settled block's fate never
# changes), so reuse any prior classification and only query Koios for new or still-"unknown"
# forges. Lets a watch loop regenerate after every forge without re-hammering Koios.
declare -A prior
if [ -f "$out" ]; then
  while IFS=, read -r b _h o; do
    [ "$b" != "block" ] && [ -n "$b" ] && prior[$b]="$o"
  done < "$out"
fi

echo "block,hash,outcome" > "$out"
declare -A tally
n=0
# Skip the header; read slot/block/hash positionally (hash is the last field).
while IFS=, read -r _iso slot blk _rest; do
  [ "$slot" = "slot" ] && continue
  [ -z "${blk:-}" ] && continue
  hash=$(printf '%s,%s' "$blk" "$_rest" | awk -F, '{print $NF}')
  [ -z "$hash" ] && continue

  outcome="${prior[$blk]:-}"
  if [[ "$outcome" =~ ^(landed|slot_battle|height_battle)$ ]]; then
    : # already settled — reuse the prior classification, no Koios call
  else
    landed=$(curl -s --max-time 15 -X POST "$koios/block_info" \
               -H 'content-type: application/json' \
               -d "{\"_block_hashes\":[\"$hash\"]}" \
               | jq -r 'length' 2>/dev/null || echo 0)
    if [ "${landed:-0}" -gt 0 ] 2>/dev/null; then
      outcome=landed
    else
      # Who won our height?
      canon=$(curl -s --max-time 15 \
                "$koios/blocks?block_height=eq.$blk&select=hash,abs_slot" \
                -H 'accept: application/json' 2>/dev/null || echo '[]')
      clen=$(printf '%s' "$canon" | jq -r 'length' 2>/dev/null || echo 0)
      if [ "${clen:-0}" -eq 0 ] 2>/dev/null; then
        outcome=unknown # height not yet reached — too recent to judge
      else
        chash=$(printf '%s' "$canon" | jq -r '.[0].hash')
        cslot=$(printf '%s' "$canon" | jq -r '.[0].abs_slot')
        if [ "$chash" = "$hash" ]; then
          outcome=landed
        elif [ "$cslot" = "$slot" ]; then
          outcome=slot_battle
        else
          outcome=height_battle
        fi
      fi
    fi
  fi

  echo "$blk,$hash,$outcome" >> "$out"
  tally[$outcome]=$(( ${tally[$outcome]:-0} + 1 ))
  n=$((n + 1))
done < "$in"

printf 'forge-outcomes: %d forge(s) →' "$n" >&2
for k in landed slot_battle height_battle orphaned unknown; do
  [ -n "${tally[$k]:-}" ] && printf ' %s=%d' "$k" "${tally[$k]}" >&2
done
printf '  → %s\n' "$out" >&2
