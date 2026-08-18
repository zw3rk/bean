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
# Hermetic positive/negative fixtures for the JUnit test-evidence gate.
#
# A gate that fails open is worse than no gate, because it is READ as proof. The
# only way to know this one does not is to hand it input it must reject and check
# that it does. Every negative below is an input the pre-fix `make test-report`
# recipe accepted with exit 0 (BEAN-ADR-20260817-24). Wired into `test-report`
# itself, so the gate re-proves itself every time it is used to judge a run.
set -euo pipefail

GATE="$(cd "$(dirname "$0")" && pwd)/junit-evidence-check.sh"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/junit-evidence-check-test.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

failures=0

# The pre-existing fixtures below carry incidental skips on synthetic suites; they exist to test
# counting and failure detection, not skip attribution. Declare them once so those cases keep
# testing what they test — the two skip-attribution fixtures at the end override this deliberately.
FIXTURE_SKIPS="$WORK/fixture-skips.txt"
printf '%s\n' 'a.B' >"$FIXTURE_SKIPS"
export JUNIT_SKIP_MANIFEST="$FIXTURE_SKIPS"

# Write $2.. as an XML file at $WORK/$1, creating its result directory.
fixture() {
  path="$WORK/$1"
  shift
  mkdir -p "$(dirname "$path")"
  printf '%s\n' "$@" >"$path"
}

# expect <REJECT|ACCEPT> <label> <root>
expect() {
  want=$1
  label=$2
  root=$3
  if out=$("$GATE" "$WORK/$root" 2>&1); then
    got=ACCEPT
  else
    got=REJECT
  fi
  if [ "$got" = "$want" ]; then
    printf 'ok    %-52s %s\n' "$label" "$got"
  else
    printf 'FAIL  %-52s want=%s got=%s\n' "$label" "$want" "$got"
    printf '%s\n' "$out" | sed 's/^/        | /'
    failures=$((failures + 1))
  fi
}

# -- negative: attributes in a different order ------------------------------------------------
# The pre-fix recipe's fixed-order grep matched nothing here, awk's END block still
# printed "0 0 0 0", and the target announced "failures=0 errors=0" and exited 0 —
# for a file that declares 7 failures and 3 errors.
fixture reordered/m/build/test-results/test/TEST-A.xml \
  '<?xml version="1.0" encoding="UTF-8"?>' \
  '<testsuite name="a.B" failures="7" tests="4" errors="3" skipped="0" time="0.1">' \
  '  <testcase name="t()" classname="a.B"/>' \
  '</testsuite>'
expect REJECT 'attributes reordered' reordered

# -- positive: the same counts wrapped across lines --------------------------------------------
# The other half of the parse fix: reformatting must be READ, not merely survived. The
# pre-fix recipe took this for "0 tests, 0 failures" and exited 0.
fixture reformatted/m/build/test-results/test/TEST-A.xml \
  '<testsuite' \
  '    name="a.B"' \
  '    tests="4"' \
  '    skipped="0"' \
  '    failures="0"' \
  '    errors="0">' \
  '</testsuite>'
expect ACCEPT 'attributes wrapped across lines, all four present' reformatted

# -- negative: an attribute genuinely missing --------------------------------------------------
fixture missingattr/m/build/test-results/test/TEST-A.xml \
  '<testsuite name="a.B" tests="4" failures="0" errors="0">' \
  '</testsuite>'
expect REJECT 'a count attribute missing entirely' missingattr

# -- negative: well formed, but nothing ran ----------------------------------------------------
fixture zerotests/m/build/test-results/test/TEST-A.xml \
  '<testsuite name="a.B" tests="0" skipped="0" failures="0" errors="0">' \
  '</testsuite>'
expect REJECT 'tests="0" — a green proving nothing executed' zerotests

# -- negative: no XML at all -------------------------------------------------------------------
mkdir -p "$WORK/empty/m/build/test-results/test"
expect REJECT 'no JUnit XML anywhere' empty

# -- negative: only another agent's stale worktree results -------------------------------------
# `.claude/worktrees/*/build/` is not this run's evidence and is not ours to delete.
fixture 'stale/.claude/worktrees/agent-x/build/test-results/test/TEST-A.xml' \
  '<testsuite name="a.Stale" tests="999" skipped="0" failures="0" errors="0">' \
  '</testsuite>'
expect REJECT 'only stale .claude/worktrees results' stale

# -- negative: a real failure --------------------------------------------------------------------
fixture failing/m/build/test-results/test/TEST-A.xml \
  '<testsuite name="a.B" tests="4" skipped="0" failures="1" errors="0">' \
  '</testsuite>'
expect REJECT 'failures="1"' failing

fixture erroring/m/build/test-results/test/TEST-A.xml \
  '<testsuite name="a.B" tests="4" skipped="0" failures="0" errors="2">' \
  '</testsuite>'
expect REJECT 'errors="2"' erroring

# -- negative: a testsuite named in captured stdout must not be mistaken for evidence ----------
fixture cdata/m/build/test-results/test/TEST-A.xml \
  '<testsuite name="a.B" tests="0" skipped="0" failures="0" errors="0">' \
  '  <system-out><![CDATA[printed <testsuite tests="500" skipped="0" failures="0" errors="0">]]>' \
  '  </system-out>' \
  '</testsuite>'
expect REJECT 'a <testsuite in captured stdout is not a count' cdata

# -- positive: a healthy run -------------------------------------------------------------------
fixture good/m/build/test-results/test/TEST-A.xml \
  '<?xml version="1.0" encoding="UTF-8"?>' \
  '<testsuite name="a.B" tests="7" skipped="1" failures="0" errors="0" time="0.5">' \
  '  <testcase name="t()" classname="a.B"/>' \
  '</testsuite>'
fixture good/n/build/test-results/test/TEST-C.xml \
  '<testsuite name="c.D" tests="5" skipped="0" failures="0" errors="0">' \
  '</testsuite>'
expect ACCEPT 'two healthy suites' good

# ...and it reports what it counted, summed across both files.
counted=$("$GATE" "$WORK/good")
case "$counted" in
*'classes=2 suites=2 tests=12 skipped=1 failures=0 errors=0'*)
  printf 'ok    %-52s %s\n' 'counts are summed and reported' 'ACCEPT'
  ;;
*)
  printf 'FAIL  %-52s %s\n' 'counts are summed and reported' "$counted"
  failures=$((failures + 1))
  ;;
esac

# --- the multi-batch aggregation (BEAN-ADR-20260817-24's own fail-open) --------------------
#
# xargs splits the file list at ARG_MAX and runs the scanner once per batch, so the scan emits one
# TOTALS line PER INVOCATION. Reading only the first reported a clean green while a later batch was
# failing — the very "green that means nothing" this gate exists to prevent, reintroduced in the gate.
#
# This is tested at the sum_batches seam rather than with a big fixture on purpose: xargs decides
# when to split, so a fixture cannot force it portably (a file set that trips ARG_MAX on one machine
# proves nothing on another), and one large enough to try would add thousands of files to every
# policy-check run. Driving the aggregation directly is both cheaper and actually discriminating.
JUNIT_EVIDENCE_LIB_ONLY=1 . "$GATE"

check_sum() {
  what=$1
  expected=$2
  actual=$(sum_batches "$3")
  if [ "$actual" = "$expected" ]; then
    printf 'ok    %-52s %s\n' "$what" 'SUM'
  else
    printf 'FAIL  %-52s expected [%s] got [%s]\n' "$what" "$expected" "$actual"
    failures=$((failures + 1))
  fi
}

# One batch: passthrough.
check_sum 'a single batch sums to itself' '12 1 0 0 2 0 1' 'TOTALS 12 1 0 0 2 0'

# Two batches, the failure in the SECOND. A first-line-only reader yields "10 0 0 0 1 0" and a green.
check_sum 'a failure in a later batch is counted' '11 0 3 1 2 0 2' \
  'TOTALS 10 0 0 0 1 0
TOTALS 1 0 3 1 1 0'

# Unparseable suites must accumulate too, with their offender lines interleaved.
check_sum 'unparseable suites accumulate across batches' '4 0 0 0 4 2 2' \
  'TOTALS 2 0 0 0 2 1
OFFENDER /a/TEST-one.xml
TOTALS 2 0 0 0 2 1
OFFENDER /b/TEST-two.xml'

# No TOTALS at all means the scanner never ran — a hard failure, not a clean zero.
check_sum 'no batches at all is reported as zero batches' '0 0 0 0 0 0 0' ''

# BEAN-AR-20260818-38/-40: a skip must be DECLARED. These two fixtures are the ratchet — without
# them the manifest could be emptied and the gate would go quiet again, which is the failure mode
# the manifest exists to prevent.
work="$WORK/skipfix"
mkdir -p "$work/m/build/test-results/test"
cat >"$work/m/build/test-results/test/TEST-x.Skipper.xml" <<'XML'
<testsuite name="x.Skipper" tests="3" skipped="1" failures="0" errors="0"></testsuite>
XML

printf '%s\n' 'x.Skipper' >"$work/declared.txt"
if (cd "$work" && JUNIT_SKIP_MANIFEST="$work/declared.txt" "$GATE" >/dev/null 2>&1); then
  printf '  ✓ %s\n' 'a DECLARED skipping suite passes'
else
  printf '  ✗ %s\n' 'a declared skipping suite should pass' >&2; failures=$((failures + 1))
fi

: >"$work/empty.txt"
if (cd "$work" && JUNIT_SKIP_MANIFEST="$work/empty.txt" "$GATE" >/dev/null 2>&1); then
  printf '  ✗ %s\n' 'an UNDECLARED skipping suite must be rejected' >&2; failures=$((failures + 1))
else
  printf '  ✓ %s\n' 'an undeclared skipping suite is rejected'
fi

if [ "$failures" -ne 0 ]; then
  printf '%s\n' "JUNIT_EVIDENCE_GATE_SELFTEST_FAILED ($failures case(s))" >&2
  exit 1
fi
printf '%s\n' 'JUNIT_EVIDENCE_GATE_SELFTEST_OK'

