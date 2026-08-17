#!/usr/bin/env bash
# Prove a node distribution's runtime closure contains ONLY the accepted node artifact family.
#
# Positive screen, in three parts. Every JAR in lib/ must satisfy exactly one of:
#   1. its name stem is a row of config/architecture/zw3rk-node-runtime-allowed-modules.tsv AND the
#      JAR really carries this project's com.zw3rk.bean namespace;
#   2. it carries no com.zw3rk.bean namespace and its exact file name is a pinned third-party
#      artifact in gradle/verification-metadata.xml;
# anything else is rejected. That is strictly stronger than the denylist this replaced: an
# out-of-family module JAR is rejected whatever it is named, an impostor that borrows an accepted
# module name is rejected because its namespace does not match, and an unpinned dependency JAR is
# rejected because nothing accounts for it. On top of that the shaded fork-analysis and optional
# observability payloads are rejected by content.
set -euo pipefail

case "${BASH_SOURCE[0]}" in
  /dev/fd/*) ROOT=${BEAN_SPLIT_SOURCE_DATA_ROOT:?bound source-data root is required} ;;
  *) ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P) ;;
esac
ALLOWLIST="$ROOT/config/architecture/zw3rk-node-runtime-allowed-modules.tsv"
FAMILY="$ROOT/config/architecture/zw3rk-artifact-family.tsv"
PINNED="$ROOT/gradle/verification-metadata.xml"
NAMESPACE_PREFIX='com/zw3rk/bean/'
NAMESPACE_COORDINATE='META-INF/maven/com.zw3rk.bean/'
BUNDLE=

usage() {
  printf '%s\n' \
    'usage: scripts/check-local-node-distribution-closure.sh --bundle DISTRIBUTION_ROOT'
}

while (($#)); do
  case "$1" in
    --bundle)
      shift
      BUNDLE=${1-}
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      printf '✗ unknown argument: %s\n' "$1" >&2
      usage >&2
      exit 2
      ;;
  esac
  shift
done

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

[[ -n "$BUNDLE" && -d "$BUNDLE/lib" ]] \
  || fail "--bundle must contain an existing lib directory"
BUNDLE=$(cd "$BUNDLE" && pwd -P)
for authority in "$ALLOWLIST" "$FAMILY" "$PINNED"; do
  [[ -f "$authority" && ! -L "$authority" ]] \
    || fail "missing authoritative retained-node closure input: ${authority#"$ROOT"/}"
done

# --- the accepted module allowlist -------------------------------------------------------------
declare -A ALLOWED_ROLE=()
allowed_count=0
application_module=
previous=
header_seen=0
line_number=0
while IFS= read -r line; do
  ((line_number += 1))
  if [[ "$line" == \#* ]]; then
    continue
  fi
  if ((header_seen == 0)); then
    [[ "$line" == $'module\trole\tbasis' ]] \
      || fail "$ALLOWLIST:$line_number: unexpected header: $line"
    header_seen=1
    continue
  fi
  IFS=$'\t' read -r module role basis extra <<<"$line"
  [[ -z "${extra:-}" && -n "${basis:-}" ]] \
    || fail "$ALLOWLIST:$line_number: expected 3 tab-separated fields"
  [[ "$module" =~ ^[a-z][a-z0-9-]*$ ]] \
    || fail "$ALLOWLIST:$line_number: invalid module: $module"
  [[ "$role" == "application" || "$role" == "library" ]] \
    || fail "$ALLOWLIST:$line_number: invalid role: $role"
  [[ -z "$previous" || "$previous" < "$module" ]] \
    || fail "$ALLOWLIST: allowed-module rows are not strictly sorted and unique"
  if [[ "$role" == "application" ]]; then
    [[ -z "$application_module" ]] \
      || fail "$ALLOWLIST: more than one application module"
    application_module=$module
  fi
  ALLOWED_ROLE["$module"]=$role
  ((allowed_count += 1))
  previous=$module
done <"$ALLOWLIST"
((header_seen == 1)) || fail "$ALLOWLIST: missing header row"
((allowed_count > 0)) || fail "$ALLOWLIST: allowed-module list is empty"
[[ -n "$application_module" ]] || fail "$ALLOWLIST: no application module is accepted"

# The allowlist's library rows and the published artifact family must be the same set, in both
# directions, so neither file can quietly grow or shrink alone.
while IFS=$'\t' read -r project artifact kind status basis; do
  if [[ "$project" == "project" || -z "$project" ]]; then
    continue
  fi
  [[ -n "$artifact" && -n "$basis" ]] || fail "$FAMILY: malformed row for $project"
  [[ "$status" == "accepted" ]] \
    || fail "$FAMILY: $project is not accepted: $status"
  case "$kind" in
    library)
      [[ "${ALLOWED_ROLE[$project]-}" == "library" ]] \
        || fail "accepted artifact-family library is not an allowed runtime module: $project"
      ;;
    platform)
      [[ -z "${ALLOWED_ROLE[$project]-}" ]] \
        || fail "artifact-family platform must not be an allowed runtime module: $project"
      ;;
    *) fail "$FAMILY: unknown kind for $project: $kind" ;;
  esac
done <"$FAMILY"
for module in "${!ALLOWED_ROLE[@]}"; do
  [[ "${ALLOWED_ROLE[$module]}" == "library" ]] || continue
  grep -Fq "$(printf '%s\t%s\tlibrary\taccepted\t' "$module" "$module")" "$FAMILY" \
    || fail "allowed runtime library is not an accepted artifact-family project: $module"
done

# --- the pinned third-party dependency ledger ---------------------------------------------------
declare -A PINNED_ARTIFACT=()
pinned_count=0
while IFS= read -r artifact_name; do
  if [[ -z "$artifact_name" || -n "${PINNED_ARTIFACT[$artifact_name]+x}" ]]; then
    continue
  fi
  PINNED_ARTIFACT["$artifact_name"]=1
  ((pinned_count += 1))
done < <(sed -n 's/.*<artifact name="\([^"]*\.jar\)".*/\1/p' "$PINNED")
((pinned_count > 0)) || fail "$PINNED: no pinned third-party JAR artifacts"

# --- the screen ---------------------------------------------------------------------------------
listing=$(mktemp "${TMPDIR:-/tmp}/bean-node-closure.XXXXXX")
trap 'rm -f "$listing"' EXIT

jars=0
while IFS= read -r -d '' jar_path; do
  jar_name=${jar_path##*/}
  ((jars += 1))

  if ! jar tf "$jar_path" >"$listing"; then
    fail "invalid runtime JAR: $jar_name"
  fi

  # Payload screens run first, and by CONTENT, so they hold for every JAR whatever it is named — an
  # operator/fork-analysis payload shaded INTO an accepted module JAR is the realistic hazard, and it
  # would otherwise be invisible to any name-based rule.
  if grep -Fq 'com/zw3rk/bean/node/forkoracle/' "$listing"; then
    fail "forbidden fork utility package in runtime JAR: $jar_name"
  fi
  if grep -Fxq 'com/zw3rk/bean/node/relay/NetworkForkMain.class' "$listing"; then
    fail "forbidden NetworkForkMain class in runtime JAR: $jar_name"
  fi
  if grep -Fxq \
    'META-INF/services/com.zw3rk.bean.observability.tip.TipEventSinkProviderV1' \
    "$listing"; then
    fail "forbidden optional observability provider in runtime JAR: $jar_name"
  fi

  # The module name stem: the file name up to its first version-shaped segment, so
  # node-app-0.1.0-cut.<sha12>.jar and node-app.jar both stem to node-app. A name the stemmer cannot
  # reduce simply misses the allowlist and falls through to the exact pinned-name check, so an
  # unusual name fails closed rather than passing.
  stem=${jar_name%.jar}
  if [[ "$stem" =~ ^([^-]+(-[^0-9-][^-]*)*)-[0-9] ]]; then
    stem=${BASH_REMATCH[1]}
  fi

  first_party=0
  if grep -Fq "$NAMESPACE_PREFIX" "$listing" || grep -Fq "$NAMESPACE_COORDINATE" "$listing"; then
    first_party=1
  fi

  if [[ -n "${ALLOWED_ROLE[$stem]-}" ]]; then
    ((first_party == 1)) \
      || fail "allowlisted module JAR carries no com.zw3rk.bean namespace: $jar_name"
  elif ((first_party == 1)); then
    fail "out-of-family node module JAR: $jar_name"
  elif [[ -z "${PINNED_ARTIFACT[$jar_name]-}" ]]; then
    fail "unaccounted runtime JAR: $jar_name"
  fi
done < <(find "$BUNDLE/lib" -maxdepth 1 -type f -name '*.jar' -print0 | sort -z)

((jars > 0)) || fail "distribution lib directory contains no runtime JAR"

screened="screened $jars runtime JARs against $allowed_count allowed module names,"
screened="$screened $pinned_count pinned dependency artifacts,"
screened="$screened and the shaded fork/observability utilities"
printf \
  'PASS: retained node runtime closure contains only the accepted node artifact family (%s)\n' \
  "$screened"
