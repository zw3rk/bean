#!/usr/bin/env bash
# TDD boundary for both mandatory standalone CUT-04 clean-cache consumers.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)

"$ROOT/scripts/check-external-consumer-fixtures.sh" "$ROOT"

for owner in kalxas bitgongjakso; do
  fixture="$ROOT/architecture-tests/external-consumer-$owner"
  find "$fixture/src/main/java" -type f -name '*ConsumerMain.java' -print -quit | grep -q . \
    || {
      printf 'FAIL: %s fixture lacks an application smoke source\n' "$owner" >&2
      exit 1
    }
  find "$fixture/src/main/java" -type f -name '*NativeSmoke.java' -print -quit | grep -q . \
    || {
      printf 'FAIL: %s fixture lacks a native smoke source\n' "$owner" >&2
      exit 1
    }
  find "$fixture/src/test/java" -type f -name '*ConsumerTest.java' -print -quit | grep -q . \
    || {
      printf 'FAIL: %s fixture lacks a compile/test consumer source\n' "$owner" >&2
      exit 1
    }
done

printf 'PASS: standalone external-consumer fixture structure\n'
