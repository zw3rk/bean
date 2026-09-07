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
- **Verified**: CORRECTED by review 2026-09-03 — Seq/StrictSeq have no version gate, [a] is always indefinite below PV 2, and the byte saving starts at 256 elements
- **Deviation**: MUST-INHERIT — the framing byte sits inside every segment, MemoBytes and script-integrity preimage, so it decides the hash
- **Applies to**: `Set`, `Map`, `VMap`: PV ≥ 2 (at PV < 2 the encoding is definite always).
  `Seq`, `StrictSeq`: **all** versions, no version gate at all. `[a]`: PV ≥ 2; at PV < 2 a list
  is **always** indefinite.
- **Behaviour**: Where the threshold applies, the encoder emits a **definite**-length header
  when the container has `<= 23` elements and an **indefinite**-length header
  (`0x9F…0xFF` / `0xBF…0xFF`) when it has `>= 24`. The constant is `lengthThreshold = 23`.
  Three separate regimes hide behind that one constant:
  - `encodeMap` / `encodeVMap` / `encodeSet` wrap the threshold in
    `ifEncodingVersionAtLeast (natVersion @2)`; below PV 2 they emit `exactMapLenEncoding` /
    `exactListLenEncoding`, i.e. **definite regardless of size**.
  - `encodeSeq` / `encodeStrictSeq` call `variableListLenEncoding` with **no**
    `ifEncodingVersionAtLeast` at all — the 23 threshold applies at every version, 0 included.
  - `encodeList` uses `encodeFoldableAsIndefLenList` unconditionally below PV 2, i.e. a list
    at PV 0/1 is **always** indefinite, and only from PV 2 does it take the threshold branch.
  The rationale is *fewer* bytes, not "one byte cheaper": for 24..255 elements definite
  (`98 nn`) and indefinite (`9f … ff`) are both 2 bytes of overhead; the saving only begins at
  256 elements (`99 nn nn` = 3 bytes vs 2).
- **Naive-implementation trap**: Emitting definite-length always (the "obviously canonical"
  choice), or indefinite always. Either produces different bytes for containers of 24+
  elements, which changes every hash computed over those bytes (block body segments, TxBody
  MemoBytes, script integrity). Also: porting the PV < 2 rule from the **haddock** rather than
  the code. The doc comments on `encodeMap` (`Encoder.hs:391-396`) and `encodeSet`
  (`Encoder.hs:470-478`) both claim "[< 2] - Variable length encoding", which is the opposite
  of what the code does; only `encodeList`'s haddock (`Encoder.hs:493-498`) is accurate.
  Indefinite framing at PV < 2 is rejected outright by `decodeMapSkel`/`decodeSetSkel`, which
  call `decodeMapLen`/`decodeListLen`.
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
  and `.../Encoder.hs:457-468` (`variableListLenEncoding`). The version gates are at
  `.../Encoder.hs:402-407` (`encodeMap`), `:417-422` (`encodeVMap`), `:480-491` (`encodeSet`),
  `:500-508` (`encodeList`); the ungated `Seq`/`StrictSeq` encoders are at `:513` and `:517`.
  The threshold comment itself is at `.../Encoder.hs:440-441`:
  ```haskell
  -- | This is the optimal maximum number for encoding exact length. Above that threashold
  -- using variable length encoding will result in less bytes on the wire.
  ```
- **Consequence if wrong**: hash mismatch → block rejected / chain divergence when forging.
- **Test vector**: 24 distinct `TxIn`s in TxBody field 0 must encode as
  `d9 0102 9f <24 items> ff` at PV≥9; 23 of them as `d9 0102 97 <23 items>`.
  Ground truth: `cabal repl cardano-ledger-binary` then
  `serialize' (natVersion @9) (Set.fromList [1..24 :: Int])` (expect `d9 0102 9f …ff`) vs
  `serialize' (natVersion @9) (Set.fromList [1..23 :: Int])` (expect `d9 0102 97 …`).
  For the PV < 2 map regime the runnable doctest already in the source is the vector,
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:787-788`:
  `fromFlatTerm (toPlainDecoder Nothing (natVersion @1) (decodeMap decodeInt decodeBytes)) [TkMapBegin,…]`
  → `Left "decodeMapLen: unexpected token TkMapBegin"`, while the same input at
  `natVersion @2` succeeds (`Decoder.hs:789-790`).
- **Existing golden data**: NONE directly; `eras/*/impl/golden/tx.cbor` exercise small sets only.
  The PV < 2 map/set doctests live in the `Decoder.hs` module header.

---

### CBOR-02: Set encoding has THREE regimes, and tag 258 is forbidden in the middle one
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the set tag is part of the TxBody bytes, so emitting or omitting it changes the transaction id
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
  From PV 9 a `Set` may legitimately arrive in **four** shapes, and all four must decode to the
  same value and must all reject duplicates:
  - (a) definite array — `82 01 02` decodes; `82 01 01` **must fail**
  - (b) `tag 258` + definite array — `d9 0102 82 01 02` decodes; `d9 0102 82 01 01` **must fail**
  - (c) indefinite array — `9f 01 02 ff` decodes; `9f 01 01 ff` **must fail**
  - (d) `tag 258` + indefinite array — `d9 0102 9f 01 02 ff` decodes; `d9 0102 9f 01 01 ff` **must fail**
  Implementing duplicate detection only on the definite path is the classic miss.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:130` — `set<a0> = #6.258([* a0])/ [* a0]`.
  The four shapes are pinned by
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/test/Test/Cardano/Ledger/Binary/Success.hs:21-33`
  (all four decode identically for PV 9..maxBound) and
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/test/Test/Cardano/Ledger/Binary/Failure.hs:34-68`
  (`"set duplicates are not allowed starting v9"`, across all four); run with
  `cabal test cardano-ledger-binary:tests --test-options='--match "/Failures/"'`.
  The regime split is directly visible in the era goldens: `eras/shelley/impl/golden/tx.cbor`
  starts `83 a8 00 81 82 …` (inputs set, **no** tag) while `eras/conway/impl/golden/tx.cbor`
  starts `84 b4 00 d9 0102 81 82 …` (inputs set, tag 258).

---

### CBOR-03: Folded into CBOR-01 and CBOR-02
- **Severity**: FOLDED
- **Verified**: FOLDED by review 2026-09-03 — merged into CBOR-01 and CBOR-02; nothing in it was wrong
- **Deviation**: n/a — folded
- **Applies to**: n/a — see CBOR-01 (maps and the "haddock is wrong" note) and CBOR-02 (sets).
- **Behaviour**: This was a documentation contradiction, not a distinct wire rule: the PV < 2
  definite-framing behaviour it described is CBOR-02's first regime for sets and CBOR-01's map
  analogue. Both, and the note that the `encodeMap`/`encodeSet` haddocks are wrong, now live in
  CBOR-01.
- **Naive-implementation trap**: see CBOR-01.
- **Evidence**: see CBOR-01.
- **Consequence if wrong**: see CBOR-01.
- **Test vector**: see CBOR-01.
- **Existing golden data**: see CBOR-01.

---

### CBOR-04: Map duplicate-key handling changes at PV 2 and again at PV 9
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — VMap enforces no duplicates at every version and never runs the PV<2 canonicity check
- **Deviation**: MUST-INHERIT — whether a duplicate-key map decodes is an accept/reject flip at PV 2 and again at PV 9
- **Applies to**: every `Map`/`VMap`/`IntMap` field, all eras — but `VMap` has **no** PV < 2
  regime (see below).
- **Behaviour**:
  - **PV < 2** (`Map`/`IntMap` only; `VMap` always uses the PV ≥ 9 rule): `decodeMapSkel` —
    definite length only, keys must be **strictly increasing** (`newKey > previousKey`), else
    `DecoderErrorCanonicityViolation "Map"`.
  - **PV 2..8**: `Map.fromList <$> decodeCollection` — any order, **duplicates silently
    accepted, last one wins**.
  - **PV >= 9**: `decodeMapLikeEnforceNoDuplicates` — decoded element count is compared against
    the final `Map.size`; a mismatch fails with
    `"Final number of elements: N does not match the total count that was decoded: M"`.
    Order is still **not** checked.
  - **`VMap` at every version**: `decodeVMap` is `decodeMapLikeEnforceNoDuplicates`
    unconditionally. Its own haddock says so — *"Unlike `decodeMap` it does not behavee
    differently for version prior to 2"*. So a `VMap` **rejects duplicates at every version**
    and **never** runs the strictly-increasing canonicity check, not even at PV 0/1.
    `IntMap` does follow the three regimes above.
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
  `IntMap` three-regime split: `.../Decoder.hs:848-866`.
  `VMap`, unconditional: `.../Decoder.hs:869-882`
  ```haskell
  -- | Decode `VMap`. Unlike `decodeMap` it does not behavee differently for
  -- version prior to 2.
  decodeVMap decodeKey decodeValue =
    VMap.fromMap
      <$> decodeMapLikeEnforceNoDuplicates
        decodeMapLenOrIndef
        ((,) <$> decodeKey <*> decodeValue)
  ```
- **Consequence if wrong**: chain divergence (a duplicate-key map is accepted by one impl and
  rejected by the other).
- **Test vector**: `a2 01 41 41 01 41 42` (map(2) {1:'A', 1:'B'}) decoded as `Map Int ByteString`:
  PV8 → `Right (fromList [(1,"B")])`; PV9 → `Left … "does not match the total count"`.
  Duplicate detection from PV 9 must span **both** map framings, not just the definite one:
  - definite — `a2 01 01 01 02` (map(2) with key `01` twice) **must fail**
  - indefinite — `bf 01 01 01 02 ff` **must fail**
  and both `a2 01 01 02 02` / `bf 01 01 02 02 ff` must decode to the same two-entry map.
  The same `a2 01 41 41 01 41 42` decoded as a `VMap` **must fail at every version**, including
  PV 0/1 and PV 8, because `decodeVMap` has no version branch.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/test/Test/Cardano/Ledger/Binary/Failure.hs:34-68`
  asserts duplicate map-key detection in both the definite and the indefinite map shape for
  PV 9..13. Run with
  `cabal test cardano-ledger-binary:tests --test-options='--match "/Failures/"'`.

---

### CBOR-05: Map keys are emitted in Haskell `Ord` order, NOT CBOR canonical order
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the shortlex cross-reference is CBOR-26, not CBOR-33, and the vector now gives concrete bytes
- **Deviation**: MUST-INHERIT — key order is TxBody bytes, so re-sorting to canonical order changes the transaction id
- **Applies to**: every `Map` field, all eras
- **Behaviour**: `encodeMap` folds with `Map.foldMapWithKey`, i.e. ascending Haskell `Ord` of
  the *key type*. For `Word`/`Int` keys that is numeric order. RFC 7049 canonical CBOR
  requires **length-first, then bytewise** ordering of the *encoded key bytes* — which for
  integers 0..23 vs 24..255 happens to coincide, but for `ByteString`/hash keys of mixed
  length it does **not**. The ledger never sorts by encoded bytes anywhere except one place —
  `encodeLangViews`, see **CBOR-26**.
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
- **Test vector**: a mint field `{policy: {"\x00\x00": 1, "\xff": 1}}` at PV 9 encodes as
  ```
  a1 58 1c <28-byte policy id> a2 42 00 00 01 41 ff 01
  ```
  `AssetName` is a newtype over `ShortByteString` (`.../eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:108`)
  and `Ord ShortByteString` is lexicographic on content, so `"\x00\x00"` sorts **before**
  `"\xff"` and the ledger emits `42 00 00` first. A canonical-CBOR library would order the
  inner map length-first and emit `a2 41 ff 01 42 00 00 01` — different bytes, different
  TxBody hash. Ground truth: build the `MultiAsset` in GHCi and
  `Base16.encode (serialize' (natVersion @9) ma)`.
- **Existing golden data**: NONE.

---

### CBOR-06: Sparse (`Keyed`) maps are ALWAYS definite-length, and keys are NOT in ascending order
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the definite framing and the encoder's field order are the TxBody bytes the transaction id hashes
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — which key exists in which era decides whether a body parses at all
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a Shelley body without key 3 must fail and an Allegra one without it must not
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — an explicitly-empty field decodes before Conway and is a decode failure from Conway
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — an explicit `22: 0` must fail while an absent key 22 must decode as zero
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — an Allegra body carrying `09 f6` must decode, and a real MultiAsset there must not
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — duplicate and unknown sparse keys decide whether the body parses; only the error text is free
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the 96-byte preimage decides `blockMatchesHeader` for every Shelley..Mary block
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
- **Test vector**: an empty Shelley block body — bodies = `80`, wits = `80`, auxdata = `a0`:
  ```
  h(80)    = 45b0cfc220ceec5b7c1c62c4d4193d38e4eba48e8815729ce75f9c0ab0e4c1c0
  h(a0)    = d36a2619a672494604e11bb447cbcf5231e9f2ba25c2169177edc941bd50ad6c
  bodyHash = blake2b256( h(80) ‖ h(80) ‖ h(a0) )
           = 1033376be025cb705fd8dd02eda11cc73975a062b5d14ffd74d6ff69e69a2ff7
  ```
  (`HASH = Blake2b_256`, `.../libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:119`.)
  Ground truth: GHCi `hashShelleySegWits "\x80" "\x80" "\xa0"`.
- **Existing golden data**: NONE (block-level golden files do not exist; use the CDDL block rule
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/cddl/data/shelley.cddl`).

---

### CBOR-14: Block body hash (Alonzo/Babbage/Conway) — 4 segments; the empty isValid segment is ALWAYS hashed
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the always-hashed empty isValid segment is part of the block body hash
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
- **Test vector**: empty Alonzo block body:
  ```
  bodyHash = blake2b256( h(80) ‖ h(80) ‖ h(a0) ‖ h(80) )
           = 29571d16f081709b3c48651860077bebf9340abb3fc7133443c54f1f5a5edcf1
  ```
  This is discriminating: dropping the fourth segment gives the Shelley-shaped 96-byte
  preimage and the hash `1033376be025cb705fd8dd02eda11cc73975a062b5d14ffd74d6ff69e69a2ff7`
  instead (CBOR-13).
- **Existing golden data**: NONE.

---

### CBOR-15: Block body segments are serialised at `eraProtVerLow`, NOT the current protocol version
- **Severity**: INTEROP (latent)
- **Verified**: CORRECTED by review 2026-09-03 — the Haskell node encodes and decodes every block and tx at eraProtVerLow, so no codec reads the current PV
- **Deviation**: MUST-INHERIT — the pinned version chooses the framing that every segment hash is taken over
- **Applies to**: all eras with segwit (Shelley..Conway)
- **Behaviour**: The `ShelleyBlockBody`/`AlonzoBlockBody` smart constructors bind
  `version = eraProtVerLow @era`. Conway spans PV 9, 10 and 11 but always serialises its body
  segments as if at PV 9. Consequently the segment framing never changes mid-era.
- **Naive-implementation trap**: Threading the current `ProtVer` into any block or tx codec.
  The Haskell node **never** does this. Consensus and the ledger encode and decode blocks,
  headers, transactions and `MemoBytes` at `eraProtVerLow @era`:
  `encodeShelleyBlock = toEraCBOR @era` and `decodeShelleyBlock = eraDecoder @era …`
  (`<C>/…/Shelley/Ledger/Block.hs:320, 327-329`); the mempool `FromCBOR (GenTx …)` likewise
  uses `eraDecoder @era` (`<C>/…/Shelley/Ledger/Mempool.hs:262-265`); and
  `toEraCBOR = toPlainEncoding (eraProtVerLow @era) . encCBOR` /
  `eraDecoder = toPlainDecoder Nothing (eraProtVerLow @era)`
  (`<L>/libs/cardano-ledger-core/src/Cardano/Ledger/Core/Era.hs:233, 260`). **Within an era the
  codec version is a constant.** The only codec that reads the live protocol version is
  `getLanguageView` (`Alonzo/PParams.hs:574`, `version = BT.pvMajor (pp ^. ppProtocolVersionL)`),
  and since Conway's whole range is PV 9..11 that makes no byte difference either. There is no
  `natVersion @10`, `@11` or `@13` gate in any encoder or decoder in the tree — those versions
  appear only in rule code.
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
- **Consequence if wrong**: none observable today — no codec gate exists between PV 9 and 11,
  or between 5 and 6, or 7 and 8. This is a **modelling** rule: read every "PV n" statement in
  this catalogue as "era whose `ProtVerLow` ≥ n". An implementation keyed on the live protocol
  version behaves identically today but is structurally wrong and will diverge the first time a
  within-era codec change lands.
- **Test vector**: CBOR-15 has **no standalone vector today** — there is no input that
  discriminates the two readings. The nearest runnable proxy is CBOR-22's: decode a Conway
  `TxBody` at PV 11, edit `feeTxBodyL`, re-encode; the bytes must equal
  `serialize' (natVersion @9) raw`.
- **Existing golden data**: `eras/*/impl/golden/tx.cbor` are produced at `eraProtVerLow @era`
  (see `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Era.hs:164-169`).

---

### CBOR-16: The auxiliary-data segment is a SPARSE map keyed by tx index, with its own 23 threshold
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the present-entry count and the index keys are bytes inside the hashed aux-data segment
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the index range check and the PV-9 duplicate flip decide whether the block decodes
- **Applies to**: Shelley..Conway
- **Behaviour**: The decoder requires every aux-data key to be in `0 .. bodiesLength-1`, else
  `"Some Auxiliarydata index is not in the range: 0 .. N"`. The map itself is decoded as an
  `IntMap`, whose `DecCBOR` instance uses `IntMap.fromList` for PV 2..8 (**duplicates
  silently last-wins**) and `decodeMapLikeEnforceNoDuplicatesInternal` from PV 9 on
  (duplicates rejected). This is exactly the generic map rule applied to `IntMap` — **see
  CBOR-04**; the only thing new here is the index range check.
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

### CBOR-18: a duplicate or unsorted `invalid_transactions` index makes the Haskell decoder raise, not decode
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED 2026-09-03 — the original claim that a negative `Seq.replicate` count yields an empty sequence is false; it raises. The trap and the consequence both change.
- **Deviation**: MECHANISM-FREE — Bean must reject a block with a duplicate `invalid_transactions` index, but may reject it cleanly instead of raising out of `Seq.replicate`
- **Applies to**: Alonzo, Babbage, Conway, Dijkstra (PV 5..12)
- **Behaviour**: The decoder checks only that each index lies in `0 .. bodiesLength-1`
  (`Alonzo/BlockBody/Internal.hs:239-244`). It does **not** check ascending order and does
  **not** reject duplicates. `alignedValidFlags` then folds with
  `Seq.replicate (x - prev - 1) Phase2Valid >< Phase2Invalid <| …`
  (`Alonzo/BlockBody/Internal.hs:285-289`). For a duplicate or out-of-order index the count
  `x - prev - 1` is **negative**, and `Data.Sequence.replicate` raises on a negative argument:
  ```haskell
  replicate n x
    | n >= 0      = runIdentity (replicateA n (Identity x))
    | otherwise   = error "replicate takes a nonnegative integer argument"
  ```
  So `bodiesLength = 2` with `invalid_transactions = [0,0]` does not produce a flag sequence at
  all. The first step gives `replicate (0 - (-1) - 1) = replicate 0`, and the second gives
  `replicate (0 - 0 - 1) = replicate (-1)`, which throws when the flags are forced by
  `Seq.zipWith4`. The result is an imprecise exception from inside deserialisation rather than a
  clean decoder failure. Note the range check runs *before* the flags are forced, so an
  out-of-range index does fail cleanly; only in-range duplicates and out-of-order indices reach
  the raise.
- **Naive-implementation trap**: Modelling `invalid_transactions` as a set of indices. A set
  silently collapses `[0,0]` to `{0}` and marks only transaction 0 invalid, so the block
  **decodes and is accepted** — while the Haskell node cannot decode it at all. That is an
  accept-versus-reject divergence on a block, in the direction that matters: the reimplementation
  accepts what the network rejects. The same applies to any implementation that sorts or
  de-duplicates the list before using it.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:239-244` (range check only),
  `.../Alonzo/BlockBody/Internal.hs:282-289` (`alignedValidFlags`), and
  `containers/src/Data/Sequence/Internal.hs:1699-1702` (`replicate` raises on a negative count).
- **Consequence if wrong**: A block the Haskell node rejects is accepted, and its transactions
  are settled with the wrong phase-2 validity — collateral consumed or not consumed against the
  rest of the network. Chain divergence.
- **Test vector**: `bodiesLength = 2`, `invalid_transactions = [0,0]` → the block must be
  **rejected**. Also `[1,0]` (descending, both in range) → rejected. Contrast `[0,1]` and `[1]`,
  which are well formed and must decode. See `conformance/vectors/cbor/CBOR-18.json`.
- **Existing golden data**: NONE. No committed block exercises a malformed `invalid_transactions`
  list, which is why this needs a hand-built vector.

### CBOR-19: The block wrapper splices raw segment bytes; array arity is 4 / 5 / 2 by era
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the outer array arity and the spliced segment bytes are the block's own encoding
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the flat body hash and the per-transaction `is_valid` position decide every Dijkstra block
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — hashing a re-encoding instead of the received span changes the hash of every non-canonical historical object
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the re-encode version decides the transaction id of any edited body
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — byte-first equality decides which witnesses deduplicate, and so which transactions validate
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
- **Verified**: CORRECTED by review 2026-09-03 — the empty-Redeemers default bytes are now stated (a0 from PV 9, 80 before)
- **Deviation**: MUST-INHERIT — the raw concatenation is the script-integrity preimage
- **Applies to**: Alonzo+ (PV 5+)
- **Behaviour**: `originalBytes (ScriptIntegrity redeemers dats langViews)` is
  `originalBytes redeemers <> (if dats is empty then "" else originalBytes dats) <> serialize' (eraProtVerLow @era) (encodeLangViews langViews)`.
  There is **no CBOR array/map wrapping** the three parts. The redeemers' bytes are **always**
  included; for a witness set that carried no key 5 they are the era-default encoding of an
  empty `Redeemers`, i.e. **`a0`** (Conway/Dijkstra) or **`80`** (Alonzo/Babbage). The missing-key
  default is `emptyRedeemers = Redeemers mempty` (`.../Alonzo/TxWits.hs:232-233`), and the
  `Redeemers` pattern builds it with `mkMemoizedEra @era` (`TxWits.hs:214`), i.e. re-encoded at
  `eraProtVerLow`: `encCBOR (Map.empty)` → `a0` from PV 9, `encodeFoldableEncoder … []` → `80`
  before (`TxWits.hs:160-172`). The datums' bytes are **conditionally omitted**. Redeemers and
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
  The mirror-image case — a tx with **datums but no redeemers** — pins the empty-`Redeemers`
  encoding: preimage = `a0` ‖ `<TxDats original bytes>` ‖ `<encodeLangViews …>` in
  Conway/Dijkstra, and `80` ‖ … in Alonzo/Babbage.
- **Existing golden data**: NONE (`eras/alonzo/impl/golden/translations.cbor` covers TxInfo, not this).

---

### CBOR-25: PlutusV1 cost models are hashed with an INDEFINITE-length list — a preserved Alonzo bug
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the indefinite list is part of the PlutusV1 language-view preimage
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the double encoding and the shortlex order are language-view preimage bytes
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
  **Missing cost model.** The value is `serialize' v (maybe encodeNull encodeCostModel costModel)`
  (`.../Alonzo/PParams.hs:573`), so a language that is enabled but absent from
  `costModelsValid` contributes the encoding of `null`, not an empty list: for PlutusV1 the
  double-bagged value is `41 f6` and the map is `a1 41 00 41 f6`; for PlutusV2 it is a bare
  `f6` and the map is `a1 01 f6`.
  Ground truth: GHCi `Base16.encode (serialize' (natVersion @5) (encodeLangViews (Set.singleton (getLanguageView pp PlutusV1))))`.
- **Existing golden data**: NONE. **High-value differential test.**

---

### CBOR-27: `Sized` records the byte span CONSUMED WHILE DECODING; `mkSized` re-encodes
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the recorded span feeds the min-UTxO and max-tx-size rules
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

### CBOR-28: Nested CBOR (tag 24) — the helper re-serialises at the current version, but both `TxOut` uses are insulated from it; the decoder demands full consumption
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — neither TxOut use of encodeNestedCbor re-serialises at the current version
- **Deviation**: MUST-INHERIT — the inner bytes, and the version they are validated at, decide the TxOut bytes and which languages parse
- **Applies to**: `Datum` inline data (Babbage+ TxOut key 2 variant), `script_ref` (TxOut key 3), Byron
- **Behaviour**: `encodeNestedCbor` = `encodeTag 24 <> encCBOR (serialize <currentVersion> value)`
  — i.e. the helper *serialises the value afresh* at whatever version the outer encoder is
  running at (`Encoding.hs:82-85`), then wraps it in a bytestring. **Both `TxOut` uses are
  insulated from that**, so neither actually varies with the outer version:
  - **Inline datums** never go through `encodeNestedCbor` at all. `BinaryData` keeps the
    received inner bytes and re-emits them verbatim:
    `encCBOR (BinaryData sbs) = encodeTag 24 <> encCBOR sbs` (`Plutus/Data.hs:217-218`).
  - **`script_ref`** does use it (`encodeKeyedStrictMaybeWith 3 encodeNestedCbor script`,
    `Babbage/TxOut.hs:599`), but `EncCBOR (AlonzoScript era)` is the `ToCBOR` default and
    `toCBOR = toEraCBOR @era . encode . encodeScript` (`Alonzo/Scripts.hs:719-720`) — pinned to
    `eraProtVerLow`. Native scripts inside are `MemoBytes` and emit their original bytes.
  Full consumption of the inner bytes is enforced in both cases, but at **different versions**:
  inline datums validate with `decodeFull' (eraProtVerLow @era)` (`Plutus/Data.hs:235-238`),
  while `script_ref` uses `decodeCIC` = `decodeNestedCborBytes` + `decodeFullAnnotator version`
  at the **current decoder version** (`Babbage/TxOut.hs:769-776`). `decodeNestedCbor` fails on
  any tag other than 24 (`DecoderErrorUnknownTag "decodeNestedCborTag"`).
- **Naive-implementation trap**: Re-encoding an inline datum instead of re-emitting its received
  bytes; or allowing trailing garbage inside the tag-24 bytestring. Note the asymmetry: a
  PlutusV4 reference script is version-gated by the *block's* era, an inline datum by
  `eraProtVerLow` (see CBOR-90).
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the preimage decides the datum hash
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
- **Verified**: CORRECTED by review 2026-09-03 — Metadatum leaves accept chunked bytes and text at every PV
- **Deviation**: MUST-INHERIT — whether a chunked bytestring decodes is a per-version acceptance boundary
- **Applies to**: all bytestring/text fields decoded via `decodeBytes` / `decodeString` /
  `decodeByteArray` (`Decoder.hs:358-361`, `:1379-1384`, `:1555-1560`) — **except `Metadatum`
  leaves**, which accept chunked bytes and text at **every** PV (`Metadata.hs:167-185`).
- **Behaviour**: Before PV 12 the decoders are the plain definite-only ones. From PV 12 they peek
  the token type and, if it is `TypeBytesIndef`/`TypeStringIndef`, loop chunks until the break
  byte and concatenate. So a 64-byte value may arrive as `5f 41 xx 41 yy … ff`. The
  concatenated value is what gets hashed / length-checked downstream — but the *original bytes*
  (for MemoBytes purposes) retain the chunking.
- **Naive-implementation trap**: Applying the rule uniformly in either direction. Shelley..Conway
  must reject chunked bytestrings **in ordinary fields**, but must **accept** them inside
  `Metadatum` at every version: `decodeMetadatum` handles `TypeBytesIndef` with
  `decodeByteArrayIndefLen` and `TypeStringIndef` with `decodeStringIndefLen`, with no version
  gate at all (`Metadata.hs:171-185`), and the 64-byte limit (CBOR-31) is measured on the
  **concatenation**. The chunks themselves must be definite —
  `decodeByteArrayIndefLen` loops `decodeByteArrayDefinite` (`Decoder.hs:1613-1621`); see
  CBOR-92. Also: do not normalise chunking away when re-encoding a memoized value.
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
- **Test vector**: `5f 41 61 41 62 ff` (chunked "ab") decoded as an ordinary `ByteString` field:
  PV 9 → decode failure; PV 12 → `"ab"`.
  The same bytes as a **metadatum value**, i.e. metadata `{0: 5f 41 61 41 62 ff}`, decode to
  `S "ab"` (as text: `7f 61 61 61 62 ff`) / `B "ab"` at **every** version 2..13.
- **Existing golden data**: NONE for the field case; the metadata exception is recorded in
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/CHANGELOG.md:21`
  ("Change `decodeMetadatum` to require definite-length chunks in indefinite-length bytestrings").

---

### CBOR-31: There is NO 64-byte bytestring chunking rule in the ledger — the 64-byte limits are metadata VALUE limits
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the 64-byte metadatum limit is skipped at PV 2 and enforced from PV 3, so it decides acceptance per era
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
  `toCBOR = Serialise.encode`). That rule is real, just not the ledger's — see CBOR-93.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — accepting a bignum metadatum accepts a block the network rejects
- **Applies to**: all eras (metadata)
- **Behaviour**: `decodeMetadatum` dispatches on `peekTokenType` and handles only
  `TypeUInt`, `TypeUInt64`, `TypeNInt`, `TypeNInt64`, `TypeBytes(Indef)`, `TypeString(Indef)`,
  `TypeListLen(64|Indef)`, `TypeMapLen(64|Indef)`. Everything else — including
  `TypeInteger` (which is what `cborg` reports for tag 2 / tag 3 bignums), booleans, null,
  floats and any other tag — falls through to
  `DecoderErrorCustom "metadata" "Unsupported token type <T>"`. The comment is explicit:
  *"We support -(2^64) .. 2^64-1, but not big integers / not even big integer representation of
  values within range"*.
  The arithmetic consequence is a hard bound: metadatum integers span exactly the CBOR integer
  range `-2^64 .. 2^64-1`. `2^64-1` (major type 0) and `-(2^64)` (major type 1) are accepted;
  `2^64` and `-(2^64+1)` are rejected, because they can only be expressed as bignums.
- **Naive-implementation trap**: Accepting `c2 41 05` (bignum 5) as metadatum integer 5. Also
  modelling the value with a signed 64-bit integer, which cannot hold `2^64-1`, or with an
  unbounded `BigInteger`, which would accept the bignum forms.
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
- **Test vector**: metadata `{0: c2 41 05}` must fail at every PV. At the range boundary:
  - `1b ffffffffffffffff` (= `2^64-1`) **accepted**
  - `3b ffffffffffffffff` (= `-(2^64)`) **accepted**
  - `c2 49 010000000000000000` (= `2^64`) **rejected**
  - `c3 49 010000000000000000` (= `-(2^64+1)`) **rejected**
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Binary/RoundTrip.hs:96-142`
  (`metadatumIntRangeSpec`) asserts exactly these four cases; it is directly runnable with
  `cabal test cardano-ledger-shelley:tests --test-options='--match "Metadatum"'`.

---

### CBOR-33: Metadatum re-encodes as DEFINITE length, preserves list/map ORDER and DUPLICATES
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — order and duplicates survive into the re-encoding, and so into the auxiliary-data hash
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
- **Verified**: CORRECTED by review 2026-09-03 — mary.cddl says multiasset<uint>, not multiasset<positive_coin>
- **Deviation**: MUST-INHERIT — the bare-integer form is nearly every TxOut's bytes, and `[coin, {}]` must decode before PV 12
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
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/cddl/data/mary.cddl:112`
  — `value = coin/ [coin, multiasset<uint>]`. Note `positive_coin` appears **only** in the
  Conway and Dijkstra CDDL (`conway.cddl:174`, `dijkstra.cddl:187`,
  `positive_coin = 1 .. max_word64` at `conway.cddl:193` / `dijkstra.cddl:210`); Mary's rule
  still admits `uint`, which is why `[5, {policy: {name: 0}}]` parses there at all.

---

### CBOR-35: MultiAsset zero quantities — silently PRUNED before PV 9, REJECTED from PV 9
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — pruning versus rejecting a zero quantity is an accept/reject flip at PV 9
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the bignum rejection and the Int64 bound are the mint field's acceptance boundary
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the 32-byte bound decides whether the value decodes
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — cropping trailing garbage is what makes historical mainnet UTxO entries decodable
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — collapsing an overflowing pointer to all-zeros decides which reward account is credited
- **Applies to**: pointer addresses and the `Ptr` CBOR group, PV < 9
- **Behaviour**: `decodePtrLenient` decodes three unbounded 7-bit-varint `Word64`s and calls
  `mkPtrNormalized`, which returns `Ptr (SlotNo32 0) (TxIx 0) (CertIx 0)` if **any** component
  does not fit its target width (`Word32` slot, `Word16` txIx, `Word16` certIx). From PV 9 the
  strict decoder is used, which fails instead. The same split exists for the CBOR-group `Ptr`
  (`decPtrStrict` vs `decPtrNormalized`).
- **Naive-implementation trap**: Failing on overflow at PV < 9, or clamping to `maxBound`
  instead of collapsing to all-zeros. This is the *value* half of pointer decoding; the *varint
  framing* half is CBOR-40, and the two share the PV 9 pivot but are separate rules — a decoder
  can get one right and the other wrong.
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
- **Verified**: CORRECTED by review 2026-09-03 — strict varint decoding starts at PV 9, not PV 7, and the first-byte test is an overflow check, not a minimality check
- **Deviation**: MUST-INHERIT — the first-byte width check is the pointer address's acceptance boundary from PV 9
- **Applies to**: PV >= 9 (strict pointer decoding). **PV 7..8 still use the lenient `Word64`
  path**: `fromCborBothAddr` selects `fromCborRigorousBothAddr True` there
  (`Address.hs:462-468`), `isPtrLenient = True` reaches `decodeStakeReference`
  (`Address.hs:716-730`), which picks `decodePtrLenient` — three unbounded
  `decodeVariableLengthWord64`s followed by `mkPtrNormalized` (`Address.hs:780-789`).
  `decodePtr`/`decodeVariableLengthWord32` is reached only from PV 9.
- **Behaviour**: `decodeVariableLengthWord32` allows at most 5 continuation groups and, on the
  last group, additionally checks the *first* byte satisfies `b0 .&. 0b11110000 == 0b10000000`,
  failing with `"More than 32bits was supplied"`. `decodeVariableLengthWord16` uses
  `0b11111100 == 0b10000000` and 3 groups. `decodeVariableLengthWord64` (the legacy path)
  has **no bound at all** — it loops via `fix`.
  The first-byte test is an **overflow** check, not a canonicity check: it only rejects values
  that do not fit 32 bits. A non-minimal encoding with leading zero groups passes it — e.g.
  `80 80 80 80 00` uses all five groups and decodes to slot **0** at PV 9.
- **Naive-implementation trap**: A generic LEB128-style varint reader with no leading-bit check
  would accept true 33-bit-plus values at PV ≥ 9. Conversely, *adding* a minimality check would
  reject pointer addresses the Haskell node accepts (see CBOR-87).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:852-873`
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
- **Consequence if wrong**: address accepted that the Haskell node rejects, or rejected that it
  accepts.
- **Test vector**: two pointers, both five 7-bit groups long:
  - slot varint `90 80 80 80 00` (first byte `0x90`, so `0x90 .&. 0xf0 = 0x90 ≠ 0x80` — a real
    33-bit value): **PV 7 → accepted and normalised to `Ptr 0 0 0`** by `mkPtrNormalized`;
    **PV 9 → fails** with `Decoding SlotNo: More than 32bits was supplied`.
  - slot varint `80 80 80 80 00` (non-minimal, all leading groups zero): **PV 9 → accepted**,
    decodes to slot `0`. Minimality is not checked at any version.
- **Existing golden data**: NONE.

---

### CBOR-41: Every `UnitInterval`/`NonNegativeInterval`/`PositiveInterval` on the wire is ALWAYS tagged 30, at every version
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — every BoundedRatio on the wire is tagged 30 in every era, encoder and decoder
- **Deviation**: MUST-INHERIT — tag 30 is part of every pool margin and PParamsUpdate byte string, at every version
- **Applies to**: every `UnitInterval` / `NonNegativeInterval` / `PositiveInterval` field (the
  `BoundedRatio` family) — all eras. Separately: bare `Rational`/`Ratio` values, of which there
  are none in any tx or block field.
- **Behaviour**: **Two codecs exist, and the one that matters is not the versioned one.**
  - **(a) `BoundedRatio`** (`UnitInterval`, `NonNegativeInterval`, `PositiveInterval`, …) bypasses
    the versioned codec entirely. `ToCBOR (BoundedRatio b a) = Plain.encodeRatioWithTag toCBOR u`
    and `EncCBOR` is the `ToCBOR` default, so **tag 30 is ALWAYS emitted, in every era including
    Shelley**. `FromCBOR` is `Plain.decodeRationalWithTag`, which `assertTag 30`, so the tag is
    **ALWAYS required** — untagged input fails at every version. Denominator `0` is rejected
    (`"Denominator cannot be zero"`). The pre-PV-12 decoder accepts a definite *or* indefinite
    pair (`decodeCollectionWithLen decodeListLenOrIndef`); from PV 12 the pair is decoded as the
    bounded integral type `a` via `decodeIntegralRational`, which also `assertTag 30`.
  - **(b) bare `Rational`/`Ratio`** follows the versioned rule: `encodeRatio` emits the tag from
    PV 9 and bare `[num, den]` before; `decodeRational` uses `allowTag 30` (permitted, not
    required) and rejects `d <= 0` only at PV < 2, so a **negative denominator is accepted** from
    PV 2. There is a prepared-but-unused `_decodeRationalFuture` that would *enforce* the tag
    from PV 10. **No tx or block field uses this codec** — the only bare `Rational` in a
    wire-adjacent type is `individualPoolStake` (`.../State/PoolDistr.hs:69`), which is ledger
    state / node-to-client.
- **Naive-implementation trap**: Emitting a bare `[num, den]` for a Shelley pool margin or a
  pre-Conway PParamsUpdate field because "tag 30 was added at PV 9". It was not: the CDDL says
  `unit_interval = #6.30([uint, uint])` for every era, Shelley included. Symmetrically,
  *accepting* an untagged `UnitInterval` is wrong at every version.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:381-385, 387-403, 405, 407-427`
  ```haskell
  instance (…) => ToCBOR (BoundedRatio b a) where
    toCBOR (BoundedRatio u) = Plain.encodeRatioWithTag toCBOR u
  instance (…) => FromCBOR (BoundedRatio b a) where
    fromCBOR = do
      r <- Plain.decodeRationalWithTag
      …
  instance (ToCBOR (BoundedRatio b a), Typeable b, Typeable a) => EncCBOR (BoundedRatio b a)
  ```
  the `assertTag 30` in `.../libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168`
  and in `decodeIntegralRational`
  (`.../libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-273`);
  CDDL `.../eras/shelley/impl/cddl/data/shelley.cddl:176`.
  The **unused** versioned codec is at
  `.../Binary/Encoding/Encoder.hs:301-306` and `.../Binary/Decoding/Decoder.hs:464-483`:
  ```haskell
  encodeRatio encodeNumeric r =
    ifEncodingVersionAtLeast (natVersion @9)
      (encodeRatioWithTag encodeNumeric r)
      (encodeRatioNoTag encodeNumeric r)
  ```
- **Consequence if wrong**: the *encoder* rule determines pool-registration-certificate and
  PParamsUpdate bytes, hence the TxBody hash and the tx id, on the forge path.
- **Test vector**: a pool margin of `1 % 2` inside a Shelley (PV 2) `StakePoolParams` encodes as
  `d8 1e 82 01 02` — and identically at PV 9. Decoding `82 01 02` as a `UnitInterval` **fails at
  every PV** (`assertTag 30`). For the unused bare codec: `82 20 20` decoded as a `Rational` at
  PV 2 yields `1 % 1` (the negative denominator is normalised, not rejected).
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/pparams.json` (JSON, not CBOR).

---

### CBOR-42: `allowTag` fails on a *different* tag; `assertTag` fails on *no* tag
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — an unexpected tag must fail and an absent one must not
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
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the null-optional site list now covers pool relays and metadata, Conway certificates and the governance types
- **Deviation**: MUST-INHERIT — which optional convention a field uses decides its bytes, hence the transaction id
- **Applies to**: all eras; the `null` convention is the rule in every pool certificate and in
  the whole Conway governance family, not a handful of exceptions.
- **Behaviour**: `encodeMaybe`/`encodeStrictMaybe`: `Nothing → 80`, `Just x → 81 <x>`.
  The `null` variants (`encodeNullMaybe`, `encodeNullStrictMaybe`) encode `Nothing` as `f6` and
  `Just x` as the **bare** `x`, with no wrapper at all. `decodeMaybe` requires exact-length
  arrays at PV < 2 and allows indefinite from PV 2; `decodeStrictMaybe` always allows both,
  because "Byron never used `StrictMaybe`".
  The `null` convention is used at these wire sites (grep over `eras/*/impl/src` and
  `libs/cardano-ledger-core/src`):
  - **`StakePoolParams`** — `sppMetadata` (`.../State/StakePool.hs:688`, decoder `:709`) and the
    relay `port` / `ipv4` / `ipv6` fields of `SingleHostAddr` and `SingleHostName`
    (`StakePool.hs:419-429`, decoder `:435-446`). These are in **every** pool registration
    certificate from Shelley onwards.
  - **Conway certificates** — `RegDRep`, `UpdateDRep` and `ResignCommitteeColdCert` anchors
    (`.../Conway/TxCert.hs:657, 663, 673`).
  - **Governance** — `VotingProcedure` anchor (`.../Conway/Governance/Procedures.hs:505`),
    `GovAction` previous-action-id and policy (`Procedures.hs:984-996`), `Constitution`
    guardrails script (`Procedures.hs:1053`).
  - **`MaxPledgeLeverage`** PParam (`.../Core/PParams.hs:373-377`) — see CBOR-91.
  - Alonzo genesis cost models (`.../Alonzo/Genesis.hs:100, 108`), Dijkstra account-balance
    intervals (`.../Dijkstra/Scripts.hs:674-675`), account state
    (`.../Conway/State/Account.hs:133-146`, `.../Shelley/State/Account.hs:67, 79`).
  - **Tx-level auxiliary data** in every era: Shelley (`.../Shelley/Tx.hs:162, 256`), Alonzo
    (`.../Alonzo/Tx.hs:443, 503`), Dijkstra (`.../Dijkstra/Tx.hs:398, 404, 415`).
  - Dijkstra block body leios/peras certs (`.../Dijkstra/BlockBody/Internal.hs:186-187`,
    decoder `:200-201`).
- **Naive-implementation trap**: Encoding optionals as `f6` uniformly — **or** as `80`/`81 x`
  uniformly. Both are wrong roughly half the time. Getting a pool relay's absent port wrong
  changes the TxBody bytes of a certificate that appears in ordinary mainnet traffic.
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
- **Consequence if wrong**: field bytes differ → TxBody hash differs → tx id differs.
- **Test vector**: `SNothing :: StrictMaybe Coin` → `80`; `SJust (Coin 1)` → `81 01`.
  Contrast a `SingleHostAddr` relay with no port and no IPv6:
  `84 00 f6 44 04 03 02 01 f6` (4-element sum: tag `00`, `f6` port, IPv4 bytes, `f6` IPv6) —
  **not** `84 00 80 … 80`.
- **Existing golden data**: `eras/*/impl/golden/tx.cbor` (every era's example tx carries a pool
  registration certificate with `null` relay fields).

---

### CBOR-44: PV 12 relaxes fixed-arity records to accept indefinite arrays — but only where a decoder was explicitly changed
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — the six Summands types already accepted indefinite arrays at every version; the real PV-12 relaxation is the RecD/enforceSize family
- **Deviation**: MUST-INHERIT — indefinite framing on a fixed-arity record is accepted or rejected per type and per version
- **Applies to**: PV 12 (Dijkstra)
- **Behaviour**: A set of decoders gained a PV-12 branch that swaps `decodeListLenOf n`
  (definite only) for `decodeRecordNamed "…" (const n)` (definite or indefinite + break).
  The `natVersion @12` sites split into two groups, and only the second is a behaviour change:
  - **Already accepted indefinite framing at every version** — `Credential`, `Nonce`, `DRep`,
    `Delegatee`, `Datum`, `GovAction`, `AlonzoScript`. These are `Summands` decoders, and
    `decodeClosed (Summands nm f) = decodeRecordSum nm (decodE . f)`
    (`.../Decoding/Coders.hs:512`) routes through `decodeRecordSum` → `decodeListLike` /
    `decodeListLikeT`, which consume the fields first and then accept **either** a definite
    length **or** a break token (`Decoder.hs:681-700`). Their PV-12 branches change only the
    error text. This is the same mechanism CBOR-54 describes.
  - **Newly accept indefinite framing at PV 12** — the `RecD` / `decodeListLenOf` /
    `enforceSize` family: tuples `(a,b)`/`(a,b,c)` (`.../Decoding/DecCBOR.hs:287-296`),
    `CertifiedVRF` (`.../DecCBOR.hs:632-645`), `ExUnits` and `Prices`
    (`.../Plutus/ExUnits.hs:207-243`), `Anchor` (`.../BaseTypes.hs:1003-1010`),
    `ValidityInterval` (`.../Allegra/Scripts.hs:153-159`), the `MaryValue` pair
    (`.../Mary/Value.hs:306-317`), `GovActionId` / `VotingProcedure` / `ProposalProcedure` /
    `Committee` / `Constitution`
    (`.../Conway/Governance/Procedures.hs:181-189, 487-497, 559-571, 628-638, 1036-1046`), and
    the **Allegra-shaped auxiliary-data array** (`.../Alonzo/TxAuxData.hs:245-257`, see CBOR-88).
    The mechanism is `decodeCount (RecD cn) n = decodeRecordNamed "RecD" (const n) (pure (n, cn))`
    (`Coders.hs:482`): the length check runs **before** any field is read, so an indefinite
    array fails immediately with `DecoderErrorCustom "RecD" "Excess terms in array"`.
- **Naive-implementation trap**: Blanket-accepting indefinite arrays at PV 12 (or nowhere) — but
  the sharper trap is testing the rule with a `Summands` type such as `Credential`, which
  accepts indefinite framing at *every* version and therefore proves nothing.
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
- **Test vector**: use a `RecD` type. `ExUnits` as `9f 01 02 ff` (indefinite 2-element array) →
  at PV 11 **fails** with `DecoderErrorCustom "RecD" "Excess terms in array"`; at PV 12
  **succeeds** as `ExUnits 1 2` (`.../Plutus/ExUnits.hs:207-215`). `Anchor` as
  `9f <url> <hash32> ff` behaves the same way.
  Do **not** use `9f 00 <keyhash> ff` (indefinite `Credential`): that succeeds at PV 11 too,
  because `Credential` is a `Summands` decoder.
- **Existing golden data**: NONE.

---

### CBOR-45: REFUTED — `decodeAnnSet` does NOT decode witness-set scripts; it has no wire-type users at all
- **Severity**: REFUTED
- **Verified**: REFUTED by review 2026-09-03
- **Deviation**: n/a — refuted
- **Applies to**: nothing on the wire. The real witness-set rules are **CBOR-84**.
- **Behaviour**: `decodeAnnSet` and its Coders wrapper `setDecodeA` are **dead code for wire
  types**. The only references in the whole ledger tree are the two definitions and one
  benchmark; no era module and no core module calls either. The rule they implement — tag
  allowed from PV 9, duplicates rejected only from PV 12 — is therefore not the witness-set
  rule, and taking it as such is wrong for three of the eight witness-set keys:
  - **Keys 0 and 2** (vkey and bootstrap witnesses) and **key 1** (native scripts) do happen to
    follow that shape, but via entirely different code (`nativeScriptsDecoder`,
    `addrWitsSetDecoder`).
  - **Keys 3, 6 and 7** (Plutus scripts) do **not**: `scriptDecoderV9` uses
    `decodeMapLikeEnforceNoDuplicates`, so duplicate Plutus scripts (by script hash) are
    rejected from **PV 9**, not PV 12.
  See CBOR-84 for the per-key regimes as they actually are.
- **Naive-implementation trap**: Implementing "annotator sets reject duplicates only from PV 12"
  as a blanket rule for the witness set. A Conway (PV 9..11) witness set with the same PlutusV1
  script twice is **rejected** by the Haskell node, not accepted.
- **Evidence**: definitions only —
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Annotated.hs:235-247`
  and `.../Binary/Decoding/Coders.hs:615-620`; the sole call site is
  `.../libs/cardano-ledger-binary/bench/Bench.hs:128, 131`.
  `grep -rl 'decodeAnnSet\|setDecodeA' --include='*.hs' eras/ libs/cardano-ledger-core/` returns
  nothing. The real decoders are `nativeScriptsDecoder`
  (`.../eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:689-706`) and
  `alonzoPlutusScriptDecoder` / `scriptDecoderV9` (`TxWits.hs:733-754`):
  ```haskell
  scriptDecoderV9 decodeScript = do
    allowTag setTag
    scriptMap <- decodeMapLikeEnforceNoDuplicates decodeListLenOrIndef $ do
      asHashedScriptPair <$> decodeScript
    when (Map.null scriptMap) $ fail "Empty list of scripts is not allowed"
    pure scriptMap
  ```
- **Consequence if wrong**: a duplicated Plutus script would be accepted at PV 9..11, which the
  Haskell node rejects → chain divergence.
- **Test vector**: witness set key 3 with the same PlutusV1 script twice → **accepted at PV 5..8**
  (collapses to one entry), **rejected from PV 9**. Contrast key 0 with the same vkey witness
  twice → accepted at PV 5..11 (collapses), rejected at PV 12.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Binary/Golden.hs:187-198`
  (`goldenDuplicateVKeyWitsDisallowed`) and `:212-229` (`goldenDuplicatePlutusScriptsDisallowed`).

---

### CBOR-46: `Url` / `DnsName` byte bound rises from 64 to 128 at PV 9
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the 64-to-128 pivot decides whether a pool registration certificate decodes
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the PV-9 leniency decides whether a cost-model governance action decodes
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the Int64 cap is an acceptance boundary on every redeemer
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — tolerating trailing bytes admits mutated transactions the network rejects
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
- **Severity**: COSMETIC
- **Verified**: CORRECTED by review 2026-09-03 — no ledger wire type is decoded with decodeVector
- **Deviation**: MAY-HARDEN — no ledger wire type is decoded with `decodeVector`, so the chunking pattern touches nothing on the acceptance path
- **Applies to**: **no ledger wire type** — general implementation guidance only.
  `grep -rn 'decodeVector\|encodeVector' eras/*/impl/src libs/cardano-ledger-core/src
  libs/cardano-ledger-api/src` returns nothing, and `VMap` goes through `decodeVMap`
  (list accumulation, `Decoder.hs:877-881`), not the container-skeleton path. The pattern is
  still worth copying for any length-prefixed allocation you do write.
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
- **Test vector**: library-level only. `9a ffffffff <no further bytes>` decoded through any
  length-prefixed container decoder must fail without allocating 4 G elements. There is no
  on-chain type that exercises this path in the Haskell node, so it cannot be a differential
  vector — treat it as a self-imposed hardening requirement.
- **Existing golden data**: NONE.

---

### CBOR-51: `OutputVRF` length is only checked from PV 12
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — length-checking `OutputVRF` before PV 12 rejects historical headers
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
  Note the decoding context: headers and blocks are decoded at `eraProtVerLow @era`
  (`decodeShelleyBlock = eraDecoder @era …`,
  `<C>/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Block.hs:327-329`,
  see CBOR-15/CBOR-79), so "PV 12" here means "a **Dijkstra-era** header", not "a header seen
  while the chain is at PV 12". The `hbVrfRes` field is a `CertifiedVRF` decoded with plain
  `decCBOR` inside `decodeRecordNamed "HeaderBody" (const 10)`
  (`/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:204-217`).
- **Existing golden data**: NONE.

---

### CBOR-52: Mempool transactions on the wire are wrapped in tag 24 (CBOR-in-CBOR)
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the tag-24 envelope decides whether a submitted transaction parses at all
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
- **Verified**: CORRECTED by review 2026-09-03 — there is no PV-12 relaxation on the Credential decode side
- **Deviation**: MUST-INHERIT — the credential shape is identical at every version, so an era-varying encoding changes certificate bytes
- **Applies to**: all eras
- **Behaviour**: The `ToCBOR`/`FromCBOR` (plain) instances pin `shelleyProtVer` (= 2)
  regardless of the actual era, with an explicit `NOTE` saying the encoding must not change
  without a coordinated consensus change. The versioned `EncCBOR` is a plain
  `encodeListLen 2 <> tag <> hash`, with an **identical decode shape at every version**:
  indefinite arrays are accepted throughout, because both the pre-PV-12 `Summands "Credential"`
  path and the PV-12 `decodeRecordSum "Credential"` path go through `decodeListLikeT`
  (see CBOR-44 and CBOR-54). Only the error text changes at PV 12.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the tag-counted array length is part of every certificate and governance-action byte string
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `81 00` is the neutral nonce's bytes inside PParams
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
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the little-endian order is the relay's bytes in every pool registration certificate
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
  protocol version": `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/CHANGELOG.md:26`.
- **Consequence if wrong**: pool relay bytes differ → pool registration hash differs.
- **Test vector**: `1.2.3.4` → `44 04 03 02 01`.
- **Existing golden data**: NONE.

---

### CBOR-57: `UTCTime` is a 3-element `[year, dayOfYear, picoseconds]` record
- **Severity**: COSMETIC
- **Verified**: CORRECTED by review 2026-09-03 — the framing regimes are inverted (PV >= 2 is definite-only) and the type reaches the wire only through SystemStart; deviation re-graded to CLIENT-CONTRACT 2026-09-07 by the consistency sweep
- **Deviation**: CLIENT-CONTRACT — `UTCTime` reaches the wire only through `SystemStart` on a local-state query (`deriving instance EncCBOR SystemStart`, `EncCBOR.hs:441`), so no block or transaction byte and no acceptance decision changes; what a changed framing changes is whether `cardano-cli` and every wallet can parse the system-start reply. This is one of the two query codecs the README names as the shape of this label.
- **Applies to**: `SystemStart` on the node-to-client queries. **Not** Byron or genesis
  structures: no ledger era type uses `UTCTime` on the wire at all — `grep 'UTCTime'` over
  `eras/*/impl/src` and `libs/cardano-ledger-core/src` finds only the instance definitions
  (`EncCBOR.hs:354-355`, `DecCBOR.hs:515-516`), and the only path to the wire is
  `deriving instance EncCBOR SystemStart` (`EncCBOR.hs:441`).
- **Behaviour**: Not tag 0 / tag 1 (RFC 8949 date-time). It is
  `encodeListLen 3 <> encodeInteger year <> encodeInt dayOfYear <> encodeInteger picos`.
  Decoding requires exactly 3 elements, and the framing rule is the **reverse** of what the
  module's own haddock says: **PV ≥ 2 accepts DEFINITE framing only** (`enforceSize`, which is
  `decodeListLen >>= matchSize` and fails on `TkListBegin`), while **PV < 2 accepts definite or
  indefinite** (`decodeRecordNamed`).
- **Naive-implementation trap**: Using standard CBOR date-time tags; or trusting the haddock at
  `Decoder.hs:1306-1311`, which claims the opposite ("[>= 2] - Allows variable list length
  encoding"). The cross-cutting PV-2 summary in this catalogue used to repeat that error.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:549-557`
  and `.../Decoding/Decoder.hs:1312-1317`
  ```haskell
  decodeUTCTime =
    ifDecoderVersionAtLeast
      (natVersion @2)
      (enforceSize "UTCTime" 3 >> timeDecoder)
      (decodeRecordNamed "UTCTime" (const 3) timeDecoder)
  ```
  with `enforceSize` at `.../Decoder.hs:1353-1354` (definite only) and `decodeRecordNamed` at
  `.../Decoder.hs:644-647` → `decodeListLikeT` (`:681-700`, definite or break).
- **Consequence if wrong**: node-to-client `SystemStart` query result rejected or mis-parsed.
- **Test vector**: `1970-01-01T00:00:00Z` → `83 19 07b2 01 00`, which decodes at **every** PV.
  The indefinite form `9f 19 07b2 01 00 ff` decodes at **PV 0/1 only** and **fails from PV 2**
  (`decodeListLen: unexpected token TkListBegin`).
- **Existing golden data**: NONE.

---

### CBOR-58: `SlotNo`, `BlockNo` and `WithOrigin` go through the `serialise` package, not `EncCBOR`
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — the vector now demands a GHCi-derived expected value for the serialise-package shape
- **Deviation**: MUST-INHERIT — `SlotNo` reaches the transaction wire as `ttl`/`invalidHereafter`, so its shape is TxBody bytes
- **Applies to**: all eras
- **Behaviour**: `EncCBOR SlotNo = fromPlainEncoding . Serialise.encode` — the encoding is
  whatever `Codec.Serialise` does for `Word64` (a bare unsigned integer), and it is **not**
  version-dependent. `WithOrigin t` likewise. There is a `TODO: Remove usage of 'serialise'
  package` at the site.
- **Naive-implementation trap**: Assuming `WithOrigin` follows the ledger's `Maybe` convention
  (`80`/`81 x`). `WithOrigin` derives `Serialise` generically (in `cardano-base`,
  `cardano-slotting/src/Cardano/Slotting/Slot.hs:52-64` — outside the pinned ground-truth set),
  so its shape is whatever the `serialise` package's generic derivation produces, which is
  **not** the ledger's `Maybe` shape and must be read off the running code rather than assumed.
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
- **Test vector**: `SlotNo 5` → `05`. For `WithOrigin` the expected bytes must be **derived, not
  guessed**: read them off GHCi with
  `Base16.encode (serialize' v (Origin :: WithOrigin SlotNo))` and
  `Base16.encode (serialize' v (At (SlotNo 5)))`, then contrast against the
  `encodeWithOrigin` shape (`80` for `Origin`, `81 05` for `At (SlotNo 5)`) to confirm which
  convention a given call site uses.
- **Existing golden data**: NONE.

---

### CBOR-59: `Natural` encoding round-trips through `Integer`, and `decodeNatural` rejects negatives after the fact
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a `Natural` field accepting bignums where the mint field does not is an acceptance boundary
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the `0x82` discriminator is what makes Byron UTxO entries and bootstrap witnesses decodable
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the redeemer wire shape is part of the script-integrity preimage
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
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — duplicate redeemer keys must be accepted and the last wire entry must win
- **Applies to**: Alonzo+ PV 9..13
- **Behaviour**: `decodeMapRedeemers` collects pairs with `decodeListLikeWithCount` and builds
  the result with `Map.fromList` — last occurrence wins, no size-vs-count check. This is
  unlike every other map in the ledger from PV 9 (CBOR-04). The only emptiness check is
  `"Expected redeemers map to be non-empty"`.
- **Naive-implementation trap**: Applying the generic PV-9 duplicate rule here and rejecting a
  transaction the Haskell node accepts. Note also which entry wins:
  `decodeListLikeWithCount … (:)` accumulates in reverse, `NE.reverse` restores wire order, and
  `Map.fromList` then keeps the **last** wire entry — so of two entries with the same purpose
  key, the **second one on the wire** survives.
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
  single-entry map holding **`v2`** (the last wire entry). The transaction is *not* rejected.
- **Existing golden data**: NONE.

---

### CBOR-63: TxWits field indices — non-monotonic encoder order, and PlutusV4 has NO witness-set index
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the key set and the encoder's emission order are the witness segment's bytes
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
- **Verified**: CORRECTED by review 2026-09-03 — the Shelley script-witness decoder is witField 1, not the generic mapTraverseableDecoderA helper
- **Deviation**: MUST-INHERIT — the bare-list form and the recomputed hash are the witness set's bytes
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
  decoder `.../Shelley/TxWits.hs:262-269` — the `witField 1` case:
  ```haskell
      witField 1 =
        fieldAA
          (\x wits -> wits {stwrScriptTxWits = x})
          ( D $
              mapTraverseableDecoderA
                (decodeList decCBOR)
                (Map.fromElems (hashScript @era))
          )
  ```
  (`mapTraverseableDecoderA` itself is the generic helper at `.../Shelley/TxWits.hs:276-281`;
  it is not the decoder.)
- **Consequence if wrong**: witness set bytes differ.
- **Test vector**: witness set with two identical native scripts at PV 2 → decodes to a
  one-element map, re-encodes to a one-element list.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/golden/tx.cbor`.

---

### CBOR-65: Alonzo/Babbage accept EMPTY witness-set fields, including a known decoder bug on keys 6 and 7
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — the tagged empty-field test covers seven keys, not eight - key 5 is not a set
- **Deviation**: MUST-INHERIT — an empty witness field must decode in Alonzo/Babbage and must fail from PV 9
- **Applies to**: Alonzo (PV 5..6) and Babbage (PV 7..8)
- **Behaviour**: All eight witness-set fields (0..7) decode successfully when supplied as an
  **empty** list, even though the encoder always omits them. The test suite documents keys 6
  and 7 as an outright decoder bug that was only neutralised by the PV-9 non-empty rules.
  From PV 9, keys 0, 1, 2, 3, 4, 5, 6, 7 all require non-empty content. Conway's failure test
  covers **all eight untagged** (keys 0..7) but only **seven tagged** (0, 1, 2, 3, 4, 6, 7) —
  key 5 is redeemers, which is not a set and has no tag-258 form at all.
  The error string differs by field: keys 0, 1, 2, 4 and 5 fail with
  `"Empty list found, expected non-empty"`, while keys 3, 6 and 7 (the Plutus script keys) fail
  with `"Empty list of scripts is not allowed"`.
- **Naive-implementation trap**: Rejecting empty fields in Alonzo/Babbage; or expecting a
  tag-258 form on key 5.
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
  Conway counterpart: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Binary/Golden.hs:125-141`
  ("Untagged", keys 0..7) and `:142-156` ("Tagged", keys 0, 1, 2, 3, 4, 6, 7 — no key 5).
- **Consequence if wrong**: block rejected that the Haskell node accepts.
- **Test vector**: witness set `a1 06 80` → decodes at PV 5..8, fails at PV 9+ with
  `"Empty list of scripts is not allowed"`. Also `a1 06 d9 0102 80` (tag-258'd empty) → fails at
  PV 9+. `a1 00 80` (empty vkey witnesses) fails at PV 9+ with
  `"Empty list found, expected non-empty"` — different string, same era boundary.
- **Existing golden data**: the two test modules above; they can be read as vector definitions.

---

### CBOR-66: Auxiliary data has THREE wire shapes discriminated by token type; the Alonzo shape uses a MANDATORY tag 259
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the token-type discrimination and the mandatory tag 259 decide whether auxiliary data parses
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the emitted shape decides the aux-data hash and the accepted shape decides parsing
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
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — no input can reach the append path, because a duplicate key 1 is already rejected, so append and replace are indistinguishable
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the prefix byte decides the script hash and the enum index decides the language view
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
- **Test vector**: the well-known always-succeeds script. What gets hashed is the
  `originalBytes` of the `Plutus l`, i.e. the **CBOR-wrapped flat program**
  `4d01000033222220051200120011` (14 bytes: `4d` = bytes(13), then the 13-byte flat program) —
  *not* the inner 13 bytes.
  ```
  PlutusV1 : blake2b224(0x01 ‖ 4d01000033222220051200120011)
           = 67f33146617a5e61936081db3b2117cbf59bd2123748f58ac9678656
  PlutusV2 : blake2b224(0x02 ‖ 4d01000033222220051200120011)
           = 793f8c8cffba081b2a56462fc219cc8fe652d6a338b62c7b134876e7
  ```
  The V1 value is the well-known always-succeeds script hash, so this vector is
  self-checking. Hashing the 13-byte inner flat program instead gives
  `36137e3d612d23a644283f10585958085aa255bdae4076fcefe414b6` — wrong, and a common mistake.
- **Existing golden data**: NONE.

---

### CBOR-70: `guardPlutus` gates each language behind a minimum protocol version
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the per-language minimum version is an acceptance boundary on every script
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the shared tags and prefix decide the hash of every Shelley multisig still in the UTxO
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
- **Verified**: CORRECTED by review 2026-09-03 — the decoder accepts indefinite framing at every PV
- **Deviation**: MUST-INHERIT — enforcing 32 bytes in Conway rejects a bootstrap witness the network accepts
- **Applies to**: bootstrap witnesses, PV 12+
- **Behaviour**: Before PV 12 the chain code is an unchecked bytestring of any length; from
  PV 12 it must be 32 bytes, else `"ChainCode is expected to be 32 bytes in size"`. The
  **encoder** emits a 4-element definite array `[vkey, signature, chainCode, attributes]`
  (`encodeListLen 4`, `Bootstrap.hs:103`) in all eras, but the **decoder** is
  `decodeRecordNamed "BootstrapWitness" (const 4)` (`Bootstrap.hs:109-111`), so it accepts
  definite **or** indefinite framing (`9f … ff`) at every PV. The Conway CDDL says
  `chain_code : bytes`; the Dijkstra CDDL says `chain_code : bytes .size 32`.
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
  Separately, the same witness written with indefinite framing (`9f <vkey> <sig> <cc> <attrs> ff`)
  **decodes at every PV**, encoder shape notwithstanding.
- **Existing golden data**: the two CDDL files.

---

### CBOR-73: Folded into CBOR-32
- **Severity**: FOLDED
- **Verified**: FOLDED by review 2026-09-03 — merged into CBOR-32; nothing in it was wrong
- **Deviation**: n/a — folded
- **Applies to**: n/a — see CBOR-32.
- **Behaviour**: The `-2^64 .. 2^64-1` bound is the arithmetic consequence of CBOR-32's "no
  `TypeInteger`, no bignum tags" rule, not a separate check. The bound, its four boundary
  vectors and the runnable `metadatumIntRangeSpec` reference now live in CBOR-32.
- **Naive-implementation trap**: see CBOR-32.
- **Evidence**: see CBOR-32.
- **Consequence if wrong**: see CBOR-32.
- **Test vector**: see CBOR-32.
- **Existing golden data**: see CBOR-32.

---

### CBOR-74: Moved to the fees/value catalogue — `Val.size` is a min-UTxO rule concern, not serialisation
- **Severity**: REFUTED
- **Verified**: REFUTED by review 2026-09-03
- **Deviation**: n/a — refuted
- **Applies to**: n/a here. This belongs in the **fees/value catalogue** as a `Val.size`
  min-UTxO concern.
- **Behaviour**: `Val.size` computes the width of the *in-memory* `CompactValue`
  representation in `Word64`s; it never appears on the wire and no encoder or decoder consults
  it. Its documented-wrong ada-only branch
  (`.../eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:233-240`,
  `!WARNING! This branch is INCORRECT in the Mary era and should ONLY be used in the Alonzo ERA.`)
  feeds the min-UTxO rule, so it is a ledger-rule conformance item, not a CBOR one. Note that
  the *serialisation* half of output sizing — that the size fed to min-UTxO is the **received**
  byte span, not a re-encoding — is a genuine CBOR finding and stays here as **CBOR-27**.
- **Naive-implementation trap**: see the fees/value catalogue.
- **Evidence**: see the fees/value catalogue.
- **Consequence if wrong**: `OutputTooSmallUTxO` divergence — a rule outcome, not a parse failure.
- **Test vector**: see the fees/value catalogue.
- **Existing golden data**: NONE.

---

### CBOR-75: Dijkstra transactions have TWO wire shapes, and the `is_valid` flag sits in a different position in each
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the flag's position differs by context and decides whether the transaction parses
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
  Note the Haskell **encoder never emits the 4-element mempool form**: `toCBORForMempoolSubmission`
  uses `OmitC dtIsPhase2Valid` (`.../eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:391-398`),
  so the flag is always omitted on the mempool path and the 4-element form is decode-only. The
  golden `eras/dijkstra/impl/golden/tx.cbor` confirms it — it starts `83 b7 …`, a 3-element array.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Binary/Golden.hs:294-415`.

---

### CBOR-76: Duplicate delegation certificates decode fine Shelley..Babbage and fail from Conway
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — duplicates are accepted through Babbage, not just Shelley and Allegra
- **Deviation**: MUST-INHERIT — duplicate certificates must decode through Babbage and must fail from Conway
- **Applies to**: TxBody key 4
- **Behaviour**: **Shelley through Babbage** (PV 2..8) store certs in a `StrictSeq` and accept
  duplicates — not just Shelley and Allegra. Conway stores them in an `OSet` and the decoder
  rejects duplicates with
  `"Final number of elements: 1 does not match the total count that was decoded: 2"`.
- **Naive-implementation trap**: Using an ordered set everywhere; or applying the Conway rule
  from Mary or Alonzo onwards.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Binary/Golden.hs:133-135`
  (`shelleyDecodeDuplicateDelegCertSucceeds`, "Decodes duplicate delegation certificates successfully");
  the same expectation runs for Alonzo **and Babbage** via
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/Golden.hs:113-114`
  (`allegraDecodeDuplicateDelegCertSucceeds`), which Babbage's suite re-exports
  (`.../eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Binary/Golden.hs:24`,
  `AlonzoGolden.spec @era`). The Mary/Alonzo/Babbage bodies all keep `StrictSeq` certs
  (`.../eras/allegra/impl/src/Cardano/Ledger/Allegra/TxBody.hs:98`).
  Conway counterpart: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Binary/Golden.hs:103-113`
  (`conwayDecodeDuplicateDelegCertFails`).
- **Consequence if wrong**: chain divergence across the whole Shelley..Babbage segment.
- **Test vector**: TxBody key 4 containing the same `StakeRegistration` twice → succeeds at
  PV 2, 3, 4, 5, 6, 7 **and 8**; fails at PV 9.
- **Existing golden data**: the two test modules above.

---

### CBOR-77: The Haskell round-trip harness enforces DECODE-THEN-ENCODE BYTE IDENTITY — mirror it as your primary conformance test
- **Severity**: INTEROP (test-methodology finding)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the byte-identity law is the codec's own: a codec that normalises framing changes transaction ids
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

### CBOR-78: Folded into CBOR-02 and CBOR-04
- **Severity**: FOLDED
- **Verified**: FOLDED by review 2026-09-03 — merged into CBOR-02 and CBOR-04; nothing in it was wrong
- **Deviation**: n/a — folded
- **Applies to**: n/a — see CBOR-02 (sets) and CBOR-04 (maps).
- **Behaviour**: This restated the PV ≥ 9 four-shape set rule and the duplicate rules already
  given by CBOR-02 and CBOR-04. The four set byte-vectors now live in CBOR-02's test vector, the
  two map byte-vectors in CBOR-04's, and both carry the `Success.hs` / `Failure.hs` references.
- **Naive-implementation trap**: see CBOR-02.
- **Evidence**: see CBOR-02 and CBOR-04.
- **Consequence if wrong**: see CBOR-02.
- **Test vector**: see CBOR-02 and CBOR-04.
- **Existing golden data**: see CBOR-02 and CBOR-04.

---

### CBOR-79: The codec version is `eraProtVerLow @era` at every network entry point — the live protocol version is never threaded into a codec
- **Severity**: INTEROP (structural)
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the codec version chooses the framing every hash preimage is built from
- **Applies to**: all eras; blocks, headers, transactions, mempool submissions, `MemoBytes`
- **Behaviour**: There is exactly one place a codec version comes from, and it is the *era*, not
  the ledger state. Consensus pins it on both directions of the block codec —
  `encodeShelleyBlock = toEraCBOR @era` and
  `decodeShelleyBlock = eraDecoder @era $ (. Full) . runAnnotator <$> decCBOR` — and on the
  mempool path, where `FromCBOR (GenTx (ShelleyBlock proto era))` unwraps the CBOR-in-CBOR and
  then runs `eraDecoder @era`. Both helpers resolve to `eraProtVerLow`:
  `toEraCBOR = toPlainEncoding (eraProtVerLow @era) . encCBOR` and
  `eraDecoder = toPlainDecoder Nothing (eraProtVerLow @era)`. `MemoBytes` construction uses the
  same constant (CBOR-22). **Consequence for reading this catalogue: every "PV n" statement means
  "an era whose `ProtVerLow` ≥ n", never "the chain is currently at PV n".** There is no codec
  gate at `natVersion @10`, `@11` or `@13` anywhere in the tree; those versions appear only in
  rule code.
- **Naive-implementation trap**: Wiring the live `ProtVer` from the ledger state into the codec —
  "correct" by analogy with the rules, and structurally wrong. It happens to produce identical
  bytes today, because Conway (9..11), Alonzo (5..6) and Babbage (7..8) have no within-era codec
  change. The first era that gains one will diverge silently.
- **Evidence**: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Block.hs:316-320` and `:322-329`
  ```haskell
  encodeShelleyBlock = toEraCBOR @era

  decodeShelleyBlock =
    eraDecoder @era $
      (. Full) . runAnnotator <$> decCBOR
  ```
  mempool: `/Users/angerman/Projects/iohk/ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:261-265`;
  the two helpers: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core/Era.hs:233` and `:260`.
- **Consequence if wrong**: no observable difference today; a latent divergence at the next
  within-era codec change, and confused reasoning about every other finding in this file.
- **Test vector**: none discriminating today (see CBOR-15). The closest observable proxy is
  CBOR-22's re-encode-after-edit vector.
- **Existing golden data**: `eras/*/impl/golden/tx.cbor` are all produced at `eraProtVerLow @era`
  (`/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Era.hs:164-169`).

---

### CBOR-80: Babbage+ `TxOut` has TWO wire shapes — the encoder emits the legacy 2/3-element ARRAY whenever there is no inline datum and no reference script
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the legacy array form is nearly every Babbage+ output's bytes, hence the transaction id
- **Applies to**: Babbage, Conway, Dijkstra (`TxBody` keys 1 and 16)
- **Behaviour**: The map shape everyone remembers from the Babbage CDDL is **not** the default.
  The encoder branches on the constructor:
  - `TxOutCompact addr val` (no datum, no script) → **`encodeListLen 2`**, i.e. `82 <addr> <val>`
  - `TxOutCompactDH addr val dh` (datum **hash**, no script) → **`encodeListLen 3`**,
    i.e. `83 <addr> <val> <datahash>`
  - `TxOutCompactDatum` (inline datum) or `TxOutCompactRefScript` (reference script) → the sparse
    **map** form via `encodeTxOut`.
  Since the overwhelming majority of outputs have neither an inline datum nor a reference script,
  **most Babbage+ outputs on chain are legacy arrays**, byte-identical to Alonzo outputs.
  The map form is `Keyed` with key 0 = address, key 1 = value (both always present and both
  required on decode), key 2 = `Datum` **omitted when `NoDatum`**, key 3 = reference script
  wrapped in `encodeNestedCbor` and omitted when absent.
  The decoder dispatches on `peekTokenType`: `TypeMapLen`/`TypeMapLenIndef` → the sparse map;
  **anything else** → the array path, which accepts a definite length of exactly 2 or 3
  (`"Wrong number of terms in TxOut"` otherwise) **or** an indefinite array of 2 or 3 elements
  terminated by a break (`"Excess terms in TxOut"` otherwise).
- **Naive-implementation trap**: Always emitting the map form because the CDDL lists it first, or
  because a wallet library does. That changes the bytes of nearly every output, hence the TxBody
  hash, hence the tx id — and it also changes `sizedSize` (CBOR-27) and therefore the min-UTxO
  and tx-size rule outcomes.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:505-510`
  ```haskell
  instance (EraScript era, Val (Value era)) => EncCBOR (BabbageTxOut era) where
    encCBOR = \case
      TxOutCompactRefScript addr cv d rs -> encodeTxOut addr cv d (SJust rs)
      TxOutCompactDatum addr cv d -> encodeTxOut addr cv (Datum d) SNothing
      TxOutCompactDH addr cv dh -> encodeListLen 3 <> encCBOR addr <> encCBOR cv <> encCBOR dh
      TxOutCompact addr cv -> encodeListLen 2 <> encCBOR addr <> encCBOR cv
  ```
  map encoder `.../Babbage/TxOut.hs:593-599`
  ```haskell
  encodeTxOut cAddr cVal datum script =
    encode $
      Keyed (,,,,)
        !> Key 0 (To cAddr)
        !> Key 1 (To (fromCompact cVal))
        !> Omit (== NoDatum) (Key 2 (To datum))
        !> encodeKeyedStrictMaybeWith 3 encodeNestedCbor script
  ```
  decoder dispatch and the array path `.../Babbage/TxOut.hs:553-581`; required map fields
  `[(0, "addr"), (1, "val")]` at `:663-666`.
- **Consequence if wrong**: TxBody hash mismatch on nearly every Babbage+ transaction → tx id
  differs → every witness signature invalid.
- **Test vector**:
  - ada-only output, no datum, no script → `82 <addr bytes> 1a 001e8480` (2-element array),
    **not** `a2 00 <addr> 01 1a 001e8480`.
  - output with a datum **hash** → `83 <addr> <val> 58 20 <32-byte hash>`.
  - output with an inline datum `01` → map form
    `a3 00 <addr> 01 <val> 02 82 01 d8 18 41 01` — key 2's value is the `Datum` sum
    (`Datum d → 82 01 <BinaryData>`, `.../Plutus/Data.hs:297-301`) and `BinaryData` is
    `d8 18 41 01`.
  - the same output written as an indefinite 2-element array `9f <addr> <val> ff` must **decode**
    (and its `sizedSize` must be the received length, CBOR-27), but must never be **emitted**.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/golden/tx.cbor`,
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/tx.cbor` — inspect TxBody
  key 1 and confirm which outputs are arrays and which are maps.

---

### CBOR-81: Alonzo+ transaction size for the min-fee rule is computed over a 3-element encoding WITHOUT `is_valid`, at `eraProtVerLow`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the 3-element size feeds the min-fee rule directly
- **Applies to**: Shelley..Dijkstra (`getMinFeeTx` / `MaxTxSizeUTxO`)
- **Behaviour**: `sizeTxF` is **not** the length of the transaction as transmitted. It is
  `LBS.length (serialize (eraProtVerLow @era) (toCBORForSizeComputation tx))`, and
  `toCBORForSizeComputation` emits a **3-element** array `[body, wits, auxData/nil]` —
  deliberately omitting `is_valid`, "so that the size of transactions from Mary is unchanged".
  The transmitted Alonzo..Conway transaction is a 4-element array (CBOR-82), so the size used for
  fees is **smaller than the wire size**, by exactly the one byte the `is_valid` flag would add
  (plus nothing for the array header, which stays one byte). The Shelley analogue has the same
  shape and the same `eraProtVerLow` pinning.
- **Naive-implementation trap**: Using the received byte count, or re-serialising the full
  transaction, to feed `txFeePerByte`. Either gives a min fee one byte's worth too high, and the
  node rejects a correctly-fee'd transaction with `FeeTooSmallUTxO` — the exact failure mode of
  the mainnet regression preserved in `hex-block-node-issue-4228.cbor`.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:432-443`
  ```haskell
  -- | This ensures that the size of transactions from Mary is unchanged.
  -- The individual components all store their bytes; the only work we do in this
  -- function is concatenating
  toCBORForSizeComputation AlonzoTx {atBody, atWits, atAuxData} =
    encodeListLen 3
      <> encCBOR atBody
      <> encCBOR atWits
      <> encodeNullStrictMaybe encCBOR atAuxData
  ```
  and `.../Alonzo/Tx.hs:324-332`
  ```haskell
  sizeAlonzoTxF =
    to $
      errorFail
        . integralToBounded @Int64 @Word32
        . LBS.length
        . serialize (eraProtVerLow @era)
        . toCBORForSizeComputation
  ```
  consumed by `alonzoMinFeeTx` (`.../Alonzo/Tx.hs:445-456`); Shelley analogue
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Tx.hs:151-173`.
- **Consequence if wrong**: min-fee divergence → `FeeTooSmallUTxO` on a transaction the Haskell
  node accepts, or acceptance of an underpaying transaction.
- **Test vector**: take `eras/alonzo/impl/golden/tx.cbor` (2276 bytes on the wire), strip the
  `is_valid` element, re-frame as `encodeListLen 3`, and measure: that length — not 2276 — is
  what multiplies `txFeePerByte`.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/test-suite/golden/hex-block-node-issue-4228.cbor`
  is precisely a min-fee differential vector (`FeeTooSmallUTxO (Coin 1006053) (Coin 1001829)`);
  see appendix B.

---

### CBOR-82: The Alonzo..Conway top-level transaction is a 4-element array with `is_valid` BEFORE the auxiliary data — and the decoder also accepts 3
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the flag's position and the accepted 3-element form decide whether the transaction parses and how it settles
- **Applies to**: Alonzo, Babbage, Conway (PV 5..11)
- **Behaviour**: The encoder always emits four elements, in the order
  `[body, wits, is_valid, auxData/nil]` — note `is_valid` sits **third**, before the auxiliary
  data. The decoder is length-tolerant and shape-driven: after `body` and `wits` it peeks, and if
  the next token is a boolean it consumes it as `is_valid` and reports arity 4; otherwise it
  supplies `IsValid True` and reports arity 3. `decodeRecordNamed "AlonzoTx"` then matches that
  reported arity, so a **3-element** `[body, wits, auxData/nil]` transaction decodes as valid,
  and both framings (definite and indefinite) are accepted.
  Dijkstra moves the flag and splits the two contexts — that is CBOR-75.
- **Naive-implementation trap**: Putting `is_valid` last by analogy with the Dijkstra block form
  (CBOR-75), or requiring exactly four elements and rejecting the 3-element form.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:496-503`
  ```haskell
  toCBORForMempoolSubmission
    AlonzoTx {atBody, atWits, atAuxData, atIsPhase2Valid} =
      encode $
        Rec AlonzoTx
          !> To atBody
          !> To atWits
          !> To atIsPhase2Valid
          !> E (encodeNullStrictMaybe encCBOR) atAuxData
  ```
  (`encCBOR = toCBORForMempoolSubmission` at `:513`) and the decoder at `.../Alonzo/Tx.hs:539-554`
  ```haskell
        fmap snd $ decodeRecordNamed "AlonzoTx" fst $ do
          body <- decCBOR
          wits <- decCBOR
          (isValidFlagSupplied, isValid) <-
            peekTokenType >>= \case
              TypeBool -> do
                isValid <- decCBOR
                pure (True, isValid)
              _ -> pure (False, IsValid True)
          auxData <- decodeNullStrictMaybe decCBOR
          …
          pure (if isValidFlagSupplied then 4 else 3, tx)
  ```
- **Consequence if wrong**: every Alonzo..Conway transaction unparsable, or a phase-2-invalid
  transaction silently read as valid.
- **Test vector**: `84 <body> <wits> f5 f6` (4-element, valid, no aux data) and
  `84 <body> <wits> f4 f6` (phase-2 invalid) must both decode; `83 <body> <wits> f6` must decode
  as `IsValid True`. Contrast Dijkstra, where the block form is
  `84 <body> <wits> f6 <is_valid>` — flag **after** the aux data (CBOR-75).
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/golden/tx.cbor`,
  `.../eras/babbage/impl/golden/tx.cbor`, `.../eras/conway/impl/golden/tx.cbor` — each starts
  with `84` (Conway's first bytes are `84 b4 00 d9 0102 …`).

---

### CBOR-83: `StakePoolParams` gains an optional BLS key at PV >= 12, and the decoder PEEKS to decide whether it is present
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the peek decides the array arity, and so the certificate's bytes
- **Applies to**: Dijkstra (PV 12); every pool registration certificate
- **Behaviour**: `StakePoolParams` is a flat array whose **length is dynamic**, which is why it
  does not use `EncCBORGroup` (whose `listLen` is static). Below PV 12 it is 9 elements. From
  PV 12 the encoder inserts the BLS key immediately after `sppVrf` and emits **10** elements when
  `sppBlsKey` is `SJust`; when it is `SNothing` it emits nothing extra and the array is 9 again.
  The decoder cannot rely on the length, so after `sppVrf` it peeks:
  - a list token (`TypeListLen`/`TypeListLen64`/`TypeListLenIndef`) → decode a BLS key, count 1
  - `TypeNull` → consume the `null`, yield `SNothing`, and **still count 1**
  - anything else → the field is absent, count 0, and decoding continues with `sppPledge`
  The counted length `9 + extra` is then matched against the array header by
  `decodeRecordNamed "StakePoolParams" fst` (definite or indefinite framing).
  So there are **three** accepted PV-12 encodings: 10 elements with a key, 10 elements with `f6`
  in the key slot, and 9 elements with the slot absent — and the first field after the slot is a
  `uint` (`sppPledge`), which is what makes the peek unambiguous.
- **Naive-implementation trap**: Treating the BLS key as a plain optional and always writing
  `f6`, which produces a 10-element array where the Haskell encoder produces 9 — different bytes,
  different TxBody hash. Or assuming a fixed arity and mis-parsing every Dijkstra pool
  registration.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:670-688`
  ```haskell
  withStakePoolParamsFlatEncoding poolParams f =
    withCurrentEncodingVersion $ \v -> do
      let (extraLen, blsKeyEncoding)
            | v >= natVersion @12 =
                case sppBlsKey poolParams of
                  SJust lk -> (1, encCBOR lk)
                  SNothing -> (0, mempty)
            | otherwise = (0, mempty)
      f (9 + extraLen) $ …
  ```
  decoder `.../State/StakePool.hs:694-720`
  ```haskell
      decodeBlsKeyBackwardsCompatible = do
        peekTokenType >>= \case
          TypeListLen -> (\lk -> (1, SJust lk)) <$> decCBOR
          TypeListLen64 -> (\lk -> (1, SJust lk)) <$> decCBOR
          TypeListLenIndef -> (\lk -> (1, SJust lk)) <$> decCBOR
          TypeNull -> do
            decodeNull
            pure (1, SNothing)
          _ -> pure (0, SNothing)
  ```
- **Consequence if wrong**: Dijkstra pool-registration certificates unparsable, or a length
  mismatch (`Record StakePoolParams`) on an otherwise valid certificate.
- **Test vector**: a Dijkstra pool registration with no BLS key must encode as a **9**-element
  array (`89 <id> <vrf> <pledge> …`), not a 10-element one with `f6`. All three of
  `8a <id> <vrf> <blskey> <pledge> …`, `8a <id> <vrf> f6 <pledge> …` and
  `89 <id> <vrf> <pledge> …` must **decode** at PV 12; only the first and third are ever emitted.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/golden/tx.cbor`
  and `.../eras/dijkstra/impl/cddl/data/dijkstra.cddl`.

---

### CBOR-84: Witness-set duplicate and emptiness rules differ PER KEY and per version — Plutus scripts reject duplicates from PV 9, everything else from PV 12
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the per-key duplicate and emptiness pivots are accept/reject flips inside the witness set
- **Applies to**: Alonzo..Dijkstra `TxWits` keys 0..4, 6, 7 (this replaces the refuted CBOR-45)
- **Behaviour**: There is no single "witness set" rule. Each key group has its own decoder:
  - **Keys 0 and 2** (vkey witnesses, bootstrap witnesses):
    PV < 9 — `Set.fromList <$> decodeList decCBOR`: no tag, duplicates **collapse**, empty
    accepted. PV 9..11 — `allowTag 258`, `decodeNonEmptyList`, then `Set.fromList`: tag optional,
    empty **rejected**, duplicates still **collapse**. PV 12 —
    `decodeNonEmptySetLikeEnforceNoDuplicates`: duplicates **rejected**.
  - **Key 1** (native scripts): the same three regimes, but the collection is turned into a
    `Map ScriptHash (Script era)` keyed by the recomputed hash (CBOR-64), so "duplicate" means
    "same script hash". PV 12 uses `noDuplicateNonEmptySetAsMapDecoderAnn`.
  - **Keys 3, 6, 7** (PlutusV1/V2/V3 scripts): PV < 9 — `scriptDecoder`, plain `Map.fromList`,
    duplicates **collapse**, empty accepted. **PV >= 9** — `scriptDecoderV9`: `allowTag 258`,
    then `decodeMapLikeEnforceNoDuplicates`, so duplicates are **rejected three versions earlier
    than for every other key**, plus a non-empty check
    (`"Empty list of scripts is not allowed"`).
  - **Key 4** (`TxDats`): PV < 9 collapse; PV 9..11 tag + non-empty + collapse; PV 12 no
    duplicates.
  - **Key 5** (redeemers) is a map, not a set, and never rejects duplicates at all — CBOR-62.
- **Naive-implementation trap**: One duplicate rule for the whole witness set. Using PV 12 for
  Plutus keys accepts a Conway witness set the Haskell node rejects; using PV 9 for keys 0/1/2
  rejects one it accepts. Note also that the *error* differs: the count-mismatch decoders report
  `"Final number of elements: N does not match the total count that was decoded: M"` while the
  annotator ones report `"Duplicates found, expected no duplicates"`.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:616-634` (keys 0/2)
  ```haskell
      addrWitsSetDecoder = do
        let
          nonEmptyDecoder = do
            allowTag setTag
            Set.fromList . NE.toList <$> decodeNonEmptyList decCBOR
          nonEmptyNoDuplicatesDecoder =
            decodeNonEmptySetLikeEnforceNoDuplicates Set.insert (\s -> (Set.size s, s)) decCBOR
        ifDecoderVersionAtLeast (natVersion @12) nonEmptyNoDuplicatesDecoder nonEmptyDecoder
      setOrListWitsDecoder =
        ifDecoderVersionAtLeast (natVersion @9) addrWitsSetDecoder (Set.fromList <$> decodeList decCBOR)
  ```
  key 1: `nativeScriptsDecoder` at `.../Alonzo/TxWits.hs:689-706`;
  keys 3/6/7: `alonzoPlutusScriptDecoder` at `:733-742` and `scriptDecoderV9` at `:744-754`
  ```haskell
  scriptDecoderV9 decodeScript = do
    allowTag setTag
    scriptMap <- decodeMapLikeEnforceNoDuplicates decodeListLenOrIndef $ do
      asHashedScriptPair <$> decodeScript
    when (Map.null scriptMap) $ fail "Empty list of scripts is not allowed"
    pure scriptMap
  ```
  key 4: `DecCBOR (Annotator (TxDatsRaw era))` at `.../Alonzo/TxWits.hs:337-356`.
- **Consequence if wrong**: witness set accepted that the Haskell node rejects, or vice versa →
  chain divergence.
- **Test vector**: build a witness set containing the same item twice, per key:
  - key 0, same vkey witness twice → accepted PV 5..11 (collapses to one), **rejected PV 12**
  - key 1, same native script twice → accepted PV 5..11, **rejected PV 12**
  - key 3, same PlutusV1 script twice → accepted PV 5..8, **rejected from PV 9**
  - key 4, same datum twice → accepted PV 5..11, **rejected PV 12**
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Binary/Golden.hs:187-198`
  (`goldenDuplicateVKeyWitsDisallowed`), `:201-209` (`goldenDuplicateNativeScriptsDisallowed`),
  `:212-229` (`goldenDuplicatePlutusScriptsDisallowed`), `:231-239`
  (`goldenDuplicatePlutusDataDisallowed`); the whole set is driven from `:52-57`.

---

### CBOR-85: A witness set with no key 5 still contributes the era-default empty `Redeemers` bytes to the script-integrity preimage
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the era-default empty-redeemers bytes are part of the script-integrity preimage
- **Applies to**: Alonzo+ (script integrity hash, TxBody key 11)
- **Behaviour**: CBOR-24 says the redeemers' original bytes are *always* part of the preimage,
  even when empty. What "empty" serialises to is not obvious, because the value never came off
  the wire: the sparse decoder's initial accumulator is `emptyTxWitsRaw`, whose redeemers field
  is `emptyRedeemers = Redeemers mempty`, and the `Redeemers` pattern synonym constructs through
  `mkMemoizedEra @era`, i.e. it **serialises at `eraProtVerLow @era`** and memoizes the result.
  So the bytes are the era's own encoding of an empty redeemers collection:
  **`a0` in Conway and Dijkstra** (PV ≥ 9, `encCBOR` on an empty `Map` → `encodeMapLen 0`) and
  **`80` in Alonzo and Babbage** (PV < 9, `encodeFoldableEncoder … []` →
  `variableListLenEncoding 0` → `encodeListLen 0`).
- **Naive-implementation trap**: Contributing nothing at all for a transaction with datums but no
  redeemers (the obvious reading of "omit when empty"), or contributing `a0` in Alonzo/Babbage
  because that is what the current era does.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:229-233`
  ```haskell
  emptyTxWitsRaw :: AlonzoEraScript era => AlonzoTxWitsRaw era
  emptyTxWitsRaw = AlonzoTxWitsRaw mempty mempty mempty mempty emptyRedeemers

  emptyRedeemers :: AlonzoEraScript era => Redeemers era
  emptyRedeemers = Redeemers mempty
  ```
  the memoizing constructor at `.../Alonzo/TxWits.hs:211-214`
  (`Redeemers rs' = mkMemoizedEra @era $ RedeemersRaw rs'`), the version split at
  `.../Alonzo/TxWits.hs:160-172`, and `mkMemoizedEra = mkMemoized (eraProtVerLow @era)`
  (`.../libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:296-300`).
- **Consequence if wrong**: `ScriptIntegrityHash` mismatch → `PPViewHashesDontMatch` → every
  affected script transaction rejected.
- **Test vector**: a Conway transaction with datums and **no** redeemers — script-integrity
  preimage = `a0` ‖ `<TxDats original bytes>` ‖ `<encodeLangViews …>`. The same transaction in
  Babbage — `80` ‖ … . See CBOR-24.
- **Existing golden data**: NONE.

---

### CBOR-86: A language enabled without a cost model contributes `f6` (null) to its language view, not an empty list
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — `f6` is what the language-view map contains when a cost model is missing
- **Applies to**: Alonzo+ (script integrity hash)
- **Behaviour**: `getLanguageView` builds the view's value as
  `serialize' version (maybe encodeNull encodeCostModel costModel)` where
  `costModel = Map.lookup lang (costModelsValid (pp ^. ppCostModelsL))`. If the language is in
  use but **absent from the valid cost models**, the lookup is `Nothing` and the contribution is
  the encoding of CBOR `null`, i.e. `f6` — not an empty array, not an omitted entry. For PlutusV1
  the value is double-bagged as usual (CBOR-26), so it becomes `41 f6`.
- **Naive-implementation trap**: Treating a missing cost model as "skip this language" (which
  drops a map entry and changes the map length) or as an empty parameter list `80`/`9f ff`.
  Either way the language-view map bytes differ and every script transaction under that language
  fails `PPViewHashesDontMatch`. This is reachable in practice: a governance action can enable a
  language before its cost model lands.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:572-574`
  ```haskell
      costModel = Map.lookup lang (costModelsValid $ pp ^. ppCostModelsL)
      costModelEncoding = serialize' version $ maybe encodeNull encodeCostModel costModel
      version = BT.pvMajor $ pp ^. ppProtocolVersionL
  ```
- **Consequence if wrong**: `PPViewHashesDontMatch` for every transaction using the affected
  language.
- **Test vector**: `PParams` whose `costModelsValid` has no entry for PlutusV1, with PlutusV1 in
  use → `encodeLangViews {V1 view}` = `a1 41 00 41 f6`. For PlutusV2 under the same conditions →
  `a1 01 f6`.
- **Existing golden data**: NONE.

---

### CBOR-87: Non-minimal 7-bit varints inside pointer addresses are ACCEPTED at every version, PV 9 included
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — adding a minimality check rejects a pointer address, and so a block, that the network accepts
- **Applies to**: pointer addresses, all versions
- **Behaviour**: The strict pointer decoder used from PV 9 bounds the *value*, not the *encoding*.
  `decodeVariableLengthWord32` reads at most five 7-bit groups and, on the last one, checks that
  the **first byte** satisfies `b0 .&. 0b11110000 == 0b10000000`. That test asks "do the top bits
  of the first group contribute anything above 32 bits?" — it does not ask "is this the shortest
  encoding?". A varint whose leading groups are all zero passes it and decodes to the value those
  zeros do not change. There is no minimality check anywhere in the address decoder, at any
  protocol version.
- **Naive-implementation trap**: Adding a canonicity/minimality check to the varint reader
  because "PV 9 made pointers strict". A pointer address encoded as `80 80 80 80 00` would then
  be rejected where the Haskell node accepts it as slot 0 — a block the rest of the network
  considers valid.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:852-873`
  ```haskell
        d7last acc = do
          res <- decode7BitVarLength name buf (\_ -> failDecoding name "too many bytes.") acc
          -- Only while decoding the last 7bits we check if there was too many
          -- bits supplied at the beginning.
          unless (bufUnsafeIndex buf off0 .&. 0b11110000 == 0b10000000) $
            failDecoding name "More than 32bits was supplied"
          pure res
    d7 (d7 (d7 (d7 d7last))) 0
  ```
  the unbounded legacy path used at PV < 9 is `decodeVariableLengthWord64` (`Address.hs:876-882`,
  `fix (decode7BitVarLength name buf) 0` — no bound at all). See CBOR-40.
- **Consequence if wrong**: a valid pointer address, hence a valid block, rejected.
- **Test vector**: pointer address whose slot varint is `80 80 80 80 00` (five groups, all
  leading bits zero) → decodes to slot `0` at PV 9. Contrast `90 80 80 80 00`, whose first byte
  fails the mask → `Decoding SlotNo: More than 32bits was supplied` at PV 9, and normalises to
  `Ptr 0 0 0` at PV 7/8 (CBOR-39).
- **Existing golden data**: NONE.

---

### CBOR-88: The Allegra-shaped auxiliary-data ARRAY accepts indefinite framing only from PV 12, and the bare-map shape takes a separate PV-12 path
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — indefinite Allegra-shaped aux data is rejected before PV 12 and accepted at it
- **Applies to**: Alonzo+ decoders (all three aux-data shapes, CBOR-66)
- **Behaviour**: Of the three aux-data shapes, the **list** shape's framing rule changes at PV 12
  and the **map** shape's decoder is swapped for a different one:
  - list shape, PV < 12: `Ann (RecD AlonzoTxAuxDataRaw) <*! …` — and `RecD` runs
    `decodeRecordNamed "RecD" (const n)` **before any field is read** (CBOR-44), so an indefinite
    2-element array fails with `DecoderErrorCustom "RecD" "Excess terms in array"`.
  - list shape, PV 12: `decodeRecordNamed "AlonzoTxAuxDataRaw" (const 2)` around an explicit
    field sequence — definite **or** indefinite.
  - map shape, PV < 12: the `Ann (Emit …) <*! Ann From <*! …` program; PV 12:
    `decodeShelleyPv12`, a plain `decCBOR` for the metadata map with the script fields emitted
    empty. Both accept definite and indefinite maps, so this one is behaviour-preserving.
  - tag-259 shape: `TagD 259 $ SparseKeyed …` before PV 12, `assertTag 259 >> decodeSparseKeyed …`
    from PV 12 (see CBOR-89).
- **Naive-implementation trap**: Accepting `9f <metadata> <scripts> ff` as Allegra-shaped aux data
  in Alonzo..Conway. The Haskell node rejects it there and accepts it only in Dijkstra.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:245-257`
  ```haskell
        decodeAllegra =
          decode
            ( Ann (RecD AlonzoTxAuxDataRaw)
                <*! Ann From
                <*! D
                  (sequence <$> decodeStrictSeq decCBOR)
                <*! Ann (Emit Map.empty)
            )
        decodeDijkstra =
          decodeRecordNamed "AlonzoTxAuxDataRaw" (const 2) $ do
            metadata <- decCBOR
            annScripts <- sequence <$> decodeStrictSeq decCBOR
            pure $ AlonzoTxAuxDataRaw metadata <$> annScripts <*> pure Map.empty
  ```
  dispatch at `.../Alonzo/TxAuxData.hs:217-232`; `decodeShelleyPv12` at `:234-236`;
  `decodeCount (RecD cn)` at `.../Binary/Decoding/Coders.hs:482`.
- **Consequence if wrong**: aux data rejected that the Haskell node accepts (Dijkstra), or
  accepted where it should not be (Alonzo..Conway) → block-level divergence.
- **Test vector**: aux data `82 a0 80` (definite Allegra shape) decodes at every version ≥ 3.
  `9f a0 80 ff` (the same content, indefinite) **fails at PV 3..11** with
  `DecoderErrorCustom "RecD" "Excess terms in array"` and **succeeds at PV 12**.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/golden/tx.cbor`
  (definite shape only); the indefinite variant must be constructed with `Twiddle.hs`
  (appendix H).

---

### CBOR-89: Four sparse-map decoders swap machinery at PV 12 — same accepted inputs, different error strings
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — the two machineries accept exactly the same inputs; only the error strings differ
- **Applies to**: `TxWits`, Babbage+ `TxOut`, `PParamsUpdate` and Alonzo aux data, at PV 12
- **Behaviour**: Each of these types is decoded with the Coders-DSL `SparseKeyed` machinery below
  PV 12 and with `decodeSparseKeyed` from PV 12. The two are **behaviourally identical** on the
  accepted-input axis — both accept definite and indefinite maps, both reject duplicate keys, both
  reject unknown keys, both enforce the required-field list. What changes is the **error text**,
  exactly as CBOR-12 describes for `TxBody`:
  `DecoderErrorCustom "Duplicate key:" "<k> while decoding type <name>"` and the `Void not a
  valid key: <k>` wart become `"<TypeName>: Duplicate field key <k>"` and
  `"<TypeName>: Unknown field key <k>"`.
  CBOR-12 lists only `TxBody`; the same switch happens for these four as well.
- **Naive-implementation trap**: None on the accept/reject axis. This matters only if you match
  error strings — which a differential test harness very often does.
- **Evidence**: `TxWits` — `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:611-614`
  ```haskell
      ifDecoderVersionAtLeast
        (natVersion @12)
        (decodeSparseKeyed TypeName [] (pure emptyTxWitsRaw) decoderByKey)
        (decode $ SparseKeyed "AlonzoTxWits" (pure emptyTxWitsRaw) txWitnessField [])
  ```
  `TxOut` — `.../eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:615-619`;
  `PParamsUpdate` — `.../libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:262-268`;
  aux data — `.../eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:221-231`.
- **Consequence if wrong**: none on chain; false failures in a string-matching conformance suite.
- **Test vector**: `TxWits` with a duplicated key 0 fails at PV 11 with
  `"Duplicate key:"` / `"0 while decoding type AlonzoTxWits"` and at PV 12 with
  `"<TypeName>: Duplicate field key 0"`. Both are failures — only the message differs.
- **Existing golden data**: NONE.

---

### CBOR-90: Reference scripts are decoded at the CURRENT decoder version, inline datums at `eraProtVerLow`
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the two versions decide which script languages parse inside a TxOut
- **Applies to**: Babbage+ `TxOut` keys 2 and 3
- **Behaviour**: The two tag-24-wrapped payloads inside a `TxOut` are validated at **different**
  versions, and the difference is observable through `guardPlutus` (CBOR-70):
  - **key 3, `script_ref`** — `decodeCIC` reads `getDecoderVersion` and runs
    `decodeFullAnnotator version` over the inner bytes, i.e. **the version the outer decoder is
    running at**. Since blocks are decoded at `eraProtVerLow @era` (CBOR-79), this is the *era*
    version: a PlutusV4 reference script is decodable only inside a **Dijkstra-era** `TxOut`, and
    a PlutusV3 one only from Conway.
  - **key 2, inline datum** — `BinaryData` validates with `decodeFull' (eraProtVerLow @era)`, a
    constant of the type's own era, not of the decoding context.
  Both enforce full consumption of the inner bytes.
- **Naive-implementation trap**: Using one version for both, or using the live protocol version
  for either. The visible symptom is a reference script whose language gate fires (or fails to
  fire) one era early.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:769-776`
  ```haskell
  decodeCIC :: DecCBOR (Annotator b) => T.Text -> Decoder s b
  decodeCIC s = do
    version <- getDecoderVersion
    lbs <- decodeNestedCborBytes
    case decodeFullAnnotator version s decCBOR (LBS.fromStrict lbs) of
      Left e -> fail $ T.unpack s <> ": " <> show e
      Right x -> pure x
  ```
  (reached from `decoderByKey 3` / `bodyFields 3`, `TxOut.hs:639-641, 657-660`) versus
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:235-239`
  ```haskell
  decodeBinaryData (BinaryData sbs) = do
    let bs = fromShort sbs
    plutusData <- decodeFull' (eraProtVerLow @era) bs
    pure (MkData (mkMemoBytesShort plutusData sbs))
  ```
- **Consequence if wrong**: a reference script accepted an era early (or rejected an era late) →
  `MissingScriptWitnessesUTXOW` divergence.
- **Test vector**: a Babbage `TxOut` whose key 3 wraps a PlutusV3 script must **fail** (`PlutusV3
  is not supported until 9 major protocol version`), and the same bytes inside a Conway `TxOut`
  must succeed. A PlutusV4 reference script must fail everywhere before Dijkstra.
- **Existing golden data**: NONE.

---

### CBOR-91: `MaxPledgeLeverage` uses the `null` optional convention, not the array convention
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the `null` convention decides the PParamsUpdate bytes, hence the governance action id
- **Applies to**: Dijkstra `PParams` / `PParamsUpdate` (CIP-50)
- **Behaviour**: `MaxPledgeLeverage` wraps a `StrictMaybe NonNegativeInterval` and encodes it with
  `encodeNullStrictMaybe`, so it is `f6` when unset and the **bare** interval when set — not `80`
  and `81 <interval>`. Eras before Dijkstra do not have the parameter at all, which is equivalent
  to `SNothing`. Because the payload is a `BoundedRatio`, the set case is tagged 30 (CBOR-41):
  `d8 1e 82 <num> <den>`.
- **Naive-implementation trap**: Encoding it as `StrictMaybe`'s default array shape, or as an
  untagged rational. Either changes the PParamsUpdate bytes and hence the governance action id.
  This field is not in the CBOR-07 index table and is easily missed. See CBOR-43 for the full
  list of `null`-convention sites.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:367-377`
  ```haskell
  newtype MaxPledgeLeverage = MaxPledgeLeverage
    { unMaxPledgeLeverage :: StrictMaybe NonNegativeInterval
    }
    …
  instance EncCBOR MaxPledgeLeverage where
    encCBOR (MaxPledgeLeverage m) = encodeNullStrictMaybe encCBOR m

  instance DecCBOR MaxPledgeLeverage where
    decCBOR = MaxPledgeLeverage <$> decodeNullStrictMaybe decCBOR
  ```
  the parameter's introduction is recorded at
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/CHANGELOG.md:23-25`.
- **Consequence if wrong**: `PParamsUpdate` bytes differ → governance action hash differs → the
  proposal is a different proposal.
- **Test vector**: `MaxPledgeLeverage SNothing` → `f6`. `MaxPledgeLeverage (SJust (1 % 2))` →
  `d8 1e 82 01 02`. Not `80` / `81 d8 1e 82 01 02`.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-api/golden/dijkstra/cbor/`
  (the `queryCurrentPParams` goldens; see appendix D).

---

### CBOR-92: Chunks inside an indefinite-length metadatum bytestring or text must themselves be DEFINITE
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — a nested indefinite chunk must fail and a definite one must not, at every version
- **Applies to**: transaction metadata, all versions
- **Behaviour**: `decodeMetadatum` accepts chunked bytes and text at **every** protocol version
  (see the CBOR-30 exception), but the chunks are read with `decodeByteArrayDefinite`, so a
  nested indefinite chunk is a decode failure rather than a further level of chunking. The
  concatenation is what the 64-byte limit (CBOR-31) is measured against, and what ends up in the
  `B`/`S` metadatum value — but the *original bytes*, chunking included, are what the enclosing
  `TxAuxData` MemoBytes hashes.
- **Naive-implementation trap**: Recursing on chunks (accepting `5f 5f 41 61 ff ff`), or applying
  the PV-12 rule of CBOR-30 to metadata and rejecting chunked metadatum leaves in Shelley..Conway.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:171-185`
  ```haskell
      TypeBytesIndef -> do
        !ba <- unBA <$> decodeByteArrayIndefLen
        when (checkSizes && Prim.sizeofByteArray ba > 64) $
          decodeError "bytes .size (0..64): bytestring exceeds 64 bytes"
        return (B ba)
      …
      TypeStringIndef -> do
        !x <- decodeStringIndefLen
  ```
  and the chunk decoder itself,
  `.../libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1613-1621`
  ```haskell
  decodeByteArrayIndefLen = do
    decodeBytesIndef
    decodeSequenceLenIndef
      (flip (:))
      []
      (BA . mconcat . reverse . map unBA)
      decodeByteArrayDefinite
  ```
  changelog: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/CHANGELOG.md:21`.
- **Consequence if wrong**: metadata accepted that the Haskell node rejects, or rejected that it
  accepts — either way an aux-data-carrying block diverges.
- **Test vector**: metadatum `5f 41 61 41 62 ff` → `B "ab"` at **every** PV 2..13.
  `5f 5f 41 61 ff 41 62 ff` (a nested indefinite chunk) → **must fail** at every PV.
  A chunked value whose concatenation is 65 bytes → accepted at PV 2, rejected from PV 3
  (CBOR-31).
- **Existing golden data**: NONE.

---

### CBOR-93: Plutus `Data` re-encoding splits leaves longer than 64 bytes into indefinite-length chunks — including bignums
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the chunking rule decides whether a locally-built datum is accepted and what its hash is
- **Applies to**: any locally-constructed `Data` value (datums, redeemer data). Never the receive
  path, which preserves original bytes.
- **Behaviour**: The 64-byte limit CBOR-31 warns is *not* a ledger rule is a real rule one level
  down, in the `plutus` package's hand-written `Serialise Data` instance. Encoding a `Data` leaf:
  - a `B` bytestring of ≤ 64 bytes → a normal definite bytestring
  - a `B` bytestring of > 64 bytes → `CBOR.encodeBytesIndef` followed by **64-byte definite
    chunks** and a break
  - an integer that fits a `Word64` → a normal integer
  - a larger integer → tag 2 / tag 3 followed by the magnitude **as a chunked bytestring**, by
    the same rule
  The decoder enforces the mirror image: no definite bytestring longer than 64 bytes anywhere in
  a `Data`. The stated rationale is that an indefinite bytestring made of tagged 64-byte chunks
  is "just as obfuscated as a list of bytestrings", so the limit cannot be evaded.
- **Naive-implementation trap**: Emitting a 100-byte datum leaf as one definite bytestring. It
  round-trips through your own code and is rejected by every Haskell node. This only bites when
  you *construct* a `Data` — a received datum keeps its original bytes (CBOR-21, CBOR-29) and is
  never re-encoded.
- **Evidence**: **supporting source outside the pinned ground-truth set** —
  `/Users/angerman/Projects/iohk/plutus/plutus-core/plutus-core/src/PlutusCore/Data.hs`, notes
  `[The 64-byte limit]` at `:87-96` and `[Evading the 64-byte limit]` at `:98-142`, encoders at
  `:145-166` (`encodeData`), `:168-177` (`encodeInteger`), `:193-198` (`encodeBs`), `:201-205`
  (`to64ByteChunks`)
  ```haskell
  encodeBs b | BS.length b <= 64 = CBOR.encodeBytes b
  encodeBs b = CBOR.encodeBytesIndef <> foldMap encode (to64ByteChunks b) <> CBOR.encodeBreak
  ```
  It reaches the ledger only through `PV1.Data`'s instances
  (`.../libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/EncCBOR.hs:453-456`,
  `toCBOR = Serialise.encode`). Pin the exact `plutus` revision before relying on line numbers.
- **Consequence if wrong**: a locally-built datum or redeemer is rejected by the network, and its
  datum hash (CBOR-29) differs from the one every other node computes.
- **Test vector**: a `B` leaf of 100 bytes must encode as
  `5f 58 40 <64 bytes> 58 24 <36 bytes> ff`, never as `58 64 <100 bytes>`. An integer of `2^600`
  must encode as `c2 5f 58 40 <chunk> … ff`.
- **Existing golden data**: NONE in the ledger tree; the `plutus` package's own round-trip suite.

---

### CBOR-94: `IndividualPoolStake` becomes a 4-element array at PV >= 12 — ledger-state format, listed here only for cross-catalogue tracking
- **Severity**: INTEROP
- **Placement**: out of scope for tx/block wire; belongs in the state-serialisation catalogue
- **Verified**: NEW 2026-09-03, added from review gap analysis; deviation re-graded to CLIENT-CONTRACT 2026-09-07 by the consistency sweep
- **Deviation**: CLIENT-CONTRACT — `IndividualPoolStake` is not a transaction or block field and is never hashed on chain, so the arity cannot move an accept/reject verdict; it fixes the `PoolDistr` reply a client decodes over local-state-query (and the bytes a harness compares in a serialised ledger state), which is why Bean is not free to pick one arity. The README names this codec as the shape of this label.
- **Applies to**: `PoolDistr` in the ledger state and in node-to-client query results. **Not** a
  transaction or block field.
- **Behaviour**: The record grows a fourth field, the pool's registered BLS key, exactly at the
  era boundary that introduces it. The encoder emits `encodeListLen 4` and the key from PV 12,
  `encodeListLen 3` and nothing extra before; the decoder computes the expected arity from the
  decoder version and matches it with `decodeRecordNamed "IndividualPoolStake"`. Note that
  `individualPoolStake` is one of the very few bare `Rational` fields in the tree, so it uses the
  *versioned* rational codec (CBOR-41 branch (b)), not the always-tagged `BoundedRatio` one.
- **Naive-implementation trap**: Reusing one arity across eras when implementing the
  `queryPoolDistr`-family queries. Recorded here because the reader who implements CBOR-41 will
  meet the bare-`Rational` codec exactly once, and this is where.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/PoolDistr.hs:87-107`
  ```haskell
  -- BlsKey is only supported from version 12 (Dijkstra), so the record grows a
  -- fourth field exactly at the era boundary that introduces it.
  instance EncCBOR IndividualPoolStake where
    encCBOR (IndividualPoolStake stake stakeCoin vrf blsKey) =
      mconcat
        [ ifEncodingVersionAtLeast (natVersion @12) (encodeListLen 4) (encodeListLen 3)
        , encCBOR stake
        , encCBOR stakeCoin
        , encCBOR vrf
        , ifEncodingVersionAtLeast (natVersion @12) (encCBOR blsKey) mempty
        ]
  ```
  the bare `Rational` field is declared at `.../State/PoolDistr.hs:69`.
- **Consequence if wrong**: node-to-client query results mis-parsed; no chain effect.
- **Test vector**: `IndividualPoolStake` at PV 11 → `83 <rational> <coin> <vrfhash>`;
  at PV 12 → `84 <rational> <coin> <vrfhash> <blskey-or-null>`.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-api/golden/conway/cbor/`
  and `.../golden/dijkstra/cbor/` (see appendix D).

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
| **2** | maps/sets gain the 23-element variable framing (`Seq`/`StrictSeq` always had it; lists stop being unconditionally indefinite); set tag 258 dropped; map canonicity check dropped; `Maybe` gains indefinite framing; `UTCTime` **loses** indefinite framing (`enforceSize` from PV 2 — the reverse of the module haddock, CBOR-57); metadata 64-byte checks turn ON (`dv > 2`) |
| **5 / 7 / 9 / 12** | PlutusV1 / V2 / V3 / V4 become decodable (`guardPlutus`) |
| **7** | addresses must be fully consumed (no trailing garbage) — pointers stay lenient until PV 9 |
| **9** | set tag 258 re-introduced (allowed, not required); map/set duplicates rejected; `Url`/`DnsName` 64→128; CostModels lenient; strict `Ptr` (`decodeVariableLengthWord32`); redeemers switch list→map; witness-set fields must be non-empty; duplicate Plutus scripts in the witness set rejected; `MultiAsset` zeros rejected instead of pruned; duplicate deleg certs rejected (Conway). **Not** on this list: rational tag 30, which is present in every era (CBOR-41) |
| **12** | indefinite bytestrings/text accepted in ordinary fields; the `RecD`/`enforceSize` family accepts indefinite arrays (the `Summands` family always did); duplicate vkey/bootstrap witnesses, native scripts and datums rejected; `MultiAsset` outer map must be non-empty; `OutputVRF` length checked; `ChainCode` must be 32 bytes; redeemers list form forbidden; `StakePoolParams` gains an optional BLS key; block body abandons segwit; `is_valid` moves into the transaction |

## Top 10 by risk, for implementation ordering

1. **CBOR-26 / CBOR-25** — language views: double-bagged PlutusV1 key/value, indefinite-length
   V1 cost model, shortlex map ordering. Wrong ⇒ every script tx rejected.
2. **CBOR-13 / CBOR-14 / CBOR-15** — block body hash: bare concatenation of raw digests, the
   always-present empty isValid segment, `eraProtVerLow` framing.
3. **CBOR-24** — script integrity hash: unwrapped concatenation, datums omitted when empty.
4. **CBOR-06 / CBOR-05** — sparse map key order (non-ascending from Alonzo) and Haskell-`Ord`
   map ordering. Wrong ⇒ tx id mismatch.
5. **CBOR-21 / CBOR-22** — hash over received bytes, re-encode only on mutation at `eraProtVerLow`.
6. **CBOR-02 / CBOR-04** — set tag 258 three-regime rule and the duplicate rules, in all four
   set framings and both map framings.
7. **CBOR-80** — the Babbage+ `TxOut` two-shape rule: the encoder emits the legacy 2- or
   3-element **array** whenever there is no inline datum and no reference script, and the
   sparse map otherwise. This touches nearly every output on chain.
8. **CBOR-41 / CBOR-43** — tag 30 on every interval in every era, and the `null` optional
   convention in every pool certificate. Both are inside the TxBody.
9. **CBOR-18** — unsorted/duplicate `invalid_transactions` and `alignedValidFlags` truncation.
10. **CBOR-61 / CBOR-75** — redeemers list→map at PV 9 / forbidden at PV 12; Dijkstra's two
    transaction shapes with `is_valid` in different positions.
