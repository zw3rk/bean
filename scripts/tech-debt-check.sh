#!/usr/bin/env bash
# Rule 7: every ~N commits, a deliberate tech-debt sweep is due. This compares
# the current commit count against the count recorded at the last sweep
# (.tech-debt-baseline). Exits non-zero when a sweep is due, so `make tech-debt-check`
# (blocking) and the committed pre-push hook (advisory — see scripts/hooks/pre-push,
# installed via `make install-hooks`) both surface it. There is no `verify-rules` target in
# this repository; earlier revisions of this comment referenced one that was never wired here.
set -euo pipefail

threshold="${1:-50}"
baseline_file=".tech-debt-baseline"

total="$(git rev-list --count HEAD 2>/dev/null || echo 0)"
baseline="$(cat "$baseline_file" 2>/dev/null || echo 0)"
since=$((total - baseline))

if [ "$since" -ge "$threshold" ]; then
  printf '🧹 tech-debt sweep DUE: %d commits since last sweep (threshold %d).\n' "$since" "$threshold" >&2
  printf '   Follow lode/runbooks/tech-debt-ritual.md, then record %d in %s.\n' "$total" "$baseline_file" >&2
  exit 2
fi

printf '✓ tech-debt: %d/%d commits since last sweep\n' "$since" "$threshold"
