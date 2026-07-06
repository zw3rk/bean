#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Offline test for scripts/relay-tip-wavefront.sh (the COLLECTOR half of the tip-diffusion wavefront,
# TW-1 / #173). It drives the collector against a SYNTHETIC fixture (RELAY_WAVEFRONT_FIXTURE) and
# asserts the OBS-tagged TSV stream it emits: one line per started machine × [tip-arrival] message,
# with the short machine id + region prepended — and that heartbeat/noise lines and STOPPED machines
# are excluded. The align/render half is unit-tested in Java (TipWavefrontTest); here we pin only the
# shell's scrape/format. No fly, no network, no gradle.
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

# Every emitted line is OBS-tagged (the aggregator's wire); the count is 5 arrivals across 3 started
# machines (fra: blk 50000 pull + blk 50001 push; iad: 50000 + 50001; gru: 50000 swarm-hdr).
obs_lines="$(grep -c '^OBS	' "$out" || true)"
eq "5 OBS lines" "$obs_lines" "5"
eq "no non-OBS lines" "$(grep -cv '^OBS	' "$out" || true)" "0"

# fra leader arrivals (short id framachine, region fra), both ingest paths tagged.
row_has "fra blk 50000 via=pull @ tms=1000"  "OBS" "framachine" "fra" "blk=50000" "via=pull" "tms=1000"
row_has "fra blk 50001 via=push @ tms=3000"  "OBS" "framachine" "fra" "blk=50001" "via=push" "tms=3000"
# iad + gru arrivals for the SAME block hash (the alignment key).
row_has "iad blk 50000 @ tms=1300"           "OBS" "iadmachine" "iad" "blk=50000" "hash=aabbccdd" "tms=1300"
row_has "gru blk 50000 via=swarm-hdr @ 1900" "OBS" "grumachine" "gru" "blk=50000" "via=swarm-hdr" "tms=1900"

# Heartbeat + bootstrap lines are NOT arrivals → never emitted.
none_has "heartbeat line excluded" "[relay preview]"
none_has "bootstrap line excluded" "dial failed"
# A STOPPED machine's arrivals are excluded (its unique hash never appears).
none_has "stopped machine excluded" "ffffffff"

if [ "$fail" -ne 0 ]; then
  echo "relay-tip-wavefront-test: FAIL" >&2
  echo "----- captured OBS -----" >&2
  cat "$out" >&2
  exit 1
fi
echo "relay-tip-wavefront-test: PASS"
