#!/usr/bin/env bash
# One-time repository bootstrap (rules 15 & 16). Idempotent: safe to re-run.
# Commits are made separately (rule 12 — granular, meaningful commits); this
# script only handles git init, hook installation, remote creation, and push.
set -euo pipefail

repo="${1:-angerman/cardano-bean}"
branch="${2:-master}"
root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"

[ -d .git ] || git init -b "$branch"
./scripts/install-hooks.sh

if ! git remote get-url origin >/dev/null 2>&1; then
  echo "↑ creating private remote github:$repo"
  gh repo create "$repo" --private --source=. --remote=origin --disable-wiki
fi

git push -u origin "$branch"
echo "✓ repo bootstrapped: $repo ($branch)"
