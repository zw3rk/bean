#!/usr/bin/env bash
# Verify no commit in history carries an attribution/co-author/tool trailer
# (rule 13). Belt-and-braces over the commit-msg hook (which only guards new
# commits made locally with hooks installed).
set -euo pipefail

pattern='^(Co-authored-by|Signed-off-by)[[:space:]]*:|Generated[[:space:]]+(with|by)|Co-authored|🤖'
fail=0

# Captured into a variable (not fed straight into `while ... done < <(...)`) so a real `git
# rev-list` failure aborts here instead of silently handing the loop zero commits and reporting
# a false-clean pass — the same fail-open shape A-MED-03 found in check-native-access.sh.
if ! commits=$(git rev-list HEAD); then
  echo "✗ git rev-list failed while scanning commit history for banned trailers" >&2
  exit 1
fi

while IFS= read -r sha; do
  [ -n "$sha" ] || continue
  if git log -1 --format='%B' "$sha" | grep -qiE "$pattern"; then
    echo "✗ banned trailer in $sha — $(git log -1 --format='%s' "$sha")"
    fail=1
  fi
done <<<"$commits"

if [ "$fail" -eq 0 ]; then
  echo "✓ no attribution trailers in commit history"
fi
exit "$fail"
