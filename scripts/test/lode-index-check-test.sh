#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

repo="$TMP/repo"
mkdir -p "$repo/lode/topic"
cat >"$repo/lode/README.md" <<'EOF'
---
type: Index
title: "lode index"
---

# lode

<!-- INDEX:BEGIN -->

<!-- INDEX:END -->
EOF
cat >"$repo/lode/topic/example.md" <<'EOF'
---
type: Report
title: "Example"
---

# Example
EOF

git -C "$repo" init --quiet
git -C "$repo" config user.email test@example.invalid
git -C "$repo" config user.name test
git -C "$repo" add lode/README.md lode/topic/example.md
(
  cd "$repo"
  "$ROOT/scripts/lode-index.sh" >"$TMP/generate.out"
)
git -C "$repo" add lode/README.md lode/index.md lode/topic/index.md

(
  cd "$repo"
  "$ROOT/scripts/lode-index.sh" --check >"$TMP/fresh.out"
)
grep -F 'lode index fresh' "$TMP/fresh.out" >/dev/null

cp "$repo/lode/README.md" "$TMP/readme.before"
awk '
  $0=="<!-- INDEX:END -->" { print "- stale entry" }
  { print }
' "$TMP/readme.before" >"$repo/lode/README.md"
if (
  cd "$repo"
  "$ROOT/scripts/lode-index.sh" --check >"$TMP/stale-readme.out" 2>"$TMP/stale-readme.err"
); then
  echo "expected stale README index to fail" >&2
  exit 1
fi
grep -F 'stale lode index: lode/README.md differs' "$TMP/stale-readme.err" >/dev/null
grep -F 'lode index stale:' "$TMP/stale-readme.err" >/dev/null
grep -F -- '- stale entry' "$repo/lode/README.md" >/dev/null
cp "$TMP/readme.before" "$repo/lode/README.md"

cp "$repo/lode/topic/index.md" "$TMP/topic-index.before"
sed 's/Example/Stale Example/' "$TMP/topic-index.before" >"$repo/lode/topic/index.md"
if (
  cd "$repo"
  "$ROOT/scripts/lode-index.sh" --check >"$TMP/stale-topic.out" 2>"$TMP/stale-topic.err"
); then
  echo "expected stale per-directory index to fail" >&2
  exit 1
fi
grep -F 'stale lode index: lode/topic/index.md differs' "$TMP/stale-topic.err" >/dev/null
grep -F 'Stale Example' "$repo/lode/topic/index.md" >/dev/null

(
  cd "$repo"
  "$ROOT/scripts/lode-index.sh" >"$TMP/regenerate.out"
  "$ROOT/scripts/lode-index.sh" --check >"$TMP/refreshed.out"
)
grep -F 'lode index refreshed' "$TMP/regenerate.out" >/dev/null
grep -F 'lode index fresh' "$TMP/refreshed.out" >/dev/null

echo "✓ lode-index check smoke"
