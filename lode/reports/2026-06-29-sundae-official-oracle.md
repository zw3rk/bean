---
type: Report
title: "SundaeSwap official oracle comparison"
---

# SundaeSwap official oracle comparison

Date: 2026-06-29

## Result

The official SundaeSwap GraphQL API provides a no-secret comparison row for the committed
ADA/RobertKennedy V3 pool fixture and the consumed swap-order output. The captured response is
pinned at
[`sundae-robertkennedy-official-2026-06-29.json`](../research/dex/oracle-fixtures/sundae-robertkennedy-official-2026-06-29.json).

Endpoint:

```text
https://api.sundae.fi/graphql
```

Captured at `2026-06-29T05:55:54Z` with pool id:

```text
c330233b694b8729a4bf95c796aaad91603a4fa0498bb90e68547c0f
```

## Matched fixtures

- The official pool row reports `version=V3`, bid fee `100/10000`, ask fee `30/10000`, ADA reserve
  `3025`, and RobertKennedy reserve `20405`. These match
  `ada-robertkennedy-asymmetric.properties`.
- The official asset metadata reports the RobertKennedy policy
  `86166251bee577f98171f8a067a0b7807a9a73c5a78d26076609ccc1`, asset name
  `526f626572744b656e6e656479`, and ticker/name `RobertKennedy`.
- `transactionOutput` maps order output
  `8eeea4ec79d9a7c8386d42a06f2e4a21b33030d9a5d141d146df136e08084adf#0` to spent transaction
  `8b4803f201b476db32e5a665d390f530f39a6bcb6272c1aebf797d11ced36e20`, matching the pinned scoop
  fixture.

## Caveats

- `pools.byId.current` is a current-state API row, not an arbitrary historical-state lookup. Keep the
  pinned JSON as the comparison input for tests.
- The API `protocolFees` field in this response is `0`; the on-chain Sundae V3 pool datum field
  `protocol_fees` is still used by the local decoder to derive ADA reserve from the UTxO coin value.
- This closes a bounded official app/API comparison for the current pool row and order-spend link. It
  does not close the remaining historical decoded gross-output oracle row, non-swap pool-spend
  fixtures, `Record` order datum, pending-mempool proof, or any recurring production reload evidence.
