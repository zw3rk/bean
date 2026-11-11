#!/usr/bin/env bash
# Verify every Java/Kotlin source file carries the Apache-2.0 header (rule 14), and that no tracked
# file's header still names the previous copyright holder or its e-mail domain.
#
# The holder check reads the first 20 lines of every tracked text file (where a header lives) and
# fails on the previous holder's name or an address at its e-mail domain (patterns below). It does
# not look further down: a quoted upstream notice in a document body (the vendored ouroboros README)
# is third-party attribution, not this repository's header. The successor pair is
# `zw3rk pte. ltd.` / `Moritz Angermann <moritz@zw3rk.com>` (NOTICE, config/license-header.txt).
set -euo pipefail

fail=0
while IFS= read -r f; do
  if ! head -n 5 "$f" | grep -q "Licensed under the Apache License"; then
    echo "✗ missing Apache-2.0 header: $f"
    fail=1
  fi
done < <(git ls-files '*.java' '*.kt' '*.kts')

# Built from parts so this script's own text never matches what it searches for.
old_holder='Input Output'' Group'
old_mail='@iohk''[.]io'
# git grep finds the candidate files fast (text only, -I); awk then confirms the hit is in the
# first 20 lines, where a header lives.
hits=$( (git grep -I -l -z -E "$old_holder|$old_mail" || true) \
  | xargs -0 -r env LC_ALL=C awk -v a="$old_holder" -v b="$old_mail" \
    'FNR > 20 { nextfile } $0 ~ a || $0 ~ b { print FILENAME; nextfile }')
if [ -n "$hits" ]; then
  while IFS= read -r f; do
    echo "✗ header names the previous copyright holder or e-mail: $f"
  done <<<"$hits"
  fail=1
fi

if [ "$fail" -eq 0 ]; then
  echo "✓ Apache-2.0 headers present on all Java/Kotlin sources; no header names the previous holder"
fi
exit "$fail"
