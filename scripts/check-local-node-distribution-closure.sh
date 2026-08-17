#!/usr/bin/env bash
# Reject operator/fork-analysis implementations from the retained node runtime closure.
set -euo pipefail

case "${BASH_SOURCE[0]}" in
  /dev/fd/*) ROOT=${BEAN_SPLIT_SOURCE_DATA_ROOT:?bound source-data root is required} ;;
  *) ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P) ;;
esac
INVENTORY="$ROOT/config/architecture/zw3rk-node-runtime-forbidden-projects.txt"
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
[[ -f "$INVENTORY" && ! -L "$INVENTORY" ]] \
  || fail "missing authoritative retained-node forbidden-project inventory"

declare -A downstream_seen=()
downstream_projects=()
add_downstream_project() {
  local project=$1
  [[ -z "${downstream_seen[$project]+x}" ]] || return 0
  downstream_seen["$project"]=1
  downstream_projects+=("$project")
}
previous=
while IFS= read -r project; do
  [[ "$project" =~ ^[a-z][a-z0-9-]*$ ]] \
    || fail "malformed retained-node forbidden project: $project"
  [[ -z "$previous" || "$previous" < "$project" ]] \
    || fail "retained-node forbidden-project inventory is not strictly sorted and unique"
  add_downstream_project "$project"
  previous=$project
done <"$INVENTORY"
[[ "${#downstream_projects[@]}" -gt 0 ]] \
  || fail "retained-node forbidden-project inventory is empty"

listing=$(mktemp "${TMPDIR:-/tmp}/bean-node-closure.XXXXXX")
trap 'rm -f "$listing"' EXIT

while IFS= read -r -d '' jar_path; do
  jar_name=${jar_path##*/}
  for project in "${downstream_projects[@]}"; do
    case "$jar_name" in
      "$project".jar|"$project"-*.jar) fail "forbidden module JAR: $jar_name" ;;
    esac
  done

  if ! jar tf "$jar_path" >"$listing"; then
    fail "invalid runtime JAR: $jar_name"
  fi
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
done < <(find "$BUNDLE/lib" -maxdepth 1 -type f -name '*.jar' -print0 | sort -z)

screened="${#downstream_projects[@]} out-of-family module names"
printf \
  'PASS: retained node runtime closure contains only the accepted node artifact family%s\n' \
  " (screened against $screened and the shaded fork/observability utilities)"
