#!/bin/sh
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# `leios` fly process group — PRODUCER-DIAL-IN Leios relay (magic 164) on the light --relay-mode.
# Accepts the NAT'd bean leios producer's dial-in on :4003 (auth-gated by LEIOS_POOL_COLD_VKEY),
# follows it into the window, fans the RB chain out on :3003, and uses PeerSharing (LEIOS_BOOTSTRAP +
# advertise) to discover magic-164 peers. Crypto-free (RB chain-sync/block-fetch only — no EB wire);
# a plain JRE suffices. Supersedes entrypoint-leios.sh (the public-hub FOLLOWER).
set -e

: "${LEIOS_LISTEN:=3003}"
: "${LEIOS_UPSTREAM_LISTEN:=4003}"
: "${LEIOS_MAGIC:=164}"
: "${LEIOS_TX_BUFFER_MAX_BYTES:=8388608}"
: "${LEIOS_POOL_COLD_VKEY:?LEIOS_POOL_COLD_VKEY is required (the BEAN1 cold vkey the dial-in is authed against)}"

adv=""
[ -n "${PUBLIC_IP:-}" ] && adv=",advertise=${PUBLIC_IP}:${LEIOS_LISTEN}"
boot=""
[ -n "${LEIOS_BOOTSTRAP:-}" ] && boot=",bootstrap=${LEIOS_BOOTSTRAP}"

SPEC="leios:listen=${LEIOS_LISTEN},upstream-listen=${LEIOS_UPSTREAM_LISTEN},pool-cold-vkey=${LEIOS_POOL_COLD_VKEY},magic=${LEIOS_MAGIC},swarm,body-store=disk,body-dir=/data/leios,tx-buffer-max-bytes=${LEIOS_TX_BUFFER_MAX_BYTES}${adv}${boot}"

# native-heap hygiene + heap (identical to entrypoint.sh's small-VM RCA config)
export MALLOC_ARENA_MAX=1
for jem in /usr/lib/x86_64-linux-gnu/libjemalloc.so.2 /usr/lib/libjemalloc.so.2; do
  if [ -e "$jem" ]; then
    export LD_PRELOAD="$jem"
    export MALLOC_CONF="background_thread:true,narenas:2,dirty_decay_ms:5000,muzzy_decay_ms:5000"
    break
  fi
done
: "${JVM_XMX:=160m}"
export JAVA_OPTS="-XX:+UseContainerSupport -Xmx${JVM_XMX} -XX:+UseSerialGC \
 -XX:MinHeapFreeRatio=5 -XX:MaxHeapFreeRatio=20 \
 -XX:MaxMetaspaceSize=96m -XX:ReservedCodeCacheSize=32m -XX:MaxDirectMemorySize=64m -Xss512k \
  -XX:NativeMemoryTracking=summary -XX:+ExitOnOutOfMemoryError"

if [ "${LEIOS_DRY_RUN:-0}" = "1" ]; then
  printf 'LEIOS_MODE=producer-dial-in\n'
  printf 'LEIOS_LISTEN=%s\n' "$LEIOS_LISTEN"
  printf 'LEIOS_UPSTREAM_LISTEN=%s\n' "$LEIOS_UPSTREAM_LISTEN"
  printf 'LEIOS_MAGIC=%s\n' "$LEIOS_MAGIC"
  printf 'SPEC=%s\n' "$SPEC"
  printf '/opt/node-app/bin/node-app --relay-mode --net %s\n' "$SPEC"
  exit 0
fi

mkdir -p /data/leios
echo "🛰  bean Leios producer-dial-in relay (256 MB, magic ${LEIOS_MAGIC}): await dial-in :${LEIOS_UPSTREAM_LISTEN}, fan-out :${LEIOS_LISTEN}"
exec /opt/node-app/bin/node-app --relay-mode --net "$SPEC"
