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
# b-wrap contract: translate ONE workbench-style per-node input dir into the
# bean (FullNodeMain) argv, one word per stdout line. Exit 0 prints the argv;
# exit 2 means the input is untranslatable (nothing is printed).
#
# B-WRAP TRANSLATION (implemented in scripts/cardano-node-compat/
# wb-translate-lib.sh — the ONE translator this script delegates to; the
# launcher calls this script once per node):
#   1. genesis/shelley-genesis.json          -> --shelley-genesis <file>
#   2. keys/<pool>/{kes,vrf,opcert}          -> --pool-keys <dir>[,...] + --producer
#   3. no keys dir                           -> relay mode (no --producer) + a
#      stderr warning: this argv fails closed at real boot (no snapshot seed,
#      no from-genesis producer seed), so production use needs keys here
#   4. topology Producers[{addr,port}] + P2P accessPoints[{address,port}]
#      (always merged by the library, dedup, order kept) -> --peers CSV
#   5. --seed HOST:PORT (node i>0)            -> --target <HOST:PORT:magic>
#      (no --seed, node0)                    -> --target peerless:<magic> (magic-only,
#                                             no upstream; the same form cardano-node.sh
#                                             emits peerless — never a self-dial)
#   6. --db-dir <dir>                        -> --db-dir <dir> (fresh, never shared)
#   7. --socket <path>                       -> --socket <path> (always pinned)
#   8. --listen P + --metrics-port Q         -> --listen <P> --metrics-port <Q>
#   9. --network NAME                        -> --network <NAME>
#  10. trailing flags after --               -> appended verbatim to every node
#
# Per-node input layout consumed here (workbench-style; assumption: no
# workbench source exists in this repo, so the dir names below are the
# launcher's own convention, not an upstream schema):
#   <node-dir>/genesis/shelley-genesis.json (+ conway/dijkstra siblings)
#   <node-dir>/keys[/<pool>/]{kes.skey,vrf.skey,opcert.cert} (absent = relay)
#   <node-dir>/topology.json ({"Producers":[{"addr","port",...}]} and/or
#     P2P {"localRoots"/"publicRoots":[{"accessPoints":[{"address","port"}]}]})
#
# Usage:
#   scripts/bean-bwrap.sh --node-dir DIR --db-dir DIR --socket PATH
#       --network NAME --magic N --listen P --metrics-port M
#       [--seed HOST:PORT] [--topology FILE] [-- BEAN_FLAGS...]
#   --topology overrides <node-dir>/topology.json when both are given.
set -euo pipefail

# The ONE translator: shared translation primitives (topology peers, pool
# key-dir discovery, triple checks). This script only parses its CLI and
# delegates; the rules live in the library.
WB_LIB="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/cardano-node-compat/wb-translate-lib.sh"
[[ -f "$WB_LIB" ]] \
  || { printf 'bwrap: translation library not found: %s\n' "$WB_LIB" >&2; exit 2; }
# shellcheck source=cardano-node-compat/wb-translate-lib.sh
source "$WB_LIB"
WB_DIAG="bwrap"

NODE_DIR=""
DB_DIR=""
SOCKET=""
NETWORK=""
MAGIC=""
LISTEN=""
METRICS_PORT=""
SEED=""
TOPOLOGY_OVERRIDE=""
EXTRA=()

while [[ $# -gt 0 ]]; do
  case "$1" in
    --node-dir) NODE_DIR="$2"; shift 2 ;;
    --db-dir) DB_DIR="$2"; shift 2 ;;
    --socket) SOCKET="$2"; shift 2 ;;
    --network) NETWORK="$2"; shift 2 ;;
    --magic) MAGIC="$2"; shift 2 ;;
    --listen) LISTEN="$2"; shift 2 ;;
    --metrics-port) METRICS_PORT="$2"; shift 2 ;;
    --seed) SEED="$2"; shift 2 ;;
    --topology) TOPOLOGY_OVERRIDE="$2"; shift 2 ;;
    --) shift; while [[ $# -gt 0 ]]; do EXTRA+=("$1"); shift; done ;;
    -h | --help) sed -n '18,45p' "$0"; exit 0 ;;
    *) printf 'bwrap: unknown flag: %s\n' "$1" >&2; exit 2 ;;
  esac
done

[[ -n "$NODE_DIR" ]] || { printf 'bwrap: --node-dir is required\n' >&2; exit 2; }
[[ -n "$DB_DIR" ]] || { printf 'bwrap: --db-dir is required\n' >&2; exit 2; }
[[ -n "$SOCKET" ]] || { printf 'bwrap: --socket is required\n' >&2; exit 2; }
[[ -n "$NETWORK" ]] || { printf 'bwrap: --network is required\n' >&2; exit 2; }
[[ -n "$MAGIC" ]] || { printf 'bwrap: --magic is required\n' >&2; exit 2; }
[[ -n "$LISTEN" ]] || { printf 'bwrap: --listen is required\n' >&2; exit 2; }
[[ -n "$METRICS_PORT" ]] || { printf 'bwrap: --metrics-port is required\n' >&2; exit 2; }

# Rule 1: the shelley genesis is the only genesis flag; conway/dijkstra
# siblings are picked up beside it by BootConfigStage (warn when absent, as
# the launcher does — the boot tolerates a missing conway seed).
GENESIS_FILE="$NODE_DIR/genesis/shelley-genesis.json"
[[ -f "$GENESIS_FILE" ]] \
  || { printf 'bwrap: no shelley-genesis.json in %s/genesis\n' "$NODE_DIR" >&2; exit 2; }
wb_warn_conway_missing "$GENESIS_FILE"

# Rules 2+3: per-pool key dirs via the shared translator (kes.skey +
# vrf.skey + opcert.cert each, as PoolKeys.loadFrom requires). Absent keys
# dir = relay mode (with the keyless-peered warning: real boots of that
# shape fail closed, so the launcher must stage keys for every peered node).
POOL_DIRS=()
KEYS_DIR="$NODE_DIR/keys"
if [[ -d "$KEYS_DIR" ]]; then
  # Command substitution (not mapfile-from-process-substitution: mapfile's
  # exit status would mask the library's fail-closed return) so a refusal
  # propagates to `exit 2` with no argv emitted.
  pool_list="$(wb_find_pool_dirs "$KEYS_DIR")" || exit 2
  mapfile -t POOL_DIRS <<<"$pool_list"
fi

# Rule 4: topology Producers plus P2P accessPoints -> --peers, always
# merged by the shared translator (a P2P-only topology yields peers, not an
# empty flag). No topology file = single-node devnet (no peers flag). A
# topology with a malformed entry fails closed (exit 2): silently dropping
# static roots would strand the node off-network.
PEERS=""
TOPOLOGY_FILE="${TOPOLOGY_OVERRIDE:-$NODE_DIR/topology.json}"
if [[ -n "$TOPOLOGY_OVERRIDE" ]]; then
  [[ -f "$TOPOLOGY_OVERRIDE" ]] \
    || { printf 'bwrap: topology override not found: %s\n' "$TOPOLOGY_OVERRIDE" >&2; exit 2; }
fi
if [[ -f "$TOPOLOGY_FILE" ]]; then
  PEERS="$(wb_topology_peers "$TOPOLOGY_FILE")" || exit 2
fi

# Rules 1+3+4+6+7+8+9 (+5 via --seed, +10 via EXTRA): emit the argv.
args=(
  --network "$NETWORK"
  --shelley-genesis "$GENESIS_FILE"
  --db-dir "$DB_DIR"
  --socket "$SOCKET"
  --listen "$LISTEN"
  --metrics-port "$METRICS_PORT"
)
if [[ -n "$PEERS" ]]; then
  args+=(--peers "$PEERS")
fi
# Advisory only: extra args after -- pass through untouched, so a --snapshot
# supplied that way could make a keyless peered node bootable anyway; this
# warn does not cover that case.
if wb_keyless_peered "$PEERS" "${#POOL_DIRS[@]}"; then
  printf 'bean-bwrap: WARNING: keyless peered node will fail closed at boot (no snapshot seed, no from-genesis producer seed); it needs pool keys or must stay on cardano-node\n' >&2
fi
if (( ${#POOL_DIRS[@]} > 0 )); then
  args+=(--pool-keys "$(wb_join_comma "${POOL_DIRS[@]}")" --producer)
fi
if [[ -n "$SEED" ]]; then
  args+=(--target "${SEED}:${MAGIC}")
else
  # Unseeded (node0): no upstream to name — the magic-only peerless target form, the same
  # form cardano-node.sh emits peerless. It fixes the magic without a sync source, so the
  # node boots with the right magic and never self-dials.
  args+=(--target "peerless:${MAGIC}")
fi
args+=("${EXTRA[@]}")
printf '%s\n' "${args[@]}"
