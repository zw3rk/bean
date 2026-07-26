#!/usr/bin/env bash
# Verify and atomically extract one pinned node distribution into a new external directory.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
VERIFIER="$ROOT/scripts/verify-local-node-distribution.sh"
SOURCE_SHA=
REPOSITORY=
OUTPUT=

usage() {
  printf '%s\n' \
    'usage: scripts/extract-local-node-distribution.sh --source-sha COMMIT' \
    '       --repository DISTRIBUTION_REPOSITORY --output NEW_EXTERNAL_DIRECTORY'
}

while (($#)); do
  case "$1" in
    --source-sha)
      shift
      SOURCE_SHA=${1-}
      ;;
    --repository)
      shift
      REPOSITORY=${1-}
      ;;
    --output)
      shift
      OUTPUT=${1-}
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

remove_tree() {
  local path=$1
  [[ -d "$path" ]] || return 0
  chmod -R u+w "$path" 2>/dev/null || true
  rm -rf "$path"
}

[[ "$SOURCE_SHA" =~ ^[0-9a-f]{40}$ ]] \
  || fail "--source-sha must be one exact lowercase 40-hex commit"
[[ -n "$REPOSITORY" && -d "$REPOSITORY" ]] \
  || fail "--repository must name an existing directory"
[[ -n "$OUTPUT" ]] || fail "--output is required"

case "$OUTPUT" in
  */) OUTPUT=${OUTPUT%/} ;;
esac
if [[ "$OUTPUT" == /* ]]; then
  lexical_output=$OUTPUT
else
  lexical_output=$PWD/$OUTPUT
fi
case "$lexical_output" in
  "$ROOT"|"$ROOT"/*) fail "output target must be outside the source repository" ;;
esac
name=${OUTPUT##*/}
parent=${OUTPUT%/*}
[[ "$parent" != "$OUTPUT" ]] || parent=.
[[ -n "$name" && "$name" != "." && "$name" != ".." ]] || fail "unsafe output target"
[[ -d "$parent" ]] || fail "output parent does not exist: $parent"
parent=$(cd "$parent" && pwd -P)
OUTPUT="$parent/$name"
[[ ! -e "$OUTPUT" ]] || fail "output target already exists: $OUTPUT"
case "$OUTPUT" in
  "$ROOT"|"$ROOT"/*) fail "output target must be outside the source repository" ;;
esac

"$VERIFIER" --source-sha "$SOURCE_SHA" "$REPOSITORY" >/dev/null
ARCHIVE=$(sed -n 's/^archive=//p' "$REPOSITORY/provenance.properties")
STAGING=$(mktemp -d "$parent/.${name}.staging.XXXXXX")
installed=0
cleanup() {
  if [[ "$installed" -eq 0 && -d "$STAGING" ]]; then
    remove_tree "$STAGING"
  fi
}
trap cleanup EXIT
tar -xzf "$REPOSITORY/$ARCHIVE" -C "$STAGING"
BUNDLE="$STAGING/${ARCHIVE%.tar.gz}"
[[ -d "$BUNDLE" ]] || fail "verified archive lacks its immutable top-level directory"
mv "$BUNDLE" "$OUTPUT"
installed=1
remove_tree "$STAGING"

printf 'PASS: atomically extracted verified node distribution: %s\n' "$OUTPUT"
