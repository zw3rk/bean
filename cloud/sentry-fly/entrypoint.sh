#!/bin/sh
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Assemble SENTRY_AGENT_OPTS (JVM tuning + -Dsentry.* config) from 12-factor env vars and exec the
# agent. The non-secret bits come from fly.toml [env]; the coordinator token from `fly secrets`.
#
# JVM tuning: SerialGC (G1 reserves far too much for a small cgroup), heap as a PERCENT of the
# container RAM (so it scales 256 MB ↔ 512 MB — one network needs ~256 MB, multi-network more),
# capped metaspace/code-cache, small stacks. -XX:+ExitOnOutOfMemoryError so fly restarts (and we SEE)
# an OOM, never a hang.
set -e
mkdir -p /data/spool /data/out

: "${SENTRY_PROFILE:=global-dedup}"
: "${SENTRY_TARGET_PEERS:=10}"

# Networks: SENTRY_NETWORKS=a,b,c (multi) reads SENTRY_<A>_PEERS / _MAGIC / _TARGET_PEERS per net;
# otherwise the single SENTRY_NETWORK/SENTRY_PEERS. The sensor id names the HOST (each event carries
# its own network), so multi-network drops the network suffix.
if [ -n "${SENTRY_NETWORKS:-}" ]; then
  : "${SENTRY_SENSOR_ID:=${FLY_REGION:-fly}}"
  NET_OPTS="-Dsentry.networks=${SENTRY_NETWORKS}"
  OLDIFS=$IFS
  IFS=','
  for net in $SENTRY_NETWORKS; do
    net=$(printf '%s' "$net" | tr -d ' ')
    [ -z "$net" ] && continue
    up=$(printf '%s' "$net" | tr '[:lower:]' '[:upper:]')
    peers=$(printenv "SENTRY_${up}_PEERS" 2>/dev/null || true)
    magic=$(printenv "SENTRY_${up}_MAGIC" 2>/dev/null || true)
    tp=$(printenv "SENTRY_${up}_TARGET_PEERS" 2>/dev/null || true)
    inport=$(printenv "SENTRY_${up}_INBOUND_PORT" 2>/dev/null || true)
    [ -n "$peers" ] && NET_OPTS="$NET_OPTS -Dsentry.${net}.peers=${peers}"
    [ -n "$magic" ] && NET_OPTS="$NET_OPTS -Dsentry.${net}.magic=${magic}"
    [ -n "$tp" ] && NET_OPTS="$NET_OPTS -Dsentry.${net}.target.peers=${tp}"
    [ -n "$inport" ] && NET_OPTS="$NET_OPTS -Dsentry.${net}.inbound.port=${inport}"
  done
  IFS=$OLDIFS
else
  : "${SENTRY_NETWORK:=preview}"
  : "${SENTRY_NETWORK_MAGIC:=2}"
  : "${SENTRY_SENSOR_ID:=${FLY_REGION:-fly}-${SENTRY_NETWORK}}"
  NET_OPTS="-Dsentry.network=${SENTRY_NETWORK} -Dsentry.network.magic=${SENTRY_NETWORK_MAGIC} \
 -Dsentry.peers=${SENTRY_PEERS:-}${SENTRY_INBOUND_PORT:+ -Dsentry.inbound.port=${SENTRY_INBOUND_PORT}}"
fi

# No -XX:+HeapDumpOnOutOfMemoryError: /data is ephemeral, so a dump is wiped on the OOM-restart and
# unretrievable. OOM diagnostics come from the in-app MemoryWatch instead (heap/RSS/threads in the
# heartbeat + an on-pressure class histogram + NMT), which log to stderr → `fly logs` (persistent).
# NativeMemoryTracking=summary lets MemoryWatch print the off-heap breakdown on RSS pressure — the
# only way to see a kernel-OOM (RSS > cgroup) that the heap histogram is blind to.
# Native-RSS fix (RCA 2026-06-24): MALLOC_ARENA_MAX=1 stops glibc spinning up per-thread malloc arenas
# that inflate native RSS on this 256 MB box — free + safe, the classic glibc-in-a-small-container fix.
export MALLOC_ARENA_MAX=1
# jemalloc (preload if the image has it): returns the native [heap] to the OS, which glibc retains —
# that region was ~30 MiB and climbing with connection/I/O volume (RCA 2026-06-25, smaps). Aggressive
# decay for a small VM (return dirty/muzzy pages within ~5 s; a background thread does the reclaim).
# Falls back silently to glibc + MALLOC_ARENA_MAX above if the .so is absent.
for jem in /usr/lib/x86_64-linux-gnu/libjemalloc.so.2 /usr/lib/libjemalloc.so.2; do
  if [ -e "$jem" ]; then
    export LD_PRELOAD="$jem"
    export MALLOC_CONF="background_thread:true,narenas:2,dirty_decay_ms:5000,muzzy_decay_ms:5000"
    break
  fi
done
# Heap: an EXPLICIT -Xmx + aggressive free-ratios. RCA (2026-06-24), proven with a live NMT + full-GC
# histogram via jattach on a warmed sensor:
#   * "256mb" fly = Firecracker microVM exposing only ~207 MiB (MemTotal); the kernel OOM-kills the JVM
#     at java anon-rss ~150 (page cache + fly init + 3 raw-TCP proxies eat the rest).
#   * NO object leak: the full-GC LIVE set is ~10 MiB of mundane JDK objects (byte[]/String/Class/http).
#   * The "growth over time" is COMMITTED HEAP: SerialGC ratchets the heap up toward -Xmx as transient
#     block/tx byte arrays churn and never returns it (default MaxHeapFreeRatio=70 never shrinks) — so
#     ~77 MiB committed for ~10 MiB live, the bulk of the climb from ~110 (cold) to ~150 (OOM).
# Fix is config, not code: cap the heap at 64 MiB (6.4× the 10 MiB live set; > the garbage-inflated
# ~54 MiB peak-used) so java-rss ≤ 64 + ~56 native = ~120 (a 30 MiB margin under the ~150 ceiling), and
# make SerialGC give empty heap BACK (Min/MaxHeapFreeRatio) so committed tracks live in steady state.
# ExitOnOutOfMemoryError + fly restart is the backstop. (MemoryWatch's MemTotal fallback + 65% trip arm
# the RSS-pressure NMT dump before the wall.)
JVM="-XX:+UseContainerSupport -Xmx64m -XX:+UseSerialGC \
 -XX:MinHeapFreeRatio=5 -XX:MaxHeapFreeRatio=20 \
 -XX:MaxMetaspaceSize=96m -XX:ReservedCodeCacheSize=32m -XX:MaxDirectMemorySize=32m -Xss512k \
 -XX:NativeMemoryTracking=summary -XX:+ExitOnOutOfMemoryError"

export SENTRY_AGENT_OPTS="$JVM \
 -Dsentry.sensor.id=${SENTRY_SENSOR_ID} \
 -Dsentry.profile=${SENTRY_PROFILE} -Dsentry.target.peers=${SENTRY_TARGET_PEERS} \
 ${NET_OPTS} \
 -Dsentry.coordinator.url=${SENTRY_COORDINATOR_URL:-} \
 -Dsentry.coordinator.token=${SENTRY_COORDINATOR_TOKEN:-} \
 ${SENTRY_ADVERTISE_V4:+-Dsentry.advertise.v4=${SENTRY_ADVERTISE_V4}} \
 ${SENTRY_ADVERTISE_V6:+-Dsentry.advertise.v6=${SENTRY_ADVERTISE_V6}} \
 ${SENTRY_OUTBOUND_PEERSELECTION:+-Dsentry.outbound.peerselection=${SENTRY_OUTBOUND_PEERSELECTION}} \
 ${SENTRY_COLLECTOR_URL:+-Dsentry.collector.url=${SENTRY_COLLECTOR_URL}} \
 ${SENTRY_COLLECTOR_TOKEN:+-Dsentry.collector.token=${SENTRY_COLLECTOR_TOKEN}} \
 -Dsentry.spool.dir=/data/spool -Dsentry.out.dir=/data/out"

# A missing properties file is fine — the agent takes all config from -Dsentry.* above.
exec /opt/sentry-agent/bin/sentry-agent /data/sentry.properties
