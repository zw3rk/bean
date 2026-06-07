#!/usr/bin/env bash
# Verify no commit in history carries an attribution/co-author/tool trailer
# (rule 13). Belt-and-braces over the commit-msg hook (which only guards new
# commits made locally with hooks installed).
set -euo pipefail

pattern='^(Co-authored-by|Signed-off-by)[[:space:]]*:|Generated[[:space:]]+(with|by)|Co-authored|🤖'
fail=0

while IFS= read -r sha; do
  if git log -1 --format='%B' "$sha" | grep -qiE "$pattern"; then
    echo "✗ banned trailer in $sha — $(git log -1 --format='%s' "$sha")"
    fail=1
  fi
done < <(git rev-list HEAD 2>/dev/null || true)

if [ "$fail" -eq 0 ]; then
  echo "✓ no attribution trailers in commit history"
fi
exit "$fail"
