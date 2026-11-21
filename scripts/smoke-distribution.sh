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
# Install-test smoke for an UNPACKED Linux/macOS node distribution, run on a host whose Java 25 came
# from the OS package manager (CI install-test jobs; also handy by hand):
#   1. bin/cardano-bean --help prints the exact version, --version too;
#   2. native-smoke prints NODE_DISTRIBUTION_NATIVE_OK (all three bundled libraries load);
#   3. local-n2c serves a temporary N2C socket and query-tip, a separate client process, gets the
#      tip (the origin: local-n2c has no chain) over that socket;
#   4. with no Java reachable (BEAN_JAVA and JAVA_HOME unset, PATH without java) the launcher exits
#      non-zero with the install instructions.
# Every step is bounded; the local-n2c server is stopped by its pid.
#
# usage: scripts/smoke-distribution.sh UNPACKED_DIR EXPECTED_VERSION
set -euo pipefail
DIR=$(cd "${1:?usage: smoke-distribution.sh UNPACKED_DIR EXPECTED_VERSION}" && pwd -P)
VERSION=${2:?usage: smoke-distribution.sh UNPACKED_DIR EXPECTED_VERSION}
LAUNCHER="$DIR/bin/cardano-bean"
WORK=$(mktemp -d "${TMPDIR:-/tmp}/bean-smoke.XXXXXX")
server=
cleanup() {
  [[ -z "$server" ]] || kill "$server" 2>/dev/null || true
  rm -rf "$WORK"
}
trap cleanup EXIT
fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

help=$("$LAUNCHER" --help)
printf '%s\n' "$help"
[[ "$help" == *"cardano-bean node distribution $VERSION"* ]] || fail "--help does not print version $VERSION"
[[ "$("$LAUNCHER" --version)" == "cardano-bean $VERSION" ]] || fail "--version does not print $VERSION"
printf 'BEAN_SMOKE_HELP_OK version=%s\n' "$VERSION"

smoke=$("$LAUNCHER" native-smoke)
printf '%s\n' "$smoke"
[[ "$smoke" == *NODE_DISTRIBUTION_NATIVE_OK* ]] || fail "native-smoke did not print NODE_DISTRIBUTION_NATIVE_OK"

# A short socket path: AF_UNIX paths are limited to ~104 bytes.
socket="$WORK/n2c.sock"
"$LAUNCHER" local-n2c --socket "$socket" --magic 2 >"$WORK/local-n2c.log" 2>&1 &
server=$!
for _ in $(seq 1 120); do
  grep -q 'serving N2C' "$WORK/local-n2c.log" 2>/dev/null && break
  kill -0 "$server" 2>/dev/null || { cat "$WORK/local-n2c.log" >&2; fail "local-n2c exited early"; }
  sleep 0.5
done
grep -q 'serving N2C' "$WORK/local-n2c.log" || { cat "$WORK/local-n2c.log" >&2; fail "local-n2c did not start within 60 s"; }
cat "$WORK/local-n2c.log"
tip=$("$LAUNCHER" query-tip --socket "$socket" --magic 2)
printf '%s\n' "$tip"
[[ "$tip" == "N2C_TIP origin" ]] || fail "query-tip over the local-n2c socket returned: $tip"
kill "$server"
wait "$server" 2>/dev/null || true
server=
printf 'BEAN_SMOKE_LOCAL_N2C_OK\n'

# No Java at all: a PATH holding only the tools the launcher itself needs, without any java.
nojava="$WORK/nojava-bin"
mkdir "$nojava"
for tool in bash env cat dirname uname sed head tr; do
  ln -s "$(command -v "$tool")" "$nojava/$tool"
done
set +e
out=$(env -u BEAN_JAVA -u JAVA_HOME PATH="$nojava" "$LAUNCHER" native-smoke 2>&1)
status=$?
set -e
printf '%s\n' "$out"
((status != 0)) || fail "the launcher succeeded without any Java"
[[ "$out" == *"needs Java 25 or newer"* && "$out" == *"apt install openjdk-25-jre-headless"* ]] \
  || fail "the launcher's no-Java message lacks the install instructions"
printf 'BEAN_SMOKE_NO_JAVA_OK exit=%s\n' "$status"
printf 'PASS: distribution smoke (%s)\n' "$VERSION"
