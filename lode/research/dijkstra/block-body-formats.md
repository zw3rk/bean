---
type: Research
title: "Dijkstra block-body: two wire formats, two body hashes"
---

# Dijkstra block-body — two wire formats, two body hashes

> **The one fact to remember.** "Dijkstra era" currently denotes **two different
> block-body wire formats with two different `block_body_hash` constructions.** A
> follower/forger that conflates them will reject (or forge) the wrong body hash —
> the single highest-risk consensus detail of the Conway→Dijkstra work
> ([dijkstra-hardfork.md](../../plan/dijkstra-hardfork.md) §6). This note pins both,
> grounded in upstream, so the distinction is explicit and auditable.

> **Update (2026-07-20).** The non-segregated "flat" hash below has a further, **empirically
> verified** subtlety the CDDL does not pin: the preimage's `transactions` array must be
> **definite-length**, though the wire embeds it **indefinite-length** — a one-byte split that
> partially forked the live magic-164 net. See
> [nonsegregated-bodyhash.md](nonsegregated-bodyhash.md) (the block-67555 evidence + the shared
> produce/verify serializer). It also confirms the live body is **4-field** (`[invalid, txs,
> leios_cert, peras]`), not the 3-field shape sketched below.

## The two formats

| | **Leios-prototype ranking block** | **Frozen-CDDL Dijkstra (CIP-176)** |
|---|---|---|
| Where | the live Leios testnet prototype (`leios-node.play.dev.cardano.org`), `cardano-ledger@leios-prototype` | upstream `cardano-ledger` **master** (`eras/dijkstra/…`) — the M7 mainnet hard-fork target |
| Block | `[8, [praos_header, **6 segregated segments**]]` | `[header, block_body]` |
| Body | segregated: `tx_bodies, tx_witness_sets, auxiliary_data_set, invalid_transactions, leios_cert, peras_cert` (6 parallel arrays) | **non-segregated**: `block_body = [invalid_transactions/nil, [* transaction], peras_certificate]`, each `transaction = [body, witness_set, aux/nil]` |
| Body hash | **merkle-of-segments**: `Blake2b256( ‖ Blake2b256(segmentᵢ) )` over the 6 segments | **flat**: `Blake2b256(serialize(block_body))` — one hash of the whole serialized 3-element array |
| In bean | `consensus/.../leios/DijkstraBlock` (on the Leios/Dijkstra feature branches) via `SegwitBlock.computedBodyHash()` | `consensus/.../NonSegregatedBlockBody` (this work) |

Both are "Dijkstra" (HFC block arm **8**, telescope index **7**, protocol major
**12**) — the *era identity* is identical (see `network-protocols/.../era/Era.java`
and `EraTest`). They diverge only in **how the body is laid out and hashed**. The
Leios prototype kept the Conway-style segregated/merkle body so the existing
machinery (`SegwitBlock`) could be reused on the testnet quickly; mainnet Dijkstra
adopts CIP-176's non-segregated body, which forces a different hash.

## Upstream grounding (cardano-ledger master, fetched 2026-06-27)

`eras/dijkstra/impl/cddl/data/dijkstra.cddl`:

```cddl
block      = [header, block_body]
block_body =
  [ invalid_transactions : invalid_transactions / nil
  , transactions         : [* transaction]
  , peras_certificate    : peras_certificate
  ]
transaction = [transaction_body, transaction_witness_set, auxiliary_data / nil]

; tx body novelties (separate ledger-dijkstra work stream; NOT needed for the body hash):
;   key 14 guards, key 23 sub_transactions, key 25 direct_deposits, key 26 account_balance_intervals
redeemer_tag = 0 / 1 / 2 / 3 / 4 / 5 / 6 ; 6 = guarding
major_protocol_version = 0 .. 13

block_body_hash : hash32       ; merkle triple root   <-- STALE COMMENT, see below
```

`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs`:

```haskell
hashBlockBody (MkDijkstraBlockBody m) = extractHash $ getMemoBytesHash m

-- EncCBOR instance serializes the body as a 3-element array:
encCBOR (DijkstraBlockBodyRaw txs perasCert) =
  encodeListLen 3
    <> encodeNullStrictMaybe encCBOR invalidIndices
    <> encCBOR txs
    <> encodeNullStrictMaybe encCBOR perasCert
```

`getMemoBytesHash` hashes the **MemoBytes-memoized original serialization** of that
3-element array. So `hashBlockBody = Blake2b256(serialize([invalid, txs, peras]))` —
a single flat hash, **not** a merkle composition.

### The stale CDDL comment is a trap

The CDDL still carries the inline comment `block_body_hash : hash32 ; merkle triple
root`. That **predates** the non-segregated reshaping and describes the *old*
(Conway-style) construction. **Do not implement to the comment** — implement to
`hashBlockBody`. The plan already flagged this ([dijkstra-hardfork.md](../../plan/dijkstra-hardfork.md) §6);
this note records the verbatim upstream proof.

## What landed here (master), and why only this piece

`consensus/.../NonSegregatedBlockBody` — a **tx-body-agnostic** primitive that:

- `decode(block_body)` — parses the 3-element non-segregated body, preserving the
  original serialized bytes and each transaction / optional field as **raw CBOR**
  (CBOR-in-CBOR discipline: the hash is over the original bytes, never a re-encode).
- `bodyHash()` — `Blake2b256(rawBody)`, the flat CIP-176 construction above.
- `assemble(invalid, txs, peras)` — the inverse (forge path); splices parts
  verbatim so a round-trip reproduces the same hash.

It is deliberately **independent of the in-flux Dijkstra tx-body** (guards /
sub_transactions / direct_deposits / account_balance_intervals — the
`ledger-dijkstra` work stream). The body **framing** (`[invalid, [*tx], peras]`)
and the **flat-hash** construction are the stable parts of the spec; the tx-body
*interior* is the moving target that the freeze discipline
([dijkstra-hardfork.md](../../plan/dijkstra-hardfork.md) §7) says to gate. By
hashing the body's own serialized bytes and keeping txs opaque, this primitive is
correct now and stays correct across tx-body churn.

Tests are **hand-computable goldens** (the empty body `[nil, [], nil]` is CBOR
`0x83 f6 80 f6`, so its body hash is exactly `Blake2b256(83 f6 80 f6)`), per the
project's "synthetic ground truth" preference — no external oracle needed for this
unit. A pinned real-Dijkstra-block golden (mainnet/devnet, when one exists at the
frozen format) is the residual cross-check to add later.

## Open / next (not claimed here)

- **Wire the non-segregated arm into the follow path** (`network-protocols`
  `BlockView.decode` era-dispatch + `NodeFollower`) once the CDDL is frozen — M7.1.
- **Forge** a frozen-format Dijkstra block (`consensus` `BlockForge`/`ForgeLoop`)
  — M7.3; this primitive's `assemble` + `bodyHash` is the body half of that.
- **Dijkstra pparams keys 34–37** (refScript repricing) — no decoder anywhere yet.
- **`GetCurrentEra` dynamic / real multi-era era-history** (N2C) — M7.4.

The Leios-prototype segregated path (the feature branches) and this frozen-format
non-segregated path are **complementary, not competing**: the prototype follows the
testnet today; this is the mainnet hard-fork shape. Bean will ultimately need both
arms registered, dispatched by which body shape the wire actually carries.
```
