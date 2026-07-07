#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Offline test for scripts/relay-tip-wavefront.sh (the COLLECTOR half of the tip-diffusion wavefront,
# TW-1 / #173, #180). It drives the collector against a SYNTHETIC fixture (RELAY_WAVEFRONT_FIXTURE)
# and asserts BOTH tagged TSV streams it emits:
#   • OBS — one line per started machine × 📥 [tip-arrival] message (id + region prepended);
#   • HB  — one line per started machine × 💓 [relay …] heartbeat (id + region + fly-log .timestamp
#           prepended) — the REGULAR, all-6-regions convergence source (TW-1d / #180).
# It also pins that bootstrap/noise lines and STOPPED machines are excluded from BOTH streams. The
# align/render + heartbeat-projection halves are unit-tested in Java (TipWavefrontTest,
# HeartbeatWavefrontTest); here we pin only the shell's scrape/format. No fly, no network, no gradle.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
fixture="$repo_root/scripts/test/fixtures/relay-tip-wavefront"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

out="$tmp/obs.tsv"
env RELAY_WAVEFRONT_FIXTURE="$fixture" \
  bash "$repo_root/scripts/relay-tip-wavefront.sh" >"$out"

fail=0
# A row-level check: SOME single OBS line must contain ALL the given fixed substrings.
row_has() { # <description> <substr...>
  local desc="$1"; shift
  local lines pat
  lines="$(cat "$out")"
  for pat in "$@"; do
    lines="$(printf '%s\n' "$lines" | grep -F -- "$pat" || true)"
  done
  if [ -n "$lines" ]; then echo "  ✓ $desc"; else echo "  ✗ $desc" >&2; fail=1; fi
}
none_has() { # <description> <substr>  (assert NO line contains the substring)
  local desc="$1" pat="$2"
  if grep -Fq -- "$pat" "$out"; then echo "  ✗ $desc" >&2; fail=1; else echo "  ✓ $desc"; fi
}
eq() { # <description> <actual> <expected>
  if [ "$2" = "$3" ]; then echo "  ✓ $1"; else echo "  ✗ $1 (got '$2', want '$3')" >&2; fail=1; fi
}

echo "relay-tip-wavefront-test:"

# --- OBS arrivals: unchanged by the heartbeat addition -------------------------------------------
# 5 arrivals across 3 started machines (fra: blk 50000 pull + blk 50001 push; iad: 50000 + 50001;
# gru: 50000 swarm-hdr). Every line is EITHER OBS or HB tagged (no untagged/noise leaks).
obs_lines="$(grep -c '^OBS	' "$out" || true)"
eq "5 OBS lines" "$obs_lines" "5"
eq "every line is OBS- or HB-tagged" "$(grep -cvE '^(OBS|HB)	' "$out" || true)" "0"

# fra leader arrivals (short id framachine, region fra), both ingest paths tagged.
row_has "fra blk 50000 via=pull @ tms=1000"  "OBS" "framachine" "fra" "blk=50000" "via=pull" "tms=1000"
row_has "fra blk 50001 via=push @ tms=3000"  "OBS" "framachine" "fra" "blk=50001" "via=push" "tms=3000"
# iad + gru arrivals for the SAME block hash (the alignment key).
row_has "iad blk 50000 @ tms=1300"           "OBS" "iadmachine" "iad" "blk=50000" "hash=aabbccdd" "tms=1300"
row_has "gru blk 50000 via=swarm-hdr @ 1900" "OBS" "grumachine" "gru" "blk=50000" "via=swarm-hdr" "tms=1900"

# Bootstrap noise is neither an arrival nor a heartbeat → never emitted.
none_has "bootstrap line excluded" "dial failed"
# A STOPPED machine is excluded from BOTH streams (its unique arrival hash + heartbeat blk vanish).
none_has "stopped machine arrival excluded"   "ffffffff"
none_has "stopped machine heartbeat excluded" "blk=40404"

# --- HB heartbeats (TW-1d / #180): the regular, all-6-regions convergence source -----------------
# 2 heartbeats each on the 6 started machines (fra/iad/gru/sjc/sin/nrt) = 12 HB lines.
hb_lines="$(grep -c '^HB	' "$out" || true)"
eq "12 HB lines" "$hb_lines" "12"

# Each HB line carries: id, region, the fly-log .timestamp, then the verbatim 💓 message with blk/slot.
row_has "fra heartbeat t0 (blk 50000 @ 12:00:00)" "HB" "framachine" "fra" "2022-11-05T12:00:00Z" "blk=50000" "slot=1000000"
row_has "fra heartbeat t1 (blk 50001 @ 12:00:15)" "HB" "framachine" "fra" "2022-11-05T12:00:15Z" "blk=50001"
# gru lags a block behind at t0 (the convergence signal).
row_has "gru heartbeat lagging (blk 49999 @ t0)"  "HB" "grumachine" "gru" "2022-11-05T12:00:00Z" "blk=49999"

# ALL 6 regions appear in the HB stream (the whole point of #180 — Panel B under-samples on
# arrivals, but every machine heartbeats). Assert one HB line per region.
for r in fra iad gru sjc sin nrt; do
  n="$(grep -c "^HB	.*	$r	" "$out" || true)"
  if [ "$n" -ge 1 ]; then echo "  ✓ region $r present in HB stream ($n)"; else
    echo "  ✗ region $r missing from HB stream" >&2; fail=1; fi
done
# Exactly the 6 started regions, no more (the stopped sjc machine does not add a 7th distinct id).
distinct_regions="$(grep '^HB	' "$out" | cut -f3 | sort -u | wc -l | tr -d ' ')"
eq "6 distinct HB regions" "$distinct_regions" "6"

if [ "$fail" -ne 0 ]; then
  echo "relay-tip-wavefront-test: FAIL" >&2
  echo "----- captured OBS -----" >&2
  cat "$out" >&2
  exit 1
fi
echo "relay-tip-wavefront-test: PASS"
