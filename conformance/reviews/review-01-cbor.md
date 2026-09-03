# Adversarial review — `01-cbor-serialisation.md`

Reviewed against:
- `<L>` = `/Users/angerman/Projects/iohk/cardano-ledger` @ `a8202cd7f36e7be1029a581c21c75ed85ecabc55` (verified with `git rev-parse HEAD`)
- `<C>` = `/Users/angerman/Projects/iohk/ouroboros-consensus` @ `0ce94ef215312633d44d049ea1a7e30eb4b3deb6` (verified)

Every `file:line` below was read at those commits. Hashes marked "computed" were produced with
Python `hashlib.blake2b(digest_size=32|28)` and cross-checked against one known value
(`blake2b224(0x01 || 4d01000033222220051200120011)` = `67f33146…8656`, the well-known PlutusV1
always-succeeds hash).

**Structural note.** The brief says the catalogue holds 87 findings (`CBOR-01..CBOR-87`). The file
contains **78** (`grep -c '^### CBOR-'` = 78, IDs `CBOR-01..CBOR-78`, no gaps). Everything below
covers those 78.

## Verdict summary

| Category | Count | IDs |
|---|---|---|
| Total reviewed | 78 | CBOR-01 .. CBOR-78 |
| CONFIRMED | 53 | 02, 06–14, 16–23, 25–27, 29, 31–33, 35–39, 42, 46–49, 51, 52, 54–56, 59–63, 66, 67, 69–71, 75, 77 |
| CORRECTED | 20 | 01, 04, 05, 15, 24, 28, 30, 34, 40, 41, 43, 44, 50, 53, 57, 58, 64, 65, 72, 76 |
| REFUTED | 1 | 45 |
| UNVERIFIABLE | 1 | 74 (out of scope; exploitability not checkable from CBOR code) |
| DUPLICATE | 3 | 03 (→01/02), 73 (→32), 78 (→02/04) |

Severity re-grades and vector fixes are listed separately; a CONFIRMED finding may still appear
there.

The three corrections that matter most, in order: **CBOR-41** (tag 30 is *always* present on every
`UnitInterval`/`NonNegativeInterval` on the wire — Shelley included), **CBOR-44** (half of the
"PV-12 indefinite relaxation" list already accepted indefinite arrays at every version, so the
proposed vector is not discriminating; the list also omits real PV-12 sites), and the **Babbage+
TxOut two-shape gap** (encoder emits the legacy 2/3-element *array* whenever there is no inline
datum/script — absent from the catalogue entirely).

---

## Corrections

### CBOR-01 — threshold applies without a version gate to `Seq`/`StrictSeq`; lists at PV<2 are always indefinite
- Catalogue: "Applies to: all eras ≥ Shelley (PV ≥ 2), every `Set`, `Map`, `Seq`, `StrictSeq`, `[a]`, `VMap`"; rationale "24+ needs a 2-byte head so indefinite is one byte cheaper".
- Actual: `encodeSeq`/`encodeStrictSeq` call `variableListLenEncoding` with **no** `ifEncodingVersionAtLeast` — the 23-threshold applies at every version including 0/1 (`<L>/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:513-519`). `encodeList` at PV<2 is **always** indefinite (`encodeFoldableAsIndefLenList`, `Encoder.hs:499-508`). `Set`/`Map`/`VMap` are the only ones gated at PV 2 (`Encoder.hs:402-407, 417-423, 479-491`). Rationale: for 24..255 elements definite (`98 nn`) and indefinite (`9f … ff`) are both 2 bytes; the saving only starts at 256 (`99 nn nn` vs 2 bytes). The source comment (`Encoder.hs:440-441`) says "less bytes", not "one byte cheaper".
- Replacement for "Applies to": `Set`, `Map`, `VMap`: PV ≥ 2 (PV<2 = definite always). `Seq`, `StrictSeq`: **all** versions, no gate. `[a]`: PV ≥ 2; at PV<2 always indefinite.`

### CBOR-04 — `VMap` has no PV<2 regime
- Catalogue: "Applies to: every `Map`/`VMap`/`IntMap` field" with the PV<2 `decodeMapSkel` regime.
- Actual: `decodeVMap` is `decodeMapLikeEnforceNoDuplicates` unconditionally — haddock: "Unlike `decodeMap` it does not behave differently for version prior to 2" (`<L>/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:869-884`). So a `VMap` **rejects duplicates at every version** and never runs the strictly-increasing check. `IntMap` does follow the three regimes (`Decoder.hs:848-866`).
- Replacement bullet: `- **PV < 2** (Map/IntMap only; VMap always uses the PV≥9 rule): decodeMapSkel …`

### CBOR-05 — wrong cross-reference; vector prose is self-contradictory
- Catalogue: "The ledger never sorts by encoded bytes anywhere except one place (see CBOR-33)". CBOR-33 is Metadatum; the shortlex sort is `encodeLangViews` = **CBOR-26** (`<L>/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:578-586`).
- Replacement: `(see CBOR-26)`.
- Vector text "Ledger order: `0x0000` then `0xff`? No — … so ledger emits `0x0000` first" says "No" and then agrees. `AssetName` is a newtype over `ShortByteString` (`<L>/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:108`); `MultiAsset` encodes through `encodeMap`/`Map.foldMapWithKey`. Replace with the concrete bytes in "Vector quality" below.

### CBOR-15 — the "correct almost everywhere else" claim is inverted; the vector is non-discriminating by its own admission
- Catalogue: "Threading the *current* `ProtVer` … That is correct almost everywhere else but wrong here."
- Actual: the Haskell node uses `eraProtVerLow` for **every** block and tx codec: `encodeShelleyBlock = toEraCBOR @era`, `decodeShelleyBlock = eraDecoder @era` (`<C>/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Block.hs:320, 327-329`); mempool `FromCBOR (GenTx …)` uses `eraDecoder @era` (`…/Ledger/Mempool.hs:262-265`); `toEraCBOR`/`eraDecoder` are `toPlainEncoding (eraProtVerLow @era)` / `toPlainDecoder Nothing (eraProtVerLow @era)` (`<L>/libs/cardano-ledger-core/src/Cardano/Ledger/Core/Era.hs:233, 260`); MemoBytes construction uses it too (CBOR-22). The only codec that reads the *current* PV is `getLanguageView` (`Alonzo/PParams.hs:576`, `version = pvMajor (pp ^. ppProtocolVersionL)`), and it makes no byte difference. There is **no** `natVersion @10`/`@11`/`@13` gate in any encoder or decoder (`grep -rn 'natVersion @10\|@11\|@13' libs/*/src eras/*/impl/src` hits only rule code: `Conway/Era.hs:263-284`, `Rules/HardFork.hs:75-77`, `Rules/Deleg.hs:291`, `Babbage/Rules/Utxo.hs:225`, `Alonzo/Rules/Utxow.hs:296`, `Conway/TxInfo.hs:521`, `Conway/PParams.hs:953`).
- Replacement for the trap bullet: `Threading the current ProtVer into any block/tx codec. The Haskell node never does this: consensus and the ledger encode and decode blocks, headers, transactions and MemoBytes at eraProtVerLow @era (Block.hs:320,327; Mempool.hs:262; Core/Era.hs:233,260). Within an era the codec version is a constant.`
- Severity: see re-grades (no observable effect exists today).

### CBOR-24 — "always included even when empty" needs the actual bytes
- Catalogue says the redeemers' original bytes are always included but not what they are when the witness set carried no key 5.
- Actual: the missing-key default is `emptyRedeemers = Redeemers mempty` (`<L>/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:230-233`), and the `Redeemers` pattern builds it with `mkMemoizedEra @era` (`TxWits.hs:214`), i.e. re-encoded at `eraProtVerLow`: `encCBOR (Map.empty)` → `a0` at PV ≥ 9, `encodeFoldableEncoder … []` → `80` at PV < 9 (`TxWits.hs:160-172`).
- Replacement sentence: `The redeemers' bytes are always included; for a witness set without key 5 they are the era-default encoding of an empty Redeemers, i.e. a0 (Conway/Dijkstra) or 80 (Alonzo/Babbage).`

### CBOR-28 — neither cited application site re-serialises at the current version
- Catalogue: "the inner bytes are re-serialised at the CURRENT encoding version" for inline datums and `script_ref`.
- Actual (inline datum): `BinaryData` keeps the received inner bytes and re-emits them verbatim (`encCBOR (BinaryData sbs) = encodeTag 24 <> encCBOR sbs`, `<L>/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:217-218`); on decode, validity is checked by `decodeFull' (eraProtVerLow @era)` (`Data.hs:234-238`) — full consumption enforced, but at `eraProtVerLow`, not the outer decoder version.
- Actual (`script_ref`): `encodeKeyedStrictMaybeWith 3 encodeNestedCbor script` (`<L>/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:599`) does go through `encodeNestedCbor`, but `EncCBOR (AlonzoScript era)` is the ToCBOR default and `toCBOR = toEraCBOR @era . encode . encodeScript` (`<L>/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:719-725`) — i.e. pinned to `eraProtVerLow`; native scripts inside are MemoBytes and emit original bytes. Decode uses `decodeCIC` = `decodeNestedCborBytes` + `decodeFullAnnotator version` at the **current** decoder version (`TxOut.hs:769-776`).
- Replacement: `encodeNestedCbor serialises afresh at the outer encoder's version (Encoding.hs:81-84) — but both TxOut uses are insulated from it: inline datums re-emit their received bytes (Data.hs:217) and script_ref content is era-pinned via toEraCBOR (Scripts.hs:719-725). Full consumption of the inner bytes is enforced in both (Data.hs:234-238 at eraProtVerLow; TxOut.hs:769-776 at the current decoder version).`

### CBOR-30 — Metadatum accepts chunked bytes/text at EVERY version
- Catalogue: "Shelley..Conway must reject them" for "all bytestring and text fields".
- Actual: `decodeMetadatum` handles `TypeBytesIndef` via `decodeByteArrayIndefLen` and `TypeStringIndef` via `decodeStringIndefLen` with no version gate (`<L>/libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:167-181`); the 64-byte limit is measured on the concatenation. Core changelog: "Change `decodeMetadatum` to require definite-length chunks in indefinite-length bytestrings" (`<L>/libs/cardano-ledger-core/CHANGELOG.md:22`).
- Replacement for "Applies to": `all bytestring/text fields decoded via decodeBytes/decodeString/decodeByteArray (Decoder.hs:356-361, 1379-1384, 1555-1560) — EXCEPT Metadatum leaves, which accept chunked bytes/text at every PV (Metadata.hs:167-181).`

### CBOR-34 — wrong CDDL text for `mary.cddl`
- Catalogue: mary.cddl says `value = coin/ [coin, multiasset<positive_coin>]`.
- Actual: `<L>/eras/mary/impl/cddl/data/mary.cddl:112` is `value = coin/ [coin, multiasset<uint>]`; `positive_coin` appears only in `conway.cddl:174` / `dijkstra.cddl:187`.

### CBOR-40 — strict varint applies from PV 9, not PV 7; the check is an overflow check, not a canonicity check
- Catalogue: "Applies to: PV >= 7 (strict pointer decoding)"; "redundant-encoding inputs would then be accepted at PV ≥ 7"; vector "must fail at PV 7".
- Actual: PV 7..8 call `fromCborRigorousBothAddr True` → `decodeAddrStateLenientT isPtrLenient=True` → `decodeStakeReference` picks `decodePtrLenient` (unbounded `decodeVariableLengthWord64` + `mkPtrNormalized`) (`<L>/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:463-467, 479-488, 716-731, 782-789`). `decodePtr`/`decodeVariableLengthWord32` is reached only at PV ≥ 9. The first-byte test `b0 .&. 0b11110000 == 0b10000000` (`Address.hs:866-867`) only rejects a value that overflows 32 bits; a non-minimal encoding with leading zero groups (`80 80 80 80 00`) passes it and decodes as slot 0.
- Replacement: `Applies to: PV >= 9 (strict pointer decoding; PV 7..8 still use the lenient Word64 path). … The check rejects overflow only — non-minimal encodings such as 80 80 80 80 00 are accepted (as 0).` Vector: `90 80 80 80 00` → accepted-and-normalised at PV 7/8 (`Ptr 0 0 0`), fails at PV 9 with `Decoding SlotNo: More than 32bits was supplied`; `80 80 80 80 00` → slot 0 at PV 9.

### CBOR-41 — every `UnitInterval`/`NonNegativeInterval`/`PositiveInterval` on the wire is ALWAYS tagged 30 (encoder and decoder), at every PV
- Catalogue: "Applies to: every `UnitInterval` / `NonNegativeInterval` / `Rational` field. Encode: `encodeTag 30 <> [num, den]` from PV 9; bare `[num, den]` before."
- Actual: the `BoundedRatio` family bypasses the versioned codec. `ToCBOR (BoundedRatio b a)` = `Plain.encodeRatioWithTag toCBOR u` (`<L>/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:381-385`), `EncCBOR (BoundedRatio b a)` is the ToCBOR default (`BaseTypes.hs:405`); `FromCBOR` = `Plain.decodeRationalWithTag` which `assertTag 30` (`BaseTypes.hs:387-403`; `<L>/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168`), and the PV-12 branch `decodeIntegralRational` also `assertTag 30` (`BaseTypes.hs:418-427`; `…/Binary/Decoding/DecCBOR.hs:263-272`). The CDDL agrees for every era, e.g. `shelley.cddl:176 unit_interval = #6.30([uint, uint])`. The versioned `encodeRatio`/`decodeRational` (`Encoder.hs:301-306`, `Decoder.hs:464-482`) apply only to bare `Rational`/`Ratio` values; the only bare `Rational` in a wire-adjacent type is `individualPoolStake` (`<L>/libs/cardano-ledger-core/src/Cardano/Ledger/State/PoolDistr.hs:69`, ledger state / node-to-client), not a tx/block field.
- Replacement (whole "Behaviour" bullet): `Two codecs exist. (a) BoundedRatio (UnitInterval, NonNegativeInterval, PositiveInterval, …): tag 30 is ALWAYS emitted and ALWAYS required, every era (BaseTypes.hs:381-403); denominator 0 rejected; pre-PV12 decoder accepts definite/indefinite pair; PV12 decodes the pair as the bounded integral type a (decodeIntegralRational). (b) bare Rational/Ratio: the versioned rule (tag from PV 9, allowTag on decode, d<=0 rejected only at PV<2) — but no tx/block field uses it.`
- Vector: pool margin `1 % 2` in a Shelley (PV 2) `StakePoolParams` → `d8 1e 82 01 02`; decoding `82 01 02` as `UnitInterval` **fails** at every PV (`assertTag 30`).

### CBOR-43 — the list of `null`-optional sites is a small fraction of the real list; several are in every-era certificates
- Catalogue: "The `null` variants … are used explicitly at specific sites — the Dijkstra block body's leios/peras certs, Dijkstra TxBody key 24's map values, and the tx-level `auxiliary_data/ nil`."
- Actual `encodeNullStrictMaybe`/`encodeNullMaybe` sites in wire types (grep over `eras/*/impl/src`, `libs/cardano-ledger-core/src`):
  - `StakePoolParams`: `sppMetadata` (`<L>/libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:688, 709`) and relay `port`/`ipv4`/`ipv6` in `SingleHostAddr`/`SingleHostName` (`StakePool.hs:422-428, 440-445`) — Shelley onwards, in every pool registration certificate.
  - Conway certificates: `RegDRep`/`UpdateDRep`/`ResignCommitteeColdCert` anchors (`<L>/eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:657-673, 749-762`).
  - Governance: `VotingProcedure` anchor (`Procedures.hs:505`), `GovAction` prev-action-id and policy (`Procedures.hs:984-996`), `Constitution` guardrails script (`Procedures.hs:1053`).
  - `MaxPledgeLeverage` PParam (`<L>/libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:374-377`).
  - Alonzo genesis cost models (`Alonzo/Genesis.hs:100-108`), Dijkstra `Scripts.hs:674-675`, account state (`Conway/State/Account.hs:133-146`, `Shelley/State/Account.hs:67-79`).
  - Tx-level aux data: Shelley (`Shelley/Tx.hs:162, 256`), Alonzo (`Alonzo/Tx.hs:443, 503`), Dijkstra (`Dijkstra/Tx.hs:398-416`).
- Replacement: list the sites above; drop "specific sites" phrasing.

### CBOR-44 — the PV-12 list is wrong in both directions; the vector does not discriminate
- Catalogue: lists `Credential`, `Nonce`, `DRep`, `Delegatee`, `Datum` and `GovAction` as gaining indefinite-array acceptance at PV 12; claims the list is "exact and exhaustive for `natVersion @12`"; vector `9f 00 <keyhash> ff` "fails at PV 11".
- Actual: those six were decoded with `Summands` before PV 12, and `decodeClosed (Summands nm f) = decodeRecordSum nm (decodE . f)` (`<L>/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:512`) → `decodeRecordSum` → `decodeListLike`/`decodeListLikeT`, which consumes the fields inside the decoder and then accepts either a definite length or a break (`Decoder.hs:660-698`). So an indefinite `Credential` is accepted at **every** version (also stated by the catalogue's own CBOR-54). The real PV-12 relaxations are the `RecD`-based decoders — `decodeCount (RecD cn) n = decodeRecordNamed "RecD" (const n) (pure (n, cn))` (`Coders.hs:482`) runs the length check *before* any field is read, so an indefinite array fails with `Excess terms in array` — plus `decodeListLenOf`/`enforceSize` users: tuples (`DecCBOR.hs:287-295`), `CertifiedVRF` (`DecCBOR.hs:632-645`), `ExUnits`/`Prices` (`ExUnits.hs:208-243`), `Anchor` (`BaseTypes.hs:1003-1010`), `ValidityInterval` (`Allegra/Scripts.hs:153-159`), `MaryValue` pair (`Mary/Value.hs:306-317`), `GovActionId`/`VotingProcedure`/`ProposalProcedure`/`Committee`/`Constitution` (`Procedures.hs:181-189, 487-497, 559-571, 628-638, 1036-1046`), and — missing from the list — the Allegra-shaped aux-data array (`Alonzo/TxAuxData.hs:245-256`, `RecD` → `decodeRecordNamed`).
- Also missing `natVersion @12` sites in the stated directories (not framing-related, but the "exhaustive" claim is false): `Alonzo/Scripts.hs:730` (Summands→decodeRecordSum, no behaviour change), `Alonzo/TxWits.hs:342, 561, 612, 626, 694`, `Alonzo/TxAuxData.hs:219-222`, `Babbage/TxOut.hs:617`, `Core/PParams.hs:265, 297`, `BaseTypes.hs:421`, `State/StakePool.hs:673, 700`, `State/PoolDistr.hs:92-101`, `Mary/Value.hs:331`, `Conway/Rules/Bbody.hs:319`, `Keys/Bootstrap.hs:82`, `Plutus/Language.hs:649`.
- Replacement: split the list into "already accepted indefinite (Summands): Credential, Nonce, DRep, Delegatee, Datum, GovAction, AlonzoScript" and "newly accepted at PV 12 (RecD/decodeListLenOf/enforceSize): tuples, CertifiedVRF, ExUnits, Prices, Anchor, ValidityInterval, MaryValue pair, GovActionId, VotingProcedure, ProposalProcedure, Committee, Constitution, Allegra-shape aux data". Delete the "exact and exhaustive" sentence. Vector: see below.

### CBOR-50 — no ledger wire type is decoded with `decodeVector`
- Catalogue: "Applies to: all `Vector` fields".
- Actual: `grep -rn 'decodeVector\|encodeVector' eras/*/impl/src libs/cardano-ledger-core/src libs/cardano-ledger-api/src` returns nothing; `VMap` uses `decodeVMap` (list accumulation, `Decoder.hs:877-883`). The chunking helper is still a good pattern, but the finding has no on-chain applicability.
- Replacement: `Applies to: no ledger wire type (general implementation guidance only).`

### CBOR-53 — no PV-12 relaxation on the decode side
- Catalogue: "with only the PV-12 indefinite relaxation on the decode side".
- Actual: pre-12 `Summands "Credential"` already accepts indefinite (see CBOR-44 correction); the PV-12 branch `decodeRecordSum "Credential"` (`<L>/libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:327-344`) is behaviour-preserving apart from error text.
- Replacement: `…with an identical decode shape at every version (indefinite arrays accepted throughout; only the error text changes at PV 12).`

### CBOR-57 — the framing regimes are INVERTED relative to the haddock, and the type is not used by Byron/genesis
- Catalogue: "definite at PV < 2, definite-or-indefinite from PV 2".
- Actual: `decodeUTCTime = ifDecoderVersionAtLeast (natVersion @2) (enforceSize "UTCTime" 3 >> timeDecoder) (decodeRecordNamed "UTCTime" (const 3) timeDecoder)` (`<L>/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1312-1316`). `enforceSize` = `decodeListLen >>= matchSize` (definite only, `Decoder.hs:1353-1354`); `decodeRecordNamed` accepts both (`Decoder.hs:644-657`). So PV ≥ 2 is **definite-only** and PV < 2 accepts indefinite — the opposite of the haddock at `Decoder.hs:1306-1311` and of the catalogue. The "Cross-cutting summary" row for PV 2 ("`UTCTime` gains indefinite framing") is wrong for the same reason.
- Applicability: no ledger era type uses it (`grep 'encodeUTCTime\|decodeUTCTime\|UTCTime'` in `eras/*/impl/src`, `libs/cardano-ledger-core/src` → only the instances at `EncCBOR.hs:354-355`, `DecCBOR.hs:515-516`); it reaches the wire only through `SystemStart` (`deriving instance EncCBOR SystemStart`, `EncCBOR.hs:441`) in node-to-client queries.
- Replacement: `Decoding requires exactly 3 elements; PV ≥ 2 accepts DEFINITE framing only (enforceSize), PV < 2 accepts definite or indefinite (decodeRecordNamed) — note this is the reverse of the module's own haddock. Applies to: SystemStart (node-to-client), not Byron/genesis.`

### CBOR-58 — the "different shape" is asserted but never specified
- `WithOrigin` derives `Serialise` generically (supporting source outside the ground-truth set: `/Users/angerman/Projects/iohk/cardano-base/cardano-slotting/src/Cardano/Slotting/Slot.hs:52-64`); the resulting bytes could not be verified in-tree (the `serialise` package source is not on disk in a searchable location). Keep the finding but change the vector to require a GHCi-derived expected value (see Vector quality). Otherwise CONFIRMED (`EncCBOR.hs:431-445`; `encodeWithOrigin` at `Encoder.hs:310-311`).

### CBOR-64 — cited decoder lines are a helper, not the decoder
- Catalogue cites `Shelley/TxWits.hs:285-292` for `Map.fromElems (hashScript @era)`. Those lines are the generic `mapTraverseableDecoderA`. The Shelley decoder is `witField 1` at `<L>/eras/shelley/impl/src/Cardano/Ledger/Shelley/TxWits.hs:262-269`.

### CBOR-65 — "all eight … tag-258-tagged" is seven
- The Conway test's "Tagged" block covers keys 0,1,2,3,4,6,7 — key 5 (redeemers) is not a set and has no tagged case (`<L>/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Binary/Golden.hs:138-154`). Untagged covers all eight (`Golden.hs:120-136`). Error strings differ by field: `"Empty list found, expected non-empty"` (0,1,2,4,5) vs `"Empty list of scripts is not allowed"` (3,6,7).

### CBOR-72 — the decoder accepts indefinite framing at every PV
- "The witness itself is a 4-element definite array in all eras" is true of the encoder (`<L>/libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs:103`); the decoder is `decodeRecordNamed "BootstrapWitness" (const 4)` (`Bootstrap.hs:109-111`), so `9f … ff` is accepted at every PV. Add: `(decoder accepts definite or indefinite)`.

### CBOR-76 — duplicates are accepted through Babbage, not just Shelley/Allegra
- `allegraDecodeDuplicateDelegCertSucceeds` runs in the Alonzo testlib for Alonzo and Babbage (`<L>/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/Golden.hs:113-114`); Mary/Alonzo/Babbage bodies keep `StrictSeq` certs. Replace "Shelley and Allegra" with "Shelley..Babbage".

---

## Refutations

### CBOR-45 — `decodeAnnSet` is dead code for wire types; the finding's "Applies to" is false
- The only references to `decodeAnnSet` / `setDecodeA` in the repo are the definitions (`<L>/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Annotated.hs:233-247`, `…/Decoding/Coders.hs:617-620`) and `libs/cardano-ledger-binary/bench/Bench.hs`; `grep -rl` over `eras/*/impl/src` and `libs/cardano-ledger-core/src` returns nothing. Native scripts in the witness set are decoded by `nativeScriptsDecoder` (`<L>/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:690-706`), Plutus scripts by `alonzoPlutusScriptDecoder`/`scriptDecoderV9` (`TxWits.hs:737-763`).
- The *shape* of the claim (tag allowed from 9, duplicates rejected only from 12) happens to hold for **vkey witnesses, bootstrap witnesses (keys 0/2) and native scripts (key 1)** via different code (`TxWits.hs:612-635, 690-706`), but is **false for Plutus scripts (keys 3/6/7)**, which reject duplicates (by script hash) from PV 9 (`scriptDecoderV9` uses `decodeMapLikeEnforceNoDuplicates`, `TxWits.hs:748-758`). Delete CBOR-45 and replace it with the witness-set entry given under Gaps (G6).

---

## Severity re-grades

| ID | Current | Correct | Why |
|---|---|---|---|
| CBOR-03 | INTEROP | COSMETIC (fold into 01/02) | Documentation contradiction only; the behaviour (PV<2 definite) is already what CBOR-02 states for sets and belongs in CBOR-01 for maps. |
| CBOR-15 | CONSENSUS-CRITICAL | INTEROP (latent) | No encoder/decoder gate exists between PV 9 and 11 (or 5–6, 7–8); the catalogue's own vector admits no observable difference. Keep as a modelling rule. |
| CBOR-41 | VALIDITY | CONSENSUS-CRITICAL | With the correction, the *encoder* rule (tag 30 always) determines pool-registration-certificate and PParamsUpdate bytes → TxBody hash → tx id on the forge path. |
| CBOR-43 | VALIDITY | CONSENSUS-CRITICAL | Pool relay/metadata `null` fields are in every Shelley+ pool certificate; `[]`-style encoding changes TxBody bytes. |
| CBOR-56 | VALIDITY | CONSENSUS-CRITICAL | Same reasoning: relay bytes are inside the TxBody. |
| CBOR-50 | DoS | DoS (guidance only) | No on-chain type uses `decodeVector`. |
| CBOR-62 | VALIDITY (UNVERIFIED) | VALIDITY | Reachability is clear from the code path (`decodeMapRedeemers` → `Map.fromList`, no size check, `TxWits.hs:571-582`); the last wire entry wins (see Vector quality). |
| CBOR-68 | VALIDITY (UNVERIFIED) | COSMETIC | Unreachable: both `decodeSparse` and `decodeSparseKeyed` reject duplicate keys (`Coders.hs:565-571`; `Decoder.hs:1267-1270`). |
| CBOR-74 | VALIDITY (UNVERIFIED) | out of scope | `Val.size` is a ledger-rule (min-UTxO) concern, not serialisation; move to the rules catalogue. |
| CBOR-45 | VALIDITY | (delete) | See Refutations. |

---

## Duplicates

- **CBOR-78 ↔ CBOR-02 + CBOR-04.** CBOR-78 restates the PV≥9 four-shape set rule and duplicate rules already given in 02/04, citing the test files. Keep 02/04; move 78's four byte vectors into CBOR-02's vector and its map vectors into CBOR-04.
- **CBOR-73 ↔ CBOR-32.** The `-2^64 .. 2^64-1` bound is the arithmetic consequence of CBOR-32's "no `TypeInteger`" rule. Keep 32; move 73's three byte vectors and the `cabal test … --match "Metadatum"` reference into it.
- **CBOR-03 ↔ CBOR-01/CBOR-02.** The substantive content (maps/sets are definite at PV<2) is CBOR-02's first regime plus the map analogue; fold the map case into CBOR-01 (see its correction) and keep a one-line "haddock is wrong" note there.
- Near-duplicates worth cross-linking, not merging: CBOR-17 is CBOR-04 applied to `IntMap` (add "see CBOR-04"); CBOR-42 is the tag half of CBOR-02 (keep, it adds the 259 case); CBOR-39/40 are two halves of pointer decoding (keep both once 40's version is fixed).

---

## Vector quality

| ID | Problem | Improved vector |
|---|---|---|
| CBOR-05 | Prose contradicts itself; no bytes given. | Mint field `{policy: {"\x00\x00": 1, "\xff": 1}}` at PV 9 → `a1 58 1c <28-byte policy> a2 42 00 00 01 41 ff 01` (ledger, `Ord ShortByteString`); canonical-CBOR order would be `a2 41 ff 01 42 00 00 01`. Ground truth: `serialize' (natVersion @9) (MultiAsset …)`. |
| CBOR-13 | Expected hash not stated. | Empty Shelley body: `h(80)` = `45b0cfc220ceec5b7c1c62c4d4193d38e4eba48e8815729ce75f9c0ab0e4c1c0`, `h(a0)` = `d36a2619a672494604e11bb447cbcf5231e9f2ba25c2169177edc941bd50ad6c`; `bodyHash = blake2b256(h(80)‖h(80)‖h(a0))` = `1033376be025cb705fd8dd02eda11cc73975a062b5d14ffd74d6ff69e69a2ff7` (computed). `HASH = Blake2b_256` at `<L>/libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:119`. |
| CBOR-14 | Same. | Empty Alonzo body: `blake2b256(h(80)‖h(80)‖h(a0)‖h(80))` = `29571d16f081709b3c48651860077bebf9340abb3fc7133443c54f1f5a5edcf1` (computed). A Shelley-shaped 96-byte preimage gives `1033376b…` instead — discriminating. |
| CBOR-15 | Admits no observable difference. | Replace with: "decode a Conway TxBody at PV 11, edit `feeTxBodyL`, re-encode: bytes must equal `serialize' (natVersion @9) raw`". This is really CBOR-22's vector; state that CBOR-15 has no standalone vector today. |
| CBOR-24 | Preimage for the no-redeemer case unspecified. | Tx with datums but no redeemers, Conway: preimage = `a0` ‖ `<TxDats original bytes>` ‖ `<encodeLangViews>`; Babbage: `80` ‖ … . |
| CBOR-26 | Fine, but note `maybe encodeNull encodeCostModel` (`Alonzo/PParams.hs:575`): a language whose cost model is absent from PParams contributes value `f6` (V1: `41 f6`). | Add the `f6` case. |
| CBOR-29 | — | Hash verified: `blake2b256(01)` = `ee155ace9c40292074cb6aff8c9ccdd273c81648ff1149ef36bcea6ebb8a3e25` (computed). |
| CBOR-30 | Missing the metadata exception. | Add: metadatum `{0: 5f 41 61 41 62 ff}` decodes to `S "ab"` at PV 2..13. |
| CBOR-40 | Wrong PV; wrong characterisation. | `90 80 80 80 00`: PV 7 → `Ptr 0 0 0`; PV 9 → fail. `80 80 80 80 00`: PV 9 → slot 0 (accepted). |
| CBOR-41 | Wrong for BoundedRatio. | `UnitInterval 1%2` → `d8 1e 82 01 02` at PV 2 **and** PV 9; `82 01 02` as `UnitInterval` fails at every PV; `82 20 20` as bare `Rational` at PV 2 → `1 % 1` (negative denominator normalised). |
| CBOR-44 | `9f 00 <keyhash> ff` succeeds at PV 11 too (Summands). | Use a `RecD` type: `ExUnits` `9f 01 02 ff` → fails at PV 11 with `DecoderErrorCustom "RecD" "Excess terms in array"`, succeeds at PV 12 (`ExUnits.hs:208-215`). Or `Anchor` `9f <url> <hash32> ff`. |
| CBOR-45 | (deleted) | Witness set key 0 with the same vkey witness twice: accepted at PV 5..11 (collapses to one), rejected at PV 12 (`goldenDuplicateVKeyWitsDisallowed`, `<L>/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Binary/Golden.hs:187`). Key 3 with the same PlutusV1 script twice: accepted at PV 5..8, rejected at PV 9+. |
| CBOR-50 | Not applicable to any ledger type. | Drop the vector or mark "library-level". |
| CBOR-51 | Needs the decoding context. | State that headers are decoded at `eraProtVerLow` (`decodeShelleyBlock`, `<C>/…/Ledger/Block.hs:327-329`) so "PV 12" means "Dijkstra-era header"; `HeaderBody` decodes `hbVrfRes` via `decCBOR` inside `decodeRecordNamed "HeaderBody" (const 12)` (`<L>/libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:229-233`). |
| CBOR-57 | Expected acceptance is inverted. | `83 19 07b2 01 00` → OK at all PV; `9f 19 07b2 01 00 ff` → OK at PV 0/1, **fails** at PV ≥ 2 (`DecoderErrorSizeMismatch`/unexpected `TkListBegin`). |
| CBOR-58 | "Different shape" unspecified → not checkable. | Require `Base16.encode (serialize' v (Origin :: WithOrigin SlotNo))` and `… (At (SlotNo 5))` from GHCi as the expected values; contrast with `encodeWithOrigin` (`80` / `81 05`). |
| CBOR-62 | "Determine experimentally". | Determined from code: `decodeListLikeWithCount … (:)` accumulates in reverse, `NE.reverse` restores wire order, `Map.fromList` keeps the **last** wire entry → `v2` survives (`TxWits.hs:571-582`). |
| CBOR-69 | Hash not stated; which bytes are hashed is ambiguous. | `originalBytes` of a `Plutus l` is the CBOR-wrapped flat program, i.e. `4d01000033222220051200120011` (14 bytes). PlutusV1 → `67f33146617a5e61936081db3b2117cbf59bd2123748f58ac9678656` (computed; matches the well-known always-succeeds hash). PlutusV2 → `793f8c8cffba081b2a56462fc219cc8fe652d6a338b62c7b134876e7` (computed). Hashing the 13-byte inner flat gives `0f14ec1e…` — wrong. |
| CBOR-75 | — | Add: the Haskell encoder never emits the 4-element mempool form (`OmitC dtIsPhase2Valid`, `<L>/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:391-398`); the golden `tx.cbor` starts `83 b7 …` (3-element). |

---

## Missing golden data

None. Every path listed under "Existing golden data" and in appendix sections A–I exists on disk (checked with `ls`/`stat`): the 7 `tx.cbor` (sizes 1517/1745/1901/2276/2982/6947/15134 match), 4 `translations.cbor` (sizes match), `hex-block-node-issue-4228.cbor` (139 322 B), `block.cbor` (3276 B), 24+24 API query goldens, 101 Byron golden files, 8 `.cddl` (line counts match), all cited test modules.

Line-number drift in appendix/evidence citations (content is present, number is off):
- `libs/cardano-ledger-binary/CHANGELOG.md:28` → the "reject leftover bytes unconditionally" bullet is line **26**.
- `eras/byron/ledger/impl/cardano-ledger-byron.cabal:11-124` → `data-files:` runs from line 11 to ~118 (`README.md`).
- `Shelley/TxWits.hs:285-292` → see CBOR-64 correction.
- Dijkstra `translations.cbor` "orphan" claim holds (`grep -rn 'translations.cbor\|GoldenTranslation\|gen-golden' eras/dijkstra` → nothing).

---

## Gaps

- **G1. Codec version is `eraProtVerLow @era`, never the current PV.** `<C>/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Block.hs:320, 327-329`; `…/Ledger/Mempool.hs:262-265`; `<L>/libs/cardano-ledger-core/src/Cardano/Ledger/Core/Era.hs:233, 260`. No codec gate exists at PV 10/11/13. Risk: every "PV n" statement in the catalogue must be read as "era whose ProtVerLow ≥ n"; a Java node keyed on the live PV will behave identically today but is structurally wrong.
- **G2. Babbage+ `TxOut` has two wire shapes and the encoder emits the legacy ARRAY whenever there is no inline datum and no script.** `TxOutCompact → encodeListLen 2 …`, `TxOutCompactDH → encodeListLen 3 …`, map form only for `Datum`/ref-script (`<L>/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:505-510`); decoder dispatches on `peekTokenType` (map → sparse map, else 2/3-element array, definite or indefinite; `TxOut.hs:553-581`); in the map form key 2 is omitted when `NoDatum` (`TxOut.hs:597`). Risk: CONSENSUS-CRITICAL — nearly every Babbage+ output's bytes.
- **G3. Alonzo+ transaction size for fees is computed over a 3-element encoding WITHOUT `is_valid`, at `eraProtVerLow`.** `toCBORForSizeComputation` (`<L>/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:432-443`), `sizeAlonzoTxF` (`Tx.hs:322-331`), used by `alonzoMinFeeTx` (`Tx.hs:445-456`); Shelley analogue `Shelley/Tx.hs:151-162`. Risk: min-fee divergence (`FeeTooSmallUTxO`).
- **G4. Alonzo..Conway top-level `Tx` shape.** Encoder: 4-element `[body, wits, is_valid, aux/nil]` (`Alonzo/Tx.hs:494-503`); decoder accepts 3 elements (`is_valid` defaults to `True`) or 4 (`Tx.hs:539-555`), definite or indefinite. Only Dijkstra's shapes are catalogued (CBOR-75).
- **G5. `StakePoolParams` gains an optional BLS key at PV ≥ 12.** Encoder emits 10 fields when `sppBlsKey` is `SJust` (`<L>/libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:670-688`); decoder peeks after `sppVrf`: array → key, `null` → `SNothing` (counted), anything else → absent (`StakePool.hs:696-720`). Risk: Dijkstra pool-registration certificates unparsable / mis-sized.
- **G6. Witness-set per-key duplicate/emptiness regimes (replaces CBOR-45).** Keys 0/2: PV<9 `Set.fromList <$> decodeList` (dups collapse, empty OK); PV 9..11 `allowTag 258` + non-empty + `Set.fromList` (dups collapse); PV 12 `decodeNonEmptySetLikeEnforceNoDuplicates` (`<L>/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:612-635`). Key 1 (native scripts): PV<9 list→`Map.fromList` by hash (collapse); PV 9..11 tag + non-empty + collapse; PV 12 no-dups (`TxWits.hs:690-706`). Keys 3/6/7 (Plutus): PV<9 `Map.fromList` (collapse, empty OK); PV ≥ 9 tag + **no duplicates** + non-empty (`TxWits.hs:737-763`). Key 4 (`TxDats`): PV<9 collapse; 9..11 tag + non-empty + collapse; 12 no-dups (`TxWits.hs:337-350`).
- **G7. Empty `Redeemers` bytes in the script-integrity preimage** — see CBOR-24 correction (`TxWits.hs:214, 230-233`).
- **G8. Missing cost model ⇒ language-view value is `f6`** (`<L>/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:575`). Risk: `PPViewHashesDontMatch` for a language enabled without a cost model.
- **G9. Non-minimal 7-bit varints are accepted at PV ≥ 9** (`<L>/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:852-873`, see CBOR-40 correction). Risk: rejecting a pointer address the Haskell node accepts.
- **G10. Allegra-shaped aux data array accepts indefinite framing only from PV 12** (`RecD` before, `decodeRecordNamed` after; `<L>/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:245-256`); at PV 12 the bare-map shape goes through `decodeShelleyPv12` (`TxAuxData.hs:233-236`).
- **G11. Sparse-map decoders switch to `decodeSparseKeyed` at PV 12 for `TxWits`, `TxOut`, `PParamsUpdate`, aux data** (`TxWits.hs:610-614`; `Babbage/TxOut.hs:614-618`; `<L>/libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:263-267`; `TxAuxData.hs:219-230`). Behaviour identical (both accept definite/indefinite maps, reject dup/unknown keys); only error strings change — relevant if error strings are matched (CBOR-12 lists only TxBody).
- **G12. Reference scripts are decoded at the current decoder version, inline datums at `eraProtVerLow`** (`Babbage/TxOut.hs:769-776` vs `Plutus/Data.hs:234-238`). Risk: `guardPlutus` inside a `script_ref` uses the block's era version; a PlutusV4 ref script is valid only in a Dijkstra-era TxOut.
- **G13. `MaxPledgeLeverage` PParam uses the `null` optional convention** (`Core/PParams.hs:374-377`) — Dijkstra PParams/PParamsUpdate field not in CBOR-07/CBOR-43.
- **G14. Metadata chunk rule**: chunked bytes/text accepted at every PV but chunks must be definite (`Metadata.hs:167-181`; `libs/cardano-ledger-core/CHANGELOG.md:22`). Part of the CBOR-30 correction; listed here because the *definite-chunk* requirement is new information.
- **G15. Plutus `Data` re-encoding chunks leaves >64 bytes** (supporting source outside the ground-truth set: `/Users/angerman/Projects/iohk/plutus/plutus-core/plutus-core/src/PlutusCore/Data.hs:87-140, 145-175`). Only bites when a `Data` is constructed locally (never on the receive path); worth one line under CBOR-31.
- Out of scope but noticed: `PoolDistr` encoding becomes 4-element at PV ≥ 12 (`<L>/libs/cardano-ledger-core/src/Cardano/Ledger/State/PoolDistr.hs:92-101`) — ledger-state/query format, belongs in the state-serialisation catalogue.

---

## Per-finding notes (CONFIRMED items with evidence checked; kept short)

- CBOR-02: `Encoder.hs:479-491`; `Decoder.hs:893-894, 902-929, 942-951, 1073-1076` (`allowTag setTag` in `decodeSetLikeEnforceNoDuplicates`). Golden `shelley/tx.cbor` starts `83 a8 00 81 82 …` (no tag), `conway/tx.cbor` `84 b4 00 d9 0102 81 …` (tag).
- CBOR-06: key orders verified by walking every `tx.cbor`: Alonzo `[0,13,1,2,3,4,5,6,8,14,9,11,7,15]`, Babbage `[0,13,18,1,16,17,2,3,4,5,6,8,14,9,11,7,15]`, Conway `[0,13,18,1,16,17,2,3,4,5,8,14,9,11,7,15,19,20,21,22]`; encoders at `Alonzo/TxBody.hs:437-450`, `Babbage/TxBody.hs:513-529`, `Conway/TxBody.hs:599-618`, `Dijkstra/TxBody.hs:486-540` (SubTx omits 13/16/17/23/27).
- CBOR-07: `Conway/TxBody.hs:259` confirmed (`bodyFields n = invalidField n`; no case 6); `Dijkstra/TxBody.hs:467-470` required fields; SubTx guards on 2/13/16/17/23/27 (`Dijkstra/TxBody.hs:361-459`).
- CBOR-09: `fieldGuarded` fails via `fail failMsg` (`Coders.hs:138-152`); Alonzo/Babbage/Mary TxBody have zero `fieldGuarded` uses; Dijkstra key 14 plain (`Dijkstra/TxBody.hs:391-393`).
- CBOR-10: `Conway/TxBody.hs:255-258`; `Coin.hs:226-231`.
- CBOR-11: `Allegra/TxBody.hs:192` (`Omit (== mempty) (Key 9 …)`), `:221`, `:330` (`atbrMint = ()`); `DecCBOR ()` = `decodeNull` (`DecCBOR.hs:134-136`).
- CBOR-12: `Coders.hs:565-571, 634-654`; `Plain.hs:95-98` (`"Void not a valid key:"` via `typeRep @Void`); `Decoder.hs:1234-1276`. Exact `show name` formatting for `TypeName` (from `cardano-base`) not verified in-tree.
- CBOR-13/14/16/17/18/19/20/21/22/23: all quoted lines match (`Shelley/BlockBody/Internal.hs:178-241`; `Alonzo/BlockBody/Internal.hs:135-303`; `Dijkstra/BlockBody/Internal.hs:118, 182-206`; `Dijkstra/Tx.hs:410-416`; `Annotated.hs:227-231`; `MemoBytes/Internal.hs:107-111, 182-188, 296-300, 337-342`). Block arities: Shelley/Allegra/Mary `encodeListLen 4`, Alonzo/Babbage/Conway `5`, Dijkstra `2` (`Shelley/Block.hs:30-32`, `Allegra/BlockBody.hs:48`, `Mary/BlockBody.hs:48`, `Alonzo/Block.hs:30-32`, `Babbage/BlockBody.hs:42`, `Conway/BlockBody.hs:42`, `Dijkstra/Block.hs:27-29`); `alignedValidFlags 2 [0,0]` hand-evaluated to `[Invalid,Invalid,Valid]`.
- CBOR-25/26: `Alonzo/PParams.hs:539-554, 560-586`.
- CBOR-27: `Sized.hs:52-68, 75-78`. CBOR-29: `Data.hs:211-223`. CBOR-31/32/33: `Metadata.hs:127-142, 154-217`. CBOR-35/36/37: `Mary/Value.hs:126-135, 181-182, 327-347, 361-388, 721-723`. CBOR-38/39/60: `Address.hs:459-503, 546-555, 655-674, 695-703`; `Credential.hs:279-285, 360-364`. CBOR-42: `Decoder.hs:1338-1345`. CBOR-46: `BaseTypes.hs:679-696` (bytes via `textSizeN`). CBOR-47: `CostModels.hs:319-362, 426-440`. CBOR-48: `ExUnits.hs:217-226`. CBOR-49: `Decoding.hs:120-127`. CBOR-51: `DecCBOR.hs:619-631`. CBOR-52: `Mempool.hs:256-259, 507-519`. CBOR-54: `Coders.hs:197`; `Decoder.hs:660-698`. CBOR-55: `BaseTypes.hs:575-578`. CBOR-56: `Encoder.hs:563-578`; `DecCBOR.hs:236-238`. CBOR-59: `Decoder.hs:1463-1468`; `EncCBOR.hs:187-188`. CBOR-61/62/63: `TxWits.hs:160-172, 522-534, 552-582, 640-650`; Conway golden `listRedeemersEnc` (`Conway/Binary/Golden.hs:59-83`) confirms the flat 4-element form; witness key order `[0,2,1,3,6,7,4,5]` verified in `conway/tx.cbor`. CBOR-66/67: `TxAuxData.hs:145-167, 217-262, 300-312`; `Allegra/TxAuxData.hs:178-210`. CBOR-69/70/71: `Language.hs:201-205, 272, 525-586, 643-651`; `Alonzo/Scripts.hs:578-580, 712-715`; Timelock tags 0..5 at `Allegra/Scripts.hs:224-232`. CBOR-73/75/76/77/78: test files match the quoted lines (`Shelley/Binary/RoundTrip.hs:96-142`; `Dijkstra/Binary/Golden.hs:176-186, 294-415`; `Shelley/Binary/Golden.hs:133-138`; `Conway/Binary/Golden.hs:103-113`; `Binary/RoundTrip.hs:210-228, 413-427`; `Success.hs:21-33`; `Failure.hs:34-68`).
