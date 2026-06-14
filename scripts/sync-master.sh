#!/usr/bin/env bash
# Checkpoint integration: rebase the current feature worktree onto master and fast-forward master
# to it — linear history, no merge commit (CLAUDE.md "Integrating to master (worktree checkpoints)").
#
# Safe by construction: requires a clean *current* worktree, backs up the tip first, ABORTS the
# rebase on conflicts (so a human resolves them — never guesses), gates on a post-rebase build/test,
# and fast-forwards master in its own worktree. The master worktree may keep *unrelated* uncommitted
# work (e.g. a teammate editing in it) — only an overlap with the files this integration brings
# blocks it. Never pushes (origin is outward-facing), never --force.
#
# Knobs: VERIFY = the post-rebase gate command (default "gradle assemble"; use "gradle build" or
# "gradle check" for a full test gate, or "true" to skip).
set -euo pipefail

VERIFY="${VERIFY:-gradle assemble}"

note() { printf '\033[1m▸ %s\033[0m\n' "$*"; }
die() {
  printf '\033[1m✗ %s\033[0m\n' "$*" >&2
  exit 1
}

branch="$(git rev-parse --abbrev-ref HEAD)"
[ "$branch" != "HEAD" ] || die "detached HEAD — check out a feature branch first"
[ "$branch" != "master" ] || die "already on master — run this from a feature worktree"
[ -z "$(git status --porcelain)" ] || die "working tree not clean — commit or stash first"

# Find the worktree that has master checked out (don't hard-code the path).
master_wt="$(git worktree list --porcelain | awk '
  /^worktree /{ wt = substr($0, 10) }
  $0 == "branch refs/heads/master" { print wt }')"
[ -n "$master_wt" ] || die "no worktree has master checked out"

# The master worktree need NOT be fully clean — a teammate may be working in it. Block only if its
# uncommitted (tracked) changes overlap the files THIS integration brings (master...branch = the
# files our commits change); unrelated changes are left untouched. `git merge --ff-only` enforces
# the same invariant, so this is a fail-fast pre-check with a clearer message.
overlap="$(comm -12 \
  <(git diff --name-only "master...$branch" | sort -u) \
  <({ git -C "$master_wt" diff --name-only; git -C "$master_wt" diff --cached --name-only; } | sort -u))"
if [ -n "$overlap" ]; then
  die "the master worktree ($master_wt) has uncommitted changes to files this integration updates:
$(printf '%s\n' "$overlap" | sed 's/^/       /')
   Commit or stash those there first — unrelated changes are fine and will be left untouched."
fi

if [ "$(git rev-parse master)" = "$(git rev-parse "$branch")" ]; then
  note "master already equals $branch ($(git rev-parse --short master)) — nothing to integrate"
  exit 0
fi

# 1. Back up the current tip (a recovery point if anything goes wrong).
backup="backup/${branch//\//-}-$(date +%Y%m%d-%H%M%S)"
git branch "$backup"
note "backup branch: $backup -> $(git rev-parse --short "$branch")"

# 2. Rebase onto master (a no-op when master is already our ancestor).
if git merge-base --is-ancestor master "$branch"; then
  note "master is already an ancestor — no rebase needed"
else
  note "rebasing $branch onto master…"
  if ! git rebase master; then
    git rebase --abort || true
    die "rebase hit conflicts — aborted (tree restored). Resolve manually:
       git rebase master   # fix conflicts, git rebase --continue
   then re-run. Your pre-rebase tip is on $backup."
  fi
fi

# 3. Re-verify: the rebase replayed onto master's newer code, so a clean textual rebase can still
#    break semantically.
if [ -n "$VERIFY" ] && [ "$VERIFY" != "true" ]; then
  note "verifying after rebase: $VERIFY"
  read -ra verify_cmd <<<"$VERIFY"
  if ! "${verify_cmd[@]}"; then
    die "post-rebase verification failed ($VERIFY) — NOT fast-forwarding master.
   The branch is rebased; its pre-rebase tip is on $backup."
  fi
else
  note "verification skipped (VERIFY='$VERIFY')"
fi

# 4. Fast-forward master in its own worktree (only reachable if it is now an ancestor).
git merge-base --is-ancestor master "$branch" \
  || die "master is not an ancestor after rebase — refusing to force (unexpected state)"
note "fast-forwarding master in $master_wt…"
git -C "$master_wt" merge --ff-only "$branch"

note "master is now at $(git -C "$master_wt" rev-parse --short master) (== $branch)."
note "Not pushed (origin is outward-facing) — push manually if intended. Backup kept: $backup"
