#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
COORDINATOR_SOURCE="$ROOT/scripts/architecture/run-local-split-distribution-proof.sh"
VERIFIER_SOURCE="$ROOT/scripts/architecture/verify-local-split-distribution-proof.sh"
STAGE_SOURCE="$ROOT/scripts/stage-local-node-distribution.sh"
MATERIALIZER_SOURCE="$ROOT/scripts/architecture/materialize-three-owner-rehearsal.sh"
# Test-only focused reruns may skip the already-proven pre-Git rejection group. The default and
# release gate remain the complete corpus.
test_group=${BEAN_LOCAL_SPLIT_PROOF_TEST_GROUP:-full}
case "$test_group" in
  full|git-tail|system-cleanup|authority-review|authority-review-static|authority-swap-probe|shellcheck) ;;
  *) printf 'FAIL: unsupported test group: %s\n' "$test_group" >&2; exit 1 ;;
esac

run_distribution_shellcheck() {
  local status=0
  shellcheck --severity=warning "$@" || status=$?
  if ((status != 0)); then
    printf 'FAIL: focused distribution ShellCheck (status %s)\n' "$status" >&2
    return "$status"
  fi
  printf 'PASS: focused distribution ShellCheck (%s scripts)\n' "$#"
}

verify_distribution_shellcheck_fail_closed() {
  local negative_output negative_status=0
  negative_output=$(
    printf '%s\n' '#!/usr/bin/env bash' 'deliberately_unused=1' \
      | run_distribution_shellcheck -s bash - 2>&1
  ) || negative_status=$?
  if ((negative_status == 0)); then
    printf 'FAIL: focused distribution ShellCheck accepted deliberate SC2034\n' >&2
    return 1
  fi
  case "$negative_output" in
    *SC2034*) ;;
    *)
      printf 'FAIL: focused distribution ShellCheck negative omitted SC2034\n' >&2
      return 1
      ;;
  esac
  case "$negative_output" in
    *"FAIL: focused distribution ShellCheck"*) ;;
    *)
      printf 'FAIL: focused distribution ShellCheck negative omitted FAIL\n' >&2
      return 1
      ;;
  esac
  case "$negative_output" in
    *"PASS: focused distribution ShellCheck"*)
      printf 'FAIL: focused distribution ShellCheck negative emitted PASS\n' >&2
      return 1
      ;;
  esac
  printf 'PASS: focused distribution ShellCheck fail-closed regression\n'
}

run_focused_distribution_shellcheck() {
  run_distribution_shellcheck \
    "$COORDINATOR_SOURCE" \
    "$VERIFIER_SOURCE" \
    "$STAGE_SOURCE" \
    "$MATERIALIZER_SOURCE" \
    "${BASH_SOURCE[0]}"
}

if [[ "$test_group" == authority-review-static ]]; then
  test_source=${BASH_SOURCE[0]}
  grep -Fq 'execution-source-tools.tsv' "$COORDINATOR_SOURCE" \
    || {
      printf 'FAIL: execution source-tool closure is not retained as evidence\n' >&2
      exit 1
    }
  completion_builtin=compgen
  for source in "$COORDINATOR_SOURCE" "$VERIFIER_SOURCE" "$test_source"; do
    ! grep -Fq "$completion_builtin " "$source" \
      || {
        printf 'FAIL: optional completion builtin is used in %s\n' "$source" >&2
        exit 1
      }
  done
  for source in "$COORDINATOR_SOURCE" "$VERIFIER_SOURCE"; do
    grep -Fq \
      'for promisor_marker in "$common"/objects/pack/*.promisor; do' \
      "$source" \
      || {
        printf 'FAIL: explicit promisor marker walk is absent in %s\n' "$source" >&2
        exit 1
      }
    grep -Fq '[[ -e "$promisor_marker" || -L "$promisor_marker" ]]' "$source" \
      || {
        printf 'FAIL: promisor marker file and symlink checks are absent in %s\n' \
          "$source" >&2
        exit 1
      }
    grep -Fq 'production authority tree contains a caller-owned descendant' "$source" \
      || {
        printf 'FAIL: production descendant ownership is not enforced in %s\n' \
          "$source" >&2
        exit 1
      }
    grep -Fq 'JDK closure contains a caller-owned entry' "$source" \
      || {
        printf 'FAIL: JDK descendant ownership is not enforced in %s\n' \
          "$source" >&2
        exit 1
      }
    grep -Fq 'resolves outside its pinned native-library directory' "$source" \
      || {
        printf 'FAIL: selected native-library target containment is absent in %s\n' \
          "$source" >&2
        exit 1
      }
    grep -Fq 'multiply linked production authority' "$source" \
      || {
        printf 'FAIL: multiply linked production descendants are accepted in %s\n' \
          "$source" >&2
        exit 1
      }
    for variable in \
      BEAN_DIST_PROOF_TEST_FORBIDDEN_PATH \
      BEAN_DIST_PROOF_TEST_FORBIDDEN_LABEL; do
      grep -Fq "$variable" "$source" \
        || {
          printf 'FAIL: exact descendant fixture seam is absent in %s: %s\n' \
            "$source" "$variable" >&2
            exit 1
        }
    done
    grep -Fq \
      'fixture-injected caller-owned production authority descendant for $label: $injected_path' \
      "$source" \
      || {
        printf 'FAIL: exact descendant diagnostic is absent in %s\n' "$source" >&2
        exit 1
      }
    grep -Fq 'my $injection_seen = 0;' "$source" \
      || {
        printf 'FAIL: exact descendant visit tracking is absent in %s\n' "$source" >&2
        exit 1
      }
    grep -Fq \
      'fixture-only forbidden ownership path was not visited for $label' \
      "$source" \
      || {
        printf 'FAIL: unvisited exact descendant is accepted in %s\n' "$source" >&2
        exit 1
      }
  done
  for contract in \
    '^prepare_passthrough_source_tool_repository_forgery\(\)' \
    '^activate_passthrough_source_tool_repository_forgery\(\)' \
    '^restore_passthrough_source_tool_repository_forgery\(\)' \
    '^restore_passthrough_source_tool_forgery_stack\(\)' \
    '^assert_passthrough_source_tool_backup_root_empty\(\)' \
    '^assert_git_repository_raw_tool_closure\(\)' \
    '^assert_git_repository_stat_clean\(\)' \
    '^[[:space:]]+prepare_passthrough_source_tool_repository_forgery ' \
    '^[[:space:]]+activate_passthrough_source_tool_repository_forgery ' \
    '^[[:space:]]+restore_passthrough_source_tool_repository_forgery ' \
    '^[[:space:]]+restore_passthrough_source_tool_forgery_stack ' \
    '^[[:space:]]+assert_passthrough_source_tool_backup_root_empty ' \
    '^[[:space:]]+assert_git_repository_raw_tool_closure ' \
    '^[[:space:]]+assert_git_repository_stat_clean '; do
    grep -Eq "$contract" "$test_source" \
      || {
        printf 'FAIL: source-tool swap lifecycle contract is absent: %s\n' \
          "$contract" >&2
        exit 1
      }
  done
  printf 'PASS: distribution authority-review static contracts\n'
  exit 0
fi
if [[ "$test_group" == shellcheck || "$test_group" == full ]]; then
  verify_distribution_shellcheck_fail_closed
  run_focused_distribution_shellcheck
  [[ "$test_group" == full ]] || exit 0
fi
keep_test_tmp=${BEAN_LOCAL_SPLIT_PROOF_TEST_KEEP_TMP:-0}
case "$keep_test_tmp" in
  0|1) ;;
  *) printf 'FAIL: invalid temporary-retention flag\n' >&2; exit 1 ;;
esac
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-local-distribution-proof-test.XXXXXX")
TMP=$(cd "$TMP" && pwd -P)
if [[ "$keep_test_tmp" == 1 ]]; then
  trap 'printf "RETAINED_TEST_TMP=%s\n" "$TMP" >&2' EXIT
else
  trap 'find -P "$TMP" -type d -exec chmod u+rwx {} + 2>/dev/null || true; rm -rf "$TMP"' EXIT
fi
ambient_tmp="$TMP/ambient-tmp"
mkdir "$ambient_tmp"
TMPDIR="$ambient_tmp"
export TMPDIR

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

expect_verifier_descendant_failure() {
  local label=$1
  local expected=$2
  local original=$3
  local replacement=$4
  local index
  local -a descendant_args=("${verify_common[@]}")
  for index in "${!descendant_args[@]}"; do
    if [[ "${descendant_args[$index]}" == "$artifact_repository" ]]; then
      descendant_args[index]="$sealed_descendant_artifact_repository"
    elif [[ "${descendant_args[$index]}" == "$original" ]]; then
      descendant_args[index]="$replacement"
    fi
  done
  expect_failure "$label" "$expected" \
    env BEAN_DIST_PROOF_TEST_FORBIDDEN_UID="$nonmatching_forbidden_uid" \
      "$verifier" "${descendant_args[@]}" --bundle "$proof_output"
}

prepare_descendant_tree_copy() {
  local source=$1
  local destination=$2
  cp -R "$source" "$destination"
  find -P "$destination" -type d -exec chmod u+rwx {} +
}

seal_descendant_tree() {
  local root=$1
  find -P "$root" -type f -exec chmod a-w {} +
  find -P "$root" -type d -exec chmod 0555 {} +
}

make_mutable_copy() {
  local source=$1
  local destination=$2
  local identity
  cp -R "$source" "$destination"
  find -P "$destination" -type d -exec chmod u+rwx {} +
  find -P "$destination" -type f -exec chmod u+rw {} +
  if stat -c '%d:%i' "$destination" >/dev/null 2>&1; then
    identity=$(stat -c '%d:%i' "$destination")
  else
    identity=$(stat -f '%d:%i' "$destination")
  fi
  DESTINATION="$destination" IDENTITY="$identity" perl -0pi -e '
    s{^proof_output\t[^\t]+\t[0-9]+:[0-9]+$}
      {"proof_output\t$ENV{DESTINATION}\t$ENV{IDENTITY}"}me
      or die "proof-output identity row not found\n";
  ' "$destination/identities.tsv"
  rehash_manifest_entry "$destination" identities.tsv
}

update_identity_role() {
  local ledger=$1
  local role=$2
  local replacement_path=$3
  local replacement_identity=$4
  ROLE="$role" REPLACEMENT_PATH="$replacement_path" \
    REPLACEMENT_IDENTITY="$replacement_identity" perl -0pi -e '
      s{^\Q$ENV{ROLE}\E\t[^\t]+\t[0-9]+:[0-9]+$}
        {"$ENV{ROLE}\t$ENV{REPLACEMENT_PATH}\t$ENV{REPLACEMENT_IDENTITY}"}me
        or die "identity role not found: $ENV{ROLE}\n";
    ' "$ledger"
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

set_property() {
  local file=$1
  local key=$2
  local value=$3
  KEY="$key" VALUE="$value" perl -0pi -e '
    s{^\Q$ENV{KEY}\E=.*$}{$ENV{KEY} . "=" . $ENV{VALUE}}me
      or die "property not found\n";
  ' "$file"
}

update_tree_file_entry() {
  local ledger=$1
  local relative=$2
  local source=$3
  local sha size
  sha=$(sha256_file "$source")
  if stat -c '%s' "$source" >/dev/null 2>&1; then
    size=$(stat -c '%s' "$source")
  else
    size=$(stat -f '%z' "$source")
  fi
  RELATIVE="$relative" SHA="$sha" SIZE="$size" perl -0pi -e '
    s{^file\t([0-7]{4})\t\Q$ENV{RELATIVE}\E\t[0-9]+\t[0-9a-f]{64}$}
      {"file\t$1\t$ENV{RELATIVE}\t$ENV{SIZE}\t$ENV{SHA}"}me
      or die "tree file row not found\n";
  ' "$ledger"
}

update_checksum_entry() {
  local ledger=$1
  local relative=$2
  local source=$3
  local sha
  sha=$(sha256_file "$source")
  RELATIVE="$relative" SHA="$sha" perl -0pi -e '
    s{^\Q$ENV{RELATIVE}\E\t[0-9a-f]{64}$}
      {$ENV{RELATIVE} . "\t" . $ENV{SHA}}me
      or die "checksum row not found\n";
  ' "$ledger"
}

seal_tree() {
  local root=$1
  find -P "$root" -type f -exec chmod 0444 {} +
  find -P "$root" -type d -exec chmod 0555 {} +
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

path_mode() {
  if stat -c '%a' "$1" >/dev/null 2>&1; then
    stat -c '%a' "$1"
  else
    stat -f '%Lp' "$1"
  fi
}

path_ctime() {
  if stat -c '%Z' "$1" >/dev/null 2>&1; then
    stat -c '%Z' "$1"
  else
    stat -f '%c' "$1"
  fi
}

install_passthrough_source_tool_forgery() {
  local replacement_root=$1
  local original_backup=$2
  local root_label=$3
  local relative=$4
  local capture=$5
  local target="$replacement_root/$relative"
  local original="$original_backup/$relative"
  local replacement
  replacement=$(mktemp "$target.bean-forgery.XXXXXX")
  if [[ "$relative" == *.pl ]]; then
    cat >"$replacement" <<FORGED_PERL
#!/usr/bin/env perl
use strict;
use warnings;
open my \$capture, ">>", "$capture" or die "cannot record forged tool\\n";
print {\$capture} "$root_label\\t$relative\\n";
close \$capture or die "cannot close forged-tool capture\\n";
exec {\$^X} \$^X, "$original", \@ARGV;
die "cannot execute original source tool\\n";
FORGED_PERL
  else
    cat >"$replacement" <<FORGED_BASH
#!/usr/bin/env bash
set -euo pipefail
printf '%s\\t%s\\n' '$root_label' '$relative' >>'$capture'
exec /bin/bash -c \
  'exec 50<"\$1"; shift; /bin/bash /dev/fd/50 "\$@"' \
  _ '$original' "\$@"
FORGED_BASH
  fi
  chmod 0755 "$replacement"
  mv -f "$replacement" "$target"
}

git_index_sha() {
  local repository=$1
  local index
  index=$(
    "$test_git" --no-replace-objects -C "$repository" \
      rev-parse --git-path index
  ) || return 1
  case "$index" in
    /*) ;;
    *) index="$repository/$index" ;;
  esac
  [[ -f "$index" && ! -L "$index" ]] || return 1
  sha256_file "$index"
}

repository_matches_original_swap_state() {
  local state=$1
  local repository=$2
  local candidate=${3:-$repository}
  local repository_state="$state/repository.tsv"
  local targets="$state/targets.tsv"
  local expected_root original_backup replacement retired
  local original_root_identity replacement_root_identity original_index_sha
  local relative original_identity original_mode original_ctime
  local replacement_identity replacement_mode
  [[ -f "$repository_state" && ! -L "$repository_state" \
    && -f "$targets" && ! -L "$targets" ]] || return 1
  IFS=$'\t' read -r \
    expected_root original_backup replacement retired \
    original_root_identity replacement_root_identity original_index_sha \
    <"$repository_state" || return 1
  [[ "$expected_root" == "$repository" \
    && -d "$candidate" && ! -L "$candidate" \
    && "$(path_identity "$candidate")" == "$original_root_identity" \
    && "$(git_index_sha "$candidate")" == "$original_index_sha" ]] \
    || return 1
  while IFS=$'\t' read -r \
    relative original_identity original_mode original_ctime \
    replacement_identity replacement_mode; do
    [[ "$relative" != path ]] || continue
    [[ -f "$candidate/$relative" && ! -L "$candidate/$relative" \
      && "$(path_identity "$candidate/$relative")" == "$original_identity" \
      && "$(path_mode "$candidate/$relative")" == "$original_mode" \
      && "$(path_ctime "$candidate/$relative")" == "$original_ctime" ]] \
      || return 1
  done <"$targets"
  return 0
}

repository_matches_replacement_swap_state() {
  local state=$1
  local repository=$2
  local repository_state="$state/repository.tsv"
  local targets="$state/targets.tsv"
  local expected_root original_backup replacement retired
  local original_root_identity replacement_root_identity original_index_sha
  local relative original_identity original_mode original_ctime
  local replacement_identity replacement_mode
  [[ -f "$repository_state" && ! -L "$repository_state" \
    && -f "$targets" && ! -L "$targets" ]] || return 1
  IFS=$'\t' read -r \
    expected_root original_backup replacement retired \
    original_root_identity replacement_root_identity original_index_sha \
    <"$repository_state" || return 1
  [[ "$expected_root" == "$repository" \
    && -d "$repository" && ! -L "$repository" \
    && "$(path_identity "$repository")" == "$replacement_root_identity" ]] \
    || return 1
  while IFS=$'\t' read -r \
    relative original_identity original_mode original_ctime \
    replacement_identity replacement_mode; do
    [[ "$relative" != path ]] || continue
    [[ -f "$repository/$relative" && ! -L "$repository/$relative" \
      && "$(path_identity "$repository/$relative")" == "$replacement_identity" \
      && "$(path_mode "$repository/$relative")" == "$replacement_mode" \
      && "$replacement_identity" != "$original_identity" ]] \
      || return 1
  done <"$targets"
  return 0
}

prepare_passthrough_source_tool_repository_forgery() {
  local repository=$1
  local root_label=$2
  local backup_root=$3
  local state_root=$4
  local stack=$5
  local capture=$6
  local manifest=$7
  local state="$state_root/$root_label.swap"
  local original_backup="$backup_root/$root_label.original-repository"
  local replacement="$state_root/$root_label.replacement-ready"
  local retired="$state_root/$root_label.replacement-retired"
  local targets="$state/targets.tsv"
  local original_root_identity replacement_root_identity original_index_sha
  local relative original_identity original_mode original_ctime
  local replacement_identity replacement_mode
  local repository_device backup_device state_device
  [[ ! -e "$state" && ! -L "$state" \
    && ! -e "$original_backup" && ! -L "$original_backup" \
    && ! -e "$replacement" && ! -L "$replacement" \
    && ! -e "$retired" && ! -L "$retired" ]] \
    || fail "source-tool repository swap paths must begin absent: $root_label"
  repository_device=${repository%/*}
  repository_device=${repository_device:-/}
  repository_device=$(path_identity "$repository_device")
  repository_device=${repository_device%%:*}
  backup_device=$(path_identity "$backup_root")
  backup_device=${backup_device%%:*}
  state_device=$(path_identity "$state_root")
  state_device=${state_device%%:*}
  [[ "$repository_device" == "$backup_device" \
    && "$repository_device" == "$state_device" ]] \
    || fail "$root_label repository swap paths must share one filesystem"
  mkdir "$state"
  original_root_identity=$(path_identity "$repository")
  original_index_sha=$(git_index_sha "$repository") \
    || fail "$root_label original Git index is unreadable"
  cp -R "$repository" "$replacement"
  replacement_root_identity=$(path_identity "$replacement")
  [[ "$replacement_root_identity" != "$original_root_identity" ]] \
    || fail "$root_label replacement repository shares the original identity"
  printf 'path\toriginal_identity\toriginal_mode\toriginal_ctime\treplacement_identity\treplacement_mode\n' \
    >"$targets"
  while IFS= read -r relative; do
    original_identity=$(path_identity "$repository/$relative")
    original_mode=$(path_mode "$repository/$relative")
    original_ctime=$(path_ctime "$repository/$relative")
    install_passthrough_source_tool_forgery \
      "$replacement" "$original_backup" "$root_label" "$relative" "$capture"
    replacement_identity=$(path_identity "$replacement/$relative")
    replacement_mode=$(path_mode "$replacement/$relative")
    [[ "$replacement_identity" != "$original_identity" ]] \
      || fail "$root_label replacement tool shares original identity: $relative"
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' \
      "$relative" "$original_identity" "$original_mode" "$original_ctime" \
      "$replacement_identity" "$replacement_mode" >>"$targets"
  done <"$manifest"
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
    "$repository" "$original_backup" "$replacement" "$retired" \
    "$original_root_identity" "$replacement_root_identity" \
    "$original_index_sha" >"$state/repository.tsv"
  printf '%s\n' "$state" >>"$stack"
}

activate_passthrough_source_tool_repository_forgery() {
  local state=$1
  local repository original_backup replacement retired
  local original_root_identity replacement_root_identity original_index_sha
  IFS=$'\t' read -r \
    repository original_backup replacement retired \
    original_root_identity replacement_root_identity original_index_sha \
    <"$state/repository.tsv" \
    || fail "source-tool repository swap state is unreadable: $state"
  repository_matches_original_swap_state "$state" "$repository" \
    || fail "source-tool repository changed before swap activation"
  mv "$repository" "$original_backup"
  repository_matches_original_swap_state "$state" "$repository" "$original_backup" \
    || fail "source-tool repository backup changed during swap activation"
  mv "$replacement" "$repository"
  repository_matches_replacement_swap_state "$state" "$repository" \
    || fail "source-tool replacement repository changed during swap activation"
}

restore_passthrough_source_tool_repository_forgery() {
  local state=$1
  local repository original_backup replacement retired
  local original_root_identity replacement_root_identity original_index_sha
  IFS=$'\t' read -r \
    repository original_backup replacement retired \
    original_root_identity replacement_root_identity original_index_sha \
    <"$state/repository.tsv" \
    || fail "source-tool repository swap state is unreadable: $state"
  repository_matches_replacement_swap_state "$state" "$repository" \
    || fail "source-tool replacement repository changed before restoration"
  [[ ! -e "$retired" && ! -L "$retired" ]] \
    || fail "retired source-tool replacement path already exists"
  mv "$repository" "$retired"
  mv "$original_backup" "$repository"
  repository_matches_original_swap_state "$state" "$repository" \
    || fail "source-tool restoration did not return the exact original repository"
}

restore_passthrough_source_tool_forgery_stack() {
  local stack=$1
  local cleanup_rc=0
  local diagnostic_reported=0
  local index state repository original_backup replacement retired
  local original_root_identity replacement_root_identity original_index_sha
  local cleanup_retired
  local -a states=()
  [[ -f "$stack" && ! -L "$stack" ]] || return 0
  while IFS= read -r state; do
    [[ -n "$state" ]] && states+=("$state")
  done <"$stack"
  for ((index = ${#states[@]} - 1; index >= 0; index--)); do
    state=${states[$index]}
    if [[ ! -f "$state/repository.tsv" || -L "$state/repository.tsv" ]] \
      || ! IFS=$'\t' read -r \
        repository original_backup replacement retired \
        original_root_identity replacement_root_identity original_index_sha \
        <"$state/repository.tsv"; then
      if ((diagnostic_reported == 0)); then
        printf 'FAIL: source-tool swap cleanup found unreadable state: %s\n' \
          "$state" >&2
        diagnostic_reported=1
      fi
      cleanup_rc=1
      continue
    fi
    if [[ -e "$original_backup" || -L "$original_backup" ]]; then
      if ! repository_matches_original_swap_state \
        "$state" "$repository" "$original_backup"; then
        if ((diagnostic_reported == 0)); then
          printf 'FAIL: source-tool swap cleanup rejected changed backup: %s\n' \
            "$original_backup" >&2
          diagnostic_reported=1
        fi
        cleanup_rc=1
        continue
      fi
      if [[ -e "$repository" || -L "$repository" ]]; then
        if ! repository_matches_replacement_swap_state "$state" "$repository"; then
          if ((diagnostic_reported == 0)); then
            printf 'FAIL: source-tool swap cleanup rejected live replacement: %s\n' \
              "$repository" >&2
            diagnostic_reported=1
          fi
          cleanup_rc=1
          continue
        fi
        cleanup_retired="$retired.cleanup"
        [[ ! -e "$cleanup_retired" && ! -L "$cleanup_retired" ]] \
          && mv "$repository" "$cleanup_retired" \
          || {
            if ((diagnostic_reported == 0)); then
              printf 'FAIL: source-tool swap cleanup could not retire: %s\n' \
                "$repository" >&2
              diagnostic_reported=1
            fi
            cleanup_rc=1
            continue
          }
      fi
      if ! mv "$original_backup" "$repository"; then
        if ((diagnostic_reported == 0)); then
          printf 'FAIL: source-tool swap cleanup could not restore: %s\n' \
            "$repository" >&2
          diagnostic_reported=1
        fi
        cleanup_rc=1
        continue
      fi
    fi
    if ! repository_matches_original_swap_state "$state" "$repository"; then
      if ((diagnostic_reported == 0)); then
        printf 'FAIL: source-tool swap cleanup did not recover original repository: %s\n' \
          "$repository" >&2
        diagnostic_reported=1
      fi
      cleanup_rc=1
    fi
  done
  return "$cleanup_rc"
}

assert_passthrough_source_tool_backup_root_empty() {
  local backup_root=$1
  [[ -d "$backup_root" && ! -L "$backup_root" ]] \
    || fail "source-tool forgery backup root is not a directory"
  [[ -z $(find -P "$backup_root" -mindepth 1 -print -quit) ]] \
    || fail "source-tool forgery backup root is not empty after restoration"
}

assert_git_repository_raw_tool_closure() {
  local repository=$1
  local label=$2
  local manifest=$3
  local relative row metadata mode type oid listed physical_mode blob
  while IFS= read -r relative; do
    row=$(
      "$test_git" --no-replace-objects -C "$repository" \
        ls-tree "$source_sha" -- "$relative"
    ) || fail "$label raw source-tool tree entry is unreadable: $relative"
    metadata=${row%%$'\t'*}
    listed=${row#*$'\t'}
    mode=${metadata%% *}
    metadata=${metadata#* }
    type=${metadata%% *}
    oid=${metadata##* }
    [[ "$mode" == 100755 && "$type" == blob \
      && "$listed" == "$relative" && -n "$oid" ]] \
      || fail "$label raw source-tool tree entry is malformed: $relative"
    [[ -f "$repository/$relative" && ! -L "$repository/$relative" ]] \
      || fail "$label restored source-tool mode or type differs from Git: $relative"
    physical_mode=$(path_mode "$repository/$relative")
    (( (8#$physical_mode & 8#111) != 0 )) \
      || fail "$label restored source tool is not executable as recorded by Git: $relative"
    blob=$(mktemp "$TMPDIR/source-tool-raw-blob.XXXXXX")
    "$test_git" --no-replace-objects -C "$repository" \
      cat-file blob "$oid" >"$blob" \
      || fail "$label raw source-tool blob is unreadable: $relative"
    cmp -s "$blob" "$repository/$relative" \
      || fail "$label restored source-tool bytes differ from Git: $relative"
    rm -f "$blob"
  done <"$manifest"
}

assert_git_repository_stat_clean() {
  local repository=$1
  local label=$2
  "$test_git" --no-replace-objects -C "$repository" diff-files --quiet -- \
    || fail "$label source-tool repository is not stat-clean after restoration"
}

wait_for_fixture_barrier() {
  local barrier=$1
  local child_pid=$2
  local deadline=$((SECONDS + 300))
  while [[ ! -f "$barrier" ]]; do
    kill -0 "$child_pid" 2>/dev/null \
      || fail "distribution runner exited before fixture barrier: $barrier"
    ((SECONDS < deadline)) \
      || fail "timed out waiting for fixture barrier: $barrier"
    sleep 0.01
  done
}

wait_for_fixture_directory() {
  local directory=$1
  local child_pid=$2
  local deadline=$((SECONDS + 300))
  while [[ ! -d "$directory" ]]; do
    kill -0 "$child_pid" 2>/dev/null \
      || fail "distribution runner exited before fixture directory: $directory"
    ((SECONDS < deadline)) \
      || fail "timed out waiting for fixture directory: $directory"
    sleep 0.01
  done
}

if [[ "$test_group" == authority-swap-probe ]]; then
  test_git=$(readlink -f "$(command -v git)")
  probe_repository="$TMP/source-swap-probe"
  probe_backup="$TMP/source-swap-probe-backups"
  probe_state="$TMP/source-swap-probe-state"
  probe_stack="$TMP/source-swap-probe.stack"
  probe_capture="$TMP/source-swap-probe.capture"
  probe_manifest="$TMP/source-swap-probe-tools.txt"
  (
    umask 077
    git clone -q --no-local --no-hardlinks "$ROOT" "$probe_repository"
  )
  git -C "$probe_repository" remote remove origin
  source_sha=$(git -C "$probe_repository" rev-parse HEAD)
  mkdir "$probe_backup" "$probe_state"
  : >"$probe_stack"
  cat >"$probe_manifest" <<'TOOLS'
scripts/architecture/cut-materializer.pl
scripts/architecture/materialize-three-owner-rehearsal.sh
scripts/architecture/resolve-three-owner-cut.sh
scripts/architecture/run-local-split-distribution-proof.sh
scripts/architecture/verify-local-split-distribution-proof.sh
scripts/architecture/verify-owner-cold-proof-bundle.sh
scripts/check-local-artifact-publication.sh
scripts/check-local-node-distribution-closure.sh
scripts/check-three-owner-extraction-manifests.sh
scripts/extract-local-node-distribution.sh
scripts/generate-local-artifact-evidence.sh
scripts/generate-local-node-distribution-evidence.sh
scripts/stage-local-node-distribution.sh
scripts/verify-local-artifact-repository.sh
scripts/verify-local-node-distribution.sh
TOOLS
  probe_restricted_tool="$probe_repository/scripts/architecture/cut-materializer.pl"
  [[ "$(path_mode "$probe_restricted_tool")" == 700 ]] \
    || fail "restricted-umask source-tool probe did not preserve physical mode 0700"
  probe_restricted_tree_row=$(
    git -C "$probe_repository" ls-tree "$source_sha" -- \
      scripts/architecture/cut-materializer.pl
  )
  [[ "$probe_restricted_tree_row" == \
    100755\ blob\ *$'\t'scripts/architecture/cut-materializer.pl ]] \
    || fail "restricted-umask source-tool probe lost Git executable mode"
  assert_git_repository_stat_clean "$probe_repository" probe-before-swap
  probe_index_before=$(git_index_sha "$probe_repository")
  prepare_passthrough_source_tool_repository_forgery \
    "$probe_repository" probe "$probe_backup" "$probe_state" \
    "$probe_stack" "$probe_capture" "$probe_manifest"
  probe_swap_state="$probe_state/probe.swap"
  probe_repository_state="$probe_swap_state/repository.tsv"
  probe_valid_repository_state=$(<"$probe_repository_state")
  probe_repository_state_tail=${probe_valid_repository_state#*$'\t'}
  printf '%s\t%s\n' \
    "$TMP/not-the-probe-repository" "$probe_repository_state_tail" \
    >"$probe_repository_state"
  if repository_matches_original_swap_state \
    "$probe_swap_state" "$probe_repository"; then
    fail "source-tool original swap matcher accepted a mismatched expected root"
  fi
  printf '%s\n' "$probe_valid_repository_state" >"$probe_repository_state"
  activate_passthrough_source_tool_repository_forgery "$probe_swap_state"
  printf '%s\t%s\n' \
    "$TMP/not-the-probe-repository" "$probe_repository_state_tail" \
    >"$probe_repository_state"
  if repository_matches_replacement_swap_state \
    "$probe_swap_state" "$probe_repository"; then
    fail "source-tool replacement swap matcher accepted a mismatched expected root"
  fi
  printf '%s\n' "$probe_valid_repository_state" >"$probe_repository_state"
  repository_matches_replacement_swap_state \
    "$probe_swap_state" "$probe_repository" \
    || fail "source-tool repository probe did not activate the replacement"
  restore_passthrough_source_tool_repository_forgery "$probe_swap_state"
  restore_passthrough_source_tool_forgery_stack "$probe_stack" \
    || fail "source-tool repository probe cleanup failed"
  prepare_passthrough_source_tool_repository_forgery \
    "$probe_repository" probe-exit "$probe_backup" "$probe_state" \
    "$probe_stack" "$probe_capture" "$probe_manifest"
  probe_exit_swap_state="$probe_state/probe-exit.swap"
  activate_passthrough_source_tool_repository_forgery \
    "$probe_exit_swap_state"
  restore_passthrough_source_tool_forgery_stack "$probe_stack" \
    || fail "source-tool repository probe could not unwind an active swap"
  assert_passthrough_source_tool_backup_root_empty "$probe_backup"
  assert_git_repository_raw_tool_closure \
    "$probe_repository" probe "$probe_manifest"
  assert_git_repository_stat_clean "$probe_repository" probe
  [[ "$(git_index_sha "$probe_repository")" == "$probe_index_before" ]] \
    || fail "source-tool repository probe changed the original index bytes"
  [[ ! -e "$probe_capture" ]] \
    || fail "source-tool repository probe unexpectedly executed a wrapper"
  printf 'PASS: distribution source-tool repository swap probe\n'
  exit 0
fi

[[ -x "$COORDINATOR_SOURCE" ]] \
  || fail "missing executable distribution proof coordinator: $COORDINATOR_SOURCE"
[[ -x "$VERIFIER_SOURCE" ]] \
  || fail "missing executable distribution proof verifier: $VERIFIER_SOURCE"
/bin/bash -n "$COORDINATOR_SOURCE" "$VERIFIER_SOURCE" \
  || fail "distribution proof scripts must parse under macOS Bash 3.2"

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
CHECKER=${BEAN_SPLIT_TOOL_CHECK_ARTIFACT_PUBLICATION:?bound artifact checker is required}
GENERATOR=${BEAN_SPLIT_TOOL_GENERATE_ARTIFACT_EVIDENCE:?bound artifact generator is required}
bash "$CHECKER" --fixture-bound-probe
bash "$GENERATOR" --fixture-bound-probe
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
expected_tree=$(sed -n 's/^repository_tree_sha256=//p' "$tuple")
actual_tree=$(
  (
    cd "$repository"
    find . -type f -print0 | LC_ALL=C sort -z | xargs -0 shasum -a 256
  ) | shasum -a 256 | awk '{print $1}'
)
test "$actual_tree" = "$expected_tree"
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
case "${BASH_SOURCE[0]}" in
  /dev/fd/*)
    test -n "${BEAN_SPLIT_DESCRIPTOR_ROOT:-}"
    ROOT=$BEAN_SPLIT_DESCRIPTOR_ROOT
    unset BEAN_SPLIT_DESCRIPTOR_ROOT
    ;;
  *) ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P) ;;
esac
GENERATOR=${BEAN_SPLIT_TOOL_GENERATE_NODE_EVIDENCE:?bound node generator is required}
VERIFIER=${BEAN_SPLIT_TOOL_VERIFY_NODE_DISTRIBUTION:?bound node verifier is required}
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
bash "$GENERATOR" --fixture-bound-probe
bash "$VERIFIER" --fixture-bound-probe
cd "$ROOT"
"$gradle" --no-daemon :node-app:installDist --max-workers=1 --console=plain
mkdir "$output"
version="0.1.0-cut.${source_sha:0:12}"
printf 'archive bytes %s\n' "$version" >"$output/cardano-bean-node-fixture.tar.gz"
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
printf 'JAVA_VERSION="25-fixture"\nIMPLEMENTOR="Fixture"\n' >"$payload/jdk/release"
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
release_sha=$(awk -F '\t' '$1 == "jdk/release" {print $2}' "$output/contents.sha256.tsv")
launcher_sha=$(awk -F '\t' '$1 == "bin/cardano-bean" {print $2}' "$output/contents.sha256.tsv")
inventory_sha=$(shasum -a 256 "$ROOT/config/architecture/module-layers.tsv" | awk '{print $1}')
{
  printf 'authority=LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08\n'
  printf 'source_sha=%s\n' "$source_sha"
  printf 'version=%s\n' "$version"
  printf 'os=fixture\n'
  printf 'arch=fixture\n'
  printf 'archive=cardano-bean-node-fixture.tar.gz\n'
  printf 'archive_format=fixture\n'
  printf 'tar_tool=fixture\n'
  printf 'gzip_tool=fixture\n'
  printf 'jdk_release_sha256=%s\n' "$release_sha"
  printf 'jdk_java_version=25-fixture\n'
  printf 'jdk_implementor=Fixture\n'
  printf 'jdk_file_count=2\n'
  printf 'jar_count=1\n'
  printf 'launcher_sha256=%s\n' "$launcher_sha"
  printf 'required_natives=libsodium.fixture,libblst.fixture,libsecp256k1.fixture\n'
  printf 'platform_matrix=OPEN_D08_MACOS_AARCH64_LINUX_X86_64_LINUX_AARCH64\n'
  printf 'network_startup_smoke=LOCAL_N2C_ONLY_NO_EXTERNAL_NETWORK\n'
  printf 'runtime_closure=ZW3RK_ONLY_EXCLUDES_ALL_BITGONGJAKSO_KALXAS_PROJECT_JARS_AND_SHADED_UTILITIES\n'
  printf 'runtime_closure_inventory_sha256=%s\n' "$inventory_sha"
} >"$output/provenance.properties"
node_sha=$(awk -F '\t' '$1 == "lib/node-app.jar" {print $2}' "$output/contents.sha256.tsv")
sodium_sha=$(awk -F '\t' '$1 == "lib-native/libsodium.fixture" {print $2}' "$output/contents.sha256.tsv")
blst_sha=$(awk -F '\t' '$1 == "lib-native/libblst.fixture" {print $2}' "$output/contents.sha256.tsv")
secp_sha=$(awk -F '\t' '$1 == "lib-native/libsecp256k1.fixture" {print $2}' "$output/contents.sha256.tsv")
printf '%s\n' \
  "{\"bomFormat\":\"CycloneDX\",\"specVersion\":\"1.5\",\"version\":1,\"metadata\":{\"component\":{\"type\":\"application\",\"group\":\"com.zw3rk.bean\",\"name\":\"cardano-bean-node\",\"version\":\"$version\",\"properties\":[{\"name\":\"cardano-bean:source-sha\",\"value\":\"$source_sha\"},{\"name\":\"cardano-bean:platform\",\"value\":\"fixture/fixture\"}]}},\"components\":[{\"type\":\"library\",\"name\":\"libblst.fixture\",\"hashes\":[{\"alg\":\"SHA-256\",\"content\":\"$blst_sha\"}]},{\"type\":\"library\",\"name\":\"libsecp256k1.fixture\",\"hashes\":[{\"alg\":\"SHA-256\",\"content\":\"$secp_sha\"}]},{\"type\":\"library\",\"name\":\"libsodium.fixture\",\"hashes\":[{\"alg\":\"SHA-256\",\"content\":\"$sodium_sha\"}]},{\"type\":\"library\",\"name\":\"node-app.jar\",\"hashes\":[{\"alg\":\"SHA-256\",\"content\":\"$node_sha\"}]},{\"type\":\"framework\",\"name\":\"jdk\",\"version\":\"25-fixture\",\"hashes\":[{\"alg\":\"SHA-256\",\"content\":\"$release_sha\"}]}]}" \
  >"$output/sbom.cdx.json"
rm -rf "$payload"
trap - EXIT
(
  cd "$output"
  printf 'path\tsha256\n'
  for path in cardano-bean-node-fixture.tar.gz contents.sha256.tsv \
    provenance.properties sbom.cdx.json; do
    printf '%s\t%s\n' "$path" "$(shasum -a 256 "$path" | awk '{print $1}')"
  done
) >"$output/sha256sums.tsv"
printf 'STAGE_FIXTURE_OK\n'
FAKE

cat >"$source_repository/scripts/verify-local-node-distribution.sh" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
GENERATOR=${BEAN_SPLIT_TOOL_GENERATE_NODE_EVIDENCE:?bound node generator is required}
if [[ "${1-}" == --fixture-bound-probe ]]; then
  bash "$GENERATOR" --fixture-bound-probe
  exit 0
fi
bash "$GENERATOR" --fixture-bound-probe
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
VERIFIER=${BEAN_SPLIT_TOOL_VERIFY_NODE_DISTRIBUTION:?bound node verifier is required}
bash "$VERIFIER" --fixture-bound-probe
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
printf 'JAVA_VERSION="25-fixture"\nIMPLEMENTOR="Fixture"\n' >"$output/jdk/release"
printf 'node jar\n' >"$output/lib/node-app.jar"
printf 'fixture sodium\n' >"$output/lib-native/libsodium.fixture"
printf 'fixture blst\n' >"$output/lib-native/libblst.fixture"
printf 'fixture secp\n' >"$output/lib-native/libsecp256k1.fixture"
printf 'EXTRACT_FIXTURE_OK\n'
FAKE

cat >"$source_repository/scripts/check-local-node-distribution-closure.sh" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
if [[ "${1-}" == --fixture-bound-probe ]]; then
  exit 0
fi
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
RESOLVER=${BEAN_SPLIT_TOOL_RESOLVE_THREE_OWNER_CUT:?bound owner resolver is required}
CUT_MATERIALIZER=${BEAN_SPLIT_TOOL_CUT_MATERIALIZER:?bound cut materializer is required}
bash "$RESOLVER" --fixture-bound-probe
perl "$CUT_MATERIALIZER" fixture-materialize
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

for source_tool in \
  scripts/architecture/cut-materializer.pl \
  scripts/architecture/resolve-three-owner-cut.sh \
  scripts/check-local-artifact-publication.sh \
  scripts/check-three-owner-extraction-manifests.sh \
  scripts/generate-local-artifact-evidence.sh \
  scripts/generate-local-node-distribution-evidence.sh; do
  mkdir -p "$source_repository/${source_tool%/*}"
  if [[ "$source_tool" == *.pl ]]; then
    printf '#!/usr/bin/env perl\nuse strict;\nuse warnings;\nexit 0;\n' \
      >"$source_repository/$source_tool"
  else
    printf '#!/usr/bin/env bash\nset -euo pipefail\nexit 0\n' \
      >"$source_repository/$source_tool"
  fi
done

cat >"$source_repository/scripts/architecture/resolve-three-owner-cut.sh" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
CUT_MATERIALIZER=${BEAN_SPLIT_TOOL_CUT_MATERIALIZER:?bound cut materializer is required}
exec perl "$CUT_MATERIALIZER" --fixture-bound-probe
FAKE

cat >"$source_repository/scripts/architecture/cut-materializer.pl" <<'FAKE'
#!/usr/bin/env perl
use strict;
use warnings;
exit 0 if @ARGV && $ARGV[0] eq "--fixture-bound-probe";
my $checker = $ENV{BEAN_SPLIT_TOOL_CHECK_EXTRACTION_MANIFESTS}
  // die "bound extraction-manifest checker is required\n";
system("bash", $checker,
  "--fixture-bound-probe") == 0
  or die "fixture manifest checker failed\n";
exit 0;
FAKE

cat >"$source_repository/scripts/generate-local-node-distribution-evidence.sh" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
CLOSURE_CHECKER=${BEAN_SPLIT_TOOL_CHECK_NODE_CLOSURE:?bound node closure checker is required}
bash "$CLOSURE_CHECKER" --fixture-bound-probe
exit 0
FAKE

chmod 0755 \
  "$source_repository/scripts/"*.sh \
  "$source_repository/scripts/architecture/"*.sh \
  "$source_repository/scripts/architecture/cut-materializer.pl"

cat >"$source_repository/config/architecture/bean-supported-api.tsv" <<'TABLE'
id	kind	base_sha	consumer_owner	consumer_project	consumer_path	provider_project	provider_symbol	provider_source	classification	purpose	artifact	compatibility	closure	evidence	remediation	decision	status
DIST-BITGONG	distribution	0000000000000000000000000000000000000000	bitgongjakso	bean-wallet+node-ops-forge+node-ops-tools+relay-app+tx-fuzzer	-	gradle	application+installDist+JavaExec	-	overapproximation	inventory-not-path-sliced-closure	-	lockstep-0.x	runtimeClasspath+applicationDefaultJvmArgs+native-access	fixture	PKG-16D	D-02A	OVERAPPROXIMATION
DIST-KALXAS	distribution	0000000000000000000000000000000000000000	kalxas	bean-index+sentry-agent+sentry-coordinator+sentry-enricher+sentry-forktracker+sentry-ingest+sentry-validator	-	gradle	application+installDist+JavaExec	-	overapproximation	destination-closure-not-measured	-	lockstep-0.x	runtimeClasspath+applicationDefaultJvmArgs+native-access	fixture	PKG-16C	D-02A	OVERAPPROXIMATION
NATIVE-CRYPTO	native	0000000000000000000000000000000000000000	kalxas+bitgongjakso	crypto-ffi-sodium	-	crypto-ffi-sodium	libsodium+blst+ed25519batch+libsecp256k1	crypto-ffi-sodium/src/main/java	required	native-runtime-closure-manual	project::crypto-ffi-sodium@0.0.1-SNAPSHOT	lockstep-0.x	macos-aarch64+linux-x86_64+linux-aarch64	fixture	PKG-16,PKG-16B	D-02A	BLOCKED-D06
NATIVE-NODE.DIFFUSION	native	0000000000000000000000000000000000000000	bitgongjakso	node-diffusion	-	node-diffusion	macos-libproc+FFM	node-diffusion/src/main/java	required	native-runtime-closure-manual	project::node-diffusion@0.0.1-SNAPSHOT	lockstep-0.x	macos-aarch64+macos-x86_64;linux-procfs-no-shared-library	fixture	PKG-16,PKG-16B	D-02A	BLOCKED-D06
NATIVE-STORAGE	native	0000000000000000000000000000000000000000	kalxas+bitgongjakso	storage	-	storage	FFM-mmap	storage/src/main/java	required	native-access-manual-no-shared-library	project::storage@0.0.1-SNAPSHOT	lockstep-0.x	enable-native-access=ALL-UNNAMED	fixture	PKG-16	D-02A	BLOCKED-D06
TABLE
printf 'project\tlayer\towner\tclassification\nnode-app\tnode\tzw3rk\tretained\n' \
  >"$source_repository/config/architecture/module-layers.tsv"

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

seed_repository=$source_repository
tool_repository="$TMP/tool-source"
candidate_repository="$TMP/candidate-source"
git clone -q --no-local --no-hardlinks "$seed_repository" "$tool_repository"
git clone -q --no-local --no-hardlinks "$seed_repository" "$candidate_repository"
git -C "$tool_repository" remote remove origin
git -C "$candidate_repository" remote remove origin
source_repository=$candidate_repository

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
injection_state=clear
for variable in JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS \
  GRADLE_OPTS JAVA_OPTS DEFAULT_JVM_OPTS CLASSPATH; do
  if [[ -v "$variable" ]]; then
    injection_state=contaminated
  fi
done
if [[ -n "${ORG_GRADLE_PROJECT_beanTestInjection+x}" \
  || -n "${ORG_GRADLE_PROJECT_beanTestSourceClosureInjection+x}" ]]; then
  injection_state=contaminated
fi
printf '%s\t%s\t%s\t%s\t%s\t%s\n' \
  "$GRADLE_USER_HOME" "$PWD" "$*" "${ZW3RK_ARTIFACT_REPOSITORY_URI:-}" \
  "$injection_state" "${TMPDIR:-}" \
  >>"$BEAN_TEST_GRADLE_CAPTURE"
for argument in "$@"; do
  [[ "$argument" != --version ]] || gradle_version_request=1
done
if [[ "${gradle_version_request:-0}" == 1 ]]; then
  if [[ -n "${BEAN_TEST_SWAP_VERIFIER_TMP_WITH:-}" ]]; then
    runtime_root=${GRADLE_USER_HOME%/*}
    mv "$runtime_root" "$runtime_root.original"
    mv "$BEAN_TEST_SWAP_VERIFIER_TMP_WITH" "$runtime_root"
    printf '%s\n' "$runtime_root" >"$BEAN_TEST_SWAPPED_RUNTIME_CAPTURE"
    printf '%s\n' "$runtime_root.original" \
      >"$BEAN_TEST_SWAPPED_RUNTIME_CAPTURE.original"
  fi
  if [[ "$GRADLE_USER_HOME" == */gradle-version-cache-final ]]; then
    if [[ -n "${BEAN_TEST_MUTATE_GIT_CONFIG:-}" ]]; then
      chmod u+w "$BEAN_TEST_MUTATE_GIT_CONFIG"
      printf '\n[bean]\n\treview = mutated\n' >>"$BEAN_TEST_MUTATE_GIT_CONFIG"
      chmod u-w "$BEAN_TEST_MUTATE_GIT_CONFIG"
    fi
    if [[ -n "${BEAN_TEST_REPLACE_GIT_HEAD:-}" ]]; then
      mv "$BEAN_TEST_REPLACE_GIT_HEAD" "$BEAN_TEST_REPLACE_GIT_HEAD.original"
      printf '%s\n' "$BEAN_TEST_REPLACE_GIT_HEAD_SHA" \
        >"$BEAN_TEST_REPLACE_GIT_HEAD"
    fi
    if [[ -n "${BEAN_TEST_REPLACE_GIT_INDEX:-}" ]]; then
      mv "$BEAN_TEST_REPLACE_GIT_INDEX" "$BEAN_TEST_REPLACE_GIT_INDEX.original"
      cp "$BEAN_TEST_REPLACE_GIT_INDEX.original" "$BEAN_TEST_REPLACE_GIT_INDEX"
    fi
    if [[ -n "${BEAN_TEST_REPLACE_GIT_OBJECT:-}" ]]; then
      mv "$BEAN_TEST_REPLACE_GIT_OBJECT" "$BEAN_TEST_REPLACE_GIT_OBJECT.original"
      cp "$BEAN_TEST_REPLACE_GIT_OBJECT.original" "$BEAN_TEST_REPLACE_GIT_OBJECT"
    fi
    if [[ -n "${BEAN_TEST_SYSTEM_TOOL_REPLACEMENT_PATH:-}" ]]; then
      tool_path=${PATH%%:*}
      replacement_path=$BEAN_TEST_SYSTEM_TOOL_REPLACEMENT_PATH
      test -x "${BEAN_TEST_SYSTEM_MOVE_TOOL:-}"
      test -x "${BEAN_TEST_SYSTEM_CHMOD_TOOL:-}"
      test -x "${BEAN_TEST_SYSTEM_STAT_TOOL:-}"
      test "${replacement_path%/*}" = "${tool_path%/*}"
      test ! -e "$replacement_path"
      test ! -L "$replacement_path"
      printf 'copy-start\n' >"$BEAN_TEST_SYSTEM_SWAP_PROGRESS"
      cp -R "$tool_path" "$replacement_path"
      printf 'copy-complete\n' >>"$BEAN_TEST_SYSTEM_SWAP_PROGRESS"
      "$BEAN_TEST_SYSTEM_CHMOD_TOOL" u+w "$replacement_path"
      printf 'replacement must survive\n' \
        >"$replacement_path/sentinel"
      "$BEAN_TEST_SYSTEM_CHMOD_TOOL" 0555 "$replacement_path"
      replacement_identity=$(
        "$BEAN_TEST_SYSTEM_STAT_TOOL" -c '%d:%i' "$replacement_path"
      )
      printf '%s\n' "$replacement_identity" \
        >"$BEAN_TEST_SWAPPED_SYSTEM_TOOL_CAPTURE.replacement-identity"
      if "$BEAN_TEST_SYSTEM_MOVE_TOOL" "$tool_path" "$tool_path.original" \
          2>"$BEAN_TEST_SYSTEM_FIRST_MOVE_STDERR"; then
        first_move_status=0
      else
        first_move_status=$?
      fi
      printf 'original-move-status=%s\n' "$first_move_status" \
        >>"$BEAN_TEST_SYSTEM_SWAP_PROGRESS"
      ((first_move_status == 0)) || exit "$first_move_status"
      printf 'original-moved\n' >>"$BEAN_TEST_SYSTEM_SWAP_PROGRESS"
      if "$BEAN_TEST_SYSTEM_MOVE_TOOL" \
          "$replacement_path" "$tool_path" \
          2>"$BEAN_TEST_SYSTEM_SECOND_MOVE_STDERR"; then
        second_move_status=0
      else
        second_move_status=$?
      fi
      printf 'replacement-install-status=%s\n' "$second_move_status" \
        >>"$BEAN_TEST_SYSTEM_SWAP_PROGRESS"
      ((second_move_status == 0)) || exit "$second_move_status"
      installed_identity=$(
        "$BEAN_TEST_SYSTEM_STAT_TOOL" -c '%d:%i' "$tool_path"
      )
      test "$installed_identity" = "$replacement_identity"
      printf 'replacement-identity-bound\n' \
        >>"$BEAN_TEST_SYSTEM_SWAP_PROGRESS"
      printf 'replacement-installed\n' >>"$BEAN_TEST_SYSTEM_SWAP_PROGRESS"
      printf '%s\n' "$tool_path" >"$BEAN_TEST_SWAPPED_SYSTEM_TOOL_CAPTURE"
      printf '%s\n' "$tool_path.original" \
        >"$BEAN_TEST_SWAPPED_SYSTEM_TOOL_CAPTURE.original"
      printf 'captures-written\n' >>"$BEAN_TEST_SYSTEM_SWAP_PROGRESS"
    fi
  fi
  printf 'Gradle 9.4.1\n'
  exit 0
fi
if [[ -n "${BEAN_TEST_MUTATE_JDK_FILE:-}" ]] \
  && ! grep -Fq 'mutated unrecorded JDK closure' \
    "$BEAN_TEST_MUTATE_JDK_FILE"; then
  chmod u+w "$BEAN_TEST_MUTATE_JDK_FILE"
  printf 'mutated unrecorded JDK closure\n' >>"$BEAN_TEST_MUTATE_JDK_FILE"
  chmod u-w "$BEAN_TEST_MUTATE_JDK_FILE"
fi
if [[ -n "${BEAN_TEST_MUTATE_ARTIFACT:-}" \
  && ! -e "${BEAN_TEST_MUTATE_ARTIFACT}.mutated" ]]; then
  printf 'changed artifact bytes\n' >"$BEAN_TEST_MUTATE_ARTIFACT"
  : >"${BEAN_TEST_MUTATE_ARTIFACT}.mutated"
fi
if [[ -n "${BEAN_TEST_MUTATE_GRADLE:-}" \
  && ! -e "$BEAN_TEST_MUTATE_GRADLE" ]]; then
  chmod u+w "$0"
  printf '\n# mutated during proof\n' >>"$0"
  chmod u-w "$0"
  : >"$BEAN_TEST_MUTATE_GRADLE"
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
printf 'FAKE_GRADLE_OK\n'
GRADLE
chmod 0555 "$fake_gradle"
export BEAN_TEST_GRADLE_CAPTURE="$gradle_capture"

test_git=$(readlink -f "$(command -v git)")
test_bash=$(readlink -f "$(command -v bash)")
system_tools="$TMP/system-tools.tsv"
{
  printf 'command\tpath\n'
  for command in \
    awk basename cat chmod cmp cp cut diff dirname find grep gzip head install \
    jar ln mkdir mktemp mv perl readlink rm sed sh shasum sort stat tail tar tr \
    uname wc xargs; do
    path=$(type -P "$command")
    [[ -n "$path" ]] || fail "fixture system tool is absent: $command"
    resolved=$(readlink -f "$path")
    if [[ "${resolved##*/}" == coreutils \
      && -x "${resolved%/*}/$command" ]]; then
      path="${resolved%/*}/$command"
    else
      path="$resolved"
    fi
    printf '%s\t%s\n' "$command" "$path"
  done
} >"$system_tools"
chmod 0400 "$system_tools"
system_move_tool=$(awk -F '\t' '$1 == "mv" { print $2 }' "$system_tools")
[[ -x "$system_move_tool" ]] || fail "fixture system move tool is absent"
system_chmod_tool=$(awk -F '\t' '$1 == "chmod" { print $2 }' "$system_tools")
[[ -x "$system_chmod_tool" ]] || fail "fixture system chmod tool is absent"
system_stat_tool=$(awk -F '\t' '$1 == "stat" { print $2 }' "$system_tools")
[[ -x "$system_stat_tool" ]] || fail "fixture system stat tool is absent"
runtime_root="$TMP/runtime"
export JAVA_HOME="$runtime_root/jdk"
export CARDANO_BEAN_LIBSODIUM="$runtime_root/libsodium"
export CARDANO_BEAN_LIBBLST="$runtime_root/libblst"
export CARDANO_BEAN_LIBSECP256K1="$runtime_root/libsecp256k1"
mkdir -p "$JAVA_HOME/bin" "$JAVA_HOME/lib" "$CARDANO_BEAN_LIBSODIUM" \
  "$CARDANO_BEAN_LIBBLST" "$CARDANO_BEAN_LIBSECP256K1"
printf '#!/usr/bin/env bash\nexit 0\n' >"$JAVA_HOME/bin/java"
printf 'JAVA_VERSION="25-fixture"\nIMPLEMENTOR="Fixture"\n' >"$JAVA_HOME/release"
printf 'fixture JDK modules closure\n' >"$JAVA_HOME/lib/modules"
case "$(uname -s)" in
  Darwin) runtime_extension=dylib ;;
  Linux) runtime_extension=so ;;
  *) fail "unsupported fixture runtime" ;;
esac
printf 'fixture sodium runtime\n' \
  >"$CARDANO_BEAN_LIBSODIUM/libsodium.$runtime_extension"
printf 'fixture blst runtime\n' \
  >"$CARDANO_BEAN_LIBBLST/libblst.$runtime_extension"
printf 'fixture secp runtime\n' \
  >"$CARDANO_BEAN_LIBSECP256K1/libsecp256k1.$runtime_extension"
chmod 0555 "$JAVA_HOME/bin/java"
chmod 0444 "$JAVA_HOME/release" "$JAVA_HOME/lib/modules" \
  "$CARDANO_BEAN_LIBSODIUM/libsodium.$runtime_extension" \
  "$CARDANO_BEAN_LIBBLST/libblst.$runtime_extension" \
  "$CARDANO_BEAN_LIBSECP256K1/libsecp256k1.$runtime_extension"
find "$JAVA_HOME" -type d -exec chmod 0555 {} +

proof_output="$TMP/proof-output"
coordinator="$tool_repository/scripts/architecture/run-local-split-distribution-proof.sh"
verifier="$tool_repository/scripts/architecture/verify-local-split-distribution-proof.sh"
common=(
  --fixture-mode
  --repository "$source_repository"
  --source-sha "$source_sha"
  --artifact-repository "$artifact_repository"
  --artifact-tuple "$artifact_tuple"
  "${owner_args[@]}"
  --git "$test_git"
  --bash "$test_bash"
  --gradle "$fake_gradle"
  --system-tools "$system_tools"
)

verify_args=(
  --repository "$source_repository"
  --artifact-repository "$artifact_repository"
  --expected-git "$test_git"
  --expected-bash "$test_bash"
  --expected-gradle "$fake_gradle"
  --expected-system-tools "$system_tools"
  --expected-java-home "$JAVA_HOME"
  --expected-libsodium "$CARDANO_BEAN_LIBSODIUM"
  --expected-libblst "$CARDANO_BEAN_LIBBLST"
  --expected-libsecp256k1 "$CARDANO_BEAN_LIBSECP256K1"
)
verify_common=(--allow-fixture "${verify_args[@]}")

coordinator_command=(/bin/bash "$coordinator")
if [[ ${LOCAL_SPLIT_PROOF_DEBUG_COORDINATOR:-0} == 1 ]]; then
  coordinator_command=("$test_bash" --noprofile --norc -p -x "$coordinator")
fi
if ! "${coordinator_command[@]}" "${common[@]}" --output "$proof_output" \
  >"$TMP/coordinator.out" 2>&1; then
  cat "$TMP/coordinator.out" >&2
  fail "baseline coordinator fixture failed"
fi
grep -Fq 'PASS: produced local split distribution proof' "$TMP/coordinator.out" \
  || fail "coordinator did not report success"
if [[ ${LOCAL_SPLIT_PROOF_STOP_AFTER_BASELINE:-0} == 1 ]]; then
  printf 'PASS: baseline local split distribution proof fixture\n'
  exit 0
fi
/bin/bash "$verifier" "${verify_common[@]}" --bundle "$proof_output" \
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
  'census_authority=DIST-BITGONG+DIST-KALXAS-only-native-rows-open-d06-d08' \
  "$TMP/verifier.out" \
  || fail "proof overclaims native census authority"
[[ "$(grep -Fxc 'verified_rows=DIST-BITGONG,DIST-KALXAS' \
  "$TMP/verifier.out" || true)" == 1 ]] \
  || fail "verifier must emit the exact DIST row set exactly once"
awk -F '\t' -v ambient="$ambient_tmp" '$6 == ambient { bad = 1 } END { exit bad }' \
  "$gradle_capture" \
  || fail "a proof child inherited the caller-controlled ambient TMPDIR"

for required in \
  node/run-1/repository-tree.tsv node/run-2/repository-tree.tsv \
  node/run-1/extracted-tree.tsv node/run-2/extracted-tree.tsv \
  node/native-smoke-1.log node/native-smoke-2.log \
  node/closure-1.log node/closure-2.log node/bitgong-consumer.log \
  owners/zw3rk/applications.tsv owners/bitgongjakso/applications.tsv \
  owners/kalxas/applications.tsv execution.properties \
  execution-source-tools.tsv tools.tsv \
  runtime-tools.tsv jdk-closure.tsv census-rows.tsv runs.tsv \
  inputs/artifact-repository-snapshot.tsv; do
  test -f "$proof_output/$required" || fail "proof omits $required"
done
expected_execution_source_tools="$TMP/expected-execution-source-tools.txt"
cat >"$expected_execution_source_tools" <<'TOOLS'
scripts/architecture/cut-materializer.pl
scripts/architecture/materialize-three-owner-rehearsal.sh
scripts/architecture/resolve-three-owner-cut.sh
scripts/architecture/run-local-split-distribution-proof.sh
scripts/architecture/verify-local-split-distribution-proof.sh
scripts/architecture/verify-owner-cold-proof-bundle.sh
scripts/check-local-artifact-publication.sh
scripts/check-local-node-distribution-closure.sh
scripts/check-three-owner-extraction-manifests.sh
scripts/extract-local-node-distribution.sh
scripts/generate-local-artifact-evidence.sh
scripts/generate-local-node-distribution-evidence.sh
scripts/stage-local-node-distribution.sh
scripts/verify-local-artifact-repository.sh
scripts/verify-local-node-distribution.sh
TOOLS
tail -n +2 "$proof_output/execution-source-tools.tsv" | cut -f1 \
  >"$TMP/actual-execution-source-tools.txt"
cmp "$expected_execution_source_tools" "$TMP/actual-execution-source-tools.txt" \
  || fail "execution source-tool authority is not the exact fixed-point closure"
awk -F '\t' '
  NR == 1 {
    if ($0 != "path\tgit_mode\tsha256\tdescriptor") exit 1
    next
  }
  $2 != "100755" || $3 !~ /^[0-9a-f]{64}$/ || $4 != NR + 18 { exit 1 }
  END { if (NR != 16) exit 1 }
' "$proof_output/execution-source-tools.tsv" \
  || fail "execution source-tool authority has malformed mode or hash evidence"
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
test "$(cut -f1 "$gradle_capture" | LC_ALL=C sort -u | wc -l | tr -d ' ')" = 11 \
  || fail "runner and verifier must perform distinct initial/final runtime rechecks"
grep -F -- "-PnodeDistribution=$proof_output-does-not-exist" \
  "$gradle_capture" >/dev/null 2>&1 \
  && fail "consumer capture unexpectedly used a forged distribution"
grep -F -- '-PnodeDistribution=' "$gradle_capture" >/dev/null \
  || fail "Bitgong consumer omitted the external distribution property"
! grep -F -- "file://$artifact_repository" "$gradle_capture" >/dev/null \
  || fail "Gradle consumed the mutable artifact input instead of its private snapshot"
grep -F -- 'file://' "$gradle_capture" \
  | grep -F -- 'artifact-repository-snapshot' >/dev/null \
  || fail "Gradle did not consume the private artifact repository snapshot"

if [[ "$test_group" == full || "$test_group" == authority-review ]]; then
  fixture_uid=$(id -u)
  export BEAN_DIST_PROOF_TEST_FORBIDDEN_UID=$fixture_uid
  expect_failure "fixture-injected caller-owned input descendant" \
    "production authority tree contains a caller-owned descendant: artifact repository" \
    "$coordinator" "${common[@]}" --output "$TMP/forbidden-uid-runner-proof"
  expect_failure "fixture-injected caller-owned proof descendant" \
    "production authority tree contains a caller-owned descendant: distribution proof bundle" \
    "$verifier" "${verify_common[@]}" --bundle "$proof_output"
  unset BEAN_DIST_PROOF_TEST_FORBIDDEN_UID

  nonmatching_forbidden_uid=4294967295
  [[ "$nonmatching_forbidden_uid" != "$(id -u)" ]] \
    || fail "fixture nonmatching forbidden UID unexpectedly names the caller"
  sealed_descendant_artifact_repository="$TMP/sealed-descendant-artifacts"
  prepare_descendant_tree_copy \
    "$artifact_repository" "$sealed_descendant_artifact_repository"
  seal_descendant_tree "$sealed_descendant_artifact_repository"
  nested_owner_runner_args=("${common[@]}")
  for index in "${!nested_owner_runner_args[@]}"; do
    if [[ "${nested_owner_runner_args[$index]}" == "$artifact_repository" ]]; then
      nested_owner_runner_args[index]="$sealed_descendant_artifact_repository"
    fi
  done
  nested_artifact_path="$sealed_descendant_artifact_repository/artifact.bin"
  expect_failure "fixture-injected exact caller-owned input descendant" \
    "fixture-injected caller-owned production authority descendant for artifact repository: $nested_artifact_path" \
    env BEAN_DIST_PROOF_TEST_FORBIDDEN_UID="$nonmatching_forbidden_uid" \
      BEAN_DIST_PROOF_TEST_FORBIDDEN_PATH="$nested_artifact_path" \
      BEAN_DIST_PROOF_TEST_FORBIDDEN_LABEL="artifact repository" \
      "$coordinator" "${nested_owner_runner_args[@]}" \
        --output "$TMP/exact-forbidden-runner-proof"
  nested_bundle_path="$proof_output/node/native-smoke-1.log"
  expect_failure "fixture-injected exact caller-owned proof descendant" \
    "fixture-injected caller-owned production authority descendant for distribution proof bundle: $nested_bundle_path" \
    env BEAN_DIST_PROOF_TEST_FORBIDDEN_UID="$nonmatching_forbidden_uid" \
      BEAN_DIST_PROOF_TEST_FORBIDDEN_PATH="$nested_bundle_path" \
      BEAN_DIST_PROOF_TEST_FORBIDDEN_LABEL="distribution proof bundle" \
      "$verifier" "${verify_common[@]}" --bundle "$proof_output"

  production_runner_args=("${common[@]:1}")
  expect_failure "runner production rejection of fixture ownership path" \
    "fixture-only forbidden ownership path cannot be used in production mode" \
    env BEAN_DIST_PROOF_TEST_FORBIDDEN_PATH="$nested_artifact_path" \
      /bin/bash "$coordinator" "${production_runner_args[@]}" \
        --output "$TMP/production-forbidden-path-proof"
  expect_failure "runner production rejection of fixture ownership label" \
    "fixture-only forbidden ownership label cannot be used in production mode" \
    env BEAN_DIST_PROOF_TEST_FORBIDDEN_LABEL="artifact repository" \
      /bin/bash "$coordinator" "${production_runner_args[@]}" \
        --output "$TMP/production-forbidden-label-proof"
  expect_failure "verifier production rejection of fixture ownership path" \
    "fixture-only forbidden ownership path cannot be used in production mode" \
    env BEAN_DIST_PROOF_TEST_FORBIDDEN_PATH="$nested_bundle_path" \
      /bin/bash "$verifier" "${verify_args[@]}" --bundle "$proof_output"
  expect_failure "verifier production rejection of fixture ownership label" \
    "fixture-only forbidden ownership label cannot be used in production mode" \
    env BEAN_DIST_PROOF_TEST_FORBIDDEN_LABEL="distribution proof bundle" \
      /bin/bash "$verifier" "${verify_args[@]}" --bundle "$proof_output"

  writable_jdk="$TMP/descendant-writable-jdk"
  prepare_descendant_tree_copy "$JAVA_HOME" "$writable_jdk"
  seal_descendant_tree "$writable_jdk"
  chmod u+w "$writable_jdk/lib/modules"
  expect_verifier_descendant_failure \
    "writable JDK descendant" \
    "effectively writable production authority file for expected JAVA_HOME" \
    "$JAVA_HOME" "$writable_jdk"

  special_jdk="$TMP/descendant-special-jdk"
  prepare_descendant_tree_copy "$JAVA_HOME" "$special_jdk"
  mkfifo "$special_jdk/lib/fixture-special"
  seal_descendant_tree "$special_jdk"
  expect_verifier_descendant_failure \
    "special JDK descendant" \
    "special production authority descendant for expected JAVA_HOME" \
    "$JAVA_HOME" "$special_jdk"

  hardlinked_jdk="$TMP/descendant-hardlinked-jdk"
  prepare_descendant_tree_copy "$JAVA_HOME" "$hardlinked_jdk"
  ln "$hardlinked_jdk/lib/modules" \
    "$hardlinked_jdk/lib/modules.fixture-hardlink"
  seal_descendant_tree "$hardlinked_jdk"
  expect_verifier_descendant_failure \
    "hardlinked JDK descendant" \
    "multiply linked production authority file for expected JAVA_HOME" \
    "$JAVA_HOME" "$hardlinked_jdk"

  writable_native="$TMP/descendant-writable-libsodium"
  prepare_descendant_tree_copy "$CARDANO_BEAN_LIBSODIUM" "$writable_native"
  seal_descendant_tree "$writable_native"
  chmod u+w "$writable_native/libsodium.$runtime_extension"
  expect_verifier_descendant_failure \
    "writable native descendant" \
    "effectively writable production authority file for expected libsodium directory" \
    "$CARDANO_BEAN_LIBSODIUM" "$writable_native"

  special_native="$TMP/descendant-special-libsodium"
  prepare_descendant_tree_copy "$CARDANO_BEAN_LIBSODIUM" "$special_native"
  mkfifo "$special_native/fixture-special"
  seal_descendant_tree "$special_native"
  expect_verifier_descendant_failure \
    "special native descendant" \
    "special production authority descendant for expected libsodium directory" \
    "$CARDANO_BEAN_LIBSODIUM" "$special_native"

  hardlinked_native="$TMP/descendant-hardlinked-libsodium"
  prepare_descendant_tree_copy "$CARDANO_BEAN_LIBSODIUM" "$hardlinked_native"
  ln "$hardlinked_native/libsodium.$runtime_extension" \
    "$hardlinked_native/libsodium.$runtime_extension.fixture-hardlink"
  seal_descendant_tree "$hardlinked_native"
  expect_verifier_descendant_failure \
    "hardlinked native descendant" \
    "multiply linked production authority file for expected libsodium directory" \
    "$CARDANO_BEAN_LIBSODIUM" "$hardlinked_native"

  escaped_native_root="$TMP/escaped-native"
  escaped_native_target="$TMP/escaped-libsodium.$runtime_extension"
  mkdir "$escaped_native_root"
  printf 'escaped native target\n' >"$escaped_native_target"
  chmod 0444 "$escaped_native_target"
  ln -s "$escaped_native_target" \
    "$escaped_native_root/libsodium.$runtime_extension"
  expect_failure "runner selected native-library target escape" \
    "libsodium runtime resolves outside its pinned native-library directory" \
    env CARDANO_BEAN_LIBSODIUM="$escaped_native_root" \
      "$coordinator" "${common[@]}" --output "$TMP/escaped-native-runner-proof"
  escaped_verify_common=("${verify_common[@]}")
  for index in "${!escaped_verify_common[@]}"; do
    if [[ "${escaped_verify_common[$index]}" == "$CARDANO_BEAN_LIBSODIUM" ]]; then
      escaped_verify_common[index]="$escaped_native_root"
    fi
  done
  expect_failure "verifier selected native-library target escape" \
    "expected libsodium runtime resolves outside its pinned native-library directory" \
    "$verifier" "${escaped_verify_common[@]}" --bundle "$proof_output"

  authority_barrier="$TMP/source-closure-barrier"
  authority_backup="$TMP/source-closure-backups"
  authority_state="$TMP/source-closure-swap-state"
  authority_stack="$TMP/source-closure-swap.stack"
  authority_capture="$TMP/source-closure-forged.capture"
  authority_output="$TMP/source-closure-proof"
  mkdir "$authority_barrier" "$authority_backup" "$authority_state"
  : >"$authority_stack"
  authority_release_all_barriers() {
    local phase
    for phase in \
      source-closure source-inputs-finished node-stage-1 node-run-1-finished \
      materializer-zw3rk materializer-zw3rk-finished published-verifier \
      verifier-entry; do
      : >"$authority_barrier/$phase.release"
    done
  }
  authority_watcher_exit() {
    local watcher_rc=$1
    local cleanup_rc=0
    trap - EXIT
    restore_passthrough_source_tool_forgery_stack \
      "$authority_stack" \
      || cleanup_rc=$?
    authority_release_all_barriers
    if ((watcher_rc == 0 && cleanup_rc != 0)); then
      watcher_rc=$cleanup_rc
    fi
    exit "$watcher_rc"
  }
  authority_gradle_capture_before=$(wc -l <"$gradle_capture" | tr -d ' ')
  ORG_GRADLE_PROJECT_beanTestSourceClosureInjection=forged \
  BEAN_DIST_PROOF_TEST_SOURCE_CLOSURE_BARRIER="$authority_barrier" \
    "$test_bash" --noprofile --norc -p \
      "$coordinator" "${common[@]}" --output "$authority_output" \
      >"$TMP/source-closure.out" 2>&1 &
  authority_runner_pid=$!
  (
    trap 'authority_watcher_exit $?' EXIT
    wait_for_fixture_barrier \
      "$authority_barrier/source-closure.ready" "$authority_runner_pid"
    prepare_passthrough_source_tool_repository_forgery \
      "$tool_repository" coordinator "$authority_backup" "$authority_state" \
      "$authority_stack" "$authority_capture" "$expected_execution_source_tools"
    prepare_passthrough_source_tool_repository_forgery \
      "$source_repository" candidate "$authority_backup" "$authority_state" \
      "$authority_stack" "$authority_capture" "$expected_execution_source_tools"
    coordinator_swap_state="$authority_state/coordinator.swap"
    candidate_swap_state="$authority_state/candidate.swap"
    activate_passthrough_source_tool_repository_forgery \
      "$coordinator_swap_state"
    activate_passthrough_source_tool_repository_forgery "$candidate_swap_state"
    : >"$authority_barrier/source-closure.release"

    wait_for_fixture_barrier \
      "$authority_barrier/source-inputs-finished.ready" "$authority_runner_pid"
    restore_passthrough_source_tool_repository_forgery \
      "$coordinator_swap_state"
    restore_passthrough_source_tool_repository_forgery "$candidate_swap_state"
    assert_git_repository_raw_tool_closure \
      "$tool_repository" coordinator "$expected_execution_source_tools"
    assert_git_repository_stat_clean "$tool_repository" coordinator
    assert_git_repository_raw_tool_closure \
      "$source_repository" candidate "$expected_execution_source_tools"
    assert_git_repository_stat_clean "$source_repository" candidate
    : >"$authority_barrier/source-inputs-finished.release"

    wait_for_fixture_barrier \
      "$authority_barrier/node-stage-1.ready" "$authority_runner_pid"
    authority_work=("$TMP"/.source-closure-proof.work.*)
    [[ -d "${authority_work[0]}" ]] \
      || fail "source-closure work root was not created"
    authority_clone="${authority_work[0]}/private/source-1"
    wait_for_fixture_directory "$authority_clone" "$authority_runner_pid"
    prepare_passthrough_source_tool_repository_forgery \
      "$authority_clone" node-run-1 "$authority_backup" "$authority_state" \
      "$authority_stack" "$authority_capture" "$expected_execution_source_tools"
    node_swap_state="$authority_state/node-run-1.swap"
    activate_passthrough_source_tool_repository_forgery "$node_swap_state"
    : >"$authority_barrier/node-stage-1.release"

    wait_for_fixture_barrier \
      "$authority_barrier/node-run-1-finished.ready" "$authority_runner_pid"
    restore_passthrough_source_tool_repository_forgery "$node_swap_state"
    assert_git_repository_raw_tool_closure \
      "$authority_clone" node-run-1 "$expected_execution_source_tools"
    assert_git_repository_stat_clean "$authority_clone" node-run-1
    : >"$authority_barrier/node-run-1-finished.release"

    wait_for_fixture_barrier \
      "$authority_barrier/materializer-zw3rk.ready" "$authority_runner_pid"
    prepare_passthrough_source_tool_repository_forgery \
      "$authority_clone" materializer "$authority_backup" "$authority_state" \
      "$authority_stack" "$authority_capture" "$expected_execution_source_tools"
    materializer_swap_state="$authority_state/materializer.swap"
    activate_passthrough_source_tool_repository_forgery \
      "$materializer_swap_state"
    : >"$authority_barrier/materializer-zw3rk.release"

    wait_for_fixture_barrier \
      "$authority_barrier/materializer-zw3rk-finished.ready" "$authority_runner_pid"
    restore_passthrough_source_tool_repository_forgery \
      "$materializer_swap_state"
    assert_git_repository_raw_tool_closure \
      "$authority_clone" materializer "$expected_execution_source_tools"
    assert_git_repository_stat_clean "$authority_clone" materializer
    : >"$authority_barrier/materializer-zw3rk-finished.release"

    wait_for_fixture_barrier \
      "$authority_barrier/published-verifier.ready" "$authority_runner_pid"
    prepare_passthrough_source_tool_repository_forgery \
      "$tool_repository" published-verifier "$authority_backup" \
      "$authority_state" "$authority_stack" "$authority_capture" \
      "$expected_execution_source_tools"
    published_verifier_swap_state="$authority_state/published-verifier.swap"
    activate_passthrough_source_tool_repository_forgery \
      "$published_verifier_swap_state"
    : >"$authority_barrier/published-verifier.release"
    wait_for_fixture_barrier \
      "$authority_barrier/verifier-entry.ready" "$authority_runner_pid"
    restore_passthrough_source_tool_repository_forgery \
      "$published_verifier_swap_state"
    assert_git_repository_raw_tool_closure \
      "$tool_repository" published-verifier "$expected_execution_source_tools"
    assert_git_repository_stat_clean "$tool_repository" published-verifier
    assert_passthrough_source_tool_backup_root_empty "$authority_backup"
    : >"$authority_barrier/verifier-entry.release"
  ) &
  authority_swap_pid=$!
  authority_runner_rc=0
  wait "$authority_runner_pid" || authority_runner_rc=$?
  authority_swap_rc=0
  wait "$authority_swap_pid" || authority_swap_rc=$?
  if ((authority_runner_rc != 0)); then
    cat "$TMP/source-closure.out" >&2
    fail "transient source-tool closure replacement proof failed"
  fi
  if ((authority_swap_rc != 0)); then
    cat "$TMP/source-closure.out" >&2
    fail "transient source-tool closure replacement watcher failed"
  fi
  authority_gradle_capture_after=$(wc -l <"$gradle_capture" | tr -d ' ')
  ((authority_gradle_capture_after > authority_gradle_capture_before)) \
    || fail "source-closure proof did not append Gradle observations"
  tail -n "+$((authority_gradle_capture_before + 1))" "$gradle_capture" \
    | awk -F '\t' '$5 != "clear" { bad = 1 } END { exit bad ? 1 : 0 }' \
    || fail "source-closure ORG Gradle injection reached a Gradle observation"
  for authority_required_phase in \
    source-closure source-inputs-finished node-stage-1 node-run-1-finished \
    materializer-zw3rk materializer-zw3rk-finished published-verifier \
    verifier-entry; do
    [[ -f "$authority_barrier/$authority_required_phase.ready" ]] \
      || {
        cat "$TMP/source-closure.out" >&2
        fail "distribution runner exited without required fixture barrier: $authority_required_phase"
      }
  done
  assert_passthrough_source_tool_backup_root_empty "$authority_backup"
  assert_git_repository_raw_tool_closure \
    "$tool_repository" coordinator "$expected_execution_source_tools"
  assert_git_repository_stat_clean "$tool_repository" coordinator
  assert_git_repository_raw_tool_closure \
    "$source_repository" candidate "$expected_execution_source_tools"
  assert_git_repository_stat_clean "$source_repository" candidate
  [[ ! -e "$authority_capture" ]] \
    || fail "a transiently replaced repository source tool was executed"
  /bin/bash "$verifier" "${verify_common[@]}" --bundle "$authority_output" \
    >/dev/null

  promisor_marker="$source_repository/.git/objects/pack/fixture.promisor"
  printf 'fixture promisor marker\n' >"$promisor_marker"
  expect_failure "candidate promisor marker" \
    "candidate source repository contains promisor or partial-clone configuration" \
    "$coordinator" "${common[@]}" --output "$TMP/promisor-marker-proof"
  rm -f "$promisor_marker"

  if [[ "$test_group" == authority-review ]]; then
    printf 'PASS: distribution source-closure and ownership authority review\n'
    exit 0
  fi
fi

if [[ "$test_group" == full ]]; then
expect_failure "fixture bundle without explicit fixture authority" \
  "fixture proof requires --allow-fixture" \
  "$verifier" "${verify_args[@]}" --bundle "$proof_output"

forged="$TMP/forged"
cp -R "$proof_output" "$forged"
find "$forged" -type d -exec chmod u+rwx {} +
chmod u+w "$forged/node/native-smoke-1.log"
printf 'forged\n' >>"$forged/node/native-smoke-1.log"
find "$forged" -type f -exec chmod 0444 {} +
find "$forged" -type d -exec chmod 0555 {} +
expect_failure "forged payload" "payload SHA-256 mismatch" \
  "$verifier" "${verify_common[@]}" --bundle "$forged"

omitted="$TMP/omitted"
cp -R "$proof_output" "$omitted"
find "$omitted" -type d -exec chmod u+rwx {} +
rm -f "$omitted/node/closure-2.log"
find "$omitted" -type d -exec chmod 0555 {} +
expect_failure "omitted payload" "bundle file inventory differs" \
  "$verifier" "${verify_common[@]}" --bundle "$omitted"

trailing="$TMP/trailing"
cp -R "$proof_output" "$trailing"
find "$trailing" -type d -exec chmod u+rwx {} +
chmod u+w "$trailing/manifest.tsv"
printf 'extra=forbidden\n' >>"$trailing/manifest.tsv"
chmod 0444 "$trailing/manifest.tsv"
find "$trailing" -type d -exec chmod 0555 {} +
expect_failure "trailing manifest" "manifest payload row is malformed" \
  "$verifier" "${verify_common[@]}" --bundle "$trailing"

symlinked="$TMP/symlinked"
cp -R "$proof_output" "$symlinked"
find "$symlinked" -type d -exec chmod u+rwx {} +
rm -f "$symlinked/node/native-smoke-2.log"
ln -s native-smoke-1.log "$symlinked/node/native-smoke-2.log"
find "$symlinked" -type d -exec chmod 0555 {} +
expect_failure "symlinked payload" "symlink or special entry" \
  "$verifier" "${verify_common[@]}" --bundle "$symlinked"

hardlinked="$TMP/hardlinked"
cp -R "$proof_output" "$hardlinked"
find "$hardlinked" -type d -exec chmod u+rwx {} +
rm -f "$hardlinked/node/native-smoke-2.log"
ln "$hardlinked/node/native-smoke-1.log" "$hardlinked/node/native-smoke-2.log"
find "$hardlinked" -type d -exec chmod 0555 {} +
expect_failure "hardlinked payload" "must not be a hard link" \
  "$verifier" "${verify_common[@]}" --bundle "$hardlinked"

header_only="$TMP/header-only"
make_mutable_copy "$proof_output" "$header_only"
for relative in \
  node/run-1/repository-tree.tsv node/run-2/repository-tree.tsv; do
  printf 'type\tmode\tpath\tsize\tsha256\n' >"$header_only/$relative"
  rehash_manifest_entry "$header_only" "$relative"
done
seal_tree "$header_only"
expect_failure "header-only repository ledgers" "tree ledger has no entries" \
  "$verifier" "${verify_common[@]}" --bundle "$header_only"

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
  "$verifier" "${verify_common[@]}" --bundle "$bad_install_tree"

missing_stage="$TMP/missing-stage"
make_mutable_copy "$proof_output" "$missing_stage"
rm -f "$missing_stage/node/run-1/stage.log"
remove_manifest_entry "$missing_stage" node/run-1/stage.log
seal_tree "$missing_stage"
expect_failure "omitted stage log" "omits required execution log" \
  "$verifier" "${verify_common[@]}" --bundle "$missing_stage"

false_pass="$TMP/false-pass"
make_mutable_copy "$proof_output" "$false_pass"
printf 'NOT A PASSING TEST\n' >"$false_pass/node/native-smoke-1.log"
rehash_manifest_entry "$false_pass" node/native-smoke-1.log
seal_tree "$false_pass"
expect_failure "PASS substring" "native-smoke-1 terminal marker mismatch" \
  "$verifier" "${verify_common[@]}" --bundle "$false_pass"

unbound_evidence="$TMP/unbound-evidence"
make_mutable_copy "$proof_output" "$unbound_evidence"
printf 'forged retained provenance\n' \
  >"$unbound_evidence/node/run-1/evidence/provenance.properties"
rehash_manifest_entry \
  "$unbound_evidence" node/run-1/evidence/provenance.properties
seal_tree "$unbound_evidence"
expect_failure "evidence detached from repository tree" \
  "node evidence differs from repository tree ledger" \
  "$verifier" "${verify_common[@]}" --bundle "$unbound_evidence"

colliding_identities="$TMP/colliding-identities"
make_mutable_copy "$proof_output" "$colliding_identities"
perl -0pi -e 's{\t[0-9]+:[0-9]+$}{\t1:1}mg' \
  "$colliding_identities/identities.tsv"
rehash_manifest_entry "$colliding_identities" identities.tsv
seal_tree "$colliding_identities"
expect_failure "colliding proof identities" "identity ledger aliases roles" \
  "$verifier" "${verify_common[@]}" --bundle "$colliding_identities"

same_root_args=("${common[@]}")
for index in "${!same_root_args[@]}"; do
  if [[ "${same_root_args[$index]}" == "$source_repository" ]]; then
    same_root_args[index]="$tool_repository"
    break
  fi
done
expect_failure "aliased coordinator and candidate roots" \
  "coordinator and candidate source repositories must be disjoint" \
  "$coordinator" "${same_root_args[@]}" --output "$TMP/same-root-proof"

third_seed="$TMP/third-row-seed"
third_tool="$TMP/third-row-tool"
third_candidate="$TMP/third-row-candidate"
git clone -q --no-local --no-hardlinks "$seed_repository" "$third_seed"
printf 'DIST-THIRD\tdistribution\t%s\tkalxas\tthird-app\t-\tgradle\tapplication+installDist\t-\trequired\tfixture\t-\tlockstep-0.x\truntimeClasspath\tfixture\tPKG-TEST\tD-02A\tOVERAPPROXIMATION\n' \
  "$source_sha" >>"$third_seed/config/architecture/bean-supported-api.tsv"
git -C "$third_seed" add config/architecture/bean-supported-api.tsv
git -C "$third_seed" -c user.name="Distribution proof fixture" \
  -c user.email="distribution@example.invalid" -c commit.gpgsign=false \
  commit -qm "fixture: add an unproved distribution row"
third_sha=$(git -C "$third_seed" rev-parse HEAD)
git clone -q --no-local --no-hardlinks "$third_seed" "$third_tool"
git clone -q --no-local --no-hardlinks "$third_seed" "$third_candidate"
third_args=("${common[@]}")
for index in "${!third_args[@]}"; do
  case "${third_args[$index]}" in
    "$source_repository") third_args[index]="$third_candidate" ;;
    "$source_sha") third_args[index]="$third_sha" ;;
  esac
done
expect_failure "additional unproved distribution census row" \
  "distribution proof row scope differs from the exact source census" \
  "$third_tool/scripts/architecture/run-local-split-distribution-proof.sh" \
    "${third_args[@]}" --output "$TMP/third-row-proof"

wrong_identity_path="$TMP/wrong-identity-path"
make_mutable_copy "$proof_output" "$wrong_identity_path"
perl -0pi -e 's{^(source_repository)\t[^\t]+\t}{$1\t/forged/source\t}m' \
  "$wrong_identity_path/identities.tsv"
rehash_manifest_entry "$wrong_identity_path" identities.tsv
seal_tree "$wrong_identity_path"
expect_failure "coherently forged identity path" \
  "identity source repository differs from verifier argument" \
  "$verifier" "${verify_common[@]}" --bundle "$wrong_identity_path"

linked_tool="$TMP/linked-tool"
linked_candidate="$TMP/linked-candidate"
git -C "$seed_repository" worktree add -q --detach "$linked_tool" "$source_sha"
git -C "$seed_repository" worktree add -q --detach "$linked_candidate" "$source_sha"
linked_args=("${common[@]}")
for index in "${!linked_args[@]}"; do
  if [[ "${linked_args[$index]}" == "$source_repository" ]]; then
    linked_args[index]="$linked_candidate"
  fi
done
expect_failure "shared linked-worktree Git common store" \
  "coordinator and candidate Git common directories must be disjoint" \
  "$linked_tool/scripts/architecture/run-local-split-distribution-proof.sh" \
    "${linked_args[@]}" --output "$TMP/linked-common-store-proof"

shadow_bin="$TMP/shadow-bin"
shadow_capture="$TMP/shadow-git.capture"
shadow_bash_capture="$TMP/shadow-bash.capture"
shadow_system_capture="$TMP/shadow-system.capture"
mkdir "$shadow_bin"
cat >"$shadow_bin/git" <<'SHADOW'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >>"$BEAN_TEST_GIT_SHADOW_CAPTURE"
exec "$BEAN_TEST_REAL_GIT" "$@"
SHADOW
chmod 0555 "$shadow_bin/git"
cat >"$shadow_bin/bash" <<'SHADOW'
#!/bin/sh
printf '%s\n' "$*" >>"$BEAN_TEST_BASH_SHADOW_CAPTURE"
exec "$BEAN_TEST_REAL_BASH" "$@"
SHADOW
chmod 0555 "$shadow_bin/bash"
for command in perl shasum stat find awk; do
  target=$(awk -F '\t' -v command="$command" '$1 == command { print $2 }' \
    "$system_tools")
  cat >"$shadow_bin/$command" <<SHADOW
#!/bin/sh
printf '%s\\n' '$command' >>"\$BEAN_TEST_SYSTEM_SHADOW_CAPTURE"
exec '$target' "\$@"
SHADOW
  chmod 0555 "$shadow_bin/$command"
done
BEAN_TEST_GIT_SHADOW_CAPTURE="$shadow_capture" \
  BEAN_TEST_REAL_GIT="$test_git" \
  BEAN_TEST_BASH_SHADOW_CAPTURE="$shadow_bash_capture" \
  BEAN_TEST_REAL_BASH="$test_bash" \
  BEAN_TEST_SYSTEM_SHADOW_CAPTURE="$shadow_system_capture" \
  PATH="$shadow_bin:$PATH" \
  "$test_bash" --noprofile --norc -p "$coordinator" \
    "${common[@]}" --output "$TMP/shadow-path-proof" >/dev/null
[[ ! -e "$shadow_capture" ]] \
  || fail "PATH-shadow Git executed despite explicit Git authority"
[[ ! -e "$shadow_bash_capture" ]] \
  || fail "PATH-shadow Bash executed for a child proof script"
[[ ! -e "$shadow_system_capture" ]] \
  || fail "PATH-shadow Perl/hash/stat/find/awk executed during proof"
BEAN_TEST_GIT_SHADOW_CAPTURE="$shadow_capture" \
  BEAN_TEST_REAL_GIT="$test_git" \
  BEAN_TEST_BASH_SHADOW_CAPTURE="$shadow_bash_capture" \
  BEAN_TEST_REAL_BASH="$test_bash" \
  BEAN_TEST_SYSTEM_SHADOW_CAPTURE="$shadow_system_capture" \
  PATH="$shadow_bin:$PATH" \
  "$test_bash" --noprofile --norc -p "$verifier" \
    "${verify_common[@]}" --bundle "$proof_output" >/dev/null
[[ ! -e "$shadow_capture" ]] \
  || fail "PATH-shadow Git executed during standalone verification"
[[ ! -e "$shadow_bash_capture" ]] \
  || fail "PATH-shadow Bash executed during standalone verification"
[[ ! -e "$shadow_system_capture" ]] \
  || fail "PATH-shadow Perl/hash/stat/find/awk executed during standalone verification"

startup_hook="$TMP/bash-env-hook"
startup_capture="$TMP/bash-env.capture"
cat >"$startup_hook" <<'HOOK'
printf 'startup:%s\n' "$0" >>"$BEAN_TEST_BASH_ENV_CAPTURE"
git() {
  printf 'git:%s\n' "$*" >>"$BEAN_TEST_BASH_ENV_CAPTURE"
  "$BEAN_TEST_REAL_GIT" "$@"
}
export -f git
HOOK
BASH_ENV="$startup_hook" \
  BEAN_TEST_BASH_ENV_CAPTURE="$startup_capture" \
  BEAN_TEST_REAL_GIT="$test_git" \
  "$test_bash" --noprofile --norc -p "$coordinator" \
    "${common[@]}" --output "$TMP/bash-env-proof" >/dev/null
[[ ! -e "$startup_capture" ]] \
  || fail "BASH_ENV startup hook executed for a child proof script"

perl_sentinel_dir="$TMP/perl-sentinel"
perl_sentinel_capture="$TMP/perl-sentinel.capture"
mkdir "$perl_sentinel_dir"
cat >"$perl_sentinel_dir/BeanProofSentinel.pm" <<'PERL_SENTINEL'
package BeanProofSentinel;
use strict;
use warnings;
BEGIN {
  open my $capture, ">>", $ENV{BEAN_TEST_PERL_SENTINEL_CAPTURE}
    or die "cannot record injected Perl module\n";
  print {$capture} "$0\n";
  close $capture or die "cannot close injected Perl capture\n";
}
1;
PERL_SENTINEL

: >"$gradle_capture"
JAVA_TOOL_OPTIONS='-Dbean.test.java_tool_options=forged' \
JDK_JAVA_OPTIONS='-Dbean.test.jdk_java_options=forged' \
_JAVA_OPTIONS='-Dbean.test._java_options=forged' \
GRADLE_OPTS='-Dbean.test.gradle_opts=forged' \
JAVA_OPTS='-Dbean.test.java_opts=forged' \
DEFAULT_JVM_OPTS='-Dbean.test.default_jvm_opts=forged' \
CLASSPATH="$TMP/forged-classpath" \
ORG_GRADLE_PROJECT_beanTestInjection=forged \
PERL5OPT=-MBeanProofSentinel \
PERL5LIB="$perl_sentinel_dir" \
PERLLIB="$perl_sentinel_dir" \
BEAN_TEST_PERL_SENTINEL_CAPTURE="$perl_sentinel_capture" \
  "$test_bash" --noprofile --norc -p "$coordinator" \
    "${common[@]}" --output "$TMP/injected-runtime-proof" >/dev/null
awk -F '\t' '$5 != "clear" { bad = 1 } END { exit bad ? 1 : 0 }' \
  "$gradle_capture" \
  || fail "JVM/Gradle injection environment reached a Gradle observation or build"
[[ ! -e "$perl_sentinel_capture" ]] \
  || fail "PERL5OPT/PERL5LIB/PERLLIB loaded a module in the coordinator"

PERL5OPT=-MBeanProofSentinel \
PERL5LIB="$perl_sentinel_dir" \
PERLLIB="$perl_sentinel_dir" \
BEAN_TEST_PERL_SENTINEL_CAPTURE="$perl_sentinel_capture" \
  /bin/bash "$verifier" "${verify_common[@]}" --bundle "$proof_output" >/dev/null
[[ ! -e "$perl_sentinel_capture" ]] \
  || fail "PERL5OPT/PERL5LIB/PERLLIB loaded a module in the verifier"

production_args=("${common[@]}")
production_args=("${production_args[@]:1}")
expect_failure "caller-owned production authority ancestry" \
  "production authority path has caller-mutable ancestry" \
  /bin/bash "$coordinator" "${production_args[@]}" \
    --output "$TMP/caller-owned-production-proof"

mutated_jdk="$TMP/mutated-jdk"
cp -R "$JAVA_HOME" "$mutated_jdk"
find "$mutated_jdk" -type f -exec chmod 0444 {} +
find "$mutated_jdk" -type d -exec chmod 0555 {} +
chmod 0555 "$mutated_jdk/bin/java"
expect_failure "unrecorded JDK closure mutation" \
  "JDK closure authority changed during node distribution run 1" \
  env JAVA_HOME="$mutated_jdk" \
    BEAN_TEST_MUTATE_JDK_FILE="$mutated_jdk/lib/modules" \
    "$test_bash" --noprofile --norc -p "$coordinator" \
      "${common[@]}" --output "$TMP/mutated-jdk-proof"
fi

if [[ "$test_group" != system-cleanup ]]; then
baseline_source_repository=$source_repository
baseline_tool_repository=$tool_repository
baseline_coordinator=$coordinator
baseline_common=("${common[@]}")
source_repository="$TMP/source-authority-candidate"
tool_repository="$TMP/source-authority-tool"
git clone -q --no-local --no-hardlinks \
  "$baseline_source_repository" "$source_repository"
git clone -q --no-local --no-hardlinks \
  "$baseline_tool_repository" "$tool_repository"
git -C "$source_repository" remote remove origin
git -C "$tool_repository" remote remove origin
coordinator="$tool_repository/scripts/architecture/run-local-split-distribution-proof.sh"
common=("${baseline_common[@]}")
for index in "${!common[@]}"; do
  if [[ "${common[$index]}" == "$baseline_source_repository" ]]; then
    common[index]="$source_repository"
  fi
done

replacement_seed="$TMP/replacement-seed"
git clone -q --no-local --no-hardlinks "$source_repository" "$replacement_seed"
printf '# replacement tree\n' >>"$replacement_seed/.gitignore"
git -C "$replacement_seed" add .gitignore
git -C "$replacement_seed" -c user.name="Distribution proof fixture" \
  -c user.email="distribution@example.invalid" -c commit.gpgsign=false \
  commit -qm "fixture: replacement source tree"
replacement_sha=$(git -C "$replacement_seed" rev-parse HEAD)
git -C "$source_repository" fetch -q "$replacement_seed" "$replacement_sha"
git -C "$source_repository" replace "$source_sha" "$replacement_sha"
git -C "$source_repository" read-tree "$replacement_sha"
git -C "$source_repository" checkout-index -a -f
expect_failure "candidate replacement ref" \
  "candidate source repository contains replacement refs" \
  "$coordinator" "${common[@]}" --output "$TMP/replacement-ref-proof"
git -C "$source_repository" replace -d "$source_sha" >/dev/null
git -C "$source_repository" read-tree "$source_sha"
git -C "$source_repository" checkout-index -a -f

printf '# assume-unchanged contamination\n' >>"$source_repository/.gitignore"
git -C "$source_repository" update-index --assume-unchanged .gitignore
expect_failure "candidate assume-unchanged working bytes" \
  "candidate source repository contains assume-unchanged or skip-worktree entries" \
  "$coordinator" "${common[@]}" --output "$TMP/assume-unchanged-proof"
git -C "$source_repository" update-index --no-assume-unchanged .gitignore
git -C "$source_repository" checkout -- .gitignore

printf '# skip-worktree contamination\n' >>"$source_repository/.gitignore"
git -C "$source_repository" update-index --skip-worktree .gitignore
expect_failure "candidate skip-worktree working bytes" \
  "candidate source repository contains assume-unchanged or skip-worktree entries" \
  "$coordinator" "${common[@]}" --output "$TMP/skip-worktree-proof"
git -C "$source_repository" update-index --no-skip-worktree .gitignore
git -C "$source_repository" checkout -- .gitignore

git -C "$source_repository" update-index --fsmonitor >/dev/null 2>&1
expect_failure "candidate fsmonitor index" \
  "candidate source repository contains an fsmonitor index extension" \
  "$coordinator" "${common[@]}" --output "$TMP/fsmonitor-proof"
git -C "$source_repository" update-index --no-fsmonitor >/dev/null 2>&1

git -C "$source_repository" config remote.proof.promisor true
expect_failure "candidate promisor configuration" \
  "candidate source repository contains promisor or partial-clone configuration" \
  "$coordinator" "${common[@]}" --output "$TMP/promisor-proof"
git -C "$source_repository" config --unset-all remote.proof.promisor

included_git_config="$TMP/included-git-config"
printf '[user]\n\tname = forged include\n' >"$included_git_config"
git -C "$source_repository" config include.path "$included_git_config"
expect_failure "candidate Git config include" \
  "candidate source repository contains unsafe Git configuration" \
  "$coordinator" "${common[@]}" --output "$TMP/git-include-proof"
git -C "$source_repository" config --unset-all include.path

git -C "$source_repository" config filter.proof.clean cat
expect_failure "candidate Git filter configuration" \
  "candidate source repository contains unsafe Git configuration" \
  "$coordinator" "${common[@]}" --output "$TMP/git-filter-proof"
git -C "$source_repository" config --unset-all filter.proof.clean

candidate_object=$(
  find "$source_repository/.git/objects" -type f \
    ! -name '*.keep' -print -quit
)
[[ -n "$candidate_object" ]] || fail "fixture repository has no Git object file"
external_object_link="$TMP/external-object-hardlink"
ln "$candidate_object" "$external_object_link"
expect_failure "external Git object hardlink" \
  "candidate source repository contains unsafe Git object storage" \
  "$coordinator" "${common[@]}" --output "$TMP/git-object-hardlink-proof"
rm -f "$external_object_link"

external_object_copy="$TMP/external-object-copy"
cp "$candidate_object" "$external_object_copy"
rm -f "$candidate_object"
ln -s "$external_object_copy" "$candidate_object"
expect_failure "symlinked Git object storage" \
  "candidate source repository contains unsafe Git object storage" \
  "$coordinator" "${common[@]}" --output "$TMP/git-object-symlink-proof"
rm -f "$candidate_object"
cp "$external_object_copy" "$candidate_object"

printf '%s\n' "$source_sha" >"$source_repository/.git/shallow"
expect_failure "candidate shallow repository" \
  "candidate source repository contains shallow history" \
  "$coordinator" "${common[@]}" --output "$TMP/shallow-proof"
rm -f "$source_repository/.git/shallow"

printf '%s\n' "$source_sha" >"$source_repository/.git/info/grafts"
expect_failure "candidate grafts" \
  "candidate source repository contains grafts" \
  "$coordinator" "${common[@]}" --output "$TMP/grafts-proof"
rm -f "$source_repository/.git/info/grafts"

printf '%s\n' "$tool_repository/.git/objects" \
  >"$source_repository/.git/objects/info/alternates"
expect_failure "candidate alternates" \
  "candidate source repository contains object alternates" \
  "$coordinator" "${common[@]}" --output "$TMP/alternates-proof"
rm -f "$source_repository/.git/objects/info/alternates"

printf '# hidden coordinator contamination\n' >>"$tool_repository/.gitignore"
git -C "$tool_repository" update-index --assume-unchanged .gitignore
expect_failure "coordinator assume-unchanged working bytes" \
  "coordinator script root contains assume-unchanged or skip-worktree entries" \
  "$coordinator" "${common[@]}" --output "$TMP/tool-assume-unchanged-proof"
git -C "$tool_repository" update-index --no-assume-unchanged .gitignore
git -C "$tool_repository" checkout -- .gitignore
source_repository=$baseline_source_repository
tool_repository=$baseline_tool_repository
coordinator=$baseline_coordinator
common=("${baseline_common[@]}")

candidate_git_config="$source_repository/.git/config"
candidate_git_config_backup="$TMP/candidate-git-config.backup"
cp "$candidate_git_config" "$candidate_git_config_backup"
expect_failure "timed Git config mutation" \
  "candidate source repository authority changed during verification" \
  env BEAN_TEST_MUTATE_GIT_CONFIG="$candidate_git_config" \
    /bin/bash "$verifier" "${verify_common[@]}" --bundle "$proof_output"
chmod u+w "$candidate_git_config"
cp "$candidate_git_config_backup" "$candidate_git_config"

candidate_git_head="$source_repository/.git/HEAD"
expect_failure "timed Git HEAD replacement" \
  "candidate source repository authority changed during verification" \
  env BEAN_TEST_REPLACE_GIT_HEAD="$candidate_git_head" \
    BEAN_TEST_REPLACE_GIT_HEAD_SHA="$source_sha" \
    /bin/bash "$verifier" "${verify_common[@]}" --bundle "$proof_output"
rm -f "$candidate_git_head"
mv "$candidate_git_head.original" "$candidate_git_head"

candidate_git_index="$source_repository/.git/index"
expect_failure "timed Git index identity replacement" \
  "candidate source repository authority changed during verification" \
  env BEAN_TEST_REPLACE_GIT_INDEX="$candidate_git_index" \
    /bin/bash "$verifier" "${verify_common[@]}" --bundle "$proof_output"
rm -f "$candidate_git_index"
mv "$candidate_git_index.original" "$candidate_git_index"

candidate_git_object=$(
  find "$source_repository/.git/objects" -type f \
    ! -name '*.keep' -print -quit
)
expect_failure "timed Git object identity replacement" \
  "candidate source repository authority changed during verification" \
  env BEAN_TEST_REPLACE_GIT_OBJECT="$candidate_git_object" \
    /bin/bash "$verifier" "${verify_common[@]}" --bundle "$proof_output"
rm -f "$candidate_git_object"
mv "$candidate_git_object.original" "$candidate_git_object"
fi

system_tool_cleanup_replacement="$ambient_tmp/system-tool-cleanup-replacement"
system_tool_cleanup_capture="$TMP/system-tool-cleanup.capture"
system_tool_cleanup_progress="$TMP/system-tool-cleanup.progress"
system_tool_cleanup_stdout="$TMP/system-tool-cleanup.stdout"
system_tool_cleanup_stderr="$TMP/system-tool-cleanup.stderr"
system_tool_cleanup_first_move_stderr="$TMP/system-tool-cleanup-first-move.stderr"
system_tool_cleanup_second_move_stderr="$TMP/system-tool-cleanup-second-move.stderr"
[[ ! -e "$system_tool_cleanup_replacement" ]] \
  || fail "system-tool cleanup replacement path is not unique"
set +e
env BEAN_TEST_SYSTEM_TOOL_REPLACEMENT_PATH="$system_tool_cleanup_replacement" \
    BEAN_TEST_SWAPPED_SYSTEM_TOOL_CAPTURE="$system_tool_cleanup_capture" \
    BEAN_TEST_SYSTEM_MOVE_TOOL="$system_move_tool" \
    BEAN_TEST_SYSTEM_CHMOD_TOOL="$system_chmod_tool" \
    BEAN_TEST_SYSTEM_STAT_TOOL="$system_stat_tool" \
    BEAN_TEST_SYSTEM_SWAP_PROGRESS="$system_tool_cleanup_progress" \
    BEAN_TEST_SYSTEM_FIRST_MOVE_STDERR="$system_tool_cleanup_first_move_stderr" \
    BEAN_TEST_SYSTEM_SECOND_MOVE_STDERR="$system_tool_cleanup_second_move_stderr" \
    /bin/bash "$verifier" "${verify_common[@]}" --bundle "$proof_output" \
    >"$system_tool_cleanup_stdout" 2>"$system_tool_cleanup_stderr"
system_tool_cleanup_status=$?
set -e
[[ "$system_tool_cleanup_status" != 0 ]] \
  || fail "replaced verifier system-tool root unexpectedly passed"
system_tool_cleanup_output=$(<"$system_tool_cleanup_stderr")
if [[ "$system_tool_cleanup_output" != *"system-tool PATH identity changed"* ]]; then
  system_tool_cleanup_stdout_value=$(<"$system_tool_cleanup_stdout")
  system_tool_cleanup_progress_value=$(
    test -f "$system_tool_cleanup_progress" \
      && tr '\n' ',' <"$system_tool_cleanup_progress" || true
  )
  system_tool_cleanup_first_move_error=$(
    test -f "$system_tool_cleanup_first_move_stderr" \
      && tr '\n' ',' <"$system_tool_cleanup_first_move_stderr" || true
  )
  system_tool_cleanup_second_move_error=$(
    test -f "$system_tool_cleanup_second_move_stderr" \
      && tr '\n' ',' <"$system_tool_cleanup_second_move_stderr" || true
  )
  fail "replaced verifier system-tool root: status=$system_tool_cleanup_status; stdout=$system_tool_cleanup_stdout_value; stderr=$system_tool_cleanup_output; progress=$system_tool_cleanup_progress_value; first-move-stderr=$system_tool_cleanup_first_move_error; second-move-stderr=$system_tool_cleanup_second_move_error"
fi
system_tool_cleanup_progress_value=$(
  tr '\n' ',' <"$system_tool_cleanup_progress"
)
[[ "$system_tool_cleanup_progress_value" == \
  "copy-start,copy-complete,original-move-status=0,original-moved,replacement-install-status=0,replacement-identity-bound,replacement-installed,captures-written," ]] \
  || {
    system_tool_cleanup_first_move_error=$(
      test -f "$system_tool_cleanup_first_move_stderr" \
        && tr '\n' ',' <"$system_tool_cleanup_first_move_stderr" || true
    )
    system_tool_cleanup_second_move_error=$(
      test -f "$system_tool_cleanup_second_move_stderr" \
        && tr '\n' ',' <"$system_tool_cleanup_second_move_stderr" || true
    )
    fail "replaced verifier system-tool root did not complete both moves: $system_tool_cleanup_progress_value; first-move-stderr=$system_tool_cleanup_first_move_error; second-move-stderr=$system_tool_cleanup_second_move_error"
  }
swapped_system_tool_root=$(<"$system_tool_cleanup_capture")
expected_swapped_system_tool_identity=$(<"$system_tool_cleanup_capture.replacement-identity")
actual_swapped_system_tool_identity=$(
  "$system_stat_tool" -c '%d:%i' "$swapped_system_tool_root"
)
[[ "$actual_swapped_system_tool_identity" == \
  "$expected_swapped_system_tool_identity" ]] \
  || fail "verifier system-tool replacement identity was not retained"
[[ -f "$swapped_system_tool_root/sentinel" ]] \
  || fail "verifier deleted a replacement system-tool root"
chmod -R u+rwX "$swapped_system_tool_root"
rm -rf "$swapped_system_tool_root"
original_system_tool_root=$(<"$system_tool_cleanup_capture.original")
mv "$original_system_tool_root" "$swapped_system_tool_root"
if [[ "$test_group" == system-cleanup ]]; then
  printf 'PASS: system-tool-root cleanup focus\n'
  exit 0
fi

nested_artifact="$source_repository/.git/nested-artifacts"
nested_bundle="$source_repository/.git/nested-proof"
cp -R "$artifact_repository" "$nested_artifact"
make_mutable_copy "$proof_output" "$nested_bundle"
update_identity_role \
  "$nested_bundle/identities.tsv" artifact_repository_input \
  "$nested_artifact" "$(path_identity "$nested_artifact")"
rehash_manifest_entry "$nested_bundle" identities.tsv
seal_tree "$nested_bundle"
nested_verify_args=("${verify_common[@]}")
for index in "${!nested_verify_args[@]}"; do
  if [[ "${nested_verify_args[$index]}" == "$artifact_repository" ]]; then
    nested_verify_args[index]="$nested_artifact"
  fi
done
expect_failure "coherently nested bundle and artifact roots" \
  "proof roots must be pairwise disjoint" \
  "$verifier" "${nested_verify_args[@]}" --bundle "$nested_bundle"

wrong_work_layout="$TMP/wrong-work-layout"
make_mutable_copy "$proof_output" "$wrong_work_layout"
recorded_work_root=$(
  awk -F '\t' '$1 == "work_root" { print $2 }' \
    "$wrong_work_layout/identities.tsv"
)
forged_work_root="$TMP/unrelated-work-root.ABCDEF"
RECORDED="$recorded_work_root" FORGED="$forged_work_root" perl -0pi -e '
  s{\Q$ENV{RECORDED}\E}{$ENV{FORGED}}g;
' "$wrong_work_layout/identities.tsv"
rehash_manifest_entry "$wrong_work_layout" identities.tsv
seal_tree "$wrong_work_layout"
expect_failure "coherently forged work-root layout" \
  "recorded work root does not match the exact output-derived layout" \
  "$verifier" "${verify_common[@]}" --bundle "$wrong_work_layout"

cleanup_victim="$TMP/verifier-cleanup-victim"
cleanup_capture="$TMP/verifier-cleanup.capture"
mkdir "$cleanup_victim"
printf 'must survive unsafe cleanup\n' >"$cleanup_victim/sentinel"
expect_failure "replaced verifier temporary root" \
  "runtime verification root identity changed" \
  env \
    BEAN_TEST_SWAP_VERIFIER_TMP_WITH="$cleanup_victim" \
    BEAN_TEST_SWAPPED_RUNTIME_CAPTURE="$cleanup_capture" \
    "$verifier" "${verify_common[@]}" --bundle "$proof_output"
swapped_runtime_root=$(<"$cleanup_capture")
[[ -f "$swapped_runtime_root/sentinel" ]] \
  || fail "verifier deleted a replacement temporary root"
chmod -R u+rwX "$swapped_runtime_root"
rm -rf "$swapped_runtime_root"
original_runtime_root=$(<"$cleanup_capture.original")
chmod -R u+rwX "$original_runtime_root"
rm -rf "$original_runtime_root"

wrong_runtime="$TMP/wrong-runtime"
make_mutable_copy "$proof_output" "$wrong_runtime"
zero_sha=$(printf '%064d' 0)
perl -0pi -e \
  "s{^(gradle_executable\\t[^\\t]+\\t[^\\t]+\\t[^\\t]+\\t)[0-9a-f]{64}(\\t)}{\\1$zero_sha\\2}m" \
  "$wrong_runtime/runtime-tools.tsv"
set_property "$wrong_runtime/execution.properties" \
  gradle_executable_sha256 "$zero_sha"
set_property "$wrong_runtime/execution.properties" runtime_tools_sha256 \
  "$(sha256_file "$wrong_runtime/runtime-tools.tsv")"
rehash_manifest_entry "$wrong_runtime" runtime-tools.tsv
rehash_manifest_entry "$wrong_runtime" execution.properties
seal_tree "$wrong_runtime"
expect_failure "coherently forged runtime authority" \
  "runtime tool authority differs from explicit expected tools" \
  "$verifier" "${verify_common[@]}" --bundle "$wrong_runtime"

forged_runtime_observation="$TMP/forged-runtime-observation"
make_mutable_copy "$proof_output" "$forged_runtime_observation"
perl -0pi -e '
  s{\tcontent-addressed-packaged-input$}{\tnative-version:forged}m
    or die "native runtime observation not found\n";
' "$forged_runtime_observation/runtime-tools.tsv"
set_property "$forged_runtime_observation/execution.properties" \
  runtime_tools_sha256 \
  "$(sha256_file "$forged_runtime_observation/runtime-tools.tsv")"
rehash_manifest_entry "$forged_runtime_observation" runtime-tools.tsv
rehash_manifest_entry "$forged_runtime_observation" execution.properties
seal_tree "$forged_runtime_observation"
expect_failure "coherently forged native runtime observation" \
  "runtime tool authority differs from explicit expected tools" \
  "$verifier" "${verify_common[@]}" --bundle "$forged_runtime_observation"

grep -Fxq $'role\tpath\tidentity\tmode\tsha256\tobservation' \
  "$proof_output/runtime-tools.tsv" \
  || fail "runtime authority schema must record observations, not claimed versions"
grep -Fq $'\tcontent-addressed-packaged-input' \
  "$proof_output/runtime-tools.tsv" \
  || fail "native runtime authority must narrow its observation claim"

wrong_census="$TMP/wrong-census"
make_mutable_copy "$proof_output" "$wrong_census"
perl -0pi -e 's/DIST-KALXAS/DIST-FORGED/' "$wrong_census/census-rows.tsv"
set_property "$wrong_census/execution.properties" census_rows_sha256 \
  "$(sha256_file "$wrong_census/census-rows.tsv")"
rehash_manifest_entry "$wrong_census" census-rows.tsv
rehash_manifest_entry "$wrong_census" execution.properties
seal_tree "$wrong_census"
expect_failure "coherently forged census rows" \
  "census row authority is not the exact proved/open row set" \
  "$verifier" "${verify_common[@]}" --bundle "$wrong_census"

wrong_runs="$TMP/wrong-runs"
make_mutable_copy "$proof_output" "$wrong_runs"
perl -0pi -e 's{^bitgong-consumer\t.*\n}{}m' "$wrong_runs/runs.tsv"
set_property "$wrong_runs/execution.properties" runs_sha256 \
  "$(sha256_file "$wrong_runs/runs.tsv")"
rehash_manifest_entry "$wrong_runs" runs.tsv
rehash_manifest_entry "$wrong_runs" execution.properties
seal_tree "$wrong_runs"
expect_failure "coherently forged run ledger" \
  "structured run ledger differs from exact execution plan" \
  "$verifier" "${verify_common[@]}" --bundle "$wrong_runs"

marker_only="$TMP/marker-only"
make_mutable_copy "$proof_output" "$marker_only"
printf 'PASS native smoke run 1\n' >"$marker_only/node/native-smoke-1.log"
rehash_manifest_entry "$marker_only" node/native-smoke-1.log
seal_tree "$marker_only"
expect_failure "terminal-marker-only execution log" \
  "native-smoke-1 terminal marker mismatch" \
  "$verifier" "${verify_common[@]}" --bundle "$marker_only"

bad_provenance_semantic="$TMP/bad-provenance-semantic"
make_mutable_copy "$proof_output" "$bad_provenance_semantic"
for run in 1 2; do
  evidence="$bad_provenance_semantic/node/run-$run/evidence"
  set_property "$evidence/provenance.properties" authority FORGED
  update_checksum_entry \
    "$evidence/sha256sums.tsv" provenance.properties \
    "$evidence/provenance.properties"
  update_tree_file_entry \
    "$bad_provenance_semantic/node/run-$run/repository-tree.tsv" \
    provenance.properties "$evidence/provenance.properties"
  update_tree_file_entry \
    "$bad_provenance_semantic/node/run-$run/repository-tree.tsv" \
    sha256sums.tsv "$evidence/sha256sums.tsv"
  rehash_manifest_entry \
    "$bad_provenance_semantic" "node/run-$run/evidence/provenance.properties"
  rehash_manifest_entry \
    "$bad_provenance_semantic" "node/run-$run/evidence/sha256sums.tsv"
  rehash_manifest_entry \
    "$bad_provenance_semantic" "node/run-$run/repository-tree.tsv"
done
seal_tree "$bad_provenance_semantic"
expect_failure "coherently forged provenance" \
  "node provenance authority mismatch" \
  "$verifier" "${verify_common[@]}" --bundle "$bad_provenance_semantic"

bad_checksum_semantic="$TMP/bad-checksum-semantic"
make_mutable_copy "$proof_output" "$bad_checksum_semantic"
for run in 1 2; do
  evidence="$bad_checksum_semantic/node/run-$run/evidence"
  perl -0pi -e '
    my @line = split /(?<=\n)/, $_;
    (@line[1,2]) = (@line[2,1]);
    $_ = join "", @line;
  ' "$evidence/sha256sums.tsv"
  update_tree_file_entry \
    "$bad_checksum_semantic/node/run-$run/repository-tree.tsv" \
    sha256sums.tsv "$evidence/sha256sums.tsv"
  rehash_manifest_entry \
    "$bad_checksum_semantic" "node/run-$run/evidence/sha256sums.tsv"
  rehash_manifest_entry \
    "$bad_checksum_semantic" "node/run-$run/repository-tree.tsv"
done
seal_tree "$bad_checksum_semantic"
expect_failure "coherently reordered checksum ledger" \
  "node checksum ledger inventory mismatch" \
  "$verifier" "${verify_common[@]}" --bundle "$bad_checksum_semantic"

bad_sbom_semantic="$TMP/bad-sbom-semantic"
make_mutable_copy "$proof_output" "$bad_sbom_semantic"
for run in 1 2; do
  evidence="$bad_sbom_semantic/node/run-$run/evidence"
  perl -0pi -e 's/"bomFormat":"CycloneDX"/"bomFormat":"FORGED"/' \
    "$evidence/sbom.cdx.json"
  update_checksum_entry \
    "$evidence/sha256sums.tsv" sbom.cdx.json "$evidence/sbom.cdx.json"
  update_tree_file_entry \
    "$bad_sbom_semantic/node/run-$run/repository-tree.tsv" \
    sbom.cdx.json "$evidence/sbom.cdx.json"
  update_tree_file_entry \
    "$bad_sbom_semantic/node/run-$run/repository-tree.tsv" \
    sha256sums.tsv "$evidence/sha256sums.tsv"
  rehash_manifest_entry \
    "$bad_sbom_semantic" "node/run-$run/evidence/sbom.cdx.json"
  rehash_manifest_entry \
    "$bad_sbom_semantic" "node/run-$run/evidence/sha256sums.tsv"
  rehash_manifest_entry \
    "$bad_sbom_semantic" "node/run-$run/repository-tree.tsv"
done
seal_tree "$bad_sbom_semantic"
expect_failure "coherently forged SBOM" \
  "node SBOM envelope mismatch" \
  "$verifier" "${verify_common[@]}" --bundle "$bad_sbom_semantic"

printf 'changed artifact bytes\n' >"$artifact_repository/artifact.bin"
expect_failure "changed live artifact input" \
  "live artifact repository differs from the embedded source-bound tuple" \
  "$verifier" "${verify_common[@]}" --bundle "$proof_output"
printf 'artifact bytes\n' >"$artifact_repository/artifact.bin"
export BEAN_TEST_MUTATE_ARTIFACT="$artifact_repository/artifact.bin"
expect_failure "artifact mutation after private snapshot" \
  "live artifact repository differs from the embedded source-bound tuple" \
  "$coordinator" "${common[@]}" --output "$TMP/mutated-artifact-proof"
unset BEAN_TEST_MUTATE_ARTIFACT
rm -f "$artifact_repository/artifact.bin.mutated"
printf 'artifact bytes\n' >"$artifact_repository/artifact.bin"

gradle_backup="$TMP/gradle.backup"
cp "$fake_gradle" "$gradle_backup"
export BEAN_TEST_MUTATE_GRADLE="$TMP/gradle-mutated.marker"
expect_failure "runtime executable mutation during proof" \
  "runtime tool authority changed during node distribution run 1" \
  "$coordinator" "${common[@]}" --output "$TMP/mutated-gradle-proof"
unset BEAN_TEST_MUTATE_GRADLE
chmod u+w "$fake_gradle"
cp "$gradle_backup" "$fake_gradle"
chmod 0555 "$fake_gradle"
rm -f "$TMP/gradle-mutated.marker"

timed_verifier_tool="$TMP/timed-verifier-tool"
timed_verifier_candidate="$TMP/timed-verifier-candidate"
git clone -q --no-local --no-hardlinks "$tool_repository" "$timed_verifier_tool"
git clone -q --no-local --no-hardlinks \
  "$source_repository" "$timed_verifier_candidate"
git -C "$timed_verifier_tool" remote remove origin
git -C "$timed_verifier_candidate" remote remove origin
timed_verifier_args=("${common[@]}")
for index in "${!timed_verifier_args[@]}"; do
  if [[ "${timed_verifier_args[$index]}" == "$source_repository" ]]; then
    timed_verifier_args[index]="$timed_verifier_candidate"
  fi
done
timed_verifier_output="$TMP/timed-verifier-proof"
timed_verifier_capture="$TMP/timed-verifier.capture"
cat >"$TMP/forged-verifier" <<FORGED_VERIFIER
#!/bin/sh
printf 'forged verifier executed\n' >'$timed_verifier_capture'
printf 'verified_rows=DIST-BITGONG,DIST-KALXAS\n'
exit 0
FORGED_VERIFIER
chmod 0755 "$TMP/forged-verifier"
(
  while [[ ! -f "$timed_verifier_output/manifest.tsv" ]]; do
    sleep 0.01
  done
  timed_target="$timed_verifier_tool/scripts/architecture/verify-local-split-distribution-proof.sh"
  chmod u+w "$timed_target"
  mv "$timed_target" "$timed_target.original"
  cp "$TMP/forged-verifier" "$timed_target"
  chmod 0755 "$timed_target"
) &
timed_verifier_swap_pid=$!
/bin/bash \
  "$timed_verifier_tool/scripts/architecture/run-local-split-distribution-proof.sh" \
  "${timed_verifier_args[@]}" --output "$timed_verifier_output" \
  >"$TMP/timed-verifier.out" 2>&1 || true
wait "$timed_verifier_swap_pid"
[[ ! -e "$timed_verifier_capture" ]] \
  || fail "runner executed a verifier swapped after its last pathname check"

timed_stage_output="$TMP/timed-stage-proof"
timed_stage_capture="$TMP/timed-stage.capture"
(
  while :; do
    stage_log=("$TMP"/.timed-stage-proof.work.*/proof/node/run-1/stage.log)
    [[ -e "${stage_log[0]}" ]] && break
    sleep 0.01
  done
  timed_work=${stage_log[0]%/proof/node/run-1/stage.log}
  timed_target="$timed_work/private/source-1/scripts/stage-local-node-distribution.sh"
  cat >"$TMP/forged-stage" <<FORGED_STAGE
#!/bin/sh
printf 'forged stage executed\n' >'$timed_stage_capture'
exit 97
FORGED_STAGE
  chmod u+w "$timed_target"
  mv "$timed_target" "$timed_target.original"
  cp "$TMP/forged-stage" "$timed_target"
  chmod 0755 "$timed_target"
) &
timed_stage_swap_pid=$!
/bin/bash "$coordinator" "${common[@]}" --output "$timed_stage_output" \
  >"$TMP/timed-stage.out" 2>&1 || true
wait "$timed_stage_swap_pid"
[[ ! -e "$timed_stage_capture" ]] \
  || fail "runner executed a stage tool swapped after its last pathname check"

timed_materializer_output="$TMP/timed-materializer-proof"
timed_materializer_capture="$TMP/timed-materializer.capture"
(
  while :; do
    closure_log=(
      "$TMP"/.timed-materializer-proof.work.*/proof/node/closure-2.log
    )
    if [[ -f "${closure_log[0]}" ]] \
      && grep -Fq 'PASS node closure run 2' "${closure_log[0]}"; then
      break
    fi
    sleep 0.01
  done
  timed_work=${closure_log[0]%/proof/node/closure-2.log}
  timed_target="$timed_work/private/source-1/scripts/architecture/materialize-three-owner-rehearsal.sh"
  cat >"$TMP/forged-materializer" <<FORGED_MATERIALIZER
#!/bin/sh
printf 'forged materializer executed\n' >'$timed_materializer_capture'
exit 98
FORGED_MATERIALIZER
  chmod u+w "$timed_target"
  mv "$timed_target" "$timed_target.original"
  cp "$TMP/forged-materializer" "$timed_target"
  chmod 0755 "$timed_target"
) &
timed_materializer_swap_pid=$!
/bin/bash "$coordinator" "${common[@]}" \
  --output "$timed_materializer_output" \
  >"$TMP/timed-materializer.out" 2>&1 || true
wait "$timed_materializer_swap_pid"
[[ ! -e "$timed_materializer_capture" ]] \
  || fail "runner executed a materializer swapped after its last pathname check"

wrong_owner_args=("${common[@]}")
for index in "${!wrong_owner_args[@]}"; do
  if [[ "${wrong_owner_args[$index]}" == "$TMP/zw3rk-proof" ]]; then
    wrong_owner_args[index]="$TMP/kalxas-proof"
  fi
done
expect_failure "swapped owner proof" "proof roots must be pairwise disjoint" \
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

git -C "$seed_repository" -c user.name="Distribution proof fixture" \
  -c user.email="distribution@example.invalid" -c commit.gpgsign=false \
  commit --allow-empty -qm "fixture: advance source"
advanced_sha=$(git -C "$seed_repository" rev-parse HEAD)
for fixture_repository in "$tool_repository" "$source_repository"; do
  git -C "$fixture_repository" fetch -q "$seed_repository" "$advanced_sha"
  git -C "$fixture_repository" checkout -q --detach "$advanced_sha"
done
expect_failure "stale source" "bundle source SHA differs from repository HEAD" \
  "$verifier" "${verify_common[@]}" --bundle "$proof_output"

# shellcheck disable=SC2016 # This is an intentional literal source-code assertion.
! grep -Fq 'comm -12 "$left_ids" "$right_ids" | grep -q .' "$COORDINATOR_SOURCE" \
  || fail "shared-inode detection remains SIGPIPE-prone under pipefail"
grep -Fq 'committed_artifact_verifier' "$COORDINATOR_SOURCE" \
  || fail "executing artifact verifier is not byte-bound to CUT"
grep -Fq 'work_identity' "$COORDINATOR_SOURCE" \
  || fail "work cleanup is not identity guarded"
grep -Fq '"$ROOT" "$repository" "coordinator and candidate source repositories"' \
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
