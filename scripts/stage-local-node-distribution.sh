#!/usr/bin/env bash
# Build and atomically install one pinned node distribution repository outside the checkout.
#
# The distribution is portable: it bundles NO JDK (it runs on a system-installed Java 25+, which the
# launcher finds) and its native libraries come from scripts/build-portable-natives.sh (--natives),
# built without Nix and checked by scripts/check-distribution-portable.sh before staging. The jars
# are built here with Gradle (inside the Nix dev shell), or taken prebuilt from --jars (CI builds
# them once and assembles every platform from the same jars).
set -euo pipefail

case "${BASH_SOURCE[0]}" in
  /dev/fd/*)
    [[ -n "${BEAN_SPLIT_SOURCE_DATA_ROOT:-${BEAN_SPLIT_DESCRIPTOR_ROOT:-}}" ]] \
      || { printf 'descriptor-bound source root is missing\n' >&2; exit 1; }
    ROOT=${BEAN_SPLIT_SOURCE_DATA_ROOT:-$BEAN_SPLIT_DESCRIPTOR_ROOT}
    unset BEAN_SPLIT_DESCRIPTOR_ROOT
    source_tool_bound=1
    ;;
  *)
    ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
    source_tool_bound=0
    ;;
esac
if ((source_tool_bound == 1)); then
  GENERATOR=${BEAN_SPLIT_TOOL_GENERATE_NODE_EVIDENCE:?bound node generator is required}
  VERIFIER=${BEAN_SPLIT_TOOL_VERIFY_NODE_DISTRIBUTION:?bound node verifier is required}
else
  GENERATOR="$ROOT/scripts/generate-local-node-distribution-evidence.sh"
  VERIFIER="$ROOT/scripts/verify-local-node-distribution.sh"
fi
SOURCE_SHA=
VERSION_OVERRIDE=
VERSION_PATTERN='^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$'
OUTPUT=
GRADLE=gradle
ALLOW_MISSING_LIVE_FIXES=0
NATIVES=
JARS=

usage() {
  printf '%s\n' \
    'usage: scripts/stage-local-node-distribution.sh --source-sha COMMIT' \
    '       --output NEW_EXTERNAL_DIRECTORY --natives PORTABLE_NATIVES_DIRECTORY' \
    '       [--jars PREBUILT_INSTALLDIST_LIB] [--gradle GRADLE_EXECUTABLE]' \
    '       [--allow-missing-live-fixes] [--version X.Y.Z[-suffix]]' \
    '  --natives: the output of scripts/build-portable-natives.sh; its platform is the package platform' \
    '  --jars: node-app/build/install/node-app/lib from a build of the same sha and version'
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
    --output)
      shift
      OUTPUT=${1-}
      ;;
    --gradle)
      shift
      GRADLE=${1-}
      ;;
    --natives)
      shift
      NATIVES=${1-}
      ;;
    --jars)
      shift
      JARS=${1-}
      ;;
    --allow-missing-live-fixes)
      # Deliberate historical builds only (bisect, pre-fix benchmark). Loud, per-invocation, and
      # never the default — see scripts/check-required-fix-ancestry.sh for the full argument.
      ALLOW_MISSING_LIVE_FIXES=1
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
[[ -z "$VERSION_OVERRIDE" || "$VERSION_OVERRIDE" =~ $VERSION_PATTERN ]] \
  || fail "--version must match $VERSION_PATTERN"
[[ -n "$OUTPUT" ]] || fail "--output is required"
[[ -n "$GRADLE" ]] || fail "--gradle must not be empty"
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

HEAD=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}")
[[ "$SOURCE_SHA" == "$HEAD" ]] || fail "source SHA does not equal checked-out HEAD"
[[ -z "$(git -C "$ROOT" status --porcelain)" ]] \
  || fail "source repository must be clean before node distribution staging"

# Required-fix ancestry guard (2026-08-30 incident): the closure fixes shipped absent for four
# days across at least five bundles because nothing checked that --source-sha CONTAINED the
# commits known to be live-critical. Fails the build, before any build work, naming each missing
# commit; --allow-missing-live-fixes is the explicit, loud, per-invocation bypass for a
# deliberate historical build.
ANCESTRY_GUARD="$ROOT/scripts/check-required-fix-ancestry.sh"
REQUIRED_FIX_LIST="$ROOT/scripts/required-fix-commits.txt"
[[ -f "$ANCESTRY_GUARD" ]] || fail "missing required-fix ancestry guard: $ANCESTRY_GUARD"
[[ -f "$REQUIRED_FIX_LIST" ]] || fail "missing required-fix commit list: $REQUIRED_FIX_LIST"
ancestry_args=(--repo "$ROOT" --source-sha "$SOURCE_SHA" --list "$REQUIRED_FIX_LIST")
if ((ALLOW_MISSING_LIVE_FIXES)); then
  ancestry_args+=(--allow-missing)
fi
bash "$ANCESTRY_GUARD" "${ancestry_args[@]}" \
  || fail "required live-fix commits are missing from $SOURCE_SHA — refusing to stage a distribution that would redeploy a known live incident (deliberate historical build: --allow-missing-live-fixes)"
[[ -n "$NATIVES" && -f "$NATIVES/natives.properties" && -d "$NATIVES/lib-native" ]] \
  || fail "--natives must name a scripts/build-portable-natives.sh output (natives.properties, lib-native/)"
NATIVES=$(cd "$NATIVES" && pwd -P)
PLATFORM=$(sed -n 's/^platform=//p' "$NATIVES/natives.properties")
case "$PLATFORM" in
  linux-x86_64|linux-aarch64|darwin-aarch64|windows-x86_64) ;;
  *) fail "natives.properties names an unsupported platform: ${PLATFORM:-<none>}" ;;
esac
OS=${PLATFORM%-*}
ARCH=${PLATFORM#*-}
case "$OS" in
  darwin) EXT=dylib ;;
  linux) EXT=so ;;
  windows) EXT=dll ;;
esac
VERSION=${VERSION_OVERRIDE:-"0.1.0-cut.${SOURCE_SHA:0:12}"}

cd "$ROOT"
if [[ -n "$JARS" ]]; then
  [[ -d "$JARS" ]] || fail "--jars must name an existing directory"
  DISTLIB=$(cd "$JARS" && pwd -P)
else
  command -v "$GRADLE" >/dev/null 2>&1 || fail "Gradle is unavailable; run inside the Nix dev shell"
  [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]] \
    || fail "JAVA_HOME is unavailable; run inside the Nix dev shell"
  # -PbeanCutSha binds the jars to $SOURCE_SHA. Without it build.gradle.kts falls back to
  # 0.0.0-unpublished while VERSION, the archive name and provenance.properties are all derived from
  # --source-sha regardless — so the bundle would CLAIM a cut it does not contain.
  "$GRADLE" --no-daemon -PbeanCutSha="$SOURCE_SHA" ${VERSION_OVERRIDE:+-PbeanVersion="$VERSION_OVERRIDE"} :node-app:installDist --max-workers=1 --console=plain
  DISTLIB="$ROOT/node-app/build/install/node-app/lib"
fi
[[ -d "$DISTLIB" ]] || fail "node-app installDist produced no runtime lib directory"
# Prebuilt or not, the application jar must carry this exact version: that is what binds the jars
# to --source-sha / --version (installDist names it node-app-<version>.jar).
[[ -f "$DISTLIB/node-app-$VERSION.jar" ]] \
  || fail "the runtime jars are not version $VERSION (no node-app-$VERSION.jar in $DISTLIB)"

WORK=$(mktemp -d "$parent/.${name}.work.XXXXXX")
STAGING=$(mktemp -d "$parent/.${name}.staging.XXXXXX")
installed=0
cleanup() {
  remove_tree "$WORK"
  if [[ "$installed" -eq 0 && -d "$STAGING" ]]; then
    remove_tree "$STAGING"
  fi
}
trap cleanup EXIT
BUNDLE="$WORK/bundle"
mkdir -p "$BUNDLE/bin" "$BUNDLE/lib" "$BUNDLE/lib-native"

while IFS= read -r jar; do
  install -m 0444 "$jar" "$BUNDLE/lib/${jar##*/}"
done < <(find "$DISTLIB" -maxdepth 1 -type f -name '*.jar' | sort)

# The portable natives, exactly as built: the three libraries, the versioned alias names they
# declare (regular files; the archive forbids symlinks), and natives.properties, which names the
# pinned source archives and their sha256 for the provenance, the SBOM and the notices check.
while IFS= read -r native; do
  [[ -f "$native" && ! -L "$native" ]] || fail "portable native is not a regular file: $native"
  install -m 0555 "$native" "$BUNDLE/lib-native/${native##*/}"
done < <(find "$NATIVES/lib-native" -mindepth 1 -maxdepth 1 | sort)
install -m 0444 "$NATIVES/natives.properties" "$BUNDLE/lib-native/natives.properties"
for native in libsodium libblst libsecp256k1; do
  [[ -f "$BUNDLE/lib-native/$native.$EXT" ]] || fail "--natives lacks $native.$EXT"
done

# Apache-2.0 section 4(a)/(d) and the bundled components' own terms: the License, the NOTICE and the
# third-party notices travel at the distribution root.
install -m 0444 "$ROOT/LICENSE" "$BUNDLE/LICENSE"
install -m 0444 "$ROOT/NOTICE" "$BUNDLE/NOTICE"
install -m 0444 "$ROOT/legal/THIRD-PARTY-NOTICES.md" "$BUNDLE/THIRD-PARTY-NOTICES.md"

# The launchers are templates in scripts/distribution/; only the version is substituted.
launcher() {
  local template=$1 target=$2 mode=$3
  sed "s/@VERSION@/$VERSION/g" "$ROOT/scripts/distribution/$template" >"$BUNDLE/bin/$target"
  chmod "$mode" "$BUNDLE/bin/$target"
}
if [[ "$OS" == windows ]]; then
  launcher cardano-bean.cmd cardano-bean.cmd 0444
  launcher cardano-bean.ps1 cardano-bean.ps1 0444
  RUN='bin\cardano-bean.cmd'
else
  launcher cardano-bean.sh cardano-bean 0555
  RUN='bin/cardano-bean'
fi

cat >"$BUNDLE/README.md" <<README
# cardano-bean node $VERSION — $OS/$ARCH

Pinned local CUT-04 node distribution (licensed Apache-2.0: see LICENSE, NOTICE and
THIRD-PARTY-NOTICES.md). It contains the exact runtime jars, libsodium-vrf, blst, libsecp256k1
(lib-native/, built from the source archives named in lib-native/natives.properties) and the
launcher recorded by the adjacent provenance, CycloneDX SBOM and SHA-256 ledgers.

It needs a Java 25 (or newer) runtime from your system's package manager:

- Debian/Ubuntu: \`sudo apt install openjdk-25-jre-headless\` (or \`temurin-25-jre\` from the Adoptium apt repository)
- macOS: \`brew install openjdk@25\` and \`export JAVA_HOME="\$(brew --prefix openjdk@25)"\`, or \`brew install --cask temurin@25\`
- Windows: \`winget install EclipseAdoptium.Temurin.25.JRE\`

The launcher uses \`BEAN_JAVA\`, else \`JAVA_HOME\`, else \`java\` on PATH. Run \`$RUN --help\` for the
distribution modes. The \`local-n2c\` mode is a local-only N2C socket harness and makes no external
network connection.

Authority: LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08.
README

bash "$ROOT/scripts/check-distribution-portable.sh" "$BUNDLE" --quiet \
  || fail "the assembled bundle is not portable"
bash "$GENERATOR" --write ${VERSION_OVERRIDE:+--version "$VERSION_OVERRIDE"} --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
  --bundle "$BUNDLE" --repository "$STAGING"
bash "$VERIFIER" ${VERSION_OVERRIDE:+--version "$VERSION_OVERRIDE"} --source-sha "$SOURCE_SHA" "$STAGING" >/dev/null
mv "$STAGING" "$OUTPUT"
installed=1

printf 'PASS: atomically staged pinned node distribution repository: %s\n' "$OUTPUT"
