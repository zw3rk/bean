#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Tip-diffusion wavefront COLLECTOR for the fly `bean-relays` fleet (task #173 / TW-1). It reuses the
# EXACT same log pull as scripts/relay-fly-telemetry.sh (`fly logs --no-tail -j --machine <id>`, in
# parallel) — NO node changes, NO extra plumbing — but instead of the per-machine tip SNAPSHOT it
# scrapes the relay's per-block `📥 [tip-arrival]` lines (emitted by WindowedChainReader the instant a
# block first enters the served window) and streams them as `OBS`-tagged TSV, one per machine
# observation:
#
#   OBS<TAB><machine-id><TAB><region><TAB><the 📥 [tip-arrival] … message>
#
# The caller (`make relay-tip-wavefront`) pipes these into `TipWavefrontMain --aggregate`, which ALIGNS
# them by block hash across all machines and renders — per recent block — the arrival time per machine
# (region), the inter-machine delta behind the first (leader) machine, and the SLOWEST hop. This is the
# observability half of the ADR-0038 relay-swarm rework: it measures how a block DIFFUSES through the
# swarm, which the tip-snapshot heartbeat (#157) cannot show. Split collect/aggregate mirrors
# relay-fly-health.sh exactly (a shell collector → a pure-Java aggregate over stdin).
#
# Run from cloud/relay-fly (so fly resolves the app from fly.toml) inside the sentry-fly nix fly
# wrapper, exactly like relay-fly-telemetry.sh. Progress/deps notes go to stderr; only OBS lines go to
# stdout so the aggregator consumes a clean stream.
#
# Offline test hook (see scripts/test/relay-tip-wavefront-test.sh): set RELAY_WAVEFRONT_FIXTURE=<dir>
# to read <dir>/machines.json + <dir>/<id>.json instead of calling fly. Not set in production.
set -euo pipefail

FIXTURE="${RELAY_WAVEFRONT_FIXTURE:-}"

# --- fly (or fixture) accessors --------------------------------------------- (same shape as #157)
fetch_machines() {
  if [ -n "$FIXTURE" ]; then
    cat "$FIXTURE/machines.json"
  else
    fly machines list --json
  fi
}
fetch_logs() { # $1 = machine id → its live structured logs on stdout (best-effort; empty on error)
  if [ -n "$FIXTURE" ]; then
    cat "$FIXTURE/$1.json" 2>/dev/null || true
  else
    # STREAM a bounded window — NOT `--no-tail`. The 📥 [tip-arrival] lines are SPARSE (one per adopted
    # block), and `fly logs --no-tail` returns only a tiny sampled buffer that misses them: verified
    # live, --no-tail caught 0 arrivals while a live stream caught 34 in 75s. `timeout` bounds the
    # stream (all machines stream in PARALLEL, so wall-clock ≈ WAVEFRONT_STREAM_SECS, not ×N); the
    # 124 exit on timeout is the normal path, swallowed by `|| true`.
    # -k 10: `fly logs` ignores SIGTERM, so force SIGKILL 10s after the deadline (else timeout hangs).
    timeout -k 10 "${WAVEFRONT_STREAM_SECS:-45}" fly logs -j --machine "$1" 2>/dev/null || true
  fi
}

# Deps: jq always; fly only in live mode.
command -v jq >/dev/null 2>&1 || { echo "✗ jq not found" >&2; exit 2; }
if [ -z "$FIXTURE" ]; then
  command -v fly >/dev/null 2>&1 || { echo "✗ fly not found — run inside the .#sentry-fly nix shell" >&2; exit 2; }
fi

# --- 1. machines (started only — a stopped machine has no live arrivals) -----
machines_json="$(fetch_machines)"
machines_tsv="$(printf '%s' "$machines_json" \
  | jq -r '.[] | select(.state == "started") | [.id, .region] | @tsv')"
if [ -z "$machines_tsv" ]; then
  echo "✗ no started bean-relays machines — is the app deployed? (make relay-fly-deploy)" >&2
  exit 1
fi

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# --- 2. pull each machine's log buffer in PARALLEL (a here-string keeps the loop in THIS shell) ---
while IFS="$(printf '\t')" read -r id _region; do
  [ -n "$id" ] || continue
  fetch_logs "$id" >"$tmp/$id.json" &
done <<<"$machines_tsv"
wait

# --- 3. scrape 📥 [tip-arrival] messages → OBS TSV (short 10-char id for a tidy render) ----------
while IFS="$(printf '\t')" read -r id region; do
  [ -n "$id" ] || continue
  short="${id:0:10}"
  # jq extracts each arrival message; the machine id + region are prepended per line as TSV fields.
  jq -r 'select(.message != null) | select(.message | contains("[tip-arrival]")) | .message' \
    "$tmp/$id.json" 2>/dev/null \
    | while IFS= read -r msg; do
        [ -n "$msg" ] || continue
        printf 'OBS\t%s\t%s\t%s\n' "$short" "$region" "$msg"
      done
done <<<"$machines_tsv"
