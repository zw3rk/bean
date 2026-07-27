#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
PACKAGER_SOURCE="$ROOT/scripts/architecture/package-local-split-acceptance-bundle.sh"
VERIFIER_SOURCE="$ROOT/scripts/architecture/verify-local-split-acceptance-bundle.sh"
OWNER_VERIFIER_SOURCE="$ROOT/scripts/architecture/verify-owner-cold-proof-bundle.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-local-split-acceptance-test.XXXXXX")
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
  shasum -a 256 "$1" | awk '{print $1}'
}

path_identity() {
  if stat -c '%d:%i' "$1" >/dev/null 2>&1; then
    stat -c '%d:%i' "$1"
  else
    stat -f '%d:%i' "$1"
  fi
}

artifact_tree_sha256() {
  local repository=$1
  (
    cd "$repository"
    find . -type f -print0 \
      | LC_ALL=C sort -z \
      | xargs -0 shasum -a 256
  ) | shasum -a 256 | awk '{print $1}'
}

[[ -x "$PACKAGER_SOURCE" ]] \
  || fail "missing executable acceptance packager: $PACKAGER_SOURCE"
[[ -x "$VERIFIER_SOURCE" ]] \
  || fail "missing executable acceptance verifier: $VERIFIER_SOURCE"
[[ -x "$OWNER_VERIFIER_SOURCE" ]] \
  || fail "missing executable owner proof verifier: $OWNER_VERIFIER_SOURCE"
/bin/bash -n "$OWNER_VERIFIER_SOURCE" \
  || fail "owner proof verifier is not valid for the privileged shell"

coordinator="$TMP/coordinator"
mkdir -p "$coordinator/scripts/architecture" "$coordinator/scripts"
cp "$PACKAGER_SOURCE" \
  "$coordinator/scripts/architecture/package-local-split-acceptance-bundle.sh"
cp "$VERIFIER_SOURCE" \
  "$coordinator/scripts/architecture/verify-local-split-acceptance-bundle.sh"
cp "$ROOT/scripts/architecture/run-two-build-artifact-proof.sh" \
  "$coordinator/scripts/architecture/run-two-build-artifact-proof.sh"

cat >"$coordinator/scripts/verify-local-artifact-repository.sh" <<'FAKE_ARTIFACT'
#!/usr/bin/env bash
set -euo pipefail
source_repository=
source_sha=
artifact_tuple=
repository=
while (($#)); do
  case "$1" in
    --source-repository) shift; source_repository=${1-} ;;
    --source-sha) shift; source_sha=${1-} ;;
    --artifact-tuple) shift; artifact_tuple=${1-} ;;
    -*) printf 'fake artifact verifier: unexpected argument %s\n' "$1" >&2; exit 2 ;;
    *) repository=$1 ;;
  esac
  shift
done
[[ "$source_sha" == "$(git -C "$source_repository" rev-parse HEAD)" ]] \
  || { printf 'fake artifact verifier: source mismatch\n' >&2; exit 1; }
[[ -d "$repository" && -f "$artifact_tuple" ]] \
  || { printf 'fake artifact verifier: missing input\n' >&2; exit 1; }
printf 'PASS fake artifact repository\n'
FAKE_ARTIFACT
chmod 0755 "$coordinator/scripts/verify-local-artifact-repository.sh"
cp "$coordinator/scripts/verify-local-artifact-repository.sh" \
  "$coordinator/scripts/stage-local-artifact-repository.sh"

cat >"$coordinator/scripts/architecture/verify-owner-cold-proof-bundle.sh" <<'FAKE_OWNER'
#!/usr/bin/env bash
set -euo pipefail
repository=
bundle=
owner=
cut_sha=
version=
while (($#)); do
  case "$1" in
    --repository) shift; repository=${1-} ;;
    --bundle) shift; bundle=${1-} ;;
    --owner) shift; owner=${1-} ;;
    --cut-sha) shift; cut_sha=${1-} ;;
    --version) shift; version=${1-} ;;
    *) printf 'fake owner verifier: unexpected argument %s\n' "$1" >&2; exit 2 ;;
  esac
  shift
done
[[ "$cut_sha" == "$(git -C "$repository" rev-parse HEAD)" ]] \
  || { printf 'fake owner verifier: source mismatch\n' >&2; exit 1; }
grep -Fxq "owner=$owner" "$bundle/manifest.tsv"
grep -Fxq "cut_sha=$cut_sha" "$bundle/manifest.tsv"
grep -Fxq "version=$version" "$bundle/manifest.tsv"
printf 'bundle_sha256=%s\n' "$(shasum -a 256 "$bundle/manifest.tsv" | awk '{print $1}')"
FAKE_OWNER
chmod 0755 "$coordinator/scripts/architecture/verify-owner-cold-proof-bundle.sh"

cat >"$coordinator/scripts/architecture/verify-local-split-native-proof.sh" <<'FAKE_NATIVE'
#!/usr/bin/env bash
set -euo pipefail
repository=
bundle=
while (($#)); do
  case "$1" in
    --repository) shift; repository=${1-} ;;
    --bundle) shift; bundle=${1-} ;;
    --gradle|--java|--cargo|--rustc|--git) shift ;;
    *) printf 'fake native verifier: unexpected argument %s\n' "$1" >&2; exit 2 ;;
  esac
  shift
done
source_sha=$(git -C "$repository" rev-parse HEAD)
grep -Fxq 'format=bean-local-split-native-proof-v1-fixture' "$bundle/manifest.tsv"
grep -Fxq "source_sha=$source_sha" "$bundle/manifest.tsv"
printf 'source_sha=%s\n' "$source_sha"
printf 'verified_rows=NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE\n'
printf 'PASS: fake local native proof\n'
FAKE_NATIVE
chmod 0755 "$coordinator/scripts/architecture/verify-local-split-native-proof.sh"

cat >"$coordinator/scripts/architecture/verify-local-split-distribution-proof.sh" <<'FAKE_DIST'
#!/usr/bin/env bash
set -euo pipefail
repository=
bundle=
while (($#)); do
  case "$1" in
    --repository) shift; repository=${1-} ;;
    --bundle) shift; bundle=${1-} ;;
    --artifact-repository|--expected-git|--expected-gradle|--expected-java-home)
      shift
      ;;
    --expected-libsodium|--expected-libblst|--expected-libsecp256k1)
      shift
      ;;
    *) printf 'fake distribution verifier: unexpected argument %s\n' "$1" >&2; exit 2 ;;
  esac
  shift
done
source_sha=$(git -C "$repository" rev-parse HEAD)
grep -Fxq 'format=bean-local-split-distribution-proof-v1-fixture' \
  "$bundle/manifest.tsv"
grep -Fxq "source_sha=$source_sha" "$bundle/manifest.tsv"
printf 'source_sha=%s\n' "$source_sha"
printf 'verified_rows=DIST-BITGONG,DIST-KALXAS\n'
printf 'PASS: fake local distribution proof\n'
FAKE_DIST
chmod 0755 "$coordinator/scripts/architecture/verify-local-split-distribution-proof.sh"

git init -q "$coordinator"
git -C "$coordinator" config user.name "Acceptance fixture"
git -C "$coordinator" config user.email "acceptance@example.invalid"
git -C "$coordinator" add scripts
git -C "$coordinator" -c commit.gpgsign=false commit -qm \
  "fixture: add local split acceptance tools"

source_repository="$TMP/source"
git clone -q --no-local "$coordinator" "$source_repository"
source_sha=$(git -C "$source_repository" rev-parse HEAD)
version="0.1.0-cut.${source_sha:0:12}"
packager="$coordinator/scripts/architecture/package-local-split-acceptance-bundle.sh"
verifier="$coordinator/scripts/architecture/verify-local-split-acceptance-bundle.sh"

proof="$TMP/proof"
mkdir -p "$proof/r12" "$proof/artifacts/first" "$proof/artifacts/second" \
  "$proof/caches/first" "$proof/caches/second" "$proof/caches/version" \
  "$proof/owners" "$proof/output" "$proof/tools" "$proof/runtime/java-home" \
  "$proof/runtime/libsodium" "$proof/runtime/libblst" \
  "$proof/runtime/libsecp256k1" "$proof/machine/native" \
  "$proof/machine/distribution"
printf '#!/usr/bin/env bash\nprintf "Gradle 9.4.1\\n"\n' \
  >"$proof/tools/gradle"
chmod 0555 "$proof/tools/gradle"
for tool in git java cargo rustc; do
  printf '#!/usr/bin/env bash\nprintf "fixture %s\\n"\n' "$tool" \
    >"$proof/tools/$tool"
  chmod 0555 "$proof/tools/$tool"
done
{
  printf 'format=bean-local-split-native-proof-v1-fixture\n'
  printf 'source_sha=%s\n' "$source_sha"
} >"$proof/machine/native/manifest.tsv"
{
  printf 'format=bean-local-split-distribution-proof-v1-fixture\n'
  printf 'source_sha=%s\n' "$source_sha"
} >"$proof/machine/distribution/manifest.tsv"
find "$proof/machine" -type f -exec chmod 0444 {} +
find "$proof/machine" -type d -exec chmod 0555 {} +
printf 'artifact bytes\n' >"$proof/artifacts/first/artifact.bin"
cp "$proof/artifacts/first/artifact.bin" "$proof/artifacts/second/artifact.bin"
tree_sha=$(artifact_tree_sha256 "$proof/artifacts/first")
[[ "$tree_sha" == "$(artifact_tree_sha256 "$proof/artifacts/second")" ]] \
  || fail "fixture artifact repositories differ"
ledger_sha=$(printf '%064d' 2)

tuple="$proof/artifacts/tuple.properties"
{
  printf 'format=bean-local-split-artifact-tuple-v1\n'
  printf 'cut_sha=%s\n' "$source_sha"
  printf 'version=%s\n' "$version"
  printf 'ledger_sha256=%s\n' "$ledger_sha"
  printf 'repository_tree_sha256=%s\n' "$tree_sha"
} >"$tuple"
tuple_sha=$(sha256_file "$tuple")

two_build_proof="$proof/artifacts/two-build-proof.properties"
source_tree=$(git -C "$source_repository" rev-parse "$source_sha^{tree}")
stager_sha=$(sha256_file \
  "$source_repository/scripts/stage-local-artifact-repository.sh")
verifier_sha=$(sha256_file \
  "$coordinator/scripts/verify-local-artifact-repository.sh")
coordinator_sha=$(sha256_file \
  "$coordinator/scripts/architecture/run-two-build-artifact-proof.sh")
gradle_sha=$(sha256_file "$proof/tools/gradle")
{
  printf 'format=bean-two-build-artifact-proof-v1\n'
  printf 'cut_sha=%s\n' "$source_sha"
  printf 'version=%s\n' "$version"
  printf 'artifact_tuple_sha256=%s\n' "$tuple_sha"
  printf 'ledger_sha256=%s\n' "$ledger_sha"
  printf 'repository_tree_sha256=%s\n' "$tree_sha"
  printf 'source_git_tree_sha=%s\n' "$source_tree"
  printf 'artifact_stager_sha256=%s\n' "$stager_sha"
  printf 'artifact_verifier_sha256=%s\n' "$verifier_sha"
  printf 'coordinator_sha256=%s\n' "$coordinator_sha"
  printf 'gradle_executable=%s\n' "$proof/tools/gradle"
  printf 'gradle_executable_sha256=%s\n' "$gradle_sha"
  printf 'gradle_version=9.4.1\n'
  printf 'gradle_version_cache=%s\n' "$proof/caches/version"
  printf 'gradle_version_cache_identity=%s\n' \
    "$(path_identity "$proof/caches/version")"
  printf 'first_source_checkout=%s\n' "$source_repository"
  printf 'first_source_checkout_identity=%s\n' \
    "$(path_identity "$source_repository")"
  printf 'first_source_checkout_head=%s\n' "$source_sha"
  printf 'first_source_checkout_tree=%s\n' "$source_tree"
  printf 'second_source_checkout=%s\n' "$coordinator"
  printf 'second_source_checkout_identity=%s\n' \
    "$(path_identity "$coordinator")"
  printf 'second_source_checkout_head=%s\n' "$source_sha"
  printf 'second_source_checkout_tree=%s\n' "$source_tree"
  printf 'first_repository=%s\n' "$proof/artifacts/first"
  printf 'first_repository_identity=%s\n' \
    "$(path_identity "$proof/artifacts/first")"
  printf 'first_repository_tree_sha256=%s\n' "$tree_sha"
  printf 'second_repository=%s\n' "$proof/artifacts/second"
  printf 'second_repository_identity=%s\n' \
    "$(path_identity "$proof/artifacts/second")"
  printf 'second_repository_tree_sha256=%s\n' "$tree_sha"
  printf 'first_gradle_cache=%s\n' "$proof/caches/first"
  printf 'first_gradle_cache_identity=%s\n' \
    "$(path_identity "$proof/caches/first")"
  printf 'second_gradle_cache=%s\n' "$proof/caches/second"
  printf 'second_gradle_cache_identity=%s\n' \
    "$(path_identity "$proof/caches/second")"
  printf 'build_count=2\n'
  printf 'source_checkout_mode=independent-no-local\n'
  printf 'gradle_cache_mode=distinct-absent\n'
  printf 'build_cache=disabled\n'
  printf 'rerun_tasks=required\n'
} >"$two_build_proof"
chmod 0444 "$tuple" "$two_build_proof"

table_header=$'id\tkind\tbase_sha\tconsumer_owner\tconsumer_project\tconsumer_path\tprovider_project\tprovider_symbol\tprovider_source\tclassification\tpurpose\tartifact\tcompatibility\tclosure\tevidence\tremediation\tdecision\tstatus'
accepted_table="$proof/r12/accepted.tsv"
{
  printf '%s\n' "$table_header"
  printf 'ARTIFACT-CBOR\tartifact\t%s\tkalxas\tbean-index\t-\tcbor\tcandidate-artifact\tcbor/build.gradle.kts\tproposed-supported\tprovider-artifact-budget\tproject::cbor@0.0.1-SNAPSHOT\tlockstep-0.x\tapi+runtime;resolved-not-machine-verified\ttype-row-derived\t-\tD-02A\tBLOCKED-D06\n' \
    "$source_sha"
  printf 'META-BASE\tmeta\t%s\t-\t-\t-\t-\t-\t-\tproposal-only\tpinned-census\t-\tlockstep-0.x\t-\tfixture\tPKG-07B\tD-02A\tPROPOSED\n' \
    "$source_sha"
} >"$accepted_table"
cp "$accepted_table" "$proof/r12/refresh-1.tsv"
cp "$accepted_table" "$proof/r12/refresh-2.tsv"
{
  printf 'consumer_owner\tconsumer_project\tconsumer_path\tscope\tprovider_project\tprovider_symbol\tprovider_source\tevidence\n'
  printf 'kalxas\tbean-index\tbean-index/src/main/java/example/Consumer.java\tproduction\tcbor\tcom.zw3rk.bean.cbor.CborReader\tcbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java\tjdeps-bytecode\n'
} >"$proof/r12/observations-1.tsv"
cp "$proof/r12/observations-1.tsv" "$proof/r12/observations-2.tsv"

declare -a owner_args=()
for owner in zw3rk bitgongjakso kalxas; do
  owner_root="$proof/owners/$owner"
  candidate="$owner_root/candidate"
  owner_bundle="$owner_root/bundle"
  mkdir -p "$candidate/buildSrc" "$candidate/gradle" \
    "$owner_bundle/buildSrc" "$owner_bundle/gradle"
  printf 'lock for %s\n' "$owner" >"$candidate/buildSrc/gradle.lockfile"
  printf '<metadata origin="Generated by Gradle">%s</metadata>\n' "$owner" \
    >"$candidate/gradle/verification-metadata.xml"
  cp "$candidate/buildSrc/gradle.lockfile" "$owner_bundle/buildSrc/gradle.lockfile"
  printf '<metadata origin="Reviewed fixture">%s</metadata>\n' "$owner" \
    >"$owner_bundle/gradle/verification-metadata.xml"
  candidate_manifest="$candidate/candidate-manifest.tsv"
  {
    printf 'format=bean-owner-cold-proof-candidate-v1\n'
    printf 'owner=%s\n' "$owner"
    printf 'cut_sha=%s\n' "$source_sha"
    printf 'version=%s\n' "$version"
    printf 'artifact_tuple_sha256=%s\n' "$tuple_sha"
    printf 'artifact_ledger_sha256=%s\n' "$ledger_sha"
    printf 'artifact_repository_tree_sha256=%s\n' "$tree_sha"
    printf 'path\tsha256\n'
    printf 'buildSrc/gradle.lockfile\t%s\n' \
      "$(sha256_file "$candidate/buildSrc/gradle.lockfile")"
    printf 'gradle/verification-metadata.xml\t%s\n' \
      "$(sha256_file "$candidate/gradle/verification-metadata.xml")"
  } >"$candidate_manifest"
  owner_manifest="$owner_bundle/manifest.tsv"
  {
    printf 'format=bean-owner-cold-proof-bundle-v1\n'
    printf 'owner=%s\n' "$owner"
    printf 'cut_sha=%s\n' "$source_sha"
    printf 'version=%s\n' "$version"
    printf 'path\tsha256\n'
    printf 'buildSrc/gradle.lockfile\t%s\n' \
      "$(sha256_file "$owner_bundle/buildSrc/gradle.lockfile")"
    printf 'gradle/verification-metadata.xml\t%s\n' \
      "$(sha256_file "$owner_bundle/gradle/verification-metadata.xml")"
  } >"$owner_manifest"
  attestation="$owner_root/review-attestation.properties"
  {
    printf 'format=bean-owner-cold-proof-review-attestation-v1\n'
    printf 'owner=%s\n' "$owner"
    printf 'cut_sha=%s\n' "$source_sha"
    printf 'version=%s\n' "$version"
    printf 'candidate_manifest_sha256=%s\n' "$(sha256_file "$candidate_manifest")"
    printf 'reviewed_metadata_sha256=%s\n' \
      "$(sha256_file "$owner_bundle/gradle/verification-metadata.xml")"
    printf 'reviewer=fixture.%s\n' "$owner"
    printf 'reviewed_at=2026-07-27T00:00:00Z\n'
  } >"$attestation"
  find "$candidate" "$owner_bundle" -type f -exec chmod 0444 {} +
  find "$candidate" "$owner_bundle" -type d -exec chmod 0555 {} +
  chmod 0444 "$attestation"
  owner_args+=(
    "--$owner-candidate" "$candidate"
    "--$owner-review-attestation" "$attestation"
    "--$owner-owner-proof-bundle" "$owner_bundle"
  )
done

acceptance="$proof/output/acceptance"
common=(
  --repository "$source_repository"
  --source-sha "$source_sha"
  --proof-tool-root "$coordinator"
  --native-proof-bundle "$proof/machine/native"
  --distribution-proof-bundle "$proof/machine/distribution"
  --git "$proof/tools/git"
  --gradle "$proof/tools/gradle"
  --java "$proof/tools/java"
  --cargo "$proof/tools/cargo"
  --rustc "$proof/tools/rustc"
  --java-home "$proof/runtime/java-home"
  --libsodium "$proof/runtime/libsodium"
  --libblst "$proof/runtime/libblst"
  --libsecp256k1 "$proof/runtime/libsecp256k1"
  --accepted-table "$accepted_table"
  --first-refresh-table "$proof/r12/refresh-1.tsv"
  --first-observations "$proof/r12/observations-1.tsv"
  --second-refresh-table "$proof/r12/refresh-2.tsv"
  --second-observations "$proof/r12/observations-2.tsv"
  --first-artifact-repository "$proof/artifacts/first"
  --second-artifact-repository "$proof/artifacts/second"
  --first-gradle-cache "$proof/caches/first"
  --second-gradle-cache "$proof/caches/second"
  --artifact-tuple "$tuple"
  --two-build-proof "$two_build_proof"
  "${owner_args[@]}"
  --output "$acceptance"
)

"$packager" "${common[@]}" >"$proof/package.out"
grep -Fq 'PASS: packaged local split acceptance bundle' "$proof/package.out" \
  || fail "acceptance packager did not report success"
[[ -d "$acceptance" && -f "$acceptance/manifest.tsv" ]] \
  || fail "acceptance bundle was not published"

verify_common=(
  --repository "$source_repository"
  --bundle "$acceptance"
  --accepted-table "$accepted_table"
  --proof-tool-root "$coordinator"
  --artifact-repository "$proof/artifacts/first"
  --expected-git "$proof/tools/git"
  --expected-gradle "$proof/tools/gradle"
  --expected-java "$proof/tools/java"
  --expected-cargo "$proof/tools/cargo"
  --expected-rustc "$proof/tools/rustc"
  --expected-java-home "$proof/runtime/java-home"
  --expected-libsodium "$proof/runtime/libsodium"
  --expected-libblst "$proof/runtime/libblst"
  --expected-libsecp256k1 "$proof/runtime/libsecp256k1"
  --artifact-tuple "$tuple"
  --zw3rk-owner-proof-bundle "$proof/owners/zw3rk/bundle"
  --bitgongjakso-owner-proof-bundle "$proof/owners/bitgongjakso/bundle"
  --kalxas-owner-proof-bundle "$proof/owners/kalxas/bundle"
)
"$verifier" "${verify_common[@]}" >"$proof/verify.out"
grep -Fq "source_sha=$source_sha" "$proof/verify.out" \
  || fail "acceptance verifier did not emit its source identity"
grep -Fq 'machine_proof_scope=artifact+configuration+native+distribution+global-closure' \
  "$proof/verify.out" || fail "acceptance verifier emitted the wrong proof scope"
grep -Fq 'native_rows=NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE' \
  "$proof/verify.out" || fail "acceptance verifier omitted native proof rows"
grep -Fq 'distribution_rows=DIST-BITGONG,DIST-KALXAS' \
  "$proof/verify.out" || fail "acceptance verifier omitted distribution proof rows"

forged="$TMP/forged"
cp -R "$acceptance" "$forged"
find "$forged" -type d -exec chmod u+rwx {} +
chmod u+w "$forged/inputs/artifact-tuple.properties"
printf 'forged\n' >>"$forged/inputs/artifact-tuple.properties"
find "$forged" -type f -exec chmod 0444 {} +
find "$forged" -type d -exec chmod 0555 {} +
expect_failure "forged payload" "payload SHA-256 mismatch" \
  "$verifier" "${verify_common[@]/$acceptance/$forged}"

stale_attestation="$TMP/stale-attestation.properties"
cp "$proof/owners/zw3rk/review-attestation.properties" "$stale_attestation"
chmod u+w "$stale_attestation"
perl -0pi -e 's/cut_sha=[0-9a-f]{40}/cut_sha=0000000000000000000000000000000000000000/' \
  "$stale_attestation"
chmod 0444 "$stale_attestation"
stale_common=("${common[@]}")
for index in "${!stale_common[@]}"; do
  if [[ "${stale_common[$index]}" == \
    "$proof/owners/zw3rk/review-attestation.properties" ]]; then
    stale_common[$index]=$stale_attestation
  fi
done
stale_common[${#stale_common[@]}-1]="$proof/output/stale"
expect_failure "stale attestation" "review attestation CUT_SHA mismatch" \
  "$packager" "${stale_common[@]}"

swapped_common=("${common[@]}")
for index in "${!swapped_common[@]}"; do
  if [[ "${swapped_common[$index]}" == "$proof/owners/zw3rk/candidate" ]]; then
    swapped_common[$index]="$proof/owners/kalxas/candidate"
  fi
done
swapped_common[${#swapped_common[@]}-1]="$proof/output/swapped"
expect_failure "swapped candidate" "candidate owner mismatch" \
  "$packager" "${swapped_common[@]}"

trailing_attestation="$TMP/trailing-attestation.properties"
cp "$proof/owners/zw3rk/review-attestation.properties" "$trailing_attestation"
chmod u+w "$trailing_attestation"
printf 'extra=forbidden\n' >>"$trailing_attestation"
chmod 0444 "$trailing_attestation"
trailing_common=("${common[@]}")
for index in "${!trailing_common[@]}"; do
  if [[ "${trailing_common[$index]}" == \
    "$proof/owners/zw3rk/review-attestation.properties" ]]; then
    trailing_common[$index]=$trailing_attestation
  fi
done
trailing_common[${#trailing_common[@]}-1]="$proof/output/trailing"
expect_failure "trailing attestation" "review attestation is malformed" \
  "$packager" "${trailing_common[@]}"

hardlink_attestation="$TMP/hardlink-attestation.properties"
ln "$proof/owners/zw3rk/review-attestation.properties" "$hardlink_attestation"
hardlink_common=("${common[@]}")
for index in "${!hardlink_common[@]}"; do
  if [[ "${hardlink_common[$index]}" == \
    "$proof/owners/zw3rk/review-attestation.properties" ]]; then
    hardlink_common[$index]=$hardlink_attestation
  fi
done
hardlink_common[${#hardlink_common[@]}-1]="$proof/output/hardlink"
expect_failure "hardlinked attestation" "must not be a hard link" \
  "$packager" "${hardlink_common[@]}"
rm "$hardlink_attestation"

bad_proof="$TMP/bad-two-build-proof.properties"
cp "$two_build_proof" "$bad_proof"
perl -0pi -e 's/artifact_tuple_sha256=[0-9a-f]{64}/artifact_tuple_sha256=ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff/' \
  "$bad_proof"
bad_proof_common=("${common[@]}")
for index in "${!bad_proof_common[@]}"; do
  if [[ "${bad_proof_common[$index]}" == "$two_build_proof" ]]; then
    bad_proof_common[$index]=$bad_proof
  fi
done
bad_proof_common[${#bad_proof_common[@]}-1]="$proof/output/bad-proof"
expect_failure "forged two-build proof" "artifact tuple SHA-256 mismatch" \
  "$packager" "${bad_proof_common[@]}"

git -C "$coordinator" -c user.name="Acceptance fixture" \
  -c user.email="acceptance@example.invalid" -c commit.gpgsign=false \
  commit --allow-empty -qm "fixture: advance source"
advanced_sha=$(git -C "$coordinator" rev-parse HEAD)
git -C "$source_repository" fetch -q "$coordinator" "$advanced_sha"
git -C "$source_repository" checkout -q --detach "$advanced_sha"
expect_failure "stale acceptance source" "source SHA differs from repository HEAD" \
  "$verifier" "${verify_common[@]}"

printf 'PASS: local split acceptance bundle fixture\n'
