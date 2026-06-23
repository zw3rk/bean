#!/usr/bin/env bash
# Safely delete DEAD local branches — labels whose content is already on master,
# left behind by the worktree-per-task workflow. A branch is deletable only when,
# recomputed live at run time, it is BOTH:
#   1. merged into master (an ancestor) OR patch-redundant (`git cherry` shows 0
#      commits with no equivalent already in master), AND
#   2. not checked out in any worktree, AND
#   3. not on the protected list.
# Anything with unique, un-landed commits is kept — so in-flight work and the
# unique-patch safety-net backups are never touched.
#
# master is protected five ways: it is on the protect list; it is the merge
# baseline; it is always checked out in the primary worktree (so the worktree scan
# protects it too); a hard guard in the delete loop refuses it; and `git branch
# -d/-D` itself refuses to delete a branch checked out in any worktree. There is no
# code path that deletes it.
#
# LOCAL ONLY: this never contacts a remote — no fetch, no push, no force-push. It
# only removes local branch *labels*; the commits remain reachable from master.
#
# Usage:  scripts/prune-branches.sh [--force] [--no-backups] [--base <branch>]
#   --force/-f     actually delete (default is a DRY RUN that only prints).
#   --no-backups   leave backup/* alone (default: prune redundant backups too).
#   --base <b>     measure merged/redundant against <b> (default: master).
set -euo pipefail

dry=1
include_backups=1
base="master"
while [ $# -gt 0 ]; do
  case "$1" in
    --force | -f) dry=0 ;;
    --no-backups) include_backups=0 ;;
    --base) shift; base="${1:?--base needs a branch}" ;;
    -h | --help) grep '^#' "$0" | sed '1d; s/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done

git show-ref --verify --quiet "refs/heads/$base" ||
  { echo "no '$base' branch — aborting" >&2; exit 1; }

# Protected names: never-delete branches + every branch checked out in ANY worktree.
# Kept as a newline-delimited string (portable; no bash-4 associative arrays needed).
protected=$(printf '%s\n' master main develop "$base")
while IFS= read -r line; do
  case "$line" in
    *"["*"]"*) b="${line##*\[}"; b="${b%\]}"; protected+=$'\n'"$b" ;;
  esac
done < <(git worktree list)

is_protected() { printf '%s\n' "$protected" | grep -qxF -- "$1"; }

merged=""        # newline-delimited: branches that are ancestors of base
redundant=""     # newline-delimited: branches whose every commit is already in base
n_unique=0
n_protected=0
while IFS= read -r b; do
  case "$b" in
    backup/*) [ "$include_backups" -eq 1 ] || continue ;;
  esac
  if is_protected "$b"; then n_protected=$((n_protected + 1)); continue; fi
  if git merge-base --is-ancestor "$b" "$base" 2>/dev/null; then
    merged+="$b"$'\n'
  elif [ "$(git cherry "$base" "$b" 2>/dev/null | grep -c '^+' || true)" -eq 0 ]; then
    redundant+="$b"$'\n'
  else
    n_unique=$((n_unique + 1))
  fi
done < <(git for-each-ref --format='%(refname:short)' refs/heads)

n_merged=$(printf '%s' "$merged" | grep -c . || true)
n_redundant=$(printf '%s' "$redundant" | grep -c . || true)
total=$((n_merged + n_redundant))

echo "Baseline: $base ($(git rev-parse --short "$base"))   mode: $([ "$dry" -eq 1 ] && echo DRY-RUN || echo DELETE)"
echo "Protected: master/main + $n_protected worktree/other · kept $n_unique with unique work · $total dead to prune"
echo
echo "── $n_merged merged into $base (git branch -d) ──"
printf '%s' "$merged" | sed 's/^/  /'
echo
echo "── $n_redundant patch-redundant, content in $base (git branch -D) ──"
printf '%s' "$redundant" | sed 's/^/  /'

if [ "$dry" -eq 1 ]; then
  echo
  echo "DRY RUN — nothing deleted. Re-run with --force to remove the $total branch(es) above."
  exit 0
fi

echo
deleted=0
del() { # $1 = branch, $2 = git-branch flag (-d|-D)
  is_protected "$1" && { echo "REFUSING protected $1"; return; }  # defense in depth
  git branch "$2" "$1" && deleted=$((deleted + 1)) || echo "  (git refused $1 — left in place)"
}
while IFS= read -r b; do [ -n "$b" ] && del "$b" -d; done < <(printf '%s' "$merged")
while IFS= read -r b; do [ -n "$b" ] && del "$b" -D; done < <(printf '%s' "$redundant")
echo
echo "Deleted $deleted local branch label(s). Remote untouched."
