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
# Heap: an EXPLICIT -Xmx, NOT a percentage. RCA (2026-06-24, iad exit 137 oom_killed, verified on the
# VM with -XX:+PrintFlagsFinal): a "256mb" fly machine is a Firecracker microVM that exposes only
# ~207 MiB to the guest (kernel + Firecracker eat ~49; /proc/meminfo MemTotal=207). On a VM that small
# the JVM applies -XX:MinRAMPercentage (default 50%), NOT MaxRAMPercentage — so -XX:MaxRAMPercentage=30
# was SILENTLY IGNORED and MaxHeapSize stayed ~104 MiB (50% of 207). Both #83's 40→30% and a MaxRAM
# pin were no-ops for the same reason. Pin the heap directly: observed peak heap use is ~67 MiB, so
# 80 MiB keeps headroom while reclaiming ~24 MiB toward the native ceiling that the kernel OOM-kills
# against. -XX:+ExitOnOutOfMemoryError + fly restart is the backstop if a spike exceeds it (visible in
# logs). (Paired with MemoryWatch's MemTotal fallback, which now arms the RSS-pressure NMT dump on a
# microVM — we were blind before the wall.)
JVM="-XX:+UseContainerSupport -Xmx80m -XX:+UseSerialGC \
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
