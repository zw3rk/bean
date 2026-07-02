---
type: Report
title: "CNT/DEX review fixes final summary"
date: 2026-07-02
---

# CNT/DEX review fixes final summary

Run id: `20260701T211032Z`

Branch: `review-fixes/20260701T211032Z`

Paging note: start with
[CNT/DEX review-fix handoff](../../handoff/2026-07-02-cnt-dex.md) when resuming this work.

## Implemented

- Hardened public mempool recheck and preflight gates to fail closed on empty or malformed body evidence.
- Recomputed the committed operator bundle preflight and recorded the expected `mempool` blocker for empty public `/v1/mempool` evidence.
- Split internal collector/R2 body capture state from public mempool body-backed row acceptance.
- Removed committed raw unconfirmed body payload files from the operator bundle, leaving hashes/status/byte counts.
- Made bounded CNT/DEX exports explicit unseeded diagnostics via `--range-diagnostic`.
- Fixed Splash/Spectrum consumed-order audit acceptance to require before/after pool context on the same consumed transaction.
- Marked the WingRiders immutable DB probe as diagnostic single-block evidence and fail-closed on missing target/non-zero row checks.
- Reconciled Worker UI, lode, and TapTools wording for current public DEX coverage and mempool caveats.
- Added a sequential full-index audit wrapper and archived the remote rerun from `idx.kalxas.com` in
  `full-index-rerun-a5dd466b9/`.
- Archived a current read-only public API snapshot showing public DEX rows are exactly
  `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2`, with Danogo only in `next_decoders`.
- Archived two read-only realtime SSE captures. The clean-status supplemental capture exited `0`
  after `2026-07-01T23:54:01Z` to `2026-07-02T00:12:28Z`, captured 7,328,978 bytes, and observed no
  `pending_order` frames.

## Verification

- `git diff --check`: pass.
- `bash scripts/lode-check.sh`: pass.
- `bash scripts/lode-index.sh --check`: pass after staging and index refresh.
- `bash scripts/test/public-mempool-recheck-test.sh`: pass.
- `bash scripts/test/cnt-dex-gate-preflight-test.sh`: pass.
- `bash scripts/test/cnt-dex-full-index-audit-test.sh`: pass.
- `node --test --experimental-transform-types test/*.test.ts` in `cloud/sentry-api-cf`: pass, 269 tests, 245 passed, 24 skipped.
- Focused `bean-index` Gradle tests were run through `nix develop` and passed for `CntDexExportMainTest`, `SplashSpectrumConsumedOrderAuditTest`, and `WingRidersV2ImmutableDbProbeTest`.
- Focused full-index audit status tests were run through `nix develop` and passed for
  `MuesliSwapOrderBookAuditTest`, `MuesliSwapAmmOneSideDepositAuditTest`,
  `GeniusYieldOrderBookAuditTest`, and `SplashSpectrumConsumedOrderAuditTest`.
- Remote full-index rerun `full-index-rerun-a5dd466b9/` finished all four archived commands with
  status `0`; each JSON has `status=complete`.

## Blockers

- Full-index artifacts are now complete, but protocol coverage remains blocked for MuesliSwap
  order-book, MuesliSwap AMM one-side deposit, and GeniusYield because the rerun found no accepted
  fill/cancel/one-side vectors for those lanes. Splash/Spectrum has one same-transaction consumed
  order proof:
  `288aec8730058f84820497aa8647018031c8f06fb182260ec950b08a309dc13d`.
- Realtime pending/filled proof remains best-effort/WARN: the review-fix captures observed no organic
  pending-to-filled pair.
- `make sentry-api-cf-test` through `nix develop` was interrupted after waiting in a contended Nix daemon path; the equivalent local Node test command passed.
