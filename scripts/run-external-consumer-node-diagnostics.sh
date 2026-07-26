#!/usr/bin/env bash
# Compile the four supported facades from a fresh project against the staged artifact alone.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
STAGER="$ROOT/scripts/stage-local-artifact-repository.sh"
POLICY="$ROOT/scripts/check-node-diagnostics-supported-api.sh"
GRADLE=${GRADLE:-gradle}

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

[[ -x "$STAGER" && -x "$POLICY" ]] || fail "consumer prerequisites are not executable"
[[ -z "$(git -C "$ROOT" status --porcelain)" ]] \
  || fail "producer source tree must be clean for a standalone-consumer proof"
"$POLICY" "$ROOT"

SOURCE_SHA=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}")
VERSION="0.1.0-cut.${SOURCE_SHA:0:12}"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-external-consumer-node-diagnostics.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
FIXTURE="$TMP/fixture"
REPOSITORY="$TMP/repository"
cp -R "$ROOT/architecture-tests/external-consumer-node-diagnostics" "$FIXTURE"

"$STAGER" --source-sha "$SOURCE_SHA" --output "$REPOSITORY" --gradle "$GRADLE"

GRADLE_USER_HOME="$TMP/gradle-home"
export GRADLE_USER_HOME
[[ -z "$(find "$GRADLE_USER_HOME" -mindepth 1 -print -quit 2>/dev/null)" ]] \
  || fail "consumer cache is not empty"
"$GRADLE" \
  --project-dir "$FIXTURE" \
  --no-daemon \
  --offline \
  --max-workers=1 \
  "-Pzw3rkCutRepository=$REPOSITORY" \
  "-Pzw3rkCutVersion=$VERSION" \
  clean compileJava verifyCompileClasspath

printf 'PASS: standalone node-diagnostics consumer compiled against %s alone\n' "$VERSION"
