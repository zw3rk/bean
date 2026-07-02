#!/usr/bin/env bash
# Rule 17 — worktree/branch hygiene: prevent branch sprawl (CLAUDE.md §Worktree & branch hygiene).
#
# Classifies every local branch as:
#   DEAD      — work absorbed into master (or the leios-m8 line): 0 commits ahead of master,
#               OR its tip commit SUBJECT appears in `git log master`/`git log leios-m8`.
#               Rebase/cherry-pick re-hashes commits, so we match by SUBJECT, not hash — raw
#               ahead-counts and `git cherry` OVER-report uniqueness after a rebase.
#   KEEP      — tip in NEITHER line ⇒ genuine unmerged work; a human must review before deleting.
#   PROTECTED — master, the leios-m8 line, the current branch, or a worktree that is the main
#               tree / detached (build tree) / running a live process / dirty / under a scratch
#               (temp) path (a concurrent session).
#
# Dry-run by default (report only). Pass --apply to prune the DEAD set — every branch is
# SHA-backed first, so each deletion is reversible via `git branch <name> <sha>` within the
# git gc window.
#
#   ./scripts/prune-worktrees.sh          # dry-run report (safe)
#   ./scripts/prune-worktrees.sh --apply  # prune the provably-dead set
set -euo pipefail

apply=0
case "${1:-}" in
  --apply)      apply=1 ;;
  ""|--dry-run) apply=0 ;;
  *) echo "usage: $0 [--apply|--dry-run]" >&2; exit 2 ;;
esac

main="${MAIN_BRANCH:-master}"
root="$(git rev-parse --show-toplevel)"
current="$(git symbolic-ref --short -q HEAD || echo '(detached)')"

subjects="$(mktemp)"; wtinfo="$(mktemp)"
deadlist="$(mktemp)"; keeplist="$(mktemp)"; protlist="$(mktemp)"
trap 'rm -f "$subjects" "$wtinfo" "$deadlist" "$keeplist" "$protlist"' EXIT

# --- the "done" set: subjects of every commit already on master + the leios-m8 line ---
git log "$main" --format='%s' > "$subjects"
if git show-ref --verify --quiet "refs/heads/leios-m8"; then
  git log leios-m8 --format='%s' >> "$subjects"
fi

# --- branch -> worktree path map (blank branch ⇒ detached worktree, ignored below) ---
git worktree list --porcelain | awk '
  /^worktree /{wt=$2; br=""}
  /^branch /{sub(/^refs\/heads\//,"",$2); br=$2}
  /^$/{ if (wt!="") print br"\t"wt; wt="" }
  END{ if (wt!="") print br"\t"wt }
' > "$wtinfo"

# --- classify every local branch ---
while IFS= read -r br; do
  [ -z "$br" ] && continue

  # protected refs: master, the leios-m8 line, the branch we are standing on
  if [ "$br" = "$main" ] || [ "$br" = "leios-m8" ] || [ "$br" = "$current" ]; then
    printf '%s\t%s\n' "$br" "master / leios-m8 line / current HEAD" >> "$protlist"
    continue
  fi

  wt="$(awk -v b="$br" -F'\t' '$1==b{print $2; exit}' "$wtinfo")"

  # worktree-based protection (never nuke live / dirty / scratch / main trees)
  if [ -n "$wt" ]; then
    case "$wt" in
      /tmp/*|/private/tmp/*|*/scratchpad/*)
        printf '%s\t%s\n' "$br" "scratch/concurrent worktree ($wt)" >> "$protlist"; continue ;;
    esac
    if [ "$wt" = "$root" ]; then
      printf '%s\t%s\n' "$br" "main worktree" >> "$protlist"; continue
    fi
    if pgrep -f "$wt" >/dev/null 2>&1; then
      printf '%s\t%s\n' "$br" "live process in $wt" >> "$protlist"; continue
    fi
    if [ -n "$(git -C "$wt" status --porcelain --untracked-files=no 2>/dev/null)" ]; then
      printf '%s\t%s\n' "$br" "dirty worktree ($wt)" >> "$protlist"; continue
    fi
  fi

  # dead iff fully absorbed: 0 ahead of master, or tip subject already on master/leios-m8
  ahead="$(git rev-list --count "$main..$br" 2>/dev/null || echo 0)"
  tip="$(git log -1 --format='%s' "$br")"
  if [ "$ahead" = "0" ] || grep -Fxq "$tip" "$subjects"; then
    printf '%s\t%s\t%s\n' "$(git rev-parse "$br")" "$br" "$wt" >> "$deadlist"
  else
    printf '%s\t+%s\t%s\n' "$br" "$ahead" "${wt:-(no worktree)}" >> "$keeplist"
  fi
done < <(git for-each-ref --format='%(refname:short)' refs/heads/)

# --- report ---
echo "── PROTECTED (never touched) ──────────────────────────────────"
sort "$protlist" | awk -F'\t' '{printf "  %-42s %s\n",$1,$2}'
echo
echo "── KEEP: genuine unmerged work — investigate before deleting ──"
if [ -s "$keeplist" ]; then
  sort "$keeplist" | awk -F'\t' '{printf "  %-42s %-6s %s\n",$1,$2,$3}'
else echo "  (none)"; fi
echo
echo "── DEAD: absorbed into $main/leios-m8 — prunable ──────────────"
if [ -s "$deadlist" ]; then
  awk -F'\t' '{printf "  %-42s %s\n",$2,($3==""?"(no worktree)":$3)}' "$deadlist"
else echo "  (none)"; fi

n="$(wc -l < "$deadlist" | tr -d ' ')"
echo
if [ "$apply" = "0" ]; then
  echo "DRY-RUN: $n dead branch(es). Review the list, then re-run with --apply to prune."
  echo "Tip: a clean, absorbed worktree you still use actively will show as DEAD — skip it by keeping it dirty or just don't --apply blindly."
  exit 0
fi

[ "$n" = "0" ] && { echo "Nothing to prune."; exit 0; }

backup="${TMPDIR:-/tmp}/bean-prune-backup-$(date -u +%Y%m%dT%H%M%SZ).txt"
cp "$deadlist" "$backup"
echo "SHA backup: $backup  (recover any via: git branch <name> <sha>)"
while IFS=$'\t' read -r _sha br wt; do
  if [ -n "$wt" ]; then
    git worktree remove --force "$wt" 2>/dev/null || true
    # a build artifact often trips a transient permission error, but git has de-registered anyway
    if [ -d "$wt" ]; then chmod -R u+w "$wt" 2>/dev/null || true; rm -rf "$wt"; fi
  fi
  git branch -d "$br" 2>/dev/null || git branch -D "$br" 2>/dev/null || echo "  !! branch delete FAILED: $br"
done < "$deadlist"
git worktree prune
echo "Pruned $n branch(es)/worktree(s)."
