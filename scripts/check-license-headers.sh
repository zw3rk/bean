#!/usr/bin/env bash
# Verify every Java source file carries the Apache-2.0 header (rule 14).
set -euo pipefail

fail=0
while IFS= read -r f; do
  if ! head -n 5 "$f" | grep -q "Licensed under the Apache License"; then
    echo "✗ missing Apache-2.0 header: $f"
    fail=1
  fi
done < <(git ls-files '*.java')

if [ "$fail" -eq 0 ]; then
  echo "✓ Apache-2.0 headers present on all Java sources"
fi
exit "$fail"
