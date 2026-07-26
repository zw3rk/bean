#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
# shellcheck source=scripts/test/cut-materializer-fixture.sh
source "$ROOT/scripts/test/cut-materializer-fixture.sh"

RUNNER="$ROOT/scripts/architecture/run-local-three-owner-split.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-split-runner-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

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

prepare_fixture() {
  local name=$1
  local fixture="$TMP/$name/source"
  cut_fixture_new_repository "$fixture"
  printf 'Apache License fixture\n' >"$fixture/LICENSE"
  printf 'bean-local-three-owner-split-fixture-v1\n' \
    >"$fixture/.bean-split-runner-fixture"
  mkdir -p "$fixture/config"
  printf 'Copyright fixture\n' >"$fixture/config/license-header.txt"
  for path in \
    scripts/architecture/cut-materializer.pl \
    scripts/architecture/resolve-three-owner-cut.sh \
    scripts/architecture/materialize-three-owner-rehearsal.sh \
    scripts/architecture/materialize-kalxas-rehearsal.sh \
    scripts/architecture/materialize-bitgongjakso-rehearsal.sh \
    scripts/architecture/materialize-zw3rk-rehearsal.sh; do
    mkdir -p "$fixture/$(dirname "$path")"
    cp "$ROOT/$path" "$fixture/$path"
  done

  local owner
  for owner in kalxas bitgongjakso zw3rk; do
    cat >"$fixture/config/architecture/$owner-root-template/Makefile" <<'MAKE'
.PHONY: policy-check cut-cold-check
policy-check:
	@printf 'PASS fixture policy\n'
cut-cold-check:
	@test -n "$$ZW3RK_ARTIFACT_REPOSITORY_URI"
	@test -n "$$ZW3RK_ARTIFACT_VERSION"
	@printf 'PASS fixture cold consumer\n'
MAKE
    printf 'rootProject.name = "fixture"\n' \
      >"$fixture/config/architecture/$owner-root-template/settings.gradle.kts"
  done

  write_gate "$fixture/scripts/check-shared-path-placement.sh" "placement"
  write_gate "$fixture/scripts/check-repository-boundary-contracts.sh" "contracts"
  write_gate "$fixture/scripts/check-bean-supported-api.sh" "api"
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
    --zw3rk-notice "$base/inputs/zw3rk.NOTICE" \
    --bitgongjakso-notice "$base/inputs/bitgongjakso.NOTICE" \
    --kalxas-notice "$base/inputs/kalxas.NOTICE" \
    --kalxas-target "$base/kalxas/cardano-bean" \
    --bitgongjakso-target "$base/bitgongjakso/cardano-bean" \
    --coordinator-archive "$base/coordinator/transaction" \
    --zw3rk-prune-staging "$base/zw3rk-prune-rehearsal" \
    --zw3rk-prune-authority "$base/inputs/zw3rk-prune-authority.properties"
}

[[ -x "$RUNNER" ]] || fail "missing executable runner: $RUNNER"

fixture=$(prepare_fixture positive)
cut_sha=$(git -C "$fixture" rev-parse HEAD)
base="$TMP/positive/run"
mkdir -p "$base/kalxas" "$base/bitgongjakso" "$base/coordinator"
write_external_inputs "$base" "$cut_sha" "$fixture"

runner_prepare "$fixture" "$cut_sha" "$base"
[[ -d "$base/coordinator/transaction" ]] || fail "prepare did not publish coordinator archive"
[[ ! -e "$base/kalxas/cardano-bean" && ! -e "$base/bitgongjakso/cardano-bean" ]] \
  || fail "prepare published final downstream paths"
grep -Fxq 'state=PREPARED' "$base/coordinator/transaction/state.properties" \
  || fail "prepare state is not PREPARED"
[[ $(<"$base/coordinator/transaction/staged/kalxas/NOTICE") == \
  "Kalxas owner-specific notice" ]] || fail "Kalxas NOTICE bytes changed"
[[ $(<"$base/coordinator/transaction/staged/bitgongjakso/NOTICE") == \
  "Bitgongjakso owner-specific notice" ]] || fail "Bitgongjakso NOTICE bytes changed"

"$RUNNER" publish-downstream --coordinator-archive "$base/coordinator/transaction"
[[ -d "$base/kalxas/cardano-bean" && -d "$base/bitgongjakso/cardano-bean" ]] \
  || fail "publish-downstream did not publish both repositories"
grep -Fxq 'state=DOWNSTREAM_PUBLISHED' "$base/coordinator/transaction/state.properties" \
  || fail "publish state is not DOWNSTREAM_PUBLISHED"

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
expect_failure "zw3rk staging interruption" \
  "injected fixture interruption after zw3rk rehearsal promotion" \
  env BEAN_SPLIT_RUNNER_TEST_INTERRUPT=after-zw3rk-stage \
  "$RUNNER" stage-zw3rk-prune \
  --coordinator-archive "$base/coordinator/transaction" \
  --downstream-validation "$base/inputs/downstream-validation.properties"
[[ ! -e "$base/zw3rk-prune-rehearsal" ]] \
  || fail "zw3rk interruption left the rehearsal path"
grep -Fxq 'state=DOWNSTREAM_PUBLISHED' \
  "$base/coordinator/transaction/state.properties" \
  || fail "zw3rk interruption did not restore DOWNSTREAM_PUBLISHED"
"$RUNNER" stage-zw3rk-prune \
  --coordinator-archive "$base/coordinator/transaction" \
  --downstream-validation "$base/inputs/downstream-validation.properties"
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
cp "$publish_base/coordinator/transaction/plan.properties" \
  "$publish_base/coordinator/transaction/plan.properties.saved"
printf 'tampered=1\n' >>"$publish_base/coordinator/transaction/plan.properties"
expect_failure "tampered plan" "coordinator archive plan/state integrity mismatch" \
  "$RUNNER" publish-downstream \
  --coordinator-archive "$publish_base/coordinator/transaction"
mv "$publish_base/coordinator/transaction/plan.properties.saved" \
  "$publish_base/coordinator/transaction/plan.properties"
mkdir "$publish_base/bitgongjakso/cardano-bean"
expect_failure "partial publish collision" "must be absent and not a symlink" \
  "$RUNNER" publish-downstream \
  --coordinator-archive "$publish_base/coordinator/transaction"
[[ ! -e "$publish_base/kalxas/cardano-bean" ]] \
  || fail "publish collision left the Kalxas target"
rmdir "$publish_base/bitgongjakso/cardano-bean"
expect_failure "publish interruption" "injected fixture interruption after Kalxas publish" \
  env BEAN_SPLIT_RUNNER_TEST_INTERRUPT=after-kalxas-publish \
  "$RUNNER" publish-downstream \
  --coordinator-archive "$publish_base/coordinator/transaction"
[[ ! -e "$publish_base/kalxas/cardano-bean" \
  && ! -e "$publish_base/bitgongjakso/cardano-bean" ]] \
  || fail "publish interruption left a partial target"
grep -Fxq 'state=PREPARED' "$publish_base/coordinator/transaction/state.properties" \
  || fail "publish interruption did not restore PREPARED state"

printf 'PASS: fail-closed two-phase local split runner\n'
