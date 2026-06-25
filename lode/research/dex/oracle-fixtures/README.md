---
type: Reference
title: "DEX oracle fixture format"
---

# DEX Oracle Fixture Format

`scripts/dex-pool-differential.sh` compares bean/Kalxas `/v1/dex/pools` output against a
provider-neutral oracle fixture. The fixture is a JSON array with the same normalized fields as the
public endpoint:

```json
[
  {
    "dex": "MINSWAP_V2",
    "pool_id": "pool-id-hex",
    "asset_a": "lovelace",
    "reserve_a": "123",
    "asset_b": "policyhex.assetnamehex",
    "reserve_b": "456",
    "fee_numerator": 30,
    "fee_denominator": 10000
  }
]
```

Rules:
- Do not commit API keys or provider-specific raw responses.
- Record provider, query URL, capture time, and network in the commit message or adjacent report.
- Reserve fields may be JSON numbers or strings; the differential script normalizes them as strings.
- Only add real fixtures after cross-checking the source against the pool UTxO captured for
  `DexGoldenVectorsTest`.
