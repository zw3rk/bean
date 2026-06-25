# Minimal bean-sentry edge-agent image for fly.io.
#
# `make sentry-fly-deploy` runs `make sentry-dist` and copies the pure-JDK `sentry-agent` bundle
# next to this Dockerfile, then `fly deploy` builds it on fly's remote builder (no local docker).
# eclipse-temurin:25-jre is a HEADLESS JRE 25 (no desktop libs) — far smaller than the nix full-JDK
# image and right for a small VM. The agent has no native deps, so a plain JRE suffices.
FROM eclipse-temurin:25-jre

# jemalloc: the JVM's native (glibc) heap — the [heap] region, ~30 MiB and growing with connection/I/O
# volume (RCA 2026-06-25, smaps) — is retained by glibc and not returned to the OS, which on a 207 MiB
# microVM is a chunk of the OOM budget. jemalloc returns freed native memory aggressively (decay-tuned
# in entrypoint.sh). Preloaded there; harmless if absent (falls back to glibc + MALLOC_ARENA_MAX).
RUN apt-get update \
    && apt-get install -y --no-install-recommends libjemalloc2 \
    && rm -rf /var/lib/apt/lists/*

COPY sentry-agent /opt/sentry-agent
COPY entrypoint.sh /entrypoint.sh
COPY mem.sh /mem.sh
RUN chmod +x /entrypoint.sh /mem.sh && mkdir -p /data

WORKDIR /data
ENTRYPOINT ["/entrypoint.sh"]
