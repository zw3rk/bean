---
type: Design
title: "bean-index backfill infrastructure - safe-while-live re-fold, shadow build, atomic swap"
date: 2026-07-05
---

# bean-index backfill infrastructure (task #72)

A reusable wrapper that lets a bean-index backfill — one that needs a **full re-fold** of the
settled chain to re-derive fields from complete block/tx processing — run **in parallel with the
live system**, write into a **shadow** output, **atomically swap** the result in on completion, and
expose **queryable progress**. Readers never observe a half-built index; an abort or failure leaves
the live index exactly as it was.

Package: `com.zw3rk.bean.index.backfill`.

## Gap analysis — what existed vs what this adds

| Concern | Already existed | What #72 adds |
|---|---|---|
| Fold every settled block | `ingest/ImmutableDbBackfill.run(db, sink, decoder, resumeAfter, upToInclusive)` — block-order fold over the offset-indexed `ImmutableDb`, decode-pluggable, resume/bounded, concurrency-safe reads (`runLive` folds a growing db). | Reused unchanged as the fold engine. |
| Progress | `ImmutableDbBackfill` **logs** a `[backfill] N/total · blk/s · ETA` line every 250k blocks — not queryable, not structured. | `BackfillProgress` (structured, with `compute()` deriving pct/rate/eta) published to a `BackfillProgressSink`: in-memory status board **and/or** `sentry.backfill_progress` (a `ReplacingMergeTree(updated_at)` upsert keyed on `(job, network)`). |
| Checkpoint / resume | `AccountingCheckpointStore` / `ProjectionBundleStore` persist projection bundles via atomic file writes; `AccountingBootstrapCatchup` folds the settled delta. | Orthogonal — this wraps the fold, not the checkpoint. |
| ClickHouse push | `JsonEachRowSinks.{DirectorySink,ClickHouseSink}` + `ClickHouseAnchorSink` — Java POSTs `INSERT … FORMAT JSONEachRow`. **No DDL from Java.** Atomic swap existed only in shell (`scripts/cip26-cnt-reload.sh`: `RENAME TABLE live TO backup, stage TO live`). | `ClickHouseClient` (reusable HTTP: `execute(ddl)` + `insertJsonEachRow`) and `ClickHouseTableTarget` — shadow `<table>__shadow` via `CREATE … AS`, swap via `EXCHANGE TABLES` from Java. |
| On-disk projection swap | Atomic **file/manifest** writes (`tmp + fsync + Files.move(ATOMIC_MOVE)`), but no whole-dir shadow swap; a true dir rename onto a non-empty dir is not atomic on POSIX. | `ProjectionDirTarget` — a **generation dir + `current` pointer flip** (pointer rewritten with the same atomic-move primitive). |
| Safe-while-live orchestration | — | `BackfillJob` — ties fold + shadow + atomic swap + progress + abort/empty-guard together; sync `run()` or background `start()` (virtual thread + `Handle`). |

## API shape

A concrete backfill supplies a `BackfillJob.Spec`: `{ name, network, db, decoder, resumeAfter,
upToInclusive, foldSink, finishShadow?, target, progress?, progressEveryBlocks, commitOnEmpty }`.

- `BackfillTarget` (open SPI): `beginShadow()` → fold → exactly one of `commit()` / `abort()`.
  Both idempotent; `commit` swaps atomically, `abort` discards the shadow with live untouched.
  - `ClickHouseTableTarget(client, tables)` — exposes a `RowSink shadowRowSink()` that accepts
    **live** table names and redirects each row to `<table>__shadow`, so the projection code is
    unaware it is building a shadow. `commit` = flush + per-table `EXCHANGE TABLES live AND shadow`
    + drop the now-old shadow.
  - `ProjectionDirTarget(root)` — `beginShadow()` gives a fresh `gen-<uuid>/` dir (`shadowDir()`);
    `commit()` flips `<root>/current` to it; `activeDir()` resolves the live generation.
- `BackfillProgressSink`: `InMemoryBackfillProgressSink` (queryable `latest(job)` / `all()`),
  `ClickHouseBackfillProgressSink` (best-effort upsert into `sentry.backfill_progress`), composable
  via `andThen`.
- `BackfillJob.run(spec)` (sync) / `start(spec)` → `Handle{ progress(), abort(), await() }`.

## Atomic-swap mechanism

- **ClickHouse:** `EXCHANGE TABLES sentry.T AND sentry.T__shadow` — a single atomic swap per table;
  a reader of `T` sees either all-old or all-new, never half-built. Because the shadow is a full
  re-fold and the tables are `ReplacingMergeTree`, the swap makes the freshly-derived data
  authoritative in one step. Multi-table backfills issue one `EXCHANGE` per table (each individually
  atomic — the granularity ClickHouse offers).
- **Projection dir:** a `current` pointer file names the live generation. `commit()` rewrites it via
  `tmp + fsync + Files.move(ATOMIC_MOVE) + dir-fsync` (the primitive `ProjectionBundleStore` /
  `AccountingCheckpointStore` already use for manifests). A true directory rename is avoided because
  `Files.move(..., ATOMIC_MOVE)` onto a non-empty dir is not atomic on POSIX and Java exposes no
  `renameat2(RENAME_EXCHANGE)`.

## Idempotency & abort safety

- Both targets guard `commit`/`abort` with an internal state machine — a repeat `commit` is a no-op
  (never swaps the fresh data back out); `abort` after a successful `commit` is a no-op.
- **Empty-fold guard:** a fold producing zero blocks *aborts* rather than swapping an empty index
  over a populated live one (unless `commitOnEmpty`).
- Abort is cooperative: the job checks an abort flag per block and unwinds to `target.abort()`.
  Because the fold only ever wrote the shadow, live is untouched on abort/failure.

## Progress surface

`sentry.backfill_progress` (schema.sql): `{ job, network, state, blocks_done, tip_block,
total_blocks, pct, rate_blocks_s, eta_seconds, detail, started_at, updated_at }`, engine
`ReplacingMergeTree(updated_at) ORDER BY (job, network)`. Query the current status with
`SELECT job, state, pct, rate_blocks_s, eta_seconds FROM sentry.backfill_progress FINAL`. In-process
callers read `InMemoryBackfillProgressSink.latest(job)` or `Handle.progress()`.

## How a future backfill uses it (e.g. the protocol-version backfill, task #70)

```java
var client = new ClickHouseClient(endpoint, "sentry", user, pass);
var target = new ClickHouseTableTarget(client, List.of("block_header"));
var rows   = target.shadowRowSink();
var progress = new InMemoryBackfillProgressSink()
    .andThen(ClickHouseBackfillProgressSink.connect(endpoint, "sentry", user, pass));

BackfillJob.run(new BackfillJob.Spec(
    "protocol-version", network, immutableDb, ImmutableDbBackfill.cardano(),
    /*resumeAfter*/ null, /*upToInclusive*/ null,
    block -> {
        // re-derive protocol_major/minor per block from full processing …
        rows.accept("block_header", blockHeaderRowJson);
    },
    /*finishShadow*/ null, target, progress,
    BackfillJob.DEFAULT_PROGRESS_EVERY_BLOCKS, /*commitOnEmpty*/ false));
```

For an on-disk projection rebuild, swap `ClickHouseTableTarget` for `ProjectionDirTarget(root)`,
fold into an in-memory projection, and use `finishShadow` to serialise the bundle into
`target.shadowDir()` before the pointer flip.
