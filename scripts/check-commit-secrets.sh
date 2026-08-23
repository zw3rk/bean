#!/usr/bin/env bash
#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# COMMIT-TIME secret gate (AR4-05): scan the STAGED changes for the same blocking credential shapes
# the push gate refuses, so a secret is caught the moment it is committed — not only at push, and
# not only on the tree at HEAD (which `make secret-scan` reads, where a just-removed value is already
# gone). Complements check-push-secrets.sh (range scan) and secret-scan.sh (tree scan): this is the
# earliest of the three.
#
# Scope + limits are identical to the push gate and stated there: it binds the client only
# (`git commit --no-verify` skips it; a hook-less clone has nothing to skip), the block list is the
# shared BLOCKING_RULES, and rotating the PoolTool key + a server-side rule remain the only
# client-independent controls. This adds the missing commit-time layer; it is not a new guarantee.
set -euo pipefail

ROOT=$(git rev-parse --show-toplevel)
CONFIG="$ROOT/.gitleaks.toml"

# The shared block list — kept in one place (the push gate), sourced here so the two never drift.
BLOCKING_RULES=$(sed -n 's/^BLOCKING_RULES="\(.*\)"$/\1/p' "$ROOT/scripts/check-push-secrets.sh")
[[ -n "$BLOCKING_RULES" ]] || {
  printf 'COMMIT_SECRET_GATE: could not read BLOCKING_RULES — refusing to vouch for the commit\n' >&2
  exit 1
}

# Absent tooling must not read as clean on a gate whose whole job is to stop one accident.
for tool in gitleaks jq; do
  command -v "$tool" >/dev/null 2>&1 || {
    printf 'COMMIT_SECRET_GATE: %s not on PATH — run commits inside `nix develop`\n' "$tool" >&2
    exit 1
  }
done
[[ -f "$CONFIG" ]] || {
  printf 'COMMIT_SECRET_GATE: missing %s — refusing to scan with the default ruleset alone\n' "$CONFIG" >&2
  exit 1
}

report=$(mktemp)
trap 'rm -f "$report"' EXIT

set +e
gitleaks protect --staged --no-banner --config "$CONFIG" \
  --report-format json --report-path "$report" >/dev/null 2>&1
status=$?
set -e
case "$status" in
  0 | 1) ;;
  *)
    printf 'COMMIT_SECRET_GATE: gitleaks exited %s scanning the staged diff — hard error\n' "$status" >&2
    exit 1
    ;;
esac

blocking=$(jq -r --arg rules "$BLOCKING_RULES" '
    ($rules | split(" ")) as $b
    | [ .[] | select(.RuleID as $r | $b | index($r)) ]
    | (.[] | "✗ \(.RuleID) in \(.File)"), "COUNT\t\(length)"
  ' "$report" 2>/dev/null) || {
  printf 'COMMIT_SECRET_GATE: could not parse the gitleaks report — refusing to assume clean\n' >&2
  exit 1
}

count=0
while IFS=$'\t' read -r tag n; do
  case "$tag" in
    COUNT) count=$n ;;
    *) [[ -n "$tag" ]] && printf '%s\n' "$tag" >&2 ;;
  esac
done < <(printf '%s\n' "$blocking")

if ((count > 0)); then
  printf 'COMMIT_SECRET_GATE_FAILED: %d blocking credential shape(s) in the staged diff.\n' "$count" >&2
  printf '  Unstage them; do NOT use --no-verify. (override: BEAN_ALLOW_SECRET_COMMIT=1)\n' >&2
  [[ "${BEAN_ALLOW_SECRET_COMMIT:-}" == "1" ]] || exit 1
  printf '  BEAN_ALLOW_SECRET_COMMIT=1 set — proceeding despite the finding.\n' >&2
fi
