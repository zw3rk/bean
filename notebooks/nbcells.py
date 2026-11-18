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
"""Cells shared by the walkthrough generators (notebooks/<name>.nb/notebook.py).

Conventions for every code cell (Bash kernel, the HOST's bash, which is 3.2 on macOS):
  * a cell that checks something runs its body in `( set -euo pipefail; … )`, so any failing
    command makes the cell's exit status, and therefore the cell, fail;
  * a cell that sets variables for later cells does so outside a subshell and ends with a check;
  * long waits are poll loops with an explicit deadline; background processes are stopped by pid;
  * the verifier's marker lines (BEAN_…) are printed only after the thing they claim was checked.
"""
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "scripts"))
from notebook_tool import write_notebook  # noqa: E402  (re-exported for the generators)

HARNESS_MD = r"""
## 0. A clean host environment

Jupyter itself may come from a Nix shell (`nix develop -c jupyter-lab` in this directory). That
shell provides **only** Jupyter and the Bash kernel. Nothing Bean needs, no JDK and no native
library, comes from it: this cell resets the environment to the host's own system directories, and
the Java cell checks that `java` resolves outside `/nix/store`.

`BEAN_WORK` is the scratch directory (default `~/bean-walkthrough`). `BEAN_EXTRA_PATH` keeps your
own tool directories on `PATH`, for example a JDK you unpacked yourself.
"""

HARNESS = r"""
export PATH=/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin
if [ -d /opt/homebrew/bin ]; then export PATH=/opt/homebrew/bin:$PATH; fi
unset JAVA_HOME BEAN_JAVA BEAN_JAVA_OPTS LD_LIBRARY_PATH DYLD_LIBRARY_PATH DYLD_FALLBACK_LIBRARY_PATH
# Your own tool directories (say, a JDK you unpacked yourself) go in BEAN_EXTRA_PATH.
if [ -n "${BEAN_EXTRA_PATH:-}" ]; then export PATH="$BEAN_EXTRA_PATH:$PATH"; fi
case "$(uname -s)-$(uname -m)" in
  Linux-x86_64) PLATFORM=linux-x86_64 ;;
  Linux-aarch64) PLATFORM=linux-aarch64 ;;
  Darwin-arm64) PLATFORM=darwin-aarch64 ;;
  *) PLATFORM=unsupported ;;
esac
REPO=$(cd ../.. && pwd)
export BEAN_WORK=${BEAN_WORK:-$HOME/bean-walkthrough}
mkdir -p "$BEAN_WORK"
SUM="sha256sum"; command -v sha256sum >/dev/null 2>&1 || SUM="shasum -a 256"
echo "platform=$PLATFORM  work=$BEAN_WORK  repo=$REPO"
echo "PATH=$PATH"
case ":$PATH:$LD_LIBRARY_PATH:" in
  *:/nix/store/*) echo "✗ the environment still points into /nix/store" >&2; false ;;
  *) [ "$PLATFORM" != unsupported ] && echo "BEAN_HARNESS_CLEAN platform=$PLATFORM" ;;
esac
"""

JAVA_MD = r"""
## 1. Install Java 25 with the system package manager

Bean needs a Java 25 (or newer) runtime; the package does not bundle one. Use the host's package
manager, as a user would:

| Host | Command |
|---|---|
| Debian/Ubuntu with `openjdk-25` | `sudo apt install openjdk-25-jre-headless` |
| other Debian/Ubuntu releases | `temurin-25-jre` from the [Adoptium apt repository](https://adoptium.net/installation/linux/) |
| macOS | `brew install openjdk@25` (keg-only: put its `bin` on `PATH`) |
| Windows | `winget install EclipseAdoptium.Temurin.25.JRE` |

The launcher takes `BEAN_JAVA`, else `$JAVA_HOME/bin/java`, else `java` on `PATH`. This
walkthrough uses `java` on `PATH`. It skips the install when a Java 25 is already there, unless
`BEAN_FORCE_JAVA_INSTALL=1` (CI sets it). If several runtimes are installed, it selects Java 25
with `update-alternatives`.
"""

JAVA = r"""
java_spec() { "$1" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.specification\.version = //p' | head -n 1; }
is25() { j=$(command -v java 2>/dev/null) || return 1; v=$(java_spec "$j"); v=${v#1.}; [ -n "$v" ] && [ "$v" -ge 25 ] 2>/dev/null; }
# BEAN_FORCE_JAVA_INSTALL=1 installs even when a Java 25 is present (CI images carry their own JDKs,
# and the point is the package manager's).
if is25 && [ -z "${BEAN_FORCE_JAVA_INSTALL:-}" ]; then
  echo "a Java 25+ runtime is already on PATH: $(command -v java)"
elif [ "$(uname -s)" = Darwin ]; then
  HOMEBREW_NO_AUTO_UPDATE=1 brew install openjdk@25
  export PATH="$(brew --prefix openjdk@25)/bin:$PATH"
else
  sudo apt-get update -qq
  if apt-cache policy openjdk-25-jre-headless 2>/dev/null | grep -q 'Candidate: [0-9]'; then
    sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends openjdk-25-jre-headless
  else
    echo "this release has no openjdk-25 package: using the Adoptium apt repository"
    if ! grep -rqs 'packages.adoptium.net' /etc/apt/sources.list /etc/apt/sources.list.d/; then
      sudo apt-get install -y -qq --no-install-recommends ca-certificates curl gnupg
      sudo install -d -m 0755 /etc/apt/keyrings
      curl -fsSL https://packages.adoptium.net/artifactory/api/gpg/key/public | gpg --dearmor | sudo tee /etc/apt/keyrings/adoptium.gpg >/dev/null
      echo "deb [signed-by=/etc/apt/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb $(. /etc/os-release && echo "$VERSION_CODENAME") main" | sudo tee /etc/apt/sources.list.d/adoptium.list >/dev/null
    fi
    sudo apt-get update -qq
    sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends temurin-25-jre
  fi
  # Several runtimes on one host (CI images carry their own): make 25 the `java` on PATH.
  if ! is25; then
    for candidate in /usr/lib/jvm/java-25-openjdk-*/bin/java /usr/lib/jvm/temurin-25-jre*/bin/java; do
      [ -x "$candidate" ] && sudo update-alternatives --set java "$candidate" && break
    done
  fi
fi
hash -r
JAVA_BIN=$(command -v java)
JAVA_REAL=$(readlink -f "$JAVA_BIN" 2>/dev/null || echo "$JAVA_BIN")
java -version 2>&1
echo "java on PATH: $JAVA_BIN -> $JAVA_REAL"
case "$JAVA_REAL" in
  /nix/store/*) echo "✗ java resolves into /nix/store" >&2; false ;;
  *) is25 && echo "BEAN_JAVA_OK java=$JAVA_REAL spec=$(java_spec "$JAVA_BIN")" ;;
esac
"""

PACKAGE_MD = r"""
## 2. Get the release package

Each release has, per platform, one archive and four metadata files named with the platform as a
prefix (`<platform>-sha256sums.tsv`, `-sbom.cdx.json`, `-provenance.properties`,
`-contents.sha256.tsv`). Point `BEAN_PACKAGE` at a directory holding them (a CI artifact, a
local build from `scripts/stage-local-node-distribution.sh`), or set `BEAN_RELEASE_TAG` to
download them from the GitHub release.
"""

PACKAGE = r"""
if [ -n "${BEAN_PACKAGE:-}" ]; then
  PKG=$(cd "$BEAN_PACKAGE" && pwd)
elif [ -n "${BEAN_RELEASE_TAG:-}" ]; then
  PKG=$BEAN_WORK/package-$BEAN_RELEASE_TAG
  mkdir -p "$PKG"
  base="https://github.com/zw3rk/bean/releases/download/$BEAN_RELEASE_TAG"
  curl -fsSL -o "$PKG/$PLATFORM-sha256sums.tsv" "$base/$PLATFORM-sha256sums.tsv"
  for f in $(awk -F'\t' 'NR > 1 { print $1 }' "$PKG/$PLATFORM-sha256sums.tsv"); do
    case "$f" in *.tar.gz) target=$f ;; *) target=$PLATFORM-$f ;; esac
    curl -fsSL -o "$PKG/$target" "$base/$target"
  done
else
  PKG=
fi
ARCHIVE=$( [ -n "$PKG" ] && cd "$PKG" && ls cardano-bean-node-*-"$PLATFORM".tar.gz 2>/dev/null | head -n 1 )
VERSION=${ARCHIVE#cardano-bean-node-}
VERSION=${VERSION%-$PLATFORM.tar.gz}
[ -n "$PKG" ] && ls -l "$PKG"
echo "archive=$ARCHIVE version=$VERSION"
[ -n "$ARCHIVE" ] || { echo "✗ set BEAN_PACKAGE (a directory with the release files) or BEAN_RELEASE_TAG" >&2; false; }
"""

VERIFY_MD = r"""
## 3. Verify the checksums and unpack

`<platform>-sha256sums.tsv` lists the archive and the metadata files under their unprefixed names.
Each check must print `<file>: OK`.
"""

VERIFY = r"""
( set -euo pipefail
  cd "$PKG"
  awk -F'\t' -v f="$ARCHIVE" '$1 == f { print $2 "  " $1 }' "$PLATFORM-sha256sums.tsv" | $SUM -c -
  for meta in contents.sha256.tsv provenance.properties sbom.cdx.json; do
    expected=$(awk -F'\t' -v f="$meta" '$1 == f { print $2 }' "$PLATFORM-sha256sums.tsv")
    actual=$($SUM "$PLATFORM-$meta" | cut -d' ' -f1)
    [ -n "$expected" ] && [ "$expected" = "$actual" ] || { echo "✗ $PLATFORM-$meta: checksum mismatch" >&2; exit 1; }
    echo "$PLATFORM-$meta: OK"
  done
  rm -rf "$BEAN_WORK/cardano-bean-node-$VERSION-$PLATFORM"
  tar -xzf "$ARCHIVE" -C "$BEAN_WORK"
  echo "BEAN_SHA256_OK archive=$ARCHIVE"
)
BEAN_HOME=$BEAN_WORK/cardano-bean-node-$VERSION-$PLATFORM
export PATH="$BEAN_HOME/bin:$PATH"
ls "$BEAN_HOME" && command -v cardano-bean
"""

PORTABLE_MD = r"""
## 4. Portability check

`scripts/check-distribution-portable.sh` (from this repository) fails on any `/nix/store` string in
any file, jars unpacked included, and on a native library that needs anything beyond the OS base
libraries (glibc ≤ 2.35 on Linux, libSystem on macOS).
"""

PORTABLE = r"""
"$REPO/scripts/check-distribution-portable.sh" "$BEAN_HOME"
"""


def common_cells():
    return [
        ("markdown", "harness-md", HARNESS_MD),
        ("code", "harness", HARNESS),
        ("markdown", "java-md", JAVA_MD),
        ("code", "java", JAVA),
        ("markdown", "package-md", PACKAGE_MD),
        ("code", "package", PACKAGE),
        ("markdown", "verify-md", VERIFY_MD),
        ("code", "verify", VERIFY),
        ("markdown", "portable-md", PORTABLE_MD),
        ("code", "portable", PORTABLE),
    ]


def main(build_cells):
    """`python3 notebook.py [OUT.ipynb]` writes the notebook (default: its committed path)."""
    def run(default_path):
        out = sys.argv[1] if len(sys.argv) > 1 else default_path
        write_notebook(build_cells(), out)
    return run
