#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
FINALIZER="$ROOT/scripts/architecture/finalize-zw3rk-source.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-zw3rk-finalization-test.XXXXXX")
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
	@printf 'PASS fixture cold check\n'
MAKE
}

git_commit_all() {
  local repository=$1
  local message=$2
  git -C "$repository" add -A
  GIT_AUTHOR_DATE=2026-07-27T01:02:03+00:00 \
  GIT_COMMITTER_DATE=2026-07-27T01:02:03+00:00 \
    git -C "$repository" commit -qm "$message"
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
  timezone=$(git -C "$source" show -s --format=%ai "$cut_sha" | awk '{print $NF}')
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
    printf 'protected_www_repository=%s\n' "$base/protected/www"
    printf 'protected_profile_tree=%s\n' "$base/protected/profile"
  } >"$base/zw3rk-source-finalization-authority.properties"
  chmod 0600 "$base/zw3rk-source-finalization-authority.properties"
}

new_fixture() {
  local name=$1
  local base="$TMP/$name"
  local source="$base/source/cardano-bean"
  local rehearsal="$base/zw3rk-prune-rehearsal"
  local archive="$base/coordinator/transaction"
  mkdir -p \
    "$source" "$rehearsal" "$archive/evidence/zw3rk" "$archive/inputs" \
    "$base/backup" "$base/protected/www" "$base/protected/profile" \
    "$base/artifacts"
  chmod 0700 "$archive"
  printf 'bean-zw3rk-finalization-fixture-v1\n' >"$base/.bean-zw3rk-finalization-fixture"

  git -C "$source" init -q -b master
  git -C "$source" config user.name "Fixture"
  git -C "$source" config user.email "fixture@example.invalid"
  printf 'combined source\n' >"$source/combined.txt"
  printf 'zw3rk node\n' >"$source/node.txt"
  write_fixture_makefile "$source/Makefile"
  install_safe_fixture_hooks "$source"
  git_commit_all "$source" "fixture: combined cut"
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
  git_commit_all "$rehearsal" "fixture: accepted zw3rk rehearsal"
  local rehearsal_head tree_oid final_commit
  rehearsal_head=$(git -C "$rehearsal" rev-parse HEAD)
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
    printf 'kalxas_tree_sha256=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\n'
    printf 'bitgongjakso_tree_sha256=cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc\n'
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

finalizer_args() {
  local base=$1
  printf '%s\n' \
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
    --protected-www-repository "$base/protected/www" \
    --protected-profile-tree "$base/protected/profile"
}

run_finalizer() {
  local command=$1
  local base=$2
  shift 2
  local args=()
  while IFS= read -r arg; do
    args+=("$arg")
  done < <(finalizer_args "$base")
  "$FINALIZER" "$command" "${args[@]}" "$@"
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
  local attempt
  for attempt in $(seq 1 200); do
    [[ -f "$ready" ]] && return 0
    kill -0 "$pid" 2>/dev/null || break
    sleep 0.02
  done
  fail "finalizer barrier was not reached: $ready"
}

[[ -x "$FINALIZER" ]] || fail "missing executable finalizer: $FINALIZER"

positive=$(new_fixture positive)
www_before=$(git -C "$positive/protected/www" rev-parse HEAD)
profile_before=$(sha256_file "$positive/protected/profile/profile.jfr")
run_finalizer prepare "$positive" >/dev/null
assert_prepared "$positive"
run_finalizer publish "$positive" >/dev/null
[[ $(git -C "$positive/source/cardano-bean" rev-parse HEAD) == \
  "$(<"$positive/expected-commit")" ]] \
  || fail "published source does not have the expected final commit"
[[ $(git -C "$positive/backup/cardano-bean-original" rev-parse HEAD) == \
  "$(<"$positive/cut-sha")" ]] \
  || fail "retained original backup does not have CUT HEAD"
[[ $(awk -F= '$1 == "state" { print $2 }' \
  "$positive/coordinator/transaction/finalization/state.properties") == \
  ZW3RK_SOURCE_FINALIZED ]] \
  || fail "successful publish did not record ZW3RK_SOURCE_FINALIZED"
[[ $(git -C "$positive/protected/www" rev-parse HEAD) == "$www_before" ]] \
  || fail "protected www changed"
[[ $(sha256_file "$positive/protected/profile/profile.jfr") == "$profile_before" ]] \
  || fail "protected profile changed"

wrong_tree=$(new_fixture wrong-tree)
write_authority "$wrong_tree" dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd \
  "$(<"$wrong_tree/expected-commit")"
expect_failure "wrong expected tree" "rehearsal tree differs from authority" \
  run_finalizer prepare "$wrong_tree"

smuggled_authority=$(new_fixture smuggled-authority)
printf 'unexpected=smuggled\n' \
  >>"$smuggled_authority/zw3rk-source-finalization-authority.properties"
expect_failure "authority schema smuggling" "authority must use the exact v1 schema" \
  run_finalizer prepare "$smuggled_authority"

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

unsafe_config=$(new_fixture unsafe-config)
git -C "$unsafe_config/source/cardano-bean" config alias.surprise status
expect_failure "unsafe config" "source local config contains an unsafe key" \
  run_finalizer prepare "$unsafe_config"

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

authority_swap=$(new_fixture authority-swap)
run_finalizer prepare "$authority_swap" >/dev/null
mv "$authority_swap/zw3rk-source-finalization-authority.properties" \
  "$authority_swap/zw3rk-source-finalization-authority.accepted"
cp "$authority_swap/zw3rk-source-finalization-authority.accepted" \
  "$authority_swap/zw3rk-source-finalization-authority.properties"
chmod 0600 "$authority_swap/zw3rk-source-finalization-authority.properties"
expect_failure "authority identity swap" "authority identity changed after prepare" \
  run_finalizer publish "$authority_swap"

rollback_source=$(new_fixture rollback-source)
run_finalizer prepare "$rollback_source" >/dev/null
expect_failure "failure after source move" "fixture failpoint after-source-move" \
  env BEAN_ZW3RK_FINALIZER_TEST_FAILPOINT=after-source-move \
    bash -c 'exec "$0" "$@"' "$FINALIZER" publish \
      $(finalizer_args "$rollback_source")
assert_prepared "$rollback_source"
[[ -d "$rollback_source/source/cardano-bean/.git" \
  && ! -e "$rollback_source/backup/cardano-bean-original" ]] \
  || fail "catchable source-move failure did not restore the original"

rollback_final=$(new_fixture rollback-final)
run_finalizer prepare "$rollback_final" >/dev/null
expect_failure "failure after final move" "fixture failpoint after-final-move" \
  env BEAN_ZW3RK_FINALIZER_TEST_FAILPOINT=after-final-move \
    bash -c 'exec "$0" "$@"' "$FINALIZER" publish \
      $(finalizer_args "$rollback_final")
assert_prepared "$rollback_final"
[[ -d "$rollback_final/source/cardano-bean/.git" \
  && ! -e "$rollback_final/backup/cardano-bean-original" ]] \
  || fail "catchable final-move failure did not restore the original"

killed_source=$(new_fixture killed-source)
run_finalizer prepare "$killed_source" >/dev/null
ready="$killed_source/after-source.ready"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=after-source-move \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
  run_finalizer publish "$killed_source" >/dev/null 2>&1 &
pid=$!
wait_for_barrier "$ready" "$pid"
kill -KILL "$pid"
wait "$pid" 2>/dev/null || true
[[ ! -e "$killed_source/source/cardano-bean" \
  && -d "$killed_source/backup/cardano-bean-original/.git" ]] \
  || fail "SIGKILL source-move fixture did not stop at its barrier"
run_finalizer recover "$killed_source" --action rollback >/dev/null
assert_prepared "$killed_source"

killed_final=$(new_fixture killed-final)
run_finalizer prepare "$killed_final" >/dev/null
ready="$killed_final/after-final.ready"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=after-final-move \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
  run_finalizer publish "$killed_final" >/dev/null 2>&1 &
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

replacement=$(new_fixture replacement)
run_finalizer prepare "$replacement" >/dev/null
ready="$replacement/replacement.ready"
BEAN_ZW3RK_FINALIZER_TEST_BARRIER=after-source-move \
BEAN_ZW3RK_FINALIZER_TEST_BARRIER_READY="$ready" \
  run_finalizer publish "$replacement" >/dev/null 2>&1 &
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

printf 'PASS zw3rk source finalization synthetic transaction suite\n'
