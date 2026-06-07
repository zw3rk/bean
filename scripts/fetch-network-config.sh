#!/usr/bin/env bash
# Fetch the canonical genesis + topology + node config for a Cardano network
# into config/<network>/ (gitignored). Source: the IOG environments mirror.
set -euo pipefail

net="${1:-preview}"
case "$net" in preview|preprod|mainnet) ;; *) echo "unknown network: $net" >&2; exit 1 ;; esac

base="https://book.world.dev.cardano.org/environments/${net}"
dest="config/${net}"
mkdir -p "$dest"

files=(
  config.json topology.json
  byron-genesis.json shelley-genesis.json alonzo-genesis.json conway-genesis.json
)
for f in "${files[@]}"; do
  if [ ! -f "$dest/$f" ]; then
    echo "↓ ${net}/${f}"
    curl -fsSL "${base}/${f}" -o "$dest/$f"
  fi
done

echo "✓ ${net} network config in ${dest}/ (magic in shelley-genesis.json)"
