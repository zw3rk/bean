#!/usr/bin/env bash
#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# Build one deterministic bean node distribution tarball:
#   bean-<version>-<system>.tar.gz
# from the node-app installDist jars bound to --source-sha via -PbeanCutSha.
#
# Layout inside the tarball (no top-level directory):
#   bin/cardano-bean   the launcher (scripts/distribution/cardano-bean.sh, version substituted)
#   lib/*.jar           the exact installDist runtime jars
#   LICENSE, NOTICE, THIRD-PARTY-NOTICES.md, README.md
#
# The tarball is architecture-neutral (jars only; no natives): the same bytes run anywhere a
# Java 25 runtime exists. Native libraries are supplied by the consumer — the nix bean-node
# package symlinks them from nixpkgs (see nix/bean-packages.nix). <system> only names which
# platform entry of nix/bean-release.json the tarball fills.
#
# Determinism: sorted entry order, uid/gid 0, fixed mtime (the --source-sha commit date), and
# gzip without timestamps, all assembled by python3 (reproducible across GNU/BSD tar).
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
SOURCE_SHA=
VERSION_OVERRIDE=
SYSTEM=
OUTPUT_DIR=
JARS=
GRADLE=gradle
ALLOW_DIRTY=0
VERSION_PATTERN='^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$'

usage() {
  printf '%s\n' \
    'usage: scripts/make-bean-dist-tarball.sh --source-sha COMMIT --system SYSTEM --output-dir DIR' \
    '       [--jars PREBUILT_INSTALLDIST_LIB] [--gradle GRADLE_EXECUTABLE]' \
    '       [--allow-dirty] [--version X.Y.Z[-suffix]]' \
    '  SYSTEM: aarch64-darwin | x86_64-linux | aarch64-linux (names the release entry)' \
    '  --jars: node-app/build/install/node-app/lib from a build of the same sha and version' \
    '          (default: build it here with :node-app:installDist -PbeanCutSha=COMMIT)' \
    '  --allow-dirty: proceed when the tree has uncommitted changes (records them in the' \
    '          tarball README and prints them; the jars must still be version-bound to' \
    '          --source-sha). Without it the tree must be clean.'
}

while (($#)); do
  case "$1" in
    --source-sha) shift; SOURCE_SHA=${1-} ;;
    --version) shift; VERSION_OVERRIDE=${1-} ;;
    --system) shift; SYSTEM=${1-} ;;
    --output-dir) shift; OUTPUT_DIR=${1-} ;;
    --jars) shift; JARS=${1-} ;;
    --gradle) shift; GRADLE=${1-} ;;
    --allow-dirty) ALLOW_DIRTY=1 ;;
    -h|--help) usage; exit 0 ;;
    *) printf '✗ unknown argument: %s\n' "$1" >&2; usage >&2; exit 2 ;;
  esac
  shift
done

fail() { printf '✗ %s\n' "$*" >&2; exit 1; }

[[ "$SOURCE_SHA" =~ ^[0-9a-f]{40}$ ]] \
  || fail "--source-sha must be one exact lowercase 40-hex commit"
[[ -z "$VERSION_OVERRIDE" || "$VERSION_OVERRIDE" =~ $VERSION_PATTERN ]] \
  || fail "--version must match $VERSION_PATTERN"
case "$SYSTEM" in
  aarch64-darwin|x86_64-linux|aarch64-linux) ;;
  *) fail "--system must be one of: aarch64-darwin x86_64-linux aarch64-linux" ;;
esac
[[ -n "$OUTPUT_DIR" ]] || fail "--output-dir is required"
mkdir -p "$OUTPUT_DIR"
OUTPUT_DIR=$(cd "$OUTPUT_DIR" && pwd -P)

HEAD=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}")
[[ "$SOURCE_SHA" == "$HEAD" ]] || fail "source SHA does not equal checked-out HEAD ($HEAD)"
DIRTY=$(git -C "$ROOT" status --porcelain || true)
if [[ -n "$DIRTY" ]]; then
  ((ALLOW_DIRTY)) || {
    printf '✗ source repository is not clean (pass --allow-dirty to proceed):\n%s\n' "$DIRTY" >&2
    exit 1
  }
  printf '⚠ proceeding with uncommitted changes (--allow-dirty):\n%s\n' "$DIRTY" >&2
fi

VERSION=${VERSION_OVERRIDE:-"0.1.0-cut.${SOURCE_SHA:0:12}"}
EPOCH=$(git -C "$ROOT" show -s --format=%ct "$SOURCE_SHA")

cd "$ROOT"
if [[ -n "$JARS" ]]; then
  [[ -d "$JARS" ]] || fail "--jars must name an existing directory"
  DISTLIB=$(cd "$JARS" && pwd -P)
else
  command -v "$GRADLE" >/dev/null 2>&1 || fail "Gradle is unavailable; run inside the Nix dev shell"
  [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]] \
    || fail "JAVA_HOME is unavailable; run inside the Nix dev shell"
  "$GRADLE" --no-daemon -PbeanCutSha="$SOURCE_SHA" ${VERSION_OVERRIDE:+-PbeanVersion="$VERSION_OVERRIDE"} :node-app:installDist --max-workers=1 --console=plain
  DISTLIB="$ROOT/node-app/build/install/node-app/lib"
fi
[[ -d "$DISTLIB" ]] || fail "node-app installDist produced no runtime lib directory"
[[ -f "$DISTLIB/node-app-$VERSION.jar" ]] \
  || fail "the runtime jars are not version $VERSION (no node-app-$VERSION.jar in $DISTLIB)"

WORK=$(mktemp -d "${OUTPUT_DIR}/.bean-dist-work.XXXXXX")
cleanup() { chmod -R u+w "$WORK" 2>/dev/null || true; rm -rf "$WORK"; }
trap cleanup EXIT
BUNDLE="$WORK/bundle"
mkdir -p "$BUNDLE/bin" "$BUNDLE/lib"

while IFS= read -r jar; do
  install -m 0444 "$jar" "$BUNDLE/lib/${jar##*/}"
done < <(find "$DISTLIB" -maxdepth 1 -type f -name '*.jar' | sort)

install -m 0444 "$ROOT/LICENSE" "$BUNDLE/LICENSE"
install -m 0444 "$ROOT/NOTICE" "$BUNDLE/NOTICE"
install -m 0444 "$ROOT/legal/THIRD-PARTY-NOTICES.md" "$BUNDLE/THIRD-PARTY-NOTICES.md"
sed "s/@VERSION@/$VERSION/g" "$ROOT/scripts/distribution/cardano-bean.sh" >"$BUNDLE/bin/cardano-bean"
chmod 0555 "$BUNDLE/bin/cardano-bean"

{
  printf '# cardano-bean node %s — %s\n\n' "$VERSION" "$SYSTEM"
  printf 'Architecture-neutral CUT-04 runtime (jars + launcher; no JDK, no natives).\n'
  printf 'Needs Java 25+: BEAN_JAVA, else JAVA_HOME, else java on PATH.\n'
  printf 'Native libraries (libsodium, blst, secp256k1) are supplied by the consumer:\n'
  printf 'the nix bean-node package links them from nixpkgs into lib-native/.\n\n'
  printf 'source-sha: %s\n' "$SOURCE_SHA"
  if [[ -n "$DIRTY" ]]; then
    printf '\nBuilt with uncommitted changes present (--allow-dirty):\n\n```\n%s\n```\n' "$DIRTY"
  fi
} >"$BUNDLE/README.md"

TARBALL="$OUTPUT_DIR/bean-$VERSION-$SYSTEM.tar.gz"
python3 - "$BUNDLE" "$TARBALL" "$EPOCH" <<'EOF'
import gzip, os, sys, tarfile
src, out, epoch = sys.argv[1], sys.argv[2], int(sys.argv[3])
names = []
for root, dirs, files in os.walk(src):
    dirs.sort()
    for f in sorted(files):
        names.append(os.path.join(root, f))
with open(out, 'wb') as raw:
    with gzip.GzipFile(filename='', mode='wb', compresslevel=9, mtime=0, fileobj=raw) as gz:
        with tarfile.open(fileobj=gz, mode='w', format=tarfile.PAX_FORMAT) as tar:
            for path in names:
                arc = os.path.relpath(path, src)
                ti = tar.gettarinfo(path, arcname=arc)
                ti.uid = ti.gid = 0
                ti.uname = ti.gname = ''
                ti.mtime = epoch
                ti.pax_headers = {}
                with open(path, 'rb') as f:
                    tar.addfile(ti, f)
EOF

SHA=$(python3 -c 'import hashlib,sys; print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "$TARBALL")
SIZE=$(wc -c <"$TARBALL" | tr -d ' ')
printf 'PASS: %s (%s bytes, sha256 %s)\n' "$TARBALL" "$SIZE" "$SHA"
