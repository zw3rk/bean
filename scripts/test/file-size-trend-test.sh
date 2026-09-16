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
# Fixtures for the AR4 L-20 file-size trend gate.
#
# The gate warns and exits 0 by design, which makes its exit status almost useless as a signal — so
# these fixtures assert on what it SAYS. A trend instrument that reports "nothing grew" while a file
# grew 400 lines is worse than none, and that is the case worth pinning down.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GATE="$ROOT/scripts/check-file-size-trend.sh"
WORK=$(mktemp -d "${TMPDIR:-/tmp}/bean-file-size-trend-test.XXXXXX")
trap 'rm -rf "$WORK"' EXIT

failures=0

# A git work tree with two oversized main sources and a baseline that matches them.
base() {
  local repo="$WORK/$1" big=${2:-120} other=${3:-110}
  rm -rf "$repo"
  mkdir -p "$repo/config/architecture" "$repo/m/src/main/java/x"
  seq "$big" >"$repo/m/src/main/java/x/Big.java"
  seq "$other" >"$repo/m/src/main/java/x/Other.java"
  {
    printf '# fixture baseline\n'
    printf 'lines\tpath\n'
    printf '%s\tm/src/main/java/x/Big.java\n' 120
    printf '%s\tm/src/main/java/x/Other.java\n' 110
  } >"$repo/config/architecture/file-size-baseline.tsv"
  git -C "$repo" init -q
  git -C "$repo" add -A
  printf '%s' "$repo"
}

# check DESCRIPTION REPO WANT_EXIT NEEDLE...
check() {
  local what=$1 repo=$2 want=$3
  shift 3
  local got=0
  (cd "$repo" && "$GATE" --threshold 100 .) >"$WORK/out" 2>&1 || got=$?
  if [[ "$got" != "$want" ]]; then
    printf 'FAIL  %-56s wanted exit %s got %s\n' "$what" "$want" "$got"
    sed 's/^/        /' "$WORK/out"
    failures=$((failures + 1))
    return
  fi
  local needle
  for needle in "$@"; do
    if ! grep -Fq "$needle" "$WORK/out"; then
      printf 'FAIL  %-56s never said %q\n' "$what" "$needle"
      sed 's/^/        /' "$WORK/out"
      failures=$((failures + 1))
      return
    fi
  done
  printf 'ok    %-56s exit %s\n' "$what" "$got"
}

check 'a tree matching its baseline reports no growth' \
  "$(base steady)" 0 '✓ no oversized main source grew'

repo=$(base grown 175)
check 'a file that grew is named, with its delta' "$repo" 0 \
  'GREW    175    +55  m/src/main/java/x/Big.java' \
  'AR4 L-20 is due'

repo=$(base newcomer)
seq 140 >"$repo/m/src/main/java/x/Fresh.java"
git -C "$repo" add -A
check 'a file that crosses the threshold is reported as NEW' "$repo" 0 \
  'NEW     140  m/src/main/java/x/Fresh.java' \
  '1 new over threshold'

repo=$(base shrunk 95)
check 'a file that dropped below the threshold is reported as gone' "$repo" 0 \
  'gone    120         m/src/main/java/x/Big.java' \
  '✓ no oversized main source grew'

repo=$(base strict 175)
got=0
(cd "$repo" && BEAN_FILE_SIZE_TREND_STRICT=1 "$GATE" --threshold 100 .) >"$WORK/out" 2>&1 || got=$?
if [[ "$got" == "1" ]]; then
  printf 'ok    %-56s exit 1\n' 'BEAN_FILE_SIZE_TREND_STRICT=1 turns growth into a failure'
else
  printf 'FAIL  %-56s wanted exit 1 got %s\n' 'strict mode fails on growth' "$got"
  sed 's/^/        /' "$WORK/out"
  failures=$((failures + 1))
fi

repo=$(base nobaseline)
rm "$repo/config/architecture/file-size-baseline.tsv"
check 'a missing baseline is an error, not a silent pass' "$repo" 1 'missing baseline'

repo=$(base nosources)
rm -rf "$repo/m"
git -C "$repo" add -A
check 'a tree with no main sources refuses to report a clean trend' "$repo" 1 \
  'no tracked main sources'

repo=$(base badheader)
sed 's/^lines	path$/count	file/' "$repo/config/architecture/file-size-baseline.tsv" >"$repo/next"
mv "$repo/next" "$repo/config/architecture/file-size-baseline.tsv"
check 'a baseline with the wrong header is rejected' "$repo" 1 'unexpected header'

# --seed must reproduce exactly what the checker then reads back as clean.
repo=$(base reseed 175)
(cd "$repo" && "$GATE" --threshold 100 --seed .) >"$WORK/out" 2>&1 \
  || { printf 'FAIL  --seed failed\n'; failures=$((failures + 1)); }
check 're-seeding makes the very next run clean' "$repo" 0 '✓ no oversized main source grew'
if grep -Fq '# fixture baseline' "$repo/config/architecture/file-size-baseline.tsv"; then
  printf 'ok    %-56s kept\n' '--seed preserves the explanatory header block'
else
  printf 'FAIL  %-56s lost the header comments\n' '--seed preserves the header block'
  failures=$((failures + 1))
fi

# The real repository's own baseline must parse, and must still describe the tracked tree. Run at
# the gate's own default threshold, not the fixtures' 100.
got=0
"$GATE" "$ROOT" >"$WORK/out" 2>&1 || got=$?
if [[ "$got" == "0" ]] && grep -Fq 'file-size trend (threshold 1500)' "$WORK/out"; then
  printf 'ok    %-56s exit 0\n' "this repository's baseline parses and measures"
else
  printf 'FAIL  %-56s exit %s\n' "this repository's baseline parses and measures" "$got"
  sed 's/^/        /' "$WORK/out"
  failures=$((failures + 1))
fi

printf -- '----\n'
if ((failures > 0)); then
  printf '✗ %d file-size-trend fixture(s) failed\n' "$failures" >&2
  exit 1
fi
printf '✓ file-size trend gate: growth, newcomers, and a stale baseline are all reported\n'
