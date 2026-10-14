# Upstream header goldens (rc-2026w41)

Vendored unchanged from `IntersectMBO/ouroboros-consensus` at commit
`5cc95f4caf294751318f8637ab2fb60d5de6eb29` (the consensus of Leios `rc-2026w41`),
path `ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/`.
Licence: Apache-2.0 (the repository's `LICENSE` and `NOTICE`: "Copyright 2019-2023 Input
Output Global Inc (IOG), INTERSECT 2023-2024. Licensed under the Apache License, Version
2.0").

| File | Bytes | sha256 |
|---|---|---|
| `CardanoNodeToNodeVersion2/Header_Conway` | 856 | `557650ca8e7d2e3312d0e62199b99b5d1633550b3e29b6be529020f5cf7c4eac` |
| `CardanoNodeToNodeVersion2/Header_Dijkstra` | 894 | `127bbb537d226f77d72560a08294ed0ac1ef6ff50d83e7da317809f189fba963` |

Each file is a node-to-node `Header` of the Cardano block: `[era index, #6.24(header bytes)]`,
Conway (era index 6) with a 10-field `header_body` and Dijkstra (era index 7) with the
12-field Leios `header_body`. Upstream's golden test writes them with the w41 header
encoders (`Cardano/Protocol/Praos/BlockHeader.hs` and `Cardano/Protocol/Leios/BlockHeader.hs`,
cardano-ledger `505fa722`). `Regression_lf4_w41_header_codec` reads them; when the upstream
checkout is present it also checks that these copies equal it.
