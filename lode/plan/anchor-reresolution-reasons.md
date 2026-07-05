---
type: Plan
title: "Anchor re-resolution + UNFETCHABLE reasons — implementation & operations plan"
---

<!--
Apache-2.0; Moritz Angermann <moritz@zw3rk.com>, zw3rk pte. ltd.
Concrete, ordered, source-grounded steps to realise ADR-0036: retroactively re-resolve the ~748
shortener anchors the #71 fix now handles, and record WHY an anchor is UNFETCHABLE. Read-only
investigation produced this plan; it changes no code/schema/prod.
-->

# Anchor re-resolution + UNFETCHABLE reasons — plan

**Decision:** [ADR-0036](../decisions/0036-anchor-reresolution-and-unfetchable-reasons.md).
**Problem (RCA #67):** of mainnet pools with no ticker — **748** URL-shortener anchors, **878**
dead/non-200, **45** hash MISMATCH, **109** no anchor record. The #71 resolver fix
(`AnchorResolver` follows 3xx with per-hop SSRF re-check, `349f551b5`) closes the 748 going forward,
but the gain is unrealised because `AnchorArchiveJob` never re-fetches a seen anchor and a plain
restart is backend-conditional (ADR-0036 §1-§2).

**Two deliverables:** (A) reason-recording (code + additive schema); (B) a bounded, non-destructive
`AnchorRetryJob` that re-resolves the CH-recorded UNFETCHABLE/MISMATCH set. **(A) ships before (B) runs**
(ADR-0036 Decision 4).

Rule 0/4/8/9 apply: failing tests first, positive + negative, a regression per bug.

---

## Phase 0 — Prerequisites / confirmations (no code)

- [ ] **Confirm the live UNFETCHABLE/MISMATCH counts per network** (baseline for verification):
  ```sql
  SELECT network, argMax(hash_verified, updated_at) AS v, count()
  FROM sentry.metadata_anchor WHERE anchor_kind='pool'
  GROUP BY network, subject_id  -- collapse the RMT, then bucket
  ```
  (or `… FINAL` + `GROUP BY hash_verified`). Record the mainnet UNFETCHABLE count ≈ 748+878+45.
- [ ] **Confirm the deployed bean-index backend + seed state** on each instance from the startup log
  line `projections … seeded|empty/degraded` (BeanIndexMain L320). This tells us whether the initial
  reconcile currently re-fetches anything — and is exactly why the retry job reads from CH, not the
  projection (ADR-0036 §2).
- [ ] **Confirm the anchor write-user's grants** on the box (infra repo, `colmena root=infra/`): the
  retry job needs `SELECT ON sentry.metadata_anchor` for that same VLAN user (ADR-0036 Access).

---

## Phase A — Reason recording (code + schema; ship first)

### A1. Schema migration (additive, safe-while-live) — `config/sentry-clickhouse/schema.sql`
- [ ] Add to the `sentry.metadata_anchor` block (after L116), mirroring the `dex_pool_state` ALTER
  pattern (schema.sql L396-399):
  ```sql
  ALTER TABLE sentry.metadata_anchor ADD COLUMN IF NOT EXISTS reason      LowCardinality(String) DEFAULT '' AFTER hash_verified;
  ALTER TABLE sentry.metadata_anchor ADD COLUMN IF NOT EXISTS http_status UInt16 DEFAULT 0 AFTER reason;
  ALTER TABLE sentry.metadata_anchor ADD COLUMN IF NOT EXISTS final_url   String DEFAULT '' AFTER http_status;
  ```
  Also add the three columns to the inline `CREATE TABLE` (so a fresh box is born with them). Old rows
  default to `''`/`0`/`''`; no reader breaks (columns are selected by name).
- [ ] Apply on Box A via `clickhouse-client` (idempotent — `IF NOT EXISTS`). This can go **before** the
  code deploy: writers that don't yet populate the columns simply leave the defaults.

### A2. `AnchorResolver` — carry the reason (`AnchorResolver.java`)
- [ ] Add `public enum FailReason { NONE, BAD_SCHEME, BAD_URL, DNS_FAILURE, SSRF_BLOCKED, TIMEOUT,
  IO_ERROR, TOO_MANY_REDIRECTS, REDIRECT_NO_LOCATION, BAD_REDIRECT_LOCATION, HTTP_ERROR, OVERSIZE,
  HASH_MISMATCH }`.
- [ ] Extend `Result` to `record Result(Verdict verdict, byte[] bytes, FailReason reason, int
  httpStatus, String finalUrl)` (keep the `byte[]` defensive clone; add a 2-arg convenience factory for
  existing callers/tests, or update them). Map each return site 1:1 to the table in ADR-0036 Decision 3:
  - L146-147 unparseable URI → `BAD_URL`; L207-209 → `BAD_SCHEME`; L211 null host → `BAD_URL`.
  - L217/L220 DNS → `DNS_FAILURE`; L224 → `SSRF_BLOCKED`.
  - `send` empty: distinguish `TimeoutException`→`TIMEOUT` (L238) from `ExecutionException`/interrupt
    →`IO_ERROR` (L241-247) — thread the cause back (e.g. an `Optional<FailReason>` or a small result
    from `send`).
  - L167-168 → `TOO_MANY_REDIRECTS`; L171-172 → `REDIRECT_NO_LOCATION`; L176-177 →
    `BAD_REDIRECT_LOCATION`.
  - L182-183 non-200 → `HTTP_ERROR`, **carry `status`**; L186-187 → `OVERSIZE`.
  - L189-190 OK → `NONE`, `httpStatus=200`; L191 → `HASH_MISMATCH`.
  - Track `finalUrl` = the last `uri` reached (set it on every hop; report it on OK and on HTTP_ERROR).
- [ ] Tests (rules 4/8): extend `AnchorResolverTest` with one assertion per `FailReason` (positive: OK
  carries `NONE`+200+final_url; negatives: 404→`HTTP_ERROR`+404, oversize→`OVERSIZE`, bad scheme
  →`BAD_SCHEME`, SSRF bounce→`SSRF_BLOCKED`, loop→`TOO_MANY_REDIRECTS`, 3xx-no-Location
  →`REDIRECT_NO_LOCATION`, DNS→`DNS_FAILURE`). Reuse the `HttpServer` harness in
  `Regression_71_pool_dim_anchor_redirects` (L51-70).

### A3. `MetadataArchive` — persist the reason (`MetadataArchive.java`)
- [ ] Add `reason`/`httpStatus`/`finalUrl` to `ArchiveRow` (after `hashVerified`); render them in
  `toJson` (L72-90) with the string/number helpers already there.
- [ ] In `archive` (L136-165), thread `res.reason()`/`res.httpStatus()`/`res.finalUrl()` into `row(...)`.
  Keep `hash_verified` exactly as today (OK/MISMATCH; BLOCKED+UNFETCHABLE→`UNFETCHABLE`) — `reason` is
  the finer axis (so a `SSRF_BLOCKED` row still reads `hash_verified='UNFETCHABLE'` but is now
  distinguishable).
- [ ] `ClickHouseAnchorSink`/`JsonlAnchorSink` need **no change** (they serialize `ArchiveRow.toJson()`).
- [ ] Tests: extend `MetadataArchiveTest`/`ClickHouseAnchorSinkTest` to assert the new JSON keys.

### A4. Deploy (bean-index, all three instances)
- [ ] Build green + `nix develop -c make verify-rules`.
- [ ] Deploy **sequentially** (#76), tolerating the ~2-3 min per-unit stake-rebuild downtime (#77). Tag
  each deploy (`deploy/<surface>/<UTC>` per the deploy-tags discipline).
- [ ] After the deploy, new/live-followed anchors carry `reason`. **Do not run Phase B before this
  lands** — else the retry rewrites the dead rows with `reason=''`.

---

## Phase B — `AnchorRetryJob`: non-destructive, bounded re-resolution

### B1. New `AnchorRetryJob` (`bean-index/.../anchor/AnchorRetryJob.java`)
- [ ] **Read the failure set from ClickHouse** (not the projection — ADR-0036 §2). A small CH read helper
  (HTTP `SELECT … FORMAT JSONEachRow`, mirroring `ClickHouseAnchorSink`'s HTTP client) issuing:
  ```sql
  SELECT network, anchor_kind, subject_id, anchor_url, anchor_hash, min(first_seen_onchain) AS first_seen
  FROM sentry.metadata_anchor
  WHERE hash_verified IN ('UNFETCHABLE','MISMATCH') AND anchor_url != ''
  GROUP BY network, anchor_kind, subject_id, anchor_url, anchor_hash
  ```
  (the RMT may hold both an old UNFETCHABLE and — after a prior partial pass — an OK for a key; filter to
  the *latest* verdict via `argMax(hash_verified, updated_at)` in a subquery so a resolved anchor is not
  re-hit).
- [ ] Reconstruct `MetadataArchive.AnchorRecord`s (hash hex → bytes) and re-archive each through the
  **existing** `MetadataArchive` + the configured sink, **bypassing** any seen-cache (this job does not
  share `AnchorArchiveJob.rows`).
- [ ] **Preserve `first_seen_onchain`** (ADR-0036 caveat): pass the `first_seen` read from CH into the
  emitted row instead of `now`. This needs a small `MetadataArchive.archive` overload that accepts an
  explicit `firstSeenOnchain` (today it always uses `now`, L186); default overload keeps current behaviour.
- [ ] **Rate-limit**: bounded concurrency (e.g. a small semaphore, ~4-8) + per-host jitter, so ~1600
  fetches spread out and no operator is hammered. Log a summary (`retried=N ok=… still_unfetchable=…
  mismatch=… by-reason=…`).

### B2. Wiring — one-shot + periodic
- [ ] **One-shot trigger** (the immediate recovery): a bean-index admin flag, e.g.
  `--anchor-refetch-unfetchable[=once]`, that runs `AnchorRetryJob` a single pass on startup (reusing the
  `--anchor-archive-clickhouse` sink + a CH read endpoint/creds), then continues normal operation. Wire
  it in `BeanIndexMain` next to `openAnchorArchive` (L2520) / `startInitialAnchorReconcile` (L2467).
- [ ] **Periodic UNFETCHABLE-retry** (steady-state; the #71 "Fix #4"): a low-cadence timer (e.g.
  `--anchor-retry-interval-sec`, default daily; `0` disables) firing the same job over the shrinking
  UNFETCHABLE set. Model it on the existing `--anchor-reconcile-interval-sec` timer (BeanIndexMain
  L2533-2550).
- [ ] Tests (rules 4/8/9): unit-test `AnchorRetryJob` against a stub CH read + a stub sink + a stub
  fetcher — assert it (i) selects only the failed+has-url set, (ii) re-emits with the preserved
  `first_seen`, (iii) skips already-OK keys, (iv) rate-limits. Add
  `Regression_<issue>_anchor_refetch_shortener` proving an UNFETCHABLE shortener row → OK after a pass
  (end-to-end over the HttpServer harness).

### B3. Run the one-shot pass (operations)
- [ ] After Phase A is deployed on all three, run the one-shot pass on **mainnet first** (largest gap),
  then preprod/preview. Watch the summary log; confirm ~748 flip to OK and ~878 acquire a non-empty
  `reason`/`http_status`.
- [ ] Verify in CH:
  ```sql
  SELECT argMax(hash_verified, updated_at) AS v, argMax(reason, updated_at) AS r, count()
  FROM sentry.metadata_anchor WHERE network='mainnet' AND anchor_kind='pool'
  GROUP BY subject_id  -- then aggregate v,r
  ```
  Expect the OK count up by ≈748 and the residual UNFETCHABLE now carrying reasons (HTTP_ERROR/404,
  DNS_FAILURE, SSRF_BLOCKED, …).

---

## Phase C — Propagate to pool_dim + verify coverage

### C1. Resolve the pool-dim.mjs access (ADR-0036 Access; owner decision)
- [ ] **Recommended:** provision an agenix secret on Box A holding the `sentry_ro` plaintext
  (`sentry-ro-password.age`); run on the box with `CH_URL=http://127.0.0.1:8123
  ROPASS=$(cat /run/agenix/sentry-ro-password) node config/sentry-clickhouse/pool-dim.mjs > pool_dim.jsonl`.
  (sentry_ro is loopback-only, so localhost works without the caddy/CF path.)
- [ ] **Alternative (no new infra):** owner supplies `ROPASS` inline for this occasional op (the plaintext
  is the CF Worker's `CLICKHOUSE_RO_PASSWORD`). Flag which path is chosen.

### C2. Re-run pool-dim.mjs → INSERT → verify
- [ ] `node config/sentry-clickhouse/pool-dim.mjs` — stderr should show `onchain=<up> koios=0` and a
  dropped `unresolved` count.
- [ ] `clickhouse-client --query "INSERT INTO sentry.pool_dim FORMAT JSONEachRow" < pool_dim.jsonl` (on
  the box; ReplacingMergeTree dedups on `updated_at`).
- [ ] **Verify /v1/pools coverage** — the top-5 mainnet producers now show tickers; recompute the
  "% of recent producers with a ticker" and confirm it climbs from ~66% toward full coverage. The
  residual gap should equal (878 genuinely-dead + 45 mismatch + 109 no-anchor), now each explained by a
  `reason`.

---

## Phase D — Follow-ups

- [ ] **Observatory surface for `reason`:** expose the per-reason breakdown of non-OK anchors (a triage
  panel: HTTP_ERROR/404 vs DNS_FAILURE vs SSRF_BLOCKED vs HASH_MISMATCH) so the dead-end becomes an
  actionable list. Uses the new columns; no schema change.
- [ ] **RocksDB projection-persistence gap** (`configurable-backend-rocksdb-projection-persistence.md`):
  orthogonal, but closing it makes the initial reconcile a reliable secondary re-resolution path.
- [ ] **`first_seen_onchain` honesty:** once B1 preserves it, consider a one-time backfill of any rows a
  prior naive re-emit already regressed (best-effort; not load-bearing today).

---

## Ordering summary (why)

1. **A1 schema** (additive, safe-while-live) — can precede code; back-compat.
2. **A2-A3 code + tests** — reason plumbing.
3. **A4 deploy** (sequential, tagged) — new writes carry reasons.
4. **B1-B2 retry job + tests**, then **B3 one-shot pass** — *after* A4, so the ~878 dead rows are
   rewritten *with* reasons; ~748 shorteners flip OK; non-destructive (no DELETE — ReplacingMergeTree
   supersede, ADR-0036 §4).
5. **C access + pool-dim.mjs re-run + /v1/pools verify.**
6. **D follow-ups** (periodic retry is already wired in B2; observatory panel; backend gap).

## What needs the owner

- **Access (Phase C1):** agenix `sentry-ro-password.age` on Box A vs manual `ROPASS` paste.
- **Grant (Phase 0):** `SELECT ON sentry.metadata_anchor` for the bean-index anchor VLAN user (infra repo).
- **Deploy windows (A4, B3):** three sequential bean-index restarts with #77 downtime; tag each.
- **Retry cadence (B2):** default daily acceptable? (bounded, rate-limited.)
