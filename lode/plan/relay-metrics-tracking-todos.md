---
type: Plan
title: "Relay metrics tracking — discrete work packages + parallelization partition"
date: 2026-07-03
---

# Relay metrics tracking — discrete work packages

> **Scope.** This is the executable break-down of [relay-metrics-tracking.md](relay-metrics-tracking.md)
> (#88, sections A/B/C/D) into DISCRETE, independently-implementable packages, each with a TDD
> spec and acceptance criteria, plus a parallelization partition so separate agents can implement
> disjoint packages concurrently. **Plan only — no source is edited here.**
>
> **Why now.** We forge on preview + preprod (darwin-2) and fan out via the `bean-relays` fly fleet
> (`cloud/relay-fly`). #89 (RelayBootstrapDialer) just made the relay dial IOG bootstrap relays and
> PeerSharing-advertise its reachable address. We lose forged blocks to "Δ>5 propagation losses". We
> need to MEASURE propagation + adoption end-to-end — including through the fly relay — to know
> whether #89 is actually carrying blocks to real pools.

## 0. Verified code facts (the seams these packages hang on)

Producer side (`node-app`, the darwin-2 full node):

- `DiffusionObserver` (`com.zw3rk.bean.node.DiffusionObserver`) — interface with `onAnnounce(hash,
  slot, peer)` / `onPull(hash, slot, peer)`. **No path dimension.**
- `DiffusionTracker` (`com.zw3rk.bean.node.DiffusionTracker`) — implements `DiffusionObserver`;
  writes `forge-diffusion-<net>.csv`. Header today:
  `forged_iso,slot,block_no,hash,announce_ms,n_pulls,pull1_ms…pull10_ms,ready_consumers`. Has a
  package-private test seam ctor `(LongSupplier nowNanos, Consumer<String> csvSink, long flushAfterMillis,
  boolean autoFlush)` and a pure `diffusionCsvRow(...)`. Trailing-column discipline (#48): new columns
  are appended at the END so old rows still parse.
- `LoggingChainReader` (`…node.relay.LoggingChainReader`) — per-connection `ChainReader` decorator;
  `onServedForward` → `diffusion.onAnnounce`, `block` → `diffusion.onPull`. Wired on the **inbound**
  `RelayServer` path (`FullNodeMain.java:585`) and the **outbound-duplex** `MultiPeerFollower` path.
- **THE GAP (A):** the `--relay` egress is uninstrumented. `FullNodeMain.startRelayClients` (`FullNodeMain.java:178-228`)
  calls `RelayUpstreamClient.serve(… backfillReader …)` → `N2nDuplex.start(mux, reader, mempool)` →
  `N2nResponders.start(mux, reader, mempool)`; `reader` is a bare `ChainDbChainReader` (the backfill
  reader), **never wrapped in `LoggingChainReader`**. Ordering hazard: `startRelayClients` runs at
  `FullNodeMain.java:326`, but the `DiffusionTracker` is constructed later at `FullNodeMain.java:569`.
- Forge stage timings: `ProducerService` writes `forge-metrics-<net>.csv`
  (`ts_iso,slot,block_no,pool,…,hash`). Forge OUTCOMES (`forge-outcomes.csv`:
  `block,hash,outcome,slot_gap,loss_kind`) are produced by `scripts/forge-outcomes.sh` (Koios:
  landed / slot_battle / height_battle, Δ=5) and rendered by `scripts/forge-metrics.R`.

Relay side (`node-app` relay classes, run crypto-free via `--relay-mode` on the fly fleet):

- `RelayMain` → `MultiNetworkRelay.services()` → per-network `RelayService` → `RelayServer` (public
  fan-out) + `RelayUpstreamListener` (producer dial-in) + `RelaySwarm` (6PN sibling follow) +
  `WindowedChainReader`.
- `RelayServer` (`network-protocols/…/relay/RelayServer.java`) exposes `activeConnections()` and takes
  `onPeerConnected`/`onPeerDisconnected` `Consumer<String>` callbacks (peer label = `inbound:<remoteSocketAddress>`).
  In `RelayService` these are wired to bare `println` (`RelayService.java:197-199`). The per-peer reader
  is the identity `(base, peer) -> base` (`RelayService.java:197`). **No heartbeat, no external-vs-6PN
  classification.**
- `WindowedChainReader` implements `ChainReader`, so `window.tip()` gives the served tip — samplable
  over time for a lag/advance signal.
- `RelayHealthCheck.probe(...)` → `Result(reachable, version, carriesOurChain, relayTipSlot, latencyMillis, detail)`;
  `RelayProbeMain` (build task `:node-app:relayProbe -PprobeArgs="host port magic [tipSlot tipHashHex]"`)
  is a one-shot CLI shell around it — one machine at a time, over `fly ssh`.
- Reusable transport pattern: `LiveMetrics` + `MetricsServer` (HTTP `/metrics`) already exist on the
  producer's `--metrics-port`.

Tests: JUnit 5 under `node-app/src/test/…`; integration/live under `…*IT.java` /
`…TcpTest.java`. No `src/propertyTest` set exists in `node-app` (jqwik property tests live in other
modules). Existing neighbours: `DiffusionTrackerTest`, `LoggingChainReaderTest`, `N2nDuplexTest`,
`N2nRespondersTest`, `RelayServiceTest`, `RelayHealthCheckTest`, `Regression_136_quiet_stall_preserves_diffusion`.

---

## Package A1 — Diffusion path model + forge-diffusion path columns

**Metric/capability.** Introduces a `DiffusionPath` dimension (`INBOUND` | `OUTBOUND_DUPLEX` |
`RELAY_EGRESS`) end-to-end in the diffusion telemetry, and adds the two egress columns to
`forge-diffusion-<net>.csv`. Answers: *of a forged block's announce/pulls, how many went out over the
`--relay` egress vs the directly-served paths?* This is the schema/foundation the egress wiring (A2)
and the PDF attribution (D) build on.

**Files created/edited.**
- EDIT `node-app/src/main/java/com/zw3rk/bean/node/DiffusionObserver.java` — add a
  `enum DiffusionPath { INBOUND, OUTBOUND_DUPLEX, RELAY_EGRESS }` (nested or sibling file
  `DiffusionPath.java`) and **additive** path-tagged default methods
  `onAnnounce(hash, slot, peer, DiffusionPath)` / `onPull(hash, slot, peer, DiffusionPath)`; keep the
  existing 3-arg methods delegating with a default of `INBOUND` for full back-compat.
- EDIT `node-app/src/main/java/com/zw3rk/bean/node/DiffusionTracker.java` — per-`Entry`
  RELAY_EGRESS buckets (`relayAnnounceNanos` AtomicLong + `relayPullNanos` list, mirroring the existing
  direct buckets); route the path-tagged observer calls to the right bucket; append
  `relay_announce_ms,relay_n_pulls` to `CSV_HEADER` (AFTER `ready_consumers`) and to `diffusionCsvRow(...)`.
- NEW (optional) `node-app/src/main/java/com/zw3rk/bean/node/DiffusionPath.java` if not nested.
- EDIT `node-app/src/main/java/com/zw3rk/bean/node/relay/LoggingChainReader.java` — add a
  `DiffusionPath` field (new ctor param; existing ctors default to `INBOUND`); `onServedForward`/`block`
  call the path-tagged observer methods with the bound path.

**TDD (write first).**
- EDIT `node-app/src/test/java/com/zw3rk/bean/node/DiffusionTrackerTest.java`:
  - `recordsRelayEgressAnnounceAndPullsInSeparateColumns` — register a block; call
    `onAnnounce(...,RELAY_EGRESS)` + two `onPull(...,RELAY_EGRESS)`; flush; assert the row has blank
    `announce_ms`/`n_pulls=0` but populated `relay_announce_ms` and `relay_n_pulls=2`.
  - `directAndRelayPathsAreCountedIndependently` — mix `INBOUND` and `RELAY_EGRESS` events on one
    block; assert both column groups are correct and independent.
  - `csvRowIsBackCompatWhenNoEgress` (negative) — a block with only direct events flushes with the two
    new columns EMPTY, and the first 17 fields are byte-identical to the pre-A1 format (positional
    readers unaffected).
  - `pureRowUnitTest` — extend the `diffusionCsvRow(...)` assertion for the two trailing fields
    (NaN/absent ⇒ empty).
- EDIT `node-app/src/test/java/com/zw3rk/bean/node/relay/LoggingChainReaderTest.java`:
  - `taggedObserverReceivesBoundPath` — wrap a `FakeReader` with path `RELAY_EGRESS`, drive
    `onServedForward` + `block`, assert a capturing `DiffusionObserver` saw `RELAY_EGRESS` on both.
  - `defaultCtorTagsInbound` (negative/back-compat) — a `LoggingChainReader` built with the legacy ctor
    reports `INBOUND`.

**Acceptance.** `forge-diffusion-<net>.csv` header gains `relay_announce_ms,relay_n_pulls`; a unit
test proves an egress-only forged block populates them while leaving the legacy columns blank; the
17-field prefix is unchanged (old R/tooling still parses).

**Size.** S. **Depends on.** none.

---

## Package A2 — Wire the `--relay` egress serve path into diffusion tracking

**Metric/capability.** Closes the measured blind spot: a forged block whose only egress is the fly
relay is recorded (`relay_announce_ms`/`relay_n_pulls` non-blank) instead of showing `announce=blank,
n_pulls=0` while it LANDS. Answers #89's core question: *is the relay actually announcing our header
and pulling our block?*

**Files created/edited.**
- EDIT `node-app/src/main/java/com/zw3rk/bean/node/relay/RelayUpstreamClient.java` — add an
  optional `DiffusionObserver` (default NOOP) param to `serve(...)`; wrap `chainToServe` in a
  `LoggingChainReader(..., diffusion, DiffusionPath.RELAY_EGRESS)` before handing it to `N2nDuplex.start`.
  (Alternatively pass a pre-wrapped reader from the caller — see A2 note below; pick one and keep the
  other overload back-compat.)
- EDIT `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java` — **resolve the ordering
  hazard**: construct the `ConsumerRegistry` + `DiffusionTracker` (currently `:564`/`:569`) BEFORE
  `startRelayClients` (`:326`), and thread the tracker into `startRelayClients` →
  `RelayUpstreamClient.serve(...)`. `startRelayClients` (`:178`) gains a `DiffusionObserver` param.
- EDIT (only if the wrap is done inside the duplex rather than in `RelayUpstreamClient`)
  `node-app/src/main/java/com/zw3rk/bean/node/relay/N2nDuplex.java` and
  `node-app/src/main/java/com/zw3rk/bean/node/relay/N2nResponders.java` — add an optional
  per-connection reader-wrap / `DiffusionObserver` so the responder half serves through the tagged
  reader. **Prefer wrapping in `RelayUpstreamClient`** to keep `N2nDuplex`/`N2nResponders` untouched
  (they are shared by `NodeFollower`/`MultiPeerFollower`); only touch them if the wrap cannot live in
  the client.

**TDD (write first).**
- NEW `node-app/src/test/java/com/zw3rk/bean/node/relay/Regression_88_relay_egress_diffusion_tracked.java`
  — the exact-gap regression: stand up a `RelayUpstreamListener`-style follower (or a fake upstream
  accepter) over loopback, run `RelayUpstreamClient.serve(...)` with a capturing `DiffusionTracker`,
  have the follower ChainSync-roll + BlockFetch a registered block, assert `relay_announce_ms` set and
  `relay_n_pulls ≥ 1`. Fails against pre-A2 (egress produces zero relay metrics).
- EDIT `node-app/src/test/java/com/zw3rk/bean/node/relay/RelayUpstreamClientTest.java`:
  - `servesThroughTaggedReader` — assert the reader handed to the duplex is a `LoggingChainReader`
    tagged `RELAY_EGRESS` (or that a served block fires the observer with `RELAY_EGRESS`).
  - `noObserverIsNoOp` (negative) — the legacy `serve(...)` overload without an observer serves
    identically and records nothing.
- EDIT `FullNodeMainTest`/relevant wiring test (or a focused `startRelayClients` unit) if one exists;
  otherwise assert the ordering via a small extracted helper that returns the wired reader.

**Acceptance.** On a producer with `--relay`, a forged block that diffuses only via the relay egress
writes a row with populated `relay_announce_ms`/`relay_n_pulls`; the regression test guards the blind
spot from returning.

**Size.** M. **Depends on.** A1 (needs `DiffusionPath` + the `LoggingChainReader` path ctor + the CSV
columns).

---

## Package B — Relay-side external-peer count + parked/lag heartbeat

**Metric/capability.** Standing, scrapable relay-fleet health emitted by each relay machine: served
tip slot + advance/lag, count of DISTINCT **external** (non-`fdaa:`/6PN, non-loopback) inbound peers
pulling on the fan-out port vs internal swarm peers, and a backhaul-liveness signal (is the served tip
advancing while a producer is connected?). Answers: *is #89 carrying REAL external pools, and is the
producer→relay backhaul actually flowing?* — the retire-socat readiness number.

**Files created/edited.**
- NEW `node-app/src/main/java/com/zw3rk/bean/node/relay/RelayPeerRegistry.java` — thread-safe
  set of active peer labels with a pure static classifier `isExternal(String label)` (false for
  `fdaa:`/6PN IPv6, loopback, link-local; true otherwise), exposing `externalCount()` / `internalCount()`.
- NEW `node-app/src/main/java/com/zw3rk/bean/node/relay/RelayHeartbeat.java` — a periodic emitter
  (interval + `LongSupplier servedTipSlot` + `IntSupplier externalPeers`/`internalPeers` +
  injected log sink + clock) that logs one structured line per network and derives `last_advanced_ms`
  (tip unchanged since last tick) as the backhaul-stall signal. Pure/unit-testable like `DiffusionTracker`.
- EDIT `node-app/src/main/java/com/zw3rk/bean/node/relay/RelayService.java` — replace the bare
  `println` connect/disconnect callbacks (`:197-199`) with `RelayPeerRegistry` `onConnect`/`onDisconnect`
  (still logging); start a `RelayHeartbeat` in `start()` fed by `window::tip` slot + the registry
  counts; stop it in `close()`.

**TDD (write first).**
- NEW `node-app/src/test/java/com/zw3rk/bean/node/relay/RelayPeerRegistryTest.java`:
  - `classifiesExternalIpv4AsExternal` / `classifiesFlyPrivate6pnAsInternal` /
    `classifiesLoopbackAsInternal` (positive + negative for the classifier).
  - `connectDisconnectMaintainsDistinctCounts` — connect two external + one 6PN, disconnect one,
    assert counts.
- NEW `node-app/src/test/java/com/zw3rk/bean/node/relay/RelayHeartbeatTest.java`:
  - `emitsTipPeersAndLag` — inject a rising tip + fixed peer counts, assert one line/interval with the
    fields.
  - `flagsStalledBackhaulWhenTipDoesNotAdvance` (negative) — hold the tip constant across ticks, assert
    the emitted `last_advanced_ms` grows / a stall flag trips.
- EDIT `node-app/src/test/java/com/zw3rk/bean/node/relay/RelayServiceTest.java`:
  - `externalPeerAppearsInHeartbeat` (TCP) — a loopback… (external-from-relay's-view) peer connects to
    `relay.listenPort()`; assert the registry/heartbeat reflects it. (Loopback counts as internal, so
    assert the count semantics deliberately, or inject a label classifier seam for the test.)

**Acceptance.** `fly logs` shows a periodic `🩺 relay[net] tip=<slot> lag=<n> ext_peers=<n> int_peers=<n>
backhaul=<ok|stalled>` line per network; the external-peer count is non-zero once a real pool pulls.
Scrapable by the existing sentry log ingest.

**Size.** M. **Depends on.** none (consumes existing `RelayServer` callbacks + `window.tip()`; does NOT
edit `RelayServer.java`).

---

## Package C — Unified relay-fleet health probe (`make relay-fly-health`)

**Metric/capability.** Replaces ad-hoc one-machine-at-a-time `RelayProbeMain` over `fly ssh` with a
single command that probes ALL relay machines (per region, per network) and prints a one-screen fleet
table: `region | net | reachable | tip_slot | lag | latency_ms`. Answers: *is the whole fleet serving
a current chain, or is a region behind / dead?*

**Files created/edited.**
- NEW `node-app/src/main/java/com/zw3rk/bean/node/relay/RelayFleetHealthMain.java` — reads a list
  of `host:port:magic` targets (arg/stdin/env), calls `RelayHealthCheck.probe(...)` per target
  concurrently (virtual threads), aggregates into a sorted table + a machine-readable summary line.
  Pure formatting extracted to a `RelayFleetHealthReport` helper for unit testing.
- EDIT `node-app/build.gradle.kts` — register a `relayFleetHealth` `JavaExec` task (mirror the
  `relayProbe` task at `:490`).
- EDIT `Makefile` — add `relay-fly-health:` target (near `relay-fly-status`, `:342`) that enumerates
  the fleet's machines via `fly` and invokes `relayFleetHealth` (per-machine localhost probe over
  `fly ssh`, since anycast is misleading — see [[relay-empty-window-nonarchival]]).

**TDD (write first).**
- NEW `node-app/src/test/java/com/zw3rk/bean/node/relay/RelayFleetHealthReportTest.java`:
  - `rendersSortedFleetTable` — feed synthetic `RelayHealthCheck.Result`s, assert the table rows/order
    and the summary line.
  - `flagsUnreachableAndLaggingMachines` (negative) — include an unreachable + a far-behind result,
    assert they render as `✗`/high-lag.
- NEW `node-app/src/test/java/com/zw3rk/bean/node/relay/RelayFleetHealthMainTest.java`:
  - `probesMultipleTargetsAndAggregates` — two loopback `RelayServer`s on ephemeral ports; assert both
    appear in the output with correct tip.
  - `oneUnreachableTargetDoesNotAbortTheRest` (negative) — one dead port + one live; assert the live one
    still reports (probe never throws).

**Acceptance.** `nix develop -c make relay-fly-health` prints the fleet table; a dead/lagging machine is
visibly flagged. No source-code change on the relay serving path.

**Size.** M. **Depends on.** none (reuses `RelayHealthCheck.probe`).

---

## Package D — Forge-outcome attribution: relay share of landed blocks

**Metric/capability.** Joins each forged block's diffusion PATH (A1 columns) with its on-chain
outcome (`forge-outcomes.csv`) so the PDF shows the relay's share of LANDED blocks and its trend.
Answers: *as we lean on #89 / retire socat, is the relay carrying the blocks that actually land — and
does a regression (relay share → 0) mean the backhaul stalled?*

**Files created/edited.**
- EDIT `scripts/forge-metrics.R` — read the new `relay_announce_ms`/`relay_n_pulls` columns from
  `forge-diffusion.csv`; derive a per-block dominant path (`relay` when `relay_n_pulls` dominates, else
  `direct`); add a panel/annotation of relay-vs-direct share among `landed` outcomes over time. Guard
  for old CSVs lacking the columns (render `unknown`, like the existing `loss_kind` guard at `:148`).
- EDIT `scripts/regen-forge-pdfs.sh` — ensure `forge-diffusion-<net>.csv` is passed to the R script
  (4th arg path) so the join has data; keep PDF rendering LOCAL (see [[forge-pdf-generation-is-local]]
  — never generate on / push PDFs back to the producer).
- EDIT `Makefile` — extend the `forge-graph` target help/args to mention the diffusion-path input
  (additive; no behavior change to existing invocation).

**TDD (write first).** (R side — repo convention is a small fixture + a golden assertion.)
- NEW `scripts/test/forge-outcome-attribution.R` (or extend the existing R test harness if present) —
  feed a tiny synthetic `forge-metrics` + `forge-diffusion` (with relay columns) + `forge-outcomes`;
  assert the derived dominant-path column and the landed-relay-share aggregate match hand-computed
  values (positive), and that a `forge-diffusion.csv` WITHOUT the relay columns degrades to `unknown`
  rather than erroring (negative). Wire it into `scripts/`'s existing R check or a Make target.

**Acceptance.** The forge PDF gains a "relay share of landed blocks" panel; feeding a diffusion CSV
with populated `relay_n_pulls` shows a non-zero relay share; an old CSV renders `unknown` without
error.

**Size.** S–M. **Depends on.** A1 (the `relay_*` CSV columns must exist); benefits from A2 (real
egress data) but testable with synthetic CSVs independently.

---

## Package E — Observatory panels (deferred, lowest priority)

**Metric/capability.** Surface the B heartbeat (per-region external-peer trend + fleet tip/lag) and the
D relay-share on `sentry.kalxas.com`. Answers the same questions as B/C/D but as a live dashboard.

**Files created/edited.**
- EDIT `cloud/sentry-api-cf/src/panels.ts` — a relay-fleet table panel + external-peer trend, reading
  the B heartbeat lines already ingested by the sentry pipeline.
- Possibly a ClickHouse view for the heartbeat stream (coordinate with the sentry ingest schema).

**TDD.** Follow the `cloud/sentry-api-cf` test convention (panel render/unit tests there).

**Acceptance.** The observatory shows the fleet table + external-peer trend. **Size.** M. **Depends
on.** B (produces the heartbeat lines) + the sentry ingest picking them up.

---

## Parallelization partition (waves of disjoint-file packages)

Group so that no two packages in the SAME wave edit the SAME file; each wave is dispatchable to
separate agents concurrently.

### Wave 1 — three fully-disjoint clusters (dispatch A1, B, C together)

| Package | Cluster | Files touched (all disjoint across the three) |
|---|---|---|
| **A1** | producer diffusion | `DiffusionObserver.java`, `DiffusionTracker.java`, `LoggingChainReader.java`, `DiffusionPath.java` (new) + their tests |
| **B** | relay app runtime | `RelayService.java`, `RelayPeerRegistry.java` (new), `RelayHeartbeat.java` (new) + their tests |
| **C** | health tooling | `RelayFleetHealthMain.java`/`RelayFleetHealthReport.java` (new), `node-app/build.gradle.kts`, `Makefile` + their tests |

No shared files across A1/B/C. B deliberately does **not** edit `RelayServer.java` (it consumes the
existing `onPeerConnected`/`onPeerDisconnected` callbacks + `window.tip()`), which is what keeps it
disjoint from the network-protocols module and from A2.

### Wave 2 — after A1 lands (dispatch A2, D together)

| Package | Cluster | Files touched (disjoint from each other) |
|---|---|---|
| **A2** | producer relay egress | `RelayUpstreamClient.java`, `FullNodeMain.java` (+ only if unavoidable `N2nDuplex.java`/`N2nResponders.java`) + tests |
| **D** | R/PDF attribution | `scripts/forge-metrics.R`, `scripts/regen-forge-pdfs.sh`, `Makefile`, `scripts/test/…R` |

A2 needs A1's `DiffusionPath` enum + `LoggingChainReader` path ctor + the CSV columns → strictly after
A1. D needs A1's `relay_*` columns → strictly after A1. A2 (Java producer files) and D (R/scripts) are
disjoint, so they run concurrently. **Makefile note:** C edits `Makefile` in Wave 1 and D edits it in
Wave 2 — they never overlap in time, so no conflict; keep both edits ADDITIVE (append new targets /
extend help, don't rewrite existing targets).

### Wave 3 — after B lands (optional)

| Package | Cluster | Files |
|---|---|---|
| **E** | observatory | `cloud/sentry-api-cf/src/panels.ts` (+ ClickHouse view) |

E depends on B's heartbeat lines being ingested; lowest priority.

## Critical shared-file warnings (forced serialization + how to minimize)

- **`Makefile`** — touched by C (Wave 1: `relay-fly-health`) and D (Wave 2: `forge-graph` help). Split
  by wave (already done) and keep edits additive (new target block / help line), never a rewrite.
- **`DiffusionObserver.java` / `DiffusionTracker.java` / `LoggingChainReader.java`** — the diffusion
  schema. Owned solely by **A1**; A2 and D only CONSUME the result. Do **not** let A2 also edit these —
  A2's changes live in the wiring files (`RelayUpstreamClient`, `FullNodeMain`). This is the single
  most important coupling to respect: A1 fully lands (including the CSV columns) before A2/D start.
- **`FullNodeMain.java`** — edited only by A2. Its ordering fix (move tracker construction above
  `startRelayClients`) is self-contained; no other package touches it.
- **`RelayService.java`** — edited only by B. Keep the connect/disconnect callback change additive
  (registry call THEN the existing log line), so behaviour is a superset.
- **`N2nDuplex.java` / `N2nResponders.java`** — shared by the follow paths; A2 should AVOID editing them
  (wrap the reader inside `RelayUpstreamClient` instead). Only touch them if the egress wrap genuinely
  cannot live in the client — and if so, keep the new observer param optional (default NOOP) so
  `NodeFollower`/`MultiPeerFollower` callers are unchanged.
- **`RelayServer.java` (network-protocols)** — intentionally untouched by every package here; B's
  external-peer classification is done in `RelayService`/`RelayPeerRegistry` from the existing peer
  labels, avoiding a cross-module edit and keeping the shared server stable.

## Priority ordering (value)

1. **A1 + A2** — close the producer `--relay` egress blind spot (directly measures #89). A1 in Wave 1,
   A2 in Wave 2.
2. **B** — relay-side real-external-peer count + parked/lag/backhaul heartbeat (Wave 1). The
   retire-socat readiness number.
3. **C** — unified fleet-health probe replacing ad-hoc `RelayProbeMain` (Wave 1).
4. **D** — forge-outcome attribution: relay share of landed blocks (Wave 2).
5. **E** — observatory panels (deferred).
