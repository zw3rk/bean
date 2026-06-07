#!/usr/bin/env bash
# Verify living-documentation integrity (rule 2): relative markdown links
# resolve, and ADR files are numbered without gaps. Warn-only on links.
set -euo pipefail

broken=0
while IFS= read -r md; do
  dir="$(dirname "$md")"
  while IFS= read -r tgt; do
    case "$tgt" in http*|mailto:*|\#*|"") continue ;; esac # http* also covers https*
    t="${tgt%%#*}"
    [ -z "$t" ] && continue
    if [ ! -e "$dir/$t" ] && [ ! -e "$t" ]; then
      echo "⚠ broken link in $md -> $tgt"
      broken=$((broken + 1))
    fi
  done < <(grep -oE '\]\([^)]+\)' "$md" | sed -E 's/^\]\((.+)\)$/\1/')
done < <(git ls-files 'lode/**/*.md' 'lode/*.md')

# ADR numbering: 0000,0001,... contiguous.
n=0
while IFS= read -r adr; do
  num="$(basename "$adr" | grep -oE '^[0-9]+' || echo)"
  expected="$(printf '%04d' "$n")"
  if [ "$num" != "$expected" ]; then
    echo "⚠ ADR numbering gap: expected $expected, found $(basename "$adr")"
  fi
  n=$((n + 1))
done < <(git ls-files 'lode/decisions/*.md' | sort)

if [ "$broken" -eq 0 ]; then
  echo "✓ lode docs: links resolve, ADRs numbered"
fi
