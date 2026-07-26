#!/usr/bin/env bash
# Validate the provisional CUT-04 artifact family and its fail-closed Gradle publication boundary.
set -euo pipefail

if (($# > 1)); then
  printf 'usage: scripts/check-local-artifact-publication.sh [REPOSITORY]\n' >&2
  exit 2
fi

if (($#)); then
  ROOT=$(cd "$1" && pwd -P)
else
  ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
fi

TABLE="$ROOT/config/architecture/zw3rk-artifact-family.tsv"
PLUGIN="$ROOT/buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts"
PLATFORM="$ROOT/bean-platform/build.gradle.kts"

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

forbidden_project() {
  case "$1" in
    node-app|testkit|ledger-api|benchmark|bean-commons|bean-wallet|bean-index|\
    from-genesis-indexer|tx-fuzzer|relay-runtime|relay-app|\
    sentry-event|sentry-spool|sentry-protocol|sentry-agent|sentry-ingest|sentry-enricher|\
    sentry-forktracker|sentry-coordinator|sentry-validator)
      return 0
      ;;
    *)
      return 1
      ;;
  esac
}

[[ -f "$TABLE" ]] || fail "missing artifact-family table: $TABLE"
[[ -f "$PLUGIN" ]] || fail "missing local-publication convention: $PLUGIN"
[[ -f "$PLATFORM" ]] || fail "missing bean-platform build: $PLATFORM"

declare -A FAMILY=()
declare -A KIND=()
previous=
line_number=1
while IFS=$'\t' read -r project artifact kind status refresh extra; do
  ((line_number += 1))
  [[ -z "${extra:-}" && -n "$refresh" ]] \
    || fail "$TABLE:$line_number: expected 5 tab-separated fields"
  [[ "$project" =~ ^[a-z][a-z0-9-]*$ ]] \
    || fail "$TABLE:$line_number: invalid project: $project"
  [[ "$artifact" =~ ^[a-z][a-z0-9-]*$ ]] \
    || fail "$TABLE:$line_number: invalid artifact id: $artifact"
  [[ "$artifact" == "$project" ]] \
    || fail "$TABLE:$line_number: artifact id must equal project: $project"
  [[ "$kind" == "library" || "$kind" == "platform" ]] \
    || fail "$TABLE:$line_number: invalid kind: $kind"
  [[ "$status" == "provisional" ]] \
    || fail "$TABLE:$line_number: artifact status must remain provisional"
  [[ "$refresh" != "-" ]] \
    || fail "$TABLE:$line_number: refresh_after must be explicit"
  forbidden_project "$project" && fail "forbidden publication project: $project"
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
    [[ "$header" == $'project\tartifact_id\tkind\tstatus\trefresh_after' ]] \
      || fail "invalid artifact-family header"
    cat
  } <"$TABLE"
)

((${#FAMILY[@]} > 0)) || fail "artifact-family table has no rows"

for required in bean-platform node-observability-api plutus-uplc; do
  [[ -n "${FAMILY[$required]+x}" ]] \
    || fail "required publication project missing: $required"
done
[[ "${KIND[bean-platform]}" == "platform" ]] \
  || fail "bean-platform must be the sole platform row"
for project in "${!FAMILY[@]}"; do
  if [[ "$project" != "bean-platform" && "${KIND[$project]}" != "library" ]]; then
    fail "only bean-platform may use kind=platform: $project"
  fi
done

LAYERS="$ROOT/config/architecture/module-layers.tsv"
[[ -f "$LAYERS" ]] || fail "missing module-layer ownership table: $LAYERS"
declare -A OWNER=()
while IFS=$'\t' read -r project _ owner _; do
  [[ "$project" == "project" ]] && continue
  OWNER[$project]=$owner
done <"$LAYERS"
for project in "${!FAMILY[@]}"; do
  [[ "$project" == "bean-platform" || "${OWNER[$project]-}" == "zw3rk" ]] \
    || fail "publication project is not zw3rk-owned in D-10: $project"
done

while IFS= read -r build; do
  project=${build#"$ROOT/"}
  project=${project%/build.gradle.kts}
  project=${project%/build.gradle}
  [[ "${OWNER[$project]-}" == "zw3rk" ]] && continue
  if perl -0777 -ne '
      $found = 1
        if /\bproject\s*\(\s*(?:path\s*=\s*)?["'\'']:testkit["'\'']\s*\)/;
      END { exit($found ? 0 : 1) }
    ' "$build"; then
    fail "non-zw3rk project depends on private zw3rk testkit: $project"
  fi
done < <(
  find "$ROOT" -mindepth 2 -maxdepth 2 -type f \
    \( -name build.gradle.kts -o -name build.gradle \) -print | sort
)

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

controlled=(
  "$ROOT/settings.gradle.kts"
  "$ROOT/build.gradle.kts"
  "$PLUGIN"
  "$PLATFORM"
)
for token in mavenLocal includeBuild dependencySubstitution; do
  if grep -Fq "$token" "${controlled[@]}" 2>/dev/null; then
    fail "forbidden publication fallback token: $token"
  fi
done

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

printf 'PASS: local artifact publication boundary (%d provisional coordinates)\n' \
  "${#FAMILY[@]}"
