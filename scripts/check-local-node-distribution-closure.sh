#!/usr/bin/env bash
# Reject operator/fork-analysis implementations from the retained node runtime closure.
set -euo pipefail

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

listing=$(mktemp "${TMPDIR:-/tmp}/bean-node-closure.XXXXXX")
trap 'rm -f "$listing"' EXIT

while IFS= read -r -d '' jar_path; do
  jar_name=${jar_path##*/}
  case "$jar_name" in
    node-ops-forge*.jar|bean-commons*.jar)
      fail "forbidden module JAR: $jar_name"
      ;;
  esac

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

printf 'PASS: retained node runtime closure excludes split operator utilities\n'
