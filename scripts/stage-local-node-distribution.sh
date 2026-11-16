#!/usr/bin/env bash
# Build and atomically install one pinned node distribution repository outside the checkout.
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

usage() {
  printf '%s\n' \
    'usage: scripts/stage-local-node-distribution.sh --source-sha COMMIT' \
    '       --output NEW_EXTERNAL_DIRECTORY [--gradle GRADLE_EXECUTABLE]' \
    '       [--allow-missing-live-fixes] [--version X.Y.Z[-suffix]]'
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
command -v "$GRADLE" >/dev/null 2>&1 || fail "Gradle is unavailable; run inside the Nix dev shell"
[[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]] \
  || fail "JAVA_HOME is unavailable; run inside the Nix dev shell"
NAME_TOOL=$([[ "$(uname -s)" == "Darwin" ]] && printf otool || printf readelf)
command -v "$NAME_TOOL" >/dev/null 2>&1 \
  || fail "$NAME_TOOL is unavailable; it reads each native library's declared install name/SONAME"

case "$(uname -s)" in
  Darwin) OS=darwin ;;
  Linux) OS=linux ;;
  *) fail "unsupported distribution OS: $(uname -s)" ;;
esac
case "$(uname -m)" in
  arm64|aarch64) ARCH=aarch64 ;;
  x86_64|amd64) ARCH=x86_64 ;;
  *) fail "unsupported distribution architecture: $(uname -m)" ;;
esac
EXT=$([[ "$OS" == "darwin" ]] && printf dylib || printf so)
for variable in CARDANO_BEAN_LIBSODIUM CARDANO_BEAN_LIBBLST CARDANO_BEAN_LIBSECP256K1; do
  [[ -n "${!variable:-}" && -d "${!variable}" ]] \
    || fail "$variable must name its pinned Nix library directory"
done

cd "$ROOT"
# -PbeanCutSha binds the jars to $SOURCE_SHA. Without it build.gradle.kts falls back to
# 0.0.0-unpublished while VERSION below, the archive name and provenance.properties are all derived
# from --source-sha regardless — so the bundle would CLAIM a cut it does not contain.
"$GRADLE" --no-daemon -PbeanCutSha="$SOURCE_SHA" ${VERSION_OVERRIDE:+-PbeanVersion="$VERSION_OVERRIDE"} :node-app:installDist --max-workers=1 --console=plain
DISTLIB="$ROOT/node-app/build/install/node-app/lib"
[[ -d "$DISTLIB" ]] || fail "node-app installDist produced no runtime lib directory"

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
if ! find "$BUNDLE/lib" -maxdepth 1 -type f -name 'node-app*.jar' -print -quit | grep -q .; then
  fail "node-app installDist omitted its application jar"
fi

# The declared install name (Mach-O LC_ID_DYLIB) / SONAME (ELF DT_SONAME) of a shared library —
# the versioned name a consumer resolves it by, e.g. libsodium.23.dylib for libsodium.dylib. Empty
# when the library declares none.
declared_native_name() {
  local file=$1
  if [[ "$OS" == "darwin" ]]; then
    otool -D "$file" | sed -n '2p'
  else
    readelf -d "$file" | sed -n 's/.*SONAME.*\[\(.*\)\].*/\1/p'
  fi
}

# Install one required library under its linker name AND under every other name the pinned Nix
# directory publishes for the same file. Upstream ships those aliases as symlinks
# (libsodium.dylib -> libsodium.23.dylib), but the distribution archive forbids symlinks, so each
# alias is staged as its own regular file. Without them a launcher pointed at the library's declared
# install name finds nothing and the bundle cannot start a node.
copy_required_native() {
  local directory=$1
  local pattern=$2
  local destination=$3
  local source target candidate name declared
  source=$(find -L "$directory" -maxdepth 1 -type f -name "$pattern" | sort | head -n 1)
  [[ -n "$source" ]] || fail "required native library is absent: $pattern in $directory"
  # Shared libraries stay executable, exactly as the pinned Nix libraries are (0555); the mode is
  # recorded in the contents ledger, so a 0444 install would be shipped as evidence.
  install -m 0555 "$source" "$BUNDLE/lib-native/$destination"
  target=$(readlink -f "$source")
  while IFS= read -r candidate; do
    [[ "$(readlink -f "$candidate")" == "$target" ]] || continue
    name=${candidate##*/}
    [[ ! -e "$BUNDLE/lib-native/$name" ]] || continue
    install -m 0555 "$candidate" "$BUNDLE/lib-native/$name"
  done < <(find "$directory" -maxdepth 1 \( -type f -o -type l \) -name "lib*.$EXT*" | sort)
  declared=$(declared_native_name "$BUNDLE/lib-native/$destination")
  if [[ -n "$declared" ]]; then
    [[ -f "$BUNDLE/lib-native/${declared##*/}" ]] \
      || fail "bundle omits the declared name of $destination: ${declared##*/}"
  fi
}
copy_required_native "$CARDANO_BEAN_LIBSODIUM" "libsodium.$EXT" "libsodium.$EXT"
copy_required_native "$CARDANO_BEAN_LIBBLST" "libblst.$EXT" "libblst.$EXT"
copy_required_native "$CARDANO_BEAN_LIBSECP256K1" "libsecp256k1.$EXT" "libsecp256k1.$EXT"

JDK_HOME=$(cd "$(dirname "$(readlink -f "$JAVA_HOME/bin/java")")/.." && pwd -P)
cp -RL "$JDK_HOME" "$BUNDLE/jdk"

# Apache-2.0 section 4(a)/(d) and the bundled components' own terms: the License, the NOTICE and the
# third-party notices travel at the distribution root. The JDK keeps its own jdk/legal and jdk/NOTICE.
install -m 0444 "$ROOT/LICENSE" "$BUNDLE/LICENSE"
install -m 0444 "$ROOT/NOTICE" "$BUNDLE/NOTICE"
install -m 0444 "$ROOT/legal/THIRD-PARTY-NOTICES.md" "$BUNDLE/THIRD-PARTY-NOTICES.md"

VERSION=${VERSION_OVERRIDE:-"0.1.0-cut.${SOURCE_SHA:0:12}"}
{
  printf '%s\n' '#!/usr/bin/env bash' 'set -euo pipefail'
  printf 'VERSION=%q\n' "$VERSION"
  cat <<'LAUNCH'
HERE=$(cd "$(dirname "$0")/.." && pwd -P)
EXT=$([[ "$(uname -s)" == Darwin ]] && printf dylib || printf so)
usage() {
  printf 'cardano-bean node distribution %s\n' "$VERSION"
  cat <<'USAGE'
usage:
  cardano-bean --help
  cardano-bean native-smoke
  cardano-bean local-n2c [--socket PATH] [--magic N]
  cardano-bean [run-node] <FullNodeMain arguments...>

local-n2c starts only a temporary Unix-domain N2C server; it opens no external network connection.
USAGE
}
case "${1-}" in
  -h|--help)
    usage
    exit 0
    ;;
  native-smoke)
    shift
    MAIN=com.zw3rk.bean.node.NodeDistributionNativeSmokeMain
    ;;
  local-n2c)
    shift
    MAIN=com.zw3rk.bean.node.localclient.LocalNodeMain
    ;;
  run-node)
    shift
    MAIN=com.zw3rk.bean.node.FullNodeMain
    ;;
  *)
    MAIN=com.zw3rk.bean.node.FullNodeMain
    ;;
esac
java_opts=()
if [[ -n "${BEAN_JAVA_OPTS:-}" ]]; then
  read -r -a java_opts <<<"$BEAN_JAVA_OPTS"
fi
exec "$HERE/jdk/bin/java" --enable-native-access=ALL-UNNAMED \
  --add-exports=java.base/sun.net.dns=ALL-UNNAMED \
  "${java_opts[@]}" \
  -Dcardano.bean.libsodium.path="$HERE/lib-native/libsodium.$EXT" \
  -Dcardano.bean.libblst.path="$HERE/lib-native/libblst.$EXT" \
  -Dcardano.bean.libsecp256k1.path="$HERE/lib-native/libsecp256k1.$EXT" \
  -cp "$HERE/lib/*" "$MAIN" "$@"
LAUNCH
} >"$BUNDLE/bin/cardano-bean"
chmod 0555 "$BUNDLE/bin/cardano-bean"

cat >"$BUNDLE/README.md" <<EOF
# cardano-bean node $VERSION — $OS/$ARCH

Pinned, self-contained local CUT-04 node distribution (licensed Apache-2.0: see LICENSE, NOTICE and
THIRD-PARTY-NOTICES.md). It contains the exact runtime jars, Temurin
JDK, libsodium-vrf, blst, libsecp256k1, and launcher recorded by the adjacent provenance, CycloneDX
SBOM, and SHA-256 ledgers.

Run \`bin/cardano-bean --help\` for the distribution modes. The \`local-n2c\` mode is a local-only
Unix-socket harness and makes no external network connection.

Authority: LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08.
EOF

bash "$GENERATOR" --write ${VERSION_OVERRIDE:+--version "$VERSION_OVERRIDE"} --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
  --bundle "$BUNDLE" --repository "$STAGING"
bash "$VERIFIER" ${VERSION_OVERRIDE:+--version "$VERSION_OVERRIDE"} --source-sha "$SOURCE_SHA" "$STAGING" >/dev/null
mv "$STAGING" "$OUTPUT"
installed=1

printf 'PASS: atomically staged pinned node distribution repository: %s\n' "$OUTPUT"
