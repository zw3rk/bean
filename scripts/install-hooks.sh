#!/usr/bin/env bash
# Symlink the project git hooks into .git/hooks (rules 7, 13, 14).
set -euo pipefail

root="$(git rev-parse --show-toplevel)"
hooks_src="$root/scripts/hooks"
hooks_dst="$root/.git/hooks"

for hook in pre-commit commit-msg pre-push; do
  chmod +x "$hooks_src/$hook"
  # Hook dir is .git/hooks, so the repo root is two levels up.
  ln -sf "../../scripts/hooks/$hook" "$hooks_dst/$hook"
done

echo "✓ installed git hooks: pre-commit, commit-msg, pre-push"
