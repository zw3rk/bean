#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
COORDINATOR_SOURCE="$ROOT/scripts/architecture/run-local-split-native-proof.sh"
VERIFIER_SOURCE="$ROOT/scripts/architecture/verify-local-split-native-proof.sh"
ROWS_SOURCE="$ROOT/config/architecture/r12-native-proof-rows.tsv"
CENSUS_SOURCE="$ROOT/config/architecture/bean-supported-api.tsv"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-local-native-proof-test.XXXXXX")
TMP=$(cd "$TMP" && pwd -P)
trap 'find -P "$TMP" -type d -exec chmod u+rwx {} + 2>/dev/null || true; rm -rf "$TMP"' EXIT
PROOF_TMPDIR="$TMP/proof-tmp"
mkdir "$PROOF_TMPDIR"
export TMPDIR="$PROOF_TMPDIR"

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
  [[ "$output" == *"$expected"* ]] \
    || fail "$label: expected '$expected', got: $output"
}

sha256_file() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sha256sum "$1" | awk '{print $1}'
  fi
}

make_mutable_copy() {
  local source=$1
  local destination=$2
  cp -R "$source" "$destination"
  find -P "$destination" -type d -exec chmod u+rwx {} +
  find -P "$destination" -type f -exec chmod u+rw {} +
}

rehash_payload() {
  local bundle=$1
  local relative=$2
  local sha
  sha=$(sha256_file "$bundle/$relative")
  RELATIVE="$relative" SHA="$sha" perl -0pi -e '
    my $quoted = quotemeta($ENV{RELATIVE});
    s{^\Q$ENV{RELATIVE}\E\t[0-9a-f]{64}$}{$ENV{RELATIVE}\t$ENV{SHA}}m
      or die "manifest payload row not found\n";
  ' "$bundle/manifest.tsv"
}

rehash_run_entry() {
  local bundle=$1
  local relative=$2
  local run=${relative#runs/}
  run=${run%%/*}
  local run_relative=${relative#runs/"$run"/}
  local sha size mode tree_relative
  sha=$(sha256_file "$bundle/$relative")
  size=$(stat -f '%z' "$bundle/$relative" 2>/dev/null || stat -c '%s' "$bundle/$relative")
  mode=$(stat -f '%Lp' "$bundle/$relative" 2>/dev/null || stat -c '%a' "$bundle/$relative")
  MODE="$mode" RELATIVE="$run_relative" SHA="$sha" SIZE="$size" perl -0pi -e '
    s{^\Q$ENV{RELATIVE}\E\t[0-9a-f]{64}\t[0-7]{4}\t[0-9]+$}{
      sprintf("%s\t%s\t%04d\t%s", $ENV{RELATIVE}, $ENV{SHA}, $ENV{MODE}, $ENV{SIZE})
    }me or die "run tree row not found\n";
  ' "$bundle/runs/$run/tree.tsv"
  rehash_payload "$bundle" "$relative"
  tree_relative="runs/$run/tree.tsv"
  rehash_payload "$bundle" "$tree_relative"
}

seal_tree() {
  local root=$1
  find -P "$root" -type f -exec chmod 0444 {} +
  find -P "$root" -type d -exec chmod 0555 {} +
}

[[ -x "$COORDINATOR_SOURCE" ]] \
  || fail "missing executable native-proof coordinator: $COORDINATOR_SOURCE"
[[ -x "$VERIFIER_SOURCE" ]] \
  || fail "missing executable native-proof verifier: $VERIFIER_SOURCE"
[[ -f "$ROWS_SOURCE" ]] || fail "missing native-proof row contract"
[[ -f "$CENSUS_SOURCE" ]] || fail "missing supported API census"
[[ "$(sed -n '2,$p' "$ROWS_SOURCE" | cut -f1 | paste -sd, -)" == \
  "NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE" ]] \
  || fail "native-proof row contract does not name exactly the three R12 native rows"
[[ "$(awk -F '\t' '$1 == "NATIVE-NODE.DIFFUSION" { print $2 ":" $3 }' "$ROWS_SOURCE")" == \
  "node-diffusion:node-app" ]] \
  || fail "diffusion row ownership must remain distinct from its node-app evidence location"

seed_repository="$TMP/seed"
mkdir -p \
  "$seed_repository/scripts/architecture" \
  "$seed_repository/config/architecture" \
  "$seed_repository/crypto-ffi-sodium/src/test/java/com/zw3rk/bean/crypto/sodium" \
  "$seed_repository/crypto-ffi-sodium/src/test/java/com/zw3rk/bean/crypto" \
  "$seed_repository/crypto-ffi-sodium/native/ed25519-batch/src" \
  "$seed_repository/node-app/src/main/java/com/zw3rk/bean/node" \
  "$seed_repository/node-app/src/test/java/com/zw3rk/bean/node" \
  "$seed_repository/storage/src/test/java/com/zw3rk/bean/storage" \
  "$seed_repository/fixture-native/libsodium" \
  "$seed_repository/fixture-native/blst" \
  "$seed_repository/fixture-native/secp256k1"
cp "$COORDINATOR_SOURCE" \
  "$seed_repository/scripts/architecture/run-local-split-native-proof.sh"
cp "$VERIFIER_SOURCE" \
  "$seed_repository/scripts/architecture/verify-local-split-native-proof.sh"
cp "$ROWS_SOURCE" "$seed_repository/config/architecture/r12-native-proof-rows.tsv"
cp "$CENSUS_SOURCE" "$seed_repository/config/architecture/bean-supported-api.tsv"
printf '%s\n' bean-local-split-native-proof-fixture-v1 \
  >"$seed_repository/.bean-local-split-native-proof-fixture"
printf '%s\n' '**/build/' '**/target/' 'nested/' >"$seed_repository/.gitignore"
printf '%s\n' 'plugins {}' >"$seed_repository/build.gradle.kts"
printf '%s\n' 'rootProject.name = "native-proof-fixture"' >"$seed_repository/settings.gradle.kts"
printf '%s\n' 'verification metadata fixture' >"$seed_repository/gradle-verification-metadata.xml"
printf '%s\n' 'class SodiumEd25519Test fixture' \
  >"$seed_repository/crypto-ffi-sodium/src/test/java/com/zw3rk/bean/crypto/sodium/SodiumEd25519Test.java"
printf '%s\n' 'class Ed25519BatchNativeTest fixture' \
  >"$seed_repository/crypto-ffi-sodium/src/test/java/com/zw3rk/bean/crypto/sodium/Ed25519BatchNativeTest.java"
printf '%s\n' 'class Bls12381KeygenTest fixture' \
  >"$seed_repository/crypto-ffi-sodium/src/test/java/com/zw3rk/bean/crypto/Bls12381KeygenTest.java"
printf '%s\n' 'class NodeDistributionNativeSmokeMain fixture System.load' \
  >"$seed_repository/node-app/src/main/java/com/zw3rk/bean/node/NodeDistributionNativeSmokeMain.java"
printf '%s\n' 'class ProcessMemoryTest fixture residentIsPlausibleOnDarwinOrLinux' \
  >"$seed_repository/node-app/src/test/java/com/zw3rk/bean/node/ProcessMemoryTest.java"
printf '%s\n' 'class RawUtxoStoreTest fixture reopenPersisted mmap' \
  >"$seed_repository/storage/src/test/java/com/zw3rk/bean/storage/RawUtxoStoreTest.java"
printf '%s\n' '[package]' 'name = "ed25519-batch-fixture"' 'version = "0.0.0"' \
  >"$seed_repository/crypto-ffi-sodium/native/ed25519-batch/Cargo.toml"
printf '%s\n' '# fixture lock' \
  >"$seed_repository/crypto-ffi-sodium/native/ed25519-batch/Cargo.lock"
printf '%s\n' 'fixture rust cdylib source' \
  >"$seed_repository/crypto-ffi-sodium/native/ed25519-batch/src/lib.rs"
printf '%s\n' 'fixture libsodium' \
  >"$seed_repository/fixture-native/libsodium/libsodium.fixture"
printf '%s\n' 'fixture blst' \
  >"$seed_repository/fixture-native/blst/libblst.fixture"
printf '%s\n' 'fixture secp256k1' \
  >"$seed_repository/fixture-native/secp256k1/libsecp256k1.fixture"
chmod 0755 \
  "$seed_repository/scripts/architecture/run-local-split-native-proof.sh" \
  "$seed_repository/scripts/architecture/verify-local-split-native-proof.sh"

git init -q "$seed_repository"
git -C "$seed_repository" config user.name "Native proof fixture"
git -C "$seed_repository" config user.email "native-proof@example.invalid"
git -C "$seed_repository" add .
git -C "$seed_repository" -c commit.gpgsign=false commit -qm "fixture: native proof source"
source_sha=$(git -C "$seed_repository" rev-parse HEAD)
tool_repository="$TMP/tool-repository"
source_repository="$TMP/source-repository"
git clone -q --no-local --no-hardlinks "$seed_repository" "$tool_repository"
git clone -q --no-local --no-hardlinks "$seed_repository" "$source_repository"
find "$tool_repository/fixture-native" "$source_repository/fixture-native" \
  -type f -exec chmod 0444 {} +

tools="$TMP/tools"
git_tools="$TMP/git-tools"
perl_tools="$TMP/perl-tools"
mkdir -p "$tools/jdk/bin" "$git_tools" "$perl_tools"
fake_gradle="$tools/gradle"
fake_java="$tools/jdk/bin/java"
fake_cargo="$tools/cargo"
fake_rustc="$tools/rustc"
system_git=$(command -v git)
[[ "$system_git" == /* ]] || fail "test requires an absolute git executable"
fake_git="$git_tools/git"
cp "$system_git" "$fake_git"
system_perl=$(command -v perl)
[[ "$system_perl" == /* ]] || fail "test requires an absolute perl executable"
fake_perl="$perl_tools/perl"
cp "$system_perl" "$fake_perl"

cat >"$fake_gradle" <<'FAKE_GRADLE'
#!/usr/bin/env bash
set -euo pipefail
if [[ -n "${BEAN_NATIVE_PROOF_TEST_SWAP_GIT_ROOT-}" \
  && ! -L "$BEAN_NATIVE_PROOF_TEST_SWAP_GIT_ROOT" ]]; then
  mv "$BEAN_NATIVE_PROOF_TEST_SWAP_GIT_ROOT" \
    "$BEAN_NATIVE_PROOF_TEST_SWAP_GIT_ROOT.original"
  ln -s "$BEAN_NATIVE_PROOF_TEST_SWAP_GIT_ROOT.original" \
    "$BEAN_NATIVE_PROOF_TEST_SWAP_GIT_ROOT"
fi
if [[ " $* " == *" --version "* ]]; then
  printf '%s\n' \
    '------------------------------------------------------------' \
    'Gradle 9.4.1' \
    '------------------------------------------------------------' \
    'JVM: 25 (Fixture)'
  exit 0
fi
expected_java=${BEAN_NATIVE_PROOF_JAVA_EXECUTABLE:?}
expected_git=${BEAN_NATIVE_PROOF_GIT_EXECUTABLE:?}
child_git=${BEAN_NATIVE_PROOF_CHILD_GIT_SHIM:?}
[[ "$JAVA_HOME/bin/java" == "$expected_java" && "$JDK25/bin/java" == "$expected_java" ]] || {
  printf 'fake gradle: Java authority was not bound\n' >&2
  exit 1
}
[[ -z "${JAVA_TOOL_OPTIONS-}${JDK_JAVA_OPTIONS-}${_JAVA_OPTIONS-}${JAVA_OPTS-}${GRADLE_OPTS-}" ]] || {
  printf 'fake gradle: Java or Gradle injection environment survived\n' >&2
  exit 1
}
[[ "$(command -v git)" == "$child_git" && "$(readlink "$child_git")" == "$expected_git" ]] || {
  printf 'fake gradle: bare git did not resolve through the bound shim\n' >&2
  exit 1
}
git --version >/dev/null
for required in \
  --no-daemon --no-build-cache --rerun-tasks --refresh-dependencies \
  --max-workers=1 --console=plain --dependency-verification=strict; do
  [[ " $* " == *" $required "* ]] || {
    printf 'fake gradle: missing strict flag %s\n' "$required" >&2
    exit 1
  }
done
printf 'NATIVE_PROOF_GRADLE_DAEMON_JAVA_HOME=%s\n' "$JAVA_HOME"
printf 'NATIVE_PROOF_GRADLE_DAEMON_JAVA_EXECUTABLE=%s\n' "$expected_java"
xml() {
  local module=$1
  local class=$2
  shift 2
  local dir="$module/build/test-results/test"
  mkdir -p "$dir"
  {
    printf '%s\n' \
    '<?xml version="1.0" encoding="UTF-8"?>' \
      "<testsuite name=\"$class\" tests=\"$#\" skipped=\"0\" failures=\"0\" errors=\"0\">"
    for name in "$@"; do
      printf '  <testcase name="%s" classname="%s"/>\n' "$name" "$class"
    done
    printf '%s\n' '</testsuite>'
  } >"$dir/TEST-$class.xml"
}
case " $* " in
  *" :crypto-ffi-sodium:test "*)
    printf 'NATIVE_PROOF_TEST_WORKER_JAVA_EXECUTABLE=%s\n' "$expected_java"
    xml crypto-ffi-sodium com.zw3rk.bean.crypto.sodium.SodiumEd25519Test \
      agreesWithBouncyCastleOnManyHonestSignatures \
      rejectsACorruptedSignature \
      rejectsAWrongMessage
    xml crypto-ffi-sodium com.zw3rk.bean.crypto.Bls12381KeygenTest \
      keygenMatchesMithrilGolden \
      keygenIsDeterministic \
      distinctIkmYieldsDistinctKey \
      generatedKeyIsAValidScalarInRange \
      generatedKeyDerivesInSubgroupPoints \
      keygenRejectsShortIkm \
      g1GeneratorIsTheCanonicalBasePoint \
      g1GeneratorIsInSubgroup
    xml crypto-ffi-sodium com.zw3rk.bean.crypto.sodium.Ed25519BatchNativeTest \
      acceptsAWholeBatchOfValidSignatures \
      rejectsABatchWithOneCorruptedSignature \
      rejectsABatchWithAWrongMessage \
      emptyBatchIsVacuouslyValid \
      mismatchedListSizesThrow
    printf 'NATIVE_CRYPTO_JUNIT_OK libsodium blst ed25519batch\n'
    ;;
  *" :node-app:test "*)
    printf 'NATIVE_PROOF_TEST_WORKER_JAVA_EXECUTABLE=%s\n' "$expected_java"
    xml node-app com.zw3rk.bean.node.ProcessMemoryTest \
      residentIsPlausibleOnDarwinOrLinux
    printf 'NATIVE_DIFFUSION_JUNIT_OK process-memory\n'
    ;;
  *" :storage:test "*)
    printf 'NATIVE_PROOF_TEST_WORKER_JAVA_EXECUTABLE=%s\n' "$expected_java"
    xml storage com.zw3rk.bean.storage.RawUtxoStoreTest reopenPersisted
    printf 'NATIVE_STORAGE_JUNIT_OK ffm-mmap\n'
    ;;
  *" :node-app:installDist "*)
    mkdir -p node-app/build/install/node-app/lib
    printf 'fixture node app jar\n' >node-app/build/install/node-app/lib/node-app.jar
    printf 'NATIVE_NODE_CLASSES_OK\n'
    ;;
  *)
    printf 'fake gradle: unexpected invocation: %s\n' "$*" >&2
    exit 1
    ;;
esac
FAKE_GRADLE

cat >"$fake_java" <<'FAKE_JAVA'
#!/usr/bin/env bash
set -euo pipefail
[[ -z "${JAVA_TOOL_OPTIONS-}${JDK_JAVA_OPTIONS-}${_JAVA_OPTIONS-}${JAVA_OPTS-}${GRADLE_OPTS-}" ]] || {
  printf 'fake java: Java or Gradle injection environment survived\n' >&2
  exit 1
}
if [[ "${1-}" == "-version" ]]; then
  printf '%s\n' 'openjdk version "25.0.2" 2026-01-20' >&2
  exit 0
fi
[[ " $* " == *" com.zw3rk.bean.node.NodeDistributionNativeSmokeMain "* ]] || {
  printf 'fake java: wrong main class\n' >&2
  exit 1
}
[[ " $* " == *" -Dcardano.bean.libsodium.path="* ]] || exit 1
[[ " $* " == *" -Dcardano.bean.libblst.path="* ]] || exit 1
[[ " $* " == *" -Dcardano.bean.libsecp256k1.path="* ]] || exit 1
printf '%s\n' \
  'NODE_DISTRIBUTION_NATIVE_OK libsodium=libsodium.fixture blst=libblst.fixture secp256k1=libsecp256k1.fixture'
FAKE_JAVA

cat >"$fake_cargo" <<'FAKE_CARGO'
#!/usr/bin/env bash
set -euo pipefail
if [[ "${1-}" == "--version" ]]; then
  printf '%s\n' 'cargo 1.93.0 (fixture)'
  exit 0
fi
[[ " $* " == *" build "* && " $* " == *" --release "* && " $* " == *" --locked "* ]] || {
  printf 'fake cargo: wrong build invocation\n' >&2
  exit 1
}
[[ -n "${CARGO_HOME-}" && -n "${CARGO_TARGET_DIR-}" ]] || exit 1
[[ "$RUSTC" == "${BEAN_NATIVE_PROOF_RUSTC_EXECUTABLE:?}" ]] || exit 1
[[ -z "${RUSTC_WRAPPER-}${RUSTC_WORKSPACE_WRAPPER-}${CARGO_BUILD_RUSTC_WRAPPER-}${CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER-}${CARGO_ENCODED_RUSTFLAGS-}" ]] \
  || {
    printf 'fake cargo: Rust wrapper/config injection survived\n' >&2
    exit 1
  }
[[ "$(command -v git)" == "${BEAN_NATIVE_PROOF_CHILD_GIT_SHIM:?}" ]] || exit 1
mkdir -p "$CARGO_HOME" "$CARGO_TARGET_DIR/release"
printf 'fixture ed25519 batch cdylib\n' \
  >"$CARGO_TARGET_DIR/release/libed25519batch.${BEAN_NATIVE_PROOF_PLATFORM_EXT:?}"
printf 'NATIVE_ED25519BATCH_BUILD_OK\n'
FAKE_CARGO

cat >"$fake_rustc" <<'FAKE_RUSTC'
#!/usr/bin/env bash
set -euo pipefail
[[ "${1-}" == "--version" ]] || exit 1
printf '%s\n' 'rustc 1.93.0 (fixture)'
FAKE_RUSTC
chmod 0555 \
  "$fake_gradle" "$fake_java" "$fake_cargo" "$fake_rustc" "$fake_git" "$fake_perl"
find -P "$tools" "$git_tools" "$perl_tools" -type d -exec chmod 0555 {} +

path_shadow="$TMP/path-shadow"
mkdir "$path_shadow"
cat >"$path_shadow/git" <<'SHADOW_GIT'
#!/usr/bin/env bash
printf 'PATH-shadow git was executed\n' >&2
exit 97
SHADOW_GIT
chmod 0555 "$path_shadow/git"
path_shadow_markers="$TMP/path-shadow-markers"
mkdir "$path_shadow_markers"
for shadowed_system_tool in shasum stat find; do
  cat >"$path_shadow/$shadowed_system_tool" <<'SHADOW_SYSTEM_TOOL'
#!/bin/sh
printf 'PATH-shadow system tool was executed\n' \
  >"$PATH_SHADOW_MARKER_DIR/${0##*/}"
exit 96
SHADOW_SYSTEM_TOOL
  chmod 0555 "$path_shadow/$shadowed_system_tool"
done

output_parent="$TMP/output"
mkdir "$output_parent"
bundle="$output_parent/native-proof"
coordinator="$tool_repository/scripts/architecture/run-local-split-native-proof.sh"
verifier="$tool_repository/scripts/architecture/verify-local-split-native-proof.sh"
verify_fixture() {
  "$verifier" \
    --allow-fixture \
    --repository "$source_repository" \
    --bundle "$1" \
    --gradle "$fake_gradle" \
    --java "$fake_java" \
    --cargo "$fake_cargo" \
    --rustc "$fake_rustc" \
    --git "$fake_git" \
    --perl "$fake_perl"
}
verify_without_fixture_opt_in() {
  "$verifier" \
    --repository "$source_repository" \
    --bundle "$1" \
    --gradle "$fake_gradle" \
    --java "$fake_java" \
    --cargo "$fake_cargo" \
    --rustc "$fake_rustc" \
    --git "$fake_git" \
    --perl "$system_perl"
}
verify_fixture_repository() {
  local candidate_repository=$1
  local candidate_bundle=$2
  "$verifier" \
    --allow-fixture \
    --repository "$candidate_repository" \
    --bundle "$candidate_bundle" \
    --gradle "$fake_gradle" \
    --java "$fake_java" \
    --cargo "$fake_cargo" \
    --rustc "$fake_rustc" \
    --git "$fake_git" \
    --perl "$fake_perl"
}
common=(
  --fixture-mode
  --repository "$source_repository"
  --source-sha "$source_sha"
  --gradle "$fake_gradle"
  --java "$fake_java"
  --cargo "$fake_cargo"
  --rustc "$fake_rustc"
  --git "$fake_git"
  --perl "$fake_perl"
  --output "$bundle"
)

if [[ -n "${BEAN_NATIVE_PROOF_REAL_NIX_GIT-}" ]]; then
  [[ "$BEAN_NATIVE_PROOF_REAL_NIX_GIT" == /nix/store/*/bin/git \
    && -x "$BEAN_NATIVE_PROOF_REAL_NIX_GIT" ]] \
    || fail "BEAN_NATIVE_PROOF_REAL_NIX_GIT must name a pinned Nix-store Git"
  nix_git_preflight_common=("${common[@]/$fake_git/$BEAN_NATIVE_PROOF_REAL_NIX_GIT}")
  nix_git_preflight_common=("${nix_git_preflight_common[@]/$fake_perl/$system_perl}")
  nix_git_preflight_common=("${nix_git_preflight_common[@]:1}")
  nix_git_preflight_common=(
    "${nix_git_preflight_common[@]/$source_sha/0000000000000000000000000000000000000000}"
  )
  nix_git_preflight_common=(
    "${nix_git_preflight_common[@]:0:${#nix_git_preflight_common[@]}-2}"
    --output "$output_parent/nix-git-preflight"
  )
  expect_failure "actual pinned Nix Git passes executable-authority preflight" \
    "tool root HEAD differs from source SHA" \
    "$coordinator" "${nix_git_preflight_common[@]}"
fi

git_environment_names=(
  GIT_ALTERNATE_OBJECT_DIRECTORIES
  GIT_ATTR_NOSYSTEM
  GIT_CEILING_DIRECTORIES
  GIT_COMMON_DIR
  GIT_CONFIG
  GIT_CONFIG_COUNT
  GIT_CONFIG_GLOBAL
  GIT_CONFIG_KEY_0
  GIT_CONFIG_NOSYSTEM
  GIT_CONFIG_PARAMETERS
  GIT_CONFIG_SYSTEM
  GIT_CONFIG_VALUE_0
  GIT_DIR
  GIT_DISCOVERY_ACROSS_FILESYSTEM
  GIT_EXEC_PATH
  GIT_GRAFT_FILE
  GIT_IMPLICIT_WORK_TREE
  GIT_INDEX_FILE
  GIT_INTERNAL_SUPER_PREFIX
  GIT_NAMESPACE
  GIT_NO_REPLACE_OBJECTS
  GIT_OBJECT_DIRECTORY
  GIT_PREFIX
  GIT_QUARANTINE_PATH
  GIT_REPLACE_REF_BASE
  GIT_SHALLOW_FILE
  GIT_TEMPLATE_DIR
  GIT_WORK_TREE
)
for git_environment_name in "${git_environment_names[@]}"; do
  expect_failure "ambient $git_environment_name coordinator input" \
    "ambient Git repository/config environment is forbidden" \
    env "$git_environment_name=/poison/$git_environment_name" \
      "$coordinator" "${common[@]:0:${#common[@]}-2}" \
        --output "$output_parent/ambient-$git_environment_name"
done

# core.autocrlf is a concrete checkout-byte attack: Git can report a checkout clean after
# rewriting tracked LF bytes to CRLF. The proof must reject this ambient config before cloning.
expect_failure "ambient Git config can rewrite clone checkout bytes" \
  "ambient Git repository/config environment is forbidden" \
  env \
    GIT_CONFIG_COUNT=1 \
    GIT_CONFIG_KEY_0=core.autocrlf \
    GIT_CONFIG_VALUE_0=true \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$output_parent/ambient-autocrlf"

env \
  PATH="$path_shadow:$PATH" \
  PATH_SHADOW_MARKER_DIR="$path_shadow_markers" \
  JAVA_HOME=/poison/java-home \
  JDK25=/poison/jdk25 \
  JAVA_TOOL_OPTIONS=-javaagent:/poison/java-agent.jar \
  JDK_JAVA_OPTIONS=-javaagent:/poison/jdk-java-agent.jar \
  _JAVA_OPTIONS=-javaagent:/poison/underscore-java-agent.jar \
  JAVA_OPTS=-javaagent:/poison/java-opts-agent.jar \
  GRADLE_OPTS=-Dorg.gradle.java.home=/poison/gradle-jvm \
  RUSTC_WRAPPER=/poison/rustc-wrapper \
  RUSTC_WORKSPACE_WRAPPER=/poison/rustc-workspace-wrapper \
  CARGO_BUILD_RUSTC_WRAPPER=/poison/cargo-rustc-wrapper \
  CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER=/poison/cargo-workspace-wrapper \
  CARGO_ENCODED_RUSTFLAGS=poison \
  "$coordinator" "${common[@]}" >"$TMP/positive.out"
[[ -z "$(find -P "$path_shadow_markers" -type f -print -quit)" ]] \
  || fail "coordinator executed a caller PATH-shadowed system tool"
grep -Fq 'PASS: immutable two-run local native proof' "$TMP/positive.out" \
  || fail "coordinator omitted its terminal marker"
grep -Fq $'rmdir\t' "$bundle/system-tools.tsv" \
  || fail "fixed system tool ledger omitted rmdir"
verify_fixture "$bundle" >"$TMP/verify.out"
grep -Fq 'verified_rows=NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE' \
  "$TMP/verify.out" || fail "verifier omitted exact native rows"
expect_failure "fixture can require production native-input ancestry" \
  "native input ancestor must be immutable" \
  env BEAN_NATIVE_PROOF_FIXTURE_REQUIRE_PRODUCTION_NATIVE_ANCESTRY=1 \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$output_parent/production-native-ancestry"
expect_failure "verifier can require production native-input ancestry" \
  "native library source ancestor must be immutable" \
  env BEAN_NATIVE_PROOF_FIXTURE_REQUIRE_PRODUCTION_NATIVE_ANCESTRY=1 \
    "$verifier" \
      --allow-fixture \
      --repository "$source_repository" \
      --bundle "$bundle" \
      --gradle "$fake_gradle" \
      --java "$fake_java" \
      --cargo "$fake_cargo" \
      --rustc "$fake_rustc" \
      --git "$fake_git" \
      --perl "$fake_perl"
env \
  PATH="$path_shadow:$PATH" \
  PATH_SHADOW_MARKER_DIR="$path_shadow_markers" \
  JAVA_TOOL_OPTIONS=-javaagent:/poison/java-agent.jar \
  JDK_JAVA_OPTIONS=-javaagent:/poison/jdk-java-agent.jar \
  _JAVA_OPTIONS=-javaagent:/poison/underscore-java-agent.jar \
  JAVA_OPTS=-javaagent:/poison/java-opts-agent.jar \
  GRADLE_OPTS=-Dorg.gradle.java.home=/poison/gradle-jvm \
  "$verifier" \
    --allow-fixture \
    --repository "$source_repository" \
    --bundle "$bundle" \
    --gradle "$fake_gradle" \
    --java "$fake_java" \
    --cargo "$fake_cargo" \
    --rustc "$fake_rustc" \
    --git "$fake_git" \
    --perl "$fake_perl" \
    >"$TMP/verify-path-shadow.out"
[[ -z "$(find -P "$path_shadow_markers" -type f -print -quit)" ]] \
  || fail "verifier executed a caller PATH-shadowed system tool"

validation_result_pre_capture_parent="$TMP/validation-result-pre-capture"
mkdir "$validation_result_pre_capture_parent"
expect_failure "validation result replacement before identity capture" \
  "validation result pathname changed before identity capture; preserving both" \
  env \
    TMPDIR="$validation_result_pre_capture_parent" \
    BEAN_NATIVE_PROOF_FIXTURE_SWAP_VALIDATION_RESULT_BEFORE_IDENTITY=1 \
    "$verifier" \
      --allow-fixture \
      --repository "$source_repository" \
      --bundle "$bundle" \
      --gradle "$fake_gradle" \
      --java "$fake_java" \
      --cargo "$fake_cargo" \
      --rustc "$fake_rustc" \
      --git "$fake_git" \
      --perl "$fake_perl"
[[ -n "$(find -P "$validation_result_pre_capture_parent" -maxdepth 3 \
  -name validation-result-replacement-sentinel -print -quit)" ]] \
  || fail "pre-capture validation result replacement was not preserved"
[[ -n "$(find -P "$validation_result_pre_capture_parent" -maxdepth 3 \
  -name 'result.pre-capture-original' -print -quit)" ]] \
  || fail "pre-capture original validation result was not preserved"

validation_result_after_write_parent="$TMP/validation-result-after-write"
mkdir "$validation_result_after_write_parent"
validation_result_after_write_output=
if validation_result_after_write_output=$(
  env \
    TMPDIR="$validation_result_after_write_parent" \
    BEAN_NATIVE_PROOF_FIXTURE_REPLACE_UNLINKED_VALIDATION_RESULT_BEFORE_READ=1 \
    "$verifier" \
      --allow-fixture \
      --repository "$source_repository" \
      --bundle "$bundle" \
      --gradle "$fake_gradle" \
      --java "$fake_java" \
      --cargo "$fake_cargo" \
      --rustc "$fake_rustc" \
      --git "$fake_git" \
      --perl "$fake_perl" 2>&1
); then
  fail "unlinked validation result replacement after write unexpectedly passed"
fi
[[ "$validation_result_after_write_output" == \
  *"bound validation directory is not empty after anonymous result descriptors close; preserving replacement"* ]] \
  || fail "unlinked validation result replacement returned the wrong failure: $validation_result_after_write_output"
[[ "$validation_result_after_write_output" != *"replacement validation pathname output"* ]] \
  || fail "shell read validation output from the replacement pathname"
validation_result_replacement=$(
  find -P "$validation_result_after_write_parent" -maxdepth 3 -name result -print -quit
)
[[ -n "$validation_result_replacement" \
  && "$(cat "$validation_result_replacement")" == "replacement validation pathname output" ]] \
  || fail "post-write validation result replacement was deleted or modified"

validation_directory_final_parent="$TMP/validation-directory-final"
mkdir "$validation_directory_final_parent"
validation_directory_final_output=
if validation_directory_final_output=$(
  env \
    TMPDIR="$validation_directory_final_parent" \
    BEAN_NATIVE_PROOF_FIXTURE_REPLACE_VALIDATION_DIR_BEFORE_FINAL_CHECK=1 \
    "$verifier" \
      --allow-fixture \
      --repository "$source_repository" \
      --bundle "$bundle" \
      --gradle "$fake_gradle" \
      --java "$fake_java" \
      --cargo "$fake_cargo" \
      --rustc "$fake_rustc" \
      --git "$fake_git" \
      --perl "$fake_perl" 2>&1
); then
  fail "final validation directory replacement unexpectedly passed"
fi
[[ "$validation_directory_final_output" == \
  *"validation output directory identity changed; preserving replacement"* ]] \
  || fail "final validation directory replacement returned the wrong failure: $validation_directory_final_output"
validation_directory_final_replacement=$(
  find -P "$validation_directory_final_parent" -maxdepth 1 \
    -type d -name 'bean-native-proof-validation.*' \
    ! -name '*.final-original' -print -quit
)
validation_directory_final_original=$(
  find -P "$validation_directory_final_parent" -maxdepth 1 \
    -type d -name '*.final-original' -print -quit
)
[[ -n "$validation_directory_final_replacement" \
  && -n "$validation_directory_final_original" ]] \
  || fail "final validation directory replacement did not preserve both directories"

shell_startup_marker="$TMP/shell-startup-marker"
printf '%s\n' 'printf "startup injection ran\n" >>"$SHELL_STARTUP_MARKER"' \
  >"$TMP/bash-env-injection"
expect_failure "coordinator rejects startup-file injection before help" \
  "must be executed directly by its privileged shell" \
  env BASH_ENV="$TMP/bash-env-injection" SHELL_STARTUP_MARKER="$shell_startup_marker" \
    "$coordinator" --help
[[ ! -e "$shell_startup_marker" ]] \
  || fail "privileged coordinator startup executed BASH_ENV"
expect_failure "verifier rejects startup-file injection before help" \
  "must be executed directly by its privileged shell" \
  env BASH_ENV="$TMP/bash-env-injection" SHELL_STARTUP_MARKER="$shell_startup_marker" \
    "$verifier" --help
[[ ! -e "$shell_startup_marker" ]] \
  || fail "privileged verifier startup executed BASH_ENV"
expect_failure "explicit interpreter cannot bypass privileged verifier startup" \
  "must be executed directly by its privileged shell" \
  /bin/bash "$verifier" --help

perl_function_marker="$TMP/exported-perl-function-marker"
expect_failure "exported perl function cannot replace verifier authority" \
  "ambient shell function environment is forbidden" \
  env \
    INJECTION_MARKER="$perl_function_marker" \
    'BASH_FUNC_perl%%=() { printf "exported perl function ran\n" >>"$INJECTION_MARKER"; command /usr/bin/perl "$@"; }' \
    "$verifier" \
      --allow-fixture \
      --repository "$source_repository" \
      --bundle "$bundle" \
      --gradle "$fake_gradle" \
      --java "$fake_java" \
      --cargo "$fake_cargo" \
      --rustc "$fake_rustc" \
      --git "$fake_git" \
      --perl "$fake_perl"
[[ ! -e "$perl_function_marker" ]] \
  || fail "verifier executed the exported perl function"
expect_failure "Perl module injection is forbidden" \
  "ambient Perl environment is forbidden" \
  env PERL5OPT=-Mstrict \
    "$verifier" \
      --allow-fixture \
      --repository "$source_repository" \
      --bundle "$bundle" \
      --gradle "$fake_gradle" \
      --java "$fake_java" \
      --cargo "$fake_cargo" \
      --rustc "$fake_rustc" \
      --git "$fake_git" \
      --perl "$fake_perl"

fsmonitor_marker="$TMP/fsmonitor-executed"
cat >"$TMP/hostile-fsmonitor" <<'HOSTILE_FSMONITOR'
#!/bin/sh
printf 'fsmonitor executed\n' >"$FSMONITOR_MARKER"
exit 1
HOSTILE_FSMONITOR
chmod 0755 "$TMP/hostile-fsmonitor"
git -C "$source_repository" config core.fsmonitor "$TMP/hostile-fsmonitor"
expect_failure "repository-local fsmonitor is rejected without execution" \
  "unsafe repository-local Git configuration" \
  env FSMONITOR_MARKER="$fsmonitor_marker" \
    "$verifier" \
      --allow-fixture \
      --repository "$source_repository" \
      --bundle "$bundle" \
      --gradle "$fake_gradle" \
      --java "$fake_java" \
      --cargo "$fake_cargo" \
      --rustc "$fake_rustc" \
      --git "$fake_git" \
      --perl "$fake_perl"
[[ ! -e "$fsmonitor_marker" ]] \
  || fail "repository-local fsmonitor executed during verification"
git -C "$source_repository" config --unset core.fsmonitor

hooks_directory="$TMP/hostile-hooks"
mkdir "$hooks_directory"
cat >"$hooks_directory/post-checkout" <<'HOSTILE_HOOK'
#!/bin/sh
exit 99
HOSTILE_HOOK
chmod 0755 "$hooks_directory/post-checkout"
git -C "$source_repository" config core.hooksPath "$hooks_directory"
expect_failure "repository-local hooks path is rejected" \
  "unsafe repository-local Git configuration" \
  verify_fixture "$bundle"
git -C "$source_repository" config --unset core.hooksPath

git -C "$source_repository" config diff.proof.command "$TMP/hostile-diff"
expect_failure "repository-local executable Git config is rejected" \
  "unsafe repository-local Git configuration" \
  verify_fixture "$bundle"
git -C "$source_repository" config --unset diff.proof.command

git -C "$source_repository" config extensions.partialClone origin
expect_failure "case-normalized partial-clone config is rejected" \
  "partial-clone or promisor semantics" \
  verify_fixture "$bundle"
git -C "$source_repository" config --unset extensions.partialClone

included_config="$TMP/included-source.cfg"
printf '%s\n' '[core]' "fsmonitor = $TMP/included-hostile-fsmonitor" \
  >"$included_config"
git -C "$source_repository" config include.path "$included_config"
expect_failure "included repository-local executable config is rejected" \
  "unsafe repository-local Git configuration" \
verify_fixture "$bundle"
git -C "$source_repository" config --unset include.path

symlink_config_source="$TMP/symlink-config-source"
git clone -q --no-local --no-hardlinks "$seed_repository" "$symlink_config_source"
find "$symlink_config_source/fixture-native" -type f -exec chmod 0444 {} +
symlink_config_git_dir=$(git -C "$symlink_config_source" rev-parse --absolute-git-dir)
mv "$symlink_config_git_dir/config" "$TMP/symlink-config-external"
ln -s "$TMP/symlink-config-external" "$symlink_config_git_dir/config"
expect_failure "repository config symlink is rejected" \
  "unsafe repository-local Git configuration storage" \
  verify_fixture_repository "$symlink_config_source" "$bundle"

hardlink_config_source="$TMP/hardlink-config-source"
git clone -q --no-local --no-hardlinks "$seed_repository" "$hardlink_config_source"
find "$hardlink_config_source/fixture-native" -type f -exec chmod 0444 {} +
hardlink_config_git_dir=$(git -C "$hardlink_config_source" rev-parse --absolute-git-dir)
ln "$hardlink_config_git_dir/config" "$TMP/hardlink-config-external"
expect_failure "repository config external hardlink is rejected" \
  "repository-local Git configuration must not be a hard link" \
  verify_fixture_repository "$hardlink_config_source" "$bundle"

config_swap_source="$TMP/config-swap-source"
git clone -q --no-local --no-hardlinks "$seed_repository" "$config_swap_source"
find "$config_swap_source/fixture-native" -type f -exec chmod 0444 {} +
config_swap_git_dir=$(git -C "$config_swap_source" rev-parse --absolute-git-dir)
expect_failure "repository config replacement during verification" \
  "Git configuration storage changed during verification" \
  env \
    BEAN_NATIVE_PROOF_FIXTURE_SWAP_CONFIG_AFTER_CHECK="$config_swap_git_dir/config" \
    "$verifier" \
      --allow-fixture \
      --repository "$config_swap_source" \
      --bundle "$bundle" \
      --gradle "$fake_gradle" \
      --java "$fake_java" \
      --cargo "$fake_cargo" \
      --rustc "$fake_rustc" \
      --git "$fake_git" \
      --perl "$fake_perl"
[[ -f "$config_swap_git_dir/config" \
  && -f "$config_swap_git_dir/config.pre-swap-original" ]] \
  || fail "config replacement test did not preserve both storage versions"
rm "$config_swap_git_dir/config"
mv "$config_swap_git_dir/config.pre-swap-original" "$config_swap_git_dir/config"

mv "$git_tools" "$git_tools.original"
ln -s "$git_tools.original" "$git_tools"
expect_failure "verifier rejects noncanonical Git ancestor replacement" \
  "Git executable" \
  verify_fixture "$bundle"
rm "$git_tools"
mv "$git_tools.original" "$git_tools"

git -C "$tool_repository" update-index --skip-worktree settings.gradle.kts
printf '%s\n' 'skip-worktree forged tool input' >>"$tool_repository/settings.gradle.kts"
expect_failure "skip-worktree cannot hide modified tool-root bytes" \
  "tool root tracked bytes differ from the exact source commit" \
  verify_fixture "$bundle"
git -C "$tool_repository" update-index --no-skip-worktree settings.gradle.kts
git -C "$tool_repository" checkout -- settings.gradle.kts

git -C "$tool_repository" update-index --assume-unchanged settings.gradle.kts
printf '%s\n' 'assume-unchanged forged tool input' >>"$tool_repository/settings.gradle.kts"
expect_failure "assume-unchanged cannot hide modified tool-root bytes" \
  "tool root tracked bytes differ from the exact source commit" \
  verify_fixture "$bundle"
git -C "$tool_repository" update-index --no-assume-unchanged settings.gradle.kts
git -C "$tool_repository" checkout -- settings.gradle.kts

for hidden_git_state in \
  grafts shallow promisor grafts-worktree shallow-worktree promisor-worktree; do
  linked_seed="$TMP/linked-$hidden_git_state-seed"
  linked_source="$TMP/linked-$hidden_git_state-source"
  git clone -q --no-local --no-hardlinks "$seed_repository" "$linked_seed"
  git -C "$linked_seed" worktree add -q --detach "$linked_source" "$source_sha"
  linked_common=$(git -C "$linked_source" rev-parse --path-format=absolute --git-common-dir)
  linked_git_dir=$(git -C "$linked_source" rev-parse --absolute-git-dir)
  case "$hidden_git_state" in
    grafts)
      mkdir -p "$linked_common/info"
      : >"$linked_common/info/grafts"
      expected_hidden_state="legacy Git grafts"
      ;;
    shallow)
      : >"$linked_common/shallow"
      expected_hidden_state="shallow"
      ;;
    promisor)
      mkdir -p "$linked_common/objects/pack"
      : >"$linked_common/objects/pack/fixture.promisor"
      expected_hidden_state="promisor object state"
      ;;
    grafts-worktree)
      mkdir -p "$linked_git_dir/info"
      : >"$linked_git_dir/info/grafts"
      expected_hidden_state="legacy Git grafts"
      ;;
    shallow-worktree)
      : >"$linked_git_dir/shallow"
      expected_hidden_state="shallow"
      ;;
    promisor-worktree)
      mkdir -p "$linked_git_dir/objects/pack"
      : >"$linked_git_dir/objects/pack/fixture.promisor"
      expected_hidden_state="promisor object state"
      ;;
  esac
  expect_failure "linked-worktree common $hidden_git_state state is rejected" \
    "$expected_hidden_state" \
    verify_fixture_repository "$linked_source" "$bundle"
done

for git_environment_name in "${git_environment_names[@]}"; do
  expect_failure "ambient $git_environment_name verifier input" \
    "ambient Git repository/config environment is forbidden" \
    env "$git_environment_name=/poison/$git_environment_name" \
      "$verifier" \
        --allow-fixture \
        --repository "$source_repository" \
        --bundle "$bundle" \
        --gradle "$fake_gradle" \
        --java "$fake_java" \
        --cargo "$fake_cargo" \
        --rustc "$fake_rustc" \
        --git "$fake_git" \
        --perl "$fake_perl"
done
[[ -z "$(find -P "$bundle" -perm -0222 -print -quit)" ]] \
  || fail "coordinator left writable proof entries"
[[ -z "$(find -P "$bundle" -type l -print -quit)" ]] \
  || fail "coordinator left a symlink in the proof"
[[ -z "$(git -C "$source_repository" status --porcelain=v1 --untracked-files=all)" ]] \
  || fail "coordinator mutated the source repository"
[[ -z "$(git -C "$tool_repository" status --porcelain=v1 --untracked-files=all)" ]] \
  || fail "coordinator mutated the tool repository"
[[ "$(grep -Rhc '<testsuite ' "$bundle"/runs/*/junit/*.xml | awk '{s+=$1} END{print s}')" == 10 ]] \
  || fail "proof did not retain five exact JUnit suites for both runs"
[[ "$(grep -Rhc 'skipped=\"0\" failures=\"0\" errors=\"0\"' \
  "$bundle"/runs/*/junit/*.xml | awk '{s+=$1} END{print s}')" == 10 ]] \
  || fail "proof contains a skipped or failed suite"
for testcase in \
  acceptsAWholeBatchOfValidSignatures \
  rejectsABatchWithOneCorruptedSignature \
  rejectsABatchWithAWrongMessage \
  emptyBatchIsVacuouslyValid \
  mismatchedListSizesThrow; do
  [[ "$(grep -Rhc "name=\"$testcase\"" \
    "$bundle"/runs/*/junit/TEST-com.zw3rk.bean.crypto.sodium.Ed25519BatchNativeTest.xml \
    | awk '{s+=$1} END{print s}')" == 2 ]] \
    || fail "proof omitted exact Ed25519 batch testcase: $testcase"
done
[[ "$(grep -Rhc 'NODE_DISTRIBUTION_NATIVE_OK .*secp256k1=' \
  "$bundle"/runs/*/logs/node-smoke.log | awk '{s+=$1} END{print s}')" == 2 ]] \
  || fail "proof did not retain both exact secp loadability markers"
cleanup_anchor_count=0
while IFS= read -r cleanup_anchor; do
  [[ -n "$cleanup_anchor" ]] || continue
  ((cleanup_anchor_count += 1))
  [[ -z "$(find -P "$cleanup_anchor" -mindepth 1 -print -quit)" ]] \
    || fail "coordinator retained content in its safe empty cleanup anchor"
done < <(find "$output_parent" -maxdepth 1 -type d -name '.native-proof.work.*' -print)
[[ "$cleanup_anchor_count" == 1 ]] \
  || fail "coordinator did not retain exactly one safe empty cleanup anchor"

expect_failure "fixture proof needs opt-in" "fixture proof requires --allow-fixture" \
  verify_without_fixture_opt_in "$bundle"
expect_failure "output collision" "output must be absent" \
  "$coordinator" "${common[@]}"
expect_failure "output inside source" "output and source repository must be disjoint" \
  "$coordinator" "${common[@]:0:${#common[@]}-2}" \
    --output "$source_repository/forbidden-output"
same_root_common=("${common[@]/$source_repository/$tool_repository}")
same_root_common=("${same_root_common[@]:0:${#same_root_common[@]}-2}" \
  --output "$output_parent/same-root")
expect_failure "same tool and source root" "tool root and source repository must be disjoint" \
  "$coordinator" "${same_root_common[@]}"
nested_repository="$tool_repository/nested/source"
git clone -q --no-local --no-hardlinks "$seed_repository" "$nested_repository"
nested_root_common=("${common[@]/$source_repository/$nested_repository}")
nested_root_common=("${nested_root_common[@]:0:${#nested_root_common[@]}-2}" \
  --output "$output_parent/nested-root")
expect_failure "nested tool and source roots" "tool root and source repository must be disjoint" \
  "$coordinator" "${nested_root_common[@]}"
rm -rf -- "$tool_repository/nested"

alternate_source="$TMP/alternate-source"
git clone -q --no-local --no-hardlinks "$seed_repository" "$alternate_source"
find "$alternate_source/fixture-native" -type f -exec chmod 0444 {} +
alternate_git_dir=$(git -C "$alternate_source" rev-parse --absolute-git-dir)
printf '%s\n' "$seed_repository/.git/objects" \
  >"$alternate_git_dir/objects/info/alternates"
alternate_common=("${common[@]/$source_repository/$alternate_source}")
alternate_common=("${alternate_common[@]:0:${#alternate_common[@]}-2}" \
  --output "$output_parent/authority-alternate")
expect_failure "candidate authority ordinary alternate" \
  "source repository has Git alternates" \
  "$coordinator" "${alternate_common[@]}"

http_alternate_source="$TMP/http-alternate-source"
git clone -q --no-local --no-hardlinks "$seed_repository" "$http_alternate_source"
find "$http_alternate_source/fixture-native" -type f -exec chmod 0444 {} +
http_alternate_git_dir=$(git -C "$http_alternate_source" rev-parse --absolute-git-dir)
printf '%s\n' 'https://example.invalid/objects' \
  >"$http_alternate_git_dir/objects/info/http-alternates"
http_alternate_common=("${common[@]/$source_repository/$http_alternate_source}")
http_alternate_common=("${http_alternate_common[@]:0:${#http_alternate_common[@]}-2}" \
  --output "$output_parent/authority-http-alternate")
expect_failure "candidate authority HTTP alternate" \
  "source repository has Git HTTP alternates" \
  "$coordinator" "${http_alternate_common[@]}"

symlink_pack_source="$TMP/symlink-pack-source"
git clone -q --no-local --no-hardlinks "$seed_repository" "$symlink_pack_source"
find "$symlink_pack_source/fixture-native" -type f -exec chmod 0444 {} +
symlink_pack_git_dir=$(git -C "$symlink_pack_source" rev-parse --absolute-git-dir)
shared_pack_directory="$TMP/shared-pack-directory"
mv "$symlink_pack_git_dir/objects/pack" "$shared_pack_directory"
ln -s "$shared_pack_directory" "$symlink_pack_git_dir/objects/pack"
symlink_pack_common=("${common[@]/$source_repository/$symlink_pack_source}")
symlink_pack_common=("${symlink_pack_common[@]:0:${#symlink_pack_common[@]}-2}" \
  --output "$output_parent/symlink-pack-source")
expect_failure "candidate authority symlinked Git pack storage" \
  "symlink or special entry in Git object storage" \
  "$coordinator" "${symlink_pack_common[@]}"

symlink_fanout_source="$TMP/symlink-fanout-source"
git clone -q --no-local --no-hardlinks "$seed_repository" "$symlink_fanout_source"
find "$symlink_fanout_source/fixture-native" -type f -exec chmod 0444 {} +
symlink_fanout_git_dir=$(git -C "$symlink_fanout_source" rev-parse --absolute-git-dir)
for symlink_fanout in 00 01 02 03 04 05 06 07 08 09 0a 0b 0c 0d 0e 0f; do
  [[ ! -e "$symlink_fanout_git_dir/objects/$symlink_fanout" \
    && ! -L "$symlink_fanout_git_dir/objects/$symlink_fanout" ]] && break
done
shared_fanout_directory="$TMP/shared-fanout-directory"
mkdir "$shared_fanout_directory"
ln -s "$shared_fanout_directory" \
  "$symlink_fanout_git_dir/objects/$symlink_fanout"
expect_failure "verifier rejects symlinked Git loose-object fanout" \
  "symlink or special entry in Git object storage" \
  verify_fixture_repository "$symlink_fanout_source" "$bundle"

loose_hardlink_source="$TMP/loose-hardlink-source"
git clone -q --no-local --no-hardlinks "$seed_repository" "$loose_hardlink_source"
find "$loose_hardlink_source/fixture-native" -type f -exec chmod 0444 {} +
loose_object=$(
  printf 'external loose-object authority\n' \
    | git -C "$loose_hardlink_source" hash-object -w --stdin
)
loose_hardlink_git_dir=$(git -C "$loose_hardlink_source" rev-parse --absolute-git-dir)
loose_object_path="$loose_hardlink_git_dir/objects/${loose_object:0:2}/${loose_object:2}"
ln "$loose_object_path" "$TMP/loose-object-external-hardlink"
expect_failure "Git loose object external hardlink is rejected" \
  "Git object file must not be a hard link" \
  verify_fixture_repository "$loose_hardlink_source" "$bundle"

pack_hardlink_source="$TMP/pack-hardlink-source"
git clone -q --no-local --no-hardlinks "$seed_repository" "$pack_hardlink_source"
find "$pack_hardlink_source/fixture-native" -type f -exec chmod 0444 {} +
git -C "$pack_hardlink_source" -c gc.auto=0 gc --quiet
pack_hardlink_git_dir=$(git -C "$pack_hardlink_source" rev-parse --absolute-git-dir)
pack_object_path=$(find "$pack_hardlink_git_dir/objects/pack" -type f -name '*.pack' -print -quit)
[[ -n "$pack_object_path" ]] || fail "pack hardlink fixture did not create a pack file"
ln "$pack_object_path" "$TMP/pack-object-external-hardlink"
expect_failure "Git pack object external hardlink is rejected" \
  "Git object file must not be a hard link" \
  verify_fixture_repository "$pack_hardlink_source" "$bundle"

tracked_hardlink_source="$TMP/tracked-hardlink-source"
git clone -q --no-local --no-hardlinks "$seed_repository" "$tracked_hardlink_source"
find "$tracked_hardlink_source/fixture-native" -type f -exec chmod 0444 {} +
ln "$tracked_hardlink_source/settings.gradle.kts" \
  "$TMP/tracked-authority-external-hardlink"
expect_failure "tracked authority external hardlink is rejected" \
  "tracked authority file must not be a hard link" \
  verify_fixture_repository "$tracked_hardlink_source" "$bundle"

shared_tool_repository="$TMP/shared-tool-repository"
shared_source_repository="$TMP/shared-source-repository"
git -C "$seed_repository" worktree add -q --detach "$shared_tool_repository" "$source_sha"
git -C "$seed_repository" worktree add -q --detach "$shared_source_repository" "$source_sha"
find "$shared_tool_repository/fixture-native" "$shared_source_repository/fixture-native" \
  -type f -exec chmod 0444 {} +
shared_coordinator="$shared_tool_repository/scripts/architecture/run-local-split-native-proof.sh"
shared_common=(
  --fixture-mode
  --repository "$shared_source_repository"
  --source-sha "$source_sha"
  --gradle "$fake_gradle"
  --java "$fake_java"
  --cargo "$fake_cargo"
  --rustc "$fake_rustc"
  --git "$fake_git"
  --perl "$fake_perl"
  --output "$output_parent/shared-common-object-store"
)
expect_failure "authority roots share Git common object store" \
  "tool root and source repository share Git common object store" \
  "$shared_coordinator" "${shared_common[@]}"

cargo_config_parent="$TMP/cargo-config-parent"
mkdir -p "$cargo_config_parent/.cargo" "$cargo_config_parent/output"
printf '%s\n' '[build]' 'rustc-wrapper = "/poison/rustc-wrapper"' \
  >"$cargo_config_parent/.cargo/config.toml"
expect_failure "parent Cargo configuration injection" \
  "parent Cargo configuration is forbidden" \
  "$coordinator" "${common[@]:0:${#common[@]}-2}" \
    --output "$cargo_config_parent/output/native-proof"

expect_failure "colliding cold caches" "proof work paths must be pairwise disjoint" \
  env BEAN_NATIVE_PROOF_FIXTURE_COLLIDE_CACHES=1 \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$output_parent/cache-collision"
expect_failure "clone alternates" "fresh source clone retained Git alternates" \
  env BEAN_NATIVE_PROOF_FIXTURE_ADD_ALTERNATE=1 \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$output_parent/clone-alternates"
expect_failure "clone shared inode" "fresh source clones share regular-file inodes" \
  env BEAN_NATIVE_PROOF_FIXTURE_HARDLINK_CLONES=1 \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$output_parent/clone-hardlinks"
expect_failure "tool root and run clone shared inode" \
  "tool root and fresh source clone share regular-file inodes" \
  env BEAN_NATIVE_PROOF_FIXTURE_HARDLINK_TOOL_CLONE=1 \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$output_parent/tool-clone-hardlinks"
expect_failure "late clone alternate" "fresh source clone retained Git alternates after execution" \
  env BEAN_NATIVE_PROOF_FIXTURE_ADD_LATE_ALTERNATE=1 \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$output_parent/late-clone-alternate"
expect_failure "work-root replacement cleanup" \
  "work root identity changed; refusing recursive cleanup" \
  env BEAN_NATIVE_PROOF_FIXTURE_REPLACE_WORK_ROOT=1 \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$output_parent/work-root-replacement"
[[ -n "$(find -P "$output_parent" -maxdepth 2 -name replacement-sentinel -print -quit)" ]] \
  || fail "cleanup identity mismatch did not preserve the replacement root"
[[ -n "$(find -P "$output_parent" -maxdepth 1 -type d \
  -name '*.replaced-original' -print -quit)" ]] \
  || fail "cleanup identity mismatch did not preserve the original work root"
expect_failure "work-root replacement after cleanup identity check" \
  "work root identity changed; refusing pathname removal" \
  env BEAN_NATIVE_PROOF_FIXTURE_REPLACE_WORK_ROOT_AFTER_CHECK=1 \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$output_parent/work-root-after-check-replacement"
[[ -n "$(find -P "$output_parent" -maxdepth 2 \
  -name after-check-replacement-sentinel -print -quit)" ]] \
  || fail "cleanup deleted the after-check replacement root"

validation_swap_parent="$TMP/validation-swap"
mkdir "$validation_swap_parent"
expect_failure "validation output directory replacement" \
  "validation output directory identity changed; preserving replacement" \
  env \
    TMPDIR="$validation_swap_parent" \
    BEAN_NATIVE_PROOF_FIXTURE_REPLACE_VALIDATION_DIR_AFTER_CHECK=1 \
    "$verifier" \
      --allow-fixture \
      --repository "$source_repository" \
      --bundle "$bundle" \
      --gradle "$fake_gradle" \
      --java "$fake_java" \
      --cargo "$fake_cargo" \
      --rustc "$fake_rustc" \
      --git "$fake_git" \
      --perl "$fake_perl"
[[ -n "$(find -P "$validation_swap_parent" -maxdepth 2 \
  -name validation-replacement-sentinel -print -quit)" ]] \
  || fail "validation output replacement was not preserved"
[[ -n "$(find -P "$validation_swap_parent" -maxdepth 1 \
  -type d -name '*.pre-swap-original' -print -quit)" ]] \
  || fail "original validation output directory was not preserved"

verifier_swap_marker="$TMP/verifier-swap-executed"
expect_failure "source-bound verifier replacement after final check" \
  "tool root tracked bytes differ from the exact source commit" \
  env \
    BEAN_NATIVE_PROOF_FIXTURE_SWAP_VERIFIER_AFTER_CHECK=1 \
    BEAN_NATIVE_PROOF_FIXTURE_SWAP_VERIFIER_MARKER="$verifier_swap_marker" \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$output_parent/verifier-swap"
[[ ! -e "$verifier_swap_marker" ]] \
  || fail "replacement verifier executed instead of the private byte-captured verifier"
[[ -f "$verifier" && -f "$verifier.pre-swap-original" ]] \
  || fail "verifier replacement test did not preserve both verifier versions"
rm "$verifier"
mv "$verifier.pre-swap-original" "$verifier"

bound_verifier_swap_marker="$TMP/bound-verifier-swap-executed"
expect_failure "private verifier capture replacement immediately after assertion" \
  "private byte-captured verifier pathname changed after descriptor-bound execution" \
  env \
    BEAN_NATIVE_PROOF_FIXTURE_SWAP_BOUND_VERIFIER_AFTER_ASSERT=1 \
    BEAN_NATIVE_PROOF_FIXTURE_SWAP_BOUND_VERIFIER_MARKER="$bound_verifier_swap_marker" \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$output_parent/bound-verifier-swap"
[[ ! -e "$bound_verifier_swap_marker" ]] \
  || fail "replacement private verifier executed instead of descriptor-bound bytes"
[[ -n "$(find -P "$output_parent" -maxdepth 4 \
  -name 'verify-local-split-native-proof.sh.pre-swap-original' -print -quit)" ]] \
  || fail "original private verifier capture was not preserved"
[[ -n "$(find -P "$output_parent" -maxdepth 4 \
  -name bound-verifier-replacement -print -quit)" ]] \
  || fail "replacement private verifier capture was not preserved"

bundle_swap_output="$output_parent/bundle-source-swap"
expect_failure "verified bundle source replacement before publication" \
  "verified bundle source identity changed" \
  env BEAN_NATIVE_PROOF_FIXTURE_SWAP_BUNDLE_AFTER_CHECK=1 \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$bundle_swap_output"
[[ -n "$(find -P "$output_parent" -maxdepth 3 \
  -name bundle-replacement-sentinel -print -quit)" ]] \
  || fail "bundle source replacement was not preserved"
[[ -n "$(find -P "$output_parent" -maxdepth 2 \
  -type d -name '*.bundle.pre-swap-original' -print -quit)" ]] \
  || fail "original verified bundle was not preserved"

publication_collision_output="$output_parent/publication-collision"
expect_failure "late output collision is preserved by exact no-replace publication" \
  "atomic no-replace publication refused occupied output" \
  env BEAN_NATIVE_PROOF_FIXTURE_COLLIDE_OUTPUT_BEFORE_PUBLICATION=1 \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$publication_collision_output"
[[ "$(cat "$publication_collision_output")" == "preserve this output collision" ]] \
  || fail "exact no-replace publication modified the colliding output"

publication_parent_case="$TMP/publication-parent-case"
mkdir "$publication_parent_case"
expect_failure "publication parent replacement after descriptor bind" \
  "publication parent identity changed; no rename attempted" \
  env BEAN_NATIVE_PROOF_FIXTURE_REPLACE_PUBLICATION_PARENT_AFTER_BIND=1 \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$publication_parent_case/native-proof"
[[ -f "$publication_parent_case/publication-parent-replacement-sentinel" ]] \
  || fail "publication parent replacement was not preserved"
[[ -d "$publication_parent_case.pre-swap-original" ]] \
  || fail "original publication parent was not preserved"
[[ ! -e "$publication_parent_case/native-proof" \
  && ! -e "$publication_parent_case.pre-swap-original/native-proof" ]] \
  || fail "publication parent replacement barrier allowed an unintended final rename"

published_output_swap="$output_parent/published-output-swap"
expect_failure "published output replacement during final verification" \
  "published output identity changed during descriptor-bound verification" \
  env BEAN_NATIVE_PROOF_FIXTURE_REPLACE_OUTPUT_DURING_FINAL_VERIFICATION=1 \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$published_output_swap"
[[ -d "$published_output_swap" \
  && -d "$published_output_swap.pre-verification-original" ]] \
  || fail "published output replacement test did not preserve both bundles"
verify_fixture "$published_output_swap" >/dev/null
verify_fixture "$published_output_swap.pre-verification-original" >/dev/null

transient_output_swap="$output_parent/transient-published-output-swap"
expect_failure "transient valid output replacement restored before final postcheck" \
  "published output pathname changed during held-directory verification" \
  env BEAN_NATIVE_PROOF_FIXTURE_TRANSIENT_OUTPUT_SUBSTITUTION=1 \
    "$coordinator" "${common[@]:0:${#common[@]}-2}" \
      --output "$transient_output_swap"
[[ -d "$transient_output_swap" \
  && -d "$transient_output_swap.transient-verification-replacement" ]] \
  || fail "transient output replacement test did not preserve both valid bundles"
verify_fixture "$transient_output_swap" >/dev/null
verify_fixture "$transient_output_swap.transient-verification-replacement" >/dev/null

wrong_row_seed="$TMP/wrong-row-seed"
git clone -q --no-local --no-hardlinks "$seed_repository" "$wrong_row_seed"
git -C "$wrong_row_seed" config user.name "Native proof fixture"
git -C "$wrong_row_seed" config user.email "native-proof@example.invalid"
perl -0pi -e \
  's/RawUtxoStoreTest[.]reopenPersisted/RawUtxoStoreTest.buildGetRoundTrip/' \
  "$wrong_row_seed/config/architecture/r12-native-proof-rows.tsv"
git -C "$wrong_row_seed" add config/architecture/r12-native-proof-rows.tsv
git -C "$wrong_row_seed" -c commit.gpgsign=false commit -qm "fixture: corrupt native row contract"
wrong_row_sha=$(git -C "$wrong_row_seed" rev-parse HEAD)
wrong_row_tool="$TMP/wrong-row-tool"
wrong_row_source="$TMP/wrong-row-source"
git clone -q --no-local --no-hardlinks "$wrong_row_seed" "$wrong_row_tool"
git clone -q --no-local --no-hardlinks "$wrong_row_seed" "$wrong_row_source"
find "$wrong_row_tool/fixture-native" "$wrong_row_source/fixture-native" \
  -type f -exec chmod 0444 {} +
wrong_row_common=(
  --fixture-mode
  --repository "$wrong_row_source"
  --source-sha "$wrong_row_sha"
  --gradle "$fake_gradle"
  --java "$fake_java"
  --cargo "$fake_cargo"
  --rustc "$fake_rustc"
  --git "$fake_git"
  --perl "$fake_perl"
  --output "$output_parent/wrong-row-contract"
)
expect_failure "semantic native row contract" "native row contract mismatch" \
  "$wrong_row_tool/scripts/architecture/run-local-split-native-proof.sh" \
    "${wrong_row_common[@]}"

native_mutation_repository="$TMP/native-mutation-source"
git clone -q --no-local --no-hardlinks "$seed_repository" "$native_mutation_repository"
find "$native_mutation_repository/fixture-native" -type f -exec chmod 0444 {} +
native_mutation_common=(
  --fixture-mode
  --repository "$native_mutation_repository"
  --source-sha "$source_sha"
  --gradle "$fake_gradle"
  --java "$fake_java"
  --cargo "$fake_cargo"
  --rustc "$fake_rustc"
  --git "$fake_git"
  --perl "$fake_perl"
  --output "$output_parent/native-swap"
)
expect_failure "native input coherent swap" "native input changed after snapshot" \
  env BEAN_NATIVE_PROOF_FIXTURE_MUTATE_NATIVE=1 \
    "$coordinator" "${native_mutation_common[@]}"
mutated_tools="$TMP/mutated-tools"
cp -R "$tools" "$mutated_tools"
chmod u+w "$mutated_tools"
cp "$fake_git" "$mutated_tools/git"
cp "$fake_perl" "$mutated_tools/perl"
find "$mutated_tools" -type f -exec chmod 0555 {} +
find "$mutated_tools" -type d -exec chmod 0555 {} +
tool_mutation_common=(
  --fixture-mode
  --repository "$source_repository"
  --source-sha "$source_sha"
  --gradle "$mutated_tools/gradle"
  --java "$mutated_tools/jdk/bin/java"
  --cargo "$mutated_tools/cargo"
  --rustc "$mutated_tools/rustc"
  --git "$mutated_tools/git"
  --perl "$mutated_tools/perl"
  --output "$output_parent/tool-swap"
)
expect_failure "runtime tool coherent swap" "runtime tool changed after execution" \
  env BEAN_NATIVE_PROOF_FIXTURE_MUTATE_TOOL=1 \
    "$coordinator" "${tool_mutation_common[@]}"

mutable_git_tools="$TMP/mutable-git-tools"
mkdir "$mutable_git_tools"
mutable_fake_git="$mutable_git_tools/git"
cp "$fake_git" "$mutable_fake_git"
chmod 0555 "$mutable_fake_git"
mutable_tool_common=("${common[@]/$fake_git/$mutable_fake_git}")
mutable_tool_common=("${mutable_tool_common[@]:0:${#mutable_tool_common[@]}-2}" \
  --output "$output_parent/mutable-tool-ancestor")
expect_failure "runtime tool writable ancestor" \
  "Git executable ancestor must be immutable" \
  "$coordinator" "${mutable_tool_common[@]}"

atomic_git_tools="$TMP/atomic-git-tools"
mkdir "$atomic_git_tools"
atomic_fake_git="$atomic_git_tools/git"
cp "$fake_git" "$atomic_fake_git"
chmod 0555 "$atomic_fake_git"
chmod 0555 "$atomic_git_tools"
atomic_tool_common=("${common[@]/$fake_git/$atomic_fake_git}")
atomic_tool_common=("${atomic_tool_common[@]:0:${#atomic_tool_common[@]}-2}" \
  --output "$output_parent/atomic-tool-ancestor")
expect_failure "runtime tool atomic ancestor replacement" \
  "Git executable" \
  env BEAN_NATIVE_PROOF_TEST_SWAP_GIT_ROOT="$atomic_git_tools" \
    "$coordinator" "${atomic_tool_common[@]}"

negative_root="$TMP/negative"
mkdir "$negative_root"

make_mutable_copy "$bundle" "$negative_root/wrong-source"
perl -0pi -e 's/^source_sha=[0-9a-f]{40}$/source_sha=0000000000000000000000000000000000000000/m' \
  "$negative_root/wrong-source/manifest.tsv"
seal_tree "$negative_root/wrong-source"
expect_failure "wrong source" "bundle source SHA differs" \
  verify_fixture "$negative_root/wrong-source"

make_mutable_copy "$bundle" "$negative_root/wrong-platform"
perl -0pi -e 's{^platform=fixture/fixture$}{platform=darwin/aarch64}m' \
  "$negative_root/wrong-platform/manifest.tsv"
seal_tree "$negative_root/wrong-platform"
expect_failure "wrong platform" "fixture proof platform mismatch" \
  verify_fixture "$negative_root/wrong-platform"

make_mutable_copy "$bundle" "$negative_root/wrong-rows"
perl -0pi -e 's/^rows=.*$/rows=NATIVE-CRYPTO,NATIVE-STORAGE/m' \
  "$negative_root/wrong-rows/manifest.tsv"
seal_tree "$negative_root/wrong-rows"
expect_failure "wrong rows" "native proof rows mismatch" \
  verify_fixture "$negative_root/wrong-rows"

make_mutable_copy "$bundle" "$negative_root/skipped"
skipped_relative=runs/one/junit/TEST-com.zw3rk.bean.crypto.sodium.Ed25519BatchNativeTest.xml
perl -0pi -e 's/skipped="0"/skipped="1"/' "$negative_root/skipped/$skipped_relative"
rehash_payload "$negative_root/skipped" "$skipped_relative"
seal_tree "$negative_root/skipped"
expect_failure "skipped native suite" "JUnit suite was skipped or failed" \
  verify_fixture "$negative_root/skipped"

make_mutable_copy "$bundle" "$negative_root/forged-suite"
forged_relative=runs/one/junit/TEST-com.zw3rk.bean.node.ProcessMemoryTest.xml
perl -0pi -e 's/residentIsPlausibleOnDarwinOrLinux/heapIsAlwaysReadable/' \
  "$negative_root/forged-suite/$forged_relative"
rehash_payload "$negative_root/forged-suite" "$forged_relative"
seal_tree "$negative_root/forged-suite"
expect_failure "forged native suite" "JUnit testcase mismatch" \
  verify_fixture "$negative_root/forged-suite"

make_mutable_copy "$bundle" "$negative_root/comment-forged-suite"
comment_relative=runs/one/junit/TEST-com.zw3rk.bean.crypto.sodium.Ed25519BatchNativeTest.xml
CLASS=com.zw3rk.bean.crypto.sodium.Ed25519BatchNativeTest perl -0pi -e '
  my @name = qw(
    acceptsAWholeBatchOfValidSignatures
    rejectsABatchWithOneCorruptedSignature
    rejectsABatchWithAWrongMessage
    emptyBatchIsVacuouslyValid
    mismatchedListSizesThrow
  );
  my $comment = "<!-- "
    . join(" ", map { qq{<testcase name="$_" classname="$ENV{CLASS}"/>} } @name)
    . " -->";
  s{(?:\s*<testcase\b[^>]*/>){5}}{\n  $comment};
' "$negative_root/comment-forged-suite/$comment_relative"
rehash_run_entry "$negative_root/comment-forged-suite" "$comment_relative"
seal_tree "$negative_root/comment-forged-suite"
expect_failure "comment-forged native suite" "JUnit testcase mismatch" \
  verify_fixture "$negative_root/comment-forged-suite"

make_mutable_copy "$bundle" "$negative_root/missing-secp"
secp_relative=runs/two/logs/node-smoke.log
perl -0pi -e 's{ secp256k1=[^\r\n]+}{}' "$negative_root/missing-secp/$secp_relative"
rehash_payload "$negative_root/missing-secp" "$secp_relative"
seal_tree "$negative_root/missing-secp"
expect_failure "missing secp marker" "node native smoke marker mismatch" \
  verify_fixture "$negative_root/missing-secp"

make_mutable_copy "$bundle" "$negative_root/swapped-log"
mv "$negative_root/swapped-log/runs/one/logs/crypto.log" \
  "$negative_root/swapped-log/runs/one/logs/crypto.swap"
mv "$negative_root/swapped-log/runs/two/logs/crypto.log" \
  "$negative_root/swapped-log/runs/one/logs/crypto.log"
mv "$negative_root/swapped-log/runs/one/logs/crypto.swap" \
  "$negative_root/swapped-log/runs/two/logs/crypto.log"
rehash_payload "$negative_root/swapped-log" runs/one/logs/crypto.log
rehash_payload "$negative_root/swapped-log" runs/two/logs/crypto.log
seal_tree "$negative_root/swapped-log"
expect_failure "swapped run logs" "execution log run marker mismatch" \
  verify_fixture "$negative_root/swapped-log"

make_mutable_copy "$bundle" "$negative_root/forged-arguments"
perl -0pi -e 's/--dependency-verification=strict/--dependency-verification=lenient/' \
  "$negative_root/forged-arguments/actual-arguments.tsv"
rehash_payload "$negative_root/forged-arguments" actual-arguments.tsv
seal_tree "$negative_root/forged-arguments"
expect_failure "forged tool arguments" "actual tool arguments mismatch" \
  verify_fixture "$negative_root/forged-arguments"

make_mutable_copy "$bundle" "$negative_root/extra-file"
printf 'smuggled\n' >"$negative_root/extra-file/extra"
seal_tree "$negative_root/extra-file"
expect_failure "extra file" "bundle file inventory differs" \
  verify_fixture "$negative_root/extra-file"

make_mutable_copy "$bundle" "$negative_root/truncated"
sed -i.bak '$d' "$negative_root/truncated/manifest.tsv"
rm "$negative_root/truncated/manifest.tsv.bak"
seal_tree "$negative_root/truncated"
expect_failure "truncated manifest" "manifest payload inventory mismatch" \
  verify_fixture "$negative_root/truncated"

make_mutable_copy "$bundle" "$negative_root/malformed"
printf 'authority=smuggled\n' >>"$negative_root/malformed/manifest.tsv"
seal_tree "$negative_root/malformed"
expect_failure "malformed manifest" "manifest payload row is malformed" \
  verify_fixture "$negative_root/malformed"

make_mutable_copy "$bundle" "$negative_root/writable"
seal_tree "$negative_root/writable"
chmod u+w "$negative_root/writable/runs/one/result.properties"
expect_failure "writable payload" "proof entry must be immutable" \
  verify_fixture "$negative_root/writable"

make_mutable_copy "$bundle" "$negative_root/symlink"
rm "$negative_root/symlink/runs/one/result.properties"
ln -s ../two/result.properties "$negative_root/symlink/runs/one/result.properties"
seal_tree "$negative_root/symlink"
expect_failure "symlink payload" "symlink or special entry" \
  verify_fixture "$negative_root/symlink"

make_mutable_copy "$bundle" "$negative_root/hardlink"
rm "$negative_root/hardlink/runs/one/result.properties"
ln "$negative_root/hardlink/runs/two/result.properties" \
  "$negative_root/hardlink/runs/one/result.properties"
seal_tree "$negative_root/hardlink"
expect_failure "hardlink payload" "proof file must not be a hard link" \
  verify_fixture "$negative_root/hardlink"

printf 'PASS: local native proof coordinator and verifier fixtures\n'
