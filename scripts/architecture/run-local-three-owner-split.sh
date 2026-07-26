#!/usr/bin/env bash
# Prepare and promote the authorized local three-owner split without pruning the zw3rk source tree.
set -euo pipefail

COMMAND=${1-}
[[ -n "$COMMAND" ]] && shift
PREPARE_STAGE=
PREPARE_CLEANUP=0
PUBLISH_ARCHIVE=
PUBLISH_KALXAS_TARGET=
PUBLISH_BITGONG_TARGET=
PUBLISH_KALXAS_STAGE=
PUBLISH_BITGONG_STAGE=
PUBLISH_KALXAS_MOVED=0
PUBLISH_BITGONG_MOVED=0
PUBLISH_SUCCESS=0
ZW3RK_ARCHIVE_STAGE=
ZW3RK_PRUNE_TARGET=
ZW3RK_STAGE_MOVED=0
ZW3RK_STAGE_SUCCESS=0

usage() {
  cat <<'EOF'
usage:
  run-local-three-owner-split.sh prepare [--fixture-mode]
    --source-repository ABSENTLY_CLEAN_GIT_DIR --cut-sha FULL_SHA
    --artifact-repository ABSOLUTE_DIR --artifact-tuple ABSOLUTE_FILE
    --zw3rk-notice ABSOLUTE_FILE --bitgongjakso-notice ABSOLUTE_FILE
    --kalxas-notice ABSOLUTE_FILE
    --kalxas-target ABSENT_ABSOLUTE_PATH
    --bitgongjakso-target ABSENT_ABSOLUTE_PATH
    --coordinator-archive ABSENT_ABSOLUTE_PATH
    --zw3rk-prune-staging ABSENT_ABSOLUTE_PATH
    --zw3rk-prune-authority ABSOLUTE_FILE

  run-local-three-owner-split.sh publish-downstream
    --coordinator-archive ABSOLUTE_PATH

  run-local-three-owner-split.sh stage-zw3rk-prune
    --coordinator-archive ABSOLUTE_PATH
    --downstream-validation ABSOLUTE_FILE

prepare creates one private coordinator archive and no final owner path. publish-downstream promotes
Kalxas then Bitgongjakso with catchable-failure rollback. stage-zw3rk-prune accepts an external
downstream-validation record and publishes only an zw3rk prune REHEARSAL. It never edits or prunes
the source repository, creates remotes, pushes, deploys, publishes artifacts, or moves credentials.

Cross-directory promotion cannot be one filesystem transaction. The durable state machine and
restart recovery make ordinary, TERM/INT, and injected failures rollback-safe; SIGKILL or power
loss can require rerunning publish-downstream to recover a PUBLISHING journal.
EOF
}

fail() {
  printf 'local split runner: %s\n' "$*" >&2
  exit 1
}

cleanup_prepare_global() {
  if [[ "$PREPARE_CLEANUP" == 1 && -n "$PREPARE_STAGE" ]]; then
    rm -rf "$PREPARE_STAGE"
  fi
}

rollback_publish_global() {
  if [[ "$PUBLISH_SUCCESS" == 0 && -n "$PUBLISH_ARCHIVE" ]]; then
    if [[ "$PUBLISH_BITGONG_MOVED" == 1 \
      && -d "$PUBLISH_BITGONG_TARGET" \
      && ! -e "$PUBLISH_BITGONG_STAGE" ]]; then
      mv "$PUBLISH_BITGONG_TARGET" "$PUBLISH_BITGONG_STAGE" || true
    fi
    if [[ "$PUBLISH_KALXAS_MOVED" == 1 \
      && -d "$PUBLISH_KALXAS_TARGET" \
      && ! -e "$PUBLISH_KALXAS_STAGE" ]]; then
      mv "$PUBLISH_KALXAS_TARGET" "$PUBLISH_KALXAS_STAGE" || true
    fi
    write_state "$PUBLISH_ARCHIVE" PREPARED || true
  fi
}

rollback_zw3rk_stage_global() {
  if [[ "$ZW3RK_STAGE_SUCCESS" == 0 && "$ZW3RK_STAGE_MOVED" == 1 \
    && -d "$ZW3RK_PRUNE_TARGET" && ! -e "$ZW3RK_ARCHIVE_STAGE" ]]; then
    mv "$ZW3RK_PRUNE_TARGET" "$ZW3RK_ARCHIVE_STAGE" || true
  fi
  if [[ "$ZW3RK_STAGE_SUCCESS" == 0 && -n "$PUBLISH_ARCHIVE" ]]; then
    rm -f "$PUBLISH_ARCHIVE/evidence/downstream-validation.properties" \
      "$PUBLISH_ARCHIVE/evidence/downstream-validation.sha256"
    write_state "$PUBLISH_ARCHIVE" DOWNSTREAM_PUBLISHED || true
  fi
}

sha256_file() {
  shasum -a 256 "$1" | awk '{print $1}'
}

require_regular_file() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label must be an absolute path"
  [[ ! -L "$path" ]] || fail "$label must not be a symlink"
  [[ -f "$path" ]] || fail "$label must be a regular file"
  [[ -s "$path" ]] || fail "$label must not be empty"
}

reject_control_path() {
  local path=$1
  local label=$2
  [[ "$path" != *$'\n'* && "$path" != *$'\r'* && "$path" != *$'\t'* ]] \
    || fail "$label contains a control byte"
  [[ "$path" != *"="* ]] || fail "$label contains '=' and cannot be recorded canonically"
}

canonical_existing_dir() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label must be an absolute path"
  reject_control_path "$path" "$label"
  [[ ! -L "$path" ]] || fail "$label must not be a symlink"
  [[ -d "$path" ]] || fail "$label must be an existing directory"
  (cd "$path" && pwd -P)
}

canonical_file() {
  local path=$1
  local label=$2
  require_regular_file "$path" "$label"
  reject_control_path "$path" "$label"
  local parent
  parent=$(cd "$(dirname "$path")" && pwd -P)
  printf '%s/%s\n' "$parent" "$(basename "$path")"
}

canonical_absent_path() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label must be an absolute path"
  reject_control_path "$path" "$label"
  [[ ! -e "$path" && ! -L "$path" ]] \
    || fail "$label must be absent and not a symlink: $path"
  local parent basename
  parent=$(cd "$(dirname "$path")" && pwd -P) \
    || fail "$label parent must exist"
  basename=$(basename "$path")
  [[ "$basename" != "." && "$basename" != ".." && -n "$basename" ]] \
    || fail "$label has an invalid basename"
  printf '%s/%s\n' "$parent" "$basename"
}

path_contains() {
  local outer=$1
  local inner=$2
  [[ "$inner" == "$outer" || "$inner" == "$outer/"* ]]
}

assert_outside_source() {
  local source=$1
  local path=$2
  local label=$3
  if path_contains "$source" "$path" || path_contains "$path" "$source"; then
    fail "$label must not contain or be inside the source repository"
  fi
}

assert_distinct_paths() {
  local first second
  while (($#)); do
    first=$1
    shift
    for second in "$@"; do
      if path_contains "$first" "$second" || path_contains "$second" "$first"; then
        fail "split output paths collide: $first / $second"
      fi
    done
  done
}

property() {
  local file=$1
  local key=$2
  local count value
  count=$(awk -F= -v key="$key" '$1 == key { count++ } END { print count + 0 }' "$file")
  [[ "$count" == 1 ]] || fail "$file must contain exactly one '$key' property"
  value=$(awk -F= -v key="$key" '$1 == key { sub(/^[^=]*=/, ""); print }' "$file")
  [[ "$value" != *$'\n'* && "$value" != *$'\r'* && "$value" != *$'\t'* ]] \
    || fail "$file property '$key' contains a control byte"
  printf '%s\n' "$value"
}

write_state() {
  local archive=$1
  local state=$2
  local temporary="$archive/.state.properties.tmp.$$"
  [[ -f "$archive/plan.properties" ]] || fail "cannot write state without a plan"
  (
    umask 077
    printf 'state=%s\n' "$state"
    printf 'plan_sha256=%s\n' "$(sha256_file "$archive/plan.properties")"
  ) >"$temporary"
  mv "$temporary" "$archive/state.properties"
}

device_id() {
  if stat -f '%d' "$1" >/dev/null 2>&1; then
    stat -f '%d' "$1"
  else
    stat -c '%d' "$1"
  fi
}

assert_same_device() {
  local reference=$1
  shift
  local expected actual path
  expected=$(device_id "$reference")
  for path in "$@"; do
    actual=$(device_id "$path")
    [[ "$actual" == "$expected" ]] \
      || fail "cross-filesystem promotion is forbidden: $reference / $path"
  done
}

artifact_tree_sha256() {
  local repository=$1
  if find "$repository" -type l -print -quit | grep -q .; then
    fail "artifact repository must not contain symlinks"
  fi
  (
    cd "$repository"
    find . -type f -print0 \
      | LC_ALL=C sort -z \
      | xargs -0 shasum -a 256
  ) | shasum -a 256 | awk '{print $1}'
}

check_artifact_tuple() {
  local tuple=$1
  local repository=$2
  local cut_sha=$3
  local format tuple_cut version ledger_sha tree_sha actual
  format=$(property "$tuple" format)
  tuple_cut=$(property "$tuple" cut_sha)
  version=$(property "$tuple" version)
  ledger_sha=$(property "$tuple" ledger_sha256)
  tree_sha=$(property "$tuple" repository_tree_sha256)
  [[ "$format" == bean-local-split-artifact-tuple-v1 ]] \
    || fail "artifact tuple has the wrong format"
  [[ "$tuple_cut" == "$cut_sha" ]] || fail "artifact tuple CUT_SHA mismatch"
  [[ "$version" == "0.1.0-cut.${cut_sha:0:12}" ]] \
    || fail "artifact tuple version mismatch"
  [[ "$ledger_sha" =~ ^[0-9a-f]{64}$ && "$tree_sha" =~ ^[0-9a-f]{64}$ ]] \
    || fail "artifact tuple contains a malformed SHA-256"
  [[ -f "$repository/.bean-evidence/sha256sums.tsv" ]] \
    || fail "artifact repository lacks .bean-evidence/sha256sums.tsv"
  actual=$(sha256_file "$repository/.bean-evidence/sha256sums.tsv")
  [[ "$actual" == "$ledger_sha" ]] || fail "artifact tuple ledger SHA-256 mismatch"
  actual=$(artifact_tree_sha256 "$repository")
  [[ "$actual" == "$tree_sha" ]] || fail "artifact tuple repository tree SHA-256 mismatch"
}

check_source_identity() {
  local source=$1
  local cut_sha=$2
  local head status
  head=$(git -C "$source" rev-parse --verify "HEAD^{commit}")
  [[ "$head" == "$cut_sha" ]] || fail "source HEAD does not equal CUT_SHA"
  status=$(git -C "$source" status --porcelain=v1 --untracked-files=all)
  [[ -z "$status" ]] || fail "source repository is not clean at CUT_SHA"
}

check_no_active_forge_or_gradle() {
  local line pid command
  while IFS= read -r line; do
    pid=${line%% *}
    command=${line#* }
    [[ "$pid" == "$$" || "$pid" == "$PPID" ]] && continue
    if [[ "$command" == *"scripts/regen-forge-pdfs.sh"* \
      || "$command" == *"org.gradle.launcher.daemon.bootstrap.GradleDaemon"* ]]; then
      fail "active forge/Gradle process blocks split validation (pid=$pid)"
    fi
  done < <(ps -axo pid=,command= | sed -E 's/^[[:space:]]+//')
}

check_exact_tools() {
  [[ $(git --version) == "git version 2.54.0" ]] \
    || fail "git version must be exactly 2.54.0 from the pinned development shell"
  command -v git-filter-repo >/dev/null 2>&1 \
    || fail "git-filter-repo is required"
  [[ $(git-filter-repo --version) == a40bce548d2c ]] \
    || fail "git-filter-repo must be the pinned 2.47.0 implementation"
  command -v gitleaks >/dev/null 2>&1 || fail "gitleaks is required"
  [[ $(gitleaks version) == 8.30.1 ]] \
    || fail "gitleaks must be exactly 8.30.1"
  [[ $(perl -e 'print $^V') == v5.34.1 ]] \
    || fail "Perl must be exactly v5.34.1 from the pinned development shell"
}

run_committed_gates() {
  local checkout=$1
  local cut_sha=$2
  local artifact_repository=$3
  local path
  for path in \
    scripts/check-three-owner-extraction-manifests.sh \
    scripts/check-shared-path-placement.sh \
    scripts/check-repository-boundary-contracts.sh \
    scripts/check-bean-supported-api.sh \
    scripts/check-local-artifact-publication.sh \
    scripts/check-owner-root-templates.sh \
    scripts/architecture/check-cut-history-maps.sh \
    scripts/verify-local-artifact-repository.sh; do
    [[ -f "$checkout/$path" && ! -L "$checkout/$path" ]] \
      || fail "committed gate is absent, non-regular, or a symlink: $path"
  done
  bash "$checkout/scripts/check-three-owner-extraction-manifests.sh" \
    --require-final "$checkout"
  bash "$checkout/scripts/check-shared-path-placement.sh" \
    --require-cut-ready "$checkout"
  bash "$checkout/scripts/check-repository-boundary-contracts.sh" \
    --require-source-ready "$checkout"
  bash "$checkout/scripts/check-bean-supported-api.sh" \
    --require-remediated "$checkout"
  bash "$checkout/scripts/check-local-artifact-publication.sh" "$checkout"
  bash "$checkout/scripts/check-owner-root-templates.sh" "$checkout"
  bash "$checkout/scripts/architecture/check-cut-history-maps.sh" \
    --repository "$checkout"
  bash "$checkout/scripts/verify-local-artifact-repository.sh" \
    --source-sha "$cut_sha" "$artifact_repository"
}

copy_legal_inputs() {
  local repository=$1
  local source=$2
  local notice=$3
  [[ ! -e "$repository/LICENSE" && ! -L "$repository/LICENSE" ]] \
    || fail "materialized owner root unexpectedly contains LICENSE"
  [[ ! -e "$repository/NOTICE" && ! -L "$repository/NOTICE" ]] \
    || fail "materialized owner root unexpectedly contains NOTICE"
  mkdir -p "$repository/config"
  [[ ! -e "$repository/config/license-header.txt" \
    && ! -L "$repository/config/license-header.txt" ]] \
    || fail "materialized owner root unexpectedly contains config/license-header.txt"
  cp "$source/LICENSE" "$repository/LICENSE"
  cp "$notice" "$repository/NOTICE"
  cp "$source/config/license-header.txt" "$repository/config/license-header.txt"
  chmod 0644 "$repository/LICENSE" "$repository/NOTICE" \
    "$repository/config/license-header.txt"
}

commit_assembled_root() {
  local repository=$1
  local cut_sha=$2
  local owner=$3
  local source=$4
  if [[ ! -d "$repository/.git" ]]; then
    git -C "$repository" init -q
    git -C "$repository" checkout -qb master
  fi
  git -C "$repository" add -A
  local date
  date=$(git -C "$source" show -s --format=%cI "$cut_sha")
  GIT_AUTHOR_NAME="Cardano Bean Split Coordinator" \
  GIT_AUTHOR_EMAIL="split-coordinator@example.invalid" \
  GIT_AUTHOR_DATE="$date" \
  GIT_COMMITTER_NAME="Cardano Bean Split Coordinator" \
  GIT_COMMITTER_EMAIL="split-coordinator@example.invalid" \
  GIT_COMMITTER_DATE="$date" \
    git -C "$repository" -c commit.gpgsign=false \
      commit -qm "cut: assemble $owner legal root at $cut_sha"
}

verify_materialized_repository() {
  local repository=$1
  local owner=$2
  local artifact_repository=$3
  local version=$4
  local fixture_mode=$5
  [[ -f "$repository/LICENSE" && -f "$repository/NOTICE" \
    && -f "$repository/config/license-header.txt" ]] \
    || fail "$owner materialization lacks assembled legal inputs"
  [[ -z $(git -C "$repository" status --porcelain=v1 --untracked-files=all) ]] \
    || fail "$owner materialized repository is dirty"
  [[ -z $(git -C "$repository" remote) ]] \
    || fail "$owner materialized repository retained a remote"
  if [[ "$fixture_mode" == 0 ]]; then
    gitleaks git --no-banner --redact "$repository" >/dev/null
  fi
  make -C "$repository" policy-check >/dev/null
  ZW3RK_ARTIFACT_REPOSITORY_URI="file://$artifact_repository" \
  ZW3RK_ARTIFACT_VERSION="$version" \
    make -C "$repository" cut-cold-check >/dev/null
}

write_final_tree_evidence() {
  local checkout=$1
  local repository=$2
  local evidence=$3
  local owner=$4
  local output="$evidence/final-tree.tsv"
  perl "$checkout/scripts/architecture/cut-materializer.pl" git-tree-ledger \
    --repository "$repository" --commit HEAD --output "$output"
  local tree_sha head
  tree_sha=$(sha256_file "$output")
  head=$(git -C "$repository" rev-parse HEAD)
  {
    printf 'format=bean-local-split-owner-final-v1\n'
    printf 'owner=%s\n' "$owner"
    printf 'head=%s\n' "$head"
    printf 'tree_sha256=%s\n' "$tree_sha"
  } >"$evidence/final.properties"
}

fixture_interrupt() {
  local fixture_mode=$1
  local point=$2
  if [[ "$fixture_mode" == 1 \
    && "${BEAN_SPLIT_RUNNER_TEST_INTERRUPT:-}" == "$point" ]]; then
    case "$point" in
      after-kalxas)
        fail "injected fixture interruption after Kalxas staging"
        ;;
      after-kalxas-publish)
        fail "injected fixture interruption after Kalxas publish"
        ;;
      after-zw3rk-stage)
        fail "injected fixture interruption after zw3rk rehearsal promotion"
        ;;
    esac
  fi
}

prepare_split() {
  local fixture_mode=0 source='' cut_sha='' artifact_repository='' artifact_tuple=''
  local zw3rk_notice='' bitgong_notice='' kalxas_notice=''
  local kalxas_target='' bitgong_target='' archive='' zw3rk_prune=''
  local prune_authority=''
  while (($#)); do
    case "$1" in
      --fixture-mode) fixture_mode=1 ;;
      --source-repository) shift; source=${1-} ;;
      --cut-sha) shift; cut_sha=${1-} ;;
      --artifact-repository) shift; artifact_repository=${1-} ;;
      --artifact-tuple) shift; artifact_tuple=${1-} ;;
      --zw3rk-notice) shift; zw3rk_notice=${1-} ;;
      --bitgongjakso-notice) shift; bitgong_notice=${1-} ;;
      --kalxas-notice) shift; kalxas_notice=${1-} ;;
      --kalxas-target) shift; kalxas_target=${1-} ;;
      --bitgongjakso-target) shift; bitgong_target=${1-} ;;
      --coordinator-archive) shift; archive=${1-} ;;
      --zw3rk-prune-staging) shift; zw3rk_prune=${1-} ;;
      --zw3rk-prune-authority) shift; prune_authority=${1-} ;;
      -h|--help) usage; exit 0 ;;
      *) fail "unknown prepare argument: $1" ;;
    esac
    shift
  done
  local binding
  for binding in source cut_sha artifact_repository artifact_tuple zw3rk_notice \
    bitgong_notice kalxas_notice kalxas_target bitgong_target archive \
    zw3rk_prune prune_authority; do
    [[ -n "${!binding}" ]] || fail "prepare is missing --${binding//_/-}"
  done
  [[ "$cut_sha" =~ ^[0-9a-f]{40}$ ]] \
    || fail "CUT_SHA must be a full lowercase 40-hex commit"

  source=$(canonical_existing_dir "$source" "source repository")
  artifact_repository=$(
    canonical_existing_dir "$artifact_repository" "artifact repository"
  )
  artifact_tuple=$(canonical_file "$artifact_tuple" "artifact tuple")
  zw3rk_notice=$(canonical_file "$zw3rk_notice" "zw3rk NOTICE")
  bitgong_notice=$(canonical_file "$bitgong_notice" "Bitgongjakso NOTICE")
  kalxas_notice=$(canonical_file "$kalxas_notice" "Kalxas NOTICE")
  prune_authority=$(canonical_file "$prune_authority" "zw3rk prune authority")
  kalxas_target=$(canonical_absent_path "$kalxas_target" "Kalxas target")
  bitgong_target=$(canonical_absent_path "$bitgong_target" "Bitgongjakso target")
  archive=$(canonical_absent_path "$archive" "coordinator archive")
  zw3rk_prune=$(canonical_absent_path "$zw3rk_prune" "zw3rk prune staging")
  assert_distinct_paths "$kalxas_target" "$bitgong_target" "$archive" "$zw3rk_prune"
  assert_distinct_paths \
    "$artifact_repository" "$kalxas_target" "$bitgong_target" "$archive" "$zw3rk_prune"
  local output
  for output in "$artifact_repository" "$kalxas_target" "$bitgong_target" \
    "$archive" "$zw3rk_prune"; do
    assert_outside_source "$source" "$output" "split output"
  done
  [[ ! -L "$source/LICENSE" && -f "$source/LICENSE" ]] \
    || fail "source LICENSE is absent or a symlink"
  [[ ! -L "$source/config/license-header.txt" \
    && -f "$source/config/license-header.txt" ]] \
    || fail "source license header is absent or a symlink"
  check_source_identity "$source" "$cut_sha"
  check_artifact_tuple "$artifact_tuple" "$artifact_repository" "$cut_sha"
  if [[ "$fixture_mode" == 1 ]]; then
    [[ -f "$source/.bean-split-runner-fixture" \
      && ! -L "$source/.bean-split-runner-fixture" \
      && $(<"$source/.bean-split-runner-fixture") == \
        bean-local-three-owner-split-fixture-v1 ]] \
      || fail "--fixture-mode requires the committed split-runner fixture marker"
    local fixture_root
    fixture_root=$(dirname "$source")
    for output in "$artifact_repository" "$kalxas_target" "$bitgong_target" \
      "$archive" "$zw3rk_prune"; do
      path_contains "$fixture_root" "$output" \
        || fail "--fixture-mode output escapes the fixture sandbox: $output"
    done
  fi
  [[ $(property "$prune_authority" format) == \
    bean-zw3rk-prune-rehearsal-authority-v1 ]] \
    || fail "zw3rk prune authority has the wrong format"
  [[ $(property "$prune_authority" cut_sha) == "$cut_sha" ]] \
    || fail "zw3rk prune authority CUT_SHA mismatch"
  [[ $(property "$prune_authority" scope) == ZW3RK_PRUNE_REHEARSAL_ONLY ]] \
    || fail "zw3rk prune authority must be rehearsal-only"
  local authority_source
  authority_source=$(
    canonical_existing_dir "$(property "$prune_authority" source_repository)" \
      "zw3rk prune authority source repository"
  )
  [[ "$authority_source" == "$source" ]] \
    || fail "zw3rk prune authority source repository mismatch"

  if [[ "$fixture_mode" == 0 ]]; then
    check_no_active_forge_or_gradle
    check_exact_tools
  fi

  local archive_parent archive_name stage
  archive_parent=$(dirname "$archive")
  archive_name=$(basename "$archive")
  umask 077
  stage=$(mktemp -d "$archive_parent/.$archive_name.staging.XXXXXX")
  PREPARE_STAGE=$stage
  PREPARE_CLEANUP=1
  trap cleanup_prepare_global EXIT INT TERM HUP
  mkdir -p "$stage/private" "$stage/staged" "$stage/evidence"
  local checkout="$stage/private/source"
  git clone --quiet --shared --no-checkout "$source" "$checkout"
  git -C "$checkout" checkout --quiet --detach "$cut_sha"
  check_source_identity "$checkout" "$cut_sha"
  run_committed_gates "$checkout" "$cut_sha" "$artifact_repository"

  local kalxas="$stage/staged/kalxas"
  local bitgong="$stage/staged/bitgongjakso"
  local zw3rk="$stage/staged/zw3rk-prune-rehearsal"
  local materializer_path
  for materializer_path in \
    scripts/architecture/cut-materializer.pl \
    scripts/architecture/resolve-three-owner-cut.sh \
    scripts/architecture/materialize-three-owner-rehearsal.sh \
    scripts/architecture/materialize-kalxas-rehearsal.sh \
    scripts/architecture/materialize-bitgongjakso-rehearsal.sh \
    scripts/architecture/materialize-zw3rk-rehearsal.sh \
    scripts/architecture/filter-three-owner-history.sh \
    scripts/architecture/generate-cut-history-map.sh \
    scripts/architecture/filter-kalxas-history.sh \
    scripts/architecture/filter-bitgongjakso-history.sh; do
    if [[ "$fixture_mode" == 1 \
      && ( "$materializer_path" == *"/filter-"* \
        || "$materializer_path" == *"/generate-cut-history-map.sh" ) ]]; then
      continue
    fi
    [[ -f "$checkout/$materializer_path" && ! -L "$checkout/$materializer_path" ]] \
      || fail "committed materializer is absent, non-regular, or a symlink: $materializer_path"
  done
  if [[ "$fixture_mode" == 1 ]]; then
    bash "$checkout/scripts/architecture/materialize-kalxas-rehearsal.sh" \
      --repository "$checkout" --cut-sha "$cut_sha" \
      --output "$kalxas" --evidence "$stage/evidence/kalxas"
  else
    bash "$checkout/scripts/architecture/filter-kalxas-history.sh" \
      --repository "$checkout" --cut-sha "$cut_sha" \
      --output "$kalxas" --evidence "$stage/evidence/kalxas"
  fi
  fixture_interrupt "$fixture_mode" after-kalxas
  if [[ "$fixture_mode" == 1 ]]; then
    bash "$checkout/scripts/architecture/materialize-bitgongjakso-rehearsal.sh" \
      --repository "$checkout" --cut-sha "$cut_sha" \
      --output "$bitgong" --evidence "$stage/evidence/bitgongjakso"
  else
    bash "$checkout/scripts/architecture/filter-bitgongjakso-history.sh" \
      --repository "$checkout" --cut-sha "$cut_sha" \
      --output "$bitgong" --evidence "$stage/evidence/bitgongjakso"
  fi
  bash "$checkout/scripts/architecture/materialize-zw3rk-rehearsal.sh" \
    --repository "$checkout" --cut-sha "$cut_sha" \
    --output "$zw3rk" --evidence "$stage/evidence/zw3rk"

  copy_legal_inputs "$kalxas" "$checkout" "$kalxas_notice"
  copy_legal_inputs "$bitgong" "$checkout" "$bitgong_notice"
  copy_legal_inputs "$zw3rk" "$checkout" "$zw3rk_notice"
  commit_assembled_root "$kalxas" "$cut_sha" kalxas "$checkout"
  commit_assembled_root "$bitgong" "$cut_sha" bitgongjakso "$checkout"
  commit_assembled_root "$zw3rk" "$cut_sha" zw3rk-prune-rehearsal "$checkout"

  local version="0.1.0-cut.${cut_sha:0:12}"
  verify_materialized_repository \
    "$kalxas" kalxas "$artifact_repository" "$version" "$fixture_mode"
  verify_materialized_repository \
    "$bitgong" bitgongjakso "$artifact_repository" "$version" "$fixture_mode"
  verify_materialized_repository \
    "$zw3rk" zw3rk "$artifact_repository" "$version" "$fixture_mode"
  write_final_tree_evidence \
    "$checkout" "$kalxas" "$stage/evidence/kalxas" kalxas
  write_final_tree_evidence \
    "$checkout" "$bitgong" "$stage/evidence/bitgongjakso" bitgongjakso
  write_final_tree_evidence \
    "$checkout" "$zw3rk" "$stage/evidence/zw3rk" zw3rk
  check_artifact_tuple "$artifact_tuple" "$artifact_repository" "$cut_sha"

  local git_version filter_version gitleaks_version perl_version
  git_version=$(git --version | sed 's/^git version //')
  if [[ "$fixture_mode" == 1 ]]; then
    filter_version=FIXTURE_SNAPSHOT_NOT_HISTORY
    gitleaks_version=FIXTURE_STATIC_NO_SCAN
  else
    filter_version=2.47.0
    gitleaks_version=8.30.1
  fi
  perl_version=$(perl -e 'print $^V')
  {
    printf 'format=bean-local-three-owner-split-plan-v1\n'
    printf 'fixture_mode=%s\n' "$fixture_mode"
    printf 'cut_sha=%s\n' "$cut_sha"
    printf 'source_repository=%s\n' "$source"
    printf 'artifact_repository=%s\n' "$artifact_repository"
    printf 'artifact_tuple=%s\n' "$artifact_tuple"
    printf 'artifact_tuple_sha256=%s\n' "$(sha256_file "$artifact_tuple")"
    printf 'artifact_version=%s\n' "$version"
    printf 'zw3rk_notice=%s\n' "$zw3rk_notice"
    printf 'zw3rk_notice_sha256=%s\n' "$(sha256_file "$zw3rk_notice")"
    printf 'bitgongjakso_notice=%s\n' "$bitgong_notice"
    printf 'bitgongjakso_notice_sha256=%s\n' "$(sha256_file "$bitgong_notice")"
    printf 'kalxas_notice=%s\n' "$kalxas_notice"
    printf 'kalxas_notice_sha256=%s\n' "$(sha256_file "$kalxas_notice")"
    printf 'kalxas_target=%s\n' "$kalxas_target"
    printf 'bitgongjakso_target=%s\n' "$bitgong_target"
    printf 'zw3rk_prune_staging=%s\n' "$zw3rk_prune"
    printf 'zw3rk_prune_authority=%s\n' "$prune_authority"
    printf 'zw3rk_prune_authority_sha256=%s\n' "$(sha256_file "$prune_authority")"
    printf 'kalxas_head=%s\n' "$(git -C "$kalxas" rev-parse HEAD)"
    printf 'bitgongjakso_head=%s\n' "$(git -C "$bitgong" rev-parse HEAD)"
    printf 'zw3rk_rehearsal_head=%s\n' "$(git -C "$zw3rk" rev-parse HEAD)"
    printf 'git=%s\n' "$git_version"
    printf 'git_filter_repo=%s\n' "$filter_version"
    printf 'gitleaks=%s\n' "$gitleaks_version"
    printf 'perl=%s\n' "$perl_version"
  } >"$stage/plan.properties"
  rm -rf "$stage/private"
  write_state "$stage" PREPARED
  chmod 0700 "$stage"
  mv "$stage" "$archive"
  PREPARE_CLEANUP=0
  PREPARE_STAGE=
  trap - EXIT INT TERM HUP
  printf 'PASS prepared local split transaction at CUT_SHA %s\n' "$cut_sha"
  printf 'NEXT publish-downstream --coordinator-archive %s\n' "$archive"
}

validate_archive() {
  local archive=$1
  archive=$(canonical_existing_dir "$archive" "coordinator archive")
  [[ -f "$archive/plan.properties" && -f "$archive/state.properties" ]] \
    || fail "coordinator archive lacks plan/state"
  [[ $(property "$archive/plan.properties" format) == \
    bean-local-three-owner-split-plan-v1 ]] \
    || fail "coordinator archive plan has the wrong format"
  [[ $(property "$archive/state.properties" plan_sha256) == \
    "$(sha256_file "$archive/plan.properties")" ]] \
    || fail "coordinator archive plan/state integrity mismatch"
  printf '%s\n' "$archive"
}

recover_interrupted_publish() {
  local archive=$1
  local kalxas_target=$2
  local bitgong_target=$3
  local kalxas_stage="$archive/staged/kalxas"
  local bitgong_stage="$archive/staged/bitgongjakso"
  local recovered=0
  if [[ -d "$bitgong_target" && ! -e "$bitgong_stage" ]]; then
    mv "$bitgong_target" "$bitgong_stage"
    recovered=1
  fi
  if [[ -d "$kalxas_target" && ! -e "$kalxas_stage" ]]; then
    mv "$kalxas_target" "$kalxas_stage"
    recovered=1
  fi
  [[ -d "$kalxas_stage" && -d "$bitgong_stage" ]] \
    || fail "PUBLISHING journal cannot be recovered automatically"
  write_state "$archive" PREPARED
  [[ "$recovered" == 1 ]] \
    || fail "PUBLISHING journal had no recognizable promoted owner path"
}

publish_downstream() {
  local archive=''
  while (($#)); do
    case "$1" in
      --coordinator-archive) shift; archive=${1-} ;;
      -h|--help) usage; exit 0 ;;
      *) fail "unknown publish-downstream argument: $1" ;;
    esac
    shift
  done
  [[ -n "$archive" ]] || fail "publish-downstream is missing --coordinator-archive"
  archive=$(validate_archive "$archive")
  local plan="$archive/plan.properties"
  local fixture_mode source cut_sha artifact_repository version
  local kalxas_target bitgong_target state
  fixture_mode=$(property "$plan" fixture_mode)
  source=$(property "$plan" source_repository)
  cut_sha=$(property "$plan" cut_sha)
  artifact_repository=$(property "$plan" artifact_repository)
  version=$(property "$plan" artifact_version)
  kalxas_target=$(property "$plan" kalxas_target)
  bitgong_target=$(property "$plan" bitgongjakso_target)
  state=$(property "$archive/state.properties" state)
  if [[ "$state" == PUBLISHING ]]; then
    recover_interrupted_publish "$archive" "$kalxas_target" "$bitgong_target"
    fail "recovered interrupted publication to PREPARED; rerun after inspection"
  fi
  [[ "$state" == PREPARED ]] \
    || fail "publish-downstream requires PREPARED state, found $state"
  check_source_identity "$source" "$cut_sha"
  [[ $(sha256_file "$(property "$plan" artifact_tuple)") == \
    "$(property "$plan" artifact_tuple_sha256)" ]] \
    || fail "artifact tuple changed after prepare"
  check_artifact_tuple \
    "$(property "$plan" artifact_tuple)" "$artifact_repository" "$cut_sha"
  kalxas_target=$(canonical_absent_path "$kalxas_target" "Kalxas target")
  bitgong_target=$(canonical_absent_path "$bitgong_target" "Bitgongjakso target")
  local kalxas_stage="$archive/staged/kalxas"
  local bitgong_stage="$archive/staged/bitgongjakso"
  [[ -d "$kalxas_stage" && -d "$bitgong_stage" ]] \
    || fail "prepared downstream stages are absent"
  [[ $(git -C "$kalxas_stage" rev-parse HEAD) == "$(property "$plan" kalxas_head)" ]] \
    || fail "prepared Kalxas head differs from the bound plan"
  [[ $(git -C "$bitgong_stage" rev-parse HEAD) == \
    "$(property "$plan" bitgongjakso_head)" ]] \
    || fail "prepared Bitgongjakso head differs from the bound plan"
  assert_same_device "$archive" \
    "$(dirname "$kalxas_target")" "$(dirname "$bitgong_target")"
  write_state "$archive" PUBLISHING
  PUBLISH_ARCHIVE=$archive
  PUBLISH_KALXAS_TARGET=$kalxas_target
  PUBLISH_BITGONG_TARGET=$bitgong_target
  PUBLISH_KALXAS_STAGE=$kalxas_stage
  PUBLISH_BITGONG_STAGE=$bitgong_stage
  PUBLISH_KALXAS_MOVED=0
  PUBLISH_BITGONG_MOVED=0
  PUBLISH_SUCCESS=0
  trap rollback_publish_global EXIT INT TERM HUP
  mv "$kalxas_stage" "$kalxas_target"
  PUBLISH_KALXAS_MOVED=1
  fixture_interrupt "$fixture_mode" after-kalxas-publish
  mv "$bitgong_stage" "$bitgong_target"
  PUBLISH_BITGONG_MOVED=1
  verify_materialized_repository \
    "$kalxas_target" kalxas "$artifact_repository" "$version" "$fixture_mode"
  verify_materialized_repository \
    "$bitgong_target" bitgongjakso "$artifact_repository" "$version" "$fixture_mode"
  write_state "$archive" DOWNSTREAM_PUBLISHED
  PUBLISH_SUCCESS=1
  trap - EXIT INT TERM HUP
  printf 'PASS published Kalxas and Bitgongjakso local repositories\n'
  printf 'STOP external owners must validate before stage-zw3rk-prune\n'
}

stage_zw3rk_prune() {
  local archive='' validation=''
  while (($#)); do
    case "$1" in
      --coordinator-archive) shift; archive=${1-} ;;
      --downstream-validation) shift; validation=${1-} ;;
      -h|--help) usage; exit 0 ;;
      *) fail "unknown stage-zw3rk-prune argument: $1" ;;
    esac
    shift
  done
  [[ -n "$archive" && -n "$validation" ]] \
    || fail "stage-zw3rk-prune requires archive and downstream validation"
  archive=$(validate_archive "$archive")
  validation=$(canonical_file "$validation" "downstream validation")
  local plan="$archive/plan.properties"
  local state cut_sha kalxas_tree bitgong_tree prune_target authority
  state=$(property "$archive/state.properties" state)
  [[ "$state" == DOWNSTREAM_PUBLISHED ]] \
    || fail "stage-zw3rk-prune requires DOWNSTREAM_PUBLISHED state, found $state"
  cut_sha=$(property "$plan" cut_sha)
  [[ $(property "$validation" format) == bean-split-downstream-validation-v1 ]] \
    || fail "downstream validation has the wrong format"
  [[ $(property "$validation" cut_sha) == "$cut_sha" ]] \
    || fail "downstream validation CUT_SHA mismatch"
  [[ $(property "$validation" status) == ACCEPTED ]] \
    || fail "downstream validation is not ACCEPTED"
  kalxas_tree=$(property "$archive/evidence/kalxas/final.properties" tree_sha256)
  bitgong_tree=$(
    property "$archive/evidence/bitgongjakso/final.properties" tree_sha256
  )
  [[ $(property "$validation" kalxas_tree_sha256) == "$kalxas_tree" ]] \
    || fail "downstream validation Kalxas tree mismatch"
  [[ $(property "$validation" bitgongjakso_tree_sha256) == "$bitgong_tree" ]] \
    || fail "downstream validation Bitgongjakso tree mismatch"
  authority=$(property "$plan" zw3rk_prune_authority)
  [[ $(sha256_file "$authority") == \
    "$(property "$plan" zw3rk_prune_authority_sha256)" ]] \
    || fail "zw3rk prune-rehearsal authority changed after prepare"
  prune_target=$(
    canonical_absent_path "$(property "$plan" zw3rk_prune_staging)" \
      "zw3rk prune staging"
  )
  local stage="$archive/staged/zw3rk-prune-rehearsal"
  [[ -d "$stage" ]] || fail "zw3rk prune rehearsal stage is absent"
  [[ $(git -C "$stage" rev-parse HEAD) == \
    "$(property "$plan" zw3rk_rehearsal_head)" ]] \
    || fail "zw3rk rehearsal head differs from the bound plan"
  assert_same_device "$archive" "$(dirname "$prune_target")"
  ZW3RK_ARCHIVE_STAGE=$stage
  ZW3RK_PRUNE_TARGET=$prune_target
  PUBLISH_ARCHIVE=$archive
  ZW3RK_STAGE_MOVED=0
  ZW3RK_STAGE_SUCCESS=0
  trap rollback_zw3rk_stage_global EXIT INT TERM HUP
  mv "$stage" "$prune_target"
  ZW3RK_STAGE_MOVED=1
  fixture_interrupt "$(property "$plan" fixture_mode)" after-zw3rk-stage
  [[ -z $(git -C "$prune_target" status --porcelain=v1 --untracked-files=all) ]] \
    || fail "zw3rk prune rehearsal is dirty after promotion"
  cp "$validation" "$archive/evidence/downstream-validation.properties"
  printf 'downstream_validation_sha256=%s\n' "$(sha256_file "$validation")" \
    >"$archive/evidence/downstream-validation.sha256"
  write_state "$archive" ZW3RK_PRUNE_REHEARSAL_STAGED
  ZW3RK_STAGE_SUCCESS=1
  trap - EXIT INT TERM HUP
  printf 'PASS staged zw3rk prune rehearsal without editing source repository\n'
  printf 'STOP a separate reviewed feature commit must prune zw3rk after validation\n'
}

case "$COMMAND" in
  prepare) prepare_split "$@" ;;
  publish-downstream) publish_downstream "$@" ;;
  stage-zw3rk-prune) stage_zw3rk_prune "$@" ;;
  -h|--help|"") usage; [[ -n "$COMMAND" ]] || exit 2 ;;
  *) fail "unknown command: $COMMAND" ;;
esac
