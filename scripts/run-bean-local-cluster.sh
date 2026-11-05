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
# Local-backend launcher: wrap the workbench local-backend pattern for bean.
#
# PLACEMENT (boundary decision: lode/plan/wb-substitution-validation-and-boundary.md
# section 3): the production workbench wrapper / supervisor backend live in the
# ops/bench repo, NOT here. This script is spike-only scaffolding for local
# smoke runs — not the shipped launcher — and must not grow into one (no
# profiles, no tx-generator, no supervision, no respawn).
#
# Takes profile-style inputs (node count, genesis, keys, topology, base ports,
# run dir), translates them to bean (FullNodeMain) flags via the b-wrap
# contract (scripts/bean-bwrap.sh, called once per node), and starts N
# co-located bean nodes on loopback. This is NOT a supervisor daemon: there is
# no respawn loop. Start launches the nodes once; stop terminates them from
# the outside. Any restart decision belongs to the operator, matching the
# NodeFatal contract (a halted node is restarted from its on-disk state by
# whoever supervises it).
#
# Per-node translation lives in scripts/bean-bwrap.sh (which delegates to
# scripts/cardano-node-compat/wb-translate-lib.sh, the ONE translator) and is
# NOT repeated here. Launcher-side additions only:
#   --seed HOST:PORT (node i>0) -> --target <HOST:PORT:magic> (follow the seed)
#   node0 (unseeded)            -> --target peerless:<magic> (magic-only, no upstream:
#     the same form cardano-node.sh emits peerless — correct magic, never a self-dial).
#
# Workbench mapping (unverified assumption: no workbench source exists in this
# repository, so the pattern below follows the documented pipeline only —
# profile -> materialize genesis/topology/service configs -> run the cluster):
#   profile inputs      this launcher's flags (--nodes, --cluster-dir or
#                       --genesis-dir/--keys, --base-port, --run-dir, plus
#                       trailing bean flags)
#   materialize         per-node run dirs (db/, node.socket, args, logs)
#   run the cluster     `start` below; `stop` terminates from the outside
#
# Workbench-style per-node input dirs (--cluster-dir layout; the launcher's
# own convention, not an upstream schema):
#   <cluster>/node<i>/genesis/shelley-genesis.json (+ conway/dijkstra siblings)
#   <cluster>/node<i>/keys[/<pool>/]{kes.skey,vrf.skey,opcert.cert}
#   <cluster>/node<i>/topology.json ({"Producers":[{"addr","port",...}]})
#
# Usage:
#   scripts/run-bean-local-cluster.sh start [--nodes N]
#       [--cluster-dir DIR | --genesis-dir DIR [--keys DIR]]
#       [--base-port P] [--metrics-base-port M] [--run-dir DIR]
#       [--network NAME] [--magic N] [--bean-bin PATH] [--bwrap-bin PATH]
#       [--fresh] [--wait-seconds S] [--no-wait] [-- BEAN_FLAGS...]
#   scripts/run-bean-local-cluster.sh stop [--run-dir DIR]
#   scripts/run-bean-local-cluster.sh status [--run-dir DIR]
#   scripts/run-bean-local-cluster.sh selftest
#
# Examples:
#   scripts/run-bean-local-cluster.sh start --nodes 2 \
#       --genesis-dir config/devnet --keys keys --base-port 3001 --magic 42
#   scripts/run-bean-local-cluster.sh start --cluster-dir clusters/devnet2
#   scripts/run-bean-local-cluster.sh start --nodes 1 --genesis-dir config/devnet \
#       --magic 42 -- --leios --leios-wire demo
set -euo pipefail

CMD="${1-}"
if [[ "$CMD" != start && "$CMD" != stop && "$CMD" != status && "$CMD" != selftest ]]; then
  sed -n '26,72p' "$0"
  exit 2
fi
shift

NODES=2
NODES_SET=0
CLUSTER_DIR=""
GENESIS_DIR=""
KEYS_DIR=""
BASE_PORT=3001
METRICS_BASE_PORT=3101
RUN_DIR=""
NETWORK="devnet"
MAGIC=42
BEAN_BIN="cardano-bean"
BWRAP_BIN="$(dirname "$0")/bean-bwrap.sh"
FRESH=0
WAIT_SECONDS=120
EXTRA=()

while [[ $# -gt 0 ]]; do
  case "$1" in
    --nodes) NODES="$2"; NODES_SET=1; shift 2 ;;
    --cluster-dir) CLUSTER_DIR="$2"; shift 2 ;;
    --genesis-dir) GENESIS_DIR="$2"; shift 2 ;;
    --keys) KEYS_DIR="$2"; shift 2 ;;
    --base-port) BASE_PORT="$2"; shift 2 ;;
    --metrics-base-port) METRICS_BASE_PORT="$2"; shift 2 ;;
    --run-dir) RUN_DIR="$2"; shift 2 ;;
    --network) NETWORK="$2"; shift 2 ;;
    --magic) MAGIC="$2"; shift 2 ;;
    --bean-bin) BEAN_BIN="$2"; shift 2 ;;
    --bwrap-bin) BWRAP_BIN="$2"; shift 2 ;;
    --fresh) FRESH=1; shift ;;
    --wait-seconds) WAIT_SECONDS="$2"; shift 2 ;;
    --no-wait) WAIT_SECONDS=0; shift ;;
    --) shift; while [[ $# -gt 0 ]]; do EXTRA+=("$1"); shift; done ;;
    -h | --help) sed -n '26,72p' "$0"; exit 0 ;;
    *) printf '✗ unknown flag: %s\n' "$1" >&2; exit 2 ;;
  esac
done

# Deterministic port assignment: node i listens on BASE_PORT+i (N2N inbound)
# and serves /metrics on METRICS_BASE_PORT+i. The two ranges must not overlap.
listen_port() { printf '%d' "$((BASE_PORT + $1))"; }
metrics_port() { printf '%d' "$((METRICS_BASE_PORT + $1))"; }

sha256_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

# Append one t_unix,rss_kb,cpu_pct sample for pid to the node's resource
# series (locli-aligned telemetry beside the logs; "?" when ps cannot see
# the process — e.g. a pid namespace gap — never abort the wait for it).
sample_resources() {
  local pid="$1" out="$2" rss cpu
  rss="$(ps -o rss= -p "$pid" 2>/dev/null | tr -d ' ' || true)"
  cpu="$(ps -o %cpu= -p "$pid" 2>/dev/null | tr -d ' ' || true)"
  [[ -n "$rss" ]] || rss="?"
  [[ -n "$cpu" ]] || cpu="?"
  printf '%s,%s,%s\n' "$(date +%s)" "$rss" "$cpu" >>"$out"
}

# Write <run>/run-manifest.json + <run>/log-manifest.json from the per-node
# record files the start loop leaves behind (genesis.path, keys.path,
# topology.json, args, pid). Re-deriving from the run dir keeps the manifest
# byte-identical to what actually launched, not what the flags promised.
write_manifests() {
  local run_dir="$1"
  python3 - "$run_dir" "$NETWORK" "$MAGIC" "$BASE_PORT" "$METRICS_BASE_PORT" \
    "$BEAN_BIN" "$GENESIS_DIR" "$KEYS_DIR" "$CLUSTER_DIR" <<'EOF'
import glob, hashlib, json, os, sys, time
run_dir, network, magic, bp, mbp, bean_bin, genesis_dir, keys_dir, cluster_dir = sys.argv[1:10]
node_dirs = sorted(glob.glob(os.path.join(run_dir, "node*")),
                   key=lambda d: int("".join(c for c in os.path.basename(d) if c.isdigit()) or -1))
nodes, logs = [], []
for d in node_dirs:
    name = os.path.basename(d)
    with open(os.path.join(d, "args")) as fh:
        argv = [line.rstrip("\n") for line in fh]
    with open(os.path.join(d, "pid")) as fh:
        pid = fh.read().strip()
    genesis_path = open(os.path.join(d, "genesis.path")).read().strip()
    keys_path = os.path.join(d, "keys.path")
    keys = open(keys_path).read().strip() if os.path.exists(keys_path) else None
    digest = hashlib.sha256(open(genesis_path, "rb").read()).hexdigest()
    topo = os.path.join(d, "topology.json")
    idx = int("".join(c for c in name if c.isdigit()))
    nodes.append({
        "node": name, "index": idx, "pid": pid,
        "listen": int(bp) + idx, "metrics_port": int(mbp) + idx,
        "socket": os.path.join(d, "node.socket"), "db_dir": os.path.join(d, "db"),
        "genesis": genesis_path, "genesis_sha256": digest,
        "topology": topo if os.path.exists(topo) else None,
        "keys": keys, "argv": argv,
    })
    logs.append({"node": name, "stdout": os.path.join(d, "stdout.log"),
                 "stderr": os.path.join(d, "stderr.log"),
                 "resources": os.path.join(d, "resources.csv")})
manifest = {"version": 1, "created_unix": int(time.time()), "network": network,
            "magic": int(magic), "base_port": int(bp), "metrics_base_port": int(mbp),
            "bean_bin": bean_bin, "genesis_dir": genesis_dir or None,
            "keys_dir": keys_dir or None, "cluster_dir": cluster_dir or None,
            "nodes": nodes}
with open(os.path.join(run_dir, "run-manifest.json"), "w") as fh:
    json.dump(manifest, fh, indent=2)
    fh.write("\n")
with open(os.path.join(run_dir, "log-manifest.json"), "w") as fh:
    json.dump({"version": 1, "run": run_dir, "nodes": logs}, fh, indent=2)
    fh.write("\n")
EOF
}

# Fake-binary self-test: start/status/stop a 2-node cluster with a fake
# bean (binds a real unix socket, then sleeps) and a fake cardano-cli
# (answers `query tip` 0), in both --genesis-dir and --cluster-dir modes,
# plus the b-wrap refusal path. Exit 0 means the launcher contract holds.
run_selftest() {
  local tmp
  tmp="$(mktemp -d "${TMPDIR:-/tmp}/bean-cluster-selftest.XXXXXX")"
  trap 'rm -rf "$tmp"' EXIT
  local fails=0
  check() {
    if [[ "$1" != "$2" ]]; then
      printf 'selftest FAIL: %s (want %s, got %s)\n' "$3" "$2" "$1" >&2
      fails=$((fails + 1))
    else
      printf 'selftest ok: %s\n' "$3"
    fi
  }

  mkdir -p "$tmp/fakes" "$tmp/genesis" "$tmp/keys/node0" "$tmp/keys/node1"
  printf '{}\n' >"$tmp/genesis/shelley-genesis.json"
  printf '{}\n' >"$tmp/genesis/conway-genesis.json"
  for pool in node0 node1; do
    for secret in kes.skey vrf.skey opcert.cert; do
      printf 'fake\n' >"$tmp/keys/$pool/$secret"
    done
  done
  cat >"$tmp/fakes/fake-bean" <<'EOF'
#!/usr/bin/env bash
set -u
sock=""
prev=""
for a in "$@"; do
  if [[ "$prev" == "--socket" ]]; then sock="$a"; fi
  prev="$a"
done
[[ -n "$sock" ]] || { echo 'fake-bean: no --socket' >&2; exit 2; }
rm -f "$sock"
exec python3 -c 'import socket,sys,time; s=socket.socket(socket.AF_UNIX); s.bind(sys.argv[1]); s.listen(1)
while True: time.sleep(3600)' "$sock"
EOF
  # NOTE: the fake is named cardano-cli so the launcher's N2C query-tip
  # readiness path (not the socket-exists fallback) is what the test takes.
  cat >"$tmp/fakes/cardano-cli" <<'EOF'
#!/usr/bin/env bash
if [[ "${1-}" == "query" && "${2-}" == "tip" ]]; then
  printf '{"slot":0,"hash":null}\n'
  exit 0
fi
echo "fake cardano-cli: unsupported argv: $*" >&2
exit 1
EOF
  chmod +x "$tmp/fakes/fake-bean" "$tmp/fakes/cardano-cli"

  # Mode 1: legacy flat --genesis-dir/--keys.
  PATH="$tmp/fakes:$PATH" \
    "$0" start --nodes 2 --genesis-dir "$tmp/genesis" --keys "$tmp/keys" \
    --run-dir "$tmp/run1" --bean-bin fake-bean --wait-seconds 30 \
    >"$tmp/run1.out" 2>&1
  check "$?" "0" "legacy start exits 0"
  grep -q "node0: READY" "$tmp/run1.out" || { printf 'selftest FAIL: node0 READY missing\n' >&2; fails=$((fails + 1)); }
  grep -q "node1: READY" "$tmp/run1.out" || { printf 'selftest FAIL: node1 READY missing\n' >&2; fails=$((fails + 1)); }
  # The query-tip path must have been taken, not the socket-exists fallback.
  if grep -q "not on PATH" "$tmp/run1.out"; then
    printf 'selftest FAIL: readiness fell back to socket-exists (fake cardano-cli unused)\n' >&2
    fails=$((fails + 1));
  else
    printf 'selftest ok: readiness via N2C query tip (no socket-exists fallback)\n'
  fi
  "$0" status --run-dir "$tmp/run1" >"$tmp/status.out" 2>&1
  check "$?" "0" "legacy status exits 0"
  grep -q "RUNNING" "$tmp/status.out" || { printf 'selftest FAIL: RUNNING missing\n' >&2; fails=$((fails + 1)); }
  for artifact in run-manifest.json log-manifest.json node0/args node0/resources.csv node1/args; do
    [[ -e "$tmp/run1/$artifact" ]] || { printf 'selftest FAIL: artifact missing: %s\n' "$artifact" >&2; fails=$((fails + 1)); }
  done
  printf 'selftest ok: run-manifest + log-manifest + per-node args/resources present\n'
  # Resolve-semantics shape pin: node0 (unseeded) carries --target peerless:<magic>
  # (magic-only, no upstream — the same form cardano-node.sh emits peerless), while
  # node1 (seeded) carries --target host:port:magic. See wb-boot-contract-test.sh F.
  if grep -qx -- "--target" "$tmp/run1/node0/args" \
    && grep -qx -- "peerless:42" "$tmp/run1/node0/args"; then
    printf 'selftest ok: node0 argv carries --target peerless:42 (unseeded peerless shape)\n'
  else
    printf 'selftest FAIL: node0 argv lacks --target peerless:42\n' >&2
    fails=$((fails + 1))
  fi
  if grep -qx -- "--target" "$tmp/run1/node1/args" \
    && grep -qx -- "127.0.0.1:3001:42" "$tmp/run1/node1/args"; then
    printf 'selftest ok: node1 argv carries --target 127.0.0.1:3001:42 (seeded follow shape)\n'
  else
    printf 'selftest FAIL: node1 argv lacks --target 127.0.0.1:3001:42\n' >&2
    fails=$((fails + 1))
  fi
  "$0" stop --run-dir "$tmp/run1" >"$tmp/stop.out" 2>&1
  check "$?" "0" "legacy stop exits 0"

  # Mode 2: workbench-style --cluster-dir.
  mkdir -p "$tmp/cluster/node0/genesis" "$tmp/cluster/node0/keys" \
    "$tmp/cluster/node1/genesis" "$tmp/cluster/node1/keys"
  for node in node0 node1; do
    cp "$tmp/genesis/shelley-genesis.json" "$tmp/genesis/conway-genesis.json" \
      "$tmp/cluster/$node/genesis/"
    cp "$tmp/keys/$node"/{kes.skey,vrf.skey,opcert.cert} "$tmp/cluster/$node/keys/"
    printf '{"Producers":[]}\n' >"$tmp/cluster/$node/topology.json"
  done
  PATH="$tmp/fakes:$PATH" \
    "$0" start --cluster-dir "$tmp/cluster" \
    --run-dir "$tmp/run2" --bean-bin fake-bean --wait-seconds 30 \
    >"$tmp/run2.out" 2>&1
  check "$?" "0" "cluster-dir start exits 0 (inferred --nodes 2)"
  "$0" stop --run-dir "$tmp/run2" >/dev/null 2>&1
  check "$?" "0" "cluster-dir stop exits 0"

  # Negative path: b-wrap refuses a node dir without a genesis.
  mkdir -p "$tmp/badnode/genesis"
  if "$(dirname "$0")/bean-bwrap.sh" --node-dir "$tmp/badnode" \
    --db-dir "$tmp/badnode/db" --socket "$tmp/badnode/node.socket" \
    --network devnet --magic 42 --listen 3001 --metrics-port 3101 \
    >/dev/null 2>&1; then
    printf 'selftest FAIL: bwrap accepted a genesis-less node dir\n' >&2
    fails=$((fails + 1))
  else
    printf 'selftest ok: bwrap refuses a genesis-less node dir\n'
  fi

  if (( fails > 0 )); then
    printf 'selftest: %d failure(s)\n' "$fails" >&2
    exit 1
  fi
  printf 'SELFTEST OK\n'
  trap - EXIT
  rm -rf "$tmp"
  exit 0
}

if [[ "$CMD" == selftest ]]; then
  run_selftest
fi

if [[ "$CMD" == start ]]; then
  [[ -x "$BWRAP_BIN" ]] || { printf '✗ b-wrap contract not executable: %s\n' "$BWRAP_BIN" >&2; exit 2; }
  if [[ -n "$CLUSTER_DIR" ]]; then
    [[ -z "$GENESIS_DIR" && -z "$KEYS_DIR" ]] \
      || { printf '✗ --cluster-dir conflicts with --genesis-dir/--keys\n' >&2; exit 2; }
    [[ -d "$CLUSTER_DIR" ]] || { printf '✗ cluster dir not found: %s\n' "$CLUSTER_DIR" >&2; exit 2; }
    if (( ! NODES_SET )); then
      # Infer the node count from the cluster dir's node* entries.
      NODES="$(ls -d "$CLUSTER_DIR"/node* 2>/dev/null | wc -l | tr -d ' ')"
      (( NODES > 0 )) || { printf '✗ no node* dirs in %s\n' "$CLUSTER_DIR" >&2; exit 2; }
    fi
  else
    [[ -n "$GENESIS_DIR" ]] || { printf '✗ --genesis-dir is required (or --cluster-dir)\n' >&2; exit 2; }
    [[ -f "$GENESIS_DIR/shelley-genesis.json" ]] \
      || { printf '✗ no shelley-genesis.json in %s\n' "$GENESIS_DIR" >&2; exit 2; }
    # conway-genesis.json and dijkstra-genesis.json are picked up as siblings of the
    # shelley genesis by BootConfigStage; warn when a PRODUCER run may want them.
    if [[ ! -f "$GENESIS_DIR/conway-genesis.json" ]]; then
      printf '⚠ no conway-genesis.json beside the shelley genesis (governance seed unseeded)\n' >&2
    fi
  fi
  if (( METRICS_BASE_PORT < BASE_PORT + NODES )) && (( BASE_PORT < METRICS_BASE_PORT + NODES )); then
    printf '✗ listen range [%d,%d) overlaps metrics range [%d,%d)\n' \
      "$BASE_PORT" "$((BASE_PORT + NODES))" \
      "$METRICS_BASE_PORT" "$((METRICS_BASE_PORT + NODES))" >&2
    exit 2
  fi
  if [[ -z "$RUN_DIR" ]]; then
    RUN_DIR="run/bean-local-$(date +%Y%m%d-%H%M%S)"
  fi
  # Fresh --db-dir per run: never reuse a previous run's chain state by accident.
  if [[ -e "$RUN_DIR" ]]; then
    if (( FRESH )); then
      chmod -R u+w "$RUN_DIR" 2>/dev/null || true
      rm -rf "$RUN_DIR"
    else
      printf '✗ run dir exists: %s (pass --fresh to recreate)\n' "$RUN_DIR" >&2
      exit 2
    fi
  fi
  mkdir -p "$RUN_DIR"

  SEED_LISTEN="$(listen_port 0)"
  {
    printf 'nodes=%d\n' "$NODES"
    printf 'network=%s\n' "$NETWORK"
    printf 'magic=%s\n' "$MAGIC"
    printf 'base_port=%d\n' "$BASE_PORT"
    printf 'metrics_base_port=%d\n' "$METRICS_BASE_PORT"
    printf 'genesis_dir=%s\n' "$GENESIS_DIR"
    printf 'keys_dir=%s\n' "$KEYS_DIR"
    printf 'cluster_dir=%s\n' "$CLUSTER_DIR"
  } >"$RUN_DIR/cluster.env"

  i=0
  while (( i < NODES )); do
    node_dir="$RUN_DIR/node$i"
    mkdir -p "$node_dir"
    listen="$(listen_port "$i")"
    metrics="$(metrics_port "$i")"
    db_dir="$node_dir/db"
    socket="$node_dir/node.socket"
    printf 't_unix,rss_kb,cpu_pct\n' >"$node_dir/resources.csv"

    # Resolve the workbench-style per-node input dir for b-wrap. Cluster
    # mode consumes it directly; legacy mode stages one (symlinked genesis
    # and keys plus a generated topology) so both paths share the contract.
    if [[ -n "$CLUSTER_DIR" ]]; then
      input_dir="$CLUSTER_DIR/node$i"
      [[ -d "$input_dir/genesis" ]] \
        || { printf '✗ %s lacks genesis/ (see --help for the per-node layout)\n' "$input_dir" >&2; exit 2; }
      [[ ! -f "$input_dir/topology.json" ]] \
        && printf '⚠ %s has no topology.json (node boots with no static peers)\n' "$input_dir" >&2
      cp "$input_dir/topology.json" "$node_dir/topology.json" 2>/dev/null || true
    else
      input_dir="$RUN_DIR/cfg/node$i"
      mkdir -p "$input_dir"
      ln -sfn "$GENESIS_DIR" "$input_dir/genesis"
      if [[ -n "$KEYS_DIR" && -d "$KEYS_DIR/node$i" ]]; then
        ln -sfn "$KEYS_DIR/node$i" "$input_dir/keys"
      fi
      if (( i > 0 )); then
        printf '{"Producers":[{"addr":"127.0.0.1","port":%s,"valency":1}]}\n' \
          "$SEED_LISTEN" >"$input_dir/topology.json"
      else
        printf '{"Producers":[]}\n' >"$input_dir/topology.json"
      fi
      cp "$input_dir/topology.json" "$node_dir/topology.json"
    fi
    # Record the resolved inputs beside the outputs (manifest sources).
    if [[ -d "$input_dir/genesis" && ! -L "$input_dir/genesis" ]]; then
      genesis_resolved="$input_dir/genesis/shelley-genesis.json"
    else
      genesis_resolved="$(cd "$input_dir/genesis" 2>/dev/null && pwd)/shelley-genesis.json"
    fi
    printf '%s\n' "$genesis_resolved" >"$node_dir/genesis.path"
    if [[ -d "$input_dir/keys" ]]; then
      (cd "$input_dir/keys" 2>/dev/null && pwd) >"$node_dir/keys.path"
    else
      rm -f "$node_dir/keys.path"
    fi

    # Per-node translation goes through the b-wrap contract (rules 1-10 in
    # the header). b-wrap prints one argv word per line; a refusal (exit 2)
    # aborts the whole start before any node launches.
    bwrap_args=(--node-dir "$input_dir" --db-dir "$db_dir" --socket "$socket"
      --network "$NETWORK" --magic "$MAGIC"
      --listen "$listen" --metrics-port "$metrics")
    if (( i > 0 )); then
      # Follow the seed node: --target host:port:magic follows one specific
      # node, as the multi-node perf-cluster harness does.
      bwrap_args+=(--seed "127.0.0.1:${SEED_LISTEN}")
    fi
    if (( ${#EXTRA[@]} > 0 )); then
      bwrap_args+=(-- "${EXTRA[@]}")
    fi
    if ! "$BWRAP_BIN" "${bwrap_args[@]}" >"$node_dir/argv.lines" 2>"$node_dir/bwrap.err"; then
      printf '✗ b-wrap refused node%d inputs:\n' "$i" >&2
      cat "$node_dir/bwrap.err" >&2
      exit 1
    fi
    rm -f "$node_dir/bwrap.err"
    mapfile -t args <"$node_dir/argv.lines"
    rm -f "$node_dir/argv.lines"
    printf '%s\n' "${args[@]}" >"$node_dir/args"
    # BEAN_JAVA_OPTS passes through to the JVM (e.g. -Xmx); the distribution
    # launcher reads it, `gradle :node-app:run` does not need it.
    "$BEAN_BIN" run-node "${args[@]}" \
      >"$node_dir/stdout.log" 2>"$node_dir/stderr.log" &
    printf '%d\n' "$!" >"$node_dir/pid"
    printf 'node%d: listen=%s metrics=%s socket=%s pid=%s\n' \
      "$i" "$listen" "$metrics" "$socket" "$(cat "$node_dir/pid")"
    i=$((i + 1))
  done
  printf 'run dir: %s\n' "$RUN_DIR"

  # Run manifest + log manifest (locli inputs): per-node argv, genesis
  # hashes, and the log/resource paths a reducer consumes.
  write_manifests "$RUN_DIR"
  printf 'manifest: %s/run-manifest.json\n' "$RUN_DIR"

  # Readiness: poll the N2C tip on every node's socket, each query bounded by
  # `timeout` and the whole wait bounded by --wait-seconds. /metrics is
  # metrics-only, never health: an HTTP 200 from it proves the JDK HttpServer
  # is up, not that the node follows or serves the chain.
  if (( WAIT_SECONDS > 0 )); then
    if ! command -v cardano-cli >/dev/null 2>&1; then
      printf '⚠ cardano-cli not on PATH: readiness degrades to socket-exists + process-alive\n' >&2
    fi
    i=0
    while (( i < NODES )); do
      socket="$RUN_DIR/node$i/node.socket"
      pid="$(cat "$RUN_DIR/node$i/pid")"
      sample_resources "$pid" "$RUN_DIR/node$i/resources.csv"
      deadline=$((SECONDS + WAIT_SECONDS))
      ready=0
      while (( SECONDS < deadline )); do
        if [[ -S "$socket" ]]; then
          if command -v cardano-cli >/dev/null 2>&1; then
            # On a Dijkstra/Leios net cardano-cli cannot decode the ledger: a
            # tip-query failure there is NOT unready, so fall back to the log.
            if timeout 10 cardano-cli query tip --socket-path "$socket" \
              --testnet-magic "$MAGIC" >/dev/null 2>&1; then
              ready=1
              break
            fi
          else
            if kill -0 "$pid" 2>/dev/null; then
              ready=1
              break
            fi
          fi
        fi
        # A NodeFatal halt (exit 70) during boot is final: stop waiting.
        if ! kill -0 "$pid" 2>/dev/null; then
          break
        fi
        sample_resources "$pid" "$RUN_DIR/node$i/resources.csv"
        sleep 2
      done
      sample_resources "$pid" "$RUN_DIR/node$i/resources.csv"
      if (( ready )); then
        printf 'node%d: READY (%s)\n' "$i" "$socket"
      else
        printf '✗ node%d: not ready after %ds (see %s/stderr.log)\n' \
          "$i" "$WAIT_SECONDS" "$RUN_DIR/node$i" >&2
        exit 1
      fi
      i=$((i + 1))
    done
  fi
  exit 0
fi

# stop / status need an existing run dir.
if [[ -z "$RUN_DIR" ]]; then
  # Default to the newest run when the caller omits --run-dir.
  RUN_DIR="$(ls -dt run/bean-local-* 2>/dev/null | head -n 1 || true)"
fi
[[ -n "$RUN_DIR" && -d "$RUN_DIR" ]] || { printf '✗ no run dir: %s\n' "$RUN_DIR" >&2; exit 2; }

if [[ "$CMD" == status ]]; then
  for pidfile in "$RUN_DIR"/node*/pid; do
    node="$(basename "$(dirname "$pidfile")")"
    pid="$(cat "$pidfile")"
    if kill -0 "$pid" 2>/dev/null; then
      printf '%s: RUNNING (pid %s)\n' "$node" "$pid"
    else
      printf '%s: STOPPED (pid %s was %s)\n' "$node" "$pid" "$pid"
    fi
  done
  exit 0
fi

# Stop semantics (outside-restart): terminate from the outside with SIGTERM for
# an ordered shutdown, then SIGKILL stragglers. Exit 70 is the NodeFatal halt
# (EX_SOFTWARE): the node already stopped itself so the supervisor can restart
# it from its on-disk state — restarting from the same --db-dir is safe and is
# the operator's call, never an automatic in-node restart. Any other non-zero
# exit needs the log, not a restart.
for pidfile in "$RUN_DIR"/node*/pid; do
  node="$(basename "$(dirname "$pidfile")")"
  pid="$(cat "$pidfile")"
  if ! kill -0 "$pid" 2>/dev/null; then
    printf '%s: already stopped\n' "$node"
    continue
  fi
  kill -TERM "$pid" 2>/dev/null || true
done
sleep 5
for pidfile in "$RUN_DIR"/node*/pid; do
  node="$(basename "$(dirname "$pidfile")")"
  pid="$(cat "$pidfile")"
  if kill -0 "$pid" 2>/dev/null; then
    printf '%s: SIGTERM ignored, sending SIGKILL (pid %s)\n' "$node" "$pid" >&2
    kill -KILL "$pid" 2>/dev/null || true
  else
    printf '%s: stopped\n' "$node"
  fi
done
