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
# The runner preflight for .github/workflows/ci.yml (BEAN-AR2-28).
#
# Every job in that workflow runs this first, naming itself. It reads the declared runner contract
# (config/architecture/ci-runner-requirements.txt) and refuses to continue when a tool that job
# cannot work without is missing — printing WHICH tool and WHY the job needs it.
#
# The rule it enforces is one-directional on purpose: a missing tool is a BROKEN GATE, never a
# skipped one. Before this existed the `tests` job carried that reasoning inline while the `policy`
# job had no preflight at all and simply died several minutes later inside `make policy-check`, at
# the first gitleaks invocation, with an error that says nothing about runner provisioning. Same
# outcome, far worse diagnosis — and diagnosis is the whole value of failing loudly.
#
# Fail-closed in three further directions, because a preflight that passes when it cannot do its job
# is worse than no preflight: an unreadable manifest fails, a job with no declared rows fails (an
# undeclared job is an unreviewed job, not a job that needs nothing), and a malformed row fails.
#
# In CI it runs as `nix develop -c scripts/ci-preflight.sh <job>`, so it checks the devshell's PATH,
# which is what the job steps use.
#
# Usage: scripts/ci-preflight.sh <job-name>
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
MANIFEST=${BEAN_CI_RUNNER_MANIFEST:-$ROOT/config/architecture/ci-runner-requirements.txt}

fail() {
  printf 'CI_GATE_UNAVAILABLE: %s\n' "$1" >&2
  exit 1
}

if [ "$#" -ne 1 ] || [ -z "${1:-}" ]; then
  printf 'usage: %s <job-name>\n' "$0" >&2
  exit 2
fi
job=$1

[ -f "$MANIFEST" ] \
  || fail "missing runner contract $MANIFEST — refusing to vouch for an undeclared runner"

# One pass, tab-separated. Rows for other jobs are ignored; a row for THIS job with fewer than three
# fields is a hard error rather than a silently-dropped requirement.
rows=$(
  awk -F'\t' -v job="$job" '
    { sub(/#.*$/, "") }
    /^[[:space:]]*$/ { next }
    $1 != job { next }
    { print }
  ' "$MANIFEST"
)

if [ -z "$rows" ]; then
  printf 'CI_GATE_UNAVAILABLE: job "%s" has no rows in %s.\n' "$job" "$MANIFEST" >&2
  printf '%s\n' \
    'An undeclared job is an unreviewed job, not a job that needs nothing. Declare what the' \
    'runner owes it (one <job><TAB><tool><TAB><reason> row per tool), or remove the job.' >&2
  exit 1
fi

missing=""
present=0
while IFS=$'\t' read -r _job tool reason; do
  [ -n "${tool:-}" ] && [ -n "${reason:-}" ] \
    || fail "malformed row for job \"$job\" in $MANIFEST (need <job><TAB><tool><TAB><reason>)"
  if command -v "$tool" >/dev/null 2>&1; then
    present=$((present + 1))
  else
    missing="$missing $tool"
    printf '✗ %s — absent, but %s needs it: %s\n' "$tool" "$job" "$reason" >&2
  fi
done <<EOF
$rows
EOF

if [ -n "$missing" ]; then
  printf '\nCI_GATE_UNAVAILABLE job=%s missing=%s\n' "$job" "${missing# }" >&2
  printf '%s\n' \
    'This runner does not meet the contract recorded in' \
    "  $MANIFEST" \
    'so this job cannot prove anything. It fails rather than skipping: a skipped gate reports a' \
    'green that no evidence stands behind, which is the exact failure this workflow exists to' \
    'prevent. Provide a runner that meets the contract, or amend the contract deliberately.' \
    'The workflow does not install the toolchain itself — see the manifest header for why.' >&2
  exit 1
fi

printf 'PASS: ci preflight (job=%s, %s declared tool(s) present)\n' "$job" "$present"
