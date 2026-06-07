#!/usr/bin/env bash
# Regenerate the living-documentation index (rule 2): list every lode/ document
# with its top-level heading, written between markers in lode/README.md.
set -euo pipefail

readme="lode/README.md"
begin="<!-- INDEX:BEGIN -->"
end="<!-- INDEX:END -->"
tmp="$(mktemp)"

{
  echo "$begin"
  echo
  while IFS= read -r md; do
    [ "$md" = "$readme" ] && continue
    title="$(grep -m1 '^# ' "$md" | sed 's/^# //')"
    printf -- '- [%s](%s) — %s\n' "${md#lode/}" "${md#lode/}" "${title:-untitled}"
  done < <(git ls-files 'lode/**/*.md' 'lode/*.md' | sort)
  echo
  echo "$end"
} > "$tmp"

if grep -q "$begin" "$readme" 2>/dev/null; then
  # Replace the existing block in-place.
  awk -v b="$begin" -v e="$end" -v f="$tmp" '
    $0==b{system("cat " f); skip=1; next}
    $0==e{skip=0; next}
    !skip{print}
  ' "$readme" > "$readme.new" && mv "$readme.new" "$readme"
else
  printf '\n%s\n' "$(cat "$tmp")" >> "$readme"
fi
rm -f "$tmp"
echo "✓ lode index refreshed in $readme"
