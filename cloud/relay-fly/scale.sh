#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Deterministic fleet spread: ensure exactly ONE relay per region in the given list. Clones a template
# machine into any region that lacks one — unlike `fly scale count`, which targets a TOTAL count and
# balances it (duplicating some regions, skipping others). The anycast dedicated IP routes each
# downstream peer to its nearest relay. Run from cloud/relay-fly so fly resolves the app from fly.toml.
# Existing machines are left alone; duplicates/off-list are reported for manual pruning (never
# auto-destroyed).
set -euo pipefail
REGIONS="${1:?usage: scale.sh fra,ams,lhr,…}"

machines="$(fly machines list --json)"
template="$(echo "$machines" | jq -r '.[0].id // empty')"
[ -n "$template" ] || {
  echo "✗ no machines yet — run 'make relay-fly-deploy' first"
  exit 1
}

present="$(echo "$machines" | jq -r '.[].region' | sort -u)"
for r in $(echo "$REGIONS" | tr ',' ' '); do
  if printf '%s\n' "$present" | grep -qx "$r"; then
    echo "✓ $r already has a relay"
  else
    echo "→ cloning a relay into $r …"
    # Non-fatal: fly deprecates regions, so a failed clone warns and we move on (don't abort the run).
    if ! fly machine clone "$template" --region "$r"; then
      echo "  ✗ $r unavailable (deprecated?) — skipped. See 'fly platform regions' for valid codes."
    fi
  fi
done

echo
echo "Regions with >1 (or off-list) — prune by hand with 'fly machine destroy <id> --force':"
echo "$machines" | jq -r '.[].region' | sort | uniq -c | awk '$1 > 1 { print "  duplicate: " $0 }'
echo
echo "Fleet:"
fly machines list
