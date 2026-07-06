#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Offline test for scripts/relay-wavefront-pdf.sh (the collect+render ORCHESTRATOR of the visual
# tip-diffusion wavefront, TW-1b / #174). The orchestrator manages its OWN nix (a fly wrapper for the
# collect step + the rWrapper for the R render), so — exactly like regen-forge-pdfs.sh — it MUST NOT
# be run inside `nix develop` (a nested dev shell makes the render fail silently). This pins that
# bare-nix guard without touching fly/gradle/nix/R: with IN_NIX_SHELL set it must refuse fast (exit 2)
# and say so. The render logic itself is covered by scripts/test/relay-wavefront-plot-test.R.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$repo_root/scripts/relay-wavefront-pdf.sh"
fail=0

echo "relay-wavefront-pdf-test:"

# The guard is the FIRST thing the script does, before any nix/fly/gradle call, so this is instant.
out="$(IN_NIX_SHELL=1 bash "$script" 2>&1)"; rc=$?
if [ "$rc" -eq 2 ]; then echo "  ✓ refuses inside nix develop (exit 2)"; else
  echo "  ✗ expected exit 2 inside nix develop, got $rc" >&2; fail=1; fi
if printf '%s' "$out" | grep -Fq "do NOT run inside 'nix develop'"; then
  echo "  ✓ prints the bare-nix guard message"; else
  echo "  ✗ missing the bare-nix guard message" >&2; fail=1; fi

if [ "$fail" -ne 0 ]; then
  echo "relay-wavefront-pdf-test: FAIL" >&2
  echo "----- captured -----" >&2; printf '%s\n' "$out" >&2
  exit 1
fi
echo "relay-wavefront-pdf-test: PASS"
