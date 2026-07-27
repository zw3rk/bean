#!/usr/bin/env bash
# Verify one disposable CUT-04 repository against the checked accepted artifact family.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
TABLE="$ROOT/config/architecture/zw3rk-artifact-family.tsv"
CHECKER="$ROOT/scripts/check-local-artifact-publication.sh"
GENERATOR="$ROOT/scripts/generate-local-artifact-evidence.sh"
SOURCE_SHA=
REPOSITORY=

usage() {
  printf '%s\n' \
    'usage: scripts/verify-local-artifact-repository.sh --source-sha COMMIT REPOSITORY'
}

while (($#)); do
  case "$1" in
    --source-sha)
      shift
      SOURCE_SHA=${1-}
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      printf '✗ unknown argument: %s\n' "$1" >&2
      exit 2
      ;;
    *)
      [[ -z "$REPOSITORY" ]] || {
        printf '✗ only one repository path is allowed\n' >&2
        exit 2
      }
      REPOSITORY=$1
      ;;
  esac
  shift
done

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

[[ "$SOURCE_SHA" =~ ^[0-9a-f]{40}$ ]] \
  || fail "--source-sha must be one exact lowercase 40-hex commit"
[[ -n "$REPOSITORY" && -d "$REPOSITORY" ]] \
  || fail "repository must be an existing directory"
"$CHECKER" "$ROOT" >/dev/null
REPOSITORY=$(cd "$REPOSITORY" && pwd -P)
VERSION="0.1.0-cut.${SOURCE_SHA:0:12}"
GROUP_PATH=com/zw3rk/bean
EVIDENCE="$REPOSITORY/.bean-evidence"

[[ -d "$EVIDENCE" ]] || fail "missing .bean-evidence directory"
[[ -f "$EVIDENCE/provenance.properties" ]] || fail "missing provenance.properties"
grep -Fxq "source_sha=$SOURCE_SHA" "$EVIDENCE/provenance.properties" \
  || fail "provenance source SHA mismatch"
grep -Fxq "version=$VERSION" "$EVIDENCE/provenance.properties" \
  || fail "provenance version mismatch"
grep -Fxq 'artifact_family_status=accepted' "$EVIDENCE/provenance.properties" \
  || fail "provenance accepted artifact-family status missing"
grep -Fxq 'authority=LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08' \
  "$EVIDENCE/provenance.properties" || fail "local-only authority marker missing"
grep -Fxq 'platform_matrix=OPEN_MACOS_AARCH64_LINUX_X86_64_LINUX_AARCH64' \
  "$EVIDENCE/provenance.properties" || fail "open platform-matrix marker missing"
cmp -s "$TABLE" "$EVIDENCE/module-inventory.tsv" \
  || fail "artifact-family inventory differs from checked table"

if find "$REPOSITORY" -type f -name 'maven-metadata*.xml*' -print -quit | grep -q .; then
  fail "maven-metadata files are forbidden"
fi
if find "$REPOSITORY" -print \
  | grep -Ei 'SNAPSHOT|latest[.]|[+]|[[][0-9][^]]*,[^]]*[]]' >/dev/null; then
  fail "mutable artifact path is forbidden"
fi

declare -A EXPECTED=()
while IFS=$'\t' read -r _project artifact kind _; do
  EXPECTED[$artifact]=1
  coordinate="$REPOSITORY/$GROUP_PATH/$artifact/$VERSION"
  [[ -d "$coordinate" ]] || fail "missing published coordinate: $artifact:$VERSION"
  for suffix in pom module; do
    file="$artifact-$VERSION.$suffix"
    [[ -f "$coordinate/$file" ]] || fail "missing published file: $file"
  done
  if [[ "$kind" == "library" ]]; then
    for suffix in jar sources.jar javadoc.jar; do
      if [[ "$suffix" == "jar" ]]; then
        file="$artifact-$VERSION.jar"
      else
        file="$artifact-$VERSION-$suffix"
      fi
      [[ -f "$coordinate/$file" ]] || fail "missing published file: $file"
    done
  fi
done < <(tail -n +2 "$TABLE")

if [[ -d "$REPOSITORY/$GROUP_PATH" ]]; then
  while IFS= read -r coordinate; do
    artifact=${coordinate##*/}
    [[ -n "${EXPECTED[$artifact]+x}" ]] \
      || fail "repository contains unallowlisted coordinate: $artifact"
  done < <(find "$REPOSITORY/$GROUP_PATH" -mindepth 1 -maxdepth 1 -type d | sort)
fi

[[ -f "$EVIDENCE/sha256sums.tsv" ]] || fail "missing checksum ledger"
while IFS=$'\t' read -r relative expected; do
  [[ "$relative" == "path" ]] && continue
  [[ -f "$REPOSITORY/$relative" ]] || fail "artifact checksum mismatch: $relative is missing"
  actual=$(
    perl -MDigest::SHA=sha256_hex -0777 -ne 'print sha256_hex($_)' \
      "$REPOSITORY/$relative"
  )
  if [[ "$actual" != "$expected" ]]; then
    if [[ "$relative" == .bean-evidence/* ]]; then
      fail "stale deterministic artifact evidence: $relative"
    fi
    fail "artifact checksum mismatch: $relative"
  fi
done <"$EVIDENCE/sha256sums.tsv"

"$GENERATOR" --check --source-sha "$SOURCE_SHA" --repository "$REPOSITORY" >/dev/null

perl - "$REPOSITORY" "$EVIDENCE/dependency-ledger.tsv" "$VERSION" "$GROUP_PATH" <<'PERL'
use strict;
use warnings;

my ($repository, $ledger_path, $family_version, $group_path) = @ARGV;
open my $ledger, "<:raw", $ledger_path or die "cannot read $ledger_path: $!\n";
<$ledger>;
while (my $line = <$ledger>) {
  chomp $line;
  my ($consumer_group, $consumer, $consumer_version,
      $dependency_group, $dependency, $dependency_version) = split /\t/, $line, 7;
  my $module =
    "$repository/$group_path/$consumer/$consumer_version/$consumer-$consumer_version.module";
  open my $fh, "<:raw", $module or die "missing Gradle module metadata: $module\n";
  local $/;
  my $json = <$fh>;
  close $fh or die "cannot close $module: $!\n";
  die "POM/Gradle dependency metadata mismatch: $consumer -> $dependency"
    . " ($dependency_group:$dependency_version) in $json\n"
    unless $json =~ /"group"\s*:\s*"\Q$dependency_group\E"/
      && $json =~ /"module"\s*:\s*"\Q$dependency\E"/
      && $json =~ /"requires"\s*:\s*"\Q$dependency_version\E"/;
}
close $ledger or die "cannot close $ledger_path: $!\n";
PERL

printf 'PASS: verified accepted local artifact repository (%d coordinates, %s)\n' \
  "${#EXPECTED[@]}" "$VERSION"
