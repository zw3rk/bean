#!/bin/sh
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Assemble the JVM tuning (JAVA_OPTS) + one --net spec PER NETWORK from 12-factor env vars (fly.toml
# [env]) and exec the crypto-free MULTI-NETWORK light fan-out relay. ONE process serves every network
# in RELAY_NETWORKS (preview + preprod + leios) on its own ports — mirroring how the bean-sentry runs
# preview+preprod+mainnet on a single 256 MB box. NO native crypto is loaded — Main routes --relay-mode
# to RelayMain before any libsodium downcall — so a plain headless JRE suffices.
#
# This is the sole `relays` fly process group (fly.toml [processes]). leios (magic 164, fan-out :3003,
# upstream-listen :4003) is now the THIRD RELAY_NETWORKS entry served by this same JVM (#101) — the
# separate `leios` group + entrypoint-leios-relay.sh were retired. Per-network FAULT ISOLATION (#101
# A1-A6) means one net stalling/failing never takes the others down: start-what-you-can startup,
# per-net watchdog/accept hardening, escalating reconnect backoff, and a 4-MiB catch-up byte bound.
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
  # Per-net tx-buffer cap: prefer <NET>_TX_BUFFER_MAX_BYTES (so one net — e.g. leios, whose blocks
  # differ — can be tuned independently), falling back to the global RELAY_TX_BUFFER_MAX_BYTES. This
  # is the one item the leios entrypoint expressed that the generic loop did not (both 8388608 today,
  # so the fallback is byte-identical to the prior behaviour).
  txbuf=$(printenv "${up}_TX_BUFFER_MAX_BYTES" 2>/dev/null || true)
  : "${txbuf:=$RELAY_TX_BUFFER_MAX_BYTES}"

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
    spec="${net}:listen=${listen},upstream-listen=${ulisten},pool-cold-vkey=${vkey},swarm,body-store=disk,body-dir=/data/${net},tx-buffer-max-bytes=${txbuf}${adv}${mag}${boot}${pp}"
    role="upstream-listen ${ulisten}"
  elif [ -n "$upstream" ]; then
    spec="${net}:listen=${listen},upstream=${upstream},pool-cold-vkey=${vkey},swarm,body-store=disk,body-dir=/data/${net},tx-buffer-max-bytes=${txbuf}${adv}${mag}${boot}${pp}"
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

# --- heap + native right-sizing (see the sentry entrypoint's RCA + the 2026-07-13 relay OOM RCA) ------
# A fly "256mb" microVM exposes only ~207 MiB (MemTotal) and the kernel OOM-kills the JVM around ~150
# MiB RSS (page cache + fly init + the raw-TCP proxies eat the rest). The relays group restart-looped
# every ~45-90 min with `exit 137, oom_killed=false` — a KERNEL SIGKILL on a page-commit fault (NOT a
# heap-full OOM, which would exit cleanly via +ExitOnOutOfMemoryError). Root cause (audit
# 2026-07-13, lode/handoff/2026-07-13-preview-adoption-diffusion-reach.md): the JVM ceilings were
# OVERSUBSCRIBED — 160m heap + 96m meta + 32m code + 64m direct = ~352m of reservation whose committed
# SUM crosses the ~150 MiB kill line under load. There is NO code leak (all relay maps/buffers are
# bounded + evicted; the path is all virtual threads; no mmap). Two right-sizing levers, chosen to NOT
# reduce MAX_CONNECTIONS (that would throttle the fan-out this box exists for):
#   1. -Djdk.nio.maxCachedBufferSize=16384 — the dominant NATIVE lever. StreamBearer's Socket
#      InputStream/OutputStream I/O borrows per-virtual-thread cached DIRECT ByteBuffers (sun.nio.ch);
#      each of the up-to-2×MAX_CONNECTIONS serving vthreads caches buffers sized to its peak SDU
#      (≤64 KB) → tens of MB of off-heap RSS that scales with the concurrent-peer high-water. Capping
#      the cache at 16 KB drops that to a few MB (larger reads just allocate+free per call — a tiny
#      throughput cost a fan-out relay easily absorbs), and holds direct memory well under the cap.
#   2. Tighter ceilings so committed cannot balloon: heap 160→128m (live set is only a few MB with
#      body-store=disk, so 128m is still >30× headroom + room for transient BlockFetch reassembly),
#      direct 64→32m, metaspace 96→72m. Keeps +ExitOnOutOfMemoryError so a genuine heap-full now exits
#      CLEANLY + visibly instead of a mid-commit SIGKILL. NativeMemoryTracking=summary stays on for
#      `jcmd … VM.native_memory` once fly-ssh access is restored (to confirm which region was climbing).
: "${JVM_XMX:=128m}"
JVM="-XX:+UseContainerSupport -Xmx${JVM_XMX} -XX:+UseSerialGC \
 -XX:MinHeapFreeRatio=5 -XX:MaxHeapFreeRatio=20 \
 -XX:MaxMetaspaceSize=72m -XX:ReservedCodeCacheSize=32m -XX:MaxDirectMemorySize=32m -Xss512k \
 -Djdk.nio.maxCachedBufferSize=16384 \
 -XX:NativeMemoryTracking=summary -XX:+ExitOnOutOfMemoryError"

# 2026-07-17 freshness canary: when NETWORK_FOLLOW is set, the relay ALSO network-follows the
# bootstrap into each net's window (shared-window swarm policy) so the served window stays fresh
# between the producer's forge-triggered block-pushes (else it freezes at bean's last forge and a
# leader can't intersect it). Set as a PER-MACHINE env on the canary only; unset ⇒ prior behaviour.
if [ -n "${NETWORK_FOLLOW:-}" ]; then
  JVM="$JVM -Dbean.relay.networkFollow=true"
fi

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
