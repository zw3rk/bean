---
type: ADR
title: "ADR-0034: Coalesced settlement fsync on the async settler"
---

# ADR-0034: Coalesced settlement fsync on the async settler

- **Status:** Accepted — implemented (`ChainDb` coalescing syncer + `ImmutableDb`
  batched fsync), red→green (`ChainDbDeferredFsyncTest`), full `:storage:test` green.
- **Date:** 2026-07-02
- **Related:** [ADR-0020](0020-segmented-immutabledb.md) (segmented ImmutableDb + batched
  fsync primitive); the async settler (`ChainDb`, "announce ⊥ settle"). Supersedes an earlier
  standalone "defer the settlement fsync off the forge path" design that predated the async
  settler and appended inline.

## Context

`ChainDb` already moves the settlement **append** off the forge thread: `addBlock` links the
block into the volatile fragment and returns; a daemon **settler** drains the beyond-`k`
backlog into the `ImmutableDb` off the instance monitor ("announce ⊥ settle"). So forge/announce
latency no longer waits on a settling block's disk write.

What remained: each settler append still issued its own `fsync` (`channel.force`) — so a
catch-up burst paid one fsync per settled block on the settler thread, and the settler drained
no faster than the disk could fsync. `ImmutableDb` already had the primitive to do better —
`append(…, fsync=false)` + `sync()` (added for the from-genesis bulk loader, ADR-0020) — it just
wasn't wired into the settler.

## Decision

The settler appends settling blocks with **`fsync=false`** and flags `pendingSync`; a second
daemon (`chaindb-syncer`, `SYNC_INTERVAL_MS = 1000`) issues **one** `immutable.sync()` per cadence
whenever a settlement is owed, coalescing a burst of appends into a single `force`. `ChainDb.sync()`
exposes an explicit, deterministic flush (tests, graceful checkpoints). `close()` stops the syncer,
then `immutable.close()` force-syncs as the durability backstop.

**Safety.** The settling block is `k`-deep (final, already on the network), so a crash losing the
un-synced tail is recoverable — `Segment.scan()` drops a torn tail on reopen (covered by
`ImmutableDbTest`/`SegmentTest`), and `close()`'s force is the backstop. Durability is deferred, not
dropped.

**`size()` exactness (regression found + fixed).** Faster settling raised the hit-rate of a
pre-existing race in `ChainDb.size()`: it sampled the frontier (`tipNumber`), the `recent` scan, and
`immutable.size()` at three different instants, so a block the settler had appended but not yet
removed from `recent` could be counted in **both** stores (+1). Fixed by taking a **consistent
`[count, frontier]` snapshot** under the monitor (`ImmutableDb.countAndTip()`), with the `recent`
scan in the same critical section — so an in-flight block is either at/below the frontier (deduped)
or still purely volatile, never both. Lock order `ChainDb → ImmutableDb` matches existing callers
(`firstSlot`/`holdsGenesis`); no reverse nesting exists, so no deadlock.

## Consequences

- **+** Catch-up settling drains at append speed, not fsync speed; one fsync per second replaces one
  per block under a burst — less I/O amplification, faster backlog drain, no change to the forge path.
- **+** `ImmutableDb.fsyncCount()` added as an observability counter + the test seam pinning the
  deferred path.
- **+** `size()` is now exactly-once under concurrent settling (the race is closed, not just made
  rarer) — verified by 3× full-suite `concurrentAppendAndRead` under load (was 2/2 failing).
- **−** A settled block's durability now lags its append by up to `SYNC_INTERVAL_MS`; acceptable
  because the block is already `k`-deep + on the network (re-fetchable) and `close()` force-syncs.
