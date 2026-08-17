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
# Fixtures for scripts/check-push-secrets.sh.
#
# This gate is the whole compensating control for a deliberate decision not to rotate a live
# credential (catalogue S-2), so "it cannot fail" and "it always fails" are both fatal here. Both
# directions are pinned: a range carrying the credential shape must be REJECTED, and a clean range
# must be ACCEPTED — because a gate that blocks every push gets switched off, taking the real
# protection with it.
#
# Runs on throwaway repositories, never the real tree. Requires gitleaks/jq, so run inside
# `nix develop`.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GATE="$ROOT/scripts/check-push-secrets.sh"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

for tool in gitleaks jq git; do
  command -v "$tool" >/dev/null 2>&1 || {
    printf 'SKIP: push-secrets-check-test requires %s on PATH (run inside `nix develop`)\n' "$tool"
    exit 0
  }
done
[ -x "$GATE" ] || { printf 'FAIL: missing gate %s\n' "$GATE" >&2; exit 1; }

failures=0
note_pass() { printf '  ✓ %s\n' "$1"; }
note_fail() { printf '  ✗ %s\n' "$1" >&2; failures=$((failures + 1)); }

# Assembled at runtime: a single literal credential in a tracked fixture would itself be a finding in
# this repository, which is the mistake the S-2 runbook made.
uuid_head='b41c7d92-8e35'
uuid_tail='-4a60-b1f2-7c9e04d3a685'
FAKE_UUID_KEY="${uuid_head}${uuid_tail}"

new_repo() {
  local dir="$WORK/$1"
  rm -rf "$dir"; mkdir -p "$dir"
  git -C "$dir" init -q
  git -C "$dir" config user.email fixture@example.invalid
  git -C "$dir" config user.name fixture
  cp "$ROOT/.gitleaks.toml" "$dir/.gitleaks.toml"
  printf 'baseline\n' >"$dir/README"
  git -C "$dir" add -A
  git -C "$dir" commit -q -m baseline
  printf '%s' "$dir"
}

# 1) THE CASE THIS GATE EXISTS FOR: the credential is in a commit inside the pushed range.
repo=$(new_repo carrying)
printf 'pooltool_api_key=%s\n' "$FAKE_UUID_KEY" >"$repo/ops.env"
git -C "$repo" add -A && git -C "$repo" commit -q -m "add reporter"
# Removing it later must NOT unblock the push — the value is still in the range's history. This is
# exactly the real situation: HEAD is clean, history is not.
git -C "$repo" rm -q ops.env && git -C "$repo" commit -q -m "redact"
if (cd "$repo" && "$GATE" --range "HEAD~2..HEAD" >/dev/null 2>&1); then
  note_fail "a credential in the pushed range must be REJECTED even when HEAD is clean"
else
  note_pass "a credential in the pushed range is rejected even when HEAD is clean"
fi

# 2) The other direction — a clean range passes, so the gate is not a permanent block.
repo=$(new_repo clean)
printf 'run identifier: %s\n' "$FAKE_UUID_KEY" >"$repo/run.txt" # bare UUID, no credential wording
git -C "$repo" add -A && git -C "$repo" commit -q -m "add run id"
if (cd "$repo" && "$GATE" --range "HEAD~1..HEAD" >/dev/null 2>&1); then
  note_pass "a clean range passes (a bare UUID is not a credential)"
else
  note_fail "a clean range must pass, else the gate gets switched off"
fi

# 3) The override publishes, and says so. It must exist (there IS a legitimate future push) but must
#    never be the silent default.
repo=$(new_repo override)
printf 'pooltool_api_key=%s\n' "$FAKE_UUID_KEY" >"$repo/ops.env"
git -C "$repo" add -A && git -C "$repo" commit -q -m "add reporter"
if out=$(cd "$repo" && BEAN_ALLOW_SECRET_PUSH=1 "$GATE" --range "HEAD~1..HEAD" 2>&1); then
  case "$out" in
    *"ANYWAY"*) note_pass "the override permits the push and warns that it publishes the key" ;;
    *) note_fail "the override passed but did not warn: $out" ;;
  esac
else
  note_fail "BEAN_ALLOW_SECRET_PUSH should permit the push but it was refused"
fi

# 4) FAIL-CLOSED: no ruleset means the credential rule is absent, so a "clean" verdict would be a lie.
repo=$(new_repo noconfig)
printf 'pooltool_api_key=%s\n' "$FAKE_UUID_KEY" >"$repo/ops.env"
git -C "$repo" add -A && git -C "$repo" commit -q -m "add reporter"
rm -f "$repo/.gitleaks.toml"
if (cd "$repo" && "$GATE" --range "HEAD~1..HEAD" >/dev/null 2>&1); then
  note_fail "a missing .gitleaks.toml must abort the gate, not pass the push"
else
  note_pass "a missing ruleset fails the gate instead of passing the push"
fi

# 5) A branch deletion pushes no objects and must not be blocked by a scan of nothing.
repo=$(new_repo deletion)
ZERO=$(git -C "$repo" hash-object --stdin </dev/null | tr '0-9a-f' '0')
if out=$(cd "$repo" && printf 'refs/heads/gone %s refs/heads/gone %s\n' "$ZERO" "$(git -C "$repo" rev-parse HEAD)" | "$GATE" origin 2>&1); then
  note_pass "a branch deletion is not blocked"
else
  note_fail "a branch deletion should not be blocked: $out"
fi

if [ "$failures" -ne 0 ]; then
  printf '%s\n' "PUSH_SECRET_GATE_SELFTEST_FAILED ($failures case(s))" >&2
  exit 1
fi
printf '%s\n' 'PASS: push-secret gate fixtures'
