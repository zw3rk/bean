#!/usr/bin/env bash
# Fetch the canonical genesis + topology + node config for a Cardano network
# into config/<network>/ (gitignored). Source: the IOG environments mirror.
set -euo pipefail

net="${1:-preview}"
case "$net" in preview|preprod|mainnet) ;; *) echo "unknown network: $net" >&2; exit 1 ;; esac

base="https://book.world.dev.cardano.org/environments/${net}"
dest="config/${net}"
mkdir -p "$dest"

fetch() { # fetch $1 into $dest only if missing
  if [ ! -f "$dest/$1" ]; then
    echo "↓ ${net}/$1"
    curl -fsSL "${base}/$1" -o "$dest/$1"
  fi
}

# Always need the node config + topology. config.json then *names* every other
# file it depends on (the genesis files, and — added later — checkpoints.json),
# so derive that set from config.json rather than hard-coding it: any "*File"
# value that is a sibling .json. This stays correct as the set grows.
fetch config.json
fetch topology.json
for f in $(jq -r '
      to_entries[]
      | select(.key | endswith("File"))
      | .value
      | select(type == "string" and endswith(".json") and (contains("/") | not))
    ' "$dest/config.json"); do
  fetch "$f"
done

echo "✓ ${net} network config in ${dest}/ (magic in shelley-genesis.json)"
