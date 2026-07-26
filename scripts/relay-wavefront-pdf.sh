#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# relay-wavefront-pdf.sh — collect the tip-diffusion wavefront off the fly `bean-relays` fleet and
# render it to a PDF on the DEV BOX (TW-1b / task #174). The VISUAL half of TW-1: it drives the same
# collector as `make relay-tip-wavefront` (scripts/relay-tip-wavefront.sh) but pipes the aligned
# wavefront through `TipWavefrontMain --csv` and then `scripts/relay-wavefront-plot.R`, producing
# reports/bean-relay-wavefront.pdf — the diffusion front, per-region convergence, and per-region
# slowness, per network (preview / preprod / leios).
#
# LOCAL render only (nix R via the rWrapper shell), NEVER on the 256 MB fly machines — exactly like
# the forge PDFs (scripts/regen-forge-pdfs.sh). This script MANAGES ITS OWN nix (the fly wrapper for
# the collect step + the rWrapper for the R render), so — like regen-forge-pdfs.sh — it must be run
# BARE, not inside `nix develop` (a nested dev shell makes the render fail silently).
#
#   Bare invocation:  make relay-wavefront-pdf   (or: bash scripts/relay-wavefront-pdf.sh)
#
# OPTIONAL-SAFE: until the relay arrival-emit ships (phase 2) there is no arrival data, so the collect
# step yields nothing — the renderer then draws a valid, non-empty "no arrival data" PDF rather than
# crashing. Offline hook: RELAY_WAVEFRONT_FIXTURE=<dir> feeds the collector the synthetic fly-log
# fixture (no fly needed) — the same hook scripts/relay-tip-wavefront.sh honours.
set -uo pipefail  # NOT -e: a transient collect failure must still render the empty-safe PDF

# This script manages its OWN nix; running it INSIDE `nix develop` double-nests the render's nix and
# fails silently (the exact footgun regen-forge-pdfs.sh guards against). Run it bare.
if [ -n "${IN_NIX_SHELL:-}" ]; then
  echo "relay-wavefront-pdf.sh: do NOT run inside 'nix develop' — it manages nix itself, and the" >&2
  echo "  nested render fails silently. Run it bare:  make relay-wavefront-pdf" >&2
  exit 2
fi

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="${RELAY_WAVEFRONT_PDF_OUT:-$REPO/reports/bean-relay-wavefront.pdf}"
CSV="${RELAY_WAVEFRONT_CSV:-$REPO/reports/relay-wavefront/bean-relay-wavefront.csv}"
# The companion heartbeat CSV (TW-1d / #180) is the convergence source for Panel B. The renderer
# derives this exact `<csv>-hb.csv` path automatically, so keep the naming in lockstep with the R.
HB_CSV="${CSV%.csv}-hb.csv"
mkdir -p "$(dirname "$OUT")" "$(dirname "$CSV")"

# Make nix reachable even from a bare PATH (a launchd/cron caller has a minimal PATH).
export PATH="/nix/var/nix/profiles/default/bin:$HOME/.nix-profile/bin:/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"

# The two nix shells this script drives (arrays keep the words un-split for shellcheck):
#   FLY  — the .#sentry-fly wrapper that provides flyctl for the collector (same as relay-tip-wavefront)
#   GRADLE — the default dev shell for the Java aggregator (TipWavefrontMain --csv)
FLY=(nix develop --accept-flake-config .#sentry-fly -c)
GRADLE=(nix develop --accept-flake-config -c gradle)

# --- 1. collect ONCE → align twice → arrival CSV + heartbeat CSV (best-effort; empty-safe) ----------
# Unless ready CSVs are supplied (RELAY_WAVEFRONT_CSV_PROVIDED, e.g. a test), scrape the fleet ONCE
# (the collector emits interleaved OBS arrivals + HB heartbeats) into a temp file, then run the
# aggregator TWICE over it — `--csv` → the arrival wavefront (Panels A/C + the ideal-frontier column),
# `--hb-csv` → the per-region heartbeat convergence series (Panel B). Collecting once avoids a second
# 45 s fly-logs stream. The nix dev shell's shellHook echoes a one-line banner to stdout ahead of the
# CSV, so each projection keeps only the real header row onward. Any failure/empty scrape leaves the
# CSV empty → the renderer draws the phase-2 "no arrival data" note.
if [ -z "${RELAY_WAVEFRONT_CSV_PROVIDED:-}" ]; then
  raw="$CSV.collected"
  if RELAY_WAVEFRONT_FIXTURE="${RELAY_WAVEFRONT_FIXTURE:-}" \
     "${FLY[@]}" sh -c "cd '$REPO/cloud/relay-fly' && bash '$REPO/scripts/relay-tip-wavefront.sh'" 2>/dev/null \
       > "$raw"; then
    # arrival wavefront CSV (OBS lines → aligned per-block rows + forge_ms_abs reference column)
    if "${GRADLE[@]}" -q --console=plain :relay-app:relayTipWavefront -PwavefrontArgs="--csv" \
         < "$raw" 2>/dev/null | sed -n '/^net,block_no/,$p' > "$CSV"; then :; else : > "$CSV"; fi
    # heartbeat convergence CSV (HB lines → per-region tip-over-time rows)
    if "${GRADLE[@]}" -q --console=plain :relay-app:relayTipWavefront -PwavefrontArgs="--hb-csv" \
         < "$raw" 2>/dev/null | sed -n '/^net,region,machine/,$p' > "$HB_CSV"; then :; else : > "$HB_CSV"; fi
  else
    : > "$CSV"; : > "$HB_CSV"  # collect failed (no fly, no data, or the emit isn't deployed) — empty-safe
  fi
  rm -f "$raw"
  if [ ! -s "$CSV" ] && [ ! -s "$HB_CSV" ]; then
    echo "relay-wavefront-pdf.sh: no arrival/heartbeat data collected (fly/gradle unavailable or the" >&2
    echo "  relay emit is not deployed yet — phase 2) → rendering the empty-safe PDF" >&2
  fi
fi

# --- 2. render → PDF (rWrapper nix shell — the SAME package set as the forge PDFs) ------------------
# shellcheck disable=SC2016  # the Nix ${builtins.currentSystem} is Nix syntax — it must NOT expand in bash
nix shell --impure --expr 'let p = (builtins.getFlake "nixpkgs").legacyPackages.${builtins.currentSystem}; in p.rWrapper.override { packages = with p.rPackages; [ ggplot2 dplyr tidyr scales patchwork ]; }' \
  --command Rscript "$REPO/scripts/relay-wavefront-plot.R" "$CSV" "$OUT"
