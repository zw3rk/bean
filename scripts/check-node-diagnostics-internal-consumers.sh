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
# Audit the REAL consumer's coupling to node-diagnostics.
#
# check-node-diagnostics-supported-api.sh enforces the external-consumer policy by grepping one
# checked-in sample consumer's source. That cannot constrain a real consumer: the published jar ships
# every `public` class, `internal` packages included, and the only consumer this repository actually
# builds — node-app — was never examined. This gate examines it, and diffs its imports against
# config/architecture/node-diagnostics-internal-consumers.txt in BOTH directions, so that:
#
#   * a new import of an undeclared diagnostics type fails (adding one becomes a reviewable act);
#   * a declared entry the node no longer imports also fails (an unpruned manifest describes nothing).
#
# Usage: scripts/check-node-diagnostics-internal-consumers.sh [REPOSITORY]
set -euo pipefail

if (($# > 1)); then
  printf 'usage: scripts/check-node-diagnostics-internal-consumers.sh [REPOSITORY]\n' >&2
  exit 2
fi

if (($#)); then
  ROOT=$(cd "$1" && pwd -P)
else
  ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
fi

MANIFEST="$ROOT/config/architecture/node-diagnostics-internal-consumers.txt"
CONSUMER_DIR="node-app"

fail() {
  printf 'DIAGNOSTICS_CONSUMER_BOUNDARY_FAILED: %s\n' "$1" >&2
  exit 1
}

[[ -f "$MANIFEST" ]] || fail "manifest missing: $MANIFEST"
[[ -d "$ROOT/$CONSUMER_DIR" ]] || fail "consumer directory missing: $CONSUMER_DIR"

# Declared surface: strip comments and blanks, sort. A manifest that parses to nothing is a failure
# rather than a vacuous pass — an empty allowlist would otherwise "pass" a consumer that imports
# nothing and silently accept the file being truncated.
declared=$(sed -e 's/#.*$//' -e '/^[[:space:]]*$/d' -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' \
  "$MANIFEST" | sort -u)
[[ -n "$declared" ]] || fail "manifest declares no types; it cannot vouch for anything"

# Actual surface. Only tracked files, so untracked scratch or another agent's worktree cannot change
# the verdict. `git ls-files` failing (not a work tree) must fail the gate, not read as "no imports".
if ! files=$(cd "$ROOT" && git ls-files "$CONSUMER_DIR/*.java" 2>/dev/null); then
  fail "git ls-files failed — cannot enumerate $CONSUMER_DIR sources"
fi
[[ -n "$files" ]] || fail "no tracked Java sources under $CONSUMER_DIR"

actual=$(cd "$ROOT" && printf '%s\n' "$files" | tr '\n' '\0' \
  | xargs -0 grep -h -E '^[[:space:]]*import[[:space:]]+com\.zw3rk\.bean\.diagnostics\.' \
  | sed -e 's/^[[:space:]]*import[[:space:]]*//' -e 's/;.*$//' \
    -e 's/^static[[:space:]]*//' -e 's/[[:space:]]*$//' \
  | sort -u)

undeclared=$(comm -23 <(printf '%s\n' "$actual") <(printf '%s\n' "$declared") || true)
stale=$(comm -13 <(printf '%s\n' "$actual") <(printf '%s\n' "$declared") || true)

status=0
if [[ -n "$undeclared" ]]; then
  printf '%s\n' \
    "$CONSUMER_DIR imports diagnostics types that are NOT declared in the manifest:" >&2
  printf '  %s\n' $undeclared >&2
  printf '%s\n' \
    "Add them deliberately (they become part of the module's real surface) or drop the import." >&2
  status=1
fi
if [[ -n "$stale" ]]; then
  printf '%s\n' "the manifest declares diagnostics types $CONSUMER_DIR no longer imports:" >&2
  printf '  %s\n' $stale >&2
  printf '%s\n' "Prune them; a manifest nobody prunes stops describing the boundary." >&2
  status=1
fi
[[ $status -eq 0 ]] || fail "declared and actual diagnostics coupling disagree"

internal=$(printf '%s\n' "$actual" | grep -c '\.internal\.' || true)
printf 'PASS: node-diagnostics consumer boundary (%s declared types, %s in internal packages)\n' \
  "$(printf '%s\n' "$declared" | grep -c .)" "$internal"
