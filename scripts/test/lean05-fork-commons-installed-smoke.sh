#!/usr/bin/env bash
# Exercise the moved commands through the installed Bitgongjakso distribution.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
BIN="$ROOT/node-ops-forge/build/install/node-ops-forge/bin/node-ops-forge"

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

[[ -x "$BIN" ]] || fail "node-ops-forge installDist is missing: $BIN"

help=$("$BIN" --help)
for command in authoritative sentry n2n fork-scan am-i-forked diverge; do
  [[ "$help" == *"$command"* ]] || fail "installed help omits $command"
done

set +e
"$BIN" fork-scan >"${TMPDIR:-/tmp}/bean-fork-scan.out" 2>&1
fork_scan_exit=$?
"$BIN" diverge >"${TMPDIR:-/tmp}/bean-diverge.out" 2>&1
diverge_exit=$?
set -e

[[ "$fork_scan_exit" -eq 2 ]] \
  || fail "installed fork-scan usage exit is $fork_scan_exit, expected 2"
[[ "$diverge_exit" -eq 2 ]] \
  || fail "installed diverge usage exit is $diverge_exit, expected 2"

printf 'PASS: installed node-ops-forge help and fork-command exits\n'
