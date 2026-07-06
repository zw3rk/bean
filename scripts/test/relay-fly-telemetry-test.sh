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

# --- SW-1a honest-staleness sub-test (gap a) --------------------------------------------------------
# A THROWAWAY fixture (keeps the primary one untouched): one machine genuinely STALE (below the
# gossiped fleet-max, so the heartbeat emits "⚠ STALE (behind fleet max N)") and one caught-up /
# fleet-leading machine that is quiet (Δ=0, NO warning). The old blind heuristic would flag the quiet
# leader PARKED; the fix must show it `idle` and flag ONLY the stale one, surfacing the FLEET-MAX ref.
stalefix="$tmp/stalefix"
mkdir -p "$stalefix"
cat >"$stalefix/machines.json" <<'JSON'
[
  {"id":"stalemachine1","region":"sjc","state":"started","config":{"metadata":{"fly_process_group":"relays"}}},
  {"id":"leadermach002","region":"fra","state":"started","config":{"metadata":{"fly_process_group":"relays"}}}
]
JSON
# stale machine: served tip 48000, quiet AND genuinely below fleet-max 49165 ⇒ ⚠ STALE.
printf '%s\n' \
  '{"message":"💓 [relay preview] tip slot=1000000 blk=48000 Δ=0 | peers ext-parked=1 ext=2 int=5 conns=7 ⚠ STALE (behind fleet max 49165)"}' \
  >"$stalefix/stalemachine1.json"
# leading machine: AT the fleet-leading tip 49165, quiet (Δ=0) but NO warning ⇒ must be idle, not PARK.
printf '%s\n' \
  '{"message":"💓 [relay preview] tip slot=1000000 blk=49165 Δ=0 | peers ext-parked=1 ext=2 int=5 conns=7"}' \
  >"$stalefix/leadermach002.json"

stale_out="$tmp/stale.out"
env RELAY_TELEMETRY_FIXTURE="$stalefix" RELAY_TELEMETRY_NOW="$now" \
  bash "$repo_root/scripts/relay-fly-telemetry.sh" >"$stale_out"

# The stale machine (short id stalemachi) is flagged STALE with the fleet-max reference shown.
if grep -F "stalemachi" "$stale_out" | grep -Fq "STALE" \
   && grep -F "stalemachi" "$stale_out" | grep -Fq "49165"; then
  echo "  ✓ stale machine flagged STALE + FLEET-MAX 49165"
else echo "  ✗ stale machine flagged STALE + FLEET-MAX 49165" >&2; fail=1; fi

# The caught-up leading machine is NOT false-flagged: its preview row is idle (no PARK, no STALE).
lead_carry="$(grep -F "leadermach" "$stale_out" | grep -F "49165" | awk '{print $7}' | head -1)"
eq "leading quiet machine carry=idle (not PARK)" "$lead_carry" "idle"
if grep -F "leadermach" "$stale_out" | grep -F "49165" | grep -Eq 'PARK|STALE'; then
  echo "  ✗ leading machine must NOT be PARK/STALE" >&2; fail=1
else echo "  ✓ leading machine not false-flagged PARK/STALE"; fi

if [ "$fail" -ne 0 ]; then
  echo "relay-fly-telemetry-test: FAIL" >&2
  echo "----- captured output -----" >&2
  cat "$out" >&2
  exit 1
fi
echo "relay-fly-telemetry-test: PASS"
