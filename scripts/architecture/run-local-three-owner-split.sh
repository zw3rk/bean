#!/bin/bash -p
# Prepare and promote the authorized local three-owner split without pruning the zw3rk source tree.
set -euo pipefail
unset BASH_ENV ENV CDPATH GLOBIGNORE POSIXLY_CORRECT || true

bootstrap_trusted_path() {
  local caller_path=${PATH-}
  local trusted_path=/usr/bin:/bin
  local candidate physical ancestor
  while [[ -n "$caller_path" ]]; do
    if [[ "$caller_path" == *:* ]]; then
      candidate=${caller_path%%:*}
      caller_path=${caller_path#*:}
    else
      candidate=$caller_path
      caller_path=
    fi
    [[ "$candidate" == /* && ! -L "$candidate" && -d "$candidate" \
      && ! -w "$candidate" ]] || continue
    physical=$(cd "$candidate" 2>/dev/null && pwd -P) || continue
    [[ "$physical" == "$candidate" ]] || continue
    ancestor=$candidate
    while [[ "$ancestor" != / ]]; do
      [[ ! -L "$ancestor" && ! -w "$ancestor" ]] || {
        ancestor=
        break
      }
      ancestor=${ancestor%/*}
      [[ -n "$ancestor" ]] || ancestor=/
    done
    [[ "$ancestor" == / && ! -w / ]] || continue
    case ":$trusted_path:" in
      *":$candidate:"*) ;;
      *) trusted_path="$trusted_path:$candidate" ;;
    esac
  done
  PATH=$trusted_path
}

bootstrap_trusted_path
unset -f bootstrap_trusted_path
export PATH
hash -r
RUNNER_TRUSTED_PATH=$PATH

RUNNER_ARCHITECTURE_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
OWNER_PROOF_VERIFIER="$RUNNER_ARCHITECTURE_DIR/verify-owner-cold-proof-bundle.sh"

COMMAND=${1-}
[[ -n "$COMMAND" ]] && shift

PREPARE_STAGE=
PREPARE_CLEANUP=0

PUBLISH_ARCHIVE=
PUBLISH_SOURCE=
PUBLISH_KALXAS_TARGET=
PUBLISH_BITGONG_TARGET=
PUBLISH_KALXAS_STAGE=
PUBLISH_BITGONG_STAGE=
PUBLISH_KALXAS_INODE=
PUBLISH_BITGONG_INODE=
PUBLISH_KALXAS_HEAD=
PUBLISH_BITGONG_HEAD=
PUBLISH_KALXAS_TREE=
PUBLISH_BITGONG_TREE=
PUBLISH_KALXAS_MOVED=0
PUBLISH_BITGONG_MOVED=0
PUBLISH_SUCCESS=0
PUBLISH_MOVE_FAILED=0

ZW3RK_ARCHIVE=
ZW3RK_SOURCE=
ZW3RK_ARCHIVE_STAGE=
ZW3RK_PRUNE_TARGET=
ZW3RK_EXPECTED_INODE=
ZW3RK_EXPECTED_HEAD=
ZW3RK_EXPECTED_TREE=
ZW3RK_STAGE_MOVED=0
ZW3RK_STAGE_SUCCESS=0
ZW3RK_MOVE_FAILED=0
ZW3RK_VALIDATION_CAPTURE=
ZW3RK_VALIDATION_INODE=
ZW3RK_VALIDATION_SHA256=
ZW3RK_VALIDATION_EVIDENCE=
ZW3RK_VALIDATION_SHA_EVIDENCE=
ZW3RK_VALIDATION_SHA_CAPTURE=
ZW3RK_VALIDATION_SHA_INODE=
ZW3RK_VALIDATION_SHA_SHA256=

ARG_FIXTURE_MODE=0
ARG_SOURCE=
ARG_CUT_SHA=
ARG_ARTIFACT_REPOSITORY=
ARG_ARTIFACT_TUPLE=
ARG_LOCAL_SPLIT_ACCEPTANCE=
ARG_PROOF_TOOL_ROOT=
ARG_EXPECTED_GIT=
ARG_EXPECTED_GIT_FILTER_REPO=
ARG_EXPECTED_GITLEAKS=
ARG_EXPECTED_GRADLE=
ARG_EXPECTED_JAVA=
ARG_EXPECTED_CARGO=
ARG_EXPECTED_RUSTC=
ARG_EXPECTED_JAVA_HOME=
ARG_EXPECTED_LIBSODIUM=
ARG_EXPECTED_LIBBLST=
ARG_EXPECTED_LIBSECP256K1=
ARG_EXPECTED_GIT_IDENTITY=
ARG_EXPECTED_GIT_SHA256=
ARG_EXPECTED_GIT_FILTER_REPO_IDENTITY=
ARG_EXPECTED_GIT_FILTER_REPO_SHA256=
ARG_EXPECTED_GITLEAKS_IDENTITY=
ARG_EXPECTED_GITLEAKS_SHA256=
RUNNER_GIT_AUTHORITY_DIR=
RUNNER_GIT_AUTHORITY_IDENTITY=
RUNNER_GIT_CAPTURE_IDENTITY=
RUNNER_GIT_FILTER_REPO_CAPTURE_IDENTITY=
RUNNER_GITLEAKS_CAPTURE_IDENTITY=
ARG_ZW3RK_NOTICE=
ARG_BITGONG_NOTICE=
ARG_KALXAS_NOTICE=
ARG_KALXAS_TARGET=
ARG_BITGONG_TARGET=
ARG_ARCHIVE=
ARG_ARCHIVE_AUTHORITY=
ARG_ZW3RK_OWNER_PROOF=
ARG_BITGONG_OWNER_PROOF=
ARG_KALXAS_OWNER_PROOF=
ARG_ZW3RK_PRUNE=
ARG_PRUNE_AUTHORITY=
ARG_DOWNSTREAM_VALIDATION=
ARG_PROTECTED_WWW_HEAD=

PRODUCTION_KALXAS_TARGET=/Users/angerman/Projects/kalxas/cardano-bean
PRODUCTION_BITGONG_TARGET=/Users/angerman/Projects/bitgongjakso/cardano-bean
PROTECTED_BITGONG_WWW=/Users/angerman/Projects/bitgongjakso/www

usage() {
  cat <<'EOF'
usage:
  run-local-three-owner-split.sh prepare [--fixture-mode]
    --source-repository ABSOLUTELY_CLEAN_GIT_DIR --cut-sha FULL_SHA
    --artifact-repository ABSOLUTE_DIR --artifact-tuple ABSOLUTE_FILE
    --local-split-acceptance-bundle ABSOLUTE_IMMUTABLE_DIR
    --proof-tool-root CLEAN_EXACT_SHA_GIT_DIR
    --expected-git IMMUTABLE_EXECUTABLE
    --expected-git-filter-repo IMMUTABLE_EXECUTABLE
    --expected-gitleaks IMMUTABLE_EXECUTABLE
    --expected-gradle IMMUTABLE_EXECUTABLE
    --expected-java IMMUTABLE_EXECUTABLE
    --expected-cargo IMMUTABLE_EXECUTABLE
    --expected-rustc IMMUTABLE_EXECUTABLE
    --expected-java-home IMMUTABLE_JDK
    --expected-libsodium DIRECTORY --expected-libblst DIRECTORY
    --expected-libsecp256k1 DIRECTORY
    --zw3rk-notice ABSOLUTE_FILE --bitgongjakso-notice ABSOLUTE_FILE
    --kalxas-notice ABSOLUTE_FILE
    --kalxas-target ABSENT_ABSOLUTE_PATH
    --bitgongjakso-target ABSENT_ABSOLUTE_PATH
    --coordinator-archive ABSENT_ABSOLUTE_PATH
    --coordinator-archive-authority ABSOLUTE_PRIVATE_FILE
    --zw3rk-owner-proof-bundle ABSOLUTE_IMMUTABLE_DIR
    --bitgongjakso-owner-proof-bundle ABSOLUTE_IMMUTABLE_DIR
    --kalxas-owner-proof-bundle ABSOLUTE_IMMUTABLE_DIR
    --zw3rk-prune-staging ABSENT_ABSOLUTE_PATH
    --zw3rk-prune-authority ABSOLUTE_FILE

  run-local-three-owner-split.sh publish-downstream [--fixture-mode]
    (the same explicit authority options as prepare)

  run-local-three-owner-split.sh stage-zw3rk-prune [--fixture-mode]
    (the same explicit authority options as prepare)
    --downstream-validation ABSOLUTE_FILE

prepare creates one private coordinator archive and no final owner path. publish-downstream promotes
Kalxas then Bitgongjakso with catchable-failure rollback. stage-zw3rk-prune accepts an external
downstream-validation record and publishes only an zw3rk prune REHEARSAL. It never edits or prunes
the source repository, creates remotes, pushes, deploys, publishes artifacts, or moves credentials.

Cross-directory promotion is not one filesystem transaction and this runner does not fsync its
journal. Catchable failures and signals attempt exact-identity rollback. An interrupted journal
requires explicit-input revalidation and may require operator recovery.
EOF
}

fail() {
  printf 'local split runner: %s\n' "$*" >&2
  exit 1
}

sha256_file() {
  shasum -a 256 "$1" | awk '{print $1}'
}

contains_c0_or_del() {
  LC_ALL=C perl -e 'exit((shift // q{}) =~ /[\x00-\x1f\x7f]/ ? 0 : 1)' "$1"
}

reject_control_value() {
  local value=$1
  local label=$2
  if contains_c0_or_del "$value"; then
    fail "$label contains a C0 or DEL byte"
  fi
}

reject_recorded_path() {
  local path=$1
  local label=$2
  reject_control_value "$path" "$label"
  [[ "$path" != *"="* ]] \
    || fail "$label contains '=' and cannot be recorded canonically"
}

require_regular_file() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label must be an absolute path"
  reject_recorded_path "$path" "$label"
  [[ ! -L "$path" ]] || fail "$label must not be a symlink"
  [[ -f "$path" ]] || fail "$label must be a regular file"
  [[ -s "$path" ]] || fail "$label must not be empty"
}

canonical_existing_dir() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label must be an absolute path"
  reject_recorded_path "$path" "$label"
  [[ ! -L "$path" ]] || fail "$label must not be a symlink"
  [[ -d "$path" ]] || fail "$label must be an existing directory"
  (cd "$path" && pwd -P)
}

canonical_existing_regular_directory() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label must be an absolute path"
  reject_recorded_path "$path" "$label"
  [[ ! -L "$path" && -d "$path" ]] \
    || fail "$label must be an existing regular directory"
  (cd "$path" && pwd -P)
}

canonical_file() {
  local path=$1
  local label=$2
  require_regular_file "$path" "$label"
  local parent
  parent=$(cd "$(dirname "$path")" && pwd -P)
  printf '%s/%s\n' "$parent" "$(basename "$path")"
}

canonical_destination_path() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label must be an absolute path"
  reject_recorded_path "$path" "$label"
  local parent basename
  parent=$(cd "$(dirname "$path")" && pwd -P) \
    || fail "$label parent must exist"
  basename=$(basename "$path")
  [[ "$basename" != "." && "$basename" != ".." && -n "$basename" ]] \
    || fail "$label has an invalid basename"
  printf '%s/%s\n' "$parent" "$basename"
}

canonical_absent_path() {
  local path label canonical
  path=$1
  label=$2
  canonical=$(canonical_destination_path "$path" "$label")
  [[ ! -e "$canonical" && ! -L "$canonical" ]] \
    || fail "$label must be absent and not a symlink: $canonical"
  printf '%s\n' "$canonical"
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
  if ! LC_ALL=C perl -e '
    local $/;
    my $bytes = <>;
    exit($bytes =~ /[\x00-\x09\x0b\x0c\x0d\x0e-\x1f\x7f]/ ? 1 : 0);
  ' "$file"; then
    fail "$file contains a C0 or DEL byte"
  fi
  count=$(awk -F= -v key="$key" '$1 == key { count++ } END { print count + 0 }' "$file")
  [[ "$count" == 1 ]] || fail "$file must contain exactly one '$key' property"
  value=$(awk -F= -v key="$key" '$1 == key { sub(/^[^=]*=/, ""); print }' "$file")
  reject_control_value "$value" "$file property '$key'"
  printf '%s\n' "$value"
}

write_state() {
  local archive=$1
  local state=$2
  local plan="$archive/plan.properties"
  local temporary="$archive/.state.properties.tmp.$$"
  [[ -f "$plan" && ! -L "$plan" ]] \
    || fail "cannot write state without a regular plan"
  (
    umask 077
    printf 'state=%s\n' "$state"
    printf 'plan_sha256=%s\n' "$(sha256_file "$plan")"
    printf 'coordinator_archive_authority=%s\n' \
      "$(property "$plan" coordinator_archive_authority)"
    printf 'coordinator_archive_authority_sha256=%s\n' \
      "$(property "$plan" coordinator_archive_authority_sha256)"
    printf 'coordinator_archive_approved_path=%s\n' \
      "$(property "$plan" coordinator_archive_approved_path)"
  ) >"$temporary"
  mv "$temporary" "$archive/state.properties"
}

path_identity() {
  local path=$1
  local kind=$2
  perl -e '
    my ($path, $kind) = @ARGV;
    my @s = lstat($path);
    exit 1 unless @s && !-l _;
    exit 1 if $kind eq "file" && !-f _;
    exit 1 if $kind eq "directory" && !-d _;
    print "$s[0]:$s[1]\n";
  ' "$path" "$kind"
}

cleanup_git_authority() {
  if [[ -n "$RUNNER_GIT_AUTHORITY_DIR" ]]; then
    local expected_prefix=/tmp/bean-split-runner-git.
    [[ "$RUNNER_GIT_AUTHORITY_DIR" == "$expected_prefix"* \
      && "$RUNNER_GIT_AUTHORITY_DIR" != "$expected_prefix" \
      && ! -L "$RUNNER_GIT_AUTHORITY_DIR" \
      && -d "$RUNNER_GIT_AUTHORITY_DIR" ]] \
      || {
        printf '%s\n' \
          'local split runner: refusing to remove an invalid Git authority directory' >&2
        return 1
      }
    [[ "$(path_identity "$RUNNER_GIT_AUTHORITY_DIR" directory 2>/dev/null)" == \
      "$RUNNER_GIT_AUTHORITY_IDENTITY" ]] \
      || {
        printf '%s\n' \
          'local split runner: Git authority directory identity changed; preserved in place' >&2
        return 1
      }
    rm -rf -- "$RUNNER_GIT_AUTHORITY_DIR"
    RUNNER_GIT_AUTHORITY_DIR=
    RUNNER_GIT_AUTHORITY_IDENTITY=
    RUNNER_GIT_CAPTURE_IDENTITY=
    RUNNER_GIT_FILTER_REPO_CAPTURE_IDENTITY=
    RUNNER_GITLEAKS_CAPTURE_IDENTITY=
  fi
}

assert_git_authority_unchanged() {
  [[ -n "$ARG_EXPECTED_GIT_IDENTITY" && -n "$ARG_EXPECTED_GIT_SHA256" \
    && -n "$ARG_EXPECTED_GIT_FILTER_REPO_IDENTITY" \
    && -n "$ARG_EXPECTED_GIT_FILTER_REPO_SHA256" \
    && -n "$ARG_EXPECTED_GITLEAKS_IDENTITY" \
    && -n "$ARG_EXPECTED_GITLEAKS_SHA256" \
    && -n "$RUNNER_GIT_AUTHORITY_DIR" \
    && -f "$ARG_EXPECTED_GIT" && -x "$ARG_EXPECTED_GIT" \
    && ! -L "$ARG_EXPECTED_GIT" \
    && -f "$ARG_EXPECTED_GIT_FILTER_REPO" \
    && -x "$ARG_EXPECTED_GIT_FILTER_REPO" \
    && ! -L "$ARG_EXPECTED_GIT_FILTER_REPO" \
    && -f "$ARG_EXPECTED_GITLEAKS" && -x "$ARG_EXPECTED_GITLEAKS" \
    && ! -L "$ARG_EXPECTED_GITLEAKS" ]] \
    || fail "expected repository tool authority is incomplete"
  [[ "$(path_identity "$ARG_EXPECTED_GIT" file 2>/dev/null)" == \
      "$ARG_EXPECTED_GIT_IDENTITY" \
    && "$(sha256_file "$ARG_EXPECTED_GIT")" == "$ARG_EXPECTED_GIT_SHA256" \
    && "$(path_identity "$ARG_EXPECTED_GIT_FILTER_REPO" file 2>/dev/null)" == \
      "$ARG_EXPECTED_GIT_FILTER_REPO_IDENTITY" \
    && "$(sha256_file "$ARG_EXPECTED_GIT_FILTER_REPO")" == \
      "$ARG_EXPECTED_GIT_FILTER_REPO_SHA256" \
    && "$(path_identity "$ARG_EXPECTED_GITLEAKS" file 2>/dev/null)" == \
      "$ARG_EXPECTED_GITLEAKS_IDENTITY" \
    && "$(sha256_file "$ARG_EXPECTED_GITLEAKS")" == \
      "$ARG_EXPECTED_GITLEAKS_SHA256" ]] \
    || fail "expected repository tool authority changed during the transaction"
  [[ ! -L "$RUNNER_GIT_AUTHORITY_DIR" \
    && -d "$RUNNER_GIT_AUTHORITY_DIR" \
    && "$(path_identity "$RUNNER_GIT_AUTHORITY_DIR" directory 2>/dev/null)" == \
      "$RUNNER_GIT_AUTHORITY_IDENTITY" \
    && -f "$RUNNER_GIT_AUTHORITY_DIR/git" \
    && ! -L "$RUNNER_GIT_AUTHORITY_DIR/git" \
    && "$(path_identity "$RUNNER_GIT_AUTHORITY_DIR/git" file 2>/dev/null)" == \
      "$RUNNER_GIT_CAPTURE_IDENTITY" \
    && "$(sha256_file "$RUNNER_GIT_AUTHORITY_DIR/git")" == \
      "$ARG_EXPECTED_GIT_SHA256" \
    && -f "$RUNNER_GIT_AUTHORITY_DIR/git-filter-repo" \
    && ! -L "$RUNNER_GIT_AUTHORITY_DIR/git-filter-repo" \
    && "$(path_identity \
      "$RUNNER_GIT_AUTHORITY_DIR/git-filter-repo" file 2>/dev/null)" == \
      "$RUNNER_GIT_FILTER_REPO_CAPTURE_IDENTITY" \
    && "$(sha256_file "$RUNNER_GIT_AUTHORITY_DIR/git-filter-repo")" == \
      "$ARG_EXPECTED_GIT_FILTER_REPO_SHA256" \
    && -f "$RUNNER_GIT_AUTHORITY_DIR/gitleaks" \
    && ! -L "$RUNNER_GIT_AUTHORITY_DIR/gitleaks" \
    && "$(path_identity "$RUNNER_GIT_AUTHORITY_DIR/gitleaks" file 2>/dev/null)" == \
      "$RUNNER_GITLEAKS_CAPTURE_IDENTITY" \
    && "$(sha256_file "$RUNNER_GIT_AUTHORITY_DIR/gitleaks")" == \
      "$ARG_EXPECTED_GITLEAKS_SHA256" \
    && "$PATH" == "$RUNNER_GIT_AUTHORITY_DIR:$RUNNER_TRUSTED_PATH" ]] \
    || fail "private repository command authority changed during the transaction"
  [[ -z "$(declare -F git 2>/dev/null || true)" \
    && "$(type -t git 2>/dev/null || true)" == file \
    && "$(command -v git)" == "$RUNNER_GIT_AUTHORITY_DIR/git" \
    && "$(command -v git-filter-repo)" == \
      "$RUNNER_GIT_AUTHORITY_DIR/git-filter-repo" \
    && "$(command -v gitleaks)" == "$RUNNER_GIT_AUTHORITY_DIR/gitleaks" ]] \
    || fail "repository command resolution differs from caller authority"
}

activate_git_authority() {
  [[ "${ARG_EXPECTED_GIT##*/}" == git \
    && -f "$ARG_EXPECTED_GIT" && -x "$ARG_EXPECTED_GIT" \
    && ! -L "$ARG_EXPECTED_GIT" \
    && "${ARG_EXPECTED_GIT_FILTER_REPO##*/}" == git-filter-repo \
    && -f "$ARG_EXPECTED_GIT_FILTER_REPO" \
    && -x "$ARG_EXPECTED_GIT_FILTER_REPO" \
    && ! -L "$ARG_EXPECTED_GIT_FILTER_REPO" \
    && "${ARG_EXPECTED_GITLEAKS##*/}" == gitleaks \
    && -f "$ARG_EXPECTED_GITLEAKS" && -x "$ARG_EXPECTED_GITLEAKS" \
    && ! -L "$ARG_EXPECTED_GITLEAKS" ]] \
    || fail "expected repository tools must be physical, canonically named executables"

  local variable
  while IFS= read -r variable; do
    case "$variable" in
      GIT_CONFIG_KEY_*|GIT_CONFIG_VALUE_*) unset "$variable" ;;
    esac
  done < <(compgen -e)
  unset GIT_DIR GIT_WORK_TREE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY \
    GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_INDEX_FILE GIT_NAMESPACE \
    GIT_CEILING_DIRECTORIES GIT_DISCOVERY_ACROSS_FILESYSTEM \
    GIT_QUARANTINE_PATH GIT_OPTIONAL_LOCKS GIT_REPLACE_REF_BASE \
    GIT_SHALLOW_FILE GIT_CONFIG GIT_CONFIG_SYSTEM GIT_CONFIG_PARAMETERS \
    GIT_EXEC_PATH GIT_PREFIX GIT_SSH GIT_SSH_COMMAND GIT_ASKPASS \
    SSH_ASKPASS GIT_EXTERNAL_DIFF GIT_DIFF_OPTS GIT_PAGER \
    GIT_ATTR_SOURCE || true
  export GIT_CONFIG_NOSYSTEM=1
  export GIT_CONFIG_GLOBAL=/dev/null
  export GIT_CONFIG_COUNT=0
  export GIT_NO_REPLACE_OBJECTS=1
  export GIT_ATTR_NOSYSTEM=1

  ARG_EXPECTED_GIT_IDENTITY=$(path_identity "$ARG_EXPECTED_GIT" file) \
    || fail "cannot bind expected Git identity"
  ARG_EXPECTED_GIT_SHA256=$(sha256_file "$ARG_EXPECTED_GIT")
  ARG_EXPECTED_GIT_FILTER_REPO_IDENTITY=$(
    path_identity "$ARG_EXPECTED_GIT_FILTER_REPO" file
  ) || fail "cannot bind expected git-filter-repo identity"
  ARG_EXPECTED_GIT_FILTER_REPO_SHA256=$(
    sha256_file "$ARG_EXPECTED_GIT_FILTER_REPO"
  )
  ARG_EXPECTED_GITLEAKS_IDENTITY=$(path_identity "$ARG_EXPECTED_GITLEAKS" file) \
    || fail "cannot bind expected gitleaks identity"
  ARG_EXPECTED_GITLEAKS_SHA256=$(sha256_file "$ARG_EXPECTED_GITLEAKS")
  RUNNER_GIT_AUTHORITY_DIR=$(mktemp -d /tmp/bean-split-runner-git.XXXXXX)
  RUNNER_GIT_AUTHORITY_IDENTITY=$(
    path_identity "$RUNNER_GIT_AUTHORITY_DIR" directory
  ) || {
    rm -rf -- "$RUNNER_GIT_AUTHORITY_DIR"
    RUNNER_GIT_AUTHORITY_DIR=
    fail "cannot bind private Git command authority"
  }
  trap 'cleanup_git_authority' EXIT
  cp "$ARG_EXPECTED_GIT" "$RUNNER_GIT_AUTHORITY_DIR/git"
  cp \
    "$ARG_EXPECTED_GIT_FILTER_REPO" "$RUNNER_GIT_AUTHORITY_DIR/git-filter-repo"
  cp "$ARG_EXPECTED_GITLEAKS" "$RUNNER_GIT_AUTHORITY_DIR/gitleaks"
  chmod 0500 \
    "$RUNNER_GIT_AUTHORITY_DIR/git" \
    "$RUNNER_GIT_AUTHORITY_DIR/git-filter-repo" \
    "$RUNNER_GIT_AUTHORITY_DIR/gitleaks"
  RUNNER_GIT_CAPTURE_IDENTITY=$(
    path_identity "$RUNNER_GIT_AUTHORITY_DIR/git" file
  )
  RUNNER_GIT_FILTER_REPO_CAPTURE_IDENTITY=$(
    path_identity "$RUNNER_GIT_AUTHORITY_DIR/git-filter-repo" file
  )
  RUNNER_GITLEAKS_CAPTURE_IDENTITY=$(
    path_identity "$RUNNER_GIT_AUTHORITY_DIR/gitleaks" file
  )
  PATH="$RUNNER_GIT_AUTHORITY_DIR:$RUNNER_TRUSTED_PATH"
  export PATH
  hash -r
  assert_git_authority_unchanged
}

assert_private_archive_root() {
  local archive=$1
  perl -MFcntl=:mode -e '
    use strict;
    use warnings;
    my ($path) = @ARGV;
    my @stat = lstat($path);
    exit 1
      unless @stat
        && S_ISDIR($stat[2])
        && !S_ISLNK($stat[2])
        && $stat[4] == $>
        && ($stat[2] & 07777) == 0700;
  ' "$archive" \
    || fail "coordinator archive root must be owned by the current caller with mode 0700"
}

assert_private_archive_authority_file() {
  local authority=$1
  perl -MFcntl=:mode -e '
    use strict;
    use warnings;
    my ($path) = @ARGV;
    my @stat = lstat($path);
    exit 1
      unless @stat
        && S_ISREG($stat[2])
        && !S_ISLNK($stat[2])
        && $stat[4] == $>
        && ($stat[2] & 07777) == 0600;
  ' "$authority" \
    || fail "coordinator archive authority must be owned by the current caller with mode 0600"
}

validate_archive_authority() {
  local authority=$1
  local archive=$2
  assert_private_archive_authority_file "$authority"
  LC_ALL=C perl -e '
    use strict;
    use warnings;
    local $/;
    my $bytes = <>;
    my @line = split(/\n/, $bytes, -1);
    exit 1 unless @line == 3 && pop(@line) eq "";
    exit 1 unless $line[0] eq "format=bean-coordinator-archive-authority-v1";
    exit 1 unless $line[1] =~ /^approved_archive=.+$/;
  ' "$authority" \
    || fail "coordinator archive authority must contain exactly the version and approved path"
  [[ $(property "$authority" format) == \
    bean-coordinator-archive-authority-v1 ]] \
    || fail "coordinator archive authority has the wrong format"
  local approved canonical
  approved=$(property "$authority" approved_archive)
  canonical=$(canonical_destination_path \
    "$approved" "coordinator archive authority approved path")
  [[ "$approved" == "$canonical" ]] \
    || fail "coordinator archive authority approved path must be canonical"
  [[ "$archive" == "$approved" ]] \
    || fail "coordinator archive differs from approved external authority"
}

capture_regular_file() {
  local source=$1
  local destination=$2
  local label=$3
  local error
  error=$(
    perl -MFcntl=:DEFAULT -e '
      use strict;
      use warnings;
      my ($source, $destination) = @ARGV;
      my @before = lstat($source);
      my $before_is_link = @before ? -l _ : 0;
      my $before_is_file = @before ? -f _ : 0;
      die "caller is not a regular non-symlink file\n"
        unless @before && $before_is_file && !$before_is_link;
      sysopen(my $in, $source, O_RDONLY)
        or die "cannot open caller file: $!\n";
      my @opened = stat($in);
      die "caller identity changed while opening\n"
        unless @opened && $before[0] == $opened[0] && $before[1] == $opened[1];
      sysopen(my $out, $destination, O_WRONLY | O_CREAT | O_EXCL, 0600)
        or die "cannot create private capture: $!\n";
      my $buffer;
      while (1) {
        my $read = sysread($in, $buffer, 65536);
        die "cannot read caller file: $!\n" unless defined $read;
        last if $read == 0;
        my $offset = 0;
        while ($offset < $read) {
          my $written = syswrite($out, $buffer, $read - $offset, $offset);
          die "cannot write private capture: $!\n" unless defined $written;
          $offset += $written;
        }
      }
      close($out) or die "cannot close private capture: $!\n";
      my @after = lstat($source);
      my $after_is_link = @after ? -l _ : 0;
      my @opened_after = stat($in);
      die "caller identity changed during capture\n"
        unless @after && @opened_after && !$after_is_link
          && $before[0] == $after[0] && $before[1] == $after[1]
          && $before[0] == $opened_after[0] && $before[1] == $opened_after[1]
          && $before[7] == $after[7] && $before[9] == $after[9]
          && $before[7] == $opened_after[7] && $before[9] == $opened_after[9];
      close($in) or die "cannot close caller file: $!\n";
    ' "$source" "$destination" 2>&1
  ) || fail "$label could not be captured safely: $error"
  [[ -s "$destination" ]] || fail "$label capture must not be empty"
}

assert_caller_file_unchanged() {
  local path=$1
  local expected_identity=$2
  local expected_sha=$3
  local label=$4
  local actual_identity
  actual_identity=$(path_identity "$path" file 2>/dev/null) \
    || fail "$label caller identity changed after prepare"
  [[ "$actual_identity" == "$expected_identity" ]] \
    || fail "$label caller identity changed after prepare"
  [[ $(sha256_file "$path") == "$expected_sha" ]] \
    || fail "$label caller bytes changed after prepare"
  actual_identity=$(path_identity "$path" file 2>/dev/null) \
    || fail "$label caller identity changed during revalidation"
  [[ "$actual_identity" == "$expected_identity" ]] \
    || fail "$label caller identity changed during revalidation"
}

owner_proof_paths() {
  local owner=$1
  printf '%s\n' buildSrc/gradle.lockfile gradle/verification-metadata.xml
  case "$owner" in
    zw3rk)
      printf '%s\n' \
        bean-platform/gradle.lockfile benchmark/gradle.lockfile \
        cbor/gradle.lockfile consensus/gradle.lockfile crypto/gradle.lockfile \
        crypto-ffi-sodium/gradle.lockfile ledger-byron/gradle.lockfile \
        ledger-conway/gradle.lockfile ledger-dijkstra/gradle.lockfile \
        network-mux/gradle.lockfile network-protocols/gradle.lockfile \
        node-app/gradle.lockfile node-diagnostics/gradle.lockfile \
        node-diffusion/gradle.lockfile \
        node-observability-api/gradle.lockfile plutus-uplc/gradle.lockfile \
        storage/gradle.lockfile testkit/gradle.lockfile
      ;;
    bitgongjakso)
      printf '%s\n' \
        bean-commons/gradle.lockfile bean-wallet/gradle.lockfile \
        node-ops-forge/gradle.lockfile node-ops-perf/gradle.lockfile \
        node-ops-tools/gradle.lockfile relay-app/gradle.lockfile \
        relay-runtime/gradle.lockfile tx-fuzzer/gradle.lockfile
      ;;
    kalxas)
      printf '%s\n' \
        bean-index/gradle.lockfile dex-pending/gradle.lockfile \
        kalxas-chain-adapter/gradle.lockfile \
        kalxas-chain-model/gradle.lockfile sentry-agent/gradle.lockfile \
        sentry-coordinator/gradle.lockfile sentry-domain/gradle.lockfile \
        sentry-enricher/gradle.lockfile sentry-event/gradle.lockfile \
        sentry-forktracker/gradle.lockfile sentry-ingest/gradle.lockfile \
        sentry-protocol/gradle.lockfile sentry-spool/gradle.lockfile \
        sentry-validator/gradle.lockfile
      ;;
    *)
      fail "unknown owner proof inventory: $owner"
      ;;
  esac
}

verify_owner_proof_bundle() {
  local bundle=$1
  local owner=$2
  local version="0.1.0-cut.${ARG_CUT_SHA:0:12}"
  local committed_verifier="$ARG_SOURCE/scripts/architecture/verify-owner-cold-proof-bundle.sh"
  [[ -x "$OWNER_PROOF_VERIFIER" && ! -L "$OWNER_PROOF_VERIFIER" ]] \
    || fail "owner proof verifier is absent, non-executable, or a symlink"
  [[ -x "$committed_verifier" && ! -L "$committed_verifier" ]] \
    || fail "committed owner proof verifier is absent, non-executable, or a symlink"
  [[ $(sha256_file "$committed_verifier") == \
    "$(sha256_file "$OWNER_PROOF_VERIFIER")" ]] \
    || fail "committed owner proof verifier differs from the executing runner"
  /bin/bash -p "$committed_verifier" \
    --repository "$ARG_SOURCE" \
    --bundle "$bundle" \
    --owner "$owner" \
    --cut-sha "$ARG_CUT_SHA" \
    --version "$version" \
    || fail "$owner owner proof bundle failed exact verification"
}

assert_immutable_bundle_tree() {
  local bundle=$1
  local label=$2
  local error
  error=$(
    LC_ALL=C perl -MFile::Find -e '
      use strict;
      use warnings;
      use File::Find;
      my ($root) = @ARGV;
      find(
        {
          no_chdir => 1,
          follow => 0,
          wanted => sub {
            my $path = $File::Find::name;
            my @stat = lstat($path);
            die "cannot inspect $path\n" unless @stat;
            die "writable entry: $path\n" if $stat[2] & 0222;
            if (-f _) {
              die "hardlinked file: $path\n" unless $stat[3] == 1;
            } elsif (!-d _) {
              die "symlink or special entry: $path\n";
            }
          },
        },
        $root,
      );
    ' "$bundle" 2>&1
  ) || fail "$label must be an immutable link-free bundle: $error"
}

verify_local_split_acceptance() {
  local repository=$1
  local acceptance=$2
  local tuple=$3
  local zw3rk_bundle=$4
  local bitgong_bundle=$5
  local kalxas_bundle=$6
  local verifier="$ARG_PROOF_TOOL_ROOT/scripts/architecture/verify-local-split-acceptance-bundle.sh"
  [[ -x "$verifier" && -f "$verifier" && ! -L "$verifier" ]] \
    || fail "committed local split acceptance verifier is unavailable"
  local verifier_output
  verifier_output=$(
    /bin/bash -p "$verifier" \
      --repository "$repository" \
      --bundle "$acceptance" \
      --accepted-table \
        "$repository/config/architecture/bean-supported-api.tsv" \
      --proof-tool-root "$ARG_PROOF_TOOL_ROOT" \
      --artifact-repository "$ARG_ARTIFACT_REPOSITORY" \
      --expected-git "$ARG_EXPECTED_GIT" \
      --expected-gradle "$ARG_EXPECTED_GRADLE" \
      --expected-java "$ARG_EXPECTED_JAVA" \
      --expected-cargo "$ARG_EXPECTED_CARGO" \
      --expected-rustc "$ARG_EXPECTED_RUSTC" \
      --expected-java-home "$ARG_EXPECTED_JAVA_HOME" \
      --expected-libsodium "$ARG_EXPECTED_LIBSODIUM" \
      --expected-libblst "$ARG_EXPECTED_LIBBLST" \
      --expected-libsecp256k1 "$ARG_EXPECTED_LIBSECP256K1" \
      --artifact-tuple "$tuple" \
      --zw3rk-owner-proof-bundle "$zw3rk_bundle" \
      --bitgongjakso-owner-proof-bundle "$bitgong_bundle" \
      --kalxas-owner-proof-bundle "$kalxas_bundle"
  ) || fail "local split acceptance bundle failed exact source-bound verification"
  [[ "$(printf '%s\n' "$verifier_output" \
      | grep -c \
        '^machine_proof_scope=artifact+configuration+native+distribution+global-closure$')" \
      -eq 1 ]] \
    || fail "local split acceptance verifier emitted an unsupported proof scope"
  [[ "$(printf '%s\n' "$verifier_output" \
      | grep -c \
        '^native_rows=NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE$')" \
      -eq 1 \
    && "$(printf '%s\n' "$verifier_output" \
      | grep -c '^distribution_rows=DIST-BITGONG,DIST-KALXAS$')" -eq 1 ]] \
    || fail "local split acceptance verifier emitted unsupported proof rows"
  printf '%s\n' "$verifier_output"
}

capture_local_split_acceptance() {
  local source=$1
  local destination=$2
  local expected_identity=$3
  local before_identity after_identity
  before_identity=$(path_identity "$source" directory 2>/dev/null) \
    || fail "local split acceptance caller identity changed before capture"
  [[ "$before_identity" == "$expected_identity" ]] \
    || fail "local split acceptance caller identity changed before capture"
  assert_immutable_bundle_tree "$source" "local split acceptance"
  verify_local_split_acceptance \
    "$ARG_SOURCE" "$source" "$ARG_ARTIFACT_TUPLE" \
    "$ARG_ZW3RK_OWNER_PROOF" "$ARG_BITGONG_OWNER_PROOF" \
    "$ARG_KALXAS_OWNER_PROOF" >/dev/null
  [[ ! -e "$destination" && ! -L "$destination" ]] \
    || fail "local split acceptance private capture path must be absent"
  mkdir -m 0700 "$destination"
  cp -R "$source/." "$destination/"
  find "$destination" -type f -exec chmod 0400 {} +
  find "$destination" -type d -exec chmod 0500 {} +
  assert_immutable_bundle_tree "$destination" "captured local split acceptance"
  verify_local_split_acceptance \
    "$ARG_SOURCE" "$destination" \
    "$(dirname "$destination")/artifact-tuple.properties" \
    "$(dirname "$destination")/zw3rk-owner-proof" \
    "$(dirname "$destination")/bitgongjakso-owner-proof" \
    "$(dirname "$destination")/kalxas-owner-proof" >/dev/null
  after_identity=$(path_identity "$source" directory 2>/dev/null) \
    || fail "local split acceptance caller identity changed during capture"
  [[ "$after_identity" == "$expected_identity" ]] \
    || fail "local split acceptance caller identity changed during capture"
  assert_immutable_bundle_tree "$source" "local split acceptance"
  verify_local_split_acceptance \
    "$ARG_SOURCE" "$source" "$ARG_ARTIFACT_TUPLE" \
    "$ARG_ZW3RK_OWNER_PROOF" "$ARG_BITGONG_OWNER_PROOF" \
    "$ARG_KALXAS_OWNER_PROOF" >/dev/null
}

assert_acceptance_unchanged() {
  local bundle=$1
  local expected_identity=$2
  local expected_manifest_sha=$3
  local actual_identity
  actual_identity=$(path_identity "$bundle" directory 2>/dev/null) \
    || fail "local split acceptance caller identity changed after prepare"
  [[ "$actual_identity" == "$expected_identity" ]] \
    || fail "local split acceptance caller identity changed after prepare"
  assert_immutable_bundle_tree "$bundle" "local split acceptance"
  [[ "$(sha256_file "$bundle/manifest.tsv")" == "$expected_manifest_sha" ]] \
    || fail "local split acceptance caller bytes changed after prepare"
  verify_local_split_acceptance \
    "$ARG_SOURCE" "$bundle" "$ARG_ARTIFACT_TUPLE" \
    "$ARG_ZW3RK_OWNER_PROOF" "$ARG_BITGONG_OWNER_PROOF" \
    "$ARG_KALXAS_OWNER_PROOF" >/dev/null
  [[ "$(path_identity "$bundle" directory 2>/dev/null)" == \
    "$expected_identity" ]] \
    || fail "local split acceptance caller identity changed during revalidation"
}

capture_owner_proof_bundle() {
  local source=$1
  local destination=$2
  local owner=$3
  local expected_identity=$4
  local before_identity after_identity path parent
  before_identity=$(path_identity "$source" directory 2>/dev/null) \
    || fail "$owner owner proof caller identity changed before capture"
  [[ "$before_identity" == "$expected_identity" ]] \
    || fail "$owner owner proof caller identity changed before capture"
  verify_owner_proof_bundle "$source" "$owner" >/dev/null
  [[ ! -e "$destination" && ! -L "$destination" ]] \
    || fail "$owner owner proof private capture path must be absent"
  mkdir -m 0700 "$destination"
  capture_regular_file \
    "$source/manifest.tsv" "$destination/manifest.tsv" \
    "$owner owner proof manifest"
  while IFS= read -r path; do
    parent=${path%/*}
    mkdir -p "$destination/$parent"
    capture_regular_file \
      "$source/$path" "$destination/$path" "$owner owner proof $path"
  done < <(owner_proof_paths "$owner")
  find "$destination" -type f -exec chmod 0400 {} +
  find "$destination" -type d -exec chmod 0500 {} +
  verify_owner_proof_bundle "$destination" "$owner" >/dev/null
  after_identity=$(path_identity "$source" directory 2>/dev/null) \
    || fail "$owner owner proof caller identity changed during capture"
  [[ "$after_identity" == "$expected_identity" ]] \
    || fail "$owner owner proof caller identity changed during capture"
  verify_owner_proof_bundle "$source" "$owner" >/dev/null
}

assert_caller_bundle_unchanged() {
  local bundle=$1
  local expected_identity=$2
  local expected_manifest_sha=$3
  local owner=$4
  local actual_identity actual_manifest_sha
  actual_identity=$(path_identity "$bundle" directory 2>/dev/null) \
    || fail "$owner owner proof caller identity changed after prepare"
  [[ "$actual_identity" == "$expected_identity" ]] \
    || fail "$owner owner proof caller identity changed after prepare"
  verify_owner_proof_bundle "$bundle" "$owner" >/dev/null
  actual_manifest_sha=$(sha256_file "$bundle/manifest.tsv")
  [[ "$actual_manifest_sha" == "$expected_manifest_sha" ]] \
    || fail "$owner owner proof caller bytes changed after prepare"
  actual_identity=$(path_identity "$bundle" directory 2>/dev/null) \
    || fail "$owner owner proof caller identity changed during revalidation"
  [[ "$actual_identity" == "$expected_identity" ]] \
    || fail "$owner owner proof caller identity changed during revalidation"
}

inject_owner_proof_bundle() {
  local bundle=$1
  local repository=$2
  local owner=$3
  local path parent temporary
  verify_owner_proof_bundle "$bundle" "$owner" >/dev/null
  while IFS= read -r path; do
    parent=${path%/*}
    [[ -d "$repository/$parent" && ! -L "$repository/$parent" ]] \
      || fail "$owner proof target parent is absent or a symlink: $parent"
    if [[ "$path" == gradle/verification-metadata.xml ]]; then
      [[ -f "$repository/$path" && ! -L "$repository/$path" ]] \
        || fail "$owner proof target must be an existing regular file: $path"
    else
      [[ ! -e "$repository/$path" && ! -L "$repository/$path" ]] \
        || fail "$owner proof lock target must be absent: $path"
    fi
    temporary="$repository/$parent/.owner-proof-capture.$$"
    [[ ! -e "$temporary" && ! -L "$temporary" ]] \
      || fail "$owner proof private injection path must be absent: $parent"
    capture_regular_file \
      "$bundle/$path" "$temporary" "$owner owner proof injection $path"
    chmod 0644 "$temporary"
    mv -f "$temporary" "$repository/$path"
    cmp -s "$bundle/$path" "$repository/$path" \
      || fail "$owner proof bytes changed during injection: $path"
  done < <(owner_proof_paths "$owner")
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
  [[ -f "$repository/.bean-evidence/sha256sums.tsv" \
    && ! -L "$repository/.bean-evidence/sha256sums.tsv" ]] \
    || fail "artifact repository lacks regular .bean-evidence/sha256sums.tsv"
  actual=$(sha256_file "$repository/.bean-evidence/sha256sums.tsv")
  [[ "$actual" == "$ledger_sha" ]] || fail "artifact tuple ledger SHA-256 mismatch"
  actual=$(artifact_tree_sha256 "$repository")
  [[ "$actual" == "$tree_sha" ]] || fail "artifact tuple repository tree SHA-256 mismatch"
}

check_source_identity() {
  local source=$1
  local cut_sha=$2
  local head status
  assert_git_authority_unchanged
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

require_committed_helpers() {
  local checkout=$1
  local path
  for path in \
    scripts/architecture/cut-materializer.pl \
    scripts/architecture/resolve-three-owner-cut.sh \
    scripts/architecture/build-r12-census-classes.sh \
    scripts/architecture/verify-local-split-acceptance-bundle.sh \
    scripts/architecture/verify-owner-cold-proof-bundle.sh \
    scripts/architecture/materialize-three-owner-rehearsal.sh \
    scripts/architecture/materialize-kalxas-rehearsal.sh \
    scripts/architecture/materialize-bitgongjakso-rehearsal.sh \
    scripts/architecture/materialize-zw3rk-rehearsal.sh; do
    [[ -f "$checkout/$path" && ! -L "$checkout/$path" ]] \
      || fail "committed materializer is absent, non-regular, or a symlink: $path"
  done
}

run_committed_gates() {
  local checkout=$1
  local cut_sha=$2
  local artifact_repository=$3
  local acceptance_bundle=$4
  local gradle_user_home=$5
  local path
  assert_git_authority_unchanged
  for path in \
    scripts/check-three-owner-extraction-manifests.sh \
    scripts/check-shared-path-placement.sh \
    scripts/check-repository-boundary-contracts.sh \
    scripts/check-bean-supported-api.sh \
    scripts/check-local-artifact-publication.sh \
    scripts/check-owner-root-templates.sh \
    scripts/architecture/build-r12-census-classes.sh \
    scripts/architecture/check-cut-history-maps.sh \
    scripts/verify-local-artifact-repository.sh; do
    [[ -f "$checkout/$path" && ! -L "$checkout/$path" ]] \
      || fail "committed gate is absent, non-regular, or a symlink: $path"
  done
  /bin/bash -p "$checkout/scripts/check-three-owner-extraction-manifests.sh" \
    --require-final "$checkout"
  /bin/bash -p "$checkout/scripts/check-shared-path-placement.sh" \
    --require-cut-ready "$checkout"
  /bin/bash -p "$checkout/scripts/check-repository-boundary-contracts.sh" \
    --require-source-ready "$checkout"
  [[ "$ARG_EXPECTED_GRADLE" == /* && -f "$ARG_EXPECTED_GRADLE" \
    && -x "$ARG_EXPECTED_GRADLE" && ! -L "$ARG_EXPECTED_GRADLE" ]] \
    || fail "expected Gradle executable is not a physical executable"
  /bin/bash -p "$checkout/scripts/architecture/build-r12-census-classes.sh" \
    --repository "$checkout" \
    --source-sha "$cut_sha" \
    --gradle-user-home "$gradle_user_home" \
    --gradle "$ARG_EXPECTED_GRADLE"
  /bin/bash -p "$checkout/scripts/check-bean-supported-api.sh" \
    --epoch R12 --require-remediated \
    --local-split-acceptance-bundle "$acceptance_bundle" \
    --local-split-proof-tool-root "$ARG_PROOF_TOOL_ROOT" \
    --local-split-artifact-repository "$artifact_repository" \
    --local-split-expected-git "$ARG_EXPECTED_GIT" \
    --local-split-expected-gradle "$ARG_EXPECTED_GRADLE" \
    --local-split-expected-java "$ARG_EXPECTED_JAVA" \
    --local-split-expected-cargo "$ARG_EXPECTED_CARGO" \
    --local-split-expected-rustc "$ARG_EXPECTED_RUSTC" \
    --local-split-expected-java-home "$ARG_EXPECTED_JAVA_HOME" \
    --local-split-expected-libsodium "$ARG_EXPECTED_LIBSODIUM" \
    --local-split-expected-libblst "$ARG_EXPECTED_LIBBLST" \
    --local-split-expected-libsecp256k1 "$ARG_EXPECTED_LIBSECP256K1" \
    "$checkout"
  /bin/bash -p "$checkout/scripts/check-local-artifact-publication.sh" "$checkout"
  /bin/bash -p "$checkout/scripts/check-owner-root-templates.sh" "$checkout"
  /bin/bash -p "$checkout/scripts/architecture/check-cut-history-maps.sh" \
    --repository "$checkout"
  /bin/bash -p "$checkout/scripts/verify-local-artifact-repository.sh" \
    --source-sha "$cut_sha" "$artifact_repository"
  assert_git_authority_unchanged
}

assert_no_internal_symlinks() {
  local repository=$1
  local owner=$2
  local found
  found=$(
    find "$repository" -path "$repository/.git" -prune -o -type l -print -quit
  )
  [[ -z "$found" ]] || fail "$owner repository contains an internal symlink: $found"
}

assert_archive_symlink_free() {
  local archive=$1
  local found
  if ! found=$(
    perl -MFile::Find -e '
      use strict;
      use warnings;
      my $root = shift;
      find(
        {
          no_chdir => 1,
          follow => 0,
          wanted => sub {
            my $path = $File::Find::name;
            lstat($path) or die "cannot lstat $path: $!\n";
            if (-l _) {
              print "$path\n";
              exit 0;
            }
          },
        },
        $root
      );
    ' "$archive"
  ); then
    fail "coordinator archive could not be inspected without following symlinks"
  fi
  [[ -z "$found" ]] \
    || fail "coordinator archive contains a symlink: $found"
}

copy_legal_inputs() {
  local repository=$1
  local source=$2
  local captured_notice=$3
  [[ ! -e "$repository/LICENSE" && ! -L "$repository/LICENSE" ]] \
    || fail "materialized owner root unexpectedly contains LICENSE"
  [[ ! -e "$repository/NOTICE" && ! -L "$repository/NOTICE" ]] \
    || fail "materialized owner root unexpectedly contains NOTICE"
  mkdir -p "$repository/config"
  [[ ! -e "$repository/config/license-header.txt" \
    && ! -L "$repository/config/license-header.txt" ]] \
    || fail "materialized owner root unexpectedly contains config/license-header.txt"
  cp "$source/LICENSE" "$repository/LICENSE"
  cp "$captured_notice" "$repository/NOTICE"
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
  local gradle_user_home=$6
  local ledger_sha
  [[ "$gradle_user_home" == /* ]] \
    || fail "$owner cold check GRADLE_USER_HOME must be absolute"
  [[ ! -e "$gradle_user_home" && ! -L "$gradle_user_home" ]] \
    || fail "$owner cold check GRADLE_USER_HOME must be uniquely absent"
  [[ -f "$repository/LICENSE" && ! -L "$repository/LICENSE" \
    && -f "$repository/NOTICE" && ! -L "$repository/NOTICE" \
    && -f "$repository/config/license-header.txt" \
    && ! -L "$repository/config/license-header.txt" ]] \
    || fail "$owner materialization lacks regular assembled legal inputs"
  assert_no_internal_symlinks "$repository" "$owner"
  [[ -z $(git -C "$repository" status --porcelain=v1 --untracked-files=all) ]] \
    || fail "$owner materialized repository is dirty"
  [[ -z $(git -C "$repository" remote) ]] \
    || fail "$owner materialized repository retained a remote"
  if [[ "$fixture_mode" == 0 ]]; then
    gitleaks git --no-banner --redact "$repository" >/dev/null
  fi
  make -C "$repository" policy-check >/dev/null
  ledger_sha=$(property "$ARG_ARTIFACT_TUPLE" ledger_sha256)
  ZW3RK_ARTIFACT_REPOSITORY_URI="file://$artifact_repository" \
  ZW3RK_ARTIFACT_VERSION="$version" \
  ZW3RK_ARTIFACT_LEDGER_SHA256="$ledger_sha" \
  GRADLE_USER_HOME="$gradle_user_home" \
    make -C "$repository" cut-cold-check >/dev/null
}

verify_materialized_repository_with_fresh_cache() {
  local repository=$1
  local owner=$2
  local artifact_repository=$3
  local version=$4
  local fixture_mode=$5
  local private_parent absent_cache
  private_parent=$(
    mktemp -d "${TMPDIR:-/tmp}/bean-owner-cold-$owner.XXXXXX"
  )
  absent_cache="$private_parent/gradle-user-home"
  (
    trap 'rm -rf "$private_parent"' EXIT
    verify_materialized_repository \
      "$repository" "$owner" "$artifact_repository" "$version" "$fixture_mode" \
      "$absent_cache"
  )
}

generate_tree_ledger() {
  local source=$1
  local repository=$2
  local output=$3
  [[ -f "$source/scripts/architecture/cut-materializer.pl" \
    && ! -L "$source/scripts/architecture/cut-materializer.pl" ]] \
    || fail "current source lacks regular cut-materializer.pl"
  perl "$source/scripts/architecture/cut-materializer.pl" git-tree-ledger \
    --repository "$repository" --commit HEAD --output "$output"
}

write_final_tree_evidence() {
  local source=$1
  local repository=$2
  local evidence=$3
  local owner=$4
  local output="$evidence/final-tree.tsv"
  generate_tree_ledger "$source" "$repository" "$output"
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

verify_owner_against_evidence() {
  local repository=$1
  local owner=$2
  local label=$3
  local source=$4
  local evidence=$5
  local expected_head=$6
  local expected_tree=$7
  local artifact_repository=$8
  local version=$9
  local fixture_mode=${10}
  canonical_existing_regular_directory "$repository" "$label target" >/dev/null
  [[ -f "$evidence/final.properties" && ! -L "$evidence/final.properties" \
    && -f "$evidence/final-tree.tsv" && ! -L "$evidence/final-tree.tsv" ]] \
    || fail "$label accepted evidence is absent, non-regular, or a symlink"
  local actual_head evidence_head evidence_tree evidence_owner temporary actual_tree
  actual_head=$(git -C "$repository" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
    || fail "$label target is not a valid Git repository"
  [[ "$actual_head" == "$expected_head" ]] \
    || fail "$label target HEAD differs from accepted evidence"
  evidence_head=$(property "$evidence/final.properties" head)
  evidence_tree=$(property "$evidence/final.properties" tree_sha256)
  evidence_owner=$(property "$evidence/final.properties" owner)
  [[ $(property "$evidence/final.properties" format) == \
    bean-local-split-owner-final-v1 ]] \
    || fail "$label evidence has the wrong format"
  [[ "$evidence_owner" == "$owner" ]] || fail "$label evidence owner mismatch"
  [[ "$evidence_head" == "$expected_head" ]] \
    || fail "$label plan HEAD differs from final evidence"
  [[ "$evidence_tree" == "$expected_tree" ]] \
    || fail "$label plan tree differs from final evidence"
  [[ $(sha256_file "$evidence/final-tree.tsv") == "$expected_tree" ]] \
    || fail "$label final tree evidence SHA-256 mismatch"
  temporary=$(mktemp "${TMPDIR:-/tmp}/bean-owner-tree.XXXXXX")
  rm -f "$temporary"
  if ! generate_tree_ledger "$source" "$repository" "$temporary"; then
    rm -f "$temporary"
    fail "$label target tree could not be recomputed"
  fi
  actual_tree=$(sha256_file "$temporary")
  if ! cmp -s "$temporary" "$evidence/final-tree.tsv"; then
    rm -f "$temporary"
    fail "$label target tree differs from accepted evidence"
  fi
  rm -f "$temporary"
  [[ "$actual_tree" == "$expected_tree" ]] \
    || fail "$label recomputed target tree SHA-256 mismatch"
  verify_materialized_repository_with_fresh_cache \
    "$repository" "$owner" "$artifact_repository" "$version" "$fixture_mode"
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
      after-downstream-validation-promotion)
        fail "injected fixture interruption after downstream validation promotion"
        ;;
    esac
  fi
}

fixture_barrier() {
  local fixture_mode=$1
  local point=$2
  [[ "$fixture_mode" == 1 ]] || return 0
  [[ "${BEAN_SPLIT_RUNNER_TEST_BARRIER:-}" == "$point" ]] || return 0
  local ready=${BEAN_SPLIT_RUNNER_TEST_BARRIER_READY:-}
  [[ -n "$ready" && "$ready" == /* ]] \
    || fail "fixture barrier requires an absolute ready path"
  reject_recorded_path "$ready" "fixture barrier ready path"
  [[ ! -e "$ready" && ! -L "$ready" ]] \
    || fail "fixture barrier ready path must be absent"
  (umask 077; printf 'ready\n' >"$ready")
  while [[ ! -e "$ready.release" ]]; do
    sleep 0.05
  done
}

reset_common_args() {
  ARG_FIXTURE_MODE=0
  ARG_SOURCE=
  ARG_CUT_SHA=
  ARG_ARTIFACT_REPOSITORY=
  ARG_ARTIFACT_TUPLE=
  ARG_LOCAL_SPLIT_ACCEPTANCE=
  ARG_PROOF_TOOL_ROOT=
  ARG_EXPECTED_GIT=
  ARG_EXPECTED_GIT_FILTER_REPO=
  ARG_EXPECTED_GITLEAKS=
  ARG_EXPECTED_GRADLE=
  ARG_EXPECTED_JAVA=
  ARG_EXPECTED_CARGO=
  ARG_EXPECTED_RUSTC=
  ARG_EXPECTED_JAVA_HOME=
  ARG_EXPECTED_LIBSODIUM=
  ARG_EXPECTED_LIBBLST=
  ARG_EXPECTED_LIBSECP256K1=
  ARG_EXPECTED_GIT_IDENTITY=
  ARG_EXPECTED_GIT_SHA256=
  ARG_EXPECTED_GIT_FILTER_REPO_IDENTITY=
  ARG_EXPECTED_GIT_FILTER_REPO_SHA256=
  ARG_EXPECTED_GITLEAKS_IDENTITY=
  ARG_EXPECTED_GITLEAKS_SHA256=
  ARG_ZW3RK_NOTICE=
  ARG_BITGONG_NOTICE=
  ARG_KALXAS_NOTICE=
  ARG_KALXAS_TARGET=
  ARG_BITGONG_TARGET=
  ARG_ARCHIVE=
  ARG_ARCHIVE_AUTHORITY=
  ARG_ZW3RK_OWNER_PROOF=
  ARG_BITGONG_OWNER_PROOF=
  ARG_KALXAS_OWNER_PROOF=
  ARG_ZW3RK_PRUNE=
  ARG_PRUNE_AUTHORITY=
  ARG_DOWNSTREAM_VALIDATION=
  ARG_PROTECTED_WWW_HEAD=
}

parse_common_args() {
  local phase=$1
  shift
  reset_common_args
  while (($#)); do
    case "$1" in
      --fixture-mode) ARG_FIXTURE_MODE=1 ;;
      --source-repository) shift; ARG_SOURCE=${1-} ;;
      --cut-sha) shift; ARG_CUT_SHA=${1-} ;;
      --artifact-repository) shift; ARG_ARTIFACT_REPOSITORY=${1-} ;;
      --artifact-tuple) shift; ARG_ARTIFACT_TUPLE=${1-} ;;
      --local-split-acceptance-bundle)
        shift
        ARG_LOCAL_SPLIT_ACCEPTANCE=${1-}
        ;;
      --proof-tool-root) shift; ARG_PROOF_TOOL_ROOT=${1-} ;;
      --expected-git) shift; ARG_EXPECTED_GIT=${1-} ;;
      --expected-git-filter-repo)
        shift
        ARG_EXPECTED_GIT_FILTER_REPO=${1-}
        ;;
      --expected-gitleaks) shift; ARG_EXPECTED_GITLEAKS=${1-} ;;
      --expected-gradle) shift; ARG_EXPECTED_GRADLE=${1-} ;;
      --expected-java) shift; ARG_EXPECTED_JAVA=${1-} ;;
      --expected-cargo) shift; ARG_EXPECTED_CARGO=${1-} ;;
      --expected-rustc) shift; ARG_EXPECTED_RUSTC=${1-} ;;
      --expected-java-home) shift; ARG_EXPECTED_JAVA_HOME=${1-} ;;
      --expected-libsodium) shift; ARG_EXPECTED_LIBSODIUM=${1-} ;;
      --expected-libblst) shift; ARG_EXPECTED_LIBBLST=${1-} ;;
      --expected-libsecp256k1) shift; ARG_EXPECTED_LIBSECP256K1=${1-} ;;
      --zw3rk-notice) shift; ARG_ZW3RK_NOTICE=${1-} ;;
      --bitgongjakso-notice) shift; ARG_BITGONG_NOTICE=${1-} ;;
      --kalxas-notice) shift; ARG_KALXAS_NOTICE=${1-} ;;
      --kalxas-target) shift; ARG_KALXAS_TARGET=${1-} ;;
      --bitgongjakso-target) shift; ARG_BITGONG_TARGET=${1-} ;;
      --coordinator-archive) shift; ARG_ARCHIVE=${1-} ;;
      --coordinator-archive-authority)
        shift
        ARG_ARCHIVE_AUTHORITY=${1-}
        ;;
      --zw3rk-owner-proof-bundle) shift; ARG_ZW3RK_OWNER_PROOF=${1-} ;;
      --bitgongjakso-owner-proof-bundle)
        shift
        ARG_BITGONG_OWNER_PROOF=${1-}
        ;;
      --kalxas-owner-proof-bundle) shift; ARG_KALXAS_OWNER_PROOF=${1-} ;;
      --zw3rk-prune-staging) shift; ARG_ZW3RK_PRUNE=${1-} ;;
      --zw3rk-prune-authority) shift; ARG_PRUNE_AUTHORITY=${1-} ;;
      --downstream-validation)
        [[ "$phase" == stage-zw3rk-prune ]] \
          || fail "unknown $phase argument: $1"
        shift
        ARG_DOWNSTREAM_VALIDATION=${1-}
        ;;
      -h|--help) usage; exit 0 ;;
      *) fail "unknown $phase argument: $1" ;;
    esac
    shift
  done
  [[ -n "$ARG_SOURCE" ]] || fail "$phase is missing --source-repository"
  [[ -n "$ARG_CUT_SHA" ]] || fail "$phase is missing --cut-sha"
  [[ -n "$ARG_ARTIFACT_REPOSITORY" ]] \
    || fail "$phase is missing --artifact-repository"
  [[ -n "$ARG_ARTIFACT_TUPLE" ]] || fail "$phase is missing --artifact-tuple"
  if [[ -z "$ARG_LOCAL_SPLIT_ACCEPTANCE" \
    && "$ARG_FIXTURE_MODE" == 1 ]]; then
    ARG_LOCAL_SPLIT_ACCEPTANCE=$(
      dirname "$ARG_ARTIFACT_TUPLE"
    )/local-split-acceptance
  fi
  if [[ "$ARG_FIXTURE_MODE" == 1 ]]; then
    fixture_inputs=$(dirname "$ARG_ARTIFACT_TUPLE")
    [[ -n "$ARG_PROOF_TOOL_ROOT" ]] \
      || ARG_PROOF_TOOL_ROOT="$fixture_inputs/proof-tool-root"
    [[ -n "$ARG_EXPECTED_GIT" ]] \
      || ARG_EXPECTED_GIT="$fixture_inputs/runtime/tools/git"
    [[ -n "$ARG_EXPECTED_GIT_FILTER_REPO" ]] \
      || ARG_EXPECTED_GIT_FILTER_REPO="$fixture_inputs/runtime/tools/git-filter-repo"
    [[ -n "$ARG_EXPECTED_GITLEAKS" ]] \
      || ARG_EXPECTED_GITLEAKS="$fixture_inputs/runtime/tools/gitleaks"
    [[ -n "$ARG_EXPECTED_GRADLE" ]] \
      || ARG_EXPECTED_GRADLE="$fixture_inputs/runtime/tools/gradle"
    [[ -n "$ARG_EXPECTED_JAVA" ]] \
      || ARG_EXPECTED_JAVA="$fixture_inputs/runtime/tools/java"
    [[ -n "$ARG_EXPECTED_CARGO" ]] \
      || ARG_EXPECTED_CARGO="$fixture_inputs/runtime/tools/cargo"
    [[ -n "$ARG_EXPECTED_RUSTC" ]] \
      || ARG_EXPECTED_RUSTC="$fixture_inputs/runtime/tools/rustc"
    [[ -n "$ARG_EXPECTED_JAVA_HOME" ]] \
      || ARG_EXPECTED_JAVA_HOME="$fixture_inputs/runtime/java-home"
    [[ -n "$ARG_EXPECTED_LIBSODIUM" ]] \
      || ARG_EXPECTED_LIBSODIUM="$fixture_inputs/runtime/libsodium"
    [[ -n "$ARG_EXPECTED_LIBBLST" ]] \
      || ARG_EXPECTED_LIBBLST="$fixture_inputs/runtime/libblst"
    [[ -n "$ARG_EXPECTED_LIBSECP256K1" ]] \
      || ARG_EXPECTED_LIBSECP256K1="$fixture_inputs/runtime/libsecp256k1"
  fi
  [[ -n "$ARG_LOCAL_SPLIT_ACCEPTANCE" ]] \
    || fail "$phase is missing --local-split-acceptance-bundle"
  for required_name in \
    ARG_PROOF_TOOL_ROOT ARG_EXPECTED_GIT ARG_EXPECTED_GIT_FILTER_REPO \
    ARG_EXPECTED_GITLEAKS ARG_EXPECTED_GRADLE ARG_EXPECTED_JAVA \
    ARG_EXPECTED_CARGO ARG_EXPECTED_RUSTC ARG_EXPECTED_JAVA_HOME \
    ARG_EXPECTED_LIBSODIUM ARG_EXPECTED_LIBBLST ARG_EXPECTED_LIBSECP256K1; do
    if [[ -z "${!required_name}" ]]; then
      option=${required_name#ARG_}
      option=${option//_/-}
      option=$(printf '%s' "$option" | tr '[:upper:]' '[:lower:]')
      fail "$phase is missing --$option"
    fi
  done
  [[ -n "$ARG_ZW3RK_NOTICE" ]] || fail "$phase is missing --zw3rk-notice"
  [[ -n "$ARG_BITGONG_NOTICE" ]] \
    || fail "$phase is missing --bitgongjakso-notice"
  [[ -n "$ARG_KALXAS_NOTICE" ]] || fail "$phase is missing --kalxas-notice"
  [[ -n "$ARG_KALXAS_TARGET" ]] || fail "$phase is missing --kalxas-target"
  [[ -n "$ARG_BITGONG_TARGET" ]] \
    || fail "$phase is missing --bitgongjakso-target"
  [[ -n "$ARG_ARCHIVE" ]] || fail "$phase is missing --coordinator-archive"
  [[ -n "$ARG_ARCHIVE_AUTHORITY" ]] \
    || fail "$phase is missing --coordinator-archive-authority"
  [[ -n "$ARG_ZW3RK_OWNER_PROOF" ]] \
    || fail "$phase is missing --zw3rk-owner-proof-bundle"
  [[ -n "$ARG_BITGONG_OWNER_PROOF" ]] \
    || fail "$phase is missing --bitgongjakso-owner-proof-bundle"
  [[ -n "$ARG_KALXAS_OWNER_PROOF" ]] \
    || fail "$phase is missing --kalxas-owner-proof-bundle"
  [[ -n "$ARG_ZW3RK_PRUNE" ]] || fail "$phase is missing --zw3rk-prune-staging"
  [[ -n "$ARG_PRUNE_AUTHORITY" ]] \
    || fail "$phase is missing --zw3rk-prune-authority"
  if [[ "$phase" == stage-zw3rk-prune ]]; then
    [[ -n "$ARG_DOWNSTREAM_VALIDATION" ]] \
      || fail "stage-zw3rk-prune is missing --downstream-validation"
  fi
}

assert_target_outside_protected_www() {
  local target=$1
  if path_contains "$PROTECTED_BITGONG_WWW" "$target" \
    || path_contains "$target" "$PROTECTED_BITGONG_WWW"; then
    fail "target must not contain or be inside the protected Bitgongjakso www repository"
  fi
}

check_protected_www_repository() {
  local repository head status
  repository=$(
    canonical_existing_regular_directory \
      "$PROTECTED_BITGONG_WWW" "protected Bitgongjakso www repository"
  )
  [[ "$repository" == "$PROTECTED_BITGONG_WWW" ]] \
    || fail "protected Bitgongjakso www repository canonical identity changed"
  head=$(git -C "$repository" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
    || fail "protected Bitgongjakso www repository has no valid HEAD"
  status=$(git -C "$repository" status --porcelain=v1 --untracked-files=all)
  [[ -z "$status" ]] || fail "protected Bitgongjakso www repository is not clean"
  printf '%s\n' "$head"
}

validate_target_identities() {
  if [[ "$ARG_FIXTURE_MODE" == 1 ]]; then
    local fixture_root
    fixture_root=$(dirname "$ARG_SOURCE")
    [[ "$ARG_KALXAS_TARGET" == "$fixture_root/run/kalxas/cardano-bean" ]] \
      || fail "fixture Kalxas target must equal its sandbox mapping"
    [[ "$ARG_BITGONG_TARGET" == \
      "$fixture_root/run/bitgongjakso/cardano-bean" ]] \
      || fail "fixture Bitgongjakso target must equal its sandbox mapping"
    ARG_PROTECTED_WWW_HEAD=FIXTURE_PROTECTED_WWW_NOT_ACCESSED
  else
    [[ "$ARG_KALXAS_TARGET" == "$PRODUCTION_KALXAS_TARGET" ]] \
      || fail "Kalxas target must equal the ADR-0041 local repository identity"
    [[ "$ARG_BITGONG_TARGET" == "$PRODUCTION_BITGONG_TARGET" ]] \
      || fail "Bitgongjakso target must equal the ADR-0041 local repository identity"
    ARG_PROTECTED_WWW_HEAD=$(check_protected_www_repository)
  fi
}

validate_common_inputs() {
  local phase=$1
  [[ "$ARG_CUT_SHA" =~ ^[0-9a-f]{40}$ ]] \
    || fail "CUT_SHA must be a full lowercase 40-hex commit"
  ARG_SOURCE=$(canonical_existing_dir "$ARG_SOURCE" "source repository")
  ARG_ARTIFACT_REPOSITORY=$(
    canonical_existing_dir "$ARG_ARTIFACT_REPOSITORY" "artifact repository"
  )
  ARG_ARTIFACT_TUPLE=$(canonical_file "$ARG_ARTIFACT_TUPLE" "artifact tuple")
  ARG_LOCAL_SPLIT_ACCEPTANCE=$(
    canonical_existing_regular_directory \
      "$ARG_LOCAL_SPLIT_ACCEPTANCE" "local split acceptance bundle"
  )
  ARG_PROOF_TOOL_ROOT=$(
    canonical_existing_regular_directory "$ARG_PROOF_TOOL_ROOT" "proof tool root"
  )
  ARG_EXPECTED_GIT=$(canonical_file "$ARG_EXPECTED_GIT" "expected Git executable")
  ARG_EXPECTED_GIT_FILTER_REPO=$(
    canonical_file \
      "$ARG_EXPECTED_GIT_FILTER_REPO" "expected git-filter-repo executable"
  )
  ARG_EXPECTED_GITLEAKS=$(
    canonical_file "$ARG_EXPECTED_GITLEAKS" "expected gitleaks executable"
  )
  activate_git_authority
  ARG_EXPECTED_GRADLE=$(
    canonical_file "$ARG_EXPECTED_GRADLE" "expected Gradle executable"
  )
  ARG_EXPECTED_JAVA=$(
    canonical_file "$ARG_EXPECTED_JAVA" "expected Java executable"
  )
  ARG_EXPECTED_CARGO=$(
    canonical_file "$ARG_EXPECTED_CARGO" "expected Cargo executable"
  )
  ARG_EXPECTED_RUSTC=$(
    canonical_file "$ARG_EXPECTED_RUSTC" "expected Rust compiler"
  )
  ARG_EXPECTED_JAVA_HOME=$(
    canonical_existing_regular_directory "$ARG_EXPECTED_JAVA_HOME" \
      "expected Java home"
  )
  ARG_EXPECTED_LIBSODIUM=$(
    canonical_existing_regular_directory "$ARG_EXPECTED_LIBSODIUM" \
      "expected libsodium directory"
  )
  ARG_EXPECTED_LIBBLST=$(
    canonical_existing_regular_directory "$ARG_EXPECTED_LIBBLST" \
      "expected libblst directory"
  )
  ARG_EXPECTED_LIBSECP256K1=$(
    canonical_existing_regular_directory "$ARG_EXPECTED_LIBSECP256K1" \
      "expected libsecp256k1 directory"
  )
  ARG_ZW3RK_NOTICE=$(canonical_file "$ARG_ZW3RK_NOTICE" "zw3rk NOTICE")
  ARG_BITGONG_NOTICE=$(
    canonical_file "$ARG_BITGONG_NOTICE" "Bitgongjakso NOTICE"
  )
  ARG_KALXAS_NOTICE=$(canonical_file "$ARG_KALXAS_NOTICE" "Kalxas NOTICE")
  ARG_PRUNE_AUTHORITY=$(
    canonical_file "$ARG_PRUNE_AUTHORITY" "zw3rk prune authority"
  )
  ARG_ARCHIVE_AUTHORITY=$(
    canonical_file \
      "$ARG_ARCHIVE_AUTHORITY" "coordinator archive authority"
  )
  ARG_ZW3RK_OWNER_PROOF=$(
    canonical_existing_regular_directory \
      "$ARG_ZW3RK_OWNER_PROOF" "zw3rk owner proof bundle"
  )
  ARG_BITGONG_OWNER_PROOF=$(
    canonical_existing_regular_directory \
      "$ARG_BITGONG_OWNER_PROOF" "Bitgongjakso owner proof bundle"
  )
  ARG_KALXAS_OWNER_PROOF=$(
    canonical_existing_regular_directory \
      "$ARG_KALXAS_OWNER_PROOF" "Kalxas owner proof bundle"
  )
  ARG_KALXAS_TARGET=$(
    canonical_destination_path "$ARG_KALXAS_TARGET" "Kalxas target"
  )
  ARG_BITGONG_TARGET=$(
    canonical_destination_path "$ARG_BITGONG_TARGET" "Bitgongjakso target"
  )
  ARG_ZW3RK_PRUNE=$(
    canonical_destination_path "$ARG_ZW3RK_PRUNE" "zw3rk prune staging"
  )
  assert_target_outside_protected_www "$ARG_KALXAS_TARGET"
  assert_target_outside_protected_www "$ARG_BITGONG_TARGET"
  if [[ "$phase" == prepare ]]; then
    ARG_ARCHIVE=$(canonical_absent_path "$ARG_ARCHIVE" "coordinator archive")
    [[ ! -e "$ARG_KALXAS_TARGET" && ! -L "$ARG_KALXAS_TARGET" ]] \
      || fail "Kalxas target must be absent and not a symlink: $ARG_KALXAS_TARGET"
    [[ ! -e "$ARG_BITGONG_TARGET" && ! -L "$ARG_BITGONG_TARGET" ]] \
      || fail "Bitgongjakso target must be absent and not a symlink: $ARG_BITGONG_TARGET"
    [[ ! -e "$ARG_ZW3RK_PRUNE" && ! -L "$ARG_ZW3RK_PRUNE" ]] \
      || fail "zw3rk prune staging must be absent and not a symlink: $ARG_ZW3RK_PRUNE"
  else
    ARG_ARCHIVE=$(canonical_existing_dir "$ARG_ARCHIVE" "coordinator archive")
    assert_private_archive_root "$ARG_ARCHIVE"
  fi
  validate_archive_authority "$ARG_ARCHIVE_AUTHORITY" "$ARG_ARCHIVE"
  if path_contains "$ARG_ARCHIVE" "$ARG_ARCHIVE_AUTHORITY"; then
    fail "coordinator archive authority must remain external to the archive"
  fi
  local protected_output
  for protected_output in "$ARG_ARTIFACT_REPOSITORY" "$ARG_KALXAS_TARGET" \
    "$ARG_BITGONG_TARGET" "$ARG_ARCHIVE" "$ARG_ZW3RK_PRUNE" \
    "$ARG_LOCAL_SPLIT_ACCEPTANCE" \
    "$ARG_PROOF_TOOL_ROOT" "$ARG_EXPECTED_JAVA_HOME" \
    "$ARG_EXPECTED_LIBSODIUM" "$ARG_EXPECTED_LIBBLST" \
    "$ARG_EXPECTED_LIBSECP256K1" \
    "$ARG_ZW3RK_OWNER_PROOF" "$ARG_BITGONG_OWNER_PROOF" \
    "$ARG_KALXAS_OWNER_PROOF"; do
    if path_contains "$PROTECTED_BITGONG_WWW" "$protected_output" \
      || path_contains "$protected_output" "$PROTECTED_BITGONG_WWW"; then
      fail "split path must not contain or be inside the protected Bitgongjakso www repository"
    fi
  done
  if [[ "$phase" == stage-zw3rk-prune ]]; then
    ARG_DOWNSTREAM_VALIDATION=$(
      canonical_file "$ARG_DOWNSTREAM_VALIDATION" "downstream validation"
    )
  fi
  assert_distinct_paths \
    "$ARG_KALXAS_TARGET" "$ARG_BITGONG_TARGET" "$ARG_ARCHIVE" "$ARG_ZW3RK_PRUNE"
  assert_distinct_paths \
    "$ARG_ARTIFACT_REPOSITORY" "$ARG_KALXAS_TARGET" "$ARG_BITGONG_TARGET" \
    "$ARG_ARCHIVE" "$ARG_ZW3RK_PRUNE" "$ARG_ZW3RK_OWNER_PROOF" \
    "$ARG_BITGONG_OWNER_PROOF" "$ARG_KALXAS_OWNER_PROOF" \
    "$ARG_LOCAL_SPLIT_ACCEPTANCE" "$ARG_PROOF_TOOL_ROOT" \
    "$ARG_EXPECTED_JAVA_HOME" "$ARG_EXPECTED_LIBSODIUM" \
    "$ARG_EXPECTED_LIBBLST" "$ARG_EXPECTED_LIBSECP256K1"
  validate_target_identities
  assert_outside_source \
    "$ARG_SOURCE" "$ARG_ARCHIVE_AUTHORITY" \
    "coordinator archive authority"
  assert_outside_source \
    "$ARG_SOURCE" "$ARG_ZW3RK_OWNER_PROOF" "zw3rk owner proof bundle"
  assert_outside_source \
    "$ARG_SOURCE" "$ARG_BITGONG_OWNER_PROOF" \
    "Bitgongjakso owner proof bundle"
  assert_outside_source \
    "$ARG_SOURCE" "$ARG_KALXAS_OWNER_PROOF" "Kalxas owner proof bundle"
  assert_outside_source \
    "$ARG_SOURCE" "$ARG_LOCAL_SPLIT_ACCEPTANCE" \
    "local split acceptance bundle"
  assert_outside_source "$ARG_SOURCE" "$ARG_PROOF_TOOL_ROOT" "proof tool root"
  local output
  for output in "$ARG_ARTIFACT_REPOSITORY" "$ARG_KALXAS_TARGET" \
    "$ARG_BITGONG_TARGET" "$ARG_ARCHIVE" "$ARG_ZW3RK_PRUNE"; do
    assert_outside_source "$ARG_SOURCE" "$output" "split output"
  done
  [[ ! -L "$ARG_SOURCE/LICENSE" && -f "$ARG_SOURCE/LICENSE" ]] \
    || fail "source LICENSE is absent or a symlink"
  [[ ! -L "$ARG_SOURCE/config/license-header.txt" \
    && -f "$ARG_SOURCE/config/license-header.txt" ]] \
    || fail "source license header is absent or a symlink"
  require_committed_helpers "$ARG_SOURCE"
  check_source_identity "$ARG_SOURCE" "$ARG_CUT_SHA"
  verify_owner_proof_bundle "$ARG_ZW3RK_OWNER_PROOF" zw3rk >/dev/null
  verify_owner_proof_bundle \
    "$ARG_BITGONG_OWNER_PROOF" bitgongjakso >/dev/null
  verify_owner_proof_bundle "$ARG_KALXAS_OWNER_PROOF" kalxas >/dev/null
  assert_immutable_bundle_tree \
    "$ARG_LOCAL_SPLIT_ACCEPTANCE" "local split acceptance"
  verify_local_split_acceptance \
    "$ARG_SOURCE" "$ARG_LOCAL_SPLIT_ACCEPTANCE" "$ARG_ARTIFACT_TUPLE" \
    "$ARG_ZW3RK_OWNER_PROOF" "$ARG_BITGONG_OWNER_PROOF" \
    "$ARG_KALXAS_OWNER_PROOF" >/dev/null
  check_artifact_tuple \
    "$ARG_ARTIFACT_TUPLE" "$ARG_ARTIFACT_REPOSITORY" "$ARG_CUT_SHA"
  if [[ "$ARG_FIXTURE_MODE" == 1 ]]; then
    [[ -f "$ARG_SOURCE/.bean-split-runner-fixture" \
      && ! -L "$ARG_SOURCE/.bean-split-runner-fixture" \
      && $(<"$ARG_SOURCE/.bean-split-runner-fixture") == \
        bean-local-three-owner-split-fixture-v1 ]] \
      || fail "--fixture-mode requires the committed split-runner fixture marker"
    local fixture_root
    fixture_root=$(dirname "$ARG_SOURCE")
    for output in "$ARG_ARTIFACT_REPOSITORY" "$ARG_KALXAS_TARGET" \
      "$ARG_BITGONG_TARGET" "$ARG_ARCHIVE" "$ARG_ZW3RK_PRUNE" \
      "$ARG_ZW3RK_OWNER_PROOF" "$ARG_BITGONG_OWNER_PROOF" \
      "$ARG_KALXAS_OWNER_PROOF" "$ARG_LOCAL_SPLIT_ACCEPTANCE" \
      "$ARG_PROOF_TOOL_ROOT" "$ARG_EXPECTED_GIT" \
      "$ARG_EXPECTED_GIT_FILTER_REPO" "$ARG_EXPECTED_GITLEAKS" \
      "$ARG_EXPECTED_GRADLE" \
      "$ARG_EXPECTED_JAVA" "$ARG_EXPECTED_CARGO" "$ARG_EXPECTED_RUSTC" \
      "$ARG_EXPECTED_JAVA_HOME" "$ARG_EXPECTED_LIBSODIUM" \
      "$ARG_EXPECTED_LIBBLST" "$ARG_EXPECTED_LIBSECP256K1"; do
      path_contains "$fixture_root" "$output" \
        || fail "--fixture-mode output escapes the fixture sandbox: $output"
    done
  else
    check_no_active_forge_or_gradle
    check_exact_tools
  fi
}

validate_prune_authority() {
  local authority=$1
  local source=$2
  local cut_sha=$3
  [[ $(property "$authority" format) == \
    bean-zw3rk-prune-rehearsal-authority-v1 ]] \
    || fail "zw3rk prune authority has the wrong format"
  [[ $(property "$authority" cut_sha) == "$cut_sha" ]] \
    || fail "zw3rk prune authority CUT_SHA mismatch"
  [[ $(property "$authority" scope) == ZW3RK_PRUNE_REHEARSAL_ONLY ]] \
    || fail "zw3rk prune authority must be rehearsal-only"
  local authority_source
  authority_source=$(
    canonical_existing_dir "$(property "$authority" source_repository)" \
      "zw3rk prune authority source repository"
  )
  [[ "$authority_source" == "$source" ]] \
    || fail "zw3rk prune authority source repository mismatch"
}

validate_archive() {
  local archive=$1
  [[ -f "$archive/plan.properties" && ! -L "$archive/plan.properties" \
    && -f "$archive/state.properties" && ! -L "$archive/state.properties" ]] \
    || fail "coordinator archive lacks regular plan/state"
  [[ $(property "$archive/plan.properties" format) == \
    bean-local-three-owner-split-plan-v1 ]] \
    || fail "coordinator archive plan has the wrong format"
  [[ $(property "$archive/state.properties" plan_sha256) == \
    "$(sha256_file "$archive/plan.properties")" ]] \
    || fail "coordinator archive plan/state integrity mismatch"
  local key
  for key in coordinator_archive_authority \
    coordinator_archive_authority_sha256 \
    coordinator_archive_approved_path; do
    [[ $(property "$archive/state.properties" "$key") == \
      "$(property "$archive/plan.properties" "$key")" ]] \
      || fail "coordinator archive plan/state authority binding mismatch"
  done
  assert_archive_symlink_free "$archive"
}

assert_plan_binding() {
  local plan=$1
  [[ $(property "$plan" fixture_mode) == "$ARG_FIXTURE_MODE" ]] \
    || fail "explicit fixture mode differs from prepared authority"
  [[ $(property "$plan" cut_sha) == "$ARG_CUT_SHA" ]] \
    || fail "explicit CUT_SHA differs from prepared authority"
  [[ $(property "$plan" source_repository) == "$ARG_SOURCE" ]] \
    || fail "explicit source repository differs from prepared authority"
  [[ $(property "$plan" artifact_repository) == "$ARG_ARTIFACT_REPOSITORY" ]] \
    || fail "explicit artifact repository differs from prepared authority"
  [[ $(property "$plan" artifact_tuple) == "$ARG_ARTIFACT_TUPLE" ]] \
    || fail "explicit artifact tuple differs from prepared authority"
  [[ $(property "$plan" local_split_acceptance_bundle) == \
    "$ARG_LOCAL_SPLIT_ACCEPTANCE" ]] \
    || fail "explicit local split acceptance differs from prepared authority"
  local binding argument
  for binding in \
    proof_tool_root expected_git expected_git_filter_repo expected_gitleaks \
    expected_gradle expected_java expected_cargo \
    expected_rustc expected_java_home expected_libsodium expected_libblst \
    expected_libsecp256k1; do
    case "$binding" in
      proof_tool_root) argument=$ARG_PROOF_TOOL_ROOT ;;
      expected_git) argument=$ARG_EXPECTED_GIT ;;
      expected_git_filter_repo) argument=$ARG_EXPECTED_GIT_FILTER_REPO ;;
      expected_gitleaks) argument=$ARG_EXPECTED_GITLEAKS ;;
      expected_gradle) argument=$ARG_EXPECTED_GRADLE ;;
      expected_java) argument=$ARG_EXPECTED_JAVA ;;
      expected_cargo) argument=$ARG_EXPECTED_CARGO ;;
      expected_rustc) argument=$ARG_EXPECTED_RUSTC ;;
      expected_java_home) argument=$ARG_EXPECTED_JAVA_HOME ;;
      expected_libsodium) argument=$ARG_EXPECTED_LIBSODIUM ;;
      expected_libblst) argument=$ARG_EXPECTED_LIBBLST ;;
      expected_libsecp256k1) argument=$ARG_EXPECTED_LIBSECP256K1 ;;
    esac
    [[ $(property "$plan" "$binding") == "$argument" ]] \
      || fail "explicit machine proof authority differs from prepared binding: $binding"
  done
  [[ $(property "$plan" expected_git_sha256) == "$ARG_EXPECTED_GIT_SHA256" \
    && $(property "$plan" expected_git_filter_repo_sha256) == \
      "$ARG_EXPECTED_GIT_FILTER_REPO_SHA256" \
    && $(property "$plan" expected_gitleaks_sha256) == \
      "$ARG_EXPECTED_GITLEAKS_SHA256" ]] \
    || fail "repository tool bytes differ from prepared authority"
  [[ $(property "$plan" zw3rk_notice) == "$ARG_ZW3RK_NOTICE" ]] \
    || fail "explicit zw3rk NOTICE differs from prepared authority"
  [[ $(property "$plan" bitgongjakso_notice) == "$ARG_BITGONG_NOTICE" ]] \
    || fail "explicit Bitgongjakso NOTICE differs from prepared authority"
  [[ $(property "$plan" kalxas_notice) == "$ARG_KALXAS_NOTICE" ]] \
    || fail "explicit Kalxas NOTICE differs from prepared authority"
  [[ $(property "$plan" kalxas_target) == "$ARG_KALXAS_TARGET" ]] \
    || fail "explicit Kalxas target differs from prepared authority"
  [[ $(property "$plan" bitgongjakso_target) == "$ARG_BITGONG_TARGET" ]] \
    || fail "explicit Bitgongjakso target differs from prepared authority"
  [[ $(property "$plan" coordinator_archive) == "$ARG_ARCHIVE" ]] \
    || fail "explicit coordinator archive differs from prepared authority"
  [[ $(property "$plan" coordinator_archive_authority) == \
    "$ARG_ARCHIVE_AUTHORITY" ]] \
    || fail "explicit coordinator archive authority differs from prepared authority"
  [[ $(property "$plan" coordinator_archive_approved_path) == "$ARG_ARCHIVE" ]] \
    || fail "prepared archive approval differs from explicit coordinator archive"
  [[ $(property "$plan" zw3rk_owner_proof_bundle) == "$ARG_ZW3RK_OWNER_PROOF" ]] \
    || fail "explicit zw3rk owner proof bundle differs from prepared authority"
  [[ $(property "$plan" bitgongjakso_owner_proof_bundle) == \
    "$ARG_BITGONG_OWNER_PROOF" ]] \
    || fail "explicit Bitgongjakso owner proof bundle differs from prepared authority"
  [[ $(property "$plan" kalxas_owner_proof_bundle) == \
    "$ARG_KALXAS_OWNER_PROOF" ]] \
    || fail "explicit Kalxas owner proof bundle differs from prepared authority"
  [[ $(property "$plan" zw3rk_prune_staging) == "$ARG_ZW3RK_PRUNE" ]] \
    || fail "explicit zw3rk prune staging differs from prepared authority"
  [[ $(property "$plan" zw3rk_prune_authority) == "$ARG_PRUNE_AUTHORITY" ]] \
    || fail "explicit zw3rk prune authority differs from prepared authority"
  [[ $(property "$plan" protected_bitgong_www_head) == \
    "$ARG_PROTECTED_WWW_HEAD" ]] \
    || fail "protected Bitgongjakso www HEAD differs from prepared authority"
}

check_bound_inputs() {
  local archive=$1
  local plan="$archive/plan.properties"
  assert_caller_file_unchanged \
    "$ARG_ARTIFACT_TUPLE" "$(property "$plan" artifact_tuple_identity)" \
    "$(property "$plan" artifact_tuple_sha256)" "artifact tuple"
  assert_acceptance_unchanged \
    "$ARG_LOCAL_SPLIT_ACCEPTANCE" \
    "$(property "$plan" local_split_acceptance_identity)" \
    "$(property "$plan" local_split_acceptance_manifest_sha256)"
  assert_caller_file_unchanged \
    "$ARG_ZW3RK_NOTICE" "$(property "$plan" zw3rk_notice_identity)" \
    "$(property "$plan" zw3rk_notice_sha256)" "zw3rk NOTICE"
  assert_caller_file_unchanged \
    "$ARG_BITGONG_NOTICE" "$(property "$plan" bitgongjakso_notice_identity)" \
    "$(property "$plan" bitgongjakso_notice_sha256)" "Bitgongjakso NOTICE"
  assert_caller_file_unchanged \
    "$ARG_KALXAS_NOTICE" "$(property "$plan" kalxas_notice_identity)" \
    "$(property "$plan" kalxas_notice_sha256)" "Kalxas NOTICE"
  assert_caller_file_unchanged \
    "$ARG_PRUNE_AUTHORITY" "$(property "$plan" zw3rk_prune_authority_identity)" \
    "$(property "$plan" zw3rk_prune_authority_sha256)" "zw3rk prune authority"
  assert_caller_file_unchanged \
    "$ARG_ARCHIVE_AUTHORITY" \
    "$(property "$plan" coordinator_archive_authority_identity)" \
    "$(property "$plan" coordinator_archive_authority_sha256)" \
    "coordinator archive authority"
  assert_caller_bundle_unchanged \
    "$ARG_ZW3RK_OWNER_PROOF" "$(property "$plan" zw3rk_owner_proof_identity)" \
    "$(property "$plan" zw3rk_owner_proof_manifest_sha256)" zw3rk
  assert_caller_bundle_unchanged \
    "$ARG_BITGONG_OWNER_PROOF" \
    "$(property "$plan" bitgongjakso_owner_proof_identity)" \
    "$(property "$plan" bitgongjakso_owner_proof_manifest_sha256)" \
    bitgongjakso
  assert_caller_bundle_unchanged \
    "$ARG_KALXAS_OWNER_PROOF" \
    "$(property "$plan" kalxas_owner_proof_identity)" \
    "$(property "$plan" kalxas_owner_proof_manifest_sha256)" kalxas
  local owner captured_bundle expected_manifest_sha
  for owner in zw3rk bitgongjakso kalxas; do
    captured_bundle="$archive/inputs/$owner-owner-proof"
    [[ -d "$captured_bundle" && ! -L "$captured_bundle" \
      && -O "$captured_bundle" ]] \
      || fail "captured $owner owner proof is absent, non-regular, or a symlink"
    verify_owner_proof_bundle "$captured_bundle" "$owner" >/dev/null
    expected_manifest_sha=$(
      property "$plan" "${owner}_owner_proof_manifest_sha256"
    )
    [[ $(sha256_file "$captured_bundle/manifest.tsv") == \
      "$expected_manifest_sha" ]] \
      || fail "captured $owner owner proof differs from prepared authority"
  done
  local captured_acceptance="$archive/inputs/local-split-acceptance"
  [[ -d "$captured_acceptance" && ! -L "$captured_acceptance" \
    && -O "$captured_acceptance" ]] \
    || fail "captured local split acceptance is absent or a symlink"
  assert_immutable_bundle_tree \
    "$captured_acceptance" "captured local split acceptance"
  [[ "$(sha256_file "$captured_acceptance/manifest.tsv")" == \
    "$(property "$plan" local_split_acceptance_manifest_sha256)" ]] \
    || fail "captured local split acceptance differs from prepared authority"
  verify_local_split_acceptance \
    "$ARG_SOURCE" "$captured_acceptance" \
    "$archive/inputs/artifact-tuple.properties" \
    "$archive/inputs/zw3rk-owner-proof" \
    "$archive/inputs/bitgongjakso-owner-proof" \
    "$archive/inputs/kalxas-owner-proof" >/dev/null
  local captured key expected label
  for key in artifact_tuple zw3rk_notice bitgongjakso_notice kalxas_notice \
    zw3rk_prune_authority coordinator_archive_authority; do
    case "$key" in
      artifact_tuple)
        captured="$archive/inputs/artifact-tuple.properties"
        label="artifact tuple"
        ;;
      zw3rk_notice) captured="$archive/inputs/zw3rk.NOTICE"; label="zw3rk NOTICE" ;;
      bitgongjakso_notice)
        captured="$archive/inputs/bitgongjakso.NOTICE"
        label="Bitgongjakso NOTICE"
        ;;
      kalxas_notice) captured="$archive/inputs/kalxas.NOTICE"; label="Kalxas NOTICE" ;;
      zw3rk_prune_authority)
        captured="$archive/inputs/zw3rk-prune-authority.properties"
        label="zw3rk prune authority"
        ;;
      coordinator_archive_authority)
        captured="$archive/inputs/coordinator-archive-authority.properties"
        label="coordinator archive authority"
        ;;
    esac
    [[ -f "$captured" && ! -L "$captured" && -O "$captured" ]] \
      || fail "captured $label is absent, non-regular, or a symlink"
    expected=$(property "$plan" "${key}_sha256")
    [[ $(sha256_file "$captured") == "$expected" ]] \
      || fail "captured $label bytes differ from prepared authority"
  done
  validate_prune_authority \
    "$archive/inputs/zw3rk-prune-authority.properties" "$ARG_SOURCE" "$ARG_CUT_SHA"
  validate_archive_authority \
    "$archive/inputs/coordinator-archive-authority.properties" "$ARG_ARCHIVE"
  validate_archive_authority "$ARG_ARCHIVE_AUTHORITY" "$ARG_ARCHIVE"
  check_artifact_tuple \
    "$archive/inputs/artifact-tuple.properties" "$ARG_ARTIFACT_REPOSITORY" \
    "$ARG_CUT_SHA"
  check_artifact_tuple \
    "$ARG_ARTIFACT_TUPLE" "$ARG_ARTIFACT_REPOSITORY" "$ARG_CUT_SHA"
}

cleanup_prepare_global() {
  if [[ "$PREPARE_CLEANUP" == 1 && -n "$PREPARE_STAGE" ]]; then
    find -P "$PREPARE_STAGE" -type d -exec chmod u+rwx {} + 2>/dev/null || true
    rm -rf "$PREPARE_STAGE"
  fi
}

handle_prepare_exit() {
  local exit_code=$1
  trap - EXIT
  cleanup_prepare_global
  cleanup_git_authority || exit_code=1
  exit "$exit_code"
}

handle_prepare_signal() {
  local exit_code=$1
  trap - EXIT INT TERM HUP
  cleanup_prepare_global
  cleanup_git_authority || exit_code=1
  exit "$exit_code"
}

candidate_exact() {
  local repository=$1
  local expected_inode=$2
  local expected_head=$3
  local expected_tree=$4
  local source=$5
  local identity head temporary actual_tree
  [[ ! -L "$repository" && -d "$repository" ]] || return 1
  identity=$(path_identity "$repository" directory 2>/dev/null) || return 1
  [[ "$identity" == "$expected_inode" ]] || return 1
  head=$(git -C "$repository" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
    || return 1
  [[ "$head" == "$expected_head" ]] || return 1
  [[ -z $(git -C "$repository" status --porcelain=v1 --untracked-files=all) ]] \
    || return 1
  [[ -z $(git -C "$repository" remote) ]] || return 1
  [[ -z $(find "$repository" -path "$repository/.git" -prune -o \
    -type l -print -quit) ]] || return 1
  temporary=$(mktemp "${TMPDIR:-/tmp}/bean-recovery-tree.XXXXXX")
  rm -f "$temporary"
  if ! generate_tree_ledger "$source" "$repository" "$temporary" >/dev/null 2>&1; then
    rm -f "$temporary"
    return 1
  fi
  actual_tree=$(sha256_file "$temporary")
  rm -f "$temporary"
  [[ "$actual_tree" == "$expected_tree" ]]
}

safe_move_back() {
  local label=$1
  local target=$2
  local stage=$3
  local inode=$4
  local head=$5
  local tree=$6
  local source=$7
  [[ ! -e "$stage" && ! -L "$stage" ]] || {
    printf 'local split runner: %s stage unexpectedly exists; recovery stopped\n' \
      "$label" >&2
    return 1
  }
  if ! candidate_exact "$target" "$inode" "$head" "$tree" "$source"; then
    printf 'local split runner: unexpected replacement %s target; preserved in place\n' \
      "$label" >&2
    return 1
  fi
  if ! mv "$target" "$stage"; then
    printf 'local split runner: failed to move exact %s target back to staging\n' \
      "$label" >&2
    return 1
  fi
  if ! candidate_exact "$stage" "$inode" "$head" "$tree" "$source"; then
    printf 'local split runner: %s rollback destination failed exact verification\n' \
      "$label" >&2
    return 1
  fi
}

publish_prepared_exact() {
  [[ ! -e "$PUBLISH_KALXAS_TARGET" && ! -L "$PUBLISH_KALXAS_TARGET" \
    && ! -e "$PUBLISH_BITGONG_TARGET" && ! -L "$PUBLISH_BITGONG_TARGET" ]] \
    || return 1
  candidate_exact \
    "$PUBLISH_KALXAS_STAGE" "$PUBLISH_KALXAS_INODE" "$PUBLISH_KALXAS_HEAD" \
    "$PUBLISH_KALXAS_TREE" "$PUBLISH_SOURCE" \
    && candidate_exact \
      "$PUBLISH_BITGONG_STAGE" "$PUBLISH_BITGONG_INODE" "$PUBLISH_BITGONG_HEAD" \
      "$PUBLISH_BITGONG_TREE" "$PUBLISH_SOURCE"
}

rollback_publish_global() {
  local failed=0
  if [[ "$PUBLISH_BITGONG_MOVED" == 1 \
    || ( ! -e "$PUBLISH_BITGONG_STAGE" \
      && ( -e "$PUBLISH_BITGONG_TARGET" || -L "$PUBLISH_BITGONG_TARGET" ) ) ]]; then
    safe_move_back \
      Bitgongjakso "$PUBLISH_BITGONG_TARGET" "$PUBLISH_BITGONG_STAGE" \
      "$PUBLISH_BITGONG_INODE" "$PUBLISH_BITGONG_HEAD" "$PUBLISH_BITGONG_TREE" \
      "$PUBLISH_SOURCE" || failed=1
  fi
  if [[ "$PUBLISH_KALXAS_MOVED" == 1 \
    || ( ! -e "$PUBLISH_KALXAS_STAGE" \
      && ( -e "$PUBLISH_KALXAS_TARGET" || -L "$PUBLISH_KALXAS_TARGET" ) ) ]]; then
    safe_move_back \
      Kalxas "$PUBLISH_KALXAS_TARGET" "$PUBLISH_KALXAS_STAGE" \
      "$PUBLISH_KALXAS_INODE" "$PUBLISH_KALXAS_HEAD" "$PUBLISH_KALXAS_TREE" \
      "$PUBLISH_SOURCE" || failed=1
  fi
  if [[ "$failed" == 0 && "$PUBLISH_MOVE_FAILED" == 0 ]] \
    && publish_prepared_exact; then
    write_state "$PUBLISH_ARCHIVE" PREPARED
    return 0
  fi
  printf '%s\n' \
    'local split runner: publication rollback incomplete; journal remains PUBLISHING' \
    >&2
  return 1
}

handle_publish_exit() {
  local exit_code=$1
  trap - EXIT INT TERM HUP
  if [[ "$PUBLISH_SUCCESS" == 0 ]]; then
    rollback_publish_global || true
  fi
  cleanup_git_authority || exit_code=1
  exit "$exit_code"
}

handle_publish_signal() {
  local exit_code=$1
  trap - EXIT INT TERM HUP
  rollback_publish_global || true
  cleanup_git_authority || exit_code=1
  exit "$exit_code"
}

remove_exact_file() {
  local label=$1
  local path=$2
  local expected_inode=$3
  local expected_sha=$4
  local actual_inode
  [[ -e "$path" || -L "$path" ]] || return 0
  actual_inode=$(path_identity "$path" file 2>/dev/null) || {
    printf 'local split runner: unexpected replacement %s; preserved in place\n' \
      "$label" >&2
    return 1
  }
  local actual_sha
  actual_sha=$(sha256_file "$path")
  actual_inode=$(path_identity "$path" file 2>/dev/null) || {
    printf 'local split runner: unexpected replacement %s; preserved in place\n' \
      "$label" >&2
    return 1
  }
  if [[ "$actual_inode" != "$expected_inode" \
    || "$actual_sha" != "$expected_sha" ]]; then
    printf 'local split runner: unexpected replacement %s; preserved in place\n' \
      "$label" >&2
    return 1
  fi
  if ! rm "$path"; then
    printf 'local split runner: failed to remove exact %s\n' "$label" >&2
    return 1
  fi
  [[ ! -e "$path" && ! -L "$path" ]] || {
    printf 'local split runner: exact %s remained after removal\n' "$label" >&2
    return 1
  }
}

cleanup_zw3rk_validation_global() {
  local failed=0
  if [[ -n "$ZW3RK_VALIDATION_INODE" ]]; then
    if [[ -e "$ZW3RK_VALIDATION_CAPTURE" || -L "$ZW3RK_VALIDATION_CAPTURE" \
      || -e "$ZW3RK_VALIDATION_EVIDENCE" || -L "$ZW3RK_VALIDATION_EVIDENCE" ]]; then
      if [[ ( -e "$ZW3RK_VALIDATION_CAPTURE" || -L "$ZW3RK_VALIDATION_CAPTURE" ) \
        && ( -e "$ZW3RK_VALIDATION_EVIDENCE" || -L "$ZW3RK_VALIDATION_EVIDENCE" ) ]]; then
        printf '%s\n' \
          'local split runner: validation capture and evidence both exist; preserved in place' \
          >&2
        failed=1
      elif [[ -e "$ZW3RK_VALIDATION_EVIDENCE" \
        || -L "$ZW3RK_VALIDATION_EVIDENCE" ]]; then
        remove_exact_file \
          "downstream validation evidence" "$ZW3RK_VALIDATION_EVIDENCE" \
          "$ZW3RK_VALIDATION_INODE" "$ZW3RK_VALIDATION_SHA256" || failed=1
      else
        remove_exact_file \
          "downstream validation capture" "$ZW3RK_VALIDATION_CAPTURE" \
          "$ZW3RK_VALIDATION_INODE" "$ZW3RK_VALIDATION_SHA256" || failed=1
      fi
    fi
  fi
  if [[ -n "$ZW3RK_VALIDATION_SHA_INODE" ]]; then
    if [[ ( -e "$ZW3RK_VALIDATION_SHA_CAPTURE" \
      || -L "$ZW3RK_VALIDATION_SHA_CAPTURE" ) \
      && ( -e "$ZW3RK_VALIDATION_SHA_EVIDENCE" \
        || -L "$ZW3RK_VALIDATION_SHA_EVIDENCE" ) ]]; then
      printf '%s\n' \
        'local split runner: validation SHA capture and evidence both exist; preserved in place' \
        >&2
      failed=1
    elif [[ -e "$ZW3RK_VALIDATION_SHA_EVIDENCE" \
      || -L "$ZW3RK_VALIDATION_SHA_EVIDENCE" ]]; then
      remove_exact_file \
        "downstream validation SHA evidence" "$ZW3RK_VALIDATION_SHA_EVIDENCE" \
        "$ZW3RK_VALIDATION_SHA_INODE" "$ZW3RK_VALIDATION_SHA_SHA256" || failed=1
    elif [[ -e "$ZW3RK_VALIDATION_SHA_CAPTURE" \
      || -L "$ZW3RK_VALIDATION_SHA_CAPTURE" ]]; then
      remove_exact_file \
        "downstream validation SHA capture" "$ZW3RK_VALIDATION_SHA_CAPTURE" \
        "$ZW3RK_VALIDATION_SHA_INODE" "$ZW3RK_VALIDATION_SHA_SHA256" || failed=1
    fi
  elif [[ -n "$ZW3RK_VALIDATION_SHA_EVIDENCE" \
    && ( -e "$ZW3RK_VALIDATION_SHA_EVIDENCE" \
      || -L "$ZW3RK_VALIDATION_SHA_EVIDENCE" ) ]]; then
    printf '%s\n' \
      'local split runner: unexpected downstream validation SHA evidence; preserved in place' \
      >&2
    failed=1
  fi
  if [[ -z "$ZW3RK_VALIDATION_SHA_INODE" \
    && -n "$ZW3RK_VALIDATION_SHA_CAPTURE" \
    && ( -e "$ZW3RK_VALIDATION_SHA_CAPTURE" \
      || -L "$ZW3RK_VALIDATION_SHA_CAPTURE" ) ]]; then
    printf '%s\n' \
      'local split runner: unbound downstream validation SHA capture; preserved in place' \
      >&2
    failed=1
  fi
  return "$failed"
}

zw3rk_downstream_exact() {
  [[ ! -e "$ZW3RK_PRUNE_TARGET" && ! -L "$ZW3RK_PRUNE_TARGET" ]] || return 1
  [[ -z "$ZW3RK_VALIDATION_EVIDENCE" \
    || ( ! -e "$ZW3RK_VALIDATION_EVIDENCE" \
      && ! -L "$ZW3RK_VALIDATION_EVIDENCE" ) ]] || return 1
  [[ -z "$ZW3RK_VALIDATION_SHA_EVIDENCE" \
    || ( ! -e "$ZW3RK_VALIDATION_SHA_EVIDENCE" \
      && ! -L "$ZW3RK_VALIDATION_SHA_EVIDENCE" ) ]] || return 1
  [[ -z "$ZW3RK_VALIDATION_CAPTURE" \
    || ( ! -e "$ZW3RK_VALIDATION_CAPTURE" \
      && ! -L "$ZW3RK_VALIDATION_CAPTURE" ) ]] || return 1
  [[ -z "$ZW3RK_VALIDATION_SHA_CAPTURE" \
    || ( ! -e "$ZW3RK_VALIDATION_SHA_CAPTURE" \
      && ! -L "$ZW3RK_VALIDATION_SHA_CAPTURE" ) ]] || return 1
  candidate_exact \
    "$ZW3RK_ARCHIVE_STAGE" "$ZW3RK_EXPECTED_INODE" "$ZW3RK_EXPECTED_HEAD" \
    "$ZW3RK_EXPECTED_TREE" "$ZW3RK_SOURCE"
}

rollback_zw3rk_global() {
  local failed=0
  if [[ "$ZW3RK_STAGE_MOVED" == 1 \
    || ( ! -e "$ZW3RK_ARCHIVE_STAGE" \
      && ( -e "$ZW3RK_PRUNE_TARGET" || -L "$ZW3RK_PRUNE_TARGET" ) ) ]]; then
    safe_move_back \
      zw3rk "$ZW3RK_PRUNE_TARGET" "$ZW3RK_ARCHIVE_STAGE" \
      "$ZW3RK_EXPECTED_INODE" "$ZW3RK_EXPECTED_HEAD" "$ZW3RK_EXPECTED_TREE" \
      "$ZW3RK_SOURCE" || failed=1
  fi
  cleanup_zw3rk_validation_global || failed=1
  if [[ "$failed" == 0 && "$ZW3RK_MOVE_FAILED" == 0 ]] && zw3rk_downstream_exact; then
    write_state "$ZW3RK_ARCHIVE" DOWNSTREAM_PUBLISHED
    return 0
  fi
  printf '%s\n' \
    'local split runner: zw3rk rollback incomplete; journal remains ZW3RK_REHEARSAL_STAGING' \
    >&2
  return 1
}

handle_zw3rk_exit() {
  local exit_code=$1
  trap - EXIT INT TERM HUP
  if [[ "$ZW3RK_STAGE_SUCCESS" == 0 ]]; then
    rollback_zw3rk_global || true
  fi
  cleanup_git_authority || exit_code=1
  exit "$exit_code"
}

handle_zw3rk_signal() {
  local exit_code=$1
  trap - EXIT INT TERM HUP
  rollback_zw3rk_global || true
  cleanup_git_authority || exit_code=1
  exit "$exit_code"
}

prepare_split() {
  parse_common_args prepare "$@"
  validate_common_inputs prepare

  local archive_parent archive_name stage
  archive_parent=$(dirname "$ARG_ARCHIVE")
  archive_name=$(basename "$ARG_ARCHIVE")
  umask 077
  stage=$(mktemp -d "$archive_parent/.$archive_name.staging.XXXXXX")
  PREPARE_STAGE=$stage
  PREPARE_CLEANUP=1
  trap 'handle_prepare_exit $?' EXIT
  trap 'handle_prepare_signal 130' INT
  trap 'handle_prepare_signal 143' TERM
  trap 'handle_prepare_signal 129' HUP
  mkdir -p "$stage/private" "$stage/inputs" "$stage/staged" "$stage/evidence"
  local artifact_identity zw3rk_notice_identity bitgong_notice_identity
  local kalxas_notice_identity authority_identity archive_authority_identity
  local zw3rk_proof_identity bitgong_proof_identity kalxas_proof_identity
  local acceptance_identity
  artifact_identity=$(path_identity "$ARG_ARTIFACT_TUPLE" file)
  zw3rk_notice_identity=$(path_identity "$ARG_ZW3RK_NOTICE" file)
  bitgong_notice_identity=$(path_identity "$ARG_BITGONG_NOTICE" file)
  kalxas_notice_identity=$(path_identity "$ARG_KALXAS_NOTICE" file)
  authority_identity=$(path_identity "$ARG_PRUNE_AUTHORITY" file)
  archive_authority_identity=$(path_identity "$ARG_ARCHIVE_AUTHORITY" file)
  zw3rk_proof_identity=$(path_identity "$ARG_ZW3RK_OWNER_PROOF" directory)
  bitgong_proof_identity=$(
    path_identity "$ARG_BITGONG_OWNER_PROOF" directory
  )
  kalxas_proof_identity=$(path_identity "$ARG_KALXAS_OWNER_PROOF" directory)
  acceptance_identity=$(
    path_identity "$ARG_LOCAL_SPLIT_ACCEPTANCE" directory
  )
  capture_regular_file \
    "$ARG_ARTIFACT_TUPLE" "$stage/inputs/artifact-tuple.properties" \
    "artifact tuple"
  capture_regular_file \
    "$ARG_ZW3RK_NOTICE" "$stage/inputs/zw3rk.NOTICE" "zw3rk NOTICE"
  capture_regular_file \
    "$ARG_BITGONG_NOTICE" "$stage/inputs/bitgongjakso.NOTICE" \
    "Bitgongjakso NOTICE"
  capture_regular_file \
    "$ARG_KALXAS_NOTICE" "$stage/inputs/kalxas.NOTICE" "Kalxas NOTICE"
  capture_regular_file \
    "$ARG_PRUNE_AUTHORITY" \
    "$stage/inputs/zw3rk-prune-authority.properties" "zw3rk prune authority"
  capture_regular_file \
    "$ARG_ARCHIVE_AUTHORITY" \
    "$stage/inputs/coordinator-archive-authority.properties" \
    "coordinator archive authority"
  capture_owner_proof_bundle \
    "$ARG_ZW3RK_OWNER_PROOF" "$stage/inputs/zw3rk-owner-proof" zw3rk \
    "$zw3rk_proof_identity"
  capture_owner_proof_bundle \
    "$ARG_BITGONG_OWNER_PROOF" \
    "$stage/inputs/bitgongjakso-owner-proof" bitgongjakso \
    "$bitgong_proof_identity"
  capture_owner_proof_bundle \
    "$ARG_KALXAS_OWNER_PROOF" "$stage/inputs/kalxas-owner-proof" kalxas \
    "$kalxas_proof_identity"
  capture_local_split_acceptance \
    "$ARG_LOCAL_SPLIT_ACCEPTANCE" \
    "$stage/inputs/local-split-acceptance" "$acceptance_identity"
  validate_prune_authority \
    "$stage/inputs/zw3rk-prune-authority.properties" "$ARG_SOURCE" "$ARG_CUT_SHA"
  validate_archive_authority \
    "$stage/inputs/coordinator-archive-authority.properties" "$ARG_ARCHIVE"
  check_artifact_tuple \
    "$stage/inputs/artifact-tuple.properties" "$ARG_ARTIFACT_REPOSITORY" \
    "$ARG_CUT_SHA"

  local checkout="$stage/private/source"
  assert_git_authority_unchanged
  git clone --quiet --no-local --no-checkout "$ARG_SOURCE" "$checkout"
  git -C "$checkout" checkout --quiet --detach "$ARG_CUT_SHA"
  check_source_identity "$checkout" "$ARG_CUT_SHA"
  run_committed_gates \
    "$checkout" "$ARG_CUT_SHA" "$ARG_ARTIFACT_REPOSITORY" \
    "$stage/inputs/local-split-acceptance" \
    "$stage/private/r12-census-gradle-user-home"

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
    if [[ "$ARG_FIXTURE_MODE" == 1 \
      && ( "$materializer_path" == *"/filter-"* \
        || "$materializer_path" == *"/generate-cut-history-map.sh" ) ]]; then
      continue
    fi
    [[ -f "$checkout/$materializer_path" && ! -L "$checkout/$materializer_path" ]] \
      || fail "committed materializer is absent, non-regular, or a symlink: $materializer_path"
  done
  if [[ "$ARG_FIXTURE_MODE" == 1 ]]; then
    /bin/bash -p "$checkout/scripts/architecture/materialize-kalxas-rehearsal.sh" \
      --repository "$checkout" --cut-sha "$ARG_CUT_SHA" \
      --output "$kalxas" --evidence "$stage/evidence/kalxas"
  else
    /bin/bash -p "$checkout/scripts/architecture/filter-kalxas-history.sh" \
      --repository "$checkout" --cut-sha "$ARG_CUT_SHA" \
      --output "$kalxas" --evidence "$stage/evidence/kalxas"
  fi
  fixture_interrupt "$ARG_FIXTURE_MODE" after-kalxas
  if [[ "$ARG_FIXTURE_MODE" == 1 ]]; then
    /bin/bash -p "$checkout/scripts/architecture/materialize-bitgongjakso-rehearsal.sh" \
      --repository "$checkout" --cut-sha "$ARG_CUT_SHA" \
      --output "$bitgong" --evidence "$stage/evidence/bitgongjakso"
  else
    /bin/bash -p "$checkout/scripts/architecture/filter-bitgongjakso-history.sh" \
      --repository "$checkout" --cut-sha "$ARG_CUT_SHA" \
      --output "$bitgong" --evidence "$stage/evidence/bitgongjakso"
  fi
  /bin/bash -p "$checkout/scripts/architecture/materialize-zw3rk-rehearsal.sh" \
    --repository "$checkout" --cut-sha "$ARG_CUT_SHA" \
    --output "$zw3rk" --evidence "$stage/evidence/zw3rk"

  copy_legal_inputs "$kalxas" "$checkout" "$stage/inputs/kalxas.NOTICE"
  copy_legal_inputs \
    "$bitgong" "$checkout" "$stage/inputs/bitgongjakso.NOTICE"
  copy_legal_inputs "$zw3rk" "$checkout" "$stage/inputs/zw3rk.NOTICE"
  local fixture_delayed_proof=0
  if [[ "$ARG_FIXTURE_MODE" == 1 \
    && "${BEAN_SPLIT_RUNNER_TEST_DELAY_OWNER_PROOF:-}" == 1 ]]; then
    fixture_delayed_proof=1
  else
    inject_owner_proof_bundle \
      "$stage/inputs/kalxas-owner-proof" "$kalxas" kalxas
    inject_owner_proof_bundle \
      "$stage/inputs/bitgongjakso-owner-proof" "$bitgong" bitgongjakso
    inject_owner_proof_bundle \
      "$stage/inputs/zw3rk-owner-proof" "$zw3rk" zw3rk
  fi
  commit_assembled_root "$kalxas" "$ARG_CUT_SHA" kalxas "$checkout"
  commit_assembled_root "$bitgong" "$ARG_CUT_SHA" bitgongjakso "$checkout"
  commit_assembled_root "$zw3rk" "$ARG_CUT_SHA" zw3rk-prune-rehearsal "$checkout"
  if [[ "$fixture_delayed_proof" == 1 ]]; then
    inject_owner_proof_bundle \
      "$stage/inputs/kalxas-owner-proof" "$kalxas" kalxas
    inject_owner_proof_bundle \
      "$stage/inputs/bitgongjakso-owner-proof" "$bitgong" bitgongjakso
    inject_owner_proof_bundle \
      "$stage/inputs/zw3rk-owner-proof" "$zw3rk" zw3rk
  fi

  local version="0.1.0-cut.${ARG_CUT_SHA:0:12}"
  verify_materialized_repository \
    "$kalxas" kalxas "$ARG_ARTIFACT_REPOSITORY" "$version" \
    "$ARG_FIXTURE_MODE" "$stage/private/gradle-user-home-kalxas"
  verify_materialized_repository \
    "$bitgong" bitgongjakso "$ARG_ARTIFACT_REPOSITORY" "$version" \
    "$ARG_FIXTURE_MODE" "$stage/private/gradle-user-home-bitgongjakso"
  verify_materialized_repository \
    "$zw3rk" zw3rk "$ARG_ARTIFACT_REPOSITORY" "$version" "$ARG_FIXTURE_MODE" \
    "$stage/private/gradle-user-home-zw3rk"
  write_final_tree_evidence \
    "$checkout" "$kalxas" "$stage/evidence/kalxas" kalxas
  write_final_tree_evidence \
    "$checkout" "$bitgong" "$stage/evidence/bitgongjakso" bitgongjakso
  write_final_tree_evidence "$checkout" "$zw3rk" "$stage/evidence/zw3rk" zw3rk
  check_source_identity "$ARG_SOURCE" "$ARG_CUT_SHA"
  check_artifact_tuple \
    "$ARG_ARTIFACT_TUPLE" "$ARG_ARTIFACT_REPOSITORY" "$ARG_CUT_SHA"
  assert_caller_file_unchanged \
    "$ARG_ARTIFACT_TUPLE" "$artifact_identity" \
    "$(sha256_file "$stage/inputs/artifact-tuple.properties")" "artifact tuple"
  assert_caller_file_unchanged \
    "$ARG_ZW3RK_NOTICE" "$zw3rk_notice_identity" \
    "$(sha256_file "$stage/inputs/zw3rk.NOTICE")" "zw3rk NOTICE"
  assert_caller_file_unchanged \
    "$ARG_BITGONG_NOTICE" "$bitgong_notice_identity" \
    "$(sha256_file "$stage/inputs/bitgongjakso.NOTICE")" "Bitgongjakso NOTICE"
  assert_caller_file_unchanged \
    "$ARG_KALXAS_NOTICE" "$kalxas_notice_identity" \
    "$(sha256_file "$stage/inputs/kalxas.NOTICE")" "Kalxas NOTICE"
  assert_caller_file_unchanged \
    "$ARG_PRUNE_AUTHORITY" "$authority_identity" \
    "$(sha256_file "$stage/inputs/zw3rk-prune-authority.properties")" \
    "zw3rk prune authority"
  assert_private_archive_authority_file "$ARG_ARCHIVE_AUTHORITY"
  assert_caller_file_unchanged \
    "$ARG_ARCHIVE_AUTHORITY" "$archive_authority_identity" \
    "$(sha256_file "$stage/inputs/coordinator-archive-authority.properties")" \
    "coordinator archive authority"
  assert_caller_bundle_unchanged \
    "$ARG_ZW3RK_OWNER_PROOF" "$zw3rk_proof_identity" \
    "$(sha256_file "$stage/inputs/zw3rk-owner-proof/manifest.tsv")" zw3rk
  assert_caller_bundle_unchanged \
    "$ARG_BITGONG_OWNER_PROOF" "$bitgong_proof_identity" \
    "$(sha256_file \
      "$stage/inputs/bitgongjakso-owner-proof/manifest.tsv")" bitgongjakso
  assert_caller_bundle_unchanged \
    "$ARG_KALXAS_OWNER_PROOF" "$kalxas_proof_identity" \
    "$(sha256_file "$stage/inputs/kalxas-owner-proof/manifest.tsv")" kalxas

  local git_version filter_version gitleaks_version perl_version
  local kalxas_tree bitgong_tree zw3rk_tree
  git_version=$(git --version | sed 's/^git version //')
  if [[ "$ARG_FIXTURE_MODE" == 1 ]]; then
    filter_version=FIXTURE_SNAPSHOT_NOT_HISTORY
    gitleaks_version=FIXTURE_STATIC_NO_SCAN
  else
    filter_version=2.47.0
    gitleaks_version=8.30.1
  fi
  perl_version=$(perl -e 'print $^V')
  kalxas_tree=$(property "$stage/evidence/kalxas/final.properties" tree_sha256)
  bitgong_tree=$(
    property "$stage/evidence/bitgongjakso/final.properties" tree_sha256
  )
  zw3rk_tree=$(property "$stage/evidence/zw3rk/final.properties" tree_sha256)
  {
    printf 'format=bean-local-three-owner-split-plan-v1\n'
    printf 'fixture_mode=%s\n' "$ARG_FIXTURE_MODE"
    printf 'cut_sha=%s\n' "$ARG_CUT_SHA"
    printf 'source_repository=%s\n' "$ARG_SOURCE"
    printf 'artifact_repository=%s\n' "$ARG_ARTIFACT_REPOSITORY"
    printf 'artifact_tuple=%s\n' "$ARG_ARTIFACT_TUPLE"
    printf 'artifact_tuple_identity=%s\n' "$artifact_identity"
    printf 'artifact_tuple_sha256=%s\n' \
      "$(sha256_file "$stage/inputs/artifact-tuple.properties")"
    printf 'artifact_version=%s\n' "$version"
    printf 'local_split_acceptance_bundle=%s\n' \
      "$ARG_LOCAL_SPLIT_ACCEPTANCE"
    printf 'local_split_acceptance_identity=%s\n' "$acceptance_identity"
    printf 'local_split_acceptance_manifest_sha256=%s\n' \
      "$(sha256_file \
        "$stage/inputs/local-split-acceptance/manifest.tsv")"
    printf 'proof_tool_root=%s\n' "$ARG_PROOF_TOOL_ROOT"
    printf 'expected_git=%s\n' "$ARG_EXPECTED_GIT"
    printf 'expected_git_sha256=%s\n' "$ARG_EXPECTED_GIT_SHA256"
    printf 'expected_git_filter_repo=%s\n' "$ARG_EXPECTED_GIT_FILTER_REPO"
    printf 'expected_git_filter_repo_sha256=%s\n' \
      "$ARG_EXPECTED_GIT_FILTER_REPO_SHA256"
    printf 'expected_gitleaks=%s\n' "$ARG_EXPECTED_GITLEAKS"
    printf 'expected_gitleaks_sha256=%s\n' "$ARG_EXPECTED_GITLEAKS_SHA256"
    printf 'expected_gradle=%s\n' "$ARG_EXPECTED_GRADLE"
    printf 'expected_java=%s\n' "$ARG_EXPECTED_JAVA"
    printf 'expected_cargo=%s\n' "$ARG_EXPECTED_CARGO"
    printf 'expected_rustc=%s\n' "$ARG_EXPECTED_RUSTC"
    printf 'expected_java_home=%s\n' "$ARG_EXPECTED_JAVA_HOME"
    printf 'expected_libsodium=%s\n' "$ARG_EXPECTED_LIBSODIUM"
    printf 'expected_libblst=%s\n' "$ARG_EXPECTED_LIBBLST"
    printf 'expected_libsecp256k1=%s\n' "$ARG_EXPECTED_LIBSECP256K1"
    printf 'zw3rk_notice=%s\n' "$ARG_ZW3RK_NOTICE"
    printf 'zw3rk_notice_identity=%s\n' "$zw3rk_notice_identity"
    printf 'zw3rk_notice_sha256=%s\n' "$(sha256_file "$stage/inputs/zw3rk.NOTICE")"
    printf 'bitgongjakso_notice=%s\n' "$ARG_BITGONG_NOTICE"
    printf 'bitgongjakso_notice_identity=%s\n' "$bitgong_notice_identity"
    printf 'bitgongjakso_notice_sha256=%s\n' \
      "$(sha256_file "$stage/inputs/bitgongjakso.NOTICE")"
    printf 'kalxas_notice=%s\n' "$ARG_KALXAS_NOTICE"
    printf 'kalxas_notice_identity=%s\n' "$kalxas_notice_identity"
    printf 'kalxas_notice_sha256=%s\n' \
      "$(sha256_file "$stage/inputs/kalxas.NOTICE")"
    printf 'kalxas_target=%s\n' "$ARG_KALXAS_TARGET"
    printf 'bitgongjakso_target=%s\n' "$ARG_BITGONG_TARGET"
    printf 'coordinator_archive=%s\n' "$ARG_ARCHIVE"
    printf 'coordinator_archive_authority=%s\n' "$ARG_ARCHIVE_AUTHORITY"
    printf 'coordinator_archive_authority_identity=%s\n' \
      "$archive_authority_identity"
    printf 'coordinator_archive_authority_sha256=%s\n' \
      "$(sha256_file "$stage/inputs/coordinator-archive-authority.properties")"
    printf 'coordinator_archive_approved_path=%s\n' "$ARG_ARCHIVE"
    printf 'zw3rk_owner_proof_bundle=%s\n' "$ARG_ZW3RK_OWNER_PROOF"
    printf 'zw3rk_owner_proof_identity=%s\n' "$zw3rk_proof_identity"
    printf 'zw3rk_owner_proof_manifest_sha256=%s\n' \
      "$(sha256_file "$stage/inputs/zw3rk-owner-proof/manifest.tsv")"
    printf 'bitgongjakso_owner_proof_bundle=%s\n' \
      "$ARG_BITGONG_OWNER_PROOF"
    printf 'bitgongjakso_owner_proof_identity=%s\n' \
      "$bitgong_proof_identity"
    printf 'bitgongjakso_owner_proof_manifest_sha256=%s\n' \
      "$(sha256_file \
        "$stage/inputs/bitgongjakso-owner-proof/manifest.tsv")"
    printf 'kalxas_owner_proof_bundle=%s\n' "$ARG_KALXAS_OWNER_PROOF"
    printf 'kalxas_owner_proof_identity=%s\n' "$kalxas_proof_identity"
    printf 'kalxas_owner_proof_manifest_sha256=%s\n' \
      "$(sha256_file "$stage/inputs/kalxas-owner-proof/manifest.tsv")"
    printf 'zw3rk_prune_staging=%s\n' "$ARG_ZW3RK_PRUNE"
    printf 'zw3rk_prune_authority=%s\n' "$ARG_PRUNE_AUTHORITY"
    printf 'zw3rk_prune_authority_identity=%s\n' "$authority_identity"
    printf 'zw3rk_prune_authority_sha256=%s\n' \
      "$(sha256_file "$stage/inputs/zw3rk-prune-authority.properties")"
    printf 'protected_bitgong_www_head=%s\n' "$ARG_PROTECTED_WWW_HEAD"
    printf 'kalxas_inode=%s\n' "$(path_identity "$kalxas" directory)"
    printf 'bitgongjakso_inode=%s\n' "$(path_identity "$bitgong" directory)"
    printf 'zw3rk_rehearsal_inode=%s\n' "$(path_identity "$zw3rk" directory)"
    printf 'kalxas_head=%s\n' "$(git -C "$kalxas" rev-parse HEAD)"
    printf 'bitgongjakso_head=%s\n' "$(git -C "$bitgong" rev-parse HEAD)"
    printf 'zw3rk_rehearsal_head=%s\n' "$(git -C "$zw3rk" rev-parse HEAD)"
    printf 'kalxas_tree_sha256=%s\n' "$kalxas_tree"
    printf 'bitgongjakso_tree_sha256=%s\n' "$bitgong_tree"
    printf 'zw3rk_rehearsal_tree_sha256=%s\n' "$zw3rk_tree"
    printf 'git=%s\n' "$git_version"
    printf 'git_filter_repo=%s\n' "$filter_version"
    printf 'gitleaks=%s\n' "$gitleaks_version"
    printf 'perl=%s\n' "$perl_version"
  } >"$stage/plan.properties"
  rm -rf "$stage/private"
  assert_archive_symlink_free "$stage"
  write_state "$stage" PREPARED
  assert_archive_symlink_free "$stage"
  chmod 0700 "$stage"
  [[ ! -e "$ARG_ARCHIVE" && ! -L "$ARG_ARCHIVE" ]] \
    || fail "coordinator archive collision appeared before promotion"
  local archive_inode
  archive_inode=$(path_identity "$stage" directory)
  if ! mv "$stage" "$ARG_ARCHIVE"; then
    fail "failed to publish coordinator archive"
  fi
  [[ $(path_identity "$ARG_ARCHIVE" directory 2>/dev/null) == "$archive_inode" ]] \
    || fail "published coordinator archive failed exact verification"
  PREPARE_CLEANUP=0
  PREPARE_STAGE=
  trap - EXIT INT TERM HUP
  printf 'PASS prepared local split transaction at CUT_SHA %s\n' "$ARG_CUT_SHA"
  printf 'NEXT publish-downstream --coordinator-archive %s\n' "$ARG_ARCHIVE"
}

load_publish_globals() {
  local archive=$1
  local plan="$archive/plan.properties"
  PUBLISH_ARCHIVE=$archive
  PUBLISH_SOURCE=$ARG_SOURCE
  PUBLISH_KALXAS_TARGET=$ARG_KALXAS_TARGET
  PUBLISH_BITGONG_TARGET=$ARG_BITGONG_TARGET
  PUBLISH_KALXAS_STAGE="$archive/staged/kalxas"
  PUBLISH_BITGONG_STAGE="$archive/staged/bitgongjakso"
  PUBLISH_KALXAS_INODE=$(property "$plan" kalxas_inode)
  PUBLISH_BITGONG_INODE=$(property "$plan" bitgongjakso_inode)
  PUBLISH_KALXAS_HEAD=$(property "$plan" kalxas_head)
  PUBLISH_BITGONG_HEAD=$(property "$plan" bitgongjakso_head)
  PUBLISH_KALXAS_TREE=$(property "$plan" kalxas_tree_sha256)
  PUBLISH_BITGONG_TREE=$(property "$plan" bitgongjakso_tree_sha256)
  PUBLISH_KALXAS_MOVED=0
  PUBLISH_BITGONG_MOVED=0
  PUBLISH_SUCCESS=0
  PUBLISH_MOVE_FAILED=0
}

recover_interrupted_publish() {
  local recovered=0
  local failed=0
  if [[ ! -e "$PUBLISH_BITGONG_STAGE" && ! -L "$PUBLISH_BITGONG_STAGE" ]]; then
    if [[ -e "$PUBLISH_BITGONG_TARGET" || -L "$PUBLISH_BITGONG_TARGET" ]]; then
      safe_move_back \
        Bitgongjakso "$PUBLISH_BITGONG_TARGET" "$PUBLISH_BITGONG_STAGE" \
        "$PUBLISH_BITGONG_INODE" "$PUBLISH_BITGONG_HEAD" \
        "$PUBLISH_BITGONG_TREE" "$PUBLISH_SOURCE" \
        && recovered=1 || failed=1
    else
      printf '%s\n' \
        'local split runner: Bitgongjakso stage and target are both absent' >&2
      failed=1
    fi
  elif ! candidate_exact \
    "$PUBLISH_BITGONG_STAGE" "$PUBLISH_BITGONG_INODE" "$PUBLISH_BITGONG_HEAD" \
    "$PUBLISH_BITGONG_TREE" "$PUBLISH_SOURCE"; then
    printf '%s\n' \
      'local split runner: prepared Bitgongjakso stage failed exact recovery verification' \
      >&2
    failed=1
  elif [[ -e "$PUBLISH_BITGONG_TARGET" || -L "$PUBLISH_BITGONG_TARGET" ]]; then
    printf '%s\n' \
      'local split runner: unexpected replacement Bitgongjakso target; preserved in place' \
      >&2
    failed=1
  fi
  if [[ ! -e "$PUBLISH_KALXAS_STAGE" && ! -L "$PUBLISH_KALXAS_STAGE" ]]; then
    if [[ -e "$PUBLISH_KALXAS_TARGET" || -L "$PUBLISH_KALXAS_TARGET" ]]; then
      safe_move_back \
        Kalxas "$PUBLISH_KALXAS_TARGET" "$PUBLISH_KALXAS_STAGE" \
        "$PUBLISH_KALXAS_INODE" "$PUBLISH_KALXAS_HEAD" \
        "$PUBLISH_KALXAS_TREE" "$PUBLISH_SOURCE" \
        && recovered=1 || failed=1
    else
      printf '%s\n' 'local split runner: Kalxas stage and target are both absent' >&2
      failed=1
    fi
  elif ! candidate_exact \
    "$PUBLISH_KALXAS_STAGE" "$PUBLISH_KALXAS_INODE" "$PUBLISH_KALXAS_HEAD" \
    "$PUBLISH_KALXAS_TREE" "$PUBLISH_SOURCE"; then
    printf '%s\n' \
      'local split runner: prepared Kalxas stage failed exact recovery verification' >&2
    failed=1
  elif [[ -e "$PUBLISH_KALXAS_TARGET" || -L "$PUBLISH_KALXAS_TARGET" ]]; then
    printf '%s\n' \
      'local split runner: unexpected replacement Kalxas target; preserved in place' >&2
    failed=1
  fi
  [[ "$failed" == 0 ]] || return 1
  publish_prepared_exact || return 1
  write_state "$PUBLISH_ARCHIVE" PREPARED
  [[ "$recovered" == 1 ]] \
    || fail "PUBLISHING journal had no recognizable promoted owner path"
  return 0
}

publish_downstream() {
  parse_common_args publish-downstream "$@"
  validate_common_inputs publish-downstream
  validate_archive "$ARG_ARCHIVE"
  local archive=$ARG_ARCHIVE
  local plan="$archive/plan.properties"
  assert_plan_binding "$plan"
  check_bound_inputs "$archive"
  load_publish_globals "$archive"
  local state version
  state=$(property "$archive/state.properties" state)
  if [[ "$state" == PUBLISHING ]]; then
    if recover_interrupted_publish; then
      fail "recovered interrupted publication to PREPARED; rerun after inspection"
    fi
    fail "PUBLISHING journal cannot be recovered automatically"
  fi
  [[ "$state" == PREPARED ]] \
    || fail "publish-downstream requires PREPARED state, found $state"
  [[ ! -e "$ARG_KALXAS_TARGET" && ! -L "$ARG_KALXAS_TARGET" ]] \
    || fail "Kalxas target must be absent and not a symlink: $ARG_KALXAS_TARGET"
  [[ ! -e "$ARG_BITGONG_TARGET" && ! -L "$ARG_BITGONG_TARGET" ]] \
    || fail "Bitgongjakso target must be absent and not a symlink: $ARG_BITGONG_TARGET"
  [[ ! -e "$ARG_ZW3RK_PRUNE" && ! -L "$ARG_ZW3RK_PRUNE" ]] \
    || fail "zw3rk prune staging must be absent and not a symlink: $ARG_ZW3RK_PRUNE"
  version=$(property "$plan" artifact_version)
  verify_owner_against_evidence \
    "$PUBLISH_KALXAS_STAGE" kalxas Kalxas "$ARG_SOURCE" \
    "$archive/evidence/kalxas" "$PUBLISH_KALXAS_HEAD" "$PUBLISH_KALXAS_TREE" \
    "$ARG_ARTIFACT_REPOSITORY" "$version" "$ARG_FIXTURE_MODE"
  verify_owner_against_evidence \
    "$PUBLISH_BITGONG_STAGE" bitgongjakso Bitgongjakso "$ARG_SOURCE" \
    "$archive/evidence/bitgongjakso" "$PUBLISH_BITGONG_HEAD" \
    "$PUBLISH_BITGONG_TREE" "$ARG_ARTIFACT_REPOSITORY" "$version" \
    "$ARG_FIXTURE_MODE"
  [[ $(path_identity "$PUBLISH_KALXAS_STAGE" directory) == \
    "$PUBLISH_KALXAS_INODE" ]] \
    || fail "prepared Kalxas inode differs from the bound plan"
  [[ $(path_identity "$PUBLISH_BITGONG_STAGE" directory) == \
    "$PUBLISH_BITGONG_INODE" ]] \
    || fail "prepared Bitgongjakso inode differs from the bound plan"
  check_source_identity "$ARG_SOURCE" "$ARG_CUT_SHA"
  check_artifact_tuple \
    "$ARG_ARTIFACT_TUPLE" "$ARG_ARTIFACT_REPOSITORY" "$ARG_CUT_SHA"
  assert_same_device "$archive" \
    "$(dirname "$ARG_KALXAS_TARGET")" "$(dirname "$ARG_BITGONG_TARGET")"

  assert_archive_symlink_free "$archive"
  write_state "$archive" PUBLISHING
  trap 'handle_publish_exit $?' EXIT
  trap 'handle_publish_signal 130' INT
  trap 'handle_publish_signal 143' TERM
  trap 'handle_publish_signal 129' HUP
  [[ ! -e "$ARG_KALXAS_TARGET" && ! -L "$ARG_KALXAS_TARGET" ]] \
    || fail "Kalxas target collision appeared before promotion"
  if ! mv "$PUBLISH_KALXAS_STAGE" "$ARG_KALXAS_TARGET"; then
    PUBLISH_MOVE_FAILED=1
    fail "failed to promote Kalxas target"
  fi
  PUBLISH_KALXAS_MOVED=1
  candidate_exact \
    "$ARG_KALXAS_TARGET" "$PUBLISH_KALXAS_INODE" "$PUBLISH_KALXAS_HEAD" \
    "$PUBLISH_KALXAS_TREE" "$PUBLISH_SOURCE" \
    || fail "promoted Kalxas target failed exact verification"
  fixture_interrupt "$ARG_FIXTURE_MODE" after-kalxas-publish
  fixture_barrier "$ARG_FIXTURE_MODE" after-kalxas-publish
  [[ ! -e "$ARG_BITGONG_TARGET" && ! -L "$ARG_BITGONG_TARGET" ]] \
    || fail "Bitgongjakso target collision appeared before promotion"
  if ! mv "$PUBLISH_BITGONG_STAGE" "$ARG_BITGONG_TARGET"; then
    PUBLISH_MOVE_FAILED=1
    fail "failed to promote Bitgongjakso target"
  fi
  PUBLISH_BITGONG_MOVED=1
  candidate_exact \
    "$ARG_BITGONG_TARGET" "$PUBLISH_BITGONG_INODE" "$PUBLISH_BITGONG_HEAD" \
    "$PUBLISH_BITGONG_TREE" "$PUBLISH_SOURCE" \
    || fail "promoted Bitgongjakso target failed exact verification"
  verify_owner_against_evidence \
    "$ARG_KALXAS_TARGET" kalxas Kalxas "$ARG_SOURCE" \
    "$archive/evidence/kalxas" "$PUBLISH_KALXAS_HEAD" "$PUBLISH_KALXAS_TREE" \
    "$ARG_ARTIFACT_REPOSITORY" "$version" "$ARG_FIXTURE_MODE"
  verify_owner_against_evidence \
    "$ARG_BITGONG_TARGET" bitgongjakso Bitgongjakso "$ARG_SOURCE" \
    "$archive/evidence/bitgongjakso" "$PUBLISH_BITGONG_HEAD" \
    "$PUBLISH_BITGONG_TREE" "$ARG_ARTIFACT_REPOSITORY" "$version" \
    "$ARG_FIXTURE_MODE"
  check_source_identity "$ARG_SOURCE" "$ARG_CUT_SHA"
  check_artifact_tuple \
    "$ARG_ARTIFACT_TUPLE" "$ARG_ARTIFACT_REPOSITORY" "$ARG_CUT_SHA"
  assert_archive_symlink_free "$archive"
  write_state "$archive" DOWNSTREAM_PUBLISHED
  PUBLISH_SUCCESS=1
  trap - EXIT INT TERM HUP
  printf 'PASS published Kalxas and Bitgongjakso local repositories\n'
  printf 'STOP external owners must validate before stage-zw3rk-prune\n'
}

load_zw3rk_globals() {
  local archive=$1
  local plan="$archive/plan.properties"
  ZW3RK_ARCHIVE=$archive
  ZW3RK_SOURCE=$ARG_SOURCE
  ZW3RK_ARCHIVE_STAGE="$archive/staged/zw3rk-prune-rehearsal"
  ZW3RK_PRUNE_TARGET=$ARG_ZW3RK_PRUNE
  ZW3RK_EXPECTED_INODE=$(property "$plan" zw3rk_rehearsal_inode)
  ZW3RK_EXPECTED_HEAD=$(property "$plan" zw3rk_rehearsal_head)
  ZW3RK_EXPECTED_TREE=$(property "$plan" zw3rk_rehearsal_tree_sha256)
  ZW3RK_STAGE_MOVED=0
  ZW3RK_STAGE_SUCCESS=0
  ZW3RK_MOVE_FAILED=0
  ZW3RK_VALIDATION_CAPTURE="$archive/.downstream-validation.capture.$$"
  ZW3RK_VALIDATION_INODE=
  ZW3RK_VALIDATION_SHA256=
  ZW3RK_VALIDATION_EVIDENCE="$archive/evidence/downstream-validation.properties"
  ZW3RK_VALIDATION_SHA_EVIDENCE="$archive/evidence/downstream-validation.sha256"
  ZW3RK_VALIDATION_SHA_CAPTURE="$archive/.downstream-validation.sha256.capture.$$"
  ZW3RK_VALIDATION_SHA_INODE=
  ZW3RK_VALIDATION_SHA_SHA256=
}

assert_no_stale_validation_captures() {
  local archive=$1
  local matches=()
  shopt -s nullglob
  matches=(
    "$archive"/.downstream-validation.capture.*
    "$archive"/.downstream-validation.sha256.capture.*
  )
  shopt -u nullglob
  ((${#matches[@]} == 0)) \
    || fail "coordinator archive contains a stale downstream validation capture"
}

recover_interrupted_zw3rk() {
  if [[ -e "$ZW3RK_VALIDATION_EVIDENCE" || -L "$ZW3RK_VALIDATION_EVIDENCE" \
    || -e "$ZW3RK_VALIDATION_SHA_EVIDENCE" \
    || -L "$ZW3RK_VALIDATION_SHA_EVIDENCE" ]]; then
    printf '%s\n' \
      'local split runner: unexpected downstream validation evidence; preserved in place' \
      >&2
    return 1
  fi
  if [[ ! -e "$ZW3RK_ARCHIVE_STAGE" && ! -L "$ZW3RK_ARCHIVE_STAGE" \
    && ( -e "$ZW3RK_PRUNE_TARGET" || -L "$ZW3RK_PRUNE_TARGET" ) ]]; then
    safe_move_back \
      zw3rk "$ZW3RK_PRUNE_TARGET" "$ZW3RK_ARCHIVE_STAGE" \
      "$ZW3RK_EXPECTED_INODE" "$ZW3RK_EXPECTED_HEAD" "$ZW3RK_EXPECTED_TREE" \
      "$ZW3RK_SOURCE" || return 1
  elif [[ -e "$ZW3RK_ARCHIVE_STAGE" || -L "$ZW3RK_ARCHIVE_STAGE" ]]; then
    candidate_exact \
      "$ZW3RK_ARCHIVE_STAGE" "$ZW3RK_EXPECTED_INODE" "$ZW3RK_EXPECTED_HEAD" \
      "$ZW3RK_EXPECTED_TREE" "$ZW3RK_SOURCE" || return 1
    [[ ! -e "$ZW3RK_PRUNE_TARGET" && ! -L "$ZW3RK_PRUNE_TARGET" ]] || return 1
  else
    return 1
  fi
  zw3rk_downstream_exact || return 1
  write_state "$ZW3RK_ARCHIVE" DOWNSTREAM_PUBLISHED
}

stage_zw3rk_prune() {
  parse_common_args stage-zw3rk-prune "$@"
  validate_common_inputs stage-zw3rk-prune
  validate_archive "$ARG_ARCHIVE"
  local archive=$ARG_ARCHIVE
  local plan="$archive/plan.properties"
  assert_plan_binding "$plan"
  check_bound_inputs "$archive"
  load_zw3rk_globals "$archive"
  assert_no_stale_validation_captures "$archive"
  local state version
  state=$(property "$archive/state.properties" state)
  if [[ "$state" == ZW3RK_REHEARSAL_STAGING ]]; then
    if recover_interrupted_zw3rk; then
      fail "recovered interrupted zw3rk rehearsal to DOWNSTREAM_PUBLISHED; rerun after inspection"
    fi
    fail "ZW3RK_REHEARSAL_STAGING journal cannot be recovered automatically"
  fi
  [[ "$state" == DOWNSTREAM_PUBLISHED ]] \
    || fail "stage-zw3rk-prune requires DOWNSTREAM_PUBLISHED state, found $state"

  canonical_existing_regular_directory "$ARG_KALXAS_TARGET" "Kalxas target" >/dev/null
  canonical_existing_regular_directory \
    "$ARG_BITGONG_TARGET" "Bitgongjakso target" >/dev/null
  [[ ! -e "$ARG_ZW3RK_PRUNE" && ! -L "$ARG_ZW3RK_PRUNE" ]] \
    || fail "zw3rk prune staging must be absent and not a symlink: $ARG_ZW3RK_PRUNE"
  version=$(property "$plan" artifact_version)
  verify_owner_against_evidence \
    "$ARG_KALXAS_TARGET" kalxas Kalxas "$ARG_SOURCE" \
    "$archive/evidence/kalxas" "$(property "$plan" kalxas_head)" \
    "$(property "$plan" kalxas_tree_sha256)" "$ARG_ARTIFACT_REPOSITORY" \
    "$version" "$ARG_FIXTURE_MODE"
  verify_owner_against_evidence \
    "$ARG_BITGONG_TARGET" bitgongjakso Bitgongjakso "$ARG_SOURCE" \
    "$archive/evidence/bitgongjakso" "$(property "$plan" bitgongjakso_head)" \
    "$(property "$plan" bitgongjakso_tree_sha256)" "$ARG_ARTIFACT_REPOSITORY" \
    "$version" "$ARG_FIXTURE_MODE"

  [[ ! -e "$ZW3RK_VALIDATION_EVIDENCE" \
    && ! -L "$ZW3RK_VALIDATION_EVIDENCE" \
    && ! -e "$ZW3RK_VALIDATION_SHA_EVIDENCE" \
    && ! -L "$ZW3RK_VALIDATION_SHA_EVIDENCE" ]] \
    || fail "downstream validation evidence destinations must be absent and non-symlink"
  [[ ! -e "$ZW3RK_VALIDATION_CAPTURE" && ! -L "$ZW3RK_VALIDATION_CAPTURE" \
    && ! -e "$ZW3RK_VALIDATION_SHA_CAPTURE" \
    && ! -L "$ZW3RK_VALIDATION_SHA_CAPTURE" ]] \
    || fail "downstream validation private capture paths must be absent"
  assert_archive_symlink_free "$archive"
  capture_regular_file \
    "$ARG_DOWNSTREAM_VALIDATION" "$ZW3RK_VALIDATION_CAPTURE" \
    "downstream validation"
  ZW3RK_VALIDATION_INODE=$(path_identity "$ZW3RK_VALIDATION_CAPTURE" file)
  ZW3RK_VALIDATION_SHA256=$(sha256_file "$ZW3RK_VALIDATION_CAPTURE")
  trap 'handle_zw3rk_exit $?' EXIT
  trap 'handle_zw3rk_signal 130' INT
  trap 'handle_zw3rk_signal 143' TERM
  trap 'handle_zw3rk_signal 129' HUP
  [[ $(property "$ZW3RK_VALIDATION_CAPTURE" format) == \
    bean-split-downstream-validation-v1 ]] \
    || fail "downstream validation has the wrong format"
  [[ $(property "$ZW3RK_VALIDATION_CAPTURE" cut_sha) == "$ARG_CUT_SHA" ]] \
    || fail "downstream validation CUT_SHA mismatch"
  [[ $(property "$ZW3RK_VALIDATION_CAPTURE" status) == ACCEPTED ]] \
    || fail "downstream validation is not ACCEPTED"
  local kalxas_tree bitgong_tree
  kalxas_tree=$(property "$archive/evidence/kalxas/final.properties" tree_sha256)
  bitgong_tree=$(
    property "$archive/evidence/bitgongjakso/final.properties" tree_sha256
  )
  [[ $(property "$ZW3RK_VALIDATION_CAPTURE" kalxas_tree_sha256) == \
    "$kalxas_tree" ]] \
    || fail "downstream validation Kalxas tree mismatch"
  [[ $(property "$ZW3RK_VALIDATION_CAPTURE" bitgongjakso_tree_sha256) == \
    "$bitgong_tree" ]] \
    || fail "downstream validation Bitgongjakso tree mismatch"

  verify_owner_against_evidence \
    "$ZW3RK_ARCHIVE_STAGE" zw3rk zw3rk "$ARG_SOURCE" \
    "$archive/evidence/zw3rk" "$ZW3RK_EXPECTED_HEAD" "$ZW3RK_EXPECTED_TREE" \
    "$ARG_ARTIFACT_REPOSITORY" "$version" "$ARG_FIXTURE_MODE"
  [[ $(path_identity "$ZW3RK_ARCHIVE_STAGE" directory) == \
    "$ZW3RK_EXPECTED_INODE" ]] \
    || fail "zw3rk rehearsal inode differs from the bound plan"
  check_source_identity "$ARG_SOURCE" "$ARG_CUT_SHA"
  check_artifact_tuple \
    "$ARG_ARTIFACT_TUPLE" "$ARG_ARTIFACT_REPOSITORY" "$ARG_CUT_SHA"
  assert_same_device "$archive" "$(dirname "$ARG_ZW3RK_PRUNE")"

  assert_archive_symlink_free "$archive"
  write_state "$archive" ZW3RK_REHEARSAL_STAGING
  [[ ! -e "$ARG_ZW3RK_PRUNE" && ! -L "$ARG_ZW3RK_PRUNE" ]] \
    || fail "zw3rk prune staging collision appeared before promotion"
  if ! mv "$ZW3RK_ARCHIVE_STAGE" "$ARG_ZW3RK_PRUNE"; then
    ZW3RK_MOVE_FAILED=1
    fail "failed to promote zw3rk prune rehearsal"
  fi
  ZW3RK_STAGE_MOVED=1
  candidate_exact \
    "$ARG_ZW3RK_PRUNE" "$ZW3RK_EXPECTED_INODE" "$ZW3RK_EXPECTED_HEAD" \
    "$ZW3RK_EXPECTED_TREE" "$ZW3RK_SOURCE" \
    || fail "promoted zw3rk rehearsal failed exact verification"
  fixture_interrupt "$ARG_FIXTURE_MODE" after-zw3rk-stage
  verify_owner_against_evidence \
    "$ARG_ZW3RK_PRUNE" zw3rk zw3rk "$ARG_SOURCE" "$archive/evidence/zw3rk" \
    "$ZW3RK_EXPECTED_HEAD" "$ZW3RK_EXPECTED_TREE" "$ARG_ARTIFACT_REPOSITORY" \
    "$version" "$ARG_FIXTURE_MODE"
  verify_owner_against_evidence \
    "$ARG_KALXAS_TARGET" kalxas Kalxas "$ARG_SOURCE" \
    "$archive/evidence/kalxas" "$(property "$plan" kalxas_head)" \
    "$(property "$plan" kalxas_tree_sha256)" "$ARG_ARTIFACT_REPOSITORY" \
    "$version" "$ARG_FIXTURE_MODE"
  verify_owner_against_evidence \
    "$ARG_BITGONG_TARGET" bitgongjakso Bitgongjakso "$ARG_SOURCE" \
    "$archive/evidence/bitgongjakso" "$(property "$plan" bitgongjakso_head)" \
    "$(property "$plan" bitgongjakso_tree_sha256)" "$ARG_ARTIFACT_REPOSITORY" \
    "$version" "$ARG_FIXTURE_MODE"
  check_source_identity "$ARG_SOURCE" "$ARG_CUT_SHA"
  check_artifact_tuple \
    "$ARG_ARTIFACT_TUPLE" "$ARG_ARTIFACT_REPOSITORY" "$ARG_CUT_SHA"
  assert_archive_symlink_free "$archive"
  [[ ! -e "$ZW3RK_VALIDATION_EVIDENCE" \
    && ! -L "$ZW3RK_VALIDATION_EVIDENCE" \
    && ! -e "$ZW3RK_VALIDATION_SHA_EVIDENCE" \
    && ! -L "$ZW3RK_VALIDATION_SHA_EVIDENCE" ]] \
    || fail "downstream validation evidence destinations changed before promotion"
  if ! mv "$ZW3RK_VALIDATION_CAPTURE" "$ZW3RK_VALIDATION_EVIDENCE"; then
    fail "failed to promote downstream validation evidence"
  fi
  [[ $(path_identity "$ZW3RK_VALIDATION_EVIDENCE" file 2>/dev/null) == \
    "$ZW3RK_VALIDATION_INODE" \
    && $(sha256_file "$ZW3RK_VALIDATION_EVIDENCE") == \
      "$ZW3RK_VALIDATION_SHA256" ]] \
    || fail "promoted downstream validation evidence failed exact verification"
  fixture_interrupt \
    "$ARG_FIXTURE_MODE" after-downstream-validation-promotion
  fixture_barrier \
    "$ARG_FIXTURE_MODE" after-downstream-validation-promotion
  (
    umask 077
    printf 'downstream_validation_sha256=%s\n' "$ZW3RK_VALIDATION_SHA256"
  ) >"$ZW3RK_VALIDATION_SHA_CAPTURE"
  ZW3RK_VALIDATION_SHA_INODE=$(
    path_identity "$ZW3RK_VALIDATION_SHA_CAPTURE" file
  )
  ZW3RK_VALIDATION_SHA_SHA256=$(sha256_file "$ZW3RK_VALIDATION_SHA_CAPTURE")
  [[ ! -e "$ZW3RK_VALIDATION_SHA_EVIDENCE" \
    && ! -L "$ZW3RK_VALIDATION_SHA_EVIDENCE" ]] \
    || fail "downstream validation SHA evidence destination changed before promotion"
  if ! mv "$ZW3RK_VALIDATION_SHA_CAPTURE" "$ZW3RK_VALIDATION_SHA_EVIDENCE"; then
    fail "failed to promote downstream validation SHA evidence"
  fi
  [[ $(path_identity "$ZW3RK_VALIDATION_SHA_EVIDENCE" file 2>/dev/null) == \
    "$ZW3RK_VALIDATION_SHA_INODE" \
    && $(sha256_file "$ZW3RK_VALIDATION_SHA_EVIDENCE") == \
      "$ZW3RK_VALIDATION_SHA_SHA256" ]] \
    || fail "promoted downstream validation SHA evidence failed exact verification"
  assert_archive_symlink_free "$archive"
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
cleanup_git_authority
