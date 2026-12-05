#!/bin/sh
# dispatch.sh <goal-stem> — run a muse-spark contributor worker on a goal in a fresh worktree
set -eu

stem="${1:?usage: dispatch.sh <goal-stem> [overrides via MUSE_MODEL/MUSE_CONTRIB/MUSE_EFFORT/MUSE_BASE]}"
root=$(git rev-parse --show-toplevel)
goal="$root/goals/remediation/$stem.goal"
[ -f "$goal" ] || { echo "no such goal: $goal" >&2; exit 2; }

logdir="$root/goals/remediation/.logs"
mkdir -p "$logdir"

# muse-spark-1.3 is the only working provider model id (muse-spark-contrib 404s at
# stream time, redeye 2026-11-21); --trust-workspace or AGENTS.md/skills are skipped;
# --yolo clears headless approval/sandbox; --parallel-tool-calls per ~/.config/ai/AGENTS.md.
muse exec \
  --model "${MUSE_MODEL:-muse-spark-1.3}" \
  --contributor-mode "${MUSE_CONTRIB:-on}" \
  --reasoning-effort "${MUSE_EFFORT:-high}" \
  --trust-workspace --yolo --parallel-tool-calls \
  --workspace "$root" \
  --worktree create \
  --worktree-base "${MUSE_BASE:-master}" \
  --prompt-file "$goal" \
  --json >"$logdir/$stem.log" 2>&1
