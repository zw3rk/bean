#!/usr/bin/env bash
# Safe fixture coverage for the node-distribution trust and ownership boundary.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GENERATOR="$ROOT/scripts/generate-local-node-distribution-evidence.sh"
VERIFIER="$ROOT/scripts/verify-local-node-distribution.sh"
EXTRACTOR="$ROOT/scripts/extract-local-node-distribution.sh"
CLOSURE_CHECKER="$ROOT/scripts/check-local-node-distribution-closure.sh"
PRODUCER_RUNNER="$ROOT/scripts/run-local-node-distribution-test.sh"
SOURCE_SHA=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}")
VERSION="0.1.0-cut.${SOURCE_SHA:0:12}"
OS=darwin
ARCH=aarch64
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-node-distribution-hardening.XXXXXX")
DIRTY_MARKER="$ROOT/.bean-node-distribution-dirty-fixture.$$"

cleanup() {
  rm -f "$DIRTY_MARKER"
  rm -rf "$TMP"
}
trap cleanup EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

assert_contains() {
  local label=$1
  local output=$2
  local expected=$3
  [[ "$output" == *"$expected"* ]] \
    || fail "$label: expected '$expected' in output: $output"
}

expect_failure() {
  local label=$1
  local expected=$2
  shift 2
  local output
  if output=$("$@" 2>&1); then
    fail "$label unexpectedly passed"
  fi
  assert_contains "$label" "$output" "$expected"
}

write_fixture_jar() {
  local archive=$1
  local input
  input=$(mktemp -d "$TMP/jar-input.XXXXXX")
  mkdir -p "$input/com/zw3rk/bean/node"
  printf 'fixture bytecode\n' >"$input/com/zw3rk/bean/node/FullNodeMain.class"
  mkdir -p "$input/META-INF"
  cp "$ROOT/LICENSE" "$ROOT/NOTICE" "$input/META-INF/"
  jar --create --file "$archive" --no-manifest --date=1980-01-01T00:00:02Z \
    -C "$input" .
}

fresh_bundle() {
  local label=$1
  local sentinel=$2
  local bundle="$TMP/$label-bundle"
  mkdir -p "$bundle/bin" "$bundle/jdk/bin" "$bundle/jdk/lib" \
    "$bundle/lib" "$bundle/lib-native"
  printf '#!/usr/bin/env bash\nexit 0\n' >"$bundle/bin/cardano-bean"
  chmod 0555 "$bundle/bin/cardano-bean"
  printf '#!/usr/bin/env bash\nexit 0\n' >"$bundle/jdk/bin/java"
  chmod 0555 "$bundle/jdk/bin/java"
  printf 'JAVA_VERSION="25.0.3"\nIMPLEMENTOR="Eclipse Adoptium"\n' \
    >"$bundle/jdk/release"
  printf 'jdk-runtime\n' >"$bundle/jdk/lib/runtime"
  mkdir -p "$bundle/jdk/legal"
  printf 'jdk notice\n' >"$bundle/jdk/NOTICE"
  write_fixture_jar "$bundle/lib/node-app-$VERSION.jar"
  printf 'libsodium-vrf\n' >"$bundle/lib-native/libsodium.dylib"
  printf 'blst\n' >"$bundle/lib-native/libblst.dylib"
  printf 'secp256k1\n' >"$bundle/lib-native/libsecp256k1.dylib"
  chmod 0555 "$bundle/lib-native/"*.dylib
  printf '%s\n' "$sentinel" >"$bundle/README.md"
  cp "$ROOT/LICENSE" "$ROOT/NOTICE" "$bundle/"
  cp "$ROOT/legal/THIRD-PARTY-NOTICES.md" "$bundle/"
  printf '%s\n' "$bundle"
}

generate_repository() {
  local label=$1
  local bundle=$2
  local repository="$TMP/$label-repository"
  mkdir "$repository"
  "$GENERATOR" --write --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
    --bundle "$bundle" --repository "$repository" >/dev/null
  printf '%s\n' "$repository"
}

[[ -x "$GENERATOR" ]] || fail "missing evidence generator: $GENERATOR"
[[ -x "$VERIFIER" ]] || fail "missing verifier: $VERIFIER"
[[ -x "$EXTRACTOR" ]] || fail "missing extractor: $EXTRACTOR"
[[ -x "$CLOSURE_CHECKER" ]] || fail "missing closure checker: $CLOSURE_CHECKER"
[[ -x "$PRODUCER_RUNNER" ]] || fail "missing zw3rk producer/native-smoke runner"
[[ ! -e "$ROOT/scripts/run-local-node-distribution-consumer-test.sh" ]] \
  || fail "zw3rk root retains the downstream distribution-consumer runner"

grep -Fq 'stage-local-node-distribution.sh' "$PRODUCER_RUNNER" \
  || fail "zw3rk runner does not produce the distribution"
grep -Fq 'native-smoke' "$PRODUCER_RUNNER" \
  || fail "zw3rk runner does not exercise packaged natives"
# The producer proof stages, verifies, extracts, and native-smokes the bundle. It must never reach
# for a Gradle verification task, because that is how a downstream consumer test would be invoked.
if grep -Eq ':[A-Za-z0-9]+[Tt]est([^A-Za-z]|$)|distributionTest' "$PRODUCER_RUNNER"; then
  fail "zw3rk runner reaches outside the node artifact family for a distribution consumer"
fi
if grep -Fq 'run-local-node-distribution-consumer-test.sh' "$ROOT/Makefile"; then
  fail "zw3rk Makefile retains the downstream distribution-consumer target"
fi
# The runtime closure screen must be driven entirely by its two committed authorities — a positive
# module allowlist and the pinned third-party dependency ledger — never by module names written into
# the script. node-boundary-check-test.sh proves it fails closed when either authority is absent.
grep -Fq 'config/architecture/zw3rk-node-runtime-allowed-modules.tsv' "$CLOSURE_CHECKER" \
  || fail "runtime closure checker does not read the positive module allowlist"
grep -Fq 'config/architecture/zw3rk-artifact-family.tsv' "$CLOSURE_CHECKER" \
  || fail "runtime closure checker does not cross-check the published artifact family"
grep -Fq 'gradle/verification-metadata.xml' "$CLOSURE_CHECKER" \
  || fail "runtime closure checker does not read the pinned third-party dependency ledger"

positive_bundle=$(fresh_bundle positive 'ORIGINAL SNAPSHOT')
positive=$(generate_repository positive "$positive_bundle")
positive_output=$("$VERIFIER" --source-sha "$SOURCE_SHA" "$positive" 2>&1) \
  || fail "clean exact-HEAD verification failed: $positive_output"
assert_contains "clean exact-HEAD verification" "$positive_output" \
  "PASS: verified pinned local node distribution"

wrong_sha=0000000000000000000000000000000000000000
expect_failure "wrong verifier checkout SHA" \
  "source SHA does not equal verifier checkout HEAD" \
  "$VERIFIER" --source-sha "$wrong_sha" "$positive"

printf 'dirty verifier checkout\n' >"$DIRTY_MARKER"
expect_failure "dirty verifier checkout" "verifier source checkout must be clean" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$positive"
rm -f "$DIRTY_MARKER"

replacement_bundle=$(fresh_bundle replacement 'MUTATED PUBLIC REPOSITORY')
replacement=$(generate_repository replacement "$replacement_bundle")
extractor_fixture_root="$TMP/extractor-fixture-root"
mkdir -p "$extractor_fixture_root/scripts"
cp "$EXTRACTOR" "$extractor_fixture_root/scripts/extract-local-node-distribution.sh"
cat >"$extractor_fixture_root/scripts/verify-local-node-distribution.sh" <<'FIXTURE'
#!/usr/bin/env bash
set -euo pipefail

repository=${!#}
printf '%s\n' "$repository" >"$MUTATION_OBSERVED"
mode=$(perl -e 'printf "%04o\n", (stat($ARGV[0]))[2] & 07777' "$repository")
[[ "$mode" == 0700 ]] || {
  printf 'private snapshot mode is %s, expected 0700\n' "$mode" >&2
  exit 1
}
archive=$(sed -n 's/^archive=//p' "$repository/provenance.properties")
expected=$(
  printf '%s\n' "$archive" contents.sha256.tsv provenance.properties sbom.cdx.json sha256sums.tsv \
    | sort
)
actual=$(find "$repository" -mindepth 1 -maxdepth 1 -type f -exec basename {} \; | sort)
[[ "$actual" == "$expected" ]] || {
  printf 'private snapshot does not contain the exact five-file repository\n' >&2
  exit 1
}
cp "$MUTATION_REPLACEMENT/"* "$MUTATION_PUBLIC/"
FIXTURE
chmod 0555 "$extractor_fixture_root/scripts/"*.sh

extracted="$TMP/extracted"
MUTATION_PUBLIC="$positive" \
  MUTATION_REPLACEMENT="$replacement" \
  MUTATION_OBSERVED="$TMP/verified-repository" \
  "$extractor_fixture_root/scripts/extract-local-node-distribution.sh" \
    --source-sha "$SOURCE_SHA" --repository "$positive" --output "$extracted" >/dev/null
[[ "$(cat "$TMP/verified-repository")" != "$positive" ]] \
  || fail "extractor verified the mutable public repository instead of a private snapshot"
grep -Fxq 'ORIGINAL SNAPSHOT' "$extracted/README.md" \
  || fail "extractor reopened the mutated public repository after verification"

printf 'PASS: local node distribution trust-boundary fixtures\n'
