# Minimal cardano-bean "light relay" image for fly.io.
#
# `make relay-fly-deploy` runs `make dist-relay` and copies the pure-JDK `node-app` installDist bundle
# (bin/node-app launcher + lib/) next to this Dockerfile, then `fly deploy` builds it on fly's remote
# builder (no local docker). eclipse-temurin:25-jre is a HEADLESS JRE 25 (no desktop libs) — far smaller
# than the nix full-JDK image and right for a small VM. The relay is CRYPTO-FREE — Main routes
# `--relay-mode` to RelayMain BEFORE any libsodium downcall — so it has no native deps and a plain JRE
# suffices (unlike the validating node; see node-app/.../node/relay/RelayMain.java).
FROM eclipse-temurin:25-jre

# jemalloc: the JVM's native (glibc) heap — the [heap] region, ~30 MiB and growing with connection/I/O
# volume (sentry RCA 2026-06-25, smaps) — is retained by glibc and not returned to the OS, which on a
# small microVM is a chunk of the OOM budget. jemalloc returns freed native memory aggressively (decay-
# tuned in entrypoint.sh). Preloaded there; harmless if absent (falls back to glibc + MALLOC_ARENA_MAX).
RUN apt-get update \
    && apt-get install -y --no-install-recommends libjemalloc2 \
    && rm -rf /var/lib/apt/lists/*

COPY node-app /opt/node-app
COPY entrypoint.sh /entrypoint.sh
COPY entrypoint-leios.sh /entrypoint-leios.sh
COPY mem.sh /mem.sh
RUN chmod +x /entrypoint.sh /entrypoint-leios.sh /mem.sh && mkdir -p /data

WORKDIR /data
# ONE fly process group (fly.toml [processes], #101) runs this image:
#   relays → /entrypoint.sh   (light multi-network fan-out; --relay-mode → RelayMain; preview+preprod
#                              +leios in ONE JVM — leios producer dials in on :4003, RB chain fans out
#                              on :3003, exactly like preview/preprod on :400x/:300x).
# entrypoint-leios-relay.sh (the old separate `leios`-group producer-dial-in relay) is RETIRED — leios
# folded into entrypoint.sh's RELAY_NETWORKS. entrypoint-leios.sh (the LeiosFollowMain public-hub
# follower) is kept for §7 EB-observability only; no process group uses it.
# fly's [processes] command REPLACES this CMD per group, so there is no JSON ENTRYPOINT to append to.
# CMD is the sensible default for a bare `docker run` (→ the light relay).
CMD ["/entrypoint.sh"]
