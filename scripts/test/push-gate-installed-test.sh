#!/usr/bin/env bash
#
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
# Fixtures for scripts/check-push-gate-installed.sh (BEAN-AR2-29).
#
# Each case is one of the silent ways the push-secret gate stops protecting a clone. Before this
# checker existed all four looked identical from inside the repository: every other gate green, and
# the next `git push` unguarded.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GATE="$ROOT/scripts/check-push-gate-installed.sh"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

[ -x "$GATE" ] || { printf 'FAIL: missing gate %s\n' "$GATE" >&2; exit 1; }

failures=0
note_pass() { printf '  ✓ %s\n' "$1"; }
note_fail() { printf '  ✗ %s\n' "$1" >&2; failures=$((failures + 1)); }

hooks_dir() {
  local d="$WORK/$1"
  rm -rf "$d"
  mkdir -p "$d"
  printf '%s' "$d"
}

# 1) An armed hook passes. A checker that can only fail is one nobody runs.
d=$(hooks_dir armed)
printf '#!/bin/sh\nexec "$(git rev-parse --show-toplevel)"/scripts/check-push-secrets.sh "$@"\n' \
  >"$d/pre-push"
chmod +x "$d/pre-push"
if out=$("$GATE" "$d" 2>&1); then
  case "$out" in
    *"push-secret gate armed"*) note_pass "an armed hook passes" ;;
    *) note_fail "armed hook passed without saying so: $out" ;;
  esac
else
  note_fail "an armed hook must pass: $out"
fi

# 2) THE COMMON CASE: a clone that never ran `make install-hooks`.
d=$(hooks_dir bare)
if out=$("$GATE" "$d" 2>&1); then
  note_fail "a hooks directory with no pre-push must be REJECTED: $out"
else
  case "$out" in
    *PUSH_GATE_NOT_ARMED*"no pre-push hook"*) note_pass "an uninstalled hook is rejected" ;;
    *) note_fail "rejected, but not for the missing hook: $out" ;;
  esac
fi

# 3) The quietest failure: the hook is there but not executable, so git skips it without a word.
d=$(hooks_dir nonexec)
printf '#!/bin/sh\nscripts/check-push-secrets.sh "$@"\n' >"$d/pre-push"
chmod -x "$d/pre-push"
if "$GATE" "$d" >/dev/null 2>&1; then
  note_fail "a non-executable hook must be rejected — git skips it silently"
else
  note_pass "a non-executable hook is rejected"
fi

# 4) Presence is not wiring: a hook that no longer calls the credential gate is the same exposure
#    with a reassuring file in place.
d=$(hooks_dir unwired)
printf '#!/bin/sh\nscripts/check-license-headers.sh\n' >"$d/pre-push"
chmod +x "$d/pre-push"
if out=$("$GATE" "$d" 2>&1); then
  note_fail "a hook that does not invoke the secret gate must be rejected: $out"
else
  case "$out" in
    *"does not invoke"*) note_pass "a hook that lost the secret gate is rejected" ;;
    *) note_fail "rejected, but not for the missing invocation: $out" ;;
  esac
fi

# 5) A dangling symlink — what `make install-hooks` leaves behind if the target is later moved.
d=$(hooks_dir dangling)
ln -s "$d/nowhere.sh" "$d/pre-push"
if "$GATE" "$d" >/dev/null 2>&1; then
  note_fail "a dangling hook symlink must be rejected"
else
  note_pass "a dangling hook symlink is rejected"
fi

# 6) The committed hook really does wire the gate — the property `make install-hooks` relies on.
if grep -q 'check-push-secrets\.sh' "$ROOT/scripts/hooks/pre-push"; then
  note_pass "scripts/hooks/pre-push invokes the credential gate"
else
  note_fail "scripts/hooks/pre-push no longer invokes scripts/check-push-secrets.sh"
fi

if [ "$failures" -ne 0 ]; then
  printf '%s\n' "PUSH_GATE_INSTALLED_SELFTEST_FAILED ($failures case(s))" >&2
  exit 1
fi
printf '%s\n' 'PASS: push-gate installation fixtures'
