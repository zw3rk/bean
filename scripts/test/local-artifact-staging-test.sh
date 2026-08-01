#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
GENERATOR="$ROOT/scripts/generate-local-artifact-evidence.sh"
VERIFIER="$ROOT/scripts/verify-local-artifact-repository.sh"
WRAPPER="$ROOT/scripts/stage-local-artifact-repository.sh"
CONSUMER="$ROOT/scripts/run-external-consumer.sh"
TABLE="$ROOT/config/architecture/zw3rk-artifact-family.tsv"
SOURCE_SHA=$(git -C "$ROOT" rev-parse HEAD)
VERSION="0.1.0-cut.${SOURCE_SHA:0:12}"
GROUP_PATH=com/zw3rk/bean
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-local-artifact-staging-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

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

SOURCE_BINDING_ACCEPTANCES=0

record_source_binding_failure() {
  local label=$1
  local expected=$2
  shift 2
  local output
  if output=$("$@" 2>&1); then
    printf 'RED: %s unexpectedly passed\n' "$label" >&2
    SOURCE_BINDING_ACCEPTANCES=$((SOURCE_BINDING_ACCEPTANCES + 1))
    return
  fi
  assert_contains "$label" "$output" "$expected"
}

write_pom() {
  local path=$1
  local artifact=$2
  local platform=$3
  local version=${4:-$VERSION}
  {
    printf '<project><modelVersion>4.0.0</modelVersion>'
    printf '<groupId>com.zw3rk.bean</groupId>'
    printf '<artifactId>%s</artifactId><version>%s</version>' "$artifact" "$version"
    if [[ "$platform" == 1 ]]; then
      printf '<dependencyManagement><dependencies>'
      while IFS=$'\t' read -r _ dependency dependency_kind _; do
        [[ "$dependency_kind" == "library" ]] || continue
        printf '<dependency><groupId>com.zw3rk.bean</groupId>'
        printf '<artifactId>%s</artifactId><version>%s</version>' "$dependency" "$version"
        printf '<scope>runtime</scope></dependency>'
      done < <(tail -n +2 "$TABLE")
      printf '</dependencies></dependencyManagement>'
    fi
    printf '</project>\n'
  } >"$path"
}

write_module_metadata() {
  local path=$1
  local artifact=$2
  local platform=$3
  local version=${4:-$VERSION}
  {
    printf '{"formatVersion":"1.1","component":'
    printf '{"group":"com.zw3rk.bean","module":"%s","version":"%s"}' \
      "$artifact" "$version"
    if [[ "$platform" == 1 ]]; then
      printf ',"variants":[{"name":"apiElements","dependencyConstraints":['
      local comma=
      while IFS=$'\t' read -r _ dependency dependency_kind _; do
        [[ "$dependency_kind" == "library" ]] || continue
        printf '%s{"group":"com.zw3rk.bean","module":"%s","version":{"requires":"%s"}}' \
          "$comma" "$dependency" "$version"
        comma=,
      done < <(tail -n +2 "$TABLE")
      printf ']}]'
    else
      printf ',"variants":[{"name":"apiElements","dependencies":[]}]'
    fi
    printf '}\n'
  } >"$path"
}

fresh_repository() {
  local name=$1
  local version=${2:-$VERSION}
  local repository="$TMP/$name"
  mkdir -p "$repository/$GROUP_PATH"
  while IFS=$'\t' read -r _ artifact kind _; do
    local coordinate="$repository/$GROUP_PATH/$artifact/$version"
    mkdir -p "$coordinate"
    write_pom "$coordinate/$artifact-$version.pom" "$artifact" \
      "$([[ "$kind" == "platform" ]] && printf 1 || printf 0)" "$version"
    write_module_metadata "$coordinate/$artifact-$version.module" "$artifact" \
      "$([[ "$kind" == "platform" ]] && printf 1 || printf 0)" "$version"
    if [[ "$kind" == "library" ]]; then
      printf 'jar:%s:%s\n' "$artifact" "$version" >"$coordinate/$artifact-$version.jar"
      printf 'sources:%s:%s\n' "$artifact" "$version" \
        >"$coordinate/$artifact-$version-sources.jar"
      printf 'javadoc:%s:%s\n' "$artifact" "$version" \
        >"$coordinate/$artifact-$version-javadoc.jar"
    fi
  done < <(tail -n +2 "$TABLE")
  printf '%s\n' "$repository"
}

[[ -x "$GENERATOR" ]] || fail "missing evidence generator: $GENERATOR"
[[ -x "$VERIFIER" ]] || fail "missing repository verifier: $VERIFIER"
[[ -x "$WRAPPER" ]] || fail "missing atomic staging wrapper: $WRAPPER"
[[ -x "$CONSUMER" ]] || fail "missing standalone consumer runner: $CONSUMER"

positive=$(fresh_repository positive)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$positive"
positive_output=$("$VERIFIER" --source-sha "$SOURCE_SHA" "$positive" 2>&1) \
  || fail "positive repository failed: $positive_output"
assert_contains "positive repository" "$positive_output" \
  "PASS: verified accepted local artifact repository"

tampered=$(fresh_repository tampered)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$tampered"
printf 'tamper\n' >>"$tampered/$GROUP_PATH/cbor/$VERSION/cbor-$VERSION.jar"
expect_failure "checksum tamper" "artifact checksum mismatch" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$tampered"

missing_sources=$(fresh_repository missing-sources)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$missing_sources"
rm "$missing_sources/$GROUP_PATH/cbor/$VERSION/cbor-$VERSION-sources.jar"
expect_failure "missing sources" "missing published file: cbor-$VERSION-sources.jar" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$missing_sources"

forbidden=$(fresh_repository forbidden)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$forbidden"
mkdir -p "$forbidden/$GROUP_PATH/node-app/$VERSION"
expect_failure "forbidden coordinate" "repository contains unallowlisted coordinate: node-app" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$forbidden"

forbidden_commons=$(fresh_repository forbidden-commons)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$forbidden_commons"
mkdir -p "$forbidden_commons/$GROUP_PATH/bean-commons/$VERSION"
expect_failure "owner source in zw3rk ledger" \
  "repository contains unallowlisted coordinate: bean-commons" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$forbidden_commons"

metadata=$(fresh_repository metadata)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$metadata"
printf '<metadata/>\n' >"$metadata/$GROUP_PATH/cbor/maven-metadata.xml"
expect_failure "nondeterministic Maven metadata" "maven-metadata files are forbidden" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$metadata"

metadata_checksum=$(fresh_repository metadata-checksum)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$metadata_checksum"
printf 'mutable-checksum\n' >"$metadata_checksum/$GROUP_PATH/cbor/maven-metadata.xml.sha256"
expect_failure "nondeterministic Maven metadata checksum" "maven-metadata files are forbidden" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$metadata_checksum"

snapshot=$(fresh_repository snapshot)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$snapshot"
printf 'mutable\n' >"$snapshot/$GROUP_PATH/cbor/cbor-SNAPSHOT.jar"
expect_failure "snapshot artifact" "mutable artifact path is forbidden" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$snapshot"

wrong_source=$(fresh_repository wrong-source)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$wrong_source"
sed -i.bak 's/^source_sha=.*/source_sha=0000000000000000000000000000000000000000/' \
  "$wrong_source/.bean-evidence/provenance.properties"
rm "$wrong_source/.bean-evidence/provenance.properties.bak"
expect_failure "wrong provenance" "provenance source SHA mismatch" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$wrong_source"

missing_family_status=$(fresh_repository missing-family-status)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$missing_family_status"
sed -i.bak '/^artifact_family_status=/d' \
  "$missing_family_status/.bean-evidence/provenance.properties"
rm "$missing_family_status/.bean-evidence/provenance.properties.bak"
expect_failure "missing accepted family status" \
  "provenance accepted artifact-family status missing" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$missing_family_status"

provisional_family_status=$(fresh_repository provisional-family-status)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$provisional_family_status"
sed -i.bak 's/^artifact_family_status=.*/artifact_family_status=provisional/' \
  "$provisional_family_status/.bean-evidence/provenance.properties"
rm "$provisional_family_status/.bean-evidence/provenance.properties.bak"
expect_failure "provisional artifact family provenance" \
  "provenance accepted artifact-family status missing" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$provisional_family_status"

bad_sbom=$(fresh_repository bad-sbom)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$bad_sbom"
printf '\n' >>"$bad_sbom/.bean-evidence/sbom.cdx.json"
expect_failure "stale SBOM" "stale deterministic artifact evidence" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$bad_sbom"

source_identity="$TMP/source-identity"
git clone -q --shared "$ROOT" "$source_identity"
"$VERIFIER" --source-repository "$source_identity" \
  --source-sha "$SOURCE_SHA" "$positive" >/dev/null
printf 'dirty\n' >"$source_identity/untracked-proof-input"
expect_failure "dirty verifier source" "verifier source repository must be clean" \
  "$VERIFIER" --source-repository "$source_identity" \
  --source-sha "$SOURCE_SHA" "$positive"
rm "$source_identity/untracked-proof-input"
git -C "$source_identity" checkout -q --detach HEAD^
expect_failure "wrong verifier source HEAD" \
  "source SHA does not equal verifier source HEAD" \
  "$VERIFIER" --source-repository "$source_identity" \
  --source-sha "$SOURCE_SHA" "$positive"
git -C "$source_identity" checkout -q --detach "$SOURCE_SHA"

foreign_cwd="$TMP/foreign-cwd"
foreign_output="$TMP/foreign-cwd-artifacts"
foreign_gradle="$TMP/foreign-cwd-gradle"
foreign_gradle_pwd="$TMP/foreign-cwd-gradle.pwd"
foreign_gradle_fixture=$(fresh_repository foreign-cwd-gradle-fixture)
foreign_source_root=$(cd "$source_identity" && pwd -P)
mkdir "$foreign_cwd"
cat >"$foreign_gradle" <<'FAKE_FOREIGN_CWD_GRADLE'
#!/usr/bin/env bash
set -euo pipefail

printf '%s\n' "$PWD" >"$BEAN_TEST_GRADLE_PWD"
staging="$PWD/build/cut04/maven-staging"
rm -rf "$staging"
mkdir -p "$staging"
cp -R "$BEAN_TEST_GRADLE_FIXTURE/." "$staging/"
FAKE_FOREIGN_CWD_GRADLE
chmod 0755 "$foreign_gradle"
if ! foreign_output_log=$(
  cd "$foreign_cwd"
  BEAN_TEST_GRADLE_FIXTURE="$foreign_gradle_fixture" \
    BEAN_TEST_GRADLE_PWD="$foreign_gradle_pwd" \
    "$source_identity/scripts/stage-local-artifact-repository.sh" \
    --source-sha "$SOURCE_SHA" --output "$foreign_output" --gradle "$foreign_gradle" 2>&1
); then
  fail "foreign-CWD staging failed after Gradle ran in $(<"$foreign_gradle_pwd"): $foreign_output_log"
fi
[[ "$(<"$foreign_gradle_pwd")" == "$foreign_source_root" ]] \
  || fail "artifact staging invoked Gradle outside repository root: $(<"$foreign_gradle_pwd")"
assert_contains "foreign-CWD staging" "$foreign_output_log" \
  "PASS: atomically staged disposable local artifact repository"

unrelated_source="$TMP/unrelated-source"
git init -q "$unrelated_source"
git -C "$unrelated_source" config user.name "Artifact proof fixture"
git -C "$unrelated_source" config user.email "artifact-proof@example.invalid"
printf 'this commit deliberately lacks the verifier, table, and checker\n' \
  >"$unrelated_source/README"
git -C "$unrelated_source" add README
git -C "$unrelated_source" -c commit.gpgsign=false commit -qm \
  "fixture: unrelated source repository"
unrelated_sha=$(git -C "$unrelated_source" rev-parse HEAD)
unrelated_version="0.1.0-cut.${unrelated_sha:0:12}"
unrelated_repository=$(fresh_repository unrelated-artifacts "$unrelated_version")
"$GENERATOR" --write --source-sha "$unrelated_sha" \
  --repository "$unrelated_repository"
[[ ! -e "$unrelated_source/scripts/verify-local-artifact-repository.sh" ]] \
  || fail "unrelated source fixture unexpectedly contains the verifier"
record_source_binding_failure "unrelated verifier source repository" \
  "verifier script root HEAD does not equal source SHA" \
  "$VERIFIER" --source-repository "$unrelated_source" \
  --source-sha "$unrelated_sha" "$unrelated_repository"

symlink_repository="$TMP/symlink-repository"
ln -s "$positive" "$symlink_repository"
expect_failure "repository symlink" "repository path must not be a symlink" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$symlink_repository"

internal_symlink=$(fresh_repository internal-symlink)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$internal_symlink"
ln -s "$internal_symlink/.bean-evidence/provenance.properties" \
  "$internal_symlink/provenance-link"
expect_failure "repository internal symlink" \
  "artifact repository must not contain symlinks" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$internal_symlink"

first_repeat=$(fresh_repository first-repeat)
second_repeat=$(fresh_repository second-repeat)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$first_repeat"
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$second_repeat"
canonical_first_repeat="$(cd "$first_repeat" && pwd -P)"
tuple="$TMP/artifact-tuple.properties"
"$VERIFIER" --source-sha "$SOURCE_SHA" \
  --compare-repository "$second_repeat" --tuple-output "$tuple" "$first_repeat" \
  >/dev/null

source_subdirectory_tuple="$source_identity/artifact-tuple.properties"
record_source_binding_failure "verifier source repository subdirectory" \
  "verifier source repository must name its Git top-level" \
  "$VERIFIER" --source-repository "$source_identity/scripts" \
  --source-sha "$SOURCE_SHA" --compare-repository "$second_repeat" \
  --tuple-output "$source_subdirectory_tuple" "$first_repeat"
rm -f "$source_subdirectory_tuple"
[[ -z "$(git -C "$source_identity" status --porcelain=v1 --untracked-files=all)" ]] \
  || fail "source-subdirectory negative left its source fixture dirty"
((SOURCE_BINDING_ACCEPTANCES == 0)) \
  || fail "$SOURCE_BINDING_ACCEPTANCES source-binding negatives unexpectedly passed"

grep -Fxq 'format=bean-local-split-artifact-tuple-v1' "$tuple" \
  || fail "reproducibility comparison omitted tuple format"
grep -Fxq "cut_sha=$SOURCE_SHA" "$tuple" \
  || fail "reproducibility comparison omitted exact source SHA"
grep -Fxq "version=$VERSION" "$tuple" \
  || fail "reproducibility comparison omitted exact version"
ledger_sha=$(
  perl -MDigest::SHA=sha256_hex -0777 -ne 'print sha256_hex($_)' \
    "$first_repeat/.bean-evidence/sha256sums.tsv"
)
grep -Fxq "ledger_sha256=$ledger_sha" "$tuple" \
  || fail "reproducibility comparison recorded the wrong ledger SHA-256"
tree_sha=$(
  (
    cd "$first_repeat"
    find . -type f -print0 | LC_ALL=C sort -z | xargs -0 shasum -a 256
  ) | shasum -a 256 | awk '{print $1}'
)
grep -Fxq "repository_tree_sha256=$tree_sha" "$tuple" \
  || fail "reproducibility comparison recorded a non-runner tree SHA-256"
"$VERIFIER" --source-sha "$SOURCE_SHA" \
  --artifact-tuple "$tuple" "$first_repeat" >/dev/null

mutable_tuple="$TMP/mutable-artifact-tuple.properties"
cp "$tuple" "$mutable_tuple"
chmod 0600 "$mutable_tuple"
expect_failure "mutable tuple" "artifact tuple must not be writable" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" \
  --artifact-tuple "$mutable_tuple" "$first_repeat"

different_repeat=$(fresh_repository different-repeat)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$different_repeat"
mkdir "$different_repeat/unexpected-empty-directory"
expect_failure "complete tree mismatch" \
  "artifact repositories are not completely byte-identical" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" \
  --compare-repository "$different_repeat" \
  --tuple-output "$TMP/different-tuple.properties" "$first_repeat"
[[ ! -e "$TMP/different-tuple.properties" ]] \
  || fail "failed comparison left a tuple output"

expect_failure "mutable comparison input" "maven-metadata files are forbidden" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" \
  --compare-repository "$metadata" \
  --tuple-output "$TMP/mutable-tuple.properties" "$first_repeat"
[[ ! -e "$TMP/mutable-tuple.properties" ]] \
  || fail "mutable comparison left a tuple output"

bad_tuple="$TMP/bad-artifact-tuple.properties"
cp "$tuple" "$bad_tuple"
sed -i.bak \
  's/^ledger_sha256=.*/ledger_sha256=0000000000000000000000000000000000000000000000000000000000000000/' \
  "$bad_tuple"
rm "$bad_tuple.bak"
expect_failure "tuple ledger mismatch" "artifact tuple ledger SHA-256 mismatch" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" \
  --artifact-tuple "$bad_tuple" "$first_repeat"

symlink_tuple="$TMP/symlink-artifact-tuple.properties"
ln -s "$tuple" "$symlink_tuple"
expect_failure "tuple symlink" \
  "artifact tuple must be one canonical non-symlink regular file" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" \
  --artifact-tuple "$symlink_tuple" "$first_repeat"

expect_failure "tuple non-overwrite" "tuple output target already exists" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" \
  --compare-repository "$second_repeat" --tuple-output "$tuple" "$first_repeat"

fake_gradle="$TMP/fake-gradle"
gradle_capture="$TMP/gradle-capture"
cat >"$fake_gradle" <<'FAKE_GRADLE'
#!/usr/bin/env bash
set -euo pipefail
for argument in "$@"; do
  if [[ "$argument" == clean ]]; then
    printf '%s\n' "$*" >>"$BEAN_TEST_GRADLE_CAPTURE"
    exit 97
  fi
done
exit 1
FAKE_GRADLE
chmod 0755 "$fake_gradle"
before_consumer_tree=$(
  (
    cd "$first_repeat"
    find . -type f -print0 | LC_ALL=C sort -z | xargs -0 shasum -a 256
  ) | shasum -a 256 | awk '{print $1}'
)
for owner in kalxas bitgongjakso; do
  if BEAN_TEST_GRADLE_CAPTURE="$gradle_capture" GRADLE="$fake_gradle" \
    "$CONSUMER" --owner "$owner" \
    --artifact-repository "$first_repeat" --artifact-tuple "$tuple" \
    >"$TMP/consumer-$owner.out" 2>&1; then
    fail "$owner exact-tuple fixture unexpectedly completed with a rejecting fake Gradle"
  fi
done
[[ "$(grep -Fc -- "-Pzw3rkCutRepository=$canonical_first_repeat" "$gradle_capture")" -eq 2 ]] \
  || fail "both owners did not reach the positive cold build with one exact repository"
[[ "$(grep -Fc -- "-Pzw3rkCutVersion=$VERSION" "$gradle_capture")" -eq 2 ]] \
  || fail "both owners did not consume one exact immutable version"
[[ "$(grep -Fc -- "-Pzw3rkCutLedgerSha256=$ledger_sha" "$gradle_capture")" -eq 2 ]] \
  || fail "both owners did not consume one exact producer ledger"
after_consumer_tree=$(
  (
    cd "$first_repeat"
    find . -type f -print0 | LC_ALL=C sort -z | xargs -0 shasum -a 256
  ) | shasum -a 256 | awk '{print $1}'
)
[[ "$after_consumer_tree" == "$before_consumer_tree" ]] \
  || fail "exact-repository consumer mode mutated its supplied repository"

rm -f "$gradle_capture"
expect_failure "consumer tuple mismatch" "artifact tuple ledger SHA-256 mismatch" \
  env BEAN_TEST_GRADLE_CAPTURE="$gradle_capture" GRADLE="$fake_gradle" \
  "$CONSUMER" --owner kalxas \
  --artifact-repository "$first_repeat" --artifact-tuple "$bad_tuple"
[[ ! -e "$gradle_capture" ]] \
  || fail "consumer invoked Gradle after rejecting a mismatched artifact tuple"

existing_target="$TMP/existing-target"
mkdir "$existing_target"
expect_failure "non-overwrite" "output target already exists" \
  "$WRAPPER" --source-sha "$SOURCE_SHA" --output "$existing_target"

expect_failure "source-tree output" "output target must be outside the source repository" \
  "$WRAPPER" --source-sha "$SOURCE_SHA" --output "$ROOT/build/forbidden-final"

printf 'PASS: local artifact staging fixtures\n'
