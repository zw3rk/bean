#!/usr/bin/env bash
# Deterministically refresh the proposal-only supported-API census from one committed tree.
set -euo pipefail

usage() {
  cat <<'EOF'
usage: refresh-bean-supported-api.sh [--epoch R10|R12] --base COMMIT --output TABLE
                                      [--previous TABLE] [--observations FILE]
                                      [--observations-input FILE]
                                      [--fixture-observations-input FILE]

Run inside `nix develop`. The refresh:
  * verifies the exact committed base and refuses unpinned main-source drift after it;
  * extracts the bytecode/source observations twice and requires byte identity;
  * carries classifications through exact and Git rename-mapped prior keys;
  * applies the explicit epoch policy only to new/unmapped observations; and
  * regenerates metadata, artifacts, configurations, distributions, and API closure rows.

This creates a PROPOSAL_ONLY table. It grants no D-02B, publication, cut, or deploy authority.
R12 production refreshes always extract observations from the exact base. --observations-input
remains available only for the immutable R10 fixture path. R12 synthetic fixtures must use
--fixture-observations-input from a repository carrying the committed synthetic-fixture marker.
EOF
}

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
INVOCATION_CWD=$(pwd -P)
CHECKER="$ROOT/scripts/check-bean-supported-api.sh"
R10_BASE=046d173cf97b72c10dcc4f87fc44eef93a166cfc
EPOCH=R10
PREVIOUS=
BASE=
OUTPUT=
OBSERVATIONS_OUTPUT=
OBSERVATIONS_INPUT=
FIXTURE_OBSERVATIONS_INPUT=
FIXTURE_PUBLICATION_READY=
FIXTURE_PUBLICATION_CONTINUE=
FIXTURE_SECOND_READY=
FIXTURE_SECOND_CONTINUE=
FIXTURE_INPUT_READY=
FIXTURE_INPUT_CONTINUE=
FIXTURE_HIDDEN_COPY_FAILURE=
FIXTURE_EVIDENCE_READY=
FIXTURE_EVIDENCE_CONTINUE=
FIXTURE_TEMP_ROOT_READY=
FIXTURE_TEMP_ROOT_CONTINUE=
TMP=
TMP_IDENTITY=
TMP_ABSOLUTE=
cleanup() {
  [[ -n "$TMP_ABSOLUTE" && -n "$TMP_IDENTITY" ]] || return 0
  cd "$ROOT" 2>/dev/null || return 0
  if ! perl - "$TMP_ABSOLUTE" "$TMP_IDENTITY" \
      "$EVIDENCE_ABSOLUTE_ROOT" "$EVIDENCE_ROOT_IDENTITY" <<'PERL'
use strict;
use warnings;
use File::Basename qw(basename dirname);
use File::Path qw(remove_tree);

my ($temporary, $expected, $evidence_root, $evidence_expected) = @ARGV;
sub identity {
  my ($path) = @_;
  my @stat = lstat($path);
  return unless @stat;
  return "$stat[0]:$stat[1]";
}
sub quarantine {
  warn "⚠ R12 cleanup quarantined private evidence: $_[0]\n";
  exit 1;
}

quarantine("temporary root identity changed")
  unless (identity($temporary) // "") eq $expected;
chdir($temporary) or quarantine("cannot bind temporary root: $!");
quarantine("temporary root binding changed")
  unless (identity(".") // "") eq $expected
    && (identity($temporary) // "") eq $expected;
opendir my $directory, "." or quarantine("cannot inspect temporary root: $!");
my @entry = grep { $_ ne "." && $_ ne ".." } readdir $directory;
closedir $directory;
my %owned = map { $_ => 1 } qw(
  base-kalxas-extraction.paths
  dependency-direction.tsv
  generated-kalxas-extraction.paths
  observations-1.tsv
  observations-2.tsv
  observations-current.tsv
  observations-next-1.tsv
  observations-next-2.tsv
  observations-payload
  output-payload
  previous.tsv
  table-next-1.tsv
  table-next-2.tsv
  table-next-3.tsv
);
my %owned_directory = map { $_ => 1 } qw(exact-base);
for my $entry (@entry) {
  my @stat = lstat($entry);
  quarantine("uninspectable entry $entry") unless @stat;
  if ($owned{$entry}) {
    quarantine("unsafe flat entry $entry") unless -f _ && !-l _;
  } elsif ($owned_directory{$entry}) {
    quarantine("unexpected exact-base entry")
      if $evidence_root eq "" || !-d _ || -l _;
    quarantine("exact evidence child identity changed")
      unless (identity($entry) // "") eq $evidence_expected
        && (identity($evidence_root) // "") eq $evidence_expected;
  } else {
    quarantine("unknown entry $entry");
  }
}
for my $entry (grep { $owned{$_} } @entry) {
  unlink($entry) or quarantine("cannot unlink $entry: $!");
}
for my $entry (grep { $owned_directory{$_} } @entry) {
  my $error;
  remove_tree($entry, {safe => 0, error => \$error});
  quarantine("cannot remove exact evidence child")
    if ($error && @{$error}) || -e $entry || -l $entry;
}
my $parent = dirname($temporary);
my $name = basename($temporary);
chdir($parent) or quarantine("cannot bind temporary parent: $!");
quarantine("temporary root changed before removal")
  unless (identity($name) // "") eq $expected;
rmdir($name) or quarantine("cannot remove temporary root: $!");
PERL
  then
    printf '⚠ R12 cleanup left quarantined private evidence at %s\n' \
      "$TMP_ABSOLUTE" >&2
  fi
}
cleanup_on_exit() {
  local cleanup_status=$?
  trap - EXIT
  cleanup
  exit "$cleanup_status"
}
trap cleanup_on_exit EXIT

directory_identity() {
  perl -e '
    my @identity = lstat($ARGV[0]);
    die "cannot bind real directory $ARGV[0]: $!\n"
      unless @identity && -d _ && !-l _;
    print "$identity[0]:$identity[1]\n";
  ' "$1"
}

capture_regular_file() {
  local source=$1
  local destination=$2
  local description=$3
  perl - "$source" "$destination" "$description" <<'PERL'
use strict;
use warnings;
use Fcntl qw(O_CREAT O_EXCL O_RDONLY O_WRONLY);

my ($source, $destination, $description) = @ARGV;
sub fail { die "✗ $description: $_[0]\n"; }
sub identity {
  my ($value) = @_;
  my @stat = ref($value) ? stat($value) : lstat($value);
  return unless @stat;
  return "$stat[0]:$stat[1]";
}

my $path_identity = identity($source);
fail("input is not a regular non-symlink file")
  unless defined($path_identity) && -f $source && !-l $source;
sysopen my $in, $source, O_RDONLY
  or fail("cannot open input: $!");
fail("input identity changed while opening")
  unless -f $in && (identity($in) // "") eq $path_identity;
sysopen my $out, $destination, O_WRONLY | O_CREAT | O_EXCL, 0600
  or fail("cannot create private capture: $!");
my $buffer;
while (1) {
  my $read = sysread($in, $buffer, 131072);
  fail("cannot read input: $!") unless defined $read;
  last if $read == 0;
  my $offset = 0;
  while ($offset < $read) {
    my $written = syswrite($out, $buffer, $read - $offset, $offset);
    fail("cannot write private capture: $!") unless defined $written;
    $offset += $written;
  }
}
close $out or fail("cannot close private capture: $!");
fail("input pathname changed during capture")
  unless (identity($source) // "") eq $path_identity;
close $in or fail("cannot close input: $!");
PERL
}

fixture_wait_barrier() {
  local ready=$1
  local continue_path=$2
  [[ -n "$ready$continue_path" ]] || return 0
  perl - "$ready" "$continue_path" <<'PERL'
use strict;
use warnings;
use Fcntl qw(O_CREAT O_EXCL O_WRONLY);
my ($ready, $continue) = @ARGV;
die "✗ incomplete fixture input barrier\n"
  if $ready eq "" || $continue eq "";
sysopen my $ready_fh, $ready, O_WRONLY | O_CREAT | O_EXCL, 0600
  or die "✗ cannot create fixture input barrier $ready: $!\n";
print {$ready_fh} "ready\n"
  or die "✗ cannot write fixture input barrier $ready: $!\n";
close $ready_fh
  or die "✗ cannot close fixture input barrier $ready: $!\n";
for (1 .. 12000) {
  exit 0 if -f $continue;
  select undef, undef, undef, 0.01;
}
die "✗ fixture input barrier timed out\n";
PERL
}

EVIDENCE_ABSOLUTE_ROOT=
EVIDENCE_ROOT_IDENTITY=
EVIDENCE_ALLOWED_IGNORED=
PREVIOUS_TABLE_BASE=
verify_temp_root_binding() {
  [[ -n "$TMP_ABSOLUTE" && -n "$TMP_IDENTITY" \
      && "$(directory_identity .)" == "$TMP_IDENTITY" \
      && "$(directory_identity "$TMP_ABSOLUTE" 2>/dev/null || true)" == \
        "$TMP_IDENTITY" ]] || {
    printf '✗ R12 private temporary root identity changed\n' >&2
    exit 1
  }
}

derive_exact_build_allowlist() {
  local base=$1
  local project
  local projects
  projects=$(
    git show "$base:settings.gradle.kts" | perl -0ne '
      s{/\*.*?\*/}{}gs;
      s{//[^\n]*}{}g;
      my @project;
      while (/\binclude\s*\((.*?)\)/sg) {
        my $arguments = $1;
        push @project, ($arguments =~ /"([^"]+)"/g);
      }
      die "✗ committed settings.gradle.kts has no included projects\n"
        unless @project;
      my %seen;
      for my $project (@project) {
        die "✗ unsafe included-project name: $project\n"
          unless $project =~ /\A[A-Za-z0-9][A-Za-z0-9_-]*\z/;
        die "✗ duplicate included project: $project\n" if $seen{$project}++;
        print "$project\n";
      }
    ' | LC_ALL=C sort
  )
  while IFS= read -r project; do
    [[ -n "$project" ]] || continue
    git cat-file -e "$base:$project/build.gradle.kts" 2>/dev/null || {
      printf '✗ included project lacks committed build.gradle.kts: %s\n' \
        "$project" >&2
      exit 1
    }
  done <<<"$projects"
  {
    printf '!! .gradle/\n'
    printf '!! build/\n'
    printf '!! buildSrc/.gradle/\n'
    printf '!! buildSrc/build/\n'
    while IFS= read -r project; do
      [[ -n "$project" ]] && printf '!! %s/build/\n' "$project"
    done <<<"$projects"
  } | LC_ALL=C sort -u
}

verify_evidence_root_binding() {
  [[ -n "$EVIDENCE_ABSOLUTE_ROOT" && -n "$EVIDENCE_ROOT_IDENTITY" \
      && "$(directory_identity .)" == "$EVIDENCE_ROOT_IDENTITY" \
      && "$(directory_identity ..)" == "$TMP_IDENTITY" \
      && "$(directory_identity "$EVIDENCE_ABSOLUTE_ROOT" 2>/dev/null || true)" == \
        "$EVIDENCE_ROOT_IDENTITY" \
      && "$(directory_identity "$TMP_ABSOLUTE" 2>/dev/null || true)" == \
        "$TMP_IDENTITY" ]] || {
    printf '✗ R12 exact evidence root identity changed\n' >&2
    exit 1
  }
}

committed_table_base() {
  local commit=$1
  git -C "$ROOT" show \
    "$commit:config/architecture/bean-supported-api.tsv" | perl -F'\t' -lane '
      BEGIN {
        $header = "id\tkind\tbase_sha\tconsumer_owner\tconsumer_project"
          . "\tconsumer_path\tprovider_project\tprovider_symbol\tprovider_source"
          . "\tclassification\tpurpose\tartifact\tcompatibility\tclosure"
          . "\tevidence\tremediation\tdecision\tstatus";
      }
      if ($. == 1) {
        die "✗ committed previous table has an invalid header\n"
          unless $_ eq $header;
        next;
      }
      die "✗ committed previous table has a malformed row\n" unless @F == 18;
      $base_sha{$F[2]} = 1;
      if ($F[1] eq "meta") {
        die "✗ committed previous table has multiple meta rows\n"
          if defined $base;
        $base = $F[2];
      }
      END {
        die "✗ committed previous table lacks one meta row\n"
          unless defined $base;
        die "✗ committed previous table has an invalid base SHA\n"
          unless $base =~ /\A[0-9a-f]{40}\z/;
        die "✗ committed previous table has mixed base SHAs\n"
          unless keys(%base_sha) == 1 && exists $base_sha{$base};
        print $base;
      }
    '
}

verify_exact_evidence_objects() {
  local expected_commits
  local actual_commits
  expected_commits=$(
    printf '%s\n%s\n%s\n' "$BASE" "$PREVIOUS_TABLE_BASE" "$R10_BASE" \
      | LC_ALL=C sort -u
  )
  actual_commits=$(
    git cat-file --batch-all-objects \
      --batch-check='%(objecttype) %(objectname)' \
      | awk '$1 == "commit" { print $2 }' | LC_ALL=C sort
  )
  [[ "$actual_commits" == "$expected_commits" ]] || {
    printf '✗ R12 evidence commit object set is not exactly BASE and R10 plus the recorded table base\n' >&2
    exit 1
  }
  git fsck --strict --no-reflogs --no-progress \
    "$BASE" "$PREVIOUS_TABLE_BASE" "$R10_BASE" >/dev/null || {
    printf '✗ R12 evidence object graph failed strict fsck\n' >&2
    exit 1
  }
  [[ "$(git cat-file -t "$BASE^{tree}")" == tree \
      && "$(git cat-file -t "$PREVIOUS_TABLE_BASE^{tree}")" == tree \
      && "$(git cat-file -t "$R10_BASE^{tree}")" == tree ]] || {
    printf '✗ R12 evidence clone lacks an exact tree object\n' >&2
    exit 1
  }
}

verify_exact_evidence_prebuild() {
  verify_evidence_root_binding
  [[ "$(git rev-parse --verify 'HEAD^{commit}')" == "$BASE" ]] || {
    printf '✗ R12 evidence clone did not resolve exact base %s\n' "$BASE" >&2
    exit 1
  }
  if git symbolic-ref -q HEAD >/dev/null; then
    printf '✗ R12 evidence checkout is not detached\n' >&2
    exit 1
  fi
  verify_exact_evidence_objects
  [[ -z "$(git status --porcelain=v1 --untracked-files=all \
      --ignored=matching)" ]] || {
    printf '✗ R12 evidence clone has prepopulated ignored or untracked output\n' >&2
    exit 1
  }
}

verify_exact_evidence_postbuild() {
  local output_path
  local status_line
  verify_evidence_root_binding
  [[ "$(git rev-parse --verify 'HEAD^{commit}')" == "$BASE" ]] || {
    printf '✗ R12 exact-base build changed HEAD provenance\n' >&2
    exit 1
  }
  if git symbolic-ref -q HEAD >/dev/null; then
    printf '✗ R12 exact-base build attached HEAD\n' >&2
    exit 1
  fi
  verify_exact_evidence_objects
  [[ -z "$(git status --porcelain=v1 --untracked-files=all)" ]] || {
    printf '✗ R12 exact-base build changed tracked or untracked source\n' >&2
    exit 1
  }
  while IFS= read -r status_line; do
    [[ -n "$status_line" ]] || continue
    grep -Fxq -- "$status_line" <<<"$EVIDENCE_ALLOWED_IGNORED" || {
      printf '✗ R12 exact-base build produced unexpected path: %s\n' \
        "$status_line" >&2
      exit 1
    }
    output_path=${status_line#'!! '}
    output_path=${output_path%/}
    [[ -d "$output_path" && ! -L "$output_path" ]] || {
      printf '✗ R12 exact-base build output is not a real directory: %s\n' \
        "$output_path" >&2
      exit 1
    }
  done < <(git status --porcelain=v1 --untracked-files=all --ignored=matching)
}

prepare_exact_evidence_root() {
  local evidence_root=$1
  verify_temp_root_binding
  EVIDENCE_ROOT_IDENTITY=$(
    perl - "$evidence_root" <<'PERL_MKDIR'
use strict;
use warnings;
my ($path) = @ARGV;
mkdir($path, 0700) or die "✗ cannot exclusively create exact-base: $!\n";
my @stat = lstat($path);
die "✗ exact-base is not a private real directory\n"
  unless @stat && -d _ && !-l _;
print "$stat[0]:$stat[1]\n";
PERL_MKDIR
  )
  EVIDENCE_ABSOLUTE_ROOT="$TMP_ABSOLUTE/exact-base"
  cd "$EVIDENCE_ABSOLUTE_ROOT"
  verify_evidence_root_binding
  git init -q .
  git -c protocol.file.allow=always \
    fetch -q --depth=1 --no-tags "file://$ROOT" "$BASE"
  git update-ref refs/bean-evidence/base FETCH_HEAD
  git -c protocol.file.allow=always \
    fetch -q --depth=1 --no-tags "file://$ROOT" "$R10_BASE"
  git update-ref refs/bean-evidence/r10 FETCH_HEAD
  git -c protocol.file.allow=always \
    fetch -q --depth=1 --no-tags "file://$ROOT" "$PREVIOUS_TABLE_BASE"
  git update-ref refs/bean-evidence/previous-table-base FETCH_HEAD
  git checkout -q --detach refs/bean-evidence/base
  EVIDENCE_ALLOWED_IGNORED=$(derive_exact_build_allowlist "$BASE")
  fixture_wait_barrier "$FIXTURE_EVIDENCE_READY" "$FIXTURE_EVIDENCE_CONTINUE"
  verify_exact_evidence_prebuild
  r12_census_task_output=$(
    "$EVIDENCE_ABSOLUTE_ROOT/scripts/architecture/build-r12-census-classes.sh" \
      --repository "$EVIDENCE_ABSOLUTE_ROOT" \
      --source-sha "$BASE" \
      --emit-tasks
  ) || {
    printf '✗ R12 exact-base task manifest failed strict validation\n' >&2
    exit 1
  }
  R12_CENSUS_TASKS=()
  while IFS= read -r r12_census_task; do
    [[ -n "$r12_census_task" ]] || {
      printf '✗ R12 exact-base task manifest emitted an empty task\n' >&2
      exit 1
    }
    R12_CENSUS_TASKS+=("$r12_census_task")
  done <<<"$r12_census_task_output"
  verify_exact_evidence_prebuild
  gradle --no-daemon --no-build-cache --rerun-tasks --max-workers=1 \
    "${R12_CENSUS_TASKS[@]}"
  verify_exact_evidence_postbuild
}

prepare_destination() {
  local requested=$1
  local description=$2
  local prefix=$3
  local parent
  local target
  local identity
  [[ ! -e "$requested" && ! -L "$requested" ]] || {
    printf '✗ R12 --%s must name a new non-symlink path\n' "$description" >&2
    exit 2
  }
  parent=$(cd "$(dirname "$requested")" && pwd -P) || {
    printf '✗ R12 --%s parent does not exist\n' "$description" >&2
    exit 2
  }
  target="$parent/$(basename "$requested")"
  case "$target" in
    "$ROOT"/*)
      printf '✗ R12 --%s must be outside the clean source worktree\n' \
        "$description" >&2
      exit 2
      ;;
  esac
  identity=$(directory_identity "$parent")
  printf -v "${prefix}_PARENT" '%s' "$parent"
  printf -v "${prefix}_BASENAME" '%s' "$(basename "$requested")"
  printf -v "${prefix}_TARGET" '%s' "$target"
  printf -v "${prefix}_PARENT_IDENTITY" '%s' "$identity"
}

publish_pair_no_clobber() {
  perl - "$OUTPUT_PARENT" "$OUTPUT_PARENT_IDENTITY" "$OUTPUT_BASENAME" \
    "$OUTPUT_STAGE" "${OBSERVATIONS_PARENT:-}" \
    "${OBSERVATIONS_PARENT_IDENTITY:-}" "${OBSERVATIONS_BASENAME:-}" \
    "${OBSERVATIONS_STAGE:-}" "$FIXTURE_PUBLICATION_READY" \
    "$FIXTURE_PUBLICATION_CONTINUE" "$FIXTURE_SECOND_READY" \
    "$FIXTURE_SECOND_CONTINUE" "$FIXTURE_HIDDEN_COPY_FAILURE" <<'PERL'
use strict;
use warnings;
use bytes;
use Fcntl qw(O_CREAT O_EXCL O_RDONLY O_WRONLY);

my ($output_parent, $output_parent_identity, $output_name, $output_source,
    $observations_parent, $observations_parent_identity, $observations_name,
    $observations_source, $publication_ready, $publication_continue,
    $second_ready, $second_continue, $hidden_copy_failure) = @ARGV;

sub fail {
  die "✗ R12 publication failed: $_[0]\n";
}

sub identity {
  my ($value) = @_;
  my @stat = ref($value) ? stat($value) : lstat($value);
  return unless @stat;
  return "$stat[0]:$stat[1]";
}

sub wait_barrier {
  my ($ready, $continue) = @_;
  return if $ready eq "" && $continue eq "";
  fail("incomplete fixture publication barrier")
    if $ready eq "" || $continue eq "";
  sysopen my $ready_fh, $ready, O_WRONLY | O_CREAT | O_EXCL, 0600
    or fail("cannot create fixture barrier $ready: $!");
  print {$ready_fh} "ready\n"
    or fail("cannot write fixture barrier $ready: $!");
  close $ready_fh or fail("cannot close fixture barrier $ready: $!");
  for (1 .. 12000) {
    return if -f $continue;
    select undef, undef, undef, 0.01;
  }
  fail("fixture publication barrier timed out");
}

sub parent_still_bound {
  my ($path, $expected) = @_;
  return (identity(".") // "") eq $expected
    && (identity($path) // "") eq $expected;
}

sub open_source {
  my ($source) = @_;
  sysopen my $in, $source, O_RDONLY
    or fail("cannot open staged source $source: $!");
  fail("staged source is not a regular non-symlink file: $source")
    unless -f $in && ! -l $source;
  return $in;
}

sub copy_to_hidden {
  my ($in, $source, $hidden, $label) = @_;
  sysopen my $out, $hidden, O_WRONLY | O_CREAT | O_EXCL, 0600
    or fail("cannot create descriptor-bound stage $hidden: $!");
  my $owned_identity = identity($out);
  my $error;
  eval {
    fail("injected $label hidden-copy failure")
      if $hidden_copy_failure eq $label;
    my $buffer;
    while (1) {
      my $read = sysread($in, $buffer, 131072);
      fail("cannot read staged source $source: $!") unless defined $read;
      last if $read == 0;
      my $offset = 0;
      while ($offset < $read) {
        my $written = syswrite($out, $buffer, $read - $offset, $offset);
        fail("cannot write descriptor-bound stage $hidden: $!")
          unless defined $written;
        $offset += $written;
      }
    }
    close $out or fail("cannot close descriptor-bound stage $hidden: $!");
    1;
  } or $error = $@ || "unknown hidden-copy failure\n";
  if (defined $error) {
    close $out;
    remove_if_owned($hidden, $owned_identity);
    die $error;
  }
  return ($hidden, $owned_identity);
}

sub remove_if_owned {
  my ($path, $owned_identity) = @_;
  return unless defined $owned_identity;
  my $current = identity($path);
  unlink($path) if defined($current) && $current eq $owned_identity;
}

fail("output and observations must share one canonical parent")
  if $observations_parent ne "" && $observations_parent ne $output_parent;
my ($output_hidden, $output_identity);
my ($observations_hidden, $observations_identity);
my ($output_target, $observations_target);
my ($published_output, $published_observations) = (0, 0);
my $success = 0;
my $output_source_handle = open_source($output_source);
my $observations_source_handle = $observations_parent eq ""
  ? undef
  : open_source($observations_source);
END {
  if (!$success) {
    remove_if_owned($observations_target, $observations_identity)
      if defined($observations_target) && $published_observations;
    remove_if_owned($output_target, $output_identity)
      if defined($output_target) && $published_output;
  }
  remove_if_owned($observations_hidden, $observations_identity)
    if defined $observations_hidden;
  remove_if_owned($output_hidden, $output_identity)
    if defined $output_hidden;
}
chdir($output_parent)
  or fail("cannot bind publication parent $output_parent: $!");
fail("publication parent identity changed: $output_parent")
  unless (identity(".") // "") eq $output_parent_identity;
if ($observations_parent ne "") {
  fail("observation publication parent identity differs")
    unless $observations_parent_identity eq $output_parent_identity;
}
wait_barrier($publication_ready, $publication_continue);
fail("publication parent identity changed before staging")
  unless parent_still_bound($output_parent, $output_parent_identity);
$output_target = $output_name;
$observations_target =
  $observations_parent eq "" ? "" : $observations_name;
fail("output target appeared before publication") if defined identity($output_target);
fail("observations target appeared before publication")
  if $observations_target ne "" && defined identity($observations_target);

my $nonce = "$$-" . int(rand(1_000_000_000));
($output_hidden, $output_identity) =
  copy_to_hidden(
    $output_source_handle, $output_source, ".bean-census-output-$nonce",
    "output");
if ($observations_parent ne "") {
  ($observations_hidden, $observations_identity) = copy_to_hidden(
    $observations_source_handle, $observations_source,
    ".bean-census-observations-$nonce", "observations");
}
close $output_source_handle
  or fail("cannot close staged source $output_source: $!");
if (defined $observations_source_handle) {
  close $observations_source_handle
    or fail("cannot close staged source $observations_source: $!");
}

my $error;
eval {
  fail("output parent identity changed before publication")
    unless parent_still_bound($output_parent, $output_parent_identity);
  link($output_hidden, $output_target)
    or fail("output target could not be published without clobbering: $!");
  $published_output = 1;
  wait_barrier($second_ready, $second_continue);
  if ($observations_parent ne "") {
    link($observations_hidden, $observations_target)
      or fail("observations target could not be published without clobbering: $!");
    $published_observations = 1;
  }
  fail("output publication identity mismatch")
    unless (identity($output_target) // "") eq $output_identity;
  fail("observations publication identity mismatch")
    if $observations_parent ne ""
      && (identity($observations_target) // "") ne $observations_identity;
  fail("output parent identity changed after publication")
    unless parent_still_bound($output_parent, $output_parent_identity);
  1;
} or $error = $@ || "unknown publication failure\n";

if (defined $error) {
  remove_if_owned($observations_target, $observations_identity)
    if $published_observations;
  remove_if_owned($output_target, $output_identity) if $published_output;
}
remove_if_owned($observations_hidden, $observations_identity)
  if $observations_parent ne "";
remove_if_owned($output_hidden, $output_identity);
die $error if defined $error;
$success = 1;
PERL
}

while (($#)); do
  case "$1" in
    --epoch) shift; EPOCH=${1-} ;;
    --base) shift; BASE=${1-} ;;
    --output) shift; OUTPUT=${1-} ;;
    --previous) shift; PREVIOUS=${1-} ;;
    --observations) shift; OBSERVATIONS_OUTPUT=${1-} ;;
    --observations-input) shift; OBSERVATIONS_INPUT=${1-} ;;
    --fixture-observations-input) shift; FIXTURE_OBSERVATIONS_INPUT=${1-} ;;
    --fixture-publication-barrier)
      shift; FIXTURE_PUBLICATION_READY=${1-}
      shift; FIXTURE_PUBLICATION_CONTINUE=${1-}
      ;;
    --fixture-second-publication-barrier)
      shift; FIXTURE_SECOND_READY=${1-}
      shift; FIXTURE_SECOND_CONTINUE=${1-}
      ;;
    --fixture-input-barrier)
      shift; FIXTURE_INPUT_READY=${1-}
      shift; FIXTURE_INPUT_CONTINUE=${1-}
      ;;
    --fixture-hidden-copy-failure)
      shift; FIXTURE_HIDDEN_COPY_FAILURE=${1-}
      ;;
    --fixture-evidence-barrier)
      shift; FIXTURE_EVIDENCE_READY=${1-}
      shift; FIXTURE_EVIDENCE_CONTINUE=${1-}
      ;;
    --fixture-temp-root-barrier)
      shift; FIXTURE_TEMP_ROOT_READY=${1-}
      shift; FIXTURE_TEMP_ROOT_CONTINUE=${1-}
      ;;
    -h|--help) usage; exit 0 ;;
    *) printf '✗ unknown argument: %s\n' "$1" >&2; usage >&2; exit 2 ;;
  esac
  shift
done

case "$EPOCH" in
  R10|R12) ;;
  *)
    printf '✗ --epoch must be R10 or R12\n' >&2
    exit 2
    ;;
esac

[[ "$BASE" =~ ^[0-9a-f]{40}$ ]] || {
  printf '✗ --base must be a full lowercase commit SHA\n' >&2
  exit 2
}
if [[ "$EPOCH" == R10 ]]; then
  [[ "$BASE" == "$R10_BASE" ]] || {
    printf '✗ --base must be the exact R10 structural base: %s\n' "$R10_BASE" >&2
    exit 2
  }
else
  head=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}")
  [[ "$BASE" == "$head" ]] || {
    printf '✗ R12 --base must equal clean HEAD: %s\n' "$head" >&2
    exit 2
  }
  [[ -z "$(git -C "$ROOT" status --porcelain --untracked-files=all)" ]] || {
    printf '✗ R12 refresh requires a clean worktree at base %s\n' "$BASE" >&2
    exit 1
  }
fi
if [[ "$EPOCH" == R12 && -n "$OBSERVATIONS_INPUT" ]]; then
  printf '✗ R12 --observations-input is fixture-only; use exact-base extraction\n' >&2
  exit 2
fi
if [[ -n "$FIXTURE_OBSERVATIONS_INPUT" ]]; then
  [[ "$EPOCH" == R12 ]] || {
    printf '✗ --fixture-observations-input is R12-only\n' >&2
    exit 2
  }
  [[ -z "$OBSERVATIONS_INPUT" ]] || {
    printf '✗ observation input modes cannot be combined\n' >&2
    exit 2
  }
  marker=$(git -C "$ROOT" show "$BASE:.bean-supported-api-synthetic-fixture" \
    2>/dev/null || true)
  [[ "$marker" == "bean-supported-api synthetic fixture v1" ]] || {
    printf '✗ fixture observations require the committed synthetic-fixture marker\n' >&2
    exit 2
  }
  [[ -f "$FIXTURE_OBSERVATIONS_INPUT" \
      && ! -L "$FIXTURE_OBSERVATIONS_INPUT" ]] || {
    printf '✗ fixture observations must be a regular non-symlink file\n' >&2
    exit 2
  }
fi
if [[ -n "$FIXTURE_PUBLICATION_READY$FIXTURE_PUBLICATION_CONTINUE" \
    || -n "$FIXTURE_SECOND_READY$FIXTURE_SECOND_CONTINUE" \
    || -n "$FIXTURE_INPUT_READY$FIXTURE_INPUT_CONTINUE" \
    || -n "$FIXTURE_HIDDEN_COPY_FAILURE" ]]; then
  [[ -n "$FIXTURE_OBSERVATIONS_INPUT" ]] || {
    printf '✗ fixture fault controls require committed synthetic-fixture mode\n' >&2
    exit 2
  }
fi
if [[ -n "$FIXTURE_EVIDENCE_READY$FIXTURE_EVIDENCE_CONTINUE" \
    || -n "$FIXTURE_TEMP_ROOT_READY$FIXTURE_TEMP_ROOT_CONTINUE" ]]; then
  [[ "$EPOCH" == R12 && -z "$OBSERVATIONS_INPUT$FIXTURE_OBSERVATIONS_INPUT" ]] \
    || {
      printf '✗ fixture evidence barrier requires R12 production mode\n' >&2
      exit 2
    }
  evidence_marker=$(git -C "$ROOT" \
    show "$BASE:.bean-supported-api-synthetic-fixture" 2>/dev/null || true)
  [[ "$evidence_marker" == "bean-supported-api synthetic fixture v1" ]] || {
    printf '✗ fixture evidence barrier requires the committed fixture marker\n' >&2
    exit 2
  }
fi
case "$FIXTURE_HIDDEN_COPY_FAILURE" in
  ""|output|observations) ;;
  *)
    printf '✗ fixture hidden-copy failure must be output or observations\n' >&2
    exit 2
    ;;
esac
[[ -n "$OUTPUT" ]] || {
  printf '✗ --output is required\n' >&2
  exit 2
}
case "$OUTPUT" in /*) ;; *) OUTPUT="$INVOCATION_CWD/$OUTPUT" ;; esac
case "$OBSERVATIONS_OUTPUT" in ""|/*) ;; *)
  OBSERVATIONS_OUTPUT="$INVOCATION_CWD/$OBSERVATIONS_OUTPUT"
  ;;
esac
case "$PREVIOUS" in ""|/*) ;; *) PREVIOUS="$INVOCATION_CWD/$PREVIOUS" ;; esac
case "$OBSERVATIONS_INPUT" in ""|/*) ;; *)
  OBSERVATIONS_INPUT="$INVOCATION_CWD/$OBSERVATIONS_INPUT"
  ;;
esac
case "$FIXTURE_OBSERVATIONS_INPUT" in ""|/*) ;; *)
  FIXTURE_OBSERVATIONS_INPUT="$INVOCATION_CWD/$FIXTURE_OBSERVATIONS_INPUT"
  ;;
esac
for barrier_variable in \
  FIXTURE_PUBLICATION_READY FIXTURE_PUBLICATION_CONTINUE \
  FIXTURE_SECOND_READY FIXTURE_SECOND_CONTINUE \
  FIXTURE_INPUT_READY FIXTURE_INPUT_CONTINUE \
  FIXTURE_EVIDENCE_READY FIXTURE_EVIDENCE_CONTINUE \
  FIXTURE_TEMP_ROOT_READY FIXTURE_TEMP_ROOT_CONTINUE; do
  barrier_path=${!barrier_variable}
  case "$barrier_path" in
    ""|/*) ;;
    *) printf -v "$barrier_variable" '%s/%s' "$INVOCATION_CWD" "$barrier_path" ;;
  esac
done
FIXTURE_MODE=$([[ -n "$OBSERVATIONS_INPUT$FIXTURE_OBSERVATIONS_INPUT" ]] \
  && printf 1 || printf 0)
if [[ "$EPOCH" == R12 && "$FIXTURE_MODE" -eq 0 ]]; then
  [[ -z "$PREVIOUS" ]] || {
    printf '✗ R12 production --previous is fixed to the committed base table\n' >&2
    exit 2
  }
  [[ -n "$OBSERVATIONS_OUTPUT" ]] || {
    printf '✗ R12 production refresh requires --observations for paired publication\n' >&2
    exit 2
  }
fi
REQUESTED_OUTPUT=$OUTPUT
REQUESTED_OBSERVATIONS_OUTPUT=$OBSERVATIONS_OUTPUT
temporary_parent=$(cd "${TMPDIR:-/tmp}" && pwd -P)
TMP_ABSOLUTE=$(mktemp -d "$temporary_parent/bean-supported-api-${EPOCH,,}.XXXXXX")
TMP_IDENTITY=$(directory_identity "$TMP_ABSOLUTE")
cd "$TMP_ABSOLUTE"
verify_temp_root_binding
TMP=.
fixture_wait_barrier "$FIXTURE_TEMP_ROOT_READY" "$FIXTURE_TEMP_ROOT_CONTINUE"
verify_temp_root_binding
if [[ "$EPOCH" == R12 ]]; then
  prepare_destination "$REQUESTED_OUTPUT" output OUTPUT
  OUTPUT_STAGE="$TMP/output-payload"
  OUTPUT=$OUTPUT_STAGE
  if [[ -n "$OBSERVATIONS_OUTPUT" ]]; then
    prepare_destination "$REQUESTED_OBSERVATIONS_OUTPUT" observations OBSERVATIONS
    if [[ "$OUTPUT_PARENT" != "$OBSERVATIONS_PARENT" ]]; then
      printf '✗ R12 output and observations must share one canonical parent\n' >&2
      exit 2
    fi
    if [[ "$OUTPUT_PARENT_IDENTITY:$OUTPUT_BASENAME" == \
        "$OBSERVATIONS_PARENT_IDENTITY:$OBSERVATIONS_BASENAME" ]]; then
      printf '✗ R12 output and observations targets collide\n' >&2
      exit 2
    fi
    OBSERVATIONS_STAGE="$TMP/observations-payload"
    OBSERVATIONS_OUTPUT=$OBSERVATIONS_STAGE
  fi
fi
EFFECTIVE_OBSERVATIONS_INPUT=$OBSERVATIONS_INPUT
if [[ -n "$FIXTURE_OBSERVATIONS_INPUT" ]]; then
  capture_regular_file "$FIXTURE_OBSERVATIONS_INPUT" \
    "$TMP/observations-current.tsv" "fixture observations"
  EFFECTIVE_OBSERVATIONS_INPUT="$TMP/observations-current.tsv"
  fixture_wait_barrier "$FIXTURE_INPUT_READY" "$FIXTURE_INPUT_CONTINUE"
fi
if [[ -z "$EFFECTIVE_OBSERVATIONS_INPUT" ]]; then
  command -v jdeps >/dev/null || {
    printf '✗ jdeps is required; run via nix develop\n' >&2
    exit 2
  }
fi
resolved=$(git -C "$ROOT" rev-parse --verify "$BASE^{commit}")
[[ "$resolved" == "$BASE" ]] || {
  printf '✗ base does not resolve exactly: %s\n' "$BASE" >&2
  exit 1
}
if [[ "$EPOCH" == R12 && "$FIXTURE_MODE" -eq 0 ]]; then
  PREVIOUS_TABLE_BASE=$(committed_table_base "$BASE")
  resolved_previous_table_base=$(
    git -C "$ROOT" rev-parse --verify \
      "$PREVIOUS_TABLE_BASE^{commit}" 2>/dev/null || true
  )
  [[ "$resolved_previous_table_base" == "$PREVIOUS_TABLE_BASE" ]] || {
    printf '✗ recorded previous-table base is not a commit in the trusted caller repository: %s\n' \
      "$PREVIOUS_TABLE_BASE" >&2
    exit 1
  }
  git -C "$ROOT" merge-base --is-ancestor "$PREVIOUS_TABLE_BASE" "$BASE" || {
    printf '✗ recorded previous-table base is not an ancestor of the refresh base: %s\n' \
      "$PREVIOUS_TABLE_BASE" >&2
    exit 1
  }
fi
changed=
while IFS= read -r path; do
  changed+="${changed:+$'\n'}$path"
done < <(git -C "$ROOT" diff --name-only "$BASE" -- '*src/main/**')
if [[ -n "$changed" ]]; then
  printf '✗ main-source drift after refresh base:\n%s\n' "$changed" >&2
  exit 1
fi

EVIDENCE_ROOT=$ROOT
EVIDENCE_CHECKER=$CHECKER
if [[ "$EPOCH" == R12 && "$FIXTURE_MODE" -eq 0 ]]; then
  EVIDENCE_ROOT="$TMP/exact-base"
  prepare_exact_evidence_root "$EVIDENCE_ROOT"
  TMP=..
  OUTPUT="$TMP/output-payload"
  OBSERVATIONS_OUTPUT="$TMP/observations-payload"
  EVIDENCE_ROOT=.
  EVIDENCE_CHECKER=./scripts/check-bean-supported-api.sh
fi
DEPENDENCY_GRAPH=
if [[ "$EPOCH" == R12 ]]; then
  DEPENDENCY_GRAPH="$TMP/dependency-direction.tsv"
  bash "$EVIDENCE_ROOT/scripts/check-dependency-direction.sh" "$EVIDENCE_ROOT" \
    >"$DEPENDENCY_GRAPH"
fi
NODE_DIAGNOSTICS_SUPPORTED_SYMBOLS=$(
  "$EVIDENCE_ROOT/scripts/check-node-diagnostics-supported-api.sh" \
    --emit-symbol-closure "$EVIDENCE_ROOT"
)

BASE_MANIFEST="$TMP/base-kalxas-extraction.paths"
GENERATED_MANIFEST="$TMP/generated-kalxas-extraction.paths"
git -C "$ROOT" show "$BASE:config/architecture/kalxas-extraction.paths" \
  >"$BASE_MANIFEST"
if [[ "$EPOCH" == R10 ]]; then
  REPORT_MANIFEST_ROWS=(
    $'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07b-api-remediation-fanout-r10-046d173cf.md\t-\tsplit-coordinator\t-\t-\t-'
    $'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07r10-supported-zw3rk-api-census-046d173cf.md\t-\tsplit-coordinator\t-\t-\t-'
  )
else
  REPORT_MANIFEST_ROWS=(
    $'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-27-pkg-07b-api-remediation-fanout-r12.md\t-\tsplit-coordinator\t-\t-\t-'
    $'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-27-pkg-07r12-supported-zw3rk-api-census.md\t-\tsplit-coordinator\t-\t-\t-'
  )
fi
perl - "$BASE_MANIFEST" "$GENERATED_MANIFEST" \
  "${REPORT_MANIFEST_ROWS[@]}" <<'PERL_MANIFEST'
use strict;
use warnings;
use bytes;

my ($base_path, $output_path, @addition) = @ARGV;
my $header =
  "record\tdisposition\tmatch\tsource\tdestination\tauthority"
  . "\tresolver\tpredicate\tdeadline";
sub fail {
  die "✗ committed extraction manifest cannot accept exact census report rows: $_[0]\n";
}
open my $base, "<:raw", $base_path
  or fail("cannot read $base_path: $!");
local $/;
my $bytes = <$base>;
close $base or fail("cannot close $base_path: $!");
fail("missing final newline") unless defined($bytes) && $bytes =~ /\n\z/;
my @line = split(/\n/, $bytes);
my $actual_header = shift @line;
fail("invalid header")
  unless defined($actual_header) && $actual_header eq $header;
my %seen;
for my $line (@line) {
  my @field = split(/\t/, $line, -1);
  fail("malformed or duplicate row")
    unless @field == 9 && !$seen{$line}++;
}
my %addition_by_source = map {
  my @field = split(/\t/, $_, -1);
  fail("invalid census report row") unless @field == 9;
  $field[3] => $_;
} @addition;
for my $line (@line) {
  my @field = split(/\t/, $line, -1);
  next unless exists $addition_by_source{$field[3]};
  fail("conflicting census report row for $field[3]")
    unless $line eq $addition_by_source{$field[3]};
}
my %output_line = map { $_ => 1 } @line;
$output_line{$_} = 1 for @addition;
open my $output, ">:raw", $output_path
  or fail("cannot write $output_path: $!");
print {$output} "$header\n", map { "$_\n" } sort keys %output_line;
close $output or fail("cannot close $output_path: $!");
PERL_MANIFEST
if [[ -z "$PREVIOUS" ]]; then
  PREVIOUS="$TMP/previous.tsv"
  git -C "$ROOT" show "$BASE:config/architecture/bean-supported-api.tsv" >"$PREVIOUS" || {
    printf '✗ refresh base lacks the previous supported-API table\n' >&2
    exit 1
  }
elif [[ "$EPOCH" == R12 ]]; then
  capture_regular_file "$PREVIOUS" "$TMP/previous.tsv" "fixture previous table"
  PREVIOUS="$TMP/previous.tsv"
fi
if [[ -n "$EFFECTIVE_OBSERVATIONS_INPUT" ]]; then
  cp "$EFFECTIVE_OBSERVATIONS_INPUT" "$TMP/observations-1.tsv"
  cp "$EFFECTIVE_OBSERVATIONS_INPUT" "$TMP/observations-2.tsv"
else
  BEAN_SUPPORTED_API_TABLE="$PREVIOUS" \
    "$EVIDENCE_CHECKER" --epoch "$EPOCH" --emit-observations \
    --observations-base "$BASE" "$EVIDENCE_ROOT" \
    >"$TMP/observations-1.tsv"
  BEAN_SUPPORTED_API_TABLE="$PREVIOUS" \
    "$EVIDENCE_CHECKER" --epoch "$EPOCH" --emit-observations \
    --observations-base "$BASE" "$EVIDENCE_ROOT" \
    >"$TMP/observations-2.tsv"
fi
cmp -s "$TMP/observations-1.tsv" "$TMP/observations-2.tsv" || {
  printf '✗ observation extraction is not byte-identical\n' >&2
  exit 1
}
generate_table() {
  local previous_path=$1
  local observations_path=$2
  local output_path=$3
  perl - "$EVIDENCE_ROOT" "$BASE" "$previous_path" "$observations_path" \
    "$DEPENDENCY_GRAPH" "$output_path" \
    "$EPOCH" "$NODE_DIAGNOSTICS_SUPPORTED_SYMBOLS" "$FIXTURE_MODE" <<'PERL'
use strict;
use warnings;
use bytes;
use Digest::SHA qw(sha256_hex);
use File::Basename qw(dirname);
use File::Path qw(make_path);

my ($root, $base, $previous_path, $observations_path, $dependency_graph_path,
    $output_path, $epoch, $node_diagnostics_supported_symbols, $fixture_mode) =
  @ARGV;
my $epoch_lower = lc($epoch);
my $header =
  "id\tkind\tbase_sha\tconsumer_owner\tconsumer_project\tconsumer_path"
  . "\tprovider_project\tprovider_symbol\tprovider_source\tclassification"
  . "\tpurpose\tartifact\tcompatibility\tclosure\tevidence\tremediation"
  . "\tdecision\tstatus";

sub fail { die "✗ $_[0]\n"; }
sub slurp {
  my ($path) = @_;
  open my $fh, "<:raw", $path or fail("cannot read $path: $!");
  local $/;
  my $bytes = <$fh>;
  close $fh or fail("cannot close $path: $!");
  return defined($bytes) ? $bytes : "";
}
sub git_bytes {
  my (@args) = @_;
  open my $fh, "-|", "git", "-C", $root, @args
    or fail("cannot run git @args: $!");
  binmode $fh, ":raw";
  local $/;
  my $bytes = <$fh>;
  close $fh or fail("git @args failed");
  return defined($bytes) ? $bytes : "";
}
sub row_line {
  my ($row) = @_;
  return join("\t", map { $row->{$_} } qw(
    id kind base consumer_owner consumer_project consumer_path provider_project
    provider_symbol provider_source classification purpose artifact compatibility
    closure evidence remediation decision status));
}
sub parse_table {
  my ($bytes, $description) = @_;
  open my $fh, "<", \$bytes or fail("cannot parse $description");
  my $actual = <$fh>;
  chomp $actual;
  fail("bad header in $description") unless $actual eq $header;
  my @rows;
  while (my $line = <$fh>) {
    chomp $line;
    next if $line eq "";
    my @f = split(/\t/, $line, -1);
    fail("bad row in $description") unless @f == 18;
    my %row;
    @row{qw(id kind base consumer_owner consumer_project consumer_path
      provider_project provider_symbol provider_source classification purpose
      artifact compatibility closure evidence remediation decision status)} = @f;
    push @rows, \%row;
  }
  close $fh;
  return @rows;
}
sub project_for_path {
  my ($path, $fallback) = @_;
  return $1 if $path =~ m{\A([^/]+)/src/};
  return $fallback;
}
sub normalize_symbol {
  my ($symbol) = @_;
  $symbol =~ s/[.]RelayFleetHealthMain(?=[.]|\z)/.N2nPeerHealth/;
  return $symbol;
}
sub hard_denied {
  my ($project, $symbol) = @_;
  return 1 if $project eq "node-app";
  return 1 if $symbol =~
    /\Acom[.]zw3rk[.]bean[.]ledger[.].*[.]Mempool(?:[.]|\z)/;
  return 1 if $symbol =~
    /\Acom[.]zw3rk[.]bean[.]storage[.]ChainDb(?:[.]|\z)/;
  return 1 if $symbol =~
    /\Acom[.]zw3rk[.]bean[.]consensus[.]ForgeLoop(?:[.]|\z)/;
  return 1 if $symbol =~ /\Acom[.]zw3rk[.]bean[.]node[.](?:
      MultiPeerFollower|NodeFollower|ForgeAdoptionLedger|ForgeAdoptionTracker
    )\z/x;
  return 1 if $symbol =~
    /\Acom[.]zw3rk[.]bean[.]network[.]protocols[.]leios[.]demo[.]/;
  return 1 if $symbol =~
    /\Acom[.]zw3rk[.]bean[.]network[.]protocols[.]leios[.].*Producer/;
  return 0;
}

my %approved_node_symbol = map { $_ => 1 } qw(
  com.zw3rk.bean.node.DiffusionObserver
  com.zw3rk.bean.node.DiffusionPath
  com.zw3rk.bean.node.MetricsCsvPath
  com.zw3rk.bean.node.NetworkTarget
  com.zw3rk.bean.node.ProcessMemory
  com.zw3rk.bean.node.n2n.ChainSyncPipeline
  com.zw3rk.bean.node.n2n.N2nFollowSession
  com.zw3rk.bean.node.n2n.N2nFollowSessionFactory
  com.zw3rk.bean.node.n2n.N2nFollowSessions
  com.zw3rk.bean.node.n2n.N2nFollowSessions.Settings
  com.zw3rk.bean.node.n2n.PeerDiscovery
  com.zw3rk.bean.node.n2n.PeerEndpoint
  com.zw3rk.bean.node.n2n.PipelinedFollow
  com.zw3rk.bean.node.relay.LoggingChainReader
  com.zw3rk.bean.node.relay.N2nPeerHealth
  com.zw3rk.bean.node.relay.N2nPeerHealth.Fork
  com.zw3rk.bean.node.relay.N2nPeerHealth.HealthRow
  com.zw3rk.bean.node.relay.N2nPeerHealth.Target
  com.zw3rk.bean.node.relay.N2nResponders
  com.zw3rk.bean.node.relay.RelayAuth
  com.zw3rk.bean.node.relay.RelayAuth.Challenge
  com.zw3rk.bean.node.relay.RelayAuth.Policy
  com.zw3rk.bean.node.relay.RelayAuth.Response
  com.zw3rk.bean.node.relay.RelayAuthCert
  com.zw3rk.bean.node.relay.RelayAuthCert.Credential
  com.zw3rk.bean.node.relay.RelayBackoff
  com.zw3rk.bean.node.relay.RelayBlockPush
  com.zw3rk.bean.node.relay.RelayBlockPush.Request
  com.zw3rk.bean.node.relay.RelayBlockPush.Request.Done
  com.zw3rk.bean.node.relay.RelayBlockPush.Request.Push
  com.zw3rk.bean.node.relay.RelayHealthCheck
  com.zw3rk.bean.node.relay.RelayHealthCheck.Address
  com.zw3rk.bean.node.relay.RelayHealthCheck.Endpoint
  com.zw3rk.bean.node.relay.RelayHealthCheck.Host
  com.zw3rk.bean.node.relay.RelayHealthCheck.Result
  com.zw3rk.bean.node.relay.RelayHealthCheck.Srv
  com.zw3rk.bean.node.relay.RelayUpstreamProtocols
);
my %approved_internal_node_symbol = map { $_ => 1 } qw(
  com.zw3rk.bean.node.DiffusionObserver.1
  com.zw3rk.bean.node.n2n.N2nFollowSessions.1
  com.zw3rk.bean.node.n2n.PeerDiscovery.Query
  com.zw3rk.bean.node.relay.N2nPeerHealth.Aggregation
);
my %approved_n2n_follow_symbol = map { $_ => 1 } qw(
  com.zw3rk.bean.node.n2n.ChainSyncPipeline
  com.zw3rk.bean.node.n2n.N2nFollowSession
  com.zw3rk.bean.node.n2n.N2nFollowSessionFactory
  com.zw3rk.bean.node.n2n.N2nFollowSessions
  com.zw3rk.bean.node.n2n.N2nFollowSessions.Settings
  com.zw3rk.bean.node.n2n.PeerDiscovery
  com.zw3rk.bean.node.n2n.PeerEndpoint
  com.zw3rk.bean.node.n2n.PipelinedFollow
);
my %approved_observability_symbol = map { $_ => 1 } qw(
  com.zw3rk.bean.observability.Cdf
  com.zw3rk.bean.observability.jfr.BeanEventNames
  com.zw3rk.bean.observability.tip.TipEventSinkContextV1
  com.zw3rk.bean.observability.tip.TipEventSinkProviderV1
  com.zw3rk.bean.observability.tip.TipEventSinkV1
  com.zw3rk.bean.observability.tip.TipEventV1
);
my %approved_n2c_staking_symbol = map { $_ => 1 } qw(
  com.zw3rk.bean.network.protocols.n2c.StakingLsqQueries
  com.zw3rk.bean.network.protocols.n2c.StakingLsqQueries.Credential
);
my %approved_consensus_operator_symbol = map { $_ => 1 } qw(
  com.zw3rk.bean.consensus.LeadershipScheduleProbe
  com.zw3rk.bean.consensus.LeadershipScheduleProbe.Request
  com.zw3rk.bean.consensus.LeadershipScheduleProbe.Result
  com.zw3rk.bean.consensus.leios.LeiosVotingKey
  com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint
);
my %approved_ledger_diagnostics_symbol = map { $_ => 1 } qw(
  com.zw3rk.bean.ledger.conway.PParamsScalars
);
# BEGIN R12 reviewed provider family authority
my $reviewed_provider_family_tsv = <<'REVIEWED_PROVIDER_FAMILY';
provider_project	provider_top	provider_source	purpose
cbor	com.zw3rk.bean.cbor.CborException	cbor/src/main/java/com/zw3rk/bean/cbor/CborException.java	cbor-codec-exception
consensus	com.zw3rk.bean.consensus.ConsensusHeaderProjection	consensus/src/main/java/com/zw3rk/bean/consensus/ConsensusHeaderProjection.java	consensus-header-projection
ledger-byron	com.zw3rk.bean.ledger.byron.api.ByronTransactionProjection	ledger-byron/src/main/java/com/zw3rk/bean/ledger/byron/api/ByronTransactionProjection.java	byron-transaction-projection
ledger-conway	com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider	ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerAccountingProvider.java	ledger-accounting-provider
ledger-conway	com.zw3rk.bean.ledger.conway.api.LedgerApplyTxErrorDecoder	ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerApplyTxErrorDecoder.java	ledger-apply-tx-error-decoder
ledger-conway	com.zw3rk.bean.ledger.conway.api.LedgerApplyTxErrorProjection	ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerApplyTxErrorProjection.java	ledger-apply-tx-error-projection
ledger-conway	com.zw3rk.bean.ledger.conway.api.LedgerDryRun	ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerDryRun.java	ledger-dry-run
ledger-conway	com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection	ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerGovernanceProjection.java	ledger-governance-projection
ledger-conway	com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection	ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerIndexingProjection.java	ledger-indexing-projection
ledger-conway	com.zw3rk.bean.ledger.conway.api.LedgerRegistrySnapshotProjection	ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerRegistrySnapshotProjection.java	ledger-registry-snapshot-projection
ledger-conway	com.zw3rk.bean.ledger.conway.api.LedgerSnapshotReader	ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerSnapshotReader.java	ledger-snapshot-reader
ledger-conway	com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection	ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjection.java	ledger-state-event-projection
ledger-conway	com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection	ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerTransactionProjection.java	ledger-transaction-projection
network-protocols	com.zw3rk.bean.network.protocols.api.InboundN2nListener	network-protocols/src/main/java/com/zw3rk/bean/network/protocols/api/InboundN2nListener.java	inbound-n2n-listener
network-protocols	com.zw3rk.bean.network.protocols.api.LeiosObservationSession	network-protocols/src/main/java/com/zw3rk/bean/network/protocols/api/LeiosObservationSession.java	leios-observation-session
network-protocols	com.zw3rk.bean.network.protocols.api.N2nResponderSession	network-protocols/src/main/java/com/zw3rk/bean/network/protocols/api/N2nResponderSession.java	n2n-responder-session
network-protocols	com.zw3rk.bean.network.protocols.api.OutboundN2nCaptureTransport	network-protocols/src/main/java/com/zw3rk/bean/network/protocols/api/OutboundN2nCaptureTransport.java	outbound-n2n-capture-transport
network-protocols	com.zw3rk.bean.network.protocols.api.PeerDeliveryObserver	network-protocols/src/main/java/com/zw3rk/bean/network/protocols/api/PeerDeliveryObserver.java	peer-delivery-observer
network-protocols	com.zw3rk.bean.network.protocols.api.PeerSelectionRuntime	network-protocols/src/main/java/com/zw3rk/bean/network/protocols/api/PeerSelectionRuntime.java	peer-selection-runtime
network-protocols	com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2WireSizes	network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2WireSizes.java	txsubmission2-wire-sizes
storage	com.zw3rk.bean.storage.RollbackUtxoStore	storage/src/main/java/com/zw3rk/bean/storage/RollbackUtxoStore.java	rollback-utxo-store
storage	com.zw3rk.bean.storage.api.SettledBlockReader	storage/src/main/java/com/zw3rk/bean/storage/api/SettledBlockReader.java	settled-block-reader
storage	com.zw3rk.bean.storage.api.SettledBlockWriter	storage/src/main/java/com/zw3rk/bean/storage/api/SettledBlockWriter.java	settled-block-writer
REVIEWED_PROVIDER_FAMILY
# END R12 reviewed provider family authority
my (%reviewed_provider_family_by_source, %reviewed_provider_family_by_top);
for my $line (split(/\n/, $reviewed_provider_family_tsv)) {
  next if $line eq
    "provider_project\tprovider_top\tprovider_source\tpurpose";
  my ($project, $top, $source, $purpose) = split(/\t/, $line, -1);
  fail("malformed reviewed provider family authority")
    unless defined($purpose)
      && $project =~ /\A[A-Za-z0-9][A-Za-z0-9_-]*\z/
      && $top =~ /\Acom[.]zw3rk[.]bean[.][A-Za-z0-9_.]+\z/
      && $purpose =~ /\A[a-z0-9]+(?:-[a-z0-9]+)*\z/;
  (my $expected_source = $top) =~ s{[.]}{/}g;
  $expected_source = "$project/src/main/java/$expected_source.java";
  fail("reviewed provider family source does not match its exact top: $top")
    unless $source eq $expected_source;
  my $family = {
    project => $project, top => $top, source => $source, purpose => $purpose,
  };
  fail("duplicate reviewed provider family source: $project:$source")
    if exists $reviewed_provider_family_by_source{"$project\t$source"};
  fail("duplicate reviewed provider family top: $project:$top")
    if exists $reviewed_provider_family_by_top{"$project\t$top"};
  $reviewed_provider_family_by_source{"$project\t$source"} = $family;
  $reviewed_provider_family_by_top{"$project\t$top"} = $family;
}
my %approved_node_diagnostics_symbol =
  map { $_ => 1 } grep { $_ ne "" } split(/\n/, $node_diagnostics_supported_symbols);

sub consensus_operator_family {
  my ($symbol) = @_;
  return $symbol =~ /\A(?:com[.]zw3rk[.]bean[.]consensus[.]LeadershipScheduleProbe
    |com[.]zw3rk[.]bean[.]consensus[.]leios[.]LeiosVotingKey
    |com[.]zw3rk[.]bean[.]consensus[.]praos[.]PraosNonceCheckpoint)
    (?:[.]|\z)/x;
}

sub ledger_diagnostics_family {
  my ($symbol) = @_;
  return $symbol =~
    /\Acom[.]zw3rk[.]bean[.]ledger[.]conway[.]PParamsScalars(?:[.]|\z)/;
}

sub reviewed_provider_family {
  my ($project, $symbol, $source) = @_;
  my $family = $reviewed_provider_family_by_source{"$project\t$source"};
  return unless defined $family;
  return $family
    if $symbol eq $family->{top}
      || index($symbol, "$family->{top}.") == 0;
  return;
}

sub reviewed_provider_symbol_family {
  my ($symbol) = @_;
  for my $family (values %reviewed_provider_family_by_top) {
    return $family
      if $symbol eq $family->{top}
        || index($symbol, "$family->{top}.") == 0;
  }
  return;
}

my @old = parse_table(slurp($previous_path), $previous_path);
my ($old_meta) = grep { $_->{kind} eq "meta" } @old;
fail("previous table lacks one meta row") unless defined $old_meta;
my $old_base = $old_meta->{base};

my %rename;
my $diff = git_bytes("diff", "--find-renames=40%", "--name-status", $old_base, $base, "--");
for my $line (split(/\n/, $diff)) {
  my @field = split(/\t/, $line, -1);
  $rename{$field[1]} = $field[2] if @field == 3 && $field[0] =~ /\AR/;
}
sub mapped_path {
  my ($path) = @_;
  return $rename{$path} // $path;
}

sub owner_namespace_path {
  my ($owner, $path) = @_;
  if ($owner eq "bitgongjakso") {
    $path =~ s{/io/(?:zw3rk|iog)/cardano/bean/}{/kr/co/bitgongjakso/cardano/};
  } elsif ($owner eq "kalxas") {
    $path =~ s{/io/(?:zw3rk|iog)/cardano/bean/}{/com/kalxas/cardano/};
  }
  return $path;
}

my (%old_exact, %symbol_policy, %old_artifact, %old_configuration);
for my $row (@old) {
  if ($row->{kind} eq "type") {
    my %mapped = %$row;
    $mapped{consumer_path} = mapped_path($mapped{consumer_path});
    $mapped{consumer_path} =
      owner_namespace_path($mapped{consumer_owner}, $mapped{consumer_path});
    $mapped{provider_source} = mapped_path($mapped{provider_source});
    $mapped{consumer_project} =
      project_for_path($mapped{consumer_path}, $mapped{consumer_project});
    $mapped{provider_project} =
      project_for_path($mapped{provider_source}, $mapped{provider_project});
    $mapped{provider_symbol} = normalize_symbol($mapped{provider_symbol});
    my $key = join("\t", @mapped{qw(consumer_owner consumer_project consumer_path
      provider_project provider_symbol provider_source)});
    $old_exact{$key} = \%mapped;
    my $policy_key = "$mapped{provider_project}\t$mapped{provider_symbol}";
    $symbol_policy{$policy_key}{$mapped{classification}} = $mapped{purpose};
  } elsif ($row->{kind} eq "artifact") {
    $old_artifact{$row->{provider_project}} = $row;
  } elsif ($row->{kind} eq "configuration") {
    $old_configuration{"$row->{consumer_project}\t$row->{provider_symbol}"} = $row;
  }
}

sub generated_symbol_restriction_allows {
  my ($project, $symbol) = @_;
  return 0 if hard_denied($project, $symbol);
  return $approved_node_symbol{$symbol} // 0
    if $project eq "node-diffusion";
  return $approved_observability_symbol{$symbol} // 0
    if $project eq "node-observability-api";
  return $approved_node_diagnostics_symbol{$symbol} // 0
    if $project eq "node-diagnostics";
  return $approved_n2c_staking_symbol{$symbol} // 0
    if $symbol =~
      /\Acom[.]zw3rk[.]bean[.]network[.]protocols[.]n2c[.]StakingLsqQueries(?:[.]|\z)/;
  return $approved_consensus_operator_symbol{$symbol} // 0
    if consensus_operator_family($symbol);
  return $approved_ledger_diagnostics_symbol{$symbol} // 0
    if ledger_diagnostics_family($symbol);
  return 1;
}

sub cross_source_symbol_is_supported {
  my ($project, $symbol) = @_;
  return 0 unless generated_symbol_restriction_allows($project, $symbol);
  my $identity = compiled_identity_for_symbol($symbol);
  return 1
    if defined($identity)
      && defined(reviewed_provider_family(
        $identity->{project}, $symbol, $identity->{source}));
  return 1
    if $fixture_mode
      && $project eq "ledger-conway"
      && $symbol eq "com.zw3rk.bean.ledger.conway.FixtureFactory";
  return 1
    if $project eq "node-diffusion"
      || $project eq "node-observability-api"
      || $project eq "node-diagnostics"
      || $approved_n2c_staking_symbol{$symbol}
      || $approved_consensus_operator_symbol{$symbol}
      || $approved_ledger_diagnostics_symbol{$symbol};
  return 0;
}

my $observation_header =
  "consumer_owner\tconsumer_project\tconsumer_path\tscope\tprovider_project"
  . "\tprovider_symbol\tprovider_source\tevidence";
open my $obs, "<:raw", $observations_path
  or fail("cannot read $observations_path: $!");
my $obs_head = <$obs>;
chomp $obs_head;
fail("bad observations header") unless $obs_head eq $observation_header;
my %observation;
while (my $line = <$obs>) {
  chomp $line;
  my @f = split(/\t/, $line, -1);
  next unless @f == 8 && $f[3] eq "production";
  $f[2] = owner_namespace_path($f[0], $f[2]);
  my $key = join("\t", @f[0,1,2,4,5,6]);
  $observation{$key}{fields} = [@f[0,1,2,4,5,6]];
  $observation{$key}{evidence}{$f[7]} = 1;
}
close $obs;

my @type;
my $type_index = 0;
for my $key (sort keys %observation) {
  my ($owner, $consumer_project, $consumer_path, $provider_project,
      $provider_symbol, $provider_source) = @{$observation{$key}{fields}};
  my $carried = $old_exact{$key};
  my $reviewed_family = reviewed_provider_family(
    $provider_project, $provider_symbol, $provider_source);
  my $reviewed_symbol_family =
    reviewed_provider_symbol_family($provider_symbol);
  my ($classification, $purpose, $artifact, $closure, $remediation, $status);
  if (hard_denied($provider_project, $provider_symbol)) {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("prohibited", "internal-implementation-not-api", "-",
       "compile+runtime;api-only-jdeps-enforced", "LEAN-05",
       "REMEDIATION-REQUIRED");
  } elsif ($provider_project eq "node-observability-api"
      && $approved_observability_symbol{$provider_symbol}) {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("proposed-supported", "neutral-observability-supported-seam",
       "project::node-observability-api\@0.0.1-SNAPSHOT",
       "compile+runtime;api-only-jdeps-enforced", "-", "PROPOSED");
  } elsif ($provider_project eq "node-observability-api") {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("adapter-needed", "new-unreviewed-observability-seam",
       "project::node-observability-api\@0.0.1-SNAPSHOT",
       "compile+runtime;api-only-jdeps-enforced", "PKG-07B",
       "REMEDIATION-REQUIRED");
  } elsif ($provider_project eq "network-protocols"
      && $approved_n2c_staking_symbol{$provider_symbol}) {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("proposed-supported", "n2c-staking-query-seam",
       "project::network-protocols\@0.0.1-SNAPSHOT",
       "compile+runtime;api-only-jdeps-enforced", "-", "PROPOSED");
  } elsif ($provider_project eq "node-diffusion"
      && $approved_n2n_follow_symbol{$provider_symbol}) {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("proposed-supported", "n2n-follow-seam",
       "project::node-diffusion\@0.0.1-SNAPSHOT",
       "compile+runtime;api-only-jdeps-enforced", "-", "PROPOSED");
  } elsif ($provider_project eq "node-diffusion"
      && $approved_node_symbol{$provider_symbol}) {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("proposed-supported", "relay-neutral-supported-seam",
       "project::node-diffusion\@0.0.1-SNAPSHOT",
       "compile+runtime;api-only-jdeps-enforced", "-", "PROPOSED");
  } elsif ($provider_project eq "node-diffusion") {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("adapter-needed", "new-unreviewed-node-seam",
       "project::node-diffusion\@0.0.1-SNAPSHOT",
       "compile+runtime;api-only-jdeps-enforced", "PKG-07B",
       "REMEDIATION-REQUIRED");
  } elsif ($provider_project eq "consensus"
      && $approved_consensus_operator_symbol{$provider_symbol}) {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("proposed-supported", "consensus-operator-seam",
       "project::consensus\@0.0.1-SNAPSHOT",
       "compile+runtime;api-only-jdeps-enforced", "-", "PROPOSED");
  } elsif ($provider_project eq "consensus"
      && consensus_operator_family($provider_symbol)) {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("adapter-needed", "new-unreviewed-consensus-operator-seam",
       "project::consensus\@0.0.1-SNAPSHOT",
       "compile+runtime;api-only-jdeps-enforced", "PKG-07B",
       "REMEDIATION-REQUIRED");
  } elsif ($provider_project eq "ledger-conway"
      && $approved_ledger_diagnostics_symbol{$provider_symbol}) {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("proposed-supported", "ledger-diagnostics-seam",
       "project::ledger-conway\@0.0.1-SNAPSHOT",
       "compile+runtime;api-only-jdeps-enforced", "-", "PROPOSED");
  } elsif ($provider_project eq "ledger-conway"
      && ledger_diagnostics_family($provider_symbol)) {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("adapter-needed", "new-unreviewed-ledger-diagnostics-seam",
       "project::ledger-conway\@0.0.1-SNAPSHOT",
       "compile+runtime;api-only-jdeps-enforced", "PKG-07B",
       "REMEDIATION-REQUIRED");
  } elsif (defined $reviewed_family) {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("proposed-supported", $reviewed_family->{purpose},
       "project::$provider_project\@0.0.1-SNAPSHOT",
       "compile+runtime;api-only-jdeps-enforced", "-", "PROPOSED");
  } elsif (defined $reviewed_symbol_family) {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("adapter-needed", "reviewed-provider-family-tuple-mismatch",
       "project::$provider_project\@0.0.1-SNAPSHOT",
       "compile+runtime;api-only-jdeps-enforced", "PKG-07B",
       "REMEDIATION-REQUIRED");
  } elsif ($provider_project eq "node-diagnostics"
      && $approved_node_diagnostics_symbol{$provider_symbol}) {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("proposed-supported", "node-diagnostics-facade",
       "project::node-diagnostics\@0.0.1-SNAPSHOT",
       "compile+runtime;api-only-jdeps-enforced", "-", "PROPOSED");
  } elsif ($provider_project eq "node-diagnostics") {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("adapter-needed", "node-diagnostics-internal-not-supported",
       "project::node-diagnostics\@0.0.1-SNAPSHOT",
       "compile+runtime;api-only-jdeps-enforced", "PKG-07B",
       "REMEDIATION-REQUIRED");
  } elsif ($provider_project eq "node-app") {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      ("prohibited", "internal-implementation-not-api", "-",
       "compile+runtime;api-only-jdeps-enforced", "LEAN-05",
       "REMEDIATION-REQUIRED");
  } elsif (defined $carried) {
    ($classification, $purpose, $artifact, $closure, $remediation, $status) =
      @{$carried}{qw(classification purpose artifact closure remediation status)};
    $remediation = "LEAN-05" if $remediation eq "LEAN-01";
  } else {
    my $policy = $symbol_policy{"$provider_project\t$provider_symbol"} // {};
    if (keys(%$policy) == 1) {
      ($classification) = keys %$policy;
      $purpose = $policy->{$classification};
      if ($classification eq "proposed-supported") {
        ($artifact, $closure, $remediation, $status) =
          ("project::$provider_project\@0.0.1-SNAPSHOT",
           "compile+runtime;api-only-jdeps-enforced", "-", "PROPOSED");
      } else {
        ($artifact, $closure, $remediation, $status) =
          ("project::$provider_project\@0.0.1-SNAPSHOT",
           "compile+runtime;api-only-jdeps-enforced", "PKG-07B",
           "REMEDIATION-REQUIRED");
      }
    } elsif ($provider_symbol =~
        /\Acom[.]zw3rk[.]bean[.]network[.]protocols[.]leios[.]/) {
      ($classification, $purpose, $artifact, $closure, $remediation, $status) =
        ("adapter-needed", "unfrozen-leios-seam",
         "project::$provider_project\@0.0.1-SNAPSHOT",
         "compile+runtime;api-only-jdeps-enforced", "PKG-14",
         "REMEDIATION-REQUIRED");
    } else {
      ($classification, $purpose, $artifact, $closure, $remediation, $status) =
        ("adapter-needed", "new-unreviewed-seam",
         "project::$provider_project\@0.0.1-SNAPSHOT",
         "compile+runtime;api-only-jdeps-enforced", "PKG-07B",
         "REMEDIATION-REQUIRED");
    }
  }
  ++$type_index;
  push @type, {
    id => sprintf("API-%s-%04d", $epoch, $type_index), kind => "type", base => $base,
    consumer_owner => $owner, consumer_project => $consumer_project,
    consumer_path => $consumer_path, provider_project => $provider_project,
    provider_symbol => $provider_symbol, provider_source => $provider_source,
    classification => $classification, purpose => $purpose, artifact => $artifact,
    compatibility => "lockstep-0.x", closure => $closure,
    evidence => join("+", sort keys %{$observation{$key}{evidence}}),
    remediation => $remediation, decision => "D-02A", status => $status,
  };
}

my @rows;
push @rows, @type;

# Artifact rows are exact derivatives of the regenerated type census.
my (%provider_consumers, %provider_owners);
for my $row (@type) {
  $provider_consumers{$row->{provider_project}}{$row->{consumer_project}} = 1;
  $provider_owners{$row->{provider_project}}{$row->{consumer_owner}} = 1;
}
for my $project (sort keys %provider_consumers) {
  my $old_row = $old_artifact{$project};
  my %row = defined($old_row) ? %$old_row : ();
  @row{qw(id kind base consumer_owner consumer_project consumer_path
    provider_project provider_symbol provider_source classification purpose
    artifact compatibility closure evidence remediation decision status)} = (
      "ARTIFACT-" . uc($project =~ s/-/./gr), "artifact", $base,
      join("+", sort keys %{$provider_owners{$project}}),
      join("+", sort keys %{$provider_consumers{$project}}), "-", $project,
      "candidate-artifact", "$project/build.gradle.kts",
      ($project eq "node-diffusion" || $project eq "node-observability-api"
          || $project eq "node-diagnostics")
        ? "proposed-supported"
        : $project eq "node-app" ? "prohibited"
        : defined($old_row) ? $old_row->{classification} : "adapter-needed",
      "provider-artifact-budget",
      $project eq "node-app" ? "-" : "project::$project\@0.0.1-SNAPSHOT",
      "lockstep-0.x", "api+runtime;resolved-not-machine-verified",
      "type-row-derived",
      ($project eq "node-diffusion" || $project eq "node-observability-api"
          || $project eq "node-diagnostics") ? "-"
        : $project eq "node-app" ? "LEAN-05"
        : defined($old_row) ? $old_row->{remediation} : "PKG-16B",
      "D-02A",
      $project eq "node-app" ? "REMEDIATION-REQUIRED" : "BLOCKED-D06");
  push @rows, \%row;
}

# Exact configuration inventory at the refresh base.
my $layers = git_bytes("show", "$base:config/architecture/module-layers.tsv");
open my $layer_fh, "<", \$layers or fail("cannot parse module layers");
<$layer_fh>;
my (%downstream, %declared_downstream, %project_owner);
while (my $line = <$layer_fh>) {
  chomp $line;
  my @f = split(/\t/, $line, -1);
  $project_owner{$f[0]} = $f[2] if @f == 9;
  if (@f == 9 && ($f[2] eq "kalxas" || $f[2] eq "bitgongjakso")) {
    $downstream{$f[0]} = $f[2];
    $declared_downstream{$f[0]} = $f[2];
  }
}
close $layer_fh;
for my $row (@type) {
  my $owner = $row->{consumer_owner};
  next unless $owner eq "kalxas" || $owner eq "bitgongjakso";
  my $project = $row->{consumer_project};
  fail("conflicting downstream owner for $project")
    if defined($downstream{$project}) && $downstream{$project} ne $owner;
  $downstream{$project} = $owner;
}
my (%cross_owner_test_edge, %main_api_edge);
if ($epoch eq "R12") {
  my $dependency_graph = slurp($dependency_graph_path);
  for my $line (split(/\n/, $dependency_graph)) {
    if ($line =~ /\AMAIN\t([^\t]+)\tapi\t([^\t]+)\z/) {
      $main_api_edge{"$1\t$2"} = 1;
      next;
    }
    next unless $line =~ /\ATEST\t([^\t]+)\t([^\t]+)\t([^\t]+)\z/;
    my ($consumer, $configuration, $provider) = ($1, $2, $3);
    fail("declared test edge names an unclassified consumer: $consumer")
      unless defined $project_owner{$consumer};
    fail("declared test edge names an unclassified provider: $provider")
      unless defined $project_owner{$provider};
    next if $project_owner{$consumer} eq $project_owner{$provider};
    $cross_owner_test_edge{$consumer}{"$configuration:$provider"} = 1;
  }
}
my $pkg07c2_live =
  $cross_owner_test_edge{"tx-fuzzer"}{
    "integrationTestImplementation:node-app"
  } // 0;

sub has_verified_external_node_distribution {
  my ($project) = @_;
  my $build = git_bytes("show", "$base:$project/build.gradle.kts");
  return $build =~
      /register\s*<\s*JvmTestSuite\s*>\s*\(\s*"distributionTest"\s*\)/
    && $build =~
      /tasks[.]named\s*<\s*Test\s*>\s*\(\s*"distributionTest"\s*\)/
    && $build =~
      /providers[.]gradleProperty\s*\(\s*"nodeDistribution"\s*\)/
    && $build =~
      /systemProperty\s*\(\s*"cardano[.]bean[.]node[.]distribution"\s*,/
    && $build =~ /resolve\s*\(\s*"bin\/cardano-bean"\s*\)[.]isFile/;
}

my %configuration_purpose = (
  annotationProcessor => "production-annotation-processor",
  compileClasspath => "production-compile",
  runtimeClasspath => "production-runtime",
  "test-family" => "test+propertyTest+integrationTest",
);
for my $project (sort keys %downstream) {
  for my $configuration (sort keys %configuration_purpose) {
    my $old_row = $old_configuration{"$project\t$configuration"};
    my $owner = $downstream{$project};
    my $evidence =
      $configuration eq "test-family"
        ? ($epoch eq "R10"
          ? ($project eq "tx-fuzzer"
            ? "integrationTestImplementation:node-app"
            : "no-declared-cross-owner-test-edge")
          : do {
            my @edge =
              sort keys %{$cross_owner_test_edge{$project} // {}};
            @edge
              ? "declared-cross-owner-test-edges:" . join(",", @edge)
              : has_verified_external_node_distribution($project)
                ? "external-verified-node-distribution:distributionTest;"
                  . "no-declared-cross-owner-test-edge"
                : "no-declared-cross-owner-test-edge";
          })
        : "build-script+java-conventions";
    my $remediation =
      $owner eq "kalxas"
        ? "PKG-16C"
        : ($project eq "tx-fuzzer" && $configuration eq "test-family"
            && ($epoch eq "R10" || $pkg07c2_live)
          ? "PKG-07C2,PKG-16D" : "PKG-16D");
    push @rows, {
      id => "CONFIG-" . uc($project =~ s/-/./gr) . "-"
        . uc($configuration =~ s/Classpath/CLASSPATH/r),
      kind => "configuration", base => $base, consumer_owner => $owner,
      consumer_project => $project, consumer_path => "$project/build.gradle.kts",
      provider_project => "gradle", provider_symbol => $configuration,
      provider_source => "$project/build.gradle.kts",
      classification => "overapproximation",
      purpose => $configuration_purpose{$configuration}, artifact => "-",
      compatibility => "lockstep-0.x",
      closure => "declared-current;resolved-not-machine-verified",
      evidence => $evidence, remediation => $remediation, decision => "D-02A",
      status => "OVERAPPROXIMATION",
    };
  }
}

# Preserve exact API closure/native rows, mapped to the new tree. An API closure remains live only
# while a regenerated proposed-supported type reaches its provider source; carrying a closure after
# the last such use disappears would reopen a retired source shell. Service rows are regenerated
# below because the current base retains the exact versioned tip provider seam.
my %live_proposed_provider_source = map {
  join("\t", @{$_}{qw(provider_project provider_source)}) => 1
} grep { $_->{classification} eq "proposed-supported" } @type;
my %classified_symbol = map { $_->{provider_symbol} => 1 } @type;
my %proposed_classified_symbol = map {
  $_->{provider_symbol} => 1
} grep {
  $_->{classification} eq "proposed-supported"
} @type;
for my $old_row (@old) {
  next unless $old_row->{kind} eq "native"
    || ($old_row->{kind} eq "closure" && $old_row->{id} ne "CLOSURE-CURRENT");
  next if $old_row->{kind} eq "closure"
    && $old_row->{id} =~ /\ACLOSURE-R[0-9]+-NODE-/;
  next if $old_row->{id} eq "NATIVE-NODE.DIFFUSION";
  my %row = %$old_row;
  $row{base} = $base;
  $row{consumer_path} = mapped_path($row{consumer_path});
  $row{provider_source} = mapped_path($row{provider_source});
  $row{consumer_project} = project_for_path($row{consumer_path}, $row{consumer_project});
  $row{provider_project} = project_for_path($row{provider_source}, $row{provider_project});
  $row{provider_symbol} = normalize_symbol($row{provider_symbol});
  next if $row{provider_project} eq "node-app"
    && $row{kind} eq "closure"
    && $row{purpose} =~ /\Aapi-/;
  next if $row{kind} eq "closure"
    && $row{purpose} =~ /\Aapi-/
    && !$live_proposed_provider_source{
      join("\t", @row{qw(provider_project provider_source)})
    };
  $classified_symbol{$row{provider_symbol}} = 1
    if $row{kind} eq "closure";
  $proposed_classified_symbol{$row{provider_symbol}} = 1
    if $row{kind} eq "closure"
      && $row{classification} eq "proposed-supported";
  push @rows, \%row;
}

push @rows, {
  id => "SERVICE-TIP.EVENT.V1", kind => "service", base => $base,
  consumer_owner => "zw3rk+bitgongjakso",
  consumer_project => "node-app+node-ops-forge",
  consumer_path =>
    "node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java",
  provider_project => "node-observability-api",
  provider_symbol =>
    "com.zw3rk.bean.observability.tip.TipEventSinkProviderV1",
  provider_source =>
    "node-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventSinkProviderV1.java",
  classification => "proposed-supported",
  purpose => "versioned-tip-service-loader",
  artifact => "project::node-observability-api\@0.0.1-SNAPSHOT",
  compatibility => "lockstep-0.x",
  closure => "META-INF/services+ServiceLoader",
  evidence => "base-source-scan+service-descriptor+provider-classpath-smoke",
  remediation => "-", decision => "D-02A", status => "PROPOSED",
};

if ($provider_consumers{"node-diffusion"}
    && grep {
      $_->{provider_project} eq "node-diffusion"
        && $_->{provider_symbol} eq "com.zw3rk.bean.node.ProcessMemory"
        && $_->{classification} eq "proposed-supported"
    } @type) {
  push @rows, {
    id => "NATIVE-NODE.DIFFUSION", kind => "native", base => $base,
    consumer_owner => join("+", sort keys %{$provider_owners{"node-diffusion"}}),
    consumer_project => "node-diffusion", consumer_path => "-",
    provider_project => "node-diffusion",
    provider_symbol => "macos-libproc+FFM",
    provider_source =>
      "node-diffusion/src/main/java/com/zw3rk/bean/node/ProcessMemory.java",
    classification => "required", purpose => "native-runtime-closure-manual",
    artifact => "project::node-diffusion\@0.0.1-SNAPSHOT",
    compatibility => "lockstep-0.x",
    closure => "macos-aarch64+macos-x86_64;linux-procfs-no-shared-library",
    evidence => "base-source-scan+libproc+FFM+enable-native-access",
    remediation => "PKG-16,PKG-16B", decision => "D-02A",
    status => "BLOCKED-D06",
  };
}

# Every generated nested class under a still-proposed top-level provider source is exact. Direct
# type rows are preserved equivalents; otherwise public classes become supported signature
# closure and private compiler products become current closure. This never promotes a source whose
# top-level symbol is not itself proposed.
sub top_symbol_for_source {
  my ($project, $source) = @_;
  fail("proposed-supported source is not a main Java source: $source")
    unless $source =~ m{\A\Q$project\E/src/main/java/(.+)[.]java\z};
  (my $symbol = $1) =~ s{/}{.}g;
  return $symbol;
}

my %compiled_symbol_identity;
my %compiled_symbol_project;
sub compiled_project_for_symbol {
  my ($symbol) = @_;
  return $compiled_symbol_project{$symbol}
    if exists $compiled_symbol_project{$symbol};
  my @part = split(/[.]/, $symbol);
  my %identity;
  for my $classes (sort glob("$root/*/build/classes/java/main")) {
    next unless -d $classes;
    for my $split (reverse 1 .. scalar(@part)) {
      my $top_relative = join("/", @part[0 .. $split - 1]);
      my $class_relative = $top_relative;
      $class_relative .= "\$" . join("\$", @part[$split .. $#part])
        if $split <= $#part;
      next unless -f "$classes/$class_relative.class";
      (my $project = $classes) =~ s{\A\Q$root/\E}{};
      $project =~ s{/build/classes/java/main\z}{};
      $identity{"$project\t$class_relative"} = {
        project => $project,
        source => "$project/src/main/java/$top_relative.java",
      };
    }
  }
  my @identity = sort keys %identity;
  return $compiled_symbol_project{$symbol} =
    @identity == 1
        && -f "$root/$identity{$identity[0]}->{source}"
      ? $identity{$identity[0]}->{project}
      : "";
}

sub compiled_identity_for_symbol {
  my ($symbol) = @_;
  return $compiled_symbol_identity{$symbol}
    if exists $compiled_symbol_identity{$symbol};
  my @part = split(/[.]/, $symbol);
  my %identity;
  for my $classes (sort glob("$root/*/build/classes/java/main")) {
    next unless -d $classes;
    for my $split (reverse 1 .. scalar(@part)) {
      my $top_relative = join("/", @part[0 .. $split - 1]);
      my $class_relative = $top_relative;
      $class_relative .= "\$" . join("\$", @part[$split .. $#part])
        if $split <= $#part;
      my $class_file = "$classes/$class_relative.class";
      next unless -f $class_file;
      (my $project = $classes) =~ s{\A\Q$root/\E}{};
      $project =~ s{/build/classes/java/main\z}{};
      my $source = "$project/src/main/java/$top_relative.java";
      my $key = join("\t", $project, $source, $class_file);
      $identity{$key} = {
        project => $project,
        source => $source,
        class_file => $class_file,
        nested => $split <= $#part ? 1 : 0,
      };
    }
  }
  my @identity = map { $identity{$_} } sort keys %identity;
  return $compiled_symbol_identity{$symbol} =
    @identity == 1 && -f "$root/$identity[0]->{source}"
      ? $identity[0]
      : undef;
}

my %public_api_dependency;
sub public_api_dependencies {
  my ($source, $symbol, $class_file, $description) = @_;
  return @{$public_api_dependency{$class_file}}
    if exists $public_api_dependency{$class_file};
  my %dependency;
  open my $jdeps, "-|", "jdeps", "--api-only", "-verbose:class",
    "-filter:none", $class_file
    or fail("cannot run jdeps --api-only for $symbol: $!");
  while (my $line = <$jdeps>) {
    next unless $line =~
      /^\s+\S+\s+->\s+(com[.]zw3rk[.]bean[.]\S+)/;
    (my $dependency = $1) =~ s/\$/./g;
    next if $dependency eq $symbol;
    fail("$description leaks hard-denied signature: $symbol -> $dependency")
      if hard_denied("-", $dependency);
    $dependency{$dependency} = 1;
    my ($source_project) = split(m{/}, $source, 2);
    my $reviewed_family =
      $reviewed_provider_family_by_source{"$source_project\t$source"};
    if (defined($reviewed_family)
        && $dependency =~ /\Acom[.]zw3rk[.]bean[.]/
        && $dependency ne $reviewed_family->{top}
        && index($dependency, "$reviewed_family->{top}.") != 0) {
      my $identity = compiled_identity_for_symbol($dependency);
      my $dependency_family = defined($identity)
        ? reviewed_provider_family(
            $identity->{project}, $dependency, $identity->{source})
        : undef;
      fail("reviewed provider family leaks an unreviewed Bean signature: "
          . "$symbol -> $dependency")
        unless defined $dependency_family;
    }
  }
  close $jdeps or fail("jdeps --api-only failed for $symbol");
  $public_api_dependency{$class_file} = [sort keys %dependency];
  return @{$public_api_dependency{$class_file}};
}

my (%closure_source, %closure_seed, %whole_source_closure);
for my $row (@rows) {
  next unless $row->{classification} eq "proposed-supported"
    && ($row->{kind} eq "type"
      || ($row->{kind} eq "closure"
        && ($row->{purpose} eq "api-provider-signature"
          || $row->{purpose} eq "api-nested-signature")));
  my $top_symbol =
    top_symbol_for_source($row->{provider_project}, $row->{provider_source});
  fail("proposed provider symbol is outside its exact source family: "
      . "$row->{provider_symbol}")
    unless $row->{provider_symbol} eq $top_symbol
      || index($row->{provider_symbol}, "$top_symbol.") == 0;
  fail("conflicting projects for proposed provider source: $row->{provider_source}")
    if exists($closure_source{$row->{provider_source}})
      && $closure_source{$row->{provider_source}} ne $row->{provider_project};
  $closure_source{$row->{provider_source}} = $row->{provider_project};
  $closure_seed{$row->{provider_source}}{$row->{provider_symbol}} = 1;
  $whole_source_closure{$row->{provider_source}} = 1
    if $row->{kind} eq "type"
      && $row->{provider_symbol} eq $top_symbol;
}
if (!$fixture_mode) {
  for my $symbol (sort keys %approved_node_diagnostics_symbol) {
    my ($top_symbol) =
      $symbol =~
        /\A(com[.]zw3rk[.]bean[.]diagnostics[.][A-Z][A-Za-z0-9]*)/;
    fail("cannot map supported diagnostics symbol to a facade source: $symbol")
      unless defined $top_symbol;
    (my $simple = $top_symbol) =~ s/.*[.]//;
    my $source =
      "node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/$simple.java";
    $closure_source{$source} = "node-diagnostics";
    $closure_seed{$source}{$symbol} = 1;
    $whole_source_closure{$source} = 1;
  }
}
my $closure_index = 0;
my (@closure_source_pending, %closure_source_queued, %closure_symbol_visited,
    %whole_source_inventory_done);
sub enqueue_closure_source {
  my ($source) = @_;
  return if $closure_source_queued{$source};
  push @closure_source_pending, $source;
  @closure_source_pending = sort @closure_source_pending;
  $closure_source_queued{$source} = 1;
}
enqueue_closure_source($_) for sort keys %closure_source;
while (@closure_source_pending) {
  my $source = shift @closure_source_pending;
  delete $closure_source_queued{$source};
  my $project = $closure_source{$source};
  (my $relative = $source) =~ s{\A\Q$project\E/src/main/java/}{};
  $relative =~ s/[.]java\z//;
  my $top_class = "$root/$project/build/classes/java/main/$relative.class";
  next if $fixture_mode && !-f $top_class;
  fail("missing compiled class for $source") unless -f $top_class;
  my $top_symbol = top_symbol_for_source($project, $source);
  my $reviewed_family =
    $reviewed_provider_family_by_source{"$project\t$source"};
  if (defined $reviewed_family) {
    public_api_dependencies(
      $source, $reviewed_family->{top}, $top_class,
      "reviewed provider family");
  }
  (my $glob = $top_class) =~ s/[.]class\z/\$*.class/;
  my (%class_file, %class_declared_public, %class_public);
  for my $candidate ($top_class, sort glob($glob)) {
    (my $class_relative = $candidate) =~
      s{\A\Q$root/$project/build/classes/java/main/\E}{};
    $class_relative =~ s/[.]class\z//;
    (my $symbol = $class_relative) =~ s{/}{.}g;
    $symbol =~ s/\$/./g;
    $class_file{$symbol} = $candidate;
    open my $javap, "-|", "javap", "-p", $candidate
      or fail("cannot javap $candidate");
    my $declaration = do { local $/; <$javap> };
    close $javap or fail("javap failed for $candidate");
    $class_declared_public{$symbol} =
      $declaration =~ /(?:\A|\n)public\s+(?:(?:static|final|sealed|abstract)\s+)*
        (?:class|interface|record|enum)\s+/x ? 1 : 0;
  }
  for my $symbol (sort keys %class_file) {
    my $effective_public = $class_declared_public{$symbol};
    my $enclosing = $symbol;
    while ($effective_public && $enclosing ne $top_symbol) {
      $enclosing =~ s/[.][^.]+\z//;
      $effective_public = $class_declared_public{$enclosing} // 0;
    }
    $class_public{$symbol} = $effective_public ? 1 : 0;
  }

  # Start at the exact proposed symbols, not at their source shell. Recursively close only
  # provider-owned DTOs that their public signatures reach. A consumer's adapter-needed row for
  # the same symbol remains intact; this closure describes the provider API, not that consumer.
  # A signature may reach a second source in the same project, so those exact sources join this
  # deterministic worklist without promoting their source shells or unrelated siblings.
  my @pending =
    sort grep { !$closure_symbol_visited{"$source\t$_"} }
      keys %{$closure_seed{$source} // {}};
  while (@pending) {
    my $symbol = shift @pending;
    next if $closure_symbol_visited{"$source\t$symbol"}++;
    fail("proposed provider API lacks its exact compiled class: $symbol")
      unless exists $class_file{$symbol};
    fail("proposed provider API is not public: $symbol")
      unless $class_public{$symbol};
    fail("generated nested API is hard-denied: $symbol")
      if hard_denied($project, $symbol);
    for my $dependency (public_api_dependencies(
        $source, $symbol, $class_file{$symbol}, "generated nested API")) {
      next if $dependency eq $symbol;
      if (exists $class_file{$dependency}
          && index($dependency, "$top_symbol.") == 0) {
        fail("reachable provider API is not public: $symbol -> $dependency")
          unless $class_public{$dependency};
        fail("generated nested API is not an approved supported seam: "
            . "$symbol -> $dependency")
          unless generated_symbol_restriction_allows($project, $dependency);
        if (!$proposed_classified_symbol{$dependency}) {
          ++$closure_index;
          push @rows, {
            id => sprintf("CLOSURE-%s-NODE-%03d", $epoch, $closure_index),
            kind => "closure", base => $base, consumer_owner => "zw3rk",
            consumer_project => $project, consumer_path => $source,
            provider_project => $project, provider_symbol => $dependency,
            provider_source => $source, classification => "proposed-supported",
            purpose => "api-nested-signature",
            artifact => "project::$project\@0.0.1-SNAPSHOT",
            compatibility => "lockstep-0.x", closure => "api-only-jdeps-enforced",
            evidence => "public-generated-nested+jdeps-api-only-exact-class",
            remediation => "-", decision => "D-02A", status => "PROPOSED",
          };
          $classified_symbol{$dependency} = 1;
          $proposed_classified_symbol{$dependency} = 1;
        }
        $closure_seed{$source}{$dependency} = 1;
        push @pending, $dependency
          unless $closure_symbol_visited{"$source\t$dependency"};
        @pending = sort @pending;
        next;
      }
      my $identity = compiled_identity_for_symbol($dependency);
      fail("generated nested API has ambiguous, unresolved, or sourceless signature: "
          . "$symbol -> $dependency")
        unless defined($identity);
      my $dependency_project = $identity->{project};
      next if $main_api_edge{"$project\t$dependency_project"};
      if ($dependency_project eq $project) {
        fail("generated provider API is not an approved supported seam: "
            . "$symbol -> $dependency")
          unless $proposed_classified_symbol{$dependency}
            || cross_source_symbol_is_supported($project, $dependency);
        my $dependency_source = $identity->{source};
        fail("conflicting projects for proposed provider source: $dependency_source")
          if exists($closure_source{$dependency_source})
            && $closure_source{$dependency_source} ne $project;
        if (!$proposed_classified_symbol{$dependency}) {
          ++$closure_index;
          my $nested = $identity->{nested};
          push @rows, {
            id => sprintf("CLOSURE-%s-NODE-%03d", $epoch, $closure_index),
            kind => "closure", base => $base, consumer_owner => "zw3rk",
            consumer_project => $project, consumer_path => $dependency_source,
            provider_project => $project, provider_symbol => $dependency,
            provider_source => $dependency_source,
            classification => "proposed-supported",
            purpose => $nested ? "api-nested-signature" : "api-provider-signature",
            artifact => "project::$project\@0.0.1-SNAPSHOT",
            compatibility => "lockstep-0.x", closure => "api-only-jdeps-enforced",
            evidence => $nested
              ? "public-generated-nested+jdeps-api-only-exact-class"
              : "jdeps-api-only-exact-class",
            remediation => "-", decision => "D-02A", status => "PROPOSED",
          };
          $classified_symbol{$dependency} = 1;
          $proposed_classified_symbol{$dependency} = 1;
        }
        $closure_source{$dependency_source} = $project;
        $closure_seed{$dependency_source}{$dependency} = 1;
        enqueue_closure_source($dependency_source)
          unless $closure_symbol_visited{"$dependency_source\t$dependency"};
        next;
      }
      fail("generated nested API leaks foreign/unclassified signature: "
          . "$symbol -> $dependency")
        unless $proposed_classified_symbol{$dependency};
    }
  }

  # A proposed top-level symbol retains the established whole-source inventory. A nested-only seed
  # deliberately does not: its enclosing shell and unrelated public siblings stay unproposed.
  next unless $whole_source_closure{$source}
    && !$whole_source_inventory_done{$source}++;
  for my $class_file (sort glob($glob)) {
    (my $class_relative = $class_file) =~
      s{\A\Q$root/$project/build/classes/java/main/\E}{};
    $class_relative =~ s/[.]class\z//;
    (my $symbol = $class_relative) =~ s{/}{.}g;
    $symbol =~ s/\$/./g;
    my $public = $class_public{$symbol};
    my $already_classified = $classified_symbol{$symbol};
    my $proposed_public =
      $public
        && (!$already_classified || $proposed_classified_symbol{$symbol});
    if ($proposed_public) {
      fail("generated nested API is hard-denied: $symbol")
        if hard_denied($project, $symbol);
      public_api_dependencies(
        $source, $symbol, $class_file, "generated nested API");
    }
    next if $already_classified;
    fail("unapproved public $project API closure: $symbol")
      if $public
        && (($project eq "node-diffusion" && !$approved_node_symbol{$symbol})
          || ($project eq "node-diagnostics"
            && !$approved_node_diagnostics_symbol{$symbol}));
    fail("unapproved internal node-diffusion API closure: $symbol")
      if !$public
        && $project eq "node-diffusion"
        && !$approved_internal_node_symbol{$symbol};
    ++$closure_index;
    push @rows, {
      id => sprintf("CLOSURE-%s-NODE-%03d", $epoch, $closure_index),
      kind => "closure", base => $base, consumer_owner => "zw3rk",
      consumer_project => $project, consumer_path => $source,
      provider_project => $project, provider_symbol => $symbol,
      provider_source => $source,
      classification => $public ? "proposed-supported" : "current-closure",
      purpose => $public ? "api-nested-signature" : "api-nested-internal",
      artifact => $public ? "project::$project\@0.0.1-SNAPSHOT" : "-",
      compatibility => "lockstep-0.x", closure => "api-only-jdeps-enforced",
      evidence => $public
        ? "public-generated-nested+jdeps-api-only-exact-class"
        : "nonpublic-generated-nested+jdeps-api-only-exact-class",
      remediation => "-", decision => "D-02A", status => "PROPOSED",
    };
  }
}

my $settings_hash = sha256_hex(git_bytes("show", "$base:settings.gradle.kts"));
my $ls_tree = git_bytes("ls-tree", "-r", $base);
my @build_rows = grep {
  my (undef, $path) = split(/\t/, $_, 2);
  defined($path) && $path =~ m{(?:\A|/)build[.]gradle[.]kts\z}
} split(/\n/, $ls_tree);
my $build_hash = sha256_hex(join("\n", @build_rows) . "\n");
push @rows, {
  id => "CLOSURE-CURRENT", kind => "closure", base => $base,
  consumer_owner => "-", consumer_project => "-", consumer_path => "-",
  provider_project => "gradle", provider_symbol => "all-resolvable-configurations",
  provider_source => "settings.gradle.kts", classification => "overapproximation",
  purpose => "declared-only-resolved-not-measured", artifact => "-",
  compatibility => "lockstep-0.x",
  closure => "compile+runtime+compileOnly+runtimeOnly+annotationProcessor+test+propertyTest+integrationTest",
  evidence => "settings-sha256:$settings_hash;build-tree-sha256:$build_hash",
  remediation => $epoch eq "R10" || $pkg07c2_live
    ? "PKG-07C2,PKG-16C,PKG-16D"
    : "PKG-16C,PKG-16D",
  decision => "D-02A",
  status => "OVERAPPROXIMATION",
};

my %application;
for my $project (sort keys %declared_downstream) {
  my $build_path = "$project/build.gradle.kts";
  my $build = git_bytes("show", "$base:$build_path");
  $application{$declared_downstream{$project}}{$project} = 1
    if $build =~ /(?:\A|\n)[ \t]*(?:application|id[ \t]*\([ \t]*["']application["'][ \t]*\))[ \t]*(?:\n|\z)/;
}
my @bitgong_application = sort keys %{$application{bitgongjakso} // {}};
my @kalxas_application = sort keys %{$application{kalxas} // {}};
fail("refresh base has no Bitgongjakso application distribution")
  unless @bitgong_application;
fail("refresh base has no Kalxas application distribution")
  unless @kalxas_application;
my $bitgong_distribution_remediation =
  (grep { $_ eq "benchmark" || $_ eq "node-app" } @bitgong_application)
    ? "LEAN-05,PKG-16D" : "PKG-16D";
my $kalxas_distribution_remediation = "PKG-16C";

push @rows, {
  id => "DIST-BITGONG", kind => "distribution", base => $base,
  consumer_owner => "bitgongjakso",
  consumer_project => join("+", @bitgong_application),
  consumer_path => "-", provider_project => "gradle",
  provider_symbol => "application+installDist+JavaExec", provider_source => "-",
  classification => "overapproximation",
  purpose => "inventory-not-path-sliced-closure", artifact => "-",
  compatibility => "lockstep-0.x",
  closure => "runtimeClasspath+applicationDefaultJvmArgs+native-access",
  evidence => "$epoch_lower-committed-application-plugin-inventory",
  remediation => $bitgong_distribution_remediation,
  decision => "D-02A", status => "OVERAPPROXIMATION",
};
push @rows, {
  id => "DIST-KALXAS", kind => "distribution", base => $base,
  consumer_owner => "kalxas",
  consumer_project => join("+", @kalxas_application),
  consumer_path => "-", provider_project => "gradle",
  provider_symbol => "application+installDist+JavaExec", provider_source => "-",
  classification => "overapproximation", purpose => "destination-closure-not-measured",
  artifact => "-", compatibility => "lockstep-0.x",
  closure => "runtimeClasspath+applicationDefaultJvmArgs+native-access",
  evidence => "$epoch_lower-committed-application-plugin-inventory",
  remediation => $kalxas_distribution_remediation,
  decision => "D-02A",
  status => "OVERAPPROXIMATION",
};

my %meta_path = (
  "kalxas-sha256" => "config/architecture/kalxas-extraction.paths",
  "bitgong-sha256" => "config/architecture/bitgongjakso-extraction.paths",
  "zw3rk-sha256" => "config/architecture/zw3rk-bean-retained.paths",
  "layers-sha256" => "config/architecture/module-layers.tsv",
);
my @meta_evidence;
for my $name (sort keys %meta_path) {
  push @meta_evidence, "$name:"
    . sha256_hex(git_bytes("show", "$base:$meta_path{$name}"));
}
push @rows, {
  id => "META-BASE", kind => "meta", base => $base,
  consumer_owner => "-", consumer_project => "-", consumer_path => "-",
  provider_project => "-", provider_symbol => "-", provider_source => "-",
  classification => "proposal-only", purpose => "pinned-census", artifact => "-",
  compatibility => "lockstep-0.x", closure => "-",
  evidence => join(";", @meta_evidence), remediation => "PKG-07B",
  decision => "D-02A", status => "PROPOSED",
};

my @lines = sort map { row_line($_) } @rows;
my %id;
my %line;
for my $row (@rows) {
  fail("duplicate generated id $row->{id}") if $id{$row->{id}}++;
}
for my $value (@lines) {
  fail("duplicate generated row") if $line{$value}++;
}
make_path(dirname($output_path));
open my $out, ">:raw", $output_path or fail("cannot write $output_path: $!");
print {$out} "$header\n", map { "$_\n" } @lines;
close $out or fail("cannot close $output_path: $!");
print "✓ refreshed proposal-only $epoch table: types=" . scalar(@type)
  . " rows=" . scalar(@rows) . " base=$base\n";
print "AUTHORITY PROPOSES_D02B_NOT_ACCEPTED\n";
PERL
}

generate_table "$PREVIOUS" "$TMP/observations-1.tsv" "$OUTPUT"

if [[ -z "$EFFECTIVE_OBSERVATIONS_INPUT" ]]; then
  current_observations="$TMP/observations-1.tsv"
  fixed_point=0
  for iteration in 1 2 3; do
    BEAN_SUPPORTED_API_TABLE="$OUTPUT" \
      "$EVIDENCE_CHECKER" --epoch "$EPOCH" --emit-observations \
      --observations-base "$BASE" "$EVIDENCE_ROOT" \
      >"$TMP/observations-next-1.tsv"
    BEAN_SUPPORTED_API_TABLE="$OUTPUT" \
      "$EVIDENCE_CHECKER" --epoch "$EPOCH" --emit-observations \
      --observations-base "$BASE" "$EVIDENCE_ROOT" \
      >"$TMP/observations-next-2.tsv"
    cmp -s "$TMP/observations-next-1.tsv" "$TMP/observations-next-2.tsv" || {
      printf '✗ enriched observation extraction is not byte-identical\n' >&2
      exit 1
    }
    if cmp -s "$current_observations" "$TMP/observations-next-1.tsv"; then
      fixed_point=1
      current_observations="$TMP/observations-next-1.tsv"
      break
    fi
    next_table="$TMP/table-next-$iteration.tsv"
    generate_table "$OUTPUT" "$TMP/observations-next-1.tsv" "$next_table" \
      >/dev/null
    cp "$next_table" "$OUTPUT"
    cp "$TMP/observations-next-1.tsv" "$TMP/observations-current.tsv"
    current_observations="$TMP/observations-current.tsv"
  done
  [[ "$fixed_point" -eq 1 ]] || {
    printf '✗ supported-API refresh did not reach an observation fixed point\n' >&2
    exit 1
  }
else
  current_observations="$TMP/observations-1.tsv"
fi
if [[ -n "$EFFECTIVE_OBSERVATIONS_INPUT" ]]; then
  BEAN_SUPPORTED_API_TABLE="$OUTPUT" \
    BEAN_SUPPORTED_API_OBSERVATIONS="$current_observations" \
    BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" \
    "$EVIDENCE_CHECKER" --epoch "$EPOCH" "$EVIDENCE_ROOT" >/dev/null
else
  BEAN_SUPPORTED_API_TABLE="$OUTPUT" \
    "$EVIDENCE_CHECKER" --epoch "$EPOCH" \
    --validate-generated "$GENERATED_MANIFEST" "$EVIDENCE_ROOT" >/dev/null
fi
if [[ -n "$OBSERVATIONS_OUTPUT" ]]; then
  cp "$current_observations" "$OBSERVATIONS_OUTPUT"
fi

if [[ "$EPOCH" == R12 && "$FIXTURE_MODE" -eq 0 ]]; then
  verify_exact_evidence_postbuild
  cd ..
  verify_temp_root_binding
  TMP=.
fi
if [[ "$EPOCH" == R12 ]]; then
  publish_pair_no_clobber
fi

printf '✓ observation extraction byte-identical; table written: %s\n' \
  "$REQUESTED_OUTPUT"
printf 'AUTHORITY PROPOSES_D02B_NOT_ACCEPTED\n'
