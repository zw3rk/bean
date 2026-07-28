#!/bin/bash -p
# Produce immutable, source-bound current-platform native evidence for the local repository split.

bootstrap_fail() {
  printf 'run-local-split-native-proof: %s\n' "$*" >&2
  exit 1
}

[[ "$-" == *p* ]] \
  || bootstrap_fail "must be executed directly by its privileged shell"
while IFS= read -r bootstrap_name; do
  case "$bootstrap_name" in
    BASH_FUNC_*)
      bootstrap_fail "ambient shell function environment is forbidden: $bootstrap_name"
      ;;
    BASH_ENV|ENV|BASHOPTS|SHELLOPTS|BASH_COMPAT|BASH_XTRACEFD|CDPATH|GLOBIGNORE|\
    POSIXLY_CORRECT|PS4)
      bootstrap_fail \
        "must be executed directly by its privileged shell; ambient shell startup environment is forbidden: $bootstrap_name"
      ;;
    PERL*|HARNESS_PERL_SWITCHES)
      bootstrap_fail "ambient Perl environment is forbidden: $bootstrap_name"
      ;;
  esac
done < <(compgen -e)
unset BASH_ENV ENV BASH_COMPAT BASH_XTRACEFD CDPATH GLOBIGNORE POSIXLY_CORRECT PS4
unset PERL5LIB PERL5OPT PERLLIB PERLIO PERLIO_DEBUG PERL_LOCAL_LIB_ROOT
unset PERL_MB_OPT PERL_MM_OPT PERL_UNICODE HARNESS_PERL_SWITCHES
unset JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS JAVA_OPTS GRADLE_OPTS

SYSTEM_PATH=/usr/bin:/bin
export PATH="$SYSTEM_PATH"
readonly SYSTEM_PATH

set -euo pipefail

script_directory=${BASH_SOURCE[0]%/*}
ROOT=$(cd "$script_directory/../.." && pwd -P)
fixture_mode=0
repository=
source_sha=
gradle=
java=
cargo=
rustc=
git_tool=
perl_tool=
output=

usage() {
  cat <<'USAGE'
Usage: run-local-split-native-proof.sh [--fixture-mode] \
  --repository CLEAN_EXACT_SHA_NO_LOCAL_CLONE --source-sha FULL_COMMIT \
  --gradle ABSOLUTE_IMMUTABLE_EXECUTABLE --java ABSOLUTE_IMMUTABLE_EXECUTABLE \
  --cargo ABSOLUTE_IMMUTABLE_EXECUTABLE --rustc ABSOLUTE_IMMUTABLE_EXECUTABLE \
  --git ABSOLUTE_IMMUTABLE_EXECUTABLE --perl ABSOLUTE_IMMUTABLE_EXECUTABLE \
  --output ABSENT_ABSOLUTE_DIRECTORY

The executing tool checkout and candidate source checkout must be separate, non-containing,
clean exact-SHA clones with no shared regular-file identities. Production mode supports only
darwin/{aarch64,x86_64} and linux/{aarch64,x86_64}. This grants local current-platform evidence
only; D08, remote publication, deployment, credentials, and live-system authority remain open.
USAGE
}

fail() {
  printf 'run-local-split-native-proof: %s\n' "$*" >&2
  exit 1
}

while (($#)); do
  case "$1" in
    --fixture-mode) fixture_mode=1 ;;
    --repository) shift; repository=${1-} ;;
    --source-sha) shift; source_sha=${1-} ;;
    --gradle) shift; gradle=${1-} ;;
    --java) shift; java=${1-} ;;
    --cargo) shift; cargo=${1-} ;;
    --rustc) shift; rustc=${1-} ;;
    --git) shift; git_tool=${1-} ;;
    --perl) shift; perl_tool=${1-} ;;
    --output) shift; output=${1-} ;;
    -h|--help) usage; exit 0 ;;
    *) fail "unknown option: $1" ;;
  esac
  shift
done

[[ "$source_sha" =~ ^[0-9a-f]{40}$ ]] \
  || fail "--source-sha must be one lowercase 40-hex commit"
for required in repository gradle java cargo rustc git_tool perl_tool output; do
  [[ -n "${!required}" ]] || fail "--${required//_/-} is required"
done

reject_ambient_git_environment() {
  local name
  while IFS= read -r name; do
    case "$name" in
      GIT_ALTERNATE_OBJECT_DIRECTORIES|GIT_ATTR_NOSYSTEM|GIT_CEILING_DIRECTORIES|\
      GIT_COMMON_DIR|GIT_CONFIG|GIT_CONFIG_COUNT|GIT_CONFIG_GLOBAL|GIT_CONFIG_KEY_*|\
      GIT_CONFIG_NOSYSTEM|GIT_CONFIG_PARAMETERS|GIT_CONFIG_SYSTEM|GIT_CONFIG_VALUE_*|\
      GIT_DIR|GIT_DISCOVERY_ACROSS_FILESYSTEM|GIT_EXEC_PATH|GIT_GRAFT_FILE|\
      GIT_IMPLICIT_WORK_TREE|GIT_INDEX_FILE|GIT_INTERNAL_SUPER_PREFIX|GIT_NAMESPACE|\
      GIT_NO_REPLACE_OBJECTS|GIT_OBJECT_DIRECTORY|GIT_PREFIX|GIT_QUARANTINE_PATH|\
      GIT_REPLACE_REF_BASE|GIT_SHALLOW_FILE|GIT_TEMPLATE_DIR|GIT_WORK_TREE)
        fail "ambient Git repository/config environment is forbidden: $name"
        ;;
    esac
  done < <(compgen -e GIT_)
}

clear_git_environment() {
  local name
  while IFS= read -r name; do
    [[ -n "$name" ]] && unset "$name"
  done < <(compgen -A variable GIT_)
}

bind_git_environment() {
  clear_git_environment
  export GIT_ATTR_NOSYSTEM=1
  export GIT_CONFIG_COUNT=0
  export GIT_CONFIG_GLOBAL=/dev/null
  export GIT_CONFIG_NOSYSTEM=1
  export GIT_CONFIG_SYSTEM=/dev/null
  export GIT_NO_REPLACE_OBJECTS=1
}

reject_ambient_git_environment
bind_git_environment

bound_git() (
  bind_git_environment
  "$git_tool" \
    -c core.fsmonitor=false \
    -c core.hooksPath=/dev/null \
    -c core.attributesFile=/dev/null \
    "$@"
)

run_without_git_environment() (
  clear_git_environment
  "$@"
)

forbidden_path_bytes() {
  [[ "$1" =~ [[:cntrl:]=] ]]
}

entry_mode() {
  if stat -c '%a' "$1" >/dev/null 2>&1; then
    stat -c '%a' "$1"
  else
    stat -f '%Lp' "$1"
  fi
}

entry_size() {
  if stat -c '%s' "$1" >/dev/null 2>&1; then
    stat -c '%s' "$1"
  else
    stat -f '%z' "$1"
  fi
}

entry_identity() {
  if stat -c '%d:%i' "$1" >/dev/null 2>&1; then
    stat -c '%d:%i' "$1"
  else
    stat -f '%d:%i' "$1"
  fi
}

entry_links() {
  if stat -c '%h' "$1" >/dev/null 2>&1; then
    stat -c '%h' "$1"
  else
    stat -f '%l' "$1"
  fi
}

descriptor_identity() {
  "$perl_tool" -e '
    use strict;
    use warnings;
    my $descriptor = shift;
    open my $handle, "<&=$descriptor"
      or die "cannot duplicate descriptor $descriptor: $!\n";
    my @entry = stat($handle);
    @entry or die "cannot stat descriptor $descriptor: $!\n";
    print "$entry[0]:$entry[1]\n";
  ' "$1"
}

descriptor_links() {
  "$perl_tool" -e '
    use strict;
    use warnings;
    my $descriptor = shift;
    open my $handle, "<&=$descriptor"
      or die "cannot duplicate descriptor $descriptor: $!\n";
    my @entry = stat($handle);
    @entry or die "cannot stat descriptor $descriptor: $!\n";
    print "$entry[3]\n";
  ' "$1"
}

entry_owner() {
  if stat -c '%u' "$1" >/dev/null 2>&1; then
    stat -c '%u' "$1"
  else
    stat -f '%u' "$1"
  fi
}

entry_group() {
  if stat -c '%g' "$1" >/dev/null 2>&1; then
    stat -c '%g' "$1"
  else
    stat -f '%g' "$1"
  fi
}

effective_uid=$EUID
effective_groups=" $(id -G) "

caller_has_group() {
  [[ "$effective_groups" == *" $1 "* ]]
}

caller_can_replace_child() {
  local directory=$1
  local child_owner=$2
  local mode owner group writable=0
  mode=$(entry_mode "$directory")
  owner=$(entry_owner "$directory")
  group=$(entry_group "$directory")
  if [[ "$effective_uid" == 0 ]]; then
    writable=1
  elif [[ "$owner" == "$effective_uid" ]] && (( (8#$mode & 8#200) != 0 )); then
    writable=1
  elif caller_has_group "$group" && (( (8#$mode & 8#020) != 0 )); then
    writable=1
  elif (( (8#$mode & 8#002) != 0 )); then
    writable=1
  fi
  ((writable)) || return 1
  if (( (8#$mode & 8#1000) != 0 )) \
    && [[ "$owner" == 0 && "$child_owner" == 0 && "$effective_uid" != 0 ]]; then
    return 1
  fi
  return 0
}

sha256_file() {
  "$perl_tool" -MDigest::SHA=sha256_hex -e '
    open my $fh, "<:raw", $ARGV[0] or die "cannot hash file: $!\n";
    local $/;
    my $bytes = <$fh>;
    close $fh or die "cannot close hashed file: $!\n";
    print sha256_hex($bytes // ""), "\n";
  ' "$1"
}

canonical_directory() {
  local path=$1
  local label=$2
  ! forbidden_path_bytes "$path" || fail "$label path contains a forbidden byte"
  [[ "$path" == /* && -d "$path" && ! -L "$path" ]] \
    || fail "$label must be an absolute existing non-symlink directory"
  local physical
  physical=$(cd "$path" && pwd -P)
  [[ "$physical" == "$path" ]] || fail "$label must be canonical"
  printf '%s\n' "$physical"
}

canonical_git_top() {
  local path=$1
  local label=$2
  path=$(canonical_directory "$path" "$label")
  local top
  top=$(bound_git -C "$path" rev-parse --show-toplevel 2>/dev/null) \
    || fail "$label is not a readable Git worktree"
  top=$(cd "$top" && pwd -P)
  [[ "$path" == "$top" ]] || fail "$label must name its true Git top-level"
  printf '%s\n' "$path"
}

canonical_immutable_executable() {
  local path=$1
  local label=$2
  ! forbidden_path_bytes "$path" || fail "$label path contains a forbidden byte"
  [[ "$path" == /* && -f "$path" && -x "$path" && ! -L "$path" ]] \
    || fail "$label must be an absolute executable non-symlink regular file"
  local parent name physical mode owner
  parent=${path%/*}
  name=${path##*/}
  parent=$(canonical_directory "$parent" "$label parent")
  physical="$parent/$name"
  [[ "$physical" == "$path" ]] || fail "$label must be canonical"
  mode=$(entry_mode "$path")
  owner=$(entry_owner "$path")
  if [[ "$owner" == 0 ]]; then
    (( (8#$mode & 8#022) == 0 )) || fail "$label must be immutable"
  else
    (( (8#$mode & 8#222) == 0 )) || fail "$label must be immutable"
  fi
  [[ $(entry_links "$path") == 1 ]] || fail "$label must not be a hard link"
  assert_immutable_executable_ancestry "$parent" "$label" "$owner"
  printf '%s\n' "$path"
}

assert_immutable_executable_ancestry() {
  local directory=$1
  local label=$2
  local child_owner=$3
  local permit_fixture_boundary=${4:-$fixture_mode}
  local owner physical sealed=0
  while :; do
    [[ -d "$directory" && ! -L "$directory" ]] \
      || fail "$label ancestor must be an existing non-symlink directory: $directory"
    physical=$(cd "$directory" && pwd -P)
    [[ "$physical" == "$directory" ]] \
      || fail "$label ancestor must be canonical: $directory"
    owner=$(entry_owner "$directory")
    if ((permit_fixture_boundary == 0)) && [[ "$owner" == "$effective_uid" ]]; then
      fail "$label ancestor must be immutable: $directory"
    fi
    if caller_can_replace_child "$directory" "$child_owner"; then
      if ((permit_fixture_boundary)) && ((sealed > 0)); then
        break
      fi
      fail "$label ancestor must be immutable: $directory"
    fi
    ((sealed += 1))
    [[ "$directory" == / ]] && break
    child_owner=$owner
    directory=${directory%/*}
    [[ -n "$directory" ]] || directory=/
  done
  ((sealed > 0)) || fail "$label has no immutable executable ancestor"
}

canonical_absent_directory() {
  local path=$1
  local label=$2
  ! forbidden_path_bytes "$path" || fail "$label path contains a forbidden byte"
  [[ "$path" == /* && ! -e "$path" && ! -L "$path" ]] \
    || fail "$label must be absent at an absolute path"
  local parent name physical
  parent=${path%/*}
  name=${path##*/}
  [[ -n "$name" && "$name" != "." && "$name" != ".." ]] \
    || fail "$label has an unsafe leaf"
  parent=$(canonical_directory "$parent" "$label parent")
  physical="$parent/$name"
  [[ "$physical" == "$path" ]] || fail "$label must be canonical"
  printf '%s\n' "$physical"
}

atomic_publish_directory_no_replace() {
  local source=$1
  local destination=$2
  local expected_source_identity=$3
  local destination_parent=$4
  local expected_parent_identity=$5
  local source_parent=${source%/*}
  local source_name=${source##*/}
  local destination_name=${destination##*/}
  local source_parent_identity publication_stage publication_stage_name
  local rename_status
  if [[ ! -d "$source" || -L "$source" \
    || "$(entry_identity "$source" 2>/dev/null || true)" != \
      "$expected_source_identity" ]]; then
    preserve_work=1
    fail "verified bundle source identity changed; preserving work root"
  fi
  [[ -d "$destination_parent" && ! -L "$destination_parent" \
    && "$(entry_identity "$destination_parent" 2>/dev/null || true)" == \
      "$expected_parent_identity" ]] \
    || fail "output parent identity changed before publication"
  [[ ! -e "$destination" && ! -L "$destination" ]] \
    || fail "atomic no-replace publication refused occupied output"
  publication_stage=$(mktemp -d "$destination_parent/.${destination##*/}.publish.XXXXXX")
  publication_stage=$(cd "$publication_stage" && pwd -P)
  publication_stage_name=${publication_stage##*/}
  rmdir "$publication_stage"
  source_parent_identity=$(entry_identity "$source_parent")
  exec 6<"$source_parent"
  exec 7<"$destination_parent"
  [[ "$(descriptor_identity 6)" == "$source_parent_identity" \
    && "$(descriptor_identity 7)" == "$expected_parent_identity" ]] \
    || fail "publication parent descriptor identity mismatch"
  if ((fixture_mode)) \
    && [[ "${BEAN_NATIVE_PROOF_FIXTURE_REPLACE_PUBLICATION_PARENT_AFTER_BIND-0}" == 1 ]]; then
    mv "$destination_parent" "$destination_parent.pre-swap-original"
    mkdir "$destination_parent"
    printf 'preserve this publication parent replacement\n' \
      >"$destination_parent/publication-parent-replacement-sentinel"
  fi
  if [[ ! -d "$source_parent" || -L "$source_parent" \
    || "$(entry_identity "$source_parent" 2>/dev/null || true)" != \
      "$source_parent_identity" \
    || ! -d "$destination_parent" || -L "$destination_parent" \
    || "$(entry_identity "$destination_parent" 2>/dev/null || true)" != \
      "$expected_parent_identity" \
    || "$(descriptor_identity 6)" != "$source_parent_identity" \
    || "$(descriptor_identity 7)" != "$expected_parent_identity" ]]; then
    exec 6<&-
    exec 7<&-
    preserve_work=1
    fail "publication parent identity changed; no rename attempted"
  fi
  chmod 0755 "$source"
  rename_status=0
  "$perl_tool" -MPOSIX=uname -e '
    use strict;
    use warnings;
    my (undef, $source, undef, $destination) = @ARGV;
    open my $source_directory, "<&", \*STDIN
      or die "cannot duplicate source parent descriptor: $!\n";
    open my $destination_directory, "<&", \*STDOUT
      or die "cannot duplicate destination parent descriptor: $!\n";
    my $source_fd = fileno($source_directory);
    my $destination_fd = fileno($destination_directory);
    my (undef, undef, undef, undef, $machine) = uname();
    my ($number, $flag);
    if ($^O eq "darwin") {
      ($number, $flag) = (488, 4);
    } elsif ($^O eq "linux" && $machine =~ /\A(?:x86_64|amd64)\z/) {
      ($number, $flag) = (316, 1);
    } elsif ($^O eq "linux" && $machine =~ /\A(?:arm64|aarch64)\z/) {
      ($number, $flag) = (276, 1);
    } else {
      die "unsupported platform for exact no-replace publication\n";
    }
    my $result =
      syscall($number, $source_fd, $source, $destination_fd, $destination, $flag);
    exit 17 if $result != 0 && $!{EEXIST};
    die "descriptor-relative no-replace rename failed: $!\n" if $result != 0;
  ' 0 "$source_name" 1 "$publication_stage_name" 0<&6 1<&7 \
    || rename_status=$?
  if ((rename_status != 0)); then
    chmod 0555 "$source" 2>/dev/null || true
    exec 6<&-
    exec 7<&-
    ((rename_status == 17)) \
      && fail "atomic no-replace publication staging name was occupied"
    fail "descriptor-relative publication staging failed"
  fi
  chmod 0555 "$publication_stage"
  [[ ! -e "$source" && ! -L "$source" \
    && -d "$publication_stage" && ! -L "$publication_stage" \
    && "$(entry_identity "$publication_stage")" == "$expected_source_identity" ]] \
    || {
      preserve_work=1
      fail "verified bundle source identity changed during publication staging; preserving work root"
    }
  run_bound_verifier \
    --tool-root "$ROOT" \
    "${verifier_args[@]/$bundle/$publication_stage}" >/dev/null
  if ((fixture_mode)) \
    && [[ "${BEAN_NATIVE_PROOF_FIXTURE_SWAP_BUNDLE_AFTER_CHECK-0}" == 1 ]]; then
    mv "$publication_stage" "$destination.bundle.pre-swap-original"
    mkdir "$publication_stage"
    printf 'preserve this bundle replacement\n' \
      >"$publication_stage/bundle-replacement-sentinel"
  fi
  [[ -d "$publication_stage" && ! -L "$publication_stage" \
    && "$(entry_identity "$publication_stage")" == "$expected_source_identity" ]] \
    || {
      preserve_work=1
      fail "verified bundle source identity changed after final staged verification; preserving work root"
    }
  if [[ ! -d "$destination_parent" || -L "$destination_parent" \
    || "$(entry_identity "$destination_parent" 2>/dev/null || true)" != \
      "$expected_parent_identity" \
    || "$(descriptor_identity 7)" != "$expected_parent_identity" ]]; then
    exec 6<&-
    exec 7<&-
    preserve_work=1
    fail "publication parent identity changed; no final rename attempted"
  fi
  rename_status=0
  "$perl_tool" -MPOSIX=uname -e '
    use strict;
    use warnings;
    my (undef, $source, undef, $destination) = @ARGV;
    open my $source_directory, "<&", \*STDIN
      or die "cannot duplicate source parent descriptor: $!\n";
    open my $destination_directory, "<&", \*STDOUT
      or die "cannot duplicate destination parent descriptor: $!\n";
    my $source_fd = fileno($source_directory);
    my $destination_fd = fileno($destination_directory);
    my (undef, undef, undef, undef, $machine) = uname();
    my ($number, $flag);
    if ($^O eq "darwin") {
      ($number, $flag) = (488, 4);
    } elsif ($^O eq "linux" && $machine =~ /\A(?:x86_64|amd64)\z/) {
      ($number, $flag) = (316, 1);
    } elsif ($^O eq "linux" && $machine =~ /\A(?:arm64|aarch64)\z/) {
      ($number, $flag) = (276, 1);
    } else {
      die "unsupported platform for exact no-replace publication\n";
    }
    my $result =
      syscall($number, $source_fd, $source, $destination_fd, $destination, $flag);
    exit 17 if $result != 0 && $!{EEXIST};
    die "descriptor-relative no-replace rename failed: $!\n" if $result != 0;
  ' 0 "$publication_stage_name" 1 "$destination_name" 0<&7 1<&7 \
    || rename_status=$?
  if ((rename_status != 0)); then
    if [[ ! -e "$source" && ! -L "$source" \
      && -d "$publication_stage" && ! -L "$publication_stage" \
      && "$(entry_identity "$publication_stage")" == "$expected_source_identity" ]]; then
      chmod 0755 "$publication_stage"
      "$perl_tool" -MPOSIX=uname -e '
        use strict;
        use warnings;
        my (undef, $source, undef, $destination) = @ARGV;
        open my $source_directory, "<&", \*STDIN
          or die "cannot duplicate source parent descriptor: $!\n";
        open my $destination_directory, "<&", \*STDOUT
          or die "cannot duplicate destination parent descriptor: $!\n";
        my $source_fd = fileno($source_directory);
        my $destination_fd = fileno($destination_directory);
        my (undef, undef, undef, undef, $machine) = uname();
        my ($number, $flag) =
          $^O eq "darwin" ? (488, 4)
          : $^O eq "linux" && $machine =~ /\A(?:x86_64|amd64)\z/ ? (316, 1)
          : $^O eq "linux" && $machine =~ /\A(?:arm64|aarch64)\z/ ? (276, 1)
          : die "unsupported platform for publication rollback\n";
        syscall($number, $source_fd, $source, $destination_fd, $destination, $flag) == 0
          or die "descriptor-relative publication rollback failed: $!\n";
      ' 0 "$publication_stage_name" 1 "$source_name" 0<&7 1<&6 \
        || {
          preserve_work=1
          fail "descriptor-relative publication rollback failed; preserving work root"
        }
      chmod 0555 "$source"
    fi
    exec 6<&-
    exec 7<&-
    [[ -e "$destination" || -L "$destination" ]] \
      && fail "atomic no-replace publication refused occupied output"
    fail "atomic no-replace publication failed"
  fi
  exec 6<&-
  exec 7<&-
  [[ -d "$destination_parent" && ! -L "$destination_parent" \
    && "$(entry_identity "$destination_parent" 2>/dev/null || true)" == \
      "$expected_parent_identity" ]] \
    || fail "output parent identity changed during publication"
  [[ ! -e "$source" && ! -L "$source" \
    && ! -e "$publication_stage" && ! -L "$publication_stage" \
    && -d "$destination" && ! -L "$destination" \
    && "$(entry_identity "$destination")" == "$expected_source_identity" ]] \
    || {
      preserve_work=1
      fail "published bundle identity differs from verified source; preserving work root"
    }
}

path_contains() {
  local parent=$1
  local child=$2
  [[ "$child" == "$parent" || "$child" == "$parent"/* ]]
}

assert_disjoint_roots() {
  local left=$1
  local right=$2
  local label=$3
  if path_contains "$left" "$right" || path_contains "$right" "$left"; then
    fail "$label must be disjoint"
  fi
}

file_identity_ledger() {
  local root=$1
  local destination=$2
  (
    cd "$root"
    find -P . -type f -exec sh -c '
      for path do
        if stat -c "%d:%i" "$path" >/dev/null 2>&1; then
          stat -c "%d:%i" "$path"
        else
          stat -f "%d:%i" "$path"
        fi
      done
    ' sh {} +
  ) | LC_ALL=C sort -u >"$destination"
}

assert_no_shared_regular_inodes() {
  local left=$1
  local right=$2
  local label=$3
  local private=$4
  local left_ids="$private/inodes-left"
  local right_ids="$private/inodes-right"
  local status
  file_identity_ledger "$left" "$left_ids"
  file_identity_ledger "$right" "$right_ids"
  if LC_ALL=C "$perl_tool" - "$left_ids" "$right_ids" <<'PERL'
use strict;
use warnings;
my ($left_path, $right_path) = @ARGV;
open my $left, "<:raw", $left_path or die "cannot read left identity ledger: $!\n";
my %left = map { chomp; $_ => 1 } <$left>;
close $left or die "cannot close left identity ledger: $!\n";
open my $right, "<:raw", $right_path or die "cannot read right identity ledger: $!\n";
while (my $identity = <$right>) {
  chomp $identity;
  exit 0 if exists $left{$identity};
}
close $right or die "cannot close right identity ledger: $!\n";
exit 1;
PERL
  then
    fail "$label"
  else
    status=$?
    [[ "$status" == 1 ]] || fail "$label identity check failed"
  fi
  rm -f "$left_ids" "$right_ids"
}

repository_config_record() {
  local path=$1
  local label=$2
  local git_dir common_dir config
  git_dir=$(bound_git -C "$path" rev-parse --absolute-git-dir) \
    || fail "cannot resolve $label Git directory"
  common_dir=$(bound_git -C "$path" rev-parse \
    --path-format=absolute --git-common-dir) \
    || fail "cannot resolve $label Git common directory"
  for config in "$common_dir/config" "$git_dir/config.worktree"; do
    if [[ "$config" == "$common_dir/config" || -e "$config" || -L "$config" ]]; then
      [[ -f "$config" && ! -L "$config" ]] \
        || fail "$label has unsafe repository-local Git configuration storage"
      [[ $(entry_links "$config") == 1 ]] \
        || fail "$label repository-local Git configuration must not be a hard link"
      printf '%s\t%s\t%s\t%s\t%s\n' \
        "$config" "$(entry_mode "$config")" "$(entry_identity "$config")" \
        "$(entry_size "$config")" "$(sha256_file "$config")"
    fi
  done
}

assert_repository_config_unchanged() {
  local path=$1
  local label=$2
  local expected=$3
  [[ "$(repository_config_record "$path" "$label")" == "$expected" ]] \
    || fail "$label Git configuration storage changed during verification"
}

assert_clean_exact_repository() {
  local path=$1
  local label=$2
  local config_before config_after
  config_before=$(repository_config_record "$path" "$label")
  [[ $(bound_git -C "$path" rev-parse --verify "HEAD^{commit}" 2>/dev/null) == \
    "$source_sha" ]] || fail "$label HEAD differs from source SHA"
  [[ -z $(bound_git -C "$path" replace -l) ]] \
    || fail "$label has Git replacement objects"
  local unsafe_config
  unsafe_config=$(bound_git -C "$path" config --includes --local --get-regexp \
    '^(core\.fsmonitor|core\.hookspath|core\.attributesfile|core\.autocrlf|core\.eol|core\.safecrlf|core\.ignorestat|filter\..*|diff\..*\.(command|textconv)|merge\..*\.driver|remote\..*\.uploadpack|core\.sshcommand|protocol\..*\.allow)$' \
    2>/dev/null || true)
  [[ -z "$unsafe_config" ]] \
    || fail "$label has unsafe repository-local Git configuration"
  unsafe_config=$(bound_git -C "$path" config --local --get-regexp \
    '^(include\.path|includeif\..*\.path)$' 2>/dev/null || true)
  [[ -z "$unsafe_config" ]] \
    || fail "$label has unsafe repository-local Git configuration includes"
  local git_dir worktree_config
  git_dir=$(bound_git -C "$path" rev-parse --absolute-git-dir)
  worktree_config="$git_dir/config.worktree"
  if [[ -e "$worktree_config" || -L "$worktree_config" ]]; then
    [[ -f "$worktree_config" && ! -L "$worktree_config" ]] \
      || fail "$label has unsafe worktree Git configuration storage"
    unsafe_config=$(bound_git config --includes --file "$worktree_config" --get-regexp \
      '^(core\.fsmonitor|core\.hookspath|core\.attributesfile|core\.autocrlf|core\.eol|core\.safecrlf|core\.ignorestat|filter\..*|diff\..*\.(command|textconv)|merge\..*\.driver|remote\..*\.uploadpack|core\.sshcommand|protocol\..*\.allow)$' \
      2>/dev/null || true)
    [[ -z "$unsafe_config" ]] \
      || fail "$label has unsafe repository-local Git configuration"
    unsafe_config=$(bound_git config --file "$worktree_config" --get-regexp \
      '^(include\.path|includeif\..*\.path)$' 2>/dev/null || true)
    [[ -z "$unsafe_config" ]] \
      || fail "$label has unsafe repository-local Git configuration includes"
  fi
  [[ -z $(bound_git -C "$path" config --includes --get-regexp \
    '^(extensions\.partialclone|remote\..*\.promisor)$' 2>/dev/null || true) ]] \
    || fail "$label has partial-clone or promisor semantics"
  assert_git_storage_closed "$path" "$label"
  config_after=$(repository_config_record "$path" "$label")
  [[ "$config_after" == "$config_before" ]] \
    || fail "$label Git configuration storage changed during verification"
}

git_common_directory() {
  local repository_path=$1
  local common
  common=$(bound_git -C "$repository_path" rev-parse \
    --path-format=absolute --git-common-dir 2>/dev/null) \
    || fail "cannot resolve Git common directory: $repository_path"
  common=$(canonical_directory "$common" "Git common directory")
  printf '%s\n' "$common"
}

git_object_directory() {
  local repository_path=$1
  local objects
  objects=$(bound_git -C "$repository_path" rev-parse \
    --path-format=absolute --git-path objects 2>/dev/null) \
    || fail "cannot resolve Git object directory: $repository_path"
  objects=$(canonical_directory "$objects" "Git object directory")
  printf '%s\n' "$objects"
}

assert_git_storage_closed() {
  local clone=$1
  local label=${2:-repository}
  local git_dir common_dir directory
  git_dir=$(bound_git -C "$clone" rev-parse --absolute-git-dir)
  common_dir=$(git_common_directory "$clone")
  for directory in "$git_dir" "$common_dir"; do
    if [[ -e "$directory/objects" || -L "$directory/objects" ]]; then
      [[ -d "$directory/objects" && ! -L "$directory/objects" ]] \
        || fail "$label has a symlink or special entry in Git object storage"
      [[ -z $(find -P "$directory/objects" \
        \( -type l -o \( ! -type d ! -type f \) \) -print -quit) ]] \
        || fail "$label has a symlink or special entry in Git object storage"
      [[ -z $(find -P "$directory/objects" -type f -links +1 -print -quit) ]] \
        || fail "$label Git object file must not be a hard link"
    fi
    [[ ! -e "$directory/info/grafts" && ! -L "$directory/info/grafts" ]] \
      || fail "$label has legacy Git grafts"
    [[ ! -e "$directory/shallow" && ! -L "$directory/shallow" ]] \
      || fail "$label is shallow"
    [[ ! -e "$directory/objects/info/alternates" \
      && ! -L "$directory/objects/info/alternates" ]] \
      || fail "$label has Git alternates"
    [[ ! -e "$directory/objects/info/http-alternates" \
      && ! -L "$directory/objects/info/http-alternates" ]] \
      || fail "$label has Git HTTP alternates"
    if [[ -d "$directory/objects/pack" && ! -L "$directory/objects/pack" ]]; then
      [[ -z $(find -P "$directory/objects/pack" -maxdepth 1 \
        \( -type f -o -type l \) -name '*.promisor' -print -quit) ]] \
        || fail "$label has promisor object state"
    fi
  done
}

assert_no_alternates() {
  local clone=$1
  local label=${2:-fresh source clone retained Git alternates}
  assert_git_storage_closed "$clone" "$label"
}

assert_distinct_git_common_directories() {
  local left=$1
  local right=$2
  local label=$3
  [[ "$(git_common_directory "$left")" != "$(git_common_directory "$right")" ]] \
    || fail "$label"
  local left_objects right_objects
  left_objects=$(git_object_directory "$left")
  right_objects=$(git_object_directory "$right")
  [[ "$left_objects" != "$right_objects" ]] || fail "$label"
  ! path_contains "$left_objects" "$right_objects" \
    && ! path_contains "$right_objects" "$left_objects" \
    || fail "$label"
}

assert_checkout_matches_commit() {
  local checkout=$1
  local destination=$2
  local label=$3
  local strict_inventory=${4:-0}
  local git_tree="$work/private/${label//[^A-Za-z0-9._-]/-}.ls-tree"
  bound_git -C "$checkout" ls-tree -r -z --full-tree "$source_sha" >"$git_tree"
  LC_ALL=C "$perl_tool" -MDigest::SHA=sha1_hex,sha256_hex -MFile::Find \
    - "$checkout" "$git_tree" "$destination" "$source_sha" "$source_tree" \
      "$strict_inventory" <<'PERL' \
    || fail "$label tracked bytes differ from the exact source commit"
use strict;
use warnings;
use Digest::SHA qw(sha1_hex sha256_hex);
use File::Find;
my ($root, $tree_path, $destination, $source_sha, $source_tree, $strict_inventory) = @ARGV;
open my $tree_fh, "<:raw", $tree_path or die "cannot read Git tree: $!\n";
local $/;
my $tree = <$tree_fh>;
close $tree_fh or die "cannot close Git tree: $!\n";
open my $out, ">:raw", $destination or die "cannot write checkout ledger: $!\n";
print {$out} "format=bean-local-split-native-checkout-v1\n";
print {$out} "source_sha=$source_sha\n";
print {$out} "source_tree=$source_tree\n";
print {$out} "path\tmode\tblob\tsha256\tsize\n";
my %seen;
for my $entry (split /\0/, $tree // "") {
  next unless length $entry;
  my ($mode, $kind, $blob, $path) =
    $entry =~ /\A(100644|100755) (blob) ([0-9a-f]{40})\t(.+)\z/s;
  die "Git tree contains an unsupported or malformed entry\n"
    unless defined($path)
      && $path =~ /\A[A-Za-z0-9._\/-]+\z/
      && $path !~ m{(?:\A|/)\.\.(?:/|\z)}
      && $path !~ m{\A/|//|/\z}
      && !$seen{$path}++;
  my $absolute = "$root/$path";
  my @stat = lstat($absolute);
  die "tracked checkout entry is absent or not a regular file\n"
    unless @stat && -f _ && !-l _;
  die "tracked authority file must not be a hard link\n" unless $stat[3] == 1;
  my $executable = ($stat[2] & 0111) ? 1 : 0;
  die "tracked checkout mode differs\n"
    unless ($mode eq "100755") == $executable;
  open my $fh, "<:raw", $absolute or die "cannot read tracked checkout entry: $!\n";
  local $/;
  my $bytes = <$fh>;
  close $fh or die "cannot close tracked checkout entry: $!\n";
  $bytes //= "";
  my $actual_blob = sha1_hex("blob " . length($bytes) . "\0" . $bytes);
  die "tracked checkout blob bytes differ\n" unless $actual_blob eq $blob;
  print {$out} join("\t", $path, $mode, $blob, sha256_hex($bytes), length($bytes)), "\n";
}
close $out or die "cannot close checkout ledger: $!\n";
if ($strict_inventory) {
  find(
    {
      no_chdir => 1,
      follow => 0,
      wanted => sub {
        my $absolute = $File::Find::name;
        return if $absolute eq $root;
        (my $relative = $absolute) =~ s{\A\Q$root/\E}{};
        if ($relative eq ".git") {
          $File::Find::prune = 1 if -d $absolute;
          return;
        }
        my @stat = lstat($absolute);
        die "cannot stat checkout inventory entry\n" unless @stat;
        return if -d _;
        die "checkout contains an untracked or special entry\n"
          unless -f _ && !-l _ && exists $seen{$relative};
      },
    },
    $root,
  );
}
PERL
  rm -f "$git_tree"
}

assert_authority_checkout_unchanged() {
  local checkout=$1
  local label=$2
  local expected=$3
  local observed="$work/private/${label//[^A-Za-z0-9._-]/-}.observed.tsv"
  assert_checkout_matches_commit "$checkout" "$observed" "$label" 1
  cmp -s "$expected" "$observed" \
    || fail "$label tracked checkout ledger changed during execution"
  rm -f "$observed"
}

assert_native_row_contract() {
  local rows=$1
  local census=$2
  LC_ALL=C "$perl_tool" - "$rows" "$census" <<'PERL' \
    || fail "native row contract mismatch"
use strict;
use warnings;
my ($rows_path, $census_path) = @ARGV;
my $expected = <<'ROWS';
row_id	row_module	evidence_location	evidence
NATIVE-CRYPTO	crypto-ffi-sodium	crypto-ffi-sodium+node-app	SodiumEd25519Test;Bls12381KeygenTest;Ed25519BatchNativeTest;NodeDistributionNativeSmokeMain
NATIVE-NODE.DIFFUSION	node-diffusion	node-app	ProcessMemoryTest.residentIsPlausibleOnDarwinOrLinux
NATIVE-STORAGE	storage	storage	RawUtxoStoreTest.reopenPersisted
ROWS
open my $rows_fh, "<:raw", $rows_path or die "cannot read native rows: $!\n";
my $actual;
{
  local $/;
  $actual = <$rows_fh>;
}
close $rows_fh or die "cannot close native rows: $!\n";
die "exact native rows differ\n" unless defined($actual) && $actual eq $expected;

open my $census_fh, "<:raw", $census_path or die "cannot read census: $!\n";
my $header = <$census_fh>;
die "census header mismatch\n" unless defined($header);
chomp $header;
my @header = split /\t/, $header, -1;
my %column;
@column{@header} = (0 .. $#header);
for my $required (qw(id kind consumer_owner consumer_project provider_project provider_symbol provider_source)) {
  die "census omits $required\n" unless exists $column{$required};
}
my %expected_census = (
  "NATIVE-CRYPTO" => [
    "native", "kalxas+bitgongjakso", "crypto-ffi-sodium", "crypto-ffi-sodium",
    "libsodium+blst+ed25519batch+libsecp256k1", "crypto-ffi-sodium/src/main/java",
  ],
  "NATIVE-NODE.DIFFUSION" => [
    "native", "bitgongjakso", "node-diffusion", "node-diffusion",
    "macos-libproc+FFM", "node-diffusion/src/main/java/com/zw3rk/bean/node/ProcessMemory.java",
  ],
  "NATIVE-STORAGE" => [
    "native", "kalxas+bitgongjakso", "storage", "storage",
    "FFM-mmap", "storage/src/main/java",
  ],
);
my %observed;
while (my $line = <$census_fh>) {
  chomp $line;
  my @field = split /\t/, $line, -1;
  my $id = $field[$column{id}];
  next unless exists $expected_census{$id};
  die "census repeats native row\n" if exists $observed{$id};
  $observed{$id} = [
    @field[@column{qw(kind consumer_owner consumer_project provider_project provider_symbol provider_source)}]
  ];
}
close $census_fh or die "cannot close census: $!\n";
for my $id (sort keys %expected_census) {
  die "census omits native row\n" unless exists $observed{$id};
  die "census native row fields differ\n"
    unless join("\0", @{$observed{$id}}) eq join("\0", @{$expected_census{$id}});
}
PERL
}

assert_no_cargo_configuration() {
  local directory=$1
  while :; do
    for cargo_config in "$directory/.cargo/config" "$directory/.cargo/config.toml"; do
      [[ ! -e "$cargo_config" && ! -L "$cargo_config" ]] \
        || fail "parent Cargo configuration is forbidden: $cargo_config"
    done
    [[ "$directory" == / ]] && break
    directory=${directory%/*}
    [[ -n "$directory" ]] || directory=/
  done
}

tool_record() {
  local path=$1
  printf '%s\t%s\t%s\t%s\n' \
    "$path" "$(entry_mode "$path")" "$(entry_identity "$path")" "$(sha256_file "$path")"
}

assert_tool_unchanged() {
  local label=$1
  local path=$2
  local expected=$3
  [[ "$(tool_record "$path")" == "$expected" ]] \
    || fail "runtime tool changed after execution: $label"
}

assert_runtime_tool_unchanged() {
  local label=$1
  local path=$2
  local expected=$3
  canonical_immutable_executable "$path" "$label" >/dev/null
  assert_tool_unchanged "$label" "$path" "$expected"
}

native_record() {
  local path=$1
  printf '%s\t%s\t%s\t%s\t%s\n' \
    "$path" "$(entry_mode "$path")" "$(entry_identity "$path")" \
    "$(entry_size "$path")" "$(sha256_file "$path")"
}

assert_native_unchanged() {
  local label=$1
  local path=$2
  local expected=$3
  [[ "$(native_record "$path")" == "$expected" ]] \
    || fail "native input changed after snapshot: $label"
}

canonical_system_executable() {
  local name=$1
  local location
  location=$(command -v "$name") || fail "required fixed system tool is absent: $name"
  [[ "$location" == /usr/bin/* || "$location" == /bin/* ]] \
    || fail "fixed system tool escaped /usr/bin:/bin: $name"
  "$perl_tool" -MCwd=abs_path -e '
    my ($path, $name) = @ARGV;
    my $canonical = abs_path($path);
    die "cannot canonicalize fixed system tool: $name\n" unless defined $canonical;
    my @stat = lstat($canonical);
    die "fixed system tool is not a root-owned regular executable: $name\n"
      unless @stat && -f _ && !-l _ && -x _ && $stat[4] == 0;
    die "fixed system tool is group/world writable: $name\n" if $stat[2] & 0022;
    print "$canonical\n";
  ' "$location" "$name" || fail "fixed system tool authority failed: $name"
}

perl_tool=$(canonical_immutable_executable "$perl_tool" "Perl executable")
system_tool_names=(
  bash cat chmod cmp cp find grep id install ln mkdir mktemp mv readlink rm rmdir sed sh sort stat tr uname wc
)
system_tool_paths=()
system_tool_originals=()
for system_tool_name in "${system_tool_names[@]}"; do
  system_tool_path=$(canonical_system_executable "$system_tool_name")
  system_tool_paths+=("$system_tool_path")
  system_tool_originals+=("$(tool_record "$system_tool_path")")
done
assert_system_tools_unchanged() {
  local system_tool_index
  for ((system_tool_index = 0;
    system_tool_index < ${#system_tool_names[@]};
    system_tool_index++)); do
    assert_tool_unchanged \
      "system:${system_tool_names[$system_tool_index]}" \
      "${system_tool_paths[$system_tool_index]}" \
      "${system_tool_originals[$system_tool_index]}"
  done
}
git_tool=$(canonical_immutable_executable "$git_tool" "Git executable")
ROOT=$(canonical_git_top "$ROOT" "tool root")
repository=$(canonical_git_top "$repository" "source repository")
assert_disjoint_roots "$ROOT" "$repository" "tool root and source repository"
assert_clean_exact_repository "$ROOT" "tool root"
assert_clean_exact_repository "$repository" "source repository"
root_config_original=$(repository_config_record "$ROOT" "tool root")
source_config_original=$(repository_config_record "$repository" "source repository")
assert_no_alternates "$ROOT" "tool root"
assert_no_alternates "$repository" "source repository"
assert_distinct_git_common_directories \
  "$ROOT" "$repository" \
  "tool root and source repository share Git common object store"

gradle=$(canonical_immutable_executable "$gradle" "Gradle executable")
java=$(canonical_immutable_executable "$java" "Java executable")
cargo=$(canonical_immutable_executable "$cargo" "Cargo executable")
rustc=$(canonical_immutable_executable "$rustc" "Rustc executable")
output=$(canonical_absent_directory "$output" "output")
assert_disjoint_roots "$ROOT" "$output" "output and tool root"
assert_disjoint_roots "$repository" "$output" "output and source repository"

parent=${output%/*}
name=${output##*/}
work=$(mktemp -d "$parent/.${name}.work.XXXXXX")
work=$(cd "$work" && pwd -P)
parent_identity=$(entry_identity "$parent")
work_identity=$(entry_identity "$work")
preserve_work=0
cleanup() {
  local incoming=$?
  local cleanup_status
  trap - EXIT
  if ((preserve_work)); then
    printf '%s\n' \
      "run-local-split-native-proof: preserving work root after authority replacement: $work" \
      >&2
    exit "$incoming"
  fi
  if [[ ! -d "$parent" || -L "$parent" \
    || "$(entry_identity "$parent" 2>/dev/null || true)" != "$parent_identity" ]]; then
    printf '%s\n' \
      "run-local-split-native-proof: output parent identity changed; refusing recursive cleanup: $work" \
      >&2
    exit 1
  fi
  if [[ ! -d "$work" || -L "$work" \
    || "$(entry_identity "$work" 2>/dev/null || true)" != "$work_identity" ]]; then
    printf '%s\n' \
      "run-local-split-native-proof: work root identity changed; refusing recursive cleanup: $work" \
      >&2
    exit 1
  fi
  (
    cd "$work" || exit 91
    [[ "$(entry_identity . 2>/dev/null || true)" == "$work_identity" ]] || exit 92
    if ((fixture_mode)) \
      && [[ "${BEAN_NATIVE_PROOF_FIXTURE_REPLACE_WORK_ROOT_AFTER_CHECK-0}" == 1 ]]; then
      replacement_original="$work.after-check-original"
      mv "$work" "$replacement_original"
      mkdir "$work"
      printf 'preserve this after-check replacement\n' \
        >"$work/after-check-replacement-sentinel"
    fi
    find -P . -xdev -type d -exec chmod u+rwx {} + 2>/dev/null || exit 93
    find -P . -xdev ! -type d -exec rm -f -- {} + || exit 94
    find -P . -xdev -depth -mindepth 1 -type d -exec rmdir -- {} + || exit 95
    chmod 0500 . || exit 96
  )
  cleanup_status=$?
  [[ "$cleanup_status" == 0 ]] \
    || {
      printf '%s\n' \
        "run-local-split-native-proof: descriptor-bound cleanup failed; preserving work root: $work" \
        >&2
      exit 1
    }
  if [[ ! -d "$work" || -L "$work" \
    || "$(entry_identity "$work" 2>/dev/null || true)" != "$work_identity" ]]; then
    printf '%s\n' \
      "run-local-split-native-proof: work root identity changed; refusing pathname removal: $work" \
      >&2
    exit 1
  fi
  # Keep the empty, mode-0500 anchor. Removing it by pathname would reopen the exact
  # check/remove race this cleanup is designed to avoid.
  exit "$incoming"
}
trap cleanup EXIT
mkdir -m 0700 "$work/private"

java_bin=${java%/*}
[[ "${java##*/}" == java && "${java_bin##*/}" == bin ]] \
  || fail "Java executable must be the canonical JAVA_HOME/bin/java"
java_home=${java_bin%/*}
java_home=$(canonical_directory "$java_home" "Java home")
[[ "$java_home/bin/java" == "$java" ]] \
  || fail "Java executable differs from canonical Java home"

tool_bin="$work/tool-bin"
mkdir "$tool_bin"
ln -s "$git_tool" "$tool_bin/git"
chmod 0555 "$tool_bin"
child_git_shim="$tool_bin/git"
tool_bin_identity=$(entry_identity "$tool_bin")
symlink_identity() {
  LC_ALL=C "$perl_tool" -e '
    my @stat = lstat($ARGV[0]);
    die "cannot lstat symlink\n" unless @stat && -l _;
    print "$stat[0]:$stat[1]\n";
  ' "$1"
}
child_git_shim_identity=$(symlink_identity "$child_git_shim")
assert_child_git_shim() {
  [[ -d "$tool_bin" && ! -L "$tool_bin" \
    && "$(entry_identity "$tool_bin")" == "$tool_bin_identity" \
    && -L "$child_git_shim" \
    && "$(symlink_identity "$child_git_shim")" == "$child_git_shim_identity" \
    && "$(readlink "$child_git_shim")" == "$git_tool" ]] \
    || fail "bound child Git shim changed during execution"
}
assert_child_git_shim

export PATH="$tool_bin:$SYSTEM_PATH"
export JAVA_HOME="$java_home"
export JDK25="$java_home"
export BEAN_NATIVE_PROOF_JAVA_HOME="$java_home"
export BEAN_NATIVE_PROOF_JAVA_EXECUTABLE="$java"
export BEAN_NATIVE_PROOF_GIT_EXECUTABLE="$git_tool"
export BEAN_NATIVE_PROOF_CHILD_GIT_SHIM="$child_git_shim"
export BEAN_NATIVE_PROOF_RUSTC_EXECUTABLE="$rustc"
unset JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS GRADLE_OPTS
unset RUSTC_WRAPPER RUSTC_WORKSPACE_WRAPPER
unset CARGO_BUILD_RUSTC_WRAPPER CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER
unset CARGO_ENCODED_RUSTFLAGS
unset CARGO_HOME CARGO_TARGET_DIR RUSTC RUSTFLAGS
for cargo_environment_prefix in CARGO_BUILD_ CARGO_TARGET_ CARGO_PROFILE_; do
  while IFS= read -r cargo_environment_name; do
    [[ -n "$cargo_environment_name" ]] && unset "$cargo_environment_name"
  done < <(compgen -A variable "$cargo_environment_prefix")
done

assert_no_shared_regular_inodes \
  "$ROOT" "$repository" \
  "tool root and source repository share regular-file identities" "$work/private"

root_tree=$(bound_git -C "$ROOT" rev-parse "HEAD^{tree}")
source_tree=$(bound_git -C "$repository" rev-parse "HEAD^{tree}")
[[ "$root_tree" == "$source_tree" ]] \
  || fail "tool root and source repository trees differ"
root_authority_ledger="$work/private/tool-root-authority.tsv"
source_authority_ledger="$work/private/source-repository-authority.tsv"
assert_checkout_matches_commit "$ROOT" "$root_authority_ledger" "tool root" 1
assert_checkout_matches_commit \
  "$repository" "$source_authority_ledger" "source repository" 1

root_coordinator="$ROOT/scripts/architecture/run-local-split-native-proof.sh"
root_verifier="$ROOT/scripts/architecture/verify-local-split-native-proof.sh"
root_rows="$ROOT/config/architecture/r12-native-proof-rows.tsv"
root_census="$ROOT/config/architecture/bean-supported-api.tsv"
source_coordinator="$repository/scripts/architecture/run-local-split-native-proof.sh"
source_verifier="$repository/scripts/architecture/verify-local-split-native-proof.sh"
source_rows="$repository/config/architecture/r12-native-proof-rows.tsv"
source_census="$repository/config/architecture/bean-supported-api.tsv"
for bound in \
  "$root_coordinator" "$root_verifier" "$root_rows" "$root_census" \
  "$source_coordinator" "$source_verifier" "$source_rows" "$source_census"; do
  [[ -f "$bound" && ! -L "$bound" ]] || fail "source-bound proof input is absent or a symlink"
  [[ $(entry_links "$bound") == 1 ]] \
    || fail "source-bound proof input must not be a hard link"
done
[[ $(sha256_file "$root_coordinator") == "$(sha256_file "$source_coordinator")" ]] \
  || fail "executing coordinator differs from candidate coordinator"
[[ $(sha256_file "$root_verifier") == "$(sha256_file "$source_verifier")" ]] \
  || fail "executing verifier differs from candidate verifier"
[[ $(sha256_file "$root_rows") == "$(sha256_file "$source_rows")" ]] \
  || fail "executing row contract differs from candidate row contract"
[[ $(sha256_file "$root_census") == "$(sha256_file "$source_census")" ]] \
  || fail "executing census differs from candidate census"
assert_native_row_contract "$root_rows" "$root_census"
assert_native_row_contract "$source_rows" "$source_census"

bound_verifier="$work/private/verify-local-split-native-proof.sh"
install -m 0500 "$root_verifier" "$bound_verifier"
bound_verifier_identity=$(entry_identity "$bound_verifier")
bound_verifier_sha=$(sha256_file "$bound_verifier")
assert_private_bound_verifier() {
  [[ -f "$bound_verifier" && ! -L "$bound_verifier" \
    && "$(entry_links "$bound_verifier")" == 1 \
    && "$(entry_identity "$bound_verifier")" == "$bound_verifier_identity" \
    && "$(sha256_file "$bound_verifier")" == "$bound_verifier_sha" ]] \
    || fail "private byte-captured verifier changed"
}
assert_bound_verifier() {
  assert_private_bound_verifier
  [[ -f "$root_verifier" && ! -L "$root_verifier" \
    && -f "$source_verifier" && ! -L "$source_verifier" \
    && "$(entry_links "$root_verifier")" == 1 \
    && "$(entry_links "$source_verifier")" == 1 \
    && "$(sha256_file "$root_verifier")" == "$bound_verifier_sha" \
    && "$(sha256_file "$source_verifier")" == "$bound_verifier_sha" ]] \
    || fail "executing verifier differs from candidate verifier"
}
assert_bound_verifier
verifier_swap_hook_done=0
bound_verifier_swap_hook_done=0
maybe_swap_verifier_after_check() {
  ((fixture_mode)) \
    && [[ "${BEAN_NATIVE_PROOF_FIXTURE_SWAP_VERIFIER_AFTER_CHECK-0}" == 1 ]] \
    && ((verifier_swap_hook_done == 0)) \
    || return 0
  verifier_swap_hook_done=1
  mv "$root_verifier" "$root_verifier.pre-swap-original"
  cat >"$root_verifier" <<'REPLACEMENT_VERIFIER'
#!/bin/bash
printf 'replacement verifier executed\n' \
  >"${BEAN_NATIVE_PROOF_FIXTURE_SWAP_VERIFIER_MARKER:?}"
exit 99
REPLACEMENT_VERIFIER
  chmod 0755 "$root_verifier"
}
maybe_swap_bound_verifier_after_assert() {
  ((fixture_mode)) \
    && [[ "${BEAN_NATIVE_PROOF_FIXTURE_SWAP_BOUND_VERIFIER_AFTER_ASSERT-0}" == 1 ]] \
    && ((bound_verifier_swap_hook_done == 0)) \
    || return 0
  bound_verifier_swap_hook_done=1
  mv "$bound_verifier" "$bound_verifier.pre-swap-original"
  cat >"$bound_verifier" <<'REPLACEMENT_BOUND_VERIFIER'
#!/bin/bash
printf 'replacement private verifier executed\n' \
  >"${BEAN_NATIVE_PROOF_FIXTURE_SWAP_BOUND_VERIFIER_MARKER:?}"
exit 99
REPLACEMENT_BOUND_VERIFIER
  chmod 0500 "$bound_verifier"
  printf 'preserve this replacement private verifier\n' \
    >"$work/private/bound-verifier-replacement"
}
run_bound_verifier() {
  local verifier_status=0
  exec 9<"$bound_verifier"
  assert_private_bound_verifier
  maybe_swap_bound_verifier_after_assert
  [[ "$(descriptor_identity 9)" == "$bound_verifier_identity" \
    && "$(descriptor_links 9)" == 1 ]] \
    || fail "private byte-captured verifier descriptor mismatch"
  run_without_git_environment /bin/bash -p /dev/fd/9 "$@" \
    || verifier_status=$?
  exec 9<&-
  if [[ ! -f "$bound_verifier" || -L "$bound_verifier" \
    || "$(entry_identity "$bound_verifier" 2>/dev/null || true)" != \
      "$bound_verifier_identity" \
    || "$(sha256_file "$bound_verifier" 2>/dev/null || true)" != \
      "$bound_verifier_sha" ]]; then
    preserve_work=1
    fail "private byte-captured verifier pathname changed after descriptor-bound execution"
  fi
  ((verifier_status == 0)) || return "$verifier_status"
}

run_bound_verifier_in_directory() {
  local expected_directory_identity=$1
  shift
  local verifier_status=0
  exec 9<"$bound_verifier"
  assert_private_bound_verifier
  maybe_swap_bound_verifier_after_assert
  [[ "$(descriptor_identity 9)" == "$bound_verifier_identity" \
    && "$(descriptor_links 9)" == 1 ]] \
    || fail "private byte-captured verifier descriptor mismatch"
  run_without_git_environment "$perl_tool" -e '
    use strict;
    use warnings;
    my $expected = shift;
    open my $directory, "<&", \*STDIN
      or die "cannot duplicate held output directory: $!\n";
    my @directory = stat($directory);
    @directory or die "cannot stat held output directory: $!\n";
    die "held output directory identity mismatch\n"
      unless "$directory[0]:$directory[1]" eq $expected;
    chdir($directory) or die "cannot enter held output directory: $!\n";
    my @cwd = stat(".");
    @cwd or die "cannot stat held output working directory: $!\n";
    die "held output working directory identity mismatch\n"
      unless "$cwd[0]:$cwd[1]" eq $expected;
    my @command = ("/bin/bash", "-p", "/dev/fd/9", @ARGV);
    exec {$command[0]} @command
      or die "cannot execute descriptor-bound verifier: $!\n";
  ' "$expected_directory_identity" "$@" 0<&8 || verifier_status=$?
  exec 9<&-
  if [[ ! -f "$bound_verifier" || -L "$bound_verifier" \
    || "$(entry_identity "$bound_verifier" 2>/dev/null || true)" != \
      "$bound_verifier_identity" \
    || "$(sha256_file "$bound_verifier" 2>/dev/null || true)" != \
      "$bound_verifier_sha" ]]; then
    preserve_work=1
    fail "private byte-captured verifier pathname changed after descriptor-bound execution"
  fi
  ((verifier_status == 0)) || return "$verifier_status"
}

if ((fixture_mode)); then
  [[ -f "$ROOT/.bean-local-split-native-proof-fixture" \
    && -f "$repository/.bean-local-split-native-proof-fixture" ]] \
    || fail "--fixture-mode requires the committed fixture marker in both roots"
  platform=fixture/fixture
  extension=fixture
else
  [[ ! -e "$ROOT/.bean-local-split-native-proof-fixture" \
    && ! -L "$ROOT/.bean-local-split-native-proof-fixture" \
    && ! -e "$repository/.bean-local-split-native-proof-fixture" \
    && ! -L "$repository/.bean-local-split-native-proof-fixture" ]] \
    || fail "fixture marker is forbidden in production mode"
  case "$(uname -s)" in
    Darwin) os=darwin; extension=dylib ;;
    Linux) os=linux; extension=so ;;
    *) fail "unsupported native proof OS: $(uname -s)" ;;
  esac
  case "$(uname -m)" in
    arm64|aarch64) arch=aarch64 ;;
    x86_64|amd64) arch=x86_64 ;;
    *) fail "unsupported native proof architecture: $(uname -m)" ;;
  esac
  platform="$os/$arch"
fi

resolve_native_input() {
  local label=$1
  local directory=$2
  local pattern=$3
  local candidates found canonical canonical_candidates='' mode count
  directory=$(canonical_directory "$directory" "$label directory")
  candidates=$(find -L "$directory" -maxdepth 1 -type f -name "$pattern" -print | LC_ALL=C sort)
  [[ -n "$candidates" ]] || fail "$label native input is absent"
  while IFS= read -r found; do
    [[ -n "$found" ]] || continue
    canonical=$("$perl_tool" -MCwd=abs_path -e '
      my $path = abs_path($ARGV[0]);
      die "cannot canonicalize native input\n" unless defined $path;
      print "$path\n";
    ' "$found") || fail "$label native input cannot be canonicalized"
    ! forbidden_path_bytes "$canonical" \
      || fail "$label native input target path contains a forbidden byte"
    if [[ $'\n'"$canonical_candidates"$'\n' != *$'\n'"$canonical"$'\n'* ]]; then
      canonical_candidates+="$canonical"$'\n'
    fi
  done <<<"$candidates"
  count=$(printf '%s' "$canonical_candidates" | sed '/^$/d' | wc -l | tr -d ' ')
  [[ "$count" == 1 ]] \
    || fail "$label native input pattern resolves to multiple distinct files"
  canonical=${canonical_candidates%%$'\n'*}
  [[ -f "$canonical" && ! -L "$canonical" ]] \
    || fail "$label native input target is not one regular non-symlink file"
  mode=$(entry_mode "$canonical")
  (( (8#$mode & 8#222) == 0 )) || fail "$label native input target must be immutable"
  [[ $(entry_links "$canonical") == 1 ]] \
    || fail "$label native input target must not be a hard link"
  if ((fixture_mode == 0)) \
    || [[ "${BEAN_NATIVE_PROOF_FIXTURE_REQUIRE_PRODUCTION_NATIVE_ANCESTRY-0}" == 1 ]]; then
    [[ "$(entry_owner "$canonical")" != "$effective_uid" ]] \
      || fail "$label native input ancestor must be immutable"
    assert_immutable_executable_ancestry \
      "${canonical%/*}" "$label native input" "$(entry_owner "$canonical")" 0
  fi
  printf '%s\n' "$canonical"
}

if ((fixture_mode)); then
  libsodium_source=$(resolve_native_input \
    libsodium "$repository/fixture-native/libsodium" 'libsodium.fixture')
  blst_source=$(resolve_native_input blst "$repository/fixture-native/blst" 'libblst.fixture')
  secp_source=$(resolve_native_input \
    libsecp256k1 "$repository/fixture-native/secp256k1" 'libsecp256k1.fixture')
else
  [[ -n "${CARDANO_BEAN_LIBSODIUM-}" ]] \
    || fail "CARDANO_BEAN_LIBSODIUM must name the pinned Nix library directory"
  [[ -n "${CARDANO_BEAN_LIBBLST-}" ]] \
    || fail "CARDANO_BEAN_LIBBLST must name the pinned Nix library directory"
  [[ -n "${CARDANO_BEAN_LIBSECP256K1-}" ]] \
    || fail "CARDANO_BEAN_LIBSECP256K1 must name the pinned Nix library directory"
  libsodium_source=$(resolve_native_input \
    libsodium "$CARDANO_BEAN_LIBSODIUM" "libsodium*.$extension")
  blst_source=$(resolve_native_input blst "$CARDANO_BEAN_LIBBLST" "libblst*.$extension")
  secp_source=$(resolve_native_input \
    libsecp256k1 "$CARDANO_BEAN_LIBSECP256K1" "libsecp256k1*.$extension")
fi

libsodium_original=$(native_record "$libsodium_source")
blst_original=$(native_record "$blst_source")
secp_original=$(native_record "$secp_source")

tool_names=(gradle java cargo rustc git perl)
tool_labels=(
  "Gradle executable"
  "Java executable"
  "Cargo executable"
  "Rustc executable"
  "Git executable"
  "Perl executable"
)
tool_paths=("$gradle" "$java" "$cargo" "$rustc" "$git_tool" "$perl_tool")
tool_originals=()
for tool_path in "${tool_paths[@]}"; do
  tool_originals+=("$(tool_record "$tool_path")")
done
assert_all_runtime_tools_unchanged() {
  local tool_index
  for ((tool_index = 0; tool_index < ${#tool_names[@]}; tool_index++)); do
    assert_runtime_tool_unchanged \
      "${tool_labels[$tool_index]}" "${tool_paths[$tool_index]}" \
      "${tool_originals[$tool_index]}"
  done
}

bundle="$work/bundle"
mkdir -p "$bundle/runs"
{
  printf 'tool\tpath\tmode\tidentity\tsha256\n'
  for ((system_tool_index = 0;
    system_tool_index < ${#system_tool_names[@]};
    system_tool_index++)); do
    printf '%s\t%s\t%s\t%s\t%s\n' \
      "${system_tool_names[$system_tool_index]}" \
      "${system_tool_paths[$system_tool_index]}" \
      "$(entry_mode "${system_tool_paths[$system_tool_index]}")" \
      "$(entry_identity "${system_tool_paths[$system_tool_index]}")" \
      "$(sha256_file "${system_tool_paths[$system_tool_index]}")"
  done
} >"$bundle/system-tools.tsv"

source_inputs=(
  config/architecture/bean-supported-api.tsv
  config/architecture/r12-native-proof-rows.tsv
  crypto-ffi-sodium/native/ed25519-batch/Cargo.lock
  crypto-ffi-sodium/native/ed25519-batch/Cargo.toml
  crypto-ffi-sodium/native/ed25519-batch/src/lib.rs
  crypto-ffi-sodium/src/test/java/com/zw3rk/bean/crypto/Bls12381KeygenTest.java
  crypto-ffi-sodium/src/test/java/com/zw3rk/bean/crypto/sodium/Ed25519BatchNativeTest.java
  crypto-ffi-sodium/src/test/java/com/zw3rk/bean/crypto/sodium/SodiumEd25519Test.java
  node-app/src/main/java/com/zw3rk/bean/node/NodeDistributionNativeSmokeMain.java
  node-app/src/test/java/com/zw3rk/bean/node/ProcessMemoryTest.java
  scripts/architecture/run-local-split-native-proof.sh
  scripts/architecture/verify-local-split-native-proof.sh
  storage/src/test/java/com/zw3rk/bean/storage/RawUtxoStoreTest.java
)
{
  printf 'path\tsha256\n'
  for relative in "${source_inputs[@]}"; do
    [[ -f "$repository/$relative" && ! -L "$repository/$relative" ]] \
      || fail "required native proof source input is absent: $relative"
    printf '%s\t%s\n' "$relative" "$(sha256_file "$repository/$relative")"
  done
} >"$bundle/source-inputs.tsv"

gradle_init="$bundle/gradle-native-proof.init.gradle"
cat >"$gradle_init" <<'GRADLE_INIT'
import org.gradle.api.GradleException
import org.gradle.api.tasks.testing.Test

def expectedHome = new File(System.getenv("BEAN_NATIVE_PROOF_JAVA_HOME")).canonicalPath
def expectedJava = new File(System.getenv("BEAN_NATIVE_PROOF_JAVA_EXECUTABLE")).canonicalPath
def daemonHome = new File(System.getProperty("java.home")).canonicalPath
def daemonJava = new File(
    ProcessHandle.current().info().command().orElse("")
).canonicalPath
if (daemonHome != expectedHome) {
    throw new GradleException("native proof Gradle daemon Java home mismatch")
}
if (daemonJava != expectedJava) {
    throw new GradleException("native proof Gradle daemon Java executable mismatch")
}
println("NATIVE_PROOF_GRADLE_DAEMON_JAVA_HOME=${daemonHome}")
println("NATIVE_PROOF_GRADLE_DAEMON_JAVA_EXECUTABLE=${daemonJava}")

gradle.allprojects {
    tasks.withType(Test).configureEach {
        executable = expectedJava
        doFirst {
            def workerJava = new File(executable).canonicalPath
            if (workerJava != expectedJava) {
                throw new GradleException("native proof test-worker Java executable mismatch")
            }
            println("NATIVE_PROOF_TEST_WORKER_JAVA_EXECUTABLE=${workerJava}")
        }
    }
}
GRADLE_INIT
chmod 0444 "$gradle_init"

expected_arguments="$bundle/expected-arguments.tsv"
cat >"$expected_arguments" <<'ARGUMENTS'
command	arguments
gradle-version	--no-daemon --no-build-cache --rerun-tasks --refresh-dependencies --max-workers=1 --console=plain --dependency-verification=strict -Dorg.gradle.java.home=JAVA_HOME --init-script PROOF:gradle-init --version
java-version	-version
cargo-version	--version
rustc-version	--version
git-version	--version
perl-version	-V:version
child-git-version	--version
cargo-build	build --release --locked --manifest-path crypto-ffi-sodium/native/ed25519-batch/Cargo.toml
crypto-tests	--no-daemon --no-build-cache --rerun-tasks --refresh-dependencies --max-workers=1 --console=plain --dependency-verification=strict -Dorg.gradle.java.home=JAVA_HOME --init-script PROOF:gradle-init -Dcardano.bean.libsodium.path=SNAPSHOT/libsodium.PLATFORM -Dcardano.bean.libblst.path=SNAPSHOT/libblst.PLATFORM -Dcardano.bean.libed25519batch.path=SNAPSHOT/libed25519batch.PLATFORM :crypto-ffi-sodium:test --tests com.zw3rk.bean.crypto.sodium.SodiumEd25519Test --tests com.zw3rk.bean.crypto.Bls12381KeygenTest --tests com.zw3rk.bean.crypto.sodium.Ed25519BatchNativeTest
diffusion-test	--no-daemon --no-build-cache --rerun-tasks --refresh-dependencies --max-workers=1 --console=plain --dependency-verification=strict -Dorg.gradle.java.home=JAVA_HOME --init-script PROOF:gradle-init :node-app:test --tests com.zw3rk.bean.node.ProcessMemoryTest.residentIsPlausibleOnDarwinOrLinux
storage-test	--no-daemon --no-build-cache --rerun-tasks --refresh-dependencies --max-workers=1 --console=plain --dependency-verification=strict -Dorg.gradle.java.home=JAVA_HOME --init-script PROOF:gradle-init :storage:test --tests com.zw3rk.bean.storage.RawUtxoStoreTest.reopenPersisted
node-classes	--no-daemon --no-build-cache --rerun-tasks --refresh-dependencies --max-workers=1 --console=plain --dependency-verification=strict -Dorg.gradle.java.home=JAVA_HOME --init-script PROOF:gradle-init :node-app:installDist
node-smoke	--enable-native-access=ALL-UNNAMED -Dcardano.bean.libsodium.path=SNAPSHOT/libsodium.PLATFORM -Dcardano.bean.libblst.path=SNAPSHOT/libblst.PLATFORM -Dcardano.bean.libsecp256k1.path=SNAPSHOT/libsecp256k1.PLATFORM -cp node-app/build/install/node-app/lib/* com.zw3rk.bean.node.NodeDistributionNativeSmokeMain
ARGUMENTS
actual_arguments="$bundle/actual-arguments.tsv"
printf 'run\tcommand\tindex\targument\n' >"$actual_arguments"

gradle_args=(
  --no-daemon
  --no-build-cache
  --rerun-tasks
  --refresh-dependencies
  --max-workers=1
  --console=plain
  --dependency-verification=strict
  "-Dorg.gradle.java.home=$java_home"
  --init-script
  "$gradle_init"
)

write_log_header() {
  local destination=$1
  local run=$2
  local command_id=$3
  printf 'format=bean-local-split-native-execution-log-v1\nrun=%s\ncommand=%s\n' \
    "$run" "$command_id" >"$destination"
}

run_logged() {
  local destination=$1
  local run=$2
  local command_id=$3
  local terminal=$4
  shift 4
  local index=0 argument normalized
  for argument in "$@"; do
    LC_ALL=C "$perl_tool" \
      -e 'exit($ARGV[0] =~ /[\x00-\x1f\x7f\t\r\n]/ ? 1 : 0)' -- "$argument" \
      || fail "$command_id contains an argument unsafe for the evidence ledger"
    normalized=$argument
    case "$normalized" in
      "$gradle") normalized=TOOL:gradle ;;
      "$java") normalized=TOOL:java ;;
      "$cargo") normalized=TOOL:cargo ;;
      "$rustc") normalized=TOOL:rustc ;;
      "$git_tool") normalized=TOOL:git ;;
      "$perl_tool") normalized=TOOL:perl ;;
      "$child_git_shim") normalized=CHILD:git ;;
      "-Dorg.gradle.java.home=$java_home") normalized=-Dorg.gradle.java.home=JAVA_HOME ;;
      "$gradle_init") normalized=PROOF:gradle-init ;;
      -Dcardano.bean.*.path="$bundle/runs/$run/native/"*)
        normalized="${normalized%%=*}=SNAPSHOT/${normalized##*/}"
        ;;
    esac
    printf '%s\t%s\t%s\t%s\n' "$run" "$command_id" "$index" "$normalized" \
      >>"$actual_arguments"
    ((index += 1))
  done
  assert_all_runtime_tools_unchanged
  assert_system_tools_unchanged
  assert_repository_config_unchanged "$ROOT" "tool root" "$root_config_original"
  assert_repository_config_unchanged \
    "$repository" "source repository" "$source_config_original"
  write_log_header "$destination" "$run" "$command_id"
  if ! "$@" >>"$destination" 2>&1; then
    sed -n '1,240p' "$destination" >&2
    fail "$command_id failed for run $run"
  fi
  assert_all_runtime_tools_unchanged
  assert_system_tools_unchanged
  assert_repository_config_unchanged "$ROOT" "tool root" "$root_config_original"
  assert_repository_config_unchanged \
    "$repository" "source repository" "$source_config_original"
  printf 'terminal=%s\n' "$terminal" >>"$destination"
}

copy_junit() {
  local source=$1
  local destination=$2
  [[ -f "$source" && ! -L "$source" ]] || fail "required JUnit XML is absent: $source"
  install -m 0444 "$source" "$destination"
}

snapshot_native() {
  local source=$1
  local destination=$2
  install -m 0444 "$source" "$destination"
  [[ $(entry_links "$destination") == 1 ]] || fail "native snapshot must not be a hard link"
}

tree_ledger() {
  local root=$1
  local destination=$2
  (
    cd "$root"
    printf 'path\tsha256\tmode\tsize\n'
    find -P . -type f ! -name tree.tsv -print0 | LC_ALL=C sort -z \
      | while IFS= read -r -d '' path; do
          relative=${path#./}
          printf '%s\t%s\t%04d\t%s\n' \
            "$relative" "$(sha256_file "$path")" "$(entry_mode "$path")" "$(entry_size "$path")"
        done
  ) >"$destination"
}

for run in one two; do
  clone="$work/clone-$run"
  gradle_cache="$work/gradle-cache-$run"
  cargo_home="$work/cargo-home-$run"
  cargo_target="$work/cargo-target-$run"
  run_bundle="$bundle/runs/$run"
  mkdir -p "$run_bundle/logs" "$run_bundle/versions" "$run_bundle/junit" \
    "$run_bundle/native"

  work_paths=("$clone" "$gradle_cache" "$cargo_home" "$cargo_target" "$output")
  if ((fixture_mode)) && [[ "${BEAN_NATIVE_PROOF_FIXTURE_COLLIDE_CACHES-0}" == 1 ]] \
    && [[ "$run" == two ]]; then
    gradle_cache="$work/gradle-cache-one"
    work_paths=("$clone" "$gradle_cache" "$cargo_home" "$cargo_target" "$output")
    fail "proof work paths must be pairwise disjoint"
  fi
  for ((left = 0; left < ${#work_paths[@]}; left++)); do
    for ((right = left + 1; right < ${#work_paths[@]}; right++)); do
      if path_contains "${work_paths[$left]}" "${work_paths[$right]}" \
        || path_contains "${work_paths[$right]}" "${work_paths[$left]}"; then
        fail "proof work paths must be pairwise disjoint"
      fi
    done
  done
  for absent in "$clone" "$gradle_cache" "$cargo_home" "$cargo_target"; do
    [[ ! -e "$absent" && ! -L "$absent" ]] \
      || fail "proof work path was not initially absent: $absent"
  done

  bound_git clone --quiet --no-local --no-hardlinks --no-checkout "$repository" "$clone"
  bound_git -C "$clone" checkout --quiet --detach "$source_sha"
  assert_clean_exact_repository "$clone" "fresh source clone $run"
  if ((fixture_mode)) && [[ "${BEAN_NATIVE_PROOF_FIXTURE_ADD_ALTERNATE-0}" == 1 ]] \
    && [[ "$run" == one ]]; then
    git_dir=$(bound_git -C "$clone" rev-parse --absolute-git-dir)
    printf '%s\n' "$repository/.git/objects" >"$git_dir/objects/info/alternates"
  fi
  assert_no_alternates "$clone"
  assert_distinct_git_common_directories \
    "$ROOT" "$clone" "tool root and fresh source clone share Git common object store"
  assert_distinct_git_common_directories \
    "$repository" "$clone" "source repository and fresh source clone share Git common object store"

  if [[ "$run" == one ]]; then
    if ((fixture_mode)) \
      && [[ "${BEAN_NATIVE_PROOF_FIXTURE_HARDLINK_TOOL_CLONE-0}" == 1 ]]; then
      rm "$clone/settings.gradle.kts"
      ln "$ROOT/settings.gradle.kts" "$clone/settings.gradle.kts"
    fi
    assert_no_shared_regular_inodes \
      "$ROOT" "$clone" \
      "tool root and fresh source clone share regular-file inodes" "$work/private"
    assert_no_shared_regular_inodes \
      "$repository" "$clone" \
      "fresh source clone shares regular-file inodes with candidate repository" "$work/private"
  else
    if ((fixture_mode)) && [[ "${BEAN_NATIVE_PROOF_FIXTURE_HARDLINK_CLONES-0}" == 1 ]]; then
      rm "$clone/settings.gradle.kts"
      ln "$work/clone-one/settings.gradle.kts" "$clone/settings.gradle.kts"
    fi
    assert_no_shared_regular_inodes \
      "$work/clone-one" "$clone" \
      "fresh source clones share regular-file inodes" "$work/private"
    assert_no_shared_regular_inodes \
      "$ROOT" "$clone" \
      "tool root and fresh source clone share regular-file inodes" "$work/private"
    assert_no_shared_regular_inodes \
      "$repository" "$clone" \
      "fresh source clone shares regular-file inodes with candidate repository" "$work/private"
    assert_distinct_git_common_directories \
      "$work/clone-one" "$clone" "fresh source clones share Git common object store"
  fi
  assert_child_git_shim

  checkout_ledger="$run_bundle/source-checkout.tsv"
  assert_checkout_matches_commit "$clone" "$checkout_ledger" "fresh-source-clone-$run"

  snapshot_native "$libsodium_source" "$run_bundle/native/libsodium.$extension"
  snapshot_native "$blst_source" "$run_bundle/native/libblst.$extension"
  snapshot_native "$secp_source" "$run_bundle/native/libsecp256k1.$extension"
  assert_native_unchanged libsodium "$libsodium_source" "$libsodium_original"
  assert_native_unchanged blst "$blst_source" "$blst_original"
  assert_native_unchanged libsecp256k1 "$secp_source" "$secp_original"
  libsodium_snapshot="$run_bundle/native/libsodium.$extension"
  blst_snapshot="$run_bundle/native/libblst.$extension"
  secp_snapshot="$run_bundle/native/libsecp256k1.$extension"

  mkdir "$gradle_cache"
  GRADLE_USER_HOME="$gradle_cache" run_logged \
    "$run_bundle/versions/gradle.log" "$run" gradle-version GRADLE_VERSION_OK \
    "$gradle" "${gradle_args[@]}" --version
  grep -Fxq 'Gradle 9.4.1' "$run_bundle/versions/gradle.log" \
    || fail "Gradle executable is not exact version 9.4.1"
  run_logged "$run_bundle/versions/java.log" "$run" java-version JAVA_VERSION_OK \
    "$java" -version
  grep -Eq 'version "?25([.]|")' "$run_bundle/versions/java.log" \
    || fail "Java executable is not JDK 25"
  run_logged "$run_bundle/versions/cargo.log" "$run" cargo-version CARGO_VERSION_OK \
    "$cargo" --version
  run_logged "$run_bundle/versions/rustc.log" "$run" rustc-version RUSTC_VERSION_OK \
    "$rustc" --version
  run_logged "$run_bundle/versions/git.log" "$run" git-version GIT_VERSION_OK \
    "$git_tool" --version
  run_logged "$run_bundle/versions/perl.log" "$run" perl-version PERL_VERSION_OK \
    "$perl_tool" -V:version
  run_logged "$run_bundle/versions/child-git.log" "$run" \
    child-git-version CHILD_GIT_VERSION_OK "$child_git_shim" --version

  (
    cd "$clone"
    assert_no_cargo_configuration "$clone"
    BEAN_NATIVE_PROOF_PLATFORM_EXT="$extension" \
      CARGO_HOME="$cargo_home" \
      CARGO_TARGET_DIR="$cargo_target" \
      RUSTC="$rustc" \
      RUSTFLAGS="--remap-path-prefix=$clone=/source --remap-path-prefix=$cargo_home=/cargo-home --remap-path-prefix=$cargo_target=/target" \
      run_logged "$run_bundle/logs/cargo-build.log" "$run" cargo-build CARGO_BUILD_OK \
        "$cargo" build --release --locked \
          --manifest-path crypto-ffi-sodium/native/ed25519-batch/Cargo.toml
  )
  assert_child_git_shim
  batch_built="$cargo_target/release/libed25519batch.$extension"
  [[ -f "$batch_built" && ! -L "$batch_built" ]] \
    || fail "Cargo did not build the expected ed25519 batch cdylib"
  snapshot_native "$batch_built" "$run_bundle/native/libed25519batch.$extension"
  mkdir -p "$clone/crypto-ffi-sodium/native/ed25519-batch/target/release"
  install -m 0444 "$batch_built" \
    "$clone/crypto-ffi-sodium/native/ed25519-batch/target/release/libed25519batch.$extension"

  (
    cd "$clone"
    GRADLE_USER_HOME="$gradle_cache" run_logged \
      "$run_bundle/logs/crypto.log" "$run" crypto-tests CRYPTO_TESTS_OK \
      "$gradle" "${gradle_args[@]}" \
        "-Dcardano.bean.libsodium.path=$libsodium_snapshot" \
        "-Dcardano.bean.libblst.path=$blst_snapshot" \
        "-Dcardano.bean.libed25519batch.path=$run_bundle/native/libed25519batch.$extension" \
        :crypto-ffi-sodium:test \
        --tests com.zw3rk.bean.crypto.sodium.SodiumEd25519Test \
        --tests com.zw3rk.bean.crypto.Bls12381KeygenTest \
        --tests com.zw3rk.bean.crypto.sodium.Ed25519BatchNativeTest
    GRADLE_USER_HOME="$gradle_cache" run_logged \
      "$run_bundle/logs/diffusion.log" "$run" diffusion-test DIFFUSION_TEST_OK \
      "$gradle" "${gradle_args[@]}" \
        :node-app:test \
        --tests com.zw3rk.bean.node.ProcessMemoryTest.residentIsPlausibleOnDarwinOrLinux
    GRADLE_USER_HOME="$gradle_cache" run_logged \
      "$run_bundle/logs/storage.log" "$run" storage-test STORAGE_TEST_OK \
      "$gradle" "${gradle_args[@]}" \
        :storage:test \
        --tests com.zw3rk.bean.storage.RawUtxoStoreTest.reopenPersisted
    GRADLE_USER_HOME="$gradle_cache" run_logged \
      "$run_bundle/logs/node-classes.log" "$run" node-classes NODE_CLASSES_OK \
      "$gradle" "${gradle_args[@]}" :node-app:installDist
    run_logged "$run_bundle/logs/node-smoke.log" "$run" node-smoke NODE_SMOKE_OK \
      "$java" --enable-native-access=ALL-UNNAMED \
        "-Dcardano.bean.libsodium.path=$libsodium_snapshot" \
        "-Dcardano.bean.libblst.path=$blst_snapshot" \
        "-Dcardano.bean.libsecp256k1.path=$secp_snapshot" \
        -cp 'node-app/build/install/node-app/lib/*' \
        com.zw3rk.bean.node.NodeDistributionNativeSmokeMain
  )
  assert_child_git_shim

  copy_junit \
    "$clone/crypto-ffi-sodium/build/test-results/test/TEST-com.zw3rk.bean.crypto.sodium.SodiumEd25519Test.xml" \
    "$run_bundle/junit/TEST-com.zw3rk.bean.crypto.sodium.SodiumEd25519Test.xml"
  copy_junit \
    "$clone/crypto-ffi-sodium/build/test-results/test/TEST-com.zw3rk.bean.crypto.Bls12381KeygenTest.xml" \
    "$run_bundle/junit/TEST-com.zw3rk.bean.crypto.Bls12381KeygenTest.xml"
  copy_junit \
    "$clone/crypto-ffi-sodium/build/test-results/test/TEST-com.zw3rk.bean.crypto.sodium.Ed25519BatchNativeTest.xml" \
    "$run_bundle/junit/TEST-com.zw3rk.bean.crypto.sodium.Ed25519BatchNativeTest.xml"
  copy_junit \
    "$clone/node-app/build/test-results/test/TEST-com.zw3rk.bean.node.ProcessMemoryTest.xml" \
    "$run_bundle/junit/TEST-com.zw3rk.bean.node.ProcessMemoryTest.xml"
  copy_junit \
    "$clone/storage/build/test-results/test/TEST-com.zw3rk.bean.storage.RawUtxoStoreTest.xml" \
    "$run_bundle/junit/TEST-com.zw3rk.bean.storage.RawUtxoStoreTest.xml"

  {
    printf 'component\tjava_home\tjava_executable\n'
    printf 'gradle-daemon\t%s\t%s\n' "$java_home" "$java"
    printf 'crypto-test-worker\t%s\t%s\n' "$java_home" "$java"
    printf 'diffusion-test-worker\t%s\t%s\n' "$java_home" "$java"
    printf 'storage-test-worker\t%s\t%s\n' "$java_home" "$java"
    printf 'node-smoke\t%s\t%s\n' "$java_home" "$java"
  } >"$run_bundle/java-runtime.tsv"
  for gradle_log in crypto diffusion storage node-classes; do
    grep -Fxq "NATIVE_PROOF_GRADLE_DAEMON_JAVA_HOME=$java_home" \
      "$run_bundle/logs/$gradle_log.log" \
      || fail "$gradle_log omitted exact Gradle daemon Java-home evidence"
    grep -Fxq "NATIVE_PROOF_GRADLE_DAEMON_JAVA_EXECUTABLE=$java" \
      "$run_bundle/logs/$gradle_log.log" \
      || fail "$gradle_log omitted exact Gradle daemon Java-executable evidence"
  done
  for worker_log in crypto diffusion storage; do
    grep -Fxq "NATIVE_PROOF_TEST_WORKER_JAVA_EXECUTABLE=$java" \
      "$run_bundle/logs/$worker_log.log" \
      || fail "$worker_log omitted exact test-worker Java evidence"
  done

  {
    printf 'library\tsource_path\tsource_mode\tsource_identity\tsource_size\tsource_sha256\tsnapshot_sha256\n'
    for native_name in libsodium blst libsecp256k1; do
      case "$native_name" in
        libsodium) source=$libsodium_source; snapshot=$libsodium_snapshot ;;
        blst) source=$blst_source; snapshot=$blst_snapshot ;;
        libsecp256k1) source=$secp_source; snapshot=$secp_snapshot ;;
      esac
      printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
        "$native_name" "$source" "$(entry_mode "$source")" "$(entry_identity "$source")" \
        "$(entry_size "$source")" "$(sha256_file "$source")" "$(sha256_file "$snapshot")"
    done
    printf 'ed25519batch\tcargo-build\t-\t-\t%s\t%s\t%s\n' \
      "$(entry_size "$batch_built")" "$(sha256_file "$batch_built")" \
      "$(sha256_file "$run_bundle/native/libed25519batch.$extension")"
  } >"$run_bundle/native-libraries.tsv"

  {
    printf 'format=bean-local-split-native-run-v1\n'
    printf 'run=%s\n' "$run"
    printf 'source_sha=%s\n' "$source_sha"
    printf 'source_tree=%s\n' "$source_tree"
    printf 'platform=%s\n' "$platform"
    printf 'rows=NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE\n'
    printf 'crypto=PASS\n'
    printf 'diffusion=PASS\n'
    printf 'storage=PASS\n'
    printf 'node_native_smoke=PASS\n'
    printf 'libsodium_sha256=%s\n' "$(sha256_file "$libsodium_snapshot")"
    printf 'blst_sha256=%s\n' "$(sha256_file "$blst_snapshot")"
    printf 'ed25519batch_sha256=%s\n' \
      "$(sha256_file "$run_bundle/native/libed25519batch.$extension")"
    printf 'libsecp256k1_sha256=%s\n' "$(sha256_file "$secp_snapshot")"
    printf 'secp_authority=LOADABILITY_ONLY_PRODUCTION_CRYPTO_REMAINS_BOUNCYCASTLE\n'
  } >"$run_bundle/result.properties"

  find -P "$run_bundle" -type f -exec chmod 0444 {} +
  tree_ledger "$run_bundle" "$run_bundle/tree.tsv"
  chmod 0444 "$run_bundle/tree.tsv"
  assert_clean_exact_repository "$clone" "completed source clone $run"
  completed_checkout_ledger="$work/private/completed-source-checkout-$run.tsv"
  assert_checkout_matches_commit \
    "$clone" "$completed_checkout_ledger" "completed-source-clone-$run"
  cmp -s "$checkout_ledger" "$completed_checkout_ledger" \
    || fail "fresh source clone tracked bytes changed during run $run"
  rm -f "$completed_checkout_ledger"
  if ((fixture_mode)) && [[ "${BEAN_NATIVE_PROOF_FIXTURE_ADD_LATE_ALTERNATE-0}" == 1 ]] \
    && [[ "$run" == two ]]; then
    git_dir=$(bound_git -C "$clone" rev-parse --absolute-git-dir)
    printf '%s\n' "$repository/.git/objects" >"$git_dir/objects/info/alternates"
  fi
  assert_no_alternates "$clone" "fresh source clone retained Git alternates after execution"
done

assert_authority_checkout_unchanged "$ROOT" "tool root" "$root_authority_ledger"
assert_authority_checkout_unchanged \
  "$repository" "source repository" "$source_authority_ledger"
proof_roots=("$ROOT" "$repository" "$work/clone-one" "$work/clone-two")
proof_labels=("tool root" "source repository" "fresh source clone one" "fresh source clone two")
for ((left = 0; left < ${#proof_roots[@]}; left++)); do
  assert_no_alternates "${proof_roots[$left]}" "${proof_labels[$left]}"
  assert_clean_exact_repository "${proof_roots[$left]}" "${proof_labels[$left]} after execution"
  for ((right = left + 1; right < ${#proof_roots[@]}; right++)); do
    assert_distinct_git_common_directories \
      "${proof_roots[$left]}" "${proof_roots[$right]}" \
      "${proof_labels[$left]} and ${proof_labels[$right]} share Git common object store"
    assert_no_shared_regular_inodes \
      "${proof_roots[$left]}" "${proof_roots[$right]}" \
      "${proof_labels[$left]} and ${proof_labels[$right]} share regular-file inodes" \
      "$work/private"
  done
done
assert_child_git_shim

one_normalized="$work/private/result-one.normalized"
two_normalized="$work/private/result-two.normalized"
grep -v '^run=' "$bundle/runs/one/result.properties" >"$one_normalized"
grep -v '^run=' "$bundle/runs/two/result.properties" >"$two_normalized"
cmp -s "$one_normalized" "$two_normalized" \
  || fail "two native proof runs produced different semantic results"

if ((fixture_mode)) && [[ "${BEAN_NATIVE_PROOF_FIXTURE_MUTATE_NATIVE-0}" == 1 ]]; then
  chmod u+w "$libsodium_source"
  printf 'coherent replacement\n' >>"$libsodium_source"
fi
if ((fixture_mode)) && [[ "${BEAN_NATIVE_PROOF_FIXTURE_MUTATE_TOOL-0}" == 1 ]]; then
  replacement="$work/private/gradle-replacement"
  cp "$gradle" "$replacement"
  chmod u+w "$replacement"
  printf '\n' >>"$replacement"
  chmod 0555 "$replacement"
  chmod u+w "$gradle"
  chmod u+w "${gradle%/*}"
  mv "$replacement" "$gradle"
  chmod u-w "${gradle%/*}"
fi

assert_native_unchanged libsodium "$libsodium_source" "$libsodium_original"
assert_native_unchanged blst "$blst_source" "$blst_original"
assert_native_unchanged libsecp256k1 "$secp_source" "$secp_original"
assert_all_runtime_tools_unchanged
assert_system_tools_unchanged
assert_clean_exact_repository "$ROOT" "tool root after execution"
assert_clean_exact_repository "$repository" "source repository after execution"

{
  printf 'tool\tpath\tmode\tidentity\tsha256\tversion_log_one_sha256\tversion_log_two_sha256\n'
  for ((tool_index = 0; tool_index < ${#tool_names[@]}; tool_index++)); do
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
      "${tool_names[$tool_index]}" "${tool_paths[$tool_index]}" \
      "$(entry_mode "${tool_paths[$tool_index]}")" \
      "$(entry_identity "${tool_paths[$tool_index]}")" \
      "$(sha256_file "${tool_paths[$tool_index]}")" \
      "$(sha256_file "$bundle/runs/one/versions/${tool_names[$tool_index]}.log")" \
      "$(sha256_file "$bundle/runs/two/versions/${tool_names[$tool_index]}.log")"
  done
} >"$bundle/tools.tsv"

{
  printf 'format=bean-local-split-native-execution-environment-v1\n'
  printf 'java_home=%s\n' "$java_home"
  printf 'java_executable=%s\n' "$java"
  printf 'git_executable=%s\n' "$git_tool"
  printf 'git_sha256=%s\n' "$(sha256_file "$git_tool")"
  printf 'perl_executable=%s\n' "$perl_tool"
  printf 'perl_sha256=%s\n' "$(sha256_file "$perl_tool")"
  printf 'child_git=SEALED_PRIVATE_SYMLINK_TO_EXPLICIT_GIT\n'
  printf 'path=BOUND_CHILD_GIT_SHIM_PREPENDED_TO_FIXED_ROOT_OWNED_SYSTEM_PATH\n'
  printf 'system_path=FIXED_ROOT_OWNED_USR_BIN_AND_BIN_ONLY\n'
  printf 'git_environment=ALL_AMBIENT_GIT_VARIABLES_REJECTED_CONFIG_AND_REPOSITORY_STATE_BOUND\n'
  printf 'perl_environment=EXPLICIT_IMMUTABLE_PERL_ALL_AMBIENT_PERL_VARIABLES_REJECTED\n'
  printf 'java_environment=JAVA_HOME_AND_JDK25_BOUND_ALL_JVM_LAUNCHER_INJECTION_UNSET\n'
  printf 'rust_environment=PRIVATE_CARGO_HOME_AND_TARGET_EXPLICIT_RUSTC_WRAPPERS_UNSET\n'
} >"$bundle/execution-environment.properties"

manifest="$bundle/manifest.tsv"
{
  printf 'format=bean-local-split-native-proof-v1\n'
  printf 'source_sha=%s\n' "$source_sha"
  printf 'source_tree=%s\n' "$source_tree"
  printf 'version=0.1.0-cut.%s\n' "${source_sha:0:12}"
  printf 'platform=%s\n' "$platform"
  printf 'rows=NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE\n'
  printf 'scope=CURRENT-PLATFORM-NATIVE-RUNTIME-ONLY\n'
  printf 'authority=ADR-0041-LOCAL-ONLY-NOT-REMOTE-NOT-DEPLOYMENT-NOT-D08\n'
  printf 'path\tsha256\n'
  (
    cd "$bundle"
    find -P . -type f ! -name manifest.tsv -print0 | LC_ALL=C sort -z \
      | while IFS= read -r -d '' path; do
          printf '%s\t%s\n' "${path#./}" "$(sha256_file "$path")"
        done
  )
} >"$manifest"

find -P "$bundle" -type f -exec chmod 0444 {} +
find -P "$bundle" -type d -exec chmod 0555 {} +

verifier_args=(
  --repository "$repository"
  --bundle "$bundle"
  --gradle "$gradle"
  --java "$java"
  --cargo "$cargo"
  --rustc "$rustc"
  --git "$git_tool"
  --perl "$perl_tool"
)
if ((fixture_mode)); then
  verifier_args=(--allow-fixture "${verifier_args[@]}")
fi
assert_bound_verifier
maybe_swap_verifier_after_check
run_bound_verifier \
  --tool-root "$ROOT" "${verifier_args[@]}" >/dev/null
verified_bundle_identity=$(entry_identity "$bundle")

assert_all_runtime_tools_unchanged
assert_system_tools_unchanged
assert_native_unchanged libsodium "$libsodium_source" "$libsodium_original"
assert_native_unchanged blst "$blst_source" "$blst_original"
assert_native_unchanged libsecp256k1 "$secp_source" "$secp_original"
assert_clean_exact_repository "$ROOT" "tool root before publication"
assert_clean_exact_repository "$repository" "source repository before publication"
assert_authority_checkout_unchanged "$ROOT" "tool root" "$root_authority_ledger"
assert_authority_checkout_unchanged \
  "$repository" "source repository" "$source_authority_ledger"
assert_no_alternates "$ROOT" "tool root"
assert_no_alternates "$repository" "source repository"
assert_child_git_shim

if ((fixture_mode)) \
  && [[ "${BEAN_NATIVE_PROOF_FIXTURE_COLLIDE_OUTPUT_BEFORE_PUBLICATION-0}" == 1 ]]; then
  printf 'preserve this output collision\n' >"$output"
fi
atomic_publish_directory_no_replace \
  "$bundle" "$output" "$verified_bundle_identity" "$parent" "$parent_identity"
chmod 0555 "$output"
exec 8<"$output"
[[ "$(descriptor_identity 8)" == "$verified_bundle_identity" \
  && "$(entry_identity "$output")" == "$verified_bundle_identity" ]] \
  || fail "published output descriptor identity mismatch"
transient_output_substitution=0
[[ "${BEAN_NATIVE_PROOF_FIXTURE_REPLACE_OUTPUT_DURING_FINAL_VERIFICATION-0}" != 1 \
  || "${BEAN_NATIVE_PROOF_FIXTURE_TRANSIENT_OUTPUT_SUBSTITUTION-0}" != 1 ]] \
  || fail "output replacement fixture hooks are mutually exclusive"
if ((fixture_mode)) \
  && [[ "${BEAN_NATIVE_PROOF_FIXTURE_REPLACE_OUTPUT_DURING_FINAL_VERIFICATION-0}" == 1 ]]; then
  mv "$output" "$output.pre-verification-original"
  cp -R "$output.pre-verification-original" "$output"
  find -P "$output" -type f -exec chmod 0444 {} +
  find -P "$output" -type d -exec chmod 0555 {} +
elif ((fixture_mode)) \
  && [[ "${BEAN_NATIVE_PROOF_FIXTURE_TRANSIENT_OUTPUT_SUBSTITUTION-0}" == 1 ]]; then
  transient_output_substitution=1
  mv "$output" "$output.transient-held-original"
  cp -R "$output.transient-held-original" "$output"
  find -P "$output" -type f -exec chmod 0444 {} +
  find -P "$output" -type d -exec chmod 0555 {} +
fi
assert_bound_verifier
held_verifier_status=0
run_bound_verifier_in_directory \
  "$verified_bundle_identity" \
  --tool-root "$ROOT" "${verifier_args[@]/$bundle/.}" \
  --bound-bundle-identity "$verified_bundle_identity" >/dev/null \
  || held_verifier_status=$?
output_path_changed=0
[[ -d "$output" && ! -L "$output" \
  && "$(entry_identity "$output" 2>/dev/null || true)" == \
    "$verified_bundle_identity" ]] \
  || output_path_changed=1
if ((transient_output_substitution)); then
  mv "$output" "$output.transient-verification-replacement"
  mv "$output.transient-held-original" "$output"
fi
if ((held_verifier_status != 0)); then
  exec 8<&-
  preserve_work=1
  fail "held-directory final verifier failed"
fi
if ((transient_output_substitution && output_path_changed)); then
  exec 8<&-
  preserve_work=1
  fail "published output pathname changed during held-directory verification"
fi
if [[ ! -d "$output" || -L "$output" \
  || "$(descriptor_identity 8)" != "$verified_bundle_identity" \
  || "$(entry_identity "$output" 2>/dev/null || true)" != \
    "$verified_bundle_identity" ]]; then
  exec 8<&-
  preserve_work=1
  fail "published output identity changed during descriptor-bound verification"
fi
exec 8<&-
assert_all_runtime_tools_unchanged
assert_system_tools_unchanged
assert_native_unchanged libsodium "$libsodium_source" "$libsodium_original"
assert_native_unchanged blst "$blst_source" "$blst_original"
assert_native_unchanged libsecp256k1 "$secp_source" "$secp_original"
assert_child_git_shim
if ((fixture_mode)) && [[ "${BEAN_NATIVE_PROOF_FIXTURE_REPLACE_WORK_ROOT-0}" == 1 ]]; then
  replacement_original="$work.replaced-original"
  mv "$work" "$replacement_original"
  mkdir "$work"
  printf 'preserve this replacement\n' >"$work/replacement-sentinel"
fi
printf 'PASS: immutable two-run local native proof: %s\n' "$output"
