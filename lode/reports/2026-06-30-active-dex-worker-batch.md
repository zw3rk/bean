---
type: Report
title: "Active DEX worker batch - 2026-06-30"
---

# Active DEX worker batch - 2026-06-30

## Branch state

- Branch: `work/cnt-dex-followups`
- Rebased onto local `master` before assigning new work.
- Head at assignment time: `3c65f876e`
- `master...HEAD`: `0 140`
- Merge commits in `master..HEAD`: `0`

## Active assignments

- `Einstein the 4th` (`019f165a-e528-74f2-98c3-6d349aed6484`) owns the bounded SundaeSwap V3
  pool-spend audit tooling slice. The target gap is a dedicated audit CLI or equivalent indexed query
  for remaining non-swap pool-spend variant discovery. This worker may edit only the Sundae
  pool-spend audit/tooling files, focused tests, a Gradle task if needed, and tightly related notes.
- `Sagan the 4th` (`019f165a-ff0d-7153-b0e8-f8366903223d`) is read-only and is auditing the parked
  operator/deploy lanes: WingRiders production coverage, CNT/CIP-26 recurring reload, Worker/static
  deploy evidence, deterministic mainnet mempool/live pending proof, Minswap V2 runtime/package, and
  final landing evidence.
- `Helmholtz the 5th` (`019f165b-3ac3-7af2-8a97-458be4ff8443`) is read-only and is auditing the
  protocol-discovery lanes: MuesliSwap, GeniusYield, Splash/Spectrum, VyFinance, Sundae residual
  fixture gaps, existing audit CLIs, and full-index/source-authority blockers.

## Todo impact

- The new local executable lane is the Sundae pool-spend audit tooling slice. It may reduce the
  documented fixture/tooling gap, but it does not by itself close any missing real mainnet variant,
  public coverage, or production deploy gate.
- `Sagan the 4th` reported no additional bounded local implementation task in the operator/deploy
  lanes. The next useful local actions there are verification-only helper runs and no-secret drift
  checks; acceptance work remains tied to production inputs.
- `Helmholtz the 5th` reported no additional protocol-discovery implementation worker is available
  without a complete mainnet off-heap/LSM index or source-authority evidence. Existing Gradle audit
  tasks already cover Sundae order discovery, Splash/Spectrum consumed-order checks, Muesli AMM/order
  book discovery, and GeniusYield order-book discovery; they remain parked until the index or primary
  source inputs exist.
- The Sundae pool-spend tooling slice was completed locally after the worker was stopped: added
  `SundaeSwapV3PoolSpendAuditMain` and the Gradle task `:bean-index:sundaeV3PoolSpendAudit`. The
  command writes JSON evidence before fail-closed `--require-*` checks and can be used on a complete
  off-heap/LSM index to find non-swap pool-spend order kinds, replacement-pool context, reserve-delta
  classes, and pool-spend redeemer classes.
- Operator lanes remain parked until their named inputs exist: Box B export/input, Box A ClickHouse,
  Cloudflare/Worker deploy credentials, controlled mainnet node/body capture, complete mainnet
  off-heap/LSM index, or primary source-authority evidence.
- Final landing remains parked until all accepted local/operator commits are present and the branch is
  rechecked as clean, rebased/fast-forward-only, and merge-free.
