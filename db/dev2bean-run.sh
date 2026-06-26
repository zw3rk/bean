#!/usr/bin/env bash
# Run a local 2-bean Conway→Dijkstra(-from-genesis) devnet (M9 T1.6 / T2): two bean
# instances are the entire stake (a mutual mesh), forging Dijkstra arm-8 ranking blocks
# from genesis with NO snapshot, diffusing + adopting each other's blocks. With Leios
# production enabled (the default — pass --no-leios to turn it off) each bean also forges
# Endorser Blocks, casts committee votes, aggregates a quorum certificate, and embeds it
# on-chain in its Dijkstra RB (M9 T2 — --leios-produce).
#
#   nix develop -c bash db/dev2bean-run.sh            # 2 beans + Leios production (default)
#   nix develop -c bash db/dev2bean-run.sh --no-leios # 2 beans, plain Dijkstra RBs (T1.6)
#
# The beans bind localhost ports 3101/3102 (magic 42) — SEPARATE from any magic-164 node on
# the same host; this script touches only db/dev2bean-run/ (its own state dir) and never the
# magic-164 node, its db, or /Volumes/Cardano. Ctrl-C (or SIGTERM) stops both beans.
#
# Genesis + pool keys are taken from the committed devnet fixture
# (node-app/src/integrationTest/resources/devnet/dev2bean/), so this needs no external setup.
set -euo pipefail

# --- topology (magic 42, mutual mesh) ---
MAGIC=42
PORT1=3101
PORT2=3102
PROTOCOL_MAJOR=12 # Dijkstra ⇒ arm-8 ranking block
LEIOS=1
for arg in "$@"; do
  case "$arg" in
    --no-leios) LEIOS=0 ;;
    --leios) LEIOS=1 ;;
    *) echo "unknown arg: $arg (use --leios | --no-leios)" >&2; exit 2 ;;
  esac
done

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
FIXTURE="$ROOT/node-app/src/integrationTest/resources/devnet/dev2bean"
GENESIS="$FIXTURE/shelley-genesis.json"
RUN="$ROOT/db/dev2bean-run"
LOG1="$RUN/bean1.log"
LOG2="$RUN/bean2.log"

[ -f "$GENESIS" ] || { echo "missing devnet genesis: $GENESIS" >&2; exit 1; }

# Wipe and recreate this devnet's own state (its own dir only — never the magic-164 node's).
rm -rf "$RUN"
mkdir -p "$RUN/bean1" "$RUN/bean2"

# The fullNode JavaExec task runs with CWD = node-app/, so --pool-keys / --shelley-genesis /
# --db-dir must be ABSOLUTE (the fixture + our run dir are above node-app/).
POOL1="$FIXTURE/pools-keys/pool1"
POOL2="$FIXTURE/pools-keys/pool2"

# Resolve libsodium's absolute path from the dev-shell library path and pass it to each forked
# node JVM (CRY-1): macOS strips DYLD_* from a hardened-runtime Gradle fork, so an absolute path
# is required there. No-op when not found (Linux resolves the platform name). Same logic as
# scripts/run-node.sh — this script MUST be run via the dev-shell bash (nix develop -c bash …),
# NOT its /usr/bin/env shebang, or macOS SIP strips DYLD before the loop runs.
LIBSODIUM_PROP=()
for dir in $(printf '%s:%s:%s' "${DYLD_FALLBACK_LIBRARY_PATH:-}" "${DYLD_LIBRARY_PATH:-}" "${LD_LIBRARY_PATH:-}" | tr ':' ' '); do
  for f in "$dir/libsodium.dylib" "$dir/libsodium.so"; do
    if [ -f "$f" ]; then LIBSODIUM_PROP=("-Dcardano.bean.libsodium.path=$f"); break 2; fi
  done
done
if [ "${#LIBSODIUM_PROP[@]}" -eq 0 ] && [ "$(uname -s)" = "Darwin" ]; then
  echo "⚠ libsodium not resolved — run this through the dev-shell bash:" >&2
  echo "    nix develop -c bash db/dev2bean-run.sh" >&2
fi

# Leios production flag, gated on --no-leios. Default ON.
LEIOS_FLAG=()
[ "$LEIOS" = "1" ] && LEIOS_FLAG=(--leios-produce)

# Build node-app's runtime classpath ONCE, then launch each bean as a PLAIN java process. Two
# concurrent `gradle --no-daemon` invocations in one project root collide on the Gradle build lock
# (one exits instantly), so we must NOT launch the beans via gradle — same reason USAGE.md runs the
# long-lived Leios processes as plain java. A single gradle call here builds the jars + classpath.
echo "🔨 building node-app runtime classpath…" >&2
( cd "$ROOT" && gradle --no-daemon :node-app:leiosClasspath --console=plain ) >"$RUN/build.log" 2>&1 \
  || { echo "build failed — see $RUN/build.log" >&2; tail -20 "$RUN/build.log" >&2; exit 1; }
CP="$(cat "$ROOT/node-app/build/leios-classpath.txt")"

# A single bean instance, launched as a plain java process. $1=self port, $2=peer port,
# $3=pool-keys dir, $4=db dir, $5=log file; sets the global BEAN_PID to the launched process.
# --target localhost:PEER:42 is the single-peer follow AND supplies magic 42 (do NOT use --peers —
# that takes the multi-peer follow, which needs a snapshot; see lode/plan/multi-bean-devnet-recipe.md).
# --listen SELF relay-serves the peer. --producer + --shelley-genesis = the from-genesis forge seed.
# --monitor (not --enforce) for bring-up so a bean never self-rejects a peer's block during the
# genesis bootstrap. The background job MUST be launched in the main shell (not inside $(...) — a
# command substitution runs in a subshell, so its backgrounded child is NOT the main shell's child
# and `wait` on its pid returns instantly), so we set a global rather than echo the pid.
# A SHORT N2C socket dir: a deep .claude/worktrees/…/db/dev2bean-run path exceeds the ~104-byte
# Unix-domain socket limit ("Unix domain path too long"), so derive each bean's node.socket under a
# short $TMPDIR path instead of the (deep) --db-dir default.
SOCKDIR="$(mktemp -d "${TMPDIR:-/tmp}/dev2bean.XXXXXX")"

run_bean() {
  local self="$1" peer="$2" keys="$3" dbdir="$4" log="$5" sock="$6"
  ( cd "$ROOT" && exec java -cp "$CP" --enable-native-access=ALL-UNNAMED "${LIBSODIUM_PROP[@]}" \
      com.zw3rk.bean.node.FullNodeMain \
      --network leios --target "localhost:$peer:$MAGIC" --listen "$self" \
      --shelley-genesis "$GENESIS" --db-dir "$dbdir" --socket "$sock" --producer --pool-keys "$keys" \
      --protocol-major "$PROTOCOL_MAJOR" --insecure-snapshot --monitor "${LEIOS_FLAG[@]}" \
  ) > "$log" 2>&1 &
  BEAN_PID=$!
}

echo "🫘 dev2bean devnet: magic $MAGIC, ports $PORT1/$PORT2, Dijkstra major $PROTOCOL_MAJOR$( [ "$LEIOS" = 1 ] && echo ', Leios production ON' || echo ', Leios production OFF')" >&2
echo "   logs: $LOG1 , $LOG2" >&2

run_bean "$PORT1" "$PORT2" "$POOL1" "$RUN/bean1" "$LOG1" "$SOCKDIR/b1.sock"; PID1=$BEAN_PID
run_bean "$PORT2" "$PORT1" "$POOL2" "$RUN/bean2" "$LOG2" "$SOCKDIR/b2.sock"; PID2=$BEAN_PID
echo "   bean1 pid $PID1 (port $PORT1), bean2 pid $PID2 (port $PORT2)" >&2

cleanup() {
  echo "🛑 stopping dev2bean beans ($PID1 $PID2)…" >&2
  kill "$PID1" "$PID2" 2>/dev/null || true
  wait "$PID1" "$PID2" 2>/dev/null || true
  rm -rf "$SOCKDIR" 2>/dev/null || true
}
trap cleanup EXIT INT TERM

# Block until either bean exits (or the user Ctrl-Cs, which the trap handles).
wait -n "$PID1" "$PID2" 2>/dev/null || true
echo "⚠ a bean exited — see the logs above; stopping the other." >&2
