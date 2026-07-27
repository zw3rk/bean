#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
# shellcheck source=scripts/test/cut-materializer-fixture.sh
# shellcheck disable=SC1091
source "$ROOT/scripts/test/cut-materializer-fixture.sh"

RUNNER="$ROOT/scripts/architecture/run-local-three-owner-split.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-split-runner-test.XXXXXX")
trap 'find -P "$TMP" -type d -exec chmod u+rwx {} + 2>/dev/null || true; rm -rf "$TMP"' EXIT
REAL_GIT=$(command -v git)
REAL_GIT=$(
  perl -MCwd=realpath -e '
    my $path = realpath($ARGV[0]);
    die "cannot resolve fixture Git\n" unless defined $path;
    print $path;
  ' "$REAL_GIT"
)
REAL_PERL=$(command -v perl)
REAL_PERL=$(
  perl -MCwd=realpath -e '
    my $path = realpath($ARGV[0]);
    die "cannot resolve fixture Perl\n" unless defined $path;
    print $path;
  ' "$REAL_PERL"
)
mkdir "$TMP/bin"
mkdir "$TMP/tool-real"
mkdir "$TMP/path-shadow"
cat >"$TMP/bin/gitleaks" <<'GITLEAKS'
#!/usr/bin/env bash
set -euo pipefail
exit 0
GITLEAKS
chmod +x "$TMP/bin/gitleaks"
cat >"$TMP/bin/git-filter-repo" <<'GIT_FILTER_REPO'
#!/usr/bin/env bash
set -euo pipefail
[[ "${1-}" == --version ]] && printf 'a40bce548d2c\n'
GIT_FILTER_REPO
chmod +x "$TMP/bin/git-filter-repo"
{
  printf '#!/usr/bin/env bash\n'
  printf 'set -euo pipefail\n'
  printf 'if [[ -n "${BEAN_SPLIT_RUNNER_TEST_GIT_SHADOW_LOG:-}" ]]; then\n'
  printf '  printf "shadow git invoked\\\\n" >>"$BEAN_SPLIT_RUNNER_TEST_GIT_SHADOW_LOG"\n'
  printf 'fi\n'
  printf 'exec %q "$@"\n' "$REAL_GIT"
} >"$TMP/bin/git"
chmod +x "$TMP/bin/git"
{
  printf '#!/usr/bin/env bash\n'
  printf 'set -euo pipefail\n'
  printf 'if [[ -n "${BEAN_SPLIT_RUNNER_TEST_PERL_SHADOW_LOG:-}" ]]; then\n'
  printf '  printf "shadow perl invoked\\\\n" >>"$BEAN_SPLIT_RUNNER_TEST_PERL_SHADOW_LOG"\n'
  printf 'fi\n'
  printf 'exec %q "$@"\n' "$REAL_PERL"
} >"$TMP/path-shadow/perl"
chmod +x "$TMP/path-shadow/perl"
cat >"$TMP/tool-real/gradle" <<'GRADLE'
#!/usr/bin/env bash
set -euo pipefail
printf 'fixture Gradle must be invoked through the committed class helper\n' >&2
exit 1
GRADLE
chmod +x "$TMP/tool-real/gradle"
ln -s "$TMP/tool-real/gradle" "$TMP/bin/gradle"
[[ -L "$TMP/bin/gradle" ]] \
  || {
    printf 'FAIL: fixture Gradle must enter PATH through a symlink\n' >&2
    exit 1
  }
PATH="$TMP/bin:$PATH"
export PATH

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

direct_child_pid() {
  local parent=$1
  ps -axo pid=,ppid= \
    | awk -v parent="$parent" '$2 == parent { print $1; exit }'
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

write_gate() {
  local path=$1
  local message=$2
  mkdir -p "$(dirname "$path")"
  {
    printf '%s\n' '#!/usr/bin/env bash' 'set -euo pipefail'
    printf "printf 'PASS fixture %s\\\\n'\n" "$message"
  } >"$path"
  chmod +x "$path"
}

write_supported_api_gate() {
  local path=$1
  mkdir -p "$(dirname "$path")"
  cat >"$path" <<'GATE'
#!/usr/bin/env bash
set -euo pipefail

epoch=
require_remediated=0
acceptance_bundle=
machine_authority_count=0
repository=
while (($#)); do
  case "$1" in
    --epoch)
      shift
      epoch=${1-}
      ;;
    --require-remediated)
      require_remediated=1
      ;;
    --local-split-acceptance-bundle)
      shift
      acceptance_bundle=${1-}
      ;;
    --local-split-proof-tool-root|--local-split-artifact-repository|\
--local-split-expected-git|--local-split-expected-gradle|\
--local-split-expected-java|--local-split-expected-cargo|\
--local-split-expected-rustc|--local-split-expected-java-home|\
--local-split-expected-libsodium|--local-split-expected-libblst|\
--local-split-expected-libsecp256k1)
      shift
      [[ -n "${1-}" ]] || exit 1
      machine_authority_count=$((machine_authority_count + 1))
      ;;
    -*)
      printf 'fixture API gate: unknown option: %s\n' "$1" >&2
      exit 1
      ;;
    *)
      [[ -z "$repository" ]] || {
        printf 'fixture API gate: only one repository is allowed\n' >&2
        exit 1
      }
      repository=$1
      ;;
  esac
  shift
done

[[ "$epoch" == R12 ]] || {
  printf 'fixture API gate: explicit accepted epoch --epoch R12 is required\n' >&2
  exit 1
}
[[ "$require_remediated" == 1 ]] || {
  printf 'fixture API gate: --require-remediated is required\n' >&2
  exit 1
}
[[ -n "$repository" && -d "$repository" ]] || {
  printf 'fixture API gate: repository is required\n' >&2
  exit 1
}
if [[ -n "$acceptance_bundle" ]]; then
  [[ -d "$acceptance_bundle" && -f "$acceptance_bundle/manifest.tsv" ]] || {
    printf 'fixture API gate: acceptance bundle is required\n' >&2
    exit 1
  }
  [[ -f "$repository/build/r12-classes.marker" ]] || {
    printf 'fixture API gate: R12 classes were not built before the checker\n' >&2
    exit 1
  }
  [[ "$machine_authority_count" -eq 11 ]] || {
    printf 'fixture API gate: full machine authority is required\n' >&2
    exit 1
  }
fi
printf 'PASS fixture api\n'
GATE
  chmod +x "$path"
}

write_r12_class_helper() {
  local path=$1
  mkdir -p "$(dirname "$path")"
  cat >"$path" <<'HELPER'
#!/usr/bin/env bash
set -euo pipefail
repository=
source_sha=
cache=
gradle=
while (($#)); do
  case "$1" in
    --repository) shift; repository=${1-} ;;
    --source-sha) shift; source_sha=${1-} ;;
    --gradle-user-home) shift; cache=${1-} ;;
    --gradle) shift; gradle=${1-} ;;
    *) printf 'fixture class helper: unknown option: %s\n' "$1" >&2; exit 1 ;;
  esac
  shift
done
[[ "$(git -C "$repository" rev-parse HEAD)" == "$source_sha" ]] || exit 1
[[ ! -e "$cache" && ! -L "$cache" ]] || exit 1
[[ "$gradle" == /* && -f "$gradle" && -x "$gradle" && ! -L "$gradle" ]] || {
  printf 'fixture class helper: Gradle must be a physical executable\n' >&2
  exit 1
}
gradle_parent=$(cd "${gradle%/*}" && pwd -P)
[[ "$gradle" == "$gradle_parent/${gradle##*/}" ]] || {
  printf 'fixture class helper: Gradle must be canonical\n' >&2
  exit 1
}
mkdir "$cache" "$repository/build"
printf 'compiled before checker\n' >"$repository/build/r12-classes.marker"
printf 'PASS fixture R12 classes\n'
HELPER
  chmod +x "$path"
}

write_acceptance_verifier() {
  local path=$1
  mkdir -p "$(dirname "$path")"
  cat >"$path" <<'VERIFIER'
#!/usr/bin/env bash
set -euo pipefail
repository=
bundle=
accepted_table=
tuple=
proof_tool_root=
artifact_repository=
authority_count=0
zw3rk=
bitgong=
kalxas=
while (($#)); do
  case "$1" in
    --repository) shift; repository=${1-} ;;
    --bundle) shift; bundle=${1-} ;;
    --accepted-table) shift; accepted_table=${1-} ;;
    --proof-tool-root) shift; proof_tool_root=${1-} ;;
    --artifact-repository) shift; artifact_repository=${1-} ;;
    --expected-git|--expected-gradle|--expected-java|--expected-cargo|\
--expected-rustc|--expected-java-home|--expected-libsodium|\
--expected-libblst|--expected-libsecp256k1)
      shift
      [[ -n "${1-}" ]] || exit 1
      authority_count=$((authority_count + 1))
      ;;
    --artifact-tuple) shift; tuple=${1-} ;;
    --zw3rk-owner-proof-bundle) shift; zw3rk=${1-} ;;
    --bitgongjakso-owner-proof-bundle) shift; bitgong=${1-} ;;
    --kalxas-owner-proof-bundle) shift; kalxas=${1-} ;;
    *) printf 'fixture acceptance verifier: unknown option: %s\n' "$1" >&2; exit 1 ;;
  esac
  shift
done
[[ -d "$repository" && -d "$bundle" && -f "$bundle/manifest.tsv" ]] || exit 1
[[ -d "$proof_tool_root" && -d "$artifact_repository" \
  && "$authority_count" -eq 9 ]] || exit 1
[[ -f "$accepted_table" && -f "$tuple" ]] || exit 1
[[ -f "$zw3rk/manifest.tsv" && -f "$bitgong/manifest.tsv" \
  && -f "$kalxas/manifest.tsv" ]] || exit 1
grep -Fxq 'format=bean-local-split-acceptance-bundle-v1-fixture' \
  "$bundle/manifest.tsv"
printf 'source_sha=%s\n' "$(git -C "$repository" rev-parse HEAD)"
printf 'machine_proof_scope=artifact+configuration+native+distribution+global-closure\n'
printf 'native_rows=NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE\n'
printf 'distribution_rows=DIST-BITGONG,DIST-KALXAS\n'
printf 'acceptance_bundle_sha256=%s\n' \
  "$(shasum -a 256 "$bundle/manifest.tsv" | awk '{print $1}')"
VERIFIER
  chmod +x "$path"
}

prepare_fixture() {
  local name=$1
  local fixture="$TMP/$name/source"
  cut_fixture_new_repository "$fixture"
  rm "$fixture/owned/current-link"
  printf 'Apache License fixture\n' >"$fixture/LICENSE"
  printf 'bean-local-three-owner-split-fixture-v1\n' \
    >"$fixture/.bean-split-runner-fixture"
  printf 'build/\n' >>"$fixture/.gitignore"
  mkdir -p "$fixture/config"
  printf 'Copyright fixture\n' >"$fixture/config/license-header.txt"
  for path in \
    scripts/architecture/cut-materializer.pl \
    scripts/architecture/resolve-three-owner-cut.sh \
    scripts/architecture/verify-owner-cold-proof-bundle.sh \
    scripts/architecture/materialize-three-owner-rehearsal.sh \
    scripts/architecture/materialize-kalxas-rehearsal.sh \
    scripts/architecture/materialize-bitgongjakso-rehearsal.sh \
    scripts/architecture/materialize-zw3rk-rehearsal.sh; do
    mkdir -p "$fixture/$(dirname "$path")"
    cp "$ROOT/$path" "$fixture/$path"
  done

  local owner
  for owner in kalxas bitgongjakso zw3rk; do
    mkdir -p \
      "$fixture/config/architecture/$owner-root-template/gradle" \
      "$fixture/config/architecture/$owner-root-template/buildSrc"
    cat >"$fixture/config/architecture/$owner-root-template/Makefile" <<'MAKE'
.PHONY: policy-check cut-cold-check
policy-check:
	@printf 'PASS fixture policy\n'
cut-cold-check:
	@test -n "$$ZW3RK_ARTIFACT_REPOSITORY_URI"
	@test -n "$$ZW3RK_ARTIFACT_VERSION"
	@test -n "$$ZW3RK_ARTIFACT_LEDGER_SHA256"
	@test -n "$$GRADLE_USER_HOME"
	@case "$$GRADLE_USER_HOME" in /*) ;; *) exit 1 ;; esac
	@test ! -e "$$GRADLE_USER_HOME"
	@if test -n "$$BEAN_OWNER_COLD_CACHE_AUDIT_LOG"; then \
	  printf '%s\t%s\n' "$(CURDIR)" "$$GRADLE_USER_HOME" \
	    >>"$$BEAN_OWNER_COLD_CACHE_AUDIT_LOG"; \
	fi
	@mkdir "$$GRADLE_USER_HOME"
	@printf 'PASS fixture cold consumer\n'
MAKE
    printf 'rootProject.name = "fixture"\n' \
      >"$fixture/config/architecture/$owner-root-template/settings.gradle.kts"
    # shellcheck disable=SC2016 # Gradle backticks are intentional literal syntax.
    printf 'plugins { `kotlin-dsl` }\n' \
      >"$fixture/config/architecture/$owner-root-template/buildSrc/build.gradle.kts"
    while IFS= read -r project; do
      mkdir -p "$fixture/config/architecture/$owner-root-template/$project"
      printf 'plugins { java }\n' \
        >"$fixture/config/architecture/$owner-root-template/$project/build.gradle.kts"
    done < <(owner_proof_projects "$owner")
    cp "$ROOT/config/architecture/$owner-root-template/gradle/verification-metadata.xml" \
      "$fixture/config/architecture/$owner-root-template/gradle/verification-metadata.xml"
  done

  write_gate "$fixture/scripts/check-shared-path-placement.sh" "placement"
  write_gate "$fixture/scripts/check-repository-boundary-contracts.sh" "contracts"
  write_supported_api_gate "$fixture/scripts/check-bean-supported-api.sh"
  write_r12_class_helper \
    "$fixture/scripts/architecture/build-r12-census-classes.sh"
  write_acceptance_verifier \
    "$fixture/scripts/architecture/verify-local-split-acceptance-bundle.sh"
  printf 'fixture accepted table\n' \
    >"$fixture/config/architecture/bean-supported-api.tsv"
  write_gate "$fixture/scripts/check-local-artifact-publication.sh" "publication"
  write_gate "$fixture/scripts/check-owner-root-templates.sh" "roots"
  write_gate "$fixture/scripts/architecture/check-cut-history-maps.sh" "history maps"
  write_gate "$fixture/scripts/verify-local-artifact-repository.sh" "artifact"

  cut_fixture_commit "$fixture" "fixture: add split readiness inputs"
  printf '%s\n' "$fixture"
}

write_external_inputs() {
  local base=$1
  local cut_sha=$2
  local fixture=$3
  mkdir -p "$base/inputs" "$base/artifacts/.bean-evidence"
  git clone -q --no-local "$fixture" "$base/inputs/proof-tool-root"
  mkdir -p "$base/inputs/runtime/tools" "$base/inputs/runtime/java-home" \
    "$base/inputs/runtime/libsodium" "$base/inputs/runtime/libblst" \
    "$base/inputs/runtime/libsecp256k1"
  cp "$TMP/tool-real/gradle" "$base/inputs/runtime/tools/gradle"
  {
    printf '#!/usr/bin/env bash\n'
    printf 'set -euo pipefail\n'
    printf 'if [[ -n "${BEAN_SPLIT_RUNNER_TEST_EXPECTED_GIT_LOG:-}" ]]; then\n'
    printf '  printf "expected git invoked\\\\n" >>"$BEAN_SPLIT_RUNNER_TEST_EXPECTED_GIT_LOG"\n'
    printf 'fi\n'
    printf 'exec %q "$@"\n' "$REAL_GIT"
  } >"$base/inputs/runtime/tools/git"
  {
    printf '#!/usr/bin/env bash\n'
    printf 'set -euo pipefail\n'
    printf 'if [[ -n "${BEAN_SPLIT_RUNNER_TEST_PERL_SHADOW_LOG:-}" ]]; then\n'
    printf '  printf "sibling perl invoked\\\\n" >>"$BEAN_SPLIT_RUNNER_TEST_PERL_SHADOW_LOG"\n'
    printf 'fi\n'
    printf 'exec %q "$@"\n' "$REAL_PERL"
  } >"$base/inputs/runtime/tools/perl"
  cp "$TMP/bin/git-filter-repo" \
    "$base/inputs/runtime/tools/git-filter-repo"
  cp "$TMP/bin/gitleaks" "$base/inputs/runtime/tools/gitleaks"
  for tool in java cargo rustc; do
    {
      printf '#!/usr/bin/env bash\n'
      printf 'printf "fixture %s\\\\n"\n' "$tool"
    } >"$base/inputs/runtime/tools/$tool"
  done
  chmod 0555 "$base/inputs/runtime/tools/"*
  write_archive_authority \
    "$base/inputs/coordinator-archive-authority.properties" \
    "$base/coordinator/transaction"
  printf 'zw3rk owner-specific notice\n' >"$base/inputs/zw3rk.NOTICE"
  printf 'Bitgongjakso owner-specific notice\n' >"$base/inputs/bitgongjakso.NOTICE"
  printf 'Kalxas owner-specific notice\n' >"$base/inputs/kalxas.NOTICE"
  {
    printf 'format=bean-zw3rk-prune-rehearsal-authority-v1\n'
    printf 'cut_sha=%s\n' "$cut_sha"
    printf 'scope=ZW3RK_PRUNE_REHEARSAL_ONLY\n'
    printf 'source_repository=%s\n' "$fixture"
  } >"$base/inputs/zw3rk-prune-authority.properties"
  printf 'path\tsha256\n' >"$base/artifacts/.bean-evidence/sha256sums.tsv"
  printf 'artifact fixture\n' >"$base/artifacts/payload"
  local ledger_sha tree_sha version
  ledger_sha=$(shasum -a 256 "$base/artifacts/.bean-evidence/sha256sums.tsv" | awk '{print $1}')
  tree_sha=$(
    (
      cd "$base/artifacts"
      find . -type f -print0 \
        | LC_ALL=C sort -z \
        | xargs -0 shasum -a 256
    ) | shasum -a 256 | awk '{print $1}'
  )
  version="0.1.0-cut.${cut_sha:0:12}"
  {
    printf 'format=bean-local-split-artifact-tuple-v1\n'
    printf 'cut_sha=%s\n' "$cut_sha"
    printf 'version=%s\n' "$version"
    printf 'ledger_sha256=%s\n' "$ledger_sha"
    printf 'repository_tree_sha256=%s\n' "$tree_sha"
  } >"$base/inputs/artifact-tuple.properties"
  local owner
  for owner in zw3rk bitgongjakso kalxas; do
    write_owner_proof_bundle "$base/inputs/$owner-owner-proof" "$owner" "$cut_sha"
  done
  mkdir "$base/inputs/local-split-acceptance"
  printf 'format=bean-local-split-acceptance-bundle-v1-fixture\n' \
    >"$base/inputs/local-split-acceptance/manifest.tsv"
  chmod 0400 "$base/inputs/local-split-acceptance/manifest.tsv"
  chmod 0500 "$base/inputs/local-split-acceptance"
}

owner_proof_projects() {
  case "$1" in
    zw3rk)
      printf '%s\n' \
        bean-platform benchmark cbor consensus crypto crypto-ffi-sodium \
        ledger-byron ledger-conway ledger-dijkstra network-mux \
        network-protocols node-app node-diagnostics node-diffusion \
        node-observability-api plutus-uplc storage testkit
      ;;
    bitgongjakso)
      printf '%s\n' \
        bean-commons bean-wallet node-ops-forge node-ops-perf node-ops-tools \
        relay-app relay-runtime tx-fuzzer
      ;;
    kalxas)
      printf '%s\n' \
        bean-index dex-pending kalxas-chain-adapter kalxas-chain-model \
        sentry-agent sentry-coordinator sentry-domain sentry-enricher \
        sentry-event sentry-forktracker sentry-ingest sentry-protocol \
        sentry-spool sentry-validator
      ;;
    *) fail "unknown owner proof owner: $1" ;;
  esac
}

write_owner_proof_bundle() {
  local bundle=$1
  local owner=$2
  local cut_sha=$3
  local version="0.1.0-cut.${cut_sha:0:12}"
  local project path first_project=
  mkdir -p "$bundle/buildSrc" "$bundle/gradle"
  while IFS= read -r project; do
    mkdir -p "$bundle/$project"
    printf 'empty=compileClasspath\n' >"$bundle/$project/gradle.lockfile"
    [[ -n "$first_project" ]] || first_project=$project
  done < <(owner_proof_projects "$owner")
  printf 'org.example:reviewed-library:1.0=compileClasspath\n' \
    >"$bundle/$first_project/gradle.lockfile"
  printf 'org.example:reviewed-plugin:2.0=classpath\n' \
    >"$bundle/buildSrc/gradle.lockfile"
  cat >"$bundle/gradle/verification-metadata.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<verification-metadata xmlns="https://schema.gradle.org/dependency-verification">
  <configuration>
    <verify-metadata>true</verify-metadata>
    <verify-signatures>false</verify-signatures>
    <trusted-artifacts>
      <!-- ZW3RK_CUT_ARTIFACTS_VERIFIED_BY_SETTINGS_LEDGER -->
      <trust group="com.zw3rk.bean"
        reason="Exclusive local repository; exact version and every ledger-bound byte are verified during settings evaluation."/>
    </trusted-artifacts>
  </configuration>
  <components>
    <component group="org.example" name="reviewed-library" version="1.0">
      <artifact name="reviewed-library-1.0.jar">
        <sha256 value="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          origin="Reviewed owner cold proof fixture"/>
      </artifact>
    </component>
    <component group="org.example" name="reviewed-plugin" version="2.0">
      <artifact name="reviewed-plugin-2.0.jar">
        <sha256 value="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
          origin="Reviewed owner cold proof fixture"/>
      </artifact>
    </component>
  </components>
</verification-metadata>
XML
  {
    printf 'format=bean-owner-cold-proof-bundle-v1\n'
    printf 'owner=%s\n' "$owner"
    printf 'cut_sha=%s\n' "$cut_sha"
    printf 'version=%s\n' "$version"
    printf 'path\tsha256\n'
    (
      cd "$bundle"
      find . -type f ! -name manifest.tsv -print \
        | sed 's#^\./##' \
        | LC_ALL=C sort \
        | while IFS= read -r path; do
            printf '%s\t%s\n' "$path" \
              "$(shasum -a 256 "$path" | awk '{print $1}')"
          done
    )
  } >"$bundle/manifest.tsv"
  find "$bundle" -type f -exec chmod 0444 {} +
  find "$bundle" -type d -exec chmod 0555 {} +
}

assert_owner_proof_committed() {
  local repository=$1
  local owner=$2
  local expected_project_count=$3
  local project path actual_project_count
  actual_project_count=0
  while IFS= read -r project; do
    path="$project/gradle.lockfile"
    [[ -f "$repository/$path" ]] \
      || fail "$owner staged root is missing $path"
    cmp "$repository/$path" <(git -C "$repository" show "HEAD:$path") \
      || fail "$owner $path was injected after the assembled-root commit"
    actual_project_count=$((actual_project_count + 1))
  done < <(owner_proof_projects "$owner")
  [[ "$actual_project_count" == "$expected_project_count" ]] \
    || fail "$owner expected $expected_project_count project lockfiles"
  [[ -f "$repository/buildSrc/gradle.lockfile" ]] \
    || fail "$owner staged root is missing buildSrc/gradle.lockfile"
  [[ -f "$repository/gradle/verification-metadata.xml" ]] \
    || fail "$owner staged root is missing verification metadata"
  cmp "$repository/buildSrc/gradle.lockfile" \
    <(git -C "$repository" show HEAD:buildSrc/gradle.lockfile) \
    || fail "$owner buildSrc lockfile was injected after commit"
  cmp "$repository/gradle/verification-metadata.xml" \
    <(git -C "$repository" show HEAD:gradle/verification-metadata.xml) \
    || fail "$owner verification metadata was injected after commit"
  [[ -z $(git -C "$repository" status --porcelain=v1 --untracked-files=all) ]] \
    || fail "$owner staged root is dirty after proof-bundle injection"
}

write_archive_authority() {
  local path=$1
  local approved_archive=$2
  approved_archive=$(canonical_fixture_destination "$approved_archive")
  {
    printf 'format=bean-coordinator-archive-authority-v1\n'
    printf 'approved_archive=%s\n' "$approved_archive"
  } >"$path"
  chmod 0600 "$path"
}

canonical_fixture_destination() {
  local path=$1
  local parent
  parent=$(cd "$(dirname "$path")" && pwd -P)
  printf '%s/%s\n' "$parent" "$(basename "$path")"
}

runner_prepare() {
  local fixture=$1
  local cut_sha=$2
  local base=$3
  "$RUNNER" prepare --fixture-mode \
    --source-repository "$fixture" \
    --cut-sha "$cut_sha" \
    --artifact-repository "$base/artifacts" \
    --artifact-tuple "$base/inputs/artifact-tuple.properties" \
    --local-split-acceptance-bundle "$base/inputs/local-split-acceptance" \
    --proof-tool-root "$base/inputs/proof-tool-root" \
    --expected-git "$base/inputs/runtime/tools/git" \
    --expected-git-filter-repo \
      "$base/inputs/runtime/tools/git-filter-repo" \
    --expected-gitleaks "$base/inputs/runtime/tools/gitleaks" \
    --expected-gradle "$base/inputs/runtime/tools/gradle" \
    --expected-java "$base/inputs/runtime/tools/java" \
    --expected-cargo "$base/inputs/runtime/tools/cargo" \
    --expected-rustc "$base/inputs/runtime/tools/rustc" \
    --expected-java-home "$base/inputs/runtime/java-home" \
    --expected-libsodium "$base/inputs/runtime/libsodium" \
    --expected-libblst "$base/inputs/runtime/libblst" \
    --expected-libsecp256k1 "$base/inputs/runtime/libsecp256k1" \
    --zw3rk-notice "$base/inputs/zw3rk.NOTICE" \
    --bitgongjakso-notice "$base/inputs/bitgongjakso.NOTICE" \
    --kalxas-notice "$base/inputs/kalxas.NOTICE" \
    --kalxas-target "$base/kalxas/cardano-bean" \
    --bitgongjakso-target "$base/bitgongjakso/cardano-bean" \
    --coordinator-archive "$base/coordinator/transaction" \
    --coordinator-archive-authority \
      "$base/inputs/coordinator-archive-authority.properties" \
    --zw3rk-owner-proof-bundle "$base/inputs/zw3rk-owner-proof" \
    --bitgongjakso-owner-proof-bundle \
      "$base/inputs/bitgongjakso-owner-proof" \
    --kalxas-owner-proof-bundle "$base/inputs/kalxas-owner-proof" \
    --zw3rk-prune-staging "$base/zw3rk-prune-rehearsal" \
    --zw3rk-prune-authority "$base/inputs/zw3rk-prune-authority.properties"
}

runner_prepare_without_archive_authority() {
  local fixture=$1
  local cut_sha=$2
  local base=$3
  "$RUNNER" prepare --fixture-mode \
    --source-repository "$fixture" \
    --cut-sha "$cut_sha" \
    --artifact-repository "$base/artifacts" \
    --artifact-tuple "$base/inputs/artifact-tuple.properties" \
    --local-split-acceptance-bundle "$base/inputs/local-split-acceptance" \
    --proof-tool-root "$base/inputs/proof-tool-root" \
    --expected-git "$base/inputs/runtime/tools/git" \
    --expected-git-filter-repo \
      "$base/inputs/runtime/tools/git-filter-repo" \
    --expected-gitleaks "$base/inputs/runtime/tools/gitleaks" \
    --expected-gradle "$base/inputs/runtime/tools/gradle" \
    --expected-java "$base/inputs/runtime/tools/java" \
    --expected-cargo "$base/inputs/runtime/tools/cargo" \
    --expected-rustc "$base/inputs/runtime/tools/rustc" \
    --expected-java-home "$base/inputs/runtime/java-home" \
    --expected-libsodium "$base/inputs/runtime/libsodium" \
    --expected-libblst "$base/inputs/runtime/libblst" \
    --expected-libsecp256k1 "$base/inputs/runtime/libsecp256k1" \
    --zw3rk-notice "$base/inputs/zw3rk.NOTICE" \
    --bitgongjakso-notice "$base/inputs/bitgongjakso.NOTICE" \
    --kalxas-notice "$base/inputs/kalxas.NOTICE" \
    --kalxas-target "$base/kalxas/cardano-bean" \
    --bitgongjakso-target "$base/bitgongjakso/cardano-bean" \
    --coordinator-archive "$base/coordinator/transaction" \
    --zw3rk-owner-proof-bundle "$base/inputs/zw3rk-owner-proof" \
    --bitgongjakso-owner-proof-bundle \
      "$base/inputs/bitgongjakso-owner-proof" \
    --kalxas-owner-proof-bundle "$base/inputs/kalxas-owner-proof" \
    --zw3rk-prune-staging "$base/zw3rk-prune-rehearsal" \
    --zw3rk-prune-authority "$base/inputs/zw3rk-prune-authority.properties"
}

runner_prepare_with_delayed_proof() {
  BEAN_SPLIT_RUNNER_TEST_DELAY_OWNER_PROOF=1 runner_prepare "$@"
}

runner_publish() {
  local fixture=$1
  local cut_sha=$2
  local base=$3
  local archive=${4:-"$base/coordinator/transaction"}
  "$RUNNER" publish-downstream --fixture-mode \
    --source-repository "$fixture" \
    --cut-sha "$cut_sha" \
    --artifact-repository "$base/artifacts" \
    --artifact-tuple "$base/inputs/artifact-tuple.properties" \
    --local-split-acceptance-bundle "$base/inputs/local-split-acceptance" \
    --proof-tool-root "$base/inputs/proof-tool-root" \
    --expected-git "$base/inputs/runtime/tools/git" \
    --expected-git-filter-repo \
      "$base/inputs/runtime/tools/git-filter-repo" \
    --expected-gitleaks "$base/inputs/runtime/tools/gitleaks" \
    --expected-gradle "$base/inputs/runtime/tools/gradle" \
    --expected-java "$base/inputs/runtime/tools/java" \
    --expected-cargo "$base/inputs/runtime/tools/cargo" \
    --expected-rustc "$base/inputs/runtime/tools/rustc" \
    --expected-java-home "$base/inputs/runtime/java-home" \
    --expected-libsodium "$base/inputs/runtime/libsodium" \
    --expected-libblst "$base/inputs/runtime/libblst" \
    --expected-libsecp256k1 "$base/inputs/runtime/libsecp256k1" \
    --zw3rk-notice "$base/inputs/zw3rk.NOTICE" \
    --bitgongjakso-notice "$base/inputs/bitgongjakso.NOTICE" \
    --kalxas-notice "$base/inputs/kalxas.NOTICE" \
    --kalxas-target "$base/kalxas/cardano-bean" \
    --bitgongjakso-target "$base/bitgongjakso/cardano-bean" \
    --coordinator-archive "$archive" \
    --coordinator-archive-authority \
      "$base/inputs/coordinator-archive-authority.properties" \
    --zw3rk-owner-proof-bundle "$base/inputs/zw3rk-owner-proof" \
    --bitgongjakso-owner-proof-bundle \
      "$base/inputs/bitgongjakso-owner-proof" \
    --kalxas-owner-proof-bundle "$base/inputs/kalxas-owner-proof" \
    --zw3rk-prune-staging "$base/zw3rk-prune-rehearsal" \
    --zw3rk-prune-authority "$base/inputs/zw3rk-prune-authority.properties"
}

runner_stage_zw3rk() {
  local fixture=$1
  local cut_sha=$2
  local base=$3
  "$RUNNER" stage-zw3rk-prune --fixture-mode \
    --source-repository "$fixture" \
    --cut-sha "$cut_sha" \
    --artifact-repository "$base/artifacts" \
    --artifact-tuple "$base/inputs/artifact-tuple.properties" \
    --local-split-acceptance-bundle "$base/inputs/local-split-acceptance" \
    --proof-tool-root "$base/inputs/proof-tool-root" \
    --expected-git "$base/inputs/runtime/tools/git" \
    --expected-git-filter-repo \
      "$base/inputs/runtime/tools/git-filter-repo" \
    --expected-gitleaks "$base/inputs/runtime/tools/gitleaks" \
    --expected-gradle "$base/inputs/runtime/tools/gradle" \
    --expected-java "$base/inputs/runtime/tools/java" \
    --expected-cargo "$base/inputs/runtime/tools/cargo" \
    --expected-rustc "$base/inputs/runtime/tools/rustc" \
    --expected-java-home "$base/inputs/runtime/java-home" \
    --expected-libsodium "$base/inputs/runtime/libsodium" \
    --expected-libblst "$base/inputs/runtime/libblst" \
    --expected-libsecp256k1 "$base/inputs/runtime/libsecp256k1" \
    --zw3rk-notice "$base/inputs/zw3rk.NOTICE" \
    --bitgongjakso-notice "$base/inputs/bitgongjakso.NOTICE" \
    --kalxas-notice "$base/inputs/kalxas.NOTICE" \
    --kalxas-target "$base/kalxas/cardano-bean" \
    --bitgongjakso-target "$base/bitgongjakso/cardano-bean" \
    --coordinator-archive "$base/coordinator/transaction" \
    --coordinator-archive-authority \
      "$base/inputs/coordinator-archive-authority.properties" \
    --zw3rk-owner-proof-bundle "$base/inputs/zw3rk-owner-proof" \
    --bitgongjakso-owner-proof-bundle \
      "$base/inputs/bitgongjakso-owner-proof" \
    --kalxas-owner-proof-bundle "$base/inputs/kalxas-owner-proof" \
    --zw3rk-prune-staging "$base/zw3rk-prune-rehearsal" \
    --zw3rk-prune-authority "$base/inputs/zw3rk-prune-authority.properties" \
    --downstream-validation "$base/inputs/downstream-validation.properties"
}

[[ -x "$RUNNER" ]] || fail "missing executable runner: $RUNNER"

bash_env_marker="$TMP/bash-env.marker"
bash_env_hook="$TMP/bash-env.sh"
printf 'printf "unexpected startup hook\\\\n" >%q\n' "$bash_env_marker" \
  >"$bash_env_hook"
chmod 0444 "$bash_env_hook"
expect_failure "startup shell environment" "prepare is missing --source-repository" \
  env BASH_ENV="$bash_env_hook" "$RUNNER" prepare
[[ ! -e "$bash_env_marker" ]] \
  || fail "runner executed BASH_ENV before establishing its authority boundary"

fixture=$(prepare_fixture positive)
cut_sha=$(git -C "$fixture" rev-parse HEAD)
base="$TMP/positive/run"
mkdir -p "$base/kalxas" "$base/bitgongjakso" "$base/coordinator"
write_external_inputs "$base" "$cut_sha" "$fixture"

api_gate="$fixture/scripts/check-bean-supported-api.sh"
expect_failure "API gate rejects an omitted/default epoch" \
  "explicit accepted epoch --epoch R12 is required" \
  "$api_gate" --require-remediated "$fixture"
expect_failure "API gate rejects the wrong epoch" \
  "explicit accepted epoch --epoch R12 is required" \
  "$api_gate" --epoch R10 --require-remediated "$fixture"
"$api_gate" --epoch R12 --require-remediated "$fixture" >/dev/null

cache_audit="$base/inputs/owner-cold-cache-audit.tsv"
expected_git_log="$base/inputs/expected-git.log"
shadow_git_log="$base/inputs/shadow-git.log"
shadow_perl_log="$base/inputs/shadow-perl.log"
rm -f "$expected_git_log" "$shadow_git_log" "$shadow_perl_log"
BEAN_OWNER_COLD_CACHE_AUDIT_LOG="$cache_audit" \
BEAN_SPLIT_RUNNER_TEST_EXPECTED_GIT_LOG="$expected_git_log" \
BEAN_SPLIT_RUNNER_TEST_GIT_SHADOW_LOG="$shadow_git_log" \
BEAN_SPLIT_RUNNER_TEST_PERL_SHADOW_LOG="$shadow_perl_log" \
PATH="$TMP/path-shadow:$PATH" \
  runner_prepare "$fixture" "$cut_sha" "$base"
[[ -s "$expected_git_log" ]] \
  || fail "runner did not exercise caller-authoritative Git"
[[ ! -e "$shadow_git_log" ]] \
  || fail "runner used PATH-shadow Git instead of caller authority"
[[ ! -e "$shadow_perl_log" ]] \
  || fail "runner used a caller-controlled PATH tool"
[[ -d "$base/coordinator/transaction" ]] || fail "prepare did not publish coordinator archive"
[[ $(wc -l <"$cache_audit" | tr -d ' ') == 3 ]] \
  || fail "prepare did not run exactly three owner cold caches"
[[ $(cut -f2 "$cache_audit" | LC_ALL=C sort -u | wc -l | tr -d ' ') == 3 ]] \
  || fail "prepare reused a Gradle user home across owners"
for owner in kalxas bitgongjakso zw3rk; do
  grep -Eq \
    $'\t.*/\\.transaction\\.staging\\.[^/]*/private/gradle-user-home-'"$owner"'$' \
    "$cache_audit" \
    || fail "prepare did not use the absent stage-private $owner Gradle home"
done
assert_owner_proof_committed \
  "$base/coordinator/transaction/staged/kalxas" kalxas 14
assert_owner_proof_committed \
  "$base/coordinator/transaction/staged/bitgongjakso" bitgongjakso 8
assert_owner_proof_committed \
  "$base/coordinator/transaction/staged/zw3rk-prune-rehearsal" zw3rk 18
[[ ! -e "$base/kalxas/cardano-bean" && ! -e "$base/bitgongjakso/cardano-bean" ]] \
  || fail "prepare published final downstream paths"
grep -Fxq 'state=PREPARED' "$base/coordinator/transaction/state.properties" \
  || fail "prepare state is not PREPARED"
authority="$base/inputs/coordinator-archive-authority.properties"
authority_canonical=$(canonical_fixture_destination "$authority")
archive_canonical=$(
  canonical_fixture_destination "$base/coordinator/transaction"
)
authority_sha=$(shasum -a 256 "$authority" | awk '{print $1}')
plan="$base/coordinator/transaction/plan.properties"
state="$base/coordinator/transaction/state.properties"
grep -Fxq "coordinator_archive_authority=$authority_canonical" "$plan" \
  || fail "prepare plan did not bind the external archive authority path"
grep -Fxq "coordinator_archive_authority_sha256=$authority_sha" "$plan" \
  || fail "prepare plan did not bind the external archive authority hash"
grep -Fxq "coordinator_archive_approved_path=$archive_canonical" "$plan" \
  || fail "prepare plan did not bind the approved archive path"
grep -Fxq "coordinator_archive_authority=$authority_canonical" "$state" \
  || fail "prepare state did not bind the external archive authority path"
grep -Fxq "coordinator_archive_authority_sha256=$authority_sha" "$state" \
  || fail "prepare state did not bind the external archive authority hash"
grep -Fxq "coordinator_archive_approved_path=$archive_canonical" "$state" \
  || fail "prepare state did not bind the approved archive path"
for owner in zw3rk bitgongjakso kalxas; do
  proof="$base/inputs/$owner-owner-proof"
  proof_canonical=$(cd "$proof" && pwd -P)
  proof_sha=$(shasum -a 256 "$proof/manifest.tsv" | awk '{print $1}')
  grep -Fxq "${owner}_owner_proof_bundle=$proof_canonical" "$plan" \
    || fail "prepare plan did not bind the $owner proof path"
  grep -Fxq "${owner}_owner_proof_manifest_sha256=$proof_sha" "$plan" \
    || fail "prepare plan did not bind the $owner proof manifest"
done
acceptance="$base/inputs/local-split-acceptance"
acceptance_canonical=$(cd "$acceptance" && pwd -P)
acceptance_sha=$(shasum -a 256 "$acceptance/manifest.tsv" | awk '{print $1}')
grep -Fxq "local_split_acceptance_bundle=$acceptance_canonical" "$plan" \
  || fail "prepare plan did not bind the external local split acceptance path"
grep -Fxq "local_split_acceptance_manifest_sha256=$acceptance_sha" "$plan" \
  || fail "prepare plan did not bind the local split acceptance manifest"
proof_tool_root_canonical=$(cd "$base/inputs/proof-tool-root" && pwd -P)
runtime_canonical=$(cd "$base/inputs/runtime" && pwd -P)
for binding in \
  "proof_tool_root=$proof_tool_root_canonical" \
  "expected_git=$runtime_canonical/tools/git" \
  "expected_git_filter_repo=$runtime_canonical/tools/git-filter-repo" \
  "expected_gitleaks=$runtime_canonical/tools/gitleaks" \
  "expected_gradle=$runtime_canonical/tools/gradle" \
  "expected_java=$runtime_canonical/tools/java" \
  "expected_cargo=$runtime_canonical/tools/cargo" \
  "expected_rustc=$runtime_canonical/tools/rustc" \
  "expected_java_home=$runtime_canonical/java-home" \
  "expected_libsodium=$runtime_canonical/libsodium" \
  "expected_libblst=$runtime_canonical/libblst" \
  "expected_libsecp256k1=$runtime_canonical/libsecp256k1"; do
  grep -Fxq "$binding" "$plan" \
    || fail "prepare plan omitted machine authority: $binding"
done
for tool in git git-filter-repo gitleaks; do
  tool_sha=$(shasum -a 256 "$runtime_canonical/tools/$tool" | awk '{print $1}')
  plan_key=${tool//-/_}
  grep -Fxq "expected_${plan_key}_sha256=$tool_sha" "$plan" \
    || fail "prepare plan omitted repository tool bytes: $tool"
done
[[ "$(shasum -a 256 \
    "$base/coordinator/transaction/inputs/local-split-acceptance/manifest.tsv" \
    | awk '{print $1}')" == "$acceptance_sha" ]] \
  || fail "captured local split acceptance differs from the external bundle"
[[ $(<"$base/coordinator/transaction/staged/kalxas/NOTICE") == \
  "Kalxas owner-specific notice" ]] || fail "Kalxas NOTICE bytes changed"
[[ $(<"$base/coordinator/transaction/staged/bitgongjakso/NOTICE") == \
  "Bitgongjakso owner-specific notice" ]] || fail "Bitgongjakso NOTICE bytes changed"

mv "$authority" "$authority.accepted"
write_archive_authority "$authority" "$base/coordinator/transaction"
expect_failure "archive authority swap" \
  "coordinator archive authority caller identity changed after prepare" \
  runner_publish "$fixture" "$cut_sha" "$base"
grep -Fxq 'state=PREPARED' "$state" \
  || fail "archive authority rejection advanced the transaction state"
[[ ! -e "$base/kalxas/cardano-bean" \
  && ! -e "$base/bitgongjakso/cardano-bean" ]] \
  || fail "archive authority rejection published a downstream target"
rm "$authority"
mv "$authority.accepted" "$authority"

mv "$base/inputs/kalxas.NOTICE" "$base/inputs/kalxas.NOTICE.accepted"
printf 'swapped notice\n' >"$base/inputs/kalxas.NOTICE"
expect_failure "NOTICE swap" "Kalxas NOTICE caller identity changed after prepare" \
  runner_publish "$fixture" "$cut_sha" "$base"
rm "$base/inputs/kalxas.NOTICE"
mv "$base/inputs/kalxas.NOTICE.accepted" "$base/inputs/kalxas.NOTICE"

mv "$acceptance" "$acceptance.accepted"
cp -R "$acceptance.accepted" "$acceptance"
expect_failure "acceptance swap" \
  "local split acceptance caller identity changed after prepare" \
  runner_publish "$fixture" "$cut_sha" "$base"
find -P "$acceptance" -type d -exec chmod u+rwx {} +
rm -rf "$acceptance"
mv "$acceptance.accepted" "$acceptance"
grep -Fxq 'state=PREPARED' "$state" \
  || fail "acceptance swap rejection advanced the transaction state"

kalxas_proof="$base/inputs/kalxas-owner-proof"
mv "$kalxas_proof" "$kalxas_proof.accepted"
cp -R "$kalxas_proof.accepted" "$kalxas_proof"
expect_failure "owner proof caller swap" \
  "kalxas owner proof caller identity changed after prepare" \
  runner_publish "$fixture" "$cut_sha" "$base"
find -P "$kalxas_proof" -type d -exec chmod u+rwx {} +
rm -rf "$kalxas_proof"
mv "$kalxas_proof.accepted" "$kalxas_proof"

runner_publish "$fixture" "$cut_sha" "$base"
[[ -d "$base/kalxas/cardano-bean" && -d "$base/bitgongjakso/cardano-bean" ]] \
  || fail "publish-downstream did not publish both repositories"
grep -Fxq 'state=DOWNSTREAM_PUBLISHED' "$base/coordinator/transaction/state.properties" \
  || fail "publish state is not DOWNSTREAM_PUBLISHED"

printf 'tampered=1\n' >>"$authority"
expect_failure "malformed archive authority before zw3rk stage" \
  "coordinator archive authority must contain exactly the version and approved path" \
  runner_stage_zw3rk "$fixture" "$cut_sha" "$base"
grep -Fxq 'state=DOWNSTREAM_PUBLISHED' "$state" \
  || fail "malformed archive authority advanced the transaction state"
[[ ! -e "$base/zw3rk-prune-rehearsal" ]] \
  || fail "malformed archive authority published the zw3rk rehearsal"
write_archive_authority "$authority" "$base/coordinator/transaction"

kalxas_tree=$(sed -n 's/^tree_sha256=//p' \
  "$base/coordinator/transaction/evidence/kalxas/final.properties")
bitgong_tree=$(sed -n 's/^tree_sha256=//p' \
  "$base/coordinator/transaction/evidence/bitgongjakso/final.properties")
{
  printf 'format=bean-split-downstream-validation-v1\n'
  printf 'cut_sha=%s\n' "$cut_sha"
  printf 'kalxas_tree_sha256=%s\n' "$kalxas_tree"
  printf 'bitgongjakso_tree_sha256=%s\n' "$bitgong_tree"
  printf 'status=ACCEPTED\n'
} >"$base/inputs/downstream-validation.properties"
printf 'external sentinel must survive\n' >"$base/inputs/external-sentinel"
ln -s "$base/inputs/external-sentinel" \
  "$base/coordinator/transaction/evidence/downstream-validation.sha256"
expect_failure "archive-internal evidence symlink" \
  "coordinator archive contains a symlink" \
  runner_stage_zw3rk "$fixture" "$cut_sha" "$base"
[[ $(<"$base/inputs/external-sentinel") == "external sentinel must survive" ]] \
  || fail "archive-internal evidence symlink overwrote its external sentinel"
rm "$base/coordinator/transaction/evidence/downstream-validation.sha256"
mv "$base/kalxas/cardano-bean" "$base/kalxas/cardano-bean.accepted"
expect_failure "missing downstream before zw3rk stage" \
  "Kalxas target must be an existing regular directory" \
  runner_stage_zw3rk "$fixture" "$cut_sha" "$base"
mv "$base/kalxas/cardano-bean.accepted" "$base/kalxas/cardano-bean"

mv "$base/bitgongjakso/cardano-bean" "$base/bitgongjakso/cardano-bean.accepted"
mkdir "$base/bitgongjakso/cardano-bean"
git -C "$base/bitgongjakso/cardano-bean" init -q
git -C "$base/bitgongjakso/cardano-bean" config user.name "Replacement fixture"
git -C "$base/bitgongjakso/cardano-bean" config user.email replacement@example.invalid
printf 'replacement\n' >"$base/bitgongjakso/cardano-bean/README.md"
git -C "$base/bitgongjakso/cardano-bean" add README.md
git -C "$base/bitgongjakso/cardano-bean" commit -qm "fixture: replacement target"
expect_failure "replaced downstream before zw3rk stage" \
  "Bitgongjakso target HEAD differs from accepted evidence" \
  runner_stage_zw3rk "$fixture" "$cut_sha" "$base"
[[ $(<"$base/bitgongjakso/cardano-bean/README.md") == replacement ]] \
  || fail "replaced downstream target was not preserved"
mv "$base/bitgongjakso/cardano-bean" \
  "$base/bitgongjakso/cardano-bean.replacement-preserved"
mv "$base/bitgongjakso/cardano-bean.accepted" \
  "$base/bitgongjakso/cardano-bean"

expect_failure "validation evidence promotion interruption" \
  "injected fixture interruption after downstream validation promotion" \
  env BEAN_SPLIT_RUNNER_TEST_INTERRUPT=after-downstream-validation-promotion \
  bash -c '"$@"' _ "$RUNNER" stage-zw3rk-prune --fixture-mode \
    --source-repository "$fixture" --cut-sha "$cut_sha" \
    --artifact-repository "$base/artifacts" \
    --artifact-tuple "$base/inputs/artifact-tuple.properties" \
    --zw3rk-notice "$base/inputs/zw3rk.NOTICE" \
    --bitgongjakso-notice "$base/inputs/bitgongjakso.NOTICE" \
    --kalxas-notice "$base/inputs/kalxas.NOTICE" \
    --kalxas-target "$base/kalxas/cardano-bean" \
    --bitgongjakso-target "$base/bitgongjakso/cardano-bean" \
    --coordinator-archive "$base/coordinator/transaction" \
    --coordinator-archive-authority \
      "$base/inputs/coordinator-archive-authority.properties" \
    --zw3rk-owner-proof-bundle "$base/inputs/zw3rk-owner-proof" \
    --bitgongjakso-owner-proof-bundle \
      "$base/inputs/bitgongjakso-owner-proof" \
    --kalxas-owner-proof-bundle "$base/inputs/kalxas-owner-proof" \
    --zw3rk-prune-staging "$base/zw3rk-prune-rehearsal" \
    --zw3rk-prune-authority "$base/inputs/zw3rk-prune-authority.properties" \
    --downstream-validation "$base/inputs/downstream-validation.properties"
[[ ! -e "$base/zw3rk-prune-rehearsal" \
  && ! -e "$base/coordinator/transaction/evidence/downstream-validation.properties" \
  && ! -e "$base/coordinator/transaction/evidence/downstream-validation.sha256" ]] \
  || fail "validation evidence interruption left a promoted or stale path"
grep -Fxq 'state=DOWNSTREAM_PUBLISHED' \
  "$base/coordinator/transaction/state.properties" \
  || fail "validation evidence interruption did not restore DOWNSTREAM_PUBLISHED"

validation_ready="$base/inputs/validation-promotion.ready"
BEAN_SPLIT_RUNNER_TEST_BARRIER=after-downstream-validation-promotion \
BEAN_SPLIT_RUNNER_TEST_BARRIER_READY="$validation_ready" \
  runner_stage_zw3rk "$fixture" "$cut_sha" "$base" \
  >"$base/validation-promotion.log" 2>&1 &
validation_pid=$!
for _ in {1..400}; do
  [[ -f "$validation_ready" ]] && break
  sleep 0.05
done
[[ -f "$validation_ready" ]] \
  || {
    cat "$base/validation-promotion.log" >&2
    fail "validation evidence replacement barrier was not reached"
  }
mv "$base/coordinator/transaction/evidence/downstream-validation.properties" \
  "$base/inputs/downstream-validation.promoted-original"
printf 'unexpected validation evidence replacement\n' \
  >"$base/coordinator/transaction/evidence/downstream-validation.properties"
validation_runner_pid=$(direct_child_pid "$validation_pid")
[[ -n "$validation_runner_pid" ]] \
  || fail "validation evidence replacement runner child was not found"
kill -TERM "$validation_runner_pid"
set +e
wait "$validation_pid"
validation_status=$?
set -e
[[ "$validation_status" == 143 ]] \
  || fail "validation evidence replacement TERM exited $validation_status"
grep -Fq \
  "unexpected replacement downstream validation evidence; preserved in place" \
  "$base/validation-promotion.log" \
  || {
    cat "$base/validation-promotion.log" >&2
    fail "validation evidence replacement was not reported"
  }
[[ $(<"$base/coordinator/transaction/evidence/downstream-validation.properties") == \
  "unexpected validation evidence replacement" ]] \
  || fail "unexpected validation evidence replacement was not preserved"
[[ ! -e "$base/zw3rk-prune-rehearsal" ]] \
  || fail "validation evidence replacement left the zw3rk rehearsal path"
grep -Fxq 'state=ZW3RK_REHEARSAL_STAGING' \
  "$base/coordinator/transaction/state.properties" \
  || fail "unsafe validation cleanup claimed DOWNSTREAM_PUBLISHED"
mv "$base/coordinator/transaction/evidence/downstream-validation.properties" \
  "$base/inputs/downstream-validation.replacement-preserved"
expect_failure "validation evidence recovery stop" \
  "recovered interrupted zw3rk rehearsal to DOWNSTREAM_PUBLISHED" \
  runner_stage_zw3rk "$fixture" "$cut_sha" "$base"
grep -Fxq 'state=DOWNSTREAM_PUBLISHED' \
  "$base/coordinator/transaction/state.properties" \
  || fail "validation evidence recovery did not restore DOWNSTREAM_PUBLISHED"

expect_failure "zw3rk staging interruption" \
  "injected fixture interruption after zw3rk rehearsal promotion" \
  env BEAN_SPLIT_RUNNER_TEST_INTERRUPT=after-zw3rk-stage \
  bash -c '"$@"' _ "$RUNNER" stage-zw3rk-prune --fixture-mode \
    --source-repository "$fixture" --cut-sha "$cut_sha" \
    --artifact-repository "$base/artifacts" \
    --artifact-tuple "$base/inputs/artifact-tuple.properties" \
    --zw3rk-notice "$base/inputs/zw3rk.NOTICE" \
    --bitgongjakso-notice "$base/inputs/bitgongjakso.NOTICE" \
    --kalxas-notice "$base/inputs/kalxas.NOTICE" \
    --kalxas-target "$base/kalxas/cardano-bean" \
    --bitgongjakso-target "$base/bitgongjakso/cardano-bean" \
    --coordinator-archive "$base/coordinator/transaction" \
    --coordinator-archive-authority \
      "$base/inputs/coordinator-archive-authority.properties" \
    --zw3rk-owner-proof-bundle "$base/inputs/zw3rk-owner-proof" \
    --bitgongjakso-owner-proof-bundle \
      "$base/inputs/bitgongjakso-owner-proof" \
    --kalxas-owner-proof-bundle "$base/inputs/kalxas-owner-proof" \
    --zw3rk-prune-staging "$base/zw3rk-prune-rehearsal" \
    --zw3rk-prune-authority "$base/inputs/zw3rk-prune-authority.properties" \
    --downstream-validation "$base/inputs/downstream-validation.properties"
[[ ! -e "$base/zw3rk-prune-rehearsal" ]] \
  || fail "zw3rk interruption left the rehearsal path"
grep -Fxq 'state=DOWNSTREAM_PUBLISHED' \
  "$base/coordinator/transaction/state.properties" \
  || fail "zw3rk interruption did not restore DOWNSTREAM_PUBLISHED"
runner_stage_zw3rk "$fixture" "$cut_sha" "$base"
[[ -d "$base/zw3rk-prune-rehearsal" ]] || fail "zw3rk prune rehearsal was not staged"
[[ -f "$fixture/zw3rk/node.txt" ]] || fail "source repository was pruned"
grep -Fxq 'state=ZW3RK_PRUNE_REHEARSAL_STAGED' \
  "$base/coordinator/transaction/state.properties" \
  || fail "final runner state is wrong"

stale_fixture=$(prepare_fixture stale)
stale_sha=$(git -C "$stale_fixture" rev-parse HEAD)
printf 'new head\n' >"$stale_fixture/new-head.txt"
cut_fixture_commit "$stale_fixture" "fixture: move head after requested cut"
stale_base="$TMP/stale/run"
mkdir -p "$stale_base/kalxas" "$stale_base/bitgongjakso" "$stale_base/coordinator"
write_external_inputs "$stale_base" "$stale_sha" "$stale_fixture"
expect_failure "stale SHA" "source HEAD does not equal CUT_SHA" \
  runner_prepare "$stale_fixture" "$stale_sha" "$stale_base"
[[ ! -e "$stale_base/coordinator/transaction" ]] \
  || fail "stale SHA left a coordinator archive"

after_commit_fixture=$(prepare_fixture after-commit-proof)
after_commit_sha=$(git -C "$after_commit_fixture" rev-parse HEAD)
after_commit_base="$TMP/after-commit-proof/run"
mkdir -p "$after_commit_base/kalxas" "$after_commit_base/bitgongjakso" \
  "$after_commit_base/coordinator"
write_external_inputs \
  "$after_commit_base" "$after_commit_sha" "$after_commit_fixture"
expect_failure "after-commit proof injection" \
  "kalxas materialized repository is dirty" \
  runner_prepare_with_delayed_proof \
    "$after_commit_fixture" "$after_commit_sha" "$after_commit_base"
[[ ! -e "$after_commit_base/coordinator/transaction" \
  && ! -e "$after_commit_base/kalxas/cardano-bean" \
  && ! -e "$after_commit_base/bitgongjakso/cardano-bean" ]] \
  || fail "after-commit proof injection left a partial split path"
mv "$after_commit_base/inputs/zw3rk-owner-proof" \
  "$after_commit_base/inputs/zw3rk-owner-proof.accepted"
cp -R "$after_commit_base/inputs/bitgongjakso-owner-proof" \
  "$after_commit_base/inputs/zw3rk-owner-proof"
expect_failure "cross-owner proof bundle" "bundle file inventory differs" \
  runner_prepare \
    "$after_commit_fixture" "$after_commit_sha" "$after_commit_base"
find -P "$after_commit_base/inputs/zw3rk-owner-proof" \
  -type d -exec chmod u+rwx {} +
rm -rf "$after_commit_base/inputs/zw3rk-owner-proof"
mv "$after_commit_base/inputs/zw3rk-owner-proof.accepted" \
  "$after_commit_base/inputs/zw3rk-owner-proof"

authority_fixture=$(prepare_fixture archive-authority)
authority_sha_cut=$(git -C "$authority_fixture" rev-parse HEAD)
authority_base="$TMP/archive-authority/run"
mkdir -p "$authority_base/kalxas" "$authority_base/bitgongjakso" \
  "$authority_base/coordinator"
write_external_inputs "$authority_base" "$authority_sha_cut" "$authority_fixture"
authority_file="$authority_base/inputs/coordinator-archive-authority.properties"
expect_failure "missing archive authority" \
  "prepare is missing --coordinator-archive-authority" \
  runner_prepare_without_archive_authority \
    "$authority_fixture" "$authority_sha_cut" "$authority_base"
[[ ! -e "$authority_base/coordinator/transaction" ]] \
  || fail "missing archive authority rejection created the archive"
chmod 0644 "$authority_file"
expect_failure "permissive archive authority" \
  "coordinator archive authority must be owned by the current caller with mode 0600" \
  runner_prepare "$authority_fixture" "$authority_sha_cut" "$authority_base"
[[ ! -e "$authority_base/coordinator/transaction" ]] \
  || fail "permissive archive authority rejection created the archive"
chmod 0600 "$authority_file"
mv "$authority_file" "$authority_file.accepted"
ln -s "$authority_file.accepted" "$authority_file"
expect_failure "symlink archive authority" \
  "coordinator archive authority must not be a symlink" \
  runner_prepare "$authority_fixture" "$authority_sha_cut" "$authority_base"
[[ ! -e "$authority_base/coordinator/transaction" ]] \
  || fail "symlink archive authority rejection created the archive"
rm "$authority_file"
mv "$authority_file.accepted" "$authority_file"
write_archive_authority "$authority_file" "$authority_base/coordinator/alternate"
expect_failure "unapproved coordinator archive" \
  "coordinator archive differs from approved external authority" \
  runner_prepare "$authority_fixture" "$authority_sha_cut" "$authority_base"
[[ ! -e "$authority_base/coordinator/transaction" ]] \
  || fail "unapproved archive rejection created the archive"
write_archive_authority "$authority_file" "$authority_base/coordinator/transaction"
{
  printf 'format=bean-coordinator-archive-authority-v1\n'
  printf 'approved_archive=%s\n' \
    "$authority_base/coordinator/../coordinator/transaction"
} >"$authority_file"
chmod 0600 "$authority_file"
expect_failure "non-canonical archive approval" \
  "coordinator archive authority approved path must be canonical" \
  runner_prepare "$authority_fixture" "$authority_sha_cut" "$authority_base"
[[ ! -e "$authority_base/coordinator/transaction" ]] \
  || fail "non-canonical archive authority rejection created the archive"
write_archive_authority "$authority_file" "$authority_base/coordinator/transaction"
printf 'unexpected=property\n' >>"$authority_file"
expect_failure "extended archive authority format" \
  "coordinator archive authority must contain exactly the version and approved path" \
  runner_prepare "$authority_fixture" "$authority_sha_cut" "$authority_base"
[[ ! -e "$authority_base/coordinator/transaction" ]] \
  || fail "malformed archive authority rejection created the archive"

symlink_fixture=$(prepare_fixture symlink)
symlink_sha=$(git -C "$symlink_fixture" rev-parse HEAD)
symlink_base="$TMP/symlink/run"
mkdir -p "$symlink_base/kalxas" "$symlink_base/bitgongjakso" "$symlink_base/coordinator"
write_external_inputs "$symlink_base" "$symlink_sha" "$symlink_fixture"
ln -s "$TMP/absent" "$symlink_base/kalxas/cardano-bean"
expect_failure "symlink target" "must be absent and not a symlink" \
  runner_prepare "$symlink_fixture" "$symlink_sha" "$symlink_base"

collision_fixture=$(prepare_fixture collision)
collision_sha=$(git -C "$collision_fixture" rev-parse HEAD)
collision_base="$TMP/collision/run"
mkdir -p "$collision_base/kalxas" "$collision_base/bitgongjakso" "$collision_base/coordinator"
write_external_inputs "$collision_base" "$collision_sha" "$collision_fixture"
expect_failure "path collision" "split output paths collide" \
  "$RUNNER" prepare --fixture-mode \
    --source-repository "$collision_fixture" --cut-sha "$collision_sha" \
    --artifact-repository "$collision_base/artifacts" \
    --artifact-tuple "$collision_base/inputs/artifact-tuple.properties" \
    --zw3rk-notice "$collision_base/inputs/zw3rk.NOTICE" \
    --bitgongjakso-notice "$collision_base/inputs/bitgongjakso.NOTICE" \
    --kalxas-notice "$collision_base/inputs/kalxas.NOTICE" \
    --kalxas-target "$collision_base/kalxas/cardano-bean" \
    --bitgongjakso-target "$collision_base/kalxas/cardano-bean" \
    --coordinator-archive "$collision_base/coordinator/transaction" \
    --coordinator-archive-authority \
      "$collision_base/inputs/coordinator-archive-authority.properties" \
    --zw3rk-owner-proof-bundle "$collision_base/inputs/zw3rk-owner-proof" \
    --bitgongjakso-owner-proof-bundle \
      "$collision_base/inputs/bitgongjakso-owner-proof" \
    --kalxas-owner-proof-bundle \
      "$collision_base/inputs/kalxas-owner-proof" \
    --zw3rk-prune-staging "$collision_base/zw3rk-prune-rehearsal" \
    --zw3rk-prune-authority "$collision_base/inputs/zw3rk-prune-authority.properties"
protected_www=/Users/angerman/Projects/bitgongjakso/www
protected_www_head=
protected_www_status=
if [[ -d "$protected_www/.git" ]]; then
  protected_www_head=$(git -C "$protected_www" rev-parse HEAD)
  protected_www_status=$(git -C "$protected_www" status --porcelain=v1 --untracked-files=all)
fi
expect_failure "protected Bitgongjakso www target" \
  "target must not contain or be inside the protected Bitgongjakso www repository" \
  "$RUNNER" prepare --fixture-mode \
    --source-repository "$collision_fixture" --cut-sha "$collision_sha" \
    --artifact-repository "$collision_base/artifacts" \
    --artifact-tuple "$collision_base/inputs/artifact-tuple.properties" \
    --zw3rk-notice "$collision_base/inputs/zw3rk.NOTICE" \
    --bitgongjakso-notice "$collision_base/inputs/bitgongjakso.NOTICE" \
    --kalxas-notice "$collision_base/inputs/kalxas.NOTICE" \
    --kalxas-target "$collision_base/kalxas/cardano-bean" \
    --bitgongjakso-target "$protected_www" \
    --coordinator-archive "$collision_base/coordinator/transaction" \
    --coordinator-archive-authority \
      "$collision_base/inputs/coordinator-archive-authority.properties" \
    --zw3rk-owner-proof-bundle "$collision_base/inputs/zw3rk-owner-proof" \
    --bitgongjakso-owner-proof-bundle \
      "$collision_base/inputs/bitgongjakso-owner-proof" \
    --kalxas-owner-proof-bundle \
      "$collision_base/inputs/kalxas-owner-proof" \
    --zw3rk-prune-staging "$collision_base/zw3rk-prune-rehearsal" \
    --zw3rk-prune-authority "$collision_base/inputs/zw3rk-prune-authority.properties"
if [[ -n "$protected_www_head" ]]; then
  [[ $(git -C "$protected_www" rev-parse HEAD) == "$protected_www_head" \
    && $(git -C "$protected_www" status --porcelain=v1 --untracked-files=all) == \
      "$protected_www_status" ]] \
    || fail "protected Bitgongjakso www repository changed"
fi
expect_failure "vertical-tab path" "contains a C0 or DEL byte" \
  "$RUNNER" prepare --fixture-mode \
    --source-repository "$collision_fixture" --cut-sha "$collision_sha" \
    --artifact-repository "$collision_base/artifacts" \
    --artifact-tuple "$collision_base/inputs/artifact-tuple.properties" \
    --zw3rk-notice "$collision_base/inputs/zw3rk.NOTICE" \
    --bitgongjakso-notice "$collision_base/inputs/bitgongjakso.NOTICE" \
    --kalxas-notice "$collision_base/inputs/kalxas.NOTICE" \
    --kalxas-target "$collision_base/kalxas/cardano"$'\v'"bean" \
    --bitgongjakso-target "$collision_base/bitgongjakso/cardano-bean" \
    --coordinator-archive "$collision_base/coordinator/transaction" \
    --coordinator-archive-authority \
      "$collision_base/inputs/coordinator-archive-authority.properties" \
    --zw3rk-owner-proof-bundle "$collision_base/inputs/zw3rk-owner-proof" \
    --bitgongjakso-owner-proof-bundle \
      "$collision_base/inputs/bitgongjakso-owner-proof" \
    --kalxas-owner-proof-bundle \
      "$collision_base/inputs/kalxas-owner-proof" \
    --zw3rk-prune-staging "$collision_base/zw3rk-prune-rehearsal" \
    --zw3rk-prune-authority "$collision_base/inputs/zw3rk-prune-authority.properties"
expect_failure "DEL path" "contains a C0 or DEL byte" \
  "$RUNNER" prepare --fixture-mode \
    --source-repository "$collision_fixture" --cut-sha "$collision_sha" \
    --artifact-repository "$collision_base/artifacts" \
    --artifact-tuple "$collision_base/inputs/artifact-tuple.properties" \
    --zw3rk-notice "$collision_base/inputs/zw3rk.NOTICE" \
    --bitgongjakso-notice "$collision_base/inputs/bitgongjakso.NOTICE" \
    --kalxas-notice "$collision_base/inputs/kalxas.NOTICE" \
    --kalxas-target "$collision_base/kalxas/cardano"$'\177'"bean" \
    --bitgongjakso-target "$collision_base/bitgongjakso/cardano-bean" \
    --coordinator-archive "$collision_base/coordinator/transaction" \
    --coordinator-archive-authority \
      "$collision_base/inputs/coordinator-archive-authority.properties" \
    --zw3rk-owner-proof-bundle "$collision_base/inputs/zw3rk-owner-proof" \
    --bitgongjakso-owner-proof-bundle \
      "$collision_base/inputs/bitgongjakso-owner-proof" \
    --kalxas-owner-proof-bundle \
      "$collision_base/inputs/kalxas-owner-proof" \
    --zw3rk-prune-staging "$collision_base/zw3rk-prune-rehearsal" \
    --zw3rk-prune-authority "$collision_base/inputs/zw3rk-prune-authority.properties"

interrupt_fixture=$(prepare_fixture interrupt)
interrupt_sha=$(git -C "$interrupt_fixture" rev-parse HEAD)
interrupt_base="$TMP/interrupt/run"
mkdir -p "$interrupt_base/kalxas" "$interrupt_base/bitgongjakso" \
  "$interrupt_base/coordinator"
write_external_inputs "$interrupt_base" "$interrupt_sha" "$interrupt_fixture"
expect_failure "prepare interruption" "injected fixture interruption after Kalxas staging" \
  env BEAN_SPLIT_RUNNER_TEST_INTERRUPT=after-kalxas \
  "$RUNNER" prepare --fixture-mode \
  --source-repository "$interrupt_fixture" --cut-sha "$interrupt_sha" \
  --artifact-repository "$interrupt_base/artifacts" \
  --artifact-tuple "$interrupt_base/inputs/artifact-tuple.properties" \
  --zw3rk-notice "$interrupt_base/inputs/zw3rk.NOTICE" \
  --bitgongjakso-notice "$interrupt_base/inputs/bitgongjakso.NOTICE" \
  --kalxas-notice "$interrupt_base/inputs/kalxas.NOTICE" \
  --kalxas-target "$interrupt_base/kalxas/cardano-bean" \
  --bitgongjakso-target "$interrupt_base/bitgongjakso/cardano-bean" \
  --coordinator-archive "$interrupt_base/coordinator/transaction" \
  --coordinator-archive-authority \
    "$interrupt_base/inputs/coordinator-archive-authority.properties" \
  --zw3rk-owner-proof-bundle "$interrupt_base/inputs/zw3rk-owner-proof" \
  --bitgongjakso-owner-proof-bundle \
    "$interrupt_base/inputs/bitgongjakso-owner-proof" \
  --kalxas-owner-proof-bundle "$interrupt_base/inputs/kalxas-owner-proof" \
  --zw3rk-prune-staging "$interrupt_base/zw3rk-prune-rehearsal" \
  --zw3rk-prune-authority "$interrupt_base/inputs/zw3rk-prune-authority.properties"
[[ ! -e "$interrupt_base/coordinator/transaction" \
  && ! -e "$interrupt_base/kalxas/cardano-bean" \
  && ! -e "$interrupt_base/bitgongjakso/cardano-bean" ]] \
  || fail "prepare interruption left partial final paths"

publish_fixture=$(prepare_fixture publish)
publish_sha=$(git -C "$publish_fixture" rev-parse HEAD)
publish_base="$TMP/publish/run"
mkdir -p "$publish_base/kalxas" "$publish_base/bitgongjakso" "$publish_base/coordinator"
write_external_inputs "$publish_base" "$publish_sha" "$publish_fixture"
runner_prepare "$publish_fixture" "$publish_sha" "$publish_base"
alternate_archive="$publish_base/coordinator/alternate-transaction"
cp -R "$publish_base/coordinator/transaction" "$alternate_archive"
chmod 0700 "$alternate_archive"
alternate_plan="$alternate_archive/plan.properties"
alternate_state="$alternate_archive/state.properties"
alternate_canonical=$(canonical_fixture_destination "$alternate_archive")
alternate_captured_authority="$alternate_archive/inputs/coordinator-archive-authority.properties"
write_archive_authority "$alternate_captured_authority" "$alternate_archive"
alternate_authority_sha=$(
  shasum -a 256 "$alternate_captured_authority" | awk '{print $1}'
)
perl -pi -e \
  "s#^coordinator_archive=.*#coordinator_archive=$alternate_canonical#;" \
  "$alternate_plan"
perl -pi -e \
  "s#^coordinator_archive_approved_path=.*#coordinator_archive_approved_path=$alternate_canonical#;" \
  "$alternate_plan" "$alternate_state"
perl -pi -e \
  "s/^coordinator_archive_authority_sha256=.*/coordinator_archive_authority_sha256=$alternate_authority_sha/" \
  "$alternate_plan" "$alternate_state"
alternate_plan_sha=$(shasum -a 256 "$alternate_plan" | awk '{print $1}')
perl -pi -e "s/^plan_sha256=.*/plan_sha256=$alternate_plan_sha/" \
  "$alternate_state"
alternate_state_sha=$(shasum -a 256 "$alternate_state" | awk '{print $1}')
expect_failure "coherently rewritten alternate archive" \
  "coordinator archive differs from approved external authority" \
  runner_publish "$publish_fixture" "$publish_sha" "$publish_base" \
    "$alternate_archive"
[[ $(shasum -a 256 "$alternate_state" | awk '{print $1}') == \
  "$alternate_state_sha" ]] \
  || fail "alternate archive rejection mutated state"
[[ ! -e "$publish_base/kalxas/cardano-bean" \
  && ! -e "$publish_base/bitgongjakso/cardano-bean" ]] \
  || fail "alternate archive rejection published a downstream target"

mode_fixture=$(prepare_fixture archive-mode)
mode_sha=$(git -C "$mode_fixture" rev-parse HEAD)
mode_base="$TMP/archive-mode/run"
mkdir -p "$mode_base/kalxas" "$mode_base/bitgongjakso" "$mode_base/coordinator"
write_external_inputs "$mode_base" "$mode_sha" "$mode_fixture"
runner_prepare "$mode_fixture" "$mode_sha" "$mode_base"
mode_archive="$mode_base/coordinator/transaction"
mode_state_sha=$(shasum -a 256 "$mode_archive/state.properties" | awk '{print $1}')
chmod 0755 "$mode_archive"
expect_failure "permissive coordinator archive root" \
  "coordinator archive root must be owned by the current caller with mode 0700" \
  runner_publish "$mode_fixture" "$mode_sha" "$mode_base"
[[ $(shasum -a 256 "$mode_archive/state.properties" | awk '{print $1}') == \
  "$mode_state_sha" ]] \
  || fail "archive-mode rejection mutated the transaction state"
grep -Fxq 'state=PREPARED' "$mode_archive/state.properties" \
  || fail "archive-mode rejection advanced the transaction state"
[[ ! -e "$mode_base/kalxas/cardano-bean" \
  && ! -e "$mode_base/bitgongjakso/cardano-bean" ]] \
  || fail "archive-mode rejection published a downstream target"

cp "$publish_base/coordinator/transaction/plan.properties" \
  "$publish_base/coordinator/transaction/plan.properties.saved"
printf 'tampered=1\n' >>"$publish_base/coordinator/transaction/plan.properties"
expect_failure "tampered plan" "coordinator archive plan/state integrity mismatch" \
  runner_publish "$publish_fixture" "$publish_sha" "$publish_base"
mv "$publish_base/coordinator/transaction/plan.properties.saved" \
  "$publish_base/coordinator/transaction/plan.properties"
plan="$publish_base/coordinator/transaction/plan.properties"
state="$publish_base/coordinator/transaction/state.properties"
cp "$plan" "$plan.accepted"
cp "$state" "$state.accepted"
perl -pi -e \
  "s#^kalxas_target=.*#kalxas_target=$publish_base/kalxas/attacker-target#" \
  "$plan"
plan_sha=$(shasum -a 256 "$plan" | awk '{print $1}')
perl -pi -e "s/^plan_sha256=.*/plan_sha256=$plan_sha/" "$state"
expect_failure "coherent archive path edit" \
  "explicit Kalxas target differs from prepared authority" \
  runner_publish "$publish_fixture" "$publish_sha" "$publish_base"
[[ ! -e "$publish_base/kalxas/attacker-target" ]] \
  || fail "coherent archive edit redirected publication"
mv "$plan.accepted" "$plan"
mv "$state.accepted" "$state"
mkdir "$publish_base/bitgongjakso/cardano-bean"
expect_failure "partial publish collision" "must be absent and not a symlink" \
  runner_publish "$publish_fixture" "$publish_sha" "$publish_base"
[[ ! -e "$publish_base/kalxas/cardano-bean" ]] \
  || fail "publish collision left the Kalxas target"
rmdir "$publish_base/bitgongjakso/cardano-bean"
expect_failure "publish interruption" "injected fixture interruption after Kalxas publish" \
  env BEAN_SPLIT_RUNNER_TEST_INTERRUPT=after-kalxas-publish \
  bash -c '"$@"' _ "$RUNNER" publish-downstream --fixture-mode \
    --source-repository "$publish_fixture" --cut-sha "$publish_sha" \
    --artifact-repository "$publish_base/artifacts" \
    --artifact-tuple "$publish_base/inputs/artifact-tuple.properties" \
    --zw3rk-notice "$publish_base/inputs/zw3rk.NOTICE" \
    --bitgongjakso-notice "$publish_base/inputs/bitgongjakso.NOTICE" \
    --kalxas-notice "$publish_base/inputs/kalxas.NOTICE" \
    --kalxas-target "$publish_base/kalxas/cardano-bean" \
    --bitgongjakso-target "$publish_base/bitgongjakso/cardano-bean" \
    --coordinator-archive "$publish_base/coordinator/transaction" \
    --coordinator-archive-authority \
      "$publish_base/inputs/coordinator-archive-authority.properties" \
    --zw3rk-owner-proof-bundle "$publish_base/inputs/zw3rk-owner-proof" \
    --bitgongjakso-owner-proof-bundle \
      "$publish_base/inputs/bitgongjakso-owner-proof" \
    --kalxas-owner-proof-bundle "$publish_base/inputs/kalxas-owner-proof" \
    --zw3rk-prune-staging "$publish_base/zw3rk-prune-rehearsal" \
    --zw3rk-prune-authority \
      "$publish_base/inputs/zw3rk-prune-authority.properties"
[[ ! -e "$publish_base/kalxas/cardano-bean" \
  && ! -e "$publish_base/bitgongjakso/cardano-bean" ]] \
  || fail "publish interruption left a partial target"
grep -Fxq 'state=PREPARED' "$publish_base/coordinator/transaction/state.properties" \
  || fail "publish interruption did not restore PREPARED state"

signal_fixture=$(prepare_fixture signal)
signal_sha=$(git -C "$signal_fixture" rev-parse HEAD)
signal_base="$TMP/signal/run"
mkdir -p "$signal_base/kalxas" "$signal_base/bitgongjakso" "$signal_base/coordinator"
write_external_inputs "$signal_base" "$signal_sha" "$signal_fixture"
runner_prepare "$signal_fixture" "$signal_sha" "$signal_base"
signal_ready="$signal_base/inputs/publish.ready"
BEAN_SPLIT_RUNNER_TEST_BARRIER=after-kalxas-publish \
BEAN_SPLIT_RUNNER_TEST_BARRIER_READY="$signal_ready" \
  runner_publish "$signal_fixture" "$signal_sha" "$signal_base" \
  >"$signal_base/publish.log" 2>&1 &
signal_pid=$!
for _ in {1..400}; do
  [[ -f "$signal_ready" ]] && break
  sleep 0.05
done
[[ -f "$signal_ready" ]] || fail "real signal barrier was not reached"
signal_runner_pid=$(direct_child_pid "$signal_pid")
[[ -n "$signal_runner_pid" ]] || fail "publish signal runner child was not found"
kill -TERM "$signal_runner_pid"
set +e
wait "$signal_pid"
signal_status=$?
set -e
[[ "$signal_status" == 143 ]] \
  || fail "TERM publish exited $signal_status instead of 143"
[[ ! -e "$signal_base/kalxas/cardano-bean" \
  && ! -e "$signal_base/bitgongjakso/cardano-bean" ]] \
  || fail "TERM left a partial downstream target"
grep -Fxq 'state=PREPARED' "$signal_base/coordinator/transaction/state.properties" \
  || fail "TERM did not restore PREPARED"

recovery_fixture=$(prepare_fixture recovery)
recovery_sha=$(git -C "$recovery_fixture" rev-parse HEAD)
recovery_base="$TMP/recovery/run"
mkdir -p "$recovery_base/kalxas" "$recovery_base/bitgongjakso" \
  "$recovery_base/coordinator"
write_external_inputs "$recovery_base" "$recovery_sha" "$recovery_fixture"
runner_prepare "$recovery_fixture" "$recovery_sha" "$recovery_base"
recovery_ready="$recovery_base/inputs/publish.ready"
BEAN_SPLIT_RUNNER_TEST_BARRIER=after-kalxas-publish \
BEAN_SPLIT_RUNNER_TEST_BARRIER_READY="$recovery_ready" \
  runner_publish "$recovery_fixture" "$recovery_sha" "$recovery_base" \
  >"$recovery_base/publish.log" 2>&1 &
recovery_pid=$!
for _ in {1..400}; do
  [[ -f "$recovery_ready" ]] && break
  sleep 0.05
done
[[ -f "$recovery_ready" ]] || fail "replacement recovery barrier was not reached"
mv "$recovery_base/kalxas/cardano-bean" \
  "$recovery_base/kalxas/cardano-bean.original"
mkdir "$recovery_base/kalxas/cardano-bean"
printf 'unexpected replacement\n' >"$recovery_base/kalxas/cardano-bean/PRESERVE"
recovery_runner_pid=$(direct_child_pid "$recovery_pid")
[[ -n "$recovery_runner_pid" ]] \
  || fail "publish recovery runner child was not found"
kill -KILL "$recovery_runner_pid"
set +e
wait "$recovery_pid" 2>/dev/null
set -e
expect_failure "replacement target recovery" \
  "unexpected replacement Kalxas target; preserved in place" \
  runner_publish "$recovery_fixture" "$recovery_sha" "$recovery_base"
[[ $(<"$recovery_base/kalxas/cardano-bean/PRESERVE") == \
  "unexpected replacement" ]] || fail "recovery moved an unexpected replacement"
grep -Fxq 'state=PUBLISHING' \
  "$recovery_base/coordinator/transaction/state.properties" \
  || fail "unsafe replacement recovery claimed PREPARED"
mv "$recovery_base/kalxas/cardano-bean" \
  "$recovery_base/kalxas/cardano-bean.replacement-preserved"
mv "$recovery_base/kalxas/cardano-bean.original" \
  "$recovery_base/kalxas/cardano-bean"
expect_failure "exact recovery stop" \
  "recovered interrupted publication to PREPARED; rerun after inspection" \
  runner_publish "$recovery_fixture" "$recovery_sha" "$recovery_base"
[[ ! -e "$recovery_base/kalxas/cardano-bean" ]] \
  || fail "exact recovery did not move the accepted target back to staging"
grep -Fxq 'state=PREPARED' \
  "$recovery_base/coordinator/transaction/state.properties" \
  || fail "exact recovery did not restore PREPARED"

printf 'PASS: fail-closed two-phase local split runner\n'
