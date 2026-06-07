#!/usr/bin/env bash
# Heuristic enforcement of rule 8: every production class should have at least
# one matching test (unit / property / integration / negative). Warn-only — it
# surfaces gaps without blocking, since TDD already writes tests first.
set -euo pipefail

missing=0
while IFS= read -r main; do
  base="$(basename "$main" .java)"
  case "$base" in module-info|package-info) continue ;; esac
  if ! git ls-files '*.java' | grep -qE "/${base}(Test|Properties|IT|NegativeTest)\.java$"; then
    echo "⚠ no test found for ${base}  (${main})"
    missing=$((missing + 1))
  fi
done < <(git ls-files '*.java' | grep '/src/main/' || true)

if [ "$missing" -gt 0 ]; then
  echo "⚠ ${missing} production class(es) without a matching test (rule 8)"
else
  echo "✓ test-pairing: every production class has a matching test"
fi
