#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
COORDINATOR_SOURCE="$ROOT/scripts/architecture/run-local-split-native-proof.sh"
VERIFIER_SOURCE="$ROOT/scripts/architecture/verify-local-split-native-proof.sh"
ROWS_SOURCE="$ROOT/config/architecture/r12-native-proof-rows.tsv"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-local-native-proof-test.XXXXXX")
TMP=$(cd "$TMP" && pwd -P)
trap 'find -P "$TMP" -type d -exec chmod u+rwx {} + 2>/dev/null || true; rm -rf "$TMP"' EXIT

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
mkdir "$tools"
fake_gradle="$tools/gradle"
fake_java="$tools/java"
fake_cargo="$tools/cargo"
fake_rustc="$tools/rustc"
system_git=$(command -v git)
[[ "$system_git" == /* ]] || fail "test requires an absolute git executable"
fake_git="$tools/git"
cp "$system_git" "$fake_git"

cat >"$fake_gradle" <<'FAKE_GRADLE'
#!/usr/bin/env bash
set -euo pipefail
if [[ " $* " == *" --version "* ]]; then
  printf '%s\n' \
    '------------------------------------------------------------' \
    'Gradle 9.4.1' \
    '------------------------------------------------------------' \
    'JVM: 25 (Fixture)'
  exit 0
fi
for required in \
  --no-daemon --no-build-cache --rerun-tasks --refresh-dependencies \
  --max-workers=1 --console=plain --dependency-verification=strict; do
  [[ " $* " == *" $required "* ]] || {
    printf 'fake gradle: missing strict flag %s\n' "$required" >&2
    exit 1
  }
done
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
    xml node-app com.zw3rk.bean.node.ProcessMemoryTest \
      residentIsPlausibleOnDarwinOrLinux
    printf 'NATIVE_DIFFUSION_JUNIT_OK process-memory\n'
    ;;
  *" :storage:test "*)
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
chmod 0555 "$fake_gradle" "$fake_java" "$fake_cargo" "$fake_rustc" "$fake_git"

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
    --git "$fake_git"
}
verify_without_fixture_opt_in() {
  "$verifier" \
    --repository "$source_repository" \
    --bundle "$1" \
    --gradle "$fake_gradle" \
    --java "$fake_java" \
    --cargo "$fake_cargo" \
    --rustc "$fake_rustc" \
    --git "$fake_git"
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
  --output "$bundle"
)

"$coordinator" "${common[@]}" >"$TMP/positive.out"
grep -Fq 'PASS: immutable two-run local native proof' "$TMP/positive.out" \
  || fail "coordinator omitted its terminal marker"
verify_fixture "$bundle" >"$TMP/verify.out"
grep -Fq 'verified_rows=NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE' \
  "$TMP/verify.out" || fail "verifier omitted exact native rows"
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
[[ "$(find "$output_parent" -maxdepth 1 -type d -name '.native-proof.work.*' -print -quit)" == "" ]] \
  || fail "coordinator retained private build work"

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
  --output "$output_parent/native-swap"
)
expect_failure "native input coherent swap" "native input changed after snapshot" \
  env BEAN_NATIVE_PROOF_FIXTURE_MUTATE_NATIVE=1 \
    "$coordinator" "${native_mutation_common[@]}"
mutated_tools="$TMP/mutated-tools"
cp -R "$tools" "$mutated_tools"
find "$mutated_tools" -type f -exec chmod 0555 {} +
tool_mutation_common=(
  --fixture-mode
  --repository "$source_repository"
  --source-sha "$source_sha"
  --gradle "$mutated_tools/gradle"
  --java "$mutated_tools/java"
  --cargo "$mutated_tools/cargo"
  --rustc "$mutated_tools/rustc"
  --git "$mutated_tools/git"
  --output "$output_parent/tool-swap"
)
expect_failure "runtime tool coherent swap" "runtime tool changed after execution" \
  env BEAN_NATIVE_PROOF_FIXTURE_MUTATE_TOOL=1 \
    "$coordinator" "${tool_mutation_common[@]}"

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
