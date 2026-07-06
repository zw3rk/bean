---
type: ADR
title: "ADR-0037: Zero-downtime bean-index restart — serve-during-bootstrap"
---

# ADR-0037: Zero-downtime bean-index restart — serve-during-bootstrap

- **Status:** Proposed
- **Date:** 2026-07-06
- **Related:** [ADR-0011](0011-bean-index-component.md) (bean-index entrypoint/servers),
  [ADR-0033](0033-cardanoscan-compat-surface.md) (cardanoscan `/api/v1` surface + accounting
  projection), [ADR-0034](0034-coalesced-settlement-fsync.md) (settled-store durability),
  the #81 checkpoint work (`lode/plan/from-genesis-accounting-and-checkpoint.md`),
  tasks #52/#73/#81 (checkpoint restore + stake re-derive).

## Context

`bean-index` runs three single-box units on `idx` (preview/preprod/mainnet), each a persistent
RocksDB store live-following its network's relay and fronted by caddy on loopback ports
(`modules/bean-index.nix`). The public read surface — the cardanoscan-compat `/api/v1`, Kupo,
Ogmios, UtxoRPC, rich — is what the observatory (CF worker) and other clients consume; "no
downtime" means preserving **read-availability of that surface**.

#81 cut a restart's heavy work from a ~90 min from-genesis re-fold to ~minutes: the backend restores
an accounting checkpoint and re-derives stake instead of re-folding. But a **downtime window
remains**. The startup order in `BeanIndexMain.main()` is:

1. `backendFactory.open()` — `RocksDB.open` takes the **exclusive** primary lock; the persisted
   index is queryable at tip **T** immediately (`RocksDbIndex.java`).
2. `assembleRuntimeProjections()` — restore the handle/DEX/ledger bundle + the accounting checkpoint
   from `<rocksdb-dir>/projections`, re-derive incremental stake.
3. `catchUpAccounting()` + `ImmutableDbBackfill.run()` — the **blocking** pre-bind fold that advances
   the projections/index over the settled delta (the ~minutes #81 left).
4. `Servers.start()` — **the first socket bind** (kupo/ogmios/utxorpc/rich/cardanoscan).
5. `liveFollow()` — N2N follow advances T toward the network tip.

Because the sockets bind only at step 4 (after step 3), for the whole of steps 1-3 nothing listens:
`curl` gets connection-refused (health `000`), caddy returns 502. `/api/v1/health` returns 200
unconditionally once bound (`CardanoscanHttpServer`); there is no chain-lag gate today. The goal is
to eliminate the minutes-long step-1-to-3 window.

Forces specific to this architecture:

- **RocksDB single-writer lock.** `RocksDB.open` is exclusive; two instances cannot open the same
  `current` dir. Any blue-green scheme needs a full-store *copy* (the whole index, not the
  ~400-500 MB checkpoint) or RocksDB secondary-instance mode (not implemented).
- **No memory headroom.** Heaps are sized ~50 GB committed on a 62 GB box (mainnet 28g + block cache
  + off-heap maps). A transient 2x instance — especially mainnet — risks OOM of the whole host.
- **Serve-while-folding already works.** `liveFollow` mutates the live `index` concurrently with the
  bound servers under the index monitor; that is the steady state. Binding *before* the backfill
  simply extends the same concurrency to the backfill fold.
- **The data does not go backwards on restart.** The persisted index at T is exactly as fresh as it
  was at shutdown; catch-up only advances freshness. Stale-but-consistent reads with a lag signal
  are the correct semantics for the read consumers.

## Decision

We will **bind and serve the read surfaces from the restored persistent state before the bootstrap
catch-up runs** (serve-during-bootstrap), and make freshness explicit:

1. **Reorder startup on persistent backends.** Move `Servers.start()` to immediately after
   `assembleRuntimeProjections()` (state at tip T) and run `catchUpAccounting()` +
   `ImmutableDbBackfill.run()` + `liveFollow()` on a background bootstrap thread. Reads are served
   from T within seconds of process start. The in-memory/snapshot backends (which have no persisted
   T to serve) keep the current bind-after-load order.
2. **Two-level health.** Add an explicit readiness distinct from liveness:
   - `live` — the process is up and the socket is bound+serving (flips as soon as `Servers.start`
     returns). `/api/v1/health` stays `200` = live.
   - `ready` — the unit is caught up (live-follow within a small slot/second lag budget of the
     network tip). Exposed on a new `/api/v1/ready` (503 until caught up).
3. **Freshness/lag advertisement.** Every read response carries a lag header (e.g.
   `X-Bean-Index-Tip-Slot`, `X-Bean-Index-Lag-Slots`, `X-Bean-Index-Ready: true|false`) so a
   consumer can distinguish stale-but-consistent from fully-current and set its own tolerance. The
   existing accounting stale-marker (#35) is reused for the accounting-derived fields, which lag by
   the catch-up until the boundary is re-folded.
4. **Bounded flip cushion at the proxy (a sliver of option (c)).** caddy gets a short, bounded
   retry/hold on the loopback upstream so the sub-second lock-handover gap (old process releases the
   RocksDB lock → new process opens+restores) is masked rather than surfaced as a 502. This bounds
   only the handover, never the catch-up.
5. **Write-path honesty.** `submitTransaction` (N2C) and any tip-sensitive/monotonic routes remain
   gated on `ready` (503 while bootstrapping) so no client mistakes a lagging unit for a current one
   on writes; pure historical/stale-tolerant reads are served immediately.

## Consequences

Positive:

- The `000`/502 window collapses from ~minutes to the seconds-long RocksDB-open+restore, at **zero
  extra memory/disk** — the only option compatible with the 62 GB box across all three nets.
- Read consumers keep a live surface across every restart; freshness is explicit, not implicit.
- Minimal blast radius: it reorders existing steps and reuses the already-proven serve-while-folding
  concurrency; no new store, no second process, no RocksDB lock changes.

Negative / follow-ups:

- Reads during bootstrap are stale by the catch-up gap. Mitigated by the lag header + `/ready` + the
  #35 stale marker; documented in the runbook and the observatory client contract.
- A residual seconds-long gap remains at the lock handover (old must release before new opens). The
  caddy cushion masks it; truly zero would require a live overlap (blue-green / RocksDB secondary),
  rejected below on cost.
- The backfill now folds concurrently with live reads; the fold must yield fairly (block-granular
  through the ingestor, as live-follow already does) so a catch-up burst does not starve readers.

## Alternatives considered

- **(a) Blue-green (shadow instance + atomic flip).** Start a second instance, restore+catch-up to
  healthy, flip the serving port, stop the old. Rejected for steady-state restarts: RocksDB's
  exclusive lock forbids opening the same `current` dir, so the shadow needs a full-store copy
  (the whole index, transient 2x disk) or unsupported secondary mode; and a 2x memory instance
  (mainnet ~28g heap again) risks OOM-ing the 62 GB host. Buys ~zero downtime but at a cost the box
  cannot pay. **Kept as a documented, one-net-at-a-time tool for store rebuild / schema migration**
  (where a checkpoint-restored shadow dir, not a copy, is warranted) — not the restart path.
- **(c) Front proxy / socket handover that queues across the swap.** caddy already fronts the
  surfaces; systemd socket activation could accept connections during the gap, but they would *hang*
  for the whole minutes-long catch-up (kernel backlog), which is worse for clients than a fast 503.
  A hold/queue proxy only helps for a sub-second flip — which is the blue-green flip mechanism, not a
  standalone availability win. We therefore adopt only its bounded-retry sliver to mask the lock
  handover (decision point 4), and reject it as the primary strategy.
- **Keep bind-after-catchup, shrink catch-up further.** Continues to serve `000` during the gap;
  #81 already pushed this to minutes and further gains hit diminishing returns while never reaching
  zero. Rejected as insufficient.
