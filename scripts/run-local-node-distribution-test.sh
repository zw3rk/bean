#!/usr/bin/env bash
# zw3rk producer proof: stage, verify, extract, and native-smoke the pinned node distribution.
#
# usage: scripts/run-local-node-distribution-test.sh --natives PORTABLE_NATIVES_DIRECTORY
#   (the output of scripts/build-portable-natives.sh for this host's platform). The launcher runs
#   on the Java found by BEAN_JAVA / JAVA_HOME / PATH, so export BEAN_JAVA to test a non-Nix JDK.
set -euo pipefail
[[ "${1-}" == --natives && -n "${2-}" ]] || {
  printf 'usage: scripts/run-local-node-distribution-test.sh --natives DIR\n' >&2
  exit 2
}
NATIVES=$2

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
STAGER="$ROOT/scripts/stage-local-node-distribution.sh"
VERIFIER="$ROOT/scripts/verify-local-node-distribution.sh"
EXTRACTOR="$ROOT/scripts/extract-local-node-distribution.sh"
SOURCE_SHA=$(git -C "$ROOT" rev-parse HEAD)
VERSION="0.1.0-cut.${SOURCE_SHA:0:12}"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-node-distribution-system-test.XXXXXX")
REPOSITORY="$TMP/repository"
EXTRACTED="$TMP/extracted"

cleanup() {
  chmod -R u+w "$TMP" 2>/dev/null || true
  rm -rf "$TMP"
}
trap cleanup EXIT

[[ -z "$(git -C "$ROOT" status --porcelain)" ]] || {
  printf '✗ source repository must be clean for the pinned distribution system test\n' >&2
  exit 1
}

"$STAGER" --source-sha "$SOURCE_SHA" --output "$REPOSITORY" --natives "$NATIVES"
"$VERIFIER" --source-sha "$SOURCE_SHA" "$REPOSITORY"
"$EXTRACTOR" --source-sha "$SOURCE_SHA" --repository "$REPOSITORY" --output "$EXTRACTED"

help_output=$("$EXTRACTED/bin/cardano-bean" --help)
[[ "$help_output" == *"$VERSION"* ]] || {
  printf '✗ distribution help omits exact version %s\n' "$VERSION" >&2
  exit 1
}
[[ "$help_output" == *"local-n2c"* ]] || {
  printf '✗ distribution help omits local-n2c mode\n' >&2
  exit 1
}
"$EXTRACTED/bin/cardano-bean" native-smoke
"$ROOT/scripts/check-distribution-portable.sh" "$EXTRACTED"

archive=$(sed -n 's/^archive=//p' "$REPOSITORY/provenance.properties")
archive_sha=$(
  perl -MDigest::SHA=sha256_hex -0777 -ne 'print sha256_hex($_)' "$REPOSITORY/$archive"
)
ledger_sha=$(
  perl -MDigest::SHA=sha256_hex -0777 -ne 'print sha256_hex($_)' \
    "$REPOSITORY/sha256sums.tsv"
)
printf 'PASS: pinned zw3rk node distribution producer/native smoke (%s; archive %s; ledger %s)\n' \
  "$VERSION" "$archive_sha" "$ledger_sha"
