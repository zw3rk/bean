---
type: ADR
title: "ADR-0026: Observatory streaming transport — SSE over a Durable Object hub"
---

# ADR-0026: Observatory streaming transport — SSE over a Durable Object hub

- **Status:** **Accepted** (2026-06-24). Supersedes the polling transport in the shipped observatory
  (`cloud/sentry-api-cf`); the read-only `/v1/*` REST endpoints stay (contract + debug + the hub's own
  data source).
- **Date:** 2026-06-24

> **Live reality (2026-06-24) — the SSE server-push assumption did NOT hold.** On Cloudflare the
> per-network `ChainHubDO` is **evicted between alarm ticks**, so an SSE-backed DO cannot reliably
> server-push: verified live that the alarm *fires* but does no work (only ~15 ClickHouse queries/min =
> exactly **one** connect-time round per viewer; no 2 s poll, no `block`/`reorg`/`panel` pushes). The
> deployed model was therefore an interim **client reconnect on a ~10 s timer** (diff-animating each
> fresh `init`) — which works but *feels like polling*.
>
> **RESOLVED (2026-06-25) — true server-push now works over WebSocket+Hibernation.** Root cause of the
> dead alarm: the DO sets `network` only per-request, but CF **reconstructs the DO** (`network = ""`)
> after evicting an idle-but-WS-connected hub, so the alarm ran `chainBlocksSql("")` → `validateNetwork`
> threw → every poll was swallowed and the loop silently died. Fix: **persist the network** in
> `state.storage` and restore it via `blockConcurrencyWhile` in the constructor, so the alarm polls
> post-eviction. The client switched from EventSource/10 s-reconnect to a **WebSocket** (Hibernation
> survives eviction via `getWebSockets()`) with reconnect-on-drop + a quiet-watchdog + ping keepalive.
> Verified live: the 2 s alarm poll's `update` reaches the WS as the block lands — the tip advances with
> **no reconnect**. The reconnect-refresh fallback is retired. Panels are now **per-network** (scoped to the connected
> DO's network), an un-conflation (the observatory shows one network at a time) *and* a load fix (the
> prior global all-history/all-network scans were too heavy; diffusion is now windowed to the last hour).
> Two ClickHouse query gotchas found + fixed: (1) `sentry_ro` is a **readonly** user, so passing
> `max_execution_time` as a URL setting → `Code 164` (cannot modify setting in readonly mode) and 500'd
> every query — use a client-side `AbortSignal` timeout instead; (2) a per-network `any(network) AS
> network` SELECT alias collides with an `AND network = '<net>'` WHERE filter → `Code 184
> ILLEGAL_AGGREGATION` — drop the alias when scoped. See the live-chain-view plan
> ([bean-sentry-live-chain-view.md](../plan/bean-sentry-live-chain-view.md) §6) for the client side.
- **Motivating feature:** the **live chain view** (spine + fork strands + reorg animation) —
  [lode/plan/bean-sentry-live-chain-view.md](../plan/bean-sentry-live-chain-view.md). That view is the
  reason streaming is worth the DO; the rest of the site rides the same connection.
- **Grounding / precedent:** the **`BloomDO`** Durable Object already in the coordinator
  (`cloud/coordinator-cf/src/bloom-do.ts`) — a **per-network** DO with `state.storage`, an `alarm()`
  loop, and a KV mirror. The chain hub is the same shape plus client fan-out.
- **Related:** [bean-sentry-intelligence-platform.md](../plan/bean-sentry-intelligence-platform.md) §7
  (hosting: CF Worker reaches ClickHouse, **box stays off the public net**),
  [bean-sentry-deploy.md](../plan/bean-sentry-deploy.md) (Phase 4 API live; the 2-min ClickHouse load
  timer), [bean-sentry-infrastructure.md](../plan/bean-sentry-infrastructure.md) §2 (the planned
  `ClickHouseSink` replacing `JsonlMetadataSink`), [bean-sentry-coordinator.md](../plan/bean-sentry-coordinator.md)
  (the DO-vs-cron lesson — **never `O(N)` per tick**).

## Context

The observatory (`cloud/sentry-api-cf/public/index.html`) is a **polling SPA**: `setInterval(refresh,
6000)` fires `Promise.all` over **10 REST endpoints**, each edge-cached 5 s in the Worker
(`worker.ts` `json()` → `cache-control: public, max-age=5`). That was right for flat aggregate panels.
It is wrong for a **live chain view**, for three reasons:

1. **Polling aliases events.** Forks and reorgs are *events*, not levels. A 1-block fork that appears
   and resolves inside the 6 s window is **invisible** to a 6 s poller — yet that transient is the
   single most interesting thing the observatory can show. Sampling on a fixed grid systematically
   drops the high-value signal.
2. **Latency / liveness.** A new block should surface within ~1 s of the fleet seeing it, not up to
   `6 s poll + 5 s cache`. A "live chain" that steps forward in ~10 s lurches is not live.
3. **Snapshot-diffing belongs server-side, once.** To animate, *someone* must diff successive chain
   states into deltas (block-added / reorg). If every browser does it independently they can disagree
   (different poll phases) and a late joiner has no consistent starting point. Computing the spine and
   the reorg diff **once, authoritatively**, then broadcasting deltas, is strictly better.

There is also a **freshness ceiling** the transport does not fix and must not hide: events currently
land in ClickHouse via a **2-min batch load timer** (`load.sh` on a `systemd.timer` —
`bean-sentry-deploy.md` Phase 1). Streaming the *transport* sub-second over a 2-min *data* cadence
makes blocks arrive in 2-min bursts. So the decision is two coupled parts: **(A) the transport** and
**(B) the data path that feeds it**.

## Decision

### A. Transport — a per-network Durable Object hub fanning out SSE

Add a **`ChainHubDO`** Durable Object, **one instance per network** (sharded by network name, exactly
like `BloomDO`). It is the single live-state authority and the fan-out point:

```
browsers ──EventSource('/v1/stream?network=preview')──▶ CF Worker ──▶ ChainHubDO[preview]
                                                                          │  (in-memory window:
                                                                          │   recent DAG + panels)
ChainHubDO ──poll once / be pushed──▶ ClickHouse (via caddy, sentry_ro)  ─┘
ChainHubDO ──broadcast deltas──▶ every connected client (SSE)
```

- The Worker routes `GET /v1/stream?network=<tag>` to `env.CHAIN_HUB_DO.get(idFromName(tag))`; the DO
  returns a `text/event-stream` response and **registers the connection** in its in-memory client set.
- The DO holds the **bounded recent window** (a few hundred blocks of the per-network prev-hash DAG +
  the current aggregate-panel values) in memory, persisted to `state.storage` so a DO eviction
  re-warms without a cold ClickHouse rescan.
- The DO computes the **spine + the reorg diff server-side** (the shared `ChainModel` — see the chain-
  view plan), so all clients agree and a fresh client's `init` is consistent with everyone else's.
- **One ClickHouse poll per network, regardless of viewer count.** With *M* viewers the old design
  issued ~`10·M/6` req/s at the Worker (cache-bounded, but still *M* independent client loops); the
  hub collapses that to **one** server-side reader per network, broadcast to all. ClickHouse load is
  flat in viewers.

**Transport choice: SSE first, WebSocket+Hibernation as the documented scale path.**

| | **SSE (chosen, v1)** | WebSocket + Hibernation (scale path) |
|---|---|---|
| Direction | server→client broadcast (all we need) | bidirectional |
| Reconnect | **native** `EventSource` + `Last-Event-ID` resume | manual (client heartbeat + backoff) |
| Proxy/edge | plain HTTP, trivially through caddy/CF | upgrade handshake |
| Idle cost at scale | DO **stays loaded** per open SSE response | **Hibernation API** parks idle conns → cheaper at very high counts |
| Binary | no (JSON only — fine) | yes |

SSE wins for v1 on **simplicity + free reconnect/resume**, which a public observatory that must
"just work" and auto-recover needs. The DO's `broadcast(event)` is **transport-agnostic**, so moving
to WS+Hibernation later (when concurrent connections justify it) is a localized change, not a rewrite.
We do **not** start with WS: it buys bidirectionality we don't use and forfeits `EventSource`'s
built-in resume.

### The delta protocol (one stream, mixed cadence)

The *whole site* rides **one** connection per network; payloads update at their natural rate. Each SSE
message is `event: <type>`, `data: <json>`, `id: <seq>` where `seq` is a per-network monotonic counter
(the same gap-detectable-sequence idea as the sentry event model's `event_seq`,
[bean-sentry-design.md](../plan/bean-sentry-design.md) §6):

| Event | Cadence | Payload |
|---|---|---|
| `init` | on connect | `{network, settleDepth, blocks[], tip, panels{…}}` — full window, so a fresh client renders immediately, then animates from deltas |
| `block` | per new block (~20 s) | `{hash, prevHash, slot, blockNo, pool, firstSeenNs, sensors}` — client places it (spine extend or fork strand) from `prevHash` |
| `reorg` | on spine flip | `{demoted[], promoted[], newTip, depth}` — the DO already diffed; client runs the track-switch animation |
| `settle` | block passes depth *K* | `{hash, role}` — lock/fade |
| `meta` | late enrichment | `{hash, ticker?, sensors?}` — update a block in place (ticker arrived, more sensors saw it) |
| `panel` | slow (~10–30 s) | `{name, rows}` for the aggregate panels (diffusion/pools/sensors/validation/forks) — server-side refresh, fanned out; **not** per-event |
| `:` heartbeat | ~15 s | SSE comment — keeps intermediaries from idling the connection out |

On reconnect the browser sends `Last-Event-ID`; the DO **replays** from a small in-memory ring, or — if
the gap exceeds the ring — emits `reset` then a fresh `init`. Slow-changing panels deliberately stay
**snapshots over the same connection**, not fine-grained deltas: don't over-engineer levels into events.

### B. Data path — three layers, ship the bootstrap, evolve to push

The hub can only stream what it can see; liveness is bounded by the slowest hop. Stage it:

1. **v1 — DO polls ClickHouse on an alarm (ships today).** The DO `setAlarm`s every **~1–2 s** *while
   ≥1 client is connected*; each tick queries the recent window **incrementally** (`observed_at >
   lastPoll`), diffs against in-memory state, broadcasts deltas. **When zero clients are connected the
   alarm stops → zero cost when nobody is watching.** Decoupled, simple, ClickHouse stays source of
   truth. *Caveat:* over the current 2-min batch load, blocks still arrive in 2-min bursts — the
   transport is live but the data is not. Acceptable only as the bootstrap.
2. **v2 — near-real-time `ClickHouseSink`.** Replace `JsonlMetadataSink` with the already-planned
   direct `ClickHouseSink` (`bean-sentry-infrastructure.md` §2) so events land within **seconds**; the
   DO's poll now sees fresh data. This is what makes the chain view actually feel live.
3. **v3 (target) — ingest pushes block headers to the hub.** `sentry-ingest` fans out each
   `block_header_seen` to the `ChainHubDO` over an authenticated webhook (`POST /v1/stream/ingest`,
   bearer token like the collector token), **in parallel** with the ClickHouse write. The hub now has
   **sub-second** block arrivals for the high-value chain signal with **no poll**; ClickHouse remains
   the historical/aggregate store and still feeds the slow `panel` events. This is the clean end state:
   the DO is a real-time block bus; ClickHouse is the lake.

`O(N)`-per-tick is forbidden (the coordinator's hard-won lesson, `bean-sentry-coordinator.md`): the DO
queries only the **incremental tail** and keeps memory bounded to the visible window + the replay ring;
old blocks are evicted.

### Security / exposure — unchanged

Clients connect to the **CF edge**; the DO reaches ClickHouse through the **same caddy-fronted
`sentry_ro`** path the current Worker uses (`intel.kalxas.com/clickhouse`). **Box A stays off the
public internet** — the locked hosting decision ([intelligence-platform.md](../plan/bean-sentry-intelligence-platform.md)
§7) is preserved; SSE adds no new exposure. The public stream is read-only aggregate data (no auth, as
today). Only the **v3 ingest→hub push** needs a token (a new fleet secret, rotated with the others).

## Alternatives considered

- **Keep browser polling (status quo).** Rejected: aliases fork/reorg events (the headline signal),
  laggy, and forces inconsistent per-client snapshot diffing. The earlier chain-view analysis assumed
  polling "is fine"; this ADR overrides that the moment animation/forks enter the picture.
- **SSE straight from a stateless Worker (no DO).** Each connection would run its **own** ClickHouse
  poll loop → *M* pollers, no shared authority, no consistent late-join. Rejected: the DO is the whole
  point (one reader, one spine, fan-out).
- **WebSocket-first.** Rejected for v1: buys bidirectionality we don't use and loses `EventSource`'s
  free reconnect + `Last-Event-ID`. Kept as the **scale path** (Hibernation) behind the same
  `broadcast()` seam.
- **Long-poll.** Strictly worse than SSE (re-establishes per message, no native resume).

## Consequences

**Good:** sub-second liveness; forks/reorgs are never aliased away; one authoritative spine all clients
share; ClickHouse load flat in viewers; a single connection drives the whole site; zero cost when
unwatched; honors the box-off-the-public-net decision; transport swappable to WS later.

**Costs / risks:** a new DO + a new wrangler binding/migration to operate (mitigated — `BloomDO` is the
template); the `panel` cadence and ring size are tunables to get right; the chain view does not *feel*
live until **B-v2** (the `ClickHouseSink`) lands — so the streaming work and the sink work are
co-dependent and should be sequenced together; SSE holds the DO loaded per connection, so a very large
audience eventually argues for the WS-Hibernation path (a known, planned exit).

## Build plan (staged, each gated)

1. **`ChainHubDO` skeleton** + Worker route `/v1/stream?network=` → SSE; `init` + heartbeat + a static
   in-memory window seeded by one `/v1/chain` query. *Gate:* `curl -N` streams `init`; a second client
   gets the same `init`.
2. **Alarm poll + deltas (B-v1).** Incremental tail query → diff → `block`/`reorg`/`settle`/`meta`;
   `Last-Event-ID` ring + `reset`. *Gate:* a forced synthetic fork in a fixture broadcasts a `reorg`
   with the right `demoted`/`promoted` (unit-test the diff; +/− + a regression per fork shape — the
   reorg diff is pure and lives in the shared `ChainModel`, [chain-view plan](../plan/bean-sentry-live-chain-view.md)).
3. **Site cutover.** SPA opens one `EventSource`; panels render from `panel` events; remove
   `setInterval`. *Gate:* observatory updates with no polling; reconnect resumes via `Last-Event-ID`.
4. **B-v2 `ClickHouseSink`** (separate, infra) — the poll now sees fresh data; the chain view feels
   live. *Gate:* a new block appears within ~2 s of the fleet seeing it.
5. **B-v3 ingest push** (optional, target) — sub-second, poll-free chain signal.
6. **WS+Hibernation** (only if connection counts justify) — swap behind `broadcast()`.

Steps 1–3 ship the streaming site on today's pipeline; 4 is the freshness unlock; 5–6 are the
end-state and the scale path.
