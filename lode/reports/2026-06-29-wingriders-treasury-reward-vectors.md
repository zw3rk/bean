---
type: Report
title: "WingRiders treasury and reward vectors"
---

# WingRiders treasury and reward vectors

Date: 2026-06-29

## Result

Real mainnet WingRiders ADA/WRT treasury extraction and staking-reward vectors are now pinned as
offline fixtures. The official WingRiders GraphQL response subset is pinned at:

```text
lode/research/dex/oracle-fixtures/wingriders-ada-wrt-treasury-reward-official-2026-06-29.json
```

Endpoint:

```text
https://api.mainnet.wingriders.com/graphql
```

## Fixtures

Treasury extraction:

- request: `eabaeed228b493e76eadcc7884de7d26a2245b06ca3a6741a7cbf4781e5c111a#31`
- old pool: `96c602a371a49aca0f7c9b88198896ef5b58144b317523bbd4c09db045c17afb#0`
- new pool: `0c6de03fd8655e3eaadc4ee14ce9c5acd132a272e16b7479820824326e6badc2#0`
- extracted treasury: `5409925` ADA-side lovelace and `264119820` WRT

The old pool datum carries treasury `5409925`/`264119820`; the new pool datum carries `0`/`0`.
Gross balances drop by the same amounts, so adjusted reserves stay unchanged and no swap is emitted.

Staking reward:

- request: `9b00d88393367c1dd8267cc3c6eff4015a63a1045e7a87106b7a6f7e58428644#11`
- old pool: `b95ee8ff99869c008beffc59f19c78aa0a7e5351ec64fbfe81ea12e285548cf1#0`
- new pool: `063b2bf5f84df33d833c739688d4f1f9246f40801c3a77f385f37d1a360a2d35#0`
- staking reward: `10202066` lovelace

The reward transition keeps WRT and treasury values unchanged while increasing the ADA reserve by the
reward amount. This is a real one-sided reserve movement and still must not reconstruct as a swap.

## Caveat

The official API rows are pinned evidence, not a live test dependency. `poolInteractions` has no
transaction, UTxO, slot, or pagination cursor filter, so these historical rows may age out of live
responses. This closes the committed real treasury/reward fixture gap only; public WingRiders coverage
still requires guarded production backfill/load, Worker/static deploy, `/v1/status` and
`/v1/dex/coverage` `public_row_dexes=WINGRIDERS_V2`, required DEX/CNT label evidence, route evidence,
and dashboard evidence.
