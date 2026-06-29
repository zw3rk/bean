---
type: Report
title: "Public drift and source refresh - 2026-06-30"
---

# Public drift and source refresh - 2026-06-30

Scope: archive a no-secret refresh across the recurring public DEX/CNT, mempool, and
source-authority gates while the production/full-index/source inputs remain parked. This is drift
evidence only; it does not close WingRiders production coverage, recurring CNT/CIP-26 reload,
Worker/static deploy evidence, deterministic mainnet mempool capture, live pending/filled proof,
full-index protocol audits, Splash/Spectrum authority, VyFinance authority, or final landing.

Run id: `20260629T230557Z`

Commands:

```sh
bash scripts/public-dex-cnt-recheck.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --run-id=20260629T230557Z

bash scripts/public-mempool-recheck.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --run-id=20260629T230557Z

bash scripts/source-authority-recheck.sh \
  --run-id=20260629T230557Z
```

Archived evidence:

- [`public-dex-cnt-recheck-20260629T230557Z/`](public-dex-cnt-recheck-20260629T230557Z/)
- [`public-mempool-recheck-20260629T230557Z/`](public-mempool-recheck-20260629T230557Z/)
- [`source-authority-recheck-20260629T230557Z/`](source-authority-recheck-20260629T230557Z/)

## Public DEX/CNT

Public Worker status remains:

- `worker_version=0.1.0+220462deb1f7`
- `git_sha=220462deb1f71741458cdcc3059b05b0a7d7da18`
- `deployed_at=2026-06-29T13:12:20Z`

DEX coverage remains:

- `implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2`
- `public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`

The public route and label checks still pass for the current public set:

- CNT sample: `rows=100`, `cip26_rows=80`
- DEX global trades: `rows=5`
- DEX order-detail trades: `rows=3`
- HOSKY top-CNT proof: `label=HOSKY`, `ticker=HOSKY`, `holders=153340`
- DEX label audit: `pools=200`, `pairs=200`, `volume=100`, `trades=5754`,
  `labels=30216`, `shortened_raw_fallbacks=25`
- CNT label audit: `tokens=100`, `detail_rows=25`, `registry_rows=102`, `labels=125`,
  `shortened_raw_fallbacks=0`

This keeps WingRiders in the implemented-only state until the guarded production export/load,
ClickHouse promotion, public `--require-dex=WINGRIDERS_V2` evidence, and dashboard evidence exist.

## Public Mempool

The public mainnet mempool route remains reachable but empty:

- `capture_at=2026-06-29T23:06:04Z`
- `row_count=0`
- `body_rows=0`
- `id_only_rows=0`

This does not close deterministic mainnet mempool capture or live pending/filled proof. Those still
need controlled-node inbound traffic, body bytes/digests, public body availability, stream frames,
one decoded pending order, one consumed-output filled event, and browser replacement evidence.

## Source Authority

The source-authority refresh completed and did not provide a new primary authority artifact.

Stable items compared with `source-authority-recheck-20260629T210000Z`:

- `spectrum-settings.sha256` stayed
  `c1368ac76db49a769626ec6f9d9029f6d1f651c3f344266da5950c12d400b64c`
- `vyfi-lp.sha256` stayed
  `9ee90a30d530925bd5cc09e037f884aac43673cb844a27f27cbbde4e2c5f2a30`
- `vyfi-dex-doc.sha256` stayed
  `52a8daf5d3662f3802b1bbd66b47fafa577f5170ac493e3207e214d6ea445b54`
- Splash source heads, Protocol SDK head, and Spectrum contract repo head had no diff from the
  previous refresh.

The Splash pools overview bytes changed from the previous refresh, but the summary remains
`row_count=1217` with the same family counts:

- `cfmm:v1=18`
- `cfmm:v2=76`
- `cfmm:v4=56`
- `cfmm:v5=782`
- `cfmm:v6=224`
- `stable:v1=1`
- `weighted:v1=35`
- `weighted:v2=25`

VyFinance still only provides mutable app/API-style rows in this refresh:

- `app_version=1.0.159`
- `/lp` summary: `row_count=307`, first pair `ADA/USDA`
- docs keyword scan only matched generic `contract` and `source` terms, not a deployed hash manifest

Splash/Spectrum and VyFinance remain blocked until primary deployed-source/hash evidence, an official
static deployed-hash list, audit appendix/hash list, or signed operator manifest exists.

## Result

No new production gate closed and no new local implementation task became cleanly actionable from
this refresh. The next executable work remains the parked worker lanes in
[Next parallel DEX/CNT worker batch](2026-06-30-next-parallel-dex-cnt-batch.md).
