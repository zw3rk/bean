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
# WHAT THIS GATE CANNOT DO, stated because a compensating control whose limits are unwritten gets
# mistaken for a guarantee (catalogue AR2-29). It is a local pre-push hook, so it binds the client
# and nothing else:
#
#   * `git push --no-verify` skips every pre-push hook. Git provides no way for a hook to refuse
#     that, and no repository content can. Unclosable from inside this repository.
#   * A clone that never ran `make install-hooks` has no hook to skip. `make push-gate-check`
#     detects that state (and `core.hooksPath` pointing elsewhere, which makes the committed hooks
#     inert), but something has to run it.
#   * `BEAN_ALLOW_SECRET_PUSH` is a deliberate override; it now demands an affirmative value and
#     says out loud what it is about to do, but it remains an override.
#   * Any other clone of this repository — a colleague's, a backup, an agent worktree — carries the
#     same history and none of this repository's controls.
#
# The only controls that bind regardless of the client are server-side (a remote-side pre-receive
# rule, or provider branch protection that rejects the offending objects), and the only fix that
# ends the exposure outright is ROTATING THE KEY. Both are owner decisions outside this tree. What
# is achievable locally is implemented here and pinned by scripts/test/push-secrets-check-test.sh.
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

# Rules that must never reach a remote. Each is high-precision AND verified not to fire on this
# repository's fixtures, because a gate that always fires gets switched off (which would take the
# real protection with it):
#   * uuid-api-key-in-context — the PoolTool key's shape, context-gated (a UUID beside
#     pooltool/api-key/token wording), so it does not match the bare-UUID genesis fixtures.
#   * private-key — a PEM `-----BEGIN … PRIVATE KEY-----` block (gitleaks default); zero in the tree.
#   * cardano-bech32-secret-key — an ed25519/kes/vrf/pool `*_sk`/`*_xsk` bech32 signing key; the
#     fixtures carry hex vkeys, never bech32 skeys, so it cannot fire on them.
# AR4-05, deliberately NOT blocking (report-only, documented): `aws-access-token` — scripts/test/
# secret-scan-test.sh carries an AKIA shape BY DESIGN to test the scanner, so blocking it would fail
# any push whose range touches that test; and `generic-api-key` — too noisy, it matches the
# high-entropy hex in the genesis fixtures. Rotating the PoolTool key and a server-side pre-receive
# rule remain the only client-independent controls and are owner decisions outside this tree.
BLOCKING_RULES="uuid-api-key-in-context private-key cardano-bech32-secret-key"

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
  # The remote being pushed to. Git passes its NAME when the push names a configured remote, and a
  # bare URL when it does not (`git push git@host:org/repo …`). Which one it is decides how much
  # history a new ref has to be scanned against — see the exclusion below.
  target_remote=${1:-}
  exclude=""
  if [[ -n "$target_remote" ]] && git config --get "remote.$target_remote.url" >/dev/null 2>&1; then
    # AR2-29: this used to be a bare `--not --remotes`, which excludes commits reachable from ANY
    # remote-tracking ref — every remote, not just this one. With a second remote configured (a
    # fork, an `upstream`, a backup mirror) the credential-carrying commits are reachable from
    # `<other>/master`, so they were excluded from the scan while still being objects THIS remote
    # would newly receive. The gate reported a clean range for a push that publishes the key.
    # Scoping the exclusion to the target remote's own refs is the correct set: what the remote
    # already holds, and nothing else.
    exclude=" --not --remotes=$target_remote"
  fi
  # git's pre-push protocol: "<local ref> <local sha> <remote ref> <remote sha>" per line.
  ZERO=$(git hash-object --stdin </dev/null | tr '0-9a-f' '0')
  while read -r _local_ref local_sha _remote_ref remote_sha; do
    [[ -n "${local_sha:-}" ]] || continue
    if [[ "$local_sha" == "$ZERO" ]]; then
      continue # a branch deletion pushes no objects
    fi
    if [[ "${remote_sha:-$ZERO}" == "$ZERO" ]]; then
      # A ref the remote does not have yet: everything reachable from it is being pushed, minus
      # whatever THAT remote already holds. When the push named a URL rather than a configured
      # remote there are no tracking refs to subtract, so `exclude` is empty and the whole
      # reachable history is scanned — slower, and the only conservative answer available.
      ranges+=("$local_sha$exclude")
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
  # AR2-29: the test used to be `-n`, so ANY non-empty value opened the gate — including
  # `BEAN_ALLOW_SECRET_PUSH=0` and `=false`, which an operator writes precisely to say "no". An
  # override that fires on its own denial is not an override. Only an affirmative value counts, and
  # anything else is reported as ignored rather than dropped, so a mistyped override is visible
  # instead of being read as an unset one.
  override=${BEAN_ALLOW_SECRET_PUSH:-}
  allow=0
  case "$(printf '%s' "$override" | tr '[:upper:]' '[:lower:]')" in
    1 | y | yes | true) allow=1 ;;
    "") ;;
    *)
      printf '⚠ BEAN_ALLOW_SECRET_PUSH=%s is not an affirmative value — treating it as NOT set.\n' \
        "$override" >&2
      printf '⚠ Use 1/yes/true if you really mean to override; the push is refused below.\n' >&2
      ;;
  esac
  if ((allow)); then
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
