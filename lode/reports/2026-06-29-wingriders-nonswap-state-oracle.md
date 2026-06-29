---
type: Report
title: "WingRiders non-swap state oracle comparison"
---

# WingRiders non-swap oracle comparison

Date: 2026-06-29

## Result

The official WingRiders mainnet GraphQL API provides no-secret interaction and pool-state comparisons
for the committed ADA/WRT add-liquidity and withdraw-liquidity state transitions. The captured
response subset is pinned at
[`wingriders-ada-wrt-nonswap-state-official-2026-06-29.json`](../research/dex/oracle-fixtures/wingriders-ada-wrt-nonswap-state-official-2026-06-29.json).

Endpoint:

```text
https://api.mainnet.wingriders.com/graphql
```

Pool asset:

```text
026a18d04a0c642759bb3d83b12e3344894e5c1c7b2aeb1a2113a570.dec347c549f618e80d97682b5b4c6985256503bbb3f3955831f5679cdb8de72f
```

## Matched fixtures

- Add liquidity: request `c1757c89eecb1fa0380a662c555e96d90b80aaea20e095db4d081bb5ef3ec794#0`
  maps to output transaction `61d685eadf7f52db4602b19c52f3c95ce5797593fa7194b340ee4f21a8d2bc71`.
  The official row reports ADA token A `438940977`, WRT token B `12459280419`, minimum shares
  `2157783266`, and received shares `2163198038`, matching the pinned request and scoop fixtures.
- Withdraw liquidity: request
  `260b6a88ed647e8303739845381f659752e63967f02ac25e69dcea743084b890#0` maps to output transaction
  `1e3937f0cebcae66fe4599a27cd42a8f36fbb629970e1a6471188f07f27a6d3d`. The official row reports
  withdrawn shares `11116688682`, minimum ADA/WRT `2210606103`/`62747756051`, and received ADA/WRT
  `2255720513`/`64028322501`. Local `observed_payout_coin=2257720513` includes the returned
  `2000000` lovelace request oil.

The official pool states after both transitions match the local pool fixtures. As with the swap
oracle comparison, `qtyPoolA` requires the `+3000000` lovelace minimum-value normalization while
`qtyPoolB` and treasury values match directly.

The official state delta from after-add to after-withdraw is `-2255720513` ADA reserve and
`-64028322501` WRT reserve, matching the pinned withdraw-liquidity scoop. Official issued shares move
by `-11116688682`, matching the consumed LP token quantity in the withdraw request.

## Caveats

- `poolInteractions` exposes interaction type/status/limit filters but no transaction, UTxO, slot, or
  pagination cursor. The pinned response was queried with `limit=500` and trimmed to the two exact
  committed fixture refs; do not turn this into a live-query test because the rows may eventually age
  out of the server response.
- `poolState` returns `slot=0` in the response even when a historical slot is supplied in the input.
- This narrows the external comparison gap for the committed add/withdraw fixtures. It does not close
  public WingRiders coverage: real treasury/reward vectors, future comparison rows for those families,
  ClickHouse backfill/load, route evidence, dashboard evidence, and public deploy evidence remain
  separate gates.
