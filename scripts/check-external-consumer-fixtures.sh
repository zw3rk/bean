#!/usr/bin/env bash
# Fail-closed policy boundary for the two standalone CUT-04 external-consumer fixtures.
set -euo pipefail

ROOT_ARG=${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)}
ROOT=$(cd "$ROOT_ARG" && pwd -P)

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

require_file() {
  [[ -f "$ROOT/$1" ]] || fail "missing standalone-consumer file: $1"
}

for owner in kalxas bitgongjakso; do
  fixture="architecture-tests/external-consumer-$owner"
  require_file "$fixture/settings.gradle.kts"
  require_file "$fixture/build.gradle.kts"
  require_file "$fixture/gradle.properties"
  require_file "$fixture/gradle/verification-metadata.xml"
  [[ ! -e "$ROOT/$fixture/buildSrc" ]] \
    || fail "$fixture must not carry or consume root buildSrc"
done

for runner in \
  scripts/run-external-consumer-kalxas.sh \
  scripts/run-external-consumer-bitgongjakso.sh; do
  require_file "$runner"
  [[ -x "$ROOT/$runner" ]] || fail "standalone-consumer runner is not executable: $runner"
done

root_settings=$ROOT/settings.gradle.kts
if grep -Eq 'external-consumer-(kalxas|bitgongjakso)' "$root_settings"; then
  fail "standalone consumers must not be included by root settings.gradle.kts"
fi

for owner in kalxas bitgongjakso; do
  fixture="$ROOT/architecture-tests/external-consumer-$owner"
  settings="$fixture/settings.gradle.kts"
  build="$fixture/build.gradle.kts"
  metadata="$fixture/gradle/verification-metadata.xml"

  grep -Fq 'requiredCutProperty("zw3rkCutRepository")' "$settings" \
    || fail "$owner settings must require -Pzw3rkCutRepository"
  grep -Fq 'requiredCutProperty("zw3rkCutVersion")' "$settings" \
    || fail "$owner settings must require -Pzw3rkCutVersion"
  grep -Fq 'requiredCutProperty("zw3rkCutLedgerSha256")' "$settings" \
    || fail "$owner settings must require -Pzw3rkCutLedgerSha256"
  grep -Fq 'exclusiveContent' "$settings" \
    || fail "$owner settings must use exclusiveContent"
  grep -Fq 'includeGroup("com.zw3rk.bean")' "$settings" \
    || fail "$owner settings must exclusively include the zw3rk artifact group"
  grep -Fq 'excludeGroup("io.iohk.cardano.bean")' "$settings" \
    || fail "$owner Maven Central repository must exclude the zw3rk artifact group"
  grep -Fq 'RepositoriesMode.FAIL_ON_PROJECT_REPOS' "$settings" \
    || fail "$owner must reject project-local repositories"
  grep -Fq '0[.]1[.]0-cut[.][0-9a-f]{12}' "$settings" \
    || fail "$owner settings must enforce the exact immutable CUT-04 version shape"

  if ! grep -Fq 'enforcedPlatform(' "$build" \
    || ! grep -Fq ':bean-platform:' "$build"; then
    fail "$owner build must import bean-platform"
  fi
  # shellcheck disable=SC2016
  if [[ "$owner" == kalxas ]] \
    && grep -Fq '"$cutGroup:dex-pending:$cutVersion"' "$build"; then
    fail "kalxas must compile owner-local dex-pending source, not request an zw3rk coordinate"
  fi
  grep -Fq 'failOnDynamicVersions()' "$build" \
    || fail "$owner build must fail on dynamic versions"
  grep -Fq 'failOnChangingVersions()' "$build" \
    || fail "$owner build must fail on changing versions"

  grep -Fq '<verify-metadata>true</verify-metadata>' "$metadata" \
    || fail "$owner verification metadata must verify dependency metadata"
  grep -Fq '<!-- ZW3RK_CUT_COMPONENTS_FROM_LEDGER -->' "$metadata" \
    || fail "$owner verification metadata lacks the producer-ledger insertion point"
  if grep -Eq '<trusted-artifacts|<trusted-keys|<ignored-keys|also-trust' "$metadata"; then
    fail "$owner verification metadata must not bypass checksum verification"
  fi
  if grep -Fq '<component group="com.zw3rk.bean"' "$metadata"; then
    fail "$owner checked metadata must derive commit-specific zw3rk checksums from the producer ledger"
  fi
  [[ "$(grep -c '<sha256 value=' "$metadata")" -ge 20 ]] \
    || fail "$owner verification metadata lacks the reviewed third-party checksum closure"

  if grep -ERn \
    'mavenLocal[[:space:]]*[(]|includeBuild[[:space:]]*[(]|flatDir[[:space:]]*[{(]|dependencySubstitution|sourceControl|files[[:space:]]*[(]|project[[:space:]]*[(]|SNAPSHOT|latest[.]release|latest[.]integration|[0-9]+[.][+]' \
    "$fixture" --include='*.kts' --include='*.gradle' --include='*.properties' >/dev/null; then
    fail "$owner fixture contains a forbidden repository/dependency fallback or mutable version"
  fi
done

cmp -s \
  "$ROOT/architecture-tests/external-consumer-kalxas/gradle/verification-metadata.xml" \
  "$ROOT/architecture-tests/external-consumer-bitgongjakso/gradle/verification-metadata.xml" \
  || fail "the two consumers' identical third-party closure must use identical reviewed metadata"

printf 'PASS: standalone CUT-04 consumer fixture boundary\n'
