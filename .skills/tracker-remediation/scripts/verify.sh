#!/bin/sh
# verify.sh <goal-stem> <worktree> [base-ref] — mechanical gate + read-only astra review of a worker branch
#
# Mechanical gate (fail-fast, before any review): house commit identity,
# no attribution trailers (scripts/check-commit-trailers.sh pattern, scoped
# to the range), and no edits under test/propertyTest/integrationTest/conformance
# sources. Then the tracker snapshot deltas are embedded and the whole bundle is
# streamed to codex (astra, read-only).
set -eu

stem="${1:?usage: verify.sh <goal-stem> <worktree> [base-ref]}"
worktree="${2:?usage: verify.sh <goal-stem> <worktree> [base-ref]}"
base="${3:-master}"
root=$(git rev-parse --show-toplevel)
goal="$root/goals/remediation/$stem.goal"
[ -f "$goal" ] || { echo "no such goal: $goal" >&2; exit 2; }
[ -d "$worktree" ] || { echo "no such worktree: $worktree" >&2; exit 2; }

range="$base...HEAD"
fail=0

# Mechanical 1: author AND committer of every commit in the range is the house identity.
bad_id=$(git -C "$worktree" log --format='%an <%ae>%n%cn <%ce>' "$range" \
  | sort -u | grep -vxF 'Moritz Angermann <moritz@zw3rk.com>' || true)
if [ -n "$bad_id" ]; then
  echo "MECHANICAL FAIL: non-house commit author/committer in range:" >&2
  printf '%s\n' "$bad_id" >&2
  fail=1
fi

# Mechanical 2: no attribution trailers (same pattern scripts/check-commit-trailers.sh refuses).
bad_tr=$(git -C "$worktree" log --format=%B "$range" \
  | grep -niE '^(Co-authored-by|Signed-off-by)[[:space:]]*:|Generated[[:space:]]+(with|by)|Co-authored|🤖' || true)
if [ -n "$bad_tr" ]; then
  echo "MECHANICAL FAIL: banned trailer(s) in commit messages:" >&2
  printf '%s\n' "$bad_tr" >&2
  fail=1
fi

# Mechanical 3: tests and conformance fixtures are data — the worker diff touches none.
test_edits=$(git -C "$worktree" diff --name-only "$range" -- \
  '**/src/test/**' '**/src/propertyTest/**' '**/src/integrationTest/**' '**/conformance/**' || true)
if [ -n "$test_edits" ]; then
  echo "MECHANICAL FAIL: worker edited test/fixture paths:" >&2
  printf '%s\n' "$test_edits" >&2
  fail=1
fi

[ "$fail" -eq 0 ] || exit 1

prompt="$root/goals/remediation/.logs/$stem.review.md"
{
  cat "$root/.skills/tracker-remediation/references/verifier-prompt.md"
  printf '\n--- GOAL FILE (%s.goal) ---\n\n' "$stem"
  cat "$goal"
  printf '\n--- COMMITS (%s...HEAD in %s) ---\n\n' "$base" "$worktree"
  git -C "$worktree" log --oneline "$range"
  printf '\n--- FULL DIFF (for your reading; verify against the worktree files) ---\n\n'
  git -C "$worktree" diff --stat "$range"
  printf '\n--- MECHANICAL GATE (already green) ---\n\n'
  printf 'commit identity: %s\n' \
    "$(git -C "$worktree" log --format='%an <%ae>%n%cn <%ce>' "$range" | sort -u | tr '\n' ';')"
  printf 'test/fixture diff: empty\n'
  printf '\n--- TRACKER DELTAS (pre-dispatch snapshot vs now, repo root) ---\n\n'
  snap="$root/goals/remediation/.logs/$stem.pre"
  if [ -d "$snap" ]; then
    for f in DEFECTS.md DEFECTS.done.md TODO.md; do
      if [ -f "$snap/$f" ]; then
        printf '===== %s =====\n' "$f"
        diff -u "$snap/$f" "$root/$f" || true
      fi
    done
  else
    printf 'no pre-dispatch snapshot at %s — flip exactness cannot be diffed; check it manually\n' "$snap"
  fi
} >"$prompt"

cd "$worktree"
# gpt-6-astra is pinned explicitly per ~/.config/ai/AGENTS.md so codex config
# defaults cannot override it; ASTRA_MODEL overrides locally if ever needed.
exec codex exec -m "${ASTRA_MODEL:-gpt-6-astra}" -s read-only - <"$prompt"
