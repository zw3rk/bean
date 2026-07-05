---
type: Report
title: "Pending-Order Production Evidence Checklist"
---

# Pending-Order Production Evidence Checklist

Run id: 20260629T181421Z
Evidence directory: `lode/reports/pending-order-local-20260629T181421Z`
Generated at: 2026-06-29T18:14:31Z
Local fixture network: mainnet
Pending tx id: c960645440442ae7bd910d0234378631b246f8eb700a3bc18c73dee1b9f6ae47
Spending tx id: e77e39acb2e61f07dbaf9fb7333331929d4902abd9d76e11733825bedc6d4c22

This bundle proves local evidence readiness only. It does not close the production gates below. Source
refresh, 2026-07-05: the original generated artifact captured a host-local branch path; this copy is
repo-relative and remains historical evidence, not a current production claim.

## Local Readiness

- [x] Captured body bytes, SHA-256 digests, and UTC timestamps validated against body artifacts and coordinator fetches.
- [x] Body-route evidence validated with successful GET /v1/bodies/mainnet/tx/<tx_id> fetches.
- [x] pending_order stream frames validated against pending-order posts.
- [x] Decoded pending and filled order intents validated.
- [x] Minswap V2 cached pool-pair resolver path validated with a decoded local pending intent.
- [x] Consumed-output filled reconciliation validated: spending tx consumes the pending order output.
- [x] Browser/UI replay validated through cloud/sentry-api-cf/test/pending-order-evidence-replay.test.ts; see browser-ui-replay.log.

## Production Mainnet Gates

- [ ] Deterministic mainnet body-capture proof from a controlled mainnet cardano-node peered to the sentry inbound port.
- [ ] Captured production body bytes, SHA-256 digests, and UTC timestamps archived for the pending and spending transactions.
- [ ] Production body-route evidence archived for GET /v1/bodies/mainnet/tx/<tx_id> with status, byte count, digest, and fetched_at.
- [ ] Live mainnet pending_order stream frames archived for the pending and filled events.
- [ ] Live mainnet decoded pending order archived with dex, tx_id, output_index, coin, and intent fields.
- [ ] Live mainnet consumed-output filled reconciliation archived: filled event tied to the tx that spends the pending order output.
- [ ] Browser/UI proof archived for mainnet showing the pending/filled overlay, decoded intent, body captured state, and timestamps.
- [ ] Live pending/filled proof for a real mainnet DEX order captured end-to-end.
