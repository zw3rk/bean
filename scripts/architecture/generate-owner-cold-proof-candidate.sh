#!/usr/bin/env bash
# Generate immutable, unreviewed dependency proof inputs from one exact owner cut.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
repository=
cut_sha=
version=
owner=
artifact_repository=
artifact_tuple=
output=
gradle=gradle

usage() {
  cat <<'USAGE'
Usage: generate-owner-cold-proof-candidate.sh \
  --repository CLEAN_GIT_TOP \
  --cut-sha SHA \
  --version VERSION \
  --owner zw3rk|bitgongjakso|kalxas \
  --artifact-repository VERIFIED_REPOSITORY \
  --artifact-tuple TUPLE_FILE \
  --output ABSENT_ABSOLUTE_DIRECTORY \
  [--gradle GRADLE_EXECUTABLE]

The output is an immutable review candidate, not a reviewed owner proof bundle.
This command never changes Generated origins to Reviewed and never invokes the split runner.
USAGE
}

fail() {
  printf 'generate-owner-cold-proof-candidate: %s\n' "$*" >&2
  exit 1
}

while (($#)); do
  case "$1" in
    --repository)
      shift
      repository=${1-}
      ;;
    --cut-sha)
      shift
      cut_sha=${1-}
      ;;
    --version)
      shift
      version=${1-}
      ;;
    --owner)
      shift
      owner=${1-}
      ;;
    --artifact-repository)
      shift
      artifact_repository=${1-}
      ;;
    --artifact-tuple)
      shift
      artifact_tuple=${1-}
      ;;
    --output)
      shift
      output=${1-}
      ;;
    --gradle)
      shift
      gradle=${1-}
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      fail "unknown option: $1"
      ;;
  esac
  shift
done

[[ -n "$repository" ]] || fail "--repository is required"
[[ -n "$cut_sha" ]] || fail "--cut-sha is required"
[[ -n "$version" ]] || fail "--version is required"
[[ -n "$owner" ]] || fail "--owner is required"
[[ -n "$artifact_repository" ]] || fail "--artifact-repository is required"
[[ -n "$artifact_tuple" ]] || fail "--artifact-tuple is required"
[[ -n "$output" ]] || fail "--output is required"
[[ -n "$gradle" ]] || fail "--gradle must not be empty"
[[ "$owner" == zw3rk || "$owner" == bitgongjakso || "$owner" == kalxas ]] \
  || fail "unsupported owner: $owner"
[[ "$cut_sha" =~ ^[0-9a-f]{40}$ ]] \
  || fail "CUT_SHA must be a full lowercase commit SHA"
expected_version="0.1.0-cut.${cut_sha:0:12}"
[[ "$version" == "$expected_version" ]] \
  || fail "version must be derived from the full CUT_SHA as $expected_version"

canonical_existing_directory() {
  local path=$1
  local label=$2
  [[ -n "$path" && -d "$path" && ! -L "$path" ]] \
    || fail "$label must be an existing non-symlink directory"
  (cd "$path" && pwd -P)
}

canonical_existing_file() {
  local path=$1
  local label=$2
  [[ -n "$path" && -f "$path" && ! -L "$path" ]] \
    || fail "$label must be an existing non-symlink regular file"
  local name parent
  name=${path##*/}
  parent=${path%/*}
  [[ "$parent" != "$path" ]] || parent=.
  parent=$(canonical_existing_directory "$parent" "$label parent")
  printf '%s/%s\n' "$parent" "$name"
}

canonical_absent_output() {
  local path=$1
  [[ "$path" == /* ]] || fail "output target must be absolute"
  [[ "$path" != */ ]] || path=${path%/}
  local name parent
  name=${path##*/}
  parent=${path%/*}
  [[ -n "$name" && "$name" != "." && "$name" != ".." ]] \
    || fail "output target is unsafe"
  [[ -d "$parent" && ! -L "$parent" ]] \
    || fail "output parent must be an existing non-symlink directory"
  parent=$(cd "$parent" && pwd -P)
  path="$parent/$name"
  [[ ! -e "$path" && ! -L "$path" ]] || fail "output target must be absent"
  printf '%s\n' "$path"
}

path_is_within() {
  local path=$1
  local root=$2
  [[ "$path" == "$root" || "$path" == "$root/"* ]]
}

sha256_file() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sha256sum "$1" | awk '{print $1}'
  fi
}

entry_mode() {
  if stat -c '%a' "$1" >/dev/null 2>&1; then
    stat -c '%a' "$1"
  else
    stat -f '%Lp' "$1"
  fi
}

path_identity() {
  if stat -c '%d:%i' "$1" >/dev/null 2>&1; then
    stat -c '%d:%i' "$1"
  else
    stat -f '%d:%i' "$1"
  fi
}

owner_projects() {
  case "$1" in
    zw3rk)
      printf '%s\n' \
        bean-platform benchmark cbor consensus crypto crypto-ffi-sodium \
        ledger-byron ledger-conway ledger-dijkstra network-mux \
        network-protocols node-app node-diagnostics node-diffusion \
        node-observability-api plutus-uplc storage testkit
      ;;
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
  esac
}

generator_root=$(canonical_existing_directory "$ROOT" "generator script root")
generator_top=$(git -C "$generator_root" rev-parse --show-toplevel 2>/dev/null) \
  || fail "generator script root must be a Git worktree"
generator_top=$(
  canonical_existing_directory "$generator_top" "generator script root Git top-level"
)
[[ "$generator_root" == "$generator_top" ]] \
  || fail "generator script root must be its true Git top-level"
generator_head=$(git -C "$generator_root" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "generator script root must have a valid HEAD"
[[ "$generator_head" == "$cut_sha" ]] \
  || fail "generator script root HEAD does not equal CUT_SHA"
[[ -z $(git -C "$generator_root" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "generator script root must be clean at CUT_SHA"

repository=$(canonical_existing_directory "$repository" "repository")
repository_top=$(git -C "$repository" rev-parse --show-toplevel 2>/dev/null) \
  || fail "repository must be a Git worktree"
repository_top=$(canonical_existing_directory "$repository_top" "repository Git top-level")
[[ "$repository" == "$repository_top" ]] \
  || fail "repository must be its true Git top-level"
repository_head=$(git -C "$repository" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "repository must have a valid HEAD"
[[ "$repository_head" == "$cut_sha" ]] \
  || fail "repository HEAD does not equal CUT_SHA"
[[ -z $(git -C "$repository" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "repository must be clean at CUT_SHA"

artifact_repository=$(
  canonical_existing_directory "$artifact_repository" "artifact repository"
)
artifact_tuple=$(canonical_existing_file "$artifact_tuple" "artifact tuple")
output=$(canonical_absent_output "$output")
path_is_within "$output" "$repository" \
  && fail "output target must be outside the source repository"
if [[ "$generator_root" != "$repository" ]]; then
  path_is_within "$output" "$generator_root" \
    && fail "output target must be outside the generator script root"
fi
path_is_within "$output" "$artifact_repository" \
  && fail "output target must be outside the artifact repository"
path_is_within "$artifact_repository" "$repository" \
  && fail "artifact repository must be outside the source repository"
path_is_within "$artifact_tuple" "$repository" \
  && fail "artifact tuple must be outside the source repository"
path_is_within "$artifact_tuple" "$artifact_repository" \
  && fail "artifact tuple must be outside the artifact repository"
if [[ "$generator_root" != "$repository" ]]; then
  path_is_within "$artifact_repository" "$generator_root" \
    && fail "artifact repository must be outside the generator script root"
  path_is_within "$artifact_tuple" "$generator_root" \
    && fail "artifact tuple must be outside the generator script root"
fi

read_tuple() {
  local tuple=$1
  local tuple_format tuple_cut tuple_version tuple_ledger tuple_tree extra
  exec 3<"$tuple"
  IFS= read -r tuple_format <&3 || fail "artifact tuple is truncated"
  IFS= read -r tuple_cut <&3 || fail "artifact tuple is truncated"
  IFS= read -r tuple_version <&3 || fail "artifact tuple is truncated"
  IFS= read -r tuple_ledger <&3 || fail "artifact tuple is truncated"
  IFS= read -r tuple_tree <&3 || fail "artifact tuple is truncated"
  IFS= read -r extra <&3 || true
  exec 3<&-
  [[ -z "$extra" ]] || fail "artifact tuple is malformed"
  [[ "$tuple_format" == "format=bean-local-split-artifact-tuple-v1" ]] \
    || fail "artifact tuple format mismatch"
  [[ "$tuple_cut" == "cut_sha=$cut_sha" ]] || fail "artifact tuple CUT_SHA mismatch"
  [[ "$tuple_version" == "version=$version" ]] \
    || fail "artifact tuple version mismatch"
  [[ "$tuple_ledger" =~ ^ledger_sha256=([0-9a-f]{64})$ ]] \
    || fail "artifact tuple ledger SHA-256 is malformed"
  artifact_ledger_sha=${BASH_REMATCH[1]}
  [[ "$tuple_tree" =~ ^repository_tree_sha256=([0-9a-f]{64})$ ]] \
    || fail "artifact tuple repository tree SHA-256 is malformed"
  artifact_tree_sha=${BASH_REMATCH[1]}
}

artifact_ledger_sha=
artifact_tree_sha=
read_tuple "$artifact_tuple"
artifact_tuple_sha=$(sha256_file "$artifact_tuple")

materializer="$repository/scripts/architecture/materialize-$owner-rehearsal.sh"
artifact_verifier="$repository/scripts/verify-local-artifact-repository.sh"
committed_generator="$repository/scripts/architecture/generate-owner-cold-proof-candidate.sh"
[[ -x "$materializer" && -f "$materializer" && ! -L "$materializer" ]] \
  || fail "committed owner materializer is absent, non-executable, or a symlink"
[[ -x "$artifact_verifier" && -f "$artifact_verifier" \
  && ! -L "$artifact_verifier" ]] \
  || fail "committed artifact verifier is absent, non-executable, or a symlink"
[[ -x "$committed_generator" && -f "$committed_generator" \
  && ! -L "$committed_generator" ]] \
  || fail "committed candidate generator is absent, non-executable, or a symlink"
[[ "$(sha256_file "$committed_generator")" == \
  "$(sha256_file "$generator_root/scripts/architecture/generate-owner-cold-proof-candidate.sh")" ]] \
  || fail "committed candidate generator differs from the executing script root"

if [[ "$gradle" == */* ]]; then
  [[ -x "$gradle" && -f "$gradle" ]] \
    || fail "Gradle executable is absent or non-executable"
  gradle=$(canonical_existing_file "$gradle" "Gradle executable")
else
  gradle=$(command -v "$gradle") || fail "Gradle executable was not found"
fi
gradle_version=$("$gradle" --version 2>/dev/null | awk '/^Gradle / {print $2; exit}')
[[ "$gradle_version" == 9.4.1 ]] || fail "Gradle 9.4.1 is required"

assert_source_roots_unchanged() {
  local head
  head=$(git -C "$repository" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
    || fail "repository changed during candidate generation"
  [[ "$head" == "$cut_sha" \
    && -z $(git -C "$repository" status --porcelain=v1 --untracked-files=all) ]] \
    || fail "repository changed during candidate generation"
  if [[ "$generator_root" != "$repository" ]]; then
    head=$(git -C "$generator_root" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
      || fail "generator script root changed during candidate generation"
    [[ "$head" == "$cut_sha" \
      && -z $(git -C "$generator_root" status --porcelain=v1 --untracked-files=all) ]] \
      || fail "generator script root changed during candidate generation"
  fi
}

verify_artifact_inputs() {
  [[ "$(sha256_file "$artifact_tuple")" == "$artifact_tuple_sha" ]] \
    || fail "artifact tuple changed during candidate generation"
  "$artifact_verifier" \
    --source-sha "$cut_sha" \
    --source-repository "$repository" \
    --artifact-tuple "$artifact_tuple" \
    "$artifact_repository" >/dev/null \
    || fail "accepted artifact repository and tuple verification failed"
}

verify_artifact_inputs
assert_source_roots_unchanged

umask 077
output_parent=${output%/*}
output_name=${output##*/}
private=$(mktemp -d "$output_parent/.${output_name}.private.XXXXXX")
stage=$(mktemp -d "$output_parent/.${output_name}.staging.XXXXXX")
installed=0
reservation_active=0
reservation_identity=
cleanup() {
  find -P "$private" "$stage" -type d -exec chmod u+rwx {} + 2>/dev/null || true
  rm -rf "$private"
  if [[ "$installed" == 0 ]]; then
    rm -rf "$stage"
  fi
  if [[ "$reservation_active" == 1 \
    && -d "$output" && ! -L "$output" \
    && "$(path_identity "$output" 2>/dev/null || true)" == \
      "$reservation_identity" ]]; then
    find -P "$output" -type d -exec chmod u+rwx {} + 2>/dev/null || true
    rm -rf "$output"
  fi
}
trap cleanup EXIT

materialized="$private/materialized-root"
materialization_evidence="$private/materialization-evidence"
root_cache="$private/root-gradle-user-home"
buildsrc_cache="$private/buildsrc-gradle-user-home"
[[ "$materialized" != "$materialization_evidence" \
  && "$root_cache" != "$buildsrc_cache" ]] \
  || fail "private generation paths collided"
for absent in \
  "$materialized" "$materialization_evidence" "$root_cache" "$buildsrc_cache"; do
  [[ "$absent" == /* && ! -e "$absent" && ! -L "$absent" ]] \
    || fail "private generation path must be distinct, absolute, and absent"
done

"$materializer" \
  --repository "$repository" \
  --cut-sha "$cut_sha" \
  --output "$materialized" \
  --evidence "$materialization_evidence" >/dev/null
[[ -d "$materialized" && ! -L "$materialized" ]] \
  || fail "owner materializer did not create its private output"
[[ -d "$materialization_evidence" && ! -L "$materialization_evidence" ]] \
  || fail "owner materializer did not create distinct private evidence"
assert_source_roots_unchanged
verify_artifact_inputs

init_script="$private/resolve-all-lockable-configurations.gradle"
cat >"$init_script" <<'GRADLE'
gradle.projectsEvaluated {
    def root = gradle.rootProject
    def resolveTasks = root.allprojects
        .sort { left, right -> left.path <=> right.path }
        .collect { project ->
            project.tasks.register("beanResolveLockableConfigurations") {
                group = "verification"
                description = "Resolve this project's configurations for owner cold-proof generation"
                doLast {
                    project.configurations
                        .findAll { configuration -> configuration.canBeResolved }
                        .sort { left, right -> left.name <=> right.name }
                        .each { configuration ->
                            logger.lifecycle(
                                "BEAN_OWNER_LOCK_RESOLVE ${project.path} ${configuration.name}"
                            )
                            configuration.incoming.files.files
                        }
                }
            }
        }
    root.tasks.register("beanResolveAllLockableConfigurations") {
        group = "verification"
        description = "Resolve every resolvable configuration for owner cold-proof generation"
        dependsOn resolveTasks
    }
}
GRADLE

common_gradle_args=(
  --no-daemon
  --no-build-cache
  --max-workers=1
  --console=plain
  --refresh-dependencies
  --write-locks
  --init-script "$init_script"
  beanResolveAllLockableConfigurations
)

ZW3RK_ARTIFACT_REPOSITORY_URI="file://$artifact_repository" \
ZW3RK_ARTIFACT_VERSION="$version" \
ZW3RK_ARTIFACT_LEDGER_SHA256="$artifact_ledger_sha" \
GRADLE_USER_HOME="$buildsrc_cache" \
  "$gradle" --project-dir "$materialized/buildSrc" \
    "${common_gradle_args[@]}"
[[ -d "$buildsrc_cache" && ! -L "$buildsrc_cache" ]] \
  || fail "buildSrc Gradle did not use its distinct absent cache"
assert_source_roots_unchanged

ZW3RK_ARTIFACT_REPOSITORY_URI="file://$artifact_repository" \
ZW3RK_ARTIFACT_VERSION="$version" \
ZW3RK_ARTIFACT_LEDGER_SHA256="$artifact_ledger_sha" \
GRADLE_USER_HOME="$root_cache" \
  "$gradle" --project-dir "$materialized" \
    --write-verification-metadata sha256 \
    "${common_gradle_args[@]}"
[[ -d "$root_cache" && ! -L "$root_cache" ]] \
  || fail "root Gradle did not use its distinct absent cache"
assert_source_roots_unchanged
verify_artifact_inputs

expected_payload="$private/expected-payload"
{
  printf '%s\n' buildSrc/gradle.lockfile gradle/verification-metadata.xml
  while IFS= read -r project; do
    printf '%s/gradle.lockfile\n' "$project"
  done < <(owner_projects "$owner")
} | LC_ALL=C sort >"$expected_payload"

actual_locks="$private/actual-locks"
(
  cd "$materialized"
  find . -type f -name gradle.lockfile -print \
    | sed 's#^\./##' \
    | LC_ALL=C sort
) >"$actual_locks"
grep -v -F 'gradle/verification-metadata.xml' "$expected_payload" \
  >"$private/expected-locks"
cmp -s "$private/expected-locks" "$actual_locks" \
  || fail "generated lock inventory is incomplete or contains unexpected locks"

while IFS= read -r path; do
  [[ -f "$materialized/$path" && ! -L "$materialized/$path" ]] \
    || fail "generated candidate payload is absent or a symlink: $path"
done <"$expected_payload"

metadata="$materialized/gradle/verification-metadata.xml"
LC_ALL=C perl -0777 -e '
  my $bytes = <>;
  exit(
    ($bytes =~ /[\x00-\x08\x0b-\x1f\x7f]/ || $bytes !~ /\n\z/) ? 1 : 0
  );
' "$metadata" \
  || fail "candidate verification metadata contains a control byte or lacks a final newline"
grep -Eq '<sha256[[:space:]][^>]*value="[0-9a-f]{64}"' "$metadata" \
  || fail "candidate verification metadata lacks generated SHA-256 evidence"

metadata_error=$(
  LC_ALL=C perl - "$metadata" "$private/expected-locks" "$materialized" \
    <<'PERL' 2>&1
use strict;
use warnings;

my ($metadata_path, $expected_locks, $root) = @ARGV;
open(my $metadata_fh, "<", $metadata_path) or die "cannot read metadata\n";
my $metadata = do { local $/; <$metadata_fh> };
close($metadata_fh) or die "cannot close metadata\n";

my %component;
while ($metadata =~ m{<component\b([^>]*)>}sg) {
    my $attrs = $1;
    my %attr;
    while ($attrs =~ /([A-Za-z][A-Za-z0-9_-]*)="([^"]*)"/g) {
        $attr{$1} = $2;
    }
    next unless defined $attr{group} && defined $attr{name} && defined $attr{version};
    $component{"$attr{group}:$attr{name}:$attr{version}"} = 1;
}

open(my $inventory_fh, "<", $expected_locks) or die "cannot read lock inventory\n";
while (my $relative = <$inventory_fh>) {
    chomp $relative;
    open(my $lock_fh, "<", "$root/$relative") or die "cannot read $relative\n";
    local $/;
    my $bytes = <$lock_fh>;
    die "$relative contains a control byte or lacks a final newline\n"
        if $bytes =~ /[\x00-\x08\x0b-\x1f\x7f]/ || $bytes !~ /\n\z/;
    my $saw_state = 0;
    for my $line (split(/\n/, $bytes)) {
        next if $line eq "" || $line =~ /^#/;
        if ($line =~ /^empty=[A-Za-z][A-Za-z0-9_.-]*(?:,[A-Za-z][A-Za-z0-9_.-]*)*$/) {
            $saw_state = 1;
            next;
        }
        die "$relative contains a malformed lock row\n"
            unless $line =~ /^([^:=\s]+):([^:=\s]+):([^=\s]+)=[A-Za-z][A-Za-z0-9_.-]*(?:,[A-Za-z][A-Za-z0-9_.-]*)*$/;
        my $coordinate = "$1:$2:$3";
        $saw_state = 1;
        next if $1 eq "com.zw3rk.bean";
        die "candidate metadata is missing locked component $coordinate\n"
            unless $component{$coordinate};
    }
    die "$relative has no lock state\n" unless $saw_state;
    close($lock_fh) or die "cannot close $relative\n";
}
close($inventory_fh) or die "cannot close lock inventory\n";
PERL
) || fail "$metadata_error"

while IFS= read -r path; do
  mkdir -p "$stage/${path%/*}"
  install -m 0600 "$materialized/$path" "$stage/$path"
done <"$expected_payload"

manifest="$stage/candidate-manifest.tsv"
{
  printf 'format=bean-owner-cold-proof-candidate-v1\n'
  printf 'owner=%s\n' "$owner"
  printf 'cut_sha=%s\n' "$cut_sha"
  printf 'version=%s\n' "$version"
  printf 'artifact_tuple_sha256=%s\n' "$artifact_tuple_sha"
  printf 'artifact_ledger_sha256=%s\n' "$artifact_ledger_sha"
  printf 'artifact_repository_tree_sha256=%s\n' "$artifact_tree_sha"
  printf 'path\tsha256\n'
  while IFS= read -r path; do
    printf '%s\t%s\n' "$path" "$(sha256_file "$stage/$path")"
  done <"$expected_payload"
} >"$manifest"

find "$stage" -type f -exec chmod 0444 {} +
find "$stage" -type d -exec chmod 0555 {} +
while IFS= read -r path; do
  [[ "$(sha256_file "$stage/$path")" == \
    "$(awk -F '\t' -v wanted="$path" '$1 == wanted {print $2}' "$manifest")" ]] \
    || fail "candidate manifest verification failed: $path"
done <"$expected_payload"

assert_source_roots_unchanged
verify_artifact_inputs
[[ ! -e "$output" && ! -L "$output" ]] \
  || fail "output target was claimed during candidate publication"
mkdir -m 0700 "$output" 2>/dev/null \
  || fail "output target was claimed during candidate publication"
reservation_active=1
reservation_identity=$(path_identity "$output")
find "$stage" -type d -exec chmod u+rwx {} +
shopt -s dotglob nullglob
stage_entries=("$stage"/*)
shopt -u dotglob nullglob
((${#stage_entries[@]} > 0)) || fail "candidate staging directory is empty"
mv "${stage_entries[@]}" "$output/"
rmdir "$stage"
find "$output" -type d -exec chmod 0555 {} +
while IFS= read -r path; do
  [[ -f "$output/$path" && ! -L "$output/$path" ]] \
    || fail "published candidate payload is absent: $path"
  [[ "$(sha256_file "$output/$path")" == \
    "$(awk -F '\t' -v wanted="$path" '$1 == wanted {print $2}' \
      "$output/candidate-manifest.tsv")" ]] \
    || fail "published candidate payload differs from its manifest: $path"
done <"$expected_payload"
[[ -f "$output/candidate-manifest.tsv" \
  && ! -L "$output/candidate-manifest.tsv" ]] \
  || fail "published candidate manifest is absent"
assert_source_roots_unchanged
verify_artifact_inputs
installed=1
reservation_active=0
printf 'PASS: generated unreviewed owner cold-proof candidate: %s\n' "$output"
