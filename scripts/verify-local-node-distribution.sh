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

# The standalone sibling is optional; when declared, its archive, its contents ledger and its
# module list must all agree, so a half-present standalone edition fails closed either way.
STANDALONE_ARCHIVE=$(sed -n 's/^standalone_archive=//p' "$REPOSITORY/provenance.properties")
STANDALONE_MODULES=$(sed -n 's/^standalone_java_modules=//p' "$REPOSITORY/provenance.properties")
STANDALONE_CONTENTS=standalone-contents.sha256.tsv
STANDALONE=0
if [[ -n "$STANDALONE_ARCHIVE" || -n "$STANDALONE_MODULES" ]]; then
  [[ -n "$STANDALONE_ARCHIVE" && -n "$STANDALONE_MODULES" ]] \
    || fail "standalone provenance is incomplete (standalone_archive without standalone_java_modules or vice versa)"
  [[ "$STANDALONE_MODULES" =~ ^[a-z][a-z0-9._]*(,[a-z][a-z0-9._]*)*$ ]] \
    || fail "standalone provenance names no valid Java module list"
  EXPECTED_STANDALONE="cardano-bean-node-$VERSION-$OS-$ARCH-standalone.$ARCHIVE_EXT"
  [[ "$STANDALONE_ARCHIVE" == "$EXPECTED_STANDALONE" ]] \
    || fail "provenance standalone archive name mismatch"
  [[ -f "$REPOSITORY/$STANDALONE_ARCHIVE" ]] \
    || fail "missing standalone node distribution archive: $STANDALONE_ARCHIVE"
  [[ -f "$REPOSITORY/$STANDALONE_CONTENTS" ]] \
    || fail "missing standalone payload checksum ledger: $STANDALONE_CONTENTS"
  STANDALONE=1
fi

expected_files=$(
  {
    printf '%s\n' "$ARCHIVE" contents.sha256.tsv provenance.properties sbom.cdx.json sha256sums.tsv
    if ((STANDALONE)); then
      printf '%s\n' "$STANDALONE_ARCHIVE" "$STANDALONE_CONTENTS"
    fi
  } | sort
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
if ((STANDALONE)); then
  for required in "$STANDALONE_ARCHIVE" "$STANDALONE_CONTENTS"; do
    [[ -n "${CHECKED[$required]+x}" ]] \
      || fail "distribution checksum ledger omits: $required"
  done
  [[ "${#CHECKED[@]}" -eq 6 ]] || fail "distribution checksum ledger contains extra rows"
else
  [[ "${#CHECKED[@]}" -eq 4 ]] || fail "distribution checksum ledger contains extra rows"
fi

TOP="${ARCHIVE%."$ARCHIVE_EXT"}"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-node-distribution-verify.XXXXXX")
TMP_STANDALONE=
trap 'remove_tree "$TMP"; remove_tree "${TMP_STANDALONE:-}"' EXIT

# Unpacks one distribution archive with the same guarantees for tar.gz and zip: every entry under
# the one top-level directory, no absolute path, no `..`, no symlink, no non-file member.
unpack_archive() {
  local archive_path=$1 top_name=$2 dest_dir=$3
  mkdir -p "$dest_dir"
  if [[ "$ARCHIVE_EXT" == zip ]]; then
    # Same guarantees as the tar checks below, for the Windows zip: every entry under the one
    # top-level directory, no absolute path, no `..`, no symlink.
    python3 -I "$ROOT/scripts/distribution-zip.py" check "$archive_path" "$top_name" \
      || fail "node distribution archive contains an unsafe path or a forbidden archive member type"
    python3 -I "$ROOT/scripts/distribution-zip.py" extract "$archive_path" "$dest_dir"
  else
    if ! gzip -t "$archive_path"; then
      fail "node distribution archive is not valid gzip"
    fi
    if ! tar -tzf "$archive_path" \
      | perl -ne '
          chomp;
          $bad = 1 if m{\A/} || m{(?:\A|/)[.][.](?:/|\z)} || index($_, "\0") >= 0;
          END { exit($bad ? 1 : 0) }
        '; then
      fail "node distribution archive contains an unsafe path"
    fi
    if ! tar -tvzf "$archive_path" \
      | awk 'substr($0, 1, 1) !~ /^[-d]$/ { bad = 1 } END { exit bad }'; then
      fail "node distribution archive contains a forbidden archive member type"
    fi
    tar -xzf "$archive_path" -C "$dest_dir"
  fi
  [[ -d "$dest_dir/$top_name" ]] || fail "archive lacks its exact immutable top-level directory"
  if find "$dest_dir" -mindepth 1 -maxdepth 1 ! -name "$top_name" -print -quit | grep -q .; then
    fail "archive contains more than one top-level entry"
  fi
  if find "$dest_dir/$top_name" -type l -print -quit | grep -q .; then
    fail "node distribution archive contains a symlink"
  fi
}

unpack_archive "$REPOSITORY/$ARCHIVE" "$TOP" "$TMP"
BUNDLE="$TMP/$TOP"
GENERATOR_EXTRA_ARGS=()
if ((STANDALONE)); then
  STANDALONE_TOP="$TOP-standalone"
  TMP_STANDALONE=$(mktemp -d "${TMPDIR:-/tmp}/bean-node-distribution-verify-standalone.XXXXXX")
  unpack_archive "$REPOSITORY/$STANDALONE_ARCHIVE" "$STANDALONE_TOP" "$TMP_STANDALONE"
  GENERATOR_EXTRA_ARGS=(--standalone-bundle "$TMP_STANDALONE/$STANDALONE_TOP" --standalone-modules "$STANDALONE_MODULES")
fi

bash "$GENERATOR" --check ${VERSION_OVERRIDE:+--version "$VERSION_OVERRIDE"} --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
  --bundle "$BUNDLE" --repository "$REPOSITORY" ${GENERATOR_EXTRA_ARGS[@]+"${GENERATOR_EXTRA_ARGS[@]}"} >/dev/null

printf 'PASS: verified pinned local node distribution (%s, %s/%s)\n' \
  "$VERSION" "$OS" "$ARCH"
