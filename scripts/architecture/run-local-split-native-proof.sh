#!/usr/bin/env bash
# Produce immutable, source-bound current-platform native evidence for the local repository split.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
fixture_mode=0
repository=
source_sha=
gradle=
java=
cargo=
rustc=
git_tool=
output=

usage() {
  cat <<'USAGE'
Usage: run-local-split-native-proof.sh [--fixture-mode] \
  --repository CLEAN_EXACT_SHA_NO_LOCAL_CLONE --source-sha FULL_COMMIT \
  --gradle ABSOLUTE_IMMUTABLE_EXECUTABLE --java ABSOLUTE_IMMUTABLE_EXECUTABLE \
  --cargo ABSOLUTE_IMMUTABLE_EXECUTABLE --rustc ABSOLUTE_IMMUTABLE_EXECUTABLE \
  --git ABSOLUTE_IMMUTABLE_EXECUTABLE --output ABSENT_ABSOLUTE_DIRECTORY

The executing tool checkout and candidate source checkout must be separate, non-containing,
clean exact-SHA clones with no shared regular-file identities. Production mode supports only
darwin/{aarch64,x86_64} and linux/{aarch64,x86_64}. This grants local current-platform evidence
only; D08, remote publication, deployment, credentials, and live-system authority remain open.
USAGE
}

fail() {
  printf 'run-local-split-native-proof: %s\n' "$*" >&2
  exit 1
}

while (($#)); do
  case "$1" in
    --fixture-mode) fixture_mode=1 ;;
    --repository) shift; repository=${1-} ;;
    --source-sha) shift; source_sha=${1-} ;;
    --gradle) shift; gradle=${1-} ;;
    --java) shift; java=${1-} ;;
    --cargo) shift; cargo=${1-} ;;
    --rustc) shift; rustc=${1-} ;;
    --git) shift; git_tool=${1-} ;;
    --output) shift; output=${1-} ;;
    -h|--help) usage; exit 0 ;;
    *) fail "unknown option: $1" ;;
  esac
  shift
done

[[ "$source_sha" =~ ^[0-9a-f]{40}$ ]] \
  || fail "--source-sha must be one lowercase 40-hex commit"
for required in repository gradle java cargo rustc git_tool output; do
  [[ -n "${!required}" ]] || fail "--${required//_/-} is required"
done

forbidden_path_bytes() {
  LC_ALL=C perl -e 'exit($ARGV[0] =~ /[\x00-\x1f\x7f=]/ ? 0 : 1)' "$1"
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

sha256_file() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sha256sum "$1" | awk '{print $1}'
  fi
}

canonical_directory() {
  local path=$1
  local label=$2
  ! forbidden_path_bytes "$path" || fail "$label path contains a forbidden byte"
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
  top=$("$git_tool" -C "$path" rev-parse --show-toplevel 2>/dev/null) \
    || fail "$label is not a readable Git worktree"
  top=$(cd "$top" && pwd -P)
  [[ "$path" == "$top" ]] || fail "$label must name its true Git top-level"
  printf '%s\n' "$path"
}

canonical_immutable_executable() {
  local path=$1
  local label=$2
  ! forbidden_path_bytes "$path" || fail "$label path contains a forbidden byte"
  [[ "$path" == /* && -f "$path" && -x "$path" && ! -L "$path" ]] \
    || fail "$label must be an absolute executable non-symlink regular file"
  local parent name physical mode
  parent=${path%/*}
  name=${path##*/}
  parent=$(canonical_directory "$parent" "$label parent")
  physical="$parent/$name"
  [[ "$physical" == "$path" ]] || fail "$label must be canonical"
  mode=$(entry_mode "$path")
  (( (8#$mode & 8#222) == 0 )) || fail "$label must be immutable"
  [[ $(entry_links "$path") == 1 ]] || fail "$label must not be a hard link"
  printf '%s\n' "$path"
}

canonical_absent_directory() {
  local path=$1
  local label=$2
  ! forbidden_path_bytes "$path" || fail "$label path contains a forbidden byte"
  [[ "$path" == /* && ! -e "$path" && ! -L "$path" ]] \
    || fail "$label must be absent at an absolute path"
  local parent name physical
  parent=${path%/*}
  name=${path##*/}
  [[ -n "$name" && "$name" != "." && "$name" != ".." ]] \
    || fail "$label has an unsafe leaf"
  parent=$(canonical_directory "$parent" "$label parent")
  physical="$parent/$name"
  [[ "$physical" == "$path" ]] || fail "$label must be canonical"
  printf '%s\n' "$physical"
}

path_contains() {
  local parent=$1
  local child=$2
  [[ "$child" == "$parent" || "$child" == "$parent"/* ]]
}

assert_disjoint_roots() {
  local left=$1
  local right=$2
  local label=$3
  if path_contains "$left" "$right" || path_contains "$right" "$left"; then
    fail "$label must be disjoint"
  fi
}

file_identity_ledger() {
  local root=$1
  local destination=$2
  (
    cd "$root"
    find -P . -type f -exec sh -c '
      for path do
        if stat -c "%d:%i" "$path" >/dev/null 2>&1; then
          stat -c "%d:%i" "$path"
        else
          stat -f "%d:%i" "$path"
        fi
      done
    ' sh {} +
  ) | LC_ALL=C sort -u >"$destination"
}

assert_no_shared_regular_inodes() {
  local left=$1
  local right=$2
  local label=$3
  local private=$4
  local left_ids="$private/inodes-left"
  local right_ids="$private/inodes-right"
  local status
  file_identity_ledger "$left" "$left_ids"
  file_identity_ledger "$right" "$right_ids"
  if LC_ALL=C perl - "$left_ids" "$right_ids" <<'PERL'
use strict;
use warnings;
my ($left_path, $right_path) = @ARGV;
open my $left, "<:raw", $left_path or die "cannot read left identity ledger: $!\n";
my %left = map { chomp; $_ => 1 } <$left>;
close $left or die "cannot close left identity ledger: $!\n";
open my $right, "<:raw", $right_path or die "cannot read right identity ledger: $!\n";
while (my $identity = <$right>) {
  chomp $identity;
  exit 0 if exists $left{$identity};
}
close $right or die "cannot close right identity ledger: $!\n";
exit 1;
PERL
  then
    fail "$label"
  else
    status=$?
    [[ "$status" == 1 ]] || fail "$label identity check failed"
  fi
  rm -f "$left_ids" "$right_ids"
}

assert_clean_exact_repository() {
  local path=$1
  local label=$2
  [[ $("$git_tool" -C "$path" rev-parse --verify "HEAD^{commit}" 2>/dev/null) == \
    "$source_sha" ]] || fail "$label HEAD differs from source SHA"
  [[ -z $("$git_tool" -C "$path" status --porcelain=v1 --untracked-files=all) ]] \
    || fail "$label must be clean"
  [[ -z $("$git_tool" -C "$path" replace -l) ]] \
    || fail "$label has Git replacement objects"
  local git_dir
  git_dir=$("$git_tool" -C "$path" rev-parse --absolute-git-dir)
  [[ ! -e "$git_dir/info/grafts" && ! -L "$git_dir/info/grafts" ]] \
    || fail "$label has legacy Git grafts"
  [[ ! -e "$git_dir/shallow" && ! -L "$git_dir/shallow" ]] \
    || fail "$label is shallow"
  [[ -z $("$git_tool" -C "$path" config --get-regexp \
    '^(extensions\\.partialClone|remote\\..*\\.promisor)$' 2>/dev/null || true) ]] \
    || fail "$label has partial-clone or promisor semantics"
}

assert_no_alternates() {
  local clone=$1
  local git_dir
  git_dir=$("$git_tool" -C "$clone" rev-parse --absolute-git-dir)
  [[ ! -e "$git_dir/objects/info/alternates" && ! -L "$git_dir/objects/info/alternates" ]] \
    || fail "fresh source clone retained Git alternates"
}

tool_record() {
  local path=$1
  printf '%s\t%s\t%s\t%s\n' \
    "$path" "$(entry_mode "$path")" "$(entry_identity "$path")" "$(sha256_file "$path")"
}

assert_tool_unchanged() {
  local label=$1
  local path=$2
  local expected=$3
  [[ "$(tool_record "$path")" == "$expected" ]] \
    || fail "runtime tool changed after execution: $label"
}

native_record() {
  local path=$1
  printf '%s\t%s\t%s\t%s\t%s\n' \
    "$path" "$(entry_mode "$path")" "$(entry_identity "$path")" \
    "$(entry_size "$path")" "$(sha256_file "$path")"
}

assert_native_unchanged() {
  local label=$1
  local path=$2
  local expected=$3
  [[ "$(native_record "$path")" == "$expected" ]] \
    || fail "native input changed after snapshot: $label"
}

git_tool=$(canonical_immutable_executable "$git_tool" "Git executable")
ROOT=$(canonical_git_top "$ROOT" "tool root")
repository=$(canonical_git_top "$repository" "source repository")
assert_disjoint_roots "$ROOT" "$repository" "tool root and source repository"
assert_clean_exact_repository "$ROOT" "tool root"
assert_clean_exact_repository "$repository" "source repository"

gradle=$(canonical_immutable_executable "$gradle" "Gradle executable")
java=$(canonical_immutable_executable "$java" "Java executable")
cargo=$(canonical_immutable_executable "$cargo" "Cargo executable")
rustc=$(canonical_immutable_executable "$rustc" "Rustc executable")
output=$(canonical_absent_directory "$output" "output")
assert_disjoint_roots "$ROOT" "$output" "output and tool root"
assert_disjoint_roots "$repository" "$output" "output and source repository"

parent=${output%/*}
name=${output##*/}
work=$(mktemp -d "$parent/.${name}.work.XXXXXX")
work=$(cd "$work" && pwd -P)
cleanup() {
  if [[ -d "$work" ]]; then
    chmod -R u+rwX "$work" 2>/dev/null || true
    rm -rf "$work"
  fi
}
trap cleanup EXIT
mkdir "$work/private"

assert_no_shared_regular_inodes \
  "$ROOT" "$repository" \
  "tool root and source repository share regular-file identities" "$work/private"

root_tree=$("$git_tool" -C "$ROOT" rev-parse "HEAD^{tree}")
source_tree=$("$git_tool" -C "$repository" rev-parse "HEAD^{tree}")
[[ "$root_tree" == "$source_tree" ]] \
  || fail "tool root and source repository trees differ"

root_coordinator="$ROOT/scripts/architecture/run-local-split-native-proof.sh"
root_verifier="$ROOT/scripts/architecture/verify-local-split-native-proof.sh"
root_rows="$ROOT/config/architecture/r12-native-proof-rows.tsv"
source_coordinator="$repository/scripts/architecture/run-local-split-native-proof.sh"
source_verifier="$repository/scripts/architecture/verify-local-split-native-proof.sh"
source_rows="$repository/config/architecture/r12-native-proof-rows.tsv"
for bound in \
  "$root_coordinator" "$root_verifier" "$root_rows" \
  "$source_coordinator" "$source_verifier" "$source_rows"; do
  [[ -f "$bound" && ! -L "$bound" ]] || fail "source-bound proof input is absent or a symlink"
done
[[ $(sha256_file "$root_coordinator") == "$(sha256_file "$source_coordinator")" ]] \
  || fail "executing coordinator differs from candidate coordinator"
[[ $(sha256_file "$root_verifier") == "$(sha256_file "$source_verifier")" ]] \
  || fail "executing verifier differs from candidate verifier"
[[ $(sha256_file "$root_rows") == "$(sha256_file "$source_rows")" ]] \
  || fail "executing row contract differs from candidate row contract"

if ((fixture_mode)); then
  [[ -f "$ROOT/.bean-local-split-native-proof-fixture" \
    && -f "$repository/.bean-local-split-native-proof-fixture" ]] \
    || fail "--fixture-mode requires the committed fixture marker in both roots"
  platform=fixture/fixture
  extension=fixture
else
  [[ ! -e "$ROOT/.bean-local-split-native-proof-fixture" \
    && ! -L "$ROOT/.bean-local-split-native-proof-fixture" \
    && ! -e "$repository/.bean-local-split-native-proof-fixture" \
    && ! -L "$repository/.bean-local-split-native-proof-fixture" ]] \
    || fail "fixture marker is forbidden in production mode"
  case "$(uname -s)" in
    Darwin) os=darwin; extension=dylib ;;
    Linux) os=linux; extension=so ;;
    *) fail "unsupported native proof OS: $(uname -s)" ;;
  esac
  case "$(uname -m)" in
    arm64|aarch64) arch=aarch64 ;;
    x86_64|amd64) arch=x86_64 ;;
    *) fail "unsupported native proof architecture: $(uname -m)" ;;
  esac
  platform="$os/$arch"
fi

resolve_native_input() {
  local label=$1
  local directory=$2
  local pattern=$3
  local candidates found canonical canonical_candidates='' mode count
  directory=$(canonical_directory "$directory" "$label directory")
  candidates=$(find -L "$directory" -maxdepth 1 -type f -name "$pattern" -print | LC_ALL=C sort)
  [[ -n "$candidates" ]] || fail "$label native input is absent"
  while IFS= read -r found; do
    [[ -n "$found" ]] || continue
    canonical=$(perl -MCwd=abs_path -e '
      my $path = abs_path($ARGV[0]);
      die "cannot canonicalize native input\n" unless defined $path;
      print "$path\n";
    ' "$found") || fail "$label native input cannot be canonicalized"
    ! forbidden_path_bytes "$canonical" \
      || fail "$label native input target path contains a forbidden byte"
    if [[ $'\n'"$canonical_candidates"$'\n' != *$'\n'"$canonical"$'\n'* ]]; then
      canonical_candidates+="$canonical"$'\n'
    fi
  done <<<"$candidates"
  count=$(printf '%s' "$canonical_candidates" | sed '/^$/d' | wc -l | tr -d ' ')
  [[ "$count" == 1 ]] \
    || fail "$label native input pattern resolves to multiple distinct files"
  canonical=${canonical_candidates%%$'\n'*}
  [[ -f "$canonical" && ! -L "$canonical" ]] \
    || fail "$label native input target is not one regular non-symlink file"
  mode=$(entry_mode "$canonical")
  (( (8#$mode & 8#222) == 0 )) || fail "$label native input target must be immutable"
  [[ $(entry_links "$canonical") == 1 ]] \
    || fail "$label native input target must not be a hard link"
  printf '%s\n' "$canonical"
}

if ((fixture_mode)); then
  libsodium_source=$(resolve_native_input \
    libsodium "$repository/fixture-native/libsodium" 'libsodium.fixture')
  blst_source=$(resolve_native_input blst "$repository/fixture-native/blst" 'libblst.fixture')
  secp_source=$(resolve_native_input \
    libsecp256k1 "$repository/fixture-native/secp256k1" 'libsecp256k1.fixture')
else
  [[ -n "${CARDANO_BEAN_LIBSODIUM-}" ]] \
    || fail "CARDANO_BEAN_LIBSODIUM must name the pinned Nix library directory"
  [[ -n "${CARDANO_BEAN_LIBBLST-}" ]] \
    || fail "CARDANO_BEAN_LIBBLST must name the pinned Nix library directory"
  [[ -n "${CARDANO_BEAN_LIBSECP256K1-}" ]] \
    || fail "CARDANO_BEAN_LIBSECP256K1 must name the pinned Nix library directory"
  libsodium_source=$(resolve_native_input \
    libsodium "$CARDANO_BEAN_LIBSODIUM" "libsodium*.$extension")
  blst_source=$(resolve_native_input blst "$CARDANO_BEAN_LIBBLST" "libblst*.$extension")
  secp_source=$(resolve_native_input \
    libsecp256k1 "$CARDANO_BEAN_LIBSECP256K1" "libsecp256k1*.$extension")
fi

libsodium_original=$(native_record "$libsodium_source")
blst_original=$(native_record "$blst_source")
secp_original=$(native_record "$secp_source")

declare -A tool_path=(
  [gradle]="$gradle"
  [java]="$java"
  [cargo]="$cargo"
  [rustc]="$rustc"
  [git]="$git_tool"
)
declare -A tool_original
for tool_name in gradle java cargo rustc git; do
  tool_original[$tool_name]=$(tool_record "${tool_path[$tool_name]}")
done

bundle="$work/bundle"
mkdir -p "$bundle/runs"

source_inputs=(
  config/architecture/r12-native-proof-rows.tsv
  crypto-ffi-sodium/native/ed25519-batch/Cargo.lock
  crypto-ffi-sodium/native/ed25519-batch/Cargo.toml
  crypto-ffi-sodium/native/ed25519-batch/src/lib.rs
  crypto-ffi-sodium/src/test/java/com/zw3rk/bean/crypto/Bls12381KeygenTest.java
  crypto-ffi-sodium/src/test/java/com/zw3rk/bean/crypto/sodium/Ed25519BatchNativeTest.java
  crypto-ffi-sodium/src/test/java/com/zw3rk/bean/crypto/sodium/SodiumEd25519Test.java
  node-app/src/main/java/com/zw3rk/bean/node/NodeDistributionNativeSmokeMain.java
  node-app/src/test/java/com/zw3rk/bean/node/ProcessMemoryTest.java
  scripts/architecture/run-local-split-native-proof.sh
  scripts/architecture/verify-local-split-native-proof.sh
  storage/src/test/java/com/zw3rk/bean/storage/RawUtxoStoreTest.java
)
{
  printf 'path\tsha256\n'
  for relative in "${source_inputs[@]}"; do
    [[ -f "$repository/$relative" && ! -L "$repository/$relative" ]] \
      || fail "required native proof source input is absent: $relative"
    printf '%s\t%s\n' "$relative" "$(sha256_file "$repository/$relative")"
  done
} >"$bundle/source-inputs.tsv"

expected_arguments="$bundle/expected-arguments.tsv"
cat >"$expected_arguments" <<'ARGUMENTS'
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
actual_arguments="$bundle/actual-arguments.tsv"
printf 'run\tcommand\tindex\targument\n' >"$actual_arguments"

gradle_args=(
  --no-daemon
  --no-build-cache
  --rerun-tasks
  --refresh-dependencies
  --max-workers=1
  --console=plain
  --dependency-verification=strict
)

write_log_header() {
  local destination=$1
  local run=$2
  local command_id=$3
  printf 'format=bean-local-split-native-execution-log-v1\nrun=%s\ncommand=%s\n' \
    "$run" "$command_id" >"$destination"
}

run_logged() {
  local destination=$1
  local run=$2
  local command_id=$3
  local terminal=$4
  shift 4
  local index=0 argument normalized
  for argument in "$@"; do
    LC_ALL=C perl -e 'exit($ARGV[0] =~ /[\x00-\x1f\x7f\t\r\n]/ ? 1 : 0)' -- "$argument" \
      || fail "$command_id contains an argument unsafe for the evidence ledger"
    normalized=$argument
    case "$normalized" in
      "$gradle") normalized=TOOL:gradle ;;
      "$java") normalized=TOOL:java ;;
      "$cargo") normalized=TOOL:cargo ;;
      "$rustc") normalized=TOOL:rustc ;;
      "$git_tool") normalized=TOOL:git ;;
      -Dcardano.bean.*.path="$bundle/runs/$run/native/"*)
        normalized="${normalized%%=*}=SNAPSHOT/${normalized##*/}"
        ;;
    esac
    printf '%s\t%s\t%s\t%s\n' "$run" "$command_id" "$index" "$normalized" \
      >>"$actual_arguments"
    ((index += 1))
  done
  write_log_header "$destination" "$run" "$command_id"
  if ! "$@" >>"$destination" 2>&1; then
    sed -n '1,240p' "$destination" >&2
    fail "$command_id failed for run $run"
  fi
  printf 'terminal=%s\n' "$terminal" >>"$destination"
}

copy_junit() {
  local source=$1
  local destination=$2
  [[ -f "$source" && ! -L "$source" ]] || fail "required JUnit XML is absent: $source"
  install -m 0444 "$source" "$destination"
}

snapshot_native() {
  local source=$1
  local destination=$2
  install -m 0444 "$source" "$destination"
  [[ $(entry_links "$destination") == 1 ]] || fail "native snapshot must not be a hard link"
}

tree_ledger() {
  local root=$1
  local destination=$2
  (
    cd "$root"
    printf 'path\tsha256\tmode\tsize\n'
    find -P . -type f ! -name tree.tsv -print0 | LC_ALL=C sort -z \
      | while IFS= read -r -d '' path; do
          relative=${path#./}
          printf '%s\t%s\t%04d\t%s\n' \
            "$relative" "$(sha256_file "$path")" "$(entry_mode "$path")" "$(entry_size "$path")"
        done
  ) >"$destination"
}

for run in one two; do
  clone="$work/clone-$run"
  gradle_cache="$work/gradle-cache-$run"
  cargo_home="$work/cargo-home-$run"
  cargo_target="$work/cargo-target-$run"
  run_bundle="$bundle/runs/$run"
  mkdir -p "$run_bundle/logs" "$run_bundle/versions" "$run_bundle/junit" \
    "$run_bundle/native"

  work_paths=("$clone" "$gradle_cache" "$cargo_home" "$cargo_target" "$output")
  if ((fixture_mode)) && [[ "${BEAN_NATIVE_PROOF_FIXTURE_COLLIDE_CACHES-0}" == 1 ]] \
    && [[ "$run" == two ]]; then
    gradle_cache="$work/gradle-cache-one"
    work_paths=("$clone" "$gradle_cache" "$cargo_home" "$cargo_target" "$output")
    fail "proof work paths must be pairwise disjoint"
  fi
  for ((left = 0; left < ${#work_paths[@]}; left++)); do
    for ((right = left + 1; right < ${#work_paths[@]}; right++)); do
      if path_contains "${work_paths[$left]}" "${work_paths[$right]}" \
        || path_contains "${work_paths[$right]}" "${work_paths[$left]}"; then
        fail "proof work paths must be pairwise disjoint"
      fi
    done
  done
  for absent in "$clone" "$gradle_cache" "$cargo_home" "$cargo_target"; do
    [[ ! -e "$absent" && ! -L "$absent" ]] \
      || fail "proof work path was not initially absent: $absent"
  done

  "$git_tool" clone --quiet --no-local --no-hardlinks "$repository" "$clone"
  "$git_tool" -C "$clone" checkout --quiet --detach "$source_sha"
  assert_clean_exact_repository "$clone" "fresh source clone $run"
  if ((fixture_mode)) && [[ "${BEAN_NATIVE_PROOF_FIXTURE_ADD_ALTERNATE-0}" == 1 ]] \
    && [[ "$run" == one ]]; then
    git_dir=$("$git_tool" -C "$clone" rev-parse --absolute-git-dir)
    printf '%s\n' "$repository/.git/objects" >"$git_dir/objects/info/alternates"
  fi
  assert_no_alternates "$clone"

  if [[ "$run" == one ]]; then
    assert_no_shared_regular_inodes \
      "$repository" "$clone" \
      "fresh source clone shares regular-file inodes with candidate repository" "$work/private"
  else
    if ((fixture_mode)) && [[ "${BEAN_NATIVE_PROOF_FIXTURE_HARDLINK_CLONES-0}" == 1 ]]; then
      rm "$clone/settings.gradle.kts"
      ln "$work/clone-one/settings.gradle.kts" "$clone/settings.gradle.kts"
    fi
    assert_no_shared_regular_inodes \
      "$work/clone-one" "$clone" \
      "fresh source clones share regular-file inodes" "$work/private"
    assert_no_shared_regular_inodes \
      "$repository" "$clone" \
      "fresh source clone shares regular-file inodes with candidate repository" "$work/private"
  fi

  snapshot_native "$libsodium_source" "$run_bundle/native/libsodium.$extension"
  snapshot_native "$blst_source" "$run_bundle/native/libblst.$extension"
  snapshot_native "$secp_source" "$run_bundle/native/libsecp256k1.$extension"
  assert_native_unchanged libsodium "$libsodium_source" "$libsodium_original"
  assert_native_unchanged blst "$blst_source" "$blst_original"
  assert_native_unchanged libsecp256k1 "$secp_source" "$secp_original"
  libsodium_snapshot="$run_bundle/native/libsodium.$extension"
  blst_snapshot="$run_bundle/native/libblst.$extension"
  secp_snapshot="$run_bundle/native/libsecp256k1.$extension"

  mkdir "$gradle_cache"
  GRADLE_USER_HOME="$gradle_cache" run_logged \
    "$run_bundle/versions/gradle.log" "$run" gradle-version GRADLE_VERSION_OK \
    "$gradle" "${gradle_args[@]}" --version
  grep -Fxq 'Gradle 9.4.1' "$run_bundle/versions/gradle.log" \
    || fail "Gradle executable is not exact version 9.4.1"
  run_logged "$run_bundle/versions/java.log" "$run" java-version JAVA_VERSION_OK \
    "$java" -version
  grep -Eq 'version "?25([.]|")' "$run_bundle/versions/java.log" \
    || fail "Java executable is not JDK 25"
  run_logged "$run_bundle/versions/cargo.log" "$run" cargo-version CARGO_VERSION_OK \
    "$cargo" --version
  run_logged "$run_bundle/versions/rustc.log" "$run" rustc-version RUSTC_VERSION_OK \
    "$rustc" --version
  run_logged "$run_bundle/versions/git.log" "$run" git-version GIT_VERSION_OK \
    "$git_tool" --version

  (
    cd "$clone"
    BEAN_NATIVE_PROOF_PLATFORM_EXT="$extension" \
      CARGO_HOME="$cargo_home" \
      CARGO_TARGET_DIR="$cargo_target" \
      RUSTC="$rustc" \
      RUSTFLAGS="--remap-path-prefix=$clone=/source --remap-path-prefix=$cargo_home=/cargo-home --remap-path-prefix=$cargo_target=/target" \
      run_logged "$run_bundle/logs/cargo-build.log" "$run" cargo-build CARGO_BUILD_OK \
        "$cargo" build --release --locked \
          --manifest-path crypto-ffi-sodium/native/ed25519-batch/Cargo.toml
  )
  batch_built="$cargo_target/release/libed25519batch.$extension"
  [[ -f "$batch_built" && ! -L "$batch_built" ]] \
    || fail "Cargo did not build the expected ed25519 batch cdylib"
  snapshot_native "$batch_built" "$run_bundle/native/libed25519batch.$extension"
  mkdir -p "$clone/crypto-ffi-sodium/native/ed25519-batch/target/release"
  install -m 0444 "$batch_built" \
    "$clone/crypto-ffi-sodium/native/ed25519-batch/target/release/libed25519batch.$extension"

  (
    cd "$clone"
    GRADLE_USER_HOME="$gradle_cache" run_logged \
      "$run_bundle/logs/crypto.log" "$run" crypto-tests CRYPTO_TESTS_OK \
      "$gradle" "${gradle_args[@]}" \
        "-Dcardano.bean.libsodium.path=$libsodium_snapshot" \
        "-Dcardano.bean.libblst.path=$blst_snapshot" \
        "-Dcardano.bean.libed25519batch.path=$run_bundle/native/libed25519batch.$extension" \
        :crypto-ffi-sodium:test \
        --tests com.zw3rk.bean.crypto.sodium.SodiumEd25519Test \
        --tests com.zw3rk.bean.crypto.Bls12381KeygenTest \
        --tests com.zw3rk.bean.crypto.sodium.Ed25519BatchNativeTest
    GRADLE_USER_HOME="$gradle_cache" run_logged \
      "$run_bundle/logs/diffusion.log" "$run" diffusion-test DIFFUSION_TEST_OK \
      "$gradle" "${gradle_args[@]}" \
        :node-app:test \
        --tests com.zw3rk.bean.node.ProcessMemoryTest.residentIsPlausibleOnDarwinOrLinux
    GRADLE_USER_HOME="$gradle_cache" run_logged \
      "$run_bundle/logs/storage.log" "$run" storage-test STORAGE_TEST_OK \
      "$gradle" "${gradle_args[@]}" \
        :storage:test \
        --tests com.zw3rk.bean.storage.RawUtxoStoreTest.reopenPersisted
    GRADLE_USER_HOME="$gradle_cache" run_logged \
      "$run_bundle/logs/node-classes.log" "$run" node-classes NODE_CLASSES_OK \
      "$gradle" "${gradle_args[@]}" :node-app:installDist
    run_logged "$run_bundle/logs/node-smoke.log" "$run" node-smoke NODE_SMOKE_OK \
      "$java" --enable-native-access=ALL-UNNAMED \
        "-Dcardano.bean.libsodium.path=$libsodium_snapshot" \
        "-Dcardano.bean.libblst.path=$blst_snapshot" \
        "-Dcardano.bean.libsecp256k1.path=$secp_snapshot" \
        -cp 'node-app/build/install/node-app/lib/*' \
        com.zw3rk.bean.node.NodeDistributionNativeSmokeMain
  )

  copy_junit \
    "$clone/crypto-ffi-sodium/build/test-results/test/TEST-com.zw3rk.bean.crypto.sodium.SodiumEd25519Test.xml" \
    "$run_bundle/junit/TEST-com.zw3rk.bean.crypto.sodium.SodiumEd25519Test.xml"
  copy_junit \
    "$clone/crypto-ffi-sodium/build/test-results/test/TEST-com.zw3rk.bean.crypto.Bls12381KeygenTest.xml" \
    "$run_bundle/junit/TEST-com.zw3rk.bean.crypto.Bls12381KeygenTest.xml"
  copy_junit \
    "$clone/crypto-ffi-sodium/build/test-results/test/TEST-com.zw3rk.bean.crypto.sodium.Ed25519BatchNativeTest.xml" \
    "$run_bundle/junit/TEST-com.zw3rk.bean.crypto.sodium.Ed25519BatchNativeTest.xml"
  copy_junit \
    "$clone/node-app/build/test-results/test/TEST-com.zw3rk.bean.node.ProcessMemoryTest.xml" \
    "$run_bundle/junit/TEST-com.zw3rk.bean.node.ProcessMemoryTest.xml"
  copy_junit \
    "$clone/storage/build/test-results/test/TEST-com.zw3rk.bean.storage.RawUtxoStoreTest.xml" \
    "$run_bundle/junit/TEST-com.zw3rk.bean.storage.RawUtxoStoreTest.xml"

  {
    printf 'library\tsource_path\tsource_mode\tsource_identity\tsource_size\tsource_sha256\tsnapshot_sha256\n'
    for native_name in libsodium blst libsecp256k1; do
      case "$native_name" in
        libsodium) source=$libsodium_source; snapshot=$libsodium_snapshot ;;
        blst) source=$blst_source; snapshot=$blst_snapshot ;;
        libsecp256k1) source=$secp_source; snapshot=$secp_snapshot ;;
      esac
      printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
        "$native_name" "$source" "$(entry_mode "$source")" "$(entry_identity "$source")" \
        "$(entry_size "$source")" "$(sha256_file "$source")" "$(sha256_file "$snapshot")"
    done
    printf 'ed25519batch\tcargo-build\t-\t-\t%s\t%s\t%s\n' \
      "$(entry_size "$batch_built")" "$(sha256_file "$batch_built")" \
      "$(sha256_file "$run_bundle/native/libed25519batch.$extension")"
  } >"$run_bundle/native-libraries.tsv"

  {
    printf 'format=bean-local-split-native-run-v1\n'
    printf 'run=%s\n' "$run"
    printf 'source_sha=%s\n' "$source_sha"
    printf 'source_tree=%s\n' "$source_tree"
    printf 'platform=%s\n' "$platform"
    printf 'rows=NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE\n'
    printf 'crypto=PASS\n'
    printf 'diffusion=PASS\n'
    printf 'storage=PASS\n'
    printf 'node_native_smoke=PASS\n'
    printf 'libsodium_sha256=%s\n' "$(sha256_file "$libsodium_snapshot")"
    printf 'blst_sha256=%s\n' "$(sha256_file "$blst_snapshot")"
    printf 'ed25519batch_sha256=%s\n' \
      "$(sha256_file "$run_bundle/native/libed25519batch.$extension")"
    printf 'libsecp256k1_sha256=%s\n' "$(sha256_file "$secp_snapshot")"
    printf 'secp_authority=LOADABILITY_ONLY_PRODUCTION_CRYPTO_REMAINS_BOUNCYCASTLE\n'
  } >"$run_bundle/result.properties"

  find -P "$run_bundle" -type f -exec chmod 0444 {} +
  tree_ledger "$run_bundle" "$run_bundle/tree.tsv"
  chmod 0444 "$run_bundle/tree.tsv"
  assert_clean_exact_repository "$clone" "completed source clone $run"
done

one_normalized="$work/private/result-one.normalized"
two_normalized="$work/private/result-two.normalized"
grep -v '^run=' "$bundle/runs/one/result.properties" >"$one_normalized"
grep -v '^run=' "$bundle/runs/two/result.properties" >"$two_normalized"
cmp -s "$one_normalized" "$two_normalized" \
  || fail "two native proof runs produced different semantic results"

if ((fixture_mode)) && [[ "${BEAN_NATIVE_PROOF_FIXTURE_MUTATE_NATIVE-0}" == 1 ]]; then
  chmod u+w "$libsodium_source"
  printf 'coherent replacement\n' >>"$libsodium_source"
fi
if ((fixture_mode)) && [[ "${BEAN_NATIVE_PROOF_FIXTURE_MUTATE_TOOL-0}" == 1 ]]; then
  replacement="$work/private/gradle-replacement"
  cp "$gradle" "$replacement"
  chmod u+w "$replacement"
  printf '\n' >>"$replacement"
  chmod 0555 "$replacement"
  chmod u+w "$gradle"
  mv "$replacement" "$gradle"
fi

assert_native_unchanged libsodium "$libsodium_source" "$libsodium_original"
assert_native_unchanged blst "$blst_source" "$blst_original"
assert_native_unchanged libsecp256k1 "$secp_source" "$secp_original"
for tool_name in gradle java cargo rustc git; do
  assert_tool_unchanged \
    "$tool_name" "${tool_path[$tool_name]}" "${tool_original[$tool_name]}"
done
assert_clean_exact_repository "$ROOT" "tool root after execution"
assert_clean_exact_repository "$repository" "source repository after execution"

{
  printf 'tool\tpath\tmode\tidentity\tsha256\tversion_log_one_sha256\tversion_log_two_sha256\n'
  for tool_name in gradle java cargo rustc git; do
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
      "$tool_name" "${tool_path[$tool_name]}" "$(entry_mode "${tool_path[$tool_name]}")" \
      "$(entry_identity "${tool_path[$tool_name]}")" "$(sha256_file "${tool_path[$tool_name]}")" \
      "$(sha256_file "$bundle/runs/one/versions/$tool_name.log")" \
      "$(sha256_file "$bundle/runs/two/versions/$tool_name.log")"
  done
} >"$bundle/tools.tsv"

manifest="$bundle/manifest.tsv"
{
  printf 'format=bean-local-split-native-proof-v1\n'
  printf 'source_sha=%s\n' "$source_sha"
  printf 'source_tree=%s\n' "$source_tree"
  printf 'version=0.1.0-cut.%s\n' "${source_sha:0:12}"
  printf 'platform=%s\n' "$platform"
  printf 'rows=NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE\n'
  printf 'scope=CURRENT-PLATFORM-NATIVE-RUNTIME-ONLY\n'
  printf 'authority=ADR-0041-LOCAL-ONLY-NOT-REMOTE-NOT-DEPLOYMENT-NOT-D08\n'
  printf 'path\tsha256\n'
  (
    cd "$bundle"
    find -P . -type f ! -name manifest.tsv -print0 | LC_ALL=C sort -z \
      | while IFS= read -r -d '' path; do
          printf '%s\t%s\n' "${path#./}" "$(sha256_file "$path")"
        done
  )
} >"$manifest"

find -P "$bundle" -type f -exec chmod 0444 {} +
find -P "$bundle" -type d -exec chmod 0555 {} +

verifier_args=(
  --repository "$repository"
  --bundle "$bundle"
  --gradle "$gradle"
  --java "$java"
  --cargo "$cargo"
  --rustc "$rustc"
  --git "$git_tool"
)
if ((fixture_mode)); then
  verifier_args=(--allow-fixture "${verifier_args[@]}")
fi
"$root_verifier" "${verifier_args[@]}" >/dev/null

for tool_name in gradle java cargo rustc git; do
  assert_tool_unchanged \
    "$tool_name" "${tool_path[$tool_name]}" "${tool_original[$tool_name]}"
done
assert_native_unchanged libsodium "$libsodium_source" "$libsodium_original"
assert_native_unchanged blst "$blst_source" "$blst_original"
assert_native_unchanged libsecp256k1 "$secp_source" "$secp_original"
assert_clean_exact_repository "$ROOT" "tool root before publication"
assert_clean_exact_repository "$repository" "source repository before publication"

chmod 0755 "$bundle"
mv "$bundle" "$output"
chmod 0555 "$output"
"$root_verifier" \
  "${verifier_args[@]/$bundle/$output}" >/dev/null
for tool_name in gradle java cargo rustc git; do
  assert_tool_unchanged \
    "$tool_name" "${tool_path[$tool_name]}" "${tool_original[$tool_name]}"
done
assert_native_unchanged libsodium "$libsodium_source" "$libsodium_original"
assert_native_unchanged blst "$blst_source" "$blst_original"
assert_native_unchanged libsecp256k1 "$secp_source" "$secp_original"
printf 'PASS: immutable two-run local native proof: %s\n' "$output"
