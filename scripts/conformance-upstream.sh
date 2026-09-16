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
# Run the UPLC conformance suite against the CURRENT upstream IntersectMBO/plutus corpus, and
# report how far the vendored copy has drifted from it.
#
# WHY THIS IS NOT PART OF `make check`. The corpus committed under plutus-uplc/conformance/ is the
# default oracle: `plutus-uplc/build.gradle.kts` points `pluc.conformance.dir` at it, so
# ConformanceTest already runs its 999 cases offline in every `make check`. That is the gate. This
# script is the DRIFT DETECTOR for the gate's own input — it clones upstream over the network, so it
# can never be a prerequisite of a target that must work in a hermetic or offline build. Run it by
# hand (or on a cadence) when you want to know whether the vendored oracle still matches upstream.
#
# Three things it does, in order:
#
#   1. fetch    scripts/fetch-plutus-conformance.sh into $DEST (shallow, blobless, sparse clone of
#               plutus-conformance/test-cases/uplc alone). NETWORK. Fails loudly and by name when it
#               cannot reach upstream — a drift detector that silently reports "no drift" because it
#               never fetched is worse than no drift detector.
#   2. drift    Compare the fetched corpus against the vendored one: upstream HEAD vs the commit
#               pinned in plutus-uplc/conformance/README.md, case counts, and the added / removed /
#               content-changed case files. This is the list to act on when re-vendoring.
#   3. run      `:plutus-uplc:test --tests …ConformanceTest` with `-Dpluc.conformance.dir` pointed at
#               the FETCHED corpus, so the evaluator is judged against current upstream rather than
#               against the snapshot we happen to have committed.
#
# Usage:
#   scripts/conformance-upstream.sh [options]
#
#   --no-fetch          Use the existing clone in $DEST as-is (no network).
#   --fetch-only        Fetch and report drift; do not run the suite.
#   --drift-only        Report drift against the existing clone; no network, no suite.
#   --fail-on-drift     Exit non-zero when the fetched corpus differs from the vendored one.
#   --verbose           List every drifted file, not the first 25 of each bucket.
#   --dest=<dir>        Where the upstream clone lives (default below).
#   --subset=<path>     Restrict the run to one corpus subdirectory, e.g. `builtin/semantics`.
#
# Environment: DEST, SUBSET, GRADLE — same meanings, so `make conformance-upstream SUBSET=example`
# can pass them straight through.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
# BEAN_VENDORED_CORPUS is a test seam (scripts/test/conformance-upstream-test.sh), the same shape
# as JUNIT_SKIP_MANIFEST / BEAN_CI_RUNNER_MANIFEST: the fixtures need two synthetic corpora to
# compare, and a drift reporter whose arithmetic nothing checks is decoration.
VENDORED=${BEAN_VENDORED_CORPUS:-$ROOT/plutus-uplc/conformance/uplc/evaluation}
README="$ROOT/plutus-uplc/conformance/README.md"
SUBPATH="plutus-conformance/test-cases/uplc"

DEST=${DEST:-$HOME/Projects/iohk/plutus-conformance}
SUBSET=${SUBSET:-}
GRADLE=${GRADLE:-nix develop -c gradle}

do_fetch=1
do_run=1
fail_on_drift=0
verbose=0

fail() {
  printf 'CONFORMANCE_UPSTREAM_UNAVAILABLE: %s\n' "$1" >&2
  exit 1
}

for arg in "$@"; do
  case "$arg" in
    --no-fetch)      do_fetch=0 ;;
    --fetch-only)    do_run=0 ;;
    --drift-only)    do_fetch=0; do_run=0 ;;
    --fail-on-drift) fail_on_drift=1 ;;
    --verbose)       verbose=1 ;;
    --dest=*)        DEST=${arg#--dest=} ;;
    --subset=*)      SUBSET=${arg#--subset=} ;;
    -h|--help)       sed -n '18,53p' "$0"; exit 0 ;;
    *)               printf 'unknown argument: %s (try --help)\n' "$arg" >&2; exit 2 ;;
  esac
done

[ -d "$VENDORED" ] \
  || fail "vendored corpus missing at $VENDORED — there is nothing to compare upstream against"

# ---------------------------------------------------------------- 1. fetch
if [ "$do_fetch" -eq 1 ]; then
  "$ROOT/scripts/fetch-plutus-conformance.sh" "$DEST" \
    || fail "scripts/fetch-plutus-conformance.sh could not clone or update $DEST.
  This step needs network access to https://github.com/IntersectMBO/plutus. It fails rather than
  falling back to the existing clone, because reporting last week's corpus as \"current upstream\"
  is the one answer this script must never give. Re-run with --no-fetch to deliberately use the
  clone already in $DEST."
fi

UPSTREAM="$DEST/$SUBPATH/evaluation"
[ -d "$UPSTREAM" ] \
  || fail "no upstream corpus at $UPSTREAM — run without --no-fetch/--drift-only to clone it"

# ---------------------------------------------------------------- 2. drift
# Corpus inventory, one `<sha256>  <relative path>` row per file. EVERY regular file, not just
# `*.uplc*`: upstream renames golden files (between 252301cb and today's master the budget goldens
# went from `<case>.uplc.budget.expected` to `<case>.budget.expected`, and `.flat` encodings
# appeared). A glob tuned to the names we vendor today would report such a rename as "nothing
# added" — which is precisely the drift that would silently disarm 999 budget assertions on the
# next re-vendor, because ConformanceTests looks the goldens up by name.
#
# `-exec … +` and not `| xargs`: with an empty corpus xargs would run shasum with no operands,
# which reads stdin and hangs; -exec runs zero times.
inventory() {
  ( cd "$1" && find . -type f -exec shasum -a 256 {} + | sed 's|  \./|  |' )
}

# The suffix histogram is the part a human reads. A wholesale upstream rename is 999 lines in the
# file list and one line here.
suffixes() {
  if [ -z "$1" ]; then return 0; fi
  printf '%s\n' "$1" | sed -e 's|.*/||' -e 's|^[^.]*\.||' | sort | uniq -c | sort -rn \
    | sed 's/^/      /'
}

vendored_inv=$(inventory "$VENDORED")
upstream_inv=$(inventory "$UPSTREAM")

names() { printf '%s\n' "$1" | sed 's/^[0-9a-f]*  //' | sort; }

added=$(comm -13 <(names "$vendored_inv") <(names "$upstream_inv") || true)
removed=$(comm -23 <(names "$vendored_inv") <(names "$upstream_inv") || true)
# Content drift: rows present in both inventories by NAME but not by (hash, name).
common=$(comm -12 <(names "$vendored_inv") <(names "$upstream_inv") || true)
changed=$(
  comm -12 <(printf '%s\n' "$common") \
    <(comm -13 <(printf '%s\n' "$vendored_inv" | sort) <(printf '%s\n' "$upstream_inv" | sort) \
        | sed 's/^[0-9a-f]*  //' | sort) || true
)

count() {
  if [ -z "$1" ]; then printf '0'; else printf '%s\n' "$1" | wc -l | tr -d ' '; fi
}

# shellcheck disable=SC2016 # The backticks are Markdown in the README line, not a subshell.
pinned=$(sed -n 's/^- Upstream commit: `\([0-9a-f]\{40\}\)`.*/\1/p' "$README" | sed -n '1p')
head_sha=$(git -C "$DEST" rev-parse HEAD 2>/dev/null || printf 'unknown')

vendored_cases=$(find "$VENDORED" -type f -name '*.uplc' | wc -l | tr -d ' ')
upstream_cases=$(find "$UPSTREAM" -type f -name '*.uplc' | wc -l | tr -d ' ')

printf '\n== upstream corpus drift ==\n'
printf 'vendored   %s (%s cases, README pins %s)\n' "$VENDORED" "$vendored_cases" "${pinned:-<unpinned>}"
printf 'upstream   %s (%s cases, HEAD %s)\n' "$UPSTREAM" "$upstream_cases" "$head_sha"

if [ "$pinned" != "$head_sha" ]; then
  printf 'note: README pins %s but the clone is at %s\n' "${pinned:-<unpinned>}" "$head_sha"
fi

printf 'DRIFT added=%s removed=%s changed=%s\n' \
  "$(count "$added")" "$(count "$removed")" "$(count "$changed")"

# Capped by default: 1195 file names scroll the histogram and the re-vendor instructions off the
# screen, and a list nobody reads is not evidence. --verbose prints every row.
LIST_CAP=25
show() {
  if [ -z "$2" ]; then return 0; fi
  n=$(count "$2")
  printf '  %s (%s):\n' "$1" "$n"
  suffixes "$2"
  if [ "$verbose" -eq 1 ] || [ "$n" -le "$LIST_CAP" ]; then
    printf '%s\n' "$2" | sed 's/^/    /'
  else
    # `sed -n 1,Np` and not `head -n N`: head closes the pipe at N, printf takes SIGPIPE, and
    # under `set -o pipefail` that 141 kills the whole report mid-sentence. sed drains its input.
    printf '%s\n' "$2" | sed -n "1,${LIST_CAP}p" | sed 's/^/    /'
    printf '    … and %s more (--verbose for the full list)\n' "$((n - LIST_CAP))"
  fi
}
show 'only upstream (re-vendor to gain)' "$added"
show 'only vendored (dropped upstream)' "$removed"
show 'content differs' "$changed"

drifted=0
if [ -n "$added$removed$changed" ]; then
  drifted=1
  printf '\nTo re-vendor: copy %s/ over %s/, then update the\n' "$UPSTREAM" "$VENDORED"
  printf 'upstream-commit line in %s to %s.\n' "${README#"$ROOT"/}" "$head_sha"
else
  printf 'the vendored corpus is byte-identical to upstream at %s\n' "$head_sha"
fi

# ---------------------------------------------------------------- 3. run
if [ "$do_run" -eq 1 ]; then
  printf '\n== ConformanceTest against upstream ==\n'
  # Say it before it happens. A `--tests`-filtered run makes Gradle rewrite the whole
  # plutus-uplc/build/test-results/test/ directory, so afterwards it holds ConformanceTest alone
  # and the JUnit evidence gate would count 17 tests where `make check` last counted thousands.
  # `make check` deletes and regenerates every TEST-*.xml, so it heals on the next run — but a bare
  # `make test-report` in between reads a corpus-run's leftovers as if they were the suite.
  printf 'note: this rewrites plutus-uplc/build/test-results/ — re-run "make check" before\n'
  printf '      trusting "make test-report" counts again.\n'
  # `--rerun` and not `--rerun-tasks`: the corpus path is a Test-task input, but the FILES under it
  # are not, so a re-fetch that only changes contents would otherwise be served from an up-to-date
  # task. `--rerun` forces exactly the requested task; `--rerun-tasks` would also rebuild every
  # dependency, which in a shared worktree is other people's build output.
  set -- --no-daemon :plutus-uplc:test \
    --tests 'com.zw3rk.bean.plutus.uplc.ConformanceTest' \
    --rerun --no-build-cache \
    "-Dpluc.conformance.dir=$UPSTREAM"
  if [ -n "$SUBSET" ]; then set -- "$@" "-Dpluc.conformance.subset=$SUBSET"; fi
  printf '+ %s %s\n' "$GRADLE" "$*"
  # shellcheck disable=SC2086
  $GRADLE "$@"
fi

if [ "$fail_on_drift" -eq 1 ] && [ "$drifted" -eq 1 ]; then
  printf '\nCONFORMANCE_UPSTREAM_DRIFT: the vendored corpus is not current upstream (--fail-on-drift)\n' >&2
  exit 1
fi
