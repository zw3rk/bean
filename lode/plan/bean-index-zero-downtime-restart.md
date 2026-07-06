---
type: Plan
title: "Zero-downtime bean-index restart — serve-during-bootstrap (implementation plan)"
status: Proposed (not started)
---

# Zero-downtime bean-index restart — serve-during-bootstrap

Implements [ADR-0037](../decisions/0037-bean-index-zero-downtime-restart.md). Goal: eliminate the
minutes-long window where a restarting unit's socket is unbound (`curl` → `000`, caddy → 502) by
binding the read surface from the restored persistent state before the bootstrap catch-up, and
making freshness explicit.

## Context / current order (to change)

`BeanIndexMain.main()` today: backend open (tip T queryable) → `assembleRuntimeProjections` →
`catchUpAccounting` + `ImmutableDbBackfill.run` (blocking, ~minutes) → `Servers.start` (first bind)
→ `liveFollow`. We move the bind ahead of the blocking fold on persistent backends.

## Phase 0 — Instrumentation & baseline (no behaviour change)

- Add structured startup timing spans already partially present (`backend open complete`,
  `runtime projection assembly complete`, `API serving ready`, `startup total`) to a single
  machine-readable line, and record wall-clock T_bind_today for each net (the size of the window we
  are removing).
- Add a lag computation helper on the live index: `tipSlot`, `lagSlots(networkTipEstimate)` sourced
  from the live-follow's last-seen network tip. Pure/unit-testable.

## Phase 1 — Two-level health + lag header (surface, backend-agnostic)

- `CardanoscanHttpServer`: keep `/api/v1/health` = `200` (liveness). Add `/api/v1/ready` returning
  `200` iff `ready` (caught up within the lag budget), else `503` with the current lag in the body.
- Add response headers on all read surfaces (`RichHttpServer`, `CardanoscanHttpServer`, Kupo/Ogmios
  where feasible): `X-Bean-Index-Tip-Slot`, `X-Bean-Index-Lag-Slots`, `X-Bean-Index-Ready`.
- Introduce a `Readiness` holder (an `AtomicBoolean caughtUp` + lag supplier) constructed in `main`
  and threaded into `Servers.start` alongside the existing `projectionApisReady` supplier. Default
  `caughtUp=false` at bind, flipped `true` when live-follow first reaches the lag budget.
- Reuse the #35 accounting stale-marker for accounting-derived fields while `caughtUp=false`.
- Tests: readiness flips; `/ready` 503→200 transition; headers present and monotonic tip.

## Phase 2 — Reorder: bind-before-catchup on persistent backends (core)

- In `main()`, when the backend is persistent (rocksdb/lsm) and has a non-empty tip T:
  1. `backendFactory.open()` → `assembleRuntimeProjections()` (unchanged; state at T).
  2. `Servers.start(...)` **here** (reads served from T), with `Readiness.caughtUp=false`.
  3. Spawn a **bootstrap thread**: `catchUpAccounting()` → `ImmutableDbBackfill.run()` →
     `ingestor.finishBackfill()` → `persistRuntimeProjections()` → `projections.enableAnchorArchive()`
     → start `liveFollow()`; when the follow reaches the lag budget, set `caughtUp=true`.
  - Preserve the exact ordering of `finishBackfill` / `persistRuntimeProjections` /
    `enableAnchorArchive` currently in `main` — only their *position relative to the bind* changes.
- In-memory/snapshot backends (no persisted T to serve) keep the current bind-after-load order
  (there is nothing to serve early); gate the reorder on `backend.settledTip().isPresent()`.
- Concurrency: the backfill folds into the same live `index` + `archiveBus` the bound servers read —
  this is the same model `liveFollow` already uses. Ensure the backfill applies block-granularly
  through the ingestor (it does) so reads are not starved; add a fairness/yield check if a catch-up
  burst is observed to hold the index monitor too long.
- Shutdown hook unchanged in intent, but must stop the bootstrap thread cleanly if a restart lands
  mid-catch-up (interrupt + join before `backend.close()` releases the RocksDB lock).
- Tests: a persistent-backend start serves a known historical read *before* the backfill completes;
  `caughtUp` flips only after follow reaches the budget; a restart mid-bootstrap releases the lock
  and re-binds cleanly.

## Phase 3 — Proxy handover cushion (infra, bounds only the lock gap)

- `modules/bean-index.nix`: on each per-net loopback upstream, add a **bounded** caddy
  retry/hold (e.g. `lb_try_duration` + a few-second `lb_try_interval`, or `handle_errors` retry on
  dial failure) so the sub-second window between the old process releasing the RocksDB lock and the
  new process binding is retried rather than returned as 502. Keep the bound small (single-digit
  seconds) so a genuinely down unit still fails fast.
- Optionally point a systemd/monitoring health probe at `/api/v1/ready` (readiness) while keeping the
  restart/liveness decision on `/api/v1/health` — so an operator dashboard shows "serving but
  catching up" distinctly from "down". Do **not** gate `Restart=on-failure` on `/ready` (a
  legitimately lagging unit must not be killed).
- No change to ports, heaps, or the newest-mtime launcher.

## Phase 4 — Consumer contract + runbook

- Document the freshness contract for the observatory CF worker and other `/v1` consumers: reads are
  stale-but-consistent during bootstrap; honor `X-Bean-Index-Ready` / `X-Bean-Index-Lag-Slots`;
  writes/tip-sensitive calls get 503 until ready.
- Add a runbook entry under `lode/runbooks/` for a bean-index restart: expected `live` within
  seconds, `ready` within the #81 catch-up minutes, how to read the lag headers, and the
  store-rebuild fallback (below).

## Phase 5 (deferred, documented) — Blue-green for store rebuild / schema migration only

- For a RocksDB schema bump / store rebuild (not a normal restart), document a one-net-at-a-time
  blue-green: build a fresh checkpoint-restored shadow dir (not a full copy), let it reach `ready`,
  then flip the caddy upstream to the shadow port and retire the old. Explicitly out of scope for the
  steady-state restart (memory/lock cost per ADR-0037).

## Sequencing / risk

- Phase 1 is independent and ships first (surface-only, no reorder).
- Phase 2 is the core change and depends on Phase 1's `Readiness` holder.
- Phase 3 depends on Phase 1's `/ready` existing but is otherwise independent infra.
- Main risks: (a) read starvation during a catch-up burst — mitigated by block-granular folding +
  fairness check; (b) mid-bootstrap restart lock release — mitigated by the interrupt+join in the
  shutdown hook; (c) consumers treating stale reads as current — mitigated by the lag header + `/ready`
  contract in Phase 4.
