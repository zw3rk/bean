#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Deterministic fleet spread: ensure ONE machine PER PROCESS GROUP per region.
#
# ⚠ The bean-relays app runs TWO process groups (see fly.toml [processes]):
#     • relays — the preview+preprod fan-out (:3001/:3002, RelayMain)
#     • leios  — the producer-dial-in Leios light relay (:3003 fan-out, :4003 upstream-listen)
#   A region needs BOTH to serve all three networks together, so this script spreads
#   EVERY group — never just one. (The old version blindly cloned the first machine
#   `.[0]`, which happened to be a `leios` one, so it spread leios into every region
#   and left preview/preprod stuck in the primary region. Don't reintroduce that.)
#
# ⚠ `fly deploy` (make relay-fly-deploy) only ever touches the primary_region — it does
#   NOT spread. Spreading is THIS script's job (make relay-fly-scale), and it MUST be
#   RE-RUN after any fleet rebuild / scale-down, or the fleet collapses to one region.
#
# For each group it clones that group's template into any region lacking one — unlike
# `fly scale count`, which targets a total and rebalances. Cloning preserves the
# machine's process group (a relays clone serves preview+preprod, a leios clone serves
# leios). Existing machines are left alone; duplicates are reported, never auto-destroyed.
# Run from cloud/relay-fly so fly resolves the app from fly.toml.
set -euo pipefail
REGIONS="${1:?usage: scale.sh <regions-csv>   e.g. scale.sh fra,iad,sjc,sin,nrt,gru}"

# fly's --json can be preceded by a devShell banner line; strip to the first JSON '['.
machines="$(fly machines list --json | sed -n '/^\[/,$p')"
[ "$(echo "$machines" | jq 'length')" -gt 0 ] 2>/dev/null || {
  echo "✗ no machines yet — run 'make relay-fly-deploy' first"
  exit 1
}

# EVERY process group present in the fleet — we spread each of them.
groups="$(echo "$machines" | jq -r '.[].config.metadata.fly_process_group' | sort -u)"

for g in $groups; do
  template="$(echo "$machines" | jq -r --arg g "$g" \
    '[.[] | select(.config.metadata.fly_process_group==$g) | .id][0] // empty')"
  present="$(echo "$machines" | jq -r --arg g "$g" \
    '.[] | select(.config.metadata.fly_process_group==$g) | .region' | sort -u)"
  echo "── group '$g' (template $template) ──"
  for r in $(echo "$REGIONS" | tr ',' ' '); do
    if printf '%s\n' "$present" | grep -qx "$r"; then
      echo "  ✓ $r already has a '$g' machine"
    else
      echo "  → cloning '$g' into $r …"
      # Non-fatal: fly deprecates regions, so a failed clone warns and we move on.
      if ! fly machine clone "$template" --region "$r"; then
        echo "    ✗ $r unavailable (deprecated?) — skipped. See 'fly platform regions'."
      fi
    fi
  done
done

echo
echo "Duplicates (a region with >1 of a group) — prune by hand with 'fly machine destroy <id> --force':"
echo "$machines" | jq -r '.[] | "\(.config.metadata.fly_process_group) \(.region)"' |
  sort | uniq -c | awk '$1 > 1 { print "  " $0 }'
echo
echo "Fleet:"
fly machines list
