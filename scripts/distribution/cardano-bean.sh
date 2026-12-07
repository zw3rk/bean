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
# cardano-bean node distribution launcher (Linux, macOS). The stager substitutes the version.
# It runs on a Java 25 or newer runtime, found in this order: $BEAN_JAVA, then the bundled
# standalone runtime/bin/java when this is a -standalone distribution, then
# $JAVA_HOME/bin/java, then `java` on PATH. Native libraries come from lib-native/ beside it.
set -euo pipefail
VERSION='@VERSION@'
HERE=$(cd "$(dirname "$0")/.." && pwd -P)
EXT=$([[ "$(uname -s)" == Darwin ]] && printf dylib || printf so)
MIN_JAVA=25

usage() {
  printf 'cardano-bean node distribution %s\n' "$VERSION"
  cat <<'USAGE'
usage:
  cardano-bean --help | --version
  cardano-bean native-smoke
  cardano-bean local-n2c [--socket PATH] [--magic N]
  cardano-bean query-tip --socket PATH [--magic N]
  cardano-bean mithril-download --network NETWORK [--db DIR]
  cardano-bean [run-node] <FullNodeMain arguments...>   (run-node --help lists them)

Needs Java 25 or newer: $BEAN_JAVA, else the bundled runtime/bin/java (-standalone),
else $JAVA_HOME/bin/java, else java on PATH.
JVM options (heap, system properties) go in $BEAN_JAVA_OPTS, for example BEAN_JAVA_OPTS=-Xmx5g.
local-n2c starts only a temporary Unix-domain N2C server; it opens no external network connection.
USAGE
}

install_help() {
  cat >&2 <<'HELP'
Install a Java 25 runtime with your system's package manager, then run cardano-bean again:
  Debian/Ubuntu:  sudo apt install openjdk-25-jre-headless
                  or, from the Adoptium apt repository (https://adoptium.net/installation/linux/):
                  sudo apt install temurin-25-jre
  macOS:          brew install openjdk@25   (then export JAVA_HOME="$(brew --prefix openjdk@25)")
                  or: brew install --cask temurin@25
  Windows:        winget install EclipseAdoptium.Temurin.25.JRE
To use a specific runtime, set BEAN_JAVA to its java executable or JAVA_HOME to its home.
HELP
}

no_java() {
  printf '✗ cardano-bean needs Java %s or newer: %s\n' "$MIN_JAVA" "$1" >&2
  install_help
  exit 3
}

find_java() {
  local candidate source major
  if [[ -n "${BEAN_JAVA:-}" ]]; then
    candidate=$BEAN_JAVA source='$BEAN_JAVA'
  elif [[ -x "$HERE/runtime/bin/java" ]]; then
    candidate=$HERE/runtime/bin/java source='$APP_HOME/runtime/bin/java'
  elif [[ -n "${JAVA_HOME:-}" ]]; then
    candidate=$JAVA_HOME/bin/java source='$JAVA_HOME/bin/java'
  else
    candidate=$(command -v java 2>/dev/null || true) source='java on PATH'
  fi
  [[ -n "$candidate" ]] || no_java "no Java runtime found (BEAN_JAVA and JAVA_HOME unset, no java on PATH)"
  [[ -x "$candidate" ]] || no_java "$source is not an executable: $candidate"
  # java.specification.version is "25" on every vendor's 25 (and "1.8" on Java 8). macOS ships a
  # /usr/bin/java stub that fails here when no JDK is installed, which lands in the same message.
  major=$("$candidate" -XshowSettings:properties -version 2>&1 \
    | sed -n 's/^ *java\.specification\.version = //p' | head -n 1 | tr -d '\r')
  major=${major#1.}
  [[ "$major" =~ ^[0-9]+$ ]] || no_java "$source ($candidate) did not report a Java version"
  ((major >= MIN_JAVA)) || no_java "$source ($candidate) is Java $major"
  JAVA=$candidate
}

case "${1-}" in
  -h|--help)
    usage
    exit 0
    ;;
  --version)
    printf 'cardano-bean %s\n' "$VERSION"
    exit 0
    ;;
  native-smoke) shift; MAIN=com.zw3rk.bean.node.NodeDistributionNativeSmokeMain ;;
  local-n2c) shift; MAIN=com.zw3rk.bean.node.localclient.LocalNodeMain ;;
  query-tip) shift; MAIN=com.zw3rk.bean.node.localclient.NodeTipQueryMain ;;
  mithril-download) shift; MAIN=com.zw3rk.bean.node.SnapshotMain ;;
  run-node) shift; MAIN=com.zw3rk.bean.node.FullNodeMain ;;
  *) MAIN=com.zw3rk.bean.node.FullNodeMain ;;
esac

find_java
java_opts=()
if [[ -n "${BEAN_JAVA_OPTS:-}" ]]; then
  read -r -a java_opts <<<"$BEAN_JAVA_OPTS"
fi
# -XX:-UseBASE64Intrinsics: CVE-2026-114938 (HotSpot Base64 intrinsic overflow, x86-64 AVX-512 VBMI).
# Bean decodes Base64 only at startup, from operator files, so this costs nothing measurable; it
# precedes BEAN_JAVA_OPTS, so an operator can re-enable it there. Drop it once the JDK floor is fixed.
exec "$JAVA" --enable-native-access=ALL-UNNAMED \
  --add-exports=java.base/sun.net.dns=ALL-UNNAMED \
  -XX:-UseBASE64Intrinsics \
  ${java_opts[@]+"${java_opts[@]}"} \
  -Dcardano.bean.libsodium.path="$HERE/lib-native/libsodium.$EXT" \
  -Dcardano.bean.libblst.path="$HERE/lib-native/libblst.$EXT" \
  -Dcardano.bean.libsecp256k1.path="$HERE/lib-native/libsecp256k1.$EXT" \
  -cp "$HERE/lib/*" "$MAIN" "$@"
