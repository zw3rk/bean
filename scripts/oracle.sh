#!/usr/bin/env bash
#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# Run a stock cardano-node as an *oracle* to cross-check cardano-bean's N2C queries against. It runs
# on the SAME Mithril chain DB bean's snapshot came from, follows to the tip, and serves a socket;
# then `cardano-cli query tip|protocol-parameters|utxo` on the oracle vs bean must agree.
#
# IMPORTANT: this needs a COMPLETE ImmutableDB — `make snapshot` WITHOUT START= (the full ~14 GB).
# A partial download (START=<n>) is fine for bean (it follows from the network and ignores
# cardano-node's on-disk chunks) but the stock node aborts on `readPrimaryIndex` for a missing chunk.
#
# Env:
#   NET     preview                 the network (matches the snapshot)
#   DB      db/<NET>                 the Mithril download dir (must hold db/immutable + db/ledger)
#   SOCKET  /tmp/oracle.socket       the oracle's N2C socket
#   PORT    3003                     the oracle's N2N listen port
set -euo pipefail

NET="${NET:-preview}"
DB="${DB:-db/$NET}"
SOCKET="${SOCKET:-/tmp/oracle.socket}"
PORT="${PORT:-3003}"
CARDANO_TOOLS_REF="github:input-output-hk/haskell-nix-example/7a5a76bc28bfa43c402e82e0c18f6089a3f13324#cardano-tools"

say() { printf '\033[1m%s\033[0m\n' "$*"; }

[ -d "$DB/db/immutable" ] || {
  echo "no complete chain DB at $DB/db — run 'make snapshot' WITHOUT START= first (full ~14 GB)" >&2
  exit 2
}

say "① cardano-tools (stock cardano-node) for the oracle"
TOOLS=$(nix build "$CARDANO_TOOLS_REF" --no-link --print-out-paths)
ZIP=$(find "$TOOLS" -type f -name '*.zip' | head -1)
mkdir -p /tmp/cardano-tools
unzip -o -q "$ZIP" -d /tmp/cardano-tools
chmod +x /tmp/cardano-tools/cardano-node

# The fetched P2P topology references a peer-snapshot.json that fetch-network-config doesn't fetch;
# the node aborts without it. Run from a topology copy with that key removed (bootstrap peers suffice).
TOPO="$DB/oracle-topology.json"
jq 'del(.peerSnapshotFile)' "config/$NET/topology.json" >"$TOPO"

say "② run the oracle on the full $NET chain DB (socket $SOCKET, port $PORT)"
rm -f "$SOCKET"
exec /tmp/cardano-tools/cardano-node run \
  --config "config/$NET/config.json" \
  --topology "$TOPO" \
  --database-path "$DB/db" \
  --socket-path "$SOCKET" \
  --port "$PORT"
