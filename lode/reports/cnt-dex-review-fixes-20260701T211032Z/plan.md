---
type: Report
title: "CNT/DEX review-fix execution plan - 2026-07-01T21:10:32Z"
---

# CNT/DEX review-fix execution plan - 2026-07-01T21:10:32Z

Scope: fix review defects before advancing broader CNT/DEX work. The first pass is fail-closed gate
hardening and evidence-state reconciliation; larger index/audit/operator tracks remain blocked unless
their required artifacts are available in this run.

## Ordered work

1. Capture baseline on branch `review-fixes/20260701T211032Z` from `f1c79fc82`.
2. Harden `scripts/public-mempool-recheck.sh` and `scripts/cnt-dex-gate-preflight.sh` so mempool body
   evidence cannot pass on empty JSON, loose metric names, short tx ids, or missing body hashes.
3. Add focused shell regressions for the fail-open cases and preserve a positive fixture.
4. Re-run preflight against committed/local evidence and update lode state to distinguish internal
   collector/R2 body capture from public `/v1/mempool` body-backed row evidence.
5. Harden bounded `CntDexExportMain` block-range semantics so unseeded ranges are explicit DEX-only
   diagnostics and cannot be used as CNT or production-load evidence.
6. Fix Splash/Spectrum consumed-order audit semantics so before/after pool context must belong to the
   same consumed-order transaction.
7. Reconcile Worker UI, lode, and TapTools wording for current public DEX coverage and mempool status.
8. Run focused verification and record final gate outputs in this report.

## Out of scope unless evidence is available

- Full-index protocol audits on `idx.kalxas.com`.
- Long-running realtime pending/filled capture.
- Danogo chain discovery.
- Fast-forward merge to `master`.
