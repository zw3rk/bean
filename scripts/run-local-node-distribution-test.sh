#!/usr/bin/env bash
# Stage, verify, extract, native-smoke, and N2C-fuzz the pinned node distribution without a network.
set -euo pipefail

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

"$STAGER" --source-sha "$SOURCE_SHA" --output "$REPOSITORY"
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

cd "$ROOT"
gradle --no-daemon :tx-fuzzer:distributionTest \
  -PnodeDistribution="$EXTRACTED" --max-workers=1 --console=plain

archive=$(sed -n 's/^archive=//p' "$REPOSITORY/provenance.properties")
archive_sha=$(
  perl -MDigest::SHA=sha256_hex -0777 -ne 'print sha256_hex($_)' "$REPOSITORY/$archive"
)
ledger_sha=$(
  perl -MDigest::SHA=sha256_hex -0777 -ne 'print sha256_hex($_)' \
    "$REPOSITORY/sha256sums.tsv"
)
printf 'PASS: pinned node distribution system test (%s; archive %s; ledger %s)\n' \
  "$VERSION" "$archive_sha" "$ledger_sha"
