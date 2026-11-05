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
# Shared workbench-substitution translation primitives: the ONE translator.
#
# Both entry points source this library and delegate to it instead of
# carrying their own copy of the rules:
#   scripts/bean-bwrap.sh (per-node dir -> bean argv, called once per node
#     by scripts/run-bean-local-cluster.sh) and
#   scripts/cardano-node-compat/cardano-node.sh (`cardano-node run` flags ->
#     bean argv).
# Input-side staging stays in the callers (per-node dir layout vs.
# cardano-node flag parsing are different inputs); everything both
# translators must agree on lives here:
#   topology Producers plus the P2P localRoots/publicRoots accessPoints
#     shapes, ALWAYS merged into one --peers CSV for both entry points
#     (any malformed entry fails closed, exit 2: silently dropping a
#     static root would strand the node off-network), per-pool key-dir
#     discovery and the kes/vrf/opcert triple check (PoolKeys.loadFrom),
#     the conway-sibling warning, and comma joining.
#
# This file is SOURCED, never executed. Callers set WB_DIAG to their own
# program name for diagnostics, then call the wb_* functions. Every
# function fails closed (return 2, nothing printed on stdout) on
# untranslatable input.
if [[ "${BASH_SOURCE[0]-}" == "${0-}" ]]; then
  printf 'wb-translate-lib.sh is a sourced library, not an executable\n' >&2
  exit 2
fi
[[ -n "${WB_TRANSLATE_LIB_SOURCED-}" ]] && return 0
WB_TRANSLATE_LIB_SOURCED=1

# wb_topology_peers <file>: print the peers CSV for a topology file.
# ALWAYS merges the non-P2P Producers[{addr,port}] shape and the P2P
# localRoots/publicRoots accessPoints[{address,port}] shapes (assumed: no
# workbench source exists in this repo). ONE malformed-entry policy for
# both shapes: any Producers entry lacking addr/port, any accessPoint
# lacking address/port, or any mistyped container fails closed (return 2,
# nothing printed on stdout). Duplicates are dropped, order kept.
wb_topology_peers() {
  local file="$1" diag="${WB_DIAG:-wb-translate}"
  command -v python3 >/dev/null 2>&1 \
    || { printf '%s: python3 is required to read %s\n' "$diag" "$file" >&2; return 2; }
  [[ -f "$file" ]] \
    || { printf '%s: topology not found: %s\n' "$diag" "$file" >&2; return 2; }
  local peers
  if ! peers="$(WB_TOPO_FILE="$file" python3 - <<'EOF'
import json, os
with open(os.environ["WB_TOPO_FILE"]) as fh:
    doc = json.load(fh)
if not isinstance(doc, dict):
    raise SystemExit("topology root is not an object: %r" % (doc,))
peers = []
producers = doc.get("Producers", [])
if not isinstance(producers, list):
    raise SystemExit("topology 'Producers' is not a list")
for entry in producers:
    if not isinstance(entry, dict) or not entry.get("addr") or not entry.get("port"):
        raise SystemExit("topology producer lacks addr/port: %r" % (entry,))
    peers.append("%s:%s" % (entry["addr"], entry["port"]))
for name in ("localRoots", "publicRoots"):
    roots = doc.get(name, [])
    if not isinstance(roots, list):
        raise SystemExit("topology %r is not a list" % (name,))
    for root in roots:
        if not isinstance(root, dict):
            raise SystemExit("topology %s entry is not an object: %r" % (name, root))
        aps = root.get("accessPoints", [])
        if not isinstance(aps, list):
            raise SystemExit("topology accessPoints is not a list: %r" % (root,))
        for ap in aps:
            if not isinstance(ap, dict) or not ap.get("address") or not ap.get("port"):
                raise SystemExit("topology accessPoint lacks address/port: %r" % (ap,))
            peers.append("%s:%s" % (ap["address"], ap["port"]))
seen, uniq = set(), []
for p in peers:
    if p not in seen:
        seen.add(p)
        uniq.append(p)
print(",".join(uniq))
EOF
)"; then
    printf '%s: topology unreadable: %s\n' "$diag" "$file" >&2
    return 2
  fi
  printf '%s' "$peers"
}

# wb_peers_first <csv>: print "host port" of the first peers entry (for
# --target host:port:magic, which follows one specific node). Prints nothing
# for an empty CSV.
wb_peers_first() {
  local csv="$1" first
  [[ -n "$csv" ]] || return 0
  first="${csv%%,*}"
  # Trailing newline: callers consume this via `read`, which fails on EOF
  # without one (fatal under `set -e`).
  printf '%s %s\n' "${first%:*}" "${first##*:}"
}

# wb_check_pool_triple <dir>: require the three secrets PoolKeys.loadFrom
# refuses to boot without (kes.skey, vrf.skey, opcert.cert). Fail-closed.
wb_check_pool_triple() {
  local dir="$1" diag="${WB_DIAG:-wb-translate}" secret
  for secret in kes.skey vrf.skey opcert.cert; do
    [[ -f "$dir/$secret" ]] \
      || { printf '%s: pool keys incomplete: %s/%s is missing\n' "$diag" "$dir" "$secret" >&2; return 2; }
  done
}

# wb_find_pool_dirs <keys-dir>: print one pool key dir per stdout line. A
# lone dir holding opcert.cert IS the pool dir, otherwise each subdirectory
# holding one is. Fail-closed when no pool dir resolves or a triple is
# incomplete. An absent keys dir is NOT an error here (relay mode) — the
# caller checks -d first and skips the call.
wb_find_pool_dirs() {
  local keys_dir="$1" diag="${WB_DIAG:-wb-translate}" child found=0
  if [[ -f "$keys_dir/opcert.cert" ]]; then
    wb_check_pool_triple "$keys_dir" || return 2
    printf '%s\n' "$keys_dir"
    return 0
  fi
  shopt -s nullglob
  for child in "$keys_dir"/*/; do
    child="${child%/}"
    if [[ -f "$child/opcert.cert" ]]; then
      if ! wb_check_pool_triple "$child"; then
        shopt -u nullglob
        return 2
      fi
      printf '%s\n' "$child"
      found=1
    fi
  done
  shopt -u nullglob
  if (( ! found )); then
    printf '%s: keys dir holds no pool dirs: %s\n' "$diag" "$keys_dir" >&2
    return 2
  fi
}

# wb_warn_conway_missing <shelley-genesis-file>: warn when no
# conway-genesis.json sits beside the shelley genesis (BootConfigStage picks
# the governance seed up from that fixed sibling; the boot tolerates its
# absence, so this warns rather than failing).
wb_warn_conway_missing() {
  local shelley_file="$1" diag="${WB_DIAG:-wb-translate}"
  if [[ ! -f "$(dirname "$shelley_file")/conway-genesis.json" ]]; then
    printf '%s: no conway-genesis.json beside %s (governance seed unseeded)\n' \
      "$diag" "$shelley_file" >&2
  fi
}

# wb_join_comma <words...>: print the args joined with commas (for
# --pool-keys <dir>[,...]).
wb_join_comma() {
  local joined="" part
  for part in "$@"; do
    if [[ -z "$joined" ]]; then
      joined="$part"
    else
      joined="$joined,$part"
    fi
  done
  printf '%s' "$joined"
}

# wb_keyless_peered <peers-csv> <pool-key-dir-count>: true (exit 0) when the
# mapping is a keyless peered node — a shape bean cannot boot on a
# snapshot-less net (no snapshot seed, no from-genesis producer seed; the node
# fails closed at the multi-peer seed guard). The shim refuses it up front;
# bwrap warns and keeps emitting (spike scaffolding whose launcher moves to
# the ops/bench repo).
wb_keyless_peered() {
  [[ -n "$1" && "$2" -eq 0 ]]
}
