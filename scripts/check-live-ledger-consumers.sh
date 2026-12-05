#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# fold-l0 S4e: pin the LiveLedger consumer migration.
#
# Counts the pre-fold read seams against config/architecture/live-ledger-consumers.txt, which
# holds the exact occurrence count per pattern. Any deviation fails: a new direct
# `.ledgerState()` reader (or a new nonce/opcert/governance sideline) is a reviewable act, and a
# count that dropped means a step moved readers and must update the manifest down — the
# allowlist only shrinks. Counts print on every run, passing or failing, so each step's report
# can quote them.
#
# Patterns (extended regex, counted with `grep -o` over every tracked Java source, tests
# included — fixtures read the tracker directly and stay):
#   \.ledgerState\(\) / ::ledgerState  the deprecated direct seam (AL rows, L3 deletes it)
#   readCore\(                         LiveLedger read sites (atTip/viewAt through the gate)
#   HeaderMonitorEpochNonceView        the N2C nonce/opcert source that stays in L0 (Q5/N4)
#   LiveEpochNonce                     the forge's multi-peer η source (unchanged in L0)
#   SettledNonceCheckpointer           the settled nonce snapshots (unchanged in L0)
#   ::govState / ::delegationState     the GovernanceTracker reads (GT stays until L3)
#
# `readCore\(` counts call sites, not the substring: a comment mentioning readCore must not
# break the gate, and `readCoreAt` internals are the adapter's own business.
#
# Usage: scripts/check-live-ledger-consumers.sh [REPOSITORY]
set -euo pipefail

if (($# > 1)); then
  printf 'usage: scripts/check-live-ledger-consumers.sh [REPOSITORY]\n' >&2
  exit 2
fi

if (($#)); then
  ROOT=$(cd "$1" && pwd -P)
else
  ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
fi

MANIFEST="$ROOT/config/architecture/live-ledger-consumers.txt"

fail() {
  printf 'LIVE_LEDGER_CONSUMER_BOUNDARY_FAILED: %s\n' "$1" >&2
  exit 1
}

[[ -f "$MANIFEST" ]] || fail "manifest missing: $MANIFEST"

# Tracked sources only, so untracked scratch cannot change the verdict. git ls-files
# failing (not a work tree) must fail the gate, not read as "no sources".
if ! files=$(cd "$ROOT" && git ls-files '*.java' 2>/dev/null); then
  fail "git ls-files failed — cannot enumerate Java sources"
fi
[[ -n "$files" ]] || fail "no tracked Java sources"

declare -a patterns=()
declare -a expected=()
while IFS= read -r line || [[ -n "$line" ]]; do
  # Strip comments, skip blanks. `read -r` keeps the pattern backslashes intact.
  line="${line%%#*}"
  [[ "$line" =~ ^[[:space:]]*$ ]] && continue
  pat="${line%%[[:space:]]*}"
  count="${line##*[[:space:]]}"
  [[ "$count" =~ ^[0-9]+$ ]] || fail "manifest line parses to no count: $line"
  patterns+=("$pat")
  expected+=("$count")
done <"$MANIFEST"
((${#patterns[@]} > 0)) || fail "manifest declares no patterns; it cannot vouch for anything"

mismatches=0
printf '%-28s %10s %10s\n' "pattern" "manifest" "actual"
for i in "${!patterns[@]}"; do
  # `|| true`: a pattern with zero occurrences must count as zero — grep (and xargs
  # relaying its exit 1) would otherwise trip `pipefail` and abort the gate.
  actual=$(cd "$ROOT" && printf '%s\n' "$files" | tr '\n' '\0' \
    | xargs -0 grep -h -o -E -e "${patterns[$i]}" 2>/dev/null | wc -l || true)
  actual=$(printf '%s' "$actual" | tr -d '[:space:]')
  printf '%-28s %10s %10s\n' "${patterns[$i]}" "${expected[$i]}" "$actual"
  if [[ "$actual" != "${expected[$i]}" ]]; then
    printf '  drift: %s manifest=%s actual=%s\n' "${patterns[$i]}" "${expected[$i]}" "$actual" >&2
    mismatches=$((mismatches + 1))
  fi
done

if ((mismatches > 0)); then
  fail "$mismatches pattern(s) drifted — a new use fails the gate; a moved reader updates the manifest down in its step"
fi
printf 'live-ledger consumers: all %d patterns match the manifest\n' "${#patterns[@]}"
