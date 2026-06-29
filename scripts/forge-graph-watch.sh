#!/usr/bin/env bash
# forge-graph-watch.sh — keep a network's forge-stats PDF fresh: after every new forge on the
# producer, pull the (network-scoped, #46) metrics + diffusion + restarts CSVs, classify on-chain
# outcomes via that network's Koios, and regenerate reports/bean-<network>-forges.pdf.
# Long-running; Ctrl-C to stop.
#
# Detects a forge by the producer's latest forge-metrics-<net> block_no changing, then waits SETTLE
# seconds (Koios indexing + the diffusion flush window) before regenerating, so landing + announce +
# pulls are all complete. forge-outcomes.sh is incremental, so each regen only queries Koios for the
# new/unsettled forge — not the whole history.
#
# Artifacts are NETWORK-SCOPED (#46): forge-metrics-<net>.csv with its forge-{diffusion,restarts,
# outcomes}-<net>.csv siblings; forge-metrics.R derives the siblings from the CSV path, so they MUST
# share the -<net> suffix. The PDF is reports/bean-<net>-forges.pdf.
#
# Env (defaults): BEAN_PRODUCER_HOST=darwin-2  BEAN_PRODUCER_DIR=bean
#                 BEAN_FORGE_SETTLE=180  BEAN_FORGE_POLL=60  BEAN_KOIOS=https://<net>.koios.rest/api/v1
# Usage: scripts/forge-graph-watch.sh [network]   # network = preview (default) | preprod | mainnet
set -uo pipefail # NOT -e: a transient ssh/curl hiccup must not kill the loop

NET="${1:-preview}"
HOST="${BEAN_PRODUCER_HOST:-darwin-2}"
RDIR="${BEAN_PRODUCER_DIR:-bean}"
CSV="reports/forge-metrics-$NET.csv"
DIFF="reports/forge-diffusion-$NET.csv"
RST="reports/forge-restarts-$NET.csv"
OUTC="reports/forge-outcomes-$NET.csv"
OUT="reports/bean-$NET-forges.pdf"
KOIOS="${BEAN_KOIOS:-https://$NET.koios.rest/api/v1}"
SETTLE="${BEAN_FORGE_SETTLE:-180}"
POLL="${BEAN_FORGE_POLL:-60}"
# id_rsa (no 1Password approval) so the watcher runs unattended.
SSH=(ssh -o IdentityAgent=none -o ConnectTimeout=8)
SCP=(scp -o IdentityAgent=none -o ConnectTimeout=8)

latest() { "${SSH[@]}" "$HOST" "tail -1 $RDIR/forge-metrics-$NET.csv | cut -d, -f3" 2>/dev/null; }

regen() {
  "${SCP[@]}" "$HOST:$RDIR/forge-metrics-$NET.csv" "$CSV" 2>/dev/null || return 1
  "${SCP[@]}" "$HOST:$RDIR/forge-diffusion-$NET.csv" "$DIFF" 2>/dev/null || true
  "${SCP[@]}" "$HOST:$RDIR/forge-restarts-$NET.csv" "$RST" 2>/dev/null || true
  bash scripts/forge-outcomes.sh "$CSV" "$OUTC" "$KOIOS" 2>&1 | tail -1
  make forge-graph CSV="$CSV" OUT="$OUT" 2>&1 | grep -E "wrote|plotting" | tail -1
}

echo "forge-graph-watch[$NET]: $HOST:$RDIR → $OUT (koios $NET, settle ${SETTLE}s, poll ${POLL}s)"
regen # initial render of the current state
last="$(latest)"
while true; do
  cur="$(latest)"
  if [ -n "$cur" ] && [ "$cur" != "block_no" ] && [ "$cur" != "$last" ]; then
    echo "[$(date -u +%H:%MZ)] [$NET] new forge $cur — settling ${SETTLE}s, then regenerating…"
    sleep "$SETTLE"
    regen && last="$cur" && echo "[$(date -u +%H:%MZ)] [$NET] PDF updated through forge $cur"
  fi
  sleep "$POLL"
done
