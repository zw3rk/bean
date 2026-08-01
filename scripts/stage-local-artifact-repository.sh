#!/usr/bin/env bash
# Build the accepted family in fixed staging, verify it, then install one disposable repository.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
CHECKER="$ROOT/scripts/check-local-artifact-publication.sh"
GENERATOR="$ROOT/scripts/generate-local-artifact-evidence.sh"
VERIFIER="$ROOT/scripts/verify-local-artifact-repository.sh"
SOURCE_SHA=
OUTPUT=
GRADLE=gradle

usage() {
  printf '%s\n' \
    'usage: scripts/stage-local-artifact-repository.sh --source-sha COMMIT' \
    '       --output NEW_DIRECTORY [--gradle GRADLE_EXECUTABLE]'
}

while (($#)); do
  case "$1" in
    --source-sha)
      shift
      SOURCE_SHA=${1-}
      ;;
    --output)
      shift
      OUTPUT=${1-}
      ;;
    --gradle)
      shift
      GRADLE=${1-}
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

[[ "$SOURCE_SHA" =~ ^[0-9a-f]{40}$ ]] \
  || fail "--source-sha must be one exact lowercase 40-hex commit"
[[ -n "$OUTPUT" ]] || fail "--output is required"
[[ -n "$GRADLE" ]] || fail "--gradle must not be empty"

case "$OUTPUT" in
  */)
    OUTPUT=${OUTPUT%/}
    ;;
esac
if [[ "$OUTPUT" == /* ]]; then
  lexical_output=$OUTPUT
else
  lexical_output=$PWD/$OUTPUT
fi
case "$lexical_output" in
  "$ROOT"|"$ROOT"/*)
    fail "output target must be outside the source repository"
    ;;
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
  "$ROOT"|"$ROOT"/*)
    fail "output target must be outside the source repository"
    ;;
esac

HEAD=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}")
[[ "$SOURCE_SHA" == "$HEAD" ]] || fail "source SHA does not equal checked-out HEAD"
[[ -z "$(git -C "$ROOT" status --porcelain)" ]] \
  || fail "source repository must be clean before artifact staging"
"$CHECKER" "$ROOT" >/dev/null

(
  cd "$ROOT"
  "$GRADLE" --no-daemon -PbeanCutSha="$SOURCE_SHA" \
    cleanCut04LocalArtifactStaging cut04PublishLocalArtifacts \
    --max-workers=1 --console=plain
)

BUILD_REPOSITORY="$ROOT/build/cut04/maven-staging"
[[ -d "$BUILD_REPOSITORY" ]] || fail "Gradle did not create the fixed CUT-04 staging repository"
find "$BUILD_REPOSITORY" -type f -name 'maven-metadata*.xml*' -delete

STAGING=$(mktemp -d "$parent/.${name}.staging.XXXXXX")
installed=0
cleanup() {
  if [[ "$installed" -eq 0 && -d "$STAGING" ]]; then
    rm -rf "$STAGING"
  fi
}
trap cleanup EXIT

cp -R "$BUILD_REPOSITORY/." "$STAGING/"
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$STAGING" >/dev/null
"$VERIFIER" --source-sha "$SOURCE_SHA" "$STAGING" >/dev/null
mv "$STAGING" "$OUTPUT"
installed=1

printf 'PASS: atomically staged disposable local artifact repository: %s\n' "$OUTPUT"
