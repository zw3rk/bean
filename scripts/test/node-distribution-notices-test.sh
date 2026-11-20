#!/usr/bin/env bash
# Positive and negative fixtures for scripts/check-local-node-distribution-notices.sh.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
CHECKER="$ROOT/scripts/check-local-node-distribution-notices.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-node-notices-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
VERSION=0.1.0-cut.0123456789ab

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

expect_failure() {
  local label=$1
  local expected=$2
  shift 2
  local output
  if output=$("$@" 2>&1); then
    fail "$label unexpectedly passed"
  fi
  [[ "$output" == *"$expected"* ]] || fail "$label: expected '$expected' in: $output"
}

# A jar with one class; our jars also carry META-INF/LICENSE and NOTICE.
write_jar() {
  local archive=$1
  local ours=$2
  local input
  input=$(mktemp -d "$TMP/jar-input.XXXXXX")
  printf 'fixture\n' >"$input/Fixture.class"
  if [[ "$ours" == yes ]]; then
    mkdir -p "$input/META-INF"
    cp "$ROOT/LICENSE" "$ROOT/NOTICE" "$input/META-INF/"
  fi
  jar --create --file "$archive" --no-manifest --date=1980-01-01T00:00:02Z -C "$input" .
}

fresh_bundle() {
  local bundle="$TMP/$1"
  mkdir -p "$bundle/lib" "$bundle/lib-native"
  write_jar "$bundle/lib/node-app-$VERSION.jar" yes
  write_jar "$bundle/lib/commons-io-2.16.1.jar" no
  printf 'blst\n' >"$bundle/lib-native/libblst.dylib"
  printf 'sodium\n' >"$bundle/lib-native/libsodium.23.dylib"
  "$ROOT/scripts/test/write-natives-properties-fixture.sh" darwin-aarch64 "$bundle/lib-native/natives.properties"
  cp "$ROOT/LICENSE" "$ROOT/NOTICE" "$bundle/"
  cp "$ROOT/legal/THIRD-PARTY-NOTICES.md" "$bundle/"
  printf '%s\n' "$bundle"
}

write_sbom() {
  local file=$1
  local licenses=$2
  printf '{"bomFormat":"CycloneDX","metadata":{"component":{"name":"n","licenses":[{"license":{"id":"Apache-2.0"}}]}},"components":[{"name":"a.jar"%s}]}\n' \
    "$licenses" >"$file"
}

[[ -x "$CHECKER" ]] || fail "missing notices checker: $CHECKER"

good=$(fresh_bundle good)
"$CHECKER" --bundle "$good" >/dev/null || fail "positive bundle rejected"
write_sbom "$TMP/good.json" ',"licenses":[{"license":{"id":"MIT"}}]'
"$CHECKER" --bundle "$good" --sbom "$TMP/good.json" >/dev/null || fail "positive SBOM rejected"

# Release-version own jars: recognised only with the exact --version; third-party jars stay strict.
RV=0.1.0-alpha.1
b=$(fresh_bundle release-version)
rm "$b/lib/node-app-$VERSION.jar"
write_jar "$b/lib/node-app-$RV.jar" yes
"$CHECKER" --bundle "$b" --version "$RV" >/dev/null || fail "release-version own jar rejected"
expect_failure "release-version jar without --version" "no entry for shipped jar: node-app-$RV" \
  "$CHECKER" --bundle "$b"
write_jar "$b/lib/mystery-1.0.jar" no
expect_failure "third-party jar under --version" "no entry for shipped jar: mystery-1.0" \
  "$CHECKER" --bundle "$b" --version "$RV"
b=$(fresh_bundle release-version-no-license)
rm "$b/lib/node-app-$VERSION.jar"
write_jar "$b/lib/node-app-$RV.jar" no
expect_failure "release-version jar without META-INF" "lacks META-INF/LICENSE" \
  "$CHECKER" --bundle "$b" --version "$RV"

for missing in LICENSE NOTICE THIRD-PARTY-NOTICES.md; do
  b=$(fresh_bundle "no-$missing")
  rm "$b/$missing"
  expect_failure "missing $missing" "lacks a non-empty $missing" "$CHECKER" --bundle "$b"
done

b=$(fresh_bundle empty-license)
: >"$b/LICENSE"
expect_failure "empty LICENSE" "lacks a non-empty LICENSE" "$CHECKER" --bundle "$b"

b=$(fresh_bundle jar-no-license)
write_jar "$b/lib/node-app-$VERSION.jar" no
expect_failure "our jar without META-INF" "lacks META-INF/LICENSE" "$CHECKER" --bundle "$b"

b=$(fresh_bundle jar-stale-notice)
printf 'changed\n' >"$b/NOTICE"
expect_failure "jar NOTICE differs from root" "META-INF/NOTICE differs" "$CHECKER" --bundle "$b"

b=$(fresh_bundle unknown-jar)
write_jar "$b/lib/mystery-1.0.jar" no
expect_failure "third-party jar without entry" "no entry for shipped jar: mystery-1.0" \
  "$CHECKER" --bundle "$b"

b=$(fresh_bundle unknown-native)
printf 'x\n' >"$b/lib-native/libmystery.dylib"
expect_failure "native without entry" "no entry for shipped native library: libmystery" \
  "$CHECKER" --bundle "$b"

# No JDK ships: the launcher runs on the host's Java 25+.
b=$(fresh_bundle bundled-jdk)
mkdir -p "$b/jdk/bin"
expect_failure "bundled JDK" "bundles a JDK" "$CHECKER" --bundle "$b"

# The notices must name the exact source archive each native library was built from.
b=$(fresh_bundle unnamed-native-source)
sed -i.bak 's/^\(native\.libsodium\.source_sha256=\).*/\1'"$(printf '0%.0s' {1..64})"'/' \
  "$b/lib-native/natives.properties"
rm -f "$b/lib-native/natives.properties.bak"
expect_failure "native source archive not named" "does not name the libsodium source archive" \
  "$CHECKER" --bundle "$b"

write_sbom "$TMP/bad.json" ''
expect_failure "SBOM component without license" "SBOM license coverage is incomplete" \
  "$CHECKER" --bundle "$good" --sbom "$TMP/bad.json"
write_sbom "$TMP/empty.json" ',"licenses":[]'
expect_failure "SBOM component with empty licenses" "SBOM license coverage is incomplete" \
  "$CHECKER" --bundle "$good" --sbom "$TMP/empty.json"

# The generator must carry the same gate: it emits a license for every component and refuses an
# unmapped one.
grep -Fq 'check-local-node-distribution-notices.sh' "$ROOT/scripts/generate-local-node-distribution-evidence.sh" \
  || fail "generator does not run the notices checker"
grep -Fq 'THIRD-PARTY-NOTICES.md' "$ROOT/scripts/stage-local-node-distribution.sh" \
  || fail "staging does not install the third-party notices"

printf 'PASS: node distribution notices checker accepts complete bundles and rejects each omission\n'
