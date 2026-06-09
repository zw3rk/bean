#!/usr/bin/env bash
# Run the cardano-bean full node with auto-snapshot discovery.
# Usage: run-node.sh <network> [snapshot-dir]
set -euo pipefail

NET="${1:?usage: run-node.sh <network> [snapshot-dir]}"
SNAP="${2:-}"

# Auto-discover latest snapshot if none provided
if [ -z "$SNAP" ]; then
  SNAP=$(find "$PWD/db/$NET/db/ledger" -maxdepth 1 -mindepth 1 -type d 2>/dev/null \
    | sort -t/ -k5 -n | tail -1)
  if [ -z "$SNAP" ]; then
    echo "No snapshot found under db/$NET/db/ledger/ — run: make snapshot NETWORK=$NET" >&2
    exit 1
  fi
fi

echo "🫘 cardano-bean: starting full node on $NET ($SNAP)" >&2
exec gradle :node-app:fullNode -PnodeArgs="--network $NET --snapshot $SNAP"
