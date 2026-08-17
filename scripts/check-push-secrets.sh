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
# Refuse to PUSH commits whose history carries a credential (catalogue S-2).
#
# Why this exists, and why it is a push gate rather than a tree gate. The owner has decided NOT to
# rotate the exposed PoolTool API key. That is a legitimate call — the key was never published, and
# measurement backs that up: it was introduced on 2026-07-20, four days AFTER the last push to
# `origin`, so no commit that carries it is reachable from `origin/master`.
#
# But it makes one specific accident catastrophic and easy. `make secret-scan` only ever looks at the
# tracked tree at HEAD, where the value is gone, so it is green and stays green. Meanwhile the value
# is still sitting in local history INSIDE the range a plain `git push` would send. So the single
# command most likely to be run next is also the one that publishes a live credential, and every
# existing gate says the repository is clean.
#
# This closes that gap: it scans the COMMIT RANGE being pushed, not the tree, and fails the push.
#
# Scope, deliberately narrow. Only rules named in BLOCKING_RULES fail a push. A history scan also
# reports the long-known benign findings (test genesis fixtures, an all-zeros key constant) whose
# .gitleaksignore rows cannot match here, because those fingerprints are tree-mode
# (`file:rule:line`) while git-mode fingerprints carry a commit. Blocking on those would fire on
# every push, and a gate that always fires gets switched off — which would take the real protection
# with it. So the block list names the credential shapes that must never reach a remote, and
# everything else is reported for information.
#
# Usage: scripts/check-push-secrets.sh <remote-name> [<remote-url>]   (reads git's pre-push stdin)
#        scripts/check-push-secrets.sh --range <git-range>            (direct, for tests)
set -euo pipefail

# Rules that must never reach a remote. `uuid-api-key-in-context` is the PoolTool key's shape and is
# context-gated (a UUID beside pooltool/api-key/token wording), so it does not fire on the genesis
# fixtures the way a bare-UUID rule would.
BLOCKING_RULES="uuid-api-key-in-context"

ROOT=$(git rev-parse --show-toplevel)
CONFIG="$ROOT/.gitleaks.toml"

fail() {
  printf 'PUSH_SECRET_GATE_FAILED: %s\n' "$1" >&2
  exit 1
}

# Absent tooling must not read as "clean" on a gate whose whole job is to stop one specific accident.
# Run pushes from inside `nix develop`, where both are provisioned.
for tool in gitleaks jq; do
  command -v "$tool" >/dev/null 2>&1 \
    || fail "$tool not on PATH — cannot vouch for the pushed range (run inside \`nix develop\`)"
done
[[ -f "$CONFIG" ]] || fail "missing $CONFIG — refusing to scan with the default ruleset alone"

ranges=()
if [[ ${1:-} == "--range" ]]; then
  [[ -n ${2:-} ]] || fail "--range needs a git range"
  ranges+=("$2")
else
  # git's pre-push protocol: "<local ref> <local sha> <remote ref> <remote sha>" per line.
  ZERO=$(git hash-object --stdin </dev/null | tr '0-9a-f' '0')
  while read -r _local_ref local_sha _remote_ref remote_sha; do
    [[ -n "${local_sha:-}" ]] || continue
    if [[ "$local_sha" == "$ZERO" ]]; then
      continue # a branch deletion pushes no objects
    fi
    if [[ "${remote_sha:-$ZERO}" == "$ZERO" ]]; then
      # A ref the remote does not have yet: everything reachable from it is being published, minus
      # whatever the remote already holds. `--not --remotes` keeps this from rescanning all history
      # on every new branch while still covering every object the remote would newly receive.
      ranges+=("$local_sha --not --remotes")
    else
      ranges+=("$remote_sha..$local_sha")
    fi
  done
fi

if ((${#ranges[@]} == 0)); then
  printf 'PASS: push-secret gate (nothing to scan)\n'
  exit 0
fi

report=$(mktemp)
trap 'rm -f "$report"' EXIT
blocking_total=0
other_total=0

for range in "${ranges[@]}"; do
  # gitleaks exits 0 (clean) or 1 (findings); anything else means it failed to run, and that must not
  # be read as a clean range.
  set +e
  # shellcheck disable=SC2086 # $range intentionally splits ("A --not --remotes")
  gitleaks detect --no-banner --config "$CONFIG" --log-opts "$range" \
    --report-format json --report-path "$report" >/dev/null 2>&1
  status=$?
  set -e
  case "$status" in
    0 | 1) ;;
    *) fail "gitleaks exited $status scanning '$range' — treating as a hard error, not a clean range" ;;
  esac

  # jq, not python3: `nix develop` provisions jq (secret-scan.sh already requires it) and has no
  # python3, so the obvious choice here would have made the gate fail to run rather than fail closed.
  counts=$(jq -r --arg rules "$BLOCKING_RULES" '
      ($rules | split(" ")) as $blocking
      | (map(select(.RuleID as $r | $blocking | index($r)))) as $bad
      | ($bad[] | "HIT\t\(.Commit[0:9])\t\(.RuleID)\t\(.File)"),
        "COUNT\t\($bad | length)\t\((length) - ($bad | length))"
    ' "$report" 2>/dev/null) || fail "could not parse the gitleaks report for '$range'"
  [[ -n "$counts" ]] || fail "empty gitleaks report summary for '$range' — refusing to assume clean"

  while IFS=$'\t' read -r tag a b c; do
    case "$tag" in
      HIT)
        printf '✗ %s in %s (commit %s) — this commit is inside the range being pushed\n' \
          "$b" "$c" "$a" >&2
        ;;
      COUNT)
        blocking_total=$((blocking_total + a))
        other_total=$((other_total + b))
        ;;
    esac
  done <<<"$counts"
done

if ((blocking_total > 0)); then
  if [[ -n ${BEAN_ALLOW_SECRET_PUSH:-} ]]; then
    printf '⚠ BEAN_ALLOW_SECRET_PUSH is set — publishing %s credential finding(s) ANYWAY.\n' \
      "$blocking_total" >&2
    printf '⚠ The PoolTool key is live and unrotated (catalogue S-2). This makes it public.\n' >&2
  else
    printf '%s\n' \
      "" \
      "Refusing to push: the range carries a live credential." >&2
    printf '%s\n' \
      "The PoolTool key was deliberately NOT rotated, and it was never published — it entered" \
      "history after the last push, so nothing on the remote has it. Pushing this range ends that." \
      "" \
      "Options, in order of preference:" \
      "  1. Push a range that excludes those commits (e.g. the Phase-4 fresh-root export)." \
      "  2. Rotate the key at PoolTool, then this gate stops mattering." \
      "  3. BEAN_ALLOW_SECRET_PUSH=1 git push …  — only if you accept publishing it." >&2
    exit 1
  fi
fi

printf 'PASS: push-secret gate (%s blocking, %s other finding(s) in the pushed range)\n' \
  "$blocking_total" "$other_total"
