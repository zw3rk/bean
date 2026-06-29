---
type: Report
title: "CNT/DEX continuation audit and lode index gate - 2026-06-29"
---

# CNT/DEX continuation audit and lode index gate - 2026-06-29

Scope: continuation audit for the remaining items in
`lode/plan/bean-cnt-dex-analytics.md` and `lode/plan/sentry-observatory-ui-polish.md`.

## Parallel Audit Result

- `Kepler the 4th` audited the UI polish plan and found no unchecked item that is already safely
  checkable as docs-only and no bounded local UI/API implementation or regression-test task. The
  unchecked UI items remain future public DEX coverage, future deploy/reload evidence, recurring
  label/CIP-26 health, live mainnet mempool and pending/filled proof, or linear landing gates.
- `Ptolemy the 4th` audited the protocol-specific analytics items and found no genuinely local
  protocol implementation task under the current constraints: no production access, no complete
  mainnet index, no controlled node, and no primary upstream authority. Remaining Sundae, WingRiders,
  MuesliSwap, GeniusYield, Splash/Spectrum, and VyFinance items require real vectors, full-index
  scans, production backfill/load evidence, or primary source authority.
- `Averroes the 4th` audited recurring evidence/tooling gates and found one bounded local
  improvement: `docs-check` did not verify generated lode index freshness even though
  `scripts/lode-index.sh` mutates `lode/README.md` and `lode/**/index.md`.

## Local Implementation

- `scripts/lode-index.sh --check` now renders generated index content to temporary files and compares
  it with the worktree without modifying files.
- `make docs-check` now runs the lode link/OKF check and the generated-index freshness check.
- `make lint` now includes `scripts/test/lode-index-check-test.sh`.
- `scripts/test/lode-index-check-test.sh` uses a temporary git repository to prove fresh indexes pass,
  stale generated README content fails without being rewritten, stale per-directory index content
  fails without being rewritten, and `scripts/lode-index.sh` can refresh both back to a passing state.
- Existing generated index drift was refreshed after the new gate exposed it.

## Verification

- `bash scripts/test/lode-index-check-test.sh`
- `nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test --tests com.zw3rk.bean.index.dex.SundaeSwapV3OrderAuditTest --tests com.zw3rk.bean.index.dex.MuesliSwapAmmOneSideDepositAuditTest --tests com.zw3rk.bean.index.dex.MuesliSwapOrderBookAuditTest --tests com.zw3rk.bean.index.dex.GeniusYieldOrderBookAuditTest --tests com.zw3rk.bean.index.dex.SplashSpectrumConsumedOrderAuditTest`

This closes only the local lode generated-index freshness gap. It does not close any DEX public
coverage, CNT/CIP-26 reload, mempool, full-index, upstream-authority, or linear-landing gate.
