---
type: Plan
title: "bean-sentry observatory UI polish"
---

# bean-sentry observatory UI polish

**Status:** UI implemented, deployed, and backed by mainnet DEX/CNT ClickHouse data (2026-06-26).  
**Scope:** clarify the public observatory panels without changing the underlying capture or ClickHouse
schemas.

**2026-07-05 sentry UI landing addendum:** local git contains `d2585f4fd`
(`sentry-ui: tighten stream rendering and add mockups`) and `bcf0b0b3d`
(`mockups: add sentry reimagined design set`), and both commits are reachable from local `master`,
`docs/lode-cleanup`, and `review/sentry-ui-responsiveness`. Older unchecked linear-landing bullets in
this historical ledger should not be read as current evidence that the sentry UI branch remains
unrebased or unmerged locally.

**2026-07-05 CNT/DEX source refresh:** current Worker source and tests include
`WINGRIDERS_V2` in `public_row_dexes`, and the accepted CNT/DEX operator bundle archives WingRiders V2
constant-product route evidence. Older WingRiders public-coverage todos below are superseded except
for future reloads, stableswap/unproven variants, and unrelated protocol breadth.

## Todos

- [x] Make the click-to-expand block detail panel wider so the selected block summary and tx details fit.
- [x] Render transaction output values on separate lines: ADA first, then one native asset per `+ amount asset`
  line.
- [x] Shorten long hex-like asset labels with a stable middle elision, e.g. `000de14...7f05752b1`.
- [x] Keep token quantities amount-first (`7,219,555,968,259 NIGHT`) to match ledger value reading order.
- [x] Show mempool `last_seen` as a relative age (`18s ago`, `8m ago`, etc.).
- [x] Make the mempool body column explicit that the panel shows body availability, not raw body contents.
- [x] Add panel-format regression coverage for known-mempool rows with and without fetched bodies:
  relative age, body captured/id-only labels, and hidden size for id-only rows.
- [x] Capture public evidence that the known-mempool panel receives non-empty rows with `last_seen`
  timestamps and body-availability status; if either is missing, fix the capture/API path before
  marking the panel complete for mainnet.
- [x] Make the streaming aggregate `panels` bundle fail-soft and expose a public mempool verification
  route, so a single ClickHouse query failure cannot leave the observatory panel stuck at `loading...`.
- [x] Add a clearer description for the quarantined UTxO-rule validator panel.
- [x] Align quarantined validator labels and values consistently.
- [x] Rewrite the deep-validator summary to distinguish expected lag/window rejects from genuine rejects.
- [x] Add explicit DEX/CNT empty-state copy that names the operator-run ClickHouse export/load gate.
- [x] Run the operator production path for DEX/CNT visibility: export/load `dex_pool_state`, `dex_swap`,
  and `cnt_asset` into Box A ClickHouse, then deploy the Cloudflare Worker/static assets.
- [x] Decode printable native-asset names for DEX pairs and CNT rows in the API/UI while preserving raw
  asset IDs. Examples verified live: `PAW/CHICOIN`, `SNEK/ADA`, top CNT `HOSKY`.
- [x] Provision a stable CIP-26 token-registry mirror on Box B and record its path/source commit.
- [x] Update the CNT/DEX export runbook so production CNT exports pass `--cip26-dir=<mappings-dir>`
  and document the degraded no-registry output mode.
- [x] Add the recurring CIP-26 CNT reload operation to the todo/runbook path so future registry
  metadata refreshes are scripted, staged, validated, and recorded instead of ad-hoc.
- [x] Add/export-test a warning for CNT exports run without `--cip26-dir`.
- [x] Rerun the mainnet CNT-only export with `--cip26-dir`, reload ClickHouse `cnt_asset`, and verify
  registered assets have curated ticker/name/decimals publicly.
- [x] Before the CIP-26 ClickHouse swap, validate the export artifact itself: final
  `cnt_asset.jsonl` exists, row count matches the previous mainnet snapshot key count, registry
  metadata rows are non-zero, and the run did not leave only `.tmp` output.
- [x] Add a regression check for `--cnt-only` export mode so a CNT metadata refresh does not rewrite
  `dex_pool_state`/`dex_swap` files or redo the expensive DEX portion.
- [x] After the CIP-26-enriched reload, verify the top-CNT panel does not present a raw fingerprint or
  hex asset id as the primary label when a registry name/ticker or printable asset-name fallback exists;
  include holder count, raw supply, and decimal-adjusted display evidence for the previous
  `asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9` top-row case.
- [x] Add a route/UI regression fixture for the previous
  `asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9` case, covering
  label priority, raw supply, decimal-adjusted supply, and fallback display.
- [x] Audit public DEX pair labels such as `7ccb5f1c63/be18c25cdb`: classify each as missing
  registry metadata, unprintable asset-name bytes, or a missing DEX decoder/backfill issue, then either
  render the curated/decoded label or an explicitly shortened raw fallback.
- [x] Re-check the public DEX pools panel for the reported `7ccb5f1c63/be18c25cdb`-style pair labels:
  capture the live API row, confirm whether this is a stale Worker/static deploy, stale ClickHouse
  load, or an expected shortened raw fallback, and update route/UI regression fixtures before the fix.
- [x] Re-check the public top-CNT panel for the reported
  `asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9` primary label and raw-looking supply display:
  verify CIP-26 ticker/name/decimals are present in the active public route and fix the stale
  registry/export/load/Worker/panel stage if not.
- [x] Add an explicit public evidence check for the CIP-26 load after every CNT refresh: the top-CNT
  route must include at least one known registry-enriched row and the previously reported raw asset
  must not appear as the primary label when registry or printable-byte metadata is available.
- [x] Keep the public DEX/CNT panel copy and runbook explicit that current production DEX rows cover
  Minswap V1/V2 + SundaeSwap V3 only until additional protocol decoders are researched, implemented,
  tested, and backfilled.
- [x] Record the public API base URL and route examples for `/v1/dex/*`, `/v1/cnt/*`,
  `/v1/dex/coverage`, and `/v1/mempool` so users do not have to infer the Cloudflare endpoint from
  deploy notes.
- [x] Deploy the latest recent-DEX-trades panel and order-detail-capable Worker/static bundle after
  the Box A ClickHouse `dex_swap` schema migration is applied; then capture public route evidence for
  `/v1/dex/trades`, `/v1/dex/pairs`, `/v1/dex/pools`, and `/v1/dex/coverage`.
- [x] Local `/v1/dex/trades` route discoverability fix: the Worker now accepts
  `/v1/dex/trades?network=<net>` without a pair filter and returns recent global swaps, while malformed
  `pair` filters still fail before ClickHouse. This is covered by Worker and SQL-builder regression
  tests; public deploy/evidence for the updated route remains part of the next Worker/static deploy
  gate below.
- [ ] Add and backfill public DEX rows beyond the current Minswap V1/V2 + SundaeSwap V3 set; a
  protocol can be locally implemented before it is accepted as public coverage, so close this only
  after decoder tests, production export/load evidence, and `/v1/dex/coverage` rows exist. Track
  per-protocol implementation and public-row gates in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md).
- [ ] After each future DEX decoder/backfill, update `/v1/dex/coverage`, observatory copy, and
  route-level tests so the public UI states exactly which protocols are included.
- [ ] After every future DEX/CNT production reload or Worker/static deploy, run public route evidence
  checks and update this plan's verification log with route counts, representative decoded labels,
  top-CNT registry metadata, and the `/v1/dex/coverage` protocol set.
- [x] 2026-06-29 linear-history refresh: `work/cnt-dex-followups` was rebased onto local
  `master` with no merge commits; re-check `master...HEAD` immediately before landing.
- [x] 2026-06-29 linear-history refresh after the DEX guard batch is mirrored in the analytics plan:
  the branch was rebased onto local `master`, merge count stayed `0`, and branch relation was
  `master...HEAD = 0 87`; final landing remains an unchecked fast-forward-only gate.
- [x] 2026-06-30 linear-history refresh after Minswap V2 pool-context hardening is mirrored in the
  analytics plan: the branch was rebased onto local `master` at `ad614fdbc`, merge count stayed `0`,
  and final landing remains an unchecked fast-forward-only gate.
- [x] 2026-06-30 UI audit after the Sundae pool-spend handoff verified the reported observatory
  polish items still match code and tests: block detail width, multi-line outputs, relative mempool
  age/body availability, validator copy/alignment, deep-validator copy, and DEX/CNT availability
  messaging. Optional additional static/browser regression hardening is recorded in
  [Next backlog worker batch - 2026-06-30](../reports/2026-06-30-next-backlog-worker-batch.md).
- [x] 2026-06-30 optional static UI/backend regression hardening is complete: panel-format tests now
  pin block detail width, validator note/alignment, deep-validator expected-vs-genuine copy, DEX/CNT
  empty-state wiring, panel headings, and multi-asset alignment; panel SQL tests pin the
  `reject_class`-based deep-validator contract. Verification:
  `node --test --experimental-transform-types test/panel-format.test.ts test/panels.test.ts
  test/worker-cnt-dex-label.test.ts test/worker-body-routes.test.ts test/chain-render.test.ts`
  passed with `97` tests.
- [ ] Integrate this work back to `master` with linear history only by fast-forward; no merge commit.

## User-reported missing-item cross-check

- [x] Wider `ON THE SPINE` click-to-expand block panel for large block numbers and selected-block
  summaries.
- [x] Multi-line transaction output values: ADA first, then one native asset per amount-first
  `+ quantity asset` row, with long hex-like labels shortened by stable middle elision.
- [x] Known-mempool panel body/timestamp clarity: relative `last_seen` age, body-availability copy,
  and body-captured/id-only regression coverage.
- [x] Quarantined validator panel clarity: description explains the UTxO-rule verdict surface, and
  label/value alignment is consistent.
- [x] Deep-validator copy separates expected tip-window/lag rejects from genuine reject signals.
- [x] DEX pools and top-CNT visibility: mainnet ClickHouse export/load/deploy completed, public route
  examples recorded, and empty-state copy names the export/load gate.
- [x] Public DEX pair and top-CNT label regressions: reported raw pair fragments now resolve to
  decoded labels where metadata permits, top CNT prefers CIP-26 ticker/name, and both have public
  evidence/regression checks.
- [x] CIP-26 production metadata load: Box B mirror, exporter `--cip26-dir`, staged ClickHouse reload,
  public evidence script, and recurring reload runbook are tracked in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#cip-26-production-export-runbook).
- [x] Latest "track all missing items" request is mirrored in the analytics todo ledger:
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#explicit-user-report-todo-sync-2026-06-28)
  now keeps unchecked items for future DEX protocol breadth, WingRiders public coverage, remaining
  non-Minswap protocols, recurring label-quality audits, recurring CIP-26 reload health,
  deterministic mempool body capture, live pending/filled order proof, deploy evidence, and
  linear-history integration.
- [x] Latest follow-up tracking audit is mirrored in the analytics open-only ledger:
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live)
  keeps the remaining unchecked items scoped to deploy/status evidence, future DEX coverage,
  label-quality gates, CNT/CIP-26 health, deterministic mempool proof, and linear-only integration.
- [x] Current parallel backlog batch is mirrored in the analytics ledger and report:
  [DEX parallel backlog batch - 2026-06-29](../reports/2026-06-29-dex-parallel-batch-plan.md)
  assigns local MuesliSwap order-book API isolation and Sundae V3 exporter/non-swap guard work while
  leaving public DEX breadth, production reloads, mempool proof, status/UI evidence, and linear
  landing unchecked until evidence exists.
- [x] Current local parallel guard outcomes are mirrored in the analytics ledger: the MuesliSwap
  order-book API isolation and Sundae V3 non-swap export guards are complete locally, while public
  DEX breadth, production reloads, mempool proof, status/UI evidence, and linear landing remain
  unchecked evidence gates.
- [x] Current "track all missing items in the todo list" follow-up is mirrored in the same analytics
  open-only ledger after the CIP-26 metadata-load question; no current user-facing missing item is
  only tracked in conversation.
- [x] Latest "track all of these missing items in the todo list" follow-up is mirrored in the
  analytics open-only ledger after the order-book route evidence work; the remaining unchecked gates
  cover future DEX breadth, MuesliSwap/GeniusYield order-book proof, recurring label and CIP-26
  health, deterministic mempool bodies, live pending/filled order proof, deploy evidence, and
  linear-only integration.
- [x] Post local Splash weighted-v2 and GeniusYield audit-tooling work is mirrored in the analytics
  ledger: remaining unchecked items are still mainnet-index, production backfill/deploy, recurring
  evidence, deterministic mempool, or linear-history gates.
- [x] Post local MuesliSwap row-key hardening todo audit is mirrored in the analytics ledger:
  no current missing item from chat is untracked; the open gates remain future DEX breadth,
  MuesliSwap/GeniusYield public order-book proof, recurring label and CIP-26 health, deterministic
  mempool bodies, live pending/filled order proof, deploy evidence, and linear-only integration.
- [x] Post status/coverage and pending-order network-boundary hardening todo audit is mirrored in the
  analytics ledger: the checked hardening slices are recorded there, and all remaining public
  coverage, metadata, mempool, deploy/status, and linear-history gates stay unchecked in the open
  todo set rather than living only in chat.
- [x] 2026-06-29 latest todo audit is mirrored in the analytics ledger: current missing items remain
  explicit unchecked work for future DEX protocol breadth, DEX/CNT label-quality gates, recurring
  CIP-26 production-health evidence, deterministic mempool bodies, live pending/filled order proof,
  deployment/status evidence, and linear-only integration.
- [x] 2026-06-29 latest "track all missing items" follow-up is mirrored in the analytics ledger:
  nothing from the current user-facing missing-item thread is tracked only in chat; still-open items
  remain unchecked in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-sync-2026-06-29).
- [x] 2026-06-29 parallel remaining-work split is mirrored in the analytics ledger:
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#parallel-remaining-work-split-2026-06-29)
  now breaks the remaining work into local MuesliSwap datum-shape hardening, WingRiders production
  backfill/load, recurring CNT/CIP-26 and deploy evidence, deterministic mainnet mempool proof,
  live pending/filled proof, per-protocol blocked research gates, and linear-only landing.
- [x] Current 2026-06-29 missing-item follow-up is mirrored in the analytics ledger: the CIP-26
  production load is recorded as present evidence, recurring CNT/CIP-26 health remains unchecked, and
  the next VyFinance provisional local fixture-seed task is explicit without claiming public DEX coverage.
- [x] 2026-06-29 parallel-worker integration is mirrored in the analytics ledger: Minswap V2 resolver
  seam, pending-order evidence-age checks, WingRiders public-coverage guard, Splash/Spectrum local
  fixture seeds and operation manifest, and the provisional VyFinance ADA/USDA seed are checked as
  local slices, while production/public gates remain unchecked.
- [x] 2026-06-29 follow-up local DEX tooling is mirrored in the analytics ledger: the Minswap V2
  QueryIndex resolver plus bean-index resolver snapshot/lookup endpoints and the Splash/Spectrum
  consumed-order audit command are checked as local slices, while ingest-cache/live-evidence and
  Splash public coverage remain unchecked.
- [x] 2026-06-29 next parallel-worker batch is mirrored in the analytics ledger:
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#next-parallel-worker-batch-after-minswapsplash-slices-2026-06-29)
  records the active Minswap ingest-cache worker and the ready-but-blocked WingRiders, CNT/CIP-26,
  Worker/static deploy, deterministic mempool, live pending/filled, Splash/Spectrum, VyFinance, and
  Muesli/GeniusYield worker prompts.
- [x] 2026-06-29 Minswap V2 ingest-cache local slice is mirrored in the analytics ledger:
  `CachedMinswapV2PoolPairResolver` and `PendingDexOrderPushSink` cache wiring are checked as local
  work, while production configuration and live pending/filled evidence remain unchecked.
- [x] 2026-06-29 Minswap V2 ingest-cache tip guard is mirrored in the analytics ledger: untagged or
  malformed pool-pair snapshots, including non-32-byte tip hashes and LP/pool-id mismatches, now fail
  closed instead of keeping pair context current.
- [x] 2026-06-30 Minswap V2 pool-context hardening is mirrored in the analytics ledger: pool-looking
  values now need `MSP` plus one LP asset, address-aware decoding checks the trusted pool credential,
  and the QueryIndex resolver ignores wrong-credential candidates. Production Minswap V2 pending/filled
  evidence remains unchecked there.
- [x] 2026-06-29 local-backlog audit is mirrored in the analytics ledger: after excluding operator,
  full-index, recurring, and external-authority gates, no clean unchecked local implementation item
  remains beyond hardening slices such as the Minswap ingest-cache tip guard.
- [x] 2026-06-29 follow-up backlog-worker audit is mirrored in the analytics ledger:
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#next-backlog-worker-batch-while-muesli-waits-2026-06-29)
  records that the latest read-only agent found no bounded local implementation/test item after
  excluding operator, full-index, recurring, deploy, and authority gates. The next worker prompts stay
  parked as WingRiders production coverage, CNT/CIP-26 reload evidence, Worker/static deploy evidence,
  deterministic mainnet mempool proof, live pending/filled proof, full-index protocol scans,
  Splash/Spectrum authority evidence, VyFinance authority evidence, and linear-only landing.
- [x] 2026-06-29 fresh parallel backlog batch is mirrored in the analytics ledger:
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#next-backlog-worker-batch-while-muesli-waits-2026-06-29)
  records the active WingRiders, CNT/CIP-26, Worker/static deploy-evidence, and deterministic
  mempool/live-order audit agents while keeping the actual production/public gates unchecked until
  route, label, status, body, stream, browser, and linear-history evidence is archived.
- [x] 2026-06-29 fresh parallel backlog outcomes are mirrored in the analytics ledger: WingRiders stays
  operator-gated, CNT/CIP-26 reloads now write durable provenance artifacts locally, future deploy
  evidence now checks the global `/v1/dex/trades` route, and the JDK coordinator has local public
  body-GET parity. Public deploy, deterministic mempool, live pending/filled, and linear-history gates
  remain unchecked there.
- [x] 2026-06-29 standalone public evidence smoke hardening is mirrored in the analytics ledger:
  no-pair `/v1/dex/trades?network=<net>&limit=5` is now checked by both the durable operational
  evidence path and the lightweight public evidence path, with negative fixtures for malformed,
  empty, wrong-network, missing-field, and raw-label responses. This does not claim a public deploy.
- [x] 2026-06-29 coordinator body-route parity hardening is mirrored in the analytics ledger:
  `BodyKeys` is now the JDK key contract for claim, PUT, public GET/HEAD, and bloom rebuild, while
  the Cloudflare Worker uses matching validation and route tests for GET, HEAD, claim, PUT, exact
  control routes, and malformed keys. Deterministic mainnet capture evidence remains unchecked.
- [x] 2026-06-29 deploy/load preflight recheck is mirrored in the analytics ledger: local `wrangler`
  is available through nix for dry-run/local Worker checks, but ClickHouse, mainnet index inputs,
  Cloudflare credentials, and controlled-node inputs are still absent, so production deploy/reload,
  WingRiders public rows, and public no-pair trades evidence remain operator-gated.
- [x] 2026-06-29 VyFinance parallel authority recheck is mirrored in the analytics ledger:
  [2026-06-29-vyfinance-authority-recheck.md](../reports/2026-06-29-vyfinance-authority-recheck.md)
  records that public docs/GitHub/API/app/audit checks still found no deployable source/hash
  authority, so VyFinance public coverage remains blocked.
- [x] 2026-06-29 Splash/Spectrum parallel authority recheck is mirrored in the analytics ledger:
  [2026-06-29-splash-spectrum-authority-recheck.md](../reports/2026-06-29-splash-spectrum-authority-recheck.md)
  records updated live refs while keeping unresolved source mappings, stable mainnet refs, beacon
  evidence, and consumed-order vectors blocked.
- [x] Latest recent-DEX-trades/order-detail UI is public: the ClickHouse schema migration,
  Worker/static deploy, public `/v1/dex/trades` evidence, and populated Sundae order-detail rows are
  recorded in the verification log.
- [x] Current public DEX/CNT route recheck is mirrored in the analytics ledger:
  [Public DEX/CNT route recheck - 2026-06-29](../reports/2026-06-29-public-dex-cnt-recheck.md)
  confirms that, at the 2026-06-29 checkpoint, the public row set was
  `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3` and `WINGRIDERS_V2` was not public; DEX pair-label,
  CNT label, and CIP-26/order-detail
  evidence pass for the current public load without closing future reload/deploy gates.
- [x] Current 2026-06-30 public DEX/CNT drift recheck is mirrored in the analytics ledger:
  [Public DEX/CNT route recheck - 2026-06-30](../reports/2026-06-30-public-dex-cnt-recheck.md)
  confirms the same public row set and label/CIP-26 health, and records local hardening so future
  no-secret drift checks use `scripts/public-dex-cnt-recheck.sh`, `pipefail`, required artifact
  checks, and script-owned temp cleanup.
- [x] Current public recheck wrapper regression is mirrored in the analytics ledger:
  [Public DEX/CNT recheck wrapper fix](../reports/2026-06-30-public-recheck-wrapper-fix.md)
  records the fix for over-scoping order-detail evidence to default AMM DEX requirements. The
  corrected no-secret recheck passes against the public UI/API row set, while future protocol,
  reload, mempool, deploy, and UI/status acceptance gates remain unchecked.
- [x] Current local/operator-input preflight is mirrored in the analytics ledger:
  [CNT/DEX gate preflight - 2026-06-29](../reports/2026-06-29-cnt-dex-gate-preflight.md)
  records that no mainnet off-heap/LSM index, ClickHouse endpoint, Wrangler deploy environment,
  controlled mainnet node, or upstream deployed-contract authority is available in this worktree, and
  no newly actionable bounded local UI/API/test slice remains.
- [x] Current parallel continuation audit is mirrored in the analytics ledger:
  [CNT/DEX continuation audit and lode index gate - 2026-06-29](../reports/2026-06-29-cnt-dex-continuation-audit-index-gate.md)
  records that the UI and protocol audits found no locally closable public DEX/CNT item, while the
  one local tooling gap was closed by adding generated-index freshness to `docs-check`.
- [x] Current post-Minswap V2 local-evidence worker batch is mirrored in the analytics ledger:
  [DEX parallel backlog batch - 2026-06-29](../reports/2026-06-29-dex-parallel-batch-plan.md)
  records the latest local preflight, the completed read-only auditors, and the next handoff-ready
  worker prompts while leaving public DEX breadth, production reloads, mempool proof, live
  pending/filled proof, source-authority, deploy evidence, and linear landing unchecked.
- [x] Current no-secret CIP-26 registry refresh smoke is mirrored in the analytics ledger:
  [CIP-26 registry refresh smoke - 2026-06-29](../reports/2026-06-29-cip26-registry-refresh-smoke.md)
  records a public token-registry refresh with deterministic `mappings_sha256` provenance while
  leaving the recurring production CNT reload gate unchecked.
- [ ] Additional DEX visibility beyond Minswap V1/V2, SundaeSwap V3, and WingRiders V2
  constant-product rows remains missing by design until each protocol decoder is researched,
  implemented, tested, registered, exported, loaded, and reflected in `/v1/dex/coverage`.
- [x] The local MuesliSwap AMM hash-only pool-datum blocker is closed in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md): pool folding can resolve hash-only datum
  outputs through `QueryIndex` when an index is available. Muesli public coverage still remains open
  until remaining `OneSideDeposit`/oracle evidence, registration, backfill/load, `/v1/dex/coverage`,
  and public UI evidence land.
- [x] WingRiders V2 constant-product rows are public DEX coverage now: source identifiers, datum bytes,
  WRT-to-ADA and ADA-to-WRT swap fixtures, add-liquidity and withdraw-liquidity non-swap fixtures,
  real request-address detection, the local decoder, production backfill/load, `public_row_dexes`,
  label evidence, dashboard evidence, and public route evidence are accepted in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md). Still-missing variant vectors remain future
  work, not part of the current public claim.
- [x] WingRiders production-enablement hardening and accepted V2 public coverage are mirrored in the
  analytics ledger:
  the future filtered backfill/load helper now rejects orphan `dex_swap` rows without matching
  `dex_pool_state` rows before ClickHouse staging; the later accepted operator bundle closes the V2
  constant-product public coverage gate.
- [x] The "only Minswap rows are visible" report is closed for SundaeSwap V3: public non-Minswap rows
  are deployed, `/v1/dex/coverage` names the protocol set, and the observatory copy no longer implies
  broader coverage than the loaded decoder set.
- [x] SundaeSwap V3 public visibility is complete: mainnet pool audit output was archived, the filtered
  Sundae-only ClickHouse backfill/load completed from the
  [Sundae V3 backfill runbook](../runbooks/sundae-v3-backfill.md), populated `order_ref` rows are
  visible in `/v1/dex/trades`, and `/v1/dex/coverage` plus panel copy name Sundae explicitly.
- [x] Box B clean source export now has the archive-ready Sundae V3 audit/export tools:
  `/home/angerman/cardano-bean-18dd36163` produced the archived mainnet pool-audit artifact. The
  installed service bundle remains a separate deployment path.
- [x] Sundae V3 directional-fee schema/UI blocker from the Box B audit is resolved locally: the 11
  asymmetric-fee candidates can now be represented with explicit bid/ask fee fields instead of being
  rejected by the pool decoder.
- [x] Box B pool audit was rerun with current directional-fee code and archived at
  [sundae-v3-pool-audit-20260626T235956Z.json](../reports/sundae-v3-pool-audit-20260626T235956Z.json);
  non-zero `asymmetric_fees` no longer fails the audit gate.
- [x] Sundae V3 public backfill production evidence is recorded: the additive pool-state schema was
  applied, filtered backfill/load completed, populated order-detail rows are public, and
  `/v1/dex/coverage` names Sundae.
- [x] The Sundae production backfill ClickHouse HTTP prerequisite is complete: Box B used a current
  source export with per-statement HTTP execution, `CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/`, and
  the fixed ClickHouse anti-join predicate.
- [x] The full-from-genesis Sundae export path has a local replacement:
  `CntDexExportMain --sundae-v3-fast-backfill` scans the off-heap pool-policy index for current pool
  rows, selects sparse candidate scoop blocks from spent order UTxOs, and uses the existing exact
  transaction-context decoder.
- [x] Sundae public visibility from the sparse fast path is complete: Box B run `20260627T183949Z`
  produced a validated filtered artifact, loaded ClickHouse, and yielded public `/v1/dex/*` evidence.
  The old 2026-06-27 Box B `--filter-only` attempt reached `250,000/13,587,204` blocks (`1.8%`) at
  about `33 blk/s`, with a roughly `6,736m` ETA, and must not be restarted blindly.
- [x] Historical sparse-run blocker todos below are closed by Box B run `20260627T183949Z`; keep the
  entries as run history and regression context for future exporter performance work.
- [x] The first sparse Box B attempt also remains an explicit blocked-run todo: source export
  `/home/angerman/cardano-bean-17b2dd472`, run id `20260627T032534Z`, was stopped after about 2.5 h
  because it emitted 480,783 historical pool rows and selected candidate blocks from spent pool
  outputs. Rerun only with the narrowed current-pool plus spent-order-UTxO path and archive row
  counts before load.
- [x] The second sparse Box B attempt is tracked separately: source export
  `/home/angerman/cardano-bean-4960b5f49`, run id `20260627T060429Z`, was stopped after about 68
  minutes. It proved the current-pool phase stayed bounded at 640 rows, but order-candidate
  collection was dominated by random tx-index lookups. Rerun only from a revision that maps the spend
  point hash to a block number through `ImmutableDb.get(hash)` before falling back to tx lookup.
- [x] The third sparse Box B attempt is also tracked: source export
  `/home/angerman/cardano-bean-933c9f127`, run id `20260627T071841Z`, was stopped after about 33
  minutes. It used the spend point hash but `ImmutableDb.get(hash)` still materialized block bytes.
  Rerun only from a revision that uses an in-memory `ImmutableDb.blockNo(hash)` accessor.
- [x] The fourth sparse Box B attempt is superseded and must remain tracked: source export
  `/home/angerman/cardano-bean-5f7d48bea`, run id `20260627T080248Z`, was stopped after `3h55m16s`.
  It used `ImmutableDb.blockNo(hash)`, kept the pool phase bounded at 640 rows, and reached 10,196
  swap temp rows, but the Java stack showed the generic context decoder still doing
  `OffHeapIndex.getMatch` random reads for candidate inputs. Rerun only from `9b9f9441a` or later,
  where the fast exporter reuses scanned order datums and previous pool states.
- [x] Do not mark Sundae public from the optimized rerun until the filtered artifact validates,
  ClickHouse staging/promotion completes, and public `/v1/dex/*` plus CNT/CIP-26 evidence passes.
- [x] The fifth sparse Box B attempt is also superseded and must remain tracked: source export
  `/home/angerman/cardano-bean-cf801170f`, run id `20260627T120000Z`, was stopped after `9m23s`
  before writing raw files. It avoided candidate-input lookups, but still fetched order datums before
  prefiltering by pool-spend tx. Rerun only from `39d67a50a` or later, where order datum reads are
  narrowed to order spends whose tx also spent a Sundae pool.
- [x] Do not mark Sundae public from the pool-spend-prefiltered rerun until the filtered artifact
  validates, ClickHouse staging/promotion completes, and public `/v1/dex/*` plus CNT/CIP-26 evidence
  passes.
- [x] The sixth sparse Box B attempt is superseded and must remain tracked: source export
  `/home/angerman/cardano-bean-5eaafafde`, run id `20260627T121300Z`, was stopped after `42m41s`.
  It completed the pool pass at 640 rows, but the order pass still walked full order matches through
  the generic payment-credential stream. Rerun only from `5b182af30` or later, where the off-heap
  stream checks spent entries before reading full order create records.
- [x] Do not mark Sundae public from the spent-order-stream rerun until the filtered artifact
  validates, ClickHouse staging/promotion completes, and public `/v1/dex/*` plus CNT/CIP-26 evidence
  passes.
- [x] The seventh sparse Box B attempt is superseded and must remain tracked: source export
  `/home/angerman/cardano-bean-0dbf111ff`, run id `20260627T130100Z`, was stopped after `42m20s`.
  It completed the pool pass at 640 rows and used the spent-order stream, but still walked the whole
  historical order credential. Rerun only from `43cf0cef7` or later, where order candidates are found
  through the spending-tx index for txs that spent a Sundae pool.
- [x] Do not mark Sundae public from the spending-tx-index rerun until the filtered artifact
  validates, ClickHouse staging/promotion completes, and public `/v1/dex/*` plus CNT/CIP-26 evidence
  passes.
- [x] The eighth sparse Box B attempt is superseded and must remain tracked: source export
  `/home/angerman/cardano-bean-466c26825`, run id `20260627T134900Z`, was stopped after `43m36s`.
  It completed the pool pass at 640 rows and used the spending-tx index, but the tx set still came
  from broad pool-policy matches before validating the spent pool datum. Rerun only from `c88d4297e`
  or later, where spent pool states are validated during the first pass and only decoded pool-spend
  txs feed order lookup.
- [x] Do not mark Sundae public from the validated-pool-spend rerun until the filtered artifact
  validates, ClickHouse staging/promotion completes, and public `/v1/dex/*` plus CNT/CIP-26 evidence
  passes.
- [x] The ninth sparse Box B attempt is superseded and must remain tracked: source export
  `/home/angerman/cardano-bean-2d9c5c265`, run id `20260627T144000Z`, was stopped after `44m04s`.
  It reached 640 current pool rows, then stayed in `OffHeapIndex.spentBy` / `resolve` for decoded
  pool-spend txs without producing swap rows. Rerun only from `fd842755e` or later, where off-heap
  spent-by results stream without list materialization and progress counters expose whether the
  pool-spend tx loop is advancing.
- [x] Do not mark Sundae public from the streamed-spentBy rerun until the filtered artifact validates,
  ClickHouse staging/promotion completes, and public `/v1/dex/*` plus CNT/CIP-26 evidence passes.
- [x] The tenth sparse Box B attempt is superseded and must remain tracked: source export
  `/home/angerman/cardano-bean-82cabc2dc`, run id `20260627T153100Z`, exposed the true pool-spend
  fanout: `pool_candidates=556613`, `pool_rows=665`, `pool_spending_txs=480135`. It was stopped after
  about 11 minutes in the streamed per-tx lookup loop without reaching the first progress checkpoint.
  Rerun only from `61d73e1d0` or later, where decoded pool-spend txs are grouped by block and matching
  scoop tx inputs are inspected from block-ordered reads.
- [x] Do not mark Sundae public from the block-grouped pool-spend rerun until the filtered artifact
  validates, ClickHouse staging/promotion completes, and public `/v1/dex/*` plus CNT/CIP-26 evidence
  passes.
- [x] The eleventh sparse Box B attempt is superseded and must remain tracked: source export
  `/home/angerman/cardano-bean-1159d229f`, run id `20260627T161900Z`, moved to block-grouped reads but
  then spent several minutes in `OffHeapIndex.getMatch` while resolving every input of matching scoop
  txs. Rerun only from `9ca2aaf51` or later, where the order scan checks SPEND redeemer-indexed
  inputs and skips known pool input refs before reading candidate order matches.
- [x] Do not mark Sundae public from the redeemer-filtered scoop-input rerun until the filtered
  artifact validates, ClickHouse staging/promotion completes, and public `/v1/dex/*` plus CNT/CIP-26
  evidence passes.
- [x] Populated DEX order-detail UI proof is complete: public rows with non-empty `order_ref` render
  order refs, gross input/output, minimum output, payout, fee side, and decoded pair/asset labels in
  the deployed dashboard.
- [x] Add an opt-in public evidence-script guard for that future populated order-detail proof:
  `scripts/cip26-public-evidence.sh --require-dex-order-detail` now rejects missing order refs,
  invalid order amounts, missing fee side, and raw asset labels on `/v1/dex/trades`.
- [ ] Non-Minswap DEX label quality remains tracked after every future backfill: if public rows expose
  raw pair fragments, classify each as missing CIP-26 metadata, CIP-67/CIP-68 decoding, printable
  asset-name fallback, curated protocol alias, or expected shortened raw fallback before marking the
  protocol's public coverage complete.
- [x] Add reusable route/UI regression coverage for the reported DEX pair-label class after every DEX
  reload: `scripts/dex-pair-label-audit.sh` samples `/v1/dex/pools` and `/v1/dex/pairs`, rejects
  raw fragments and pool-NFT/CIP-67 prefixes such as `000de140`/`0014df10` as primary pair text,
  and records explicit shortened raw fallbacks for nameless native assets. The operational evidence
  helper archives this audit on every DEX/CNT evidence run. The local gate now also rejects
  malformed shortened fallbacks, raw side-label leaks on pools/pairs/volume/trades/order-book rows,
  and filtered required-DEX samples for future WingRiders/GeniusYield-shaped public proofs.
- [x] Extend the public evidence script and Worker tests so every DEX/CNT deploy checks
  `/v1/dex/pairs`, `/v1/dex/coverage`, the expected current protocol set, and the reported
  `7ccb5f1c63/be18c25cdb` raw-label class before accepting the public UI as healthy. The standalone
  public evidence gate now also checks side-label fields on filtered required-DEX pools/pairs and
  raw label diagnostics on populated DEX order-detail trades.
- [ ] Deterministic mainnet inbound mempool and live pending-order proof remain missing until the
  controlled-node feed produces captured bodies, decoded orders, and consumed-output reconciliation
  evidence.
- [x] Local pending-order stream-frame provenance is complete in the analytics ledger:
  generated local evidence now captures `pending_order` frames from a local SSE subscriber, records
  `stream_source=local_sse` and `stream_frames=2`, and keeps deterministic mainnet/live browser proof
  open until real public evidence exists.
- [x] Local pending-order DEX-label validation is mirrored in the analytics ledger:
  Worker and evidence validators now reject unknown `dex` labels instead of accepting arbitrary
  strings, while live mainnet pending/filled proof remains open until real captured orders exist.
- [x] Local GeniusYield config-reference hardening is mirrored in the analytics ledger:
  expected config ref NFT plus extra-asset pollution now fails closed in local config, fill, and audit
  tests. Public GeniusYield order-book coverage remains open until real vectors and production
  evidence exist.
- [ ] Live pending/filled DEX order UI proof remains open until mainnet evidence includes captured
  bodies, decoded order intents, `pending_order` stream frames, consumed-output reconciliation, and
  visible browser rendering.
- [x] Public `pending_order` stream rendering: the browser stream client consumes Chain Hub
  `pending_order` frames and displays them in the observatory.
- [ ] CIP-26 label quality is complete for the current mainnet load, but remains a recurring
  production todo: every CNT refresh must use the Box B mirror plus `--cip26-dir`, fail closed on
  zero registry rows, staged-swap ClickHouse, and capture public `/v1/cnt/*` evidence.
- [x] CIP-26 mirror provenance hardening is mirrored in the analytics plan:
  future registry refreshes write a deterministic `mappings_sha256`, reused mirrors validate it
  before CNT export/promotion, and shell regressions cover fresh, missing, and mismatched digest
  metadata. Recurring production reload/public evidence remains open.
- [x] Keep the exact top-CNT raw-label report covered as a recurring UI/API guard:
  `scripts/cnt-label-audit.sh` now requires the
  `asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9` row to render `HOSKY` on mainnet, records raw and
  decimals-adjusted supply evidence, and accepts shortened raw ids only when no registry,
  CIP-67/CIP-68, or printable-name label exists.
- [ ] If the public UI appears to lack a CIP-26 registry metadata load, verify the Box B mirror
  source commit, `--cip26-dir` export argument, ClickHouse `cip26_rows`, and public evidence script
  before accepting the deploy as healthy.
- [ ] Linear integration to `master` remains pending; use rebase or fast-forward only, with no merge
  commit.

## Current Open User-Facing Missing Items

- [x] The exact current UI reports are tracked here: wider `ON THE SPINE`, multi-line output values
  with shortened long asset labels, known-mempool body/timestamp clarity, quarantined-validator
  copy/alignment, and deep-validator reject wording are complete and covered above.
- [x] The latest public DEX/CNT/CIP-26 reports are mirrored in the analytics todo ledger:
  public `/v1/dex/*` URL discovery, current DEX protocol breadth, raw pair-label regressions,
  top-CNT `HOSKY`/CIP-26 label quality, and the registry-load health question are all explicitly
  tracked in [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md).
- [x] Public DEX rows are no longer Minswap V1/V2-only: SundaeSwap V3 rows are loaded,
  `/v1/dex/coverage` names the protocol set, and public route evidence is archived.
- [x] Treat "mainnet has no new DEX rows yet" as an export/load/deploy evidence gap for each new
  protocol: the Sundae gap is closed with ClickHouse schema/load, Worker/static deploy,
  `/v1/dex/coverage`, and public route evidence archived.
- [x] SundaeSwap V3 directional-fee support is implemented locally through storage/export/API/UI:
  bid/ask fee fields are preserved for asymmetric pools and rendered in the DEX pools panel.
- [x] SundaeSwap V3 public visibility is complete: production applied the additive ClickHouse schema,
  performed the filtered Sundae backfill/load, updated `/v1/dex/coverage`, and archived public
  route/UI evidence.
- [x] The ClickHouse HTTP loader prerequisite is complete for Sundae: Box B used
  `CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/`, per-statement HTTP splitting, and the fixed anti-join
  predicate.
- [x] Keep the slow-export blocker attached to Sundae visibility as a local implementation item:
  the faster validated backfill path is now `--sundae-v3-fast-backfill`.
- [x] Keep the production evidence blocker attached to Sundae visibility: the fast path ran on Box B,
  loaded ClickHouse, and passed public route/UI checks.
- [x] Harden future Sundae filtered backfill reruns against duplicate pool-state keys:
  `scripts/sundae-v3-backfill-load.sh` now rejects duplicate filtered `SUNDAESWAP_V3` pool rows before
  staging, with regression coverage that keeps the fast summary count matched so the duplicate-key
  guard is what fails.
- [x] Populated DEX order-detail evidence is present: public `/v1/dex/trades` rows have non-empty
  `order_ref`, gross input/output, minimum output, payout, fee side, decoded pair labels, and visible
  dashboard rendering.
- [ ] DEX pair-label quality remains open for future protocols. If public rows show raw fragments
  like `7ccb5f1c63/be18c25cdb` or pool-NFT/CIP-67 prefixes, classify and fix the source through
  registry metadata, CIP-67/CIP-68 decoding, printable asset-name fallback, curated protocol metadata,
  or an explicit shortened raw fallback. The recurring release gate must include the strengthened
  local checks for malformed shortened fallbacks, required-DEX filtered side labels, order-book fill
  labels, and order-detail trade labels before any new protocol is marked public.
- [x] Latest DEX label-evidence hardening is mirrored in the analytics ledger: public evidence now
  rejects decoded `pair_label` values that drift away from decoded `asset_a_label`/`asset_b_label`
  sides. This is a local guard for future protocol loads and does not close the recurring DEX
  label-quality gate above.
- [x] Latest flow-shaped DEX label-evidence hardening is mirrored in the analytics ledger:
  `scripts/cip26-public-evidence.sh` now rejects stale decoded `pair_label` values on public
  order-detail trade rows and required order-book fill rows when they no longer match
  `asset_in_label`/`asset_out_label`.
- [x] Latest medium-length raw-hex label hardening is mirrored in the analytics ledger:
  public DEX/CNT evidence scripts now reject bare 17-31 character hex labels across DEX pair
  samples and CNT primary labels, while continuing to allow explicit shortened raw fallbacks.
- [x] Current required-DEX volume-label evidence hardening is mirrored in the analytics ledger:
  `scripts/cip26-public-evidence.sh --require-dex=<DEX>` now audits filtered `/v1/dex/volume`
  rows when present, rejects wrong-DEX volume rows and raw pair fragments, and keeps future
  protocol/public-coverage gates open until production evidence exists.
- [x] Current operational archive-evidence hardening is mirrored in the analytics ledger:
  `scripts/dex-cnt-operational-evidence.sh` now validates the exact archived required-DEX pools,
  pairs, volume, and order-book fill JSON files before accepting future deploy/backfill evidence.
  Those archived artifacts now also reject raw `pair_label`/side-label leaks and pair/side label
  drift before helper scripts can re-fetch cleaner rows.
- [x] Current operational DEX trade-label hardening is mirrored in the analytics ledger:
  recurring DEX/CNT evidence now requires decoded `asset_in_label` and `asset_out_label` on both
  global and pair-scoped `/v1/dex/trades` samples, rejects raw side-label leaks, and fails if
  `pair_label` drifts away from the decoded trade sides. Future public deploy/coverage gates remain
  open until live evidence is archived.
- [x] Current dry-run credential redaction is mirrored in the analytics ledger:
  operational evidence and CIP-26 reload dry-runs now redact ClickHouse password/token-like arguments,
  the operational evidence dry-run also redacts credentials embedded in `CLICKHOUSE_HTTP_URL`, and the
  reload smoke fake API includes the `/v1/dex/trades` route required by current public evidence.
- [x] Shared JVM body-key consumer hardening is mirrored in the analytics ledger: `sentry-event` now
  owns strict `raw/<network>/<tx|block>/<64-lowercase-hex>` parsing, and coordinator, enricher,
  ingest, and validator consumers use it so malformed stored or captured body keys cannot trigger
  coordinator body fetches.
- [x] Cloudflare sentry-api body-route fetch-boundary tests are mirrored in the analytics ledger:
  route tests now prove valid coordinator block-body fetch URLs for `/v1/block-contents` and
  block-hash-indexed `/v1/tx-detail`, 404-to-unavailable handling, malformed-hash no-fetch behavior,
  and rejection of body-route-incompatible hyphenated networks before coordinator fetch.
- [x] Current filtered DEX aggregate SQL hardening is mirrored in the analytics ledger:
  filtered `/v1/dex/pairs` and `/v1/dex/volume` no longer select `any(dex) AS dex` while filtering
  `WHERE dex = ...`, preventing ClickHouse alias substitution from breaking required-DEX public label
  audits after deploy. Public evidence remains open until the fixed Worker is deployed.
- [x] Current filtered DEX volume SQL hardening is mirrored in the analytics ledger:
  after the `db6014a` Worker deploy made no-pair trades and filtered pairs public, filtered
  `/v1/dex/volume?dex=<DEX>` still failed with ClickHouse `sum(String)`. The route now computes
  `volume_raw` in a subquery and stringifies only in the outer select; the follow-up
  `220462deb1f7` Worker deploy evidence passes for no-pair trades, filtered pairs, filtered volume,
  DEX/CNT label audits, and order-detail evidence.
- [x] Current public recheck transcript bookkeeping is mirrored in the analytics ledger:
  the 2026-06-29 public DEX/CNT recheck report now documents the `tee` commands that created its text
  evidence artifacts beside the JSON audit outputs.
- [x] Extend the generic label audit beyond top-N pools/pairs for future protocol work:
  `scripts/dex-pair-label-audit.sh` now audits volume rows, sampled trades, and repeatable
  `--require-dex=<DEX>` samples so low-volume protocols cannot evade the public label gate.
- [ ] CNT/CIP-26 quality is complete for the current mainnet load but stays in the recurring todo
  path: every CNT reload must refresh/use the Box B registry mirror, pass `--cip26-dir`, validate
  non-zero registry rows, promote through staging, and prove the top CNT still renders `HOSKY` instead
  of the reported raw fingerprint.
- [x] CNT/CIP-26 audit hardening is mirrored in the analytics ledger: the public CNT label audit now
  rejects duplicate sampled token identities and duplicate `/v1/cnt/token` detail rows. This guards
  future reload evidence without closing the recurring production reload todo above.
- [x] CIP-26 registry parsing hardening is mirrored in the analytics ledger: malformed present
  `decimals` values now fail closed instead of being silently truncated before future CNT reload
  evidence is generated.
- [x] Add ClickHouse-side CIP-26 evidence to the operational reload bundle: if the UI appears to have
  no registry metadata, `scripts/dex-cnt-operational-evidence.sh` now records and requires non-zero
  `cnt_cip26_rows`, while the existing public evidence script verifies the Worker response before a
  row is treated as an unknown-token fallback.
- [x] Add `/v1/cnt/token` detail evidence to the broad DEX/CNT operational bundle:
  `scripts/dex-cnt-operational-evidence.sh` now archives `public-cnt-token.json`, records the detail
  row count/fingerprint, and fails closed if the detail route is malformed, empty, or inconsistent
  with the sampled `/v1/cnt/tokens` row.
- [x] Add CNT-side raw-label leak detection to the standalone public evidence check:
  `scripts/cip26-public-evidence.sh` now rejects registry-enriched `/v1/cnt/tokens` rows whose
  `label` or `asset_name_label` still looks like a raw fingerprint, full raw asset id, raw hex, or
  shortened raw fallback. This keeps the CIP-26 metadata-load question attached to an enforceable
  public-route guard without closing the recurring production reload todo.
- [x] Current operational CIP-26 evidence hardening is mirrored in the analytics ledger:
  `scripts/dex-cnt-operational-evidence.sh` now counts ClickHouse `cnt_cip26_rows` with trimmed
  `ticker`/`name`, so whitespace-only metadata cannot satisfy future DEX/CNT reload evidence.
- [ ] Keep the "why don't we have a CIP-26 registry metadata load?" report attached to the recurring
  CNT reload todo: every production CNT refresh must prove the Box B mirror, exporter `--cip26-dir`,
  non-zero registry rows, staged ClickHouse swap, and public evidence before the UI is accepted.
- [x] Keep the public API route answer visible in this todo path: `https://sentry-api.kalxas.com`
  serves `/v1/dex/pools`, `/v1/dex/pairs`, `/v1/dex/trades`, `/v1/dex/volume`,
  `/v1/dex/coverage`, `/v1/cnt/tokens`, `/v1/cnt/token`, and `/v1/mempool`.
- [ ] Deterministic mainnet mempool and live pending/filled DEX order proof remain missing until
  captured bodies, decoded intents, consumed-output reconciliation, public stream evidence, and
  browser rendering are archived.
- [x] Local pending-order evidence packaging exists for the non-live path:
  `scripts/pending-order-local-evidence.sh` runs the real ingest sink against local mocks and archives
  fetched body keys, pending/filled posts with decoded intents, stream-frame text, and summary
  counters. The wrapper now also rejects malformed JSON, receiver-incompatible tx ids, missing coin,
  zero coin, invalid output indexes, bad/zero intent amounts, bad intent shape, and mismatched
  pending/filled identity while accepting reordered JSON fields. This remains synthetic and does not
  close the live browser/mainnet proof above.
- [x] Latest "track all of these missing items in the todo list" follow-up is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  the local pending-order evidence shape gap is now a checked item there, while deterministic mainnet
  mempool body capture, live pending/filled browser proof, future DEX coverage, recurring label and
  CIP-26 health, deploy evidence, and linear-only integration remain unchecked gates.
- [x] Latest 2026-06-29 "track all of these missing items" follow-up is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-sync-2026-06-29):
  the completed UI/present-public-route items stay checked, while public DEX protocol breadth,
  WingRiders, MuesliSwap AMM, MuesliSwap/GeniusYield order-book, Splash/Spectrum, VyFinance,
  future pair-label quality, recurring CNT/CIP-26 registry health, deterministic mempool body capture,
  live pending/filled order proof, deploy/status evidence, and linear-only integration remain unchecked.
- [x] Preserve linear history while refreshing this branch from `master`: the 2026-06-29 rebase
  completed with no merge commits.
- [ ] Preserve linear history when landing this branch: fast-forward only, no merge commit.

## Latest User-Report Todo Sync

- [x] The UI-only reports from the latest checklist are closed here: wider `ON THE SPINE`, multi-line
  output values with shortened asset labels, known-mempool body/timestamp rendering, quarantined
  validator description/alignment, and deep-validator copy.
- [x] The current public deploy questions are tracked in the analytics plan: public `/v1/dex/*` URL,
  SundaeSwap V3 visibility, route evidence, top-CNT `HOSKY` label evidence, and the current CIP-26
  registry load.
- [x] Data/ops misses are kept in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-sync-2026-06-29):
  future DEX protocol decoders/backfills, recurring pair-label audits, recurring CIP-26 reload health,
  deterministic mempool body capture, post-deploy evidence, and linear-only integration.
- [x] Latest follow-up missing-item sync is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#latest-missing-item-todo-refresh-2026-06-28-follow-up):
  WingRiders variant/reload evidence, remaining DEX protocols, pair-label quality, recurring CIP-26
  health, top-CNT display quality, deterministic mempool proof, deployment evidence, and linear-only
  integration remain explicit unchecked todos there.
- [x] Latest "track all missing items" follow-up was re-audited against
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#latest-missing-item-todo-refresh-2026-06-28-follow-up):
  the ledger now records the accepted WingRiders V2 public-coverage gate separately from still-open
  future reload and variant evidence.
- [x] Next-protocol local gate progress is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#latest-missing-item-todo-refresh-2026-06-28-follow-up):
  WingRiders now has native-asset treasury overflow fail-closed coverage, and MuesliSwap order-book has
  an inert row-family enum/test without public coverage.
- [x] WingRiders local route-readiness progress is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#latest-missing-item-todo-refresh-2026-06-28-follow-up):
  the local rich DEX API read model now has fixture coverage for WingRiders pools, pairs, volumes, and
  trades; later accepted operator evidence closes the V2 constant-product public backfill/deploy gate.
- [x] MuesliSwap order-book modeling progress is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#latest-missing-item-todo-refresh-2026-06-28-follow-up):
  the legacy V1/V1.1 order-book row mapping is documented for future `dex_orderbook_fill` decoder work,
  while golden vectors, decoder implementation, and public coverage remain open.
- [x] MuesliSwap live fixture seed progress is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#latest-open-missing-item-todo-ledger-2026-06-28-re-audit):
  V1/V1.1 open order seeds, AMM pool/batch-order datum seeds, and two AMM old/new reserve-delta
  vectors are now pinned and tested; real AMM `Withdraw` and `Deposit` non-swap vectors are also
  pinned and tested. Matched/cancel order-book transactions, remaining AMM `OneSideDeposit` vectors,
  oracle comparison, and public coverage remain open.
- [x] MuesliSwap AMM local decoder progress is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#latest-open-missing-item-todo-ledger-2026-06-28-re-audit):
  the first pool-state decoder is implemented and tested against the pinned pool datum, but remains
  absent from mainnet registry/public coverage until remaining `OneSideDeposit`/oracle evidence,
  backfill/load, and public evidence exist.
- [x] Current MuesliSwap AMM local-coverage work is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#latest-open-missing-item-todo-ledger-2026-06-28-re-audit):
  the real `Deposit` non-swap vector, malformed/wrong-address negative hardening, and
  spoof/system-asset negative hardening are closed locally; local exporter/API readiness is also
  covered with an explicit local registry while default mainnet registry output stays silent. The
  remaining real `OneSideDeposit` vector is explicitly tracked as an open public-coverage gate.
- [x] Latest open missing-item re-audit is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#latest-open-missing-item-todo-ledger-2026-06-28-re-audit):
  WingRiders variant/reload evidence, MuesliSwap/GeniusYield order-book coverage, MuesliSwap AMM
  coverage, Splash/Spectrum, VyFinance, DEX label quality, recurring CIP-26 health, deterministic
  mempool proof, public deployment/status evidence, and linear-only integration remain explicit
  unchecked todos there.
- [x] Latest follow-up missing-item tracking is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#latest-open-missing-item-todo-ledger-2026-06-28-re-audit):
  the CIP-26 registry metadata-load question and public DEX endpoint/deploy-evidence question are
  explicit unchecked gates, alongside DEX breadth, pair-label quality, top-CNT display quality,
  deterministic mempool proof, deployment status, and linear-only integration.
- [x] Current "track all missing items" request was re-audited against the analytics ledger:
  public route discovery, current protocol coverage, missing next-protocol backfills, pair-label
  quality, top-CNT/CIP-26 health, deterministic mempool proof, deployment evidence, and linear-only
  integration are all represented as checked facts or unchecked evidence gates in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#latest-open-missing-item-todo-ledger-2026-06-28-re-audit).
- [x] Latest "track all of these missing items" request is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  the open-only audit now lists the remaining Worker/status signal, WingRiders, MuesliSwap AMM,
  MuesliSwap/GeniusYield order-book, Splash/Spectrum, VyFinance, DEX-label, CNT/CIP-26, deterministic
  mempool, live pending/filled order, deploy-evidence, and linear-history gates.
- [x] Current "track all of these missing items" follow-up was re-audited against
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  public DEX URL/status evidence, future protocol coverage, raw-pair label quality, top-CNT/CIP-26
  registry health, deterministic mempool body capture, live pending/filled order proof, deploy
  evidence, and linear-only integration are represented as checked current-state facts or unchecked
  evidence gates.
- [x] Latest "make sure we track all of these missing items in the todo list" request is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  the analytics open-only ledger remains the source of truth for unchecked WingRiders,
  MuesliSwap AMM, MuesliSwap/GeniusYield order-book, Splash/Spectrum, VyFinance, DEX-label,
  CNT/CIP-26, deterministic mempool, live pending/filled-order, deploy-evidence, and linear-history
  gates.
- [x] Current WingRiders local export-boundary hardening is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  synthetic treasury-extraction and reward-accrual movements now write pool rows but no
  swap/order-book export rows, and the exact mainnet registry set is guarded. This does not close
  WingRiders public coverage or production backfill evidence.
- [x] Current Worker coverage/status metadata is aligned with backend WingRiders V2 registration in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-sync-2026-06-29):
  `/v1/dex/coverage` and `/v1/status` include `WINGRIDERS_V2`, but the per-DEX production
  backfill/load, label audit, route evidence, and dashboard evidence gate remains open.
- [x] Current Splash/Spectrum local export-silence hardening is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  Spectrum legacy, Splash current CFMM, and Splash weighted fixtures now prove the default mainnet
  registry emits no pool, swap, or order-book fill export artifacts. This does not close
  Splash/Spectrum public coverage or production backfill evidence.
- [x] Current Splash/Spectrum shared golden-vector hardening is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-sync-2026-06-29):
  source-mapped `cfmm:v1`, `cfmm:v5`, `cfmm:v6`, and `weighted:v2` pool fixtures now run through the
  shared local DEX golden-vector harness while default mainnet registry coverage stays silent.
- [x] Current deploy-evidence screenshot hardening is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  screenshot artifacts must now be structurally complete PNGs with positive dimensions before future
  evidence records bytes/SHA-256/width/height. This does not claim a new Worker/static deploy.
- [x] Post-GeniusYield V2 fixture follow-up tracking is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  closed local fixture seeds are explicitly separated from the still-open public coverage, label,
  CNT/CIP-26, mempool, deploy-evidence, and linear-history todo gates.
- [x] Current GeniusYield partial-fill-shaped hardening is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-sync-2026-06-29):
  synthetic reduced offer/payout contexts stay fail-closed locally until real partial-fill vectors are
  captured; public GeniusYield order-book coverage remains gated on real vectors and production
  evidence.
- [x] Local deploy-status support is now implemented: `/v1/status` returns public Worker metadata, the
  Worker tests and local smoke cover it, and the DEX/CNT operational evidence script archives the route
  payload.
- [x] MuesliSwap order-book local recognizer work is complete in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  this is local pending-order visibility only, remains absent from public mainnet DEX coverage, and
  emits no order-book fill rows without future matched/fill fixtures and a transaction-context decoder.
- [x] MuesliSwap AMM synthetic `OneSideDeposit` local hardening is complete in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  one-sided reserve movement now writes pool rows only and emits no swap/order-book rows. This is not
  real-vector, production backfill, or public coverage evidence.
- [x] WingRiders guarded backfill/load helper work is complete in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  this is an operator safety path for future production load, not public coverage evidence by itself.
- [x] WingRiders native-offer request hardening is complete in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  native-token pending swap intents now fail closed without the required ADA oil plus batcher fee and
  with extra positive native offer assets, while public WingRiders coverage remains evidence-gated.
- [x] Spectrum legacy CFMM local row/API readiness is complete in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  an explicit local registry can emit the pinned `cfmm:v1` pool through the row/API read models, while
  mainnet registry/public coverage stay silent and current Splash v5/v6/weighted families are excluded.
- [x] MuesliSwap AMM batch-order local step recognizer is complete in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  this is local batch-order classification only and must not be treated as public AMM coverage.
- [x] Current public deploy/status route evidence is archived for the status-route Worker deploy:
  [2026-06-28-sentry-api-status-deploy.md](../reports/2026-06-28-sentry-api-status-deploy.md)
  records Worker version `7f09c79a-8bb1-4b69-9256-d2ce031638a4`, live `/v1/status`,
  `/v1/dex/coverage`, CIP-26/top-CNT/DEX label/order-detail evidence, and local stream smoke.
- [x] Latest "track all of these missing items" follow-up is mirrored in the analytics open-only
  ledger after the status-route deploy evidence, with current facts separated from recurring missing
  gates.
- [x] Public status metadata enrichment is complete for the current deploy: `/v1/status` reports
  `version_source=env`, `worker_version=0.1.0+4b07179a0ad2`,
  `git_sha=4b07179a0ad26fa983ade6ef2782974b9ef691ae`, and build/deploy fields; evidence is archived
  in [2026-06-28-sentry-api-status-metadata-deploy.md](../reports/2026-06-28-sentry-api-status-metadata-deploy.md).
- [x] Protocol-specific DEX evidence tracking is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  future protocol claims must run `scripts/dex-cnt-operational-evidence.sh --require-dex=<DEX>`,
  proving ClickHouse rows, `/v1/dex/coverage`, and public label-audit samples for that DEX before the
  UI can treat it as deployed.
- [x] Deterministic per-protocol DEX route filtering is complete in the analytics todo path:
  `/v1/dex/pools`, `/v1/dex/pairs`, `/v1/dex/volume`, and `/v1/dex/trades` accept optional
  `dex=<DEX>` filters, and required-DEX evidence now uses filtered samples so future low-volume
  protocols can produce public evidence without relying on top-N route ordering.
- [x] Standalone public required-DEX evidence is mirrored in the analytics todo path:
  `scripts/cip26-public-evidence.sh --require-dex=<DEX>` now checks public coverage plus filtered
  pools/pairs rows with matching `dex` fields and clean labels, and can scope order-detail proof to
  the requested DEX when `--require-dex-order-detail` is set. This remains a future-coverage guard,
  not a claim that any additional protocol is deployed.
- [x] Latest follow-up after the CIP-26 registry-metadata-load question is mirrored in
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#current-open-only-missing-item-todo-audit-2026-06-28-live):
  the current mainnet CIP-26 load remains recorded as present evidence, while future DEX protocol
  coverage, per-protocol label quality, recurring CNT/CIP-26 reload health, deterministic mempool
  bodies, live pending/filled order proof, deploy/status evidence, and linear-only integration remain
  unchecked evidence gates.
- [x] Current public DEX volume label quality regression is closed in the analytics todo ledger:
  `/v1/dex/volume` now renders the previously raw `50414c4d0a` pair side as `PALM`, the
  Worker/static bundle is deployed, `scripts/dex-pair-label-audit.sh` passes publicly, and evidence is
  archived in [2026-06-28-dex-palm-label-deploy.md](../reports/2026-06-28-dex-palm-label-deploy.md).
- [x] The local Worker/dashboard side of that DEX volume label fix is mirrored in the analytics todo
  ledger: `50414c4d0a` now decodes as `PALM`, embedded controls still fail closed to fallback labels,
  and local Worker, panel-format, and audit-script regressions pass. Public production routes now
  show the fixed label.
- [x] The recurring public CIP-26/DEX evidence path now includes `/v1/dex/volume` and rejects generic
  raw pair-label sides like `50414c4d0a`, full raw asset ids, raw fingerprints, and naked
  CIP-67/pool-NFT prefixes before future Worker/static deploys or reloads are accepted.
- [ ] Current mainnet-index-dependent Muesli/GeniusYield evidence work remains open in the analytics
  todo ledger: this checkout has no usable mainnet off-heap/LSM index, so Muesli AMM
  `OneSideDeposit`, Muesli order-book fill/cancel, and GeniusYield order execution evidence stay
  blocked until a real indexed-chain source or new audit tooling is supplied.
- [x] Public `/v1/dex/orderbook/fills` route availability is fixed in the analytics todo ledger:
  while the future `dex_orderbook_fill` ClickHouse table is absent, the deployed Worker now returns
  HTTP `200` with `[]` instead of a missing-table `502`. This does not close MuesliSwap/GeniusYield
  order-book coverage, which still needs real fixtures, decoders, export/load, public data, and UI
  evidence.
- [x] Recurring public deploy/status evidence now checks that the order-book fill route remains
  available: `scripts/dex-cnt-operational-evidence.sh` archives `public-dex-orderbook-fills.json`
  and rejects non-array responses, so the placeholder route cannot silently regress to a `502` again.
- [x] Recurring DEX label audits now include `/v1/dex/orderbook/fills`: future MuesliSwap/GeniusYield
  fill rows must have decoded or explicitly shortened `asset_in_label`, `asset_out_label`, and
  `pair_label` values before public order-book coverage is accepted.
- [x] Order-book fill evidence now supports protocol-specific route filtering:
  `/v1/dex/orderbook/fills?dex=<DEX>` uses the same validated DEX filter as the AMM routes, and the
  recurring label audit samples it for `--require-dex=<DEX>` so future order-book protocols cannot
  depend on top-N route ordering.
- [x] Pure order-book DEX production evidence is now explicitly gateable in the analytics ledger:
  `--require-orderbook-dex=<DEX>` requires ClickHouse `dex_orderbook_fill`, public coverage,
  filtered `/v1/dex/orderbook/fills`, archived artifacts, and label evidence. MuesliSwap/GeniusYield
  order-book coverage remains open until real mainnet fills and route/UI evidence exist.
- [x] Recurring public deploy/status evidence now also archives `/v1/dex/volume`,
  representative `/v1/dex/trades`, and the deployed observatory HTML. The evidence gate records
  sample counts, the sampled trade pair, HTML byte count/SHA-256, and fails if the dashboard no
  longer exposes the mempool, DEX pools, DEX trades, or CNT panels and their expected route fetches.
- [x] Recurring deploy/status metadata hardening is mirrored in the analytics ledger:
  Worker deploys can no longer fall back to `unknown` git metadata, and future operational evidence
  rejects malformed public `/v1/status` `git_sha`, `deployed_at`, and `build_id` values.
- [ ] Future public deploy/status UI evidence remains recurring until every Worker/static deploy and
  DEX/CNT reload archives route counts, `/v1/dex/coverage`, representative decoded labels, top-CNT
  registry rows, the public Worker/version/status response, and dashboard screenshots/evidence.
- [x] Current 2026-06-30 parallel-worker assignment sync is mirrored in the analytics ledger:
  [Parallel worker assignments - 2026-06-30](../reports/2026-06-30-parallel-worker-assignments.md)
  keeps the Worker/static deploy evidence lane parked until a real deploy/reload target exists, while
  the recurring UI/status acceptance gate above remains unchecked.
- [x] Current no-secret public DEX/CNT drift evidence is mirrored in the analytics ledger:
  [Public DEX/CNT route recheck](../reports/2026-06-30-public-dex-cnt-recheck.md) now includes
  `public-dex-cnt-recheck-20260629T174704Z/`, with status/coverage, DEX/CNT label, and CIP-26
  evidence still passing for the existing public row set. Future deploy/status UI evidence remains
  recurring and unchecked.
- [x] Current no-secret source-authority refresh is mirrored in the analytics ledger:
  [DEX source-authority refresh - 2026-06-30](../reports/2026-06-30-source-authority-refresh.md)
  keeps Splash/Spectrum and VyFinance blocked from public UI/status claims until primary
  deployed-source/hash authority and production route evidence exist.
- [x] Latest script-generated source-authority refresh is mirrored in the analytics ledger:
  `scripts/source-authority-recheck.sh --run-id=20260629T210000Z` archived
  `source-authority-recheck-20260629T210000Z/` with unchanged Splash/Spectrum source/settings facts
  and unchanged VyFinance source-authority blockers. Splash/Spectrum and VyFinance remain blocked
  from public UI/status claims until primary deployed-source/hash authority and production route
  evidence exist.
- [x] Current synthetic pending-order local evidence is mirrored in the analytics ledger:
  [Pending-order local evidence bundle - 2026-06-30](../reports/2026-06-30-pending-order-local-evidence.md)
  archives local pending/filled stream-frame and browser replay evidence, while deterministic mainnet
  mempool and live pending/filled UI proof remain unchecked.
- [x] Latest no-secret public mempool route evidence is mirrored in the analytics ledger:
  [Public mempool route recheck](../reports/2026-06-30-public-mempool-recheck.md) archives
  `public-mempool-recheck-20260629T211525Z/`; the public mainnet route is reachable and
  schema-validated but currently returns zero rows. Deterministic mainnet body capture and live
  pending/filled browser proof remain unchecked until controlled-feed rows and stream/UI evidence
  exist.
- [x] Latest post-mempool parallel backlog batch is mirrored in the analytics ledger:
  [Post-mempool parallel backlog batch](../reports/2026-06-30-post-mempool-parallel-batch.md)
  records operator/deploy, full-index, deterministic mempool/live pending, and source-authority lane
  assignments after `6da423a86`. No UI/status acceptance gate is closed until production route,
  stream, browser, source-authority, or deploy evidence exists.
- [x] Latest local observatory formatting fixes and public drift evidence are mirrored in the
  analytics ledger:
  [Local actionability fixes and public drift](../reports/2026-06-30-local-actionability-and-public-drift.md)
  records the DEX reserve-side formatter and CNT label-priority browser fixes, plus fresh public
  DEX/CNT and mempool evidence. Public DEX breadth, deterministic mempool, live pending/filled
  browser proof, and future deploy/status evidence remain unchecked.
- [x] Next parallel worker batch is mirrored in the analytics ledger:
  [Next parallel DEX/CNT worker batch](../reports/2026-06-30-next-parallel-dex-cnt-batch.md)
  splits the remaining work into operator/deploy, deterministic mempool/live browser proof,
  full-index audit, source-authority, and linear-landing lanes. UI acceptance remains evidence-gated
  until public route, stream, browser, label-audit, screenshot, source-authority, or deploy evidence
  exists for the relevant open item.
- [x] Latest no-secret public drift and source-authority refresh is mirrored in the analytics ledger:
  [Public drift and source refresh](../reports/2026-06-30-public-drift-source-refresh.md) records
  fresh public DEX/CNT, mempool, and source-authority artifacts at `20260629T230557Z`. The UI still
  has no new production DEX breadth, deterministic mempool rows, live pending/filled browser proof,
  or source-authority evidence to accept.
- [x] Local gate preflight helper is mirrored in the analytics ledger:
  [CNT/DEX gate preflight helper](../reports/2026-06-30-gate-preflight-helper.md) adds the repeatable
  `scripts/cnt-dex-gate-preflight.sh` command and records current missing local inputs. Current source
  has no `--max-age-seconds` public-mempool flag; use `--require-rows` / `--require-body` plus
  collector/ClickHouse/UI evidence for freshness.
- [x] Minswap V2 production pending-intent preflight is mirrored in the analytics ledger:
  [CNT/DEX gate preflight helper](../reports/2026-06-30-gate-preflight-helper.md) now maps to the
  current unified `minswap-v2` lane so pool-pair URL, runtime evidence, ClickHouse, public evidence,
  and pending-order blockers are visible before future live pending/filled browser evidence can close.
  Runtime/live evidence remains unchecked.
- [x] Post-hardening parallel backlog reconciliation is mirrored in the analytics ledger:
  [Post-hardening parallel backlog reconciliation](../reports/2026-06-30-post-hardening-parallel-backlog.md)
  records the current operator/deploy, full-index, deterministic mempool/live pending, and todo-ledger
  audit results after Minswap V2 pool-context hardening. The UI still needs real public route, stream,
  browser, screenshot, deploy/status, and source-authority evidence before any open production gate
  can close.
- [x] Latest no-secret public evidence refresh is mirrored in the analytics ledger:
  [Public evidence refresh - 2026-06-30](../reports/2026-06-30-public-evidence-refresh.md) records
  fresh public DEX/CNT, mempool, and source-authority artifacts at `20260630T004942Z`. The UI still
  has no new public DEX breadth, no deterministic mempool rows, no live pending/filled browser proof,
  and no source-authority closure to accept.
- [x] Current local preflight refresh is mirrored in the analytics ledger:
  [Local CNT/DEX preflight refresh - 2026-06-30](../reports/2026-06-30-local-preflight-refresh.md)
  records the local start-readiness probe after the rebase. In that baseline artifact every remaining
  production/evidence lane reported `ready=false`; the later historical package preflight supersedes
  only the old package-readiness probe, while current source has one `minswap-v2` lane, so no UI
  production gate is accepted from this local check.
- [x] Post-pending next-batch planning is mirrored in the analytics ledger:
  [Post-pending DEX worker batch - 2026-06-30](../reports/2026-06-30-post-pending-worker-batch.md)
  records the successor worker split from `965790ebb`. This UI plan only mirrors the request; live
  mainnet pending/filled browser proof and future deploy/status UI evidence remain unchecked until
  real public stream/browser evidence is archived.
- [x] Local Minswap V2 NixOS deploy-option regression is mirrored in the analytics ledger:
  `scripts/test/bean-sentry-module-test.sh` now proves the ingest pool-pair cache URL and freshness
  options render into the service JVM properties, while production pending-intent UI proof remains
  gated on a real deploy, mainnet cache freshness, live pending/filled events, and browser evidence.
- [x] Fresh 2026-06-30 parallel-validator refresh is mirrored in the analytics ledger: local
  actionability, operator/deploy command snippets, full-index command flags, and source-authority/UI
  mirrors were rechecked after `9ea0595fd`; only handoff-doc corrections were needed. Public DEX
  breadth, recurring CNT/CIP-26 reload, deterministic mempool, live pending/filled browser proof,
  future deploy/status evidence, source-authority, and linear landing remain unchecked.
- [x] Fresh no-secret public DEX/CNT drift evidence is mirrored in the analytics ledger:
  [Public DEX/CNT route recheck](../reports/2026-06-30-public-dex-cnt-recheck.md) now includes
  `public-dex-cnt-recheck-20260629T191421Z/`; at that checkpoint, public row DEXes were
  `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`, CIP-26/CNT evidence and label audits still passed, and
  `WINGRIDERS_V2` was not public. Future protocol coverage, production reload/deploy
  evidence, deterministic mempool, live pending/filled browser proof, and linear landing remain
  unchecked.
- [x] Local 2026-06-30 Worker/static test gate is mirrored in the analytics ledger:
  `nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-test` passed with
  259 tests: 235 pass, 24 skipped, 0 fail, 0 todo. Future Worker/static deploy evidence,
  production reload evidence, deterministic mempool, live pending/filled browser proof,
  source-authority, and landing gates remain unchecked.
- [x] Latest parallel worker batch while Muesli waits is mirrored in the analytics ledger:
  local-actionability, operator/deploy, full-index, source-authority, and todo-ledger validators
  rechecked the remaining work after `6ebab7fd7`; the Worker/static UI/deploy lane remains parked
  until a concrete deploy or reload target exists with route samples, label audits, Worker metadata,
  and HTML or screenshot evidence.
- [x] Fresh no-secret public DEX/CNT drift evidence after that worker refresh is mirrored in the
  analytics ledger:
  [Public DEX/CNT route recheck](../reports/2026-06-30-public-dex-cnt-recheck.md) now includes
  `public-dex-cnt-recheck-20260629T200735Z/`; at that checkpoint, public row DEXes were
  `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`, CIP-26/CNT evidence and label audits still passed, and
  `WINGRIDERS_V2` was not public. Future protocol coverage, production reload/deploy
  evidence, deterministic mempool, live pending/filled browser proof, source-authority, and landing
  gates remain unchecked.
- [x] Latest "track all missing items in the todo list" follow-up is mirrored in the analytics plan:
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#latest-complete-missing-item-todo-sync-2026-06-29)
  is now the short source of truth for unchecked public DEX breadth, WingRiders, MuesliSwap AMM,
  MuesliSwap/GeniusYield order-book, Splash/Spectrum, VyFinance, local-only hardening separation,
  per-protocol label audits, recurring CNT/CIP-26 health, deterministic mempool capture, live
  pending/filled-order proof, deploy/status evidence, and linear-only integration.
- [x] Latest "track all of these missing items in the todo list" follow-up is explicitly mirrored in
  that same analytics sync section; this UI plan points there rather than duplicating the unchecked
  production and evidence gates.
- [x] Latest "make sure we track all of these missing items in the todo list" follow-up after the
  local GeniusYield fill-decoder slice is mirrored in the analytics plan: local-only decoder progress
  is checked there, including ADA-side and multi-order synthetic fixed-price coverage, while public
  MuesliSwap/GeniusYield order-book coverage, DEX breadth, DEX labels, CNT/CIP-26 reload health,
  mempool proof, deploy/status evidence, and linear-only integration stay unchecked until production
  evidence exists.
- [x] Latest 2026-06-29 missing-item tracking sync is mirrored in the analytics ledger: the new
  explicit unchecked todos cover future DEX pair-label quality, recurring CNT/CIP-26 registry health,
  deterministic pending-order evidence, future deploy/status UI evidence, and GeniusYield order-book
  execution decoding. This UI plan keeps the analytics ledger as the source of truth for those open
  production and local-hardening gates.
- [x] Splash/Spectrum local hardening progress is mirrored in the analytics plan: weighted-v2
  negative-accounting, same-asset fail-closed, and broad pool-id boundary tests are complete locally,
  while public Splash/Spectrum coverage and UI/status acceptance remain gated on production evidence.
- [x] Public deploy/status evidence can now archive rendered dashboard screenshots:
  `scripts/dex-cnt-operational-evidence.sh` accepts `--observatory-screenshot-cmd=<path>` plus
  `--require-observatory-screenshot`, writes `public-observatory-screenshot.png`, records byte count
  and SHA-256 in `evidence.properties`, and fails closed when a required screenshot command is
  missing or writes an empty artifact. Future deploy evidence remains recurring until operators run
  the screenshot capture for each Worker/static deploy.
- [x] Public screenshot evidence now proves PNG shape before accepting the artifact:
  `scripts/dex-cnt-operational-evidence.sh` rejects non-PNG bytes even when the file is non-empty and
  named `public-observatory-screenshot.png`.
- [x] Public screenshot evidence cannot mask DEX label failures: the operational evidence regression
  now runs `--require-dex=WINGRIDERS_V2` with a valid screenshot artifact and still fails closed when
  the required-DEX label audit reports a raw `dex_volume` label fragment. Future deploy evidence must
  pass both browser-artifact capture and label-quality gates.
- [x] Local `cnt-dex-verify.sh` operator-gate hardening is mirrored in the analytics plan:
  fake-ClickHouse regressions now cover invalid environment, trimmed CIP-26 metadata, duplicate
  swap/fill groups, and row-count mismatch, while future public reload/deploy evidence remains open.
- [x] Local DEX pool differential fail-closed hardening is mirrored in the analytics plan:
  provider-neutral pool comparisons now reject empty arrays, object payloads, missing required pool
  fields, and bean fetch failures before diffing, while external oracle/public coverage remains open.
- [x] Local DEX order-detail payout/min-output evidence hardening is mirrored in the analytics plan:
  the public evidence script now rejects contradictory `order_payout < order_min_output` rows before a
  future DEX reload/deploy can satisfy populated order-detail evidence.
- [x] Splash current CFMM local hardening is mirrored in the analytics plan: same-asset `cfmm:v5` and
  `cfmm:v6` datum mutations now fail closed locally, while public Splash/Spectrum coverage and
  UI/status acceptance remain gated on production evidence.
- [x] Splash/Spectrum cross-family registry silence is mirrored in the analytics plan: local
  current-CFMM and weighted-v2 registries now reject the other Splash/Spectrum fixture families at the
  enrichment boundary, without adding public coverage.
- [x] Splash/Spectrum non-positive reserve hardening is mirrored in the analytics plan: current CFMM
  and weighted-v2 local tests now reject zero/negative reserves and system-asset quantities before
  pool rows can be emitted.
- [x] Splash current CFMM `cfmm:v6` local API/export parity is mirrored in the analytics plan:
  v5 and v6 local rows now reach the same enrichment, API, and export boundaries without adding
  public Splash/Spectrum coverage.
- [x] Synthetic MuesliSwap/GeniusYield order-book value-accounting hardening is mirrored in the
  analytics plan: zero/negative native-asset clutter on consumed order values and creator payouts now
  fails closed locally, while public order-book coverage remains evidence-gated.
- [x] Synthetic MuesliSwap native-offer contained-ADA hardening is mirrored in the analytics plan:
  exact 1.9 ADA order containment is accepted locally but excluded from fill volume, while public
  MuesliSwap order-book coverage remains gated on real vectors and production evidence.
- [x] Local GeniusYield order-book row-key hardening is mirrored in the analytics plan:
  `fill_index` now follows emitted decoder-output order even when non-GeniusYield inputs are
  interleaved, while public GeniusYield coverage remains gated on real vectors and production
  evidence.
- [x] Local MuesliSwap order-book row-key hardening is mirrored in the analytics plan:
  `fill_index` now follows emitted decoder-output order even when missing and wrong-credential
  inputs are interleaved, while public MuesliSwap coverage remains gated on real vectors and
  production evidence.
- [x] Local order-book hash-only datum integrity hardening is mirrored in the analytics plan:
  MuesliSwap and GeniusYield fill decoders now fail closed when context-index resolved datum bytes do
  not hash back to the spent output's datum hash, while public order-book coverage remains gated on
  real vectors and production evidence.
- [x] Local GeniusYield order-NFT boundary hardening is mirrored in the analytics plan: synthetic V2
  fills now require an exact singleton under the pinned order-mint policy, while public GeniusYield
  coverage remains gated on real vectors and production evidence.
- [x] Local GeniusYield config/reference context hardening is mirrored in the analytics plan:
  synthetic V2 fills now reject normal-input config/reference misuse, malformed config datums, and
  wrong reference credentials, while public GeniusYield coverage remains gated on real vectors and
  production evidence.
- [x] Local GeniusYield config-reference NFT hardening is mirrored in the analytics plan: synthetic
  V1/V1.1 config refs now require the exact version-specific singleton ref NFT before accepting the
  config datum, while public GeniusYield coverage remains gated on real vectors and production
  evidence.
- [x] Local MuesliSwap/GeniusYield order-book audit locator hardening is mirrored in the analytics
  plan: future mainnet audit JSON artifacts now include bounded candidate refs, spend refs,
  config/reference surfaces, datum shape, and redeemer/outcome examples, while public order-book
  coverage remains gated on real vectors, export/load, route, and UI evidence.
- [x] Synthetic pending-order evidence body-fetch correlation is mirrored in the analytics plan:
  local evidence now proves each announced tx body has the matching successful coordinator body fetch,
  while deterministic mainnet mempool and live pending/filled-order proof remain unchecked.
- [x] Synthetic pending-order timestamp provenance is mirrored in the analytics plan:
  local evidence now requires parseable UTC `observed_at` values for announced tx bodies and `fetched_at`
  values for coordinator body fetches, while deterministic mainnet mempool and live browser proof remain
  unchecked.
- [x] Synthetic pending-order overlay freshness is mirrored in the analytics plan:
  pending/filled `pending_order` payloads now carry capture-time UTC `last_seen`, the browser overlay
  renders that timestamp instead of only browser receipt time, and local evidence rejects missing or
  drifted overlay timestamps. Deterministic mainnet mempool and live browser proof remain unchecked.
- [x] Synthetic pending-order UI replay acceptance is mirrored in the analytics plan:
  the observatory mempool table now renders stream overlays through tested pure helpers, including
  active-network filtering, pending-to-filled replacement, decoded intent text, row ordering, and
  ordinary mempool body-status rows. Deterministic mainnet mempool and live browser proof remain
  unchecked.
- [x] Local generated pending-order evidence replay is mirrored in the analytics plan:
  generated `scripts/pending-order-local-evidence.sh` bundles are now replayed through the public
  mempool panel renderer, with positive filled-over-pending/body-captured assertions and
  missing/drifted stream-frame negatives. Deterministic mainnet mempool and live browser proof remain
  unchecked.
- [x] The pending-order UI replay Worker/static bundle is deployed and archived: Worker
  `0.1.0+1dc03aa60ec8` serves the latest `/index.html` and `/panel-format.js`, `/v1/status` and
  `/v1/dex/coverage` agree on `implemented_dexes` and `public_row_dexes`, public CIP-26/DEX/CNT label
  evidence passes, and the report is
  [2026-06-29-sentry-api-ui-replay-deploy.md](../reports/2026-06-29-sentry-api-ui-replay-deploy.md).
  WingRiders public row coverage remains unchecked until the production backfill/load gate runs.
- [x] Synthetic pending-order summary correlation is mirrored in the analytics plan:
  local evidence now requires `summary.properties` network and tx ids to agree with body-capture and
  pending-order POST artifacts, while deterministic mainnet mempool and live browser proof remain
  unchecked.
- [x] Synthetic pending-order stream-frame payload correlation is mirrored in the analytics plan:
  local evidence now proves pending/filled `pending_order` stream frames carry the same canonical JSON
  payloads as `pending-order-posts.jsonl`, while deterministic mainnet mempool and live browser proof
  remain unchecked.
- [x] Pending-order Worker network-boundary hardening is mirrored in the analytics plan:
  pending-order POST bodies are now checked against the query network before the Worker chooses a
  per-network Durable Object, while the live mainnet pending/filled-order proof remains unchecked.
- [x] Synthetic pending-order network-correlation hardening is mirrored in the analytics plan:
  local pending/filled evidence now rejects cross-network post/frame/body mixtures, while
  deterministic mainnet mempool and live browser proof remain unchecked.
- [x] Synthetic pending-order positive-value hardening is mirrored in the analytics plan:
  the Worker stream route and local evidence wrapper now reject zero `coin` values and zero decoded
  intent amounts, while deterministic mainnet mempool and live browser proof remain unchecked.
- [x] Local Minswap V2 pending-order evidence hardening is mirrored in the analytics plan:
  the portable pending-order evidence bundle now includes a separate cached pool-pair resolver proof
  for one decoded `MINSWAP_V2` pending intent, while live mainnet pending/filled proof remains an
  unchecked production gate.
- [x] CNT-only CIP-26 reload side-effect hardening is mirrored in the analytics plan: metadata-only
  refreshes now fail closed if the operator wrapper sees unexpected `dex_orderbook_fill.jsonl(.tmp)`
  artifacts, preserving the recurring DEX/order-book evidence gates.
- [x] Public CIP-26 token-detail route hardening is mirrored in the analytics plan:
  `scripts/cip26-public-evidence.sh` now verifies the HOSKY `/v1/cnt/token` detail row as well as
  `/v1/cnt/tokens`, while recurring CNT/CIP-26 production health remains unchecked.
- [x] CNT/CIP-26 count-field evidence hardening is mirrored in the analytics plan:
  `scripts/cnt-label-audit.sh` now rejects sampled token rows that omit `holder_count` or
  `first_mint_slot`, while future CNT reload health remains an unchecked recurring production gate.
- [x] CIP-26 load-health tracking now includes local mirror record validation in the analytics plan:
  malformed registry JSON, missing mapping subjects, invalid source commits, stale mapping counts, and
  mismatched mirror directories fail before a CNT reload can publish a new export artifact.
- [x] Current "make sure we track all of these missing items in the todo list" follow-up is mirrored in
  the analytics plan's latest complete missing-item todo sync: the unchecked gates there remain the
  source of truth for public DEX breadth, WingRiders, MuesliSwap AMM, MuesliSwap/GeniusYield
  order-book, Splash/Spectrum, VyFinance, labels, CNT/CIP-26 health, mempool proof, live
  pending/filled-order proof, deploy/status evidence, and linear-only integration.
- [x] Current post-Splash-boundary "track all missing items" follow-up is mirrored in the analytics
  plan's latest complete missing-item todo sync: no remaining public coverage, metadata, mempool,
  deploy/status, or linear-history gate is intended to live only in chat.
- [x] Latest open-item audit after order-book DEX filtering is mirrored in the analytics todo sync:
  WingRiders source-shaped no-trade hardening, protocol backfill final-target reconciliation,
  synthetic pending/filled raw-object and stream correlation, and local label/CIP-26 drift fixtures
  were made explicit there; the raw-object/stream correlation, final-target reconciliation,
  CNT/CIP-26 detail-drift, local DEX raw-label fixture, required-DEX raw-label wrapper propagation,
  and WingRiders synthetic treasury/reward no-trade slices are now checked locally while real
  mainnet/browser proof and production coverage gates remain open.
- [x] Cross-network public label-audit hardening is mirrored in the analytics plan:
  CNT and DEX label audits now reject sampled rows whose `network` field differs from the requested
  network, while recurring production label/CIP-26 evidence remains unchecked for future reloads.
- [x] WingRiders local export non-swap hardening is mirrored in the analytics plan: real add/withdraw
  liquidity fixtures now prove pool-state export without false `dex_swap` or `dex_orderbook_fill`
  files, while public WingRiders coverage remains gated on production evidence.
- [x] Current "make sure we track all of these missing items in the todo list" follow-up is mirrored
  in the analytics plan after the Sundae fixture audit and screenshot-label evidence guard: the UI
  plan points at the analytics open todo ledger for remaining DEX breadth, label/CIP-26, mempool,
  deploy/status, and linear-history gates instead of keeping any missing item only in chat.
- [x] Latest 2026-06-29 "make sure we track all of these missing items in the todo list" follow-up is
  mirrored in the analytics plan's current source-of-truth checklist: remaining DEX breadth,
  WingRiders production rows, MuesliSwap AMM, MuesliSwap/GeniusYield order-book proof,
  Splash/Spectrum, VyFinance, label/CIP-26 health, deterministic mempool bodies, live pending/filled
  proof, deploy/status/browser evidence, and linear-only integration remain unchecked there until
  public evidence exists.
- [x] VyFinance official-source recheck is mirrored in the analytics plan: the fresh docs/GitHub/app/API
  pass is recorded under
  [2026-06-29-vyfinance-official-source-recheck.md](../reports/2026-06-29-vyfinance-official-source-recheck.md),
  and VyFinance remains excluded from public coverage until primary deployed-source/hash authority and
  golden vectors exist.
- [x] Earlier source-authority recheck is mirrored in the analytics plan:
  [DEX source-authority recheck - 2026-06-29](../reports/2026-06-29-source-authority-recheck.md)
  archives then-current Splash/Spectrum and VyFinance source snapshots, refreshes stale local
  Splash/Spectrum locator refs, and keeps the public UI/status gates blocked until real
  source-authority and production route evidence exist.
- [x] VyFinance provisional local fixture seed is mirrored in the analytics plan:
  [2026-06-29-vyfinance-provisional-fixture-seed.md](../reports/2026-06-29-vyfinance-provisional-fixture-seed.md)
  records the ADA/VYFI API/Koios evidence and `VyFinanceFixtureSeedTest` coverage; public UI/status
  acceptance remains blocked on primary deployed-source/hash authority, broader vectors, decoder
  registration, backfill/load, `/v1/dex/coverage`, label evidence, and dashboard evidence.
- [x] Latest Worker-route audit follow-up is mirrored in the analytics todo list: pending-order
  malformed-body tests and `/v1/mempool` bad-network no-ClickHouse coverage are now checked locally,
  while live mainnet mempool and pending/filled proof remain unchecked there.
- [x] Synthetic order-book fill transaction-correlation hardening is mirrored in the analytics plan:
  MuesliSwap and GeniusYield local fill tests now reject foreign spend metadata, while public
  order-book UI/status acceptance remains gated on real mainnet fill/cancel vectors, route evidence,
  label checks, `/v1/status`, and browser evidence.
- [x] Public status/coverage protocol-set drift hardening is mirrored in the analytics plan:
  the operational evidence bundle now fails closed when `/v1/status.implemented_dexes` disagrees with
  `/v1/dex/coverage.implemented_dexes`, while future Worker/static deploy evidence remains recurring.
- [x] Worker coverage public-row semantics are mirrored in the analytics plan:
  `/v1/dex/coverage` and `/v1/status` now distinguish `public_row_dexes` from `implemented_dexes`;
  the observatory copy names only current public rows, and public/operational evidence gates reject a
  required future protocol unless it appears in `public_row_dexes`. This now closes WingRiders V2
  constant-product coverage via the accepted operator bundle, but not order-book public coverage or
  unclaimed WingRiders variants.
- [x] Order-book exporter filter hardening is mirrored in the analytics plan: future public evidence
  can require protocol-specific `GENIUSYIELD` or `MUESLISWAP_ORDERBOOK` fill exports without leaking
  pool/swap rows or relying only on an unmatched-filter negative. Public UI/status acceptance remains
  gated on real mainnet fill/cancel data and browser evidence.
- [x] Required-DEX label-evidence hardening is mirrored in the analytics plan:
  `scripts/dex-pair-label-audit.sh --require-dex=<DEX>` now fails when the requested protocol appears
  only in unfiltered global rows while all filtered protocol routes are empty, preserving future
  UI/status acceptance gates for per-protocol rollout evidence.
- [x] Splash current CFMM local API-readiness hardening is mirrored in the analytics plan:
  `DexApiTest` now covers pinned `cfmm:v5` and `cfmm:v6` pools through local pools/single-pool/pairs
  responses with default-mainnet silence. Public Splash/Spectrum UI/status acceptance still requires
  registration, backfill/load, `/v1/dex/coverage`, label checks, `/v1/status`, and browser evidence.
- [x] Minswap V2 package preflight and the latest parallel backlog audit are mirrored in the
  analytics plan:
  [Minswap V2 package preflight and backlog audit - 2026-06-30](../reports/2026-06-30-minswap-v2-package-preflight-and-backlog-audit.md)
  records the local release packaging portability fix, a green historical package-preflight artifact
  that current source supersedes with one `minswap-v2` lane, and read-only WingRiders, CNT/CIP-26,
  deterministic mempool/live proof, and Worker/static
  deploy/linear-landing audits. This does not close any public UI/status acceptance gate; Minswap V2
  runtime evidence, future protocol coverage, mempool proof, deploy evidence, and linear-only landing
  remain unchecked.
- [x] Latest preflight hash guard and public evidence refresh are mirrored in the analytics plan:
  [Preflight hash guard and public refresh - 2026-06-30](../reports/2026-06-30-preflight-hash-and-public-refresh.md)
  records the `SENTRY_RELEASE_HASH` recompute-and-compare guard, a hash-mismatch regression test,
  fresh public DEX/CNT label evidence, empty public mempool evidence, refreshed Splash/Spectrum and
  VyFinance source-authority artifacts, stale package-lane wording corrections, and the full-index
  clarification that originally identified missing Sundae non-swap pool-spend audit tooling. The
  follow-up analytics batch now adds that audit tooling; public UI/status acceptance remains gated on
  production runtime, deploy, route, stream, browser, source-authority, and landing evidence.
- [ ] UI/status acceptance for future protocol work remains gated on that analytics checklist: the
  observatory should not claim a new DEX protocol, order-book family, CNT reload, or mempool proof is
  live until the linked implementation, public routes, `public_row_dexes`, label checks, `/v1/status`,
  and browser evidence are archived.

Runbook source: [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md#cip-26-production-export-runbook)
now carries the Box B mirror path, `scripts/cip26-registry-refresh.sh`,
`scripts/cip26-cnt-reload.sh`, source-recording requirement, CNT label-audit artifact requirement,
public API route examples, and production `cntDexExport`/staged-swap commands. The mainnet CIP-26
reload was completed on 2026-06-26T15:55Z; keep future reloads on the scripted staged-swap path.

## Verification

- [x] `nix develop -c make sentry-api-cf-test`
- [x] Branch integration check against `origin/master` and local `master`.
- [x] Cloudflare deploy: Worker `bean-sentry-api`, version `59068fc4-3b0b-4bbf-b0ea-67f9b78ba1de`.
- [x] Cloudflare label-fix deploy: Worker `bean-sentry-api`, version `cc582655-c88a-483e-a647-658092b10c15`.
- [x] Box A mainnet DEX/CNT counts after load: `dex_pool_state FINAL=13,194`, `dex_swap=4,952,296`,
  `cnt_asset FINAL=10,313,963`.
- [x] CNT export file matched ClickHouse: `10,313,963` rows from
  `/home/angerman/cardano-bean/sentry-cnt-mainnet-fast-20260626T053338Z/cnt_asset.jsonl`.
- [x] Public endpoints returned non-empty rows:
  `https://sentry-api.kalxas.com/v1/dex/pools?network=mainnet` and
  `https://sentry-api.kalxas.com/v1/cnt/tokens?network=mainnet`.
- [x] Public label verification returned decoded names:
  `/v1/dex/pools?network=mainnet` includes `pair_label: "PAW/CHICOIN"`,
  `/v1/dex/volume?network=mainnet` includes `pair_label: "SNEK/ADA"`, and
  `/v1/cnt/tokens?network=mainnet` returns top `label: "HOSKY"`.
- [x] Worker mempool verification deploy: `7cc847c7-0890-4d1d-a57f-6a24536a624b`.
- [x] Pending-order stream rendering deploy: Worker `bean-sentry-api`, version
  `1253b46e-2bb6-4f76-a70a-13d829e31be0`. Public checks passed: `/v1/health` returned OK,
  deployed `chain-stream.js` contains `pending_order` dispatch, deployed `index.html` contains
  `renderPendingOrder`/`onPendingOrder`, and a preview WebSocket returned `init`.
- [x] `nix develop -c make sentry-api-cf-test` after adding `/v1/mempool`, fail-soft streamed panels,
  and bounded observed-mempool fallback.
- [x] Public stream evidence: `GET /v1/stream?network=preprod` emitted `event: panels`; the bundle
  carried a `mempool` array instead of leaving the panel stuck at `loading...`.
- [x] Public mempool route evidence: `GET /v1/mempool?network=preview` returned rows with `tx_id`,
  `last_seen`, `have_body`, `size_bytes`, `sensors`, and `unconfirmed_filter_applied=0`. Mainnet and
  preprod returned stable empty arrays at verification time; keep the mainnet non-empty capture todo
  open until inbound mempool traffic is proven there.
- [x] Known-mempool panel regression: `nix develop -c make sentry-api-cf-test` passed after adding
  pure `formatMempoolSize`/`formatMempoolBodyHtml` coverage for body-captured and id-only rows, plus
  fallback `/v1/mempool` row fields.
- [x] Box B CIP-26 mirror provisioned at `/srv/bean-index/cip26-registry/mappings`; source
  `cardano-foundation/cardano-token-registry` `master`
  commit `62c3a2ef67aa4561d9c5e379e1724051a1d219e9`, `7966` mapping files, refreshed
  `2026-06-26T13:37:47Z`.
- [x] DEX coverage deploy: Worker `bean-sentry-api`, version
  `0419aa9b-4b54-4aa5-b98d-649a73f4b79e`; public
  `/v1/dex/coverage?network=mainnet` reports `MINSWAP_V1`/`MINSWAP_V2` and names the required
  protocol-specific decoder/export/backfill work for other DEXs.
- [x] Public DEX label audit after CIP-67 display fix deploy: Worker `bean-sentry-api`, version
  `1d14e931-635c-40bf-ac4e-7fd281a021fe`; `PAW/CHICOIN` resolves from the original
  `7ccb5f1c63.../be18c25cdb...` row, `USDM/USDA` resolves from a valid `0014df10...` CIP-67 row,
  and the first 200 mainnet pool rows have zero `0014df10`/`000de140`/`000643b0` prefix leaks.
  The remaining raw-looking sample is a nameless native asset rendered as the explicit shortened raw
  policy fallback `f609983...69b82cf8d`.
- [x] `nix develop -c make sentry-api-cf-test` after DEX coverage route, route-level label regression
  tests, and CIP-67/CIP-68 display decoding: `150` tests passed.
- [x] CNT-only export regression: `nix develop -c gradle :bean-index:test --tests
  com.zw3rk.bean.index.CntDexExportMainTest` proves `--cnt-only` writes/finalizes
  `cnt_asset.jsonl`, leaves no DEX `.jsonl`/`.tmp` files in a fresh output directory, does not
  rewrite pre-existing DEX export files, and fails closed without `--off-heap-index`.
- [x] Top-CNT route/UI regression: `nix develop -c make sentry-api-cf-test` passed with `152` tests
  after adding HOSKY registry-label, shortened fingerprint fallback, raw `supply`, `decimals`, and
  decimal-adjusted panel display coverage.
- [x] Top-CNT label/supply deploys: Worker versions `e0803ac4-1fc4-4719-a709-987acde5eeec`
  (static `formatCntSupply`/shortened fallback) and `a2a6b2ec-b18e-4857-9329-159393422539`
  (longer cold CNT query timeout). `nix develop -c make sentry-api-cf-test` passed with `154`
  tests after the timeout regression.
- [x] Clean mainnet CIP-26 export: Box B output
  `/home/angerman/cardano-bean/sentry-cnt-mainnet-cip26-fixed-20260626T151430Z/cnt_asset.jsonl`
  has `10,313,963` rows, `7,450` rows with registry metadata, no `.tmp` files, and no
  `dex_pool_state`/`dex_swap` files. The abandoned old-dist export was moved under
  `/home/angerman/cardano-bean/abandoned/`.
- [x] ClickHouse staged replacement: Box A stage `sentry.cnt_asset_reload_20260626_151430_cip26`
  validated `rows=10,313,963`, `keys=10,313,963`, `cip26_rows=7,450`, and `core_mismatches=0`;
  atomic swap left rollback table `sentry.cnt_asset_before_cip26_20260626_151430_cip26`.
- [x] Post-swap ClickHouse verification: `dex_pool_state FINAL=13,194`, `dex_swap=4,952,296`,
  `cnt_asset FINAL=10,313,963`, `assets_with_registry_metadata=7,450`, duplicate DEX swap groups
  `0`.
- [x] Public CNT verification after reload: `/v1/cnt/tokens?network=mainnet` returns top
  `label:"HOSKY"`, `ticker:"HOSKY"`, `name:"HOSKY Token"`, `holder_count:"153340"`,
  `supply:"1000000000000001"`, `decimals:0`; `/v1/cnt/token` for MIDAS returns
  `ticker:"MIDAS"`, `name:"MIDAS Synthetic"`, and `decimals:9`. Public
  `panel-format.js` contains `formatCntSupply`, and public `index.html` renders CNT supply through it.
- [x] Public known-mempool panel evidence: at `2026-06-26T17:07Z`,
  `/v1/mempool?network=mainnet` returned 4 rows and the public
  `GET /v1/stream?network=mainnet` panels bundle carried `mempool_count=4`. The first row had
  `last_seen:"2026-06-26 17:04:14.348730368"`, `have_body:0`, `size_bytes:0`, `sensors:1`, and
  `unconfirmed_filter_applied:0`, so the public panel receives fresh id-only/body-availability rows.
- [x] Public DEX/CNT regression re-audit: `nix develop -c bash scripts/cip26-public-evidence.sh
  --network=mainnet --api-base=https://sentry-api.kalxas.com` returned `rows=100`, `cip26_rows=80`,
  `label=HOSKY`, `ticker=HOSKY`, `supply=1000000000000001`, `holders=153340`, and
  `pair_label=PAW/CHICOIN` for the reported `7ccb5f1c63/be18c25cdb` pool sample.
- [x] Public DEX pairs/coverage evidence guard: `nix develop -c bash
  scripts/test/cip26-public-evidence-test.sh` and `nix develop -c make sentry-api-cf-test` passed
  after extending the public evidence script to check `/v1/dex/pairs`, `/v1/dex/coverage`,
  `MINSWAP_V1`/`MINSWAP_V2` coverage, the reported raw `7ccb5f1c63/be18c25cdb` label class, and
  pool-NFT/CIP-67 prefix leaks such as `000de140`/`0014df10`.
- [x] Reusable public CNT label audit: `scripts/cnt-label-audit.sh` now checks `/v1/cnt/tokens` and
  sampled `/v1/cnt/token` detail rows for registry label priority, raw fingerprint/raw-hex leaks,
  route/detail mismatches, HOSKY required-fingerprint evidence, and raw plus decimals-adjusted supply
  display evidence. `scripts/dex-cnt-operational-evidence.sh` archives its JSON/text output beside
  the DEX label audit after every DEX/CNT reload evidence run.
- [x] Public recent-DEX-trades/order-detail deploy: Box A ClickHouse `sentry.dex_swap` now has the
  additive order-detail columns, Worker `bean-sentry-api` version
  `bd7cc70d-21d0-4ba6-aa2a-8c5b1c4d05b4` is live, public `index.html` contains the `DEX trades`
  panel, public `panel-format.js` contains `formatDexOrderDetailHtml`, and
  `/v1/dex/trades?network=mainnet` returns decoded trade rows with `order_ref`,
  `order_gross_input`, `order_gross_output`, `order_min_output`, `order_payout`, and
  `order_fee_side` present. Current Minswap rows carry empty/zero order-detail defaults; populated
  order-detail rows are covered by the SundaeSwap V3 public visibility deploy entry below.
- [x] Public SundaeSwap V3 DEX visibility deploy: Box B run `20260627T183949Z` loaded `665`
  `SUNDAESWAP_V3` pool rows and `415376` swap rows with non-empty `order_ref`; ClickHouse duplicate
  verification returned `0`, Worker `bean-sentry-api` version
  `81dc34aa-9671-4bdb-aa2e-1ac32b2d4bf0` is live, and
  `scripts/cip26-public-evidence.sh --require-dex-order-detail` passed against
  `https://sentry-api.kalxas.com` with coverage
  `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`.
- [x] Public DEX coverage copy correction: `dexCoverageMessage()` now says decoded coverage includes
  Minswap V1/V2 and SundaeSwap V3, while keeping WingRiders/MuesliSwap/GeniusYield/Splash/VyFinance as
  future decoder/backfill work. `panel-format.test.ts` covers the current coverage wording. Deployed
  Worker `bean-sentry-api` version `5edcfe5b-2a3f-43a0-bd74-c6f9202cfecc`; public
  `https://sentry.kalxas.com/panel-format.js` serves the updated text, and
  `/v1/dex/coverage?network=mainnet` still reports `SUNDAESWAP_V3`.
- [x] Public DEX pairs evidence guard corrected after deploy: `/v1/dex/pairs` is a top-200 aggregate
  view and no longer has to contain the PAW/CHICOIN single-pool sample. The script still requires
  PAW/CHICOIN on `/v1/dex/pools` and scans the returned aggregate pairs for raw pair-label leaks.
- [x] Public status-route deploy: Worker `bean-sentry-api` version
  `7f09c79a-8bb1-4b69-9256-d2ce031638a4` serves `/v1/status` with service/app/version/coverage
  metadata; public `/v1/dex/coverage`, CIP-26/top-CNT/DEX label/order-detail evidence, and local stream
  smoke are archived in
  [2026-06-28-sentry-api-status-deploy.md](../reports/2026-06-28-sentry-api-status-deploy.md).
- [x] Worker boundary-hardening deploy: Worker `bean-sentry-api` version
  `74ffab68-6511-4f65-ab12-ab4fb50b2beb` serves the status/coverage drift hardening and
  pending-order network-boundary fix from git `2e7ab7462469`. Public `/v1/status`,
  `/v1/dex/coverage`, DEX/CNT label audits, and CIP-26/order-detail evidence are archived in
  [2026-06-28-sentry-api-worker-boundary-deploy.md](../reports/2026-06-28-sentry-api-worker-boundary-deploy.md).
