#!/bin/sh
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Assemble the JVM tuning (JAVA_OPTS) + one --net spec PER NETWORK from 12-factor env vars (fly.toml
# [env]) and exec the crypto-free MULTI-NETWORK light fan-out relay. ONE process serves every network
# in RELAY_NETWORKS (preview + preprod …) on its own ports — mirroring how the bean-sentry runs
# preview+preprod+mainnet on a single 256 MB box. NO native crypto is loaded — Main routes --relay-mode
# to RelayMain before any libsodium downcall — so a plain headless JRE suffices.
#
# This is the `relays` fly process group (fly.toml [processes]). leios is NOT here: it runs in the
# SEPARATE `leios` process group via entrypoint-leios-relay.sh as a producer-dial-in light relay
# (magic 164, fan-out :3003, upstream-listen :4003). Keep RELAY_NETWORKS to preview+preprod here.
#
# Per network we emit one repeatable --net spec:
#   --net <net>:listen=<fan-out>,upstream-listen=<port>,pool-cold-vkey=<hex>,swarm,body-store=disk,body-dir=/data/<net>,tx-buffer-max-bytes=<n>
#   listen          = the PUBLIC fan-out port peers fetch <net>'s chain on.
#   upstream-listen = the port the NAT'd producer DIALS IN on (topology i; auth-gated by pool-cold-vkey).
#                     Set <NET>_UPSTREAM instead for dial-mode (the relay dials the producer host:port).
#   body-store=disk = bodies spill to the ephemeral /data/<net> so the heap stays tiny on the 256 MB box.
#
# JVM tuning mirrors the bean-sentry's hard-won small-VM config (RCA 2026-06-24/25): SerialGC (G1
# over-reserves for a small cgroup), an EXPLICIT -Xmx, aggressive free-ratios so committed heap tracks
# the live set, capped metaspace/code-cache, small stacks, jemalloc to return the native [heap] to the
# OS, and -XX:+ExitOnOutOfMemoryError so fly RESTARTS (and we SEE) an OOM, never a hang.
set -e

# --- per-network relay specs (RELAY_NETWORKS=preview,preprod) ---------------
# For each NET (uppercase prefix) read <NET>_LISTEN / <NET>_UPSTREAM_LISTEN (or <NET>_UPSTREAM for
# dial-mode) / <NET>_POOL_COLD_VKEY and append one `--net <spec>` to the arg list. Built with `set --`
# (POSIX positional params) so each spec is one un-split token — no bashisms, no word-split hazard.
: "${RELAY_TX_BUFFER_MAX_BYTES:=8388608}"
if [ -z "${RELAY_NETWORKS:-}" ]; then
  echo "✗ RELAY_NETWORKS is unset — set it to a comma list of networks, e.g. RELAY_NETWORKS=preview,preprod." >&2
  echo "  Each <NET> needs <NET>_LISTEN, <NET>_POOL_COLD_VKEY, and <NET>_UPSTREAM_LISTEN (or <NET>_UPSTREAM)." >&2
  exit 1
fi

set --
SUMMARY=""
OLDIFS=$IFS
IFS=','
for net in $RELAY_NETWORKS; do
  net=$(printf '%s' "$net" | tr -d ' ')
  [ -z "$net" ] && continue
  up=$(printf '%s' "$net" | tr '[:lower:]' '[:upper:]')
  listen=$(printenv "${up}_LISTEN" 2>/dev/null || true)
  ulisten=$(printenv "${up}_UPSTREAM_LISTEN" 2>/dev/null || true)
  upstream=$(printenv "${up}_UPSTREAM" 2>/dev/null || true)
  vkey=$(printenv "${up}_POOL_COLD_VKEY" 2>/dev/null || true)
  netmagic=$(printenv "${up}_MAGIC" 2>/dev/null || true)

  if [ -z "$listen" ]; then
    printf '✗ %s_LISTEN is unset — the public fan-out port peers fetch the %s chain on.\n' "$up" "$net" >&2
    exit 1
  fi
  if [ -z "$vkey" ]; then
    printf '✗ %s_POOL_COLD_VKEY is unset — the %s pool cold vkey that auth-gates the producer dial-in.\n' "$up" "$net" >&2
    exit 1
  fi

  # PeerSharing self-advertisement: when PUBLIC_IP is set, advertise THIS relay on the dedicated
  # anycast IPv4 + this network's fan-out port (the LISTEN port), so public peers gossip the relay
  # and dial in. Unset ⇒ no `advertise=` key ⇒ PeerSharing willingness 0 (the prior behaviour).
  adv=""
  if [ -n "${PUBLIC_IP:-}" ]; then
    adv=",advertise=${PUBLIC_IP}:${listen}"
  fi

  # Custom-magic networks (e.g. leios / 164) that NetworkTarget does not know by name set <NET>_MAGIC;
  # emit magic=<n> so RelayMain resolves the magic explicitly instead of from the network name.
  mag=""
  if [ -n "${netmagic:-}" ]; then
    mag=",magic=${netmagic}"
  fi

  # #89: OUTBOUND peering — when <NET>_BOOTSTRAP is set, DIAL these public relays (host:port|…) with
  # PeerSharing so real pools discover our reachable advertised address, dial us, and pull our chain
  # (a serve+swarm-only relay is invisible on a sparse net). Unset ⇒ no bootstrap (prior behaviour).
  boot=""
  bval=$(printenv "${up}_BOOTSTRAP" 2>/dev/null || true)
  if [ -n "$bval" ]; then
    boot=",bootstrap=${bval}"
  fi

  # #96: PROXY protocol — when <NET>_PROXY_PROTO is set (this network's fan-out [[services.ports]]
  # has `handlers = ["proxy_proto"]` in fly.toml), the fly edge proxy prepends the real client IP to
  # each forwarded external connection, so append `proxy-proto` and the relay reads it at accept to
  # recover the real IP for the external-vs-6PN gauge (#89). The fly.toml handler and this flag MUST
  # be flipped together: a handler with no `proxy-proto` breaks external peers (header fed to the
  # mux); `proxy-proto` with no handler rejects them (expected-but-absent). Unset ⇒ off.
  pp=""
  ppval=$(printenv "${up}_PROXY_PROTO" 2>/dev/null || true)
  if [ -n "$ppval" ]; then
    pp=",proxy-proto"
  fi

  # Upstream role: the producer dials IN (upstream-listen, topology i — default) OR we dial it (upstream).
  if [ -n "$ulisten" ]; then
    spec="${net}:listen=${listen},upstream-listen=${ulisten},pool-cold-vkey=${vkey},swarm,body-store=disk,body-dir=/data/${net},tx-buffer-max-bytes=${RELAY_TX_BUFFER_MAX_BYTES}${adv}${mag}${boot}${pp}"
    role="upstream-listen ${ulisten}"
  elif [ -n "$upstream" ]; then
    spec="${net}:listen=${listen},upstream=${upstream},pool-cold-vkey=${vkey},swarm,body-store=disk,body-dir=/data/${net},tx-buffer-max-bytes=${RELAY_TX_BUFFER_MAX_BYTES}${adv}${mag}${boot}${pp}"
    role="upstream ${upstream}"
  else
    printf '✗ neither %s_UPSTREAM_LISTEN nor %s_UPSTREAM is set for %s — the producer must either dial IN\n' "$up" "$up" "$net" >&2
    printf '  (set %s_UPSTREAM_LISTEN=<port>) or be dialled (set %s_UPSTREAM=<host:port>).\n' "$up" "$up" >&2
    exit 1
  fi

  if [ "${RELAY_DRY_RUN:-0}" != "1" ]; then
    mkdir -p "/data/${net}"
  fi
  set -- "$@" --net "$spec"
  SUMMARY="${SUMMARY}${SUMMARY:+ }${net}[fan-out ${listen}, ${role}]"
done
IFS=$OLDIFS

if [ "$#" -eq 0 ]; then
  echo "✗ RELAY_NETWORKS=\"$RELAY_NETWORKS\" produced no networks — check the per-network env." >&2
  exit 1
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
# A fly "256mb" microVM exposes only ~207 MiB (MemTotal) and the kernel OOM-kills the JVM around ~150
# MiB RSS (page cache + fly init + the raw-TCP proxies eat the rest). Cap the heap with an EXPLICIT -Xmx
# and make SerialGC give empty heap BACK (Min/MaxHeapFreeRatio) so committed tracks the live set. With
# body-store=disk every network's bodies are off-heap on /data, so the heap is just the per-network
# header windows + offset indices — a few MB even across preview + preprod; JVM_XMX=160m leaves a wide
# margin under the kill line. NativeMemoryTracking=summary lets a manual `jcmd … VM.native_memory` show
# the off-heap breakdown if RSS climbs.
: "${JVM_XMX:=160m}"
JVM="-XX:+UseContainerSupport -Xmx${JVM_XMX} -XX:+UseSerialGC \
 -XX:MinHeapFreeRatio=5 -XX:MaxHeapFreeRatio=20 \
 -XX:MaxMetaspaceSize=96m -XX:ReservedCodeCacheSize=32m -XX:MaxDirectMemorySize=64m -Xss512k \
 -XX:NativeMemoryTracking=summary -XX:+ExitOnOutOfMemoryError"

# The Gradle application launcher (bin/node-app) layers JAVA_OPTS on top of its baked-in default args.
export JAVA_OPTS="$JVM"

if [ "${RELAY_DRY_RUN:-0}" = "1" ]; then
  printf 'RELAY_MODE=multi-network\n'
  printf 'SUMMARY=%s\n' "$SUMMARY"
  for arg in "$@"; do
    printf 'ARG=%s\n' "$arg"
  done
  printf '/opt/node-app/bin/node-app --relay-mode'
  for arg in "$@"; do
    printf ' %s' "$arg"
  done
  printf '\n'
  exit 0
fi

echo "🛰  bean multi-network light relay (256 MB): ${SUMMARY}"
exec /opt/node-app/bin/node-app --relay-mode "$@"
