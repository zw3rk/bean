---
type: Report
title: "Next backlog worker batch - 2026-06-30"
---

# Next backlog worker batch - 2026-06-30

## Branch state

- Branch: `work/cnt-dex-followups`
- Head at audit start: `a062f00d3`
- `master...HEAD`: `0 142`
- Merge commits in `master..HEAD`: `0`
- Scope: planning and todo reconciliation only. No public coverage, reload, deploy, mempool, source
  authority, full-index, or landing gate is closed by this report.

## Parallel audit agents

- `Banach the 5th` (`019f16a2-9240-73a0-b184-9dee509fd5d3`) audited production DEX and deploy lanes:
  WingRiders public coverage, Minswap V2 runtime/live proof, and Worker/static deploy evidence remain
  blocked on production inputs.
- `Cicero the 5th` (`019f16a3-2e78-7213-9b75-464bbec97a81`) audited CNT/CIP-26 and label-quality
  lanes: current public CNT is enriched, future reloads remain operator-gated, and top-CNT/HOSKY plus
  pair-label checks are recurring release gates.
- `Pascal the 5th` (`019f16a3-2ec5-73f2-bc8f-b3440fb0af84`) audited full-index/source-authority
  lanes: Sundae/Splash, Muesli/GeniusYield, Splash/Spectrum authority, and VyFinance authority remain
  blocked on complete-index or primary-authority inputs.
- `Noether the 5th` (`019f16a3-2f60-7001-b26b-4271b322349a`) audited observatory UI: the user-reported
  UI items match local code and tests, with optional additional static regression hardening completed
  locally.

## Assignable now

- [x] Optional static UI/backend regression hardening.
  - Ownership: `cloud/sentry-api-cf/public/index.html`, `cloud/sentry-api-cf/public/panel-format.js`,
    `cloud/sentry-api-cf/test/panel-format.test.ts`, `cloud/sentry-api-cf/test/chain-render.test.ts`,
    `cloud/sentry-api-cf/test/panels.test.ts`, `cloud/sentry-api-cf/test/worker-cnt-dex-label.test.ts`,
    and `cloud/sentry-api-cf/test/worker-body-routes.test.ts`.
  - Completed locally: `panel-format.test.ts` now pins block detail width, multi-asset alignment,
    quarantined-validator note/alignment selectors, deep-validator expected-vs-genuine copy, DEX/CNT
    empty-state wiring, and the DEX/CNT panel headings. `panels.test.ts` now pins the
    `reject_class`-based deep-validator SQL contract and rejects reason-text parsing.
  - Verification:
    ```sh
    cd cloud/sentry-api-cf
    node --test --experimental-transform-types \
      test/panel-format.test.ts \
      test/chain-render.test.ts \
      test/panels.test.ts \
      test/worker-cnt-dex-label.test.ts \
      test/worker-body-routes.test.ts
    ```
    Result: `97` tests passed.
- [x] No-secret public drift evidence.
  - Completed 2026-06-30 with run id `20260630T044213Z`; report:
    [No-secret public drift evidence](2026-06-30-no-secret-public-drift-evidence.md).
  - Evidence summary: public DEX/CNT, public mempool, and source-authority rechecks all passed as
    no-secret drift evidence. Current public row DEXes remain `MINSWAP_V1`, `MINSWAP_V2`, and
    `SUNDAESWAP_V3`; `WINGRIDERS_V2` remains implemented-only. Public mempool is reachable but empty
    with `row_count=0` and `body_rows=0`. Source-authority snapshots refreshed but did not provide
    durable deployed-source/hash authority for Splash/Spectrum or VyFinance.
  - This does not close production coverage, reload, deploy, mempool, or source-authority gates.
  - Commands:
    ```sh
    RUN=$(date -u +%Y%m%dT%H%M%SZ)
    bash scripts/public-dex-cnt-recheck.sh --network=mainnet --api-base=https://sentry-api.kalxas.com --run-id="$RUN"
    bash scripts/public-mempool-recheck.sh --network=mainnet --api-base=https://sentry-api.kalxas.com --run-id="$RUN"
    bash scripts/source-authority-recheck.sh --run-id="$RUN"
    ```
- [x] Local verification-only set.
  - Work: keep helper scripts and Worker tests warm without claiming any public gate.
  - Completed locally: 2026-06-30 run `20260630T044434Z`.
  - Evidence:
    [Local verification-only set - 2026-06-30](2026-06-30-local-verification-only.md), with raw logs
    under [`local-verification-only-20260630T044434Z/`](local-verification-only-20260630T044434Z/).
  - Evidence summary: all 11 requested commands ran with exit code `0`; command status is 11 pass,
    0 fail, 0 skipped. `sentry-api-cf-test` reported `tests 264`, `pass 240`, `fail 0`,
    `skipped 24`.
  - Scope: local verification only; this does not claim public production acceptance or close public
    DEX/CNT, mempool, deploy, reload, source-authority, or full-index gates.
  - Commands:
    ```sh
    nix develop --accept-flake-config -c bash scripts/test/wingriders-v2-backfill-load-test.sh
    nix develop --accept-flake-config -c bash scripts/test/cip26-registry-refresh-test.sh
    nix develop --accept-flake-config -c bash scripts/test/cip26-cnt-reload-test.sh
    nix develop --accept-flake-config -c bash scripts/test/cnt-label-audit-test.sh
    nix develop --accept-flake-config -c bash scripts/test/dex-pair-label-audit-test.sh
    nix develop --accept-flake-config -c bash scripts/test/cip26-public-evidence-test.sh
    nix develop --accept-flake-config -c bash scripts/test/dex-cnt-operational-evidence-test.sh
    nix develop --accept-flake-config -c bash scripts/test/public-dex-cnt-recheck-test.sh
    nix develop --accept-flake-config -c bash scripts/test/public-mempool-recheck-test.sh
    nix develop --accept-flake-config -c bash scripts/test/pending-order-local-evidence-test.sh
    nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-test
    ```

## Blocked worker prompts

- [ ] WingRiders production coverage.
  - Start when Box B has mainnet export input or `MAINNET_IMMUTABLEDB`, Box A ClickHouse is reachable,
    a concrete `WORKER_VERSION` exists, public API access is available, and deploy credentials exist
    if coverage copy/status changes.
  - Acceptance: non-empty filtered WingRiders rows, ClickHouse staged promotion, `public_row_dexes`
    includes `WINGRIDERS_V2`, filtered route samples return rows, label audits pass, dashboard
    evidence is archived, and `public_coverage_ready=true`.
- [ ] Minswap V2 runtime and live pending/filled proof.
  - Start when the deployed bean-index `/dex/minswap-v2/pool-pairs` endpoint is configured into
    sentry-ingest, controlled mainnet inbound traffic is present, ClickHouse/body routes are accessible,
    and one live V2 order plus its consuming transaction can be archived.
  - Acceptance: fresh non-ambiguous pool-pair cache, fresh body-backed public mempool row, one decoded
    `MINSWAP_V2` pending event, one filled/reconciled event consuming the pending output, matching body
    digests, and browser evidence that pending is replaced by filled.
- [ ] Recurring CNT/CIP-26 production reload.
  - Start when the Box B registry mirror and complete mainnet index exist, Box A ClickHouse credentials
    are available, and there is a production reload window.
  - Acceptance: non-zero CIP-26 rows, staged ClickHouse promotion, `/v1/cnt/tokens` and `/v1/cnt/token`
    agree, HOSKY renders as `HOSKY`, raw and decimal-adjusted supply evidence is preserved, CNT-only
    export has no DEX side-effect JSONL files, and `dex-cnt-operational-evidence.sh` passes.
- [ ] Worker/static deploy evidence.
  - Start only for a concrete deploy or reload target with Wrangler auth, status metadata, public API
    access, ClickHouse read access, and screenshot or HTML capture.
  - Acceptance: `/v1/status` has env-backed version metadata, `/v1/status` and `/v1/dex/coverage`
    agree, route samples and label audits pass, CNT/CIP-26 health is non-zero, and observatory evidence
    is archived.
- [ ] Sundae residual plus Splash/Spectrum full-index audit.
  - Start when `MAINNET_OFF_HEAP_INDEX` or `MAINNET_LSM_DIR` points at a complete mainnet off-heap/LSM
    index openable by `OffHeapIndex.openExisting`. ImmutableDB alone is not enough.
  - Commands include `sundaeV3OrderAudit --require-record-order`,
    `sundaeV3PoolSpendAudit --require-non-swap-order --require-after-pool-context`, targeted
    `sundaeV3PoolSpendAudit --require-order-kind=<kind>` probes, and
    `splashSpectrumConsumedOrderAudit --require-spent-order --require-consumed-tx
    --require-before-pool-context --require-after-pool-context`.
  - Acceptance: JSON evidence proves `order_kinds.record > 0`, pool-spend non-swap and after-context
    counts, targeted missing-kind counts when claimed, and Splash consumed-order before/after context.
- [ ] Muesli/GeniusYield real-vector worker.
  - Resume only the existing owner when the complete mainnet index exists. Do not spawn a duplicate
    all-lane worker.
  - Commands: `muesliAmmOneSideDepositAudit`, `muesliOrderBookAudit` fill/cancel probes, and
    `geniusYieldOrderBookAudit` fill/cancel probes with fail-closed `--require-*` gates.
  - Acceptance: one-side deposit, Muesli full-match/cancel, and GeniusYield config/order/spent/fill/
    cancel JSON evidence all pass before decoder/export/public follow-up is assigned.
- [ ] Splash/Spectrum and VyFinance source authority.
  - Start only with primary deployed-source/hash evidence, official validator/hash manifest, audit
    appendix/hash list, signed operator manifest, or equivalent durable authority.
  - Acceptance: Splash/Spectrum maps all unresolved live families and boundaries, and VyFinance has a
    durable source/hash authority. Mutable app/API rows or provisional fixtures are not enough.
- [ ] Deterministic mainnet mempool and live order proof.
  - Start when controlled mainnet node traffic and production logs/body access exist.
  - Acceptance: archived body bytes and digests, public body availability, stream frames, decoded
    pending order, filled reconciliation, and browser replacement evidence.
- [ ] Final fast-forward-only landing.
  - Start only after accepted local/operator commits and evidence bundles are present.
  - Acceptance: clean status, current `master...HEAD`, zero merge commits in `master..HEAD`, and
    fast-forward only.

## Verification reported by agents

- Production DEX/deploy and full-index/source-authority explorers ran `scripts/cnt-dex-gate-preflight.sh`
  read-only and confirmed the same blockers recorded above.
- 2026-06-30 06:11 UTC continuation preflight:
  [CNT/DEX gate preflight refresh](2026-06-30-gate-preflight-refresh-061114.md) archived
  `cnt-dex-gate-preflight-20260630T061114Z/preflight.properties` plus a supplemental
  `preflight-with-sentry-release.properties`. The supplemental local Minswap V2 package probe is green;
  all production/index/source/mempool/runtime/deploy/landing lanes still lack external inputs.
- CNT/CIP-26 explorer reported passing shell tests for `cip26-registry-refresh`, `cip26-cnt-reload`,
  `cnt-label-audit`, `dex-pair-label-audit`, `cip26-public-evidence`, `dex-cnt-operational-evidence`,
  and `public-dex-cnt-recheck`.
- UI explorer reported `109` passing Worker/static tests across panel formatting, panel API behavior,
  CNT/DEX labels, body routes, chain rendering, and stream rendering, plus passing public DEX/CNT and
  mempool recheck shell tests.
- Main worktree regression hardening rerun after implementation passed `97` focused Worker/static
  tests across panel formatting, panel SQL/API behavior, CNT/DEX labels, body routes, and chain
  rendering.

## Todo impact

- [x] Static UI/backend regression hardening is complete locally with plain `node:test` coverage. No
  browser-runner dependency exists in `cloud/sentry-api-cf/package.json`, so browser layout smoke remains
  a separate optional tooling addition rather than an unrun approved check.
- [x] WingRiders open bullets now treat treasury/reward vectors as pinned local evidence; the remaining
  WingRiders gate is production backfill/load/public evidence plus any newly discovered variants.
- [x] CNT/CIP-26 reload handoffs now use the correct operator shape: `cip26-cnt-reload.sh` takes
  `--registry-mirror` and passes `--cip26-dir` internally to the exporter.
- [x] CNT/CIP-26 and deploy handoffs include the post-reload
  `scripts/dex-cnt-operational-evidence.sh` gate.
- [x] Missing label/public evidence shell tests were added to the local verification-only set and passed
  in run `20260630T044434Z`.
- [x] Full-index residual handoffs keep `sundaeV3PoolSpendAudit`; Sundae residual work is now
  complete-index evidence, not missing audit tooling.
