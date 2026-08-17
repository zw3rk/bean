#!/usr/bin/env bash
# ADR-0008 — native-access-scope gate. `--enable-native-access` (FFM downcalls) must be
# confined to the modules that legitimately make or load native calls — never blanket in
# the buildSrc convention plugin. Fails the build on any unsanctioned grant (native-access
# creep), so the confinement the ADR established is mechanically enforced, not just documented.
set -euo pipefail

cd "$(dirname "$0")/.."

# Sanctioned modules (carry --enable-native-access by design):
#   crypto-ffi-sodium  the sole native-downcall leaf (libsodium VRF, blst BLS12-381, libsecp256k1)
#   plutus-uplc        depends on crypto-ffi-sodium for BLS12-381 (Plutus bls12_381_* builtins)
#   storage            mmap'd UTxO / block index via FFM (ADR-0006/0010)
#   node-app           loads the VRF + zstd-jni (Mithril download) at runtime
#   node-diagnostics   verifies Mithril BLS certificates via crypto-ffi-sodium
#   benchmark          runs the node JVM
ALLOW="crypto-ffi-sodium plutus-uplc storage node-app node-diagnostics benchmark"

fail=0

# (1) No blanket grant in the shared convention plugin. Scanned via `git ls-files` (tracked
# files of THIS worktree only — see the rationale on the (2) scan below) rather than a raw
# filesystem glob: an unquoted `*.gradle.kts` glob that matches nothing expands to the LITERAL
# pattern string, which grep then fails to open, and `2>/dev/null` swallowed that failure
# silently — the blanket-grant check would no-op instead of asserting it actually scanned
# something. `git ls-files` on a path with no matches just returns empty, which we handle
# explicitly instead of masking an error.
if ! buildsrc_plugins=$(git ls-files 'buildSrc/src/main/kotlin/*.gradle.kts'); then
  echo "✗ git ls-files failed while scanning buildSrc convention plugins" >&2
  exit 1
fi
if [ -n "$buildsrc_plugins" ]; then
  buildsrc_hits=$(printf '%s\n' "$buildsrc_plugins" \
    | xargs -r grep -l "enable-native-access" 2>/dev/null) || true
  if [ -n "$buildsrc_hits" ]; then
    echo "✗ --enable-native-access present in buildSrc convention plugin (blanket grant — ADR-0008"
    echo "  requires it per-module, on the allow-list only):"
    printf '%s\n' "$buildsrc_hits" | xargs -r grep -n "enable-native-access" | sed 's/^/    /'
    fail=1
  fi
fi

# (2) Only allow-list modules carry the flag. Scan only TRACKED build files of THIS worktree
# (git ls-files) — not a filesystem walk, which descends into nested linked worktrees under
# .claude/worktrees/<branch>/ and falsely flags their modules (their path prefix is not in the
# allow-list). Same git-ls-files pattern the lode scripts use.
#
# The git-ls-files/grep pipeline is run OUTSIDE the while-loop's `< <(...)` process substitution
# on purpose: process substitution runs in a background subshell whose exit status `set -e`
# never inspects, so a failing `git ls-files` (wrong cwd, corrupt index, not a git repo) used to
# feed the loop an empty stream and the scan would silently report a clean pass. Capturing the
# pipeline into a variable first means a real `git ls-files` failure aborts here instead.
if ! tracked_build_files=$(git ls-files 'build.gradle.kts' '*/build.gradle.kts'); then
  echo "✗ git ls-files failed while scanning module build.gradle.kts files" >&2
  exit 1
fi
module_hits=""
if [ -n "$tracked_build_files" ]; then
  module_hits=$(printf '%s\n' "$tracked_build_files" \
    | xargs -r grep -l "enable-native-access" 2>/dev/null) || true
fi
if [ -n "$module_hits" ]; then
  while IFS= read -r f; do
    m="${f%/build.gradle.kts}"
    case "$m" in buildSrc*) continue ;; esac
    case " $ALLOW " in
      *" $m "*) : ;;
      *)
        echo "✗ module '$m' carries --enable-native-access but is not in the ADR-0008 allow-list"
        echo "  ($ALLOW)"
        fail=1
        ;;
    esac
  done <<<"$module_hits"
fi

if [ "$fail" -ne 0 ]; then
  echo "✗ native-access-scope check FAILED (ADR-0008)"
  exit 1
fi
echo "✓ native-access scope: --enable-native-access confined to {$ALLOW}; none in buildSrc"
