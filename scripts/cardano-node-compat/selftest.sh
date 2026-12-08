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
# Golden self-test for cardano-node.sh: exercises argv translation only
# (BEAN_COMPAT_DRY_RUN=1), never launches a node. Exits 0 iff every case
# passes, non-zero otherwise.
#
# Fixtures mirror the real cardano-node workbench node layout and invocation
# (upstream sources cited; no workbench source exists in this repo):
#   workbench node dir ($T/wb/node0, CWD at launch):
#     config.json           genesis pointers are RELATIVE ("../genesis/...")
#     topology.json         non-P2P {"Producers":[{"addr","port","valency"}]}
#     topology-p2p.json     P2P {localRoots, publicRoots, bootstrapPeers}
#     topology-mixed.json   Producers + P2P roots (with a dup) -> one merged CSV
#     topology-bad-*.json   one malformed entry each (fail-closed, exit 2)
#     db/                   --database-path is RELATIVE ("db")
#     node.socket           --socket-path is RELATIVE ("node.socket")
#   genesis ($T/wb/genesis/):
#     genesis.shelley.json  carries networkMagic (the magic source)
#     genesis.conway.json / genesis.alonzo.json / genesis.byron.json siblings
#   pools ($T/wb/genesis/pools-keys/poolN/):
#     kes.skey / vrf.skey / opcert.cert (create-testnet-data 1-indexed layout)
#   invocation: NO --testnet-magic (real `cardano-node run` takes no magic
#     flag; the command is `<exe> run --config ... --topology ...
#     --database-path ... --port ... --socket-path ... [keys...] <extraArgs>
#     <rtsArgs>`, with `+RTS ... -RTS` appended AFTER every flag). The
#     wrapper reads the magic from the shelley genesis networkMagic instead,
#     and ALWAYS emits --target (first peer, else peerless:<magic> — the same
#     magic-only form bean-bwrap.sh emits unseeded, never a self-dial), so a
#     bare devnet label never boots into NetworkTarget's unknown-network
#     throw. Genesis pointers resolve relative to the CONFIG FILE dir, and
#     +RTS spans are consumed (bean is JVM): -N<X> maps to
#     -XX:ActiveProcessorCount=X, everything else ignored, with exactly one
#     warning line.
#
# Sources:
#   https://raw.githubusercontent.com/IntersectMBO/cardano-node/master/nix/workbench/service/nodes.nix
#     (ByronGenesisFile/ShelleyGenesisFile/AlonzoGenesisFile/ConwayGenesisFile/
#      DijkstraGenesisFile always declared, relative "../genesis/..."; pool
#      keys at ../genesis/pools-keys/poolN/{opcert.cert,kes.skey,vrf.skey};
#      extraArgs ["+RTS" "-scardano-node.gcstats" "-RTS"]; databasePath "db",
#      socketPath "node.socket"; no testnet-magic anywhere in the service)
#   https://raw.githubusercontent.com/IntersectMBO/cardano-node/master/nix/nixos/cardano-node-service.nix
#     (cmd assembly: run --config/--topology/--database-path/--port/
#      --socket-path ++ consensusParams ++ extraArgs ++ rtsArgs, where rtsArgs
#      defaults to +RTS -N2 -I0 -A16m -qg1 -qb1 --disable-delayed-os-memory-return
#      -RTS; P2P topology {localRoots[{accessPoints[{address,port}],advertise,
#      valency,trustable}], publicRoots[...], bootstrapPeers[{address,port}]})
#
# DOCUMENTED DEVIATION (minimal accepted subset — one gap remains, with a
# dedicated reject case below):
#   - ByronGenesisFile is "" in the positive fixtures. Real workbench ALWAYS
#     names the existing ../genesis/genesis.byron.json; the wrapper stages it
#     (db/bean/byron-genesis.json, for the Shelley-start carry-over, WB-27)
#     ONLY with an all-zero Test*HardForkAtEpoch schedule proving the chain
#     born past Byron (case byron-vestigial-accepted), and cleanly rejects
#     it otherwise (exit 2: case byron-genesis-real-shape).
#
# Usage: scripts/cardano-node-compat/selftest.sh
set -euo pipefail

WRAP="$(cd "$(dirname "$0")" && pwd)/cardano-node.sh"
PASS=0; FAIL=0; FAILED_NAMES=()

ok() { PASS=$((PASS + 1)); printf 'PASS %s\n' "$1"; }
bad() { FAIL=$((FAIL + 1)); FAILED_NAMES+=("$1"); printf 'FAIL %s\n%s\n' "$1" "$2"; }

# expect_argv <name> <expected> <wrapper-args...>: dry-run must print exactly
# <expected> on stdout (after normalizing the fixture dir to @T), exit 0.
# (The `|| rc=$?` keeps `set -e` from killing the suite on a wrapper
# failure, so a regression reports FAIL instead of dying silent.)
expect_argv() {
  local name="$1" expected="$2"; shift 2
  local out rc=0
  out="$(BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" "$@" 2>"$T/stderr.log")" || rc=$?
  out="${out//$T/@T}"
  if (( rc != 0 )); then
    bad "$name" "exit=$rc, stderr: $(cat "$T/stderr.log")"; return
  fi
  if [[ "$out" == "$expected" ]]; then ok "$name"; else
    bad "$name" "got:      $out
expected: $expected"
  fi
}

# expect_reject <name> <want-stderr-fragment> <wrapper-args...>: must exit 2.
expect_reject() {
  local name="$1" want="$2"; shift 2
  local err rc=0
  err="$(BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" "$@" 2>&1 >/dev/null)" || rc=$?
  if (( rc == 2 )) && [[ "$err" == *"$want"* ]]; then ok "$name"; else
    bad "$name" "exit=$rc, stderr: $err (want exit 2 containing: $want)"
  fi
}

# staged_config_matches <name> <src-config> <staged-config>: the staged
# db/bean/config.json sibling carries every non-genesis key unchanged, and
# every non-empty *GenesisFile pointer rebased to absolute against the source
# config's dir (relative "../genesis/..." pointers break two directories
# deeper under db/bean/ — the 2026-12-08 ci-test-30m wedge). Each rebased
# pointer must name an existing file.
staged_config_matches() {
  local name="$1" src="$2" staged="$3"
  if python3 - "$src" "$staged" >"$T/staged-match.out" 2>&1 <<'EOF'; then
import json, os, sys
src, staged = sys.argv[1], sys.argv[2]
a = json.load(open(src)); b = json.load(open(staged))
base = os.path.dirname(os.path.abspath(src))
keys = ("ByronGenesisFile", "ShelleyGenesisFile", "AlonzoGenesisFile",
        "ConwayGenesisFile", "DijkstraGenesisFile")
for k in keys:
    v = a.get(k)
    want = (os.path.normpath(os.path.join(base, v))
            if isinstance(v, str) and v and not os.path.isabs(v) else v)
    if b.get(k) != want:
        sys.exit("genesis pointer %r: staged %r != rebased %r" % (k, b.get(k), want))
    if isinstance(want, str) and want and not os.path.isfile(want):
        sys.exit("genesis pointer %r names unreadable file %r" % (k, want))
rest_a = {k: v for k, v in a.items() if k not in keys}
rest_b = {k: v for k, v in b.items() if k not in keys}
if rest_a != rest_b:
    sys.exit("non-genesis keys differ")
EOF
    ok "$name"
  else
    bad "$name" "$(cat "$T/staged-match.out")"
  fi
}

T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT

# --- fixtures: workbench-mirror layout ($T/wb) ---
# node0/ is the CWD-at-launch dir (config/topology/db/socket all relative,
# as the workbench supervisor materializes per-node dirs and runs each node
# from its own dir). genesis/ sits beside it ("../genesis/...").
mkdir -p "$T/wb/genesis/pools-keys/pool1" "$T/wb/node0" "$T/sock"
python3 - "$T" <<'EOF'
import json
t = __import__("sys").argv[1]
# Shelley genesis carries networkMagic (the magic source; no --testnet-magic
# is ever passed) and protocolVersion.major 9 (Conway): the wrapper keys
# era-ness on the ledger major and refuses a genesis without one, exactly as
# the JVM parse does — so the shared fixture carries one. Major 9 keeps both
# the unscheduled boots (major alone decides) and the all-zero Conway-born
# schedule (config-wb.json) proceeding; the major-8 Babbage window is covered
# by the dedicated birth fixtures below and the JVM wb11-major8 fixtures.
json.dump({"systemStart": "2026-01-01T00:00:00Z", "networkMagic": 42,
           "slotLength": 1, "epochLength": 432000,
           "protocolParams": {"protocolVersion": {"major": 9, "minor": 0}}},
          open(t + "/wb/genesis/genesis.shelley.json", "w"))
json.dump({"govActionLifetime": 3}, open(t + "/wb/genesis/genesis.conway.json", "w"))
json.dump({"heavyDelegation": {}}, open(t + "/wb/genesis/genesis.byron.json", "w"))
json.dump({"lovelacePerUTxOWord": 4310}, open(t + "/wb/genesis/genesis.alonzo.json", "w"))
# ByronGenesisFile is "" ONLY as the documented deviation (see header): the
# real workbench always names the existing ../genesis/genesis.byron.json.
json.dump({"ShelleyGenesisFile": "../genesis/genesis.shelley.json",
           "ConwayGenesisFile": "../genesis/genesis.conway.json",
           "ByronGenesisFile": "",
           "AlonzoGenesisFile": "../genesis/genesis.alonzo.json"},
          open(t + "/wb/node0/config.json", "w"))
json.dump({"ShelleyGenesisFile": "../genesis/genesis.shelley.json",
           "ConwayGenesisFile": "../genesis/genesis.conway.json",
           "ByronGenesisFile": "../genesis/genesis.byron.json",
           "AlonzoGenesisFile": "../genesis/genesis.alonzo.json"},
          open(t + "/wb/node0/config-byron.json", "w"))
# Fully-real workbench config: the byron file PLUS the all-zero
# Test*HardForkAtEpoch schedule proving the chain born past Byron.
wb = {"ShelleyGenesisFile": "../genesis/genesis.shelley.json",
      "ConwayGenesisFile": "../genesis/genesis.conway.json",
      "ByronGenesisFile": "../genesis/genesis.byron.json",
      "AlonzoGenesisFile": "../genesis/genesis.alonzo.json",
      "TestShelleyHardForkAtEpoch": 0, "TestAllegraHardForkAtEpoch": 0,
      "TestMaryHardForkAtEpoch": 0, "TestAlonzoHardForkAtEpoch": 0,
      "TestBabbageHardForkAtEpoch": 0, "TestConwayHardForkAtEpoch": 0}
json.dump(wb, open(t + "/wb/node0/config-wb.json", "w"))
json.dump({"Producers": [{"addr": "10.0.0.1", "port": 3001, "valency": 1},
                         {"addr": "10.0.0.2", "port": 3002, "valency": 1}]},
          open(t + "/wb/node0/topology.json", "w"))
# P2P shape per the nixos service newTopology: localRoots (trustable, so the
# node starts with empty bootstrapPeers handling), publicRoots, bootstrapPeers
# [{address,port}] (may be an SRV name without port upstream; here host:port),
# plus useLedgerAfterSlot.
json.dump({"localRoots": [{"accessPoints": [{"address": "10.0.0.3", "port": 3003}],
                           "advertise": False, "valency": 1, "trustable": True}],
           "publicRoots": [{"accessPoints": [{"address": "10.0.0.4", "port": 3004}],
                            "advertise": False}],
           "bootstrapPeers": [{"address": "10.0.0.9", "port": 3009}],
           "useLedgerAfterSlot": 100000},
          open(t + "/wb/node0/topology-p2p.json", "w"))
# Shared ONE-translator fixtures: mixed Producers + P2P (10.0.0.2:3002 is a
# dup across shapes -> merged once), and one malformed entry each.
json.dump({"Producers": [{"addr": "10.0.0.1", "port": 3001, "valency": 1},
                         {"addr": "10.0.0.2", "port": 3002, "valency": 1}],
           "localRoots": [{"accessPoints": [{"address": "10.0.0.2", "port": 3002},
                                            {"address": "10.0.0.3", "port": 3003}],
                           "advertise": False, "valency": 2}],
           "publicRoots": [{"accessPoints": [{"address": "10.0.0.4", "port": 3004}],
                            "advertise": False}]},
          open(t + "/wb/node0/topology-mixed.json", "w"))
json.dump({"Producers": [{"addr": "10.0.0.1", "valency": 1}]},
          open(t + "/wb/node0/topology-bad-producer.json", "w"))
json.dump({"localRoots": [{"accessPoints": [{"address": "10.0.0.7"}]}]},
          open(t + "/wb/node0/topology-bad-p2p.json", "w"))
env = {"type": "KesSigningKeyShelley", "description": "", "cborHex": "00"}
json.dump([[dict(env, type="OperationalCert"),
            dict(env, type="VrfSigningKey"),
            dict(env, type="KesSigningKey")],
           [dict(env, type="OperationalCert"),
            dict(env, type="VrfSigningKey"),
            dict(env, type="KesSigningKey")]], open(t + "/bulk.json", "w"))
EOF
echo KES >"$T/wb/genesis/pools-keys/pool1/kes.skey"
echo VRF >"$T/wb/genesis/pools-keys/pool1/vrf.skey"
echo OPCERT >"$T/wb/genesis/pools-keys/pool1/opcert.cert"

NODE0="$T/wb/node0"
cd "$NODE0"

# 0. the magic source: shelley genesis networkMagic (no --testnet-magic passed anywhere below)
if python3 -c "import json,sys; sys.exit(0 if json.load(open('$T/wb/genesis/genesis.shelley.json'))['networkMagic'] == 42 else 1)"; then
  ok "genesis-networkMagic (magic lives in genesis, not argv)"
else
  bad "genesis-networkMagic (magic lives in genesis, not argv)" "networkMagic != 42"
fi

# 1. relay shape (peers, no pool keys, non-P2P topology): REFUSED. Bean cannot
# follow as a pure relay on a snapshot-less net (per-peer validators need a
# snapshot seed or the from-genesis producer seed), so the shim rejects the
# keyless peered mapping up front instead of emitting an argv that fails
# closed at boot. Workbench relays stay on cardano-node; every bean node is a
# producer (see bulk-creds, producer-triple).
expect_reject "relay-keyless-refused (pure relay needs cardano-node)" \
  "cannot follow as a pure relay" \
  --config config.json --database-path db --topology topology.json --port 3001 --socket-path node.socket
# Refusal writes nothing: no db/bean, no staged files (role gate runs before
# any filesystem write).
if [[ -e db/bean ]]; then bad "relay-keyless-refused-writes-nothing" "db/bean exists after a refused mapping"; else ok "relay-keyless-refused-writes-nothing"; fi
# Agent-socket-only peered mapping: generic refusal, and no "dropped pool
# keys" wording (nothing was dropped — the agent socket is not staged).
expect_reject "agent-only-keyless-refused (no dropped-keys wording)" \
  "not a substitute for staged pool keys" \
  --config config.json --database-path db --topology topology.json --port 3001 --socket-path node.socket \
  --shelley-kes-agent-socket /tmp/ipc.sock
if BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" --config config.json --database-path db --topology topology.json --port 3001 --socket-path node.socket --shelley-kes-agent-socket /tmp/ipc.sock 2>"$T/agent-err.log" >/dev/null; then
  bad "agent-only-no-dropped-wording" "expected exit 2"
elif grep -q "drops pool keys\|dropped the given pool keys" "$T/agent-err.log"; then
  bad "agent-only-no-dropped-wording" "false dropped-keys wording: $(cat "$T/agent-err.log")"
else
  ok "agent-only-no-dropped-wording"
fi

# 1b. the real-shape AlonzoGenesisFile on a fork-scheduled config is STAGED
# (the JVM serves its cost models), not ignored: config-wb.json carries the
# all-zero Test*HardForkAtEpoch schedule. Own keyed invocation (the relay case
# now rejects at argv assembly, after config load — and the keyed run proves
# it). An unscheduled config keeps the ignored-warning (case 1c).
alonzo_rc=0
BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1b "$WRAP" --config config-wb.json \
  --database-path db --topology topology.json --port 3001 --socket-path node.socket \
  --bulk-credentials-file "$T/bulk.json" 2>"$T/alonzo-err.log" >/dev/null || alonzo_rc=$?
if (( alonzo_rc == 0 )) && cmp -s "$T/wb/genesis/genesis.alonzo.json" "db/bean/alonzo-genesis.json" \
  && ! grep -q "AlonzoGenesisFile is ignored" "$T/alonzo-err.log"; then
  ok "alonzo-staged-when-scheduled (+config.json)"
else
  bad "alonzo-staged-when-scheduled" "exit=$alonzo_rc stderr was: $(cat "$T/alonzo-err.log")"
fi
# The staged config.json sibling rebases relative *GenesisFile pointers to
# absolute (readable from db/bean/) and keeps every other key unchanged.
staged_config_matches "alonzo-staged-config-rebased" config-wb.json "db/bean/config.json"

# Regression pin for the 2026-12-08 ci-test-30m wedge: the staged
# db/bean/config.json must name genesis files the JVM can actually read FROM
# db/bean/ — relative "../genesis/..." pointers broke two directories deeper
# (db/bean/../genesis/ does not exist), leaving the node with no network
# parameters. Every non-empty *GenesisFile pointer in the staged sibling must
# therefore resolve (against the staged file's own dir, exactly as the JVM
# reads it) to an existing file.
if python3 - "$NODE0/db/bean/config.json" 2>"$T/rebased-err.log" <<'EOF'; then
import json, os, sys
staged = sys.argv[1]
cfg = json.load(open(staged))
base = os.path.dirname(os.path.abspath(staged))
for k in ("ByronGenesisFile", "ShelleyGenesisFile", "AlonzoGenesisFile",
          "ConwayGenesisFile", "DijkstraGenesisFile"):
    v = cfg.get(k)
    if isinstance(v, str) and v:
        p = v if os.path.isabs(v) else os.path.normpath(os.path.join(base, v))
        assert os.path.isfile(p), "%s resolves to missing file %s" % (k, p)
EOF
  ok "staged-config-genesis-pointers-readable-from-db-bean"
else
  bad "staged-config-genesis-pointers-readable-from-db-bean" "$(cat "$T/rebased-err.log")"
fi

# 1c. the same AlonzoGenesisFile on an UNSCHEDULED config keeps the prior
# behaviour: ignored with a warning and not staged (bean serves its compiled
# Conway default there).
alonzo_legacy_rc=0
BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1c "$WRAP" --config config.json \
  --database-path db-legacy --port 3001 --socket-path node.socket \
  >/dev/null 2>"$T/alonzo-legacy-err.log" || alonzo_legacy_rc=$?
if (( alonzo_legacy_rc == 0 )) && grep -q "AlonzoGenesisFile is ignored" "$T/alonzo-legacy-err.log" \
  && [[ ! -e "db-legacy/bean/alonzo-genesis.json" && ! -e "db-legacy/bean/config.json" ]]; then
  ok "alonzo-ignored-when-unscheduled"
else
  bad "alonzo-ignored-when-unscheduled" "exit=$alonzo_legacy_rc stderr was: $(cat "$T/alonzo-legacy-err.log")"
fi

# 2. producer file triple (workbench ../genesis/pools-keys/poolN layout) -> --producer --pool-keys dir.
# No --topology: peerless, so --target is the magic-only peerless:<magic> form (never a self-dial).
expect_argv "producer-triple" \
  "exec cardano-bean run-node --network devnet --shelley-genesis db/bean/shelley-genesis.json --db-dir db/bean --listen 3001 --socket db/bean/node.socket --target peerless:42 --producer --pool-keys db/bean/pool-keys/p0" \
  --config config.json --database-path db --port 3001 \
  --shelley-kes-key ../genesis/pools-keys/pool1/kes.skey \
  --shelley-vrf-key ../genesis/pools-keys/pool1/vrf.skey \
  --shelley-operational-certificate ../genesis/pools-keys/pool1/opcert.cert

# 3. P2P topology shape: accessPoints merge to --peers. bootstrapPeers
# [{address,port}] are recorded but NOT merged (current translator reads
# accessPoints only; whether bootstrap peers belong in --peers is a
# translator decision, out of scope for this fixture suite).
expect_reject "p2p-topology-keyless-refused (pure relay needs cardano-node)" \
  "cannot follow as a pure relay" \
  --config config.json --database-path db --topology topology-p2p.json --port 3001
# P2P-only shape on a KEYED producer: bootstrapPeers stay UNMERGED (the
# translator reads only accessPoints/localRoots) and the first accessPoint
# becomes --target. This pins that refusal-era P2P handling is unchanged:
# no bootstrapPeers in, none out.
expect_argv "p2p-topology-keyed (bootstrapPeers NOT merged)" \
  "exec cardano-bean run-node --network devnet --shelley-genesis db/bean/shelley-genesis.json --db-dir db/bean --listen 3001 --socket db/bean/node.socket --peers 10.0.0.3:3003\\,10.0.0.4:3004 --target 10.0.0.3:3003:42 --producer --pool-keys db/bean/pool-keys/p0\\,db/bean/pool-keys/p1" \
  --config config.json --database-path db --topology topology-p2p.json --port 3001 \
  --bulk-credentials-file "$T/bulk.json"
if python3 -c "import json; assert json.load(open('topology-p2p.json'))['bootstrapPeers'] == [{'address': '10.0.0.9', 'port': 3009}]"; then
  ok "p2p-bootstrapPeers-shape (fixture carries real bootstrapPeers)"
else
  bad "p2p-bootstrapPeers-shape (fixture carries real bootstrapPeers)" "topology-p2p.json lost its bootstrapPeers"
fi

# 4. bulk credentials -> two PoolKeys dirs (peerless too: no --topology, so peerless:<magic>)
expect_argv "bulk-creds" \
  "exec cardano-bean run-node --network devnet --shelley-genesis db/bean/shelley-genesis.json --db-dir db/bean --listen 3001 --socket db/bean/node.socket --target peerless:42 --producer --pool-keys db/bean/pool-keys/p0\\,db/bean/pool-keys/p1" \
  --config config.json --database-path db --port 3001 --bulk-credentials-file "$T/bulk.json"
if [[ -f "db/bean/pool-keys/p1/kes.skey" && -f "db/bean/pool-keys/p0/opcert.cert" ]]; then
  ok "bulk-files-staged"
else
  bad "bulk-files-staged" "PoolKeys files missing under db/bean/pool-keys"
fi

# 5. run-from-other-directory: genesis pointers resolve relative to the
# CONFIG FILE dir (not the CWD), so launching from anywhere stages the
# config's own genesis. State still lands under the (CWD-relative)
# --database-path.
cd "$T"
expect_argv "config-relative-genesis (run from other directory)" \
  "exec cardano-bean run-node --network devnet --shelley-genesis wb/node0/db/bean/shelley-genesis.json --db-dir wb/node0/db/bean --listen 3001 --socket wb/node0/node.socket --peers 10.0.0.1:3001\\,10.0.0.2:3002 --target 10.0.0.1:3001:42 --producer --pool-keys wb/node0/db/bean/pool-keys/p0\\,wb/node0/db/bean/pool-keys/p1" \
  --config wb/node0/config.json --database-path wb/node0/db \
  --topology wb/node0/topology.json --port 3001 --socket-path wb/node0/node.socket \
  --bulk-credentials-file "$T/bulk.json"
cd "$NODE0"

# 6. NON-EMPTY ByronGenesisFile without a schedule proving it vestigial
# (config names the existing ../genesis/genesis.byron.json, no
# Test*HardForkAtEpoch keys) -> clean reject, exit 2.
expect_reject "byron-genesis-real-shape" "bean has no Byron era" \
  --config config-byron.json --database-path db --port 3001

# 6b. Fully-real workbench config: the byron file PLUS the all-zero
# Test*HardForkAtEpoch schedule (chain born past Byron) -> accepted with
# a vestigial warning; same peered-producer shape as the other keyed goldens.
expect_argv "byron-vestigial-accepted" \
  "exec cardano-bean run-node --network devnet --shelley-genesis db/bean/shelley-genesis.json --db-dir db/bean --listen 3001 --socket node.socket --peers 10.0.0.1:3001\\,10.0.0.2:3002 --target 10.0.0.1:3001:42 --producer --pool-keys db/bean/pool-keys/p0\\,db/bean/pool-keys/p1" \
  --config config-wb.json --database-path db --topology topology.json --port 3001 --socket-path node.socket \
  --bulk-credentials-file "$T/bulk.json"
if grep -q "born past Byron" "$T/stderr.log"; then
  ok "byron-vestigial-warning"
else
  bad "byron-vestigial-warning" "stderr was: $(cat "$T/stderr.log")"
fi
# WB-27: the vestigial byron file is staged for the carry-over, not ignored.
if [[ -f "$NODE0/db/bean/byron-genesis.json" ]] \
  && grep -q "heavyDelegation" "$NODE0/db/bean/byron-genesis.json"; then
  ok "byron-vestigial-staged"
else
  bad "byron-vestigial-staged" "db/bean/byron-genesis.json missing or wrong content"
fi

# 6c. --testnet-magic must match the genesis networkMagic when both given.
expect_reject "testnet-magic-conflict" "conflicts with shelley genesis networkMagic" \
  --config config.json --database-path db --port 3001 --testnet-magic 43
expect_argv "testnet-magic-match" \
  "exec cardano-bean run-node --network devnet --shelley-genesis db/bean/shelley-genesis.json --db-dir db/bean --listen 3001 --socket node.socket --peers 10.0.0.1:3001\\,10.0.0.2:3002 --target 10.0.0.1:3001:42 --producer --pool-keys db/bean/pool-keys/p0\\,db/bean/pool-keys/p1" \
  --config config.json --database-path db --topology topology.json --port 3001 \
  --socket-path node.socket --testnet-magic 42 --bulk-credentials-file "$T/bulk.json"

# 7. +RTS args (real workbench appends rtsArgs AFTER every flag; here the
# defaults from cardano-node-service.nix) are consumed: -N2 maps to the JVM
# -XX:ActiveProcessorCount=2 (an `env BEAN_JAVA_OPTS=...` prefix on the same
# peered-producer argv as the other keyed goldens); every other flag is
# IGNORED with exactly one warning line (bean runs on the JVM: no GHC
# runtime).
expect_argv "rts-args-ignored" \
  "exec env BEAN_JAVA_OPTS=-XX:ActiveProcessorCount=2 cardano-bean run-node --network devnet --shelley-genesis db/bean/shelley-genesis.json --db-dir db/bean --listen 3001 --socket node.socket --peers 10.0.0.1:3001\\,10.0.0.2:3002 --target 10.0.0.1:3001:42 --producer --pool-keys db/bean/pool-keys/p0\\,db/bean/pool-keys/p1" \
  --config config.json --database-path db --topology topology.json --port 3001 \
  --socket-path node.socket --bulk-credentials-file "$T/bulk.json" \
  +RTS -N2 -I0 -A16m -qg1 -qb1 --disable-delayed-os-memory-return -RTS
if grep -qF "+RTS ... -RTS ignored" "$T/stderr.log"; then
  ok "rts-ignored-warning"
else
  bad "rts-ignored-warning" "stderr was: $(cat "$T/stderr.log")"
fi
if (( $(grep -cF "+RTS ... -RTS ignored" "$T/stderr.log") == 1 )) \
  && grep -qF "ActiveProcessorCount=2" "$T/stderr.log"; then
  ok "rts-single-warning-line (names the mapped value)"
else
  bad "rts-single-warning-line (names the mapped value)" "stderr was: $(cat "$T/stderr.log")"
fi

# 7b. -N<X> for X != 2 maps the same way (here -N4).
expect_argv "rts-N4-maps-jvm" \
  "exec env BEAN_JAVA_OPTS=-XX:ActiveProcessorCount=4 cardano-bean run-node --network devnet --shelley-genesis db/bean/shelley-genesis.json --db-dir db/bean --listen 3001 --socket node.socket --peers 10.0.0.1:3001\\,10.0.0.2:3002 --target 10.0.0.1:3001:42 --producer --pool-keys db/bean/pool-keys/p0\\,db/bean/pool-keys/p1" \
  --config config.json --database-path db --topology topology.json --port 3001 \
  --socket-path node.socket --bulk-credentials-file "$T/bulk.json" \
  +RTS -N4 -RTS
if (( $(grep -cF "+RTS ... -RTS ignored" "$T/stderr.log") == 1 )) \
  && grep -qF "ActiveProcessorCount=4" "$T/stderr.log"; then
  ok "rts-N4-warning-single-line"
else
  bad "rts-N4-warning-single-line" "stderr was: $(cat "$T/stderr.log")"
fi

# 7b2. L3: -N08 is decimal 8, not octal (bare (( 08 )) is an invalid-octal
# arithmetic error that silently ignored the flag).
expect_argv "rts-N08-decimal" \
  "exec env BEAN_JAVA_OPTS=-XX:ActiveProcessorCount=8 cardano-bean run-node --network devnet --shelley-genesis db/bean/shelley-genesis.json --db-dir db/bean --listen 3001 --socket node.socket --peers 10.0.0.1:3001\\,10.0.0.2:3002 --target 10.0.0.1:3001:42 --producer --pool-keys db/bean/pool-keys/p0\\,db/bean/pool-keys/p1" \
  --config config.json --database-path db --topology topology.json --port 3001 \
  --socket-path node.socket --bulk-credentials-file "$T/bulk.json" \
  +RTS -N08 -RTS
if (( $(grep -cF "+RTS ... -RTS ignored" "$T/stderr.log") == 1 )) \
  && grep -qF "ActiveProcessorCount=8" "$T/stderr.log"; then
  ok "rts-N08-decimal-single-line"
else
  bad "rts-N08-decimal-single-line" "stderr was: $(cat "$T/stderr.log")"
fi

# 7c. bare -N means all cores: NO env prefix (same argv as an RTS-free run)
# and the single warning line says so.
expect_argv "rts-bare-N-all-cores" \
  "exec cardano-bean run-node --network devnet --shelley-genesis db/bean/shelley-genesis.json --db-dir db/bean --listen 3001 --socket node.socket --peers 10.0.0.1:3001\\,10.0.0.2:3002 --target 10.0.0.1:3001:42 --producer --pool-keys db/bean/pool-keys/p0\\,db/bean/pool-keys/p1" \
  --config config.json --database-path db --topology topology.json --port 3001 \
  --socket-path node.socket --bulk-credentials-file "$T/bulk.json" \
  +RTS -N -RTS
if (( $(grep -cF "+RTS ... -RTS ignored" "$T/stderr.log") == 1 )) \
  && grep -qF "bare -N (all cores" "$T/stderr.log"; then
  ok "rts-bare-N-warning-single-line"
else
  bad "rts-bare-N-warning-single-line" "stderr was: $(cat "$T/stderr.log")"
fi

# 7d. no -N at all: NO env prefix, and the single warning line says all cores.
expect_argv "rts-no-N-all-cores" \
  "exec cardano-bean run-node --network devnet --shelley-genesis db/bean/shelley-genesis.json --db-dir db/bean --listen 3001 --socket node.socket --peers 10.0.0.1:3001\\,10.0.0.2:3002 --target 10.0.0.1:3001:42 --producer --pool-keys db/bean/pool-keys/p0\\,db/bean/pool-keys/p1" \
  --config config.json --database-path db --topology topology.json --port 3001 \
  --socket-path node.socket --bulk-credentials-file "$T/bulk.json" \
  +RTS -I0 -A16m -RTS
if (( $(grep -cF "+RTS ... -RTS ignored" "$T/stderr.log") == 1 )) \
  && grep -qF "no -N given, so all cores" "$T/stderr.log"; then
  ok "rts-no-N-warning-single-line"
else
  bad "rts-no-N-warning-single-line" "stderr was: $(cat "$T/stderr.log")"
fi

# 7e. the REAL (non-dry-run) path exports BEAN_JAVA_OPTS into the bean
# process environment: a fake bean echoes it. Also pins that a pre-existing
# BEAN_JAVA_OPTS is preserved after the mapped flag, and that bare -N sets
# nothing.
cat >"$T/fake-bean-env.sh" <<'EOF'
#!/usr/bin/env bash
printf 'BEAN_JAVA_OPTS=%s\n' "${BEAN_JAVA_OPTS-}"
EOF
chmod +x "$T/fake-bean-env.sh"
env_rc=0
env_out="$(BEAN_BIN="$T/fake-bean-env.sh" BEAN_COMPAT_RUN_ID=t1 "$WRAP" \
  --config config.json --database-path "$T/env-db" --port 3001 \
  +RTS -N2 -I0 -RTS 2>"$T/env.err")" || env_rc=$?
if (( env_rc == 0 )) && [[ "$env_out" == "BEAN_JAVA_OPTS=-XX:ActiveProcessorCount=2" ]] \
  && (( $(grep -cF "+RTS ... -RTS ignored" "$T/env.err") == 1 )); then
  ok "rts-N2-reaches-bean-env"
else
  bad "rts-N2-reaches-bean-env" "exit=$env_rc out=$env_out stderr: $(cat "$T/env.err")"
fi
env_rc=0
env_out="$(BEAN_JAVA_OPTS=-Xmx1g BEAN_BIN="$T/fake-bean-env.sh" BEAN_COMPAT_RUN_ID=t1 "$WRAP" \
  --config config.json --database-path "$T/env-db-merge" --port 3001 \
  +RTS -N3 -RTS 2>"$T/env-merge.err")" || env_rc=$?
if (( env_rc == 0 )) && [[ "$env_out" == "BEAN_JAVA_OPTS=-XX:ActiveProcessorCount=3 -Xmx1g" ]]; then
  ok "rts-N3-merges-with-operator-BEAN_JAVA_OPTS"
else
  bad "rts-N3-merges-with-operator-BEAN_JAVA_OPTS" "exit=$env_rc out=$env_out stderr: $(cat "$T/env-merge.err")"
fi
env_rc=0
env_out="$(BEAN_JAVA_OPTS= BEAN_BIN="$T/fake-bean-env.sh" BEAN_COMPAT_RUN_ID=t1 "$WRAP" \
  --config config.json --database-path "$T/env-db-bare" --port 3001 \
  +RTS -N -RTS 2>"$T/env-bare.err")" || env_rc=$?
if (( env_rc == 0 )) && [[ "$env_out" == "BEAN_JAVA_OPTS=" ]] \
  && grep -qF "bare -N (all cores" "$T/env-bare.err"; then
  ok "rts-bare-N-sets-no-flag"
else
  bad "rts-bare-N-sets-no-flag" "exit=$env_rc out=$env_out stderr: $(cat "$T/env-bare.err")"
fi

# 7f. the tracer-socket flags map to the workbench stdout contract: the JSON
# trace lines go to fd 1 (BEAN_LOCLI_TRACE=stdout for the bean emitter), never
# a sidecar file; the human log stays on fd 2.
cat >"$T/fake-bean-trace.sh" <<'EOF'
#!/usr/bin/env bash
printf 'BEAN_LOCLI_TRACE=%s\n' "${BEAN_LOCLI_TRACE-}"
EOF
chmod +x "$T/fake-bean-trace.sh"
trace_out="$(BEAN_BIN="$T/fake-bean-trace.sh" BEAN_COMPAT_RUN_ID=t1 "$WRAP" \
  --config config.json --database-path "$T/trace-db" --port 3001 \
  --tracer-socket-path-accept /tmp/tracer.sock 2>"$T/trace.err")" || true
if [[ "$trace_out" == "BEAN_LOCLI_TRACE=stdout" ]] \
  && grep -qF "BEAN_LOCLI_TRACE=stdout" "$T/trace.err"; then
  ok "tracer-socket-maps-to-stdout-sink"
else
  bad "tracer-socket-maps-to-stdout-sink" "out=$trace_out stderr: $(cat "$T/trace.err")"
fi

# 8-12. clean rejects (exit 2)
expect_reject "unknown-flag" "unknown flag: --bogus-xyz" \
  --config config.json --database-path db --bogus-xyz 1
expect_reject "byron-key" "bean has no Byron era" \
  --config config.json --database-path db --byron-signing-key ../genesis/pools-keys/pool1/kes.skey
expect_reject "deprecated-signing-key" "bean has no Byron era" \
  --config config.json --database-path db --signing-key ../genesis/pools-keys/pool1/kes.skey
expect_reject "missing-config" "--config is required" --database-path db
expect_reject "incomplete-triple" "producer triple incomplete" \
  --config config.json --database-path db --shelley-kes-key ../genesis/pools-keys/pool1/kes.skey

# 13. deterministic --listen: same db path -> same port, in range, no --port
a="$(BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=aa "$WRAP" --config config.json --database-path db 2>/dev/null)" || true
b="$(BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=bb "$WRAP" --config config.json --database-path db 2>/dev/null)" || true
pa="$(printf '%s' "$a" | grep -o -- '--listen [0-9]*' | cut -d' ' -f2 || true)"
pb="$(printf '%s' "$b" | grep -o -- '--listen [0-9]*' | cut -d' ' -f2 || true)"
if [[ -n "$pa" && "$pa" == "$pb" ]] && (( pa >= 30001 && pa <= 50000 )); then
  ok "deterministic-listen ($pa)"
else
  bad "deterministic-listen" "run1=$pa run2=$pb (want equal, 30001..50000)"
fi

# 14. genesis siblings staged under FIXED names
if cmp -s "$T/wb/genesis/genesis.shelley.json" "db/bean/shelley-genesis.json" \
  && cmp -s "$T/wb/genesis/genesis.conway.json" "db/bean/conway-genesis.json"; then
  ok "genesis-siblings"
else
  bad "genesis-siblings" "staged genesis files missing or mismatched"
fi

# 15. --non-producing-node drops producer keys
out=""; BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" --config config.json --database-path db --port 3001 \
  --shelley-kes-key ../genesis/pools-keys/pool1/kes.skey \
  --shelley-vrf-key ../genesis/pools-keys/pool1/vrf.skey \
  --shelley-operational-certificate ../genesis/pools-keys/pool1/opcert.cert \
  --non-producing-node >"$T/np.out" 2>/dev/null || true
out="$(cat "$T/np.out")"
if [[ -n "$out" && "$out" != *"--producer"* ]]; then ok "non-producing-relay"; else bad "non-producing-relay" "$out"; fi

# 15b. --non-producing-node with keys on a PEERED net: the keys are dropped by
# the flag, so the mapping is keyless peered and refused with the specific
# message (not the generic relay message).
expect_reject "non-producing-peered-refused (keys dropped by flag)" \
  "drops pool keys" \
  --config config.json --database-path db --topology topology.json --port 3001 \
  --shelley-kes-key ../genesis/pools-keys/pool1/kes.skey \
  --shelley-vrf-key ../genesis/pools-keys/pool1/vrf.skey \
  --shelley-operational-certificate ../genesis/pools-keys/pool1/opcert.cert \
  --non-producing-node

# 16. era mismatch exits 2: a pre-Conway genesis (major 2 -> Shelley) is
# refused, and a fork schedule with post-epoch-0 entries is refused even
# when no Byron file is present (the boot models no hard-fork transitions).
mkdir -p "$T/era/genesis"
python3 - "$T" <<'EOF'
import json, sys
t = sys.argv[1]
g = json.load(open(t + "/wb/genesis/genesis.shelley.json"))
g.setdefault("protocolParams", {})["protocolVersion"] = {"major": 2, "minor": 0}
json.dump(g, open(t + "/era/genesis/shelley-genesis.json", "w"))
json.dump({"ShelleyGenesisFile": "genesis/shelley-genesis.json"},
          open(t + "/era/config.json", "w"))
g10 = json.load(open(t + "/wb/genesis/genesis.shelley.json"))
g10.setdefault("protocolParams", {})["protocolVersion"] = {"major": 10, "minor": 0}
import os
os.makedirs(t + "/era10/genesis", exist_ok=True)
json.dump(g10, open(t + "/era10/genesis/shelley-genesis.json", "w"))
json.dump({"ShelleyGenesisFile": "genesis/shelley-genesis.json",
           "TestShelleyHardForkAtEpoch": 5, "TestAllegraHardForkAtEpoch": 0,
           "TestMaryHardForkAtEpoch": 0, "TestAlonzoHardForkAtEpoch": 0,
           "TestBabbageHardForkAtEpoch": 0, "TestConwayHardForkAtEpoch": 0},
          open(t + "/era10/config.json", "w"))
EOF
expect_reject "era-mismatch-shelley" "boots Conway/Dijkstra-born chains only" \
  --config "$T/era/config.json" --database-path "$T/era/db" --port 3001
expect_reject "fork-schedule-nonzero-no-byron" "born at epoch 0 only" \
  --config "$T/era10/config.json" --database-path "$T/era10/db" --port 3001

# 17. DijkstraGenesisFile is read from --config and staged under the bean
# fixed name; a Dijkstra genesis passes --leios. A dangling pointer fails.
mkdir -p "$T/dij/genesis"
python3 - "$T" <<'EOF'
import json, sys
t = sys.argv[1]
g = json.load(open(t + "/wb/genesis/genesis.shelley.json"))
g.setdefault("protocolParams", {})["protocolVersion"] = {"major": 12, "minor": 0}
json.dump(g, open(t + "/dij/genesis/shelley-genesis.json", "w"))
# The dijkstra document lives OUTSIDE the shelley genesis dir on purpose: only
# the --config DijkstraGenesisFile pointer finds it (no sibling fallback).
# The workbench always declares the alonzo + conway geneses too (cardano-node
# requires the files), so the fixture does as well: a fork-scheduled boot
# stages them.
json.dump({"dijkstra": True}, open(t + "/dij/dijkstra-d48912.json", "w"))
json.dump({"lovelacePerUTxOWord": 4310}, open(t + "/dij/genesis/genesis.alonzo.json", "w"))
json.dump({"govActionLifetime": 3}, open(t + "/dij/genesis/genesis.conway.json", "w"))
json.dump({"ShelleyGenesisFile": "genesis/shelley-genesis.json",
           "AlonzoGenesisFile": "genesis/genesis.alonzo.json",
           "ConwayGenesisFile": "genesis/genesis.conway.json",
           "DijkstraGenesisFile": "dijkstra-d48912.json",
           "TestShelleyHardForkAtEpoch": 0, "TestAllegraHardForkAtEpoch": 0,
           "TestMaryHardForkAtEpoch": 0, "TestAlonzoHardForkAtEpoch": 0,
           "TestBabbageHardForkAtEpoch": 0, "TestConwayHardForkAtEpoch": 0,
           "TestDijkstraHardForkAtEpoch": 0},
          open(t + "/dij/config.json", "w"))
json.dump({"ShelleyGenesisFile": "genesis/shelley-genesis.json",
           "DijkstraGenesisFile": "genesis/missing-dijkstra.json"},
          open(t + "/dij/config-dangling.json", "w"))
EOF
dij_out="$(BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" --config "$T/dij/config.json" \
  --database-path "$T/dij/db" --port 3001 2>"$T/stderr.log")" || dij_rc=$?
dij_rc="${dij_rc-0}"
if (( dij_rc == 0 )) && [[ "$dij_out" == *"--leios"* ]] \
  && cmp -s "$T/dij/dijkstra-d48912.json" "$T/dij/db/bean/dijkstra-genesis.json" \
  && cmp -s "$T/dij/genesis/genesis.alonzo.json" "$T/dij/db/bean/alonzo-genesis.json" \
  && cmp -s "$T/dij/genesis/genesis.conway.json" "$T/dij/db/bean/conway-genesis.json"; then
  ok "dijkstra-staged-fixed-name (+ --leios, +alonzo/conway/config)"
else
  bad "dijkstra-staged-fixed-name (+ --leios)" "exit=$dij_rc out=$dij_out"
fi
staged_config_matches "dijkstra-staged-config-rebased" "$T/dij/config.json" "$T/dij/db/bean/config.json"
expect_reject "dijkstra-dangling-pointer" "DijkstraGenesisFile not found" \
  --config "$T/dij/config-dangling.json" --database-path "$T/dij/db2" --port 3001

# 17b. rc-2026w49 interop (w49devnet run 20261204-194520): a Dijkstra-born
# chain speaks the cardano-node Leios wire (--leios-wire demo; the bare
# --leios default cip opened no Leios protocol to the cardano-nodes and tore
# down their inbound links), a producer forges EBs and votes (--leios-produce),
# and --shelley-bls-key is staged as leios-bls.skey beside the triple.
PK="$T/wb/genesis/pools-keys/pool1"
python3 - "$T" <<'EOF_BLS'
import json, sys
t = sys.argv[1]
env = {"type": "BlsSigningKey_bls12-381-BLS-Signature-Minimal-Signature-Size",
       "description": "BLS12-381 signing key", "cborHex": "5820" + "11" * 32}
json.dump(env, open(t + "/bls.skey", "w"))
json.dump([env], open(t + "/bls-array1.skey", "w"))
json.dump([env, env], open(t + "/bls-array2.skey", "w"))
json.dump({"no": "envelope"}, open(t + "/bls-garbage.skey", "w"))
EOF_BLS
w49_rc=0
w49_out="$(BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" --config "$T/dij/config.json" \
  --database-path "$T/dij/w49db" --port 3001 \
  --shelley-kes-key "$PK/kes.skey" --shelley-vrf-key "$PK/vrf.skey" \
  --shelley-operational-certificate "$PK/opcert.cert" \
  --shelley-bls-key "$T/bls.skey" 2>"$T/stderr.log")" || w49_rc=$?
w49_mode="$(python3 -c 'import os,sys; print(oct(os.stat(sys.argv[1]).st_mode & 0o777)[2:])' \
  "$T/dij/w49db/bean/pool-keys/p0/leios-bls.skey" 2>/dev/null || true)"
if (( w49_rc == 0 )) && [[ "$w49_out" == *"--leios --leios-wire demo --leios-produce"* ]] \
  && python3 -c 'import json,sys; sys.exit(json.load(open(sys.argv[1])) != json.load(open(sys.argv[2])))' \
       "$T/bls.skey" "$T/dij/w49db/bean/pool-keys/p0/leios-bls.skey" \
  && [[ "$w49_mode" == "600" ]]; then
  ok "w49-dijkstra-producer-demo-wire-votes (+ leios-bls.skey staged 0600)"
else
  bad "w49-dijkstra-producer-demo-wire-votes" "exit=$w49_rc mode=$w49_mode out=$w49_out err=$(cat "$T/stderr.log")"
fi
# A one-element JSON array (upstream's multi-key file form) stages its envelope.
w49a_rc=0
BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" --config "$T/dij/config.json" \
  --database-path "$T/dij/w49a" --port 3001 \
  --shelley-kes-key "$PK/kes.skey" --shelley-vrf-key "$PK/vrf.skey" \
  --shelley-operational-certificate "$PK/opcert.cert" \
  --shelley-bls-key "$T/bls-array1.skey" >/dev/null 2>"$T/stderr.log" || w49a_rc=$?
if (( w49a_rc == 0 )) \
  && python3 -c 'import json,sys; sys.exit(json.load(open(sys.argv[1])) != json.load(open(sys.argv[2])))' \
       "$T/bls.skey" "$T/dij/w49a/bean/pool-keys/p0/leios-bls.skey"; then
  ok "w49-bls-key-array-of-one-staged"
else
  bad "w49-bls-key-array-of-one-staged" "exit=$w49a_rc err=$(cat "$T/stderr.log")"
fi
# Regression: a rerun WITHOUT the flag must not keep the previous run's key
# (the pool would vote with a key the operator no longer passes).
w49s_rc=0
w49s_out="$(BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" --config "$T/dij/config.json" \
  --database-path "$T/dij/w49db" --port 3001 \
  --shelley-kes-key "$PK/kes.skey" --shelley-vrf-key "$PK/vrf.skey" \
  --shelley-operational-certificate "$PK/opcert.cert" 2>"$T/stderr.log")" || w49s_rc=$?
if (( w49s_rc == 0 )) && [[ "$w49s_out" == *"--leios-produce"* ]] \
  && [[ ! -e "$T/dij/w49db/bean/pool-keys/p0/leios-bls.skey" ]]; then
  ok "w49-stale-bls-key-removed-without-flag (non-voting producer)"
else
  bad "w49-stale-bls-key-removed-without-flag" "exit=$w49s_rc out=$w49s_out"
fi
# A keyless (peerless) Dijkstra node speaks the demo wire but produces nothing.
w49k_rc=0
w49k_out="$(BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" --config "$T/dij/config.json" \
  --database-path "$T/dij/w49k" --port 3001 2>"$T/stderr.log")" || w49k_rc=$?
if (( w49k_rc == 0 )) && [[ "$w49k_out" == *"--leios --leios-wire demo"* ]] \
  && [[ "$w49k_out" != *"--leios-produce"* ]]; then
  ok "w49-keyless-demo-wire-no-produce"
else
  bad "w49-keyless-demo-wire-no-produce" "exit=$w49k_rc out=$w49k_out"
fi
# BEAN_COMPAT_LEIOS_WIRE overrides (cip for a bean-only net); garbage refuses.
w49c_rc=0
w49c_out="$(BEAN_COMPAT_LEIOS_WIRE=cip BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" \
  --config "$T/dij/config.json" --database-path "$T/dij/w49c" --port 3001 2>"$T/stderr.log")" || w49c_rc=$?
if (( w49c_rc == 0 )) && [[ "$w49c_out" == *"--leios --leios-wire cip"* ]]; then
  ok "w49-leios-wire-override-cip"
else
  bad "w49-leios-wire-override-cip" "exit=$w49c_rc out=$w49c_out"
fi
w49g_err="$(BEAN_COMPAT_LEIOS_WIRE=w42 BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" \
  --config "$T/dij/config.json" --database-path "$T/dij/w49g" --port 3001 2>&1 >/dev/null)" && w49g_rc=0 || w49g_rc=$?
if (( w49g_rc == 2 )) && [[ "$w49g_err" == *"BEAN_COMPAT_LEIOS_WIRE must be demo, cip or none"* ]]; then
  ok "w49-leios-wire-override-garbage-refused"
else
  bad "w49-leios-wire-override-garbage-refused" "exit=$w49g_rc err=$w49g_err"
fi
expect_reject "w49-bls-key-two-keys-refused" "not one BLS text envelope" \
  --config "$T/dij/config.json" --database-path "$T/dij/w49r2" --port 3001 \
  --shelley-kes-key "$PK/kes.skey" --shelley-vrf-key "$PK/vrf.skey" \
  --shelley-operational-certificate "$PK/opcert.cert" --shelley-bls-key "$T/bls-array2.skey"
expect_reject "w49-bls-key-garbage-refused" "not one BLS text envelope" \
  --config "$T/dij/config.json" --database-path "$T/dij/w49r3" --port 3001 \
  --shelley-kes-key "$PK/kes.skey" --shelley-vrf-key "$PK/vrf.skey" \
  --shelley-operational-certificate "$PK/opcert.cert" --shelley-bls-key "$T/bls-garbage.skey"
expect_reject "w49-bls-key-missing-refused" "--shelley-bls-key not found" \
  --config "$T/dij/config.json" --database-path "$T/dij/w49r4" --port 3001 \
  --shelley-kes-key "$PK/kes.skey" --shelley-vrf-key "$PK/vrf.skey" \
  --shelley-operational-certificate "$PK/opcert.cert" --shelley-bls-key "$T/nope.skey"
# Bulk credentials take the BLS key as an optional fourth entry (upstream).
python3 - "$T" "$PK" <<'EOF_BULK'
import json, sys
t, pk = sys.argv[1], sys.argv[2]
env = json.load(open(t + "/bls.skey"))
k = {"type": "x", "description": "", "cborHex": "00"}
json.dump([[k, k, k, env], [k, k, k]], open(t + "/bulk-bls.json", "w"))
json.dump([[k, k, k, [env, env]]], open(t + "/bulk-bls2.json", "w"))
EOF_BULK
w49b_rc=0
BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" --config "$T/dij/config.json" \
  --database-path "$T/dij/w49b" --port 3001 --bulk-credentials-file "$T/bulk-bls.json" \
  >"$T/w49b.out" 2>"$T/stderr.log" || w49b_rc=$?
if (( w49b_rc == 0 )) && [[ "$(cat "$T/w49b.out")" == *"--leios-produce"* ]] \
  && python3 -c 'import json,sys; sys.exit(json.load(open(sys.argv[1])) != json.load(open(sys.argv[2])))' \
       "$T/bls.skey" "$T/dij/w49b/bean/pool-keys/p0/leios-bls.skey" \
  && [[ ! -e "$T/dij/w49b/bean/pool-keys/p1/leios-bls.skey" ]]; then
  ok "w49-bulk-fourth-entry-bls-staged"
else
  bad "w49-bulk-fourth-entry-bls-staged" "exit=$w49b_rc out=$(cat "$T/w49b.out") err=$(cat "$T/stderr.log")"
fi
expect_reject "w49-bulk-two-bls-keys-refused" "bean votes with exactly one key per pool" \
  --config "$T/dij/config.json" --database-path "$T/dij/w49b2" --port 3001 \
  --bulk-credentials-file "$T/bulk-bls2.json"

# 18. the run manifest is valid JSON and records BEAN_COMPAT_RUN_ID (env,
# never heredoc interpolation).
BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=manifest-probe "$WRAP" \
  --config config.json --database-path "$T/manifest-db" --port 3001 \
  >/dev/null 2>&1 || true
if python3 - "$T/manifest-db/bean/manifest.json" <<'EOF'
import json, sys
m = json.load(open(sys.argv[1]))
assert m.get("runId") == "manifest-probe", m
assert m.get("magic") == "42", m
assert m.get("birthEra") == "", m
assert m.get("forkScheduleTriggers") == "0", m
EOF
then
  ok "manifest-runId (env-passed, valid JSON)"
else
  bad "manifest-runId (env-passed, valid JSON)" "manifest missing or runId wrong"
fi

# 19. split-db refusal inspects the immutable path itself (not <path>/immutable).
mkdir -p "$T/split/imm" "$T/split/vol" "$T/split2/imm" "$T/split2/vol"
printf 'chunk' >"$T/split/imm/00000.chunk"
expect_reject "split-db-immutable-inspected" "holds a cardano-node chain store" \
  --config config.json --immutable-database-path "$T/split/imm" \
  --volatile-database-path "$T/split/vol" --port 3001
if BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" --config config.json \
  --immutable-database-path "$T/split2/imm" --volatile-database-path "$T/split2/vol" \
  --port 3001 >"$T/split2.out" 2>"$T/stderr.log"; then
  if grep -q "unified store rooted at the immutable path" "$T/stderr.log"; then
    ok "split-db-fresh-accepted"
  else
    bad "split-db-fresh-accepted" "unified-store warning missing: $(cat "$T/stderr.log")"
  fi
else
  bad "split-db-fresh-accepted" "fresh split paths refused"
fi

# 20-22. supervised-path lifecycle with the committed fake cardano-cli
# fixture (live bean replaced by tiny fakes; tip poll 1 s).
mkdir -p "$T/fakes"
ln -sf "$(dirname "$WRAP")/fake-cardano-cli.sh" "$T/fakes/cardano-cli"
# Fake beans sleep in the background and wait, so a trapped SIGTERM runs
# promptly: with a foreground `sleep`, bash defers the trap until sleep
# exits and the bean would outlive the wrapper (stray process, late marker).
cat >"$T/fake-bean-fire.sh" <<'EOF'
#!/usr/bin/env bash
sleep 15 & SLEEP_PID=$!
trap 'kill "$SLEEP_PID" 2>/dev/null; exit 143' TERM
wait "$SLEEP_PID"
exit 7
EOF
cat >"$T/fake-bean-term.sh" <<'EOF'
#!/usr/bin/env bash
sleep 15 & SLEEP_PID=$!
trap 'touch "$MARKER"; kill "$SLEEP_PID" 2>/dev/null; exit 143' TERM
touch "$ARMED"
wait "$SLEEP_PID"
EOF
cat >"$T/fake-bean-nap.sh" <<'EOF'
#!/usr/bin/env bash
sleep 4
EOF
chmod +x "$T/fake-bean-fire.sh" "$T/fake-bean-term.sh" "$T/fake-bean-nap.sh"

# await_armed <file>: wait (up to 15 s) until the fake bean has armed its TERM
# trap. A fixed `sleep 1` after the manifest flaked under host load: a TERM in
# the gap killed the un-trapped fake bean and the shim exited early.
await_armed() {
  local _j
  for _j in $(seq 1 150); do [[ -f "$1" ]] && return 0; sleep 0.1; done
  return 1
}

# 20. the tip watcher firing the stop exits 0, not 143 (bean dies of SIGTERM).
rc20=0
FAKE_TIP_SLOT=100 BEAN_BIN="$T/fake-bean-fire.sh" PATH="$T/fakes:$PATH" \
  BEAN_COMPAT_TIP_POLL_SECONDS=1 \
  "$WRAP" --config config.json --database-path "$T/watch-db" --port 3001 \
  --shutdown-on-slot-synced 50 >"$T/watch.out" 2>"$T/watch.err" || rc20=$?
if (( rc20 == 0 )); then ok "tip-watcher-exit-0"; else bad "tip-watcher-exit-0" "exit=$rc20 (want 0)"; fi

# 21. an outer SIGTERM is forwarded to bean; the wrapper exits 143.
export MARKER="$T/bean-got-term"
rm -f "$MARKER"
FAKE_TIP_SLOT=0 BEAN_BIN="$T/fake-bean-term.sh" PATH="$T/fakes:$PATH" \
  BEAN_COMPAT_TIP_POLL_SECONDS=1 MARKER="$MARKER" ARMED="$T/armed-21" \
  "$WRAP" --config config.json --database-path "$T/sig-db" --port 3001 \
  --shutdown-on-block-synced 999999 >"$T/sig.out" 2>"$T/sig.err" &
WPID=$!
# Wait for the wrapper to reach launch (the manifest is written just before
# bean starts), then until the fake bean reports its SIGTERM trap armed
# (await_armed; a fixed sleep flaked under load).
launched=0
for _i in $(seq 1 150); do
  if [[ -f "$T/sig-db/bean/manifest.json" ]]; then launched=1; break; fi
  kill -0 "$WPID" 2>/dev/null || break
  sleep 0.1
done
(( ! launched )) || await_armed "$T/armed-21" || launched=0
if (( launched )) && kill -0 "$WPID" 2>/dev/null; then kill -TERM "$WPID" || true; fi
if (( ! launched )); then bad "sigterm-forwarded" "wrapper never reached launch"; fi
rc21=0; wait "$WPID" || rc21=$?
kill -TERM "$WPID" 2>/dev/null || true
if [[ -f "$MARKER" ]]; then ok "sigterm-forwarded"; else bad "sigterm-forwarded" "bean never saw SIGTERM"; fi
if (( rc21 == 143 )); then ok "sigterm-wrapper-143"; else bad "sigterm-wrapper-143" "exit=$rc21 (want 143)"; fi
unset MARKER

# 21a. external TERM waits for a slow-shutting-down bean: the trapped wait(1)
# used to return 143 at once, so the shim exited before bean finished (B1).
# The shim must outlive bean (bean's stop marker exists by the time the shim
# exits, after ~3 s) and still exit 143. Watcher-fired stops stay 0 (case 20
# pins that side).
cat >"$T/fake-bean-slow.sh" <<'EOF'
#!/usr/bin/env bash
trap 'sleep 3; kill "$SLEEP_PID" 2>/dev/null; touch "$DONE"; exit 143' TERM
touch "$ARMED"
sleep 15 & SLEEP_PID=$!
wait "$SLEEP_PID"
EOF
chmod +x "$T/fake-bean-slow.sh"
export DONE="$T/bean-stopped"
rm -f "$DONE"
FAKE_TIP_SLOT=0 BEAN_BIN="$T/fake-bean-slow.sh" PATH="$T/fakes:$PATH" \
  BEAN_COMPAT_TIP_POLL_SECONDS=1 DONE="$DONE" ARMED="$T/armed-21a" \
  "$WRAP" --config config.json --database-path "$T/slow-db" --port 3001 \
  --shutdown-on-block-synced 999999 >"$T/slow.out" 2>"$T/slow.err" &
SPID=$!
launched=0
for _i in $(seq 1 150); do
  if [[ -f "$T/slow-db/bean/manifest.json" ]]; then launched=1; break; fi
  kill -0 "$SPID" 2>/dev/null || break
  sleep 0.1
done
(( ! launched )) || await_armed "$T/armed-21a" || launched=0
if (( launched )) && kill -0 "$SPID" 2>/dev/null; then kill -TERM "$SPID" || true; fi
if (( ! launched )); then bad "slow-term-shim-outlives-bean" "wrapper never reached launch"; fi
rc21b=0; START="$SECONDS"; wait "$SPID" || rc21b=$?
ELAPSED=$((SECONDS - START))
kill -TERM "$SPID" 2>/dev/null || true
if [[ -f "$DONE" ]] && (( ELAPSED >= 2 )); then
  ok "slow-term-shim-outlives-bean (bean stopped first, shim waited ${ELAPSED}s)"
else
  bad "slow-term-shim-outlives-bean" "shim exited rc=$rc21b before slow bean stopped (elapsed ${ELAPSED}s)"
fi
if (( rc21b == 143 )); then ok "slow-term-wrapper-143"; else bad "slow-term-wrapper-143" "exit=$rc21b (want 143)"; fi
unset DONE

# 21b. bean ignores SIGTERM: the trap records the TERM request, the bean keeps
# sleeping past the grace period, and the shim escalates to SIGKILL. Wrapper
# exits 137 (killed), not 143; the GOTTERM marker proves bean saw the TERM
# and ignored it (nothing deadlocks a benchmark slot). The unreachable block
# target keeps the wrapper supervised: without any --shutdown-* flag the
# launch execs the bean directly and no shim exists to escalate.
cat >"$T/fake-bean-deaf.sh" <<'EOF'
#!/usr/bin/env bash
# A trapped TERM interrupts wait(1) at once, so a bare `wait` would exit the
# bean right away and the shim would never reach its KILL escalation. Re-wait
# until the sleeper is gone: the bean genuinely keeps sleeping past the grace
# period, which is the oracle this case pins.
trap 'touch "$GOTTERM"' TERM
touch "$ARMED"
sleep 30 & SLEEP_PID=$!
while kill -0 "$SLEEP_PID" 2>/dev/null; do wait "$SLEEP_PID" || true; done
EOF
chmod +x "$T/fake-bean-deaf.sh"
export GOTTERM="$T/bean-got-term"
rm -f "$GOTTERM"
FAKE_TIP_SLOT=0 BEAN_BIN="$T/fake-bean-deaf.sh" PATH="$T/fakes:$PATH" \
  BEAN_COMPAT_TERM_GRACE_SECONDS=4 BEAN_COMPAT_TIP_POLL_SECONDS=1 GOTTERM="$GOTTERM" \
  ARMED="$T/armed-21c" \
  "$WRAP" --config config.json --database-path "$T/deaf-db" --port 3001 \
  --shutdown-on-block-synced 999999 >"$T/deaf.out" 2>"$T/deaf.err" &
DSPID=$!
dlaunched=0
for _i in $(seq 1 150); do
  if [[ -f "$T/deaf-db/bean/manifest.json" ]]; then dlaunched=1; break; fi
  kill -0 "$DSPID" 2>/dev/null || break
  sleep 0.1
done
# The manifest proves the wrapper reached launch, not that the bean armed its
# TERM trap yet (same arming delay as case 21): without it a TERM in the gap
# kills the un-trapped bean and the escalation path is never exercised.
(( ! dlaunched )) || await_armed "$T/armed-21c" || dlaunched=0
if (( dlaunched )) && kill -0 "$DSPID" 2>/dev/null; then kill -TERM "$DSPID" || true; fi
if (( ! dlaunched )); then bad "term-grace-kill-escalation" "wrapper never reached launch"; fi
rc21c=0; START=$SECONDS; wait "$DSPID" || rc21c=$?
DELAPSED=$((SECONDS - START))
kill -TERM "$DSPID" 2>/dev/null || true
if (( rc21c == 137 )) && [[ -f "$GOTTERM" ]] && (( DELAPSED >= 3 )) && (( DELAPSED < 30 )); then
  ok "term-grace-kill-escalation (ignored TERM -> KILL, exit 137 in ${DELAPSED}s)"
else
  bad "term-grace-kill-escalation" "exit=$rc21c (want 137), gotterm=$([ -f "$GOTTERM" ] && echo yes || echo no), elapsed=${DELAPSED}s"
fi
unset GOTTERM

# 22. consecutive tip failures warn (Dijkstra silent-fail hint), then the
# wrapper still reports the bean's own exit.
rc22=0
FAKE_TIP_FAIL=1 BEAN_COMPAT_TIP_FAIL_WARN=2 BEAN_COMPAT_TIP_POLL_SECONDS=1 \
  BEAN_BIN="$T/fake-bean-nap.sh" PATH="$T/fakes:$PATH" \
  "$WRAP" --config config.json --database-path "$T/tipfail-db" --port 3001 \
  --shutdown-on-slot-synced 50 >"$T/tipfail.out" 2>"$T/tipfail.err" || rc22=$?
if (( rc22 == 0 )) && grep -q "times consecutively" "$T/tipfail.err" \
  && grep -q "bean-wallet" "$T/tipfail.err"; then
  ok "tip-fail-warning"
else
  bad "tip-fail-warning" "exit=$rc22 stderr: $(cat "$T/tipfail.err")"
fi

# 22b. --shutdown-ipc fires on fd EOF and the wrapper exits 0. A regular file
# at EOF makes read(1) fail at once (no fifo self-deadlock: the watcher
# subshell would inherit a fifo's write end and block forever), which
# exercises the watcher-fire path and the watcher-fired-exit-0 mapping with
# the fake bean dying of the watcher's SIGTERM.
: >"$T/ipc-eof"
exec {IPCF}<"$T/ipc-eof"
FAKE_TIP_SLOT=0 BEAN_BIN="$T/fake-bean-fire.sh" PATH="$T/fakes:$PATH" \
  BEAN_COMPAT_TIP_POLL_SECONDS=1 \
  "$WRAP" --config config.json --database-path "$T/ipc-db" --port 3001 \
  --shutdown-ipc "$IPCF" >"$T/ipc.out" 2>"$T/ipc.err" &
IPCPID=$!
launched=0
for _i in $(seq 1 150); do
  if [[ -f "$T/ipc-db/bean/manifest.json" ]]; then launched=1; break; fi
  kill -0 "$IPCPID" 2>/dev/null || break
  sleep 0.1
done
rc25=0; wait "$IPCPID" || rc25=$?
# NB: plain `exec {IPCF}<&- 2>/dev/null` would permanently redirect THIS
# shell's stderr to /dev/null (bare exec applies redirections persistently).
# Subshell contains it.
exec {IPCF}<&-
if (( ! launched )); then bad "ipc-watcher-exit-0" "wrapper never reached launch"; fi
if (( rc25 == 0 )); then ok "ipc-watcher-exit-0"; else bad "ipc-watcher-exit-0" "exit=$rc25 (want 0)"; fi

# 23. resolve semantics (moved from wb-boot-contract-test.sh section F):
# the shim ALWAYS emits --target with an EXPLICIT magic — host:port:magic
# for seeded producer shapes, the peerless:<magic> form (w-peerless) with no
# --peers — so no emitted argv boots into NetworkTarget.resolve's
# unknown-network throw (resolve knows only preview/preprod/mainnet/leios;
# a bare devnet label without targetSpec throws). Asserted across the keyed
# producer and peerless shapes: every argv carries --target with the
# genesis magic (42) somewhere in the target token. The keyless relay shape
# is refused up front (pure relay needs cardano-node, test 1).
for shape_args in \
  "producer|--config config.json --database-path db --topology topology.json --port 3001 --shelley-kes-key ../genesis/pools-keys/pool1/kes.skey --shelley-vrf-key ../genesis/pools-keys/pool1/vrf.skey --shelley-operational-certificate ../genesis/pools-keys/pool1/opcert.cert" \
  "peerless|--config config.json --database-path db --port 3001"; do
  shape="${shape_args%%|*}"; argv_args="${shape_args#*|}"
  # shellcheck disable=SC2086
  out=""; BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" $argv_args >"$T/resolve.out" 2>/dev/null || true
  out="$(cat "$T/resolve.out")"
  if [[ "$out" == *"--target "*":42"* ]]; then ok "resolve-semantics-$shape (--target with explicit magic 42)"; else bad "resolve-semantics-$shape (--target with explicit magic 42)" "$out"; fi
done
# The seeded keyed producer must emit the exact first-peer target.
if BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" --config config.json --database-path db --topology topology.json --port 3001 --shelley-kes-key ../genesis/pools-keys/pool1/kes.skey --shelley-vrf-key ../genesis/pools-keys/pool1/vrf.skey --shelley-operational-certificate ../genesis/pools-keys/pool1/opcert.cert >"$T/resolve-producer.out" 2>/dev/null; then
  out="$(cat "$T/resolve-producer.out")"
else
  out="WRAPPER-FAILED"
fi
if [[ "$out" == *"--target 10.0.0.1:3001:42 "* || "$out" == *"--target 10.0.0.1:3001:42" ]]; then ok "resolve-semantics-producer-exact-target"; else bad "resolve-semantics-producer-exact-target" "$out"; fi
expect_reject "resolve-semantics-relay-refused (keyless peered)" \
  "cannot follow as a pure relay" \
  --config config.json --database-path db --topology topology.json --port 3001 --socket-path node.socket

# 24. ONE translator: always-P2P merge + fail-closed malformed policy, pinned
# in BOTH entry points on the shared topology-mixed.json fixture. The
# translator-owned fragments (--peers CSV, --target first:magic) must be
# identical from both entry points; the surrounding argv differs by
# construction (per-run staging roots live in different places).
BWRAP="$(cd "$(dirname "$WRAP")" && pwd)/../bean-bwrap.sh"
MIXED_PEERS="10.0.0.1:3001,10.0.0.2:3002,10.0.0.3:3003,10.0.0.4:3004"
expect_argv "p2p-merge-mixed (keyed producer: merged peers + keys)" \
  "exec cardano-bean run-node --network devnet --shelley-genesis db/bean/shelley-genesis.json --db-dir db/bean --listen 3001 --socket db/bean/node.socket --peers 10.0.0.1:3001\\,10.0.0.2:3002\\,10.0.0.3:3003\\,10.0.0.4:3004 --target 10.0.0.1:3001:42 --producer --pool-keys db/bean/pool-keys/p0\\,db/bean/pool-keys/p1" \
  --config config.json --database-path db --topology topology-mixed.json --port 3001 \
  --bulk-credentials-file "$T/bulk.json"
expect_reject "malformed-producer" "lacks addr/port" \
  --config config.json --database-path db --topology topology-bad-producer.json --port 3001
expect_reject "malformed-p2p" "lacks address/port" \
  --config config.json --database-path db --topology topology-bad-p2p.json --port 3001

# bean-bwrap.sh on the same shared fixture (relay node dir: genesis but no
# keys dir; the malformed cases override the topology so the node dir itself
# stays untouched).
NODEMIX="$T/wb/nodemix"
mkdir -p "$NODEMIX/genesis"
cp "$T/wb/genesis/genesis.shelley.json" "$NODEMIX/genesis/shelley-genesis.json"
cp "$T/wb/genesis/genesis.conway.json" "$NODEMIX/genesis/conway-genesis.json"
cp "$NODE0/topology-mixed.json" "$NODEMIX/topology.json"
# Keyed producer dir for the cross-entry identity pins: the shim refuses
# keyless peered mappings, so identity is pinned on translator-owned
# fragments (--peers/--target) of the same keyed shape on both sides.
NODEMIXK="$T/wb/nodemixk"
mkdir -p "$NODEMIXK/genesis" "$NODEMIXK/keys/pool1"
cp "$T/wb/genesis/genesis.shelley.json" "$NODEMIXK/genesis/shelley-genesis.json"
cp "$T/wb/genesis/genesis.conway.json" "$NODEMIXK/genesis/conway-genesis.json"
cp "$NODE0/topology-mixed.json" "$NODEMIXK/topology.json"
cp "$T/wb/genesis/pools-keys/pool1/kes.skey" \
  "$T/wb/genesis/pools-keys/pool1/vrf.skey" \
  "$T/wb/genesis/pools-keys/pool1/opcert.cert" "$NODEMIXK/keys/pool1/"

# bwrap_field <flag> <node-dir> [extra-bwrap-args...]: print the value word
# following <flag> in the bwrap argv (empty when the flag is absent).
bwrap_field() {
  local flag="$1" dir="$2"; shift 2
  "$BWRAP" --node-dir "$dir" --db-dir "$T/bwrap-db" --socket "$T/bwrap.socket" \
    --network devnet --magic 42 --listen 3001 --metrics-port 3101 "$@" 2>/dev/null \
    | awk -v f="$flag" '$0 == f {getline; print; exit}'
}

# expect_bwrap_reject <name> <want-stderr-fragment> <node-dir> [extra...]:
# bwrap must exit 2 with the fragment on stderr.
expect_bwrap_reject() {
  local name="$1" want="$2" dir="$3"; shift 3
  local err rc=0
  err="$("$BWRAP" --node-dir "$dir" --db-dir "$T/bwrap-db" --socket "$T/bwrap.socket" \
    --network devnet --magic 42 --listen 3001 --metrics-port 3101 "$@" 2>&1 >/dev/null)" || rc=$?
  if (( rc == 2 )) && [[ "$err" == *"$want"* ]]; then ok "$name"; else
    bad "$name" "exit=$rc, stderr: $err (want exit 2 containing: $want)"
  fi
}

got_peers="$(bwrap_field --peers "$NODEMIX" --seed 10.0.0.1:3001)"
if [[ "$got_peers" == "$MIXED_PEERS" ]]; then
  ok "bwrap-p2p-merge"
else
  bad "bwrap-p2p-merge" "got:      $got_peers
expected: $MIXED_PEERS"
fi
expect_bwrap_reject "bwrap-malformed-producer" "lacks addr/port" \
  "$NODEMIX" --topology "$NODE0/topology-bad-producer.json"
expect_bwrap_reject "bwrap-malformed-p2p" "lacks address/port" \
  "$NODEMIX" --topology "$NODE0/topology-bad-p2p.json"

# Identical translator-owned fragments from both entry points: the shim
# --peers CSV (unescaped from the %q dry-run quoting) and --target must
# equal the bwrap --peers / --target (--seed <first-host:port> names the
# same upstream the shim derives from the first merged peer). Pinned on a
# KEYED producer shape on both sides (NODEMIXK keys for bwrap, the bulk file
# for the shim): the shim refuses keyless peered mappings, so identity can
# only be pinned on bootable shapes.
shim_argv="$(BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" --config config.json \
  --database-path db --topology topology-mixed.json --port 3001 \
  --bulk-credentials-file "$T/bulk.json" 2>/dev/null)"
shim_peers="$(printf '%s' "$shim_argv" | sed -n 's/.*--peers \([^ ]*\).*/\1/p' | tr -d '\\')"
shim_target="$(printf '%s' "$shim_argv" | sed -n 's/.*--target \([^ ]*\).*/\1/p')"
bwrap_peers="$(bwrap_field --peers "$NODEMIXK" --seed 10.0.0.1:3001)"
bwrap_target="$(bwrap_field --target "$NODEMIXK" --seed 10.0.0.1:3001)"
if [[ -n "$shim_peers" && "$shim_peers" == "$bwrap_peers" ]]; then
  ok "same-peers-both-entry-points ($shim_peers)"
else
  bad "same-peers-both-entry-points" "shim:  $shim_peers
bwrap: $bwrap_peers"
fi
if [[ -n "$shim_target" && "$shim_target" == "$bwrap_target" ]]; then
  ok "same-target-both-entry-points ($shim_target)"
else
  bad "same-target-both-entry-points" "shim:  $shim_target
bwrap: $bwrap_target"
fi

# Peerless parity: unseeded, both entry points must emit the SAME magic-only
# target form (w-peerless) — never a loopback self-dial. The bwrap side uses
# a topology-less node dir: with topology.json present bwrap would emit
# (keyless) peers, i.e. not a peerless shape at all.
NODEMIXP="$T/wb/nodemixp"
mkdir -p "$NODEMIXP/genesis"
cp "$T/wb/genesis/genesis.shelley.json" "$NODEMIXP/genesis/shelley-genesis.json"
cp "$T/wb/genesis/genesis.conway.json" "$NODEMIXP/genesis/conway-genesis.json"
shim_peerless="$(BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=t1 "$WRAP" --config config.json \
  --database-path db --port 3001 2>/dev/null | sed -n 's/.*--target \([^ ]*\).*/\1/p')"
bwrap_peerless="$(bwrap_field --target "$NODEMIXP")"
if [[ "$shim_peerless" == "peerless:42" && "$bwrap_peerless" == "peerless:42" ]]; then
  ok "same-peerless-target-both-entry-points (peerless:42)"
else
  bad "same-peerless-target-both-entry-points" "shim:  $shim_peerless
bwrap: $bwrap_peerless (want peerless:42 from both)"
fi

# 25. birth-era schedule (WB-11): a major-8 shelley genesis with an all-zero
# Shelley..Conway schedule is Conway-born and boots (the workbench plutus /
# ci-test-hydra / ci-bench-plutus* shape: major 8 sets only the initial ledger
# protocol version, still 8 on the reference legs). Anything else refuses.
mkdir -p "$T/birth/genesis"
python3 - "$T" <<'EOF'
import json, sys
t = sys.argv[1]
import os
g = json.load(open(t + "/wb/genesis/genesis.shelley.json"))
g.setdefault("protocolParams", {})["protocolVersion"] = {"major": 8, "minor": 0}
json.dump(g, open(t + "/birth/genesis/genesis.shelley.json", "w"))
json.dump({"lovelacePerUTxOWord": 4310,
           "costModels": {"PlutusV1": [0]},
           "prices": {"prMem": 1, "prSteps": 1},
           "maxTxExUnits": {"memory": 1, "steps": 1},
           "maxBlockExUnits": {"memory": 1, "steps": 1},
           "collateralPercentage": 150, "maxCollateralInputs": 3,
           "maxValueSize": 5000},
          open(t + "/birth/genesis/genesis.alonzo.json", "w"))
json.dump({"govActionLifetime": 0,
           "poolVotingThresholds": {"committeeNormal": 0, "committeeNoConfidence": 0,
             "hardForkInitiation": 0, "motionNoConfidence": 0, "ppSecurityGroup": 0},
           "dRepVotingThresholds": {"motionNoConfidence": 0, "committeeNormal": 0,
             "committeeNoConfidence": 0, "updateToConstitution": 0,
             "hardForkInitiation": 0, "ppNetworkGroup": 0, "ppEconomicGroup": 0,
             "ppTechnicalGroup": 0, "ppGovGroup": 0, "treasuryWithdrawal": 0},
           "committeeMinSize": 0, "committeeMaxTermLength": 0,
           "govActionDeposit": 0, "dRepDeposit": 0, "dRepActivity": 0,
           "minFeeRefScriptCostPerByte": 0, "plutusV3CostModel": [0],
           "committee": {"members": {}, "threshold": {"numerator": 0, "denominator": 1}}},
          open(t + "/birth/genesis/genesis.conway.json", "w"))
sched = {"TestShelleyHardForkAtEpoch": 0, "TestAllegraHardForkAtEpoch": 0,
         "TestMaryHardForkAtEpoch": 0, "TestAlonzoHardForkAtEpoch": 0,
         "TestBabbageHardForkAtEpoch": 0, "TestConwayHardForkAtEpoch": 0}
json.dump({"ShelleyGenesisFile": "genesis/genesis.shelley.json",
           "AlonzoGenesisFile": "genesis/genesis.alonzo.json",
           "ConwayGenesisFile": "genesis/genesis.conway.json", **sched},
          open(t + "/birth/config.json", "w"))
import copy
gap = copy.deepcopy(sched); gap.pop("TestMaryHardForkAtEpoch")
json.dump({"ShelleyGenesisFile": "genesis/genesis.shelley.json",
           "AlonzoGenesisFile": "genesis/genesis.alonzo.json",
           "ConwayGenesisFile": "genesis/genesis.conway.json", **gap},
          open(t + "/birth/config-gap.json", "w"))
late = copy.deepcopy(sched); late["TestConwayHardForkAtEpoch"] = 5
json.dump({"ShelleyGenesisFile": "genesis/genesis.shelley.json",
           "AlonzoGenesisFile": "genesis/genesis.alonzo.json",
           "ConwayGenesisFile": "genesis/genesis.conway.json", **late},
          open(t + "/birth/config-late.json", "w"))
json.dump({"ShelleyGenesisFile": "genesis/genesis.shelley.json",
           "ConwayGenesisFile": "genesis/genesis.conway.json", **sched},
          open(t + "/birth/config-noalonzo.json", "w"))
json.dump({"ShelleyGenesisFile": "genesis/genesis.shelley.json",
           "AlonzoGenesisFile": "genesis/genesis.alonzo.json", **sched},
          open(t + "/birth/config-noconway.json", "w"))
# WB-11: a Dijkstra-born schedule with a Conway-ledger major (10) must refuse:
# bean runs a Dijkstra-born chain only on a Dijkstra ledger (major 12).
dij = copy.deepcopy(sched); dij["TestDijkstraHardForkAtEpoch"] = 0
g10 = json.load(open(t + "/birth/genesis/genesis.shelley.json"))
g10["protocolParams"]["protocolVersion"] = {"major": 10, "minor": 0}
os.makedirs(t + "/birth10/genesis", exist_ok=True)
json.dump(g10, open(t + "/birth10/genesis/genesis.shelley.json", "w"))
for f in ("genesis.alonzo.json", "genesis.conway.json"):
    open(t + "/birth10/genesis/" + f, "w").write(
        open(t + "/birth/genesis/" + f).read())
json.dump({"ShelleyGenesisFile": "genesis/genesis.shelley.json",
           "AlonzoGenesisFile": "genesis/genesis.alonzo.json",
           "ConwayGenesisFile": "genesis/genesis.conway.json", **dij},
          open(t + "/birth10/config.json", "w"))
EOF
# major 8 does not name the Byron file: the wb fixture genesis carries no
# Byron pointer here, so the schedule alone decides.
birth_out=""; birth_rc=0
BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=birth "$WRAP" --config "$T/birth/config.json" \
  --database-path "$T/birth/db" --port 3001 >"$T/birth.out" 2>"$T/birth.err" || birth_rc=$?
birth_out="$(cat "$T/birth.out")"
if (( birth_rc == 0 )) && [[ "$birth_out" == exec*"run-node"* ]] \
  && cmp -s "$T/birth/genesis/genesis.alonzo.json" "$T/birth/db/bean/alonzo-genesis.json" \
  && grep -q '"birthEra": "Conway"' "$T/birth/db/bean/manifest.json" \
  && grep -q '"genesisProtocolMajor": "8"' "$T/birth/db/bean/manifest.json"; then
  ok "birth-conway-major8-accepted (+alonzo/config staged, manifest birthEra)"
else
  bad "birth-conway-major8-accepted" "exit=$birth_rc out=$birth_out err=$(cat "$T/birth.err")"
fi
staged_config_matches "birth-staged-config-rebased" "$T/birth/config.json" "$T/birth/db/bean/config.json"
expect_reject "birth-gap-refused (Mary trigger absent)" "born in Allegra" \
  --config "$T/birth/config-gap.json" --database-path "$T/birth/db-gap" --port 3001
expect_reject "birth-late-refused (Conway trigger at 5)" "born at epoch 0 only" \
  --config "$T/birth/config-late.json" --database-path "$T/birth/db-late" --port 3001
expect_reject "birth-noalonzo-refused" "needs the alonzo genesis" \
  --config "$T/birth/config-noalonzo.json" --database-path "$T/birth/db-noalonzo" --port 3001
expect_reject "birth-noconway-refused" "needs the conway genesis" \
  --config "$T/birth/config-noconway.json" --database-path "$T/birth/db-noconway" --port 3001
# major 12 on a Conway-born schedule misroutes bean's Dijkstra-keyed paths.
python3 - "$T" <<'EOF'
import json, sys
t = sys.argv[1]
# sched lives in the first heredoc's process; rebuild it from the config it wrote.
sched = {k: v for k, v in json.load(open(t + "/birth/config.json")).items()
         if k.startswith("Test")}
g = json.load(open(t + "/birth/genesis/genesis.shelley.json"))
g["protocolParams"]["protocolVersion"] = {"major": 12, "minor": 0}
import os
os.makedirs(t + "/birth12/genesis", exist_ok=True)
json.dump(g, open(t + "/birth12/genesis/genesis.shelley.json", "w"))
for f in ("genesis.alonzo.json", "genesis.conway.json"):
    open(t + "/birth12/genesis/" + f, "w").write(
        open(t + "/birth/genesis/" + f).read())
c = json.load(open(t + "/birth/config.json"))
c["ShelleyGenesisFile"] = "genesis/genesis.shelley.json"
c["AlonzoGenesisFile"] = "genesis/genesis.alonzo.json"
c["ConwayGenesisFile"] = "genesis/genesis.conway.json"
json.dump(c, open(t + "/birth12/config.json", "w"))
gu = json.load(open(t + "/birth/genesis/genesis.shelley.json"))
gu["protocolParams"]["protocolVersion"] = {"major": 13, "minor": 0}
os.makedirs(t + "/birth13/genesis", exist_ok=True)
json.dump(gu, open(t + "/birth13/genesis/genesis.shelley.json", "w"))
for f in ("genesis.alonzo.json", "genesis.conway.json"):
    open(t + "/birth13/genesis/" + f, "w").write(
        open(t + "/birth/genesis/" + f).read())
cu = dict(c)
json.dump(cu, open(t + "/birth13/config.json", "w"))
# WB-11: a later nonzero trigger (Dijkstra at 5 on a Conway-born schedule) refuses: the
# boot models no post-epoch-0 hard-fork transitions.
late = dict(sched); late["TestDijkstraHardForkAtEpoch"] = 5
os.makedirs(t + "/birthLate/genesis", exist_ok=True)
for f in ("genesis.shelley.json", "genesis.alonzo.json", "genesis.conway.json"):
    open(t + "/birthLate/genesis/" + f, "w").write(
        open(t + "/birth/genesis/" + f).read())
json.dump({"ShelleyGenesisFile": "genesis/genesis.shelley.json",
           "AlonzoGenesisFile": "genesis/genesis.alonzo.json",
           "ConwayGenesisFile": "genesis/genesis.conway.json", **late},
          open(t + "/birthLate/config.json", "w"))
# WB-11 regression pin: a Conway-born schedule with a MATCHING Conway-ledger major (10)
# stays accepted, as before — scheduled 9-11 legs were green, only major 8 refused.
gC10 = json.load(open(t + "/birth/genesis/genesis.shelley.json"))
gC10["protocolParams"]["protocolVersion"] = {"major": 10, "minor": 0}
os.makedirs(t + "/birthC10/genesis", exist_ok=True)
json.dump(gC10, open(t + "/birthC10/genesis/genesis.shelley.json", "w"))
for f in ("genesis.alonzo.json", "genesis.conway.json"):
    open(t + "/birthC10/genesis/" + f, "w").write(
        open(t + "/birth/genesis/" + f).read())
json.dump({"ShelleyGenesisFile": "genesis/genesis.shelley.json",
           "AlonzoGenesisFile": "genesis/genesis.alonzo.json",
           "ConwayGenesisFile": "genesis/genesis.conway.json", **sched},
          open(t + "/birthC10/config.json", "w"))
# WB-11: a lagging major below the Babbage window (6, Alonzo) on a Conway-born schedule
# refuses fail-closed (mirrors BirthEra).
g6 = json.load(open(t + "/birth/genesis/genesis.shelley.json"))
g6["protocolParams"]["protocolVersion"] = {"major": 6, "minor": 0}
os.makedirs(t + "/birth6/genesis", exist_ok=True)
json.dump(g6, open(t + "/birth6/genesis/genesis.shelley.json", "w"))
for f in ("genesis.alonzo.json", "genesis.conway.json"):
    open(t + "/birth6/genesis/" + f, "w").write(
        open(t + "/birth/genesis/" + f).read())
json.dump({"ShelleyGenesisFile": "genesis/genesis.shelley.json",
           "AlonzoGenesisFile": "genesis/genesis.alonzo.json",
           "ConwayGenesisFile": "genesis/genesis.conway.json", **sched},
          open(t + "/birth6/config.json", "w"))
EOF
expect_reject "birth-dijkstra-major-on-conway-refused" "would misroute" \
  --config "$T/birth12/config.json" --database-path "$T/birth12/db" --port 3001
expect_reject "birth-unknown-major-refused" "no known era" \
  --config "$T/birth13/config.json" --database-path "$T/birth13/db" --port 3001
expect_reject "birth-conway-ledger-on-dijkstra-refused" "only on a Dijkstra ledger" \
  --config "$T/birth10/config.json" --database-path "$T/birth10/db" --port 3001
expect_reject "birth-late-trigger-refused" "born at epoch 0 only" \
  --config "$T/birthLate/config.json" --database-path "$T/birthLate/db" --port 3001
expect_reject "birth-sub-babbage-lag-refused" "Babbage window" \
  --config "$T/birth6/config.json" --database-path "$T/birth6/db" --port 3001
# WB-11 (Astra-1): coherent earlier-born history proceeds instead of refusing. The preview shape
# is born Alonzo (TestShelley..TestAlonzo at 0, later keys ABSENT — not nonzero), carries a
# vestigial Byron genesis file, and boots degraded exactly as before this matrix (frozen scalars,
# no birth state): the JVM never aborts a notBuilt state, so the shim must not either. A zero
# trigger AFTER the birth era stays malformed (the gapped case above still refuses).
python3 - "$T" <<'EOF'
import json, os, sys
t = sys.argv[1]
os.makedirs(t + "/birthAlonzo/genesis", exist_ok=True)
g = json.load(open(t + "/birth/genesis/genesis.shelley.json"))
json.dump(g, open(t + "/birthAlonzo/genesis/genesis.shelley.json", "w"))
for f in ("genesis.alonzo.json", "genesis.conway.json"):
    open(t + "/birthAlonzo/genesis/" + f, "w").write(
        open(t + "/birth/genesis/" + f).read())
# A vestigial Byron genesis file rides along; genesis FILES are all present on preview,
# only the later Test*HardForkAtEpoch triggers are absent (not nonzero).
open(t + "/birthAlonzo/genesis/genesis.byron.json", "w").write("{}\n")
previewSched = {"TestShelleyHardForkAtEpoch": 0, "TestAllegraHardForkAtEpoch": 0,
                "TestMaryHardForkAtEpoch": 0, "TestAlonzoHardForkAtEpoch": 0}
json.dump({"ShelleyGenesisFile": "genesis/genesis.shelley.json",
           "ByronGenesisFile": "genesis/genesis.byron.json",
           "AlonzoGenesisFile": "genesis/genesis.alonzo.json",
           "ConwayGenesisFile": "genesis/genesis.conway.json", **previewSched},
          open(t + "/birthAlonzo/config.json", "w"))
# Missing protocolVersion.major fails fast (the JVM ShelleyGenesis.parse throws too).
gNoMajor = json.load(open(t + "/birth/genesis/genesis.shelley.json"))
del gNoMajor["protocolParams"]["protocolVersion"]
os.makedirs(t + "/birthNoMajor/genesis", exist_ok=True)
json.dump(gNoMajor, open(t + "/birthNoMajor/genesis/genesis.shelley.json", "w"))
for f in ("genesis.alonzo.json", "genesis.conway.json"):
    open(t + "/birthNoMajor/genesis/" + f, "w").write(
        open(t + "/birth/genesis/" + f).read())
full = dict(previewSched)
full.update({"TestBabbageHardForkAtEpoch": 0, "TestConwayHardForkAtEpoch": 0})
json.dump({"ShelleyGenesisFile": "genesis/genesis.shelley.json",
           "AlonzoGenesisFile": "genesis/genesis.alonzo.json",
           "ConwayGenesisFile": "genesis/genesis.conway.json", **full},
          open(t + "/birthNoMajor/config.json", "w"))
EOF
birthAlonzo_out=""; birthAlonzo_rc=0
BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=birthAlonzo "$WRAP" --config "$T/birthAlonzo/config.json" \
  --database-path "$T/birthAlonzo/db" --port 3001 >"$T/birthAlonzo.out" 2>"$T/birthAlonzo.err" || birthAlonzo_rc=$?
birthAlonzo_out="$(cat "$T/birthAlonzo.out")"
if (( birthAlonzo_rc == 0 )) && [[ "$birthAlonzo_out" == exec*"run-node"* ]]; then
  ok "birth-earlier-born-coherent-history-proceeds (preview shape: Alonzo-born, later keys absent)"
else
  bad "birth-earlier-born-coherent-history-proceeds" "exit=$birthAlonzo_rc out=$birthAlonzo_out err=$(cat "$T/birthAlonzo.err")"
fi
expect_reject "birth-missing-major-refused" "no protocolVersion.major" \
  --config "$T/birthNoMajor/config.json" --database-path "$T/birthNoMajor/db" --port 3001
birthC10_out=""; birthC10_rc=0
BEAN_COMPAT_DRY_RUN=1 BEAN_COMPAT_RUN_ID=birthC10 "$WRAP" --config "$T/birthC10/config.json" \
  --database-path "$T/birthC10/db" --port 3001 >"$T/birthC10.out" 2>"$T/birthC10.err" || birthC10_rc=$?
birthC10_out="$(cat "$T/birthC10.out")"
if (( birthC10_rc == 0 )) && [[ "$birthC10_out" == exec*"run-node"* ]] \
  && grep -q '"birthEra": "Conway"' "$T/birthC10/db/bean/manifest.json" \
  && grep -q '"genesisProtocolMajor": "10"' "$T/birthC10/db/bean/manifest.json"; then
  ok "birth-conway-major10-accepted (previously green, still boots)"
else
  bad "birth-conway-major10-accepted" "exit=$birthC10_rc out=$birthC10_out err=$(cat "$T/birthC10.err")"
fi

printf '\n%d passed, %d failed\n' "$PASS" "$FAIL"
# The summary repeats the failed case names, so a capture that keeps only the tail still
# names them (a 68/2 flake once went unnamed).
if (( FAIL > 0 )); then
  printf 'failed: %s\n' "${FAILED_NAMES[@]}"
fi
(( FAIL == 0 ))
