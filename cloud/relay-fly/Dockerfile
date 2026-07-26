# Minimal cardano-bean "light relay" image for fly.io.
#
# `make relay-fly-deploy` runs `make dist-relay` and copies the lean `relay-app` installDist bundle
# (bin/relay-app launcher + lib/) next to this Dockerfile, then `fly deploy` builds it on fly's remote
# builder (no local docker). eclipse-temurin:25-jre is a HEADLESS JRE 25 (no desktop libs) — far
# smaller than the nix full-JDK image and right for a small VM. The relay distribution has no native
# crypto or validating-node dependencies, so a plain JRE suffices.
FROM eclipse-temurin:25-jre

# jemalloc: the JVM's native (glibc) heap — the [heap] region, ~30 MiB and growing with connection/I/O
# volume (sentry RCA 2026-06-25, smaps) — is retained by glibc and not returned to the OS, which on a
# small microVM is a chunk of the OOM budget. jemalloc returns freed native memory aggressively (decay-
# tuned in entrypoint.sh). Preloaded there; harmless if absent (falls back to glibc + MALLOC_ARENA_MAX).
RUN apt-get update \
    && apt-get install -y --no-install-recommends libjemalloc2 \
    && rm -rf /var/lib/apt/lists/*

COPY relay-app /opt/relay-app
# CUT-04 boundary: entrypoint-leios.sh still stages the zw3rk /opt/node-app distribution beside the
# Bitgongjakso relay. Treat it as a separately pinned node-distribution input, not a relay source
# dependency. The monorepo dist-relay target still assembles both inputs locally; CUT-04 converts
# that staging step to the external pinned artifact before claiming a standalone Bitgongjakso
# packaging closure.
COPY node-app /opt/node-app
COPY entrypoint.sh /entrypoint.sh
COPY entrypoint-leios.sh /entrypoint-leios.sh
COPY mem.sh /mem.sh
RUN chmod +x /entrypoint.sh /entrypoint-leios.sh /mem.sh && mkdir -p /data

WORKDIR /data
# ONE fly process group (fly.toml [processes], #101) runs this image:
#   relays → /entrypoint.sh   (light multi-network fan-out; relay-app; preview+preprod
#                              +leios in ONE JVM — leios producer dials in on :4003, RB chain fans out
#                              on :3003, exactly like preview/preprod on :400x/:300x).
# entrypoint-leios-relay.sh (the old separate `leios`-group producer-dial-in relay) is RETIRED — leios
# folded into entrypoint.sh's RELAY_NETWORKS. entrypoint-leios.sh (the LeiosFollowMain public-hub
# follower) is kept for §7 EB-observability only; no process group uses it.
# fly's [processes] command REPLACES this CMD per group, so there is no JSON ENTRYPOINT to append to.
# CMD is the sensible default for a bare `docker run` (→ the light relay).
CMD ["/entrypoint.sh"]
