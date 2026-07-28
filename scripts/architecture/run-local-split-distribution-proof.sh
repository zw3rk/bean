#!/usr/bin/env bash
# Produce local-only node/application distribution evidence for the ADR-0041 split.
set -euo pipefail
LC_ALL=C
LANG=C
export LC_ALL LANG
unset PERL5OPT PERL5LIB PERLLIB PERL_LOCAL_LIB_ROOT PERL_MB_OPT PERL_MM_OPT \
  2>/dev/null || true

script_directory=${BASH_SOURCE[0]%/*}
[[ "$script_directory" != "${BASH_SOURCE[0]}" ]] || script_directory=.
ROOT=$(cd "$script_directory/../.." && pwd -P)
fixture_mode=0
repository=
source_sha=
artifact_repository=
artifact_tuple=
zw3rk_owner_proof_bundle=
bitgongjakso_owner_proof_bundle=
kalxas_owner_proof_bundle=
git_executable=
bash_executable=
gradle=
system_tools=
output=

usage() {
  cat <<'USAGE'
Usage: run-local-split-distribution-proof.sh [--fixture-mode] \
  --repository CLEAN_GIT_TOP --source-sha FULL_COMMIT \
  --artifact-repository VERIFIED_LOCAL_MAVEN_REPOSITORY \
  --artifact-tuple IMMUTABLE_ARTIFACT_TUPLE \
  --zw3rk-owner-proof-bundle IMMUTABLE_DIRECTORY \
  --bitgongjakso-owner-proof-bundle IMMUTABLE_DIRECTORY \
  --kalxas-owner-proof-bundle IMMUTABLE_DIRECTORY \
  --git ABSOLUTE_GIT_EXECUTABLE --bash ABSOLUTE_BASH_EXECUTABLE \
  --gradle ABSOLUTE_GRADLE_EXECUTABLE \
  --system-tools IMMUTABLE_COMMAND_PATH_TSV \
  --output ABSENT_ABSOLUTE_DIRECTORY

Production mode performs two fresh no-local source-clone builds of the node distribution,
verifies and extracts both, requires byte identity, runs native/closure/Bitgong wire checks,
and builds every application installDist in all three materialized owner roots. It performs
no deploy, remote creation/push, credential transfer, or live-network action.
USAGE
}

fail() {
  printf 'run-local-split-distribution-proof: %s\n' "$*" >&2
  exit 1
}

while (($#)); do
  case "$1" in
    --fixture-mode) fixture_mode=1 ;;
    --repository) shift; repository=${1-} ;;
    --source-sha) shift; source_sha=${1-} ;;
    --artifact-repository) shift; artifact_repository=${1-} ;;
    --artifact-tuple) shift; artifact_tuple=${1-} ;;
    --zw3rk-owner-proof-bundle) shift; zw3rk_owner_proof_bundle=${1-} ;;
    --bitgongjakso-owner-proof-bundle)
      shift
      bitgongjakso_owner_proof_bundle=${1-}
      ;;
    --kalxas-owner-proof-bundle) shift; kalxas_owner_proof_bundle=${1-} ;;
    --git) shift; git_executable=${1-} ;;
    --bash) shift; bash_executable=${1-} ;;
    --gradle) shift; gradle=${1-} ;;
    --system-tools) shift; system_tools=${1-} ;;
    --output) shift; output=${1-} ;;
    -h|--help) usage; exit 0 ;;
    *) fail "unknown option: $1" ;;
  esac
  shift
done

[[ "$source_sha" =~ ^[0-9a-f]{40}$ ]] \
  || fail "--source-sha must be one lowercase 40-hex commit"
for required in repository artifact_repository artifact_tuple \
  zw3rk_owner_proof_bundle bitgongjakso_owner_proof_bundle \
  kalxas_owner_proof_bundle git_executable bash_executable gradle \
  system_tools output; do
  [[ -n "${!required}" ]] || fail "--${required//_/-} is required"
done

production_ancestry_required=1
ownership_descendant_required=1
ownership_forbidden_uid=
ownership_forbidden_path=
ownership_forbidden_label=
if ((fixture_mode == 1)); then
  production_ancestry_required=0
  ownership_descendant_required=0
  if [[ -n "${BEAN_DIST_PROOF_TEST_FORBIDDEN_UID:-}" ]]; then
    [[ "$BEAN_DIST_PROOF_TEST_FORBIDDEN_UID" =~ ^[0-9]+$ ]] \
      || fail "fixture-only forbidden UID must be numeric"
    ownership_descendant_required=1
    ownership_forbidden_uid=$BEAN_DIST_PROOF_TEST_FORBIDDEN_UID
  fi
  if [[ -n "${BEAN_DIST_PROOF_TEST_FORBIDDEN_PATH:-}" \
    || -n "${BEAN_DIST_PROOF_TEST_FORBIDDEN_LABEL:-}" ]]; then
    [[ -n "${BEAN_DIST_PROOF_TEST_FORBIDDEN_PATH:-}" ]] \
      || fail "fixture-only forbidden ownership path is required with its label"
    [[ -n "${BEAN_DIST_PROOF_TEST_FORBIDDEN_LABEL:-}" ]] \
      || fail "fixture-only forbidden ownership label is required with its path"
    ownership_forbidden_path=$BEAN_DIST_PROOF_TEST_FORBIDDEN_PATH
    ownership_forbidden_label=$BEAN_DIST_PROOF_TEST_FORBIDDEN_LABEL
    case "$ownership_forbidden_label" in
      "artifact repository"|"zw3rk owner proof bundle"|"Bitgong owner proof bundle"|\
      "Kalxas owner proof bundle"|"JAVA_HOME"|"libsodium directory"|\
      "blst directory"|"secp256k1 directory") ;;
      *) fail "fixture-only forbidden ownership label is not a production tree label" ;;
    esac
    ownership_forbidden_parent=${ownership_forbidden_path%/*}
    ownership_forbidden_name=${ownership_forbidden_path##*/}
    [[ -n "$ownership_forbidden_parent" ]] || ownership_forbidden_parent=/
    [[ "$ownership_forbidden_path" == /* \
      && -n "$ownership_forbidden_name" \
      && "$ownership_forbidden_name" != "." \
      && "$ownership_forbidden_name" != ".." \
      && -e "$ownership_forbidden_path" \
      && ! -L "$ownership_forbidden_path" ]] \
      || fail "fixture-only forbidden ownership path must be an existing absolute non-symlink"
    ownership_forbidden_parent=$(
      cd "$ownership_forbidden_parent" && pwd -P
    ) || fail "fixture-only forbidden ownership path parent cannot be resolved"
    [[ "$ownership_forbidden_path" == \
      "${ownership_forbidden_parent%/}/$ownership_forbidden_name" ]] \
      || fail "fixture-only forbidden ownership path must be canonical"
    ownership_descendant_required=1
  fi
elif [[ -n "${BEAN_DIST_PROOF_TEST_FORBIDDEN_UID:-}" ]]; then
  fail "fixture-only forbidden UID cannot be used in production mode"
elif [[ -n "${BEAN_DIST_PROOF_TEST_FORBIDDEN_PATH:-}" ]]; then
  fail "fixture-only forbidden ownership path cannot be used in production mode"
elif [[ -n "${BEAN_DIST_PROOF_TEST_FORBIDDEN_LABEL:-}" ]]; then
  fail "fixture-only forbidden ownership label cannot be used in production mode"
fi

declare -a system_tool_names=()
declare -a system_tool_targets=()

preflight_production_regular_authority() {
  local path=$1
  local label=$2
  ((fixture_mode == 0)) || return 0
  [[ "$path" == /* && -f "$path" && ! -L "$path" \
    && ! -w "$path" && ! -O "$path" ]] \
    || fail "production authority path has caller-mutable ancestry: $label"
  local current=${path%/*}
  while :; do
    [[ -d "$current" && ! -L "$current" \
      && ! -w "$current" && ! -O "$current" ]] \
      || fail "production authority path has caller-mutable ancestry: $label"
    [[ "$current" == / ]] && break
    current=${current%/*}
    [[ -n "$current" ]] || current=/
  done
}

system_tool_target() {
  local requested=$1
  local index
  for index in "${!system_tool_names[@]}"; do
    if [[ "${system_tool_names[$index]}" == "$requested" ]]; then
      printf '%s\n' "${system_tool_targets[$index]}"
      return
    fi
  done
  fail "system-tool manifest omits required command: $requested"
}

bootstrap_system_tool_authority() {
  preflight_production_regular_authority \
    "$system_tools" "system-tool manifest"
  [[ "$system_tools" == /* && -f "$system_tools" && ! -L "$system_tools" \
    && ! -w "$system_tools" ]] \
    || fail "--system-tools must be an immutable absolute regular file"
  local manifest_parent manifest_name manifest_physical
  manifest_parent=${system_tools%/*}
  manifest_name=${system_tools##*/}
  manifest_parent=$(cd "$manifest_parent" && pwd -P) \
    || fail "system-tool manifest parent is unreadable"
  manifest_physical="$manifest_parent/$manifest_name"
  [[ "$system_tools" == "$manifest_physical" ]] \
    || fail "system-tool manifest must be canonical"

  local line_number=0 command path parent name physical previous_command=
  while IFS=$'\t' read -r command path extra; do
    line_number=$((line_number + 1))
    if [[ "$line_number" == 1 ]]; then
      [[ "$command" == command && "$path" == path && -z "${extra:-}" ]] \
        || fail "system-tool manifest header mismatch"
      continue
    fi
    [[ -n "$command" && "$command" =~ ^[a-z0-9][a-z0-9._+-]*$ \
      && "$command" != git && "$command" != bash && "$command" != gradle \
      && -n "$path" && -z "${extra:-}" ]] \
      || fail "system-tool manifest row is malformed"
    [[ ! "$path" =~ [[:cntrl:]=] ]] \
      || fail "system-tool path contains a forbidden byte"
    [[ "$path" == /* && ( -f "$path" || -L "$path" ) && -x "$path" \
      && ! -w "$path" ]] \
      || fail "system-tool target must be an immutable absolute executable"
    parent=${path%/*}
    name=${path##*/}
    parent=$(cd "$parent" && pwd -P) \
      || fail "system-tool target parent is unreadable"
    physical="$parent/$name"
    [[ "$path" == "$physical" ]] || fail "system-tool target must be canonical"
    [[ ! -w "$parent" ]] \
      || fail "system-tool target parent must be immutable"
    [[ -z "$previous_command" || "$command" > "$previous_command" ]] \
      || fail "system-tool manifest commands must be strictly sorted"
    system_tool_names+=("$command")
    system_tool_targets+=("$path")
    previous_command=$command
  done <"$system_tools"
  ((line_number > 1)) || fail "system-tool manifest has no rows"
  local bootstrap_perl
  bootstrap_perl=$(system_tool_target perl)
  [[ ! -L "$bootstrap_perl" ]] \
    || fail "bootstrap Perl must not be a symlink"
  preflight_production_regular_authority "$bootstrap_perl" "bootstrap Perl"
  "$bootstrap_perl" -MCwd=abs_path -MFcntl=:mode -e '
    use strict;
    use warnings;
    use Cwd qw(abs_path);
    use Fcntl qw(S_ISDIR S_ISREG);
    my $production = shift;
    my $euid = $>;
    sub walk_immutable_ancestry {
      my ($path) = @_;
      while (1) {
        my @stat = lstat($path);
        exit 1 unless @stat && !-l _
          && (S_ISDIR($stat[2]) || S_ISREG($stat[2]));
        exit 1 if -w _ || ($production && $stat[4] == $euid);
        last if $path eq "/";
        $path =~ s{/[^/]+\z}{};
        $path = "/" unless length($path);
      }
    }
    for my $path (@ARGV) {
      my $resolved = abs_path($path);
      exit 1 unless defined($resolved) && -f $resolved && -x $resolved && !-w $resolved;
      if ($production) {
        (my $lexical_parent = $path) =~ s{/[^/]+\z}{};
        $lexical_parent = "/" unless length($lexical_parent);
        walk_immutable_ancestry($lexical_parent);
        walk_immutable_ancestry($resolved);
      }
    }
  ' "$((fixture_mode == 0))" "${system_tool_targets[@]}" \
    || fail "resolved system-tool target or parent is mutable or invalid"
  "$bootstrap_perl" -e '
    use strict;
    use warnings;
    my $path = shift;
    open my $fh, "<:raw", $path or die "cannot read system-tool manifest\n";
    local $/;
    my $bytes = <$fh>;
    exit((defined($bytes) && length($bytes) && substr($bytes, -1) eq "\n") ? 0 : 1);
  ' "$system_tools" || fail "system-tool manifest must end in exactly one newline"
  for command in \
    awk basename cat chmod cmp cp cut diff dirname find grep gzip head install \
    jar ln mkdir mktemp mv perl readlink rm sed sh shasum sort stat tail tar tr \
    uname wc xargs; do
    system_tool_target "$command" >/dev/null
  done

  local bootstrap_parent
  bootstrap_parent=$(cd "${TMPDIR:-/tmp}" && pwd -P) \
    || fail "system-tool bootstrap parent is unreadable"
  system_tool_path_directory=$(
    "$(system_tool_target mktemp)" -d \
      "$bootstrap_parent/bean-distribution-tools.XXXXXX"
  ) || fail "private system-tool PATH could not be reserved"
  system_tool_path_directory=$(cd "$system_tool_path_directory" && pwd -P)
  system_tool_path_parent=${system_tool_path_directory%/*}
  if "$(system_tool_target stat)" -c '%d:%i' "$system_tool_path_directory" \
      >/dev/null 2>&1; then
    system_tool_path_identity=$(
      "$(system_tool_target stat)" -c '%d:%i' "$system_tool_path_directory"
    )
    system_tool_path_parent_identity=$(
      "$(system_tool_target stat)" -c '%d:%i' "$system_tool_path_parent"
    )
  else
    system_tool_path_identity=$(
      "$(system_tool_target stat)" -f '%d:%i' "$system_tool_path_directory"
    )
    system_tool_path_parent_identity=$(
      "$(system_tool_target stat)" -f '%d:%i' "$system_tool_path_parent"
    )
  fi

  local quoted_target shim
  for index in "${!system_tool_names[@]}"; do
    command=${system_tool_names[$index]}
    path=${system_tool_targets[$index]}
    quoted_target=${path//\'/\'\"\'\"\'}
    shim="$system_tool_path_directory/$command"
    printf '#!%s\nexec '\''%s'\'' "$@"\n' \
      "$(system_tool_target sh)" "$quoted_target" >"$shim"
    "$(system_tool_target chmod)" 0555 "$shim"
  done
  system_tool_child_tmp="$system_tool_path_directory/private-tmp"
  "$(system_tool_target mkdir)" "$system_tool_child_tmp"
  "$(system_tool_target chmod)" 0700 "$system_tool_child_tmp"
  "$(system_tool_target chmod)" 0555 "$system_tool_path_directory"
  PATH="$system_tool_path_directory"
  TMPDIR="$system_tool_child_tmp"
  export PATH TMPDIR
  hash -r
  for index in "${!system_tool_names[@]}"; do
    [[ "$(command -v "${system_tool_names[$index]}")" == \
      "$system_tool_path_directory/${system_tool_names[$index]}" ]] \
      || fail "private system-tool PATH activation failed"
  done
}

cleanup_system_tool_path() {
  [[ -n "${system_tool_path_directory:-}" ]] || return 0
  local chmod_tool rm_tool stat_tool current_path_identity current_parent_identity
  chmod_tool=$(system_tool_target chmod)
  rm_tool=$(system_tool_target rm)
  stat_tool=$(system_tool_target stat)
  if "$stat_tool" -c '%d:%i' "$system_tool_path_parent" >/dev/null 2>&1; then
    current_parent_identity=$("$stat_tool" -c '%d:%i' "$system_tool_path_parent")
    current_path_identity=$(
      "$stat_tool" -c '%d:%i' "$system_tool_path_directory" 2>/dev/null || true
    )
  else
    current_parent_identity=$("$stat_tool" -f '%d:%i' "$system_tool_path_parent")
    current_path_identity=$(
      "$stat_tool" -f '%d:%i' "$system_tool_path_directory" 2>/dev/null || true
    )
  fi
  if [[ "$current_parent_identity" != "$system_tool_path_parent_identity" \
    || "$current_path_identity" != "$system_tool_path_identity" ]]; then
    printf '%s\n' \
      'run-local-split-distribution-proof: system-tool PATH identity changed; replacement retained' \
      >&2
    return 1
  fi
  if [[ -d "$system_tool_path_directory" && ! -L "$system_tool_path_directory" ]]; then
    "$chmod_tool" -R u+rwX "$system_tool_path_directory" 2>/dev/null || true
    "$rm_tool" -rf "$system_tool_path_directory"
  fi
}

bootstrap_system_tool_authority
trap 'status=$?; trap - EXIT; cleanup_system_tool_path; exit "$status"' EXIT

canonical_directory() {
  local path=$1
  local label=$2
  LC_ALL=C perl -e 'exit($ARGV[0] =~ /[\x00-\x1f\x7f=]/ ? 1 : 0)' "$path" \
    || fail "$label path contains a forbidden byte"
  [[ "$path" == /* && -d "$path" && ! -L "$path" ]] \
    || fail "$label must be an absolute existing non-symlink directory"
  local physical
  physical=$(cd "$path" && pwd -P)
  [[ "$physical" == "$path" ]] || fail "$label must be canonical"
  printf '%s\n' "$physical"
}

canonical_file() {
  local path=$1
  local label=$2
  LC_ALL=C perl -e 'exit($ARGV[0] =~ /[\x00-\x1f\x7f=]/ ? 1 : 0)' "$path" \
    || fail "$label path contains a forbidden byte"
  [[ "$path" == /* && -f "$path" && ! -L "$path" ]] \
    || fail "$label must be an absolute existing non-symlink regular file"
  local parent name physical
  parent=${path%/*}
  name=${path##*/}
  parent=$(canonical_directory "$parent" "$label parent")
  physical="$parent/$name"
  [[ "$path" == "$physical" ]] || fail "$label must be canonical"
  printf '%s\n' "$physical"
}

canonical_git_top() {
  local path=$1
  local label=$2
  path=$(canonical_directory "$path" "$label")
  local top
  top=$("$git_executable" -C "$path" rev-parse --show-toplevel 2>/dev/null) \
    || fail "$label is not a readable Git worktree"
  top=$(cd "$top" && pwd -P)
  [[ "$path" == "$top" ]] || fail "$label must name its true Git top-level"
  printf '%s\n' "$path"
}

canonical_git_common_directory() {
  local repository_root=$1
  local label=$2
  local common
  common=$("$git_executable" -C "$repository_root" rev-parse --git-common-dir 2>/dev/null) \
    || fail "$label Git common directory is unreadable"
  case "$common" in
    /*) ;;
    *) common="$repository_root/$common" ;;
  esac
  canonical_directory "$common" "$label Git common directory"
}

canonical_executable() {
  local path=$1
  local label=$2
  LC_ALL=C perl -e 'exit($ARGV[0] =~ /[\x00-\x1f\x7f=]/ ? 1 : 0)' "$path" \
    || fail "$label path contains a forbidden byte"
  [[ "$path" == /* && -f "$path" && -x "$path" && ! -L "$path" ]] \
    || fail "$label must be an absolute executable non-symlink regular file"
  local parent name physical
  parent=${path%/*}
  name=${path##*/}
  parent=$(canonical_directory "$parent" "$label parent")
  physical="$parent/$name"
  [[ "$path" == "$physical" ]] || fail "$label must be canonical"
  printf '%s\n' "$physical"
}

assert_production_immutable_ancestry() {
  local path=$1
  local label=$2
  ((fixture_mode == 0)) || return 0
  LC_ALL=C perl -MCwd=abs_path - "$path" "$label" <<'PERL' \
    || fail "production authority path has caller-mutable ancestry: $label"
use strict;
use warnings;
use Cwd qw(abs_path);
use Fcntl qw(S_ISDIR S_ISREG);
my ($input, $label) = @ARGV;
my $euid = $>;
sub walk_immutable_ancestry {
  my ($path) = @_;
  while (1) {
    my @stat = lstat($path);
    die "cannot inspect production authority ancestry for $label\n" unless @stat;
    die "production authority ancestry contains a symlink for $label\n" if -l _;
    die "production authority ancestry contains a special entry for $label\n"
      unless S_ISDIR($stat[2]) || S_ISREG($stat[2]);
    die "production authority ancestry is effectively writable for $label\n" if -w _;
    die "production authority ancestry is caller-owned for $label\n"
      if $stat[4] == $euid;
    last if $path eq "/";
    $path =~ s{/[^/]+\z}{};
    $path = "/" unless length $path;
  }
}
my $resolved = abs_path($input);
die "production authority cannot be resolved for $label\n" unless defined($resolved);
(my $lexical_parent = $input) =~ s{/[^/]+\z}{};
$lexical_parent = "/" unless length($lexical_parent);
walk_immutable_ancestry($lexical_parent);
walk_immutable_ancestry($resolved);
PERL
}

canonical_absent_directory() {
  local path=$1
  local label=$2
  LC_ALL=C perl -e 'exit($ARGV[0] =~ /[\x00-\x1f\x7f=]/ ? 1 : 0)' "$path" \
    || fail "$label path contains a forbidden byte"
  [[ "$path" == /* && ! -e "$path" && ! -L "$path" ]] \
    || fail "$label must be absent at an absolute path"
  local parent name physical
  parent=${path%/*}
  name=${path##*/}
  [[ -n "$name" && "$name" != "." && "$name" != ".." ]] \
    || fail "$label has an unsafe leaf"
  parent=$(canonical_directory "$parent" "$label parent")
  physical="$parent/$name"
  [[ "$path" == "$physical" ]] || fail "$label must be canonical"
  printf '%s\n' "$physical"
}

canonical_followed_file() {
  local path=$1
  local label=$2
  local resolved
  resolved=$(
    perl -MCwd=abs_path -e '
      my $path = abs_path(shift);
      defined($path) or exit 1;
      print $path;
    ' "$path"
  ) || fail "$label cannot be resolved"
  canonical_file "$resolved" "$label"
}

path_contains() {
  local parent=$1
  local child=$2
  [[ "$child" == "$parent" || "$child" == "$parent"/* ]]
}

assert_pairwise_disjoint_paths() {
  local label=$1
  shift
  local -a roots=("$@")
  local left right
  for ((left = 0; left < ${#roots[@]}; left++)); do
    for ((right = left + 1; right < ${#roots[@]}; right++)); do
      if path_contains "${roots[$left]}" "${roots[$right]}" \
        || path_contains "${roots[$right]}" "${roots[$left]}"; then
        fail "$label must be pairwise disjoint"
      fi
      if [[ -e "${roots[$left]}" && -e "${roots[$right]}" \
        && "$(path_identity "${roots[$left]}")" == \
          "$(path_identity "${roots[$right]}")" ]]; then
        fail "$label must have distinct filesystem identities"
      fi
    done
  done
}

path_identity() {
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

sha256_file() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sha256sum "$1" | awk '{print $1}'
  fi
}

assert_immutable_regular_file() {
  local path=$1
  local label=$2
  local mode
  [[ -f "$path" && ! -L "$path" ]] || fail "$label must be a regular file"
  mode=$(entry_mode "$path")
  (( (8#$mode & 8#222) == 0 )) || fail "$label must be immutable"
  [[ $(entry_links "$path") == 1 ]] || fail "$label must not be a hard link"
}

assert_immutable_executable_file() {
  local path=$1
  local label=$2
  assert_immutable_regular_file "$path" "$label"
  [[ -x "$path" ]] || fail "$label must be executable"
}

assert_immutable_safe_tree() {
  local root=$1
  local label=$2
  local mode
  while IFS= read -r -d '' path; do
    [[ ! -L "$path" ]] || fail "$label contains a symlink"
    if [[ -d "$path" ]]; then
      mode=$(entry_mode "$path")
      (( (8#$mode & 8#222) == 0 )) || fail "$label contains a mutable directory"
    elif [[ -f "$path" ]]; then
      mode=$(entry_mode "$path")
      (( (8#$mode & 8#222) == 0 )) || fail "$label contains a mutable file"
      [[ $(entry_links "$path") == 1 ]] || fail "$label contains a hard link"
    else
      fail "$label contains a symlink or special entry"
    fi
  done < <(find -P "$root" -print0)
}

assert_production_no_caller_owned_descendants() {
  local root=$1
  local label=$2
  ((ownership_descendant_required == 1)) || return 0
  LC_ALL=C perl -MCwd=abs_path -MFile::Find - \
    "$root" "$label" "$ownership_forbidden_uid" \
    "$ownership_forbidden_path" "$ownership_forbidden_label" <<'PERL' \
    || fail "production authority tree contains a caller-owned descendant: $label"
use strict;
use warnings;
use Cwd qw(abs_path);
use File::Find;
my ($root, $label, $injected_uid, $injected_path, $injected_label) = @ARGV;
my $forbidden_uid = length($injected_uid) ? $injected_uid : $>;
my $canonical_root = abs_path($root);
die "cannot resolve production authority tree for $label\n"
  unless defined($canonical_root);
my $scoped_injection = length($injected_path) && $label eq $injected_label;
if ($scoped_injection) {
  die "fixture-only forbidden ownership path is not a strict descendant for $label\n"
    unless $injected_path ne $canonical_root
      && index("$injected_path/", "$canonical_root/") == 0;
}
my $injection_seen = 0;
find(
  {
    no_chdir => 1,
    follow => 0,
    wanted => sub {
      my @stat = lstat($File::Find::name);
      die "cannot inspect production authority tree for $label\n" unless @stat;
      my $injected_match =
        $scoped_injection && $File::Find::name eq $injected_path;
      if ($injected_match) {
        $injection_seen = 1;
        die "fixture-injected caller-owned production authority descendant for $label: $injected_path\n";
      }
      die "caller-owned production authority descendant for $label\n"
        if $stat[4] == $forbidden_uid;
      if (-l _) {
        my $resolved = abs_path($File::Find::name);
        die "unsafe production authority symlink for $label\n"
          unless defined($resolved)
            && index("$resolved/", "$canonical_root/") == 0;
        my @target_stat = stat($resolved);
        die "unsafe production authority symlink target for $label\n"
          unless @target_stat && (-d _ || -f _);
        die "caller-owned production authority symlink target for $label\n"
          if $target_stat[4] == $forbidden_uid;
        die "effectively writable production authority symlink target for $label\n"
          if -w _;
        die "multiply linked production authority symlink target for $label\n"
          if -f _ && $target_stat[3] != 1;
      } elsif (-d _) {
        die "effectively writable production authority directory for $label\n"
          if -w _;
      } elsif (-f _) {
        die "effectively writable production authority file for $label\n"
          if -w _;
        die "multiply linked production authority file for $label\n"
          unless $stat[3] == 1;
      } else {
        die "special production authority descendant for $label\n";
      }
    },
  },
  $root,
);
die "fixture-only forbidden ownership path was not visited for $label\n"
  if $scoped_injection && !$injection_seen;
PERL
}

assert_clean_exact_repository() {
  local path=$1
  local label=$2
  assert_exact_repository_authority "$path" "$label" "$source_sha" >/dev/null
}

sanitize_git_environment() {
  unset -f git 2>/dev/null || true
  unset GIT_DIR GIT_WORK_TREE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY \
    GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_INDEX_FILE GIT_NAMESPACE \
    GIT_CEILING_DIRECTORIES GIT_DISCOVERY_ACROSS_FILESYSTEM \
    GIT_QUARANTINE_PATH GIT_OPTIONAL_LOCKS GIT_REPLACE_REF_BASE \
    GIT_SHALLOW_FILE GIT_CONFIG_PARAMETERS GIT_EXEC_PATH \
    GIT_SSH GIT_SSH_COMMAND GIT_ASKPASS SSH_ASKPASS || true
  export GIT_CONFIG_NOSYSTEM=1
  export GIT_CONFIG_GLOBAL=/dev/null
  export GIT_CONFIG_COUNT=0
}

git_internal_path() {
  local repository_root=$1
  local relative=$2
  local label=$3
  local path
  path=$("$git_executable" -C "$repository_root" rev-parse --git-path "$relative" 2>/dev/null) \
    || fail "$label is unreadable"
  case "$path" in
    /*) ;;
    *) path="$repository_root/$path" ;;
  esac
  printf '%s\n' "$path"
}

assert_no_fsmonitor_index_extension() {
  local index=$1
  local object_format=$2
  local label=$3
  LC_ALL=C perl - "$index" "$object_format" <<'PERL' \
    || fail "$label contains an fsmonitor index extension"
use strict;
use warnings;
my ($path, $object_format) = @ARGV;
open my $fh, "<:raw", $path or die "cannot read index\n";
local $/;
my $bytes = <$fh>;
close $fh or die "cannot close index\n";
die "truncated index\n" unless defined($bytes) && length($bytes) >= 12;
my ($signature, $version, $count) = unpack "a4NN", substr($bytes, 0, 12);
die "unsupported index\n"
  unless $signature eq "DIRC" && ($version == 2 || $version == 3);
my $hash_length = $object_format eq "sha1" ? 20
  : $object_format eq "sha256" ? 32
  : die "unsupported object format\n";
my $offset = 12;
for (1 .. $count) {
  my $minimum = 40 + $hash_length + 2;
  die "truncated index entry\n" if $offset + $minimum > length($bytes);
  my $flags = unpack "n", substr($bytes, $offset + 40 + $hash_length, 2);
  my $path_offset = $offset + $minimum;
  $path_offset += 2 if $version == 3 && ($flags & 0x4000);
  my $nul = index($bytes, "\0", $path_offset);
  die "unterminated index entry\n" if $nul < 0;
  my $entry_length = $nul - $offset + 1;
  $offset += ($entry_length + 7) & ~7;
}
my $payload_end = length($bytes) - $hash_length;
die "truncated index checksum\n" if $offset > $payload_end;
while ($offset < $payload_end) {
  die "truncated index extension\n" if $offset + 8 > $payload_end;
  my ($extension, $size) = unpack "a4N", substr($bytes, $offset, 8);
  die "fsmonitor index extension\n" if $extension eq "FSMN";
  $offset += 8 + $size;
  die "truncated index extension payload\n" if $offset > $payload_end;
}
die "misaligned index extensions\n" unless $offset == $payload_end;
PERL
}

write_git_metadata_authority() {
  local repository_root=$1
  local label=$2
  local destination=$3
  local git_dir common index role metadata_path
  git_dir=$(
    "$git_executable" --no-replace-objects -C "$repository_root" \
      rev-parse --git-dir
  ) || fail "$label Git directory is unreadable"
  case "$git_dir" in
    /*) ;;
    *) git_dir="$repository_root/$git_dir" ;;
  esac
  git_dir=$(canonical_directory "$git_dir" "$label Git directory")
  common=$(canonical_git_common_directory "$repository_root" "$label")
  index=$(git_internal_path "$repository_root" index "$label Git index")
  index=$(canonical_file "$index" "$label Git index")

  for metadata_path in "$common/config" "$git_dir/config.worktree"; do
    [[ -e "$metadata_path" || -L "$metadata_path" ]] || continue
    [[ -f "$metadata_path" && ! -L "$metadata_path" \
      && "$(entry_links "$metadata_path")" == 1 ]] \
      || fail "$label contains unsafe Git metadata storage"
    if LC_ALL=C perl -ne '
      exit 1 if /^\s*\[\s*include(?:If)?\b/i;
    ' "$metadata_path"; then
      :
    else
      fail "$label contains unsafe Git configuration"
    fi
  done
  if "$git_executable" --no-replace-objects -C "$repository_root" \
    config --includes --get-regexp \
      '^(include(if)?\..*|filter\..*|diff\..*\.command|merge\..*\.driver|core\.(hookspath|attributesfile|excludesfile|fsmonitor|fsmonitorhookversion)|extensions\.partialclone|remote\..*\.(promisor|partialclonefilter))$' \
      >/dev/null 2>&1; then
    fail "$label contains unsafe Git configuration"
  fi

  printf 'role\tpath\tidentity\tmode\tlinks\tsize\tsha256\n' >"$destination"
  for role in config config_worktree head index; do
    case "$role" in
      config) metadata_path="$common/config" ;;
      config_worktree) metadata_path="$git_dir/config.worktree" ;;
      head) metadata_path="$git_dir/HEAD" ;;
      index) metadata_path="$index" ;;
    esac
    [[ -e "$metadata_path" || -L "$metadata_path" ]] || continue
    [[ -f "$metadata_path" && ! -L "$metadata_path" \
      && "$(entry_links "$metadata_path")" == 1 ]] \
      || fail "$label contains unsafe Git metadata storage"
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
      "$role" "$metadata_path" "$(path_identity "$metadata_path")" \
      "$(entry_mode "$metadata_path")" "$(entry_links "$metadata_path")" \
      "$(entry_size "$metadata_path")" "$(sha256_file "$metadata_path")" \
      >>"$destination"
  done
}

write_git_object_storage_authority() {
  local repository_root=$1
  local label=$2
  local destination=$3
  local common objects
  common=$(canonical_git_common_directory "$repository_root" "$label")
  objects=$(canonical_directory "$common/objects" "$label Git object store")
  LC_ALL=C perl -MFile::Find - "$objects" "$destination" "$label" <<'PERL' \
    || fail "$label contains unsafe Git object storage"
use strict;
use warnings;
use File::Find;
my ($root, $destination, $label) = @ARGV;
my @row;
find(
  {
    no_chdir => 1,
    follow => 0,
    wanted => sub {
      my $path = $File::Find::name;
      my @stat = lstat($path);
      die "cannot inspect $label Git object storage\n" unless @stat;
      my $relative = $path eq $root ? "." : substr($path, length($root) + 1);
      die "unsafe Git object storage path\n"
        if $relative =~ /[\x00-\x1f\x7f\t]/;
      my $type;
      if (-l _) {
        die "symlinked Git object storage\n";
      } elsif (-d _) {
        $type = "directory";
      } elsif (-f _) {
        die "externally hardlinked Git object storage\n" unless $stat[3] == 1;
        $type = "file";
      } else {
        die "special Git object storage entry\n";
      }
      push @row, join("\t",
        $relative, $type, "$stat[0]:$stat[1]",
        sprintf("%04o", $stat[2] & 07777), $stat[3], $stat[7]);
    },
  },
  $root,
);
open my $out, ">:raw", $destination or die "cannot write Git object ledger\n";
print {$out} "path\ttype\tidentity\tmode\tlinks\tsize\n";
print {$out} "$_\n" for sort @row;
close $out or die "cannot close Git object ledger\n";
PERL
}

write_jdk_closure_authority() {
  local root=$1
  local destination=$2
  LC_ALL=C perl -MCwd=abs_path -MDigest::SHA -MFile::Find - \
    "$root" "$destination" "$ownership_descendant_required" \
    "$ownership_forbidden_uid" <<'PERL' \
    || fail "JDK closure must be immutable, regular, and content-addressed"
use strict;
use warnings;
use Cwd qw(abs_path);
use Digest::SHA;
use File::Find;
my ($root, $destination, $check_ownership, $injected_uid) = @ARGV;
my $forbidden_uid = length($injected_uid) ? $injected_uid : $>;
my @row;
find(
  {
    no_chdir => 1,
    follow => 0,
    wanted => sub {
      my $path = $File::Find::name;
      my @stat = lstat($path);
      die "cannot inspect JDK closure\n" unless @stat;
      die "JDK closure contains a caller-owned entry\n"
        if $check_ownership && $stat[4] == $forbidden_uid;
      my $relative = $path eq $root ? "." : substr($path, length($root) + 1);
      die "unsafe JDK closure path\n" if $relative =~ /[\x00-\x1f\x7f\t]/;
      my ($type, $sha) = ("", "-");
      if (-l _) {
        $type = "symlink";
        my $target = readlink($path);
        die "JDK closure contains an unsafe symlink\n"
          unless defined($target) && length($target)
            && $target !~ /[\x00-\x1f\x7f\t]/;
        my $resolved = abs_path($path);
        die "JDK closure symlink cannot be resolved inside the JDK\n"
          unless defined($resolved) && index("$resolved/", "$root/") == 0;
        my @target_stat = stat($resolved);
        die "JDK closure symlink target is not an immutable regular file\n"
          unless @target_stat && -f _ && !($target_stat[2] & 0222);
        die "JDK closure contains a caller-owned entry\n"
          if $check_ownership && $target_stat[4] == $forbidden_uid;
        die "JDK closure symlink target is multiply linked\n"
          unless $target_stat[3] == 1;
        open my $fh, "<:raw", $resolved
          or die "cannot read JDK closure symlink target\n";
        my $digest = Digest::SHA->new(256);
        $digest->add($target, "\0");
        $digest->addfile($fh);
        close $fh or die "cannot close JDK closure symlink target\n";
        $sha = $digest->hexdigest;
      } elsif (-d _) {
        $type = "directory";
      } elsif (-f _) {
        die "JDK closure contains a hard link\n" unless $stat[3] == 1;
        $type = "file";
        open my $fh, "<:raw", $path or die "cannot read JDK closure file\n";
        my $digest = Digest::SHA->new(256);
        $digest->addfile($fh);
        close $fh or die "cannot close JDK closure file\n";
        $sha = $digest->hexdigest;
      } else {
        die "JDK closure contains a special entry\n";
      }
      die "JDK closure contains a mutable entry\n"
        if $type ne "symlink" && $stat[2] & 0222;
      push @row, join("\t",
        $relative, $type, "$stat[0]:$stat[1]",
        sprintf("%04o", $stat[2] & 07777), $stat[3], $stat[7], $sha);
    },
  },
  $root,
);
open my $out, ">:raw", $destination or die "cannot write JDK closure ledger\n";
print {$out} "path\ttype\tidentity\tmode\tlinks\tsize\tsha256\n";
print {$out} "$_\n" for sort @row;
close $out or die "cannot close JDK closure ledger\n";
PERL
}

assert_raw_tracked_worktree() {
  local path=$1
  local expected_sha=$2
  local object_format=$3
  local label=$4
  if "$git_executable" --no-replace-objects -C "$path" \
    ls-tree --full-tree -rz "$expected_sha" \
    | LC_ALL=C perl -0 -MDigest::SHA=sha1_hex,sha256_hex -MFcntl=:mode -e '
      use strict;
      use warnings;
      my ($root, $object_format, $label) = @ARGV;
      sub reject {
        my ($reason, $relative) = @_;
        print STDERR "$label raw tracked-state mismatch";
        print STDERR " at $relative" if defined($relative);
        print STDERR ": $reason\n";
        exit 1;
      }
      while (defined(my $record = <STDIN>)) {
        $record =~ s/\0\z//;
        my ($mode, $type, $oid, $relative) =
          $record =~ /\A([0-7]{6}) ([^ ]+) ([0-9a-f]+)\t(.*)\z/s;
        reject("malformed or unsupported tree entry", $relative)
          unless defined($relative)
          && $type eq "blob"
          && ($mode eq "100644" || $mode eq "100755")
          && length($relative)
          && $relative !~ m{\A/|(?:\A|/)\.\.(?:/|\z)|//|\0};
        my $file = "$root/$relative";
        my @stat = lstat($file);
        reject("working entry is not a single-link regular file", $relative)
          unless @stat && S_ISREG($stat[2]) && $stat[3] == 1;
        my $working_mode = ($stat[2] & 0111) ? "100755" : "100644";
        reject("working mode $working_mode differs from $mode", $relative)
          unless $working_mode eq $mode;
        open my $fh, "<:raw", $file
          or reject("working file is unreadable", $relative);
        local $/;
        my $bytes = <$fh>;
        close $fh or reject("working file cannot be closed", $relative);
        $bytes = "" unless defined($bytes);
        my $object = "blob " . length($bytes) . "\0" . $bytes;
        my $actual = $object_format eq "sha1" ? sha1_hex($object)
          : $object_format eq "sha256" ? sha256_hex($object)
          : reject("unsupported object format", $relative);
        reject("working bytes differ from the raw blob", $relative)
          unless $actual eq $oid;
      }
      exit 0;
    ' "$path" "$object_format" "$label"; then
    :
  else
    fail "tracked working bytes or modes differ from the raw source tree"
  fi
}

assert_exact_repository_authority() {
  local path=$1
  local label=$2
  local expected_sha=$3
  local git_dir common object_format index raw_sha raw_tree index_sha
  local initial_metadata_ledger initial_object_ledger
  local metadata_ledger object_ledger
  local metadata_sha object_sha
  local replacement promisor_marker

  git_dir=$(
    "$git_executable" --no-replace-objects -C "$path" rev-parse --git-dir 2>/dev/null
  ) || fail "$label Git directory is unreadable"
  case "$git_dir" in
    /*) ;;
    *) git_dir="$path/$git_dir" ;;
  esac
  git_dir=$(canonical_directory "$git_dir" "$label Git directory")
  common=$(canonical_git_common_directory "$path" "$label")

  replacement=$(
    "$git_executable" --no-replace-objects -C "$path" \
      for-each-ref --format='%(refname)' refs/replace 2>/dev/null
  ) || fail "$label replacement-ref inventory is unreadable"
  [[ -z "$replacement" ]] || fail "$label contains replacement refs"
  [[ ! -e "$common/info/grafts" && ! -L "$common/info/grafts" ]] \
    || fail "$label contains grafts"
  [[ ! -e "$git_dir/shallow" && ! -L "$git_dir/shallow" \
    && ! -e "$common/shallow" && ! -L "$common/shallow" ]] \
    || fail "$label contains shallow history"
  for alternates in \
    "$common/objects/info/alternates" "$common/objects/info/http-alternates"; do
    [[ ! -e "$alternates" && ! -L "$alternates" ]] \
      || fail "$label contains object alternates"
  done
  if "$git_executable" --no-replace-objects -C "$path" config --get-regexp \
    '^(extensions\.partialclone|remote\..*\.(promisor|partialclonefilter))$' \
    >/dev/null 2>&1; then
    fail "$label contains promisor or partial-clone configuration"
  fi
  for promisor_marker in "$common"/objects/pack/*.promisor; do
    if [[ -e "$promisor_marker" || -L "$promisor_marker" ]]; then
      fail "$label contains promisor or partial-clone configuration"
    fi
  done
  if "$git_executable" --no-replace-objects -C "$path" config --get-regexp \
    '^(core\.fsmonitor|core\.fsmonitorhookversion)$' >/dev/null 2>&1; then
    fail "$label contains fsmonitor configuration"
  fi

  index=$(git_internal_path "$path" index "$label Git index")
  index=$(canonical_file "$index" "$label Git index")
  object_format=$(
    "$git_executable" --no-replace-objects -C "$path" \
      rev-parse --show-object-format 2>/dev/null
  ) || fail "$label object format is unreadable"
  assert_no_fsmonitor_index_extension "$index" "$object_format" "$label"

  if "$git_executable" --no-replace-objects -C "$path" ls-files -v -z \
    | LC_ALL=C perl -0ne 'exit 1 unless /\AH /' ; then
    :
  else
    fail "$label contains assume-unchanged or skip-worktree entries"
  fi
  initial_metadata_ledger=$(mktemp "$TMPDIR/git-metadata-initial.XXXXXX")
  write_git_metadata_authority "$path" "$label" "$initial_metadata_ledger"
  rm -f "$initial_metadata_ledger"
  initial_object_ledger=$(mktemp "$TMPDIR/git-objects-initial.XXXXXX")
  write_git_object_storage_authority "$path" "$label" "$initial_object_ledger"
  rm -f "$initial_object_ledger"

  raw_sha=$(
    "$git_executable" --no-replace-objects -C "$path" \
      rev-parse --verify "HEAD^{commit}" 2>/dev/null
  ) || fail "$label has no readable raw HEAD"
  [[ "$raw_sha" == "$expected_sha" ]] || fail "$label HEAD differs from source SHA"
  raw_tree=$(
    "$git_executable" --no-replace-objects -C "$path" \
      rev-parse --verify "$expected_sha^{tree}" 2>/dev/null
  ) || fail "$label has no readable raw source tree"
  "$git_executable" --no-replace-objects -C "$path" \
    diff-index --cached --quiet "$expected_sha" -- \
    || fail "$label index differs from the raw source tree"
  "$git_executable" --no-replace-objects -C "$path" \
    diff-files --quiet --ignore-submodules=none -- \
    || fail "$label tracked working bytes or modes differ from the raw source tree"
  assert_raw_tracked_worktree \
    "$path" "$expected_sha" "$object_format" "$label"
  [[ -z $("$git_executable" -C "$path" status --porcelain=v1 --untracked-files=all) ]] \
    || fail "$label must be clean"
  index_sha=$(sha256_file "$index")
  metadata_ledger=$(mktemp "$TMPDIR/git-metadata.XXXXXX")
  object_ledger=$(mktemp "$TMPDIR/git-objects.XXXXXX")
  write_git_metadata_authority "$path" "$label" "$metadata_ledger"
  write_git_object_storage_authority "$path" "$label" "$object_ledger"
  metadata_sha=$(sha256_file "$metadata_ledger")
  object_sha=$(sha256_file "$object_ledger")
  rm -f "$metadata_ledger" "$object_ledger"
  printf '%s\t%s\t%s\t%s\t%s\n' \
    "$raw_sha" "$raw_tree" "$index_sha" "$metadata_sha" "$object_sha"
}

assert_no_alternates() {
  local clone=$1
  local alternates="$clone/.git/objects/info/alternates"
  [[ ! -e "$alternates" && ! -L "$alternates" ]] \
    || fail "fresh source clone retained Git alternates"
}

file_identity_ledger() {
  local root=$1
  local output_file=$2
  LC_ALL=C perl -MFile::Find - "$root" "$output_file" <<'PERL'
use strict;
use warnings;
use File::Find;
my ($root, $output) = @ARGV;
my %identity;
find(
  {
    no_chdir => 1,
    follow => 0,
    wanted => sub {
      my @stat = lstat($File::Find::name);
      die "cannot inspect proof file identity\n" unless @stat;
      $identity{"$stat[0]:$stat[1]"} = 1 if -f _;
    },
  },
  $root,
);
open my $out, ">:raw", $output or die "cannot write file-identity ledger: $!\n";
print {$out} "$_\n" for sort keys %identity;
close $out or die "cannot close file-identity ledger: $!\n";
PERL
}

assert_no_shared_regular_inodes() {
  local left=$1
  local right=$2
  local label=$3
  local left_ids="$work/private/inodes-left.$$"
  local right_ids="$work/private/inodes-right.$$"
  local intersection_status
  file_identity_ledger "$left" "$left_ids"
  file_identity_ledger "$right" "$right_ids"
  if LC_ALL=C perl - "$left_ids" "$right_ids" <<'PERL'
use strict;
use warnings;
my ($left, $right) = @ARGV;
open my $left_fh, "<:raw", $left or die "cannot read left inode ledger: $!\n";
my %left = map { chomp; $_ => 1 } <$left_fh>;
close $left_fh or die "cannot close left inode ledger: $!\n";
open my $right_fh, "<:raw", $right or die "cannot read right inode ledger: $!\n";
while (my $identity = <$right_fh>) {
  chomp $identity;
  exit 0 if exists $left{$identity};
}
close $right_fh or die "cannot close right inode ledger: $!\n";
exit 1;
PERL
  then
    fail "$label shares regular-file inodes"
  else
    intersection_status=$?
    [[ "$intersection_status" == 1 ]] \
      || fail "$label inode-intersection check failed"
  fi
  rm -f "$left_ids" "$right_ids"
}

tree_ledger() {
  local root=$1
  local destination=$2
  LC_ALL=C perl -MDigest::SHA -MFile::Find - "$root" "$destination" <<'PERL'
use strict;
use warnings;
use Digest::SHA;
use File::Find;

my ($root, $destination) = @ARGV;
my @path;
find(
  {
    no_chdir => 1,
    follow => 0,
    wanted => sub {
      return if $File::Find::name eq $root;
      push @path, $File::Find::name;
    },
  },
  $root,
);
open my $out, ">:raw", $destination or die "cannot write tree ledger: $!\n";
print {$out} "type\tmode\tpath\tsize\tsha256\n";
for my $absolute (sort @path) {
  (my $relative = $absolute) =~ s{\A\Q$root/\E}{};
  die "unsafe tree path\n"
    if $relative =~ /[\x00-\x1f\x7f]/
      || $relative =~ m{\A/|(?:\A|/)\.\.(?:/|\z)|//|/\z};
  my @stat = lstat($absolute);
  die "cannot inspect tree path\n" unless @stat;
  my $mode = sprintf "%04o", $stat[2] & 07777;
  if (-d _) {
    print {$out} "directory\t$mode\t$relative\t0\t-\n";
  } elsif (-f _) {
    die "tree contains a hard link: $relative\n" unless $stat[3] == 1;
    open my $fh, "<:raw", $absolute or die "cannot read $relative: $!\n";
    my $digest = Digest::SHA->new(256);
    $digest->addfile($fh);
    close $fh or die "cannot close $relative: $!\n";
    print {$out} "file\t$mode\t$relative\t$stat[7]\t", $digest->hexdigest, "\n";
  } else {
    die "tree contains a symlink or special entry: $relative\n";
  }
}
close $out or die "cannot close tree ledger: $!\n";
PERL
}

copy_exact_tree() {
  local source=$1
  local destination=$2
  mkdir -p "$destination"
  (
    cd "$source"
    while IFS= read -r -d '' path; do
      relative=${path#./}
      if [[ -d "$path" ]]; then
        mkdir -p "$destination/$relative"
      elif [[ -f "$path" && ! -L "$path" ]]; then
        install -m 0600 "$path" "$destination/$relative"
      else
        fail "proof input tree contains a symlink or special entry: $relative"
      fi
    done < <(find -P . -mindepth 1 -print0)
  )
}

make_tree_removable_no_follow() {
  local root=$1
  find -P "$root" -type f -exec chmod u+rw {} + 2>/dev/null || true
  find -P "$root" -type d -exec chmod u+rwx {} + 2>/dev/null || true
}

write_git_path_shim() {
  local target=$1
  local destination=$2
  local shell_target
  shell_target=$(system_tool_target sh)
  LC_ALL=C perl - "$shell_target" "$target" "$destination" <<'PERL'
use strict;
use warnings;
my ($shell_target, $target, $destination) = @ARGV;
die "unsafe shell authority path\n" if $shell_target =~ /[\x00-\x1f\x7f]/;
die "unsafe Git authority path\n" if $target =~ /[\x00-\x1f\x7f]/;
(my $quoted = $target) =~ s/'/'"'"'/g;
open my $out, ">:raw", $destination or die "cannot write Git PATH shim: $!\n";
print {$out} "#!$shell_target\nexec '$quoted' \"\$@\"\n";
close $out or die "cannot close Git PATH shim: $!\n";
PERL
}

write_privileged_bash_path_shim() {
  local target=$1
  local destination=$2
  local shell_target
  shell_target=$(system_tool_target sh)
  LC_ALL=C perl - "$shell_target" "$target" "$destination" <<'PERL'
use strict;
use warnings;
my ($shell_target, $target, $destination) = @ARGV;
die "unsafe shell authority path\n" if $shell_target =~ /[\x00-\x1f\x7f]/;
die "unsafe Bash authority path\n" if $target =~ /[\x00-\x1f\x7f]/;
(my $quoted = $target) =~ s/'/'"'"'/g;
open my $out, ">:raw", $destination or die "cannot write Bash PATH shim: $!\n";
print {$out} "#!$shell_target\n";
print {$out} "exec '$quoted' --noprofile --norc -p \"\$@\"\n";
close $out or die "cannot close Bash PATH shim: $!\n";
PERL
}

write_gradle_path_shim() {
  local destination=$1
  local shell_target
  shell_target=$(system_tool_target sh)
  LC_ALL=C perl - "$shell_target" "$gradle" "$JAVA_HOME" "$destination" <<'PERL'
use strict;
use warnings;
my ($shell_target, $gradle, $java_home, $destination) = @ARGV;
die "unsafe shell authority path\n" if $shell_target =~ /[\x00-\x1f\x7f]/;
die "unsafe Gradle authority path\n" if $gradle =~ /[\x00-\x1f\x7f]/;
die "unsafe Java authority path\n" if $java_home =~ /[\x00-\x1f\x7f]/;
for ($gradle, $java_home) {
  s/'/'"'"'/g;
}
open my $out, ">:raw", $destination or die "cannot write Gradle PATH shim: $!\n";
print {$out} "#!$shell_target\n";
print {$out} "exec '$gradle' ";
print {$out} "'-Dorg.gradle.java.home=$java_home' ";
print {$out} "'-Dorg.gradle.java.installations.paths=$java_home' ";
print {$out} "'-Dorg.gradle.java.installations.auto-detect=false' ";
print {$out} "--no-build-cache --rerun-tasks --refresh-dependencies ";
print {$out} "--dependency-verification strict \"\$@\"\n";
close $out or die "cannot close Gradle PATH shim: $!\n";
PERL
}

write_git_path_authority() {
  local destination=$1
  printf 'role\tpath\tidentity\tmode\tsha256\ttarget\n' >"$destination"
  printf 'git_path_directory\t%s\t%s\t%s\t-\t-\n' \
    "$git_path_directory" "$(path_identity "$git_path_directory")" \
    "$(entry_mode "$git_path_directory")" >>"$destination"
  printf 'git_path_executable\t%s\t%s\t%s\t%s\t%s\n' \
    "$git_path_executable" "$(path_identity "$git_path_executable")" \
    "$(entry_mode "$git_path_executable")" \
    "$(sha256_file "$git_path_executable")" "$git_executable" >>"$destination"
  printf 'bash_path_executable\t%s\t%s\t%s\t%s\t%s\n' \
    "$bash_path_executable" "$(path_identity "$bash_path_executable")" \
    "$(entry_mode "$bash_path_executable")" \
    "$(sha256_file "$bash_path_executable")" "$bash_executable" >>"$destination"
  printf 'gradle_path_executable\t%s\t%s\t%s\t%s\t%s\n' \
    "$gradle_path_executable" "$(path_identity "$gradle_path_executable")" \
    "$(entry_mode "$gradle_path_executable")" \
    "$(sha256_file "$gradle_path_executable")" "$gradle" >>"$destination"
}

write_system_tools_authority() {
  local destination=$1
  local index path parent link_target resolved resolved_parent parent_mode
  local cache_index resolved_sha
  local -a cached_paths=()
  local -a cached_shas=()
  printf 'command\tpath\tparent_identity\tparent_mode\tlink_target\tresolved_path\tresolved_identity\tresolved_mode\tresolved_sha256\n' \
    >"$destination"
  for index in "${!system_tool_names[@]}"; do
    path=${system_tool_targets[$index]}
    parent=${path%/*}
    parent_mode=$(entry_mode "$parent")
    [[ ! -w "$parent" ]] \
      || fail "system-tool target parent must be immutable"
    if [[ -L "$path" ]]; then
      link_target=$(readlink "$path") \
        || fail "system-tool symlink target is unreadable"
      [[ -n "$link_target" && "$link_target" != *$'\t'* \
        && "$link_target" != *$'\n'* ]] \
        || fail "system-tool symlink target is unsafe"
    else
      link_target=-
    fi
    resolved=$(canonical_followed_file "$path" "system-tool target")
    resolved_parent=${resolved%/*}
    [[ -x "$resolved" && ! -w "$resolved" ]] \
      || fail "resolved system-tool target must be immutable and executable"
    [[ ! -w "$resolved_parent" ]] \
      || fail "resolved system-tool target parent must be immutable"
    resolved_sha=
    for cache_index in "${!cached_paths[@]}"; do
      if [[ "${cached_paths[$cache_index]}" == "$resolved" ]]; then
        resolved_sha=${cached_shas[$cache_index]}
        break
      fi
    done
    if [[ -z "$resolved_sha" ]]; then
      resolved_sha=$(sha256_file "$resolved")
      cached_paths+=("$resolved")
      cached_shas+=("$resolved_sha")
    fi
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
      "${system_tool_names[$index]}" "$path" "$(path_identity "$parent")" \
      "$parent_mode" "$link_target" "$resolved" "$(path_identity "$resolved")" \
      "$(entry_mode "$resolved")" "$resolved_sha" >>"$destination"
  done
}

write_system_tool_shim_authority() {
  local destination=$1
  local index shim
  printf 'command\tshim\tidentity\tmode\tsha256\ttarget\n' >"$destination"
  for index in "${!system_tool_names[@]}"; do
    shim="$system_tool_path_directory/${system_tool_names[$index]}"
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' \
      "${system_tool_names[$index]}" "$shim" "$(path_identity "$shim")" \
      "$(entry_mode "$shim")" "$(sha256_file "$shim")" \
      "${system_tool_targets[$index]}" >>"$destination"
  done
}

assert_git_path_authority_unchanged() {
  local label=$1
  local observed="$work/private/git-path-authority-observed.tsv"
  local system_observed="$work/private/system-tool-shims-observed.tsv"
  local target_observed="$work/private/system-tools-observed.tsv"
  write_git_path_authority "$observed"
  cmp -s "$git_path_authority_baseline" "$observed" \
    || fail "Git PATH authority changed during $label"
  rm -f "$observed"
  write_system_tool_shim_authority "$system_observed"
  cmp -s "$system_tool_shim_authority_baseline" "$system_observed" \
    || fail "system-tool PATH authority changed during $label"
  rm -f "$system_observed"
  write_system_tools_authority "$target_observed"
  cmp -s "$system_tools_authority_baseline" "$target_observed" \
    || fail "system-tool target authority changed during $label"
  rm -f "$target_observed"
  [[ "$(command -v git)" == "$git_path_executable" ]] \
    || fail "Git PATH authority was bypassed during $label"
  [[ "$(command -v bash)" == "$bash_path_executable" ]] \
    || fail "privileged Bash PATH authority was bypassed during $label"
}

activate_git_path_authority() {
  git_path_directory="$system_tool_path_directory"
  git_path_executable="$git_path_directory/git"
  bash_path_executable="$git_path_directory/bash"
  gradle_path_executable="$git_path_directory/bean-distribution-gradle"
  "$(system_tool_target chmod)" 0755 "$git_path_directory"
  write_git_path_shim "$git_executable" "$git_path_executable"
  write_privileged_bash_path_shim "$bash_executable" "$bash_path_executable"
  write_gradle_path_shim "$gradle_path_executable"
  chmod 0555 "$git_path_executable" "$bash_path_executable" \
    "$gradle_path_executable" "$git_path_directory"
  assert_immutable_executable_file "$git_path_executable" "Git PATH shim"
  assert_immutable_executable_file "$bash_path_executable" "Bash PATH shim"
  assert_immutable_executable_file "$gradle_path_executable" "Gradle PATH shim"

  sanitize_git_environment
  PATH="$git_path_directory:$PATH"
  export PATH
  hash -r
  [[ "$(command -v git)" == "$git_path_executable" ]] \
    || fail "private Git PATH authority could not be activated"
  [[ "$(git --version)" == "$("$git_executable" --version)" ]] \
    || fail "private Git PATH authority does not execute the expected Git"
  [[ "$(command -v bash)" == "$bash_path_executable" ]] \
    || fail "private Bash PATH authority could not be activated"

  git_path_authority_baseline="$work/private/git-path-authority-baseline.tsv"
  write_git_path_authority "$git_path_authority_baseline"
  system_tool_shim_authority_baseline="$work/private/system-tool-shims-baseline.tsv"
  write_system_tool_shim_authority "$system_tool_shim_authority_baseline"
  system_tools_authority_baseline="$work/private/system-tools-baseline.tsv"
  write_system_tools_authority "$system_tools_authority_baseline"
  assert_git_path_authority_unchanged "Git PATH authority initialization"
}

execution_source_tool_paths=(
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
)
execution_source_tool_descriptors=(
  20 21 22 23 24 25 26 27 28 29 30 31 32 33 34
)

execution_source_tool_descriptor() {
  local requested=$1
  local index
  for index in "${!execution_source_tool_paths[@]}"; do
    if [[ "${execution_source_tool_paths[$index]}" == "$requested" ]]; then
      printf '%s\n' "${execution_source_tool_descriptors[$index]}"
      return
    fi
  done
  fail "unlisted execution source tool requested: $requested"
}

open_execution_source_tool_descriptor() {
  local descriptor=$1
  local path=$2
  case "$descriptor" in
    20) exec 20<"$path" ;;
    21) exec 21<"$path" ;;
    22) exec 22<"$path" ;;
    23) exec 23<"$path" ;;
    24) exec 24<"$path" ;;
    25) exec 25<"$path" ;;
    26) exec 26<"$path" ;;
    27) exec 27<"$path" ;;
    28) exec 28<"$path" ;;
    29) exec 29<"$path" ;;
    30) exec 30<"$path" ;;
    31) exec 31<"$path" ;;
    32) exec 32<"$path" ;;
    33) exec 33<"$path" ;;
    34) exec 34<"$path" ;;
    *) fail "execution source-tool descriptor is outside its fixed range" ;;
  esac
}

snapshot_execution_source_tool_closure() {
  local source_repository=$1
  local destination=$2
  local ledger=$3
  local relative live snapshot git_mode git_type git_object tree_relative descriptor
  mkdir "$destination"
  printf 'path\tgit_mode\tsha256\tdescriptor\n' >"$ledger"
  for relative in "${execution_source_tool_paths[@]}"; do
    descriptor=$(execution_source_tool_descriptor "$relative")
    live="$source_repository/$relative"
    snapshot="$destination/$relative"
    [[ -f "$live" && ! -L "$live" ]] \
      || fail "execution source-tool closure entry must be a regular file: $relative"
    read -r git_mode git_type git_object tree_relative < <(
      "$git_executable" --no-replace-objects -C "$source_repository" \
        ls-tree "$source_sha" -- "$relative"
    )
    [[ "$git_type" == blob && "$git_mode" == 100755 \
      && "$tree_relative" == "$relative" ]] \
      || fail "execution source-tool closure entry is not a committed executable: $relative"
    mkdir -p "${snapshot%/*}"
    "$git_executable" --no-replace-objects -C "$source_repository" \
      cat-file blob "$git_object" >"$snapshot" \
      || fail "committed execution source-tool bytes cannot be read: $relative"
    chmod 0500 "$snapshot"
    [[ "$(sha256_file "$live")" == "$(sha256_file "$snapshot")" ]] \
      || fail "live execution source tool differs from its committed blob: $relative"
    printf '%s\t%s\t%s\t%s\n' \
      "$relative" "$git_mode" "$(sha256_file "$snapshot")" "$descriptor" \
      >>"$ledger"
  done
  find "$destination" -type d -exec chmod 0500 {} +
}

run_bound_source_bash() {
  local source_root=$1
  local relative=$2
  local descriptor
  shift 2
  descriptor=$(execution_source_tool_descriptor "$relative")
  BEAN_SPLIT_DESCRIPTOR_ROOT="$source_root" \
  BEAN_SPLIT_SOURCE_DATA_ROOT="$source_root" \
  BEAN_SPLIT_TOOL_CUT_MATERIALIZER=/dev/fd/20 \
  BEAN_SPLIT_TOOL_MATERIALIZE_THREE_OWNER=/dev/fd/21 \
  BEAN_SPLIT_TOOL_RESOLVE_THREE_OWNER_CUT=/dev/fd/22 \
  BEAN_SPLIT_TOOL_RUN_DISTRIBUTION_PROOF=/dev/fd/23 \
  BEAN_SPLIT_TOOL_VERIFY_DISTRIBUTION_PROOF=/dev/fd/24 \
  BEAN_SPLIT_TOOL_VERIFY_OWNER_BUNDLE=/dev/fd/25 \
  BEAN_SPLIT_TOOL_CHECK_ARTIFACT_PUBLICATION=/dev/fd/26 \
  BEAN_SPLIT_TOOL_CHECK_NODE_CLOSURE=/dev/fd/27 \
  BEAN_SPLIT_TOOL_CHECK_EXTRACTION_MANIFESTS=/dev/fd/28 \
  BEAN_SPLIT_TOOL_EXTRACT_NODE_DISTRIBUTION=/dev/fd/29 \
  BEAN_SPLIT_TOOL_GENERATE_ARTIFACT_EVIDENCE=/dev/fd/30 \
  BEAN_SPLIT_TOOL_GENERATE_NODE_EVIDENCE=/dev/fd/31 \
  BEAN_SPLIT_TOOL_STAGE_NODE_DISTRIBUTION=/dev/fd/32 \
  BEAN_SPLIT_TOOL_VERIFY_ARTIFACT_REPOSITORY=/dev/fd/33 \
  BEAN_SPLIT_TOOL_VERIFY_NODE_DISTRIBUTION=/dev/fd/34 \
    "$bash_executable" --noprofile --norc -p \
      "/dev/fd/$descriptor" "$@"
}

fixture_source_tool_barrier() {
  local phase=$1
  [[ "$fixture_mode" == 1 \
    && -n "${BEAN_DIST_PROOF_TEST_SOURCE_CLOSURE_BARRIER:-}" ]] \
    || return 0
  local fixture_barrier=$BEAN_DIST_PROOF_TEST_SOURCE_CLOSURE_BARRIER
  [[ "$fixture_barrier" == /* && -d "$fixture_barrier" \
    && ! -L "$fixture_barrier" ]] \
    || fail "fixture source-closure barrier must be an absolute directory"
  : >"$fixture_barrier/$phase.ready"
  while [[ ! -f "$fixture_barrier/$phase.release" ]]; do
    :
  done
}

sanitize_runtime_injection_environment() {
  local variable
  for variable in \
    JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS GRADLE_OPTS JAVA_OPTS \
    DEFAULT_JVM_OPTS CLASSPATH GRADLE_HOME GRADLE_USER_HOME BASH_ENV ENV \
    PERL5OPT PERL5LIB PERLLIB PERL_LOCAL_LIB_ROOT PERL_MB_OPT PERL_MM_OPT; do
    unset "$variable" 2>/dev/null \
      || fail "runtime injection variable cannot be cleared: $variable"
  done
  for variable in "${!ORG_GRADLE_PROJECT_@}"; do
    unset "$variable" 2>/dev/null \
      || fail "Gradle project injection variable cannot be cleared: $variable"
  done
  for variable in \
    JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS GRADLE_OPTS JAVA_OPTS \
    DEFAULT_JVM_OPTS CLASSPATH GRADLE_HOME GRADLE_USER_HOME BASH_ENV ENV \
    PERL5OPT PERL5LIB PERLLIB PERL_LOCAL_LIB_ROOT PERL_MB_OPT PERL_MM_OPT; do
    [[ -z "${!variable+x}" ]] \
      || fail "runtime injection variable remains set: $variable"
  done
  for variable in "${!ORG_GRADLE_PROJECT_@}"; do
    fail "Gradle project injection variable remains set: $variable"
  done
}

write_runtime_environment() {
  local destination=$1
  {
    printf 'variable\tstate\tvalue\n'
    printf 'JAVA_HOME\tset\t%s\n' "$JAVA_HOME"
    printf 'JDK25\tset\t%s\n' "$JDK25"
    for variable in \
      JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS GRADLE_OPTS JAVA_OPTS \
      DEFAULT_JVM_OPTS CLASSPATH GRADLE_HOME GRADLE_USER_HOME BASH_ENV ENV \
      PERL5OPT PERL5LIB PERLLIB PERL_LOCAL_LIB_ROOT PERL_MB_OPT PERL_MM_OPT; do
      printf '%s\tunset\t-\n' "$variable"
    done
    printf 'ORG_GRADLE_PROJECT_*\tabsent\t-\n'
  } >"$destination"
}

write_source_authority() {
  local destination=$1
  shift
  local role path values raw_commit raw_tree index_sha metadata_sha objects_sha
  printf 'role\troot\tidentity\traw_commit\traw_tree\tindex_sha256\tgit_metadata_sha256\tgit_objects_sha256\ttracked_state\n' \
    >"$destination"
  while (($#)); do
    role=$1
    path=$2
    shift 2
    values=$(assert_exact_repository_authority "$path" "$role source repository" "$source_sha")
    {
      IFS=$'\t' read -r \
        raw_commit raw_tree index_sha metadata_sha objects_sha
    } <<<"$values"
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\traw-tree-byte-mode-exact\n' \
      "$role" "$path" "$(path_identity "$path")" \
      "$raw_commit" "$raw_tree" "$index_sha" "$metadata_sha" "$objects_sha" \
      >>"$destination"
  done
}

write_runtime_tools() {
  local destination=$1
  printf 'role\tpath\tidentity\tmode\tsha256\tobservation\n' >"$destination"
  local index
  for index in "${!runtime_roles[@]}"; do
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' \
      "${runtime_roles[$index]}" \
      "${runtime_paths[$index]}" \
      "$(path_identity "${runtime_paths[$index]}")" \
      "$(entry_mode "${runtime_paths[$index]}")" \
      "$(sha256_file "${runtime_paths[$index]}")" \
      "${runtime_observations[$index]}" \
      >>"$destination"
  done
}

assert_runtime_tools_unchanged() {
  local label=$1
  local observed="$work/private/runtime-tools-observed.tsv"
  local jdk_observed="$work/private/jdk-closure-observed.tsv"
  write_runtime_tools "$observed"
  cmp -s "$runtime_tools_baseline" "$observed" \
    || fail "runtime tool authority changed during $label"
  rm -f "$observed"
  if [[ "$fixture_mode" == 1 || "$label" == "proof publication" ]]; then
    write_jdk_closure_authority "$JAVA_HOME" "$jdk_observed"
    cmp -s "$jdk_closure_baseline" "$jdk_observed" \
      || fail "JDK closure authority changed during $label"
    rm -f "$jdk_observed"
  fi
  assert_git_path_authority_unchanged "$label"
}

resolve_runtime_library() {
  local directory=$1
  local pattern=$2
  local label=$3
  local selected
  selected=$(
    find -L "$directory" -maxdepth 1 -type f -name "$pattern" -print \
      | LC_ALL=C sort \
      | awk 'NR == 1 { first = $0 } END { if (length(first)) print first }'
  )
  [[ -n "$selected" ]] || fail "$label is absent from $directory"
  canonical_followed_file "$selected" "$label"
}

sanitize_git_environment
sanitize_runtime_injection_environment
git_executable=$(canonical_executable "$git_executable" "Git executable")
bash_executable=$(canonical_executable "$bash_executable" "Bash executable")
system_tools=$(canonical_file "$system_tools" "system-tool manifest")
ROOT=$(canonical_git_top "$ROOT" "coordinator script root")
repository=$(canonical_git_top "$repository" "candidate source repository")
artifact_repository=$(canonical_directory "$artifact_repository" "artifact repository")
artifact_tuple=$(canonical_file "$artifact_tuple" "artifact tuple")
zw3rk_owner_proof_bundle=$(
  canonical_directory "$zw3rk_owner_proof_bundle" "zw3rk owner proof bundle"
)
bitgongjakso_owner_proof_bundle=$(
  canonical_directory \
    "$bitgongjakso_owner_proof_bundle" "Bitgongjakso owner proof bundle"
)
kalxas_owner_proof_bundle=$(
  canonical_directory "$kalxas_owner_proof_bundle" "Kalxas owner proof bundle"
)
gradle=$(canonical_executable "$gradle" "Gradle executable")
output=$(canonical_absent_directory "$output" "output")

assert_clean_exact_repository "$ROOT" "coordinator script root"
assert_clean_exact_repository "$repository" "candidate source repository"
if path_contains "$ROOT" "$repository" || path_contains "$repository" "$ROOT"; then
  fail "coordinator and candidate source repositories must be disjoint"
fi
[[ "$(path_identity "$ROOT")" != "$(path_identity "$repository")" ]] \
  || fail "coordinator and candidate source repositories must have distinct identities"
source_tree=$(
  "$git_executable" --no-replace-objects -C "$repository" \
    rev-parse --verify "$source_sha^{tree}"
)
version="0.1.0-cut.${source_sha:0:12}"
distribution_scope=$(
  awk -F '\t' 'NR > 1 && $2 == "distribution" { print $1 }' \
    "$repository/config/architecture/bean-supported-api.tsv" \
    | LC_ALL=C sort
)
[[ "$distribution_scope" == $'DIST-BITGONG\nDIST-KALXAS' ]] \
  || fail "distribution proof row scope differs from the exact source census"
native_scope=$(
  awk -F '\t' 'NR > 1 && $2 == "native" && $1 ~ /^NATIVE-/ { print $1 }' \
    "$repository/config/architecture/bean-supported-api.tsv" \
    | LC_ALL=C sort
)
[[ "$native_scope" == \
  $'NATIVE-CRYPTO\nNATIVE-NODE.DIFFUSION\nNATIVE-STORAGE' ]] \
  || fail "open native row scope differs from the exact source census"
for proof in \
  "$zw3rk_owner_proof_bundle" "$bitgongjakso_owner_proof_bundle" \
  "$kalxas_owner_proof_bundle"; do
  assert_immutable_safe_tree "$proof" "owner proof bundle"
done
assert_immutable_regular_file "$artifact_tuple" "artifact tuple"
assert_immutable_regular_file "$system_tools" "system-tool manifest"
assert_immutable_executable_file "$git_executable" "Git executable"
assert_immutable_executable_file "$bash_executable" "Bash executable"
assert_immutable_executable_file "$gradle" "Gradle executable"

for source_root in "$ROOT" "$repository"; do
  if path_contains "$source_root" "$output" || path_contains "$output" "$source_root"; then
    fail "output must be outside and disjoint from every source/tool repository"
  fi
done
for external in \
  "$artifact_repository" "$artifact_tuple" "$zw3rk_owner_proof_bundle" \
  "$bitgongjakso_owner_proof_bundle" "$kalxas_owner_proof_bundle" \
  "$git_executable" "$bash_executable" "$gradle" "$system_tools" \
  "$system_tool_path_directory"; do
  for source_root in "$ROOT" "$repository"; do
    if path_contains "$source_root" "$external" \
      || path_contains "$external" "$source_root"; then
      fail "proof inputs must be outside and disjoint from every source/tool repository"
    fi
  done
  if path_contains "$output" "$external" || path_contains "$external" "$output"; then
    fail "output must be disjoint from every proof input"
  fi
done
assert_pairwise_disjoint_paths "proof roots" \
  "$ROOT" "$repository" "$output" "$artifact_repository" "$artifact_tuple" \
  "$zw3rk_owner_proof_bundle" "$bitgongjakso_owner_proof_bundle" \
  "$kalxas_owner_proof_bundle" "$git_executable" "$bash_executable" "$gradle" \
  "$system_tools" "$system_tool_path_directory"
for system_tool_target_path in "${system_tool_targets[@]}"; do
  for proof_root in \
    "$ROOT" "$repository" "$output" "$artifact_repository" "$artifact_tuple" \
    "$zw3rk_owner_proof_bundle" "$bitgongjakso_owner_proof_bundle" \
    "$kalxas_owner_proof_bundle" "$system_tools" "$system_tool_path_directory"; do
    if path_contains "$proof_root" "$system_tool_target_path" \
      || path_contains "$system_tool_target_path" "$proof_root"; then
      fail "system-tool target overlaps proof root/input: $system_tool_target_path <> $proof_root"
    fi
  done
done

coordinator="$ROOT/scripts/architecture/run-local-split-distribution-proof.sh"
verifier="$ROOT/scripts/architecture/verify-local-split-distribution-proof.sh"
committed_coordinator="$repository/scripts/architecture/run-local-split-distribution-proof.sh"
committed_verifier="$repository/scripts/architecture/verify-local-split-distribution-proof.sh"
owner_verifier="$ROOT/scripts/architecture/verify-owner-cold-proof-bundle.sh"
committed_owner_verifier="$repository/scripts/architecture/verify-owner-cold-proof-bundle.sh"
artifact_verifier="$ROOT/scripts/verify-local-artifact-repository.sh"
committed_artifact_verifier="$repository/scripts/verify-local-artifact-repository.sh"
for path in \
  "$coordinator" "$verifier" "$committed_coordinator" "$committed_verifier" \
  "$owner_verifier" "$committed_owner_verifier" \
  "$artifact_verifier" "$committed_artifact_verifier"; do
  [[ -x "$path" && -f "$path" && ! -L "$path" ]] \
    || fail "a required source-bound proof tool is absent"
done
[[ $(sha256_file "$coordinator") == "$(sha256_file "$committed_coordinator")" ]] \
  || fail "committed coordinator differs from the executing coordinator"
[[ $(sha256_file "$verifier") == "$(sha256_file "$committed_verifier")" ]] \
  || fail "committed verifier differs from the executing coordinator"
[[ $(sha256_file "$owner_verifier") == \
  "$(sha256_file "$committed_owner_verifier")" ]] \
  || fail "committed owner verifier differs from the executing owner verifier"
[[ $(sha256_file "$artifact_verifier") == \
  "$(sha256_file "$committed_artifact_verifier")" ]] \
  || fail "committed artifact verifier differs from the executing artifact verifier"

if [[ "$fixture_mode" == 1 ]]; then
  [[ -f "$repository/.bean-local-split-distribution-proof-fixture" \
    && ! -L "$repository/.bean-local-split-distribution-proof-fixture" \
    && $(<"$repository/.bean-local-split-distribution-proof-fixture") == \
      bean-local-split-distribution-proof-fixture-v1 ]] \
    || fail "--fixture-mode requires the committed fixture marker"
else
  [[ ! -e "$repository/.bean-local-split-distribution-proof-fixture" ]] \
    || fail "production proof cannot use a fixture repository"
  [[ $("$git_executable" --version) == "git version 2.54.0" ]] \
    || fail "production proof requires pinned Git 2.54.0"
fi

[[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]] \
  || fail "JAVA_HOME must name the pinned JDK"
for variable in CARDANO_BEAN_LIBSODIUM CARDANO_BEAN_LIBBLST \
  CARDANO_BEAN_LIBSECP256K1; do
  [[ -n "${!variable:-}" ]] \
    || fail "$variable must name its pinned native-library directory"
  resolved_runtime=$(canonical_directory \
    "${!variable}" "$variable native-library directory")
  printf -v "$variable" '%s' "$resolved_runtime"
  export "${variable?}"
done
JAVA_HOME=$(canonical_directory "$JAVA_HOME" "JAVA_HOME")
export JAVA_HOME
JDK25="$JAVA_HOME"
export JDK25
for runtime_input in \
  "$JAVA_HOME" "$CARDANO_BEAN_LIBSODIUM" "$CARDANO_BEAN_LIBBLST" \
  "$CARDANO_BEAN_LIBSECP256K1"; do
  for source_root in "$ROOT" "$repository"; do
    if path_contains "$source_root" "$runtime_input" \
      || path_contains "$runtime_input" "$source_root"; then
      fail "runtime inputs must be outside every source/tool repository"
    fi
  done
  if path_contains "$output" "$runtime_input" \
    || path_contains "$runtime_input" "$output"; then
    fail "output must be disjoint from every runtime input"
  fi
done
assert_pairwise_disjoint_paths "proof and runtime roots" \
  "$ROOT" "$repository" "$output" "$artifact_repository" "$artifact_tuple" \
  "$zw3rk_owner_proof_bundle" "$bitgongjakso_owner_proof_bundle" \
  "$kalxas_owner_proof_bundle" "$git_executable" "$bash_executable" "$gradle" \
  "$system_tools" "$system_tool_path_directory" \
  "$JAVA_HOME" "$CARDANO_BEAN_LIBSODIUM" "$CARDANO_BEAN_LIBBLST" \
  "$CARDANO_BEAN_LIBSECP256K1"
for production_authority in \
  "$artifact_repository:artifact repository" \
  "$artifact_tuple:artifact tuple" \
  "$zw3rk_owner_proof_bundle:zw3rk owner proof bundle" \
  "$bitgongjakso_owner_proof_bundle:Bitgong owner proof bundle" \
  "$kalxas_owner_proof_bundle:Kalxas owner proof bundle" \
  "$git_executable:Git executable" \
  "$bash_executable:Bash executable" \
  "$gradle:Gradle executable" \
  "$system_tools:system-tool manifest" \
  "$JAVA_HOME:JAVA_HOME" \
  "$CARDANO_BEAN_LIBSODIUM:libsodium directory" \
  "$CARDANO_BEAN_LIBBLST:blst directory" \
  "$CARDANO_BEAN_LIBSECP256K1:secp256k1 directory"; do
  assert_production_immutable_ancestry \
    "${production_authority%%:*}" "${production_authority#*:}"
done
for system_tool_target_path in "${system_tool_targets[@]}"; do
  assert_production_immutable_ancestry \
    "$system_tool_target_path" "system-tool target"
done
for production_tree in \
  "$artifact_repository:artifact repository" \
  "$zw3rk_owner_proof_bundle:zw3rk owner proof bundle" \
  "$bitgongjakso_owner_proof_bundle:Bitgong owner proof bundle" \
  "$kalxas_owner_proof_bundle:Kalxas owner proof bundle" \
  "$JAVA_HOME:JAVA_HOME" \
  "$CARDANO_BEAN_LIBSODIUM:libsodium directory" \
  "$CARDANO_BEAN_LIBBLST:blst directory" \
  "$CARDANO_BEAN_LIBSECP256K1:secp256k1 directory"; do
  assert_production_no_caller_owned_descendants \
    "${production_tree%%:*}" "${production_tree#*:}"
done

git_executable_sha=$(sha256_file "$git_executable")
bash_executable_sha=$(sha256_file "$bash_executable")
gradle_executable_sha=$(sha256_file "$gradle")
[[ -f "$JAVA_HOME/release" && ! -L "$JAVA_HOME/release" ]] \
  || fail "pinned JDK lacks a regular release file"
jdk_release_sha=$(sha256_file "$JAVA_HOME/release")

tuple_values=$(
  LC_ALL=C perl - "$artifact_tuple" <<'PERL'
use strict;
use warnings;
open my $fh, "<:raw", $ARGV[0] or die "cannot read artifact tuple: $!\n";
local $/;
my $bytes = <$fh>;
close $fh or die "cannot close artifact tuple: $!\n";
die "artifact tuple must have exactly one final newline\n"
  unless defined($bytes) && $bytes =~ /\n\z/ && $bytes !~ /\n\n\z/;
my @line = split /\n/, $bytes;
my @key = qw(format cut_sha version ledger_sha256 repository_tree_sha256);
die "artifact tuple is malformed\n" unless @line == @key;
for my $index (0 .. $#key) {
  my ($key, $value) = split /=/, $line[$index], 2;
  die "artifact tuple is malformed\n"
    unless defined($value) && $key eq $key[$index] && length($value);
  print "$value\n";
}
PERL
) || fail "artifact tuple is malformed"
{
  IFS= read -r tuple_format
  IFS= read -r tuple_cut
  IFS= read -r tuple_version
  IFS= read -r tuple_ledger
  IFS= read -r tuple_tree
} <<<"$tuple_values"
[[ "$tuple_format" == bean-local-split-artifact-tuple-v1 ]] \
  || fail "artifact tuple format mismatch"
[[ "$tuple_cut" == "$source_sha" ]] || fail "artifact tuple CUT_SHA mismatch"
[[ "$tuple_version" == "$version" ]] || fail "artifact tuple version mismatch"
[[ "$tuple_ledger" =~ ^[0-9a-f]{64}$ && "$tuple_tree" =~ ^[0-9a-f]{64}$ ]] \
  || fail "artifact tuple SHA-256 is malformed"

owner_bundle_for() {
  case "$1" in
    zw3rk) printf '%s\n' "$zw3rk_owner_proof_bundle" ;;
    bitgongjakso) printf '%s\n' "$bitgongjakso_owner_proof_bundle" ;;
    kalxas) printf '%s\n' "$kalxas_owner_proof_bundle" ;;
    *) return 1 ;;
  esac
}

output_parent=${output%/*}
output_name=${output##*/}
umask 077
mkdir "$output" || fail "output could not be reserved"
output_identity=$(path_identity "$output")
work=$(mktemp -d "$output_parent/.$output_name.work.XXXXXX")
work_identity=$(path_identity "$work")
mkdir -p "$work/private" "$work/proof/inputs/owner-proofs" \
  "$work/proof/node/run-1/evidence" "$work/proof/node/run-2/evidence" \
  "$work/proof/owners"
proof_tmp="$work/private/tmp"
mkdir "$proof_tmp"
proof_tmp_identity=$(path_identity "$proof_tmp")
TMPDIR="$proof_tmp"
export TMPDIR
published=0
cleanup() {
  local status=$1
  trap - EXIT INT TERM HUP
  if [[ -d "$work" && ! -L "$work" \
    && "$(path_identity "$work" 2>/dev/null || true)" == "$work_identity" ]]; then
    make_tree_removable_no_follow "$work"
    rm -rf "$work"
  fi
  if [[ "$published" == 0 && -d "$output" && ! -L "$output" \
    && "$(path_identity "$output" 2>/dev/null || true)" == "$output_identity" ]]; then
    make_tree_removable_no_follow "$output"
    rm -rf "$output"
  fi
  cleanup_system_tool_path
  exit "$status"
}
trap 'cleanup $?' EXIT
trap 'cleanup 130' INT
trap 'cleanup 143' TERM
trap 'cleanup 129' HUP

activate_git_path_authority
runtime_environment_initial="$work/proof/runtime-environment-initial.tsv"
write_runtime_environment "$runtime_environment_initial"
jdk_closure_baseline="$work/private/jdk-closure-baseline.tsv"
write_jdk_closure_authority "$JAVA_HOME" "$jdk_closure_baseline"

assert_no_shared_regular_inodes \
  "$ROOT" "$repository" "coordinator and candidate source repositories"
coordinator_git_common=$(
  canonical_git_common_directory "$ROOT" "coordinator repository"
)
source_git_common=$(
  canonical_git_common_directory "$repository" "candidate source repository"
)
if path_contains "$coordinator_git_common" "$source_git_common" \
  || path_contains "$source_git_common" "$coordinator_git_common"; then
  fail "coordinator and candidate Git common directories must be disjoint"
fi
[[ "$(path_identity "$coordinator_git_common")" != \
  "$(path_identity "$source_git_common")" ]] \
  || fail "coordinator and candidate Git common directories must have distinct identities"
coordinator_git_objects=$(
  canonical_directory "$coordinator_git_common/objects" \
    "coordinator Git object store"
)
source_git_objects=$(
  canonical_directory "$source_git_common/objects" "candidate Git object store"
)
assert_no_shared_regular_inodes \
  "$coordinator_git_objects" "$source_git_objects" \
  "coordinator and candidate Git object stores"

execution_source_tool_snapshot_root="$work/private/execution-source-tools"
execution_source_tool_ledger="$work/proof/execution-source-tools.tsv"
snapshot_execution_source_tool_closure \
  "$repository" "$execution_source_tool_snapshot_root" \
  "$execution_source_tool_ledger"
for execution_source_tool_index in "${!execution_source_tool_paths[@]}"; do
  execution_source_tool_relative=${execution_source_tool_paths[$execution_source_tool_index]}
  execution_source_tool_fd=$(
    execution_source_tool_descriptor "$execution_source_tool_relative"
  )
  open_execution_source_tool_descriptor \
    "$execution_source_tool_fd" \
    "$execution_source_tool_snapshot_root/$execution_source_tool_relative"
  [[ -f "/dev/fd/$execution_source_tool_fd" ]] \
    || fail "execution source-tool file descriptor cannot be opened"
done
find -P "$execution_source_tool_snapshot_root" -type d -exec chmod u+rwx {} +
rm -rf "$execution_source_tool_snapshot_root"
[[ ! -e "$execution_source_tool_snapshot_root" \
  && ! -L "$execution_source_tool_snapshot_root" ]] \
  || fail "execution source-tool snapshot paths could not be removed"
fixture_source_tool_barrier source-closure

run_bound_source_bash "$ROOT" scripts/verify-local-artifact-repository.sh \
  --source-repository "$repository" \
  --source-sha "$source_sha" \
  --artifact-tuple "$artifact_tuple" \
  "$artifact_repository" >/dev/null \
  || fail "artifact repository or tuple failed source-bound verification"

for owner in zw3rk bitgongjakso kalxas; do
  run_bound_source_bash \
    "$ROOT" scripts/architecture/verify-owner-cold-proof-bundle.sh \
    --repository "$repository" \
    --bundle "$(owner_bundle_for "$owner")" \
    --owner "$owner" \
    --cut-sha "$source_sha" \
    --version "$version" >/dev/null \
    || fail "$owner owner proof failed source-bound verification"
done
fixture_source_tool_barrier source-inputs-finished
assert_git_path_authority_unchanged "initial source-bound input verification"

version_cache="$work/private/gradle-version-cache"
[[ ! -e "$version_cache" && ! -L "$version_cache" ]] \
  || fail "Gradle version cache must begin absent"
gradle_version=$(
  GRADLE_USER_HOME="$version_cache" \
    "$gradle" --version \
      "-Dorg.gradle.java.home=$JAVA_HOME" \
      "-Dorg.gradle.java.installations.paths=$JAVA_HOME" \
      -Dorg.gradle.java.installations.auto-detect=false \
      2>/dev/null \
    | awk '/^Gradle / && !seen { version = $2; seen = 1 } END { if (seen) print version }'
)
[[ "$gradle_version" == 9.4.1 ]] || fail "Gradle 9.4.1 is required"
if [[ ! -e "$version_cache" && ! -L "$version_cache" ]]; then
  mkdir "$version_cache"
fi
[[ -d "$version_cache" && ! -L "$version_cache" ]] \
  || fail "Gradle version cache path could not be retained"

case "$(uname -s)" in
  Darwin) runtime_extension=dylib ;;
  Linux) runtime_extension=so ;;
  *) fail "unsupported runtime-tool OS" ;;
esac
java_executable=$(canonical_followed_file "$JAVA_HOME/bin/java" "Java executable")
jdk_release=$(canonical_file "$JAVA_HOME/release" "JDK release metadata")
sodium_library=$(resolve_runtime_library \
  "$CARDANO_BEAN_LIBSODIUM" "libsodium.$runtime_extension" "libsodium runtime")
blst_library=$(resolve_runtime_library \
  "$CARDANO_BEAN_LIBBLST" "libblst.$runtime_extension" "blst runtime")
secp256k1_library=$(resolve_runtime_library \
  "$CARDANO_BEAN_LIBSECP256K1" "libsecp256k1.$runtime_extension" \
  "secp256k1 runtime")
for selected_native in \
  "$CARDANO_BEAN_LIBSODIUM:$sodium_library:libsodium runtime" \
  "$CARDANO_BEAN_LIBBLST:$blst_library:blst runtime" \
  "$CARDANO_BEAN_LIBSECP256K1:$secp256k1_library:secp256k1 runtime"; do
  native_directory=${selected_native%%:*}
  native_remainder=${selected_native#*:}
  native_library=${native_remainder%%:*}
  native_label=${native_remainder#*:}
  path_contains "$native_directory" "$native_library" \
    || fail "$native_label resolves outside its pinned native-library directory"
  assert_production_immutable_ancestry "$native_library" "$native_label"
done
for runtime_file in \
  "$git_executable" "$bash_executable" "$gradle" "$java_executable" "$jdk_release" \
  "$sodium_library" "$blst_library" "$secp256k1_library"; do
  assert_immutable_regular_file "$runtime_file" "runtime authority file"
done
runtime_roles=(
  git_executable bash_executable gradle_executable java_executable jdk_release
  libsodium_library libblst_library libsecp256k1_library
)
runtime_paths=(
  "$git_executable" "$bash_executable" "$gradle" "$java_executable" "$jdk_release"
  "$sodium_library" "$blst_library" "$secp256k1_library"
)
java_version=$(sed -n 's/^JAVA_VERSION="\(.*\)"$/\1/p' "$jdk_release")
[[ -n "$java_version" ]] || fail "JDK release metadata omits JAVA_VERSION"
runtime_observations=(
  "git-version:$("$git_executable" --version | sed 's/^git version //')"
  "bash-version:$("$bash_executable" --noprofile --norc -p -c \
    'printf "%s" "${BASH_VERSION%%(*}"')"
  "gradle-version:$gradle_version"
  "jdk-release-java-version:$java_version"
  "jdk-release-java-version:$java_version"
  content-addressed-packaged-input
  content-addressed-packaged-input
  content-addressed-packaged-input
)
runtime_tools_baseline="$work/private/runtime-tools-baseline.tsv"
write_runtime_tools "$runtime_tools_baseline"
assert_runtime_tools_unchanged "runtime authority initialization"

cp "$artifact_tuple" "$work/proof/inputs/artifact-tuple.properties"
chmod 0600 "$work/proof/inputs/artifact-tuple.properties"
for owner in zw3rk bitgongjakso kalxas; do
  copy_exact_tree \
    "$(owner_bundle_for "$owner")" \
    "$work/proof/inputs/owner-proofs/$owner"
done

artifact_snapshot="$work/private/artifact-repository-snapshot"
copy_exact_tree "$artifact_repository" "$artifact_snapshot"
assert_no_shared_regular_inodes \
  "$artifact_repository" "$artifact_snapshot" "artifact repository snapshot"
run_bound_source_bash "$ROOT" scripts/verify-local-artifact-repository.sh \
  --source-repository "$repository" \
  --source-sha "$source_sha" \
  --artifact-tuple "$artifact_tuple" \
  "$artifact_snapshot" >/dev/null \
  || fail "private artifact repository snapshot failed source-bound verification"
find "$artifact_snapshot" -type f -exec chmod 0444 {} +
find "$artifact_snapshot" -type d -exec chmod 0555 {} +
assert_immutable_safe_tree "$artifact_snapshot" "artifact repository snapshot"
artifact_snapshot_ledger="$work/proof/inputs/artifact-repository-snapshot.tsv"
tree_ledger "$artifact_snapshot" "$artifact_snapshot_ledger"

assert_artifact_snapshot_unchanged() {
  local label=$1
  local observed="$work/private/artifact-repository-observed.tsv"
  assert_immutable_safe_tree "$artifact_snapshot" "artifact repository snapshot"
  tree_ledger "$artifact_snapshot" "$observed"
  cmp -s "$artifact_snapshot_ledger" "$observed" \
    || fail "artifact repository snapshot changed during $label"
  rm -f "$observed"
  run_bound_source_bash "$ROOT" scripts/verify-local-artifact-repository.sh \
    --source-repository "$repository" \
    --source-sha "$source_sha" \
    --artifact-tuple "$artifact_tuple" \
    "$artifact_snapshot" >/dev/null \
    || fail "artifact repository snapshot verification changed during $label"
  assert_git_path_authority_unchanged "$label"
}
assert_artifact_snapshot_unchanged "artifact snapshot initialization"

clone_one="$work/private/source-1"
clone_two="$work/private/source-2"
for clone in "$clone_one" "$clone_two"; do
  "$git_executable" clone -q --no-local --no-hardlinks --no-checkout "$repository" "$clone"
  "$git_executable" -C "$clone" checkout -q --detach "$source_sha"
  "$git_executable" -C "$clone" remote remove origin
  assert_no_alternates "$clone"
  assert_clean_exact_repository "$clone" "fresh source clone"
done
assert_pairwise_disjoint_paths "coordinator, candidate, and run source roots" \
  "$ROOT" "$repository" "$clone_one" "$clone_two"
source_roots=("$ROOT" "$repository" "$clone_one" "$clone_two")
source_root_labels=(coordinator candidate run-1 run-2)
for ((left = 0; left < ${#source_roots[@]}; left++)); do
  for ((right = left + 1; right < ${#source_roots[@]}; right++)); do
    assert_no_shared_regular_inodes \
      "${source_roots[$left]}" "${source_roots[$right]}" \
      "${source_root_labels[$left]} and ${source_root_labels[$right]} source roots"
  done
done

clone_one_git_common=$(
  canonical_git_common_directory "$clone_one" "first run clone"
)
clone_two_git_common=$(
  canonical_git_common_directory "$clone_two" "second run clone"
)
git_common_directories=(
  "$coordinator_git_common" "$source_git_common"
  "$clone_one_git_common" "$clone_two_git_common"
)
assert_pairwise_disjoint_paths "all proof Git common directories" \
  "${git_common_directories[@]}"
git_object_directories=(
  "$coordinator_git_objects" "$source_git_objects"
  "$(canonical_directory "$clone_one_git_common/objects" "first run Git object store")"
  "$(canonical_directory "$clone_two_git_common/objects" "second run Git object store")"
)
for ((left = 0; left < ${#git_object_directories[@]}; left++)); do
  for ((right = left + 1; right < ${#git_object_directories[@]}; right++)); do
    assert_no_shared_regular_inodes \
      "${git_object_directories[$left]}" "${git_object_directories[$right]}" \
      "${source_root_labels[$left]} and ${source_root_labels[$right]} Git object stores"
  done
done
assert_git_path_authority_unchanged "source clone independence checks"
source_authority_baseline="$work/private/source-authority-baseline.tsv"
write_source_authority "$source_authority_baseline" \
  coordinator "$ROOT" candidate "$repository" \
  run-1 "$clone_one" run-2 "$clone_two"

node_repo_one="$work/private/node-repository-1"
node_repo_two="$work/private/node-repository-2"
node_extract_one="$work/private/node-extracted-1"
node_extract_two="$work/private/node-extracted-2"
node_cache_one="$work/private/node-gradle-cache-1"
node_cache_two="$work/private/node-gradle-cache-2"

run_node_distribution() {
  local run=$1
  local clone=$2
  local node_repository=$3
  local extracted=$4
  local cache=$5
  local proof_run="$work/proof/node/run-$run"
  [[ ! -e "$node_repository" && ! -e "$extracted" && ! -e "$cache" ]] \
    || fail "node distribution proof paths must begin absent"
  if [[ "$run" == 1 ]]; then
    fixture_source_tool_barrier node-stage-1
  fi
  if ! GRADLE_USER_HOME="$cache" \
    run_bound_source_bash "$clone" scripts/stage-local-node-distribution.sh \
      --source-sha "$source_sha" \
      --output "$node_repository" \
      --gradle "$gradle_path_executable" \
      >"$proof_run/stage.log" 2>&1; then
    cat "$proof_run/stage.log" >&2
    fail "node distribution stage run $run failed"
  fi
  printf 'PASS node distribution stage run %s\n' "$run" >>"$proof_run/stage.log"
  if ! run_bound_source_bash "$clone" scripts/verify-local-node-distribution.sh \
    --source-sha "$source_sha" "$node_repository" \
    >"$proof_run/verify.log" 2>&1; then
    cat "$proof_run/verify.log" >&2
    fail "node distribution verify run $run failed"
  fi
  printf 'PASS node distribution verify run %s\n' "$run" >>"$proof_run/verify.log"
  if ! run_bound_source_bash "$clone" scripts/extract-local-node-distribution.sh \
    --source-sha "$source_sha" \
    --repository "$node_repository" \
    --output "$extracted" \
    >"$proof_run/extract.log" 2>&1; then
    cat "$proof_run/extract.log" >&2
    fail "node distribution extract run $run failed"
  fi
  printf 'PASS node distribution extract run %s\n' "$run" >>"$proof_run/extract.log"
  if ! "$extracted/bin/cardano-bean" native-smoke \
    >"$work/proof/node/native-smoke-$run.log" 2>&1; then
    cat "$work/proof/node/native-smoke-$run.log" >&2
    fail "native smoke run $run failed"
  fi
  if ! run_bound_source_bash \
    "$clone" scripts/check-local-node-distribution-closure.sh \
    --bundle "$extracted" >"$work/proof/node/closure-$run.log" 2>&1; then
    cat "$work/proof/node/closure-$run.log" >&2
    fail "node closure run $run failed"
  fi
  printf 'PASS native smoke run %s\n' "$run" \
    >>"$work/proof/node/native-smoke-$run.log"
  printf 'PASS node closure run %s\n' "$run" \
    >>"$work/proof/node/closure-$run.log"
  if [[ "$run" == 1 ]]; then
    fixture_source_tool_barrier node-run-1-finished
  fi
  [[ -d "$cache" && ! -L "$cache" ]] \
    || fail "node distribution run did not use its unique absent Gradle cache"
  tree_ledger "$node_repository" "$proof_run/repository-tree.tsv"
  tree_ledger "$extracted" "$proof_run/extracted-tree.tsv"
  for evidence in provenance.properties contents.sha256.tsv sbom.cdx.json \
    sha256sums.tsv; do
    [[ -f "$node_repository/$evidence" && ! -L "$node_repository/$evidence" ]] \
      || fail "node distribution omits $evidence"
    cp "$node_repository/$evidence" "$proof_run/evidence/$evidence"
  done
  assert_clean_exact_repository "$clone" "node distribution source clone"
  assert_runtime_tools_unchanged "node distribution run $run"
  assert_artifact_snapshot_unchanged "node distribution run $run"
}

run_node_distribution 1 \
  "$clone_one" "$node_repo_one" "$node_extract_one" "$node_cache_one"
run_node_distribution 2 \
  "$clone_two" "$node_repo_two" "$node_extract_two" "$node_cache_two"

cmp -s \
  "$work/proof/node/run-1/repository-tree.tsv" \
  "$work/proof/node/run-2/repository-tree.tsv" \
  || fail "two node distribution repositories are not byte-identical"
cmp -s \
  "$work/proof/node/run-1/extracted-tree.tsv" \
  "$work/proof/node/run-2/extracted-tree.tsv" \
  || fail "two extracted node distributions are not byte-identical"
assert_no_shared_regular_inodes \
  "$node_repo_one" "$node_repo_two" "node distribution repositories"
assert_no_shared_regular_inodes \
  "$node_extract_one" "$node_extract_two" "extracted node distributions"

expected_applications() {
  local owner=$1
  if [[ "$owner" == zw3rk ]]; then
    printf '%s\n' node-app
    return
  fi
  local id
  if [[ "$owner" == bitgongjakso ]]; then
    id=DIST-BITGONG
  else
    id=DIST-KALXAS
  fi
  awk -F '\t' -v id="$id" '$1 == id {print $5}' \
    "$repository/config/architecture/bean-supported-api.tsv" \
    | tr '+' '\n' \
    | LC_ALL=C sort
}

discover_applications() {
  local owner_root=$1
  local project
  while IFS= read -r -d '' build_file; do
    project=${build_file#"$owner_root/"}
    project=${project%/build.gradle.kts}
    [[ "$project" != */* ]] || continue
    if perl -0777 -ne '
      s{/\*.*?\*/}{}sg;
      s{//[^\n]*}{}g;
      my ($plugins) = /^\s*plugins\s*\{(.*?)^\}/ms;
      exit 1 unless defined($plugins) && $plugins =~ /^\s*application\s*$/m;
    ' "$build_file"; then
      printf '%s\n' "$project"
    fi
  done < <(find "$owner_root" -mindepth 2 -maxdepth 2 \
    -type f -name build.gradle.kts -print0) | LC_ALL=C sort
}

inject_owner_proof() {
  local owner=$1
  local owner_root=$2
  local proof="$work/proof/inputs/owner-proofs/$owner"
  local path
  while IFS=$'\t' read -r path _sha; do
    [[ "$path" != "path" ]] || continue
    [[ -n "$path" && "$path" != /* && "$path" != *".."* ]] \
      || fail "$owner proof manifest contains an unsafe path"
    mkdir -p "$owner_root/${path%/*}"
    install -m 0600 "$proof/$path" "$owner_root/$path"
  done < <(tail -n +6 "$proof/manifest.tsv")
}

owner_root_for() {
  printf '%s/private/owner-%s\n' "$work" "$1"
}

owner_cache_for() {
  printf '%s/private/owner-gradle-cache-%s\n' "$work" "$1"
}

owner_count=0
for owner in zw3rk bitgongjakso kalxas; do
  owner_root=$(owner_root_for "$owner")
  owner_evidence="$work/private/owner-evidence-$owner"
  owner_cache=$(owner_cache_for "$owner")
  case "$owner" in
    zw3rk) owner_overlay=config/architecture/zw3rk-root-template ;;
    bitgongjakso)
      owner_overlay=config/architecture/bitgongjakso-root-template
      ;;
    kalxas) owner_overlay=config/architecture/kalxas-root-template ;;
  esac
  if [[ "$owner" == zw3rk ]]; then
    fixture_source_tool_barrier materializer-zw3rk
  fi
  run_bound_source_bash \
    "$clone_one" scripts/architecture/materialize-three-owner-rehearsal.sh \
    --owner "$owner" \
    --overlay "$owner_overlay" \
    --repository "$clone_one" \
    --cut-sha "$source_sha" \
    --output "$owner_root" \
    --evidence "$owner_evidence" >/dev/null
  if [[ "$owner" == zw3rk ]]; then
    fixture_source_tool_barrier materializer-zw3rk-finished
  fi
  inject_owner_proof "$owner" "$owner_root"
  expected="$work/private/expected-applications-$owner"
  actual="$work/private/actual-applications-$owner"
  expected_applications "$owner" >"$expected"
  discover_applications "$owner_root" >"$actual"
  cmp -s "$expected" "$actual" \
    || fail "application inventory mismatch for $owner"
  applications=()
  while IFS= read -r application; do
    applications+=("$application")
  done <"$expected"
  tasks=(clean)
  for application in "${applications[@]}"; do
    tasks+=(":$application:installDist")
  done
  mkdir -p "$work/proof/owners/$owner/install-trees"
  [[ ! -e "$owner_cache" && ! -L "$owner_cache" ]] \
    || fail "$owner Gradle cache must begin absent"
  (
    cd "$owner_root"
    ZW3RK_ARTIFACT_REPOSITORY_URI="file://$artifact_snapshot" \
    ZW3RK_ARTIFACT_VERSION="$version" \
    ZW3RK_ARTIFACT_LEDGER_SHA256="$tuple_ledger" \
    GRADLE_USER_HOME="$owner_cache" \
      "$gradle" \
        "-Dorg.gradle.java.home=$JAVA_HOME" \
        "-Dorg.gradle.java.installations.paths=$JAVA_HOME" \
        -Dorg.gradle.java.installations.auto-detect=false \
        --no-daemon --no-build-cache --rerun-tasks --refresh-dependencies \
        --dependency-verification strict --max-workers=1 --console=plain \
        "${tasks[@]}"
  ) >"$work/proof/owners/$owner/gradle.log" 2>&1
  printf 'PASS owner installDist %s\n' "$owner" \
    >>"$work/proof/owners/$owner/gradle.log"
  [[ -d "$owner_cache" && ! -L "$owner_cache" ]] \
    || fail "$owner installDist proof did not use its unique absent Gradle cache"
  application_ledger="$work/proof/owners/$owner/applications.tsv"
  printf 'application\ttask\toutput_tree_sha256\n' >"$application_ledger"
  for application in "${applications[@]}"; do
    install_root="$owner_root/$application/build/install/$application"
    [[ -d "$install_root" && ! -L "$install_root" ]] \
      || fail "$owner $application installDist produced no output"
    install_ledger="$work/proof/owners/$owner/install-trees/$application.tsv"
    tree_ledger "$install_root" "$install_ledger"
    printf '%s\t:%s:installDist\t%s\n' \
      "$application" "$application" "$(sha256_file "$install_ledger")" \
      >>"$application_ledger"
    owner_count=$((owner_count + 1))
  done
  assert_runtime_tools_unchanged "$owner owner installDist"
  assert_artifact_snapshot_unchanged "$owner owner installDist"
done
[[ "$owner_count" == 13 ]] || fail "owner installDist proof must cover exactly 13 applications"

consumer_cache="$work/private/bitgong-consumer-gradle-cache"
[[ ! -e "$consumer_cache" && ! -L "$consumer_cache" ]] \
  || fail "Bitgong consumer cache must begin absent"
(
  cd "$(owner_root_for bitgongjakso)"
  ZW3RK_ARTIFACT_REPOSITORY_URI="file://$artifact_snapshot" \
  ZW3RK_ARTIFACT_VERSION="$version" \
  ZW3RK_ARTIFACT_LEDGER_SHA256="$tuple_ledger" \
  GRADLE_USER_HOME="$consumer_cache" \
    "$gradle" \
      "-Dorg.gradle.java.home=$JAVA_HOME" \
      "-Dorg.gradle.java.installations.paths=$JAVA_HOME" \
      -Dorg.gradle.java.installations.auto-detect=false \
      --no-daemon --no-build-cache --rerun-tasks --refresh-dependencies \
      --dependency-verification strict --max-workers=1 --console=plain \
      :tx-fuzzer:distributionTest \
      -PnodeDistribution="$node_extract_one"
) >"$work/proof/node/bitgong-consumer.log" 2>&1
printf 'PASS Bitgong external local-N2C distribution consumer\n' \
  >>"$work/proof/node/bitgong-consumer.log"
[[ -d "$consumer_cache" && ! -L "$consumer_cache" ]] \
  || fail "Bitgong consumer did not use its unique absent Gradle cache"
assert_runtime_tools_unchanged "Bitgong consumer"
assert_artifact_snapshot_unchanged "Bitgong consumer"

mkdir -p "$work/proof"
tools="$work/proof/tools.tsv"
printf 'path\tsha256\n' >"$tools"
tool_paths=(
  scripts/architecture/cut-materializer.pl
  scripts/architecture/materialize-bitgongjakso-rehearsal.sh
  scripts/architecture/materialize-zw3rk-rehearsal.sh
  scripts/architecture/materialize-kalxas-rehearsal.sh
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
)
for path in "${tool_paths[@]}"; do
  [[ -f "$repository/$path" && ! -L "$repository/$path" ]] \
    || fail "committed proof tool is absent: $path"
  printf '%s\t%s\n' "$path" "$(sha256_file "$repository/$path")" >>"$tools"
done

cp "$runtime_tools_baseline" "$work/proof/runtime-tools.tsv"
cp "$jdk_closure_baseline" "$work/proof/jdk-closure.tsv"
cp "$git_path_authority_baseline" "$work/proof/git-path-authority.tsv"
cp "$source_authority_baseline" "$work/proof/source-authority.tsv"
write_system_tools_authority "$work/proof/system-tools.tsv"

git_stores="$work/proof/git-stores.tsv"
printf 'role\troot\tcommon_dir\tcommon_identity\tobjects_dir\tobjects_identity\n' \
  >"$git_stores"
for index in "${!source_roots[@]}"; do
  printf '%s\t%s\t%s\t%s\t%s\t%s\n' \
    "${source_root_labels[$index]}" "${source_roots[$index]}" \
    "${git_common_directories[$index]}" \
    "$(path_identity "${git_common_directories[$index]}")" \
    "${git_object_directories[$index]}" \
    "$(path_identity "${git_object_directories[$index]}")" \
    >>"$git_stores"
done

census_rows="$work/proof/census-rows.tsv"
{
  printf 'disposition\trow_id\tkind\tlocal_gate\tcross_platform_gate\n'
  printf 'PROVED\tDIST-BITGONG\tdistribution\tD-02A\t-\n'
  printf 'PROVED\tDIST-KALXAS\tdistribution\tD-02A\t-\n'
  printf 'OPEN\tNATIVE-CRYPTO\tnative\tD-06\tD-08\n'
  printf 'OPEN\tNATIVE-NODE.DIFFUSION\tnative\tD-06\tD-08\n'
  printf 'OPEN\tNATIVE-STORAGE\tnative\tD-06\tD-08\n'
} >"$census_rows"
actual_distribution_rows="$work/private/distribution-rows.txt"
actual_native_rows="$work/private/native-rows.txt"
awk -F '\t' 'NR > 1 && $2 == "distribution" { print $1 }' \
  "$repository/config/architecture/bean-supported-api.tsv" \
  | LC_ALL=C sort >"$actual_distribution_rows"
awk -F '\t' 'NR > 1 && $2 == "native" && $1 ~ /^NATIVE-/ { print $1 }' \
  "$repository/config/architecture/bean-supported-api.tsv" \
  | LC_ALL=C sort >"$actual_native_rows"
cmp -s "$actual_distribution_rows" <(
  printf '%s\n' DIST-BITGONG DIST-KALXAS | LC_ALL=C sort
) || fail "distribution proof row scope differs from the exact source census"
cmp -s "$actual_native_rows" <(
  printf '%s\n' NATIVE-CRYPTO NATIVE-NODE.DIFFUSION NATIVE-STORAGE | LC_ALL=C sort
) || fail "open native row scope differs from the exact source census"

runs="$work/proof/runs.tsv"
{
  printf 'run_id\tcommand\ttool_role\tcache_role\texit_code\tlog\tterminal\n'
  for run in 1 2; do
    printf 'node-stage-%s\tstage-node-distribution\tgradle_executable\tnode_cache_%s\t0\tnode/run-%s/stage.log\tPASS node distribution stage run %s\n' \
      "$run" "$run" "$run" "$run"
    printf 'node-verify-%s\tverify-node-distribution\tsource_tool\t-\t0\tnode/run-%s/verify.log\tPASS node distribution verify run %s\n' \
      "$run" "$run" "$run"
    printf 'node-extract-%s\textract-node-distribution\tsource_tool\t-\t0\tnode/run-%s/extract.log\tPASS node distribution extract run %s\n' \
      "$run" "$run" "$run"
    printf 'native-smoke-%s\tpackaged-native-smoke\tpackaged_node\t-\t0\tnode/native-smoke-%s.log\tPASS native smoke run %s\n' \
      "$run" "$run" "$run"
    printf 'node-closure-%s\tcheck-node-closure\tsource_tool\t-\t0\tnode/closure-%s.log\tPASS node closure run %s\n' \
      "$run" "$run" "$run"
  done
  for owner in zw3rk bitgongjakso kalxas; do
    printf 'owner-install-%s\towner-install-dist\tgradle_executable\towner_cache_%s\t0\towners/%s/gradle.log\tPASS owner installDist %s\n' \
      "$owner" "$owner" "$owner" "$owner"
  done
  printf 'bitgong-consumer\tbitgong-distribution-consumer\tgradle_executable\tconsumer_cache\t0\tnode/bitgong-consumer.log\tPASS Bitgong external local-N2C distribution consumer\n'
} >"$runs"

identities="$work/proof/identities.tsv"
printf 'role\tpath\tidentity\n' >"$identities"
for role_path in \
  "coordinator_repository:$ROOT" \
  "source_repository:$repository" \
  "proof_output:$output" \
  "work_root:$work" \
  "artifact_repository_input:$artifact_repository" \
  "artifact_repository_snapshot:$artifact_snapshot" \
  "proof_tmp:$proof_tmp" \
  "system_tool_path:$system_tool_path_directory" \
  "source_clone_1:$clone_one" "source_clone_2:$clone_two" \
  "node_repository_1:$node_repo_one" "node_repository_2:$node_repo_two" \
  "node_extracted_1:$node_extract_one" "node_extracted_2:$node_extract_two" \
  "node_cache_1:$node_cache_one" "node_cache_2:$node_cache_two" \
  "gradle_version_cache:$version_cache" \
  "owner_root_zw3rk:$(owner_root_for zw3rk)" \
  "owner_root_bitgongjakso:$(owner_root_for bitgongjakso)" \
  "owner_root_kalxas:$(owner_root_for kalxas)" \
  "owner_cache_zw3rk:$(owner_cache_for zw3rk)" \
  "owner_cache_bitgongjakso:$(owner_cache_for bitgongjakso)" \
  "owner_cache_kalxas:$(owner_cache_for kalxas)" \
  "consumer_cache:$consumer_cache"; do
  role=${role_path%%:*}
  path=${role_path#*:}
  printf '%s\t%s\t%s\n' "$role" "$path" "$(path_identity "$path")" >>"$identities"
done

if [[ "$fixture_mode" == 1 ]]; then
  platform=fixture/fixture
else
  case "$(uname -s)" in
    Darwin) proof_os=darwin ;;
    Linux) proof_os=linux ;;
    *) fail "unsupported proof OS" ;;
  esac
  case "$(uname -m)" in
    arm64|aarch64) proof_arch=aarch64 ;;
    x86_64|amd64) proof_arch=x86_64 ;;
    *) fail "unsupported proof architecture" ;;
  esac
  platform="$proof_os/$proof_arch"
fi

execution="$work/proof/execution.properties"
sanitize_runtime_injection_environment
runtime_environment_final="$work/proof/runtime-environment-final.tsv"
write_runtime_environment "$runtime_environment_final"
cmp -s "$runtime_environment_initial" "$runtime_environment_final" \
  || fail "runtime injection environment changed during proof"
source_authority_observed="$work/private/source-authority-observed.tsv"
write_source_authority "$source_authority_observed" \
  coordinator "$ROOT" candidate "$repository" \
  run-1 "$clone_one" run-2 "$clone_two"
cmp -s "$source_authority_baseline" "$source_authority_observed" \
  || fail "source repository authority changed during proof"
rm -f "$source_authority_observed"
{
  printf 'format=bean-local-split-distribution-execution-v1\n'
  printf 'source_sha=%s\n' "$source_sha"
  printf 'source_tree=%s\n' "$source_tree"
  printf 'version=%s\n' "$version"
  printf 'platform=%s\n' "$platform"
  printf 'git_version=%s\n' "$("$git_executable" --version | sed 's/^git version //')"
  printf 'gradle_version=%s\n' "$gradle_version"
  printf 'git_executable_sha256=%s\n' "$git_executable_sha"
  printf 'bash_executable_sha256=%s\n' "$bash_executable_sha"
  printf 'gradle_executable_sha256=%s\n' "$gradle_executable_sha"
  printf 'jdk_release_sha256=%s\n' "$jdk_release_sha"
  printf 'clone_mode=no-local-no-hardlinks\n'
  printf 'clone_count=2\n'
  printf 'gradle_cache_mode=unique-absent\n'
  printf 'build_cache=disabled\n'
  printf 'rerun_tasks=required\n'
  printf 'dependency_verification=strict\n'
  printf 'alternates=absent\n'
  printf 'shared_inodes=absent\n'
  printf 'node_repository_equality=byte-exact\n'
  printf 'node_extraction_equality=byte-exact\n'
  printf 'native_smoke_count=2\n'
  printf 'closure_check_count=2\n'
  printf 'bitgong_consumer_count=1\n'
  printf 'owner_install_dist_count=13\n'
  printf 'census_authority=DIST-BITGONG+DIST-KALXAS-only-native-rows-open-d06-d08\n'
  printf 'runtime_tools_sha256=%s\n' \
    "$(sha256_file "$work/proof/runtime-tools.tsv")"
  printf 'execution_source_tools_sha256=%s\n' \
    "$(sha256_file "$work/proof/execution-source-tools.tsv")"
  printf 'jdk_closure_sha256=%s\n' \
    "$(sha256_file "$work/proof/jdk-closure.tsv")"
  printf 'runtime_environment_initial_sha256=%s\n' \
    "$(sha256_file "$runtime_environment_initial")"
  printf 'runtime_environment_final_sha256=%s\n' \
    "$(sha256_file "$runtime_environment_final")"
  printf 'git_path_authority_sha256=%s\n' \
    "$(sha256_file "$work/proof/git-path-authority.tsv")"
  printf 'git_stores_sha256=%s\n' "$(sha256_file "$git_stores")"
  printf 'source_authority_sha256=%s\n' \
    "$(sha256_file "$work/proof/source-authority.tsv")"
  printf 'system_tools_sha256=%s\n' \
    "$(sha256_file "$work/proof/system-tools.tsv")"
  printf 'artifact_snapshot_tree_sha256=%s\n' \
    "$(sha256_file "$artifact_snapshot_ledger")"
  printf 'census_rows_sha256=%s\n' "$(sha256_file "$census_rows")"
  printf 'runs_sha256=%s\n' "$(sha256_file "$runs")"
  printf 'supported_api_table_sha256=%s\n' \
    "$(sha256_file "$repository/config/architecture/bean-supported-api.tsv")"
  printf 'authority=ADR-0041-LOCAL-ONLY-NOT-REMOTE-NOT-DEPLOYMENT-NOT-D08\n'
} >"$execution"

assert_runtime_tools_unchanged "proof publication"
assert_artifact_snapshot_unchanged "proof publication"
[[ -d "$proof_tmp" && ! -L "$proof_tmp" \
  && "$(path_identity "$proof_tmp")" == "$proof_tmp_identity" ]] \
  || fail "proof temporary root identity changed before publication"
assert_clean_exact_repository "$ROOT" "coordinator script root"
assert_clean_exact_repository "$repository" "candidate source repository"

manifest="$work/proof/manifest.tsv"
{
  printf 'format=bean-local-split-distribution-proof-v1\n'
  printf 'source_sha=%s\n' "$source_sha"
  printf 'source_tree=%s\n' "$source_tree"
  printf 'version=%s\n' "$version"
  printf 'platform=%s\n' "$platform"
  printf \
    'scope=node-distribution-packaged-native-smoke+bitgong-wire+owner-install-dist\n'
  printf 'authority=ADR-0041-LOCAL-ONLY-NOT-REMOTE-NOT-DEPLOYMENT-NOT-D08\n'
  printf 'path\tsha256\n'
  (
    cd "$work/proof"
    find . -type f ! -path './manifest.tsv' -print0 \
      | LC_ALL=C sort -z \
      | while IFS= read -r -d '' path; do
          relative=${path#./}
          printf '%s\t%s\n' "$relative" "$(sha256_file "$path")"
        done
  )
} >"$manifest"

find "$work/proof" -type f -exec chmod 0444 {} +

(
  shopt -s dotglob nullglob
  entries=("$work/proof"/*)
  ((${#entries[@]} > 0)) || fail "distribution proof staging is empty"
  mv "${entries[@]}" "$output/"
)
find "$output" -type f -exec chmod 0444 {} +
find "$output" -type d -exec chmod 0555 {} +
assert_immutable_safe_tree "$output" "published distribution proof"
[[ "$(path_identity "$output")" == "$output_identity" ]] \
  || fail "published output identity changed"

verifier_args=(
  --repository "$repository"
  --bundle "$output"
  --artifact-repository "$artifact_repository"
  --expected-git "$git_executable"
  --expected-bash "$bash_executable"
  --expected-gradle "$gradle"
  --expected-system-tools "$system_tools"
  --expected-java-home "$JAVA_HOME"
  --expected-libsodium "$CARDANO_BEAN_LIBSODIUM"
  --expected-libblst "$CARDANO_BEAN_LIBBLST"
  --expected-libsecp256k1 "$CARDANO_BEAN_LIBSECP256K1"
)
if [[ "$fixture_mode" == 1 ]]; then
  verifier_args=(--allow-fixture "${verifier_args[@]}")
fi
fixture_source_tool_barrier published-verifier
run_bound_source_bash \
  "$ROOT" scripts/architecture/verify-local-split-distribution-proof.sh \
  "${verifier_args[@]}" >/dev/null \
  || fail "published distribution proof failed exact verification"
[[ -d "$work" && ! -L "$work" \
  && "$(path_identity "$work" 2>/dev/null || true)" == "$work_identity" ]] \
  || fail "proof work identity changed before cleanup"
[[ -d "$proof_tmp" && ! -L "$proof_tmp" \
  && "$(path_identity "$proof_tmp" 2>/dev/null || true)" == "$proof_tmp_identity" ]] \
  || fail "proof temporary root identity changed before cleanup"
published=1
trap - EXIT INT TERM HUP
make_tree_removable_no_follow "$work"
rm -rf "$work"
cleanup_system_tool_path
printf 'PASS: produced local split distribution proof: %s\n' "$output"
