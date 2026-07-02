---
type: Plan
title: "Relay metrics tracking — instrument the full diffusion + relay-fleet health"
date: 2026-07-02
---

# Relay metrics tracking — plan

> **Why now.** We are moving bean's datacenter fan-out from the `socat`/WireGuard forwarder (a crutch
> to retire) onto the `bean-relays` fly app (the strategic path) — and the `bean-sentry` app alongside.
> But our forge-diffusion instrumentation is **blind to the relay egress**, so as we lean on the relay
> the forge PDF increasingly, and misleadingly, shows "0 diffusion" while the relay does the work. This
> plan makes the whole diffusion picture — and relay fleet health — observable. It is a **plan only**;
> implementation is phased below.

## 0. The concrete gap (measured 2026-07-02)

- `forge-diffusion-<net>.csv` records `announce_ms` (first header roll to a follower) and `n_pulls`
  (BlockFetch pulls). Both are fed only by `LoggingChainReader` (`onServedForward`/`block` →
  `DiffusionObserver.onAnnounce`/`onPull`), which wraps exactly two serving paths: **inbound consumers**
  (`RelayServer` / `FullNodeMain`) and **outbound-bidirectional** (`MultiPeerFollower`).
- The `--relay` **egress** (`RelayUpstreamClient`, producer → fly relay `:4001`/`:4002`) has **no**
  `DiffusionObserver` hooks. So when a block reaches the network via the relay, forge-diffusion logs
  `announce=blank, n_pulls=0` even though the block LANDED. Proven live: after the relay went healthy
  (~10:10Z), preview forges flipped to `n_pulls=0` while landing; preprod will do the same once it
  forges post-convergence.
- We also have **no standing relay-fleet health metrics**: per-region tip/lag, swarm-mesh health,
  real-external-peer counts, and `:4002` backhaul stalls are only visible via ad-hoc per-machine
  `RelayProbeMain` over `fly ssh` — not scrapable, not historical.

## 1. Goals

1. **Attribute every forged block's diffusion by PATH** — socat-inbound vs outbound-bidirectional vs
   relay-egress — so the forge PDF stays truthful as socat is retired.
2. **Standing relay-fleet health** — per-network, per-region tip/lag, swarm health, real external
   peers, backhaul health — without `fly ssh` archaeology.
3. **Feed both the forge PDF and the observatory** (`sentry.kalxas.com`) from the same signals.

## 2. Non-goals

- The relay follow-engine fix (done — reconnect-safe deep-backfill, `f0649d4d4`, #87).
- The `:4002` fly-proxy backhaul **stability** fix (separate infra followup —
  `relay-backhaul-and-sentry-health-followups.md`). This plan **measures** backhaul health; it does
  not fix the proxy.
- Sentry-specific metrics (its own health pass), except where the transport is shared.

## 3. What to instrument

### A. Producer-side: close the `--relay` egress blind spot (highest value, smallest change)

- Thread a `DiffusionObserver` into `RelayUpstreamClient` so the producer records, per forged block:
  - **relay-announce**: when the relay is served the new header over the upstream link.
  - **relay-pull**: when the relay `BlockFetch`es the block.
- Tag each `DiffusionObserver` event with a **path** enum: `SOCAT_INBOUND` | `OUTBOUND_BIDIRECTIONAL`
  | `RELAY_EGRESS`. `DiffusionTracker` aggregates per-block per-path.
- Extend `forge-diffusion-<net>.csv`: either add `relay_announce_ms` / `relay_n_pulls` columns, or a
  compact `path_breakdown` field (e.g. `socat=3,relay=1`). Keep the existing columns for continuity.

### B. Relay-side: `bean-relays` fleet health (the app itself)

Emit structured, scrapable metrics from each machine (per network on the 4-port model):

- **Chain position**: served tip slot + lag vs the producer's tip (the number `RelayProbeMain` gets).
- **Swarm health**: for each sibling follow — connected? last-advanced? the `bf.i r0/s0`
  (zero-block-fetch) churn rate; the deep-backfill **one-shot claim** state (did it fire / hold?).
- **Real external peers**: count of DISTINCT non-`fdaa:` (non-fly-6PN) peers pulling on `:3001`/`:3002`
  — the "0 external peers" signal that told us the relay was a dead-end. This is the key
  retire-socat readiness metric.
- **Backhaul health**: producer→relay `:4001`/`:4002` link — connected? **data actually flowing?**
  (detect the `fly-proxy-p2p/tls/tcp-backhaul` stall = ESTABLISHED-but-no-bytes). A cheap detector:
  bytes-received-since-last-tick on the upstream-follow, or an application keepalive round-trip.

### C. Unified relay-health probe (replace ad-hoc `RelayProbeMain`)

- A `make relay-fly-health` target that queries **all** machines (per region) for A+B and prints a
  one-screen fleet table: region | net | tip lag | external peers | backhaul ok? | swarm ok?.
- Reuse `RelayProbeMain`'s handshake+ChainSync probe as the transport; aggregate across machines
  instead of one `fly ssh` at a time. Anycast is misleading — always probe each machine's localhost.

### D. Forge-outcome attribution

- In `forge-outcomes-<net>.csv` / the PDF, annotate each forged block with its **dominant diffusion
  path** (from A). Lets us watch the relay's share rise as we retire socat, and catch regressions
  (e.g. relay share drops to 0 → backhaul stalled).

## 4. Where (files)

- Producer: `RelayUpstreamClient` (+`DiffusionObserver`), `DiffusionTracker` / `DiffusionObserver`
  (path dimension), the forge-diffusion CSV writer (`FullNodeMain` / wherever it lands), `LoggingChainReader`
  (tag its path).
- Relay app: `RelayService`, `RelaySwarm`, `RelayUpstreamListener`, `RelayHealthCheck` (extend), plus a
  metrics emitter (structured log lines and/or a tiny HTTP metrics endpoint).
- Tooling: `Makefile` (`relay-fly-health`), `scripts/regen-forge-pdfs.sh` (new columns),
  `node-app/.../forge-metrics.R` (path breakdown in the PDF).
- Observatory: `cloud/sentry-api-cf` panels for the relay-fleet table + external-peer trend.

## 5. Data model

- `forge-diffusion-<net>.csv`: append per-path announce/pull (keep legacy columns).
- `relay-health-<net>.csv` (or a metrics stream): `ts, region, net, served_tip_slot, lag_slots,
  external_peers, internal_peers, backhaul_ok, swarm_lagging_siblings, deep_backfill_claimed`.

## 6. Transport (constraint: 256 MB relay boxes)

- Prefer **structured log lines** scraped by the existing sentry/observatory pipeline over a heavy
  metrics server. If an endpoint is warranted, a minimal `/metrics` (text) on an existing port, gated
  to keep the heap tiny (the relay is `-Xmx160m`).

## 7. Phasing (ship incrementally)

1. **Phase 1 — close the blind spot** (A): `RelayUpstreamClient` diffusion hooks + path tagging + CSV
   column. Small, high-value; makes the forge PDF truthful. **TDD:** a forge diffused via relay-egress
   records a non-zero relay metric (regression for the exact gap found today).
2. **Phase 2 — relay-fleet health** (B + C): per-machine chain/swarm/external-peer/backhaul metrics +
   `make relay-fly-health`.
3. **Phase 3 — attribution + PDF** (D): dominant-path per forge; PDF/observatory surfacing.
4. **Phase 4 — observatory panels**.

## 8. Testing

- Unit: `DiffusionObserver` fires with `path=RELAY_EGRESS` when the relay is served/pulls over the
  upstream link; path tagging is correct for all three paths.
- Integration/regression: drive a forge whose only egress is the relay link → assert the relay metric
  is recorded (the blind spot cannot silently return).
- Relay health: a machine behind its producer / with 0 external peers / with a stalled backhaul is
  reported as such by `relay-fly-health`.

## 9. Open questions / dependencies

- **Backhaul stall detection** granularity — heartbeat interval vs bytes-since-tick; must not add
  meaningful load on the 256 MB box.
- **Metrics transport** — reuse the sentry ingest (ClickHouse) vs a new stream? Coordinate with the
  sentry health pass.
- Relates to: #87 (relay follow-engine, done), the `:4002` backhaul infra followup, and the sentry
  health followup (`relay-backhaul-and-sentry-health-followups.md`).
- **Retire-socat readiness gate**: the external-peer count (B) is the metric that tells us when the
  relay mesh is carrying enough real peers to drop the socat forwarder — make it a first-class number.
