#!/bin/bash -p
# Prepare and publish the zw3rk-only retained tree with an exact recoverable directory swap.
if [[ $- != *p* ]]; then
  printf '%s\n' \
    'zw3rk source finalizer: must be executed directly (the privileged shebang is required)' >&2
  exit 2
fi
set -euo pipefail
AMBIENT_PATH=${PATH-}
PATH=/usr/bin:/bin
export PATH
AMBIENT_GIT_FUNCTION=0
AMBIENT_MAKE_FUNCTION=0
AMBIENT_CC_FUNCTION=0
declare -F git >/dev/null && AMBIENT_GIT_FUNCTION=1
declare -F make >/dev/null && AMBIENT_MAKE_FUNCTION=1
declare -F cc >/dev/null && AMBIENT_CC_FUNCTION=1
unset -f git make cc gradle java 2>/dev/null || true
while IFS= read -r git_environment_variable; do
  unset "$git_environment_variable"
done < <(compgen -e GIT_ || true)
while IFS= read -r loader_environment_variable; do
  unset "$loader_environment_variable"
done < <(compgen -e DYLD_ || true)
while IFS= read -r loader_environment_variable; do
  unset "$loader_environment_variable"
done < <(compgen -e LD_ || true)
export GIT_OPTIONAL_LOCKS=0
export GIT_TERMINAL_PROMPT=0
export GIT_PROTOCOL_FROM_USER=0
export GIT_ALLOW_PROTOCOL=file
export GIT_NO_REPLACE_OBJECTS=1
export GIT_CONFIG_NOSYSTEM=1
export GIT_CONFIG_GLOBAL=/dev/null
unset AWKLIBPATH AWKPATH BASH_ENV CDPATH ENV GLOBIGNORE PERL5LIB PERL5OPT \
  MAKEFLAGS MFLAGS GNUMAKEFLAGS MAKEFILES MAKELEVEL MAKE_RESTARTS \
  CC CFLAGS CPPFLAGS LDFLAGS CPATH C_INCLUDE_PATH CPLUS_INCLUDE_PATH \
  OBJC_INCLUDE_PATH LIBRARY_PATH COMPILER_PATH GCC_EXEC_PREFIX \
  DEVELOPER_DIR SDKROOT MACOSX_DEPLOYMENT_TARGET CCC_ADD_ARGS \
  CCC_OVERRIDE_OPTIONS CLANG_CONFIG_FILE

COMMAND=${1-}
[[ -n "$COMMAND" ]] && shift

ARG_FIXTURE_MODE=0
ARG_FIXTURE_ROOT=
ARG_SOURCE=
ARG_CUT_SHA=
ARG_ARCHIVE=
ARG_REHEARSAL=
ARG_FINAL_STAGE=
ARG_BACKUP=
ARG_FAILED_FINAL=
ARG_AUTHORITY=
ARG_GIT_TOOL=
ARG_GIT_TOOL_MODE=
ARG_GIT_TOOL_IDENTITY=
ARG_GIT_TOOL_SHA256=
ARG_GIT_TOOL_VERSION=
ARG_MAKE_TOOL=
ARG_MAKE_TOOL_MODE=
ARG_MAKE_TOOL_IDENTITY=
ARG_MAKE_TOOL_SHA256=
ARG_MAKE_TOOL_VERSION=
ARG_CC_TOOL=
ARG_CC_TOOL_MODE=
ARG_CC_TOOL_IDENTITY=
ARG_CC_TOOL_SHA256=
ARG_CC_TOOL_VERSION=
ARG_GRADLE_TOOL=
ARG_GRADLE_TOOL_MODE=
ARG_GRADLE_TOOL_IDENTITY=
ARG_GRADLE_TOOL_SHA256=
ARG_GRADLE_RUNTIME_ROOT=
ARG_GRADLE_RUNTIME_IDENTITY=
ARG_GRADLE_RUNTIME_FINGERPRINT=
ARG_JAVA_HOME=
ARG_JAVA_HOME_IDENTITY=
ARG_JAVA_HOME_FINGERPRINT=
ARG_JAVA_TOOL=
ARG_JAVA_TOOL_MODE=
ARG_JAVA_TOOL_IDENTITY=
ARG_JAVA_TOOL_SHA256=
ARG_PROTECTED_WWW=
ARG_PROTECTED_PROFILE=
ARG_ACTION=

FINALIZATION_ROOT=
PUBLISH_ACTIVE=0
PUBLISH_SUCCESS=0
PREP_ROOT=
PREP_ROOT_INODE=
GIT_TOOL=
MAKE_TOOL=
CC_TOOL=
GRADLE_TOOL=
JAVA_HOME_TOOL=
JAVA_TOOL=
SYSTEM_BIN_TOOL=
TEMP_ROOT=
STATE_FILE_IDENTITY=
STATE_FILE_SHA256=
STATE_WRITE_COMPROMISED=0
RENAME_BROKER_PID=
RENAME_BROKER_HELPER=
RENAME_BROKER_HELPER_IDENTITY=
RENAME_BROKER_HELPER_SHA256=
RENAME_BROKER_ARMED=0
RENAME_BROKER_BUSY=0

PRODUCTION_SOURCE=/Users/angerman/Projects/iohk/cardano-bean
PROTECTED_WWW=/Users/angerman/Projects/bitgongjakso/www
PROTECTED_PROFILE=/Users/angerman/Projects/iohk/cardano-bean-rocksdb-profile-work

usage() {
  cat <<'EOF'
usage:
  finalize-zw3rk-source.sh prepare|publish [--fixture-mode --fixture-root DIR]
    --source-repository ABSOLUTE_GIT_DIR --cut-sha FULL_SHA
    --coordinator-archive ABSOLUTE_PRIVATE_DIR
    --zw3rk-rehearsal-repository ABSOLUTE_GIT_DIR
    --final-stage-repository ABSENT_ABSOLUTE_PATH
    --backup-repository ABSENT_ABSOLUTE_PATH
    --failed-final-repository ABSENT_ABSOLUTE_PATH
    --authority ABSOLUTE_PRIVATE_FILE
    --git-tool PATH --git-tool-mode MODE --git-tool-identity DEV:INO
    --git-tool-sha256 SHA256 --git-tool-version VERSION
    --make-tool PATH --make-tool-mode MODE --make-tool-identity DEV:INO
    --make-tool-sha256 SHA256 --make-tool-version VERSION
    --cc-tool PATH --cc-tool-mode MODE --cc-tool-identity DEV:INO
    --cc-tool-sha256 SHA256 --cc-tool-version VERSION
    --gradle-tool PATH --gradle-tool-mode MODE --gradle-tool-identity DEV:INO
    --gradle-tool-sha256 SHA256
    --gradle-runtime-root PATH --gradle-runtime-identity DEV:INO
    --gradle-runtime-fingerprint SHA256
    --java-home PATH --java-home-identity DEV:INO --java-home-fingerprint SHA256
    --java-tool PATH --java-tool-mode MODE --java-tool-identity DEV:INO
    --java-tool-sha256 SHA256
    --protected-www-repository ABSOLUTE_GIT_DIR
    --protected-profile-tree ABSOLUTE_DIR

  finalize-zw3rk-source.sh recover (all of the same explicit options)
    --action rollback|complete

prepare creates an independent, cold-verified final Git repository and recovery evidence. publish
uses two same-filesystem no-replace renames and retains the exact original repository at the
authority-bound backup path. recover requires an explicit direction and never overwrites an
unexpected path. This tool never filters history, contacts a remote, pushes, deploys, or deletes
the original backup.
EOF
}

fail() {
  printf 'zw3rk source finalizer: %s\n' "$*" >&2
  exit 1
}

seal_runtime_path() {
  [[ -x /usr/bin/env && -x /usr/bin/perl && -x /usr/bin/awk \
    && -x /usr/bin/shasum && -d /usr/bin && -d /bin ]] \
    || fail "fixed system bootstrap tools are unavailable"
  PATH=/usr/bin:/bin
  export PATH
  hash -r
}

sha256_file() {
  shasum -a 256 "$1" | awk '{print $1}'
}

sha256_stream() {
  shasum -a 256 | awk '{print $1}'
}

contains_control() {
  LC_ALL=C perl -e 'exit((shift // q{}) =~ /[\x00-\x1f\x7f]/ ? 0 : 1)' "$1"
}

validate_record_value() {
  local value=$1
  local label=$2
  [[ -n "$value" ]] || fail "$label must not be empty"
  ! contains_control "$value" || fail "$label contains a C0 or DEL byte"
  [[ "$value" != *"="* ]] || fail "$label contains '='"
}

validate_lexical_absolute_path() {
  local path=$1
  local label=$2
  validate_record_value "$path" "$label"
  [[ "$path" == /* ]] || fail "$label must be absolute"
  [[ "$path" != "/" && "$path" != */ && "$path" != *"//"* \
    && "$path" != *"/./"* && "$path" != *"/../"* \
    && "$path" != */. && "$path" != */.. ]] \
    || fail "$label must be a canonical absolute leaf path"
}

canonical_existing_directory() {
  local path=$1
  local label=$2
  validate_lexical_absolute_path "$path" "$label"
  [[ -d "$path" && ! -L "$path" ]] || fail "$label must be a regular directory"
  local canonical
  canonical=$(cd "$path" && pwd -P)
  [[ "$canonical" == "$path" ]] || fail "$label must be canonical"
  printf '%s\n' "$canonical"
}

canonical_existing_file() {
  local path=$1
  local label=$2
  validate_lexical_absolute_path "$path" "$label"
  [[ -f "$path" && ! -L "$path" ]] || fail "$label must be a regular file"
  local parent canonical
  parent=$(cd "$(dirname "$path")" && pwd -P)
  canonical="$parent/$(basename "$path")"
  [[ "$canonical" == "$path" ]] || fail "$label must be canonical"
  printf '%s\n' "$canonical"
}

assert_path_components_safe() {
  local path=$1
  local label=$2
  perl -e '
    use strict;
    use warnings;
    my ($path) = @ARGV;
    my @part = grep { length } split(m{/+}, $path);
    my $current = "";
    for my $part (@part) {
      $current .= "/$part";
      next unless -e $current || -l $current;
      my @s = lstat($current);
      die "unsafe path component: $current\n" unless @s && !-l _;
      die "non-directory path component: $current\n"
        if $current ne $path && !-d _;
    }
  ' "$path" 2>/dev/null || fail "$label contains a symlink or special traversal"
}

path_contains() {
  local outer=$1
  local inner=$2
  [[ "$inner" == "$outer" || "$inner" == "$outer/"* ]]
}

assert_disjoint() {
  local label=$1
  shift
  local first second
  while (($#)); do
    first=$1
    shift
    for second in "$@"; do
      if path_contains "$first" "$second" || path_contains "$second" "$first"; then
        fail "$label paths overlap: $first / $second"
      fi
    done
  done
}

property() {
  local file=$1
  local key=$2
  local count value
  [[ -f "$file" && ! -L "$file" ]] || fail "property file is absent: $file"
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
  validate_record_value "$value" "$file property '$key'"
  printf '%s\n' "$value"
}

path_identity() {
  perl -e '
    my @s = lstat($ARGV[0]);
    exit 1 unless @s;
    print "$s[0]:$s[1]\n";
  ' "$1"
}

create_exclusive_directory() {
  local parent=$1
  local expected_parent_identity=$2
  local name=$3
  local mode=$4
  local label=$5
  [[ "$name" != */* && -n "$name" ]] \
    || fail "$label has an invalid relative name"
  perl -MFcntl=:mode -e '
    use strict;
    use warnings;
    my ($parent, $expected_parent, $name, $mode) = @ARGV;
    chdir($parent) or die "chdir parent: $!\n";
    my @parent = lstat(".");
    die "parent identity changed\n"
      unless @parent && "$parent[0]:$parent[1]" eq $expected_parent;
    die "pre-existing child\n" if -e $name || -l $name;
    mkdir($name, oct($mode)) or die "exclusive mkdir: $!\n";
    my @child = lstat($name);
    die "unsafe created directory\n"
      unless @child && S_ISDIR($child[2]) && !S_ISLNK($child[2])
        && $child[4] == $> && ($child[2] & 07777) == oct($mode);
    print "$child[0]:$child[1]\n";
  ' "$parent" "$expected_parent_identity" "$name" "$mode" 2>/dev/null \
    || fail "$label already exists, changed parent, or is unsafe"
}

assert_bound_directory() {
  local parent=$1
  local expected_parent_identity=$2
  local name=$3
  local expected_identity=$4
  local mode=$5
  local label=$6
  perl -MFcntl=:mode -e '
    use strict;
    use warnings;
    my ($parent, $expected_parent, $name, $expected, $mode) = @ARGV;
    chdir($parent) or exit 1;
    my @parent = lstat(".");
    my @child = lstat($name);
    exit 1 unless @parent && "$parent[0]:$parent[1]" eq $expected_parent
      && @child && S_ISDIR($child[2]) && !S_ISLNK($child[2])
      && "$child[0]:$child[1]" eq $expected
      && $child[4] == $> && ($child[2] & 07777) == oct($mode);
  ' "$parent" "$expected_parent_identity" "$name" "$expected_identity" \
    "$mode" || fail "$label identity or mode changed"
}

write_exclusive_file() {
  local parent=$1
  local expected_parent_identity=$2
  local name=$3
  local mode=$4
  local label=$5
  [[ "$name" != */* && -n "$name" ]] \
    || fail "$label has an invalid relative name"
  perl -MFcntl=:DEFAULT,:mode -e '
    use strict;
    use warnings;
    my ($parent, $expected_parent, $name, $mode) = @ARGV;
    chdir($parent) or die "chdir parent: $!\n";
    my @parent = lstat(".");
    die "parent identity changed\n"
      unless @parent && "$parent[0]:$parent[1]" eq $expected_parent;
    sysopen(my $output, $name,
      O_WRONLY | O_CREAT | O_EXCL
        | (defined(&O_NOFOLLOW) ? O_NOFOLLOW : 0), oct($mode))
      or die "exclusive open: $!\n";
    binmode(STDIN, ":raw");
    binmode($output, ":raw");
    chmod(oct($mode), $output) == 1 or die "chmod: $!\n";
    my @opened = stat($output);
    my @named = lstat($name);
    die "unsafe created file\n"
      unless @opened && @named && S_ISREG($opened[2]) && !S_ISLNK($named[2])
        && "$opened[0]:$opened[1]" eq "$named[0]:$named[1]"
        && $opened[3] == 1;
    my $buffer;
    while (1) {
      my $read = sysread(STDIN, $buffer, 65536);
      die "read: $!\n" unless defined $read;
      last if $read == 0;
      my $offset = 0;
      while ($offset < $read) {
        my $written = syswrite($output, $buffer, $read - $offset, $offset);
        die "write: $!\n" unless defined $written;
        $offset += $written;
      }
    }
    @opened = stat($output);
    @named = lstat($name);
    die "created file identity changed\n"
      unless @opened && @named && "$opened[0]:$opened[1]" eq "$named[0]:$named[1]"
        && $opened[3] == 1 && ($opened[2] & 07777) == oct($mode);
    close($output) or die "close: $!\n";
  ' "$parent" "$expected_parent_identity" "$name" "$mode" 2>/dev/null \
    || fail "$label already exists, changed parent, or is unsafe"
}

write_exclusive_temporary_file() {
  local parent=$1
  local expected_parent_identity=$2
  local template=$3
  local mode=$4
  local label=$5
  [[ "$template" != */* && "$template" == *XXXXXX* ]] \
    || fail "$label has an invalid temporary template"
  perl -MFile::Temp=tempfile -MFcntl=:mode -MDigest::SHA -e '
    use strict;
    use warnings;
    my ($parent, $expected_parent, $template, $mode) = @ARGV;
    chdir($parent) or die "chdir parent: $!\n";
    my @parent = lstat(".");
    die "parent identity changed\n"
      unless @parent && "$parent[0]:$parent[1]" eq $expected_parent;
    my ($output, $name) = tempfile($template, DIR => ".", UNLINK => 0);
    $name =~ s{^\./}{};
    binmode(STDIN, ":raw");
    binmode($output, ":raw");
    chmod(oct($mode), $output) == 1 or die "chmod: $!\n";
    my @opened = stat($output);
    my @named = lstat($name);
    die "unsafe created temporary\n"
      unless @opened && @named && S_ISREG($opened[2]) && !S_ISLNK($named[2])
        && "$opened[0]:$opened[1]" eq "$named[0]:$named[1]"
        && $opened[3] == 1;
    my $buffer;
    my $digest = Digest::SHA->new(256);
    while (1) {
      my $read = sysread(STDIN, $buffer, 65536);
      die "read: $!\n" unless defined $read;
      last if $read == 0;
      $digest->add(substr($buffer, 0, $read));
      my $offset = 0;
      while ($offset < $read) {
        my $written = syswrite($output, $buffer, $read - $offset, $offset);
        die "write: $!\n" unless defined $written;
        $offset += $written;
      }
    }
    @opened = stat($output);
    @named = lstat($name);
    die "created temporary identity changed\n"
      unless @opened && @named && "$opened[0]:$opened[1]" eq "$named[0]:$named[1]"
        && $opened[3] == 1 && ($opened[2] & 07777) == oct($mode);
    close($output) or die "close: $!\n";
    print "$parent/$name\t$opened[0]:$opened[1]\t", $digest->hexdigest, "\n";
  ' "$parent" "$expected_parent_identity" "$template" "$mode" 2>/dev/null \
    || fail "$label could not be created and written through one exclusive descriptor"
}

bound_single_link_file() {
  local path=$1
  local expected_identity=$2
  local expected_mode=$3
  perl -MFcntl=:mode -e '
    my ($path, $expected, $mode) = @ARGV;
    my @s = lstat($path);
    exit 1 unless @s && S_ISREG($s[2]) && !S_ISLNK($s[2])
      && "$s[0]:$s[1]" eq $expected && $s[3] == 1
      && ($s[2] & 07777) == oct($mode);
  ' "$path" "$expected_identity" "$expected_mode"
}

assert_bound_single_link_file() {
  local path=$1
  local expected_identity=$2
  local expected_mode=$3
  local label=$4
  bound_single_link_file "$path" "$expected_identity" "$expected_mode" \
    || fail "$label identity, link count, or mode changed"
}

runtime_closure_fingerprint() {
  perl -MFile::Find -MDigest::SHA=sha256_hex -MFcntl=:mode -e '
    use strict;
    use warnings;
    my $root = shift;
    my @entry;
    find(
      {
        no_chdir => 1,
        follow => 0,
        wanted => sub {
          my $path = $File::Find::name;
          my @s = lstat($path);
          die "lstat $path: $!\n" unless @s;
          my $relative = substr($path, length($root));
          my $kind =
            S_ISDIR($s[2]) ? "d" :
            S_ISREG($s[2]) ? "f" :
            S_ISLNK($s[2]) ? "l" : "o";
          my $payload = "";
          if ($kind eq "f") {
            open(my $fh, "<:raw", $path) or die "open $path: $!\n";
            my $digest = Digest::SHA->new(256);
            $digest->addfile($fh);
            close($fh) or die "close $path: $!\n";
            $payload = $digest->hexdigest;
          } elsif ($kind eq "l") {
            $payload = readlink($path);
            die "readlink $path: $!\n" unless defined $payload;
          }
          push @entry, join("\0", $relative, $kind, $s[0], $s[1],
            sprintf("%04o", $s[2] & 07777), $s[3], $payload);
        },
      },
      $root
    );
    print sha256_hex(join("\n", sort @entry)), "\n";
  ' "$1"
}

validate_runtime_closure() {
  local label=$1
  local root=$2
  local expected_identity=$3
  local expected_fingerprint=$4
  [[ -e "$root" && ! -L "$root" \
    && $(path_identity "$root") == "$expected_identity" ]] \
    || fail "$label runtime closure root identity changed"
  perl -MFile::Find -MFcntl=:mode -MCwd=realpath -e '
    use strict;
    use warnings;
    my $root = shift;
    find(
      {
        no_chdir => 1,
        follow => 0,
        wanted => sub {
          my $path = $File::Find::name;
          my @s = lstat($path);
          die "lstat\n" unless @s;
          die "special\n"
            unless S_ISDIR($s[2]) || S_ISREG($s[2]) || S_ISLNK($s[2]);
          die "caller-owned\n" if $s[4] == $>;
          die "caller-writable\n" if !S_ISLNK($s[2]) && -w $path;
          if (S_ISLNK($s[2])) {
            my $resolved = realpath($path);
            die "dangling symlink\n" unless defined $resolved;
            die "external symlink\n"
              unless $resolved eq $root || index($resolved, "$root/") == 0;
          }
        },
      },
      $root
    );
  ' "$root" 2>/dev/null \
    || fail "$label runtime closure contains a caller-mutable descendant"
  [[ $(runtime_closure_fingerprint "$root") == "$expected_fingerprint" ]] \
    || fail "$label runtime closure fingerprint differs from authority"
}

physical_path() {
  perl -MCwd=realpath -e '
    my $path = realpath($ARGV[0]);
    exit 1 unless defined $path;
    print "$path\n";
  ' "$1"
}

file_mode() {
  perl -MFcntl=:mode -e '
    my @s = lstat($ARGV[0]);
    exit 1 unless @s && S_ISREG($s[2]) && !S_ISLNK($s[2]);
    printf "%04o\n", $s[2] & 07777;
  ' "$1"
}

runtime_tool_version() {
  local output
  output=$("$1" --version) || fail "$2 --version failed"
  printf '%s\n' "${output%%$'\n'*}"
}

ambient_tool_path() {
  local name=$1 candidate resolved
  local components=()
  IFS=: read -r -a components <<<"$AMBIENT_PATH"
  for candidate in "${components[@]}"; do
    [[ -n "$candidate" ]] || candidate=.
    if [[ -f "$candidate/$name" && -x "$candidate/$name" ]]; then
      resolved=$(physical_path "$candidate/$name") \
        || fail "ambient $name does not resolve to a physical file"
      printf '%s\n' "$resolved"
      return
    fi
  done
  fail "ambient PATH does not resolve $name"
}

assert_path_tool_resolution() {
  local search_path=$1
  local name=$2
  local expected=$3
  local candidate resolved
  local components=()
  IFS=: read -r -a components <<<"$search_path"
  for candidate in "${components[@]}"; do
    if [[ -f "$candidate/$name" && -x "$candidate/$name" ]]; then
      resolved=$(physical_path "$candidate/$name") \
        || fail "cold PATH $name does not resolve to a physical file"
      [[ "$resolved" == "$expected" ]] \
        || fail "cold PATH $name resolution differs from authority"
      return
    fi
  done
  fail "cold PATH does not resolve authority $name"
}

assert_caller_stable_path() {
  local path=$1
  local leaf_kind=$2
  perl -MFcntl=:mode -e '
    use strict;
    use warnings;
    my ($path, $leaf_kind) = @ARGV;
    my @part = grep { length } split(m{/+}, $path);
    my $current = "";
    my $parent = "/";
    for my $index (0 .. $#part) {
      $current .= "/$part[$index]";
      my @s = lstat($current);
      die "missing path component\n" unless @s;
      die "symlink path component\n" if S_ISLNK($s[2]);
      die "caller-owned path component\n" if $s[4] == $>;
      my @p = lstat($parent);
      die "missing parent component\n" unless @p && S_ISDIR($p[2]);
      if (-w $parent) {
        my $sticky = ($p[2] & S_ISVTX) != 0;
        my $caller_can_replace =
          !$sticky || $> == 0 || $p[4] == $> || $s[4] == $>;
        die "caller-replaceable path component\n" if $caller_can_replace;
      }
      if ($index < $#part) {
        die "non-directory component\n" unless S_ISDIR($s[2]);
      } elsif ($leaf_kind eq "file") {
        die "non-regular tool\n" unless S_ISREG($s[2]);
        die "caller-writable tool\n" if -w $current;
      } elsif ($leaf_kind eq "directory") {
        die "non-directory leaf\n" unless S_ISDIR($s[2]);
        die "caller-writable directory\n" if -w $current;
      } else {
        die "invalid leaf kind\n";
      }
      $parent = $current;
    }
  ' "$path" "$leaf_kind" 2>/dev/null
}

assert_immutable_tool() {
  local label=$1 tool=$2
  canonical_existing_file "$tool" "$label tool" >/dev/null
  [[ $(physical_path "$tool") == "$tool" ]] \
    || fail "$label tool must name its exact physical path"
  [[ -x "$tool" ]] || fail "$label tool must be executable"
  assert_caller_stable_path "$tool" file \
    || fail "$label tool path is writable or replaceable by the caller"
}

assert_immutable_directory() {
  local label=$1 directory=$2
  canonical_existing_directory "$directory" "$label directory" >/dev/null
  assert_caller_stable_path "$directory" directory \
    || fail "$label directory path is writable or replaceable by the caller"
}

validate_bound_executable() {
  local label=$1 tool=$2 expected_mode=$3 expected_identity=$4
  local expected_sha=$5
  assert_immutable_tool "$label" "$tool"
  [[ $(file_mode "$tool") == "$expected_mode" ]] \
    || fail "$label tool mode differs from authority"
  [[ $(path_identity "$tool") == "$expected_identity" ]] \
    || fail "$label tool identity differs from authority"
  [[ $(sha256_file "$tool") == "$expected_sha" ]] \
    || fail "$label tool bytes differ from authority"
}

validate_one_runtime_tool() {
  local label=$1 tool=$2 expected_mode=$3 expected_identity=$4
  local expected_sha=$5 expected_version=$6 ambient_function=$7
  [[ "$ambient_function" == 0 ]] \
    || fail "ambient $label shell function is forbidden"
  assert_immutable_tool "$label" "$tool"
  [[ $(ambient_tool_path "$label") == "$tool" ]] \
    || fail "ambient $label resolution differs from authority"
  [[ $(file_mode "$tool") == "$expected_mode" ]] \
    || fail "$label tool mode differs from authority"
  [[ $(path_identity "$tool") == "$expected_identity" ]] \
    || fail "$label tool identity differs from authority"
  [[ $(sha256_file "$tool") == "$expected_sha" ]] \
    || fail "$label tool bytes differ from authority"
  [[ $(runtime_tool_version "$tool" "$label") == "$expected_version" ]] \
    || fail "$label tool version differs from authority"
}

validate_runtime_tools() {
  validate_one_runtime_tool git "$ARG_GIT_TOOL" "$ARG_GIT_TOOL_MODE" \
    "$ARG_GIT_TOOL_IDENTITY" "$ARG_GIT_TOOL_SHA256" "$ARG_GIT_TOOL_VERSION" \
    "$AMBIENT_GIT_FUNCTION"
  validate_one_runtime_tool make "$ARG_MAKE_TOOL" "$ARG_MAKE_TOOL_MODE" \
    "$ARG_MAKE_TOOL_IDENTITY" "$ARG_MAKE_TOOL_SHA256" "$ARG_MAKE_TOOL_VERSION" \
    "$AMBIENT_MAKE_FUNCTION"
  validate_one_runtime_tool cc "$ARG_CC_TOOL" "$ARG_CC_TOOL_MODE" \
    "$ARG_CC_TOOL_IDENTITY" "$ARG_CC_TOOL_SHA256" "$ARG_CC_TOOL_VERSION" \
    "$AMBIENT_CC_FUNCTION"
  validate_bound_executable gradle "$ARG_GRADLE_TOOL" \
    "$ARG_GRADLE_TOOL_MODE" "$ARG_GRADLE_TOOL_IDENTITY" \
    "$ARG_GRADLE_TOOL_SHA256"
  path_contains "$ARG_GRADLE_RUNTIME_ROOT" "$ARG_GRADLE_TOOL" \
    || fail "Gradle tool must be contained by its runtime closure"
  validate_runtime_closure Gradle "$ARG_GRADLE_RUNTIME_ROOT" \
    "$ARG_GRADLE_RUNTIME_IDENTITY" "$ARG_GRADLE_RUNTIME_FINGERPRINT"
  assert_immutable_directory "Java home" "$ARG_JAVA_HOME"
  [[ $(path_identity "$ARG_JAVA_HOME") == "$ARG_JAVA_HOME_IDENTITY" ]] \
    || fail "Java home identity differs from authority"
  validate_runtime_closure Java "$ARG_JAVA_HOME" \
    "$ARG_JAVA_HOME_IDENTITY" "$ARG_JAVA_HOME_FINGERPRINT"
  [[ "$ARG_JAVA_TOOL" == "$ARG_JAVA_HOME/bin/java" ]] \
    || fail "Java tool must be the authority-bound Java home executable"
  validate_bound_executable java "$ARG_JAVA_TOOL" "$ARG_JAVA_TOOL_MODE" \
    "$ARG_JAVA_TOOL_IDENTITY" "$ARG_JAVA_TOOL_SHA256"
  assert_immutable_directory "system /usr/bin command path" /usr/bin
  SYSTEM_BIN_TOOL=$(physical_path /bin) \
    || fail "system /bin command path is unavailable"
  assert_immutable_directory "physical system /bin command path" \
    "$SYSTEM_BIN_TOOL"
  [[ -x /bin/sh && ! -w /bin/sh ]] \
    || fail "system recipe shell must be immutable /bin/sh"
  GIT_TOOL=$ARG_GIT_TOOL
  MAKE_TOOL=$ARG_MAKE_TOOL
  CC_TOOL=$ARG_CC_TOOL
  GRADLE_TOOL=$ARG_GRADLE_TOOL
  JAVA_HOME_TOOL=$ARG_JAVA_HOME
  JAVA_TOOL=$ARG_JAVA_TOOL
}

assert_private_authority() {
  local rc=0
  perl -MFcntl=:mode -e '
    use strict;
    use warnings;
    my @s = lstat($ARGV[0]);
    exit 1 unless @s && S_ISREG($s[2]) && !S_ISLNK($s[2])
      && $s[4] == $> && ($s[2] & 07777) == 0600;
    exit 2 unless $s[3] == 1;
  ' "$ARG_AUTHORITY" || rc=$?
  if [[ "$rc" == 2 ]]; then
    fail "authority must have exactly one link"
  elif [[ "$rc" != 0 ]]; then
    fail "authority must be caller-owned mode 0600"
  fi
}

assert_private_archive() {
  perl -MFcntl=:mode -e '
    use strict;
    use warnings;
    my @s = lstat($ARGV[0]);
    exit 1 unless @s && S_ISDIR($s[2]) && !S_ISLNK($s[2])
      && $s[4] == $> && ($s[2] & 07777) == 0700;
  ' "$ARG_ARCHIVE" || fail "coordinator archive must be caller-owned mode 0700"
}

assert_regular_no_follow_tree() {
  local root=$1
  local label=$2
  perl -MFile::Find -MFcntl=:mode -e '
    use strict;
    use warnings;
    my ($root) = @ARGV;
    find(
      {
        no_chdir => 1,
        follow => 0,
        wanted => sub {
          my @s = lstat($File::Find::name);
          die "lstat failed\n" unless @s;
          die "symlink or special path\n"
            unless S_ISDIR($s[2]) || S_ISREG($s[2]);
          die "hardlinked regular file\n" if S_ISREG($s[2]) && $s[3] != 1;
        },
      },
      $root
    );
  ' "$root" 2>/dev/null || fail "$label contains a symlink or special file"
}

tree_fingerprint() {
  local root=$1
  local allow_symlink=${2:-0}
  perl -MFile::Find -MDigest::SHA -MFcntl=:mode -e '
    use strict;
    use warnings;
    my ($root, $allow_symlink) = @ARGV;
    my @path;
    find(
      {
        no_chdir => 1,
        follow => 0,
        wanted => sub { push @path, $File::Find::name; },
      },
      $root
    );
    my $all = Digest::SHA->new(256);
    for my $path (sort @path) {
      my @s = lstat($path);
      die "lstat: $!\n" unless @s;
      die "symlink or special\n"
        unless S_ISDIR($s[2]) || S_ISREG($s[2])
          || ($allow_symlink && S_ISLNK($s[2]));
      my $relative = $path eq $root ? "." : substr($path, length($root) + 1);
      my $type = S_ISDIR($s[2]) ? "d" : S_ISREG($s[2]) ? "f" : "l";
      $all->add(join("\0", $relative, $type, sprintf("%04o", $s[2] & 07777),
        $s[4], $s[5], $s[7]), "\0");
      if (S_ISREG($s[2])) {
        open(my $fh, "<:raw", $path) or die "open: $!\n";
        my $file = Digest::SHA->new(256);
        $file->addfile($fh);
        close($fh) or die "close: $!\n";
        $all->add($file->hexdigest, "\0");
      } elsif (S_ISLNK($s[2])) {
        $all->add(readlink($path), "\0");
      }
      if ($^O eq "darwin" && !S_ISLNK($s[2])) {
        open(my $names, "-|", "/usr/bin/xattr", $path)
          or die "xattr names: $!\n";
        my @name = sort map { chomp; $_ } <$names>;
        close($names) or die "xattr names read failed\n";
        for my $name (@name) {
          open(my $value, "-|", "/usr/bin/xattr", "-px", $name, $path)
            or die "xattr value: $!\n";
          local $/;
          my $hex = <$value> // "";
          close($value) or die "xattr value read failed\n";
          $hex =~ s/\s+//g;
          $all->add($name, "\0", $hex, "\0");
        }
      }
    }
    print $all->hexdigest, "\n";
  ' "$root" "$allow_symlink"
}

sync_path() {
  local path=$1
  local audit_label=${2:-$(basename "$path")}
  perl -MFcntl=:DEFAULT -e '
    use strict;
    use warnings;
    sysopen(my $fh, $ARGV[0], O_RDONLY) or die "open: $!\n";
    $fh->sync or die "sync: $!\n";
  ' "$path" || fail "fsync failed for $path"
  if [[ "$ARG_FIXTURE_MODE" == 1 \
    && -n "${BEAN_ZW3RK_FINALIZER_TEST_FSYNC_LOG:-}" ]]; then
    printf 'fsync-%s:%s\n' "$([[ -d "$path" ]] && printf dir || printf file)" \
      "$audit_label" >>"$BEAN_ZW3RK_FINALIZER_TEST_FSYNC_LOG"
  fi
}

sync_tree() {
  local root=$1
  perl -MFile::Find -MFcntl=:DEFAULT -MFcntl=:mode -e '
    use strict;
    use warnings;
    my ($root) = @ARGV;
    my (@file, @dir);
    find(
      {
        no_chdir => 1,
        follow => 0,
        wanted => sub {
          my @s = lstat($File::Find::name);
          die "lstat: $!\n" unless @s;
          push @{S_ISDIR($s[2]) ? \@dir : \@file}, $File::Find::name
            if S_ISDIR($s[2]) || S_ISREG($s[2]);
        },
      },
      $root
    );
    for my $path (@file, reverse sort @dir) {
      sysopen(my $fh, $path, O_RDONLY) or die "open $path: $!\n";
      $fh->sync or die "sync $path: $!\n";
    }
  ' "$root" || fail "recursive fsync failed for $root"
}

same_device() {
  local first=$1
  local second=$2
  [[ $(perl -e 'my @s=lstat($ARGV[0]); print $s[0]' "$first") == \
    "$(perl -e 'my @s=lstat($ARGV[0]); print $s[0]' "$second")" ]]
}

parse_args() {
  while (($#)); do
    case "$1" in
      --fixture-mode) ARG_FIXTURE_MODE=1 ;;
      --fixture-root) shift; (($#)) || fail "missing --fixture-root value"; ARG_FIXTURE_ROOT=$1 ;;
      --source-repository) shift; (($#)) || fail "missing --source-repository value"; ARG_SOURCE=$1 ;;
      --cut-sha) shift; (($#)) || fail "missing --cut-sha value"; ARG_CUT_SHA=$1 ;;
      --coordinator-archive) shift; (($#)) || fail "missing --coordinator-archive value"; ARG_ARCHIVE=$1 ;;
      --zw3rk-rehearsal-repository) shift; (($#)) || fail "missing --zw3rk-rehearsal-repository value"; ARG_REHEARSAL=$1 ;;
      --final-stage-repository) shift; (($#)) || fail "missing --final-stage-repository value"; ARG_FINAL_STAGE=$1 ;;
      --backup-repository) shift; (($#)) || fail "missing --backup-repository value"; ARG_BACKUP=$1 ;;
      --failed-final-repository) shift; (($#)) || fail "missing --failed-final-repository value"; ARG_FAILED_FINAL=$1 ;;
      --authority) shift; (($#)) || fail "missing --authority value"; ARG_AUTHORITY=$1 ;;
      --git-tool) shift; (($#)) || fail "missing --git-tool value"; ARG_GIT_TOOL=$1 ;;
      --git-tool-mode) shift; (($#)) || fail "missing --git-tool-mode value"; ARG_GIT_TOOL_MODE=$1 ;;
      --git-tool-identity) shift; (($#)) || fail "missing --git-tool-identity value"; ARG_GIT_TOOL_IDENTITY=$1 ;;
      --git-tool-sha256) shift; (($#)) || fail "missing --git-tool-sha256 value"; ARG_GIT_TOOL_SHA256=$1 ;;
      --git-tool-version) shift; (($#)) || fail "missing --git-tool-version value"; ARG_GIT_TOOL_VERSION=$1 ;;
      --make-tool) shift; (($#)) || fail "missing --make-tool value"; ARG_MAKE_TOOL=$1 ;;
      --make-tool-mode) shift; (($#)) || fail "missing --make-tool-mode value"; ARG_MAKE_TOOL_MODE=$1 ;;
      --make-tool-identity) shift; (($#)) || fail "missing --make-tool-identity value"; ARG_MAKE_TOOL_IDENTITY=$1 ;;
      --make-tool-sha256) shift; (($#)) || fail "missing --make-tool-sha256 value"; ARG_MAKE_TOOL_SHA256=$1 ;;
      --make-tool-version) shift; (($#)) || fail "missing --make-tool-version value"; ARG_MAKE_TOOL_VERSION=$1 ;;
      --cc-tool) shift; (($#)) || fail "missing --cc-tool value"; ARG_CC_TOOL=$1 ;;
      --cc-tool-mode) shift; (($#)) || fail "missing --cc-tool-mode value"; ARG_CC_TOOL_MODE=$1 ;;
      --cc-tool-identity) shift; (($#)) || fail "missing --cc-tool-identity value"; ARG_CC_TOOL_IDENTITY=$1 ;;
      --cc-tool-sha256) shift; (($#)) || fail "missing --cc-tool-sha256 value"; ARG_CC_TOOL_SHA256=$1 ;;
      --cc-tool-version) shift; (($#)) || fail "missing --cc-tool-version value"; ARG_CC_TOOL_VERSION=$1 ;;
      --gradle-tool) shift; (($#)) || fail "missing --gradle-tool value"; ARG_GRADLE_TOOL=$1 ;;
      --gradle-tool-mode) shift; (($#)) || fail "missing --gradle-tool-mode value"; ARG_GRADLE_TOOL_MODE=$1 ;;
      --gradle-tool-identity) shift; (($#)) || fail "missing --gradle-tool-identity value"; ARG_GRADLE_TOOL_IDENTITY=$1 ;;
      --gradle-tool-sha256) shift; (($#)) || fail "missing --gradle-tool-sha256 value"; ARG_GRADLE_TOOL_SHA256=$1 ;;
      --gradle-runtime-root) shift; (($#)) || fail "missing --gradle-runtime-root value"; ARG_GRADLE_RUNTIME_ROOT=$1 ;;
      --gradle-runtime-identity) shift; (($#)) || fail "missing --gradle-runtime-identity value"; ARG_GRADLE_RUNTIME_IDENTITY=$1 ;;
      --gradle-runtime-fingerprint) shift; (($#)) || fail "missing --gradle-runtime-fingerprint value"; ARG_GRADLE_RUNTIME_FINGERPRINT=$1 ;;
      --java-home) shift; (($#)) || fail "missing --java-home value"; ARG_JAVA_HOME=$1 ;;
      --java-home-identity) shift; (($#)) || fail "missing --java-home-identity value"; ARG_JAVA_HOME_IDENTITY=$1 ;;
      --java-home-fingerprint) shift; (($#)) || fail "missing --java-home-fingerprint value"; ARG_JAVA_HOME_FINGERPRINT=$1 ;;
      --java-tool) shift; (($#)) || fail "missing --java-tool value"; ARG_JAVA_TOOL=$1 ;;
      --java-tool-mode) shift; (($#)) || fail "missing --java-tool-mode value"; ARG_JAVA_TOOL_MODE=$1 ;;
      --java-tool-identity) shift; (($#)) || fail "missing --java-tool-identity value"; ARG_JAVA_TOOL_IDENTITY=$1 ;;
      --java-tool-sha256) shift; (($#)) || fail "missing --java-tool-sha256 value"; ARG_JAVA_TOOL_SHA256=$1 ;;
      --protected-www-repository) shift; (($#)) || fail "missing --protected-www-repository value"; ARG_PROTECTED_WWW=$1 ;;
      --protected-profile-tree) shift; (($#)) || fail "missing --protected-profile-tree value"; ARG_PROTECTED_PROFILE=$1 ;;
      --action) shift; (($#)) || fail "missing --action value"; ARG_ACTION=$1 ;;
      -h|--help) usage; exit 0 ;;
      *) fail "unknown argument: $1" ;;
    esac
    shift
  done

  local name
  for name in ARG_SOURCE ARG_CUT_SHA ARG_ARCHIVE ARG_REHEARSAL \
    ARG_FINAL_STAGE ARG_BACKUP ARG_FAILED_FINAL ARG_AUTHORITY \
    ARG_GIT_TOOL ARG_GIT_TOOL_MODE ARG_GIT_TOOL_IDENTITY \
    ARG_GIT_TOOL_SHA256 ARG_GIT_TOOL_VERSION \
    ARG_MAKE_TOOL ARG_MAKE_TOOL_MODE ARG_MAKE_TOOL_IDENTITY \
    ARG_MAKE_TOOL_SHA256 ARG_MAKE_TOOL_VERSION \
    ARG_CC_TOOL ARG_CC_TOOL_MODE ARG_CC_TOOL_IDENTITY \
    ARG_CC_TOOL_SHA256 ARG_CC_TOOL_VERSION \
    ARG_GRADLE_TOOL ARG_GRADLE_TOOL_MODE ARG_GRADLE_TOOL_IDENTITY \
    ARG_GRADLE_TOOL_SHA256 ARG_GRADLE_RUNTIME_ROOT \
    ARG_GRADLE_RUNTIME_IDENTITY ARG_GRADLE_RUNTIME_FINGERPRINT \
    ARG_JAVA_HOME ARG_JAVA_HOME_IDENTITY ARG_JAVA_HOME_FINGERPRINT ARG_JAVA_TOOL \
    ARG_JAVA_TOOL_MODE ARG_JAVA_TOOL_IDENTITY ARG_JAVA_TOOL_SHA256 \
    ARG_PROTECTED_WWW ARG_PROTECTED_PROFILE; do
    [[ -n "${!name}" ]] || fail "missing required option for $name"
  done
  [[ "$ARG_CUT_SHA" =~ ^[0-9a-f]{40}$ ]] \
    || fail "CUT_SHA must be full lowercase 40-hex"
  local tool_label tool_prefix mode_name identity_name sha_name version_name
  for tool_label in git make cc; do
    case "$tool_label" in
      git) tool_prefix=ARG_GIT_TOOL ;;
      make) tool_prefix=ARG_MAKE_TOOL ;;
      cc) tool_prefix=ARG_CC_TOOL ;;
    esac
    mode_name="${tool_prefix}_MODE"
    identity_name="${tool_prefix}_IDENTITY"
    sha_name="${tool_prefix}_SHA256"
    version_name="${tool_prefix}_VERSION"
    [[ "${!mode_name}" =~ ^0[0-7]{3}$ ]] \
      || fail "$tool_label tool mode must be four octal digits"
    [[ "${!identity_name}" =~ ^[0-9]+:[0-9]+$ ]] \
      || fail "$tool_label tool identity must be DEV:INO"
    [[ "${!sha_name}" =~ ^[0-9a-f]{64}$ ]] \
      || fail "$tool_label tool SHA-256 must be lowercase 64-hex"
    validate_record_value "${!version_name}" "$tool_label tool version"
  done
  local mode identity sha
  for tool_label in gradle java; do
    case "$tool_label" in
      gradle)
        mode=$ARG_GRADLE_TOOL_MODE
        identity=$ARG_GRADLE_TOOL_IDENTITY
        sha=$ARG_GRADLE_TOOL_SHA256
        ;;
      java)
        mode=$ARG_JAVA_TOOL_MODE
        identity=$ARG_JAVA_TOOL_IDENTITY
        sha=$ARG_JAVA_TOOL_SHA256
        ;;
    esac
    [[ "$mode" =~ ^0[0-7]{3}$ ]] \
      || fail "$tool_label tool mode must be four octal digits"
    [[ "$identity" =~ ^[0-9]+:[0-9]+$ ]] \
      || fail "$tool_label tool identity must be DEV:INO"
    [[ "$sha" =~ ^[0-9a-f]{64}$ ]] \
      || fail "$tool_label tool SHA-256 must be lowercase 64-hex"
  done
  [[ "$ARG_JAVA_HOME_IDENTITY" =~ ^[0-9]+:[0-9]+$ ]] \
    || fail "Java home identity must be DEV:INO"
  [[ "$ARG_GRADLE_RUNTIME_IDENTITY" =~ ^[0-9]+:[0-9]+$ ]] \
    || fail "Gradle runtime identity must be DEV:INO"
  [[ "$ARG_GRADLE_RUNTIME_FINGERPRINT" =~ ^[0-9a-f]{64}$ ]] \
    || fail "Gradle runtime fingerprint must be lowercase 64-hex"
  [[ "$ARG_JAVA_HOME_FINGERPRINT" =~ ^[0-9a-f]{64}$ ]] \
    || fail "Java home fingerprint must be lowercase 64-hex"
  if [[ "$COMMAND" == recover ]]; then
    [[ "$ARG_ACTION" == rollback || "$ARG_ACTION" == complete ]] \
      || fail "recover requires --action rollback or --action complete"
  elif [[ -n "$ARG_ACTION" ]]; then
    fail "--action is valid only for recover"
  fi
}

validate_paths() {
  local path label
  for path in "$ARG_SOURCE" "$ARG_ARCHIVE" "$ARG_REHEARSAL" \
    "$ARG_FINAL_STAGE" "$ARG_BACKUP" "$ARG_FAILED_FINAL" "$ARG_AUTHORITY" \
    "$ARG_GIT_TOOL" "$ARG_MAKE_TOOL" "$ARG_CC_TOOL" "$ARG_GRADLE_TOOL" \
    "$ARG_GRADLE_RUNTIME_ROOT" "$ARG_JAVA_HOME" "$ARG_JAVA_TOOL" \
    "$ARG_PROTECTED_WWW" "$ARG_PROTECTED_PROFILE"; do
    validate_lexical_absolute_path "$path" "finalization path"
    assert_path_components_safe "$path" "finalization path"
  done
  canonical_existing_directory "$ARG_ARCHIVE" "coordinator archive" >/dev/null
  canonical_existing_directory "$ARG_REHEARSAL" "zw3rk rehearsal repository" >/dev/null
  canonical_existing_file "$ARG_AUTHORITY" "finalization authority" >/dev/null
  canonical_existing_file "$ARG_GRADLE_TOOL" "Gradle tool" >/dev/null
  [[ -e "$ARG_GRADLE_RUNTIME_ROOT" && ! -L "$ARG_GRADLE_RUNTIME_ROOT" ]] \
    || fail "Gradle runtime root must be a regular file or directory"
  canonical_existing_directory "$ARG_JAVA_HOME" "Java home" >/dev/null
  canonical_existing_file "$ARG_JAVA_TOOL" "Java tool" >/dev/null
  canonical_existing_directory "$ARG_PROTECTED_WWW" "protected www repository" >/dev/null
  canonical_existing_directory "$ARG_PROTECTED_PROFILE" "protected profile tree" >/dev/null
  canonical_existing_directory "$(dirname "$ARG_SOURCE")" "source parent" >/dev/null
  canonical_existing_directory "$(dirname "$ARG_BACKUP")" "backup parent" >/dev/null

  [[ "$ARG_FINAL_STAGE" == "$ARG_ARCHIVE/finalization/staged/zw3rk-final" ]] \
    || fail "final stage must use the exact archive finalization path"
  [[ "$ARG_FAILED_FINAL" == "$ARG_ARCHIVE/finalization/failed/zw3rk-final" ]] \
    || fail "failed final must use the exact archive finalization path"
  assert_disjoint "finalization" \
    "$ARG_SOURCE" "$ARG_ARCHIVE" "$ARG_REHEARSAL" "$ARG_BACKUP" \
    "$ARG_PROTECTED_WWW" "$ARG_PROTECTED_PROFILE" "$ARG_AUTHORITY" \
    "$ARG_GIT_TOOL" "$ARG_MAKE_TOOL" "$ARG_CC_TOOL" "$ARG_GRADLE_TOOL" \
    "$ARG_JAVA_TOOL"
  for path in "$ARG_SOURCE" "$ARG_ARCHIVE" "$ARG_REHEARSAL" \
    "$ARG_BACKUP" "$ARG_PROTECTED_WWW" "$ARG_PROTECTED_PROFILE" \
    "$ARG_AUTHORITY"; do
    if path_contains "$ARG_JAVA_HOME" "$path" \
      || path_contains "$path" "$ARG_JAVA_HOME"; then
      fail "Java home overlaps a finalization path: $ARG_JAVA_HOME / $path"
    fi
  done
  assert_disjoint "protected" \
    "$ARG_FINAL_STAGE" "$ARG_FAILED_FINAL" "$ARG_PROTECTED_WWW" \
    "$ARG_PROTECTED_PROFILE"
  if path_contains "$ARG_ARCHIVE" "$ARG_AUTHORITY"; then
    fail "authority must remain external to the coordinator archive"
  fi

  if [[ "$ARG_FIXTURE_MODE" == 1 ]]; then
    canonical_existing_directory "$ARG_FIXTURE_ROOT" "fixture root" >/dev/null
    [[ -f "$ARG_FIXTURE_ROOT/.bean-zw3rk-finalization-fixture" \
      && ! -L "$ARG_FIXTURE_ROOT/.bean-zw3rk-finalization-fixture" \
      && $(<"$ARG_FIXTURE_ROOT/.bean-zw3rk-finalization-fixture") == \
        bean-zw3rk-finalization-fixture-v1 ]] \
      || fail "fixture mode requires its exact sandbox marker"
    for path in "$ARG_SOURCE" "$ARG_ARCHIVE" "$ARG_REHEARSAL" \
      "$ARG_FINAL_STAGE" "$ARG_BACKUP" "$ARG_FAILED_FINAL" "$ARG_AUTHORITY" \
      "$ARG_PROTECTED_WWW" "$ARG_PROTECTED_PROFILE"; do
      path_contains "$ARG_FIXTURE_ROOT" "$path" \
        || fail "fixture path escapes its sandbox: $path"
    done
  else
    [[ -z "$ARG_FIXTURE_ROOT" ]] || fail "normal mode does not accept fixture root"
    [[ "$ARG_SOURCE" == "$PRODUCTION_SOURCE" ]] \
      || fail "normal source path differs from ADR-0041"
    [[ "$ARG_PROTECTED_WWW" == "$PROTECTED_WWW" ]] \
      || fail "normal protected www path differs from ADR-0041"
    [[ "$ARG_PROTECTED_PROFILE" == "$PROTECTED_PROFILE" ]] \
      || fail "normal protected profile path differs from the protected profile tree"
  fi
}

initialize_private_temp_root() {
  local parent
  if [[ "$ARG_FIXTURE_MODE" == 1 ]]; then
    parent=$ARG_FIXTURE_ROOT
    TEMP_ROOT="$ARG_FIXTURE_ROOT/private-finalizer-temporaries"
  else
    parent=$(dirname "$ARG_ARCHIVE")
    TEMP_ROOT="$ARG_ARCHIVE.private-finalizer-temporaries"
  fi
  canonical_existing_directory "$parent" "private temporary parent" >/dev/null
  if [[ ! -e "$TEMP_ROOT" && ! -L "$TEMP_ROOT" ]]; then
    mkdir -m 0700 "$TEMP_ROOT"
  fi
  canonical_existing_directory "$TEMP_ROOT" "private finalizer temporary root" \
    >/dev/null
  perl -MFcntl=:mode -e '
    my @s = lstat($ARGV[0]);
    exit 1 unless @s && S_ISDIR($s[2]) && !S_ISLNK($s[2])
      && $s[4] == $> && ($s[2] & 07777) == 0700;
  ' "$TEMP_ROOT" \
    || fail "private finalizer temporary root must be caller-owned mode 0700"
}

validate_authority() {
  assert_private_authority
  LC_ALL=C perl -e '
    use strict;
    use warnings;
    local $/;
    my $actual = <>;
    my @value = @ARGV;
    my @key = qw(
      format scope cut_sha source_repository coordinator_archive
      zw3rk_rehearsal_repository final_stage_repository backup_repository
      failed_final_repository expected_final_tree expected_final_commit origin_url
      git_tool_path git_tool_mode git_tool_identity git_tool_sha256 git_tool_version
      make_tool_path make_tool_mode make_tool_identity make_tool_sha256 make_tool_version
      cc_tool_path cc_tool_mode cc_tool_identity cc_tool_sha256 cc_tool_version
      gradle_tool_path gradle_tool_mode gradle_tool_identity gradle_tool_sha256
      gradle_runtime_root gradle_runtime_identity gradle_runtime_fingerprint
      java_home java_home_identity java_home_fingerprint
      java_tool_path java_tool_mode java_tool_identity java_tool_sha256
      protected_www_repository protected_profile_tree
    );
    my $expected = join("", map { "$key[$_]=$value[$_]\n" } 0..$#key);
    exit($actual eq $expected ? 0 : 1);
  ' "$ARG_AUTHORITY" \
    bean-zw3rk-source-finalization-authority-v1 \
    REPLACE_SOURCE_WITH_ZW3RK_ONLY_MASTER \
    "$ARG_CUT_SHA" "$ARG_SOURCE" "$ARG_ARCHIVE" "$ARG_REHEARSAL" \
    "$ARG_FINAL_STAGE" "$ARG_BACKUP" "$ARG_FAILED_FINAL" \
    "$(property "$ARG_AUTHORITY" expected_final_tree)" \
    "$(property "$ARG_AUTHORITY" expected_final_commit)" \
    "$(property "$ARG_AUTHORITY" origin_url)" \
    "$ARG_GIT_TOOL" "$ARG_GIT_TOOL_MODE" "$ARG_GIT_TOOL_IDENTITY" \
    "$ARG_GIT_TOOL_SHA256" "$ARG_GIT_TOOL_VERSION" \
    "$ARG_MAKE_TOOL" "$ARG_MAKE_TOOL_MODE" "$ARG_MAKE_TOOL_IDENTITY" \
    "$ARG_MAKE_TOOL_SHA256" "$ARG_MAKE_TOOL_VERSION" \
    "$ARG_CC_TOOL" "$ARG_CC_TOOL_MODE" "$ARG_CC_TOOL_IDENTITY" \
    "$ARG_CC_TOOL_SHA256" "$ARG_CC_TOOL_VERSION" \
    "$ARG_GRADLE_TOOL" "$ARG_GRADLE_TOOL_MODE" "$ARG_GRADLE_TOOL_IDENTITY" \
    "$ARG_GRADLE_TOOL_SHA256" "$ARG_GRADLE_RUNTIME_ROOT" \
    "$ARG_GRADLE_RUNTIME_IDENTITY" "$ARG_GRADLE_RUNTIME_FINGERPRINT" \
    "$ARG_JAVA_HOME" "$ARG_JAVA_HOME_IDENTITY" "$ARG_JAVA_HOME_FINGERPRINT" \
    "$ARG_JAVA_TOOL" "$ARG_JAVA_TOOL_MODE" "$ARG_JAVA_TOOL_IDENTITY" \
    "$ARG_JAVA_TOOL_SHA256" \
    "$ARG_PROTECTED_WWW" "$ARG_PROTECTED_PROFILE" \
    || fail "authority must use the exact v1 schema"
  [[ $(property "$ARG_AUTHORITY" format) == \
    bean-zw3rk-source-finalization-authority-v1 \
    && $(property "$ARG_AUTHORITY" scope) == \
      REPLACE_SOURCE_WITH_ZW3RK_ONLY_MASTER ]] \
    || fail "authority scope is not actual zw3rk source replacement"
  local key
  for key in cut_sha source_repository coordinator_archive \
    zw3rk_rehearsal_repository final_stage_repository backup_repository \
    failed_final_repository git_tool_path git_tool_mode git_tool_identity \
    git_tool_sha256 git_tool_version make_tool_path make_tool_mode \
    make_tool_identity make_tool_sha256 make_tool_version cc_tool_path \
    cc_tool_mode cc_tool_identity cc_tool_sha256 cc_tool_version \
    gradle_tool_path gradle_tool_mode gradle_tool_identity gradle_tool_sha256 \
    gradle_runtime_root gradle_runtime_identity gradle_runtime_fingerprint \
    java_home java_home_identity java_home_fingerprint java_tool_path java_tool_mode \
    java_tool_identity java_tool_sha256 \
    protected_www_repository protected_profile_tree; do
    local expected=
    case "$key" in
      cut_sha) expected=$ARG_CUT_SHA ;;
      source_repository) expected=$ARG_SOURCE ;;
      coordinator_archive) expected=$ARG_ARCHIVE ;;
      zw3rk_rehearsal_repository) expected=$ARG_REHEARSAL ;;
      final_stage_repository) expected=$ARG_FINAL_STAGE ;;
      backup_repository) expected=$ARG_BACKUP ;;
      failed_final_repository) expected=$ARG_FAILED_FINAL ;;
      git_tool_path) expected=$ARG_GIT_TOOL ;;
      git_tool_mode) expected=$ARG_GIT_TOOL_MODE ;;
      git_tool_identity) expected=$ARG_GIT_TOOL_IDENTITY ;;
      git_tool_sha256) expected=$ARG_GIT_TOOL_SHA256 ;;
      git_tool_version) expected=$ARG_GIT_TOOL_VERSION ;;
      make_tool_path) expected=$ARG_MAKE_TOOL ;;
      make_tool_mode) expected=$ARG_MAKE_TOOL_MODE ;;
      make_tool_identity) expected=$ARG_MAKE_TOOL_IDENTITY ;;
      make_tool_sha256) expected=$ARG_MAKE_TOOL_SHA256 ;;
      make_tool_version) expected=$ARG_MAKE_TOOL_VERSION ;;
      cc_tool_path) expected=$ARG_CC_TOOL ;;
      cc_tool_mode) expected=$ARG_CC_TOOL_MODE ;;
      cc_tool_identity) expected=$ARG_CC_TOOL_IDENTITY ;;
      cc_tool_sha256) expected=$ARG_CC_TOOL_SHA256 ;;
      cc_tool_version) expected=$ARG_CC_TOOL_VERSION ;;
      gradle_tool_path) expected=$ARG_GRADLE_TOOL ;;
      gradle_tool_mode) expected=$ARG_GRADLE_TOOL_MODE ;;
      gradle_tool_identity) expected=$ARG_GRADLE_TOOL_IDENTITY ;;
      gradle_tool_sha256) expected=$ARG_GRADLE_TOOL_SHA256 ;;
      gradle_runtime_root) expected=$ARG_GRADLE_RUNTIME_ROOT ;;
      gradle_runtime_identity) expected=$ARG_GRADLE_RUNTIME_IDENTITY ;;
      gradle_runtime_fingerprint) expected=$ARG_GRADLE_RUNTIME_FINGERPRINT ;;
      java_home) expected=$ARG_JAVA_HOME ;;
      java_home_identity) expected=$ARG_JAVA_HOME_IDENTITY ;;
      java_home_fingerprint) expected=$ARG_JAVA_HOME_FINGERPRINT ;;
      java_tool_path) expected=$ARG_JAVA_TOOL ;;
      java_tool_mode) expected=$ARG_JAVA_TOOL_MODE ;;
      java_tool_identity) expected=$ARG_JAVA_TOOL_IDENTITY ;;
      java_tool_sha256) expected=$ARG_JAVA_TOOL_SHA256 ;;
      protected_www_repository) expected=$ARG_PROTECTED_WWW ;;
      protected_profile_tree) expected=$ARG_PROTECTED_PROFILE ;;
    esac
    [[ $(property "$ARG_AUTHORITY" "$key") == "$expected" ]] \
      || fail "authority $key mismatch"
  done
  [[ $(property "$ARG_AUTHORITY" expected_final_tree) =~ ^[0-9a-f]{40}$ \
    && $(property "$ARG_AUTHORITY" expected_final_commit) =~ ^[0-9a-f]{40}$ ]] \
    || fail "authority expected Git identities are malformed"
}

emit_git_tree_ledger() {
  local repository=$1
  local commit=$2
  perl -MDigest::SHA -e '
    use strict;
    use warnings;
    my ($git, $repository, $commit) = @ARGV;
    open(my $ls, "-|", $git, "-c", "core.hooksPath=/dev/null", "-C",
      $repository, "ls-tree", "-rz", "--full-tree", $commit)
      or die "cannot run git ls-tree: $!\n";
    local $/ = "\0";
    my @row;
    while (defined(my $record = <$ls>)) {
      $record =~ s/\0\z//;
      next if $record eq "";
      my ($meta, $path) = split(/\t/, $record, 2);
      my ($mode, $type, $object) = split(/ /, $meta, 3);
      die "unexpected tree entry\n" unless defined $path && $type eq "blob";
      open(my $cat, "-|", $git, "-c", "core.hooksPath=/dev/null", "-C",
        $repository, "cat-file", "blob", $object)
        or die "cannot read blob: $!\n";
      binmode($cat, ":raw");
      my $digest = Digest::SHA->new(256);
      $digest->addfile($cat);
      close($cat) or die "cannot close git cat-file\n";
      my $encoded = $path;
      $encoded =~ s/%/%25/g;
      $encoded =~ s/([\x00-\x1F\x7F])/sprintf("%%%02X", ord($1))/ge;
      push @row, [$path, join("\t", $mode, $type, $encoded,
        $digest->hexdigest, $object)];
    }
    close($ls) or die "git ls-tree failed\n";
    binmode(STDOUT, ":raw");
    print "mode\ttype\tpath\tsha256\tgit_object\n";
    print $_->[1], "\n" for sort { $a->[0] cmp $b->[0] } @row;
  ' "$GIT_TOOL" "$repository" "$commit" \
    || fail "could not generate Git tree ledger"
}

validate_runner_owner_evidence() {
  local owner=$1
  local repository=$2
  local expected_head=$3
  local expected_tree_sha=$4
  local evidence="$ARG_ARCHIVE/evidence/$owner"
  [[ -f "$evidence/final.properties" && ! -L "$evidence/final.properties" \
    && -f "$evidence/final-tree.tsv" && ! -L "$evidence/final-tree.tsv" ]] \
    || fail "$owner accepted evidence is absent"
  [[ $(property "$evidence/final.properties" format) == \
      bean-local-split-owner-final-v1 \
    && $(property "$evidence/final.properties" owner) == "$owner" \
    && $(property "$evidence/final.properties" head) == "$expected_head" \
    && $(property "$evidence/final.properties" tree_sha256) == \
      "$expected_tree_sha" ]] \
    || fail "$owner accepted evidence properties mismatch"
  [[ $(sha256_file "$evidence/final-tree.tsv") == "$expected_tree_sha" ]] \
    || fail "$([[ "$owner" == zw3rk ]] && printf zw3rk || printf %s "$owner") final tree evidence SHA-256 mismatch"
  [[ $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" rev-parse HEAD) == \
    "$expected_head" ]] || fail "$owner repository HEAD differs from accepted evidence"
  fixture_interrupt before-owner-tree-ledger-write
  if ! emit_git_tree_ledger "$repository" HEAD \
    | cmp -s - "$evidence/final-tree.tsv"; then
    fail "$owner repository tree differs from accepted evidence"
  fi
  fixture_interrupt after-owner-tree-ledger-write
}

validate_runner_archive() {
  assert_private_archive
  assert_regular_no_follow_tree "$ARG_ARCHIVE" "coordinator archive"
  local plan="$ARG_ARCHIVE/plan.properties"
  local state="$ARG_ARCHIVE/state.properties"
  [[ $(property "$plan" format) == bean-local-three-owner-split-plan-v1 ]] \
    || fail "coordinator plan has the wrong format"
  [[ $(property "$state" state) == ZW3RK_PRUNE_REHEARSAL_STAGED ]] \
    || fail "actual finalization requires ZW3RK_PRUNE_REHEARSAL_STAGED"
  [[ $(property "$state" plan_sha256) == "$(sha256_file "$plan")" ]] \
    || fail "coordinator plan/state integrity mismatch"
  [[ $(property "$plan" fixture_mode) == "$ARG_FIXTURE_MODE" \
    && $(property "$plan" cut_sha) == "$ARG_CUT_SHA" \
    && $(property "$plan" source_repository) == "$ARG_SOURCE" \
    && $(property "$plan" coordinator_archive) == "$ARG_ARCHIVE" \
    && $(property "$plan" zw3rk_prune_staging) == "$ARG_REHEARSAL" ]] \
    || fail "coordinator plan differs from explicit finalization inputs"
  local validation="$ARG_ARCHIVE/evidence/downstream-validation.properties"
  local validation_sha="$ARG_ARCHIVE/evidence/downstream-validation.sha256"
  [[ -f "$validation" && ! -L "$validation" \
    && -f "$validation_sha" && ! -L "$validation_sha" ]] \
    || fail "accepted downstream validation evidence is absent"
  [[ $(property "$validation" format) == bean-split-downstream-validation-v1 \
    && $(property "$validation" cut_sha) == "$ARG_CUT_SHA" ]] \
    || fail "downstream validation tuple mismatch"
  [[ $(property "$validation" status) == ACCEPTED ]] \
    || fail "downstream validation is not ACCEPTED"
  [[ $(property "$validation_sha" downstream_validation_sha256) == \
    "$(sha256_file "$validation")" ]] \
    || fail "downstream validation SHA evidence mismatch"
  local owner
  for owner in kalxas bitgongjakso; do
    [[ $(property "$validation" "${owner}_tree_sha256") == \
      "$(property "$plan" "${owner}_tree_sha256")" ]] \
      || fail "downstream validation $owner tree mismatch"
  done
  validate_runner_owner_evidence zw3rk "$ARG_REHEARSAL" \
    "$(property "$plan" zw3rk_rehearsal_head)" \
    "$(property "$plan" zw3rk_rehearsal_tree_sha256)"
  [[ $(path_identity "$ARG_REHEARSAL") == \
    "$(property "$plan" zw3rk_rehearsal_inode)" ]] \
    || fail "zw3rk rehearsal inode differs from accepted plan"
}

validate_rehearsal() {
  [[ -d "$ARG_REHEARSAL/.git" && ! -L "$ARG_REHEARSAL/.git" ]] \
    || fail "zw3rk rehearsal is not an independent Git repository"
  [[ -z $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$ARG_REHEARSAL" \
    status --porcelain=v1 --untracked-files=all) ]] \
    || fail "zw3rk rehearsal repository is not clean"
  local expected_tree expected_commit actual_tree derived
  expected_tree=$(property "$ARG_AUTHORITY" expected_final_tree)
  expected_commit=$(property "$ARG_AUTHORITY" expected_final_commit)
  actual_tree=$("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$ARG_REHEARSAL" \
    rev-parse 'HEAD^{tree}')
  [[ "$actual_tree" == "$expected_tree" ]] \
    || fail "rehearsal tree differs from authority"
  derived=$(derive_final_commit "$actual_tree")
  [[ "$derived" == "$expected_commit" ]] \
    || fail "derived final commit differs from authority"
  if "$GIT_TOOL" -C "$ARG_REHEARSAL" ls-tree -r HEAD \
    | awk '$1 == "120000" { found=1 } END { exit found ? 0 : 1 }'; then
    fail "zw3rk rehearsal contains a symlink"
  fi
}

hash_final_commit() {
  local tree_oid=$1
  local epoch=$2
  local timezone=$3
  {
    printf 'tree %s\n' "$tree_oid"
    printf 'parent %s\n' "$ARG_CUT_SHA"
    printf 'author Cardano Bean Split Coordinator <split-coordinator@example.invalid> %s %s\n' \
      "$epoch" "$timezone"
    printf 'committer Cardano Bean Split Coordinator <split-coordinator@example.invalid> %s %s\n' \
      "$epoch" "$timezone"
    printf '\ncut: finalize zw3rk retained source at %s\n' "$ARG_CUT_SHA"
  } | "$GIT_TOOL" hash-object -t commit --stdin
}

derive_final_commit() {
  local tree_oid=$1
  local plan="$ARG_ARCHIVE/finalization/plan.properties"
  local repository epoch="" timezone=""
  for repository in "$ARG_SOURCE" "$ARG_BACKUP" \
    "$ARG_FINAL_STAGE" "$ARG_FAILED_FINAL"; do
    if [[ -d "$repository/.git" && ! -L "$repository/.git" ]] \
      && "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
        cat-file -e "$ARG_CUT_SHA^{commit}" 2>/dev/null; then
      epoch=$("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
        show -s --format=%ct "$ARG_CUT_SHA")
      timezone=$("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
        show -s --format=%ci "$ARG_CUT_SHA" | awk '{print $NF}')
      break
    fi
  done
  if [[ -z "$epoch" && -f "$plan" && ! -L "$plan" ]]; then
    epoch=$(property "$plan" cut_commit_epoch)
    timezone=$(property "$plan" cut_commit_timezone)
  fi
  [[ "$epoch" =~ ^[0-9]+$ && "$timezone" =~ ^[+-][0-9]{4}$ ]] \
    || fail "exact CUT commit timestamp is unavailable"
  hash_final_commit "$tree_oid" "$epoch" "$timezone"
}

git_common_dir() {
  local repository=$1
  local common
  common=$("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" rev-parse \
    --path-format=absolute --git-common-dir)
  printf '%s\n' "$common"
}

emit_ref_ledger() {
  local repository=$1
  "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" for-each-ref \
    --format='%(refname)%09%(objectname)%09%(objecttype)%09%(symref)' refs \
    | LC_ALL=C sort
}

emit_hook_ledger() {
  local repository=$1
  local cut_sha=$2
  local hook path kind target object mode
  for hook in commit-msg pre-commit pre-push; do
    path="$repository/.git/hooks/$hook"
    target=-
    if [[ -L "$path" ]]; then
      kind=symlink
      target=$(readlink "$path")
    else
      kind=regular
    fi
    object=$("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
      rev-parse "$cut_sha:scripts/hooks/$hook")
    mode=$("$GIT_TOOL" -C "$repository" ls-tree "$cut_sha" "scripts/hooks/$hook" \
      | awk '{print $1}')
    printf '%s\t%s\t%s\t%s\t%s\n' \
      "$hook" "$kind" "$target" "$mode" "$object"
  done
}

validate_safe_config() {
  local repository=$1
  local origin_url=$2
  local key value origin_urls origin_fetches
  while IFS= read -r key; do
    case "$key" in
      core.repositoryformatversion|core.filemode|core.bare|core.logallrefupdates|\
      core.ignorecase|core.precomposeunicode|core.hookspath|core.editor|\
      user.name|user.email|remote.origin.url|remote.origin.fetch|\
      credential.helper|branch.master.remote|branch.master.merge|\
      branch.master.vscode-merge-base|branch.undefined.vscode-merge-base|\
      rerere.enabled|rerere.autoupdate|extensions.worktreeconfig|\
      lfs.repositoryformatversion) ;;
      *) fail "source local config contains an unsafe key: $key" ;;
    esac
  done < <("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
    config --local --name-only --list | LC_ALL=C sort -u)
  [[ $("$GIT_TOOL" -C "$repository" config --local --get-all core.bare) == false ]] \
    || fail "source core.bare must be false"
  [[ $("$GIT_TOOL" -C "$repository" config --local --get-all core.hooksPath) == \
    "$ARG_SOURCE/.git/hooks" ]] \
    || fail "source core.hooksPath must be the exact final source hook directory"
  [[ $("$GIT_TOOL" -C "$repository" config --local --get-all branch.master.remote) == \
    origin \
    && $("$GIT_TOOL" -C "$repository" config --local --get-all branch.master.merge) == \
      refs/heads/master ]] \
    || fail "source master upstream config is unsafe"
  origin_urls=$("$GIT_TOOL" -C "$repository" config --local --get-all \
    remote.origin.url || true)
  [[ "$origin_urls" == "$origin_url" ]] \
    || fail "source origin URL must occur exactly once"
  origin_fetches=$("$GIT_TOOL" -C "$repository" config --local --get-all \
    remote.origin.fetch || true)
  [[ "$origin_fetches" == '+refs/heads/*:refs/remotes/origin/*' ]] \
    || fail "source origin fetch refspec must occur exactly once"
  [[ $("$GIT_TOOL" -C "$repository" remote) == origin \
    && $("$GIT_TOOL" -C "$repository" remote get-url origin) == "$origin_url" \
    && $("$GIT_TOOL" -C "$repository" remote get-url --push origin) == "$origin_url" ]] \
    || fail "source origin config differs from authority"
  while IFS= read -r value; do
    [[ -z "$value" || "$value" == '!gh auth git-credential' ]] \
      || fail "source credential helper is not the audited safe value"
  done < <("$GIT_TOOL" -C "$repository" config --local --get-all credential.helper || true)
  [[ ! -e "$repository/.git/config.worktree" \
    && ! -L "$repository/.git/config.worktree" ]] \
    || fail "source has unexpected worktree-local config"
}

validate_safe_hooks() {
  local repository=$1
  local cut_sha=$2
  local hooks="$repository/.git/hooks"
  local path hook resolved expected object actual_mode
  while IFS= read -r path; do
    hook=$(basename "$path")
    case "$hook" in
      commit-msg|pre-commit|pre-push) ;;
      *.sample) ;;
      *) fail "source has an unapproved active Git hook: $hook" ;;
    esac
    if [[ -L "$path" && "$hook" == *.sample ]]; then
      fail "source has a symlink sample Git hook"
    fi
  done < <(find -P "$hooks" -mindepth 1 -maxdepth 1 \
    \( -type f -o -type l \) -print | LC_ALL=C sort)
  for hook in commit-msg pre-commit pre-push; do
    path="$hooks/$hook"
    [[ -f "$path" || -L "$path" ]] \
      || fail "source is missing approved $hook hook"
    expected="$repository/scripts/hooks/$hook"
    [[ -f "$expected" && ! -L "$expected" ]] \
      || fail "source tracked hook is absent: scripts/hooks/$hook"
    if [[ -L "$path" ]]; then
      resolved=$(cd "$(dirname "$path")" && cd "$(dirname "$(readlink "$path")")" \
        && printf '%s/%s\n' "$(pwd -P)" "$(basename "$(readlink "$path")")")
      [[ "$resolved" == "$expected" ]] \
        || fail "source active hook resolves outside its tracked CUT hook"
    fi
    object=$("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
      rev-parse "$cut_sha:scripts/hooks/$hook" 2>/dev/null) \
      || fail "source tracked hook is not committed at CUT"
    [[ $("$GIT_TOOL" hash-object "$path") == "$object" \
      && $("$GIT_TOOL" hash-object "$expected") == "$object" ]] \
      || fail "source active hook differs from its tracked CUT hook"
    actual_mode=$("$GIT_TOOL" -C "$repository" ls-tree "$cut_sha" "scripts/hooks/$hook" \
      | awk '{print $1}')
    [[ "$actual_mode" == 100755 && -x "$path" && -x "$expected" ]] \
      || fail "source approved hook mode differs from tracked CUT"
  done
}

validate_source_refs() {
  local repository=$1
  local cut_sha=$2
  local ref commit origin_head origin_head_ref origin_head_target
  if [[ -e "$repository/.git/packed-refs" \
    || -L "$repository/.git/packed-refs" ]]; then
    [[ -f "$repository/.git/packed-refs" \
      && ! -L "$repository/.git/packed-refs" ]] \
      || fail "source packed-refs must be a regular no-follow file"
  fi
  if [[ -f "$repository/.git/packed-refs" ]] \
    && awk '$1 !~ /^[#^]/ && $2 == "refs/remotes/origin/HEAD" { found=1 }
      END { exit found ? 0 : 1 }' "$repository/.git/packed-refs"; then
    fail "source origin HEAD must not have a packed direct row"
  fi
  origin_head=$("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
    rev-parse --path-format=absolute --git-path refs/remotes/origin/HEAD)
  origin_head_ref=$("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
    for-each-ref --format='%(refname)' refs/remotes/origin/HEAD)
  origin_head_target=$("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
    symbolic-ref -q refs/remotes/origin/HEAD 2>/dev/null || true)
  if [[ -n "$origin_head_target" ]]; then
    [[ "$origin_head_target" == refs/remotes/origin/master ]] \
      || fail "source origin HEAD must target refs/remotes/origin/master"
  elif [[ -n "$origin_head_ref" || -e "$origin_head" || -L "$origin_head" ]]; then
    fail "source origin HEAD must be symbolic"
  fi
  while IFS= read -r ref; do
    case "$ref" in
      refs/heads/master|refs/tags/*|refs/remotes/origin/master|\
      refs/remotes/origin/HEAD) ;;
      refs/heads/*) fail "source has a non-master local branch: $ref" ;;
      *) fail "source contains a forbidden ref: $ref" ;;
    esac
    if [[ "$ref" == refs/tags/* || "$ref" == refs/remotes/origin/master ]]; then
      commit=$("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
        rev-list -n 1 "$ref" 2>/dev/null) \
        || fail "source ref does not resolve to a commit: $ref"
      "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" merge-base \
        --is-ancestor "$commit" "$cut_sha" \
        || fail "source ref is not absorbed by CUT: $ref"
    fi
  done < <("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
    for-each-ref --format='%(refname)' refs)
  local heads
  heads=$("$GIT_TOOL" -C "$repository" for-each-ref --format='%(refname)' refs/heads)
  [[ "$heads" == refs/heads/master ]] \
    || fail "source has a non-master local branch"
}

validate_no_git_operation() {
  local repository=$1
  local label=${2:-source}
  local gitdir="$repository/.git"
  local marker
  for marker in MERGE_HEAD CHERRY_PICK_HEAD REVERT_HEAD BISECT_LOG \
    index.lock packed-refs.lock; do
    [[ ! -e "$gitdir/$marker" && ! -L "$gitdir/$marker" ]] \
      || fail "$label has an active Git operation or lock"
  done
  for marker in rebase-apply rebase-merge sequencer worktrees; do
    [[ ! -e "$gitdir/$marker" && ! -L "$gitdir/$marker" ]] \
      || fail "$label has linked Git worktrees or an active Git operation"
  done
  [[ -d "$gitdir/objects" && ! -L "$gitdir/objects" ]] \
    || fail "$label Git object database is not a real directory"
  assert_regular_no_follow_tree "$gitdir/objects" "$label Git object database"
  [[ ! -e "$gitdir/objects/info/alternates" \
    && ! -L "$gitdir/objects/info/alternates" ]] \
    || fail "$label uses object alternates"
  [[ ! -e "$gitdir/objects/info/http-alternates" \
    && ! -L "$gitdir/objects/info/http-alternates" ]] \
    || fail "$label uses HTTP object alternates"
  [[ ! -e "$gitdir/info/grafts" && ! -L "$gitdir/info/grafts" ]] \
    || fail "$label uses Git grafts"
  [[ $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
    rev-parse --is-shallow-repository) == false ]] \
    || fail "$label is shallow"
  [[ -z $(find -P "$gitdir/objects/pack" -maxdepth 1 \
    -type f -name '*.promisor' -print -quit 2>/dev/null) ]] \
    || fail "$label uses promisor objects"
  [[ -z $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
    for-each-ref --format='%(refname)' refs/replace) ]] \
    || fail "$label uses Git replacement refs"
}

validate_source_repository() {
  local repository=$1
  local expected_inode=${2-}
  [[ -d "$repository/.git" && ! -L "$repository/.git" ]] \
    || fail "source must have a real .git directory"
  [[ $(git_common_dir "$repository") == "$repository/.git" ]] \
    || fail "source Git common directory differs from its .git directory"
  [[ $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" symbolic-ref HEAD \
    2>/dev/null) == refs/heads/master ]] \
    || fail "source HEAD must be symbolic master"
  [[ $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" rev-parse HEAD) == \
    "$ARG_CUT_SHA" ]] || fail "source HEAD differs from CUT"
  [[ -z $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
    status --porcelain=v1 --untracked-files=all) \
    && -z $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" clean -ndx) ]] \
    || fail "source repository is not clean and sterile"
  local count path
  count=$("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
    worktree list --porcelain | awk '/^worktree / { count++ } END { print count+0 }')
  path=$("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
    worktree list --porcelain | awk '/^worktree / { sub(/^worktree /,""); print; exit }')
  [[ "$count" == 1 && "$path" == "$repository" ]] \
    || fail "source has linked Git worktrees"
  validate_no_git_operation "$repository"
  validate_source_refs "$repository" "$ARG_CUT_SHA"
  validate_safe_config "$repository" "$(property "$ARG_AUTHORITY" origin_url)"
  validate_safe_hooks "$repository" "$ARG_CUT_SHA"
  "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" fsck --full \
    --no-dangling >/dev/null || fail "source Git object closure failed fsck"
  if [[ -n "$expected_inode" ]]; then
    [[ $(path_identity "$repository") == "$expected_inode" ]] \
      || fail "source root inode changed"
  fi
}

validate_downstream_repository() {
  local owner=$1
  local label=$2
  local plan="$ARG_ARCHIVE/plan.properties"
  local repository
  repository=$(property "$plan" "${owner}_target")
  canonical_existing_directory "$repository" "$label repository" >/dev/null
  [[ -z $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
    status --porcelain=v1 --untracked-files=all) ]] \
    || fail "$label repository is not clean"
  validate_runner_owner_evidence "$owner" "$repository" \
    "$(property "$plan" "${owner}_head")" \
    "$(property "$plan" "${owner}_tree_sha256")"
  cold_verify "$repository" "$owner"
}

cold_verify() {
  local repository=$1
  local owner=$2
  local temporary checkout cache child_tmp child_path marker
  local fixture_environment=(
    "BEAN_ZW3RK_FINALIZER_COLD_ENVIRONMENT=1"
  )
  temporary=$(mktemp -d "$TEMP_ROOT/bean-finalizer-cold-$owner.XXXXXX")
  checkout="$temporary/repository"
  cache="$temporary/gradle-user-home"
  child_tmp="$temporary/tmp"
  mkdir -m 0700 "$child_tmp"
  "$GIT_TOOL" -c core.hooksPath=/dev/null clone --quiet --no-local --no-hardlinks \
    "$repository" "$checkout"
  if [[ "$ARG_FIXTURE_MODE" == 1 ]]; then
    marker=${BEAN_ZW3RK_FINALIZER_TEST_RECIPE_MARKER:-}
    if [[ -n "$marker" ]]; then
      validate_lexical_absolute_path "$marker" "fixture cold-check recipe marker"
      assert_path_components_safe "$marker" "fixture cold-check recipe marker"
      path_contains "$ARG_FIXTURE_ROOT" "$marker" \
        || fail "fixture cold-check recipe marker escapes its sandbox"
      fixture_environment+=(
        "BEAN_ZW3RK_FINALIZER_TEST_RECIPE_MARKER=$marker"
      )
    fi
    if [[ "${BEAN_ZW3RK_FINALIZER_TEST_EXPECT_CLEAN_COLD_ENV:-}" == 1 ]]; then
      fixture_environment+=(
        "BEAN_ZW3RK_FINALIZER_TEST_EXPECT_CLEAN_COLD_ENV=1"
        "BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_GRADLE=$GRADLE_TOOL"
        "BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_JAVA_HOME=$JAVA_HOME_TOOL"
        "BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_GIT=$GIT_TOOL"
        "BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_MAKE=$MAKE_TOOL"
        "BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_CC=$CC_TOOL"
        "BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_JAVA=$JAVA_TOOL"
      )
    fi
    local cold_ready=${BEAN_ZW3RK_FINALIZER_TEST_COLD_BARRIER_READY:-}
    local cold_release=${BEAN_ZW3RK_FINALIZER_TEST_COLD_BARRIER_RELEASE:-}
    if [[ -n "$cold_ready" || -n "$cold_release" ]]; then
      [[ -n "$cold_ready" && -n "$cold_release" ]] \
        || fail "fixture cold barrier requires ready and release paths"
      validate_lexical_absolute_path "$cold_ready" "fixture cold barrier ready"
      validate_lexical_absolute_path "$cold_release" "fixture cold barrier release"
      if ! path_contains "$ARG_FIXTURE_ROOT" "$cold_ready" \
        || ! path_contains "$ARG_FIXTURE_ROOT" "$cold_release"; then
        fail "fixture cold barrier path escapes its sandbox"
      fi
      fixture_environment+=(
        "BEAN_ZW3RK_FINALIZER_TEST_COLD_BARRIER_READY=$cold_ready"
        "BEAN_ZW3RK_FINALIZER_TEST_COLD_BARRIER_RELEASE=$cold_release"
      )
    fi
  fi
  child_path="${GIT_TOOL%/*}:${GRADLE_TOOL%/*}:${JAVA_TOOL%/*}"
  child_path="$child_path:${MAKE_TOOL%/*}:${CC_TOOL%/*}"
  child_path="$child_path:/usr/bin:$SYSTEM_BIN_TOOL"
  assert_path_tool_resolution "$child_path" "${GIT_TOOL##*/}" "$GIT_TOOL"
  assert_path_tool_resolution "$child_path" "${MAKE_TOOL##*/}" "$MAKE_TOOL"
  assert_path_tool_resolution "$child_path" "${CC_TOOL##*/}" "$CC_TOOL"
  assert_path_tool_resolution "$child_path" "${GRADLE_TOOL##*/}" "$GRADLE_TOOL"
  assert_path_tool_resolution "$child_path" "${JAVA_TOOL##*/}" "$JAVA_TOOL"
  if [[ "$ARG_FIXTURE_MODE" == 1 \
    && "${BEAN_ZW3RK_FINALIZER_TEST_EXPECT_CLEAN_COLD_ENV:-}" == 1 ]]; then
    fixture_environment+=(
      "BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_PATH=$child_path"
    )
  fi
  local clean_environment=(
    /usr/bin/env -i
    "PATH=$child_path"
    "LC_ALL=C"
    "LANG=C"
    "TMPDIR=$child_tmp"
    "JAVA_HOME=$JAVA_HOME_TOOL"
    "GRADLE=$GRADLE_TOOL"
    "GIT_OPTIONAL_LOCKS=0"
    "GIT_TERMINAL_PROMPT=0"
    "GIT_PROTOCOL_FROM_USER=0"
    "GIT_ALLOW_PROTOCOL=file"
    "GIT_NO_REPLACE_OBJECTS=1"
    "GIT_CONFIG_NOSYSTEM=1"
    "GIT_CONFIG_GLOBAL=/dev/null"
  )
  (
    "${clean_environment[@]}" "${fixture_environment[@]}" \
      "$MAKE_TOOL" -C "$checkout" GRADLE="$GRADLE_TOOL" \
      SHELL=/bin/sh '.SHELLFLAGS=-c' \
      policy-check >/dev/null
    local tuple="$ARG_ARCHIVE/inputs/artifact-tuple.properties"
    "${clean_environment[@]}" "${fixture_environment[@]}" \
      ZW3RK_ARTIFACT_REPOSITORY_URI="file://$(property "$ARG_ARCHIVE/plan.properties" artifact_repository)" \
      ZW3RK_ARTIFACT_VERSION="$(property "$ARG_ARCHIVE/plan.properties" artifact_version)" \
      ZW3RK_ARTIFACT_LEDGER_SHA256="$(property "$tuple" ledger_sha256)" \
      GRADLE_USER_HOME="$cache" \
      "$MAKE_TOOL" -C "$checkout" GRADLE="$GRADLE_TOOL" \
      SHELL=/bin/sh '.SHELLFLAGS=-c' \
      cut-cold-check >/dev/null
  )
  if [[ "$ARG_FIXTURE_MODE" == 0 ]]; then
    printf 'zw3rk source finalizer: preserved cold verification at %s\n' \
      "$temporary" >&2
  fi
}

assert_no_shared_inodes() {
  local stage=$1
  shift
  perl -MFile::Find -e '
    use strict;
    use warnings;
    my ($stage, @other) = @ARGV;
    my %inode;
    for my $root (@other) {
      find({no_chdir=>1,follow=>0,wanted=>sub{
        my @s=lstat($File::Find::name); die "lstat\n" unless @s;
        $inode{"$s[0]:$s[1]"}=$File::Find::name if -f _;
      }},$root);
    }
    find({no_chdir=>1,follow=>0,wanted=>sub{
      my @s=lstat($File::Find::name); die "lstat\n" unless @s;
      if (-f _) {
        die "shared inode\n" if exists $inode{"$s[0]:$s[1]"};
        die "hardlinked stage file\n" unless $s[3] == 1;
      }
    }},$stage);
  ' "$stage" "$@" 2>/dev/null \
    || fail "independent final stage contains a hardlink or shared inode"
}

install_final_hooks() {
  local repository=$1
  local hook
  for hook in commit-msg pre-commit pre-push; do
    rm -f "$repository/.git/hooks/$hook"
    cp "$repository/scripts/hooks/$hook" "$repository/.git/hooks/$hook"
    chmod 0755 "$repository/.git/hooks/$hook"
  done
}

recreate_remote_refs() {
  local source_ledger=$1
  local repository=$2
  local ref object symref
  while IFS=$'\t' read -r ref symref; do
    if [[ -n "$symref" ]]; then
      "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
        symbolic-ref --delete "$ref"
    else
      "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" update-ref -d "$ref"
    fi
  done < <("$GIT_TOOL" -C "$repository" for-each-ref \
    --format='%(refname)%09%(symref)' refs/remotes)
  while IFS=$'\t' read -r ref object _ symref; do
    [[ "$ref" == refs/remotes/* ]] || continue
    if [[ -n "$symref" ]]; then
      "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" symbolic-ref "$ref" "$symref"
    else
      "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" update-ref "$ref" "$object"
    fi
  done <"$source_ledger"
}

cleanup_prepare() {
  stop_rename_broker
  [[ -n "$PREP_ROOT" && -n "$PREP_ROOT_INODE" ]] || return 0
  fixture_interrupt before-prepare-cleanup
  if [[ -d "$PREP_ROOT" && ! -L "$PREP_ROOT" \
    && $(path_identity "$PREP_ROOT" 2>/dev/null) == "$PREP_ROOT_INODE" ]]; then
    printf 'zw3rk source finalizer: preserved failed preparation at %s\n' \
      "$PREP_ROOT" >&2
  elif [[ -e "$PREP_ROOT" || -L "$PREP_ROOT" ]]; then
    printf '%s\n' \
      'zw3rk source finalizer: unexpected prepare replacement preserved in place' >&2
  fi
}

validate_final_repository() {
  local repository=$1
  local expected_inode=${2-}
  local finalization="$ARG_ARCHIVE/finalization"
  [[ -d "$repository/.git" && ! -L "$repository/.git" ]] \
    || fail "final repository is not an independent Git repository"
  validate_no_git_operation "$repository" "final repository"
  [[ $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" symbolic-ref HEAD) == \
    refs/heads/master ]] || fail "final repository HEAD is not symbolic master"
  [[ $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" rev-parse HEAD) == \
    "$(property "$ARG_AUTHORITY" expected_final_commit)" \
    && $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" rev-parse 'HEAD^') == \
      "$ARG_CUT_SHA" \
    && $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" rev-parse 'HEAD^{tree}') == \
      "$(property "$ARG_AUTHORITY" expected_final_tree)" ]] \
    || fail "final repository commit/tree/parent tuple mismatch"
  [[ -z $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" \
    status --porcelain=v1 --untracked-files=all) \
    && -z $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" clean -ndx) ]] \
    || fail "final repository is not clean and sterile"
  "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$repository" fsck --full \
    --no-dangling >/dev/null || fail "final repository fsck failed"
  [[ $(sha256_file "$repository/.git/config") == \
    "$(property "$finalization/plan.properties" final_config_sha256)" ]] \
    || fail "final repository config differs from accepted plan"
  fixture_interrupt before-final-ref-ledger-write
  [[ $(emit_ref_ledger "$repository" | sha256_stream) == \
    "$(property "$finalization/plan.properties" final_refs_sha256)" ]] \
    || fail "final repository refs differ from accepted plan"
  fixture_interrupt after-final-ref-ledger-write
  [[ $(tree_fingerprint "$repository" 1) == \
    "$(property "$finalization/plan.properties" final_tree_fingerprint)" ]] \
    || fail "final repository no-follow ledger differs from accepted plan"
  validate_safe_config "$repository" "$(property "$ARG_AUTHORITY" origin_url)"
  validate_safe_hooks "$repository" "$ARG_CUT_SHA"
  if [[ -n "$expected_inode" ]]; then
    [[ $(path_identity "$repository") == "$expected_inode" ]] \
      || fail "final repository root inode changed"
  fi
}

validate_original_against_plan() {
  local repository=$1
  local plan="$ARG_ARCHIVE/finalization/plan.properties"
  validate_source_repository "$repository" "$(property "$plan" source_inode)"
  [[ $(sha256_file "$repository/.git/config") == \
    "$(property "$plan" source_config_sha256)" ]] \
    || fail "original repository config differs from prepared evidence"
  [[ $(tree_fingerprint "$repository" 1) == \
    "$(property "$plan" source_tree_fingerprint)" ]] \
    || fail "original repository no-follow ledger differs from prepared evidence"
  fixture_interrupt before-original-ref-ledger-write
  [[ $(emit_ref_ledger "$repository" | sha256_stream) == \
    "$(property "$plan" source_refs_sha256)" ]] \
    || fail "original repository refs differ from prepared evidence"
  fixture_interrupt after-original-ref-ledger-write
  fixture_interrupt before-original-hook-ledger-write
  [[ $(emit_hook_ledger "$repository" "$ARG_CUT_SHA" | sha256_stream) == \
    "$(property "$plan" source_hooks_sha256)" ]] \
    || fail "original repository hooks differ from prepared evidence"
  fixture_interrupt after-original-hook-ledger-write
}

clear_rename_broker() {
  exec 8>&- 2>/dev/null || true
  exec 9>&- 2>/dev/null || true
  RENAME_BROKER_PID=
  RENAME_BROKER_HELPER=
  RENAME_BROKER_HELPER_IDENTITY=
  RENAME_BROKER_HELPER_SHA256=
  RENAME_BROKER_ARMED=0
  RENAME_BROKER_BUSY=0
}

rename_helper_is_bound() {
  local helper=$1
  local expected_identity=$2
  local expected_sha=$3
  perl -MFcntl=:mode -e '
    my ($path, $expected) = @ARGV;
    my @s = lstat($path);
    exit 1 unless @s && S_ISREG($s[2]) && !S_ISLNK($s[2])
      && "$s[0]:$s[1]" eq $expected && $s[3] == 1
      && ($s[2] & 07777) == 0500;
  ' "$helper" "$expected_identity" \
    && [[ $(sha256_file "$helper" 2>/dev/null) == "$expected_sha" ]]
}

assert_bound_rename_helper() {
  rename_helper_is_bound "$1" "$2" "$3" \
    || fail "no-replace rename helper differs from reviewed bytes"
}

start_rename_broker() {
  local helper=$1
  local expected_identity=$2
  local expected_sha=$3
  if [[ -n "$RENAME_BROKER_PID" ]]; then
    [[ "$helper" == "$RENAME_BROKER_HELPER" \
      && "$expected_identity" == "$RENAME_BROKER_HELPER_IDENTITY" \
      && "$expected_sha" == "$RENAME_BROKER_HELPER_SHA256" ]] \
      || fail "rename broker authority changed within one finalizer process"
    kill -0 "$RENAME_BROKER_PID" 2>/dev/null \
      || fail "bound rename broker exited unexpectedly"
    return
  fi
  assert_bound_rename_helper "$helper" "$expected_identity" "$expected_sha"
  local control_root command_fifo response_fifo response
  control_root=$(mktemp -d "$TEMP_ROOT/bean-rename-broker.XXXXXXXX")
  chmod 0700 "$control_root"
  command_fifo="$control_root/command"
  response_fifo="$control_root/response"
  /usr/bin/mkfifo "$command_fifo" "$response_fifo"
  exec 8<>"$command_fifo"
  exec 9<>"$response_fifo"
  "$helper" --broker <"$command_fifo" >"$response_fifo" 8>&- 9>&- &
  RENAME_BROKER_PID=$!
  RENAME_BROKER_HELPER=$helper
  RENAME_BROKER_HELPER_IDENTITY=$expected_identity
  RENAME_BROKER_HELPER_SHA256=$expected_sha
  IFS= read -r response <&9 \
    || fail "bound rename broker did not become ready"
  [[ "$response" == READY ]] \
    || fail "bound rename broker returned an invalid readiness response"
  assert_bound_rename_helper "$helper" "$expected_identity" "$expected_sha"
}

ensure_rename_broker() {
  local plan="$FINALIZATION_ROOT/plan.properties"
  start_rename_broker "$FINALIZATION_ROOT/bin/rename-no-replace" \
    "$(property "$plan" rename_helper_identity)" \
    "$(property "$plan" rename_helper_sha256)"
}

stop_rename_broker() {
  [[ -n "$RENAME_BROKER_PID" ]] || return 0
  if [[ "$RENAME_BROKER_ARMED" == 1 ]]; then
    cancel_armed_rename_broker
  elif [[ "$RENAME_BROKER_BUSY" == 1 ]]; then
    kill -TERM "$RENAME_BROKER_PID" 2>/dev/null || true
    wait "$RENAME_BROKER_PID" 2>/dev/null || true
    clear_rename_broker
    return 0
  fi
  local response
  if kill -0 "$RENAME_BROKER_PID" 2>/dev/null; then
    printf 'STOP\0' >&8
    IFS= read -r response <&9 || response=
    [[ "$response" == STOPPED ]] \
      || fail "bound rename broker did not stop cleanly"
    wait "$RENAME_BROKER_PID" \
      || fail "bound rename broker exited with failure"
  fi
  clear_rename_broker
}

cancel_armed_rename_broker() {
  [[ -n "$RENAME_BROKER_PID" && "$RENAME_BROKER_ARMED" == 1 ]] || return 0
  local response
  printf 'CANCEL\0' >&8
  IFS= read -r response <&9 \
    || fail "bound rename broker exited while canceling an armed operation"
  [[ "$response" == CANCELED ]] \
    || fail "bound rename broker returned an invalid cancellation response"
  RENAME_BROKER_ARMED=0
}

quiesce_rename_broker_for_signal() {
  [[ -n "$RENAME_BROKER_PID" ]] || return 0
  if [[ "$RENAME_BROKER_ARMED" == 1 ]]; then
    cancel_armed_rename_broker
  elif [[ "$RENAME_BROKER_BUSY" == 1 ]]; then
    kill -TERM "$RENAME_BROKER_PID" 2>/dev/null || true
    wait "$RENAME_BROKER_PID" 2>/dev/null || true
    clear_rename_broker
    return 0
  fi
  stop_rename_broker
}

broker_rename() {
  local mode=$1
  local source=$2
  local destination=$3
  local expected_source=$4
  local expected_destination=$5
  local expected_source_parent=$6
  local expected_destination_parent=$7
  local audit=$8
  [[ -n "$RENAME_BROKER_PID" ]] || ensure_rename_broker
  RENAME_BROKER_BUSY=1
  printf '%s\0%s\0%s\0%s\0%s\0%s\0%s\0' \
    "$mode" "$source" "$destination" "$expected_source" \
    "$expected_destination" "$expected_source_parent" \
    "$expected_destination_parent" >&8
  local response result
  IFS= read -r response <&9 \
    || fail "bound rename broker exited before arming $audit"
  if [[ "$response" == RESULT:* ]]; then
    result=${response#RESULT:}
    [[ "$result" =~ ^[0-9]+$ ]] \
      || fail "bound rename broker returned an invalid result for $audit"
    RENAME_BROKER_BUSY=0
    return "$result"
  fi
  [[ "$response" == ARMED ]] \
    || fail "bound rename broker returned an invalid arm response for $audit"
  RENAME_BROKER_BUSY=0 RENAME_BROKER_ARMED=1
  fixture_interrupt "before-$audit-source-parent"
  fixture_interrupt "before-$audit-destination-parent"
  fixture_interrupt "before-$audit"
  if ! rename_helper_is_bound "$RENAME_BROKER_HELPER" \
    "$RENAME_BROKER_HELPER_IDENTITY" "$RENAME_BROKER_HELPER_SHA256"; then
    cancel_armed_rename_broker
    stop_rename_broker
    return 4
  fi
  RENAME_BROKER_ARMED=0 RENAME_BROKER_BUSY=1
  printf 'GO\0' >&8
  IFS= read -r response <&9 \
    || fail "bound rename broker exited while executing $audit"
  RENAME_BROKER_BUSY=0
  [[ "$response" == RESULT:* ]] \
    || fail "bound rename broker returned an invalid result for $audit"
  result=${response#RESULT:}
  [[ "$result" =~ ^[0-9]+$ ]] \
    || fail "bound rename broker returned a malformed result for $audit"
  return "$result"
}

known_finalization_state() {
  case "$1" in
    FINAL_PREPARED|SOURCE_MOVE_PENDING|SOURCE_BACKED_UP|FINAL_MOVE_PENDING|\
    FINAL_PUBLISHED_UNVERIFIED|ZW3RK_SOURCE_FINALIZED|\
    ROLLBACK_FINAL_MOVE_PENDING|ROLLBACK_SOURCE_RESTORE_PENDING|\
    ROLLBACK_STAGE_RESTORE_PENDING|RECOVERY_SOURCE_MOVE_PENDING|\
    RECOVERY_FINAL_MOVE_PENDING|RECOVERY_FAILED_FINAL_MOVE_PENDING) return 0 ;;
    *) return 1 ;;
  esac
}

emit_state() {
  local state=$1
  local plan=$2
  known_finalization_state "$state" \
    || fail "unknown finalization state: $state"
  printf 'format=bean-zw3rk-source-finalization-state-v1\n'
  printf 'state=%s\n' "$state"
  printf 'plan_sha256=%s\n' "$(sha256_file "$plan")"
  printf 'authority=%s\n' "$ARG_AUTHORITY"
  printf 'authority_identity=%s\n' "$(property "$plan" authority_identity)"
  printf 'authority_sha256=%s\n' "$(property "$plan" authority_sha256)"
  printf 'source_inode=%s\n' "$(property "$plan" source_inode)"
  printf 'source_config_sha256=%s\n' "$(property "$plan" source_config_sha256)"
  printf 'source_refs_sha256=%s\n' "$(property "$plan" source_refs_sha256)"
  printf 'source_hooks_sha256=%s\n' "$(property "$plan" source_hooks_sha256)"
  printf 'final_tree_fingerprint=%s\n' \
    "$(property "$plan" final_tree_fingerprint)"
  printf 'cut_commit_epoch=%s\n' "$(property "$plan" cut_commit_epoch)"
  printf 'cut_commit_timezone=%s\n' "$(property "$plan" cut_commit_timezone)"
  printf 'git_tool_path=%s\n' "$(property "$plan" git_tool_path)"
  printf 'git_tool_mode=%s\n' "$(property "$plan" git_tool_mode)"
  printf 'git_tool_identity=%s\n' "$(property "$plan" git_tool_identity)"
  printf 'git_tool_sha256=%s\n' "$(property "$plan" git_tool_sha256)"
  printf 'git_tool_version=%s\n' "$(property "$plan" git_tool_version)"
  printf 'make_tool_path=%s\n' "$(property "$plan" make_tool_path)"
  printf 'make_tool_mode=%s\n' "$(property "$plan" make_tool_mode)"
  printf 'make_tool_identity=%s\n' "$(property "$plan" make_tool_identity)"
  printf 'make_tool_sha256=%s\n' "$(property "$plan" make_tool_sha256)"
  printf 'make_tool_version=%s\n' "$(property "$plan" make_tool_version)"
  printf 'cc_tool_path=%s\n' "$(property "$plan" cc_tool_path)"
  printf 'cc_tool_mode=%s\n' "$(property "$plan" cc_tool_mode)"
  printf 'cc_tool_identity=%s\n' "$(property "$plan" cc_tool_identity)"
  printf 'cc_tool_sha256=%s\n' "$(property "$plan" cc_tool_sha256)"
  printf 'cc_tool_version=%s\n' "$(property "$plan" cc_tool_version)"
  printf 'gradle_tool_path=%s\n' "$(property "$plan" gradle_tool_path)"
  printf 'gradle_tool_mode=%s\n' "$(property "$plan" gradle_tool_mode)"
  printf 'gradle_tool_identity=%s\n' "$(property "$plan" gradle_tool_identity)"
  printf 'gradle_tool_sha256=%s\n' "$(property "$plan" gradle_tool_sha256)"
  printf 'gradle_runtime_root=%s\n' "$(property "$plan" gradle_runtime_root)"
  printf 'gradle_runtime_identity=%s\n' \
    "$(property "$plan" gradle_runtime_identity)"
  printf 'gradle_runtime_fingerprint=%s\n' \
    "$(property "$plan" gradle_runtime_fingerprint)"
  printf 'java_home=%s\n' "$(property "$plan" java_home)"
  printf 'java_home_identity=%s\n' "$(property "$plan" java_home_identity)"
  printf 'java_home_fingerprint=%s\n' \
    "$(property "$plan" java_home_fingerprint)"
  printf 'java_tool_path=%s\n' "$(property "$plan" java_tool_path)"
  printf 'java_tool_mode=%s\n' "$(property "$plan" java_tool_mode)"
  printf 'java_tool_identity=%s\n' "$(property "$plan" java_tool_identity)"
  printf 'java_tool_sha256=%s\n' "$(property "$plan" java_tool_sha256)"
  printf 'runner_plan_identity=%s\n' "$(property "$plan" runner_plan_identity)"
  printf 'runner_plan_sha256=%s\n' "$(property "$plan" runner_plan_sha256)"
  printf 'runner_state_identity=%s\n' "$(property "$plan" runner_state_identity)"
  printf 'runner_state_sha256=%s\n' "$(property "$plan" runner_state_sha256)"
  printf 'downstream_validation_identity=%s\n' \
    "$(property "$plan" downstream_validation_identity)"
  printf 'downstream_validation_sha256=%s\n' \
    "$(property "$plan" downstream_validation_sha256)"
  printf 'downstream_validation_digest_identity=%s\n' \
    "$(property "$plan" downstream_validation_digest_identity)"
  printf 'downstream_validation_digest_sha256=%s\n' \
    "$(property "$plan" downstream_validation_digest_sha256)"
  printf 'artifact_tuple_identity=%s\n' \
    "$(property "$plan" artifact_tuple_identity)"
  printf 'artifact_tuple_sha256=%s\n' \
    "$(property "$plan" artifact_tuple_sha256)"
}

state_sha256() {
  emit_state "$1" "$2" | sha256_stream
}

write_state() {
  local state=$1
  local state_path="$FINALIZATION_ROOT/state.properties"
  local destination_identity=absent
  local destination_sha=
  if [[ -e "$state_path" || -L "$state_path" ]]; then
    [[ -f "$state_path" && ! -L "$state_path" ]] \
      || fail "existing finalization state must be a regular no-follow file"
    destination_identity=$(path_identity "$state_path")
  fi
  if [[ -n "$STATE_FILE_IDENTITY" ]]; then
    if [[ "$destination_identity" != "$STATE_FILE_IDENTITY" \
      || -z "$STATE_FILE_SHA256" ]] \
      || ! bound_single_link_file "$state_path" "$STATE_FILE_IDENTITY" 0600 \
      || [[ $(sha256_file "$state_path") != "$STATE_FILE_SHA256" ]]; then
      STATE_WRITE_COMPROMISED=1
      fail "finalization state destination identity or bytes changed"
    fi
    destination_sha=$STATE_FILE_SHA256
  elif [[ "$destination_identity" != absent ]]; then
    STATE_WRITE_COMPROMISED=1
    fail "initial finalization state destination must be absent"
  fi
  fixture_interrupt before-state-write
  local state_parent_identity
  state_parent_identity=$(path_identity "$FINALIZATION_ROOT")
  local temporary_record
  local plan="$FINALIZATION_ROOT/plan.properties"
  temporary_record=$(
    (
      umask 077
      emit_state "$state" "$plan"
    ) | write_exclusive_temporary_file "$FINALIZATION_ROOT" \
      "$state_parent_identity" '.state.properties.tmp.XXXXXXXX' 0600 \
      "finalization state temporary"
  )
  local temporary remainder temporary_identity temporary_sha
  temporary=${temporary_record%%$'\t'*}
  remainder=${temporary_record#*$'\t'}
  temporary_identity=${remainder%%$'\t'*}
  temporary_sha=${remainder#*$'\t'}
  [[ "$temporary_sha" =~ ^[0-9a-f]{64}$ ]] \
    || fail "finalization state temporary lacks its exact byte digest"
  assert_bound_single_link_file "$temporary" "$temporary_identity" 0600 \
    "finalization state temporary"
  [[ $(sha256_file "$temporary") == "$temporary_sha" \
    && "$temporary_sha" == "$(state_sha256 "$state" "$plan")" ]] \
    || fail "finalization state temporary bytes changed after descriptor write"
  if [[ "$ARG_FIXTURE_MODE" == 1 \
    && -n "${BEAN_ZW3RK_FINALIZER_TEST_FSYNC_LOG:-}" ]]; then
    printf 'state:%s\n' "$state" >>"$BEAN_ZW3RK_FINALIZER_TEST_FSYNC_LOG"
  fi
  sync_path "$temporary" state.properties
  if [[ "$destination_identity" == absent ]]; then
    if ! broker_rename --no-replace-file "$temporary" "$state_path" \
      "$temporary_identity" - "$state_parent_identity" \
      "$state_parent_identity" state-publish; then
      STATE_WRITE_COMPROMISED=1
      fail "could not publish initial finalization state without replacement"
    fi
  else
    if ! broker_rename --exchange-file "$temporary" "$state_path" \
      "$temporary_identity" "$destination_identity" "$state_parent_identity" \
      "$state_parent_identity" state-publish; then
      STATE_WRITE_COMPROMISED=1
      fail "could not exchange the exact finalization state"
    fi
  fi
  if ! bound_single_link_file "$state_path" "$temporary_identity" 0600; then
    STATE_WRITE_COMPROMISED=1
    fail "finalization state replacement changed identity, link count, or mode"
  fi
  if [[ $(sha256_file "$state_path") != "$temporary_sha" ]]; then
    if [[ "$destination_identity" != absent \
      && -n "$destination_sha" ]] \
      && bound_single_link_file "$temporary" "$destination_identity" 0600 \
      && [[ $(sha256_file "$temporary") == "$destination_sha" ]] \
      && broker_rename --exchange-file "$state_path" "$temporary" \
        "$temporary_identity" "$destination_identity" "$state_parent_identity" \
        "$state_parent_identity" state-content-restore \
      && bound_single_link_file "$state_path" "$destination_identity" 0600 \
      && [[ $(sha256_file "$state_path") == "$destination_sha" ]]; then
      STATE_FILE_IDENTITY=$destination_identity
      STATE_FILE_SHA256=$destination_sha
      fail "changed finalization state bytes were retained and the prior state restored"
    fi
    STATE_WRITE_COMPROMISED=1
    fail "published finalization state bytes changed"
  fi
  STATE_FILE_IDENTITY=$temporary_identity
  STATE_FILE_SHA256=$temporary_sha
  if [[ "$destination_identity" != absent ]]; then
    if ! bound_single_link_file "$temporary" "$destination_identity" 0600 \
      || [[ $(sha256_file "$temporary") != "$destination_sha" ]]; then
      fail "previous finalization state bytes changed during exchange"
    fi
  fi
  sync_path "$FINALIZATION_ROOT" finalization
}

assert_bound_archive_file() {
  local path=$1
  local identity_property=$2
  local sha_property=$3
  local identity_message=$4
  local bytes_message=$5
  local plan="$FINALIZATION_ROOT/plan.properties"
  [[ -f "$path" && ! -L "$path" ]] \
    || fail "$identity_message"
  [[ $(path_identity "$path") == "$(property "$plan" "$identity_property")" ]] \
    || fail "$identity_message"
  [[ $(sha256_file "$path") == "$(property "$plan" "$sha_property")" ]] \
    || fail "$bytes_message"
}

assert_finalization_plan() {
  FINALIZATION_ROOT="$ARG_ARCHIVE/finalization"
  local plan="$FINALIZATION_ROOT/plan.properties"
  local state="$FINALIZATION_ROOT/state.properties"
  [[ -f "$plan" && ! -L "$plan" && -f "$state" && ! -L "$state" ]] \
    || fail "finalization plan/state is absent"
  STATE_FILE_IDENTITY=$(path_identity "$state")
  STATE_FILE_SHA256=
  STATE_WRITE_COMPROMISED=0
  [[ $(property "$plan" format) == bean-zw3rk-source-finalization-plan-v1 \
    && $(property "$plan" cut_sha) == "$ARG_CUT_SHA" \
    && $(property "$plan" source_repository) == "$ARG_SOURCE" \
    && $(property "$plan" coordinator_archive) == "$ARG_ARCHIVE" \
    && $(property "$plan" rehearsal_repository) == "$ARG_REHEARSAL" \
    && $(property "$plan" final_stage_repository) == "$ARG_FINAL_STAGE" \
    && $(property "$plan" backup_repository) == "$ARG_BACKUP" \
    && $(property "$plan" failed_final_repository) == "$ARG_FAILED_FINAL" \
    && $(property "$plan" expected_final_tree) == \
      "$(property "$ARG_AUTHORITY" expected_final_tree)" \
    && $(property "$plan" expected_final_commit) == \
      "$(property "$ARG_AUTHORITY" expected_final_commit)" \
    && $(property "$plan" final_tree_fingerprint) =~ ^[0-9a-f]{64}$ \
    && $(property "$plan" cut_commit_epoch) =~ ^[0-9]+$ \
    && $(property "$plan" cut_commit_timezone) =~ ^[+-][0-9]{4}$ \
    && $(property "$plan" git_tool_path) == "$ARG_GIT_TOOL" \
    && $(property "$plan" git_tool_mode) == "$ARG_GIT_TOOL_MODE" \
    && $(property "$plan" git_tool_identity) == "$ARG_GIT_TOOL_IDENTITY" \
    && $(property "$plan" git_tool_sha256) == "$ARG_GIT_TOOL_SHA256" \
    && $(property "$plan" git_tool_version) == "$ARG_GIT_TOOL_VERSION" \
    && $(property "$plan" make_tool_path) == "$ARG_MAKE_TOOL" \
    && $(property "$plan" make_tool_mode) == "$ARG_MAKE_TOOL_MODE" \
    && $(property "$plan" make_tool_identity) == "$ARG_MAKE_TOOL_IDENTITY" \
    && $(property "$plan" make_tool_sha256) == "$ARG_MAKE_TOOL_SHA256" \
    && $(property "$plan" make_tool_version) == "$ARG_MAKE_TOOL_VERSION" \
    && $(property "$plan" cc_tool_path) == "$ARG_CC_TOOL" \
    && $(property "$plan" cc_tool_mode) == "$ARG_CC_TOOL_MODE" \
    && $(property "$plan" cc_tool_identity) == "$ARG_CC_TOOL_IDENTITY" \
    && $(property "$plan" cc_tool_sha256) == "$ARG_CC_TOOL_SHA256" \
    && $(property "$plan" cc_tool_version) == "$ARG_CC_TOOL_VERSION" \
    && $(property "$plan" gradle_tool_path) == "$ARG_GRADLE_TOOL" \
    && $(property "$plan" gradle_tool_mode) == "$ARG_GRADLE_TOOL_MODE" \
    && $(property "$plan" gradle_tool_identity) == "$ARG_GRADLE_TOOL_IDENTITY" \
    && $(property "$plan" gradle_tool_sha256) == "$ARG_GRADLE_TOOL_SHA256" \
    && $(property "$plan" gradle_runtime_root) == "$ARG_GRADLE_RUNTIME_ROOT" \
    && $(property "$plan" gradle_runtime_identity) == \
      "$ARG_GRADLE_RUNTIME_IDENTITY" \
    && $(property "$plan" gradle_runtime_fingerprint) == \
      "$ARG_GRADLE_RUNTIME_FINGERPRINT" \
    && $(property "$plan" java_home) == "$ARG_JAVA_HOME" \
    && $(property "$plan" java_home_identity) == "$ARG_JAVA_HOME_IDENTITY" \
    && $(property "$plan" java_home_fingerprint) == \
      "$ARG_JAVA_HOME_FINGERPRINT" \
    && $(property "$plan" java_tool_path) == "$ARG_JAVA_TOOL" \
    && $(property "$plan" java_tool_mode) == "$ARG_JAVA_TOOL_MODE" \
    && $(property "$plan" java_tool_identity) == "$ARG_JAVA_TOOL_IDENTITY" \
    && $(property "$plan" java_tool_sha256) == "$ARG_JAVA_TOOL_SHA256" ]] \
    || fail "finalization plan differs from explicit authority"
  validate_runtime_tools
  local accepted_state accepted_state_sha
  accepted_state=$(property "$state" state)
  known_finalization_state "$accepted_state" \
    || fail "finalization state value is not recognized"
  accepted_state_sha=$(state_sha256 "$accepted_state" "$plan")
  assert_bound_single_link_file "$state" "$STATE_FILE_IDENTITY" 0600 \
    "finalization state"
  [[ $(sha256_file "$state") == "$accepted_state_sha" ]] \
    || fail "finalization state bytes differ from the exact state schema"
  STATE_FILE_SHA256=$accepted_state_sha
  [[ $(property "$state" plan_sha256) == "$(sha256_file "$plan")" ]] \
    || fail "finalization plan/state integrity mismatch"
  [[ $(property "$plan" authority_identity) == "$(path_identity "$ARG_AUTHORITY")" ]] \
    || fail "authority identity changed after prepare"
  [[ $(property "$plan" authority_sha256) == "$(sha256_file "$ARG_AUTHORITY")" ]] \
    || fail "authority bytes changed after prepare"
  [[ $(property "$plan" archive_inode) == "$(path_identity "$ARG_ARCHIVE")" ]] \
    || fail "coordinator archive inode changed"
  [[ $(hash_final_commit "$(property "$plan" expected_final_tree)" \
      "$(property "$plan" cut_commit_epoch)" \
      "$(property "$plan" cut_commit_timezone)") == \
      "$(property "$plan" expected_final_commit)" ]] \
    || fail "finalization plan CUT timestamp does not derive the accepted commit"
  assert_bound_archive_file "$ARG_ARCHIVE/plan.properties" \
    runner_plan_identity runner_plan_sha256 \
    "runner plan identity changed after prepare" \
    "runner plan bytes changed after prepare"
  assert_bound_archive_file "$ARG_ARCHIVE/state.properties" \
    runner_state_identity runner_state_sha256 \
    "runner state identity changed after prepare" \
    "runner state bytes changed after prepare"
  assert_bound_archive_file \
    "$ARG_ARCHIVE/evidence/downstream-validation.properties" \
    downstream_validation_identity downstream_validation_sha256 \
    "downstream validation identity changed after prepare" \
    "downstream validation bytes changed after prepare"
  assert_bound_archive_file \
    "$ARG_ARCHIVE/evidence/downstream-validation.sha256" \
    downstream_validation_digest_identity downstream_validation_digest_sha256 \
    "downstream validation digest identity changed after prepare" \
    "downstream validation digest bytes changed after prepare"
  assert_bound_archive_file "$ARG_ARCHIVE/inputs/artifact-tuple.properties" \
    artifact_tuple_identity artifact_tuple_sha256 \
    "artifact tuple identity changed after prepare" \
    "artifact tuple bytes changed after prepare"
  [[ $(property "$plan" protected_www_inode) == \
      "$(path_identity "$ARG_PROTECTED_WWW")" \
    && $(property "$plan" protected_www_fingerprint) == \
      "$(tree_fingerprint "$ARG_PROTECTED_WWW")" ]] \
    || fail "protected www repository changed"
  [[ $(property "$plan" protected_profile_inode) == \
      "$(path_identity "$ARG_PROTECTED_PROFILE")" \
    && $(property "$plan" protected_profile_fingerprint) == \
      "$(tree_fingerprint "$ARG_PROTECTED_PROFILE")" ]] \
    || fail "protected profile tree changed"
  assert_bound_rename_helper "$FINALIZATION_ROOT/bin/rename-no-replace" \
    "$(property "$plan" rename_helper_identity)" \
    "$(property "$plan" rename_helper_sha256)"
}

assert_authority_current() {
  assert_private_authority
  local plan="$FINALIZATION_ROOT/plan.properties"
  [[ $(path_identity "$ARG_AUTHORITY") == "$(property "$plan" authority_identity)" ]] \
    || fail "authority identity changed after prepare"
  [[ $(sha256_file "$ARG_AUTHORITY") == "$(property "$plan" authority_sha256)" ]] \
    || fail "authority bytes changed after prepare"
  validate_authority
}

compile_rename_helper() {
  local source_repository=$1
  local prep_root=$2
  local prep_root_identity=$3
  local private_identity=$4
  local bin_identity=$5
  local c_source="$prep_root/private/rename-no-replace.c"
  local binary="$prep_root/bin/rename-no-replace"
  "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$source_repository" \
    cat-file blob "$ARG_CUT_SHA:scripts/architecture/rename-no-replace.c" \
    | write_exclusive_file "$prep_root/private" "$private_identity" \
      rename-no-replace.c 0600 "prepared rename-helper source" \
    || fail "CUT lacks committed rename-no-replace.c"
  local source_identity
  source_identity=$(path_identity "$c_source")
  local source_sha
  source_sha=$(sha256_file "$c_source")
  assert_bound_single_link_file "$c_source" "$source_identity" 0600 \
    "prepared rename-helper source"

  local compile_root compile_root_identity compiled compiled_identity compiled_sha
  compile_root=$(mktemp -d "$TEMP_ROOT/bean-rename-compile.XXXXXXXX")
  chmod 0700 "$compile_root"
  compile_root_identity=$(path_identity "$compile_root")
  compiled="$compile_root/rename-no-replace"
  env -u CC -u CFLAGS -u CPPFLAGS -u LDFLAGS \
    "$CC_TOOL" -std=c11 -O2 -Wall -Wextra -Werror \
      "$c_source" -o "$compiled" \
    || fail "could not compile no-replace rename helper"
  assert_bound_single_link_file "$c_source" "$source_identity" 0600 \
    "prepared rename-helper source"
  [[ $(sha256_file "$c_source") == "$source_sha" ]] \
    || fail "prepared rename-helper source bytes changed during compilation"
  chmod 0500 "$compiled"
  compiled_identity=$(path_identity "$compiled")
  assert_bound_single_link_file "$compiled" "$compiled_identity" 0500 \
    "compiled no-replace rename helper"
  compiled_sha=$(sha256_file "$compiled")
  "$compiled" >/dev/null 2>&1 || [[ $? == 2 ]] \
    || fail "compiled no-replace rename helper self-check failed"
  start_rename_broker "$compiled" "$compiled_identity" "$compiled_sha"
  broker_rename --no-replace-file "$compiled" "$binary" "$compiled_identity" - \
    "$compile_root_identity" "$bin_identity" rename-compiled-helper \
    || fail "could not exclusively publish compiled rename helper"
  RENAME_BROKER_HELPER=$binary
  assert_bound_rename_helper "$binary" "$compiled_identity" "$compiled_sha"
  assert_bound_directory "$prep_root" "$prep_root_identity" private \
    "$private_identity" 0700 "prepared private directory"
  assert_bound_directory "$prep_root" "$prep_root_identity" bin \
    "$bin_identity" 0700 "prepared helper directory"
}

prepare_finalization() {
  [[ -d "$ARG_SOURCE" && ! -L "$ARG_SOURCE" ]] \
    || fail "source repository must exist for prepare"
  [[ ! -e "$ARG_FINAL_STAGE" && ! -L "$ARG_FINAL_STAGE" \
    && ! -e "$ARG_BACKUP" && ! -L "$ARG_BACKUP" \
    && ! -e "$ARG_FAILED_FINAL" && ! -L "$ARG_FAILED_FINAL" \
    && ! -e "$ARG_ARCHIVE/finalization" \
    && ! -L "$ARG_ARCHIVE/finalization" ]] \
    || fail "final stage, backup, failed-final, and finalization namespace must be absent"
  local stale=()
  shopt -s nullglob
  stale=("$ARG_ARCHIVE"/.finalization.preparing.*)
  shopt -u nullglob
  ((${#stale[@]} == 0)) || fail "coordinator archive contains a stale finalization namespace"
  validate_source_repository "$ARG_SOURCE"
  validate_rehearsal
  validate_downstream_repository kalxas Kalxas
  validate_downstream_repository bitgongjakso Bitgongjakso
  same_device "$(dirname "$ARG_SOURCE")" "$(dirname "$ARG_BACKUP")" \
    || fail "source and backup parents are on different devices"
  same_device "$ARG_ARCHIVE" "$(dirname "$ARG_SOURCE")" \
    || fail "final stage and source parents are on different devices"

  local archive_identity prep_name prep_root
  archive_identity=$(path_identity "$ARG_ARCHIVE")
  prep_name=".finalization.preparing.$$"
  prep_root="$ARG_ARCHIVE/$prep_name"
  PREP_ROOT_INODE=$(create_exclusive_directory "$ARG_ARCHIVE" \
    "$archive_identity" "$prep_name" 0700 "preparation root")
  PREP_ROOT=$prep_root
  trap cleanup_prepare EXIT
  fixture_interrupt after-prepare-root
  local evidence_identity staged_identity failed_identity private_identity
  local bin_identity
  evidence_identity=$(create_exclusive_directory "$prep_root" \
    "$PREP_ROOT_INODE" evidence 0700 "prepared evidence directory")
  staged_identity=$(create_exclusive_directory "$prep_root" \
    "$PREP_ROOT_INODE" staged 0700 "prepared stage directory")
  failed_identity=$(create_exclusive_directory "$prep_root" \
    "$PREP_ROOT_INODE" failed 0700 "prepared failed directory")
  private_identity=$(create_exclusive_directory "$prep_root" \
    "$PREP_ROOT_INODE" private 0700 "prepared private directory")
  bin_identity=$(create_exclusive_directory "$prep_root" \
    "$PREP_ROOT_INODE" bin 0700 "prepared helper directory")
  compile_rename_helper "$ARG_SOURCE" "$prep_root" "$PREP_ROOT_INODE" \
    "$private_identity" "$bin_identity"

  local source_refs="$prep_root/evidence/source-refs.tsv"
  local source_hooks="$prep_root/evidence/source-hooks.tsv"
  local final_refs="$prep_root/evidence/final-refs.tsv"
  local final_hooks="$prep_root/evidence/final-hooks.tsv"
  local bundle="$prep_root/evidence/source-before-finalization.bundle"
  emit_ref_ledger "$ARG_SOURCE" \
    | write_exclusive_file "$prep_root/evidence" "$evidence_identity" \
      source-refs.tsv 0600 "prepared source-ref evidence"
  emit_hook_ledger "$ARG_SOURCE" "$ARG_CUT_SHA" \
    | write_exclusive_file "$prep_root/evidence" "$evidence_identity" \
      source-hooks.tsv 0600 "prepared source-hook evidence"
  local bundle_root bundle_root_identity bundle_temporary bundle_identity
  bundle_root=$(mktemp -d "$TEMP_ROOT/bean-source-bundle.XXXXXXXX")
  chmod 0700 "$bundle_root"
  bundle_root_identity=$(path_identity "$bundle_root")
  bundle_temporary="$bundle_root/source-before-finalization.bundle"
  "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$ARG_SOURCE" \
    bundle create "$bundle_temporary" --all
  chmod 0600 "$bundle_temporary"
  bundle_identity=$(path_identity "$bundle_temporary")
  assert_bound_single_link_file "$bundle_temporary" "$bundle_identity" 0600 \
    "prepared source recovery bundle"
  broker_rename --no-replace-file "$bundle_temporary" "$bundle" \
    "$bundle_identity" - "$bundle_root_identity" "$evidence_identity" \
    rename-source-bundle \
    || fail "could not exclusively publish source recovery bundle"
  "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$ARG_SOURCE" bundle verify "$bundle" \
    >/dev/null || fail "source recovery bundle failed verification"
  write_exclusive_file "$prep_root/evidence" "$evidence_identity" \
    source-config 0600 "prepared source-config evidence" \
    <"$ARG_SOURCE/.git/config"

  local stage="$prep_root/staged/zw3rk-final"
  local stage_identity
  stage_identity=$(create_exclusive_directory "$prep_root/staged" \
    "$staged_identity" zw3rk-final 0700 "prepared final repository root")
  "$GIT_TOOL" -c core.hooksPath=/dev/null clone --quiet --no-local --no-hardlinks \
    --no-checkout "$ARG_SOURCE" "$stage"
  assert_bound_directory "$prep_root/staged" "$staged_identity" zw3rk-final \
    "$stage_identity" 0700 "prepared final repository root"
  [[ ! -e "$stage/.git/objects/info/alternates" ]] \
    || fail "independent final stage retained object alternates"
  "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$stage" fetch --quiet --no-tags \
    --no-write-fetch-head "$ARG_REHEARSAL" \
    "$("$GIT_TOOL" -C "$ARG_REHEARSAL" rev-parse HEAD)"
  local tree_oid final_commit source_date source_epoch source_timezone
  tree_oid=$(property "$ARG_AUTHORITY" expected_final_tree)
  source_date=$("$GIT_TOOL" -C "$ARG_SOURCE" show -s --format=%cI "$ARG_CUT_SHA")
  source_epoch=$("$GIT_TOOL" -C "$ARG_SOURCE" show -s --format=%ct "$ARG_CUT_SHA")
  source_timezone=$("$GIT_TOOL" -C "$ARG_SOURCE" show -s --format=%ci "$ARG_CUT_SHA" \
    | awk '{print $NF}')
  final_commit=$(
    printf 'cut: finalize zw3rk retained source at %s\n' "$ARG_CUT_SHA" \
      | GIT_AUTHOR_NAME="Cardano Bean Split Coordinator" \
        GIT_AUTHOR_EMAIL="split-coordinator@example.invalid" \
        GIT_AUTHOR_DATE="$source_date" \
        GIT_COMMITTER_NAME="Cardano Bean Split Coordinator" \
        GIT_COMMITTER_EMAIL="split-coordinator@example.invalid" \
        GIT_COMMITTER_DATE="$source_date" \
        "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$stage" \
          commit-tree "$tree_oid" -p "$ARG_CUT_SHA"
  )
  [[ "$final_commit" == "$(property "$ARG_AUTHORITY" expected_final_commit)" ]] \
    || fail "derived final commit differs from authority"
  "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$stage" update-ref \
    refs/heads/master "$final_commit" "$ARG_CUT_SHA"
  "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$stage" reset --hard -q "$final_commit"
  recreate_remote_refs "$source_refs" "$stage"
  cp "$ARG_SOURCE/.git/config" "$stage/.git/config"
  chmod 0600 "$stage/.git/config"
  install_final_hooks "$stage"
  emit_ref_ledger "$stage" \
    | write_exclusive_file "$prep_root/evidence" "$evidence_identity" \
      final-refs.tsv 0600 "prepared final-ref evidence"
  emit_hook_ledger "$stage" "$ARG_CUT_SHA" \
    | write_exclusive_file "$prep_root/evidence" "$evidence_identity" \
      final-hooks.tsv 0600 "prepared final-hook evidence"
  assert_no_shared_inodes "$stage" "$ARG_SOURCE" "$ARG_REHEARSAL"
  [[ -z $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$stage" clean -ndx) ]] \
    || fail "independent final stage is not sterile"
  if [[ "$ARG_FIXTURE_MODE" == 0 ]]; then
    gitleaks git --no-banner --redact "$stage" >/dev/null
  fi
  cold_verify "$stage" zw3rk
  "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$stage" fsck --full \
    --no-dangling >/dev/null

  local expected_refs="$prep_root/evidence/expected-final-refs.tsv"
  perl -pe '
    BEGIN { $new = shift @ARGV }
    if (/^refs\/heads\/master\t/) {
      s/^refs\/heads\/master\t[0-9a-f]{40}/refs\/heads\/master\t$new/;
    }
  ' "$final_commit" "$source_refs" \
    | write_exclusive_file "$prep_root/evidence" "$evidence_identity" \
      expected-final-refs.tsv 0600 "prepared expected-final-ref evidence"
  cmp "$expected_refs" "$final_refs" >/dev/null \
    || fail "final stage did not preserve the accepted ref ledger"

  local plan="$prep_root/plan.properties"
  {
    printf 'format=bean-zw3rk-source-finalization-plan-v1\n'
    printf 'fixture_mode=%s\n' "$ARG_FIXTURE_MODE"
    printf 'cut_sha=%s\n' "$ARG_CUT_SHA"
    printf 'cut_commit_epoch=%s\n' "$source_epoch"
    printf 'cut_commit_timezone=%s\n' "$source_timezone"
    printf 'source_repository=%s\n' "$ARG_SOURCE"
    printf 'source_inode=%s\n' "$(path_identity "$ARG_SOURCE")"
    printf 'source_config_sha256=%s\n' "$(sha256_file "$ARG_SOURCE/.git/config")"
    printf 'source_refs_sha256=%s\n' "$(sha256_file "$source_refs")"
    printf 'source_hooks_sha256=%s\n' "$(sha256_file "$source_hooks")"
    printf 'source_tree_fingerprint=%s\n' "$(tree_fingerprint "$ARG_SOURCE" 1)"
    printf 'coordinator_archive=%s\n' "$ARG_ARCHIVE"
    printf 'archive_inode=%s\n' "$(path_identity "$ARG_ARCHIVE")"
    printf 'runner_plan_identity=%s\n' \
      "$(path_identity "$ARG_ARCHIVE/plan.properties")"
    printf 'runner_plan_sha256=%s\n' \
      "$(sha256_file "$ARG_ARCHIVE/plan.properties")"
    printf 'runner_state_identity=%s\n' \
      "$(path_identity "$ARG_ARCHIVE/state.properties")"
    printf 'runner_state_sha256=%s\n' \
      "$(sha256_file "$ARG_ARCHIVE/state.properties")"
    printf 'downstream_validation_identity=%s\n' \
      "$(path_identity \
        "$ARG_ARCHIVE/evidence/downstream-validation.properties")"
    printf 'downstream_validation_sha256=%s\n' \
      "$(sha256_file \
        "$ARG_ARCHIVE/evidence/downstream-validation.properties")"
    printf 'downstream_validation_digest_identity=%s\n' \
      "$(path_identity \
        "$ARG_ARCHIVE/evidence/downstream-validation.sha256")"
    printf 'downstream_validation_digest_sha256=%s\n' \
      "$(sha256_file "$ARG_ARCHIVE/evidence/downstream-validation.sha256")"
    printf 'artifact_tuple_identity=%s\n' \
      "$(path_identity "$ARG_ARCHIVE/inputs/artifact-tuple.properties")"
    printf 'artifact_tuple_sha256=%s\n' \
      "$(sha256_file "$ARG_ARCHIVE/inputs/artifact-tuple.properties")"
    printf 'rehearsal_repository=%s\n' "$ARG_REHEARSAL"
    printf 'rehearsal_inode=%s\n' "$(path_identity "$ARG_REHEARSAL")"
    printf 'rehearsal_head=%s\n' "$("$GIT_TOOL" -C "$ARG_REHEARSAL" rev-parse HEAD)"
    printf 'final_stage_repository=%s\n' "$ARG_FINAL_STAGE"
    printf 'final_stage_inode=%s\n' "$(path_identity "$stage")"
    printf 'backup_repository=%s\n' "$ARG_BACKUP"
    printf 'failed_final_repository=%s\n' "$ARG_FAILED_FINAL"
    printf 'expected_final_tree=%s\n' "$tree_oid"
    printf 'expected_final_commit=%s\n' "$final_commit"
    printf 'final_config_sha256=%s\n' "$(sha256_file "$stage/.git/config")"
    printf 'final_refs_sha256=%s\n' "$(sha256_file "$final_refs")"
    printf 'final_hooks_sha256=%s\n' "$(sha256_file "$final_hooks")"
    printf 'final_tree_fingerprint=%s\n' "$(tree_fingerprint "$stage" 1)"
    printf 'authority=%s\n' "$ARG_AUTHORITY"
    printf 'authority_identity=%s\n' "$(path_identity "$ARG_AUTHORITY")"
    printf 'authority_sha256=%s\n' "$(sha256_file "$ARG_AUTHORITY")"
    printf 'origin_url=%s\n' "$(property "$ARG_AUTHORITY" origin_url)"
    printf 'protected_www_repository=%s\n' "$ARG_PROTECTED_WWW"
    printf 'protected_www_inode=%s\n' "$(path_identity "$ARG_PROTECTED_WWW")"
    printf 'protected_www_fingerprint=%s\n' "$(tree_fingerprint "$ARG_PROTECTED_WWW")"
    printf 'protected_profile_tree=%s\n' "$ARG_PROTECTED_PROFILE"
    printf 'protected_profile_inode=%s\n' "$(path_identity "$ARG_PROTECTED_PROFILE")"
    printf 'protected_profile_fingerprint=%s\n' \
      "$(tree_fingerprint "$ARG_PROTECTED_PROFILE")"
    printf 'source_bundle_sha256=%s\n' "$(sha256_file "$bundle")"
    printf 'rename_helper_identity=%s\n' \
      "$(path_identity "$prep_root/bin/rename-no-replace")"
    printf 'rename_helper_sha256=%s\n' \
      "$(sha256_file "$prep_root/bin/rename-no-replace")"
    printf 'git_tool_path=%s\n' "$ARG_GIT_TOOL"
    printf 'git_tool_mode=%s\n' "$ARG_GIT_TOOL_MODE"
    printf 'git_tool_identity=%s\n' "$ARG_GIT_TOOL_IDENTITY"
    printf 'git_tool_sha256=%s\n' "$ARG_GIT_TOOL_SHA256"
    printf 'git_tool_version=%s\n' "$ARG_GIT_TOOL_VERSION"
    printf 'make_tool_path=%s\n' "$ARG_MAKE_TOOL"
    printf 'make_tool_mode=%s\n' "$ARG_MAKE_TOOL_MODE"
    printf 'make_tool_identity=%s\n' "$ARG_MAKE_TOOL_IDENTITY"
    printf 'make_tool_sha256=%s\n' "$ARG_MAKE_TOOL_SHA256"
    printf 'make_tool_version=%s\n' "$ARG_MAKE_TOOL_VERSION"
    printf 'cc_tool_path=%s\n' "$ARG_CC_TOOL"
    printf 'cc_tool_mode=%s\n' "$ARG_CC_TOOL_MODE"
    printf 'cc_tool_identity=%s\n' "$ARG_CC_TOOL_IDENTITY"
    printf 'cc_tool_sha256=%s\n' "$ARG_CC_TOOL_SHA256"
    printf 'cc_tool_version=%s\n' "$ARG_CC_TOOL_VERSION"
    printf 'gradle_tool_path=%s\n' "$ARG_GRADLE_TOOL"
    printf 'gradle_tool_mode=%s\n' "$ARG_GRADLE_TOOL_MODE"
    printf 'gradle_tool_identity=%s\n' "$ARG_GRADLE_TOOL_IDENTITY"
    printf 'gradle_tool_sha256=%s\n' "$ARG_GRADLE_TOOL_SHA256"
    printf 'gradle_runtime_root=%s\n' "$ARG_GRADLE_RUNTIME_ROOT"
    printf 'gradle_runtime_identity=%s\n' "$ARG_GRADLE_RUNTIME_IDENTITY"
    printf 'gradle_runtime_fingerprint=%s\n' \
      "$ARG_GRADLE_RUNTIME_FINGERPRINT"
    printf 'java_home=%s\n' "$ARG_JAVA_HOME"
    printf 'java_home_identity=%s\n' "$ARG_JAVA_HOME_IDENTITY"
    printf 'java_home_fingerprint=%s\n' "$ARG_JAVA_HOME_FINGERPRINT"
    printf 'java_tool_path=%s\n' "$ARG_JAVA_TOOL"
    printf 'java_tool_mode=%s\n' "$ARG_JAVA_TOOL_MODE"
    printf 'java_tool_identity=%s\n' "$ARG_JAVA_TOOL_IDENTITY"
    printf 'java_tool_sha256=%s\n' "$ARG_JAVA_TOOL_SHA256"
  } | write_exclusive_file "$prep_root" "$PREP_ROOT_INODE" \
    plan.properties 0600 "prepared finalization plan"
  assert_bound_directory "$prep_root" "$PREP_ROOT_INODE" evidence \
    "$evidence_identity" 0700 "prepared evidence directory"
  assert_bound_directory "$prep_root" "$PREP_ROOT_INODE" staged \
    "$staged_identity" 0700 "prepared stage directory"
  assert_bound_directory "$prep_root" "$PREP_ROOT_INODE" failed \
    "$failed_identity" 0700 "prepared failed directory"
  assert_bound_directory "$prep_root" "$PREP_ROOT_INODE" private \
    "$private_identity" 0700 "prepared private directory"
  assert_bound_directory "$prep_root" "$PREP_ROOT_INODE" bin \
    "$bin_identity" 0700 "prepared helper directory"
  validate_runtime_tools
  FINALIZATION_ROOT=$prep_root
  write_state FINAL_PREPARED
  assert_regular_no_follow_tree "$prep_root" "prepared finalization namespace"
  sync_tree "$prep_root"
  broker_rename --no-replace-directory "$prep_root" \
    "$ARG_ARCHIVE/finalization" "$PREP_ROOT_INODE" - \
    "$archive_identity" "$archive_identity" rename-finalization-namespace \
    || fail "failed to publish prepared finalization namespace without replacement"
  RENAME_BROKER_HELPER="$ARG_ARCHIVE/finalization/bin/rename-no-replace"
  assert_bound_rename_helper "$RENAME_BROKER_HELPER" \
    "$RENAME_BROKER_HELPER_IDENTITY" "$RENAME_BROKER_HELPER_SHA256"
  stop_rename_broker
  sync_path "$ARG_ARCHIVE" coordinator-archive
  PREP_ROOT=
  PREP_ROOT_INODE=
  trap - EXIT
  FINALIZATION_ROOT="$ARG_ARCHIVE/finalization"
  assert_finalization_plan
  printf 'PASS prepared recoverable zw3rk source finalization\n'
  printf 'NEXT publish with the same exact authority arguments\n'
}

kind_at() {
  local path=$1
  if [[ ! -e "$path" && ! -L "$path" ]]; then
    printf 'absent\n'
    return
  fi
  if [[ -d "$path/.git" && ! -L "$path/.git" \
    && $(path_identity "$path" 2>/dev/null) == \
      "$(property "$FINALIZATION_ROOT/plan.properties" source_inode)" \
    && $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$path" rev-parse HEAD 2>/dev/null) == \
      "$ARG_CUT_SHA" ]]; then
    printf 'original\n'
    return
  fi
  if [[ -d "$path/.git" && ! -L "$path/.git" \
    && $(path_identity "$path" 2>/dev/null) == \
      "$(property "$FINALIZATION_ROOT/plan.properties" final_stage_inode)" \
    && $("$GIT_TOOL" -c core.hooksPath=/dev/null -C "$path" rev-parse HEAD 2>/dev/null) == \
      "$(property "$ARG_AUTHORITY" expected_final_commit)" ]]; then
    printf 'final\n'
    return
  fi
  printf 'unexpected\n'
}

prevalidate_recovery_objects() {
  local kinds=("$1" "$2" "$3" "$4")
  local paths=("$ARG_SOURCE" "$ARG_BACKUP" "$ARG_FINAL_STAGE" "$ARG_FAILED_FINAL")
  local index path kind
  for index in 0 1 2 3; do
    path=${paths[$index]}
    kind=${kinds[$index]}
    case "$kind" in
      original) validate_original_against_plan "$path" ;;
      final)
        validate_final_repository "$path" \
          "$(property "$FINALIZATION_ROOT/plan.properties" final_stage_inode)"
        ;;
    esac
  done
}

rename_exact() {
  local from=$1
  local to=$2
  local audit=$3
  local expected_identity=$4
  [[ ! -e "$to" && ! -L "$to" ]] \
    || fail "rename destination appeared unexpectedly; preserved in place: $to"
  local source_parent_identity destination_parent_identity
  source_parent_identity=$(path_identity "$(dirname "$from")")
  destination_parent_identity=$(path_identity "$(dirname "$to")")
  broker_rename --no-replace-directory "$from" "$to" "$expected_identity" - \
    "$source_parent_identity" "$destination_parent_identity" "rename-$audit" \
    || fail "exact-source no-replace rename failed; paths preserved: $from / $to"
  if [[ "$ARG_FIXTURE_MODE" == 1 \
    && -n "${BEAN_ZW3RK_FINALIZER_TEST_FSYNC_LOG:-}" ]]; then
    printf 'rename:%s\n' "$audit" >>"$BEAN_ZW3RK_FINALIZER_TEST_FSYNC_LOG"
  fi
}

fixture_interrupt() {
  local point=$1
  [[ "$ARG_FIXTURE_MODE" == 1 ]] || return 0
  if [[ "${BEAN_ZW3RK_FINALIZER_TEST_BARRIER:-}" == "$point" ]]; then
    local ready=${BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY:-}
    local release=${BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE:-}
    [[ -n "$ready" ]] || fail "fixture barrier lacks ready path"
    path_contains "$ARG_FIXTURE_ROOT" "$ready" \
      || fail "fixture barrier ready path escapes sandbox"
    printf 'ready\n' >"$ready"
    sync_path "$ready" barrier-ready
    while :; do
      if [[ -n "$release" && -e "$release" ]]; then
        break
      fi
      sleep 0.05
    done
  fi
  if [[ "${BEAN_ZW3RK_FINALIZER_TEST_FAILPOINT:-}" == "$point" ]]; then
    fail "fixture failpoint $point"
  fi
}

recover_layout() {
  local action=$1
  local journal=${2:-1}
  local source_kind backup_kind stage_kind failed_kind
  source_kind=$(kind_at "$ARG_SOURCE")
  backup_kind=$(kind_at "$ARG_BACKUP")
  stage_kind=$(kind_at "$ARG_FINAL_STAGE")
  failed_kind=$(kind_at "$ARG_FAILED_FINAL")
  if [[ "$source_kind" == unexpected ]]; then
    printf '%s\n' 'zw3rk source finalizer: unexpected source path; preserved in place' >&2
    return 1
  fi
  [[ "$backup_kind" != unexpected ]] \
    || { printf '%s\n' 'zw3rk source finalizer: unexpected backup path; preserved in place' >&2; return 1; }
  [[ "$stage_kind" != unexpected ]] \
    || { printf '%s\n' 'zw3rk source finalizer: unexpected final stage; preserved in place' >&2; return 1; }
  [[ "$failed_kind" != unexpected ]] \
    || { printf '%s\n' 'zw3rk source finalizer: unexpected failed-final path; preserved in place' >&2; return 1; }

  local original_count=0 final_count=0 kind
  for kind in "$source_kind" "$backup_kind" "$stage_kind" "$failed_kind"; do
    [[ "$kind" == original ]] && original_count=$((original_count + 1))
    [[ "$kind" == final ]] && final_count=$((final_count + 1))
  done
  [[ "$original_count" == 1 && "$final_count" == 1 ]] \
    || { printf '%s\n' 'zw3rk source finalizer: recovery object placement is ambiguous' >&2; return 1; }
  prevalidate_recovery_objects \
    "$source_kind" "$backup_kind" "$stage_kind" "$failed_kind"

  if [[ "$action" == rollback ]]; then
    if [[ "$source_kind" == final ]]; then
      [[ "$failed_kind" == absent ]] || return 1
      [[ "$journal" == 0 ]] || write_state ROLLBACK_FINAL_MOVE_PENDING
      rename_exact "$ARG_SOURCE" "$ARG_FAILED_FINAL" final-to-failed \
        "$(property "$FINALIZATION_ROOT/plan.properties" final_stage_inode)"
      sync_path "$(dirname "$ARG_SOURCE")" source-parent
      sync_path "$(dirname "$ARG_FAILED_FINAL")" failed-parent
      source_kind=absent
      failed_kind=final
    fi
    if [[ "$backup_kind" == original ]]; then
      [[ "$source_kind" == absent ]] || return 1
      [[ "$journal" == 0 ]] || write_state ROLLBACK_SOURCE_RESTORE_PENDING
      rename_exact "$ARG_BACKUP" "$ARG_SOURCE" backup-to-source \
        "$(property "$FINALIZATION_ROOT/plan.properties" source_inode)"
      sync_path "$(dirname "$ARG_BACKUP")" backup-parent
      sync_path "$(dirname "$ARG_SOURCE")" source-parent
      source_kind=original
      backup_kind=absent
    fi
    if [[ "$failed_kind" == final ]]; then
      [[ "$stage_kind" == absent ]] || return 1
      [[ "$journal" == 0 ]] || write_state ROLLBACK_STAGE_RESTORE_PENDING
      rename_exact "$ARG_FAILED_FINAL" "$ARG_FINAL_STAGE" failed-to-stage \
        "$(property "$FINALIZATION_ROOT/plan.properties" final_stage_inode)"
      sync_path "$(dirname "$ARG_FAILED_FINAL")" failed-parent
      sync_path "$(dirname "$ARG_FINAL_STAGE")" stage-parent
      failed_kind=absent
      stage_kind=final
    fi
    [[ "$source_kind" == original && "$backup_kind" == absent \
      && "$stage_kind" == final && "$failed_kind" == absent ]] || return 1
    validate_original_against_plan "$ARG_SOURCE"
    validate_final_repository "$ARG_FINAL_STAGE" \
      "$(property "$FINALIZATION_ROOT/plan.properties" final_stage_inode)"
    [[ "$journal" == 0 ]] || write_state FINAL_PREPARED
    return 0
  fi

  if [[ "$source_kind" == original ]]; then
    [[ "$backup_kind" == absent ]] || return 1
    [[ "$journal" == 0 ]] || write_state RECOVERY_SOURCE_MOVE_PENDING
    rename_exact "$ARG_SOURCE" "$ARG_BACKUP" source-to-backup \
      "$(property "$FINALIZATION_ROOT/plan.properties" source_inode)"
    sync_path "$(dirname "$ARG_SOURCE")" source-parent
    sync_path "$(dirname "$ARG_BACKUP")" backup-parent
    source_kind=absent
    backup_kind=original
  fi
  if [[ "$stage_kind" == final ]]; then
    [[ "$source_kind" == absent ]] || return 1
    [[ "$journal" == 0 ]] || write_state RECOVERY_FINAL_MOVE_PENDING
    rename_exact "$ARG_FINAL_STAGE" "$ARG_SOURCE" stage-to-source \
      "$(property "$FINALIZATION_ROOT/plan.properties" final_stage_inode)"
    sync_path "$(dirname "$ARG_FINAL_STAGE")" stage-parent
    sync_path "$(dirname "$ARG_SOURCE")" source-parent
    source_kind=final
    stage_kind=absent
  elif [[ "$failed_kind" == final ]]; then
    [[ "$source_kind" == absent ]] || return 1
    [[ "$journal" == 0 ]] || write_state RECOVERY_FAILED_FINAL_MOVE_PENDING
    rename_exact "$ARG_FAILED_FINAL" "$ARG_SOURCE" failed-to-source \
      "$(property "$FINALIZATION_ROOT/plan.properties" final_stage_inode)"
    sync_path "$(dirname "$ARG_FAILED_FINAL")" failed-parent
    sync_path "$(dirname "$ARG_SOURCE")" source-parent
    source_kind=final
    failed_kind=absent
  fi
  [[ "$source_kind" == final && "$backup_kind" == original \
    && "$stage_kind" == absent && "$failed_kind" == absent ]] || return 1
  validate_final_repository "$ARG_SOURCE" \
    "$(property "$FINALIZATION_ROOT/plan.properties" final_stage_inode)"
  validate_original_against_plan "$ARG_BACKUP"
  cold_verify "$ARG_SOURCE" zw3rk
  [[ "$journal" == 0 ]] || write_state ZW3RK_SOURCE_FINALIZED
}

restore_original_source_if_possible() {
  [[ $(kind_at "$ARG_SOURCE") == absent \
    && $(kind_at "$ARG_BACKUP") == original ]] || return 1
  validate_original_against_plan "$ARG_BACKUP"
  local expected
  expected=$(property "$FINALIZATION_ROOT/plan.properties" source_inode)
  rename_exact "$ARG_BACKUP" "$ARG_SOURCE" emergency-backup-to-source \
    "$expected" || return 1
  sync_path "$(dirname "$ARG_BACKUP")" backup-parent
  sync_path "$(dirname "$ARG_SOURCE")" source-parent
  validate_original_against_plan "$ARG_SOURCE"
}

handle_publish_exit() {
  local status=$1
  trap - EXIT INT TERM HUP
  if [[ "$PUBLISH_ACTIVE" == 1 && "$PUBLISH_SUCCESS" == 0 ]]; then
    quiesce_rename_broker_for_signal
    local journal=1
    if [[ "$STATE_WRITE_COMPROMISED" == 1 ]]; then
      journal=0
      printf '%s\n' \
        'zw3rk source finalizer: state path changed; rolling back layout without replacing it' >&2
    fi
    if ! recover_layout rollback "$journal"; then
      printf '%s\n' \
        'zw3rk source finalizer: automatic rollback incomplete; use explicit recover' >&2
      if restore_original_source_if_possible; then
        printf '%s\n' \
          'zw3rk source finalizer: exact original source restored; final stage requires review' >&2
      fi
    fi
  fi
  stop_rename_broker
  exit "$status"
}

handle_publish_signal() {
  local status=$1
  trap - EXIT INT TERM HUP
  quiesce_rename_broker_for_signal
  local journal=1
  [[ "$STATE_WRITE_COMPROMISED" == 0 ]] || journal=0
  if ! recover_layout rollback "$journal"; then
    printf '%s\n' \
      'zw3rk source finalizer: signal rollback incomplete; use explicit recover' >&2
    if restore_original_source_if_possible; then
      printf '%s\n' \
        'zw3rk source finalizer: exact original source restored; final stage requires review' >&2
    fi
  fi
  stop_rename_broker
  exit "$status"
}

publish_finalization() {
  assert_finalization_plan
  assert_authority_current
  [[ $(property "$FINALIZATION_ROOT/state.properties" state) == FINAL_PREPARED ]] \
    || fail "publish requires FINAL_PREPARED"
  validate_original_against_plan "$ARG_SOURCE"
  validate_rehearsal
  validate_downstream_repository kalxas Kalxas
  validate_downstream_repository bitgongjakso Bitgongjakso
  validate_final_repository "$ARG_FINAL_STAGE" \
    "$(property "$FINALIZATION_ROOT/plan.properties" final_stage_inode)"
  assert_no_shared_inodes "$ARG_FINAL_STAGE" "$ARG_SOURCE" "$ARG_REHEARSAL"
  [[ ! -e "$ARG_BACKUP" && ! -L "$ARG_BACKUP" \
    && ! -e "$ARG_FAILED_FINAL" && ! -L "$ARG_FAILED_FINAL" ]] \
    || fail "backup and failed-final paths must remain absent before publish"
  "$GIT_TOOL" -c core.hooksPath=/dev/null -C "$ARG_SOURCE" bundle verify \
    "$FINALIZATION_ROOT/evidence/source-before-finalization.bundle" >/dev/null \
    || fail "source recovery bundle no longer verifies"
  [[ $(sha256_file "$FINALIZATION_ROOT/evidence/source-before-finalization.bundle") == \
    "$(property "$FINALIZATION_ROOT/plan.properties" source_bundle_sha256)" ]] \
    || fail "source recovery bundle bytes changed"
  cold_verify "$ARG_FINAL_STAGE" zw3rk
  same_device "$(dirname "$ARG_SOURCE")" "$(dirname "$ARG_BACKUP")" \
    || fail "source and backup parents are on different devices"
  same_device "$(dirname "$ARG_FINAL_STAGE")" "$(dirname "$ARG_SOURCE")" \
    || fail "stage and source parents are on different devices"

  PUBLISH_ACTIVE=1
  PUBLISH_SUCCESS=0
  trap 'handle_publish_exit $?' EXIT
  trap 'handle_publish_signal 130' INT
  trap 'handle_publish_signal 143' TERM
  trap 'handle_publish_signal 129' HUP
  write_state SOURCE_MOVE_PENDING
  sync_path "$(dirname "$ARG_SOURCE")" source-parent
  sync_path "$(dirname "$ARG_BACKUP")" backup-parent
  fixture_interrupt before-source-move
  rename_exact "$ARG_SOURCE" "$ARG_BACKUP" source-to-backup \
    "$(property "$FINALIZATION_ROOT/plan.properties" source_inode)"
  sync_path "$(dirname "$ARG_SOURCE")" source-parent
  sync_path "$(dirname "$ARG_BACKUP")" backup-parent
  write_state SOURCE_BACKED_UP
  fixture_interrupt after-source-move
  write_state FINAL_MOVE_PENDING
  sync_path "$(dirname "$ARG_FINAL_STAGE")" stage-parent
  sync_path "$(dirname "$ARG_SOURCE")" source-parent
  rename_exact "$ARG_FINAL_STAGE" "$ARG_SOURCE" stage-to-source \
    "$(property "$FINALIZATION_ROOT/plan.properties" final_stage_inode)"
  sync_path "$(dirname "$ARG_FINAL_STAGE")" stage-parent
  sync_path "$(dirname "$ARG_SOURCE")" source-parent
  write_state FINAL_PUBLISHED_UNVERIFIED
  fixture_interrupt after-final-move
  validate_final_repository "$ARG_SOURCE" \
    "$(property "$FINALIZATION_ROOT/plan.properties" final_stage_inode)"
  validate_original_against_plan "$ARG_BACKUP"
  cold_verify "$ARG_SOURCE" zw3rk
  assert_finalization_plan
  write_state ZW3RK_SOURCE_FINALIZED
  PUBLISH_SUCCESS=1
  PUBLISH_ACTIVE=0
  trap - EXIT INT TERM HUP
  stop_rename_broker
  printf 'PASS published zw3rk-only source and retained exact original backup\n'
}

recover_finalization() {
  assert_finalization_plan
  assert_authority_current
  validate_rehearsal
  validate_downstream_repository kalxas Kalxas
  validate_downstream_repository bitgongjakso Bitgongjakso
  recover_layout "$ARG_ACTION" \
    || fail "explicit $ARG_ACTION recovery could not reach an exact layout"
  stop_rename_broker
  printf 'PASS explicit zw3rk finalization recovery: %s\n' "$ARG_ACTION"
}

seal_runtime_path
parse_args "$@"
validate_paths
validate_authority
validate_runtime_tools
initialize_private_temp_root
validate_runner_archive

case "$COMMAND" in
  prepare) prepare_finalization ;;
  publish) publish_finalization ;;
  recover) recover_finalization ;;
  -h|--help|"") usage; [[ -n "$COMMAND" ]] || exit 2 ;;
  *) fail "unknown command: $COMMAND" ;;
esac
