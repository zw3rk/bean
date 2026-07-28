#!/usr/bin/env bash
# Generate or verify deterministic accepted-family checksum, provenance, and CycloneDX evidence.
set -euo pipefail

case "${BASH_SOURCE[0]}" in
  /dev/fd/*) ROOT=${BEAN_SPLIT_SOURCE_DATA_ROOT:?bound source-data root is required} ;;
  *) ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P) ;;
esac
TABLE="$ROOT/config/architecture/zw3rk-artifact-family.tsv"
MODE=
SOURCE_SHA=
REPOSITORY=

usage() {
  printf '%s\n' \
    'usage: scripts/generate-local-artifact-evidence.sh <--write|--check>' \
    '       --source-sha COMMIT --repository MAVEN_REPOSITORY'
}

while (($#)); do
  case "$1" in
    --write|--check)
      [[ -z "$MODE" ]] || {
        printf '✗ choose exactly one of --write or --check\n' >&2
        exit 2
      }
      MODE=${1#--}
      ;;
    --source-sha)
      shift
      SOURCE_SHA=${1-}
      ;;
    --repository)
      shift
      REPOSITORY=${1-}
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      printf '✗ unknown argument: %s\n' "$1" >&2
      usage >&2
      exit 2
      ;;
  esac
  shift
done

[[ "$MODE" == "write" || "$MODE" == "check" ]] || {
  printf '✗ --write or --check is required\n' >&2
  exit 2
}
[[ "$SOURCE_SHA" =~ ^[0-9a-f]{40}$ ]] || {
  printf '✗ --source-sha must be one exact lowercase 40-hex commit\n' >&2
  exit 2
}
[[ -n "$REPOSITORY" && -d "$REPOSITORY" ]] || {
  printf '✗ --repository must name an existing directory\n' >&2
  exit 2
}
REPOSITORY=$(cd "$REPOSITORY" && pwd -P)
VERSION="0.1.0-cut.${SOURCE_SHA:0:12}"

TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-local-artifact-evidence.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/.bean-evidence"
cp "$TABLE" "$TMP/.bean-evidence/module-inventory.tsv"

perl - "$REPOSITORY" >"$TMP/.bean-evidence/dependency-ledger.tsv" <<'PERL'
use strict;
use warnings;
use File::Find;

my ($repository) = @ARGV;
my @pom;
find(
  {
    no_chdir => 1,
    wanted => sub {
      push @pom, $File::Find::name if -f $_ && /[.]pom\z/;
    },
  },
  $repository,
);

my %row;
for my $path (sort @pom) {
  open my $fh, "<:raw", $path or die "cannot read $path: $!\n";
  local $/;
  my $xml = <$fh>;
  close $fh or die "cannot close $path: $!\n";
  my ($prefix) = split /<dependency(?:Management)?>/, $xml, 2;
  my ($consumer_group) = $prefix =~ m{<groupId>([^<]+)</groupId>};
  my ($consumer_artifact) = $prefix =~ m{<artifactId>([^<]+)</artifactId>};
  my ($consumer_version) = $prefix =~ m{<version>([^<]+)</version>};
  die "POM lacks exact consumer coordinate: $path\n"
    unless defined $consumer_group && defined $consumer_artifact && defined $consumer_version;
  while ($xml =~ m{<dependency>(.*?)</dependency>}sg) {
    my $block = $1;
    my ($group) = $block =~ m{<groupId>([^<]+)</groupId>};
    my ($artifact) = $block =~ m{<artifactId>([^<]+)</artifactId>};
    my ($version) = $block =~ m{<version>([^<]+)</version>};
    my ($scope) = $block =~ m{<scope>([^<]+)</scope>};
    die "POM dependency lacks exact coordinate: $path\n"
      unless defined $group && defined $artifact && defined $version;
    $scope = "compile" unless defined $scope;
    my $line = join("\t",
      $consumer_group, $consumer_artifact, $consumer_version,
      $group, $artifact, $version, $scope);
    $row{$line} = 1;
  }
}

print "consumer_group\tconsumer_artifact\tconsumer_version"
  . "\tdependency_group\tdependency_artifact\tdependency_version\tscope\n";
print "$_\n" for sort keys %row;
PERL

TABLE_SHA=$(
  perl -MDigest::SHA=sha256_hex -0777 -ne 'print sha256_hex($_)' "$TABLE"
)
MODULE_COUNT=$(($(wc -l <"$TABLE") - 1))
{
  printf 'authority=LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08\n'
  printf 'artifact_family_status=accepted\n'
  printf 'source_sha=%s\n' "$SOURCE_SHA"
  printf 'version=%s\n' "$VERSION"
  printf 'artifact_family_sha256=%s\n' "$TABLE_SHA"
  printf 'module_count=%d\n' "$MODULE_COUNT"
  printf 'publication_repository=build-local-staging\n'
  printf 'reproducible_archives=true\n'
  printf 'platform_matrix=OPEN_MACOS_AARCH64_LINUX_X86_64_LINUX_AARCH64\n'
} >"$TMP/.bean-evidence/provenance.properties"

perl - "$TABLE" "$TMP/.bean-evidence/dependency-ledger.tsv" "$SOURCE_SHA" "$VERSION" \
  >"$TMP/.bean-evidence/sbom.cdx.json" <<'PERL'
use strict;
use warnings;

my ($table_path, $ledger_path, $source_sha, $version) = @ARGV;
my %component;

open my $table, "<:raw", $table_path or die "cannot read $table_path: $!\n";
<$table>;
while (my $line = <$table>) {
  chomp $line;
  my ($project, $artifact, $kind) = split /\t/, $line, 4;
  $component{"com.zw3rk.bean\t$artifact\t$version"} =
    $kind eq "platform" ? "framework" : "library";
}
close $table or die "cannot close $table_path: $!\n";

open my $ledger, "<:raw", $ledger_path or die "cannot read $ledger_path: $!\n";
<$ledger>;
while (my $line = <$ledger>) {
  chomp $line;
  my @field = split /\t/, $line, -1;
  $component{join("\t", @field[3, 4, 5])} //= "library";
}
close $ledger or die "cannot close $ledger_path: $!\n";

sub json {
  my ($value) = @_;
  $value =~ s/\\/\\\\/g;
  $value =~ s/"/\\"/g;
  return qq{"$value"};
}

print '{"bomFormat":"CycloneDX","specVersion":"1.5","version":1,';
print '"metadata":{"component":{"type":"framework",';
print '"group":"com.zw3rk.bean","name":"bean-platform","version":'
  . json($version) . ',';
print '"properties":[{"name":"cardano-bean:authority",';
print '"value":"LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08"},';
print '{"name":"cardano-bean:source-sha","value":' . json($source_sha) . '}]}},';
print '"components":[';
my $comma = "";
for my $key (sort keys %component) {
  my ($group, $name, $component_version) = split /\t/, $key, -1;
  print $comma;
  print '{"type":' . json($component{$key})
    . ',"group":' . json($group)
    . ',"name":' . json($name)
    . ',"version":' . json($component_version)
    . ',"purl":' . json("pkg:maven/$group/$name\@$component_version") . '}';
  $comma = ",";
}
print "]}\n";
PERL

perl - "$REPOSITORY" "$TMP" >"$TMP/.bean-evidence/sha256sums.tsv" <<'PERL'
use strict;
use warnings;
use Digest::SHA;
use File::Find;

my ($repository, $generated) = @ARGV;
my %source;
find(
  {
    no_chdir => 1,
    wanted => sub {
      return unless -f $_;
      my $path = $File::Find::name;
      return if $path =~ m{/\Q.bean-evidence\E/};
      (my $relative = $path) =~ s{\A\Q$repository/\E}{};
      $source{$relative} = $path;
    },
  },
  $repository,
);
for my $name (qw(module-inventory.tsv dependency-ledger.tsv provenance.properties sbom.cdx.json)) {
  $source{".bean-evidence/$name"} = "$generated/.bean-evidence/$name";
}

print "path\tsha256\n";
for my $relative (sort keys %source) {
  open my $fh, "<:raw", $source{$relative}
    or die "cannot read $source{$relative}: $!\n";
  my $digest = Digest::SHA->new(256);
  $digest->addfile($fh);
  close $fh or die "cannot close $source{$relative}: $!\n";
  print "$relative\t" . $digest->hexdigest . "\n";
}
PERL

case "$MODE" in
  write)
    mkdir -p "$REPOSITORY/.bean-evidence"
    cp "$TMP/.bean-evidence/"* "$REPOSITORY/.bean-evidence/"
    printf '✓ deterministic local artifact evidence written: %s\n' "$REPOSITORY"
    ;;
  check)
    for name in \
      module-inventory.tsv dependency-ledger.tsv provenance.properties sbom.cdx.json \
      sha256sums.tsv; do
      cmp -s "$TMP/.bean-evidence/$name" "$REPOSITORY/.bean-evidence/$name" || {
        printf '✗ stale deterministic artifact evidence: .bean-evidence/%s\n' "$name" >&2
        exit 1
      }
    done
    printf '✓ deterministic local artifact evidence is fresh\n'
    ;;
esac
