# 18 — Decoder boundaries: the exact acceptance edge of every wire decoder

Scope: the *edges* of every CBOR decoder reachable from the network, taken axis by axis —
empty, boundary counts, extreme integers, duplicates, ordering, non-canonical encodings,
nesting, text and bytes. Where `01-cbor-serialisation.md` already answers an edge this file
cites its id and moves on; everything with a `BND-` id is a boundary that catalogue does not
state, or states without the two byte strings that straddle it.

Source of truth: `/Users/angerman/Projects/iohk/cardano-ledger` at
`a8202cd7f36e7be1029a581c21c75ed85ecabc55` (2026-09-02). Primitive-token behaviour is taken from
the `cborg-0.2.10.0` sources shipped as hyperlinked Haddock in the nix closure at
`/nix/store/gvzkyn181zfnyzi63c8yfrak4x54w6cw-cborg-0.2.10.0-doc/share/doc/cborg-0.2.10.0/html/src/Codec.CBOR.Read.html`
(line numbers below are of the plain-text rendering of that file; the identifiers are
searchable verbatim).

## Notation used in the test vectors

Two byte constants recur; both are spelled out once here and referred to by name afterwards.

```
H28 = 00000000000000000000000000000000000000000000000000000000            (28 zero bytes)
H32 = 0000000000000000000000000000000000000000000000000000000000000000    (32 zero bytes)
```

So `581c` ++ `H28` is a 28-byte CBOR byte string of zeros, and `5820` ++ `H32` a 32-byte one.
"PV n" is the `Version` threaded through the decoder (`Cardano.Ledger.Binary.Version`), which is
`eraProtVerLow @era` at every network entry point (CBOR-79). `MaxVersion = 13`
(`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Version.hs:63`).

---

### BND-01: Non-minimal integer, length and tag heads are accepted by EVERY Shelley+ decoder; the only canonicity enforcement in the tree is Byron's
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the canonical call-site list is now bounded to the wire path, and `cardano-ledger-canonical-state`'s ten ledger-state call sites are named
- **Deviation**: MUST-INHERIT — non-minimal heads are all over mainnet history and must decode
- **Applies to**: every wire type in every era from Shelley (PV 2) onwards; the exceptions are Byron-only
- **Behaviour**: `cborg` ships two decoders for every token — a permissive one and a `*Canonical`
  one that additionally requires the shortest head. The permissive one accepts `18 05`, `19 0005`,
  `1a 00000005` and `1b 0000000000000005` all as the value 5, and likewise `98 02` / `99 0002` /
  `9a 00000002` / `9b 0000000000000002` as "array of 2". The ledger's versioned `Decoder` layer
  re-exports **only the permissive variants** for everything it actually uses: `decodeWord`,
  `decodeWord8/16/32/64`, `decodeInt*`, `decodeInteger`, `decodeListLen`, `decodeListLenOrIndef`,
  `decodeMapLen`, `decodeMapLenOrIndef`, `decodeBytes`, `decodeString`, `decodeTag`. The
  `*Canonical` bindings exist in `Decoder.hs` but a repo-wide grep shows **zero** call sites on any
  wire-reachable path from Shelley onwards. The complete set of canonical call sites reachable from
  the network is:
  - `eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:136` — `decodeListLenCanonical` for `Address'` (the address-hash preimage)
  - `eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:137` — same file, `matchSize "Address'" 3`
  - `eras/byron/ledger/impl/src/Cardano/Chain/Common/AddrSpendingData.hs:75,77` — `decodeListLenCanonical` + `decodeWord8Canonical`
  - `eras/byron/ledger/impl/src/Cardano/Chain/Common/AddrSpendingData.hs:110` — `decodeWord8Canonical` for `AddrType`
  - `eras/byron/ledger/impl/src/Cardano/Chain/Common/AddrAttributes.hs:142` — `decodeWord32Canonical` for the network magic
  - `eras/byron/ledger/impl/src/Cardano/Chain/Common/AddrAttributes.hs:179` — `decodeBytesCanonical` for `HDAddressPayload`
  - `eras/byron/crypto/src/Cardano/Crypto/Signing/VerificationKey.hs:97` — `decodeBytesCanonical` for an XPub

  Outside the wire path, `libs/cardano-ledger-canonical-state/` uses `decodeListLenCanonicalOf` /
  `decodeMapLenCanonicalOf` / `decodeWordCanonicalOf` throughout for the canonical *ledger-state*
  representation — at least ten sites, none of them Byron and none of them tests:
  `conway/Cardano/Ledger/CanonicalState/Conway.hs:142,227,337`,
  `src/Cardano/Ledger/CanonicalState/BasicTypes.hs:216,365`,
  `.../Namespace/EntitiesCommittee/V0.hs:100`, `.../EntitiesDReps/V0.hs:108`,
  `.../EntitiesStakePools/V0.hs:145,184,261`, `.../EntitiesAccounts/V0.hs:108`. That library is
  **not reachable from a block or a transaction**, so it does not weaken the rule for the network
  surface — but "zero canonical call sites in the tree" would be false.

  Everything else on the wire — every transaction body, witness set, certificate, governance
  action, script, value and address in Shelley through Dijkstra — accepts a wider-than-necessary
  head.
- **Naive-implementation trap**: Reaching for a strict/canonical CBOR library (most JVM CBOR
  libraries have a "strict" or "canonical" mode, and several reject non-minimal heads by
  default) and turning it on globally. That rejects blocks the Haskell node accepts. The
  symmetrical trap is turning canonicity *off* globally, which then accepts the Byron
  address forms the Haskell node rejects — see BND-02.
- **Evidence**: `.../Codec.CBOR.Read.txt:9606` (`tryConsumeListLen`'s head), which lists `0x80..0x97`
  as immediate lengths and then, at `:9755-9795`,
  ```haskell
    0x98 -> DecodedToken 2 (word8ToInt  (eatTailWord8  bs))
    0x99 -> DecodedToken 3 (word16ToInt (eatTailWord16 bs))
    0x9a -> DecodedToken 5 (word32ToInt (eatTailWord32 bs))
    0x9b -> case word64ToInt (eatTailWord64 bs) of ...
  ```
  with no minimality test, versus the canonical path at `.../Codec.CBOR.Read.txt:4287-4313`:
  ```haskell
    | isWordCanonical sz w -> ...
    | otherwise            -> return $! SlowFail bs "non-canonical list len"
  ```
  and `isWordCanonical sz w | sz == 2 = w > 0x17 | sz == 3 = w > 0xff | ...`, defined at
  `.../Codec.CBOR.Read.txt:7693` (line 9250 is one of its *use* sites, inside `tryConsumeInteger`).
- **Consequence if wrong**: rejects what the network accepts (chain stalls at the first
  non-minimally-encoded transaction, of which mainnet history contains many).
- **Test vector**: a `TxIn` at any PV.
  - inside: `825820` ++ H32 ++ `00` → `TxIn (TxId 0…) (TxIx 0)`, **ACCEPTED**
  - inside, non-minimal: `825820` ++ H32 ++ `1a00000000` → the **same** `TxIn`, **ACCEPTED**
  - inside, non-minimal outer array: `980258 20` — i.e. `9802` ++ `5820` ++ H32 ++ `00` → the same `TxIn`, **ACCEPTED**
  - outside (the only rejecting shape): a Byron `AddrType` with a non-minimal head — see BND-02.
- **Existing golden data**: NONE for the non-minimal side. `Test/Cardano/Ledger/Binary/Twiddle.hs`
  deliberately does **not** twiddle integers (`Twiddle.hs:110-113`), so the Haskell test suite
  never exercises this axis.

---

### BND-02: A Byron address's `AddrType` and attribute values are canonical-only — the sole canonicity check reachable from a Shelley+ transaction output
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the canonical `AddrType` and attribute readers are an acceptance boundary reachable from any Shelley+ output
- **Applies to**: every era from Shelley onwards, wherever a bootstrap (Byron) address appears in a `TxOut`
- **Behaviour**: `decodeBootstrapAddress` runs `decodeFull' byronProtVer` over the **whole**
  address buffer (`libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:701`), so the Byron
  decoders run inside Shelley-and-later decoding. The Byron wire address is
  `[ #6.24(bytes .cbor [addrRoot, attributes, addrType]), crc32 ]`. Within that body:
  - the outer 2-element array uses `enforceSize … 2` → `decodeListLen`, **permissive**;
  - the body 3-tuple uses `decodeTuple 3` → `decodeListLenOf 3`, **permissive**;
  - `addrType` uses `decodeWord8Canonical`, **canonical**;
  - the attribute values use `decodeWord32Canonical` / `decodeBytesCanonical`, **canonical**.

  So a Byron address whose trailing `AddrType` is written `1800` instead of `00`, **with the CRC
  recomputed over the altered body so the CRC check passes**, is rejected — while the same
  address with a non-minimal *outer* array header is accepted. Note also that
  `decodeFull'` forbids trailing bytes, so the pre-Babbage "crop the garbage" leniency
  (CBOR-38) does **not** extend to Byron addresses: the buffer must be exactly the address.
- **Naive-implementation trap**: Decoding Byron addresses with the same permissive reader used
  for everything else. The address will parse, its CRC will check out, and the node will accept
  a transaction output the Haskell node rejects. Equally: assuming the canonicity rule applies to
  the *whole* Byron address, and so rejecting the (legal) non-minimal outer array header.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/AddrSpendingData.hs:108-113`
  ```haskell
  instance DecCBOR AddrType where
    decCBOR =
      decodeWord8Canonical >>= \case
        0 -> pure ATVerKey
        2 -> pure ATRedeem
        tag -> cborError $ DecoderErrorUnknownTag "AddrType" $ fromIntegral @Word8 @Word tag
  ```
  and `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:699-703`
  ```haskell
  decodeBootstrapAddress buf =
    case decodeFull' byronProtVer $ bufToByteString buf of
      Left e -> fail $ show e
      Right addr -> BootstrapAddress addr <$ modify' (+ bufLength buf)
  ```
  The CRC preimage is the *inner* body only (`eras/byron/ledger/impl/src/Cardano/Chain/Common/CBOR.hs:125-140`),
  which is why the altered variant below has a different CRC. Related: ADR-17 in
  `07-address-crypto-encodings.md` covers the canonicity of the *hash preimage*; this finding is
  about the canonicity of the *wire* address.
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: built from the golden `Address1`
  (`eras/byron/ledger/impl/golden/cbor/common/Address1`), verified byte-for-byte, with the CRCs
  recomputed here.
  - inside: `82d818582183581caa5372095aaa680d19d4ca496983a145709c3be18b0d4c83cb7bdc5ea0001a32dc988e`
    → **ACCEPTED** (this is the golden file verbatim)
  - inside, non-minimal *outer* header: `9802d818582183581caa5372095aaa680d19d4ca496983a145709c3be18b0d4c83cb7bdc5ea0001a32dc988e`
    → **ACCEPTED** (same address; the CRC is unchanged because it covers only the inner body)
  - outside, non-minimal `AddrType` with a valid recomputed CRC:
    `82d818582283581caa5372095aaa680d19d4ca496983a145709c3be18b0d4c83cb7bdc5ea018001a5a2b056b`
    → **REJECTED**, `"non-canonical word8"`
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/common/Address1`
  (and `Address`, `Address0`, `Address2`-`Address4`, `AddrType_VK`, `AddrType_R` in the same directory)

---

### BND-03: A non-minimal encoding of an already-present element makes it a DUPLICATE — silently deduplicated before PV 9, a decode failure from PV 9
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — tag 258 is forbidden at PV 2–8, so the set vectors are split into a tagged form for PV 9–13 and an untagged form for PV 2–8
- **Deviation**: MUST-INHERIT — duplicate detection is on decoded values, so two byte-distinct entries can be one duplicate
- **Applies to**: every `Set`, `Map`, `VMap` and set-like field, all eras
- **Behaviour**: duplicate detection is **not** a byte comparison. `decodeSetLikeEnforceNoDuplicates`
  decodes every element into its Haskell value, builds the `Set`, and compares `Set.size` to the
  number of elements consumed. Two *different* encodings of the *same* value therefore collide.
  For byte-string-shaped elements (key hashes, script hashes, addresses) the two encodings are
  `581c <28 bytes>` and `59 001c <28 bytes>`; for integer-shaped elements they are `05` and `1805`.
  Before PV 9 the same input is accepted and silently collapsed (`Set.fromList`); from PV 9 it is a
  hard failure with a message that reports counts, not keys.
  Note the framing that goes with each regime: the PV 2–8 branch is
  `Set.fromList <$> decodeCollection decodeListLenOrIndef`, which has **no** `allowTag`, so the
  set tag 258 is a decode failure there and the pre-PV-9 half of this boundary must be written
  **untagged** (CBOR-02). The tag becomes permitted-but-not-required only from PV 9.
  The map form is identical (`decodeMapLikeEnforceNoDuplicatesInternal`, `Map.size` vs count).
  CBOR-04 states the PV-9 flip; what it does not state is that the equality used is on *values*,
  so a re-encoding trick creates a duplicate out of two byte-distinct entries.
- **Naive-implementation trap**: Deduplicating (or duplicate-checking) on the raw encoded bytes of
  each element — the obvious implementation when you are streaming and want to avoid materialising
  values. It sees two distinct elements and accepts, where Haskell sees one and rejects.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1043-1053`
  ```haskell
  decodeListLikeEnforceNoDuplicates decodeLenOrIndef insert getFinalWithCount decodeElement = do
    (count, result) <- decodeListLikeWithCount decodeLenOrIndef insert (const decodeElement)
    let (len, finalResult) = getFinalWithCount result
    when (len /= count) $
      fail $
        "Final number of elements: " <> show len
          <> " does not match the total count that was decoded: " <> show count
  ```
  and the PV gate at `:942-951`
  ```haskell
  decodeSet valueDecoder =
    ifDecoderVersionAtLeast (natVersion @2)
      ( ifDecoderVersionAtLeast (natVersion @9)
          (decodeSetEnforceNoDuplicates valueDecoder)
          (Set.fromList <$> decodeCollection decodeListLenOrIndef valueDecoder) )
      (decodeSetSkel Set.fromDistinctDescList valueDecoder)
  ```
  whose haddock at `:932-941` says in words that at `[>= 2, < 9]` "set tag 258 is **not permitted**".
- **Consequence if wrong**: accepts what the network rejects (from PV 9), and produces a
  *different set* from the same bytes before PV 9.
- **Test vector**: the Alonzo+ `required_signers` field (tx-body key 14), a `Set (KeyHash Witness)`.
  The tag has to be dropped for the PV 2–8 half, so each shape is given twice.
  - inside: `d9010281581c` ++ H28 → a 1-element set, **ACCEPTED at PV 9–13**; the untagged
    `81581c` ++ H28 is the form accepted at **every** PV
  - outside: `d9010282581c` ++ H28 ++ `59001c` ++ H28 → **REJECTED from PV 9** with
    `"Final number of elements: 1 does not match the total count that was decoded: 2"`.
    The untagged `82581c` ++ H28 ++ `59001c` ++ H28 is **ACCEPTED at PV 5–8** as the same
    1-element set — that is the pre-PV-9 half of this boundary. The *tagged* form is also
    rejected at PV 5–8, but for the unrelated reason that tag 258 is not permitted there
    (CBOR-02), so it cannot be used to test deduplication.
  - control (genuinely two elements, must stay accepted at every PV):
    `82581c` ++ H28 ++ `581c000000000000000000000000000000000000000000000000000000ff` at PV 5–8,
    and `d9010282581c` ++ H28 ++ `581c000000000000000000000000000000000000000000000000000000ff`
    at PV 9–13
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/test/Test/Cardano/Ledger/Binary/Failure.hs:63-70`
  (`prop_shouldFailSetWithDupKeys`) covers value-level duplicates from v9 but never varies the encoding width.

---

### BND-04: Sparse-map field keys are read with `decodeWord`, so `1800` IS field 0 — and duplicates field 0
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the Shelley input set is untagged, and the PV-12 duplicate-key wording moved to a Dijkstra body
- **Deviation**: MUST-INHERIT — `1800` is field 0 and a duplicate of it, so the key reader decides whether the body parses
- **Applies to**: `TxBody`, `TxWits`, Babbage+ `TxOut`, `PParamsUpdate`, Alonzo aux data — every era
- **Behaviour**: both sparse-map engines read the field key with the permissive `decodeWord` and
  then compare *the decoded `Word`* against a `Set Word` of keys already seen. A field key written
  in a wider head is therefore (a) a valid key and (b) a duplicate of the same key written
  minimally. The failure is the duplicate-key failure, not an unknown-key failure. Key values are
  `Word` (64-bit): `1b ffffffffffffffff` is a syntactically valid key that fails as *unknown*, while
  a bignum-encoded key fails at the token level instead.
  Which of the two engines a type uses is **not** a protocol-version switch on the type. Shelley's
  body uses `SparseKeyed`/`decodeSparse` unconditionally at every version
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxBody.hs:134-142`); the PV-12 engine
  `decodeSparseKeyed` is reached only by `PParamsUpdate`, `AlonzoTxWits`, Alonzo `AuxData`,
  Babbage `TxOut` and the Dijkstra transaction body. The two engines word the duplicate failure
  differently, so the error text follows the *type*, not the version.
- **Naive-implementation trap**: Using the raw key byte as the switch discriminator — the natural
  implementation when the CDDL says `? 0 : set<transaction_input>` and the keys are all small.
  Such a decoder treats `00` and `1800` as different fields, accepts the input, and takes the
  second value instead of failing.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:564-571`
  ```haskell
  applyField f seen name = do
    tag <- decodeWord
    if Set.member tag seen
      then duplicateKey name tag
      else case f tag of
        Field update d -> d >>= \v -> pure (update v, insert tag seen)
  ```
  and the PV-12 engine at `.../Decoding/Decoder.hs:1268-1276`
  ```haskell
  step seen acc = do
    key <- decodeWord
    if Set.member key seen
      then failMsg $ "Duplicate field key " <> show key
  ```
  whose `failMsg` is prefixed by the Haskell type name (`Decoder.hs:1249`; `TypeName`'s `Show` is
  `show (typeRep t)`,
  `/nix/store/yzqj6sgyalax2cph19cz05nzmw5jv7s1-source-repository-package/cardano-base/src/Cardano/Base/Typeable.hs:20-23`).
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: a Shelley transaction body. Write `IN` for `81825820` ++ H32 ++ `00`
  (a one-element input set — **untagged**: the `d90102` set-tag prefix is only legal from PV 9,
  CBOR-02 and BND-03). `OUT` is not needed; use the minimal legal body and vary only the key:
  - inside: `a4` `00` IN `01` `80` `02` `00` `03` `00` → four distinct keys, **ACCEPTED**
  - outside: `a5` `00` IN `1800` IN `01` `80` `02` `00` `03` `00` → **REJECTED**,
    `"Duplicate key:"` / `"0 while decoding type TxBody"` — at **every** version, because a
    Shelley body never reaches the PV-12 engine (the name `"TxBody"` comes from
    `SparseKeyed "TxBody"` at `Shelley/TxBody.hs:139`; the message is assembled at
    `Coders.hs:634-639`)
  - the PV-12 engine's wording needs a type that actually uses it — write the same
    duplicate-key shape as a **Dijkstra** transaction body, where it reads
    `"<DijkstraTxBodyRaw 'TopTx DijkstraEra>: Duplicate field key 0"`
  - contrast, genuinely unknown key: `a5` `00` IN `01` `80` `02` `00` `03` `00` `1863` `00`
    → **REJECTED** as *unknown* key 99, a different error
- **Existing golden data**: NONE.

---

### BND-05: Set and map ORDER is never checked from PV 2 on; the only order-enforcing decoders are Byron's
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — only the *order* becomes free at PV 2; the tag stays forbidden until PV 9
- **Deviation**: MUST-INHERIT — enforcing ascending order rejects real traffic at every version from PV 2 on
- **Applies to**: every `Set`/`Map` field, PV 2 and later
- **Behaviour**: `decodeSet` and `decodeMapByKey` branch three ways. Below PV 2 they use
  `decodeSetSkel` / `decodeMapSkel`, which require a **definite** length, **strictly increasing**
  keys and (for sets) a **mandatory** tag 258, failing otherwise with
  `DecoderErrorCanonicityViolation`. From PV 2 the *order* becomes free. The *tag* does **not**:
  at PV 2–8 tag 258 is itself a decode failure (CBOR-02, BND-03), and only from PV 9 is it
  permitted-but-not-required (`allowTag setTag` inside `decodeSetLikeEnforceNoDuplicates`,
  `Decoder.hs:1073-1074`). So the tag is mandatory below PV 2, forbidden at PV 2–8 and optional
  from PV 9, while order stops being checked once and for all at PV 2. A descending
  or shuffled set/map decodes at every protocol version a transaction can be sent at, and the
  decoded value is identical to the sorted form. The bytes are not: re-encoding emits Haskell
  `Ord` order (CBOR-05), which for memoised types is irrelevant to hashing (CBOR-21) and for
  non-memoised ones changes the re-serialisation.
- **Naive-implementation trap**: Enforcing ascending key order because "the CDDL is canonical" or
  because a strict CBOR library does it. This rejects real traffic.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:919-928`
  ```haskell
      decodeEntries !remainingEntries previousValue !acc = do
        newValue <- decodeValue
        if newValue > previousValue
          then decodeEntries (remainingEntries - 1) newValue (newValue : acc)
          else cborError $ DecoderErrorCanonicityViolation "Set"
  ```
  reached only through `decodeSet`'s `< 2` branch at `:942-951`.
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**: `Set Word64` (stand-in for any set field). Because the tag's legality changes
  at PV 9, the order pair is given untagged for PV 2–8 and tagged for PV 9–13.
  - inside, ascending: `820102` — i.e. `82` ++ `01` ++ `02` → `{1,2}`, **ACCEPTED at PV 2–8**;
    the tagged `d9010282` ++ `01` ++ `02` is the **ACCEPTED at PV 9–13** form. Either way the
    element order survives re-encoding unchanged, because ascending *is* Haskell `Ord` order.
  - inside, descending: `820201` at PV 2–8 and `d9010282` ++ `02` ++ `01` at PV 9–13 → the
    **same** `{1,2}`, **ACCEPTED**, but re-encoding emits `01` before `02`, i.e. **not
    byte-identical** to the input
  - outside: the tagged descending bytes `d9010282` ++ `02` ++ `01` at PV 0/1 → **REJECTED**,
    `DecoderErrorCanonicityViolation "Set"` — the only versions at which order is checked, and
    the only versions at which the tag is *required*
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/test/Test/Cardano/Ledger/Binary/Success.hs:21-42`
  generates sets in sorted order only, so the descending case is untested on the Haskell side.

---

### BND-06: The set tag may be written in any of three head widths; any other tag value is fatal
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — all three head widths of tag 258 must be accepted and every other tag value must fail
- **Applies to**: every set-shaped field, PV 9 and later
- **Behaviour**: `allowTag setTag` reads the tag through `decodeTagMaybe`, which peeks the token
  type and dispatches `TypeTag -> decodeTag` / `TypeTag64 -> decodeTag64`. `cborg` classifies major
  type 6 with additional info 25 (`d9`) and 26 (`da`) as `TypeTag`, and 27 (`db`) as `TypeTag64`,
  and neither `decodeTag` nor `decodeTag64` checks minimality. Tag 258 is therefore accepted as
  `d90102`, `da00000102` **and** `db0000000000000102`. Additional info 2 and 3 (`c2`, `c3`) are
  **not** tags at all — `cborg` reports them as `TypeInteger` (bignums), so `allowTag` silently
  does nothing for them and the following `decodeListLenOrIndef` fails. CBOR-42 covers the
  wrong-tag case; the head-width axis is not stated there.
- **Naive-implementation trap**: Matching the literal two-byte prefix `d9 01 02`.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:186-192`
  ```haskell
  decodeTagMaybe =
    peekTokenType >>= \case
      TypeTag -> Just . fromIntegral <$> decodeTag
      TypeTag64 -> Just <$> decodeTag64
      _ -> pure Nothing
  ```
  and the cborg token-type table at `.../Codec.CBOR.Read.txt:7420-7460`:
  `[(encodeHeader 6 n, TypeTag) | n <- 0:1:[4..26]] ++ [(encodeHeader 6 2, TypeInteger), (encodeHeader 6 3, TypeInteger), (encodeHeader 6 27, TypeTag64), (encodeHeader 6 31, TypeInvalid)]`.
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**: a one-element `Set (KeyHash Witness)`.
  - inside: `d9010281581c` ++ H28 → **ACCEPTED**
  - inside, widest head: `db000000000000010281581c` ++ H28 → **ACCEPTED**, same set
  - outside: `d9010381581c` ++ H28 (tag 259) → **REJECTED**,
    `"Expecteg tag 258 but got tag 259"` (the typo is in the real error string)
- **Existing golden data**: NONE.

---

### BND-07: An array or map length of 2^63 or more is a token failure, not an allocation
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MECHANISM-FREE — an over-large length always ends in a decode failure, so Bean may bound allocation; only a length that wraps into an empty collection is forbidden
- **Applies to**: every collection decoder, every era
- **Behaviour**: `cborg` decodes a `9b`/`bb` length into a `Word64` and then converts with
  `word64ToInt :: Word64 -> Maybe Int`; `Nothing` yields `DecodeFailure`. On a 64-bit build that
  means lengths `0 .. 2^63-1` are handed to the ledger as a positive `Int`, and `2^63 .. 2^64-1`
  fail immediately at the header. There is **no** pre-allocation guard in the general path: the
  ledger's `decodeListLikeWithCount` simply loops `count >= len`, so a header claiming `2^63-1`
  elements is accepted and the decode then fails on end-of-input after consuming whatever is
  there. (`decodeVector` is the only decoder that chunks allocation — CBOR-50 — and it has no
  wire-type users.)
- **Naive-implementation trap**: Reading the length into a Java `int` or `long` and letting
  `9b ffffffffffffffff` wrap to `-1`, which then reads as "empty collection" and *succeeds*. That
  is the one outcome the Haskell node never produces.
- **Evidence**: `.../Codec.CBOR.Read.txt:9700-9720` (`tryConsumeListLen`, `0x9b` branch)
  ```haskell
    0x9b -> case word64ToInt (eatTailWord64 bs) of
              Just n  -> DecodedToken 9 n
              Nothing -> DecodeFailure
  ```
  and `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:985-1000`
  ```haskell
  decodeListLikeWithCount decodeLenOrIndef insert decodeElement = do
    decodeLenOrIndef >>= \case
      Just len -> loop (\x -> pure (x >= len)) 0 mempty
  ```
- **Consequence if wrong**: accepts what the network rejects (a wrapped negative length turns a
  malformed block into an "empty collection" that then validates).
- **Test vector**: any list-shaped field.
  - inside: `9b7fffffffffffffff` followed by no elements → header **ACCEPTED**, decode then fails
    with `"end of input"`
  - outside: `9b8000000000000000` → **REJECTED** at the header itself, `"expected list len"`
  - the wrapping trap: `9bffffffffffffffff` → **REJECTED**; a `long`-based reader sees `-1`
- **Existing golden data**: NONE.

---

### BND-08: `Coin` is exactly `decodeWord64` at every version — no negatives, no bignums, no 2^64
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — `Coin` accepts exactly major type 0 up to 2^64-1 and nothing else
- **Applies to**: `fee`, `total_collateral`, `current_treasury_value`, deposits, pool `cost` and
  `pledge`, withdrawal amounts, `TxOut` ada — all eras
- **Behaviour**: `Coin` is a `newtype … Integer` in Haskell but its decoder is unversioned and
  goes straight through `Plain.decodeWord64`. The accepted set is exactly major type 0 with a
  value `<= 2^64-1`, in any head width. A negative (major type 1) is rejected by the token
  decoder; a bignum (tag 2) is rejected because `decodeWord64` does not handle tags at all.
  The **encoder** is `deriving newtype` off `Integer` and will happily emit a bignum for an
  out-of-range `Coin`, so encoder and decoder are asymmetric — mirror the decoder.
- **Naive-implementation trap**: Modelling `Coin` as a Java `long` (cannot hold `2^64-1`) or as a
  `BigInteger` fed by a generic integer reader (accepts bignums and negatives).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:108-113`
  ```haskell
  instance FromCBOR Coin where
    fromCBOR = Coin . toInteger <$> Plain.decodeWord64

  instance DecCBOR Coin where
    decCBOR = fromPlainDecoder fromCBOR
  ```
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: the `fee` field of a transaction body (key 2).
  - inside: `1bffffffffffffffff` → `Coin 18446744073709551615`, **ACCEPTED**
  - outside (2^64 as a bignum): `c249010000000000000000` → **REJECTED**
  - outside (negative): `20` (= -1) → **REJECTED**
  - inside, non-minimal zero: `1b0000000000000000` → `Coin 0`, **ACCEPTED**
- **Existing golden data**: `eras/*/impl/golden/tx.cbor` (ordinary values only).

---

### BND-09: `DeltaCoin` in an MIR certificate is an UNBOUNDED `Integer` and accepts bignum tags 2 and 3
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — a historical MIR certificate with a bignum or negative delta must decode
- **Applies to**: `StakeAddressesMIR` inside `MIRCert`, Shelley through Babbage (MIR certificates were removed in Conway)
- **Behaviour**: `MIRTarget`'s stake-address branch is `Map (Credential Staking) DeltaCoin`, and
  `DeltaCoin` derives its `DecCBOR` **newtype-wise from `Integer`**, i.e. `decodeInteger`. That
  decoder accepts major types 0 and 1 in every width **and** tags 2 and 3 (arbitrary-precision
  bignums, of arbitrary byte length). There is no bound anywhere on the decode path. The very
  same bytes in a `Coin` position are rejected (BND-08). This is the only place in the whole
  wire surface where an unbounded integer reaches the ledger through a numeric field.
  `MIRTarget` itself dispatches on the token type: any map shape becomes `StakeAddressesMIR`,
  anything else is decoded as a `Coin` (`SendToOppositePotMIR`).
- **Naive-implementation trap**: Using one integer reader for "amounts" — either a `long` (which
  cannot represent the accepted values and will either throw or silently truncate) or a bounded
  unsigned reader (which rejects the negative deltas that are the entire point of the field).
  Historical Shelley/Allegra/Mary blocks must be re-validated by a syncing node, so this is not
  a hypothetical.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:115-119`
  ```haskell
  newtype DeltaCoin = DeltaCoin Integer
    deriving (Eq, Ord, Generic, Enum, NoThunks)
    deriving (Show) via Quiet DeltaCoin
    deriving (Semigroup, Monoid, Group, Abelian) via Sum Integer
    deriving newtype (PartialOrd, NFData, ToCBOR, DecCBOR, EncCBOR, ToJSON, FromJSON)
  ```
  the field at `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:341`
  ```haskell
    = StakeAddressesMIR !(Map (Credential Staking) DeltaCoin)
  ```
  and the bignum branch in `tryConsumeInteger`, `.../Codec.CBOR.Read.txt:9285-9292`:
  `0xc2 -> readBigUInt bs` / `0xc3 -> readBigNInt bs`.
- **Consequence if wrong**: rejects what the network accepts (a historical MIR certificate with a
  large or negative delta fails to sync).
- **Test vector**: an `MIRCert` moving reserves to one stake address. `CRED` = `8200581c` ++ H28.
  - inside: `8200a1` ++ CRED ++ `1bffffffffffffffff` → `DeltaCoin 18446744073709551615`, **ACCEPTED**
  - inside, beyond `Word64`: `8200a1` ++ CRED ++ `c249010000000000000000` → `DeltaCoin 18446744073709551616`, **ACCEPTED**
  - inside, negative: `8200a1` ++ CRED ++ `3903e7` (= -1000) → **ACCEPTED**
  - outside: the same bignum in a `Coin` position — `8201c249010000000000000000`
    (`SendToOppositePotMIR`, which is a `Coin`) → **REJECTED**
- **Existing golden data**: NONE with a bignum. `eras/shelley/impl/golden/tx.cbor` has ordinary MIR values.

---

### BND-10: `UnitInterval`/`NonNegativeInterval`/`PositiveInterval` change integer type at PV 12 — negatives and bignums go from ACCEPTED to REJECTED
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the accepted integer set for interval components flips at PV 12
- **Applies to**: every `BoundedRatio` field — pool `margin`, `treasuryCut`, `monetaryExpansion`,
  `decentralisation`, `poolPledgeInfluence`, `executionPrices`, every Conway voting threshold — all eras
- **Behaviour**: two different decoders, split at PV 12.
  - **PV 2–11**: `fromPlainDecoder fromCBOR` → `Plain.decodeRationalWithTag`, which is
    `assertTag 30` then a pair of **`decodeInteger`**. `decodeInteger` accepts major type 1
    (negative) and tags 2/3 (bignums). Only `d == 0` fails at that stage; everything else is
    handed to `boundRational`, i.e. `n % d`, which normalises the sign and reduces the fraction,
    and *then* range-checks. A pair like `[-2, -3]` therefore reduces to `2 % 3` and is
    **accepted** as a `UnitInterval`.
  - **PV 12+**: `decodeIntegralRational @Word64` → `assertTag 30` then `decodeList (decCBOR @Word64)`.
    Each component must now be a plain unsigned integer that fits in 64 bits. A negative or a
    bignum fails **at the token level**, before any arithmetic.
  CBOR-41 documents the mandatory tag 30 and the two codecs; it does not state that the accepted
  *integer* set changes.
- **Naive-implementation trap**: Reading numerator and denominator as unsigned 64-bit at every
  version (rejects historical pool margins written with a negative pair, if any exist) — or as
  `BigInteger` at every version (accepts, at PV 12, bytes the Dijkstra node rejects).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:417-428`
  ```haskell
    decCBOR =
      ifDecoderVersionAtLeast
        (natVersion @12)
        ( do
            r <- decodeIntegralRational @a
            case boundRational r of
              Nothing -> cborError $ DecoderErrorCustom "BoundedRatio" (Text.pack $ show r)
              Just u -> pure u
        )
        (fromPlainDecoder fromCBOR)
  ```
  with `decodeIntegralRational` at `.../Binary/Decoding/DecCBOR.hs:263-273` and
  `Plain.decodeRationalWithTag` at `.../Binary/Plain.hs:155-166`.
- **Consequence if wrong**: both directions, depending on which decoder you copy.
- **Test vector**: a pool `margin` (`UnitInterval`).
  - inside, at every version: `d81e820203` (tag 30, `[2, 3]`) → `2 % 3`, **ACCEPTED** at PV 2–13
  - inside at PV 11 / outside at PV 12: `d81e822122` (tag 30, `[-2, -3]`) → **ACCEPTED** at
    PV 2–11 as `2 % 3`; **REJECTED** at PV 12 (`decodeWord64` on a negative token)
  - inside at PV 11 / outside at PV 12, bignum form: `d81e8202c249010000000000000000`
    (tag 30, `[2, 2^64]`) → **ACCEPTED** at PV 2–11 (see BND-11); **REJECTED** at PV 12
- **Existing golden data**: `eras/*/impl/golden/tx.cbor` carries an ordinary pool margin only.

---

### BND-11: The `BoundedRatio` range check runs AFTER the fraction is reduced, so an out-of-`Word64` denominator can still be accepted
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — `fromRationalBoundedRatio` is cited at `BaseTypes.hs:349-361`
- **Deviation**: MUST-INHERIT — reducing before the range check accepts `[2, 2^64]` and rejects `[1, 2^64]`
- **Applies to**: every `BoundedRatio` field, PV 2–11 (at PV 12+ the tokens are `Word64` and the
  question cannot arise)
- **Behaviour**: `fromRationalBoundedRatio` takes `numerator r` and `denominator r` of an
  **already-reduced** `Rational` (`%` reduces to lowest terms and normalises the sign) and rejects
  only if either falls outside `[minBound, maxBound] :: Word64`; the interval bound is then applied
  to the reduced value. So the wire pair `[2, 2^64]` is accepted — it reduces to `1 % 2^63`, which
  fits — while `[1, 2^64]` is rejected, because it is already in lowest terms. Two byte strings
  denoting numerically-adjacent values land on opposite sides of the boundary, and the deciding
  factor is a common factor of 2.
- **Naive-implementation trap**: Range-checking the two *encoded* components before reducing (the
  obvious order, and what the field name suggests). That rejects `[2, 2^64]`, which the Haskell
  node accepts, and is a silent divergence because both inputs "look" out of range.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:349-361`
  (`:366-379` is the neighbouring `fromRatioBoundedRatio`, which BND-42 cites)
  ```haskell
  fromRationalBoundedRatio r
    | n < minVal || d < minVal || n > maxVal || d > maxVal = Nothing -- protect against overflow
    | otherwise = fromRatioBoundedRatio $ fromInteger n % fromInteger d
    where
      minVal = toInteger (minBound :: a)
      maxVal = toInteger (maxBound :: a)
      n = numerator r
      d = denominator r
  ```
  where `r` is the result of `n % d` inside `decodeRationalWithTag` (`.../Binary/Plain.hs:159-163`).
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**: a `UnitInterval` at PV 9.
  - inside: `d81e8202c249010000000000000000` (`[2, 18446744073709551616]`) → reduces to
    `1 % 9223372036854775808`, **ACCEPTED**
  - outside: `d81e8201c249010000000000000000` (`[1, 18446744073709551616]`) → already reduced,
    denominator exceeds `Word64`, **REJECTED** with `DecoderErrorCustom "BoundedRatio"`
  - the plain `Word64` edge: `d81e82011bffffffffffffffff` (`[1, 2^64-1]`) → **ACCEPTED**
- **Existing golden data**: NONE.

---

### BND-12: Every fixed-arity record decoded with `decodeRecordNamed` accepts INDEFINITE framing at every protocol version — including the block, the transaction, `TxIn`, `TxOut` and `WitVKey`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — `DecoderErrorSizeMismatch` for a record carries wire length first, so `"Record TxIn" 3 2`
- **Deviation**: MUST-INHERIT — indefinite framing on these records is accepted at every version, up to whole blocks
- **Applies to**: all eras, PV 2 onwards
- **Behaviour**: CBOR-44 splits the fixed-arity types into "`Summands`, always accepted indefinite"
  and "`RecD`/`enforceSize`, indefinite only from PV 12". There is a third group it does not name:
  types decoded with `decodeRecordNamed name arity <body>` where `<body>` actually reads the
  fields. `decodeListLikeT` reads the length-or-indefinite marker, runs the body, and *then*
  either checks the arity or consumes a break token — so indefinite framing works at **every**
  version. (The `RecD` group differs only because `decodeCount (RecD cn) n` passes `pure` as the
  body, so the break check runs before any field is read and fails with "Excess terms in array".)
  The wire types in this third group, from a grep of `decodeRecordNamed "` over `eras/` and `libs/`
  excluding tests and Byron:
  `TxIn` (`libs/cardano-ledger-core/src/Cardano/Ledger/TxIn.hs:126`),
  `ShelleyTxOut` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxOut.hs:160`),
  `WitVKey` (`libs/cardano-ledger-core/src/Cardano/Ledger/Keys/WitVKey.hs:108`),
  `BootstrapWitness` (`libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs:111`),
  `StakePoolParams` (`libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:692`),
  `PoolMetadata` (`.../State/StakePool.hs:633`),
  `BlsKey` (`.../State/StakePool.hs:516`),
  `MIRCert` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:378`),
  `Redeemer` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:595`),
  `AlonzoTx` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:541`),
  `DijkstraTx` / `DijkstraSubTx` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:146,169,180`),
  `Block` in every era (`eras/shelley/.../Block.hs:42`, `allegra/.../BlockBody.hs:58`,
  `mary/.../BlockBody.hs:58`, `alonzo/.../Block.hs:42`, `babbage/.../BlockBody.hs:52`,
  `conway/.../BlockBody.hs:52`, `dijkstra/.../Block.hs:39`),
  `BHBody` / `BHeaderRaw` (`libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:194,240`),
  `HeaderBody` / `HeaderRaw` (`libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:206,225`),
  `PoolVotingThresholds` / `DRepVotingThresholds` (`eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:369,522`),
  `CBORGroup` and therefore `ProtVer` (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Group.hs:35`),
  `Plutus` (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:208`),
  `StakePoolRelay` via `decodeRecordSum` (`.../State/StakePool.hs:435`).
- **Naive-implementation trap**: Switching on the exact header byte — `0x84` for a Shelley block,
  `0x82` for a `TxIn` or `WitVKey` — which is what a hand-written reader does and what most CDDL
  code generators emit. Every one of those rejects a legal indefinite encoding. The sharper form
  of the trap is testing the rule on `ExUnits` or `Anchor`, which are `RecD` types and *do* reject
  indefinite framing before PV 12, and concluding the rule is uniform.
  A second trap sits in the *error*: the two record helpers pass `matchSize`'s pair in **opposite
  orders**. `decodeRecordNamedT` passes the **wire** length first and the computed arity second
  (`Decoder.hs:653-657`), so for a `decodeRecordNamed` type the number in the "Expected" slot is
  the one that came off the wire; `decodeRecordSum` passes them the other way round
  (`matchSize ("Sum " <> name) size n`, `Decoder.hs:660-664`), which is why BND-26's
  `"Sum DRep" 1 2` and BND-27's `"Record StakePoolParams" 10 9` read as they do.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:690-699`
  ```haskell
  decodeListLikeT name decoder actOnLength = do
    lenOrIndef <- lift decodeListLenOrIndef
    result <- decoder
    case lenOrIndef of
      Just n -> actOnLength result n
      Nothing -> lift $ do
        isBreak <- decodeBreakOr
        unless isBreak $ cborError $ DecoderErrorCustom name "Excess terms in array"
    pure result
  ```
  contrasted with `.../Decoding/Coders.hs:482`
  ```haskell
  decodeCount (RecD cn) n = decodeRecordNamed "RecD" (const n) (pure (n, cn))
  ```
- **Consequence if wrong**: rejects what the network accepts — at the level of an entire block.
- **Test vector**: a `TxIn` at PV 2 (Shelley).
  - inside: `825820` ++ H32 ++ `00` → **ACCEPTED**
  - inside, indefinite: `9f5820` ++ H32 ++ `00ff` → the **same** `TxIn`, **ACCEPTED** at PV 2
  - outside, wrong arity: `835820` ++ H32 ++ `0000` → **REJECTED**,
    `DecoderErrorSizeMismatch "Record TxIn" 3 2` — wire length first, computed arity second
  - contrast, an `RecD` type at PV 11: `9f0102ff` as `ExUnits` → **REJECTED**,
    `DecoderErrorCustom "RecD" "Excess terms in array"` (CBOR-44)
- **Existing golden data**: `eras/*/impl/golden/tx.cbor` (definite framing only).

---

### BND-13: `TxIx` and `CertIx` are `Word16`; 65535 decodes and 65536 fails at the token
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — 65535 decodes and 65536 fails at the token, and masking would redirect the input to another UTxO entry
- **Applies to**: `TxIn` output index and `Ptr` certificate index, all eras
- **Behaviour**: both are `newtype … Word16` with a derived-newtype `DecCBOR`, so the decoder is
  `decodeWord16`: any head width, value range `0 .. 65535`. `cborg` bounds-checks the decoded
  value, not the encoding, so `1a0000ffff` is a valid `TxIx 65535` and `190000` a valid `TxIx 0`.
  At 65536 the failure is `"expected word16"` — the value is never truncated or wrapped. There is
  no `mkTxIx`-style smart constructor on the decode path; `txIxFromIntegral` and
  `mkTxIxPartial` are used only by Haskell-side constructors.
- **Naive-implementation trap**: Reading the index as a 32- or 64-bit integer (the CDDL says
  `uint`), which accepts 65536 — or masking to 16 bits, which turns 65536 into index 0 and
  silently redirects the input to a different UTxO entry.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:925-929`
  ```haskell
  newtype TxIx = TxIx {unTxIx :: Word16}
    deriving stock (Eq, Ord, Show, Generic)
    deriving newtype
      (NFData, Enum, Bounded, NoThunks, EncCBOR, DecCBOR, ToJSON, MemPack)
  ```
  and the cborg bound check (`ConsumeWord16` fast path):
  `case gtWord# w# 0xffff## of 0# -> k w# …; _ -> go_fast_end bs da`, slow-path message
  `"expected word16"`.
- **Consequence if wrong**: accepts what the network rejects, or spends the wrong output.
- **Test vector**:
  - inside: `825820` ++ H32 ++ `19ffff` → `TxIx 65535`, **ACCEPTED**
  - outside: `825820` ++ H32 ++ `1a00010000` → **REJECTED**, `"expected word16"`
  - inside, non-minimal: `825820` ++ H32 ++ `1a00000000` → `TxIx 0`, **ACCEPTED**
- **Existing golden data**: NONE at the boundary.

---

### BND-14: The three enum-shaped scalars each use a different reader, and each rejects a different neighbour
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — `Language` has no protocol-version gate of its own; `guardPlutus` fires at the Alonzo aux-data script sites
- **Deviation**: MUST-INHERIT — each enum rejects a different neighbour, and all three accept non-minimal heads
- **Applies to**: `Network` (tx-body key 15), `Vote` (Conway voting procedure), `Language` (cost-model key)
- **Behaviour**: three near-identical-looking small enumerations, three different decoders.
  - `Network` — `Plain.decodeWord8` then a table lookup. Accepted: `0`, `1`. `2` decodes as a
    token and then fails with `DecoderErrorCustom "Network" "Unknown network id"`; `256` fails
    earlier, at the token, with `"expected word8"`.
  - `Vote` — `decodeEnumBounded`, i.e. **`decodeInt`** then a range test against
    `[fromEnum minBound, fromEnum maxBound] = [0, 2]` (`VoteNo`, `VoteYes`, `Abstain`). A
    *negative* is a valid `Int` token and fails the range test, not the token test.
  - `Language` — `decodeEnumBounded` over `PlutusV1 .. PlutusV4`, range `[0, 3]`, **with no
    protocol-version gate of its own**. `instance DecCBOR Language where decCBOR = decodeEnumBounded`
    is the whole instance. The per-language minimum version (V1 ≥ 5, V2 ≥ 7, V3 ≥ 9, V4 ≥ 12) is
    enforced by `guardPlutus`, which is applied at the *script* decode sites — Alonzo aux-data
    keys 2–5 — and not by the `Language` decoder. So `03` decodes as `PlutusV4` at every version
    wherever a bare `Language` token is read, including the pre-PV-9 cost-model map key. That is
    exactly why `a10280` at PV 5–8 fails with the *legacy-cost-model* message rather than a
    `guardPlutus` message (BND-43).
  All three accept non-minimal heads.
- **Naive-implementation trap**: One shared "small enum" reader. It will either reject the
  legal non-minimal encodings, or fail to distinguish the token-level rejection (`Network 256`)
  from the range-level one (`Vote 3`), which matters to any harness that matches error text.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:899-905`
  ```haskell
  instance FromCBOR Network where
    fromCBOR = do
      w8 <- Plain.decodeWord8
      case word8ToNetwork w8 of
        Nothing -> Plain.cborError $ DecoderErrorCustom "Network" "Unknown network id"
        Just n -> pure n
  ```
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:425-426`
  ```haskell
  instance DecCBOR Vote where
    decCBOR = decodeEnumBounded
  ```
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:701-709`
  ```haskell
  decodeEnumBounded = do
    n <- decodeInt
    if fromEnum (minBound :: a) <= n && n <= fromEnum (maxBound :: a)
      then pure $ toEnum n
      else fail $ "Failed to decode an Enum: " <> show n <> …
  ```
  and the ungated `Language` instance at
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:332-334`
  ```haskell
  instance DecCBOR Language where
    decCBOR = decodeEnumBounded
  ```
  `guardPlutus` itself is at `.../Plutus/Language.hs:643-651`, with exactly two production call
  sites — `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:284` and `:296-299` — plus the
  test annotator.
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**:
  - inside, `Network`: `01` → `Mainnet`, **ACCEPTED**; `190001` (non-minimal 1) → `Mainnet`,
    **ACCEPTED**
  - outside, `Network`: `02` → **REJECTED**, `"Unknown network id"`; `190100` (= 256) →
    **REJECTED**, `"expected word8"` — a different failure stage
  - inside, `Vote`: `02` → `Abstain`, **ACCEPTED**; `1802` (non-minimal 2) → `Abstain`,
    **ACCEPTED**
  - outside, `Vote`: `03` → **REJECTED**, `"Failed to decode an Enum: 3"`; `20` (= -1) →
    **REJECTED**, `"Failed to decode an Enum: -1"`
  - inside, `Language`: `03` → `PlutusV4`, **ACCEPTED at every PV**, including PV 11 — the
    `Language` decoder has no version gate
  - outside, `Language`: `04` at any PV → **REJECTED**, `"Failed to decode an Enum: 4"`
  - the version gate lives one level up: a `PlutusV4` script in **Alonzo aux-data key 5** at
    PV 11 → **REJECTED**,
    `"PlutusV4 is not supported until Version 12 major protocol version"`, raised by
    `guardPlutus` at the script site rather than at the `Language` token
- **Existing golden data**: NONE at the boundary.

---

### BND-15: `ProtVer` has TWO stacked upper bounds — `MaxVersion = 13` in the binary layer and `eraProtVerHigh + 1` per era
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — an out-of-range protocol version is a decode failure, not a rule failure
- **Applies to**: the `protocol_version` PParams-update field (Shelley `PParams.hs:480`,
  `PParamUpdate 14`) and the
  Conway `hard_fork_initiation_action` (`Procedures.hs:940, 956`)
- **Behaviour**: `ProtVer` is a 2-element group `[major, minor]`. `major :: Version` decodes via
  `decodeVersion = decodeWord32 >>= mkVersion32`, which fails outside `[0, 13]`. On top of that,
  `decodeProtVer` — the decoder actually used at both wire sites — computes
  `succVersion (natVersion @(ProtVerHigh era))` and rejects anything above it. The per-era ceilings
  are Byron 1, Shelley 2, Allegra 3, Mary 4, Alonzo 6, Babbage 8, Conway 11, Dijkstra 12
  (`libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:88-142`), so the
  *accepted* major in a Conway transaction is `0 .. 12` and in a Dijkstra transaction `0 .. 13`.
  `minor` is a plain `Word32`. This is a **decode** failure, not a validation failure: a
  hard-fork-initiation proposal naming a too-high version never reaches the GOV rule.
- **Naive-implementation trap**: Treating an out-of-range protocol version as a rule failure to be
  reported by the governance/PPUP rule. The tx (and hence the whole block) must fail to
  deserialise instead, which produces a different error and, in the mempool, a different
  rejection path.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:254-265`
  ```haskell
  decodeProtVer :: forall era s. Era era => Decoder s ProtVer
  decodeProtVer = do
    maxMajorVersion <- succVersion (natVersion @(ProtVerHigh era))
    pv@(ProtVer major _) <- decCBOR
    when (major > maxMajorVersion) $
      fail $
        "Protocol version " <> show major
          <> " exceeds the maximum expected version of " <> show maxMajorVersion
    pure pv
  ```
  and `mkVersion32` at `.../Binary/Version.hs:110-124`.
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: a Conway `hard_fork_initiation_action` with no previous action id.
  - inside: `8301f6820c00` (`[1, null, [12, 0]]`) → **ACCEPTED** in Conway
  - outside: `8301f6820d00` (`[1, null, [13, 0]]`) → **REJECTED** in Conway,
    `"Protocol version Version 13 exceeds the maximum expected version of Version 12"`
  - outside, past the binary ceiling: `8301f6820e00` (`[1, null, [14, 0]]`) → **REJECTED** in every
    era, `"Unsupported version value: 14. Expected value in bounds: [0, 13]"` — a *different* error,
    raised before the era check
  - in Dijkstra the first outside case flips: `8301f6820d00` is **ACCEPTED**
- **Existing golden data**: NONE.

---

### BND-16: `Url` and `DnsName` bound UTF-8 BYTES with `<=`, and invalid UTF-8 fails in the token decoder
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the UTF-8 byte bound and the strict UTF-8 decode are both acceptance boundaries
- **Applies to**: pool metadata URLs, relay DNS names, every `Anchor` URL — all eras
- **Behaviour**: CBOR-46 gives the 64 → 128 change at PV 9. Two edges it leaves open. First, the
  test is `len <= n` on `lengthWord8`, the **UTF-8 byte** count of the already-decoded `Text` —
  so exactly 64 bytes passes at PV 8 and exactly 128 passes at PV 9, and a 40-character string of
  4-byte code points is 160 bytes and fails. Second, the string is decoded *before* it is
  measured, and `cborg` runs `T.decodeUtf8'` on it: a byte sequence that is not valid UTF-8 fails
  with `"invalid UTF8"` and never reaches the length test. From PV 12 `decodeString` additionally
  accepts an indefinite-length (chunked) text string and concatenates the chunks, with the length
  test applied to the concatenation (CBOR-30).
- **Naive-implementation trap**: Counting characters, or counting the CBOR byte-string length
  including the head; and using a lenient UTF-8 decoder that substitutes U+FFFD for malformed
  bytes, which turns a rejection into an acceptance *and* changes the measured length.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:645-661`
  ```haskell
  textSizeN :: MonadFail m => Int -> Text -> m Text
  textSizeN n t =
    let len = lengthWord8 t
     in if len <= n
          then pure t
          else fail $ "Text exceeds " ++ show n ++ " bytes:" ++ show t ++ …

  textDecCBOR :: Int -> Decoder s Text
  textDecCBOR n = decCBOR >>= textSizeN n
  ```
  and the UTF-8 validation in cborg (`.../Codec.CBOR.Read.txt:2047, 2073`):
  `T.decodeUtf8' … "invalid UTF8"`.
- **Consequence if wrong**: rejects what the network accepts (a 128-byte URL at PV 9), or accepts
  what it rejects (invalid UTF-8).
- **Test vector**: writing `A64` for `61` repeated 64 times and `A65` for `61` repeated 65 times:
  ```
  A64 = 61616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161
  A65 = 6161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161
  ```
  - inside at PV 8: `7840` ++ A64 (a 64-byte text) → **ACCEPTED**
  - outside at PV 8: `7841` ++ A65 (65 bytes) → **REJECTED**, `"Text exceeds 64 bytes"`
  - the same 65-byte value at PV 9: `7841` ++ A65 → **ACCEPTED**
  - outside, invalid UTF-8 at any PV: `61ff` (a 1-byte text whose byte is `0xFF`) → **REJECTED**,
    `"invalid UTF8"`
- **Existing golden data**: NONE.

---

### BND-17: `decodeSparse` accepts a COMPLETELY EMPTY map for any type whose required-field list is empty
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — an empty Shelley body fails through `unusedRequiredKeys`, not with `"Missing required field(s)"`
- **Deviation**: MUST-INHERIT — `a0` must decode to the all-default record wherever the required-field list is empty
- **Applies to**: `TxWits` (all eras from Alonzo), `PParamsUpdate` (all eras), Alonzo `AuxData`
- **Behaviour**: the sparse-map engine checks presence only against the caller-supplied
  `requiredFields` list. `AlonzoTxWits` passes `[]` and `PParamsUpdate` passes `[]`, so `a0` —
  the empty map — decodes to the all-default record and succeeds. Transaction bodies are the
  contrast: Shelley requires keys 0, 1, 2 **and 3**; Conway requires 0, 1, 2 only (`ttl` became
  optional). An empty body map fails, and the wording depends on which engine the type uses.
  Shelley's body goes through `decodeSparse`, whose failure is `unusedRequiredKeys`
  (`Coders.hs:642-654`): `DecoderErrorCustom "value of type <typeOf initial>"` with the detail
  `"field inputs with key 0, and field outputs with key 1, and field fee with key 2, and field ttl
  with key 3, not decoded."`. The other wording — `"Missing required field(s): …"` — exists **only**
  in `decodeSparseKeyed`, the PV-12 engine (`Decoder.hs:1240-1247`), where it is prefixed by the
  Haskell type name and quotes the field names: `<Type>: Missing required field(s): "inputs": 0, …`.
  Note that the required-field check is a *presence* check, not a non-default check: a
  Conway body may carry `00 80` (key 0 present, empty input set) and still decode — see BND-18.
  `bf ff` (an empty indefinite map) is equally accepted wherever `a0` is.
- **Naive-implementation trap**: Requiring at least one witness, or rejecting an empty parameter
  update as "meaningless". Both are legal on the wire and are rejected — if at all — by a later
  rule, with a different error and at a different point in the pipeline.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:544-559`
  ```haskell
  decodeSparse name initial pick required = do
    lenOrIndef <- decodeMapLenOrIndef
    (!v, used) <- case lenOrIndef of
      Just len -> getSparseBlock len initial pick Set.empty name
      Nothing -> getSparseBlockIndef initial pick Set.empty name
    if all (\(key, _name) -> member key used) required
      then pure v
      else unusedRequiredKeys used required (show (typeOf initial))
  ```
  `AlonzoTxWits` passes `[]` at `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:611-614`;
  `PParamsUpdate` at `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:262-268`;
  the Shelley body's list at `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/TxBody.hs:142`
  ```haskell
            [(0, "inputs"), (1, "outputs"), (2, "fee"), (3, "ttl")]
  ```
  the Conway body's at `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:260-265`.
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**:
  - inside: `a0` as an `AlonzoTxWits` → the empty witness set, **ACCEPTED** at every PV
  - inside: `bfff` as an `AlonzoTxWits` → the same value, **ACCEPTED**
  - inside: `a0` as a `PParamsUpdate` → `emptyPParamsUpdate`, **ACCEPTED**
  - outside: `a0` as a Shelley `TxBody` → **REJECTED**, `unusedRequiredKeys`-style:
    `DecoderErrorCustom "value of type ShelleyTxBodyRaw" "field inputs with key 0, and field
    outputs with key 1, and field fee with key 2, and field ttl with key 3, not decoded."` —
    **not** `"Missing required field(s)"`, which only the PV-12 engine emits
  - outside, the PV-12 wording, on a type that uses that engine: `a0` as a **Dijkstra** `TxBody`
    → **REJECTED**, `<DijkstraTxBodyRaw 'TopTx DijkstraEra>: Missing required field(s): …`
- **Existing golden data**: NONE.

---

### BND-18: In Conway the `inputs` and `outputs` fields have NO empty guard, while eight sibling fields do
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the eight guarded fields reject an explicit empty that keys 0 and 1 accept
- **Applies to**: Conway (PV 9–11) and Dijkstra (PV 12) transaction bodies
- **Behaviour**: CBOR-09 states the Conway+ rule that an explicitly-empty optional field is a
  decode failure. The exception list matters as much as the rule. In `ConwayTxBodyRaw`'s field
  table, `fieldGuarded … non-empty` is attached to keys **4** (certs), **5** (withdrawals),
  **9** (mint), **13** (collateral inputs), **14** (required signers), **18** (reference inputs),
  **19** (voting procedures) and **20** (proposal procedures); key **22** (treasury donation) uses
  `decodePositiveCoin`, which rejects `0`. Keys **0** (inputs) and **1** (outputs) are plain
  `field … From` with **no guard at all**, so `00 80` (an empty input set) and `01 80` (an empty
  output list) both decode successfully and are rejected — if at all — by the UTXO rule
  (`InputSetEmptyUTxO`), not the decoder. Keys 6, 10 and 12 have no entry and fall through to
  `invalidField`.
- **Naive-implementation trap**: Applying the "Conway rejects empty fields" rule uniformly across
  the body. That turns a valid-to-decode-but-invalid-to-apply transaction into a deserialisation
  failure, which is a different rejection: the block containing it fails at a different stage, and
  in the mempool the peer is punished differently.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:190-202`
  (the required-field list is at `:261-265`, the `emptyFailure` assembly at `:266-267`)
  ```haskell
      bodyFields 0 = field (\x tx -> tx {ctbrSpendInputs = x}) From
      bodyFields 1 = field (\x tx -> tx {ctbrOutputs = x}) From
      bodyFields 2 = field (\x tx -> tx {ctbrFee = x}) From
      bodyFields 3 = ofield (…) From
      bodyFields 4 =
        fieldGuarded
          (emptyFailure "Certificates" "non-empty")
          OSet.null
          (\x tx -> tx {ctbrCerts = x})
          From
  ```
  with `fieldGuarded` at `.../Binary/Decoding/Coders.hs:147-152`
  ```haskell
  fieldGuarded failMsg check update dec =
    Field update (decode dec >>= \x -> x <$ when (check x) (fail failMsg))
  ```
- **Consequence if wrong**: rejects what the network accepts (for keys 0 and 1), or accepts what
  it rejects (if the guards are omitted for the other eight).
- **Test vector**: a Conway transaction body. `IN` = `d9010281825820` ++ H32 ++ `00`.
  - inside: `a3008001800200` (`a3` / `00 80` / `01 80` / `02 00` — empty inputs, empty outputs,
    zero fee) → **ACCEPTED** by the decoder, rejected later by the UTXO rule
  - outside: `a4` `00` IN `01` `80` `02` `00` `04` `80` (an explicitly empty `certs`) →
    **REJECTED**, `"TxBody: 'Certificates' must be non-empty when supplied"`
  - outside: `a4` `00` IN `01` `80` `02` `00` `16` `00` (treasury donation `0`) → **REJECTED**,
    `"TxBody: 'Treasury Donation' must be non-zero when supplied"` (CBOR-10)
- **Existing golden data**: `eras/conway/impl/golden/tx.cbor` (no empty fields).

---

### BND-19: `Maybe`/`StrictMaybe` accepts exactly arity 0 and 1, and the indefinite form at every version
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — arity 0, arity 1 and the indefinite form must all decode at every version
- **Applies to**: every `StrictMaybe` field encoded with the array convention (CBOR-43), all eras
- **Behaviour**: `decodeStrictMaybe` is `decodeMaybeVarLen` at every version — no PV gate, because
  "Byron never used `StrictMaybe`". It accepts `Just 0` (→ `SNothing`), `Just 1` (→ `SJust`), and
  the indefinite form terminated by a break after zero or one elements. Arity 2 or more is a
  plain `fail`, with two distinct messages depending on the framing. `decodeMaybe` (lazy `Maybe`)
  differs only below PV 2, where `decodeMaybeExactLen` uses `decodeListLen` and so rejects the
  indefinite form outright.
- **Naive-implementation trap**: Accepting `81 x` and `80` but not `9f x ff`; or accepting a
  2-element array and taking the first element.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:584-601`
  ```haskell
  decodeMaybeVarLen decodeValue = do
    maybeLength <- decodeListLenOrIndef
    case maybeLength of
      Just 0 -> pure Nothing
      Just 1 -> Just <$!> decodeValue
      Just _ -> fail "too many elements in length-style decoding of Maybe."
      Nothing -> do
        isBreak <- decodeBreakOr
        if isBreak
          then pure Nothing
          else do
            !x <- decodeValue
            isBreak2 <- decodeBreakOr
            unless isBreak2 $
              fail "too many elements in break-style decoding of Maybe."
            pure (Just x)
  ```
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**: a `StrictMaybe Coin` field (e.g. Alonzo tx-body key 17, `total_collateral`).
  - inside: `80` → `SNothing`, **ACCEPTED**
  - inside: `8101` → `SJust (Coin 1)`, **ACCEPTED**
  - inside, indefinite: `9fff` → `SNothing`, **ACCEPTED**; `9f01ff` → `SJust (Coin 1)`, **ACCEPTED**
  - outside: `820102` → **REJECTED**, `"too many elements in length-style decoding of Maybe."`
  - outside, indefinite: `9f0102ff` → **REJECTED**, `"too many elements in break-style decoding of Maybe."`
- **Existing golden data**: `eras/*/impl/golden/tx.cbor`.

---

### BND-20: `AccountAddress` (a withdrawal key, a pool reward account) is exactly 29 bytes with exactly four legal header bytes
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — exactly four header bytes and exactly 29 bytes, with none of `Addr`'s leniency
- **Applies to**: `Withdrawals` map keys and `StakePoolParams.sppAccountAddress`, all eras
- **Behaviour**: the field is a CBOR byte string whose contents are parsed by
  `decodeAccountAddressT`: one header byte, then a 28-byte hash, then `ensureBufIsConsumed`.
  The header test is `header .&. 0b11101110 == 0b11100000`, which leaves only bit 4 (script
  credential) and bit 0 (network) free — so exactly `e0`, `e1`, `f0`, `f1` are legal and every
  other byte fails. Both free bits are total: there is no invalid network value here, unlike the
  standalone `Network` field (BND-14). Length is exact in both directions: 28 bytes gives
  `"Not enough bytes supplied: 27. Expected: 28"`, 30 bytes gives `"Left over bytes: 1"`. There is
  no lenient variant — the pre-Babbage trailing-garbage tolerance (CBOR-38) applies to `Addr`,
  not to `AccountAddress`.
- **Naive-implementation trap**: Reusing the `Addr` reader, which for pre-Babbage versions crops
  trailing bytes; or accepting header `e2`/`e8` because "the low nibble is the network".
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:938-955`
  ```haskell
  decodeAccountAddressT buf = do
    guardLength "Header" 1 buf
    modify' (+ 1)
    let header = Header $ bufUnsafeIndex buf 0
    unless (headerIsAccountAddress header) $
      fail $ "Invalid header for the account address: " <> show header
    account <-
      if headerAccountAddressIsScript header
        then ScriptHashObj <$> decodeScriptHash buf
        else KeyHashObj <$> decodeKeyHash buf
    ensureBufIsConsumed "AccountAddress" buf
  ```
  with `headerIsAccountAddress header = header .&. 0b11101110 == 0b11100000` at `:930-932`.
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**:
  - inside: `581de1` ++ H28 → mainnet key-credential account, **ACCEPTED**
  - inside: `581df0` ++ H28 → testnet script-credential account, **ACCEPTED**
  - outside, bad header: `581de2` ++ H28 → **REJECTED**, `"Invalid header for the account address"`
  - outside, one byte short: `581ce1` ++ `000000000000000000000000000000000000000000000000000000` (27 bytes)
    → **REJECTED**, `"Not enough bytes supplied: 27. Expected: 28"`
  - outside, one byte long: `581ee1` ++ H28 ++ `00` → **REJECTED**, `"Left over bytes: 1"`
- **Existing golden data**: `eras/*/impl/golden/tx.cbor` (withdrawal keys).

---

### BND-21: At PV 12 a definite and an indefinite encoding of the same withdrawal key are a DUPLICATE
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the chunked and definite spellings of one key are a duplicate from PV 12, and only from PV 12
- **Applies to**: `Withdrawals` (tx-body key 5) and every other map or set whose key is a byte
  string, from PV 12
- **Behaviour**: this is BND-03 crossed with CBOR-30. From PV 12 `decodeBytes` accepts an
  indefinite-length byte string and silently concatenates its chunks, so `5f 41 e1 58 1c … ff`
  and `58 1d e1 …` yield the *same* 29 bytes and hence the same `AccountAddress`. A withdrawal
  map containing both is a duplicate-key failure. Before PV 12 the indefinite form is rejected
  outright by `decodeBytesDefinite`, so the same bytes fail for a completely different reason —
  the error text a differential harness sees is not the same on the two sides of the fork.
- **Naive-implementation trap**: Normalising chunked byte strings (correct) but then checking
  duplicates on the *encoded* key (wrong), which sees two keys and accepts.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:358-363`
  ```haskell
  decodeBytes =
    ifDecoderVersionAtLeast
      (natVersion @12)
      decodeBytesDefOrIndef
      decodeBytesDefinite
  ```
  with the chunk concatenation at `:1594-1602` and the map duplicate check at `:824-846`.
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: a `Withdrawals` map. `RA` = `581de1` ++ H28 (the definite key),
  `RAI` = `5f41e1581c` ++ H28 ++ `ff` (the same 29 bytes, chunked 1 + 28).
  - inside: `a1` ++ RA ++ `00` → a one-entry map, **ACCEPTED** at every PV
  - inside at PV 12: `a1` ++ RAI ++ `00` → the **same** one-entry map, **ACCEPTED**
  - outside at PV 12: `a2` ++ RA ++ `00` ++ RAI ++ `01` → **REJECTED**,
    `"Final number of elements: 1 does not match the total count that was decoded: 2"`
  - outside at PV 11: the same bytes → **REJECTED**, but for the other reason — the indefinite
    byte string is not accepted at all
- **Existing golden data**: NONE.

---

### BND-22: The empty MultiAsset map moves from accepted to rejected at PV 12, one level higher than the inner map did at PV 9
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the emptiness rule tightens one nesting level per version pivot
- **Applies to**: `MaryValue` in a `TxOut` and the `mint` field, Mary onwards
- **Behaviour**: three regimes, and the emptiness rule tightens one nesting level at a time.
  - **PV 4–8** — `decodeWithPrunning`: plain nested `decodeMap`; zero quantities are pruned and
    empty maps at either level survive as an empty `MultiAsset`.
  - **PV 9–11** — `decodeConway`: the **inner** asset map must be non-empty
    (`"Empty Assets are not allowed"`) and quantities must be non-zero, but the **outer** policy
    map may be `a0`.
  - **PV 12** — `decodeDijkstra`: **both** maps must be non-empty.
  CBOR-34 records that `[coin, {}]` normalises away before PV 12; what it does not give is that
  the *inner* map already had the rule three protocol versions earlier, so `[coin, {pid: {}}]`
  and `[coin, {}]` are rejected at different versions.
- **Naive-implementation trap**: One `require non-empty` check applied at both levels from PV 9,
  which rejects `[coin, {}]` three versions early.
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
      …
      decodeNonEmptyMap valueDecoder = do
        m <- decodeMap decCBOR valueDecoder
        m <$ when (Map.null m) (fail "Empty Assets are not allowed")
  ```
- **Consequence if wrong**: both directions, depending on which version you copy the rule to.
- **Test vector**: a `MaryValue` in a transaction output. `PID` = `581c` ++ H28.
  - inside at every PV: `8200a1` ++ PID ++ `a14001` (`[0, {pid: {"": 1}}]`, empty asset name) →
    **ACCEPTED**
  - inside at PV 11 / outside at PV 12 (the outer map): `8200a0` (`[0, {}]`) → **ACCEPTED** at
    PV 4–11 (normalises to ada-only 0); **REJECTED** at PV 12, `"Empty Assets are not allowed"`
  - inside at PV 8 / outside at PV 9 (the inner map): `8200a1` ++ PID ++ `a0`
    (`[0, {pid: {}}]`) → **ACCEPTED** at PV 4–8; **REJECTED** from PV 9,
    `"Empty Assets are not allowed"`
  - inside at PV 8 / outside at PV 9 (zero quantity): `8200a1` ++ PID ++ `a14000` →
    **ACCEPTED** at PV 4–8 (pruned to an empty value); **REJECTED** from PV 9,
    `"MultiAsset cannot contain zeros"` (CBOR-35)
- **Existing golden data**: NONE at the boundary.

---

### BND-23: `AssetName` accepts the EMPTY byte string and exactly 32 bytes; the check is on the decoded length
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the empty asset name is legal and the bound is on the decoded length
- **Applies to**: every `AssetName` in a value or a mint field, Mary onwards
- **Behaviour**: CBOR-37 gives the 32-byte bound. Two edges it leaves open: the empty asset name
  `40` is legal (and is the encoding of the "default"/unnamed token used by many real policies),
  and the test is `> 32` on `SBS.length` of the *decoded* bytes, so from PV 12 an indefinite,
  chunked encoding is measured after concatenation — a 33-byte name chunked as 16 + 17 is
  rejected just the same. There is no lower bound.
- **Naive-implementation trap**: Requiring at least one byte, or measuring the CBOR item length
  rather than the payload length.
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
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**: as the key of the inner asset map.
  - inside, empty: `40` → `AssetName ""`, **ACCEPTED**
  - inside, exactly 32: `5820` ++ H32 → **ACCEPTED**
  - outside, 33 bytes: `5821` ++ H32 ++ `00` → **REJECTED**,
    `"asset name exceeds 32 bytes:"`
  - outside at PV 12, chunked to the same 33 bytes, in full (37 bytes on the wire: `5f`, a
    16-byte chunk, a 17-byte chunk, `ff`):
    `5f5010101010101010101010101010101010511111111111111111111111111111111111ff`
    → **REJECTED** with the same message. Any 16 + 17 split works; this one is written out so the
    vector can be used as bytes rather than as a description. Below PV 12 the same bytes are
    rejected earlier and for a different reason — `decodeBytesDefinite` refuses the chunked form
    outright (BND-21, CBOR-30) — so this is a PV-12-only vector on this axis (BND-49).
- **Existing golden data**: `eras/mary/impl/golden/tx.cbor`.

---

### BND-24: `IPv4` and `IPv6` are exact-length byte strings and reject BOTH short and long
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — both short and long payloads must fail, and padding would register the wrong relay address
- **Applies to**: `SingleHostAddr` relay fields in every pool registration certificate, all eras
- **Behaviour**: both go through `binaryGetDecoder`, which decodes a CBOR byte string and then runs
  a `binary` `Get` over it: four little-endian bytes for IPv4, sixteen for IPv6. A short payload
  fails inside `runGetOrFail`; a long one succeeds the `Get` and then fails the explicit leftover
  check with `DecoderErrorLeftover`. The two failures have different error constructors, and
  neither is "malformed address". CBOR-56 covers the little-endian byte order; the length edges
  are not stated there.
- **Naive-implementation trap**: Accepting a longer byte string and taking the first four bytes —
  or accepting a shorter one and zero-padding, which a `ByteBuffer`-based reader does naturally.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:216-233`
  ```haskell
  binaryGetDecoder name getter = do
    bs <- decCBOR
    case runGetOrFail getter (BSL.fromStrict bs) of
      Left (_, _, err) -> cborError $ DecoderErrorCustom name (T.pack err)
      Right (leftOver, _, ha)
        | BSL.null leftOver -> pure ha
        | otherwise -> cborError $ DecoderErrorLeftover name (BSL.toStrict leftOver)

  decodeIPv4 = toIPv4w <$> binaryGetDecoder "decodeIPv4" getWord32le
  ```
- **Consequence if wrong**: accepts what the network rejects, and (for the padding variant)
  registers a pool relay at the wrong address.
- **Test vector**:
  - inside: `4401020304` → IPv4 `4.3.2.1` (little-endian), **ACCEPTED**
  - outside, three bytes: `43010203` → **REJECTED**,
    `DecoderErrorCustom "decodeIPv4" "not enough bytes"`
  - outside, five bytes: `450102030405` → **REJECTED**,
    `DecoderErrorLeftover "decodeIPv4" "\x05"`
  - IPv6 inside: `50` ++ `000102030405060708090a0b0c0d0e0f` (16 bytes) → **ACCEPTED**
  - IPv6 outside: `4f` ++ `000102030405060708090a0b0c0d0e` (15 bytes) → **REJECTED**
- **Existing golden data**: `eras/*/impl/golden/tx.cbor` (pool relays).

---

### BND-25: There is NO nesting-depth limit anywhere — not in `cborg`, not in the ledger; the practical ceiling is `maxTxSize`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the accept side is fixed, since every depth a legal transaction can encode must decode; only how Bean avoids the stack is free
- **Applies to**: transaction metadata, native scripts (`Timelock`/`MultiSig`), Plutus `Data`,
  and every nested collection — all eras
- **Behaviour**: a grep for `depth`, `nesting`, `maxDepth` and `recursion limit` over the whole
  of `Codec.CBOR.Read` (12,039 lines of rendered source; `grep -ci depth` → 0) returns
  **nothing**, and the ledger adds
  no counter of its own: `decodeMetadatum` calls itself through `decodeListN` /
  `decodeListIndefLen` / `decodeMapN` with no accumulator, and `TimelockRaw`'s `RequireAllOf`
  branch recurses through `decCBOR` with no bound. The only limit is the size of the enclosing
  object. In a 16,384-byte transaction (mainnet `maxTxSize`), an indefinite-array chain costs
  2 bytes per level (`9f` open, `ff` close), so roughly 8,000 levels fit; a `RequireAllOf` chain
  costs 3 bytes per level (`82 01 81`), so roughly 5,400 levels fit. GHC grows the Haskell stack
  on demand — the default limit is a fraction of the heap, not a fixed frame count — so the
  Haskell decoder accepts all of them.
- **Naive-implementation trap**: A recursive-descent decoder on the JVM. The default thread stack
  is 512 KB–1 MB; a CBOR decode frame plus a ledger-type frame is comfortably 100+ bytes, so
  `StackOverflowError` arrives somewhere in the low thousands of levels — well inside what a
  single legal transaction can encode. The failure is an uncatchable-in-practice error on a
  transaction the Haskell node accepts, which is a remotely triggerable chain split. Adding a
  depth limit of your own is equally wrong unless it is above the size-derived ceiling.
- **Evidence**: this is an **absence claim, and here is exactly how far it was verified**.
  - *cborg*: `grep -i depth` and `grep 'nesting\|maxDepth\|recursion limit'` over the plain-text
    rendering of `.../Codec.CBOR.Read.html` (12,039–12,040 lines) → **0 matches**. That covers
    `Codec.CBOR.Read` **and nothing else**. `Codec.CBOR.Decoding`, `Codec.CBOR.Term` and
    `Codec.CBOR.Magic` were **not** searched: their sources are not on this machine (the nix
    store holds only `.drv` files and built libraries for them). **Verification of the cborg
    half stops there.** To close it, realise a `cborg-0.2.10.0` *source* output and grep those
    three modules.
  - *ledger*: verified by reading, not grepping — `decodeMetadatum`'s recursion through
    `decodeListN` / `decodeListIndefLen` / `decodeMapN` carries no accumulator
    (`Metadata.hs:223-245`), and `TimelockRaw`'s `decRaw 1/2/3` recurse through `decCBOR` with no
    bound (`Allegra/Scripts.hs:239-244`).
  - *the vectors*: generated and parsed. `9f`×1000 ++ `00` ++ `ff`×1000 is exactly **2001** bytes
    and nests 1001 deep; `9f`×8191 ++ `00` ++ `ff`×8191 is exactly **16,383** bytes and nests
    8192 deep; `8201` ++ (`818201`)×1000 ++ `80` is exactly **3003** bytes.
  - *not verified*: that GHC actually **completes** the 8191-deep decode at run time. Nothing was
    executed; the acceptance claim rests on reading the decoders, not on running the node. The
    smallest closing check is `cabal repl cardano-ledger-binary` and evaluating
    `decodeFull' (natVersion @9)` on the generated vectors.

  The unbounded recursion referred to above is at
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:223-240`
  ```haskell
  decodeListN !n acc =
    case n of
      0 -> return $! reverse acc
      _ -> do
        !t <- decodeMetadatum
        decodeListN (n - 1) (t : acc)
  ```
  and at `/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:239-245`
  ```haskell
        decRaw 1 = Ann (SumD TimelockAllOf) <*! D (sequence <$> decCBOR)
  ```
- **Consequence if wrong**: rejects what the network accepts, by crashing the decoder.
- **Test vector**: transaction metadata, generated rather than written out.
  - inside: `9f` × 1000 ++ `00` ++ `ff` × 1000 (2001 bytes) → a 1000-deep nested list,
    **ACCEPTED**
  - outside — there is no outside within the ledger; the nearest thing is the size limit:
    `9f` × 8191 ++ `00` ++ `ff` × 8191 (16,383 bytes) → still **ACCEPTED** as CBOR; the
    transaction that carries it is rejected by `MaxTxSizeUTxO` only if the total exceeds
    `maxTxSize`. Use these two as a stack-depth regression pair: any implementation that
    accepts the first and crashes on the second is non-conformant.
  - native-script form: `8201` ++ (`818201`) × 1000 ++ `80` → a 1000-deep `RequireAllOf`,
    **ACCEPTED**
- **Existing golden data**: NONE.

---

### BND-26: A sum's constructor tag is a full `Word`, and the arity check runs AFTER the fields are decoded
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — a non-minimally-encoded constructor tag selects the same branch; only the order of the arity check is free
- **Applies to**: every `Summands`/`decodeRecordSum` type — `Credential`, `DRep`, `Nonce`,
  `Delegatee`, `GovAction`, `Voter`, `AlonzoScript`, `Timelock`, `StakePoolRelay`, every
  certificate — all eras
- **Behaviour**: `decodeRecordSum` reads the tag with `decodeWord` (so any head width, range
  `0 .. 2^64-1`) and dispatches; the expected arity is whatever the *selected branch* returns, and
  `matchSize` runs at the end. Three consequences. First, a tag written non-minimally selects the
  same branch. Second, an unknown tag produces `invalidKey`'s
  `DecoderErrorCustom "<TypeRep> not a valid key:" "<n>"` — *before* any arity check, so the arity
  in the array is irrelevant. Third, a **wrong** arity on a known tag is only discovered after the
  branch has consumed its fields, so the failure is a size mismatch and the input has already been
  partly interpreted. A bignum-encoded tag is not a `Word` token at all and fails earlier still.
- **Naive-implementation trap**: Validating the array length against a per-tag table before
  dispatching. That is behaviourally equivalent on accept/reject but produces different errors,
  and it hides the real trap: a decoder keyed on the *pair* (arity, tag) will reject a legal
  non-minimal tag.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:660-665`
  ```haskell
  decodeRecordSum name decoder =
    snd <$> do
      decodeListLike name (decodeWord >>= decoder) $ \(size, _) n ->
        matchSize (Text.pack "Sum " <> name) size n
  ```
  and `invalidKey` at `.../Binary/Plain.hs:95-98`.
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**: `DRep`, whose tags 2 and 3 are nullary and tags 0 and 1 take one field.
  - inside: `8102` → `DRepAlwaysAbstain`, **ACCEPTED**
  - inside, non-minimal tag: `811802` → the **same** value, **ACCEPTED**
  - outside, wrong arity on a known tag: `8202f6` → **REJECTED**,
    `DecoderErrorSizeMismatch "Sum DRep" 1 2`
  - outside, unknown tag: `8104` → **REJECTED**, `"DRep not a valid key: 4"`
  - outside, bignum tag: `81c24104` → **REJECTED** at the token
- **Existing golden data**: `eras/conway/impl/golden/tx.cbor`.

---

### BND-27: At PV 12 `StakePoolParams` has THREE accepted arities, chosen by peeking at slot 3
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the three accepted arities decide whether a Dijkstra pool registration parses
- **Applies to**: every pool registration certificate, PV 12 (Dijkstra)
- **Behaviour**: CBOR-83 records that the decoder peeks to decide whether the optional BLS key is
  present. The exact accepted set is three-valued, not two. After `sppId` and `sppVrf`, the
  decoder peeks the next token:
  - an array (`TypeListLen`/`TypeListLen64`/`TypeListLenIndef`) → a `BlsKey` is present, arity **10**;
  - `f6` (`TypeNull`) → no BLS key, but the slot **is** occupied, arity **10**;
  - anything else (in practice the `pledge` unsigned integer) → the slot is absent, arity **9**.
  `decodeRecordNamed "StakePoolParams" fst` then checks the array length against `9 + extraLen`,
  so a 10-element array whose slot 3 is neither an array nor `f6` fails the arity check, and a
  9-element array with an array at slot 3 fails because the remaining fields run out. Below PV 12
  only arity 9 exists.
- **Naive-implementation trap**: Treating the BLS slot as a simple optional and accepting both
  arity 9 and arity 10 regardless of what is in the slot; or, having handled the array case,
  forgetting that an explicit `f6` also consumes a slot and still yields `SNothing` — which
  changes the expected arity by one.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:692-720`
  ```haskell
  decodeStakePoolParamsFlat = do
    sppId <- decCBOR
    sppVrf <- decCBOR
    (extraBlsKeyLen, sppBlsKey) <-
      ifDecoderVersionAtLeast (natVersion @12) decodeBlsKeyBackwardsCompatible (pure (0, SNothing))
    …
    pure (9 + extraBlsKeyLen, StakePoolParams {..})
    where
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
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: writing `HEAD` for `581c` ++ H28 ++ `5820` ++ H32 (the operator key hash and
  VRF hash) and `TAIL` for `00` `00` `d81e820001` (`581de1` ++ H28) `d9010280` `80` `f6`
  (pledge 0, cost 0, margin 0/1, reward account, empty owners set, empty relays, no metadata):
  - inside, arity 9 at PV 12: `89` ++ HEAD ++ TAIL → **ACCEPTED**, `sppBlsKey = SNothing`
  - inside, arity 10 with an explicit null: `8a` ++ HEAD ++ `f6` ++ TAIL → **ACCEPTED**,
    `sppBlsKey = SNothing`
  - inside, arity 10 with a key: `8a` ++ HEAD ++ `82 <blsPubKey> <blsPossessionProof>` ++ TAIL →
    **ACCEPTED**, `sppBlsKey = SJust …`
  - outside: `8a` ++ HEAD ++ TAIL ++ `00` (arity 10, slot 3 is the pledge integer) →
    **REJECTED**, `DecoderErrorSizeMismatch "Record StakePoolParams" 10 9`
  - outside at PV 11: `8a` ++ HEAD ++ `f6` ++ TAIL → **REJECTED** — but *not* by the arity check.
    Below PV 12 `decodeBlsKeyBackwardsCompatible` is not run at all, so `sppPledge <- decCBOR`
    reads the `f6` directly and fails at the token, before any length is compared.
- **Existing golden data**: `eras/dijkstra/impl/golden/tx.cbor`.

---

### BND-28: `ExUnits` fields are `Word64` tokens bounded to `Int64`, and gain indefinite framing at PV 12
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the accepted range is exactly `0 .. 2^63-1`, and a signed reader would wrap into it
- **Applies to**: redeemer `ex_units`, `maxTxExUnits`, `maxBlockExUnits` — Alonzo onwards
- **Behaviour**: CBOR-48 gives the `maxBound :: Int64` cap. The exact accepted set needs both
  halves: the token must first decode as a `Word64` (so negatives and bignums fail at the token,
  not at the cap), and the value must then satisfy `x <= 2^63-1`. The accepted range is therefore
  exactly `0 .. 9223372036854775807`, and `9223372036854775808` — which *is* a valid `Word64` —
  fails with a custom message. Separately, `ExUnits` is one of the `RecD` types that gains
  indefinite framing at PV 12 (CBOR-44); the numeric rule is unchanged by that switch.
- **Naive-implementation trap**: Using a signed 64-bit reader, which makes `1b8000000000000000`
  wrap to a negative and either throw a different error or, worse, pass a `>= 0` check after
  masking.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:208-229`
  ```haskell
  instance DecCBOR ExUnits where
    decCBOR =
      ifDecoderVersionAtLeast (natVersion @12) decodeExUnits $
        decode $ RecD ExUnits <! D decNat <! D decNat
      where
        decodeExUnits = decodeRecordNamed "ExUnits" (const 2) $ ExUnits <$> decNat <*> decNat
        decNat :: Decoder s Natural
        decNat = do
          x <- decCBOR
          when
            (x > fromIntegral (Prelude.maxBound :: Int64))
            ( cborError $
                DecoderErrorCustom "ExUnits field" "values must not exceed maxBound :: Int64" )
          pure $ wordToNatural x
        wordToNatural :: Word64 -> Natural
  ```
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**:
  - inside: `821b7fffffffffffffff00` → `ExUnits 9223372036854775807 0`, **ACCEPTED**
  - outside, one above: `821b800000000000000000` → **REJECTED**,
    `"values must not exceed maxBound :: Int64"`
  - outside, negative: `82 20 00` → **REJECTED** at the token
  - framing: `9f0102ff` → **REJECTED** at PV 11 (`"Excess terms in array"`), **ACCEPTED** at PV 12
- **Existing golden data**: `eras/alonzo/impl/golden/tx.cbor`.

---

### BND-29: `NonEmpty` rejects the empty array; `Set`-shaped witness fields reject it only from PV 12
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — `decodeNonEmptyList` rejects the empty list at every version, not from PV 12; only the two error strings are free
- **Applies to**: `decodeNonEmptyList` users and the Alonzo+ witness set, all eras
- **Behaviour**: two different "non-empty" mechanisms sit next to each other in the witness-set
  code and behave differently across versions.
  - `decodeNonEmptyList` (used by `decodeNonEmptySetLikeEnforceNoDuplicatesAnn`, the annotated
    witness-set path) rejects an empty list at **every** version with
    `"Empty list found, expected non-empty"`, and reads `allowTag setTag` unconditionally.
  - `decodeNonEmptySetLikeEnforceNoDuplicates` checks the count after the fact and fails with
    `"Expected a non-empty set, but got an empty set"`.
  Which of the two a given witness-set key uses, and from which version, is CBOR-84's subject;
  the point here is that the two produce *different* error text for the same input, and that the
  `decodeNonEmptyList` variant applies its rule at every version rather than from PV 12.
- **Naive-implementation trap**: One "non-empty collection" helper with one error message. This
  is invisible on the accept/reject axis for the fields that use the first mechanism and visible
  for the ones that use the second.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:545-551`
  ```haskell
  decodeNonEmptyList decodeValue = do
    xs <- decodeList decodeValue
    case NE.nonEmpty xs of
      Nothing -> fail "Empty list found, expected non-empty"
      Just ne -> pure ne
  ```
  and `:1088-1096`
  ```haskell
  decodeNonEmptySetLikeEnforceNoDuplicates insert getFinalWithLen decodeElement = do
    (len, result) <- decodeSetLikeEnforceNoDuplicates …
    when (len == 0) $
      fail "Expected a non-empty set, but got an empty set"
  ```
  with the two call sites at `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:332` and `:624`,
  and `.../Decoding/Annotated.hs:257-259`.
- **Consequence if wrong**: rejects what the network accepts, or the wrong error surface.
- **Test vector**: a witness-set key whose value is a set of `WitVKey`.
  - inside: `d9010281` ++ `82 <vkey32> <sig64>` → a one-element set, **ACCEPTED**
  - outside: `d9010280` (an explicitly empty set) → **REJECTED**;
    `"Empty list found, expected non-empty"` on the `decodeNonEmptyList` path,
    `"Expected a non-empty set, but got an empty set"` on the other
  - contrast, the whole witness map being empty: `a0` → **ACCEPTED** (BND-17)
- **Existing golden data**: `eras/alonzo/impl/golden/tx.cbor`.

---

### BND-30: `assertTag` and `allowTag` disagree about a bignum-tagged value, because `cborg` does not classify tags 2 and 3 as tags
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — on the `allowTag` path a mis-parsed bignum tag can turn a rejection into an acceptance
- **Applies to**: every `assertTag`/`allowTag` site — tag 30 (`BoundedRatio`), tag 258 (sets),
  tag 24 (nested CBOR) — all eras
- **Behaviour**: both helpers route through `decodeTagMaybe`, which decides by `peekTokenType`.
  `cborg` maps major type 6 with additional info 2 or 3 to `TypeInteger`, not `TypeTag`. So for
  input beginning `c2` or `c3`:
  - `allowTag t` sees `Nothing`, consumes nothing, and lets the following decoder fail on the
    bignum — the error mentions the *inner* type, never the tag;
  - `assertTag t` sees `Nothing` and fails with the flat message `"Expected tag"`.
  Neither ever reports "wrong tag 2". For every other tag value the behaviour is CBOR-42's:
  `allowTag` fails only if a tag is present and differs; `assertTag` fails if a tag is absent.
- **Naive-implementation trap**: Reading the major type and additional info generically, seeing
  "tag 2", and reporting a tag mismatch — or, on the `allowTag` path, *consuming* the bignum tag
  and then trying to read an array, which produces a completely different parse.
- **Evidence**: the cborg token-type table at `.../Codec.CBOR.Read.txt:7422-7433`
  ```haskell
    ++ [ (encodeHeader 6 2,  TypeInteger)
       , (encodeHeader 6 3,  TypeInteger)
       , (encodeHeader 6 27, TypeTag64)
       , (encodeHeader 6 31, TypeInvalid) ]
  ```
  and `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:171-179`
  ```haskell
  assertTag tagExpected = do
    tagReceived <-
      decodeTagMaybe >>= \case
        Just tag -> pure tag
        Nothing -> fail "Expected tag"
  ```
- **Consequence if wrong**: no accept/reject divergence at the tag itself, but a different parse
  downstream on the `allowTag` path, which can turn a rejection into an acceptance.
- **Test vector**: a `UnitInterval` field, which `assertTag 30`s.
  - inside: `d81e820102` → `1 % 2`, **ACCEPTED**
  - outside, no tag: `820102` → **REJECTED**, `"Expected tag"`
  - outside, bignum where the tag should be: `c249010000000000000000` → **REJECTED**,
    `"Expected tag"` — **not** a wrong-tag error
  - outside, wrong tag: `d81f820102` (tag 31) → **REJECTED**,
    `"Expecteg tag 30 but got tag 31"`
- **Existing golden data**: NONE.

---

### BND-31: `Voter` reserves tag 5 for a bespoke rejection, and its payload is a BARE hash, not a `Credential`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the payload is a bare hash and tag 5 must be rejected, so decoding it as a `Credential` rejects every real voter
- **Applies to**: Conway and Dijkstra voting procedures
- **Behaviour**: `Voter` looks like a `Credential`-carrying sum but is not. It is a flat
  `decodeRecordSum` over five tags, each of arity 2, whose second element is a bare 28-byte hash;
  the key-vs-script distinction is carried by the *tag*, not by a nested credential. Tag 5 —
  "stake pool, script credential" — exists in the table only to be rejected with its own message,
  and that rejection fires **before** the arity check, so the array length is never examined.
  Tag 6 and above go to `invalidKey`.
- **Naive-implementation trap**: Decoding the payload as a `Credential` (a 2-element array), which
  is what the field's Haskell type name suggests and what every neighbouring governance field
  does. That rejects every real voter. The mirror trap is folding tag 5 into the generic
  unknown-tag path and reporting the wrong error.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:384-392`
  ```haskell
  instance DecCBOR Voter where
    decCBOR = decodeRecordSum "Voter" $ \case
      0 -> (2,) . CommitteeVoter . KeyHashObj <$> decCBOR
      1 -> (2,) . CommitteeVoter . ScriptHashObj <$> decCBOR
      2 -> (2,) . DRepVoter . KeyHashObj <$> decCBOR
      3 -> (2,) . DRepVoter . ScriptHashObj <$> decCBOR
      4 -> (2,) . StakePoolVoter <$> decCBOR
      5 -> fail "Script objects are not allowed for StakePool votes"
      t -> invalidKey t
  ```
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**:
  - inside: `8200581c` ++ H28 → `CommitteeVoter (KeyHashObj …)`, **ACCEPTED**
  - inside: `8204581c` ++ H28 → `StakePoolVoter …`, **ACCEPTED**
  - outside: `8205581c` ++ H28 → **REJECTED**, `"Script objects are not allowed for StakePool votes"`
  - outside: `8206581c` ++ H28 → **REJECTED**, `"Voter not a valid key: 6"`
  - outside, the credential-shaped trap: `82008200581c` ++ H28 → **REJECTED** (an array where a
    28-byte string is required)
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/tx.cbor`

---

### BND-32: `OSet` preserves the WIRE order and rejects duplicates at every version — certificate order is whatever the sender wrote
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — wire order is preserved and becomes the certificate index every redeemer pointer refers to
- **Applies to**: Conway/Dijkstra `certs` (tx-body key 4) and `proposal_procedures` (key 20)
- **Behaviour**: `OSet` is a `StrictSeq` plus a `Set` for uniqueness. Its decoder appends with
  `snoc`, which **silently drops** a repeat, and then `decodeSetLikeEnforceNoDuplicates` notices
  that the final size is below the decoded count and fails. Two consequences that differ from
  `Set`:
  1. The duplicate rejection is **not version-gated** — `grep -n 'natVersion\|ifDecoderVersion'
     libs/cardano-data/src/Data/OSet/Strict.hs` returns no match, and the count check it delegates
     to (`decodeListLikeEnforceNoDuplicates`, `Decoder.hs:1043-1054`) is itself ungated. Those two
     files are the whole of the claim's scope. (`Set` gets its rejection only from PV 9; `OSet` types only exist
     from Conway, so the two coincide in practice, but the mechanism is different and an
     implementation that reuses its `Set` code path inherits a gate that does not belong here.)
  2. **Order is preserved exactly as received and is never checked.** A descending or shuffled
     `certs` field decodes successfully and the certificates are applied — and indexed, for
     redeemer pointers and `CertIx` — in the order the sender chose. Re-encoding emits the same
     order (`encCBOR (OSet seq _set) = encodeTag setTag <> encodeStrictSeq encCBOR seq`), so this
     is byte-stable, unlike `Set` (BND-05).
- **Naive-implementation trap**: Modelling `certs` as a sorted set, which is what "set" and the
  tag 258 both suggest. Sorting changes every certificate index in the transaction, which changes
  which redeemer applies to which certificate — a silent, deep divergence rather than a decode
  failure.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-data/src/Data/OSet/Strict.hs:109-116`
  ```haskell
  decodeOSet :: Ord a => Decoder s a -> Decoder s (OSet a)
  decodeOSet = decodeSetLikeEnforceNoDuplicates (flip snoc) (\oset -> (size oset, oset))

  instance EncCBOR a => EncCBOR (OSet a) where
    encCBOR (OSet seq _set) = encodeTag setTag <> encodeStrictSeq encCBOR seq

  instance (Show a, Ord a, DecCBOR a) => DecCBOR (OSet a) where
    decCBOR = decodeOSet decCBOR
  ```
  and `:169-174`
  ```haskell
  -- | \( O(\log n) \). Checks membership before snoc'ing.
  snoc :: Ord a => OSet a -> a -> OSet a
  snoc oset@(OSet seq set) x =
    if x `Set.member` set
      then oset
      else OSet (seq SSeq.|> x) (x `Set.insert` set)
  ```
- **Consequence if wrong**: accepts the right bytes but builds the wrong ledger state.
- **Test vector**: writing `CRED0` for `8200581c` ++ H28, `CRED1` for
  `8200581c000000000000000000000000000000000000000000000000000000ff`, `CERT0` for
  `8307` ++ CRED0 ++ `00` and `CERT1` for `8307` ++ CRED1 ++ `00` (two distinct
  `reg_cert_with_deposit` certificates):
  - inside, ascending: `d9010282` ++ CERT0 ++ CERT1 → **ACCEPTED**, `CertIx 0` is CERT0
  - inside, descending: `d9010282` ++ CERT1 ++ CERT0 → **ACCEPTED**, and `CertIx 0` is now
    **CERT1** — the same two certificates in the opposite order, with different indices
  - outside: `d9010282` ++ CERT0 ++ CERT0 → **REJECTED**,
    `"Final number of elements: 1 does not match the total count that was decoded: 2"`
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/tx.cbor`

---

### BND-33: Dijkstra's `guards` field accepts an EMPTY set although its CDDL forbids it, and the FIRST element fixes the element type for the whole list
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — an empty `guards` decodes and a mixed list does not, both against the grammar
- **Applies to**: Dijkstra (PV 12) transaction-body key 14
- **Behaviour**: two independent surprises in one field.
  1. **No emptiness guard.** Conway's key 14 (`required_signers`) is `fieldGuarded … null`, so an
     explicitly empty set is a decode failure. Dijkstra renamed the field to `guards`, changed its
     type to `OSet (Credential Guard)`, and attached **no** `failOnNull` — while
     `eras/dijkstra/impl/cddl/data/dijkstra.cddl:643` still declares
     `guards = nonempty_set<addr_keyhash>/ nonempty_oset<credential>`. The implementation is the
     authority: an empty `guards` decodes.
  2. **Backwards-compatible element sniffing.** The decoder peeks the token type of the *first*
     element only and latches it in an `STRef`: an array means every element is a full
     `Credential`; anything else means every element is a bare 28-byte key hash, wrapped as
     `KeyHashObj`. A **mixed** list is therefore always a failure, and which of the two elements
     fails depends on which came first.
- **Naive-implementation trap**: Deciding per element (the obvious reading of the CDDL's
  `set<addr_keyhash>/ oset<credential>` alternation), which accepts mixed lists the Haskell node
  rejects. And enforcing the CDDL's `nonempty`, which rejects an empty `guards` the Haskell node
  accepts.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:391-393`
  ```haskell
        14 ->
          -- plain field - initial accumulator already holds the omit-default
          Just $ decodeAccA acc (guardsDijkstraTxBodyRawL .~) (pure <$> decodeGuards)
  ```
  (compare key 13 immediately above, which does carry `failOnNull … "Collateral Inputs"`), and
  `.../Dijkstra/TxBody.hs:1422-1438`
  ```haskell
  decodeGuards :: Decoder s (OSet (Credential Guard))
  decodeGuards = do
    elementsAreCredentials <- liftST $ newSTRef Nothing
    let
      decodeElement = do
        liftST (readSTRef elementsAreCredentials) >>= \case
          Nothing -> do
            tokenType <- peekTokenType
            liftST . writeSTRef elementsAreCredentials . Just $ case tokenType of
              TypeListLen -> True
              TypeListLen64 -> True
              TypeListLenIndef -> True
              _ -> False
            decodeElement
          Just True -> decCBOR
          Just False -> KeyHashObj <$> decCBOR
    decodeOSet decodeElement
  ```
  The same omission is mirrored in the test annotator,
  `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Binary/Annotator.hs:98-100`.
- **Consequence if wrong**: both directions — rejects an empty `guards` the network accepts, and
  accepts a mixed list the network rejects.
- **Test vector**: the `guards` field value alone.
  - inside, bare key hashes: `d9010281581c` ++ H28 → one `KeyHashObj` guard, **ACCEPTED**
  - inside, credentials: `d90102818200581c` ++ H28 → one `KeyHashObj` guard (via the credential
    form), **ACCEPTED**
  - inside, empty: `d9010280` → **ACCEPTED** in Dijkstra; the same bytes at Conway key 14 are
    **REJECTED** with `"TxBody: 'Required Signer Hashes' must be non-empty when supplied"`
  - outside, mixed (hash first): `d9010282581c` ++ H28 ++ `8200581c` ++ H28 → **REJECTED** (the
    second element is read as a 28-byte string and finds an array)
  - outside, mixed (credential first): `d90102828200581c` ++ H28 ++ `581c` ++ H28 → **REJECTED**
    (the second element is read as a `Credential` and finds a byte string)
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/golden/tx.cbor`

---

### BND-34: Conway removed four `PParamsUpdate` keys, and they now fail as UNKNOWN rather than being ignored
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the PV 9–11 unknown-key error is `(Int,Void) not a valid key:`
- **Deviation**: MUST-INHERIT — the four removed keys are a decode failure in Conway and valid in Babbage
- **Applies to**: Conway (PV 9–11) and Dijkstra (PV 12) `protocol_param_update`
- **Behaviour**: the field table is derived from `eraPParams @era`, taking only the entries whose
  `ppUpdate` is `Just`. Conway drops the decentralisation parameter (12), the extra entropy (13)
  and `minUTxOValue` (15) outright, and gives `ppGovProtocolVersion` `ppUpdate = Nothing`, which
  removes key 14. All four therefore reach the unknown-key branch and are a **decode failure** —
  not a silently ignored field, and not a governance-rule failure. The two engines word it
  differently, and the PV 9–11 wording does *not* name the era type: that path runs
  `updateField k → invalidField k → Invalid k → invalidKey k` at the type `(Int, Void)`
  (`Coders.hs:159-160, 486`; `Plain.hs:95-98`), so the message is
  `DecoderErrorCustom "(Int,Void) not a valid key:" "14"`. The ledger's own golden test asserts
  that string verbatim
  (`eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/Golden.hs:85`). The PV-12 engine
  instead prefixes the Haskell type name. The same four keys are
  perfectly valid in Babbage. Dijkstra extends the table upward with keys 34–48 rather than
  reusing any of the vacated slots.
- **Naive-implementation trap**: Skipping unrecognised keys for forward compatibility — the
  ordinary and usually correct instinct for a sparse map — which accepts a Conway parameter update
  that the Haskell node rejects at deserialisation. Equally: keeping a single key table across
  eras, which accepts key 14 in Conway.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:283-292`
  ```haskell
        updateFieldMap :: IntMap (Field (PParamsUpdate era))
        updateFieldMap =
          IntMap.fromList
            [ (fromIntegral ppuTag, mkField ppEraDecoder ppuLens)
            | PParam {ppEraDecoder, ppUpdate = Just PParamUpdate {ppuTag, ppuLens}} <- eraPParams @era
            ]
  ```
  with the unknown-key fallbacks at `:275-282` (`Nothing -> …` / `invalidField k`) and Conway's
  opt-out at `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:1348-1355`
  (`ppGovProtocolVersion` with `ppUpdate = Nothing`).
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**:
  - inside: `a10000` (key 0, `txFeePerByte = 0`) → **ACCEPTED** in every era
  - outside in Conway: `a10e820a00` (key 14, `protocol_version = [10, 0]`) → **REJECTED**,
    `DecoderErrorCustom "(Int,Void) not a valid key:" "14"` at PV 9–11 and
    `"PParamsUpdate ConwayEra: Unknown field key 14"` at PV 12
  - contrast in Babbage: the identical `a10e820a00` → **ACCEPTED**
  - inside, empty update: `a0` → **ACCEPTED** by the decoder in every era (BND-17); the emptiness
    is rejected later by `ppuWellFormed` (`Conway/PParams.hs:952`)
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/pparams-update.json` (JSON)

---

### BND-35: A full `PParams` is a FLAT POSITIONAL ARRAY of exactly 31 (Conway) or 46 (Dijkstra) elements — not the sparse map its update sibling uses
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — `DecoderErrorSizeMismatch "Record PParams" 30 31`
- **Deviation**: MUST-INHERIT — the positional arity and field order decide which value lands in which parameter
- **Applies to**: `PParams era` wherever it appears (ledger-state queries, genesis, `EnactState`)
- **Behaviour**: `PParamsUpdate` is a sparse map keyed by tag; `PParams` is a positional array in
  `eraPParams` declaration order, with the arity fixed at `length (eraPParams @era)`. The
  positions are **not** the update tags — `protocol_version` sits at position 12 (0-based) in
  Conway, not at tag 14. One element too few or too many is a size mismatch. The array may be
  indefinite at every protocol version (it is a plain `decodeRecordNamed` with the body inside,
  BND-12). Note also that this path uses each field's plain `decCBOR` and **ignores
  `ppEraDecoder`**, so the `ProtVer` here gets only the `[0, 13]` binary-layer bound, not the
  per-era one of BND-15.
- **Naive-implementation trap**: Reusing the update decoder for the full parameter set, or
  assuming the array index equals the update tag. Both produce a structurally valid but
  semantically scrambled parameter set.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:210-218`
  ```haskell
    decCBOR =
      decodeRecordNamed (…) (const (fromIntegral (length (eraPParams @era)))) $
        F.foldlM accum (emptyPParams @era) (eraPParams @era)
      where
        accum acc PParam {ppLens} = set ppLens <$> decCBOR <*> pure acc
  ```
- **Consequence if wrong**: rejects what the network accepts, or applies the wrong value to the
  wrong parameter.
- **Test vector**: Conway `PParams`.
  - inside: `981f` followed by 31 correctly-typed elements → **ACCEPTED**
  - outside: `981e` followed by 30 elements → **REJECTED**,
    `DecoderErrorSizeMismatch "Record PParams" 30 31` — wire length first (BND-12)
  - inside, indefinite: `9f` followed by the same 31 elements and `ff` → **ACCEPTED** at every PV
  - Dijkstra: `982e` (46 elements) inside, `981f` (31) outside
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-api/golden/{conway,dijkstra}/cbor/queryCurrentPParams.cbor`

---

### BND-36: Plutus `Data` constructor tags — index 6 is tag 127, index 7 is tag 1280, index 127 is tag 1400, and the general form is accepted for EVERY index
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the tag gap decides which datum a value is, and so its hash
- **Applies to**: every `Data` value — datums, redeemer data, inline datums — Alonzo onwards, at
  every protocol version (the `Data` codec is `fromPlainDecoder`, so it is version-independent)
- **Behaviour**: the compact tag space has a **gap**. Indices 0..6 use tags 121..127; index 7
  restarts at tag **1280**, not 128; indices 7..127 use tags 1280..1400. Tag 128 and tag 1401 are
  both hard failures. Above index 127 the general form `#6.102([index, args])` is used, and that
  form is **also accepted for indices 0..127** — so `d866820080` and `d87980` are two byte
  strings for the same value, both accepted, and only the second is what the encoder emits. The
  general form's index is read with `decodeWord64`, so it spans `0 .. 2^64-1`; the encoder will
  emit an out-of-range index as a bignum that then fails to decode, which the source calls a
  deliberate "soft failure".
- **Naive-implementation trap**: Computing the index as `tag - 121` for `121 <= tag <= 127` and
  then `tag - 128 + 7` for the second range — off by 1152. Or rejecting the general form for a
  small index because "the compact form is required": nothing requires it, and since `Data` is
  memoised the original bytes are what gets hashed.
- **Evidence**: `plutus-core`'s `PlutusCore/Data.hs:252-259`, read from the vendored checkout at
  `/Users/angerman/Projects/iohk/cardano-ledger/dist-newstyle/src/plutus-3b55de0732f6b166/plutus-core/plutus-core/src/PlutusCore/Data.hs`.
  **Provenance limit — read this before building on BND-36, BND-37 or BND-38.**
  That copy's **file mtime is 2022-11-08**, while the current build resolves `plutus-core`
  **1.65.0.0 / 1.67.0.0** (`/nix/store/*plutus-core-lib-plutus-core-1.6*`), for which no realised
  source tarball exists in the store — only `.drv` files. So the quotes in BND-36, BND-37 and
  BND-38 are from a **2022 copy of the `Data` codec, not from the version this tree builds
  against**. Everything quoted matches that 2022 copy verbatim, and the tag ranges are
  corroborated tag-for-tag by the ledger's own CDDL
  (`eras/conway/impl/cddl/data/conway.cddl:215-344`, plus the 64-byte note at `:350-360`), which
  *is* current — so the accept/reject verdicts are cross-checked against a present-day artefact
  even though the Haskell is not. Smallest closing check: `nix build` the
  `plutus-core-1.6x.0.0.tar.gz` derivation, or read `plutus-core/src/PlutusCore/Data.hs` at the
  pinned plutus tag, and re-confirm `decodeConstr`, `decodeBoundedBytes` and `data Data`'s
  `Map [(Data, Data)]`.
  ```haskell
  decodeConstr :: Decoder s Data
  decodeConstr = CBOR.decodeTag64 >>= \case
    102 -> decodeConstrExtended
    t | 121 <= t && t < 128 ->
           Constr (fromIntegral t - 121) <$> decodeListOf decodeData
    t | 1280 <= t && t < 1401 ->
           Constr ((fromIntegral t - 1280) + 7) <$> decodeListOf decodeData
    t -> fail ("Unrecognized tag " ++ show t)
  ```
  and `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:215-344`,
  which lists `#6.102([uint, [* a0]])` followed by tags `#6.121` … `#6.1400` — exactly 7 + 121 = 128
  compact tags.
- **Consequence if wrong**: accepts what the network rejects, or builds the wrong datum and so the
  wrong datum hash.
- **Test vector**:
  - inside: `d87980` (tag 121, `[]`) → `Constr 0 []`, **ACCEPTED**
  - inside: `d87f80` (tag 127, `[]`) → `Constr 6 []`, **ACCEPTED**
  - outside: `d88080` (tag 128) → **REJECTED**, `"Unrecognized tag 128"`
  - inside: `d9050080` (tag 1280, `[]`) → `Constr 7 []`, **ACCEPTED**
  - inside: `d9057880` (tag 1400, `[]`) → `Constr 127 []`, **ACCEPTED**
  - outside: `d9057980` (tag 1401) → **REJECTED**, `"Unrecognized tag 1401"`
  - inside, general form for a small index: `d866820080` (tag 102, `[0, []]`) → `Constr 0 []`,
    **ACCEPTED** — the same value as `d87980`, different bytes, different hash
  - outside, general form with a wrong arity: `d8668300 80 00` → **REJECTED**,
    `"Expected exactly two elements"`
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/golden/tx.cbor`.
  Note that `Test/Cardano/Ledger/Core/Arbitrary.hs:854-883` generates only non-negative,
  small-index `Constr` values, so the boundaries above are untested on the Haskell side.

---

### BND-37: A Plutus `Data` integer's magnitude is bounded at 2^512 only when the bignum payload is DEFINITE-length
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the 64-byte cap is per chunk, so a chunked bignum of any size must decode
- **Applies to**: every `Data` integer leaf, all eras, every protocol version
- **Behaviour**: `decodeBoundedBytes` caps a definite byte string at 64 bytes, and a bignum
  payload goes through that same function — so a definite bignum holds at most 64 bytes, i.e.
  magnitude below `2^512`. But an **indefinite** bignum payload applies the 64-byte cap **per
  chunk**, with **no limit on the number of chunks**, so an arbitrarily large integer is accepted.
  Separately, the bignum forms are accepted **non-canonically**: `c24100` (tag 2, one zero byte)
  decodes to `I 0` even though the encoder would write `00`, and every value in
  `[-2^64, 2^64-1]` has both a direct and a bignum spelling. There is no minimality check
  anywhere in the `Data` decoder.
- **Naive-implementation trap**: Enforcing a 64-byte cap on the *reassembled* bignum, which
  rejects the chunked form the Haskell node accepts; or rejecting `c24100` as non-minimal.
- **Evidence**: `PlutusCore/Data.hs:203-215, 218-234` (same vendored 2022 copy as BND-36 —
  see the provenance limit stated there)
  ```haskell
  decodeBoundedBigInteger :: Decoder s Integer
      tag <- CBOR.decodeTag
      bs <- CBOR.peekTokenType >>= \case
          CBOR.TypeBytes      -> decodeBoundedBytes
          CBOR.TypeBytesIndef -> BSL.toStrict <$> decodeBoundedBytesIndef
          t                   -> fail ("Bignum must contain a byte string, got: " ++ show t)
      case tag of
          2 -> pure $ CBOR.uintegerFromBytes bs
          3 -> pure $ CBOR.nintegerFromBytes bs
          t -> fail ("Bignum tag must be one of 2 or 3, got: " ++ show t)
  ...
  decodeBoundedBytes =  do
    b <- CBOR.decodeBytes
    unless (BS.length b <= 64) $ fail "ByteString exceeds 64 bytes"
    pure b
  ```
  and the CDDL's own note, `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:350-360`
  ```
  ;  - bytes with a definite-length encoding are limited to size 0..64
  ;  - for bytes with an indefinite-length CBOR encoding, each chunk is
  ;    limited to size 0..64
  ```
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**:
  - inside: `c25840` followed by 64 bytes → an integer just under `2^512`, **ACCEPTED**
  - outside: `c25841` followed by 65 bytes → **REJECTED**, `"ByteString exceeds 64 bytes"`
  - inside, the same 65-byte magnitude chunked: `c25f5840` ++ 64 bytes ++ `41` ++ 1 byte ++ `ff`
    → **ACCEPTED**, an integer at or above `2^512`
  - inside, non-canonical zero: `c24100` → `I 0`, **ACCEPTED** (identical value to `00`)
  - outside, bignum with a non-byte-string payload: `c200` → **REJECTED**,
    `"Bignum must contain a byte string, got: TypeUInt"`
- **Existing golden data**: NONE at the boundary.

---

### BND-38: Plutus `Data` maps KEEP duplicate keys — the one map on the wire that does not deduplicate or reject
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — `Data` maps keep duplicates and wire order, which is what the script sees
- **Applies to**: every `Data` map, all eras, every protocol version
- **Behaviour**: `Data`'s `Map` constructor holds `[(Data, Data)]` — an association list, not a
  `Data.Map`. The decoder appends pairs in wire order and applies no uniqueness check and no
  ordering check. So a `Data` map with two entries under the same key decodes to a two-entry
  value, both entries visible to the script, in wire order. This is the exact opposite of every
  ledger-level map (BND-03, CBOR-04), and it is not version-gated: the `Data` codec is
  `fromPlainDecoder`, so it never sees the protocol version at all.
- **Naive-implementation trap**: Decoding `Data`'s map into a Java `Map` or `TreeMap`. That
  collapses the duplicates, changes the value the script sees, and — because the collapsed value
  re-encodes differently — changes the datum hash if you ever re-encode instead of preserving the
  received bytes.
- **Evidence**: `PlutusCore/Data.hs:244-249` (same vendored 2022 copy as BND-36 — see the
  provenance limit stated there)
  ```haskell
  decodeMap :: Decoder s Data
  decodeMap = CBOR.decodeMapLenOrIndef >>= \case
    Nothing -> Map <$> decodeSequenceLenIndef (flip (:)) [] reverse   decodePair
    Just n  -> Map <$> decodeSequenceLenN     (flip (:)) [] reverse n decodePair
    where
    decodePair = (,) <$> decodeData <*> decodeData
  ```
  with the constructor's list type in the same module's `data Data` declaration.
- **Consequence if wrong**: accepts the right bytes and runs the script against the wrong value.
- **Test vector**:
  - inside: `a10001` (`{0: 1}`) → `Map [(I 0, I 1)]`, **ACCEPTED**
  - inside, duplicate key: `a200010002` (`{0: 1, 0: 2}`) → `Map [(I 0, I 1), (I 0, I 2)]`,
    **ACCEPTED with both entries retained**
  - inside, unordered: `a20100 0001` — i.e. `a2` `01` `00` `00` `01` (`{1: 0, 0: 1}`) →
    **ACCEPTED**, order preserved
  - outside — there is no rejecting input on this axis; the boundary is against the *sibling*
    decoder. The identical duplicate-key bytes `a200010002` read as a ledger `Map Word64 Word64`
    are **REJECTED** at PV 9+ (BND-03) and collapse to `{0: 2}` at PV 2–8. Use the pair as a
    differential test: the same nine bytes must be accepted-with-duplicates inside a datum and
    rejected inside a withdrawal map, in the same transaction.
- **Existing golden data**: NONE.

---

### BND-39: An inline datum's tag 24 is mandatory, its payload must be consumed in full, and there is NO size bound
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the mandatory tag and the full-consumption rule decide whether an inline datum parses
- **Applies to**: `BinaryData` — Babbage+ inline datums and Alonzo+ witness-set datums
- **Behaviour**: `BinaryData` is `#6.24(bytes)` whose payload is validated as a complete `Data`
  item and then **stored as the received bytes**. Three edges:
  1. **Tag 24 is required.** `decodeNestedCborBytes` fails with `DecoderErrorUnknownTag` for any
     other tag and for no tag at all.
  2. **The payload must be exhausted.** Validation goes through `decodeFull'`, so a payload with
     a valid `Data` prefix and trailing bytes is a `DecoderErrorLeftover` — a `Data` decoder that
     simply stops at the end of the first item would accept it.
  3. **There is no length check of any kind**, upper or lower. The empty payload `d81840` is
     rejected only because zero bytes are not a complete `Data` item, not by a size rule.
  The outer `decodeBytes` is definite-only below PV 12 and definite-or-chunked from PV 12.
- **Naive-implementation trap**: Accepting an untagged byte string (the CDDL writes `data` and the
  tag is easy to lose in a generated codec), or validating only that the payload *starts* with a
  well-formed `Data` item.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:220-239`
  ```haskell
  instance Era era => DecCBOR (BinaryData era) where
    decCBOR = do
      bs <- decodeNestedCborBytes
      either fail pure $! makeBinaryData (toShort bs)

  makeBinaryData :: Era era => ShortByteString -> Either String (BinaryData era)
  makeBinaryData sbs = do
    let binaryData = BinaryData sbs
    -- We need to verify that binary data is indeed valid Plutus Data.
    case decodeBinaryData binaryData of
      Left e -> Left $ "Invalid CBOR for Data: " <> show e
      Right _d -> Right binaryData

  decodeBinaryData (BinaryData sbs) = do
    let bs = fromShort sbs
    plutusData <- decodeFull' (eraProtVerLow @era) bs
  ```
  with the mandatory tag at `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding.hs:213-216`
  (`when (t /= 24) $ cborError $ DecoderErrorUnknownTag "decodeNestedCborTag" t`) and the
  full-consumption rule at `:120-127`.
- **Consequence if wrong**: accepts what the network rejects, and stores a datum whose hash the
  rest of the network will not reproduce.
- **Test vector**:
  - inside: `d81841 00` — i.e. `d818` `41` `00` (tag 24, 1-byte payload `00` = `Data (I 0)`) →
    **ACCEPTED**
  - outside, empty payload: `d81840` → **REJECTED**, `"Invalid CBOR for Data: …"` (end of input)
  - outside, trailing bytes in the payload: `d81842 0000` → **REJECTED**,
    `DecoderErrorLeftover`
  - outside, no tag: `4100` → **REJECTED**,
    `DecoderErrorUnknownTag "decodeNestedCborTag"`
  - outside, wrong tag: `d81941 00` — i.e. tag 25 — → **REJECTED**, same error
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/golden/tx.cbor`

---

### BND-40: A redeemer pointer's index is `Word32`, not `Word64`
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — `2^32-1` decodes and `2^32` fails at the token
- **Applies to**: every redeemer, Alonzo onwards, in both the list and the map wire form
- **Behaviour**: `AsIx ix it` is a newtype over `ix`, and every `PlutusPurpose` fixes `ix` to
  `Word32` — Alonzo's four purposes and Conway's six. So a redeemer index of `2^32-1` decodes and
  `2^32` is a token-level failure, in contrast with almost every other "uint" on the wire. The
  purpose tag itself is read with `decodeWord8` and then bounded by era: 0–3 in Alonzo/Babbage,
  0–5 in Conway, 0–6 in Dijkstra. Duplicate pointers are **not** rejected in the map form, even at
  PV 12 (CBOR-62) — the last occurrence wins, which is the opposite of every other Conway-era map.
- **Naive-implementation trap**: Reading the index as a 64-bit integer because the CDDL says
  `uint`; the CDDL for Conway actually says `index : uint .size 4`, which is easy to skim past.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:283-285`
  ```haskell
  newtype AsIx ix it = AsIx {unAsIx :: ix}
    deriving newtype (Eq, Ord, NFData, NoThunks, EncCBOR, DecCBOR, Generic)
  ```
  and `:344-348`
  ```haskell
  data AlonzoPlutusPurpose f era
    = AlonzoSpending !(f Word32 TxIn)
    | AlonzoMinting !(f Word32 PolicyID)
    | AlonzoCertifying !(f Word32 (TxCert era))
    | AlonzoWithdrawing !(f Word32 AccountAddress)
  ```
  with the tag dispatch at `:407-413` and Conway's extension at
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Scripts.hs:292-300`.
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: a redeemer map key (the 2-element `[tag, index]` group).
  - inside: `82001affffffff` (spending purpose, index `4294967295`) → **ACCEPTED**
  - outside: `82001b0000000100000000` (index `4294967296`) → **REJECTED**, `"expected word32"`
  - outside, era tag: `820600` (guarding purpose) → **ACCEPTED** in Dijkstra, **REJECTED** in
    Conway with `"Unexpected tag for ConwayPlutusPurpose: 6"`
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/golden/tx.cbor`

---

### BND-41: BLS keys are FULLY validated at decode (subgroup and infinity); Ed25519 and VRF keys are not validated at all
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — BLS points fail at decode and Ed25519 points do not, and unifying them moves the rejection in both directions
- **Applies to**: the PV-12 `StakePoolParams` BLS key versus every other key type, all eras
- **Behaviour**: the crypto types split into two sharply different groups.
  - **Ed25519 verification keys and signatures, Praos VRF keys and proofs, KES keys and
    signatures**: the decoder checks the **byte length and nothing else**. A 32-byte string that
    is not a curve point decodes into a `VerKeyDSIGN` without complaint; the rejection happens
    inside libsodium at `verifyDSIGN`, i.e. at witness-checking time, with a validation failure
    rather than a decode failure.
  - **BLS12-381 keys and possession proofs**: `rawDecodeFixedSized` calls `blsUncompress`, which
    checks the length, the compression encoding **and subgroup membership**, and then the ledger
    additionally rejects the point at infinity. All of that is a *decode* failure.
  The two groups also report length errors differently: BLS conflates a wrong length with a bad
  encoding (`BLST_BAD_ENCODING`, no numbers), while everything else reports the expected and
  actual byte counts.
- **Naive-implementation trap**: Unifying the key-parsing paths. Validating Ed25519 points at
  decode rejects transactions the Haskell node accepts (and would reject at a different stage);
  *not* validating BLS points at decode accepts a pool registration the Haskell node rejects
  outright.
- **Evidence**: `cardano-crypto-class` at the pin in
  `/Users/angerman/Projects/iohk/cardano-ledger/cabal.project:29-33`, unpacked at
  `/nix/store/yzqj6sgyalax2cph19cz05nzmw5jv7s1-source-repository-package/cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:403-412`
  ```haskell
    rawDecodeFixedSized bs =
      -- Note that this also performs a group membership check.
      -- That is, the deserialised point is in the subgroup of Curve1/Curve2.
      case blsUncompress @curve bs of
        Left err -> failDecodeBLS "VerKeyDSIGN" $ show err
        Right vkPsb ->
          -- Reject the identity (point at infinity) as a verification key
          if blsIsInf @curve vkPsb
            then failDecodeBLS "VerKeyDSIGN" "infinity point"
            else pure (VerKeyBLS12381 vkPsb)
  ```
  versus the length-only path for Ed25519 at
  `.../cardano-crypto-class/src/Cardano/Crypto/PinnedSizedBytes.hs:259-264` (`psbFromByteStringM`
  → `guardFixedSized`, whose message is verbatim
  `"PinnedSizedBytes 32: wrong length, expected 32 bytes but got 33"` —
  `/nix/store/yzqj6sgyalax2cph19cz05nzmw5jv7s1-source-repository-package/cardano-binary/src/Cardano/Binary/FixedSizeCodec.hs:35-48`),
  and the ledger's `BlsKey` **record** at
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:467-470`
  (`:515-519` is its `DecCBOR` instance, not the record).
  Sizes: `VerKeyDSIGN BLS12381MinSig` = 96 bytes (compressed G2), possession proof = 48 (G1).
- **Consequence if wrong**: both directions, one per group.
- **Test vector**:
  - inside, Ed25519: `5820` ++ H32 (32 zero bytes, **not** a valid curve point) → **ACCEPTED** at
    decode; the witness fails later at verification
  - outside, Ed25519: `5821` ++ H32 ++ `00` (33 bytes) → **REJECTED**,
    `"PinnedSizedBytes 32: wrong length, expected 32 bytes but got 33"`
  - outside, BLS: `5860 c0` ++ 95 zero bytes (the canonical compressed point at infinity) →
    **REJECTED**, `"VerKeyDSIGN BLS12381DSIGN: deserialisation failed (infinity point)"` — a
    length-only implementation accepts this
  - outside, BLS: 96 bytes on the curve but in the wrong subgroup → **REJECTED**,
    `"… (BLST_POINT_NOT_IN_GROUP)"`
  - outside, BLS: 95 bytes → **REJECTED**, `"… (BLST_BAD_ENCODING)"` — note this is the **same**
    message as a malformed 96-byte value, with no length numbers
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/golden/tx.cbor`

---

### BND-42: The four `BoundedRatio` flavours have four different lower bounds, and two of them reject zero
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — `PositiveUnitInterval`'s lower bound is `10^-19`, not "just above zero"
- **Deviation**: MUST-INHERIT — the four ranges differ and two of them reject zero, invisibly from the wire bytes
- **Applies to**: every ratio-shaped protocol parameter and pool field, all eras
- **Behaviour**: all four share the tag-30 wire form (CBOR-41) and the integer rules of BND-10,
  but their accepted ranges differ, and the difference is invisible from the wire bytes — it is
  chosen by the field's Haskell type. Zero is legal for two of them and a decode failure for the
  other two.

  | type | accepted range | zero | one | above one |
  |---|---|---|---|---|
  | `UnitInterval` | `[0, 1]` | accepted | accepted | rejected |
  | `PositiveUnitInterval` | `[10^-19, 1]` | **rejected** | accepted | rejected |
  | `NonNegativeInterval` | `[0, 2^64-1]` | accepted | accepted | accepted |
  | `PositiveInterval` | `[10^-19, 2^64-1]` | **rejected** | accepted | accepted |

  Neither "positive" flavour has an *open* lower bound. Both start at
  `positiveIntervalEpsilon = 1 % 10 ^ maxDecimalsWord64 = 10^-19`, so a value that is strictly
  positive but smaller than `10^-19` is rejected — and such values are representable, because a
  `Word64` denominator reaches 1.8 × 10^19. Writing the bound as `(0, 1]` accepts a band of
  roughly `(0, 10^-19)` that the Haskell node rejects.

  `activeSlotCoeff` and Dijkstra's `refScriptCostMultiplier` are the positive flavours;
  `poolPledgeInfluence`, `minFeeRefScriptCostPerByte` and the execution prices are
  `NonNegativeInterval`; pool `margin`, `monetaryExpansion`, `treasuryCut` and every Conway
  voting threshold are `UnitInterval`.
- **Naive-implementation trap**: One "rational in [0,1]" validator for all of them, which accepts
  a zero `activeSlotCoeff` and rejects a `poolPledgeInfluence` above 1. Both are real parameter
  values.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:484-486, 504-506, 530-532, 559-561`
  ```haskell
  instance Bounded (BoundedRatio NonNegativeInterval Word64) where
    minBound = BoundedRatio (0 % 1)
    maxBound = BoundedRatio (maxBound % 1)
  …
  instance Integral a => Bounded (BoundedRatio UnitInterval a) where
    minBound = BoundedRatio (0 % 1)
    maxBound = BoundedRatio (1 % 1)
  …
  instance Bounded (BoundedRatio PositiveUnitInterval Word64) where
    minBound = positiveIntervalEpsilon
    maxBound = BoundedRatio (1 % 1)
  ```
  with `positiveIntervalEpsilon = BoundedRatio (1 % 10 ^ maxDecimalsWord64)` at `:508-510`,
  `maxDecimalsWord64 = 19` at `:210`, and the range test in `fromRatioBoundedRatio` at `:366-379`.
- **Consequence if wrong**: both directions, depending on the field.
- **Test vector**:
  - inside as a `UnitInterval` (pool margin): `d81e820001` (`0/1`) → **ACCEPTED**
  - outside as a `UnitInterval`: `d81e820201` (`2/1`) → **REJECTED**,
    `DecoderErrorCustom "BoundedRatio" "2 % 1"`
  - the same `d81e820201` as a `NonNegativeInterval` (`poolPledgeInfluence`) → **ACCEPTED**
  - the same `d81e820001` as a `PositiveUnitInterval` (`activeSlotCoeff`) → **REJECTED**
  - the epsilon edge, which "(0, 1]" would get wrong: `d81e82011bffffffffffffffff`
    (`1 / (2^64-1)` ≈ 5.4 × 10^-20, strictly positive and below the `10^-19` floor) →
    **ACCEPTED** as a `UnitInterval` (BND-11), **REJECTED** as a `PositiveUnitInterval`
  - inside as a `NonNegativeInterval` at the top: `d81e821bffffffffffffffff01`
    (`(2^64-1)/1`) → **ACCEPTED**; one more (`2^64`) is already rejected by BND-10/BND-11
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/pparams.json` (JSON)

---

### BND-43: From PV 9 a cost-model language key is a `Word8` and ids 4–255 are accepted and stored UNVALIDATED
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — unknown language ids and short parameter lists must both decode and land in the right bucket
- **Applies to**: the `costModels` protocol parameter (update key 18), Conway and Dijkstra
- **Behaviour**: CBOR-47 records that the length checks disappear at PV 9. The shape of the
  leniency matters. From PV 9 the map is decoded at type `Map Word8 [Int64]` and then folded:
  a key that maps to a known `Language` is validated by `mkCostModel` (a failure there is a hard
  decode failure), while **any other key in 4..255 is retained verbatim in an
  `unknownCostModels` side table with no validation at all** — no length rule, no sign rule.
  For known languages the length rule is gone too: a **shorter** list is accepted and the missing
  parameters are filled with `maxBound`, and an **empty** list is accepted. The key is a `Word8`,
  so 256 is a token-level failure. Below PV 9 the same map demands the exact parameter count
  (166 for V1, 175 for V2) and rejects PlutusV3 and above outright.
- **Naive-implementation trap**: Rejecting an unknown language id for forward compatibility (the
  opposite of the sparse-map rule in BND-04 and BND-34, which is what makes this easy to get
  backwards), or rejecting a short parameter list.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:426-440`
  ```haskell
  mkCostModelsLenient :: MonadFail m => Map Word8 [Int64] -> m CostModels
      addRawCostModel langW8 cmIds costModelsM = do
        case mkLanguageEnum (fromIntegral langW8) of
          Just lang ->
            case mkCostModel lang cmIds of
              Right cm -> pure $ CostModels (Map.insert lang cm validCostModels) unknownCostModels
              Left err -> fail $ "CostModel construction failure: " ++ show err
          Nothing -> pure $ CostModels validCostModels (Map.insert langW8 cmIds unknownCostModels)
  ```
  with the version gate at `:311-317` and the pre-PV-9 exact-length rule at `:319-335`.
  The "fill with `maxBound`" behaviour is documented at `:108-113`.
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**:
  - inside at PV 9+: `a118ff80` (key 255, empty list) → **ACCEPTED**, stored unvalidated
  - outside at PV 9+: `a119010080` (key 256) → **REJECTED**, `"expected word8"`
  - the boundary at the fork: `a10080` (PlutusV1 with an empty parameter list) → **ACCEPTED** at
    PV 9+, **REJECTED** at PV 5–8 with
    `"Expected array with 166 entries, but encoded array has 0 entries"`
  - outside at PV 5–8: `a10280` (PlutusV3) → **REJECTED**,
    `"Legacy CostModel decoding is not supported for PlutusV3 language version"`
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/CostModelsSpec.hs:81-89`
  (`genUnderspecifiedCostModelEnc` asserts exactly the short-list acceptance from Conway on)

---

### BND-44: Dijkstra's `AccountBalanceInterval` dispatches on the token type and rejects a pair of nulls
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — `DecoderErrorSizeMismatch "Record AccountBalanceInterval" 3 2`
- **Deviation**: MUST-INHERIT — `[null, null]` must fail and every other combination must decode
- **Applies to**: Dijkstra (PV 12) transaction-body keys 26 and 27
- **Behaviour**: the type has four constructors but only two wire shapes. A bare unsigned integer
  is the exact-balance form; anything else is read as a 2-element array of `null`-optional bounds,
  and which constructor results is decided by *which* of the two is present. Both absent —
  `[null, null]` — is the one combination with no constructor, and it is a decode failure with a
  bespoke message. The two elements are `decodeNullMaybe`, so a bound is either `null` or a bare
  `Coin`; the array-of-0-or-1 form is not accepted here.
- **Naive-implementation trap**: Treating the two bounds as independently optional and producing
  an "unbounded interval" for `[null, null]`, which the Haskell node rejects; or expecting a sum
  tag, since every neighbouring Dijkstra type is a tagged sum.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:668-680`
  ```haskell
  instance Typeable era => DecCBOR (AccountBalanceInterval era) where
    decCBOR =
      peekTokenType >>= \case
        TypeUInt -> AccountBalanceExact <$> decCBOR
        TypeUInt64 -> AccountBalanceExact <$> decCBOR
        _ -> decodeRecordNamed "AccountBalanceInterval" (const 2) $ do
          lower <- decodeNullMaybe decCBOR
          upper <- decodeNullMaybe decCBOR
          case (lower, upper) of
            (Just l, Just u) -> pure $! AccountBalanceBothBounds l u
            (Just l, Nothing) -> pure $! AccountBalanceLowerBound l
            (Nothing, Just u) -> pure $! AccountBalanceUpperBound u
            _ -> cborError $ DecoderErrorCustom "AccountBalanceInterval" "Both interval bounds cannot be nil."
  ```
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**:
  - inside: `00` → `AccountBalanceExact (Coin 0)`, **ACCEPTED**
  - inside: `8200f6` (`[0, null]`) → `AccountBalanceLowerBound`, **ACCEPTED**
  - inside: `82f600` (`[null, 0]`) → `AccountBalanceUpperBound`, **ACCEPTED**
  - outside: `82f6f6` (`[null, null]`) → **REJECTED**,
    `"Both interval bounds cannot be nil."`
  - outside: `830000f6` (a 3-element array) → **REJECTED**,
    `DecoderErrorSizeMismatch "Record AccountBalanceInterval" 3 2` — wire length first (BND-12)
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/golden/tx.cbor`

---

### BND-45: `ChainCode` and `OutputVRF` are UNCONSTRAINED below PV 12, and a bootstrap witness's attributes are unconstrained at every version
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the PV-12 length checks must not be applied retroactively, and the attributes field must stay unchecked
- **Applies to**: `BootstrapWitness` (all eras) and `OutputVRF` inside every block header
- **Behaviour**: CBOR-72 and CBOR-51 each record one half of a shared pattern: PV 12 is the first
  version that *adds* a length check to a field that previously had none. Stated together with
  their edges:
  - `ChainCode` — **any** length accepted at PV 2–11, including empty; exactly 32 required from
    PV 12, with the message carrying no numbers. Below PV 12 a wrong-length chain code does not
    fail; it silently produces a different bootstrap-address root hash, because
    `bootstrapWitKeyHash` hard-codes the Byron 32+32 preimage layout.
  - `OutputVRF` — **any** length accepted at PV 2–11; exactly `sizeOutputVRF` (64 for Praos) from
    PV 12.
  - `bwAttributes` — a bare `ByteArray` with **no** length or structural check at **any** version.
    A megabyte of junk in that slot is a valid bootstrap witness as far as the decoder is
    concerned; only `maxTxSize` bounds it. **Scope of that absence claim**:
    `grep -rn bwAttributes --include=*.hs libs eras` returns exactly five hits — the record field
    (`Keys/Bootstrap.hs:91`), the encoder (`:107`), `Arbitrary`
    (`testlib/Test/Cardano/Ledger/Core/Arbitrary.hs:366-367`) and one test
    (`test/Test/Cardano/Ledger/AddressSpec.hs:70`) — so it is verified **within `libs/` and
    `eras/` of the ledger repository only**. `cardano-ledger-api` consumers were not swept.
- **Naive-implementation trap**: Applying the PV-12 length rules retroactively — which rejects
  historical mainnet blocks during a sync — or validating the attributes field at all.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs:79-92`
  ```haskell
  instance DecCBOR ChainCode where
    decCBOR = do
      chainCode <- decCBOR
      whenDecoderVersionAtLeast (natVersion @12) $ do
        unless (BA.sizeofByteArray chainCode == 32) $
          fail "ChainCode is expected to be 32 bytes in size"
      pure $ ChainCode chainCode

  data BootstrapWitness = BootstrapWitness
    { bwKey :: !(VKey Witness)
    , bwSignature :: !(SignedDSIGN DSIGN (Hash HASH EraIndependentTxBody))
    , bwChainCode :: !ChainCode
    , bwAttributes :: !BA.ByteArray
    }
  ```
  and `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:619-629`
  ```haskell
  instance VRFAlgorithm v => DecCBOR (OutputVRF v) where
    decCBOR = do
      ba <- decCBOR
      whenDecoderVersionAtLeast (natVersion @12) $ do
        let
          len = fromIntegral @Int @Word $ Prim.sizeofByteArray ba
          vrfOutputLen = sizeOutputVRF (Proxy :: Proxy v)
        when (len /= vrfOutputLen) $
          fail $
            "OutputVRF is expected to be " <> show vrfOutputLen <> " bytes, but received " <> show len
      pure $ OutputVRF ba
  ```
- **Consequence if wrong**: rejects what the network accepts (historically), or accepts what it
  rejects (from PV 12).
- **Test vector**: the `chain_code` element of a `BootstrapWitness` (array position 3).
  - inside at every PV: `5820` ++ H32 (32 bytes) → **ACCEPTED**
  - inside at PV 11 / outside at PV 12: `581f` ++ 31 zero bytes → **ACCEPTED** at PV 2–11,
    **REJECTED** at PV 12, `"ChainCode is expected to be 32 bytes in size"`
  - inside at PV 11 / outside at PV 12, empty: `40` → **ACCEPTED** at PV 2–11, **REJECTED** at
    PV 12
  - inside at every PV, attributes (array position 4): `40` (empty) → **ACCEPTED**;
    `590400` ++ 1024 bytes → **ACCEPTED**. There is no outside on this axis — no length is
    rejected at any version.
  - inside at every PV, `OutputVRF`: `5840` ++ 64 bytes → **ACCEPTED**
  - inside at PV 11 / outside at PV 12, `OutputVRF`: `583f` ++ 63 bytes → **ACCEPTED** at
    PV 2–11, **REJECTED** at PV 12,
    `"OutputVRF is expected to be 64 bytes, but received 63"`
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/golden/tx.cbor`

---

### BND-46: The block header's `OCert` is a 4-element GROUP spliced into `BHBody`, so the header's arity is 15 — not a nested array
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — `DecoderErrorSizeMismatch "Record BHBody" 11 15` and `"Record CBORGroup" 3 4`
- **Deviation**: MUST-INHERIT — the spliced group makes the header 15 flat elements; nesting it misaligns every field after it
- **Applies to**: TPraos and Praos block headers, all eras
- **Behaviour**: `OCert` has a `DecCBORGroup` instance of `listLen 4`, and `BHBody` splices that
  group **and** `ProtVer`'s group (`listLen 2`) into its own array rather than nesting them. The
  header body's arity is therefore `9 + 4 + 2 = 15` flat elements, computed at run time by
  `bhBodySize`. A standalone `OCert` — which never appears in a block — *is* a 4-element array,
  labelled `CBORGroup` in its error messages. Both `BHBody` and the outer `BHeaderRaw` use
  `decodeRecordNamed` with the body inside, so both accept indefinite framing at every protocol
  version (BND-12). Field widths inside the group: KES verification key 32 bytes, `ocertN`
  `Word64`, `KESPeriod` a `Word` (64-bit in practice), signature 64 bytes. The signable preimage
  is a raw 48-byte concatenation — 32-byte key, then counter and period as big-endian `Word64` —
  and is not CBOR at all.
- **Naive-implementation trap**: Reading the operational certificate as one nested array element,
  which makes the header arity 11 and misaligns every field after it. The mirror trap is
  hard-requiring `0x8f` for the header body and so rejecting the legal indefinite form.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:193-221`
  ```haskell
  instance Crypto c => DecCBOR (BHBody c) where
    decCBOR = decodeRecordNamed "BHBody" bhBodySize $ do
      …
      bheaderOCert <- decCBORGroup
      bprotver <- decCBORGroup
      …
        bhBodySize body = 9 + listLenInt (Just $ bheaderOCert body) + listLenInt (Just $ bprotver body)
  ```
  and `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/TPraos/OCert.hs:108-128`
  ```haskell
  instance Crypto c => EncCBORGroup (OCert c) where
    encCBORGroup = encodeOCertFields
    listLen _ = 4

  instance Crypto c => DecCBORGroup (OCert c) where
    decCBORGroup = decodeOCertFields
  …
  decodeOCertFields =
    OCert
      <$> decodeFixedSized
      <*> decCBOR
      <*> (KESPeriod <$> decCBOR)
      <*> decodeFixedSized
  ```
  with the 48-byte signable preimage at `OCert.hs:141-151`.
- **Consequence if wrong**: every block fails to parse, or parses into the wrong fields.
- **Test vector**: the header body array header alone.
  - inside: `8f` followed by 15 correctly-typed elements → **ACCEPTED**
  - inside, indefinite: `9f` followed by the same 15 elements and `ff` → **ACCEPTED** at every PV
  - outside: `8b` followed by 11 elements, with the operational certificate written as one nested
    `84 …` array → **REJECTED**, `DecoderErrorSizeMismatch "Record BHBody" 11 15` — wire length
    first (BND-12)
  - standalone `OCert` (not reachable from a block): `84 5820`++H32 ++ `00` `00` `5840`++64 bytes
    → **ACCEPTED**; the same with `83` → **REJECTED**,
    `DecoderErrorSizeMismatch "Record CBORGroup" 3 4`
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/test-suite/golden/block.cbor`

---

### BND-47: `EpochInterval` is `Word32` while `EpochNo` and `SlotNo` are `Word64` — the three epoch/slot scalars do NOT share a width
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the `dRepActivity` vectors use key 32 (`1820`), not key 26 (`181a`), and the cardano-slotting provenance caveat is settled against the pinned 0.2.1.0 source
- **Deviation**: MUST-INHERIT — a 64-bit reader for `EpochInterval` over-accepts by 2^32 on a governance proposal
- **Applies to**: `poolRetireMaxEpoch` (update key 7, all eras) and Conway's
  `committeeMaxTermLength` (28), `govActionLifetime` (29) and `dRepActivity` (32)
- **Behaviour**: the three types are neighbours in `Cardano.Slotting.Slot`, are used side by side,
  and the CDDL writes all of them as `uint` — but `EpochInterval` is half the width of the other
  two, so it **rejects everything at or above 2^32** while the identical payload in an `EpochNo`
  or `SlotNo` field decodes cleanly. The two 64-bit types also reach `Word64` by *different*
  routes, so neither is evidence about the third:
  - `SlotNo` — `fromPlainDecoder Serialise.decode`, the `serialise` package's `Word64` codec,
    bypassing the ledger's own `DecCBOR Word64` and all of its version gating;
  - `EpochNo` — a standalone newtype-deriving onto the ledger's `DecCBOR Word64`;
  - `EpochInterval` — a standalone newtype-deriving onto `DecCBOR Word32` → `decodeWord32`.

  All three are unsigned, reject major type 1 and bignums, accept non-minimal heads, and are
  version-independent. `EpochInterval` is reachable from a transaction body in Conway and
  Dijkstra through tx-body key 20 → `OSet ProposalProcedure` → `pProcGovAction` →
  `GovAction/ParameterChange` → `PParamsUpdate`, so this is a transaction-level boundary, not a
  ledger-state one.
- **Naive-implementation trap**: Grouping the three under one "epoch or slot number" reader. A
  64-bit reader for `EpochInterval` **over-accepts by a factor of 2^32**: it admits a governance
  proposal whose `dRepActivity` is 2^32, which the Haskell node rejects at deserialisation. The
  divergence is silent — the transaction parses, validates and is forwarded.
- **Evidence**: the exact pin. `cabal.project:29-33` resolves cardano-base at tag `242f1ebde40b…`,
  unpacked in the nix store, so the declarations below are **cardano-slotting 0.2.1.0** — the
  version this ledger checkout actually builds against:
  `/nix/store/yzqj6sgyalax2cph19cz05nzmw5jv7s1-source-repository-package/cardano-slotting/src/Cardano/Slotting/Slot.hs:118-121, 128-133`
  ```haskell
  newtype EpochNo = EpochNo {unEpochNo :: Word64}
    deriving stock (Eq, Ord, Generic)
    deriving (Show) via Quiet EpochNo
    deriving newtype (Enum, Serialise, ToCBOR, FromCBOR, NoThunks, ToJSON, FromJSON, NFData)
  ...
  newtype EpochInterval = EpochInterval
    { unEpochInterval :: Word32
    }
  ```
  with the ledger's derivings at
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:659, 669`
  (`deriving instance DecCBOR EpochNo` / `deriving instance DecCBOR EpochInterval`) landing on
  `:166-167`
  ```haskell
  instance DecCBOR Word32 where
    decCBOR = decodeWord32
  ```
  The update tags are at `eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:416`
  (`ppUpdate = Just $ PParamUpdate 7 ppuEMaxL`) and
  `eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:1300, 1309, 1336` (28, 29, 32); the
  reachability chain is `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:864-872`
  (`ParameterChange … !(PParamsUpdate era) …`) and `:538` (`pProcGovAction :: !(GovAction era)`).
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: a `PParamsUpdate` carrying only `poolRetireMaxEpoch` (key 7).
  - inside: `a1071affffffff` (`{7: 4294967295}`) → `EpochInterval 4294967295`, **ACCEPTED**
  - outside: `a1071b0000000100000000` (`{7: 4294967296}`) → **REJECTED**, `"expected word32"`
  - inside, non-minimal: `a1071a00000000` (`{7: 0}` in a full-width head) → **ACCEPTED**
  - inside, Conway `dRepActivity`: `a118201affffffff` (`{32: 4294967295}`) → **ACCEPTED**;
    outside: `a118201b0000000100000000` → **REJECTED**, `"expected word32"`.
    Key 32 encodes as `1820`; `181a` is key **26**, `ppDRepVotingThresholds`, whose value is a
    10-element array (`Conway/PParams.hs:1282`, `:522`) — so `a1181a1affffffff` is a rejection at
    every version, for a reason that has nothing to do with this boundary
  - the contrast that exposes the trap: the identical eight payload bytes
    `1b0000000100000000` (2^32) as a `SlotNo` in tx-body key 3 (`ttl`) → **ACCEPTED**. Legal in
    one field, fatal in the other.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/pparams-update.json` (JSON, ordinary values only)

---

### BND-48: The POPULATED indefinite sparse map is a separate code path in both engines, and is accepted at every version
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, from the review's Gaps — deviation label assigned by the applier to keep the counts equal, not by the deviation pass; BND-51 and BND-52 were read back on 2026-09-07 and both genuinely flip acceptance, the other eight are decoder acceptance-set findings graded on their face (`reviews/review-18-decoder-boundaries.md`, gap 1)
- **Deviation**: MUST-INHERIT — a populated `bf … ff` body must decode, and must carry the same duplicate and required-field rules as the definite form
- **Applies to**: every sparse-map type — `TxBody`, `TxWits`, Babbage+ `TxOut`, `PParamsUpdate`,
  Alonzo aux data — all eras
- **Behaviour**: BND-17 shows that the *empty* indefinite map `bfff` is accepted wherever `a0` is.
  The populated form is the part that actually exercises different code. `decodeSparse` reads
  `decodeMapLenOrIndef` and then branches to **two different loops**: `getSparseBlock` counts down
  a known length, `getSparseBlockIndef` loops until a break token. The PV-12 engine has the same
  split, with `indefLoop` as the second half. The duplicate-key check and the required-field check
  live *inside* those loops and *after* them respectively, so both are reached on both paths — a
  populated `bf … ff` transaction body decodes to exactly the same value as the definite `a4 …`
  spelling, at every protocol version, and fails on a duplicate key in exactly the same way.
  Nothing about the indefinite form relaxes either rule.
- **Naive-implementation trap**: Implementing the definite branch and treating `bf` as "a map whose
  length I could not read" — the natural shape of a generated decoder, which either rejects the
  form or reads a length of `-1`. The subtler version implements both loops but hangs the
  required-field check off the definite one only, so `bf ff` as a Shelley body is accepted where
  `a0` is rejected.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:544-559`
  (quoted in BND-17), whose two branches are `getSparseBlock` and `getSparseBlockIndef` at
  `.../Coders.hs:585-593`, and the PV-12 engine's `indefLoop` at
  `.../Decoding/Decoder.hs:1258-1265`.
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**: a Shelley transaction body. `IN` = `81825820` ++ H32 ++ `00` (untagged — BND-04).
  - inside, definite: `a4` `00` IN `01` `80` `02` `00` `03` `00` → **ACCEPTED**
  - inside, indefinite, the same four fields: `bf` `00` IN `01` `80` `02` `00` `03` `00` `ff` →
    the **same** body, **ACCEPTED** at every PV
  - outside, indefinite with a duplicate key:
    `bf` `00` IN `1800` IN `01` `80` `02` `00` `03` `00` `ff` → **REJECTED** with the same
    duplicate-key failure the definite form gives (BND-04) — the rule is not relaxed by the framing
  - outside, indefinite and missing a required key: `bfff` as a Shelley `TxBody` → **REJECTED**
    (BND-17); the identical `bfff` as an `AlonzoTxWits` → **ACCEPTED**
- **Existing golden data**: NONE — `eras/*/impl/golden/tx.cbor` uses definite framing throughout.

---

### BND-49: From PV 12 every byte string may be CHUNKED, and every length rule measures the CONCATENATION — except Plutus `Data`'s, which measures each chunk
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, from the review's Gaps — deviation label assigned by the applier to keep the counts equal, not by the deviation pass; BND-51 and BND-52 were read back on 2026-09-07 and both genuinely flip acceptance, the other eight are decoder acceptance-set findings graded on their face (`reviews/review-18-decoder-boundaries.md`, gap 2)
- **Deviation**: MUST-INHERIT — the chunked form flips from rejected to accepted at PV 12, and every downstream length rule is applied after concatenation
- **Applies to**: every byte-string-valued field from PV 12 — `AssetName`, withdrawal keys, all
  hashes, `ChainCode`, `OutputVRF`, `bwAttributes`; and Plutus `Data` bytes at every version
- **Behaviour**: CBOR-30 gives the version flip; the consequence for the *length* rules is what
  matters and is stated nowhere. `decodeBytes` is `decodeBytesDefinite` below PV 12 and
  `decodeBytesDefOrIndef` from PV 12, which concatenates the chunks before returning. Every
  ledger-side length rule then runs on the concatenation and never on a chunk: `AssetName`'s
  `> 32` (BND-23), `PinnedSizedBytes`' exact length (BND-41), `ChainCode`'s 32 and `OutputVRF`'s
  64 (BND-45), `AccountAddress`' 29 (BND-20). A chunked value therefore has *no* extra allowance
  and *no* extra restriction: it is exactly the definite form with different framing, and two
  spellings of one value are a duplicate (BND-21).
  The single exception is Plutus `Data`, whose `decodeBoundedBytes` caps **each chunk** at 64
  bytes with no limit on the number of chunks (BND-37) — a different function, in a different
  package, reached through `fromPlainDecoder` and so not version-gated at all. That is the one
  place where chunking changes what is accepted rather than only how it is written.
- **Naive-implementation trap**: Measuring the first chunk, or the largest chunk, or the sum of the
  chunk *headers*; or, in the other direction, carrying Plutus `Data`'s per-chunk rule over to the
  ledger fields, which lets a 33-byte `AssetName` through as long as no single chunk exceeds 32.
  Accepting the chunked form below PV 12 is the third variant, and it is the one a decoder written
  against the current CDDL will do by default.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:358-363`
  ```haskell
  decodeBytes =
    ifDecoderVersionAtLeast
      (natVersion @12)
      decodeBytesDefOrIndef
      decodeBytesDefinite
  ```
  with the chunk concatenation at `:1593-1602`, and the length rule it feeds at
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:126-135`
  (quoted in BND-23). Contrast `decodeBoundedBytes` in the Plutus `Data` codec (BND-37).
- **Consequence if wrong**: both directions — rejects a legal chunked value from PV 12, or accepts
  an over-length one because the cap was applied per chunk.
- **Test vector**: an `AssetName`, written out in full so it can be used as bytes.
  - inside, definite, exactly 32: `5820` ++ H32 → **ACCEPTED** at every PV
  - inside at PV 12, the same 32 bytes chunked 16 + 16 (34 bytes on the wire):
    `5f50101010101010101010101010101010105011111111111111111111111111111111ff`
    → **ACCEPTED**, a 32-byte `AssetName`
  - outside at PV 12, 33 bytes chunked 16 + 17 (37 bytes on the wire):
    `5f5010101010101010101010101010101010511111111111111111111111111111111111ff`
    → **REJECTED**, `"asset name exceeds 32 bytes:"` — the cap saw 33, not 16 and 17
  - outside at PV 11: either chunked string → **REJECTED**, and for a different reason —
    `decodeBytesDefinite` refuses the indefinite form at the token, before any length is measured
- **Existing golden data**: NONE — no golden file uses the chunked form.

---

### BND-50: The tag-30 body accepts INDEFINITE framing and any arity, failing a wrong arity with `SizeMismatch "Rational"` in the OPPOSITE argument order from a record
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, from the review's Gaps — deviation label assigned by the applier to keep the counts equal, not by the deviation pass; BND-51 and BND-52 were read back on 2026-09-07 and both genuinely flip acceptance, the other eight are decoder acceptance-set findings graded on their face (`reviews/review-18-decoder-boundaries.md`, gap 3)
- **Deviation**: MUST-INHERIT — the indefinite form of a ratio must decode at every version
- **Applies to**: every tag-30 `BoundedRatio` field, all eras, in both the pre-PV-12 and the PV-12
  codec
- **Behaviour**: CBOR-41 gives the mandatory tag 30 and BND-10 the two integer regimes. Neither
  says what the *array* after the tag may look like. Below PV 12 the body is
  `decodeCollectionWithLen decodeListLenOrIndef decodeInteger`, so the indefinite form `d81e9f…ff`
  is accepted; from PV 12 it is `decodeList (decCBOR @Word64)`, which also accepts the indefinite
  form. There is no version at which a ratio must be written `82`.
  A wrong arity is caught after the elements are read, with `DecoderErrorSizeMismatch "Rational"`
  — and here the arguments are **expected first, actual second** (`2 3` for a 3-element array),
  because `matchSize` is called directly with the constant rather than through
  `decodeRecordNamedT`. That is the opposite of the record order in BND-12, on a type that sits
  right next to the records in the same transaction.
- **Naive-implementation trap**: Matching the literal three bytes `d8 1e 82` after seeing a ratio
  field, which is what the CDDL's `#6.30([int, int])` invites and what every hand-written reader
  does. It rejects the legal indefinite spelling.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:155-166`
  ```haskell
  decodeRationalWithTag = do
    assertTag 30
    (n, values) <- decodeCollectionWithLen decodeListLenOrIndef decodeInteger
    case values of
      [n', d'] -> …
      _ -> cborError $ DecoderErrorSizeMismatch "Rational" 2 n
  ```
  and the PV-12 shape, `decodeIntegralRational`, at
  `.../Binary/Decoding/DecCBOR.hs:263-273`.
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**: a pool `margin` (`UnitInterval`).
  - inside, definite: `d81e820102` → `1 % 2`, **ACCEPTED** (BND-30)
  - inside, indefinite: `d81e9f0102ff` → the **same** `1 % 2`, **ACCEPTED** at every PV, in both
    codecs
  - outside, arity 3: `d81e83010203` → **REJECTED**,
    `DecoderErrorSizeMismatch "Rational" 2 3` — expected first, actual second, unlike the records
    of BND-12
- **Existing golden data**: NONE.

---

### BND-51: A zero denominator is rejected BEFORE the range test, with its own message
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, from the review's Gaps — deviation label assigned by the applier to keep the counts equal, not by the deviation pass; BND-51 and BND-52 were read back on 2026-09-07 and both genuinely flip acceptance, the other eight are decoder acceptance-set findings graded on their face (`reviews/review-18-decoder-boundaries.md`, gap 4)
- **Deviation**: MUST-INHERIT — `d = 0` must fail, and it fails before any bound is applied
- **Applies to**: every `BoundedRatio` field of every flavour, all eras, both codecs
- **Behaviour**: the summary table asserts `BoundedRatio | Empty | R (d = 0)` and BND-42 gives the
  four ranges, but no vector pins the ordering. `n % d` in Haskell raises on a zero denominator, so
  both codecs reject `d = 0` at the point of constructing the `Rational`, **before** `boundRational`
  and therefore before any flavour-specific bound is consulted. Two consequences. First, the
  message is `"Denominator cannot be zero"`, not the `DecoderErrorCustom "BoundedRatio" "<value>"`
  that a range failure produces — a differential harness matching text must keep them apart.
  Second, the verdict is the same for every flavour and every protocol version: `0/0`, `1/0` and
  `2^64-1 / 0` all fail identically, and none of them is a range failure even though `0/0` looks
  like one.
- **Naive-implementation trap**: Normalising `n/0` to infinity, or to zero, and then range-checking
  it — which turns a decode failure into an accepted `UnitInterval` of 0 or a rule-level rejection
  much later. Equally: reporting a zero denominator through the range-failure path, which is the
  right verdict with the wrong error.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:155-166`
  (the `n % d` construction inside `decodeRationalWithTag`) and the range test one step later, in
  `boundRational` → `fromRationalBoundedRatio`
  (`/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:349-361`,
  quoted in BND-11).
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: a pool `margin` (`UnitInterval`).
  - outside, zero denominator: `d81e820100` (`1/0`) → **REJECTED**, `"Denominator cannot be zero"`
  - outside, zero over zero: `d81e820000` (`0/0`) → **REJECTED**, the **same** message — not a
    range failure
  - contrast, a range failure on the same type: `d81e820201` (`2/1`) → **REJECTED**,
    `DecoderErrorCustom "BoundedRatio" "2 % 1"` (BND-42) — a different string, a different stage
  - inside: `d81e820001` (`0/1`) → **ACCEPTED** as a `UnitInterval`
- **Existing golden data**: NONE.

---

### BND-52: `Maybe` has a THIRD "too many elements" message, reachable only below PV 2
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps — deviation label assigned by the applier to keep the counts equal, not by the deviation pass; BND-51 and BND-52 were read back on 2026-09-07 and both genuinely flip acceptance, the other eight are decoder acceptance-set findings graded on their face (`reviews/review-18-decoder-boundaries.md`, gap 5)
- **Deviation**: MUST-INHERIT — below PV 2 the lazy `Maybe` decoder rejects the indefinite form that PV 2 onwards accepts
- **Applies to**: lazy `Maybe` fields at decoder versions 0 and 1 (the Byron protocol versions)
- **Behaviour**: BND-19 lists two failure strings for arity ≥ 2, one for length-style framing and
  one for break-style. There is a third. `decodeMaybe` — unlike `decodeStrictMaybe`, which is
  `decodeMaybeVarLen` at every version — falls back to `decodeMaybeExactLen` below PV 2. That
  variant reads `decodeListLen`, not `decodeListLenOrIndef`, so it **rejects the indefinite form
  outright**, and its over-arity message is `"too many elements while decoding Maybe."` — note
  "while", where the PV 2+ message says "in length-style". Three strings on one axis, and the
  boundary between them is a decoder version, not a framing choice.
- **Naive-implementation trap**: Any differential harness that matches error text and assumes the
  two strings of BND-19 are exhaustive. The accept/reject verdict also moves: `9f01ff` is a legal
  `Just` from PV 2 and a token-level failure below it.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:572-582`
  ```haskell
  decodeMaybeExactLen decodeValue = do
    n <- decodeListLen
    case n of
      0 -> pure Nothing
      1 -> Just <$!> decodeValue
      _ -> fail "too many elements while decoding Maybe."
  ```
  reached through `decodeMaybe`'s `ifDecoderVersionAtLeast (natVersion @2)` gate, versus
  `decodeMaybeVarLen` at `:584-601` (quoted in BND-19).
- **Consequence if wrong**: the wrong error surface, and — for the indefinite form — the wrong
  verdict below PV 2.
- **Test vector**: a lazy `Maybe` field at PV 0/1.
  - inside: `80` → `Nothing`, **ACCEPTED**; `8101` → `Just 1`, **ACCEPTED**
  - outside: `820102` → **REJECTED**, `"too many elements while decoding Maybe."`
  - outside, indefinite: `9f01ff` → **REJECTED** at the token — `decodeListLen` does not accept the
    indefinite header
  - the same two inputs at PV 2+: `820102` → `"too many elements in length-style decoding of
    Maybe."` and `9f01ff` → **ACCEPTED** (BND-19)
- **Existing golden data**: NONE.

---

### BND-53: `Map` decoders never call `allowTag`, so a tagged map is a failure at EVERY version — including PV 12
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, from the review's Gaps — deviation label assigned by the applier to keep the counts equal, not by the deviation pass; BND-51 and BND-52 were read back on 2026-09-07 and both genuinely flip acceptance, the other eight are decoder acceptance-set findings graded on their face (`reviews/review-18-decoder-boundaries.md`, gap 6)
- **Deviation**: MUST-INHERIT — the set tag is legal in front of a set from PV 9 and never legal in front of a map
- **Applies to**: every `Map`-shaped field — withdrawals, `MultiAsset`, voting procedures,
  `CostModels`, redeemer maps — all eras, all versions
- **Behaviour**: sets acquired `allowTag setTag` at PV 9 and accept the tag in three head widths
  (BND-06). Maps never acquired it. `decodeMap` and `decodeMapByKey` go straight to
  `decodeMapLenOrIndef` at every version, so a leading tag 258 in front of a map is a decode
  failure from PV 0 through PV 13 — the tag token is simply not a map header. The asymmetry is
  invisible from the CDDL, which writes both containers without a tag and leaves the tag to prose,
  and it is the reverse of the shape of BND-06: there the question was *which spellings of the tag*
  a set accepts, here the answer is that a map accepts none of them.
- **Naive-implementation trap**: Treating tag 258 as "the Cardano collection tag" and either
  accepting it in front of any collection, or emitting it in front of a map on re-encode. The first
  accepts bytes the Haskell node rejects at every version; the second produces bytes no Haskell
  node will read back.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:805-819`
  (`decodeMap` / `decodeMapByKey`, with no `allowTag` on any branch), contrasted with the set path's
  `allowTag setTag` inside `decodeSetLikeEnforceNoDuplicates` at `:1073-1074`.
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: any map-shaped field — a `Withdrawals` value or an empty `CostModels`.
  - inside: `a0` → the empty map, **ACCEPTED** at every PV
  - outside: `d90102a0` (tag 258 then the same empty map) → **REJECTED** at **every** PV,
    including PV 12, at `decodeMapLenOrIndef` on a tag token
  - contrast, the identical shape as a set: `d9010280` → **ACCEPTED** from PV 9 (BND-06), rejected
    at PV 2–8 (BND-03) and required at PV 0/1 (BND-54)
- **Existing golden data**: NONE.

---

### BND-54: Below PV 2 the set tag is MANDATORY — the third regime, and the mirror of the PV 2–8 prohibition
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps — deviation label assigned by the applier to keep the counts equal, not by the deviation pass; BND-51 and BND-52 were read back on 2026-09-07 and both genuinely flip acceptance, the other eight are decoder acceptance-set findings graded on their face (`reviews/review-18-decoder-boundaries.md`, gap 7)
- **Deviation**: MUST-INHERIT — each of the three regimes rejects a spelling the others accept
- **Applies to**: every `Set`-shaped field at decoder versions 0 and 1 (the Byron protocol versions)
- **Behaviour**: CBOR-02 names three set regimes and BND-03 and BND-05 pin the two upper ones. The
  lowest one has an edge of its own, and it points the other way. `decodeSetSkel` — the `< 2`
  branch of `decodeSet` — begins with `decodeSetTag`, which **fails if the tag is absent**, with
  `DecoderErrorUnknownTag "Set"`. So the tag is:
  - **required** at PV 0/1 (here),
  - **forbidden** at PV 2–8 (BND-03, BND-05),
  - **optional** from PV 9 (BND-06).
  Only the top regime accepts both spellings; each of the lower two rejects exactly the spelling
  the other requires. A single "sets are tagged" or "sets are untagged" rule is wrong at one of
  the two lower regimes whichever way it is chosen.
- **Naive-implementation trap**: Deriving the tag rule from mainnet traffic — which is all PV 2 and
  above — and applying it to a Byron-era replay, or vice versa. The failure is a decode failure on
  historical data during a sync, not a subtle divergence.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:896-899`
  ```haskell
  decodeSetTag = do
    t <- decodeTag
    unless (t == setTag) $ cborError $ DecoderErrorUnknownTag "Set" (fromIntegral t)
  ```
  reached only through `decodeSet`'s `< 2` branch at `:942-951` (quoted in BND-03), whose
  order enforcement is BND-05's subject.
- **Consequence if wrong**: rejects what the network accepts, on historical data.
- **Test vector**: `Set Word64` at PV 0/1.
  - inside: `d9010282` ++ `01` ++ `02` → `{1,2}`, **ACCEPTED** — tagged and ascending, the only
    shape this regime takes
  - outside, untagged: `820102` → **REJECTED**, `DecoderErrorUnknownTag "Set"`
  - outside, tagged but descending: `d9010282` ++ `02` ++ `01` → **REJECTED**,
    `DecoderErrorCanonicityViolation "Set"` (BND-05)
  - the inversion: at PV 2–8 the verdicts on the first two lines swap — `820102` is the accepted
    form and `d9010282 01 02` is the rejected one (BND-03)
- **Existing golden data**: NONE.

---

### BND-55: Sparse-map keys, sum tags and `KESPeriod` are `Word` — the platform word, not a fixed 64-bit type
- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-07, from the review's Gaps — deviation label assigned by the applier to keep the counts equal, not by the deviation pass; BND-51 and BND-52 were read back on 2026-09-07 and both genuinely flip acceptance, the other eight are decoder acceptance-set findings graded on their face (`reviews/review-18-decoder-boundaries.md`, gap 8)
- **Deviation**: MUST-INHERIT — on every supported target the range is `0 .. 2^64-1`, which is what an implementation must match
- **Applies to**: sparse-map field keys (BND-04), sum constructor tags (BND-26) and `KESPeriod`
  (`libs/cardano-protocol/src/Cardano/Protocol/TPraos/OCert.hs:80`)
- **Behaviour**: this file states every numeric width exactly, and these three are the one place
  where the width is a property of the *build* rather than of the type. They are declared `Word`,
  which is GHC's platform word: 64 bits on every target the node is built for, and 32 bits on a
  hypothetical 32-bit build. The rest of the catalogue therefore says `0 .. 2^64-1` for all three,
  which is correct for every node in existence — but the source does not say `Word64`, and a reader
  checking the declaration will not find one. Nothing else on the wire is `Word`: every other
  numeric field names its width (`Word8`, `Word16`, `Word32`, `Word64`, `Int64`).
  For a JVM implementation the distinction is void — a `long` is always 64 bits — and no
  conformance decision turns on it. It is recorded so that "the width table says `Word`" is not
  mistaken for an unstated bound.
- **Naive-implementation trap**: None that is reachable. The only way to get this wrong is to read
  `Word` as `Word32` and bound sparse-map keys at `2^32-1`, which would reject a syntactically
  valid (and always-rejected-anyway) unknown key at the wrong stage and with the wrong error.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:564-571`
  (`tag <- decodeWord`, quoted in BND-04),
  `.../Decoding/Decoder.hs:660-665` (`decodeWord >>= decoder`, quoted in BND-26) and
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/TPraos/OCert.hs:80`
  (`KESPeriod` over `Word`).
- **Consequence if wrong**: none on any supported target; a wrong error stage on a 32-bit one.
- **Test vector**: a sparse-map field key at the top of the range.
  - inside the token, outside the key table: `1bffffffffffffffff` as a transaction-body field key
    → a **valid `Word` token** that then fails as an *unknown* key (BND-04) — not a token failure
  - on a 32-bit build the same bytes would fail one stage earlier, at the token. No mainnet build
    makes that case reachable, and no vector can distinguish the two on a 64-bit node.
- **Existing golden data**: NONE.

---

### BND-56: UNVERIFIED — whether the PV-9+ redeemer MAP key is a spliced `CBORGroup` or a nested 2-element array
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, from the review's Gaps — deviation label assigned by the applier to keep the counts equal, not by the deviation pass; BND-51 and BND-52 were read back on 2026-09-07 and both genuinely flip acceptance, the other eight are decoder acceptance-set findings graded on their face (`reviews/review-18-decoder-boundaries.md`, gap 9) — **the question is raised, not answered**
- **Deviation**: MUST-INHERIT — whichever shape it is, it decides whether a PV-9+ witness set parses
- **Applies to**: the `Redeemers` map form, PV 9 onwards (Conway and Dijkstra)
- **Behaviour**: BND-40 gives the redeemer pointer's `Word32` index bound and writes its vector as
  `82 00 1affffffff` — a 2-element array `[purpose tag, index]`. That framing is certainly right
  for the **list** form, which is an array of 4-element entries. Whether the **map** form's *key*
  is the same nested 2-element array, or the purpose group spliced into the key position the way
  `OCert` is spliced into `BHBody` (BND-46), was **not established by this pass or by the review**.
  The two shapes are one CBOR nesting level apart, so a decoder that guesses wrong fails on every
  PV-9+ transaction carrying a redeemer — the failure is total, not subtle, which is the one
  mercy here.
  **This bullet is UNVERIFIED.** CBOR-61 documents the list → map switch at PV 9 and the list
  form's removal at PV 12, and is the place the shape should be cross-checked; it was not read
  during this pass.
- **Naive-implementation trap**: Reusing BND-40's list-form vector as a map key without checking
  the nesting, which is exactly what the finding as written invites.
- **Evidence**: BND-40's own evidence covers the *index type* only —
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:283-285`
  and `:344-348`. No evidence has been read for the map key's framing. The smallest closing check
  is to read `DecCBOR (Redeemers era)` in
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs` alongside CBOR-61, and to decode one
  redeemer map out of `eras/conway/impl/golden/tx.cbor` with
  `python3 conformance/tools/cbor_inspect.py`, which reports nesting directly.
- **Consequence if wrong**: rejects what the network accepts — every PV-9+ transaction with a
  redeemer.
- **Test vector**: **none is given, deliberately.** `82001affffffff` is correct as a *list-form*
  redeemer entry's purpose group (BND-40) and must not be copied into a map-key position until the
  check above is done. The `Word32` boundary itself — `1affffffff` accepted, `1b0000000100000000`
  rejected with `"expected word32"` — holds in either shape and is the part of BND-40 that is safe
  to build on.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/tx.cbor`
  (contains a redeemer map; decoding it is the check).

---

### BND-57: The `null` convention and the array convention each REJECT what the other requires, and the choice is fixed per field
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, from the review's Gaps — deviation label assigned by the applier to keep the counts equal, not by the deviation pass; BND-51 and BND-52 were read back on 2026-09-07 and both genuinely flip acceptance, the other eight are decoder acceptance-set findings graded on their face (`reviews/review-18-decoder-boundaries.md`, gap 10)
- **Deviation**: MUST-INHERIT — each site accepts exactly one spelling of "absent", and accepting both is over-permissive everywhere
- **Applies to**: every optional field on the wire, all eras
- **Behaviour**: CBOR-43 and CBOR-91 record that Cardano uses two conventions for "absent" and that
  which one applies is decided per site. What neither states — and what no vector in this file
  pins — is that the two are **mutually exclusive at every site**, not alternatives:
  - a `null`-convention site reads `decodeNullMaybe`, which peeks for `TypeNull`, takes `f6` as
    absent, and otherwise decodes the value directly. It does **not** accept `80` or `81 x`: an
    array token falls through to the value decoder and fails there. Dijkstra's
    `AccountBalanceInterval` bounds (BND-44) and `MaxPledgeLeverage` (CBOR-91) are such sites.
  - an array-convention site reads `decodeMaybeVarLen`, which requires a list header. It does
    **not** accept `f6`: a null token is not a list header and fails at `decodeListLenOrIndef`.
    Every `StrictMaybe` field encoded per CBOR-43 is such a site (BND-19).
  So the four combinations are two acceptances and two rejections, and the deciding factor is
  invisible in the bytes — it is the field's Haskell type. There is no field at which both
  spellings decode.
- **Naive-implementation trap**: A single `Optional<T>` reader that accepts `f6`, `80` and `81 x`
  wherever an optional appears — the obvious consolidation, and silently over-permissive at
  **every** optional field on the wire. It accepts two spellings per site where the Haskell node
  accepts one, so it never rejects a valid transaction and never reports a difference: the
  divergence only shows up when a peer sends the other spelling and the two nodes disagree about
  whether the block is valid.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:668-680`
  (the `decodeNullMaybe` pair, quoted in BND-44) versus
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:584-601`
  (`decodeMaybeVarLen`, quoted in BND-19). `decodeNullMaybe` itself is in the same module; it
  peeks `TypeNull` and never reads a list header.
- **Consequence if wrong**: accepts what the network rejects, at every optional field at once.
- **Test vector**: the same two byte strings at one site of each kind — this is the pair the axis
  needs and neither BND-19 nor BND-44 gives.
  - `f6` at a `null`-convention site — the lower bound inside a Dijkstra
    `AccountBalanceInterval`, i.e. `82f600` → **ACCEPTED**, `AccountBalanceUpperBound` (BND-44)
  - `f6` at an array-convention site — a bare `f6` as a `StrictMaybe Coin` (Alonzo tx-body key 17,
    `total_collateral`) → **REJECTED** at `decodeListLenOrIndef`, which finds a null token
  - `80` at the array-convention site → **ACCEPTED**, `SNothing` (BND-19)
  - `80` at the `null`-convention site — `8280f6`, i.e. an empty array in the lower-bound slot →
    **REJECTED**: `decodeNullMaybe` sees a non-null token and hands `80` to `decCBOR @Coin`,
    which fails
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/golden/tx.cbor`
  (the `null` convention) and `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/golden/tx.cbor`
  (the array convention).

---

## Edges checked and found already documented

These were worked through on the same axes and are already answered in the existing catalogue;
they are listed so the coverage map below is honest about what was examined.

| Edge | Answer | Existing id |
|---|---|---|
| 23 vs 24 elements flipping definite/indefinite framing on the encoder | encoder-side threshold | CBOR-01 |
| Set encoding regimes and the forbidden middle-regime tag 258 | three regimes | CBOR-02 |
| Map duplicate handling at PV 2 and PV 9 | first/last/reject | CBOR-04 |
| Empty transaction-body field, Conway+ | rejected (see BND-18 for the exceptions) | CBOR-09 |
| Treasury donation `0` | rejected | CBOR-10 |
| Sparse-map duplicate and unknown keys | rejected, per-era error text | CBOR-12, CBOR-89 |
| Aux-data segment duplicate/unsorted index | raises | CBOR-17, CBOR-18 |
| Indefinite bytes/text accepted only from PV 12 | version-gated | CBOR-30 |
| Metadata 64-byte value limits, active from PV 3 | version-gated | CBOR-31 |
| Metadatum bignum rejection and the `-2^64 .. 2^64-1` range | rejected | CBOR-32 |
| `[coin, {}]` normalising away | accepted pre-PV 12 | CBOR-34 |
| MultiAsset zero quantities | pruned then rejected | CBOR-35, FEE-53 |
| `isMultiAssetSmallEnough` (`44n + 28p <= 65535`) | 1488/1489 boundary | FEE-09 |
| Mint quantity bounded to `Int64` | rejected outside | CBOR-36 |
| `AssetName` 32-byte bound | rejected above (see BND-23 for empty) | CBOR-37 |
| Address trailing garbage, pre-Babbage | cropped | CBOR-38 |
| `Ptr` overflow normalisation and non-minimal 7-bit varints | normalised / accepted | CBOR-39, CBOR-40, CBOR-87 |
| `UnitInterval` always tagged 30 | required at every PV | CBOR-41 |
| `allowTag` vs `assertTag` on a wrong tag | fails / fails | CBOR-42 |
| `StrictMaybe` array vs `null` convention | per-site, and mutually exclusive at each site (BND-57) | CBOR-43 |
| PV-12 indefinite relaxation for `RecD` types | version-gated (see BND-12 for the third group) | CBOR-44 |
| `Url`/`DnsName` 64 → 128 at PV 9 | version-gated (see BND-16 for the edges) | CBOR-46 |
| `CostModels` length checks disappearing at PV 9 | lenient from PV 9 | CBOR-47 |
| `ExUnits` `Int64` cap | rejected above (see BND-28 for the token half) | CBOR-48 |
| Leftover bytes after `decodeFull` | rejected | CBOR-49 |
| `decodeVector` DoS chunking | chunked; no wire users | CBOR-50 |
| `OutputVRF` length check from PV 12 | version-gated | CBOR-51 |
| Redeemers list → map at PV 9, list forbidden at PV 12 | version-gated | CBOR-61 |
| Redeemers map duplicate keys | accepted even at PV 12 | CBOR-62 |
| Witness-set empty and duplicate rules per key | per-key, version-gated | CBOR-65, CBOR-84 |
| Aux-data three wire shapes and the mandatory tag 259 | shape-dispatched | CBOR-66, CBOR-88 |
| `guardPlutus` per-language minimum PV | version-gated at the *script* sites, not at the `Language` token (BND-14) | CBOR-70 |
| `BootstrapWitness` chain code exactly 32 bytes from PV 12 | version-gated | CBOR-72 |
| Duplicate delegation certificates | accepted to Babbage, rejected from Conway | CBOR-76 |
| Babbage `TxOut` two wire shapes | shape-dispatched | CBOR-80 |
| Alonzo..Conway tx array of 4, decoder also accepts 3 | both | CBOR-82 |
| `StakePoolParams` BLS peek at PV 12 | peeked (see BND-27 for the third arity) | CBOR-83 |
| `MaxPledgeLeverage` `null` convention | `null`, not array | CBOR-91 |
| Indefinite metadatum chunks must be definite | rejected | CBOR-92 |
| Plutus `Data` 64-byte re-encode chunking | encoder-side | CBOR-93 |
| Pool metadata hash length | unbounded on decode; `<= 32` from PV 4.1 | ADR-30 |
| Byron `Address'` canonicity as a hash preimage | canonical (see BND-02 for the wire path) | ADR-17 |

---

## Integral widths on the wire, in one place

Every numeric field's accepted range, gathered because the individual findings above each cover
one and a Java implementation needs the whole set at once. All of these accept a non-minimal head
(BND-01); none of them accept a bignum unless the row says so.

| Field | Haskell type | Accepted range | Finding |
|---|---|---|---|
| `Coin` (fee, deposits, `TxOut` ada, withdrawal amounts) | `Integer`, decoded as `Word64` | `0 .. 2^64-1` | BND-08 |
| `DeltaCoin` (MIR stake-address amounts) | `Integer` | unbounded, **bignums and negatives accepted** | BND-09 |
| mint quantity | `Integer`, bounded | `-2^63 .. 2^63-1`, major type 0/1 only | CBOR-36 |
| `ExUnits` mem / steps | `Natural`, decoded as `Word64` | `0 .. 2^63-1` | BND-28 |
| `TxIx`, `CertIx` | `Word16` | `0 .. 65535` | BND-13 |
| `Port` | `Word16` | `0 .. 65535` | — |
| redeemer `AsIx` index | `Word32` | `0 .. 2^32-1` | BND-40 |
| `GovActionIx` | `Word16` | `0 .. 65535` | — |
| `EpochInterval` (`poolRetireMaxEpoch`, `committeeMaxTermLength`, `govActionLifetime`, `dRepActivity`) | `Word32` | `0 .. 2^32-1` — **not 64-bit** | BND-47 |
| `EpochNo` | `Word64`, via the ledger's `DecCBOR Word64` | `0 .. 2^64-1` | BND-47 |
| `SlotNo` (`ttl`, `invalid_before`) | `Word64`, via the `serialise` package | `0 .. 2^64-1`, never version-gated | BND-47 |
| `maxBlockBodySize`, `maxTxSize`, `maxValueSize` | `Word32` | `0 .. 2^32-1` | — |
| `maxBlockHeaderSize`, `stakePoolTargetNum`, `collateralPercentage`, `maxCollateralInputs`, `committeeMinSize` | `Word16` | `0 .. 65535` | — |
| `ProtVer` major | `Version` (`Word32` inside) | `0 .. min(13, eraProtVerHigh + 1)` | BND-15 |
| `ProtVer` minor | `Word32` | `0 .. 2^32-1` | BND-15 |
| `Network` | `Word8`, then a table | `0 .. 1` | BND-14 |
| `Vote` | `Int`, then a range test | `0 .. 2` | BND-14 |
| `Language` | `Int`, then a range test | `0 .. 3` at **every** PV; `guardPlutus` gates only at the Alonzo aux-data script sites | BND-14 |
| cost-model language key | `Word8` | `0 .. 255`, ids 4–255 unvalidated from PV 9 | BND-43 |
| cost-model parameter | `Int64` | `-2^63 .. 2^63-1`, no sign check | BND-43 |
| `RequireMOf` threshold | `Int` | `-2^63 .. 2^63-1`; `m <= 0` is vacuously true | SCR-49 |
| sparse-map field key | `Word` | `0 .. 2^64-1`, then per-era table lookup | BND-04 |
| sum constructor tag | `Word` | `0 .. 2^64-1`, then per-type table lookup | BND-26 |
| array / map length | `Int` via `Word64` | `0 .. 2^63-1` | BND-07 |
| `BoundedRatio` numerator, denominator | `Integer` ≤ PV 11, `Word64` from PV 12 | see the finding | BND-10, BND-11 |
| `refScriptCostStride` (Dijkstra) | `NonZero Word32` | `1 .. 2^32-1` | — |

`EpochInterval`, `EpochNo` and `SlotNo` come from `cardano-slotting`, which is not vendored in
the ledger repository — but the exact pin *is* on this machine. `cabal.project:29-33` points at
cardano-base tag `242f1ebde40b…`, unpacked in the nix store, and that copy is **cardano-slotting
0.2.1.0**: the version this checkout builds against, not an approximation of it.

**`SlotNo` is verified from the pinned source**,
`/nix/store/yzqj6sgyalax2cph19cz05nzmw5jv7s1-source-repository-package/cardano-slotting/src/Cardano/Slotting/Slot.hs:38-41`
(cardano-slotting 0.2.1.0):
```haskell
newtype SlotNo = SlotNo {unSlotNo :: Word64}
  deriving stock (Eq, Ord, Generic)
  deriving (Show) via Quiet SlotNo
  deriving newtype (Enum, Bounded, Num, NFData, Serialise, NoThunks, ToJSON, FromJSON)
```
The `deriving newtype … Serialise` is the load-bearing clause. The ledger's instance is
`/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:651-653`
```haskell
instance DecCBOR SlotNo where
  decCBOR = fromPlainDecoder Serialise.decode
```
so the slot decoder *is* the `Serialise Word64` codec. Three consequences for transaction-body
key 3 (`ttl` / `invalid_hereafter`) and key 8 (`invalid_before`) in every era:
- unsigned 64-bit — a CBOR negative (major type 1) is rejected, and so is anything above 2^64-1;
- **non-canonical encodings are accepted** — an over-long uint for a small slot decodes fine,
  the same trap as `TxIx` (BND-13);
- **no version gating whatsoever** — it bypasses the ledger's own `DecCBOR Word64` and the
  `ifDecoderVersionAtLeast` machinery entirely, so the behaviour is byte-for-byte identical from
  Shelley to Dijkstra while its neighbours in the same map are version-gated. This is the
  mechanism CBOR-58 describes; the point here is that `ttl` is one of its users.
`Bounded` is likewise newtype-derived, so `maxBound = 2^64-1` — the value Shelley uses as its
in-memory default `ttl` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxBody.hs:192`,
`stbrTtl = SlotNo maxBound`), which is never wire-visible because key 3 is required (CBOR-08).
Test vector: `1bffffffffffffffff` as a `ttl` → **ACCEPTED** at every PV;
`c249010000000000000000` (2^64 as a bignum) → **REJECTED**; `20` (= -1) → **REJECTED**;
`1b0000000000000001` (slot 1 in a full-width head) → **ACCEPTED**.

`EpochNo` and `EpochInterval` have also been read from the same pinned file —
`Slot.hs:118-121` (`Word64`) and `:128-133` (**`Word32`**), decoded by the standalone derivings at
`DecCBOR.hs:659` and `:669`. The width difference between them is the trap and is written up
separately as **BND-47**; the short version is that grouping the three epoch/slot scalars under
one 64-bit reader over-accepts `EpochInterval` by a factor of 2^32. All three declarations are
read from cardano-slotting 0.2.1.0, so there is no version caveat left on any of them. (For the
record, an older 0.1.0.1 copy at
`/Users/angerman/Projects/iohk/foliage/_cache/cardano-slotting/0.1.0.1/src/Cardano/Slotting/Slot.hs`
has **no `EpochInterval` at all**, so it is not evidence about this type either way.) The CDDL
agrees (`eras/conway/impl/cddl/data/conway.cddl:694`, `epoch_interval = uint .size 4`).

---

## Summary

Wire types against the edges examined. **A** = accepted, **R** = rejected, **V** = version-dependent
(the finding says at which version), **n/a** = the edge does not exist for this type, blank = not
examined in this pass.

| Wire type | Empty | Boundary count | Extreme int | Duplicate | Order | Non-canonical head | Indefinite framing | Nesting | Text/bytes |
|---|---|---|---|---|---|---|---|---|---|
| `TxIn` | n/a | R (arity ≠ 2) | V (`TxIx` ≤ 65535, BND-13) | n/a | n/a | A (BND-01) | A at every PV (BND-12) | n/a | R (`TxId` ≠ 32 B) |
| `TxOut` (Shelley) | n/a | R (arity ≠ 2) | A (`Coin` ≤ 2^64−1, BND-08) | n/a | n/a | A | A at every PV (BND-12) | n/a | see `Addr` |
| `TxOut` (Babbage+) | A (empty sparse map → CBOR-80) | | | R (dup key) | n/a | A | V (PV 12, CBOR-89) | | |
| `Addr` (Shelley shape) | R | R (short/long) | n/a | n/a | n/a | n/a (raw bytes) | n/a | n/a | R on bad header |
| `Addr` (Byron shape) | R | R | n/a | n/a | n/a | **R for `AddrType` (BND-02)**, A for the outer array | R (`decodeListLen`) | n/a | R (CRC) |
| `AccountAddress` | R | R at 28/30 B (BND-20) | n/a | n/a | n/a | n/a | n/a | n/a | R on bad header |
| `Coin` | n/a | n/a | R above 2^64−1, R bignum (BND-08) | n/a | n/a | A | n/a | n/a | n/a |
| `DeltaCoin` (MIR) | n/a | n/a | **A bignum, A negative (BND-09)** | n/a | n/a | A | n/a | n/a | n/a |
| `MaryValue` | V (empty MA map: A ≤ PV 11, R PV 12, BND-22) | R (`44n+28p > 65535`, FEE-09) | R bignum; A ≤ 2^64−1 | R (map dup) | A any | A | A (`TypeListLenIndef`) | n/a | n/a |
| `AssetName` | **A (BND-23)** | A at 32 B, R at 33 | n/a | n/a | n/a | A | V (chunked from PV 12; cap measures the concatenation, BND-49) | n/a | A any bytes |
| `Withdrawals` | V (R when explicit in Conway+, BND-18) | n/a | A (`Coin`) | V (R from PV 9; **chunked-key dup from PV 12, BND-21**) | A any | A | A | n/a | R (key ≠ 29 B) |
| `Set` (generic) | A unless a non-empty wrapper is used (BND-29) | n/a | n/a | V (R from PV 9; **BND-03**) | A from PV 2 (BND-05) | A (tag width, BND-06); **tag required < PV 2, forbidden PV 2–8, optional PV 9+ (BND-54)** | A from PV 2 | n/a | n/a |
| `Map` (generic) | A | n/a | n/a | V (R from PV 9, CBOR-04; **BND-03**) | A from PV 2 | A; **tag 258 never allowed, at any PV (BND-53)** | A from PV 2 | none (BND-25) | n/a |
| Sparse map (`TxBody`) | R (required fields, BND-17) | n/a | Key is `Word` (BND-04) | **R, incl. non-minimal key (BND-04)** | A any | A | A | n/a | n/a |
| Sparse map (`TxWits`, `PParamsUpdate`) | **A (BND-17)** | n/a | Key is `Word` | R | A any | A | A | n/a | n/a |
| `StrictMaybe` (array form) | A (`80`); **R for `f6` — the `null` convention is a different site (BND-57)** | R at arity ≥ 2 (BND-19); a third message < PV 2 (BND-52) | n/a | n/a | n/a | A | A at every PV (BND-19) | n/a | n/a |
| `BoundedRatio` | R (`d = 0`) | R outside `[lo, hi]` **after reduction (BND-11)** | **V: `Integer`+bignum ≤ PV 11, `Word64` PV 12 (BND-10)** | n/a | n/a | A | A | n/a | n/a |
| `ProtVer` | n/a | R (arity ≠ 2) | **R above `min(13, eraHigh+1)` (BND-15)** | n/a | n/a | A | A at every PV (BND-12) | n/a | n/a |
| `ExUnits` | n/a | R (arity ≠ 2) | R above 2^63−1, R negative (BND-28) | n/a | n/a | A | V (PV 12, BND-28) | n/a | n/a |
| `Network` | n/a | R at 2 (BND-14) | R at 256 | n/a | n/a | A | n/a | n/a | n/a |
| `Vote` | n/a | R at 3, R at −1 (BND-14) | R bignum | n/a | n/a | A | n/a | n/a | n/a |
| `Language` | n/a | R at 4 (BND-14) | R negative | n/a | n/a | A | n/a | n/a | n/a |
| `Url` / `DnsName` | A (empty text) | V (64 ≤ PV 8, 128 ≥ PV 9, BND-16) | n/a | n/a | n/a | A | V (chunked from PV 12) | n/a | **R invalid UTF-8 (BND-16)** |
| `PoolMetadata` | A (empty hash) | A any hash length on decode (ADR-30) | n/a | n/a | n/a | A | A at every PV (BND-12) | n/a | see `Url` |
| `StakePoolParams` | A (empty owners, empty relays) | **3 arities at PV 12 (BND-27)** | A (`Coin`) | V (owners dup R from PV 9) | A any | A | A at every PV (BND-12) | n/a | n/a |
| `StakePoolRelay` | n/a | R (arity ≠ tag's) | R (`Port` > 65535) | n/a | n/a | A | A (`decodeRecordSum`) | n/a | **R (IPv4 ≠ 4 B, IPv6 ≠ 16 B) (BND-24)** |
| Sum types (`Credential`, `DRep`, `GovAction`, certificates) | n/a | R on arity mismatch, **after fields (BND-26)** | Tag is `Word` (BND-26) | n/a | n/a | **A, incl. the tag (BND-26)** | A at every PV | n/a | n/a |
| `Timelock` / `MultiSig` | A (`RequireAllOf []`) | A (`RequireMOf n` with `n < 0` or `n > len`, SCR-49) | R above `Int` range | n/a | A any | A | A | **none (BND-25)** | n/a |
| `Metadatum` | A (empty map/list/bytes/text) | V (64-byte value limit from PV 3, CBOR-31) | R bignum, A `-2^64 .. 2^64-1` (CBOR-32) | A (preserved, CBOR-33) | A (preserved) | A | A | **none (BND-25)** | R invalid UTF-8 |
| Plutus `Data` | A (`[]`, `{}`, `h''`) | **R at tag 128 and 1401 (BND-36)** | **V: definite bignum ≤ 2^512, chunked unbounded (BND-37)** | **A, both retained (BND-38)** | A (preserved) | A (incl. tag 102 for small indices, BND-36) | A everywhere | **none (BND-25)** | R text; bytes ≤ 64 B per chunk |
| `BinaryData` (inline datum) | R (empty payload) | n/a | n/a | n/a | n/a | A | V (outer bytes, PV 12) | none | **R untagged, R trailing bytes (BND-39)** |
| `Redeemers` | V (R from PV 9, list form R at PV 12, CBOR-61) | **R at index 2^32 (BND-40)** | R above `Word32` | **A, last wins even at PV 12 (CBOR-62)** | A (preserved) | A | A | n/a | n/a |
| `Voter` | n/a | **R at tag 5 with a bespoke message, R ≥ 6 (BND-31)** | n/a | n/a | n/a | A | A at every PV | n/a | R (payload ≠ 28 B; it is a BARE hash) |
| `VotingProcedures` | V (outer R by the field guard; **inner map R at every PV**) | n/a | n/a | R (outer and inner, PV 9+) | A any | A | A | n/a | n/a |
| `ProposalProcedure` | n/a | R (arity ≠ 4) | A (deposit 0 accepted at decode) | R (in its `OSet`) | **preserved, not enforced (BND-32)** | A | V (PV 12) | n/a | n/a |
| `OSet` (`certs`, `proposals`) | A by the type, R by the field guard (BND-18) | n/a | n/a | **R at every version, ungated (BND-32)** | **preserved, NOT enforced (BND-32)** | A | A | n/a | n/a |
| Dijkstra `guards` | **A — CDDL says non-empty (BND-33)** | n/a | n/a | R (OSet) | preserved | A | A | n/a | **first element fixes the element type (BND-33)** |
| `AccountBalanceInterval` | n/a | R (arity ≠ 2) | A (`Coin`) | n/a | n/a | A | A | n/a | **R for `[null, null]` (BND-44)** |
| `PParamsUpdate` | **A (BND-17)** | n/a | per-field: `Word16`/`Word32`/`Word64`/tag-30 | R (dup key) | A any | A | A | n/a | n/a |
| `PParams` (full) | n/a | **R unless exactly 31 / 46 elements (BND-35)** | as above | n/a | n/a | A | A at every PV | n/a | n/a |
| Removed PParams keys 12–15 | n/a | n/a | n/a | n/a | n/a | n/a | n/a | n/a | **R as UNKNOWN in Conway+ (BND-34)** |
| `CostModels` | A (`{}` and `[]` from PV 9) | V (exact length ≤ PV 8, any length from PV 9, BND-43) | **A ids 4–255 unvalidated; R at 256 (BND-43)** | R (PV 9+) | A any | A | A | n/a | n/a |
| `BoundedRatio` family | R (`d = 0`) | **four different lower bounds; two reject 0 (BND-42)** | V (BND-10, BND-11) | n/a | n/a | A | A | n/a | n/a |
| Ed25519 / VRF / KES keys | R (empty) | R (any wrong length) | n/a | n/a | n/a | A | V (chunked from PV 12) | n/a | **A for an invalid curve point (BND-41)** |
| BLS key (PV 12) | R | R (any wrong length) | n/a | n/a | n/a | A | V (chunked) | n/a | **R for infinity and wrong subgroup (BND-41)** |
| `ChainCode` / `OutputVRF` | V (**A any length ≤ PV 11**, BND-45) | V (exact from PV 12) | n/a | n/a | n/a | A | V (PV 12) | n/a | as left |
| `BootstrapWitness` attributes | A | **A at any length, no check ever (BND-45)** | n/a | n/a | n/a | A | V (PV 12) | n/a | A any bytes |
| `Block` / block header | n/a | **R unless `BHBody` arity is 15 (BND-46)** | `KESPeriod` is `Word`, `ocertN` `Word64` | n/a | n/a | A | **A at every PV (BND-12)** | n/a | n/a |
| `SlotNo` / `EpochNo` / `EpochInterval` | n/a | **R at 2^32 for `EpochInterval` only (BND-47)** | R negative, R bignum | n/a | n/a | A | n/a | n/a | n/a |
| Any collection header | n/a | **R at length ≥ 2^63 (BND-07)** | n/a | n/a | n/a | A | n/a | n/a | n/a |

Blank cells are edges this pass did not reach. The remaining gaps worth a pass of their own:
the ledger-state-only governance containers (`EnactState`, `RatifyState`, `DRepPulsingState`,
`PulsingSnapshot`), which are bare `RecD` records and therefore **reject** indefinite framing at
every version — the opposite of the tx-level types — and the node-to-client query wire, which
is out of scope here. Two facts in this file are transcribed from sources not present as current
`.hs` on this machine, and each is bounded where it appears:
- `cborg-0.2.10.0`'s token readers, taken from its hyperlinked Haddock in the nix store. The
  absence claim in BND-25 therefore covers `Codec.CBOR.Read` only, not `Codec.CBOR.Decoding`,
  `Codec.CBOR.Term` or `Codec.CBOR.Magic`.
- the `plutus-core` `Data` codec (BND-36, BND-37, BND-38), taken from a vendored checkout under
  `dist-newstyle/` whose **file mtime is 2022-11-08**, while this tree builds against
  `plutus-core` 1.65.0.0 / 1.67.0.0. Corroborated tag-for-tag against the ledger's own — current —
  CDDL, but the Haskell quoted is the 2022 copy.
