---
type: Report
title: "MuesliSwap AMM OneSideDeposit bounded search"
---

# MuesliSwap AMM OneSideDeposit bounded search

Date: 2026-06-28
Scope: bounded read-only search for a real MuesliSwap AMM `OneSideDeposit` batch-order vector after
the `Withdraw` and `Deposit` non-swap vectors were pinned. This report does not close the
`OneSideDeposit` todo; it records the searched window and next search strategy.

## Source

Identifiers:

- AMM batch-order address:
  `addr1w9e7m6yn74r7m0f9mf548ldr8j4v6q05gprey2lhch8tj5gsvyte9`
- AMM batch-order payment credential:
  `73ede893f547edbd25da6953fda33caacd01f44047922bf7c5ceb951`

Koios endpoint schema was read from `https://api.koios.rest/koiosapi.yaml`; `/address_txs` and
`/credential_txs` are POST RPC endpoints with `_addresses` or `_payment_credentials`, optional
`_after_block_height`, and no offset/before parameter in the published request schema.

Current UTxO search:

```sh
curl -fsS -X POST 'https://api.koios.rest/api/v1/address_info' \
  -H 'content-type: application/json' \
  -d '{"_addresses":["<batch-order-address>"]}'

curl -fsS -X POST 'https://api.koios.rest/api/v1/datum_info' \
  -H 'content-type: application/json' \
  -d '{"_datum_hashes":["<datum-hashes-from-current-utxos>"]}'
```

Recent consumed-order search:

```sh
curl -fsS -X POST 'https://api.koios.rest/api/v1/address_txs' \
  -H 'content-type: application/json' \
  -d '{"_addresses":["<batch-order-address>"]}'

curl -fsS -X POST 'https://api.koios.rest/api/v1/tx_utxos' \
  -H 'content-type: application/json' \
  -d '{"_tx_hashes":["<20 tx hashes per batch>"]}'

curl -fsS -X POST 'https://api.koios.rest/api/v1/utxo_info' \
  -H 'content-type: application/json' \
  -d '{"_utxo_refs":["<20 consumed batch-order refs per batch>"],"_extended":true}'

curl -fsS -X POST 'https://api.koios.rest/api/v1/datum_info' \
  -H 'content-type: application/json' \
  -d '{"_datum_hashes":["<50 unique consumed datum hashes per batch>"]}'
```

Classification rule: MuesliSwap AMM `OrderDatum` field `3` is `odStep`. Pinned source and fixtures
map `odStep.constructor=0` to `Deposit`, `1` to `Withdraw`, and leave `2` as the expected
`OneSideDeposit` constructor.

## Result

Current live batch-order UTxOs:

- `address_info` returned `61` UTxOs.
- `datum_info` resolved `60` datum hashes.
- Constructor distribution among resolved live datums:
  - `0` / `Deposit`: `3`
  - `1` / `Withdraw`: `57`
  - `2` / `OneSideDeposit`: `0`

Recent consumed batch-order window:

- `address_txs` returned the newest `1000` transactions touching the batch-order address.
- Returned block range: newest block `13,596,697`, oldest block `11,808,672`.
- `tx_utxos` over those transactions found `500` consumed batch-order inputs.
- `utxo_info` resolved all `500` consumed refs.
- `datum_info` resolved `485` unique datum hashes for those refs; duplicate hashes covered all `500`
  refs.
- Constructor distribution among the `500` consumed refs:
  - `0` / `Deposit`: `162`
  - `1` / `Withdraw`: `338`
  - `2` / `OneSideDeposit`: `0`

Pool-touching consumed-order subset:

- A parallel cross-check filtered the same newest `1000` transaction window to spends that both
  consumed a batch-order input and touched the AMM pool address.
- That subset contained `141` pool-touching consumed batch-order refs from `499` transactions that
  spent at least one batch-order input.
- `utxo_info` resolved all `141` pool-touching refs.
- `datum_info` resolved `138` unique datum hashes, covering all `141` refs.
- Constructor distribution among the `141` pool-touching consumed refs:
  - `0` / `Deposit`: `25`
  - `1` / `Withdraw`: `116`
  - `2` / `OneSideDeposit`: `0`

No real `OneSideDeposit` candidate was found in this bounded Koios pass.

## Next Search Strategy

The public Koios `/address_txs` RPC exposes an `_after_block_height` lower bound but no published
offset or upper-bound/before parameter. In this pass, `_after_block_height=0` returned the same latest
1000-window shape, `_after_block_height=11808672` returned no rows, and a `Range: 1000-1999` header
returned an empty result. The newest 1000 transactions therefore did not let this client page older
than block `11,808,672`.

Next attempts should use one of:

- a local mainnet ImmutableDB plus off-heap/LSM index to stream historical matches by the batch-order
  payment credential and inspect all spent order datums;
- a Koios/dbsync mirror with SQL or a paginated history endpoint that can query older windows;
- a live/current `OneSideDeposit` UTxO if one appears, then monitor or resolve its spending
  transaction before pinning the vector.

Keep MuesliSwap AMM public registration blocked until a real `OneSideDeposit` vector,
oracle/app comparison, production backfill/load, coverage-route evidence, and dashboard evidence are
complete. Later 2026-06-28 local hardening closed the previously open malformed/wrong-address,
spoofed batch-order, and system-asset negative fixtures; this report's searched window still found no
real `OneSideDeposit`.
