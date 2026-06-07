#!/usr/bin/env bash
# Run the private Conway devnet node as the "pool1" block producer (Praos VRF).
# Wipes the volatile chain DB first so each run starts from genesis.
#
#   nix develop -c scripts/devnet/run.sh            # foreground, Ctrl-C to stop
#   PORT=3001 scripts/devnet/run.sh                 # override the N2N port
#
# Prereq: scripts/devnet/setup.sh (binaries + genesis + config under devnet/).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
DEV="$ROOT/devnet"; DATA="$DEV/data"; POOL="$DATA/pools-keys/pool1"
PORT="${PORT:-3001}"

[ -f "$DATA/config.json" ] || { echo "no devnet config — run scripts/devnet/setup.sh first" >&2; exit 1; }

rm -rf "$DEV/db" "$DEV/node.sock"
exec "$DEV/bin/cardano-node" run \
  --config "$DATA/config.json" \
  --topology "$DATA/topology.json" \
  --database-path "$DEV/db" \
  --socket-path "$DEV/node.sock" \
  --port "$PORT" \
  --shelley-kes-key "$POOL/kes.skey" \
  --shelley-vrf-key "$POOL/vrf.skey" \
  --shelley-operational-certificate "$POOL/opcert.cert"
