#!/usr/bin/env bash
# Validate the accepted CUT-04 artifact family and its fail-closed Gradle publication boundary.
set -euo pipefail

if (($# > 1)); then
  printf 'usage: scripts/check-local-artifact-publication.sh [REPOSITORY]\n' >&2
  exit 2
fi

if (($#)); then
  ROOT=$(cd "$1" && pwd -P)
else
  case "${BASH_SOURCE[0]}" in
    /dev/fd/*) ROOT=${BEAN_SPLIT_SOURCE_DATA_ROOT:?bound source-data root is required} ;;
    *) ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P) ;;
  esac
fi

TABLE="$ROOT/config/architecture/zw3rk-artifact-family.tsv"
PLUGIN="$ROOT/buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts"
PLATFORM="$ROOT/bean-platform/build.gradle.kts"
ROOT_BUILD="$ROOT/build.gradle.kts"
SETTINGS="$ROOT/settings.gradle.kts"
REPOSITORY_SETTINGS="$ROOT/gradle/zw3rk-cut-repository.settings.gradle.kts"

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

# The accepted publication family, exhaustively. This is the only allowlist in this script: a row
# naming anything else is rejected at parse time, so no denylist of out-of-family projects is
# needed (and none can go stale). The count is re-asserted below against the parsed table.
required_projects=(
  bean-platform
  cbor
  consensus
  crypto
  crypto-ffi-sodium
  ledger-byron
  ledger-conway
  ledger-dijkstra
  network-mux
  network-protocols
  node-diagnostics
  node-diffusion
  node-observability-api
  plutus-uplc
  storage
)
declare -A ACCEPTED=()
for accepted in "${required_projects[@]}"; do
  ACCEPTED[$accepted]=1
done

[[ -f "$TABLE" ]] || fail "missing artifact-family table: $TABLE"
[[ -f "$PLUGIN" ]] || fail "missing local-publication convention: $PLUGIN"
[[ -f "$PLATFORM" ]] || fail "missing bean-platform build: $PLATFORM"
[[ -f "$ROOT_BUILD" ]] || fail "missing root build: $ROOT_BUILD"
[[ -f "$SETTINGS" ]] || fail "missing root settings: $SETTINGS"
[[ -f "$REPOSITORY_SETTINGS" ]] \
  || fail "missing zw3rk artifact repository settings: $REPOSITORY_SETTINGS"

declare -A FAMILY=()
declare -A KIND=()
previous=
line_number=1
while IFS=$'\t' read -r project artifact kind status basis extra; do
  ((line_number += 1))
  [[ -z "${extra:-}" && -n "$basis" ]] \
    || fail "$TABLE:$line_number: expected 5 tab-separated fields"
  [[ "$project" =~ ^[a-z][a-z0-9-]*$ ]] \
    || fail "$TABLE:$line_number: invalid project: $project"
  [[ "$artifact" =~ ^[a-z][a-z0-9-]*$ ]] \
    || fail "$TABLE:$line_number: invalid artifact id: $artifact"
  [[ "$artifact" == "$project" ]] \
    || fail "$TABLE:$line_number: artifact id must equal project: $project"
  [[ "$kind" == "library" || "$kind" == "platform" ]] \
    || fail "$TABLE:$line_number: invalid kind: $kind"
  [[ "$status" == "accepted" ]] \
    || fail "$TABLE:$line_number: artifact status must be accepted: $status"
  [[ "$basis" == "ADR-0041+R12" || "$basis" == "ADR-0041+LEAN05+R12" ]] \
    || fail "$TABLE:$line_number: invalid acceptance basis: $basis"
  [[ -n "${ACCEPTED[$project]+x}" ]] \
    || fail "publication project is outside the accepted artifact family: $project"
  if [[ -n "$previous" && "$project" < "$previous" ]]; then
    fail "$TABLE:$line_number: rows are not in deterministic byte order"
  fi
  previous=$project
  [[ -z "${FAMILY[$project]+x}" ]] || fail "duplicate publication project: $project"
  FAMILY[$project]=$artifact
  KIND[$project]=$kind
done < <(
  {
    IFS= read -r header
    [[ "$header" == $'project\tartifact_id\tkind\tstatus\tacceptance_basis' ]] \
      || fail "invalid artifact-family header"
    cat
  } <"$TABLE"
)

((${#FAMILY[@]} > 0)) || fail "artifact-family table has no rows"

for required in "${required_projects[@]}"; do
  [[ -n "${FAMILY[$required]+x}" ]] \
    || fail "required publication project missing: $required"
done
[[ "${#FAMILY[@]}" -eq "${#required_projects[@]}" ]] \
  || fail "accepted artifact family must contain exactly ${#required_projects[@]} coordinates"
[[ "${KIND[bean-platform]}" == "platform" ]] \
  || fail "bean-platform must be the sole platform row"
for project in "${!FAMILY[@]}"; do
  if [[ "$project" != "bean-platform" && "${KIND[$project]}" != "library" ]]; then
    fail "only bean-platform may use kind=platform: $project"
  fi
done

LAYERS="$ROOT/config/architecture/module-layers.tsv"
if [[ -f "$LAYERS" ]]; then
  declare -A OWNER=()
  while IFS=$'\t' read -r project _ owner _; do
    [[ "$project" == "project" ]] && continue
    OWNER[$project]=$owner
  done <"$LAYERS"
  for project in "${!FAMILY[@]}"; do
    [[ "$project" == "bean-platform" || "${OWNER[$project]-}" == "zw3rk" ]] \
      || fail "publication project is not zw3rk-owned in D-10: $project"
  done
fi

for project in "${!FAMILY[@]}"; do
  build="$ROOT/$project/build.gradle.kts"
  [[ -f "$build" ]] || fail "allowlisted project lacks build file: $project"
  grep -Fq 'id("cardano-bean.local-publication")' "$build" \
    || fail "allowlisted project lacks explicit local-publication plugin: $project"
done

while IFS= read -r build; do
  project=${build#"$ROOT/"}
  project=${project%/build.gradle.kts}
  [[ -n "${FAMILY[$project]+x}" ]] \
    || fail "unlisted project applies local-publication plugin: $project"
done < <(
  find "$ROOT" -mindepth 2 -maxdepth 2 -type f -name build.gradle.kts -print \
    | sort \
    | while IFS= read -r build; do
        grep -Fq 'id("cardano-bean.local-publication")' "$build" && printf '%s\n' "$build"
      done
)

grep -Fq 'zw3rk-artifact-family.tsv' "$PLATFORM" \
  || fail "bean-platform does not derive constraints from the checked artifact-family table"
# shellcheck disable=SC2016 # Exact Kotlin source literal; shell expansion would be wrong.
grep -Fq '`java-platform`' "$PLATFORM" \
  || fail "bean-platform lacks java-platform plugin"
# shellcheck disable=SC2016 # Exact Kotlin source literal; shell expansion would be wrong.
platform_constraint='api("${project.group}:${library.artifactId}:${project.version}")'
grep -Fq "$platform_constraint" "$PLATFORM" \
  || fail "bean-platform lacks immutable family constraints"
grep -Fq '.filter { library -> library.kind == "library" }' "$PLATFORM" \
  || fail "bean-platform must constrain library rows only"
if grep -Eq 'project[[:space:]]*[(]' "$PLATFORM"; then
  fail "bean-platform must constrain immutable coordinates, not projects"
fi

# shellcheck disable=SC2016 # Exact Kotlin source literal; shell expansion would be wrong.
grep -Fq '`maven-publish`' "$PLUGIN" \
  || fail "local-publication convention lacks maven-publish plugin"
grep -Fq 'artifactId = familyRow.artifactId' "$PLUGIN" \
  || fail "local-publication convention does not derive the accepted artifact id"

[[ "$(grep -Fc 'group = "com.zw3rk.bean"' "$ROOT_BUILD")" -eq 1 ]] \
  || fail "publication group must be com.zw3rk.bean"
# shellcheck disable=SC2016 # Exact Kotlin source literal; shell expansion would be wrong.
version_formula='"0.1.0-cut.${sourceSha.take(12)}"'
[[ "$(grep -Fc "$version_formula" "$ROOT_BUILD")" -eq 1 ]] \
  || fail "publication version must derive from exact source SHA"

controlled=(
  "$SETTINGS"
  "$REPOSITORY_SETTINGS"
  "$ROOT_BUILD"
  "$PLUGIN"
  "$PLATFORM"
)
for token in mavenLocal includeBuild useTarget 'substitute(' flatDir sourceControl 'files('; do
  if grep -Fq "$token" "${controlled[@]}" 2>/dev/null; then
    fail "forbidden publication fallback token: $token"
  fi
done
if grep -Fq '../' "${controlled[@]}" 2>/dev/null; then
  fail "forbidden sibling repository fallback"
fi

if perl -ne '
    while (/["'\'']([^"'\'']*)["'\'']/g) {
      $v = $1;
      $found = 1
        if $v =~ /SNAPSHOT|latest[.]|\[[^]]*,[^]]*\]|(?:^|[.:_-])[+](?:$|[.:_-])/i;
    }
    END { exit($found ? 0 : 1) }
  ' "${controlled[@]}"; then
  fail "mutable publication coordinate or version"
fi

fixed='rootProject.layout.buildDirectory.dir("cut04/maven-staging")'
[[ $(grep -Fc "$fixed" "$PLUGIN") -eq 1 ]] \
  || fail "publication repository must be the fixed build-local CUT04 staging root"
[[ $(grep -Eo 'url[[:space:]]*=' "$PLUGIN" | wc -l | tr -d ' ') -eq 1 ]] \
  || fail "publication repository must be the fixed build-local CUT04 staging root"
grep -Fq "url = $fixed" "$PLUGIN" \
  || fail "publication repository must be the fixed build-local CUT04 staging root"

printf 'PASS: local artifact publication boundary (%d accepted coordinates)\n' \
  "${#FAMILY[@]}"
