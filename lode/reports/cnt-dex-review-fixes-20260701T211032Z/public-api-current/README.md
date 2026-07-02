---
type: Report
title: "CNT/DEX review-fix public API snapshot"
---

# CNT/DEX Review-Fix Public API Snapshot

Captured read-only from `https://sentry-api.kalxas.com` during the review-fix landing check.

- `dex-coverage.json` is `/v1/dex/coverage?network=mainnet`.
- `status.json` is `/v1/status`.
- `coverage-summary.tsv` extracts `network`, `public_row_dexes`, `implemented_dexes`, and
  `next_decoders`.

The captured public row set is
`MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2`. Danogo is present only in
`next_decoders` as `DANOGO_BOND_DEX`, not as public coverage.
