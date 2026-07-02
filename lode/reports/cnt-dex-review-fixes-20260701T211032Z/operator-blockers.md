---
type: Report
title: "CNT/DEX review-fix operator blockers"
---

# CNT/DEX review-fix operator blockers

## Splash/Spectrum audit rerun

The same-transaction predicate is fixed and covered by
`SplashSpectrumConsumedOrderAuditTest`, including a negative fixture where before/after pool context
comes from different consumed transactions.

The fixed audit was rerun on `idx.kalxas.com` from source commit `a5dd466b9` against
`/srv/bean-index/fg/mainnet-lsm-idx`. The archived artifact
`full-index-rerun-a5dd466b9/splash-spectrum-consumed-order.json` completed with
`requirements_satisfied=true`,
`pool_context.consumed_txs_with_before_and_after_pool_context=1`, and
`pool_context.requirements_satisfied_tx_id`
`288aec8730058f84820497aa8647018031c8f06fb182260ec950b08a309dc13d`.

This is accepted as the same-transaction real-vector proof for the audit predicate. It is not a
public Splash/Spectrum decoder/backfill/load claim; public coverage is still blocked on source or
accepted inferred deployed-script policy, broader vectors, registered decoders, ClickHouse load,
Worker/static deploy, route evidence, labels, and UI evidence.

## Full-index audits

The review-fix full-index rerun completed all four archived audit commands with status `0` and final
JSON `status=complete`; see `full-index-rerun-a5dd466b9/audit-matrix.tsv`.

- MuesliSwap order-book remains blocked: `orders=486539`, `spent=483027`,
  `full_match=0`, `cancel=0`, `malformed=483027`.
- MuesliSwap AMM one-side deposit remains blocked: `batch_orders=26456`, `spent=26395`,
  `one_side_deposit=0`, `malformed=26456`.
- GeniusYield order-book remains blocked: `configs=3`, `references=289`, `orders=0`,
  `fill=0`, `cancel=0`.
- Splash/Spectrum consumed-order same-transaction predicate is satisfied by one concrete tx id named
  above.

No new public decoder or load claim is made from the blocked or zero-vector audit output in this
review-fix run.

## Realtime pending/filled proof

Realtime pending/filled proof remains best-effort alpha evidence only. This run did not observe or
archive a new organic pending order plus matching filled event, and no trades were created or
submitted.
