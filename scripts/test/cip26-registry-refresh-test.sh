#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

make_repo() {
  local repo="$1"
  mkdir -p "$repo/mappings"
  printf '{"subject":"abcd","ticker":{"value":"ABCD"}}\n' >"$repo/mappings/abcd.json"
  git -C "$repo" init --quiet
  git -C "$repo" config user.email test@example.invalid
  git -C "$repo" config user.name test
  git -C "$repo" add mappings/abcd.json
  git -C "$repo" commit --quiet -m init
}

repo="$TMP/registry"
make_repo "$repo"

mirror="$TMP/mirror"
repo_url="file://$repo"
"$ROOT/scripts/cip26-registry-refresh.sh" "$mirror" --repo="$repo_url" --ref=HEAD >"$TMP/cip26-refresh.out"

test -f "$mirror/mappings/abcd.json"
test -f "$mirror/source.properties"
grep -F 'ticker' "$mirror/mappings/abcd.json" >/dev/null
grep -F "repo=$repo_url" "$mirror/source.properties" >/dev/null
grep -F 'ref=HEAD' "$mirror/source.properties" >/dev/null
grep -F 'mapping_count=1' "$mirror/source.properties" >/dev/null
grep -F "cip26_dir=$mirror/mappings" "$mirror/source.properties" >/dev/null

bad="$TMP/bad-registry"
mkdir -p "$bad/not-mappings"
git -C "$bad" init --quiet
git -C "$bad" config user.email test@example.invalid
git -C "$bad" config user.name test
printf 'x\n' >"$bad/not-mappings/file"
git -C "$bad" add not-mappings/file
git -C "$bad" commit --quiet -m init

if "$ROOT/scripts/cip26-registry-refresh.sh" "$TMP/bad-mirror" --repo="file://$bad" --ref=HEAD >/dev/null 2>&1; then
  echo "expected missing mappings directory to fail" >&2
  exit 1
fi

echo "✓ cip26-registry-refresh smoke"
