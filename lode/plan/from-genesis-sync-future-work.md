---
type: Plan
title: "From-genesis sync — deferred optimizations & future work"
---

# From-genesis sync — deferred optimizations & future work

Forward-looking levers for the from-genesis network sync that are **scoped but
deliberately not built**, with the rationale for deferring each. The shipped state
and measurements live in
[../research/performance/from-genesis-network-sync.md](../research/performance/from-genesis-network-sync.md);
the design history is in [turbo-p2p-sync.md](turbo-p2p-sync.md).

## Where the bottleneck is today (the framing for everything below)

After the header-pace fix (M8-net #31 — header-peer grading + migration, 1.84× to
tip), the pipeline signature **flipped from header-starved to store-bound**: the
single header connection is no longer the limiter; the **store** (UTxO fold +
parallel decode + batch-apply) is.

| quantity | value | note |
|---|---|---|
| sustained store throughput | **~73 MB/s** | the current limiter |
| network **burst** rate | **~120 MB/s** | already ≈ the 1 Gbit link (~125 MB/s) |
| 1 Gbit link ceiling | ~125 MB/s | hardware |
| validation-only ceiling | ~155 MB/s (8 cores) | scales with cores |

So the *network/header* side already **bursts to ~line speed**; what caps the
**sustained** rate is now the store, not the header. This single fact is why the
header-parallelism lever below is premature.

---

## #42 — A2: parallel segmented header streams (the header ceiling-breaker)

### The idea

Today the header is **one** ChainSync stream to **one** peer. It enumerates the
chain's points sequentially, so the single (graded-fastest, post-#31) header peer's
serving rate caps header throughput. A2 runs **N header streams in parallel**, each
enumerating a **disjoint segment** of settled history, all feeding the shared
`unitQueue` → reorder buffer → in-order store. Aggregate header rate ≈ Σ(segment
rates), lifting it past a single peer toward the link.

```
                  ┌─ header stream A  [genesis .. cp1) ─┐
era-boundary cps ─┼─ header stream B  [cp1 .. cp2)      ─┼─▶ unitQueue ─▶ fetch (N) ─▶ reorder ─▶ store
                  └─ header stream C  [cp2 .. tip−k)    ─┘
```

### Segmentation — P2P-only, no CDN

Segment boundaries are the **era-boundary points** (the hard-fork transition
blocks): public, immutable protocol facts, verifiable by streaming to them — *not*
served data, so no CDN dependency (≈6–7 hashes, the same trust class as the
hardcoded genesis hash). That yields ~6–7 (uneven) segments. **Byron stays one long
segment** — its header rate is the long pole, and sub-era checkpoints would need a
first sync to mint (or persisting checkpoints across syncs).

### The hard parts (why it's high effort / high risk)

1. **Global seq across segments.** The reorder buffer + in-order store key on a
   single monotonic seq. With segments producing concurrently, a contiguous global
   seq needs each segment's unit count *before* it's enumerated (unknown). Options:
   per-segment seq spaces applied in segment order by the store, or a reserved-offset
   scheme — either is real concurrency surgery.
2. **Segment → moving-tip handoff.** The last segment ends at the live/volatile tip;
   it must hand off to the single-stream volatile follower at the settled boundary
   (tip−k) cleanly.
3. **Backpressure / memory.** Bounding produced-but-unstored across N concurrent
   segments (today one semaphore bounds one stream).
4. **Soundness boundary.** The volatile tail (last k) must stay on the single
   in-order ChainSync stream — A2 is **settled-history only** (see
   [turbo-p2p-sync.md](turbo-p2p-sync.md) §Soundness).

This is the same class of concurrent rework that bred the reorder-orphan and
short-fetch bugs in the *simpler* single-stream pipeline (see the
[network-sync report](../research/performance/from-genesis-network-sync.md) §5) — so
the risk is non-trivial.

### Expected benefit — and why it's capped right now

A2 would raise header enumeration ~6–7× — but **sustained throughput is gated by
the store (~73 MB/s) and the link (~125 MB/s), not the header**. On the current
1 Gbit box, A2 optimizes a component that is **no longer the bottleneck**, so its
payoff is capped to ~0 until the store is also scaled. Bursts already reach line
speed; the header is not what holds back the average.

### Why deferred

1. **The store is the limiter, not the header** (post-#31). Building A2 now is
   optimizing a non-bottleneck.
2. **The network already bursts to ~line speed** (~120 of ~125 MB/s). The remaining
   gap is store throughput + residual intermittency, not header enumeration.
3. **High effort + risk** (global-seq-across-segments, segment handoff) for a
   currently-capped payoff.
4. **1 Gbit link < validation ceiling** (125 < 155): even a perfect header can't
   push sustained past the link on this box.

### When to revisit (triggers)

- The **store** is scaled (more cores / off-heap UTxO laddering, ADR-0006/0010) so
  it's no longer the gate, **and** a **faster link (≥10 Gbit)** makes single-peer
  header enumeration the proven bottleneck (bursts stop reaching line speed because
  one header peer can't enumerate fast enough).
- Then A2 + more store cores together move the sustained rate toward the faster link.

---

## Related deferred items

- **Store parallelism / off-heap UTxO** — the *current* limiter. Off-heap laddering
  is staged in [ADR-0006](../decisions/0006-off-heap-storage.md) /
  [ADR-0010](../decisions/0010-off-heap-ledger-storage.md); more cores scale the
  validation linearly (the from-genesis profile already shows ~linear witness/decode
  scaling — [genesis-sync-profile.md](../research/performance/genesis-sync-profile.md)).
  **This, not A2, is the next throughput lever.**
- **Cosmetic `inFlight` permit over-hold** — RCA-proven cosmetic (no data impact; the
  sync reaches the true tip with `gap=0`, `[CLINK]=0`). Pin the exact acquire/release
  site with **per-site runtime counters that ride the next sync run** (no dedicated
  run needed), then a small fix + regression. Low priority. RCA:
  [from-genesis-network-sync.md](../research/performance/from-genesis-network-sync.md) §6.
- **`[WEDGE]` threshold** — the 20 s store-stall dump fires on benign transient
  straggler stalls (hedge-recovered). Acceptable as a stall detector; raise to ~60 s
  only if log noise becomes a concern.

## Cross-links

- Current performance + ceilings + safety: [from-genesis-network-sync.md](../research/performance/from-genesis-network-sync.md)
- Design history + the five levers + soundness: [turbo-p2p-sync.md](turbo-p2p-sync.md)
- Validation/compute profile: [genesis-sync-profile.md](../research/performance/genesis-sync-profile.md)
