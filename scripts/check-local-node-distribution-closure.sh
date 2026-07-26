#!/usr/bin/env bash
# Reject operator/fork-analysis implementations from the retained node runtime closure.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
INVENTORY="$ROOT/config/architecture/module-layers.tsv"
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
[[ -f "$INVENTORY" ]] || fail "missing authoritative module-layer inventory"

declare -A downstream_seen=()
downstream_projects=()
add_downstream_project() {
  local project=$1
  [[ -z "${downstream_seen[$project]+x}" ]] || return 0
  downstream_seen["$project"]=1
  downstream_projects+=("$project")
}
while IFS=$'\t' read -r project _ owner _; do
  [[ "$project" != "project" ]] || continue
  case "$owner" in
    bitgongjakso|kalxas) add_downstream_project "$project" ;;
  esac
done <"$INVENTORY"
# These LEAN-05 projects are forward-declared until its ordered inventory update lands. Once it
# does, the deduplication above makes the inventory authoritative without changing this gate.
add_downstream_project node-ops-forge
add_downstream_project node-ops-perf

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

printf \
  'PASS: retained node runtime closure excludes all %d Bitgong/Kalxas project JARs and shaded split utilities\n' \
  "${#downstream_projects[@]}"
