#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# deploy.sh [host] — ship the git-tracked darwin-2 ops scripts to the producer box
# and tag the deploy. NEVER hand-edit scripts on the box: edit here, commit, run this.
# Ships scripts only — it does NOT restart or load anything (those are manual + verified).
# ─────────────────────────────────────────────────────────────────────────────
set -euo pipefail
HOST="${1:-darwin-2}"
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"

# Deploy ONLY committed scripts — a dirty ops/darwin-2 tree means untracked drift.
if [ -n "$(git -C "$REPO" status --porcelain -- ops/darwin-2)" ]; then
  echo "✗ ops/darwin-2 has uncommitted changes — commit before deploying (no live drift)."
  git -C "$REPO" status --porcelain -- ops/darwin-2
  exit 1
fi

echo "→ $HOST:~/bean/  (bean-node.sh, bean-supervise.sh)"
rsync -a "$HERE/bean-node.sh" "$HERE/bean-supervise.sh" "$HOST:bean/"
echo "→ $HOST:~/bean/leios/  (leios-supervisor.sh)"
rsync -a "$HERE/leios-supervisor.sh" "$HOST:bean/leios/"
echo "→ $HOST:~/Library/LaunchAgents/  (com.bean.producer-supervisor.plist)"
rsync -a "$HERE/com.bean.producer-supervisor.plist" "$HOST:Library/LaunchAgents/"
ssh "$HOST" 'chmod +x ~/bean/bean-node.sh ~/bean/bean-supervise.sh ~/bean/leios/leios-supervisor.sh'

SHA="$(git -C "$REPO" rev-parse --short HEAD)"
TAG="darwin2-ops-$(date -u +%Y%m%dT%H%M%SZ)"
git -C "$REPO" tag -a "$TAG" -m "deploy darwin-2 ops scripts ($SHA) to $HOST"
echo "✓ deployed $SHA + tagged $TAG"
echo "next (manual, verified): ssh $HOST 'launchctl load ~/Library/LaunchAgents/com.bean.producer-supervisor.plist'"
