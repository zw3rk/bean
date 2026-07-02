#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

fixture="$TMP/repo"
mkdir -p "$fixture/scripts" "$fixture/fake-bin" "$fixture/fake-jdk/bin" "$fixture/fake-lib"
cp "$ROOT/scripts/make-dist-index.sh" "$fixture/scripts/make-dist-index.sh"

cat >"$fixture/fake-bin/gradle" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
mkdir -p bean-index/build/install/bean-index/lib
printf 'fake jar\n' > bean-index/build/install/bean-index/lib/bean-index-test.jar
FAKE
chmod +x "$fixture/fake-bin/gradle"

cat >"$fixture/fake-jdk/bin/java" <<'FAKE'
#!/usr/bin/env bash
printf 'fake java\n'
FAKE
chmod +x "$fixture/fake-jdk/bin/java"
printf 'libsodium alias\n' >"$fixture/fake-lib/libsodium.so.23"
printf 'blst\n' >"$fixture/fake-lib/libblst.so"
printf 'secp\n' >"$fixture/fake-lib/libsecp256k1.so"
printf 'stdcxx\n' >"$fixture/fake-lib/libstdc++.so.6"

(
  cd "$fixture"
  PATH="$fixture/fake-bin:$PATH" \
    JAVA_HOME="$fixture/fake-jdk" \
    LD_LIBRARY_PATH="$fixture/fake-lib" \
    BEAN_DIST_OS_OVERRIDE=linux \
    BEAN_DIST_ARCH_OVERRIDE=x86_64 \
    scripts/make-dist-index.sh >"$TMP/output.log"
)

bundle="$fixture/dist/cardano-bean-index-dev-linux-x86_64"
test -x "$bundle/bin/bean-index"
test -s "$bundle/lib/bean-index-test.jar"
test -s "$bundle/lib-native/libsodium.23.so"
test -s "$bundle/lib-native/libblst.so"
test -s "$bundle/lib-native/libsecp256k1.so"
test -s "$bundle/lib-native/libstdc++.so.6"
grep -F 'libsodium alias' "$bundle/lib-native/libsodium.23.so" >/dev/null
grep -F 'libsodium.23.so (libsodium.so.23)' "$TMP/output.log" >/dev/null
# shellcheck disable=SC2016  # literal grep: the launcher contains the unexpanded $HERE/$EXT text
grep -F 'cardano.bean.libsodium.path="$HERE/lib-native/libsodium.23.$EXT"' "$bundle/bin/bean-index" >/dev/null

echo "make-dist-index native lib alias test ok"
