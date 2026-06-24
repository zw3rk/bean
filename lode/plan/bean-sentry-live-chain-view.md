---
type: Plan
title: "bean-sentry — live chain view (spine + fork strands + reorg animation)"
---

# bean-sentry — live chain view

Status: **proposed** (2026-06-24). A new observatory panel: the recent chain as a live
`*──*──*──…` **spine** with new blocks arriving on the **right**, **forks as strands above/below**,
and a **reorg animation** when the spine's own tip loses and is demoted to an orphan. Companion to
the streaming transport it rides on: [ADR-0026](../decisions/0026-observatory-streaming-transport.md)
(SSE over a per-network Durable Object hub — read it first; this doc is the *what to draw*, that is
the *how it arrives*). Grounds in the live observatory (`cloud/sentry-api-cf`).

> **One-line thesis:** the data is already a DAG — `sentry.block_header_seen` carries **`prev_hash`** —
> so the spine and its forks are a *layout* problem, not a capture problem. The only missing pieces are
> one endpoint (`/v1/chain`), a pure `ChainModel`, and a renderer driven by the ADR-0026 delta stream.

---

## 1. The picture

```
                      ┌─*        ← fork strand (above): a competing block at height N
   …──*──*──*──*──────*──*       ← the spine: best chain, newest on the RIGHT, tip pinned right
            └─*                  ← fork strand (below): an orphaned branch (loser)
```

- New blocks **enter from the right**; the whole spine shifts left by one step (`*──*──*` grows).
- A competing block at an existing height appears as a **strand** above (first competitor) or below
  (second), with a connector back to the shared parent on the spine.
- **Reorg (the marquee):** when the spine's own latest block ends up on the *losing* branch, it is
  **demoted** — it slides off the centre line into a strand and recolours to "orphan", while the
  winning branch is **promoted** up onto the spine. The "track switch."

Colour follows the existing fork semantics (`fork_branch.role`): spine/winner `--accent` (green),
orphan/loser `--warn`/`--bad` (amber/red), undecided `--dim` (grey).

---

## 2. The data is already a DAG

Everything needed is in ClickHouse today (`config/sentry-clickhouse/schema.sql`):

| Need | Source | Columns |
|---|---|---|
| Nodes + parent edges (spine + strands) | `sentry.block_header_seen` | `block_hash`, **`prev_hash`**, `slot_no`, `block_no` |
| First-seen time (animation) + confidence | same, aggregated | `min(observed_at_unix_nanos)`, `uniqExact(sensor_id)` |
| Block → pool label | `sentry.block_header_attributed` | `pool_id_bech32`, `ticker` |
| Fork detection / resolution events | `sentry.fork_events` | `fork_created` / `rollback_observed` / `fork_resolved`, `anchor_hash`, `related[]` |
| Winner / loser / undecided + orphaned set | `sentry.fork_branch` | `role`, `block_hashes[]`, `tip_block_no`, `sensors_seen`, `length_blocks` |

Competing blocks **share a `block_no`** (same height, different hash) — exactly what renders as
strands. The view's spine choice mirrors the forktracker's own `BlockDag.resolveForks` heuristic, so
the picture agrees with the `fork_branch` table.

---

## 3. The one missing endpoint — `/v1/chain`

One row per *block* (not per sensor), windowed:

```sql
-- GET /v1/chain?network=preview&minutes=30   (the DO's data source; also a public REST endpoint)
SELECT h.block_hash,
       any(h.prev_hash)              AS prev_hash,
       any(h.slot_no)                AS slot_no,
       any(h.block_no)               AS block_no,
       any(h.issuer_vkey_hash)       AS pool_id,
       min(h.observed_at_unix_nanos) AS first_seen_ns,   -- the diffusion front (earliest sighting)
       uniqExact(h.sensor_id)        AS sensors_seen      -- confidence
FROM sentry.block_header_seen h
WHERE h.network = {net} AND h.observed_at > now() - INTERVAL {minutes} MINUTE
GROUP BY h.block_hash
ORDER BY block_no ASC, slot_no ASC
```

Return `{ blocks, forks }` where `forks` is the current `fork_branch` roles + recent `fork_events`
(so the consumer knows which tips are resolved losers and the settle-depth *K*). Optionally join
`block_header_attributed` for the ticker. A ~30-min window at ~20 s/block ≈ **~90 blocks** — a cheap,
bounded scan. This endpoint is consumed by the **`ChainHubDO`** (ADR-0026), and also kept as a public
REST endpoint for `curl`/debug and as a non-streaming fallback.

---

## 4. `ChainModel` — DAG → spine → lanes (pure, server-side)

The spine + reorg logic is a **pure function** that runs **inside the `ChainHubDO`** (ADR-0026 §A), so
all clients share one authoritative spine and a late joiner's `init` is consistent. The browser is a
thin renderer.

```
build(blocks, forks):
  1. index = Map<hash, block>; link each block to its parent via prev_hash.
  2. tips  = blocks with no observed child in the window.
  3. spine = walk prev_hash back from the BEST tip:
       best tip = max(block_no); ties broken, in order, by
         (a) fork_branch winner, if the fork is resolved;
         (b) max(sensors_seen)   — the most-diffused tip ≈ canonical;
         (c) min(first_seen_ns)  — earliest sighting.
  4. lanes: spine = lane 0 (centre). Each off-spine subtree gets lane ±1, ±2…
       (above = first competitor at a height, below = second), assigned where it diverges.
  5. x = (block_no − minBlockNo) · spacing   → newest on the RIGHT, tip pinned to the right edge.
     y = laneY(lane).
```

`diff(prev, next)` (the reorg detector, also pure) returns `{ added[], demoted[], promoted[],
settled[] }` by comparing `spine(prev)` to `spine(next)`:
- **added** — blocks new to the window (→ `block` deltas / animations).
- **demoted** — were on the old spine, not on the new (→ centre→strand).
- **promoted** — on the new spine, were a strand before (→ strand→centre).
- **settled** — now deeper than *K* (→ lock/fade).

This pure pair is where the **+/− and regression tests** live (TDD before any pixels): depth-1 tip
flip, depth-*k* reorg, flip-back, a dangling parent (prev off the window), a same-slot "slot battle",
and a single sparse-vantage rollback that must **not** resolve a zero-lead fork.

---

## 5. Rendering — SVG, newest-on-the-right, windowed

**SVG**, not canvas: ~90–150 visible nodes, and it matches the SPA's CSS-transition idiom (the
propagation waterfall already animates `width`). Each block = a small `<rect>`/`<circle>` at
`(x, laneY)`; each edge = a line to its parent (horizontal on-spine; a short curve from centre up/down
to a strand). Pool ticker as a tiny label; hover surfaces `slot_no`, `block_no`, `sensors_seen`, and a
click opens `/v1/blocks/<hash>` (tx-ids). Window to the last ~60–120 blocks; the tip is pinned to the
right edge and older blocks scroll off the left.

`x` uses **`block_no`** (dense) not `slot_no` (sparse — Cardano has empty slots), so the spine stays
compact; same-slot competitors are badged as a "slot battle." A `prev_hash` that points off the left
edge (or to an unseen block) renders the spine **entering from the left** — never drop the block.

---

## 6. Animations — driven by the ADR-0026 deltas

> **Live reality (2026-06-24).** Server-push did not survive Cloudflare DO eviction (ADR-0026 status
> note), so the **deployed** model is **client reconnect-refresh, not server `update` pushes**: the
> client reconnects on a **~10 s timer** and **diff-animates each fresh `init`** (chain + panels
> re-fetched server-side per connect, stale-windowed `REFRESH_WINDOW_MS ≈ 8 s` so concurrent viewers
> share one fetch per network). The §6 transitions below still apply — they are now driven by `diff(prev
> init, next init)` on the client, not by `block`/`reorg` deltas off the wire. Panels are
> **per-network** (scoped to the connected DO's network; diffusion windowed to the last hour), never
> global/all-network. (True server-push via WebSocket + Hibernation stays the open path.)

The renderer holds the last `ChainModel` and reacts to stream events (`requestAnimationFrame` / CSS
transforms). Each SSE delta maps to one transition:

**(a) `block` → tip extends** (the common case). `prevHash == currentTip`: the spine `<g>` translates
**left by one `spacing`** over ~0.6 s, then the new node fades in at the right. The growing `*──*──*`.

**(b) `block` → fork strand appears.** `prevHash` is an *older* known block: the new node enters in
lane ±1 above/below, drawing a connector to the shared parent. The tip now has two strands → mark
**undecided** (dim) until one extends.

**(c) `reorg` → the track switch** (the marquee; ADR-0026 already computed `demoted`/`promoted`). For
the depth-1 case the user called out — old tip `T` becomes a fork because competitor `T′` extended to
`T″`:

```
old:  …─P─T                       (T on the centre spine)
            ╲T′                   (T′ a strand below)
new:  …─P─T′─T″   ← spine          (T′,T″ promoted to centre)
          ╲T      ← orphan strand  (T demoted, recolours to orphan)
```

Transition (~0.8 s, eased): (1) **demote** every `demoted` block — translate `y: centre → strand`,
`fill: accent → orphan`; (2) **promote** every `promoted` block — translate `y: strand → centre`,
`fill → accent`; (3) reflow connectors (parents re-point); (4) slide the new tip in per (a).
Generalises to depth-*k* (the `demoted`/`promoted` sets carry it); a flip-*back* is the same
transition in reverse — the honest behaviour under a heuristic that can change its mind.

**(d) `settle` → lock.** A block deeper than *K* fades orphans and freezes the spine segment.
**(e) `meta` → update in place** (ticker arrived, more sensors saw it).

---

## 7. Honesty caveats (never present an inference as a fact)

- **Multi-vantage union, not one node's view.** The spine is built from the union DAG across sensors;
  `first_seen_ns` is the earliest sighting (the diffusion front). A sensor may miss the block that
  extends a "loser," so the tip is provisional — show `sensors_seen` as confidence; **never render an
  unsettled tip as final.** This is the schema's own rule (`fork_branch` role = "winner so far, at the
  observed depth," never a consensus verdict).
- **Settlement = lock.** Past depth *K* (the network security param; read from `fork_events.value`
  where `value_name='settle_depth'`), freeze and fade. Before *K*, tips are dim/undecided.
- **Per-network.** Separate DAGs / separate partitions / **separate DO** (ADR-0026) — one stream and
  one spine per network; a network selector switches the `EventSource`. Never mix networks in one tree.
- **The hub is the authority.** Because the `ChainModel` runs in the DO, a transient fork that appears
  and resolves between two ClickHouse polls is *still* broadcast as `block`+`reorg` deltas (the DO sees
  it; a 6 s browser poll would have aliased it away — ADR-0026 §Context).

---

## 8. Build plan (incremental, TDD)

1. **`/v1/chain` endpoint** + the §3 SQL. *Gate:* returns the windowed block set; +/− for an empty
   network and a synthetic fork fixture.
2. **Pure `ChainModel` (`build` + `diff`)** — TDD in isolation; **this is where reorg correctness
   lives**, so +/− and a regression per fork shape (§4) **before** any rendering. Shared TS, importable
   by both the DO (ADR-0026) and the client.
3. **`ChainHubDO` wiring** (ADR-0026 steps 1–2) — run `ChainModel` server-side; emit `init` + the
   deltas.
4. **Static SVG renderer** — render an `init` snapshot, no animation.
5. **Animator** — map the deltas (§6) to enter/shift/reorg/settle transitions.
6. **Add the panel** to `index.html` as a `wide` section above the existing fork-tree (which it
   subsumes visually); keep the fork-tree table as the detail view.

Steps 1–2 are buildable and testable with zero CF/streaming dependency; 3 hooks the transport; 4–6 are
the pixels.

---

## 9. Grounding (files read)

`cloud/sentry-api-cf/{public/index.html, src/worker.ts, wrangler.toml}` (the live observatory: polling
SPA, 13 REST endpoints, the `/v1/blocks` + `/v1/forks` + `/v1/fork-tree` handlers);
`config/sentry-clickhouse/schema.sql` (`block_header_seen` with `prev_hash`, `block_header_attributed`,
`fork_events`, `fork_branch`); `cloud/coordinator-cf/src/bloom-do.ts` (the per-network DO precedent);
[ADR-0026](../decisions/0026-observatory-streaming-transport.md) (the transport this view consumes);
the forktracker design in [bean-sentry-enrichment-design.md](bean-sentry-enrichment-design.md) §C
(`BlockDag.resolveForks`, the winner heuristic + settle-depth *K* this view mirrors).
