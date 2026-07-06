#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# One-command, one-screen relay telemetry for the fly `bean-relays` fleet (task #157). It pulls the
# relay's OWN structured logs + `fly status` — NO node changes, NO extra plumbing — and renders a
# per-network, per-machine health summary. Run from cloud/relay-fly (so fly resolves the app from
# fly.toml) inside the sentry-fly nix fly wrapper, exactly like relay-fly-health.sh:
#
#   nix develop --accept-flake-config .#sentry-fly -c sh -c 'cd cloud/relay-fly && bash <this>'
#
# What it surfaces, straight from the log lines the relay already emits:
#   • 💓 heartbeat  (RelayHeartbeat.Sample.logLine): per net the LATEST tip slot/blk, Δ/tick (the tip
#     advance since the previous 30s tick — >0 = the served window is advancing = the relay carries +
#     fans out a fresh tip; ≤0 = ⚠ PARKED backhaul stall), and the peer gauges ext / ext-parked / int
#     / conns. `ext` (external peers currently BlockFetch-pulling) is the hot-peer-promotion signal;
#     `ext-parked` is real pools sitting at our served tip.
#   • CARRY: read from the heartbeat's HONEST staleness verdict (SW-1a). `adv` (Δ>0, carrying a live
#     tip) / `idle` (quiet but caught up) / `STALE` (genuinely below the gossiped FLEET-MAX — a real
#     backhaul stall) / `PARK` (only a standalone non-swarm relay's coarse no-forward-progress signal).
#     A caught-up-idle or fleet-leading machine is NEVER false-flagged now (the old blind PARKED fix).
#     FLEET-MAX shows the swarm leading-tip block ref when this machine reports STALE. The authoritative
#     producer-side carry gate (ChainSync intersect: reachable/carriesOurChain) is a separate probe —
#     `make relay-fly-health`; this is the cheap log-derived proxy.
#   • LAG: best-effort tip-vs-wall-clock, computed from the tip slot via the 1s-slot genesis anchor
#     (mirrors FullNodeMain.networkSystemStart: preview 2022-10-25, preprod the Byron-offset 2022-06-20;
#     leios/magic-164 has no known anchor here → shown as "-").
#   • 🌐 relay bootstrap dial success vs fail (peered-with vs dial-failed) + 📡 inbound peers, per
#     MACHINE (the bootstrap dial log lines carry no net label, so these are machine-level counts over
#     the current log buffer — the dial-failed rate is the key leios-peering signal).
#   • per-machine region + started/stopped state (from `fly status` / machines list).
#
# Offline test hook (see scripts/test/relay-fly-telemetry-test.sh): set RELAY_TELEMETRY_FIXTURE=<dir>
# to read <dir>/machines.json + <dir>/<id>.json instead of calling fly, and RELAY_TELEMETRY_NOW=<epoch>
# to pin the wall-clock (deterministic LAG). Neither is set in production.
set -euo pipefail

# Fixed render order + the canonical fan-out port map (CLAUDE.md "Deployment topology & fly port map").
NETS_ORDER="preview preprod leios"
FIXTURE="${RELAY_TELEMETRY_FIXTURE:-}"

# --- wall-clock now (pinned in tests) ---------------------------------------
if [ -n "${RELAY_TELEMETRY_NOW:-}" ]; then
  NOW="$RELAY_TELEMETRY_NOW"
else
  NOW="$(date -u +%s)"
fi

# net → magic, fan-out port, human tag for the section header.
net_magic() { case "$1" in preview) echo 2;; preprod) echo 1;; leios) echo 164;; *) echo '?';; esac; }
net_port()  { case "$1" in preview) echo 3001;; preprod) echo 3002;; leios) echo 3003;; *) echo '?';; esac; }

# net → 1s-slot wall-clock anchor (unix seconds), mirroring FullNodeMain.networkSystemStart. Preview is
# Shelley-from-genesis (slot = seconds since 2022-10-25). Preprod's 4 Byron epochs make 2022-06-21 the
# absolute slot 86,400, so the linear 1s anchor is back-dated one day to 2022-06-20. Others: no anchor.
net_anchor() {
  case "$1" in
    preview) echo 1666656000;; # 2022-10-25T00:00:00Z
    preprod) echo 1655683200;; # 2022-06-20T00:00:00Z (2022-06-21 minus the 86,400 Byron-prefix slots)
    *) echo '';;
  esac
}

# Humanise a (possibly negative) seconds-behind-wall-clock into a compact magnitude.
human_lag() {
  local s="$1" a
  a="${s#-}"
  if [ "$a" -le 2 ]; then echo "0s"
  elif [ "$a" -lt 90 ]; then echo "${a}s"
  elif [ "$a" -lt 5400 ]; then echo "$((a / 60))m"
  elif [ "$a" -lt 172800 ]; then echo "$((a / 3600))h"
  else echo "$((a / 86400))d"; fi
}

# --- fly (or fixture) accessors ---------------------------------------------
fetch_machines() {
  if [ -n "$FIXTURE" ]; then
    cat "$FIXTURE/machines.json"
  else
    fly machines list --json
  fi
}
fetch_logs() { # $1 = machine id → its buffered structured logs on stdout (best-effort; empty on error)
  if [ -n "$FIXTURE" ]; then
    cat "$FIXTURE/$1.json" 2>/dev/null || true
  else
    fly logs --no-tail -j --machine "$1" 2>/dev/null || true
  fi
}

# Parse ONE heartbeat message into "slot blk delta parked stale fmax extp ext int conns". Field
# extraction is token-based (no multibyte in patterns): Δ is the token right after blk=, read
# positionally. SW-1a: the heartbeat now emits an HONEST staleness signal — "⚠ STALE (behind fleet max
# N)" when the served tip is genuinely below the gossiped fleet-max, and NOTHING when caught-up /
# fleet-leading (only a standalone non-swarm relay still emits the coarse "⚠ PARKED"). We read that
# STALE verdict + the fleet-max N (the ASCII "fleet max <n>" substring — robust to the emoji elsewhere).
parse_hb() {
  printf '%s\n' "$1" | awk '
    {
      slot = blk = delta = extp = ext = intr = conns = 0; parked = 0; stale = 0; fmax = "-"
      for (i = 1; i <= NF; i++) {
        t = $i
        if (t ~ /^slot=/)             { sub(/^slot=/, "", t); slot = t }
        else if (t ~ /^blk=/)         { sub(/^blk=/, "", t); blk = t;
                                        if (i < NF) { d = $(i + 1); sub(/^[^=]*=/, "", d); delta = d } }
        else if (t ~ /^ext-parked=/)  { sub(/^ext-parked=/, "", t); extp = t }
        else if (t ~ /^ext=/)         { sub(/^ext=/, "", t); ext = t }
        else if (t ~ /^int=/)         { sub(/^int=/, "", t); intr = t }
        else if (t ~ /^conns=/)       { sub(/^conns=/, "", t); conns = t }
      }
      if ($0 ~ /PARKED/) parked = 1
      if ($0 ~ /STALE/) {
        stale = 1
        if (match($0, /fleet max [0-9]+/)) { fm = substr($0, RSTART, RLENGTH); gsub(/[^0-9]/, "", fm); fmax = fm }
      }
      print slot, blk, delta, parked, stale, fmax, extp, ext, intr, conns
    }'
}

# Deps: jq + awk always; fly only in live mode.
command -v jq >/dev/null 2>&1 || { echo "✗ jq not found" >&2; exit 2; }
command -v awk >/dev/null 2>&1 || { echo "✗ awk not found" >&2; exit 2; }
if [ -z "$FIXTURE" ]; then
  command -v fly >/dev/null 2>&1 || { echo "✗ fly not found — run inside the .#sentry-fly nix shell" >&2; exit 2; }
fi

# --- 1. machines (id, region, state, process group) -------------------------
machines_json="$(fetch_machines)"
machines_tsv="$(printf '%s' "$machines_json" \
  | jq -r '.[] | [.id, .region, .state, (.config.metadata.fly_process_group // "?")] | @tsv')"
if [ -z "$machines_tsv" ]; then
  echo "✗ no bean-relays machines — is the app deployed? (make relay-fly-deploy)" >&2
  exit 1
fi

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# --- 2. pull each machine's log buffer in PARALLEL --------------------------
# A here-string keeps the loop in THIS shell (no subshell), so the backgrounded fetches are waited on.
while IFS="$(printf '\t')" read -r id _region _state _group; do
  [ -n "$id" ] || continue
  fetch_logs "$id" >"$tmp/$id.json" &
done <<<"$machines_tsv"
wait

# --- 3. parse each machine → heartbeat rows + one peering row ----------------
rows="$tmp/rows.tsv"       # per net×machine: net region id state slot blk adv carry lag ext park int conns
peering="$tmp/peering.tsv" # per machine: region id group state dialOk dialFail learned inbound
: >"$rows"
: >"$peering"

while IFS="$(printf '\t')" read -r id region state group; do
  [ -n "$id" ] || continue
  short="${id:0:10}"
  msgs="$(jq -r 'select(.message != null) | .message' "$tmp/$id.json" 2>/dev/null || true)"

  # Which nets does this machine serve? Prefer the process group; fall back to whatever the log shows.
  case "$group" in
    relays) nets="preview preprod";;
    leios)  nets="leios";;
    *) nets="$(printf '%s\n' "$msgs" | grep -oE '\[relay [a-z0-9-]+\]' \
                 | sed -E 's/\[relay (.*)\]/\1/' | sort -u | tr '\n' ' ')";;
  esac

  for net in $nets; do
    hb="$(printf '%s\n' "$msgs" | grep -F "[relay $net]" | tail -1 || true)"
    if [ -z "$hb" ]; then
      # No heartbeat in the buffer — machine may be freshly (re)started or the net not yet live.
      printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
        "$net" "$region" "$short" "$state" "-" "-" "-" "no-hb" "-" "-" "-" "-" "-" "-" >>"$rows"
      continue
    fi
    read -r slot blk delta parked stale fmax extp ext intr conns <<<"$(parse_hb "$hb")"

    # Δ display + carry verdict. SW-1a: prefer the HONEST staleness signal — a machine is flagged
    # STALE only when genuinely below the gossiped fleet-max (not merely quiet). A caught-up-idle or
    # fleet-leading machine emits neither STALE nor PARKED, so it stays adv/idle and is NEVER
    # false-flagged. The coarse PARK remains only for a standalone (non-swarm) relay with no fleet-max.
    if [ "$delta" -gt 0 ] 2>/dev/null; then adv="+$delta"; carry="adv"; else adv="$delta"; carry="idle"; fi
    if [ "$stale" = "1" ]; then carry="STALE"; elif [ "$parked" = "1" ]; then carry="PARK"; fi

    # Best-effort wall-clock lag from the tip slot.
    anchor="$(net_anchor "$net")"
    if [ -n "$anchor" ] && [ "$slot" -ge 0 ] 2>/dev/null; then
      lag="$(human_lag "$((NOW - anchor - slot))")"
    else
      lag="-"
    fi

    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
      "$net" "$region" "$short" "$state" "$slot" "$blk" "$adv" "$carry" "$lag" \
      "$ext" "$extp" "$intr" "$conns" "$fmax" >>"$rows"
  done

  # Machine-level peering counts over the current buffer (bootstrap dials carry no net label). Each
  # substring is unique to its RelayBootstrapDialer log line, so a plain -c line count is exact.
  dial_ok="$(printf '%s\n' "$msgs" | grep -c 'bootstrap: peered with' || true)"
  dial_fail="$(printf '%s\n' "$msgs" | grep -c 'bootstrap: .* dial failed' || true)"
  learned="$(printf '%s\n' "$msgs" | grep -c 'bootstrap: learned ' || true)"
  inbound="$(printf '%s\n' "$msgs" | grep -c 'relay peer connected' || true)"
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
    "$region" "$short" "$group" "$state" "$dial_ok" "$dial_fail" "$learned" "$inbound" >>"$peering"
done <<<"$machines_tsv"

# --- 4. render --------------------------------------------------------------
started="$(printf '%s\n' "$machines_tsv" | awk -F'\t' '$3=="started"' | wc -l | tr -d ' ')"
total="$(printf '%s\n' "$machines_tsv" | grep -c . || true)"
echo "🛰  bean-relays telemetry — $started/$total machines started · $(date -u -d "@$NOW" '+%Y-%m-%dT%H:%M:%SZ' 2>/dev/null || date -u -r "$NOW" '+%Y-%m-%dT%H:%M:%SZ' 2>/dev/null || echo "now=$NOW")"
echo

# Heartbeat table, grouped by net in the fixed fan-out order.
for net in $NETS_ORDER; do
  grep -q "^$net	" "$rows" || continue
  printf '━━ %s  (magic %s · fan-out :%s) ━━\n' "$net" "$(net_magic "$net")" "$(net_port "$net")"
  printf '  %-4s %-11s %-8s %-11s %-9s %-6s %-6s %-6s %-4s %-5s %-4s %-6s %-10s\n' \
    REGION MACHINE STATE TIP-SLOT BLK ADV CARRY LAG EXT PARK INT CONNS FLEET-MAX
  awk -F'\t' -v n="$net" '$1==n {
      printf "  %-4s %-11s %-8s %-11s %-9s %-6s %-6s %-6s %-4s %-5s %-4s %-6s %-10s\n", \
        $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14 }' "$rows" | sort
  echo
done

# Peering table (machine-level; counts over the current log buffer).
echo "━━ peering (per machine · 🌐 bootstrap dials + 📡 inbound, over the log buffer) ━━"
printf '  %-4s %-11s %-7s %-8s %-7s %-8s %-7s %-8s\n' \
  REGION MACHINE GROUP STATE DIAL-OK DIAL-FAIL LEARNED INBOUND
sort "$peering" | awk -F'\t' '{
    printf "  %-4s %-11s %-7s %-8s %-7s %-8s %-7s %-8s\n", $1, $2, $3, $4, $5, $6, $7, $8 }'
echo
echo "legend: ADV=Δ tip-slots/30s tick (>0 carrying a live tip)  CARRY: adv=advancing  idle=quiet (caught up)"
echo "        STALE=honestly below the gossiped FLEET-MAX (SW-1a)  PARK=standalone relay backhaul stall (no fleet-max)"
echo "        FLEET-MAX=swarm leading-tip block ref ('-' unless this machine reports STALE)  LAG=est. tip-behind-wall-clock"
echo "        (preview/preprod only; leios '-')  EXT=ext peers pulling  PARK(col)=ext parked at tip"
echo "        DIAL-*/INBOUND are buffer-window counts; authoritative carry gate = make relay-fly-health"
