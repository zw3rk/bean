---
type: Report
title: "Post-mempool parallel backlog batch - 2026-06-30"
---

# Post-mempool parallel backlog batch - 2026-06-30

Scope: refresh the parallel-worker split after the public mempool route evidence commit. This is a
planning and todo handoff only. It does not close public DEX breadth, recurring CNT/CIP-26 reload
health, deterministic mainnet mempool body capture, live pending/filled proof, source authority,
deploy/status evidence, or final branch landing.

## Opening State

- Branch: `work/cnt-dex-followups`.
- Opening HEAD: `6da423a86`.
- Branch relation: `master...HEAD = 0 120`.
- Merge commits in `master..HEAD`: `0`.
- Public API base for no-secret checks: `https://sentry-api.kalxas.com`.
- Public row DEX set remains `MINSWAP_V1`, `MINSWAP_V2`, and `SUNDAESWAP_V3`.
- `WINGRIDERS_V2` remains implemented-only until per-protocol production evidence passes.

## Parallel Agent Results

- [x] Operator/deploy lane audited by Carson the 4th
  (`019f1545-1fd4-7ff1-b94b-fa93b5d99a8f`): WingRiders public coverage, recurring CNT/CIP-26 reload,
  and Worker/static deploy evidence remain operator/input gated. The guarded WingRiders backfill
  helper, CIP-26 reload helper, and operational evidence helper are already present. No bounded
  no-secret local task remains in this lane.
- [x] Full-index protocol lane audited by Wegener the 4th
  (`019f1545-4076-7242-a252-867402dcf53e`): the next fresh full-index worker should own only Sundae
  V3 residual order audit plus Splash/Spectrum consumed-order audit. Muesli/GeniusYield remains
  resume-only and must not be duplicated while the existing owner waits for a complete mainnet index.
- [x] Deterministic mempool and live pending/filled lane audited by Erdos the 4th
  (`019f1545-56b4-73a2-9ea4-6e1aaa828283`): local synthetic pending/filled evidence and the public
  mempool recheck wrapper are complete, but the public mainnet mempool route currently returns zero
  rows. The remaining proof requires controlled mainnet inbound traffic and production evidence.
- [x] Source-authority/protocol-blocker lane audited by Raman the 4th
  (`019f1545-6ce4-72b2-ad11-dce50c2146f6`): latest archived source-authority evidence does not change
  blockers. Splash/Spectrum and VyFinance stay out of public coverage until primary deployed-source,
  hash-manifest, audit-appendix, signed-operator, or equivalent durable authority exists.

## Next Batch Todo List

- [ ] WingRiders production coverage worker.
  Assign only when Box B mainnet export or raw CNT/DEX export, Box A ClickHouse, public API access,
  concrete `WORKER_VERSION`, and any needed Worker/static deploy credentials are available. The worker
  must run the guarded WingRiders filter/load path, promote through ClickHouse staging, run
  `scripts/dex-cnt-operational-evidence.sh --require-dex=WINGRIDERS_V2`, archive route/dashboard
  evidence, and only then run the helper's `--claim-public-coverage` gate tied to
  `public-route-evidence.txt`.

- [ ] CNT/CIP-26 recurring reload worker.
  Assign only when the Box B registry mirror, complete mainnet off-heap/LSM index, Box A native
  ClickHouse access, and a production reload window exist. The worker must refresh or verify the
  mirror, run `scripts/cip26-cnt-reload.sh` with `--registry-mirror` provenance so the exporter
  receives `--cip26-dir`, promote through staging, and archive `/v1/cnt/*`, HOSKY/top-CNT,
  `cnt-label-audit`, and operational dashboard evidence.

- [ ] Worker/static deploy evidence worker.
  Assign only when there is an actual Worker/static deploy or reload target. The worker must archive
  `/v1/status`, `/v1/dex/coverage`, representative route samples, Worker git/build metadata, label
  audits, and observatory HTML or screenshot evidence. `scripts/public-dex-cnt-recheck.sh` remains
  drift evidence only and is not deploy acceptance.

- [ ] Deterministic mainnet mempool and live pending/filled proof worker.
  Assign only when a controlled mainnet node feeds sentry inbound and production tokens/log access are
  available. The worker must archive controlled-node topology/log excerpts, ClickHouse before/after
  counts, `tx_body_seen` rows, body CBOR bytes/digests, coordinator body fetches, public `/v1/mempool`
  rows with at least one fresh `have_body`, SSE `pending_order` frames, one decoded pending order, one
  consumed-output filled event, and browser evidence that pending is replaced by filled.

- [ ] Sundae + Splash full-index residual audit worker.
  Assign as a fresh worker when `MAINNET_OFF_HEAP_INDEX` or `MAINNET_LSM_DIR` points to a complete
  mainnet index openable by `OffHeapIndex.openExisting`. It owns only
  `:bean-index:sundaeV3OrderAudit --require-record-order`,
  `:bean-index:sundaeV3PoolSpendAudit --require-non-swap-order --require-after-pool-context`
  with targeted `--require-order-kind=<kind>` probes,
  `:bean-index:splashSpectrumConsumedOrderAudit --require-spent-order --require-consumed-tx
  --require-before-pool-context --require-after-pool-context`, JSON artifacts under `lode/reports/`,
  and a handoff report if the gates pass.

- [ ] Muesli/GeniusYield real-vector worker, resume-only.
  Do not spawn a duplicate all-lane worker. Resume the existing owner only after the same complete
  mainnet index exists, then run `muesliAmmOneSideDepositAudit`, `muesliOrderBookAudit`, and
  `geniusYieldOrderBookAudit` with the documented `--require-*` gates before any decoder/export/public
  follow-up is assigned.

- [ ] Splash/Spectrum and VyFinance source-authority worker.
  Assign only when new primary authority appears. Splash/Spectrum needs source-to-deployed-script
  closure for unresolved families (`cfmm:v2`, `cfmm:v4`, `stable:v1`, both `weighted:v1` credentials,
  beacon/order boundaries, and stable-ref exclusions or corrections). VyFinance needs public contract
  source with reproducible deployed hashes, audit appendix/hash list, official static hash manifest,
  signed operator manifest, or equivalent durable authority.

- [ ] Final linear-history landing worker.
  Assign only after all accepted local/operator commits are present. It must prove a clean worktree,
  `git rev-list --left-right --count master...HEAD`, and
  `git rev-list --count --merges master..HEAD = 0`, then land by fast-forward only.

## Non-Assignable Until Inputs Change

- Do not close public DEX breadth, CNT/CIP-26 reload health, Worker/static deploy evidence,
  deterministic mempool proof, live pending/filled proof, source-authority, or linear landing from
  read-only planning.
- Do not create synthetic fixture-only decoder work unless a real audit identifies a concrete missing
  vector or regression.
- No local no-secret implementation or regression-test task remains in the four lanes audited here.
