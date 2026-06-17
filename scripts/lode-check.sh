#!/usr/bin/env bash
# Verify living-documentation integrity (rule 2): relative markdown links
# resolve, ADR files are numbered without gaps, and every non-reserved doc
# is OKF v0.1 conformant (ADR-0019). Warn-only on links; OKF is a hard gate.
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
done < <(git ls-files 'lode/decisions/*.md' | grep -vE '/(index|log)\.md$' | sort)

# OKF v0.1 conformance (ADR-0019): every non-reserved lode/ doc carries YAML
# frontmatter with a non-empty `type`. Reserved filenames (index.md, log.md)
# are exempt from the type requirement.
okf_fail=0
while IFS= read -r md; do
  case "$(basename "$md")" in index.md|log.md) continue ;; esac
  if [ "$(head -1 "$md")" != "---" ]; then
    echo "✗ OKF: missing frontmatter in $md"; okf_fail=$((okf_fail + 1)); continue
  fi
  # non-empty top-level `type` before the closing --- ?
  if ! awk '
        NR==1 { next }
        /^---[[:space:]]*$/ { exit 1 }
        /^type:[[:space:]]*[^[:space:]]/ { exit 0 }
      ' "$md"; then
    echo "✗ OKF: missing/empty type in $md"; okf_fail=$((okf_fail + 1))
  fi
done < <(git ls-files 'lode/**/*.md' 'lode/*.md')

if [ "$okf_fail" -gt 0 ]; then
  echo "✗ OKF conformance: $okf_fail document(s) without a 'type' (run 'make docs')"
  exit 1
fi

if [ "$broken" -eq 0 ]; then
  echo "✓ lode docs: links resolve, ADRs numbered, OKF-conformant"
else
  echo "✓ lode docs: ADRs numbered, OKF-conformant ($broken link warning(s))"
fi
