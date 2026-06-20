#!/bin/sh
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Assemble SENTRY_AGENT_OPTS (JVM tuning + -Dsentry.* config) from 12-factor env vars and exec the
# agent. The non-secret bits come from fly.toml [env]; the coordinator token from `fly secrets`.
#
# JVM tuning targets the SMALLEST fly VM (256 MB): the agent's measured heap is ~16 MB, so a tiny
# -Xmx + SerialGC (G1 reserves far too much for a 256 MB cgroup) + capped metaspace/code-cache +
# small thread stacks. -XX:+ExitOnOutOfMemoryError so fly restarts (and we SEE) an OOM, never a hang.
set -e
mkdir -p /data/spool /data/out

: "${SENTRY_NETWORK:=preview}"
: "${SENTRY_NETWORK_MAGIC:=2}"
: "${SENTRY_PROFILE:=global-dedup}"
: "${SENTRY_TARGET_PEERS:=10}"

JVM="-XX:+UseContainerSupport -XX:+UseSerialGC -Xmx96m -XX:MaxMetaspaceSize=96m \
 -XX:ReservedCodeCacheSize=32m -Xss512k -XX:+ExitOnOutOfMemoryError"

export SENTRY_AGENT_OPTS="$JVM \
 -Dsentry.sensor.id=${FLY_REGION:-fly}-${SENTRY_NETWORK} \
 -Dsentry.network=${SENTRY_NETWORK} -Dsentry.network.magic=${SENTRY_NETWORK_MAGIC} \
 -Dsentry.profile=${SENTRY_PROFILE} -Dsentry.target.peers=${SENTRY_TARGET_PEERS} \
 -Dsentry.peers=${SENTRY_PEERS} \
 -Dsentry.coordinator.url=${SENTRY_COORDINATOR_URL} \
 -Dsentry.coordinator.token=${SENTRY_COORDINATOR_TOKEN} \
 ${SENTRY_COLLECTOR_URL:+-Dsentry.collector.url=${SENTRY_COLLECTOR_URL}} \
 ${SENTRY_COLLECTOR_TOKEN:+-Dsentry.collector.token=${SENTRY_COLLECTOR_TOKEN}} \
 -Dsentry.spool.dir=/data/spool -Dsentry.out.dir=/data/out"

# A missing properties file is fine — the agent takes all config from -Dsentry.* above.
exec /opt/sentry-agent/bin/sentry-agent /data/sentry.properties
