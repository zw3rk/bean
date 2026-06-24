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
# Praos RestrictedVRFTiebreaker window (slots): a height battle whose slot gap is within Δ is still
# VRF-decided (a fair "luck" loss); beyond Δ the VRF tiebreak is disabled and the first-seen/
# extended fork wins — a propagation race, i.e. we forged on a stale tip (forge-on-fork, fixable).
# Δ=5 is the Shelley config value (RestrictedVRFTiebreaker 5). See
# lode/research/consensus/chain-order-tiebreak.md.
DELTA="${DELTA:-5}"
# Throttle: pause this long after each row that actually hits Koios, so a from-scratch run over a
# long forge history doesn't burst the free-tier endpoint (the cache below means a steady-state run
# only queries the 1–2 new/unsettled forges, which never trips a limit). Cached rows never sleep.
THROTTLE="${KOIOS_SLEEP:-0.25}"

[ -f "$in" ] || { echo "forge-outcomes: no such file: $in" >&2; exit 2; }

# Incremental: landed / slot_battle / height_battle are terminal (a settled block's fate never
# changes), so reuse any prior classification — including its slot_gap + loss_kind — and only query
# Koios for new, still-"unknown", or old-format (no loss_kind) rows. Keeps a watch loop cheap.
declare -A prior prior_gap prior_kind
if [ -f "$out" ]; then
  while IFS=, read -r b _h o g k; do
    [ "$b" != "block" ] && [ -n "$b" ] && {
      prior[$b]="$o"
      prior_gap[$b]="$g"
      prior_kind[$b]="$k"
    }
  done < "$out"
fi

echo "block,hash,outcome,slot_gap,loss_kind" > "$out"
declare -A tally lossTally
n=0
# Skip the header; read slot/block/hash positionally (hash is the last field).
while IFS=, read -r _iso slot blk _rest; do
  [ "$slot" = "slot" ] && continue
  [ -z "${blk:-}" ] && continue
  hash=$(printf '%s,%s' "$blk" "$_rest" | awk -F, '{print $NF}')
  [ -z "$hash" ] && continue

  outcome="${prior[$blk]:-}"
  slot_gap="${prior_gap[$blk]:-}"
  loss_kind="${prior_kind[$blk]:-}"
  if [[ "$outcome" =~ ^(landed|slot_battle|height_battle)$ && -n "$loss_kind" ]]; then
    queried=0 # already settled with the new fields — reuse cache, no Koios call
  else
    queried=1
    slot_gap=""
    loss_kind=""
    landed=$(curl -s --max-time 15 -X POST "$koios/block_info" \
               -H 'content-type: application/json' \
               -d "{\"_block_hashes\":[\"$hash\"]}" \
               | jq -r 'length' 2>/dev/null || echo 0)
    if [ "${landed:-0}" -gt 0 ] 2>/dev/null; then
      outcome=landed
      loss_kind=landed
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
          loss_kind=landed
        elif [ "$cslot" = "$slot" ]; then
          outcome=slot_battle # same slot ⇒ VRF-decided (smaller VRF won)
          slot_gap=0
          loss_kind=vrf
        else
          outcome=height_battle
          # |winner_slot − our_slot|: within Δ ⇒ still VRF-decided (fair); beyond Δ ⇒ we lost the
          # propagation race having forged on a stale tip (the fixable forge-on-fork loss).
          slot_gap=$(( cslot > slot ? cslot - slot : slot - cslot ))
          if [ "$slot_gap" -le "$DELTA" ]; then loss_kind=vrf; else loss_kind=propagation; fi
        fi
      fi
    fi
  fi

  echo "$blk,$hash,$outcome,$slot_gap,$loss_kind" >> "$out"
  tally[$outcome]=$(( ${tally[$outcome]:-0} + 1 ))
  [ -n "$loss_kind" ] && lossTally[$loss_kind]=$(( ${lossTally[$loss_kind]:-0} + 1 ))
  n=$((n + 1))
  [ "${queried:-0}" = 1 ] && sleep "$THROTTLE" # only the rows that hit Koios pace themselves
done < "$in"

printf 'forge-outcomes: %d forge(s) →' "$n" >&2
for k in landed slot_battle height_battle orphaned unknown; do
  [ -n "${tally[$k]:-}" ] && printf ' %s=%d' "$k" "${tally[$k]}" >&2
done
# loss_kind split: vrf = irreducible luck (slot/close-height battle); propagation = fixable
# forge-on-fork (lost the diffusion race beyond Δ=%s slots).
printf '  | losses:' >&2
for k in vrf propagation; do
  [ -n "${lossTally[$k]:-}" ] && printf ' %s=%d' "$k" "${lossTally[$k]}" >&2
done
printf '  → %s\n' "$out" >&2
