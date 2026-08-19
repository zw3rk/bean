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
# Static contract check for .github/workflows/ci.yml (BEAN-AR2-27 / BEAN-AR2-28).
#
# Two properties of that workflow were only ever true by inspection, and both were found untrue by
# review:
#
#   AR2-27  The trigger set was `workflow_dispatch` + `pull_request`. Every merge to master and
#           every direct push therefore executed ZERO tests. The gate covered the review window and
#           nothing else, which is precisely the window in which the code is not yet the code.
#   AR2-28  The `tests` job preflighted its toolchain; the `policy` job did not, and dies on a
#           hosted image the moment `make policy-check` reaches gitleaks. Neither job's runner
#           expectation was written down anywhere.
#
# Both are now invariants rather than intentions. This asserts, in both directions:
#
#   1. the workflow fires on `push` to master and on `pull_request`;
#   2. every job runs `scripts/ci-preflight.sh <its own name>` before doing work;
#   3. every job is declared in config/architecture/ci-runner-requirements.txt, and every declared
#      job still exists in the workflow (so the contract cannot rot in either direction).
#
# It is a text/`awk` reader rather than a YAML parser because the toolchain provisioned for this
# repository has no YAML library it could rely on, and a gate that needs an unpinned dependency to
# run is a gate that stops running. The shapes it accepts are narrow and asserted by fixtures in
# scripts/test/ci-runner-contract-test.sh.
#
# Usage: scripts/check-ci-runner-contract.sh [workflow] [manifest]
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
WORKFLOW=${1:-$ROOT/.github/workflows/ci.yml}
MANIFEST=${2:-$ROOT/config/architecture/ci-runner-requirements.txt}

fail() {
  printf 'CI_CONTRACT_VIOLATION: %s\n' "$1" >&2
  exit 1
}

[ -f "$WORKFLOW" ] || fail "missing workflow $WORKFLOW"
[ -f "$MANIFEST" ] || fail "missing runner contract $MANIFEST"

# Normalise the workflow into a fact stream: TRIGGER/<name>, PUSHMASTER, JOB/<name>,
# PREFLIGHT/<job>/<argument>. Everything downstream reads facts, not YAML.
facts=$(
  awk '
    /^[A-Za-z_][A-Za-z0-9_-]*:/ {
      top = $0
      sub(/:.*/, "", top)
      cur = ""
      trig = ""
      next
    }
    top == "on" {
      if ($0 ~ /^  [A-Za-z_][A-Za-z0-9_-]*:/) {
        t = $0
        sub(/^  /, "", t)
        sub(/:.*/, "", t)
        printf "TRIGGER %s\n", t
        trig = t
        if (t == "push" && $0 ~ /master/) {
          print "PUSHMASTER"
        }
        next
      }
      if (trig == "push" && $0 ~ /master/) {
        print "PUSHMASTER"
      }
      next
    }
    top == "jobs" {
      if ($0 ~ /^  [A-Za-z_][A-Za-z0-9_-]*:/) {
        j = $0
        sub(/^  /, "", j)
        sub(/:.*/, "", j)
        printf "JOB %s\n", j
        cur = j
        next
      }
      if (cur != "" && match($0, /ci-preflight\.sh[ \t]+[A-Za-z0-9_-]+/)) {
        m = substr($0, RSTART, RLENGTH)
        sub(/^ci-preflight\.sh[ \t]+/, "", m)
        printf "PREFLIGHT %s %s\n", cur, m
      }
    }
  ' "$WORKFLOW"
)

triggers=$(printf '%s\n' "$facts" | sed -n 's/^TRIGGER //p' | sort -u)
jobs=$(printf '%s\n' "$facts" | sed -n 's/^JOB //p' | sort -u)

# AR2-27. `pull_request` alone covers only the review window; post-merge and direct-to-master pushes
# ran nothing at all.
printf '%s\n' "$triggers" | grep -qx 'pull_request' \
  || fail "$WORKFLOW has no pull_request trigger"
printf '%s\n' "$triggers" | grep -qx 'push' \
  || fail "$WORKFLOW has no push trigger — merges and direct pushes would execute nothing (AR2-27)"
printf '%s\n' "$facts" | grep -qx 'PUSHMASTER' \
  || fail "the push trigger in $WORKFLOW does not name master"

[ -n "$jobs" ] || fail "$WORKFLOW declares no jobs"

# AR2-28. Every job states, and checks, what the runner owes it.
for job in $jobs; do
  arg=$(printf '%s\n' "$facts" | sed -n "s/^PREFLIGHT $job //p" | head -1)
  if [ -z "$arg" ]; then
    fail "job \"$job\" never runs scripts/ci-preflight.sh — it would fail deep inside its own
  work with an error that says nothing about runner provisioning (AR2-28)"
  fi
  if [ "$arg" != "$job" ]; then
    fail "job \"$job\" preflights as \"$arg\" — it would check another job's requirements"
  fi
done

declared=$(
  awk -F'\t' '
    { sub(/#.*$/, "") }
    /^[[:space:]]*$/ { next }
    NF < 3 { printf "MALFORMED %s\n", NR; next }
    { print $1 }
  ' "$MANIFEST" | sort -u
)
malformed=$(printf '%s\n' "$declared" | sed -n 's/^MALFORMED //p')
if [ -n "$malformed" ]; then
  fail "malformed row(s) in $MANIFEST at line(s): $(printf '%s' "$malformed" | tr '\n' ' ')
  every row is <job><TAB><tool><TAB><reason>"
fi
declared=$(printf '%s\n' "$declared" | grep -v '^MALFORMED ' || true)

undeclared=$(comm -23 <(printf '%s\n' "$jobs") <(printf '%s\n' "$declared") || true)
if [ -n "$undeclared" ]; then
  printf 'CI_CONTRACT_VIOLATION: job(s) with no declared runner requirement:\n' >&2
  printf '  %s\n' $undeclared >&2
  printf '%s\n' "Declare what the runner owes each one in $MANIFEST." >&2
  exit 1
fi

stale=$(comm -13 <(printf '%s\n' "$jobs") <(printf '%s\n' "$declared") || true)
if [ -n "$stale" ]; then
  printf 'CI_CONTRACT_VIOLATION: %s declares job(s) the workflow no longer has:\n' "$MANIFEST" >&2
  printf '  %s\n' $stale >&2
  exit 1
fi

printf '✓ CI runner contract: %s job(s), push+pull_request triggers, all preflighted\n' \
  "$(printf '%s\n' "$jobs" | wc -l | tr -d ' ')"
