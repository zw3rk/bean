#!/usr/bin/env bash
# Verify one pinned CUT-04 node distribution repository without trusting its archive contents.
set -euo pipefail

case "${BASH_SOURCE[0]}" in
  /dev/fd/*)
    ROOT=${BEAN_SPLIT_SOURCE_DATA_ROOT:?bound source-data root is required}
    GENERATOR=${BEAN_SPLIT_TOOL_GENERATE_NODE_EVIDENCE:?bound node generator is required}
    ;;
  *)
    ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
    GENERATOR="$ROOT/scripts/generate-local-node-distribution-evidence.sh"
    ;;
esac
SOURCE_SHA=
VERSION_OVERRIDE=
VERSION_PATTERN='^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$'
REPOSITORY=

usage() {
  printf '%s\n' \
    'usage: scripts/verify-local-node-distribution.sh --source-sha COMMIT [--version X.Y.Z[-suffix]] REPOSITORY'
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
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      printf '✗ unknown argument: %s\n' "$1" >&2
      exit 2
      ;;
    *)
      [[ -z "$REPOSITORY" ]] || {
        printf '✗ only one repository path is allowed\n' >&2
        exit 2
      }
      REPOSITORY=$1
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
HEAD=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "verifier source checkout has no exact HEAD commit"
[[ "$SOURCE_SHA" == "$HEAD" ]] \
  || fail "source SHA does not equal verifier checkout HEAD"
[[ -z "$(git -C "$ROOT" status --porcelain --untracked-files=all)" ]] \
  || fail "verifier source checkout must be clean"
[[ -n "$REPOSITORY" && -d "$REPOSITORY" ]] \
  || fail "repository must be an existing directory"
REPOSITORY=$(cd "$REPOSITORY" && pwd -P)
VERSION=${VERSION_OVERRIDE:-"0.1.0-cut.${SOURCE_SHA:0:12}"}
[[ -z "$VERSION_OVERRIDE" || "$VERSION_OVERRIDE" =~ $VERSION_PATTERN ]] \
  || fail "--version must match $VERSION_PATTERN"

for evidence in provenance.properties sbom.cdx.json contents.sha256.tsv sha256sums.tsv; do
  [[ -f "$REPOSITORY/$evidence" ]] || fail "missing distribution evidence: $evidence"
done
grep -Fxq "source_sha=$SOURCE_SHA" "$REPOSITORY/provenance.properties" \
  || fail "provenance source SHA mismatch"
grep -Fxq "version=$VERSION" "$REPOSITORY/provenance.properties" \
  || fail "provenance version mismatch"
grep -Fxq 'authority=LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08' \
  "$REPOSITORY/provenance.properties" || fail "local-only authority marker missing"
grep -Fxq 'platform_matrix=OPEN_D08_MACOS_AARCH64_LINUX_X86_64_LINUX_AARCH64_WINDOWS_X86_64' \
  "$REPOSITORY/provenance.properties" || fail "open D08 platform marker missing"

OS=$(sed -n 's/^os=//p' "$REPOSITORY/provenance.properties")
ARCH=$(sed -n 's/^arch=//p' "$REPOSITORY/provenance.properties")
ARCHIVE=$(sed -n 's/^archive=//p' "$REPOSITORY/provenance.properties")
[[ "$OS" == "darwin" || "$OS" == "linux" || "$OS" == "windows" ]] || fail "invalid provenance OS"
[[ "$ARCH" == "aarch64" || "$ARCH" == "x86_64" ]] || fail "invalid provenance architecture"
ARCHIVE_EXT=$([[ "$OS" == "windows" ]] && printf zip || printf tar.gz)
EXPECTED_ARCHIVE="cardano-bean-node-$VERSION-$OS-$ARCH.$ARCHIVE_EXT"
[[ "$ARCHIVE" == "$EXPECTED_ARCHIVE" ]] || fail "provenance archive name mismatch"
[[ -f "$REPOSITORY/$ARCHIVE" ]] || fail "missing node distribution archive: $ARCHIVE"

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

declare -A CHECKED=()
while IFS=$'\t' read -r relative expected; do
  [[ "$relative" == "path" ]] && continue
  [[ "$relative" =~ ^[A-Za-z0-9._-]+$ ]] || fail "unsafe checksum-ledger path"
  [[ -f "$REPOSITORY/$relative" ]] \
    || fail "distribution checksum mismatch: $relative is missing"
  actual=$(perl -MDigest::SHA=sha256_hex -0777 -ne 'print sha256_hex($_)' \
    "$REPOSITORY/$relative")
  [[ "$actual" == "$expected" ]] || fail "distribution checksum mismatch: $relative"
  CHECKED["$relative"]=1
done <"$REPOSITORY/sha256sums.tsv"
for required in "$ARCHIVE" contents.sha256.tsv provenance.properties sbom.cdx.json; do
  [[ -n "${CHECKED[$required]+x}" ]] \
    || fail "distribution checksum ledger omits: $required"
done
[[ "${#CHECKED[@]}" -eq 4 ]] || fail "distribution checksum ledger contains extra rows"

TOP="${ARCHIVE%."$ARCHIVE_EXT"}"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-node-distribution-verify.XXXXXX")
trap 'remove_tree "$TMP"' EXIT
if [[ "$ARCHIVE_EXT" == zip ]]; then
  # Same guarantees as the tar checks below, for the Windows zip: every entry under the one
  # top-level directory, no absolute path, no `..`, no symlink.
  python3 -I "$ROOT/scripts/distribution-zip.py" check "$REPOSITORY/$ARCHIVE" "$TOP" \
    || fail "node distribution archive contains an unsafe path or a forbidden archive member type"
  python3 -I "$ROOT/scripts/distribution-zip.py" extract "$REPOSITORY/$ARCHIVE" "$TMP"
else
  if ! gzip -t "$REPOSITORY/$ARCHIVE"; then
    fail "node distribution archive is not valid gzip"
  fi
  if ! tar -tzf "$REPOSITORY/$ARCHIVE" \
    | perl -ne '
        chomp;
        $bad = 1 if m{\A/} || m{(?:\A|/)[.][.](?:/|\z)} || index($_, "\0") >= 0;
        END { exit($bad ? 1 : 0) }
      '; then
    fail "node distribution archive contains an unsafe path"
  fi
  if ! tar -tvzf "$REPOSITORY/$ARCHIVE" \
    | awk 'substr($0, 1, 1) !~ /^[-d]$/ { bad = 1 } END { exit bad }'; then
    fail "node distribution archive contains a forbidden archive member type"
  fi
  tar -xzf "$REPOSITORY/$ARCHIVE" -C "$TMP"
fi
BUNDLE="$TMP/$TOP"
[[ -d "$BUNDLE" ]] || fail "archive lacks its exact immutable top-level directory"
if find "$TMP" -mindepth 1 -maxdepth 1 ! -name "$TOP" -print -quit | grep -q .; then
  fail "archive contains more than one top-level entry"
fi
if find "$BUNDLE" -type l -print -quit | grep -q .; then
  fail "node distribution archive contains a symlink"
fi

bash "$GENERATOR" --check ${VERSION_OVERRIDE:+--version "$VERSION_OVERRIDE"} --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
  --bundle "$BUNDLE" --repository "$REPOSITORY" >/dev/null

printf 'PASS: verified pinned local node distribution (%s, %s/%s)\n' \
  "$VERSION" "$OS" "$ARCH"
