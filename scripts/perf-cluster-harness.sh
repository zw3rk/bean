#!/usr/bin/env bash
# perf-cluster-harness — local multi-node block-diffusion measurement (lode/plan/cluster-perf-harness.md,
# phase P1). Launches K self-contained bean followers against one producer, records a .jfr per
# follower, and runs `make perf-cluster` over them — bean's `nix/workbench` + supervisor analogue.
#
# Each follower is the `make dist` binary (bin/cardano-bean → FullNodeMain, bundled JDK + native
# libs), NOT `gradle :node-app:fullNode`: Gradle serialises a project's tasks, so K concurrent
# fullNode invocations would block each other — the standalone dist does not. Followers are isolated
# by a distinct --network LABEL (db/<label> + its socket) and a distinct --metrics-port, and target
# the producer via --target host:port:magic (no --snapshot ⇒ follow from genesis, follow-only).
#
# OWNER-GATED: needs a running producer and a buildable dist. The default producer is the Conway
# devnet (scripts/devnet/{setup,run}.sh, magic 42). Knobs (env):
#   K=3                      number of followers
#   PRODUCER=127.0.0.1:3001:42   host:port:magic of the chain to follow
#   RUN_SECS=120             how long to follow before collecting
#   OUTDIR=perf-cluster-run  where the per-node .jfr land
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/.." && pwd)"

die() {
  echo "perf-cluster-harness: $*" >&2
  exit 2
}

K="${K:-3}"
PRODUCER="${PRODUCER:-127.0.0.1:3001:42}"
RUN_SECS="${RUN_SECS:-120}"
OUTDIR="${OUTDIR:-$root/perf-cluster-run}"
JFC="$root/node-app/src/main/resources/jfr/bean-live.jfc"

[ -f "$JFC" ] || die "missing JFR profile $JFC"
case "$PRODUCER" in *:*:*) : ;; *) die "PRODUCER must be host:port:magic (got '$PRODUCER')" ;; esac

# 1. Build the self-contained dist once (no gradle at follower runtime → no project-lock contention).
echo "▶ building dist (make dist)…" >&2
( cd "$root" && make dist >/dev/null ) || die "make dist failed"
launcher="$(find "$root/dist" -maxdepth 3 -name cardano-bean -type f 2>/dev/null | head -1)"
[ -n "$launcher" ] && [ -x "$launcher" ] || die "no dist launcher (bin/cardano-bean) under $root/dist"

# 2. Launch K followers — each in its own working dir (so db/<label> is isolated), each recording.
rm -rf "$OUTDIR"
mkdir -p "$OUTDIR"
rundir="$(mktemp -d)"
pids=()
cleanup() {
  for p in ${pids[@]+"${pids[@]}"}; do
    kill "$p" 2>/dev/null || true
  done
}
trap cleanup EXIT

for n in $(seq 0 $((K - 1))); do
  jfr="$OUTDIR/node$n.jfr"
  noded="$rundir/node$n"
  mkdir -p "$noded"
  (
    cd "$noded"
    JDK_JAVA_OPTIONS="-XX:StartFlightRecording=settings=$JFC,filename=$jfr,dumponexit=true,name=bean" \
      "$launcher" --network "cluster$n" --target "$PRODUCER" --metrics-port "$((9200 + n))"
  ) >"$OUTDIR/node$n.log" 2>&1 &
  pids+=("$!")
  echo "  follower $n → $jfr  (metrics :$((9200 + n)))" >&2
done

# 3. Let blocks diffuse, then stop the followers gracefully (SIGTERM → shutdown hook → JFR dump).
echo "▶ following $PRODUCER for ${RUN_SECS}s across $K follower(s)…" >&2
sleep "$RUN_SECS"
echo "▶ stopping followers (graceful → JFR dumponexit)…" >&2
for p in ${pids[@]+"${pids[@]}"}; do
  kill "$p" 2>/dev/null || true
done
wait 2>/dev/null || true
trap - EXIT

# 4. Reduce the per-node recordings to a cross-host diffusion CDF.
echo "▶ perf-cluster over $OUTDIR" >&2
( cd "$root" && make perf-cluster RECS="$OUTDIR" )
