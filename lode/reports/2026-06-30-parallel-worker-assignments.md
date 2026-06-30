---
type: Report
title: "Parallel worker assignments - 2026-06-30"
---

# Parallel worker assignments - 2026-06-30

Scope: prepare the next parallel worker batch for the CNT/DEX goal while the
mainnet-index-dependent Muesli work is not locally actionable. This is a planning and handoff artifact
only. It does not claim public DEX breadth, recurring CNT/CIP-26 reload health, deterministic mempool
proof, live pending/filled order proof, deploy/status evidence, or final branch landing.

## Branch State

> Branch-state note after pending-order evidence: the bullets below are the opening snapshot for this
> assignment report, not the current HEAD. After later commits through `965790ebb`, `master...HEAD =
> 0 107` and `master..HEAD` still has zero merge commits; after the local Worker/static gate at
> `6ebab7fd7`, the refresh state is `master...HEAD = 0 114` with zero merge commits. Treat this report
> as the parked-lane handoff together with
> [Post-pending DEX worker batch - 2026-06-30](2026-06-30-post-pending-worker-batch.md).

- Branch: `work/cnt-dex-followups`.
- Current local commit: `e36a84831`.
- Branch relation: `master...HEAD = 0 103`.
- Merge commits in `master..HEAD`: `0`.
- Public API base for no-secret evidence: `https://sentry-api.kalxas.com`.
- Accepted public row DEXes remain `MINSWAP_V1`, `MINSWAP_V2`, and `SUNDAESWAP_V3`.
- Implemented-only DEXes, such as `WINGRIDERS_V2`, must not be presented as public row coverage
  until per-protocol evidence passes.

## Current Local Actionability

- Gauss the 4th (`019f141d-0a3e-7631-b239-7aa79157ca34`) rechecked the local backlog and found no
  bounded implementation/test task that is actionable without production access, a complete mainnet
  index, deterministic mainnet mempool input, or primary source authority. The worker made no edits.
- Keep the main agent as the only writer for this report and the central plan ledger. Follow-up agents
  should either own a disjoint implementation scope or return read-only validation results.

## Parallel Validators Launched

- [x] Operator/deploy validator `Fermat the 4th` (`019f1469-ea17-7702-b8ff-581111078108`):
  confirmed the WingRiders production coverage, recurring CNT/CIP-26 reload, and Worker/static
  deploy-evidence prompts remain valid but blocked on production access, deploy inputs, ClickHouse,
  or a concrete deploy/reload window. It found no bounded local code/test task in that lane.
- [x] Full-index/real-vector validator `McClintock the 4th`
  (`019f146a-0280-7d11-80e4-2792d19c6b30`): confirmed a safe new full-index worker can own only the
  Sundae residual `Record` audit plus Splash/Spectrum consumed-order audit. The existing
  Muesli/GeniusYield real-vector owner should be resumed only when the index exists; do not spawn a
  duplicate all-lane full-index worker.
- [x] Source-authority validator `Dewey the 4th` (`019f146a-1ae7-7f73-90b7-34551af0456c`):
  confirmed Splash/Spectrum and VyFinance remain blocked on primary source/deployed-hash authority or
  signed operator evidence, and found no bounded local fixture/test task in that lane.

## Validator Refresh After `9ea0595fd`

- [x] Local actionability validator `Mendel the 4th` (`019f14c1-0073-7a22-8c47-98b965b62c5e`):
  confirmed no clean bounded local implementation or regression-test task remains after the Minswap V2
  NixOS option guard. The remaining unchecked lanes require production access, a complete mainnet
  off-heap/LSM index, deterministic mainnet mempool input, primary source-authority evidence, or final
  landing.
- [x] Operator/deploy command validator `Russell the 4th`
  (`019f14c1-1a04-7243-8db4-72e7129f94ca`): confirmed the script option surfaces are current and
  identified handoff-doc corrections only: `dex-cnt-operational-evidence.sh` examples must include
  `--worker-version`, ClickHouse access, and a screenshot command when screenshots are required; the
  CNT/CIP-26 reload snippet must use `--skip-registry-refresh` after a manual mirror refresh; and the
  WingRiders public-coverage claim validates the route transcript, not the full operational evidence
  bundle.
- [x] Full-index command validator `Herschel the 4th`
  (`019f14c1-2f44-7670-88bb-e743781934ee`): confirmed the Gradle tasks and audit CLI flags in the
  command matrix are current. Fresh worker ownership remains limited to the SundaeSwap V3 residual plus
  Splash/Spectrum consumed-order audit lane; MuesliSwap/GeniusYield real-vector work remains
  resume-only until a complete mainnet index exists.
- [x] Source-authority/UI mirror validator `Goodall the 4th`
  (`019f14c1-447a-7482-b4b6-8b3929d7b254`): confirmed the UI ledger mirrors the analytics ledger for
  public DEX breadth, Splash/Spectrum, VyFinance, deterministic mempool, live pending/filled proof,
  and deploy/status gates. The only local correction was a stale analytics heading anchor in the UI
  plan.

## Worker Assignments To Keep Ready

- [ ] WingRiders production coverage worker.
  - Owns: `scripts/wingriders-v2-backfill-load.sh`, WingRiders export/backfill inputs, ClickHouse
    staging/promotion evidence, Worker/static deploy evidence, and the required DEX public-route
    transcript.
  - Inputs: Box B mainnet ImmutableDB or raw CNT/DEX export, Box A ClickHouse access,
    `WORKER_VERSION`, `PUBLIC_API_BASE=https://sentry-api.kalxas.com`, `jq`, `curl`, `node`, and a
    screenshot command if dashboard evidence is required.
  - Acceptance: non-empty WingRiders filtered rows, ClickHouse promotion, `public_row_dexes` includes
    `WINGRIDERS_V2`, filtered `/v1/dex/*` routes return WingRiders rows, label audits pass, dashboard
    evidence is archived, and the helper records `public_coverage_ready=true`.
  - Blockers: Box B mainnet ImmutableDB or raw export, Box A ClickHouse, Cloudflare deploy credentials
    if status/copy changes, a concrete `WORKER_VERSION`, screenshot command if required, and route
    evidence showing `WINGRIDERS_V2` in `public_row_dexes`.

- [ ] CNT/CIP-26 recurring reload worker.
  - Owns: `scripts/cip26-registry-refresh.sh`, `scripts/cip26-cnt-reload.sh`,
    `scripts/cip26-public-evidence.sh`, `scripts/cnt-label-audit.sh`, CNT export artifacts, and
    reload evidence.
  - Inputs: Box B registry mirror, mainnet off-heap/LSM index, Box A ClickHouse access, expected row
    count when known, and public route access.
  - Acceptance: registry provenance recorded, `--cip26-dir` used, non-zero trimmed `cip26_rows`,
    staged ClickHouse promotion, `/v1/cnt/tokens` and `/v1/cnt/token` agree, HOSKY remains labelled,
    and no CNT-only DEX side-effect artifacts are written.
  - Blockers: production registry mirror, complete mainnet off-heap/LSM index, Box A ClickHouse, and
    a production refresh window. No local drift check closes this gate.

- [ ] Worker/static deploy evidence worker.
  - Owns: `cloud/sentry-api-cf/src/worker.ts`, `public/index.html`, `public/panel-format.js`,
    `scripts/sentry-api-cf-deploy.sh`, and `scripts/dex-cnt-operational-evidence.sh` evidence for a
    concrete deploy window.
  - Inputs: deploy credentials, deployed git SHA/build ID, `WORKER_VERSION`, public API base, and
    optional screenshot command.
  - Acceptance: `/v1/status` and `/v1/dex/coverage` agree, Worker metadata is parseable, route samples
    are present where required, label audits pass, and HTML or screenshot evidence is archived.
  - Blockers: real deploy/reload target, deploy credentials, parseable git/build metadata, and route
    evidence. `scripts/public-dex-cnt-recheck.sh` is drift evidence only, not deploy acceptance.

- [ ] Deterministic mainnet mempool and live pending/filled proof worker.
  - Owns: controlled-node feed runbook execution, sentry/ingest/coordinator evidence, pending-order
    route and stream evidence, and browser replay artifacts.
  - Inputs: controlled mainnet node feeding the sentry inbound, production sentry/ingest logs,
    ClickHouse read access, matching stream/coordinator tokens, and bean-index Minswap V2 pool-pair
    endpoint for decoded V2 intent proof.
  - Acceptance: archived body bytes and SHA-256 digests, public body availability, SSE
    `pending_order` frames, at least one decoded pending order, one consumed-output filled event, and
    observatory evidence that the pending row is replaced by filled.

- [ ] Sundae + Splash full-index residual audit worker.
  - Owns: `SundaeSwapV3OrderAuditMain`, `SundaeSwapV3PoolSpendAuditMain`,
    `SplashSpectrumConsumedOrderAuditMain`, JSON artifacts under `lode/reports/`, and a handoff
    report if the fail-closed gates pass.
  - Inputs: complete mainnet off-heap/LSM directory openable by `OffHeapIndex.openExisting`. ImmutableDB
    alone is not enough for these audit mains.
  - Command shape:
    ```sh
    set -euo pipefail
    IDX="${MAINNET_OFF_HEAP_INDEX:-${MAINNET_LSM_DIR:?set complete mainnet off-heap/LSM index dir}}"
    RUN="$(date -u +%Y%m%dT%H%M%SZ)"

    nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3OrderAudit \
      -PsundaeV3OrderAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-sundae-v3-order-audit.json --require-record-order"

    nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3PoolSpendAudit \
      -PsundaeV3PoolSpendAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-sundae-v3-pool-spend-audit.json --require-non-swap-order --require-after-pool-context"

    nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3PoolSpendAudit \
      -PsundaeV3PoolSpendAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-sundae-v3-pool-spend-record-audit.json --require-order-kind=record --require-after-pool-context"

    nix develop --accept-flake-config -c gradle --no-daemon :bean-index:splashSpectrumConsumedOrderAudit \
      -PsplashSpectrumConsumedOrderAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-splash-spectrum-consumed-orders.json --require-spent-order --require-consumed-tx --require-before-pool-context --require-after-pool-context"
    ```
  - Acceptance: JSON artifacts are archived and the `--require-*` gates pass before any fixture or
    decoder follow-up is assigned. Sundae follow-up requires `order_kinds.record > 0`,
    `order_inputs.non_swap > 0`, after-pool context, and positive targeted missing-kind probes when a
    specific variant is claimed. Do not edit code or claim public coverage in the audit worker.

- [ ] Muesli/GeniusYield real-vector worker, resume-only.
  - Owns: existing Muesli/GeniusYield full-index work only when the mainnet index exists; do not spawn
    duplicate workers for Muesli AMM, Muesli order-book, or GeniusYield order-book.
  - Inputs: complete mainnet off-heap/LSM or db-sync-equivalent source materialized into an index.
  - Command shape:
    ```sh
    nix develop --accept-flake-config -c gradle --no-daemon :bean-index:muesliAmmOneSideDepositAudit \
      -PmuesliAmmOneSideDepositAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-muesli-oneside.json --require-one-side-deposit"

    nix develop --accept-flake-config -c gradle --no-daemon :bean-index:muesliOrderBookAudit \
      -PmuesliOrderBookAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-muesli-orderbook-fullmatch.json --require-spent-order --require-full-match-redeemer"

    nix develop --accept-flake-config -c gradle --no-daemon :bean-index:muesliOrderBookAudit \
      -PmuesliOrderBookAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-muesli-orderbook-cancel.json --require-spent-order --require-cancel-redeemer"

    nix develop --accept-flake-config -c gradle --no-daemon :bean-index:geniusYieldOrderBookAudit \
      -PgeniusYieldOrderBookAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-geniusyield-orderbook-fill.json --require-config --require-order-candidate --require-spent-order --require-fill-redeemer"

    nix develop --accept-flake-config -c gradle --no-daemon :bean-index:geniusYieldOrderBookAudit \
      -PgeniusYieldOrderBookAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-geniusyield-orderbook-cancel.json --require-config --require-order-candidate --require-spent-order --require-cancel-redeemer"
    ```
  - Acceptance: real-vector artifacts are archived with satisfied prerequisite gates before decoder,
    export, or public-coverage follow-ups are assigned.

- [ ] Splash/Spectrum and VyFinance source-authority worker.
  - Owns: authority research reports, source-to-deployed-script mapping evidence, and updates to the
    relevant research docs.
  - Inputs: primary deployed contract source, official validator/hash manifest, audit appendix/hash
    list, signed operator manifest, or equivalent durable authority.
  - Acceptance: exact live credentials map to source/deployed artifacts. Without that evidence, keep
    Splash/Spectrum and VyFinance local-only or provisional and out of public coverage.
  - Splash/Spectrum evidence must cover unresolved `cfmm:v2`, `cfmm:v4`, `stable:v1`, both
    `weighted:v1` credentials, corrected stable refs or explicit exclusion, beacon deployment evidence,
    and order validator/version boundaries. VyFinance needs public contract source with reproducible
    deployed hashes, an audit appendix/hash list, an official static deployed-hash manifest, or a
    signed operator manifest.

- [ ] Final linear-history landing worker.
  - Owns: final clean-status, `master...HEAD`, merge-count, and fast-forward-only landing checks.
  - Inputs: all accepted local/operator commits and evidence already present.
  - Acceptance: clean worktree, `git rev-list --left-right --count master...HEAD` confirms a
    fast-forward shape, `git rev-list --count --merges master..HEAD` is `0`, and landing is by
    fast-forward only.

## Non-Assignable Until Inputs Change

- Do not assign public DEX coverage closure from planning alone.
- Do not assign synthetic fixture-only decoder work unless a real audit identifies a concrete missing
  regression or vector.
- Do not close recurring CNT/CIP-26, deploy/status, mempool, live pending/filled, source-authority, or
  final linear-history gates from read-only validation.
