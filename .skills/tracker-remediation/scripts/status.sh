#!/bin/sh
# status.sh — one line per remediation goal: stem | status | rounds | entries
set -eu
root=$(git rev-parse --show-toplevel)
dir="$root/goals/remediation"

printf '%-42s %-11s %s %s\n' GOAL STATUS REWORK ENTRIES
for goal in "$dir"/R*.goal; do
  [ -f "$goal" ] || continue
  stem=$(basename "$goal" .goal)
  status=$(sed -n 's/^- \*\*Status:\*\* //p' "$goal" | head -1)
  rounds=$(sed -n 's/^- \*\*Rework rounds:\*\* //p' "$goal" | head -1)
  # Entries are backtick-quoted verbatim tracker lines (table rows or checkboxes)
  # between "## Entries" and "## BLOCKED".
  entries=$(sed -n '/^## Entries/,/^## BLOCKED/p' "$goal" | grep -c '^- `' || true)
  printf '%-42s %-11s %s %s\n' "$stem" "${status:-?}" "${rounds:-0}" "$entries"
done
