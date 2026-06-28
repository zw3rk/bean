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
grep -E '^mappings_sha256=[0-9a-f]{64}$' "$mirror/source.properties" >/dev/null
grep -F "cip26_dir=$mirror/mappings" "$mirror/source.properties" >/dev/null
grep -E '^  mappings-sha256: [0-9a-f]{64}$' "$TMP/cip26-refresh.out" >/dev/null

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
test ! -e "$TMP/bad-mirror/source.properties"

bad_json="$TMP/bad-json-registry"
mkdir -p "$bad_json/mappings"
git -C "$bad_json" init --quiet
git -C "$bad_json" config user.email test@example.invalid
git -C "$bad_json" config user.name test
printf '{"subject":"abcd"\n' >"$bad_json/mappings/abcd.json"
git -C "$bad_json" add mappings/abcd.json
git -C "$bad_json" commit --quiet -m init

if "$ROOT/scripts/cip26-registry-refresh.sh" "$TMP/bad-json-mirror" --repo="file://$bad_json" --ref=HEAD >"$TMP/bad-json.out" 2>"$TMP/bad-json.err"; then
  echo "expected malformed mapping JSON to fail" >&2
  exit 1
fi
grep -F 'invalid CIP-26 mapping JSON in abcd.json' "$TMP/bad-json.err" >/dev/null
test ! -e "$TMP/bad-json-mirror/source.properties"

missing_subject="$TMP/missing-subject-registry"
mkdir -p "$missing_subject/mappings"
git -C "$missing_subject" init --quiet
git -C "$missing_subject" config user.email test@example.invalid
git -C "$missing_subject" config user.name test
printf '{"ticker":{"value":"ABCD"}}\n' >"$missing_subject/mappings/abcd.json"
git -C "$missing_subject" add mappings/abcd.json
git -C "$missing_subject" commit --quiet -m init

if "$ROOT/scripts/cip26-registry-refresh.sh" "$TMP/missing-subject-mirror" --repo="file://$missing_subject" --ref=HEAD >"$TMP/missing-subject.out" 2>"$TMP/missing-subject.err"; then
  echo "expected missing mapping subject to fail" >&2
  exit 1
fi
grep -F 'CIP-26 mapping lacks non-empty subject: abcd.json' "$TMP/missing-subject.err" >/dev/null
test ! -e "$TMP/missing-subject-mirror/source.properties"

echo "✓ cip26-registry-refresh smoke"
