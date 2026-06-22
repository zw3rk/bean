#!/usr/bin/env bash
# forge-graph-watch.sh — keep the forge-stats PDF fresh: after every new forge on the producer,
# pull the metrics + diffusion CSVs, (incrementally) classify on-chain outcomes via Koios, and
# regenerate reports/bean-real-forges.pdf. Long-running; Ctrl-C to stop.
#
# Detects a forge by the producer's latest forge-metrics block_no changing, then waits SETTLE
# seconds (Koios indexing + the diffusion flush window) before regenerating, so landing + announce
# + pulls are all complete. forge-outcomes.sh is incremental, so each regen only queries Koios for
# the new/unsettled forge — not the whole history.
#
# Env (defaults): BEAN_PRODUCER_HOST=darwin-2  BEAN_PRODUCER_DIR=bean
#                 BEAN_FORGE_SETTLE=180  BEAN_FORGE_POLL=60
# Usage: scripts/forge-graph-watch.sh [out.pdf]
set -uo pipefail # NOT -e: a transient ssh/curl hiccup must not kill the loop

HOST="${BEAN_PRODUCER_HOST:-darwin-2}"
RDIR="${BEAN_PRODUCER_DIR:-bean}"
OUT="${1:-reports/bean-real-forges.pdf}"
CSV="reports/forge-metrics.csv"
DIFF="reports/forge-diffusion.csv"
OUTC="reports/forge-outcomes.csv"
SETTLE="${BEAN_FORGE_SETTLE:-180}"
POLL="${BEAN_FORGE_POLL:-60}"

latest() { ssh -o ConnectTimeout=8 "$HOST" "tail -1 $RDIR/forge-metrics.csv | cut -d, -f3" 2>/dev/null; }

regen() {
  scp -o ConnectTimeout=8 "$HOST:$RDIR/forge-metrics.csv" "$CSV" 2>/dev/null || return 1
  scp -o ConnectTimeout=8 "$HOST:$RDIR/forge-diffusion.csv" "$DIFF" 2>/dev/null || true
  bash scripts/forge-outcomes.sh "$CSV" "$OUTC" 2>&1 | tail -1
  make forge-graph CSV="$CSV" OUT="$OUT" 2>&1 | grep -E "wrote|plotting" | tail -1
}

echo "forge-graph-watch: $HOST:$RDIR → $OUT (settle ${SETTLE}s, poll ${POLL}s)"
regen # initial render of the current state
last="$(latest)"
while true; do
  cur="$(latest)"
  if [ -n "$cur" ] && [ "$cur" != "block_no" ] && [ "$cur" != "$last" ]; then
    echo "[$(date -u +%H:%MZ)] new forge $cur — settling ${SETTLE}s, then regenerating…"
    sleep "$SETTLE"
    regen && last="$cur" && echo "[$(date -u +%H:%MZ)] PDF updated through forge $cur"
  fi
  sleep "$POLL"
done
