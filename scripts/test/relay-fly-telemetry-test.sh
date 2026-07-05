#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Offline test for scripts/relay-fly-telemetry.sh. It drives the script against a SYNTHETIC fixture
# (RELAY_TELEMETRY_FIXTURE) with hand-picked values and a pinned wall-clock (RELAY_TELEMETRY_NOW), so
# every derived cell — Δ sign, CARRY verdict, the wall-clock LAG, and the buffer-window dial/inbound
# counts — is known by construction and asserted exactly. No fly, no network.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
fixture="$repo_root/scripts/test/fixtures/relay-fly-telemetry"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# Pinned so LAG is deterministic. preview anchor 1666656000, slot 1000000 ⇒ 42s behind.
#                                 preprod anchor 1655683200, slot 11972742 ⇒ 100s ⇒ "1m".
now=1667656042
out="$tmp/telemetry.out"
env RELAY_TELEMETRY_FIXTURE="$fixture" RELAY_TELEMETRY_NOW="$now" \
  bash "$repo_root/scripts/relay-fly-telemetry.sh" >"$out"

fail=0
check() { # <description> <grep-args...>
  local desc="$1"; shift
  if grep -Eq "$@" "$out"; then
    echo "  ✓ $desc"
  else
    echo "  ✗ $desc" >&2
    fail=1
  fi
}
# A row-level check: SOME single output line must contain ALL the given fixed substrings. Implemented
# as a progressive per-line grep filter — a line survives every stage iff it contains every substring.
row_has() { # <description> <substr...>
  local desc="$1"; shift
  local lines pat
  lines="$(cat "$out")"
  for pat in "$@"; do
    lines="$(printf '%s\n' "$lines" | grep -F -- "$pat" || true)"
  done
  if [ -n "$lines" ]; then
    echo "  ✓ $desc"
  else
    echo "  ✗ $desc" >&2
    fail=1
  fi
}

echo "relay-fly-telemetry-test:"

check "summary counts 2/3 started"              '2/3 machines started'

# preview heartbeat row (region fra, machine aaaaaaaaaa): tip 1000000, Δ +128, CARRY adv, LAG 42s.
check "preview section header"                  '━━ preview  \(magic 2 · fan-out :3001\)'
row_has "preview aaaa row: slot/Δ/carry/lag"    "aaaaaaaaaa" "1000000" "+128" "adv" "42s"
row_has "preview aaaa row: peer gauges"         "aaaaaaaaaa" "19" "11" "27"

# preprod heartbeat row: PARKED ⇒ CARRY PARK, LAG 1m.
check "preprod section header"                  '━━ preprod  \(magic 1 · fan-out :3002\)'
row_has "preprod aaaa row: parked + lag"        "aaaaaaaaaa" "11972742" "PARK" "1m"

# leios heartbeat row: Δ +28, no wall-clock anchor ⇒ LAG '-'.
check "leios section header"                    '━━ leios  \(magic 164 · fan-out :3003\)'
row_has "leios bbbb row: slot/Δ"                "bbbbbbbbbb" "3274092" "+28"

# Stopped machine with no log buffer ⇒ placeholder no-hb rows under its group's nets.
row_has "stopped ccc preview no-hb"             "cccccccccc" "stopped" "no-hb"

# Peering table (machine-level buffer counts): aaaa 1 ok / 3 fail / 1 learned / 1 inbound.
check "peering section header"                  '━━ peering'
row_has "peering aaaa counts"                   "aaaaaaaaaa" "relays" "started"
row_has "peering bbbb has 5 dial fails"         "bbbbbbbbbb" "leios"

# Exact dial counts via a field-aware check (peering rows: region mach group state ok fail learned inbound).
ok_aaaa="$(awk '/aaaaaaaaaa/ && /relays/ && /started/ {print $5}' "$out" | tail -1)"
fail_aaaa="$(awk '/aaaaaaaaaa/ && /relays/ && /started/ {print $6}' "$out" | tail -1)"
fail_bbbb="$(awk '/bbbbbbbbbb/ && /leios/ {print $6}' "$out" | tail -1)"
eq() { # <description> <actual> <expected>
  if [ "$2" = "$3" ]; then echo "  ✓ $1"; else echo "  ✗ $1 (got '$2', want '$3')" >&2; fail=1; fi
}
eq "aaaa dial-ok=1"   "$ok_aaaa"   "1"
eq "aaaa dial-fail=3" "$fail_aaaa" "3"
eq "bbbb dial-fail=5" "$fail_bbbb" "5"

if [ "$fail" -ne 0 ]; then
  echo "relay-fly-telemetry-test: FAIL" >&2
  echo "----- captured output -----" >&2
  cat "$out" >&2
  exit 1
fi
echo "relay-fly-telemetry-test: PASS"
