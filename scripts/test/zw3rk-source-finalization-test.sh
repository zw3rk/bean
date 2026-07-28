#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
FINALIZER="$ROOT/scripts/architecture/finalize-zw3rk-source.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-zw3rk-finalization-test.XXXXXX")
TMP=$(cd "$TMP" && pwd -P)
trap 'find -P "$TMP" -type d -exec chmod u+rwx {} + 2>/dev/null || true; rm -rf "$TMP"' EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

expect_failure() {
  local label=$1
  local expected=$2
  shift 2
  local output
  if output=$("$@" 2>&1); then
    fail "$label unexpectedly passed"
  fi
  [[ "$output" == *"$expected"* ]] \
    || fail "$label: expected '$expected', got: $output"
}

sha256_file() {
  shasum -a 256 "$1" | awk '{print $1}'
}

path_identity() {
  perl -e '
    my @s = lstat($ARGV[0]);
    die "missing path\n" unless @s;
    print "$s[0]:$s[1]\n";
  ' "$1"
}

tree_snapshot() {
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
            local $/;
            $payload = sha256_hex(<$fh> // "");
            close($fh) or die "close $path: $!\n";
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

physical_tool() {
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

tool_version() {
  local output
  output=$("$1" --version)
  printf '%s\n' "${output%%$'\n'*}"
}

GIT_TOOL=$(physical_tool "$(command -v git)")
MAKE_TOOL=$(physical_tool "$(command -v make)")
CC_TOOL=$(physical_tool "$(command -v cc)")
GRADLE_TOOL=$(physical_tool /usr/bin/true)
GRADLE_RUNTIME_ROOT=$GRADLE_TOOL
if [[ -d /nix/store ]]; then
  for candidate in /nix/store/*-gradle-*/bin/gradle; do
    [[ -f "$candidate" && -x "$candidate" && ! -L "$candidate" ]] || continue
    GRADLE_TOOL=$candidate
    GRADLE_RUNTIME_ROOT=${candidate%/bin/gradle}
    break
  done
fi
JAVA_HOME=/usr
if [[ -d /nix/store ]]; then
  for candidate in \
    /nix/store/*-jdk-*/Library/Java/JavaVirtualMachines/*.jdk/Contents/Home; do
    [[ -d "$candidate" && ! -L "$candidate" \
      && -f "$candidate/bin/java" && ! -L "$candidate/bin/java" ]] || continue
    JAVA_HOME=$candidate
    break
  done
fi
JAVA_HOME_IDENTITY=$(path_identity "$JAVA_HOME")
JAVA_TOOL=$(physical_tool "$JAVA_HOME/bin/java")
GRADLE_RUNTIME_IDENTITY=$(path_identity "$GRADLE_RUNTIME_ROOT")
GRADLE_RUNTIME_FINGERPRINT=$(runtime_closure_fingerprint "$GRADLE_RUNTIME_ROOT")
JAVA_HOME_FINGERPRINT=$(runtime_closure_fingerprint "$JAVA_HOME")
GIT_TOOL_MODE=$(file_mode "$GIT_TOOL")
MAKE_TOOL_MODE=$(file_mode "$MAKE_TOOL")
CC_TOOL_MODE=$(file_mode "$CC_TOOL")
GRADLE_TOOL_MODE=$(file_mode "$GRADLE_TOOL")
JAVA_TOOL_MODE=$(file_mode "$JAVA_TOOL")
GIT_TOOL_IDENTITY=$(path_identity "$GIT_TOOL")
MAKE_TOOL_IDENTITY=$(path_identity "$MAKE_TOOL")
CC_TOOL_IDENTITY=$(path_identity "$CC_TOOL")
GRADLE_TOOL_IDENTITY=$(path_identity "$GRADLE_TOOL")
JAVA_TOOL_IDENTITY=$(path_identity "$JAVA_TOOL")
GIT_TOOL_SHA256=$(sha256_file "$GIT_TOOL")
MAKE_TOOL_SHA256=$(sha256_file "$MAKE_TOOL")
CC_TOOL_SHA256=$(sha256_file "$CC_TOOL")
GRADLE_TOOL_SHA256=$(sha256_file "$GRADLE_TOOL")
JAVA_TOOL_SHA256=$(sha256_file "$JAVA_TOOL")
GIT_TOOL_VERSION=$(tool_version "$GIT_TOOL")
MAKE_TOOL_VERSION=$(tool_version "$MAKE_TOOL")
CC_TOOL_VERSION=$(tool_version "$CC_TOOL")

if [[ -d /nix/store ]]; then
  [[ "$GIT_TOOL" == /nix/store/* ]] \
    || fail "fixture Git is not the real pinned Nix-store executable"
  perl -MFcntl=:mode -e '
    my @s = lstat($ARGV[0]);
    exit 1 unless @s && S_ISDIR($s[2]) && $s[4] == 0
      && ($s[2] & S_ISVTX) != 0 && ($s[2] & 0020) != 0;
  ' /nix/store \
    || fail "fixture Nix store does not exercise sticky group-writable ancestry"
fi

assert_no_shared_regular_inode() {
  perl -MFile::Find -e '
    use strict;
    use warnings;
    my ($stage, @other) = @ARGV;
    my %other_inode;
    for my $root (@other) {
      find(
        {
          no_chdir => 1,
          follow => 0,
          wanted => sub {
            lstat($File::Find::name) or die "lstat: $!\n";
            return unless -f _;
            my @s = stat(_);
            $other_inode{"$s[0]:$s[1]"} = $File::Find::name;
          },
        },
        $root
      );
    }
    find(
      {
        no_chdir => 1,
        follow => 0,
        wanted => sub {
          lstat($File::Find::name) or die "lstat: $!\n";
          return unless -f _;
          my @s = stat(_);
          my $key = "$s[0]:$s[1]";
          die "$File::Find::name shares an inode with $other_inode{$key}\n"
            if exists $other_inode{$key};
        },
      },
      $stage
    );
  ' "$1" "$2" "$3" \
    || fail "independent final stage shares a regular-file inode"
}

write_fixture_makefile() {
  local path=$1
  cat >"$path" <<'MAKE'
.PHONY: policy-check cut-cold-check
policy-check:
	@printf 'PASS fixture policy\n'
cut-cold-check:
	@test -n "$$ZW3RK_ARTIFACT_REPOSITORY_URI"
	@test -n "$$ZW3RK_ARTIFACT_VERSION"
	@test -n "$$ZW3RK_ARTIFACT_LEDGER_SHA256"
	@test -n "$$GRADLE_USER_HOME"
	@test ! -e "$$GRADLE_USER_HOME"
	@mkdir "$$GRADLE_USER_HOME"
	@if test -n "$$BEAN_ZW3RK_FINALIZER_TEST_EXPECT_CLEAN_COLD_ENV"; then \
	  test "$$GRADLE" = "$$BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_GRADLE"; \
	  test "$$JAVA_HOME" = "$$BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_JAVA_HOME"; \
	  test "$$PATH" = "$$BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_PATH"; \
	  test "$$(command -v git)" = "$$BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_GIT"; \
	  test "$$(command -v make)" = "$$BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_MAKE"; \
	  test "$$(command -v cc)" = "$$BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_CC"; \
	  test "$$(command -v java)" = "$$BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_JAVA"; \
	  test -z "$$JAVA_TOOL_OPTIONS"; \
	  test -z "$$JDK_JAVA_OPTIONS"; \
	  test -z "$$_JAVA_OPTIONS"; \
	  test -z "$$JAVA_OPTS"; \
	  test -z "$$GRADLE_OPTS"; \
	  test -z "$$NIX_CONFIG"; \
	  test -z "$$NIX_PATH"; \
	  ! env | grep -q '^ORG_GRADLE_PROJECT_'; \
	  bash -c ':'; \
	fi
	@if test -n "$$BEAN_ZW3RK_FINALIZER_TEST_RECIPE_MARKER"; then \
	  : >"$$BEAN_ZW3RK_FINALIZER_TEST_RECIPE_MARKER"; \
	fi
	@if test -n "$$BEAN_ZW3RK_FINALIZER_TEST_COLD_BARRIER_READY"; then \
	  : >"$$BEAN_ZW3RK_FINALIZER_TEST_COLD_BARRIER_READY"; \
	  while test ! -e "$$BEAN_ZW3RK_FINALIZER_TEST_COLD_BARRIER_RELEASE"; do \
	    sleep 0.02; \
	  done; \
	fi
	@printf 'PASS fixture cold check\n'
MAKE
}

new_downstream_repository() {
  local path=$1
  local owner=$2
  git -C "$path" init -q -b master
  git -C "$path" config user.name "Fixture"
  git -C "$path" config user.email "fixture@example.invalid"
  printf '%s accepted downstream\n' "$owner" >"$path/owner.txt"
  write_fixture_makefile "$path/Makefile"
  git_commit_all "$path" "fixture: accepted $owner downstream"
}

git_commit_all() {
  local repository=$1
  local message=$2
  local author_date=${3:-2026-07-27T01:02:03+00:00}
  local committer_date=${4:-$author_date}
  git -C "$repository" add -A
  GIT_AUTHOR_DATE="$author_date" \
  GIT_COMMITTER_DATE="$committer_date" \
    git -c commit.gpgsign=false -C "$repository" commit -qm "$message"
}

install_safe_fixture_hooks() {
  local repository=$1
  mkdir -p "$repository/scripts/hooks"
  local hook
  for hook in pre-commit commit-msg pre-push; do
    {
      printf '%s\n' '#!/usr/bin/env bash' 'set -euo pipefail'
      printf "printf 'PASS fixture %s hook\\\\n' >/dev/null\n" "$hook"
    } >"$repository/scripts/hooks/$hook"
    chmod +x "$repository/scripts/hooks/$hook"
  done
}

expected_final_commit() {
  local source=$1
  local cut_sha=$2
  local tree_oid=$3
  local epoch timezone
  epoch=$(git -C "$source" show -s --format=%ct "$cut_sha")
  timezone=$(git -C "$source" show -s --format=%ci "$cut_sha" | awk '{print $NF}')
  {
    printf 'tree %s\n' "$tree_oid"
    printf 'parent %s\n' "$cut_sha"
    printf 'author Cardano Bean Split Coordinator <split-coordinator@example.invalid> %s %s\n' \
      "$epoch" "$timezone"
    printf 'committer Cardano Bean Split Coordinator <split-coordinator@example.invalid> %s %s\n' \
      "$epoch" "$timezone"
    printf '\ncut: finalize zw3rk retained source at %s\n' "$cut_sha"
  } | git hash-object -t commit --stdin
}

write_authority() {
  local base=$1
  local expected_tree=${2:-$(<"$base/expected-tree")}
  local expected_commit=${3:-$(<"$base/expected-commit")}
  {
    printf 'format=bean-zw3rk-source-finalization-authority-v1\n'
    printf 'scope=REPLACE_SOURCE_WITH_ZW3RK_ONLY_MASTER\n'
    printf 'cut_sha=%s\n' "$(<"$base/cut-sha")"
    printf 'source_repository=%s\n' "$base/source/cardano-bean"
    printf 'coordinator_archive=%s\n' "$base/coordinator/transaction"
    printf 'zw3rk_rehearsal_repository=%s\n' "$base/zw3rk-prune-rehearsal"
    printf 'final_stage_repository=%s\n' \
      "$base/coordinator/transaction/finalization/staged/zw3rk-final"
    printf 'backup_repository=%s\n' "$base/backup/cardano-bean-original"
    printf 'failed_final_repository=%s\n' \
      "$base/coordinator/transaction/finalization/failed/zw3rk-final"
    printf 'expected_final_tree=%s\n' "$expected_tree"
    printf 'expected_final_commit=%s\n' "$expected_commit"
    printf 'origin_url=https://example.invalid/zw3rk/cardano-bean.git\n'
    printf 'git_tool_path=%s\n' "$GIT_TOOL"
    printf 'git_tool_mode=%s\n' "$GIT_TOOL_MODE"
    printf 'git_tool_identity=%s\n' "$GIT_TOOL_IDENTITY"
    printf 'git_tool_sha256=%s\n' "$GIT_TOOL_SHA256"
    printf 'git_tool_version=%s\n' "$GIT_TOOL_VERSION"
    printf 'make_tool_path=%s\n' "$MAKE_TOOL"
    printf 'make_tool_mode=%s\n' "$MAKE_TOOL_MODE"
    printf 'make_tool_identity=%s\n' "$MAKE_TOOL_IDENTITY"
    printf 'make_tool_sha256=%s\n' "$MAKE_TOOL_SHA256"
    printf 'make_tool_version=%s\n' "$MAKE_TOOL_VERSION"
    printf 'cc_tool_path=%s\n' "$CC_TOOL"
    printf 'cc_tool_mode=%s\n' "$CC_TOOL_MODE"
    printf 'cc_tool_identity=%s\n' "$CC_TOOL_IDENTITY"
    printf 'cc_tool_sha256=%s\n' "$CC_TOOL_SHA256"
    printf 'cc_tool_version=%s\n' "$CC_TOOL_VERSION"
    printf 'gradle_tool_path=%s\n' "$GRADLE_TOOL"
    printf 'gradle_tool_mode=%s\n' "$GRADLE_TOOL_MODE"
    printf 'gradle_tool_identity=%s\n' "$GRADLE_TOOL_IDENTITY"
    printf 'gradle_tool_sha256=%s\n' "$GRADLE_TOOL_SHA256"
    printf 'gradle_runtime_root=%s\n' "$GRADLE_RUNTIME_ROOT"
    printf 'gradle_runtime_identity=%s\n' "$GRADLE_RUNTIME_IDENTITY"
    printf 'gradle_runtime_fingerprint=%s\n' "$GRADLE_RUNTIME_FINGERPRINT"
    printf 'java_home=%s\n' "$JAVA_HOME"
    printf 'java_home_identity=%s\n' "$JAVA_HOME_IDENTITY"
    printf 'java_home_fingerprint=%s\n' "$JAVA_HOME_FINGERPRINT"
    printf 'java_tool_path=%s\n' "$JAVA_TOOL"
    printf 'java_tool_mode=%s\n' "$JAVA_TOOL_MODE"
    printf 'java_tool_identity=%s\n' "$JAVA_TOOL_IDENTITY"
    printf 'java_tool_sha256=%s\n' "$JAVA_TOOL_SHA256"
    printf 'protected_www_repository=%s\n' "$base/protected/www"
    printf 'protected_profile_tree=%s\n' "$base/protected/profile"
  } >"$base/zw3rk-source-finalization-authority.properties"
  chmod 0600 "$base/zw3rk-source-finalization-authority.properties"
}

new_fixture() {
  local name=$1
  local base="$TMP/$name"
  local source_author_date=${FIXTURE_SOURCE_AUTHOR_DATE:-2026-07-27T01:02:03+00:00}
  local source_committer_date=${FIXTURE_SOURCE_COMMITTER_DATE:-$source_author_date}
  local source="$base/source/cardano-bean"
  local rehearsal="$base/zw3rk-prune-rehearsal"
  local archive="$base/coordinator/transaction"
  mkdir -p \
    "$source" "$rehearsal" "$archive/evidence/zw3rk" "$archive/inputs" \
    "$base/backup" "$base/protected/www" "$base/protected/profile" \
    "$base/artifacts" "$base/kalxas/cardano-bean" \
    "$base/bitgongjakso/cardano-bean" "$archive/evidence/kalxas" \
    "$archive/evidence/bitgongjakso"
  chmod 0700 "$archive"
  printf 'bean-zw3rk-finalization-fixture-v1\n' >"$base/.bean-zw3rk-finalization-fixture"

  git -C "$source" init -q -b master
  git -C "$source" config user.name "Fixture"
  git -C "$source" config user.email "fixture@example.invalid"
  printf 'combined source\n' >"$source/combined.txt"
  printf 'zw3rk node\n' >"$source/node.txt"
  write_fixture_makefile "$source/Makefile"
  install_safe_fixture_hooks "$source"
  mkdir -p "$source/scripts/architecture"
  cp "$ROOT/scripts/architecture/rename-no-replace.c" \
    "$source/scripts/architecture/rename-no-replace.c"
  git_commit_all "$source" "fixture: combined cut" \
    "$source_author_date" "$source_committer_date"
  git -C "$source" remote add origin \
    https://example.invalid/zw3rk/cardano-bean.git
  git -C "$source" config branch.master.remote origin
  git -C "$source" config branch.master.merge refs/heads/master
  git -C "$source" config core.hooksPath "$source/.git/hooks"
  git -C "$source" config extensions.worktreeConfig true
  git -C "$source" config rerere.enabled true
  git -C "$source" config rerere.autoupdate false
  git -C "$source" config --add credential.helper ""
  git -C "$source" config --add credential.helper '!gh auth git-credential'
  cp "$source/scripts/hooks/pre-commit" "$source/.git/hooks/pre-commit"
  chmod +x "$source/.git/hooks/pre-commit"
  ln -s ../../scripts/hooks/commit-msg "$source/.git/hooks/commit-msg"
  ln -s ../../scripts/hooks/pre-push "$source/.git/hooks/pre-push"
  local cut_sha
  cut_sha=$(git -C "$source" rev-parse HEAD)
  printf '%s\n' "$cut_sha" >"$base/cut-sha"

  git -C "$rehearsal" init -q -b master
  git -C "$rehearsal" config user.name "Fixture"
  git -C "$rehearsal" config user.email "fixture@example.invalid"
  printf 'zw3rk node retained\n' >"$rehearsal/node.txt"
  write_fixture_makefile "$rehearsal/Makefile"
  install_safe_fixture_hooks "$rehearsal"
  git_commit_all "$rehearsal" "fixture: accepted zw3rk rehearsal" \
    2026-07-28T04:05:06+00:00
  local rehearsal_head tree_oid final_commit
  rehearsal_head=$(git -C "$rehearsal" rev-parse HEAD)
  [[ $(git -C "$source" show -s --format=%ct "$cut_sha") != \
    "$(git -C "$rehearsal" show -s --format=%ct "$rehearsal_head")" ]] \
    || fail "recovery fixture must use distinct CUT and rehearsal timestamps"
  tree_oid=$(git -C "$rehearsal" rev-parse 'HEAD^{tree}')
  final_commit=$(expected_final_commit "$source" "$cut_sha" "$tree_oid")
  printf '%s\n' "$tree_oid" >"$base/expected-tree"
  printf '%s\n' "$final_commit" >"$base/expected-commit"

  git -C "$base/protected/www" init -q -b master
  git -C "$base/protected/www" config user.name "Fixture"
  git -C "$base/protected/www" config user.email "fixture@example.invalid"
  printf 'protected www\n' >"$base/protected/www/index.html"
  git_commit_all "$base/protected/www" "fixture: protected www"
  printf 'protected profile\n' >"$base/protected/profile/profile.jfr"
  if command -v xattr >/dev/null 2>&1; then
    xattr -w com.cardano.bean.fixture protected \
      "$base/protected/profile/profile.jfr" 2>/dev/null || true
    xattr -w com.cardano.bean.fixture protected \
      "$base/protected/www/index.html" 2>/dev/null || true
  fi

  new_downstream_repository "$base/kalxas/cardano-bean" kalxas
  new_downstream_repository "$base/bitgongjakso/cardano-bean" bitgongjakso
  local kalxas_head bitgong_head kalxas_tree_sha bitgong_tree_sha
  kalxas_head=$(git -C "$base/kalxas/cardano-bean" rev-parse HEAD)
  bitgong_head=$(git -C "$base/bitgongjakso/cardano-bean" rev-parse HEAD)
  perl "$ROOT/scripts/architecture/cut-materializer.pl" git-tree-ledger \
    --repository "$base/kalxas/cardano-bean" --commit HEAD \
    --output "$archive/evidence/kalxas/final-tree.tsv"
  perl "$ROOT/scripts/architecture/cut-materializer.pl" git-tree-ledger \
    --repository "$base/bitgongjakso/cardano-bean" --commit HEAD \
    --output "$archive/evidence/bitgongjakso/final-tree.tsv"
  kalxas_tree_sha=$(sha256_file "$archive/evidence/kalxas/final-tree.tsv")
  bitgong_tree_sha=$(sha256_file \
    "$archive/evidence/bitgongjakso/final-tree.tsv")
  {
    printf 'format=bean-local-split-owner-final-v1\n'
    printf 'owner=kalxas\n'
    printf 'head=%s\n' "$kalxas_head"
    printf 'tree_sha256=%s\n' "$kalxas_tree_sha"
  } >"$archive/evidence/kalxas/final.properties"
  {
    printf 'format=bean-local-split-owner-final-v1\n'
    printf 'owner=bitgongjakso\n'
    printf 'head=%s\n' "$bitgong_head"
    printf 'tree_sha256=%s\n' "$bitgong_tree_sha"
  } >"$archive/evidence/bitgongjakso/final.properties"

  printf 'path\tsha256\n' >"$base/artifacts/ledger.tsv"
  {
    printf 'format=bean-local-split-artifact-tuple-v1\n'
    printf 'cut_sha=%s\n' "$cut_sha"
    printf 'version=0.1.0-cut.%s\n' "${cut_sha:0:12}"
    printf 'ledger_sha256=%s\n' "$(sha256_file "$base/artifacts/ledger.tsv")"
  } >"$archive/inputs/artifact-tuple.properties"
  perl "$ROOT/scripts/architecture/cut-materializer.pl" git-tree-ledger \
    --repository "$rehearsal" --commit HEAD \
    --output "$archive/evidence/zw3rk/final-tree.tsv"
  local accepted_tree_sha
  accepted_tree_sha=$(sha256_file "$archive/evidence/zw3rk/final-tree.tsv")
  {
    printf 'format=bean-local-split-owner-final-v1\n'
    printf 'owner=zw3rk\n'
    printf 'head=%s\n' "$rehearsal_head"
    printf 'tree_sha256=%s\n' "$accepted_tree_sha"
  } >"$archive/evidence/zw3rk/final.properties"
  {
    printf 'format=bean-split-downstream-validation-v1\n'
    printf 'cut_sha=%s\n' "$cut_sha"
    printf 'status=ACCEPTED\n'
    printf 'kalxas_tree_sha256=%s\n' "$kalxas_tree_sha"
    printf 'bitgongjakso_tree_sha256=%s\n' "$bitgong_tree_sha"
  } >"$archive/evidence/downstream-validation.properties"
  {
    printf 'downstream_validation_sha256=%s\n' \
      "$(sha256_file "$archive/evidence/downstream-validation.properties")"
  } >"$archive/evidence/downstream-validation.sha256"
  {
    printf 'format=bean-local-three-owner-split-plan-v1\n'
    printf 'fixture_mode=1\n'
    printf 'cut_sha=%s\n' "$cut_sha"
    printf 'source_repository=%s\n' "$source"
    printf 'artifact_repository=%s\n' "$base/artifacts"
    printf 'artifact_version=0.1.0-cut.%s\n' "${cut_sha:0:12}"
    printf 'kalxas_target=%s\n' "$base/kalxas/cardano-bean"
    printf 'kalxas_head=%s\n' "$kalxas_head"
    printf 'kalxas_tree_sha256=%s\n' "$kalxas_tree_sha"
    printf 'bitgongjakso_target=%s\n' "$base/bitgongjakso/cardano-bean"
    printf 'bitgongjakso_head=%s\n' "$bitgong_head"
    printf 'bitgongjakso_tree_sha256=%s\n' "$bitgong_tree_sha"
    printf 'zw3rk_prune_staging=%s\n' "$rehearsal"
    printf 'zw3rk_rehearsal_inode=%s\n' "$(path_identity "$rehearsal")"
    printf 'zw3rk_rehearsal_head=%s\n' "$rehearsal_head"
    printf 'zw3rk_rehearsal_tree_sha256=%s\n' "$accepted_tree_sha"
    printf 'coordinator_archive=%s\n' "$archive"
  } >"$archive/plan.properties"
  {
    printf 'state=ZW3RK_PRUNE_REHEARSAL_STAGED\n'
    printf 'plan_sha256=%s\n' "$(sha256_file "$archive/plan.properties")"
  } >"$archive/state.properties"
  write_authority "$base"
  printf '%s\n' "$base"
}

FINALIZER_ARGS=()
set_finalizer_args() {
  local base=$1
  FINALIZER_ARGS=( \
    --fixture-mode \
    --fixture-root "$base" \
    --source-repository "$base/source/cardano-bean" \
    --cut-sha "$(<"$base/cut-sha")" \
    --coordinator-archive "$base/coordinator/transaction" \
    --zw3rk-rehearsal-repository "$base/zw3rk-prune-rehearsal" \
    --final-stage-repository \
      "$base/coordinator/transaction/finalization/staged/zw3rk-final" \
    --backup-repository "$base/backup/cardano-bean-original" \
    --failed-final-repository \
      "$base/coordinator/transaction/finalization/failed/zw3rk-final" \
    --authority "$base/zw3rk-source-finalization-authority.properties" \
    --git-tool "$GIT_TOOL" \
    --git-tool-mode "$GIT_TOOL_MODE" \
    --git-tool-identity "$GIT_TOOL_IDENTITY" \
    --git-tool-sha256 "$GIT_TOOL_SHA256" \
    --git-tool-version "$GIT_TOOL_VERSION" \
    --make-tool "$MAKE_TOOL" \
    --make-tool-mode "$MAKE_TOOL_MODE" \
    --make-tool-identity "$MAKE_TOOL_IDENTITY" \
    --make-tool-sha256 "$MAKE_TOOL_SHA256" \
    --make-tool-version "$MAKE_TOOL_VERSION" \
    --cc-tool "$CC_TOOL" \
    --cc-tool-mode "$CC_TOOL_MODE" \
    --cc-tool-identity "$CC_TOOL_IDENTITY" \
    --cc-tool-sha256 "$CC_TOOL_SHA256" \
    --cc-tool-version "$CC_TOOL_VERSION" \
    --gradle-tool "$GRADLE_TOOL" \
    --gradle-tool-mode "$GRADLE_TOOL_MODE" \
    --gradle-tool-identity "$GRADLE_TOOL_IDENTITY" \
    --gradle-tool-sha256 "$GRADLE_TOOL_SHA256" \
    --gradle-runtime-root "$GRADLE_RUNTIME_ROOT" \
    --gradle-runtime-identity "$GRADLE_RUNTIME_IDENTITY" \
    --gradle-runtime-fingerprint "$GRADLE_RUNTIME_FINGERPRINT" \
    --java-home "$JAVA_HOME" \
    --java-home-identity "$JAVA_HOME_IDENTITY" \
    --java-home-fingerprint "$JAVA_HOME_FINGERPRINT" \
    --java-tool "$JAVA_TOOL" \
    --java-tool-mode "$JAVA_TOOL_MODE" \
    --java-tool-identity "$JAVA_TOOL_IDENTITY" \
    --java-tool-sha256 "$JAVA_TOOL_SHA256" \
    --protected-www-repository "$base/protected/www" \
    --protected-profile-tree "$base/protected/profile" \
  )
}

run_finalizer() {
  local command=$1
  local base=$2
  shift 2
  set_finalizer_args "$base"
  "$FINALIZER" "$command" "${FINALIZER_ARGS[@]}" "$@"
}

assert_prepared() {
  local base=$1
  local archive="$base/coordinator/transaction"
  [[ $(awk -F= '$1 == "state" { print $2 }' \
    "$archive/finalization/state.properties") == FINAL_PREPARED ]] \
    || fail "finalization is not PREPARED"
  [[ -d "$archive/finalization/staged/zw3rk-final/.git" ]] \
    || fail "independent final stage is absent"
  [[ ! -e "$archive/finalization/staged/zw3rk-final/.git/objects/info/alternates" ]] \
    || fail "independent final stage retained object alternates"
  assert_no_shared_regular_inode \
    "$archive/finalization/staged/zw3rk-final" \
    "$base/source/cardano-bean" "$base/zw3rk-prune-rehearsal"
  [[ $(git -C "$archive/finalization/staged/zw3rk-final" rev-parse HEAD) == \
    "$(<"$base/expected-commit")" ]] \
    || fail "prepared final commit differs"
  [[ $(git -C "$archive/finalization/staged/zw3rk-final" rev-parse 'HEAD^') == \
    "$(<"$base/cut-sha")" ]] \
    || fail "prepared final parent differs from CUT"
  [[ $(git -C "$archive/finalization/staged/zw3rk-final" rev-parse 'HEAD^{tree}') == \
    "$(<"$base/expected-tree")" ]] \
    || fail "prepared final tree differs from rehearsal"
  git -C "$archive/finalization/staged/zw3rk-final" fsck --full --no-dangling \
    >/dev/null
  [[ -f "$archive/finalization/evidence/source-before-finalization.bundle" \
    && ! -L "$archive/finalization/evidence/source-before-finalization.bundle" ]] \
    || fail "source recovery bundle is absent or a symlink"
  git -C "$base/source/cardano-bean" bundle verify \
    "$archive/finalization/evidence/source-before-finalization.bundle" \
    >/dev/null
}

wait_for_barrier() {
  local ready=$1
  local pid=$2
  for _ in $(seq 1 3000); do
    [[ -f "$ready" ]] && return 0
    kill -0 "$pid" 2>/dev/null || break
    sleep 0.02
  done
  fail "finalizer barrier was not reached: $ready"
}

assert_log_order() {
  local log=$1
  shift
  local previous=0 pattern line
  for pattern in "$@"; do
    line=$(awk -v pattern="$pattern" -v previous="$previous" \
      'NR > previous && index($0, pattern) { print NR; exit }' "$log")
    [[ -n "$line" ]] \
      || fail "fsync audit lacks '$pattern' after line $previous"
    previous=$line
  done
}

[[ -x "$FINALIZER" ]] || fail "missing executable finalizer: $FINALIZER"

RENAME_HELPER_UNDER_TEST="$TMP/rename-no-replace-under-test"
"$CC_TOOL" -std=c11 -O2 -Wall -Wextra -Werror \
  -DRENAME_NO_REPLACE_TESTING \
  "$ROOT/scripts/architecture/rename-no-replace.c" \
  -o "$RENAME_HELPER_UNDER_TEST"

exercise_helper_fifo_replacement() {
  local label=$1 operation=$2 kind=$3 changed_operand=$4
  local base="$TMP/helper-fifo-$label"
  local source_parent="$base/source-parent"
  local destination_parent="$base/destination-parent"
  local source="$source_parent/operand"
  local destination="$destination_parent/operand"
  mkdir -p "$source_parent" "$destination_parent"
  case "$kind" in
    directory)
      mkdir "$source"
      printf 'accepted source directory\n' >"$source/accepted"
      ;;
    file)
      printf 'accepted source file\n' >"$source"
      ;;
    *) fail "unknown helper FIFO fixture kind: $kind" ;;
  esac
  if [[ "$operation" == --exchange-file ]]; then
    printf 'accepted destination file\n' >"$destination"
  fi
  local source_identity destination_identity source_parent_identity
  local destination_parent_identity
  source_identity=$(path_identity "$source")
  source_parent_identity=$(path_identity "$source_parent")
  destination_parent_identity=$(path_identity "$destination_parent")
  if [[ "$operation" == --exchange-file ]]; then
    destination_identity=$(path_identity "$destination")
  fi

  local changed
  if [[ "$changed_operand" == source ]]; then
    changed=$source
    mv "$source" "$source.accepted"
  else
    changed=$destination
    if [[ "$operation" == --exchange-file ]]; then
      mv "$destination" "$destination.accepted"
    fi
  fi
  mkfifo "$changed"

  local before helper_pid prompt rc
  before=$(tree_snapshot "$base")
  if [[ "$operation" == --exchange-file ]]; then
    "$RENAME_HELPER_UNDER_TEST" "$operation" "$source" "$destination" \
      "$source_identity" "$destination_identity" \
      "$source_parent_identity" "$destination_parent_identity" \
      >/dev/null 2>&1 &
  else
    "$RENAME_HELPER_UNDER_TEST" "$operation" "$source" "$destination" \
      "$source_identity" "$source_parent_identity" \
      "$destination_parent_identity" >/dev/null 2>&1 &
  fi
  helper_pid=$!
  prompt=0
  for _ in $(seq 1 200); do
    if ! kill -0 "$helper_pid" 2>/dev/null; then
      prompt=1
      break
    fi
    sleep 0.01
  done
  if [[ "$prompt" == 0 ]]; then
    kill "$helper_pid" 2>/dev/null || true
    wait "$helper_pid" 2>/dev/null || true
    fail "$label FIFO replacement did not return promptly"
  fi
  set +e
  wait "$helper_pid"
  rc=$?
  set -e
  [[ "$rc" != 0 ]] \
    || fail "$label FIFO replacement unexpectedly passed"
  [[ $(tree_snapshot "$base") == "$before" ]] \
    || fail "$label FIFO replacement mutated an accepted or replacement object"
}

exercise_helper_fifo_replacement \
  directory-no-replace-source --no-replace-directory directory source
exercise_helper_fifo_replacement \
  directory-no-replace-destination --no-replace-directory directory destination
exercise_helper_fifo_replacement \
  file-no-replace-source --no-replace-file file source
exercise_helper_fifo_replacement \
  file-no-replace-destination --no-replace-file file destination
exercise_helper_fifo_replacement \
  file-exchange-source --exchange-file file source
exercise_helper_fifo_replacement \
  file-exchange-destination --exchange-file file destination

exercise_helper_parent_swap() {
  local label=$1 operation=$2 kind=$3 swapped_parent=$4
  local base="$TMP/helper-parent-$label"
  local source_parent="$base/source-parent"
  local destination_parent="$base/destination-parent"
  local source="$source_parent/operand"
  local destination="$destination_parent/operand"
  mkdir -p "$source_parent" "$destination_parent"
  case "$kind" in
    directory)
      mkdir "$source"
      printf 'accepted source directory\n' >"$source/accepted"
      ;;
    file)
      printf 'accepted source file\n' >"$source"
      ;;
    *) fail "unknown helper parent fixture kind: $kind" ;;
  esac
  if [[ "$operation" == --exchange-file ]]; then
    printf 'accepted destination file\n' >"$destination"
  fi
  local source_identity destination_identity source_parent_identity
  local destination_parent_identity
  source_identity=$(path_identity "$source")
  source_parent_identity=$(path_identity "$source_parent")
  destination_parent_identity=$(path_identity "$destination_parent")
  if [[ "$operation" == --exchange-file ]]; then
    destination_identity=$(path_identity "$destination")
  fi

  local parent accepted_parent
  if [[ "$swapped_parent" == source ]]; then
    parent=$source_parent
  else
    parent=$destination_parent
  fi
  accepted_parent="$parent.accepted"
  mv "$parent" "$accepted_parent"
  mkdir "$parent"
  if [[ "$kind" == directory && "$swapped_parent" == source ]]; then
    mkdir "$source"
    printf 'replacement source directory\n' >"$source/replacement"
  elif [[ "$swapped_parent" == source ]]; then
    printf 'replacement source file\n' >"$source"
  elif [[ "$operation" == --exchange-file ]]; then
    printf 'replacement destination file\n' >"$destination"
  else
    mkdir "$destination"
    printf 'replacement destination\n' >"$destination/replacement"
  fi

  local before rc
  before=$(tree_snapshot "$base")
  set +e
  if [[ "$operation" == --exchange-file ]]; then
    "$RENAME_HELPER_UNDER_TEST" "$operation" "$source" "$destination" \
      "$source_identity" "$destination_identity" \
      "$source_parent_identity" "$destination_parent_identity" \
      >/dev/null 2>&1
  else
    "$RENAME_HELPER_UNDER_TEST" "$operation" "$source" "$destination" \
      "$source_identity" "$source_parent_identity" \
      "$destination_parent_identity" >/dev/null 2>&1
  fi
  rc=$?
  set -e
  [[ "$rc" == 4 ]] \
    || fail "$label parent replacement returned $rc instead of identity failure 4"
  [[ $(tree_snapshot "$base") == "$before" ]] \
    || fail "$label parent replacement mutated an accepted or replacement object"
}

exercise_helper_parent_swap \
  directory-no-replace-source --no-replace-directory directory source
exercise_helper_parent_swap \
  directory-no-replace-destination --no-replace-directory directory destination
exercise_helper_parent_swap \
  file-no-replace-source --no-replace-file file source
exercise_helper_parent_swap \
  file-no-replace-destination --no-replace-file file destination
exercise_helper_parent_swap \
  file-exchange-source --exchange-file file source
exercise_helper_parent_swap \
  file-exchange-destination --exchange-file file destination

exchange_restore="$TMP/helper-exchange-restore"
mkdir -p "$exchange_restore/source-parent" "$exchange_restore/destination-parent"
exchange_source="$exchange_restore/source-parent/state-temporary"
exchange_destination="$exchange_restore/destination-parent/state.properties"
printf 'accepted new state\n' >"$exchange_source"
printf 'accepted old state\n' >"$exchange_destination"
exchange_source_identity=$(path_identity "$exchange_source")
exchange_destination_identity=$(path_identity "$exchange_destination")
exchange_source_parent_identity=$(path_identity "$exchange_restore/source-parent")
exchange_destination_parent_identity=$(path_identity \
  "$exchange_restore/destination-parent")
exchange_ready="$exchange_restore/after-exchange.ready"
exchange_release="$exchange_restore/after-exchange.release"
BEAN_RENAME_TEST_AFTER_EXCHANGE_READY="$exchange_ready" \
BEAN_RENAME_TEST_AFTER_EXCHANGE_RELEASE="$exchange_release" \
  "$RENAME_HELPER_UNDER_TEST" --exchange-file \
    "$exchange_source" "$exchange_destination" \
    "$exchange_source_identity" "$exchange_destination_identity" \
    "$exchange_source_parent_identity" "$exchange_destination_parent_identity" \
    >/dev/null 2>&1 &
exchange_pid=$!
wait_for_barrier "$exchange_ready" "$exchange_pid"
mv "$exchange_source" "$exchange_source.accepted-old-state"
printf 'preserve unexpected exchange replacement\n' >"$exchange_source"
exchange_replacement_before=$(tree_snapshot "$exchange_source")
printf 'release\n' >"$exchange_release"
set +e
wait "$exchange_pid"
exchange_rc=$?
set -e
[[ "$exchange_rc" == 4 ]] \
  || fail "post-exchange replacement returned $exchange_rc instead of identity failure 4"
[[ $(tree_snapshot "$exchange_source") == "$exchange_replacement_before" \
  && $(<"$exchange_source.accepted-old-state") == "accepted old state" \
  && $(<"$exchange_destination") == "accepted new state" ]] \
  || fail "exchange failure restoration moved an unexpected replacement"

LINUX_CC=${BEAN_ZW3RK_FINALIZER_LINUX_CC:-}
if [[ -z "$LINUX_CC" && $(uname -s) == Linux ]]; then
  LINUX_CC=$(command -v cc)
elif [[ -z "$LINUX_CC" && -d /nix/store ]]; then
  for candidate in \
    /nix/store/*-x86_64-unknown-linux-musl-gcc-wrapper-*/bin/x86_64-unknown-linux-musl-gcc; do
    [[ -x "$candidate" ]] || continue
    interpreter=$(sed -n '1s/^#![[:space:]]*//p' "$candidate")
    interpreter=${interpreter%% *}
    if [[ -x "$interpreter" && $(file "$interpreter") == *"Mach-O"* ]]; then
      LINUX_CC=$candidate
      break
    fi
  done
fi
if [[ -n "$LINUX_CC" ]]; then
  "$LINUX_CC" -std=c11 -O2 -Wall -Wextra -Werror -static \
    "$ROOT/scripts/architecture/rename-no-replace.c" \
    -o "$TMP/rename-no-replace-linux"
  [[ $(file "$TMP/rename-no-replace-linux") == *"ELF"* ]] \
    || fail "strict Linux helper fixture did not produce an ELF binary"
fi

startup_hook="$TMP/startup-hook.sh"
startup_marker="$TMP/startup-hook-ran"
printf ': >%q\n' "$startup_marker" >"$startup_hook"
if env BASH_ENV="$startup_hook" "$FINALIZER" >/dev/null 2>&1; then
  fail "argument-free finalizer invocation unexpectedly passed"
fi
[[ ! -e "$startup_marker" ]] \
  || fail "BASH_ENV executed before the finalizer hardened its environment"
expect_failure "non-privileged bash finalizer invocation" \
  "must be executed directly" \
  /bin/bash "$FINALIZER"

exercise_named_ledger_replacement() {
  local label=$1
  local command=$2
  local barrier=$3
  local pattern=$4
  local base
  base=$(new_fixture "$label")
  if [[ "$command" == publish ]]; then
    run_finalizer prepare "$base" >/dev/null
  fi
  local ready="$base/$label.ready"
  local release="$base/$label.release"
  local failpoint=${barrier/before-/after-}
  local protected="$base/protected/profile/profile.jfr"
  local protected_before
  protected_before=$(sha256_file "$protected")
  set_finalizer_args "$base"
  BEAN_ZW3RK_FINALIZER_TEST_BARRIER="$barrier" \
  BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
  BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$release" \
  BEAN_ZW3RK_FINALIZER_TEST_FAILPOINT="$failpoint" \
    "$FINALIZER" "$command" "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
  local finalizer_pid=$!
  wait_for_barrier "$ready" "$finalizer_pid"
  local temporary
  temporary=$(find "$base/private-finalizer-temporaries" \
    -mindepth 1 -maxdepth 1 -type f -name "$pattern" -print -quit)
  if [[ -n "$temporary" ]]; then
    mv "$temporary" "$temporary.accepted"
    ln "$protected" "$temporary"
  fi
  printf 'release\n' >"$release"
  wait "$finalizer_pid" 2>/dev/null || true
  [[ $(sha256_file "$protected") == "$protected_before" ]] \
    || fail "$label changed an unexpected protected object"
}

exercise_named_ledger_replacement \
  owner-tree-ledger-replacement prepare before-owner-tree-ledger-write \
  'bean-final-tree.*'
exercise_named_ledger_replacement \
  final-ref-ledger-replacement publish before-final-ref-ledger-write \
  'bean-final-refs.*'
exercise_named_ledger_replacement \
  original-ref-ledger-replacement publish before-original-ref-ledger-write \
  'bean-original-refs.*'
exercise_named_ledger_replacement \
  original-hook-ledger-replacement publish before-original-hook-ledger-write \
  'bean-original-hooks.*'

state_content_change=$(new_fixture state-content-change)
run_finalizer prepare "$state_content_change" >/dev/null
state_content_ready="$state_content_change/state-content.ready"
state_content_release="$state_content_change/state-content.release"
set_finalizer_args "$state_content_change"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=before-state-publish \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$state_content_ready" \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$state_content_release" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
state_content_pid=$!
wait_for_barrier "$state_content_ready" "$state_content_pid"
state_content_temporary=$(find \
  "$state_content_change/coordinator/transaction/finalization" \
  -mindepth 1 -maxdepth 1 -type f -name '.state.properties.tmp.*' \
  -print -quit)
[[ -n "$state_content_temporary" ]] \
  || fail "state content fixture lacks its temporary"
state_content_identity=$(path_identity "$state_content_temporary")
printf 'preserve changed state content\n' >"$state_content_temporary"
[[ $(path_identity "$state_content_temporary") == "$state_content_identity" ]] \
  || fail "state content fixture replaced its temporary"
printf 'release\n' >"$state_content_release"
if wait "$state_content_pid"; then
  fail "same-inode state content change unexpectedly passed"
fi
assert_prepared "$state_content_change"
[[ -f "$state_content_temporary" \
  && $(path_identity "$state_content_temporary") == "$state_content_identity" \
  && $(<"$state_content_temporary") == "preserve changed state content" ]] \
  || fail "changed state content was not retained after conditional restoration"

positive=$(new_fixture positive)
www_before=$(git -C "$positive/protected/www" rev-parse HEAD)
profile_before=$(sha256_file "$positive/protected/profile/profile.jfr")
source_inode_before=$(path_identity "$positive/source/cardano-bean")
source_config_before=$(sha256_file "$positive/source/cardano-bean/.git/config")
pre_commit_before=$(sha256_file \
  "$positive/source/cardano-bean/.git/hooks/pre-commit")

parent_path_shadow=$(new_fixture parent-path-shadow)
mkdir "$parent_path_shadow/tool-shadow"
parent_perl_marker="$parent_path_shadow/parent-perl-shadow-ran"
{
  printf '%s\n' '#!/bin/sh'
  printf ': >%q\n' "$parent_perl_marker"
  printf '%s\n' 'exec /usr/bin/perl "$@"'
} >"$parent_path_shadow/tool-shadow/perl"
chmod 0555 "$parent_path_shadow/tool-shadow" \
  "$parent_path_shadow/tool-shadow/perl"
set_finalizer_args "$parent_path_shadow"
env PATH="$parent_path_shadow/tool-shadow:$PATH" \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" >/dev/null
[[ ! -e "$parent_perl_marker" ]] \
  || fail "caller-owned mode-0555 PATH executed a parent-process tool"
assert_prepared "$parent_path_shadow"

run_finalizer prepare "$positive" >/dev/null
assert_prepared "$positive"
run_finalizer publish "$positive" >/dev/null
[[ $(git -C "$positive/source/cardano-bean" rev-parse HEAD) == \
  "$(<"$positive/expected-commit")" ]] \
  || fail "published source does not have the expected final commit"
[[ $(git -C "$positive/backup/cardano-bean-original" rev-parse HEAD) == \
  "$(<"$positive/cut-sha")" ]] \
  || fail "retained original backup does not have CUT HEAD"
[[ $(path_identity "$positive/backup/cardano-bean-original") == \
  "$source_inode_before" ]] \
  || fail "retained original backup does not preserve the source root inode"
[[ $(sha256_file "$positive/backup/cardano-bean-original/.git/config") == \
  "$source_config_before" ]] \
  || fail "retained original backup does not preserve source config"
[[ $(sha256_file \
  "$positive/backup/cardano-bean-original/.git/hooks/pre-commit") == \
  "$pre_commit_before" ]] \
  || fail "retained original backup does not preserve source hooks"
[[ $(git -C "$positive/source/cardano-bean" symbolic-ref HEAD) == \
  refs/heads/master ]] \
  || fail "published source HEAD is not symbolic master"
[[ $(git -C "$positive/source/cardano-bean" remote) == origin \
  && $(git -C "$positive/source/cardano-bean" remote get-url origin) == \
    https://example.invalid/zw3rk/cardano-bean.git \
  && $(git -C "$positive/source/cardano-bean" config branch.master.remote) == \
    origin \
  && $(git -C "$positive/source/cardano-bean" config branch.master.merge) == \
    refs/heads/master ]] \
  || fail "published source did not preserve audited origin/master semantics"
[[ $(awk -F= '$1 == "state" { print $2 }' \
  "$positive/coordinator/transaction/finalization/state.properties") == \
  ZW3RK_SOURCE_FINALIZED ]] \
  || fail "successful publish did not record ZW3RK_SOURCE_FINALIZED"
[[ $(git -C "$positive/protected/www" rev-parse HEAD) == "$www_before" ]] \
  || fail "protected www changed"
[[ $(sha256_file "$positive/protected/profile/profile.jfr") == "$profile_before" ]] \
  || fail "protected profile changed"

fsync_order=$(new_fixture fsync-order)
run_finalizer prepare "$fsync_order" >/dev/null
fsync_log="$fsync_order/fsync-order.log"
BEAN_ZW3RK_FINALIZER_TEST_FSYNC_LOG="$fsync_log" \
  run_finalizer publish "$fsync_order" >/dev/null
assert_log_order "$fsync_log" \
  state:SOURCE_MOVE_PENDING \
  fsync-file:state.properties \
  fsync-dir:finalization \
  rename:source-to-backup \
  fsync-dir:source-parent \
  fsync-dir:backup-parent \
  state:SOURCE_BACKED_UP \
  state:FINAL_MOVE_PENDING \
  fsync-file:state.properties \
  rename:stage-to-source \
  fsync-dir:stage-parent \
  fsync-dir:source-parent \
  state:FINAL_PUBLISHED_UNVERIFIED \
  state:ZW3RK_SOURCE_FINALIZED

distinct_cut_timezone=$(
  FIXTURE_SOURCE_AUTHOR_DATE=2026-07-27T01:02:03+05:30 \
  FIXTURE_SOURCE_COMMITTER_DATE=2026-07-27T04:05:06-03:30 \
    new_fixture distinct-cut-timezone
)
run_finalizer prepare "$distinct_cut_timezone" >/dev/null
assert_prepared "$distinct_cut_timezone"

wrong_tree=$(new_fixture wrong-tree)
write_authority "$wrong_tree" dddddddddddddddddddddddddddddddddddddddd \
  "$(<"$wrong_tree/expected-commit")"
expect_failure "wrong expected tree" "rehearsal tree differs from authority" \
  run_finalizer prepare "$wrong_tree"

wrong_commit=$(new_fixture wrong-commit)
write_authority "$wrong_commit" "$(<"$wrong_commit/expected-tree")" \
  eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee
expect_failure "wrong expected commit" "derived final commit differs from authority" \
  run_finalizer prepare "$wrong_commit"

smuggled_authority=$(new_fixture smuggled-authority)
printf 'unexpected=smuggled\n' \
  >>"$smuggled_authority/zw3rk-source-finalization-authority.properties"
expect_failure "authority schema smuggling" "authority must use the exact v1 schema" \
  run_finalizer prepare "$smuggled_authority"

permissive_authority=$(new_fixture permissive-authority)
chmod 0644 "$permissive_authority/zw3rk-source-finalization-authority.properties"
expect_failure "permissive authority" "authority must be caller-owned mode 0600" \
  run_finalizer prepare "$permissive_authority"

symlink_authority=$(new_fixture symlink-authority)
mv "$symlink_authority/zw3rk-source-finalization-authority.properties" \
  "$symlink_authority/zw3rk-source-finalization-authority.real"
ln -s zw3rk-source-finalization-authority.real \
  "$symlink_authority/zw3rk-source-finalization-authority.properties"
expect_failure "symlink authority" "contains a symlink or special traversal" \
  run_finalizer prepare "$symlink_authority"

hardlink_authority=$(new_fixture hardlink-authority)
ln "$hardlink_authority/zw3rk-source-finalization-authority.properties" \
  "$hardlink_authority/zw3rk-source-finalization-authority.hardlink"
expect_failure "hardlinked authority" "authority must have exactly one link" \
  run_finalizer prepare "$hardlink_authority"

unaccepted=$(new_fixture unaccepted)
sed -i.bak 's/status=ACCEPTED/status=REJECTED/' \
  "$unaccepted/coordinator/transaction/evidence/downstream-validation.properties"
rm "$unaccepted/coordinator/transaction/evidence/downstream-validation.properties.bak"
{
  printf 'downstream_validation_sha256=%s\n' \
    "$(sha256_file \
      "$unaccepted/coordinator/transaction/evidence/downstream-validation.properties")"
} >"$unaccepted/coordinator/transaction/evidence/downstream-validation.sha256"
expect_failure "unaccepted downstream" "downstream validation is not ACCEPTED" \
  run_finalizer prepare "$unaccepted"

dirty=$(new_fixture dirty)
printf 'dirty\n' >>"$dirty/source/cardano-bean/node.txt"
expect_failure "dirty source" "source repository is not clean and sterile" \
  run_finalizer prepare "$dirty"

extra_ref=$(new_fixture extra-ref)
git -C "$extra_ref/source/cardano-bean" branch unabsorbed
expect_failure "extra branch" "source has a non-master local branch" \
  run_finalizer prepare "$extra_ref"

grafted=$(new_fixture grafted)
printf '%s\n' "$(<"$grafted/cut-sha")" \
  >"$grafted/source/cardano-bean/.git/info/grafts"
expect_failure "legacy grafts" "source uses Git grafts" \
  run_finalizer prepare "$grafted"

promisor=$(new_fixture promisor)
mkdir -p "$promisor/source/cardano-bean/.git/objects/pack"
printf 'promisor\n' \
  >"$promisor/source/cardano-bean/.git/objects/pack/fixture.promisor"
expect_failure "promisor objects" "source uses promisor objects" \
  run_finalizer prepare "$promisor"

unsafe_config=$(new_fixture unsafe-config)
git -C "$unsafe_config/source/cardano-bean" config alias.surprise status
expect_failure "unsafe config" "source local config contains an unsafe key" \
  run_finalizer prepare "$unsafe_config"

duplicate_origin=$(new_fixture duplicate-origin)
git -C "$duplicate_origin/source/cardano-bean" config --add \
  remote.origin.url https://example.invalid/unsafe-duplicate.git
expect_failure "duplicate origin URL" "source origin URL must occur exactly once" \
  run_finalizer prepare "$duplicate_origin"

unsafe_origin_head=$(new_fixture unsafe-origin-head)
git -C "$unsafe_origin_head/source/cardano-bean" symbolic-ref \
  refs/remotes/origin/HEAD refs/remotes/origin/not-master
expect_failure "unsafe origin HEAD" \
  "source origin HEAD must target refs/remotes/origin/master" \
  run_finalizer prepare "$unsafe_origin_head"

packed_direct_origin_head=$(new_fixture packed-direct-origin-head)
git -C "$packed_direct_origin_head/source/cardano-bean" update-ref \
  refs/remotes/origin/HEAD "$(<"$packed_direct_origin_head/cut-sha")"
git -C "$packed_direct_origin_head/source/cardano-bean" pack-refs --all
[[ ! -e "$packed_direct_origin_head/source/cardano-bean/.git/refs/remotes/origin/HEAD" ]] \
  || fail "packed direct origin HEAD fixture retained a loose ref"
expect_failure "packed direct origin HEAD" \
  "source origin HEAD must not have a packed direct row" \
  run_finalizer prepare "$packed_direct_origin_head"

hidden_packed_origin_head=$(new_fixture hidden-packed-origin-head)
git -C "$hidden_packed_origin_head/source/cardano-bean" update-ref \
  refs/remotes/origin/master "$(<"$hidden_packed_origin_head/cut-sha")"
git -C "$hidden_packed_origin_head/source/cardano-bean" update-ref \
  refs/remotes/origin/HEAD "$(<"$hidden_packed_origin_head/cut-sha")"
git -C "$hidden_packed_origin_head/source/cardano-bean" pack-refs --all
git -C "$hidden_packed_origin_head/source/cardano-bean" symbolic-ref \
  refs/remotes/origin/HEAD refs/remotes/origin/master
[[ -n $(awk '$2 == "refs/remotes/origin/HEAD" { print }' \
  "$hidden_packed_origin_head/source/cardano-bean/.git/packed-refs") ]] \
  || fail "hidden packed origin HEAD fixture lacks its direct packed row"
expect_failure "hidden packed direct origin HEAD" \
  "source origin HEAD must not have a packed direct row" \
  run_finalizer prepare "$hidden_packed_origin_head"

active_hook=$(new_fixture active-hook)
printf '#!/usr/bin/env bash\nprintf unsafe\n' \
  >"$active_hook/source/cardano-bean/.git/hooks/pre-commit"
chmod +x "$active_hook/source/cardano-bean/.git/hooks/pre-commit"
expect_failure "active hook" "source active hook differs from its tracked CUT hook" \
  run_finalizer prepare "$active_hook"

linked=$(new_fixture linked-worktree)
git -C "$linked/source/cardano-bean" worktree add -q -b linked \
  "$linked/linked-worktree"
expect_failure "linked worktree" "source has linked Git worktrees" \
  run_finalizer prepare "$linked"

detached=$(new_fixture detached)
git -C "$detached/source/cardano-bean" checkout -q --detach
expect_failure "detached source" "source HEAD must be symbolic master" \
  run_finalizer prepare "$detached"

operation=$(new_fixture operation-state)
printf '%s\n' "$(<"$operation/cut-sha")" \
  >"$operation/source/cardano-bean/.git/MERGE_HEAD"
expect_failure "Git operation state" "source has an active Git operation or lock" \
  run_finalizer prepare "$operation"

stash_ref=$(new_fixture stash-ref)
printf 'stash fixture\n' >"$stash_ref/source/cardano-bean/stash.txt"
git -C "$stash_ref/source/cardano-bean" add stash.txt
git -C "$stash_ref/source/cardano-bean" stash push -q
expect_failure "stash ref" "source contains a forbidden ref" \
  run_finalizer prepare "$stash_ref"

git_config_environment=$(new_fixture git-config-environment)
set_finalizer_args "$git_config_environment"
GIT_CONFIG_COUNT=1 \
GIT_CONFIG_KEY_0=core.bare \
GIT_CONFIG_VALUE_0=true \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" >/dev/null
assert_prepared "$git_config_environment"

makeflags_environment=$(new_fixture makeflags-environment)
set_finalizer_args "$makeflags_environment"
recipe_marker="$makeflags_environment/cold-check-recipe-ran"
MAKEFLAGS=-n \
BEAN_ZW3RK_FINALIZER_TEST_RECIPE_MARKER="$recipe_marker" \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" >/dev/null
[[ -f "$recipe_marker" && ! -L "$recipe_marker" ]] \
  || fail "MAKEFLAGS=-n bypassed the cold-check recipes"
assert_prepared "$makeflags_environment"

gradle_environment=$(new_fixture gradle-environment)
set_finalizer_args "$gradle_environment"
# shellcheck disable=SC2097,SC2098
BEAN_ZW3RK_FINALIZER_TEST_EXPECT_CLEAN_COLD_ENV=1 \
BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_GRADLE="$GRADLE_TOOL" \
BEAN_ZW3RK_FINALIZER_TEST_EXPECTED_JAVA_HOME="$JAVA_HOME" \
GRADLE=/usr/bin/false \
JAVA_HOME="$gradle_environment/attacker-jdk" \
JAVA_TOOL_OPTIONS=-Dattacker.java_tool_options=true \
JDK_JAVA_OPTIONS=-Dattacker.jdk_java_options=true \
_JAVA_OPTIONS=-Dattacker._java_options=true \
JAVA_OPTS=-Dattacker.java_opts=true \
GRADLE_OPTS=-Dattacker.gradle_opts=true \
NIX_CONFIG='accept-flake-config = true' \
NIX_PATH="$gradle_environment/attacker-nix-path" \
ORG_GRADLE_PROJECT_attacker=true \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" >/dev/null
assert_prepared "$gradle_environment"

child_bash_shadow=$(new_fixture child-bash-shadow)
mkdir "$child_bash_shadow/tool-shadow"
child_bash_marker="$child_bash_shadow/child-bash-shadow-ran"
child_bash_hook="$child_bash_shadow/child-bash-hook.sh"
printf ': >%q\n' "$child_bash_marker" >"$child_bash_hook"
{
  printf '%s\n' '#!/bin/bash' 'set -euo pipefail'
  printf ': >%q\n' "$child_bash_marker"
  printf '%s\n' 'exec /bin/bash "$@"'
} >"$child_bash_shadow/tool-shadow/bash"
chmod 0555 "$child_bash_shadow/tool-shadow" \
  "$child_bash_shadow/tool-shadow/bash"
set_finalizer_args "$child_bash_shadow"
env PATH="$child_bash_shadow/tool-shadow:$PATH" \
  SHELL="$child_bash_shadow/tool-shadow/bash" \
  BASH_ENV="$child_bash_hook" \
  BEAN_ZW3RK_FINALIZER_TEST_EXPECT_CLEAN_COLD_ENV=1 \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" >/dev/null
[[ ! -e "$child_bash_marker" ]] \
  || fail "caller-owned child bash or startup hook entered the cold-check"
assert_prepared "$child_bash_shadow"

make_44=
for candidate in /nix/store/*-gnumake-4.4.1/bin/make; do
  if [[ -x "$candidate" && ! -w "$candidate" ]] \
    && "$candidate" --version >/dev/null 2>&1; then
    make_44=$candidate
    break
  fi
done
if [[ -n "$make_44" ]]; then
  saved_make_tool=$MAKE_TOOL
  saved_make_tool_mode=$MAKE_TOOL_MODE
  saved_make_tool_identity=$MAKE_TOOL_IDENTITY
  saved_make_tool_sha256=$MAKE_TOOL_SHA256
  saved_make_tool_version=$MAKE_TOOL_VERSION
  MAKE_TOOL=$(physical_tool "$make_44")
  MAKE_TOOL_MODE=$(file_mode "$MAKE_TOOL")
  MAKE_TOOL_IDENTITY=$(path_identity "$MAKE_TOOL")
  MAKE_TOOL_SHA256=$(sha256_file "$MAKE_TOOL")
  MAKE_TOOL_VERSION=$(tool_version "$MAKE_TOOL")
  shellflags_environment=$(new_fixture shellflags-environment)
  set_finalizer_args "$shellflags_environment"
  shellflags_marker="$shellflags_environment/cold-check-recipe-ran"
  env PATH="$(dirname "$MAKE_TOOL"):$PATH" \
    '.SHELLFLAGS=-c true' \
    BEAN_ZW3RK_FINALIZER_TEST_RECIPE_MARKER="$shellflags_marker" \
    "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" >/dev/null
  [[ -f "$shellflags_marker" && ! -L "$shellflags_marker" ]] \
    || fail ".SHELLFLAGS bypassed the GNU make 4.4 cold-check recipes"
  assert_prepared "$shellflags_environment"
  MAKE_TOOL=$saved_make_tool
  MAKE_TOOL_MODE=$saved_make_tool_mode
  MAKE_TOOL_IDENTITY=$saved_make_tool_identity
  MAKE_TOOL_SHA256=$saved_make_tool_sha256
  MAKE_TOOL_VERSION=$saved_make_tool_version
fi

real_git=$(command -v git)
real_make=$(command -v make)
real_cc=$(command -v cc)

shadow_git=$(new_fixture shadow-git)
mkdir "$shadow_git/tool-shadow"
{
  printf '%s\n' '#!/bin/bash' 'set -euo pipefail'
  printf 'exec %q "$@"\n' "$real_git"
} >"$shadow_git/tool-shadow/git"
chmod 0755 "$shadow_git/tool-shadow/git"
set_finalizer_args "$shadow_git"
expect_failure "PATH-shadow git" "ambient git resolution differs from authority" \
  env PATH="$shadow_git/tool-shadow:$PATH" \
    "$FINALIZER" prepare "${FINALIZER_ARGS[@]}"

shadow_make=$(new_fixture shadow-make)
mkdir "$shadow_make/tool-shadow"
# shellcheck disable=SC2016
{
  printf '%s\n' '#!/bin/bash' 'set -euo pipefail'
  printf '%s\n' 'if [[ "${1-}" == --version ]]; then'
  printf '  exec %q --version\n' "$real_make"
  printf '%s\n' 'fi' 'exit 0'
} >"$shadow_make/tool-shadow/make"
chmod 0755 "$shadow_make/tool-shadow/make"
set_finalizer_args "$shadow_make"
expect_failure "PATH-shadow make bypass" \
  "ambient make resolution differs from authority" \
  env PATH="$shadow_make/tool-shadow:$PATH" \
    "$FINALIZER" prepare "${FINALIZER_ARGS[@]}"

shadow_cc=$(new_fixture shadow-cc)
mkdir "$shadow_cc/tool-shadow"
# shellcheck disable=SC2016
{
  printf '%s\n' '#!/bin/bash' 'set -euo pipefail'
  printf '%s\n' 'if [[ "${1-}" == --version ]]; then'
  printf '  exec %q --version\n' "$real_cc"
  printf '%s\n' 'fi' 'output='
  printf '%s\n' \
    'while (($#)); do' \
    '  if [[ "$1" == -o ]]; then shift; output=$1; break; fi' \
    '  shift' \
    'done' \
    '[[ -n "$output" ]]'
  printf '%s\n' \
    '#!/bin/bash' \
    'if (($# == 0)); then exit 2; fi' \
    'exec /bin/mv "$1" "$2"' \
    >"$shadow_cc/malicious-helper"
  printf '/bin/cp %q "$output"\n' "$shadow_cc/malicious-helper"
  printf '%s\n' '/bin/chmod 0500 "$output"'
} >"$shadow_cc/tool-shadow/cc"
chmod 0755 "$shadow_cc/tool-shadow/cc"
set_finalizer_args "$shadow_cc"
expect_failure "PATH-shadow cc malicious helper" \
  "ambient cc resolution differs from authority" \
  env PATH="$shadow_cc/tool-shadow:$PATH" \
    "$FINALIZER" prepare "${FINALIZER_ARGS[@]}"

tool_sha_binding=$(new_fixture tool-sha-binding)
bogus_tool_sha=dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd
sed -i.bak "s/^git_tool_sha256=.*/git_tool_sha256=$bogus_tool_sha/" \
  "$tool_sha_binding/zw3rk-source-finalization-authority.properties"
set_finalizer_args "$tool_sha_binding"
expect_failure "authority-bound git bytes" "git tool bytes differ from authority" \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" \
    --git-tool-sha256 "$bogus_tool_sha"

gradle_sha_binding=$(new_fixture gradle-sha-binding)
sed -i.bak "s/^gradle_tool_sha256=.*/gradle_tool_sha256=$bogus_tool_sha/" \
  "$gradle_sha_binding/zw3rk-source-finalization-authority.properties"
set_finalizer_args "$gradle_sha_binding"
expect_failure "authority-bound Gradle bytes" \
  "gradle tool bytes differ from authority" \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" \
    --gradle-tool-sha256 "$bogus_tool_sha"

java_home_binding=$(new_fixture java-home-binding)
bogus_java_home_identity=999999:999999
sed -i.bak \
  "s/^java_home_identity=.*/java_home_identity=$bogus_java_home_identity/" \
  "$java_home_binding/zw3rk-source-finalization-authority.properties"
set_finalizer_args "$java_home_binding"
expect_failure "authority-bound Java home identity" \
  "Java home identity differs from authority" \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" \
    --java-home-identity "$bogus_java_home_identity"

caller_owned_gradle=$(new_fixture caller-owned-gradle)
mkdir "$caller_owned_gradle/authority-tools"
cp /usr/bin/true "$caller_owned_gradle/authority-tools/gradle"
chmod 0555 "$caller_owned_gradle/authority-tools" \
  "$caller_owned_gradle/authority-tools/gradle"
caller_gradle="$caller_owned_gradle/authority-tools/gradle"
caller_gradle_mode=$(file_mode "$caller_gradle")
caller_gradle_identity=$(path_identity "$caller_gradle")
caller_gradle_sha=$(sha256_file "$caller_gradle")
sed -i.bak \
  -e "s|^gradle_tool_path=.*|gradle_tool_path=$caller_gradle|" \
  -e "s/^gradle_tool_mode=.*/gradle_tool_mode=$caller_gradle_mode/" \
  -e "s/^gradle_tool_identity=.*/gradle_tool_identity=$caller_gradle_identity/" \
  -e "s/^gradle_tool_sha256=.*/gradle_tool_sha256=$caller_gradle_sha/" \
  "$caller_owned_gradle/zw3rk-source-finalization-authority.properties"
set_finalizer_args "$caller_owned_gradle"
expect_failure "caller-owned apparently immutable Gradle" \
  "gradle tool path is writable or replaceable by the caller" \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" \
    --gradle-tool "$caller_gradle" \
    --gradle-tool-mode "$caller_gradle_mode" \
    --gradle-tool-identity "$caller_gradle_identity" \
    --gradle-tool-sha256 "$caller_gradle_sha"

mutable_gradle_runtime=$(new_fixture mutable-gradle-runtime-descendant)
mutable_gradle_root="$mutable_gradle_runtime/gradle-runtime"
mkdir -p "$mutable_gradle_root/lib"
printf 'caller-mutable nested Gradle dependency\n' \
  >"$mutable_gradle_root/lib/runtime.jar"
chmod 0555 "$mutable_gradle_root"
mutable_gradle_root_identity=$(path_identity "$mutable_gradle_root")
mutable_gradle_root_fingerprint=$(runtime_closure_fingerprint \
  "$mutable_gradle_root")
sed -i.bak \
  -e "s|^gradle_runtime_root=.*|gradle_runtime_root=$mutable_gradle_root|" \
  -e "s/^gradle_runtime_identity=.*/gradle_runtime_identity=$mutable_gradle_root_identity/" \
  -e "s/^gradle_runtime_fingerprint=.*/gradle_runtime_fingerprint=$mutable_gradle_root_fingerprint/" \
  "$mutable_gradle_runtime/zw3rk-source-finalization-authority.properties"
set_finalizer_args "$mutable_gradle_runtime"
expect_failure "Gradle launcher outside mutable alternate runtime" \
  "Gradle tool must be contained by its runtime closure" \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" \
    --gradle-runtime-root "$mutable_gradle_root" \
    --gradle-runtime-identity "$mutable_gradle_root_identity" \
    --gradle-runtime-fingerprint "$mutable_gradle_root_fingerprint"

bogus_runtime_fingerprint=$(printf '0%.0s' {1..64})
gradle_closure_binding=$(new_fixture gradle-closure-binding)
sed -i.bak \
  "s/^gradle_runtime_fingerprint=.*/gradle_runtime_fingerprint=$bogus_runtime_fingerprint/" \
  "$gradle_closure_binding/zw3rk-source-finalization-authority.properties"
set_finalizer_args "$gradle_closure_binding"
expect_failure "authority-bound complete Gradle runtime closure" \
  "Gradle runtime closure fingerprint differs from authority" \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" \
    --gradle-runtime-fingerprint "$bogus_runtime_fingerprint"

java_closure_binding=$(new_fixture java-closure-binding)
sed -i.bak \
  "s/^java_home_fingerprint=.*/java_home_fingerprint=$bogus_runtime_fingerprint/" \
  "$java_closure_binding/zw3rk-source-finalization-authority.properties"
set_finalizer_args "$java_closure_binding"
expect_failure "authority-bound complete JDK runtime closure" \
  "Java runtime closure fingerprint differs from authority" \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" \
    --java-home-fingerprint "$bogus_runtime_fingerprint"

unrelated_gradle_runtime=$(new_fixture unrelated-gradle-runtime)
unrelated_gradle_root=$JAVA_TOOL
unrelated_gradle_identity=$(path_identity "$unrelated_gradle_root")
unrelated_gradle_fingerprint=$(runtime_closure_fingerprint \
  "$unrelated_gradle_root")
sed -i.bak \
  -e "s|^gradle_runtime_root=.*|gradle_runtime_root=$unrelated_gradle_root|" \
  -e "s/^gradle_runtime_identity=.*/gradle_runtime_identity=$unrelated_gradle_identity/" \
  -e "s/^gradle_runtime_fingerprint=.*/gradle_runtime_fingerprint=$unrelated_gradle_fingerprint/" \
  "$unrelated_gradle_runtime/zw3rk-source-finalization-authority.properties"
set_finalizer_args "$unrelated_gradle_runtime"
expect_failure "Gradle launcher outside bound runtime closure" \
  "Gradle tool must be contained by its runtime closure" \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" \
    --gradle-runtime-root "$unrelated_gradle_root" \
    --gradle-runtime-identity "$unrelated_gradle_identity" \
    --gradle-runtime-fingerprint "$unrelated_gradle_fingerprint"

shadow_publish=$(new_fixture shadow-publish)
run_finalizer prepare "$shadow_publish" >/dev/null
set_finalizer_args "$shadow_publish"
expect_failure "PATH-shadow git before publish" \
  "ambient git resolution differs from authority" \
  env PATH="$shadow_git/tool-shadow:$PATH" \
    "$FINALIZER" publish "${FINALIZER_ARGS[@]}"
[[ -d "$shadow_publish/source/cardano-bean/.git" \
  && ! -e "$shadow_publish/backup/cardano-bean-original" ]] \
  || fail "PATH-shadow publish rejection mutated the prepared layout"

shadow_recover=$(new_fixture shadow-recover)
run_finalizer prepare "$shadow_recover" >/dev/null
set_finalizer_args "$shadow_recover"
expect_failure "PATH-shadow make before recovery" \
  "ambient make resolution differs from authority" \
  env PATH="$shadow_make/tool-shadow:$PATH" \
    "$FINALIZER" recover "${FINALIZER_ARGS[@]}" --action complete
[[ -d "$shadow_recover/source/cardano-bean/.git" \
  && ! -e "$shadow_recover/backup/cardano-bean-original" ]] \
  || fail "PATH-shadow recovery rejection mutated the prepared layout"

authority_swap=$(new_fixture authority-swap)
run_finalizer prepare "$authority_swap" >/dev/null
mv "$authority_swap/zw3rk-source-finalization-authority.properties" \
  "$authority_swap/zw3rk-source-finalization-authority.accepted"
cp "$authority_swap/zw3rk-source-finalization-authority.accepted" \
  "$authority_swap/zw3rk-source-finalization-authority.properties"
chmod 0600 "$authority_swap/zw3rk-source-finalization-authority.properties"
expect_failure "authority identity swap" "authority identity changed after prepare" \
  run_finalizer publish "$authority_swap"

authority_mutation=$(new_fixture authority-mutation)
run_finalizer prepare "$authority_mutation" >/dev/null
printf '\n' >>"$authority_mutation/zw3rk-source-finalization-authority.properties"
expect_failure "authority in-place mutation" "authority must use the exact v1 schema" \
  run_finalizer publish "$authority_mutation"

rehearsal_mutation=$(new_fixture rehearsal-mutation)
run_finalizer prepare "$rehearsal_mutation" >/dev/null
printf 'mutated rehearsal\n' \
  >>"$rehearsal_mutation/zw3rk-prune-rehearsal/node.txt"
expect_failure "rehearsal mutation" "zw3rk rehearsal repository is not clean" \
  run_finalizer publish "$rehearsal_mutation"

downstream_mutation=$(new_fixture downstream-mutation)
run_finalizer prepare "$downstream_mutation" >/dev/null
printf 'dirty downstream\n' \
  >>"$downstream_mutation/kalxas/cardano-bean/owner.txt"
expect_failure "downstream mutation" "Kalxas repository is not clean" \
  run_finalizer publish "$downstream_mutation"

runner_plan_mutation=$(new_fixture runner-plan-mutation)
run_finalizer prepare "$runner_plan_mutation" >/dev/null
printf 'unbound_after_prepare=unsafe\n' \
  >>"$runner_plan_mutation/coordinator/transaction/plan.properties"
{
  printf 'state=ZW3RK_PRUNE_REHEARSAL_STAGED\n'
  printf 'plan_sha256=%s\n' \
    "$(sha256_file \
      "$runner_plan_mutation/coordinator/transaction/plan.properties")"
} >"$runner_plan_mutation/coordinator/transaction/state.properties"
expect_failure "runner plan mutation after prepare" \
  "runner plan bytes changed after prepare" \
  run_finalizer publish "$runner_plan_mutation"

runner_state_replacement=$(new_fixture runner-state-replacement)
run_finalizer prepare "$runner_state_replacement" >/dev/null
mv "$runner_state_replacement/coordinator/transaction/state.properties" \
  "$runner_state_replacement/coordinator/transaction/state.accepted"
cp "$runner_state_replacement/coordinator/transaction/state.accepted" \
  "$runner_state_replacement/coordinator/transaction/state.properties"
expect_failure "runner state replacement after prepare" \
  "runner state identity changed after prepare" \
  run_finalizer publish "$runner_state_replacement"

downstream_evidence_mutation=$(new_fixture downstream-evidence-mutation)
run_finalizer prepare "$downstream_evidence_mutation" >/dev/null
printf 'unbound_after_prepare=unsafe\n' \
  >>"$downstream_evidence_mutation/coordinator/transaction/evidence/downstream-validation.properties"
{
  printf 'downstream_validation_sha256=%s\n' \
    "$(sha256_file \
      "$downstream_evidence_mutation/coordinator/transaction/evidence/downstream-validation.properties")"
} >"$downstream_evidence_mutation/coordinator/transaction/evidence/downstream-validation.sha256"
expect_failure "downstream evidence mutation after prepare" \
  "downstream validation bytes changed after prepare" \
  run_finalizer publish "$downstream_evidence_mutation"

artifact_tuple_mutation=$(new_fixture artifact-tuple-mutation)
run_finalizer prepare "$artifact_tuple_mutation" >/dev/null
printf 'unbound_after_prepare=unsafe\n' \
  >>"$artifact_tuple_mutation/coordinator/transaction/inputs/artifact-tuple.properties"
expect_failure "artifact tuple mutation after prepare" \
  "artifact tuple bytes changed after prepare" \
  run_finalizer publish "$artifact_tuple_mutation"

staged_graft=$(new_fixture staged-graft)
run_finalizer prepare "$staged_graft" >/dev/null
printf '%s\n' "$(<"$staged_graft/cut-sha")" \
  >"$staged_graft/coordinator/transaction/finalization/staged/zw3rk-final/.git/info/grafts"
expect_failure "staged final graft" "final repository uses Git grafts" \
  run_finalizer publish "$staged_graft"
[[ -d "$staged_graft/source/cardano-bean/.git" \
  && ! -e "$staged_graft/backup/cardano-bean-original" ]] \
  || fail "staged graft rejection changed the prepared layout"

staged_promisor=$(new_fixture staged-promisor)
run_finalizer prepare "$staged_promisor" >/dev/null
printf 'promisor\n' \
  >"$staged_promisor/coordinator/transaction/finalization/staged/zw3rk-final/.git/objects/pack/fixture.promisor"
expect_failure "staged final promisor" "final repository uses promisor objects" \
  run_finalizer publish "$staged_promisor"
[[ -d "$staged_promisor/source/cardano-bean/.git" \
  && ! -e "$staged_promisor/backup/cardano-bean-original" ]] \
  || fail "staged promisor rejection changed the prepared layout"

staged_alternates=$(new_fixture staged-alternates)
run_finalizer prepare "$staged_alternates" >/dev/null
printf '%s\n' "$staged_alternates/source/cardano-bean/.git/objects" \
  >"$staged_alternates/coordinator/transaction/finalization/staged/zw3rk-final/.git/objects/info/alternates"
expect_failure "staged final alternates" "final repository uses object alternates" \
  run_finalizer publish "$staged_alternates"

staged_shallow=$(new_fixture staged-shallow)
run_finalizer prepare "$staged_shallow" >/dev/null
printf '%s\n' "$(<"$staged_shallow/cut-sha")" \
  >"$staged_shallow/coordinator/transaction/finalization/staged/zw3rk-final/.git/shallow"
expect_failure "staged final shallow history" "final repository is shallow" \
  run_finalizer publish "$staged_shallow"

staged_replace=$(new_fixture staged-replace)
run_finalizer prepare "$staged_replace" >/dev/null
git -C "$staged_replace/coordinator/transaction/finalization/staged/zw3rk-final" \
  update-ref "refs/replace/$(<"$staged_replace/cut-sha")" \
  "$(<"$staged_replace/cut-sha")"
expect_failure "staged final replacement ref" \
  "final repository uses Git replacement refs" \
  run_finalizer publish "$staged_replace"

accepted_evidence_tamper=$(new_fixture accepted-evidence-tamper)
printf 'tamper\n' \
  >>"$accepted_evidence_tamper/coordinator/transaction/evidence/zw3rk/final-tree.tsv"
expect_failure "accepted zw3rk evidence tamper" \
  "zw3rk final tree evidence SHA-256 mismatch" \
  run_finalizer prepare "$accepted_evidence_tamper"

protected_mutation=$(new_fixture protected-mutation)
run_finalizer prepare "$protected_mutation" >/dev/null
printf 'changed profile\n' \
  >>"$protected_mutation/protected/profile/profile.jfr"
expect_failure "protected profile mutation" "protected profile tree changed" \
  run_finalizer publish "$protected_mutation"

if command -v xattr >/dev/null 2>&1; then
  protected_xattr=$(new_fixture protected-xattr)
  run_finalizer prepare "$protected_xattr" >/dev/null
  if xattr -w com.cardano.bean.fixture changed \
    "$protected_xattr/protected/profile/profile.jfr" 2>/dev/null; then
    expect_failure "protected profile xattr mutation" \
      "protected profile tree changed" \
      run_finalizer publish "$protected_xattr"
  fi
fi

rollback_source=$(new_fixture rollback-source)
run_finalizer prepare "$rollback_source" >/dev/null
set_finalizer_args "$rollback_source"
expect_failure "failure after source move" "fixture failpoint after-source-move" \
  env BEAN_ZW3RK_FINALIZER_TEST_FAILPOINT=after-source-move \
    "$FINALIZER" publish "${FINALIZER_ARGS[@]}"
assert_prepared "$rollback_source"
[[ -d "$rollback_source/source/cardano-bean/.git" \
  && ! -e "$rollback_source/backup/cardano-bean-original" ]] \
  || fail "catchable source-move failure did not restore the original"

rollback_final=$(new_fixture rollback-final)
run_finalizer prepare "$rollback_final" >/dev/null
set_finalizer_args "$rollback_final"
expect_failure "failure after final move" "fixture failpoint after-final-move" \
  env BEAN_ZW3RK_FINALIZER_TEST_FAILPOINT=after-final-move \
    "$FINALIZER" publish "${FINALIZER_ARGS[@]}"
assert_prepared "$rollback_final"
[[ -d "$rollback_final/source/cardano-bean/.git" \
  && ! -e "$rollback_final/backup/cardano-bean-original" ]] \
  || fail "catchable final-move failure did not restore the original"

killed_source=$(new_fixture killed-source)
run_finalizer prepare "$killed_source" >/dev/null
ready="$killed_source/after-source.ready"
set_finalizer_args "$killed_source"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=after-source-move \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
kill -KILL "$pid"
wait "$pid" 2>/dev/null || true
[[ ! -e "$killed_source/source/cardano-bean" \
  && -d "$killed_source/backup/cardano-bean-original/.git" ]] \
  || fail "SIGKILL source-move fixture did not stop at its barrier"
run_finalizer recover "$killed_source" --action rollback >/dev/null
assert_prepared "$killed_source"

recovery_binding=$(new_fixture recovery-binding)
run_finalizer prepare "$recovery_binding" >/dev/null
ready="$recovery_binding/after-source.ready"
set_finalizer_args "$recovery_binding"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=after-source-move \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
kill -KILL "$pid"
wait "$pid" 2>/dev/null || true
printf 'unbound_during_recovery=unsafe\n' \
  >>"$recovery_binding/coordinator/transaction/plan.properties"
{
  printf 'state=ZW3RK_PRUNE_REHEARSAL_STAGED\n'
  printf 'plan_sha256=%s\n' \
    "$(sha256_file "$recovery_binding/coordinator/transaction/plan.properties")"
} >"$recovery_binding/coordinator/transaction/state.properties"
expect_failure "runner plan mutation before recovery" \
  "runner plan bytes changed after prepare" \
  run_finalizer recover "$recovery_binding" --action rollback
[[ ! -e "$recovery_binding/source/cardano-bean" \
  && -d "$recovery_binding/backup/cardano-bean-original/.git" ]] \
  || fail "recovery binding failure mutated the interrupted layout"

dirty_original_recovery=$(new_fixture dirty-original-recovery)
run_finalizer prepare "$dirty_original_recovery" >/dev/null
mv "$dirty_original_recovery/source/cardano-bean" \
  "$dirty_original_recovery/backup/cardano-bean-original"
printf 'dirty after interruption\n' \
  >>"$dirty_original_recovery/backup/cardano-bean-original/node.txt"
expect_failure "dirty original recovery" \
  "source repository is not clean and sterile" \
  run_finalizer recover "$dirty_original_recovery" --action rollback
[[ ! -e "$dirty_original_recovery/source/cardano-bean" \
  && -d "$dirty_original_recovery/backup/cardano-bean-original/.git" ]] \
  || fail "dirty original recovery mutated the interrupted layout"

dirty_final_recovery=$(new_fixture dirty-final-recovery)
run_finalizer prepare "$dirty_final_recovery" >/dev/null
printf 'dirty after interruption\n' \
  >>"$dirty_final_recovery/coordinator/transaction/finalization/staged/zw3rk-final/node.txt"
expect_failure "dirty final recovery" \
  "final repository is not clean and sterile" \
  run_finalizer recover "$dirty_final_recovery" --action complete
[[ -d "$dirty_final_recovery/source/cardano-bean/.git" \
  && ! -e "$dirty_final_recovery/backup/cardano-bean-original" \
  && -d "$dirty_final_recovery/coordinator/transaction/finalization/staged/zw3rk-final/.git" ]] \
  || fail "dirty final recovery mutated the prepared layout"

failed_final_graft=$(new_fixture failed-final-graft)
run_finalizer prepare "$failed_final_graft" >/dev/null
mv "$failed_final_graft/coordinator/transaction/finalization/staged/zw3rk-final" \
  "$failed_final_graft/coordinator/transaction/finalization/failed/zw3rk-final"
printf '%s\n' "$(<"$failed_final_graft/cut-sha")" \
  >"$failed_final_graft/coordinator/transaction/finalization/failed/zw3rk-final/.git/info/grafts"
expect_failure "failed-final graft recovery" "final repository uses Git grafts" \
  run_finalizer recover "$failed_final_graft" --action complete
[[ -d "$failed_final_graft/source/cardano-bean/.git" \
  && ! -e "$failed_final_graft/backup/cardano-bean-original" \
  && ! -e "$failed_final_graft/coordinator/transaction/finalization/staged/zw3rk-final" \
  && -d "$failed_final_graft/coordinator/transaction/finalization/failed/zw3rk-final/.git" ]] \
  || fail "failed-final graft recovery mutated the interrupted layout"

killed_source_complete=$(new_fixture killed-source-complete)
run_finalizer prepare "$killed_source_complete" >/dev/null
ready="$killed_source_complete/after-source.ready"
set_finalizer_args "$killed_source_complete"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=after-source-move \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
kill -KILL "$pid"
wait "$pid" 2>/dev/null || true
run_finalizer recover "$killed_source_complete" --action complete >/dev/null
[[ $(git -C "$killed_source_complete/source/cardano-bean" rev-parse HEAD) == \
  "$(<"$killed_source_complete/expected-commit")" \
  && -d "$killed_source_complete/backup/cardano-bean-original/.git" ]] \
  || fail "source-move complete recovery did not publish and retain backup"

killed_final=$(new_fixture killed-final)
run_finalizer prepare "$killed_final" >/dev/null
ready="$killed_final/after-final.ready"
set_finalizer_args "$killed_final"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=after-final-move \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
kill -KILL "$pid"
wait "$pid" 2>/dev/null || true
[[ -d "$killed_final/source/cardano-bean/.git" \
  && -d "$killed_final/backup/cardano-bean-original/.git" ]] \
  || fail "SIGKILL final-move fixture did not stop at its barrier"
run_finalizer recover "$killed_final" --action complete >/dev/null
[[ $(git -C "$killed_final/source/cardano-bean" rev-parse HEAD) == \
  "$(<"$killed_final/expected-commit")" ]] \
  || fail "explicit complete recovery did not preserve the final repository"
[[ -d "$killed_final/backup/cardano-bean-original/.git" ]] \
  || fail "explicit complete recovery deleted the original backup"

killed_final_rollback=$(new_fixture killed-final-rollback)
run_finalizer prepare "$killed_final_rollback" >/dev/null
ready="$killed_final_rollback/after-final.ready"
set_finalizer_args "$killed_final_rollback"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=after-final-move \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
kill -KILL "$pid"
wait "$pid" 2>/dev/null || true
run_finalizer recover "$killed_final_rollback" --action rollback >/dev/null
assert_prepared "$killed_final_rollback"

term_source=$(new_fixture term-source)
run_finalizer prepare "$term_source" >/dev/null
ready="$term_source/after-source.ready"
set_finalizer_args "$term_source"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=after-source-move \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
kill -TERM "$pid"
wait "$pid" 2>/dev/null || true
assert_prepared "$term_source"

term_final=$(new_fixture term-final)
run_finalizer prepare "$term_final" >/dev/null
ready="$term_final/after-final.ready"
set_finalizer_args "$term_final"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=after-final-move \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
kill -TERM "$pid"
wait "$pid" 2>/dev/null || true
assert_prepared "$term_final"

invalid_recovery=$(new_fixture invalid-recovery)
run_finalizer prepare "$invalid_recovery" >/dev/null
expect_failure "invalid recovery action" \
  "recover requires --action rollback or --action complete" \
  run_finalizer recover "$invalid_recovery" --action guess

destination_race=$(new_fixture destination-race)
run_finalizer prepare "$destination_race" >/dev/null
ready="$destination_race/before-source.ready"
release="$destination_race/before-source.release"
set_finalizer_args "$destination_race"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=before-source-move \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$release" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" \
  >"$destination_race/publish.out" 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
mkdir "$destination_race/backup/cardano-bean-original"
printf 'preserve race\n' \
  >"$destination_race/backup/cardano-bean-original/replacement"
printf 'release\n' >"$release"
if wait "$pid"; then
  fail "destination-race publish unexpectedly passed"
fi
[[ $(<"$destination_race/backup/cardano-bean-original/replacement") == \
  "preserve race" ]] \
  || fail "no-replace source rename overwrote a destination race"
[[ -d "$destination_race/source/cardano-bean/.git" ]] \
  || fail "destination-race failure moved the original source"

replacement=$(new_fixture replacement)
run_finalizer prepare "$replacement" >/dev/null
ready="$replacement/replacement.ready"
set_finalizer_args "$replacement"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=after-source-move \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
kill -KILL "$pid"
wait "$pid" 2>/dev/null || true
mkdir "$replacement/source/cardano-bean"
printf 'preserve me\n' >"$replacement/source/cardano-bean/replacement"
expect_failure "unexpected replacement" "unexpected source path; preserved in place" \
  run_finalizer recover "$replacement" --action rollback
[[ $(<"$replacement/source/cardano-bean/replacement") == "preserve me" ]] \
  || fail "recovery modified the unexpected source replacement"
rm -rf "$replacement/source/cardano-bean"
run_finalizer recover "$replacement" --action rollback >/dev/null
assert_prepared "$replacement"

publish_source_swap=$(new_fixture publish-source-operand-swap)
run_finalizer prepare "$publish_source_swap" >/dev/null
ready="$publish_source_swap/publish-source.ready"
release="$publish_source_swap/publish-source.release"
set_finalizer_args "$publish_source_swap"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=before-rename-source-to-backup \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$release" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
mv "$publish_source_swap/source/cardano-bean" \
  "$publish_source_swap/source/cardano-bean.accepted"
mkdir "$publish_source_swap/source/cardano-bean"
printf 'preserve source replacement\n' \
  >"$publish_source_swap/source/cardano-bean/replacement"
printf 'release\n' >"$release"
if wait "$pid"; then
  fail "publish source-operand swap unexpectedly passed"
fi
[[ -d "$publish_source_swap/source/cardano-bean.accepted/.git" \
  && -f "$publish_source_swap/source/cardano-bean/replacement" \
  && ! -e "$publish_source_swap/backup/cardano-bean-original" ]] \
  || fail "publish moved or lost a swapped source operand"

publish_stage_swap=$(new_fixture publish-stage-operand-swap)
run_finalizer prepare "$publish_stage_swap" >/dev/null
ready="$publish_stage_swap/publish-stage.ready"
release="$publish_stage_swap/publish-stage.release"
set_finalizer_args "$publish_stage_swap"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=before-rename-stage-to-source \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$release" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
stage="$publish_stage_swap/coordinator/transaction/finalization/staged/zw3rk-final"
mv "$stage" "$stage.accepted"
mkdir "$stage"
printf 'preserve stage replacement\n' >"$stage/replacement"
printf 'release\n' >"$release"
if wait "$pid"; then
  fail "publish stage-operand swap unexpectedly passed"
fi
[[ -d "$publish_stage_swap/source/cardano-bean/.git" \
  && ! -e "$publish_stage_swap/backup/cardano-bean-original" \
  && -d "$stage.accepted/.git" \
  && -f "$stage/replacement" ]] \
  || fail "publish stage swap did not restore the exact original source"

exercise_recovery_source_swap() {
  local name=$1 action=$2 audit=$3 layout=$4 from_relative=$5
  local base ready release from accepted
  base=$(new_fixture "$name")
  run_finalizer prepare "$base" >/dev/null
  case "$layout" in
    final-at-source)
      mv "$base/source/cardano-bean" "$base/backup/cardano-bean-original"
      mv "$base/coordinator/transaction/finalization/staged/zw3rk-final" \
        "$base/source/cardano-bean"
      ;;
    original-at-backup)
      mv "$base/source/cardano-bean" "$base/backup/cardano-bean-original"
      ;;
    final-at-failed)
      mv "$base/coordinator/transaction/finalization/staged/zw3rk-final" \
        "$base/coordinator/transaction/finalization/failed/zw3rk-final"
      ;;
    original-at-backup-final-at-failed)
      mv "$base/source/cardano-bean" "$base/backup/cardano-bean-original"
      mv "$base/coordinator/transaction/finalization/staged/zw3rk-final" \
        "$base/coordinator/transaction/finalization/failed/zw3rk-final"
      ;;
    prepared) ;;
    *) fail "unknown recovery swap layout: $layout" ;;
  esac
  ready="$base/recovery-swap.ready"
  release="$base/recovery-swap.release"
  set_finalizer_args "$base"
  BEAN_ZW3RK_FINALIZER_TEST_BARRIER="before-rename-$audit" \
  BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
  BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$release" \
    "$FINALIZER" recover "${FINALIZER_ARGS[@]}" --action "$action" \
    >/dev/null 2>&1 &
  pid=$!
  wait_for_barrier "$ready" "$pid"
  from="$base/$from_relative"
  accepted="$from.accepted"
  mv "$from" "$accepted"
  mkdir "$from"
  printf 'preserve recovery replacement\n' >"$from/replacement"
  printf 'release\n' >"$release"
  if wait "$pid"; then
    fail "$name source-operand swap unexpectedly passed"
  fi
  [[ -d "$accepted/.git" && -f "$from/replacement" ]] \
    || fail "$name moved or lost a swapped recovery operand"
}

exercise_recovery_source_swap \
  recovery-swap-final-to-failed rollback final-to-failed \
  final-at-source source/cardano-bean
exercise_recovery_source_swap \
  recovery-swap-backup-to-source rollback backup-to-source \
  original-at-backup backup/cardano-bean-original
exercise_recovery_source_swap \
  recovery-swap-failed-to-stage rollback failed-to-stage \
  final-at-failed coordinator/transaction/finalization/failed/zw3rk-final
exercise_recovery_source_swap \
  recovery-swap-source-to-backup complete source-to-backup \
  prepared source/cardano-bean
exercise_recovery_source_swap \
  recovery-swap-stage-to-source complete stage-to-source \
  original-at-backup coordinator/transaction/finalization/staged/zw3rk-final
exercise_recovery_source_swap \
  recovery-swap-failed-to-source complete failed-to-source \
  original-at-backup-final-at-failed \
  coordinator/transaction/finalization/failed/zw3rk-final

start_prepare_barrier() {
  local base=$1
  local point=$2
  BARRIER_READY="$base/${point}.ready"
  BARRIER_RELEASE="$base/${point}.release"
  set_finalizer_args "$base"
  BEAN_ZW3RK_FINALIZER_TEST_BARRIER="$point" \
  BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$BARRIER_READY" \
  BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$BARRIER_RELEASE" \
    "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
  BARRIER_PID=$!
  wait_for_barrier "$BARRIER_READY" "$BARRIER_PID"
  BARRIER_PREP_ROOT="$base/coordinator/transaction/.finalization.preparing.$BARRIER_PID"
  [[ -d "$BARRIER_PREP_ROOT" ]] \
    || fail "$point fixture lacks its preparation root"
}

release_barrier_expect_failure() {
  local label=$1
  printf 'release\n' >"$BARRIER_RELEASE"
  if wait "$BARRIER_PID"; then
    fail "$label unexpectedly passed"
  fi
}

exercise_directory_parent_barrier() {
  local side=$1
  local base
  base=$(new_fixture "armed-directory-$side-parent")
  run_finalizer prepare "$base" >/dev/null
  local point="before-rename-source-to-backup-$side-parent"
  local ready="$base/$point.ready"
  local release="$base/$point.release"
  set_finalizer_args "$base"
  BEAN_ZW3RK_FINALIZER_TEST_BARRIER="$point" \
  BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
  BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$release" \
    "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
  local parent_pid=$!
  wait_for_barrier "$ready" "$parent_pid"

  local moved_parent replacement_parent
  if [[ "$side" == source ]]; then
    moved_parent="$base/source"
  else
    moved_parent="$base/backup"
  fi
  replacement_parent=$moved_parent
  mv "$moved_parent" "$moved_parent.accepted"
  mkdir "$replacement_parent"
  printf 'preserve directory parent replacement\n' \
    >"$replacement_parent/replacement"
  local accepted_before replacement_before
  accepted_before=$(tree_snapshot "$moved_parent.accepted")
  replacement_before=$(tree_snapshot "$replacement_parent")
  printf 'release\n' >"$release"
  if wait "$parent_pid"; then
    fail "armed directory $side-parent replacement unexpectedly passed"
  fi
  [[ $(tree_snapshot "$moved_parent.accepted") == "$accepted_before" \
    && $(tree_snapshot "$replacement_parent") == "$replacement_before" ]] \
    || fail "armed directory $side-parent replacement mutated an accepted object"
  if [[ "$side" == source ]]; then
    [[ ! -e "$base/backup/cardano-bean-original" ]] \
      || fail "armed directory source-parent replacement moved a source object"
  else
    [[ -d "$base/source/cardano-bean/.git" ]] \
      || fail "armed directory destination-parent replacement moved the source"
  fi
}

exercise_initial_state_parent_barrier() {
  local side=$1
  local base
  base=$(new_fixture "armed-initial-state-$side-parent")
  start_prepare_barrier "$base" "before-state-publish-$side-parent"
  local accepted_root="$BARRIER_PREP_ROOT.accepted"
  mv "$BARRIER_PREP_ROOT" "$accepted_root"
  mkdir "$BARRIER_PREP_ROOT"
  printf 'preserve initial-state parent replacement\n' \
    >"$BARRIER_PREP_ROOT/replacement"
  local accepted_before replacement_before
  accepted_before=$(tree_snapshot "$accepted_root")
  replacement_before=$(tree_snapshot "$BARRIER_PREP_ROOT")
  release_barrier_expect_failure "armed initial-state $side-parent replacement"
  [[ $(tree_snapshot "$accepted_root") == "$accepted_before" \
    && $(tree_snapshot "$BARRIER_PREP_ROOT") == "$replacement_before" \
    && ! -e "$accepted_root/state.properties" ]] \
    || fail "armed initial-state $side-parent replacement mutated state evidence"
}

exercise_state_exchange_parent_barrier() {
  local side=$1
  local base
  base=$(new_fixture "armed-state-exchange-$side-parent")
  run_finalizer prepare "$base" >/dev/null
  local point="before-state-publish-$side-parent"
  local ready="$base/$point.ready"
  local release="$base/$point.release"
  local finalization="$base/coordinator/transaction/finalization"
  set_finalizer_args "$base"
  BEAN_ZW3RK_FINALIZER_TEST_BARRIER="$point" \
  BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
  BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$release" \
    "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
  local exchange_pid=$!
  wait_for_barrier "$ready" "$exchange_pid"
  mv "$finalization" "$finalization.accepted"
  mkdir "$finalization"
  printf 'preserve exchange parent replacement\n' >"$finalization/replacement"
  local accepted_before replacement_before
  accepted_before=$(tree_snapshot "$finalization.accepted")
  replacement_before=$(tree_snapshot "$finalization")
  printf 'release\n' >"$release"
  if wait "$exchange_pid"; then
    fail "armed state-exchange $side-parent replacement unexpectedly passed"
  fi
  [[ $(tree_snapshot "$finalization.accepted") == "$accepted_before" \
    && $(tree_snapshot "$finalization") == "$replacement_before" \
    && -d "$base/source/cardano-bean/.git" \
    && ! -e "$base/backup/cardano-bean-original" ]] \
    || fail "armed state-exchange $side-parent replacement mutated accepted objects"
}

exercise_directory_parent_barrier source
exercise_directory_parent_barrier destination
exercise_initial_state_parent_barrier source
exercise_initial_state_parent_barrier destination
exercise_state_exchange_parent_barrier source
exercise_state_exchange_parent_barrier destination

armed_signal=$(new_fixture armed-signal-cancel)
run_finalizer prepare "$armed_signal" >/dev/null
armed_signal_ready="$armed_signal/armed-signal.ready"
armed_signal_release="$armed_signal/armed-signal.release"
set_finalizer_args "$armed_signal"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=before-rename-source-to-backup-source-parent \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$armed_signal_ready" \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$armed_signal_release" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
armed_signal_pid=$!
wait_for_barrier "$armed_signal_ready" "$armed_signal_pid"
kill -TERM "$armed_signal_pid"
wait "$armed_signal_pid" 2>/dev/null || true
assert_prepared "$armed_signal"
[[ ! -e "$armed_signal/backup/cardano-bean-original" ]] \
  || fail "ARMED signal cancellation moved the original source"

state_hardlink=$(new_fixture state-temporary-hardlink)
run_finalizer prepare "$state_hardlink" >/dev/null
state_hardlink_ready="$state_hardlink/state-hardlink.ready"
state_hardlink_release="$state_hardlink/state-hardlink.release"
set_finalizer_args "$state_hardlink"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=before-state-publish \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$state_hardlink_ready" \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$state_hardlink_release" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
state_hardlink_pid=$!
wait_for_barrier "$state_hardlink_ready" "$state_hardlink_pid"
state_hardlink_temporary=$(find \
  "$state_hardlink/coordinator/transaction/finalization" \
  -mindepth 1 -maxdepth 1 -type f -name '.state.properties.tmp.*' \
  -print -quit)
[[ -n "$state_hardlink_temporary" ]] \
  || fail "state hardlink fixture lacks its temporary"
ln "$state_hardlink_temporary" "$state_hardlink/unexpected-state-hardlink"
printf 'release\n' >"$state_hardlink_release"
if wait "$state_hardlink_pid"; then
  fail "hardlinked state temporary unexpectedly published"
fi
assert_prepared "$state_hardlink"
[[ -f "$state_hardlink/unexpected-state-hardlink" ]] \
  || fail "hardlinked state temporary was lost on rejection"

preplanted_evidence_symlink=$(new_fixture preplanted-evidence-symlink)
start_prepare_barrier "$preplanted_evidence_symlink" after-prepare-root
evidence_symlink_sentinel="$preplanted_evidence_symlink/evidence-symlink-sentinel"
mkdir "$evidence_symlink_sentinel"
printf 'preserve evidence symlink target\n' \
  >"$evidence_symlink_sentinel/sentinel"
evidence_symlink_before=$(tree_snapshot "$evidence_symlink_sentinel")
ln -s "$evidence_symlink_sentinel" "$BARRIER_PREP_ROOT/evidence"
release_barrier_expect_failure "preplanted evidence symlink"
[[ $(tree_snapshot "$evidence_symlink_sentinel") == "$evidence_symlink_before" ]] \
  || fail "preplanted evidence symlink changed its target before rejection"

preplanted_evidence_hardlink=$(new_fixture preplanted-evidence-hardlink)
start_prepare_barrier "$preplanted_evidence_hardlink" after-prepare-root
mkdir "$BARRIER_PREP_ROOT/evidence"
evidence_hardlink_sentinel="$preplanted_evidence_hardlink/evidence-hardlink-sentinel"
printf 'preserve evidence hardlink target\n' >"$evidence_hardlink_sentinel"
ln "$evidence_hardlink_sentinel" \
  "$BARRIER_PREP_ROOT/evidence/source-refs.tsv"
evidence_hardlink_before=$(tree_snapshot "$evidence_hardlink_sentinel")
release_barrier_expect_failure "preplanted evidence hardlink"
[[ $(tree_snapshot "$evidence_hardlink_sentinel") == "$evidence_hardlink_before" ]] \
  || fail "preplanted evidence hardlink changed its target before rejection"

preplanted_compiler_hardlink=$(new_fixture preplanted-compiler-hardlink)
start_prepare_barrier "$preplanted_compiler_hardlink" after-prepare-root
mkdir "$BARRIER_PREP_ROOT/private"
compiler_hardlink_sentinel="$preplanted_compiler_hardlink/compiler-hardlink-sentinel"
printf 'preserve compiler source hardlink target\n' >"$compiler_hardlink_sentinel"
ln "$compiler_hardlink_sentinel" \
  "$BARRIER_PREP_ROOT/private/rename-no-replace.c"
compiler_hardlink_before=$(tree_snapshot "$compiler_hardlink_sentinel")
release_barrier_expect_failure "preplanted compiler-source hardlink"
[[ $(tree_snapshot "$compiler_hardlink_sentinel") == "$compiler_hardlink_before" ]] \
  || fail "preplanted compiler-source hardlink changed its target before rejection"

preplanted_helper_hardlink=$(new_fixture preplanted-helper-hardlink)
start_prepare_barrier "$preplanted_helper_hardlink" after-prepare-root
mkdir "$BARRIER_PREP_ROOT/bin"
helper_hardlink_sentinel="$preplanted_helper_hardlink/helper-hardlink-sentinel"
cp /usr/bin/true "$helper_hardlink_sentinel"
chmod 0500 "$helper_hardlink_sentinel"
ln "$helper_hardlink_sentinel" \
  "$BARRIER_PREP_ROOT/bin/rename-no-replace"
helper_hardlink_before=$(tree_snapshot "$helper_hardlink_sentinel")
release_barrier_expect_failure "preplanted helper-binary hardlink"
[[ $(tree_snapshot "$helper_hardlink_sentinel") == "$helper_hardlink_before" ]] \
  || fail "preplanted helper hardlink changed its target before rejection"

preparation_helper_mutation=$(new_fixture preparation-helper-mutation)
start_prepare_barrier \
  "$preparation_helper_mutation" before-rename-finalization-namespace
preparation_helper_marker="$preparation_helper_mutation/preparation-helper-ran"
preparation_helper_target=$(find \
  "$preparation_helper_mutation/private-finalizer-temporaries" \
  -mindepth 1 -maxdepth 1 -type f \
  -name 'bean-finalization-publisher.*' -print -quit)
if [[ -z "$preparation_helper_target" ]]; then
  preparation_helper_target="$BARRIER_PREP_ROOT/bin/rename-no-replace"
fi
preparation_helper_identity=$(path_identity "$preparation_helper_target")
chmod 0700 "$preparation_helper_target"
{
  printf '%s\n' '#!/bin/sh'
  printf ': >%q\n' "$preparation_helper_marker"
  printf '%s\n' 'exit 1'
} >"$preparation_helper_target"
chmod 0500 "$preparation_helper_target"
[[ $(path_identity "$preparation_helper_target") == \
  "$preparation_helper_identity" ]] \
  || fail "preparation helper mutation fixture replaced instead of rewriting"
release_barrier_expect_failure "in-place preparation helper mutation"
[[ ! -e "$preparation_helper_marker" \
  && -d "$BARRIER_PREP_ROOT/staged/zw3rk-final/.git" \
  && ! -e \
    "$preparation_helper_mutation/coordinator/transaction/finalization" ]] \
  || fail "in-place preparation helper mutation executed or moved accepted objects"

archived_helper_mutation=$(new_fixture archived-helper-mutation)
run_finalizer prepare "$archived_helper_mutation" >/dev/null
ready="$archived_helper_mutation/archived-helper.ready"
release="$archived_helper_mutation/archived-helper.release"
archived_helper="$archived_helper_mutation/coordinator/transaction/finalization/bin/rename-no-replace"
archived_helper_marker="$archived_helper_mutation/archived-helper-ran"
archived_helper_identity=$(path_identity "$archived_helper")
set_finalizer_args "$archived_helper_mutation"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=before-rename-source-to-backup \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$release" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
chmod 0700 "$archived_helper"
{
  printf '%s\n' '#!/bin/sh'
  printf ': >%q\n' "$archived_helper_marker"
  printf '%s\n' 'exit 1'
} >"$archived_helper"
chmod 0500 "$archived_helper"
[[ $(path_identity "$archived_helper") == "$archived_helper_identity" ]] \
  || fail "archived helper mutation fixture replaced instead of rewriting"
printf 'release\n' >"$release"
if wait "$pid"; then
  fail "in-place archived helper mutation unexpectedly passed"
fi
[[ ! -e "$archived_helper_marker" \
  && -d "$archived_helper_mutation/source/cardano-bean/.git" \
  && -d \
    "$archived_helper_mutation/coordinator/transaction/finalization/staged/zw3rk-final/.git" \
  && ! -e "$archived_helper_mutation/backup/cardano-bean-original" ]] \
  || fail "in-place archived helper mutation executed or lost accepted objects"

state_symlink=$(new_fixture state-temp-symlink)
run_finalizer prepare "$state_symlink" >/dev/null
ready="$state_symlink/state-write.ready"
release="$state_symlink/state-write.release"
sentinel="$state_symlink/state-symlink-sentinel"
printf 'preserve state sentinel\n' >"$sentinel"
set_finalizer_args "$state_symlink"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=before-state-write \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$release" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
ln -s "$sentinel" \
  "$state_symlink/coordinator/transaction/finalization/.state.properties.tmp.$pid"
printf 'release\n' >"$release"
wait "$pid"
[[ $(<"$sentinel") == "preserve state sentinel" ]] \
  || fail "predictable state temporary followed an attacker symlink"

state_destination_swap=$(new_fixture state-destination-swap)
run_finalizer prepare "$state_destination_swap" >/dev/null
ready="$state_destination_swap/state-destination.ready"
release="$state_destination_swap/state-destination.release"
state_path="$state_destination_swap/coordinator/transaction/finalization/state.properties"
set_finalizer_args "$state_destination_swap"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=before-state-write \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$release" \
  "$FINALIZER" publish "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
mv "$state_path" "$state_path.accepted"
printf 'preserve unexpected state\n' >"$state_path"
printf 'release\n' >"$release"
if wait "$pid"; then
  fail "state destination replacement unexpectedly passed"
fi
[[ -f "$state_path.accepted" \
  && $(<"$state_path") == "preserve unexpected state" \
  && -d "$state_destination_swap/source/cardano-bean/.git" \
  && ! -e "$state_destination_swap/backup/cardano-bean-original" ]] \
  || fail "state destination replacement was not preserved in place"

initial_state_collision=$(new_fixture initial-state-collision)
ready="$initial_state_collision/initial-state.ready"
release="$initial_state_collision/initial-state.release"
set_finalizer_args "$initial_state_collision"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=before-state-write \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$release" \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
prep_root="$initial_state_collision/coordinator/transaction/.finalization.preparing.$pid"
printf 'preserve initial state collision\n' >"$prep_root/state.properties"
printf 'release\n' >"$release"
if wait "$pid"; then
  fail "initial state collision unexpectedly passed"
fi
[[ $(<"$prep_root/state.properties") == "preserve initial state collision" ]] \
  || fail "initial state publication replaced an existing destination"

state_source_swap=$(new_fixture state-source-operand-swap)
ready="$state_source_swap/state-source.ready"
release="$state_source_swap/state-source.release"
set_finalizer_args "$state_source_swap"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=before-state-publish \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$release" \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
prep_root="$state_source_swap/coordinator/transaction/.finalization.preparing.$pid"
state_temporary=$(find "$prep_root" -mindepth 1 -maxdepth 1 \
  -type f -name '.state.properties.tmp.*' -print -quit)
[[ -n "$state_temporary" ]] || fail "state source fixture lacks its temporary"
mv "$state_temporary" "$state_temporary.accepted"
printf 'preserve state source replacement\n' >"$state_temporary"
printf 'release\n' >"$release"
if wait "$pid"; then
  fail "state source-operand swap unexpectedly passed"
fi
[[ -f "$state_temporary.accepted" \
  && $(<"$state_temporary") == "preserve state source replacement" \
  && ! -e "$prep_root/state.properties" ]] \
  || fail "state publication moved or lost a swapped source operand"

prepare_publish_swap=$(new_fixture prepare-publish-operand-swap)
ready="$prepare_publish_swap/prepare-publish.ready"
release="$prepare_publish_swap/prepare-publish.release"
set_finalizer_args "$prepare_publish_swap"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=before-rename-finalization-namespace \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$release" \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
prep_root="$prepare_publish_swap/coordinator/transaction/.finalization.preparing.$pid"
mv "$prep_root" "$prep_root.accepted"
mkdir -p "$prep_root/bin"
printf 'preserve prepare publication replacement\n' >"$prep_root/replacement"
prepare_helper_marker="$prepare_publish_swap/replacement-helper-ran"
{
  printf '%s\n' '#!/bin/sh'
  printf ': >%q\n' "$prepare_helper_marker"
  printf '%s\n' 'exit 1'
} >"$prep_root/bin/rename-no-replace"
chmod 0500 "$prep_root/bin/rename-no-replace"
printf 'release\n' >"$release"
if wait "$pid"; then
  fail "prepare publication source-operand swap unexpectedly passed"
fi
[[ -d "$prep_root.accepted/staged/zw3rk-final/.git" \
  && $(<"$prep_root/replacement") == "preserve prepare publication replacement" \
  && ! -e "$prepare_helper_marker" \
  && ! -e "$prepare_publish_swap/coordinator/transaction/finalization" ]] \
  || fail "prepare publication moved or lost a swapped source operand"

cleanup_swap=$(new_fixture prepare-cleanup-replacement)
ready="$cleanup_swap/cleanup.ready"
release="$cleanup_swap/cleanup.release"
set_finalizer_args "$cleanup_swap"
BEAN_ZW3RK_FINALIZER_TEST_FAILPOINT=after-prepare-root \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=before-prepare-cleanup \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_RELEASE="$release" \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
prep_root="$cleanup_swap/coordinator/transaction/.finalization.preparing.$pid"
mv "$prep_root" "$prep_root.accepted"
mkdir "$prep_root"
printf 'preserve cleanup replacement\n' >"$prep_root/replacement"
printf 'release\n' >"$release"
if wait "$pid"; then
  fail "prepare cleanup replacement fixture unexpectedly passed"
fi
[[ -d "$prep_root.accepted" \
  && $(<"$prep_root/replacement") == "preserve cleanup replacement" ]] \
  || fail "prepare cleanup deleted a path replacement"

cold_cleanup_swap=$(new_fixture cold-cleanup-replacement)
ready="$cold_cleanup_swap/cold-cleanup.ready"
release="$cold_cleanup_swap/cold-cleanup.release"
set_finalizer_args "$cold_cleanup_swap"
BEAN_ZW3RK_FINALIZER_TEST_COLD_BARRIER_READY="$ready" \
BEAN_ZW3RK_FINALIZER_TEST_COLD_BARRIER_RELEASE="$release" \
  "$FINALIZER" prepare "${FINALIZER_ARGS[@]}" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
cold_root=$(find "$cold_cleanup_swap/private-finalizer-temporaries" \
  -mindepth 1 -maxdepth 1 -type d -name 'bean-finalizer-cold-*' -print -quit)
[[ -n "$cold_root" ]] || fail "cold cleanup fixture lacks a private cold root"
mv "$cold_root" "$cold_root.accepted"
mkdir "$cold_root"
printf 'preserve cold cleanup replacement\n' >"$cold_root/replacement"
printf 'release\n' >"$release"
wait "$pid"
[[ -d "$cold_root.accepted" \
  && $(<"$cold_root/replacement") == "preserve cold cleanup replacement" ]] \
  || fail "cold verification cleanup deleted a path replacement"

printf 'PASS zw3rk source finalization synthetic transaction suite\n'
