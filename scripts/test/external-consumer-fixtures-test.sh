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

TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-external-consumer-policy.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

make_policy_root() {
  local destination=$1
  mkdir -p "$destination/architecture-tests" "$destination/scripts"
  cp "$ROOT/settings.gradle.kts" "$destination/settings.gradle.kts"
  cp -R "$ROOT/architecture-tests/external-consumer-kalxas" \
    "$destination/architecture-tests/"
  cp -R "$ROOT/architecture-tests/external-consumer-bitgongjakso" \
    "$destination/architecture-tests/"
  cp "$ROOT/scripts/run-external-consumer-kalxas.sh" \
    "$destination/scripts/run-external-consumer-kalxas.sh"
  cp "$ROOT/scripts/run-external-consumer-bitgongjakso.sh" \
    "$destination/scripts/run-external-consumer-bitgongjakso.sh"
}

expect_policy_reject() {
  local label=$1
  local relative=$2
  local injected=$3
  local policy_root="$TMP/$label"
  make_policy_root "$policy_root"
  printf '%s\n' "$injected" >>"$policy_root/$relative"
  if "$ROOT/scripts/check-external-consumer-fixtures.sh" "$policy_root" \
    >"$TMP/$label.out" 2>&1; then
    printf 'FAIL: external-consumer policy accepted %s\n' "$label" >&2
    exit 1
  fi
}

settings=architecture-tests/external-consumer-kalxas/settings.gradle.kts
build=architecture-tests/external-consumer-kalxas/build.gradle.kts
expect_policy_reject maven-local "$settings" 'mavenLocal()'
expect_policy_reject composite-build "$settings" 'includeBuild("../producer")'
expect_policy_reject flat-directory "$settings" 'flatDir { dirs("../lib") }'
expect_policy_reject dependency-substitution "$settings" 'dependencySubstitution {}'
expect_policy_reject source-control "$settings" 'sourceControl {}'
expect_policy_reject file-dependency "$build" 'dependencies { implementation(files("../bean.jar")) }'
expect_policy_reject project-dependency "$build" 'dependencies { implementation(project(":cbor")) }'
expect_policy_reject dynamic-version "$build" \
  'dependencies { implementation("com.zw3rk.bean:cbor:1.+") }'
expect_policy_reject snapshot-version "$build" \
  'dependencies { implementation("com.zw3rk.bean:cbor:1.0-SNAPSHOT") }'

printf 'PASS: standalone external-consumer fixture structure\n'
