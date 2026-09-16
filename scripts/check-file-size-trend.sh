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
# AR4 L-20 — the file-size trigger the finding was deferred without.
#
# "Split the god-files" was recorded, deferred, and given no condition that would ever make it due
# again. In the interval FullNodeMain grew by about a quarter and nothing said so, because nothing
# was measuring. This is the measurement: every tracked main source at or above the threshold,
# diffed against config/architecture/file-size-baseline.tsv, so growth in an already-oversized file
# is visible as a number instead of being rediscovered in the next review.
#
# It WARNS and exits 0. The ~1000-line guidance is a target, not a boundary, and a half-finished
# split should not block a build. Set BEAN_FILE_SIZE_TREND_STRICT=1 to make growth fail — the
# escalation path, once the trend points the right way. A genuinely broken invocation (no baseline,
# no sources, git unusable) still exits non-zero: a trend gate that silently measures nothing is the
# same failure as no gate.
#
# Usage: scripts/check-file-size-trend.sh [--threshold N] [--seed] [REPOSITORY]
set -euo pipefail

THRESHOLD=1500
SEED=0
ROOT=
while (($#)); do
  case "$1" in
    --threshold)
      shift
      THRESHOLD=${1-}
      [[ "$THRESHOLD" =~ ^[1-9][0-9]*$ ]] || {
        printf '✗ --threshold wants a positive integer\n' >&2
        exit 2
      }
      ;;
    --seed) SEED=1 ;;
    -h|--help)
      printf 'usage: scripts/check-file-size-trend.sh [--threshold N] [--seed] [REPOSITORY]\n'
      exit 0
      ;;
    -*)
      printf '✗ unknown option: %s\n' "$1" >&2
      exit 2
      ;;
    *)
      [[ -z "$ROOT" ]] || {
        printf '✗ only one repository argument is allowed\n' >&2
        exit 2
      }
      ROOT=$1
      ;;
  esac
  shift
done
if [[ -n "$ROOT" ]]; then
  ROOT=$(cd "$ROOT" && pwd -P)
else
  ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
fi
cd "$ROOT"

BASELINE=config/architecture/file-size-baseline.tsv

die() {
  printf '✗ %s\n' "$1" >&2
  exit 1
}

# Tracked files only, and via git — a filesystem walk descends into the linked worktrees under
# .claude/worktrees/<branch>/ and would measure another agent's branch as if it were this one.
if ! sources=$(git ls-files '*/src/main/*.java'); then
  die "git ls-files failed — cannot enumerate main sources"
fi
[[ -n "$sources" ]] || die "no tracked main sources found; refusing to report a clean trend"

current=$(printf '%s\n' "$sources" | tr '\n' '\0' | xargs -0 wc -l \
  | awk -v t="$THRESHOLD" '$2 != "total" && $1 >= t {print $1"\t"$2}' | LC_ALL=C sort -t$'\t' -k2,2)

if ((SEED == 1)); then
  {
    sed -n '/^#/p' "$BASELINE" 2>/dev/null || true
    printf 'lines\tpath\n'
    printf '%s\n' "$current"
  } >"$BASELINE.next"
  mv "$BASELINE.next" "$BASELINE"
  printf '✓ re-seeded %s at threshold %s (%s files)\n' \
    "$BASELINE" "$THRESHOLD" "$(printf '%s\n' "$current" | grep -c . || true)"
  exit 0
fi

[[ -f "$BASELINE" ]] || die "missing baseline: $BASELINE (seed it with --seed)"

declare -A WAS=()
header_seen=0
line_number=0
while IFS= read -r line || [[ -n "$line" ]]; do
  ((line_number += 1))
  [[ "$line" == \#* ]] && continue
  [[ -n "$line" ]] || continue
  if ((header_seen == 0)); then
    [[ "$line" == $'lines\tpath' ]] || die "$BASELINE:$line_number: unexpected header: $line"
    header_seen=1
    continue
  fi
  IFS=$'\t' read -r lines path extra <<<"$line"
  [[ -z "${extra:-}" && -n "${path:-}" ]] \
    || die "$BASELINE:$line_number: expected 2 tab-separated fields"
  [[ "$lines" =~ ^[1-9][0-9]*$ ]] || die "$BASELINE:$line_number: invalid line count: $lines"
  WAS[$path]=$lines
done <"$BASELINE"
((header_seen == 1)) || die "$BASELINE: header row missing"

grew=0
grown_lines=0
new=0
shrank=0
retired=0
now_total=0
was_total=0

while IFS=$'\t' read -r lines path; do
  [[ -n "$path" ]] || continue
  now_total=$((now_total + lines))
  if [[ -z "${WAS[$path]:-}" ]]; then
    printf '⚠ NEW  %6d  %s\n' "$lines" "$path"
    new=$((new + 1))
    continue
  fi
  was=${WAS[$path]}
  was_total=$((was_total + was))
  delta=$((lines - was))
  if ((delta > 0)); then
    printf '⚠ GREW %6d  %+5d  %s\n' "$lines" "$delta" "$path"
    grew=$((grew + 1))
    grown_lines=$((grown_lines + delta))
  elif ((delta < 0)); then
    printf '  down %6d  %+5d  %s\n' "$lines" "$delta" "$path"
    shrank=$((shrank + 1))
  fi
  unset 'WAS[$path]'
done <<<"$current"

# Whatever is left in WAS was on the list and is not any more: deleted, renamed, or split below the
# threshold. Reported, because a baseline that still names it has stopped describing the tree.
for path in "${!WAS[@]}"; do
  printf '  gone %6s         %s (below %s or removed — re-seed)\n' "${WAS[$path]}" "$path" "$THRESHOLD"
  retired=$((retired + 1))
done

over=$(printf '%s\n' "$current" | grep -c . || true)
printf '%s\n' "----"
printf 'file-size trend (threshold %s): %s files over, %s lines total\n' \
  "$THRESHOLD" "$over" "$now_total"
printf '  %s grew (+%s lines), %s new over threshold, %s shrank, %s left the list\n' \
  "$grew" "$grown_lines" "$new" "$shrank" "$retired"

if ((grew == 0 && new == 0)); then
  printf '✓ no oversized main source grew since the baseline\n'
  exit 0
fi

printf '⚠ AR4 L-20 is due: split the files above, or re-seed deliberately in a tech-debt sweep\n'
printf '  (lode/runbooks/tech-debt-ritual.md, then scripts/check-file-size-trend.sh --seed)\n'
if [[ "${BEAN_FILE_SIZE_TREND_STRICT:-0}" == "1" ]]; then
  printf '✗ BEAN_FILE_SIZE_TREND_STRICT=1 — treating growth as a failure\n' >&2
  exit 1
fi
exit 0
