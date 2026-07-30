#!/usr/bin/env bash
# Materialize the two downstream owner repositories from one exact, source-closed cut.
set -euo pipefail

usage() {
  cat <<'EOF'
usage: run-local-three-owner-split.sh materialize
       --repository DIR --cut-sha SHA
       --artifact-repository ABSOLUTE_DIR --artifact-tuple ABSOLUTE_FILE
       --kalxas-owner-proof-bundle ABSOLUTE_DIR
       --bitgongjakso-owner-proof-bundle ABSOLUTE_DIR
       --kalxas-output ABSOLUTE_ABSENT_PATH
       --kalxas-evidence ABSOLUTE_ABSENT_PATH
       --bitgongjakso-output ABSOLUTE_ABSENT_PATH
       --bitgongjakso-evidence ABSOLUTE_ABSENT_PATH
       --protected-bitgongjakso-www ABSOLUTE_DIR
       --protected-bitgongjakso-www-head SHA

The source must be clean at CUT_SHA and every output/evidence path must be absent. The command runs
nine strict source-closure gates, including the coordinate contract before shared-path placement,
validates the immutable zw3rk artifact tuple and independently reviewed owner cold-proof bundles,
invokes the committed history filters, installs the exact reviewed locks and verification metadata,
assembles byte-exact legal roots, and runs policy plus empty-cache cold checks. It does not change
the source, create a remote, push, deploy, or prune zw3rk.

Failure handling is intentionally simple: inspect the failure, remove all four explicit
output/evidence paths, and rerun this exact command. No hidden continuation state is written.
EOF
}

fail() {
  printf 'local-three-owner-split: %s\n' "$*" >&2
  exit 1
}

sha256_file() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sha256sum "$1" | awk '{print $1}'
  fi
}

entry_links() {
  if stat -c '%h' "$1" >/dev/null 2>&1; then
    stat -c '%h' "$1"
  else
    stat -f '%l' "$1"
  fi
}

property() {
  local file=$1
  local key=$2
  awk -F= -v key="$key" '
    $1 == key {
      ++count
      value = substr($0, index($0, "=") + 1)
    }
    END {
      if (count != 1) exit 1
      print value
    }
  ' "$file" || fail "$file must contain exactly one $key property"
}

canonical_existing_directory() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label path must be absolute"
  [[ -d "$path" && ! -L "$path" ]] \
    || fail "$label must be an existing non-symlink directory"
  local physical
  physical=$(cd "$path" && pwd -P)
  printf '%s\n' "$physical"
}

canonical_existing_file() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label path must be absolute"
  [[ -f "$path" && ! -L "$path" ]] \
    || fail "$label must be an existing non-symlink regular file"
  local name parent physical
  name=${path##*/}
  parent=${path%/*}
  parent=$(cd "$parent" && pwd -P)
  physical="$parent/$name"
  printf '%s\n' "$physical"
}

canonical_absent_path() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label path must be absolute"
  [[ ! -e "$path" && ! -L "$path" ]] || fail "$label already exists: $path"
  local name parent physical
  name=${path##*/}
  parent=${path%/*}
  [[ -n "$name" && "$name" != . && "$name" != .. ]] \
    || fail "$label has an invalid basename"
  [[ -d "$parent" && ! -L "$parent" ]] \
    || fail "$label parent must be an existing non-symlink directory"
  parent=$(cd "$parent" && pwd -P)
  physical="$parent/$name"
  printf '%s\n' "$physical"
}

assert_outside() {
  local path=$1
  local protected=$2
  local label=$3
  case "$path/" in
    "$protected/"*) fail "$label path is inside the $protected repository" ;;
  esac
}

assert_distinct() {
  local left=$1
  local left_label=$2
  local right=$3
  local right_label=$4
  [[ "$left" != "$right" ]] \
    || fail "$left_label and $right_label paths must be distinct"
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
  [[ -f "$repository/.bean-evidence/sha256sums.tsv" \
    && ! -L "$repository/.bean-evidence/sha256sums.tsv" ]] \
    || fail "artifact repository lacks regular .bean-evidence/sha256sums.tsv"
  actual=$(sha256_file "$repository/.bean-evidence/sha256sums.tsv")
  [[ "$actual" == "$ledger_sha" ]] \
    || fail "artifact tuple ledger SHA-256 mismatch"
  actual=$(artifact_tree_sha256 "$repository")
  [[ "$actual" == "$tree_sha" ]] \
    || fail "artifact tuple repository tree SHA-256 mismatch"
}

check_clean_head() {
  local repository=$1
  local expected_head=$2
  local label=$3
  local head status
  head=$(git -C "$repository" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
    || fail "$label has no readable HEAD"
  [[ "$head" == "$expected_head" ]] || fail "$label HEAD does not equal expected SHA"
  status=$(git -C "$repository" status --porcelain=v1 --untracked-files=all)
  [[ -z "$status" ]] || fail "$label is not clean at CUT_SHA"
}

require_source_tools() {
  local repository=$1
  local path
  for path in \
    scripts/check-three-owner-extraction-manifests.sh \
    scripts/check-owner-coordinate-conversion.sh \
    scripts/check-shared-path-placement.sh \
    scripts/check-repository-boundary-contracts.sh \
    scripts/check-bean-supported-api.sh \
    scripts/check-local-artifact-publication.sh \
    scripts/check-owner-root-templates.sh \
    scripts/architecture/check-cut-history-maps.sh \
    scripts/verify-local-artifact-repository.sh \
    scripts/architecture/verify-owner-cold-proof-bundle.sh \
    scripts/architecture/filter-kalxas-history.sh \
    scripts/architecture/filter-bitgongjakso-history.sh; do
    [[ -f "$repository/$path" && -x "$repository/$path" \
      && ! -L "$repository/$path" ]] \
      || fail "required committed source tool is absent or unsafe: $path"
  done
}

run_source_closure() {
  local repository=$1
  local cut_sha=$2
  local artifact_repository=$3
  "$repository/scripts/check-three-owner-extraction-manifests.sh" \
    --require-final "$repository"
  "$repository/scripts/check-owner-coordinate-conversion.sh" "$repository"
  "$repository/scripts/check-shared-path-placement.sh" \
    --require-cut-ready "$repository"
  "$repository/scripts/check-repository-boundary-contracts.sh" \
    --require-source-ready "$repository"
  "$repository/scripts/check-bean-supported-api.sh" \
    --epoch R12 --require-source-closed "$repository"
  "$repository/scripts/check-local-artifact-publication.sh" "$repository"
  "$repository/scripts/check-owner-root-templates.sh" "$repository"
  "$repository/scripts/architecture/check-cut-history-maps.sh" \
    --repository "$repository"
  "$repository/scripts/verify-local-artifact-repository.sh" \
    --source-sha "$cut_sha" "$artifact_repository"
}

verify_owner_proof_bundle() {
  local source=$1
  local bundle=$2
  local owner=$3
  local cut_sha=$4
  local version=$5
  local result
  result=$(
    "$source/scripts/architecture/verify-owner-cold-proof-bundle.sh" \
      --repository "$source" \
      --bundle "$bundle" \
      --owner "$owner" \
      --cut-sha "$cut_sha" \
      --version "$version"
  )
  [[ "$result" =~ ^bundle_sha256=[0-9a-f]{64}$ ]] \
    || fail "$owner owner proof verifier emitted an invalid result"
  printf '%s\n' "${result#bundle_sha256=}"
}

owner_projects() {
  case "$1" in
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
    *) fail "unsupported downstream owner: $1" ;;
  esac
}

owner_proof_paths() {
  local owner=$1
  local project
  printf '%s\n' buildSrc/gradle.lockfile gradle/verification-metadata.xml
  while IFS= read -r project; do
    printf '%s/gradle.lockfile\n' "$project"
  done < <(owner_projects "$owner")
}

owner_label() {
  case "$1" in
    kalxas) printf 'Kalxas\n' ;;
    bitgongjakso) printf 'Bitgongjakso\n' ;;
    *) fail "unsupported downstream owner: $1" ;;
  esac
}

assert_owner_proof_manifest_unchanged() {
  local bundle=$1
  local owner=$2
  local expected_sha=$3
  local actual_sha
  actual_sha=$(sha256_file "$bundle/manifest.tsv")
  [[ "$actual_sha" == "$expected_sha" ]] \
    || fail "$(owner_label "$owner") owner proof manifest changed after initial verification"
}

owner_proof_payload_sha() {
  local bundle=$1
  local path=$2
  local value
  value=$(
    awk -F $'\t' -v wanted="$path" '
      NR > 5 && $1 == wanted {
        ++count
        sha = $2
      }
      END {
        if (count != 1 || sha !~ /^[0-9a-f]{64}$/) exit 1
        print sha
      }
    ' "$bundle/manifest.tsv"
  ) || fail "owner proof manifest lost exact payload binding for $path"
  printf '%s\n' "$value"
}

assert_safe_proof_destination() {
  local destination=$1
  local owner=$2
  local path=$3
  [[ ! -L "$destination" && (! -e "$destination" || -f "$destination") ]] \
    || fail "$owner materialization has an unsafe owner proof destination: $path"
  if [[ -e "$destination" ]]; then
    [[ $(entry_links "$destination") == 1 ]] \
      || fail "$owner materialization has a hard-linked owner proof destination: $path"
  fi
}

install_owner_proof_bundle() {
  local output=$1
  local bundle=$2
  local owner=$3
  local expected_manifest_sha=$4
  local path destination parent expected_sha actual_sha
  assert_owner_proof_manifest_unchanged \
    "$bundle" "$owner" "$expected_manifest_sha"
  while IFS= read -r path; do
    expected_sha=$(owner_proof_payload_sha "$bundle" "$path")
    [[ -f "$bundle/$path" && ! -L "$bundle/$path" ]] \
      || fail "$owner owner proof payload became unsafe: $path"
    actual_sha=$(sha256_file "$bundle/$path")
    [[ "$actual_sha" == "$expected_sha" ]] \
      || fail "$owner owner proof payload changed after initial verification: $path"
    destination="$output/$path"
    parent=${destination%/*}
    [[ -d "$parent" && ! -L "$parent" ]] \
      || fail "$owner materialization lacks owner proof destination parent: ${path%/*}"
    assert_safe_proof_destination "$destination" "$owner" "$path"
    cp "$bundle/$path" "$destination"
    chmod 0644 "$destination"
    actual_sha=$(sha256_file "$destination")
    [[ "$actual_sha" == "$expected_sha" ]] \
      || fail "$owner materialized owner proof differs after copy: $path"
    git -C "$output" add -- "$path"
  done < <(owner_proof_paths "$owner")
  assert_owner_proof_manifest_unchanged \
    "$bundle" "$owner" "$expected_manifest_sha"
}

verify_installed_owner_proof() {
  local repository=$1
  local bundle=$2
  local owner=$3
  local expected_manifest_sha=$4
  local path installed expected_sha actual_sha
  assert_owner_proof_manifest_unchanged \
    "$bundle" "$owner" "$expected_manifest_sha"
  while IFS= read -r path; do
    installed="$repository/$path"
    [[ -f "$installed" && ! -L "$installed" ]] \
      || fail "$owner installed owner proof became unsafe after cold check: $path"
    [[ $(entry_links "$installed") == 1 ]] \
      || fail "$owner installed owner proof became hard-linked after cold check: $path"
    expected_sha=$(owner_proof_payload_sha "$bundle" "$path")
    actual_sha=$(sha256_file "$installed")
    [[ "$actual_sha" == "$expected_sha" ]] \
      || fail "$owner installed owner proof changed after cold check: $path"
  done < <(owner_proof_paths "$owner")
  assert_owner_proof_manifest_unchanged \
    "$bundle" "$owner" "$expected_manifest_sha"
}

assemble_legal_root() {
  local output=$1
  local source=$2
  local owner=$3
  local cut_sha=$4
  local notice="$source/config/architecture/$owner-root-template/NOTICE"
  [[ -f "$notice" && ! -L "$notice" ]] \
    || fail "$owner root template lacks a regular NOTICE"
  [[ -f "$output/NOTICE" && ! -L "$output/NOTICE" ]] \
    || fail "$owner materialization lacks its root-template NOTICE"
  cmp -s "$notice" "$output/NOTICE" \
    || fail "$owner materialized NOTICE differs from its root template"
  [[ ! -e "$output/LICENSE" && ! -L "$output/LICENSE" ]] \
    || fail "$owner materialization unexpectedly contains LICENSE"
  [[ ! -e "$output/config/license-header.txt" \
    && ! -L "$output/config/license-header.txt" ]] \
    || fail "$owner materialization unexpectedly contains config/license-header.txt"
  mkdir -p "$output/config"
  cp "$source/LICENSE" "$output/LICENSE"
  cp "$source/config/license-header.txt" "$output/config/license-header.txt"
  chmod 0644 "$output/LICENSE" "$output/config/license-header.txt"
  git -C "$output" add LICENSE config/license-header.txt
  local date
  date=$(git -C "$source" show -s --format=%cI "$cut_sha")
  GIT_AUTHOR_NAME="Cardano Bean Split Coordinator" \
  GIT_AUTHOR_EMAIL="split-coordinator@example.invalid" \
  GIT_AUTHOR_DATE="$date" \
  GIT_COMMITTER_NAME="Cardano Bean Split Coordinator" \
  GIT_COMMITTER_EMAIL="split-coordinator@example.invalid" \
  GIT_COMMITTER_DATE="$date" \
    git -C "$output" -c commit.gpgsign=false \
      commit -qm "cut: assemble $owner legal and cold-proof root at $cut_sha"
}

assert_no_internal_symlinks() {
  local repository=$1
  local owner=$2
  local found
  found=$(find "$repository" -path "$repository/.git" -prune \
    -o -type l -print -quit)
  [[ -z "$found" ]] \
    || fail "$owner repository contains an internal symlink: $found"
}

check_owner_repository_state() {
  local repository=$1
  local owner=$2
  local phase=$3
  local status
  status=$(git -C "$repository" status --porcelain=v1 --untracked-files=all)
  [[ -z "$status" ]] \
    || fail "$owner materialized repository is dirty $phase"
  [[ -z $(git -C "$repository" remote) ]] \
    || fail "$owner materialized repository retained a remote $phase"
}

verify_owner() {
  local repository=$1
  local evidence=$2
  local owner=$3
  local artifact_repository=$4
  local tuple=$5
  local cut_sha=$6
  local owner_proof_bundle=$7
  local owner_proof_manifest_sha=$8
  local version ledger_sha private_parent absent_cache
  assert_no_internal_symlinks "$repository" "$owner"
  check_owner_repository_state "$repository" "$owner" "before cold check"
  verify_installed_owner_proof \
    "$repository" "$owner_proof_bundle" "$owner" "$owner_proof_manifest_sha"
  make -C "$repository" policy-check >/dev/null
  version=$(property "$tuple" version)
  ledger_sha=$(property "$tuple" ledger_sha256)
  private_parent=$(mktemp -d "${TMPDIR:-/tmp}/bean-owner-cold-$owner.XXXXXX")
  absent_cache="$private_parent/gradle-user-home"
  (
    trap 'rm -rf "$private_parent"' EXIT
    ZW3RK_ARTIFACT_REPOSITORY_URI="file://$artifact_repository" \
    ZW3RK_ARTIFACT_VERSION="$version" \
    ZW3RK_ARTIFACT_LEDGER_SHA256="$ledger_sha" \
    GRADLE_USER_HOME="$absent_cache" \
      make -C "$repository" cut-cold-check >/dev/null
  )
  assert_no_internal_symlinks "$repository" "$owner"
  check_owner_repository_state "$repository" "$owner" "after cold check"
  verify_installed_owner_proof \
    "$repository" "$owner_proof_bundle" "$owner" "$owner_proof_manifest_sha"
  {
    printf 'format=bean-local-split-owner-output-v1\n'
    printf 'owner=%s\n' "$owner"
    printf 'cut_sha=%s\n' "$cut_sha"
    printf 'head=%s\n' "$(git -C "$repository" rev-parse HEAD)"
    printf 'tree=%s\n' "$(git -C "$repository" rev-parse 'HEAD^{tree}')"
    printf 'artifact_tuple_sha256=%s\n' "$(sha256_file "$tuple")"
    printf 'owner_proof_bundle_sha256=%s\n' \
      "$owner_proof_manifest_sha"
  } >"$evidence/final.properties"
}

case "${1-}" in
  -h|--help)
    usage
    exit 0
    ;;
  materialize)
    shift
    ;;
  *)
    usage >&2
    exit 2
    ;;
esac

repository=
cut_sha=
artifact_repository=
artifact_tuple=
kalxas_owner_proof_bundle=
bitgongjakso_owner_proof_bundle=
kalxas_output=
kalxas_evidence=
bitgongjakso_output=
bitgongjakso_evidence=
protected_www=
protected_www_head=
while (($#)); do
  case "$1" in
    --repository) shift; repository=${1-} ;;
    --cut-sha) shift; cut_sha=${1-} ;;
    --artifact-repository) shift; artifact_repository=${1-} ;;
    --artifact-tuple) shift; artifact_tuple=${1-} ;;
    --kalxas-owner-proof-bundle) shift; kalxas_owner_proof_bundle=${1-} ;;
    --bitgongjakso-owner-proof-bundle)
      shift
      bitgongjakso_owner_proof_bundle=${1-}
      ;;
    --kalxas-output) shift; kalxas_output=${1-} ;;
    --kalxas-evidence) shift; kalxas_evidence=${1-} ;;
    --bitgongjakso-output) shift; bitgongjakso_output=${1-} ;;
    --bitgongjakso-evidence) shift; bitgongjakso_evidence=${1-} ;;
    --protected-bitgongjakso-www) shift; protected_www=${1-} ;;
    --protected-bitgongjakso-www-head) shift; protected_www_head=${1-} ;;
    -h|--help) usage; exit 0 ;;
    *) fail "unknown option: $1" ;;
  esac
  shift
done

for binding in \
  repository cut_sha artifact_repository artifact_tuple \
  kalxas_owner_proof_bundle bitgongjakso_owner_proof_bundle \
  kalxas_output kalxas_evidence bitgongjakso_output bitgongjakso_evidence \
  protected_www protected_www_head; do
  [[ -n "${!binding}" ]] || fail "missing required option for $binding"
done
[[ "$cut_sha" =~ ^[0-9a-f]{40}$ ]] \
  || fail "cut SHA must be a full lowercase 40-hex commit"
[[ "$protected_www_head" =~ ^[0-9a-f]{40}$ ]] \
  || fail "protected www HEAD must be a full lowercase 40-hex commit"

repository=$(canonical_existing_directory "$repository" "source repository")
artifact_repository=$(
  canonical_existing_directory "$artifact_repository" "artifact repository"
)
artifact_tuple=$(canonical_existing_file "$artifact_tuple" "artifact tuple")
kalxas_owner_proof_bundle=$(
  canonical_existing_directory \
    "$kalxas_owner_proof_bundle" "Kalxas owner proof bundle"
)
bitgongjakso_owner_proof_bundle=$(
  canonical_existing_directory \
    "$bitgongjakso_owner_proof_bundle" "Bitgongjakso owner proof bundle"
)
protected_www=$(
  canonical_existing_directory "$protected_www" "protected Bitgongjakso www"
)
kalxas_output=$(canonical_absent_path "$kalxas_output" "Kalxas output")
kalxas_evidence=$(canonical_absent_path "$kalxas_evidence" "Kalxas evidence")
bitgongjakso_output=$(
  canonical_absent_path "$bitgongjakso_output" "Bitgongjakso output"
)
bitgongjakso_evidence=$(
  canonical_absent_path "$bitgongjakso_evidence" "Bitgongjakso evidence"
)

output_paths=(
  "$kalxas_output" "$kalxas_evidence"
  "$bitgongjakso_output" "$bitgongjakso_evidence"
)
output_labels=(
  "Kalxas output" "Kalxas evidence"
  "Bitgongjakso output" "Bitgongjakso evidence"
)
for index in "${!output_paths[@]}"; do
  assert_outside "${output_paths[$index]}" "$repository" "${output_labels[$index]}"
  assert_outside \
    "${output_paths[$index]}" "$artifact_repository" "${output_labels[$index]}"
  assert_outside "${output_paths[$index]}" "$protected_www" "${output_labels[$index]}"
  assert_outside \
    "${output_paths[$index]}" "$kalxas_owner_proof_bundle" "${output_labels[$index]}"
  assert_outside \
    "${output_paths[$index]}" "$bitgongjakso_owner_proof_bundle" "${output_labels[$index]}"
  later=$((index + 1))
  while ((later < ${#output_paths[@]})); do
    assert_distinct \
      "${output_paths[$index]}" "${output_labels[$index]}" \
      "${output_paths[$later]}" "${output_labels[$later]}"
    later=$((later + 1))
  done
done

owner_proof_input_paths=(
  "$kalxas_owner_proof_bundle"
  "$bitgongjakso_owner_proof_bundle"
)
owner_proof_labels=(
  "Kalxas owner proof bundle"
  "Bitgongjakso owner proof bundle"
)
for index in "${!owner_proof_input_paths[@]}"; do
  assert_outside \
    "${owner_proof_input_paths[$index]}" "$repository" "${owner_proof_labels[$index]}"
  assert_outside \
    "${owner_proof_input_paths[$index]}" "$artifact_repository" \
    "${owner_proof_labels[$index]}"
  assert_outside \
    "${owner_proof_input_paths[$index]}" "$protected_www" "${owner_proof_labels[$index]}"
done
assert_distinct \
  "$kalxas_owner_proof_bundle" "Kalxas owner proof bundle" \
  "$bitgongjakso_owner_proof_bundle" "Bitgongjakso owner proof bundle"

check_clean_head "$repository" "$cut_sha" "source repository"
check_clean_head "$protected_www" "$protected_www_head" \
  "protected Bitgongjakso www"
[[ -f "$repository/LICENSE" && ! -L "$repository/LICENSE" ]] \
  || fail "source LICENSE is absent or unsafe"
[[ -f "$repository/config/license-header.txt" \
  && ! -L "$repository/config/license-header.txt" ]] \
  || fail "source config/license-header.txt is absent or unsafe"
check_artifact_tuple "$artifact_tuple" "$artifact_repository" "$cut_sha"
require_source_tools "$repository"
version=$(property "$artifact_tuple" version)
kalxas_owner_proof_sha=$(
  verify_owner_proof_bundle \
  "$repository" "$kalxas_owner_proof_bundle" kalxas "$cut_sha" "$version"
)
bitgongjakso_owner_proof_sha=$(
  verify_owner_proof_bundle \
  "$repository" "$bitgongjakso_owner_proof_bundle" \
  bitgongjakso "$cut_sha" "$version"
)
run_source_closure "$repository" "$cut_sha" "$artifact_repository"
check_clean_head "$repository" "$cut_sha" "source repository"

"$repository/scripts/architecture/filter-kalxas-history.sh" \
  --repository "$repository" --cut-sha "$cut_sha" \
  --output "$kalxas_output" --evidence "$kalxas_evidence"
"$repository/scripts/architecture/filter-bitgongjakso-history.sh" \
  --repository "$repository" --cut-sha "$cut_sha" \
  --output "$bitgongjakso_output" --evidence "$bitgongjakso_evidence"

install_owner_proof_bundle \
  "$kalxas_output" "$kalxas_owner_proof_bundle" \
  kalxas "$kalxas_owner_proof_sha"
install_owner_proof_bundle \
  "$bitgongjakso_output" "$bitgongjakso_owner_proof_bundle" \
  bitgongjakso "$bitgongjakso_owner_proof_sha"
assemble_legal_root "$kalxas_output" "$repository" kalxas "$cut_sha"
assemble_legal_root \
  "$bitgongjakso_output" "$repository" bitgongjakso "$cut_sha"
verify_owner \
  "$kalxas_output" "$kalxas_evidence" kalxas \
  "$artifact_repository" "$artifact_tuple" "$cut_sha" \
  "$kalxas_owner_proof_bundle" "$kalxas_owner_proof_sha"
verify_owner \
  "$bitgongjakso_output" "$bitgongjakso_evidence" bitgongjakso \
  "$artifact_repository" "$artifact_tuple" "$cut_sha" \
  "$bitgongjakso_owner_proof_bundle" "$bitgongjakso_owner_proof_sha"

check_clean_head "$repository" "$cut_sha" "source repository"
check_clean_head "$protected_www" "$protected_www_head" \
  "protected Bitgongjakso www"
check_artifact_tuple "$artifact_tuple" "$artifact_repository" "$cut_sha"
[[ $(verify_owner_proof_bundle \
  "$repository" "$kalxas_owner_proof_bundle" kalxas "$cut_sha" "$version") \
  == "$kalxas_owner_proof_sha" ]] \
  || fail "Kalxas owner proof manifest changed after initial verification"
[[ $(verify_owner_proof_bundle \
  "$repository" "$bitgongjakso_owner_proof_bundle" \
  bitgongjakso "$cut_sha" "$version") == "$bitgongjakso_owner_proof_sha" ]] \
  || fail "Bitgongjakso owner proof manifest changed after initial verification"
printf 'PASS materialized fresh Kalxas and Bitgongjakso repositories at CUT_SHA %s\n' \
  "$cut_sha"
