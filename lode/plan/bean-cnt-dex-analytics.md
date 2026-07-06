---
type: Plan
title: "bean-cnt-dex-analytics — CNT & DEX analytics from captured chain + mempool"
---

# bean-cnt-dex-analytics — CNT & DEX analytics from captured chain + mempool

**Status:** P0–P2 + harness + ADR + analytics **built & tested** (2026-06-25); P3–P4 productionization
**built + gated** (operator deploys / live-runs). **Tracking:** todos T0.1–T5.x (this doc).

> **Source refresh, 2026-07-05:** current `cloud/sentry-api-cf/src/rest.ts` and
> `worker-pending-order.test.ts` include `WINGRIDERS_V2` in `public_row_dexes`. The accepted operator
> bundle in `lode/reports/cnt-dex-ops/preflight/operator-bundle/` records WingRiders V2
> constant-product public coverage (`public_coverage_ready=true`, route evidence, ClickHouse row
> counts). Older unchecked WingRiders public-coverage bullets in this long-running ledger are
> superseded unless they explicitly refer to stableswap/unproven variants or future reload evidence.

> **Done (verified in `work/cnt-dex-progress`):**
> - **P0** token entity+metadata (CIP-25/26/68), CIP-26 fail-closed cache, token leaderboard.
> - **P1** DexRegistry/DexDef (Minswap v1/v2), pool decoder, rollback-aware `DexPoolTracker`, `DexApi`.
> - **P2** swap reconstruction (`Swaps`), `DexTradeTracker` (volume), `Ohlc`, served via `DexApi`.
> - **XC** golden-vector harness + differential-oracle doc; **ADR-0028**.
> - **P5** cross-pool arbitrage detector (advanced analytics). More DEX defs = mechanical (research + DexDef).
> - **P3** ClickHouse `dex_*`/`cnt_*` schema; `DexCntEnricher` (block→rows, tested); cf-worker `/v1/dex/*`
>   + `/v1/cnt/*` (node-test green); observatory CNT/DEX panels. *Deploy (ClickHouse Box A / Cloudflare)
>   is operator-run.*
> - **P4** `PendingOrderDetector` + `PendingOrders` (stream-event + reconcile), tested. *The live mempool
>   feed (SSE push + consumed-output set) is gated on production collector/R2 evidence from the
>   distributed sentry fleet, or the controlled-node harness only as fallback; per-order V2 intent
>   decode needs pool-pair context and live-datum fixtures.*

## Active todos after mainnet load (2026-06-26)

### User-visible missing-item cross-check

- [x] Public DEX/CNT API base URL is recorded: `https://sentry-api.kalxas.com`, including
  `/v1/dex/pools`, `/v1/dex/coverage`, `/v1/cnt/tokens`, `/v1/cnt/token`, and `/v1/mempool`
  examples below.
- [x] Initial "when will DEX pools / top CNT show up?" visibility gap is resolved for mainnet:
  ClickHouse export/load/deploy evidence and public route counts are recorded below. Future empty-route
  regressions remain tracked as an operational gate.
- [x] Production CIP-26 registry metadata load is tracked and complete for the current mainnet CNT
  table: Box B mirror, `--cip26-dir` export, staged ClickHouse swap, public evidence, and recurring
  reload command are recorded in this plan. If the public UI appears to lack CIP-26 data again, use the
  recurring registry-health todo below before accepting the load as healthy.
- [x] Reported raw DEX pair and top-CNT label regressions are tracked with public-route evidence and
  regression fixtures; current public rows prefer CIP-26 ticker/name and printable asset-name labels
  before raw-id fallbacks.
- [x] Public observatory deploy evidence is recorded for DEX/CNT labels, coverage copy, known-mempool
  rendering, and `pending_order` stream rendering.
- [x] Known-mempool body/timestamp UI questions are tracked: public rows now expose `last_seen`,
  relative-age rendering, and body-availability state. Deterministic body capture remains open below.
- [x] 2026-06-29 todo audit: the latest "track all missing items" request is recorded here. Remaining
  user-facing gaps stay unchecked below: future DEX protocol breadth, recurring DEX/CNT label quality,
  recurring CIP-26 production-health evidence, deterministic mainnet mempool body capture,
  live pending/filled order proof, deploy/status evidence, and linear-only branch integration.
- [x] 2026-06-30 next parallel worker batch is recorded in
  [Next DEX worker batch - 2026-06-30](../reports/2026-06-30-next-dex-worker-batch.md): WingRiders
  production coverage, full-index protocol discovery, deterministic mempool/live pending proof, and
  recurring CNT/CIP-26 plus Worker/static deploy evidence are split into read-only preflight agents
  with step-by-step todos. The actual public coverage, reload, mempool, deploy, source-authority, and
  linear-landing gates remain unchecked until their evidence is archived.
- [x] 2026-06-30 public recheck wrapper regression is fixed and archived in
  [Public DEX/CNT recheck wrapper fix](../reports/2026-06-30-public-recheck-wrapper-fix.md):
  `scripts/public-dex-cnt-recheck.sh` no longer scopes the global order-detail proof to default AMM
  DEX requirements, `public-dex-cnt-recheck-test.sh` covers the bug, and the corrected no-secret
  mainnet recheck passes. Public DEX breadth, CNT/CIP-26 reload, mempool, deploy, and linear gates
  remain unchecked.
- [x] 2026-06-30 TapTools/Kalxas doc integration after the master rebase is recorded: the historical
  2026-06-27 public baseline stays intact. At that checkpoint the current planning docs named
  `public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3` and kept `WINGRIDERS_V2` out of the public
  row set pending public-row evidence.
- [x] 2026-06-30 post-pending next worker batch is recorded in
  [Post-pending DEX worker batch - 2026-06-30](../reports/2026-06-30-post-pending-worker-batch.md):
  four read-only agents rechecked operator/deploy, full-index/real-vector, source-authority, and
  lode-drift lanes from `965790ebb`. The successor task split is in the todo list, while public
  coverage, reload, mempool, deploy, source-authority, and linear-landing gates remain unchecked.
- [x] 2026-06-30 post-rebase Wave 1 validation is archived in
  [CNT/DEX rebase Wave 1 validation - 2026-06-30](../reports/2026-06-30-cnt-dex-rebase-wave1-validation.md):
  public status and coverage still agree on
  `public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`, all local/operator lanes remain blocked on
  missing inputs, the `822d5e199..9d5ca4f9d` master impact is covered by focused tests, and no
  Wave 2 docs/code patch is required.
- [x] 2026-06-30 mempool production model is reconciled: distributed sentries are the intended
  production mempool collectors, while a controlled `cardano-node` is only a deterministic harness
  fallback. Current `scripts/cnt-dex-gate-preflight.sh` accepts `SENTRY_COLLECTOR_R2_EVIDENCE` as the
  mempool-feed input; older sentry-fleet env vars are historical names only unless the script is
  explicitly extended and tested. The controlled-node/socket path remains an alternative for
  single-peer proof runs.
- [x] 2026-06-30 collector/R2 correction rebase checkpoint: `work/cnt-dex-followups` was rebased onto
  `master` `55439e7c6a72a10c590222c13ea321de04e8fdd5` after the relay follow-session updates;
  topology is `master...HEAD = 0 152`, merge count `0`. The new master commits were relay/docs-only
  for this surface and did not touch CNT/DEX exports, Cloudflare API routes, or the sentry
  collector/R2 body path.
- [x] 2026-07-01 source-grounded collector/R2 memory and remaining work packages are recorded:
  [Runbook - feed the bean-sentry mempool](../runbooks/sentry-mempool-feed.md) now names the shipped
  sentry -> Cloudflare coordinator -> R2 -> ClickHouse -> public API path with source anchors, and
  [CNT/DEX remaining work packages - 2026-07-01](../reports/2026-07-01-cnt-dex-remaining-work-packages.md)
  splits the remaining operator/index/source-authority/landing lanes into concrete start gates,
  commands, artifacts, and acceptance gates.
- [x] 2026-07-01 linear-history refresh after the RocksDB/DNS/relay master updates:
  `work/cnt-dex-followups` was rebased onto local `master`
  `67615e152d12d520bfd8f60907ece69aaec00134`; immediately after rebase,
  `git rev-list --left-right --count master...HEAD` returned `0 155` and
  `git rev-list --count --merges master..HEAD` returned `0`.
- [ ] Additional DEX rows beyond the current Minswap V1/V2 + SundaeSwap V3 set remain missing until
  each future protocol decoder is researched, golden-tested, registered, exported, loaded into
  ClickHouse, and shown in `/v1/dex/coverage`.
- [ ] Mainnet inbound mempool capture is not yet deterministic; keep the collector/R2 sentry-fleet or
  controlled-node feed and dated evidence package todos open until captured bodies, decoded orders,
  and reconciliation proof are present.
- [ ] Live pending/filled order proof remains open until real inbound mainnet traffic produces at
  least one decoded pending order and one consumed-output reconciliation event.
- [ ] Minswap V2 pending-order production intent decode remains open even though V2 order outputs are
  detected and local resolver/runtime wiring exists: bean-index exposes the live pool-pair snapshot,
  sentry-ingest has the cached HTTP resolver, Nix/config exposes the properties, and regression tests
  cover the seam. The remaining production gate is to deploy a bundle containing those changes,
  configure `dex.minswap.v2.pool.pairs.url`, prove mainnet cache freshness, and archive real decoded
  pending plus filled/reconciled evidence.
- [x] 2026-06-30 Minswap V2 pool-context hardening is local-only and archived in
  [Minswap V2 pool-context hardening](../reports/2026-06-30-minswap-v2-context-hardening.md):
  V2 pool identity now requires `MSP` plus exactly one LP asset, address-aware decoding rejects
  non-pool credentials, and the QueryIndex pool-pair resolver filters candidates by the trusted pool
  credential before declaring current, stale, or ambiguous context. This does not close the production
  pending-intent evidence gate above.
- [x] 2026-06-29 linear-history refresh: `work/cnt-dex-followups` was rebased onto local
  `master` with no merge commits; re-check `master...HEAD` immediately before landing.
- [x] 2026-06-29 linear-history refresh after the DEX guard batch: `work/cnt-dex-followups` was
  rebased onto local `master`; `git rev-list --count --merges master..HEAD` returned `0`, and branch
  relation was `master...HEAD = 0 87`. Final landing remains open until accepted local/operator
  commits are fast-forwarded into `master`.
- [x] 2026-06-30 linear-history refresh after Minswap V2 pool-context hardening:
  `work/cnt-dex-followups` was rebased onto local `master` at `ad614fdbc`; immediately before this
  tracking update, `git rev-list --left-right --count master...HEAD` returned `0 132` and
  `git rev-list --count --merges master..HEAD` returned `0`. Final landing remains open until the
  accepted branch is fast-forwarded into `master`.
- [x] 2026-06-30 linear-history refresh after the relay master update:
  `work/cnt-dex-followups` was rebased onto local `master` at `822d5e199`; immediately before this
  tracking update, `git rev-list --left-right --count master...HEAD` returned `0 146` and
  `git rev-list --count --merges master..HEAD` returned `0`. Final landing remains open until the
  accepted branch is fast-forwarded into `master`.
- [x] 2026-06-30 linear-history refresh after the RocksDB/profile master update:
  `work/cnt-dex-followups` was rebased onto local `master` at
  `9d5ca4f9d7760a6eb82f6c879425b1006ca5267e`; backup branch
  `backup/cnt-dex-followups-20260630-175302` preserves the pre-rebase tip. Immediately before this
  tracking update, `git rev-list --left-right --count master...HEAD` returned `0 147` and
  `git rev-list --count --merges master..HEAD` returned `0`. Final landing remains open until the
  accepted branch is fast-forwarded into `master`.
- [x] 2026-06-30 linear-history refresh after the governance/relay master update:
  `work/cnt-dex-followups` was rebased onto local `master` at
  `7723770cd20ea972e38ccef590f0314e839028f9`; backup branch
  `backup/cnt-dex-followups-20260630-202810` preserves the pre-rebase tip. Immediately before this
  tracking update, `git rev-list --left-right --count master...HEAD` returned `0 150` and
  `git rev-list --count --merges master..HEAD` returned `0`. Final landing remains open until the
  accepted branch is fast-forwarded into `master`.
- [x] 2026-06-29 operator evidence checklist hardening: the canonical runbook now has an executable
  Box B export/backfill gate, Box A ClickHouse promotion/count gate, Cloudflare Worker/static
  metadata gate, public evidence capture gate, expected artifact list, and final ff-only landing gate.
  This is docs/test hardening only and does not mark any future reload as deployed.
- [ ] Final fast-forward landing to `master` remains pending; use the ff-only gate in
  [Runbook - SundaeSwap V3 DEX backfill](../runbooks/sundae-v3-backfill.md#e-final-fast-forward-only-landing-gate);
  never create or accept a merge commit.

### Current user-facing missing-item ledger (2026-06-27)

- [x] Latest DEX/CNT/CIP-26 user reports are tracked as active todos, not closed by explanation:
  public mainnet DEX breadth now includes SundaeSwap V3 as the first non-Minswap load and
  `/v1/dex/coverage` names it; raw pair fragments such as `7ccb5f1c63/be18c25cdb` remain a
  decode-quality gate after every DEX load; the reported top-CNT `HOSKY` row keeps proving
  CIP-26 enrichment instead of falling back to `asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9`; and
  the public DEX route base remains `https://sentry-api.kalxas.com/v1/dex/*`.
- [x] Do not mark the current Sundae/non-Minswap work deployed until the Box B filtered backfill
  finishes, ClickHouse staging/promotion succeeds, `/v1/dex/coverage` and `/v1/dex/trades` show
  public non-Minswap rows, and `scripts/cip26-public-evidence.sh --require-dex-order-detail` passes
  against `https://sentry-api.kalxas.com`.
- [x] Latest UI polish reports are mirrored in
  [sentry-observatory-ui-polish.md](sentry-observatory-ui-polish.md): wider `ON THE SPINE`, multi-line
  output values, known-mempool relative age/body availability, quarantined-validator copy/alignment,
  and clearer deep-validator copy.
- [x] Public DEX coverage is no longer Minswap V1/V2-only: SundaeSwap V3 is registered, exported,
  loaded, and visible in `/v1/dex/coverage` with public route evidence.
- [ ] Mainnet "no DEX rows yet / waiting for CNT/DEX ClickHouse export/load" remains a recurring
  production-health gate: base Minswap rows are currently loaded, but every new protocol needs its own
  export, ClickHouse load, Worker/static deploy, and public route evidence before it is declared live.
- [x] SundaeSwap V3 directional-fee representation is implemented locally: `PoolState`,
  projection bundles, `DexApi`, `DexCntEnricher`, ClickHouse schema/load paths, Worker `/v1/dex/pools`,
  dashboard fee rendering, and differential scripts now carry explicit bid/ask fee fields.
- [x] SundaeSwap V3 is public coverage after the additive ClickHouse schema was applied in
  production, the filtered Sundae backfill/load runs, `/v1/dex/coverage` names Sundae, and public
  route evidence proves decoded pools plus populated `order_ref` trade rows.
- [x] Box B can reach ClickHouse over HTTP but not native client/TCP for the Sundae backfill path.
  The production load used `CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/`; the helper now uses
  per-statement HTTP requests and a ClickHouse-safe anti-join predicate.
- [x] Public exact DEX order-detail rows are present after the Sundae backfill wrote
  non-empty `order_ref` rows and `scripts/cip26-public-evidence.sh --require-dex-order-detail`
  passed against `https://sentry-api.kalxas.com`.
- [ ] Non-Minswap DEX pair labels remain a recurring decode-quality gate. After every new protocol
  backfill, audit `/v1/dex/pools` and `/v1/dex/pairs` for raw fragments like
  `7ccb5f1c63/be18c25cdb`, pool-NFT/CIP-67 prefixes, or missing ticker/name labels, then fix via
  CIP-26, CIP-67/CIP-68, printable asset-name decoding, curated protocol metadata, or an explicit
  shortened raw fallback.
- [ ] Top-CNT label quality is complete for the current mainnet CIP-26 load, but remains an
  operational todo after every CNT refresh: the reported
  `asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9` row must continue to render `HOSKY` with raw and
  decimals-adjusted supply preserved, and the public evidence script must fail if a loaded registry
  row falls back to a fingerprint or raw asset id.
- [ ] If the public UI appears to lack CIP-26 registry metadata again, treat it as a production-load
  health issue first: verify the Box B mirror source commit, exporter `--cip26-dir` argument,
  ClickHouse `cip26_rows`, staged-swap promotion, Worker route response, and
  `scripts/cip26-public-evidence.sh` before classifying the asset as genuinely unregistered.
- [ ] Keep the "why don't we have a CIP-26 registry metadata load?" report attached to the recurring
  CNT reload gate: the current mainnet load is enriched, but future loads must fail closed if the
  exporter omits `--cip26-dir`, the mirror is stale/missing, or public evidence shows registry rows
  falling back to fingerprints/raw asset ids.
- [x] Keep the public route map discoverable when answering DEX questions: base URL
  `https://sentry-api.kalxas.com`, with `/v1/dex/pools`, `/v1/dex/pairs`, `/v1/dex/trades`,
  `/v1/dex/volume`, `/v1/dex/coverage`, `/v1/cnt/tokens`, `/v1/cnt/token`, and `/v1/mempool`.
- [ ] Deterministic mainnet mempool body capture and live pending/filled DEX order proof remain open
  until the collector/R2 sentry-fleet or controlled-node feed produces captured bodies, decoded
  orders, consumed-output reconciliation, public stream evidence, and visible browser rendering.
- [ ] Preserve linear history for this branch: rebase or fast-forward into `master`; do not create a
  merge commit.

### Missing-item tracking refresh (2026-06-28)

- [x] Public route discovery is tracked in the todo path: DEX routes are under
  `https://sentry-api.kalxas.com/v1/dex/*`, with `/pools`, `/pairs`, `/trades`, `/volume`, and
  `/coverage` called out below.
- [ ] Keep the current DEX breadth gap explicit: production rows cover Minswap V1/V2 + SundaeSwap V3
  today, and every additional protocol still needs research, golden vectors, decoder registration,
  export/backfill, ClickHouse load, Worker/static deploy, `/v1/dex/coverage`, and public evidence.
- [ ] Keep DEX pair-label quality as a recurring release gate: rows like the reported
  `7ccb5f1c63/be18c25cdb` must resolve to registry/CIP-67/CIP-68/printable/curated labels when
  available, or to an explicit shortened raw fallback when no better label exists.
- [x] Extend the generic DEX label audit beyond top-N `/v1/dex/pools` and `/v1/dex/pairs`:
  `scripts/dex-pair-label-audit.sh` now includes `/v1/dex/volume`, sampled `/v1/dex/trades`, and
  repeatable `--require-dex=<DEX>` checks so future decoder/backfill evidence can require an
  explicit per-protocol sample row and low-volume protocols cannot evade the top-N label gate.
- [x] Keep top-CNT label quality attached to the production CNT reload gate:
  `scripts/cnt-label-audit.sh` now audits `/v1/cnt/tokens` plus sampled `/v1/cnt/token` detail rows,
  requires the reported `asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9` row to render `HOSKY` on
  mainnet, records raw and decimals-adjusted supply evidence, and fails public evidence if registry
  rows regress to fingerprint/raw-id primary labels.
- [x] Add the CIP-26 registry-load question to the operational evidence checklist:
  `scripts/dex-cnt-operational-evidence.sh` now records ClickHouse `cnt_cip26_rows` and fails closed
  when the active `sentry.cnt_asset` table has zero registry-enriched rows, while the existing public
  evidence script verifies the Worker response before an unknown-token fallback is accepted.
- [ ] Keep deterministic mainnet mempool body capture and live pending/filled DEX order proof open
  until collector/R2 sentry-fleet or controlled-node captured bodies, decoded intents,
  consumed-output reconciliation, stream frames, and browser evidence are archived.
- [ ] Keep branch integration tracked as linear-only: rebase or fast-forward into `master`; never
  create a merge commit for this work.

### Explicit user-report todo sync (2026-06-28)

This section mirrors the latest user-reported gaps into one checklist. The longer implementation and
evidence tasks remain below; this section is the quick audit surface.

- [x] `ON THE SPINE` selected-block panel width: implemented, tested, deployed, and mirrored in
  [sentry-observatory-ui-polish.md](sentry-observatory-ui-polish.md).
- [x] Multi-asset transaction output formatting: ADA renders on its own line, native assets render as
  one `+ quantity label` row each, and long hex-like labels use stable middle elision.
- [x] Known-mempool panel body/timestamp clarity: public rows expose `last_seen`, relative age, and
  body availability; deterministic mainnet body capture remains open in the controlled-feed todos.
- [x] Quarantined validator panel clarity/alignment: description and label/value alignment are
  complete in the UI polish todo path.
- [x] Deep-validator wording: expected UTxO-lag/window rejects are separated from genuine captured-tx
  reject signals in panel copy.
- [x] "When will DEX pools / top CNT show up?" current mainnet answer: the base DEX/CNT
  export/load/deploy is complete and public route evidence is archived.
- [x] Public route answer: DEX routes are under `https://sentry-api.kalxas.com/v1/dex/*`.
- [x] "Only Minswap rows are visible" current answer: SundaeSwap V3 is now visible and named in
  `/v1/dex/coverage`; future protocols remain open below.
- [x] Reported `7ccb5f1c63/be18c25cdb`-style raw pair labels: public evidence and regression audits
  cover the class for the current protocol set.
- [x] Reported top-CNT raw label/supply case
  `asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9`: current public rows render `HOSKY` with raw and
  display-supply evidence, guarded by `scripts/cnt-label-audit.sh`.
- [x] "Why do not we have a CIP-26 registry metadata load?" current answer: the current mainnet CNT
  table is CIP-26-enriched, with Box B mirror, `--cip26-dir` export, staged ClickHouse swap, and
  public evidence recorded.
- [x] Latest "track all missing items" request is mirrored here and in
  [sentry-observatory-ui-polish.md](sentry-observatory-ui-polish.md): unchecked entries below are the
  active user-facing gaps and must not be closed by explanation alone.
- [ ] Future DEX breadth: add each next protocol decoder/backfill explicitly. WingRiders V2
  constant-product coverage now has production backfill/load/public evidence in the alpha operator
  bundle; MuesliSwap, GeniusYield, Splash/Spectrum, VyFinance, and Danogo/Dano Finance remain missing
  until their research or inferred-source policy, golden vectors, implementation, ClickHouse load,
  Worker/static deploy, `/v1/dex/coverage`, and public evidence are complete.
- [x] WingRiders public constant-product coverage is accepted for the alpha public DEX set:
  identifiers, fixture seeds, WRT-to-ADA and ADA-to-WRT swap fixtures, add-liquidity and
  withdraw-liquidity non-swap fixtures, off-heap full-chain export, guarded ClickHouse load,
  Worker/static deploy, `/v1/dex/coverage`, and public route evidence are archived. Do not claim
  WingRiders stableswap or any unproven non-public WingRiders family from this gate.
- [ ] MuesliSwap, GeniusYield, Splash/Spectrum, VyFinance, and Danogo/Dano Finance public rows remain
  missing until each protocol has source-pinned identifiers, golden vectors, decoder/schema decisions,
  implementation, production backfill/load, `/v1/dex/coverage`, and public route/UI evidence.
- [ ] Danogo/Dano Finance remains an inferred candidate only. Public docs, the Cardano app catalog,
  DefiLlama, and `dano-finance/bond-dex` justify a read-only scan, but no deployed script-hash
  mapping or real-vector audit has been accepted. Unblock by deriving/confirming validator hashes from
  the Aiken source, scanning mainnet UTxOs/spends read-only, decoding datum/redeemer shapes, and
  classifying accepted fills as `dex_orderbook_fill` or a separate AMM/CLP lane only after positive
  real vectors.
- [ ] Future DEX label quality: after every protocol backfill, rerun label audits and fix raw
  fragments through registry metadata, CIP-67/CIP-68 decoding, printable labels, curated aliases, or
  shortened raw fallbacks before closing that protocol's public coverage.
- [x] Sundae V3 asymmetric trade fixture: pin the live ADA/RobertKennedy scoop candidate
  `8b4803f201b476db32e5a665d390f530f39a6bcb6272c1aebf797d11ced36e20`, add old-pool/current-pool
  and consumed-order fixtures, assert the decoded asset direction, order detail amounts, and
  non-symmetric bid/ask fee-side label, then close the broader selected directional fee-side coverage
  todo below.
- [ ] Recurring CIP-26 health: every CNT refresh must refresh/use the Box B mirror, pass
  `--cip26-dir`, fail closed on zero registry rows, stage-swap ClickHouse, and archive public
  `/v1/cnt/*` evidence before the UI is accepted.
- [ ] Best-effort mainnet mempool bodies and live pending/filled order proof: current alpha coverage is
  known to be spotty, so missing organic pending/filled pairs are warnings rather than landing
  blockers. Keep captures read-only and archive bodies, decoded intents, consumed-output
  reconciliation, stream frames, and browser evidence whenever organic coverage is sufficient.
- [ ] Deployment/status reporting: after every DEX/CNT reload or Worker/static deploy, archive the
  route counts, decoded labels, coverage set, Worker version, and UI evidence before answering that a
  change is deployed.
- [ ] Branch integration discipline: preserve linear history only; rebase or fast-forward to
  `master`, never create or accept a merge commit.

### Latest missing-item todo refresh (2026-06-28 follow-up)

This is the current short ledger for the latest user-facing gaps. Keep these unchecked until the
linked implementation, production load, public API evidence, and UI evidence are all present.

- [x] WingRiders public constant-product coverage is accepted for alpha. Real treasury/reward vectors,
  request/non-swap fixtures, negative cases, off-heap full-chain export, guarded ClickHouse load, and
  public `/v1/dex/coverage`, `/v1/dex/pools`, `/v1/dex/pairs`, and `/v1/dex/volume` evidence are
  archived. WingRiders stableswap and any unproven request family remain out of scope.
- [ ] Additional non-Minswap/non-Sundae protocols remain missing: MuesliSwap, GeniusYield,
  Splash/Spectrum, VyFinance, and Danogo/Dano Finance each need source-pinned or accepted inferred
  identifiers, real golden vectors, decoder implementation, export/backfill, ClickHouse load,
  Worker/static deploy, coverage-route evidence, and dashboard evidence.
- [x] Order-book protocols now have an inert storage/API contract instead of being forced through AMM
  rows: `sentry.dex_orderbook_fill`, `DexOrderBookFill`, the JSONEachRow renderer, optional
  `dex_orderbook_fill.jsonl` loader/verification hooks, and `/v1/dex/orderbook/fills` exist for
  future proven fills. This does not add any public GeniusYield/MuesliSwap rows by itself.
- [x] The standard CNT/DEX exporter path can now emit future order-book fills: generic
  transaction-context fill decoders feed `DexCntEnricher.BlockDexRows.orderBookFills`, and
  `CntDexExportMain.exportDexRows` writes `dex_orderbook_fill.jsonl` while preserving fail-closed
  decoder behavior and `--dex` filtering.
- [x] Follow-up todo reconciliation is explicit: the current user-facing missing items are represented
  here as checked current-state facts or unchecked gates, so future DEX breadth, WingRiders public
  coverage, pair-label quality, CIP-26 health, deterministic mempool proof, deployment evidence, and
  linear-history integration cannot be closed by explanation alone.
- [x] WingRiders local exporter JSONL gate is complete: `CntDexExportMainTest` now drives the real
  WingRiders ADA/WRT before/after fixture through `exportDexRows`, proves `dex_pool_state.jsonl` and
  `dex_swap.jsonl` carry `WINGRIDERS_V2`, and proves a Minswap-only filter excludes those rows. This
  does not close the production backfill/public-coverage todo.
- [x] WingRiders asset-side treasury failure is covered locally: the pool decoder now has a regression
  that rejects a native-asset reserve whose quantity is exhausted by same-side treasury, complementing
  the existing ADA-side treasury overflow negative.
- [x] MuesliSwap order-book has an inert row-family key for future decoders:
  `Dex.MUESLISWAP_ORDERBOOK` can render `dex_orderbook_fill` rows and is explicitly absent from
  `DexRegistry.mainnet()`, so the modeling work advances without implying public coverage.
- [x] WingRiders local Dex API route-readiness is covered: existing live fixtures now drive
  `DexPoolTracker`/`DexTradeTracker` through `DexApiTest`, proving local `/dex/pools`, single-pool,
  `/dex/pairs`, `/dex/volume`, and `/dex/trades` output contains WingRiders fees, reserves, and
  treasury-adjusted swap amounts.
- [x] MuesliSwap legacy order-book modeling is documented before decoder code:
  [muesliswap.md](../research/dex/muesliswap.md) now maps V1/V1.1 `FullMatch` inputs, datums,
  redeemers, creator payouts, row fields, cancel behavior, fail-closed cases, and the no-volume-rollup
  caveat onto `Dex.MUESLISWAP_ORDERBOOK`/`dex_orderbook_fill`.
- [x] Local order-book decoder/export capability exists without claiming public coverage:
  transaction-context fill decoder wiring, MuesliSwap and GeniusYield package-local synthetic decoder
  slices, `dex_orderbook_fill.jsonl` export, DEX-filtered order-book fills, and local fail-closed tests
  are in place.
- [ ] Public order-book backfill coverage remains missing: MuesliSwap/GeniusYield still need real
  matched/cancelled order fixtures, resolved datums, redeemers, payout/config context, production
  ClickHouse load evidence, Worker/static deploy evidence, public route evidence, and UI evidence
  before they count as coverage.
- [ ] DEX pair label quality stays open for every new protocol load. Rows that look like
  `7ccb5f1c63/be18c25cdb`, pool-NFT labels, CIP-67/CIP-68-prefixed raw labels, or nameless policy
  fragments must be classified and fixed through registry metadata, printable asset-name decoding,
  curated protocol aliases, or an explicit shortened raw fallback before that protocol is accepted.
- [ ] CNT/CIP-26 registry health stays open as a recurring production gate. Every CNT refresh must
  refresh or record the Box B registry mirror, pass `--cip26-dir`, validate non-zero `cip26_rows`,
  promote through staging, and archive public `/v1/cnt/*` evidence before the UI is accepted.
- [ ] Top-CNT display quality remains a recurring gate: the reported
  `asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9` row must keep rendering as `HOSKY` when registry
  data is loaded, while preserving raw supply and decimal-adjusted display evidence.
- [ ] Deterministic mainnet mempool proof remains missing until captured bodies, decoded pending DEX
  orders, consumed-output reconciliation, stream frames, and browser rendering are archived.
- [ ] Deployment status remains evidence-gated: after each DEX/CNT reload or Worker/static deploy,
  record route counts, decoded-label samples, `/v1/dex/coverage`, Worker version, and UI evidence
  before answering that the change is deployed.
- [ ] Linear integration remains open: update from `master` only by rebase or fast-forward and do not
  create or accept a merge commit.

### Latest open missing-item todo ledger (2026-06-28 re-audit)

This is the compact open-only todo list for the latest user reports. Keep each item unchecked until
implementation, production load, public-route evidence, UI evidence, and lode verification exist where
applicable.

- [ ] Latest user follow-up tracking stays open until all currently reported missing items are
  evidence-closed in this todo list: DEX coverage breadth beyond Minswap/Sundae, raw DEX pair-label
  fallbacks, top-CNT/CIP-26 registry freshness, deterministic mempool body capture, live
  pending/filled-order proof, deploy/status evidence, and linear-only branch integration.
- [x] Latest "track all missing items" request was re-audited against this open ledger on
  2026-06-28: the public URL, current Minswap/Sundae coverage, missing WingRiders/MuesliSwap/
  GeniusYield/Splash-Spectrum/VyFinance coverage, DEX pair-label quality, top-CNT label quality,
  CIP-26 registry-load health, deterministic mempool proof, deploy evidence, and linear-history
  gates are all represented here as checked current-state facts or unchecked evidence gates.
- [ ] The CIP-26 registry metadata-load question remains attached to the recurring CNT production
  gate, not treated as a one-time explanation. Current mainnet evidence shows registry-enriched CNT
  rows, but every future CNT refresh must prove mirror source, `--cip26-dir`, non-zero `cip26_rows`,
  staged ClickHouse promotion, public `/v1/cnt/*` responses, and UI rendering before it is accepted.
- [ ] The public DEX endpoint/coverage question remains attached to deploy evidence: after every new
  protocol decoder/backfill, record `https://sentry-api.kalxas.com/v1/dex/*` route counts, decoded
  labels, `/v1/dex/coverage`, Worker/static version, and dashboard evidence before answering that the
  new rows are deployed.
- [x] WingRiders V2 constant-product public coverage is accepted for the current row set. Current
  `rest.ts` includes `WINGRIDERS_V2` in `public_row_dexes`, and the accepted operator bundle records
  guarded export/load, ClickHouse counts, Worker deploy evidence, and public route evidence. Do not
  extend this claim to WingRiders stableswap, unproven variants, or future reloads without fresh
  evidence.
- [ ] MuesliSwap and GeniusYield order-book coverage is still missing. MuesliSwap now has one pinned
  local V1 `FullMatch` fixture with resolved datums, redeemers, payout credentials, and
  `dex_orderbook_fill` rows; close public coverage only after cancel/V1.1 or broader matched-fill
  evidence, protocol backfill/load, Worker/static deploy, and public route/UI evidence prove the
  fills without counting them as AMM reserve-delta swaps.
- [ ] MuesliSwap AMM coverage is still missing. Pool and batch-order datum seeds, the first
  unregistered pool-state decoder, two old/new reserve-delta vectors, and real `Withdraw`/`Deposit`
  non-swap vectors are not enough by themselves; `OneSideDeposit` vectors, external comparison,
  backfill/load, coverage-route evidence, and dashboard evidence are still required.
- [x] Harden MuesliSwap AMM malformed/wrong-address negative coverage at the block-folding boundary:
  `MuesliSwapAmmPoolDecoderTest` now proves `Pools.latestPerPool` and `DexCntEnricher` stay silent
  for pool-looking values at the wrong script address and for malformed pool datum bytes. It also
  covers structured malformed datum variants and pins `MuesliSwapAmm.feeOf` fail-closed behavior for
  an oversized fee.
- [x] Harden remaining local MuesliSwap AMM spoof/system-asset negatives:
  `MuesliSwapAmmPoolDecoderTest` now proves zero/negative pool NFT quantities, non-one factory token
  quantities, pool-looking values at the batch-order script, and batch-order datums at the pool script
  all fail closed without producing pool rows.
- [x] Reconcile the MuesliSwap AMM `OneSideDeposit` bounded-search report after local negative
  hardening: the report now keeps public registration blocked on the real `OneSideDeposit` vector,
  oracle/app comparison, production backfill/load, and public evidence, without stale
  malformed/wrong-address negative-fixture wording.
- [x] Prove MuesliSwap AMM local export/API readiness without public registration:
  `MuesliSwapAmmFixtureSupport`, `CntDexExportMainTest`, and `DexApiTest` now show
  `MUESLISWAP_AMM` pool and reserve-delta swap rows can be emitted from an explicit local registry,
  non-swap liquidity movements stay silent, and the default mainnet registry still emits no
  MuesliSwap AMM rows.
- [x] Capture and prove the next real MuesliSwap AMM non-swap batch-order variant after `Withdraw`:
  the SUNDAE `Deposit` vector is tied to both the compact missing-item ledger and the detailed
  MuesliSwap golden-vector todo, and focused fixture/pool-decoder tests prove it is a positive
  same-sign liquidity movement that emits no swap row.
- [x] Resolve the local hash-only pool-datum blocker for future MuesliSwap AMM
  backfills. DEX pool folding must resolve datum-hash outputs through `QueryIndex.datum(hash)` when
  an index is available, while preserving inline-only behavior and fail-closed behavior when the
  datum is missing.
- [x] Pin and test the first MuesliSwap live fixture seeds from Koios evidence: V1
  hashless open order, V1.1 datum-hash-only open order, AMM pool datum bytes, and AMM batch-order
  datum bytes. This narrows the golden-vector gap but does not close AMM or order-book coverage.
- [ ] Splash/Spectrum, VyFinance, and Danogo/Dano Finance are still missing from public coverage. Keep
  them open until each has accepted source-pinned or inferred deployed-script evidence, positive
  chain-derived vectors, a registered decoder, export/backfill, ClickHouse load, Worker/static
  deploy, `/v1/dex/coverage`, and dashboard evidence.
- [ ] DEX pair-label quality remains a release gate for every new protocol load. Raw fragments such as
  `7ccb5f1c63/be18c25cdb`, pool-NFT labels, CIP-67/CIP-68-prefixed raw names, fingerprints, and
  nameless policy fragments must be classified and fixed through CIP-26, CIP-67/CIP-68, printable
  asset-name decoding, curated protocol metadata, or an explicit shortened raw fallback.
- [ ] CIP-26 registry metadata is loaded for the current mainnet CNT table, but the recurring production
  todo remains open. Every CNT refresh must refresh or record the Box B registry mirror, pass
  `--cip26-dir`, validate non-zero `cip26_rows`, prove the HOSKY/top-CNT label and supply display,
  promote through staging, and archive public `/v1/cnt/*` evidence before the UI is accepted.
- [ ] If a user reports "no CIP-26 registry metadata load" again, treat it as a production-health
  investigation first: verify the mirror source commit, exporter arguments, staged ClickHouse rows,
  Worker response, public evidence scripts, and UI deploy before classifying any asset as genuinely
  unregistered.
- [ ] Best-effort mainnet mempool body capture remains open until alpha coverage produces captured tx
  bodies, decoded pending DEX intents, consumed-output reconciliation, stream frames, and browser
  rendering evidence. Missing organic pending/filled pairs are warnings, not release blockers, and
  this remains read-only.
- [ ] Public deployment/status reporting remains incomplete until every DEX/CNT reload or Worker/static
  deploy archives route counts, decoded-label samples, `/v1/dex/coverage`, UI evidence, and a public
  Worker/version/status signal rather than only an operator-side deploy note.
- [x] Repo governance verification sweep is current again:
  [Tech-debt sweep — baseline 2198](../reports/2026-06-28-tech-debt-sweep-2198.md) records the
  scheduled rule-7 sweep, updates `.tech-debt-baseline` from `2148` to `2198`, and keeps future
  large-file extractions as focused follow-up backlog instead of risky opportunistic edits.
- [ ] Linear branch integration remains open: rebase or fast-forward to `master` only, never create or
  accept a merge commit.

### Current open-only missing-item todo audit (2026-06-28 live)

This is the latest operator-facing todo list for the currently missing work. Keep entries unchecked until
implementation, production load, public-route evidence, UI evidence, and lode verification exist where
applicable.

- [x] Latest follow-up request to track every missing item was rechecked against this open-only ledger
  again on 2026-06-28. The still-open items below cover deploy/status evidence, WingRiders public coverage,
  MuesliSwap AMM public coverage, MuesliSwap/GeniusYield order-book coverage, Splash/Spectrum and
  VyFinance coverage, recurring DEX label quality, recurring CNT/CIP-26 health, deterministic mainnet
  mempool body capture, live pending/filled order proof, and linear-only branch integration.
- [x] Current "track all of these missing items" follow-up was re-audited on 2026-06-28 after the
  public DEX-label, top-CNT, and CIP-26 metadata questions. The unchecked entries in this section are
  the active todo list for what is still missing: public Worker/status evidence, WingRiders production
  coverage, MuesliSwap AMM and order-book coverage, GeniusYield order-book coverage,
  Splash/Spectrum coverage, VyFinance coverage, recurring DEX pair-label quality, recurring
  top-CNT/CIP-26 registry health, deterministic mainnet mempool body capture, live pending/filled
  order proof, deployment evidence, and linear-only branch integration.
- [x] Current-turn missing-item audit is explicit: the public DEX base URL and current
  Minswap V1/V2 + SundaeSwap V3 coverage are recorded as facts, while the reported
  non-Minswap pair-label quality, top-CNT/CIP-26 metadata health, future DEX protocol coverage,
  deterministic mempool proof, deploy/status evidence, and linear-only integration remain unchecked
  evidence gates below.
- [x] 2026-06-29 next parallel backlog batch is written down in
  [DEX parallel backlog batch - 2026-06-29](../reports/2026-06-29-dex-parallel-batch-plan.md):
  local workers own MuesliSwap order-book API aggregate isolation and a bounded Sundae V3
  exporter/non-swap guard, while WingRiders production coverage, recurring CNT/CIP-26 reloads,
  Worker/static deploy evidence, deterministic mempool proof, Muesli/GeniusYield public order-book
  proof, Splash/Spectrum, VyFinance, and linear-only landing remain explicit unchecked gates.
- [x] Local MuesliSwap order-book API aggregate isolation is complete:
  `MuesliSwapOrderBookFillDecoderTest` uses the real `FullMatch` fixture to prove
  `dex_orderbook_fill` rows do not populate AMM-derived `DexApi` pools, pairs, volume, trades, or
  OHLC surfaces.
- [x] Local SundaeSwap V3 exporter/non-swap guard is complete:
  `SundaeSwapV3PoolSpendFixtureTest` uses the existing real non-swap pool-spend fixtures to prove
  pool-state rows are exported while false `dex_swap` and `dex_orderbook_fill` rows stay empty.
- [x] Post-GeniusYield V2 fixture follow-up was rechecked on 2026-06-28: the newest request to track
  all missing items is represented by this open-only todo list, with closed local fixture seeds kept
  separate from still-open public coverage, DEX-label, CNT/CIP-26, mempool, deploy-evidence, and
  linear-history gates.
- [x] Latest "make sure we track all of these missing items" follow-up was rechecked on 2026-06-28:
  every still-open user-facing gap remains an unchecked item below, and recently closed local-only
  slices stay separate from production/public-coverage gates.
- [x] Latest follow-up after the CIP-26 registry-metadata-load question was rechecked on 2026-06-28:
  the current mainnet CIP-26 load is recorded as present evidence, while the still-missing items stay
  open below as recurring production gates: future DEX protocol coverage, per-protocol label quality,
  CNT/CIP-26 reload health, deterministic mempool bodies, live pending/filled order proof,
  deploy/status evidence, and linear-only branch integration.
- [x] Current "make sure we track all of these missing items in the todo list" request was rechecked
  on 2026-06-28 after the CIP-26 follow-up: every known missing user-facing item is represented below
  as an unchecked gate unless it has implementation, production-load, public-route, UI, and lode
  evidence. This keeps WingRiders, MuesliSwap AMM, MuesliSwap/GeniusYield order-book,
  Splash/Spectrum, VyFinance, recurring DEX label quality, recurring CNT/CIP-26 health,
  deterministic mempool proof, live pending/filled-order proof, deployment evidence, and linear
  integration visible in one todo list.
- [x] Local public-status route support is implemented for the deploy evidence gate:
  `/v1/status` exposes service, app version, Worker version/source, optional git/deploy/build metadata,
  implemented DEX coverage, Worker tests, the local Wrangler smoke, and
  `scripts/dex-cnt-operational-evidence.sh` status-payload archiving.
- [x] Public Worker/version/status deploy evidence for the status-route rollout is archived:
  Worker `bean-sentry-api` version `7f09c79a-8bb1-4b69-9256-d2ce031638a4` serves `/v1/status`,
  public `/v1/dex/coverage` remains `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`,
  `scripts/cip26-public-evidence.sh --require-dex-order-detail` passes, and
  [2026-06-28-sentry-api-status-deploy.md](../reports/2026-06-28-sentry-api-status-deploy.md)
  records the evidence.
- [x] Latest "track all of these missing items" follow-up was rechecked after the status-route deploy
  evidence: the unchecked items in this open-only section remain the active todo list, and closed
  public facts are separated from recurring evidence gates.
- [x] Current todo-list audit after the CIP-26 metadata-load follow-up is recorded here: no missing
  item from the latest user reports is only described in chat. The remaining work is still tracked as
  unchecked gates for future protocol coverage, per-protocol label quality, CNT/CIP-26 reload health,
  deterministic mempool bodies, live pending/filled-order proof, deploy/status evidence, and
  linear-only integration.
- [x] Current "track all of these missing items in the todo list" follow-up was rechecked after the
  public DEX/CNT audit scripts on 2026-06-28: current public route facts, the present mainnet
  CIP-26 load, and every still-missing item remain represented below, including the newly observed
  `/v1/dex/volume` raw-label regression.
- [x] Latest "track all of these missing items in the todo list" follow-up was rechecked after the
  order-book route evidence work on 2026-06-28: no open item is tracked only in chat. The unchecked
  gates below remain the authoritative todo list for future Worker/static deploy evidence, WingRiders
  public coverage, MuesliSwap AMM production coverage, MuesliSwap/GeniusYield order-book fill proof,
  Splash/Spectrum and VyFinance coverage, recurring DEX label quality, recurring CNT/CIP-26 registry
  health, deterministic mempool body capture, live pending/filled order proof, and linear-only branch
  integration.
- [x] Latest "make sure we track all of these missing items in the todo list" follow-up was rechecked
  again after the local GeniusYield fill-decoder slice on 2026-06-28: no still-missing public item is
  tracked only in chat. The unchecked gates below remain the active todo list for future Worker/static
  deploy evidence, WingRiders public coverage, MuesliSwap AMM production coverage,
  MuesliSwap/GeniusYield real order-book fill proof, Splash/Spectrum and VyFinance coverage,
  recurring DEX label quality, recurring CNT/CIP-26 registry health, deterministic mempool body
  capture, live pending/filled order proof, and linear-only branch integration.
- [x] Current "track all of these missing items in the todo list" follow-up was rechecked after the
  Sundae fixture audit and screenshot-evidence guard on 2026-06-28: the completed local Sundae
  non-swap order fixture slice is checked below, while missing `Record`/non-swap pool-spend/oracle
  evidence, future protocol public coverage, recurring label/CIP-26 health, deterministic mempool
  proof, live pending/filled proof, deploy/status evidence, and linear-only integration stay
  unchecked until evidence exists.
- [x] Current continuation audit after the order-book context-correlation hardening is recorded here:
  MuesliSwap/GeniusYield public order-book coverage remains unchecked, while local synthetic fill
  decoders now explicitly reject stale/foreign spend metadata whose redeemer belongs to a different
  spending transaction than the transaction currently being enriched.
- [x] Current continuation audit after the local MuesliSwap row-key hardening is recorded here:
  no missing item from the latest "track all missing items" request is chat-only. The unchecked gates
  below remain the active todo list for future Worker/static deploy evidence, WingRiders public
  coverage, MuesliSwap AMM production coverage, MuesliSwap/GeniusYield real order-book fill proof,
  Splash/Spectrum and VyFinance coverage, recurring DEX label quality, recurring CNT/CIP-26 registry
  health, deterministic mempool body capture, live pending/filled order proof, and linear-only branch
  integration.
- [x] Current order-book exporter-filter hardening is recorded here: future protocol-specific
  evidence runs can positively select synthetic `GENIUSYIELD` and `MUESLISWAP_ORDERBOOK`
  `dex_orderbook_fill` rows with `--dex`, while unmatched filters still suppress fill rows. Public
  order-book coverage remains unchecked until real mainnet fill/cancel vectors and route/UI evidence
  exist.
- [x] Current Splash current-CFMM API-readiness hardening is recorded here: `DexApiTest` now proves
  the explicit local Splash current registry serves both pinned `cfmm:v5` and `cfmm:v6` fixtures
  through pools, single-pool, and pairs responses with no volume rows, while the default mainnet
  registry remains silent. Public Splash/Spectrum coverage remains unchecked.
- [x] Current pending-order local-evidence structural hardening is recorded here: the wrapper now
  validates `tx-body-seen.jsonl`, `pending-order-posts.jsonl`, and `stream-frames.txt` as parseable
  receiver-shaped JSON with 64-hex tx ids, non-negative output indexes, positive coin and decoded
  swap intent amounts, and matching pending/filled order identity. This closes only the synthetic
  local evidence shape gap; deterministic mainnet body capture and live browser proof remain unchecked
  below.
- [x] Current pending-order DEX-label boundary hardening is recorded here: the Worker
  `pending_order` guard and the local evidence wrapper now accept only the bounded DEX identifiers
  from the current `Dex` enum and reject invented labels before Durable Object routing or evidence
  acceptance. This closes only the local label-contract gap; deterministic mainnet body capture and
  live pending/filled UI proof remain unchecked below.
- [x] Current CNT/CIP-26 public label-leak guard is recorded here: `scripts/cip26-public-evidence.sh`
  now fails if registry-enriched `/v1/cnt/tokens` rows still expose raw fingerprints, full raw asset
  ids, full raw hex ids, bare raw hex fragments, or shortened raw fallbacks in `label` or
  `asset_name_label`. This hardens the recurring "why no CIP-26 metadata load?" evidence path while
  leaving future production CNT reload health unchecked below.
- [x] Post local Splash/Spectrum and GeniusYield audit-tooling implementation audit: the remaining
  unchecked gates are still external-data or production gates, not missing lode entries. They require
  mainnet LSM/off-heap scans, real order/fill vectors, protocol backfill/load/deploy evidence,
  recurring public label/CIP-26 checks, deterministic mempool evidence, and linear-only branch
  integration before they can close.
- [x] Public status metadata enrichment is complete for the current deploy: `make sentry-api-cf-deploy`
  now injects deploy-time `WORKER_VERSION`, `WORKER_GIT_SHA`, `WORKER_DEPLOYED_AT`, and
  `WORKER_BUILD_ID`; recurring evidence fails closed on default/null status metadata; and public
  `/v1/status` evidence is archived in
  [2026-06-28-sentry-api-status-metadata-deploy.md](../reports/2026-06-28-sentry-api-status-metadata-deploy.md).
- [x] Protocol-specific DEX production evidence is now tracked by an enforceable guard:
  `scripts/dex-cnt-operational-evidence.sh --require-dex=<DEX>` requires the named DEX in ClickHouse
  protocol counts, public `/v1/dex/coverage`, and public label-audit samples before a future
  protocol backfill can be accepted. This is a closure condition for future WingRiders/MuesliSwap/
  GeniusYield/Splash/Spectrum/VyFinance deploys; it does not claim any of those protocols are public
  coverage yet. Regression coverage now also proves a required-DEX raw-label failure from
  `scripts/dex-pair-label-audit.sh` bubbles through the operational evidence wrapper instead of
  being hidden by the higher-level archive flow or by a successfully captured observatory screenshot.
- [x] Deterministic per-protocol public route filtering is implemented:
  `/v1/dex/pools`, `/v1/dex/pairs`, `/v1/dex/volume`, and `/v1/dex/trades` accept optional
  `dex=<DEX>` filters, and the required-DEX evidence path fetches filtered pools/pairs/volume/trades
  so low-volume protocols are not dependent on top-N route ordering for closure evidence.
- [x] Standalone public evidence now supports protocol-specific checks:
  `scripts/cip26-public-evidence.sh --require-dex=<DEX>` fails closed unless the requested DEX is in
  public `/v1/dex/coverage` and has filtered public pools/pairs rows with matching `dex` fields and
  clean labels. It now also audits filtered `/v1/dex/volume` rows when present, requiring matching
  `dex` fields and clean labels. When combined with `--require-dex-order-detail`, the order-detail
  trade proof is filtered to each requested DEX. This is tooling for future protocol backfills, not
  new public coverage.
- [x] Current required-DEX volume-label hardening is tracked in this todo list: the latest local
  evidence slice prevents future protocol-specific volume rows from passing the standalone
  `--require-dex` public proof with raw pair fragments or wrong-DEX rows, while all production
  coverage, CNT/CIP-26, mempool, deploy/status, and linear-history gates below remain unchecked.
- [x] Current operational evidence archive hardening is tracked in this todo list:
  `scripts/dex-cnt-operational-evidence.sh --require-dex=<DEX>` now validates the exact archived
  `public-dex-pools-<DEX>.json`, `public-dex-pairs-<DEX>.json`, and
  `public-dex-volume-<DEX>.json` artifacts after ClickHouse/coverage membership checks and before
  helper-script re-fetches. `--require-orderbook-dex=<DEX>` likewise validates the archived
  `public-dex-orderbook-fills-<DEX>.json` artifact. The same archived artifacts now reject raw
  `pair_label`/side-label leaks and pair/side label drift before helper scripts can re-fetch cleaner
  rows. This keeps future protocol evidence bundles from preserving empty, wrong-DEX, or label-drifted
  archived files while still leaving production coverage and deploy gates below open.
- [ ] Future Worker/static deploy and DEX/CNT reload evidence remains recurring: every new deploy or
  reload must archive route counts, decoded labels, `/v1/dex/coverage`, top-CNT registry rows,
  `/v1/status`, and UI evidence before it is accepted as healthy.
- [x] WingRiders public DEX coverage is accepted for alpha constant-product rows. Local
  decoder/export/API readiness is backed by the off-heap full-chain export, guarded ClickHouse load,
  `/v1/dex/coverage`, `/v1/dex/pools`, `/v1/dex/pairs`, `/v1/dex/volume`, and public required-DEX
  route evidence for `WINGRIDERS_V2`. This does not claim WingRiders stableswap or any unproven
  non-public WingRiders family.
- [x] WingRiders local request/no-trade hardening is covered without claiming public coverage:
  real add/withdraw request outputs stay visible with empty swap intent, malformed/unsupported
  compact requests fail closed, synthetic treasury extraction and reward-accrual pool movements keep
  treasury-adjusted reserves unchanged, and `WingRidersV2PoolDecoderTest`, `DexTradeTrackerTest`,
  and `DexCntEnricherTest` prove no false `dex_swap` row is emitted. Verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2OrderDecoderTest --tests
  com.zw3rk.bean.index.dex.WingRidersV2PoolDecoderTest --tests
  com.zw3rk.bean.index.dex.DexTradeTrackerTest --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest --rerun-tasks`.
- [x] Harden WingRiders compact-pool negative coverage for wrong request-validator hashes and invalid
  datum asset pairs: `WingRidersV2PoolDecoderTest` now proves pool-looking values cannot decode when
  the compact datum points at the wrong request script, repeats ADA on both sides, or names a missing
  reserve asset.
- [x] Harden WingRiders native-offer pending request value validation: a native-token swap request must
  fail closed when the UTxO does not carry exactly the required WingRiders ADA oil plus batcher fee,
  when the selected native offer asset is missing or zero, and when malformed extra native-asset
  offers are present.
- [x] Harden WingRiders malformed swap-direction request coverage: unsupported direction
  constructors keep the request UTxO visible to pending-order detection, but do not decode as a swap
  intent or produce a false pending trade.
- [x] Harden WingRiders non-positive minimum request coverage: compact swap action `0` requests with
  zero or negative `minWantedTokens` stay visible as known request-address outputs with their inline
  datum, but do not decode a pending swap intent.
- [x] Add real WingRiders request-address variant coverage without claiming public coverage: use the
  pinned bech32 enterprise/base request fixture addresses in `PendingOrderDetector` tests, prove swap
  intents decode, add/withdraw requests stay visible with empty intent, and the stableswap request
  address remains unregistered for constant-product pending orders. Verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2OrderDecoderTest --rerun-tasks`.
- [x] Add WingRiders synthetic treasury/reward no-trade coverage: both extraction-like decreases and
  reward-accrual increases move gross balances and treasury fields together while treasury-adjusted
  reserves stay unchanged, and neither path emits `dex_swap` rows.
- [x] WingRiders guarded backfill/load helper is implemented as production-enablement only:
  `scripts/wingriders-v2-backfill-load.sh` filters standard `--dex-only --dex=WINGRIDERS_V2`
  exports, validates non-empty pool/swap rows, rejects DEX leaks, wrong-network rows, duplicates, and
  partial tmp exports, and stages ClickHouse inserts through guarded tables. At this helper milestone,
  public WingRiders coverage still required a real production run and public evidence; the later
  accepted operator bundle archives that V2 constant-product evidence.
- [x] Harden the WingRiders guarded backfill helper against cross-table orphan swaps:
  filtered `WINGRIDERS_V2` `dex_swap` rows must now have a matching filtered `dex_pool_state` row on
  `network/dex/pool_id/slot_no/tx_id` before ClickHouse staging can begin. Regression coverage proves
  two swaps may share one pool-state key when `order_ref` differs, and an orphan swap fails closed. At
  this milestone, public WingRiders coverage still required production backfill/load and route/UI
  evidence; the later accepted operator bundle closes the V2 constant-product load.
- [x] Harden protocol backfill/load helpers with final-target reconciliation before a production run
  can be accepted: `scripts/wingriders-v2-backfill-load.sh` and
  `scripts/sundae-v3-backfill-load.sh` now prove every staged pool/swap key exists in the canonical
  ClickHouse tables after insertion and fail closed when the target has missing or duplicate staged
  keys. Regression coverage exercises positive, missing-target, and duplicate-target ClickHouse
  responses for both helpers.
- [ ] MuesliSwap AMM public DEX coverage remains missing. Local pool, batch-order, reserve-delta,
  deposit/withdraw non-swap, negative, exporter, and API readiness tests exist, but real
  `OneSideDeposit`, oracle/app comparison, production backfill/load, coverage-route evidence, and
  dashboard evidence are still required.
- [ ] MuesliSwap AMM real-vector search now has archived mainnet audit JSON from
  `/srv/bean-index/fg/mainnet-lsm-idx`: `26,456` batch-order credential matches were found, but the
  current parser recognized `0` `OneSideDeposit` candidates and classified the batch-order datums as
  malformed. Public AMM coverage remains blocked on RCA for the live datum shape/source mapping,
  parser updates if warranted, a rerun that either finds a real `OneSideDeposit` vector or records
  why none exists, then oracle/app comparison, backfill/load, coverage route, and UI evidence.
- [x] MuesliSwap AMM batch-order local step recognizer is implemented without public coverage:
  `MuesliSwapAmm` recognizes the source-pinned batch-order address in local registries, classifies the
  pinned `Deposit` and `Withdraw` datums, reserves constructor `2` as `OneSideDeposit`, keeps pending
  intent empty, keeps the default mainnet registry silent, and does not close public AMM coverage.
- [x] Harden MuesliSwap AMM `OneSideDeposit` local parser coverage against the pinned source arity:
  source-shaped constructor `2` datums classify as `OneSideDeposit`, while wrong-arity constructor
  `2` datums fail closed and are not treated as valid batch-order steps.
- [x] MuesliSwap order-book first real V1 `FullMatch` local slice is complete without public coverage:
  the `fullmatch-v1-cardogeo-c15c.properties` fixture pins resolved order datums, redeemers, payout
  context, and expected fill rows; `MuesliSwapFixtureSeedTest` verifies the durable seed;
  `MuesliSwapOrderBookFillDecoderTest` decodes the real Koios V1 `FullMatch`, proves local
  `dex_orderbook_fill` export rows, and keeps AMM aggregates silent.
- [ ] MuesliSwap and GeniusYield order-book public coverage remains missing. MuesliSwap still needs
  cancel transactions, V1.1 or broader matched-fill evidence, hash-only datum cases, full-index
  artifacts, external app/API comparison, production-safe protocol registration, ClickHouse load,
  Worker deploy, public routes, and UI evidence. GeniusYield still needs real order UTxOs/order NFTs,
  V2 deployment/config refs, real fill/cancel redeemers, payout/config context, pending-order
  candidates, and external comparison evidence. Local MuesliSwap V1 `FullMatch` and synthetic
  GeniusYield decoder slices do not close this public gate.
- [x] Public `/v1/dex/orderbook/fills` placeholder route availability is fixed without claiming
  order-book coverage: the Worker returns `[]` when the optional `sentry.dex_orderbook_fill`
  ClickHouse table is absent, still returns enriched rows when the table exists, and still preserves
  non-missing ClickHouse failures as `502`. Worker/static deploy
  `86ad3b91-d562-45b5-9dcf-d9bc472c5fd0` is public and the route now returns HTTP `200` with `[]`.
  Evidence: [2026-06-28-orderbook-fills-route-deploy.md](../reports/2026-06-28-orderbook-fills-route-deploy.md).
- [x] Recurring DEX/CNT operational evidence now archives the order-book fill route availability:
  `scripts/dex-cnt-operational-evidence.sh` writes `public-dex-orderbook-fills.json`, records
  `public_dex_orderbook_fills_sample_rows`, and fails closed if the public route stops returning a
  JSON array. `scripts/test/dex-cnt-operational-evidence-test.sh` covers the positive empty-array
  placeholder and an object-response negative.
- [x] Recurring DEX label audits now cover order-book fill labels before future public order-book
  coverage can be accepted: `scripts/dex-pair-label-audit.sh` samples `/v1/dex/orderbook/fills`,
  records `orderbook_fill_rows`, rejects raw `asset_in_label`, `asset_out_label`, and `pair_label`
  fragments, and still accepts the current empty placeholder route. Verification:
  `bash scripts/test/dex-pair-label-audit-test.sh`.
- [x] Future order-book protocol evidence can now be DEX-filtered:
  `/v1/dex/orderbook/fills` accepts the same validated `dex=<DEX>` filter as the AMM DEX routes, and
  `scripts/dex-pair-label-audit.sh --require-dex=<DEX>` samples the filtered order-book fill route.
  This lets a future MuesliSwap/GeniusYield public proof avoid top-N ordering accidents without
  claiming either protocol is public today. Verification: `make sentry-api-cf-test` and
  `bash scripts/test/dex-pair-label-audit-test.sh`.
- [x] Harden required-DEX label evidence against broken filtered routes without claiming new public
  protocol coverage: `scripts/dex-pair-label-audit.sh --require-dex=<DEX>` now records
  `required_dex_samples` from the filtered pools, pairs, volume, order-book, and trade routes and fails
  closed if the required protocol appears only in unfiltered global rows. Regression coverage includes a
  positive WingRiders filtered-route sample and a negative where global WingRiders rows exist but every
  filtered WingRiders route is empty.
- [x] Future pure order-book DEX production evidence is now explicit without claiming public
  MuesliSwap/GeniusYield coverage: `scripts/cip26-public-evidence.sh
  --require-orderbook-dex=<DEX>` requires public filtered `/v1/dex/orderbook/fills` rows, and
  `scripts/dex-cnt-operational-evidence.sh --require-orderbook-dex=<DEX>` additionally requires the
  protocol in ClickHouse `sentry.dex_orderbook_fill`, public `/v1/dex/coverage`, the filtered fill
  artifact, and label-audit samples. Regression coverage proves the positive `GENIUSYIELD` fill-only
  shape plus missing ClickHouse, missing coverage, missing public fills, invalid DEX names, and raw
  fill-label failures. Public MuesliSwap/GeniusYield order-book coverage remains unchecked below
  until real mainnet rows and route/UI evidence exist.
- [x] Local MuesliSwap/GeniusYield order-book audit artifacts now carry bounded candidate locators:
  each JSON report includes first-five example refs for candidate orders, spent orders, redeemer
  buckets, config/reference surfaces, and malformed/wrong-shape outcomes where applicable. This
  improves the next mainnet index scan and keeps the public coverage gates below open until real
  decoder/export/load/route/UI evidence exists.
- [ ] MuesliSwap order-book real fill/cancel evidence now has archived mainnet audit JSON from
  `/srv/bean-index/fg/mainnet-lsm-idx`: `486,539` order candidates were found, `483,027` were spent,
  and `3,512` were unspent, but the current redeemer classifier reported `0` `full_match`, `0`
  `cancel`, and `483,027` malformed redeemers. Public order-book coverage remains blocked on RCA for
  live redeemer/datum decoding, then a targeted rerun of the `--require-full-match-redeemer` and
  `--require-cancel-redeemer` gates, real fill/cancel decoders, export/load, public routes, and UI
  evidence.
- [ ] GeniusYield order-book execution evidence now has archived mainnet audit JSON from
  `/srv/bean-index/fg/mainnet-lsm-idx`: `3` configs decoded and `289` reference UTxOs were found, but
  the configured V2 order-spend scan found `0` order candidates and `0` redeemers. Public coverage
  remains blocked on confirming or deriving the currently deployed order credentials or another
  authoritative mainnet order source, then live order/redeemer vectors, decoder/export/load work, and
  public-route/UI evidence.
- [x] Add a repeatable local MuesliSwap order-book audit command:
  `muesliOrderBookAudit` scans the source-pinned V1/V1.1 order credentials in an existing off-heap
  index, counts version, spent/unspent status, datum shape, native-asset-bearing orders, and redeemer
  presence, writes JSON evidence, and can fail closed when no spent order candidate is present. This
  is fixture-discovery tooling only; public order-book coverage remains gated on real fill/cancel
  fixtures and production evidence.
- [x] Harden the local MuesliSwap order-book audit for real fill/cancel discovery:
  `muesliOrderBookAudit` now classifies spent-order redeemers into `cancel`, `full_match`, `unknown`,
  and `malformed`, and can fail closed unless a `FullMatch` or cancel redeemer is found. This improves
  the real-vector search without registering MuesliSwap order-book public coverage.
- [x] GeniusYield V1/V1.1 config datum fixture seed is complete without public coverage:
  `GeniusYieldFixtureSeedTest` persists the live config datum bytes recorded by the source-pinned
  audit, verifies datum hashes, ref NFTs, exact signer/fee fields, block metadata, and top-level
  Plutus shape, and proves `DexRegistry.mainnet()` still does not expose `GENIUSYIELD`.
- [x] GeniusYield V1/V1.1 source-listed mint/validator reference UTxO fixture seed is complete:
  `GeniusYieldFixtureSeedTest` now persists the four live reference UTxOs from the audit, tests
  address credentials, coin, block metadata, no-datum/no-reference-script/no-asset shape, and keeps
  script-byte/order/fill decoder gates open.
- [x] GeniusYield V2 pinned `plutus.json` script-hash fixture seed is complete without deployment
  proof: `GeniusYieldFixtureSeedTest` persists the four unique V2 order/stake validator hashes from
  the source manifest, tests duplicate title-to-hash grouping, and keeps V2 deployment/config/ref-NFT
  verification open.
- [x] Add a local GeniusYield V1/V1.1 config decoder slice before order execution decoding: parse the
  pinned config datums into signer, fee, ratio, minimum-deposit, and ref-NFT-checkable fields; add
  malformed datum/value negatives; prove no `GENIUSYIELD` mainnet registry or order-book decoder is
  enabled by config parsing alone.
- [x] Add a local GeniusYield order-book audit command without public coverage:
  `geniusYieldOrderBookAudit` scans source-pinned V1/V1.1 config credentials, source-listed
  reference credentials, and the source-pinned V2 order-spend credential in an off-heap index; counts
  decoded configs, config ref-NFT mismatches, reference UTxOs, order candidates, spent/unspent
  status, datum kind, native-asset orders, and cancel/fill/unknown/malformed redeemers; writes a JSON
  artifact; and fails closed on `--require-config`, `--require-order-candidate`,
  `--require-spent-order`, `--require-fill-redeemer`, and `--require-cancel-redeemer`. This does not
  register `GENIUSYIELD` or prove live fills. Verification: `nix develop --accept-flake-config -c
  gradle :bean-index:test --tests com.zw3rk.bean.index.dex.GeniusYieldOrderBookAuditTest
  --tests com.zw3rk.bean.index.dex.GeniusYieldConfigDecoderTest --tests
  com.zw3rk.bean.index.dex.GeniusYieldFixtureSeedTest --rerun-tasks`.
- [x] Add a package-local synthetic GeniusYield V2 fixed-price order-book fill decoder slice:
  `GeniusYieldOrderBookFillDecoder` emits local-only `dex_orderbook_fill` rows when a synthetic
  transaction has exactly one decoded config reference, exactly one mint/reference context UTxO, a V2
  order-spend input, fixed-price order datum, fill redeemer, exact offer value, and an unambiguous
  creator payout. It fails closed for cancel redeemers, malformed or missing datums, unsupported
  oracle pricing, wrong credentials, missing config/reference context, duplicate config/reference
  context, ambiguous payouts, incorrect ADA payouts, and ADA-offer native-asset clutter. Synthetic
  coverage now includes native/native, ADA/native, native/ADA, and two-order fixed-price fills; the
  default decoder factory and `DexRegistry.mainnet()` still do not enable `GENIUSYIELD`.
- [x] MuesliSwap order-book local recognizer is implemented without public coverage:
  `MuesliSwapOrderBook` recognizes the source-pinned V1/V1.1 order credentials in local registries,
  local pending-order tests keep the pinned open-order seeds visible but undecoded, wrong credentials
  and the default mainnet registry stay silent, and `DexCntEnricher` emits no pool, swap, or
  `dex_orderbook_fill` rows from recognition alone.
- [x] Harden MuesliSwap order-book wrong-address block-folding coverage:
  `MuesliSwapOrderBookTest` mutates the pinned V1/V1.1 order credentials and proves order-looking
  outputs stay invisible to `PendingOrderDetector` and `DexCntEnricher`, while the default mainnet
  registry remains silent.
- [x] Add a package-local synthetic MuesliSwap order-book fill decoder slice:
  a local-only decoder should emit `dex_orderbook_fill` rows for a modeled two-order `FullMatch`,
  fail closed for cancels/malformed or ambiguous synthetic contexts, and remain out of
  `DexRegistry.mainnet()` and public coverage until real matched/cancelled fixtures exist.
- [x] Harden the synthetic MuesliSwap order-book fill payout model:
  native-asset creator payouts must include the requested native value plus the contract-required
  1.5 ADA companion, while the emitted fill row keeps `amount_out` as the requested native amount and
  fails closed for missing, underpaid, or extra ambiguous payout ADA. Public MuesliSwap order-book
  coverage remains gated on real matched/cancelled fixtures.
- [x] Harden the synthetic MuesliSwap order-book fill context model:
  `MuesliSwapOrderBookFillDecoderTest` now proves duplicate exact creator payouts fail closed as an
  ambiguous context and `FullMatch` rows are rejected unless the two orders reciprocate assets and
  amounts exactly. Public MuesliSwap order-book coverage remains gated on real matched/cancelled
  fixtures.
- [x] Harden synthetic order-book fill transaction correlation without claiming public coverage:
  `MuesliSwapOrderBookFillDecoderTest` and `GeniusYieldOrderBookFillDecoderTest` now prove order
  inputs with otherwise-valid spend metadata fail closed when the recorded spend tx id differs from
  the transaction being decoded, so stale index spend metadata cannot emit `dex_orderbook_fill` rows.
  Public MuesliSwap/GeniusYield coverage remains gated on real fill/cancel vectors and production
  evidence.
- [x] Harden local MuesliSwap order-book row-key stability without claiming public coverage:
  `MuesliSwapOrderBookFillDecoderTest` now interleaves missing and wrong-credential inputs around
  the two valid synthetic `FullMatch` orders and proves emitted rows keep dense `fill_index` values
  `0` and `1` with the valid `order_ref` values. Public MuesliSwap order-book coverage remains gated
  on real fill/cancel vectors and production evidence.
- [x] Harden local order-book hash-only datum integrity without claiming public coverage:
  `MuesliSwapOrderBookFillDecoder` and `GeniusYieldOrderBookFillDecoder` now re-hash datum bytes
  resolved from `QueryIndex.datum(hash)` and fail closed when `Blake2b-256(bytes)` does not match the
  spent output datum hash. Synthetic tests cover semantically valid but hash-mismatched resolved
  datums, while public MuesliSwap/GeniusYield coverage remains gated on real vectors and production
  evidence.
- [x] Harden order-book export filters for future protocol-specific evidence without claiming public
  coverage: `CntDexExportMainTest` now proves a `GENIUSYIELD` filter writes only synthetic
  `GENIUSYIELD` fill rows, a `MUESLISWAP_ORDERBOOK` filter writes only synthetic
  `MUESLISWAP_ORDERBOOK` fill rows, and a `MINSWAP_V1` filter still suppresses those order-book rows.
  No pool or swap rows leak through order-book-only filters.
- [x] Add explicit opt-in MuesliSwap order-book fill decoder wiring:
  `DexTransactionContextOrderBookFillDecoders.muesliSwapOrderBook()` exposes the package-local
  synthetic decoder for tests and future guarded runs, while `none()` and `DexRegistry.mainnet()`
  remain silent so this does not imply public coverage.
- [x] Harden additional synthetic MuesliSwap order-book missing-context cases:
  `MuesliSwapOrderBookFillDecoderTest` now rejects single-order inputs, hash-only orders with missing
  resolved datum bytes, and malformed resolved datum bytes before any fill row can be emitted.
- [ ] Splash/Spectrum and VyFinance coverage remains missing. Spectrum legacy `cfmm:v1`, Splash
  current `cfmm:v5`/`cfmm:v6`, and Splash/Spectrum `weighted:v2` now have unregistered local
  pool-state slices. The 2026-07-01 review-fix full-index rerun now exits with status `0` and
  archives one same-transaction consumed-order proof with before/after pool context at
  [`cnt-dex-review-fixes-20260701T211032Z/full-index-rerun-a5dd466b9`](../reports/cnt-dex-review-fixes-20260701T211032Z/full-index-rerun-a5dd466b9/README.md),
  satisfying tx
  `288aec8730058f84820497aa8647018031c8f06fb182260ec950b08a309dc13d`, but public coverage is still
  blocked on source or accepted inferred deployed-script policy, broader golden vectors, registered
  decoders, export/backfill, ClickHouse load, Worker/static deploy,
  `/v1/dex/coverage`, label audit evidence, and dashboard evidence are complete.
- [x] Splash current CFMM local datum parser is implemented without public coverage:
  `SplashCfmmDatumDecoder` parses pinned `cfmm:v5` and `cfmm:v6` pool datum fields into typed asset,
  fee, treasury, royalty, staking credential, and tail-byte records; it rejects legacy `cfmm:v1`,
  weighted `v2`, malformed datums, and keeps `DexRegistry.mainnet()`/public coverage silent.
- [x] Splash/Spectrum source-mapped `cfmm:v1` pool fixture seed is complete without public coverage:
  `SplashSpectrumFixtureSeedTest` persists Koios/Splash API evidence for sample
  `e022c85728cad2c448c8f4d20b7bc31149ebeee951fa28f5ffa8598ec2584e24#0`, proves datum/value/API
  consistency, and keeps broader Splash/Spectrum decoder/backfill/public coverage open.
- [x] Splash/Spectrum source-mapped `weighted:v2` pool fixture seed is complete without public
  coverage: `SplashSpectrumFixtureSeedTest` persists Koios/Splash API evidence for sample
  `2435d87d98a9d59290ea10223be7ad6f0448471ca37881b3d8fb5751f072bf8e#1`, proves weighted datum/API
  consistency, and keeps broader Splash/Spectrum decoder/backfill/public coverage open.
- [x] Splash/Spectrum source-mapped `cfmm:v5` and `cfmm:v6` pool fixture seeds are complete without
  public coverage: `SplashSpectrumFixtureSeedTest` persists current unspent Koios/Splash API evidence
  for samples
  `a8662f38a372eb34462335903022d828cb4c8f07f73a9536f6f851909b9b0162#0` and
  `89bbd06b030e72b4f0f3453e929c845a60c3b7217893dda7453bea7bd4cd9e27#1`, prove datum/value/API
  consistency, and keep broader Splash/Spectrum decoder/backfill/public coverage open.
- [x] Implement an unregistered Spectrum legacy `cfmm:v1` local pool-state decoder against the pinned
  source-mapped fixture: decode the two-reserve ADA/native pool into `PoolState`, add wrong-address,
  malformed-datum, missing-reserve, extra-asset, and registry-silence regressions, and keep it out of
  public `/v1/dex/coverage` until broader Splash/Spectrum boundaries and production evidence are ready.
- [x] Prove unregistered Spectrum legacy `cfmm:v1` local row/API readiness without public coverage:
  an explicit local registry should emit the pinned pool through `DexCntEnricher` and `DexApi`, the
  default mainnet registry should stay silent, and current Splash/Spectrum `cfmm:v5`, `cfmm:v6`, and
  `weighted:v2` fixture families must not decode through the legacy CFMM decoder.
- [x] Prove unregistered Spectrum legacy `cfmm:v1` exporter JSONL readiness without public coverage:
  `CntDexExportMainTest` now drives the pinned pool through `exportDexRows` with an explicit local
  registry, asserts `dex_pool_state.jsonl` carries `SPECTRUM_LEGACY_CFMM` reserves and fees, proves
  no swap/order-book-fill files are written for a single pool sighting, and keeps the default mainnet
  registry silent.
- [x] Add an unregistered Splash current CFMM v5/v6 local pool-state decoder slice without public
  coverage: decode the pinned source-mapped v5/v6 pool fixtures into gross pool-state rows behind an
  explicit local registry, keep reserve-delta trades disabled, reject malformed/wrong-address/value
  cases, and prove `DexRegistry.mainnet()` plus public coverage stay silent.
- [x] Add a local Splash/Spectrum `weighted:v2` datum parser slice without public coverage: decode the
  pinned source-mapped weighted pool datum into typed asset, weight, fee, treasury, staking
  credential, and tail-byte fields; reject CFMM/malformed datums; and prove `DexRegistry.mainnet()`
  plus public coverage stay silent. Verification: `nix develop --accept-flake-config -c gradle
  :bean-index:test --tests com.zw3rk.bean.index.dex.SplashWeightedDatumDecoderTest --tests
  com.zw3rk.bean.index.dex.SplashSpectrumFixtureSeedTest --tests
  com.zw3rk.bean.index.dex.SplashCfmmDatumDecoderTest --rerun-tasks`.
- [x] Add an unregistered Splash/Spectrum `weighted:v2` local pool-state/export/API readiness slice
  without public coverage: `SplashWeightedV2` decodes the pinned weighted pool into gross ADA/native
  reserves, pool id, and fee `100000 - api_pool_fee_num_x`; rejects wrong-address, malformed-datum,
  missing reserve, missing pool NFT/LQ token, and extra-asset cases; keeps reserve-delta swaps
  disabled; proves local `DexCntEnricher`, `DexApi`, and `CntDexExportMain` rows behind an explicit
  registry; and proves the default mainnet registry stays silent. Verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SplashWeightedV2PoolDecoderTest --tests
  com.zw3rk.bean.index.dex.SplashWeightedDatumDecoderTest --tests
  com.zw3rk.bean.index.dex.SplashCurrentCfmmPoolDecoderTest --tests
  com.zw3rk.bean.index.dex.SpectrumLegacyCfmmPoolDecoderTest --tests
  com.zw3rk.bean.index.http.DexApiTest --tests
  com.zw3rk.bean.index.CntDexExportMainTest --rerun-tasks`.
- [x] Harden local Splash/Spectrum fee/accounting boundaries without public coverage:
  `SplashCurrentCfmmPoolDecoderTest` and `SplashWeightedV2PoolDecoderTest` now use synthetic datums to
  prove keep numerators `0`, `>100000`, and integer-overflow values fail closed. Current CFMM also
  proves negative treasury, royalty, and LQ-bound accounting cannot emit pool rows.
- [x] Current public DEX volume raw-label regression is closed. The earlier
  `scripts/dex-pair-label-audit.sh --network=mainnet --limit=50 --trade-pair-limit=10 --trade-limit=25`
  run failed on `/v1/dex/volume` row 72 with `pair_label="ADA/50414c4d0a"` for
  `ada|b7c5cd554f3e83c8aa0900a0c9053284a5348244d23d0406c28eaf4d.50414c4d0a`. The Worker and
  dashboard paths now decode that side as `PALM`, embedded-control negatives remain on the fallback
  path, Worker/static deploy `519aae11-63d8-4f71-b0c3-4fb2505f4646` is public, the exact route now
  returns `pair_label="ADA/PALM"`, and the public DEX pair-label audit passes. Evidence:
  [2026-06-28-dex-palm-label-deploy.md](../reports/2026-06-28-dex-palm-label-deploy.md).
- [x] Local Worker/dashboard fix for the public `ADA/50414c4d0a` DEX volume label regression is
  implemented without claiming public closure: `assetNameFromHex` in the Worker and panel formatter
  now trims only edge control/whitespace bytes for display, decodes `50414c4d0a` as `PALM`, keeps
  embedded controls on the fallback path, and avoids returning short bare raw hex fragments as labels.
  Regressions cover the helper, `/v1/dex/volume`, dashboard formatter, and a synthetic
  `dex-pair-label-audit.sh` volume failure. Verification: `make sentry-api-cf-test`,
  `bash scripts/test/dex-pair-label-audit-test.sh`, `git diff --check`, `make docs-check`, and
  `make verify-rules`.
- [x] Recurring public CIP-26/DEX evidence now guards this class before future deploy acceptance:
  `scripts/cip26-public-evidence.sh` fetches `/v1/dex/volume`, rejects generic bare raw hex pair
  sides, full raw asset ids, raw fingerprints, and naked CIP-67/pool-NFT prefixes across pools,
  pairs, volume, and order-detail pair labels. `scripts/test/cip26-public-evidence-test.sh` includes
  a negative `/v1/dex/volume` `ADA/50414c4d0a` fixture, and the current public mainnet evidence pass
  remains green.
- [ ] Future DEX label quality remains a release gate. After every new protocol backfill, classify and
  fix raw pair fragments, nameless policies, pool-NFT labels, and CIP-67/CIP-68-prefixed raw names using
  registry metadata, printable asset-name decoding, curated aliases, or an explicit shortened raw
  fallback.
- [ ] CNT/CIP-26 registry health remains a recurring production gate. Every CNT refresh must prove the
  registry mirror source, `--cip26-dir`, non-zero `cip26_rows`, staged ClickHouse promotion, HOSKY/top-CNT
  display quality, public `/v1/cnt/*` responses, and dashboard rendering.
- [ ] Best-effort mainnet mempool body capture remains open. The alpha feed is known to be spotty; keep
  read-only captures running opportunistically and archive captured bodies, decoded DEX intents,
  consumed-output reconciliation, stream frames, and browser evidence when organic coverage is good
  enough.
- [ ] Live pending/filled DEX order proof remains a best-effort warning. Close only after real mainnet
  inbound traffic produces at least one decoded pending order and one consumed-output
  filled/reconciled event with public stream and UI evidence; do not execute trades to force this.
- [ ] Linear branch integration remains open. Update from `master` only by rebase or fast-forward and do
  not create or accept a merge commit.

### Latest complete missing-item todo sync (2026-06-29)

This is the current short source of truth for the latest "track all missing items" request. Keep these
unchecked until the named implementation, evidence, and deployment gates are actually complete.

- [x] The latest follow-up was re-audited against the lode todo list on 2026-06-28. No current
  user-facing missing item is intended to live only in chat; closed local slices stay checked above,
  while the remaining gaps stay unchecked here.
- [x] Latest "make sure we track all of these missing items in the todo list" request is mirrored here:
  the unchecked entries below remain the active missing-item todo set for future DEX breadth,
  WingRiders, MuesliSwap AMM, MuesliSwap/GeniusYield order-book, Splash/Spectrum, VyFinance,
  DEX label quality, CNT/CIP-26 registry health, deterministic mempool capture, live pending/filled
  order proof, deploy/status evidence, and linear-only branch integration.
- [x] Current "make sure we track all of these missing items in the todo list" follow-up was rechecked
  after the CIP-26 metadata-load question and the latest Splash/Spectrum local hardening slices: no
  remaining user-facing gap is only tracked in chat, and the active unchecked todo set below still
  covers public protocol breadth, per-protocol labels, recurring CNT/CIP-26 health, deterministic
  mempool evidence, live pending/filled orders, deploy/status evidence, and linear-only integration.
- [x] Current "make sure we track all of these missing items in the todo list" follow-up after the
  order-book DEX-filter evidence and open-item audit is mirrored here: the active unchecked todo set
  now explicitly includes WingRiders source-shaped request/no-trade hardening, protocol backfill
  final-target reconciliation, synthetic pending/filled raw-object and stream correlation, and local
  label/CIP-26 drift fixtures, in addition to the recurring public coverage and production gates.
- [x] Current post-Splash-boundary follow-up to track every missing item is mirrored here: the checked
  local Splash/Spectrum boundary work stays separate from the unchecked production gates for future DEX
  breadth, WingRiders, MuesliSwap AMM, MuesliSwap/GeniusYield order-book proof, Splash/Spectrum,
  VyFinance, label quality, CNT/CIP-26 health, deterministic mempool capture, live pending/filled
  orders, deploy/status evidence, and linear-only integration.
- [x] Current post-status/coverage and pending-order boundary hardening audit is mirrored here:
  no latest user-facing missing item is chat-only. The new checked hardening slices are recorded
  above, while the unchecked todo set below still covers public DEX breadth, WingRiders production
  coverage, MuesliSwap AMM and MuesliSwap/GeniusYield order-book evidence, Splash/Spectrum and
  VyFinance research/coverage, recurring DEX labels, recurring CNT/CIP-26 health, deterministic
  mempool bodies, live pending/filled-order proof, future deploy/status evidence, and linear-only
  branch integration.
- [x] Current follow-up after the parallel missing-item audit is mirrored here: the pending-order
  evidence body-byte/digest gap and the Spectrum legacy CFMM non-positive-boundary test gap are now
  explicit unchecked todos below, so neither can be lost inside the broader mempool or
  Splash/Spectrum public-coverage buckets.
- [x] Latest 2026-06-29 "make sure we track all of these missing items in the todo list" follow-up was
  re-audited here. No current gap is intended to live only in chat: the unchecked todo set below still
  covers public DEX breadth, WingRiders production rows, MuesliSwap AMM public coverage,
  MuesliSwap/GeniusYield order-book proof, Splash/Spectrum, VyFinance, recurring DEX pair labels,
  recurring CNT/CIP-26 registry health, deterministic mainnet mempool bodies, live pending/filled-order
  proof, deploy/status/browser evidence, and linear-only branch integration.
- [x] Current 2026-06-29 missing-item follow-up is re-audited here after the CIP-26/VyFinance thread:
  the current CIP-26 load remains recorded as present evidence, recurring CNT/CIP-26 reload health stays
  unchecked, and the next VyFinance local fixture-seed step is tracked explicitly below without claiming
  public coverage or deployed-contract authority.
- [x] Current "make sure we track all of these missing items in the todo list" follow-up is mirrored
  here after pending-order DEX-label hardening: the checked local boundary slice is recorded above,
  while the unchecked todo set below still covers public protocol breadth, recurring DEX/CNT label
  health, deterministic mainnet mempool bodies, live pending/filled-order UI proof, deploy/status
  evidence, and linear-only branch integration.
- [x] Current continuation after WingRiders/GeniusYield local hardening is mirrored here: the checked
  local cross-table and singleton-reference guards are recorded above, while the unchecked todo set
  below still covers public protocol breadth, real order/fill vectors, production backfill/load,
  route/UI evidence, deterministic mainnet mempool proof, deploy/status evidence, and linear-only
  branch integration.
- [x] Latest 2026-06-29 missing-item tracking sync is recorded here: the current gaps from the
  parallel audit are explicit todo entries rather than chat-only notes. They cover future DEX
  pair-label quality, recurring CNT/CIP-26 registry health, deterministic mempool body and
  pending/filled evidence contracts, future deploy/status UI evidence, and GeniusYield order-book
  execution decoding.
- [x] Run and record the due Rule 7 tech-debt ritual before claiming the branch is verification-clean:
  the sweep report is archived in
  [2026-06-29-tech-debt-sweep.md](../reports/2026-06-29-tech-debt-sweep.md), the stale
  `cip26-cnt-reload` fake coverage fixture was fixed, and `.tech-debt-baseline` now records the
  verified pre-sweep branch count `2326`.
- [x] Add the next local DEX pair-label hardening slice before accepting future protocol rollout:
  existing fixtures already covered decoded labels, shortened fallbacks, raw fragments, fingerprints,
  full asset ids, and wrong-network rows; this slice adds stale decoded `pair_label` rejection for
  trades and order-book fills, including filtered required-DEX regressions.
- [x] Add the next recurring CNT/CIP-26 health hardening slice before accepting future registry reloads:
  stale or missing source metadata, zero registry rows, missing count fields, wrong-network route rows,
  wrong-network reload artifact rows, and detail-route drift now have local reload/audit fixture
  coverage. The recurring production gate below remains open for every future CNT refresh.
- [x] CNT/CIP-26 health slice: reject wrong-network rows in the
  `cip26-cnt-reload` export artifact before ClickHouse promotion, and extend `cnt-label-audit`
  detail-route drift checks so `first_mint_slot` and `asset_name_label` cannot diverge between
  `/v1/cnt/tokens` and `/v1/cnt/token`, with positive, negative, and regression fixture coverage.
- [x] DEX pair-label hardening slice: extend pair-side consistency checks from pool/pair rows to
  trade and order-book fill rows, including reversed-direction positives and filtered required-DEX
  regressions.
- [x] DEX pair-label slice: reject stale decoded `pair_label` values on `/v1/dex/trades`
  and `/v1/dex/orderbook/fills` when they no longer match `asset_in_label`/`asset_out_label`, while
  preserving reversed-direction trade positives.
- [x] Public CIP-26/DEX evidence slice: `scripts/cip26-public-evidence.sh` now rejects stale decoded
  `pair_label` values on flow-shaped public rows as well as pool/pair rows. Regression coverage
  covers order-detail trade rows and required order-book DEX fills whose `pair_label` no longer
  matches `asset_in_label`/`asset_out_label`.
- [x] Tighten deterministic pending-order evidence before claiming mainnet body capture is complete:
  the local evidence bundle now requires body-key correlation, timestamp provenance,
  stream-frame/post matching, network consistency, and browser replay regressions. This closes the
  local synthetic evidence hardening item only; deterministic mainnet body capture and live
  pending/filled proof remain open below.
- [x] Harden future deploy/status UI evidence before claiming a new Worker/static deploy is healthy:
  the operational evidence bundle now rejects status/coverage drift, missing Worker metadata,
  invalid screenshots, empty route samples, and required-DEX evidence gaps. This closes the local
  evidence-contract hardening item only; every future production deploy/reload still needs a fresh
  archived evidence run.
- [x] Harden deploy/status git metadata before accepting future Worker/static deploy evidence:
  `sentry-api-cf-deploy.sh` no longer falls back to `unknown` git metadata, and
  `dex-cnt-operational-evidence.sh` rejects malformed public `/v1/status` `git_sha`, `deployed_at`,
  and `build_id` values. Regression coverage exercises unknown/malformed git SHA, bad build IDs, and
  malformed deploy timestamps.
- [x] Continue GeniusYield order-book execution decoding locally without claiming public coverage:
  synthetic complete fills emit `dex_orderbook_fill`, partial/oracle/cancel shapes fail closed until
  real vectors are pinned, and local exporter/enricher coverage proves no pool/swap rows leak from
  order-book contexts. Public GeniusYield coverage remains open until real mainnet vectors,
  backfill/load, route evidence, and UI evidence exist.
- [x] Public DEX breadth now includes WingRiders V2 constant-product rows in the accepted public row
  set. Current `cloud/sentry-api-cf/src/rest.ts` exposes
  `public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2`, and the Worker coverage test
  asserts that metadata. Future protocols still require source-pinned identifiers, golden vectors,
  decoder/export support, ClickHouse load, Worker/static deploy, `/v1/dex/coverage`, route evidence,
  label evidence, and dashboard evidence before being added.
- [x] WingRiders V2 constant-product public coverage is accepted for the current public row set. This
  does **not** claim WingRiders stableswap, unproven request/non-swap variants, or external oracle
  parity rows; those remain future decoder/backfill/evidence work.
- [x] Harden WingRiders duplicate request-asset coverage without claiming public coverage: compact
  request datums that name ADA/ADA or the same native asset on both sides now stay visible as known
  request-address outputs but fail closed with no decoded swap intent. Verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2OrderDecoderTest --tests
  com.zw3rk.bean.index.dex.WingRidersV2PoolDecoderTest --rerun-tasks`.
- [x] Add WingRiders-shaped coverage to the provider-neutral pool differential harness without claiming
  an external oracle row yet: `scripts/test/dex-pool-differential-test.sh` now includes the live
  ADA/WRT pool id, reserves, assets, and `35/10000` fee shape, proves the normal bid/ask fallback
  matches, and fails when the WingRiders reserve diverges. Verification:
  `bash scripts/test/dex-pool-differential-test.sh` and
  `nix develop --accept-flake-config -c shellcheck scripts/dex-pool-differential.sh
  scripts/test/dex-pool-differential-test.sh`.
- [x] Harden the provider-neutral pool differential harness against empty/malformed payloads:
  `scripts/dex-pool-differential.sh` now requires both bean and oracle payloads to be non-empty
  arrays of pool rows with `dex`, `pool_id`, assets, reserves, and fee fields before diffing.
  Regression coverage rejects empty arrays, object payloads, empty rows, every missing required
  field, and bean fetch failure, while preserving the WingRiders-shaped positive/mismatch cases.
- [x] Harden WingRiders local export non-swap coverage without claiming public coverage:
  `CntDexExportMainTest` now drives the real add-liquidity and withdraw-liquidity fixtures through the
  `--dex=WINGRIDERS_V2` export helper, proves pool-state rows are written, and proves same-sign
  liquidity movements do not create `dex_swap.jsonl` or `dex_orderbook_fill.jsonl`.
- [x] Harden WingRiders local treasury/reward export coverage without claiming public coverage:
  `CntDexExportMainTest` now drives the synthetic treasury-extraction and treasury-reward-accrual
  cases through the `--dex=WINGRIDERS_V2` export helper, proves pool-state rows are written, and
  proves treasury-only gross-balance movements do not create `dex_swap.jsonl` or
  `dex_orderbook_fill.jsonl`.
- [x] Guard accidental mainnet registry expansion for local-only protocols:
  `DexRegistryTest` now asserts the exact current mainnet registry set
  `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`, and `WINGRIDERS_V2`, so adding MuesliSwap,
  GeniusYield, Splash/Spectrum, or any future protocol to `DexRegistry.mainnet()` requires updating
  the test and the production/public evidence gates deliberately.
- [x] Align Worker coverage/status metadata with the backend mainnet registry without over-claiming
  variants: `/v1/dex/coverage` and `/v1/status` include `WINGRIDERS_V2`, `next_decoders` no longer
  lists stale `WINGRIDERS`, and current public copy limits the accepted claim to WingRiders V2
  constant-product rows. WingRiders stableswap and unproven variants remain unclaimed.
- [x] Separate public DEX row coverage from implemented decoder readiness: `/v1/dex/coverage` and
  `/v1/status` expose `public_row_dexes` alongside `implemented_dexes`; public evidence and
  operational evidence record both sets, require `public_row_dexes` to match between status/coverage,
  reject public rows without implemented decoders, and gate `--require-dex`/`--require-orderbook-dex`
  acceptance on `public_row_dexes`. The current alpha public row set includes WingRiders V2
  constant-product rows only.
- [x] Harden WingRiders native-offer companion-ADA accounting without claiming public coverage:
  native-token swap requests now fail closed unless the UTxO coin is exactly the pinned
  `REQUEST_OIL_ADA + REQUEST_BATCHER_FEE_ADA` companion amount. The real WRT-to-ADA fixture remains
  the positive path, while underpaid, overpaid, missing/zero native offer, and extra native-asset
  cases stay negative. Focused verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2OrderDecoderTest --tests
  com.zw3rk.bean.index.dex.WingRidersV2PoolDecoderTest --tests
  com.zw3rk.bean.index.dex.WingRidersV2FixtureSeedTest --rerun-tasks`.
- [ ] MuesliSwap AMM public coverage is still open. The local pool/batch-order/reserve-delta/export/API
  slices exist, but the real `OneSideDeposit` vector, external oracle/app comparison, production
  backfill/load, `/v1/dex/coverage`, and dashboard evidence are still missing.
- [ ] MuesliSwap AMM real-vector discovery remains blocked on a complete mainnet off-heap/LSM index or
  equivalent authoritative chain source; rerun `:bean-index:muesliAmmOneSideDepositAudit` with
  `--require-one-side-deposit` when that source is available and archive the JSON evidence.
- [x] Harden synthetic MuesliSwap AMM `OneSideDeposit` reserve-boundary behavior without claiming
  public coverage: local tests now model a one-sided ADA reserve increase with the token reserve
  unchanged, prove `Swaps.fromDelta`, `DexTradeTracker`, and `DexCntEnricher` emit no swap or
  order-book rows, and prove `CntDexExportMain.exportDexRows` writes pool rows only. The real
  mainnet `OneSideDeposit` vector, external comparison, backfill/load, and public evidence remain
  open above.
- [ ] MuesliSwap order-book public coverage is still open. The first real V1 `FullMatch` local fixture
  is pinned and exported locally, but cancel transactions, V1.1 or broader matched-fill evidence,
  resolved datums for hash-only orders, external app/API comparison, production registration,
  export/load work, route evidence, and UI evidence are still required.
- [ ] GeniusYield order-book public coverage is still open. Local config/reference/V2-hash fixtures and
  `geniusYieldOrderBookAudit` exist, but real live order UTxOs, order NFTs, V2 deployment/config refs,
  fill/cancel redeemers, payout/config context, decoder/export/load work, route evidence, and UI evidence
  are still required.
- [ ] GeniusYield public-data discovery is not closed by the current public Koios probe: the
  source-pinned V2 order-spend credential
  `b3d5336486b95c0111e21acb79b03363f33313c03b0cf82b9d0a71f4` returned no current UTxOs or historical
  credential transactions in the bounded check, so a real indexed mainnet scan or another authoritative
  source remains required.
- [x] Complete the next local-only GeniusYield slice without claiming public coverage:
  `GeniusYieldOrderBookFillDecoder` is package-private and wired only through the explicit opt-in
  `DexTransactionContextOrderBookFillDecoders.geniusYieldOrderBook()` factory. Tests cover positive
  synthetic V2 fixed-price fills, including ADA-side and multi-order transaction contexts, plus
  fail-closed cancel, malformed/missing datum, unsupported oracle pricing, wrong credential,
  ambiguous payout, duplicate or missing config/reference context, ADA payout mismatch, and ADA-offer
  native clutter. `none()` and `DexRegistry.mainnet()` stay silent until real golden vectors and
  production evidence exist.
- [x] Harden local GeniusYield order-book `fill_index` stability without claiming public coverage:
  `GeniusYieldOrderBookFillDecoder` now assigns `fill_index` as the emitted decoder-output ordinal,
  not the raw transaction input position, and regression coverage interleaves wrong-credential
  order-looking inputs with valid synthetic fills to prove skipped inputs do not create sparse or
  unstable row keys.
- [x] Harden local GeniusYield V2 order-NFT boundaries without claiming public coverage:
  synthetic fixed-price fills now require the order datum's NFT name to be matched by exactly one
  singleton asset under the source-pinned V2 order-mint policy. Missing, wrong-policy, wrong-name,
  duplicate same-policy, zero, and negative order-NFT quantities fail closed while the decoder remains
  opt-in and absent from `DexRegistry.mainnet()`.
- [x] Harden local GeniusYield V2 validity-window boundaries without claiming public coverage:
  synthetic fixed-price fill datums now include source-shaped validity start/end fields, emit only
  when the transaction slot is inside the window, and fail closed for not-yet-valid, expired,
  missing-window, negative-window, and start-after-end cases. Focused verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.GeniusYieldOrderBookFillDecoderTest --tests
  com.zw3rk.bean.index.dex.DexRegistryTest --rerun-tasks`.
- [x] Harden local GeniusYield partial-fill-shaped boundaries without claiming public coverage:
  synthetic V2 fixed-price fills now prove reduced consumed offer values and reduced creator payouts,
  for both native-token and ADA sides, stay fail-closed until real partial-fill vectors define the
  semantics. The decoder remains opt-in only and absent from `DexRegistry.mainnet()`.
- [x] Harden synthetic MuesliSwap/GeniusYield order-book fill value accounting without claiming public
  coverage: both package-local decoders now reject non-positive native-asset clutter on consumed
  order values and creator payouts before writing `dex_orderbook_fill` rows. Focused regression tests
  cover zero and negative clutter for both protocols while public order-book coverage stays gated on
  real mainnet fill/cancel vectors, export/load, public route evidence, and UI evidence.
- [x] Harden synthetic MuesliSwap native-offer contained-ADA accounting without claiming public
  coverage: native-token order inputs may carry the exact pinned 1.9 ADA minimum, but that lovelace is
  excluded from fill volume. Missing, underpaid, and overpaid contained ADA fail closed while public
  MuesliSwap order-book coverage stays gated on real fill/cancel vectors.
- [ ] Splash/Spectrum public coverage is still open. Spectrum legacy `cfmm:v1`, Splash current
  `cfmm:v5`/`cfmm:v6`, and `weighted:v2` have local unregistered slices, but source-to-deployed-script
  closure, broader golden vectors, registration, export/backfill, ClickHouse load, Worker/static deploy,
  `/v1/dex/coverage`, label audits, and dashboard evidence remain missing.
- [x] Spectrum legacy `cfmm:v1` local non-positive-boundary coverage is complete without claiming
  public Splash/Spectrum coverage: `SpectrumLegacyCfmmPoolDecoderTest` now uses the pinned
  `pool-e022.properties` fixture to prove `decodePool(...)` rejects zero ADA reserve, zero/negative
  traded-asset reserve, zero/negative liquidity-token quantity, and zero/negative pool-NFT quantity;
  for zero/negative pool NFT it also proves `poolIdOf(...)` stays empty. Verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SpectrumLegacyCfmmPoolDecoderTest --rerun-tasks`.
- [ ] VyFinance public coverage is still open and remains blocked on primary deployed-contract sources,
  validator hashes or audit appendices, golden vectors, decoder implementation, backfill/load, public
  route evidence, and UI evidence.
- [x] VyFinance provisional local fixture seed is captured without public coverage:
  `VyFinanceFixtureSeedTest` pins one ADA/VYFI pool/order seed from official API discovery plus Koios
  ledger evidence, verifies address credentials, datum hash/shape, source/API provenance, value assets,
  and `DexRegistry.mainnet()` absence, and keeps the fixture explicitly non-authoritative until primary
  deployed-source or hash authority exists.
- [x] Local-only hardening examples are reconciled without closing public coverage: WingRiders
  request/no-trade tests, Splash/Spectrum negative/export/API tests, synthetic raw-label audit
  fixtures, CNT/CIP-26 fail-closed tests, and synthetic pending-order evidence are tracked as checked
  concrete items in this plan, while the public coverage gates above remain open.
- [x] Harden Splash/Spectrum weighted-v2 local pool fail-closed coverage without claiming public
  coverage: `SplashWeightedV2PoolDecoderTest` now rejects negative treasury accounting fields and
  same-asset weighted datum mutations, while the local registry/API tests still prove no reserve-delta
  trades are emitted for weighted-v2 pool rows.
- [x] Harden Splash current CFMM same-asset local pool coverage without claiming public coverage:
  `SplashCurrentCfmmPoolDecoderTest` now mutates both pinned `cfmm:v5` and `cfmm:v6` datums so
  `assetY == assetX` and proves they fail closed before emitting local pool rows. Public
  Splash/Spectrum coverage still requires broader golden vectors, registration, backfill/load, public
  route evidence, label audits, and dashboard evidence.
- [x] Harden Splash current CFMM local public-API shape without claiming public coverage:
  `DexApiTest` now applies both pinned `cfmm:v5` and `cfmm:v6` fixtures through the explicit local
  registry, verifies `/dex/pools`, single-pool, and `/dex/pairs` JSON carry
  `SPLASH_CURRENT_CFMM`, reserves, and 100000-denominator fees, verifies no local volume is emitted,
  and proves the default mainnet registry stays silent for the same blocks.
- [x] Harden Splash/Spectrum cross-family local registry silence without claiming public coverage:
  local current-CFMM registries now reject legacy `cfmm:v1` and weighted-v2 fixtures, while local
  weighted-v2 registries reject legacy/current CFMM fixtures. This pins the family split at the
  `DexCntEnricher` boundary even though `poolIdOf` can see broad value-only pool identifiers.
- [x] Harden Splash/Spectrum broad pool-id boundary without claiming public coverage:
  `SplashCurrentCfmmPoolDecoderTest` and `SplashWeightedV2PoolDecoderTest` now prove single-NFT
  candidate values can be visible to local `poolIdOf`, but `DexCntEnricher` emits no pool, swap, or
  order-book rows unless the datum, address, liquidity token, reserve assets, and allowed value set
  all satisfy the full local decoder boundary. `DexRegistry.mainnet()` remains silent for the same
  synthetic candidates.
- [x] Harden Splash/Spectrum non-positive reserve and system-asset quantities without claiming public
  coverage: current CFMM and weighted-v2 local pool tests now reject zero ADA reserves, zero/negative
  traded-asset reserves, zero/negative liquidity-token quantities, and zero/negative pool-NFT
  quantities before any local pool row can be emitted.
- [x] Add Splash current CFMM `cfmm:v6` local API/export parity without claiming public coverage:
  the same local registry/export path now proves both `cfmm:v5` and `cfmm:v6` pool rows reach
  `DexCntEnricher`, `DexApi`, and `CntDexExportMain.exportDexRows`, while reserve-delta swaps,
  order-book rows, and default-mainnet registry export remain silent.
- [x] Harden Splash/Spectrum default-mainnet export silence without claiming public coverage:
  `CntDexExportMainTest` now proves Spectrum legacy, Splash current CFMM, and Splash weighted local
  export fixtures do not create `dex_pool_state`, `dex_swap`, or `dex_orderbook_fill` artifacts when
  run through the default mainnet registry. Public Splash/Spectrum coverage remains gated on source
  closure, broader golden vectors, registration, backfill/load, public route evidence, label audits,
  and dashboard evidence.
- [x] Add Splash/Spectrum local pool fixtures to the shared DEX golden-vector harness without claiming
  public coverage: `DexGoldenVectorsTest` now covers source-mapped `cfmm:v1`, `cfmm:v5`, `cfmm:v6`, and
  `weighted:v2` pool fixtures through explicit local registries and also proves the default mainnet
  registry stays silent for every fixture. This advances local readiness while public Splash/Spectrum
  coverage remains gated on source closure, swap/non-swap/pending-order vectors, registration,
  backfill/load, public route evidence, label audits, and dashboard evidence.
- [x] Add rendered observatory screenshot support to the recurring deploy evidence path:
  `scripts/dex-cnt-operational-evidence.sh` can invoke an operator-supplied screenshot command,
  archive `public-observatory-screenshot.png`, record byte count/SHA-256, and fail closed when
  `--require-observatory-screenshot` is set without a non-empty artifact. This makes future
  Worker/static deploy evidence screenshot-ready without claiming that any future deploy has already
  been captured.
- [x] Harden observatory screenshot evidence to reject fake PNG artifacts:
  `scripts/dex-cnt-operational-evidence.sh` now validates the `public-observatory-screenshot.png`
  PNG signature before recording bytes/SHA-256, and regression coverage rejects a text file with a
  `.png` name. Verification: `bash scripts/test/dex-cnt-operational-evidence-test.sh`.
- [x] Harden observatory screenshot evidence to reject signature-only PNG fakes:
  `scripts/dex-cnt-operational-evidence.sh` now requires a complete PNG structure with an initial
  `IHDR`, positive dimensions, and an `IEND` chunk before recording screenshot bytes, SHA-256, width,
  and height. Regression coverage keeps the valid screenshot path positive and rejects a PNG-signature
  artifact with no `IHDR`. This strengthens future deploy evidence only; it does not claim a new
  public deploy.
- [x] Harden public status/coverage deploy evidence against protocol-set drift:
  `scripts/dex-cnt-operational-evidence.sh` now requires `/v1/status.implemented_dexes` to match the
  `/v1/dex/coverage.implemented_dexes` set and records the status protocol set in the evidence
  bundle. Regression coverage rejects stale status metadata that omits a protocol present in coverage.
  This strengthens future Worker/static deploy evidence only; it does not claim a new deploy.
- [x] Harden synthetic pending-order evidence without claiming live mainnet proof:
  `scripts/pending-order-local-evidence.sh` now requires separate decoded intents on both pending and
  filled JSONL posts and on both pending and filled SSE data frames. Regression coverage rejects a
  filled post without intent and a missing filled stream frame.
- [x] Harden pending-order Worker routing against body/query network drift without claiming live
  mainnet proof: `cloud/sentry-api-cf/src/worker.ts` now parses pending-order POST bodies before
  choosing the per-network Durable Object and rejects `/v1/stream/pending-order?network=...` requests
  whose body `network` disagrees with the query. Regression coverage proves mismatches return `400`
  without routing to the fake DO; the DO keeps its own network check as defense-in-depth.
- [x] Harden synthetic pending/filled evidence against cross-network correlation without claiming live
  mainnet proof: `scripts/pending-order-local-evidence.sh` now includes `network` in pending/filled
  identity checks, requires all pending-order posts and stream frames to match the single
  `tx-body-seen.jsonl` network, and rejects mixed-network body evidence. Regression coverage covers
  mismatched post networks, frame networks, and tx-body networks; `PendingDexOrderPushSinkTest` proves
  a `preview` spending body does not fill a `mainnet` pending order.
- [x] Harden pending-order sink false-positive coverage without claiming live mainnet proof:
  `PendingDexOrderPushSinkTest` now rejects fetched bodies whose computed tx id disagrees with the
  `TxBodySeen` announcement and proves duplicate sightings of the same decoded order produce only one
  pending-order stream post.
- [x] Harden pending-order sink out-of-order fetch reconciliation without claiming live mainnet proof:
  `PendingDexOrderPushSink` now keeps a bounded consumed-input memory, so if a spending tx body is
  fetched before the order body, the later decoded order emits both pending and filled stream posts
  instead of staying falsely open.
- [x] Harden synthetic pending-order evidence artifact accounting without claiming live mainnet proof:
  `scripts/pending-order-local-evidence.sh` now requires exactly two tx-body events, exactly two
  successful coordinator body fetches, summary `coordinator_fetches=2`/`pending_order_posts=2`,
  exactly two JSONL posts, and exactly two `pending_order` SSE frames. Regression coverage rejects
  stale fetch counts, duplicated posts, and duplicated frames.
- [x] Harden synthetic pending-order body-fetch correlation without claiming live mainnet proof:
  `scripts/pending-order-local-evidence.sh` now proves every `tx-body-seen.jsonl` transaction id has
  a matching successful `/v1/bodies/<network>/tx/<tx_id>` coordinator fetch. Regression coverage
  rejects a two-fetch artifact whose second fetch points at the wrong tx id.
- [x] Harden synthetic pending/filled local evidence raw-object and order-identity correlation without
  claiming live mainnet proof: `scripts/pending-order-local-evidence.sh` now rejects missing or
  mismatched `raw_object_key` values in `tx-body-seen.jsonl`, derives coordinator fetch expectations
  from those raw keys, and requires the pending and filled JSONL posts plus SSE frames to reference
  the same `dex`/`tx_id`/`output_index` order. Regression coverage rejects missing raw keys,
  mismatched raw keys, mismatched pending/filled posts, and mismatched stream frames.
- [x] Harden synthetic pending/filled stream-frame payload correlation without claiming live mainnet
  proof: `scripts/pending-order-local-evidence.sh` now compares the canonical JSON payloads in
  `pending-order-posts.jsonl` against the corresponding `stream-frames.txt` pending and filled
  `pending_order` frames, so a frame cannot drift in coin, intent, or any other event field while
  keeping the same order key. Regression coverage rejects pending frame payload drift and filled
  intent drift.
- [x] Harden local GeniusYield order-book config/reference context checks without claiming public
  coverage: `GeniusYieldOrderBookFillDecoderTest` now proves synthetic fill rows fail closed when
  config/reference UTxOs are spent as normal inputs instead of supplied as reference inputs, when the
  config datum is malformed, or when the reference input does not use the pinned GeniusYield reference
  credential. Real GY order vectors and production evidence remain unchecked below.
- [x] Harden local GeniusYield config-reference NFT boundaries without claiming public coverage:
  synthetic V1/V1.1 config references must now carry the exact version-specific singleton ref NFT
  before `GeniusYieldOrderBookFillDecoder` accepts the config datum. Tests cover accepted V1 and V1.1
  contexts plus missing, wrong-policy, wrong-name, non-unit, and cross-version ref NFT negatives.
  Real GeniusYield order vectors, export/load, public routes, and UI evidence remain unchecked below.
- [x] Harden future DEX label evidence against decoded-label drift without claiming new public
  protocol coverage: `scripts/dex-pair-label-audit.sh` and `scripts/cip26-public-evidence.sh` now
  fail closed when a row exposes decoded `asset_a_label`/`asset_b_label` values but `pair_label`
  contains a different decoded side. Regression fixtures reject stale `PAW/MIN` and `ADA/WRT`
  pair labels while the current public mainnet evidence still passes.
- [x] Harden required-DEX label evidence against global-only false positives without claiming new
  protocol coverage: the DEX pair-label audit now distinguishes aggregate `dex_samples` from
  filtered-route `required_dex_samples`, so `--require-dex=WINGRIDERS_V2` fails if the global routes show
  WingRiders rows but the filtered WingRiders routes are empty.
- [x] Harden recurring production evidence for pure order-book DEXes without claiming public
  MuesliSwap/GeniusYield coverage: public evidence now has `--require-orderbook-dex=<DEX>`, and the
  operational wrapper requires matching ClickHouse `dex_orderbook_fill` protocol rows, public
  coverage, filtered `/v1/dex/orderbook/fills` rows, archived artifacts, and label-audit samples
  before a future order-book-only backfill can be accepted.
- [ ] Future DEX label quality remains a release gate after every new protocol load. Required evidence
  must include protocol-specific route checks such as `scripts/cip26-public-evidence.sh
  --require-dex=<DEX>` and `scripts/dex-cnt-operational-evidence.sh --require-dex=<DEX>`, with raw pair
  fragments, nameless policies, pool-NFT labels, and CIP-67/CIP-68-prefixed names classified and fixed or
  explicitly shortened.
- [x] Harden local CIP-26 public evidence detail-drift fixtures: `scripts/cip26-public-evidence.sh`
  now compares `/v1/cnt/tokens` versus `/v1/cnt/token` supply, holder count, first-mint slot,
  decimals, and registry metadata for the HOSKY sample, and regression coverage rejects supply,
  decimals, and name drift.
- [x] Harden CIP-26 registry parsing against malformed `decimals` values before future CNT reloads:
  `Cip26Registry` now rejects fractional, decimal-form, negative, out-of-range, and string decimals
  instead of silently truncating them. Regression coverage keeps absent decimals tolerated but present
  malformed decimals fail-closed.
- [x] Harden local future-protocol DEX label evidence-script fixtures:
  `scripts/test/dex-pair-label-audit-test.sh` now rejects raw side labels from pools, pairs,
  optional volume side labels, sampled trades, and order-book fills, and proves both shortened raw
  hex and shortened raw fingerprint fallbacks remain explicitly accepted and counted. Public DEX
  label quality remains a release gate for every future protocol load.
- [x] Harden DEX/CNT label evidence against medium-length raw hex fragments:
  `dex-pair-label-audit`, `cip26-public-evidence`, and `cnt-label-audit` now reject bare 17-31
  character hex labels instead of treating them as decoded text, with regression coverage for DEX
  pair labels and CNT primary labels while preserving explicit shortened raw fallbacks.
- [x] Harden public label-audit evidence against cross-network rows:
  `scripts/cnt-label-audit.sh` and `scripts/dex-pair-label-audit.sh` now fail closed when any sampled
  row carries a `network` field that differs from the requested network. Regression coverage rejects
  wrong-network CNT leaderboard/detail rows plus wrong-network DEX pool, sampled trade, and
  order-book-fill rows, so preview data cannot satisfy mainnet label evidence.
- [ ] CNT/CIP-26 registry health remains a recurring production gate. Every CNT refresh must prove the
  registry mirror source, `--cip26-dir`, non-zero `cip26_rows`, staged ClickHouse promotion,
  HOSKY/top-CNT display quality, public `/v1/cnt/*` responses, and dashboard rendering.
- [x] Harden reused CIP-26 mirror provenance for the CNT reload path:
  `scripts/cip26-cnt-reload.sh --skip-registry-refresh` now requires
  `<registry-mirror>/source.properties`, a non-empty `commit`, positive `mapping_count`, exact
  `cip26_dir`, and a matching actual `*.json` mapping count before starting the export. Regression
  coverage rejects missing source metadata, stale counts, and wrong `cip26_dir`; the reload smoke fake
  API also serves `/v1/dex/volume` so public evidence stays route-complete. Verification:
  `bash scripts/test/cip26-registry-refresh-test.sh` and
  `bash scripts/test/cip26-cnt-reload-test.sh`.
- [x] Harden CNT-only CIP-26 reload side-effect checks for the order-book table: the operator wrapper
  now rejects unexpected `dex_orderbook_fill.jsonl(.tmp)` artifacts alongside pool/swap artifacts, so
  a metadata-only refresh cannot silently rewrite future order-book fill exports. Regression coverage
  adds a fake exporter mode that writes `dex_orderbook_fill.jsonl` and must fail closed.
- [x] Harden public CIP-26 route evidence for `/v1/cnt/token`: `scripts/cip26-public-evidence.sh`
  now proves the mainnet HOSKY sample is registry-labelled on both `/v1/cnt/tokens` and the
  corresponding token-detail route, and fails closed if the detail row is missing or diverges from
  the leaderboard label/metadata.
- [x] Harden operational DEX/CNT evidence archiving for `/v1/cnt/token`:
  `scripts/dex-cnt-operational-evidence.sh` now writes `public-cnt-token.json`, records the detail
  row count and fingerprint in `evidence.properties`, and fails closed if the detail route is not an
  array, is empty, or diverges from the sampled `/v1/cnt/tokens` row. Verification:
  `bash scripts/test/dex-cnt-operational-evidence-test.sh`.
- [x] Harden CNT/CIP-26 label audit duplicate-row detection without claiming a new production reload:
  `scripts/cnt-label-audit.sh` now fails closed when the sampled `/v1/cnt/tokens` route contains a
  duplicate token identity or when a sampled `/v1/cnt/token` detail route returns multiple rows for a
  leaderboard asset. Regression coverage rejects duplicate leaderboard and duplicate detail fixtures,
  while the current public mainnet audit remains green.
- [x] Harden CNT/CIP-26 registry-health checks against whitespace-only metadata without claiming a new
  production reload: `scripts/cip26-cnt-reload.sh` now parses `cnt_asset.jsonl` as JSON and trims
  `ticker`/`name` before counting registry rows, the staged ClickHouse guard uses trimmed
  `ticker`/`name`, and `scripts/cip26-public-evidence.sh` applies the same trim-aware metadata
  predicate. Regression coverage rejects whitespace-only export rows and whitespace-only public route
  rows while preserving the existing positive reload/evidence paths.
- [x] Harden the broader DEX/CNT operational evidence bundle against whitespace-only CIP-26 metadata
  without claiming a new production reload: `scripts/dex-cnt-operational-evidence.sh` now counts
  `cnt_cip26_rows` with trimmed `ticker`/`name`, and the fake ClickHouse regression requires the
  generated query to include that trim-aware predicate. The recurring production reload gate remains
  open until each real CNT refresh proves mirror source, `--cip26-dir`, staged promotion, public routes,
  and dashboard rendering.
- [x] Harden CNT label-audit route evidence for required count fields without claiming a new production
  reload: `scripts/cnt-label-audit.sh` now fails closed when sampled `/v1/cnt/tokens` or
  `/v1/cnt/token` rows omit `holder_count` or `first_mint_slot`, in addition to the existing integer
  validation. Regression coverage rejects missing holder-count and missing first-mint-slot fixtures.
- [ ] Deterministic mainnet mempool body capture remains open until the sentry-fleet or
  controlled-node feed archives captured bodies, body timestamps, decoded DEX intents,
  consumed-output reconciliation, stream frames, and browser evidence.
- [x] Local pending-order evidence now proves fetched body bytes before it can support the
  deterministic mempool proof: `PendingOrderEvidenceMain` archives `bodies/<network>/<tx_id>.cbor`,
  records positive `body_bytes` plus 64-hex `body_sha256` for each coordinator
  `/v1/bodies/<network>/tx/<tx_id>` fetch, and `scripts/pending-order-local-evidence.sh` validates the
  body artifact size/digest against every announced `tx-body-seen` row. Regression coverage rejects
  missing body files, zero byte counts, missing digests, and digest mismatches. Verification:
  `bash scripts/test/pending-order-local-evidence-test.sh`,
  `nix develop --accept-flake-config -c bash scripts/pending-order-local-evidence.sh
  --run-id=body_digest_e2e --out-dir=/tmp/pending-order-evidence-wrapper`, and
  `nix develop --accept-flake-config -c gradle :sentry-ingest:test --tests
  com.zw3rk.bean.sentry.ingest.PendingDexOrderPushSinkTest --rerun-tasks`.
- [x] Local pending-order evidence now proves timestamp provenance before it can support the deterministic
  mempool proof: `tx-body-seen.jsonl` rows carry parseable UTC `observed_at`, coordinator body fetch rows
  carry parseable UTC `fetched_at`, and the wrapper rejects missing or malformed timestamps while keeping
  the existing byte/digest/network/order-correlation checks intact. Verification:
  `bash scripts/test/pending-order-local-evidence-test.sh` and
  `nix develop --accept-flake-config -c bash scripts/pending-order-local-evidence.sh
  --run-id=timestamp_e2e --out-dir=/tmp/pending-order-evidence-timestamp`.
- [x] Local pending-order stream overlays now carry capture-time freshness without closing live mainnet
  proof: `PendingDexOrderPushSink` passes `SentryEvent.observedAtUnixNanos` through
  `PendingOrders.eventJson(...)` as `last_seen`, filled events use the spending-body timestamp, the
  Worker validates optional UTC `last_seen`, the observatory mempool overlay prefers it over browser
  receipt time, and `scripts/pending-order-local-evidence.sh` rejects missing/drifted overlay
  timestamps. Verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.PendingOrdersTest --rerun-tasks`,
  `nix develop --accept-flake-config -c gradle :sentry-ingest:test --tests
  com.zw3rk.bean.sentry.ingest.PendingDexOrderPushSinkTest --rerun-tasks`,
  `cd cloud/sentry-api-cf && npm test`, and
  `nix develop --accept-flake-config -c bash scripts/pending-order-local-evidence.sh
  --run-id=timestamp_payload_e2e --out-dir=/tmp/pending-order-evidence-timestamp-payload`.
- [x] Local pending-order UI replay acceptance is covered without closing live mainnet proof:
  the observatory now uses pure `updatePendingOrderOverlay(...)` and `renderMempoolPanelHtml(...)`
  helpers for the same mempool table that renders stream overlays; tests replay synthetic pending and
  filled events, reject cross-network overlay input, prove filled events replace the matching
  `tx_id#output_index`, preserve newest-first overlay ordering ahead of ordinary mempool rows, and
  assert decoded intent/body-status text. Verification: `cd cloud/sentry-api-cf && npm test`.
- [x] The 2026-06-29 Worker/static deploy for local pending-order UI replay is complete without
  closing any new public DEX rows: Worker version `0.1.0+1dc03aa60ec8` from git
  `1dc03aa60ec8b89395fd15cdb96cd5a466dd1019` was live at that checkpoint, `/v1/status` and
  `/v1/dex/coverage` agreed on `implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2`
  and `public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`, public CIP-26/DEX/CNT label evidence
  passed, and artifacts are archived in
  [2026-06-29-sentry-api-ui-replay-deploy.md](../reports/2026-06-29-sentry-api-ui-replay-deploy.md).
- [ ] Live pending/filled DEX order proof remains open until real mainnet inbound traffic produces at
  least one decoded pending order and one consumed-output filled/reconciled event with public stream and
  UI evidence.
- [ ] Future Worker/static deploy and DEX/CNT reload evidence remains recurring: every deploy or reload
  must archive route counts, decoded labels, `/v1/dex/coverage` including `public_row_dexes`,
  top-CNT registry rows, `/v1/status` including `public_row_dexes`, and UI evidence before it is
  accepted as healthy.
- [ ] Linear branch integration remains open. Update from `master` only by rebase or fast-forward and do
  not create or accept a merge commit.

### Current open-only missing-item todo sync (2026-06-29)

This is the current user-facing missing-item ledger after the latest "track all of these missing items"
follow-up. Keep unchecked entries open until the named public implementation, evidence, deployment, or
integration gate is actually complete.

- [x] The original UI polish reports are closed and should not be reopened without a new regression:
  wider `ON THE SPINE` block detail panel, multi-line output values with shortened long asset labels,
  known-mempool relative timestamp/body-availability copy, quarantined-validator description/alignment,
  deep-validator wording, public `/v1/dex/*` URL notes, current SundaeSwap V3 visibility, and current
  top-CNT `HOSKY`/CIP-26 evidence.
- [ ] Public DEX protocol breadth beyond the current production set remains open. Rows beyond
  `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`, and WingRiders V2 constant-product coverage require
  source-pinned identifiers, golden vectors, decoder/export support, ClickHouse load, Worker/static
  deploy, `/v1/dex/coverage`, route evidence, decoded-label evidence, and dashboard evidence before
  users should expect them publicly.
- [x] Current public-row DEX tracking is explicit: the accepted public route-row set is
  `public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2`. Evidence gates now fail if
  `implemented_dexes` and `public_row_dexes` meanings drift or if a future required protocol is not
  present in `public_row_dexes`.
- [x] WingRiders V2 constant-product public coverage is closed for the current load: guarded
  production export/load, required-DEX public evidence, dashboard/Worker evidence, and row-count
  artifacts are archived in the accepted operator bundle. Keep newly discovered variants and recurring
  reload evidence as future gates.
- [x] WingRiders local native-offer companion-ADA hardening is complete without closing public coverage:
  native-token swap requests require exactly the pinned oil plus batcher-fee coin amount, while
  underpaid, overpaid, missing/zero native offer, and extra-native-value cases fail closed.
- [x] WingRiders committed add-liquidity and withdraw-liquidity external oracle evidence is pinned
  without closing public coverage: the official WingRiders GraphQL response verifies request refs,
  output tx hashes, token deposits, minimum/received LP shares, withdraw minimums, received ADA/WRT,
  issued-share delta, and post-transition pool states with the known `qtyPoolA + 3000000`
  normalization caveat. The live endpoint has no transaction/UTxO/slot cursor for historical
  interactions, so this remains pinned JSON evidence rather than a live-query dependency.
- [x] WingRiders real treasury/reward vectors are pinned without closing public coverage: real
  mainnet ADA/WRT treasury extraction zeroes protocol treasury while adjusted reserves stay
  unchanged, and real staking rewards produce a one-sided ADA reserve increase that still emits no
  swap. The official WingRiders GraphQL rows are pinned as offline oracle evidence.
- [x] SundaeSwap V3 bounded official app/API oracle comparison is pinned without closing broader
  golden-vector gaps: the official Sundae GraphQL response for the ADA/RobertKennedy pool confirms
  current V3 fees/reserves/asset identity and the consumed order's spent transaction hash. A first
  historical gross-output row and first Deposit/Withdrawal pool spends are now pinned, while fuller
  fee/payout oracle rows, remaining non-swap pool-spend variants, and `Record` orders remain open.
- [x] SundaeSwap V3 fixture inventory is executable: `fixture-inventory.tsv` and
  `SundaeSwapV3FixtureInventoryTest` require every pinned pool/order/scoop/pool-spend/oracle
  resource to exist and keep `Record` orders, remaining non-swap pool-spend variants, full oracle
  fee/payout breakdowns, and additional order-address variants visibly open until real fixtures land.
- [ ] MuesliSwap AMM public coverage remains open until the real `OneSideDeposit` vector, external
  oracle/app comparison, production backfill/load, `/v1/dex/coverage`, and dashboard evidence pass.
- [ ] MuesliSwap and GeniusYield order-book public coverage remains open until real fill/cancel/payout/
  redeemer vectors, pending-order candidates, export/load, order-book routes, label evidence, and UI
  evidence pass for each claimed protocol.
- [x] MuesliSwap legacy V1 open-order datum seed is pinned without closing order-book public coverage:
  Koios `datum_info` resolves the live `2adf8b97...#0` V1 order datum, and
  `MuesliSwapFixtureSeedTest` proves its hash plus source-documented `OrderDatum`/`Order` constructor
  shape. Real fill/cancel/redeemer/payout vectors remain open.
- [ ] Splash/Spectrum public coverage remains open until source-pinned or accepted inferred
  deployed-script policy, broader pool and swap/non-swap/pending-order golden vectors, registration,
  backfill/load, label audits, `/v1/dex/coverage`, and dashboard evidence are complete. Bounded
  consumed-order evidence exists in
  [Splash/Spectrum bounded consumed-order audit](../reports/cnt-dex-ops/splash-spectrum-bounded/README.md), but it does
  not claim public coverage.
- [ ] VyFinance public coverage remains open until primary deployed-contract sources, validator hashes,
  audit appendix/hash list, golden vectors, decoder implementation, backfill/load, route evidence, and UI
  evidence are available.
- [ ] Future DEX pair-label quality remains a release gate for every new protocol load. Raw pair
  fragments such as `7ccb5f1c63/be18c25cdb`, pool-NFT labels, CIP-67/CIP-68 prefixes, nameless policies,
  and stale decoded pair labels must be classified and fixed or explicitly shortened before the protocol
  is marked public.
- [ ] CNT/CIP-26 registry health remains a recurring production gate. Every CNT refresh must prove the
  Box B registry mirror/source commit, exporter `--cip26-dir`, non-zero trimmed `cip26_rows`, staged
  ClickHouse promotion, public `/v1/cnt/*` evidence, top-CNT label quality, and dashboard rendering.
- [x] Local CNT/CIP-26 route evidence now requires holder-count and first-mint-slot fields:
  `cnt-label-audit` rejects missing fields before a future CNT reload can satisfy the public evidence
  gate with incomplete top-token rows.
- [ ] Deterministic mainnet mempool body capture remains open until the controlled-node path archives
  real captured body bytes/digests, body timestamps, decoded DEX intents, consumed-output reconciliation,
  stream frames, and browser evidence.
- [x] Local pending-order stream-frame provenance is complete without closing the mainnet gate:
  `PendingOrderEvidenceMain` now opens a local `/v1/stream?network=mainnet` SSE subscriber before the
  synthetic sink pushes pending/filled events, writes `stream-frames.txt` from captured SSE bytes, and
  records `stream_source=local_sse` plus `stream_frames=2`. Java, wrapper, replay, and Worker tests
  cover the positive path plus missing/wrong provenance and stream payload negatives.
- [x] Local pending-order timestamp provenance is complete without closing the mainnet gate:
  synthetic evidence requires UTC `observed_at` and `fetched_at` timestamps for announced and fetched
  bodies, so future controlled-node evidence cannot satisfy the wrapper with timestamp-free artifacts.
- [x] Local pending-order overlay freshness is complete without closing the mainnet gate:
  pending/filled `pending_order` stream payloads now carry UTC `last_seen` values from the captured
  body events, the browser renders that stream timestamp, and local evidence rejects missing or drifted
  overlay timestamps.
- [x] Local pending-order UI replay acceptance is complete without closing the mainnet gate:
  the browser-facing mempool table renderer is now a pure tested helper, and synthetic replay tests
  cover pending-to-filled replacement, active-network filtering, decoded intent text, row order, and
  ordinary mempool body-status rows.
- [x] Local generated-evidence replay acceptance is complete without closing the mainnet gate:
  `pending-order-evidence-replay.test.ts` replays a `scripts/pending-order-local-evidence.sh` bundle
  through the same public mempool panel renderer, proving the filled event replaces the pending row,
  decoded intent and stream timestamp render correctly, and body-captured rows stay visible. The
  existing wrapper test now runs this replay gate against its generated evidence directory and covers
  missing/drifted stream-frame payload negatives.
- [x] The 2026-06-29 Worker/static deploy evidence is archived for the pending-order UI replay bundle:
  `0.1.0+1dc03aa60ec8` was public at that checkpoint, status/coverage protocol sets agreed, DEX/CNT
  label evidence passed, and WingRiders was correctly absent from `public_row_dexes` before the later
  accepted WingRiders V2 operator bundle.
- [x] Public DEX/CNT route recheck is archived without closing recurring gates:
  [Public DEX/CNT route recheck - 2026-06-29](../reports/2026-06-29-public-dex-cnt-recheck.md)
  confirms `/v1/status` and `/v1/dex/coverage` agreed at that checkpoint on
  `implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2` and
  `public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`; public DEX pair-label, CNT label, and
  CIP-26/order-detail evidence scripts passed. The later accepted operator bundle supersedes the
  WingRiders production-coverage gate; future protocol coverage, recurring CNT/CIP-26 reload health,
  deterministic mempool proof, live pending/filled proof, and linear-only landing remain unchecked
  below.
- [x] Worker pending-order/mempool boundary regression coverage is now explicit:
  `worker-pending-order.test.ts` covers malformed pending-order JSON, structurally invalid
  pending-order payloads, and `/v1/mempool?network=MAINNET` bad-network rejection without hitting
  ClickHouse. This closes the local Worker test gap only; deterministic mainnet mempool and live
  pending/filled proof remain open below.
- [x] Latest "track all missing items" follow-up is audited here: no user-facing miss from the current
  thread is tracked only in chat. Remaining unchecked items stay explicit below as public DEX breadth,
  per-protocol production coverage, recurring DEX/CNT label and CIP-26 health, deterministic mempool
  bodies, live pending/filled proof, deploy/reload evidence, and linear-only branch integration.
- [ ] Live pending/filled DEX order proof remains open until real mainnet inbound traffic produces at
  least one decoded pending order and one consumed-output filled/reconciled event with public stream and
  UI evidence.
- [ ] Future Worker/static deploy and DEX/CNT reload evidence remains recurring. Every deploy or reload
  must archive `/v1/status`, route counts, decoded labels, `/v1/dex/coverage`, top-CNT registry rows, and
  UI evidence before it is accepted as healthy.
- [x] Linear branch refresh from `master` is current as of 2026-06-29: the branch was rebased onto
  local `master`, and `master..HEAD` has no merge commits.
- [ ] Final branch landing remains open. Land only by fast-forward; do not create or accept a merge
  commit.

### Parallel remaining-work split (2026-06-29)

This is the current discrete task split after the parallel-agent audit. Keep this section as the
operator-facing checklist for what can still move locally versus what is blocked on production access or
new external evidence.

- [x] Finish and commit the in-progress WingRiders treasury/reward fixture slice:
  `8fe5d92bb test: pin wingriders treasury reward vectors` adds real ADA/WRT treasury extraction and
  staking-reward pool/request/scoop fixtures, pins official GraphQL rows, and keeps public coverage
  gated on production backfill/load evidence.
- [x] Reconcile the read-only parallel-agent audit into the todo ledger: protocol gaps, ops/evidence
  gates, UI/mempool proof gates, and linear-history landing are now represented as discrete tasks
  below instead of living only in chat.
- [x] Local worker slice: harden MuesliSwap order-book V1 datum-shape parsing with the real
  `order-v1-cardogeo-2adf.properties` seed. Required acceptance: positive source-shaped
  `OrderDatum = Constr(0, [Order])` / `Order = Constr(0, [creator, buyPolicy, buyTokenName,
  buyAmount])` parsing, malformed/wrong-shape fail-closed tests, focused Gradle verification, and no
  public order-book coverage claim. Completed by making the fill decoder accept only the documented
  nested V1 datum shape, adding the real Cardogeo seed-backed local fill regression, and rejecting the
  old flat synthetic shape plus malformed source-shaped datums.
- [x] Local worker slice: add repeatable SundaeSwap V3 order-audit tooling before spending more
  operator time looking for the remaining `Record` fixture. `SundaeSwapV3OrderAuditMain` and
  `:bean-index:sundaeV3OrderAudit` now scan off-heap order-script outputs, write JSON examples, and
  fail closed on requested `Record`/spent/address-variant evidence after archiving the artifact.
- [x] Active worker slice: pin the real MuesliSwap V1 `FullMatch` order-book fill candidate from tx
  `c15cae1ad6b31018e3eb3de4865dea727034cd2cb5c6dd0d740c9e56bcbed04d`, add durable datums/redeemers/
  payouts, prove the local decoder/export path with a positive test, add any needed fail-closed
  coverage, and keep public order-book coverage/backfill unchecked.
- [x] Active worker slice: advance Minswap V2 positive pending-intent context evidence. If a real
  order plus trusted pool-pair context can be pinned, add the positive fixture/test; otherwise harden
  the executable no-guess guard and write the concrete acquisition command while keeping decoded
  intent public evidence unchecked.
- [x] Active worker slice: harden `MuesliSwapAmmOneSideDepositAudit` output so the eventual mainnet
  LSM run returns bounded candidate refs/datum hashes/redeemer step examples, not only aggregate
  counts. This does not close Muesli AMM public coverage without a real vector or full-index evidence.
- [x] Read-only Sundae public-source slice: public Koios current order UTxOs and recent credential
  transactions still found no `Record` datum, with Koios capped at 1000 rows and the Sundae GraphQL
  order union not exposing `Record`. `Record` evidence therefore remains blocked on an uncapped
  historical index, db-sync/Kupo/Koios mirror, or Sundae backend export.
- [x] Active worker slice: pin newly found SundaeSwap V3 non-swap pool-spend candidates and the
  official RobertKennedy historical received-output oracle row. Acceptance: durable fixtures or
  oracle resources, focused tests proving non-swap pool spends stay out of swap rows and official
  received output matches the existing scoop, fixture inventory/lode updates, while `Record` and
  broader oracle coverage remain open if no further evidence is added.
- [x] Active worker slice `Mencius the 3rd` (`019f1284-c99d-7171-befc-66f955a7ddce`): wire the
  Minswap V2 trusted LP-asset-to-pool-pair resolver into the pending-order path. Acceptance: positive
  intent decode with a current unambiguous pool-pair context, missing/ambiguous/stale/hash-only
  context remains fail-closed with order visibility, focused Gradle tests pass, and no production
  coverage claim is made without live evidence. Completed by
  `3797bb6df Decode Minswap V2 pending intents with trusted pool context`; verification:
  `nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test --tests
  com.zw3rk.bean.index.dex.MinswapV2PendingOrderContextTest --tests
  com.zw3rk.bean.index.dex.PendingOrderDetectorTest --tests
  com.zw3rk.bean.index.dex.MinswapPoolDecoderTest --rerun-tasks`.
- [x] Active worker slice `Mendel the 3rd` (`019f1284-ca40-7fb3-834f-d729a7baaffb`): harden
  `scripts/pending-order-local-evidence.sh` so deterministic mempool proof requirements for captured
  body bytes, digests, timestamps/last-seen age, body-route evidence, stream frames, and public
  browser evidence are executable and covered by the script test. Completed by
  `a5091c64c test(mempool): record pending evidence ages`; verification:
  `scripts/test/pending-order-local-evidence-test.sh`.
- [x] Active worker slice `Tesla the 3rd` (`019f1284-cae9-7703-801a-f9e1e00d8b3f`): harden
  `scripts/cip26-public-evidence.sh` against top-CNT/raw-asset-label regressions so future registry
  refreshes fail closed when public rows leak asset fingerprints, raw hex fragments, or other
  placeholder labels despite registry or printable asset-name metadata. Completed by
  `ef3e2609d Harden public CNT label evidence`; verification:
  `scripts/test/cip26-public-evidence-test.sh`.
- [x] Active worker slice `Boole the 3rd` (`019f1284-cbc8-79d0-b69f-5248717f3af9`): harden
  `scripts/wingriders-v2-backfill-load.sh` and its dry-run test so future operators cannot mark
  WingRiders public coverage complete without WingRiders-specific filtered rows and public
  route/coverage evidence. Completed by
  `1ead3b99d Harden WingRiders public coverage guard`; verification:
  `scripts/test/wingriders-v2-backfill-load-test.sh`.
- [x] Read-only explorer slice `Locke the 3rd` (`019f1284-cc7b-7a53-aa4d-184d15458e2f`): prepare the
  next Splash/Spectrum and VyFinance blocker batch, separating local-codeable worker tasks from items
  that remain blocked on primary deployed-script/operator evidence. The audit inspected the
  Splash/Spectrum and VyFinance research docs, provisional reports, decoder tests, and fixture seeds;
  the resulting concrete next tasks are recorded immediately below.
- [x] Local worker slice: add Splash/Spectrum local-only fixture seeds for unresolved live pool
  families `cfmm:v2`, `cfmm:v4`, `stable:v1`, and both `weighted:v1` credentials, mirroring the
  current fixture-seed style with `decoder_registered=false` and explicit unresolved source-artifact
  flags. This advances fixture inventory only and must not claim public coverage. Assigned to
  `Poincare the 3rd` (`019f128b-4e8b-7c30-98ef-99b83af8737c`). Completed by
  `48238831d Add unresolved Splash Spectrum fixture seeds`; verification:
  `nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test --tests
  com.zw3rk.bean.index.dex.SplashSpectrumFixtureSeedTest`.
- [x] Local worker slice: persist a settings-derived Splash/Spectrum operation manifest for
  order/beacon/material operation scripts from `spectrum.fi/settings.json`, and explicitly keep
  `depositStable`/`redeemStable` mainnet refs unresolved until corrected refs or primary evidence
  exist. Assigned to `Pasteur the 3rd` (`019f128b-4ede-7530-8494-0d01bfd2a496`). Completed by
  `0c9399d60 test: pin splash spectrum operation manifest`; verification:
  `nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test --tests
  com.zw3rk.bean.index.dex.SplashSpectrumFixtureSeedTest --rerun-tasks`.
- [x] Local worker slice: add a consumed-order audit command for Splash order credentials to locate
  spent order refs, redeemers, consumed transactions, and before/after pool context for future swap
  and non-swap vectors. Running it to completion still requires a mainnet index/operator data path.
  Completed by `6d478e649 Add Splash Spectrum consumed-order audit`; the new
  `splashSpectrumConsumedOrderAudit` Gradle task emits bounded candidate/spent order, consumed tx,
  redeemer, and pool-context locator examples and has fail-closed `--require-*` gates. Focused
  verification: `nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test --tests
  com.zw3rk.bean.index.dex.SplashSpectrumConsumedOrderAuditTest --rerun-tasks`.
- [ ] External evidence slice: obtain Splash/Spectrum source-to-deployed closure for `cfmm:v2`,
  `cfmm:v4`, `stable:v1`, both `weighted:v1` credentials, and the authoritative instant/order/beacon
  artifact choice from primary source or a signed operator manifest. The 2026-06-29 parallel authority
  recheck updated live refs but found no closing source/deployment evidence. The later
  [DEX source-authority recheck](../reports/2026-06-29-source-authority-recheck.md) archives current
  source snapshots and refreshes stale local locator refs without closing this gate.
- [ ] External evidence slice: obtain one authoritative VyFinance artifact before decoder/registry
  work: public contract source with reproducible deployed hashes, audit appendix/hash list, official
  static deployed-hash list, or signed operator manifest. The 2026-06-29 parallel authority recheck
  found none and keeps public registration blocked. The later
  [DEX source-authority recheck](../reports/2026-06-29-source-authority-recheck.md) archives current
  docs/GitHub/app/API snapshots without closing this gate.
- [x] Local worker slice: optionally add one more provisional VyFinance seed, such as the current
  ADA/USDA first `/lp` row, to broaden datum-shape evidence while keeping all authority flags false
  and public coverage unchecked. Assigned to `Peirce the 3rd`
  (`019f128b-4f8c-7932-adc1-73caabca422a`). Completed by
  `0fd455f08 test: add vyfinance provisional ada usda seed`; verification:
  `nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test --tests
  com.zw3rk.bean.index.dex.VyFinanceFixtureSeedTest --rerun-tasks`.
- [ ] WingRiders public coverage operator slice: run `scripts/wingriders-v2-backfill-load.sh` against
  Box B mainnet ImmutableDB/index paths, promote guarded ClickHouse rows on Box A, then archive
  `scripts/dex-cnt-operational-evidence.sh --require-dex=WINGRIDERS_V2 --require-observatory-screenshot`
  output showing `WINGRIDERS_V2` in `public_row_dexes`, `/v1/dex/{pools,pairs,trades,coverage}`,
  label audits, and dashboard evidence.
- [ ] Recurring CNT/CIP-26 operator slice: every CNT refresh must use the Box B registry mirror,
  exporter `--cip26-dir`, non-zero `cip26_rows`, staged ClickHouse promotion, `/v1/cnt/tokens`,
  `/v1/cnt/token`, `cnt-label-audit`, and dashboard evidence before the top-CNT panel is accepted as
  healthy.
- [ ] Recurring Worker/static deploy evidence slice: every Worker/static deploy or DEX/CNT reload must
  archive `/v1/status`, `/v1/dex/coverage`, representative DEX/CNT route samples, decoded-label
  audits, Worker version metadata, and observatory screenshot or HTML evidence.
- [ ] Deterministic mainnet mempool operator slice: configure the controlled mainnet node feed from
  the runbook, archive captured body bytes/digests/timestamps, body-route evidence, stream frames, and
  public browser evidence. This must complete before the live pending/filled proof can close.
- [ ] Live pending/filled order proof slice: with real mainnet inbound traffic, capture at least one
  decoded pending DEX order and one consumed-output filled/reconciled event on `/v1/stream` /
  `/v1/stream/pending-order`, plus observatory evidence that the pending row is replaced by filled.
- [ ] MuesliSwap AMM public coverage remains blocked on a real `OneSideDeposit` vector or a full
  mainnet index/dbsync-equivalent scan that proves none exist in the target range; after evidence,
  add oracle/app comparison, register/backfill, and run public route/UI evidence.
- [ ] MuesliSwap and GeniusYield order-book public coverage remains blocked on real matched/cancelled
  order transactions, spent datum bytes for hash-only cases, redeemers, payouts, and external
  comparison rows. Keep synthetic/context-only decoders local until those vectors exist.
- [ ] Splash/Spectrum remains blocked on source-to-deployed-script closure or accepted inferred
  deployed-script policy for unresolved families (`cfmm:v2`, `cfmm:v4`, `stable:v1`, `weighted:v1`),
  corrected mainnet refs, live order/beacon hashes, and broader swap/non-swap transaction-context
  vectors. A bounded consumed-order transaction and before/after `cfmm:v4` context are now archived in
  [Splash/Spectrum bounded consumed-order audit](../reports/cnt-dex-ops/splash-spectrum-bounded/README.md).
- [ ] VyFinance remains blocked on primary deployed-contract source, official validator/policy hashes,
  audit appendix/hash list, or signed operator manifest. Existing mutable API/Koios rows stay
  provisional fixtures only.
- [ ] Minswap V2 production pending-intent decoding remains blocked on deploy/evidence, not on missing
  local resolver source. A real V2 order plus decoded ADA/Ethereum pool-context fixture proves the
  positive local context contract; bean-index exposes the live pool-pair snapshot/lookup routes;
  sentry-ingest has the cached HTTP resolver; Nix/config exposes the production properties; and
  missing, ambiguous, stale, or hash-only context still emits a visible pending order with empty
  intent. Do not close production decoding until a released/deployed bundle contains this code, the
  runtime points at `/dex/minswap-v2/pool-pairs`, cache freshness is verified on mainnet, and decoded
  pending plus filled/reconciled evidence is archived.
- [x] Local Minswap V2 QueryIndex resolver source is implemented without closing production proof:
  `MinswapV2QueryIndexPoolPairResolver` uses the live UTxO view (`matchesByAsset` + unspent state)
  to resolve an LP asset only when exactly one current pool UTxO can be decoded, while missing,
  spent-only, ambiguous, hash-only/unresolved, and non-Minswap assets stay fail-closed. `DexRegistry`
  now has mainnet/forNetwork overloads that carry a resolver without rebuilding the registry list.
  Focused verification: `nix develop --accept-flake-config -c gradle --no-daemon
  :bean-index:test --tests
  com.zw3rk.bean.index.dex.MinswapV2QueryIndexPoolPairResolverTest --tests
  com.zw3rk.bean.index.dex.MinswapV2PendingOrderContextTest --tests
  com.zw3rk.bean.index.dex.PendingOrderDetectorTest --tests
  com.zw3rk.bean.index.dex.DexRegistryTest --rerun-tasks`.
- [ ] Minswap V2 production deploy-package gate remains open if production consumes the flake's
  `packages.bean-sentry`: local `make sentry-release` packaging and the historical package-readiness
  preflight artifact are green as of
  [Minswap V2 package preflight and backlog audit - 2026-06-30](../reports/2026-06-30-minswap-v2-package-preflight-and-backlog-audit.md),
  while current `scripts/cnt-dex-gate-preflight.sh` exposes the unified `minswap-v2` lane rather than
  the old `minswap-v2-package` / `minswap-v2-runtime` split,
  but production still needs a published current bundle and a `flake.nix` `packages.bean-sentry`
  `version`/`hash` bump from that released tarball before relying on the NixOS module for
  resolver-equipped production ingest.
- [ ] Minswap V2 runtime deploy/evidence remains open: configure the bean-index pool-pair snapshot
  endpoint in production sentry-ingest, verify the cache is fresh on mainnet, and archive live pending
  plus filled/reconciled evidence before closing production decoding.
- [x] Bean-index Minswap V2 resolver snapshot/lookup endpoints are implemented without closing
  ingest/deploy proof: `GET /dex/minswap-v2/pool-pairs` returns a tip-tagged snapshot with
  `pair_count` and current unambiguous pool-pair rows, while
  `GET /dex/minswap-v2/pool-pair/{policy.asset_name}` returns resolver status, the index tip, and
  decoded pool-pair assets when the QueryIndex resolver is current/unambiguous. `RichHttpServerTest`
  proves the endpoints work without enabling the broader Dex API and the lookup route returns
  `MISSING` without a `pool_pair` payload for unknown LP assets. Focused verification: `nix develop
  --accept-flake-config -c gradle --no-daemon :bean-index:test --tests
  com.zw3rk.bean.index.http.RichHttpServerTest --tests
  com.zw3rk.bean.index.dex.MinswapV2QueryIndexPoolPairResolverTest --rerun-tasks`.
- [x] Minswap V2 ingest-side cached HTTP resolver is implemented without closing deploy/live proof:
  `CachedMinswapV2PoolPairResolver` refreshes `GET /dex/minswap-v2/pool-pairs` out of band into an
  atomic in-memory cache, `PendingDexOrderPushSink` injects it through the network-aware registry, and
  unset config preserves visible V2 pending orders without decoded intent. It fails closed for down,
  malformed, stale, missing, and duplicate LP-asset data, and resolver hot-path lookups do not perform
  HTTP. Completed by `0ac3f5ced Add cached Minswap V2 pool-pair resolver`; focused verification:
  `nix develop --accept-flake-config -c gradle --no-daemon :sentry-ingest:test --tests
  com.zw3rk.bean.sentry.ingest.CachedMinswapV2PoolPairResolverTest --tests
  com.zw3rk.bean.sentry.ingest.PendingDexOrderPushSinkTest --rerun-tasks`.
- [x] Minswap V2 ingest cache tip-tag regression guard is implemented without closing deploy/live
  proof: snapshots without a `tip` object, with malformed `tip.slot`, with a non-32-byte/non-hex
  `tip.hash`, or with a `pool_id` that does not match the LP asset name fail closed and do not keep
  pair context current. Focused verification: `nix develop --accept-flake-config -c gradle
  --no-daemon :sentry-ingest:test --tests
  com.zw3rk.bean.sentry.ingest.CachedMinswapV2PoolPairResolverTest --rerun-tasks`.
- [x] Harden sentry-ingest shutdown fanout for the Minswap V2 cached resolver path:
  `CompositeMetadataSink.close()` now attempts every sink close even when an earlier sink throws, so a
  preceding sink failure cannot skip the pending-order sink that owns the resolver cache thread. The
  first unchecked failure is still reported with later failures suppressed. Focused verification:
  `nix develop --accept-flake-config -c gradle --no-daemon :sentry-ingest:test --tests
  com.zw3rk.bean.sentry.ingest.MetadataSinkTest --rerun-tasks`.
- [ ] Final branch landing remains linear-only: after local slices and any operator-approved evidence
  commits, re-check `git status`, `git rev-list --left-right --count master...HEAD`, and
  `git rev-list --merges --count master..HEAD`, then land by fast-forward only.

### Next parallel-worker batch after Minswap/Splash slices (2026-06-29)

This is the current assignment plan after the second parallel backlog audit. Keep these as discrete
spawn prompts or operator handoffs; do not collapse blocked evidence gates into local-code todos.

- [x] Close the read-only backlog-audit explorer and record its output in the todo ledger: Godel the
  3rd (`019f12b7-6528-7521-b631-c92d0fe89d95`) split the remaining work into local Minswap cache
  wiring, WingRiders/CNT/deploy operator gates, deterministic mempool proof, live pending/filled
  proof, Splash/Spectrum/VyFinance external authority research, Muesli/GeniusYield real-vector
  scans, and final linear-only landing.
- [x] Local main-agent slice: expose the bean-index Minswap V2 LP-asset-to-pair snapshot surface needed
  by the ingest cache. Completed by `114148a36 Expose Minswap V2 pool-pair snapshot`; focused
  verification: `nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test --tests
  com.zw3rk.bean.index.dex.MinswapV2QueryIndexPoolPairResolverTest --tests
  com.zw3rk.bean.index.http.RichHttpServerTest --rerun-tasks` and `nix develop
  --accept-flake-config -c make docs-check`.
- [x] Active worker slice `Laplace the 3rd` (`019f12b7-4284-7872-88b6-c24c779071eb`): implement the
  sentry-ingest cached Minswap V2 HTTP resolver/config wiring against the bean-index snapshot/lookup
  surface. Completed by `0ac3f5ced Add cached Minswap V2 pool-pair resolver`; reviewed locally, with
  focused verification rerun by the main agent. The production/live-evidence gate remains unchecked.
- [x] Next unblocked code-review/integration task: Laplace's `sentry-ingest`/config/nix diff was
  reviewed, focused resolver and pending sink tests were rerun, and the cache slice is represented as
  a separate meaningful commit.
- [x] Read-only local-backlog audit `Pauli the 3rd` (`019f12cd-b045-7541-a096-b76a10c710c6`) found no
  clean unchecked local implementation item after filtering out Box A/B/Cloudflare, full-index,
  operator, recurring, and external-authority gates. The best local-enablement candidate was Minswap
  V2 ingest-cache deploy-prep hardening, which this turn advances with a tip-tag fail-closed guard.
- [x] WingRiders production coverage worker prompt is closed for the accepted V2 constant-product load:
  the operator bundle archives the guarded `scripts/wingriders-v2-backfill-load.sh` export/load,
  ClickHouse promotion counts, Worker/static coverage copy, `public_row_dexes=WINGRIDERS_V2`, and
  public route/UI evidence. Future reloads and non-constant-product variants remain separate gates.
- [ ] Recurring CNT/CIP-26 operator worker prompt is ready but blocked on production registry mirror and
  ClickHouse access: own `scripts/cip26-registry-refresh.sh`, `scripts/cip26-cnt-reload.sh`,
  `Cip26Registry`, CNT export/load, `cnt-dex-verify`, `cnt-label-audit`, and public
  `/v1/cnt/{tokens,token}` evidence for each refresh.
- [ ] Worker/static deploy evidence worker prompt is ready but should run only after a deploy/reload:
  own `cloud/sentry-api-cf/src/worker.ts`, `public/index.html`, `public/panel-format.js`,
  `scripts/sentry-api-cf-deploy.sh`, and `scripts/dex-cnt-operational-evidence.sh` until
  `/v1/status`, Worker git/deploy metadata, `/v1/dex/coverage`, representative routes, label audits,
  and screenshot/HTML evidence are archived.
- [ ] Deterministic mainnet mempool worker prompt is ready but blocked on a controlled mainnet node that
  can feed sentry inbound: own `lode/runbooks/sentry-mempool-feed.md`, `PendingDexOrderPushSink`,
  `scripts/pending-order-local-evidence.sh`, and public body/stream routes until body bytes, digests,
  timestamps, stream frames, and browser evidence are archived.
- [ ] Live pending/filled proof worker prompt is ready but blocked on deterministic mainnet mempool
  capture plus real DEX traffic: own `PendingOrderDetector`, `PendingOrders`,
  `PendingDexOrderPushSink`, Worker pending-order routes, and observatory panel evidence until one
  decoded pending order and one consumed-output filled/reconciled event are public and reconciled.
- [x] Splash/Spectrum authority-research worker prompt was executed by Bernoulli the 3rd
  (`019f12bf-9fb7-7732-8c0d-99168d156e3a`) and remains blocked on primary source/operator evidence
  or full-index consumed-order evidence. The result is recorded in
  [2026-06-29-splash-spectrum-authority-recheck.md](../reports/2026-06-29-splash-spectrum-authority-recheck.md):
  source heads and settings are unchanged, unresolved-family credentials are still live, stable refs
  still look like a mainnet/preprod settings bug, beacon evidence remains inconclusive, and a full
  mainnet off-heap audit is still required for consumed-order vectors.
- [x] VyFinance authority-research worker prompt was executed by Anscombe the 3rd
  (`019f12bf-bc2a-7ef0-be81-d9f05d6bdf52`) and remains blocked on primary deployed-contract
  evidence. The result is recorded in
  [2026-06-29-vyfinance-authority-recheck.md](../reports/2026-06-29-vyfinance-authority-recheck.md):
  public docs, GitHub/API, app version, `/lp`, audit PDF, and audit announcement still provide no
  reproducible source/hash manifest, audit appendix, official hash list, or signed operator manifest.
  Keep all provisional fixture authority flags false and do not register public coverage.
- [ ] Muesli/GeniusYield real-vector worker prompt is ready but blocked on full mainnet off-heap/LSM or
  dbsync-equivalent source: own `MuesliSwapAmmOneSideDepositAuditMain`,
  `MuesliSwapOrderBookAuditMain`, `GeniusYieldOrderBookAuditMain`, fixture resources, and research
  reports until archived scan JSON either pins real fixtures/tests or proves absence in the target
  range.

### Next backlog worker batch while Muesli waits (2026-06-29)

This is the next parallel-assignment queue after the Minswap V2 cache validation slice. Keep local
workers scoped to bounded code/test/doc ownership. Do not assign production/public-coverage closure to a
worker unless the needed Box A/Box B/Cloudflare/mainnet-index or primary-source authority is actually
available.

- [x] Active read-only backlog audit worker `Lovelace the 3rd` (`019f12d9-923b-7263-a9c2-2b62c6755d1d`):
  re-scan the current lode todo set for any remaining bounded local implementation or regression-test
  task after excluding Box A/B operator work, Cloudflare deploys, full-mainnet-index scans, recurring
  production gates, and external source-authority blockers. Acceptance: either return a concrete
  non-overlapping local task list with file/test ownership, or confirm that no clean local task remains.
  Result: no remaining unchecked backlog item qualifies as bounded local implementation/test-hardening
  under those exclusions; the next usable worker queue is external/operator-gated.
- [x] If Lovelace finds a bounded local task, assign it as a worker-owned implementation slice with a
  disjoint write set, focused +/- regression tests, lode todo updates, local verification, review, and a
  meaningful commit before taking another local slice. Not applicable after the audit result above.
- [x] If Lovelace confirms no bounded local task remains, keep the next batch as handoff-ready external
  worker prompts only: WingRiders production backfill/load/evidence, CNT/CIP-26 refresh evidence,
  Worker/static deploy evidence, deterministic mainnet mempool proof, live pending/filled proof,
  Muesli/GeniusYield real-vector index scans, Splash/Spectrum authority/consumed-order evidence, and
  VyFinance deployed-contract authority.
- [ ] Minswap V2 production pending-intent worker prompt is ready but remains blocked on runtime
  configuration and live evidence: configure `sentry-ingest` with the bean-index
  `/dex/minswap-v2/pool-pairs` snapshot source, verify cache freshness on mainnet, then archive at least
  one real decoded pending intent plus consumed-output filled/reconciled event before closing the
  production decoding gate.
- [x] Local Minswap V2 pending-order evidence hardening is complete without closing production proof:
  `PendingOrderEvidenceMain` and `scripts/pending-order-local-evidence.sh` now produce and validate a
  separate `MINSWAP_V2` decoded pending-intent artifact through the cached pool-pair resolver, while
  preserving the exact Minswap V1 pending/filled consumed-output reconciliation proof. Verification:
  `nix develop --accept-flake-config -c gradle --no-daemon :sentry-ingest:test --tests
  com.zw3rk.bean.sentry.ingest.PendingDexOrderPushSinkTest --tests
  com.zw3rk.bean.sentry.ingest.CachedMinswapV2PoolPairResolverTest --rerun-tasks`,
  `bash scripts/test/pending-order-local-evidence-test.sh`, and
  `nix develop --accept-flake-config -c bash scripts/pending-order-local-evidence.sh
  --run-id=minswap-v2-local --out-dir=/tmp/bean-pending-order-minswap-v2-local`.
- [x] Local Minswap V2 NixOS module option rendering is guarded without closing production proof:
  `scripts/test/bean-sentry-module-test.sh` evaluates `nix/bean-sentry-module.nix` with a fake
  `bean-sentry` package and proves `services.bean-sentry.ingest.minswapV2PoolPairsUrl`,
  `minswapV2PoolPairsRefreshMillis`, and `minswapV2PoolPairsStaleMillis` render into
  `SENTRY_INGEST_OPTS`; the default empty URL stays omitted. The regression is wired into
  `make lint`. Production still needs the released bundle, deployed config, cache freshness, and live
  decoded pending plus filled/reconciled evidence.
- [ ] Full-index protocol-discovery worker prompts are ready but blocked on a complete mainnet index:
  run `sundaeV3OrderAudit`, `muesliAmmOneSideDepositAudit`, `muesliOrderBookAudit`,
  `geniusYieldOrderBookAudit`, and `splashSpectrumConsumedOrderAudit` with their fail-closed
  `--require-*` gates; archive JSON artifacts and only then assign fixture/decoder follow-up workers.
  The existing Sundae order command covers `Record`/address-variant order discovery, and
  `sundaeV3PoolSpendAudit` now covers indexed non-swap pool-spend variant discovery; the remaining
  gap is a complete mainnet index plus real fixture evidence from the audit artifacts.
- [ ] Operator deploy/reload worker prompts remain parked until a concrete production window exists:
  WingRiders `--require-dex=WINGRIDERS_V2`, CNT/CIP-26 refresh, Worker/static status metadata, and
  observatory screenshot evidence should be run from the existing evidence scripts rather than closed by
  explanation.
- [ ] Final linear-history worker prompt remains parked until all accepted local/operator commits are
  present: re-check clean status, `master...HEAD`, and merge count, then land by fast-forward only.
- [x] Local/operator-input preflight is current as of 2026-06-29:
  [CNT/DEX gate preflight - 2026-06-29](../reports/2026-06-29-cnt-dex-gate-preflight.md)
  records that this worktree has no `MAINNET_LSM_DIR`, no `/srv/bean-index/...` mainnet index paths,
  no ClickHouse client/HTTP endpoint, no Wrangler, no `WORKER_VERSION`, and no controlled-node inputs.
  Read-only agent `Newton the 4th` independently found no newly actionable bounded local
  implementation/test task under those exclusions, so the unchecked worker prompts above remain parked
  on external/operator inputs.
- [x] Parallel continuation audit is current as of 2026-06-29:
  [CNT/DEX continuation audit and lode index gate - 2026-06-29](../reports/2026-06-29-cnt-dex-continuation-audit-index-gate.md)
  records that UI-plan and protocol-plan agents found no locally closable DEX/CNT coverage item under
  the current no-operator/no-index/no-authority constraints, while the tooling agent found and closed
  one bounded local gap: `docs-check` now fails on stale generated lode indexes through
  `scripts/lode-index.sh --check` and `scripts/test/lode-index-check-test.sh`. The protocol,
  production, mempool, authority, and linear-landing worker prompts above remain open.
- [x] Fresh local-hardening worker findings are recorded as of 2026-06-29:
  the DEX protocol/backfill audit found no bounded local decoder/backfill task without full-index,
  ClickHouse, deploy, or primary-source inputs; the observability audit found two body-route local
  tasks listed below; and the operations audit found a dry-run credential leak plus stale CIP-26
  reload fake-route fixture, closed by the checked redaction item below.
- [x] Shared JVM body-key consumer hardening is closed locally: strict
  `raw/<network>/<tx|block>/<64-lowercase-hex>` parsing now lives in `sentry-event` and is shared by
  coordinator, enricher, ingest, and validator body consumers, so malformed short body keys no longer
  trigger coordinator body fetches. Focused forced verification covered `BodyKeysTest`,
  `CoordinatorEnricherTest`, `SentryValidatorTest`, `PendingDexOrderPushSinkTest`,
  `CapturedTxFeedTest`, `BlockEvolveFeedTest`, `CoordinatorServerTest`, and
  `GlobalDedupEndToEndTest`.
- [x] Cloudflare sentry-api body-route fetch-boundary tests are covered locally: `/v1/block-contents`
  and `/v1/tx-detail` now have route-level tests for the coordinator block-body fetch URL,
  coordinator 404-to-unavailable handling, malformed hash no-fetch behavior, and
  body-route-incompatible hyphenated network rejection before coordinator fetch. `tx-detail` remains
  keyed by block hash plus tx index and still fetches the block body for `decodeTxDetail`.
- [x] Local public-route discoverability slice: `/v1/dex/trades?network=<net>` no longer requires a
  `pair` filter in the Worker code and can list recent global swaps, while malformed direct and route
  pair inputs remain fail-closed before ClickHouse. Verification is in
  `cloud/sentry-api-cf/test/panels.test.ts` and
  `cloud/sentry-api-cf/test/worker-cnt-dex-label.test.ts`. This does not close the future
  Worker/static deploy evidence gate until the bundle is deployed and public route evidence is
  archived.
- [x] Local filtered DEX aggregate SQL regression is fixed after public no-credential evidence exposed
  it: filtered `/v1/dex/pairs` and `/v1/dex/volume` now emit the validated filtered DEX as a literal
  result column instead of `any(dex) AS dex`, avoiding ClickHouse alias substitution into
  `WHERE dex = ...`. Regression coverage in `panels.test.ts` and `worker-cnt-dex-label.test.ts`
  rejects the old aggregate alias. The public failure and current deployment gap are recorded in
  [Public DEX filtered aggregate regression - 2026-06-29](../reports/2026-06-29-public-dex-filtered-aggregate-regression.md).
  Public evidence remains open until the Worker is deployed and route checks pass.
- [x] Follow-up filtered DEX volume SQL regression is fixed locally after the `db6014a` Worker deploy
  proved no-pair `/v1/dex/trades` and filtered `/v1/dex/pairs` were public but exposed
  `/v1/dex/volume?dex=<DEX>` returning ClickHouse `sum(String)` 502s. The filtered volume route now
  computes `volume_raw` in a subquery, stringifies only in the outer select, and orders by
  `volume_raw`; Worker tests reject the old `toString(sum(ada_volume)) AS ada_volume` and
  `ORDER BY sum(ada_volume)` patterns. Evidence is recorded in
  [Sentry API db6014a deploy and filtered volume regression - 2026-06-29](../reports/2026-06-29-sentry-api-db6014a-deploy-volume-regression.md).
  The follow-up deploy evidence is archived in
  [Sentry API filtered volume deploy - 2026-06-29](../reports/2026-06-29-sentry-api-220462d-filtered-volume-deploy.md).
- [x] Worker/static deploy evidence for the local no-pair trades and filtered DEX aggregate fixes is
  archived: Worker `0.1.0+220462deb1f7` serves the `220462deb1f7...` bundle; public
  `/v1/dex/trades?network=mainnet&limit=5`, filtered `/v1/dex/pairs`, and filtered
  `/v1/dex/volume` routes return rows; `cip26-public-evidence.sh --require-dex-order-detail`,
  `dex-pair-label-audit.sh --require-dex=MINSWAP_V1 --require-dex=MINSWAP_V2
  --require-dex=SUNDAESWAP_V3`, and `cnt-label-audit.sh` pass publicly. This closes only this
  Worker/static deploy route-fix evidence; future DEX/CNT reloads and additional protocol coverage
  remain unchecked below.
- [x] Public DEX/CNT recheck report transcript commands are reconciled: the
  [2026-06-29 public route recheck](../reports/2026-06-29-public-dex-cnt-recheck.md) command block now
  shows the `tee` output paths that create `cip26-public-evidence.txt`, `dex-pair-label-audit.txt`,
  and `cnt-label-audit.txt` beside the JSON artifacts.
- [x] Fresh parallel backlog batch started while the Muesli worker is pending: spawned read-only
  auditors for WingRiders production coverage (`Leibniz the 4th`), recurring CNT/CIP-26 reload health
  (`Kuhn the 4th`), Worker/static deploy evidence including the local global-trades route fix
  (`Bohr the 4th`), and deterministic mainnet mempool/live pending-filled proof (`Plato the 4th`).
  These agents must not edit files or close production gates; their output feeds the worker prompts
  below.
- [x] Reconcile `Leibniz the 4th` into a WingRiders operator handoff: at that checkpoint no remaining
  safe local public-coverage change existed. The later accepted operator bundle closed the V2
  constant-product path through `scripts/wingriders-v2-backfill-load.sh`, guarded Box B/Box A
  export/load, Worker/static coverage-copy update, `public_row_dexes=WINGRIDERS_V2`,
  `scripts/dex-cnt-operational-evidence.sh --require-dex=WINGRIDERS_V2`, public route samples, label
  evidence, and dashboard evidence.
- [x] Reconcile `Kuhn the 4th` into a local CNT/CIP-26 hardening slice plus recurring operator gate:
  `scripts/cip26-cnt-reload.sh` now writes first-class `cip26-source.properties` and
  `cnt-reload-evidence.properties` artifacts for successful export-only and full reload runs, and
  cleans stale success artifacts before failed validations. The recurring production gate remains on
  registry refresh, `--cip26-dir`, non-zero `cip26_rows`, staged ClickHouse promotion,
  `/v1/cnt/{tokens,token}`, `cnt-label-audit`, and UI evidence.
- [x] Reconcile `Bohr the 4th` into the Worker/static deploy-evidence hardening slice:
  `scripts/dex-cnt-operational-evidence.sh` now archives `public-dex-trades-global.json` from
  `/v1/dex/trades?network=<net>&limit=5` without a `pair` filter and fails closed on non-array, empty,
  wrong-network, or malformed trade rows. This proves the local no-pair route fix before the next
  Worker/static deploy; public deploy evidence remains open.
- [x] Standalone public-route smoke evidence now covers the same no-pair DEX trades route:
  `scripts/cip26-public-evidence.sh` fetches `/v1/dex/trades?network=<net>&limit=5` into a temporary
  artifact, requires non-empty decoded rows for the requested network, and fails closed on object,
  empty, wrong-network, missing-field, positive-amount, and raw-label regressions. Durable archival
  remains owned by `scripts/dex-cnt-operational-evidence.sh`; this local smoke guard does not close
  the future Worker/static deploy or production reload evidence gates.
- [x] Reconcile `Schrodinger the 4th` into a coordinator parity hardening slice:
  the JDK coordinator and Cloudflare Worker now share the same public body-key contract
  (`raw/<network>/<tx|block>/<64-lowercase-hex>`), body `HEAD` parity is explicit, exact control
  routes are not treated as retrievable body keys, malformed claim/PUT keys fail closed before storage
  or unusable capability URLs, and JDK bloom rebuild ignores malformed stored keys instead of throwing.
  This is local route parity only; deterministic mainnet body-capture proof remains open.
- [x] Reconcile `Plato the 4th` into a local coordinator hardening slice plus live-proof handoff:
  the JDK coordinator now has public `GET /v1/bodies/<network>/<kind>/<idhex>` parity for local replay
  and portable deployments, with 200/404/400 route coverage. Deterministic mainnet body capture and
  live pending/filled proof remain blocked on controlled-node traffic, captured CBOR bodies,
  timestamps, stream frames, consumed-output reconciliation, and browser evidence.
- [x] Reconcile `Bacon the 4th` into the operator/deploy preflight ledger: no safe local deploy/load
  closure exists in this worktree because ClickHouse credentials/client, mainnet LSM/off-heap inputs,
  controlled-node inputs, and Cloudflare deploy credentials remain unavailable. `wrangler` is available
  through the `.#coordinator-cf` nix shell for dry-run/local checks, but public Worker/static deploy
  evidence stays unchecked until an operator deploy/reload window exists and the public no-pair trades
  route is live.
- [x] Close the fresh audit batch and integrate its local slices: WingRiders remains operator-gated,
  CNT/CIP-26 reload provenance is locally hardened, Worker/static deploy evidence now covers the global
  trades route, and coordinator body retrieval parity is locally hardened. Keep the still-open
  production/public gates unchecked below until their evidence exists.

### Current parallel-worker batch after Minswap V2 local evidence (2026-06-29)

This is the active batch after local Minswap V2 pending-intent evidence hardening. Keep these as
handoff-ready worker prompts, not local completion claims. The full batch plan is recorded in
[DEX parallel backlog batch - 2026-06-29](../reports/2026-06-29-dex-parallel-batch-plan.md).

- [x] Local input preflight is current after commit `f8a67f0fda`: this worktree has no
  `MAINNET_LSM_DIR`, no `MAINNET_OFF_HEAP_INDEX`, no `/srv/bean-index/...` mainnet index paths, no
  `CLICKHOUSE_HTTP_URL`, no local `clickhouse-client`, no deploy credentials, and no controlled-node
  inputs. Branch state is still linear-only locally: `master...HEAD = 0 89` and merge count is `0`.
- [x] Backlog classifier `Hooke the 4th` (`019f13b4-f121-78d3-abc8-5e845c1ceafb`) confirms no clean
  unchecked local implementation/test task remains after excluding operator secrets, full mainnet
  index/db-sync-equivalent scans, deploy windows, live mempool traffic, and primary source-authority
  blockers. Final fast-forward landing remains local but is not assignable until all accepted
  local/operator commits are present.
- [x] Public/deploy evidence auditor `James the 4th`
  (`019f13b5-024c-7273-8b0f-7b4f71d2b42f`) reran the no-secret public checks successfully against
  `https://sentry-api.kalxas.com`: at that 2026-06-29 checkpoint the public Worker was
  `0.1.0+220462deb1f7` at git
  `220462deb1f71741458cdcc3059b05b0a7d7da18`, deployed `2026-06-29T13:12:20Z`, with
  `public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`. The report records archive commands for
  `status.json`, `dex-coverage.json`, `cip26-public-evidence`, `dex-pair-label-audit`, and
  `cnt-label-audit`. The later operator bundle supersedes the WingRiders public-coverage gap; future
  Worker/static, CNT/CIP-26, label-quality, and new-protocol gates still require fresh evidence.
- [x] Current no-secret public DEX/CNT artifact bundle is refreshed in
  [Public DEX/CNT route recheck - 2026-06-29](../reports/2026-06-29-public-dex-cnt-recheck.md):
  `public-dex-cnt-recheck-20260629T142347Z/` archives `status.json`, `dex-coverage.json`,
  `cip26-public-evidence.txt`, `dex-pair-label-audit.{json,txt}`, and
  `cnt-label-audit.{json,txt}` for Worker `0.1.0+220462deb1f7`. This is a drift check for the
  already-public row set only.
- [x] Current no-secret public DEX/CNT drift check is refreshed in
  [Public DEX/CNT route recheck - 2026-06-30](../reports/2026-06-30-public-dex-cnt-recheck.md):
  `public-dex-cnt-recheck-20260629T150700Z/` archives the same status, coverage, CIP-26, DEX-label,
  and CNT-label evidence for Worker `0.1.0+220462deb1f7`; at that checkpoint, public row DEXes were
  `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`, while `WINGRIDERS_V2` was not public. This refresh
  does not close future protocol, reload, deploy, mempool, or linear-landing gates.
- [x] Public drift-check local hardening is closed after the 2026-06-30 recheck: the report command
  path now has `scripts/public-dex-cnt-recheck.sh`, which uses `set -euo pipefail`, redirects script
  stderr through `tee`, verifies every expected artifact with `test -s`, and defaults to the current
  public mainnet DEX set while allowing future `--require-dex` arguments; `dex-pair-label-audit.sh`
  and `cnt-label-audit.sh` now route Node helper fetch files through the shell-owned `mktemp`
  directory so the existing trap cleans them up on interruption. Regression coverage lives in
  `public-dex-cnt-recheck-test.sh`, `dex-pair-label-audit-test.sh`, and `cnt-label-audit-test.sh`;
  the wrapper regression is wired into `make lint` with the other shell evidence tests.
- [x] Current no-secret CIP-26 registry refresh smoke is archived in
  [CIP-26 registry refresh smoke - 2026-06-29](../reports/2026-06-29-cip26-registry-refresh-smoke.md):
  `scripts/cip26-registry-refresh.sh` refreshed the public token-registry mirror into `/tmp`, wrote
  `source.properties`, validated `7966` mapping JSON files, and recorded
  `mappings_sha256=09da4aec74d08a889b9f3244356244964717079dde228309e02f54e47af051eb`. This proves
  the refresh path still works but does not close the production CNT reload gate.
- [x] Protocol/source/full-index auditor `Linnaeus the 4th`
  (`019f13b5-14ef-7940-b06b-4af12b3b9bb8`) confirmed the protocol split: WingRiders local decoder
  readiness exists but public coverage is operator-gated; Splash/Spectrum and VyFinance remain
  source-authority-gated; Sundae residual `Record`/non-swap evidence is full-index-gated; Minswap V2
  production proof is live-mempool-gated; and MuesliSwap/GeniusYield remain real-vector
  full-index-gated.
- [ ] Minswap V2 production pending-intent worker prompt remains blocked on production runtime inputs:
  configure `sentry-ingest` with `dex.minswap.v2.pool.pairs.url` pointing at bean-index
  `/dex/minswap-v2/pool-pairs`, set the refresh/stale interval properties, verify mainnet cache
  freshness, and archive at least one real decoded `MINSWAP_V2` pending order plus one
  consumed-output filled/reconciled event before closing production decoding.
- [ ] Full-index protocol-discovery worker prompt remains blocked on a complete mainnet off-heap/LSM
  index or db-sync-equivalent source: run `sundaeV3OrderAudit`, `muesliAmmOneSideDepositAudit`,
  `sundaeV3PoolSpendAudit`, `muesliOrderBookAudit`, `geniusYieldOrderBookAudit`, and
  `splashSpectrumConsumedOrderAudit` with fail-closed `--require-*` gates, archive JSON output, and
  only then assign fixture or decoder follow-up workers. Splash/Spectrum has a bounded-positive
  consumed-order artifact at
  [Splash/Spectrum bounded consumed-order audit](../reports/cnt-dex-ops/splash-spectrum-bounded/README.md); an exhaustive
  Splash/Spectrum scan remains optional and separate from public coverage. Remaining concrete first
  commands include `sundaeV3OrderAudit` with `--require-record-order`, and `sundaeV3PoolSpendAudit`
  with `--require-non-swap-order --require-after-pool-context` plus targeted
  `--require-order-kind=<kind>` probes. Sundae non-swap pool-spend tooling is available; the remaining
  blocker is complete-index execution and real fixture evidence for fee-withdraw/update/donation/record
  variants.
- [x] WingRiders production coverage worker prompt is accepted for V2 constant-product rows:
  guarded export/load, public `WINGRIDERS_V2` coverage, filtered route samples, label audits, and
  dashboard evidence are all archived in the accepted operator bundle. Future reloads still need the
  same evidence before acceptance.
- [ ] CNT/CIP-26 recurring reload worker prompt remains blocked on a production refresh window:
  refresh/use the Box B registry mirror, run `cip26-cnt-reload.sh` with `--registry-mirror` so the
  exporter receives `--cip26-dir`, require non-zero registry rows, promote through staging, and
  archive `/v1/cnt/tokens`, `/v1/cnt/token`, `cnt-label-audit`, HOSKY label proof, and UI evidence.
- [ ] Worker/static deploy evidence worker prompt remains blocked until there is an actual deploy or
  reload target: archive `/v1/status`, `/v1/dex/coverage`, representative DEX/CNT routes,
  no-pair `/v1/dex/trades`, label audits, Worker version metadata, and observatory screenshot/HTML
  evidence.
- [ ] Splash/Spectrum and VyFinance source-authority worker prompts remain blocked on primary
  deployed-contract/source/hash evidence or a signed operator manifest. Existing provisional fixture
  seeds must stay non-public until that authority exists. Splash/Spectrum unresolved families include
  `cfmm:v2`, `cfmm:v4`, `stable:v1`, and both `weighted:v1` credentials; VyFinance must not be
  registered from app/API-observed identifiers alone.
- [x] Current source-authority refresh is archived without closing public coverage:
  [DEX source-authority recheck - 2026-06-29](../reports/2026-06-29-source-authority-recheck.md)
  records current Splash/Spectrum source heads, settings/API hashes, VyFinance docs/GitHub/app/API
  artifacts, and the decision to keep both protocols blocked; local Splash/Spectrum
  `unresolved-live-families.tsv` stale `stable:v1` and second `weighted:v1` sample refs were refreshed
  to current locator refs and covered by `SplashSpectrumFixtureSeedTest`.
- [ ] Do not close the goal or mark the remaining public/operator gates complete from planning alone.
  Completion still requires the unchecked evidence gates in this ledger and the UI polish ledger to be
  checked with archived evidence.

### Parallel worker assignments while Muesli waits (2026-06-30)

This is the current split for the remaining CNT/DEX goal work after the latest validator batch. The
full handoff is recorded in
[Parallel worker assignments - 2026-06-30](../reports/2026-06-30-parallel-worker-assignments.md).
Keep these as worker prompts or operator handoffs until the named inputs exist; do not close public
coverage, reload, mempool, deploy, or source-authority gates from planning.

- [x] Current branch/state preflight is recorded for the new batch: `work/cnt-dex-followups` is at
  `e36a84831`, `master...HEAD = 0 103`, and `master..HEAD` has zero merge commits.
- [x] Local backlog actionability was rechecked by Gauss the 4th
  (`019f141d-0a3e-7631-b239-7aa79157ca34`): no bounded local implementation/test task remains
  without production access, a complete mainnet off-heap/LSM index, deterministic mainnet mempool
  input, or primary source authority.
- [x] Operator/deploy validator Fermat the 4th (`019f1469-ea17-7702-b8ff-581111078108`) confirmed
  WingRiders production coverage, recurring CNT/CIP-26 reload, and Worker/static deploy evidence
  remain valid prompts but are blocked on production inputs or an actual deploy/reload window.
- [x] Full-index validator McClintock the 4th (`019f146a-0280-7d11-80e4-2792d19c6b30`) split the
  index lane so a safe new worker owns only Sundae residual `Record` plus Splash/Spectrum
  consumed-order audits, while the existing Muesli/GeniusYield real-vector owner should be resumed
  only when a complete index exists.
- [x] Source-authority validator Dewey the 4th (`019f146a-1ae7-7f73-90b7-34551af0456c`) confirmed
  Splash/Spectrum and VyFinance remain blocked on primary deployed-source/hash authority or signed
  operator evidence, with no local fixture/test task left in that lane.
- [x] No-secret public DEX/CNT drift evidence was refreshed again in
  [Public DEX/CNT route recheck](../reports/2026-06-30-public-dex-cnt-recheck.md):
  `public-dex-cnt-recheck-20260629T174704Z/` archives current status, coverage, CIP-26,
  DEX-label, and CNT-label artifacts. At that checkpoint, the public row set was
  `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`; `WINGRIDERS_V2` was not public, and this drift
  check does not close future protocol, reload, deploy, mempool, or landing gates.
- [x] No-secret source-authority evidence was refreshed again in
  [DEX source-authority refresh - 2026-06-30](../reports/2026-06-30-source-authority-refresh.md):
  `source-authority-recheck-20260629T175549Z/` archives current Splash/Spectrum and VyFinance source
  heads, settings/API summaries, GitHub/app/API summaries, and a VyFinance docs keyword scan. The
  refresh found no new primary deployed-source/hash authority, so Splash/Spectrum and VyFinance remain
  blocked and local-only.
- [x] Source-authority refresh is now repeatable and re-run after the latest public drift evidence:
  `scripts/source-authority-recheck.sh` archives the Splash/Spectrum/VyFinance source snapshots with
  a focused fake-curl regression test, and
  [DEX source-authority refresh - 2026-06-30](../reports/2026-06-30-source-authority-refresh.md) now
  includes `source-authority-recheck-20260629T210000Z/`. The script-generated run still found no
  primary deployed-source/hash authority, so Splash/Spectrum and VyFinance remain blocked and
  local-only.
- [x] Synthetic pending-order local evidence is archived in
  [Pending-order local evidence bundle - 2026-06-30](../reports/2026-06-30-pending-order-local-evidence.md):
  `pending-order-local-20260629T181421Z/` records captured-body rows, coordinator fetches,
  pending/filled stream frames, browser replay, and Minswap V2 decoded pending-intent artifacts.
  This proves the local evidence contract only; deterministic mainnet mempool and live
  pending/filled proof remain unchecked below.
- [x] Post-pending branch/state audit is current as of `965790ebb`: the branch remains linear
  (`master...HEAD = 0 107`, merge count `0`), the local machine still lacks the production, full-index,
  and source-authority inputs needed to close the remaining gates, and the successor worker split is
  archived in
  [Post-pending DEX worker batch - 2026-06-30](../reports/2026-06-30-post-pending-worker-batch.md).
- [x] Next-batch planning after the pending-order evidence bundle is complete: operator/deploy,
  full-index, source-authority, and lode-drift agents rechecked the backlog; all remaining executable
  worker lanes are parked below until their named inputs exist, and no public/operator gate is closed
  by planning alone.
- [x] Fresh 2026-06-30 parallel-validator refresh after `9ea0595fd`: Mendel the 4th found no clean
  bounded local implementation or regression-test task beyond the parked operator/index/mempool/
  source-authority gates; Russell the 4th validated operator/deploy option surfaces and corrected the
  handoff snippets for `--worker-version`, screenshot command, ClickHouse access, and
  `--skip-registry-refresh`; Herschel the 4th confirmed the full-index Gradle tasks and fail-closed
  flags match the CLI parsers and that Muesli/GeniusYield stays resume-only; Goodall the 4th confirmed
  the UI/source-authority mirrors are current apart from the local cross-link fix recorded in the UI
  plan. This refresh updates the handoff docs only; it does not close any public coverage, reload,
  mempool, deploy, source-authority, or landing gate.
- [x] Fresh no-secret public DEX/CNT drift evidence is archived after the validator refresh:
  [Public DEX/CNT route recheck](../reports/2026-06-30-public-dex-cnt-recheck.md) now includes
  `public-dex-cnt-recheck-20260629T191421Z/`. Worker status remains
  `0.1.0+220462deb1f7` at git `220462deb1f71741458cdcc3059b05b0a7d7da18`, public row DEXes remain
  `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`, CIP-26 evidence passes with 80 registry rows in the 100-row
  sample, DEX label audit passes across 30,216 labels, and CNT label audit passes with 102
  registry-enriched rows. This is drift-only evidence; it does not close WingRiders, future DEX/CNT
  reload, deploy, mempool, live pending/filled, source-authority, or landing gates.
- [x] Latest parallel worker batch while Muesli waits is assigned and reconciled after the
  `6ebab7fd7` local Worker/static gate: Hypatia, Huygens, Peirce, Lorentz, and Hume rechecked
  local actionability, operator/deploy commands, full-index audit flags, source-authority blockers,
  and todo-ledger coherence. The only handoff corrections were to keep WingRiders
  `--claim-public-coverage` tied to `public-route-evidence.txt`, keep dashboard evidence under
  `dex-cnt-operational-evidence.sh`, and keep `CLICKHOUSE_HTTP_URL` limited to scripts that support
  it. No public coverage, reload, deploy, mempool, live pending/filled, source-authority, full-index,
  or landing gate is closed by this planning batch.
- [x] Fresh no-secret public DEX/CNT drift evidence is archived after the parallel worker refresh:
  [Public DEX/CNT route recheck](../reports/2026-06-30-public-dex-cnt-recheck.md) now includes
  `public-dex-cnt-recheck-20260629T200735Z/`. Worker status remains
  `0.1.0+220462deb1f7` at git `220462deb1f71741458cdcc3059b05b0a7d7da18`, public row DEXes remain
  `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`, CIP-26 evidence passes with 80 registry rows in the 100-row
  sample, DEX label audit passes across 30,216 labels, and CNT label audit passes with 102
  registry-enriched rows. This is drift-only evidence; it does not close WingRiders, future DEX/CNT
  reload, deploy, mempool, live pending/filled, source-authority, full-index, or landing gates.
- [x] Fresh no-secret source-authority drift evidence is archived after the public DEX/CNT refresh:
  `scripts/source-authority-recheck.sh --run-id=20260629T210000Z` passed and wrote
  `source-authority-recheck-20260629T210000Z/`. Splash/Spectrum source heads and settings hash remain
  unchanged, Splash family counts remain 1,217 rows with the same family split, and VyFinance still
  lacks a public deployed-contract source/hash manifest or signed operator evidence. This does not
  close the source-authority or public-coverage gates.
- [x] Public mempool route evidence is now repeatable for future controlled-feed runs:
  current `scripts/public-mempool-recheck.sh` archives `/v1/mempool`, body fetch lists/samples, and
  `summary.properties`. It no longer accepts `--max-age-seconds` or fetches `/v1/status`; pair it
  with `scripts/dex-cnt-operational-evidence.sh` or `scripts/public-dex-cnt-recheck.sh` when Worker
  status/deploy metadata is part of the evidence bundle.
- [x] Fresh no-secret public mempool route evidence is archived:
  [Public mempool route recheck](../reports/2026-06-30-public-mempool-recheck.md) records
  `public-mempool-recheck-20260629T211525Z/`; the current public mainnet route is reachable but
  returned zero rows and zero body rows. This does not close deterministic mainnet body capture,
  live pending/filled proof, or Minswap V2 production pending-intent proof.
- [x] Latest post-mempool parallel backlog batch is recorded:
  [Post-mempool parallel backlog batch](../reports/2026-06-30-post-mempool-parallel-batch.md)
  records the Carson/Wegener/Erdos/Raman read-only lane refresh at `6da423a86`. Operator/deploy,
  full-index, deterministic mempool/live pending, and source-authority lanes have concrete next
  assignments, but each remains parked until its named external input exists.
- [x] Latest local-actionability fixes and public drift evidence are recorded:
  [Local actionability fixes and public drift](../reports/2026-06-30-local-actionability-and-public-drift.md)
  records the validator package wrapper fix, observatory DEX reserve/CNT label rendering fix, and
  `cntDexExport` unwired-filter fail-closed guard. Fresh public rechecks at `20260629T215752Z` still
  show public row DEXes as `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3` and mainnet mempool rows as zero,
  so production/public gates remain open.
- [x] Next parallel worker batch is split and recorded:
  [Next parallel DEX/CNT worker batch](../reports/2026-06-30-next-parallel-dex-cnt-batch.md)
  records assignment-ready prompts for WingRiders production coverage, CNT/CIP-26 reload,
  Worker/static deploy evidence, deterministic mainnet mempool/live pending proof, full-index
  protocol audits, Splash/Spectrum and VyFinance source authority, and final linear landing. The
  batch is intentionally parked on named external inputs; planning does not close the unchecked gates.
- [x] Latest no-secret public drift and source-authority refresh is archived:
  [Public drift and source refresh](../reports/2026-06-30-public-drift-source-refresh.md) records
  `public-dex-cnt-recheck-20260629T230557Z/`,
  `public-mempool-recheck-20260629T230557Z/`, and
  `source-authority-recheck-20260629T230557Z/`. Public DEX/CNT label evidence still passes for the
  current public set, mainnet mempool rows remain zero, and Splash/Spectrum plus VyFinance still have
  no primary source-authority artifact.
- [x] Local gate preflight is now repeatable:
  [CNT/DEX gate preflight helper](../reports/2026-06-30-gate-preflight-helper.md) adds
  `scripts/cnt-dex-gate-preflight.sh`, a fail-closed test, and a current machine-readable preflight
  artifact. The current artifact still shows all remaining operator/full-index/mempool/source lanes
  parked on missing inputs; current script usage is `--out-dir=<dir>` and current Minswap V2 lane
  selection is `--require-lane=minswap-v2`.
- [x] Minswap V2 production pending-intent gates are now included in local preflight:
  [CNT/DEX gate preflight helper](../reports/2026-06-30-gate-preflight-helper.md) now exposes
  the current `minswap-v2` lane. The historical helper baseline split package/runtime blockers, but
  the source now checks the pool-pair snapshot URL, runtime evidence, ClickHouse row counts, public
  evidence, and pending-order evidence in one lane. This only improves readiness tracking; Minswap V2
  production publish, deploy, freshness, and live pending/filled proof remain unchecked below.
- [x] Post-hardening parallel backlog reconciliation is recorded:
  [Post-hardening parallel backlog reconciliation](../reports/2026-06-30-post-hardening-parallel-backlog.md)
  captures the post-Minswap V2 rebase state, closes the standalone-report tracking gap for the
  linear-history refresh, and records read-only explorer results for operator/deploy, full-index,
  deterministic mempool/live pending, and todo-ledger lanes. No public/operator/full-index/mempool/
  source-authority/landing gate was closed by the audit.
- [x] No-secret public evidence refresh is archived:
  [Public evidence refresh - 2026-06-30](../reports/2026-06-30-public-evidence-refresh.md) records
  fresh DEX/CNT, mempool, and source-authority artifacts at `20260630T004942Z`. The current public
  DEX row set remains `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`, sampled CNT/CIP-26 and DEX label audits
  pass, mainnet mempool remains `rows=0`, and Splash/Spectrum plus VyFinance still lack source
  authority sufficient for public registration.
- [x] Baseline local preflight refresh is archived:
  [Local CNT/DEX preflight refresh - 2026-06-30](../reports/2026-06-30-local-preflight-refresh.md)
  records `cnt-dex-gate-preflight-20260630T010000Z.properties` after the latest rebase. In that
  baseline artifact all remaining lane readiness flags were `false`; only `wrangler_or_npx_ready=true`
  was locally satisfied. The later Minswap V2 package preflight below supersedes only the package lane,
  while the operator, full-index, mempool, source-authority, Minswap V2 runtime, production publish,
  and landing gates remain unchecked.
- [x] Historical local Minswap V2 package preflight artifact is green:
  [Minswap V2 package preflight and backlog audit - 2026-06-30](../reports/2026-06-30-minswap-v2-package-preflight-and-backlog-audit.md)
  records the `make sentry-release` portability fix, generated ignored tarball
  `build/bean-sentry-dist-fbb64de1d.tar.gz`, SRI hash
  `sha256-FWY9Lb2oKfsrZ1+8JsEcdlDblUHHH4GAZ4r4+rTlW6M=`, and
  `cnt-dex-gate-preflight-20260630T012000Z.properties` with
  `lane_minswap_v2_package_ready=true`. Current source supersedes the split lanes with a unified
  `minswap-v2` lane, so this closes only the old local package-readiness probe; Minswap V2 runtime
  deploy/freshness/live pending evidence and production publish/flake-bump work remain unchecked.
- [x] Minswap V2 package preflight now verifies the supplied release hash:
  [Preflight hash guard and public refresh - 2026-06-30](../reports/2026-06-30-preflight-hash-and-public-refresh.md)
  records a recompute-and-compare guard for `SENTRY_RELEASE_TARBALL`/`SENTRY_RELEASE_HASH`, a
  mismatched-hash negative regression in `scripts/test/cnt-dex-gate-preflight-test.sh`, and
  `cnt-dex-gate-preflight-20260630T015500Z.properties` with
  `sentry_release_hash_matches=true`. The package artifact is still local and ignored, so production
  publish and any `flake.nix` version/hash bump remain unchecked.
- [x] Fresh no-secret public evidence is archived after the hash guard:
  [Preflight hash guard and public refresh - 2026-06-30](../reports/2026-06-30-preflight-hash-and-public-refresh.md)
  records `public-dex-cnt-recheck-20260630T014642Z/`,
  `public-mempool-recheck-20260630T014642Z/`, and
  `source-authority-recheck-20260630T014642Z/`. Public DEX/CNT label evidence still passes for the
  current row set, mainnet mempool remains empty, and Splash/Spectrum plus VyFinance still lack
  source authority sufficient for public registration.
- [x] Fresh parallel backlog audit while Muesli waits is recorded in the same report: Sartre, Rawls,
  Popper, and Volta rechecked WingRiders production coverage, recurring CNT/CIP-26 label health,
  deterministic mainnet mempool/live proof, and Worker/static deploy plus linear landing. No new
  bounded local implementation/test task remains in those lanes without their named external inputs.
- [x] Latest parallel audit after the hash guard is reconciled: Socrates fixed stale package-lane
  wording, Godel confirmed Splash/Spectrum and VyFinance remain source-authority gated, Zeno found the
  package hash-compare gap fixed here, and Harvey confirmed full-index protocol lanes remain blocked.
  The Sundae non-swap pool-spend audit CLI gap identified by that audit is closed by the active
  batch below; real full-index/fixture evidence remains open.
- [x] Active post-rebase DEX worker batch is recorded:
  [Active DEX worker batch - 2026-06-30](../reports/2026-06-30-active-dex-worker-batch.md)
  records the clean rebase state at `3c65f876e`, zero merge commits, and the current split across one
  bounded Sundae pool-spend audit tooling worker plus read-only operator/deploy and protocol-discovery
  auditors. This records assignment only; it does not close public/operator/full-index/mempool/
  source-authority gates.
- [x] Operator/deploy read-only batch audit is reconciled: Sagan the 4th confirmed there is no new
  bounded local implementation lane beyond keeping helper tests and no-secret drift checks warm.
  Minswap V2 runtime, WingRiders public coverage, CNT/CIP-26 recurring reload, Worker/static deploy
  evidence, deterministic mempool/live proof, and final landing stay parked on their named production
  inputs and evidence bundles.
- [x] Protocol-discovery read-only batch audit is reconciled: Helmholtz the 5th confirmed existing
  audit CLIs already cover the parked Sundae order, Splash/Spectrum consumed-order,
  MuesliSwap AMM/order-book, and GeniusYield discovery paths, and that ImmutableDB alone is not
  enough because the CLIs need a complete off-heap/LSM index with secondary stores. Full-index and
  source-authority protocol lanes remain unchecked below.
- [x] Integrated the active Sundae pool-spend audit tooling slice after the worker was stopped:
  `SundaeSwapV3PoolSpendAuditMain`, the `:bean-index:sundaeV3PoolSpendAudit` Gradle task, and
  `SundaeSwapV3PoolSpendAuditTest` now provide the dedicated indexed query for non-swap pool-spend
  variant discovery. This closes the missing-tooling part only; real `Record`,
  fee-withdraw/update/donation/record, oracle breakdown, and full-index evidence gaps remain open.
- [x] Current next-backlog parallel split is recorded in
  [Next backlog worker batch - 2026-06-30](../reports/2026-06-30-next-backlog-worker-batch.md):
  production DEX/deploy, CNT/CIP-26 labels, full-index/source-authority, and observatory UI auditors
  produced worker-ready prompts. The initially assignable local slices are now complete or separately
  evidenced below; WingRiders, Minswap V2 runtime, CNT/CIP-26 production reload, Worker/static deploy,
  full-index protocol audits, source-authority, deterministic mempool/live proof, and final landing
  remain unchecked gates until their named inputs and evidence exist.
- [x] Complete the optional local UI/backend regression hardening slice from the next-backlog split:
  `panel-format.test.ts` pins the static observatory copy/layout/helper wiring for the user-reported
  UI panels, and `panels.test.ts` pins the deep-validator `reject_class` SQL contract. Focused
  Worker/static verification passed with `97` tests.
- [x] Archive no-secret public drift evidence for the next-backlog split: run id `20260630T044213Z`
  passed public DEX/CNT, public mempool, and source-authority rechecks, and recorded that current
  public DEX rows remain `MINSWAP_V1`, `MINSWAP_V2`, and `SUNDAESWAP_V3`; public mempool is reachable
  but empty; and Splash/Spectrum plus VyFinance source authority remains unresolved. This is drift
  evidence only and closes no production coverage, reload, deploy, mempool, or source-authority gate.
- [x] Archive the local verification-only set for the next-backlog split: run id `20260630T044434Z`
  passed all 11 requested local helper/Worker checks, including `sentry-api-cf-test` with `tests 264`,
  `pass 240`, `fail 0`, and `skipped 24`. This is local verification only and closes no public
  production acceptance gate.
- [x] Run the 2026-06-30 06:11 UTC continuation preflight:
  [CNT/DEX gate preflight refresh](../reports/2026-06-30-gate-preflight-refresh-061114.md) archived
  `cnt-dex-gate-preflight-20260630T061114Z/preflight.properties` plus supplemental
  `preflight-with-sentry-release.properties`. The supplemental local Minswap V2 package probe is green;
  WingRiders, CNT/CIP-26 reload, Worker deploy, mempool/live proof, full-index audits, source
  authority, Minswap V2 runtime, production package publication/deploy, and final landing remain parked
  until their named external inputs exist.
- [x] WingRiders production coverage worker is no longer parked for the accepted V2 constant-product
  load: Box B export, Box A ClickHouse load, Worker/static deploy metadata, public
  `--require-dex=WINGRIDERS_V2` evidence, non-empty filtered rows, `public_row_dexes=WINGRIDERS_V2`,
  route samples, label audits, dashboard evidence, and `public_coverage_ready=true` are archived. Keep
  the same checklist for future reloads or newly claimed variants.
- [ ] CNT/CIP-26 recurring reload worker remains parked until a production refresh window has the Box B
  registry mirror, complete mainnet index, Box A ClickHouse, staged promotion, public `/v1/cnt/*`
  evidence, HOSKY/top-CNT label proof, `cnt-label-audit`, and dashboard evidence.
- [ ] Worker/static deploy evidence worker remains parked until a concrete deploy/reload target exists;
  the evidence bundle must archive `/v1/status`, `/v1/dex/coverage`, route samples, Worker git/build
  metadata, label audits, and observatory HTML or screenshot evidence. `public-dex-cnt-recheck.sh`
  stays drift-only evidence.
- [ ] Deterministic mainnet mempool and live pending/filled proof worker remains parked until a
  distributed sentry-fleet feed through the Cloudflare collector/R2 path or controlled mainnet node
  feed has production evidence that archives body bytes/digests, body timestamps, public body
  availability, stream frames, one decoded pending order, one consumed-output filled event, and browser
  replacement evidence.
- [ ] Sundae + Splash full-index residual audit worker is ready but partially complete on Splash:
  [Splash/Spectrum bounded consumed-order audit](../reports/cnt-dex-ops/splash-spectrum-bounded/README.md) archives a
  bounded-positive `splashSpectrumConsumedOrderAudit` result with status `0`, one consumed
  `spotOrder`, and before/after `cfmm:v4` context. The remaining residual work is to run
  `sundaeV3OrderAudit --require-record-order`,
  `sundaeV3PoolSpendAudit --require-non-swap-order --require-after-pool-context` with targeted
  `--require-order-kind=<kind>` probes for missing variants, archive JSON under `lode/reports/`, and
  only then assign fixture/decoder follow-ups. Keep Sundae non-swap pool-spend variant discovery open
  as a real-fixture/full-index evidence gap, not as a missing-tooling gap. Keep Splash public coverage
  separately gated on source or accepted inferred deployed-script policy, broader vectors, registration,
  backfill/load, public routes, labels, and UI evidence.
- [ ] Muesli/GeniusYield real-vector worker has fresh blocked audit artifacts from
  [`cnt-dex-review-fixes-20260701T211032Z/full-index-rerun-a5dd466b9`](../reports/cnt-dex-review-fixes-20260701T211032Z/full-index-rerun-a5dd466b9/README.md):
  MuesliSwap order-book found `486,539` candidates and `483,027` spent orders but no decoded
  full-match/cancel redeemers; MuesliSwap AMM found `26,456` batch orders but no one-side deposit
  vectors; GeniusYield decoded configs/references but found `0` order candidates. Resume with datum
  and redeemer-shape RCA, not with public decoder/load work.
- [ ] Splash/Spectrum and VyFinance source-authority worker remains parked until primary
  source-to-deployed-script evidence, official validator/hash manifest, audit appendix/hash list, or
  signed operator manifest exists. Splash/Spectrum still needs unresolved-family closure for
  `cfmm:v2`, `cfmm:v4`, `stable:v1`, both `weighted:v1` credentials, beacon/order boundaries, and
  corrected stable refs or explicit exclusion; VyFinance must not be registered from mutable app/API
  rows alone.
- [ ] Final linear-history landing remains parked until all accepted local/operator commits are present;
  re-check clean status, `master...HEAD`, and merge count before a fast-forward-only landing.

### Open missing-item todo ledger (2026-06-27)

- [x] Deploy the latest DEX trades/order-detail slice to production before treating public
  `/v1/dex/trades` as current: apply the additive ClickHouse `dex_swap` schema migration, deploy the
  Worker/static bundle that contains the recent trades panel, and archive public evidence for
  `https://sentry-api.kalxas.com/v1/dex/trades`.
- [x] Keep the public deployment gate fail-closed for the order-detail slice: if the Worker selects
  `order_ref`/gross/minimum/payout columns before Box A ClickHouse has those columns, do not promote
  the Worker; run the schema migration or reload path first, then rerun route tests and public
  evidence.
- [x] Public DEX coverage is no longer intentionally Minswap V1/V2-only: SundaeSwap V3 is live. For
  each remaining non-Minswap protocol,
  finish research, golden vectors, decoder implementation, ClickHouse backfill/load, public
  `/v1/dex/coverage` update, observatory copy update, and route-level regression fixtures.
- [x] The "why do we only see Minswap?" user-facing gap is closed for SundaeSwap V3: non-Minswap
  rows are visible in production data and `/v1/dex/coverage` names the exact included protocol set.
- [x] SundaeSwap V3 completed as the first non-Minswap decoder target: the bounded transaction-context
  decoder seam plus additive order-detail schema/API are implemented and the mainnet registry now
  identifies Sundae pools/orders; production export, ClickHouse backfill/load, deploy evidence, final
  UI presentation, and `/v1/dex/coverage` updates are complete.
- [x] Before public SundaeSwap V3 registration, make the registered DEX context-only rather than
  reserve-delta fallback-capable: `DexTradeTracker` and `DexCntEnricher` must emit exactly one
  order-context trade when the context decoder is present, and emit no trade when it is absent.
- [x] Archive the Box B mainnet Sundae pool-audit output for
  `/srv/bean-index/fg/mainnet-lsm-idx`, including decoded pool count, directional-fee counts,
  malformed/unsupported counts, and the decision whether the symmetric-only gate is acceptable before
  registration/backfill. Artifact:
  [sundae-v3-pool-audit-20260626T231004Z.json](../reports/sundae-v3-pool-audit-20260626T231004Z.json).
  The symmetric-only gate was not acceptable for public registration/backfill because the audit found
  11 asymmetric-fee candidates; the directional-fee implementation todo below now closes that local
  representability gap, while production rerun/backfill evidence remains open.
- [x] Make the Sundae pool-audit command archive-ready before rerunning it on Box B:
  `SundaeSwapV3PoolAuditMain` accepts `--out=<file>`, writes the same JSON line it prints, preserves
  the artifact even when `--fail-on-asymmetric-fees` trips, rejects unknown valued arguments, and has
  an off-heap CLI regression test.
- [x] Make the Sundae pool-audit command mainnet-safe for high-fan-out policies: `OffHeapIndex`
  exposes a streaming policy-match path, `SundaeSwapV3PoolAudit` uses it for off-heap indexes, and
  storage/off-heap regression tests prove exact-key streaming and query-equivalent policy matches.
  This avoids materializing every policy match before the audit counts pool candidates.
- [x] Write a safe SundaeSwap V3 backfill/load runbook before touching production ClickHouse:
  export with `--experimental-sundae-v3-context-trades` to files, filter only
  `dex=="SUNDAESWAP_V3"` rows, load a staging table, anti-join into canonical rows, and reject any
  accidental full Minswap reload or duplicate append. Canonical operator steps live in
  [Runbook - SundaeSwap V3 DEX backfill](../runbooks/sundae-v3-backfill.md).
- [x] Add fail-closed DEX-only exporter flags for the Sundae backfill path: `--dex-only` requires an
  explicit `--dex=<DEX>`, `--dex=<DEX>` cannot be mixed into CNT/full exports, and
  `--dex=SUNDAESWAP_V3` requires `--experimental-sundae-v3-context-trades` so raw backfill artifacts
  are protocol-specific before the shell helper's validation filter runs.
- [x] Update Box B source before rerunning the mainnet Sundae pool audit: clean source export
  `/home/angerman/cardano-bean-18dd36163` contained `SundaeSwapV3PoolAuditMain` and
  `scripts/sundae-v3-backfill-load.sh`, and produced the archived audit artifact above. The installed
  service bundle is still separate from this source-export path.
- [x] Re-export the current branch source to Box B after the ClickHouse HTTP statement-splitting fix,
  then use that export for the Sundae production schema/apply/load. The successful sparse export used
  `/home/angerman/cardano-bean-f2a61af27`, and the loader fix for ClickHouse empty-string anti-joins is
  now committed as `8258fa3d8`.
- [x] Replace the current full-from-genesis Sundae export path before production backfill: local
  `CntDexExportMain --sundae-v3-fast-backfill` now scans the off-heap Sundae pool-policy index,
  exports decoded pool-state rows from current unspent pool UTxOs, fetches only blocks that spent
  decoded swap-order outputs, and runs the existing exact transaction-context trade decoder for
  populated `order_ref` rows.
- [x] Historical sparse Sundae fast-backfill attempt todos below are closed by Box B run
  `20260627T183949Z`, which produced validated artifacts, ClickHouse canonical rows, public
  `/v1/dex/*` evidence, and populated order-detail rows. Keep the entries as run history and regression
  context for future exporter work.
- [x] Run the sparse Sundae fast backfill on Box B and archive production evidence. The 2026-06-27
  Box B `--filter-only` full-replay run from `/home/angerman/cardano-bean-050f5f311` reached only
  `250,000/13,587,204` blocks (`1.8%`) at about `33 blk/s`, with an ETA around `6,736m`; it was
  interrupted, the partial raw/filter dirs were removed, and ClickHouse still had zero Sundae rows.
  Do not rerun that old path blindly.
- [x] Rerun the narrowed sparse Sundae backfill on Box B from a current source export. The first
  sparse attempt from `/home/angerman/cardano-bean-17b2dd472` with run id `20260627T032534Z` was
  stopped after about 2.5 h because it still exported 480,783 historical pool rows and selected
  candidate blocks from spent pool outputs. The next run must prove current-pool-only rows, spent
  decoded order-UTxO candidates, non-zero filtered swaps, and populated `order_ref` before any
  ClickHouse promotion.
- [x] Keep the second sparse attempt tracked as a candidate-lookup blocker until rerun evidence
  replaces it: `/home/angerman/cardano-bean-4960b5f49`, run id `20260627T060429Z`, was stopped after
  about 68 minutes. It confirmed current-pool export stayed bounded at 640 rows, then spent most of
  its time resolving order-spend `TxRecord`s through random off-heap tx lookups. The next source
  export must use the spend point's block hash through `ImmutableDb.get(hash)` before falling back to
  tx-index lookup.
- [x] Keep the third sparse attempt tracked as a block-lookup blocker until rerun evidence replaces
  it: `/home/angerman/cardano-bean-933c9f127`, run id `20260627T071841Z`, was stopped after about 33
  minutes. It reached the same bounded 640 current pool rows, but `ImmutableDb.get(hash)` still read
  full block bytes for every spent order candidate. The next source export must use the in-memory
  `ImmutableDb.blockNo(hash)` accessor for candidate grouping.
- [x] Keep the fourth sparse attempt tracked as a candidate-input lookup blocker until rerun
  evidence replaces it: `/home/angerman/cardano-bean-5f7d48bea`, run id `20260627T080248Z`, was
  stopped after `3h55m16s`. It used `ImmutableDb.blockNo(hash)` and proved the pool phase stayed
  bounded at 640 rows, but it still decoded candidate transactions through the generic context
  decoder and repeatedly hit `OffHeapIndex.getMatch` for candidate inputs. At stop time
  `dex_swap.jsonl.tmp` had 10,196 rows; the partial raw/filter dirs were removed. The next source
  export must include `9b9f9441a`, which carries consumed order datums and previous pool states from
  the sparse scans and avoids candidate-input random reads.
- [x] Rerun the sparse Sundae fast backfill on Box B from a source export at or after `9b9f9441a`,
  then require helper exit, validated `sundae-v3-backfill.properties`, non-zero filtered swaps with
  populated `order_ref`, ClickHouse staging/promotion, and public `/v1/dex/*` plus CNT/CIP-26
  evidence before declaring Sundae deployed.
- [x] Keep the fifth sparse attempt tracked as an order-datum scan blocker until rerun evidence
  replaces it: `/home/angerman/cardano-bean-cf801170f`, run id `20260627T120000Z`, was stopped after
  `9m23s` before writing raw files. It included the candidate-input lookup fix, but still scanned
  every Sundae order match and fetched datum hashes before knowing whether the scoop tx also spent a
  Sundae pool. The next source export must include `39d67a50a`, which prefilters order datum reads by
  pool-spend tx id and keeps the candidate-input random-read fix.
- [x] Rerun the sparse Sundae fast backfill on Box B from a source export at or after `39d67a50a`,
  then require helper exit, validated `sundae-v3-backfill.properties`, non-zero filtered swaps with
  populated `order_ref`, ClickHouse staging/promotion, and public `/v1/dex/*` plus CNT/CIP-26
  evidence before declaring Sundae deployed.
- [x] Keep the sixth sparse attempt tracked as an order-secondary scan blocker until rerun evidence
  replaces it: `/home/angerman/cardano-bean-5eaafafde`, run id `20260627T121300Z`, was stopped after
  `42m41s`. It completed the first pool-policy pass at 640 current rows, but the order pass still
  used the generic payment-credential streamer and walked full order matches after filtering by
  pool-spend tx id. The next source export must include `5b182af30`, which streams spent
  payment-credential entries by checking the spend-side store before reading the full create record.
- [x] Rerun the sparse Sundae fast backfill on Box B from a source export at or after `5b182af30`,
  then require helper exit, validated `sundae-v3-backfill.properties`, non-zero filtered swaps with
  populated `order_ref`, ClickHouse staging/promotion, and public `/v1/dex/*` plus CNT/CIP-26
  evidence before declaring Sundae deployed.
- [x] Keep the seventh sparse attempt tracked as a whole-order-history scan blocker until rerun
  evidence replaces it: `/home/angerman/cardano-bean-0dbf111ff`, run id `20260627T130100Z`, was
  stopped after `42m20s`. It completed the first pool-policy pass at 640 rows and used the spent
  order stream, but still walked every historical Sundae order secondary entry. The next source
  export must include `43cf0cef7`, which derives order candidates from `spentBy(spendingTx)` for
  txs that spent a Sundae pool instead of scanning the whole order credential history.
- [x] Rerun the sparse Sundae fast backfill on Box B from a source export at or after `43cf0cef7`,
  then require helper exit, validated `sundae-v3-backfill.properties`, non-zero filtered swaps with
  populated `order_ref`, ClickHouse staging/promotion, and public `/v1/dex/*` plus CNT/CIP-26
  evidence before declaring Sundae deployed.
- [x] Keep the eighth sparse attempt tracked as a broad pool-spend tx-set blocker until rerun
  evidence replaces it: `/home/angerman/cardano-bean-466c26825`, run id `20260627T134900Z`, was
  stopped after `43m36s`. It completed the first pool-policy pass at 640 rows and switched to the
  spending-tx index, but the tx set was still built from broad pool-policy matches before validating
  the spent pool datum. The next source export must include `c88d4297e`, which validates spent pool
  states during the first pool pass and feeds only decoded Sundae pool-spend txs into order lookup.
- [x] Rerun the sparse Sundae fast backfill on Box B from a source export at or after `c88d4297e`,
  then require helper exit, validated `sundae-v3-backfill.properties`, non-zero filtered swaps with
  populated `order_ref`, ClickHouse staging/promotion, and public `/v1/dex/*` plus CNT/CIP-26
  evidence before declaring Sundae deployed.
- [x] Keep the ninth sparse attempt tracked as a pool-spend lookup blocker until rerun evidence
  replaces it: `/home/angerman/cardano-bean-2d9c5c265`, run id `20260627T144000Z`, was stopped after
  `44m04s`. It reached the bounded 640 current pool rows, then spent about 14 minutes in
  `OffHeapIndex.spentBy` / `resolve` for decoded pool-spend txs without producing swap rows. The next
  source export must include `fd842755e`, which streams off-heap `spentBy` values without list
  materialization and emits progress counters for `pool_spending_txs`, processed txs, order
  candidates, candidate txs, and candidate blocks.
- [x] Rerun the sparse Sundae fast backfill on Box B from a source export at or after `fd842755e`,
  then require helper exit, validated `sundae-v3-backfill.properties`, non-zero filtered swaps with
  populated `order_ref`, ClickHouse staging/promotion, and public `/v1/dex/*` plus CNT/CIP-26
  evidence before declaring Sundae deployed.
- [x] Keep the tenth sparse attempt tracked as the 480k pool-spend tx blocker until rerun evidence
  replaces it: `/home/angerman/cardano-bean-82cabc2dc`, run id `20260627T153100Z`, was stopped after
  the new instrumentation emitted `pool_candidates=556613`, `pool_rows=665`,
  `pool_spending_txs=480135`, and `pool_spend_blocks` from the decoded pool scan, then spent about
  11 minutes in the streamed per-tx lookup loop without reaching the first 24k progress checkpoint.
  The next source export must include `61d73e1d0`, which groups decoded pool-spend txs by block number
  during the pool scan and inspects matching scoop tx inputs from block-ordered reads instead of
  issuing one secondary-index lookup per pool-spend tx.
- [x] Rerun the sparse Sundae fast backfill on Box B from a source export at or after `61d73e1d0`,
  then require helper exit, validated `sundae-v3-backfill.properties`, non-zero filtered swaps with
  populated `order_ref`, ClickHouse staging/promotion, and public `/v1/dex/*` plus CNT/CIP-26
  evidence before declaring Sundae deployed.
- [x] Keep the eleventh sparse attempt tracked as a scoop-input lookup blocker until rerun evidence
  replaces it: `/home/angerman/cardano-bean-1159d229f`, run id `20260627T161900Z`, was stopped after
  the block-grouped phase reached `pool_spending_txs=480135` across `pool_spend_blocks=396803`, then
  spent several minutes in `OffHeapIndex.getMatch` while resolving every input of matching scoop txs.
  The next source export must include `9ca2aaf51`, which restricts input lookups to SPEND redeemer
  inputs, skips the known previous pool input refs, and logs progress every roughly 1% / max 5,000
  processed pool-spend txs.
- [x] Rerun the sparse Sundae fast backfill on Box B from a source export at or after `9ca2aaf51`,
  then require helper exit, validated `sundae-v3-backfill.properties`, non-zero filtered swaps with
  populated `order_ref`, ClickHouse staging/promotion, and public `/v1/dex/*` plus CNT/CIP-26
  evidence before declaring Sundae deployed.
- [x] Keep the twelfth sparse attempt tracked as a current-pool tx-record lookup blocker until rerun
  evidence replaces it: `/home/angerman/cardano-bean-75cdc9f40`, run id `20260627T170300Z`, was stopped
  after `5m09s` and its partial raw/filter directories were removed. It wrote only 62 temp pool rows
  before the stack showed `SundaeV3FastBackfill.requireTx` resolving full tx records for current pool
  outputs during the pool pass, with RSS above 21 GB. The next source export must include `e1fd0e21f`,
  which uses `BlockLookup.blockNo(match.createdAt())` for current pool rows and falls back to
  `index.tx()` only when the block store cannot map the creation point.
- [x] Rerun the sparse Sundae fast backfill on Box B from a source export at or after `e1fd0e21f`,
  then require helper exit, validated `sundae-v3-backfill.properties`, non-zero filtered swaps with
  populated `order_ref`, ClickHouse staging/promotion, and public `/v1/dex/*` plus CNT/CIP-26
  evidence before declaring Sundae deployed.
- [x] Keep the thirteenth sparse attempt tracked as a broad policy-scan fanout blocker until rerun
  evidence replaces it: `/home/angerman/cardano-bean-250c90252`, run id `20260627T171116Z`, was stopped
  after `2m39s` and its partial raw/filter directories were removed. It no longer hit
  `SundaeV3FastBackfill.requireTx`; the stack showed `OffHeapIndex.forEachMatchByPolicy` resolving
  every broad policy secondary entry before the pool NFT label filter, with the temp pool file again
  stuck at 62 rows and RSS above 22 GB. The next source export must include `d69649c82`, which exposes
  an LSM key-prefix stream and scans only encoded asset keys beginning with the Sundae pool NFT prefix
  `pool_policy || 000de140`.
- [x] Rerun the sparse Sundae fast backfill on Box B from a source export at or after `d69649c82`,
  then require helper exit, validated `sundae-v3-backfill.properties`, non-zero filtered swaps with
  populated `order_ref`, ClickHouse staging/promotion, and public `/v1/dex/*` plus CNT/CIP-26
  evidence before declaring Sundae deployed.
- [x] Keep the fourteenth sparse attempt tracked as a random prefix-match read blocker until rerun
  evidence replaces it: `/home/angerman/cardano-bean-6013a8ff1`, run id `20260627T172056Z`, was stopped
  after `7m18s` and its partial raw/filter directories were removed. The prefix source avoided the
  broad policy scan and kept RSS near 8 GB, but the stack stayed in
  `OffHeapIndex.forEachMatchByAssetPrefix` calling `LsmSortedStore.get` for each pool-state ref, so
  no `pool_scan_done` or temp rows appeared. The next source export must include `785550ef2`, which
  batches the prefix ref keys, sorts/deduplicates them, and reads both `matches` and `spentAt` in
  sorted ref-key order before decoding matches.
- [x] Rerun the sparse Sundae fast backfill on Box B from a source export at or after `785550ef2`,
  then require helper exit, validated `sundae-v3-backfill.properties`, non-zero filtered swaps with
  populated `order_ref`, ClickHouse staging/promotion, and public `/v1/dex/*` plus CNT/CIP-26
  evidence before declaring Sundae deployed.
- [x] Keep the fifteenth sparse attempt tracked as a linear sorted-run gap-scan blocker until rerun
  evidence replaces it: `/home/angerman/cardano-bean-48daa9a5b`, run id `20260627T173605Z`, was stopped
  after `7m29s` and its partial raw/filter directories were removed. The stack moved into the intended
  batched sorted-ref path, but `SortedRun.forEachValueBySortedKeys` was incrementing through large
  gaps in the match run and still produced no `pool_scan_done` or temp rows. The next source export
  must include `778cc0299`, which changes sorted-run batch lookup to jump with a bounded lower-bound
  search from the current position instead of walking every intervening record.
- [x] Rerun the sparse Sundae fast backfill on Box B from a source export at or after `778cc0299`,
  then require helper exit, validated `sundae-v3-backfill.properties`, non-zero filtered swaps with
  populated `order_ref`, ClickHouse staging/promotion, and public `/v1/dex/*` plus CNT/CIP-26
  evidence before declaring Sundae deployed.
- [x] Keep the sixteenth sparse attempt tracked as an unresolved pre-output batch lookup blocker:
  `/home/angerman/cardano-bean-fe6dbd516`, run id `20260627T174723Z`, was stopped after `9m10s` and
  its partial raw/filter directories were removed. The stack remained in
  `SortedRun.lowerBoundFrom`/`SortedRun.lowerBound` inside the batched ref-key lookup and still
  produced no `pool_scan_done` or temp rows. The next implementation step must add pool-scan progress
  visibility and replace the pre-output batch exact-match lookup with a path that does not require
  many random or binary-search reads over the full `matches` run before any observable progress.
- [x] Rerun the sparse Sundae fast backfill on Box B only after that next implementation step lands,
  then require helper exit, validated `sundae-v3-backfill.properties`, non-zero filtered swaps with
  populated `order_ref`, ClickHouse staging/promotion, and public `/v1/dex/*` plus CNT/CIP-26
  evidence before declaring Sundae deployed.
- [x] Keep the seventeenth sparse attempt tracked as a first-chunk lower-bound blocker until rerun
  evidence replaces it: `/home/angerman/cardano-bean-972b6469e`, run id `20260627T180422Z`, was
  stopped after `3m45s` and its partial raw/filter directories were removed. The new pool-scan
  progress counters were present, but no temp files or progress rows appeared because the stack was
  still inside `OffHeapIndex.emitAssetPrefixBatch` calling `SortedRun.lowerBoundFrom`/`lowerBound` on
  the first exact-key batch. The next source export must include `5156958c1`, which removes the
  batched exact-match lookup for asset-prefix streams and instead joins the prefix refs with one
  sequential `spentAt` scan plus one sequential `matches` scan before decoding matches.
- [x] Rerun the sparse Sundae fast backfill on Box B from a source export at or after `5156958c1`,
  then require helper exit, validated `sundae-v3-backfill.properties`, non-zero filtered swaps with
  populated `order_ref`, ClickHouse staging/promotion, and public `/v1/dex/*` plus CNT/CIP-26
  evidence before declaring Sundae deployed.
- [x] Keep the eighteenth sparse attempt tracked as an order-input random-read blocker until rerun
  evidence replaces it: `/home/angerman/cardano-bean-74c89a93e`, run id `20260627T181326Z`, was
  stopped after `19m58s` and its partial raw/filter directories were removed. This run proved the
  sequential pool-prefix path by reaching `pool_scan_done pool_candidates=482328 pool_rows=665
  pool_spending_txs=480135`, but then moved into `SundaeV3FastBackfill.export` calling
  `OffHeapIndex.getMatch`/`SortedRun.get` for redeemer input refs one at a time during order
  discovery. The next source export must include `b13a1e45e`, which collects possible order input
  refs during the pool-spend block scan and resolves them through the sorted off-heap bulk
  `forEachMatchByRefs` path.
- [x] Rerun the sparse Sundae fast backfill on Box B from a source export at or after `b13a1e45e`,
  then require helper exit, validated `sundae-v3-backfill.properties`, non-zero filtered swaps with
  populated `order_ref`, ClickHouse staging/promotion, and public `/v1/dex/*` plus CNT/CIP-26
  evidence before declaring Sundae deployed.
- [x] After the Sundae/non-Minswap backfill writes populated `order_ref` rows, capture public
  `/v1/dex/trades` evidence that order refs, gross input/output, minimum output, payout, fee side,
  decoded labels, and `/v1/dex/coverage` all agree.
- [x] Add the additive Sundae order-detail model: `DexTrade` optional order detail, consumed
  `order_ref`, projection-bundle backward compatibility, tracker dedupe that preserves one row per
  consumed order, and explicit defaults for Minswap/legacy rows.
- [x] Add the ClickHouse order-detail storage path: idempotent `dex_swap` schema migration for
  `order_ref`, gross input/output, minimum output, payout, and fee-side columns; export/load rows from
  `DexCntEnricher`; and update duplicate-row verification so distinct order refs in one tx are not
  false positives.
- [x] Serve Sundae order-detail fields through the public API before any Sundae registration:
  Worker SQL, `/v1/dex/trades` JSON shape, route-level tests, and compatibility expectations for
  deployments where existing rows have empty order-detail columns.
- [x] Add a pure UI/panel formatter for exact order-detail rows:
  order ref, gross input/output, min output, payout, and fee side must be readable without confusing
  aggregate pool-delta rows for exact order fills.
- [x] Wire the order-detail formatter into a visible per-pair/trade panel without enabling non-Minswap
  coverage: the public SPA now renders recent `/v1/dex/trades` rows for the selected network's top
  pair, showing aggregate fallback rows today and exact order detail when `order_ref` is populated.
- [x] Verify the Sundae order-detail slice with focused local regression tests:
  `SundaeSwapV3TradeDecoderTest`, `DexCntEnricherTest`, `DexTradeTrackerTest`,
  `CntDexExportMainTest`, `ProjectionBundleStoreTest`, Worker SQL/route tests, and public evidence
  shell-test coverage.
- [x] After deploying an order-detail-capable Worker/schema/backfill, run
  `scripts/cip26-public-evidence.sh` against the public API and archive route evidence for
  `/v1/dex/trades` rows that include populated order-detail fields. Closed by the 2026-06-28 public
  Sundae evidence run with `--require-dex-order-detail`.
- [x] Add an opt-in public evidence guard for the populated order-detail proof step:
  `scripts/cip26-public-evidence.sh --require-dex-order-detail` now fails closed unless
  `/v1/dex/trades` has at least one non-empty `order_ref` row with positive gross/minimum/payout
  fields, fee side, and decoded asset/pair labels. The guard derives candidate pair keys from
  `/v1/dex/pairs`/`/v1/dex/pools` before querying pair-scoped `/v1/dex/trades`, matching the Worker
  route contract. The production evidence todo above is closed by the SundaeSwap V3 public
  backfill/load.
- [x] Harden the order-detail public evidence guard so payout evidence cannot contradict the minimum
  receive field: rows with `order_payout < order_min_output` now fail closed, and the shell regression
  suite covers an `order-payout-below-min` route fixture. This is local evidence hardening only; future
  public DEX reload/deploy evidence remains recurring.
- [ ] After every DEX protocol backfill, audit public pair labels for raw fragment displays such as
  `7ccb5f1c63/be18c25cdb`; fix the row via CIP-26, CIP-67/CIP-68, printable asset-name decoding,
  curated protocol metadata, or an explicit shortened raw fallback, and keep the exact sample in
  route/UI regression fixtures.
- [x] Add the reusable public-route regression and evidence check for DEX pair labels after every
  Worker/static deploy and ClickHouse DEX reload: `scripts/dex-pair-label-audit.sh` samples
  `/v1/dex/pools` and `/v1/dex/pairs`, rejects naked pool-NFT/CIP-67 label prefixes, bare raw hex
  fragments, full raw asset ids, fingerprints, and missing `pair_label` fields, while recording
  explicit shortened raw fallbacks for nameless native assets. The operational evidence helper now
  archives this audit on every DEX/CNT evidence run.
- [x] Extend `scripts/cip26-public-evidence.sh` and its shell tests to cover `/v1/dex/pairs` and
  `/v1/dex/coverage`: require the expected protocol set for the current production coverage, reject
  naked pool-NFT/CIP-67 prefixes such as `000de140`/`0014df10`, and keep the reported
  `7ccb5f1c63/be18c25cdb` label class as a public evidence guard.
- [x] Add Worker route-level regression coverage for `/v1/dex/pairs` decoded labels so a stale
  deploy, stale ClickHouse load, or missing label fallback is caught before public release.
- [x] Add the fail-closed operator command for the post-DEX export/load/backfill operational evidence
  row: `scripts/dex-cnt-operational-evidence.sh` captures `dex_pool_state`, `dex_swap`, and
  `cnt_asset` counts, ClickHouse protocol counts, public `/v1/dex/pools`, `/v1/dex/coverage`,
  `/v1/cnt/tokens`, Worker version, and the public route evidence transcript. Future operator runs
  still use this after every DEX/CNT reload before treating empty public `/v1/dex/*` rows as decoder
  gaps.
- [x] Add local fake-ClickHouse coverage for `cnt-dex-verify.sh`:
  `scripts/test/cnt-dex-verify-test.sh` now proves the verification command rejects invalid network
  names, invalid `REQUIRE_CIP26_METADATA`, zero trimmed CIP-26 metadata when required, duplicate
  `dex_swap` and `dex_orderbook_fill` groups, and JSONL/ClickHouse row-count mismatches. The script's
  metadata predicate now trims ticker/name, matching the newer operational evidence path. This
  strengthens the recurring operator gate without closing any future production reload evidence.
- [x] Track top-CNT label quality as an operational gate, not a one-time bug:
  `scripts/cnt-label-audit.sh` covers the exact reported
  `asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9` case, validates label priority
  `CIP-26 ticker/name -> printable asset name -> shortened raw fallback`, records raw supply plus
  decimals-adjusted display evidence, and is archived by `scripts/dex-cnt-operational-evidence.sh`.
- [ ] Keep the CIP-26 registry metadata path in the recurring production todo flow: refresh the Box B
  mirror, run the CNT-only reload helper with `--registry-mirror` so the exporter receives
  `--cip26-dir`, validate non-zero registry rows before promotion, staged-swap ClickHouse, and capture
  public `/v1/cnt/*` evidence so top-CNT labels do not regress to fingerprints or raw asset IDs.
- [x] Harden CIP-26 mirror provenance before future recurring reloads:
  `cip26-registry-refresh.sh` now writes a deterministic `mappings_sha256` over sorted registry
  mapping paths and bytes, and `cip26-cnt-reload.sh` validates that digest before export/promotion
  when reusing a mirror. Shell regressions cover fresh mirrors, missing digest metadata, and digest
  mismatch. This strengthens the recurring production gate above without closing any future reload
  evidence requirement.
- [ ] If a public CNT row appears to lack CIP-26 metadata, first verify the active registry mirror
  commit, export command includes `--cip26-dir`, staged table has `cip26_rows > 0`, and
  `scripts/cip26-public-evidence.sh` passes before treating it as an unknown/unregistered asset
  fallback.
- [ ] Make mainnet mempool body capture deterministic, not opportunistic: run the controlled-node
  inbound feed, prove `tx_body_seen` and object-store body availability, and archive dated evidence
  under `lode/reports/`.
- [ ] Prove live pending/filled DEX orders end-to-end on mainnet when organic alpha coverage permits:
  captured body, decoded order intent, `pending_order` stream frame, consumed-output reconciliation,
  `filled_order`/reconcile evidence, and public UI rendering. Do not execute trades for this proof.
- [x] Add deterministic local pending-order evidence packaging that runs the real
  `PendingDexOrderPushSink` against local coordinator/Chain Hub mocks and writes
  `tx-body-seen.jsonl`, `coordinator-fetches.tsv`, `pending-order-posts.jsonl`,
  `stream-frames.txt`, and `summary.properties`. This is local synthetic evidence only; it does not
  close the live mainnet controlled-node proof above.
- [x] Harden local pending-order summary correlation:
  `pending-order-local-evidence.sh` now requires `summary.properties` `network`, `pending_tx_id`, and
  `spending_tx_id` to match the `tx-body-seen.jsonl` rows, and requires pending-order POST tx ids to
  match the summarized pending order. Shell regressions cover summary network drift and summary tx-id
  drift, and the real local evidence task passes. Live mainnet body capture and pending/filled UI
  proof remain open above.
- [ ] Preserve linear integration when this branch lands on `master`: rebase or fast-forward only, no
  merge commits.

- [x] Deploy additive API/UI labels for DEX and CNT rows: preserve raw `policy.assetNameHex`/fingerprint
  fields, add `asset_*_label`, `pair_label`, `asset_name_label`, and `label` fallbacks from printable
  on-chain asset-name bytes. Verified live: `PAW/CHICOIN`, `SNEK/ADA`, and top CNT `HOSKY`.
- [x] Choose and provision the production CIP-26 source on Box B: a stable local mirror of
  `cardano-foundation/cardano-token-registry/mappings`, with path and source commit recorded in lode:
  `/srv/bean-index/cip26-registry/mappings`, commit
  `62c3a2ef67aa4561d9c5e379e1724051a1d219e9`, `7966` mappings, refreshed
  `2026-06-26T13:37:47Z`.
- [x] Add an operator refresh command/script for that CIP-26 mirror so registry updates are reproducible
  and not an ad-hoc `git clone` step: `scripts/cip26-registry-refresh.sh`.
- [x] Update `bean-index` README/runbook export commands to include `--cip26-dir=<mappings-dir>` for
  production CNT exports.
- [x] Add an exporter warning when CNT rows are emitted without `--cip26-dir`, because empty
  `ticker`/`name`/`decimals` is degraded output, not a fully enriched export.
- [x] Run a small CIP-26 sample export locally and assert registered assets populate `ticker`, `name`, and
  `decimals` while unregistered assets still fall back cleanly (`CntDexExportMainTest`).
- [x] Rerun mainnet CNT-only export with `--cnt-only --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx`
  and `--cip26-dir=<mappings-dir>`.
- [x] Validate the resulting mainnet CIP-26 export before any ClickHouse write: final
  `cnt_asset.jsonl` exists, row count matches the previous mainnet key count, registry-enriched rows
  are non-zero, and no partial `.tmp`-only output is accepted.
- [x] Add a regression test/fix for `--cnt-only`: the exporter must not emit or rewrite
  `dex_pool_state.jsonl(.tmp)`, `dex_swap.jsonl(.tmp)`, or `dex_orderbook_fill.jsonl(.tmp)` and must
  skip the DEX backfill path.
- [x] Reload/replace ClickHouse `sentry.cnt_asset` from the CIP-26-enriched export without duplicating old
  rows or regressing holder/supply counts.
- [x] Verify public `/v1/cnt/tokens?network=mainnet` and `/v1/cnt/token` expose non-empty
  `ticker`/`name`/`decimals` for registered assets, with decoded asset-name fallback still present.
- [x] Turn CIP-26 mirror refresh plus CNT-only staged ClickHouse replacement into a recurring
  production operation or explicit operator cadence, with the registry source commit, export path,
  staged-swap validation, and public `/v1/cnt/*` evidence recorded for every run:
  `scripts/cip26-cnt-reload.sh` is the canonical weekly/urgent-fix operator command and is covered by
  `scripts/test/cip26-cnt-reload-test.sh`.
- [x] Verify the production top-CNT rows after the CIP-26 reload: the primary label must prefer
  registry ticker/name, then printable asset-name bytes, then an explicit shortened raw id/fingerprint;
  include evidence for the previously raw-looking `asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9`
  row and confirm raw supply versus decimal-adjusted supply formatting.
- [x] Add route-level and panel-format regression coverage for that
  `asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9` top-CNT case after the enriched row is available.
- [x] Audit existing mainnet DEX pair labels that still look like short hex fragments
  (`7ccb5f1c63/be18c25cdb`-style). For each sample, decide whether the fix is CIP-26 metadata,
  printable-name decoding, a curated alias, or a new protocol decoder/backfill; add the samples as
  regression fixtures before changing the renderer/exporter.
- [x] Re-audit the public mainnet DEX pool response for the reported
  `7ccb5f1c63/be18c25cdb`-style pair labels: capture the raw `/v1/dex/pools?network=mainnet`
  row, identify whether the deployed Worker/static bundle is stale, the ClickHouse row lacks enriched
  asset metadata, or the pair is falling through to an unprintable raw-id fallback, then add/adjust a
  route-level regression fixture before fixing the renderer/exporter/deploy path.
- [x] Re-audit the public top-CNT response for the reported
  `asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9` raw-looking label and
  `153340 / 10000000000000001` display: capture `/v1/cnt/tokens?network=mainnet`, verify the active
  ClickHouse table has the CIP-26-enriched ticker/name/decimals for that asset, and fix whichever
  stage is stale (registry mirror, CNT export, staged ClickHouse swap, Worker response, or panel
  formatter).
- [x] Audit the production CIP-26 metadata load end-to-end after the public label regression report:
  record the active registry mirror commit, export command including `--cip26-dir`, staged table name,
  loaded `assets_with_registry_metadata` count, and public route evidence; add a fail-closed operator
  check so an unenriched CNT export cannot be promoted over the enriched table.
- [x] Add public-route regression coverage for short raw DEX pair fallbacks and top-CNT label priority
  using the exact reported samples, so a stale deploy or missing CIP-26 load cannot reintroduce
  `7ccb5f1c63/be18c25cdb` pair labels or fingerprint-only CNT labels as the primary display text.
- [ ] Make mainnet inbound mempool capture deterministic by connecting a controlled cardano-node to the
  sentry inbound port via `localRoots` as described in
  [sentry-mempool-feed.md](../runbooks/sentry-mempool-feed.md), or by registering the sentry as a
  normal relay peer.
- [x] Update `cloud/sentry-fly/README.md` so it no longer describes the current Fly agent as
  outbound-only; it must document the live inbound ports, controlled-node `localRoots` path, and
  `global-dedup` body upload expectation.
- [x] Wire production `bean-sentry-ingest` NixOS options for ClickHouse, Chain Hub, coordinator URL,
  and secret token/password files so pending-order pushing is not dependent on ad-hoc properties
  overrides.
- [ ] Capture a dated deterministic mempool evidence package under `lode/reports/`: controlled-node
  topology, Fly inbound logs, redacted ingest config, ingest journal, ClickHouse `tx_id_seen` and
  `tx_body_seen` counts, raw-object keys, coordinator body fetch proof, public mempool JSON, stream
  output, pending/filled order events, and reconcile proof.
- [x] Capture public evidence that the known-mempool observatory panel has fresh `last_seen`
  timestamps and correct body-availability status after the inbound mempool feed is live.
- [x] Verify the known-mempool panel body column against live rows: `have_body`, `size_bytes`,
  `sensors`, and relative age must be visible and must describe body availability rather than raw
  body contents.
- [x] Add local known-mempool route/UI regression coverage for body-captured and id-only rows,
  including `last_seen`, `size_bytes`, `sensors`, `have_body`, hidden size for id-only rows, and
  relative-age/body-availability rendering.
- [ ] Prove the pending-order stream/reconcile path with live inbound mempool traffic, including at
  least one decoded pending Minswap order and one consumed-output reconciliation.
- [x] Add a positive `PendingDexOrderPushSink` regression fixture with a real encoded Minswap V1
  transaction body fetched from the coordinator mock, proving a posted `pending_order` event with
  decoded `intent`.
- [x] Add a local `PendingDexOrderPushSink` filled-order regression: after one fetched Minswap V1
  order body posts `status:"pending"`, a later fetched body that spends the same order output posts
  `status:"filled"` with the original decoded intent. The live inbound mainnet proof above remains
  open.
- [x] Add a repeatable local evidence command for the same path:
  `scripts/pending-order-local-evidence.sh` runs `:sentry-ingest:pendingOrderEvidence`, requires both
  pending and filled events with decoded intents, and writes a portable evidence bundle. The wrapper
  has positive and negative regression coverage in `scripts/test/pending-order-local-evidence-test.sh`.
- [x] Update the public stream client to handle `pending_order` frames from Chain Hub so the proof can
  be visible in the UI, not only in raw WebSocket/SSE capture.
- [x] Add local decoded intent plumbing for pending-order overlay events: `DexDef.decodeOrderIntent`,
  optional `PendingDexOrder.intent`, additive `intent` JSON in the pending/filled stream event,
  Cloudflare Worker schema validation for that optional intent, Minswap V1 `SwapExactIn`/`SwapExactOut`
  synthetic decoder coverage, and Sundae custom-registry intent coverage. The live mainnet proof above
  remains open until inbound mempool rows carry real decoded orders and reconciliation events.
- [x] Harden pending-order consumed-output reconciliation by replacing the current string-format
  dependency between `PendingOrders.key()` and `Transaction.Input.toString()` with a typed helper and
  regression test, so filled-order updates cannot break if ledger input rendering changes.
- [x] Document the current production DEX coverage in the API/runbook: Minswap V1/V2 + SundaeSwap V3
  rows are expected until the next protocol-specific `DexDef` modules are implemented and the
  ClickHouse export is backfilled.
- [x] Record the public Sentry API base and route examples so `/v1/dex/*`, `/v1/cnt/*`,
  `/v1/dex/coverage`, and `/v1/mempool` are discoverable outside the dashboard:
  `https://sentry-api.kalxas.com`.
- [x] Research SundaeSwap V3 pool/order identifiers and datum shapes in
  [sundaeswap.md](../research/dex/sundaeswap.md); golden vectors remain separate open work.
- [x] For SundaeSwap V3, document script hash/pool NFT policy, CIP-67 labels, pool datum fields,
  protocol-fee subtraction, order credential(s), and confidence/source links in
  `lode/research/dex/sundaeswap.md`.
- [x] SundaeSwap V3 local real non-swap order fixture coverage is complete for the currently pinned
  `Deposit`, `Withdrawal`, `Donation`, and `Strategy` datums: durable fixture files exist under
  `bean-index/src/test/resources/dex/sundae-v3/orders/`, `SundaeSwapV3OrderDecoderTest` classifies
  them as non-swap order kinds, and `PendingOrderDetector` covers their real base/enterprise order
  addresses without emitting swap intent.
- [ ] Complete remaining SundaeSwap V3 golden-vector coverage: ADA/token and token/token swap fixtures
  are pinned below, and the first real non-swap pool-spend plus gross-output oracle rows are now
  pinned. The official current-state app/API comparison row is also pinned, but `Record` order datums,
  remaining non-swap pool-spend variants, and full external fee/payout breakdown rows remain missing.
- [ ] Complete durable SundaeSwap V3 fixture files under
  `bean-index/src/test/resources/dex/sundae-v3/` instead of embedding more long hex strings in Java
  tests: remaining gaps are `Record` order datums, fee-withdraw/update/donation/record pool spends,
  and full oracle fee/payout comparison metadata. Real asymmetric pool-state, asymmetric trade
  fee-side, gross-output oracle, official current-state comparison, non-swap order, and
  deposit/withdrawal pool-spend fixture slices are now checked.
- [x] Add a SundaeSwap V3 fixture inventory guard so future pool/order/scoop/pool-spend/oracle
  fixture changes must update the local manifest and cannot silently lose track of the remaining gaps.
- [x] Promote the existing live SundaeSwap V3 ADA/ChairmanMeow pool fixture into a durable resource
  file under `bean-index/src/test/resources/dex/sundae-v3/pools/`; the broader fixture todo remains
  open until tx refs, order/scoop, non-swap, redeemer, and oracle rows are captured.
- [x] Fetch and pin the Koios/source data for the additional SundaeSwap V3 ADA/token pool candidate
  `47dfc0dd87b7cd3cd5e922e14fc2ba4819269c8da3710d51d329d3d456a12dc6#0`, including address, full
  value, inline datum/hash, slot/block, pool id, reserves, and fee.
- [x] Fetch and pin the SundaeSwap V3 token/token scoop candidate
  `ecbc105be75abe9c8bb6925943a5ff0e973bec30ccd7feaa001dc4f9e8a9606f`, including old/new pool UTxOs,
  consumed order `11cc2058b7df4c9d4f05832bddc3cd39d7a4c165f690d85bcfd7595e9b7310d8#0`, datum
  bytes, pool deltas, and expected swap-order values.
- [x] Fetch and pin the second SundaeSwap V3 token/token scoop regression candidate
  `9ecfe3e7514d30d5ec17bbe3714071c59fa1fc381e9ce07dbd19487342e764f0`, including old/new pool UTxOs,
  consumed order, datum bytes, pool deltas, and expected swap-order values.
- [x] Pin raw transaction CBOR/redeemer evidence for the SundaeSwap V3 scoop candidates before the
  transaction-context trade decoder consumes them; current durable fixtures cover pool and order datum
  bytes and now also carry full standalone `tx_cbor` plus expected input/output counts, redeemer
  counts, and spend redeemer indices. `SundaeSwapV3TradeDecoderTest` enforces those pinned raw
  transaction shapes for every current scoop fixture.
- [x] Pin and test real SundaeSwap V3 non-swap pool-spend fixtures for two `Deposit` candidates
  (`c3480c4327b97ca48a68c351404a3ced91786db5e04a239aa94e90f642e6d823`,
  `5adc961e1a9ce19f3fdf2549c2f34d15d6a8f5925e4fc55dfbe7266f2409bfb4`) and one `Withdrawal`
  candidate (`18db60e7c0627ff8775ec009e2a0643a37a8e12d3d2e673bc3dce4608d1008d6`). The fixtures
  carry old/new pool datums, consumed non-swap order datums, same-sign reserve deltas, and raw
  `tx_cbor`; `SundaeSwapV3PoolSpendFixtureTest` proves both the direct and context trade paths emit
  no swap rows.
- [x] Add a repeatable SundaeSwap V3 pool-spend audit command for the remaining non-swap variant
  search: `:bean-index:sundaeV3PoolSpendAudit` scans a complete off-heap/LSM index for spent decoded
  pool UTxOs, connects them to consumed order inputs and replacement pool outputs through secondary
  indexes, reports order kinds, reserve-delta classes, and pool-spend redeemer classes, and writes
  evidence before fail-closed `--require-non-swap-order`, `--require-order-kind=<kind>`, or
  `--require-after-pool-context` checks. This closes only the missing audit-tooling gap; real
  fee-withdraw/update/donation/record pool-spend fixture evidence remains open above.
- [x] Pin the first external decoded SundaeSwap V3 oracle comparison row from the official Sundae
  GraphQL historical data: the ADA/RobertKennedy fixture records order
  `8eeea4ec79d9a7c8386d42a06f2e4a21b33030d9a5d141d146df136e08084adf#0`, spent tx
  `8b4803f201b476db32e5a665d390f530f39a6bcb6272c1aebf797d11ced36e20`, slot `130028382`, offer
  `20205` RobertKennedy, minimum `148573` lovelace, and official decoded received `297168`
  lovelace.
- [x] Pin local on-chain payout-output anatomy for the same ADA/RobertKennedy oracle row without
  closing the external breakdown gate: the raw `tx_cbor` regression asserts output `#1` carries
  `297168` lovelace above the returned 2 ADA payout minimum and returns the 5 RobertKennedy tokens
  not consumed by the pool.
- [ ] Obtain fuller external decoded oracle/comparison rows for SundaeSwap V3 that include explicit
  fee-side, protocol-fee, and payout-output breakdowns. The pinned RobertKennedy oracle row is a
  gross-output comparison only.
- [x] Decide whether active `DexDef.decodePool`/`Pools.latestPerPool` must receive the full output and
  address so Sundae pool-state decoding can enforce the pool payment credential, or document why
  pool-NFT-only identification is sufficient for production.
- [x] Decide the production SundaeSwap V3 fee representation: either extend the model for directional
  bid/ask/protocol fees or deliberately reject/document rows whose bid and ask fee cannot fit the
  current symmetric `feeNumerator`/`feeDenominator` shape.
- [x] If directional fees are in scope, update `PoolState`, projection bundle persistence, `DexApi`,
  `DexCntEnricher`, ClickHouse schema/load verification, Cloudflare Worker responses, and differential
  scripts without regressing Minswap V1/V2 export/API rows.
- [x] Implement and test the SundaeSwap V3 pool-state decoder, including pool NFT label matching,
  datum asset ordering, ADA protocol-fee subtraction, and negative tests for wrong policy, missing pool
  NFT, wrong CIP-67 label, malformed/missing inline datum, extra traded assets, `protocol_fees > coin`,
  and datum pool-id mismatch.
- [x] Implement and test a bounded, pure SundaeSwap V3 `Swap` order-intent datum decoder for the
  pending-order path, covering pool id `Some`/`None`, ADA/native-asset singleton values, malformed
  datums, invalid singleton values, and all non-swap order constructors. Sundae mainnet registration
  is now complete and the default mainnet registry detects Sundae orders.
- [x] Implement and test the SundaeSwap V3 order/trade decoder, including pending-order intent decode
  in the production stream, consumed-output reconciliation fixtures, non-swap order variants, real
  on-chain order datums, and scoop-transaction reconstruction. This is complete for the context-only
  path: `SundaeSwapV3TradeDecoderTest` covers real NIGHT/USDM and NIGHT/USDA scoops plus
  malformed/redeemer/non-swap negatives, and `PendingDexOrderPushSinkTest` covers default-mainnet
  Sundae pending/filled stream events. Real non-swap fixtures and production backfill remain separate
  open todos below.
- [ ] Finish the pure SundaeSwap V3 order decoder's remaining real non-swap fixture gap: obtain a real
  `Record` datum and any still-missing stake-address variants. Real `Swap`, `Deposit`, `Withdrawal`,
  `Donation`, and `Strategy` order fixtures are already pinned below; base-address and
  enterprise-address detection is regression-tested through every pinned real non-swap fixture
  address. Public Koios current-UTxO plus bounded historical scans found no `Record` datum, so finish
  that item from Box B indexed chain data, a local db-sync/Koios mirror, or the repeatable
  `:bean-index:sundaeV3OrderAudit` full-index scan rather than public offset pagination. The audit
  writes a JSON artifact before failing `--require-record-order` or
  `--require-additional-stake-variant`, so missing evidence remains reviewable.
- [x] Add explicit SundaeSwap V3 order-kind classification for structurally valid synthetic order
  datums so readiness tests distinguish recognized non-swap variants from malformed data:
  `Strategy`, `Swap`, `Deposit`, `Withdrawal`, `Donation`, `Record`, and unknown detail
  constructors are classified, while `decodeSwapOrder` remains fail-closed for every non-swap kind.
  Real `Record` and broader stake-address variant evidence remain open in the todo above.
- [x] Add real consumed SundaeSwap V3 `Swap` order datum fixtures for the pure order-intent decoder:
  `swap-night-usdm-11cc.properties` and `swap-night-usda-d442.properties` decode offered and minimum
  received assets/amounts from mainnet inline datums. Non-swap real fixtures remain open.
- [x] Add a transaction-context SundaeSwap V3 trade decoder seam beside reserve-delta
  `Swaps.fromDelta()`: `SundaeSwapV3TradeDecoder` decodes the current pool output from a real scoop
  transaction and emits the aggregate `DexTrade` only when exactly one consumed `Swap` order datum
  agrees with pool id, direction, offer amount, and minimum received amount.
- [x] Thread the transaction-context trade decoder through `DexTradeTracker`, `DexCntEnricher`, and
  `CntDexExportMain` behind `--experimental-sundae-v3-context-trades`; consumed old-pool and order
  outputs are resolved only by `Transaction.Input` -> `OutputRef.of(input)` ->
  `QueryIndex.getMatch(ref)`, with inline and hash-only datum lookup. Sundae is now in
  `DexRegistry.mainnet()`, while trade emission still requires the transaction-context decoder.
- [x] Decide whether current `DexTrade`/`dex_swap` rows can faithfully represent Sundae order-level
  trades: no. The current row shape is an aggregate pool-delta trade and deliberately fails closed on
  multiple matching orders, so public order-level Sundae rows require a schema/API extension.
- [x] Extend `DexTrade`, ClickHouse schema/load verification, and Worker SQL/API responses for exact
  Sundae order-level gross input/output, payout, fee-side, and order-ref fields before public
  registration. Public panel formatting and production deploy/backfill evidence remain open in the
  missing-item ledger above.
- [x] Add initial `SundaeSwapV3TradeDecoderTest` coverage with two positive real scoop
  reconstructions plus negative no-order, wrong-order, duplicate matching order, and insufficient
  offer fixtures.
- [x] Extend `SundaeSwapV3TradeDecoderTest` with the remaining selected bid/ask fee-side evidence for
  an asymmetric real fixture. Current coverage includes non-swap rejection, malformed consumed-order and
  current-pool datum negatives, real scoop redeemer payload negatives, and gross-offer versus payout
  assertions. The real fixtures now also pin consumed order refs and prove they stay within the
  symmetric bid/ask fee gate; the ADA/RobertKennedy asymmetric fixture now pins tx
  `8b4803f201b476db32e5a665d390f530f39a6bcb6272c1aebf797d11ced36e20`, its old pool, current pool,
  consumed order, raw transaction, decoded B-in/A-out direction, and `ask` fee-side assertion.
- [x] Extend `DexCntEnricherTest`, `DexTradeTrackerTest`, `SwapsTest`, `DexGoldenVectorsTest`, and
  sentry `PendingDexOrderPushSinkTest` so Sundae trade and pending/filled events are covered by real
  fixtures and cannot silently fall back to Minswap-style reserve deltas. Current coverage includes
  real-fixture tracker/enricher/export plumbing, projection snapshot round-trip coverage, and
  registry tripwires, mainnet-registry Sundae pool golden vectors, and local Minswap pending/filled
  sink reconciliation. `PendingDexOrderPushSinkTest` also covers real Sundae order-datum
  pending/filled events through the default mainnet registry. Exact public order-level trade evidence
  remains tracked in the production backfill/public-route todos above.
- [x] Replace or extend reserve-delta-only swap reconstruction where needed so Sundae scoop
  transactions decode consumed order datums, payouts, gross input/output, and bid-vs-ask fee side
  correctly. The transaction-context trade decoder and order-detail schema/API path now cover public
  Sundae rows, including real asymmetric B-in/A-out `ask` fee-side fixture coverage.
- [x] Register SundaeSwap V3 in `DexRegistry` once the pool and order/trade paths have positive,
  negative, and regression tests.
- [x] Before SundaeSwap V3 registration/backfill, measure how many live Sundae pool states are skipped
  because bid and ask fees differ: the Box B mainnet audit found 11 asymmetric-fee candidates out of
  2070 pool candidates.
- [x] Resolve the Sundae V3 directional-fee gate before public registration/backfill: either complete
  the directional-fee schema/export/API/UI extension or record an explicit, reviewed exclusion policy
  for the 11 asymmetric-fee candidates from the archived mainnet audit.
- [x] Rerun the Box B pool audit with current directional-fee code and archive the new artifact:
  [sundae-v3-pool-audit-20260626T235956Z.json](../reports/sundae-v3-pool-audit-20260626T235956Z.json).
  The audit succeeds with non-zero `asymmetric_fees` and no `asymmetric_fees` failure status.
- [x] Apply the additive `dex_pool_state` bid/ask fee schema in production before the Sundae backfill,
  then run the filtered Sundae export/load and public evidence steps.
- [x] For Box B production loads, use `CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/` with the fixed
  helper rather than `clickhouse-client --multiquery`: ClickHouse 24.3 rejects `multiquery=1` over
  HTTP, so schema and staging SQL must be split into individual HTTP statements. Sundae production
  load used the HTTP path and the helper now carries the fixed anti-join predicate.
- [x] Add an operationally viable Sundae backfill mode before the next production attempt:
  `--sundae-v3-fast-backfill` exports current pool state from the off-heap index and replays only
  transaction-context trades for sparse blocks selected from spent order UTxOs. The old from-genesis
  path was measured at multi-day runtime on Box B and should not be used for Sundae production
  promotion.
- [x] Run the new sparse Sundae fast mode on Box B, validate non-zero filtered pools/swaps with
  populated `order_ref`, then load ClickHouse through the guarded staging helper.
- [x] Add or keep progress evidence for each future Sundae fast backfill phase: current pool rows,
  order candidates, decoded order rows, spent order rows, candidate txs, candidate blocks, decoded
  blocks, and swap rows. `CntDexExportMain` now writes `sundae-v3-fast-backfill.properties` beside raw
  JSONL exports, the guarded loader copies those counters into filtered evidence as `fast_*`, and the
  loader fails closed if the summary is missing or if `fast_pool_rows`/`fast_swap_rows` diverge from
  filtered row counts.
- [x] Add a repeatable SundaeSwap V3 pool audit command that scans an existing off-heap/LSM index,
  counts unspent pool candidates by decoder status, and reports directional-fee counts separately so
  the registration/backfill gate above is not a manual one-off query:
  `:bean-index:sundaeV3PoolAudit -PsundaeV3PoolAuditArgs="--off-heap-index=<dir>"`.
- [x] Rerun/backfill DEX export after registering SundaeSwap V3, load ClickHouse, and verify
  non-Minswap pool/trade rows appear publicly without regressing Minswap V1/V2 counts or labels.
- [x] After SundaeSwap V3 backfill, update `/v1/dex/coverage`, public observatory copy, and route tests
  so users can tell Sundae rows are included and not confused with Minswap-only coverage.
- [x] Research WingRiders identifiers, pool datum, order datum, fees, and script credentials; record the
  result under [`wingriders.md`](../research/dex/wingriders.md). Initial source trail and model gaps
  are recorded; official CDDL, adapter, contract, and serializer source revisions/blob hashes are
  pinned; and deployed mainnet policies/request hashes plus live pool/request UTxOs are recorded in
  the [WingRiders live identifier audit](../reports/2026-06-28-wingriders-live-identifier-audit.md).
  Golden vectors, external oracle rows, and implementation/backfill remain open below.
- [x] For WingRiders, decide initial protocol scope before implementation: constant-product pools only
  versus stableswap too, and how to represent swap/protocol/project/reserve fees, `agentFeeAda`, and
  any treasury/reserve subtraction in the current symmetric `PoolState`/ClickHouse model.
- [x] Capture initial WingRiders fixture seeds: live constant-product and stableswap pool/request datum
  bytes plus one constant-product ADA/WRT old/new swap pair with consumed WRT-to-ADA request.
- [x] WingRiders local golden-vector coverage is complete for the currently pinned constant-product
  families: real WRT-to-ADA, ADA-to-WRT, ADA-to-DJED, add-liquidity, withdraw-liquidity,
  treasury-extraction, and staking-reward fixtures are durable resources; synthetic compact request
  action negatives cover alternatives `1..6` plus a generic high alternative; hash-only request/pool
  outputs fail closed without losing order-address visibility; ADA-side and native asset-side treasury
  overflow negatives are covered; real enterprise/base request-address variants are covered; and
  official app/API comparison is captured for the committed ADA/WRT swap, add-liquidity,
  withdraw-liquidity, and real treasury/reward fixtures. This closes the local fixture/vector portion
  only; it does not close public WingRiders coverage.
- [ ] Capture any future WingRiders golden vectors not represented by the current fixture families:
  additional real non-swap pool spends or request variants if found, comparison rows for those future
  families, and any new negative fixtures beyond the existing unsupported-stableswap, compact-action,
  hash-only, treasury-overflow, and treasury/reward no-trade coverage. Public WingRiders coverage
  still requires the production backfill/load/deploy gate below.
- [x] Capture and test a WingRiders ADA-to-token opposite-direction swap fixture, including old/new
  pool refs, consumed request, treasury-adjusted reserve delta, pending-order intent, and aggregate
  trade/enricher regression coverage.
- [x] Capture and test a WingRiders add-liquidity non-swap fixture, including old/new pool refs,
  consumed request, same-sign treasury-adjusted reserve deltas, LP payout evidence, real non-swap
  request fail-closed behavior, and tracker/enricher regression coverage proving no swap row is
  emitted.
- [x] Capture and test a WingRiders withdraw-liquidity non-swap fixture, including old/new pool refs,
  consumed request, same-sign negative treasury-adjusted reserve deltas, returned ADA/WRT payout
  evidence, real non-swap request fail-closed behavior, and tracker/enricher regression coverage
  proving no swap row is emitted.
- [x] Capture and test WingRiders request/stableswap variants: a real ADA-to-DJED constant-product
  request decodes through pending-order detection, while real stableswap pool/request fixtures remain
  fail-closed outside the initial constant-product coverage.
- [x] Implement, test, and register the initial WingRiders V2 constant-product decoder locally:
  pool identification uses the constant-product validity token plus LP token, pool/order datum parsing
  follows the compact serializer V1 shape found in live fixtures, pool reserves subtract same-side
  treasury balances, stableswap remains fail-closed, and pending WRT-to-ADA, ADA-to-WRT, and
  ADA-to-DJED order intents decode from the compact request datum.
- [x] Prove WingRiders rows reach the local rich DEX API read model before production backfill:
  `DexApiTest` applies the real ADA/WRT before/after fixture through pool and trade trackers and
  verifies `/dex/pools`, single-pool lookup, `/dex/pairs`, `/dex/volume`, and `/dex/trades` expose
  `WINGRIDERS_V2`, `35/10000` fees, final treasury-adjusted reserves, and WRT-to-ADA trade amounts.
- [x] Prove the WingRiders ADA-to-WRT fixture reaches the local API/export boundary before production
  backfill: `DexApiTest` now verifies `/dex/volume` and `/dex/trades` expose the ADA-input/WRT-output
  direction, and `CntDexExportMainTest` verifies the same direction is written to `dex_swap.jsonl`
  with ADA volume and no order-book fill rows.
- [ ] Run the WingRiders production backfill/load/deploy gate: export decoded pool/trade rows,
  promote through ClickHouse staging, update Worker/static coverage copy, and verify public
  `/v1/dex/coverage`, `/v1/dex/pools`, `/v1/dex/pairs`, and `/v1/dex/trades` evidence before
  declaring WingRiders public coverage complete.
- [x] Research MuesliSwap identifiers, order-book/AMM shapes, fees, and script credentials; record the
  result under [`muesliswap.md`](../research/dex/muesliswap.md). Official V1/V1.1 order-book
  addresses, AMM pool/batch-order addresses, pool NFT/LP/factory policies, source revisions, blob
  hashes, and live mainnet UTxO samples are recorded in the
  [MuesliSwap live identifier audit](../reports/2026-06-28-muesliswap-live-identifier-audit.md).
  Golden vectors, external oracle rows, and implementation/backfill remain open below.
- [x] Split MuesliSwap implementation scope into AMM pools and order-book trades: the order-book path
  has no pool reserve series and likely needs tx-level datum/redeemer/payout decoding plus a schema/API
  shape beyond `dex_pool_state` and reserve-delta `dex_swap`.
- [x] Pin MuesliSwap primary source revisions and key blobs for legacy order-book and AMM source:
  order validator addresses/plutus/source, AMM pool/batch-order types, on-chain modules, and script
  generator. This does not close the deployed mainnet identifier and live-fixture blocker above.
- [ ] Capture MuesliSwap AMM golden vectors before any public registration: deployed pool address,
  pool NFT/LP/factory identifiers, full pool inline datum bytes, pool UTxO value, and AMM batch-order
  datum bytes now have durable seed coverage, and two old/new pool-state vectors are pinned, including
  a source-shaped `DirectSwap` redeemer. Real `Withdraw` and `Deposit` batch-order spends are now
  pinned and prove same-sign reserve deltas do not emit swaps. A real `OneSideDeposit` vector and an
  external oracle/app/API comparison row remain missing.
- [x] Capture at least one real MuesliSwap AMM non-swap batch-order spend vector and
  prove it does not produce a reserve-delta swap row. Prefer `Deposit`, `Withdraw`, or
  `OneSideDeposit` evidence from Koios `tx_utxos`/`utxo_info`/`datum_info`; keep public coverage
  gated until the remaining non-swap variants, oracle comparison, and production backfill evidence
  exist.
- [x] Capture the next real MuesliSwap AMM non-swap batch-order variant after `Withdraw`:
  `Deposit` transaction `71695aaaf12ac48039fe58400e0933efcb7ea30a3217a4a550aeb0680f7522e1`
  is pinned and proves positive same-sign reserve deltas do not export a reserve-delta swap. Keep the
  broader AMM public-coverage gate open until the `OneSideDeposit` variant, oracle/app comparison,
  production backfill/load, and public route/UI evidence exist.
- [ ] Capture a real MuesliSwap AMM `OneSideDeposit` batch-order spend vector and prove it does not
  emit an incorrect reserve-delta swap row before public MuesliSwap AMM registration.
- [x] Run and record a bounded MuesliSwap AMM `OneSideDeposit` search before expanding to heavier
  local-chain scans: [MuesliSwap AMM OneSideDeposit bounded search](../reports/2026-06-28-muesliswap-oneside-search.md)
  checked current live batch-order UTxOs plus the newest 500 consumed batch-order refs from the
  newest 1000 Koios address transactions and found only `Deposit`/`Withdraw` constructors. This does
  not close the real `OneSideDeposit` vector todo; it records that the next search needs local
  mainnet chain/index data, a paginated dbsync/Koios mirror, or a future live candidate.
- [x] Add a repeatable local MuesliSwap AMM `OneSideDeposit` audit command over an existing index:
  scan source-pinned batch-order credential matches, count unspent/spent batch orders by parsed step,
  surface malformed/wrong-address rows separately, write JSON evidence with capped example locators,
  and keep public MuesliSwap AMM coverage gated until a real `OneSideDeposit` fixture is captured and
  tested.
- [x] Implement and test a MuesliSwap AMM pool-state decoder only after at least one real pool datum
  fixture is pinned. Keep it unregistered from `DexRegistry.mainnet()`, ClickHouse export coverage,
  Worker `/v1/dex/coverage`, and observatory copy until real golden vectors, negative tests,
  backfill/load, and public evidence all pass.
- [x] Implement the first unregistered MuesliSwap AMM pool-state decoder against the
  pinned AMM pool datum seed, with positive datum/value coverage and fail-closed negative tests. Do not
  add it to `DexRegistry.mainnet()` or public coverage in this step.
- [x] Add the shared inert order-book fill schema/API contract before any MuesliSwap/GeniusYield
  decoder: `sentry.dex_orderbook_fill` is separate from `dex_swap`, keyed by transaction, consumed
  order ref, and fill index, and carries filled assets/amounts, fees, payout evidence,
  config/reference evidence, and optional oracle metadata.
- [x] Add the shared exporter bridge for future order-book decoders:
  `DexTransactionContextOrderBookFillDecoder` plus `CntDexExportMain.exportDexRows` can now write
  `dex_orderbook_fill.jsonl` without adding any MuesliSwap/GeniusYield protocol decoder or public
  coverage.
- [x] Add an inert MuesliSwap order-book row-family enum before decoder work:
  `Dex.MUESLISWAP_ORDERBOOK` renders through `DexOrderBookFill`/`DexCntEnricher.orderBookFillRow`,
  carries order version, redeemer action, contained fee, payout evidence, and canonical pair/ADA-volume
  fields, and remains absent from `DexRegistry.mainnet()` until real golden vectors and production
  evidence exist.
- [x] Model MuesliSwap order-book analytics against the new order-book fill contract before decoder
  code: map consumed order datums, redeemers, payout outputs, maker/taker/creator semantics, fills,
  cancels, and partial matches explicitly instead of forcing rows through reserve-delta `dex_swap`.
- [x] Capture the first real MuesliSwap order-book `FullMatch` golden vector after the schema decision:
  the V1 Cardogeo fixture now records matched two-order transaction context, redeemers, payout
  evidence, and local order-book fill rows without emitting AMM pool/swap rows.
- [ ] Capture the remaining MuesliSwap order-book golden vectors after the schema decision: V1.1 open
  order UTxO seeds have durable coverage and a repeatable order-credential audit command exists for
  full-index discovery, but cancel transactions, V1.1 or broader matched-fill transactions,
  pending-order candidates, datum bytes for hash-only orders, malformed/wrong-address negatives, and an
  external oracle/app/API comparison row remain missing.
- [x] Extend the repeatable MuesliSwap order-book audit to classify redeemer actions before the next
  full-index run: spent order candidates now report `cancel`, `full_match`, `unknown`, and malformed
  redeemer counts, with optional `--require-full-match-redeemer` and `--require-cancel-redeemer`
  guards for targeted fixture discovery evidence.
- [ ] Register/backfill MuesliSwap public coverage only after the AMM and/or order-book path has real
  golden vectors, implementation tests, export/backfill artifacts, staged ClickHouse load, updated
  Worker/static coverage copy, `/v1/dex/coverage`, and public route/UI evidence.
- [x] Research GeniusYield identifiers, order-book/liquidity shapes, fees, and script credentials;
  record the result under [`geniusyield.md`](../research/dex/geniusyield.md). Source revisions,
  V1/V1.1 reference inputs, V2 script hashes, datum/redeemer fields, and model gaps are recorded.
  V1/V1.1 refs/config/ref NFTs are live-confirmed in the
  [GeniusYield live reference audit](../reports/2026-06-28-geniusyield-live-reference-audit.md);
  V2 deployment refs/config, golden vectors, schema/API modeling, and implementation/backfill remain
  open below.
- [x] Decide the GeniusYield schema/API boundary before implementation: GeniusYield is not an AMM
  pool-state decoder and must not emit `dex_pool_state` rows or reserve-delta `dex_swap` rows. Future
  execution rows need a separate order-book shape keyed by `network`, `dex`, `tx_id`, consumed
  `order_ref`, and fill index, with offered/asked assets, filled input/output, maker/taker/contained
  fees, payout address/output evidence, order version, redeemer action, config/reference input, and
  oracle metadata when relevant.
- [ ] Capture GeniusYield V1/V1.1/V2 golden vectors before decoder registration: V1/V1.1 config datum
  bytes, source-listed mint/validator reference UTxO shapes, and source-pinned V2 script hashes are
  now pinned and tested, but live order UTxOs with full datum bytes and order NFTs, V2 deployment/
  config refs, script bytes where needed, partial-fill, complete-fill, cancel, multi-order fill,
  fee-payout, oracle-priced fill transactions, pending-order candidates, redeemers, payout outputs,
  malformed/wrong-ref/missing-config negatives, and an external GeniusYield app/API or oracle
  comparison row remain missing.
- [ ] Implement and test a GeniusYield pending-order decoder only after real order datum fixtures are
  pinned. Keep it out of `DexRegistry.mainnet()` and public coverage until positive, negative, and
  regression tests prove versioned V1/V1.1/V2 datum parsing, validity windows, order NFT checks,
  config/reference checks, unsupported oracle-price fail-closed behavior, and malformed datum
  rejection.
- [x] Add the inert GeniusYield/order-book row-table and public read-route contract:
  `sentry.dex_orderbook_fill`, `DexOrderBookFill`, `DexCntEnricher.orderBookFillRow`,
  load/verification hooks, and Worker `/v1/dex/orderbook/fills` route exist, while `GENIUSYIELD`
  remains absent from `DexRegistry.mainnet()` and `/v1/dex/coverage`.
- [x] Add the generic exporter hook required by future GeniusYield execution decoding:
  transaction-context order-book fill decoders can now emit `dex_orderbook_fill.jsonl` through the
  standard CNT/DEX exporter, with tests proving positive rows, fail-closed decoder errors, CNT-only
  no-rewrite behavior, and `--dex` filtering.
- [x] Implement and test the local synthetic GeniusYield order-book execution decoder now that the
  order-book row/table schema exists: transaction-context decoding consumes synthetic order datums,
  fill redeemers, config/reference inputs, payouts, maker/taker/contained fees, complete fills, and
  multi-order fills without emitting pool reserve deltas. Coverage exercises native/native,
  ADA/native, native/ADA, dense fill indexes, partial-fill-shaped fail-closed values, cancel and
  oracle-priced fail-closed cases, datum-hash integrity, and duplicate config/reference fail-closed
  behavior.
- [ ] Keep real GeniusYield execution decoding public-readiness open until real order vectors,
  versioned pending-order parsing, partial/oracle-priced fills, cancel/fill redeemers, payout/config
  context, export/load evidence, public routes, and UI evidence are captured and verified.
- [x] Strengthen the local GeniusYield fixed-price config/reference boundary:
  `GeniusYieldOrderBookFillDecoderTest` now rejects synthetic contexts where config/reference UTxOs are
  spent as normal inputs, where the config reference datum is malformed, or where the required
  reference credential is wrong. This advances the local config/reference-check portion of the todo
  above while keeping real order vectors, versioned pending parsing, partial/oracle fills, and
  production evidence open.
- [x] Strengthen the local GeniusYield config-reference NFT singleton boundary:
  `GeniusYieldConfigDecoder` now requires config reference values to be exactly the expected ref-NFT
  singleton, not merely to contain that NFT. Config parsing, synthetic fill decoding, and the
  `geniusYieldOrderBookAudit` path all reject expected-ref-plus-extra-asset pollution. This keeps
  real order vectors, partial/oracle fills, pending-order parsing, and public coverage unchecked.
- [ ] Register/backfill GeniusYield public coverage only after real golden vectors, implementation
  tests, ClickHouse/API order-book schema, export/backfill artifacts, staged ClickHouse load,
  Worker/static route copy, `/v1/dex/coverage`, and public route/UI evidence all pass.
- [x] Complete the current Splash/Spectrum source-pin and live-family inventory under
  [`splash-spectrum.md`](../research/dex/splash-spectrum.md): initial source revisions, key
  Spectrum/Splash/SDK blob hashes, pool/order model facts, source caveats, current API pool families,
  live pool credentials, operation-script refs, Koios evidence, source-artifact mappings for the
  resolved credentials, and the `settings.json` stable-ref mainnet/preprod config bug are recorded.
- [ ] Resolve remaining Splash/Spectrum source-authority/inferred-policy and full model gaps before
  public registration: unresolved live credentials need source artifacts or accepted inferred
  deployed-script evidence, corrected mainnet stable refs or an exclusion need to be recorded, broader
  order/fee consumed-transaction evidence needs to be captured beyond the bounded
  [Splash/Spectrum bounded consumed-order audit](../reports/cnt-dex-ops/splash-spectrum-bounded/README.md) `spotOrder`
  sample, and API version-to-validator boundaries need to be confirmed.
- [x] Split Splash/Spectrum support by version family before implementation: Spectrum legacy CFMM may
  fit current two-reserve `PoolState`, while Splash stable/weighted/multi-asset pools likely need a
  new pool/trade model or an explicit scoped initial exclusion.
- [x] Capture and test the local Splash/Spectrum pool-state fixture subset for source-mapped
  Spectrum legacy `cfmm:v1`, Splash/Spectrum `cfmm:v5`, Splash/Spectrum `cfmm:v6`, and
  Splash/Spectrum `weighted:v2`; unresolved live-family locator seeds are pinned for `cfmm:v2`,
  `cfmm:v4`, `stable:v1`, and both `weighted:v1` credentials with explicit non-authority flags.
- [ ] Capture remaining Splash/Spectrum golden vectors for unresolved live families, old/new swap
  pairs, non-swap spends, pending orders, order/proxy/beacon cases, and external oracle comparison
  rows. The bounded `cfmm:v4` consumed-order context from
  [Splash/Spectrum bounded consumed-order audit](../reports/cnt-dex-ops/splash-spectrum-bounded/README.md) should seed
  the next fixture/decoder RCA pass.
- [x] Complete local-only unregistered Splash/Spectrum pool decoder/export/API readiness for the
  pinned source-mapped families: Spectrum legacy `cfmm:v1`, Splash/Spectrum current `cfmm:v5`/`cfmm:v6`,
  and Splash/Spectrum `weighted:v2` have local decoder/API/export tests without mainnet registry
  coverage.
- [ ] Register, backfill, and verify public Splash/Spectrum decoder(s) only after source-authority
  policy, remaining golden vectors, implementation tests, ClickHouse/API route evidence, public rows,
  and `/v1/dex/coverage` all pass.
- [x] Complete the current VyFinance official-source and provisional discovery pass under
  [`vyfinance.md`](../research/dex/vyfinance.md): the
  [VyFinance official-source pass](../reports/2026-06-28-vyfinance-official-source-pass.md) found the
  audit commit and official app/API live pool identifiers, and the
  [2026-06-29 recheck](../reports/2026-06-29-vyfinance-official-source-recheck.md) confirmed the docs,
  GitHub org, app version, and official API still do not provide a public contract source,
  reproducible build artifact, deployed hash appendix, signed hash list, or static script manifest
  tying deployed scripts to the audited commit. Use the mutable official API only for provisional
  golden-vector discovery unless project policy explicitly accepts it as authoritative.
- [ ] Obtain primary VyFinance deployed contract sources, validator hashes, audit appendix, or official
  hash list before implementation; do not register VyFinance from secondary/app-observed identifiers
  alone.
- [x] Add provisional VyFinance local fixture seeds from official API discovery plus independent ledger
  evidence:
  `bean-index/src/test/resources/dex/vyfinance/provisional/{pool,order}-ada-vyfi.properties`,
  `order-ada-usda.properties`, `api-row-ada-usda.properties`, and `VyFinanceFixtureSeedTest` verify
  address credentials, datum hash/shape, mutable API provenance, value assets, default-mainnet
  registry absence, and explicit non-authoritative flags. This did not add `Dex.VYFINANCE`, a
  decoder, public coverage, or any claim that the official API is deployed-contract authority.
- [ ] Capture full VyFinance golden vectors for pool states, swaps, non-swap spends, pending orders,
  fee routing, and external oracle/app comparison rows after primary source authority is resolved or
  a project policy explicitly accepts provisional authority.
- [ ] Implement, test, and register VyFinance decoder(s), then backfill ClickHouse and verify public
  rows plus `/v1/dex/coverage`.

## Active verification log

- [x] 2026-06-30 local Cloudflare Worker/static gate:
  `nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-test` passed on
  `work/cnt-dex-followups` with 259 tests: 235 pass, 24 skipped, 0 fail, 0 todo. This verifies the
  current local Worker/API/panel route and formatter surface; it does not close future Worker/static
  deploy evidence, production DEX/CNT reload, deterministic mempool, live pending/filled proof,
  source-authority, full-index, or landing gates.
- [x] 2026-06-30 local bean-index integration gate: full
  `nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test` passed on
  `work/cnt-dex-followups` after the public drift evidence and Rule 7 sweep commits. This verifies the
  current local bean-index DEX/CNT decoder/export/API test surface; it does not close public
  WingRiders, future DEX/CNT reload, deploy, full-index, mempool, source-authority, or landing gates.
- [x] 2026-06-28 public status metadata deploy:
  Worker `bean-sentry-api` deployed as Cloudflare version
  `db29b10a-23c1-46c3-b73f-c2af155faedc` from git
  `4b07179a0ad26fa983ade6ef2782974b9ef691ae`; public `/v1/status` now reports
  `version_source=env`, `worker_version=0.1.0+4b07179a0ad2`, `deployed_at=2026-06-28T06:37:44Z`,
  and `build_id=sentry-api-cf-20260628063744-4b07179a0ad2`. Public DEX/CNT evidence with
  `--require-dex-order-detail` still passes. Evidence:
  [2026-06-28-sentry-api-status-metadata-deploy.md](../reports/2026-06-28-sentry-api-status-metadata-deploy.md).
- [x] 2026-06-28 status deploy metadata wiring:
  `scripts/sentry-api-cf-deploy.sh` now deploys `bean-sentry-api` with `WORKER_VERSION`,
  `WORKER_GIT_SHA`, `WORKER_DEPLOYED_AT`, and `WORKER_BUILD_ID` Wrangler vars; `make
  sentry-api-cf-deploy` and `npm run deploy` use that wrapper; recurring DEX/CNT operational
  evidence now fails closed if public `/v1/status` reports `version_source=default`, a mismatched
  worker version, or empty git/deploy/build metadata. Verification: `bash
  scripts/test/sentry-api-cf-deploy-test.sh`, `bash scripts/test/dex-cnt-operational-evidence-test.sh`,
  `nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-test`,
  `nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-smoke`, `git diff
  --check`, and `make verify-rules`.
- [x] 2026-06-28 public Worker status-route deploy:
  Worker `bean-sentry-api` deployed as version `7f09c79a-8bb1-4b69-9256-d2ce031638a4`; public
  `/v1/status` returns service/app/version/coverage metadata; public `/v1/dex/coverage` still reports
  Minswap V1/V2 plus SundaeSwap V3; `scripts/cip26-public-evidence.sh --require-dex-order-detail`
  passed; and local `make sentry-api-cf-smoke` passed. Evidence:
  [2026-06-28-sentry-api-status-deploy.md](../reports/2026-06-28-sentry-api-status-deploy.md).
- [x] 2026-06-28 Worker boundary-hardening deploy:
  Worker `bean-sentry-api` deployed as Cloudflare version
  `74ffab68-6511-4f65-ab12-ab4fb50b2beb` from git
  `2e7ab746246914b6b4fd7328c90ce862f573ee59`; public `/v1/status` reports
  `worker_version=0.1.0+2e7ab7462469`, `version_source=env`, `deployed_at=2026-06-28T14:47:06Z`,
  and `build_id=sentry-api-cf-20260628144706-2e7ab7462469`. Public status and coverage
  `implemented_dexes` match, DEX/CNT label audits pass, and CIP-26/order-detail evidence passes.
  This deploy covers Worker hardening only; the full ClickHouse-backed operational evidence gate
  remains open where no local ClickHouse endpoint was available. Evidence:
  [2026-06-28-sentry-api-worker-boundary-deploy.md](../reports/2026-06-28-sentry-api-worker-boundary-deploy.md).
- [x] 2026-06-28 Splash current CFMM datum parser slice:
  `SplashCfmmDatumDecoder` parses pinned `cfmm:v5` and `cfmm:v6` datum fields into typed asset,
  fee, treasury, royalty, staking credential, and tail-byte records while rejecting legacy `cfmm:v1`,
  weighted `v2`, malformed datums, and any mainnet registry/public coverage implication.
  Verification: focused `SplashCfmmDatumDecoderTest`, `SplashSpectrumFixtureSeedTest`, and
  `SpectrumLegacyCfmmPoolDecoderTest`, `make docs-check`, `make verify-rules`, and full
  `:bean-index:test`.
- [x] 2026-06-28 MuesliSwap order-book audit slice:
  `MuesliSwapOrderBookAudit` scans the source-pinned V1/V1.1 order credentials in existing indexes,
  counts order version, spend status, datum availability, native-asset value shape, and redeemer
  presence, writes JSON evidence through `muesliOrderBookAudit`, and keeps public coverage gated until
  real fill/cancel fixtures are found. Verification: focused `MuesliSwapOrderBookAuditTest`,
  `make docs-check`, `make verify-rules`, and full `:bean-index:test`.
- [x] 2026-06-28 MuesliSwap order-book redeemer audit hardening:
  `MuesliSwapOrderBookAudit` now classifies spent-order redeemers into cancel, FullMatch, unknown, and
  malformed buckets, and `MuesliSwapOrderBookAuditMain` adds targeted
  `--require-full-match-redeemer`/`--require-cancel-redeemer` gates for future full-index fixture
  discovery runs. Verification: focused `MuesliSwapOrderBookAuditTest`.
- [x] 2026-06-29 MuesliSwap/GeniusYield order-book audit locator hardening:
  `MuesliSwapOrderBookAudit` and `GeniusYieldOrderBookAudit` now write bounded `examples` arrays in
  their JSON artifacts, including output refs, tx ids, output indexes, slots, datum shape, spend tx,
  native-asset flags, and redeemer/outcome buckets. Focused tests pin positive locators, empty
  missing-order arrays, and the five-example bound so future mainnet scans are actionable without
  unbounded artifacts. Public MuesliSwap/GeniusYield order-book coverage remains gated on real
  fills/cancels, decoders, export/load, public routes, and UI evidence. Verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.MuesliSwapOrderBookAuditTest --tests
  com.zw3rk.bean.index.dex.GeniusYieldOrderBookAuditTest --rerun-tasks`.
- [x] 2026-06-28 GeniusYield config decoder slice:
  `GeniusYieldConfigDecoder` parses the pinned V1/V1.1 config datum fields, validates exact config
  ref-NFT presence when requested, rejects malformed signer/NFT/fee/ratio/deposit shapes, and keeps
  `GENIUSYIELD` absent from `DexRegistry.mainnet()` and order-book decoder defaults. Verification:
  focused `GeniusYieldConfigDecoderTest`, `make docs-check`, `make verify-rules`, and full
  `:bean-index:test`.
- [x] 2026-06-29 GeniusYield config ref-NFT singleton hardening:
  `GeniusYieldConfigDecoder` now requires the config reference `MultiAsset` to contain exactly one
  asset: the expected version ref NFT with quantity `1`. Focused regressions prove
  expected-ref-plus-extra-asset fails in the config decoder, the synthetic fixed-price fill decoder,
  and `GeniusYieldOrderBookAudit`'s wrong-ref bucket. Verification: `nix develop
  --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.GeniusYieldConfigDecoderTest --tests
  com.zw3rk.bean.index.dex.GeniusYieldOrderBookFillDecoderTest --tests
  com.zw3rk.bean.index.dex.GeniusYieldOrderBookAuditTest --rerun-tasks`.
- [x] 2026-06-29 MuesliSwap AMM OneSideDeposit audit-output hardening:
  `MuesliSwapAmmOneSideDepositAudit` still only searches existing indexes, but its JSON now includes
  capped examples for batch-order candidates, spent candidates, parsed `Deposit`/`Withdraw`/
  `OneSideDeposit` classes, split unspent/spent `OneSideDeposit` examples, malformed rows, and
  wrong-address rows. Each example carries the output ref, tx id/index, created slot, datum
  kind/hash, spend locator when spent, native-asset presence, and a conservative redeemer
  presence/hash/class when a redeemer is indexed. This makes the future
  `--require-one-side-deposit` mainnet LSM run actionable, but does not close the real
  `OneSideDeposit` fixture, oracle comparison, backfill/load, or public coverage gates. Verification:
  `nix develop --accept-flake-config -c gradle --no-build-cache :bean-index:test --tests
  com.zw3rk.bean.index.dex.MuesliSwapAmmOneSideDepositAuditTest`, plus `:bean-index:compileJava`,
  `make docs-check`, and scoped `git diff --check`.
- [x] 2026-06-28 MuesliSwap AMM OneSideDeposit audit slice:
  `MuesliSwapAmmOneSideDepositAudit` scans the source-pinned batch-order credential in existing
  indexes, counts parsed `Deposit`/`Withdraw`/`OneSideDeposit` steps by spend status, records
  malformed and wrong-address rows, writes JSON evidence through
  `muesliAmmOneSideDepositAudit`, and keeps public coverage gated until a real fixture is found.
  Verification: focused `MuesliSwapAmmOneSideDepositAuditTest`, `make docs-check`,
  `make verify-rules`, and full `:bean-index:test`.
- [x] 2026-06-28 GeniusYield V1/V1.1 config datum seeds:
  `bean-index/src/test/resources/dex/geniusyield/config/` now contains live mainnet V1 and V1.1
  config datum resources with source revision, block metadata, full inline datum bytes, ref NFT
  metadata, exact signers, fee address, fee ratios, taker fee, and minimum deposit.
  `GeniusYieldFixtureSeedTest` verifies datum hashes, bech32-derived payment credentials, Plutus
  config shape, version-specific ref NFTs/refs, and that `DexRegistry.mainnet()` still does not
  expose `GENIUSYIELD`. Verification: `nix develop --accept-flake-config -c gradle
  :bean-index:test --tests com.zw3rk.bean.index.dex.GeniusYieldFixtureSeedTest --rerun-tasks`.
- [x] 2026-06-28 GeniusYield V1/V1.1 mint/validator reference seeds:
  `bean-index/src/test/resources/dex/geniusyield/references/` now contains the four source-listed
  V1/V1.1 mint and validator reference UTxOs. `GeniusYieldFixtureSeedTest` verifies the shared
  reference script-address credential, block metadata, expected coin values, and Koios-reported
  no-datum/no-reference-script/no-asset shape, while matching the refs back to the config fixtures.
  Verification: `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.GeniusYieldFixtureSeedTest --rerun-tasks`.
- [x] 2026-06-28 GeniusYield V2 `plutus.json` script-hash seed:
  `bean-index/src/test/resources/dex/geniusyield/v2/plutus-script-hashes.properties` now pins the
  four unique V2 order/stake validator hashes from the source manifest and the 10 manifest title
  entries that map onto them. `GeniusYieldFixtureSeedTest` verifies 28-byte hashes, title grouping,
  and explicit false deployment/config/ref-NFT verification flags so this does not imply public V2
  coverage. Verification: `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.GeniusYieldFixtureSeedTest --rerun-tasks`.
- [x] 2026-06-28 Splash/Spectrum `cfmm:v1`, `cfmm:v5`, `cfmm:v6`, and `weighted:v2` pool fixture
  seeds:
  `bean-index/src/test/resources/dex/splash-spectrum/` now pins source-mapped Spectrum legacy
  `cfmm:v1` sample `e022c85728cad2c448c8f4d20b7bc31149ebeee951fa28f5ffa8598ec2584e24#0` and
  Splash/Spectrum samples `a8662f38a372eb34462335903022d828cb4c8f07f73a9536f6f851909b9b0162#0`
  (`cfmm:v5`), `89bbd06b030e72b4f0f3453e929c845a60c3b7217893dda7453bea7bd4cd9e27#1`
  (`cfmm:v6`), and `2435d87d98a9d59290ea10223be7ad6f0448471ca37881b3d8fb5751f072bf8e#1`
  (`weighted:v2`) with Koios output fields, inline datum bytes, Splash API pool fields, source
  revision/path evidence, and explicit false decoder/public-coverage flags.
  `SplashSpectrumFixtureSeedTest` verifies datum hashes, payment credentials, constructor shapes,
  datum asset fields, CFMM/weighted-specific datum tails including v5 treasury fields and v6 royalty
  fields, API/value consistency, and absent public registry coverage. Verification: `nix develop
  --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SplashSpectrumFixtureSeedTest --rerun-tasks`.
- [x] 2026-06-28 Spectrum legacy CFMM local pool decoder:
  `SpectrumLegacyCfmm` decodes the pinned source-mapped `cfmm:v1`
  `e022c85728cad2c448c8f4d20b7bc31149ebeee951fa28f5ffa8598ec2584e24#0` ADA/native pool into a
  `PoolState`, converts the legacy keep numerator `997` into fee `3/1000`, rejects wrong addresses,
  malformed datums, missing reserves, extra assets, missing LQ tokens, and invalid pool-NFT quantities,
  and remains absent from `DexRegistry.mainnet()`/public coverage. Verification: `nix develop
  --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SpectrumLegacyCfmmPoolDecoderTest --tests
  com.zw3rk.bean.index.dex.SplashSpectrumFixtureSeedTest --rerun-tasks`.
- [x] 2026-06-28 Spectrum legacy CFMM local row/API readiness:
  `SpectrumLegacyCfmmFixtureSupport` now builds checked-in Splash/Spectrum pool fixtures into
  one-output blocks. With an explicit local registry, `DexCntEnricherTest` emits the legacy `cfmm:v1`
  pool as `SPECTRUM_LEGACY_CFMM` JSONEachRow, `DexApiTest` exposes the same pool through local pools
  and pairs while leaving volumes empty after one sighting, and the default mainnet registry stays
  silent. `SpectrumLegacyCfmmPoolDecoderTest` also proves current Splash/Spectrum `cfmm:v5`,
  `cfmm:v6`, and `weighted:v2` fixtures do not decode through the legacy CFMM decoder. Verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SpectrumLegacyCfmmPoolDecoderTest --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest --tests
  com.zw3rk.bean.index.http.DexApiTest --rerun-tasks`.
- [x] 2026-06-28 Spectrum legacy CFMM local exporter JSONL readiness:
  `CntDexExportMainTest` now covers the explicit-local-registry export boundary for the pinned
  `cfmm:v1` pool, including `dex_pool_state.jsonl` fields, no swap/order-book-fill files for the
  single pool sighting, and default mainnet registry silence. Verification: `nix develop
  --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.CntDexExportMainTest --rerun-tasks`, `nix develop
  --accept-flake-config -c make docs-check`, and `nix develop --accept-flake-config -c make
  verify-rules`.
- [x] 2026-06-28 Splash current CFMM local pool-state/export readiness:
  `SplashCurrentCfmm` decodes the pinned source-mapped `cfmm:v5` and `cfmm:v6` fixtures into
  unregistered `SPLASH_CURRENT_CFMM` gross pool-state rows, converts keep numerator `99100` into
  fee `900/100000`, rejects wrong addresses, malformed datums, missing reserves, extra assets,
  missing LQ tokens, and invalid pool-NFT quantities, and keeps reserve-delta swaps disabled through
  `requiresContextTradeDecoder()`. `CntDexExportMainTest` proves JSONL export only through an
  explicit local registry, with default mainnet registry silence and no swap/order-book-fill files.
  Verification: `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.CntDexExportMainTest --tests
  com.zw3rk.bean.index.dex.SplashCurrentCfmmPoolDecoderTest --tests
  com.zw3rk.bean.index.dex.SplashCfmmDatumDecoderTest --tests
  com.zw3rk.bean.index.dex.SplashSpectrumFixtureSeedTest --tests
  com.zw3rk.bean.index.dex.SpectrumLegacyCfmmPoolDecoderTest --rerun-tasks`.
- [x] 2026-06-28 Splash/Spectrum weighted v2 local datum parser:
  `SplashWeightedDatumDecoder` parses the pinned source-mapped `weighted:v2` fixture into typed pool
  NFT, ADA/native assets, LQ token, source-mapped `1/4` weights, fee denominator `100000`,
  treasury fields, staking credential, and tail bytes. It rejects legacy/current CFMM datums,
  malformed data, and null input, and remains outside `DexRegistry.mainnet()` plus public coverage.
  Verification: `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SplashWeightedDatumDecoderTest --tests
  com.zw3rk.bean.index.dex.SplashSpectrumFixtureSeedTest --tests
  com.zw3rk.bean.index.dex.SplashCfmmDatumDecoderTest --rerun-tasks`.
- [x] 2026-06-28 order-book fill exporter bridge:
  The generic CNT/DEX exporter path now accepts optional transaction-context order-book fill decoders,
  includes their rows in `DexCntEnricher.BlockDexRows`, and writes `dex_orderbook_fill.jsonl` through
  the same `RowSink` path as pool and swap rows. Synthetic exporter coverage proves positive fill
  output, decoder-error fail-closed behavior, `--dex` filtering, and CNT-only no-rewrite behavior
  without registering any protocol decoder. Verification: `nix develop --accept-flake-config -c
  gradle :bean-index:test --tests com.zw3rk.bean.index.CntDexExportMainTest --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest --tests
  com.zw3rk.bean.index.dex.DexOrderBookFillTest --rerun-tasks`.
- [x] 2026-06-28 MuesliSwap synthetic order-book payout hardening:
  `MuesliSwapOrderBookFillDecoder` now accepts native-asset creator payouts only when the requested
  native asset is paired with the contract-required 1.5 ADA, keeps that ADA out of fill volume, and
  rejects missing, underpaid, or overpaid native payout ADA as fail-closed synthetic contexts.
  Verification: focused `MuesliSwapOrderBookFillDecoderTest`.
- [x] 2026-06-28 MuesliSwap synthetic order-book context hardening:
  `MuesliSwapOrderBookFillDecoderTest` now rejects duplicate exact creator payout outputs as
  ambiguous and rejects `FullMatch` contexts unless both orders reciprocate the offered/requested
  assets and amounts exactly. Verification: `nix develop --accept-flake-config -c gradle
  :bean-index:test --tests com.zw3rk.bean.index.dex.MuesliSwapOrderBookFillDecoderTest
  --rerun-tasks`.
- [x] 2026-06-28 MuesliSwap order-book opt-in decoder wiring:
  `DexTransactionContextOrderBookFillDecoders.muesliSwapOrderBook()` now exposes the package-local
  synthetic fill decoder as a named opt-in list. `MuesliSwapOrderBookFillDecoderTest` proves the
  factory feeds `DexCntEnricher` order-book rows and that `none()` still emits no fills and does not
  register `MUESLISWAP_ORDERBOOK` in `DexRegistry.mainnet()`. Verification: `nix develop
  --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.MuesliSwapOrderBookFillDecoderTest --tests
  com.zw3rk.bean.index.dex.MuesliSwapOrderBookTest --tests
  com.zw3rk.bean.index.dex.DexOrderBookFillTest --rerun-tasks`.
- [x] 2026-06-28 MuesliSwap synthetic order-book missing-context hardening:
  `MuesliSwapOrderBookFillDecoderTest` now fails closed for single-order inputs, missing resolved
  hash-only order datums, and malformed resolved hash datums. Verification: `nix develop
  --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.MuesliSwapOrderBookFillDecoderTest --rerun-tasks`.
- [x] 2026-06-29 MuesliSwap V1 real FullMatch fixture:
  `fullmatch-v1-cardogeo-c15c.properties` pins Koios transaction
  `c15cae1ad6b31018e3eb3de4865dea727034cd2cb5c6dd0d740c9e56bcbed04d` in block `6547803` with V1
  order inputs `5cf2d919...#0` and `ec164d3f...#0`, spend redeemer indexes `1` and `4`, constructor
  `1` redeemers, resolved order datum bytes, and creator-credential payout evidence.
  `MuesliSwapOrderBookFillDecoderTest` now decodes and exports the real rows locally while preserving
  fail-closed payout-credential mismatch coverage. This does not close public order-book coverage or
  production backfill/load. Verification: focused MuesliSwap order-book Gradle tests.
- [x] 2026-06-28 inert order-book fill storage/API contract:
  `sentry.dex_orderbook_fill`, `DexOrderBookFill`, the ClickHouse JSONEachRow renderer,
  loader/verification hooks, Worker SQL builder, and `/v1/dex/orderbook/fills` route were added as a
  future transaction-context fill surface. The contract keeps order-book fills out of `dex_swap`, does
  not register `GENIUSYIELD` in `DexRegistry.mainnet()`, and leaves real fixture-driven decoders plus
  exporter/backfill/public evidence as open todos. Verification: `nix develop --accept-flake-config
  -c gradle :bean-index:test --tests com.zw3rk.bean.index.dex.DexOrderBookFillTest --tests
  com.zw3rk.bean.index.dex.DexRegistryTest --rerun-tasks`, `nix develop
  --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest --tests
  com.zw3rk.bean.index.CntDexExportMainTest --rerun-tasks`, and `nix develop
  --accept-flake-config .#coordinator-cf -c npm --prefix cloud/sentry-api-cf test`.
- [x] 2026-06-28 GeniusYield order-book schema boundary:
  The GeniusYield workstream now explicitly rejects AMM-style `dex_pool_state` and reserve-delta
  `dex_swap` output. The plan defines the future order-book execution row boundary around consumed
  `order_ref`, fill index, filled assets/amounts, maker/taker/contained fees, payout evidence, order
  version, redeemer action, config/reference input, and oracle metadata, then keeps pending-order
  decoding, execution decoding, and public registration gated on real V1/V1.1/V2 fixtures plus a
  ClickHouse/API schema extension. Verification: `nix develop -c make docs-check` and
  `git diff --check`.
- [x] 2026-06-28 MuesliSwap AMM/order-book todo split:
  The MuesliSwap workstream is now split into AMM pool-state vectors/decoder work, order-book schema
  modeling, order-book golden vectors, and a separate public registration/backfill gate. The plan
  explicitly keeps any AMM decoder unregistered from `DexRegistry.mainnet()`, ClickHouse export
  coverage, Worker `/v1/dex/coverage`, and observatory copy until real fixtures and public evidence
  are available. Verification: `nix develop -c make docs-check` and `git diff --check`.
- [x] 2026-06-28 WingRiders compact request action negatives:
  `WingRidersV2OrderDecoderTest` now parameterizes unsupported compact request action alternatives
  `1..6` plus a generic high constructor, proving only action alternative `0` decodes as a swap
  intent while known request-address outputs remain visible to `PendingOrderDetector` with an empty
  intent and retained inline datum. Verification: `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2OrderDecoderTest --rerun-tasks`.
- [x] 2026-06-28 WingRiders hash-only/no-inline negatives:
  `WingRidersV2PoolDecoderTest` now proves a valid constant-product pool identity fails closed when
  the inline datum is absent, and `WingRidersV2OrderDecoderTest` proves a request output at the known
  WingRiders credential with only a datum hash remains visible to `PendingOrderDetector` but has no
  retained inline datum or decoded intent. Verification: `nix develop -c gradle :bean-index:test
  --tests com.zw3rk.bean.index.dex.WingRidersV2PoolDecoderTest --tests
  com.zw3rk.bean.index.dex.WingRidersV2OrderDecoderTest --rerun-tasks`.
- [x] 2026-06-28 WingRiders native-offer value negatives:
  `WingRidersV2OrderDecoderTest` now proves native-token swap requests fail closed when the UTxO lacks
  the required ADA oil plus batcher fee, when the selected native offer asset is missing or zero, and
  when the value carries an extra positive native asset beyond the datum-selected offer asset. The
  real WRT-to-ADA, ADA-to-WRT, and ADA-to-DJED request fixtures still decode. Verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2OrderDecoderTest --rerun-tasks`.
- [x] 2026-06-28 SundaeSwap V3 real non-swap pending-order coverage:
  `SundaeSwapV3OrderDecoderTest` now sends every pinned real `Deposit`, `Withdrawal`, `Strategy`, and
  `Donation` order fixture through `PendingOrderDetector` at its real bech32 address. Base addresses
  with stake credentials and the enterprise script address are detected as `SUNDAESWAP_V3`, retain the
  inline datum, classify as the expected non-swap kind, and intentionally expose no swap intent.
  Verification: `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3OrderDecoderTest --tests
  com.zw3rk.bean.index.dex.PendingOrderDetectorTest --rerun-tasks`.
- [x] 2026-06-28 SundaeSwap V3 real order-address variants:
  `SundaeSwapV3OrderDecoderTest` now builds pending-order detector transactions from the real
  bech32 order addresses in the pinned fixtures, proving a base address with stake credential and an
  enterprise script address both map to `SUNDAESWAP_V3`. The real swap fixture still decodes a
  `swap_exact_in` intent, while real `Deposit` and `Donation` fixtures are detected as known order
  outputs but remain non-swap intents. Verification: `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3OrderDecoderTest --tests
  com.zw3rk.bean.index.dex.PendingOrderDetectorTest --rerun-tasks`.
- [x] 2026-06-28 local pending-order evidence harness:
  `:sentry-ingest:pendingOrderEvidence` now writes deterministic local evidence for the
  coordinator-body-fetch -> decoded pending intent -> consumed-output reconciliation -> filled-order
  path without production node access. The bundle contains `tx-body-seen.jsonl`,
  `coordinator-fetches.tsv`, `pending-order-posts.jsonl`, `stream-frames.txt`, and
  `summary.properties`; the summary requires `coordinator_fetches=2`, `pending_order_posts=2`,
  `decoded_intents=2`, `pending_seen=true`, and `filled_seen=true`. The wrapper
  `scripts/pending-order-local-evidence.sh` fails closed on missing files, missing pending/filled
  status, missing decoded intent, malformed JSON, receiver-incompatible short tx ids, missing coin,
  invalid output indexes, bad intent shape, and mismatched pending/filled identity; its shell
  regression also proves reordered JSON fields still pass. Follow-up hardening makes the wrapper
  network-aware: pending/filled identity includes `network`, posts and stream frames must match the
  single tx-body evidence network, mixed-network tx-body evidence fails closed, and the ingest sink is
  regression-tested so a `preview` spending body cannot fill a `mainnet` pending order. Verification:
  `nix develop -c gradle :sentry-ingest:pendingOrderEvidence -PpendingOrderEvidenceOut=<tmp>`,
  `nix develop -c bash scripts/pending-order-local-evidence.sh --run-id=test_run --out-dir=<tmp>`,
  `nix develop -c bash scripts/test/pending-order-local-evidence-test.sh`,
  `nix develop --accept-flake-config -c gradle :sentry-ingest:test --tests
  com.zw3rk.bean.sentry.ingest.PendingDexOrderPushSinkTest`,
  `nix develop -c make lint`, and `git diff --check`. The live mainnet
  controlled-node/body-capture/browser proof remains open.
- [x] 2026-06-29 pending-order DEX-label boundary:
  `cloud/sentry-api-cf/src/chain-hub-do.ts` now shares a bounded `PendingOrderDex` allow-list with
  the current `Dex` enum names, so `/v1/stream/pending-order` rejects unknown protocol labels before
  Durable Object routing. `scripts/pending-order-local-evidence.sh` uses the same allow-list for
  archived local `pending-order-posts.jsonl` and `stream-frames.txt` evidence. Regression coverage
  proves unknown labels fail at the pure Worker guard, the public Worker route, and the local evidence
  wrapper. Verification: `node --test --experimental-transform-types
  test/chain-hub.test.ts test/worker-pending-order.test.ts`, `bash
  scripts/test/pending-order-local-evidence-test.sh`, `shellcheck
  scripts/pending-order-local-evidence.sh scripts/test/pending-order-local-evidence-test.sh`,
  `make sentry-api-cf-test`, `make docs-check`, and `git diff --check`.
- [x] 2026-06-29 pending-order positive-value boundary:
  the Worker `/v1/stream/pending-order` guard and `scripts/pending-order-local-evidence.sh` now reject
  zero `coin` values and zero decoded `offer`/`minimum_receive` amounts before accepting synthetic
  pending-order proof. Regression coverage proves zero values fail before Durable Object routing and
  before local evidence bundles can pass; live mainnet pending/filled proof remains open until real
  captured orders and consumed-output reconciliation exist. Verification:
  `node --test --experimental-transform-types test/worker-pending-order.test.ts` and
  `bash scripts/test/pending-order-local-evidence-test.sh`.
- [x] 2026-06-29 local pending-order decoder non-positive amount hardening:
  Minswap V1 intent tests now reject zero desired amount, zero ADA offer after batcher fee/deposit,
  and zero native offer; SundaeSwap V3 intent tests now reject zero minimum receive as well as zero
  offer. This closes only local decoder boundary coverage. Minswap V2 normalized intent stays open
  until pool-pair context and live datum fixtures exist.
- [x] 2026-06-29 Minswap V2 pending-order context boundary:
  `PendingOrderDetectorTest` now proves V2 order-script outputs with inline datum bytes remain visible
  to the pending-order overlay, retain the datum, and still expose empty normalized intent until a
  pool-pair context lookup plus live datum fixtures make V2 decoding production-safe.
- [x] 2026-06-29 SundaeSwap V3 durable scoop fixture integration:
  the shared fixture support now exposes the existing ADA/RobertKennedy asymmetric-fee scoop alongside
  the NIGHT/USDM and NIGHT/USDA token/token scoops. `DexGoldenVectorsTest`, `DexTradeTrackerTest`,
  and `DexCntEnricherTest` exercise all three committed scoop fixtures, including directional fee
  side and ADA-volume row assertions. External oracle rows, real `Record` datums, and non-swap
  pool-spend fixtures remain open.
- [x] 2026-06-29 Splash/Spectrum unresolved live-family locator seeds:
  `unresolved-live-families.tsv` records the live `cfmm:v2`, `cfmm:v4`, `stable:v1`, and two
  `weighted:v1` pool credentials from the Splash/Spectrum audit with sample refs, API row counts,
  inline-datum counts, and explicit `source_artifact_resolved=false`, `decoder_registered=false`, and
  `public_coverage_verified=false` flags. `SplashSpectrumFixtureSeedTest` proves those families stay
  tracked but absent from `DexRegistry.mainnet()`.
- [x] 2026-06-29 VyFinance mutable API locator seed:
  `api-row-ada-usda.properties` records the ADA/USDA row from the official-source recheck as a
  locator-only seed with pool/order addresses, LP token, app version, and explicit non-authority flags.
  `VyFinanceFixtureSeedTest` derives the validator credentials from the addresses and proves the row
  does not imply `Dex.VYFINANCE`, registry membership, decoder registration, or public coverage.
- [x] 2026-06-29 Splash current CFMM v5/v6 fail-closed parity:
  `SplashCurrentCfmmPoolDecoderTest` now runs wrong-address, malformed-datum, missing-reserve,
  extra-asset, missing/duplicate pool-NFT, and missing-LQ boundary checks against both pinned
  `cfmm:v5` and `cfmm:v6` fixtures. This keeps local decoder hardening from depending on only one
  current-family shape and does not register Splash/Spectrum public coverage.
- [x] 2026-06-29 Splash/Spectrum non-authority policy gates:
  `policy-gates.tsv` records the stale spent `cfmm:v5` Splash API row and the two stable-operation
  mainnet refs that resolve only on preprod as explicit exclusion gates. `SplashSpectrumFixtureSeedTest`
  proves these rows stay parseable, bounded, and non-public until upstream API filtering or corrected
  mainnet refs exist.
- [x] 2026-06-29 WingRiders official app/API oracle comparison:
  `wingriders-ada-wrt-official-2026-06-29.json` pins the official mainnet GraphQL response for the
  ADA/WRT pool. `WingRidersV2FixtureSeedTest` compares the two committed swap request refs, output
  tx hashes, locked/minimum/swapped quantities, combined volume window, and the
  `qtyPoolA + 3000000` reserve normalization caveat against local fixtures.
- [x] 2026-06-29 WingRiders add/withdraw official oracle comparison:
  `wingriders-ada-wrt-nonswap-state-official-2026-06-29.json` pins the official mainnet GraphQL
  interaction/state response subset for the committed ADA/WRT add-liquidity and withdraw-liquidity
  fixtures. `WingRidersV2FixtureSeedTest` compares request refs, output tx hashes, token deposits,
  minimum/received LP shares, withdraw minimums, received ADA/WRT, issued-share delta, and
  post-transition pool states with the known `qtyPoolA + 3000000` normalization caveat. The live API
  has no transaction/UTxO/slot cursor for historical interactions, so this remains pinned evidence
  rather than a live-query dependency.
- [x] 2026-06-29 MuesliSwap V1 resolved open-order datum seed:
  `order-v1-cardogeo-2adf.properties` pins a live source-address V1 open-order UTxO whose datum bytes
  now resolve through Koios. `MuesliSwapFixtureSeedTest` verifies the datum hash and source-documented
  `OrderDatum = Constr(0, [Order])` / `Order = Constr(0, [creator, buyPolicy, buyTokenName,
  buyAmount])` shape. This does not close order-book public coverage because matched fills, cancels,
  redeemers, payouts, external comparison rows, and production backfill/load evidence remain missing.
- [x] 2026-06-29 MuesliSwap V1 real FullMatch fixture:
  `fullmatch-v1-cardogeo-c15c.properties` pins Koios transaction
  `c15cae1ad6b31018e3eb3de4865dea727034cd2cb5c6dd0d740c9e56bcbed04d` in block `6547803` with V1
  order inputs `5cf2d919...#0` and `ec164d3f...#0`, spend redeemer indexes `1` and `4`, constructor
  `1` redeemers, resolved order datum bytes, and creator-credential payout evidence.
  `MuesliSwapOrderBookFillDecoderTest` now decodes and exports the real rows locally while preserving
  fail-closed payout-credential mismatch coverage. This does not close public order-book coverage or
  production backfill/load. Verification: focused MuesliSwap order-book Gradle tests.
- [x] 2026-06-29 WingRiders real treasury/reward vectors:
  real ADA/WRT treasury extraction and staking-reward transitions are pinned as pool/request/scoop
  fixtures. `WingRidersV2FixtureSeedTest` verifies datum hashes, refs, deltas, payout/reward fields,
  and official GraphQL rows; `WingRidersV2PoolDecoderTest` proves treasury extraction keeps adjusted
  reserves unchanged while staking rewards increase only the ADA reserve, and neither reconstructs a
  swap. Public backfill/load and deploy evidence remain open.
- [x] 2026-06-29 Minswap V2 pending-intent context contract:
  `lode/research/dex/minswap.md` now records the trusted resolver boundary for turning a V2 order
  datum's LP asset into labeled offer/receive assets. `PendingOrderDetectorTest` proves a V2 inline
  order with native value stays visible but emits no guessed intent without that pool-pair context.
- [x] 2026-06-29 Minswap V2 trusted-context positive fixture:
  `swap-ethereum-ada-5097.properties` and `ada-ethereum-8269.properties` pin a real open V2
  `SwapExactIn` order and matching ADA/Ethereum pool context. `MinswapV2PendingOrderContextTest`
  proves the order-only detector still emits no guessed intent while the trusted pool-pair context
  resolves the same order as `Ethereum -> lovelace`. Production pending-intent decoding remains
  unchecked until a live trusted resolver is wired and evidenced.
- [x] 2026-06-29 SundaeSwap V3 official current-state oracle comparison:
  `sundae-robertkennedy-official-2026-06-29.json` pins the official Sundae GraphQL response for the
  ADA/RobertKennedy pool. `SundaeSwapV3OfficialOracleTest` compares the official V3 fee fields,
  current reserves, RobertKennedy asset identity, LP asset id, and consumed-order spent transaction
  hash against the durable pool/order/scoop fixtures, while the later historical gross-output row
  still lacks full fee-side/protocol-fee/payout-output breakdowns.
- [x] 2026-06-29 SundaeSwap V3 executable fixture inventory:
  `fixture-inventory.tsv` lists the currently pinned pool, order, scoop, pool-spend, and official
  oracle fixtures plus the deliberate open gaps. `SundaeSwapV3FixtureInventoryTest` proves all pinned
  resources exist and that `Record` orders, remaining non-swap pool-spend variants, full oracle
  fee/payout breakdowns, and additional order-address variants remain the only manifest-level gaps.
- [x] 2026-06-29 SundaeSwap V3 order-audit tooling:
  `SundaeSwapV3OrderAuditMain` and the `:bean-index:sundaeV3OrderAudit` Gradle task provide a
  repeatable off-heap scan for `Record` order and address-variant candidates. The command writes
  JSON evidence with order-kind counts, datum-resolution state, spend/redeemer state, address forms,
  and sample refs before any fail-closed requirement exits. Verification:
  `nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3OrderAuditTest --rerun-tasks`.
- [x] 2026-06-28 WingRiders ADA-to-DJED and stableswap variant guard:
  `constant-product-djed-d849.properties` now records the expected ADA offer and DJED minimum receive
  fields for a real constant-product request. `WingRidersV2OrderDecoderTest` proves that request
  decodes directly and through `PendingOrderDetector`, and also proves the real stableswap request
  fixture neither decodes as a constant-product intent nor passes the registered request credential
  gate. `WingRidersV2PoolDecoderTest` proves the real stableswap pool fixture is not identified or
  decoded by the initial constant-product WingRiders registration. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2PoolDecoderTest --tests
  com.zw3rk.bean.index.dex.WingRidersV2OrderDecoderTest --tests
  com.zw3rk.bean.index.dex.WingRidersV2FixtureSeedTest --rerun-tasks`.
- [x] 2026-06-28 WingRiders withdraw-liquidity non-swap fixture:
  `bean-index/src/test/resources/dex/wingriders-v2/` now pins withdraw-liquidity tx
  `1e3937f0cebcae66fe4599a27cd42a8f36fbb629970e1a6471188f07f27a6d3d`, old pool
  `61d685eadf7f52db4602b19c52f3c95ce5797593fa7194b340ee4f21a8d2bc71#0`, new pool
  `1e3937f0cebcae66fe4599a27cd42a8f36fbb629970e1a6471188f07f27a6d3d#0`, and consumed
  LP-token request `260b6a88ed647e8303739845381f659752e63967f02ac25e69dcea743084b890#0`.
  The fixture records same-sign reserve deltas `-2255720513` lovelace / `-64028322501` WRT, request
  LP quantity `11116688682`, minimum receive `2210606103` lovelace / `62747756051` WRT, and observed
  payout `2257720513` lovelace / `64028322501` WRT. `WingRidersV2OrderDecoderTest` proves the real
  withdraw-liquidity request is not a swap intent while still being detected as a known request
  address; `WingRidersV2PoolDecoderTest`, `WingRidersV2FixtureSeedTest`, `DexTradeTrackerTest`, and
  `DexCntEnricherTest` prove the pool rows decode and same-sign negative deltas do not create swap
  rows. Verification: `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2PoolDecoderTest --tests
  com.zw3rk.bean.index.dex.WingRidersV2OrderDecoderTest --tests
  com.zw3rk.bean.index.dex.WingRidersV2FixtureSeedTest --tests
  com.zw3rk.bean.index.dex.DexTradeTrackerTest --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest --rerun-tasks`; cross-checks:
  `nix develop -c gradle :bean-index:test --tests 'com.zw3rk.bean.index.dex.*' --tests
  com.zw3rk.bean.index.CntDexExportMainTest`, `nix develop -c make docs-check`, and
  `git diff --check`.
- [x] 2026-06-28 WingRiders add-liquidity non-swap fixture:
  `bean-index/src/test/resources/dex/wingriders-v2/` now pins add-liquidity tx
  `61d685eadf7f52db4602b19c52f3c95ce5797593fa7194b340ee4f21a8d2bc71`, old pool
  `9cd7c67608ea33a0034123ffaf54fc8c253bb134cb2b3da017fb7d13d5fb3e05#0`, new pool
  `61d685eadf7f52db4602b19c52f3c95ce5797593fa7194b340ee4f21a8d2bc71#0`, and consumed
  add-liquidity request `c1757c89eecb1fa0380a662c555e96d90b80aaea20e095db4d081bb5ef3ec794#0`.
  The fixture records same-sign reserve deltas `+438940977` lovelace / `+12459280419` WRT and LP
  payout `2163198038`. `WingRidersV2OrderDecoderTest` proves the real add-liquidity request is not a
  swap intent while still being detected as a known request address; `WingRidersV2PoolDecoderTest`,
  `WingRidersV2FixtureSeedTest`, `DexTradeTrackerTest`, and `DexCntEnricherTest` prove the pool rows
  decode and same-sign deltas do not create swap rows. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2PoolDecoderTest --tests
  com.zw3rk.bean.index.dex.WingRidersV2OrderDecoderTest --tests
  com.zw3rk.bean.index.dex.WingRidersV2FixtureSeedTest --tests
  com.zw3rk.bean.index.dex.DexTradeTrackerTest --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest --rerun-tasks`. Broader cross-check:
  `nix develop -c gradle :bean-index:test --tests 'com.zw3rk.bean.index.dex.*' --tests
  com.zw3rk.bean.index.CntDexExportMainTest`, `nix develop -c make docs-check`, and
  `git diff --check`.
- [x] 2026-06-28 WingRiders ADA-to-WRT API/export boundary coverage:
  `DexApiTest.wingRidersAdaToWrtFixtureReachesVolumesAndTrades` proves the opposite-direction real
  fixture reaches `/dex/volume` and `/dex/trades` with ADA input, WRT output, and ADA volume.
  `CntDexExportMainTest.dexExportHelperWritesWingRidersRowsWithDexFilter` now also writes the
  ADA-to-WRT fixture through filtered `dex_swap.jsonl`, proving `asset_in="lovelace"`,
  `amount_in`, `amount_out`, `ada_volume`, empty `order_ref`, and no `dex_orderbook_fill` rows.
  Public WingRiders coverage still requires the production backfill/load/deploy gate.
- [x] 2026-06-28 WingRiders ADA-to-WRT opposite-direction fixture:
  `bean-index/src/test/resources/dex/wingriders-v2/` now pins tx
  `9ab50ddc1addefa998e89e9961baf26a248e40dc71607f22d0834d377ac0e181`, old pool
  `5c91c486fd4741d4206b9d7c267ac2865d3defb1354d1889649036a4c2c8bb5b#0`, reused new pool
  `9ab50ddc1addefa998e89e9961baf26a248e40dc71607f22d0834d377ac0e181#0`, and consumed ADA-only
  request `5b3f2eddab7f8fb01ec7973ed5a9b2da3b74d7ee4f22b287db3c26470d81048c#0`. The fixture records
  gross delta `+559425224` lovelace / `-25746008232` WRT and treasury-adjusted reserve delta
  `+559145512` lovelace / `-25746008232` WRT. `WingRidersV2OrderDecoderTest` decodes the real
  ADA-offer intent and fail-closed polluted/insufficient ADA requests; `WingRidersV2PoolDecoderTest`,
  `WingRidersV2FixtureSeedTest`, `DexTradeTrackerTest`, and `DexCntEnricherTest` pin the
  opposite-direction reserve-delta and export-row behavior. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2PoolDecoderTest --tests
  com.zw3rk.bean.index.dex.WingRidersV2OrderDecoderTest --tests
  com.zw3rk.bean.index.dex.WingRidersV2FixtureSeedTest --rerun-tasks` and
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.DexTradeTrackerTest --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest --rerun-tasks`. Broader cross-check:
  `nix develop -c gradle :bean-index:test --tests 'com.zw3rk.bean.index.dex.*' --tests
  com.zw3rk.bean.index.CntDexExportMainTest`, `nix develop -c make docs-check`, and
  `git diff --check`.
- [x] 2026-06-28 WingRiders V2 constant-product decoder:
  `WingRidersV2` is now registered in the mainnet `DexRegistry` for constant-product pools only.
  The decoder requires the `026a18...3a570.4c` validity token plus one LP token, parses compact
  serializer V1 pool/request datums, subtracts pool-side `treasuryA`/`treasuryB` from reserves,
  publishes fee `35/10000`, rejects stableswap/wrong-policy/wrong-address/malformed/extra-asset and
  treasury-exhausted cases, decodes the live WRT-to-ADA request intent, and keeps reserve-delta
  WingRiders trades as aggregate rows without order-detail fields. `DexGoldenVectorsTest`,
  `DexRegistryTest`, `WingRidersV2PoolDecoderTest`, `WingRidersV2OrderDecoderTest`,
  `DexTradeTrackerTest`, and `DexCntEnricherTest` cover positive, negative, and regression behavior.
  Production backfill/load/public coverage remains open. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2PoolDecoderTest --tests
  com.zw3rk.bean.index.dex.WingRidersV2OrderDecoderTest --tests
  com.zw3rk.bean.index.dex.DexRegistryTest --tests
  com.zw3rk.bean.index.dex.DexGoldenVectorsTest --tests
  com.zw3rk.bean.index.dex.DexTradeTrackerTest --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest --rerun-tasks`.
- [x] 2026-06-28 WingRiders exporter gate regression:
  `CntDexExportMainTest` now proves `--dex-only --dex=WINGRIDERS_V2` follows the normal
  reserve-delta DEX export path and does not inherit the Sundae-only
  `--experimental-sundae-v3-context-trades` requirement. This keeps the future WingRiders backfill
  command-line path open while the production export/load/public evidence todo remains unchecked.
  Verification: `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.CntDexExportMainTest`.
- [x] 2026-06-28 WingRiders swap/update fixture seed:
  `bean-index/src/test/resources/dex/wingriders-v2/` now pins a live ADA/WRT WRT-to-ADA pool update
  from tx `8c09b2e42b3e335cefe9fb28682960a0a474b008b538f511ea6db27c58f12c26`, including old pool
  `9ab50ddc1addefa998e89e9961baf26a248e40dc71607f22d0834d377ac0e181#0`, new pool
  `8c09b2e42b3e335cefe9fb28682960a0a474b008b538f511ea6db27c58f12c26#0`, consumed request
  `d9c4bf390966cb6e58834669150e75213250548166623e0a0895092d8e3ea1ab#1`, reserve deltas,
  request minimum receive, and observed payout evidence. `WingRidersV2FixtureSeedTest` verifies the
  old/new refs, deltas, request quantity, minimum receive, payout bound, datum hashes, and Plutus
  constructor shapes. Remaining WingRiders work is narrowed to the opposite swap direction,
  add/withdraw/treasury/non-swap vectors, negative fixtures, external comparison rows, decoder
  implementation, backfill/load, coverage, and public evidence. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2FixtureSeedTest`.
- [x] 2026-06-28 WingRiders pool/request datum-byte seed:
  `lode/reports/2026-06-28-wingriders-live-identifier-audit.md` now records Koios `datum_info`
  bytes for the live-confirmed constant-product ADA/WRT pool, stableswap pool, constant-product
  request, and stableswap request samples, and `bean-index/src/test/resources/dex/wingriders-v2/`
  now pins them as durable resources. `WingRidersV2FixtureSeedTest` verifies the recorded datum hashes
  and top-level Plutus constructor shapes, while `lode/research/dex/wingriders.md` narrows the
  remaining WingRiders golden-vector blocker to old/new pool pairs, request spends, non-swap spends,
  negative fixtures, and external comparison rows. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2FixtureSeedTest` and
  `nix develop -c make docs-check`.
- [x] 2026-06-28 SundaeSwap V3 Strategy/Donation order fixtures:
  `bean-index/src/test/resources/dex/sundae-v3/orders/strategy-78ed-140f.properties` and
  `donation-0ced-702a.properties` pin live Koios order UTxOs whose datums are hash-only on the UTxO
  and resolved through `datum_info`. `SundaeSwapV3OrderDecoderTest` now classifies both real datums
  as `STRATEGY` and `DONATION` while proving `decodeSwapOrder()` remains fail-closed for them. The
  public Koios current-credential scan found Strategy/Donation but no Record datum; `Record` remains
  open for a Box B/local indexed-chain search. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3OrderDecoderTest`.
- [x] 2026-06-28 SundaeSwap V3 asymmetric trade fee-side fixture:
  `SundaeSwapV3TradeDecoder` now labels directional fee side from the pool's canonical asset order:
  A-in/B-out is `bid`, B-in/A-out is `ask`, and equal bid/ask pools remain `symmetric`. Durable
  Koios-sourced resources now pin the ADA/RobertKennedy asymmetric scoop
  `8b4803f201b476db32e5a665d390f530f39a6bcb6272c1aebf797d11ced36e20`, including old pool, current
  pool, consumed swap order datum, raw transaction CBOR, reserve deltas, gross offer, minimum receive,
  payout, and spend redeemer indices. The regression proves the B-in/A-out trade selects `ask` and
  preserves bid `100/10000` versus ask `30/10000` on the pool. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3TradeDecoderTest --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3ScoopFixtureTest --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3PoolDecoderTest`.
- [x] 2026-06-27 SundaeSwap V3 directional-fee schema/API/UI extension:
  `PoolState` now stores legacy fee plus explicit `bid_fee_*` and `ask_fee_*` fields; the old
  11-argument constructor and 11-field projection bundle reader default those directional fields to
  the symmetric legacy fee. Sundae pool decoding accepts unequal bid/ask fees, exports them through
  `DexCntEnricher`, serves them through `DexApi` and the Cloudflare `/v1/dex/pools` SQL, renders
  symmetric versus directional pool fees in the dashboard, and compares them in the DEX differential
  script. The generic ClickHouse loader now enables omitted-field defaults for DEX/CNT JSONEachRow
  loads so older exports do not silently zero additive columns. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3PoolDecoderTest --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3PoolAuditTest --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest --tests
  com.zw3rk.bean.index.backend.ProjectionBundleStoreTest --tests
  com.zw3rk.bean.index.http.DexApiTest --tests
  com.zw3rk.bean.index.CntDexExportMainTest`,
  `nix develop -c make sentry-api-cf-test`,
  `nix develop -c bash scripts/test/dex-pool-differential-test.sh`,
  `nix develop -c bash scripts/test/sundae-v3-backfill-load-test.sh`, and
  `nix develop -c bash -c 'shellcheck scripts/dex-pool-differential.sh
  scripts/sundae-v3-backfill-load.sh scripts/test/dex-pool-differential-test.sh
  scripts/test/sundae-v3-backfill-load-test.sh config/sentry-clickhouse/load.sh'`.
- [x] 2026-06-27 Box B directional-fee pool-audit rerun:
  Clean source export `/home/angerman/cardano-bean-6bf0058e7` on Box B ran
  `:bean-index:sundaeV3PoolAudit` against `/srv/bean-index/fg/mainnet-lsm-idx` with
  `--fail-on-asymmetric-fees` and exited successfully in 24m06s. Artifact:
  [sundae-v3-pool-audit-20260626T235956Z.json](../reports/sundae-v3-pool-audit-20260626T235956Z.json).
  Summary: `policy_matches=556613`, `unspent_policy_matches=6968`, `pool_candidates=2070`,
  `decoded=665`, `asymmetric_fees=11`, `missing_reserve=34`, and
  `protocol_fees_exceed_coin=1371`. The status map has no `asymmetric_fees` failure key, proving
  directional fees no longer trip the registration gate; remaining rejected candidates are reserve
  and protocol-fee issues.
- [x] 2026-06-27 Sundae context-only order/trade decoder audit:
  The Sundae V3 order/trade decoder implementation todo is complete for the context-only path.
  `SundaeSwapV3TradeDecoderTest` covers real NIGHT/USDM and NIGHT/USDA scoop
  reconstruction, matching consumed order datums, malformed consumed-order/current-pool datums,
  real redeemer payload rejection, duplicate matching order rejection, insufficient-offer rejection,
  non-swap constructor rejection, gross input/output, payout, minimum-output, order-ref, and symmetric
  fee-side assertions. This entry originally preceded mainnet registration; the later registration
  entry below supersedes the old hidden-registry gate. Directional pool-state fees are covered by the
  schema/API/UI entry above; real non-swap fixtures and production backfill remain open todos.
- [x] 2026-06-27 populated order-detail public evidence guard:
  `scripts/cip26-public-evidence.sh` now has opt-in `--require-dex-order-detail` coverage for the
  post-backfill proof step. The guard fetches `/v1/dex/trades` only when requested, derives valid
  pair keys from `/v1/dex/pairs` and `/v1/dex/pools`, tries pair-scoped trades until one has
  populated order detail, and requires positive gross input/output, minimum output, payout, non-empty
  fee side, and decoded asset/pair labels. The fake public API smoke test covers the positive exact
  Sundae row plus missing `order_ref`, zero amount, missing fee side, and raw-label negative cases.
  Verification:
  `nix develop -c bash scripts/test/cip26-public-evidence-test.sh`,
  `nix develop -c bash -c 'shellcheck scripts/cip26-public-evidence.sh
  scripts/test/cip26-public-evidence-test.sh'`, and `git diff --check`.
- [x] 2026-06-27 SundaeSwap V3 order-kind classifier:
  `SundaeSwapV3.classifyOrder` now classifies structurally valid order datums by detail constructor
  before swap decoding. Regression coverage proves `Swap` is recognized, `Strategy`, `Deposit`,
  `Withdrawal`, `Donation`, and `Record` are classified but still rejected by `decodeSwapOrder`,
  unknown detail constructors are reported as `UNKNOWN`, and malformed datums/pool ids stay empty.
  Verification: `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3OrderDecoderTest --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3TradeDecoderTest`.
- [x] 2026-06-27 streaming Sundae pool audit:
  The first Box B audit attempt was still running after 20 minutes and had reached roughly 24-25 GB
  RSS because `matchesByPolicy` materialized the full policy-match list. `LsmSortedStore` and
  `OffHeapIndex` now expose exact-key streaming for policy-match values, and
  `SundaeSwapV3PoolAudit` uses that path for `OffHeapIndex` so the mainnet audit decodes one match
  at a time. Verification: `nix develop -c gradle :storage:test --tests
  com.zw3rk.bean.storage.LsmSortedStoreTest :bean-index:test --tests
  com.zw3rk.bean.index.OffHeapIndexTest --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3PoolAuditTest` and `git diff --check`.
- [x] 2026-06-27 Box B SundaeSwap V3 pool-audit artifact:
  Clean source export `/home/angerman/cardano-bean-18dd36163` on Box B exposed
  `:bean-index:sundaeV3PoolAudit` and wrote
  [sundae-v3-pool-audit-20260626T231004Z.json](../reports/sundae-v3-pool-audit-20260626T231004Z.json)
  for `/srv/bean-index/fg/mainnet-lsm-idx`. Summary:
  `policy_matches=556613`, `unspent_policy_matches=6968`, `pool_candidates=2070`, `decoded=661`,
  `asymmetric_fees=11`, `missing_reserve=34`, and `protocol_fees_exceed_coin=1364`. The command
  exited non-zero by design with `--fail-on-asymmetric-fees`, so Sundae public registration/backfill
  remained blocked on the directional-fee/exclusion decision at that point. Current code now supports
  directional fees; rerun the audit before production backfill and archive the new artifact.
- [x] 2026-06-27 Sundae real-fixture fallback coverage audit:
  The code/test-side requirement that Sundae real-fixture trade and pending/filled paths cannot
  silently fall back to generic Minswap-style reserve deltas is complete. Evidence lives in
  `DexTradeTrackerTest.registeredContextOnlySundaeUsesExactContextTradeOnly`,
  `DexTradeTrackerTest.registeredContextOnlySundaeDoesNotUseReserveDeltaWithoutContextDecoder`,
  `DexCntEnricherTest.registeredContextOnlySundaeExportsOneExactTradeAndPoolRow`,
  `DexCntEnricherTest.registeredContextOnlySundaeDoesNotExportReserveDeltaWithoutContextDecoder`,
  `CntDexExportMainTest.dexExportHelperFiltersRowsToRequestedDex`, `DexGoldenVectorsTest` unregistered
  Sundae vectors, and `PendingDexOrderPushSinkTest.customRegistryPostsSundaePendingAndFilledOrdersFromRealDatumFixture`.
  Public exact order-detail evidence remains open until the Sundae backfill writes populated
  `order_ref` rows and the public routes are archived.
- [x] 2026-06-27 DEX-only exporter hardening:
  `CntDexExportMain` now has a fail-closed `--dex-only --dex=<DEX>` mode. It rejects `--dex-only`
  without an explicit DEX, rejects `--dex=<DEX>` on full/CNT exports, rejects `--cnt-only` combined
  with `--dex-only`, and requires `--experimental-sundae-v3-context-trades` for
  `--dex=SUNDAESWAP_V3`. The row writer filters both pool-state and swap rows before they reach the
  sink, skips CNT generation in DEX-only mode, and avoids building a replay UTxO mirror unless CNT or
  context decoding needs it. `scripts/sundae-v3-backfill-load.sh` now passes the fail-closed flags
  when it runs the exporter itself, while still validating existing mixed raw exports with `jq`.
  Verification: `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.CntDexExportMainTest`, `nix develop -c bash
  scripts/test/sundae-v3-backfill-load-test.sh`, `nix develop -c bash -c 'shellcheck
  scripts/sundae-v3-backfill-load.sh scripts/test/sundae-v3-backfill-load-test.sh'`,
  `nix develop -c make docs-check`, and `git diff --check`.
- [x] 2026-06-27 SundaeSwap V3 safe backfill/load helper:
  `scripts/sundae-v3-backfill-load.sh` is the guarded operator path for Sundae-only production
  backfills. It can run `cntDexExport` with `--experimental-sundae-v3-context-trades` to files, or
  accept an existing raw export; it then filters JSONEachRow by the parsed `.dex` field with `jq`,
  writes a separate Sundae-only artifact, rejects zero swaps, non-Sundae leaks, empty `order_ref`
  rows, duplicate staged swap keys, and promotes through ClickHouse staging tables with anti-join
  inserts on `(network,dex,pool_id,tx_id,slot_no,order_ref)`. `Makefile` lint now runs the smoke
  test. It also supports `CLICKHOUSE_HTTP_URL` so Box B can apply schema and load through ClickHouse
  HTTP when `clickhouse-client` is unavailable. The HTTP path now splits schema/staging
  multi-statements into one request per statement instead of using unsupported `multiquery=1`; the
  fake-curl regression covers schema apply, staged table creation, staged inserts, validation select,
  and promotion queries. Verification:
  `nix develop -c bash scripts/test/sundae-v3-backfill-load-test.sh`,
  `nix develop -c bash -c 'shellcheck scripts/sundae-v3-backfill-load.sh
  scripts/test/sundae-v3-backfill-load-test.sh'`, `nix develop -c make docs-check`, and
  `nix develop -c make lint`.
- [x] 2026-06-28 SundaeSwap V3 filtered pool-key hardening:
  `scripts/sundae-v3-backfill-load.sh` now rejects duplicate filtered pool-state keys before staging
  a Sundae rerun, matching the existing duplicate swap-key guard. Regression coverage duplicates the
  filtered `SUNDAESWAP_V3` pool row while adjusting the fast summary count so the duplicate-key guard
  itself fails closed. Verification: `bash scripts/test/sundae-v3-backfill-load-test.sh`.
- [x] 2026-06-27 SundaeSwap V3 context-only fallback guard:
  `SundaeSwapV3` now declares that reserve-delta-only swap reconstruction is not production-safe.
  `DexTradeTracker` and `DexCntEnricher` suppress generic `Swaps.fromDelta()` fallback for any
  registered DEX with that flag. Registered-Sundae regression tests seed the previous pool, apply the
  real scoop block, and prove the context decoder emits exactly one order-detail trade; companion
  negative tests prove the same registered pool emits no trade when the context decoder is absent.
  Verification: `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.DexTradeTrackerTest --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest` and
  `nix develop -c gradle :bean-index:test --tests 'com.zw3rk.bean.index.dex.*'`.
- [x] 2026-06-27 SundaeSwap V3 mainnet registry registration:
  `DexRegistry.mainnet()` now includes `SundaeSwapV3` for pool/order identification. The DEX remains
  context-only for trades, so a runtime/export without the transaction-context decoder emits pool
  rows but fails closed on reserve-delta swap rows. `DexGoldenVectorsTest` now runs the durable
  NIGHT/USDM and NIGHT/USDA pool fixtures through the mainnet registry, `DexRegistryTest` asserts
  mainnet Sundae pool/order detection, `CntDexExportMainTest` proves filtered Sundae exports include
  pool rows plus exact context swap rows, and `PendingDexOrderPushSinkTest` proves default-mainnet
  Sundae pending/filled order events from the real order-datum fixture. Public coverage was later
  closed by the 2026-06-28 ClickHouse backfill and `/v1/dex/coverage` evidence entry. Verification:
  `nix develop -c gradle :bean-index:test --tests com.zw3rk.bean.index.dex.DexRegistryTest
  --tests com.zw3rk.bean.index.dex.SundaeSwapV3PoolDecoderTest --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3OrderDecoderTest --tests
  com.zw3rk.bean.index.dex.DexGoldenVectorsTest --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest --tests
  com.zw3rk.bean.index.dex.DexTradeTrackerTest --tests
  com.zw3rk.bean.index.CntDexExportMainTest` and
  `nix develop -c gradle :sentry-ingest:test --tests
  com.zw3rk.bean.sentry.ingest.PendingDexOrderPushSinkTest`.
- [x] 2026-06-27 public DEX trades/order-detail deployment:
  Box A ClickHouse `sentry.dex_swap` was migrated with the six additive order-detail columns
  (`order_ref`, `order_gross_input`, `order_gross_output`, `order_min_output`, `order_payout`,
  `order_fee_side`) before Worker promotion. `system.columns` verified the columns and existing
  Minswap rows read as empty/zero defaults. Worker/static deploy published `bean-sentry-api` version
  `bd7cc70d-21d0-4ba6-aa2a-8c5b1c4d05b4`, uploading `index.html` and `panel-format.js`. Public
  evidence verified `https://sentry.kalxas.com/` contains the `DEX trades` panel,
  `panel-format.js` contains `formatDexOrderDetailHtml`, `/v1/health` is OK,
  `/v1/dex/coverage?network=mainnet` still reports `MINSWAP_V1`/`MINSWAP_V2`, and
  `/v1/dex/trades?network=mainnet&pair=279c909f348e533da5808898f87f9a14bb2c3dfbbacccd631d927a3f.534e454b%7Cada&limit=2`
  returns decoded SNEK/ADA rows with the additive order-detail fields present as empty/zero defaults.
  Populated order-detail public evidence remains open until a Sundae/non-Minswap backfill writes
  rows with non-empty `order_ref`. Verification:
  `nix develop -c make sentry-api-cf-test`, Wrangler dry-run, `nix develop -c make
  sentry-api-cf-deploy`, `nix develop -c make sentry-api-cf-smoke`,
  `nix develop -c bash scripts/test/cip26-public-evidence-test.sh`, and
  `nix develop -c bash scripts/cip26-public-evidence.sh --network=mainnet
  --api-base=https://sentry-api.kalxas.com`.
- [x] 2026-06-28 SundaeSwap V3 public backfill/load:
  Box B source export `/home/angerman/cardano-bean-f2a61af27`, run id `20260627T183949Z`, completed
  the sparse fast path in `1h24m12s`: `pool_candidates=482328`, `pool_rows=665`,
  `pool_spending_txs=480135`, `order_candidates=560940`, `swap_order_rows=531787`,
  `candidate_txs=453855`, `candidate_blocks=377625`, `decoded_blocks=377625`, and
  `swap_rows=415376`. Filtered artifact
  `/home/angerman/cardano-bean/sentry-dex-mainnet-sundae-v3-only-20260627T183949Z` validated
  `filtered_pool_rows=665`, `filtered_swap_rows=415376`, zero non-Sundae rows, and zero empty
  `order_ref` rows. The guarded helper staged rows into
  `sentry.dex_pool_state_sundae_v3_20260627T183949Z` and
  `sentry.dex_swap_sundae_v3_20260627T183949Z`; the ClickHouse anti-join needed the `8258fa3d8`
  fix because default `LEFT JOIN` unmatched strings are empty, not NULL. Canonical ClickHouse now has
  `SUNDAESWAP_V3` `pools=665`, `swaps=415376`, `empty_order_ref=0`, `duplicate_groups=0`, and
  Minswap counts remained present (`MINSWAP_V1=3289130`, `MINSWAP_V2=1663166`). Worker/static deploy
  published `bean-sentry-api` version `81dc34aa-9671-4bdb-aa2e-1ac32b2d4bf0`; public evidence passed
  with `implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`, order-detail rows present, HOSKY
  CIP-26 metadata present, PAW/CHICOIN decoded, and no raw-label leaks. Verification:
  `nix develop -c gradle :storage:test :bean-index:test`,
  `scripts/test/sundae-v3-backfill-load-test.sh`, `shellcheck` on the helper/evidence scripts,
  `nix develop -c make sentry-api-cf-test`, `nix develop -c make sentry-api-cf-deploy`,
  `nix develop -c make sentry-api-cf-smoke`, and
  `nix develop -c bash scripts/cip26-public-evidence.sh --network=mainnet
  --api-base=https://sentry-api.kalxas.com --require-dex-order-detail`.
- [x] 2026-06-28 DEX/CNT operational evidence capture helper:
  `scripts/dex-cnt-operational-evidence.sh` is now the recurring post-load evidence command. It
  supports native `clickhouse-client` or `CLICKHOUSE_HTTP_URL`, requires an explicit Worker version,
  writes ClickHouse row counts and DEX protocol counts, stores public `/v1/dex/pools`,
  `/v1/dex/pairs`, `/v1/dex/coverage`, and `/v1/cnt/tokens` samples, runs
  `scripts/cip26-public-evidence.sh`, and writes `evidence.properties` plus `evidence.md` under the
  evidence directory. Regression coverage proves the positive path, required Worker version, empty
  ClickHouse DEX counts, and empty public DEX-pool sample. Verification:
  `nix develop -c bash scripts/test/dex-cnt-operational-evidence-test.sh` and
  `nix develop -c bash -c 'shellcheck scripts/dex-cnt-operational-evidence.sh
  scripts/test/dex-cnt-operational-evidence-test.sh'`.
- [x] 2026-06-28 generic DEX pair-label audit:
  `scripts/dex-pair-label-audit.sh` now gives future DEX reloads a reusable label-quality gate for
  `/v1/dex/pools`, `/v1/dex/pairs`, `/v1/dex/volume`, and sampled `/v1/dex/trades`. It accepts
  decoded labels and explicit shortened raw fallbacks, but fails on the reported raw-fragment class
  (`7ccb5f1c63/be18c25cdb`), naked pool-NFT/CIP-67 prefixes (`000de140`/`0014df10`), full raw asset
  ids/fingerprints, raw side-label leaks where `pair_label` looks decoded, malformed route
  responses, malformed pair labels, missing `pair_label` fields, empty trade samples for candidate
  pairs, and missing `--require-dex=<DEX>` samples. `scripts/dex-cnt-operational-evidence.sh`
  archives `dex-pair-label-audit.json` and `.txt` alongside the public evidence transcript. The
  local fixture gate now also covers malformed shortened raw fallbacks, raw-label leaks on sampled
  trades and order-book fills, and filtered required-DEX samples for WingRiders/GeniusYield-shaped
  future protocol proofs.
  Verification:
  `nix develop -c bash scripts/test/dex-pair-label-audit-test.sh`,
  `nix develop -c bash scripts/test/dex-cnt-operational-evidence-test.sh`, and
  `nix develop -c bash -c 'shellcheck scripts/dex-pair-label-audit.sh
  scripts/test/dex-pair-label-audit-test.sh scripts/dex-cnt-operational-evidence.sh
  scripts/test/dex-cnt-operational-evidence-test.sh'`.
- [x] 2026-06-28 ClickHouse CIP-26 evidence metric:
  `scripts/dex-cnt-operational-evidence.sh` now records `cnt_cip26_rows` from
  `sentry.cnt_asset FINAL` using `(ticker != '' OR name != '' OR decimals != 0)` and fails closed if
  that count is zero. This gives DEX/CNT reload evidence the ClickHouse-side registry metadata proof
  needed when the public UI appears to lack CIP-26 labels. Regression coverage adds a positive
  `cnt_cip26_rows` assertion and a zero-CIP-26 failure mode to
  `scripts/test/dex-cnt-operational-evidence-test.sh`. Verification:
  `nix develop -c bash scripts/test/dex-cnt-operational-evidence-test.sh` and
  `nix develop -c bash -c 'shellcheck scripts/dex-cnt-operational-evidence.sh
  scripts/test/dex-cnt-operational-evidence-test.sh'`.
- [x] 2026-06-28 deploy/status route artifact hardening:
  `scripts/dex-cnt-operational-evidence.sh` now archives public `/v1/dex/volume`, derives and
  archives a representative `/v1/dex/trades` sample, records their row counts and sampled pair in
  `evidence.properties`, and captures the public observatory HTML with byte count and SHA-256. The
  HTML gate fails if the deployed dashboard no longer contains the mempool, DEX pools, DEX trades, or
  CNT panels and their expected public route fetches. Regression coverage adds malformed/empty volume,
  malformed/empty trades, and missing-dashboard-marker negatives. Verification:
  `bash scripts/test/dex-cnt-operational-evidence-test.sh` and
  `nix develop --accept-flake-config -c shellcheck scripts/dex-cnt-operational-evidence.sh
  scripts/test/dex-cnt-operational-evidence-test.sh`.
- [x] 2026-06-29 operational DEX trade label guard:
  `scripts/dex-cnt-operational-evidence.sh` now requires decoded `asset_in_label` and
  `asset_out_label` on both the global `/v1/dex/trades` archive sample and the pair-scoped trade
  sample, rejects raw side labels and malformed raw fallbacks, and fails when `pair_label` no longer
  matches the decoded trade sides. Regression coverage adds missing-label, raw-label, and
  pair/side-mismatch fake public responses. This is a local recurring-evidence guard and does not
  close any public deploy or future protocol-coverage gate.
- [x] 2026-06-29 dry-run credential redaction and reload fixture repair:
  `scripts/dex-cnt-operational-evidence.sh` redacts credentials from `CLICKHOUSE_HTTP_URL` and
  clickhouse-client password/token-like arguments in dry-run output, and `scripts/cip26-cnt-reload.sh`
  redacts clickhouse-client password/token-like arguments in its dry-run output. The CIP-26 reload
  fake public API now includes a valid `/v1/dex/trades` fixture so the current public evidence guard
  runs inside the reload smoke test. Verification:
  `bash scripts/test/dex-cnt-operational-evidence-test.sh` and
  `bash scripts/test/cip26-cnt-reload-test.sh`.
- [x] 2026-06-28 protocol-specific DEX evidence guard:
  `scripts/dex-cnt-operational-evidence.sh --require-dex=<DEX>` now writes `required_dexes` into the
  evidence bundle and fails closed unless every required DEX appears in the ClickHouse protocol set,
  public `/v1/dex/coverage`, and the archived `dex-pair-label-audit` samples. Regression coverage
  proves a positive `MINSWAP_V1` run plus invalid DEX names, missing ClickHouse protocol rows,
  missing coverage rows, missing public label-audit samples, and required-DEX raw volume-label audit
  failures bubbling through the operational wrapper. Verification:
  `bash scripts/test/dex-cnt-operational-evidence-test.sh` and
  `bash scripts/test/dex-pair-label-audit-test.sh`.
- [x] 2026-06-28 deterministic per-protocol DEX route filters:
  The public Worker now accepts validated `dex=<DEX>` filters on `/v1/dex/pools`, `/v1/dex/pairs`,
  `/v1/dex/volume`, and `/v1/dex/trades`. Filtered pools/pairs/trades add a `dex` predicate to the
  existing source tables; filtered volume uses `sentry.dex_swap` because `dex_volume_daily` is
  pair-only. `scripts/dex-pair-label-audit.sh` keeps the unfiltered global audit and additionally
  fetches filtered required-DEX samples, and `scripts/dex-cnt-operational-evidence.sh` archives
  `public-dex-pools-<DEX>.json`, `public-dex-pairs-<DEX>.json`, and
  `public-dex-volume-<DEX>.json` for every required DEX. Verification:
  `nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-test`,
  `bash scripts/test/dex-pair-label-audit-test.sh`, and
  `bash scripts/test/dex-cnt-operational-evidence-test.sh`.
- [x] 2026-06-28 standalone public required-DEX evidence:
  `scripts/cip26-public-evidence.sh` now accepts repeatable `--require-dex=<DEX>` and checks the
  requested DEX against public `/v1/dex/coverage`, filtered `/v1/dex/pools`, filtered
  `/v1/dex/pairs`, matching `dex` row fields, and raw-label leak rules. If
  `--require-dex-order-detail` is also set, the `/v1/dex/trades` order-detail proof is filtered by
  that DEX. `scripts/dex-cnt-operational-evidence.sh` passes its required DEXes through to this
  standalone public evidence check. Regression coverage proves positive Sundae/WingRiders-shaped
  filtered samples, DEX-filtered order-detail trades, missing coverage, missing matching route rows,
  invalid DEX names, raw filtered side-label leaks, malformed shortened fallbacks, and raw
  order-detail asset labels/fingerprints. Verification:
  `bash scripts/test/cip26-public-evidence-test.sh`,
  `bash scripts/test/dex-cnt-operational-evidence-test.sh`,
  `bash scripts/test/dex-pair-label-audit-test.sh`, and
  `nix develop --accept-flake-config -c bash -c 'shellcheck scripts/cip26-public-evidence.sh
  scripts/test/cip26-public-evidence-test.sh scripts/dex-cnt-operational-evidence.sh
  scripts/test/dex-cnt-operational-evidence-test.sh scripts/dex-pair-label-audit.sh
  scripts/test/dex-pair-label-audit-test.sh'`.
- [x] 2026-06-29 filtered required-DEX volume evidence guard:
  `scripts/cip26-public-evidence.sh --require-dex=<DEX>` now also fetches
  `/v1/dex/volume?dex=<DEX>`, requires any returned volume rows to carry the requested `dex`, and
  applies the same raw pair-label leak detector used for pools/pairs. This closes the local evidence
  gap where low-volume or protocol-specific volume rows could avoid the standalone public
  `--require-dex` guard, without requiring inactive DEXes to have non-empty volume. Regression
  coverage adds positive Sundae/WingRiders filtered volume samples and a negative WingRiders filtered
  volume raw-label leak. Verification: `bash scripts/test/cip26-public-evidence-test.sh`.
- [x] 2026-06-29 operational required-artifact archive guard:
  `scripts/dex-cnt-operational-evidence.sh` now validates the archived required-protocol JSON files
  themselves, not only the helper-script re-fetches: required AMM DEX pools/pairs artifacts must be
  arrays with at least one matching `dex` row, required volume rows must carry the requested `dex`,
  and required order-book fill artifacts must be non-empty arrays with matching `dex` rows. Archived
  pools, pairs, volume, and order-book fills now also reject raw `pair_label`/side-label leaks and
  pair/side label mismatches before any helper-script re-fetch can hide archived response drift. The
  fake public API regression adds archived-only first-response failures for WingRiders and GeniusYield,
  plus the existing no-sample cases now fail on the saved evidence files. Verification:
  `bash scripts/test/dex-cnt-operational-evidence-test.sh`.
- [x] 2026-06-28 generic CNT label audit:
  `scripts/cnt-label-audit.sh` now gives future CNT reloads a reusable public label-quality gate for
  `/v1/cnt/tokens` and sampled `/v1/cnt/token` detail rows. It accepts registry labels, printable
  asset-name labels, and explicit shortened raw fallbacks, but fails on raw fingerprints, full raw
  asset ids, bare hex fragments, missing registry rows, malformed route responses, detail-route
  mismatches, and missing required fingerprint samples. Mainnet defaults require the reported HOSKY
  fingerprint to render `label=HOSKY` and the JSON summary records raw plus decimals-adjusted supply
  evidence. `scripts/dex-cnt-operational-evidence.sh` archives `cnt-label-audit.json` and `.txt`
  beside the DEX label audit and public route transcript. Verification:
  `nix develop -c bash scripts/test/cnt-label-audit-test.sh`,
  `nix develop -c bash scripts/test/dex-cnt-operational-evidence-test.sh`, and
  `nix develop -c bash -c 'shellcheck scripts/cnt-label-audit.sh
  scripts/test/cnt-label-audit-test.sh scripts/dex-cnt-operational-evidence.sh
  scripts/test/dex-cnt-operational-evidence-test.sh'`.
- [x] 2026-06-28 CNT registry-enriched public-label leak guard:
  `scripts/cip26-public-evidence.sh` now applies the raw-label detector to registry-enriched
  `/v1/cnt/tokens` rows, failing closed if `label` or `asset_name_label` still looks like a raw
  fingerprint, full raw asset id, full raw hex id, bare raw hex fragment, malformed shortened raw
  fallback, or shortened raw fallback despite registry metadata. Fake public API regressions cover
  raw primary labels and raw asset-name labels with metadata present. Verification:
  `bash scripts/test/cip26-public-evidence-test.sh`.
- [x] 2026-06-28 CIP-26 mirror record validation:
  The recurring registry refresh now validates every mirrored mapping as parseable JSON with a
  non-empty `subject` before publishing the mirror, and the CNT reload path rejects reused mirrors
  whose `source.properties` commit is not a 40-character git SHA. Regression coverage proves malformed
  mapping JSON, missing mapping subjects, missing source metadata, invalid source commits, mismatched
  `mapping_count`, and mismatched `cip26_dir` fail before an export artifact is written. Verification:
  `bash scripts/test/cip26-registry-refresh-test.sh`,
  `bash scripts/test/cip26-cnt-reload-test.sh`, and
  `nix develop --accept-flake-config -c shellcheck scripts/cip26-registry-refresh.sh
  scripts/test/cip26-registry-refresh-test.sh scripts/cip26-cnt-reload.sh
  scripts/test/cip26-cnt-reload-test.sh`.
- [x] 2026-06-28 CNT-only reload audit archive:
  `scripts/cip26-cnt-reload.sh` now pipes the post-swap public route evidence to
  `public-route-evidence.txt` and runs `scripts/cnt-label-audit.sh`, archiving
  `cnt-label-audit.txt` and `cnt-label-audit.json` in the CNT export directory. The reload smoke test
  now exercises the non-`--export-only` post-swap path with a fake ClickHouse client and fake public
  API, proving both artifacts are written after `config/sentry-clickhouse/cnt-dex-verify.sh` passes.
  Verification:
  `nix develop -c bash scripts/test/cip26-cnt-reload-test.sh` and
  `nix develop -c bash -c 'shellcheck scripts/cip26-cnt-reload.sh
  scripts/test/cip26-cnt-reload-test.sh'`.
- [x] 2026-06-27 public DEX pairs evidence guard correction:
  the public `/v1/dex/pairs` route is a top-200 aggregate view ordered by pool count and reserves, so
  the historical single-pool PAW/CHICOIN sample is not guaranteed to be present there. The evidence
  script now requires PAW/CHICOIN on `/v1/dex/pools`, scans returned `/v1/dex/pairs` aggregate rows
  for raw `7ccb5f1c63/be18c25cdb` and pool-NFT/CIP-67 prefix leaks, and has regression coverage for
  a clean aggregate pairs route that does not include PAW/CHICOIN plus negative cases for missing
  PAW/CHICOIN pools and raw/leaked pairs labels.
- [x] 2026-06-27 visible DEX trades panel wiring:
  the observatory now includes a `DEX trades` panel. For the selected network it fetches
  `/v1/dex/pairs`, derives the canonical pair key using the same `ada`/native-asset sort as
  `DexTradeTracker.pairKey`, fetches `/v1/dex/trades`, and renders recent fills with decoded
  amount labels plus `formatDexOrderDetailHtml`. Minswap rows display the aggregate fallback; populated
  Sundae rows with `order_ref` now display exact order refs, gross input/output, minimum output,
  payout, and fee side after the later decoder/backfill deploy changed `/v1/dex/coverage`.
  Verification:
  `nix develop -c sh -c 'cd cloud/sentry-api-cf && node --test --experimental-transform-types
  test/panel-format.test.ts'`, `nix develop -c make sentry-api-cf-test`, and
  `nix develop -c make sentry-api-cf-smoke`.
- [x] 2026-06-27 DEX order-detail UI formatter:
  `panel-format.js` now exposes `formatDexOrderDetailHtml` for additive `/v1/dex/trades`
  order-detail rows. The helper renders shortened order refs, gross input/output, minimum output,
  payout, and fee side with decoded asset labels, and falls back to `aggregate pool delta` for
  legacy aggregate rows without `order_ref`. A later 2026-06-27 entry wires the formatter into a
  visible DEX trades panel; production deployment of that bundle remains tracked in the open
  missing-item ledger above. Verification:
  `nix develop -c sh -c 'cd cloud/sentry-api-cf && node --test --experimental-transform-types
  test/panel-format.test.ts'`, `nix develop -c make sentry-api-cf-test`,
  `nix develop -c make docs-check`, and `git diff --check`.
- [x] 2026-06-27 SundaeSwap V3 additive order-detail schema/API:
  `DexTrade` now carries optional `OrderDetail` fields, `SundaeSwapV3TradeDecoder` fills them from
  consumed order refs, `DexCntEnricher` emits additive ClickHouse JSONEachRow columns, and
  `ProjectionBundleStore` writes the 10-field projection format while still reading legacy 9-field
  trades. `config/sentry-clickhouse/schema.sql` adds idempotent `ALTER TABLE ... ADD COLUMN IF NOT
  EXISTS` migrations, and `cnt-dex-verify.sh` includes `order_ref` in duplicate-swap grouping so
  multiple order rows in one tx are not false positives. Worker `/v1/dex/trades` SQL and route tests
  now preserve order-detail fields while retaining asset labels. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3TradeDecoderTest --tests
  com.zw3rk.bean.index.dex.DexTradeTrackerTest --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest --tests
  com.zw3rk.bean.index.CntDexExportMainTest --tests
  com.zw3rk.bean.index.backend.ProjectionBundleStoreTest`,
  `nix develop -c make sentry-api-cf-test`, `nix develop -c gradle :sentry-ingest:test --tests
  com.zw3rk.bean.sentry.ingest.PendingDexOrderPushSinkTest`, `nix develop -c make docs-check`,
  and `git diff --check`.
- [x] 2026-06-27 public DEX pairs/coverage evidence guard:
  `scripts/cip26-public-evidence.sh` now fetches `/v1/dex/pairs` and `/v1/dex/coverage`, requires the
  current public-row production coverage set to include `MINSWAP_V1`, `MINSWAP_V2`, and
  `SUNDAESWAP_V3`, rejects raw
  `7ccb5f1c63/be18c25cdb` pair labels, and rejects leaked pool-NFT/CIP-67 prefixes such as
  `000de140` and `0014df10` on both pools and pairs routes. The fake API smoke test covers positive
  rows plus no-registry, raw-HOSKY, raw-pools, raw-pairs, CIP-67-pools, CIP-67-pairs, and
  missing-coverage negative modes. Verification:
  `nix develop -c bash scripts/test/cip26-public-evidence-test.sh` and
  `nix develop -c make sentry-api-cf-test`.
- [x] 2026-06-27 SundaeSwap V3 real scoop fixture accounting:
  `SundaeSwapV3TradeDecoderTest` now asserts each real NIGHT/USDM and NIGHT/USDA scoop fixture's
  `consumed_order_ref` matches the loaded order datum fixture, verifies the decoded pool remains inside
  the symmetric bid/ask fee gate, and keeps the gross order offer versus net pool input plus actual
  payout versus minimum receive assertions. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3OrderDecoderTest --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3TradeDecoderTest --tests
  com.zw3rk.bean.index.dex.DexGoldenVectorsTest --tests
  com.zw3rk.bean.index.dex.DexTradeTrackerTest --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest` and
  `nix develop -c gradle :sentry-ingest:test --tests
  com.zw3rk.bean.sentry.ingest.PendingDexOrderPushSinkTest`.
- [x] 2026-06-27 MuesliSwap primary source pin:
  [`muesliswap.md`](../research/dex/muesliswap.md) now records exact `main` revisions for
  `MuesliSwapTeam/muesliswap-cardano-contracts`
  `bdd5b2f344697b3d866d12918e1a03c9009bc3e9` and
  `MuesliSwapTeam/muesliswap-cardano-pool-contracts`
  `19f5418d385f698b5caa758b5dc9804d52e89aed`, plus blob hashes for legacy order validator address,
  plutus, and source files, and AMM pool/batch-order types and on-chain modules. Remaining blocker:
  those source pins do not prove the deployed mainnet AMM credentials, policy IDs, reference inputs, or
  live fixtures needed before implementation.
- [x] 2026-06-27 SundaeSwap V3 pending/filled sink fixture:
  `PendingDexOrderPushSink` now has a package-private registry injection seam used only by tests.
  `PendingDexOrderPushSinkTest` loads a real consumed SundaeSwap V3 NIGHT/USDM order datum fixture,
  proves the default mainnet registry does not post it before public registration, then proves a
  test-only Sundae registry emits both `status:"pending"` and `status:"filled"` stream events with
  decoded intent. Verification:
  `nix develop -c gradle :sentry-ingest:test --tests
  com.zw3rk.bean.sentry.ingest.PendingDexOrderPushSinkTest`.
- [x] 2026-06-27 GeniusYield primary source pin:
  [`geniusyield.md`](../research/dex/geniusyield.md) now records the exact
  `geniusyield/dex-contracts-api` `main` revision
  `421b673bab0d0b3970aa1f30d475384416b87b74`, blob hashes for constants, V1 partial-order types,
  V2 `plutus.json`, and V2 order types, plus V1/V1.1 reference inputs, V2 script hashes, and
  datum/redeemer field notes. Live UTxO/config/ref-NFT verification remains open.
- [x] 2026-06-27 Splash/Spectrum primary source pin:
  [`splash-spectrum.md`](../research/dex/splash-spectrum.md) now records current source revisions for
  `spectrum-finance/cardano-dex-contracts`, `splashprotocol/splash-core`, and
  `splashprotocol/protocol-sdk`, plus key blob hashes and model facts for Spectrum legacy CFMM,
  Splash CFMM/BFee/balance/stable/beacon/order families, SDK pool version mapping, and the Spectrum
  sunset notice. Live deployment/version-family confirmation remains open.
- [x] 2026-06-27 WingRiders primary CDDL source pin:
  [`wingriders.md`](../research/dex/wingriders.md) now records the exact
  `WingRiders/cardano-datum-registry` `main` revision
  `5b283330424a1b4a8a1a89d3e922f90a6c130679`, plus the `pool.cddl` and `request.cddl` blob hashes.
  The note also makes the remaining blocker explicit: the public datum-registry source does not
  publish deployed mainnet script credentials or pool/NFT policies, so live or official deployment
  evidence is still required before implementation.
- [x] 2026-06-27 pending-order sink filled reconciliation:
  `PendingDexOrderPushSinkTest` now proves the local latency path emits both sides of the overlay: a
  fetched encoded Minswap V1 order transaction posts `status:"pending"`, then a later fetched
  transaction spending that order output posts `status:"filled"` with the original order id and
  decoded intent. Verification:
  `nix develop -c gradle :sentry-ingest:test --tests
  com.zw3rk.bean.sentry.ingest.PendingDexOrderPushSinkTest`.
- [x] 2026-06-27 SundaeSwap V3 pool golden-vector coverage:
  `DexGoldenVectorsTest` now runs the durable NIGHT/USDM and NIGHT/USDA Sundae pool fixtures through
  an explicit test-only `DexRegistry(List.of(new SundaeSwapV3()))`, while asserting
  `DexRegistry.mainnet()` still does not expose Sundae before registration. The vectors pin pool id,
  asset order, reserves, and symmetric fee fields from the resource files. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.DexGoldenVectorsTest --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3PoolDecoderTest`.
- [x] 2026-06-27 SundaeSwap V3 trade-decoder negative coverage:
  `SundaeSwapV3TradeDecoderTest` now rejects matching-pool non-swap order variants, malformed
  consumed order datums, malformed current-pool datums, and real scoop spend-redeemer payloads when
  they are presented as order evidence. The positive real scoop assertions also pin gross order offer
  versus net pool input and actual payout versus the order minimum receive, documenting the gap that
  the future order-level schema/API extension must close. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3TradeDecoderTest`.
- [x] 2026-06-27 SundaeSwap V3 projection snapshot compatibility:
  `ProjectionBundleStoreTest` now round-trips a `SUNDAESWAP_V3` token/token `DexTrade` with
  zero ADA volume through the dex-trades projection bundle, proving the snapshot format stores
  generic `DexTrade` rows without requiring public registry membership. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.backend.ProjectionBundleStoreTest`.
- [x] 2026-06-27 SundaeSwap V3 context-trade tracker/export threading:
  `DexTradeTracker`, `DexCntEnricher`, and `CntDexExportMain` now accept optional transaction-context
  trade decoders. `--experimental-sundae-v3-context-trades` enables the hidden Sundae V3 path without
  adding Sundae to `DexRegistry.mainnet()`. The context decoder resolves only the spending
  transaction's own inputs through `QueryIndex.getMatch(OutputRef.of(input))`, supports inline and
  hash-only datums, and fails closed. Targeted verification passed:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.DexTradeTrackerTest --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest --tests
  com.zw3rk.bean.index.CntDexExportMainTest --tests
  com.zw3rk.bean.index.dex.DexRegistryTest --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3TradeDecoderTest`.
- [x] 2026-06-27 SundaeSwap V3 transaction-context trade seam:
  `SundaeSwapV3TradeDecoder` now decodes the current pool output from a real scoop transaction and
  validates the aggregate reserve-delta trade against exactly one consumed `Swap` order datum.
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3TradeDecoderTest` passed, covering the NIGHT/USDM and
  NIGHT/USDA mainnet scoop fixtures plus missing, mismatched, duplicate, and insufficient-offer
  consumed-order negatives. The decoder remains unregistered and unthreaded through export/runtime.
- [x] 2026-06-27 deterministic mempool config/runbook prep:
  `cloud/sentry-fly/README.md` now documents the inbound-capable Fly deployment, mainnet port `3000`,
  controlled-node `localRoots` proof path, and `global-dedup` body upload expectation.
  `nix/bean-sentry-module.nix` now exposes production ingest options for ClickHouse, Chain Hub,
  coordinator URL, and secret password/token files, with secrets rendered into the runtime properties
  file instead of JVM args. `nix flake check --accept-flake-config --no-build --impure` passed.
- [x] 2026-06-27 public DEX/CNT label regression re-audit and guard:
  `nix develop -c bash scripts/test/cip26-public-evidence-test.sh` passed after adding
  `scripts/cip26-public-evidence.sh` and wiring it into `scripts/cip26-cnt-reload.sh` as the
  post-swap public evidence check. The live run
  `nix develop -c bash scripts/cip26-public-evidence.sh --network=mainnet
  --api-base=https://sentry-api.kalxas.com` returned `rows=100`, `cip26_rows=80`,
  HOSKY as `label=HOSKY`, `ticker=HOSKY`, `supply=1000000000000001`, `holders=153340`, and the
  reported DEX sample as `pair_label=PAW/CHICOIN`.
- [x] 2026-06-27 MuesliSwap primary-source scope split:
  `lode/research/dex/muesliswap.md` now records official V1/V1.1 order-validator addresses and
  payment credentials, the legacy order-book datum/redeemer semantics, AMM constant-product pool and
  batch-order datum shapes, and the implementation boundary: AMM pool rows first, legacy order-book
  trades as a separate schema/API family after fixtures and model work.
- [x] 2026-06-28 MuesliSwap live identifier audit:
  `lode/reports/2026-06-28-muesliswap-live-identifier-audit.md` records the official order-book and
  AMM source revisions, deployed mainnet addresses and policies, and Koios `address_info` evidence
  showing live UTxOs at the V1/V1.1 order validators, AMM pool address, and AMM batch-order address.
  `lode/research/dex/muesliswap.md` links that report and narrows remaining work to datum bytes,
  old/new pool pairs, order-book fill/cancel fixtures, malformed negatives, and external oracle rows.
- [x] 2026-06-28 GeniusYield live reference audit:
  `lode/reports/2026-06-28-geniusyield-live-reference-audit.md` records the official source revision,
  pinned blobs, V1/V1.1 mainnet config addresses, ref NFT policy/names, mint refs, validator refs,
  V2 script hashes, and Koios evidence showing live source-listed V1/V1.1 config/ref UTxOs. This
  closes the V1/V1.1 live-reference research gap; V2 deployment refs/config/ref NFT, order golden
  vectors, order-book schema/API modeling, and implementation/backfill remain open.
- [x] 2026-06-28 WingRiders live identifier audit:
  `lode/reports/2026-06-28-wingriders-live-identifier-audit.md` records the official datum-registry,
  Blockfrost-adapter, V2-contract, and serializer source revisions; source-listed constant-product
  and stableswap validity-token policies; request script hashes; live Koios asset/pool/request UTxO
  samples; and derived pool payment credentials. This closes the deployed-identifier research gap.
  Golden vectors, old/new pool pairs, request datum bytes, non-swap spends, external oracle rows, and
  implementation/backfill remain open.
- [x] 2026-06-28 Splash/Spectrum partial live-family audit:
  `lode/reports/2026-06-28-splash-spectrum-live-family-audit.md` records official source refs,
  Splash API family counts, Koios evidence for all 1,217 verified pool output refs, live pool payment
  credentials, operation-script reference-script checks, and the unresolved stable
  `depositStable`/`redeemStable` reference transaction. This narrows the research blocker but does not
  close the Splash/Spectrum research todo; source-artifact mapping, decoded datum fixtures,
  representative order/consumed-tx examples, API stale-row handling, and version-to-validator
  boundaries remain open.
- [x] 2026-06-28 SundaeSwap V3 real non-swap order fixtures:
  `bean-index/src/test/resources/dex/sundae-v3/orders/deposit-finalpooltest-7410.properties` and
  `withdrawal-ed24-898e.properties` pin live Koios `Deposit` and `Withdrawal` order UTxOs with full
  order addresses, stake addresses, datum hashes, inline datum bytes, lovelace/assets, block numbers,
  and expected order-kind constructors. `SundaeSwapV3OrderDecoderTest` now classifies both real
  non-swap datums while proving `decodeSwapOrder()` stays fail-closed. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3OrderDecoderTest`.
- [x] 2026-06-28 Splash/Spectrum source-artifact mapping pass:
  the live-family report now marks `cfmm:v1`, `cfmm:v5`, `cfmm:v6`, and `weighted:v2` as resolved to
  primary Spectrum/Splash/SDK artifacts, keeps `cfmm:v2`, `cfmm:v4`, `stable:v1`, and both
  `weighted:v1` credentials open as live but source-artifact unresolved, and records the
  `depositStable`/`redeemStable` `settings.json` mainnet/preprod reference-script bug.
- [x] 2026-06-28 VyFinance official-source pass:
  `lode/reports/2026-06-28-vyfinance-official-source-pass.md` records official docs/audit/app/API
  evidence, app version `1.0.159`, the mutable `/lp` surface with 307 unique pool/order script pairs,
  and an ADA/VYFI seed vector. It keeps VyFinance registration blocked because no public source/build
  artifact, deployed hash appendix, signed hash list, or static script manifest ties deployed scripts
  to the audited commit.
- [x] 2026-06-29 VyFinance official-source recheck:
  `lode/reports/2026-06-29-vyfinance-official-source-recheck.md` records the fresh official docs,
  GitHub org, app version, and `/lp` API pass. The docs still publish no DEX validator hashes or
  deployed script manifest, the official GitHub org still exposes only fork repositories, the app
  static version remains `1.0.159`, and the mutable `/lp` API still reports 307 live pool/order script
  pairs. VyFinance decoder registration remains blocked.
- [x] 2026-06-29 VyFinance provisional fixture seed:
  `lode/reports/2026-06-29-vyfinance-provisional-fixture-seed.md` records the official API and Koios
  evidence for one ADA/VYFI pool/order seed. `VyFinanceFixtureSeedTest` pins the address credentials,
  datum hashes, Plutus top-level datum shapes, value assets, mutable API provenance, explicit
  non-authoritative flags, and default-mainnet registry absence. Verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.VyFinanceFixtureSeedTest --rerun-tasks`.
- [x] 2026-06-28 SundaeSwap V3 asymmetric pool-state fixture:
  `bean-index/src/test/resources/dex/sundae-v3/pools/ada-robertkennedy-asymmetric.properties` pins a
  live Koios ADA/RobertKennedy pool with bid fee `100`, ask fee `30`, pool NFT, token reserve,
  protocol fees, datum hash, inline datum, block number, and slot. `SundaeSwapV3PoolDecoderTest` now
  proves real directional pool fees are preserved in `PoolState` while legacy `feeNumerator` keeps
  the bid side. Verification:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3PoolDecoderTest`.
- [x] 2026-06-27 Splash/Spectrum version-family split:
  `lode/research/dex/splash-spectrum.md` now records the scope decision to treat Spectrum legacy CFMM
  and current Splash as separate version families. Spectrum legacy CFMM is the only initial decoder
  candidate; Splash stable/weighted/balance/multi-asset and other non-CFMM families remain excluded
  until a new model or explicit per-family scope is designed.
- [x] 2026-06-27 SundaeSwap V3 pool-state decoder:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3PoolDecoderTest --tests
  com.zw3rk.bean.index.dex.DexRegistryTest` passed, covering the live ADA/ChairmanMeow pool,
  synthetic token/token asset ordering, order credential matching, and fail-closed negative fixtures.
- [x] 2026-06-27 DEX package regression:
  `nix develop -c gradle :bean-index:test --tests 'com.zw3rk.bean.index.dex.*'` passed while
  Sundae V3 was still intentionally unregistered; the later mainnet-registration entry supersedes
  that staging state.
- [x] 2026-06-27 bean-index regression:
  `nix develop -c gradle :bean-index:test` passed after adding the unregistered Sundae V3 pool-state
  decoder.
- [x] 2026-06-27 address-aware pool decode seam:
  `DexDef` gained an address-aware `decodePool` overload, `Pools.latestPerPool` passes output
  addresses, and Sundae V3 rejects value-matching pools whose payment credential is not the pool
  script. `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3PoolDecoderTest --tests
  'com.zw3rk.bean.index.dex.*'` and `nix develop -c gradle :bean-index:test` passed.
- [x] 2026-06-27 SundaeSwap V3 fee compatibility decision:
  the earlier production pool row schema was symmetric (`fee_numerator`/`fee_denominator`), so the
  unregistered Sundae V3 decoder initially accepted equal bid/ask fees and rejected unequal bid/ask
  fees fail-closed. The later 2026-06-27 directional-fee entry above supersedes that implementation
  gate with additive bid/ask support.
- [x] 2026-06-27 recurring CIP-26 CNT reload operation:
  `nix develop -c bash scripts/test/cip26-cnt-reload-test.sh`, `nix develop -c make lint`,
  `nix develop -c make docs-check`, and `git diff --check` passed after adding
  `scripts/cip26-cnt-reload.sh`, its smoke/negative test, and the lint hook.
- [x] 2026-06-27 SundaeSwap V3 pool-audit gate:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3PoolAuditTest --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3PoolDecoderTest` passed after adding
  `:bean-index:sundaeV3PoolAudit`, structured decoder diagnostics, and regression coverage proving
  asymmetric-fee pools remained fail-closed while the audit counted them separately. The later
  directional-fee implementation supersedes this gate.
- [x] 2026-06-27 pending-order reconciliation hardening:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.PendingOrdersTest :sentry-ingest:test --tests
  com.zw3rk.bean.sentry.ingest.PendingDexOrderPushSinkTest` passed after replacing the
  consumed-input string-rendering dependency with `PendingOrders.key(Transaction.Input)`.
- [x] 2026-06-27 known-mempool panel regression coverage:
  `nix develop -c make sentry-api-cf-test` passed after adding `formatMempoolSize`,
  `formatMempoolBodyHtml`, body-captured/id-only panel assertions, and fallback `/v1/mempool` row
  field coverage.
- [x] 2026-06-27 SundaeSwap V3 pure swap-order decoder:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3OrderDecoderTest --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3PoolDecoderTest --tests
  com.zw3rk.bean.index.dex.PendingOrderDetectorTest --tests
  com.zw3rk.bean.index.dex.DexRegistryTest` and
  `nix develop -c gradle :bean-index:test --tests 'com.zw3rk.bean.index.dex.*'` passed, then
  `nix develop -c gradle :bean-index:test` passed after adding the unregistered `Swap`
  order-intent decoder and keeping full Sundae registration/trade analytics gated.
- [x] 2026-06-27 pending-order decoded intent plumbing:
  `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.MinswapV1OrderDecoderTest --tests
  com.zw3rk.bean.index.dex.PendingOrderDetectorTest --tests
  com.zw3rk.bean.index.dex.PendingOrdersTest --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3OrderDecoderTest` and
  `nix develop -c make sentry-api-cf-test` passed after adding optional decoded intent to pending-order
  overlay events, Minswap V1 exact-in/out synthetic coverage, and Worker validation for the additive
  intent schema. Follow-up checks `nix develop -c gradle :bean-index:test --tests
  'com.zw3rk.bean.index.dex.*'`, `nix develop -c gradle :bean-index:test`,
  `nix develop -c make docs-check`, and `git diff --check` also passed.
- [x] 2026-06-27 public pending-order stream rendering:
  `cloud/sentry-api-cf/public/chain-stream.js` now dispatches Chain Hub `pending_order` WebSocket
  frames to a browser callback, and the observatory renders pending/filled/expired order overlays in
  the observed-unconfirmed mempool panel with decoded intent text. `nix develop -c make
  sentry-api-cf-test` passed with `159` tests after adding `dispatchChainStreamMessage` and
  `formatPendingOrderIntent` regressions; `nix develop -c make sentry-api-cf-smoke`, Wrangler
  `--dry-run`, and `git diff --check` passed. Deployed Worker/static assets as `bean-sentry-api`
  version `1253b46e-2bb6-4f76-a70a-13d829e31be0`; public checks confirmed `/v1/health`,
  deployed `pending_order` dispatch/rendering assets, and WebSocket `init`.
- [x] 2026-06-27 pending-order push sink positive fixture:
  `PendingDexOrderPushSinkTest` now serves a standalone ledger-encoded Conway transaction CBOR from
  the coordinator mock. The transaction creates a Minswap V1 order output at the documented order
  script address with an inline swap datum, then proves `TxBodySeen` produces a Chain Hub
  `/v1/stream/pending-order?network=mainnet` POST with `dex=MINSWAP_V1` and decoded `intent`.
  `nix develop -c gradle :sentry-ingest:test --tests
  com.zw3rk.bean.sentry.ingest.PendingDexOrderPushSinkTest` passed; `git diff --check` passed.
- [x] 2026-06-27 SundaeSwap V3 durable pool fixture increment:
  `bean-index/src/test/resources/dex/sundae-v3/pools/ada-chairman-meow.properties` now carries the
  live ADA/ChairmanMeow pool id, pool NFT, token id, inline datum, slot/block, fees, protocol fees,
  and expected reserves. `SundaeSwapV3PoolDecoderTest` loads that resource instead of embedding the
  datum/value literals and asserts the protocol-fee reserve arithmetic. `nix develop -c gradle
  :bean-index:test --tests com.zw3rk.bean.index.dex.SundaeSwapV3PoolDecoderTest --tests
  com.zw3rk.bean.index.defi.MainnetFixturesTest` passed; `git diff --check` passed.
- [x] 2026-06-27 SundaeSwap V3 expanded durable fixtures:
  Koios-sourced properties now cover an additional ADA/NIKEGIRL pool, two token/token before/after
  scoop pool pairs (`NIGHT/USDM`, `NIGHT/USDA`), two consumed real swap-order datums, and scoop
  summary deltas under `bean-index/src/test/resources/dex/sundae-v3/{pools,orders,scoops}/`.
  `SundaeSwapV3PoolDecoderTest` decodes the real pool fixtures and asserts expected token/token pool
  deltas; `SundaeSwapV3OrderDecoderTest` decodes the real consumed order datums. `nix develop -c
  gradle :bean-index:test --tests com.zw3rk.bean.index.dex.SundaeSwapV3PoolDecoderTest --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3OrderDecoderTest` passed.
- [x] 2026-06-27 SundaeSwap V3 raw scoop CBOR and redeemer regression:
  the two scoop summary fixtures now include Koios `tx_cbor`, expected input/output counts, and spend
  redeemer indices. `SundaeSwapV3ScoopFixtureTest` decodes the raw transactions with
  `ConwayTx.decodeTransaction` and verifies tx id, old-pool/order inputs, new-pool output, pool NFT,
  and non-empty spend redeemer payloads. While adding that evidence, `BlockProjector` was fixed to
  project decoded Conway `redeemerCbor()` payloads instead of the empty `datum()` field; the regression
  in `BlockProjectorTest` uses the real Sundae scoop fixture to prevent empty redeemers from being
  stored. `nix develop -c gradle :bean-index:test --tests com.zw3rk.bean.index.BlockProjectorTest
  --tests com.zw3rk.bean.index.SpendRedeemerTest --tests
  com.zw3rk.bean.index.RocksDbIndexTest --tests
  com.zw3rk.bean.index.dex.SundaeSwapV3ScoopFixtureTest` passed.
- [x] 2026-06-26T17:07Z public known-mempool evidence:
  `https://sentry-api.kalxas.com/v1/mempool?network=mainnet` returned 4 rows. The public
  `GET /v1/stream?network=mainnet` panels bundle also carried `mempool_count=4`; the first row had
  `last_seen="2026-06-26 17:04:14.348730368"`, `have_body=0`, `size_bytes=0`, `sensors=1`, and
  `unconfirmed_filter_applied=0`, proving the public panel data has fresh id-only/body-availability
  status. Keep deterministic feed and live pending-order proof todos open.
- [x] 2026-06-26 WingRiders scope gate:
  primary `WingRidersDexV2` pool/request CDDL was pinned in
  [wingriders.md](../research/dex/wingriders.md). Initial implementation scope is constant-product
  pools only; stableswap, multi-fee public schema, and unproven treasury/agent-fee accounting remain
  fail-closed until live fixtures and model changes prove them.
- [x] 2026-06-28 WingRiders exporter JSONL local gate:
  `CntDexExportMainTest.dexExportHelperWritesWingRidersRowsWithDexFilter` exports the real ADA/WRT
  before/after fixture with `--dex=WINGRIDERS_V2` semantics, validates pool reserves, fee numerator,
  swap amounts, and empty aggregate `order_ref`, and verifies a `MINSWAP_V1` filter does not emit
  WingRiders pool or swap files. At this local-gate checkpoint production coverage still required a
  backfill/load/deploy; the later accepted operator bundle proves public V2 constant-product rows.
  Verification: `nix develop --accept-flake-config -c gradle :bean-index:test
  --tests com.zw3rk.bean.index.CntDexExportMainTest --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest --tests
  com.zw3rk.bean.index.dex.WingRidersV2PoolDecoderTest --rerun-tasks`.
- [x] 2026-06-28 next-protocol local gate hardening:
  WingRiders pool decoding now rejects native-asset treasury overflow in
  `WingRidersV2PoolDecoderTest`, and MuesliSwap order-book modeling now has an inert
  `MUESLISWAP_ORDERBOOK` row-family enum plus `DexOrderBookFillTest` coverage proving row rendering,
  ADA-volume calculation, contained-fee evidence, no AMM reserve fields, and no mainnet registry
  registration. Verification: `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2PoolDecoderTest --tests
  com.zw3rk.bean.index.dex.DexOrderBookFillTest --rerun-tasks`.
- [x] 2026-06-28 WingRiders local Dex API route-readiness gate:
  `DexApiTest.wingRidersFixturesReachPoolsPairsVolumesAndTrades` drives the real ADA/WRT fixture
  through `DexPoolTracker`, `DexTradeTracker`, and `DexApi`, proving local read-model output has
  WingRiders pool rows, pair aggregates, volume rows, and recent trades with treasury-adjusted values.
  Verification: `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.http.DexApiTest --rerun-tasks`.
- [x] 2026-06-28 WingRiders compact-pool negative hardening:
  `WingRidersV2PoolDecoderTest.wrongRequestHashDuplicateDatumAssetsAndMissingDatumReserveReject`
  builds synthetic compact pool datums against the live ADA/WRT pool value and proves fail-closed
  behavior for wrong request-validator hashes, duplicate ADA/ADA datum sides, and datum assets missing
  from the UTxO value. This closes the local invalid-datum-pair regression slice while leaving
  treasury/reward path vectors, external comparison, and production public coverage open. Verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2PoolDecoderTest --rerun-tasks`.
- [x] 2026-06-28 WingRiders non-positive minimum request hardening:
  `WingRidersV2OrderDecoderTest.swapRequestsWithNonPositiveMinimumStayVisibleButHaveNoIntent` proves
  compact swap action `0` requests with zero or negative `minWantedTokens` remain visible through
  `PendingOrderDetector` at the known request address with inline datum retained, while
  `WingRidersV2.decodeOrderIntent` fails closed and exposes no pending swap intent. Verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.WingRidersV2OrderDecoderTest --rerun-tasks`.
- [x] 2026-06-28 WingRiders guarded backfill/load helper:
  `scripts/wingriders-v2-backfill-load.sh` is the operator-safe path for future WingRiders-only
  production loads. It can run or filter a standard `--dex-only --dex=WINGRIDERS_V2` export, writes a
  `wingriders-v2-backfill.properties` summary, rejects leaked DEX rows, wrong-network rows,
  duplicate pool/swap keys, empty pool/swap outputs, and partial tmp exports, and supports
  ClickHouse HTTP or native-client staging. `scripts/test/wingriders-v2-backfill-load-test.sh` covers
  the positive filter path, fake export invocation, HTTP staging, evidence-checklist output, and
  negative guards. This was not public coverage until a real production load, Worker/static deploy,
  `/v1/status` and `/v1/dex/coverage` `public_row_dexes`, route, label, and dashboard evidence were
  archived; the later accepted operator bundle supplies that evidence for V2 constant-product rows.
  Verification: `nix develop --accept-flake-config -c bash
  scripts/test/wingriders-v2-backfill-load-test.sh` and `nix develop --accept-flake-config -c bash -c
  'shellcheck scripts/wingriders-v2-backfill-load.sh
  scripts/test/wingriders-v2-backfill-load-test.sh'`.
- [x] 2026-06-29 WingRiders filtered backfill cross-table guard:
  `scripts/wingriders-v2-backfill-load.sh` now rejects filtered `WINGRIDERS_V2` `dex_swap` rows
  unless each row has a matching filtered `dex_pool_state` row on
  `network/dex/pool_id/slot_no/tx_id`. The shell regression proves a positive shared-pool case with
  two distinct order refs and a negative orphan-swap case before ClickHouse staging. Verification:
  `bash scripts/test/wingriders-v2-backfill-load-test.sh`, `nix develop --accept-flake-config -c
  bash -c 'shellcheck scripts/wingriders-v2-backfill-load.sh
  scripts/test/wingriders-v2-backfill-load-test.sh'`, and `git diff --check`.
- [x] 2026-06-28 MuesliSwap order-book pre-decoder model:
  [muesliswap.md](../research/dex/muesliswap.md) now defines the legacy V1/V1.1 order-book fill model
  for `Dex.MUESLISWAP_ORDERBOOK` rows: candidate inputs, datum/redeemer/payout requirements,
  per-field mapping to `DexOrderBookFill`, cancel/no-row behavior, fail-closed negatives, and the rule
  that raw fill rows are not DEX volume/OHLC until matched-pair de-duplication exists. Verification:
  `nix develop --accept-flake-config -c make docs-check`.
- [x] 2026-06-28 MuesliSwap order-book local recognizer:
  `MuesliSwapOrderBook` is an unregistered local `DexDef` for the source-pinned V1/V1.1 order
  credentials. `MuesliSwapOrderBookTest` proves local pending-order visibility for the pinned open
  orders, wrong-credential silence, default mainnet-registry silence, empty pending intent, and no pool,
  swap, or `dex_orderbook_fill` rows from recognition alone. Verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.MuesliSwapOrderBookTest`.
- [x] 2026-06-28 MuesliSwap order-book wrong-address block-folding guard:
  `MuesliSwapOrderBookTest.wrongAddressOrderBookOutputsStayInvisibleToDetectorAndEnricher` mutates the
  pinned V1/V1.1 order credentials while preserving order-looking values/datum shapes and proves both
  local `PendingOrderDetector` and `DexCntEnricher` stay empty; the default mainnet registry also stays
  silent. Verification: `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.MuesliSwapOrderBookTest --tests
  com.zw3rk.bean.index.dex.MuesliSwapFixtureSeedTest --tests
  com.zw3rk.bean.index.dex.DexOrderBookFillTest --rerun-tasks`.
- [x] 2026-06-28 MuesliSwap AMM local batch-order step recognizer:
  `MuesliSwapAmm` now recognizes the source-pinned AMM batch-order credential in local registries and
  parses the batch-order `odStep` field. `MuesliSwapAmmPoolDecoderTest` proves the pinned real
  `Withdraw` and `Deposit` datums classify correctly, constructor `2` is reserved for
  `OneSideDeposit`, malformed/wrong-address/wrong-arity datums fail closed, local pending-order
  visibility remains undecoded, and the default mainnet registry stays silent. Verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.MuesliSwapAmmPoolDecoderTest`.
- [x] 2026-06-28 MuesliSwap AMM `OneSideDeposit` source-arity guard:
  `MuesliSwapAmm.parseBatchOrderStep` now accepts constructor `2` only with the pinned source shape
  of two fields: desired coin and minimum LP. `MuesliSwapAmmPoolDecoderTest` builds a source-shaped
  synthetic `OneSideDeposit` datum and proves constructor `2` with zero, one, or three fields fails
  closed. This does not close the real `OneSideDeposit` fixture, oracle comparison, or public coverage
  gates. Verification: `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.MuesliSwapAmmPoolDecoderTest --rerun-tasks`.
- [x] 2026-06-28 MuesliSwap live fixture seed increment:
  `MuesliSwapFixtureSeedTest` pins durable resources for the V1 hashless open order, V1.1 hash-only
  XRAY open order, AMM pool datum bytes, and AMM batch-order datum bytes. The test verifies recorded
  datum hashes against `Blake2b.hash256`, Plutus constructor shape, pool liquidity/fee fields, key
  asset quantities, and the datum-availability distinction for open order outputs. Verification:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.MuesliSwapFixtureSeedTest --rerun-tasks`.
- [x] 2026-06-28 MuesliSwap AMM local pool-state decoder:
  `MuesliSwapAmm` decodes the pinned real pool datum into a local `PoolState`, using the pool NFT as
  pool id, the source-pinned pool payment credential, the factory token gate, datum asset order, ADA
  and native reserve amounts, and fee `30/10000`. `MuesliSwapAmmPoolDecoderTest` covers the positive
  pool decode, local-registry pool-row emission, default mainnet-registry silence, batch-order
  rejection, missing/duplicate/non-one pool NFT, missing factory/datum, wrong address, malformed
  datum, extra asset, missing reserve, and the guard that `DexRegistry.mainnet()` still does not expose
  `MUESLISWAP_AMM`. Verification: `nix develop --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.MuesliSwapAmmPoolDecoderTest --tests
  com.zw3rk.bean.index.dex.MuesliSwapFixtureSeedTest --tests
  com.zw3rk.bean.index.dex.DexRegistryTest --rerun-tasks`.
- [x] 2026-06-28 DEX pool hash-only datum resolution:
  `Pools.latestPerPool` now has an index-backed overload that resolves hash-only pool datums through
  `QueryIndex.datum(hash)`, verifies the resolved bytes hash back to the output datum hash, and keeps
  the legacy inline-only overload fail-closed. `DexCntEnricher`, `DexPoolTracker`, and
  `DexTradeTracker` use the index-backed path when a context/live index is available. The local
  Muesli AMM regression covers no-resolver silence, hash-mismatched resolver silence, index-backed
  pool-row emission, live `IndexIngestor` ordering, reserve-delta trade tracking, and default mainnet
  registry silence. Verification: `nix develop --accept-flake-config -c gradle :bean-index:test
  --tests com.zw3rk.bean.index.dex.MuesliSwapAmmPoolDecoderTest --tests
  com.zw3rk.bean.index.dex.DexCntEnricherTest --tests
  com.zw3rk.bean.index.dex.DexPoolTrackerTest --tests
  com.zw3rk.bean.index.dex.DexTradeTrackerTest --rerun-tasks`.
- [x] 2026-06-28 MuesliSwap AMM old/new pool-state vectors:
  [MuesliSwap AMM old/new pool vectors](../reports/2026-06-28-muesliswap-amm-swap-vector.md)
  records Koios `tx_utxos`/`utxo_info`/`datum_info` evidence for the existing
  `MuesliSwapTestPool` fixture's previous state and a second worldmobiletoken reserve-delta pair.
  The fixture tests pin unchanged pool datums, reserve deltas `+18122/-3487` and
  `+617137331/-3308809402`, the `DirectSwap` redeemer shape for the first pair, local
  tracker/enricher swap rows, and default mainnet-registry silence. Verification: `nix develop
  --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.MuesliSwapFixtureSeedTest --tests
  com.zw3rk.bean.index.dex.MuesliSwapAmmPoolDecoderTest --rerun-tasks`.
- [x] 2026-06-28 MuesliSwap AMM non-swap Withdraw and Deposit vectors:
  [MuesliSwap AMM old/new pool vectors](../reports/2026-06-28-muesliswap-amm-swap-vector.md)
  now also records transaction `1750fa665aca20b66e7b4ed8a346be6c7c082ff01f0f3308c6bb446c597db6da`,
  which spends a worldmobiletoken `Withdraw` batch order, and transaction
  `71695aaaf12ac48039fe58400e0933efcb7ea30a3217a4a550aeb0680f7522e1`, which spends a SUNDAE
  `Deposit` batch order. The fixtures pin `odStep` constructors `1` and `0`, consumed/balanced
  liquidity evidence, reserve deltas `-265512667/-1060545776` and `+43206479/+10000000324`,
  matching total-liquidity changes, `Swaps.fromDelta` silence, local tracker/enricher no-swap
  behavior, and default mainnet-registry silence. Remaining Muesli AMM gates are `OneSideDeposit`
  vector coverage, oracle/app comparison, production backfill/load, coverage-route evidence, and
  dashboard evidence. Verification: `nix develop --accept-flake-config -c gradle :bean-index:test
  --tests com.zw3rk.bean.index.dex.MuesliSwapFixtureSeedTest --tests
  com.zw3rk.bean.index.dex.MuesliSwapAmmPoolDecoderTest`.
- [x] 2026-06-28 MuesliSwap AMM malformed/wrong-address negative hardening:
  `MuesliSwapAmmPoolDecoderTest` now covers block-folding regressions where a pool-looking value at
  the wrong script address or a right-address output with malformed pool datum bytes must not appear
  in `Pools.latestPerPool` or `DexCntEnricher` rows. It also covers structured malformed pool datums
  for wrong constructor, wrong field count, non-constructor asset refs, bad policy/name lengths,
  duplicate ADA sides, zero liquidity, negative fee, and oversized fee. `MuesliSwapAmm.feeOf` now
  fails closed to `0/10000` instead of throwing on an oversized datum fee. Verification: `nix develop
  --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.MuesliSwapAmmPoolDecoderTest --tests
  com.zw3rk.bean.index.dex.MuesliSwapFixtureSeedTest`.
- [x] 2026-06-28 MuesliSwap AMM spoof/system-asset negative hardening:
  `MuesliSwapAmmPoolDecoderTest` now pins fail-closed behavior for zero and negative pool NFT
  quantities, non-one factory token quantities, pool-looking values spoofed at the batch-order script,
  and real batch-order datums placed at the pool script. Verification: `nix develop
  --accept-flake-config -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.dex.MuesliSwapAmmPoolDecoderTest`.
- [x] 2026-06-28 MuesliSwap AMM local export/API readiness:
  `MuesliSwapAmmFixtureSupport` exposes the existing AMM swap, withdraw, and deposit pool fixtures to
  exporter/API tests. `CntDexExportMainTest` proves an explicit local registry can export
  `MUESLISWAP_AMM` pool and swap rows, excludes non-swap liquidity movements from `dex_swap`, and
  keeps the default mainnet registry silent. `DexApiTest` proves local pools, single-pool lookup,
  pairs, volume, and recent trades render Muesli rows while the default mainnet registry returns no
  Muesli pool/volume rows. Verification: `nix develop --accept-flake-config -c gradle
  :bean-index:test --tests com.zw3rk.bean.index.CntDexExportMainTest --tests
  com.zw3rk.bean.index.http.DexApiTest --tests
  com.zw3rk.bean.index.dex.MuesliSwapAmmPoolDecoderTest`.

## Public Sentry API routes

The public Cloudflare Worker base URL is `https://sentry-api.kalxas.com`. The dashboard uses these
same routes:

```sh
curl -sf "https://sentry-api.kalxas.com/v1/dex/pools?network=mainnet"
curl -sf "https://sentry-api.kalxas.com/v1/dex/coverage?network=mainnet"
curl -sf "https://sentry-api.kalxas.com/v1/dex/volume?network=mainnet"
curl -sf "https://sentry-api.kalxas.com/v1/cnt/tokens?network=mainnet"
curl -sf "https://sentry-api.kalxas.com/v1/mempool?network=mainnet"
```

## Sundae V3 safe backfill runbook

Canonical operator runbook:
[Runbook - SundaeSwap V3 DEX backfill](../runbooks/sundae-v3-backfill.md). Keep that runbook as the
source of truth for commands; this section only records the safety invariants and evidence gates in
the analytics todo plan. The executable checklist is
[runbook section 0](../runbooks/sundae-v3-backfill.md#0-operator-evidence-checklist): Box B
export/backfill artifacts, Box A ClickHouse promotion and row-count captures, Cloudflare
Worker/static status metadata, public route and screenshot evidence, and the final fast-forward-only
landing check must be run in that order for each production DEX/CNT reload.

Do not load a raw experimental `cntDexExport` directory with
`config/sentry-clickhouse/load.sh`: that path would append every Minswap `dex_swap` row again. The
Sundae path must create a filtered artifact and promote only `SUNDAESWAP_V3` rows. The helper's own
export path passes `--dex-only --dex=SUNDAESWAP_V3 --experimental-sundae-v3-context-trades`; the
JSONL filter remains as a second guard and for older mixed raw exports.

Dry-run the operator plan:

```sh
scripts/sundae-v3-backfill-load.sh \
  --network=mainnet \
  --raw-out-dir=/home/angerman/cardano-bean/sentry-dex-mainnet-sundae-v3-raw-$(date -u +%Y%m%dT%H%M%SZ) \
  --filtered-dir=/home/angerman/cardano-bean/sentry-dex-mainnet-sundae-v3-only-$(date -u +%Y%m%dT%H%M%SZ) \
  --immutabledb=/srv/bean-index/fg/mainnet-fg.db \
  --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx \
  --cip26-dir=/srv/bean-index/cip26-registry/mappings \
  --dry-run
```

First run `--filter-only` and inspect the generated
`sundae-v3-backfill.properties`; it must show non-zero `filtered_swap_rows`, no non-Sundae rows in
the filtered JSONL files, and non-empty `order_ref` values:

```sh
scripts/sundae-v3-backfill-load.sh \
  --network=mainnet \
  --raw-out-dir=/home/angerman/cardano-bean/sentry-dex-mainnet-sundae-v3-raw-<run> \
  --filtered-dir=/home/angerman/cardano-bean/sentry-dex-mainnet-sundae-v3-only-<run> \
  --immutabledb=/srv/bean-index/fg/mainnet-fg.db \
  --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx \
  --cip26-dir=/srv/bean-index/cip26-registry/mappings \
  --filter-only
```

Do not rerun the current full-from-genesis `--filter-only` command on Box B without an optimization
or an explicitly accepted multi-day window. On 2026-06-27 it reached only `250,000/13,587,204`
blocks (`1.8%`) at about `33 blk/s`, with an ETA around `6,736m`; the run was interrupted and its
partial output was removed before any ClickHouse write.

Promote only after the Box B pool-audit gate and manual filtered-artifact review pass. The helper
loads staging tables, rejects duplicate staged swap keys, and inserts into canonical ClickHouse via
anti-join so an idempotent rerun cannot append duplicate `dex_swap` rows:

```sh
CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
scripts/sundae-v3-backfill-load.sh \
  --network=mainnet \
  --export-dir=/home/angerman/cardano-bean/sentry-dex-mainnet-sundae-v3-raw-<run> \
  --filtered-dir=/home/angerman/cardano-bean/sentry-dex-mainnet-sundae-v3-only-<run> \
  --apply-schema
```

Box B currently has HTTP access to ClickHouse (`http://10.0.40.1:8123/`) but not native
`clickhouse-client`/TCP access. Do not append `multiquery=1` to that HTTP endpoint; ClickHouse 24.3
rejects it. Use a source export that contains the helper's per-statement HTTP splitter.

After promotion, capture the operational evidence row with the runbook section 0 command for
`scripts/dex-cnt-operational-evidence.sh`. The required bundle is `evidence.md`,
`evidence.properties`, ClickHouse row/protocol TSVs, public DEX/CNT route samples, Worker status JSON,
static observatory HTML, dashboard screenshot PNG, public route transcript, DEX label audit, CNT label
audit, and any required-protocol filtered artifacts. Keep the pre/post Minswap counts,
protocol-specific staged/promoted counts, duplicate-swap verification, and the evidence bundle path in
the production note alongside that bundle.

Archive the Box B pool-audit gate before promotion. Use `--out` so any failed audit gate still leaves
a durable JSON artifact for `lode/reports/`:

```sh
RUN_ID=$(date -u +%Y%m%dT%H%M%SZ)
nix develop -c gradle :bean-index:sundaeV3PoolAudit \
  -PsundaeV3PoolAuditArgs="--off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx --out=lode/reports/sundae-v3-pool-audit-${RUN_ID}.json --fail-on-asymmetric-fees"
```

With the directional-fee schema extension in place, non-zero `asymmetric_fees` is informational and
should decode as `DECODED`. If the command exits non-zero, keep the JSON artifact and leave Sundae
public registration/backfill blocked until the reported unsupported decoder status is fixed or
explicitly excluded.

## CIP-26 production export runbook

Production CNT exports must use a local Cardano Token Registry mirror. The exporter accepts an
optional `--cip26-dir=<mappings-dir>` and otherwise falls back to an empty registry; without the flag,
`cnt_asset.ticker` and `cnt_asset.name` are empty and `cnt_asset.decimals` defaults to `0`. That is
degraded output and must not be loaded as the production CNT view.

Use this Box B path unless the deployment note records a deliberate replacement:

```sh
REGISTRY_MIRROR=/srv/bean-index/cip26-registry
CIP26_MAPPINGS_DIR="$REGISTRY_MIRROR/mappings"
```

Provision or refresh the mirror before every production CNT export:

```sh
scripts/cip26-registry-refresh.sh "$REGISTRY_MIRROR"
test -d "$CIP26_MAPPINGS_DIR"
cat "$REGISTRY_MIRROR/source.properties"
```

Record `source.properties` and the export `--out-dir` in the production lode note before loading
`cnt_asset` rows. Those values identify the exact registry input used for `ticker`, `name`, and
`decimals`.

Canonical recurring production operation:

```sh
BOX_A_CLICKHOUSE_HOST=box-a-clickhouse-host
NETWORK=mainnet \
EXPECTED_CNT_ROWS=10313963 \
scripts/cip26-cnt-reload.sh \
  --registry-mirror=/srv/bean-index/cip26-registry \
  --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx \
  --out-dir=/home/angerman/cardano-bean/sentry-cnt-mainnet-cip26-$(date -u +%Y%m%dT%H%M%SZ) \
  -- --host "$BOX_A_CLICKHOUSE_HOST" --user sentry_loader
```

Run this weekly after the registry mirror refresh, and immediately after any urgent token-registry
metadata correction that should be reflected publicly. The registry refresh validates every mirrored
mapping as JSON with a non-empty `subject`, and the reload rejects reused mirrors whose
`source.properties` commit, mapping count, or `cip26_dir` do not match the active mirror. The script
refreshes the mirror unless `--skip-registry-refresh` is passed, runs a CNT-only export, rejects
missing metadata/partial files/DEX side effects, loads a staging table, checks row/key counts and
core-field equality, atomically swaps `sentry.cnt_asset`, invokes
`config/sentry-clickhouse/cnt-dex-verify.sh`, and then runs `scripts/cip26-public-evidence.sh` plus
`scripts/cnt-label-audit.sh` against the public API. The reload archives `public-route-evidence.txt`,
`cnt-label-audit.txt`, and `cnt-label-audit.json` in the export directory. Use `--export-only` to
validate the mirror and export artifact without touching ClickHouse.

Canonical mainnet production export:

```sh
nix develop -c gradle :bean-index:cntDexExport \
  -PcntDexExportArgs="--network=mainnet --immutabledb=/srv/bean-index/fg/mainnet-fg.db --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx --cip26-dir=${CIP26_MAPPINGS_DIR} --out-dir=sentry-cnt-dex"
```

CNT-only refresh after DEX rows are already loaded:

```sh
nix develop -c gradle :bean-index:cntDexExport \
  -PcntDexExportArgs="--network=mainnet --cnt-only --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx --cip26-dir=${CIP26_MAPPINGS_DIR} --out-dir=sentry-cnt-mainnet-$(date -u +%Y%m%dT%H%M%SZ)"
```

Safe ClickHouse replacement for a production CNT-only reload:

`sentry.cnt_asset` is a `ReplacingMergeTree(updated_at)` keyed by
`(network, policy_id, asset_name)`. Public routes use `FINAL`, but blindly appending a replacement
snapshot leaves physical duplicates and can let a stale row win if timestamps tie. For production,
load the CIP-26-enriched export into a staging table, copy other networks across, validate, then swap
with `RENAME TABLE`.

```sh
NETWORK=mainnet
OUT=/home/angerman/cardano-bean/sentry-cnt-mainnet-<timestamp>
FILE_ROWS=$(wc -l < "$OUT/cnt_asset.jsonl" | tr -d ' ')
RUN_ID=$(date -u +%Y%m%d_%H%M%S)
STAGE="sentry.cnt_asset_reload_${RUN_ID}"
BACKUP="sentry.cnt_asset_before_cip26_${RUN_ID}"
CH=(clickhouse-client) # add --host/--port/--user flags for Box A when needed

"${CH[@]}" --multiquery --query "
DROP TABLE IF EXISTS ${STAGE};
CREATE TABLE ${STAGE}
(
  network LowCardinality(String), policy_id String, asset_name String, fingerprint String,
  supply UInt256, holder_count UInt64, first_mint_slot UInt64,
  ticker String, decimals UInt32, name String, updated_at DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(updated_at)
ORDER BY (network, policy_id, asset_name);
INSERT INTO ${STAGE}
SELECT * FROM sentry.cnt_asset FINAL WHERE network != '${NETWORK}';
"

"${CH[@]}" --input_format_defaults_for_omitted_fields=1 \
  --query "INSERT INTO ${STAGE} FORMAT JSONEachRow" < "$OUT/cnt_asset.jsonl"
```

Pre-swap checks:

```sh
"${CH[@]}" --query "
SELECT count() AS rows,
       uniqExact(tuple(network, policy_id, asset_name)) AS keys,
       countIf(ticker != '' OR name != '' OR decimals != 0) AS cip26_rows
FROM ${STAGE} FINAL WHERE network='${NETWORK}'"

"${CH[@]}" --query "
SELECT count() AS core_mismatches
FROM (SELECT * FROM sentry.cnt_asset FINAL WHERE network='${NETWORK}') o
INNER JOIN (SELECT * FROM ${STAGE} FINAL WHERE network='${NETWORK}') n
USING (network, policy_id, asset_name)
WHERE n.supply != o.supply OR n.holder_count != o.holder_count
   OR n.first_mint_slot != o.first_mint_slot"
```

Require `rows == keys == $FILE_ROWS`, `cip26_rows > 0`, and `core_mismatches == 0` when replacing a
metadata-only snapshot from the same LSM state. Then atomically swap and verify:

```sh
"${CH[@]}" --query "RENAME TABLE sentry.cnt_asset TO ${BACKUP}, ${STAGE} TO sentry.cnt_asset"

NETWORK=mainnet CNTDEX="$OUT" REQUIRE_CIP26_METADATA=1 \
  config/sentry-clickhouse/cnt-dex-verify.sh -- "${CH[@]:1}"

scripts/cip26-public-evidence.sh --network=mainnet --api-base=https://sentry-api.kalxas.com
```

Rollback:

```sh
BAD="sentry.cnt_asset_bad_${RUN_ID}"
"${CH[@]}" --query "RENAME TABLE sentry.cnt_asset TO ${BAD}, ${BACKUP} TO sentry.cnt_asset"
```

Derive Cardano Native Token (CNT) and DEX analytics — *which* tokens, price, trades,
volume, liquidity/TVL — from data cardano-bean already captures and folds. This is a
**decoding + aggregation** build, **not** a capture build: every byte we need (token
bundles, datums, redeemers, mint fields, the full UTxO) is already in `bean-index` and in
the sentry's captured blocks. The net-new work is a per-DEX **datum/registry decoding
layer** plus aggregation and serving.

---

## 0. Goal & scope

**In scope (on-chain / ADA-denominated, derivable from what we capture):**
- **Token discovery & identity** — every `(policyId, assetName)` seen, supply (mint/burn),
  holders/concentration, first-seen, fingerprint, and current public `cnt_asset` CIP-26
  `ticker`/`decimals`/`name`; CIP-25/CIP-68 provenance and CIP-26
  logo/description/url require the metadata projection work before public claims.
- **Price** — AMM spot price = pool reserve ratio (read straight from the pool UTxO value),
  plus OHLC candles from the block-by-block pool/trade series. ADA-denominated.
- **Trades** — per-swap: pair, side, amount-in/out, trader, slot, DEX (decode the batcher
  tx + order datums / pool reserve delta).
- **Volume** — sum of trade sizes per pair / DEX / window.
- **Liquidity / TVL** — pool reserves × price, per pool / pair / DEX.
- **Real-time overlay (sentry differentiator)** — pending swaps in the mempool, batcher
  races, propagation timing (gated on the inbound-mempool fix; see §8).

**Non-goals (now):**
- **Fiat (USD) price** — needs an off-chain ADA/USD feed; ADA/token-denominated only here.
  Optional later: read on-chain Charli3/Orcfax price datums as a cross-check (§5 P5).
- Order routing internals of off-chain aggregators (we see the *executed* on-chain txs).
- CEX data (out of scope — on-chain only).

---

## 1. Why eUTxO makes this clean (background)

Cardano DEXs are mostly **AMMs with a batcher model**:
- A **pool** is a single script UTxO holding `{tokenA, tokenB, ADA, the pool's identity
  NFT}`; its datum holds fee/params. **Spot price *is* the reserve ratio in that UTxO's
  value** — read it, no execution replay, no event logs. Track the pool UTxO across blocks
  → a price/TVL series.
- A **swap** is a user-posted **order** UTxO (datum = "offer X of A, want ≥ Y of B, pay
  me here"); a DEX **batcher** consumes the pool + a batch of orders in one tx → a new pool
  + payouts. A trade is fully reconstructable from the order datums + the pool reserve delta
  + the batcher tx's outputs.

Contrast EVM (events/logs + ABI): Cardano has **no events**, but doesn't need them — the
**state is the UTxO value** and the **intent is the datum**. The trade-off: **no ABI
standard**, so each DEX has bespoke addresses, a pool-NFT policy, and a datum layout → a
**per-DEX decoder**. That decoder (plus its maintenance across DEX versions) is the only
real work.

---

## 2. What already exists (grounded — do not rebuild)

| Surface | Where | Gives us |
|---|---|---|
| **Plutus Data decoder** | `bean-index/.../cnt/PlutusData.java` — `decode(byte[])`, sealed `Constr/DataMap/DataList/DataInt/DataBytes` (tags 121–127, 1280+, 102, 2/3) | decode pool/order datums |
| **Token identity/metadata** | `cnt/` — `Cip25`(721 NFT meta), `Cip26{Entry,Fetcher,Registry,Archive}`(off-chain FT registry: ticker/decimals/logo), `Cip67`(name labels), `Cip68`(datum meta + reference-NFT resolve), `AssetFingerprint`(CIP-14 `asset1…`), `AdaHandle`, `Bech32`, `CardanoAddress` | "which tokens" + naming **≈ already built** |
| **Asset/UTxO/datum index** | `InMemoryIndex`/`OffHeapIndex` + `QueryIndex`: `matchesByAsset`, `matchesByPolicy`, `assetSupply`, `assetFirstMintSlot`, `datum(hash)`, `script(hash)`; `Match{assets:MultiAsset, datum:DatumRef(NONE/HASH/INLINE), scriptHash, spentAt(redeemer)}` | find pools by policy/address; read reserves; resolve datums |
| **Ledger tx model** | `ledger-conway`: `Transaction{mint:MultiAsset, inputs, outputs, referenceInputs, ...}`, `Output{value, datum(inline/hash), referenceScript}`, `WitnessSet{redeemers(tag/index/datum/exUnits), plutusDatums}`, `MultiAsset{quantities:Map<AssetId,BigInteger>}`, `AssetId{policyId,assetName}` | everything a swap needs |
| **Fold/event seam** | `ChainEventBus.subscribe()` (RollForward/RollBackward/ToOrigin), `IndexIngestor`, rollback-aware (`HandleIndex`, `AnchorArchiveJob` are the templates) | a rollback-aware DEX folder |
| **Serving** | `EntityApi`(address/tx/asset/handle JSON), `KupoHttpServer`, `OgmiosServer`, `UtxoRpcServer`, `QueryIndex` | extend with asset + DEX endpoints |
| **Public pipeline** | sentry capture → `ClickHouseSink` → `sentry.*` schema (ReplacingMergeTree, MVs) → `cloud/sentry-api-cf` worker → observatory SPA | the public CNT/DEX dashboard home |
| **Edge capture** | sentry forwards raw tx/block bytes + `tx_id_seen`; mempool path gated on the inbound fix ([[sentry-mempool-capture-inbound]]) | the real-time overlay feed |

**Original build scope:** per-DEX pool/order **datum extractors**; a **DEX registry**
(addresses/policies/schemas); a **pool-state tracker** + **trade decoder** folding off the
bus; aggregation (volume/OHLC/TVL); an **asset entity** endpoint + **`/v1/dex/*`** +
**`/v1/cnt/*`** endpoints; ClickHouse `dex_*`/`cnt_*` tables + observatory views; the
**mempool overlay**. The local implementation is now present; production proof is the live
Box A/Box B/Cloudflare/differential sequence in §5 P3-P4 and the handoff report.

---

## 3. Architecture & module placement

Two consumers, one shared decoding core:

- **Authoritative analytics (works today, from blocks): `bean-index`.** A new
  **`bean-index/.../dex/`** package (next to `cnt/` + `PlutusData`) holding the registry,
  the per-DEX decoders, a `DexPoolTracker` + `DexTradeTracker` that **subscribe to
  `ChainEventBus`** (rollback-aware, mirroring `AnchorArchiveJob`/`HandleIndex`), and the
  aggregation. Served via `EntityApi` + new endpoints. This is the source of truth for
  totals (volume/TVL).
- **Public, multi-vantage dashboard + real-time overlay: the sentry pipeline.** The
  **enricher** reuses the same `dex/` decoders to fold captured blocks → ClickHouse
  `dex_*`/`cnt_*` tables; the cf-worker serves `/v1/dex/*` + `/v1/cnt/*`; the observatory
  renders it. The **mempool overlay** decodes pending orders from captured tx bytes.

**Rule of thumb:** all decoding/aggregation is **pure, immutable, side-effect-free**
(functional style, per CLAUDE.md). Only the trackers hold (rollback-aware) state, behind
the single-writer ingest lock, exactly like the existing index folders. Confirmed (index)
vs pending (mempool) are kept as **distinct** surfaces — never conflated.

---

## 4. Data model (records)

```
DexId            = enum/string (minswap_v2, sundaeswap_v3, wingriders, muesli, geniusyield, …)
DexDef           = { id, displayName, version, poolAddresses[], poolNftPolicy,
                     orderAddresses[], decodePool(Match,PlutusData), decodeOrder(Match,PlutusData) }
PoolState        = { dex, poolId, assetA, assetB, reserveA, reserveB, lpAsset, feeBps,
                     slot, blockNo, txId }     // priceA = reserveB/reserveA (decimal-adj); tvlAda = …
DexTrade         = { dex, poolId, pair, side(BUY/SELL), amountIn, amountOut, priceAda,
                     trader, slot, blockNo, txId }
Candle           = { pair, interval, openTime, open, high, low, close, volumeAda, trades }
TokenStats       = { assetId, fingerprint, ticker?, decimals?, name?, supply, holders,
                     firstMintSlot, poolCount, volume24hAda? }
```

---

## 5. Phased plan (smallest-useful-first; TDD red→green→refactor, +/- tests per rule 0/4/8)

### Phase 0 — CNT token analytics (mostly exists; harvest it)
- **T0.1 — Asset entity endpoint.** `EntityApi.asset(policyId, assetName)` → supply
  (`assetSupply`), first-mint (`assetFirstMintSlot`), holders + balances + concentration
  (`matchesByAsset` → distinct addresses), fingerprint (`AssetFingerprint`), metadata
  (CIP-25/68 on-chain + CIP-26 off-chain). +/- tests (known asset; nonexistent; NFT vs FT).
- **T0.2 — CIP-26 fetch wired fail-closed.** Use `Cip26Fetcher`/`Registry`/`Archive` to
  populate ticker/decimals/logo, content-addressed + cached (mirror the anchor-archive
  pattern). +/- tests (hit/404/registry-miss).
- **T0.3 — Token leaderboard.** `/cnt/tokens` ranked by holders / supply / first-seen
  (and later poolCount/volume). Design for scale on a full index (incremental asset
  registry, not a full scan per request). +/- tests.

### Phase 1 — DEX registry + pool-state tracker (price + TVL)
- **T1.1 — `DexRegistry` + `DexDef`.** Seed **Minswap v2** (pool script addr, pool-NFT/
  factory policy, order addr) — the majority of CV volume. Data-driven (+ v1). +/- tests
  that real Minswap pool/order UTxOs match the registry and others don't.
- **T1.2 — Minswap pool datum decoder.** `MinswapPoolDatum.parse(Constr)` (fee/identity);
  reserves from the pool UTxO `value` (Match.assets + coin). Golden vectors: **real
  on-chain Minswap pool UTxOs** → assert decoded reserves/fee. +/- tests.
- **T1.3 — `DexPoolTracker`.** Subscribe to `ChainEventBus`, rollback-aware; per block find
  tracked pool UTxOs (by pool-NFT policy via `matchesByPolicy` / pool address), decode →
  `PoolState`, compute `priceA = reserveB/reserveA` (decimal-adjusted) + `tvlAda`. Keep
  latest + bounded history. Regression test: a reorg rolls pool state back correctly.
- **T1.4 — Serve pool state.** `/dex/pools`, `/dex/pool/{id}`, `/dex/pairs` (price,
  reserves, TVL). +/- tests vs golden pool snapshots.

### Phase 2 — Trade decoding (volume + OHLC)
- **T2.1 — Swap recognition + order decoder.** Detect batcher txs (consume a tracked pool
  UTxO + recreate it); decode consumed order datums (`MinswapOrderDatum`) and/or compute
  trades from the pool reserve delta + payouts. Golden vectors: **real batcher txs**. +/-.
- **T2.2 — `DexTradeTracker` + volume aggregation.** Emit `DexTrade`s; aggregate volume per
  pair/DEX/window + trade count + VWAP. Rollback-aware. +/- + regression (reorg).
- **T2.3 — OHLC candles.** 1m/5m/1h/1d candlesticks per pair from the trade/pool-state
  series. Pure aggregator. +/- tests (boundary/empty-interval/gap).
- **T2.4 — Serve trades/volume/OHLC.** `/dex/trades`, `/dex/volume`, `/dex/ohlc/{pair}`.
  +/- tests.

### Phase 3 — Public dashboard (Box B export + sentry ClickHouse + cf-worker + observatory)
- **T3.1 — Reuse decoders in the enricher + ClickHouse schema.** New tables
  `sentry.dex_pool_state`, `sentry.dex_swap`, `sentry.cnt_asset` (ReplacingMergeTree;
  ORDER BY (network, pool_id/asset, slot_no); partition (network, date)) + rollup MVs
  (volume/OHLC). +/- tests on the schema + idempotent re-push.
- **T3.2 — Authoritative export → ClickHouse.** Replay Box B's settled ImmutableDb with
  `:bean-index:cntDexExport` → `dex_pool_state`, `dex_swap`, and `cnt_asset` JSONEachRow files.
  For mainnet, pass `--off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx` so CNT snapshot rows reuse
  the existing LSM index while DEX rows stream from `/srv/bean-index/fg/mainnet-fg.db`; pass
  `--cip26-dir=/srv/bean-index/cip26-registry/mappings` so production CNT rows carry registry
  `ticker`, `name`, and `decimals`.
  Load those files on Box A with `config/sentry-clickhouse/load.sh ... sentry-cnt-dex`.
  Reconcile the public cache against bean-index authority; avoid duplicate `dex_swap` loads unless
  the target table/partition has been cleared.
- **T3.3 — cf-worker endpoints.** `/v1/dex/{pools,pairs,trades,volume,ohlc}`,
  `/v1/cnt/{tokens,token}`.
- **T3.4 — Observatory dashboard.** Top tokens, price charts, volume, per-pair pages.

### Phase 4 — Mempool real-time overlay (sentry; **gated on the inbound fix**, [[sentry-mempool-capture-inbound]])
- **T4.1 — Decode pending DEX orders** from captured mempool tx bytes (needs **inline**
  datums; CIP-32, used by modern DEXs). New `dex_order_seen` surface (payload type or
  enricher-side decode).
- **T4.2 — Pending-swap + batcher-race stream.** Real-time pending orders over the existing
  SSE/WebSocket hub; batcher latency / first-seen-by-region.
- **T4.3 — Confirmed-vs-pending reconciliation.** Match mempool orders to on-chain
  execution → fill/expiry/realized-slippage.

### Phase 5 — Advanced analytics (optional/later)
- Cross-DEX **arbitrage** (price divergence in adjacent blocks), **wash-trading**,
  **whale/flow**, **per-trader P&L**, **Charli3/Orcfax** on-chain oracle cross-check,
  more DEXs (SundaeSwap v1/v3, WingRiders, MuesliSwap order-book, GeniusYield, Splash, VyFi).

---

## 6. DEX registry & per-DEX decoder contract

Each DEX is a `DexDef` plugged into `DexRegistry` (data-first; one decoder file per DEX,
versioned). Priority by CV volume: **Minswap (v1+v2) → SundaeSwap (v1+v3) → WingRiders →
MuesliSwap → GeniusYield → Splash/Spectrum → VyFinance**. Contract:
- **Identify:** pool by `poolNftPolicy` (each pool carries a unique identity NFT) and/or
  pool script address; orders by order/batcher address.
- **Decode pool:** `(Match poolUtxo, PlutusData datum) → Optional<PoolState>` — reserves
  from the UTxO value, fee/identity from the datum.
- **Decode order:** `(Match orderUtxo, PlutusData datum) → Optional<DexOrder>`.
- **Reconstruct swap:** `(oldPool, newPool, consumedOrders, payouts) → List<DexTrade>`.
Decoder drift across DEX versions is expected, ongoing maintenance — keep each decoder
small, versioned, and golden-tested.

---

## 7. Testing & oracle strategy (rules 3, 4, 8, 9)

- **Golden vectors from REAL on-chain DEX txs** (port, don't invent): capture real Minswap/
  Sundae pool UTxOs + batcher txs; assert decoded reserves, fee, price, and reconstructed
  trades byte/number-exact. Adversarial: malformed/old-version datums, non-DEX UTxOs at a
  DEX address, partial batches, expired orders.
- **Differential vs external oracles**, opt-in/gated like `pluc-diff`/`onchain-diff`:
  compare bean's pool price / pair volume against **Minswap's own API**, **TapTools**, or
  **DexHunter** for a sample of pools/windows; and against on-chain **Charli3/Orcfax** price
  datums. Tolerances documented.
- **Reconciliation:** the sentry/ClickHouse numbers must match the bean-index authoritative
  numbers (the index is the oracle for the dashboard).
- **Regression per bug** (rule 9): each decoder/rollback bug → a failing test first.

---

## 8. Caveats, risks, non-goals

- **USD needs an external feed** — everything here is ADA/token-denominated; fiat is one
  off-chain input (or read on-chain Charli3/Orcfax).
- **Completeness = full chain** — totals (volume/TVL) come from bean-index (whole chain),
  **not** the sampled sentry; the sentry adds timing/mempool, not totals.
- **Mempool overlay needs inline datums + inbound** — datum-hash orders only reveal their
  datum when spent; and the mempool feed itself is gated on the preprod/mainnet inbound fix
  ([[sentry-mempool-capture-inbound]]).
- **Decoder maintenance** — per-DEX, per-version; the dominant ongoing cost. Mitigate with
  a small, versioned, golden-tested decoder per DEX and a data-driven registry.
- **Index scale** — token enumeration / holder scans on a full mainnet index must be
  incremental (an asset registry + rollups), not full scans per request.

---

## 9. Definition of done (per phase)

Per change: red→green→refactor · positive + negative tests · golden vectors from real
on-chain data · regression test if a bugfix · Apache-2.0 header · `lode/` updated ·
`make verify-rules` green. A **new ADR** records where DEX analytics live, the per-DEX
decoder contract, and the USD-oracle boundary. Phase exit = the phase's endpoints serve
real, oracle-cross-checked numbers for at least Minswap on at least one network.
```
