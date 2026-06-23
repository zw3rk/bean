# bean-sentry-coordinator (Cloudflare Worker)

The body-dedup + R2 write broker for the sentry fleet — Cloudflare variant (B1) of
[`lode/plan/bean-sentry-coordinator.md`](../../lode/plan/bean-sentry-coordinator.md). Serverless,
global-edge, co-located with R2, and the **only** component with bucket access. Sentries capture
*all ids* (to the ingest) but fetch + store each unique **body once fleet-wide**, gated by this
coordinator.

## What it serves (the §1 contract — byte-identical to bean's JDK types)

| Route | Purpose |
|---|---|
| `GET /v1/known.bloom?network=&have=` | the rolling known-bodies bloom (`304` if not newer) — a pre-filter |
| `POST /v1/bodies/claim` | per-id `SKIP` (already in R2) / `UPLOAD` (+ a short-lived signed PUT URL) |
| `PUT /v1/bodies/put?key=&exp=&sig=` | store a body in R2, then fold its id into the network's `BloomDO` |

- **R2 `.head()` is the authority** (object exists ⇒ known); the bloom just keeps most announcements
  from ever reaching `claim`.
- **The bloom is incremental** — a per-network **`BloomDO`** Durable Object accumulates each PUT's id
  `O(1)` (no full-bucket rebuild → flat cost), persists to DO storage (survives eviction), and mirrors
  to KV (debounced, `BLOOM_FLUSH_MS`) which the `GET` reads. Rationale + cost model:
  [`coordinator-bloom-cost.md`](../../lode/research/bean-sentry/coordinator-bloom-cost.md).
- **Content-addressed keys** (`raw/<network>/<kind>/<idhex>`) make a racing double-PUT idempotent.
- **No bucket creds on the edge**: the PUT URL is an HMAC capability the Worker mints; sentries hold
  nothing.
- The bloom + claim wire are **byte-for-byte** bean's `BloomFilter` / `ClaimCodec` — see
  `test/wire.test.ts` (cross-checked against JDK-generated fixtures).

## Toolchain — node + wrangler via nix

Both come from the flake; the Worker has **no npm runtime deps** (only relative TS imports +
Cloudflare globals), so deploying needs no `node_modules`. wrangler is pinned from **nixos-25.11**
(4.62.0) — the most recent official channel whose wrangler *builds on darwin* (probed: 26.05/unstable
4.93 fails EBADF; 25.05 4.17 fails on a deps-hash mismatch; 24.11 3.80.1 is cached but old). It
builds from source the first time (~one nix build, then local). From the repo root:

```bash
make coordinator-cf-test     # the wire cross-check (pure node)
make coordinator-cf-dev      # local Worker (miniflare R2 + KV)
make coordinator-cf-deploy   # publish
# …or drop into the shell directly (node + wrangler on PATH):
nix develop .#coordinator-cf
```

(`@cloudflare/workers-types` in `package.json` is optional — only for editor / `tsc` typechecking.)

## Deploy

```bash
nix develop .#coordinator-cf       # from the repo root → node + wrangler on PATH
cd cloud/coordinator-cf
wrangler kv namespace create BLOOM_KV   # paste the id into wrangler.toml
# wrangler.toml: set r2_buckets.bucket_name to your bucket (default "bean-sentry")
wrangler secret put AUTH_TOKEN          # bearer + PUT-capability HMAC key
wrangler deploy                         # provisions coordinator.kalxas.com (DNS + cert) too
```

**Custom domain.** `wrangler.toml` binds the Worker to **`coordinator.kalxas.com`** (the intelligence
platform). This requires **kalxas.com to be a Cloudflare zone in the same account** — add the domain
to Cloudflare (point its nameservers) before the first deploy; wrangler then creates the DNS record +
TLS cert automatically. Until the zone exists, comment out the `routes` line to deploy on the
`*.workers.dev` subdomain.

## Point sentries at it

```properties
profile = global-dedup
coordinator.url = https://coordinator.kalxas.com
coordinator.token = <AUTH_TOKEN>
```

## Test

- `make coordinator-cf-test` — the wire cross-checks + `BloomState` accumulation core (no Cloudflare
  needed): the TS bloom + claim are byte-identical to bean's JDK `BloomFilter`/`ClaimCodec`, and the
  incremental accumulation equals a batch build (11/11).
- `make coordinator-cf-smoke` — **live DO path** in the local workers runtime (wrangler dev): PUT a
  body → the `BloomDO` folds its id → the alarm mirrors to KV → `GET /known.bloom` returns
  `mightContain(id)=true`.
- **Live gate (capture-once / skip-everywhere):** `make coordinator-cf-dev` (local R2 + KV via
  miniflare), point two `make sentry profile=global-dedup` agents at it, and confirm a body is PUT to
  R2 once while the second agent gets `SKIP`. The CF-free equivalent is `make sentry-coordinator`
  (the JDK twin — identical wire).

## Notes / follow-ons

- **Worker-proxy PUT** (bodies transit the Worker) is used because Cardano bodies are small (≤ ~90
  KB). For larger objects, swap to R2 S3 **presigned** PUTs (aws4fetch) so bytes go sentry→R2 direct.
  (The Worker-proxy PUT is also what lets the DO bloom update happen with no R2 event/Queue.)
- The `BloomDO` makes the bloom flat-cost; remaining optional polish (plan §6 C4): **D1 + a claim
  Durable Object** for exact claim semantics (no double-upload under a forced race), and **pack-files**
  batching tiny tx bodies to cut R2 write requests.

## R2 retention (#80)

The `bean-sentry` bucket has a lifecycle rule `raw-body-retention`: objects under `raw/` expire after
**30 days** (bounds storage growth). Safe because the enricher/validator resume from durable offsets
(#79) rather than re-fetching old bodies. Re-apply with:

    wrangler r2 bucket lifecycle add bean-sentry raw-body-retention raw/ --expire-days 30
