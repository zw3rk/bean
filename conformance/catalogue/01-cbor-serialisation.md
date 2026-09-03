# cardano-bean conformance catalogue — CBOR / binary serialisation and hashing

Source of truth: `/Users/angerman/Projects/iohk/cardano-ledger` @ `a8202cd7f36e7be1029a581c21c75ed85ecabc55`
(plus `/Users/angerman/Projects/iohk/ouroboros-consensus` @ `0ce94ef215312633d44d049ea1a7e30eb4b3deb6` where noted).

All file paths below are absolute. Line numbers refer to the commit above.

## Orientation: the "Version" that drives every conditional

`Version` is the **major protocol version**, range `[MinVersion=0, MaxVersion=13]`
(`.../libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Version.hs:57-70`).
Era → `ProtVerLow`/`ProtVerHigh`
(`.../libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:84-141`):

| Era | ProtVerLow | ProtVerHigh |
|---|---|---|
| Byron | 0 | 1 |
| Shelley | 2 | (2) |
| Allegra | 3 | (3) |
| Mary | 4 | (4) |
| Alonzo | 5 | 6 |
| Babbage | 7 | 8 |
| Conway | 9 | 11 |
| Dijkstra | 12 | 12 |

The three pivot versions that matter most are **2** (Byron→Shelley), **9** (Conway) and
**12** (Dijkstra). A Java implementation must thread a `version` through *every* encode and
decode call; there is no version-free codec.

---

### CBOR-01: The 23-element threshold flips definite ↔ indefinite framing
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras ≥ Shelley (PV ≥ 2), every `Set`, `Map`, `Seq`, `StrictSeq`, `[a]`, `VMap`
- **Behaviour**: The encoder emits a **definite**-length header when the container has
  `<= 23` elements and an **indefinite**-length header (`0x9F…0xFF` / `0xBF…0xFF`) when it has
  `>= 24`. The constant is `lengthThreshold = 23`, chosen because 24+ needs a 2-byte head so
  indefinite is one byte cheaper.
- **Naive-implementation trap**: Emitting definite-length always (the "obviously canonical"
  choice), or indefinite always. Either produces different bytes for containers of 24+
  elements, which changes every hash computed over those bytes (block body segments, TxBody
  MemoBytes, script integrity).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:433-443`
  ```haskell
  variableMapLenEncoding :: Int -> Encoding -> Encoding
  variableMapLenEncoding len contents =
    if len <= lengthThreshold
      then exactMapLenEncoding len contents
      else encodeMapLenIndef <> contents <> encodeBreak

  lengthThreshold :: Int
  lengthThreshold = 23
  ```
  and `.../Encoder.hs:458-468` (`variableListLenEncoding`).
- **Consequence if wrong**: hash mismatch → block rejected / chain divergence when forging.
- **Test vector**: 24 distinct `TxIn`s in TxBody field 0 must encode as
  `d9 0102 9f <24 items> ff` at PV≥9; 23 of them as `d9 0102 97 <23 items>`.
  Ground truth: `cabal repl cardano-ledger-binary` then
  `serialize' (natVersion @9) (Set.fromList [1..24 :: Int])` (expect `d9 0102 9f …ff`) vs
  `serialize' (natVersion @9) (Set.fromList [1..23 :: Int])` (expect `d9 0102 97 …`).
- **Existing golden data**: NONE directly; `eras/*/impl/golden/tx.cbor` exercise small sets only.

---

### CBOR-02: Set encoding has THREE regimes, and tag 258 is forbidden in the middle one
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all `Set` fields, all eras
- **Behaviour**:
  - **PV < 2** (Byron): `encodeTag 258` **followed by a definite-length** array. Decoder
    (`decodeSetSkel`) *requires* the tag, *requires* definite length, and *requires* strictly
    increasing element order (duplicates and out-of-order → `DecoderErrorCanonicityViolation "Set"`).
  - **PV 2..8** (Shelley..Babbage): **no tag at all**, variable framing per CBOR-01,
    duplicates **silently collapsed** by `Set.fromList`. Because the decoder calls
    `decodeListLenOrIndef` directly, an incoming tag 258 is a **decode failure**.
  - **PV >= 9** (Conway+): tag 258 is **emitted**, and on decode it is *permitted but not
    required* (`allowTag setTag`); duplicates are **rejected**.
- **Naive-implementation trap**: Treating tag 258 as "always optional". Sending a Conway-style
  `d9 0102 …` set to a Babbage-era decoder fails; omitting it when *forging* a Conway block
  changes the TxBody bytes and therefore the tx id.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:479-491`
  ```haskell
  encodeSet encodeValue f =
    let foldableEncoding = foldMap' encodeValue f
        varLenSetEncoding = variableListLenEncoding (Set.size f) foldableEncoding
     in ifEncodingVersionAtLeast
          (natVersion @2)
          ( ifEncodingVersionAtLeast
              (natVersion @9)
              (encodeTag setTag <> varLenSetEncoding)
              varLenSetEncoding )
          (encodeTag setTag <> exactListLenEncoding (Set.size f) foldableEncoding)
  ```
  decoder: `.../Decoding/Decoder.hs:942-966`; `setTag = 258` at `.../Decoder.hs:893-894`.
- **Consequence if wrong**: block/tx rejected on the receive path; tx-id mismatch on the forge path.
- **Test vector**: `Set.fromList [1,2,3 :: Int]`
  - PV1 → `d9 0102 83 01 02 03`
  - PV8 → `83 01 02 03`
  - PV9 → `d9 0102 83 01 02 03`
  Decoding `d9 0102 83 01 02 03` at PV8 **must fail**. Decoding `83 01 02 03` at PV9 **must succeed**.
  Ground truth: `decodeFull' (natVersion @8) "\xd9\x01\x02\x83\x01\x02\x03" :: Either DecoderError (Set Int)`.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:130` — `set<a0> = #6.258([* a0])/ [* a0]`.

---

### CBOR-03: The `encodeSet`/`encodeMap`/`encodeList` HADDOCK for PV < 2 contradicts the code
- **Severity**: INTEROP
- **Applies to**: PV 0/1 (Byron-era decoding of Shelley-shaped types)
- **Behaviour**: The doc comment says "[< 2] - Variable length encoding" for both `encodeMap`
  and `encodeSet`, but the code uses `exactMapLenEncoding` / `exactListLenEncoding`
  (definite). Only `encodeList`'s doc is accurate.
- **Naive-implementation trap**: Porting from the Haddock rather than the code produces
  indefinite framing for PV<2 sets/maps, which `decodeMapSkel`/`decodeSetSkel` reject outright
  (they call `decodeMapLen`/`decodeListLen`, which fail on `TkMapBegin`/`TkListBegin`).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:391-407`
  ```haskell
  -- | Encode a Map. Versions variance:
  -- * [>= 2] - Variable length encoding for Maps larger than 23 key value pairs, ...
  -- * [< 2] - Variable length encoding.
  encodeMap encodeKey encodeValue m = ...
        ifEncodingVersionAtLeast (natVersion @2)
          (variableMapLenEncoding (Map.size m) mapEncoding)
          (exactMapLenEncoding (Map.size m) mapEncoding)
  ```
- **Consequence if wrong**: interop break with Byron-era serialised structures.
- **Test vector**: the runnable doctest already in the source,
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:787-788`:
  `fromFlatTerm (toPlainDecoder Nothing (natVersion @1) (decodeMap decodeInt decodeBytes)) [TkMapBegin,...]`
  → `Left "decodeMapLen: unexpected token TkMapBegin"`.
- **Existing golden data**: NONE (doctests in the module header).

---

### CBOR-04: Map duplicate-key handling changes at PV 2 and again at PV 9
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: every `Map`/`VMap`/`IntMap` field, all eras
- **Behaviour**:
  - **PV < 2**: `decodeMapSkel` — definite length only, keys must be **strictly increasing**
    (`newKey > previousKey`), else `DecoderErrorCanonicityViolation "Map"`.
  - **PV 2..8**: `Map.fromList <$> decodeCollection` — any order, **duplicates silently
    accepted, last one wins**.
  - **PV >= 9**: `decodeMapLikeEnforceNoDuplicates` — decoded element count is compared against
    the final `Map.size`; a mismatch fails with
    `"Final number of elements: N does not match the total count that was decoded: M"`.
    Order is still **not** checked.
- **Naive-implementation trap**: Java `HashMap.put` silently overwriting duplicates at PV≥9
  (accepting a block the Haskell node rejects), or rejecting unsorted maps at PV≥9 (rejecting
  a block the Haskell node accepts). Note the check is *count vs size*, not a per-key scan.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:805-820`
  ```haskell
  decodeMapByKey decodeKey decodeValue =
    ifDecoderVersionAtLeast (natVersion @2)
      ( ifDecoderVersionAtLeast (natVersion @9)
          (decodeMapLikeEnforceNoDuplicates decodeMapLenOrIndef decodeKeyValue)
          (Map.fromList <$> decodeCollection decodeMapLenOrIndef decodeKeyValue) )
      (decodeMapSkel Map.fromDistinctDescList decodeKeyValue)
  ```
  and the count check at `.../Decoder.hs:1043-1053`.
- **Consequence if wrong**: chain divergence (a duplicate-key map is accepted by one impl and
  rejected by the other).
- **Test vector**: `a2 01 41 41 01 41 42` (map(2) {1:'A', 1:'B'}) decoded as `Map Int ByteString`:
  PV8 → `Right (fromList [(1,"B")])`; PV9 → `Left … "does not match the total count"`.
- **Existing golden data**: NONE.

---

### CBOR-05: Map keys are emitted in Haskell `Ord` order, NOT CBOR canonical order
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: every `Map` field, all eras
- **Behaviour**: `encodeMap` folds with `Map.foldMapWithKey`, i.e. ascending Haskell `Ord` of
  the *key type*. For `Word`/`Int` keys that is numeric order. RFC 7049 canonical CBOR
  requires **length-first, then bytewise** ordering of the *encoded key bytes* — which for
  integers 0..23 vs 24..255 happens to coincide, but for `ByteString`/hash keys of mixed
  length it does **not**. The ledger never sorts by encoded bytes anywhere except one place
  (see CBOR-33).
- **Naive-implementation trap**: Using a canonical-CBOR library that reorders map keys by
  encoded bytes. `MultiAsset` (`Map PolicyID (Map AssetName Integer)`) has `AssetName` keys of
  0..32 bytes — Haskell `Ord ShortByteString` is lexicographic on content, *not* length-first,
  so `AssetName "\xff"` sorts **after** `AssetName "\x00\x00"` in the ledger but **before** it
  under canonical CBOR.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:402-408`
  ```haskell
  encodeMap encodeKey encodeValue m =
    let mapEncoding = Map.foldMapWithKey (\k v -> encodeKey k <> encodeValue v) m
     in ifEncodingVersionAtLeast (natVersion @2) ...
  ```
- **Consequence if wrong**: hash mismatch on TxBody / mint field → tx id differs → tx rejected.
- **Test vector**: mint field with asset names `0xff` and `0x0000` under one policy. Ledger
  order: `0x0000` then `0xff`? No — `compare (SBS "\xff") (SBS "\x00\x00")` is `GT`, so ledger
  emits `0x0000` first. Canonical CBOR would emit `41 ff` (len 2) before `42 0000` (len 3),
  i.e. `0xff` first. Ground truth: build the `MultiAsset` in GHCi and
  `serialize' (natVersion @9) ma`.
- **Existing golden data**: NONE.

---

### CBOR-06: Sparse (`Keyed`) maps are ALWAYS definite-length, and keys are NOT in ascending order
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: `TxBody`, `TxWits`, `TxAuxData`, `PParamsUpdate`, all eras
- **Behaviour**: The `Encode`-DSL interpreter emits `encodeMapLen n` where `n` is the number of
  *non-omitted* fields — never indefinite, regardless of `n` (so the 23 threshold of CBOR-01
  does **not** apply here). Fields are emitted in the order they appear in the encoder program.
  From Alonzo onwards that order is deliberately **not** ascending: Alonzo emits
  `0,13,1,2,3,4,5,6,8,14,9,11,7,15`; Babbage/Conway/Dijkstra emit `0,13,18,1,16,17,2,3,4,5,…`.
- **Naive-implementation trap**: Serialising the TxBody map by iterating a `TreeMap<Integer,…>`
  (ascending). That produces *semantically identical but byte-different* CBOR → different tx id.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Coders.hs:195-223`
  ```haskell
    encodeCountPrefix :: Word -> Encode w t -> Encoding
    encodeCountPrefix n (Sum _ tag) = encodeListLen (n + 1) <> encodeWord tag
    encodeCountPrefix n (Keyed _) = encodeMapLen n
    encodeCountPrefix n (Rec _) = encodeListLen n
    ...
    encodeCountPrefix n (Key tag x) = encodeWord tag <> encodeCountPrefix n x
    encodeCountPrefix n (Omit p x) =
      if p (runE x) then mempty else encodeCountPrefix n x
  ```
  and the era programs, e.g. `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxBody.hs:513-519`
  ```haskell
            !> Key 0 (To btbrInputs)
            !> Omit null (Key 13 (To btbrCollateralInputs))
            !> Omit null (Key 18 (To btbrReferenceInputs))
            !> Key 1 (To btbrOutputs)
            !> encodeKeyedStrictMaybe 16 btbrCollateralReturn
            !> encodeKeyedStrictMaybe 17 btbrTotalCollateral
            !> Key 2 (To btbrFee)
  ```
  The rationale is stated at `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/TxBody.hs:166-168`:
  `-- The key order looks strange but was choosen for backward compatibility.`
- **Consequence if wrong**: tx id / TxBody hash mismatch → every witness signature invalid.
- **Test vector**: `eras/babbage/impl/golden/tx.cbor` — inspect the TxBody map key order; it is
  `0, 13, 18, 1, …`, not `0, 1, 2, …`.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/golden/tx.cbor`,
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/tx.cbor`.

---

### CBOR-07: TxBody field index table per era (which indices exist where)
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras
- **Behaviour**: Indices **10** and **12** are never used in any era. Index **6** (`update`)
  exists Shelley..Babbage and is **removed** in Conway and Dijkstra (decoding key 6 in Conway
  is an "invalid field" error). Index **3** is `ttl` (mandatory) in Shelley but
  `invalidHereafter` (optional) from Allegra on.

| key | Shelley | Allegra/Mary | Alonzo | Babbage | Conway | Dijkstra TopTx | Dijkstra SubTx |
|---|---|---|---|---|---|---|---|
| 0 inputs | req | req | req | req | req | req | req |
| 1 outputs | req | req | req | req | req | req | req |
| 2 fee | req | req | req | req | req | req | — |
| 3 ttl / invalidHereafter | **req** | opt | opt | opt | opt | opt | opt |
| 4 certs | opt | opt | opt | opt | opt | opt | opt |
| 5 withdrawals | opt | opt | opt | opt | opt | opt | opt |
| 6 update | opt | opt | opt | opt | **removed** | **removed** | **removed** |
| 7 auxDataHash | opt | opt | opt | opt | opt | opt | opt |
| 8 invalidBefore | — | opt | opt | opt | opt | opt | opt |
| 9 mint | — | opt (`()` in Allegra) | opt | opt | opt | opt | opt |
| 11 scriptIntegrityHash | — | — | opt | opt | opt | opt | opt |
| 13 collateral | — | — | opt | opt | opt | opt | — |
| 14 reqSignerHashes / guards | — | — | opt | opt | opt | opt (type changed) | opt |
| 15 networkId | — | — | opt | opt | opt | opt | opt |
| 16 collateralReturn | — | — | — | opt | opt | opt | — |
| 17 totalCollateral | — | — | — | opt | opt | opt | — |
| 18 referenceInputs | — | — | — | opt | opt | opt | opt |
| 19 votingProcedures | — | — | — | — | opt | opt | opt |
| 20 proposalProcedures | — | — | — | — | opt | opt | opt |
| 21 currentTreasuryValue | — | — | — | — | opt | opt | opt |
| 22 treasuryDonation | — | — | — | — | opt | opt | opt |
| 23 subTransactions | — | — | — | — | — | opt | — |
| 24 requiredTopLevelGuards | — | — | — | — | — | opt | opt |
| 25 directDeposits | — | — | — | — | — | opt | opt |
| 26 accountBalanceIntervals | — | — | — | — | — | opt | opt |
| 27 startingAccountBalanceIntervals | — | — | — | — | — | opt | — |

- **Naive-implementation trap**: Assuming index 6 still exists in Conway, or that Dijkstra
  sub-transaction bodies may carry a fee (index 2) — in Dijkstra `SubTx` bodies, key 2 is
  reported as an **unknown key**, not a level violation.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:259` (`invalidField 6` fallthrough),
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:469-472`
  ```haskell
        requiredFields :: STxBothLevels l era -> [(Word, String)]
        requiredFields = \case
          STopTx -> [(0, "inputs"), (1, "outputs"), (2, "fee")]
          SSubTx -> [(0, "inputs"), (1, "outputs")]
  ```
- **Consequence if wrong**: tx accepted that should be rejected (or vice versa).
- **Test vector**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:108-129` is the machine-checked index list for Conway.
- **Existing golden data**: `eras/{shelley,allegra,mary,alonzo,babbage,conway,dijkstra}/impl/cddl/data/*.cddl`.

---

### CBOR-08: Shelley `ttl` (key 3) is mandatory and always written, default `SlotNo maxBound`
- **Severity**: VALIDITY
- **Applies to**: Shelley only (PV 2)
- **Behaviour**: Shelley's `SparseKeyed` required list is `[(0,"inputs"),(1,"outputs"),(2,"fee"),(3,"ttl")]`.
  A Shelley TxBody **without** key 3 is a decode failure. From Allegra on, key 3 is optional.
- **Naive-implementation trap**: Reusing one "TxBody decoder with optional ttl" for all eras.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/TxBody.hs:138-142`
  ```haskell
          SparseKeyed
            "TxBody"
            basicShelleyTxBodyRaw
            boxBody
            [(0, "inputs"), (1, "outputs"), (2, "fee"), (3, "ttl")]
  ```
  and the default at `.../Shelley/TxBody.hs:192`: `, stbrTtl = SlotNo maxBound`.
- **Consequence if wrong**: block rejected / accepted incorrectly on the Shelley chain segment.
- **Test vector**: `a3 00 <inputs> 01 <outputs> 02 <fee>` decoded as a Shelley TxBody must fail with
  `value of type ShelleyTxBodyRaw … field ttl with key 3, not decoded.`
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/golden/tx.cbor`.

---

### CBOR-09: Encoder omits empty collections; only Conway+ decoders reject an explicitly-empty field
- **Severity**: VALIDITY
- **Applies to**: TxBody keys 4, 5, 9, 13, 14, 18, 19, 20, 22
- **Behaviour**: All eras *encode* these fields only when non-empty (`Omit null`,
  `Omit (== mempty)`). **Shelley..Babbage decoders accept an explicitly-encoded empty value**
  (e.g. `04: []`) and produce the same TxBody. **Conway** uses `fieldGuarded` and fails with
  `TxBody: 'Certificates' must be non-empty when supplied`. **Dijkstra** uses
  `failOnNull`/`failOnMempty`. Notably Dijkstra key 14 (`guards`) **lost** the guard that
  Conway key 14 (`reqSignerHashes`) had, so an explicitly-empty key 14 is accepted in Dijkstra.
- **Naive-implementation trap**: Applying one strictness rule to all eras — either rejecting
  `04: []` on a Babbage block (which the Haskell node accepts) or accepting it on Conway.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:266-267`
  ```haskell
        emptyFailure fieldName requirement =
          "TxBody: '" <> fieldName <> "' must be " <> requirement <> " when supplied"
  ```
  lax counterparts: `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxBody.hs:552-562`;
  Dijkstra key-14 exception: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:391-393`
  ```haskell
          14 ->
            -- plain field - initial accumulator already holds the omit-default
            Just $ decodeAccA acc (guardsDijkstraTxBodyRawL .~) (pure <$> decodeGuards)
  ```
- **Consequence if wrong**: block accepted that should be rejected → chain divergence.
- **Test vector**: TxBody `a4 00 <in> 01 <out> 02 <fee> 04 80` (empty certs array).
  Babbage (PV7) → decodes. Conway (PV9) → fails with the message above.
- **Existing golden data**: NONE.

---

### CBOR-10: Conway/Dijkstra key 22 (treasury donation) — encoder omits 0, decoder rejects 0
- **Severity**: VALIDITY
- **Applies to**: Conway, Dijkstra
- **Behaviour**: The Haskell field is a plain `Coin` (not `StrictMaybe Coin`). Encoding omits
  the key when the value is `Coin 0`; decoding uses `decodePositiveCoin`, so an explicit
  `22: 0` on the wire is a hard failure
  (`… Expected a positive Coin. Got 0 (zero).`). Absence decodes to `Coin 0` via `fromSMaybe zero`.
- **Naive-implementation trap**: Round-tripping `22: 0` as "donation of zero".
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:255-258`
  and `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:226-231`.
- **Consequence if wrong**: tx accepted that the Haskell node rejects.
- **Test vector**: TxBody with `22: 0` → must fail at PV9.
- **Existing golden data**: NONE.

---

### CBOR-11: Allegra key 9 (`mint`) is `()` and decodes CBOR `null`
- **Severity**: INTEROP
- **Applies to**: Allegra only (PV 3)
- **Behaviour**: Allegra shares the Mary `AllegraTxBodyRaw ma l era` code with `ma ~ ()`.
  The encoder never emits key 9 (because `() == mempty` is always `True`), but the *decoder*
  still has a case for key 9 that decodes `()`, whose `DecCBOR` instance is `decodeNull`.
  So an Allegra TxBody carrying `09 f6` decodes successfully.
- **Naive-implementation trap**: Rejecting key 9 in Allegra (the Haskell node accepts it), or
  accepting an actual `MultiAsset` there (it must be exactly `f6`).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/TxBody.hs:221` (`bodyFields 9 = field (\x tx -> tx {atbrMint = x}) From`)
  with `instance DecCBOR ()` at `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:134-135`.
- **Consequence if wrong**: interop break on a synthetic Allegra body; not seen on mainnet.
- **Test vector**: Allegra TxBody `a4 00 <in> 01 <out> 02 <fee> 09 f6` → decodes at PV3.
- **Existing golden data**: NONE.

---

### CBOR-12: Sparse-map decoders reject duplicate keys and unknown keys — with different error text per era family
- **Severity**: VALIDITY
- **Applies to**: all eras
- **Behaviour**: Both machineries reject duplicates and unknown keys, and both accept
  **definite and indefinite** map framing.
  - Shelley..Conway (`decodeSparse`): duplicate → `DecoderErrorCustom "Duplicate key:" "<k> while decoding type <name>"`;
    unknown → `invalidField n` which instantiates the type variable at `Void`, so the message is
    literally `Void not a valid key: <k>` (a real wart worth mirroring only if you match error strings);
    missing required → `value of type <TypeRep> … field <name> with key <k>, not decoded.`
  - Dijkstra (`decodeSparseKeyed`): `"<TypeName>: Duplicate field key <k>"`,
    `"<TypeName>: Unknown field key <k>"`, `"<TypeName>: Missing required field(s): …"`.
- **Naive-implementation trap**: Java `Map.put` last-wins on a duplicate TxBody key.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:565-572`
  ```haskell
  applyField f seen name = do
    tag <- decodeWord
    if Set.member tag seen
      then duplicateKey name tag
      else case f tag of
        Field update d -> d >>= \v -> pure (update v, insert tag seen)
  ```
  Dijkstra: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1267-1277`.
- **Consequence if wrong**: chain divergence.
- **Test vector**: TxBody `a4 00 <in> 00 <in> 01 <out> 02 <fee>` → must fail on the duplicate key 0.
- **Existing golden data**: NONE.

---

### CBOR-13: Block body hash (Shelley/Allegra/Mary) — 3 raw digests concatenated, no CBOR wrapper
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Shelley, Allegra, Mary (PV 2..4)
- **Behaviour**:
  ```
  bodyHash = Blake2b_256( Blake2b_256(bodiesSegBytes)
                       || Blake2b_256(witsSegBytes)
                       || Blake2b_256(auxDataSegBytes) )
  ```
  a 96-byte preimage of three raw 32-byte digests. **No CBOR encoding, no length prefix, no
  domain separator** around the concatenation. Each segment's own array/map header byte is
  *inside* the hashed segment bytes.
- **Naive-implementation trap**: CBOR-encoding the three digests as a 3-element array before
  hashing, or hashing the segments' concatenation directly.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:218-227`
  ```haskell
  hashShelleySegWits bodies wits md =
    coerce . hashLazy . toLazyByteString $
      hashPart bodies <> hashPart wits <> hashPart md
    where
      hashLazy :: BSL.ByteString -> Hash HASH ByteString
      hashLazy = Hash.hashWith id . BSL.toStrict
      hashPart :: BSL.ByteString -> Builder
      hashPart = shortByteString . Hash.hashToBytesShort . hashLazy
  ```
- **Consequence if wrong**: every block fails `blockMatchesHeader` → total chain divergence.
- **Test vector**: an empty Shelley block body:
  bodies = `80`, wits = `80`, auxdata = `a0`;
  `bodyHash = blake2b256( blake2b256(80) || blake2b256(80) || blake2b256(a0) )`.
  Ground truth: GHCi `hashShelleySegWits "\x80" "\x80" "\xa0"`.
- **Existing golden data**: NONE (block-level golden files do not exist; use the CDDL block rule
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/cddl/data/shelley.cddl`).

---

### CBOR-14: Block body hash (Alonzo/Babbage/Conway) — 4 segments; the empty isValid segment is ALWAYS hashed
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo, Babbage, Conway (PV 5..11)
- **Behaviour**: `Blake2b_256( h(bodies) || h(wits) || h(auxData) || h(isValid) )` — a 128-byte
  preimage. Even when no transaction is phase-2 invalid, the fourth segment is the encoding of
  the empty list `80`, whose digest is always folded into the outer hash.
- **Naive-implementation trap**: Skipping the isValid segment when there are no invalid txs
  (producing a Shelley-shaped 96-byte preimage).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:196-202`
  ```haskell
  hashAlonzoSegWits txSeqBodies txSeqWits txAuxData txSeqIsValids =
    coerce . hashLazy . toLazyByteString $
      hashPart txSeqBodies
        <> hashPart txSeqWits
        <> hashPart txAuxData
        <> hashPart txSeqIsValids
  ```
  and `.../Alonzo/BlockBody/Internal.hs:147-148` (`txSeqIsValids = serialize version $ encCBOR $ nonValidatingIndices txns`).
- **Consequence if wrong**: every Alonzo+ block rejected.
- **Test vector**: empty Alonzo block body → `blake2b256( h(80) || h(80) || h(a0) || h(80) )`.
- **Existing golden data**: NONE.

---

### CBOR-15: Block body segments are serialised at `eraProtVerLow`, NOT the current protocol version
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras with segwit (Shelley..Conway)
- **Behaviour**: The `ShelleyBlockBody`/`AlonzoBlockBody` smart constructors bind
  `version = eraProtVerLow @era`. Conway spans PV 9, 10 and 11 but always serialises its body
  segments as if at PV 9. Consequently the segment framing never changes mid-era.
- **Naive-implementation trap**: Threading the *current* `ProtVer` from the ledger state into
  the block-body encoder. That is correct almost everywhere else but wrong here.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:178-189`
  ```haskell
      ShelleyBlockBody txns =
        let version = eraProtVerLow @era
            serializeFoldable x =
              serialize version $ encodeFoldableEncoder encodePreEncoded x
            metaChunk index m = encodePair <$> strictMaybeToMaybe m
              where encodePair metadata = encCBOR index <> encodePreEncoded metadata
            txSeqBodies = serializeFoldable $ coreBodyBytes @era <$> txns
  ```
- **Consequence if wrong**: hash mismatch on every block forged at PV 10/11 (Conway) or PV 6/8.
- **Test vector**: forge a Conway block at PV 11 with 24 transactions. If you use PV 11 the
  framing is identical to PV 9 for lists (both ≥2), so no difference — but the general rule
  matters for `encodeList` (< 2) and for any future within-era codec change. The
  *observable* consequence today is that `MemoBytes` for TxBody built by `lensMemoRawType` also
  uses `eraProtVerLow` (CBOR-19).
- **Existing golden data**: `eras/*/impl/golden/tx.cbor` are produced at `eraProtVerLow @era`
  (see `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Era.hs:164-169`).

---

### CBOR-16: The auxiliary-data segment is a SPARSE map keyed by tx index, with its own 23 threshold
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Shelley..Conway
- **Behaviour**: `encodeFoldableMapEncoder` walks the tx sequence, incrementing an index for
  **every** tx but emitting an entry only for those with aux data. The map length is the number
  of **present** entries, not the number of transactions. Keys are `Word` (`encodeWord`),
  0-based tx index. Values are the aux data's **original wire bytes** (`encodePreEncoded`).
  Framing follows `variableMapLenEncoding`: definite for ≤ 23 present entries, indefinite above.
  This helper has **no version branch** — it behaves the same at every PV.
- **Naive-implementation trap**: Emitting `null` (or nothing) for transactions without aux data
  while still advancing the map length; or using the tx count as the map length.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:372-385`
  ```haskell
  encodeFoldableMapEncoder encode xs = variableMapLenEncoding len contents
    where
      (len, _, contents) = F.foldl' go (0, 0, mempty) xs
      go (!l, !i, !enc) next = case encode i next of
        Nothing -> (l, i + 1, enc)
        Just e -> (l + 1, i + 1, enc <> e)
  ```
- **Consequence if wrong**: block body hash mismatch.
- **Test vector**: 3 txs where only tx #2 has aux data `A` → segment = `a1 02 <A bytes>`
  (`a1` = map(1), key `02`). NOT `a3 00 f6 01 f6 02 <A>`.
- **Existing golden data**: CDDL `auxiliary_data_set : {* transaction_index => auxiliary_data}`
  at `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:12`.

---

### CBOR-17: Aux-data segment index range check, and duplicate index keys only rejected from PV 9
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Shelley..Conway
- **Behaviour**: The decoder requires every aux-data key to be in `0 .. bodiesLength-1`, else
  `"Some Auxiliarydata index is not in the range: 0 .. N"`. The map itself is decoded as an
  `IntMap`, whose `DecCBOR` instance uses `IntMap.fromList` for PV 2..8 (**duplicates
  silently last-wins**) and `decodeMapLikeEnforceNoDuplicatesInternal` from PV 9 on
  (duplicates rejected).
- **Naive-implementation trap**: Rejecting duplicates in a Shelley/Alonzo/Babbage block.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:230-238`
  ```haskell
  auxDataSeqDecoder bodiesLength auxDataMap = do
    unless
      (getAll (IntMap.foldMapWithKey (\k _ -> All (inRange k)) auxDataMap))
      (fail ("Some Auxiliarydata index is not in the range: 0 .. " ++ show (bodiesLength - 1)))
    pure (indexLookupSeq bodiesLength auxDataMap)
    where
      inRange x = (0 <= x) && (x <= (bodiesLength - 1))
  ```
  version split: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:848-868`.
- **Consequence if wrong**: block rejected that the Haskell node accepts (PV 2..8).
- **Test vector**: 2-tx block whose aux-data segment is `a2 00 <A> 00 <B>` → accepted at PV 7
  (tx 0 gets `B`), rejected at PV 9.
- **Existing golden data**: NONE.

---

### CBOR-18: `invalid_transactions` list is NOT checked for sortedness or duplicates — `alignedValidFlags` produces surprising results
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo, Babbage, Conway (PV 5..11)
- **Behaviour**: The decoder only checks that each index is in `0 .. bodiesLength-1`. It does
  **not** check ascending order or absence of duplicates. `alignedValidFlags` then computes
  `Seq.replicate (x - prev - 1) Phase2Valid >< Phase2Invalid <| …`, where a negative replicate
  count yields an empty sequence and the remaining-count arithmetic drifts. The produced flag
  sequence can be **longer than `bodiesLength`**, and `Seq.zipWith4` silently truncates to the
  shortest input. Worked example with `bodiesLength = 2` and `invalid_transactions = [0,0]`:
  the flags come out `[Invalid, Invalid, Valid]`, truncated to `[Invalid, Invalid]` — i.e.
  **both** transactions are marked phase-2 invalid although only index 0 was listed.
- **Naive-implementation trap**: Implementing this as "set of invalid indices" (a `HashSet`),
  which would mark only tx 0 invalid. That is a phase-2 validity divergence: collateral gets
  consumed for a tx the other implementation settles normally.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:239-244` (only the range check)
  and `.../Alonzo/BlockBody/Internal.hs:299-307`
  ```haskell
  alignedValidFlags :: Int -> [Int] -> Seq.Seq IsPhase2Valid
  alignedValidFlags = alignedValidFlags' (-1)
    where
      alignedValidFlags' _ n [] = Seq.replicate n Phase2Valid
      alignedValidFlags' prev n (x : xs) =
        Seq.replicate (x - prev - 1) Phase2Valid
          Seq.>< Phase2Invalid
          Seq.<| alignedValidFlags' x (n - (x - prev)) xs
  ```
- **Consequence if wrong**: chain divergence (different UTxO after the block).
- **Test vector**: 2-tx Alonzo block with isValid segment `82 00 00` (`[0,0]`). Expected
  per-tx flags: `[Phase2Invalid, Phase2Invalid]`. Ground truth in GHCi:
  `alignedValidFlags 2 [0,0]` → `fromList [Phase2Invalid,Phase2Invalid,Phase2Valid]`, then
  `Seq.zipWith4` truncates. Also try `[1,0]` on 2 bodies → `[Phase2Valid, Phase2Invalid]`.
- **Existing golden data**: NONE. **This is the single best candidate for a new differential test.**

---

### CBOR-19: The block wrapper splices raw segment bytes; array arity is 4 / 5 / 2 by era
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras
- **Behaviour**: `EncCBORGroup (BlockBody era)` emits `encodePreEncoded (bodyBytes <> witsBytes
  <> metadataBytes [<> invalidBytes])` — the segments are pasted into the enclosing block array
  as *group members*, not as a nested array. The outer block array is
  `encodeListLen 4` (Shelley/Allegra/Mary: header + 3 segments),
  `encodeListLen 5` (Alonzo/Babbage/Conway: header + 4 segments),
  `encodeListLen 2` (Dijkstra: header + body). The former `numSegComponents` class method was
  removed (`/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/CHANGELOG.md:19`);
  `listLen` on `EncCBORGroup` is the survivor.
- **Naive-implementation trap**: Encoding the body as a nested array
  `[header, [bodies, wits, aux, isValid]]`.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:216-221`
  ```haskell
  instance Era era => EncCBORGroup (AlonzoBlockBody era) where
    encCBORGroup (AlonzoBlockBodyInternal _ _ bodyBytes witsBytes metadataBytes invalidBytes) =
      encodePreEncoded $
        BSL.toStrict $
          bodyBytes <> witsBytes <> metadataBytes <> invalidBytes
    listLen _ = 4
  ```
- **Consequence if wrong**: block cannot be parsed by peers.
- **Test vector**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:8-14` (5-element `block` rule).
- **Existing golden data**: the per-era `.cddl` block rules.

---

### CBOR-20: Dijkstra abandons segwit entirely — flat hash, `is_valid` moved into each transaction
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Dijkstra (PV 12)
- **Behaviour**: `hashBlockBody` is just the `MemoBytes` hash of the block body's own CBOR:
  `Blake2b_256(blockBodyCborBytes)`. The body is a **definite 3-element array**
  `[ [*block_transaction], leios_cert/nil, peras_cert/nil ]`, and each transaction is a
  definite 4-element array `[body, wits, auxData/nil, is_valid]`. The `invalid_transactions`
  block field is **gone**.
- **Naive-implementation trap**: Carrying the Alonzo 4-segment Merkle construction into Dijkstra.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:182-187`
  ```haskell
  instance AlonzoEraTx era => EncCBOR (DijkstraBlockBodyRaw era) where
    encCBOR (DijkstraBlockBodyRaw txs mbLeiosCert mbPerasCert) =
      encodeListLen 3
        <> encodeFoldableEncoder toCBORForBlockInclusion txs
        <> encodeNullStrictMaybe encCBOR mbLeiosCert
        <> encodeNullStrictMaybe encCBOR mbPerasCert
  ```
  per-tx: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:411-417`;
  changelog: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/CHANGELOG.md:18`.
- **Consequence if wrong**: every Dijkstra block rejected.
- **Test vector**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl` — `block_body` rule.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl`,
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/golden/tx.cbor`.

---

### CBOR-21: Segment/`MemoBytes` hashes are over RECEIVED byte spans; nothing is ever re-encoded on the receive path
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras
- **Behaviour**: `withSlice` pairs a decoder with an `Annotator` that slices the exact
  `[start,end)` byte span out of the full input. Block body segment hashes, TxBody hashes,
  witness set hashes and aux-data hashes are all computed from those slices. There is **no
  check** that re-encoding would reproduce them. That is precisely why a non-canonical inbound
  block (indefinite framing on a ≤23-element list, an unsorted map, an unexpected tag) still
  hashes correctly and is accepted.
- **Naive-implementation trap**: A "decode to model, re-encode, hash" pipeline. It will produce
  the right hash for canonically-encoded data and the wrong hash for everything else — and the
  chain contains plenty of non-canonically-encoded historical data.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Annotated.hs:227-231`
  ```haskell
  withSlice :: Decoder s a -> Decoder s (a, Annotator BSL.ByteString)
  withSlice dec = do
    Annotated r byteSpan <- annotatedDecoder dec
    return (r, Annotator (\(Full bsl) -> pure $ slice bsl byteSpan))
  ```
  and the rationale at `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:107-111`:
  ```haskell
  -- | Pair together a type @t@ and its serialization. Used to encode a type
  --   that is serialized over the network, and to remember the original bytes
  --   that were used to transmit it. Important since hashes are computed
  --   from the serialization of a type, and EncCBOR instances do not have unique
  --   serializations.
  ```
- **Consequence if wrong**: hash mismatch on any historical non-canonical tx → chain cannot sync.
- **Test vector**: any TxBody whose certs field is `04 9f … ff` (indefinite, fewer than 24
  certs). Its tx id must be `blake2b256` of the received bytes, not of a re-encoding.
- **Existing golden data**: `eras/*/impl/golden/tx.cbor` (canonical only — you must construct
  the non-canonical variants yourself, e.g. with
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/testlib/Test/Cardano/Ledger/Binary/Twiddle.hs`).

---

### CBOR-22: Mutating a memoized value re-encodes at `eraProtVerLow`, not the current version
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras, any code path that *builds or edits* a TxBody / TxWits / Data / Script
- **Behaviour**: `lensMemoRawType` (the setter behind every `…TxBodyL` lens) calls
  `mkMemoizedEra @era`, i.e. `mkMemoized (eraProtVerLow @era)`. Editing any field of a decoded
  TxBody therefore **discards the original bytes** and re-encodes at the era's lowest PV.
- **Naive-implementation trap**: Keeping the original bytes after a field edit (so the hash no
  longer matches the content), or re-encoding at the *current* protocol version.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:337-345`
  ```haskell
  lensMemoRawType getter setter =
    lens (getter . getMemoRawType) (\t b -> mkMemoizedEra @era $ setter (getMemoRawType t) b)
  ```
  and `.../MemoBytes/Internal.hs:296-300`
  ```haskell
  mkMemoized :: forall t. (EncCBOR (RawType t), Memoized t) => Version -> RawType t -> t
  mkMemoized v rawType = wrapMemoBytes (mkMemoBytes rawType (serialize v rawType))
  mkMemoizedEra :: forall era t. (Era era, EncCBOR (RawType t), Memoized t) => RawType t -> t
  mkMemoizedEra = mkMemoized (eraProtVerLow @era)
  ```
- **Consequence if wrong**: tx id differs from the Haskell node's for the same logical tx.
- **Test vector**: decode a Conway TxBody with indefinite-length certs, then set `feeTxBodyL`.
  The resulting bytes must be a full canonical re-encoding at PV 9 (definite framing, tag 258
  on sets), not a patched version of the original.
- **Existing golden data**: NONE.

---

### CBOR-23: `MemoBytes` equality and ordering compare BYTES first — not just content
- **Severity**: INTEROP
- **Applies to**: all memoized types
- **Behaviour**: `Eq (MemoBytes t)` is `mbBytes x == mbBytes y && mbRawType x == mbRawType y`;
  `Ord` is `comparing mbBytes <> comparing mbRawType`. Two logically identical TxBodies with
  different encodings are **not** equal. `EqRaw`/`eqRawType` exists for content-only comparison.
- **Naive-implementation trap**: Implementing `equals`/`hashCode` on the decoded model only.
  Sets and maps keyed by TxBody/Script would then deduplicate values the ledger keeps distinct.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:182-188`
  ```haskell
  -- | Both the binary representation and the wrapped Haskell value are compared.
  instance Eq t => Eq (MemoBytes t) where
    x == y = mbBytes x == mbBytes y && mbRawType x == mbRawType y

  -- | Both the binary representation and the wrapped Haskell value are compared.
  instance Ord t => Ord (MemoBytes t) where
    compare = comparing mbBytes <> comparing mbRawType
  ```
- **Consequence if wrong**: witness-set de-duplication differences → validity divergence.
- **Test vector**: two `Data` values encoding the same Plutus datum with definite vs
  indefinite framing must compare unequal.
- **Existing golden data**: NONE.

---

### CBOR-24: Script integrity hash = raw concatenation of redeemer bytes ++ datum bytes ++ language views — with datums OMITTED when empty
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo+ (PV 5+)
- **Behaviour**: `originalBytes (ScriptIntegrity redeemers dats langViews)` is
  `originalBytes redeemers <> (if dats is empty then "" else originalBytes dats) <> serialize' (eraProtVerLow @era) (encodeLangViews langViews)`.
  There is **no CBOR array/map wrapping** the three parts. The redeemers' bytes are **always**
  included (even when empty), the datums' bytes are **conditionally omitted**. Redeemers and
  datums contribute their *original wire bytes*; the language views are freshly serialised
  because they are reconstructed locally from the protocol parameters and were never transmitted.
  The whole thing is `SNothing` (no key 11 at all) when redeemers, langViews and datums are all empty.
- **Naive-implementation trap**: Wrapping the three parts in an array, or emitting an empty
  `TxDats` encoding (`a0`) instead of nothing.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:388-395`
  ```haskell
  -- ScriptIntegrity is not transmitted over the network. The bytes are independently
  -- reconstructed by all nodes. There are no original bytes to preserve.
  -- Instead, we must use a reproducable serialization
  instance Era era => SafeToHash (ScriptIntegrity era) where
    originalBytes (ScriptIntegrity m d l) =
      let dBytes = if null (d ^. unTxDatsL) then mempty else originalBytes d
          lBytes = serialize' (eraProtVerLow @era) (encodeLangViews l)
       in originalBytes m <> dBytes <> lBytes
  ```
  and the `SNothing` condition at `.../Alonzo/Tx.hs:413-418`.
- **Consequence if wrong**: `ScriptIntegrityHash` mismatch → `PPViewHashesDontMatch` → tx rejected.
- **Test vector**: tx with 1 redeemer, **no** datums, PlutusV2 in use. Preimage =
  `<redeemers original bytes>` ++ `<encodeLangViews {V2 view}>`. Ground truth: GHCi
  `Base16.encode (originalBytes (ScriptIntegrity rdmrs mempty langViews))`.
- **Existing golden data**: NONE (`eras/alonzo/impl/golden/translations.cbor` covers TxInfo, not this).

---

### CBOR-25: PlutusV1 cost models are hashed with an INDEFINITE-length list — a preserved Alonzo bug
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo+ (PV 5+), PlutusV1 only
- **Behaviour**: When computing the language view for the script integrity hash, the PlutusV1
  cost-model parameter list is encoded with `encodeFoldableAsIndefLenList` (`9f … ff`) because
  Alonzo shipped that way by mistake. PlutusV2/V3/V4 use `encodeFoldableAsDefLenList`.
- **Naive-implementation trap**: Using one canonical list encoder for all languages.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:539-553`
  ```haskell
  encodeCostModel cm =
    case getCostModelLanguage cm of
      -- In the Alonzo era, the map of languages to cost models was mistakenly encoded
      -- using an indefinite CBOR map (contrary to canonical CBOR, as intended) when
      -- computing the script integrity hash.
      -- For this reason, PlutusV1 remains with this encoding.
      PlutusV1 -> encodeFoldableAsIndefLenList encCBOR $ getCostModelParams cm
      PlutusV2 -> encodeFoldableAsDefLenList encCBOR $ getCostModelParams cm
      PlutusV3 -> encodeFoldableAsDefLenList encCBOR $ getCostModelParams cm
      PlutusV4 -> encodeFoldableAsDefLenList encCBOR $ getCostModelParams cm
  ```
- **Consequence if wrong**: every PlutusV1 spending tx rejected with `PPViewHashesDontMatch`.
- **Test vector**: PlutusV1 cost model with params `[1,2,3]` → view value bytes `9f 01 02 03 ff`
  (then wrapped again per CBOR-26). PlutusV2 with `[1,2,3]` → `83 01 02 03`.
- **Existing golden data**: NONE.

---

### CBOR-26: The PlutusV1 language-view key is DOUBLE-encoded ("silly double bagging"), and views are sorted length-first
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo+ (PV 5+)
- **Behaviour**: For PlutusV1 the key is `serialize' v (serialize' v lang)` — the language tag
  is CBOR-encoded, and the *resulting bytestring* is CBOR-encoded again (so the key on the wire
  is `41 00`, a 1-byte bytestring containing `00`, not the integer `00`). The value is likewise
  double-encoded (`serialize' v costModelEncoding`). For V2/V3/V4 the key is the plain
  `serialize' v lang` and the value the plain `costModelEncoding`. `encodeLangViews` then emits
  a **definite-length map** whose entries are sorted by a custom **shortlex** comparator on the
  raw key bytes (length first, then bytewise) — the only place in the ledger that implements
  canonical CBOR key ordering.
- **Naive-implementation trap**: Treating all languages uniformly; or sorting by plain
  lexicographic byte order (which differs from shortlex once a key exceeds 1 byte).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:560-586`
  ```haskell
  getLanguageView pp lang =
    case lang of
      PlutusV1 ->
        LangDepView -- The silly double bagging is to keep compatibility with a past bug
          (serialize' version (serialize' version lang))
          (serialize' version costModelEncoding)
      PlutusV2 -> latestLangDepView
      ...
  encodeLangViews views = encodeMapLen n <> foldMap encPair ascending
    where
      ascending = sortBy (shortLex `on` tag) $ Set.toList views
      encPair (LangDepView k v) = encodePreEncoded k <> encodePreEncoded v
  ```
- **Consequence if wrong**: `PPViewHashesDontMatch` on every script tx.
- **Test vector**: PlutusV1 only, cost model params `[1,2,3]`:
  `encodeLangViews {view} = a1 41 00 <serialize'(9f 01 02 03 ff)>` where the value is itself
  a CBOR bytestring wrapping `9f 01 02 03 ff` → `45 9f 01 02 03 ff`.
  So the full map is `a1 41 00 45 9f 01 02 03 ff`.
  PlutusV2 with `[1,2,3]`: `a1 01 83 01 02 03`.
  Ground truth: GHCi `Base16.encode (serialize' (natVersion @5) (encodeLangViews (Set.singleton (getLanguageView pp PlutusV1))))`.
- **Existing golden data**: NONE. **High-value differential test.**

---

### CBOR-27: `Sized` records the byte span CONSUMED WHILE DECODING; `mkSized` re-encodes
- **Severity**: VALIDITY
- **Applies to**: Babbage+ TxOut (`StrictSeq (Sized (TxOut era))`, keys 1 and 16)
- **Behaviour**: `decodeSized` uses `annotatedDecoder` and stores `end - start`, i.e. the exact
  number of *received* bytes. `mkSized version a` instead computes
  `BSL.length (serialize version a)`. These differ for non-canonical inputs; the module says so
  explicitly. The size feeds min-UTxO and tx-size rules.
- **Naive-implementation trap**: Computing the output size by re-serialising the decoded TxOut.
  For a TxOut received with indefinite framing the recomputed size is smaller, so a UTxO that
  should fail the min-ada rule passes (or vice versa).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Sized.hs:52-68`
  ```haskell
  -- | Construct a `Sized` value by serializing it first and recording the amount
  -- of bytes it requires. Note, however, CBOR serialization is not canonical,
  -- therefore it is *NOT* a requirement that this property holds:
  --
  -- > sizedSize (mkSized a) === sizedSize (unsafeDeserialize (serialize a) :: a)
  mkSized version a = Sized { sizedValue = a, sizedSize = BSL.length (serialize version a) }

  decodeSized decoder = do
    Annotated v (ByteSpan start end) <- annotatedDecoder decoder
    pure $! Sized v $! end - start
  ```
  Note also `instance EncCBOR (Sized a)` at `.../Sized.hs:75-78` — the size is **not** transmitted.
- **Consequence if wrong**: `OutputTooSmallUTxO` / `MaxTxSizeUTxO` divergence.
- **Test vector**: a Babbage TxOut encoded as an indefinite-length array vs the same TxOut
  definite. `sizedSize` must equal the actual received byte count in each case.
- **Existing golden data**: NONE.

---

### CBOR-28: Nested CBOR (tag 24) — the inner bytes are re-serialised at the CURRENT encoding version and the decoder demands full consumption
- **Severity**: VALIDITY
- **Applies to**: `Datum` inline data (Babbage+ TxOut key 2 variant), `script_ref` (TxOut key 3), Byron
- **Behaviour**: `encodeNestedCbor` = `encodeTag 24 <> encCBOR (serialize <currentVersion> value)`
  — i.e. it *serialises the value afresh* at whatever version the outer encoder is running at,
  then wraps in a bytestring. `decodeNestedCbor` fails on any tag other than 24
  (`DecoderErrorUnknownTag "decodeNestedCborTag"`) and then runs `decodeFull'` over the inner
  bytes, which **rejects leftover bytes**.
- **Naive-implementation trap**: Assuming the inner encoding uses a fixed version, or allowing
  trailing garbage inside the tag-24 bytestring.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding.hs:82-92`
  ```haskell
  encodeNestedCbor value =
    encodeTag 24
      <> withCurrentEncodingVersion (\version -> encCBOR (serialize version value))

  encodeNestedCborBytes x = encodeTag 24 <> encCBOR x
  ```
  and `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding.hs:213-239`.
- **Consequence if wrong**: reference-script / inline-datum bytes differ → TxOut hash differs.
- **Test vector**: `d8 18 45 9f 01 02 03 ff` — tag 24 wrapping `9f 01 02 03 ff`.
  `d8 18 46 9f 01 02 03 ff 00` (one trailing byte inside) must **fail**.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/cddl/lib/Cardano/Ledger/Babbage/HuddleSpec.hs:79,98`
  (`tag 24 (VBytes \`cbor\` plutus_data)` and `… \`cbor\` script`).

---

### CBOR-29: Datum hash is over the INNER Plutus-data bytes, not the tag-24 wrapper
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo+ (inline datums: Babbage+)
- **Behaviour**: `BinaryData era` is a newtype over the **inner** `ShortByteString` and derives
  `SafeToHash` from it. `hashBinaryData = hashAnnotated` therefore hashes only the plutus-data
  CBOR, without the `d8 18 <len>` prefix. The `EncCBOR` instance re-adds `encodeTag 24`.
  Likewise `hashData` on a `Data era` hashes the memoized plutus-data bytes.
- **Naive-implementation trap**: Hashing the full `d8 18 …` encoding.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:211-223`
  ```haskell
  newtype BinaryData era = BinaryData ShortByteString
    deriving newtype (Eq, NoThunks, Ord, Show, SafeToHash, MemPack)
  instance HashAnnotated (BinaryData era) EraIndependentData
  instance EncCBOR (BinaryData era) where
    encCBOR (BinaryData sbs) = encodeTag 24 <> encCBOR sbs
  instance Era era => DecCBOR (BinaryData era) where
    decCBOR = do
      bs <- decodeNestedCborBytes
      either fail pure $! makeBinaryData (toShort bs)
  ```
- **Consequence if wrong**: `DataHash` mismatch → `MissingRequiredDatums` / script failure.
- **Test vector**: datum `01` (integer 1). Inline encoding = `d8 18 41 01`; datum hash =
  `blake2b256(01)` = `ee155ace9c40292074cb6aff8c9ccdd273c81648ff1149ef36bcea6ebb8a3e25`.
- **Existing golden data**: NONE for the hash; `.../HuddleSpec.hs:79` for the shape.

---

### CBOR-30: `decodeBytes` / `decodeString` accept indefinite-length (chunked) strings ONLY from PV 12, and silently concatenate
- **Severity**: VALIDITY
- **Applies to**: all bytestring and text fields, PV 12+
- **Behaviour**: Before PV 12 the decoders are the plain definite-only ones. From PV 12 they peek
  the token type and, if it is `TypeBytesIndef`/`TypeStringIndef`, loop chunks until the break
  byte and concatenate. So a 64-byte value may arrive as `5f 41 xx 41 yy … ff`. The
  concatenated value is what gets hashed / length-checked downstream — but the *original bytes*
  (for MemoBytes purposes) retain the chunking.
- **Naive-implementation trap**: Accepting chunked bytestrings at every version (Shelley..Conway
  must reject them), or normalising them when re-encoding a memoized value.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:353-364`
  ```haskell
  decodeBytesDefinite :: Decoder s ByteString
  decodeBytesDefinite = fromPlainDecoder Plain.decodeBytes

  -- | Decode a bytestring, accepting both definite and indefinite length encodings. Chunks
  -- of an indefinite length bytestring are concatenated together.
  decodeBytes =
    ifDecoderVersionAtLeast (natVersion @12) decodeBytesDefOrIndef decodeBytesDefinite
  ```
  and `.../Decoder.hs:1555-1561` for `decodeString`;
  changelog `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/CHANGELOG.md:5-8`.
- **Consequence if wrong**: tx accepted at PV 9 that the Haskell node rejects.
- **Test vector**: `5f 41 61 41 62 ff` (chunked "ab").
  PV 9 → decode failure; PV 12 → `"ab"`.
- **Existing golden data**: NONE.

---

### CBOR-31: There is NO 64-byte bytestring chunking rule in the ledger — the 64-byte limits are metadata VALUE limits
- **Severity**: INTEROP
- **Applies to**: transaction metadata, Allegra+ (`dv > natVersion @2`)
- **Behaviour**: The only 64-byte constants in scope are the metadatum limits:
  a `Metadatum` `B`/`S` value longer than 64 bytes fails with
  `"bytes .size (0..64): bytestring exceeds 64 bytes"` / `"text .size (0..64): text exceeds 64 bytes"`.
  These checks are **skipped for PV 2** (Shelley) and enforced from PV 3 (Allegra) on. For text
  the length measured is `lengthWord8`, i.e. UTF-8 *bytes*, not characters. Note the ledger
  itself never chunks a bytestring at 64 bytes on encode; the 64-byte chunking rule a
  reimplementer may remember belongs to the Plutus `Data` `Serialise` instance, which lives
  outside this repo and reaches the ledger only through `PV1.Data`'s `DecCBOR`
  (`.../libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/EncCBOR.hs:453-456`,
  `toCBOR = Serialise.encode`).
- **Naive-implementation trap**: Enforcing the 64-byte metadata limit on Shelley (PV 2) blocks,
  which the Haskell node accepts; or counting characters instead of UTF-8 bytes.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:154-185`
  ```haskell
  decodeMetadatum = do
    dv <- getDecoderVersion
    let checkSizes = dv > natVersion @2
    ...
      TypeBytes -> do
        !ba <- decCBOR
        when (checkSizes && Prim.sizeofByteArray ba > 64) $
          decodeError "bytes .size (0..64): bytestring exceeds 64 bytes"
        return (B ba)
  ```
- **Consequence if wrong**: Shelley-era block rejected.
- **Test vector**: metadatum with a 65-byte bytestring → accepted at PV 2, rejected at PV 3.
- **Existing golden data**: NONE.

---

### CBOR-32: Metadatum rejects bignum tags 2/3 and every other non-basic token type
- **Severity**: VALIDITY
- **Applies to**: all eras (metadata)
- **Behaviour**: `decodeMetadatum` dispatches on `peekTokenType` and handles only
  `TypeUInt`, `TypeUInt64`, `TypeNInt`, `TypeNInt64`, `TypeBytes(Indef)`, `TypeString(Indef)`,
  `TypeListLen(64|Indef)`, `TypeMapLen(64|Indef)`. Everything else — including
  `TypeInteger` (which is what `cborg` reports for tag 2 / tag 3 bignums), booleans, null,
  floats and any other tag — falls through to
  `DecoderErrorCustom "metadata" "Unsupported token type <T>"`. The comment is explicit:
  *"We support -(2^64) .. 2^64-1, but not big integers / not even big integer representation of
  values within range"*.
- **Naive-implementation trap**: Accepting `c2 41 05` (bignum 5) as metadatum integer 5.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:159-165` and `:219-221`
  ```haskell
    tkty <- peekTokenType
    case tkty of
      -- We support -(2^64) .. 2^64-1, but not big integers
      -- not even big integer representation of values within range
      TypeUInt -> I <$> decodeInteger
      TypeUInt64 -> I <$> decodeInteger
      TypeNInt -> I <$> decodeInteger
      TypeNInt64 -> I <$> decodeInteger
      ...
      _ -> decodeError ("Unsupported token type " <> T.pack (show tkty))
  ```
- **Consequence if wrong**: block accepted that the Haskell node rejects.
- **Test vector**: metadata `{0: c2 41 05}` must fail at every PV.
- **Existing golden data**: NONE.

---

### CBOR-33: Metadatum re-encodes as DEFINITE length, preserves list/map ORDER and DUPLICATES
- **Severity**: VALIDITY
- **Applies to**: all eras (metadata)
- **Behaviour**: `Metadatum`'s `Map` constructor holds a **list of pairs**, not a `Map`. The
  encoder emits `encodeMapLen (length kvs)` and the pairs in stored order — duplicates and
  unsorted keys survive round-tripping through the model. The encoder is always definite-length
  (no 23 threshold), even when the input was indefinite. The original wire bytes are still
  preserved for hashing by the enclosing `TxAuxData` MemoBytes.
- **Naive-implementation trap**: Modelling `Metadatum.Map` as a Java `Map` (dropping duplicates
  and reordering), which changes the aux-data hash whenever the value is re-encoded.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:131-142`
  ```haskell
  encodeMetadatum (List xs) =
    encodeListLen (fromIntegral (length xs))
      <> mconcat [ encodeMetadatum x | x <- xs ]
  encodeMetadatum (Map kvs) =
    encodeMapLen (fromIntegral (length kvs))
      <> mconcat [ encodeMetadatum k <> encodeMetadatum v | (k, v) <- kvs ]
  ```
- **Consequence if wrong**: aux data hash mismatch → `ConflictingMetadataHash`.
- **Test vector**: metadatum `bf 01 02 01 03 ff` (indefinite map with a duplicate key) →
  decodes to `Map [(I 1, I 2), (I 1, I 3)]`, re-encodes as `a2 01 02 01 03`.
- **Existing golden data**: NONE.

---

### CBOR-34: MaryValue — ada-only encodes as a BARE integer; `[coin, {}]` is accepted pre-PV12 and normalises away
- **Severity**: VALIDITY
- **Applies to**: Mary+ (PV 4+)
- **Behaviour**: `encCBOR (MaryValue c ma)` emits `encCBOR c` alone when the multi-asset map is
  empty, and `[coin, multiasset]` otherwise. The decoder dispatches on `peekTokenType`:
  `TypeUInt`/`TypeUInt64` → ada-only; `TypeListLen`/`TypeListLen64`/`TypeListLenIndef` → pair;
  anything else fails with `"MaryValue: expected array or int, got …"`.
  Note `TypeNInt` is **not** accepted — a negative coin in a value is a decode failure, not a
  rule failure.
  Pre-PV12 the pair form permits an **empty** multi-asset map (`decodeMap`), so `[5, {}]` decodes
  to the same value as `05` but re-encodes as `05`. PV12 rejects it (`decodeNonEmptyMap`).
- **Naive-implementation trap**: Always emitting the pair form (breaks every ada-only output's
  bytes), or rejecting `[coin, {}]` before PV 12.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:295-304` and `:350-358`
  ```haskell
  decodeMaryValue = do
    tt <- peekTokenType
    case tt of
      TypeUInt -> inject . Coin . toInteger <$> decodeWord64
      TypeUInt64 -> inject . Coin . toInteger <$> decodeWord64
      TypeListLen -> decodeValuePair (toInteger <$> decodeWord64)
      TypeListLen64 -> decodeValuePair (toInteger <$> decodeWord64)
      TypeListLenIndef -> decodeValuePair (toInteger <$> decodeWord64)
      _ -> fail $ "MaryValue: expected array or int, got " ++ show tt
  ```
- **Consequence if wrong**: TxOut bytes differ → TxBody hash differs.
- **Test vector**: `MaryValue (Coin 5) mempty` → `05`. Decoding `82 05 a0` at PV 9 succeeds and
  yields the same value; at PV 12 it must fail with `"Empty Assets are not allowed"`.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/cddl/data/mary.cddl` (`value = coin/ [coin, multiasset<positive_coin>]`).

---

### CBOR-35: MultiAsset zero quantities — silently PRUNED before PV 9, REJECTED from PV 9
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Mary+ (PV 4+)
- **Behaviour**: Three regimes:
  - **PV 4..8**: `pruneZeroMultiAsset` — zero quantities and the resulting empty inner maps are
    silently dropped after decoding. `{policy: {name: 0}}` decodes to `mempty`.
  - **PV 9..11**: outer map may be empty (`decodeMap`), inner maps must be **non-empty**
    (`"Empty Assets are not allowed"`), quantities must be **non-zero**
    (`"MultiAsset cannot contain zeros"`).
  - **PV 12**: the **outer** map must also be non-empty.
  All versions additionally enforce `isMultiAssetSmallEnough` → `"MultiAsset is too big to compact"`.
- **Naive-implementation trap**: Rejecting zeros on a Mary/Alonzo/Babbage block (which the
  Haskell node prunes and accepts).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:327-348`
  ```haskell
  decodeMultiAsset decodeAmount = do
    ma <-
      ifDecoderVersionAtLeast (natVersion @12) decodeDijkstra
        $ ifDecoderVersionAtLeast (natVersion @9) decodeConway decodeWithPrunning
    ma <$ unless (isMultiAssetSmallEnough ma) (fail "MultiAsset is too big to compact")
    where
      decodeConway = MultiAsset <$> decodeMap decCBOR (decodeNonEmptyMap decodeNonZeroAmount)
      decodeDijkstra = MultiAsset <$> decodeNonEmptyMap (decodeNonEmptyMap decodeNonZeroAmount)
      decodeWithPrunning =
        pruneZeroMultiAsset . MultiAsset <$> decodeMap decCBOR (decodeMap decCBOR decodeAmount)
  ```
  size bound at `.../Mary/Value.hs:721-724`:
  ```haskell
  isMultiAssetSmallEnough (MultiAsset ma) =
    44 * getSum (foldMap' (Sum . length) ma) + 28 * length ma <= 65535
  ```
- **Consequence if wrong**: chain divergence at the Mary..Babbage segment.
- **Test vector**: mint field `a1 <policy28> a1 40 00` (empty asset name, quantity 0):
  PV 7 → decodes to `mempty`; PV 9 → `"MultiAsset cannot contain zeros"`.
- **Existing golden data**: NONE.

---

### CBOR-36: The mint quantity decoder rejects bignums and bounds to Int64
- **Severity**: VALIDITY
- **Applies to**: Mary+ (TxBody key 9)
- **Behaviour**: `decodeIntegerBounded64` peeks the token type and accepts only major types 0
  and 1 (`TypeUInt`, `TypeUInt64`, `TypeNInt`, `TypeNInt64`) — **tag 2 / tag 3 bignums are
  rejected** with `"expected major type 0 or 1 when decoding mint field"`. It then bounds the
  value to `[minBound::Int64, maxBound::Int64]`. Values inside a `MaryValue` (as opposed to
  the mint field) use `toInteger <$> decodeWord64`, i.e. unsigned only.
- **Naive-implementation trap**: Using a generic `BigInteger` CBOR decoder, which accepts
  `c2 …`/`c3 …` and unbounded magnitudes.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:363-389`
  ```haskell
  -- Note: we do not use `decodeInt64` from the cborg library here because the
  -- implementation contains "-- TODO FIXME: overflow"
  decodeIntegerBounded64 = do
    tt <- peekTokenType
    case tt of
      TypeUInt -> pure (); TypeUInt64 -> pure ()
      TypeNInt -> pure (); TypeNInt64 -> pure ()
      _ -> fail "expected major type 0 or 1 when decoding mint field"
    x <- decodeInteger
    if minval <= x && x <= maxval then pure x else fail $ …
  ```
- **Consequence if wrong**: tx accepted that the Haskell node rejects (DoS surface).
- **Test vector**: mint quantity `c2 49 01 00 00 00 00 00 00 00 00` (2^64 as a bignum) must fail.
  `1b 7fffffffffffffff` (Int64 max) must succeed; `1b 8000000000000000` must fail with the
  overflow message.
- **Existing golden data**: NONE.

---

### CBOR-37: `AssetName` is bounded at 32 bytes with a specific error, and it is a bare bytestring
- **Severity**: VALIDITY
- **Applies to**: Mary+
- **Behaviour**: `> 32` bytes → `DecoderErrorCustom "asset name exceeds 32 bytes:" <hex>`.
  The bound is on the decoded bytes, so a PV12 chunked bytestring is measured after
  concatenation.
- **Naive-implementation trap**: Enforcing 32 *characters*, or not enforcing at all.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:126-135`
  ```haskell
  instance DecCBOR AssetName where
    decCBOR = do
      an <- decCBOR
      if SBS.length an > 32
        then
          cborError $
            DecoderErrorCustom "asset name exceeds 32 bytes:" $
              assetNameToTextAsHex $ AssetName an
        else pure $ AssetName an
  ```
- **Consequence if wrong**: tx accepted that the Haskell node rejects.
- **Test vector**: 33-byte asset name → failure; 32-byte → success.
- **Existing golden data**: NONE.

---

### CBOR-38: Address decoding — pre-Babbage tolerated trailing garbage and CROPPED it; the compact form differs from the received bytes
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras; the pivots are PV 7 (Babbage) and PV 9 (Conway)
- **Behaviour**: Three regimes selected in `fromCborBothAddr`:
  - **PV < 7**: `fromCborBackwardsBothAddr` — the address blob is *not* required to be fully
    consumed. The decoder tracks `bytesConsumed` and stores the **cropped** prefix as the
    compact address, throwing away the trailing garbage. Bogus pointers are normalised.
  - **PV 7..8**: `fromCborRigorousBothAddr True` — full consumption required, pointers still
    lenient (normalised).
  - **PV >= 9**: `fromCborRigorousBothAddr False` — full consumption and strict pointers.
  Additionally, whenever the address is a `StakeRefPtr`, the *compact* form is recomputed by
  `compactAddr addr` rather than kept from the wire — so a `Ptr` encoded with redundant
  continuation bytes is silently re-normalised.
- **Naive-implementation trap**: A single strict address parser. Historical mainnet UTxO
  entries contain addresses with trailing garbage; rejecting them makes the node unable to sync.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:459-503`
  ```haskell
  fromCborBothAddr = do
    (addr, cAddr) <-
      ifDecoderVersionAtLeast (natVersion @7)
        ( ifDecoderVersionAtLeast (natVersion @9)
            (fromCborRigorousBothAddr False)
            (fromCborRigorousBothAddr True) )
        fromCborBackwardsBothAddr
    let cAddrNormalized = case addr of
          Addr _ _ (StakeRefPtr _) -> compactAddr addr
          _ -> cAddr
    pure (addr, cAddrNormalized)
  ```
  and `.../Address.hs:490-503`:
  ```haskell
  -- | Prior to Babbage era we did not check if a binary blob representing an address was
  -- fully consumed, so unfortunately we must preserve this behavior. ...
  fromCborBackwardsBothAddr = do
    sbs <- decCBOR
    flip evalStateT 0 $ do
      addr <- decodeAddrStateLenientT True True sbs
      bytesConsumed <- get
      let sbsCropped = SBS.toShort $ BS.take bytesConsumed $ SBS.fromShort sbs
      pure (addr, UnsafeCompactAddr sbsCropped)
  ```
- **Consequence if wrong**: cannot replay mainnet history; UTxO hash divergence.
- **Test vector**: a valid enterprise address followed by one garbage byte, wrapped in a CBOR
  bytestring. PV 5 → decodes, compact form is the 29-byte prefix. PV 7 → fails with
  `Decoding Addr: Left over bytes: 1`.
- **Existing golden data**: NONE in this repo's golden dirs (see the address round-trip specs in
  `libs/cardano-ledger-core/test`).

---

### CBOR-39: `Ptr` components that overflow are normalised to `Ptr 0 0 0` before PV 9
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: pointer addresses and the `Ptr` CBOR group, PV < 9
- **Behaviour**: `decodePtrLenient` decodes three unbounded 7-bit-varint `Word64`s and calls
  `mkPtrNormalized`, which returns `Ptr (SlotNo32 0) (TxIx 0) (CertIx 0)` if **any** component
  does not fit its target width (`Word32` slot, `Word16` txIx, `Word16` certIx). From PV 9 the
  strict decoder is used, which fails instead. The same split exists for the CBOR-group `Ptr`
  (`decPtrStrict` vs `decPtrNormalized`).
- **Naive-implementation trap**: Failing on overflow at PV < 9, or clamping to `maxBound`
  instead of collapsing to all-zeros.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:279-285`
  ```haskell
  mkPtrNormalized :: Word64 -> Word64 -> Word64 -> Ptr
  mkPtrNormalized slotNo txIx certIx =
    fromMaybe (Ptr (SlotNo32 0) (TxIx 0) (CertIx 0)) $ do
      slotNo32 <- integralToBounded slotNo
      txIx16 <- integralToBounded txIx
      certIx16 <- integralToBounded certIx
      pure $ Ptr (SlotNo32 slotNo32) (TxIx txIx16) (CertIx certIx16)
  ```
  and `.../Credential.hs:360-364`;
  the "only to preserve old buggy behavior" note at
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:874-883`.
- **Consequence if wrong**: staking-reward divergence for pointer addresses.
- **Test vector**: pointer address with slot varint encoding `2^33`. PV 5 → `Ptr 0 0 0`;
  PV 9 → decode failure (`Decoding SlotNo: More than 32bits was supplied`).
- **Existing golden data**: NONE.

---

### CBOR-40: The 7-bit varint used inside pointer addresses has width checks on the FIRST byte
- **Severity**: VALIDITY
- **Applies to**: PV >= 7 (strict pointer decoding)
- **Behaviour**: `decodeVariableLengthWord32` allows at most 5 continuation groups and, on the
  last group, additionally checks the *first* byte satisfies `b0 .&. 0b11110000 == 0b10000000`,
  failing with `"More than 32bits was supplied"`. `decodeVariableLengthWord16` uses
  `0b11111100 == 0b10000000` and 3 groups. `decodeVariableLengthWord64` (the legacy path)
  has **no bound at all** — it loops via `fix`.
- **Naive-implementation trap**: A generic LEB128-style varint reader with no leading-bit check;
  redundant-encoding inputs would then be accepted at PV ≥ 7.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:858-872`
  ```haskell
  decodeVariableLengthWord32 name buf = do
    off0 <- get
    let d7 = decode7BitVarLength name buf
        d7last acc = do
          res <- decode7BitVarLength name buf (\_ -> failDecoding name "too many bytes.") acc
          -- Only while decoding the last 7bits we check if there was too many
          -- bits supplied at the beginning.
          unless (bufUnsafeIndex buf off0 .&. 0b11110000 == 0b10000000) $
            failDecoding name "More than 32bits was supplied"
          pure res
    d7 (d7 (d7 (d7 d7last))) 0
  ```
- **Consequence if wrong**: address accepted that the Haskell node rejects.
- **Test vector**: pointer whose slot is `90 80 80 80 00` (redundant leading group) must fail at PV 7.
- **Existing golden data**: NONE.

---

### CBOR-41: Rational — tag 30 added at PV 9, denominator checks differ by version
- **Severity**: VALIDITY
- **Applies to**: every `UnitInterval` / `NonNegativeInterval` / `Rational` field
- **Behaviour**:
  - Encode: `encodeTag 30 <> [num, den]` from PV 9; bare `[num, den]` before.
  - Decode: PV 1 requires **exact** list length 2 and rejects `d <= 0` with
    `DecoderErrorCustom "Rational" "invalid denominator"`. PV 2..8 allows definite or indefinite
    framing and rejects only `d == 0` with `"Denominator cannot be zero"` — a **negative
    denominator is accepted** at PV ≥ 2. PV ≥ 9 additionally `allowTag 30` (permitted, not required).
  - There is a prepared-but-unused `_decodeRationalFuture` that would *enforce* the tag from PV 10.
- **Naive-implementation trap**: Requiring tag 30 at PV ≥ 9 (untagged is still valid), or
  rejecting negative denominators at PV ≥ 2.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:464-483` and `:518-526`;
  encoder `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:301-306`
  ```haskell
  encodeRatio encodeNumeric r =
    ifEncodingVersionAtLeast (natVersion @9)
      (encodeRatioWithTag encodeNumeric r)
      (encodeRatioNoTag encodeNumeric r)
  ```
- **Consequence if wrong**: PParams / PParamsUpdate bytes differ → governance action hash differs.
- **Test vector**: `1 % 2` → PV 8: `82 01 02`; PV 9: `d8 1e 82 01 02`.
  Decoding `82 01 02` at PV 9 must succeed. Decoding `82 01 20` (denominator −1) must succeed at
  PV 2 and fail at PV 1.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/pparams.json` (JSON, not CBOR).

---

### CBOR-42: `allowTag` fails on a *different* tag; `assertTag` fails on *no* tag
- **Severity**: VALIDITY
- **Applies to**: every "optional tag" site (set tag 258, rational tag 30)
- **Behaviour**: `allowTag t` peeks; if there is no tag it does nothing; if there is a tag it
  consumes it and **fails unless it equals `t`**. So a set encoded with, say, tag 259 is a
  decode failure, not "an untagged array preceded by an unknown tag".
- **Naive-implementation trap**: Skipping any tag, or ignoring unexpected tags.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1338-1345`
  ```haskell
  allowTag :: Word -> Decoder s ()
  allowTag tagExpected = do
    mTagReceived <- decodeTagMaybe
    forM_ mTagReceived $ \tagReceived ->
      unless (tagReceived == (fromIntegral tagExpected :: Word64)) $
        fail $
          "Expecteg tag " <> show tagExpected <> " but got tag " <> show tagReceived
  ```
  (note the typo "Expecteg" is in the real error string).
- **Consequence if wrong**: tx accepted that the Haskell node rejects.
- **Test vector**: `d9 0103 83 01 02 03` (tag 259 + array) decoded as `Set Int` at PV 9 must fail.
- **Existing golden data**: NONE.

---

### CBOR-43: `Maybe`/`StrictMaybe` are encoded as a 0- or 1-element ARRAY, not `null`
- **Severity**: VALIDITY
- **Applies to**: all eras; but several specific fields use the `null` variant instead
- **Behaviour**: `encodeMaybe`/`encodeStrictMaybe`: `Nothing → 80`, `Just x → 81 <x>`.
  The `null` variants (`encodeNullMaybe`, `encodeNullStrictMaybe`) are used explicitly at
  specific sites — the Dijkstra block body's leios/peras certs, Dijkstra TxBody key 24's map
  values, and the tx-level `auxiliary_data/ nil`. `decodeMaybe` requires exact-length arrays at
  PV < 2 and allows indefinite from PV 2; `decodeStrictMaybe` always allows both, because
  "Byron never used `StrictMaybe`".
- **Naive-implementation trap**: Encoding optionals as `f6` (null) uniformly.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:318-343`
  ```haskell
  encodeMaybe encodeValue = \case
    Nothing -> encodeListLen 0
    Just x -> encodeListLen 1 <> encodeValue x
  -- | Alternative way to encode a Maybe type.
  -- /Note/ - this is not the default method for encoding `Maybe`, use `encodeMaybe` instead
  encodeNullMaybe encodeValue = \case
    Nothing -> encodeNull
    Just x -> encodeValue x
  ```
  and `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:615-619`.
- **Consequence if wrong**: field bytes differ → hash differs.
- **Test vector**: `SNothing :: StrictMaybe Coin` → `80`; `SJust (Coin 1)` → `81 01`.
- **Existing golden data**: `eras/*/impl/golden/tx.cbor`.

---

### CBOR-44: PV 12 relaxes fixed-arity records to accept indefinite arrays — but only where a decoder was explicitly changed
- **Severity**: VALIDITY
- **Applies to**: PV 12 (Dijkstra)
- **Behaviour**: A large set of decoders gained a PV-12 branch that swaps `decodeListLenOf n`
  (definite only) for `decodeRecordNamed "…" (const n)` (definite or indefinite + break).
  Confirmed sites: tuples `(a,b)` / `(a,b,c)`
  (`.../Decoding/DecCBOR.hs:287-296`), `CertifiedVRF` (`.../DecCBOR.hs:634-641`),
  `ExUnits` and `Prices` (`.../Plutus/ExUnits.hs:208-243`), `Datum`
  (`.../Plutus/Data.hs:303-318`), `Credential` (`.../Credential.hs:327-344`), `Nonce`
  (`.../BaseTypes.hs:582-596`), `Anchor` (`.../BaseTypes.hs:1005-1010`), `DRep`
  (`.../DRep.hs:92`), `Delegatee` (`.../Conway/TxCert.hs:419`), `ValidityInterval`
  (`.../Allegra/Scripts.hs:155`), `MaryValue` (`.../Mary/Value.hs:308`), and the whole Conway
  governance procedure family (`.../Conway/Governance/Procedures.hs:183, 489, 561, 630, 929, 1038`).
  This list is exact and exhaustive for `natVersion @12` in `libs/cardano-ledger-core/src` and
  `eras/*/impl/src`; anything **not** on it still requires definite framing at PV 12.
- **Naive-implementation trap**: Blanket-accepting indefinite arrays at PV 12 (or nowhere).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:287-296`
  ```haskell
  -- | Decode a tuple-shaped CBOR list of fixed arity. Starting at protocol
  -- version 12 we additionally accept indefinite-length list encoding.
  decodeTuple :: Int -> Decoder s a -> Decoder s a
  decodeTuple n body =
    ifDecoderVersionAtLeast
      (natVersion @12)
      (decodeRecordNamed "Tuple" (const n) body)
      (decodeListLenOf n *> body)
  ```
- **Consequence if wrong**: block accepted/rejected inconsistently at the Dijkstra boundary.
- **Test vector**: `9f 00 <keyhash> ff` (indefinite `Credential`) → fails at PV 11, succeeds at PV 12.
- **Existing golden data**: NONE.

---

### CBOR-45: `decodeAnnSet` — tag allowed from PV 9, duplicates rejected only from PV 12
- **Severity**: VALIDITY
- **Applies to**: annotator-decoded sets (native scripts, Plutus scripts in witness sets)
- **Behaviour**: The tag is *allowed* from PV 9 (`whenDecoderVersionAtLeast (natVersion @9) $
  allowTag setTag`) but duplicates are only rejected from PV 12 — three protocol versions later
  than the ordinary `decodeSet` (CBOR-02). So a Conway witness set (PV 9..11) with a duplicated
  script is accepted.
- **Naive-implementation trap**: Applying the PV-9 duplicate rule of `decodeSet` to
  annotator-decoded sets.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Annotated.hs:233-247`
  ```haskell
  -- | Starting with protocol version 12 this decoder matches the length of a list with the size of
  -- the Set in order to enforce there are no duplicates.
  decodeAnnSet dec = do
    whenDecoderVersionAtLeast (natVersion @9) $
      allowTag setTag
    xs <- decodeList dec
    v <- getDecoderVersion
    pure $ do
      s <- Set.fromList <$> sequence xs
      when (v >= natVersion @12 && Set.size s /= length xs) $
        Annotator $ const (Left $ DecoderErrorCustom "Set" "Duplicates detected")
      pure s
  ```
- **Consequence if wrong**: witness set rejected on Conway that the Haskell node accepts.
- **Test vector**: witness set field 1 (native scripts) with the same script twice →
  accepted at PV 9/10/11, rejected at PV 12.
- **Existing golden data**: NONE.

---

### CBOR-46: `Url` / `DnsName` byte bound rises from 64 to 128 at PV 9
- **Severity**: VALIDITY
- **Applies to**: pool metadata URLs, relay DNS names, anchors
- **Behaviour**: `textDecCBOR 64` before PV 9, `textDecCBOR 128` from PV 9. The bound is on
  UTF-8 bytes.
- **Naive-implementation trap**: One constant for all eras.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:679-696`
  ```haskell
  instance DecCBOR Url where
    decCBOR =
      Url
        <$> ifDecoderVersionAtLeast (natVersion @9) (textDecCBOR 128) (textDecCBOR 64)
  ```
- **Consequence if wrong**: pool registration certificate rejected/accepted inconsistently.
- **Test vector**: a 100-byte URL → fails at PV 8, succeeds at PV 9.
- **Existing golden data**: NONE.

---

### CBOR-47: CostModels decoding becomes fully lenient at PV 9 — length checks only exist before that
- **Severity**: VALIDITY
- **Applies to**: PParams / PParamsUpdate cost models
- **Behaviour**: Before PV 9, a cost model must be an array of **exactly**
  `costModelInitParamCount lang` integers, and only PlutusV1/V2 are decodable at all
  (`"Legacy CostModel decoding is not supported for <lang> language version"`).
  From PV 9 the decoder accepts arrays of any length and stores unrecognised language
  keys in `costModelsUnknown` rather than failing.
- **Naive-implementation trap**: Enforcing exact parameter counts at PV 9+, which would reject
  a valid governance action that extends a cost model.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:339-362`
  ```haskell
  -- | Prior to version 9, each 'CostModel' was expected to be serialized as an array of
  -- integers of a specific length (depending on the version of Plutus).  Starting in
  -- version 9, we allow the decoders to accept lists longer or shorter than what they
  -- require, so that new fields can be added in the future. ...
  decodeCostModel lang = do
    ifDecoderVersionAtLeast (natVersion @9) decodeCostModelLenient (decodeCostModelLegacy lang)
  ```
- **Consequence if wrong**: governance action rejected → chain divergence.
- **Test vector**: `{0: [1,2,3]}` as CostModels → fails at PV 8 (wrong count), succeeds at PV 9.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/pparams.json`.

---

### CBOR-48: `ExUnits` fields are bounded by `maxBound :: Int64` even though the type is `Natural`
- **Severity**: VALIDITY
- **Applies to**: Alonzo+
- **Behaviour**: Each `ExUnits` component is decoded as `Word64` and then rejected if it exceeds
  `maxBound :: Int64` with `DecoderErrorCustom "ExUnits field" "values must not exceed maxBound :: Int64"`.
- **Naive-implementation trap**: Using an unsigned 64-bit bound.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:217-226`
  ```haskell
        decNat :: Decoder s Natural
        decNat = do
          x <- decCBOR
          when (x > fromIntegral (Prelude.maxBound :: Int64))
            ( cborError $ DecoderErrorCustom "ExUnits field" "values must not exceed maxBound :: Int64" )
          pure $ wordToNatural x
  ```
- **Consequence if wrong**: redeemer accepted that the Haskell node rejects.
- **Test vector**: `82 1b 8000000000000000 00` → must fail.
- **Existing golden data**: NONE.

---

### CBOR-49: `decodeFull` rejects leftover bytes; `unsafeDeserialize` does NOT
- **Severity**: VALIDITY
- **Applies to**: all top-level decode entry points
- **Behaviour**: `decodeFullDecoder` returns `DecoderErrorLeftover` if the input is not consumed
  in full. `unsafeDeserialize` deliberately does not — its Haddock says so. Every network-facing
  decode path goes through `decodeFull*`.
- **Naive-implementation trap**: A parser that stops at the first complete value and ignores
  trailing bytes, admitting mutated transactions that the Haskell node rejects.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding.hs:120-127`
  ```haskell
  decodeFullDecoder version lbl decoder bs =
    case deserialiseDecoder version decoder bs of
      Right (x, leftover) ->
        if BS.null leftover
          then pure x
          else Left $ DecoderErrorLeftover lbl leftover
      Left (e, _) -> Left $ DecoderErrorDeserialiseFailure lbl e
  ```
- **Consequence if wrong**: tx-id malleability / DoS.
- **Test vector**: any valid tx CBOR with one appended `00` byte must be rejected.
- **Existing golden data**: `eras/*/impl/golden/tx.cbor` + one appended byte.

---

### CBOR-50: `decodeVector` chunks allocation to avoid a length-driven DoS
- **Severity**: DoS
- **Applies to**: all `Vector` fields
- **Behaviour**: The decoder reads the declared length, compares it against `peekAvailable`
  (bytes still buffered), and if the length exceeds what is available it allocates in chunks of
  `max limit 128` rather than trusting the declared length. A naive `new T[declaredLength]`
  lets a 9-byte input request a 2^64-element array.
- **Naive-implementation trap**: Pre-allocating from the CBOR length header.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1107-1126`
  ```haskell
  decodeContainerSkelWithReplicate decodeLen replicateFun concatList = do
    -- ... We don't want to use replicateFun directly on the result of decodeLen since this
    -- might lead to DOS attack (attacker providing a huge value for length). ...
    sz <- decodeLen
    limit <- peekAvailable
    if sz <= limit
      then replicateFun sz
      else do
        let chunkSize = max limit 128
            (d, m) = sz `divMod` chunkSize
        containers <- sequence $ replicateFun m : replicate d (replicateFun chunkSize)
        return $! concatList containers
  ```
- **Consequence if wrong**: remote OOM.
- **Test vector**: `9a ffffffff <no further bytes>` decoded as a vector must fail without
  allocating 4 G elements.
- **Existing golden data**: NONE.

---

### CBOR-51: `OutputVRF` length is only checked from PV 12
- **Severity**: VALIDITY
- **Applies to**: block headers, PV 12+
- **Behaviour**: Before PV 12 an `OutputVRF` of any byte length decodes successfully; from PV 12
  it must equal `sizeOutputVRF` for the algorithm, else
  `"OutputVRF is expected to be N bytes, but received M"`.
- **Naive-implementation trap**: Always length-checking (rejects historical headers).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:620-629`
  ```haskell
  instance VRFAlgorithm v => DecCBOR (OutputVRF v) where
    decCBOR = do
      ba <- decCBOR
      whenDecoderVersionAtLeast (natVersion @12) $ do
        let len = fromIntegral @Int @Word $ Prim.sizeofByteArray ba
            vrfOutputLen = sizeOutputVRF (Proxy :: Proxy v)
        when (len /= vrfOutputLen) $
          fail $
            "OutputVRF is expected to be " <> show vrfOutputLen <> " bytes, but received " <> show len
  ```
- **Consequence if wrong**: header rejected that the Haskell node accepts.
- **Test vector**: header with a 31-byte VRF output → accepted at PV 11, rejected at PV 12.
- **Existing golden data**: NONE.

---

### CBOR-52: Mempool transactions on the wire are wrapped in tag 24 (CBOR-in-CBOR)
- **Severity**: INTEROP
- **Applies to**: node-to-node / node-to-client TxSubmission
- **Behaviour**: `ToCBOR (GenTx (ShelleyBlock proto era))` is `wrapCBORinCBOR toCBOR tx`, i.e.
  `tag 24 || bytes(<tx cbor>)`. The tx id is **not** transmitted — it is recomputed. The
  advertised wire size accounts for the tag (2 bytes) plus the bytestring header (1/2/3/5 bytes).
- **Naive-implementation trap**: Sending the bare tx CBOR on the mempool protocol.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:256-266`
  ```haskell
  instance ShelleyCompatible proto era => ToCBOR (GenTx (ShelleyBlock proto era)) where
    -- No need to encode the 'TxId', it's just a hash of the 'SL.TxBody' inside
    -- 'SL.Tx', so it can be recomputed.
    toCBOR (ShelleyTx _txid tx) = wrapCBORinCBOR toCBOR tx
  ```
  and the size accounting at `.../Mempool.hs:507-516`.
- **Consequence if wrong**: peers cannot parse submitted transactions.
- **Test vector**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:511-516` gives the exact overhead table.
- **Existing golden data**: NONE.

---

### CBOR-53: `Credential` serialisation is deliberately UNVERSIONED (node-to-client compatibility)
- **Severity**: INTEROP
- **Applies to**: all eras
- **Behaviour**: The `ToCBOR`/`FromCBOR` (plain) instances pin `shelleyProtVer` (= 2)
  regardless of the actual era, with an explicit `NOTE` saying the encoding must not change
  without a coordinated consensus change. The versioned `EncCBOR` is a plain
  `encodeListLen 2 <> tag <> hash`, with only the PV-12 indefinite relaxation on the decode side.
- **Naive-implementation trap**: Threading the current version into node-to-client credential
  encodings.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:319-325` and `:346-351`
  ```haskell
  -- NOTE: Credential serialization is unversioned, because it is needed for node-to-client
  -- communication. It would be ok to change it in the future, but that will require change
  -- in consensus
  instance EncCBOR (Credential kr) where
    encCBOR = \case
      KeyHashObj kh -> encodeListLen 2 <> encCBOR (0 :: Word8) <> encCBOR kh
      ScriptHashObj hs -> encodeListLen 2 <> encCBOR (1 :: Word8) <> encCBOR hs
  ```
- **Consequence if wrong**: node-to-client query results differ.
- **Test vector**: `KeyHashObj h` → `82 00 58 1c <28 bytes>` at every version.
- **Existing golden data**: NONE.

---

### CBOR-54: `Sum`/`Rec` encodings — sum constructors are `[tag, fields…]` with the tag counted in the array length
- **Severity**: VALIDITY
- **Applies to**: every sum type encoded with the Coders DSL (certificates, gov actions, scripts, …)
- **Behaviour**: `encodeCountPrefix n (Sum _ tag) = encodeListLen (n + 1) <> encodeWord tag`.
  The array length is *fields + 1*. The dual `decodeRecordSum` decodes the word, then the
  handler returns the **expected total size including the tag**, and `matchSize` compares it
  against the actual list length. `decodeRecordSum` accepts indefinite framing at all versions
  (it goes through `decodeListLikeT`, which checks for the break token instead).
- **Naive-implementation trap**: Emitting `[tag, [fields]]`, or forgetting the +1 in the length.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Coders.hs:197`
  and `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:660-699`.
- **Consequence if wrong**: certificate/gov-action bytes differ → TxBody hash differs.
- **Test vector**: `Datum (DatumHash h)` → `82 00 58 20 <32 bytes>` (2-element array: tag 0 + hash).
- **Existing golden data**: `eras/*/impl/golden/tx.cbor`.

---

### CBOR-55: `Nonce` is a sum whose *nothing* case is a 1-element array
- **Severity**: VALIDITY
- **Applies to**: all eras
- **Behaviour**: `NeutralNonce → 81 00`, `Nonce n → 82 01 <hash>`. Not `f6`, not `80`.
- **Naive-implementation trap**: Encoding the neutral nonce as null or as an empty array.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:576-580`
  ```haskell
  instance EncCBOR Nonce where
    encCBOR NeutralNonce = encodeListLen 1 <> encCBOR (0 :: Word8)
    encCBOR (Nonce n) = encodeListLen 2 <> encCBOR (1 :: Word8) <> encCBOR n
  ```
- **Consequence if wrong**: PParams / extraEntropy bytes differ.
- **Test vector**: `NeutralNonce` → `81 00`.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/golden/pparams.json` (JSON view only).

---

### CBOR-56: `IPv4`/`IPv6` are encoded LITTLE-ENDIAN inside a bytestring
- **Severity**: VALIDITY
- **Applies to**: pool relays, all eras
- **Behaviour**: `ipv4ToBytes = BSL.toStrict . runPut . putWord32le . fromIPv4w` — the four
  address octets are emitted **little-endian**, i.e. reversed relative to the usual network byte
  order. IPv6 is four little-endian `Word32`s in order.
- **Naive-implementation trap**: Writing the address in network byte order (the "obvious" choice).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:563-578`
  ```haskell
  ipv4ToBytes :: IPv4 -> BS.ByteString
  ipv4ToBytes = BSL.toStrict . runPut . putWord32le . fromIPv4w
  encodeIPv4 = encodeBytes . ipv4ToBytes
  ipv6ToBytes ipv6 = BSL.toStrict . runPut $ do
    let (w1, w2, w3, w4) = fromIPv6w ipv6
    putWord32le w1
    putWord32le w2
    putWord32le w3
    putWord32le w4
  ```
  Changelog note that the decoders "reject leftover bytes unconditionally, regardless of
  protocol version": `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/CHANGELOG.md:28`.
- **Consequence if wrong**: pool relay bytes differ → pool registration hash differs.
- **Test vector**: `1.2.3.4` → `44 04 03 02 01`.
- **Existing golden data**: NONE.

---

### CBOR-57: `UTCTime` is a 3-element `[year, dayOfYear, picoseconds]` record
- **Severity**: COSMETIC
- **Applies to**: Byron-era / genesis structures
- **Behaviour**: Not tag 0 / tag 1 (RFC 8949 date-time). It is
  `encodeListLen 3 <> encodeInteger year <> encodeInt dayOfYear <> encodeInteger picos`.
  Decoding requires exactly 3 elements (definite at PV < 2, definite-or-indefinite from PV 2).
- **Naive-implementation trap**: Using standard CBOR date-time tags.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:549-557`
  and `.../Decoding/Decoder.hs:1312-1328`.
- **Consequence if wrong**: genesis hash mismatch.
- **Test vector**: `1970-01-01T00:00:00Z` → `83 19 07b2 01 00`.
- **Existing golden data**: NONE.

---

### CBOR-58: `SlotNo`, `BlockNo` and `WithOrigin` go through the `serialise` package, not `EncCBOR`
- **Severity**: INTEROP
- **Applies to**: all eras
- **Behaviour**: `EncCBOR SlotNo = fromPlainEncoding . Serialise.encode` — the encoding is
  whatever `Codec.Serialise` does for `Word64` (a bare unsigned integer), and it is **not**
  version-dependent. `WithOrigin t` likewise. There is a `TODO: Remove usage of 'serialise'
  package` at the site.
- **Naive-implementation trap**: Assuming `WithOrigin` follows the ledger's `Maybe` convention
  (`80`/`81 x`). `Serialise`'s `Maybe` encoding is a *different* shape.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/EncCBOR.hs:431-446`
  ```haskell
  -- TODO: Remove usage of 'serialise' package
  instance EncCBOR SlotNo where
    encCBOR = fromPlainEncoding . Serialise.encode

  instance Serialise.Serialise t => EncCBOR (WithOrigin t) where
    encCBOR = fromPlainEncoding . Serialise.encode
  ```
  Note this **conflicts** with `encodeWithOrigin` (`.../Encoder.hs:311-312`), which uses the
  `Maybe` list convention. Both exist; call sites choose.
- **Consequence if wrong**: ledger-state / query serialisation mismatch.
- **Test vector**: `SlotNo 5` → `05`.
- **Existing golden data**: NONE.

---

### CBOR-59: `Natural` encoding round-trips through `Integer`, and `decodeNatural` rejects negatives after the fact
- **Severity**: VALIDITY
- **Applies to**: all eras
- **Behaviour**: `encCBOR @Natural = encCBOR . toInteger` (so large values become bignums via
  `cborg`'s `encodeInteger`), and `decodeNatural` decodes an `Integer` and then fails with
  `DecoderErrorCustom "Natural" "got a negative number"`. So a `Natural` field **does** accept
  tag 2 bignums, unlike the mint field (CBOR-36) and metadata (CBOR-32).
- **Naive-implementation trap**: Assuming a uniform "no bignums" rule across the ledger.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1463-1469`
  ```haskell
  decodeNatural :: Decoder s Natural
  decodeNatural = do
    !n <- decodeInteger
    if n >= 0
      then return $! fromInteger n
      else cborError $ DecoderErrorCustom "Natural" "got a negative number"
  ```
  encoder: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/EncCBOR.hs:187-188`.
- **Consequence if wrong**: field accepted/rejected inconsistently.
- **Test vector**: `c2 49 010000000000000000` (2^64) decoded as `Natural` succeeds; as a mint
  quantity fails.
- **Existing golden data**: NONE.

---

### CBOR-60: Byron addresses are recognised by the leading byte `0x82` and decoded as full Byron CBOR
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: bootstrap (Byron) addresses in all eras
- **Behaviour**: The address header discriminator is `headerByron = 0b10000010` (0x82), i.e.
  the CBOR `array(2)` head that every Byron address begins with. If the first byte is exactly
  `0x82`, the *whole* buffer is handed to `decodeFull' byronProtVer` as a Byron `Address`.
  Otherwise the top nibble must satisfy `header .&. 0b10001110 == 0` (`headerNonShelleyBits =
  headerByron .|. 0b00001100`), else
  `"Invalid header. Unused bits are not suppose to be set: …"`.
- **Naive-implementation trap**: Treating the address as an opaque blob keyed only on the low
  nibble, or missing that Byron addresses are self-delimiting CBOR embedded in the blob.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:546-556`
  ```haskell
  -- | Every Byron address starts with @[TkListLen 2]@, which encodes as 130 (or 0x80)
  headerByron :: Header
  headerByron = 0b10000010 -- 0x80

  isByronAddress :: Header -> Bool
  isByronAddress = (== headerByron)

  headerNonShelleyBits :: Header
  headerNonShelleyBits = headerByron .|. 0b00001100
  ```
  (note the comment's "0x80" is wrong; `0b10000010` is 0x82 — another documentation trap)
  and `.../Address.hs:655-674`.
- **Consequence if wrong**: cannot decode Byron UTxO / bootstrap witnesses.
- **Test vector**: any mainnet Byron address bytes; header byte must be `0x82`.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/` and
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/crypto/golden/`.

---

### CBOR-61: Redeemers switch from a LIST of flat records to a MAP at PV 9, and the list form is forbidden at PV 12
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo+ (TxWits key 5)
- **Behaviour**:
  - **Encode, PV < 9**: `encodeFoldableEncoder` over `Map.toAscList rs` — a CBOR array whose
    elements are **flat 4-element arrays** `[purposeTag, index, data, exUnits]`
    (`encodeListLen (listLen ptr + 2)` with `listLen = 2` for `AlonzoPlutusPurpose`).
    The 23 threshold applies to the outer array.
  - **Encode, PV >= 9**: `encCBOR rs` on the `Map` — a CBOR **map** whose key is the purpose
    encoded via `CBORGroup`, i.e. a **2-element array `[tag, index]`**, and whose value is a
    **2-element array `[data, exUnits]`**.
  - **Decode, PV < 9**: list only.
  - **Decode, PV 9..11**: `peekTokenType` — `TypeMapLen`/`TypeMapLenIndef` → map form,
    **anything else** → list form. So both are accepted.
  - **Decode, PV >= 12**: non-map input fails with
    `"List encoding of redeemers not supported starting with PV 12"`.
- **Naive-implementation trap**: Implementing only the map form, or assuming the flat list
  entries are `[[tag,index], data, exUnits]` (3 elements) rather than flat 4.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:160-172`
  ```haskell
  instance AlonzoEraScript era => EncCBOR (RedeemersRaw era) where
    encCBOR (RedeemersRaw rs) =
      ifEncodingVersionAtLeast
        (natVersion @9)
        (encCBOR rs)
        (encodeFoldableEncoder keyValueEncoder $ Map.toAscList rs)
      where
        keyValueEncoder (ptr, (dats, exs)) =
          encodeListLen (listLen (asProxy ptr) + 2)
            <> encCBORGroup ptr <> encCBOR dats <> encCBOR exs
  ```
  decoder `.../Alonzo/TxWits.hs:552-568`:
  ```haskell
      ifDecoderVersionAtLeast (natVersion @9)
        ( peekTokenType >>= \case
            TypeMapLenIndef -> decodeMapRedeemers
            TypeMapLen -> decodeMapRedeemers
            _ -> ifDecoderVersionAtLeast (natVersion @12)
                   (fail "List encoding of redeemers not supported starting with PV 12")
                   decodeListRedeemers )
  ```
  CDDL note at `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:781-784`:
  `; Flat Array support is included for backwards compatibility and will be removed in the next era.`
- **Consequence if wrong**: redeemer bytes differ → script integrity hash differs → every
  script transaction rejected.
- **Test vector**: one spending redeemer at index 0, datum `01`, exUnits `[1,2]`.
  PV 8: `81 84 00 00 01 82 01 02`. PV 9: `a1 82 00 00 82 01 82 01 02`.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Binary/Golden.hs:59-83` (`goldenListRedeemers`, decoding a list at PV 9 succeeds) and
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Binary/Golden.hs:176-186` (`goldenListRedeemersDisallowed`).

---

### CBOR-62: The redeemers MAP form does NOT reject duplicate keys, even at PV 12
- **Severity**: VALIDITY (**UNVERIFIED** whether reachable in practice — no rule-level check found)
- **Applies to**: Alonzo+ PV 9..13
- **Behaviour**: `decodeMapRedeemers` collects pairs with `decodeListLikeWithCount` and builds
  the result with `Map.fromList` — last occurrence wins, no size-vs-count check. This is
  unlike every other map in the ledger from PV 9 (CBOR-04). The only emptiness check is
  `"Expected redeemers map to be non-empty"`.
- **Naive-implementation trap**: Applying the generic PV-9 duplicate rule here and rejecting a
  transaction the Haskell node accepts. Note also that `Map.fromList` keeps the **last**
  occurrence, while the surrounding `NE.reverse` means the wire order is preserved into the
  list — verify which entry actually wins before mirroring.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:571-582`
  ```haskell
        decodeRedeemersWith nonEmptyDecoder =
          mapTraverseableDecoderA nonEmptyDecoder (RedeemersRaw . Map.fromList . NE.toList)
        decodeMapRedeemers = decodeRedeemersWith $ do
          (_, xs) <- decodeListLikeWithCount decodeMapLenOrIndef (:) $ \_ -> do
            ptr <- decCBOR
            (annData, exUnits) <- decCBOR
            pure $ (\d -> (ptr, (d, exUnits))) <$> annData
          case NE.nonEmpty xs of
            Nothing -> fail "Expected redeemers map to be non-empty"
            Just neList -> pure $ NE.reverse neList
  ```
- **Consequence if wrong**: tx rejected that the Haskell node accepts; also a script-integrity
  hash divergence risk because the *original bytes* (with the duplicate) are what get hashed.
- **Test vector**: redeemers map `a2 82 00 00 <v1> 82 00 00 <v2>` at PV 12 → decodes to a
  single-entry map. Determine experimentally whether `v1` or `v2` survives.
- **Existing golden data**: NONE.

---

### CBOR-63: TxWits field indices — non-monotonic encoder order, and PlutusV4 has NO witness-set index
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Shelley..Dijkstra
- **Behaviour**:
  - **Shelley** keys: `0` vkey witnesses, `1` scripts, `2` bootstrap witnesses. Unknown → invalid.
  - **Alonzo..Dijkstra** keys: `0` vkey, `1` native scripts, `2` bootstrap, `3` PlutusV1,
    `4` plutus data (`TxDats`), `5` redeemers, `6` PlutusV2, `7` PlutusV3.
  - **There is no key 8.** PlutusV4 scripts cannot appear in a witness set at all — they enter
    only via reference scripts or auxiliary data (aux-data key 5). Confirmed in the Dijkstra
    CDDL, which still lists only 0..7.
  - The Alonzo encoder emits keys in the order `0, 2, 1, 3, 6, 7, 4, 5` — not ascending.
- **Naive-implementation trap**: Adding a key 8 for PlutusV4 by analogy; or serialising the
  witness map in ascending key order.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:522-535`
  ```haskell
          !> Omit null (Key 0 $ To vkeys)
          !> Omit null (Key 2 $ To boots)
          !> Omit null
            ( Key 1 $ E (encodeWithSetTag . mapMaybe getNativeScript . Map.elems)
                        (Map.filter isNativeScript scripts) )
          !> Omit null (Key 3 $ encodePlutus SPlutusV1)
          !> Omit null (Key 6 $ encodePlutus SPlutusV2)
          !> Omit null (Key 7 $ encodePlutus SPlutusV3)
          !> Omit (null . unTxDats) (Key 4 $ To dats)
          !> Omit (null . unRedeemers) (Key 5 $ To rdmrs)
  ```
  and `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl:847-856` (only keys 0..7).
- **Consequence if wrong**: witness set bytes differ → witness set hash differs → block body hash differs.
- **Test vector**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/tx.cbor` — the witness map key order is `0, 2, 1, …`.
- **Existing golden data**: `eras/*/impl/golden/tx.cbor`; `eras/*/impl/cddl/data/*.cddl`.

---

### CBOR-64: Shelley/Alonzo script witnesses are a bare LIST of scripts, re-hashed on decode
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras
- **Behaviour**: The Haskell model is `Map ScriptHash (Script era)`, but the wire format is a
  **list of scripts only** — the hash is recomputed by the decoder
  (`Map.fromElems (hashScript @era)` / `asHashedScriptPair`). Duplicated scripts therefore
  collapse silently before PV 12 (Alonzo path) and always in Shelley.
- **Naive-implementation trap**: Encoding the map (key/value pairs) instead of `Map.elems`.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/TxWits.hs:183-189`
  ```haskell
  instance (Era era, EncCBOR (Script era)) => EncCBOR (ShelleyTxWitsRaw era) where
    encCBOR (ShelleyTxWitsRaw vkeys scripts boots) =
      encode $
        Keyed ShelleyTxWitsRaw
          !> Omit null (Key 0 $ To vkeys)
          !> Omit null (Key 1 $ E (encCBOR . Map.elems) scripts)
          !> Omit null (Key 2 $ To boots)
  ```
  decoder `.../Shelley/TxWits.hs:285-292` (`mapTraverseableDecoderA (decodeList decCBOR) (Map.fromElems (hashScript @era))`).
- **Consequence if wrong**: witness set bytes differ.
- **Test vector**: witness set with two identical native scripts at PV 2 → decodes to a
  one-element map, re-encodes to a one-element list.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/golden/tx.cbor`.

---

### CBOR-65: Alonzo/Babbage accept EMPTY witness-set fields, including a known decoder bug on keys 6 and 7
- **Severity**: VALIDITY
- **Applies to**: Alonzo (PV 5..6) and Babbage (PV 7..8)
- **Behaviour**: All eight witness-set fields (0..7) decode successfully when supplied as an
  **empty** list, even though the encoder always omits them. The test suite documents keys 6
  and 7 as an outright decoder bug that was only neutralised by the PV-9 non-empty rules.
  From PV 9, keys 0, 1, 2, 3, 4, 5, 6, 7 all require non-empty content; Conway rejects all
  eight, both untagged and tag-258-tagged.
- **Naive-implementation trap**: Rejecting empty fields in Alonzo/Babbage.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/Golden.hs:100-112`
  ```haskell
        describe "Empty fields allowed" $ do
          it "addrTxWits" $ expectSuccessOnEmptyFieldRaw @era version 0
          it "nativeScripts" $ expectSuccessOnEmptyFieldRaw @era version 1
          it "bootstrapWitness" $ expectSuccessOnEmptyFieldRaw @era version 2
          it "plutusV1Script" $ expectSuccessOnEmptyFieldRaw @era version 3
          it "plutusData" $ expectSuccessOnEmptyFieldRaw @era version 4
          it "redeemers" $ expectSuccessOnEmptyFieldRaw @era version 5
          -- Fields 6 and 7 should not deserialize, but they do due to a bug in the Alonzo decoder
          -- This should not be a problem starting with PV9, because we won't allow empty lists
          -- from there onwards
          it "plutusV2Script" $ expectSuccessOnEmptyFieldRaw @era version 6
          it "plutusV3Script" $ expectSuccessOnEmptyFieldRaw @era version 7
  ```
  Conway counterpart: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Binary/Golden.hs:118-156`.
- **Consequence if wrong**: block rejected that the Haskell node accepts.
- **Test vector**: witness set `a1 06 80` → decodes at PV 5..8, fails at PV 9+.
  Also `a1 06 d9 0102 80` (tag-258'd empty) → fails at PV 9+.
- **Existing golden data**: the two test modules above; they can be read as vector definitions.

---

### CBOR-66: Auxiliary data has THREE wire shapes discriminated by token type; the Alonzo shape uses a MANDATORY tag 259
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo+ decoders (must accept all three)
- **Behaviour**: `decodeTxAuxDataByTokenType` peeks the token type:
  map → Shelley shape (bare `Map Word64 Metadatum`),
  list → Allegra shape (2-element `[metadata, nativeScripts]`),
  tag → Alonzo shape (`259(sparse-map)`).
  Tag 259 is **asserted**, not merely allowed (`TagD 259` before PV 12, `assertTag 259` from
  PV 12) — unlike the set tag 258, which is only allowed.
  Alonzo sparse-map keys: `0` metadata, `1` native scripts, `2` PlutusV1, `3` PlutusV2,
  `4` PlutusV3, `5` PlutusV4. **PlutusV4 exists here but not in the witness set** (CBOR-63).
- **Naive-implementation trap**: Only implementing the tagged map shape, or treating tag 259
  as optional.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:302-313`
  ```haskell
  decodeTxAuxDataByTokenType decodeShelley decodeAllegra decodeAlonzo =
    peekTokenType >>= \case
      TypeMapLen -> decodeShelley
      TypeMapLen64 -> decodeShelley
      TypeMapLenIndef -> decodeShelley
      TypeListLen -> decodeAllegra
      TypeListLen64 -> decodeAllegra
      TypeListLenIndef -> decodeAllegra
      TypeTag -> decodeAlonzo
      TypeTag64 -> decodeAlonzo
      _ -> fail "Failed to decode AlonzoTxAuxData"
  ```
  encoder `.../Alonzo/TxAuxData.hs:146-167` (`Tag 259 $ Keyed …` with `Omit null` on 0/1 and
  `Omit isNothing` on 2/3/4/5); PV-12 decoder `.../Alonzo/TxAuxData.hs:220-227` (`assertTag 259`).
- **Consequence if wrong**: aux data cannot be parsed / aux data hash mismatch.
- **Test vector**: `d9 0103 a1 00 a0` — tag 259 (0xd9 0x01 0x03) wrapping `{0: {}}`.
  A bare `a0` decodes as Shelley-shape empty metadata; `82 a0 80` as Allegra shape.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl:883-889`
  (`auxiliary_data = metadata/ auxiliary_data_array/ auxiliary_data_map`).

---

### CBOR-67: Allegra NEVER emits the bare-map aux-data shape, but accepts it (with scripts forced empty)
- **Severity**: INTEROP
- **Applies to**: Allegra, Mary
- **Behaviour**: The Allegra encoder is unconditionally the 2-element list
  `[metadata, nativeScripts]`. The decoder additionally accepts the Shelley bare-map shape and,
  in that case, sets `nativeScripts = StrictSeq.empty`.
- **Naive-implementation trap**: Emitting the bare map for an Allegra aux data with no scripts
  (byte-different → aux data hash differs).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/TxAuxData.hs:178-210`
  (encoder `Rec AllegraTxAuxDataRaw !> To blob !> To sp`; decoder `peekTokenType >>= …`).
- **Consequence if wrong**: aux data hash mismatch.
- **Test vector**: Allegra aux data with metadata `{}` and no scripts → must encode as `82 a0 80`,
  never `a0`.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/golden/tx.cbor`.

---

### CBOR-68: Aux-data key 1 (native scripts) APPENDS instead of replacing
- **Severity**: VALIDITY (**UNVERIFIED** whether reachable — duplicate keys are rejected)
- **Applies to**: Alonzo+
- **Behaviour**: The field updater is
  `\scripts ad -> ad {atadrNativeScripts = atadrNativeScripts ad <> scripts}` rather than a
  replacement. Since `decodeSparseKeyed`/`decodeSparse` both reject duplicate keys, this cannot
  be triggered by a duplicated key 1 — but a reimplementer copying the semantics must still
  match the *ordering* if the ledger ever relaxes that.
- **Naive-implementation trap**: n/a today; recorded because the asymmetry is deliberate and
  visible in the source.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:271-278`
  ```haskell
          1 -> Just $ do
            !x <- sequence <$> decodeStrictSeq decCBOR
            pure $
              (\scripts ad -> ad {atadrNativeScripts = atadrNativeScripts ad <> scripts})
                <$> x
                <*> acc
  ```
- **Consequence if wrong**: none observed today.
- **Test vector**: n/a.
- **Existing golden data**: NONE.

---

### CBOR-69: THREE different numberings exist for the four Plutus languages
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo+
- **Behaviour**:
  | Language | `Language` CBOR enum | script-hash prefix byte | `AlonzoScript` sum tag | TxWits key | aux-data key |
  |---|---|---|---|---|---|
  | (native) | — | `0x00` | 0 | 1 | 1 |
  | PlutusV1 | 0 | `0x01` | 1 | 3 | 2 |
  | PlutusV2 | 1 | `0x02` | 2 | 6 | 3 |
  | PlutusV3 | 2 | `0x03` | 3 | 7 | 4 |
  | PlutusV4 | 3 | `0x04` | 4 | — | 5 |
  The `Language` CBOR encoding is `encodeEnum`/`decodeEnumBounded`, i.e. the **constructor
  index**, and the source warns the constructor ordering is load-bearing. The script hash is
  `blake2b224( <prefix byte> || <script bytes> )` — the prefix is **1-based**, off by one from
  the CBOR enum.
- **Naive-implementation trap**: Reusing one constant per language everywhere.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:272`
  (`-- Note that the the serialization of 'Language' depends on the ordering.`),
  `.../Plutus/Language.hs:201-205` (`hashPlutusScript`),
  `.../Plutus/Language.hs:525, 545, 565, 586` (`plutusLanguageTag` = 0x01..0x04),
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:713-716`
  (sum tags 1..4), `.../Alonzo/Scripts.hs:579` (`nativeMultiSigTag = "\x00"`).
- **Consequence if wrong**: script hash mismatch → `MissingScriptWitnessesUTXOW`.
- **Test vector**: PlutusV2 script bytes `4d01000033222220051200120011` →
  hash = `blake2b224(0x02 || <those bytes>)`.
- **Existing golden data**: NONE.

---

### CBOR-70: `guardPlutus` gates each language behind a minimum protocol version
- **Severity**: VALIDITY
- **Applies to**: witness-set keys 3/6/7 and aux-data keys 2..5
- **Behaviour**: Decoding a script of language L fails unless the decoder version is at least:
  PlutusV1 → 5, PlutusV2 → 7, PlutusV3 → 9, PlutusV4 → 12. Error text:
  `"<lang> is not supported until <v> major protocol version"`.
- **Naive-implementation trap**: Accepting a PlutusV3 script in a Babbage transaction.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:643-651`
  ```haskell
  guardPlutus :: Language -> Decoder s ()
  guardPlutus lang =
    let v = case lang of
          PlutusV1 -> natVersion @5
          PlutusV2 -> natVersion @7
          PlutusV3 -> natVersion @9
          PlutusV4 -> natVersion @12
     in unlessDecoderVersionAtLeast v $
          fail (show lang <> " is not supported until " <> show v <> " major protocol version")
  ```
- **Consequence if wrong**: tx accepted that the Haskell node rejects.
- **Test vector**: witness set `a1 07 81 <scriptbytes>` (PlutusV3) → fails at PV 8, succeeds at PV 9.
- **Existing golden data**: NONE.

---

### CBOR-71: Timelock scripts are a strict superset of Shelley MultiSig, sharing tags and the script-hash prefix
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Allegra+
- **Behaviour**: The Timelock sum tags are chosen so that any Shelley `MultiSig` script
  deserialises unchanged as a Timelock, and both use `scriptPrefixTag = "\x00"` for hashing.
  Two extra constructors were appended for the validity-interval predicates. Additionally,
  `TimelockMOf` carries a plain `Int` whose value **may be negative**, in which case the
  script is trivially satisfied — a documented and deliberate quirk.
- **Naive-implementation trap**: Assigning fresh tags to the Timelock constructors, or
  rejecting a negative `m` in `TimelockMOf`.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:220-221`
  (`-- These coding choices are chosen so that a MultiSig script can be deserialised as a Timelock script`),
  `.../Allegra/Scripts.hs:327-329`
  (`-- | Since Timelock scripts are a strictly backwards compatible extension of MultiSig scripts, we can use the same 'scriptPrefixTag'`),
  and `.../Allegra/Scripts.hs:181-185`:
  ```haskell
    = TimelockSignature !(KeyHash Witness)
    | TimelockAllOf !(StrictSeq (Timelock era)) -- NOTE that Timelock and
    | TimelockAnyOf !(StrictSeq (Timelock era)) -- TimelockRaw are mutually recursive.
    | TimelockMOf !Int !(StrictSeq (Timelock era))
    | -- Note that the Int may be negative in which case (TimelockMOf (-2) [..]) is always True
  ```
- **Consequence if wrong**: script hash mismatch on every Shelley-era multisig still in the UTxO.
- **Test vector**: a Shelley MultiSig `RequireAllOf []` → `82 01 80`; the same bytes must hash
  identically when interpreted as a Timelock, prefix `0x00`.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/golden/tx.cbor`.

---

### CBOR-72: `BootstrapWitness` chain code must be exactly 32 bytes only from PV 12
- **Severity**: VALIDITY
- **Applies to**: bootstrap witnesses, PV 12+
- **Behaviour**: Before PV 12 the chain code is an unchecked bytestring of any length; from
  PV 12 it must be 32 bytes, else `"ChainCode is expected to be 32 bytes in size"`. The
  witness itself is a **4-element definite array** `[vkey, signature, chainCode, attributes]`
  in all eras. The Conway CDDL says `chain_code : bytes`; the Dijkstra CDDL says
  `chain_code : bytes .size 32`.
- **Naive-implementation trap**: Enforcing 32 bytes in Conway.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs:79-85`
  ```haskell
  instance DecCBOR ChainCode where
    decCBOR = do
      chainCode <- decCBOR
      whenDecoderVersionAtLeast (natVersion @12) $ do
        unless (BA.sizeofByteArray chainCode == 32) $
          fail "ChainCode is expected to be 32 bytes in size"
      pure $ ChainCode chainCode
  ```
  CDDL diff: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:775-780` vs
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl:859-865`.
- **Consequence if wrong**: bootstrap witness rejected in Conway.
- **Test vector**: bootstrap witness with a 0-byte chain code → succeeds at PV 11, fails at PV 12.
- **Existing golden data**: the two CDDL files.

---

### CBOR-73: Metadatum integers are bounded to the exact CBOR range `-2^64 .. 2^64-1`
- **Severity**: VALIDITY
- **Applies to**: all eras
- **Behaviour**: `2^64-1` and `-(2^64)` are accepted (as major type 0 / 1 respectively);
  `2^64` and `-(2^64+1)` are rejected because they can only be expressed as bignums, which
  `decodeMetadatum` refuses (CBOR-32). The Haskell tests assert exactly this.
- **Naive-implementation trap**: Using a signed 64-bit integer model, which cannot hold
  `2^64-1`, or a `BigInteger` model with no bound.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Binary/RoundTrip.hs:96-142`
  ```haskell
  metadatumIntRangeSpec fromVersion toVersion = do
    let
      -- CBOR int range: -2^64 .. 2^64-1
      maxInt = 2 ^ (64 :: Int) - 1
      minInt = -(2 ^ (64 :: Int))
    ...
    it "Rejects positive big integer (2^64) (binary)" $ expectBinaryRejected (maxInt + 1)
    it "Rejects negative big integer (-(2^64+1)) (binary)" $ expectBinaryRejected (minInt - 1)
  ```
- **Consequence if wrong**: metadata accepted/rejected inconsistently.
- **Test vector**: `1b ffffffffffffffff` accepted; `3b ffffffffffffffff` (= −2^64) accepted;
  `c2 49 010000000000000000` (= 2^64) rejected.
- **Existing golden data**: the spec above is directly runnable:
  `cabal test cardano-ledger-shelley:tests --test-options='--match "Metadatum"'`.

---

### CBOR-74: `MaryValue`'s compact `size` has a documented WRONG branch that is nevertheless live
- **Severity**: VALIDITY (**UNVERIFIED** exploitability)
- **Applies to**: Mary vs Alonzo min-UTxO calculations
- **Behaviour**: The ada-only branch of the compact-size function is annotated
  `!WARNING! This branch is INCORRECT in the Mary era and should ONLY be used in the Alonzo ERA.`
  It returns 2 words. Any reimplementation of min-UTxO sizing must reproduce whatever the
  Haskell does per era, not what the comment says is correct.
- **Naive-implementation trap**: "Fixing" the size computation.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:233-240`
  ```haskell
    -- returns the size, in Word64's, of the CompactValue representation of MaryValue
    size vv@(MaryValue _ (MultiAsset m))
      -- when MaryValue contains only ada
      -- !WARNING! This branch is INCORRECT in the Mary era and should ONLY be
      -- used in the Alonzo ERA.
      -- TODO - find a better way to reconcile the mistakes in Mary with what needs
      -- to be the case in Alonzo.
      | Map.null m = 2
  ```
- **Consequence if wrong**: `OutputTooSmallUTxO` divergence.
- **Test vector**: ada-only TxOut min-UTxO computation in Mary vs Alonzo.
- **Existing golden data**: NONE.

---

### CBOR-75: Dijkstra transactions have TWO wire shapes, and the `is_valid` flag sits in a different position in each
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Dijkstra (PV 12)
- **Behaviour**:
  - **Mempool form** (`decodeDijkstraTopTx`): 3-element `[body, wits, auxData]` **or**
    4-element `[body, wits, true, auxData]` — the flag comes **before** the auxiliary data and
    may only be `true`. `false` fails with
    `DeserialiseFailure 13 "Value \`false\` not allowed for \`isPhase2Valid\`"`.
  - **Block form** (`toCBORForBlockInclusion` / `decodeDijkstraTopTxInBlock`): always
    4-element `[body, wits, auxData, is_valid]` — the flag comes **after** the auxiliary data
    and may be `true` or `false`.
  - Supplying the mempool ordering inside a block body fails with
    `DeserialiseFailure 14 "Failed to decode AlonzoTxAuxData"` (because the decoder hits `true`
    where it expects aux data).
- **Naive-implementation trap**: One transaction codec for both contexts.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Binary/Golden.hs:308-341`
  ```haskell
    it "Fail to deserialize transactions with `isPhase2Valid` flag set to false" $
      expectDecoderFailureAnn @(Tx TopTx era)
        version
        txWithFlagFalseEnc
        ( DecoderErrorDeserialiseFailure
            "Annotator (Tx TopTx DijkstraEra)"
            (DeserialiseFailure 13 "Value `false` not allowed for `isPhase2Valid`") )
  ```
  and `.../Dijkstra/Binary/Golden.hs:388-410`:
  ```haskell
      -- The `isPhase2Valid` flag comes after the auxiliary data in a block transaction
      txInBlockEnc isPhase2Valid =
        mconcat [ E $ TkListLen 4, txBodyEnc, E (TkMapLen 0), E TkNull, E (TkBool isPhase2Valid) ]
      -- The mempool position of the `isPhase2Valid` flag (before the auxiliary data)
      -- is not allowed in a block transaction
  ```
  CDDL: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl:9` and `:22-24`.
- **Consequence if wrong**: every Dijkstra block or mempool submission rejected.
- **Test vector**: the four `Enc` programs quoted above are literal token sequences; a
  3-element mempool tx `83 <body> a0 f6` must decode to `Phase2Valid`.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Binary/Golden.hs:294-415`.

---

### CBOR-76: Duplicate delegation certificates decode fine before Conway and fail from Conway
- **Severity**: VALIDITY
- **Applies to**: TxBody key 4
- **Behaviour**: Shelley and Allegra store certs in a `StrictSeq` and accept duplicates.
  Conway stores them in an `OSet` and the decoder rejects duplicates.
- **Naive-implementation trap**: Using an ordered set everywhere.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Binary/Golden.hs:133-135`
  (`shelleyDecodeDuplicateDelegCertSucceeds`, "Decodes duplicate delegation certificates successfully")
  vs `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Binary/Golden.hs:103-106`
  (`conwayDecodeDuplicateDelegCertFails`).
- **Consequence if wrong**: chain divergence at the Shelley/Allegra segment.
- **Test vector**: TxBody key 4 containing the same `StakeRegistration` twice → succeeds at PV 2,
  fails at PV 9.
- **Existing golden data**: the two test modules above.

---

### CBOR-77: The Haskell round-trip harness enforces DECODE-THEN-ENCODE BYTE IDENTITY — mirror it as your primary conformance test
- **Severity**: INTEROP (test-methodology finding)
- **Applies to**: every `EncCBOR`/`DecCBOR` pair, versions 0..13
- **Behaviour**: `roundTrip` re-serialises the decoded value and **fails if the bytes differ**
  from the input. `embedTripLabelExtra` additionally requires (a) the `dropCBOR` skipper to
  consume exactly the same bytes and agree on success/failure, and (b) the `FlatTerm`
  encoding to be valid and to decode to the same value — with the sole exemption of types
  that need their original bytes (`originalBytesExpectedFailureMessage`). The version range
  swept by `roundTripExpectation` is `minBound .. maxBound` = **0..13**; annotator round-trips
  sweep 2..13.
- **Naive-implementation trap**: Testing only "decode succeeds". The byte-identity law is what
  catches the framing, ordering and tag issues in CBOR-01..CBOR-06.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/testlib/Test/Cardano/Ledger/Binary/RoundTrip.hs:210-228`
  ```haskell
  -- > deserialize version . serialize version === id
  -- > serialize version . deserialize version . serialize version === serialize version
  roundTripRangeExpectation trip fromVersion toVersion t =
    forM_ [fromVersion .. toVersion] $ \version -> ...
  ```
  and the re-serialisation check at `.../RoundTrip.hs:413-427`.
- **Consequence if wrong**: silent non-conformance that only shows up as a hash mismatch on mainnet.
- **Test vector**: n/a (methodology).
- **Existing golden data**: `cabal test cardano-ledger-binary:tests`.

---

### CBOR-78: A `Set` may legitimately arrive in FOUR shapes at PV >= 9, and duplicate detection must span all four
- **Severity**: VALIDITY
- **Applies to**: PV 9..13
- **Behaviour**: The Haskell success test asserts all four of
  (a) definite array, (b) `tag 258` + definite array, (c) indefinite array,
  (d) `tag 258` + indefinite array
  decode to the same `Set` for every version 9..maxBound. The failure test asserts duplicate
  detection in **all four** shapes, and duplicate map-key detection in both definite and
  indefinite map shapes.
- **Naive-implementation trap**: Implementing duplicate detection only on the definite path.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/test/Test/Cardano/Ledger/Binary/Success.hs:21-33`
  (the four encodings) and
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/test/Test/Cardano/Ledger/Binary/Failure.hs:34-68`
  (`"set duplicates are not allowed starting v9"` across all four).
- **Consequence if wrong**: block accepted that the Haskell node rejects.
- **Test vector**: `9f 01 01 ff` as `Set Int` at PV 9 → must fail.
  `d9 0102 9f 01 01 ff` → must fail. `82 01 01` → must fail. `d9 0102 82 01 01` → must fail.
- **Existing golden data**: `cabal test cardano-ledger-binary:tests --test-options='--match "/Failures/"'`.

---

## Where the ground truth lives

Everything below was enumerated on disk at commit `a8202cd7f36e7be1029a581c21c75ed85ecabc55`.
Totals: **65** `.cbor` files, **101** Byron golden files (extension-less, base16 **hex text**),
**8** `.cddl` files.

### A. Per-era transaction goldens — the primary structural vectors

One file per era, containing `exampleTx @era` serialised at `eraProtVerLow @era`. The example
tx is documented as having **all possible fields set to some example value**, so these are
maximal-coverage encodings.

| Absolute path | bytes | PV |
|---|---|---|
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/golden/tx.cbor` | 1517 | 2 |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/golden/tx.cbor` | 1745 | 3 |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/golden/tx.cbor` | 1901 | 4 |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/golden/tx.cbor` | 2276 | 5 |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/golden/tx.cbor` | 2982 | 7 |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/tx.cbor` | 6947 | 9 |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/golden/tx.cbor` | 15134 | 12 |

Driver — `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Era.hs:164-169`:
```haskell
        describe "Golden" $
          cborAnnGoldenSpec
            (mkEraFullPath @era)
            "golden/tx.cbor"
            (eraProtVerLow @era)
            (exampleTx @era)
```
`cborAnnGoldenSpec` asserts both byte-exact equality with the file and an `Annotator`
round-trip. Run e.g.
`cabal test cardano-ledger-conway:tests --test-options='--match "/Conway/Binary/Golden/"'`.
Regeneration: delete the file and re-run (`failFirstTime = False` creates a missing golden).

### B. The one real mainnet regression vector

`/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/test-suite/golden/hex-block-node-issue-4228.cbor`
— 139 322 bytes of **base16 text** holding a real mainnet Alonzo block. Read at
`/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/Golden.hs:233-250`:
```haskell
      -- This golden test uses the block from:
      -- https://github.com/input-output-hk/cardano-node/issues/4228#issuecomment-1195707491
      --
      -- The first transaction in this block is invalid due to:
      --   FeeTooSmallUTxO (Coin 1006053) (Coin 1001829)
      --
      -- The correct behavior is for the minimum fee for this transaction
      -- to be 1006053 lovelace, as indicated by the failure above.
      -- Nodes that had the bug determined the minimum fee to be 1001829.
```
Also in that directory: `block.cbor` (3276 B, a full Alonzo `Block` from `ledgerExamplesAlonzo`,
checked at `Golden.hs:181-188` with `cborAnnGoldenSpec … (eraProtVerLow @AlonzoEra)`), plus
`mainnet-alonzo-genesis.json` and four small JSON goldens.
Run: `cabal test cardano-ledger-alonzo-test:cardano-ledger-alonzo-test --test-options='--match "golden tests"'`.

Two further hex-encoded Conway transactions live inline in
`/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Binary/Regression.hs:44-84`
("DeserialiseFailure on resubmitting Conway Tx with invalid plutus script #4198"); they exercise
tag-258 sets (`d9010282`, `d9010281`), indefinite constructor data (`d8799f…ff`) and `f4`/`f6`.

### C. Plutus TxInfo translation goldens

100 `TranslationInstance` records each (seed 100000), serialised at `eraProtVerHigh`; a record is
`(ProtVer, SupportedLanguage, UTxO, Tx, PlutusPurpose, expected VersionedTxInfo)`.
Generator: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Translation/Golden.hs:42-46`.

| Path | bytes | Regenerate |
|---|---|---|
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/golden/translations.cbor` | 2 858 748 | `cabal run cardano-ledger-alonzo:gen-golden` |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/golden/translations.cbor` | 3 819 818 | `cabal run cardano-ledger-babbage:gen-golden` |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/translations.cbor` | 5 853 264 | `cabal run cardano-ledger-conway:gen-golden` |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/golden/translations.cbor` | 5 729 755 | **orphan** — no Dijkstra `GoldenTranslation` module or `gen-golden` exe exists |

The `GenerateGoldenFileMain.hs` entry points hard-code repo-relative paths, so run from the repo root.

### D. Ledger-state query goldens (node-to-client wire format) — 48 CBOR + 48 JSON

`/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-api/golden/conway/cbor/*.cbor` (24)
and `.../golden/dijkstra/cbor/*.cbor` (24), each holding a list of example results for one query
(`queryGovState`, `queryCurrentPParams`, `queryPoolParameters`, `queryDRepState`, …), encoded at
`eraProtVerHigh`. Matching `../json/*.json` give the semantics. Read by
`/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-api/test/Test/Cardano/Ledger/Api/State/QuerySpec.hs:92-141`.
Run: `cabal test cardano-ledger-api:cardano-ledger-api-test --test-options='--match "/QuerySpec/"'`.

### E. Byron goldens — 101 files, the most granular vectors in the repo

Root `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/`:
`cbor/block/` 12, `cbor/common/` 20, `cbor/delegation/` 2, `cbor/mempoolpayload/` 4,
`cbor/slotting/` 4, `cbor/ssc/` 18, `cbor/update/` 23, `cbor/utxo/` 17 = **100 CBOR** files
(base16 hex text, no extension) plus one legacy genesis JSON. They include 5 Byron `Address`
variants, both `AddrSpendingData` cases, `Attributes`, `MerkleTree`/`MerkleRoot`,
`TxFeePolicy_Linear`, 4 `MempoolPayload` variants, and `TxInWitness_VKWitness`/`_RedeemWitness`.
Read via `goldenTestCBOR`/`deprecatedGoldenDecode` in
`/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/testlib/Test/Cardano/Ledger/Binary/Vintage/Helpers/GoldenRoundTrip.hs:61-62`
at `byronProtVer` (= 1). All 101 are listed in `data-files:` of
`/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cardano-ledger-byron.cabal:11-124`.
Run (tasty, not hspec): `cabal test cardano-ledger-byron:tests -- -p "/Common/"`.

### F. CDDL specifications — 8 files, machine-generated

| Path | lines | Regenerate |
|---|---|---|
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl` | 212 | hand-written |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/cddl/data/shelley.cddl` | 306 | `cabal run cardano-ledger-shelley:generate-cddl` |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/cddl/data/allegra.cddl` | 337 | `cabal run cardano-ledger-allegra:generate-cddl` |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/cddl/data/mary.cddl` | 347 | `cabal run cardano-ledger-mary:generate-cddl` |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/cddl/data/alonzo.cddl` | 633 | `cabal run cardano-ledger-alonzo:generate-cddl` |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/cddl/data/babbage.cddl` | 668 | `cabal run cardano-ledger-babbage:generate-cddl` |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl` | 835 | `cabal run cardano-ledger-conway:generate-cddl` |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl` | 929 | `cabal run cardano-ledger-dijkstra:generate-cddl` |

Each is auto-generated from the Huddle DSL in `eras/*/impl/cddl/lib/Cardano/Ledger/*/HuddleSpec.hs`
and carries the header `; This file was auto-generated using generate-cddl. Please do not modify it directly!`.
CDDL conformance suites are `eras/*/impl/test/Test/Cardano/Ledger/*/Binary/CddlSpec.hs`
(`huddleRoundTripCborSpec`, `huddleRoundTripAnnCborSpec`, `huddleAntiCborSpec`,
`huddleDecoderEquivalenceSpec`).

**Mass vector generation**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-api/app/GenerateCBOR.hs`
provides `cabal run cardano-ledger-api:generate-cbor`, which emits CBOR test vectors from any
era's CDDL for all seven eras. This is the intended way to produce cross-implementation vectors
in bulk.

### G. Behaviour-driven test modules worth porting wholesale

| Module | What it pins |
|---|---|
| `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/test/Test/Cardano/Ledger/Binary/Success.hs:21-48` | a `Set` may arrive in 4 shapes (±tag 258, ±indefinite) and all decode identically for PV 9..13 |
| `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/test/Test/Cardano/Ledger/Binary/Failure.hs:17-68` | duplicate map keys and duplicate set elements rejected PV 9..13, in every framing |
| `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/test/Test/Cardano/Ledger/Binary/RoundTripSpec.hs:281-334` | the cross-type `embedTrip` identities, incl. `Set ⊄ list` from PV 9 and `Rational ≡ (Integer,Integer)` only ≤ PV 8 |
| `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/test/Test/Cardano/Ledger/Binary/RoundTripSpec.hs:93-107` | `SubBytes`: pre-encoded-bytes / byte-offset preservation |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Binary/RoundTrip.hs:65-145` | metadatum 64-byte limits (only from PV 3) and the exact int range `-2^64 .. 2^64-1` |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/test/Test/Cardano/Ledger/Alonzo/Binary/CanonicalSpec.hs:42-90` | `encodeLangViews` output must be canonical CBOR: no indefinite bytes/strings/lists/maps, shortest-form ints |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/Golden.hs:97-114` | empty witness-set fields accepted in Alonzo/Babbage, incl. the keys 6/7 bug |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Binary/Golden.hs:59-156` | list-form redeemers still accepted; empty witness fields rejected; duplicate deleg certs rejected |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Binary/Golden.hs:176-415` | list-form redeemers rejected; the `is_valid` mempool-vs-block position rules, as literal token programs |
| `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Binary/Regression.hs:44-84` | two hex-encoded real Conway transactions (issue #4198) |

### H. Non-canonical CBOR generator

`/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/testlib/Test/Cardano/Ledger/Binary/Twiddle.hs`
produces semantically-equivalent but byte-different encodings. Its mutations are exactly:
- lists `TList` ↔ `TListI` (`Twiddle.hs:85-89`)
- maps: shuffle entry order **and** `TMap` ↔ `TMapI` (`Twiddle.hs:91-97`)
- bytestrings `TBytes` ↔ `TBytesI` (`Twiddle.hs:99-102`)
- text `TString` ↔ `TStringI` (`Twiddle.hs:104-107`)
- `Set`/`Seq`/`StrictSeq` via their list form (`Twiddle.hs:122-129`)

Integers are **not** twiddled — `Twiddle.hs:110-113`:
```haskell
  instance Twiddle Int where
    -- TODO: Put small ints into bigger words (e.g. a Word16 value into Word32)
    --
    -- This is not possible with the CBOR AST provided by cborg
    twiddle _ = pure . TInt
```
So the **non-minimal integer encoding** axis (e.g. `18 05` instead of `05`) is untested on the
Haskell side and deserves extra attention in a Java implementation: the ledger's decoders use the
*non*-canonical `decodeWord`/`decodeInt` almost everywhere, so `18 05` is accepted wherever `05`
is, but re-encoding will emit `05` and change the hash if the value is not memoized.

### I. Test-suite invocations

```
cabal test cardano-ledger-binary:tests
cabal test cardano-ledger-shelley:tests
cabal test cardano-ledger-allegra:tests
cabal test cardano-ledger-mary:tests
cabal test cardano-ledger-alonzo:tests
cabal test cardano-ledger-babbage:tests
cabal test cardano-ledger-conway:tests
cabal test cardano-ledger-dijkstra:tests
cabal test cardano-ledger-byron:tests               # tasty: use -p "pattern"
cabal test cardano-ledger-api:cardano-ledger-api-test
cabal test cardano-ledger-alonzo-test:cardano-ledger-alonzo-test
```
All era suites are hspec (`Test.Cardano.Ledger.Era.ledgerEraTestMain`), so
`--test-options='--match "…"'`, `--seed` and `--qc-max-success` all work. The spec tree is
`<Era>/Imp/…`, `<Era>/Binary/RoundTrip/…`, `<Era>/Binary/Golden/…`, `<Era>/JSON/…`.

---

## Cross-cutting summary: the version pivots

| PV | What changes |
|---|---|
| **2** | maps/sets/lists gain the 23-element variable framing; set tag 258 dropped; map canonicity check dropped; `Maybe` gains indefinite framing; `UTCTime` gains indefinite framing; metadata 64-byte checks turn ON (`dv > 2`) |
| **5 / 7 / 9 / 12** | PlutusV1 / V2 / V3 / V4 become decodable (`guardPlutus`) |
| **7** | addresses must be fully consumed (no trailing garbage) |
| **9** | set tag 258 re-introduced (allowed, not required); map/set duplicates rejected; rational tag 30 added; `Url`/`DnsName` 64→128; CostModels lenient; strict `Ptr`; `decodeAnnSet` allows the tag; redeemers switch list→map; witness-set fields must be non-empty; `MultiAsset` zeros rejected instead of pruned; duplicate deleg certs rejected (Conway) |
| **12** | indefinite bytestrings/text accepted; many fixed-arity records accept indefinite arrays; `decodeAnnSet` rejects duplicates; `MultiAsset` outer map must be non-empty; `OutputVRF` length checked; `ChainCode` must be 32 bytes; redeemers list form forbidden; block body abandons segwit; `is_valid` moves into the transaction |

## Top 8 by risk, for implementation ordering

1. **CBOR-26 / CBOR-25** — language views: double-bagged PlutusV1 key/value, indefinite-length
   V1 cost model, shortlex map ordering. Wrong ⇒ every script tx rejected.
2. **CBOR-13 / CBOR-14 / CBOR-15** — block body hash: bare concatenation of raw digests, the
   always-present empty isValid segment, `eraProtVerLow` framing.
3. **CBOR-24** — script integrity hash: unwrapped concatenation, datums omitted when empty.
4. **CBOR-06 / CBOR-05** — sparse map key order (non-ascending from Alonzo) and Haskell-`Ord`
   map ordering. Wrong ⇒ tx id mismatch.
5. **CBOR-21 / CBOR-22** — hash over received bytes, re-encode only on mutation at `eraProtVerLow`.
6. **CBOR-02 / CBOR-04 / CBOR-78** — set tag 258 three-regime rule and the duplicate rules.
7. **CBOR-18** — unsorted/duplicate `invalid_transactions` and `alignedValidFlags` truncation.
8. **CBOR-61 / CBOR-75** — redeemers list→map at PV 9 / forbidden at PV 12; Dijkstra's two
   transaction shapes with `is_valid` in different positions.
