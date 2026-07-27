#!/usr/bin/env bash
# Verify immutable current-platform native evidence for the local three-owner split.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
repository=
bundle=
allow_fixture=0
gradle=
java=
cargo=
rustc=
git_tool=

usage() {
  cat <<'USAGE'
Usage: verify-local-split-native-proof.sh [--allow-fixture] \
  --repository CLEAN_EXACT_SHA_NO_LOCAL_CLONE --bundle IMMUTABLE_NATIVE_PROOF \
  --gradle ABSOLUTE_EXECUTABLE --java ABSOLUTE_EXECUTABLE \
  --cargo ABSOLUTE_EXECUTABLE --rustc ABSOLUTE_EXECUTABLE --git ABSOLUTE_EXECUTABLE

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
    -h|--help) usage; exit 0 ;;
    *) fail "unknown option: $1" ;;
  esac
  shift
done

[[ -n "$repository" ]] || fail "--repository is required"
[[ -n "$bundle" ]] || fail "--bundle is required"
for required in gradle java cargo rustc git_tool; do
  [[ -n "${!required}" ]] || fail "--${required//_/-} is required"
done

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

ROOT=$(canonical_directory "$ROOT" "tool root")
repository=$(canonical_directory "$repository" "source repository")
bundle=$(canonical_directory "$bundle" "native proof bundle")

validation=$(
  LC_ALL=C perl -MCwd=abs_path -MDigest::SHA=sha256_hex -MFile::Find \
    -MFile::Temp=tempdir - \
    "$ROOT" "$repository" "$bundle" "$allow_fixture" \
    "$gradle" "$java" "$cargo" "$rustc" "$git_tool" <<'PERL'
use strict;
use warnings;
use Cwd qw(abs_path);
use Digest::SHA qw(sha256_hex);
use File::Find;
use File::Temp qw(tempdir);

my (
  $root, $repository, $bundle, $allow_fixture,
  $expected_gradle, $expected_java, $expected_cargo, $expected_rustc, $expected_git,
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

sub path_contains {
  my ($parent, $child) = @_;
  return $child eq $parent || index($child, "$parent/") == 0;
}

sub git_output {
  my ($git, @argument) = @_;
  open my $fh, "-|", $git, @argument or die "cannot execute bound Git\n";
  local $/;
  my $output = <$fh>;
  close $fh or die "bound Git command failed: @argument\n";
  $output //= "";
  $output =~ s/\n\z//;
  return $output;
}

sub git_optional_output {
  my ($git, @argument) = @_;
  open my $fh, "-|", $git, @argument or die "cannot execute bound Git\n";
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
  pipe(my $reader, my $writer) or die "cannot create tool-version pipe: $!\n";
  my $pid = fork();
  die "cannot fork tool-version command: $!\n" unless defined $pid;
  if ($pid == 0) {
    close $reader;
    open STDOUT, ">&", $writer or die "cannot redirect tool stdout: $!\n";
    open STDERR, ">&", $writer or die "cannot redirect tool stderr: $!\n";
    close $writer;
    local %ENV = (%ENV, %{$environment});
    exec {$executable} $executable, @argument;
    die "cannot execute bound runtime tool: $!\n";
  }
  close $writer;
  local $/;
  my $output = <$reader>;
  close $reader or die "cannot close tool-version pipe\n";
  waitpid($pid, 0);
  die "bound runtime tool version command failed\n" unless $? == 0;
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
  my $machine = `uname -m`;
  chomp $machine;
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
my @version = qw(cargo git gradle java rustc);
my @native = (
  "libblst.$extension",
  "libed25519batch.$extension",
  "libsecp256k1.$extension",
  "libsodium.$extension",
);
my %expected_payload = map { $_ => 1 } qw(
  actual-arguments.tsv
  expected-arguments.tsv
  source-inputs.tsv
  tools.tsv
);
for my $run (qw(one two)) {
  $expected_payload{"runs/$run/junit/$_"} = 1 for @junit;
  $expected_payload{"runs/$run/logs/$_.log"} = 1 for @log;
  $expected_payload{"runs/$run/versions/$_.log"} = 1 for @version;
  $expected_payload{"runs/$run/native/$_"} = 1 for @native;
  $expected_payload{"runs/$run/native-libraries.tsv"} = 1;
  $expected_payload{"runs/$run/result.properties"} = 1;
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
  if path_contains($root, $bundle)
    || path_contains($bundle, $root)
    || path_contains($repository, $bundle)
    || path_contains($bundle, $repository);
for my $path (keys %payload) {
  die "native proof payload hash mismatch: $path\n"
    unless file_sha("$bundle/$path") eq $payload{$path};
}

my $expected_arguments = <<'ARGUMENTS';
command	arguments
gradle-version	--no-daemon --no-build-cache --rerun-tasks --refresh-dependencies --max-workers=1 --console=plain --dependency-verification=strict --version
java-version	-version
cargo-version	--version
rustc-version	--version
git-version	--version
cargo-build	build --release --locked --manifest-path crypto-ffi-sodium/native/ed25519-batch/Cargo.toml
crypto-tests	--no-daemon --no-build-cache --rerun-tasks --refresh-dependencies --max-workers=1 --console=plain --dependency-verification=strict -Dcardano.bean.libsodium.path=SNAPSHOT/libsodium.PLATFORM -Dcardano.bean.libblst.path=SNAPSHOT/libblst.PLATFORM -Dcardano.bean.libed25519batch.path=SNAPSHOT/libed25519batch.PLATFORM :crypto-ffi-sodium:test --tests com.zw3rk.bean.crypto.sodium.SodiumEd25519Test --tests com.zw3rk.bean.crypto.Bls12381KeygenTest --tests com.zw3rk.bean.crypto.sodium.Ed25519BatchNativeTest
diffusion-test	--no-daemon --no-build-cache --rerun-tasks --refresh-dependencies --max-workers=1 --console=plain --dependency-verification=strict :node-app:test --tests com.zw3rk.bean.node.ProcessMemoryTest.residentIsPlausibleOnDarwinOrLinux
storage-test	--no-daemon --no-build-cache --rerun-tasks --refresh-dependencies --max-workers=1 --console=plain --dependency-verification=strict :storage:test --tests com.zw3rk.bean.storage.RawUtxoStoreTest.reopenPersisted
node-classes	--no-daemon --no-build-cache --rerun-tasks --refresh-dependencies --max-workers=1 --console=plain --dependency-verification=strict :node-app:installDist
node-smoke	--enable-native-access=ALL-UNNAMED -Dcardano.bean.libsodium.path=SNAPSHOT/libsodium.PLATFORM -Dcardano.bean.libblst.path=SNAPSHOT/libblst.PLATFORM -Dcardano.bean.libsecp256k1.path=SNAPSHOT/libsecp256k1.PLATFORM -cp node-app/build/install/node-app/lib/* com.zw3rk.bean.node.NodeDistributionNativeSmokeMain
ARGUMENTS
die "native proof expected tool arguments differ\n"
  unless slurp("$bundle/expected-arguments.tsv", "expected arguments") eq $expected_arguments;

my %expected_argument;
my @expected_argument_line = split /\n/, $expected_arguments;
die "expected argument header mismatch\n"
  unless shift(@expected_argument_line) eq "command\targuments";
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
  gradle-version java-version cargo-version rustc-version git-version
  cargo-build crypto-tests diffusion-test storage-test node-classes node-smoke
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

my $tools_bytes = slurp("$bundle/tools.tsv", "tool ledger");
safe_text($tools_bytes, "tool ledger");
my @tool_line = split /\n/, $tools_bytes;
die "tool ledger header mismatch\n"
  unless shift(@tool_line)
    eq "tool\tpath\tmode\tidentity\tsha256\tversion_log_one_sha256\tversion_log_two_sha256";
my @tool_name = qw(gradle java cargo rustc git);
my %expected_tool_path = (
  gradle => $expected_gradle,
  java => $expected_java,
  cargo => $expected_cargo,
  rustc => $expected_rustc,
  git => $expected_git,
);
die "tool ledger inventory mismatch\n" unless @tool_line == @tool_name;
my %tool;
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
  my @stat = lstat($path);
  die "bound runtime tool is absent or not a regular executable: $name\n"
    unless @stat && -f _ && !-l _ && -x _;
  die "bound runtime tool is mutable: $name\n" if $stat[2] & 0222;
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
      --max-workers=1 --console=plain --dependency-verification=strict --version
    )
  ],
  java => ["-version"],
  cargo => ["--version"],
  rustc => ["--version"],
  git => ["--version"],
);
my %version_environment = (
  gradle => { GRADLE_USER_HOME => $verification_gradle_home },
  java => {},
  cargo => {},
  rustc => {},
  git => {},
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
  die "proof authority repository must be clean\n"
    if length(git_output($tool{git}, "-C", $path, "status", "--porcelain=v1",
      "--untracked-files=all"));
  die "proof authority repository has replacement objects\n"
    if length(git_output($tool{git}, "-C", $path, "replace", "-l"));
  my $git_dir =
    git_output($tool{git}, "-C", $path, "rev-parse", "--absolute-git-dir");
  die "proof authority repository has legacy grafts\n"
    if -e "$git_dir/info/grafts" || -l "$git_dir/info/grafts";
  die "proof authority repository is shallow\n"
    if -e "$git_dir/shallow" || -l "$git_dir/shallow";
  my $unsafe_config = git_optional_output(
    $tool{git},
    "-C",
    $path,
    "config",
    "--get-regexp",
    '^(extensions\.partialClone|remote\..*\.promisor)$',
  );
  die "proof authority repository has partial-clone or promisor semantics\n"
    if length($unsafe_config);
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
  }
  my %version_terminal = (
    cargo => "CARGO_VERSION_OK",
    git => "GIT_VERSION_OK",
    gradle => "GRADLE_VERSION_OK",
    java => "JAVA_VERSION_OK",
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
  }

  for my $class (sort keys %expected_test) {
    my $xml_path = "$bundle/runs/$run/junit/TEST-$class.xml";
    my $xml = slurp($xml_path, "$class JUnit XML");
    safe_text($xml, "$class JUnit XML");
    my $expected_count = @{$expected_test{$class}};
    die "JUnit suite identity mismatch\n"
      unless $xml =~ /<testsuite\b[^>]*\bname="\Q$class\E"/;
    die "JUnit suite was skipped or failed\n"
      unless $xml =~ /<testsuite\b[^>]*\btests="$expected_count"/
        && $xml =~ /<testsuite\b[^>]*\bskipped="0"/
        && $xml =~ /<testsuite\b[^>]*\bfailures="0"/
        && $xml =~ /<testsuite\b[^>]*\berrors="0"/
        && $xml !~ /<(?:skipped|failure|error)\b/;
    my @actual;
    while ($xml =~ /<testcase\b[^>]*\bname="([^"]+)"[^>]*\bclassname="\Q$class\E"/g) {
      my $name = $1;
      $name =~ s/\(\)\z//;
      push @actual, $name;
    }
    die "JUnit testcase mismatch\n"
      unless join("\0", sort @actual)
        eq join("\0", sort @{$expected_test{$class}});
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
) || fail "$validation"

printf '%s\n' "$validation"
printf 'PASS: verified immutable local native proof: %s\n' "$bundle"
