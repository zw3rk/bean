#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# relay-reach-sample.sh — one sample of the fly `bean-relays` EXTERNAL diffusion
# reach, appended to reports/relay-reach-trend.csv. Meant to run periodically
# (launchd, every 30 min) so we watch the real MULTI-HOUR reach trend instead of
# reacting to single blocks.
#
# "Reach" = how many real external peers (not the fdaa swarm) actually BlockFetch
# bean's blocks off the relay — the #89 hot-promotion signal. Two sources:
#   • the per-machine relay-diffusion-<net>.csv (#99) — ext_pulls / ext_announces
#     per served block; summed across machines (external peers land on the
#     anycast-nearest machine, so each machine sees a different slice).
#   • the 💓 heartbeat gauge (#96) — ext-parked / ext peaks.
#
# Output row per network:
#   ts_utc,net,window_blocks,blocks_ext_pulled,ext_pulls,ext_announces,int_pulls,ext_parked_peak,ext_peak
#
# Usage: scripts/relay-reach-sample.sh            (samples every net in NETS)
# ─────────────────────────────────────────────────────────────────────────────
set -uo pipefail

REPO="${REPO:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)}"
OUT="$REPO/reports/relay-reach-trend.csv"
APP="${RELAY_REACH_APP:-bean-relays}"
NETS="${RELAY_REACH_NETS:-preprod preview}"
WINDOW_MIN="${RELAY_REACH_WINDOW_MIN:-35}"  # look back this far in the relay-diffusion CSV
DEVSHELL="${RELAY_REACH_DEVSHELL:-$REPO/cloud/relay-fly}"

cd "$DEVSHELL" || exit 1

# Discover the `relays`-group machines DYNAMICALLY — the fleet is multi-region and rescaled over time
# (see the relay-fly-deploy-not-scale gotcha), so a hardcoded list drifts + would miss regional relays'
# external pulls (undercounting reach). Only the `relays` group serves preview/preprod (the leios group
# has no relay-diffusion-<net>.csv). Strip the devShell JSON banner before jq.
MACHINES="$(nix develop ../..#sentry-fly -c fly machines list --json -a "$APP" 2>/dev/null |
  sed -n '/^\[/,$p' |
  jq -r '.[] | select(.config.metadata.fly_process_group=="relays") | .id' 2>/dev/null | tr '\n' ' ')"

mkdir -p "$REPO/reports"
[ -f "$OUT" ] || echo "ts_utc,net,window_blocks,blocks_ext_pulled,ext_pulls,ext_announces,int_pulls,ext_parked_peak,ext_peak" >"$OUT"

TS=$(date -u +%Y-%m-%dT%H:%M:%SZ)
# Cutoff for the look-back window; ISO strings compare lexicographically, and the
# CSV's first_seen_iso is fixed-width up to the seconds, so a prefix cutoff works.
# Portable across BSD date (macOS `-v`, used by launchd) and GNU date (`-d`, the
# nix devShell); if BOTH somehow fail we leave it empty (⇒ whole retained CSV).
CUTOFF=$(date -u -v-"${WINDOW_MIN}"M +%Y-%m-%dT%H:%M:%S 2>/dev/null ||
  date -u -d "${WINDOW_MIN} minutes ago" +%Y-%m-%dT%H:%M:%S 2>/dev/null || echo "")

# One heartbeat capture serves all networks (grep per-net below).
HB=$(mktemp)
nix develop ../..#sentry-fly -c sh -c "timeout 45 fly logs -a $APP 2>/dev/null" 2>/dev/null |
  sed 's/\x1b\[[0-9;]*m//g' >"$HB" || true

for net in $NETS; do
  ROWS=$(mktemp)
  for m in $MACHINES; do
    nix develop ../..#sentry-fly -c fly ssh console -a "$APP" --machine "$m" \
      -C "cat /data/relay-diffusion-$net.csv" 2>/dev/null | grep -aE "^[0-9]{4}-" >>"$ROWS" || true
  done

  # Aggregate rows in the window, keyed by block hash so a block served on several
  # machines is ONE block but its ext_pulls sum across machines (fleet-wide reach).
  read -r WB BEP EP EA IP < <(
    awk -F, -v cut="$CUTOFF" '
      $1 >= cut { k=$3; seen[k]=1; ep[k]+=$8; ea[k]+=$5; ip[k]+=$9 }
      END {
        nb=0; bep=0; tep=0; tea=0; tip=0
        for (k in seen) { nb++; tep+=ep[k]; tea+=ea[k]; tip+=ip[k]; if (ep[k]>0) bep++ }
        printf "%d %d %d %d %d\n", nb, bep, tep, tea, tip
      }' "$ROWS"
  )
  WB=${WB:-0}; BEP=${BEP:-0}; EP=${EP:-0}; EA=${EA:-0}; IP=${IP:-0}

  # Heartbeat peaks for this net (portable awk — split on "=", no gawk match()).
  read -r EPK EXK < <(
    grep -aoE "\[relay $net\][^|]*\| peers ext-parked=[0-9]+ ext=[0-9]+" "$HB" |
      grep -aoE "ext-parked=[0-9]+ ext=[0-9]+" |
      awk '{ split($1,a,"="); split($2,b,"="); p=a[2]+0; e=b[2]+0;
             if (p>mp) mp=p; if (e>me) me=e } END { printf "%d %d\n", mp+0, me+0 }'
  )
  EPK=${EPK:-0}; EXK=${EXK:-0}

  echo "$TS,$net,$WB,$BEP,$EP,$EA,$IP,$EPK,$EXK" >>"$OUT"
  echo "reach-sample $TS $net: window_blocks=$WB ext_pulled_blocks=$BEP ext_pulls=$EP ext_ann=$EA ext_parked_peak=$EPK ext_peak=$EXK"
  rm -f "$ROWS"
done
rm -f "$HB"
