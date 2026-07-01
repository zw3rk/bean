---
type: Report
title: "CNT/DEX review-fix operator blockers"
---

# CNT/DEX review-fix operator blockers

## Splash/Spectrum bounded audit rerun

The same-transaction predicate is fixed and covered by
`SplashSpectrumConsumedOrderAuditTest`, including a negative fixture where before/after pool context
comes from different consumed transactions.

This host does not have `/srv/bean-index/fg/mainnet-lsm-idx` or
`/srv/bean-index/fg/mainnet-fg.db`, so the bounded/full-index Splash audit cannot be rerun locally.
Any pre-existing Splash audit JSON that lacks `requirements_satisfied`,
`consumed_txs_with_before_and_after_pool_context`, and `requirements_satisfied_tx_id` predates this
predicate fix and must not be used to close the public decoder/backfill gate.

## Full-index audits

Full-index audit closure remains blocked on running the audit commands on the index host with the
complete mainnet off-heap/LSM index. No new public decoder or load claim is made from failed,
timed-out, or pre-fix audit output in this review-fix run.

## Realtime pending/filled proof

Realtime pending/filled proof remains best-effort alpha evidence only. This run did not observe or
archive a new organic pending order plus matching filled event, and no trades were created or
submitted.
