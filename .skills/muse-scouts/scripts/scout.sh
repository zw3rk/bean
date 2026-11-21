#!/bin/sh
# scout.sh <prompt-file> — one read-only muse scout; env: MUSE_REPO, MUSE_LOGDIR
set -eu
f=${1:?usage: scout.sh <prompt-file> (env MUSE_REPO, MUSE_LOGDIR)}
: "${MUSE_REPO:?set MUSE_REPO} ${MUSE_LOGDIR:?set MUSE_LOGDIR}"
stem=$(basename "$f" .md)

if muse exec \
  --model "${MUSE_MODEL:-muse-spark-1.3}" \
  --contributor-mode "${MUSE_CONTRIB:-on}" \
  --reasoning-effort "${MUSE_EFFORT:-high}" \
  --trust-workspace --yolo --worktree off \
  --workspace "$MUSE_REPO" \
  --prompt-file "$f" --json >"$MUSE_LOGDIR/$stem.log" 2>&1; then
  echo "OK   $stem"
else
  rc=$?
  echo "FAIL $stem (exit $rc)"
  exit "$rc"
fi
