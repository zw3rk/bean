#!/usr/bin/env bash
# perf-cluster-netem — P2 of the cluster perf harness (lode/plan/cluster-perf-harness.md): inject a
# KNOWN network latency on the loopback link and confirm the framework's measured propagation tracks
# it. The multi-process analogue of the in-process ClusterGroundTruthTest, on a real socket.
#
# OWNER-GATED / UNTESTED (Linux + root only): `tc netem` shapes a real interface and needs NET_ADMIN.
# macOS has no `tc`; use `dnctl`/`pfctl` (not scripted here) or rely on the in-process ground-truth.
#
# It adds `tc qdisc netem delay $DELAY_MS` on `lo`, runs the P1 harness (which records a .jfr per
# follower), removes the qdisc, then prints each follower's blockprop. Run it with DELAY_MS=0 and
# again with DELAY_MS=120 (say): every follower's noticed→fetched p50 should grow by ~DELAY_MS — the
# end-to-end proof that the framework measures real injected link latency.
#
# NB: a UNIFORM delay on `lo` shifts every follower equally, so the cross-host *spread* (perf-cluster
# time-to-50%/100%) is unchanged — that needs per-follower DIFFERENTIAL latency (one netns + veth +
# netem per follower), sketched in the plan as P2b. This script demonstrates the latency-tracking
# property; perf-analyse per node shows the shift.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/.." && pwd)"

die() {
  echo "perf-cluster-netem: $*" >&2
  exit 2
}

DELAY_MS="${DELAY_MS:-100}"
DEV="${NETEM_DEV:-lo}"
OUTDIR="${OUTDIR:-$root/perf-cluster-run}"

[ "$(uname -s)" = "Linux" ] || die "Linux-only (tc netem); on macOS use dnctl/pfctl or the in-process ground-truth test"
[ "$(id -u)" = "0" ] || die "needs root (NET_ADMIN) for 'tc qdisc' on $DEV"
command -v tc >/dev/null 2>&1 || die "tc not found (iproute2)"

cleanup() {
  tc qdisc del dev "$DEV" root 2>/dev/null || true
}
trap cleanup EXIT

echo "▶ adding ${DELAY_MS}ms netem delay on $DEV" >&2
tc qdisc add dev "$DEV" root netem delay "${DELAY_MS}ms"

echo "▶ running the P1 harness under the injected delay…" >&2
OUTDIR="$OUTDIR" "$here/perf-cluster-harness.sh"

cleanup
trap - EXIT

# Per-node propagation under the injected delay — compare to a DELAY_MS=0 baseline run.
echo "▶ per-follower blockprop (noticed→fetched should reflect the ${DELAY_MS}ms delay):" >&2
for jfr in "$OUTDIR"/node*.jfr; do
  [ -f "$jfr" ] || continue
  echo "--- $jfr ---"
  ( cd "$root" && make perf-analyse REC="$jfr" MODE=blockprop )
done
