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

# --no-daemon is REQUIRED for the -D above to take effect: a reused Gradle daemon resolves the
# fullNode task's System.getProperty("cardano.bean.libsodium.path") against the DAEMON's startup
# properties, not this invocation's -D, so it silently sees nothing and the fork falls back to the
# bare leaf name (→ CRY-1 boot failure). A fresh JVM per run reads the -D correctly (verified live
# on darwin-1). The node is a single long-lived process, so the daemon buys nothing here anyway.
echo "🫘 cardano-bean: starting full node on $NET ($SNAP)${ENFORCE:+ [ENFORCE]}" >&2
exec gradle --no-daemon :node-app:fullNode "${LIBSODIUM_PROP[@]}" -PnodeArgs="--network $NET --snapshot $SNAP$ENFORCE"
