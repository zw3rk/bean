---
type: Plan
title: "Relay backhaul stability and sentry health follow-ups"
---

# Relay backhaul stability and sentry health follow-ups

This is the remaining work after the relay ingress deep-backfill code fix. Keep these tracks
separate: the relay code can be correct while the live producer-to-ingress path is still too flaky
to converge, and sentry needs its own health pass rather than being inferred from relay behaviour.

## 1. Stabilise the `:4002` producer to relay-ingress backhaul

Problem: preprod producer and socat egress stayed healthy, but the Fly relay's preprod upstream
listen path (`:4002`) showed repeated `fly-proxy-p2p/tls/tcp-backhaul` disconnects/stalls. A
correct follow loop cannot converge if the link repeatedly dies during hot-window backfill.

Work items:

- Identify whether the failures are anycast route movement, fly-proxy p2p behaviour, relay OOM /
  memory pressure during backfill, or a producer-side dial/reconnect issue.
- Capture per-machine evidence during a failing run: ingress region, producer dial target, Fly logs,
  JVM RSS/heap, connection churn, and relay window depth.
- Test one non-anycast upstream path before changing relay code again: producer dials a specific
  machine/region or a stable per-region DNS target instead of the shared anycast IPv4.
- Decide whether the producer should dial multiple regional ingresses so one unstable path cannot
  starve the whole fleet.

Acceptance:

- A relay ingress can hold a producer connection long enough to fill the configured window and then
  stay within live-tip tolerance for at least one sustained observation window.
- The result is recorded with per-machine `RelayProbeMain` evidence, not only anycast probing.

## 2. Run an independent `bean-sentry` health pass

Problem: the owner requirement is that both the fan-out relay and `bean-sentry` work properly.
The relay investigation did not validate sentry capture, peer health, upload/spool health, or
central ingestion.

Work items:

- Check each deployed sentry machine per network for process liveness, peer count, observed block
  headers, observed tx events, spool backlog, upload success rate, and central ingest acknowledgements.
- Verify that sentry observations are not distorted by the relay path under test. When diagnosing
  relay, sentry should preferably observe independent public peers as well as the bean relay.
- Confirm sentry central services (`ingest`, `enricher`, `forktracker`, API/stream where deployed)
  are consuming current data and reporting sensor freshness.
- Record a separate sentry health report with exact machine IDs/regions, commands, timestamps, and
  pass/fail criteria.

Acceptance:

- For each target network, at least one sentry per intended region reports fresh block observations
  and successful uploads through the central pipeline.
- Any missing regions or stale sensors are tracked as sentry issues, not folded into relay RCA.
