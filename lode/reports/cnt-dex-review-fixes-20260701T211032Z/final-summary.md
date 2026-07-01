---
type: Report
title: "CNT/DEX review fixes final summary"
date: 2026-07-02
---

# CNT/DEX review fixes final summary

Run id: `20260701T211032Z`

Branch: `review-fixes/20260701T211032Z`

## Implemented

- Hardened public mempool recheck and preflight gates to fail closed on empty or malformed body evidence.
- Recomputed the committed operator bundle preflight and recorded the expected `mempool` blocker for empty public `/v1/mempool` evidence.
- Split internal collector/R2 body capture state from public mempool body-backed row acceptance.
- Removed committed raw unconfirmed body payload files from the operator bundle, leaving hashes/status/byte counts.
- Made bounded CNT/DEX exports explicit unseeded diagnostics via `--range-diagnostic`.
- Fixed Splash/Spectrum consumed-order audit acceptance to require before/after pool context on the same consumed transaction.
- Marked the WingRiders immutable DB probe as diagnostic single-block evidence and fail-closed on missing target/non-zero row checks.
- Reconciled Worker UI, lode, and TapTools wording for current public DEX coverage and mempool caveats.

## Verification

- `git diff --check`: pass.
- `bash scripts/lode-check.sh`: pass.
- `bash scripts/lode-index.sh --check`: pass after staging and index refresh.
- `bash scripts/test/public-mempool-recheck-test.sh`: pass.
- `bash scripts/test/cnt-dex-gate-preflight-test.sh`: pass.
- `node --test --experimental-transform-types test/*.test.ts` in `cloud/sentry-api-cf`: pass, 269 tests, 245 passed, 24 skipped.
- Focused `bean-index` Gradle tests were run through `nix develop` and passed for `CntDexExportMainTest`, `SplashSpectrumConsumedOrderAuditTest`, and `WingRidersV2ImmutableDbProbeTest`.

## Blockers

- Local full-index audit reruns are blocked in this workspace because `/srv/bean-index/fg/mainnet-lsm-idx` and `mainnet-fg.db` are absent.
- Realtime pending/filled proof remains best-effort unless a real organic pending-to-filled pair is captured.
- `make sentry-api-cf-test` through `nix develop` was interrupted after waiting in a contended Nix daemon path; the equivalent local Node test command passed.
