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

# WHY THIS LIST IS HARD-CODED, NOT GENERATED. The obvious source would be
# config/architecture/zw3rk-artifact-family.tsv, but that file cannot express this set. Its
# columns are project/artifact_id/kind/status/acceptance_basis — there is no native-access
# column, so no predicate over it selects these six. Worse, it is the wrong population in both
# directions: it OMITS `node-app` (an application, not a family artifact) and `benchmark` (not an
# artifact at all), both of which are on this list; and it INCLUDES eleven projects that are
# deliberately NOT on this list (cbor, consensus, crypto, ledger-byron, ledger-conway,
# ledger-dijkstra, network-mux, network-protocols, node-diffusion, node-observability-api,
# bean-platform). Generating from it would either grant native access to the whole family or
# silently drop two sanctioned modules. config/architecture/bean-provider-api.tsv does carry
# NATIVE-* rows, but only three (crypto-ffi-sodium, node-diffusion, storage) and it is a census
# frozen at a base_sha, not a live input. So the allow-list stays here, and ADR-0008 quotes it;
# the two are kept in step by review, and scripts/test/native-access-check-test.sh proves the
# checker enforces whatever this line says.

# Modules whose Java SOURCES may make native calls (scan (3) below). A superset of $ALLOW: every
# module sanctioned to carry the flag is by definition sanctioned to make the call the flag is
# for. The one addition is node-diffusion, which does a macOS `proc_pid_rusage` downcall in
# node-diffusion/src/main/java/com/zw3rk/bean/node/ProcessMemory.java (the off-heap RSS soak,
# ADR-0022) — recorded as NATIVE-NODE.DIFFUSION in config/architecture/bean-provider-api.tsv. It
# is deliberately NOT in $ALLOW: it does not (and must not) grant itself --enable-native-access in
# its own build file; the grant comes from whichever runner loads it, which is node-app. Keeping
# the two sets distinct means adding node-diffusion here does not quietly widen scan (2).
ALLOW_SOURCE="$ALLOW node-diffusion"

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

# (3) THE SOURCE-SIDE SCAN. Scans (1) and (2) read build files only, so they can only catch a
# module that ASKS for native access. A module that just writes the native call and never adds
# the flag tripped nothing at all — "`:crypto` stays pure-JVM" was convention, not a check. This
# scan closes that: no tracked Java source outside $ALLOW_SOURCE may open a native downcall
# (`java.lang.foreign.Linker` / `SymbolLookup` — the `dlopen`+downcall pair) or load a shared
# library (`System.load`/`System.loadLibrary`).
#
# `java.lang.foreign.MemorySegment`, `Arena`, `ValueLayout` and friends are deliberately NOT
# matched: they are the off-heap MEMORY half of FFM and need no --enable-native-access. storage's
# mmap'd UTxO and testkit's fixture readers use them, and flagging those would make the gate
# noise. Linker/SymbolLookup/System.load are the whole of the "calls out of the JVM" surface.
#
# Same `git ls-files` discipline as (1) and (2), for the same three reasons: it lists only THIS
# worktree's tracked files (a filesystem walk descends into nested linked worktrees under
# .claude/worktrees/<branch>/ and falsely flags their modules); an unquoted glob that matches
# nothing expands to the literal pattern, which grep then fails to open with `2>/dev/null`
# swallowing it; and the pipeline is captured into a variable rather than run inside a
# `< <(...)` process substitution, whose exit status `set -e` never inspects. A git failure must
# abort here, not feed the loop an empty stream and report a clean pass.
if ! tracked_java=$(git ls-files '*.java'); then
  echo "✗ git ls-files failed while scanning Java sources for native calls" >&2
  exit 1
fi
source_hits=""
if [ -n "$tracked_java" ]; then
  source_hits=$(printf '%s\n' "$tracked_java" \
    | xargs -r grep -l -E 'java\.lang\.foreign\.(Linker|SymbolLookup)|System\.load' 2>/dev/null) || true
fi
if [ -n "$source_hits" ]; then
  while IFS= read -r f; do
    [ -n "$f" ] || continue
    m="${f%%/*}"
    case "$m" in buildSrc*) continue ;; esac
    case " $ALLOW_SOURCE " in
      *" $m "*) : ;;
      *)
        echo "✗ module '$m' makes native calls from Java source but is not sanctioned to (ADR-0008)"
        echo "  ($ALLOW_SOURCE)"
        grep -n -E 'java\.lang\.foreign\.(Linker|SymbolLookup)|System\.load' "$f" \
          | sed "s|^|    $f:|"
        fail=1
        ;;
    esac
  done <<<"$source_hits"
fi

if [ "$fail" -ne 0 ]; then
  echo "✗ native-access-scope check FAILED (ADR-0008)"
  exit 1
fi
echo "✓ native-access scope: --enable-native-access confined to {$ALLOW}; none in buildSrc;"
echo "  native calls in Java sources confined to {$ALLOW_SOURCE}"
