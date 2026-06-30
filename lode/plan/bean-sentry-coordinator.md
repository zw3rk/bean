---
type: Plan
title: "bean-sentry-coordinator — global body-dedup + R2 write broker (spec + JDK & Cloudflare plans)"
---

# bean-sentry-coordinator — body-dedup + R2 write broker

The edge fleet captures **every id everywhere** (diffusion intelligence) but should fetch + store
each unique **body exactly once, fleet-wide**. This is lossless: a tx-id *is* the Blake2b hash of
the tx and a block-hash *is* the hash of the block, so an id cryptographically pins its body — there
is exactly one body per id, network-wide, and deduping by id discards nothing (even adversarial
bodies; a body whose hash ≠ its announced id is a *detectable anomaly event*, not "the body").

The **coordinator** is the broker that makes that work: it owns the known-body set, serves a Bloom
**pre-filter**, and brokers R2 writes so **edge nodes never hold R2 credentials**. Bulk body bytes
go **sentry → R2 directly**; only tiny coordination RPCs touch the coordinator. The id/metadata
events keep flowing to the [ingest](bean-sentry-infrastructure.md) unchanged — this only changes the
**body** path (today bodies ride in the IngestBatch; here they leave that path entirely).

```
sentry ── GET  /v1/known.bloom?network= (every ~30–60s) ─▶ coordinator → rolling bloom
sentry ── POST /v1/bodies/claim {network,[{id,kind}]} ──▶ coordinator
              known → {skip}          new → {put_url: presigned R2 PUT, exp ~60s}
sentry ── PUT  body bytes ──────────────────────────────▶ R2 (direct; ingress free)
```

## 1. The contract (backend-agnostic — sentries don't know which backend serves it)

- **Keys** — R2 content-addressed, network-namespaced: `raw/<network>/<kind>/<idhex>`. For tx bodies,
  `idhex` is the Cardano tx id computed from the fetched transaction; for block bodies, it is the
  block hash. The shipped key contract is
  [BodyKeys](../../sentry-event/src/main/java/com/zw3rk/bean/sentry/event/BodyKeys.java) plus the
  Cloudflare mirror in [worker.ts](../../cloud/coordinator-cf/src/worker.ts). Cross-network
  collisions are impossible in practice, but namespacing keeps blooms small and buckets tidy.
  Consistent with the [multi-network event model](bean-sentry-design.md) (`network` tag + magic).
- **`GET /v1/known.bloom?network=<tag>`** -> binary Bloom snapshot + strong `ETag`; `Cache-Control`
  for edge/CDN caching. Header carries `m`,`k`,`window`,`generation`. Rolling **recent window**
  (e.g. last 6–24 h) so it stays small — bodies age out of the bloom but stay in R2.
- **`POST /v1/bodies/claim`** — `{network, items:[{id,kind}]}` (batched) ->
  `{results:[{id, decision:"skip"|"upload", put_url?, expires?}]}`. The sentry knows the id from the
  *announcement* before fetching the body, so it claims by id and the key is by id — no
  fetch-before-claim. `upload` returns a presigned PUT to the exact content-addressed key (short
  TTL) and marks the row `pending`.
- **`POST /v1/bodies/stored`** *(optional)* — `{network, ids:[…]}` confirm → `pending`→`stored`,
  add to the bloom. (Or infer storage from R2 event notifications and drop this RPC.)
- **Semantics** — bloom **hit ⇒ skip** the body fetch (still emit the `id_seen` event for diffusion);
  bloom **miss ⇒ claim** (authoritative). The bloom is a *pre-filter*, never the source of truth, so
  staleness is harmless: even if two sentries race on a brand-new body, the claim RPC serializes them
  (second gets `skip`).
- **Idempotency / races** — content-addressed keys make a double-PUT a no-op (same bytes). A
  `pending` row + TTL avoids most double-uploads; if a claimer dies before storing, the TTL re-offers.
  No body is ever lost.
- **Security** — the coordinator is the **only** component with R2 *write* creds; edges get scoped,
  short-TTL presigned PUTs to one key each. Sentries authenticate to the coordinator (bearer token /
  mTLS), matching the ingest.

## 2. Sentry-side changes (shared by both backends)

- **`KnownSet`** — periodically GET the per-network bloom → a local bloom. Bounded, cheap.
- **`GLOBAL_DEDUP` capture policy** — consulted at the existing seams: `CapturingTxConsumer.hasTx`
  (tx bodies) and the block-fetch `BlockPolicy` (block bodies). Hit → don't request the body; miss →
  enqueue.
- **Claim batcher + R2 sink** — batch misses → `claim` → for `upload`s, fetch the body from the peer
  and `PUT` it to the presigned URL → optional `stored` confirm. `skip`s are dropped.
- Config: `coordinator.url`, `coordinator.token`, `capture.policy=global-dedup`, bloom poll interval.
- Unchanged: id/header events still go to the ingest. (So `light-id` everywhere + `GLOBAL_DEDUP`
  bodies = full coverage at ~1× unique-body egress fleet-wide.)

## 3. Implementation A — JDK module (`bean-sentry-coordinator`)

A sibling of the ingest, on the intelligence box. Same stack as the rest (JDK + nix + Makefile).

- **HTTP**: JDK `HttpServer` (mirrors `IngestServer`), the §1 routes.
- **Index**: **SQLite** (`sqlite-jdbc`, a sanctioned non-crypto dep like node-app's zstd-jni) —
  `body(id, network, kind, r2_key, first_seen_ns, first_sensor, status, stored_at)`, PK `(network,id)`.
  Transactions serialize claims (`INSERT … ON CONFLICT DO NOTHING` → I-won ⇒ mint URL).
- **Bloom**: in-memory, rebuilt from the recent-window SQLite slice on a timer; served with an ETag.
- **R2 presign**: AWS **SigV4** PUT presign against R2's S3 endpoint — HMAC-SHA256 only, so it reuses
  BouncyCastle (no new crypto, rule 10 clean). The R2 S3 key id + secret are an agenix secret.
- **Deploy**: a new role in the `bean-sentry` NixOS module (its own systemd unit), holding the R2
  secret. `make sentry-coordinator` to run.
- **Trade-offs**: ✓ one stack, fully under our control, no CF dependency. ✗ single region (added
  latency for distant sentries), an op to run, a soft SPoF — but it's restorable (SQLite snapshot)
  and an outage only *pauses body capture*; ids keep flowing, and the bloom degrades gracefully.

## 4. Implementation B — Cloudflare (Workers + R2 [+ D1/KV/DO])

The natural fit: serverless, on CF's **global edge near the sentries**, **co-located with R2** (where
the bodies already live), zero-ops, auto-scaling, and no R2 creds on edges.

- **Worker (TS)** serves the §1 routes at the edge. The bulk PUT goes sentry → R2 **direct** (the
  Worker mints a presigned URL via `aws4fetch` + an R2 S3 token) — body bytes never transit the
  Worker. (Small bodies *could* be proxied via the R2 binding `env.BUCKET.put`, simpler but transfers
  even known bodies — prefer presign.)
- **Authoritative known-set**: `env.BUCKET.head(key)` — object exists ⇒ known. R2 *is* the truth, so
  no separate DB is required for correctness.
- **Bloom**: **shipped design** (`cloud/coordinator-cf`) — a per-network **`BloomDO`** Durable Object
  holds the live bloom, updated `O(1)` on each body PUT (`ctx.waitUntil(notifyBloom → DO.add)`),
  persisted to DO storage (survives eviction) and **mirrored to KV** (debounced) → the serving Worker
  returns the KV snapshot, **edge-cached** globally. This replaced an earlier per-minute cron that
  listed the *whole* `raw/` prefix (`O(N)`-per-minute — cheap at trial scale but **breaks at mainnet
  scale**: cost, Worker timeout, fixed-bloom FPR saturation). The DO is flat-cost (~$0–5/mo). Full
  cost model + the A/B/C comparison:
  [research/bean-sentry/coordinator-bloom-cost.md](../research/bean-sentry/coordinator-bloom-cost.md).
- **Variants**:
  - **B1 — minimal (recommended start)**: Worker + `R2.head` authority + bloom in KV + Cron rebuild.
    No D1/DO. Double-upload on a race is rare and harmless (idempotent key).
  - **B2 — exact**: add **D1** (serverless SQLite — *same schema as §3*, so portable) for the index +
    a **Durable Object** to serialize claims (no double-upload) + first-seen rows. Only needed if you
    want exact claim semantics or an in-CF index (diffusion analytics already live in ClickHouse, so
    D1 may be redundant).
- **Cost** (this workload): Workers (bloom pre-filter keeps `claim` volume low; bloom GETs are
  edge-cached) — within the $5 plan's 10M req; R2 (Class-A writes ≈ $4.50/M ≈ \$5/mo at ~1M unique
  tx/mo; HEAD ≈ $0.36/M; **egress free**); D1/KV negligible. Effectively low-tier.
- **Deploy**: `wrangler` (a few hundred lines of TS + a `wrangler.toml`); R2/KV/D1 bindings; the R2
  S3 token as a Worker secret. Lives in `cloud/coordinator-cf/` (outside the JVM build).
- **Trade-offs**: ✓ global, serverless, co-located with R2, near sentries, zero-ops, no edge creds.
  ✗ polyglot (TS), CF-coupled for this one component, the presign-in-Worker detail.

## 5. Recommendation

**Start with CF B1** — it is the right home for a global, R2-adjacent broker, and it removes the
intelligence box as a body-path bottleneck and SPoF. Keep the **JDK module (§3) as the portable
fallback** (CF-free deployments) — both speak the identical §1 contract, so the sentry is backend-
agnostic and you can switch or run both. Add D1/DO (B2) only if exact claim semantics or pack-files
prove necessary.

## 6. Staged build plan with gates

| Stage | Deliverable | Gate | Status |
|---|---|---|---|
| **C0** | Lock the §1 contract (this doc) | sentry + backend agree on the wire | ✅ done |
| **C1** | Sentry: `KnownSet` + `GLOBAL_DEDUP` policy + claim batcher + direct-R2 PUT (vs a stub) | unit: bloom-hit ⇒ no fetch; miss ⇒ claim+PUT; **every id still emitted**; decode-tolerant | ✅ done (sentry-event/protocol/agent; HttpCoordinatorClient vs a stub server) |
| **C2** | **CF Worker (B1)**: bloom serve + claim + signed-PUT, `R2.head` authority, Cron bloom rebuild | live: sentry A captures a body once → sentry B `skip`s it | ✅ built (`cloud/coordinator-cf`); wire **byte-identical to bean** (cross-check `npm test`); live gate = user (R2) |
| **C3** *(opt)* | **JDK coordinator** module (same contract; local body store, R2-sink-swappable) | the C1 sentry client + capture-once test pass against it | ✅ done (`sentry-coordinator`) |
| **C4** *(opt)* | B2 exactness (D1 + DO) and/or **pack-files** for small tx bodies | no double-upload under a forced race; R2 write rate drops | **DO incremental bloom done** (`BloomDO`, flat-cost — replaces the O(N)/min cron; `make coordinator-cf-smoke`); D1 exact-claim + pack-files still deferred (§7) |

## 7. Open questions

- **Pack small bodies?** Per-tx R2 PUTs cost ~$4.50/M writes; batching many tx bodies into one R2
  object (a pack-file the coordinator addresses) trades write-requests for a slightly more complex
  read path. Defer to C4 unless the write rate bites.
- **`stored` confirm vs R2 event notifications** — explicit confirm is simplest; R2 → Queue event
  notifications remove a round-trip but add a CF dependency. Start with confirm.
- **Bloom window & FPR** — size to recent cardinality at ~0.1–1% FPR; a hit on a false positive skips
  a genuinely-new body (tiny, tunable loss). The claim RPC stays authoritative for anything we choose
  to verify.
