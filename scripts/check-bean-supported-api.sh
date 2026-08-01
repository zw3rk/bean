#!/usr/bin/env bash
# ADR-0040 / PKG-07 — census the proposed, explicitly non-final zw3rk Java surface.
set -euo pipefail

EVIDENCE_TMP=
EVIDENCE_TMP_IDENTITY=
R10_BASE=046d173cf97b72c10dcc4f87fc44eef93a166cfc
SOURCE_ROOT=
INVOCATION_CWD=$(pwd -P)
cleanup_evidence() {
  [[ -n "$EVIDENCE_TMP" && -n "$EVIDENCE_TMP_IDENTITY" ]] || return 0
  [[ -n "$SOURCE_ROOT" ]] && cd "$SOURCE_ROOT" 2>/dev/null || return 0
  if ! perl - "$EVIDENCE_TMP" "$EVIDENCE_TMP_IDENTITY" \
    "${GENERATED_EVIDENCE_ABSOLUTE_ROOT:-}" \
    "${GENERATED_EVIDENCE_IDENTITY:-}" <<'PERL_CLEANUP'
use strict;
use warnings;
use File::Path qw(remove_tree);
my ($temporary, $expected, $evidence_root, $evidence_expected) = @ARGV;
sub identity {
  my ($path) = @_;
  my @stat = lstat($path);
  return unless @stat;
  return "$stat[0]:$stat[1]";
}
sub quarantine {
  warn "⚠ R12 checker cleanup quarantined private evidence: $_[0]\n";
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
for my $entry (@entry) {
  my @stat = lstat($entry);
  quarantine("unknown or unsafe entry $entry")
    unless $entry eq "exact-base" && @stat && -d _ && !-l _
      && $evidence_root ne ""
      && (identity($entry) // "") eq $evidence_expected
      && (identity($evidence_root) // "") eq $evidence_expected;
}
if (grep { $_ eq "exact-base" } @entry) {
  my $error;
  remove_tree("exact-base", {safe => 0, error => \$error});
  quarantine("cannot remove exact evidence child")
    if ($error && @{$error}) || -e "exact-base" || -l "exact-base";
}
chdir("..") or quarantine("cannot bind temporary parent: $!");
quarantine("temporary root changed before removal")
  unless (identity($temporary) // "") eq $expected;
rmdir($temporary) or quarantine("cannot remove temporary root: $!");
PERL_CLEANUP
  then
    printf '⚠ R12 checker cleanup left quarantined evidence at %s\n' \
      "$EVIDENCE_TMP" >&2
  fi
}
cleanup_evidence_on_exit() {
  local cleanup_status=$?
  trap - EXIT
  cleanup_evidence
  exit "$cleanup_status"
}
trap cleanup_evidence_on_exit EXIT

directory_identity() {
  perl -e '
    my @identity = lstat($ARGV[0]);
    die "cannot bind real directory $ARGV[0]: $!\n"
      unless @identity && -d _ && !-l _;
    print "$identity[0]:$identity[1]\n";
  ' "$1"
}

table_recorded_base() {
  local table=$1
  perl -F'\t' -lane '
    BEGIN {
      $header = "id\tkind\tbase_sha\tconsumer_owner\tconsumer_project"
        . "\tconsumer_path\tprovider_project\tprovider_symbol\tprovider_source"
        . "\tclassification\tpurpose\tartifact\tcompatibility\tclosure"
        . "\tevidence\tremediation\tdecision\tstatus";
    }
    if ($. == 1) {
      die "✗ generated table has an invalid header\n" unless $_ eq $header;
      next;
    }
    die "✗ generated table has a malformed row\n" unless @F == 18;
    $base_sha{$F[2]} = 1;
    if ($F[1] eq "meta") {
      die "✗ generated table has multiple meta rows\n" if defined $base;
      $base = $F[2];
    }
    END {
      die "✗ generated table lacks one meta row\n" unless defined $base;
      die "✗ generated table has an invalid base SHA\n"
        unless $base =~ /\A[0-9a-f]{40}\z/;
      die "✗ generated table has mixed base SHAs\n"
        unless keys(%base_sha) == 1 && exists $base_sha{$base};
      print $base;
    }
  ' "$table"
}

fixture_wait_barrier() {
  local ready=$1
  local continue_path=$2
  [[ -n "$ready$continue_path" ]] || return 0
  perl - "$ready" "$continue_path" <<'PERL_BARRIER'
use strict;
use warnings;
use Fcntl qw(O_CREAT O_EXCL O_WRONLY);
my ($ready, $continue) = @ARGV;
die "✗ incomplete fixture evidence barrier\n"
  if $ready eq "" || $continue eq "";
sysopen my $ready_fh, $ready, O_WRONLY | O_CREAT | O_EXCL, 0600
  or die "✗ cannot create fixture evidence barrier $ready: $!\n";
print {$ready_fh} "ready\n"
  or die "✗ cannot write fixture evidence barrier $ready: $!\n";
close $ready_fh
  or die "✗ cannot close fixture evidence barrier $ready: $!\n";
for (1 .. 12000) {
  exit 0 if -f $continue;
  select undef, undef, undef, 0.01;
}
die "✗ fixture evidence barrier timed out\n";
PERL_BARRIER
}

usage() {
  cat <<'EOF'
usage: check-bean-supported-api.sh [--epoch R10|R12]
                                   [--require-remediated|--require-source-closed]
                                   [--emit-observations]
                                   [--observations-base COMMIT]
                                   [--validate-generated MANIFEST] [REPOSITORY]

The default mode validates the exact proposal census and permits explicitly recorded remediation.
The default epoch is the immutable R10 census. R12 must be selected explicitly.
--require-remediated rejects every adapter/prohibited/overapproximation row, but still grants no
D-02B, publication, source-cut, remote, or deployment authority.
--require-source-closed is R12-only. It rejects every type remediation and permits only the
artifact, native, configuration, distribution, and CLOSURE-CURRENT evidence deferrals. It validates
only the normal frozen table and grants no evidence, D-02B, publication, or source-cut authority.
--observations-base is a refresh-only input for --emit-observations. It extracts observations from
the named committed tree without relaxing the default pinned-census validation path.
--validate-generated is a refresh-only validation path. It applies the full real-census checks
while reading the exact intended post-refresh manifest from MANIFEST.
EOF
}

REQUIRE_REMEDIATED=0
REQUIRE_SOURCE_CLOSED=0
EMIT_OBSERVATIONS=0
OBSERVATIONS_BASE=
GENERATED_MANIFEST=
EPOCH=R10
ROOT_ARG=
FIXTURE_EVIDENCE_READY=
FIXTURE_EVIDENCE_CONTINUE=
while (($#)); do
  case "$1" in
    --epoch)
      shift
      (($#)) || {
        printf '✗ --epoch requires R10 or R12\n' >&2
        exit 2
      }
      EPOCH=$1
      ;;
    --require-remediated) REQUIRE_REMEDIATED=1 ;;
    --require-source-closed) REQUIRE_SOURCE_CLOSED=1 ;;
    --emit-observations) EMIT_OBSERVATIONS=1 ;;
    --observations-base)
      shift
      (($#)) || {
        printf '✗ --observations-base requires a commit\n' >&2
        exit 2
      }
      OBSERVATIONS_BASE=$1
      ;;
    --validate-generated)
      shift
      (($#)) || {
        printf '✗ --validate-generated requires a manifest\n' >&2
        exit 2
      }
      GENERATED_MANIFEST=$1
      ;;
    --fixture-evidence-barrier)
      shift
      FIXTURE_EVIDENCE_READY=${1-}
      shift
      FIXTURE_EVIDENCE_CONTINUE=${1-}
      ;;
    -h|--help) usage; exit 0 ;;
    -*) printf '✗ unknown option: %s\n' "$1" >&2; usage >&2; exit 2 ;;
    *)
      [[ -z "$ROOT_ARG" ]] || {
        printf '✗ only one repository argument is allowed\n' >&2
        exit 2
      }
      ROOT_ARG=$1
      ;;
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

if [[ "$REQUIRE_SOURCE_CLOSED" -eq 1 && "$EPOCH" != R12 ]]; then
  printf '✗ --require-source-closed requires --epoch R12\n' >&2
  exit 2
fi
if [[ "$REQUIRE_SOURCE_CLOSED" -eq 1 && "$REQUIRE_REMEDIATED" -eq 1 ]]; then
  printf '✗ --require-source-closed cannot be combined with --require-remediated\n' >&2
  exit 2
fi
if [[ "$REQUIRE_SOURCE_CLOSED" -eq 1 \
    && ("$EMIT_OBSERVATIONS" -eq 1 || -n "$OBSERVATIONS_BASE" \
      || -n "$GENERATED_MANIFEST") ]]; then
  printf '✗ --require-source-closed validates only the normal frozen table\n' >&2
  exit 2
fi
if [[ -n "$OBSERVATIONS_BASE" && "$EMIT_OBSERVATIONS" -ne 1 ]]; then
  printf '✗ --observations-base requires --emit-observations\n' >&2
  exit 2
fi
if [[ -n "$GENERATED_MANIFEST" && "$EMIT_OBSERVATIONS" -eq 1 ]]; then
  printf '✗ --validate-generated cannot emit observations\n' >&2
  exit 2
fi
if [[ -n "$GENERATED_MANIFEST" && -n "$OBSERVATIONS_BASE" ]]; then
  printf '✗ --validate-generated cannot use --observations-base\n' >&2
  exit 2
fi

if [[ -z "$ROOT_ARG" ]]; then
  ROOT_ARG=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
fi
ROOT=$(cd "$ROOT_ARG" && pwd -P)
SOURCE_ROOT=$ROOT

TABLE=${BEAN_SUPPORTED_API_TABLE:-"$ROOT/config/architecture/bean-supported-api.tsv"}
OBSERVATIONS=${BEAN_SUPPORTED_API_OBSERVATIONS:-}
FIXTURE_BASE=${BEAN_SUPPORTED_API_FIXTURE_BASE:-}
FIXTURE_CHANGED_PATHS=${BEAN_SUPPORTED_API_FIXTURE_CHANGED_PATHS:-}
FIXTURE_UNIVERSAL_BASE=${BEAN_SUPPORTED_API_FIXTURE_UNIVERSAL_BASE:-}
FIXTURE_UNIVERSAL_CURRENT=${BEAN_SUPPORTED_API_FIXTURE_UNIVERSAL_CURRENT:-}
FIXTURE_PROJECT_EDGES=${BEAN_SUPPORTED_API_FIXTURE_PROJECT_EDGES:-}
case "$TABLE" in /*) ;; *) TABLE="$INVOCATION_CWD/$TABLE" ;; esac
case "$OBSERVATIONS" in ""|/*) ;; *)
  OBSERVATIONS="$INVOCATION_CWD/$OBSERVATIONS"
  ;;
esac
case "$GENERATED_MANIFEST" in ""|/*) ;; *)
  GENERATED_MANIFEST="$INVOCATION_CWD/$GENERATED_MANIFEST"
  ;;
esac
case "$FIXTURE_UNIVERSAL_BASE" in ""|/*) ;; *)
  FIXTURE_UNIVERSAL_BASE="$INVOCATION_CWD/$FIXTURE_UNIVERSAL_BASE"
  ;;
esac
case "$FIXTURE_UNIVERSAL_CURRENT" in ""|/*) ;; *)
  FIXTURE_UNIVERSAL_CURRENT="$INVOCATION_CWD/$FIXTURE_UNIVERSAL_CURRENT"
  ;;
esac
case "$FIXTURE_EVIDENCE_READY" in ""|/*) ;; *)
  FIXTURE_EVIDENCE_READY="$INVOCATION_CWD/$FIXTURE_EVIDENCE_READY"
  ;;
esac
case "$FIXTURE_EVIDENCE_CONTINUE" in ""|/*) ;; *)
  FIXTURE_EVIDENCE_CONTINUE="$INVOCATION_CWD/$FIXTURE_EVIDENCE_CONTINUE"
  ;;
esac
if [[ -n "${BEAN_SUPPORTED_API_HERMETIC_SKIP_BYTECODE+x}" ]]; then
  printf '✗ BEAN_SUPPORTED_API_HERMETIC_SKIP_BYTECODE is forbidden\n' >&2
  exit 2
fi
if [[ -n "$GENERATED_MANIFEST" ]]; then
  [[ -z "$FIXTURE_BASE$FIXTURE_CHANGED_PATHS$FIXTURE_UNIVERSAL_BASE" \
      && -z "$FIXTURE_UNIVERSAL_CURRENT$FIXTURE_PROJECT_EDGES" ]] || {
    printf '✗ --validate-generated cannot use fixture-mode evidence\n' >&2
    exit 2
  }
  if [[ "$EPOCH" == R12 && -n "$OBSERVATIONS" ]]; then
    printf '✗ R12 --validate-generated does not accept caller observations\n' >&2
    exit 2
  fi
fi

if [[ -n "$FIXTURE_EVIDENCE_READY$FIXTURE_EVIDENCE_CONTINUE" ]]; then
  [[ -n "$GENERATED_MANIFEST" && "$EPOCH" == R12 ]] || {
    printf '✗ fixture evidence barrier requires R12 generated validation\n' >&2
    exit 2
  }
  evidence_marker=$(git -C "$ROOT" \
    show "HEAD:.bean-supported-api-synthetic-fixture" 2>/dev/null || true)
  [[ "$evidence_marker" == "bean-supported-api synthetic fixture v1" ]] || {
    printf '✗ fixture evidence barrier requires the committed fixture marker\n' >&2
    exit 2
  }
fi
GENERATED_EVIDENCE_ROOT=
GENERATED_EVIDENCE_BASE=
GENERATED_EVIDENCE_ABSOLUTE_ROOT=
GENERATED_EVIDENCE_IDENTITY=
GENERATED_EVIDENCE_ALLOWED_IGNORED=
GENERATED_TABLE_BASE=
verify_generated_temp_binding() {
  [[ -n "$EVIDENCE_TMP" && -n "$EVIDENCE_TMP_IDENTITY" \
      && "$(directory_identity .)" == "$EVIDENCE_TMP_IDENTITY" \
      && "$(directory_identity "$EVIDENCE_TMP" 2>/dev/null || true)" == \
        "$EVIDENCE_TMP_IDENTITY" ]] || {
    printf '✗ R12 checker private temporary root identity changed\n' >&2
    exit 1
  }
}

derive_generated_build_allowlist() {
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

verify_generated_evidence_binding() {
  [[ -n "$GENERATED_EVIDENCE_ABSOLUTE_ROOT" \
      && -n "$GENERATED_EVIDENCE_IDENTITY" \
      && "$(directory_identity .)" == "$GENERATED_EVIDENCE_IDENTITY" \
      && "$(directory_identity ..)" == "$EVIDENCE_TMP_IDENTITY" \
      && "$(directory_identity "$GENERATED_EVIDENCE_ABSOLUTE_ROOT" \
        2>/dev/null || true)" == "$GENERATED_EVIDENCE_IDENTITY" \
      && "$(directory_identity "$EVIDENCE_TMP" 2>/dev/null || true)" == \
        "$EVIDENCE_TMP_IDENTITY" ]] || {
    printf '✗ R12 exact evidence root identity changed\n' >&2
    exit 1
  }
}

verify_generated_evidence_objects() {
  local expected_commits
  local actual_commits
  expected_commits=$(
    printf '%s\n%s\n%s\n' \
      "$GENERATED_EVIDENCE_BASE" "$GENERATED_TABLE_BASE" "$R10_BASE" \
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
    "$GENERATED_EVIDENCE_BASE" "$GENERATED_TABLE_BASE" "$R10_BASE" \
    >/dev/null || {
    printf '✗ R12 generated evidence object graph failed strict fsck\n' >&2
    exit 1
  }
  [[ "$(git cat-file -t "$GENERATED_EVIDENCE_BASE^{tree}")" == tree \
      && "$(git cat-file -t "$GENERATED_TABLE_BASE^{tree}")" == tree \
      && "$(git cat-file -t "$R10_BASE^{tree}")" == tree ]] || {
    printf '✗ R12 generated evidence lacks an exact tree object\n' >&2
    exit 1
  }
}

verify_generated_evidence_prebuild() {
  verify_generated_evidence_binding
  [[ "$(git rev-parse --verify 'HEAD^{commit}')" == \
      "$GENERATED_EVIDENCE_BASE" ]] || {
    printf '✗ R12 generated evidence did not resolve exact HEAD\n' >&2
    exit 1
  }
  if git symbolic-ref -q HEAD >/dev/null; then
    printf '✗ R12 generated evidence checkout is not detached\n' >&2
    exit 1
  fi
  verify_generated_evidence_objects
  [[ -z "$(git status --porcelain=v1 --untracked-files=all \
      --ignored=matching)" ]] || {
    printf '✗ R12 generated evidence has prepopulated ignored or untracked output\n' >&2
    exit 1
  }
}

verify_generated_evidence_postbuild() {
  local output_path
  local status_line
  verify_generated_evidence_binding
  [[ "$(git rev-parse --verify 'HEAD^{commit}')" == \
      "$GENERATED_EVIDENCE_BASE" ]] || {
    printf '✗ R12 generated build changed HEAD provenance\n' >&2
    exit 1
  }
  if git symbolic-ref -q HEAD >/dev/null; then
    printf '✗ R12 generated build attached HEAD\n' >&2
    exit 1
  fi
  verify_generated_evidence_objects
  [[ -z "$(git status --porcelain=v1 --untracked-files=all)" ]] || {
    printf '✗ R12 generated build changed tracked or untracked source\n' >&2
    exit 1
  }
  while IFS= read -r status_line; do
    [[ -n "$status_line" ]] || continue
    grep -Fxq -- "$status_line" <<<"$GENERATED_EVIDENCE_ALLOWED_IGNORED" || {
      printf '✗ R12 generated build produced unexpected path: %s\n' \
        "$status_line" >&2
      exit 1
    }
    output_path=${status_line#'!! '}
    output_path=${output_path%/}
    [[ -d "$output_path" && ! -L "$output_path" ]] || {
      printf '✗ R12 generated build output is not a real directory: %s\n' \
        "$output_path" >&2
      exit 1
    }
  done < <(git status --porcelain=v1 --untracked-files=all --ignored=matching)
}

if [[ -n "$GENERATED_MANIFEST" && "$EPOCH" == R12 ]]; then
  GENERATED_TABLE_BASE=$(table_recorded_base "$TABLE")
  resolved_generated_table_base=$(
    git -C "$ROOT" rev-parse --verify \
      "$GENERATED_TABLE_BASE^{commit}" 2>/dev/null || true
  )
  [[ "$resolved_generated_table_base" == "$GENERATED_TABLE_BASE" ]] || {
    printf '✗ generated table base is not a commit in the trusted evidence repository: %s\n' \
      "$GENERATED_TABLE_BASE" >&2
    exit 1
  }
  git -C "$ROOT" merge-base --is-ancestor \
    "$GENERATED_TABLE_BASE" "$(git -C "$ROOT" rev-parse --verify 'HEAD^{commit}')" || {
    printf '✗ generated table base is not an ancestor of the evidence HEAD: %s\n' \
      "$GENERATED_TABLE_BASE" >&2
    exit 1
  }
  evidence_parent=$(cd "${TMPDIR:-/tmp}" && pwd -P)
  EVIDENCE_TMP=$(mktemp -d "$evidence_parent/bean-supported-api-check-r12.XXXXXX")
  EVIDENCE_TMP_IDENTITY=$(directory_identity "$EVIDENCE_TMP")
  cd "$EVIDENCE_TMP"
  verify_generated_temp_binding
  evidence_base=$(git -C "$ROOT" rev-parse --verify 'HEAD^{commit}')
  evidence_root=exact-base
  GENERATED_EVIDENCE_IDENTITY=$(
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
  GENERATED_EVIDENCE_BASE=$evidence_base
  GENERATED_EVIDENCE_ABSOLUTE_ROOT="$EVIDENCE_TMP/exact-base"
  cd "$GENERATED_EVIDENCE_ABSOLUTE_ROOT"
  verify_generated_evidence_binding
  git init -q .
  git -c protocol.file.allow=always \
    fetch -q --depth=1 --no-tags "file://$ROOT" "$evidence_base"
  git update-ref refs/bean-evidence/base FETCH_HEAD
  git -c protocol.file.allow=always \
    fetch -q --depth=1 --no-tags "file://$ROOT" "$R10_BASE"
  git update-ref refs/bean-evidence/r10 FETCH_HEAD
  git -c protocol.file.allow=always \
    fetch -q --depth=1 --no-tags "file://$ROOT" "$GENERATED_TABLE_BASE"
  git update-ref refs/bean-evidence/table-base FETCH_HEAD
  git checkout -q --detach refs/bean-evidence/base
  GENERATED_EVIDENCE_ALLOWED_IGNORED=$(
    derive_generated_build_allowlist "$GENERATED_EVIDENCE_BASE"
  )
  fixture_wait_barrier "$FIXTURE_EVIDENCE_READY" "$FIXTURE_EVIDENCE_CONTINUE"
  verify_generated_evidence_prebuild
  GENERATED_EVIDENCE_ROOT=.
fi

run_validation() {
  local validation_root=$1
  local preflight_only=$2
  local node_diagnostics_supported_symbols
  node_diagnostics_supported_symbols=$(
    "$validation_root/scripts/check-node-diagnostics-supported-api.sh" \
      --emit-symbol-closure "$validation_root"
  )
  perl - "$validation_root" "$TABLE" "$OBSERVATIONS" "$FIXTURE_BASE" \
  "$REQUIRE_REMEDIATED" "$REQUIRE_SOURCE_CLOSED" "$EMIT_OBSERVATIONS" \
  "$FIXTURE_CHANGED_PATHS" \
  "$FIXTURE_UNIVERSAL_BASE" "$FIXTURE_UNIVERSAL_CURRENT" "$OBSERVATIONS_BASE" \
  "$FIXTURE_PROJECT_EDGES" "$node_diagnostics_supported_symbols" "$EPOCH" \
  "$GENERATED_MANIFEST" "$preflight_only" <<'PERL'
use strict;
use warnings;
use bytes;
use Digest::SHA qw(sha256_hex);
use File::Find qw(find);

$| = 1;

my ($root, $table_path, $observation_path, $fixture_base, $require_remediated,
    $require_source_closed, $emit_observations, $fixture_changed_paths,
    $fixture_universal_base, $fixture_universal_current, $observations_base,
    $fixture_project_edges, $node_diagnostics_supported_symbols, $epoch,
    $generated_manifest, $preflight_only) = @ARGV;
my $epoch_lower = lc($epoch);
my $header =
  "id\tkind\tbase_sha\tconsumer_owner\tconsumer_project\tconsumer_path"
  . "\tprovider_project\tprovider_symbol\tprovider_source\tclassification"
  . "\tpurpose\tartifact\tcompatibility\tclosure\tevidence\tremediation"
  . "\tdecision\tstatus";
my $observation_header =
  "consumer_owner\tconsumer_project\tconsumer_path\tscope\tprovider_project"
  . "\tprovider_symbol\tprovider_source\tevidence";
my $authority = "AUTHORITY PROPOSES_D02B_NOT_ACCEPTED";
my $r10_base = "046d173cf97b72c10dcc4f87fc44eef93a166cfc";

sub fail {
  print STDERR "✗ $_[0]\n";
  print STDERR "$authority\n";
  exit 1;
}

sub slurp {
  my ($path) = @_;
  open my $fh, "<:raw", $path or fail("cannot read $path: $!");
  local $/;
  my $bytes = <$fh>;
  close $fh or fail("cannot close $path: $!");
  return defined($bytes) ? $bytes : "";
}

my $refresh_source = slurp("$root/scripts/refresh-bean-supported-api.sh");
my ($reviewed_provider_family_tsv) = $refresh_source =~ m{
  ^\#[ ]BEGIN[ ]R12[ ]reviewed[ ]provider[ ]family[ ]authority\n
  my[ ]\$reviewed_provider_family_tsv[ ]=[ ]<<'REVIEWED_PROVIDER_FAMILY';\n
  (.*?)
  ^REVIEWED_PROVIDER_FAMILY\n
  ^\#[ ]END[ ]R12[ ]reviewed[ ]provider[ ]family[ ]authority\n
}msx;
fail("cannot extract R12 reviewed provider family authority")
  unless defined $reviewed_provider_family_tsv;
my (%reviewed_provider_family_by_source, %reviewed_provider_family_by_top,
    %reviewed_provider_family_purpose);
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
  fail("duplicate reviewed provider family purpose: $purpose")
    if exists $reviewed_provider_family_purpose{$purpose};
  $reviewed_provider_family_by_source{"$project\t$source"} = $family;
  $reviewed_provider_family_by_top{"$project\t$top"} = $family;
  $reviewed_provider_family_purpose{$purpose} = $family;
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

sub git_bytes {
  my (@arguments) = @_;
  open my $fh, "-|", "git", "-C", $root, @arguments
    or fail("cannot run git @arguments: $!");
  binmode $fh, ":raw";
  local $/;
  my $bytes = <$fh>;
  close $fh or fail("git @arguments failed");
  return defined($bytes) ? $bytes : "";
}

my $universal_manifest = "config/architecture/kalxas-extraction.paths";
my $universal_manifest_delta_base = $r10_base;
my @allowed_universal_addition_paths =
  $epoch eq "R10"
  ? (
    "lode/reports/2026-07-26-pkg-07b-api-remediation-fanout-r10-046d173cf.md",
    "lode/reports/2026-07-26-pkg-07r10-supported-zw3rk-api-census-046d173cf.md",
  )
  : (
    "lode/reports/2026-07-27-pkg-07b-api-remediation-fanout-r12.md",
    "lode/reports/2026-07-27-pkg-07r12-supported-zw3rk-api-census.md",
  );
my @allowed_universal_additions = map {
  join("\t", qw(classify generated/shared-contract literal),
    $_, "-", "split-coordinator", "-", "-", "-")
} @allowed_universal_addition_paths;
my %non_census_architecture_paths = map { $_ => 1 } (
  "config/architecture/bitgongjakso-history-filter.paths",
  "config/architecture/kalxas-history-filter.paths",
);
my %cut04_non_census_paths = map { $_ => 1 } (
  "bean-platform/build.gradle.kts",
  "build.gradle.kts",
  "buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts",
  "cbor/build.gradle.kts",
  "config/architecture/zw3rk-bean-retained.paths",
  "config/architecture/module-layers.tsv",
  "consensus/build.gradle.kts",
  "consensus/src/main/java/com/zw3rk/bean/consensus/LeaderElection.java",
  "consensus/src/main/java/com/zw3rk/bean/consensus/MultiPeerSelection.java",
  "consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosVoter.java",
  "crypto-ffi-sodium/build.gradle.kts",
  "crypto/build.gradle.kts",
  "ledger-byron/build.gradle.kts",
  "ledger-conway/build.gradle.kts",
  "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java",
  "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/GovStateChecks.java",
  "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java",
  "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Phase2Validator.java",
  "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptContextBuilder.java",
  "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/SnapshotGovStateLoader.java",
  "ledger-dijkstra/build.gradle.kts",
  "ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/PinnedCddl.java",
  "network-mux/build.gradle.kts",
  "network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java",
  "network-protocols/build.gradle.kts",
  "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/BlockHeader.java",
  "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosProducerStore.java",
  "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosVote.java",
  "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/peerselection/PeerSelectionLoop.java",
  "node-diffusion/build.gradle.kts",
  "node-diffusion/src/main/java/com/zw3rk/bean/node/DiffusionObserver.java",
  "node-diffusion/src/main/java/com/zw3rk/bean/node/DiffusionPath.java",
  "node-diffusion/src/main/java/com/zw3rk/bean/node/NetworkTarget.java",
  "node-diffusion/src/main/java/com/zw3rk/bean/node/relay/LoggingChainReader.java",
  "node-diffusion/src/main/java/com/zw3rk/bean/node/relay/N2nPeerHealth.java",
  "node-diffusion/src/main/java/com/zw3rk/bean/node/relay/RelayBlockPush.java",
  "node-diffusion/src/main/java/com/zw3rk/bean/node/relay/RelayBlockPushClient.java",
  "node-diffusion/src/main/java/com/zw3rk/bean/node/relay/RelayHealthCheck.java",
  "plutus-uplc/build.gradle.kts",
  "plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/UplcAst.java",
  "settings.gradle.kts",
  "storage/build.gradle.kts",
  "storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java",
  "storage/src/main/java/com/zw3rk/bean/storage/UtxoRun.java",
);

sub census_relevant_path {
  my ($path) = @_;
  return 0 if $non_census_architecture_paths{$path};
  return 0 if $cut04_non_census_paths{$path};
  return 0 if $path =~ m{\Aarchitecture-tests/external-consumer-(?:kalxas|bitgongjakso)/};
  return 1 if $path =~ m{(?:\A|/)src/main/};
  return 1 if $path =~ m{(?:\A|/)(?:settings|build)[.]gradle(?:[.]kts)?\z};
  return 1 if $path =~ m{\AbuildSrc/};
  return 1 if $path =~ m{\Agradle/}
    || $path eq "gradle.properties"
    || $path eq "gradlew"
    || $path eq "gradlew.bat";
  return 1 if $path eq "config/architecture/module-layers.tsv";
  return 1 if $path =~ m{\Aconfig/architecture/.*[.]paths\z};
  return 0;
}

sub validate_universal_manifest_delta {
  my ($base_bytes, $current_bytes) = @_;
  my $manifest_header =
    "record\tdisposition\tmatch\tsource\tdestination\tauthority"
    . "\tresolver\tpredicate\tdeadline";
  fail("$universal_manifest delta is not the exact approved $epoch report rows")
    unless $base_bytes =~ /\n\z/ && $current_bytes =~ /\n\z/;
  my @manifest;
  for my $manifest_bytes ($base_bytes, $current_bytes) {
    my @lines = split(/\n/, $manifest_bytes);
    my $header = shift @lines;
    fail("$universal_manifest delta is not the exact approved $epoch report rows")
      unless defined($header) && $header eq $manifest_header;
    my %seen;
    for my $line (@lines) {
      my @field = split(/\t/, $line, -1);
      fail("$universal_manifest delta is not the exact approved $epoch report rows")
        unless @field == 9 && !$seen{$line}++;
    }
    push @manifest, \@lines;
  }
  my ($base_lines, $current_lines) = @manifest;
  my %allowed_by_source = map {
    my @field = split(/\t/, $_, -1);
    $field[3] => $_;
  } @allowed_universal_additions;
  for my $line (@{$base_lines}) {
    my @field = split(/\t/, $line, -1);
    next unless exists $allowed_by_source{$field[3]};
    fail("$universal_manifest delta is not the exact approved $epoch report rows")
      unless $line eq $allowed_by_source{$field[3]};
  }
  my %expected_line = map { $_ => 1 } @{$base_lines};
  $expected_line{$_} = 1 for @allowed_universal_additions;
  my @expected_lines = sort keys %expected_line;
  my $expected = join("\n", $manifest_header, @expected_lines) . "\n";
  my $current = join("\n", $manifest_header, @{$current_lines}) . "\n";
  fail("$universal_manifest delta is not the exact approved $epoch report rows")
    unless $current eq $expected;
}

sub validate_atom {
  my ($value, $description) = @_;
  fail("$description contains a control byte")
    if $value =~ /[\x00-\x1f\x7f]/;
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
  return 1 if $symbol =~ /\Acom[.]zw3rk[.]bean[.]network[.]protocols[.]leios[.]demo[.]/;
  return 1 if $symbol =~ /\Acom[.]zw3rk[.]bean[.]network[.]protocols[.]leios[.].*Producer/;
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
  my ($project, $symbol, $source) = @_;
  return 0 unless generated_symbol_restriction_allows($project, $symbol);
  return 1
    if defined(reviewed_provider_family($project, $symbol, $source));
  return 1
    if $fixture_base ne ""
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

sub exact_class_for_symbol {
  my ($source, $symbol) = @_;
  fail("proposed-supported source is not a main Java source: $source")
    unless $source =~ m{\A(.+)/src/main/java/(.+)[.]java\z};
  my ($project, $relative) = ($1, $2);
  (my $top_symbol = $relative) =~ s{/}{.}g;
  fail("provider symbol does not belong to its declared source: $symbol -> $source")
    unless $symbol eq $top_symbol || index($symbol, "$top_symbol.") == 0;
  my $nested = $symbol eq $top_symbol ? "" : substr($symbol, length($top_symbol) + 1);
  $nested =~ s/[.]/\$/g;
  my $class_relative = $relative . ($nested eq "" ? "" : "\$$nested") . ".class";
  my $top_class = "$root/$project/build/classes/java/main/$relative.class";
  return ("$root/$project/build/classes/java/main/$class_relative",
    $nested ne "", $top_class, $top_symbol);
}

my $table_bytes = slurp($table_path);
fail("empty API table: $table_path") if $table_bytes eq "";
fail("$table_path contains CR bytes") if index($table_bytes, "\r") >= 0;
open my $table_fh, "<", \$table_bytes or fail("cannot parse $table_path");
my $actual_header = <$table_fh>;
chomp $actual_header if defined $actual_header;
fail("malformed header in $table_path")
  unless defined($actual_header) && $actual_header eq $header;

my @rows;
my %id;
my $previous;
my $line_number = 1;
my %valid_kind = map { $_ => 1 } qw(
  meta type artifact configuration closure native service distribution
);
my %valid_classification = map { $_ => 1 } qw(
  proposal-only proposed-supported adapter-needed prohibited overapproximation
  current-closure required
);
my %valid_status = map { $_ => 1 } qw(
  PROPOSED REMEDIATION-REQUIRED BLOCKED-D04B BLOCKED-D06 OVERAPPROXIMATION
);
while (my $line = <$table_fh>) {
  ++$line_number;
  chomp $line;
  fail("$table_path:$line_number: blank rows are forbidden") if $line eq "";
  fail("$table_path:$line_number: rows are not in deterministic byte order")
    if defined($previous) && $line lt $previous;
  $previous = $line;
  my @field = split(/\t/, $line, -1);
  fail("$table_path:$line_number: expected 18 fields, found " . scalar(@field))
    unless @field == 18;
  for my $index (0 .. $#field) {
    fail("$table_path:$line_number: empty field " . ($index + 1))
      if $field[$index] eq "";
    validate_atom($field[$index], "$table_path:$line_number field " . ($index + 1));
  }
  my ($row_id, $kind, $base, $consumer_owner, $consumer_project, $consumer_path,
      $provider_project, $provider_symbol, $provider_source, $classification,
      $purpose, $artifact, $compatibility, $closure, $evidence, $remediation,
      $decision, $status) = @field;
  fail("$table_path:$line_number: invalid id '$row_id'")
    unless $row_id =~
      /\A(?:API|ARTIFACT|CONFIG|CLOSURE|DIST|META|NATIVE|SERVICE)-[A-Z0-9][A-Z0-9.-]*\z/;
  fail("$table_path:$line_number: duplicate id '$row_id'") if $id{$row_id}++;
  fail("$table_path:$line_number: invalid kind '$kind'") unless $valid_kind{$kind};
  fail("$table_path:$line_number: invalid base SHA '$base'")
    unless $base =~ /\A[0-9a-f]{40}\z/;
  fail("$table_path:$line_number: invalid classification '$classification'")
    unless $valid_classification{$classification};
  fail("$table_path:$line_number: invalid status '$status'") unless $valid_status{$status};
  fail("$table_path:$line_number: decision must be D-02A")
    unless $decision eq "D-02A";
  fail("$table_path:$line_number: accepted/final vocabulary is forbidden")
    if $line =~ /(?:^|[-\t])(ACCEPTED|FINAL|READY)(?:$|[-\t])/i;
  if ($kind eq "type") {
    fail("$table_path:$line_number: invalid consumer owner '$consumer_owner'")
      unless $consumer_owner eq "kalxas" || $consumer_owner eq "bitgongjakso";
    fail("$table_path:$line_number: type row lacks an exact production source")
      if $consumer_project eq "-" || $consumer_path eq "-" || $provider_project eq "-"
        || $provider_symbol eq "-" || $provider_source eq "-";
    my $reviewed_family = reviewed_provider_family(
      $provider_project, $provider_symbol, $provider_source);
    my $reviewed_symbol_family =
      reviewed_provider_symbol_family($provider_symbol);
    if ($classification eq "proposed-supported") {
      fail("$table_path:$line_number: hard-denied type is proposed-supported: $provider_symbol")
        if hard_denied($provider_project, $provider_symbol);
      fail("$table_path:$line_number: unapproved node-diffusion type is proposed-supported: "
        . $provider_symbol)
        if $observations_base eq ""
          && $provider_project eq "node-diffusion"
          && !$approved_node_symbol{$provider_symbol};
      fail("$table_path:$line_number: unapproved node-observability-api type is proposed-supported: "
        . $provider_symbol)
        if $observations_base eq ""
          && $provider_project eq "node-observability-api"
          && !$approved_observability_symbol{$provider_symbol};
      fail("$table_path:$line_number: unapproved N2C staking type is proposed-supported: "
        . $provider_symbol)
        if $observations_base eq ""
          && $provider_symbol =~
            /\Acom[.]zw3rk[.]bean[.]network[.]protocols[.]n2c[.]StakingLsqQueries(?:[.]|\z)/
          && !$approved_n2c_staking_symbol{$provider_symbol};
      fail("$table_path:$line_number: unapproved consensus operator type is proposed-supported: "
        . $provider_symbol)
        if $observations_base eq ""
          && consensus_operator_family($provider_symbol)
          && !$approved_consensus_operator_symbol{$provider_symbol};
      fail("$table_path:$line_number: unapproved ledger diagnostics type is proposed-supported: "
        . $provider_symbol)
        if $observations_base eq ""
          && ledger_diagnostics_family($provider_symbol)
          && !$approved_ledger_diagnostics_symbol{$provider_symbol};
      fail("$table_path:$line_number: unapproved node-diagnostics type is proposed-supported: "
        . $provider_symbol)
        if $observations_base eq ""
          && $provider_project eq "node-diagnostics"
          && !$approved_node_diagnostics_symbol{$provider_symbol};
      fail("$table_path:$line_number: raw TxSubmission2 is not a reviewed provider family")
        if $provider_project eq "network-protocols"
          && $provider_symbol =~
            /\Acom[.]zw3rk[.]bean[.]network[.]protocols[.]txsubmission2[.]TxSubmission2(?:[.]|\z)/;
      fail("$table_path:$line_number: reviewed provider symbol lacks its exact project/top/source: "
          . $provider_symbol)
        if defined($reviewed_symbol_family)
          && !defined($reviewed_family);
      fail("$table_path:$line_number: reviewed provider purpose lacks its exact project/top/source: "
          . $provider_symbol)
        if exists($reviewed_provider_family_purpose{$purpose})
          && !defined($reviewed_family);
      fail("$table_path:$line_number: reviewed provider family purpose differs: "
          . $provider_symbol)
        if defined($reviewed_family)
          && $purpose ne $reviewed_family->{purpose};
      fail("$table_path:$line_number: reviewed provider family closure is malformed: "
          . $provider_symbol)
        if defined($reviewed_family)
          && !($artifact eq "project::$provider_project\@0.0.1-SNAPSHOT"
            && $closure eq "compile+runtime;api-only-jdeps-enforced");
      fail("$table_path:$line_number: proposed-supported row carries remediation")
        unless $remediation eq "-";
      fail("$table_path:$line_number: proposed-supported row must remain PROPOSED")
        unless $status eq "PROPOSED";
    } else {
      fail("$table_path:$line_number: remediation classification lacks package")
        if $remediation eq "-";
      fail("$table_path:$line_number: remediation row has proposal-only status")
        if $status eq "PROPOSED";
    }
    fail("$table_path:$line_number: node-app cannot be an artifact")
      if $artifact =~ /(?:^|:)node-app(?:@|$)/;
    fail("$table_path:$line_number: node-app type must be prohibited under LEAN-05")
      if $observations_base eq ""
        && $provider_project eq "node-app"
        && !($classification eq "prohibited"
          && $remediation eq "LEAN-05"
          && $status eq "REMEDIATION-REQUIRED");
    if ($provider_symbol =~
        /\Acom[.]zw3rk[.]bean[.]network[.]protocols[.]handshake[.]NodeToClientHandshake(?:[.]|\z)/) {
      fail("$table_path:$line_number: raw N2C handshake must remain adapter-needed under PKG-13A")
        unless $classification eq "adapter-needed"
          && $remediation eq "PKG-13A"
          && $status eq "REMEDIATION-REQUIRED";
    }
    if ($provider_project eq "network-mux"
        && ($consumer_project eq "bean-wallet"
          || $consumer_project eq "tx-fuzzer"
          || $consumer_path eq
            "bean-index/src/main/java/com/zw3rk/bean/index/node/N2cClient.java")) {
      fail("$table_path:$line_number: raw N2C mux use must remain adapter-needed under PKG-13A")
        unless $classification eq "adapter-needed"
          && $remediation eq "PKG-13A"
          && $status eq "REMEDIATION-REQUIRED";
    }
    if ($provider_symbol =~
          /\Acom[.]zw3rk[.]bean[.]network[.]protocols[.]leios[.]/
        && $provider_symbol !~
          /\Acom[.]zw3rk[.]bean[.]network[.]protocols[.]leios[.]demo[.]/) {
      fail("$table_path:$line_number: unfrozen Leios wire/client type must remain adapter-needed")
        unless $classification eq "adapter-needed"
          && $remediation =~ /\A(?:PKG-07B|PKG-14|LEAN-05)\z/
          && $status eq "REMEDIATION-REQUIRED";
    }
  }
  if ($observations_base eq "" && $kind eq "configuration") {
    fail("$table_path:$line_number: configuration closure must be explicit overapproximation")
      unless $classification eq "overapproximation"
        && $closure eq "declared-current;resolved-not-machine-verified"
        && ($status eq "OVERAPPROXIMATION" || $status eq "BLOCKED-D04B");
    fail("$table_path:$line_number: invalid named configuration '$provider_symbol'")
      unless $provider_symbol =~
        /\A(?:compileClasspath|runtimeClasspath|annotationProcessor|test-family)\z/;
    fail("$table_path:$line_number: Kalxas configuration must remediate through PKG-16C")
      if $consumer_owner eq "kalxas"
        && $remediation ne "PKG-16C";
    fail("$table_path:$line_number: Bitgongjakso configuration must remediate through PKG-16D")
      if $consumer_owner eq "bitgongjakso"
        && (
          ($epoch eq "R12" && !$emit_observations
            && $remediation ne "PKG-16D")
          || ($epoch eq "R10"
            && $remediation !~ /\A(?:PKG-07C2,)?PKG-16D\z/)
        );
  }
  if ($kind eq "artifact") {
    fail("$table_path:$line_number: node-app artifact must be prohibited and coordinate-free")
      if $provider_project eq "node-app"
        && !($classification eq "prohibited" && $artifact eq "-");
    fail("$table_path:$line_number: artifact metadata must remain blocked by D-06")
      if $provider_project ne "node-app" && $status ne "BLOCKED-D06";
  }
  if ($observations_base eq "" && $kind eq "distribution") {
    fail("$table_path:$line_number: Kalxas distribution must remediate through PKG-16C")
      if $row_id eq "DIST-KALXAS"
        && !($consumer_owner eq "kalxas"
          && $remediation eq "PKG-16C");
    fail("$table_path:$line_number: Bitgongjakso distribution must remediate through PKG-16D")
      if $row_id eq "DIST-BITGONG"
        && !($consumer_owner eq "bitgongjakso"
          && $remediation =~ /\A(?:LEAN-05,)?PKG-16D\z/);
  }
  fail("$table_path:$line_number: global closure must name both PKG-16C and PKG-16D")
    if $row_id eq "CLOSURE-CURRENT"
      && (
        ($epoch eq "R12" && !$emit_observations
          && $remediation ne "PKG-16C,PKG-16D")
        || ($epoch eq "R10"
          && $remediation ne "PKG-07C2,PKG-16C,PKG-16D")
      );
  if ($kind eq "closure"
      && ($purpose eq "api-provider-signature" || $purpose =~ /\Aapi-nested-/)) {
    fail("$table_path:$line_number: exact API closure lacks a class identity")
      unless $provider_project ne "-"
        && $provider_symbol ne "-"
        && $provider_source ne "-"
        && $status eq "PROPOSED";
    my (undef, $is_nested) =
      exact_class_for_symbol($provider_source, $provider_symbol);
    fail("$table_path:$line_number: generated API closure is not an approved supported seam: "
      . $provider_symbol)
      if $classification eq "proposed-supported"
        && !generated_symbol_restriction_allows(
          $provider_project, $provider_symbol);
    if ($row_id =~ /\ACLOSURE-R[0-9]+-NODE-/) {
      fail("$table_path:$line_number: generated API closure ownership is malformed")
        unless $consumer_owner eq "zw3rk"
          && $consumer_project eq $provider_project
          && $consumer_path eq $provider_source
          && $compatibility eq "lockstep-0.x";
      fail("$table_path:$line_number: generated API closure purpose mismatches its class")
        if ($purpose eq "api-provider-signature" && $is_nested)
          || ($purpose =~ /\Aapi-nested-/ && !$is_nested);
      fail("$table_path:$line_number: generated provider closure lacks durable authority")
        if $purpose eq "api-provider-signature"
          && !cross_source_symbol_is_supported(
            $provider_project, $provider_symbol, $provider_source);
      fail("$table_path:$line_number: generated provider closure evidence is malformed")
        if $purpose eq "api-provider-signature"
          && $evidence ne "jdeps-api-only-exact-class";
      fail("$table_path:$line_number: generated nested closure evidence is malformed")
        if $purpose eq "api-nested-signature"
          && $evidence ne
            "public-generated-nested+jdeps-api-only-exact-class";
      fail("$table_path:$line_number: generated internal closure evidence is malformed")
        if $purpose eq "api-nested-internal"
          && $evidence ne
            "nonpublic-generated-nested+jdeps-api-only-exact-class";
    }
    if ($purpose eq "api-provider-signature") {
      fail("$table_path:$line_number: supported provider API closure is malformed")
        unless $classification eq "proposed-supported"
          && $artifact eq "project::$provider_project\@0.0.1-SNAPSHOT"
          && $closure eq "api-only-jdeps-enforced"
          && $evidence eq "jdeps-api-only-exact-class"
          && $remediation eq "-";
    } elsif ($purpose eq "api-nested-signature") {
      fail("$table_path:$line_number: nested API closure must identify a nested class")
        unless $is_nested;
      fail("$table_path:$line_number: unapproved node-diffusion nested API closure: "
        . $provider_symbol)
        if $provider_project eq "node-diffusion"
          && !$approved_node_symbol{$provider_symbol};
      fail("$table_path:$line_number: supported nested API closure is malformed")
        unless $classification eq "proposed-supported"
          && $closure eq "api-only-jdeps-enforced"
          && $remediation eq "-";
    } elsif ($purpose eq "api-nested-internal") {
      fail("$table_path:$line_number: nested API closure must identify a nested class")
        unless $is_nested;
      fail("$table_path:$line_number: unapproved internal node-diffusion API closure: "
        . $provider_symbol)
        if $provider_project eq "node-diffusion"
          && !$approved_internal_node_symbol{$provider_symbol};
      fail("$table_path:$line_number: internal nested API closure is malformed")
        unless $classification eq "current-closure"
          && $artifact eq "-"
          && $remediation eq "-";
    } else {
      fail("$table_path:$line_number: unknown exact nested closure purpose");
    }
  }
  push @rows, {
    id => $row_id, kind => $kind, base => $base,
    consumer_owner => $consumer_owner, consumer_project => $consumer_project,
    consumer_path => $consumer_path, provider_project => $provider_project,
    provider_symbol => $provider_symbol, provider_source => $provider_source,
    classification => $classification, purpose => $purpose, artifact => $artifact,
    compatibility => $compatibility, closure => $closure, evidence => $evidence,
    remediation => $remediation, decision => $decision, status => $status,
    line => $line_number,
  };
}
close $table_fh or fail("cannot close parsed table");
fail("$table_path has no rows") unless @rows;

my @meta = grep { $_->{kind} eq "meta" } @rows;
fail("$table_path must contain exactly one meta row") unless @meta == 1;
my $base = $meta[0]->{base};
for my $row (@rows) {
  fail("$table_path:$row->{line}: mixed base SHA")
    unless $row->{base} eq $base;
}

sub remediation_token {
  my ($row, $token) = @_;
  return scalar grep { $_ eq $token } split(/,/, $row->{remediation});
}

sub row_has {
  my ($row, @expected) = @_;
  while (@expected) {
    my ($field, $value) = splice(@expected, 0, 2);
    return 0 unless $row->{$field} eq $value;
  }
  return 1;
}

my @native_deferral_field = qw(consumer_owner consumer_project consumer_path
  provider_project provider_symbol provider_source classification purpose artifact
  compatibility closure evidence remediation status);
my %native_deferral_signature = (
  "NATIVE-CRYPTO" => "kalxas+bitgongjakso\tcrypto-ffi-sodium\t-\tcrypto-ffi-sodium\tlibsodium+blst+ed25519batch+libsecp256k1\tcrypto-ffi-sodium/src/main/java\trequired\tnative-runtime-closure-manual\tproject::crypto-ffi-sodium\@0.0.1-SNAPSHOT\tlockstep-0.x\tmacos-aarch64+linux-x86_64+linux-aarch64\tbase-source-scan+flake-native-bundle+System.mapLibraryName+FFM+enable-native-access\tPKG-16,PKG-16B\tBLOCKED-D06",
  "NATIVE-NODE.DIFFUSION" => "bitgongjakso\tnode-diffusion\t-\tnode-diffusion\tmacos-libproc+FFM\tnode-diffusion/src/main/java/com/zw3rk/bean/node/ProcessMemory.java\trequired\tnative-runtime-closure-manual\tproject::node-diffusion\@0.0.1-SNAPSHOT\tlockstep-0.x\tmacos-aarch64+macos-x86_64;linux-procfs-no-shared-library\tbase-source-scan+libproc+FFM+enable-native-access\tPKG-16,PKG-16B\tBLOCKED-D06",
  "NATIVE-STORAGE" => "kalxas+bitgongjakso\tstorage\t-\tstorage\tFFM-mmap\tstorage/src/main/java\trequired\tnative-access-manual-no-shared-library\tproject::storage\@0.0.1-SNAPSHOT\tlockstep-0.x\tenable-native-access=ALL-UNNAMED\tADR-0008+ADR-0010\tPKG-16\tBLOCKED-D06",
);

# BEGIN R12 native source-freshness policy
sub storage_native_access_current {
  my ($source_bytes, $classification, $build) = @_;
  return 0
    unless $build =~
      /jvmArgs\s*[(]\s*"--enable-native-access=ALL-UNNAMED"\s*[)]/;
  for my $path (sort keys %{$source_bytes}) {
    next unless $path =~ m{\Astorage/src/main/java/.+[.]java\z};
    next unless ($classification->{$path} // "") eq "zw3rk-retained";
    return 1
      if $source_bytes->{$path} =~
        /[.]map\s*[(]\s*FileChannel[.]MapMode[.]READ_ONLY\s*,\s*0\s*,\s*
          [A-Za-z_][A-Za-z0-9_]*[.]size\s*[(]\s*[)]\s*,\s*arena\s*[)]/x;
  }
  return 0;
}

sub native_row_source_current {
  my ($row, $runtime_native_project, $restricted_native_project) = @_;
  return $runtime_native_project->{$row->{provider_project}} // 0
    if ($row->{id} eq "NATIVE-CRYPTO"
        || $row->{id} eq "NATIVE-NODE.DIFFUSION")
      && $row->{purpose} eq "native-runtime-closure-manual";
  return $restricted_native_project->{$row->{provider_project}} // 0
    if $row->{id} eq "NATIVE-STORAGE"
      && $row->{purpose} eq "native-access-manual-no-shared-library";
  return 0;
}

sub native_project_requires_row {
  my ($project, $runtime_native_project, $restricted_native_project) = @_;
  return ($runtime_native_project->{$project} // 0)
    || ($restricted_native_project->{$project} // 0);
}
# END R12 native source-freshness policy

sub evidence_deferral_shape {
  my ($row) = @_;
  if ($row->{kind} eq "artifact") {
    (my $component = uc($row->{provider_project})) =~ s/-/./g;
    my %unblocked =
      map { $_ => 1 } qw(node-diagnostics node-diffusion node-observability-api);
    return "artifact"
      if row_has($row, id => "ARTIFACT-$component", consumer_path => "-",
          provider_symbol => "candidate-artifact",
          provider_source => "$row->{provider_project}/build.gradle.kts",
          purpose => "provider-artifact-budget",
          artifact => "project::$row->{provider_project}\@0.0.1-SNAPSHOT",
          compatibility => "lockstep-0.x",
          closure => "api+runtime;resolved-not-machine-verified",
          evidence => "type-row-derived", status => "BLOCKED-D06")
        && $row->{consumer_owner}
          =~ /\A(?:bitgongjakso(?:[+]kalxas)?|kalxas)\z/
        && $row->{consumer_project}
          =~ /\A[A-Za-z0-9_-]+(?:[+][A-Za-z0-9_-]+)*\z/
        && ($row->{classification} eq "proposed-supported"
          || $row->{classification} eq "adapter-needed")
        && ($unblocked{$row->{provider_project}}
          ? $row->{classification} eq "proposed-supported"
            && $row->{remediation} eq "-"
          : remediation_token($row, "PKG-16B"));
  } elsif ($row->{kind} eq "native") {
    return "native"
      if exists($native_deferral_signature{$row->{id}})
        && join("\t", map { $row->{$_} } @native_deferral_field)
          eq $native_deferral_signature{$row->{id}};
  } elsif ($row->{kind} eq "configuration") {
    my %purpose = (
      annotationProcessor => "production-annotation-processor",
      compileClasspath => "production-compile",
      runtimeClasspath => "production-runtime",
      "test-family" => "test+propertyTest+integrationTest",
    );
    (my $component = uc($row->{consumer_project})) =~ s/-/./g;
    return "configuration"
      if exists($purpose{$row->{provider_symbol}})
        && row_has($row,
          id => "CONFIG-$component-" . uc($row->{provider_symbol}),
          consumer_path => "$row->{consumer_project}/build.gradle.kts",
          provider_project => "gradle",
          provider_source => "$row->{consumer_project}/build.gradle.kts",
          classification => "overapproximation",
          purpose => $purpose{$row->{provider_symbol}}, artifact => "-",
          compatibility => "lockstep-0.x",
          closure => "declared-current;resolved-not-machine-verified",
          status => "OVERAPPROXIMATION")
        && ($row->{consumer_owner} eq "kalxas"
          || $row->{consumer_owner} eq "bitgongjakso")
        && $row->{remediation}
          eq ($row->{consumer_owner} eq "kalxas" ? "PKG-16C" : "PKG-16D")
        && ($row->{provider_symbol} eq "test-family"
          ? $row->{evidence}
            =~ /\A(?:no-declared-cross-owner-test-edge|external-verified-node-distribution:distributionTest;no-declared-cross-owner-test-edge|declared-cross-owner-test-edges:[A-Za-z0-9_.:-]+(?:,[A-Za-z0-9_.:-]+)*)\z/
          : $row->{evidence} eq "build-script+java-conventions");
  } elsif ($row->{kind} eq "distribution") {
    my %id = (kalxas => "DIST-KALXAS", bitgongjakso => "DIST-BITGONG");
    my %purpose = (
      kalxas => "destination-closure-not-measured",
      bitgongjakso => "inventory-not-path-sliced-closure",
    );
    my $expected_remediation =
      $row->{consumer_owner} eq "kalxas" ? "PKG-16C"
        : $row->{consumer_project} =~
            /(?:\A|[+])(?:benchmark|node-app)(?:[+]|\z)/
          ? "LEAN-05,PKG-16D" : "PKG-16D";
    return "distribution"
      if row_has($row, id => ($id{$row->{consumer_owner}} // ""),
        consumer_path => "-", provider_project => "gradle",
        provider_symbol => "application+installDist+JavaExec",
        provider_source => "-", classification => "overapproximation",
        purpose => ($purpose{$row->{consumer_owner}} // ""), artifact => "-",
        compatibility => "lockstep-0.x",
        closure => "runtimeClasspath+applicationDefaultJvmArgs+native-access",
        evidence => "r12-committed-application-plugin-inventory",
        remediation => $expected_remediation, status => "OVERAPPROXIMATION");
  } elsif ($row->{kind} eq "closure" && $row->{id} eq "CLOSURE-CURRENT") {
    return "closure-current"
      if row_has($row, consumer_owner => "-", consumer_project => "-",
        consumer_path => "-", provider_project => "gradle",
        provider_symbol => "all-resolvable-configurations",
        provider_source => "settings.gradle.kts",
        classification => "overapproximation",
        purpose => "declared-only-resolved-not-measured", artifact => "-",
        compatibility => "lockstep-0.x",
        closure => "compile+runtime+compileOnly+runtimeOnly+annotationProcessor+test+propertyTest+integrationTest",
        remediation => "PKG-16C,PKG-16D",
        status => "OVERAPPROXIMATION")
        && $row->{evidence}
          =~ /\Asettings-sha256:[0-9a-f]{64};build-tree-sha256:[0-9a-f]{64}\z/;
  }
  return "";
}

if ($observations_base eq "" && $fixture_base eq "") {
  for my $row (grep { $_->{kind} eq "type" } @rows) {
    fail("$table_path:$row->{line}: type ID is not scoped to $epoch")
      unless $row->{id} =~ /\AAPI-\Q$epoch\E-[0-9]{4}\z/;
  }
  for my $row (grep {
      $_->{kind} eq "closure"
        && $_->{id} =~ /\ACLOSURE-R[0-9]+-NODE-/
    } @rows) {
    fail("$table_path:$row->{line}: generated closure ID is not scoped to $epoch")
      unless $row->{id} =~ /\ACLOSURE-\Q$epoch\E-NODE-[0-9]{3}\z/;
  }
  my @service = grep { $_->{kind} eq "service" } @rows;
  fail("$epoch service closure must contain exactly the versioned tip provider row")
    unless @service == 1
      && $service[0]->{id} eq "SERVICE-TIP.EVENT.V1"
      && $service[0]->{consumer_owner} eq "zw3rk+bitgongjakso"
      && $service[0]->{consumer_project} eq "node-app+node-ops-forge"
      && $service[0]->{consumer_path}
        eq "node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java"
      && $service[0]->{provider_project} eq "node-observability-api"
      && $service[0]->{provider_symbol}
        eq "com.zw3rk.bean.observability.tip.TipEventSinkProviderV1"
      && $service[0]->{provider_source}
        eq "node-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventSinkProviderV1.java"
      && $service[0]->{classification} eq "proposed-supported"
      && $service[0]->{purpose} eq "versioned-tip-service-loader"
      && $service[0]->{artifact}
        eq "project::node-observability-api\@0.0.1-SNAPSHOT"
      && $service[0]->{closure} eq "META-INF/services+ServiceLoader"
      && $service[0]->{evidence}
        eq "base-source-scan+service-descriptor+provider-classpath-smoke"
      && $service[0]->{remediation} eq "-"
      && $service[0]->{status} eq "PROPOSED";
}

my (%classified_exact_symbol, %proposed_exact_class, %proposed_nested,
    %whole_source_top_class, %proposed_top_symbol, %proposed_symbol_project,
    %proposed_symbol_source);
for my $row (grep {
    $_->{kind} eq "type"
      || ($_->{kind} eq "closure"
        && ($_->{purpose} eq "api-provider-signature"
          || $_->{purpose} =~ /\Aapi-nested-/))
  } @rows) {
  exact_class_for_symbol($row->{provider_source}, $row->{provider_symbol});
  $classified_exact_symbol{$row->{provider_symbol}} = 1;
}
for my $row (grep {
    $_->{classification} eq "proposed-supported"
      && ($_->{kind} eq "type"
        || ($_->{kind} eq "closure"
          && ($_->{purpose} eq "api-provider-signature"
            || $_->{purpose} eq "api-nested-signature")))
  } @rows) {
  my ($class_file, $is_nested, $top_class, $top_symbol) =
    exact_class_for_symbol($row->{provider_source}, $row->{provider_symbol});
  fail("proposed-supported symbol maps to conflicting exact classes: "
    . "$row->{provider_symbol}")
    if exists($proposed_exact_class{$row->{provider_symbol}})
      && $proposed_exact_class{$row->{provider_symbol}} ne $class_file;
  $proposed_exact_class{$row->{provider_symbol}} = $class_file;
  $proposed_symbol_project{$row->{provider_symbol}} = $row->{provider_project};
  $proposed_symbol_source{$row->{provider_symbol}} = $row->{provider_source};
  $proposed_nested{$row->{provider_symbol}} = 1 if $is_nested;
  $whole_source_top_class{$top_class} = 1
    if $row->{kind} eq "type" && !$is_nested;
  $proposed_top_symbol{$top_class} = $top_symbol;
}
if ($fixture_base eq "") {
  for my $symbol (sort keys %approved_node_diagnostics_symbol) {
    my ($top_symbol) =
      $symbol =~
        /\A(com[.]zw3rk[.]bean[.]diagnostics[.][A-Z][A-Za-z0-9]*)/;
    fail("cannot map approved node-diagnostics symbol to a direct facade: $symbol")
      unless defined $top_symbol;
    (my $simple = $top_symbol) =~ s/.*[.]//;
    my $source =
      "node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/$simple.java";
    my ($class_file, $is_nested, $top_class, $resolved_top_symbol) =
      exact_class_for_symbol($source, $symbol);
    fail("approved node-diagnostics symbol maps to conflicting exact classes: $symbol")
      if exists($proposed_exact_class{$symbol})
        && $proposed_exact_class{$symbol} ne $class_file;
    $classified_exact_symbol{$symbol} = 1;
    $proposed_exact_class{$symbol} = $class_file;
    $proposed_symbol_project{$symbol} = "node-diagnostics";
    $proposed_symbol_source{$symbol} = $source;
    $proposed_nested{$symbol} = 1 if $is_nested;
    $whole_source_top_class{$top_class} = 1;
    $proposed_top_symbol{$top_class} = $resolved_top_symbol;
  }
}

my %fixture_api_edge;
if ($fixture_project_edges ne "") {
  for my $line (split(/\n/, $fixture_project_edges)) {
    my ($from, $to, $configuration) = split(/\t/, $line, -1);
    fail("malformed fixture project edge: $line")
      unless defined($configuration)
        && $from =~ /\A[A-Za-z0-9_-]+\z/
        && $to =~ /\A[A-Za-z0-9_-]+\z/
        && ($configuration eq "api" || $configuration eq "implementation");
    $fixture_api_edge{"$from\t$to"} = 1 if $configuration eq "api";
  }
}

my %declared_api_edge;
sub project_api_edge_declared {
  my ($from, $to) = @_;
  return $fixture_api_edge{"$from\t$to"} // 0 if $fixture_base ne "";
  my $key = "$from\t$to";
  return $declared_api_edge{$key} if exists $declared_api_edge{$key};
  my $build = git_bytes("show", "$base:$from/build.gradle.kts");
  $build =~ s{/\*.*?\*/}{ }sg;
  $build =~ s{//[^\n]*}{ }g;
  return $declared_api_edge{$key} =
    $build =~ /\bapi\s*\(\s*project\s*\(\s*["']:\Q$to\E["']\s*\)\s*\)/ ? 1 : 0;
}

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

sub signature_dependency_allowed_by_api_edge {
  my ($exporting, $dependency_project) = @_;
  my $exporting_project = $proposed_symbol_project{$exporting} // "";
  return 0 if $exporting_project eq "" || $dependency_project eq "";
  return project_api_edge_declared($exporting_project, $dependency_project);
}

sub reviewed_provider_signature_dependency_allowed {
  my ($exporter, $dependency) = @_;
  my $exporter_project = $proposed_symbol_project{$exporter};
  my $exporter_source = $proposed_symbol_source{$exporter};
  return 1 unless defined($exporter_project) && defined($exporter_source);
  my $exporter_family = reviewed_provider_family(
    $exporter_project, $exporter, $exporter_source);
  return 1 unless defined $exporter_family;
  return 1
    if $dependency eq $exporter_family->{top}
      || index($dependency, "$exporter_family->{top}.") == 0;
  my $dependency_family = reviewed_provider_symbol_family($dependency);
  return 0 unless defined $dependency_family;
  return 0 unless exists $proposed_exact_class{$dependency};
  return defined(reviewed_provider_family(
    $proposed_symbol_project{$dependency}, $dependency,
    $proposed_symbol_source{$dependency})) ? 1 : 0;
}

if ($observations_base ne "") {
  if ($epoch eq "R10") {
    fail("observation extraction is not pinned to exact R10 base $r10_base")
      unless $observations_base eq $r10_base;
  } else {
    my $head = git_bytes("rev-parse", "--verify", "HEAD^{commit}");
    $head =~ s/\n\z//;
    fail("R12 observation base must equal HEAD $head")
      unless $observations_base eq $head;
  }
  my $object = git_bytes("rev-parse", "--verify", "$observations_base^{commit}");
  $object =~ s/\n\z//;
  fail("observation base is not a commit: $observations_base")
    unless lc($object) eq lc($observations_base);
} elsif ($fixture_base ne "") {
  fail("fixture base mismatch") unless $base eq $fixture_base;
  for my $path (split(/\n/, $fixture_changed_paths, -1)) {
    next if $path eq "" || $path eq $universal_manifest;
    next unless census_relevant_path($path);
    fail("census-relevant drift from pinned base: $path");
  }
  if ($fixture_changed_paths =~
      /(?:\A|\n)\Q$universal_manifest\E(?:\n|\z)/) {
    fail("manifest-drift fixture requires base and current manifests")
      if $fixture_universal_base eq "" || $fixture_universal_current eq "";
    validate_universal_manifest_delta(
      slurp($fixture_universal_base), slurp($fixture_universal_current));
  }
} else {
  if ($epoch eq "R10") {
    fail("supported-API table is not pinned to exact R10 base $r10_base")
      unless $base eq $r10_base;
  } else {
    fail("R12 supported-API table base must be a full lowercase commit SHA")
      unless $base =~ /\A[0-9a-f]{40}\z/;
  }
  my $object = git_bytes("rev-parse", "--verify", "$base^{commit}");
  $object =~ s/\n\z//;
  fail("base SHA is not a commit: $base") unless lc($object) eq $base;
  my $head = git_bytes("rev-parse", "--verify", "HEAD^{commit}");
  $head =~ s/\n\z//;
  system("git", "-C", $root, "merge-base", "--is-ancestor", $base, $head) == 0
    or fail("pinned base $base is not an ancestor of HEAD $head");

  my %meta_evidence;
  for my $item (split(/;/, $meta[0]->{evidence})) {
    my ($name, $value) = split(/:/, $item, 2);
    $meta_evidence{$name} = $value if defined $value;
  }
  my %pinned_input = (
    "kalxas-sha256" => "config/architecture/kalxas-extraction.paths",
    "bitgong-sha256" => "config/architecture/bitgongjakso-extraction.paths",
    "zw3rk-sha256" => "config/architecture/zw3rk-bean-retained.paths",
    "layers-sha256" => "config/architecture/module-layers.tsv",
  );
  for my $name (sort keys %pinned_input) {
    my $actual = sha256_hex(git_bytes("show", "$base:$pinned_input{$name}"));
    fail("missing or stale pinned hash $name")
      unless defined($meta_evidence{$name}) && $meta_evidence{$name} eq $actual;
  }
  my %census_package_path = map { $_ => 1 } (
    "config/architecture/bean-supported-api.tsv",
    "config/architecture/r12-census-class-tasks.txt",
    "scripts/check-bean-supported-api.sh",
    "scripts/check-node-diagnostics-supported-api.sh",
    "scripts/refresh-bean-supported-api.sh",
    "scripts/test/bean-supported-api-test.sh",
    "scripts/test/node-diagnostics-supported-api-test.sh",
    "lode/handoff/2026-07-26-three-owner-full-local-split.md",
    @allowed_universal_addition_paths,
  );
  my $changed = git_bytes("diff", "--name-only", "-z", $base, "--");
  for my $path (split(/\0/, $changed, -1)) {
    next if $path eq "" || $census_package_path{$path};
    next if $path eq $universal_manifest;
    next unless census_relevant_path($path);
    fail("census-relevant drift from pinned base: $path");
  }
  my $manifest_delta_base =
    $epoch eq "R10" ? $universal_manifest_delta_base : $base;
  my $current_manifest =
    $generated_manifest ne ""
      ? slurp($generated_manifest)
      : slurp("$root/$universal_manifest");
  validate_universal_manifest_delta(
    git_bytes("show", "$manifest_delta_base:$universal_manifest"),
    $current_manifest);

  my @closure = grep { $_->{id} eq "CLOSURE-CURRENT" } @rows;
  fail("missing CLOSURE-CURRENT row") unless @closure == 1;
  fail("resolved Gradle closure must remain explicitly unmeasured/overapproximate")
    unless $closure[0]->{classification} eq "overapproximation"
      && $closure[0]->{purpose} eq "declared-only-resolved-not-measured"
      && $closure[0]->{status} eq "OVERAPPROXIMATION";
  my %closure_evidence;
  for my $item (split(/;/, $closure[0]->{evidence})) {
    my ($name, $value) = split(/:/, $item, 2);
    $closure_evidence{$name} = $value if defined $value;
  }
  my $settings_hash = sha256_hex(git_bytes("show", "$base:settings.gradle.kts"));
  fail("settings closure hash drift")
    unless ($closure_evidence{"settings-sha256"} // "") eq $settings_hash;
  my $ls_tree = git_bytes("ls-tree", "-r", $base);
  my @build_rows = grep {
    my (undef, $path) = split(/\t/, $_, 2);
    defined($path) && $path =~ m{(?:\A|/)build[.]gradle[.]kts\z}
  } split(/\n/, $ls_tree);
  my $build_tree_hash = sha256_hex(join("\n", @build_rows) . "\n");
  fail("build-script closure hash drift")
    unless ($closure_evidence{"build-tree-sha256"} // "") eq $build_tree_hash;

  open my $dep, "-|", "bash", "$root/scripts/check-dependency-direction.sh", $root
    or fail("cannot run complete declared dependency checker: $!");
  my $dep_output = do {
    local $/;
    <$dep>;
  };
  close $dep or fail("declared dependency checker failed");
  if ($epoch eq "R10") {
    fail("declared dependency baseline drift")
      unless $dep_output =~
        m{37 projects; 105 direct main edges; 19 declared test/integration edges};
  } else {
    fail("R12 declared dependency graph is not a complete zero-exception graph")
      unless $dep_output =~
        m{\d+ projects; \d+ direct main edges; \d+ declared test/integration edges; 0 live declared exceptions};
  }

  my (%consumed_provider, %provider_consumer, %provider_owner);
  for my $row (grep { $_->{kind} eq "type" } @rows) {
    $consumed_provider{$row->{provider_project}} = 1;
    $provider_consumer{$row->{provider_project}}{$row->{consumer_project}} = 1;
    $provider_owner{$row->{provider_project}}{$row->{consumer_owner}} = 1;
  }
  my %artifact_row;
  for my $row (grep { $_->{kind} eq "artifact" } @rows) {
    fail("duplicate artifact metadata for $row->{provider_project}")
      if $artifact_row{$row->{provider_project}}++;
    next if $row->{provider_project} eq "node-app";
    next unless $epoch eq "R12";
    fail("malformed artifact evidence deferral for $row->{provider_project}")
      unless evidence_deferral_shape($row) eq "artifact";
    my $expected_owner =
      join("+", sort keys %{$provider_owner{$row->{provider_project}} // {}});
    my $expected_consumer =
      join("+", sort keys %{$provider_consumer{$row->{provider_project}} // {}});
    fail("artifact consumer owner set mismatch for $row->{provider_project}")
      unless $row->{consumer_owner} eq $expected_owner;
    fail("artifact consumer project set mismatch for $row->{provider_project}")
      unless $row->{consumer_project} eq $expected_consumer;
  }
  for my $project (sort keys %consumed_provider) {
    fail("consumed provider lacks artifact metadata: $project")
      unless $artifact_row{$project};
  }
  for my $project (sort keys %artifact_row) {
    fail("stale artifact metadata for unconsumed provider: $project")
      unless $consumed_provider{$project};
  }

  my $layer_bytes = git_bytes("show",
    "$base:config/architecture/module-layers.tsv");
  open my $layers, "<", \$layer_bytes or fail("cannot parse module-layers.tsv");
  <$layers>;
  my (%downstream_project, %declared_downstream_project, %project_owner);
  while (my $line = <$layers>) {
    chomp $line;
    my @field = split(/\t/, $line, -1);
    next unless @field == 9;
    $project_owner{$field[0]} = $field[2];
    if ($field[2] eq "kalxas" || $field[2] eq "bitgongjakso") {
      $downstream_project{$field[0]} = $field[2];
      $declared_downstream_project{$field[0]} = $field[2];
    }
  }
  close $layers;
  for my $row (grep { $_->{kind} eq "type" } @rows) {
    my $owner = $row->{consumer_owner};
    next unless $owner eq "kalxas" || $owner eq "bitgongjakso";
    my $project = $row->{consumer_project};
    fail("conflicting downstream owner for $project")
      if defined($downstream_project{$project})
        && $downstream_project{$project} ne $owner;
    $downstream_project{$project} = $owner;
  }
  my %cross_owner_test_edge;
  if ($epoch eq "R12") {
    for my $line (split(/\n/, $dep_output)) {
      next unless $line =~ /\ATEST\t([^\t]+)\t([^\t]+)\t([^\t]+)\z/;
      my ($consumer, $configuration, $provider) = ($1, $2, $3);
      fail("declared test edge names an unclassified consumer: $consumer")
        unless defined $project_owner{$consumer};
      fail("declared test edge names an unclassified provider: $provider")
        unless defined $project_owner{$provider};
      next if $project_owner{$consumer} eq $project_owner{$provider};
      $cross_owner_test_edge{$consumer}{"$configuration:$provider"} = 1;
    }
    my $pkg07c2_live =
      $cross_owner_test_edge{"tx-fuzzer"}{
        "integrationTestImplementation:node-app"
      } // 0;
    my $expected_global_remediation = $pkg07c2_live
      ? "PKG-07C2,PKG-16C,PKG-16D"
      : "PKG-16C,PKG-16D";
    fail("global closure remediation differs from exact declared graph")
      unless $closure[0]->{remediation} eq $expected_global_remediation;
  }

  my @configuration_name =
    qw(annotationProcessor compileClasspath runtimeClasspath test-family);
  my %configuration_row;
  for my $row (grep { $_->{kind} eq "configuration" } @rows) {
    my $key = "$row->{consumer_project}\t$row->{provider_symbol}";
    fail("duplicate configuration metadata: $key")
      if exists $configuration_row{$key};
    $configuration_row{$key} = $row;
    fail("configuration owner mismatch for $row->{consumer_project}: expected "
      . ($downstream_project{$row->{consumer_project}} // "<missing>")
      . ", found $row->{consumer_owner}")
      unless ($downstream_project{$row->{consumer_project}} // "")
        eq $row->{consumer_owner};
  }
  for my $project (sort keys %downstream_project) {
    for my $configuration (@configuration_name) {
      fail("missing configuration metadata: $project/$configuration")
        unless $configuration_row{"$project\t$configuration"};
    }
    if ($epoch eq "R12") {
      my @edge = sort keys %{$cross_owner_test_edge{$project} // {}};
      my $expected_test_evidence;
      if (@edge) {
        $expected_test_evidence =
          "declared-cross-owner-test-edges:" . join(",", @edge);
      } else {
        my $build = git_bytes("show", "$base:$project/build.gradle.kts");
        my $has_verified_external_node_distribution =
             $build =~
               /register\s*<\s*JvmTestSuite\s*>\s*\(\s*"distributionTest"\s*\)/
          && $build =~
               /tasks[.]named\s*<\s*Test\s*>\s*\(\s*"distributionTest"\s*\)/
          && $build =~
               /providers[.]gradleProperty\s*\(\s*"nodeDistribution"\s*\)/
          && $build =~
               /systemProperty\s*\(\s*"cardano[.]bean[.]node[.]distribution"\s*,/
          && $build =~ /resolve\s*\(\s*"bin\/cardano-bean"\s*\)[.]isFile/;
        $expected_test_evidence = $has_verified_external_node_distribution
          ? "external-verified-node-distribution:distributionTest;"
            . "no-declared-cross-owner-test-edge"
          : "no-declared-cross-owner-test-edge";
      }
      fail("test-family evidence differs from exact declared graph/build: $project")
        unless $configuration_row{"$project\ttest-family"}->{evidence}
          eq $expected_test_evidence;
    }
  }
  my $expected_configuration_count =
    scalar(keys %downstream_project) * scalar(@configuration_name);
  fail("stale or unknown configuration metadata")
    unless keys(%configuration_row) == $expected_configuration_count;

  my %application;
  for my $project (sort keys %declared_downstream_project) {
    my $build = git_bytes("show", "$base:$project/build.gradle.kts");
    $application{$declared_downstream_project{$project}}{$project} = 1
      if $build =~ /(?:\A|\n)[ \t]*(?:application|id[ \t]*\([ \t]*["']application["'][ \t]*\))[ \t]*(?:\n|\z)/;
  }
  my %distribution_row;
  for my $row (grep { $_->{kind} eq "distribution" } @rows) {
    fail("duplicate distribution metadata for $row->{consumer_owner}")
      if exists $distribution_row{$row->{consumer_owner}};
    $distribution_row{$row->{consumer_owner}} = $row;
    fail("malformed distribution evidence deferral for $row->{consumer_owner}")
      if $epoch eq "R12"
        && evidence_deferral_shape($row) ne "distribution";
  }
  fail("distribution metadata must contain exactly Kalxas and Bitgongjakso")
    unless keys(%distribution_row) == 2
      && $distribution_row{kalxas}
      && $distribution_row{bitgongjakso};
  for my $owner (qw(kalxas bitgongjakso)) {
    my $expected = join("+", sort keys %{$application{$owner} // {}});
    fail("empty committed application inventory for $owner") if $expected eq "";
    fail("distribution application inventory mismatch for $owner")
      unless $distribution_row{$owner}->{consumer_project} eq $expected
        && $distribution_row{$owner}->{evidence}
          eq "$epoch_lower-committed-application-plugin-inventory";
    if ($epoch eq "R12") {
      my $expected_remediation =
        $owner eq "kalxas" ? "PKG-16C"
          : scalar(grep { $_ eq "benchmark" || $_ eq "node-app" }
              keys %{$application{$owner} // {}})
            ? "LEAN-05,PKG-16D"
            : "PKG-16D";
      fail("distribution remediation differs from exact application inventory for $owner")
        unless $distribution_row{$owner}->{remediation}
          eq $expected_remediation;
    }
  }
}

sub parse_observations {
  my ($bytes, $description) = @_;
  fail("empty observations: $description") if $bytes eq "";
  fail("$description contains CR bytes") if index($bytes, "\r") >= 0;
  open my $fh, "<", \$bytes or fail("cannot parse $description");
  my $head = <$fh>;
  chomp $head if defined $head;
  fail("malformed observation header in $description")
    unless defined($head) && $head eq $observation_header;
  my @observation;
  my %seen;
  while (my $line = <$fh>) {
    chomp $line;
    next if $line eq "";
    my @field = split(/\t/, $line, -1);
    fail("$description: expected 8 fields") unless @field == 8;
    fail("$description: duplicate observation") if $seen{$line}++;
    push @observation, {
      consumer_owner => $field[0], consumer_project => $field[1],
      consumer_path => $field[2], scope => $field[3],
      provider_project => $field[4], provider_symbol => $field[5],
      provider_source => $field[6], evidence => $field[7],
    };
  }
  close $fh;
  return sort {
    join("\t", map { $a->{$_} } qw(consumer_owner consumer_project consumer_path
      scope provider_project provider_symbol provider_source evidence))
      cmp
    join("\t", map { $b->{$_} } qw(consumer_owner consumer_project consumer_path
      scope provider_project provider_symbol provider_source evidence))
  } @observation;
}

sub generate_observations {
  my ($base_sha) = @_;
  my $manifest_path = "config/architecture/kalxas-extraction.paths";
  my $manifest = git_bytes("show", "$base_sha:$manifest_path");
  open my $mf, "<", \$manifest or fail("cannot parse $manifest_path at $base_sha");
  my $manifest_header = <$mf>;
  my (%literal, @tree);
  while (my $line = <$mf>) {
    chomp $line;
    my @field = split(/\t/, $line, -1);
    next unless @field == 9 && $field[0] eq "classify";
    my $row = {
      disposition => $field[1], match => $field[2], source => $field[3],
      resolver => $field[6],
    };
    if ($row->{match} eq "literal") {
      push @{$literal{$row->{source}}}, $row;
    } else {
      push @tree, $row;
    }
  }
  close $mf;

  my $tree_bytes = git_bytes("ls-tree", "-rz", "-r", "--name-only", $base_sha);
  my @paths = grep { $_ ne "" } split(/\0/, $tree_bytes, -1);
  my (%classification, %manifest_row);
  for my $path (@paths) {
    my @matches = @{$literal{$path} // []};
    push @matches, grep {
      $path eq $_->{source} || index($path, "$_->{source}/") == 0
    } @tree;
    fail("base manifest does not classify $path exactly once") unless @matches == 1;
    $classification{$path} = $matches[0]->{disposition};
    $manifest_row{$path} = $matches[0];
  }

  my %consumer;
  for my $path (@paths) {
    next unless $path =~ m{\A[^/]+/src/main/java/.+[.]java\z};
    my $disposition = $classification{$path};
    if ($disposition eq "kalxas-moved") {
      $consumer{$path} = "kalxas";
    } elsif ($disposition eq "bitgongjakso-moved") {
      $consumer{$path} = "bitgongjakso";
    } elsif ($disposition eq "conditional"
        && $path =~ m{\A(?:node-app|benchmark)/src/main/java/}) {
      $consumer{$path} = "bitgongjakso";
    } elsif ($disposition eq "conditional"
        && $path =~ m{\Abean-commons/src/main/java/}) {
      $consumer{$path} = "bitgongjakso";
    }
  }

  my (%top_source, %top_project, %top_package, %top_disposition);
  my %source_bytes;
  for my $path (@paths) {
    next unless $path =~ m{\A([^/]+)/src/main/java/.+[.]java\z};
    my $project = $1;
    my $bytes = git_bytes("show", "$base_sha:$path");
    $source_bytes{$path} = $bytes;
    my ($package) = $bytes =~ /^package\s+([A-Za-z_][A-Za-z0-9_.]*)\s*;/m;
    next unless defined $package;
    (my $simple = $path) =~ s{.*/}{};
    $simple =~ s/[.]java\z//;
    my $fqcn = "$package.$simple";
    $top_source{$fqcn} = $path;
    $top_project{$fqcn} = $project;
    $top_package{$fqcn} = $package;
    $top_disposition{$fqcn} = $classification{$path};
  }

  if ($fixture_base eq "") {
    my %consumer_project;
    for my $path (keys %consumer) {
      my ($project) = split(m{/}, $path, 2);
      $consumer_project{$project} = 1;
    }
    for my $project (sort keys %consumer_project) {
      my $classes = "$root/$project/build/classes/java/main";
      next unless -d $classes;
      find({
        no_chdir => 1,
        wanted => sub {
          return unless $File::Find::name =~ /[.]class\z/;
          my @stat = lstat($File::Find::name);
          fail("unsafe compiled consumer class: $File::Find::name")
            unless @stat && -f _ && !-l _;
          my $relative = substr(
            $File::Find::name, length($classes) + 1
          );
          fail("compiled consumer class escaped classes root: $File::Find::name")
            if $relative eq "" || $relative =~ m{\A/};
          (my $top = $relative) =~ s/[.]class\z//;
          $top =~ s/\$.*\z//;
          $top =~ s{/}{.}g;
          fail("compiled consumer class has no committed top-level source: "
              . "$project:$relative")
            unless exists($top_source{$top})
              && $top_project{$top} eq $project;
        },
      }, $classes);
    }
  }

  if ($fixture_base eq "" && $observations_base eq "") {
    my @service_resources = grep { m{/src/main/resources/META-INF/services/} } @paths;
    my @service_loaders = grep {
      index($source_bytes{$_} // "", "ServiceLoader") >= 0
    } keys %source_bytes;
    my @service_rows = grep { $_->{kind} eq "service" } @rows;
    if (@service_resources || @service_loaders) {
      fail("service-loader/resource closure changed but has no exact service rows")
        if @service_rows == 1 && $service_rows[0]->{provider_symbol} eq "none-at-base";
    } else {
      fail("zero service closure is not recorded exactly")
        unless @service_rows == 1
          && $service_rows[0]->{provider_symbol} eq "none-at-base";
    }

    my %runtime_native_project;
    for my $path (keys %source_bytes) {
      next unless $classification{$path} eq "zw3rk-retained";
      next unless $source_bytes{$path} =~
        /(?:System[.]load(?:Library)?|Linker[.]nativeLinker|SymbolLookup[.]libraryLookup)/;
      my ($project) = split(m{/}, $path, 2);
      $runtime_native_project{$project} = 1;
    }
    my %restricted_native_project;
    my $storage_build = git_bytes("show", "$base_sha:storage/build.gradle.kts");
    $restricted_native_project{storage} = 1
      if storage_native_access_current(
        \%source_bytes, \%classification, $storage_build);
    my %native_row;
    for my $row (grep { $_->{kind} eq "native" } @rows) {
      fail("duplicate native closure metadata for $row->{provider_project}")
        if exists $native_row{$row->{provider_project}};
      $native_row{$row->{provider_project}} = $row;
      fail("malformed native evidence deferral: $row->{id}")
        if $epoch eq "R12"
          && evidence_deferral_shape($row) ne "native";
    }
    my @crypto_native = grep { $_->{id} eq "NATIVE-CRYPTO" } @rows;
    fail("NATIVE-CRYPTO must record the exact base native bundle")
      unless @crypto_native == 1
        && $crypto_native[0]->{provider_symbol}
          eq "libsodium+blst+ed25519batch+libsecp256k1"
        && $crypto_native[0]->{evidence} =~ /(?:\A|[+])flake-native-bundle(?:[+]|\z)/;
    my $base_flake = git_bytes("show", "$base_sha:flake.nix");
    fail("base flake no longer evidences the libsecp256k1 runtime bundle")
      unless $base_flake =~ /libsecp256k1[.]so/
        && $base_flake =~ /cardano[.]bean[.]libsecp256k1[.]path/;
    my %nonprohibited_project = map {
      $_->{provider_project} => 1
    } grep {
      $_->{kind} eq "type" && $_->{classification} ne "prohibited"
    } @rows;
    my %native_evidence_project = map { $_ => 1 } (
      keys(%runtime_native_project), keys(%restricted_native_project));
    for my $project (sort keys %native_evidence_project) {
      next unless native_project_requires_row(
        $project, \%runtime_native_project, \%restricted_native_project);
      next unless $nonprohibited_project{$project};
      fail("native project lacks explicit native closure row: $project")
        unless $native_row{$project};
    }
    if ($epoch eq "R12") {
      for my $project (sort keys %native_row) {
        fail("stale native closure metadata for $project")
          unless native_row_source_current(
              $native_row{$project},
              \%runtime_native_project,
              \%restricted_native_project)
            && $nonprohibited_project{$project};
      }
    }
  }

  my $resolve_provider = sub {
    my ($candidate) = @_;
    my $probe = $candidate;
    while (1) {
      return $probe if exists $top_source{$probe};
      last unless $probe =~ s/[.][^.]+\z//;
    }
    return;
  };

  my @observation;
  my %observed;
  for my $path (sort keys %consumer) {
    my $owner = $consumer{$path};
    my ($project) = split(m{/}, $path, 2);
    my $bytes = $source_bytes{$path};
    my %explicit_declaring;
    while ($bytes =~ /^import\s+(static\s+)?(com[.]zw3rk[.]bean[.][A-Za-z0-9_.*]+)\s*;/mg) {
      my ($static, $imported) = ($1, $2);
      if ($imported =~ /[.][*]\z/) {
        my $line = join("\t", $owner, $project, $path, "wildcard", "-",
          $imported, "-", "explicit-import");
        push @observation, $line unless $observed{$line}++;
        next;
      }
      my $declaring = $resolve_provider->($imported);
      next unless defined $declaring;
      next if exists($consumer{$top_source{$declaring}})
        && $consumer{$top_source{$declaring}} eq $owner;
      next unless $top_disposition{$declaring} eq "zw3rk-retained";
      my $symbol = $static ? $declaring : $imported;
      $explicit_declaring{$declaring} = 1;
      my $evidence = $static ? "static-import-declaring-type" : "explicit-import";
      my $line = join("\t", $owner, $project, $path, "production",
        $top_project{$declaring}, $symbol, $top_source{$declaring}, $evidence);
      push @observation, $line unless $observed{$line}++;
    }

    my $lexed = $bytes;
    $lexed =~ s{/\*.*?\*/}{ }sg;
    $lexed =~ s{//[^\n]*}{ }g;
    $lexed =~ s{"(?:\\.|[^"\\])*"}{"..." }sg;
    $lexed =~ s{'(?:\\.|[^'\\])*'}{'x'}sg;
    $lexed =~ s/^import\s+.*?;//mg;

    while ($lexed =~ /\b(com[.]zw3rk[.]bean(?:[.][A-Za-z_][A-Za-z0-9_]*)+)/g) {
      my $candidate = $1;
      my $declaring = $resolve_provider->($candidate);
      next unless defined $declaring;
      next if $explicit_declaring{$declaring};
      next if exists($consumer{$top_source{$declaring}})
        && $consumer{$top_source{$declaring}} eq $owner;
      next unless $top_disposition{$declaring} eq "zw3rk-retained";
      my $line = join("\t", $owner, $project, $path, "production",
        $top_project{$declaring}, $declaring, $top_source{$declaring},
        "fully-qualified");
      push @observation, $line unless $observed{$line}++;
    }

    my ($package) = $bytes =~ /^package\s+([A-Za-z_][A-Za-z0-9_.]*)\s*;/m;
    if (defined $package) {
      for my $declaring (sort keys %top_source) {
        next unless $top_package{$declaring} eq $package;
        next unless $top_disposition{$declaring} eq "zw3rk-retained";
        next if $top_source{$declaring} eq $path;
        (my $simple = $declaring) =~ s/.*[.]//;
        next unless $lexed =~ /\b\Q$simple\E\b/;
        my $line = join("\t", $owner, $project, $path, "production",
          $top_project{$declaring}, $declaring, $top_source{$declaring},
        "same-package-lexical");
      push @observation, $line unless $observed{$line}++;
      }
    }
  }

  my @parsed = parse_observations(
    $observation_header . "\n" . join("\n", sort @observation) . "\n",
    "generated base observations");

  # Compiled bytecode is authoritative for fully-qualified and same-package references. Source
  # observations remain separately labelled so their historic counts are reproducible.
  if ($fixture_base eq "") {
    my %consumer_project = map {
      my ($project) = split(m{/}, $_, 2);
      $project => 1
    } keys %consumer;
    for my $project (sort keys %consumer_project) {
      my $classes = "$root/$project/build/classes/java/main";
      fail("missing compiled classes for bytecode census: $classes "
        . "(run nix develop -c gradle classes first)") unless -d $classes;
      open my $jdeps, "-|", "jdeps", "-verbose:class", "-filter:none", $classes
        or fail("cannot run jdeps for $project: $!");
      while (my $line = <$jdeps>) {
        next unless $line =~ /^\s+(\S+)\s+->\s+(com[.]zw3rk[.]bean[.]\S+)/;
        my ($origin, $dependency) = ($1, $2);
        (my $origin_top = $origin) =~ s/\$.*\z//;
        my $origin_path = $top_source{$origin_top};
        next unless defined($origin_path) && exists($consumer{$origin_path});
        (my $dependency_dotted = $dependency) =~ s/\$/./g;
        my $declaring = $resolve_provider->($dependency_dotted);
        next unless defined $declaring;
        next if exists($consumer{$top_source{$declaring}})
          && $consumer{$top_source{$declaring}} eq $consumer{$origin_path};
        next unless $top_disposition{$declaring} eq "zw3rk-retained";
        my ($consumer_project_name) = split(m{/}, $origin_path, 2);
        my $record = {
          consumer_owner => $consumer{$origin_path},
          consumer_project => $consumer_project_name,
          consumer_path => $origin_path,
          scope => "production",
          provider_project => $top_project{$declaring},
          provider_symbol => $dependency_dotted,
          provider_source => $top_source{$declaring},
          evidence => "jdeps-bytecode",
        };
        my $key = join("\t", map { $record->{$_} } qw(
          consumer_owner consumer_project consumer_path scope provider_project
          provider_symbol provider_source evidence));
        push @parsed, $record unless $observed{$key}++;
      }
      close $jdeps or fail("jdeps failed for $project");
    }
  }
  return sort {
    join("\t", map { $a->{$_} } qw(consumer_owner consumer_project consumer_path
      scope provider_project provider_symbol provider_source evidence))
      cmp
    join("\t", map { $b->{$_} } qw(consumer_owner consumer_project consumer_path
      scope provider_project provider_symbol provider_source evidence))
  } @parsed;
}

exit 0 if $preflight_only;

my @observations;
if ($observation_path ne "") {
  @observations = parse_observations(slurp($observation_path), $observation_path);
} else {
  @observations = generate_observations(
    $observations_base ne "" ? $observations_base : $base);
}

if ($emit_observations) {
  print "$observation_header\n";
  for my $observation (@observations) {
    print join("\t", map { $observation->{$_} } qw(
      consumer_owner consumer_project consumer_path scope provider_project
      provider_symbol provider_source evidence)), "\n";
  }
  exit 0;
}

my %row_by_key;
for my $row (grep { $_->{kind} eq "type" } @rows) {
  my $key = join("\t", map { $row->{$_} } qw(
    consumer_owner consumer_project consumer_path provider_project provider_symbol
    provider_source));
  fail("$table_path:$row->{line}: duplicate type key") if exists $row_by_key{$key};
  $row_by_key{$key} = $row;
}

my %seen_row;
my $test_observations = 0;
for my $observation (@observations) {
  if ($observation->{scope} eq "test") {
    ++$test_observations;
    next;
  }
  if ($observation->{scope} eq "wildcard") {
    fail("cross-owner wildcard import: $observation->{consumer_path} -> "
      . "$observation->{provider_symbol}");
  }
  if ($observation->{scope} =~ /\A(?:closure|native|service|distribution)\z/) {
    fail("unclassified $observation->{scope} observation: "
      . "$observation->{consumer_path} -> "
      . "$observation->{provider_symbol}");
  }
  if ($observation->{scope} eq "api-generated-class") {
    fail("unclassified generated class under proposed provider source: "
      . $observation->{provider_symbol})
      unless $classified_exact_symbol{$observation->{provider_symbol}};
    next;
  }
  if ($observation->{scope} eq "api-signature") {
    my $exporting = $observation->{consumer_path};
    if (exists $proposed_exact_class{$exporting}) {
      my $dependency = $observation->{provider_symbol};
      next if $dependency eq $exporting;
      fail("proposed-supported signature leaks hard-denied type: $exporting -> "
        . $dependency)
        if hard_denied($observation->{provider_project}, $dependency);
      my $dependency_project = compiled_project_for_symbol($dependency);
      fail("proposed-supported signature has ambiguous, unresolved, or sourceless type: "
        . "$exporting -> $dependency")
        if $dependency_project eq "";
      fail("reviewed provider signature leaks an unreviewed Bean type: "
          . "$exporting -> $dependency")
        unless reviewed_provider_signature_dependency_allowed(
          $exporting, $dependency);
      next if signature_dependency_allowed_by_api_edge(
        $exporting, $dependency_project);
      fail("proposed-supported signature leaks adapter/prohibited/unclassified type: "
        . "$exporting -> $dependency")
        unless exists $proposed_exact_class{$dependency};
    }
    next;
  }
  next unless $observation->{scope} eq "production";
  if (hard_denied($observation->{provider_project}, $observation->{provider_symbol})) {
    my $key = join("\t", map { $observation->{$_} } qw(
      consumer_owner consumer_project consumer_path provider_project provider_symbol
      provider_source));
    my $row = $row_by_key{$key};
    fail("hard-denied production dependency lacks exact prohibited row: "
      . "$observation->{consumer_path} -> $observation->{provider_symbol}")
      unless defined($row) && $row->{classification} eq "prohibited";
  }
  my $key = join("\t", map { $observation->{$_} } qw(
    consumer_owner consumer_project consumer_path provider_project provider_symbol
    provider_source));
  my $row = $row_by_key{$key};
  fail("unclassified production dependency: $observation->{consumer_path} -> "
    . "$observation->{provider_symbol}") unless defined $row;
  $seen_row{$row->{id}} = 1;
}

for my $row (grep { $_->{kind} eq "type" } @rows) {
  fail("stale type row $row->{id}: $row->{consumer_path} -> $row->{provider_symbol}")
    unless $seen_row{$row->{id}};
}

my ($api_types_checked, $api_edges_checked) = (0, 0);
my ($source_classes_checked, $source_edges_checked) = (0, 0);
if ($fixture_base eq "") {
  my %proposed_symbol = map { $_ => 1 } keys %proposed_exact_class;
  my %symbol_for_class = reverse %proposed_exact_class;
  my %scan_class = map { $_ => 1 } values %proposed_exact_class;
  for my $top_class (sort keys %whole_source_top_class) {
    fail("missing top-level class for API-only source closure: $top_class")
      unless -f $top_class;
    $scan_class{$top_class} = 1;
    (my $nested_glob = $top_class) =~ s/[.]class\z/\$*.class/;
    $scan_class{$_} = 1 for glob($nested_glob);
  }
  for my $class_file (sort keys %scan_class) {
    fail("missing class for API-only closure: $class_file") unless -f $class_file;
    ++$source_classes_checked;
    my $symbol = $symbol_for_class{$class_file};
    ++$api_types_checked if defined $symbol;
    my $exporter = $symbol;
    if (!defined $exporter) {
      (my $top_class = $class_file) =~ s/\$.*[.]class\z/.class/;
      my $top_symbol = $proposed_top_symbol{$top_class};
      fail("cannot map API-only source class: $class_file") unless defined $top_symbol;
      if ($class_file eq $top_class) {
        $exporter = $top_symbol;
      } else {
        my $nested = substr($class_file, length($top_class) - length(".class"));
        $nested =~ s/\A\$//;
        $nested =~ s/[.]class\z//;
        $nested =~ s/\$/./g;
        $exporter = "$top_symbol.$nested";
      }
    }
    fail("unclassified generated class under proposed provider source: $exporter")
      unless $classified_exact_symbol{$exporter};
    open my $jdeps, "-|", "jdeps", "--api-only", "-verbose:class",
      "-filter:none", $class_file
      or fail("cannot run jdeps --api-only for $exporter: $!");
    while (my $line = <$jdeps>) {
      next unless $line =~
        /^\s+\S+\s+->\s+(com[.]zw3rk[.]bean[.]\S+)/;
      (my $dependency = $1) =~ s/\$/./g;
      ++$source_edges_checked;
      next unless defined $symbol;
      ++$api_edges_checked;
      next if $dependency eq $exporter;
      fail("proposed-supported signature leaks hard-denied type: "
        . "$exporter -> $dependency")
        if hard_denied("-", $dependency);
      my $dependency_project = compiled_project_for_symbol($dependency);
      fail("proposed-supported signature has ambiguous, unresolved, or sourceless type: "
        . "$exporter -> $dependency")
        if $dependency_project eq "";
      fail("reviewed provider signature leaks an unreviewed Bean type: "
          . "$exporter -> $dependency")
        unless reviewed_provider_signature_dependency_allowed(
          $exporter, $dependency);
      next if signature_dependency_allowed_by_api_edge(
        $exporter, $dependency_project);
      fail("proposed-supported signature leaks adapter/prohibited/unclassified type: "
        . "$exporter -> $dependency")
        unless $proposed_symbol{$dependency};
    }
    close $jdeps or fail("jdeps --api-only failed for $exporter");
  }
  fail("API-only exact-class coverage mismatch")
    unless $api_types_checked == scalar(keys %proposed_exact_class);
}

my @remediation = grep {
  $_->{classification} eq "adapter-needed"
    || $_->{classification} eq "prohibited"
    || $_->{classification} eq "overapproximation"
    || $_->{status} eq "REMEDIATION-REQUIRED"
    || $_->{status} eq "BLOCKED-D04B"
    || $_->{status} eq "BLOCKED-D06"
    || $_->{status} eq "OVERAPPROXIMATION"
} @rows;

my @source_remediation =
  grep { $_->{kind} eq "type" } @remediation;
my @evidence_deferred =
  grep { evidence_deferral_shape($_) ne "" } @rows;
my @unexpected_non_source = grep {
  my $deferrable =
    $_->{kind} =~ /\A(?:artifact|native|configuration|distribution)\z/
      || $_->{id} eq "CLOSURE-CURRENT";
  $_->{kind} ne "type" && evidence_deferral_shape($_) eq ""
    && ($deferrable
      || $_->{classification} eq "adapter-needed"
      || $_->{classification} eq "prohibited"
      || $_->{classification} eq "overapproximation"
      || $_->{status} =~ /\A(?:REMEDIATION-REQUIRED|BLOCKED-D04B|BLOCKED-D06|OVERAPPROXIMATION)\z/)
} @rows;
my %evidence_deferral_count;
++ $evidence_deferral_count{evidence_deferral_shape($_)}
  for @evidence_deferred;

my @type_rows = grep { $_->{kind} eq "type" } @rows;
my %symbol;
my %owner_symbol;
my %classification_count;
for my $row (@type_rows) {
  $symbol{$row->{provider_symbol}} = 1;
  $owner_symbol{"$row->{consumer_owner}\t$row->{provider_symbol}"} = 1;
  ++$classification_count{$row->{classification}};
}

print "BASE $base\n";
print "STATUS " . ($require_source_closed ? "SOURCE_CLOSURE_CHECK" : "PROPOSAL_ONLY") . "\n";
print "types=" . scalar(@type_rows)
  . " distinct_symbols=" . scalar(keys %symbol)
  . " owner_symbols=" . scalar(keys %owner_symbol);
if ($fixture_base eq "") {
  print " test_sources=EXCLUDED_NOT_SCANNED\n";
} else {
  print " fixture_test_observations_excluded=$test_observations\n";
}
print "proposed_api_symbols=" . scalar(keys %proposed_exact_class)
  . " nested_api_symbols=" . scalar(keys %proposed_nested) . "\n";
print "bytecode_api_types=$api_types_checked bytecode_api_edges=$api_edges_checked\n";
print "source_api_classes=$source_classes_checked source_api_edges=$source_edges_checked\n";
for my $classification (sort keys %classification_count) {
  print "$classification=$classification_count{$classification}\n";
}
print "remediation_rows=" . scalar(@remediation) . "\n";
print "$authority\n";
if ($require_remediated) {
  print STDERR "NOT_D02B_NOT_PUBLICATION_AUTHORITY\n";
  fail("--require-remediated: " . scalar(@remediation)
    . " remediation/blocked/overapproximation rows remain") if @remediation;
  print "NOT_D02B_NOT_PUBLICATION_AUTHORITY\n";
}
if ($require_source_closed) {
  print "source_remediation_rows=" . scalar(@source_remediation)
    . " evidence_deferred_rows=" . scalar(@evidence_deferred)
    . " unexpected_non_source_rows=" . scalar(@unexpected_non_source) . "\n";
  print "evidence_deferrals"
    . " artifact=" . ($evidence_deferral_count{artifact} // 0)
    . " native=" . ($evidence_deferral_count{native} // 0)
    . " configuration=" . ($evidence_deferral_count{configuration} // 0)
    . " distribution=" . ($evidence_deferral_count{distribution} // 0)
    . " closure-current=" . ($evidence_deferral_count{"closure-current"} // 0)
    . "\n";
  print "EVIDENCE_STATUS DEFERRED_NOT_EVALUATED\n";
  print "NOT_D02B_NOT_PUBLICATION_AUTHORITY\n";
  print "NOT_EVIDENCE_NOT_CUT_AUTHORITY\n";
  fail("--require-source-closed: " . scalar(@source_remediation)
    . " kind=type remediation rows remain") if @source_remediation;
  fail("--require-source-closed: " . scalar(@unexpected_non_source)
    . " unexpected non-source rows remain") if @unexpected_non_source;
  print "STATUS SOURCE_CLOSED\n";
}
PERL
}

if [[ -n "$GENERATED_EVIDENCE_ROOT" ]]; then
  run_validation "$GENERATED_EVIDENCE_ROOT" 1
  EXPECTED_R12_CENSUS_TASKS=(
    :bean-commons:classes
    :bean-index:classes
    :bean-wallet:classes
    :dex-pending:classes
    :kalxas-chain-adapter:classes
    :kalxas-chain-model:classes
    :node-app:classes
    :node-diagnostics:classes
    :node-ops-forge:classes
    :node-ops-perf:classes
    :node-ops-tools:classes
    :relay-app:classes
    :relay-runtime:classes
    :sentry-agent:classes
    :sentry-coordinator:classes
    :sentry-domain:classes
    :sentry-enricher:classes
    :sentry-event:classes
    :sentry-forktracker:classes
    :sentry-ingest:classes
    :sentry-protocol:classes
    :sentry-spool:classes
    :sentry-validator:classes
    :tx-fuzzer:classes
  )
  R12_CENSUS_TASKS=()
  while IFS= read -r r12_census_task; do
    [[ "$r12_census_task" =~ ^:[a-z0-9][a-z0-9-]*:classes$ ]] || {
      printf '✗ malformed committed R12 census class task\n' >&2
      exit 1
    }
    R12_CENSUS_TASKS+=("$r12_census_task")
  done <"$SOURCE_ROOT/config/architecture/r12-census-class-tasks.txt"
  [[ "${#R12_CENSUS_TASKS[@]}" -eq 24 ]] || {
    printf '✗ committed R12 census class task count differs from 24\n' >&2
    exit 1
  }
  [[ "$(printf '%s\n' "${R12_CENSUS_TASKS[@]}" \
      | LC_ALL=C sort -u | wc -l | tr -d ' ')" -eq 24 ]] || {
    printf '✗ committed R12 census class task domain contains a duplicate\n' >&2
    exit 1
  }
  for ((r12_task_index = 0; r12_task_index < 24; ++r12_task_index)); do
    [[ "${R12_CENSUS_TASKS[$r12_task_index]}" == \
      "${EXPECTED_R12_CENSUS_TASKS[$r12_task_index]}" ]] || {
      printf '✗ committed R12 census class task domain differs from the exact 24-project domain\n' >&2
      exit 1
    }
  done
  gradle --no-daemon --no-build-cache --rerun-tasks --max-workers=1 \
    "${R12_CENSUS_TASKS[@]}" >&2
  verify_generated_evidence_postbuild
  run_validation "$GENERATED_EVIDENCE_ROOT" 0
  verify_generated_evidence_postbuild
  cd "$SOURCE_ROOT"
else
  run_validation "$ROOT" 0
fi
