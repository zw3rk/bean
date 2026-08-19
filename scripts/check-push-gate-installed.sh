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
# Is the push-secret gate actually armed in THIS clone? (BEAN-AR2-29)
#
# scripts/check-push-secrets.sh is the whole compensating control for a live, deliberately unrotated
# credential. It is a pre-push hook, so it protects exactly one thing: a clone that installed it.
# Three states make it inert, and all three are silent — the repository looks identical, every other
# gate stays green, and the first symptom is the push that publishes the key:
#
#   1. `make install-hooks` was never run (a fresh clone, or `git init` reset .git/hooks);
#   2. `core.hooksPath` points somewhere else, so the committed hooks are never consulted;
#   3. a pre-push hook exists but no longer invokes the secret gate (hand-edited, or a copy that
#      predates it).
#
# This turns all three into a loud verdict. It resolves the EFFECTIVE hooks directory via
# `git rev-parse --git-path hooks`, which honours core.hooksPath, rather than assuming .git/hooks.
#
# WHAT IT STILL CANNOT DO. `git push --no-verify` bypasses every pre-push hook, and no repository
# content can prevent that. This check proves the hook is armed; it cannot prove it will be
# consulted. The controls that hold regardless of the client are server-side (a pre-receive rule or
# provider branch protection), and the fix that ends the exposure is rotating the key. Both are
# owner decisions outside this tree.
#
# Deliberately NOT a `make policy-check` prerequisite: a CI checkout legitimately has no hooks
# installed, and wiring an unavoidable red into the publication-boundary gate is how gates get
# switched off. Same reasoning the Makefile records for tech-debt-check and test-pairing-check.
# Run it with `make push-gate-check`; `make install-hooks` runs it too, so installation is verified
# rather than assumed.
#
# Usage: scripts/check-push-gate-installed.sh [hooks-dir]
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)

fail() {
  printf 'PUSH_GATE_NOT_ARMED: %s\n' "$1" >&2
  printf '%s\n' \
    '' \
    'Arm it with:  make install-hooks' \
    'Then re-check with:  make push-gate-check' >&2
  exit 1
}

if [ "$#" -ge 1 ]; then
  hooks=$1
else
  command -v git >/dev/null 2>&1 || fail "git is not on PATH, so the hooks directory is unknowable"
  hooks=$(cd "$ROOT" && git rev-parse --git-path hooks 2>/dev/null) \
    || fail "not a git working tree — nothing to arm"
  case "$hooks" in
    /*) ;;
    *) hooks="$ROOT/$hooks" ;;
  esac
fi

configured=$( (cd "$ROOT" 2>/dev/null && git config --get core.hooksPath) 2>/dev/null || true)
if [ -n "$configured" ]; then
  printf 'note: core.hooksPath is set to "%s" — the committed hooks are only consulted if that\n' \
    "$configured"
  printf '      is where they are installed. Effective hooks directory: %s\n' "$hooks"
fi

[ -d "$hooks" ] || fail "no hooks directory at $hooks"

hook="$hooks/pre-push"
if [ ! -e "$hook" ]; then
  fail "no pre-push hook at $hook — every push in this clone is ungated"
fi
if [ ! -x "$hook" ]; then
  # Git skips a non-executable hook without a word. This is the quietest of the three states.
  fail "$hook is not executable — git skips it silently, so the gate never runs"
fi

# Content, not just presence: a hook that exists but no longer calls the secret gate is the same
# exposure with a reassuring file in place. Follow the symlink `make install-hooks` creates.
target=$hook
if [ -L "$hook" ]; then
  resolved=$(cd "$(dirname "$hook")" && readlink "$hook")
  case "$resolved" in
    /*) target=$resolved ;;
    *) target="$(dirname "$hook")/$resolved" ;;
  esac
  [ -e "$target" ] || fail "$hook is a symlink to a missing file ($resolved)"
fi

grep -q 'check-push-secrets\.sh' "$target" \
  || fail "$hook does not invoke scripts/check-push-secrets.sh — the credential gate is not wired"

[ -x "$ROOT/scripts/check-push-secrets.sh" ] \
  || fail "$ROOT/scripts/check-push-secrets.sh is missing or not executable"

printf '✓ push-secret gate armed: %s runs scripts/check-push-secrets.sh\n' "$hook"
printf '  residue (unclosable locally): `git push --no-verify` bypasses every pre-push hook.\n'
printf '  The controls that bind a client are server-side; the fix that ends it is key rotation.\n'
