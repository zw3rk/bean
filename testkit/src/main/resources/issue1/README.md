# issue#1 fixtures: historical-era GenTx / GenTxId

Two sets, both read through `com.zw3rk.bean.testkit.HistoricalEraFixtures`.

## `upstream-golden/`: upstream-encoded wire bytes

The files are vendored unchanged from `IntersectMBO/ouroboros-consensus` at commit
`0ce94ef215312633d44d049ea1a7e30eb4b3deb6`, bean's pin. They are byte-identical at `817363d62b70691e80dbbc59fddb9c62ed5ee625`.
Licence: Apache-2.0 (the repository's `LICENSE` and `NOTICE`).

| Files | Upstream path |
|---|---|
| `GenTx_*`, `GenTxId_*` | `ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/` |
| `ApplyTxErr_WrongEra*` | `ouroboros-consensus-cardano/golden/cardano/QueryVersion2/CardanoNodeToClientVersion12/` |

The N2C `GenTx_*` / `GenTxId_*` goldens are byte-identical to the N2N ones:
- for every N2C configuration `CardanoNodeToClientVersion12..19` at the pin, which serve N2C V16..V23;
- for `CardanoNodeToClientVersion19` at `817363d62`.

That is checked in the shell with `git show <rev>:<path> | shasum -a 256` over each directory. So one copy covers every
version bean negotiates. The per-era codecs ignore the version (`encodeNodeToClient _ _`).

`ApplyTxErr_WrongEraByron` and `ApplyTxErr_WrongEraShelley` are the upstream `HardForkApplyTxErrWrongEra` encodings,
`encodeEitherMismatch`'s `Left`:
- `ApplyTxErr_WrongEraByron` = `[[1,"Shelley"],[0,"Byron"]]`;
- `ApplyTxErr_WrongEraShelley` = `[[0,"Byron"],[1,"Shelley"]]`.

They are identical at both revisions.

| File | Bytes | sha256 |
|---|---|---|
| `ApplyTxErr_WrongEraByron` | 19 | `db0b7e1431611d06652fa74798465303e2128ffd6090ee78f9fbeb9a7695ff06` |
| `ApplyTxErr_WrongEraShelley` | 19 | `bdcc7be632b8438ad6d58f4e3b0cd629da8244b2be6aa896115ee2c007be2c31` |
| `GenTx_Allegra` | 15 | `02c233a8972a5d7c55db31d7e4c2bc78f4878a15caadf56e94fcb63e1f00aed1` |
| `GenTx_Alonzo` | 16 | `19b031b3b901527b1774e0ad7134c9b77f17a8fd726201574153ba1cbd0391e0` |
| `GenTx_Babbage` | 16 | `351b4adaa2a85f096a5d7d9bb8c273138ead4ba3a5ed720c00e7545b2d4f237f` |
| `GenTx_Byron` | 240 | `5f78ce7b898a8fda94be95e3dcad92b6c90860a4e29334a8759331eaca96274a` |
| `GenTx_Conway` | 19 | `b55e9d34639422a76ead39d8278388a5d478e4d0a8aa876795707057f4038614` |
| `GenTx_Dijkstra` | 18 | `51af7b2e6ed1fe8160884a96cbf0e45e6aef4367ad96d94400687eadc2105923` |
| `GenTx_Mary` | 15 | `210e574f99078e50b5b02d13c68c4ce2067ee161a255a916553d1d5f25b16d48` |
| `GenTx_Shelley` | 25 | `7896a1ec264dda938516569044d52ae37adf14ccd141a572d036c680d1cc211b` |
| `GenTxId_Allegra` | 36 | `bddc79535675e0db2a37ceef8a78b4f7f5c110f8f2d6f85ac869082aed6924b2` |
| `GenTxId_Alonzo` | 36 | `cf9505c3a84b448da4c1846874db95917880c285120206e7740906ebdbdfa09d` |
| `GenTxId_Babbage` | 36 | `9b736920211fd5d9b61ec4375358f8bf09fc19de53bb2ff31b4b4df4706038cd` |
| `GenTxId_Byron` | 38 | `4df3b588def4356a5c799cac031d8a62aac400e95eff2490d8f6fbfff2601ac1` |
| `GenTxId_Conway` | 36 | `ca25a3ad64dae25aaec162f18edcefb110a441b8321a57066844ab2e89445e80` |
| `GenTxId_Dijkstra` | 36 | `ea7a37912cf165ccd8cda490b8bae05ad9f96aeb212b5d85cfc9365c1b861913` |
| `GenTxId_Mary` | 36 | `a6320ec41729a8494cc2165db5a172477831b3e5d2c5037bae7553324cbb1dc9` |
| `GenTxId_Shelley` | 36 | `d486c6c1600cd7db409292796293102c5367cacfd9408fec678ccaf29d9b4bfe` |

## `historical-txs.tsv`: real chain transactions

Each row has a real transaction from a chain block. The columns are `era`, `name`, `label`, `source`, `txid` and `hex`.

**The `hex` column.**
- Shelley-family rows hold the standalone transaction a wallet submits. It is rebuilt from the block's segments, with each part's bytes verbatim:
  - Shelley, Allegra, Mary: `[body, wits, aux/null]`;
  - Alonzo onward: `[body, wits, is_valid, aux/null]`.
- The Byron row holds the `ATxAux [tx, wits]`, the payload of a `k = 0` `MempoolPayload`.

**The `txid` column.**
- Shelley family: Blake2b-256 of the body.
- Byron: Blake2b-256 of the `Tx`.

**Extraction and verification.**
- The rows were extracted with `python3 -I bean-agent-work/claude/issue1/tools/extract_txs.py <block-or-chunk> <label>`.
- The txid rule was checked on whole real chunks with `tools/txid_selfcheck.py`. It counts inputs that spend an output of an earlier transaction in the same chunk, by computed txid:
  - mainnet Byron chunk 00001: 7014 of 13900 inputs;
  - chunk 01285 (Babbage): 426 of 654 inputs.
  - A wrong rule would give zero.

| Label | What it exercises |
|---|---|
| `byron-tx` | a raw Byron tx. It never matches Conway (`WrongEra`). |
| `shelley-payment`, `allegra-payment`, `mary-payment`, `alonzo-payment`, `babbage-producer` | plain historical txs whose bytes are also a Conway tx (matchable) |
| `shelley-update` | a Shelley tx with body key 6 (`update`). Removed in Conway (`Conway/TxBody.hs:259`), so it does not match. |
| `alonzo-update` | an Alonzo tx with body key 6. It does not match. |
| `babbage-empty-collateral` | a mainnet Babbage tx that supplies an empty collateral set (key 13). Conway refuses it (`Conway/TxBody.hs:221-226`), so it does not match. |
| `babbage-producer`, `babbage-spender` | the spender's only input is the producer's output 0. Seeding that output admits the spender under full Conway validation. |
| `conway-payment` | a Conway tx (control) |

sha256 of `historical-txs.tsv`: `4caf736b6c5e8efbf742aec6a452673a55fa4148d3998d23b49b942fc095b19e`.
