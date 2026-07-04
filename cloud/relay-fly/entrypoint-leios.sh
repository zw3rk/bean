#!/bin/sh
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Entry point for the `leios` fly process group of the `bean-relays` app — the EB-CAPABLE Leios relay
# on :3003. Unlike the light multi-network fan-out relay (entrypoint.sh → `--relay-mode` → RelayMain,
# which serves RANKING blocks only and has NO EB/vote wire), this runs `bin/node-app --leios-follow`
# → LeiosFollowMain: it follows the live Leios testnet's RB chain (chain-sync/block-fetch) AND its EB
# layer (LeiosNotify(18) offers/votes + LeiosFetch(19) EB + tx bodies), verifies each body byte-exact,
# and re-serves the whole followed layer to inbound peers via `--listen 3003` (participation Level 1 —
# proven live). It DIALS its upstream (the follower is dial-mode only — there is no producer dial-in
# path here), so the canonical port map's `4003` upstream-listen slot is NOT used by this group.
#
# Runtime crypto: NONE. In relay-only mode (no --vote-key/--pool-id/--committee-pool-ids) the vote
# classes (blst/BLS) are never class-loaded — body hashes are Blake2b (pure-JVM BouncyCastle) — so the
# plain eclipse-temurin:25-jre image (no libsodium/blst) suffices, exactly like the light relay.
#
# JVM tuning mirrors entrypoint.sh / the bean-sentry's hard-won small-VM config (RCA 2026-06-24/25):
# SerialGC, an explicit -Xmx, aggressive free-ratios, capped metaspace/code-cache, small stacks,
# jemalloc to return the native [heap] to the OS, and -XX:+ExitOnOutOfMemoryError so fly RESTARTS (and
# we SEE) an OOM rather than a hang. Bodies spill off-heap to the ephemeral /data/leios.
set -e

# --- upstream + ports (12-factor; consumed from fly.toml [env]) -------------
# The follower DIALS this upstream. Default mode: the public IOG Leios testnet relay, so the fly
# :3003 relay is a public EB-capable fan-out of the real magic-164 chain. Producer fan-out is an
# explicit mode: set LEIOS_MODE=producer-fanout and point LEIOS_UPSTREAM_HOST/PORT at the bean
# producer. This prevents a public-upstream relay from being misread as bean's adoption route.
: "${LEIOS_MODE:=public-upstream}"
: "${LEIOS_UPSTREAM_HOST:=leios-node.play.dev.cardano.org}"
: "${LEIOS_UPSTREAM_PORT:=3001}"
: "${LEIOS_MAGIC:=164}"        # magic-164; LeiosFollowMain takes it directly (NetworkTarget has no "leios")
: "${LEIOS_LISTEN:=3003}"      # the public fan-out port peers fetch the leios RB chain + EB layer on
case "$LEIOS_MODE" in
  public-upstream) ;;
  producer-fanout)
    if [ "$LEIOS_UPSTREAM_HOST" = "leios-node.play.dev.cardano.org" ]; then
      echo "✗ LEIOS_MODE=producer-fanout requires LEIOS_UPSTREAM_HOST/PORT to name the bean producer" >&2
      exit 2
    fi
    ;;
  *)
    echo "✗ LEIOS_MODE must be public-upstream or producer-fanout, got: $LEIOS_MODE" >&2
    exit 2
    ;;
esac

if [ "${LEIOS_DRY_RUN:-0}" = "1" ]; then
  printf 'LEIOS_MODE=%s\n' "$LEIOS_MODE"
  printf 'LEIOS_UPSTREAM=%s:%s\n' "$LEIOS_UPSTREAM_HOST" "$LEIOS_UPSTREAM_PORT"
  printf 'LEIOS_LISTEN=%s\n' "$LEIOS_LISTEN"
  printf 'ARGV'
  printf ' %s' /opt/node-app/bin/node-app --leios-follow \
    --host "$LEIOS_UPSTREAM_HOST" \
    --port "$LEIOS_UPSTREAM_PORT" \
    --magic "$LEIOS_MAGIC" \
    --listen "$LEIOS_LISTEN" \
    --db /data/leios
  printf '\n'
  exit 0
fi

# --- native-heap hygiene (same RCA as the light relay + the sentry) --------
export MALLOC_ARENA_MAX=1
for jem in /usr/lib/x86_64-linux-gnu/libjemalloc.so.2 /usr/lib/libjemalloc.so.2; do
  if [ -e "$jem" ]; then
    export LD_PRELOAD="$jem"
    export MALLOC_CONF="background_thread:true,narenas:2,dirty_decay_ms:5000,muzzy_decay_ms:5000"
    break
  fi
done

# --- heap (see the light relay entrypoint's RCA) ---------------------------
# A fly "256mb" microVM exposes only ~207 MiB and the kernel OOM-kills the JVM around ~150 MiB RSS. Cap
# the heap with an EXPLICIT -Xmx and make SerialGC give empty heap BACK. LeiosFollowMain keeps its RB
# bodies on disk (ChainDb/ImmutableDb under /data/leios) — the heap is the header window + offset index
# + the LeiosRelayStore's in-memory EB/tx/vote set (small on the demo wire). --enable-native-access is
# granted because the storage layer uses the Foreign Function & Memory API (mmap'd reads).
: "${JVM_XMX:=160m}"
JVM="-XX:+UseContainerSupport -Xmx${JVM_XMX} -XX:+UseSerialGC \
 -XX:MinHeapFreeRatio=5 -XX:MaxHeapFreeRatio=20 \
 -XX:MaxMetaspaceSize=96m -XX:ReservedCodeCacheSize=32m -XX:MaxDirectMemorySize=64m -Xss512k \
 -XX:NativeMemoryTracking=summary -XX:+ExitOnOutOfMemoryError \
 --enable-native-access=ALL-UNNAMED"

# The Gradle application launcher (bin/node-app) layers JAVA_OPTS on top of its baked-in default args.
export JAVA_OPTS="$JVM"

mkdir -p /data/leios

echo "🛰  bean EB-capable Leios relay (256 MB, mode=${LEIOS_MODE}): dialing ${LEIOS_UPSTREAM_HOST}:${LEIOS_UPSTREAM_PORT} \
(magic ${LEIOS_MAGIC}) — RB chain + EB layer, fanning out on :${LEIOS_LISTEN}"
exec /opt/node-app/bin/node-app --leios-follow \
  --host "${LEIOS_UPSTREAM_HOST}" \
  --port "${LEIOS_UPSTREAM_PORT}" \
  --magic "${LEIOS_MAGIC}" \
  --listen "${LEIOS_LISTEN}" \
  --db /data/leios
