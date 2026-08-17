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
set -euo pipefail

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
    }
    END {
      printf "%d %d %d %d %d %d\n", tests, skipped, failures, errors, suites, bad
      for (i = 1; i <= bad; i++) {
        print offender[i]
      }
    }
  '
)

set -- $(printf '%s\n' "$out" | head -1)
tests=$1
skipped=$2
failures=$3
errors=$4
suites=$5
bad=$6
offenders=$(printf '%s\n' "$out" | tail -n +2)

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

if [ "$tests" -eq 0 ]; then
  printf '%s\n' \
    'NO_TESTS_EXECUTED — the JUnit XML reports zero tests. A green here is not evidence.' >&2
  exit 1
fi

if [ "$failures" -gt 0 ] || [ "$errors" -gt 0 ]; then
  printf '%s\n' 'TEST_FAILURES_PRESENT' >&2
  exit 1
fi
