#!/usr/bin/env bash
# offload-db-to-cardano.sh — move a worktree's Cardano chain/db data onto the big
# Cardano volume and symlink it back, so growing chain data never fills the main
# disk (/). Safe to use across the many worktrees that share the volume:
#
#   • per-worktree target  $CARDANO_VOLUME/cardano-bean/<worktree-name>/<sub>
#     so two worktrees never clobber each other's read-write databases;
#   • idempotent — skips a sub-dir already turned into a symlink;
#   • skips a sub-dir holding no regular files (empty / already symlinked content);
#   • SAFE — refuses to move a database a running process holds open (lsof), and
#     refuses to clobber a destination that already exists (another session's
#     offload in progress).
#
# Usage:
#   bash scripts/offload-db-to-cardano.sh [WORKTREE_ROOT]   # default: this worktree
#   CARDANO_VOLUME=/Volumes/Cardano bash scripts/offload-db-to-cardano.sh
set -euo pipefail

VOL="${CARDANO_VOLUME:-/Volumes/Cardano}"
# Cardano chain/db directories (relative to a worktree root). .cache/.gradle are
# build caches, not chain data, so they are intentionally NOT offloaded.
SUBDIRS=(db node-app/db snapshots)

ROOT="${1:-$(git rev-parse --show-toplevel)}"
ROOT="$(cd "$ROOT" && pwd -P)"
NAME="$(basename "$ROOT")"
DEST_BASE="$VOL/cardano-bean/$NAME"

[ -d "$VOL" ] && [ -w "$VOL" ] || {
  echo "✗ $VOL is not a writable mounted volume" >&2
  exit 1
}

echo "Offloading $NAME  ($ROOT)"
echo "        →  $DEST_BASE"

moved=0
for sub in "${SUBDIRS[@]}"; do
  src="$ROOT/$sub"
  [ -e "$src" ] || continue
  if [ -L "$src" ]; then
    echo "  • $sub: already a symlink → $(readlink "$src")"
    continue
  fi
  [ -d "$src" ] || continue
  # Nothing to offload if there is no real data (empty, or contents are symlinks).
  if [ -z "$(find "$src" -type f -print -quit 2>/dev/null)" ]; then
    echo "  • $sub: no chain data (empty / symlinks only) — skip"
    continue
  fi
  # SAFETY: never move a database a process currently holds open.
  if [ -n "$(lsof +D "$src" 2>/dev/null)" ]; then
    echo "  ⚠ $sub: OPEN by a running process — SKIP (moving it would risk corruption)"
    continue
  fi
  # Drop stale IPC endpoints (Unix sockets / FIFOs, e.g. a node's node.socket): a cross-volume
  # mv cannot recreate special files, and the lsof check above confirmed none are in use. The
  # node regenerates its socket on start, so removing the stale one is safe and lossless.
  find "$src" \( -type s -o -type p \) -delete 2>/dev/null || true
  dest="$DEST_BASE/$sub"
  if [ -e "$dest" ]; then
    echo "  ✗ $sub: destination already exists ($dest) — SKIP (no clobber)"
    continue
  fi
  mkdir -p "$(dirname "$dest")"
  echo "  → $sub ($(du -sh "$src" | cut -f1)) → $dest"
  mv "$src" "$dest"
  ln -s "$dest" "$src"
  echo "  ✓ $sub now → $dest"
  moved=$((moved + 1))
done

echo "Done ($moved dir(s) offloaded). / free: $(df -h / | awk 'NR==2{print $4}')"
