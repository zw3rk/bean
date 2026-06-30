---
type: Report
title: "Post-hardening parallel backlog reconciliation - 2026-06-30"
---

# Post-hardening parallel backlog reconciliation - 2026-06-30

Scope: reconcile the next DEX/CNT backlog batch after the Minswap V2 pool-context hardening and the
post-hardening rebase onto `master`. This is a planning and todo report only. It does not close
public DEX breadth, recurring CNT/CIP-26 reload health, Worker/static deploy evidence, deterministic
mainnet mempool proof, live pending/filled proof, source-authority gates, or final branch landing.

## Opening State

- Branch: `work/cnt-dex-followups`.
- Opening HEAD: `b65a06cfd` (`Record post-hardening linear rebase`).
- Rebased onto local `master` at `ad614fdbc`.
- Branch relation at launch: `master...HEAD = 0 133`.
- Merge commits in `master..HEAD`: `0`.
- Working tree: clean.

This report also closes the lode granularity gap found by the todo-ledger audit: the
post-hardening linear rebase is now represented in `lode/reports/`, not only in the plan files.

## Parallel Explorer Results

- [x] Operator/deploy lane audited by Halley the 4th
  (`019f15f1-87dc-77e2-a3fc-ba09d765daf3`): no bounded local code, test, or docs task is actionable
  without production inputs. Current preflight blockers remain:
  `immutabledb_or_raw_export clickhouse worker_version` for WingRiders, `registry_mirror
  mainnet_index clickhouse` for CNT/CIP-26, and `cloudflare_token worker_version` for Worker/static
  deploy evidence. Existing command-option corrections are already recorded; no new stale prompt was
  found.
- [x] Full-index/real-vector lane audited by Euler the 4th
  (`019f15f1-8862-7321-b7d0-13eccfd88aec`): no complete mainnet off-heap/LSM index is locally
  available. `MAINNET_OFF_HEAP_INDEX`, `MAINNET_LSM_DIR`, and `MAINNET_IMMUTABLEDB` are unset, and
  the expected `/srv/bean-index/...` paths are missing. Gradle task names and prompted `--require-*`
  flags still match code. The fresh worker remains only Sundae residual order audit plus
  Splash/Spectrum consumed-order audit; Muesli/GeniusYield stays resume-only.
- [x] Deterministic mempool/live pending lane audited by Darwin the 4th
  (`019f15f1-88bb-7083-b314-92f5e254807f`): local no-secret tests passed, public mainnet mempool
  still returns `rows=0` and `body_rows=0`, and fail-closed public/preflight gates fail for the
  expected production blockers. No synthetic or local-only task closes the live proof. Remaining
  inputs are a controlled mainnet node feed, production sentry/ingest/coordinator access, ClickHouse
  reads, fresh Minswap V2 pool-pair URL deployment for decoded intent, and a real or approved
  low-value live DEX order plus consuming transaction.
- [x] Todo-ledger coherence audited by Singer the 4th
  (`019f15f1-897f-7281-9370-60a996921f34`): Minswap V2 pool-context hardening and preflight work are
  tracked in plans and reports, and remaining public/operator/full-index/mempool/source-authority/
  landing gates stay unchecked. The only gap was this standalone report for the post-hardening rebase.

## Parked Worker List

- [ ] WingRiders production coverage worker remains parked until Box B mainnet ImmutableDB or raw
  `cntDexExport`, Box A ClickHouse, concrete `WORKER_VERSION`, and public
  `--require-dex=WINGRIDERS_V2` route/dashboard evidence exist.
- [ ] CNT/CIP-26 recurring reload worker remains parked until the Box B registry mirror, complete
  mainnet off-heap/LSM index, Box A ClickHouse access, and a production reload window exist.
- [ ] Worker/static deploy evidence worker remains parked until there is a concrete deploy/reload
  target, Cloudflare credentials, deployed git/build metadata, `WORKER_VERSION`, route samples, label
  audits, and observatory HTML or screenshot evidence.
- [ ] Deterministic mainnet mempool and live pending/filled proof worker remains parked until a
  controlled mainnet node feeds sentry inbound and production evidence can prove body bytes, public
  body availability, `pending_order` stream frames, one decoded pending order, one filled event, and
  browser replacement from pending to filled.
- [ ] Sundae + Splash full-index residual audit worker remains parked until a complete mainnet
  off-heap/LSM index exists. It owns only `sundaeV3OrderAudit --require-record-order`,
  `sundaeV3PoolSpendAudit --require-non-swap-order --require-after-pool-context` with targeted
  `--require-order-kind=<kind>` probes, and `splashSpectrumConsumedOrderAudit --require-spent-order
  --require-consumed-tx --require-before-pool-context --require-after-pool-context`, plus archived
  JSON artifacts.
- [ ] Muesli/GeniusYield real-vector worker remains resume-only until the same complete mainnet index
  exists. Do not spawn a duplicate worker.
- [ ] Splash/Spectrum and VyFinance source-authority worker remains parked until new primary deployed
  source/hash authority, official manifest, audit appendix, signed operator manifest, or equivalent
  durable evidence appears.
- [ ] Final linear-history landing remains parked until all accepted local/operator commits are
  present; landing must be fast-forward-only with zero merge commits.

## Local Checks From The Explorer Batch

```sh
bash scripts/test/public-mempool-recheck-test.sh
bash scripts/test/pending-order-local-evidence-test.sh
bash scripts/test/cnt-dex-gate-preflight-test.sh
scripts/cnt-dex-gate-preflight.sh --require-lane=full-index
scripts/cnt-dex-gate-preflight.sh --require-lane=mempool
scripts/cnt-dex-gate-preflight.sh --require-lane=minswap-v2-runtime
```

The shell tests passed. The preflight gates failed closed for the expected missing production inputs.
