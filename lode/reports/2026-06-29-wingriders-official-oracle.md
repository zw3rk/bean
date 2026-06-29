---
type: Report
title: "WingRiders official oracle comparison"
---

# WingRiders official oracle comparison

Date: 2026-06-29

## Result

The official WingRiders mainnet GraphQL API provides a no-secret comparison row for the committed
ADA/WRT constant-product swap fixtures. The captured response is pinned at
[`wingriders-ada-wrt-official-2026-06-29.json`](../research/dex/oracle-fixtures/wingriders-ada-wrt-official-2026-06-29.json).

Endpoint:

```text
https://api.mainnet.wingriders.com/graphql
```

Captured at `2026-06-29T05:35:48Z` with pool asset:

```text
026a18d04a0c642759bb3d83b12e3344894e5c1c7b2aeb1a2113a570.dec347c549f618e80d97682b5b4c6985256503bbb3f3955831f5679cdb8de72f
```

## Matched fixtures

- `d9c4bf390966cb6e58834669150e75213250548166623e0a0895092d8e3ea1ab#1`
  maps to applied output transaction
  `8c09b2e42b3e335cefe9fb28682960a0a474b008b538f511ea6db27c58f12c26`.
  The official row reports WRT locked `10077742525`, minimum ADA `208224150`, and swapped ADA
  `219183316`, matching the pinned request and pool-delta fixture.
- `5b3f2eddab7f8fb01ec7973ed5a9b2da3b74d7ee4f22b287db3c26470d81048c#0`
  maps to applied output transaction
  `9ab50ddc1addefa998e89e9961baf26a248e40dc71607f22d0834d377ac0e181`.
  The official row reports ADA locked `559425224`, minimum WRT `24458707820`, and swapped WRT
  `25746008232`, matching the pinned request and pool-delta fixture.

`poolVolumeHistory` for slots `190838711..190840644` matches those two fixtures combined:
`volumeA=559425224`, `volumeB=10077742525`, `outputVolumeA=219183316`, and
`outputVolumeB=25746008232`.

`poolState` at the final fixture slot reports the same WRT reserve and treasury values as the local
pool fixture. It reports `qtyPoolA=42872771403`, which is exactly `3000000` lovelace below the local
on-chain reserve fixture; keep this normalization caveat when comparing future WingRiders API state.

## Caveats

- The official API labels the pool as `poolVersion=V1`; the local decoder remains
  `WINGRIDERS_V2` because the source/deployment family is WingRiders V2.
- This closes the external app/API comparison row for the two committed ADA/WRT swap fixtures. It
  does not close public production coverage: ClickHouse backfill/load, route evidence, dashboard
  evidence, and any future real treasury/reward vectors remain separate gates.
