#!/bin/sh
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Assemble the JVM tuning (JAVA_OPTS) + relay CLI flags from 12-factor env vars (fly.toml [env]) and
# exec the crypto-free light fan-out relay. NO native crypto is loaded — Main routes --relay-mode to
# RelayMain before any libsodium downcall — so a plain headless JRE suffices.
#
# JVM tuning mirrors the bean-sentry's hard-won small-VM config (RCA 2026-06-24/25): SerialGC (G1
# over-reserves for a small cgroup), an EXPLICIT -Xmx, aggressive free-ratios so committed heap tracks
# the live set, capped metaspace/code-cache, small stacks, jemalloc to return the native [heap] to the
# OS, and -XX:+ExitOnOutOfMemoryError so fly RESTARTS (and we SEE) an OOM, never a hang.
set -e
mkdir -p /data

# --- required config -------------------------------------------------------
: "${NETWORK:=preview}"
: "${LISTEN:=3001}"
if [ -z "${UPSTREAM:-}" ]; then
  echo "✗ UPSTREAM is unset — set it to the bean producer this relay fans out (host:port)." >&2
  echo "  fly.toml [env]:  UPSTREAM = \"10.2.0.4:3001\"   (the producer's WireGuard IP:port, or" >&2
  echo "  wherever the relay can reach bean — see fly.toml's UPSTREAM section + README.md)." >&2
  exit 1
fi

# --- optional on-disk body store (mainnet) ---------------------------------
# Default (BODY_STORE unset/"ram"): bodies live in the in-RAM LRU — fits preview/preprod in 512 MB.
# BODY_STORE=disk spills the body window to the machine's EPHEMERAL fs (/data; re-synced on restart, no
# paid volume) so RAM stays bounded on mainnet. The --body-store flag is forthcoming; this stays OFF by
# default so today's relay runs unchanged.
BODY_OPTS=""
if [ "${BODY_STORE:-ram}" = "disk" ]; then
  : "${BODY_DIR:=/data/bodies}"
  mkdir -p "$BODY_DIR"
  BODY_OPTS="--body-store disk --body-dir $BODY_DIR"
fi

# --- native-heap hygiene (same RCA as the sentry) --------------------------
# MALLOC_ARENA_MAX=1 stops glibc spinning up per-thread malloc arenas that inflate native RSS in a small
# container — free + safe, the classic glibc-in-a-small-container fix.
export MALLOC_ARENA_MAX=1
# jemalloc (preload if the image has it): returns the native [heap] to the OS, which glibc retains.
# Aggressive decay for a small VM (return dirty/muzzy pages within ~5 s; a background thread reclaims).
# Falls back silently to glibc + MALLOC_ARENA_MAX above if the .so is absent.
for jem in /usr/lib/x86_64-linux-gnu/libjemalloc.so.2 /usr/lib/libjemalloc.so.2; do
  if [ -e "$jem" ]; then
    export LD_PRELOAD="$jem"
    export MALLOC_CONF="background_thread:true,narenas:2,dirty_decay_ms:5000,muzzy_decay_ms:5000"
    break
  fi
done

# --- heap (see the sentry entrypoint's RCA) --------------------------------
# A fly "512mb" microVM exposes ~460 MiB (MemTotal); the kernel OOM-kills the JVM before that (page
# cache + fly init + the raw-TCP proxy eat into it). Cap the heap with an EXPLICIT -Xmx and make
# SerialGC give empty heap BACK (Min/MaxHeapFreeRatio) so committed tracks the live set — the relay's
# header window + body LRU are the bulk of that set. Preview/preprod fit JVM_XMX=256m; mainnet wants a
# larger -Xmx (set JVM_XMX) OR BODY_STORE=disk + a 1gb VM. NativeMemoryTracking=summary lets a manual
# `jcmd … VM.native_memory` show the off-heap breakdown if RSS climbs.
: "${JVM_XMX:=256m}"
JVM="-XX:+UseContainerSupport -Xmx${JVM_XMX} -XX:+UseSerialGC \
 -XX:MinHeapFreeRatio=5 -XX:MaxHeapFreeRatio=20 \
 -XX:MaxMetaspaceSize=96m -XX:ReservedCodeCacheSize=32m -XX:MaxDirectMemorySize=64m -Xss512k \
 -XX:NativeMemoryTracking=summary -XX:+ExitOnOutOfMemoryError"

# The Gradle application launcher (bin/node-app) layers JAVA_OPTS on top of its baked-in default args.
export JAVA_OPTS="$JVM"

echo "🛰  bean light relay: network=$NETWORK upstream=$UPSTREAM listen=$LISTEN ${BODY_OPTS:+[$BODY_OPTS]}"
exec /opt/node-app/bin/node-app --relay-mode \
  --network "$NETWORK" --upstream "$UPSTREAM" --listen "$LISTEN" $BODY_OPTS
