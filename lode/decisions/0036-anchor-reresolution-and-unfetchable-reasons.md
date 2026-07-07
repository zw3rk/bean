---
type: ADR
title: "ADR-0036: Re-resolve UNFETCHABLE anchors non-destructively + record why an anchor is unfetchable"
---

# ADR-0036: Anchor re-resolution and UNFETCHABLE reasons — decision

- **Status:** **Accepted — implemented** (implemented 2026-07-07). The 2026-07-06 entry was the
  read-only decision; the implementation has since landed on master: the `AnchorResolver` `FailReason`
  set + non-destructive re-resolution (`AnchorRetryJob`/`AnchorRetryMain` + tests) and `ipfs://` gateway
  resolution with a hybrid self-hosted (co-located kubo `127.0.0.1:8080`, fronted by `ipfs.kalxas.net`)
  + public-fallback path (`cdf761be9`; `AnchorResolverIpfsTest`, 16 tests). Remaining is operational:
  a live `AnchorRetryMain` verification artifact + codifying the kubo daemon in ops (task #85).
- **Date:** 2026-07-06.
- **Grounding (read + cited in-source):**
  - `bean-index/.../anchor/AnchorResolver.java` — the fetch/verify state machine and its distinct
    failure points (`resolve` L142-193, `guard` L205-229, `send` L232-248).
  - `bean-index/.../anchor/AnchorArchiveJob.java` — the seen-cache dedup (`run` L79-89, `reconcile`
    L105-117; `rows` is in-memory, L54).
  - `bean-index/.../anchor/MetadataArchive.java` — `AnchorRecord`/`ArchiveRow`, `archive` L136-165,
    `row` L167-189, `toJson` L72-90.
  - `bean-index/.../anchor/ClickHouseAnchorSink.java` — the write path (`INSERT … FORMAT JSONEachRow`).
  - `bean-index/.../anchor/AnchorFeed.java` — `poolAnchors` reads `projection.poolAnchors()` (L41-49);
    `all` unions pool/DRep/gov (L173-180).
  - `bean-index/.../BeanIndexMain.java` — startup wiring: `openAnchorArchive` L2520-2560,
    `startInitialAnchorReconcile` L2602-2621, the per-block `run`/`reconcile` L2476-2508.
  - `bean-index/.../backend/{Rocksdb,Lsm,Snapshot}BackendFactory.java` + `ProjectionSeed.java` —
    the projection seed is **conditional** (see Context §2).
  - `config/sentry-clickhouse/schema.sql` — `sentry.metadata_anchor` L99-116
    (`ReplacingMergeTree(updated_at)` ORDER BY `(network, anchor_kind, subject_id, anchor_hash)`),
    the `block_header_attributed` join L153-166, the `dex_pool_state`/`dex_swap` `ALTER … ADD COLUMN
    IF NOT EXISTS` precedent L396-399/L428-433.
  - `config/sentry-clickhouse/pool-dim.mjs` — the `sentry_ro`/`ROPASS` read path (L21-22), the
    `argMax(ticker, updated_at) … WHERE hash_verified='OK'` collapse (L42-52), all-pools emit (L74-95).
  - RCA (#67, this session): of the mainnet pools with no ticker — **748** are URL-shortener anchors
    (301/302 the old `Redirect.NEVER` resolver never followed), **878** dead/non-200, **45** hash
    MISMATCH, **109** have no anchor record at all.
  - The #71 fix already on master (`349f551b5` "follow anchor redirects with per-hop SSRF re-check")
    and `ded92b971` (emit a `pool_dim` row for every seen pool).
  - Prior art: ADR-0011 (`bean-index`), the enrichment design (`lode/plan/bean-sentry-enrichment-design.md`
    §E), the indexer runbook (`lode/runbooks/bean-sentry-indexer-box.md` §"Retiring … Koios").

## Context

`sentry.metadata_anchor` is bean-index's authoritative, self-contained pool/DRep/gov ticker source
(the Koios dependency is retired). ~34% of recent mainnet producers — including the top 5 — show no
ticker in the observatory because their pool is absent from `sentry.pool_dim`, which is absent
because their anchor row is `hash_verified='UNFETCHABLE'`.

The #71 resolver fix (`AnchorResolver` now follows 3xx up to 5 hops with a per-hop SSRF re-check,
`AnchorResolver.java` L150-193) closes the **748 shortener** class going forward. But two gaps remain,
and this ADR decides how to close them.

### §1 — The deployed fix does not retroactively re-resolve the ~748 shorteners

`AnchorArchiveJob.rows` is an **in-memory** `HashMap` (L54), empty at every process start.

- `run(...)` archives an anchor only when `!rows.containsKey(k)` (L82) — a per-process seen-cache.
- `reconcile(...)` re-emits a *remembered* row without re-fetching, and **fetches only when the anchor
  is not yet in `rows`** (`rows.get(k) == null` → `archive.archive(...)`, L109-113).

So within one process lifetime an already-seen anchor is never re-fetched (by design — not to hammer
operators). Across a restart, `startInitialAnchorReconcile` (BeanIndexMain L2467, L2602-2621) runs
`reconcile(AnchorFeed.all(projection), …)` with an empty `rows`, so it **would** re-fetch — **but only
the anchors present in the projection at startup**, and that set is **not guaranteed**.

### §2 — A plain restart does NOT reliably re-fetch — it is backend-conditional (the real trap)

`AnchorFeed.poolAnchors` sources anchors from `projection.poolAnchors()` (L41-49). The projection is
seeded from `ProjectionSeed`, which is **conditional on the backend**:

- `RocksDbBackendFactory.loadProjectionBundle` returns `ProjectionSeed.EMPTY` on several reopen/validation
  paths (L127, L133, L166, L172) — the known projection-persistence gap
  (`lode/plan/configurable-backend-rocksdb-projection-persistence.md`).
- `SnapshotBackendFactory` passes `ProjectionSeed.EMPTY` (L51).
- Only a validated `LsmBackendFactory` (L173) / RocksDB (L206) bundle yields `complete()==true`.

When the seed is EMPTY, `projection.poolAnchors()` is empty at startup, the initial reconcile has
nothing to re-fetch, and a pre-existing UNFETCHABLE pool (registered long ago) **never** re-appears in
a live-followed block — so `run()` never touches it either. It stays UNFETCHABLE forever. Startup logs
this as `projections … empty/degraded` (BeanIndexMain L320; RocksDbBackendFactory L64).

**Conclusion:** "just restart" is fragile (fires only when the seed is complete), blunt (re-fetches
the *whole* set — thousands of OK operators re-hit), and expensive (per-unit ~2-3 min stake-rebuild
downtime #77, sequential #76). It is the wrong mechanism.

### §3 — An UNFETCHABLE row today is a dead end, not intelligence

`MetadataArchive.archive` collapses every non-OK outcome into two bucket strings — `MISMATCH` and
`UNFETCHABLE` — and `BLOCKED` (SSRF/bad-scheme) is folded into `UNFETCHABLE` (L155-163). The resolver
*knows* far more at the failure site (`AnchorResolver.java`): DNS failure vs SSRF-block vs timeout vs
404 vs 410-gone vs oversize vs redirect-loop. None of it is recorded. We cannot tell the ~878 "dead"
apart (a 404 that may come back vs a permanently-gone host vs a firewall block) without re-deriving it.

### §4 — ReplacingMergeTree already gives us non-destructive supersede

`metadata_anchor` is `ReplacingMergeTree(updated_at)` ORDER BY `(network, anchor_kind, subject_id,
anchor_hash)` (schema.sql L115-116). The `anchor_hash` is the **on-chain** hash — it is invariant across
a re-fetch (`MetadataArchive.archive` hashes `rec.hash()`, L137). So a re-fetch of the same anchor emits
a row with the **identical sort key**; a fresher `updated_at` supersedes the stale UNFETCHABLE row on
merge, and the read path already prefers the latest OK (`argMax(ticker, updated_at) … WHERE
hash_verified='OK'`, pool-dim.mjs L42-52; `pool_dim FINAL` in `panels.ts`). **No DELETE is required.**
A DELETE would also be dangerous: there is no off-box ClickHouse backup
(`memory: sentry-clickhouse-ingest-pipeline`).

## Decision

1. **Re-fetch non-destructively — never DELETE.** Re-resolution writes a fresh row with the same
   `(network, anchor_kind, subject_id, anchor_hash)` sort key and a newer `updated_at`; ReplacingMergeTree
   supersedes the stale UNFETCHABLE/MISMATCH row. No row is ever deleted from `metadata_anchor`.

2. **Re-fetch a bounded, targeted set read from ClickHouse — not the projection, not the whole set.**
   Build an **`AnchorRetryJob`** that (a) SELECTs the current `hash_verified IN ('UNFETCHABLE','MISMATCH')`
   set from `sentry.metadata_anchor` (the source of truth for *what failed*), (b) reconstructs
   `MetadataArchive.AnchorRecord`s from those rows, and (c) re-archives each through the existing
   `MetadataArchive` + sink, **bypassing the in-memory seen-cache**. This is:
   - **Correct regardless of projection seed state** (§2) — it reads the failure set from CH, not the
     (possibly-EMPTY) projection.
   - **Bounded** — ~748 shorteners + ~878 dead + ~45 mismatch ≈ **~1600** fetches (the ~109 no-anchor
     have no URL and are out of scope). Contrast a plain restart: the *full* set (thousands), re-hitting
     every healthy operator.
   - **Operator-friendly** — only the *failed* set is re-hit; rate-limited (small concurrency + jitter).

   Expose it two ways over the same job: a **one-shot** trigger (the immediate coverage recovery for the
   ~748) and a **periodic UNFETCHABLE-retry** timer (steady-state self-heal for anchors that revive; the
   #71 "Fix #4"), bounded and low-cadence (e.g. daily) over a shrinking UNFETCHABLE set.

3. **Record why an anchor is unfetchable.** Add a `FailReason` enum carried on
   `AnchorResolver.Result`, plus the final HTTP status and final (post-redirect) URL where known, and
   persist them as **additive, back-compatible** columns on `metadata_anchor`. This turns the merged
   UNFETCHABLE bucket back into its true sub-causes (crucially: it recovers the BLOCKED sub-cases that
   `MetadataArchive` folds into UNFETCHABLE, and the real 4xx/5xx status on the ~878 dead).

   **`FailReason`** (one enum, mapped 1:1 to the resolver's failure sites):

   | `FailReason` | Resolver site (`AnchorResolver.java`) | `hash_verified` row bucket |
   |---|---|---|
   | `NONE` | OK path (L189-190) | `OK` |
   | `BAD_SCHEME` | non-http(s) scheme, `guard` L207-209 | `UNFETCHABLE` |
   | `BAD_URL` | null host / unparseable URI, L146-147, L211 | `UNFETCHABLE` |
   | `DNS_FAILURE` | `UnknownHost` / 0 addresses, L217, L220 | `UNFETCHABLE` |
   | `SSRF_BLOCKED` | `policy.allows` reject, L224 | `UNFETCHABLE` |
   | `TIMEOUT` | `send` `TimeoutException`, L238 | `UNFETCHABLE` |
   | `IO_ERROR` | `send` `ExecutionException`/interrupt, L241-247 | `UNFETCHABLE` |
   | `TOO_MANY_REDIRECTS` | loop / >5 hops, L167-168 | `UNFETCHABLE` |
   | `REDIRECT_NO_LOCATION` | 3xx without `Location`, L171-172 | `UNFETCHABLE` |
   | `BAD_REDIRECT_LOCATION` | malformed `Location`, L176-177 | `UNFETCHABLE` |
   | `HTTP_ERROR` | non-200 4xx/5xx (carry status), L182-183 | `UNFETCHABLE` |
   | `OVERSIZE` | body > `maxBytes`, L186-187 | `UNFETCHABLE` |
   | `HASH_MISMATCH` | `Blake2b-256(body) != hash`, L191 | `MISMATCH` |

   **Columns** (additive; `ALTER TABLE sentry.metadata_anchor ADD COLUMN IF NOT EXISTS … AFTER
   hash_verified`, mirroring schema.sql L396-399):
   - `reason        LowCardinality(String) DEFAULT ''` — the `FailReason` name (`''` for legacy rows).
   - `http_status   UInt16 DEFAULT 0` — the terminal HTTP status on `HTTP_ERROR` (or 2xx on OK); 0 otherwise.
   - `final_url     String DEFAULT ''` — the last URL reached after redirects (shortener target /
     relocation); `''` when unknown.

   Old rows default to `''`/`0`/`''`; existing writers/readers are unaffected (the observatory join
   selects named columns). The `hash_verified` domain stays `OK|MISMATCH|UNFETCHABLE` — `reason` is the
   finer axis beneath it.

4. **Sequence: reason-recording first, re-fetch second.** The additive schema migration + the resolver
   plumbing deploy **before** the retry pass runs, so the pass records reasons on the ~878 that stay
   dead. Running the pass first would rewrite those rows with no reason and forfeit the intelligence.

## Access decision (pool-dim.mjs read path + the retry job's CH read)

Two distinct paths — do not conflate:

- **Write path (unchanged, already working):** bean-index INSERTs `metadata_anchor` over the **private
  VLAN** (`--anchor-archive-clickhouse=http://box-a…:8123`, `10.0.40.1`;
  `lode/plan/kalxas-infra-hardening-blueprint.md` §A1). The `AnchorRetryJob`'s re-emit reuses this exact
  sink — **no new write credential**.
- **The retry job's CH *read*** (the SELECT of the UNFETCHABLE set): bean-index today only *writes*
  `metadata_anchor`. It needs SELECT on `sentry.metadata_anchor` reachable **over the VLAN**. `sentry_ro`
  is **loopback-only** (127.0.0.1/::1), so it is not reachable from idx/Box B over the VLAN. **Decision:**
  grant the existing bean-index anchor write-user `SELECT ON sentry.metadata_anchor` (least-privilege,
  same user, same VLAN path) — an infra/grant change to confirm on the box.
- **pool-dim.mjs read path (`sentry_ro`/`ROPASS`):** `ROPASS` is **not** in agenix as plaintext
  (`clickhouse-ro.nix` holds only the sha256; the plaintext is the CF Worker's `CLICKHOUSE_RO_PASSWORD`).
  **Decision (recommended):** run `pool-dim.mjs` **on Box A** against localhost as `sentry_ro`
  (`CH_URL=http://127.0.0.1:8123`, which `sentry_ro` accepts), sourcing `ROPASS` from a dedicated
  **agenix secret decrypted on Box A** (e.g. `sentry-ro-password.age`) rather than the transient owner
  paste the runbook shows today. The `INSERT INTO sentry.pool_dim` step already runs on the box via the
  local privileged `clickhouse-client`. **Owner decision:** (i) provision the agenix secret (durable,
  git-tracked, least-priv), or (ii) keep the manual `ROPASS` paste for this occasional op.

## Consequences

- **Immediate:** after the retry pass, the ~748 shortener pools flip UNFETCHABLE→OK, their tickers land
  in `metadata_anchor`, `pool-dim.mjs` propagates them to `pool_dim`, and `/v1/pools` (incl. the top-5
  mainnet producers) shows tickers. The ~878 genuinely-dead + ~45 mismatch stay non-OK but now carry a
  `reason` (+ `http_status`/`final_url`) — a triage surface, not a dead end.
- **Non-destructive & idempotent:** re-runnable safely; ReplacingMergeTree collapses duplicates; no
  DELETE, no backup dependency.
- **Bounded load:** one-time ~1600 fetches of only the failed set; steady-state daily retry over a
  shrinking set. No re-hammering of healthy operators.
- **Caveat — `first_seen_onchain` regresses on re-emit.** `MetadataArchive.row` sets
  `first_seen_onchain = now` on every archive (L186), so a re-fetch overwrites the true first-sight with
  the retry time (ReplacingMergeTree replaces the whole row). It is not consumed by the pool_dim /
  observatory join today, so the impact is cosmetic — but the retry job **should preserve the prior
  row's `first_seen_onchain`** (it already reads the row from CH) to keep the field honest. Tracked in
  the plan.
- **Backend gap remains orthogonal:** this design deliberately does not depend on the projection seed
  (§2); closing the RocksDB projection-persistence gap
  (`lode/plan/configurable-backend-rocksdb-projection-persistence.md`) is still worthwhile but is not a
  prerequisite here.

## Alternatives considered

- **DELETE the UNFETCHABLE rows + restart.** Rejected: destructive with no CH backup; and the re-fetch
  it relies on is backend-conditional (§2) and blunt (re-hits every OK operator). Superseded by the
  targeted, non-destructive retry (Decision 1-2).
- **Rely on the periodic `reconcile` timer.** Rejected: `reconcile` re-emits remembered rows and only
  fetches an anchor absent from the in-memory `rows` (`AnchorArchiveJob` L109-113); it never *re-*fetches
  a seen anchor, and cannot re-fetch what the projection never seeded.
- **Bump `hash_verified` to a richer enum instead of adding `reason`.** Rejected: `hash_verified` is
  consumed as `OK|MISMATCH|UNFETCHABLE` across pool-dim.mjs/panels/views; widening it is a breaking
  change. A separate additive `reason` column is back-compatible and strictly finer.

## Revisit trigger

Revisit if: the RocksDB projection seed is made reliably complete (then the initial reconcile could
subsume the one-shot); or if operators report the retry cadence is too aggressive (tune rate/concurrency);
or if `first_seen_onchain` gains a downstream consumer (then its preservation becomes load-bearing).
