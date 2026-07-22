---
type: Report
title: "Leios adopt-throughput under sustained flood — RCA + staged fix plan (per-block mempool revalidate is the adopt bottleneck)"
date: 2026-07-22
---

# Leios adopt-throughput under sustained tx-flood load

**Status:** RCA + implementation plan, 2026-07-22. No production code changed by this document
(a later step implements it). Master ~`173b199c7`; live gap measured on bundle `fa712f766`,
leios producer, `--forge-veto-ahead-fork enforce`.

**The gap (measured live, 2026-07-22):** a ~57 tx/s two-wallet braid flood no longer causes the
old catastrophes (UTxO corruption, follow-stall wedge, private fork-lock — all fixed). Instead
bean **lagged ~228 s behind the live network** mid-flood, tip stalled ~13 min, then
**self-recovered to AGREED** once load eased. During the lag: peers **HELD** (4–11, no collapse);
the enforce veto did **not** fire (`enfSkip=0` — bean was BEHIND, so it correctly never tried to
forge ahead); `PARTITION=0`; mempool sat at ~300–2000 tx; the UTxO canary stayed correct. This is
**not** peer-collapse (#28 fixed that) and **not** a fork. It is a pure **adopt-throughput-under-load**
gap: with the enforce veto preventing ahead-forging, bean's tip can advance **only** by adopting
network blocks, and under flood pressure it adopts them **too slowly** to keep pace, lagging until
the load drops.

---

## Part 1 — Root-cause analysis (verified against source, file:line)

### 1.0 The adopt path, as wired for the leios producer

The leios producer follows multi-peer (#110) through `MultiPeerFollower`. Its `chain-select` ticker
is a **dedicated platform thread** (`MultiPeerFollower.startSelectionTicker`,
`MultiPeerFollower.java:1602-1616`, via `ConsensusScheduler`) that re-runs `selectAndMaybeSwitch`
every `SELECTION_TICK_MILLIS = 200` (`:588`) with an **unconditional** `Thread.sleep(200)` between
ticks (`:1608-1609`). Each tick's switch is committed by `ChainDbReorgExecutor.executeReport`
(`MultiPeerFollower.java:3867-3879`), which fetches the branch bodies (all-or-nothing, 4 s budget —
`REORG_FETCH_BUDGET_MILLIS = 4_000`, `:421`) and calls `ReorgCoordinator.reorg`. `reorg` loops
`sink.applyBlock` **once per block** over the branch (`ReorgCoordinator.java:114-117`, the whole
method `synchronized`, `:80`).

The follow sink is the `CompositeBlockSink` assembled by `NodeBootstrap.composeFollowSink`
(`NodeBootstrap.java:247-291`). Its order is load-bearing:

1. the UTxO fold sink (`MultiForkUtxoSink`, wrapping the leios `EbFoldingBlockSink`) — `:265`;
2. **`MempoolPruneBlockSink`** — `:270`, "ordered right after the UTxO sink so its revalidate sees
   this block's spends";
3. governance / enactors / `LedgerStateTracker` (σ) / `RatifyMonitor` — `:272-289`.

`CompositeBlockSink.applyBlock` fans each block to every sink **in order, synchronously**
(`CompositeBlockSink.java:36-66`). So for every adopted block, on the single chain-select thread,
the mempool prune runs after the UTxO fold.

**Mempool mode.** The from-genesis leios producer arms **full** Conway/Dijkstra phase-1 validation
via WP6 (`FullNodeMain.armFromGenesisMempool`, called at `FullNodeMain.java:525` under
`leiosWire != NONE && snapshotUtxo != null && shelleyGenesis.isPresent()`), over
`snapshotUtxo.liveView()` — the same off-heap LSM live view `query utxo` serves. (The mempool is
sized `LEIOS_MEMPOOL_BYTES = 24_090_112` ≈ 23 MiB, `FullNodeMain.java:137` — vs the 4 MiB
cardano-node default — so it holds thousands of txs.) Full mode routes `revalidate()` to the
**incremental** path; the relaxed (`Ed25519`-per-tx) rebuild is **not** the leios cost. This is a
correction to the older "relaxed is the steady state" memory note — WP6 changed it; `armFromGenesisMempool`
is authoritative.

### 1.1 THE bottleneck (ranked #1) — `MempoolPruneBlockSink` revalidates the whole mempool **per adopted block**, `O(mempool)`, unconditionally, and doubled

`MempoolPruneBlockSink.applyBlock` (`MempoolPruneBlockSink.java:164-201`) does, for **every** adopted
block:

```
mempool.setCurrentSlot(point.slot());          // :191
if (!ids.isEmpty()) mempool.remove(ids, slot); // :195  — only when the block drained ≥1 tx
mempool.revalidate();                           // :197  — UNCONDITIONAL, every block
```

Two `O(mempool)` passes, each allocating a fresh overlay over the off-heap live UTxO:

- **`remove(ids, slot)`** (`Mempool.java:1462-1493`): when `removed > 0` it calls
  `rebuildWorkingOverlay()` (`:1487`), which builds a fresh `OverlayUtxoMap(validationBase)` and
  replays **every** held tx's UTxO delta (`:1431-1443`) — `O(mempool)`.
- **`revalidate()`** (`:1262-1272`) → `revalidateIncremental()` (`:1303-1352`): builds **another**
  fresh `OverlayUtxoMap(validationBase)` (`:1307`) and scans **every** held tx (`:1316`), calling
  `working.containsKey(input)` for each input (`incrementalDropReason`, `:1362-1381`, loop at
  `:1368-1372`) and `applyDelta` for each survivor (`:1324`) — `O(mempool × inputs)`.

Cost characteristics that make this the dominant adopt cost under flood:

1. **`O(mempool)` per block, growing with the flood.** Each `containsKey` miss falls through
   `OverlayUtxoMap.get` (`OverlayUtxoMap.java:56-57`) to `base.get(key)` where `base =
   snapshotUtxo.liveView()` — an **off-heap, decode-on-demand LSM lookup** (memtable → bloom
   filters → mmap'd runs). For a 2000-tx mempool at ~1.5 inputs that is ~3000 LSM lookups **per
   adopted block**.
2. **Unconditional.** `revalidate()` runs on **every** adopted block even when it drained nothing
   (`:197` is outside the `!ids.isEmpty()` guard). On leios, most RBs near the tip are empty/≤23-tx,
   so a catch-up chunk of mostly-empty RBs still pays one full `O(mempool)` incremental revalidate
   **per RB** for zero benefit.
3. **Doubled** when the block drains ≥1 tx: `remove`'s `rebuildWorkingOverlay` is immediately
   discarded and rebuilt by `revalidateIncremental` — the first rebuild is pure waste on this path.
4. **Per block across the whole chunk.** A catch-up chunk is up to ~16 RBs per tick (see §1.3), so
   the per-tick mempool cost is ~16 × (1–2) × `O(mempool)` overlay rebuilds + LSM scans.
5. **Under the mempool monitor.** Every path here holds the single `synchronized` Mempool monitor,
   so it serializes with N2C ingest and N2N serve (see §1.2).

**Positive feedback (why a moderate per-block cost integrates into a 13-minute lag).** The flood
adds ~57 tx/s. While bean is behind and (correctly) not forging, the only mempool drain is the
adopt-path `remove`. If per-tick adopt work rises above the network's block-production + flood rate,
the tip falls behind; the mempool grows (flood > drain); each subsequent revalidate is more
expensive (`O(mempool)` with a larger mempool); adopt throughput drops further. The 228 s lag is the
integral of that throughput deficit over the flood, and it self-heals when the flood stops: the
mempool drains via the adopt-path `remove`, per-block cost falls, throughput recovers → AGREED.
That is exactly the observed shape.

### 1.2 Ranked #2 — mempool-monitor contention with N2C ingest and N2N serve

The Mempool is guarded by one object monitor; **every** operation is `synchronized`
(`Mempool.java:58`). While the chain-select thread holds it for a per-block revalidate, three other
hot paths queue behind it:

- **N2C `LocalTxSubmission` admit** — `admit(...)` is `synchronized` (`:711/:724`); the 57 tx/s
  flood serializes against the adopt revalidate.
- **N2N `TxSubmission2` serve** — `MempoolTxProvider.entriesFrom` calls `mempool.snapshot()`
  (`MempoolTxProvider.java:129`), and `snapshot()` is `synchronized` (`Mempool.java:1596`). Under
  flood the content-version cache invalidates on every mutation, so each serve round does a full
  `List.copyOf(accepted.values())` **under the monitor** — another `O(mempool)` copy, per peer per
  round, competing with the revalidate.
- The forge is **exempt** — it reads the lock-free `forgeSnapshot()` (`:1612`, T22) — so it is not a
  contender, but the two above are.

Net: the revalidate does not just cost CPU; it **stalls ingest and serve** for its duration, and the
serve/ingest in turn delay the next revalidate. This amplifies #1 but is not an independent wedge.

### 1.3 Ranked #3 — catch-up cadence: 16-RB chunks with a 200 ms idle gap, plus large-EB fetch

The forward catch-up chunk is bounded by `ChainDbReorgExecutor` — `DEFAULT_MAX_ADOPT_CHUNK = 512`
(`:86`) **and** `DEFAULT_MAX_ADOPT_BYTES = 8 MiB` charged bytes (`:104`), with
`DEFAULT_UNKNOWN_BODY_NOMINAL_BYTES = 512 KiB` charged to each under-declaring header (`:120`; the
chunk loop is `:480-494`). Leios RB headers declare `block_body_size ≈ 0` (txs live in EBs), so the
**effective** chunk is `8 MiB / 512 KiB ≈ 16 RBs per tick`. Between ticks the ticker sleeps a fixed
200 ms **regardless of whether more backlog remains** (`:1608-1609`). So the ceiling on catch-up is
≈ 16 RBs / (tick-work + 200 ms). Under flood, tick-work balloons (§1.1/§1.2), so this ceiling
collapses. The 200 ms idle gap is pure lost throughput during an active catch-up.

Secondary within #3: the **large EB fetch**. Flood txs land in Endorser Blocks (436 txs each, per
the 512-block-fork RCA); adopting the RBs means BlockFetching + folding those EBs
(`EbFoldingBlockSink`) inside the 4 s all-or-nothing budget. A congested peer (bean is also serving
its flooded mempool to it) can push a chunk fetch past the budget → `CANNOT_FETCH` → the tip does
not advance that tick and the fetch is re-issued next tick (wasted bandwidth). The block-level
witness verify itself is **not** a top contributor: `Witnessing.allVkeyWitnessesValid` runs the
per-block Ed25519 verifications in parallel across cores (`Witnessing.java:132-135`, measured ~4×).

### 1.4 Ranked #4 — no dedicated catch-up mechanism (the handoff's suggestion) is mostly orthogonal to THIS gap

The 512-block-fork RCA (`lode/research/consensus/2026-07-21-leios-512-block-fork-rca.md`) proposes a
fork-choice/freshness rule (prefer the fresher-slot chain when far behind wall-clock) and a bounded
controlled catch-up. That RCA is about the **AHEAD** case — every fork-choice/forge gate "fails open
when AHEAD", locking bean onto a private fork. **This** gap is the **BEHIND** case: fork choice is
already correct (bean adopts the longer network chain — `ChainOrder.preferCandidate` prefers higher
blockNo), so there is no lock-in to break. The lever here is not a new fork-choice rule but making
forward adoption **fast enough to keep pace** (§1.1–§1.3). A "fresher-slot preference / bounded
catch-up" is therefore a small, optional add-on for this gap, not the fix.

### 1.5 Reconciliation with the prior follow-stall RCA (they are different failures)

`lode/research/performance/follow-stall-under-diffusion-load.md` (#28) diagnosed a **peer-delivery /
diversity** stall: bean was **I/O-idle**, parked in `MuxChannel.receive` with RequestNext already
sent, blocked because its (only 2) thin upstream peers stopped delivering blocks; jstack showed the
adoption ticker **idle in `Thread.sleep`** with nothing to adopt, all carriers parked. Fix: a
delivery-drought watchdog (#28) that re-diversifies peers.

**THIS gap is the opposite signature.** Peers HELD (4–11) — blocks were arriving — and bean lagged
anyway. So the bottleneck moved from "no blocks to adopt" (fixed by #28) to "the blocks we have take
too long to adopt under a large mempool" (§1.1). What changed since the follow-stall RCA: #28
(peer supply) + the enforce veto (keeps bean on canonical instead of a private fork) mean blocks now
reliably arrive; the residual gap is the **CPU/throughput of the adopt path itself**, dominated by
the per-block mempool revalidate. The two RCAs are complementary layers: #28 makes blocks *arrive*;
this plan makes bean *adopt them fast enough*.

### 1.6 Verified-root-cause summary

> Under sustained flood, bean's tip can advance only by adoption (enforce veto correctly blocks
> ahead-forging). Adoption runs each block synchronously through the composite sink on one
> chain-select thread, and **`MempoolPruneBlockSink` re-scans the entire mempool once (twice when the
> block drains a tx) per adopted block, unconditionally, under the mempool monitor**
> (`MempoolPruneBlockSink.java:195-197` → `Mempool.revalidate`/`remove`, `O(mempool)` overlay rebuilds
> over the off-heap live UTxO). As the flood grows the mempool, this per-block cost grows, dropping
> adopt throughput below the network's production+flood rate; the tip lags (positive feedback) until
> the flood eases and the mempool drains. Monitor contention with N2C ingest / N2N serve (§1.2) and
> the 16-RB-chunk-plus-200 ms-idle catch-up cadence (§1.3) amplify it. It is a throughput gap, not a
> fork or peer-supply gap.

---

## Part 2 — The plan (staged, independently shippable, ordered by impact)

Each piece is independently shippable and independently testable. Ship in order; A is the big win.

### Piece A — batch the mempool prune to **once per adopted chunk**, not once per block (biggest win)

**Root attacked:** §1.1 #1/#2/#4 (per-block `O(mempool)` × chunk).

**Idea.** A single reorg applies a chunk of up to ~16 RBs. After the UTxO sink has folded **all** of
them, the mempool's live base already reflects the whole chunk's spends/produces, so **one** drain +
**one** revalidate at chunk-end is byte-equivalent to N per-block revalidates. This is sound by the
same argument `revalidateIncremental` already documents (`Mempool.java:1288-1301`): an admitted tx
survives iff its inputs still resolve against the **final** UTxO and the advanced slot is still in
its validity interval — both depend only on the end-of-chunk state, not the intermediate per-block
states. Collapsing N×`O(mempool)` → 1×`O(mempool)` is up to a **16× reduction** in per-tick mempool
work during catch-up (and removes the "unconditional revalidate on empty RBs" waste entirely — the
chunk drains its union of confirmed ids once).

**Approach (files/methods).**

- Add a lifecycle hook to `BlockSink` (`node-app/.../BlockSink.java`): `default void endReorgBatch() {}`
  (a no-op for every existing sink). Fan it out in `CompositeBlockSink.endReorgBatch()`
  (`CompositeBlockSink.java`) to each child.
- `ReorgCoordinator.reorg` (`ReorgCoordinator.java:80-155`): after the `for` loop completes
  **successfully** (i.e. only on the `return true` path, never on the `applyFailed` rollback path),
  call `sink.endReorgBatch()`. The single-peer `NodeFollower` reorg-adopt (`NodeFollower.java:995-1003,
  ~1130-1136`) applies one block at a time, so its post-adopt `endReorgBatch()` == per-block — no
  behaviour change there.
- `MempoolPruneBlockSink` (`MempoolPruneBlockSink.java`): add a **deferred** mode. In `applyBlock`,
  accumulate the block's confirmed ids into a per-batch buffer and track the max slot seen; do **not**
  call `remove`/`revalidate` yet (still call `setCurrentSlot`). In `endReorgBatch()`, do the single
  `mempool.pruneConfirmed(accumulatedIds, maxSlot)` (Piece B) and clear the buffer. Keep a
  `deferBatch` constructor flag so the single-peer path and tests can opt for immediate (per-block)
  behaviour; default deferred on the multi-peer follow.
- Correctness guards for the impl agent: (1) the buffer must be **cleared** on rollback / on a
  mid-chunk sink failure so stale ids never leak into a later flush; (2) `endReorgBatch` must be
  idempotent and safe to call with an empty buffer; (3) the mempool must never be *forged from*
  between chunk-start and flush — when bean is BEHIND the veto already prevents forging, and when at
  the tip a "chunk" is a single forward-extend block (flush == per-block), so no correctness window
  opens in practice; assert this in the equivalence test.

**Composition with the shipped stack.** Purely on the adopt path (chain-select thread). Does not
touch peer management (#20–#28), egress priority (#21), the delivery-drought watchdog (#28), or the
enforce veto. It does not change the UTxO fold order or rollback semantics (the reorg-view-corruption
fixes, master `62e4747fc`) — the UTxO sink still folds per block; only the *mempool* prune is
deferred to chunk-end, reading the same final live view. It complements the enforce veto: the veto
ensures bean advances only by adoption when behind; A makes that adoption fast.

### Piece B — collapse the redundant double overlay rebuild into one `pruneConfirmed`

**Root attacked:** §1.1 #3 (drain then revalidate rebuild the overlay twice).

**Approach.** Add `Mempool.pruneConfirmed(Collection<byte[]> ids, long confirmingSlot)`
(`Mempool.java`) that: advances the slot, drops the confirmed ids **and their TTL/origin/drained
bookkeeping** (the body of `remove` minus its `rebuildWorkingOverlay`), then runs the incremental
revalidate **once** (the surviving set re-scanned against a single fresh overlay). This removes the
wasted `rebuildWorkingOverlay` at `Mempool.java:1487` on the adopt path (the overlay it builds is
immediately discarded by `revalidateIncremental` at `:1307`). `remove(...)` keeps its current
behaviour for its other callers; only `MempoolPruneBlockSink` switches to `pruneConfirmed`. B lands
under A (A calls `pruneConfirmed` once per chunk) but is separately shippable (wire
`MempoolPruneBlockSink` to `pruneConfirmed` per-block first, prove equivalence, then defer with A).

**Trade-off/risk:** none functionally — `pruneConfirmed` produces the identical held set as
`remove`+`revalidate`; it just skips one redundant overlay build. Guard with the equivalence test.

### Piece C — serve N2N `TxSubmission2` from the lock-free snapshot (remove serve↔adopt monitor contention)

**Root attacked:** §1.2 (N2N serve `snapshot()` contends on the monitor with the adopt revalidate).

**Approach.** Route `MempoolTxProvider.entriesFrom` (`MempoolTxProvider.java:129`) through a
lock-free read of the T22 `cachedSnapshot` (the same immutable, copy-on-write list the forge already
reads via `forgeSnapshot()`, `Mempool.java:1612`) instead of the `synchronized` `snapshot()`
(`:1596`). Add a public lock-free `serveSnapshot()` accessor if a distinct name is preferred; the
contract is identical to `forgeSnapshot` ("at most one committed mutation behind"). Serving a
one-mutation-stale tx list is already the documented snapshot semantic and is harmless (a peer
re-pulls next round). This decouples the busiest serve path from the adopt path so a large mempool no
longer makes every serve round fight the revalidate for the monitor.

**Composition.** Independent of A/B. #23's outbound shed and #21's egress priority remain the
backstops; C removes the *mempool-monitor* contention axis they do not address.

**Trade-off/risk:** low — the change is read-path only; the anti-spam `relaxedLocalOnly` gate
(`MempoolTxProvider.java:126,148`) still applies (it reads `isFullValidationEnabled()` / `isLocalOrigin`,
both cheap; keep `isLocalOrigin` reads as-is or mirror into the lock-free view if profiling shows it
contends).

### Piece D — no inter-tick idle sleep while actively catching up

**Root attacked:** §1.3 (the fixed 200 ms gap between 16-RB chunks caps catch-up throughput).

**Approach.** In the selection ticker loop (`MultiPeerFollower.java:1602-1616`), when the last tick's
outcome was **SWITCHED and more backlog remains** (bean still measurably behind the best peer tip /
wall clock), re-run `selectAndMaybeSwitch` immediately (skip the 200 ms sleep), bounded by a small
consecutive-burst cap (e.g. ≤ 4–8 back-to-back chunks) before yielding one normal sleep, so the
platform thread cannot monopolise. Keep the full 200 ms sleep when at the tip or when the tick made
**no progress** (`CANNOT_FETCH`/`KEPT`) so it never busy-spins on a failing fetch. This raises
catch-up throughput once A/B have cut per-block cost — the two compose multiplicatively.

**Composition.** The health monitor, delivery-drought watchdog (#28), liveness shed (#23) and forge
loop are **separate threads** on their own cadences, so a tighter chain-select loop does not delay
them; verify none keys off `SELECTION_TICK_MILLIS`. Gate behind a flag (default on, revertible).

**Trade-off/risk:** a runaway catch-up loop could hold CPU; the burst cap + progress-gated
fast-path bound it. Must only fast-path on genuine forward progress.

### Piece E (optional) — bounded freshness-aware catch-up hint

**Root attacked:** §1.4 (the handoff's suggestion), for completeness. Low priority for this gap.

Since fork choice already adopts the longer network chain when behind, E is not required to close the
lag. If profiling after A–D still shows a residual, consider a bounded controlled catch-up (raise the
per-tick chunk while behind wall-clock, still fetchable-bounded) — but only after A/B remove the
per-block cost, since a bigger chunk without A multiplies the very cost that is the bottleneck. Keep
E behind a flag and gate it on measured need.

---

## Part 3 — Synthetic deterministic reproduction (red before / green after)

Per CLAUDE.md ("synthesize soaks — don't default to wall-clock" / "synthetic ground truth — don't
default to an external oracle"): reproduce the bean-side controllable property **offline**,
deterministically, with a hand-constructed scenario whose answer is known by construction. No
network, no live node, no sleeps in the assertion path.

### Ground-truth scenario (hand-computable, drives the REAL adopt path)

- Build a **full-validation** `Mempool` over a synthetic base UTxO map: `N = 2000` outputs, each an
  entry keyed by a known `TxIn`, with genesis-style `ProtocolParams` and a fixed `SlotTime`. Because
  we mint the UTxO and the txs, every admission outcome and every drop-reason is known by
  construction (synthetic ground truth).
- Seed `N` valid single-input single-output txs (each spends one distinct base output, all witnesses
  valid), so the mempool holds ~2000 txs — the observed flood size.
- Construct a synthetic branch of `K` adopted blocks (e.g. `K = 512` to exercise the chunk path):
  mostly-empty RBs plus a few that confirm a handful of mempool txs (drop-on-adopt) and produce new
  outputs. Feed them through the **real** `ReorgCoordinator` + `CompositeBlockSink` (a real UTxO sink
  over an in-heap `OverlayUtxoMap`/in-memory `LiveUtxo` + the real `MempoolPruneBlockSink`), i.e. the
  production adopt path — not a mock of it.

### Acceptance predicate 1 — revalidation count is `O(chunks)`, not `O(blocks)`

Instrument the `Mempool` with a **test-visible counter** of full held-set revalidation passes (bump
once in `revalidateIncremental` and once in `rebuildWorkingOverlay`). Adopt the `K`-block branch as
the follow would (chunked reorgs) and assert:

- **RED (current code):** counter ≈ `blocks × 2` on drain blocks, `blocks × 1` on empty blocks — i.e.
  it scales with the **number of blocks**.
- **GREEN (after B):** the double rebuild is gone (`× 2 → × 1`).
- **GREEN (after A):** counter == **number of reorg chunks** (e.g. `K/16`), not `K` — the decisive
  property "adopt cost is `O(chunks × mempool)`, not `O(blocks × mempool)`."

This is the CI-able, deterministic encoding of the fix. It is a genuine discriminator: it fails on
current code and passes only when the prune is actually batched.

### Acceptance predicate 2 — equivalence (batched == per-block final state)

Adopt the same synthetic branch twice — once with `MempoolPruneBlockSink` in immediate (per-block)
mode, once deferred (batched) — and assert the **final mempool held set (ids, order, bytes) is
byte-identical**. This guards that A/B change *only* the number of passes, never the result. This is
the "synthetic ground truth" correctness gate; it needs no cardano-node oracle.

### Acceptance predicate 3 — throughput bound (wall-clock-free regression guard)

A timed micro-benchmark (a `benchmark`-module JMH bench, `MempoolAdoptThroughputBench`, or a unit
test with a generous absolute bound): time adopting `K` blocks with a 2000-tx mempool. Assert the
batched path is a large factor faster than per-block (e.g. ≥ 8× on the 16-RB chunk). Not a soak — a
single deterministic timing, run offline, that catches an absolute-cost regression.

### Acceptance predicate 4 — serve does not contend with adopt (Piece C)

Deterministic `node-app` test: run a concurrent `MempoolTxProvider.entriesFrom` serve loop against a
2000-tx mempool while a revalidate runs on the adopt thread; assert the serve path takes the
lock-free snapshot (no `synchronized` monitor acquisition on the serve path — assert via a seam/
instrumented monitor, mirroring the T22 forge-snapshot tests) and that a concurrent revalidate is not
blocked by serving.

### Acceptance predicate 5 — cadence (Piece D)

Deterministic ticker test: script a follow where bean is `M` blocks behind with fetchable chunks;
assert the ticker issues consecutive `selectAndMaybeSwitch` calls **without** the 200 ms sleep while
progress is made (bounded by the burst cap), and reverts to the normal sleep at the tip / on
`CANNOT_FETCH`. Model on the existing `startSelectionTicker` / `runSelectionTick` seam
(`MultiPeerFollower.java:1602-1648`).

---

## Part 4 — TDD sequence

1. **RED** — predicate 1 (revalidations-per-chunk counter) against current code → fails
   (`≈ blocks`). Also predicate 3 (throughput bound) → fails.
2. **GREEN B** — add `Mempool.pruneConfirmed`; wire `MempoolPruneBlockSink` to it per-block. Counter
   drops `blocks×2 → blocks×1`. Predicate 2 (equivalence) green.
3. **GREEN A** — add `BlockSink.endReorgBatch` + `CompositeBlockSink` fan-out +
   `ReorgCoordinator.reorg` post-loop call + `MempoolPruneBlockSink` deferred mode. Counter drops to
   `chunks`. Predicate 2 stays green (batched == per-block). Predicate 3 now green (≥ 8×).
4. **GREEN C** — route `MempoolTxProvider` to the lock-free snapshot; predicate 4 green.
5. **GREEN D** — fast-path the ticker; predicate 5 green.
6. **Regression** — a `Regression_<issue>_leios_adopt_throughput_under_load` test that fails on the
   pre-fix code (predicate 1 or 3) and passes after (rule 9). Positive + negative tests per piece
   (rule 4/8): positive = throughput/equivalence; negative = a mid-chunk sink failure clears the
   deferred buffer (no stale-id leak) and leaves the mempool consistent; a rollback re-admits
   correctly with the batched prune (reuse the defect-B `reAdmitDrainedAbove` invariants).

## Part 5 — Rollout

- **A/B** are performance-equivalence refactors (byte-identical mempool contents, proven by predicate
  2). Ship default-on with a revert flag (`-Dcardano.bean.mempool.batchPrune=false` restores
  per-block). No monitor→enforce flip needed — no consensus rule changes.
- **C** is a read-path change; ship default-on with a revert flag; #23/#21 remain backstops.
- **D** changes timing; ship behind a flag (default on), then validate on the live leios producer:
  run the controlled ~57 tx/s two-wallet braid flood on a bundle carrying A–D and compare the
  measured `📊 lat[30s]` lag and mempool depth against `fa712f766`. Acceptance: the mid-flood lag
  stays bounded (target: tip never lags beyond a small multiple of the block interval; no multi-minute
  stall) with peers held, `enfSkip=0`, `PARTITION=0`, UTxO canary correct. Tag the deploy
  (`deploy/darwin2-leios/<UTC>`).
- Keep the enforce veto ON throughout — these fixes make the "advance only by adoption when behind"
  regime that the veto creates actually keep pace.

## Part 6 — Trade-offs & risks (summary)

- **A:** the mempool is un-drained for a sub-second mid-chunk window; safe because bean does not forge
  while behind (veto) and at-tip chunks are single blocks. Must clear the deferred buffer on
  rollback/failure and only flush on the success path. Correctness guarded by predicate 2.
- **B:** none functional (removes a redundant rebuild); guarded by predicate 2.
- **C:** serves a one-mutation-stale tx list — already the documented contract; harmless.
- **D:** risk of CPU monopolisation / busy-spin — bounded by the consecutive-burst cap and
  progress-gated fast-path (skip sleep only on SWITCHED-with-more).
- **E:** deferred; a larger chunk without A would multiply the bottleneck, so gate on measured need.

## Part 7 — Impact ranking (for the implementation agent — do A first)

1. **A + B** (batch + single overlay rebuild) — up to ~16× cut in per-tick mempool adopt cost; directly
   attacks the dominant `O(blocks × mempool)` → `O(chunks × mempool)`. **Start here.**
2. **D** (no idle sleep during catch-up) — multiplies A/B's win into higher catch-up throughput.
3. **C** (lock-free serve) — removes the serve↔adopt monitor contention amplifier.
4. **E** (freshness catch-up) — optional; only if a residual remains after A–D.

## See also

- `lode/research/consensus/2026-07-21-leios-512-block-fork-rca.md` — the AHEAD lock-in gap (distinct;
  fixed by the enforce veto).
- `lode/research/performance/follow-stall-under-diffusion-load.md` — #28 peer-delivery stall (the
  opposite, I/O-idle, signature; complementary layer).
- `lode/research/performance/forge-adopt-latency.md` — forge-side latency (a different axis: our
  block → network, not network block → our tip).
- `lode/research/storage/utxo-reorg-view-corruption.md` — the UTxO fixes (master `62e4747fc`) A must
  not disturb.

## Source anchors (file:line)

- Adopt path: `MultiPeerFollower.java:1602-1616` (ticker, 200 ms sleep `:1608`), `:3867-3879` (reorg
  executor), `:588` (`SELECTION_TICK_MILLIS`), `:421` (`REORG_FETCH_BUDGET_MILLIS`).
- Chunking: `ChainDbReorgExecutor.java:86,104,120,480-494` (16-RB effective chunk).
- Reorg apply: `ReorgCoordinator.java:80,114-117`; `CompositeBlockSink.java:36-66`.
- Sink order: `NodeBootstrap.java:247-291` (UTxO `:265`, MempoolPrune `:270`).
- **The bottleneck:** `MempoolPruneBlockSink.java:164-201` (`:195` remove, `:197` unconditional
  revalidate) → `Mempool.java:1262-1272` (`revalidate`) → `:1303-1352` (`revalidateIncremental`, fresh
  overlay `:1307`, per-input `containsKey` `:1368-1372`) → `:1462-1493` (`remove`, `rebuildWorkingOverlay`
  `:1487`) → `:1431-1443` (`rebuildWorkingOverlay`). `OverlayUtxoMap.java:56-57` (base = off-heap live
  view).
- Mempool mode: `FullNodeMain.java:525` (`armFromGenesisMempool`), `:137` (`LEIOS_MEMPOOL_BYTES`);
  `Mempool.java:58` (single monitor), `:1596` (`snapshot` synchronized), `:1612` (`forgeSnapshot`
  lock-free).
- Serve contention: `MempoolTxProvider.java:126,129,148`.
