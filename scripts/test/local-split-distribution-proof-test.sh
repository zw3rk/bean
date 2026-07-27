#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
COORDINATOR_SOURCE="$ROOT/scripts/architecture/run-local-split-distribution-proof.sh"
VERIFIER_SOURCE="$ROOT/scripts/architecture/verify-local-split-distribution-proof.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-local-distribution-proof-test.XXXXXX")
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

make_mutable_copy() {
  local source=$1
  local destination=$2
  cp -R "$source" "$destination"
  find -P "$destination" -type d -exec chmod u+rwx {} +
  find -P "$destination" -type f -exec chmod u+rw {} +
}

rehash_manifest_entry() {
  local bundle=$1
  local relative=$2
  local sha
  sha=$(sha256_file "$bundle/$relative")
  RELATIVE="$relative" SHA="$sha" perl -0pi -e '
    my $relative = quotemeta($ENV{RELATIVE});
    my $sha = $ENV{SHA};
    s{^\Q$ENV{RELATIVE}\E\t[0-9a-f]{64}$}{$ENV{RELATIVE}\t$sha}m
      or die "manifest row not found\n";
  ' "$bundle/manifest.tsv"
}

remove_manifest_entry() {
  local bundle=$1
  local relative=$2
  RELATIVE="$relative" perl -0pi -e '
    s{^\Q$ENV{RELATIVE}\E\t[0-9a-f]{64}\n}{}m
      or die "manifest row not found\n";
  ' "$bundle/manifest.tsv"
}

seal_tree() {
  local root=$1
  find -P "$root" -type f -exec chmod 0444 {} +
  find -P "$root" -type d -exec chmod 0555 {} +
}

sha256_file() {
  shasum -a 256 "$1" | awk '{print $1}'
}

[[ -x "$COORDINATOR_SOURCE" ]] \
  || fail "missing executable distribution proof coordinator: $COORDINATOR_SOURCE"
[[ -x "$VERIFIER_SOURCE" ]] \
  || fail "missing executable distribution proof verifier: $VERIFIER_SOURCE"

source_repository="$TMP/source"
mkdir -p \
  "$source_repository/scripts/architecture" \
  "$source_repository/config/architecture" \
  "$source_repository/scripts"
cp "$COORDINATOR_SOURCE" \
  "$source_repository/scripts/architecture/run-local-split-distribution-proof.sh"
cp "$VERIFIER_SOURCE" \
  "$source_repository/scripts/architecture/verify-local-split-distribution-proof.sh"
printf '%s\n' bean-local-split-distribution-proof-fixture-v1 \
  >"$source_repository/.bean-local-split-distribution-proof-fixture"
printf '%s\n' '**/build/' >"$source_repository/.gitignore"

cat >"$source_repository/scripts/verify-local-artifact-repository.sh" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
source_sha=
tuple=
repository=
while (($#)); do
  case "$1" in
    --source-sha) shift; source_sha=${1-} ;;
    --source-repository) shift ;;
    --artifact-tuple) shift; tuple=${1-} ;;
    -*) printf 'fake artifact verifier: unexpected %s\n' "$1" >&2; exit 2 ;;
    *) repository=$1 ;;
  esac
  shift
done
grep -Fxq "cut_sha=$source_sha" "$tuple"
test -f "$repository/artifact.bin"
printf 'PASS fake artifact verifier\n'
FAKE

cat >"$source_repository/scripts/architecture/verify-owner-cold-proof-bundle.sh" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
owner=
cut_sha=
version=
bundle=
while (($#)); do
  case "$1" in
    --repository) shift ;;
    --bundle) shift; bundle=${1-} ;;
    --owner) shift; owner=${1-} ;;
    --cut-sha) shift; cut_sha=${1-} ;;
    --version) shift; version=${1-} ;;
    *) printf 'fake owner verifier: unexpected %s\n' "$1" >&2; exit 2 ;;
  esac
  shift
done
grep -Fxq "format=bean-owner-cold-proof-bundle-v1" "$bundle/manifest.tsv"
grep -Fxq "owner=$owner" "$bundle/manifest.tsv"
grep -Fxq "cut_sha=$cut_sha" "$bundle/manifest.tsv"
grep -Fxq "version=$version" "$bundle/manifest.tsv"
printf 'bundle_sha256=%s\n' "$(shasum -a 256 "$bundle/manifest.tsv" | awk '{print $1}')"
FAKE

cat >"$source_repository/scripts/stage-local-node-distribution.sh" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
source_sha=
output=
gradle=
while (($#)); do
  case "$1" in
    --source-sha) shift; source_sha=${1-} ;;
    --output) shift; output=${1-} ;;
    --gradle) shift; gradle=${1-} ;;
    *) printf 'fake node stager: unexpected %s\n' "$1" >&2; exit 2 ;;
  esac
  shift
done
cd "$ROOT"
"$gradle" --no-daemon :node-app:installDist --max-workers=1 --console=plain
mkdir "$output"
version="0.1.0-cut.${source_sha:0:12}"
printf 'archive bytes %s\n' "$version" >"$output/cardano-bean-node-fixture.tar.gz"
printf 'source_sha=%s\nversion=%s\nos=fixture\narch=fixture\narchive=cardano-bean-node-fixture.tar.gz\n' \
  "$source_sha" "$version" >"$output/provenance.properties"
payload=$(mktemp -d)
trap 'rm -rf "$payload"' EXIT
mkdir -p "$payload/bin" "$payload/jdk/bin" "$payload/lib" "$payload/lib-native"
cat >"$payload/bin/cardano-bean" <<'NODE'
#!/usr/bin/env bash
set -euo pipefail
test "${1-}" = native-smoke
printf 'PASS fixture native smoke\n'
NODE
chmod 0555 "$payload/bin/cardano-bean"
printf 'fixture java\n' >"$payload/jdk/bin/java"
printf 'node jar\n' >"$payload/lib/node-app.jar"
printf 'fixture sodium\n' >"$payload/lib-native/libsodium.fixture"
printf 'fixture blst\n' >"$payload/lib-native/libblst.fixture"
printf 'fixture secp\n' >"$payload/lib-native/libsecp256k1.fixture"
(
  cd "$payload"
  printf 'path\tsha256\tmode\tsize\n'
  find . -type f -print0 | LC_ALL=C sort -z \
    | while IFS= read -r -d '' path; do
        relative=${path#./}
        if stat -c '%a' "$path" >/dev/null 2>&1; then
          mode=$(stat -c '%a' "$path")
          size=$(stat -c '%s' "$path")
        else
          mode=$(stat -f '%Lp' "$path")
          size=$(stat -f '%z' "$path")
        fi
        printf '%s\t%s\t%04d\t%s\n' \
          "$relative" "$(shasum -a 256 "$path" | awk '{print $1}')" \
          "$mode" "$size"
      done
) >"$output/contents.sha256.tsv"
rm -rf "$payload"
trap - EXIT
printf '{"bomFormat":"CycloneDX"}\n' >"$output/sbom.cdx.json"
(
  cd "$output"
  for path in cardano-bean-node-fixture.tar.gz contents.sha256.tsv \
    provenance.properties sbom.cdx.json; do
    printf '%s\t%s\n' "$path" "$(shasum -a 256 "$path" | awk '{print $1}')"
  done
) >"$output/sha256sums.tsv"
FAKE

cat >"$source_repository/scripts/verify-local-node-distribution.sh" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
source_sha=
while (($#)); do
  case "$1" in
    --source-sha) shift; source_sha=${1-} ;;
    -*) printf 'fake node verifier: unexpected %s\n' "$1" >&2; exit 2 ;;
    *) repository=$1 ;;
  esac
  shift
done
grep -Fxq "source_sha=$source_sha" "$repository/provenance.properties"
test "$(find "$repository" -mindepth 1 -maxdepth 1 -type f | wc -l | tr -d ' ')" = 5
printf 'PASS fake node verifier\n'
FAKE

cat >"$source_repository/scripts/extract-local-node-distribution.sh" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
output=
repository=
while (($#)); do
  case "$1" in
    --source-sha) shift ;;
    --repository) shift; repository=${1-} ;;
    --output) shift; output=${1-} ;;
    *) printf 'fake node extractor: unexpected %s\n' "$1" >&2; exit 2 ;;
  esac
  shift
done
test -f "$repository/sha256sums.tsv"
mkdir -p "$output/bin" "$output/jdk/bin" "$output/lib" "$output/lib-native"
cat >"$output/bin/cardano-bean" <<'NODE'
#!/usr/bin/env bash
set -euo pipefail
test "${1-}" = native-smoke
printf 'PASS fixture native smoke\n'
NODE
chmod 0555 "$output/bin/cardano-bean"
printf 'fixture java\n' >"$output/jdk/bin/java"
printf 'node jar\n' >"$output/lib/node-app.jar"
printf 'fixture sodium\n' >"$output/lib-native/libsodium.fixture"
printf 'fixture blst\n' >"$output/lib-native/libblst.fixture"
printf 'fixture secp\n' >"$output/lib-native/libsecp256k1.fixture"
FAKE

cat >"$source_repository/scripts/check-local-node-distribution-closure.sh" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
test "$1" = --bundle
test -f "$2/lib/node-app.jar"
! grep -R -q FORBIDDEN "$2"
printf 'PASS fixture node closure\n'
FAKE

cat >"$source_repository/scripts/run-local-node-distribution-consumer-test.sh" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
distribution=
gradle=
while (($#)); do
  case "$1" in
    --distribution) shift; distribution=${1-} ;;
    --gradle) shift; gradle=${1-} ;;
    *) printf 'fake consumer: unexpected %s\n' "$1" >&2; exit 2 ;;
  esac
  shift
done
test -x "$distribution/bin/cardano-bean"
"$gradle" --no-daemon :tx-fuzzer:distributionTest \
  -PnodeDistribution="$distribution" --max-workers=1 --console=plain
printf 'PASS fixture Bitgong wire consumer\n'
FAKE

cat >"$source_repository/scripts/architecture/materialize-three-owner-rehearsal.sh" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
owner=
output=
evidence=
while (($#)); do
  case "$1" in
    --owner) shift; owner=${1-} ;;
    --overlay) shift ;;
    --repository|--cut-sha) shift ;;
    --output) shift; output=${1-} ;;
    --evidence) shift; evidence=${1-} ;;
    *) printf 'fake materializer: unexpected %s\n' "$1" >&2; exit 2 ;;
  esac
  shift
done
mkdir -p "$output/gradle" "$output/buildSrc" "$evidence"
case "$owner" in
  zw3rk) applications='node-app' ;;
  bitgongjakso) applications='bean-wallet node-ops-forge node-ops-tools relay-app tx-fuzzer' ;;
  kalxas)
    applications='bean-index sentry-agent sentry-coordinator sentry-enricher sentry-forktracker sentry-ingest sentry-validator'
    ;;
  *) exit 1 ;;
esac
for application in $applications; do
  if [[ "${BEAN_DIST_PROOF_TEST_OMIT_APP:-}" == "$application" ]]; then
    continue
  fi
  mkdir -p "$output/$application"
  printf 'plugins {\n    application\n}\napplication {\n    mainClass.set("fixture.%s.Main")\n}\n' \
    "$application" \
    >"$output/$application/build.gradle.kts"
done
if [[ "$owner" == bitgongjakso \
  && -n "${BEAN_DIST_PROOF_TEST_ADD_PLUGIN_APP:-}" ]]; then
  application=$BEAN_DIST_PROOF_TEST_ADD_PLUGIN_APP
  mkdir -p "$output/$application"
  printf 'plugins {\n    application\n}\n' >"$output/$application/build.gradle.kts"
fi
printf 'placeholder\n' >"$output/gradle/verification-metadata.xml"
printf 'fixture\n' >"$evidence/materialized.txt"
FAKE

for owner in zw3rk bitgongjakso kalxas; do
  cat >"$source_repository/scripts/architecture/materialize-$owner-rehearsal.sh" <<FAKE
#!/usr/bin/env bash
set -euo pipefail
ROOT=\$(cd "\$(dirname "\${BASH_SOURCE[0]}")/../.." && pwd -P)
exec "\$ROOT/scripts/architecture/materialize-three-owner-rehearsal.sh" \
  --owner $owner "\$@"
FAKE
done

chmod 0755 \
  "$source_repository/scripts/"*.sh \
  "$source_repository/scripts/architecture/"*.sh

cat >"$source_repository/config/architecture/bean-supported-api.tsv" <<'TABLE'
id	kind	base_sha	consumer_owner	consumer_project	consumer_path	provider_project	provider_symbol	provider_source	classification	purpose	artifact	compatibility	closure	evidence	remediation	decision	status
DIST-BITGONG	distribution	0000000000000000000000000000000000000000	bitgongjakso	bean-wallet+node-ops-forge+node-ops-tools+relay-app+tx-fuzzer	-	gradle	application+installDist+JavaExec	-	overapproximation	inventory-not-path-sliced-closure	-	lockstep-0.x	runtimeClasspath+applicationDefaultJvmArgs+native-access	fixture	PKG-16D	D-02A	OVERAPPROXIMATION
DIST-KALXAS	distribution	0000000000000000000000000000000000000000	kalxas	bean-index+sentry-agent+sentry-coordinator+sentry-enricher+sentry-forktracker+sentry-ingest+sentry-validator	-	gradle	application+installDist+JavaExec	-	overapproximation	destination-closure-not-measured	-	lockstep-0.x	runtimeClasspath+applicationDefaultJvmArgs+native-access	fixture	PKG-16C	D-02A	OVERAPPROXIMATION
TABLE

git init -q "$source_repository"
git -C "$source_repository" config user.name "Distribution proof fixture"
git -C "$source_repository" config user.email "distribution@example.invalid"
git -C "$source_repository" add .
git -C "$source_repository" -c commit.gpgsign=false commit -qm \
  "fixture: add distribution proof source"
source_sha=$(git -C "$source_repository" rev-parse HEAD)
version="0.1.0-cut.${source_sha:0:12}"
perl -0pi -e "s/0000000000000000000000000000000000000000/$source_sha/g" \
  "$source_repository/config/architecture/bean-supported-api.tsv"
git -C "$source_repository" add config/architecture/bean-supported-api.tsv
git -C "$source_repository" -c commit.gpgsign=false commit --amend --no-edit -q
source_sha=$(git -C "$source_repository" rev-parse HEAD)
version="0.1.0-cut.${source_sha:0:12}"
# The table base is evidence identity, not source HEAD, so the fixture keeps the prior exact base.

artifact_repository="$TMP/artifacts"
mkdir "$artifact_repository"
printf 'artifact bytes\n' >"$artifact_repository/artifact.bin"
artifact_tree=$(
  (
    cd "$artifact_repository"
    find . -type f -print0 | LC_ALL=C sort -z | xargs -0 shasum -a 256
  ) | shasum -a 256 | awk '{print $1}'
)
artifact_tuple="$TMP/artifact-tuple.properties"
{
  printf 'format=bean-local-split-artifact-tuple-v1\n'
  printf 'cut_sha=%s\n' "$source_sha"
  printf 'version=%s\n' "$version"
  printf 'ledger_sha256=%064d\n' 1
  printf 'repository_tree_sha256=%s\n' "$artifact_tree"
} >"$artifact_tuple"
chmod 0400 "$artifact_tuple"

declare -a owner_args=()
for owner in zw3rk bitgongjakso kalxas; do
  bundle="$TMP/$owner-proof"
  mkdir -p "$bundle/gradle"
  printf 'reviewed %s metadata\n' "$owner" >"$bundle/gradle/verification-metadata.xml"
  {
    printf 'format=bean-owner-cold-proof-bundle-v1\n'
    printf 'owner=%s\n' "$owner"
    printf 'cut_sha=%s\n' "$source_sha"
    printf 'version=%s\n' "$version"
    printf 'path\tsha256\n'
    printf 'gradle/verification-metadata.xml\t%s\n' \
      "$(sha256_file "$bundle/gradle/verification-metadata.xml")"
  } >"$bundle/manifest.tsv"
  find "$bundle" -type f -exec chmod 0444 {} +
  find "$bundle" -type d -exec chmod 0555 {} +
  owner_args+=("--$owner-owner-proof-bundle" "$bundle")
done

fake_gradle="$TMP/gradle"
gradle_capture="$TMP/gradle.capture"
cat >"$fake_gradle" <<'GRADLE'
#!/usr/bin/env bash
set -euo pipefail
test -n "${GRADLE_USER_HOME:-}"
test ! -e "$GRADLE_USER_HOME"
mkdir "$GRADLE_USER_HOME"
printf '%s\t%s\t%s\n' "$GRADLE_USER_HOME" "$PWD" "$*" >>"$BEAN_TEST_GRADLE_CAPTURE"
if [[ "${1-}" == --version ]]; then
  printf 'Gradle 9.4.1\n'
  exit 0
fi
for argument in "$@"; do
  case "$argument" in
    :*:installDist)
      project=${argument#:}
      project=${project%:installDist}
      mkdir -p "$PWD/$project/build/install/$project/bin" \
        "$PWD/$project/build/install/$project/lib"
      printf '#!/usr/bin/env bash\nexit 0\n' \
        >"$PWD/$project/build/install/$project/bin/$project"
      chmod 0755 "$PWD/$project/build/install/$project/bin/$project"
      printf '%s jar\n' "$project" \
        >"$PWD/$project/build/install/$project/lib/$project.jar"
      ;;
  esac
done
GRADLE
chmod 0755 "$fake_gradle"
export BEAN_TEST_GRADLE_CAPTURE="$gradle_capture"

proof_output="$TMP/proof-output"
coordinator="$source_repository/scripts/architecture/run-local-split-distribution-proof.sh"
verifier="$source_repository/scripts/architecture/verify-local-split-distribution-proof.sh"
common=(
  --fixture-mode
  --repository "$source_repository"
  --source-sha "$source_sha"
  --artifact-repository "$artifact_repository"
  --artifact-tuple "$artifact_tuple"
  "${owner_args[@]}"
  --gradle "$fake_gradle"
)

"$coordinator" "${common[@]}" --output "$proof_output" >"$TMP/coordinator.out"
grep -Fq 'PASS: produced local split distribution proof' "$TMP/coordinator.out" \
  || fail "coordinator did not report success"
"$verifier" --allow-fixture \
  --repository "$source_repository" --bundle "$proof_output" \
  >"$TMP/verifier.out"
grep -Fq 'format=bean-local-split-distribution-proof-v1' "$TMP/verifier.out" \
  || fail "verifier omitted the proof format"
grep -Fq "source_sha=$source_sha" "$TMP/verifier.out" \
  || fail "verifier omitted source identity"
grep -Fq "version=$version" "$TMP/verifier.out" \
  || fail "verifier omitted version"
grep -Fq \
  'scope=node-distribution-packaged-native-smoke+bitgong-wire+owner-install-dist' \
  "$TMP/verifier.out" || fail "verifier omitted exact proof scope"
grep -Fq \
  'census_authority=distribution-rows-only-native-rows-open-d06-d08' \
  "$TMP/verifier.out" \
  || fail "proof overclaims native census authority"

for required in \
  node/run-1/repository-tree.tsv node/run-2/repository-tree.tsv \
  node/run-1/extracted-tree.tsv node/run-2/extracted-tree.tsv \
  node/native-smoke-1.log node/native-smoke-2.log \
  node/closure-1.log node/closure-2.log node/bitgong-consumer.log \
  owners/zw3rk/applications.tsv owners/bitgongjakso/applications.tsv \
  owners/kalxas/applications.tsv execution.properties tools.tsv; do
  test -f "$proof_output/$required" || fail "proof omits $required"
done
cmp "$proof_output/node/run-1/repository-tree.tsv" \
  "$proof_output/node/run-2/repository-tree.tsv"
cmp "$proof_output/node/run-1/extracted-tree.tsv" \
  "$proof_output/node/run-2/extracted-tree.tsv"
grep -Fq $'node-app\t:node-app:installDist' \
  "$proof_output/owners/zw3rk/applications.tsv" \
  || fail "zw3rk application proof omits node-app"
grep -Fq $'tx-fuzzer\t:tx-fuzzer:installDist' \
  "$proof_output/owners/bitgongjakso/applications.tsv" \
  || fail "Bitgong application proof omits tx-fuzzer"
grep -Fq $'sentry-validator\t:sentry-validator:installDist' \
  "$proof_output/owners/kalxas/applications.tsv" \
  || fail "Kalxas application proof omits sentry-validator"
grep -F -- '--no-build-cache' "$gradle_capture" >/dev/null \
  || fail "Gradle proof omitted --no-build-cache"
grep -F -- '--rerun-tasks' "$gradle_capture" >/dev/null \
  || fail "Gradle proof omitted --rerun-tasks"
grep -F -- '--dependency-verification strict' "$gradle_capture" >/dev/null \
  || fail "owner distribution proof omitted strict dependency verification"
test "$(cut -f1 "$gradle_capture" | LC_ALL=C sort -u | wc -l | tr -d ' ')" = 7 \
  || fail "every Gradle invocation must use its own initially absent cache"
grep -F -- "-PnodeDistribution=$proof_output-does-not-exist" \
  "$gradle_capture" >/dev/null 2>&1 \
  && fail "consumer capture unexpectedly used a forged distribution"
grep -F -- '-PnodeDistribution=' "$gradle_capture" >/dev/null \
  || fail "Bitgong consumer omitted the external distribution property"

expect_failure "fixture bundle without explicit fixture authority" \
  "fixture proof requires --allow-fixture" \
  "$verifier" --repository "$source_repository" --bundle "$proof_output"

forged="$TMP/forged"
cp -R "$proof_output" "$forged"
find "$forged" -type d -exec chmod u+rwx {} +
chmod u+w "$forged/node/native-smoke-1.log"
printf 'forged\n' >>"$forged/node/native-smoke-1.log"
find "$forged" -type f -exec chmod 0444 {} +
find "$forged" -type d -exec chmod 0555 {} +
expect_failure "forged payload" "payload SHA-256 mismatch" \
  "$verifier" --allow-fixture \
    --repository "$source_repository" --bundle "$forged"

omitted="$TMP/omitted"
cp -R "$proof_output" "$omitted"
find "$omitted" -type d -exec chmod u+rwx {} +
rm "$omitted/node/closure-2.log"
find "$omitted" -type d -exec chmod 0555 {} +
expect_failure "omitted payload" "bundle file inventory differs" \
  "$verifier" --allow-fixture \
    --repository "$source_repository" --bundle "$omitted"

trailing="$TMP/trailing"
cp -R "$proof_output" "$trailing"
find "$trailing" -type d -exec chmod u+rwx {} +
chmod u+w "$trailing/manifest.tsv"
printf 'extra=forbidden\n' >>"$trailing/manifest.tsv"
chmod 0444 "$trailing/manifest.tsv"
find "$trailing" -type d -exec chmod 0555 {} +
expect_failure "trailing manifest" "manifest payload row is malformed" \
  "$verifier" --allow-fixture \
    --repository "$source_repository" --bundle "$trailing"

symlinked="$TMP/symlinked"
cp -R "$proof_output" "$symlinked"
find "$symlinked" -type d -exec chmod u+rwx {} +
rm "$symlinked/node/native-smoke-2.log"
ln -s native-smoke-1.log "$symlinked/node/native-smoke-2.log"
find "$symlinked" -type d -exec chmod 0555 {} +
expect_failure "symlinked payload" "symlink or special entry" \
  "$verifier" --allow-fixture \
    --repository "$source_repository" --bundle "$symlinked"

hardlinked="$TMP/hardlinked"
cp -R "$proof_output" "$hardlinked"
find "$hardlinked" -type d -exec chmod u+rwx {} +
rm "$hardlinked/node/native-smoke-2.log"
ln "$hardlinked/node/native-smoke-1.log" "$hardlinked/node/native-smoke-2.log"
find "$hardlinked" -type d -exec chmod 0555 {} +
expect_failure "hardlinked payload" "must not be a hard link" \
  "$verifier" --allow-fixture \
    --repository "$source_repository" --bundle "$hardlinked"

header_only="$TMP/header-only"
make_mutable_copy "$proof_output" "$header_only"
for relative in \
  node/run-1/repository-tree.tsv node/run-2/repository-tree.tsv; do
  printf 'type\tmode\tpath\tsize\tsha256\n' >"$header_only/$relative"
  rehash_manifest_entry "$header_only" "$relative"
done
seal_tree "$header_only"
expect_failure "header-only repository ledgers" "tree ledger has no entries" \
  "$verifier" --allow-fixture \
    --repository "$source_repository" --bundle "$header_only"

bad_install_tree="$TMP/bad-install-tree"
make_mutable_copy "$proof_output" "$bad_install_tree"
install_tree=owners/zw3rk/install-trees/node-app.tsv
printf 'type\tmode\tpath\tsize\tsha256\n' >"$bad_install_tree/$install_tree"
install_sha=$(sha256_file "$bad_install_tree/$install_tree")
perl -0pi -e \
  "s{^(node-app\\t:node-app:installDist\\t)[0-9a-f]{64}\$}{\\1$install_sha}m" \
  "$bad_install_tree/owners/zw3rk/applications.tsv"
rehash_manifest_entry "$bad_install_tree" "$install_tree"
rehash_manifest_entry "$bad_install_tree" owners/zw3rk/applications.tsv
seal_tree "$bad_install_tree"
expect_failure "header-only installDist tree" "tree ledger has no entries" \
  "$verifier" --allow-fixture \
    --repository "$source_repository" --bundle "$bad_install_tree"

missing_stage="$TMP/missing-stage"
make_mutable_copy "$proof_output" "$missing_stage"
rm "$missing_stage/node/run-1/stage.log"
remove_manifest_entry "$missing_stage" node/run-1/stage.log
seal_tree "$missing_stage"
expect_failure "omitted stage log" "omits required execution log" \
  "$verifier" --allow-fixture \
    --repository "$source_repository" --bundle "$missing_stage"

false_pass="$TMP/false-pass"
make_mutable_copy "$proof_output" "$false_pass"
printf 'NOT A PASSING TEST\n' >"$false_pass/node/native-smoke-1.log"
rehash_manifest_entry "$false_pass" node/native-smoke-1.log
seal_tree "$false_pass"
expect_failure "PASS substring" "native smoke terminal marker mismatch" \
  "$verifier" --allow-fixture \
    --repository "$source_repository" --bundle "$false_pass"

unbound_evidence="$TMP/unbound-evidence"
make_mutable_copy "$proof_output" "$unbound_evidence"
printf 'forged retained provenance\n' \
  >"$unbound_evidence/node/run-1/evidence/provenance.properties"
rehash_manifest_entry \
  "$unbound_evidence" node/run-1/evidence/provenance.properties
seal_tree "$unbound_evidence"
expect_failure "evidence detached from repository tree" \
  "node evidence differs from repository tree ledger" \
  "$verifier" --allow-fixture \
    --repository "$source_repository" --bundle "$unbound_evidence"

colliding_identities="$TMP/colliding-identities"
make_mutable_copy "$proof_output" "$colliding_identities"
perl -0pi -e 's{\t[0-9]+:[0-9]+$}{\t1:1}mg' \
  "$colliding_identities/identities.tsv"
rehash_manifest_entry "$colliding_identities" identities.tsv
seal_tree "$colliding_identities"
expect_failure "colliding proof identities" "identity ledger aliases roles" \
  "$verifier" --allow-fixture \
    --repository "$source_repository" --bundle "$colliding_identities"

wrong_owner_args=("${common[@]}")
for index in "${!wrong_owner_args[@]}"; do
  if [[ "${wrong_owner_args[$index]}" == "$TMP/zw3rk-proof" ]]; then
    wrong_owner_args[index]="$TMP/kalxas-proof"
  fi
done
expect_failure "swapped owner proof" "zw3rk owner proof failed" \
  "$coordinator" "${wrong_owner_args[@]}" --output "$TMP/swapped-proof"

BEAN_DIST_PROOF_TEST_OMIT_APP=bean-wallet \
  expect_failure "omitted application" "application inventory mismatch for bitgongjakso" \
  "$coordinator" "${common[@]}" --output "$TMP/omitted-app-proof"

BEAN_DIST_PROOF_TEST_ADD_PLUGIN_APP=stealth-app \
  expect_failure "plugin-only application" \
    "application inventory mismatch for bitgongjakso" \
    "$coordinator" "${common[@]}" --output "$TMP/plugin-app-proof"

existing="$TMP/existing-output"
mkdir "$existing"
expect_failure "existing output" "output must be absent" \
  "$coordinator" "${common[@]}" --output "$existing"

git -C "$source_repository" -c user.name="Distribution proof fixture" \
  -c user.email="distribution@example.invalid" -c commit.gpgsign=false \
  commit --allow-empty -qm "fixture: advance source"
expect_failure "stale source" "bundle source SHA differs from repository HEAD" \
  "$verifier" --allow-fixture \
    --repository "$source_repository" --bundle "$proof_output"

# shellcheck disable=SC2016 # This is an intentional literal source-code assertion.
! grep -Fq 'comm -12 "$left_ids" "$right_ids" | grep -q .' "$COORDINATOR_SOURCE" \
  || fail "shared-inode detection remains SIGPIPE-prone under pipefail"
grep -Fq 'committed_artifact_verifier' "$COORDINATOR_SOURCE" \
  || fail "executing artifact verifier is not byte-bound to CUT"
grep -Fq 'work_identity' "$COORDINATOR_SOURCE" \
  || fail "work cleanup is not identity guarded"
grep -Fq 'assert_no_shared_regular_inodes "$ROOT" "$repository"' \
  "$COORDINATOR_SOURCE" \
  || fail "coordinator and candidate source roots are not inode-independent"
grep -Fq 'artifact-repository-snapshot' "$COORDINATOR_SOURCE" \
  || fail "artifact consumption is not bound to a private verified snapshot"
grep -Fq 'runtime-tools.tsv' "$COORDINATOR_SOURCE" \
  || fail "runtime tool identity is not retained"
grep -Fq -- '--expected-gradle' "$VERIFIER_SOURCE" \
  || fail "verifier does not bind the expected Gradle executable"
grep -Fq 'census-rows.tsv' "$VERIFIER_SOURCE" \
  || fail "verifier does not bind exact proved and open census rows"
grep -Fq 'runs.tsv' "$VERIFIER_SOURCE" \
  || fail "verifier does not parse structured execution records"
grep -Fq 'scripts/generate-local-node-distribution-evidence.sh' \
  "$COORDINATOR_SOURCE" \
  || fail "executed distribution evidence generator is absent from the tool ledger"

printf 'PASS: local split distribution proof fixture\n'
