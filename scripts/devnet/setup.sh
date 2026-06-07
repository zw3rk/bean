#!/usr/bin/env bash
# Stand up a private Conway devnet for the M3 cross-check: fetch a prebuilt
# (native aarch64-darwin) cardano-node + cardano-cli, generate Conway genesis +
# pool/delegate/utxo keys, and assemble the node config + topology.
#
# Everything lands under devnet/ (gitignored, regenerable). Run via the nix dev
# shell (GNU coreutils + jq + curl + unzip): nix develop -c scripts/devnet/setup.sh
#
# Then start the node with scripts/devnet/run.sh. The single block producer
# "pool1" forges Conway blocks via Praos; its keys (devnet/data/pools-keys/pool1)
# are what cardano-bean reuses to forge a block the stock node must accept.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
DEV="$ROOT/devnet"; BIN="$DEV/bin"; DATA="$DEV/data"
NODE="$BIN/cardano-node"; CLI="$BIN/cardano-cli"
TEMPLATES="$ROOT/scripts/devnet/templates"
MAGIC="${TESTNET_MAGIC:-42}"

# The zw3rk Hydra `cardano-tools` build product (eval 1611, build 1263628). The
# one zip bundles BOTH cardano-node 11.0.1 and cardano-cli 10.15.1.0, native
# aarch64-darwin. To bump: open https://ci.zw3rk.com/eval/1611?full=1 and read the
# build/<id> that precedes the aarch64-darwin-cardano-node-*.zip product.
NODE_ZIP_URL="${NODE_ZIP_URL:-https://ci.zw3rk.com/build/1263628/download/1/aarch64-darwin-cardano-node-11.0.1-97036a6.zip}"

echo "▶ binaries"
if [ ! -x "$NODE" ] || [ ! -x "$CLI" ]; then
  mkdir -p "$BIN"
  curl -fsSL -o "$DEV/cardano-tools.zip" "$NODE_ZIP_URL"
  unzip -oq "$DEV/cardano-tools.zip" -d "$BIN"
  chmod +x "$NODE" "$CLI"
  xattr -cr "$NODE" "$CLI" 2>/dev/null || true   # clear macOS quarantine, if any
  rm -f "$DEV/cardano-tools.zip"
fi
"$NODE" --version | head -1
"$CLI" --version | head -1

echo "▶ genesis + keys (1 pool, Conway from epoch 0)"
rm -rf "$DATA"
START="$(date -u -d '+30 seconds' +%Y-%m-%dT%H:%M:%SZ)"   # GNU date (nix shell)
"$CLI" conway genesis create-testnet-data \
  --testnet-magic "$MAGIC" --pools 1 --stake-delegators 2 --utxo-keys 2 \
  --total-supply 30000000000000000 --delegated-supply 20000000000000000 \
  --start-time "$START" --out-dir "$DATA" >/dev/null

# Praos, not federated: d=0 makes stake pools produce blocks via VRF (required
# for cardano-bean's forging); f=0.1 gives ~10s blocks at σ≈1.
jq '.protocolParams.decentralisationParam = 0 | .activeSlotsCoeff = 0.1' \
  "$DATA/shelley-genesis.json" > "$DATA/.sg" && mv "$DATA/.sg" "$DATA/shelley-genesis.json"

echo "▶ genesis hashes"
# Byron has its own hashing (the generic `hash genesis-file` is wrong for it).
BH="$("$CLI" byron genesis print-genesis-hash --genesis-json "$DATA/byron-genesis.json" | tr -d '[:space:]')"
SH="$("$CLI" hash genesis-file --genesis "$DATA/shelley-genesis.json")"
AH="$("$CLI" hash genesis-file --genesis "$DATA/alonzo-genesis.json")"
CH="$("$CLI" hash genesis-file --genesis "$DATA/conway-genesis.json")"
DH="$("$CLI" hash genesis-file --genesis "$DATA/dijkstra-genesis.json")"

echo "▶ node config + topology (pin Conway: forks Shelley→Conway at epoch 0, version 9)"
jq --arg bh "$BH" --arg sh "$SH" --arg ah "$AH" --arg ch "$CH" --arg dh "$DH" '
  . + {
    ByronGenesisHash:$bh, ShelleyGenesisHash:$sh, AlonzoGenesisHash:$ah,
    ConwayGenesisHash:$ch, DijkstraGenesisHash:$dh,
    "TestBabbageHardForkAtEpoch":0, "TestConwayHardForkAtEpoch":0,
    "LastKnownBlockVersion-Major":9
  }' "$TEMPLATES/config-template.json" > "$DATA/config.json"
cp "$TEMPLATES/topology.json" "$DATA/topology.json"

cat <<EOF

✓ devnet ready (magic $MAGIC, Conway from genesis, start $START)
  config:   $DATA/config.json
  pool1 BP: $DATA/pools-keys/pool1/{cold,kes,vrf}.* + opcert.cert
  next:     scripts/devnet/run.sh   (then cardano-bean syncs/forges against it)
EOF
