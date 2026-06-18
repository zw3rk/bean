#!/usr/bin/env bash
# perf-cluster-parity — P3 of the cluster perf harness (lode/plan/cluster-perf-harness.md): the
# automated bean ↔ (cardano-node + locli) block-propagation parity run on a local devnet — the
# IOG-grade cross-check. Captures a bean recording against the devnet producer, derives the locli
# reference from the producer's own logs, and runs the perf-diff gate.
#
# OWNER-GATED / UNTESTED: needs a running devnet (scripts/devnet/{setup,run}.sh), a built dist, AND
# a built `locli` (Haskell, from $CARDANO_NODE/bench/locli — see lode/runbooks/perf-diff-parity.md
# and lode/research/performance/iog-perf-frameworks.md). The bean side + the gate are automated; the
# locli build + propagation extraction is the gated leg (its CLI depends on the node's trace config).
#
#   PRODUCER=127.0.0.1:3001:42 RUN_SECS=120 \
#   LOCLI=<locli-bin> DEVNET_RUNDIR=<workbench/run dir> \
#   scripts/perf-cluster-parity.sh
# or, supplying the reference yourself (skip the locli leg):
#   PRODUCER=… RUN_SECS=… REF_JSON=ref.json scripts/perf-cluster-parity.sh
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/.." && pwd)"

die() {
  echo "perf-cluster-parity: $*" >&2
  exit 2
}

PRODUCER="${PRODUCER:-127.0.0.1:3001:42}"
RUN_SECS="${RUN_SECS:-120}"
OUTDIR="${OUTDIR:-$root/perf-parity-run}"
REF_JSON="${REF_JSON:-}"

# 1. Capture a bean recording against the producer — reuse the P1 harness with a single follower.
echo "▶ capturing a bean recording against $PRODUCER (${RUN_SECS}s)…" >&2
K=1 PRODUCER="$PRODUCER" RUN_SECS="$RUN_SECS" OUTDIR="$OUTDIR" "$here/perf-cluster-harness.sh" >/dev/null
bean_jfr="$OUTDIR/node0.jfr"
[ -f "$bean_jfr" ] || die "harness produced no $bean_jfr"

# 2. Derive the locli reference, unless one was supplied.
if [ -z "$REF_JSON" ]; then
  if [ -n "${LOCLI:-}" ] && [ -n "${DEVNET_RUNDIR:-}" ]; then
    command -v "$LOCLI" >/dev/null 2>&1 || die "LOCLI '$LOCLI' not on PATH (build from \$CARDANO_NODE/bench/locli)"
    # GATED: the exact locli block-propagation invocation depends on the node's trace layout; the
    # runbook documents it. It should yield the propagation p99 (ms); transcribe into ref.json as
    # {"noticedToAdoptedMs":{"p99":<ms>}}. We stop here rather than guess a fragile command.
    die "locli auto-extraction is owner-gated — run locli per lode/runbooks/perf-diff-parity.md and pass REF_JSON="
  fi
  die "supply REF_JSON=<locli-derived reference> (owner-gated leg — lode/runbooks/perf-diff-parity.md)"
fi
[ -f "$REF_JSON" ] || die "no such reference: $REF_JSON"

# 3. Gate bean's blockprop against the locli reference.
echo "▶ parity gate (perf-diff-devnet)…" >&2
exec env BEAN_JFR="$bean_jfr" REF_JSON="$REF_JSON" "$here/perf-diff-devnet.sh"
