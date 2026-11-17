#!/usr/bin/env bash
# Verify and atomically extract one pinned node distribution into a new external directory.
set -euo pipefail

case "${BASH_SOURCE[0]}" in
  /dev/fd/*)
    ROOT=${BEAN_SPLIT_SOURCE_DATA_ROOT:?bound source-data root is required}
    VERIFIER=${BEAN_SPLIT_TOOL_VERIFY_NODE_DISTRIBUTION:?bound node verifier is required}
    ;;
  *)
    ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
    VERIFIER="$ROOT/scripts/verify-local-node-distribution.sh"
    ;;
esac
SOURCE_SHA=
VERSION_OVERRIDE=
VERSION_PATTERN='^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$'
REPOSITORY=
OUTPUT=

usage() {
  printf '%s\n' \
    'usage: scripts/extract-local-node-distribution.sh --source-sha COMMIT' \
    '       --repository DISTRIBUTION_REPOSITORY --output NEW_EXTERNAL_DIRECTORY' \
    '       [--version X.Y.Z[-suffix]]'
}

while (($#)); do
  case "$1" in
    --version)
      shift
      VERSION_OVERRIDE=${1-}
      ;;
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
REPOSITORY=$(cd "$REPOSITORY" && pwd -P)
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

SNAPSHOT=$(mktemp -d "$parent/.${name}.repository.XXXXXX")
chmod 0700 "$SNAPSHOT"
STAGING=
installed=0
cleanup() {
  remove_tree "$SNAPSHOT"
  if [[ "$installed" -eq 0 && -n "$STAGING" && -d "$STAGING" ]]; then
    remove_tree "$STAGING"
  fi
}
trap cleanup EXIT

copy_snapshot_file() {
  local relative=$1
  [[ -f "$REPOSITORY/$relative" && ! -L "$REPOSITORY/$relative" ]] \
    || fail "distribution repository entry is not a regular file: $relative"
  install -m 0400 "$REPOSITORY/$relative" "$SNAPSHOT/$relative"
}

copy_snapshot_file provenance.properties
OS=$(sed -n 's/^os=//p' "$SNAPSHOT/provenance.properties")
ARCH=$(sed -n 's/^arch=//p' "$SNAPSHOT/provenance.properties")
ARCHIVE=$(sed -n 's/^archive=//p' "$SNAPSHOT/provenance.properties")
[[ "$OS" == "darwin" || "$OS" == "linux" || "$OS" == "windows" ]] || fail "invalid provenance OS"
[[ "$ARCH" == "aarch64" || "$ARCH" == "x86_64" ]] \
  || fail "invalid provenance architecture"
VERSION=${VERSION_OVERRIDE:-"0.1.0-cut.${SOURCE_SHA:0:12}"}
[[ -z "$VERSION_OVERRIDE" || "$VERSION_OVERRIDE" =~ $VERSION_PATTERN ]] \
  || fail "--version must match $VERSION_PATTERN"
ARCHIVE_EXT=$([[ "$OS" == "windows" ]] && printf zip || printf tar.gz)
EXPECTED_ARCHIVE="cardano-bean-node-$VERSION-$OS-$ARCH.$ARCHIVE_EXT"
[[ "$ARCHIVE" == "$EXPECTED_ARCHIVE" ]] || fail "provenance archive name mismatch"

expected_files=$(
  printf '%s\n' "$ARCHIVE" contents.sha256.tsv provenance.properties sbom.cdx.json sha256sums.tsv \
    | sort
)
actual_files=$(find "$REPOSITORY" -mindepth 1 -maxdepth 1 -type f -exec basename {} \; | sort)
[[ "$actual_files" == "$expected_files" ]] \
  || fail "distribution repository contains missing or unallowlisted files"
if find "$REPOSITORY" -mindepth 1 -maxdepth 1 ! -type f -print -quit | grep -q .; then
  fail "distribution repository contains an unallowlisted non-file entry"
fi
for relative in "$ARCHIVE" contents.sha256.tsv sbom.cdx.json sha256sums.tsv; do
  copy_snapshot_file "$relative"
done

bash "$VERIFIER" ${VERSION_OVERRIDE:+--version "$VERSION_OVERRIDE"} --source-sha "$SOURCE_SHA" "$SNAPSHOT" >/dev/null
ARCHIVE=$(sed -n 's/^archive=//p' "$SNAPSHOT/provenance.properties")
STAGING=$(mktemp -d "$parent/.${name}.staging.XXXXXX")
if [[ "$ARCHIVE_EXT" == zip ]]; then
  python3 -I "$ROOT/scripts/distribution-zip.py" extract "$SNAPSHOT/$ARCHIVE" "$STAGING"
else
  tar -xzf "$SNAPSHOT/$ARCHIVE" -C "$STAGING"
fi
BUNDLE="$STAGING/${ARCHIVE%."$ARCHIVE_EXT"}"
[[ -d "$BUNDLE" ]] || fail "verified archive lacks its immutable top-level directory"
mv "$BUNDLE" "$OUTPUT"
installed=1
remove_tree "$STAGING"
remove_tree "$SNAPSHOT"

printf 'PASS: atomically extracted verified node distribution: %s\n' "$OUTPUT"
