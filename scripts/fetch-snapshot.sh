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
# Produce a bean-loadable Conway ledger snapshot for `make node --snapshot`. Mithril provides the
# certified *chain* DB (immutable blocks) to near-tip in minutes; cardano-node then replays it and
# writes the *ledger* snapshot (db/<net>/ledger/<slot>_<hash>) that cardano-bean's SnapshotLoader
# reads. This is OPERATIONAL — a multi-GB download + a replay — so it is a recipe you run, not part
# of the test suite. cardano-node here is the cardano-tools bundle (same one `verify-n2c-cli` pulls).
#
# Env (Preview defaults; override for preprod/mainnet — see https://mithril.network/doc):
#   NET                          preview
#   MITHRIL_AGGREGATOR_ENDPOINT  https://aggregator.pre-release-preview.api.mithril.network/aggregator
#   MITHRIL_GENESIS_VKEY         (the Preview genesis verification key, hex; from the Mithril docs)
#   DB                           db/<NET>
set -euo pipefail

NET="${NET:-preview}"
DB="${DB:-db/$NET}"
AGG="${MITHRIL_AGGREGATOR_ENDPOINT:-https://aggregator.pre-release-preview.api.mithril.network/aggregator}"
CARDANO_TOOLS_REF="github:input-output-hk/haskell-nix-example/7a5a76bc28bfa43c402e82e0c18f6089a3f13324#cardano-tools"
MITHRIL_REF="github:input-output-hk/mithril#mithril-client-cli"

say() { printf '\033[1m%s\033[0m\n' "$*"; }

say "① fetch the $NET network config"
nix develop --accept-flake-config -c ./scripts/fetch-network-config.sh "$NET"

say "② mithril-client: download the certified $NET chain DB into $DB (multi-GB)"
if [ -z "${MITHRIL_GENESIS_VKEY:-}" ]; then
  cat >&2 <<'EOF'
  Set MITHRIL_GENESIS_VKEY to the network's Mithril genesis verification key first
  (see https://mithril.network/doc/manual/getting-started/bootstrap-cardano-node).
  Then re-run. Skipping the Mithril step; you can instead let cardano-node sync from
  genesis (slow) in step ③.
EOF
else
  mkdir -p "$DB"
  AGGREGATOR_ENDPOINT="$AGG" GENESIS_VERIFICATION_KEY="$MITHRIL_GENESIS_VKEY" \
    nix run "$MITHRIL_REF" -- cardano-database download latest --download-dir "$DB"
fi

say "③ replay into a ledger snapshot — run cardano-node until it writes db .../ledger/<slot>_<hash>:"
cat <<EOF

  TOOLS=\$(nix build "$CARDANO_TOOLS_REF" --no-link --print-out-paths)
  unzip -o -q "\$TOOLS"/*.zip -d /tmp/cardano-tools && chmod +x /tmp/cardano-tools/cardano-node
  /tmp/cardano-tools/cardano-node run \\
    --config config/$NET/config.json --topology config/$NET/topology.json \\
    --database-path "$DB" --socket-path "$DB/node.socket" --port 3002

  # Once it has written a ledger snapshot (a few minutes after a Mithril bootstrap):
  SNAP=\$(ls -t "$DB"/ledger/* 2>/dev/null | head -1)
  make node NETWORK=$NET            # bean follows + diffuses + serves N2C
  #   …or load the snapshot's real pparams over N2C:
  nix develop -c gradle :node-app:fullNode -PnodeArgs="--network $NET --snapshot \$SNAP"

EOF
say "✓ config ready; follow ③ to produce + load the ledger snapshot"
