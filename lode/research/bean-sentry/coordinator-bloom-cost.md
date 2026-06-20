---
type: Research
title: "Coordinator known-bodies bloom — rebuild cost & scaling (Cloudflare)"
---

# Coordinator known-bodies bloom — rebuild cost & scaling

_Analysis, 2026-06-20._

> **Implemented (2026-06-20): Approach C (Durable Object).** The per-minute full-bucket cron rebuild
> (Approach A) has been **removed** in favour of a per-network `BloomDO` that updates the bloom `O(1)`
> on each body PUT — flat cost, no scaling cliff. Code: `cloud/coordinator-cf/src/bloom-do.ts` +
> `bloom-state.ts`; live proof: `make coordinator-cf-smoke`. The analysis below is retained as the
> rationale (and documents A/B as the alternatives weighed).

How much does it cost to keep the coordinator's "known bodies" Bloom filter current, and how does
that scale? The original MVP rebuild was cheap at trial scale but **did not scale to mainnet** — it
got expensive *and broke*. This documents the three designs and their costs and records why we chose
the Durable Object.

Source: `cloud/coordinator-cf/src/worker.ts` (`rebuildBlooms`), `cloud/coordinator-cf/wrangler.toml`
(cron, `BLOOM_M`/`BLOOM_K`). Plan: [bean-sentry-coordinator.md](../../plan/bean-sentry-coordinator.md)
§4 (Cloudflare), §7 (bloom window & FPR).

## Background

The `GLOBAL_DEDUP` capture policy fetches+stores each unique body **once fleet-wide** (a tx-id *is*
the Blake2b hash of the body, so an id cryptographically pins its body). The coordinator serves a
per-network Bloom filter of "bodies already in R2" as a **pre-filter**: bloom **hit ⇒ skip** the
body fetch; bloom **miss ⇒ claim** (authoritative — `R2.head` / store). Ids are *always* emitted for
diffusion intelligence; the bloom only gates the expensive egress (the R2 PUT).

Two cost halves, very different:

- **Serving the bloom** (`GET /v1/known.bloom`): **~free.** Cloudflare doesn't charge egress out of
  Workers, the response is ETag'd → **edge-cached** (most fetches don't even invoke the Worker), and
  it's a small KV read. Fleet size barely matters.
- **Rebuilding the bloom**: the entire cost. Analyzed below.

Cloudflare pricing used (Workers Paid, $5/mo base): R2 LIST/PUT = Class-A ≈ **$4.50/M** (a `list`
call covers ≤1000 keys); R2 HEAD ≈ $0.36/M; DO **$0.15/M requests** (1M included) + **$12.50/M
GB-seconds** duration (400k included); KV writes $5/M; Queues $0.40/M. R2/Worker **egress is free**.

## Approach A — Cron full-bucket rebuild (current MVP)

`crons = ["* * * * *"]` (every minute) → `rebuildBlooms` **lists the entire `raw/` prefix** in R2
(paginated 1000/call), hashes each key's id into the per-network bloom, writes each bloom to KV.

**Cost = `O(N)` R2 LISTs per minute**, where N = total objects in the bucket (and N grows with every
captured body — bodies never leave R2).

| scale | objects N | LIST/min | LIST/month | cost/mo | notes |
|---|---|---|---|---|---|
| trial (Preview) | ~1k | 1 | ~43k | **~$0.002** | trivial |
| moderate | ~100k | 100 | ~4.3M | ~$19 | fine |
| mainnet, 1 mo in | ~1M (growing) | 1000 | ~43M | **~$194** | ⚠️ |
| mainnet, later | ~5M | 5000 | ~216M | ~$970 | 💥 |

**Three failure modes at scale, all from "list the whole bucket every minute":**

1. **Cost** grows linearly and **unbounded** with N.
2. **Worker limits** — ~N/1000 *sequential* R2 list calls per minute eventually exceeds the cron
   Worker's CPU/wall-time → the rebuild **times out** → the bloom silently stops updating.
3. **FPR saturation** — the bloom is a **fixed** size (`BLOOM_M = 1 Mi bits ≈ 128 KB`, `k = 7`, sized
   for ~100k ids @ ~1% FPR). Pour millions of ids in → it saturates → ~100% false positives →
   sentries skip genuinely-**new** bodies = **silent capture loss**.

**Good for:** trial / small buckets (Preview, ≤ tens of thousands of objects) — pennies/month,
instant. **This was the initial MVP; superseded by Approach C (2026-06-20), cron removed.**

**Cheap immediate mitigation:** drop the cron to `*/5 * * * *` (every 5 min) → cuts LIST cost 5×
with negligible downside (a 5-min-stale bloom is fine — see [§invariant](#why-staleness-is-safe)).
Doesn't fix the timeout or FPR ceilings, only delays them.

## Approach B — Rolling-window list

The bloom only needs **recent** ids: a tx announced now was PUT to R2 seconds/minutes ago; week-old
txs aren't re-announced. **Time-bucket the keys** — `raw/<net>/<kind>/<hourbucket>/<idhex>` — and
list only the last few buckets (e.g. 6–24 h). The LIST cost becomes `O(window)`, **constant** rather
than `O(N)`, and the bloom cardinality is bounded → **stable FPR**.

- Cost: ∝ the window, not the bucket. A 6 h mainnet window ≈ ~250k objects → ~250 LIST/min →
  ~$48/mo, flat regardless of total bucket size.
- Effort: **low** — a key-scheme change + list only the recent prefixes. No new CF primitive.
- Fixes all three failure modes (for the chosen window).

## Approach C — Durable Object incremental bloom (cheapest, flat)

Because the coordinator **proxies the PUT** (the Worker writes the body to R2), the Worker can update
a per-network **bloom Durable Object** in the *same* request — add the id, `O(1)`. **No R2 event
notifications and no Queue are needed** (those are only required if bodies went to R2 directly via
presigned URLs). The DO holds the live bloom in memory, persists it to DO storage for
eviction-recovery, and **mirrors it to KV** (debounced) so the `GET` read path stays edge-cached/free.

Cost components:

| component | rate (after included) | mainnet ~1M bodies/mo |
|---|---|---|
| DO requests | $0.15/M (**1M included**) | ~1 per body-PUT ≈ 1M/mo → **≈ within included** → ~$0–0.15 |
| DO duration | $12.50/M GB‑s (**400k included**) | one warm 128 MB DO 24/7 = 0.125 GB × 2.59 M s ≈ **324k GB‑s ≈ under included** → ~$0 (ceiling ~$4) |
| DO storage | ~$0.20/GB‑mo | 128 KB bloom → **negligible** |
| KV mirror | $5/M writes | debounced ~30 s → ~90k/mo → **~$0.40** |

- One DO **per network**; low-traffic networks (preview/preprod/leios) **hibernate** between requests
  (no duration billed) → near-zero. Even a pessimistic 2-networks-warm-24/7 ≈ ~$3/mo. Whole solution
  **< ~$10/mo at full mainnet scale**.
- **Key property: FLAT** — `O(1)` per body, independent of bucket size. Fixes all three failure modes
  indefinitely.
- **Caveat:** DO *duration* billing is the fuzzy variable — it bills wall-clock while active and
  hibernates after ~10 s idle, so the figure depends on traffic warmth. But the ceiling is low: a
  single 128 MB DO billed 24/7 at the overage rate is only ~$4/mo, and the first 400k GB-s are free —
  it can't run away the way A's per-minute full-bucket LIST does.
- **Cost: engineering**, not money — a Durable Object + the PUT→DO wiring + eviction/persistence
  handling. **Implemented** in `cloud/coordinator-cf` (`src/bloom-do.ts` = the DO/CF glue,
  `src/bloom-state.ts` = the node-tested pure core): `blockConcurrencyWhile` reloads the bloom from DO
  storage on cold start (survives eviction, no R2 re-list), a debounced alarm (`BLOOM_FLUSH_MS`,
  default 15 s) persists + mirrors to KV, and the Worker's PUT handler does
  `ctx.waitUntil(notifyBloom → DO.add)`. The bloom bytes stay byte-identical to bean's `BloomFilter`.

## Comparison

| | A — full-bucket cron | B — rolling window | C — Durable Object |
|---|---|---|---|
| cost shape | `O(N)` LIST **/min**, N grows | `O(window)` LIST/min, constant | `O(1)` per body, **flat** |
| mainnet, 1 mo | ~$194/mo | ~$48/mo | ~$0–5/mo |
| mainnet, later | ~$970/mo **& climbing** | ~$48/mo | **~$0–5/mo** |
| breaks at scale? | yes (timeout + FPR) | no (bounded window) | **no** |
| effort | shipped | low (key scheme) | high (DO + wiring) |

## Why staleness is safe

Design invariant: the bloom is a **pre-filter, never the source of truth.** A bloom **miss** triggers
a **claim**, which is authoritative (`R2.head` / DO / store). So a stale or even lossy bloom only ever
costs **extra claims** (a cheap R2 HEAD / DO request) — **never** a lost body or a double-upload.
That is exactly what lets us trade bloom freshness against rebuild cost freely (e.g. a 5-min cron, or
a windowed/incremental bloom that lags slightly).

## Decision

**Chose C (Durable Object)** — it is flat and cheap (~$0–5/mo regardless of bucket size) and removes
A's three scaling cliffs (cost, Worker timeout, FPR saturation) outright, rather than merely deferring
them. The bloom-as-pre-filter invariant kept the migration low-risk: the DO can lag or even drop an id
and correctness still holds (the claim RPC catches it). **B** (rolling-window list) remains the
fallback if we ever want to drop the DO dependency — same `O(window)` bound, no new CF primitive.
