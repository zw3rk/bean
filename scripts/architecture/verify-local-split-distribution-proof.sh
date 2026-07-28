#!/usr/bin/env bash
# Verify an immutable local-only distribution proof used by the three-owner split.
set -euo pipefail
LC_ALL=C
LANG=C
export LC_ALL LANG
unset PERL5OPT PERL5LIB PERLLIB PERL_LOCAL_LIB_ROOT PERL_MB_OPT PERL_MM_OPT \
  2>/dev/null || true

script_directory=${BASH_SOURCE[0]%/*}
[[ "$script_directory" != "${BASH_SOURCE[0]}" ]] || script_directory=.
case "${BASH_SOURCE[0]}" in
  /dev/fd/*)
    [[ -n "${BEAN_SPLIT_DESCRIPTOR_ROOT:-}" ]] \
      || { printf 'descriptor-bound coordinator root is missing\n' >&2; exit 1; }
    ROOT=$BEAN_SPLIT_DESCRIPTOR_ROOT
    unset BEAN_SPLIT_DESCRIPTOR_ROOT
    ;;
  *) ROOT=$(cd "$script_directory/../.." && pwd -P) ;;
esac
repository=
bundle=
artifact_repository=
expected_git=
expected_bash=
expected_gradle=
expected_system_tools=
expected_java_home=
expected_libsodium=
expected_libblst=
expected_libsecp256k1=
allow_fixture=0

usage() {
  cat <<'USAGE'
Usage: verify-local-split-distribution-proof.sh \
  [--allow-fixture] \
  --repository CLEAN_GIT_TOP --bundle IMMUTABLE_DISTRIBUTION_PROOF \
  --artifact-repository VERIFIED_ARTIFACT_REPOSITORY \
  --expected-git IMMUTABLE_EXECUTABLE --expected-bash IMMUTABLE_BASH \
  --expected-gradle IMMUTABLE_EXECUTABLE \
  --expected-system-tools IMMUTABLE_COMMAND_PATH_TSV \
  --expected-java-home IMMUTABLE_JDK \
  --expected-libsodium DIRECTORY --expected-libblst DIRECTORY \
  --expected-libsecp256k1 DIRECTORY

This verifies local ADR-0041 machine evidence only. It grants no remote, deployment,
durable-publication, live-system, credential-transfer, or cross-platform authority.
The fixture flag is test-only and must never be used by an acceptance packager.
USAGE
}

fail() {
  printf 'verify-local-split-distribution-proof: %s\n' "$*" >&2
  exit 1
}

while (($#)); do
  case "$1" in
    --allow-fixture) allow_fixture=1 ;;
    --repository) shift; repository=${1-} ;;
    --bundle) shift; bundle=${1-} ;;
    --artifact-repository) shift; artifact_repository=${1-} ;;
    --expected-git) shift; expected_git=${1-} ;;
    --expected-bash) shift; expected_bash=${1-} ;;
    --expected-gradle) shift; expected_gradle=${1-} ;;
    --expected-system-tools) shift; expected_system_tools=${1-} ;;
    --expected-java-home) shift; expected_java_home=${1-} ;;
    --expected-libsodium) shift; expected_libsodium=${1-} ;;
    --expected-libblst) shift; expected_libblst=${1-} ;;
    --expected-libsecp256k1) shift; expected_libsecp256k1=${1-} ;;
    -h|--help) usage; exit 0 ;;
    *) fail "unknown option: $1" ;;
  esac
  shift
done

[[ -n "$repository" ]] || fail "--repository is required"
[[ -n "$bundle" ]] || fail "--bundle is required"
for required in artifact_repository expected_git expected_bash expected_gradle \
  expected_system_tools expected_java_home \
  expected_libsodium expected_libblst expected_libsecp256k1; do
  [[ -n "${!required}" ]] || fail "--${required//_/-} is required"
done

declare -a system_tool_names=()
declare -a system_tool_targets=()

preflight_production_regular_authority() {
  local path=$1
  local label=$2
  ((production_ancestry_required == 1)) || return 0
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
    "$expected_system_tools" "expected system-tool manifest"
  [[ "$expected_system_tools" == /* && -f "$expected_system_tools" \
    && ! -L "$expected_system_tools" && ! -w "$expected_system_tools" ]] \
    || fail "--expected-system-tools must be an immutable absolute regular file"
  local manifest_parent manifest_name manifest_physical
  manifest_parent=${expected_system_tools%/*}
  manifest_name=${expected_system_tools##*/}
  manifest_parent=$(cd "$manifest_parent" && pwd -P) \
    || fail "system-tool manifest parent is unreadable"
  manifest_physical="$manifest_parent/$manifest_name"
  [[ "$expected_system_tools" == "$manifest_physical" ]] \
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
  done <"$expected_system_tools"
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
  ' "$production_ancestry_required" "${system_tool_targets[@]}" \
    || fail "resolved system-tool target or parent is mutable or invalid"
  "$bootstrap_perl" -e '
    use strict;
    use warnings;
    my $path = shift;
    open my $fh, "<:raw", $path or die "cannot read system-tool manifest\n";
    local $/;
    my $bytes = <$fh>;
    exit((defined($bytes) && length($bytes) && substr($bytes, -1) eq "\n") ? 0 : 1);
  ' "$expected_system_tools" \
    || fail "system-tool manifest must end in exactly one newline"
  for command in \
    awk basename cat chmod cmp cp cut diff dirname find grep gzip head install \
    jar ln mkdir mktemp mv perl readlink rm sed sh shasum sort stat tail tar tr \
    uname wc xargs; do
    system_tool_target "$command" >/dev/null
  done

  local bootstrap_parent
  bootstrap_parent=$(cd "${TMPDIR:-/tmp}" && pwd -P) \
    || fail "system-tool bootstrap parent is unreadable"
  verifier_system_tool_path=$(
    "$(system_tool_target mktemp)" -d \
      "$bootstrap_parent/bean-distribution-verifier-tools.XXXXXX"
  ) || fail "private verifier system-tool PATH could not be reserved"
  verifier_system_tool_path=$(cd "$verifier_system_tool_path" && pwd -P)
  verifier_system_tool_parent=${verifier_system_tool_path%/*}
  if "$(system_tool_target stat)" -c '%d:%i' "$verifier_system_tool_path" \
      >/dev/null 2>&1; then
    verifier_system_tool_path_identity=$(
      "$(system_tool_target stat)" -c '%d:%i' "$verifier_system_tool_path"
    )
    verifier_system_tool_parent_identity=$(
      "$(system_tool_target stat)" -c '%d:%i' "$verifier_system_tool_parent"
    )
  else
    verifier_system_tool_path_identity=$(
      "$(system_tool_target stat)" -f '%d:%i' "$verifier_system_tool_path"
    )
    verifier_system_tool_parent_identity=$(
      "$(system_tool_target stat)" -f '%d:%i' "$verifier_system_tool_parent"
    )
  fi

  local index quoted_target shim
  for index in "${!system_tool_names[@]}"; do
    command=${system_tool_names[$index]}
    path=${system_tool_targets[$index]}
    quoted_target=${path//\'/\'\"\'\"\'}
    shim="$verifier_system_tool_path/$command"
    printf '#!%s\nexec '\''%s'\'' "$@"\n' \
      "$(system_tool_target sh)" "$quoted_target" >"$shim"
    "$(system_tool_target chmod)" 0555 "$shim"
  done
  verifier_system_tool_child_tmp="$verifier_system_tool_path/private-tmp"
  "$(system_tool_target mkdir)" "$verifier_system_tool_child_tmp"
  "$(system_tool_target chmod)" 0700 "$verifier_system_tool_child_tmp"
  "$(system_tool_target chmod)" 0555 "$verifier_system_tool_path"
  PATH="$verifier_system_tool_path"
  TMPDIR="$verifier_system_tool_child_tmp"
  export PATH TMPDIR
  hash -r
  for index in "${!system_tool_names[@]}"; do
    [[ "$(command -v "${system_tool_names[$index]}")" == \
      "$verifier_system_tool_path/${system_tool_names[$index]}" ]] \
      || fail "private verifier system-tool PATH activation failed"
  done
}

cleanup_system_tool_path() {
  [[ -n "${verifier_system_tool_path:-}" ]] || return 0
  local preserve_root=${1:-0}
  local chmod_tool rm_tool stat_tool current_path_identity current_parent_identity
  chmod_tool=$(system_tool_target chmod)
  rm_tool=$(system_tool_target rm)
  stat_tool=$(system_tool_target stat)
  if "$stat_tool" -c '%d:%i' "$verifier_system_tool_parent" >/dev/null 2>&1; then
    current_parent_identity=$("$stat_tool" -c '%d:%i' "$verifier_system_tool_parent")
    current_path_identity=$(
      "$stat_tool" -c '%d:%i' "$verifier_system_tool_path" 2>/dev/null || true
    )
  else
    current_parent_identity=$("$stat_tool" -f '%d:%i' "$verifier_system_tool_parent")
    current_path_identity=$(
      "$stat_tool" -f '%d:%i' "$verifier_system_tool_path" 2>/dev/null || true
    )
  fi
  if [[ "$current_parent_identity" != "$verifier_system_tool_parent_identity" \
    || "$current_path_identity" != "$verifier_system_tool_path_identity" ]]; then
    printf '%s\n' \
      'verify-local-split-distribution-proof: system-tool PATH identity changed; replacement retained' \
      >&2
    return 1
  fi
  ((preserve_root == 0)) || return 0
  if [[ -d "$verifier_system_tool_path" && ! -L "$verifier_system_tool_path" ]]; then
    "$chmod_tool" -R u+rwX "$verifier_system_tool_path" 2>/dev/null || true
    "$rm_tool" -rf "$verifier_system_tool_path"
  fi
}

production_ancestry_required=1
ownership_descendant_required=1
ownership_forbidden_uid=
ownership_forbidden_path=
ownership_forbidden_label=
if ((allow_fixture == 1)); then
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
      "distribution proof bundle"|"artifact repository"|"expected JAVA_HOME"|\
      "expected libsodium directory"|"expected blst directory"|\
      "expected secp256k1 directory") ;;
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
  fail "fixture-only forbidden UID cannot be used for a production proof"
elif [[ -n "${BEAN_DIST_PROOF_TEST_FORBIDDEN_PATH:-}" ]]; then
  fail "fixture-only forbidden ownership path cannot be used in production mode"
elif [[ -n "${BEAN_DIST_PROOF_TEST_FORBIDDEN_LABEL:-}" ]]; then
  fail "fixture-only forbidden ownership label cannot be used in production mode"
elif [[ -f "$bundle/manifest.tsv" && ! -L "$bundle/manifest.tsv" ]]; then
  while IFS= read -r bootstrap_manifest_line; do
    [[ "$bootstrap_manifest_line" != "platform=fixture/fixture" ]] \
      || fail "fixture proof requires --allow-fixture"
  done <"$bundle/manifest.tsv"
fi
if ((allow_fixture == 1)) \
  && [[ -n "${BEAN_DIST_PROOF_TEST_SOURCE_CLOSURE_BARRIER:-}" ]]; then
  fixture_verifier_barrier=$BEAN_DIST_PROOF_TEST_SOURCE_CLOSURE_BARRIER
  [[ "$fixture_verifier_barrier" == /* && -d "$fixture_verifier_barrier" \
    && ! -L "$fixture_verifier_barrier" ]] \
    || fail "fixture verifier barrier must be an absolute directory"
  : >"$fixture_verifier_barrier/verifier-entry.ready"
  while [[ ! -f "$fixture_verifier_barrier/verifier-entry.release" ]]; do
    :
  done
fi
bootstrap_system_tool_authority
cleanup_bootstrap_system_tool_path() {
  local cleanup_status=$?
  trap - EXIT
  if ! cleanup_system_tool_path && [[ "$cleanup_status" == 0 ]]; then
    cleanup_status=1
  fi
  exit "$cleanup_status"
}
trap cleanup_bootstrap_system_tool_path EXIT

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

canonical_git_top() {
  local path=$1
  local label=$2
  path=$(canonical_directory "$path" "$label")
  local top
  top=$("$expected_git" -C "$path" rev-parse --show-toplevel 2>/dev/null) \
    || fail "$label is not a readable Git worktree"
  top=$(cd "$top" && pwd -P)
  [[ "$path" == "$top" ]] || fail "$label must name its true Git top-level"
  printf '%s\n' "$path"
}

canonical_git_common_directory() {
  local repository_root=$1
  local label=$2
  local common
  common=$("$expected_git" -C "$repository_root" rev-parse --git-common-dir 2>/dev/null) \
    || fail "$label Git common directory is unreadable"
  case "$common" in
    /*) ;;
    *) common="$repository_root/$common" ;;
  esac
  canonical_directory "$common" "$label Git common directory"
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

canonical_file() {
  local path=$1
  local label=$2
  LC_ALL=C perl -e 'exit($ARGV[0] =~ /[\x00-\x1f\x7f=]/ ? 1 : 0)' "$path" \
    || fail "$label path contains a forbidden byte"
  [[ "$path" == /* && -f "$path" && ! -L "$path" ]] \
    || fail "$label must be an absolute existing non-symlink regular file"
  local parent name
  parent=$(canonical_directory "${path%/*}" "$label parent")
  name=${path##*/}
  [[ "$path" == "$parent/$name" ]] || fail "$label must be canonical"
  printf '%s\n' "$path"
}

canonical_executable() {
  local path=$1
  local label=$2
  path=$(canonical_file "$path" "$label")
  [[ -x "$path" ]] || fail "$label must be executable"
  printf '%s\n' "$path"
}

canonical_followed_file() {
  local path=$1
  local label=$2
  local resolved
  resolved=$(perl -MCwd=abs_path -e '
    my $path = abs_path(shift);
    defined($path) or exit 1;
    print $path;
  ' "$path") || fail "$label cannot be resolved"
  canonical_file "$resolved" "$label"
}

assert_production_immutable_ancestry() {
  local path=$1
  local label=$2
  ((production_ancestry_required == 1)) || return 0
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

git_internal_path() {
  local repository_root=$1
  local relative=$2
  local label=$3
  local path
  path=$("$expected_git" -C "$repository_root" rev-parse --git-path "$relative" 2>/dev/null) \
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
    "$expected_git" --no-replace-objects -C "$repository_root" \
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
  if "$expected_git" --no-replace-objects -C "$repository_root" \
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
  if "$expected_git" --no-replace-objects -C "$path" \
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
    "$expected_git" --no-replace-objects -C "$path" rev-parse --git-dir 2>/dev/null
  ) || fail "$label Git directory is unreadable"
  case "$git_dir" in
    /*) ;;
    *) git_dir="$path/$git_dir" ;;
  esac
  git_dir=$(canonical_directory "$git_dir" "$label Git directory")
  common=$(canonical_git_common_directory "$path" "$label")

  replacement=$(
    "$expected_git" --no-replace-objects -C "$path" \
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
  if "$expected_git" --no-replace-objects -C "$path" config --get-regexp \
    '^(extensions\.partialclone|remote\..*\.(promisor|partialclonefilter))$' \
    >/dev/null 2>&1; then
    fail "$label contains promisor or partial-clone configuration"
  fi
  for promisor_marker in "$common"/objects/pack/*.promisor; do
    if [[ -e "$promisor_marker" || -L "$promisor_marker" ]]; then
      fail "$label contains promisor or partial-clone configuration"
    fi
  done
  if "$expected_git" --no-replace-objects -C "$path" config --get-regexp \
    '^(core\.fsmonitor|core\.fsmonitorhookversion)$' >/dev/null 2>&1; then
    fail "$label contains fsmonitor configuration"
  fi

  index=$(git_internal_path "$path" index "$label Git index")
  index=$(canonical_file "$index" "$label Git index")
  object_format=$(
    "$expected_git" --no-replace-objects -C "$path" \
      rev-parse --show-object-format 2>/dev/null
  ) || fail "$label object format is unreadable"
  assert_no_fsmonitor_index_extension "$index" "$object_format" "$label"
  if "$expected_git" --no-replace-objects -C "$path" ls-files -v -z \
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
    "$expected_git" --no-replace-objects -C "$path" \
      rev-parse --verify "HEAD^{commit}" 2>/dev/null
  ) || fail "$label has no readable raw HEAD"
  [[ "$raw_sha" == "$expected_sha" ]] || fail "$label HEAD differs from source SHA"
  raw_tree=$(
    "$expected_git" --no-replace-objects -C "$path" \
      rev-parse --verify "$expected_sha^{tree}" 2>/dev/null
  ) || fail "$label has no readable raw source tree"
  "$expected_git" --no-replace-objects -C "$path" \
    diff-index --cached --quiet "$expected_sha" -- \
    || fail "$label index differs from the raw source tree"
  "$expected_git" --no-replace-objects -C "$path" \
    diff-files --quiet --ignore-submodules=none -- \
    || fail "$label tracked working bytes or modes differ from the raw source tree"
  assert_raw_tracked_worktree \
    "$path" "$expected_sha" "$object_format" "$label"
  [[ -z $("$expected_git" -C "$path" status --porcelain=v1 --untracked-files=all) ]] \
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

path_identity() {
  if stat -c '%d:%i' "$1" >/dev/null 2>&1; then
    stat -c '%d:%i' "$1"
  else
    stat -f '%d:%i' "$1"
  fi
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
      [[ "$(path_identity "${roots[$left]}")" != \
        "$(path_identity "${roots[$right]}")" ]] \
        || fail "$label must have distinct filesystem identities"
    done
  done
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
  local left_ids="$runtime_tmp/inodes-left.$$"
  local right_ids="$runtime_tmp/inodes-right.$$"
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

entry_links() {
  if stat -c '%h' "$1" >/dev/null 2>&1; then
    stat -c '%h' "$1"
  else
    stat -f '%l' "$1"
  fi
}

assert_immutable_file() {
  local path=$1
  local label=$2
  local mode
  mode=$(entry_mode "$path")
  (( (8#$mode & 8#222) == 0 )) || fail "$label must be immutable"
  [[ $(entry_links "$path") == 1 ]] || fail "$label must not be a hard link"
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

sha256_file() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sha256sum "$1" | awk '{print $1}'
  fi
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

write_verifier_git_path_authority() {
  local destination=$1
  printf 'role\tpath\tidentity\tmode\tsha256\ttarget\n' >"$destination"
  printf 'git_path_directory\t%s\t%s\t%s\t-\t-\n' \
    "$verifier_git_path_directory" \
    "$(path_identity "$verifier_git_path_directory")" \
    "$(entry_mode "$verifier_git_path_directory")" >>"$destination"
  printf 'git_path_executable\t%s\t%s\t%s\t%s\t%s\n' \
    "$verifier_git_path_executable" \
    "$(path_identity "$verifier_git_path_executable")" \
    "$(entry_mode "$verifier_git_path_executable")" \
    "$(sha256_file "$verifier_git_path_executable")" "$expected_git" \
    >>"$destination"
  printf 'bash_path_executable\t%s\t%s\t%s\t%s\t%s\n' \
    "$verifier_bash_path_executable" \
    "$(path_identity "$verifier_bash_path_executable")" \
    "$(entry_mode "$verifier_bash_path_executable")" \
    "$(sha256_file "$verifier_bash_path_executable")" "$expected_bash" \
    >>"$destination"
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
    [[ -f "$resolved" && ! -L "$resolved" && -x "$resolved" \
      && ! -w "$resolved" ]] \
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
    shim="$verifier_system_tool_path/${system_tool_names[$index]}"
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' \
      "${system_tool_names[$index]}" "$shim" "$(path_identity "$shim")" \
      "$(entry_mode "$shim")" "$(sha256_file "$shim")" \
      "${system_tool_targets[$index]}" >>"$destination"
  done
}

assert_verifier_runtime_root_identity() {
  local label=$1
  [[ -d "$runtime_tmp_parent" && ! -L "$runtime_tmp_parent" \
    && "$(path_identity "$runtime_tmp_parent" 2>/dev/null || true)" == \
      "$runtime_tmp_parent_identity" \
    && -d "$runtime_tmp" && ! -L "$runtime_tmp" \
    && "$(path_identity "$runtime_tmp" 2>/dev/null || true)" == \
      "$runtime_tmp_identity" ]] \
    || fail "runtime verification root identity changed during $label"
}

assert_verifier_git_path_authority() {
  local label=$1
  local observed="$runtime_tmp/git-path-authority-observed.tsv"
  local system_observed="$runtime_tmp/system-tool-shims-observed.tsv"
  local target_observed="$runtime_tmp/system-tools-observed.tsv"
  assert_verifier_runtime_root_identity "$label"
  write_verifier_git_path_authority "$observed"
  cmp -s "$verifier_git_path_authority_baseline" "$observed" \
    || fail "verifier Git PATH authority changed during $label"
  rm -f "$observed"
  write_system_tool_shim_authority "$system_observed"
  cmp -s "$verifier_system_tool_shim_baseline" "$system_observed" \
    || fail "verifier system-tool PATH authority changed during $label"
  rm -f "$system_observed"
  write_system_tools_authority "$target_observed"
  cmp -s "$verifier_system_tools_baseline" "$target_observed" \
    || fail "verifier system-tool target authority changed during $label"
  rm -f "$target_observed"
  [[ "$(command -v git)" == "$verifier_git_path_executable" ]] \
    || fail "verifier Git PATH authority was bypassed during $label"
  [[ "$(command -v bash)" == "$verifier_bash_path_executable" ]] \
    || fail "verifier privileged Bash PATH authority was bypassed during $label"
}

activate_verifier_git_path_authority() {
  verifier_git_path_directory="$verifier_system_tool_path"
  verifier_git_path_executable="$verifier_git_path_directory/git"
  verifier_bash_path_executable="$verifier_git_path_directory/bash"
  "$(system_tool_target chmod)" 0755 "$verifier_git_path_directory"
  write_git_path_shim "$expected_git" "$verifier_git_path_executable"
  write_privileged_bash_path_shim \
    "$expected_bash" "$verifier_bash_path_executable"
  chmod 0555 "$verifier_git_path_executable" \
    "$verifier_bash_path_executable" "$verifier_git_path_directory"
  assert_immutable_file "$verifier_git_path_executable" "verifier Git PATH shim"
  assert_immutable_file "$verifier_bash_path_executable" \
    "verifier Bash PATH shim"
  [[ -x "$verifier_git_path_executable" ]] \
    || fail "verifier Git PATH shim must be executable"

  sanitize_git_environment
  PATH="$verifier_git_path_directory:$PATH"
  export PATH
  hash -r
  [[ "$(command -v git)" == "$verifier_git_path_executable" ]] \
    || fail "private verifier Git PATH authority could not be activated"
  [[ "$(git --version)" == "$("$expected_git" --version)" ]] \
    || fail "private verifier Git PATH authority does not execute expected Git"
  [[ "$(command -v bash)" == "$verifier_bash_path_executable" ]] \
    || fail "private verifier Bash PATH authority could not be activated"
  verifier_git_path_authority_baseline="$runtime_tmp/git-path-authority-baseline.tsv"
  write_verifier_git_path_authority "$verifier_git_path_authority_baseline"
  verifier_system_tool_shim_baseline="$runtime_tmp/system-tool-shims-baseline.tsv"
  write_system_tool_shim_authority "$verifier_system_tool_shim_baseline"
  verifier_system_tools_baseline="$runtime_tmp/system-tools-baseline.tsv"
  write_system_tools_authority "$verifier_system_tools_baseline"
  assert_verifier_git_path_authority "initialization"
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
      "$expected_git" --no-replace-objects -C "$source_repository" \
        ls-tree "$source_sha" -- "$relative"
    )
    [[ "$git_type" == blob && "$git_mode" == 100755 \
      && "$tree_relative" == "$relative" ]] \
      || fail "execution source-tool closure entry is not a committed executable: $relative"
    mkdir -p "${snapshot%/*}"
    "$expected_git" --no-replace-objects -C "$source_repository" \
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

run_bound_verifier_source_bash() {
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
    "$expected_bash" --noprofile --norc -p \
      "/dev/fd/$descriptor" "$@"
}

write_runtime_environment_expected() {
  local destination=$1
  {
    printf 'variable\tstate\tvalue\n'
    printf 'JAVA_HOME\tset\t%s\n' "$expected_java_home"
    printf 'JDK25\tset\t%s\n' "$expected_java_home"
    for variable in \
      JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS GRADLE_OPTS JAVA_OPTS \
      DEFAULT_JVM_OPTS CLASSPATH GRADLE_HOME GRADLE_USER_HOME BASH_ENV ENV \
      PERL5OPT PERL5LIB PERLLIB PERL_LOCAL_LIB_ROOT PERL_MB_OPT PERL_MM_OPT; do
      printf '%s\tunset\t-\n' "$variable"
    done
    printf 'ORG_GRADLE_PROJECT_*\tabsent\t-\n'
  } >"$destination"
}

sanitize_git_environment
sanitize_runtime_injection_environment
expected_git=$(canonical_executable "$expected_git" "expected Git executable")
expected_bash=$(canonical_executable "$expected_bash" "expected Bash executable")
expected_gradle=$(canonical_executable "$expected_gradle" "expected Gradle executable")
expected_system_tools=$(
  canonical_file "$expected_system_tools" "expected system-tool manifest"
)
ROOT=$(canonical_git_top "$ROOT" "verifier script root")
repository=$(canonical_git_top "$repository" "repository")
bundle=$(canonical_directory "$bundle" "distribution proof bundle")
artifact_repository=$(canonical_directory "$artifact_repository" "artifact repository")
expected_java_home=$(canonical_directory "$expected_java_home" "expected JAVA_HOME")
expected_libsodium=$(canonical_directory "$expected_libsodium" "expected libsodium directory")
expected_libblst=$(canonical_directory "$expected_libblst" "expected blst directory")
expected_libsecp256k1=$(
  canonical_directory "$expected_libsecp256k1" "expected secp256k1 directory"
)
assert_immutable_file "$expected_system_tools" "expected system-tool manifest"
for production_authority in \
  "$bundle:distribution proof bundle" \
  "$artifact_repository:artifact repository" \
  "$expected_git:expected Git executable" \
  "$expected_bash:expected Bash executable" \
  "$expected_gradle:expected Gradle executable" \
  "$expected_system_tools:expected system-tool manifest" \
  "$expected_java_home:expected JAVA_HOME" \
  "$expected_libsodium:expected libsodium directory" \
  "$expected_libblst:expected blst directory" \
  "$expected_libsecp256k1:expected secp256k1 directory"; do
  assert_production_immutable_ancestry \
    "${production_authority%%:*}" "${production_authority#*:}"
done
for system_tool_target_path in "${system_tool_targets[@]}"; do
  assert_production_immutable_ancestry \
    "$system_tool_target_path" "system-tool target"
done
for production_tree in \
  "$bundle:distribution proof bundle" \
  "$artifact_repository:artifact repository" \
  "$expected_java_home:expected JAVA_HOME" \
  "$expected_libsodium:expected libsodium directory" \
  "$expected_libblst:expected blst directory" \
  "$expected_libsecp256k1:expected secp256k1 directory"; do
  assert_production_no_caller_owned_descendants \
    "${production_tree%%:*}" "${production_tree#*:}"
done
JAVA_HOME="$expected_java_home"
JDK25="$expected_java_home"
export JAVA_HOME JDK25
case "$repository" in
  "$ROOT"|"$ROOT"/*) fail "verifier and candidate source repositories must be disjoint" ;;
esac
case "$ROOT" in
  "$repository"/*) fail "verifier and candidate source repositories must be disjoint" ;;
esac
[[ "$(path_identity "$ROOT")" != "$(path_identity "$repository")" ]] \
  || fail "verifier and candidate source repositories must have distinct identities"
assert_pairwise_disjoint_paths "proof roots" \
  "$ROOT" "$repository" "$bundle" "$artifact_repository" \
  "$expected_git" "$expected_bash" "$expected_gradle" "$expected_system_tools" \
  "$verifier_system_tool_path" "$expected_java_home" \
  "$expected_libsodium" "$expected_libblst" "$expected_libsecp256k1"
for system_tool_target_path in "${system_tool_targets[@]}"; do
  [[ -x "$system_tool_target_path" && ! -w "$system_tool_target_path" ]] \
    || fail "expected system-tool target must be executable"
  for proof_root in \
    "$ROOT" "$repository" "$bundle" "$artifact_repository" \
    "$expected_system_tools" "$verifier_system_tool_path"; do
    if path_contains "$proof_root" "$system_tool_target_path" \
      || path_contains "$system_tool_target_path" "$proof_root"; then
      fail "system-tool target overlaps proof root: $system_tool_target_path <> $proof_root"
    fi
  done
done

coordinator_git_common=$(
  canonical_git_common_directory "$ROOT" "verifier coordinator repository"
)
source_git_common=$(
  canonical_git_common_directory "$repository" "verifier candidate repository"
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
    "verifier coordinator Git object store"
)
source_git_objects=$(
  canonical_directory "$source_git_common/objects" \
    "verifier candidate Git object store"
)

runtime_tmp_parent=$(
  perl -MCwd=abs_path -e '
    my $path = abs_path(shift);
    defined($path) or exit 1;
    print $path;
  ' "${TMPDIR:-/tmp}"
) || fail "runtime verification temporary parent cannot be resolved"
runtime_tmp_parent=$(
  canonical_directory "$runtime_tmp_parent" "runtime verification temporary parent"
)
runtime_tmp_parent_identity=$(path_identity "$runtime_tmp_parent")
runtime_tmp=$(mktemp -d "$runtime_tmp_parent/bean-distribution-runtime-verify.XXXXXX")
runtime_tmp_identity=$(path_identity "$runtime_tmp")
runtime_child_tmp="$runtime_tmp/private-tmp"
mkdir "$runtime_child_tmp"
chmod 0700 "$runtime_child_tmp"
TMPDIR="$runtime_child_tmp"
export TMPDIR
assert_pairwise_disjoint_paths "runtime verification and proof roots" \
  "$runtime_tmp" "$ROOT" "$repository" "$bundle" "$artifact_repository" \
  "$expected_git" "$expected_bash" "$expected_gradle" "$expected_system_tools" \
  "$expected_java_home" "$expected_libsodium" "$expected_libblst" \
  "$expected_libsecp256k1"
cleanup_runtime_tmp() {
  local cleanup_status=$?
  local runtime_root_matched=1
  trap - EXIT INT TERM HUP
  if [[ -d "$runtime_tmp_parent" && ! -L "$runtime_tmp_parent" \
    && "$(path_identity "$runtime_tmp_parent" 2>/dev/null || true)" == \
      "$runtime_tmp_parent_identity" \
    && -d "$runtime_tmp" && ! -L "$runtime_tmp" \
    && "$(path_identity "$runtime_tmp" 2>/dev/null || true)" == \
      "$runtime_tmp_identity" ]]; then
    make_tree_removable_no_follow "$runtime_tmp"
    rm -rf "$runtime_tmp"
  else
    runtime_root_matched=0
    printf '%s\n' \
      'verify-local-split-distribution-proof: runtime verification root identity changed; replacement retained' \
      >&2
    if [[ "$cleanup_status" == 0 ]]; then
      cleanup_status=1
    fi
  fi
  if ! cleanup_system_tool_path "$((runtime_root_matched == 0))" \
    && [[ "$cleanup_status" == 0 ]]; then
    cleanup_status=1
  fi
  exit "$cleanup_status"
}
trap cleanup_runtime_tmp EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP
activate_verifier_git_path_authority
assert_no_shared_regular_inodes \
  "$ROOT" "$repository" "coordinator and candidate source repositories"
assert_no_shared_regular_inodes \
  "$coordinator_git_objects" "$source_git_objects" \
  "coordinator and candidate Git object stores"

source_sha=$(
  "$expected_git" --no-replace-objects -C "$repository" \
    rev-parse --verify "HEAD^{commit}" 2>/dev/null
) \
  || fail "repository has no readable HEAD"
source_tree=$(
  "$expected_git" --no-replace-objects -C "$repository" \
    rev-parse --verify "$source_sha^{tree}" 2>/dev/null
) \
  || fail "repository has no readable HEAD tree"
candidate_authority=$(
  assert_exact_repository_authority \
    "$repository" "candidate source repository" "$source_sha"
)
root_sha=$(
  "$expected_git" --no-replace-objects -C "$ROOT" \
    rev-parse --verify "HEAD^{commit}" 2>/dev/null
) \
  || fail "verifier script root has no readable HEAD"
[[ "$root_sha" == "$source_sha" ]] \
  || fail "verifier script root HEAD differs from repository HEAD"
coordinator_authority=$(
  assert_exact_repository_authority \
    "$ROOT" "coordinator script root" "$source_sha"
)
source_authority_live="$runtime_tmp/source-authority-live.tsv"
{
  printf 'role\troot\tidentity\traw_commit\traw_tree\tindex_sha256\tgit_metadata_sha256\tgit_objects_sha256\ttracked_state\n'
  printf 'coordinator\t%s\t%s\t%s\traw-tree-byte-mode-exact\n' \
    "$ROOT" "$(path_identity "$ROOT")" "$coordinator_authority"
  printf 'candidate\t%s\t%s\t%s\traw-tree-byte-mode-exact\n' \
    "$repository" "$(path_identity "$repository")" "$candidate_authority"
} >"$source_authority_live"

execution_source_tool_snapshot_root="$runtime_tmp/execution-source-tools"
execution_source_tool_expected="$runtime_tmp/execution-source-tools-expected.tsv"
snapshot_execution_source_tool_closure \
  "$repository" "$execution_source_tool_snapshot_root" \
  "$execution_source_tool_expected"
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

root_verifier="$ROOT/scripts/architecture/verify-local-split-distribution-proof.sh"
committed_verifier="$repository/scripts/architecture/verify-local-split-distribution-proof.sh"
root_owner_verifier="$ROOT/scripts/architecture/verify-owner-cold-proof-bundle.sh"
committed_owner_verifier="$repository/scripts/architecture/verify-owner-cold-proof-bundle.sh"
root_artifact_verifier="$ROOT/scripts/verify-local-artifact-repository.sh"
committed_artifact_verifier="$repository/scripts/verify-local-artifact-repository.sh"
for path in \
  "$root_verifier" "$committed_verifier" \
  "$root_owner_verifier" "$committed_owner_verifier" \
  "$root_artifact_verifier" "$committed_artifact_verifier"; do
  [[ -x "$path" && -f "$path" && ! -L "$path" ]] \
    || fail "a source-bound verifier is absent, non-executable, or a symlink"
done
[[ $(sha256_file "$root_verifier") == "$(sha256_file "$committed_verifier")" ]] \
  || fail "committed distribution verifier differs from the executing verifier"
[[ $(sha256_file "$root_owner_verifier") == \
  "$(sha256_file "$committed_owner_verifier")" ]] \
  || fail "committed owner verifier differs from the executing verifier"
[[ $(sha256_file "$root_artifact_verifier") == \
  "$(sha256_file "$committed_artifact_verifier")" ]] \
  || fail "committed artifact verifier differs from the executing verifier"

case "$(uname -s)" in
  Darwin) runtime_extension=dylib ;;
  Linux) runtime_extension=so ;;
  *) fail "unsupported runtime-tool OS" ;;
esac
expected_java=$(
  canonical_followed_file "$expected_java_home/bin/java" "expected Java executable"
)
expected_release=$(canonical_file "$expected_java_home/release" "expected JDK release")
expected_sodium=$(resolve_runtime_library \
  "$expected_libsodium" "libsodium.$runtime_extension" "expected libsodium runtime")
expected_blst=$(resolve_runtime_library \
  "$expected_libblst" "libblst.$runtime_extension" "expected blst runtime")
expected_secp=$(resolve_runtime_library \
  "$expected_libsecp256k1" "libsecp256k1.$runtime_extension" \
  "expected secp256k1 runtime")
for selected_native in \
  "$expected_libsodium:$expected_sodium:expected libsodium runtime" \
  "$expected_libblst:$expected_blst:expected blst runtime" \
  "$expected_libsecp256k1:$expected_secp:expected secp256k1 runtime"; do
  native_directory=${selected_native%%:*}
  native_remainder=${selected_native#*:}
  native_library=${native_remainder%%:*}
  native_label=${native_remainder#*:}
  path_contains "$native_directory" "$native_library" \
    || fail "$native_label resolves outside its pinned native-library directory"
  assert_production_immutable_ancestry "$native_library" "$native_label"
done
for runtime_file in \
  "$expected_git" "$expected_bash" "$expected_gradle" "$expected_java" "$expected_release" \
  "$expected_sodium" "$expected_blst" "$expected_secp"; do
  assert_immutable_file "$runtime_file" "expected runtime authority file"
done
gradle_version=$(
  GRADLE_USER_HOME="$runtime_tmp/gradle-version-cache-initial" \
    "$expected_gradle" --version \
      "-Dorg.gradle.java.home=$expected_java_home" \
      "-Dorg.gradle.java.installations.paths=$expected_java_home" \
      -Dorg.gradle.java.installations.auto-detect=false \
      2>/dev/null \
    | awk '/^Gradle / && !seen { version = $2; seen = 1 } END { if (seen) print version }'
)
assert_verifier_runtime_root_identity "initial Gradle version observation"
assert_verifier_git_path_authority "initial Gradle version observation"
[[ "$gradle_version" == 9.4.1 ]] || fail "expected Gradle 9.4.1"
java_version=$(sed -n 's/^JAVA_VERSION="\(.*\)"$/\1/p' "$expected_release")
[[ -n "$java_version" ]] || fail "expected JDK release omits JAVA_VERSION"
write_runtime_expected() {
  local destination=$1
  local observed_gradle_version=$2
  {
    printf 'role\tpath\tidentity\tmode\tsha256\tobservation\n'
    printf 'git_executable\t%s\t%s\t%s\t%s\tgit-version:%s\n' \
      "$expected_git" "$(path_identity "$expected_git")" \
      "$(entry_mode "$expected_git")" "$(sha256_file "$expected_git")" \
      "$("$expected_git" --version | sed 's/^git version //')"
    printf 'bash_executable\t%s\t%s\t%s\t%s\tbash-version:%s\n' \
      "$expected_bash" "$(path_identity "$expected_bash")" \
      "$(entry_mode "$expected_bash")" "$(sha256_file "$expected_bash")" \
      "$("$expected_bash" --noprofile --norc -p -c \
        'printf "%s" "${BASH_VERSION%%(*}"')"
    printf 'gradle_executable\t%s\t%s\t%s\t%s\tgradle-version:%s\n' \
      "$expected_gradle" "$(path_identity "$expected_gradle")" \
      "$(entry_mode "$expected_gradle")" "$(sha256_file "$expected_gradle")" \
      "$observed_gradle_version"
    for role_path in \
      "java_executable:$expected_java" "jdk_release:$expected_release"; do
      role=${role_path%%:*}
      runtime_path=${role_path#*:}
      printf '%s\t%s\t%s\t%s\t%s\tjdk-release-java-version:%s\n' \
        "$role" "$runtime_path" "$(path_identity "$runtime_path")" \
        "$(entry_mode "$runtime_path")" "$(sha256_file "$runtime_path")" \
        "$java_version"
    done
    for role_path in \
      "libsodium_library:$expected_sodium" \
      "libblst_library:$expected_blst" \
      "libsecp256k1_library:$expected_secp"; do
      role=${role_path%%:*}
      runtime_path=${role_path#*:}
      printf '%s\t%s\t%s\t%s\t%s\tcontent-addressed-packaged-input\n' \
        "$role" "$runtime_path" "$(path_identity "$runtime_path")" \
        "$(entry_mode "$runtime_path")" "$(sha256_file "$runtime_path")"
    done
  } >"$destination"
}

runtime_expected="$runtime_tmp/runtime-tools-initial.tsv"
write_runtime_expected "$runtime_expected" "$gradle_version"
jdk_closure_expected="$runtime_tmp/jdk-closure-expected.tsv"
write_jdk_closure_authority "$expected_java_home" "$jdk_closure_expected"
runtime_environment_expected="$runtime_tmp/runtime-environment-expected.tsv"
write_runtime_environment_expected "$runtime_environment_expected"
system_tools_expected="$runtime_tmp/system-tools-expected.tsv"
write_system_tools_authority "$system_tools_expected"
assert_verifier_runtime_root_identity "initial runtime authority capture"
assert_verifier_git_path_authority "initial runtime authority capture"

validation_file="$runtime_tmp/validation.out"
if LC_ALL=C perl -MDigest::SHA=sha256_hex -MFile::Find -MJSON::PP - \
    "$bundle" "$repository" "$source_sha" "$source_tree" "$allow_fixture" \
    "$ROOT" "$artifact_repository" "$runtime_expected" \
    "$jdk_closure_expected" "$runtime_environment_expected" \
    "$source_authority_live" "$expected_java_home" \
    "$system_tools_expected" "$execution_source_tool_expected" \
    "$(path_identity "$bundle")" "$(path_identity "$artifact_repository")" \
    "$coordinator_git_common" "$source_git_common" \
    "$coordinator_git_objects" "$source_git_objects" \
    >"$validation_file" <<'PERL'
use strict;
use warnings;
use Digest::SHA qw(sha256_hex);
use File::Find;
use JSON::PP;

my (
  $bundle, $repository, $source_sha, $source_tree, $allow_fixture,
  $coordinator_repository, $artifact_repository, $runtime_expected,
  $jdk_closure_expected, $runtime_environment_expected,
  $source_authority_live, $expected_java_home,
  $system_tools_expected, $execution_source_tool_expected,
  $bundle_identity, $artifact_repository_identity,
  $coordinator_git_common, $source_git_common,
  $coordinator_git_objects, $source_git_objects
) = @ARGV;

sub slurp {
  my ($path, $label) = @_;
  open my $fh, "<:raw", $path or die "cannot read $label: $!\n";
  local $/;
  my $bytes = <$fh>;
  close $fh or die "cannot close $label: $!\n";
  return $bytes;
}

sub safe_text {
  my ($bytes, $label) = @_;
  die "$label must have exactly one final newline\n"
    unless defined($bytes) && $bytes =~ /\n\z/ && $bytes !~ /\n\n\z/;
  die "$label contains a forbidden control byte\n"
    if $bytes =~ /[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/ || index($bytes, "\r") >= 0;
}

sub safe_path {
  my ($path, $label) = @_;
  die "$label contains an unsafe path: $path\n"
    unless length($path)
      && $path !~ m{\A/}
      && $path ne "."
      && $path ne ".."
      && $path !~ m{\A\.\./}
      && $path !~ m{/\.\.(?:/|\z)}
      && $path !~ m{//}
      && $path !~ m{/\z}
      && $path =~ /\A[A-Za-z0-9._\/-]+\z/;
}

sub safe_tree_path {
  my ($path, $label) = @_;
  die "$label contains an unsafe tree path\n"
    unless length($path)
      && $path !~ /[\x00-\x1f\x7f]/
      && $path !~ m{\A/}
      && $path ne "."
      && $path ne ".."
      && $path !~ m{\A\.\./}
      && $path !~ m{/\.\.(?:/|\z)}
      && $path !~ m{//}
      && $path !~ m{/\z};
}

sub parse_properties {
  my ($path, $label, @keys) = @_;
  my $bytes = slurp($path, $label);
  safe_text($bytes, $label);
  my @line = split /\n/, $bytes;
  die "$label is malformed\n" unless @line == @keys;
  my %value;
  for my $index (0 .. $#keys) {
    my ($key, $entry) = split /=/, $line[$index], 2;
    die "$label is malformed\n"
      unless defined($entry)
        && $key eq $keys[$index]
        && length($entry)
        && index($entry, "=") < 0;
    $value{$key} = $entry;
  }
  return \%value;
}

sub parse_tree_ledger {
  my ($path, $label) = @_;
  my $bytes = slurp($path, $label);
  safe_text($bytes, $label);
  my @line = split /\n/, $bytes;
  die "$label has the wrong tree-ledger header\n"
    unless @line && shift(@line) eq "type\tmode\tpath\tsize\tsha256";
  die "$label tree ledger has no entries\n" unless @line;
  my (%entry, @order);
  for my $line (@line) {
    my ($type, $mode, $relative, $size, $sha, @extra) = split /\t/, $line, -1;
    die "$label tree-ledger row is malformed\n"
      unless !@extra
        && defined($sha)
        && ($type eq "directory" || $type eq "file")
        && $mode =~ /\A[0-7]{4}\z/
        && $size =~ /\A(?:0|[1-9][0-9]*)\z/;
    safe_tree_path($relative, $label);
    die "$label repeats tree path: $relative\n" if exists $entry{$relative};
    if ($type eq "directory") {
      die "$label directory row is malformed: $relative\n"
        unless $size eq "0" && $sha eq "-";
    } else {
      die "$label file row is malformed: $relative\n"
        unless $sha =~ /\A[0-9a-f]{64}\z/;
    }
    $entry{$relative} = {
      type => $type,
      mode => $mode,
      size => $size,
      sha => $sha,
    };
    push @order, $relative;
  }
  die "$label tree paths are not strictly sorted\n"
    unless join("\0", @order) eq join("\0", sort @order);
  for my $relative (keys %entry) {
    my $parent = $relative;
    while ($parent =~ s{/[^/]+\z}{}) {
      die "$label omits parent directory: $parent\n"
        unless exists($entry{$parent}) && $entry{$parent}{type} eq "directory";
    }
  }
  return (\%entry, $bytes);
}

sub require_terminal_log {
  my ($payload, $bundle, $relative, $label, $terminal) = @_;
  die "distribution proof omits required execution log: $relative\n"
    unless exists $payload->{$relative};
  my $bytes = slurp("$bundle/$relative", $label);
  safe_text($bytes, $label);
  my $prefix = $bytes;
  $prefix =~ s/\Q$terminal\E\n\z//;
  die "$label terminal marker mismatch\n"
    unless $bytes =~ /\Q$terminal\E\n\z/
      && $prefix =~ /[^\s]/;
}

sub parse_contents_ledger {
  my ($bytes, $label) = @_;
  safe_text($bytes, $label);
  my @line = split /\n/, $bytes;
  die "$label header mismatch\n"
    unless @line && shift(@line) eq "path\tsha256\tmode\tsize";
  die "$label has no entries\n" unless @line;
  my (%entry, @order);
  for my $line (@line) {
    my ($path, $sha, $mode, $size, @extra) = split /\t/, $line, -1;
    die "$label row is malformed\n"
      unless !@extra
        && defined($size)
        && $sha =~ /\A[0-9a-f]{64}\z/
        && $mode =~ /\A[0-7]{4}\z/
        && $size =~ /\A(?:0|[1-9][0-9]*)\z/;
    safe_tree_path($path, $label);
    die "$label repeats path: $path\n" if exists $entry{$path};
    $entry{$path} = { sha => $sha, mode => $mode, size => $size };
    push @order, $path;
  }
  die "$label paths are not strictly sorted\n"
    unless join("\0", @order) eq join("\0", sort @order);
  return \%entry;
}

my @manifest_key = qw(
  format source_sha source_tree version platform scope authority
);
my $manifest_bytes = slurp("$bundle/manifest.tsv", "distribution proof manifest");
safe_text($manifest_bytes, "distribution proof manifest");
my @manifest_line = split /\n/, $manifest_bytes;
die "distribution proof manifest is truncated\n"
  unless @manifest_line >= @manifest_key + 2;
my %manifest;
for my $index (0 .. $#manifest_key) {
  my ($key, $value) = split /=/, $manifest_line[$index], 2;
  die "distribution proof manifest metadata is malformed\n"
    unless defined($value)
      && $key eq $manifest_key[$index]
      && length($value)
      && index($value, "=") < 0;
  $manifest{$key} = $value;
}
die "distribution proof manifest format mismatch\n"
  unless $manifest{format} eq "bean-local-split-distribution-proof-v1";
die "bundle source SHA differs from repository HEAD\n"
  unless $manifest{source_sha} eq $source_sha;
die "bundle source tree differs from repository HEAD tree\n"
  unless $manifest{source_tree} eq $source_tree;
die "distribution proof version mismatch\n"
  unless $manifest{version} eq "0.1.0-cut." . substr($source_sha, 0, 12);
die "distribution proof platform is malformed\n"
  unless $manifest{platform} =~ /\A(?:darwin|linux|fixture)\/(?:aarch64|x86_64|fixture)\z/;
die "distribution proof scope mismatch\n"
  unless $manifest{scope}
    eq "node-distribution-packaged-native-smoke+bitgong-wire+owner-install-dist";
die "distribution proof authority mismatch\n"
  unless $manifest{authority}
    eq "ADR-0041-LOCAL-ONLY-NOT-REMOTE-NOT-DEPLOYMENT-NOT-D08";
die "fixture proof requires --allow-fixture\n"
  if $manifest{platform} eq "fixture/fixture" && !$allow_fixture;
die "--allow-fixture cannot authorize a production-platform proof\n"
  if $manifest{platform} ne "fixture/fixture" && $allow_fixture;
die "distribution proof manifest columns mismatch\n"
  unless $manifest_line[@manifest_key] eq "path\tsha256";

my (%payload, @payload_order);
for my $index (@manifest_key + 1 .. $#manifest_line) {
  my ($path, $sha, @extra) = split /\t/, $manifest_line[$index], -1;
  die "distribution proof manifest payload row is malformed\n"
    unless !@extra && defined($sha) && $sha =~ /\A[0-9a-f]{64}\z/;
  safe_path($path, "distribution proof manifest");
  die "distribution proof manifest repeats path: $path\n" if exists $payload{$path};
  $payload{$path} = $sha;
  push @payload_order, $path;
}
die "distribution proof manifest has no payload\n" unless @payload_order;
my @sorted_payload = sort @payload_order;
die "distribution proof manifest payload paths are not strictly sorted\n"
  unless join("\0", @payload_order) eq join("\0", @sorted_payload);

my (%actual_file, %actual_dir);
my @root_stat = lstat($bundle);
die "cannot inspect distribution proof bundle\n" unless @root_stat;
die "distribution proof bundle must be immutable\n" if $root_stat[2] & 0222;
find(
  {
    no_chdir => 1,
    follow => 0,
    wanted => sub {
      my $absolute = $File::Find::name;
      return if $absolute eq $bundle;
      (my $relative = $absolute) =~ s{\A\Q$bundle/\E}{};
      safe_path($relative, "distribution proof bundle");
      my @stat = lstat($absolute);
      die "cannot inspect distribution proof entry: $relative\n" unless @stat;
      if (-d _) {
        die "distribution proof entry must be immutable: $relative\n"
          if $stat[2] & 0222;
        $actual_dir{$relative} = 1;
      } elsif (-f _) {
        die "distribution proof entry must be immutable: $relative\n"
          if $stat[2] & 0222;
        die "distribution proof file must not be a hard link: $relative\n"
          unless $stat[3] == 1;
        $actual_file{$relative} = 1;
      } else {
        die "distribution proof contains a symlink or special entry: $relative\n";
      }
    },
  },
  $bundle,
);

my %expected_file = (%payload, "manifest.tsv" => sha256_hex($manifest_bytes));
my %expected_dir;
for my $path (keys %expected_file) {
  my $parent = $path;
  while ($parent =~ s{/[^/]+\z}{}) {
    $expected_dir{$parent} = 1;
  }
}
die "distribution proof bundle file inventory differs\n"
  unless join("\0", sort keys %actual_file) eq join("\0", sort keys %expected_file);
die "distribution proof bundle directory inventory differs\n"
  unless join("\0", sort keys %actual_dir) eq join("\0", sort keys %expected_dir);
for my $path (@payload_order) {
  die "payload SHA-256 mismatch: $path\n"
    unless sha256_hex(slurp("$bundle/$path", $path)) eq $payload{$path};
}

my @execution_key = qw(
  format source_sha source_tree version platform git_version gradle_version
  git_executable_sha256 bash_executable_sha256 gradle_executable_sha256
  jdk_release_sha256
  clone_mode clone_count gradle_cache_mode build_cache rerun_tasks
  dependency_verification alternates shared_inodes node_repository_equality
  node_extraction_equality native_smoke_count closure_check_count
  bitgong_consumer_count owner_install_dist_count census_authority
  runtime_tools_sha256 execution_source_tools_sha256
  jdk_closure_sha256 runtime_environment_initial_sha256
  runtime_environment_final_sha256 git_path_authority_sha256 git_stores_sha256
  source_authority_sha256 system_tools_sha256
  artifact_snapshot_tree_sha256 census_rows_sha256 runs_sha256
  supported_api_table_sha256 authority
);
my $execution = parse_properties(
  "$bundle/execution.properties", "execution properties", @execution_key
);
die "execution format mismatch\n"
  unless $execution->{format} eq "bean-local-split-distribution-execution-v1";
die "execution source SHA mismatch\n" unless $execution->{source_sha} eq $source_sha;
die "execution source tree mismatch\n" unless $execution->{source_tree} eq $source_tree;
die "execution version mismatch\n" unless $execution->{version} eq $manifest{version};
die "execution platform mismatch\n" unless $execution->{platform} eq $manifest{platform};
if ($manifest{platform} ne "fixture/fixture") {
  die "production Git version mismatch\n" unless $execution->{git_version} eq "2.54.0";
  die "production Gradle version mismatch\n"
    unless $execution->{gradle_version} eq "9.4.1";
}
die "execution tool SHA-256 is malformed\n"
  unless $execution->{git_executable_sha256} =~ /\A[0-9a-f]{64}\z/
    && $execution->{bash_executable_sha256} =~ /\A[0-9a-f]{64}\z/
    && $execution->{gradle_executable_sha256} =~ /\A[0-9a-f]{64}\z/
    && $execution->{jdk_release_sha256} =~ /\A[0-9a-f]{64}\z/;
die "execution clone contract mismatch\n"
  unless $execution->{clone_mode} eq "no-local-no-hardlinks"
    && $execution->{clone_count} eq "2";
die "execution Gradle isolation mismatch\n"
  unless $execution->{gradle_cache_mode} eq "unique-absent"
    && $execution->{build_cache} eq "disabled"
    && $execution->{rerun_tasks} eq "required"
    && $execution->{dependency_verification} eq "strict";
die "execution object isolation mismatch\n"
  unless $execution->{alternates} eq "absent"
    && $execution->{shared_inodes} eq "absent";
die "execution equality mismatch\n"
  unless $execution->{node_repository_equality} eq "byte-exact"
    && $execution->{node_extraction_equality} eq "byte-exact";
die "execution check counts mismatch\n"
  unless $execution->{native_smoke_count} eq "2"
    && $execution->{closure_check_count} eq "2"
    && $execution->{bitgong_consumer_count} eq "1"
    && $execution->{owner_install_dist_count} eq "13";
die "execution supported-API table mismatch\n"
  unless $execution->{supported_api_table_sha256}
    eq sha256_hex(slurp(
      "$repository/config/architecture/bean-supported-api.tsv",
      "committed supported-API table"
    ));
die "execution census authority overclaims native rows\n"
  unless $execution->{census_authority}
    eq "DIST-BITGONG+DIST-KALXAS-only-native-rows-open-d06-d08";
for my $binding (
  [runtime_tools_sha256 => "runtime-tools.tsv"],
  [execution_source_tools_sha256 => "execution-source-tools.tsv"],
  [jdk_closure_sha256 => "jdk-closure.tsv"],
  [runtime_environment_initial_sha256 => "runtime-environment-initial.tsv"],
  [runtime_environment_final_sha256 => "runtime-environment-final.tsv"],
  [git_path_authority_sha256 => "git-path-authority.tsv"],
  [git_stores_sha256 => "git-stores.tsv"],
  [source_authority_sha256 => "source-authority.tsv"],
  [system_tools_sha256 => "system-tools.tsv"],
  [artifact_snapshot_tree_sha256 => "inputs/artifact-repository-snapshot.tsv"],
  [census_rows_sha256 => "census-rows.tsv"],
  [runs_sha256 => "runs.tsv"],
) {
  my ($key, $relative) = @$binding;
  die "execution binding omits $relative\n" unless exists $payload{$relative};
  die "execution binding mismatch for $relative\n"
    unless $execution->{$key} eq sha256_hex(slurp("$bundle/$relative", $relative));
}
my $runtime_bytes = slurp("$bundle/runtime-tools.tsv", "runtime tool authority");
my $expected_runtime_bytes = slurp($runtime_expected, "expected runtime tool authority");
safe_text($runtime_bytes, "runtime tool authority");
safe_text($expected_runtime_bytes, "expected runtime tool authority");
die "runtime tool authority differs from explicit expected tools\n"
  unless $runtime_bytes eq $expected_runtime_bytes;
my $execution_source_tool_bytes = slurp(
  "$bundle/execution-source-tools.tsv", "execution source-tool authority"
);
my $expected_execution_source_tool_bytes = slurp(
  $execution_source_tool_expected, "expected execution source-tool authority"
);
safe_text($execution_source_tool_bytes, "execution source-tool authority");
safe_text(
  $expected_execution_source_tool_bytes,
  "expected execution source-tool authority"
);
die "execution source-tool authority differs from the committed fixed-point closure\n"
  unless $execution_source_tool_bytes eq $expected_execution_source_tool_bytes;
my $jdk_closure_bytes = slurp("$bundle/jdk-closure.tsv", "JDK closure authority");
my $expected_jdk_closure_bytes = slurp(
  $jdk_closure_expected, "expected JDK closure authority"
);
die "JDK closure authority differs from the expected JDK\n"
  unless $jdk_closure_bytes eq $expected_jdk_closure_bytes;
my $system_tools_bytes = slurp("$bundle/system-tools.tsv", "system-tool authority");
my $expected_system_tools_bytes = slurp(
  $system_tools_expected, "expected system-tool authority"
);
safe_text($system_tools_bytes, "system-tool authority");
safe_text($expected_system_tools_bytes, "expected system-tool authority");
die "system-tool authority differs from the explicit immutable manifest\n"
  unless $system_tools_bytes eq $expected_system_tools_bytes;
my @system_tool_line = split /\n/, $system_tools_bytes;
die "system-tool authority header mismatch\n"
  unless shift(@system_tool_line)
    eq "command\tpath\tparent_identity\tparent_mode\tlink_target\tresolved_path\tresolved_identity\tresolved_mode\tresolved_sha256";
my $system_shell;
for my $line (@system_tool_line) {
  my ($command, $path, @rest) = split /\t/, $line, -1;
  die "system-tool authority row is malformed\n"
    unless @rest == 7
      && $command =~ /\A[a-z0-9][a-z0-9._+-]*\z/
      && $path =~ m{\A/};
  $system_shell = $path if $command eq "sh";
}
die "system-tool authority omits the exact shell target\n"
  unless defined($system_shell);
my @runtime_line = split /\n/, $runtime_bytes;
die "runtime tool authority header mismatch\n"
  unless shift(@runtime_line) eq "role\tpath\tidentity\tmode\tsha256\tobservation";
my %runtime;
for my $line (@runtime_line) {
  my ($role, $path, $identity, $mode, $sha, $observation, @extra) =
    split /\t/, $line, -1;
  die "runtime tool authority row is malformed\n"
    unless !@extra
      && defined($observation)
      && $role =~ /\A[A-Za-z0-9._-]+\z/
      && $path =~ m{\A/}
      && $path !~ /[\x00-\x1f\x7f=]/
      && $identity =~ /\A[0-9]+:[0-9]+\z/
      && $mode =~ /\A[0-7]{3,4}\z/
      && $sha =~ /\A[0-9a-f]{64}\z/
      && length($observation);
  die "runtime tool authority repeats $role\n" if exists $runtime{$role};
  $runtime{$role} = {
    path => $path,
    identity => $identity,
    mode => $mode,
    sha => $sha,
    observation => $observation,
  };
}
my @runtime_role = qw(
  git_executable bash_executable gradle_executable java_executable jdk_release
  libsodium_library libblst_library libsecp256k1_library
);
die "runtime tool authority role inventory mismatch\n"
  unless join("\0", sort keys %runtime) eq join("\0", sort @runtime_role);
die "execution Git hash differs from runtime authority\n"
  unless $execution->{git_executable_sha256} eq $runtime{git_executable}{sha};
die "execution Bash hash differs from runtime authority\n"
  unless $execution->{bash_executable_sha256} eq $runtime{bash_executable}{sha};
die "execution Gradle hash differs from runtime authority\n"
  unless $execution->{gradle_executable_sha256} eq $runtime{gradle_executable}{sha};
die "execution JDK release hash differs from runtime authority\n"
  unless $execution->{jdk_release_sha256} eq $runtime{jdk_release}{sha};
die "execution Gradle version differs from runtime authority\n"
  unless "gradle-version:$execution->{gradle_version}"
    eq $runtime{gradle_executable}{observation};
die "runtime Git observation is malformed\n"
  unless $runtime{git_executable}{observation}
    eq "git-version:$execution->{git_version}";
die "runtime Bash observation is malformed\n"
  unless $runtime{bash_executable}{observation}
    =~ /\Abash-version:[A-Za-z0-9._+-]+\z/;
for my $role (qw(java_executable jdk_release)) {
  die "runtime JDK observation is malformed\n"
    unless $runtime{$role}{observation}
      =~ /\Ajdk-release-java-version:[A-Za-z0-9._+-]+\z/;
}
for my $role (qw(libsodium_library libblst_library libsecp256k1_library)) {
  die "runtime native observation overclaims an unobserved version\n"
    unless $runtime{$role}{observation} eq "content-addressed-packaged-input";
}

my $expected_environment_bytes = slurp(
  $runtime_environment_expected, "expected runtime environment"
);
safe_text($expected_environment_bytes, "expected runtime environment");
for my $phase (qw(initial final)) {
  my $relative = "runtime-environment-$phase.tsv";
  my $bytes = slurp("$bundle/$relative", "runtime environment $phase");
  safe_text($bytes, "runtime environment $phase");
  die "runtime environment $phase differs from the cleared explicit authority\n"
    unless $bytes eq $expected_environment_bytes;
}

my $source_authority_bytes = slurp(
  "$bundle/source-authority.tsv", "source repository authority"
);
safe_text($source_authority_bytes, "source repository authority");
my @source_authority_line = split /\n/, $source_authority_bytes;
die "source repository authority header mismatch\n"
  unless shift(@source_authority_line)
    eq "role\troot\tidentity\traw_commit\traw_tree\tindex_sha256\tgit_metadata_sha256\tgit_objects_sha256\ttracked_state";
my @source_authority_role = qw(coordinator candidate run-1 run-2);
die "source repository authority row count mismatch\n"
  unless @source_authority_line == @source_authority_role;
for my $index (0 .. $#source_authority_role) {
  my (
    $role, $root, $identity, $raw_commit, $raw_tree, $index_sha,
    $metadata_sha, $objects_sha, $state, @extra
  ) =
    split /\t/, $source_authority_line[$index], -1;
  die "source repository authority row is malformed\n"
    unless !@extra
      && defined($state)
      && $role eq $source_authority_role[$index]
      && $root =~ m{\A/}
      && $identity =~ /\A[0-9]+:[0-9]+\z/
      && $raw_commit eq $source_sha
      && $raw_tree eq $source_tree
      && $index_sha =~ /\A[0-9a-f]{64}\z/
      && $metadata_sha =~ /\A[0-9a-f]{64}\z/
      && $objects_sha =~ /\A[0-9a-f]{64}\z/
      && $state eq "raw-tree-byte-mode-exact";
}
my $source_authority_live_bytes = slurp(
  $source_authority_live, "live source repository authority"
);
safe_text($source_authority_live_bytes, "live source repository authority");
my @source_authority_live_line = split /\n/, $source_authority_live_bytes;
die "live source repository authority header mismatch\n"
  unless shift(@source_authority_live_line)
    eq "role\troot\tidentity\traw_commit\traw_tree\tindex_sha256\tgit_metadata_sha256\tgit_objects_sha256\ttracked_state";
die "live source repository authority row count mismatch\n"
  unless @source_authority_live_line == 2;
die "live coordinator source repository authority mismatch\n"
  unless $source_authority_line[0] eq $source_authority_live_line[0];
die "live candidate source repository authority mismatch\n"
  unless $source_authority_line[1] eq $source_authority_live_line[1];

my $git_path_bytes = slurp(
  "$bundle/git-path-authority.tsv", "Git PATH authority"
);
safe_text($git_path_bytes, "Git PATH authority");
my @git_path_line = split /\n/, $git_path_bytes;
die "Git PATH authority header mismatch\n"
  unless shift(@git_path_line)
    eq "role\tpath\tidentity\tmode\tsha256\ttarget";
die "Git PATH authority row count mismatch\n" unless @git_path_line == 4;
my %git_path;
for my $line (@git_path_line) {
  my ($role, $path, $identity, $mode, $sha, $target, @extra) =
    split /\t/, $line, -1;
  die "Git PATH authority row is malformed\n"
    unless !@extra
      && defined($target)
      && $role =~ /\A(?:git_path_(?:directory|executable)|bash_path_executable|gradle_path_executable)\z/
      && $path =~ m{\A/}
      && $path !~ /[\x00-\x1f\x7f=]/
      && $identity =~ /\A[0-9]+:[0-9]+\z/
      && $mode =~ /\A[0-7]{3,4}\z/
      && ($sha eq "-" || $sha =~ /\A[0-9a-f]{64}\z/)
      && length($target);
  die "Git PATH authority repeats $role\n" if exists $git_path{$role};
  $git_path{$role} = {
    path => $path, identity => $identity, mode => $mode,
    sha => $sha, target => $target,
  };
}
die "Git PATH authority role inventory mismatch\n"
  unless join("\0", sort keys %git_path)
    eq join("\0", sort qw(
      git_path_directory git_path_executable
      bash_path_executable gradle_path_executable
    ));
die "Git PATH directory authority is malformed\n"
  unless $git_path{git_path_directory}{sha} eq "-"
    && $git_path{git_path_directory}{target} eq "-"
    && oct($git_path{git_path_directory}{mode}) == 0555;
die "Git PATH executable target mismatch\n"
  unless $git_path{git_path_executable}{target} eq $runtime{git_executable}{path}
    && oct($git_path{git_path_executable}{mode}) == 0555;
(my $quoted_git = $runtime{git_executable}{path}) =~ s/'/'"'"'/g;
my $expected_git_shim = "#!$system_shell\nexec '$quoted_git' \"\$@\"\n";
die "Git PATH executable content mismatch\n"
  unless $git_path{git_path_executable}{sha} eq sha256_hex($expected_git_shim);
die "Bash PATH executable target mismatch\n"
  unless $git_path{bash_path_executable}{target} eq $runtime{bash_executable}{path}
    && oct($git_path{bash_path_executable}{mode}) == 0555;
(my $quoted_bash = $runtime{bash_executable}{path}) =~ s/'/'"'"'/g;
my $expected_bash_shim =
  "#!$system_shell\nexec '$quoted_bash' --noprofile --norc -p \"\$@\"\n";
die "Bash PATH executable content mismatch\n"
  unless $git_path{bash_path_executable}{sha} eq sha256_hex($expected_bash_shim);
die "Gradle PATH executable target mismatch\n"
  unless $git_path{gradle_path_executable}{target} eq $runtime{gradle_executable}{path}
    && oct($git_path{gradle_path_executable}{mode}) == 0555;
(my $quoted_gradle = $runtime{gradle_executable}{path}) =~ s/'/'"'"'/g;
(my $quoted_java_home = $expected_java_home) =~ s/'/'"'"'/g;
my $expected_gradle_shim = "#!$system_shell\n"
  . "exec '$quoted_gradle' "
  . "'-Dorg.gradle.java.home=$quoted_java_home' "
  . "'-Dorg.gradle.java.installations.paths=$quoted_java_home' "
  . "'-Dorg.gradle.java.installations.auto-detect=false' "
  . "--no-build-cache --rerun-tasks --refresh-dependencies "
  . "--dependency-verification strict \"\$@\"\n";
die "Gradle PATH executable content mismatch\n"
  unless $git_path{gradle_path_executable}{sha} eq sha256_hex($expected_gradle_shim);

my $git_store_bytes = slurp("$bundle/git-stores.tsv", "Git store authority");
safe_text($git_store_bytes, "Git store authority");
my @git_store_line = split /\n/, $git_store_bytes;
die "Git store authority header mismatch\n"
  unless shift(@git_store_line)
    eq "role\troot\tcommon_dir\tcommon_identity\tobjects_dir\tobjects_identity";
my @git_store_role = qw(coordinator candidate run-1 run-2);
die "Git store authority row count mismatch\n"
  unless @git_store_line == @git_store_role;
my %git_store;
my (%git_common_identity, %git_object_identity);
for my $index (0 .. $#git_store_role) {
  my ($role, $root, $common, $common_identity, $objects, $objects_identity, @extra) =
    split /\t/, $git_store_line[$index], -1;
  die "Git store authority row is malformed\n"
    unless !@extra
      && defined($objects_identity)
      && $role eq $git_store_role[$index]
      && $root =~ m{\A/}
      && $common =~ m{\A/}
      && $objects eq "$common/objects"
      && $common_identity =~ /\A[0-9]+:[0-9]+\z/
      && $objects_identity =~ /\A[0-9]+:[0-9]+\z/;
  die "Git common-directory identities alias\n"
    if $git_common_identity{$common_identity}++;
  die "Git object-store identities alias\n"
    if $git_object_identity{$objects_identity}++;
  $git_store{$role} = {
    root => $root, common => $common, common_identity => $common_identity,
    objects => $objects, objects_identity => $objects_identity,
  };
}
die "live coordinator Git store path mismatch\n"
  unless $git_store{coordinator}{root} eq $coordinator_repository
    && $git_store{coordinator}{common} eq $coordinator_git_common
    && $git_store{coordinator}{objects} eq $coordinator_git_objects;
die "live candidate Git store path mismatch\n"
  unless $git_store{candidate}{root} eq $repository
    && $git_store{candidate}{common} eq $source_git_common
    && $git_store{candidate}{objects} eq $source_git_objects;
for my $left (0 .. $#git_store_role - 1) {
  for my $right ($left + 1 .. $#git_store_role) {
    my $left_common = $git_store{$git_store_role[$left]}{common};
    my $right_common = $git_store{$git_store_role[$right]}{common};
    die "Git common directories are not pairwise disjoint\n"
      if $left_common eq $right_common
        || index("$left_common/", "$right_common/") == 0
        || index("$right_common/", "$left_common/") == 0;
  }
}
die "execution authority mismatch\n"
  unless $execution->{authority} eq $manifest{authority};

my ($artifact_snapshot_tree) = parse_tree_ledger(
  "$bundle/inputs/artifact-repository-snapshot.tsv",
  "artifact repository snapshot tree"
);
if ($manifest{platform} eq "fixture/fixture") {
  die "fixture artifact repository snapshot omits artifact.bin\n"
    unless exists($artifact_snapshot_tree->{"artifact.bin"})
      && $artifact_snapshot_tree->{"artifact.bin"}{type} eq "file";
} else {
  die "artifact repository snapshot tree has no Maven evidence directory\n"
    unless exists($artifact_snapshot_tree->{".bean-evidence"})
      && $artifact_snapshot_tree->{".bean-evidence"}{type} eq "directory";
}

my $census_bytes = slurp("$bundle/census-rows.tsv", "census row authority");
safe_text($census_bytes, "census row authority");
my @expected_census = (
  "disposition\trow_id\tkind\tlocal_gate\tcross_platform_gate",
  "PROVED\tDIST-BITGONG\tdistribution\tD-02A\t-",
  "PROVED\tDIST-KALXAS\tdistribution\tD-02A\t-",
  "OPEN\tNATIVE-CRYPTO\tnative\tD-06\tD-08",
  "OPEN\tNATIVE-NODE.DIFFUSION\tnative\tD-06\tD-08",
  "OPEN\tNATIVE-STORAGE\tnative\tD-06\tD-08",
);
die "census row authority is not the exact proved/open row set\n"
  unless $census_bytes eq join("\n", @expected_census) . "\n";

my $supported_table = slurp(
  "$repository/config/architecture/bean-supported-api.tsv",
  "committed supported-API table"
);
safe_text($supported_table, "committed supported-API table");
my (@distribution_row, @native_row);
for my $line (split /\n/, $supported_table) {
  next if $line =~ /\Aid\t/;
  my @field = split /\t/, $line, -1;
  die "committed supported-API row is malformed\n" unless @field == 18;
  push @distribution_row, $field[0] if $field[1] eq "distribution";
  push @native_row, $field[0]
    if $field[1] eq "native" && $field[0] =~ /\ANATIVE-/;
}
die "distribution census rows differ from exact proof scope\n"
  unless join("\0", sort @distribution_row)
    eq join("\0", qw(DIST-BITGONG DIST-KALXAS));
die "native census rows differ from exact open scope\n"
  unless join("\0", sort @native_row)
    eq join("\0", qw(NATIVE-CRYPTO NATIVE-NODE.DIFFUSION NATIVE-STORAGE));

my $runs_bytes = slurp("$bundle/runs.tsv", "structured run ledger");
safe_text($runs_bytes, "structured run ledger");
my @expected_run = (
  "run_id\tcommand\ttool_role\tcache_role\texit_code\tlog\tterminal",
);
for my $run (1, 2) {
  push @expected_run,
    "node-stage-$run\tstage-node-distribution\tgradle_executable\tnode_cache_$run\t0\tnode/run-$run/stage.log\tPASS node distribution stage run $run",
    "node-verify-$run\tverify-node-distribution\tsource_tool\t-\t0\tnode/run-$run/verify.log\tPASS node distribution verify run $run",
    "node-extract-$run\textract-node-distribution\tsource_tool\t-\t0\tnode/run-$run/extract.log\tPASS node distribution extract run $run",
    "native-smoke-$run\tpackaged-native-smoke\tpackaged_node\t-\t0\tnode/native-smoke-$run.log\tPASS native smoke run $run",
    "node-closure-$run\tcheck-node-closure\tsource_tool\t-\t0\tnode/closure-$run.log\tPASS node closure run $run";
}
for my $owner (qw(zw3rk bitgongjakso kalxas)) {
  push @expected_run,
    "owner-install-$owner\towner-install-dist\tgradle_executable\towner_cache_$owner\t0\towners/$owner/gradle.log\tPASS owner installDist $owner";
}
push @expected_run,
  "bitgong-consumer\tbitgong-distribution-consumer\tgradle_executable\tconsumer_cache\t0\tnode/bitgong-consumer.log\tPASS Bitgong external local-N2C distribution consumer";
die "structured run ledger differs from exact execution plan\n"
  unless $runs_bytes eq join("\n", @expected_run) . "\n";
for my $index (1 .. $#expected_run) {
  my @field = split /\t/, $expected_run[$index], -1;
  require_terminal_log(\%payload, $bundle, $field[5], $field[0], $field[6]);
}

my (@repository_tree, @repository_tree_bytes, @extracted_tree, @extracted_tree_bytes);
for my $run (1, 2) {
  my $repository_relative = "node/run-$run/repository-tree.tsv";
  my $extracted_relative = "node/run-$run/extracted-tree.tsv";
  for my $relative ($repository_relative, $extracted_relative) {
    die "distribution proof omits required tree ledger: $relative\n"
      unless exists $payload{$relative};
  }
  ($repository_tree[$run], $repository_tree_bytes[$run]) =
    parse_tree_ledger("$bundle/$repository_relative", $repository_relative);
  ($extracted_tree[$run], $extracted_tree_bytes[$run]) =
    parse_tree_ledger("$bundle/$extracted_relative", $extracted_relative);
}
die "node distribution repositories are not byte-identical\n"
  unless $repository_tree_bytes[1] eq $repository_tree_bytes[2];
die "node distribution extractions are not byte-identical\n"
  unless $extracted_tree_bytes[1] eq $extracted_tree_bytes[2];

my ($proof_os, $proof_arch) = split m{/}, $manifest{platform}, 2;
my $archive = $manifest{platform} eq "fixture/fixture"
  ? "cardano-bean-node-fixture.tar.gz"
  : "cardano-bean-node-$manifest{version}-$proof_os-$proof_arch.tar.gz";
my %expected_repository_file = map { $_ => 1 } (
  $archive, "contents.sha256.tsv", "provenance.properties",
  "sbom.cdx.json", "sha256sums.tsv"
);
die "node distribution repository inventory mismatch\n"
  unless join("\0", sort keys %{$repository_tree[1]})
    eq join("\0", sort keys %expected_repository_file);
for my $path (keys %expected_repository_file) {
  die "node distribution repository contains a non-file: $path\n"
    unless $repository_tree[1]{$path}{type} eq "file";
}

for my $required_directory (qw(bin jdk lib lib-native)) {
  die "node extraction omits required directory: $required_directory\n"
    unless exists($extracted_tree[1]{$required_directory})
      && $extracted_tree[1]{$required_directory}{type} eq "directory";
}
die "node extraction omits executable launcher\n"
  unless exists($extracted_tree[1]{"bin/cardano-bean"})
    && $extracted_tree[1]{"bin/cardano-bean"}{type} eq "file"
    && (oct($extracted_tree[1]{"bin/cardano-bean"}{mode}) & 0111);
for my $native_prefix (qw(libsodium. libblst. libsecp256k1.)) {
  die "node extraction omits packaged native: $native_prefix\n"
    unless grep {
      /\Alib-native\/\Q$native_prefix\E/
        && $extracted_tree[1]{$_}{type} eq "file"
    } keys %{$extracted_tree[1]};
}

for my $run (1, 2) {
  my %retained_evidence;
  for my $name (qw(provenance.properties contents.sha256.tsv sbom.cdx.json sha256sums.tsv)) {
    my $relative = "node/run-$run/evidence/$name";
    die "distribution proof omits node evidence: $relative\n"
      unless exists $payload{$relative};
    my $bytes = slurp("$bundle/$relative", $relative);
    $retained_evidence{$name} = $bytes;
    die "node evidence differs from repository tree ledger: $relative\n"
      unless sha256_hex($bytes) eq $repository_tree[$run]{$name}{sha}
        && length($bytes) == $repository_tree[$run]{$name}{size};
  }
  my $contents = parse_contents_ledger(
    $retained_evidence{"contents.sha256.tsv"},
    "node run $run contents ledger"
  );
  my %extracted_file = map {
    $_ => $extracted_tree[$run]{$_}
  } grep {
    $extracted_tree[$run]{$_}{type} eq "file"
  } keys %{$extracted_tree[$run]};
  die "node contents ledger differs from extracted file inventory\n"
    unless join("\0", sort keys %$contents)
      eq join("\0", sort keys %extracted_file);
  for my $path (keys %extracted_file) {
    die "node contents ledger differs from extracted tree hash: $path\n"
      unless $contents->{$path}{sha} eq $extracted_file{$path}{sha}
        && $contents->{$path}{mode} eq $extracted_file{$path}{mode}
        && $contents->{$path}{size} eq $extracted_file{$path}{size};
  }
  my $provenance = parse_properties(
    "$bundle/node/run-$run/evidence/provenance.properties",
    "node run $run provenance",
    qw(
      authority source_sha version os arch archive archive_format tar_tool
      gzip_tool jdk_release_sha256 jdk_java_version jdk_implementor
      jdk_file_count jar_count launcher_sha256 required_natives
      platform_matrix network_startup_smoke runtime_closure
      runtime_closure_inventory_sha256
    )
  );
  die "node provenance authority mismatch\n"
    unless $provenance->{authority}
      eq "LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08";
  die "node provenance source mismatch\n"
    unless $provenance->{source_sha} eq $source_sha
      && $provenance->{version} eq $manifest{version};
  die "node provenance platform mismatch\n"
    unless $provenance->{os} eq $proof_os && $provenance->{arch} eq $proof_arch;
  die "node provenance archive mismatch\n" unless $provenance->{archive} eq $archive;
  die "node provenance platform authority mismatch\n"
    unless $provenance->{platform_matrix}
      eq "OPEN_D08_MACOS_AARCH64_LINUX_X86_64_LINUX_AARCH64"
      && $provenance->{network_startup_smoke}
        eq "LOCAL_N2C_ONLY_NO_EXTERNAL_NETWORK"
      && $provenance->{runtime_closure}
        eq "ZW3RK_ONLY_EXCLUDES_ALL_BITGONGJAKSO_KALXAS_PROJECT_JARS_AND_SHADED_UTILITIES";
  die "node provenance JDK release mismatch\n"
    unless exists($extracted_file{"jdk/release"})
      && $provenance->{jdk_release_sha256} eq $extracted_file{"jdk/release"}{sha};
  die "node provenance launcher mismatch\n"
    unless $provenance->{launcher_sha256} eq $extracted_file{"bin/cardano-bean"}{sha};
  my @jar = grep { /\Alib\/[^\/]+[.]jar\z/ } keys %extracted_file;
  my @jdk_file = grep { /\Ajdk\// } keys %extracted_file;
  die "node provenance file counts mismatch\n"
    unless $provenance->{jar_count} =~ /\A(?:0|[1-9][0-9]*)\z/
      && $provenance->{jdk_file_count} =~ /\A(?:0|[1-9][0-9]*)\z/
      && $provenance->{jar_count} == @jar
      && $provenance->{jdk_file_count} == @jdk_file;
  my $native_extension = $proof_os eq "darwin" ? "dylib"
    : $proof_os eq "linux" ? "so" : "fixture";
  die "node provenance native inventory mismatch\n"
    unless $provenance->{required_natives}
      eq "libsodium.$native_extension,libblst.$native_extension,libsecp256k1.$native_extension";
  die "node provenance closure inventory mismatch\n"
    unless $provenance->{runtime_closure_inventory_sha256}
      eq sha256_hex(slurp(
        "$repository/config/architecture/module-layers.tsv",
        "module-layer inventory"
      ));

  my $checksums = $retained_evidence{"sha256sums.tsv"};
  safe_text($checksums, "node run $run checksum ledger");
  my @checksum_line = split /\n/, $checksums;
  die "node checksum ledger header mismatch\n"
    unless shift(@checksum_line) eq "path\tsha256";
  my %checksum;
  my @checksum_order;
  for my $line (@checksum_line) {
    my ($path, $sha, @extra) = split /\t/, $line, -1;
    die "node checksum ledger row is malformed\n"
      unless !@extra
        && defined($sha)
        && $path =~ /\A[A-Za-z0-9._-]+\z/
        && $sha =~ /\A[0-9a-f]{64}\z/;
    die "node checksum ledger repeats $path\n" if exists $checksum{$path};
    $checksum{$path} = $sha;
    push @checksum_order, $path;
  }
  my @checksum_expected = sort {$a cmp $b} (
    $archive, qw(contents.sha256.tsv provenance.properties sbom.cdx.json)
  );
  die "node checksum ledger inventory mismatch\n"
    unless join("\0", @checksum_order) eq join("\0", @checksum_expected);
  for my $path (@checksum_expected) {
    die "node checksum ledger differs from repository tree\n"
      unless $checksum{$path} eq $repository_tree[$run]{$path}{sha};
  }

  my $sbom;
  eval { $sbom = JSON::PP->new->utf8->decode($retained_evidence{"sbom.cdx.json"}); 1 }
    or die "node SBOM is malformed JSON\n";
  die "node SBOM envelope mismatch\n"
    unless ref($sbom) eq "HASH"
      && join("\0", sort keys %$sbom)
        eq join("\0", sort qw(bomFormat components metadata specVersion version))
      && $sbom->{bomFormat} eq "CycloneDX"
      && $sbom->{specVersion} eq "1.5"
      && $sbom->{version} == 1;
  my $metadata_component = $sbom->{metadata}{component};
  die "node SBOM metadata mismatch\n"
    unless ref($sbom->{metadata}) eq "HASH"
      && join("\0", sort keys %{$sbom->{metadata}}) eq "component"
      && ref($metadata_component) eq "HASH"
      && join("\0", sort keys %$metadata_component)
        eq join("\0", sort qw(group name properties type version))
      && $metadata_component->{type} eq "application"
      && $metadata_component->{group} eq "com.zw3rk.bean"
      && $metadata_component->{name} eq "cardano-bean-node"
      && $metadata_component->{version} eq $manifest{version};
  my @property_entry = @{$metadata_component->{properties} // []};
  die "node SBOM property inventory mismatch\n" unless @property_entry == 2;
  my %property = map {
    die "node SBOM property is malformed\n"
      unless ref($_) eq "HASH"
        && join("\0", sort keys %$_) eq "name\0value";
    $_->{name} => $_->{value}
  } @property_entry;
  die "node SBOM source/platform properties mismatch\n"
    unless keys(%property) == 2
      && $property{"cardano-bean:source-sha"} eq $source_sha
      && $property{"cardano-bean:platform"} eq "$proof_os/$proof_arch";
  my %expected_component;
  for my $path (keys %extracted_file) {
    my ($type, $name, $component_version);
    if ($path =~ m{\Alib/([^/]+[.]jar)\z}) {
      ($type, $name) = ("library", $1);
    } elsif ($path =~ m{\Alib-native/([^/]+)\z}) {
      ($type, $name) = ("library", $1);
    } elsif ($path eq "jdk/release") {
      ($type, $name, $component_version) =
        ("framework", "jdk", $provenance->{jdk_java_version});
    } else {
      next;
    }
    my $key = join("\t", $type, $name, $extracted_file{$path}{sha},
      defined($component_version) ? $component_version : "");
    $expected_component{$key} = 1;
  }
  my %actual_component;
  for my $component (@{$sbom->{components} // []}) {
    my @component_key = sort keys %$component;
    my @expected_component_key = qw(hashes name type);
    push @expected_component_key, "version" if exists($component->{version});
    @expected_component_key = sort @expected_component_key;
    die "node SBOM component is malformed\n"
      unless ref($component) eq "HASH"
        && join("\0", @component_key) eq join("\0", @expected_component_key)
        && ref($component->{hashes}) eq "ARRAY"
        && @{$component->{hashes}} == 1
        && ref($component->{hashes}[0]) eq "HASH"
        && join("\0", sort keys %{$component->{hashes}[0]}) eq "alg\0content"
        && $component->{hashes}[0]{alg} eq "SHA-256"
        && $component->{hashes}[0]{content} =~ /\A[0-9a-f]{64}\z/;
    my $key = join("\t", $component->{type}, $component->{name},
      $component->{hashes}[0]{content}, $component->{version} // "");
    die "node SBOM repeats a component\n" if $actual_component{$key}++;
  }
  die "node SBOM component inventory mismatch\n"
    unless join("\0", sort keys %actual_component)
      eq join("\0", sort keys %expected_component);
  require_terminal_log(
    \%payload, $bundle, "node/run-$run/stage.log",
    "node stage log", "PASS node distribution stage run $run"
  );
  require_terminal_log(
    \%payload, $bundle, "node/run-$run/verify.log",
    "node verify log", "PASS node distribution verify run $run"
  );
  require_terminal_log(
    \%payload, $bundle, "node/run-$run/extract.log",
    "node extract log", "PASS node distribution extract run $run"
  );
  require_terminal_log(
    \%payload, $bundle, "node/native-smoke-$run.log",
    "native smoke", "PASS native smoke run $run"
  );
  require_terminal_log(
    \%payload, $bundle, "node/closure-$run.log",
    "node closure", "PASS node closure run $run"
  );
}
require_terminal_log(
  \%payload, $bundle, "node/bitgong-consumer.log", "Bitgong consumer",
  "PASS Bitgong external local-N2C distribution consumer"
);

my $table = slurp(
  "$repository/config/architecture/bean-supported-api.tsv",
  "committed supported-API table"
);
safe_text($table, "committed supported-API table");
my %expected_application = (zw3rk => { "node-app" => 1 });
for my $line (split /\n/, $table) {
  next if $line =~ /\Aid\t/;
  my @field = split /\t/, $line, -1;
  next unless @field == 18 && $field[0] =~ /\ADIST-(BITGONG|KALXAS)\z/;
  my $owner = $1 eq "BITGONG" ? "bitgongjakso" : "kalxas";
  $expected_application{$owner}{$_} = 1 for split /\+/, $field[4];
}
die "supported-API table lacks exact downstream distribution inventories\n"
  unless keys(%{$expected_application{bitgongjakso} // {}}) == 5
    && keys(%{$expected_application{kalxas} // {}}) == 7;

my $application_count = 0;
for my $owner (qw(zw3rk bitgongjakso kalxas)) {
  my $relative = "owners/$owner/applications.tsv";
  die "distribution proof omits owner application ledger: $relative\n"
    unless exists $payload{$relative};
  my $bytes = slurp("$bundle/$relative", "$owner application ledger");
  safe_text($bytes, "$owner application ledger");
  my @line = split /\n/, $bytes;
  die "$owner application ledger header mismatch\n"
    unless @line && $line[0] eq "application\ttask\toutput_tree_sha256";
  my %actual;
  my @application_order;
  for my $index (1 .. $#line) {
    my ($application, $task, $tree, @extra) = split /\t/, $line[$index], -1;
    die "$owner application ledger row is malformed\n"
      unless !@extra
        && defined($tree)
        && $application =~ /\A[A-Za-z0-9._-]+\z/
        && $task eq ":$application:installDist"
        && $tree =~ /\A[0-9a-f]{64}\z/;
    die "$owner application ledger repeats $application\n" if $actual{$application}++;
    push @application_order, $application;
    my $tree_path = "owners/$owner/install-trees/$application.tsv";
    die "$owner application ledger omits output tree $tree_path\n"
      unless exists $payload{$tree_path}
        && sha256_hex(slurp("$bundle/$tree_path", $tree_path)) eq $tree;
    parse_tree_ledger("$bundle/$tree_path", "$owner $application install tree");
    ++$application_count;
  }
  die "$owner application ledger is not strictly sorted\n"
    unless join("\0", @application_order) eq join("\0", sort @application_order);
  die "application inventory mismatch for $owner\n"
    unless join("\0", sort keys %actual)
      eq join("\0", sort keys %{$expected_application{$owner}});
  require_terminal_log(
    \%payload, $bundle, "owners/$owner/gradle.log", "$owner Gradle log",
    "PASS owner installDist $owner"
  );
}
die "owner installDist count mismatch\n" unless $application_count == 13;

my $identities = slurp("$bundle/identities.tsv", "identity ledger");
safe_text($identities, "identity ledger");
my @identity_line = split /\n/, $identities;
die "identity ledger header mismatch\n"
  unless @identity_line
    && $identity_line[0] eq "role\tpath\tidentity";
my %identity_role;
my %identity_value;
my %identity_path;
my %identity_path_for;
my %identity_for;
for my $index (1 .. $#identity_line) {
  my ($role, $path, $identity, @extra) = split /\t/, $identity_line[$index], -1;
  die "identity ledger row is malformed\n"
    unless !@extra
      && defined($identity)
      && $role =~ /\A[A-Za-z0-9._-]+\z/
      && $path =~ m{\A/}
      && $path !~ /[\x00-\x1f\x7f=]/
      && $path !~ m{//|(?:\A|/)\.(?:/|\z)|(?:\A|/)\.\.(?:/|\z)|/\z}
      && $identity =~ /\A[0-9]+:[0-9]+\z/;
  die "identity ledger repeats role $role\n" if $identity_role{$role}++;
  die "identity ledger aliases roles at $identity\n" if $identity_value{$identity}++;
  die "identity ledger repeats path $path\n" if $identity_path{$path}++;
  $identity_path_for{$role} = $path;
  $identity_for{$role} = $identity;
}
my @required_identity = qw(
  coordinator_repository source_repository proof_output work_root
  artifact_repository_input artifact_repository_snapshot
  proof_tmp system_tool_path
  source_clone_1 source_clone_2
  node_repository_1 node_repository_2 node_extracted_1 node_extracted_2
  node_cache_1 node_cache_2 gradle_version_cache
  owner_root_zw3rk owner_root_bitgongjakso
  owner_root_kalxas owner_cache_zw3rk owner_cache_bitgongjakso
  owner_cache_kalxas consumer_cache
);
for my $role (@required_identity) {
  die "identity ledger omits $role\n" unless $identity_role{$role};
}
die "identity ledger contains an unexpected role\n"
  unless keys(%identity_role) == @required_identity;
die "identity source repository differs from verifier argument\n"
  unless $identity_path_for{source_repository} eq $repository;
die "identity coordinator repository differs from verifier root\n"
  unless $identity_path_for{coordinator_repository} eq $coordinator_repository;
die "identity proof output differs from verified bundle\n"
  unless $identity_path_for{proof_output} eq $bundle;
die "identity artifact input differs from verifier argument\n"
  unless $identity_path_for{artifact_repository_input} eq $artifact_repository;
sub live_identity {
  my ($path) = @_;
  my @stat = stat($path);
  die "cannot inspect live identity path: $path\n" unless @stat;
  return "$stat[0]:$stat[1]";
}
die "live source repository identity differs\n"
  unless $identity_for{source_repository} eq live_identity($repository);
die "live coordinator repository identity differs\n"
  unless $identity_for{coordinator_repository} eq live_identity($coordinator_repository);
die "live proof output identity differs\n"
  unless $identity_for{proof_output} eq $bundle_identity;
die "live artifact repository identity differs\n"
  unless $identity_for{artifact_repository_input} eq $artifact_repository_identity;
my $work_root = $identity_path_for{work_root};
my $bundle_parent = $bundle;
$bundle_parent =~ s{/[^/]+\z}{};
(my $bundle_name = $bundle) =~ s{\A.*/}{};
my $expected_work_prefix = "$bundle_parent/.$bundle_name.work.";
die "recorded work root does not match the exact output-derived layout\n"
  unless $work_root =~ /\A\Q$expected_work_prefix\E[A-Za-z0-9]{6}\z/;
my %derived_identity_path = (
  artifact_repository_snapshot => "$work_root/private/artifact-repository-snapshot",
  proof_tmp => "$work_root/private/tmp",
  source_clone_1 => "$work_root/private/source-1",
  source_clone_2 => "$work_root/private/source-2",
  node_repository_1 => "$work_root/private/node-repository-1",
  node_repository_2 => "$work_root/private/node-repository-2",
  node_extracted_1 => "$work_root/private/node-extracted-1",
  node_extracted_2 => "$work_root/private/node-extracted-2",
  node_cache_1 => "$work_root/private/node-gradle-cache-1",
  node_cache_2 => "$work_root/private/node-gradle-cache-2",
  gradle_version_cache => "$work_root/private/gradle-version-cache",
  owner_root_zw3rk => "$work_root/private/owner-zw3rk",
  owner_root_bitgongjakso => "$work_root/private/owner-bitgongjakso",
  owner_root_kalxas => "$work_root/private/owner-kalxas",
  owner_cache_zw3rk => "$work_root/private/owner-gradle-cache-zw3rk",
  owner_cache_bitgongjakso => "$work_root/private/owner-gradle-cache-bitgongjakso",
  owner_cache_kalxas => "$work_root/private/owner-gradle-cache-kalxas",
  consumer_cache => "$work_root/private/bitgong-consumer-gradle-cache",
);
for my $role (sort keys %derived_identity_path) {
  die "identity role path is not derived from the exact work root: $role\n"
    unless $identity_path_for{$role} eq $derived_identity_path{$role};
  if (-e $identity_path_for{$role}) {
    die "live internal proof identity differs: $role\n"
      unless $identity_for{$role} eq live_identity($identity_path_for{$role});
  }
}
if (-e $work_root) {
  die "live work-root identity differs\n"
    unless $identity_for{work_root} eq live_identity($work_root);
}
my $system_tool_path = $identity_path_for{system_tool_path};
die "Git PATH directory differs from the recorded system-tool path\n"
  unless $git_path{git_path_directory}{path} eq $system_tool_path;
die "Git PATH executable is not derived from the exact system-tool path\n"
  unless $git_path{git_path_executable}{path} eq "$system_tool_path/git";
die "Bash PATH executable is not derived from the exact system-tool path\n"
  unless $git_path{bash_path_executable}{path} eq "$system_tool_path/bash";
die "Gradle PATH executable is not derived from the exact system-tool path\n"
  unless $git_path{gradle_path_executable}{path}
    eq "$system_tool_path/bean-distribution-gradle";
if (-e $system_tool_path) {
  die "live system-tool PATH identity differs\n"
    unless $identity_for{system_tool_path} eq live_identity($system_tool_path);
}
die "Git PATH directory and executable identities alias\n"
  if $git_path{git_path_directory}{identity}
    eq $git_path{git_path_executable}{identity};
for my $role (qw(run-1 run-2)) {
  my $clone_role = $role eq "run-1" ? "source_clone_1" : "source_clone_2";
  my $clone_root = $identity_path_for{$clone_role};
  die "run Git store root differs from the exact clone role\n"
    unless $git_store{$role}{root} eq $clone_root;
  die "run Git common directory is not derived from the exact clone root\n"
    unless $git_store{$role}{common} eq "$clone_root/.git";
}
die "live coordinator Git common-directory identity differs\n"
  unless $git_store{coordinator}{common_identity}
    eq live_identity($coordinator_git_common);
die "live candidate Git common-directory identity differs\n"
  unless $git_store{candidate}{common_identity}
    eq live_identity($source_git_common);
die "live coordinator Git object-store identity differs\n"
  unless $git_store{coordinator}{objects_identity}
    eq live_identity($coordinator_git_objects);
die "live candidate Git object-store identity differs\n"
  unless $git_store{candidate}{objects_identity}
    eq live_identity($source_git_objects);
for my $external (
  $repository, $coordinator_repository, $bundle, $artifact_repository
) {
  die "recorded work root aliases or contains an external proof root\n"
    if $work_root eq $external
      || index("$work_root/", "$external/") == 0
      || index("$external/", "$work_root/") == 0;
}

my $tools = slurp("$bundle/tools.tsv", "tool ledger");
safe_text($tools, "tool ledger");
my @tool_line = split /\n/, $tools;
die "tool ledger header mismatch\n"
  unless @tool_line && $tool_line[0] eq "path\tsha256";
my %tool;
for my $index (1 .. $#tool_line) {
  my ($path, $sha, @extra) = split /\t/, $tool_line[$index], -1;
  safe_path($path, "tool ledger");
  die "tool ledger row is malformed\n"
    unless !@extra && defined($sha) && $sha =~ /\A[0-9a-f]{64}\z/;
  die "tool ledger repeats $path\n" if $tool{$path}++;
  die "tool ledger path is not committed: $path\n" unless -f "$repository/$path";
  die "tool ledger SHA-256 mismatch: $path\n"
    unless sha256_hex(slurp("$repository/$path", $path)) eq $sha;
}
my @required_tool = qw(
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
);
for my $path (@required_tool) {
  die "tool ledger omits $path\n" unless $tool{$path};
}
die "tool ledger contains an unexpected path\n"
  unless keys(%tool) == @required_tool;

my $tuple = parse_properties(
  "$bundle/inputs/artifact-tuple.properties",
  "artifact tuple",
  qw(format cut_sha version ledger_sha256 repository_tree_sha256)
);
die "artifact tuple format mismatch\n"
  unless $tuple->{format} eq "bean-local-split-artifact-tuple-v1";
die "artifact tuple CUT_SHA mismatch\n" unless $tuple->{cut_sha} eq $source_sha;
die "artifact tuple version mismatch\n" unless $tuple->{version} eq $manifest{version};
die "artifact tuple contains a malformed SHA-256\n"
  unless $tuple->{ledger_sha256} =~ /\A[0-9a-f]{64}\z/
    && $tuple->{repository_tree_sha256} =~ /\A[0-9a-f]{64}\z/;
my $artifact_tree_material = "";
for my $path (sort keys %$artifact_snapshot_tree) {
  next unless $artifact_snapshot_tree->{$path}{type} eq "file";
  $artifact_tree_material .=
    "$artifact_snapshot_tree->{$path}{sha}  ./$path\n";
}
die "artifact snapshot tree differs from the embedded artifact tuple\n"
  unless sha256_hex($artifact_tree_material) eq $tuple->{repository_tree_sha256};

print "format=$manifest{format}\n";
print "source_sha=$manifest{source_sha}\n";
print "version=$manifest{version}\n";
print "platform=$manifest{platform}\n";
print "scope=$manifest{scope}\n";
print "census_authority=$execution->{census_authority}\n";
print "verified_rows=DIST-BITGONG,DIST-KALXAS\n";
print "manifest_sha256=" . sha256_hex($manifest_bytes) . "\n";
PERL
then
  validation=$(cat "$validation_file")
else
  fail "bundle validation failed"
fi

version="0.1.0-cut.${source_sha:0:12}"
assert_verifier_runtime_root_identity "source-bound verifier execution"
assert_verifier_git_path_authority "source-bound verifier execution"
run_bound_verifier_source_bash \
  "$ROOT" scripts/verify-local-artifact-repository.sh \
  --source-repository "$repository" \
  --source-sha "$source_sha" \
  --artifact-tuple "$bundle/inputs/artifact-tuple.properties" \
  "$artifact_repository" >/dev/null \
  || fail "live artifact repository differs from the embedded source-bound tuple"
for owner in zw3rk bitgongjakso kalxas; do
  run_bound_verifier_source_bash \
    "$ROOT" scripts/architecture/verify-owner-cold-proof-bundle.sh \
    --repository "$repository" \
    --bundle "$bundle/inputs/owner-proofs/$owner" \
    --owner "$owner" \
    --cut-sha "$source_sha" \
    --version "$version" >/dev/null \
    || fail "$owner embedded owner proof failed source-bound verification"
done

final_gradle_version=$(
  GRADLE_USER_HOME="$runtime_tmp/gradle-version-cache-final" \
    "$expected_gradle" --version \
      "-Dorg.gradle.java.home=$expected_java_home" \
      "-Dorg.gradle.java.installations.paths=$expected_java_home" \
      -Dorg.gradle.java.installations.auto-detect=false \
      2>/dev/null \
    | awk '/^Gradle / && !seen { version = $2; seen = 1 } END { if (seen) print version }'
)
assert_verifier_runtime_root_identity "final Gradle version observation"
assert_verifier_git_path_authority "final Gradle version observation"
[[ "$final_gradle_version" == "$gradle_version" ]] \
  || fail "runtime Gradle version changed during verification"
runtime_final="$runtime_tmp/runtime-tools-final.tsv"
write_runtime_expected "$runtime_final" "$final_gradle_version"
cmp -s "$runtime_expected" "$runtime_final" \
  || fail "runtime tool authority changed during standalone verification"
jdk_closure_final="$runtime_tmp/jdk-closure-final.tsv"
write_jdk_closure_authority "$expected_java_home" "$jdk_closure_final"
cmp -s "$jdk_closure_expected" "$jdk_closure_final" \
  || fail "JDK closure authority changed during standalone verification"
sanitize_runtime_injection_environment
runtime_environment_final="$runtime_tmp/runtime-environment-final.tsv"
write_runtime_environment_expected "$runtime_environment_final"
cmp -s "$runtime_environment_expected" "$runtime_environment_final" \
  || fail "runtime injection environment changed during standalone verification"
final_candidate_authority=$(
  assert_exact_repository_authority \
    "$repository" "candidate source repository" "$source_sha"
)
final_coordinator_authority=$(
  assert_exact_repository_authority \
    "$ROOT" "coordinator script root" "$source_sha"
)
[[ "$final_candidate_authority" == "$candidate_authority" ]] \
  || fail "candidate source repository authority changed during verification"
[[ "$final_coordinator_authority" == "$coordinator_authority" ]] \
  || fail "coordinator source repository authority changed during verification"
assert_verifier_git_path_authority "final verification"

printf '%s\n' "$validation"
printf 'PASS: verified local split distribution proof\n'
