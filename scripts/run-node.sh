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

# CONS-2 enforce flip: BEAN_ENFORCE_VALIDATION=1 make node → reject blocks failing phase-1
# (only after a divergence-clean soak; default is monitor mode — logs divergences, never rejects).
ENFORCE=""
case "${BEAN_ENFORCE_VALIDATION:-}" in
  1 | true | TRUE | yes | YES) ENFORCE=" --enforce-validation" ;;
esac

echo "🫘 cardano-bean: starting full node on $NET ($SNAP)${ENFORCE:+ [ENFORCE]}" >&2
exec gradle :node-app:fullNode -PnodeArgs="--network $NET --snapshot $SNAP$ENFORCE"
