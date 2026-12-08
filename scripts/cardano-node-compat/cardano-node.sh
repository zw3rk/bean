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
# cardano-node run -> bean compatibility shim (workbench substitution spike).
#
# Accepts the `cardano-node run` flag set (see the r-cli interface report and
# `lode/plan/wb-substitution-iface-checklist.md`), translates it to bean
# (`FullNodeMain` via `NodeConfig.parse` / `BootConfigStage.resolve` flags),
# stages per-run state, then execs bean (or supervises it when a shutdown
# condition needs a watcher). Unknown flags are rejected (exit 2).
#
# Workbench-side shapes (topology JSON variants, bulk-credentials layout) are
# UNVERIFIED ASSUMPTIONS: no workbench source exists in this repository. Bean
# side is verified against `NodeConfig.java` / `BootConfigStage.java` /
# `forge/PoolKeys.java` / `NetworkTarget.java` in this worktree.
#
# Translation summary:
#   --config FILE               read for genesis pointers (resolved relative
#                               to the CONFIG FILE directory, not cwd) and
#                               the Test*HardForkAtEpoch schedule. The birth
#                               era is the contiguous epoch-0 trigger prefix
#                               from Shelley on (an all-zero Shelley..Conway
#                               prefix is Conway-born even when the shelley
#                               genesis states major 8: the major only sets
#                               the initial ledger protocol version, as
#                               upstream keeps it); a fork-scheduled boot
#                               stages alonzo-genesis.json, conway-genesis.json
#                               and config.json beside the shelley genesis so
#                               the JVM infers the same birth era and serves
#                               the genesis cost models. DijkstraGenesisFile
#                               is staged as dijkstra-genesis.json (--leios
#                               refuses to boot without it).
#   --topology FILE             P2P (localRoots/publicRoots accessPoints) and
#                               non-P2P (Producers addr/port) shapes assumed,
#                               ALWAYS merged by wb-translate-lib.sh (the ONE
#                               translator; a malformed entry fails closed,
#                               exit 2) -> --peers all + --target first:magic
#                               (or a peerless:<magic> target when
#                               peerless — the same form bean-bwrap.sh
#                               emits unseeded — so boot never hits
#                               unknown-network and never self-dials).
#   --database-path DIR         bean state lives at <dir>/bean directly (no
#                               timestamped fresh dirs); a path holding a
#                               cardano-node ImmutableDB is refused (exit 2).
#                               Mutually exclusive with the split
#                               --immutable-database-path /
#                               --volatile-database-path pair (unified store
#                               rooted at the immutable path, warned).
#   --socket-path PATH          -> --socket (else <db>/bean/node.socket).
#   --port PORT                 -> --listen; when absent a deterministic port
#                               30001..50000 is derived from the database path
#                               (cksum), so co-located nodes never collide.
#   --host-addr/--host-ipv6-addr accepted, IGNORED with a warning: bean has no
#                               N2N bind-address flag (never mapped to
#                               --metrics-bind; checklist section 1).
#   --shelley-kes-key/--shelley-vrf-key/--shelley-operational-certificate
#                               regrouped into ONE PoolKeys dir
#                               (kes.skey/vrf.skey/opcert.cert) -> --producer
#                               --pool-keys <dir> (PoolKeys.loadFrom).
#   --bulk-credentials-file     assumed JSON array of [opcert,VRF,KES]
#                               TextEnvelope triples -> one PoolKeys dir per
#                               triple -> --producer --pool-keys d0,d1,...
#   --byron-delegation-certificate/--byron-signing-key (+deprecated
#   --delegation-certificate/--signing-key) CLEAN REJECT (exit 2): bean has no
#                               Byron era. A config ByronGenesisFile is
#                               staged (not ignored) only when the schedule
#                               leaves Byron at epoch 0 (TestShelleyHardForkAtEpoch
#                               0, i.e. a non-empty birth era): bean seeds its
#                               funded balances as the Shelley-start
#                               carry-over (WB-27). Any post-epoch-0 fork, or
#                               a Byron file with no schedule to prove it
#                               vestigial, is likewise exit 2.
#   --shelley-bls-key FILE      the pool's Leios voting key (rc-2026w49: one
#                               text envelope, or a JSON array holding exactly
#                               one; bean votes with one key per pool) staged
#                               as <pool-keys>/leios-bls.skey beside the
#                               triple. Without it the pool forges but never
#                               votes, as upstream. Bulk credentials take it
#                               as an optional fourth entry, as upstream.
#                               Ignored with a warning off a Dijkstra chain.
#   Dijkstra-born chain         --leios --leios-wire demo (+ --leios-produce
#                               for a producer): the demo wire (LeiosNotify 18
#                               / LeiosFetch 19) is the wire cardano-node
#                               speaks; bean's default --leios wire (cip) is
#                               bean-to-bean only, opens no Leios protocol to
#                               a cardano-node and refuses its LeiosNotify on
#                               inbound links. BEAN_COMPAT_LEIOS_WIRE
#                               overrides (demo|cip|none).
#   --shelley-kes-agent-socket no bean equivalent: warned-and-ignored (bean
#                               needs kes.skey on disk); a peered mapping is
#                               refused as keyless (agent socket is not staged).
#   --non-producing-node / --start-as-non-producing-node (the operator-guide
#                               spelling) drop pool keys (-> keyless); peered
#                               mappings are refused (warned when peerless).
#   --validate-db               accepted, IGNORED with a warning.
#   --enable-p2p                accepted (P2P topology shapes always merge
#                               into --peers, regardless of the flag).
#   --shutdown-on-slot-synced N / --shutdown-on-block-synced N poll the N2C
#                               tip (`cardano-cli query tip`) in-shim and
#                               SIGTERM bean at the target (needs cardano-cli
#                               on PATH, else exit 2).
#   --tracer-socket-path-accept/--tracer-socket-path-connect map to the
#                               workbench stdout contract: BEAN_LOCLI_TRACE=stdout
#                               (cardano-node-format JSON trace lines go to fd 1,
#                               where supervisord captures them into the node's
#                               stdout for locli and the healthcheck jqs) plus
#                               TRACE_DISPATCHER_LOGGING_HOSTNAME set to the node
#                               id recorded in the run manifest (the workbench
#                               host). Separate trace files do not distinguish
#                               colliding hosts. Bean's human log stays on
#                               stderr (System.Logger + wrapper warnings).
#   --testnet-magic N / --mainnet -> magic (bean --network label defaults to
#                               $BEAN_COMPAT_NETWORK, else "devnet"; mainnet
#                               magic 764824073 with --network mainnet). The
#                               flag must agree with the shelley genesis
#                               networkMagic when both are present (exit 2),
#                               else the genesis value is used.
#   --mempool-capacity-override BYTES -> --mempool-capacity-bytes BYTES
#                               (deprecated upstream; warned).
#                               --no-mempool-capacity-override cancels it
#                               (bean default; exclusive with the override).
#   --shutdown-ipc FD           the wrapper stays in the foreground, watches
#                               FD for EOF and SIGTERMs bean (the common path
#                               still execs bean).
#   +RTS ... -RTS               consumed; `-N<X>` maps to JVM
#                               `-XX:ActiveProcessorCount=X` (prepended to
#                               BEAN_JAVA_OPTS, which cardano-bean.sh passes to
#                               java; bare `-N` means all cores and sets no
#                               flag). Every other RTS flag is IGNORED with
#                               exactly one warning line on stderr.
#
# Environment:
#   BEAN_BIN               bean launcher (default: cardano-bean; `run-node`
#                          subcommand, as in scripts/run-bean-local-cluster.sh).
#   BEAN_COMPAT_NETWORK    --network label for custom magics (default devnet).
#   BEAN_COMPAT_LISTEN     override the --listen port.
#   BEAN_COMPAT_TIP_POLL_SECONDS  N2C tip poll interval (default 5).
#   BEAN_COMPAT_LEIOS_WIRE Leios wire on a Dijkstra chain (default demo, the
#                          cardano-node wire; cip|none for bean-only nets).
#   BEAN_COMPAT_DRY_RUN=1  print the bean argv instead of execing (self-test).
#                          A +RTS -N<X> mapping shows as an `env
#                          BEAN_JAVA_OPTS=...` prefix on the printed exec line.
#
# Usage: cardano-node.sh [run] [cardano-node run flags...] [+RTS ... -RTS]
set -euo pipefail

PROG="$(basename "$0")"

warn() { printf '⚠ %s\n' "$*" >&2; }
fail() { printf '✗ %s\n' "$*" >&2; exit 2; }

# The ONE translator: shared topology/pool-key primitives. This script only
# parses its cardano-node CLI and stages per-run state (bulk/single key
# files, genesis siblings); the translation rules live in the library.
WB_LIB="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/wb-translate-lib.sh"
[[ -f "$WB_LIB" ]] \
  || { printf '✗ %s\n' "$PROG: translation library not found: $WB_LIB" >&2; exit 2; }
# shellcheck source=wb-translate-lib.sh
source "$WB_LIB"
WB_DIAG="$PROG"

usage() {
  sed -n '2,100p' "$0"
}

# --- GHC RTS: consume +RTS ... -RTS spans (and lone -RTS) before parsing ---
# `-N<X>` maps to JVM `-XX:ActiveProcessorCount=X`, exported via
# BEAN_JAVA_OPTS (which cardano-bean.sh passes to java); bare `-N` means all
# cores, so no flag is set. Every other RTS flag is ignored. Malformed spans
# (lone -RTS, +RTS without a closing -RTS) are tolerated, never fatal: a
# missing -RTS consumes the rest of the argv as RTS args. Any RTS input emits
# exactly ONE warning line (the ignored/mapped summary below).
RTS_SEEN=0; RTS_TOKENS=""; RTS_NCPU=""; RTS_N_GIVEN=0; RTS_UNTERMINATED=0
FILTERED_ARGS=()
IN_RTS=0
for _tok in "$@"; do
  if (( IN_RTS )); then
    RTS_TOKENS+=" $_tok"
    if [[ "$_tok" == "-RTS" ]]; then IN_RTS=0; fi
    if [[ "$_tok" == "-N" ]]; then RTS_N_GIVEN=1; RTS_NCPU=""
    elif [[ "$_tok" =~ ^-N([0-9]+)$ ]] && (( 10#${BASH_REMATCH[1]} >= 1 )); then
      # L3: base-10 — without it -N08 is read as octal (invalid, silently ignored
      # with an arithmetic error on stderr) and -N007 would mean 7, not 0.
      RTS_N_GIVEN=1; RTS_NCPU="$((10#${BASH_REMATCH[1]}))"
    fi
    continue
  fi
  case "$_tok" in
    +RTS) IN_RTS=1; RTS_SEEN=1 ;;
    -RTS) RTS_SEEN=1 ;;
    *) FILTERED_ARGS+=("$_tok") ;;
  esac
done
if (( IN_RTS )); then RTS_UNTERMINATED=1; fi
if (( RTS_SEEN )); then
  RTS_NOTE=""
  if (( RTS_UNTERMINATED )); then
    RTS_NOTE="+RTS without a closing -RTS: consumed the rest of the argv as RTS args; "
  fi
  if (( RTS_N_GIVEN )) && [[ -n "$RTS_NCPU" ]]; then
    warn "${RTS_NOTE}+RTS ... -RTS ignored except -N${RTS_NCPU}, mapped to BEAN_JAVA_OPTS=-XX:ActiveProcessorCount=${RTS_NCPU} (bean runs on the JVM: no GHC runtime; every other RTS flag has no bean equivalent):${RTS_TOKENS}"
  elif (( RTS_N_GIVEN )); then
    warn "${RTS_NOTE}+RTS ... -RTS ignored except bare -N (all cores: no ActiveProcessorCount flag set; bean runs on the JVM: no GHC runtime; every other RTS flag has no bean equivalent):${RTS_TOKENS}"
  else
    warn "${RTS_NOTE}+RTS ... -RTS ignored (bean runs on the JVM: no GHC runtime; no -N given, so all cores; -I/-A/-qg/-qb GC tuning has no bean equivalent):${RTS_TOKENS}"
  fi
  if [[ -n "$RTS_NCPU" ]]; then
    export BEAN_JAVA_OPTS="-XX:ActiveProcessorCount=${RTS_NCPU}${BEAN_JAVA_OPTS:+ $BEAN_JAVA_OPTS}"
  fi
fi
set -- "${FILTERED_ARGS[@]:-}"

# --- parse ---
if [[ "${1-}" == "-h" || "${1-}" == "--help" ]]; then usage; exit 0; fi
if [[ "${1-}" == "run" ]]; then shift; fi

CONFIG=""; TOPOLOGY=""; DBPATH=""; IMMUTABLE_DB=""; VOLATILE_DB=""
SOCKPATH=""; PORT=""
HOST_ADDR=""; HOST_IPV6=""
KES=""; VRF=""; OPCERT=""; KES_AGENT=""; BULK=""; BLS=""
BYRON_DEL=""; BYRON_SIGN=""
NONPRODUCING=0; VALIDATE_DB=0
SHUTDOWN_SLOT=""; SHUTDOWN_BLOCK=""; SHUTDOWN_IPC=""
TRACER_ACCEPT=""; TRACER_CONNECT=""; P2P=0
MAGIC=""; MAINNET=0
MEMPOOL_OVERRIDE=""; NO_MEMPOOL_OVERRIDE=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --config) CONFIG="$2"; shift 2 ;;
    --topology) TOPOLOGY="$2"; shift 2 ;;
    --database-path) DBPATH="$2"; shift 2 ;;
    --immutable-database-path) IMMUTABLE_DB="$2"; shift 2 ;;
    --volatile-database-path) VOLATILE_DB="$2"; shift 2 ;;
    --socket-path) SOCKPATH="$2"; shift 2 ;;
    --port) PORT="$2"; shift 2 ;;
    --host-addr) HOST_ADDR="$2"; shift 2 ;;
    --host-ipv6-addr) HOST_IPV6="$2"; shift 2 ;;
    --shelley-kes-key) KES="$2"; shift 2 ;;
    --shelley-vrf-key) VRF="$2"; shift 2 ;;
    --shelley-operational-certificate) OPCERT="$2"; shift 2 ;;
    --shelley-kes-agent-socket) KES_AGENT="$2"; shift 2 ;;
    --shelley-bls-key) BLS="$2"; shift 2 ;;
    --bulk-credentials-file) BULK="$2"; shift 2 ;;
    --byron-delegation-certificate) BYRON_DEL="$2"; shift 2 ;;
    --byron-signing-key) BYRON_SIGN="$2"; shift 2 ;;
    --delegation-certificate) BYRON_DEL="$2"; shift 2 ;;
    --signing-key) BYRON_SIGN="$2"; shift 2 ;;
    --non-producing-node) NONPRODUCING=1; shift ;;
    --start-as-non-producing-node) NONPRODUCING=1; shift ;;
    --validate-db) VALIDATE_DB=1; shift ;;
    --shutdown-on-slot-synced) SHUTDOWN_SLOT="$2"; shift 2 ;;
    --shutdown-on-block-synced) SHUTDOWN_BLOCK="$2"; shift 2 ;;
    --shutdown-ipc) SHUTDOWN_IPC="$2"; shift 2 ;;
    --tracer-socket-path-accept) TRACER_ACCEPT="$2"; shift 2 ;;
    --tracer-socket-path-connect) TRACER_CONNECT="$2"; shift 2 ;;
    --mempool-capacity-override) MEMPOOL_OVERRIDE="$2"; shift 2 ;;
    --no-mempool-capacity-override) NO_MEMPOOL_OVERRIDE=1; shift ;;
    --testnet-magic) MAGIC="$2"; shift 2 ;;
    --mainnet) MAINNET=1; shift ;;
    --enable-p2p) P2P=1; shift ;;
    -h | --help) usage; exit 0 ;;
    --*) fail "unknown flag: $1 (cardano-node.sh only accepts the cardano-node run flag set)" ;;
    *) fail "unexpected positional argument: $1" ;;
  esac
done

[[ -n "$CONFIG" ]] || fail "--config is required (bean stages its shelley genesis from it)"
[[ -f "$CONFIG" ]] || fail "--config not found: $CONFIG"
command -v python3 >/dev/null 2>&1 || fail "python3 is required (config/topology JSON parsing)"

# --- mutually exclusive flag pairs (per `cardano-node run --help`) ---
if [[ -n "$DBPATH" && ( -n "$IMMUTABLE_DB" || -n "$VOLATILE_DB" ) ]]; then
  fail "--database-path is mutually exclusive with --immutable-database-path/--volatile-database-path"
fi
SPLIT_DB=0
if [[ -n "$IMMUTABLE_DB" || -n "$VOLATILE_DB" ]]; then
  [[ -n "$IMMUTABLE_DB" && -n "$VOLATILE_DB" ]] \
    || fail "--immutable-database-path and --volatile-database-path are required together (the split-db alternative to --database-path)"
  warn "bean keeps a unified store rooted at the immutable path; the volatile split ($VOLATILE_DB) is colocated, not split"
  DBPATH="$IMMUTABLE_DB"
  SPLIT_DB=1
fi
[[ -n "$DBPATH" ]] || fail "--database-path is required (bean state lives at <database-path>/bean)"
if [[ -n "$TRACER_ACCEPT" && -n "$TRACER_CONNECT" ]]; then
  fail "--tracer-socket-path-accept and --tracer-socket-path-connect are mutually exclusive"
fi
if [[ -n "$MEMPOOL_OVERRIDE" ]] && (( NO_MEMPOOL_OVERRIDE )); then
  fail "--mempool-capacity-override and --no-mempool-capacity-override are mutually exclusive"
fi
if [[ -n "$MEMPOOL_OVERRIDE" ]]; then
  [[ "$MEMPOOL_OVERRIDE" =~ ^[0-9]+$ ]] && (( MEMPOOL_OVERRIDE >= 1 )) \
    || fail "--mempool-capacity-override: expected BYTES >= 1, got: $MEMPOOL_OVERRIDE"
fi
if [[ -n "$SHUTDOWN_SLOT" ]]; then
  [[ "$SHUTDOWN_SLOT" =~ ^[0-9]+$ ]] || fail "--shutdown-on-slot-synced: expected a slot number, got: $SHUTDOWN_SLOT"
fi
if [[ -n "$SHUTDOWN_BLOCK" ]]; then
  [[ "$SHUTDOWN_BLOCK" =~ ^[0-9]+$ ]] || fail "--shutdown-on-block-synced: expected a block number, got: $SHUTDOWN_BLOCK"
fi
if [[ -n "$SHUTDOWN_IPC" ]]; then
  [[ "$SHUTDOWN_IPC" =~ ^[0-9]+$ ]] || fail "--shutdown-ipc: expected an FD number, got: $SHUTDOWN_IPC"
  true <&"$SHUTDOWN_IPC" 2>/dev/null || fail "--shutdown-ipc: fd $SHUTDOWN_IPC is not open in the shim (pass an open file description, e.g. a held-open FIFO or pipe — not a closed number)"
fi

# --- byron: clean reject of the key flags (bean has no Byron era) ---
if [[ -n "$BYRON_DEL" || -n "$BYRON_SIGN" ]]; then
  fail "bean has no Byron era: --byron-delegation-certificate/--byron-signing-key (and deprecated --delegation-certificate/--signing-key) are unsupported"
fi

# --- config: genesis pointers (resolved relative to the CONFIG FILE dir),
#     the Test*HardForkAtEpoch schedule, and shelley-genesis era inference ---
eval "$(python3 - "$CONFIG" <<'EOF'
import json, os, shlex, sys
cfg = json.load(open(sys.argv[1]))
base = os.path.dirname(os.path.abspath(sys.argv[1]))
def g(k):
    v = cfg.get(k)
    if not isinstance(v, str) or not v:
        return ""
    return v if os.path.isabs(v) else os.path.join(base, v)
for k in ("ShelleyGenesisFile", "ConwayGenesisFile", "ByronGenesisFile", "AlonzoGenesisFile",
            "DijkstraGenesisFile"):
    print("%s=%s" % ({"ShelleyGenesisFile": "SHELLEY_GEN", "ConwayGenesisFile": "CONWAY_GEN",
                      "ByronGenesisFile": "BYRON_GEN", "AlonzoGenesisFile": "ALONZO_GEN",
                      "DijkstraGenesisFile": "DIJKSTRA_GEN"}[k],
                     shlex.quote(g(k))))
order = ["Shelley", "Allegra", "Mary", "Alonzo", "Babbage", "Conway", "Dijkstra"]
present, nonzero = 0, 0
triggers = {}
for era in order:
    v = cfg.get("Test%sHardForkAtEpoch" % era)
    if isinstance(v, bool) or not isinstance(v, (int, float)):
        triggers[era] = None
        continue
    present += 1
    triggers[era] = v
    if v != 0:
        nonzero += 1
# Birth era: the furthest era reached by a contiguous epoch-0 trigger prefix
# from Shelley on. Upstream (ouroboros-consensus HardForkCombinator) starts in
# Byron and applies each era's Test*HardForkAtEpoch trigger at the first
# opportunity: a 0 trigger transitions at genesis, so an all-zero prefix means
# the chain is born in the last zeroed era (e.g. Shelley..Conway all 0 leaves
# the chain Conway-born; the Shelley genesis major only sets the initial ledger
# protocol version, still 8 on the reference legs). The first era whose trigger
# is nonzero or absent stops the walk: the chain lives in an earlier era at
# genesis and crosses into a later one after epoch 0 (or by version trigger),
# which bean does not model.
born = ""
for era in order:
    if triggers[era] == 0:
        born = era
    else:
        break
# Zero triggers after the birth era are incoherent (the schedule claims two
# births, e.g. a gapped walk): malformed even on an earlier-born chain. Later
# eras absent after the birth era are coherent real history (the preview shape:
# Alonzo-born, Babbage/Conway keys absent): the boot degrades as before.
postZero = 0
if born:
    seenBorn = False
    for era in order:
        if seenBorn and triggers[era] == 0:
            postZero += 1
        if era == born:
            seenBorn = True
print("FORK_POST_ZERO=%d" % postZero)
print("FORK_COUNT=%d" % present)
print("FORK_NONZERO=%d" % nonzero)
print("FORK_BORN=%s" % shlex.quote(born))
try:
    sg = json.load(open(g("ShelleyGenesisFile")))
except Exception:
    sg = {}
pv = ((sg.get("protocolParams") or {}).get("protocolVersion") or {})
major = pv.get("major")
print("GEN_MAJOR=%s" % shlex.quote("" if major is None else str(major)))
print("GEN_MAGIC=%s" % shlex.quote("" if sg.get("networkMagic") is None else str(sg.get("networkMagic"))))
windows = [("Byron", 0, 1), ("Shelley", 2, 2), ("Allegra", 3, 3), ("Mary", 4, 4),
           ("Alonzo", 5, 6), ("Babbage", 7, 8), ("Conway", 9, 11), ("Dijkstra", 12, 12)]
era = next((n for n, lo, hi in windows
            if isinstance(major, int) and not isinstance(major, bool) and lo <= major <= hi), "")
print("GEN_ERA=%s" % shlex.quote(era))
# Workbench node name (nodes.nix TraceOptionNodeName = node spec name). Absent
# on configs that are not a workbench node config.
raw_name = cfg.get("TraceOptionNodeName")
print("NODE_NAME=%s" % shlex.quote(raw_name if isinstance(raw_name, str) else ""))
EOF
)"
[[ -n "${SHELLEY_GEN-}" ]] || fail "--config names no ShelleyGenesisFile (bean boots from the shelley genesis)"
[[ -f "$SHELLEY_GEN" ]] || fail "ShelleyGenesisFile not found: $SHELLEY_GEN"
[[ -z "${ALONZO_GEN-}" || -f "$ALONZO_GEN" ]] || fail "AlonzoGenesisFile not found: $ALONZO_GEN"

# --- byron genesis file: vestigial only when the schedule proves it ---
if [[ -n "${BYRON_GEN-}" ]]; then
  if (( FORK_COUNT == 0 )); then
    fail "bean has no Byron era: --config ByronGenesisFile points at $BYRON_GEN and the config carries no Test*HardForkAtEpoch schedule to prove it vestigial"
  elif (( FORK_NONZERO > 0 )); then
    fail "bean has no Byron era: the config schedules post-epoch-0 hard forks, so the chain replays Byron; hand bean a born-past-Byron config"
  elif [[ -z "${FORK_BORN-}" ]]; then
    fail "bean has no Byron era: the config's schedule never leaves Byron at epoch 0 (TestShelleyHardForkAtEpoch is not 0), so the chain replays Byron; hand bean a born-past-Byron config (every Test*HardForkAtEpoch 0 through the birth era)"
  else
    [[ -f "$BYRON_GEN" ]] || fail "--config ByronGenesisFile not found: $BYRON_GEN"
    warn "--config ByronGenesisFile $BYRON_GEN staged (the schedule is born in $FORK_BORN at epoch 0: the chain is born past Byron; bean seeds its funded balances as the Shelley-start carry-over, dropping zero placeholders)"
  fi
fi
# --- fork schedule: post-epoch-0 hard forks are refused even with no Byron
#     file (the boot models no hard-fork transitions past epoch 0) ---
if (( FORK_NONZERO > 0 )); then
  fail "bean boots chains born at epoch 0 only: the config schedules post-epoch-0 hard forks, but the boot does not model hard-fork transitions; hand bean a born-past-Byron config (every Test*HardForkAtEpoch 0)"
fi
# --- config keys with no bean equivalent: warn, do not silently drop ---
for _ck in MempoolCapacityBytes TargetNumberOfActivePeers UseLedgerAfterSlot SnapshotInterval LedgerDB MaxConcurrencyDeadline TraceOptions EnableP2P; do
  if grep -q "\"$_ck\"" "$CONFIG"; then
    warn "config key $_ck is ignored (no bean equivalent)"
  fi
done
unset _ck
# (AlonzoGenesisFile staging happens with the genesis siblings below: staged
# for fork-scheduled boots, ignored with a warning for legacy ones.)
# --- fork schedule vs bean era inference: mismatch exits 2 ---
# No schedule (FORK_COUNT == 0): the genesis major alone decides, as before —
# a preset/mainnet config carries no Test*HardForkAtEpoch keys. A schedule is
# present: the birth era comes from the trigger walk (FORK_BORN), NOT the
# genesis major. Upstream applies an all-zero Test*HardForkAtEpoch prefix at
# genesis (Cardano.hs: test triggers become CardanoTriggerHardForkAtEpoch; the
# HFC skips straight to the last zeroed era), while the Shelley genesis major
# only sets the initial LEDGER protocol version (still 8 on the Conway-born
# reference legs, whose headers signal the node software version 12). So a
# major-8 genesis with a Conway-born schedule boots Conway; demanding
# major == birth era would refuse exactly what upstream accepts.
if (( FORK_COUNT == 0 )); then
  if [[ -n "${GEN_MAJOR-}" ]]; then
    case "${GEN_ERA-}" in
      Conway | Dijkstra) ;;
      "") fail "shelley genesis protocolVersion.major $GEN_MAJOR maps to no known era (refusing fail-closed rather than assuming Conway)" ;;
      *) fail "bean boots Conway/Dijkstra-born chains only: shelley genesis protocolVersion.major $GEN_MAJOR maps to ${GEN_ERA} (needs post-epoch-0 hard forks the boot does not model)" ;;
    esac
  else
    fail "shelley genesis has no protocolVersion.major: refusing fail-closed (bean keys era-ness on the ledger major)"
  fi
else
  case "${FORK_BORN-}" in
    Conway | Dijkstra) ;;
    "")
      fail "bean boots chains born at epoch 0 only: the config's Test*HardForkAtEpoch schedule has no contiguous epoch-0 prefix from Shelley (a trigger is nonzero or absent before Conway), so the chain replays an earlier era at genesis; hand bean a born-past-Byron config (every Test*HardForkAtEpoch 0 through the birth era)" ;;
    *)
      # Earlier-born schedules never build B1 (no Conway/Dijkstra birth state
      # exists), so the boot degrades exactly as before this matrix: frozen
      # scalars, no floor, no N2C bind. That is the preview shape (Alonzo-born,
      # later keys absent): refusing it would break previously working boots.
      # Only an incoherent schedule refuses here: a zero trigger after the
      # birth era claims two births (e.g. a gapped walk). A nonzero trigger
      # after the birth era is refused by the FORK_NONZERO check above.
      if (( FORK_POST_ZERO > 0 )); then
        fail "bean boots chains born at epoch 0 only: the config's Test*HardForkAtEpoch schedule is born in $FORK_BORN but schedules a hard fork at epoch 0 after the birth era (a gapped or double-birth schedule the boot does not model)"
      fi ;;
  esac
  if [[ -z "${GEN_MAJOR-}" ]]; then
    fail "shelley genesis has no protocolVersion.major: refusing fail-closed (bean keys era-ness on the ledger major)"
  elif [[ -z "${GEN_ERA-}" ]]; then
    fail "shelley genesis protocolVersion.major $GEN_MAJOR maps to no known era (refusing fail-closed rather than assuming Conway)"
  elif [[ "$FORK_BORN" == "Conway" || "$FORK_BORN" == "Dijkstra" ]]; then
    # The major/birth relationship below only constrains births that build B1
    # (Conway/Dijkstra): an earlier-born chain never builds a birth state, so
    # the boot degrades exactly as before this matrix and there is nothing to
    # cross-check (the preview shape reaches here and proceeds).
    # Era order (HFC telescope): Byron Shelley Allegra Mary Alonzo Babbage
    # Conway Dijkstra. The ledger major may lag the birth era inside the Babbage
    # window only (majors 7-8 borrow a Conway-born chain their Babbage version;
    # upstream keeps it: Conway translation carries bppProtocolVersion over; lower
    # majors refuse until their translation path is tested), but it may not lead
    # it: a Dijkstra major on a Conway-born chain would take bean's Dijkstra paths
    # (bean keys Dijkstra-ness on the ledger major), and a Dijkstra birth
    # needs the Dijkstra ledger (major 12, --leios with its genesis).
    _era_idx() {
      case "$1" in
        Byron) echo 0 ;; Shelley) echo 1 ;; Allegra) echo 2 ;; Mary) echo 3 ;;
        Alonzo) echo 4 ;; Babbage) echo 5 ;; Conway) echo 6 ;; Dijkstra) echo 7 ;;
        *) echo -1 ;;
      esac
    }
    _born_idx="$(_era_idx "$FORK_BORN")"
    _gen_idx="$(_era_idx "$GEN_ERA")"
    if [[ "$FORK_BORN" == "Dijkstra" && "$GEN_ERA" != "Dijkstra" ]]; then
      fail "config fork schedule is born in Dijkstra but shelley genesis protocolVersion.major $GEN_MAJOR maps to $GEN_ERA: bean runs a Dijkstra-born chain only on a Dijkstra ledger (major 12, with --leios and its dijkstra genesis)"
    fi
    # The lag is evidence-backed only inside the Babbage window (7-8): a lower
    # major on a scheduled Conway birth refuses fail-closed (mirrors BirthEra: only a
    # strictly lagging non-Babbage major takes this message; a leading major falls
    # through to the would-misroute refusal below).
    if [[ "$FORK_BORN" == "Conway" && "$GEN_ERA" != "Conway" && "$GEN_ERA" != "Babbage" ]] \
      && (( _gen_idx < _born_idx )); then
      fail "config fork schedule is born in Conway but shelley genesis protocolVersion.major $GEN_MAJOR maps to $GEN_ERA: a lagging major is supported only in the Babbage window (7-8)"
    fi
    # GEN_ERA unknown is refused above, so _gen_idx >= 0 here: only a leading
    # major refuses (a Dijkstra major on a Conway-born chain would misroute —
    # bean keys Dijkstra-ness on the ledger major; upstream accepts the
    # combination, bean cannot follow it).
    if (( _gen_idx > _born_idx )); then
      fail "config fork schedule is born in $FORK_BORN but shelley genesis protocolVersion.major $GEN_MAJOR maps to $GEN_ERA: bean keys Dijkstra-ness on the ledger major, so a Dijkstra major on a Conway-born chain would misroute (upstream accepts the combination; bean cannot follow it)"
    fi
    unset _era_idx _born_idx _gen_idx
  fi
fi

# --- network / magic: flag agrees with the genesis, else genesis wins ---
NETWORK="${BEAN_COMPAT_NETWORK:-devnet}"
if (( MAINNET )); then
  NETWORK="mainnet"
  if [[ -n "$MAGIC" && "$MAGIC" != "764824073" ]]; then
    fail "--mainnet conflicts with --testnet-magic $MAGIC (mainnet magic is 764824073)"
  fi
  MAGIC="764824073"
fi
if [[ -n "$MAGIC" ]]; then
  [[ "$MAGIC" =~ ^[0-9]+$ ]] || fail "--testnet-magic: expected a number, got: $MAGIC"
  if [[ -n "${GEN_MAGIC-}" && "$MAGIC" != "$GEN_MAGIC" ]]; then
    fail "--testnet-magic $MAGIC conflicts with shelley genesis networkMagic $GEN_MAGIC"
  fi
else
  MAGIC="${GEN_MAGIC-}"
fi
[[ -n "$MAGIC" ]] || fail "no network magic: the shelley genesis has no networkMagic; pass --testnet-magic (or --mainnet)"

# --- topology -> peers / first upstream (the ONE translator) ---
PEERS=""; FIRST_HOST=""; FIRST_PORT=""
if [[ -n "$TOPOLOGY" ]]; then
  [[ -f "$TOPOLOGY" ]] || fail "--topology not found: $TOPOLOGY"
  PEERS="$(wb_topology_peers "$TOPOLOGY")" \
    || fail "untranslatable topology: $TOPOLOGY"
  if [[ -n "$PEERS" ]]; then
    read -r FIRST_HOST FIRST_PORT <<<"$(wb_peers_first "$PEERS")"
  fi
fi

# --- role policy: bean cannot follow as a pure relay on a snapshot-less net ---
# The multi-peer follow path seeds its per-peer validators from a snapshot or
# the from-genesis producer seed; a keyless peered node fails closed at boot
# (exit 70; guard message abridged here, verbatim text in the handoff).
# Refuse here — before any directory is created or file staged —
# instead of emitting an argv that fails closed at boot. Every bean node in a
# benchmark cluster is a producer with staged pool keys (bulk credentials or
# the kes/vrf/opcert triple); explorer/observer roles stay on cardano-node,
# which needs no seed to relay. See lode/runbooks/wb-boot-smoke.md (Role
# policy). Uses raw key inputs (not staged dirs) so nothing is written first:
# a triple missing files still falls through to the staging checks below.
# (KEYED counts file-triple/bulk inputs only when they survive --non-producing-node;
# a dropped or agent-only key set counts as keyless.)
KEYED=0
if (( ! NONPRODUCING )) && [[ -n "$KES$VRF$OPCERT$BULK" ]]; then
  KEYED=1
fi
if (( NONPRODUCING )) && [[ -n "$PEERS" && -n "$KES$VRF$OPCERT$BULK" ]]; then
  fail "keyless peered node: --non-producing-node drops pool keys, and bean cannot follow as a pure relay on a snapshot-less network; remove the flag (bean has no SIGHUP-to-start-forging) or keep this node on cardano-node"
elif wb_keyless_peered "$PEERS" "$KEYED"; then
  fail "keyless peered node: bean cannot follow as a pure relay on a snapshot-less network (per-peer validators need a snapshot seed or the from-genesis producer seed). A lone --shelley-kes-agent-socket is not a substitute for staged pool keys. Give this node pool keys (--shelley-kes-key/--shelley-vrf-key/--shelley-operational-certificate or --bulk-credentials-file) so it runs as a producer, or keep explorer/relay roles on cardano-node. See lode/runbooks/wb-boot-smoke.md (Role policy)"
fi

# --- warn-ignored flags (no bean equivalent) ---
[[ -z "$HOST_ADDR" && -z "$HOST_IPV6" ]] || warn "--host-addr/--host-ipv6-addr ignored (bean has no N2N bind-address flag; NOT mapped to --metrics-bind)"
(( ! VALIDATE_DB )) || warn "--validate-db ignored (bean has no revalidation flag)"
(( ! P2P )) || warn "--enable-p2p accepted: P2P accessPoints shapes are always merged into --peers (bean runs its own peer logic beyond that)"
if (( NO_MEMPOOL_OVERRIDE )); then
  warn "--no-mempool-capacity-override: no override applied (bean default mempool budget)"
fi

# --- database: <database-path>/bean, refuse cardano-node stores ---
# (split-db: the immutable path IS the store, so it is inspected itself) ---
if (( SPLIT_DB )); then
  # A plain glob, not `compgen -G`: compgen exists only in bash builds with programmable
  # completion, and nixpkgs' non-interactive bash lacks it — the check then failed OPEN.
  _store_files=()
  _old_nullglob="$(shopt -p nullglob || true)"
  shopt -s nullglob
  _store_files=("$IMMUTABLE_DB"/*.chunk "$IMMUTABLE_DB"/*.primary)
  eval "$_old_nullglob"
  if [[ -e "$IMMUTABLE_DB/ledger" || -d "$IMMUTABLE_DB/immutable" ]] \
    || (( ${#_store_files[@]} > 0 )); then
    fail "--immutable-database-path $IMMUTABLE_DB holds a cardano-node chain store; pick a fresh directory, bean keeps its own unified state at <immutable-path>/bean"
  fi
elif [[ -d "$DBPATH/immutable" || -d "$DBPATH/volatile" ]]; then
  fail "--database-path $DBPATH holds a cardano-node chain store (immutable/volatile); pick a fresh directory, bean keeps its own unified state at <database-path>/bean"
fi
DB_DIR="$DBPATH/bean"
mkdir -p "$DB_DIR"

# --- genesis siblings (FIXED names beside --shelley-genesis) ---
cp "$SHELLEY_GEN" "$DB_DIR/shelley-genesis.json"
# A config without ByronGenesisFile must not inherit a previous run's carry-over.
[[ -n "${BYRON_GEN-}" ]] || rm -f "$DB_DIR/byron-genesis.json"
# WB-27: the born-past-Byron chain carries the Byron genesis funds into the Shelley-start UTxO,
# so the vestigial file is staged (not ignored) for the carry-over. The fail-closed checks above
# already rejected every non-vestigial shape, so reaching here with BYRON_GEN set means staged.
if [[ -n "${BYRON_GEN-}" ]]; then
  cp "$BYRON_GEN" "$DB_DIR/byron-genesis.json"
fi
if [[ -n "${CONWAY_GEN-}" && -f "$CONWAY_GEN" ]]; then
  cp "$CONWAY_GEN" "$DB_DIR/conway-genesis.json"
elif (( FORK_COUNT > 0 )); then
  fail "fork-scheduled boot needs the conway genesis: --config ConwayGenesisFile names ${CONWAY_GEN:-nothing} (cardano-node requires the file; bean seeds its Conway parameters and governance from conway-genesis.json)"
else
  warn "no ConwayGenesisFile beside the config (governance seed unseeded, prior behaviour)"
fi
# The alonzo genesis carries the Plutus cost models a fork-scheduled boot
# serves (N2C GetCurrentPParams) and validates scripts with; cardano-node
# requires the file too, so a scheduled boot without it fails. Unscheduled
# (legacy/preset) boots keep the prior behaviour: the key is ignored with a
# warning and bean serves its compiled Conway default.
if (( FORK_COUNT > 0 )); then
  if [[ -n "${ALONZO_GEN-}" ]]; then
    [[ -f "$ALONZO_GEN" ]] || fail "--config AlonzoGenesisFile not found: $ALONZO_GEN"
    cp "$ALONZO_GEN" "$DB_DIR/alonzo-genesis.json"
  else
    fail "fork-scheduled boot needs the alonzo genesis: --config names no AlonzoGenesisFile (bean serves its Plutus cost models from alonzo-genesis.json)"
  fi
elif [[ -n "${ALONZO_GEN-}" ]]; then
  warn "--config AlonzoGenesisFile is ignored (bean reads no Alonzo genesis)"
fi
# The node config itself, staged beside the shelley genesis: the JVM reads the
# Test*HardForkAtEpoch schedule from this sibling (NodeConfigFile convention)
# to infer the same birth era this wrapper just enforced. Staged only for
# fork-scheduled boots. That includes previously-green scheduled boots (a Conway
# or Dijkstra birth with a matching ledger major, e.g. 9-11): they now additionally
# read this sibling (newly honoured keys refuse when malformed), the staged alonzo
# sibling, and the B1/N2C wiring it enables — the intended WB-11 behaviour change,
# pinned by the birth-conway-major10-accepted selftest case. Legacy boots keep
# prior behaviour.
if (( FORK_COUNT > 0 )); then
  # The JVM reads this sibling for the Test*HardForkAtEpoch schedule AND the
  # *GenesisFile pointers (relative to the staged file's own dir). Staging it
  # verbatim broke every relative pointer ("../genesis/..." resolves two
  # directories deeper, under db/bean/, where no genesis/ exists) — the
  # 2026-12-08 ci-test-30m wedge: unreadable genesis files meant no network
  # parameters, so the header-size bound stayed unknown. Rebase relative
  # genesis pointers to absolute against the --config file's dir; absolute
  # pointers, empty/missing keys and every other key pass through unchanged.
  python3 - "$CONFIG" "$DB_DIR/config.json" <<'EOF'
import json, os, sys
src, dst = sys.argv[1], sys.argv[2]
cfg = json.load(open(src))
base = os.path.dirname(os.path.abspath(src))
for k in ("ByronGenesisFile", "ShelleyGenesisFile", "AlonzoGenesisFile",
          "ConwayGenesisFile", "DijkstraGenesisFile"):
    v = cfg.get(k)
    if isinstance(v, str) and v and not os.path.isabs(v):
        cfg[k] = os.path.normpath(os.path.join(base, v))
with open(dst, "w") as f:
    json.dump(cfg, f, indent=2)
    f.write("\n")
EOF
fi
if [[ -n "${DIJKSTRA_GEN-}" ]]; then
  [[ -f "$DIJKSTRA_GEN" ]] || fail "--config DijkstraGenesisFile not found: $DIJKSTRA_GEN"
  cp "$DIJKSTRA_GEN" "$DB_DIR/dijkstra-genesis.json"
else
  DIJKSTRA_SRC="$(dirname "$SHELLEY_GEN")/dijkstra-genesis.json"
  if [[ -f "$DIJKSTRA_SRC" ]]; then
    cp "$DIJKSTRA_SRC" "$DB_DIR/dijkstra-genesis.json"
  fi
fi
if [[ "${GEN_ERA-}" == "Dijkstra" && ! -f "$DB_DIR/dijkstra-genesis.json" ]]; then
  warn "shelley genesis is Dijkstra (major $GEN_MAJOR) but no dijkstra-genesis.json was staged (no DijkstraGenesisFile in --config and none beside the shelley genesis); the boot refuses --leios without it"
fi

# --- keys -> PoolKeys dirs ---
POOLKEY_DIRS=()
if (( ! NONPRODUCING )); then
  if [[ -n "$BULK" ]]; then
    [[ -f "$BULK" ]] || fail "--bulk-credentials-file not found: $BULK"
    [[ -z "$BLS" ]] || fail "--shelley-bls-key with --bulk-credentials-file: give each pool's BLS key as the fourth bulk entry instead"
    POOLKEY_COUNT="$(python3 - "$BULK" "$DB_DIR" <<'EOF'
import json, os, sys
triples = json.load(open(sys.argv[1]))
if not isinstance(triples, list) or not triples:
    raise SystemExit("bulk credentials: expected a non-empty JSON array of [opcert,VRF,KES] triples")
base = os.path.join(sys.argv[2], "pool-keys")
for i, t in enumerate(triples):
    # rc-2026w49: an optional fourth entry is the pool's BLS voting key (one
    # envelope, or an array holding exactly one: bean votes with one key).
    if not isinstance(t, (list, tuple)) or len(t) not in (3, 4):
        raise SystemExit("bulk credentials entry %d: expected [opcert,VRF,KES] or [opcert,VRF,KES,BLS], got %r" % (i, t))
    d = os.path.join(base, "p%d" % i)
    os.makedirs(d, exist_ok=True)
    for env, name in zip(t, ("opcert.cert", "vrf.skey", "kes.skey")):
        with open(os.path.join(d, name), "w") as f:
            json.dump(env, f)
    bls_path = os.path.join(d, "leios-bls.skey")
    if len(t) == 4:
        bls = t[3]
        if isinstance(bls, list):
            if len(bls) != 1:
                raise SystemExit("bulk credentials entry %d: %d BLS keys; bean votes with exactly one key per pool" % (i, len(bls)))
            bls = bls[0]
        if not isinstance(bls, dict) or "cborHex" not in bls:
            raise SystemExit("bulk credentials entry %d: the BLS entry is not a text envelope" % i)
        fd = os.open(bls_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump(bls, f)
    elif os.path.exists(bls_path):
        os.remove(bls_path)  # a previous run's key must not outlive its credentials
print(len(triples))
EOF
)" || fail "--bulk-credentials-file $BULK: malformed credentials (see above)"
    base="$DB_DIR/pool-keys"
    i=0
    while (( i < POOLKEY_COUNT )); do
      POOLKEY_DIRS+=("$base/p$i")
      i=$((i + 1))
    done
    for _staged in "${POOLKEY_DIRS[@]}"; do
      wb_check_pool_triple "$_staged" \
        || fail "staged pool keys incomplete: $_staged"
    done
  elif [[ -n "$KES" || -n "$VRF" || -n "$OPCERT" ]]; then
    [[ -n "$KES" && -n "$VRF" && -n "$OPCERT" ]] \
      || fail "producer triple incomplete: --shelley-kes-key/--shelley-vrf-key/--shelley-operational-certificate are all required together"
    [[ -f "$KES" && -f "$VRF" && -f "$OPCERT" ]] || fail "producer key file not found"
    d="$DB_DIR/pool-keys/p0"
    mkdir -p "$d"
    cp "$KES" "$d/kes.skey"; cp "$VRF" "$d/vrf.skey"; cp "$OPCERT" "$d/opcert.cert"
    wb_check_pool_triple "$d" || fail "staged pool keys incomplete: $d"
    POOLKEY_DIRS+=("$d")
    # rc-2026w49 --shelley-bls-key: the voting key beside the triple; without
    # it the pool forges but never votes (upstream parity). A stale key from a
    # previous run never outlives the flag.
    if [[ -n "$BLS" ]]; then
      [[ -f "$BLS" ]] || fail "--shelley-bls-key not found: $BLS"
      python3 - "$BLS" "$d/leios-bls.skey" <<'EOF_BLS' || fail "--shelley-bls-key $BLS: not one BLS text envelope (bean votes with exactly one key per pool)"
import json, os, sys
doc = json.load(open(sys.argv[1]))
if isinstance(doc, list):
    if len(doc) != 1:
        raise SystemExit("%d BLS keys" % len(doc))
    doc = doc[0]
if not isinstance(doc, dict) or "cborHex" not in doc:
    raise SystemExit("not a text envelope")
fd = os.open(sys.argv[2], os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
with os.fdopen(fd, "w") as f:
    json.dump(doc, f)
EOF_BLS
    else
      rm -f "$d/leios-bls.skey"
    fi
  elif [[ -n "$KES_AGENT" ]]; then
    # Peered input cannot reach here: the role gate above refuses keyless
    # peered mappings, and file keys take the triple branch instead.
    warn "--shelley-kes-agent-socket ignored (bean needs kes.skey on disk); starting as relay"
  fi
else
  if [[ -n "$KES_AGENT" && -z "$KES$VRF$OPCERT$BULK" ]]; then
    warn "--shelley-kes-agent-socket ignored (bean needs kes.skey on disk; never staged, with or without --non-producing-node)"
  fi
  # Peered input with keys cannot reach here either (refused at the role gate);
  # peerless input that discarded keys warns as a relay.
  if [[ -n "$KES" || -n "$VRF" || -n "$OPCERT" || -n "$BULK" ]]; then
    warn "--non-producing-node/--start-as-non-producing-node: producer keys ignored, starting as relay (bean has no SIGHUP-to-start-forging)"
  fi
fi

# --- listen port: explicit --port, else deterministic from the db path ---
if [[ -n "${BEAN_COMPAT_LISTEN-}" ]]; then
  LISTEN="$BEAN_COMPAT_LISTEN"
elif [[ -n "$PORT" ]]; then
  LISTEN="$PORT"
else
  LISTEN=$((30001 + ($(printf '%s' "$DBPATH" | cksum | cut -d' ' -f1) % 20000)))
fi
[[ "$LISTEN" =~ ^[0-9]+$ ]] && (( LISTEN >= 1 && LISTEN <= 65535 )) \
  || fail "listen port out of range 1..65535: $LISTEN"

# --- assemble bean argv (a --target is ALWAYS emitted: named networks only
#     cover preview/preprod/mainnet/leios, so a bare devnet label would boot
#     into NetworkTarget's unknown-network throw) ---
BEAN_BIN="${BEAN_BIN:-cardano-bean}"
BEAN_ARGS=(--network "$NETWORK" --shelley-genesis "$DB_DIR/shelley-genesis.json"
  --db-dir "$DB_DIR" --listen "$LISTEN")
if [[ -n "$SOCKPATH" ]]; then
  BEAN_ARGS+=(--socket "$SOCKPATH")
else
  SOCKPATH="$DB_DIR/node.socket"
  BEAN_ARGS+=(--socket "$SOCKPATH")
fi
if [[ -n "$PEERS" ]]; then
  BEAN_ARGS+=(--peers "$PEERS")
  TARGET="${FIRST_HOST}:${FIRST_PORT}:${MAGIC}"
else
  # Peerless node: no upstream to name, so emit the magic-only peerless target form
  # (the same form bean-bwrap.sh emits unseeded). It fixes the magic without implying any
  # sync source — and without self-dialling the local listen endpoint.
  TARGET="peerless:${MAGIC}"
fi
BEAN_ARGS+=(--target "$TARGET")
if (( ${#POOLKEY_DIRS[@]} > 0 )); then
  joined="$(wb_join_comma "${POOLKEY_DIRS[@]}")"
  BEAN_ARGS+=(--producer --pool-keys "$joined")
fi
if [[ "${GEN_ERA-}" == "Dijkstra" ]]; then
  # The demo wire (LeiosNotify 18 / LeiosFetch 19) is the one cardano-node
  # speaks. Bean's bare --leios default (cip) is bean-to-bean: it opens no Leios
  # protocol on a link to a cardano-node, so no endorser block is ever fetched
  # (body-only folds diverge the ledger), and its inbound links tear down on the
  # peer's first LeiosNotify SDU (w49devnet run 20261204-194520).
  LEIOS_WIRE="${BEAN_COMPAT_LEIOS_WIRE:-demo}"
  case "$LEIOS_WIRE" in
    demo | cip | none) ;;
    *) fail "BEAN_COMPAT_LEIOS_WIRE must be demo, cip or none, got: $LEIOS_WIRE" ;;
  esac
  warn "shelley genesis is Dijkstra (major $GEN_MAJOR): passing --leios --leios-wire $LEIOS_WIRE (bean runs the Dijkstra era only under the flag; demo is the cardano-node Leios wire)"
  BEAN_ARGS+=(--leios --leios-wire "$LEIOS_WIRE")
  # A producer forges endorser blocks and, with a staged BLS key, votes — what
  # a cardano-node producer does on a Leios chain.
  if (( ${#POOLKEY_DIRS[@]} > 0 )) && [[ "$LEIOS_WIRE" != none ]]; then
    BEAN_ARGS+=(--leios-produce)
  fi
elif [[ -n "$BLS" ]]; then
  warn "--shelley-bls-key ignored: the chain is not Dijkstra-born (no Leios voting)"
fi
if [[ -n "$MEMPOOL_OVERRIDE" ]]; then
  warn "--mempool-capacity-override is deprecated upstream (config key MempoolCapacityBytesOverride); mapping to --mempool-capacity-bytes $MEMPOOL_OVERRIDE"
  BEAN_ARGS+=(--mempool-capacity-bytes "$MEMPOOL_OVERRIDE")
fi

# --- one node id, shared by the run manifest and the locli envelope ---
# The workbench loader overwrites the envelope host with the log-manifest
# host, and duplicate hosts collide before that. Use the id it already
# chose, not a new name: start.sh's TRACE_DISPATCHER_LOGGING_HOSTNAME
# (the node spec name), else config TraceOptionNodeName, else the node
# directory. That directory is the parent of --database-path ("db" inside
# the node dir) and the key wb analyse writes into the log manifest.
if [[ -n "${TRACE_DISPATCHER_LOGGING_HOSTNAME-}" ]]; then
  NODE_ID="$TRACE_DISPATCHER_LOGGING_HOSTNAME"
elif [[ -n "${NODE_NAME-}" ]]; then
  NODE_ID="$NODE_NAME"
else
  NODE_ID="$(basename "$(cd "$DBPATH/.." && pwd)")"
fi

# --- tracer flags -> a defined sink, recorded in the run manifest ---
TRACE_MODE=""; TRACE_PATH=""
if [[ -n "$TRACER_ACCEPT" ]]; then TRACE_MODE="accept:$TRACER_ACCEPT"
elif [[ -n "$TRACER_CONNECT" ]]; then TRACE_MODE="connect:$TRACER_CONNECT"
fi
if [[ -n "$TRACE_MODE" ]]; then
  # Wrapper-mode rule: JSON trace lines go to fd 1 (the BEAN_LOCLI_TRACE emitter
  # pointed at stdout), the human log to fd 2. supervisord captures fd 1 into
  # the node's stdout, which is what locli and the healthcheck jqs read.
  TRACE_PATH="stdout"
  export BEAN_LOCLI_TRACE="stdout"
  export TRACE_DISPATCHER_LOGGING_HOSTNAME="$NODE_ID"
  warn "cardano-tracer socket ($TRACE_MODE) mapped to the locli trace sink BEAN_LOCLI_TRACE=stdout TRACE_DISPATCHER_LOGGING_HOSTNAME=$NODE_ID (bean has no cardano-tracer socket)"
fi

# --- run manifest (inputs + resolved sink paths for post-mortems) ---
# Values travel via the environment (never heredoc interpolation: paths may
# carry quotes, backslashes, or newlines that would break a """...""" splice).
WB_MANIFEST_OUT="$DB_DIR/manifest.json" \
WB_MANIFEST_CONFIG="$CONFIG" \
WB_MANIFEST_TOPOLOGY="$TOPOLOGY" \
WB_MANIFEST_DBPATH="$DBPATH" \
WB_MANIFEST_DBDIR="$DB_DIR" \
WB_MANIFEST_SOCKET="$SOCKPATH" \
WB_MANIFEST_NETWORK="$NETWORK" \
WB_MANIFEST_MAGIC="$MAGIC" \
WB_MANIFEST_PEERS="$PEERS" \
WB_MANIFEST_TARGET="$TARGET" \
WB_MANIFEST_TRACEMODE="$TRACE_MODE" \
WB_MANIFEST_TRACESINK="$TRACE_PATH" \
WB_MANIFEST_NODEID="$NODE_ID" \
WB_MANIFEST_SLOT="$SHUTDOWN_SLOT" \
WB_MANIFEST_BLOCK="$SHUTDOWN_BLOCK" \
WB_MANIFEST_IPC="$SHUTDOWN_IPC" \
WB_MANIFEST_MEMPOOL="$MEMPOOL_OVERRIDE" \
WB_MANIFEST_BORN="$FORK_BORN" \
WB_MANIFEST_SCHEDULED="$FORK_COUNT" \
WB_MANIFEST_GENMAJOR="${GEN_MAJOR-}" \
BEAN_COMPAT_RUN_ID="${BEAN_COMPAT_RUN_ID-}" \
python3 - ${POOLKEY_DIRS[@]+"${POOLKEY_DIRS[@]}"} <<'EOF'
import json, os, sys
env = os.environ.get
manifest = {
    "wrapper": "cardano-node.sh (workbench-substitution compat)",
    "runId": env("BEAN_COMPAT_RUN_ID", ""),
    "config": env("WB_MANIFEST_CONFIG", ""),
    "topology": env("WB_MANIFEST_TOPOLOGY", ""),
    "databasePath": env("WB_MANIFEST_DBPATH", ""),
    "dbDir": env("WB_MANIFEST_DBDIR", ""),
    "socket": env("WB_MANIFEST_SOCKET", ""),
    "network": env("WB_MANIFEST_NETWORK", ""),
    "magic": env("WB_MANIFEST_MAGIC", ""),
    "peers": env("WB_MANIFEST_PEERS", ""),
    "target": env("WB_MANIFEST_TARGET", ""),
    "poolKeys": sys.argv[1:],
    "traceMode": env("WB_MANIFEST_TRACEMODE", ""),
    "traceSink": env("WB_MANIFEST_TRACESINK", ""),
    "nodeId": env("WB_MANIFEST_NODEID", ""),
    "shutdownSlot": env("WB_MANIFEST_SLOT", ""),
    "shutdownBlock": env("WB_MANIFEST_BLOCK", ""),
    "shutdownIpc": env("WB_MANIFEST_IPC", ""),
    "mempoolCapacityBytes": env("WB_MANIFEST_MEMPOOL", ""),
    "forkScheduleTriggers": env("WB_MANIFEST_SCHEDULED", ""),
    "birthEra": env("WB_MANIFEST_BORN", ""),
    "genesisProtocolMajor": env("WB_MANIFEST_GENMAJOR", ""),
}
json.dump(manifest, open(env("WB_MANIFEST_OUT"), "w"), indent=2)
EOF

# --- dry run (self-test): print, never launch ---
# A +RTS -N<X> mapping shows as an `env BEAN_JAVA_OPTS=...` prefix: the same
# variable the real path exports below, so the mapping is pinned in goldens.
if [[ "${BEAN_COMPAT_DRY_RUN-}" == "1" ]]; then
  if [[ -n "$RTS_NCPU" ]]; then
    printf 'exec env'
    printf ' %q' "BEAN_JAVA_OPTS=$BEAN_JAVA_OPTS"
  else
    printf 'exec'
  fi
  printf ' %q' "$BEAN_BIN" run-node "${BEAN_ARGS[@]}"
  printf '\n'
  exit 0
fi

# --- N2C tip poller for --shutdown-on-slot/block-synced: SIGTERMs bean ---
# Touches $6 (the watcher-fired flag) before stopping bean, so the launch
# block exits 0 for a watcher-triggered stop instead of 143. Consecutive
# query failures warn after $BEAN_COMPAT_TIP_FAIL_WARN (default 3): on
# Dijkstra nets cardano-cli cannot query the ledger and fails silently
# under 2>/dev/null, so a streak means "wrong tool", not "node down".
tip_watcher() {
  local bean_pid="$1" sock="$2" net_args="$3" want_slot="$4" want_block="$5" flag="$6"
  local poll="${BEAN_COMPAT_TIP_POLL_SECONDS:-5}"
  local warn_after="${BEAN_COMPAT_TIP_FAIL_WARN:-3}"
  [[ "$warn_after" =~ ^[0-9]+$ ]] || warn_after=3
  local fails=0
  while kill -0 "$bean_pid" 2>/dev/null; do
    # shellcheck disable=SC2086
    if tip_out="$(cardano-cli query tip --socket-path "$sock" $net_args 2>/dev/null)"; then
      fails=0
      read -r got_slot got_block <<<"$(python3 -c \
        'import json,sys
try:
    t = json.load(sys.stdin)
except Exception:
    t = {}
def num(v):
    return v if isinstance(v, int) and not isinstance(v, bool) else -1
print(num(t.get("slot", -1)), num(t.get("block", -1)))' <<<"$tip_out")"
      if [[ -n "$want_slot" && "$got_slot" != "-1" ]] && (( got_slot >= want_slot )); then
        touch "$flag"
        mark_term_requested
        kill -TERM "$bean_pid" 2>/dev/null || true
        return 0
      fi
      if [[ -n "$want_block" && "$got_block" != "-1" ]] && (( got_block >= want_block )); then
        touch "$flag"
        mark_term_requested
        kill -TERM "$bean_pid" 2>/dev/null || true
        return 0
      fi
    else
      fails=$((fails + 1))
      if (( fails == warn_after )); then
        warn "cardano-cli query tip failed $fails times consecutively (socket $sock); the node may be down — but on Dijkstra/Leios nets cardano-cli cannot query the ledger and fails silently under 2>/dev/null, so verify the tip with bean-wallet (WalletCliMain) before trusting the failure"
      fi
    fi
    sleep "$poll" || return 0
  done
}

# --- launch: exec on the common path, supervise when a watcher is needed ---
if [[ -z "$SHUTDOWN_IPC" && -z "$SHUTDOWN_SLOT" && -z "$SHUTDOWN_BLOCK" ]]; then
  exec "$BEAN_BIN" run-node "${BEAN_ARGS[@]}"
fi

if [[ -n "$SHUTDOWN_SLOT" || -n "$SHUTDOWN_BLOCK" ]]; then
  command -v cardano-cli >/dev/null 2>&1 \
    || fail "--shutdown-on-slot/block-synced needs cardano-cli on PATH to poll the N2C tip"
fi

TERM_REQ="$DB_DIR/.term-requested-$$"
rm -f "$TERM_REQ"
# Every path that asks bean to die records WHEN (first writer wins, so the
# grace window never restarts): the trap below and both watchers. The re-wait
# loop consults it and escalates to SIGKILL after the grace period, so a bean
# that ignores SIGTERM (hung JVM shutdown hooks) cannot stall a benchmark slot
# forever. Default 120s; override for tests with BEAN_COMPAT_TERM_GRACE_SECONDS.
# Supervised mode only: without any --shutdown-* flag the launch execs the
# bean directly, so no shim exists to escalate and the bean's own disposition
# on TERM stands.
GRACE="${BEAN_COMPAT_TERM_GRACE_SECONDS:-120}"
mark_term_requested() {
  [[ -f "$TERM_REQ" ]] || date +%s >"$TERM_REQ" 2>/dev/null || true
}
forward_term() {
  mark_term_requested
  kill -TERM "$BEAN_PID" 2>/dev/null || true
}
# Trap before launch: a TERM in the gap between spawn and trap setup would
# otherwise kill the shim and orphan bean holding its ports.
trap forward_term TERM INT
"$BEAN_BIN" run-node "${BEAN_ARGS[@]}" &
BEAN_PID=$!
WATCHERS=()
WATCHER_FLAG="$DB_DIR/.watcher-fired-$$"
rm -f "$WATCHER_FLAG"
if [[ -n "$SHUTDOWN_IPC" ]]; then
  (
    # shellcheck disable=SC2091
    while read -r -u "$SHUTDOWN_IPC" _; do :; done 2>/dev/null || true
    touch "$WATCHER_FLAG"
    mark_term_requested
    kill -TERM "$BEAN_PID" 2>/dev/null || true
  ) &
  WATCHERS+=($!)
fi
if [[ -n "$SHUTDOWN_SLOT" || -n "$SHUTDOWN_BLOCK" ]]; then
  if (( MAINNET )); then TIP_NET="--mainnet"; else TIP_NET="--testnet-magic $MAGIC"; fi
  tip_watcher "$BEAN_PID" "$SOCKPATH" "$TIP_NET" "$SHUTDOWN_SLOT" "$SHUTDOWN_BLOCK" "$WATCHER_FLAG" &
  WATCHERS+=($!)
fi
RC=0
wait "$BEAN_PID" || RC=$?
# A trapped TERM/INT interrupts wait(1) at once (143) while bean is still
# shutting down: keep waiting until bean actually exits so the shim outlives
# it. The wait is bounded by the TERM grace: once WE asked bean to die (trap
# or watcher recorded TERM_REQ), a bean still alive after $GRACE seconds gets
# SIGKILL, so a hung JVM cannot stall a benchmark slot forever. A bean that
# exits on its own never enters this loop armed (kill -0 fails at once).
while kill -0 "$BEAN_PID" 2>/dev/null; do
  _elapsed=-1
  _req=$(cat "$TERM_REQ" 2>/dev/null || true)
  if [[ "$_req" =~ ^[0-9]+$ ]]; then
    _elapsed=$(( $(date +%s) - _req ))
  fi
  if (( _elapsed >= 0 && _elapsed >= GRACE )); then
    warn "bean ignored SIGTERM for ${GRACE}s; sending SIGKILL (TERM grace elapsed)"
    kill -KILL "$BEAN_PID" 2>/dev/null || true
    break
  fi
  sleep 1 || true
done
unset _elapsed _req
# Reaped-status pattern: if bean exited between the interrupted wait and the
# kill -0 probe, bash already reaped it, the loop is skipped, and RC still
# holds the trap's 143. One final unconditional wait recovers the remembered
# status of the reaped job, so a clean bean exit is reported as its own code.
RC=0
wait "$BEAN_PID" || RC=$?
trap - TERM INT
for _w in ${WATCHERS[@]+"${WATCHERS[@]}"}; do
  kill "$_w" 2>/dev/null || true
done
for _w in ${WATCHERS[@]+"${WATCHERS[@]}"}; do
  wait "$_w" 2>/dev/null || true
done
# A watcher-triggered stop (bean died of the watcher's SIGTERM) is a clean
# shutdown: exit 0, not 143. Any other SIGTERM death keeps 143, and a crash
# keeps its own code even if a watcher fired alongside it.
if [[ -f "$WATCHER_FLAG" ]] && (( RC == 143 )); then
  RC=0
fi
rm -f "$WATCHER_FLAG" "$TERM_REQ"
exit "$RC"
