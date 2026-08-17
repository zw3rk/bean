#!/usr/bin/env bash
# Fixtures for scripts/secret-scan.sh (`make secret-scan`): gitleaks was provisioned in
# flake.nix but run by nothing, and .gitleaksignore.sha256 had zero consumers. Proves, on a
# throwaway fixture repo (never the real tree):
#   - a genuinely clean tree passes
#   - a finding with a correctly recorded digest (--write-digests, then verify) passes
#   - DRIFT — the allow-listed content changes but the digest is left stale — is rejected
#   - a finding with no .gitleaksignore entry at all is rejected as new/unreviewed
#
# Requires gitleaks/jq on PATH — like the other Gradle/JVM-dependent fixtures in this
# directory, this runs inside `nix develop`.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
SCANNER_SRC="$ROOT/scripts/secret-scan.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-secret-scan-check.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
fails=0

note_pass() { printf '  \xe2\x9c\x93 %s\n' "$1"; }
note_fail() { printf '  \xe2\x9c\x97 %s\n' "$1"; fails=$((fails + 1)); }

for tool in gitleaks jq shasum; do
  command -v "$tool" >/dev/null 2>&1 || {
    printf 'SKIP: secret-scan-test requires %s on PATH (run inside `nix develop`)\n' "$tool"
    exit 0
  }
done
[ -x "$SCANNER_SRC" ] || { printf 'FAIL: missing scanner %s\n' "$SCANNER_SRC" >&2; exit 1; }

new_fixture_repo() {
  local dir=$1
  rm -rf "$dir"
  mkdir -p "$dir/scripts" "$dir/src"
  cp "$SCANNER_SRC" "$dir/scripts/secret-scan.sh"
  chmod +x "$dir/scripts/secret-scan.sh"
  git -C "$dir" init -q
  git -C "$dir" config user.email fixture@example.invalid
  git -C "$dir" config user.name fixture
}

commit_all() {
  git -C "$1" add -A
  git -C "$1" commit -q -m fixture >/dev/null
}

# Assembled from parts at runtime, deliberately. A single literal here is itself a
# gitleaks finding in a tracked file, so this fixture would fail the very gate it exercises
# — and allow-listing it would add a permanent .gitleaksignore row for a value that is not a
# secret, growing the exception surface the gate exists to keep small.
synthetic_head='AKIA'
synthetic_tail='1234567890ABCD1234EFGH5678IJKL9012MNOP'
FAKE_KEY="${synthetic_head}${synthetic_tail}"

# 1) POSITIVE: nothing gitleaks-worthy anywhere -> PASS. (.gitleaksignore/.sha256 must still
#    exist — secret-scan.sh requires them, empty allow-list is fine.)
repo="$TMP/clean"
new_fixture_repo "$repo"
printf 'nothing interesting here\n' >"$repo/src/plain.txt"
: >"$repo/.gitleaksignore"
printf 'fingerprint\tsha256\n' >"$repo/.gitleaksignore.sha256"
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/secret-scan.sh 2>&1); then
  note_pass "clean tree with no findings passes"
else
  note_fail "clean tree should pass but failed: $out"
fi

# 2) POSITIVE: a real finding, reviewed and recorded via --write-digests -> PASS.
repo="$TMP/reviewed"
new_fixture_repo "$repo"
cat >"$repo/src/config.json" <<EOF
{
  "apiKey": "$FAKE_KEY"
}
EOF
: >"$repo/.gitleaksignore"
printf 'fingerprint\tsha256\n' >"$repo/.gitleaksignore.sha256"
commit_all "$repo"
printf 'src/config.json:generic-api-key:2\n' >>"$repo/.gitleaksignore"
if out=$(cd "$repo" && ./scripts/secret-scan.sh --write-digests 2>&1); then
  note_pass "--write-digests records a reviewed finding"
else
  note_fail "--write-digests should succeed but failed: $out"
fi
if out=$(cd "$repo" && ./scripts/secret-scan.sh 2>&1); then
  note_pass "a reviewed, correctly digested finding passes verification"
else
  note_fail "reviewed finding should pass verification but failed: $out"
fi

# 3) THE REGRESSION CASE — DRIFT: the allow-listed content changes underneath a stale digest.
#    The allow-list still names the same file:rule:line, but the secret value is different now
#    — this must be REJECTED, not silently passed through on fingerprint match alone.
sed -i.bak "s/$FAKE_KEY/AKIA9876543210ZYXWVUTSRQPONMLKJIHGFEDCBA/" "$repo/src/config.json"
rm -f "$repo/src/config.json.bak"
git -C "$repo" add -A
git -C "$repo" commit -q -m "rotate key" >/dev/null
if out=$(cd "$repo" && ./scripts/secret-scan.sh 2>&1); then
  note_fail "drifted allow-list entry should be REJECTED but passed"
elif [[ "$out" == *"DRIFTED"* ]]; then
  note_pass "drifted allow-list entry (content changed, digest stale) is rejected"
else
  note_fail "rejected but without the expected 'DRIFTED' message: $out"
fi

# 4) NEGATIVE: a finding with no .gitleaksignore entry at all -> REJECTED as new/unreviewed.
repo="$TMP/unreviewed"
new_fixture_repo "$repo"
cat >"$repo/src/config.json" <<EOF
{
  "apiKey": "$FAKE_KEY"
}
EOF
: >"$repo/.gitleaksignore"
printf 'fingerprint\tsha256\n' >"$repo/.gitleaksignore.sha256"
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/secret-scan.sh 2>&1); then
  note_fail "unreviewed finding should be REJECTED but passed"
elif [[ "$out" == *"NEW/UNREVIEWED"* ]]; then
  note_pass "a finding with no allow-list entry is rejected as new/unreviewed"
else
  note_fail "rejected but without the expected 'NEW/UNREVIEWED' message: $out"
fi

if [ "$fails" -ne 0 ]; then
  printf 'FAIL: secret-scan self-test: %d failure(s)\n' "$fails" >&2
  exit 1
fi
printf 'PASS: secret-scan.sh fixtures\n'
