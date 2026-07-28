#!/bin/bash -p
# Verify immutable current-platform native evidence for the local three-owner split.

bootstrap_fail() {
  printf 'verify-local-split-native-proof: %s\n' "$*" >&2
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
ROOT=
repository=
bundle=
allow_fixture=0
gradle=
java=
cargo=
rustc=
git_tool=
perl_tool=
tool_root_override=
bound_bundle_identity=

usage() {
  cat <<'USAGE'
Usage: verify-local-split-native-proof.sh [--allow-fixture] \
  --repository CLEAN_EXACT_SHA_NO_LOCAL_CLONE --bundle IMMUTABLE_NATIVE_PROOF \
  --gradle ABSOLUTE_EXECUTABLE --java ABSOLUTE_EXECUTABLE \
  --cargo ABSOLUTE_EXECUTABLE --rustc ABSOLUTE_EXECUTABLE --git ABSOLUTE_EXECUTABLE
  --perl ABSOLUTE_IMMUTABLE_EXECUTABLE \
  [--bound-bundle-identity DEVICE:INODE]

Fixture evidence is test-only. Production evidence is current-platform local evidence and grants
no D08, remote publication, deployment, credential, or live-system authority.
USAGE
}

fail() {
  printf 'verify-local-split-native-proof: %s\n' "$*" >&2
  exit 1
}

while (($#)); do
  case "$1" in
    --allow-fixture) allow_fixture=1 ;;
    --repository) shift; repository=${1-} ;;
    --bundle) shift; bundle=${1-} ;;
    --gradle) shift; gradle=${1-} ;;
    --java) shift; java=${1-} ;;
    --cargo) shift; cargo=${1-} ;;
    --rustc) shift; rustc=${1-} ;;
    --git) shift; git_tool=${1-} ;;
    --perl) shift; perl_tool=${1-} ;;
    --tool-root) shift; tool_root_override=${1-} ;;
    --bound-bundle-identity) shift; bound_bundle_identity=${1-} ;;
    -h|--help) usage; exit 0 ;;
    *) fail "unknown option: $1" ;;
  esac
  shift
done

[[ -n "$repository" ]] || fail "--repository is required"
[[ -n "$bundle" ]] || fail "--bundle is required"
for required in gradle java cargo rustc git_tool perl_tool; do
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

canonical_directory() {
  local path=$1
  local label=$2
  [[ ! "$path" =~ [[:cntrl:]=] ]] || fail "$label path contains a forbidden byte"
  [[ "$path" == /* && -d "$path" && ! -L "$path" ]] \
    || fail "$label must be an absolute existing non-symlink directory"
  local physical
  physical=$(cd "$path" && pwd -P)
  [[ "$physical" == "$path" ]] || fail "$label must be canonical"
  printf '%s\n' "$physical"
}

entry_mode() {
  if stat -c '%a' "$1" >/dev/null 2>&1; then
    stat -c '%a' "$1"
  else
    stat -f '%Lp' "$1"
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

descriptor_mode() {
  "$perl_tool" -e '
    use strict;
    use warnings;
    my $descriptor = shift;
    open my $handle, "<&=$descriptor"
      or die "cannot duplicate descriptor $descriptor: $!\n";
    my @entry = stat($handle);
    @entry or die "cannot stat descriptor $descriptor: $!\n";
    printf "%o\n", $entry[2] & 07777;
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

canonical_immutable_executable() {
  local path=$1
  local label=$2
  [[ ! "$path" =~ [[:cntrl:]=] ]] || fail "$label path contains a forbidden byte"
  [[ "$path" == /* && -f "$path" && -x "$path" && ! -L "$path" ]] \
    || fail "$label must be an absolute executable non-symlink regular file"
  local parent name physical mode links owner
  parent=${path%/*}
  name=${path##*/}
  parent=$(canonical_directory "$parent" "$label parent")
  physical="$parent/$name"
  [[ "$physical" == "$path" ]] || fail "$label must be canonical"
  if stat -c '%a' "$path" >/dev/null 2>&1; then
    mode=$(stat -c '%a' "$path")
    links=$(stat -c '%h' "$path")
  else
    mode=$(stat -f '%Lp' "$path")
    links=$(stat -f '%l' "$path")
    owner=$(stat -f '%u' "$path")
  fi
  if stat -c '%u' "$path" >/dev/null 2>&1; then
    owner=$(stat -c '%u' "$path")
  fi
  if [[ "$owner" == 0 ]]; then
    (( (8#$mode & 8#022) == 0 )) || fail "$label must be immutable"
  else
    (( (8#$mode & 8#222) == 0 )) || fail "$label must be immutable"
  fi
  [[ "$links" == 1 ]] || fail "$label must not be a hard link"
  assert_immutable_executable_ancestry "$parent" "$label" "$owner"
  printf '%s\n' "$path"
}

assert_immutable_executable_ancestry() {
  local directory=$1
  local label=$2
  local child_owner=$3
  local owner physical sealed=0
  while :; do
    [[ -d "$directory" && ! -L "$directory" ]] \
      || fail "$label ancestor must be an existing non-symlink directory: $directory"
    physical=$(cd "$directory" && pwd -P)
    [[ "$physical" == "$directory" ]] \
      || fail "$label ancestor must be canonical: $directory"
    owner=$(entry_owner "$directory")
    if caller_can_replace_child "$directory" "$child_owner"; then
      if ((allow_fixture)) && ((sealed > 0)); then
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

perl_tool=$(canonical_immutable_executable "$perl_tool" "Perl executable")
if [[ -n "$tool_root_override" ]]; then
  ROOT=$tool_root_override
else
  ROOT=$(cd "$script_directory/../.." && pwd -P)
fi
ROOT=$(canonical_directory "$ROOT" "tool root")
repository=$(canonical_directory "$repository" "source repository")
if [[ -n "$bound_bundle_identity" ]]; then
  [[ "$bundle" == "." \
    && "$bound_bundle_identity" =~ ^[0-9]+:[0-9]+$ \
    && -d . && ! -L . \
    && "$(entry_identity .)" == "$bound_bundle_identity" ]] \
    || fail "descriptor-bound native proof bundle identity mismatch"
  bundle_authority=$(pwd -P)
else
  bundle=$(canonical_directory "$bundle" "native proof bundle")
  bundle_authority=$bundle
fi

[[ -d "${TMPDIR:-/tmp}" ]] || fail "validation output parent must exist"
validation_parent=$(cd "${TMPDIR:-/tmp}" && pwd -P)
validation_directory=$(mktemp -d "$validation_parent/bean-native-proof-validation.XXXXXX")
validation_directory=$(canonical_directory "$validation_directory" "validation output directory")
chmod 0700 "$validation_directory"
validation_directory_identity=$(entry_identity "$validation_directory")
exec 3<"$validation_directory"
[[ "$(descriptor_identity 3)" == "$validation_directory_identity" ]] \
  || fail "validation output directory descriptor identity mismatch"
validation_file="$validation_directory/result"
validation_umask=$(umask)
umask 077
set -C
if ! exec 5>"$validation_file"; then
  set +C
  umask "$validation_umask"
  fail "cannot exclusively create validation result"
fi
set +C
umask "$validation_umask"
exec 4<"$validation_file"
if ((allow_fixture)) \
  && [[ "${BEAN_NATIVE_PROOF_FIXTURE_SWAP_VALIDATION_RESULT_BEFORE_IDENTITY-0}" == 1 ]]; then
  mv "$validation_file" "$validation_file.pre-capture-original"
  printf 'preserve this validation result replacement\n' >"$validation_file"
  printf 'replacement before identity capture\n' \
    >"$validation_directory/validation-result-replacement-sentinel"
fi
validation_file_identity=$(descriptor_identity 4)
[[ "$(descriptor_identity 5)" == "$validation_file_identity" \
  && "$(descriptor_links 4)" == 1 ]] \
  || fail "validation result descriptor identity mismatch"
if [[ ! -f "$validation_file" || -L "$validation_file" \
  || "$(entry_identity "$validation_file" 2>/dev/null || true)" != \
    "$validation_file_identity" ]]; then
  fail "validation result pathname changed before identity capture; preserving both"
fi
"$perl_tool" -MPOSIX=uname -e '
  use strict;
  use warnings;
  my (undef, $name) = @ARGV;
  open my $directory, "<&", \*STDIN
    or die "cannot duplicate validation directory descriptor: $!\n";
  my $directory_fd = fileno($directory);
  my (undef, undef, undef, undef, $machine) = uname();
  my $number =
    $^O eq "darwin" ? 472
    : $^O eq "linux" && $machine =~ /\A(?:x86_64|amd64)\z/ ? 263
    : $^O eq "linux" && $machine =~ /\A(?:arm64|aarch64)\z/ ? 35
    : die "unsupported platform for descriptor-relative validation unlink\n";
  syscall($number, $directory_fd, $name, 0) == 0
    or die "descriptor-relative validation unlink failed: $!\n";
' 0 result 0<&3 || fail "descriptor-relative validation unlink failed"
[[ ! -e "$validation_file" && ! -L "$validation_file" \
  && "$(descriptor_identity 4)" == "$validation_file_identity" \
  && "$(descriptor_identity 5)" == "$validation_file_identity" \
  && "$(descriptor_links 4)" == 0 ]] \
  || fail "validation result did not become an anonymous descriptor-bound inode"
validation_status=0
if LC_ALL=C "$perl_tool" -MCwd=abs_path -MDigest::SHA=sha1_hex,sha256_hex -MFile::Find \
    -MXML::Parser \
    -MFile::Temp=tempdir -MPOSIX=uname - \
    "$ROOT" "$repository" "$bundle" "$bundle_authority" "$allow_fixture" \
    "$gradle" "$java" "$cargo" "$rustc" "$git_tool" "$perl_tool" \
    >&5 2>&1 <<'PERL'
use strict;
use warnings;
use Cwd qw(abs_path);
use Digest::SHA qw(sha1_hex sha256_hex);
use File::Find;
use File::Temp qw(tempdir);
use POSIX qw(uname);

my (
  $root, $repository, $bundle, $bundle_authority, $allow_fixture,
  $expected_gradle, $expected_java, $expected_cargo, $expected_rustc, $expected_git,
  $expected_perl,
) = @ARGV;

sub slurp {
  my ($path, $label) = @_;
  open my $fh, "<:raw", $path or die "cannot read $label: $!\n";
  local $/;
  my $bytes = <$fh>;
  close $fh or die "cannot close $label: $!\n";
  return $bytes;
}

sub file_sha {
  my ($path) = @_;
  return sha256_hex(slurp($path, $path));
}

sub safe_text {
  my ($bytes, $label) = @_;
  die "$label must have exactly one final newline\n"
    unless defined($bytes) && $bytes =~ /\n\z/ && $bytes !~ /\n\n\z/;
  die "$label contains a forbidden control byte\n"
    if $bytes =~ /[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/ || index($bytes, "\r") >= 0;
}

sub safe_relative {
  my ($path, $label) = @_;
  die "$label contains an unsafe path\n"
    unless length($path)
      && $path =~ /\A[A-Za-z0-9._\/-]+\z/
      && $path !~ m{\A/}
      && $path ne "."
      && $path ne ".."
      && $path !~ m{\A\.\./}
      && $path !~ m{/\.\.(?:/|\z)}
      && $path !~ m{//}
      && $path !~ m{/\z};
}

sub safe_absolute {
  my ($path, $label) = @_;
  die "$label contains an unsafe absolute path\n"
    unless length($path)
      && $path =~ m{\A/}
      && $path !~ /[\x00-\x1f\x7f=]/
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
  return (\%value, $bytes);
}

sub file_mode {
  my ($path) = @_;
  my @stat = lstat($path);
  die "cannot stat $path\n" unless @stat;
  return sprintf("%o", $stat[2] & 07777);
}

sub file_identity {
  my ($path) = @_;
  my @stat = lstat($path);
  die "cannot stat $path\n" unless @stat;
  return "$stat[0]:$stat[1]";
}

sub assert_immutable_ancestry {
  my ($path, $label, $permit_fixture_boundary) = @_;
  my @stat = lstat($path);
  die "$label is absent\n" unless @stat;
  die "$label ancestor must be immutable\n"
    if !$permit_fixture_boundary && $stat[4] == $>;
  (my $directory = $path) =~ s{/[^/]+\z}{};
  $directory = "/" unless length($directory);
  my $sealed = 0;
  my $child_owner = $stat[4];
  my %effective_group = map { $_ => 1 } split /\s+/, $);
  while (1) {
    my @directory_stat = lstat($directory);
    die "$label ancestor is absent, a symlink, or not a directory\n"
      unless @directory_stat && -d _ && !-l _;
    die "$label ancestor must be immutable\n"
      if !$permit_fixture_boundary && $directory_stat[4] == $>;
    my $physical = abs_path($directory);
    die "$label ancestor is not canonical\n"
      unless defined($physical) && $physical eq $directory;
    my $caller_writable =
      $> == 0
      || ($directory_stat[4] == $> && ($directory_stat[2] & 0200))
      || ($effective_group{$directory_stat[5]} && ($directory_stat[2] & 0020))
      || ($directory_stat[2] & 0002);
    my $sticky_root_boundary =
      ($directory_stat[2] & 01000)
      && $directory_stat[4] == 0
      && $child_owner == 0
      && $> != 0;
    if ($caller_writable && !$sticky_root_boundary) {
      last if $permit_fixture_boundary && $sealed > 0;
      die "$label ancestor must be immutable\n";
    }
    ++$sealed;
    last if $directory eq "/";
    $child_owner = $directory_stat[4];
    $directory =~ s{/[^/]+\z}{};
    $directory = "/" unless length($directory);
  }
  die "$label has no immutable executable ancestor\n" unless $sealed > 0;
}

sub assert_runtime_executable {
  my ($path, $label) = @_;
  safe_absolute($path, $label);
  my $canonical = abs_path($path);
  die "$label path is not canonical\n"
    unless defined($canonical) && $canonical eq $path;
  my @stat = lstat($path);
  die "$label is absent or not a regular executable\n"
    unless @stat && -f _ && !-l _ && -x _;
  die "$label is mutable\n"
    if ($stat[4] == 0 ? ($stat[2] & 0022) : ($stat[2] & 0222));
  die "$label is a hard link\n" unless $stat[3] == 1;
  assert_immutable_ancestry($path, $label, $allow_fixture);
}

sub path_contains {
  my ($parent, $child) = @_;
  return $child eq $parent || index($child, "$parent/") == 0;
}

sub bound_git_environment {
  my %environment = %ENV;
  delete @environment{grep { /\AGIT_/ } keys %environment};
  $environment{GIT_ATTR_NOSYSTEM} = "1";
  $environment{GIT_CONFIG_COUNT} = "0";
  $environment{GIT_CONFIG_GLOBAL} = "/dev/null";
  $environment{GIT_CONFIG_NOSYSTEM} = "1";
  $environment{GIT_CONFIG_SYSTEM} = "/dev/null";
  $environment{GIT_NO_REPLACE_OBJECTS} = "1";
  return %environment;
}

sub canonical_git_directory {
  my ($path, $label) = @_;
  my @stat = lstat($path);
  die "$label is absent, a symlink, or not a directory\n"
    unless @stat && -d _ && !-l _;
  my $canonical = abs_path($path);
  die "cannot canonicalize $label\n"
    unless defined($canonical) && $canonical eq $path;
  return $canonical;
}

sub git_common_directory {
  my ($git, $path) = @_;
  my $common = git_output(
    $git, "-C", $path, "rev-parse", "--path-format=absolute", "--git-common-dir"
  );
  return canonical_git_directory($common, "Git common directory");
}

sub git_object_directory {
  my ($git, $path) = @_;
  my $objects = git_output(
    $git, "-C", $path, "rev-parse", "--path-format=absolute", "--git-path", "objects"
  );
  return canonical_git_directory($objects, "Git object directory");
}

sub repository_config_record {
  my ($git, $path, $label) = @_;
  my $git_dir = git_output($git, "-C", $path, "rev-parse", "--absolute-git-dir");
  my $common = git_output(
    $git, "-C", $path, "rev-parse", "--path-format=absolute", "--git-common-dir"
  );
  my @record;
  for my $config ("$common/config", "$git_dir/config.worktree") {
    next if $config ne "$common/config" && !-e $config && !-l $config;
    my @stat = lstat($config);
    die "$label has unsafe repository-local Git configuration storage\n"
      unless @stat && -f _ && !-l _;
    die "$label repository-local Git configuration must not be a hard link\n"
      unless $stat[3] == 1;
    push @record, join(
      "\t",
      $config,
      sprintf("%04o", $stat[2] & 07777),
      "$stat[0]:$stat[1]",
      $stat[7],
      file_sha($config),
    );
  }
  return join("\n", @record) . "\n";
}

sub assert_no_git_alternates {
  my ($git, $path, $label) = @_;
  my $git_dir = git_output($git, "-C", $path, "rev-parse", "--absolute-git-dir");
  my $common = git_common_directory($git, $path);
  my %directory = ($git_dir => 1, $common => 1);
  for my $directory (keys %directory) {
    my $objects = "$directory/objects";
    if (-e $objects || -l $objects) {
      die "$label has a symlink or special entry in Git object storage\n"
        unless -d $objects && !-l $objects;
      find(
        {
          no_chdir => 1,
          follow => 0,
          wanted => sub {
            my @stat = lstat($File::Find::name);
            die "$label has a symlink or special entry in Git object storage\n"
              unless @stat && (-d _ || -f _) && !-l _;
            die "$label Git object file must not be a hard link\n"
              if -f _ && $stat[3] != 1;
          },
        },
        $objects,
      );
    }
    die "$label has legacy Git grafts\n"
      if -e "$directory/info/grafts" || -l "$directory/info/grafts";
    die "$label is shallow\n"
      if -e "$directory/shallow" || -l "$directory/shallow";
    die "$label has Git alternates\n"
      if -e "$directory/objects/info/alternates"
        || -l "$directory/objects/info/alternates";
    die "$label has Git HTTP alternates\n"
      if -e "$directory/objects/info/http-alternates"
        || -l "$directory/objects/info/http-alternates";
    if (-d "$directory/objects/pack" && !-l "$directory/objects/pack") {
      opendir my $pack, "$directory/objects/pack"
        or die "cannot inspect $label Git pack directory: $!\n";
      my @promisor = grep { /[.]promisor\z/ } readdir $pack;
      closedir $pack or die "cannot close $label Git pack directory: $!\n";
      die "$label has promisor object state\n" if @promisor;
    }
  }
}

sub parse_junit_suite {
  my ($path, $class, $expected) = @_;
  my $xml = slurp($path, "$class JUnit XML");
  safe_text($xml, "$class JUnit XML");
  my ($depth, $root_count) = (0, 0);
  my (@actual, %seen);
  my $parser = XML::Parser->new(
    NoExpand => 1,
    Handlers => {
      Doctype => sub { die "JUnit XML must not contain a doctype\n" },
      ExternEnt => sub { die "JUnit XML must not contain an external entity\n" },
      Start => sub {
        my ($expat, $element, %attribute) = @_;
        if ($depth == 0) {
          die "JUnit suite root mismatch\n" unless $element eq "testsuite";
          ++$root_count;
          my $count = @{$expected};
          die "JUnit suite identity mismatch\n"
            unless defined($attribute{name}) && $attribute{name} eq $class;
          die "JUnit suite was skipped or failed\n"
            unless defined($attribute{tests}) && $attribute{tests} eq "$count"
              && defined($attribute{skipped}) && $attribute{skipped} eq "0"
              && defined($attribute{failures}) && $attribute{failures} eq "0"
              && defined($attribute{errors}) && $attribute{errors} eq "0";
        } elsif ($element eq "testcase") {
          die "JUnit testcase is not a direct suite child\n" unless $depth == 1;
          die "JUnit testcase structure mismatch\n"
            unless defined($attribute{name})
              && defined($attribute{classname})
              && $attribute{classname} eq $class;
          my $name = $attribute{name};
          $name =~ s/\(\)\z//;
          die "JUnit testcase repeats a name\n" if $seen{$name}++;
          push @actual, $name;
        } elsif ($element eq "skipped" || $element eq "failure" || $element eq "error") {
          die "JUnit suite was skipped or failed\n";
        } elsif ($depth == 1
          && $element ne "properties"
          && $element ne "system-out"
          && $element ne "system-err") {
          die "JUnit suite has an unexpected direct child\n";
        }
        ++$depth;
      },
      End => sub {
        --$depth;
        die "JUnit XML nesting underflow\n" if $depth < 0;
      },
    },
  );
  eval { $parser->parse($xml); 1 }
    or die "JUnit testcase structure mismatch: $@";
  die "JUnit suite root mismatch\n" unless $root_count == 1 && $depth == 0;
  die "JUnit testcase mismatch\n"
    unless join("\0", sort @actual) eq join("\0", sort @{$expected});
}

sub git_output {
  my ($git, @argument) = @_;
  local %ENV = bound_git_environment();
  open my $fh, "-|", $git,
    "-c", "core.fsmonitor=false",
    "-c", "core.hooksPath=/dev/null",
    "-c", "core.attributesFile=/dev/null",
    @argument or die "cannot execute bound Git\n";
  local $/;
  my $output = <$fh>;
  close $fh or die "bound Git command failed: @argument\n";
  $output //= "";
  $output =~ s/\n\z//;
  return $output;
}

sub git_optional_output {
  my ($git, @argument) = @_;
  local %ENV = bound_git_environment();
  open my $fh, "-|", $git,
    "-c", "core.fsmonitor=false",
    "-c", "core.hooksPath=/dev/null",
    "-c", "core.attributesFile=/dev/null",
    @argument or die "cannot execute bound Git\n";
  local $/;
  my $output = <$fh>;
  close $fh;
  my $status = $?;
  die "bound Git optional command failed: @argument\n"
    unless $status == 0 || $status == 256;
  $output //= "";
  $output =~ s/\n\z//;
  return $output;
}

sub command_output {
  my ($environment, $executable, @argument) = @_;
  assert_runtime_executable($executable, "bound runtime tool");
  pipe(my $reader, my $writer) or die "cannot create tool-version pipe: $!\n";
  my $pid = fork();
  die "cannot fork tool-version command: $!\n" unless defined $pid;
  if ($pid == 0) {
    close $reader;
    open STDOUT, ">&", $writer or die "cannot redirect tool stdout: $!\n";
    open STDERR, ">&", $writer or die "cannot redirect tool stderr: $!\n";
    close $writer;
    my %child_environment =
      $executable eq $expected_git ? bound_git_environment() : %ENV;
    delete @child_environment{
      qw(JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS JAVA_OPTS GRADLE_OPTS)
    };
    @child_environment{keys %{$environment}} = values %{$environment};
    local %ENV = %child_environment;
    exec {$executable} $executable, @argument;
    die "cannot execute bound runtime tool: $!\n";
  }
  close $writer;
  local $/;
  my $output = <$reader>;
  close $reader or die "cannot close tool-version pipe\n";
  waitpid($pid, 0);
  die "bound runtime tool version command failed\n" unless $? == 0;
  assert_runtime_executable($executable, "bound runtime tool");
  return $output // "";
}

sub execution_log_body {
  my ($path, $run, $command, $terminal) = @_;
  my $bytes = require_execution_log($path, $run, $command, $terminal);
  my @line = split /\n/, $bytes;
  return join("\n", @line[3 .. $#line - 1]) . "\n";
}

sub require_execution_log {
  my ($path, $run, $command, $terminal) = @_;
  my $bytes = slurp($path, "$command execution log");
  safe_text($bytes, "$command execution log");
  my @line = split /\n/, $bytes;
  die "execution log run marker mismatch: $path expected $run/$command\n"
    unless @line >= 4
      && $line[0] eq "format=bean-local-split-native-execution-log-v1"
      && $line[1] eq "run=$run"
      && $line[2] eq "command=$command";
  die "$command execution log terminal marker mismatch\n"
    unless $line[-1] eq "terminal=$terminal";
  return $bytes;
}

my $manifest_path = "$bundle/manifest.tsv";
my $manifest_bytes = slurp($manifest_path, "native proof manifest");
safe_text($manifest_bytes, "native proof manifest");
my @manifest_line = split /\n/, $manifest_bytes;
my @manifest_key = qw(
  format source_sha source_tree version platform rows scope authority
);
die "native proof manifest is truncated\n"
  unless @manifest_line >= @manifest_key + 2;
my %manifest;
for my $index (0 .. $#manifest_key) {
  my ($key, $value) = split /=/, $manifest_line[$index], 2;
  die "native proof manifest metadata is malformed\n"
    unless defined($value)
      && $key eq $manifest_key[$index]
      && length($value)
      && index($value, "=") < 0;
  $manifest{$key} = $value;
}
die "native proof format mismatch\n"
  unless $manifest{format} eq "bean-local-split-native-proof-v1";
die "native proof source SHA is malformed\n"
  unless $manifest{source_sha} =~ /\A[0-9a-f]{40}\z/;
die "native proof source tree is malformed\n"
  unless $manifest{source_tree} =~ /\A[0-9a-f]{40}\z/;
die "native proof rows mismatch\n"
  unless $manifest{rows}
    eq "NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE";
die "native proof scope mismatch\n"
  unless $manifest{scope} eq "CURRENT-PLATFORM-NATIVE-RUNTIME-ONLY";
die "native proof authority mismatch\n"
  unless $manifest{authority}
    eq "ADR-0041-LOCAL-ONLY-NOT-REMOTE-NOT-DEPLOYMENT-NOT-D08";
die "native proof manifest payload header mismatch\n"
  unless $manifest_line[@manifest_key] eq "path\tsha256";

if ($allow_fixture) {
  die "fixture proof platform mismatch\n"
    unless $manifest{platform} eq "fixture/fixture";
} else {
  die "fixture proof requires --allow-fixture\n"
    if $manifest{platform} eq "fixture/fixture";
  die "native proof platform is unsupported\n"
    unless $manifest{platform} =~ /\A(?:darwin|linux)\/(?:aarch64|x86_64)\z/;
  my $actual_os = $^O eq "darwin" ? "darwin" : $^O eq "linux" ? "linux" : "";
  my (undef, undef, undef, undef, $machine) = uname();
  my $actual_arch =
    $machine =~ /\A(?:arm64|aarch64)\z/ ? "aarch64"
    : $machine =~ /\A(?:x86_64|amd64)\z/ ? "x86_64"
    : "";
  die "native proof platform differs from current machine\n"
    unless length($actual_os)
      && length($actual_arch)
      && $manifest{platform} eq "$actual_os/$actual_arch";
}

my (%payload, @payload_order);
for my $index (@manifest_key + 1 .. $#manifest_line) {
  my ($path, $sha, @extra) = split /\t/, $manifest_line[$index], -1;
  die "native proof manifest payload row is malformed\n"
    unless !@extra && defined($sha) && $sha =~ /\A[0-9a-f]{64}\z/;
  safe_relative($path, "native proof manifest");
  die "native proof manifest repeats payload path\n" if exists $payload{$path};
  $payload{$path} = $sha;
  push @payload_order, $path;
}
die "native proof manifest has no payload\n" unless @payload_order;
die "native proof manifest payload is not strictly sorted\n"
  unless join("\0", @payload_order) eq join("\0", sort @payload_order);

my $extension =
  $manifest{platform} eq "fixture/fixture" ? "fixture"
  : $manifest{platform} =~ /\Adarwin\// ? "dylib"
  : "so";
my @junit = (
  "TEST-com.zw3rk.bean.crypto.Bls12381KeygenTest.xml",
  "TEST-com.zw3rk.bean.crypto.sodium.Ed25519BatchNativeTest.xml",
  "TEST-com.zw3rk.bean.crypto.sodium.SodiumEd25519Test.xml",
  "TEST-com.zw3rk.bean.node.ProcessMemoryTest.xml",
  "TEST-com.zw3rk.bean.storage.RawUtxoStoreTest.xml",
);
my @log = qw(cargo-build crypto diffusion storage node-classes node-smoke);
my @version = qw(cargo child-git git gradle java perl rustc);
my @native = (
  "libblst.$extension",
  "libed25519batch.$extension",
  "libsecp256k1.$extension",
  "libsodium.$extension",
);
my %expected_payload = map { $_ => 1 } qw(
  actual-arguments.tsv
  execution-environment.properties
  expected-arguments.tsv
  gradle-native-proof.init.gradle
  source-inputs.tsv
  system-tools.tsv
  tools.tsv
);
for my $run (qw(one two)) {
  $expected_payload{"runs/$run/junit/$_"} = 1 for @junit;
  $expected_payload{"runs/$run/logs/$_.log"} = 1 for @log;
  $expected_payload{"runs/$run/versions/$_.log"} = 1 for @version;
  $expected_payload{"runs/$run/native/$_"} = 1 for @native;
  $expected_payload{"runs/$run/native-libraries.tsv"} = 1;
  $expected_payload{"runs/$run/java-runtime.tsv"} = 1;
  $expected_payload{"runs/$run/result.properties"} = 1;
  $expected_payload{"runs/$run/source-checkout.tsv"} = 1;
  $expected_payload{"runs/$run/tree.tsv"} = 1;
}
die "manifest payload inventory mismatch\n"
  unless join("\0", sort keys %payload) eq join("\0", sort keys %expected_payload);

my (%actual_file, %actual_dir);
my @bundle_stat = lstat($bundle);
die "cannot stat native proof bundle\n" unless @bundle_stat;
die "native proof bundle must be immutable\n" if $bundle_stat[2] & 0222;
find(
  {
    no_chdir => 1,
    follow => 0,
    wanted => sub {
      my $absolute = $File::Find::name;
      return if $absolute eq $bundle;
      (my $relative = $absolute) =~ s{\A\Q$bundle/\E}{};
      safe_relative($relative, "native proof bundle");
      my @stat = lstat($absolute);
      die "cannot stat native proof entry\n" unless @stat;
      if (-d _) {
        die "native proof entry must be immutable: $relative\n"
          if $stat[2] & 0222;
        $actual_dir{$relative} = 1;
      } elsif (-f _) {
        die "native proof entry must be immutable: $relative\n"
          if $stat[2] & 0222;
        die "native proof file must not be a hard link: $relative\n"
          unless $stat[3] == 1;
        $actual_file{$relative} = 1;
      } else {
        die "native proof contains a symlink or special entry: $relative\n";
      }
    },
  },
  $bundle,
);
my %expected_file = (%expected_payload, "manifest.tsv" => 1);
die "bundle file inventory differs\n"
  unless join("\0", sort keys %actual_file) eq join("\0", sort keys %expected_file);
my %expected_dir;
for my $path (keys %expected_file) {
  my $parent = $path;
  while ($parent =~ s{/[^/]+\z}{}) {
    $expected_dir{$parent} = 1;
  }
}
die "bundle directory inventory differs\n"
  unless join("\0", sort keys %actual_dir) eq join("\0", sort keys %expected_dir);
die "native proof bundle must be disjoint from both authority repositories\n"
  if path_contains($root, $bundle_authority)
    || path_contains($bundle_authority, $root)
    || path_contains($repository, $bundle_authority)
    || path_contains($bundle_authority, $repository);
for my $path (keys %payload) {
  die "native proof payload hash mismatch: $path\n"
    unless file_sha("$bundle/$path") eq $payload{$path};
}

my $expected_arguments = <<'ARGUMENTS';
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
die "native proof expected tool arguments differ\n"
  unless slurp("$bundle/expected-arguments.tsv", "expected arguments") eq $expected_arguments;

my $expected_gradle_init = <<'GRADLE_INIT';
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
die "native proof Gradle init authority differs\n"
  unless slurp("$bundle/gradle-native-proof.init.gradle", "Gradle init authority")
    eq $expected_gradle_init;

my %expected_argument;
my @expected_argument_line = split /\n/, $expected_arguments;
die "expected argument header mismatch\n"
  unless shift(@expected_argument_line) eq "command\targuments";
my ($environment, $environment_bytes) = parse_properties(
  "$bundle/execution-environment.properties",
  "execution environment",
  qw(
    format java_home java_executable git_executable git_sha256 perl_executable
    perl_sha256 child_git path system_path git_environment perl_environment
    java_environment rust_environment
  ),
);
die "execution environment format mismatch\n"
  unless $environment->{format} eq "bean-local-split-native-execution-environment-v1";
die "execution environment Java path mismatch\n"
  unless $environment->{java_executable} eq $expected_java
    && $environment->{java_home} . "/bin/java" eq $expected_java;
safe_absolute($environment->{java_home}, "execution environment Java home");
safe_absolute($environment->{java_executable}, "execution environment Java executable");
die "execution environment Java home is not canonical\n"
  unless defined(abs_path($environment->{java_home}))
    && abs_path($environment->{java_home}) eq $environment->{java_home};
die "execution environment Git path mismatch\n"
  unless $environment->{git_executable} eq $expected_git
    && $environment->{git_sha256} =~ /\A[0-9a-f]{64}\z/
    && file_sha($expected_git) eq $environment->{git_sha256};
die "execution environment Perl path mismatch\n"
  unless $environment->{perl_executable} eq $expected_perl
    && $environment->{perl_sha256} =~ /\A[0-9a-f]{64}\z/
    && file_sha($expected_perl) eq $environment->{perl_sha256};
die "execution environment child Git authority mismatch\n"
  unless $environment->{child_git} eq "SEALED_PRIVATE_SYMLINK_TO_EXPLICIT_GIT"
    && $environment->{path}
      eq "BOUND_CHILD_GIT_SHIM_PREPENDED_TO_FIXED_ROOT_OWNED_SYSTEM_PATH"
    && $environment->{system_path}
      eq "FIXED_ROOT_OWNED_USR_BIN_AND_BIN_ONLY"
    && $environment->{git_environment}
      eq "ALL_AMBIENT_GIT_VARIABLES_REJECTED_CONFIG_AND_REPOSITORY_STATE_BOUND"
    && $environment->{perl_environment}
      eq "EXPLICIT_IMMUTABLE_PERL_ALL_AMBIENT_PERL_VARIABLES_REJECTED"
    && $environment->{java_environment}
      eq "JAVA_HOME_AND_JDK25_BOUND_ALL_JVM_LAUNCHER_INJECTION_UNSET"
    && $environment->{rust_environment}
      eq "PRIVATE_CARGO_HOME_AND_TARGET_EXPLICIT_RUSTC_WRAPPERS_UNSET";
for my $line (@expected_argument_line) {
  my ($command, $arguments, @extra) = split /\t/, $line, -1;
  die "expected argument row is malformed\n"
    unless !@extra && defined($arguments) && !exists($expected_argument{$command});
  $arguments =~ s/[.]PLATFORM\b/.$extension/g;
  $expected_argument{$command} = $arguments;
}
my $actual_argument_bytes =
  slurp("$bundle/actual-arguments.tsv", "actual argument ledger");
safe_text($actual_argument_bytes, "actual argument ledger");
my @actual_argument_line = split /\n/, $actual_argument_bytes;
die "actual argument ledger header mismatch\n"
  unless shift(@actual_argument_line) eq "run\tcommand\tindex\targument";
my @command_order = qw(
  gradle-version java-version cargo-version rustc-version git-version perl-version
  child-git-version cargo-build crypto-tests diffusion-test storage-test node-classes node-smoke
);
my %actual_argument;
my %seen_command;
for my $line (@actual_argument_line) {
  my ($run, $command, $index, $argument, @extra) = split /\t/, $line, -1;
  die "actual tool argument row is malformed\n"
    unless !@extra
      && defined($argument)
      && ($run eq "one" || $run eq "two")
      && exists($expected_argument{$command})
      && $index =~ /\A(?:0|[1-9][0-9]*)\z/;
  my $key = "$run\0$command";
  die "actual tool argument index is not contiguous\n"
    unless $index == @{$actual_argument{$key} //= []};
  push @{$actual_argument{$key}}, $argument;
  $seen_command{$key} = 1;
}
for my $run (qw(one two)) {
  for my $command (@command_order) {
    my $key = "$run\0$command";
    die "actual tool arguments omit a command\n" unless exists $seen_command{$key};
    my @argument = @{$actual_argument{$key}};
    my %command_tool = (
      "gradle-version" => "TOOL:gradle",
      "java-version" => "TOOL:java",
      "cargo-version" => "TOOL:cargo",
      "rustc-version" => "TOOL:rustc",
      "git-version" => "TOOL:git",
      "perl-version" => "TOOL:perl",
      "child-git-version" => "CHILD:git",
      "cargo-build" => "TOOL:cargo",
      "crypto-tests" => "TOOL:gradle",
      "diffusion-test" => "TOOL:gradle",
      "storage-test" => "TOOL:gradle",
      "node-classes" => "TOOL:gradle",
      "node-smoke" => "TOOL:java",
    );
    die "actual tool executable argument mismatch\n"
      unless shift(@argument) eq $command_tool{$command};
    die "actual tool arguments mismatch\n"
      unless join(" ", @argument) eq $expected_argument{$command};
  }
}

my @source_input = (
  "config/architecture/bean-supported-api.tsv",
  "config/architecture/r12-native-proof-rows.tsv",
  "crypto-ffi-sodium/native/ed25519-batch/Cargo.lock",
  "crypto-ffi-sodium/native/ed25519-batch/Cargo.toml",
  "crypto-ffi-sodium/native/ed25519-batch/src/lib.rs",
  "crypto-ffi-sodium/src/test/java/com/zw3rk/bean/crypto/Bls12381KeygenTest.java",
  "crypto-ffi-sodium/src/test/java/com/zw3rk/bean/crypto/sodium/Ed25519BatchNativeTest.java",
  "crypto-ffi-sodium/src/test/java/com/zw3rk/bean/crypto/sodium/SodiumEd25519Test.java",
  "node-app/src/main/java/com/zw3rk/bean/node/NodeDistributionNativeSmokeMain.java",
  "node-app/src/test/java/com/zw3rk/bean/node/ProcessMemoryTest.java",
  "scripts/architecture/run-local-split-native-proof.sh",
  "scripts/architecture/verify-local-split-native-proof.sh",
  "storage/src/test/java/com/zw3rk/bean/storage/RawUtxoStoreTest.java",
);
my $source_bytes = slurp("$bundle/source-inputs.tsv", "source input ledger");
safe_text($source_bytes, "source input ledger");
my @source_line = split /\n/, $source_bytes;
die "source input ledger header mismatch\n"
  unless shift(@source_line) eq "path\tsha256";
die "source input ledger inventory mismatch\n"
  unless @source_line == @source_input;
for my $index (0 .. $#source_input) {
  my ($path, $sha, @extra) = split /\t/, $source_line[$index], -1;
  die "source input ledger row mismatch\n"
    unless !@extra
      && defined($sha)
      && $path eq $source_input[$index]
      && $sha =~ /\A[0-9a-f]{64}\z/
      && -f "$repository/$path"
      && !-l "$repository/$path"
      && file_sha("$repository/$path") eq $sha;
}

my $expected_native_rows = <<'NATIVE_ROWS';
row_id	row_module	evidence_location	evidence
NATIVE-CRYPTO	crypto-ffi-sodium	crypto-ffi-sodium+node-app	SodiumEd25519Test;Bls12381KeygenTest;Ed25519BatchNativeTest;NodeDistributionNativeSmokeMain
NATIVE-NODE.DIFFUSION	node-diffusion	node-app	ProcessMemoryTest.residentIsPlausibleOnDarwinOrLinux
NATIVE-STORAGE	storage	storage	RawUtxoStoreTest.reopenPersisted
NATIVE_ROWS
die "native row contract mismatch\n"
  unless slurp(
    "$repository/config/architecture/r12-native-proof-rows.tsv",
    "native row contract",
  ) eq $expected_native_rows;
my $census_bytes = slurp(
  "$repository/config/architecture/bean-supported-api.tsv",
  "supported API census",
);
safe_text($census_bytes, "supported API census");
my @census_line = split /\n/, $census_bytes;
my @census_header = split /\t/, shift(@census_line), -1;
my %census_column;
@census_column{@census_header} = (0 .. $#census_header);
for my $required (qw(
  id kind consumer_owner consumer_project provider_project provider_symbol provider_source
)) {
  die "native row census omits required field\n" unless exists $census_column{$required};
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
my %observed_census;
for my $line (@census_line) {
  my @field = split /\t/, $line, -1;
  my $id = $field[$census_column{id}];
  next unless exists $expected_census{$id};
  die "native row census repeats a row\n" if exists $observed_census{$id};
  $observed_census{$id} = [
    @field[@census_column{qw(
      kind consumer_owner consumer_project provider_project provider_symbol provider_source
    )}]
  ];
}
for my $id (sort keys %expected_census) {
  die "native row census omits a row\n" unless exists $observed_census{$id};
  die "native row census field mismatch\n"
    unless join("\0", @{$observed_census{$id}})
      eq join("\0", @{$expected_census{$id}});
}

my @system_tool_name = qw(
  bash cat chmod cmp cp find grep id install ln mkdir mktemp mv readlink rm rmdir sed sh sort stat tr uname wc
);
my $system_tool_bytes = slurp("$bundle/system-tools.tsv", "fixed system tool ledger");
safe_text($system_tool_bytes, "fixed system tool ledger");
my @system_tool_line = split /\n/, $system_tool_bytes;
die "fixed system tool ledger header mismatch\n"
  unless shift(@system_tool_line) eq "tool\tpath\tmode\tidentity\tsha256";
die "fixed system tool ledger inventory mismatch\n"
  unless @system_tool_line == @system_tool_name;
for my $index (0 .. $#system_tool_name) {
  my ($name, $path, $mode, $identity, $sha, @extra) =
    split /\t/, $system_tool_line[$index], -1;
  die "fixed system tool ledger row is malformed\n"
    unless !@extra
      && defined($sha)
      && $name eq $system_tool_name[$index]
      && $mode =~ /\A[0-7]+\z/
      && $identity =~ /\A[0-9]+:[0-9]+\z/
      && $sha =~ /\A[0-9a-f]{64}\z/;
  safe_absolute($path, "fixed system tool ledger");
  my $resolved;
  for my $candidate ("/usr/bin/$name", "/bin/$name") {
    next unless -f $candidate && -x $candidate;
    $resolved = abs_path($candidate);
    last if defined $resolved;
  }
  die "fixed system tool escaped /usr/bin:/bin: $name\n"
    unless defined($resolved) && $resolved eq $path;
  my @stat = lstat($path);
  die "fixed system tool is not a root-owned regular executable: $name\n"
    unless @stat && -f _ && !-l _ && -x _ && $stat[4] == 0;
  die "fixed system tool is group/world writable: $name\n" if $stat[2] & 0022;
  die "fixed system tool mode changed: $name\n" unless file_mode($path) eq $mode;
  die "fixed system tool identity changed: $name\n"
    unless file_identity($path) eq $identity;
  die "fixed system tool bytes changed: $name\n" unless file_sha($path) eq $sha;
}

my $tools_bytes = slurp("$bundle/tools.tsv", "tool ledger");
safe_text($tools_bytes, "tool ledger");
my @tool_line = split /\n/, $tools_bytes;
die "tool ledger header mismatch\n"
  unless shift(@tool_line)
    eq "tool\tpath\tmode\tidentity\tsha256\tversion_log_one_sha256\tversion_log_two_sha256";
my @tool_name = qw(gradle java cargo rustc git perl);
my %expected_tool_path = (
  gradle => $expected_gradle,
  java => $expected_java,
  cargo => $expected_cargo,
  rustc => $expected_rustc,
  git => $expected_git,
  perl => $expected_perl,
);
die "tool ledger inventory mismatch\n" unless @tool_line == @tool_name;
my %tool;
my %tool_display = (
  gradle => "Gradle",
  java => "Java",
  cargo => "Cargo",
  rustc => "Rustc",
  git => "Git",
  perl => "Perl",
);
for my $index (0 .. $#tool_name) {
  my ($name, $path, $mode, $identity, $sha, $one_sha, $two_sha, @extra) =
    split /\t/, $tool_line[$index], -1;
  die "tool ledger row is malformed\n"
    unless !@extra
      && defined($two_sha)
      && $name eq $tool_name[$index]
      && $mode =~ /\A[0-7]+\z/
      && $identity =~ /\A[0-9]+:[0-9]+\z/
      && $sha =~ /\A[0-9a-f]{64}\z/
      && $one_sha =~ /\A[0-9a-f]{64}\z/
      && $two_sha =~ /\A[0-9a-f]{64}\z/;
  safe_absolute($path, "tool ledger");
  die "bound runtime tool path differs from explicit verifier argument: $name\n"
    unless $path eq $expected_tool_path{$name};
  assert_runtime_executable($path, "$tool_display{$name} executable");
  my @stat = lstat($path);
  die "bound runtime tool is absent or not a regular executable: $name\n"
    unless @stat && -f _ && !-l _ && -x _;
  die "bound runtime tool is mutable: $name\n"
    if ($stat[4] == 0 ? ($stat[2] & 0022) : ($stat[2] & 0222));
  die "bound runtime tool is a hard link: $name\n" unless $stat[3] == 1;
  die "bound runtime tool mode changed: $name\n"
    unless file_mode($path) eq $mode;
  die "bound runtime tool identity changed: $name\n"
    unless file_identity($path) eq $identity;
  die "bound runtime tool bytes changed: $name\n"
    unless file_sha($path) eq $sha;
  die "bound runtime tool version evidence changed: $name\n"
    unless file_sha("$bundle/runs/one/versions/$name.log") eq $one_sha
      && file_sha("$bundle/runs/two/versions/$name.log") eq $two_sha;
  $tool{$name} = $path;
}

my $verification_gradle_home =
  tempdir("bean-native-proof-gradle-version.XXXXXX", TMPDIR => 1, CLEANUP => 1);
my %version_argument = (
  gradle => [
    qw(
      --no-daemon --no-build-cache --rerun-tasks --refresh-dependencies
      --max-workers=1 --console=plain --dependency-verification=strict
    ),
    "-Dorg.gradle.java.home=$environment->{java_home}",
    "--init-script",
    "$bundle/gradle-native-proof.init.gradle",
    "--version",
  ],
  java => ["-version"],
  cargo => ["--version"],
  rustc => ["--version"],
  git => ["--version"],
  perl => ["-V:version"],
);
my %version_environment = (
  gradle => {
    GRADLE_USER_HOME => $verification_gradle_home,
    JAVA_HOME => $environment->{java_home},
    JDK25 => $environment->{java_home},
    JAVA_TOOL_OPTIONS => "",
    JDK_JAVA_OPTIONS => "",
    GRADLE_OPTS => "",
  },
  java => {},
  cargo => {},
  rustc => {},
  git => {},
  perl => {},
);
for my $name (@tool_name) {
  my $observed = command_output(
    $version_environment{$name},
    $tool{$name},
    @{$version_argument{$name}},
  );
  my %terminal = (
    gradle => "GRADLE_VERSION_OK",
    java => "JAVA_VERSION_OK",
    cargo => "CARGO_VERSION_OK",
    rustc => "RUSTC_VERSION_OK",
    git => "GIT_VERSION_OK",
    perl => "PERL_VERSION_OK",
  );
  my $one = execution_log_body(
    "$bundle/runs/one/versions/$name.log",
    "one",
    "$name-version",
    $terminal{$name},
  );
  my $two = execution_log_body(
    "$bundle/runs/two/versions/$name.log",
    "two",
    "$name-version",
    $terminal{$name},
  );
  die "runtime tool version evidence differs between proof runs: $name\n"
    unless $one eq $two;
  die "runtime tool version differs from retained evidence: $name\n"
    unless $observed eq $one;
}

for my $path ($root, $repository) {
  die "tool root and source repository must be disjoint\n"
    if $path ne $root && (path_contains($root, $path) || path_contains($path, $root));
}
my $root_top = abs_path(git_output($tool{git}, "-C", $root, "rev-parse", "--show-toplevel"));
my $source_top =
  abs_path(git_output($tool{git}, "-C", $repository, "rev-parse", "--show-toplevel"));
die "tool root is not its Git top-level\n" unless defined($root_top) && $root_top eq $root;
die "source repository is not its Git top-level\n"
  unless defined($source_top) && $source_top eq $repository;
my $root_head =
  git_output($tool{git}, "-C", $root, "rev-parse", "--verify", "HEAD^{commit}");
my $source_head =
  git_output($tool{git}, "-C", $repository, "rev-parse", "--verify", "HEAD^{commit}");
die "bundle source SHA differs from repository HEAD\n"
  unless $manifest{source_sha} eq $source_head;
die "native proof version mismatch\n"
  unless $manifest{version}
    eq "0.1.0-cut." . substr($manifest{source_sha}, 0, 12);
die "tool root HEAD differs from bundle source SHA\n"
  unless $root_head eq $manifest{source_sha};
my $root_tree = git_output($tool{git}, "-C", $root, "rev-parse", "HEAD^{tree}");
my $source_tree = git_output($tool{git}, "-C", $repository, "rev-parse", "HEAD^{tree}");
die "bundle source tree differs from repository HEAD tree\n"
  unless $manifest{source_tree} eq $source_tree;
die "tool root tree differs from bundle source tree\n"
  unless $root_tree eq $manifest{source_tree};
for my $path ($root, $repository) {
  my $config_before = repository_config_record(
    $tool{git},
    $path,
    $path eq $root ? "tool root" : "source repository",
  );
  die "proof authority repository has replacement objects\n"
    if length(git_output($tool{git}, "-C", $path, "replace", "-l"));
  my $git_dir =
    git_output($tool{git}, "-C", $path, "rev-parse", "--absolute-git-dir");
  my $unsafe_pattern =
    '^(core[.]fsmonitor|core[.]hookspath|core[.]attributesfile|core[.]autocrlf|'
    . 'core[.]eol|core[.]safecrlf|core[.]ignorestat|filter[.].*|'
    . 'diff[.].*[.](command|textconv)|merge[.].*[.]driver|'
    . 'remote[.].*[.]uploadpack|core[.]sshcommand|protocol[.].*[.]allow)$';
  my $unsafe_config = git_optional_output(
    $tool{git}, "-C", $path, "config", "--includes", "--local", "--get-regexp",
    $unsafe_pattern,
  );
  die "proof authority repository has unsafe repository-local Git configuration\n"
    if length($unsafe_config);
  my $include_config = git_optional_output(
    $tool{git}, "-C", $path, "config", "--local", "--get-regexp",
    '^(include[.]path|includeif[.].*[.]path)$',
  );
  die "proof authority repository has unsafe repository-local Git configuration includes\n"
    if length($include_config);
  my $worktree_config = "$git_dir/config.worktree";
  if (-e $worktree_config || -l $worktree_config) {
    die "proof authority repository has unsafe worktree Git configuration storage\n"
      unless -f $worktree_config && !-l $worktree_config;
    $unsafe_config = git_optional_output(
      $tool{git}, "config", "--includes", "--file", $worktree_config, "--get-regexp",
      $unsafe_pattern,
    );
    die "proof authority repository has unsafe repository-local Git configuration\n"
      if length($unsafe_config);
    $include_config = git_optional_output(
      $tool{git}, "config", "--file", $worktree_config, "--get-regexp",
      '^(include[.]path|includeif[.].*[.]path)$',
    );
    die "proof authority repository has unsafe repository-local Git configuration includes\n"
      if length($include_config);
  }
  my $partial_config = git_optional_output(
    $tool{git},
    "-C",
    $path,
    "config",
    "--includes",
    "--get-regexp",
    '^(extensions[.]partialclone|remote[.].*[.]promisor)$',
  );
  die "proof authority repository has partial-clone or promisor semantics\n"
    if length($partial_config);
  if (
    $allow_fixture
    && defined($ENV{BEAN_NATIVE_PROOF_FIXTURE_SWAP_CONFIG_AFTER_CHECK})
    && length($ENV{BEAN_NATIVE_PROOF_FIXTURE_SWAP_CONFIG_AFTER_CHECK})
  ) {
    my $swap = $ENV{BEAN_NATIVE_PROOF_FIXTURE_SWAP_CONFIG_AFTER_CHECK};
    my $expected = (
      git_output($tool{git}, "-C", $path, "rev-parse",
        "--path-format=absolute", "--git-common-dir")
    ) . "/config";
    if ($swap eq $expected && -f $swap && !-l $swap) {
      my @stat = lstat($swap);
      my $bytes = slurp($swap, "repository config swap fixture");
      my $original = "$swap.pre-swap-original";
      rename($swap, $original)
        or die "cannot preserve original repository config swap fixture: $!\n";
      open my $replacement, ">:raw", $swap
        or die "cannot create repository config swap fixture: $!\n";
      print {$replacement} $bytes
        or die "cannot write repository config swap fixture: $!\n";
      close $replacement
        or die "cannot close repository config swap fixture: $!\n";
      chmod($stat[2] & 07777, $swap)
        or die "cannot seal repository config swap fixture: $!\n";
      delete $ENV{BEAN_NATIVE_PROOF_FIXTURE_SWAP_CONFIG_AFTER_CHECK};
    }
  }
  my $config_after = repository_config_record(
    $tool{git},
    $path,
    $path eq $root ? "tool root" : "source repository",
  );
  die "Git configuration storage changed during verification\n"
    unless $config_after eq $config_before;
  assert_no_git_alternates(
    $tool{git},
    $path,
    $path eq $root ? "tool root" : "source repository",
  );
}
die "tool root and source repository share Git common object store\n"
  if git_common_directory($tool{git}, $root)
    eq git_common_directory($tool{git}, $repository);
my $root_objects = git_object_directory($tool{git}, $root);
my $source_objects = git_object_directory($tool{git}, $repository);
die "tool root and source repository share Git common object store\n"
  if $root_objects eq $source_objects
    || path_contains($root_objects, $source_objects)
    || path_contains($source_objects, $root_objects);

my $source_tree_listing =
  git_output($tool{git}, "-C", $repository, "ls-tree", "-r", "-z", "--full-tree",
    $manifest{source_sha});
my (%source_tree_entry, @source_tree_order, %source_worktree_sha);
for my $entry (split /\0/, $source_tree_listing) {
  next unless length($entry);
  my ($mode, $kind, $blob, $path) =
    $entry =~ /\A(100644|100755) (blob) ([0-9a-f]{40})\t(.+)\z/s;
  die "source commit contains an unsupported or malformed tracked entry\n"
    unless defined($path);
  safe_relative($path, "source commit tree");
  die "source commit tree repeats a path\n" if exists $source_tree_entry{$path};
  my $absolute = "$repository/$path";
  my @stat = lstat($absolute);
  die "source repository tracked bytes differ from the exact source commit\n"
    unless @stat && -f _ && !-l _;
  die "tracked authority file must not be a hard link\n" unless $stat[3] == 1;
  my $bytes = slurp($absolute, "source repository tracked entry");
  my $actual_blob = sha1_hex("blob " . length($bytes) . "\0" . $bytes);
  my $executable = ($stat[2] & 0111) ? 1 : 0;
  die "source repository tracked bytes differ from the exact source commit\n"
    unless ($mode eq "100755") == $executable && $actual_blob eq $blob;
  my $root_absolute = "$root/$path";
  my @root_stat = lstat($root_absolute);
  die "tool root tracked bytes differ from the exact source commit\n"
    unless @root_stat && -f _ && !-l _;
  die "tracked authority file must not be a hard link\n"
    unless $root_stat[3] == 1;
  my $root_bytes = slurp($root_absolute, "tool root tracked entry");
  my $root_blob = sha1_hex("blob " . length($root_bytes) . "\0" . $root_bytes);
  my $root_executable = ($root_stat[2] & 0111) ? 1 : 0;
  die "tool root tracked bytes differ from the exact source commit\n"
    unless ($mode eq "100755") == $root_executable && $root_blob eq $blob;
  $source_tree_entry{$path} = [$mode, $blob, length($bytes)];
  $source_worktree_sha{$path} = sha256_hex($bytes);
  push @source_tree_order, $path;
}
for my $authority_root (
  [$root, "tool root"],
  [$repository, "source repository"],
) {
  my ($checkout, $label) = @{$authority_root};
  find(
    {
      no_chdir => 1,
      follow => 0,
      wanted => sub {
        my $absolute = $File::Find::name;
        return if $absolute eq $checkout;
        (my $relative = $absolute) =~ s{\A\Q$checkout/\E}{};
        if ($relative eq ".git") {
          $File::Find::prune = 1 if -d $absolute;
          return;
        }
        my @stat = lstat($absolute);
        die "$label inventory cannot be inspected\n" unless @stat;
        return if -d _;
        die "$label tracked bytes differ from the exact source commit\n"
          unless -f _ && !-l _ && exists $source_tree_entry{$relative};
      },
    },
    $checkout,
  );
}

my %root_identity;
find(
  {
    no_chdir => 1,
    follow => 0,
    wanted => sub {
      my @stat = lstat($File::Find::name);
      $root_identity{"$stat[0]:$stat[1]"} = 1 if @stat && -f _;
    },
  },
  $root,
);
find(
  {
    no_chdir => 1,
    follow => 0,
    wanted => sub {
      my @stat = lstat($File::Find::name);
      die "tool root and source repository share regular-file identities\n"
        if @stat && -f _ && $root_identity{"$stat[0]:$stat[1]"};
    },
  },
  $repository,
);

my $root_verifier = "$root/scripts/architecture/verify-local-split-native-proof.sh";
my $source_verifier = "$repository/scripts/architecture/verify-local-split-native-proof.sh";
die "source-bound verifier is absent\n"
  unless -f $root_verifier && !-l $root_verifier && -f $source_verifier && !-l $source_verifier;
die "executing verifier differs from candidate verifier\n"
  unless file_sha($root_verifier) eq file_sha($source_verifier);

my %expected_test = (
  "com.zw3rk.bean.crypto.sodium.SodiumEd25519Test" => [
    qw(
      agreesWithBouncyCastleOnManyHonestSignatures
      rejectsACorruptedSignature
      rejectsAWrongMessage
    )
  ],
  "com.zw3rk.bean.crypto.Bls12381KeygenTest" => [
    qw(
      keygenMatchesMithrilGolden
      keygenIsDeterministic
      distinctIkmYieldsDistinctKey
      generatedKeyIsAValidScalarInRange
      generatedKeyDerivesInSubgroupPoints
      keygenRejectsShortIkm
      g1GeneratorIsTheCanonicalBasePoint
      g1GeneratorIsInSubgroup
    )
  ],
  "com.zw3rk.bean.crypto.sodium.Ed25519BatchNativeTest" => [
    qw(
      acceptsAWholeBatchOfValidSignatures
      rejectsABatchWithOneCorruptedSignature
      rejectsABatchWithAWrongMessage
      emptyBatchIsVacuouslyValid
      mismatchedListSizesThrow
    )
  ],
  "com.zw3rk.bean.node.ProcessMemoryTest" => [
    "residentIsPlausibleOnDarwinOrLinux"
  ],
  "com.zw3rk.bean.storage.RawUtxoStoreTest" => [
    "reopenPersisted"
  ],
);

my @result_key = qw(
  format run source_sha source_tree platform rows crypto diffusion storage
  node_native_smoke libsodium_sha256 blst_sha256 ed25519batch_sha256
  libsecp256k1_sha256 secp_authority
);
my %result;
for my $run (qw(one two)) {
  my ($properties, $property_bytes) = parse_properties(
    "$bundle/runs/$run/result.properties",
    "$run native result",
    @result_key,
  );
  die "$run native result format mismatch\n"
    unless $properties->{format} eq "bean-local-split-native-run-v1";
  die "$run native result run mismatch\n" unless $properties->{run} eq $run;
  die "$run native result source mismatch\n"
    unless $properties->{source_sha} eq $manifest{source_sha}
      && $properties->{source_tree} eq $manifest{source_tree}
      && $properties->{platform} eq $manifest{platform}
      && $properties->{rows} eq $manifest{rows};
  die "$run native result status mismatch\n"
    unless $properties->{crypto} eq "PASS"
      && $properties->{diffusion} eq "PASS"
      && $properties->{storage} eq "PASS"
      && $properties->{node_native_smoke} eq "PASS";
  die "$run native secp authority is overstated\n"
    unless $properties->{secp_authority}
      eq "LOADABILITY_ONLY_PRODUCTION_CRYPTO_REMAINS_BOUNCYCASTLE";
  for my $hash_key (qw(
    libsodium_sha256 blst_sha256 ed25519batch_sha256 libsecp256k1_sha256
  )) {
    die "$run native result hash is malformed\n"
      unless $properties->{$hash_key} =~ /\A[0-9a-f]{64}\z/;
  }
  my %snapshot_for = (
    libsodium_sha256 => "libsodium.$extension",
    blst_sha256 => "libblst.$extension",
    ed25519batch_sha256 => "libed25519batch.$extension",
    libsecp256k1_sha256 => "libsecp256k1.$extension",
  );
  for my $hash_key (keys %snapshot_for) {
    die "$run native snapshot hash mismatch\n"
      unless file_sha("$bundle/runs/$run/native/$snapshot_for{$hash_key}")
        eq $properties->{$hash_key};
  }
  $result{$run} = $properties;

  my $checkout_bytes = slurp(
    "$bundle/runs/$run/source-checkout.tsv",
    "$run source checkout ledger",
  );
  safe_text($checkout_bytes, "$run source checkout ledger");
  my @checkout_line = split /\n/, $checkout_bytes;
  die "$run source checkout ledger metadata mismatch\n"
    unless shift(@checkout_line) eq "format=bean-local-split-native-checkout-v1"
      && shift(@checkout_line) eq "source_sha=$manifest{source_sha}"
      && shift(@checkout_line) eq "source_tree=$manifest{source_tree}"
      && shift(@checkout_line) eq "path\tmode\tblob\tsha256\tsize";
  die "$run source checkout ledger inventory mismatch\n"
    unless @checkout_line == @source_tree_order;
  for my $index (0 .. $#source_tree_order) {
    my ($path, $mode, $blob, $sha, $size, @extra) =
      split /\t/, $checkout_line[$index], -1;
    my $expected_path = $source_tree_order[$index];
    my ($expected_mode, $expected_blob, $expected_size) =
      @{$source_tree_entry{$expected_path}};
    die "$run source checkout ledger row mismatch\n"
      unless !@extra
        && defined($size)
        && $path eq $expected_path
        && $mode eq $expected_mode
        && $blob eq $expected_blob
        && $sha =~ /\A[0-9a-f]{64}\z/
        && $sha eq $source_worktree_sha{$path}
        && $size =~ /\A(?:0|[1-9][0-9]*)\z/
        && $size == $expected_size;
  }

  my %log_terminal = (
    "cargo-build" => "CARGO_BUILD_OK",
    crypto => "CRYPTO_TESTS_OK",
    diffusion => "DIFFUSION_TEST_OK",
    storage => "STORAGE_TEST_OK",
    "node-classes" => "NODE_CLASSES_OK",
    "node-smoke" => "NODE_SMOKE_OK",
  );
  my %log_command = (
    "cargo-build" => "cargo-build",
    crypto => "crypto-tests",
    diffusion => "diffusion-test",
    storage => "storage-test",
    "node-classes" => "node-classes",
    "node-smoke" => "node-smoke",
  );
  for my $command (@log) {
    my $bytes = require_execution_log(
      "$bundle/runs/$run/logs/$command.log",
      $run,
      $log_command{$command},
      $log_terminal{$command},
    );
    if ($command eq "node-smoke") {
      die "node native smoke marker mismatch\n"
        unless $bytes =~
          /NODE_DISTRIBUTION_NATIVE_OK[^\n]*libsodium=[^\s]+[^\n]*blst=[^\s]+[^\n]*secp256k1=[^\s]+/;
    }
    if ($command eq "crypto"
      || $command eq "diffusion"
      || $command eq "storage"
      || $command eq "node-classes") {
      die "Gradle daemon Java-home evidence mismatch\n"
        unless index(
          $bytes,
          "\nNATIVE_PROOF_GRADLE_DAEMON_JAVA_HOME=$environment->{java_home}\n",
        ) >= 0;
      die "Gradle daemon Java-executable evidence mismatch\n"
        unless index(
          $bytes,
          "\nNATIVE_PROOF_GRADLE_DAEMON_JAVA_EXECUTABLE=$expected_java\n",
        ) >= 0;
    }
    if ($command eq "crypto" || $command eq "diffusion" || $command eq "storage") {
      die "Gradle test-worker Java evidence mismatch\n"
        unless index(
          $bytes,
          "\nNATIVE_PROOF_TEST_WORKER_JAVA_EXECUTABLE=$expected_java\n",
        ) >= 0;
    }
  }
  my %version_terminal = (
    cargo => "CARGO_VERSION_OK",
    "child-git" => "CHILD_GIT_VERSION_OK",
    git => "GIT_VERSION_OK",
    gradle => "GRADLE_VERSION_OK",
    java => "JAVA_VERSION_OK",
    perl => "PERL_VERSION_OK",
    rustc => "RUSTC_VERSION_OK",
  );
  for my $name (@version) {
    my $bytes = require_execution_log(
      "$bundle/runs/$run/versions/$name.log",
      $run,
      "$name-version",
      $version_terminal{$name},
    );
    die "Gradle version evidence mismatch\n"
      if $name eq "gradle" && $bytes !~ /^Gradle 9[.]4[.]1$/m;
    die "JDK version evidence mismatch\n"
      if $name eq "java" && $bytes !~ /version "?25(?:[.]|")/;
    die "Cargo version evidence mismatch\n"
      if $name eq "cargo" && $bytes !~ /^cargo [^\n]+$/m;
    die "Rustc version evidence mismatch\n"
      if $name eq "rustc" && $bytes !~ /^rustc [^\n]+$/m;
    die "Git version evidence mismatch\n"
      if $name eq "git" && $bytes !~ /^git version [^\n]+$/m;
    die "Perl version evidence mismatch\n"
      if $name eq "perl" && $bytes !~ /^version='[^'\n]+';$/m;
  }
  die "child Git version differs from explicit Git\n"
    unless execution_log_body(
      "$bundle/runs/$run/versions/child-git.log",
      $run,
      "child-git-version",
      "CHILD_GIT_VERSION_OK",
    ) eq execution_log_body(
      "$bundle/runs/$run/versions/git.log",
      $run,
      "git-version",
      "GIT_VERSION_OK",
    );

  my $expected_java_runtime =
      "component\tjava_home\tjava_executable\n"
    . "gradle-daemon\t$environment->{java_home}\t$expected_java\n"
    . "crypto-test-worker\t$environment->{java_home}\t$expected_java\n"
    . "diffusion-test-worker\t$environment->{java_home}\t$expected_java\n"
    . "storage-test-worker\t$environment->{java_home}\t$expected_java\n"
    . "node-smoke\t$environment->{java_home}\t$expected_java\n";
  die "Java runtime ledger mismatch\n"
    unless slurp("$bundle/runs/$run/java-runtime.tsv", "$run Java runtime ledger")
      eq $expected_java_runtime;

  for my $class (sort keys %expected_test) {
    my $xml_path = "$bundle/runs/$run/junit/TEST-$class.xml";
    parse_junit_suite($xml_path, $class, $expected_test{$class});
  }

  my $native_bytes = slurp(
    "$bundle/runs/$run/native-libraries.tsv",
    "$run native library ledger",
  );
  safe_text($native_bytes, "$run native library ledger");
  my @native_line = split /\n/, $native_bytes;
  die "native library ledger header mismatch\n"
    unless shift(@native_line)
      eq "library\tsource_path\tsource_mode\tsource_identity\tsource_size\tsource_sha256\tsnapshot_sha256";
  my @native_name = qw(libsodium blst libsecp256k1 ed25519batch);
  die "native library ledger inventory mismatch\n"
    unless @native_line == @native_name;
  my %native_snapshot = (
    libsodium => "libsodium.$extension",
    blst => "libblst.$extension",
    libsecp256k1 => "libsecp256k1.$extension",
    ed25519batch => "libed25519batch.$extension",
  );
  for my $index (0 .. $#native_name) {
    my ($name, $source, $mode, $identity, $size, $source_sha, $snapshot_sha, @extra) =
      split /\t/, $native_line[$index], -1;
    die "native library ledger row is malformed\n"
      unless !@extra
        && defined($snapshot_sha)
        && $name eq $native_name[$index]
        && $size =~ /\A(?:0|[1-9][0-9]*)\z/
        && $source_sha =~ /\A[0-9a-f]{64}\z/
        && $snapshot_sha =~ /\A[0-9a-f]{64}\z/
        && $source_sha eq $snapshot_sha;
    die "native library snapshot hash mismatch\n"
      unless file_sha("$bundle/runs/$run/native/$native_snapshot{$name}") eq $snapshot_sha;
    if ($name eq "ed25519batch") {
      die "ed25519 batch source marker mismatch\n"
        unless $source eq "cargo-build" && $mode eq "-" && $identity eq "-";
    } else {
      safe_absolute($source, "native library source");
      die "native library source mode is malformed\n"
        unless $mode =~ /\A[0-7]+\z/ && $identity =~ /\A[0-9]+:[0-9]+\z/;
      my @stat = lstat($source);
      die "native library source is absent or replaced\n"
        unless @stat && -f _ && !-l _;
      die "native library source became mutable\n" if $stat[2] & 0222;
      die "native library source became hard-linked\n" unless $stat[3] == 1;
      die "native library source identity changed\n"
        unless file_identity($source) eq $identity;
      die "native library source mode changed\n"
        unless file_mode($source) eq $mode;
      die "native library source size changed\n"
        unless $stat[7] == $size;
      die "native library source bytes changed\n"
        unless file_sha($source) eq $source_sha;
      if (
        !$allow_fixture
        || (
          defined($ENV{BEAN_NATIVE_PROOF_FIXTURE_REQUIRE_PRODUCTION_NATIVE_ANCESTRY})
          && $ENV{BEAN_NATIVE_PROOF_FIXTURE_REQUIRE_PRODUCTION_NATIVE_ANCESTRY} eq "1"
        )
      ) {
        assert_immutable_ancestry($source, "native library source", 0);
      }
    }
  }

  my $tree_bytes = slurp("$bundle/runs/$run/tree.tsv", "$run tree ledger");
  safe_text($tree_bytes, "$run tree ledger");
  my @tree_line = split /\n/, $tree_bytes;
  die "tree ledger header mismatch\n"
    unless shift(@tree_line) eq "path\tsha256\tmode\tsize";
  my (%tree, @tree_order);
  for my $line (@tree_line) {
    my ($path, $sha, $mode, $size, @extra) = split /\t/, $line, -1;
    die "tree ledger row is malformed\n"
      unless !@extra
        && defined($size)
        && $sha =~ /\A[0-9a-f]{64}\z/
        && $mode =~ /\A[0-7]{4}\z/
        && $size =~ /\A(?:0|[1-9][0-9]*)\z/;
    safe_relative($path, "tree ledger");
    die "tree ledger repeats a path\n" if exists $tree{$path};
    $tree{$path} = [$sha, $mode, $size];
    push @tree_order, $path;
  }
  die "tree ledger paths are not strictly sorted\n"
    unless join("\0", @tree_order) eq join("\0", sort @tree_order);
  my %actual_run_file;
  find(
    {
      no_chdir => 1,
      follow => 0,
      wanted => sub {
        return unless -f $File::Find::name;
        (my $relative = $File::Find::name) =~
          s{\A\Q$bundle/runs/$run/\E}{};
        return if $relative eq "tree.tsv";
        $actual_run_file{$relative} = 1;
      },
    },
    "$bundle/runs/$run",
  );
  die "tree ledger file inventory mismatch\n"
    unless join("\0", sort keys %tree) eq join("\0", sort keys %actual_run_file);
  for my $path (keys %tree) {
    my ($sha, $mode, $size) = @{$tree{$path}};
    my $absolute = "$bundle/runs/$run/$path";
    my @stat = lstat($absolute);
    die "tree ledger hash mismatch\n" unless file_sha($absolute) eq $sha;
    die "tree ledger mode mismatch\n"
      unless sprintf("%04o", $stat[2] & 07777) eq $mode;
    die "tree ledger size mismatch\n" unless $stat[7] == $size;
  }
}

for my $key (@result_key) {
  next if $key eq "run";
  die "two native runs differ semantically\n"
    unless $result{one}{$key} eq $result{two}{$key};
}

print "source_sha=$manifest{source_sha}\n";
print "source_tree=$manifest{source_tree}\n";
print "platform=$manifest{platform}\n";
print "verified_rows=$manifest{rows}\n";
print "authority=$manifest{authority}\n";
PERL
then
  validation_status=0
else
  validation_status=$?
fi
exec 5>&-

if ((allow_fixture)) \
  && [[ "${BEAN_NATIVE_PROOF_FIXTURE_REPLACE_UNLINKED_VALIDATION_RESULT_BEFORE_READ-0}" == 1 ]]; then
  printf 'replacement validation pathname output\n' >"$validation_file"
fi

if ((allow_fixture)) \
  && [[ "${BEAN_NATIVE_PROOF_FIXTURE_REPLACE_VALIDATION_DIR_AFTER_CHECK-0}" == 1 ]]; then
  validation_original="$validation_directory.pre-swap-original"
  mv "$validation_directory" "$validation_original"
  mkdir -m 0700 "$validation_directory"
  printf 'preserve this validation replacement\n' \
    >"$validation_directory/validation-replacement-sentinel"
fi

if [[ ! -d "$validation_directory" || -L "$validation_directory" \
  || "$(entry_identity "$validation_directory" 2>/dev/null || true)" != \
    "$validation_directory_identity" \
  || "$(descriptor_identity 3)" != "$validation_directory_identity" ]]; then
  fail "validation output directory identity changed; preserving replacement"
fi
[[ "$(descriptor_identity 4)" == "$validation_file_identity" \
  && "$(descriptor_links 4)" == 0 ]] \
  || fail "validation result descriptor identity changed"
validation=$(cat <&4)
[[ "$(descriptor_identity 4)" == "$validation_file_identity" \
  && "$(descriptor_links 4)" == 0 ]] \
  || fail "validation result descriptor identity changed during read"
exec 4<&-
if ! "$perl_tool" -e '
  use strict;
  use warnings;
  open my $directory, "<&", \*STDIN
    or die "cannot duplicate validation directory descriptor: $!\n";
  chdir($directory) or die "cannot enter validation directory descriptor: $!\n";
  opendir my $entries, "."
    or die "cannot inspect validation directory descriptor: $!\n";
  my @unexpected = grep { $_ ne "." && $_ ne ".." } readdir $entries;
  closedir $entries or die "cannot close validation directory inspection: $!\n";
  die "bound validation directory is not empty\n" if @unexpected;
' 0<&3; then
  fail "bound validation directory is not empty after anonymous result descriptors close; preserving replacement"
fi
chmod 0500 /dev/fd/3 \
  || fail "cannot seal bound validation directory; preserving replacement"
if ((allow_fixture)) \
  && [[ "${BEAN_NATIVE_PROOF_FIXTURE_REPLACE_VALIDATION_DIR_BEFORE_FINAL_CHECK-0}" == 1 ]]; then
  validation_original="$validation_directory.final-original"
  mv "$validation_directory" "$validation_original"
  mkdir -m 0700 "$validation_directory"
fi
if [[ ! -d "$validation_directory" || -L "$validation_directory" \
  || "$(entry_identity "$validation_directory" 2>/dev/null || true)" != \
    "$validation_directory_identity" \
  || "$(descriptor_identity 3)" != "$validation_directory_identity" \
  || "$(descriptor_mode 3)" != 500 ]]; then
  fail "validation output directory identity changed; preserving replacement"
fi
exec 3<&-
((validation_status == 0)) || fail "$validation"
printf '%s\n' "$validation"
printf 'PASS: verified immutable local native proof: %s\n' "$bundle"
