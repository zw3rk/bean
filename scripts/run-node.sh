#!/usr/bin/env bash
# Run the cardano-bean full node with auto-snapshot discovery.
# Usage: run-node.sh <network> [snapshot-dir]
set -euo pipefail

NET="${1:?usage: run-node.sh <network> [snapshot-dir]}"
SNAP="${2:-}"

# Auto-discover latest snapshot if none provided
if [ -z "$SNAP" ]; then
  SNAP=$(find "$PWD/db/$NET/db/ledger" -maxdepth 1 -mindepth 1 -type d 2>/dev/null \
    | sort -t/ -k5 -n | tail -1)
  if [ -z "$SNAP" ]; then
    echo "No snapshot found under db/$NET/db/ledger/ — run: make snapshot NETWORK=$NET" >&2
    exit 1
  fi
fi

# CONS-2 enforce flip: BEAN_ENFORCE_VALIDATION=1 make node → reject blocks failing phase-1
# (only after a divergence-clean soak; default is monitor mode — logs divergences, never rejects).
ENFORCE=""
case "${BEAN_ENFORCE_VALIDATION:-}" in
  1 | true | TRUE | yes | YES) ENFORCE=" --enforce-validation" ;;
esac

# Resolve libsodium's absolute path from the nix dev shell's library path and pass it to the forked
# node JVM (CRY-1): macOS strips DYLD_* from a hardened-runtime Gradle fork, so a bare leaf name
# fails to dlopen there even though the shell sets DYLD_FALLBACK_LIBRARY_PATH. An absolute path
# always loads. No-op when not found (the loader falls back to the platform name; Linux is fine).
LIBSODIUM_PROP=()
for dir in $(printf '%s:%s:%s' "${DYLD_FALLBACK_LIBRARY_PATH:-}" "${DYLD_LIBRARY_PATH:-}" "${LD_LIBRARY_PATH:-}" | tr ':' ' '); do
  for f in "$dir/libsodium.dylib" "$dir/libsodium.so"; do
    if [ -f "$f" ]; then LIBSODIUM_PROP=("-Dcardano.bean.libsodium.path=$f"); break 2; fi
  done
done

# This script MUST be invoked via the dev-shell's bash (`nix develop -c bash ./scripts/run-node.sh`,
# as the Makefile's `node` target does) — NOT via its `#!/usr/bin/env bash` shebang. On macOS,
# /usr/bin/env is a SIP-protected system binary, so exec'ing it strips DYLD_* from the environment
# before this script runs, leaving the loop above empty and the node to fail CRY-1. The nix-store
# `bash` is not SIP-protected, so DYLD survives. We cannot recover a stripped DYLD here (the value is
# already gone), so warn loudly with the fix rather than crashing cryptically downstream.
if [ "${#LIBSODIUM_PROP[@]}" -eq 0 ] && [ "$(uname -s)" = "Darwin" ]; then
  echo "⚠ run-node.sh: libsodium not resolved — DYLD_FALLBACK_LIBRARY_PATH is empty." >&2
  echo "  macOS SIP stripped it (this script was exec'd via its /usr/bin/env shebang)." >&2
  echo "  Invoke it through the dev-shell bash instead — the Makefile's 'node' target does:" >&2
  echo "      nix develop --accept-flake-config -c bash ./scripts/run-node.sh $NET \"$SNAP\"" >&2
  echo "  Otherwise the node will fail CRY-1 (libsodium Ed25519 is required for consensus)." >&2
fi

# --no-daemon is REQUIRED for the -D above to take effect: a reused Gradle daemon resolves the
# fullNode task's System.getProperty("cardano.bean.libsodium.path") against the DAEMON's startup
# properties, not this invocation's -D, so it silently sees nothing and the fork falls back to the
# bare leaf name (→ CRY-1 boot failure). A fresh JVM per run reads the -D correctly (verified live
# on darwin-1). The node is a single long-lived process, so the daemon buys nothing here anyway.
# Extra FullNodeMain flags, space-separated, e.g. NODE_EXTRA_ARGS="--ledger-peers 6 --insecure-snapshot"
# (see USAGE.md for the flag list). Appended verbatim after the always-on --network/--snapshot.
EXTRA="${NODE_EXTRA_ARGS:-}"

# Optional forensic phase-2 capture dir (BEAN_PHASE2_CAPTURE): the first divergent V3 MINT/SPEND
# script of each purpose dumps its peeled script, built ScriptContext, redeemer + resolved/expected
# hash for offline diff vs the node (see Phase2Validator.maybeCapture). Forwarded as a -D the
# fullNode fork reads (same path as the libsodium prop). Off (no behaviour change) when unset.
CAPTURE_PROP=()
if [ -n "${BEAN_PHASE2_CAPTURE:-}" ]; then
  CAPTURE_PROP=("-Dcardano.bean.phase2.capture=$BEAN_PHASE2_CAPTURE")
fi

# Optional always-on JDK Flight Recording (lode/plan/live-performance-framework.md §8 B6/E12).
# BEAN_JFR=<live|forensic> selects the bundled .jfc profile; BEAN_JFR_OUT is the dump file (absolute,
# so it lands where the caller expects regardless of the fullNode task's CWD). Forwarded as Gradle
# -P properties the fullNode task reads to add -XX:StartFlightRecording to the FORK (not the daemon).
JFR_PROP=()
if [ -n "${BEAN_JFR:-}" ]; then
  JFR_PROP=("-PbeanJfr=$BEAN_JFR")
  [ -n "${BEAN_JFR_OUT:-}" ] && JFR_PROP+=("-PbeanJfrOut=$BEAN_JFR_OUT")
fi

# The off-heap LSM live UTxO (ADR-0022) is the DEFAULT (passed the soak). HEAP_UTXO=1 opts back to
# the proven on-heap overlay (--heap-utxo).
UTXO_ARG=""
[ -n "${HEAP_UTXO:-}" ] && UTXO_ARG=" --heap-utxo"

echo "🫘 cardano-bean: starting full node on $NET ($SNAP)${ENFORCE:+ [ENFORCE]}${EXTRA:+ [$EXTRA]}${BEAN_JFR:+ [JFR:$BEAN_JFR]}${UTXO_ARG:+ [heap-UTxO]}" >&2
exec gradle --no-daemon :node-app:fullNode "${LIBSODIUM_PROP[@]}" "${CAPTURE_PROP[@]}" "${JFR_PROP[@]}" -PnodeArgs="--network $NET --snapshot $SNAP$ENFORCE$UTXO_ARG${EXTRA:+ $EXTRA}"
