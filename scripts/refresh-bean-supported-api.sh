#!/usr/bin/env bash
# Deterministically refresh the proposal-only supported-API census from one committed tree.
set -euo pipefail

usage() {
  cat <<'EOF'
usage: refresh-bean-supported-api.sh [--epoch R10|R12] --base COMMIT --output TABLE
                                      [--previous TABLE] [--observations FILE]
                                      [--observations-input FILE]

Run inside `nix develop`. The refresh:
  * verifies the exact committed base and refuses unpinned main-source drift after it;
  * extracts the bytecode/source observations twice and requires byte identity;
  * carries classifications through exact and Git rename-mapped prior keys;
  * applies the explicit epoch policy only to new/unmapped observations; and
  * regenerates metadata, artifacts, configurations, distributions, and API closure rows.

This creates a PROPOSAL_ONLY table. It grants no D-02B, publication, cut, or deploy authority.
EOF
}

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
CHECKER="$ROOT/scripts/check-bean-supported-api.sh"
R10_BASE=046d173cf97b72c10dcc4f87fc44eef93a166cfc
EPOCH=R10
PREVIOUS=
BASE=
OUTPUT=
OBSERVATIONS_OUTPUT=
OBSERVATIONS_INPUT=
TMP=
OUTPUT_PUBLISH_DIR=
OBSERVATIONS_PUBLISH_DIR=
cleanup() {
  if [[ -n "$TMP" && -d "$TMP" ]]; then
    rm -rf -- "$TMP"
  fi
  if [[ -n "$OUTPUT_PUBLISH_DIR" && -d "$OUTPUT_PUBLISH_DIR" ]]; then
    rm -rf -- "$OUTPUT_PUBLISH_DIR"
  fi
  if [[ -n "$OBSERVATIONS_PUBLISH_DIR" \
      && -d "$OBSERVATIONS_PUBLISH_DIR" ]]; then
    rm -rf -- "$OBSERVATIONS_PUBLISH_DIR"
  fi
}
trap cleanup EXIT

directory_identity() {
  local path=$1
  local identity
  if identity=$(stat -f '%d:%i' "$path" 2>/dev/null); then
    printf '%s\n' "$identity"
  else
    stat -c '%d:%i' "$path"
  fi
}

prepare_destination() {
  local requested=$1
  local description=$2
  local prefix=$3
  local parent
  local target
  local identity
  local publish_dir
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
  publish_dir=$(mktemp -d "$parent/.bean-supported-api-$description.XXXXXX")
  chmod 700 "$publish_dir"
  printf -v "${prefix}_PARENT" '%s' "$parent"
  printf -v "${prefix}_TARGET" '%s' "$target"
  printf -v "${prefix}_PARENT_IDENTITY" '%s' "$identity"
  printf -v "${prefix}_PUBLISH_DIR" '%s' "$publish_dir"
  printf -v "${prefix}_STAGE" '%s' "$publish_dir/payload"
}

publish_no_clobber() {
  local description=$1
  local parent=$2
  local target=$3
  local expected_parent_identity=$4
  local stage=$5
  local current_parent
  local stage_identity
  local target_identity
  [[ -f "$stage" && ! -L "$stage" ]] || {
    printf '✗ R12 staged %s is not a regular non-symlink file\n' \
      "$description" >&2
    exit 1
  }
  current_parent=$(cd "$(dirname "$target")" && pwd -P) || {
    printf '✗ R12 --%s parent disappeared before publication\n' \
      "$description" >&2
    exit 1
  }
  [[ "$current_parent" == "$parent" \
      && "$(directory_identity "$parent")" == "$expected_parent_identity" ]] || {
    printf '✗ R12 --%s parent identity changed before publication\n' \
      "$description" >&2
    exit 1
  }
  [[ ! -e "$target" && ! -L "$target" ]] || {
    printf '✗ R12 --%s target appeared before publication\n' \
      "$description" >&2
    exit 1
  }
  if ! perl -e 'link($ARGV[0], $ARGV[1]) or exit 1' "$stage" "$target"; then
    printf '✗ R12 --%s target could not be published without clobbering\n' \
      "$description" >&2
    exit 1
  fi
  stage_identity=$(directory_identity "$stage")
  target_identity=$(directory_identity "$target")
  current_parent=$(cd "$(dirname "$target")" && pwd -P) || {
    printf '✗ R12 --%s parent disappeared after publication\n' \
      "$description" >&2
    exit 1
  }
  [[ "$current_parent" == "$parent" \
      && "$(directory_identity "$parent")" == "$expected_parent_identity" \
      && ! -L "$target" && -f "$target" \
      && "$target_identity" == "$stage_identity" ]] || {
    printf '✗ R12 --%s publication identity check failed\n' \
      "$description" >&2
    exit 1
  }
}

while (($#)); do
  case "$1" in
    --epoch) shift; EPOCH=${1-} ;;
    --base) shift; BASE=${1-} ;;
    --output) shift; OUTPUT=${1-} ;;
    --previous) shift; PREVIOUS=${1-} ;;
    --observations) shift; OBSERVATIONS_OUTPUT=${1-} ;;
    --observations-input) shift; OBSERVATIONS_INPUT=${1-} ;;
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
  head=$(git -C "$ROOT" rev-parse --verify HEAD^{commit})
  [[ "$BASE" == "$head" ]] || {
    printf '✗ R12 --base must equal clean HEAD: %s\n' "$head" >&2
    exit 2
  }
  [[ -z "$(git -C "$ROOT" status --porcelain --untracked-files=all)" ]] || {
    printf '✗ R12 refresh requires a clean worktree at base %s\n' "$BASE" >&2
    exit 1
  }
fi
[[ -n "$OUTPUT" ]] || {
  printf '✗ --output is required\n' >&2
  exit 2
}
REQUESTED_OUTPUT=$OUTPUT
REQUESTED_OBSERVATIONS_OUTPUT=$OBSERVATIONS_OUTPUT
if [[ "$EPOCH" == R12 ]]; then
  prepare_destination "$REQUESTED_OUTPUT" output OUTPUT
  OUTPUT=$OUTPUT_STAGE
  if [[ -n "$OBSERVATIONS_OUTPUT" ]]; then
    prepare_destination "$REQUESTED_OBSERVATIONS_OUTPUT" observations OBSERVATIONS
    OBSERVATIONS_OUTPUT=$OBSERVATIONS_STAGE
  fi
fi
if [[ -z "$OBSERVATIONS_INPUT" ]]; then
  command -v jdeps >/dev/null || {
    printf '✗ jdeps is required; run via nix develop\n' >&2
    exit 2
  }
fi
NODE_DIAGNOSTICS_SUPPORTED_SYMBOLS=$(
  "$ROOT/scripts/check-node-diagnostics-supported-api.sh" --emit-symbol-closure "$ROOT"
)

resolved=$(git -C "$ROOT" rev-parse --verify "$BASE^{commit}")
[[ "$resolved" == "$BASE" ]] || {
  printf '✗ base does not resolve exactly: %s\n' "$BASE" >&2
  exit 1
}
changed=
while IFS= read -r path; do
  changed+="${changed:+$'\n'}$path"
done < <(git -C "$ROOT" diff --name-only "$BASE" -- '*src/main/**')
if [[ -n "$changed" ]]; then
  printf '✗ main-source drift after refresh base:\n%s\n' "$changed" >&2
  exit 1
fi

TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-supported-api-${EPOCH,,}.XXXXXX")
BASE_MANIFEST="$TMP/base-kalxas-extraction.paths"
GENERATED_MANIFEST="$TMP/generated-kalxas-extraction.paths"
git -C "$ROOT" show "$BASE:config/architecture/kalxas-extraction.paths" \
  >"$BASE_MANIFEST"
{
  sed -n '1p' "$BASE_MANIFEST"
  {
    sed -n '2,$p' "$BASE_MANIFEST"
    if [[ "$EPOCH" == R10 ]]; then
      printf 'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07b-api-remediation-fanout-r10-046d173cf.md\t-\tsplit-coordinator\t-\t-\t-\n'
      printf 'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07r10-supported-zw3rk-api-census-046d173cf.md\t-\tsplit-coordinator\t-\t-\t-\n'
    else
      printf 'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-27-pkg-07b-api-remediation-fanout-r12.md\t-\tsplit-coordinator\t-\t-\t-\n'
      printf 'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-27-pkg-07r12-supported-zw3rk-api-census.md\t-\tsplit-coordinator\t-\t-\t-\n'
    fi
  } | LC_ALL=C sort
} >"$GENERATED_MANIFEST"
if [[ -z "$PREVIOUS" ]]; then
  PREVIOUS="$TMP/previous.tsv"
  git -C "$ROOT" show "$BASE:config/architecture/bean-supported-api.tsv" >"$PREVIOUS" || {
    printf '✗ refresh base lacks the previous supported-API table\n' >&2
    exit 1
  }
fi
if [[ -n "$OBSERVATIONS_INPUT" ]]; then
  cp "$OBSERVATIONS_INPUT" "$TMP/observations-1.tsv"
  cp "$OBSERVATIONS_INPUT" "$TMP/observations-2.tsv"
else
  BEAN_SUPPORTED_API_TABLE="$PREVIOUS" \
    "$CHECKER" --epoch "$EPOCH" --emit-observations --observations-base "$BASE" \
    >"$TMP/observations-1.tsv"
  BEAN_SUPPORTED_API_TABLE="$PREVIOUS" \
    "$CHECKER" --epoch "$EPOCH" --emit-observations --observations-base "$BASE" \
    >"$TMP/observations-2.tsv"
fi
cmp -s "$TMP/observations-1.tsv" "$TMP/observations-2.tsv" || {
  printf '✗ observation extraction is not byte-identical\n' >&2
  exit 1
}
perl - "$ROOT" "$BASE" "$PREVIOUS" "$TMP/observations-1.tsv" "$OUTPUT" "$EPOCH" \
  "$NODE_DIAGNOSTICS_SUPPORTED_SYMBOLS" <<'PERL'
use strict;
use warnings;
use bytes;
use Digest::SHA qw(sha256_hex);
use File::Basename qw(dirname);
use File::Path qw(make_path);

my ($root, $base, $previous_path, $observations_path, $output_path, $epoch,
    $node_diagnostics_supported_symbols) = @ARGV;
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

my (%old_exact, %symbol_policy, %old_artifact, %old_configuration);
for my $row (@old) {
  if ($row->{kind} eq "type") {
    my %mapped = %$row;
    $mapped{consumer_path} = mapped_path($mapped{consumer_path});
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
my (%downstream, %declared_downstream);
while (my $line = <$layer_fh>) {
  chomp $line;
  my @f = split(/\t/, $line, -1);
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
        ? ($project eq "tx-fuzzer"
          ? "integrationTestImplementation:node-app"
          : "no-declared-cross-owner-test-edge")
        : "build-script+java-conventions";
    my $remediation =
      $owner eq "kalxas"
        ? "PKG-16C"
        : ($project eq "tx-fuzzer" && $configuration eq "test-family"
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

# Preserve exact API closure/native rows, mapped to the new tree. Service rows are regenerated
# below because the current base retains the exact versioned tip provider seam.
my %classified_symbol = map { $_->{provider_symbol} => 1 } @type;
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
  $classified_symbol{$row{provider_symbol}} = 1
    if $row{kind} eq "closure";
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

# Every generated nested class under an explicitly approved node-diffusion source is exact.
my %node_source = map {
  $_->{provider_source} => 1
} grep {
  $_->{provider_project} eq "node-diffusion"
    && $_->{classification} eq "proposed-supported"
} @type;
my $closure_index = 0;
for my $source (sort keys %node_source) {
  (my $relative = $source) =~ s{\Anode-diffusion/src/main/java/}{};
  $relative =~ s/[.]java\z//;
  my $top_class = "$root/node-diffusion/build/classes/java/main/$relative.class";
  fail("missing compiled class for $source") unless -f $top_class;
  (my $glob = $top_class) =~ s/[.]class\z/\$*.class/;
  for my $class_file (sort glob($glob)) {
    (my $class_relative = $class_file) =~
      s{\A\Q$root/node-diffusion/build/classes/java/main/\E}{};
    $class_relative =~ s/[.]class\z//;
    (my $symbol = $class_relative) =~ s{/}{.}g;
    $symbol =~ s/\$/./g;
    next if $classified_symbol{$symbol}++;
    open my $javap, "-|", "javap", "-p", $class_file
      or fail("cannot javap $class_file");
    my $declaration = do { local $/; <$javap> };
    close $javap or fail("javap failed for $class_file");
    my $public = $declaration =~ /(?:\A|\n)public\s+(?:(?:static|final|sealed|abstract)\s+)*
      (?:class|interface|record|enum)\s+/x;
    fail("unapproved public node-diffusion API closure: $symbol")
      if $public && !$approved_node_symbol{$symbol};
    fail("unapproved internal node-diffusion API closure: $symbol")
      if !$public && !$approved_internal_node_symbol{$symbol};
    ++$closure_index;
    push @rows, {
      id => sprintf("CLOSURE-%s-NODE-%03d", $epoch, $closure_index),
      kind => "closure", base => $base, consumer_owner => "zw3rk",
      consumer_project => "node-diffusion", consumer_path => $source,
      provider_project => "node-diffusion", provider_symbol => $symbol,
      provider_source => $source,
      classification => $public ? "proposed-supported" : "current-closure",
      purpose => $public ? "api-nested-signature" : "api-nested-internal",
      artifact => $public ? "project::node-diffusion\@0.0.1-SNAPSHOT" : "-",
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
  remediation => "PKG-07C2,PKG-16C,PKG-16D", decision => "D-02A",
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

if [[ -z "$OBSERVATIONS_INPUT" ]]; then
  current_observations="$TMP/observations-1.tsv"
  fixed_point=0
  for iteration in 1 2 3; do
    BEAN_SUPPORTED_API_TABLE="$OUTPUT" \
      "$CHECKER" --epoch "$EPOCH" --emit-observations --observations-base "$BASE" \
      >"$TMP/observations-next-1.tsv"
    BEAN_SUPPORTED_API_TABLE="$OUTPUT" \
      "$CHECKER" --epoch "$EPOCH" --emit-observations --observations-base "$BASE" \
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
    "$0" --epoch "$EPOCH" --base "$BASE" --previous "$OUTPUT" \
      --observations-input "$TMP/observations-next-1.tsv" \
      --output "$next_table" >/dev/null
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
BEAN_SUPPORTED_API_TABLE="$OUTPUT" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$current_observations" \
  "$CHECKER" --epoch "$EPOCH" --validate-generated "$GENERATED_MANIFEST" \
  "$ROOT" >/dev/null
if [[ -n "$OBSERVATIONS_OUTPUT" ]]; then
  cp "$current_observations" "$OBSERVATIONS_OUTPUT"
fi

if [[ "$EPOCH" == R12 ]]; then
  if [[ -n "$REQUESTED_OBSERVATIONS_OUTPUT" ]]; then
    publish_no_clobber observations "$OBSERVATIONS_PARENT" \
      "$OBSERVATIONS_TARGET" "$OBSERVATIONS_PARENT_IDENTITY" \
      "$OBSERVATIONS_STAGE"
  fi
  publish_no_clobber output "$OUTPUT_PARENT" "$OUTPUT_TARGET" \
    "$OUTPUT_PARENT_IDENTITY" "$OUTPUT_STAGE"
fi

printf '✓ observation extraction byte-identical; table written: %s\n' \
  "$REQUESTED_OUTPUT"
printf 'AUTHORITY PROPOSES_D02B_NOT_ACCEPTED\n'
