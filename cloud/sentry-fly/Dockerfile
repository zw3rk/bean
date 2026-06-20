# Minimal bean-sentry edge-agent image for fly.io.
#
# `make sentry-fly-deploy` runs `make sentry-dist` and copies the pure-JDK `sentry-agent` bundle
# next to this Dockerfile, then `fly deploy` builds it on fly's remote builder (no local docker).
# eclipse-temurin:25-jre is a HEADLESS JRE 25 (no desktop libs) — far smaller than the nix full-JDK
# image and right for a small VM. The agent has no native deps, so a plain JRE suffices.
FROM eclipse-temurin:25-jre

COPY sentry-agent /opt/sentry-agent
COPY entrypoint.sh /entrypoint.sh
COPY mem.sh /mem.sh
RUN chmod +x /entrypoint.sh /mem.sh && mkdir -p /data

WORKDIR /data
ENTRYPOINT ["/entrypoint.sh"]
