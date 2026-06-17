---
type: Plan
title: "Live performance & diffusion measurement framework — rivalling IOG's, JFR-native"
---
# Live performance & diffusion measurement framework (JFR-native)

> **What this delivers.** A first-class measurement framework for a **running**
> bean node — block **propagation/adoption** latency, **resource** behaviour over
> time, mini-protocol throughput, mempool dynamics, and SPO **forge timeliness** —
> plus a cross-host (devnet) diffusion analyser. It is the live counterpart to the
> offline [sync-measurement-harness.md](sync-measurement-harness.md) (replay/JMH,
> built 2026-06-14), and is designed to match or beat IOG's stack
> ([../research/performance/iog-perf-frameworks.md](../research/performance/iog-perf-frameworks.md)).
>
> **Why now / what's missing.** bean has a trustworthy *offline compute* harness
> but **no live telemetry at all**: no JFR, no metrics export, no propagation
> timeline — the only live signal is a `printf` per block (`NodeFollower.java:331`).
> So we cannot answer the questions that actually matter for a live relay/SPO:
> *how fast does my block reach peers, am I forging on time, is my heap/RSS stable
> over an epoch, where does tail latency come from?*
>
> **House rules.** nix shell + Makefile only (`nix develop -c make …`); never bare
> `gradle`/`java`. TDD (rule 0): the failing test precedes the code. **No new
> runtime crypto/heavy deps** (rule 10 spirit): the spine is **JDK-only** —
> `jdk.jfr` + `com.sun.net.httpserver`. No global mutable state (CLAUDE.md):
> instrumentation is off-by-default and side-effect-free when not recording.
> Dependency direction (ADR-0009) and native-access confinement (ADR-0008) hold.

---

## Status — implemented (2026-06-17)

All five phases landed, TDD, JDK-only (no new runtime dependency); `make verify-rules` green.

- **A — substrate:** `Cdf` (p50/p90/p99/MAD, node-app), the `bean.*` JFR event vocabulary +
  `JfrStageTimer`, and block-lifecycle emission on the live adopt path (`NodeFollower`:
  Noticed/Requested/Fetched/Validated/Adopted).
- **B — analyser (`bean-perf`, :benchmark):** `blockprop` (propagation CDFs + chain quality) and
  `machperf` (per-stage + GC/pinning) from a `.jfr`; the two `.jfc` profiles (`bean-live` /
  `bean-forensic`); `make perf-analyse`, `make node-record`.
- **C — live surface:** `LiveMetrics` (in-proc `RecordingStream` aggregator) → `/metrics`
  (JDK httpserver, Prometheus text) + a 10 s summary, wired into `FullNodeMain` behind
  `--metrics-port` (off by default); `make perf-serve`.
- **D — forge & cluster:** `bean.forge.*` events (first-byte delay) + `bean-perf forge`; the
  cross-host diffusion CDF (`make perf-cluster`); the `perf-diff` parity gate vs cardano-node+locli
  (comparison done; the devnet leg is owner-gated — `scripts/perf-diff.sh`).
- **E — productionise:** always-on bounded JFR via `make node-record` (`-XX:StartFlightRecording`,
  `maxsize=512m`); the no-recording-allocates-far-less invariant is allocation-probe-tested.

**Deviations (and why):** `Cdf`/`LiveMetrics` live in `node-app`, not `testkit` (testkit is
test-scoped, so a `testkit` home would invert the dependency — `:benchmark` imports `node-app`).
The per-block follow `printf` is **kept** (a soak script greps it,
`../research/ledger/vanrossem-soak-result.md`), so the periodic summary augments rather than
replaces it. The metrics surface is **opt-in** (`--metrics-port`) rather than always-on, so the
default `make node` keeps zero overhead. `bean.block.Announced` (downstream serving) is defined but
not yet emitted (its serving path's module placement is deferred).

---

## 0. Reframing — "live performance" is latency + footprint + diffusion, NOT throughput

The two-regimes analysis ([../research/performance/chain-sync-and-block-adoption.md](../research/performance/chain-sync-and-block-adoption.md) §0)
already proved live tip-following has **~20 s of slack per block** — raw blocks/s
is *not* the live bottleneck and the offline harness already owns it. Live node
performance is therefore about **distributions and stability**, the same things
IOG's locli `BlockProp` + `MachPerf` + `trace-resources` measure:

1. **Propagation/adoption latency** — per block, the `Noticed → Requested →
   Fetched → Validated → Adopted → Announced` timeline (locli's exact model), as
   **CDFs** across blocks (and across hosts on a devnet).
2. **Resource footprint over time** — heap, **RSS/native** (off-heap UTxO via FFM,
   ADR-0010), GC pauses, allocation rate, **virtual-thread pinning** — across an
   epoch, not a point sample.
3. **Mini-protocol health** — mux SDU throughput per protocol, ChainSync/BlockFetch
   round-trip latency, KeepAlive RTT, peer counts.
4. **Mempool dynamics** — size, residency time, revalidation cost per block.
5. **SPO forge timeliness** — leader-check → forge → KES-sign → first-byte-on-wire
   latency vs the slot start (am I late? do I lose slot battles?).

The framework must produce these as **comparable, dispersion-reported** numbers
(reusing the harness's methodology §6) and feed both a **live dashboard** and an
**offline forensic analysis** — without taxing the hot path.

---

## 1. Design — JFR as the single substrate (the IOG-rivalling move)

IOG built four cooperating subsystems (cardano-tracer + trace-dispatcher +
trace-forward + trace-resources, then locli to reduce logs). **bean gets most of
that free from one JDK feature: JDK Flight Recorder.** JFR is a low-overhead
(~1 %), always-available, binary, typed, monotonic-timestamped event bus with:

- **custom events** (`jdk.jfr.Event` subclasses) ⇒ our LogObject vocabulary;
- **built-in JVM events** ⇒ trace-resources for free: `jdk.GCPhasePause`,
  `jdk.GarbageCollection`, `jdk.ObjectAllocationSample`, `jdk.CPULoad`,
  `jdk.ThreadCPULoad`, `jdk.VirtualThreadPinned`, `jdk.NativeMemoryUsage` /
  `jdk.PhysicalMemory`, `jdk.SafepointBegin`;
- **in-process streaming** (`jdk.jfr.consumer.RecordingStream`) ⇒ live metrics
  with no external collector;
- **on-disk `.jfr`** ⇒ the artifact locli/JMC/`jfr` analyse offline;
- **`.jfc` profiles** ⇒ enable/threshold events per scenario.

```
        live node (FullNodeMain)                         offline
   ┌───────────────────────────────┐
   │ emit bean.* JFR events on the  │   continuous .jfr   ┌────────────────────────────┐
   │ live path (≈0 cost when off)   │────recording──────▶ │ bean-perf analyser (:benchmark)│
   │  + JVM built-in events         │                     │  read .jfr → BlockProp + Mach- │
   └───────────────┬────────────────┘                     │  Perf CDFs + resource series   │
                   │ RecordingStream (in-proc)             │  → report.json / .org / .md     │
                   ▼                                       └────────────────────────────┘
   ┌───────────────────────────────┐                                  ▲ cluster: N nodes' .jfr
   │ LiveMetrics aggregator         │   /metrics (JDK httpserver)      │ aligned on forge slot
   │  → Prometheus text + log line  │──────────────────────────────────┘ → cross-host diffusion CDF
   └───────────────────────────────┘
```

Two consumption paths off **one** event stream: **live** (in-proc aggregator →
`/metrics` + a periodic log summary) and **offline** (the `.jfr` → the `bean-perf`
analyser, our locli). Production runs a tiny always-on profile; forensics dump a
fat profile on demand.

---

## 2. The event vocabulary (the LogObject equivalent) & insertion points

Typed JFR events, namespaced `bean.<area>.<Event>`, defined **near their emission
point** (each is a trivial JDK-only class; no shared module needed — see §7).
Every block event carries `(blockHash, slot, blockNo)` so the analyser can join
them into a per-block timeline; cluster mode also carries `nodeId`.

| Event | Where emitted (verified live-path class) | Fields |
|---|---|---|
| `bean.block.Noticed` | `NodeFollower` rollforward (header seen via ChainSync) | hash, slot, blockNo, headerBytes |
| `bean.block.Requested` | BlockFetch client request | hash, slot |
| `bean.block.Fetched` | BlockFetch client on body bytes | hash, slot, bytes |
| `bean.block.Validated` | `BlockSink`/`NodeFollower` after CONS-1/phase-1 | hash, validateMode, headerNs, witnessNs, applyNs |
| `bean.block.Adopted` | `NodeFollower.adoptDecodedBlock` after persist+apply | hash, slot, blockNo, tipDelta |
| `bean.block.Announced` | `ChainSyncServer` RollForward to a downstream peer | hash, peer |
| `bean.stage.*` | the existing `StageTimer` (now JFR-backed, §3) | stage, nanos |
| `bean.mux.Sdu` | `Mux`/`MuxChannel` per SDU (sampled) | protocolId, dir, len |
| `bean.mempool.Tx` | `Mempool` add/drop/revalidate | txid, op, sizeBytes, residencyMs |
| `bean.forge.Leadership` | `ForgeLoop` leader check | slot, isLeader, checkNs |
| `bean.forge.Forged` | `ForgeLoop` after KES-sign | slot, forgeNs, kesNs, firstByteDelayMs |
| `bean.peer.KeepAlive` | KeepAlive client | peer, rttMs |

Emission contract (no global state, ≈free when off):
```java
// network-mux/.../jfr/SduEvent.java — one example; pattern repeats per area.
@Name("bean.mux.Sdu") @Label("Mux SDU") @Category({"bean","network"})
public final class SduEvent extends jdk.jfr.Event {
  @Label("Protocol") public int protocolId;
  @Label("Responder") public boolean responder;
  @Label("Length") public int length;
}
// call site:
var e = new SduEvent();
if (e.shouldCommit()) { e.protocolId = id; e.responder = m; e.length = len; e.commit(); }
```
`shouldCommit()` is a cheap volatile read; with no recording active the whole
block is effectively a no-op (and JIT elides the field writes). High-frequency
events (`bean.mux.Sdu`) use a JFR threshold/sampling in the `.jfc`.

---

## 3. Unify instrumentation: `StageTimer` becomes JFR-backed

The harness's `StageTimer` (DECODE|HEADER_VERIFY|WITNESS_VERIFY|APPLY|PERSIST|
MEMPOOL) stays the API, but gains a `JfrStageTimer` impl that commits a
`bean.stage.Stage` event per stage. Result: **one substrate** — the replay
harness reads stage timings from the accumulating recorder (today), and the *live*
node emits the *same* stages into JFR for the analyser. `NOOP` remains the
production default unless a recording is active; injection unchanged
(`FullNodeMain` wires `JfrStageTimer` only when `-XX:StartFlightRecording`/the bean
flag is on). No global mutable state; the live path is untaxed when not recording.

---

## 4. Live path — in-process aggregation, `/metrics`, and a live summary

A `LiveMetrics` component (node-app) opens a `RecordingStream` over the `bean.*` +
selected JVM events and maintains rolling aggregates **in process** (no external
collector, no new dependency):

- **propagation:** per-block timeline assembled as events arrive →
  `noticed→fetched`, `fetched→adopted`, `adopted→announced` rolling CDFs (p50/p90/
  p99) over the last N blocks.
- **resources:** heap/RSS/alloc-rate/GC-pause/p99, pinning count — straight from
  the JVM events.
- **forge:** firstByteDelay vs slot start, leadership-check latency.
- **mux/mempool/peers** counters and rates.

Exposed two ways, **JDK-only**:
1. **`/metrics`** — a `com.sun.net.httpserver.HttpServer` endpoint in Prometheus
   text format (zero deps), so Grafana/Prometheus scrape it. Committed a starter
   Grafana dashboard JSON under `lode/research/performance/dashboards/`.
2. **periodic log summary** — one structured line every K slots (replaces the
   `printf`), e.g. `adopt p50=180ms p99=900ms heap=612M gc99=22ms peers=8 lateForge=0`.

> *Optional, deferred:* a Micrometer/OpenTelemetry bridge for richer ecosystems —
> kept **out** of the default build (it's a runtime dep); the JDK-only path is the
> supported default. If adopted it goes in a separate opt-in module so node-app's
> runtime stays crypto+Mithril-only.

---

## 5. Offline analyser — `bean-perf` (our locli)

A new analysis tool in `:benchmark` (offline, depends downward; reads `.jfr`, never
touches the runtime) that reproduces locli's two analyses over bean recordings:

- **`blockprop`** — joins `Noticed/Requested/Fetched/Validated/Adopted/Announced`
  by `blockHash` into per-block timelines, reduces to **CDFs** (reuse the harness's
  CDF/dispersion code from §6 of the harness, extracted to `testkit` as `Cdf`):
  `cdfNoticeToFetched`, `cdfFetchedToAdopted`, `cdfAdoptedToAnnounced`,
  end-to-end `cdfForgeToAdopted`; plus **chain-quality** (density, block-gap,
  slot-battle count from competing `Adopted` at the same slot).
- **`machperf`** — resource series + per-stage CDFs from `bean.stage.*` and the JVM
  events (GC p99, alloc rate, RSS high-water, pinning).
- **report** — emits `report.json` (machine-parseable) + a human `.md`/`.org`
  summary table; same provenance header as the harness (machine, JDK, GC, commit).

Reads via `jdk.jfr.consumer.RecordingFile` (stream `RecordedEvent`s). CLI:
`make perf-analyse REC=run.jfr [MODE=blockprop|machperf|all]`.

---

## 6. Cluster / multi-peer diffusion (the true `BlockProp`)

The single-node analyser already yields propagation *as this node saw it*. The
**cluster** view — *what fraction of the network adopted each block within Δt of
forge* — needs events from every node, which bean can do on a **devnet**
([../research/devnet/conway-devnet-and-crosscheck.md](../research/devnet/conway-devnet-and-crosscheck.md))
and ties directly to the multi-peer producer work (memory `diffusion-deploy-gate`):

- each node records its own `.jfr`; `make perf-cluster RECS=dir/` ingests all of
  them, tags events by `nodeId`, and **anchors on the forger's `Forged` event**
  (slot-time as the zero) so clocks need only be loosely synced (NTP), exactly how
  locli handles multi-host runs.
- output: the **diffusion CDF** — `cdf(adopted_by_fraction_of_nodes within Δt)`,
  per block and aggregated — plus slot-battle/fork incidence. This is the metric
  bean has never had and the one that decides whether a forged block wins.
- complements pooltool tip-notification ([../research/pooltool/tip-notification.md](../research/pooltool/tip-notification.md))
  which gives an *external* propagation oracle to cross-check our numbers against.

A `bean-perf` differential can cross-check bean's own blockprop CDF against a
**stock cardano-node + locli** run on the *same* devnet (the established
cross-check pattern), proving our measurement matches IOG's.

---

## 7. Build, modules, tooling

- **JFR event classes** live **per-emitting-module** (`…/jfr/*.java`), pure JDK —
  no new dep, no native, no upward edge. (If the vocabulary grows unwieldy, a
  future bottom-level `telemetry` leaf module can hold them; not needed for v1.)
- **`LiveMetrics` + `/metrics` server** → `node-app` (it's the live composition
  root; `FullNodeMain` starts it behind a flag).
- **`bean-perf` analyser** → `:benchmark` (offline, already sits above everything).
- **`Cdf`/dispersion** → promote the harness's stats helper into `testkit` so both
  the offline analyser and `LiveMetrics` share it (no duplicate stats code).
- **`.jfc` profiles** → `node-app/src/main/resources/jfr/bean-live.jfc` (tiny,
  always-on: block + forge + resource events, high thresholds) and
  `bean-forensic.jfc` (everything, low thresholds, for investigations).
- **Makefile** (self-documenting, rule 16):
  ```
  node-record:   ## 🎥 Run the node with always-on JFR (PROFILE=live|forensic, OUT=run.jfr)
  perf-analyse:  ## 🔬 Analyse a .jfr → blockprop + machperf CDFs (REC=, MODE=)
  perf-cluster:  ## 🌐 Cross-host diffusion CDF from a dir of node .jfr (RECS=)
  perf-serve:    ## 📈 (dev) run node + expose /metrics, print the live summary
  perf-diff:     ## 🔀 Cross-check bean blockprop vs cardano-node+locli on a devnet
  ```
- **No runtime dep added.** JFR + httpserver are JDK. The native-access and
  dep-direction gates (`make verify-rules`) must stay green.

---

## 8. Step-by-step increments (TDD-ordered, each independently committable)

Write the failing test first (rule 0/4/8), then the code, then refactor green.
Each phase is useful on its own.

**Phase A — substrate & one real signal (proves the spine end-to-end)**
1. **`Cdf` to `testkit`.** *Test first:* known sample → known p50/p90/p99/MAD;
   empty/one-element edges. Extract from the harness's stats; both layers reuse it.
2. **First JFR events + `JfrStageTimer`.** *Test first:* with a programmatic
   `Recording` active, adopting a fixture block emits exactly one `bean.block.Adopted`
   and the six `bean.stage.*` with sane fields; with no recording, `shouldCommit()`
   is false and nothing is allocated (assert via an allocation probe). Wire
   `JfrStageTimer` into the existing `StageTimer` injection.
3. **Block-lifecycle events on the live path.** *Test first:* a `NodeFollower`/
   `BlockSink` unit test drives noticed→fetched→validated→adopted and asserts the
   four events fire in order with a single `blockHash`. Emit them at the verified
   seams (`NodeFollower.java:224-253,275-334`; `BlockSink`).

**Phase B — offline analyser (our locli) + first live report**
4. **`bean-perf blockprop` (`:benchmark`).** *Test first:* feed a synthetic `.jfr`
   (built in-test via `Recording`) with 3 blocks' events → assert the timeline join
   and CDF values. Then read real `.jfr` via `RecordingFile`. `make perf-analyse`.
5. **`bean-perf machperf`.** *Test first:* a `.jfr` with injected stage + GC events
   → assert per-stage CDFs and GC-p99. Reuse `Cdf`.
6. **`.jfc` profiles + `make node-record`.** *Test first:* a smoke test loads each
   `.jfc` and asserts the bean events are enabled at the intended thresholds. Then
   run a short live record and confirm `perf-analyse` produces a non-empty report.

**Phase C — live metrics surface**
7. **`LiveMetrics` aggregator (`RecordingStream`, node-app).** *Test first:* push
   synthetic events through the stream → rolling p50/p99 and counters match.
8. **`/metrics` endpoint + log summary.** *Test first:* the exporter renders valid
   Prometheus text for a known aggregate; the summary line format is asserted.
   Replace the `printf` (`NodeFollower.java:331`). `make perf-serve`. Commit a
   starter Grafana dashboard.

**Phase D — forge & cluster diffusion (the IOG-parity deliverables)**
9. **Forge-timeliness events + analysis.** *Test first:* `ForgeLoop` emits
   `Leadership`/`Forged` with `firstByteDelayMs`; analyser reports late-forge count.
10. **`perf-cluster` cross-host diffusion CDF.** *Test first:* synthetic multi-node
    `.jfr` set anchored on a `Forged` slot → assert the adopted-fraction-within-Δt
    CDF. `make perf-cluster`.
11. **`perf-diff` vs cardano-node + locli on a devnet.** Cross-check bean's
    blockprop CDF against the stock node's locli output on the same devnet (parity
    proof). Owner-gated (needs a devnet), like the other live cross-checks.

**Phase E — productionise**
12. **Always-on JFR in `make node`/`FullNodeMain`** behind a flag, with a bounded
    repository (size/age caps) so a long-running relay/SPO self-records cheaply;
    `make perf-analyse` on the rolling file any time. Document overhead (measure
    on vs off, like the harness §9).

Order rationale: A makes the spine trustable on the existing fixture path before
any live wiring; B turns recordings into numbers; C lights up the live surface;
D delivers the diffusion/forge metrics that *are* IOG parity; E makes it always-on.

---

## 9. Trust the framework (carry over the harness's discipline §9)

1. **Overhead disclosure** — every published live number states the JFR profile and
   the measured on-vs-off overhead (`bean-live.jfc` target: < 2 %).
2. **Determinism / parity** — `perf-diff` must show bean's blockprop CDF agrees
   with cardano-node+locli on the same devnet within stated tolerance.
3. **Correctness coupling** — diffusion numbers are only published from runs whose
   adopted chain matches the soak oracle (reuse `make oracle` /
   `scripts/soak-crosscheck.sh`); a fast-but-forked node is not a result.
4. **No-recording invariant** — a test asserts the live path allocates nothing and
   takes the NOOP branch when no recording is active (protects production).

---

## Definition of done

- `make node-record`, `make perf-analyse`, `make perf-cluster`, `make perf-serve`
  all green via the nix shell; JDK-only (no new runtime dep; `verify-rules` green).
- A live node emits the `bean.*` events; `/metrics` serves Prometheus text; the
  per-slot `printf` is replaced by the structured summary.
- `bean-perf` produces `blockprop` (propagation CDFs + chain quality) and
  `machperf` (resource/stage CDFs) from a `.jfr`, dispersion-reported.
- Cross-host diffusion CDF from a devnet, cross-checked against cardano-node+locli
  (`perf-diff`), within tolerance — the IOG-parity gate.
- The no-recording-allocates-nothing test and the overhead-disclosure number exist.
- `nix develop -c make verify-rules` green; `lode/` links resolve; no banned trailers.

---

## How this rivals IOG (and where it's better)

| Concern | IOG | bean (this plan) |
|---|---|---|
| Trace substrate | cardano-tracer + trace-dispatcher/forward | **JFR** (one JDK feature, ~1 %) |
| Resource telemetry | trace-resources (bespoke) | **JFR built-in JVM events** (free) |
| Block propagation/adoption | locli `BlockProp` | `bean-perf blockprop` (same timeline + CDFs) |
| Machine perf | locli `MachPerf` | `bean-perf machperf` |
| Live dashboard | EKG/Prometheus via tracer | JDK `httpserver` `/metrics` (no dep) |
| Load generation | tx-generator | (separate; not this plan — see harness/devnet) |
| Parity check | — | **`perf-diff` vs cardano-node+locli on a shared devnet** |

The bet: JFR collapses IOG's four-subsystem telemetry pipeline into one
lower-overhead, always-available substrate, and a single small analyser
(`bean-perf`) reproduces locli's analyses — with a built-in parity cross-check
against locli itself.

---

## Sources / cross-links
- IOG framework inventory: [../research/performance/iog-perf-frameworks.md](../research/performance/iog-perf-frameworks.md).
- Offline counterpart (built): [sync-measurement-harness.md](sync-measurement-harness.md).
- Performance analysis & two regimes: [../research/performance/chain-sync-and-block-adoption.md](../research/performance/chain-sync-and-block-adoption.md).
- Off-heap footprint (RSS/native measurement target): [../decisions/0010-off-heap-ledger-storage.md](../decisions/0010-off-heap-ledger-storage.md).
- Devnet for cluster runs: [../research/devnet/conway-devnet-and-crosscheck.md](../research/devnet/conway-devnet-and-crosscheck.md);
  external propagation oracle: [../research/pooltool/tip-notification.md](../research/pooltool/tip-notification.md).
- Verified live-path seams: `NodeFollower.java:224-253,275-334,331,365`; `BlockSink`;
  `Mux`/`MuxChannel`; `Mempool`; `consensus/ForgeLoop`; `ChainSyncServer`.
- JFR: `jdk.jfr` (events), `jdk.jfr.consumer.{RecordingStream,RecordingFile}` (consume),
  `.jfc` profiles; `com.sun.net.httpserver` for `/metrics`.
