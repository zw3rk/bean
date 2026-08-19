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
# The JUnit test-evidence gate behind `make test-report` (BEAN-ADR-20260817-24).
#
# Its whole purpose is to make a green MEAN something, so it must fail closed on
# every input it cannot vouch for. The version this replaces did the opposite in
# three ways, each verified against the recipe as it stood at 85340483d:
#
#   * It scraped the counts with a fixed-order grep,
#     'tests="N" skipped="N" failures="N" errors="N"'. On input whose attributes
#     are in any other order the grep matches nothing, awk's END block still
#     prints "0 0 0 0", and the target reports "failures=0 errors=0" and exits 0
#     for a file that declares 7 failures and 3 errors. Losing the ability to
#     read the evidence was reported as the evidence being clean.
#   * It never asserted tests > 0. A well-formed suite with tests="0" — nothing
#     executed at all — passed.
#   * Its `find .` swept `.claude/worktrees/*/build/`, so another agent's stale
#     results counted as this run's proof (and `check` deleted them).
#
# So: the parse is attribute-order independent and any testsuite element missing
# one of the four counts is a hard failure; tests must be positive; and `.claude`
# is pruned. Written for the oldest shell that will run it — macOS /bin/bash is
# 3.2.57, with no mapfile/readarray and no associative arrays.
#
# Usage: junit-evidence-check.sh [root ...]      (default root: .)
#
# Sourcing with JUNIT_EVIDENCE_LIB_ONLY=1 defines the helpers and returns without
# scanning, so the self-test can drive sum_batches directly. The ARG_MAX split it
# guards cannot be forced from outside (xargs decides), and a fixture large enough
# to trip it on one machine proves nothing on another while costing thousands of
# files on every policy-check — so the aggregation is tested at this seam instead.
# Same idiom as the ops supervisor's LEIOS_SUPERVISOR_LIB_ONLY.
set -euo pipefail

# Aggregate every batch's TOTALS line into one. xargs splits the file list at ARG_MAX and runs the
# scanner once per batch, so there is one END block PER INVOCATION; reading only the first silently
# dropped every later batch, including its failures and its unparseable suites. Emits the seven
# fields the caller reads positionally, the last being how many batches were seen — zero means the
# scanner never ran at all, which is itself a failure rather than a clean zero.
sum_batches() {
  printf '%s\n' "$1" | awk '
    $1 == "TOTALS" { t += $2; s += $3; f += $4; e += $5; su += $6; b += $7; seen++ }
    END { printf "%d %d %d %d %d %d %d\n", t, s, f, e, su, b, seen }
  '
}

if [ "${JUNIT_EVIDENCE_LIB_ONLY:-0}" = "1" ]; then
  return 0 2>/dev/null || exit 0
fi

if [ "$#" -eq 0 ]; then
  set -- .
fi

files=$(
  find "$@" -name .claude -prune -o \
    -path '*/build/test-results/*' -name 'TEST-*.xml' -print 2>/dev/null | sort
)

if [ -z "$files" ]; then
  printf '%s\n' 'NO_TESTS_EXECUTED — zero JUnit XML files. A green here is not evidence.' >&2
  exit 1
fi

classes=$(printf '%s\n' "$files" | wc -l | tr -d ' ')

# RS='>' makes every record end at a tag close, so a start tag arrives whole even
# if its attributes are wrapped across lines. A record is a testsuite start tag
# only when '<testsuite' is the first non-blank thing in it: that is what keeps a
# literal '<testsuite' inside captured stdout (CDATA) from being counted.
out=$(
  printf '%s\n' "$files" | tr '\n' '\0' | xargs -0 awk -v RS='>' '
    function sattr(rec, name,   re, m) {
      # The string-valued twin of attr(): testsuite@name is not numeric, and skip attribution needs
      # to say WHICH suite skipped, not just how many did (BEAN-AR-20260818-38/-40).
      re = "[ \t\r\n]" name "[ \t\r\n]*=[ \t\r\n]*\"[^\"]*\""
      if (match(rec, re) == 0) {
        return ""
      }
      m = substr(rec, RSTART, RLENGTH)
      sub(/^[^"]*"/, "", m)
      sub(/"$/, "", m)
      return m
    }
    function attr(rec, name,   re, m) {
      re = "[ \t\r\n]" name "[ \t\r\n]*=[ \t\r\n]*\"[0-9]+\""
      if (match(rec, re) == 0) {
        return ""
      }
      m = substr(rec, RSTART, RLENGTH)
      sub(/^[^"]*"/, "", m)
      sub(/"$/, "", m)
      return m
    }
    /^[ \t\r\n]*<testsuite[ \t\r\n]/ {
      suites++
      t = attr($0, "tests")
      s = attr($0, "skipped")
      f = attr($0, "failures")
      e = attr($0, "errors")
      if (t == "" || s == "" || f == "" || e == "") {
        bad++
        offender[bad] = FILENAME
        next
      }
      tests += t
      skipped += s
      failures += f
      errors += e
      if (s + 0 > 0) {
        printf "SKIPSUITE %s\n", sattr($0, "name")
      }
    }
    END {
      # Tagged, not positional: xargs splits the file list at ARG_MAX and runs awk once per batch,
      # so there is one END block PER INVOCATION. Reading only the first (head -1) silently dropped
      # every later batch — including its failures and its unparseable suites — which is exactly the
      # "a green that means nothing" defect this gate exists to prevent, reintroduced in the gate
      # itself. bean runs ~7000 tests across ~1000 result files, so whether the split happens today
      # depends on path lengths, which is not a property to rely on.
      printf "TOTALS %d %d %d %d %d %d\n", tests, skipped, failures, errors, suites, bad
      for (i = 1; i <= bad; i++) {
        printf "OFFENDER %s\n", offender[i]
      }
    }
  '
)

set -- $(sum_batches "$out")
tests=$1
skipped=$2
failures=$3
errors=$4
suites=$5
bad=$6
batches=$7
offenders=$(printf '%s\n' "$out" | sed -n 's/^OFFENDER //p')
skipsuites=$(printf '%s\n' "$out" | sed -n 's/^SKIPSUITE //p' | sort -u)

if [ "$batches" -eq 0 ]; then
  printf '%s\n' \
    'JUNIT_EVIDENCE_UNREADABLE — the XML scan produced no totals at all, so nothing was proved.' >&2
  exit 1
fi

printf 'EXECUTED  classes=%s suites=%s tests=%s skipped=%s failures=%s errors=%s\n' \
  "$classes" "$suites" "$tests" "$skipped" "$failures" "$errors"

if [ "$bad" -gt 0 ]; then
  printf '%s\n' \
    "JUNIT_XML_UNPARSEABLE — $bad testsuite element(s) lack tests/skipped/failures/errors." \
    'The counts above are therefore incomplete and prove nothing. Offending file(s):' >&2
  printf '%s\n' "$offenders" | sort -u >&2
  exit 1
fi

if [ "$suites" -eq 0 ]; then
  printf '%s\n' \
    'NO_TESTSUITES_IN_JUNIT_XML — files were found but none holds a testsuite element.' >&2
  exit 1
fi

# BEAN-AR-20260818-38 / -40: a SKIP is not a pass, and an unattributed skip is indistinguishable from
# a test that quietly stopped running. Two of this repository's most consensus-critical suites are
# environment-gated — the sigma-7 stake-distribution regressions want -Dbean.evidence.dir, and the
# deployed-cost-model cross-check wants a local snapshot — so they skip silently wherever those are
# absent, which includes CI. The counts said "37 skipped" and nothing said which, or whether that
# was the same 37 as yesterday.
#
# A numeric ceiling would be the obvious control and the wrong one: the count legitimately varies
# with the environment (PluC binary present or not, snapshots present or not), so it would fire for
# reasons that have nothing to do with test integrity and would be silenced. Instead every suite
# that skips must be DECLARED, with its reason — the same both-ways manifest discipline the
# node-diagnostics and crypto-sodium boundaries use. A newly-skipping suite fails the gate; a
# declared suite that stops skipping is reported so the manifest can be pruned.
SKIP_MANIFEST=${JUNIT_SKIP_MANIFEST:-config/architecture/junit-permitted-skips.txt}
if [ -n "$skipsuites" ]; then
  if [ ! -f "$SKIP_MANIFEST" ]; then
    printf '%s\n' \
      "JUNIT_SKIP_MANIFEST_MISSING — suites skipped but $SKIP_MANIFEST does not exist," \
      'so nothing vouches for them. Skipping suites:' >&2
    printf '  %s\n' $skipsuites >&2
    exit 1
  fi
  declared=$(sed -e 's/#.*$//' -e '/^[[:space:]]*$/d' -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' \
    "$SKIP_MANIFEST" | sort -u)
  undeclared=$(comm -23 <(printf '%s\n' "$skipsuites") <(printf '%s\n' "$declared") || true)
  if [ -n "$undeclared" ]; then
    printf '%s\n' \
      'UNDECLARED_TEST_SKIPS — these suites skipped tests and are not in the manifest:' >&2
    printf '  %s\n' $undeclared >&2
    printf '%s\n' \
      "Declare them in $SKIP_MANIFEST with the reason, or make them run. A skip that nobody" \
      'declared is how a suite stops running without anyone noticing.' >&2
    exit 1
  fi
  # The stale note only makes sense for a scan that covered every suite. `make integration-check`
  # scans the integrationTest result directories alone, where every unit-suite entry in the manifest
  # trivially "did not skip" — printing 19 spurious prune candidates each run, which is how a
  # reader learns to skim past the gate's output and eventually prunes a real one. Informational
  # either way: this note has never failed the gate, so silencing it weakens nothing.
  # BEAN-AR2-30.
  if [ "${JUNIT_REPORT_STALE_SKIPS:-1}" = "1" ]; then
    stale=$(comm -13 <(printf '%s\n' "$skipsuites") <(printf '%s\n' "$declared") || true)
    if [ -n "$stale" ]; then
      printf 'note: declared-skip entries that did not skip this run (prune when durable):\n'
      printf '  %s\n' $stale
    fi
  fi
fi

if [ "$tests" -eq 0 ]; then
  printf '%s\n' \
    'NO_TESTS_EXECUTED — the JUnit XML reports zero tests. A green here is not evidence.' >&2
  exit 1
fi

if [ "$failures" -gt 0 ] || [ "$errors" -gt 0 ]; then
  printf '%s\n' 'TEST_FAILURES_PRESENT' >&2
  exit 1
fi
