#!/usr/bin/env bash
# CUT-01 / historical PKG-01B — generate and verify the authoritative project inventory.
#
# Project membership, D-10 classification, direct Gradle project edges, test edges, and temporary
# exceptions are consumed from check-dependency-direction.sh. The only additional Gradle metadata
# read here is whether a discovered project applies the application plugin and its literal default
# main class.
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
CHECKER="$SCRIPT_DIR/check-dependency-direction.sh"
DEFAULT_REPORT=lode/reports/2026-07-26-authoritative-project-inventory.md

usage() {
  cat <<'EOF'
usage: scripts/generate-project-inventory.sh [--write|--check] [REPOSITORY] [REPORT]

Generate or verify the authoritative project/module/application inventory.

  --write  atomically write REPORT (default mode)
  --check  fail when REPORT differs from freshly generated graph truth

REPOSITORY defaults to the repository containing this script. REPORT defaults to
lode/reports/2026-07-26-authoritative-project-inventory.md within REPOSITORY.
EOF
}

die() {
  echo "✗ $*" >&2
  exit 1
}

mode="write"
case "${1:-}" in
  --write)
    shift
    ;;
  --check)
    mode=check
    shift
    ;;
  --help|-h)
    usage
    exit 0
    ;;
  -*)
    usage >&2
    exit 2
    ;;
esac

if (( $# > 2 )); then
  usage >&2
  exit 2
fi

REPOSITORY=${1:-"$(cd "$SCRIPT_DIR/.." && pwd)"}
REPOSITORY=$(cd "$REPOSITORY" && pwd -P)
REPORT=${2:-"$REPOSITORY/$DEFAULT_REPORT"}
case "$REPORT" in
  /*) ;;
  *) REPORT="$REPOSITORY/$REPORT" ;;
esac

[[ -x "$CHECKER" ]] || die "missing dependency graph checker: $CHECKER"
[[ -f "$REPOSITORY/settings.gradle.kts" ]] \
  || die "missing authoritative settings file: $REPOSITORY/settings.gradle.kts"

TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-project-inventory.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
GRAPH="$TMP/graph"
PROJECTS="$TMP/projects"
MAIN_EDGES="$TMP/main-edges"
TEST_EDGES="$TMP/test-edges"
EXCEPTIONS="$TMP/exceptions"
METADATA="$TMP/project-metadata"
EXPECTED="$TMP/expected.md"

"$CHECKER" "$REPOSITORY" >"$GRAPH"
awk -F '\t' '$1 == "PROJECT"' "$GRAPH" >"$PROJECTS"
awk -F '\t' '$1 == "MAIN"' "$GRAPH" >"$MAIN_EDGES"
awk -F '\t' '$1 == "TEST"' "$GRAPH" >"$TEST_EDGES"
awk -F '\t' '$1 == "EXCEPTION"' "$GRAPH" >"$EXCEPTIONS"

[[ -s "$PROJECTS" ]] || die "dependency checker emitted no PROJECT rows"

application_metadata() {
  local build_file=$1
  perl -0777 -ne '
    s{/\*.*?\*/}{}sg;
    s{//[^\n]*}{}g;
    my ($plugins) = /^\s*plugins\s*\{(.*?)^\}/ms;
    my $application = defined($plugins) && $plugins =~ /^\s*application\s*$/m;
    if (!$application) {
      print "no\t-\n";
      exit;
    }
    my ($body) = /^\s*application\s*\{(.*?)^\}/ms;
    if (!defined($body)) {
      print "yes\t-\n";
      exit;
    }
    if ($body =~ /\bmainClass\s*\.\s*set\s*\(\s*"([^"]+)"\s*\)/s) {
      print "yes\t$1\n";
      exit;
    }
    if ($body =~ /\bmainClass\s*=\s*"([^"]+)"/s) {
      print "yes\t$1\n";
      exit;
    }
    print "yes\t-\n";
  ' "$build_file"
}

kind_for() {
  local role=$1
  local disposition=$2
  local application_plugin=$3
  case "$role" in
    *composition*) printf 'conditional-bridge' ;;
    mixed-benchmark|integration-application) printf 'conditional-tool' ;;
    *)
      if [[ "$disposition" == "complete-or-remove" ]]; then
        printf 'conditional-library'
      elif [[ "$application_plugin" == "yes" ]]; then
        printf 'application'
      else
        printf 'library'
      fi
      ;;
  esac
}

: >"$METADATA"
while IFS=$'\t' read -r _ project layer_field owner_field role_field disposition_field; do
  layer=${layer_field#layer=}
  owner=${owner_field#owner=}
  role=${role_field#role=}
  disposition=${disposition_field#disposition=}
  build_file="$REPOSITORY/$project/build.gradle.kts"
  [[ -f "$build_file" ]] || die "missing build file for project '$project'"

  IFS=$'\t' read -r application_plugin default_main \
    <<<"$(application_metadata "$build_file")"
  if [[ "$application_plugin" == "yes" && "$default_main" == "-" ]]; then
    die "application project '$project' has no literal default main class"
  fi
  kind=$(kind_for "$role" "$disposition" "$application_plugin")
  case "$role" in
    application|*-application)
      [[ "$application_plugin" == "yes" ]] \
        || die "application-classified project '$project' does not apply the application plugin"
      ;;
  esac
  if [[ "$application_plugin" == "yes" && "$kind" == "library" ]]; then
    die "library-classified project '$project' unexpectedly applies the application plugin"
  fi
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
    "$project" "$layer" "$owner" "$role" "$disposition" "$kind" \
    "$application_plugin" "$default_main" >>"$METADATA"
done <"$PROJECTS"

project_count=$(wc -l <"$PROJECTS" | tr -d ' ')
main_edge_count=$(wc -l <"$MAIN_EDGES" | tr -d ' ')
test_edge_count=$(wc -l <"$TEST_EDGES" | tr -d ' ')
exception_count=$(wc -l <"$EXCEPTIONS" | tr -d ' ')
application_count=$(awk -F '\t' '$7 == "yes" { count++ } END { print count + 0 }' "$METADATA")
library_count=$(awk -F '\t' '$6 == "library" { count++ } END { print count + 0 }' "$METADATA")
conditional_count=$(awk -F '\t' '$6 ~ /^conditional-/ { count++ } END { print count + 0 }' "$METADATA")
BT=$(printf '\140')

markdown_code() {
  if [[ "$1" == "-" ]]; then
    printf '—'
  else
    printf '%s%s%s' "$BT" "$1" "$BT"
  fi
}

{
  cat <<'EOF'
---
type: Report
title: "Authoritative project, module, and application inventory"
date: 2026-07-26
status: generated
---

# Authoritative project, module, and application inventory

<!-- GENERATED by scripts/generate-project-inventory.sh; DO NOT EDIT. -->

This report is generated from the same checked graph used by
`scripts/check-dependency-direction.sh`:

- project membership comes from `settings.gradle.kts`;
- layer, target owner, role, disposition, and temporary exceptions come from
  `config/architecture/module-layers.tsv`;
- direct production and test/integration project edges come from each discovered
  `build.gradle.kts`; and
- application distribution roots are discovered from the Gradle `application` plugin and its
  literal default main class.

It is not a second module list. Regenerate it with
`scripts/generate-project-inventory.sh --write` and verify it with
`scripts/generate-project-inventory.sh --check`. A hand edit, added/removed project,
classification change, edge change, or application-root change makes verification fail.

## Summary

| Measure | Count |
|---|---:|
EOF
  printf '| Projects | %s |\n' "$project_count"
  printf '| Direct production edges | %s |\n' "$main_edge_count"
  printf '| Direct test/integration edges | %s |\n' "$test_edge_count"
  printf '| Live temporary exceptions | %s |\n' "$exception_count"
  printf '| Application distributions | %s |\n' "$application_count"
  printf '| Unconditional libraries | %s |\n' "$library_count"
  printf '| Conditional bridge/tool/library projects | %s |\n' "$conditional_count"

  cat <<'EOF'

Kinds are derived mechanically: Gradle application projects are `application`; D-10 composition
roles are `conditional-bridge`; mixed benchmark and integration-application roles are
`conditional-tool`; `complete-or-remove` is `conditional-library`; remaining projects are
`library`.

## Projects and application roots

| Project | Layer | Target owner | D-10 role | Disposition | Derived kind | Default main |
|---|---:|---|---|---|---|---|
EOF
  while IFS=$'\t' read -r project layer owner role disposition kind _ default_main; do
    printf "| ${BT}%s${BT} | %s | %s | %s | %s | %s | %s |\n" \
      "$project" "$layer" "$owner" "$role" "$disposition" "$kind" \
      "$(markdown_code "$default_main")"
  done <"$METADATA"

  cat <<'EOF'

## Direct production project edges

These are declared `api`, `implementation`, `compileOnly`, or `runtimeOnly` edges. They are direct,
not transitive.

| Depender | Configuration | Dependency |
|---|---|---|
EOF
  while IFS=$'\t' read -r _ depender configuration dependency; do
    printf "| ${BT}%s${BT} | ${BT}%s${BT} | ${BT}%s${BT} |\n" \
      "$depender" "$configuration" "$dependency"
  done <"$MAIN_EDGES"

  cat <<'EOF'

## Direct test and integration project edges

These edges are reported separately and are never promoted to production dependencies.

| Depender | Configuration | Dependency |
|---|---|---|
EOF
  while IFS=$'\t' read -r _ depender configuration dependency; do
    printf "| ${BT}%s${BT} | ${BT}%s${BT} | ${BT}%s${BT} |\n" \
      "$depender" "$configuration" "$dependency"
  done <"$TEST_EDGES"

  cat <<'EOF'

## Live temporary exceptional edges

| Depender | Dependency | Exception owner | Removal package | Removal predicate |
|---|---|---|---|---|
EOF
  while IFS=$'\t' read -r _ depender dependency owner_field removal_field predicate_field; do
    printf "| ${BT}%s${BT} | ${BT}%s${BT} | %s | ${BT}%s${BT} | %s |\n" \
      "$depender" "$dependency" "${owner_field#owner=}" \
      "${removal_field#removal=}" "${predicate_field#predicate=}"
  done <"$EXCEPTIONS"

  cat <<'EOF'

## Production dependency diagram data

The nodes and edges below are generated from the same project and direct-production-edge rows above.

```mermaid
graph TD
EOF
  while IFS=$'\t' read -r project _ owner role _ kind _ _; do
    node_id=${project//-/_}
    printf '  %s["%s<br/>%s · %s · %s"]\n' "$node_id" "$project" "$owner" "$role" "$kind"
  done <"$METADATA"
  while IFS=$'\t' read -r _ depender configuration dependency; do
    depender_id=${depender//-/_}
    dependency_id=${dependency//-/_}
    printf '  %s -->|%s| %s\n' "$depender_id" "$configuration" "$dependency_id"
  done <"$MAIN_EDGES"
  cat <<'EOF'
```

## Verification contract

`scripts/test/project-inventory-test.sh` proves deterministic generation, separate production and
test edges, application and conditional-root classification, add/remove/classification drift, and
the required stale-handwritten-inventory failure. `scripts/test/check-dependency-direction-test.sh`
continues to prove the underlying graph extraction and D-10 enforcement.
EOF
} >"$EXPECTED"

if [[ "$mode" == "check" ]]; then
  [[ -f "$REPORT" ]] || die "stale generated project inventory: missing $REPORT"
  if ! cmp -s "$REPORT" "$EXPECTED"; then
    echo "✗ stale generated project inventory: $REPORT differs from graph truth" >&2
    diff -u "$REPORT" "$EXPECTED" >&2 || true
    exit 1
  fi
  printf '✓ generated project inventory is fresh: %s projects, %s application distributions\n' \
    "$project_count" "$application_count"
else
  mkdir -p "$(dirname "$REPORT")"
  mv "$EXPECTED" "$REPORT"
  printf '✓ generated project inventory written: %s projects, %s application distributions -> %s\n' \
    "$project_count" "$application_count" "$REPORT"
fi
