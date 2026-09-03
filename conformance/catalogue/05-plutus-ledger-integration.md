# Script integration: the ledger side of Plutus and native scripts

Conformance edge cases for a from-scratch Java reimplementation (`cardano-bean`).

Scope: `cardano-ledger/eras/{alonzo,babbage,conway}/impl/src/**` (Scripts, TxInfo,
Plutus/*, Rules/Utxo(s|w)) and `cardano-ledger/libs/cardano-ledger-core/src/**/Plutus/*`.
Repository read at `master` (Conway `ProtVerLow=9`, `ProtVerHigh=11`;
Babbage 7–8; Alonzo 5–6 — `libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:95-133`).

Hash function throughout is **Blake2b-256** applied to raw bytes with **no CBOR wrapper**
(`libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:341-352`).

Conventions used below: all byte strings are hex; "PV" = major protocol version.

---

## A. Script integrity hash and language views

### SCR-01: `LangDepView` for PlutusV1 double-encodes BOTH the tag and the cost model
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras from Alonzo on; PlutusV1 only
- **Behaviour**: `getLanguageView` produces a `LangDepView {tag, params}` pair of *pre-encoded*
  byte strings. For PlutusV1 the tag is `serialize(serialize(PlutusV1))`, i.e. the CBOR
  byte-string wrapping of the 1-byte CBOR encoding of the language enum, and the params are
  `serialize(costModelEncoding)`, i.e. the CBOR byte-string wrapping of the encoded cost model.
  For V2/V3/V4 both are plain (single) encodings.
  - PlutusV1 `tag` = `4100` (bytes(1) `0x41`, then `encodeInt 0` = `0x00`).
  - PlutusV1 `params` = `bytes(n)` header + `9f <ints…> ff`.
  - PlutusV2 `tag` = `01`; PlutusV3 `tag` = `02`; PlutusV4 `tag` = `03`.
- **Naive-implementation trap**: encoding the language as a bare `uint` for V1 too, giving
  tag `00` instead of `4100`, and/or emitting the cost-model array directly instead of
  wrapping it in a byte string. Every PlutusV1 transaction's `scriptIntegrityHash` then
  mismatches.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:560`
  ```haskell
  getLanguageView pp lang =
    case lang of
      PlutusV1 ->
        LangDepView -- The silly double bagging is to keep compatibility with a past bug
          (serialize' version (serialize' version lang))
          (serialize' version costModelEncoding)
      PlutusV2 -> latestLangDepView
  ```
  Language enum encoding: `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:329-330`
  (`encCBOR = encodeEnum` → `encodeInt . fromEnum`), constructor order
  `PlutusV1|PlutusV2|PlutusV3|PlutusV4` at `Language.hs:273-278`.
- **Consequence if wrong**: wrong script integrity hash → `PPViewHashesDontMatch` /
  `ScriptIntegrityHashMismatch` for every V1 tx; chain divergence if the reimplementer
  instead *accepts* a hash the Haskell node rejects.
- **Test vector**: cost model params `[1,2,3]`:
  - V1: `tag=4100`, `params=459f010203ff`
  - V2: `tag=01`, `params=83010203`
  - V3: `tag=02`, `params=83010203`
  Ground truth: `getLanguageView pp PlutusV1` in GHCi, or the property test
  `eras/alonzo/impl/test/Test/Cardano/Ledger/Alonzo/Binary/CanonicalSpec.hs:46-53`
  which prints the base16 of `encodeLangViews`.
- **Existing golden data**: NONE (property test only, no fixed vector) — see SCR-05 vector below.

### SCR-02: PlutusV1 cost models use an **indefinite-length** CBOR array inside the language view
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras; PlutusV1 only
- **Behaviour**: inside `getLanguageView` the cost model for PlutusV1 is encoded with
  `encodeFoldableAsIndefLenList` → `9f … ff`. V2/V3/V4 use `encodeFoldableAsDefLenList`
  → `98 AF …` (175 params), `98 FB …` (251 params). This is a *different* function from the
  exported `Cardano.Ledger.Plutus.CostModels.encodeCostModel`, which is always definite-length
  and is used for protocol-parameter serialisation — the Alonzo module shadows the name with
  a local definition and does **not** import the exported one.
- **Naive-implementation trap**: reusing one "encode cost model" routine for both the pparams
  encoding and the language view; or using definite-length for V1 because "canonical CBOR".
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:539`
  ```haskell
  encodeCostModel cm =
    case getCostModelLanguage cm of
      -- In the Alonzo era, the map of languages to cost models was mistakenly encoded
      -- using an indefinite CBOR map (contrary to canonical CBOR, as intended) when
      -- computing the script integrity hash.
      PlutusV1 -> encodeFoldableAsIndefLenList encCBOR $ getCostModelParams cm
      PlutusV2 -> encodeFoldableAsDefLenList encCBOR $ getCostModelParams cm
  ```
  Contrast `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:486-489`
  (`-- | Encoding for the CostModel. Important to note that it differs from Encoding used
  by Cardano.Ledger.Alonzo.PParams.getLanguageView`).
- **Consequence if wrong**: wrong script integrity hash for every PlutusV1 transaction.
- **Test vector**: mainnet Alonzo-genesis PlutusV1 cost model (166 params, taken from
  `cardano-node/configuration/cardano/mainnet-alonzo-genesis.json`, ordered as in SCR-09):
  the V1 `params` byte string is 472 bytes long and begins
  `5901d5 9f 1a00030259 0001 01 1a00060bc7 19026d 0001 …` and ends `… 1a00330da7 0101 ff`.
  The full `encodeLangViews {PlutusV1}` is 475 bytes and begins
  `a1 4100 5901d5 9f 1a00030259 …`, with `blake2b256(langviews) =
  06cdc7fbb87818dc12ece66f8c6a0d87c6da73c9c0187643989c38ede88ad736`.
  Ground truth: recompute with `serialize' 5 (encodeLangViews (Set.singleton (getLanguageView pp PlutusV1)))`.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-alonzo-genesis.json`
  (cost model inputs), `cardano-ledger/eras/alonzo/test-suite/golden/mainnet-alonzo-genesis.json`.

### SCR-03: `encodeLangViews` sorts by **tag length first**, so PlutusV1 sorts *last*
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Babbage onwards (any tx using more than one Plutus language)
- **Behaviour**: the language views are emitted as a definite-length CBOR **map**
  (`encodeMapLen n`) with pre-encoded key/value pairs, sorted by `shortLex` on the *tag only*
  (shorter key first, then byte-wise lexicographic). Because the PlutusV1 tag is the 2-byte
  `4100` while V2/V3/V4 tags are the 1-byte `01`/`02`/`03`, **PlutusV1 sorts after all other
  languages**, even though its enum value is smallest.
- **Naive-implementation trap**: sorting by `Language` ordinal (V1, V2, V3) — the natural
  choice — produces `a1..`/`a2..` maps in the wrong order and a wrong hash for any tx that
  mixes PlutusV1 with V2/V3.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:576`
  ```haskell
  encodeLangViews views = encodeMapLen n <> foldMap encPair ascending
    where
      n = fromIntegral (Set.size views) :: Word
      ascending = sortBy (shortLex `on` tag) $ Set.toList views
      encPair (LangDepView k v) = encodePreEncoded k <> encodePreEncoded v
      shortLex a b
        | BS.length a < BS.length b = LT
        | BS.length a > BS.length b = GT
        | otherwise = compare a b
  ```
- **Consequence if wrong**: wrong script integrity hash for any tx that uses V1 + V2/V3.
- **Test vector**: with cost models `[1,2,3]` for both V1 and V2,
  `encodeLangViews {V1,V2}` = `a2 01 83010203 4100 459f010203ff`
  (note V2 first). The "obvious" wrong answer is `a2 4100 459f010203ff 01 83010203`.
- **Existing golden data**: `eras/alonzo/impl/test/Test/Cardano/Ledger/Alonzo/Binary/CanonicalSpec.hs`
  (property: the encoding is canonical CBOR).

### SCR-04: the script-integrity preimage is a bare **concatenation**, and empty `TxDats` contributes zero bytes
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo onwards
- **Behaviour**: `originalBytes (ScriptIntegrity redeemers dats langViews) =
  originalBytes redeemers <> (if dats is empty then "" else originalBytes dats) <> serialize (encodeLangViews langViews)`.
  There is no list/array/map wrapper around the three parts. An **empty** datum witness set
  contributes *nothing* — not `80`, not `a0`, not `d9010280`. An empty *redeemer* set, by
  contrast, still contributes its encoding (see SCR-05/SCR-06).
- **Naive-implementation trap**: CBOR-encoding a 3-tuple, or always emitting the empty datum
  set encoding.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:391`
  ```haskell
  instance Era era => SafeToHash (ScriptIntegrity era) where
    originalBytes (ScriptIntegrity m d l) =
      let dBytes = if null (d ^. unTxDatsL) then mempty else originalBytes d
          lBytes = serialize' (eraProtVerLow @era) (encodeLangViews l)
       in originalBytes m <> dBytes <> lBytes
  ```
- **Consequence if wrong**: wrong script integrity hash.
- **Test vector**: redeemers `a0` (empty Conway map), no datums, mainnet-genesis V1 cost model:
  preimage = `a0` ++ 475-byte langviews from SCR-02;
  `blake2b256` = `e7a07cfc7aba1cc927837866ac77b931d10955199c8766587df24a8f2575adb1`.
  With pre-PV9 empty redeemers `80`:
  `6c5f384a73bacc120b6b78c55d1078d0e422898b75b5434127ba028479747347`.
- **Existing golden data**: NONE at the hash level; `eras/*/impl/golden/tx.cbor` contain
  full transactions that exercise the field.

### SCR-05: the redeemers and datums fed into the hash are the **as-received wire bytes** (memoised), not a re-encoding
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo onwards
- **Behaviour**: `Redeemers` and `TxDats` are `MemoBytes` types; `originalBytes` returns the
  exact sub-slice of the transaction that was decoded. Re-serialising the decoded map/sets
  can differ (indefinite vs definite map, set tag `258` present or absent, non-canonical
  integer encodings, duplicate-key ordering). Concretely the redeemers wire form itself
  changed at PV9:
  - PV5–PV8: a **list** of `[tag, index, data, exUnits]` arrays.
  - PV9–PV11: a **map** from `[tag, index]` to `[data, exUnits]` (list form still *decodable*
    until PV12 where it is rejected).
  and `TxDats` is a set of `Data` values (with the `258` tag from PV9).
- **Naive-implementation trap**: reconstructing the bytes from a parsed model. A transaction
  whose redeemer map arrives with an indefinite-length header, or whose plutus_data set
  carries the `d9 0102` tag, hashes to something a re-encoder cannot reproduce.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:177`
  ```haskell
  -- | Note that 'Redeemers' are based on 'MemoBytes' since we must preserve
  -- the original bytes for the 'Cardano.Ledger.Alonzo.Tx.ScriptIntegrity'.
  ```
  Encoding split: `TxWits.hs:160-172`
  ```haskell
  instance AlonzoEraScript era => EncCBOR (RedeemersRaw era) where
    encCBOR (RedeemersRaw rs) =
      ifEncodingVersionAtLeast (natVersion @9) (encCBOR rs)
        (encodeFoldableEncoder keyValueEncoder $ Map.toAscList rs)
  ```
  Decoder accepting both shapes: `TxWits.hs:552-564`.
- **Consequence if wrong**: wrong script integrity hash on non-canonically encoded but valid
  transactions → the node rejects blocks the network accepts.
- **Test vector**: same redeemer content encoded as
  (a) `a1 8200 00 82 <data> 82 <mem> <steps>` and (b) the indefinite variant
  `bf 8200 00 82 … ff` must yield **different** script integrity hashes.
  Ground truth: decode both with `decodeFullAnnotator` and compare `originalBytes`.
- **Existing golden data**: `eras/alonzo/impl/golden/tx.cbor`, `eras/babbage/impl/golden/tx.cbor`,
  `eras/conway/impl/golden/tx.cbor`.

### SCR-06: the script integrity hash is absent iff **all three** of redeemers, datums and languages are empty
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo onwards
- **Behaviour**: `mkScriptIntegrity` returns `SNothing` only when the redeemer map is empty
  **and** the language-view set is empty **and** the datum map is empty. If, e.g., a tx has
  datum witnesses but no redeemers and no Plutus languages used, the hash **must be present**
  and is computed over `<empty redeemers bytes> <> <dats bytes> <> a0` (empty langviews map).
- **Naive-implementation trap**: "no redeemers → no script data hash", or "no Plutus scripts →
  no script data hash". Both are wrong: a Plutus-free tx carrying supplemental datums still
  needs a script data hash.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:413`
  ```haskell
  mkScriptIntegrity pp tx langs
    | null (txRedeemers ^. unRedeemersL)
    , null langViews
    , null (txDats ^. unTxDatsL) =
        SNothing
    | otherwise = SJust $ ScriptIntegrity txRedeemers txDats langViews
  ```
- **Consequence if wrong**: `PPViewHashesDontMatch` on valid transactions or acceptance of
  transactions the reference node rejects.
- **Test vector**: tx with one datum witness `d8799f80ff` (hash `h`), no redeemers, no scripts;
  Conway wire redeemers absent → memoised empty redeemers bytes `a0`; langviews `a0`.
  Preimage = `a0` ++ `d9010281 d8799f80ff` (the datum set) ++ `a0`.
- **Existing golden data**: NONE.

### SCR-07: the "hash mismatch" predicate failure changes constructor at PV11
- **Severity**: INTEROP
- **Applies to**: Alonzo onwards; behaviour switches at `pvMajor < 11`
- **Behaviour**: below PV11 the failure is `PPViewHashesDontMatch (Mismatch supplied expected)`
  (CBOR tag 4 in `AlonzoUtxowPredFailure`); from PV11 it is
  `ScriptIntegrityHashMismatch (Mismatch …) (StrictMaybe ByteString)` (CBOR tag 8 / Conway tag 18),
  where the extra field is the **expected preimage bytes** (`originalBytes <$> scriptIntegrity`).
- **Naive-implementation trap**: emitting one shape for all protocol versions; or omitting the
  preimage. `ledger-state`/node-to-client consumers decode by tag.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:294`
  ```haskell
  failureUnless
    (suppliedScriptIntegrityHash == computedScriptIntegrityHash)
    $ if pvMajor (pp ^. ppProtocolVersionL) < natVersion @11
      then PPViewHashesDontMatch mismatch
      else ScriptIntegrityHashMismatch mismatch expectedScriptIntegrity
  ```
- **Consequence if wrong**: node-to-client protocol divergence (not chain divergence).
- **Test vector**: at PV10 expect CBOR `[4, mismatch]`; at PV11 `[8, mismatch, bytes]` in Alonzo
  numbering, `[18, …]` in `ConwayUtxowPredFailure` (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxow.hs:256`).
- **Existing golden data**: NONE.

### SCR-08: a language with **no cost model** still produces a language view, encoded as CBOR `null`
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo onwards
- **Behaviour**: `getLanguageView` looks the language up in `costModelsValid`; if absent the
  encoded cost model is `encodeNull` = `f6`. For PlutusV1 that is then byte-wrapped, giving
  `params = 41f6`; for V2+ `params = f6`. Note this is a *different* code path from the one
  that rejects the transaction: a missing cost model surfaces as the `CollectError`
  `NoCostModel lang` during script collection (`Alonzo/Plutus/Evaluate.hs:159`), which is a
  UTXOS failure, but the language view computation itself never fails.
- **Naive-implementation trap**: skipping the language entirely, or throwing.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:572`
  ```haskell
      costModel = Map.lookup lang (costModelsValid $ pp ^. ppCostModelsL)
      costModelEncoding = serialize' version $ maybe encodeNull encodeCostModel costModel
  ```
- **Consequence if wrong**: divergent hash / divergent failure classification during the
  window where a new language is used before its cost model is in the pparams.
- **Test vector**: `encodeLangViews {V1 with no cost model}` = `a1 4100 41f6`;
  `{V2 with no cost model}` = `a1 01 f6`.
- **Existing golden data**: NONE.

---

## B. Cost models

### SCR-09: cost model parameters are a **positional list**; the order comes from Plutus, and six PlutusV1 genesis names are legacy aliases
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras
- **Behaviour**: on the wire and in the language view a cost model is just `[int]`. The
  positional order is `P.showParamName <$> [minBound .. maxBound :: PVn.ParamName]` — the
  Plutus enum, which is alphabetical in the *current* parameter names. Genesis files express
  the PlutusV1 model as a **map** keyed by six **legacy** names, which the ledger maps back:
  `blake2b-*` ↔ `blake2b_256-*`, `verifySignature-*` ↔ `verifyEd25519Signature-*`.
- **Naive-implementation trap**: sorting the genesis JSON keys and taking the values. For the
  current mainnet PlutusV1 model this happens to give the same list (verified: sorting by the
  legacy names and by the modern names yields identical value sequences), but the *rule* is
  "sort by the modern Plutus name, look up by the legacy name", and that equality is not
  guaranteed for other parameter sets. Also: the ledger stores `cmValues` verbatim and hashes
  those, so an off-by-one in the order silently changes the script integrity hash *and* the
  script costs.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:243`
  ```haskell
  -- | There is a difference in 6 parameter names between the ones appearing alonzo genesis
  -- files and the values returned by plutus via `P.showParamName` on the `ParamName` enum.
  plutusV1ParamNames =
    map (\newName -> Map.findWithDefault newName newName oldNewMapping) newNames
  ```
  and `CostModels.hs:205-215` (`costModelFromMap` traverses `costModelInitParamNames lang`).
- **Consequence if wrong**: wrong script integrity hash and wrong ExUnits accounting → chain divergence.
- **Test vector**: mainnet Alonzo genesis PlutusV1 map → 166-element list beginning
  `[197209, 0, 1, 1, 396231, 621, 0, 1, 150000, 1000, 0, 1, …]` (addInteger cpu intercept/slope,
  addInteger mem intercept/slope, appendByteString cpu intercept/slope, …).
  Ground truth: `costModelFromMap PlutusV1 <map>` then `getCostModelParams`.
- **Existing golden data**: `cardano-ledger/eras/alonzo/test-suite/golden/mainnet-alonzo-genesis.json`;
  positional arrays in `cardano-node/cardano-testnet/test/cardano-testnet-test/files/golden/queries/protocolParametersFileOut.json`
  (166/175/251 elements for V1/V2/V3).

### SCR-10: **too few** parameters — hard decode failure before PV9, silently accepted from PV9 (missing params default to `maxBound`)
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: `decodeCostModel`/`decodeCostModels`, split at decoder version 9 (Conway)
- **Behaviour**:
  - Decoder version < 9: `decodeCostModelLegacy` requires exactly
    `costModelInitParamCount lang` entries and fails the whole decode otherwise, and refuses
    any language `> PlutusV2`.
  - Decoder version ≥ 9: any `[int]` is accepted. `mkCostModel` calls Plutus
    `mkEvaluationContext`, which **succeeds with a warning** on too few parameters, filling
    the missing ones with `maxBound`. The resulting cost model lands in `costModelsValid`,
    and the *supplied* (short) list is what gets hashed into the language view.
- **Naive-implementation trap**: assuming a fixed 166/175/251 length forever, or rejecting
  short lists in Conway. A Conway pparams update that shortens a cost model is *valid*,
  changes the language view bytes, and makes all affected builtins effectively infinitely
  expensive rather than failing.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:105`
  ```haskell
  , cmValues :: ![Int64]
  -- ^ We retain the original values for parameters for the purpose of
  -- reserialization. Starting with the Conway era there might not be the exact number
  -- of parameters in this list that Plutus' smart constructor `mkEvaluationContext`
  -- expects. … When less than the expected number is
  -- supplied, `maxBound` will be used instead by the Plutus smart constructor.
  ```
  and the confirming test `cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/CostModelsSpec.hs:76`
  ```haskell
    -- pre-Conway we are failing when deserializing underspecified costmodels
    if eraProtVerHigh @era < natVersion @9
      then do expectDeserialiseFailure cmDecoded (Just "CostModels")
      else do cmRes <- expectRight cmDecoded
              cmRes `shouldSatisfy` not . null . costModelsValid
  ```
  (Note: `docs/adr/2022-12-05_006-cost-model-serialization.md` states the *opposite*
  ("it will return an error message") — the ADR is stale; the code and test win.)
- **Consequence if wrong**: pparams-update rejected/accepted differently → chain divergence at
  the epoch boundary.
- **Test vector**: `{0: [1,2,3]}` as `costModels` in a PParamsUpdate. At decoder version 8 →
  decode failure `"CostModels"`. At decoder version 9 → `costModelsValid = {PlutusV1: [1,2,3]}`,
  `costModelsUnknown = {}`; and `getLanguageView` for V1 then yields `params = 459f010203ff`.
- **Existing golden data**: `eras/alonzo/impl/testlib/.../CostModelsSpec.hs` (property tests).

### SCR-11: **extra** parameters are stored verbatim, hashed, and ignored by the evaluator
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Conway (decoder ≥ 9) onwards
- **Behaviour**: a longer-than-expected list is accepted; Plutus ignores the extra entries
  (warning `CMTooManyParamsWarn`), but the ledger keeps `cmValues` = the full supplied list.
  `flattenCostModels` re-serialises the full list, and `getLanguageView` hashes the full list.
  So two nodes with different Plutus versions still agree on the hash, which is exactly why
  the raw values are retained.
- **Naive-implementation trap**: truncating to the known parameter count when storing, then
  re-serialising the truncated list → different pparams hash, different language view.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:446`
  ```haskell
  flattenCostModels (CostModels validCostModels unknownCostModels) =
    Map.foldrWithKey (\lang cm -> Map.insert (languageToWord8 lang) (cmValues cm))
      unknownCostModels validCostModels
  ```
  plus `CostModels.hs:274-281` (`-- Note that we always retain the original values that were supplied.`).
- **Consequence if wrong**: divergent language view after a "new builtin" pparams update.
- **Test vector**: PlutusV2 with 176 params → `costModelsValid` contains all 176;
  `getLanguageView pp PlutusV2` emits `98 B0 <176 ints>`, not `98 AF <175 ints>`.
- **Existing golden data**: NONE.

### SCR-12: cost models for **unknown** languages round-trip through `costModelsUnknown`, and an update erases the unknown entry for a language that becomes valid
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Conway (decoder ≥ 9) onwards
- **Behaviour**: `mkCostModelsLenient` keys on `Word8`; if `mkLanguageEnum` does not recognise
  the byte, the list is stored in `_costModelsUnknown` untouched and re-emitted by
  `flattenCostModels`. `updateCostModels` unions the new valid models over the old, then
  removes from the unknown map every key that is now valid:
  `Map.union modUnk oldUnk Map.\\ Map.mapKeys languageToWord8 newValid`.
  Note the **union direction**: `Map.union modValid oldValid` — the update wins per language,
  and languages absent from the update keep their old model.
- **Naive-implementation trap**: dropping unknown-language cost models (breaks the pparams hash
  and the ledger-state serialisation), or replacing the whole map instead of merging per language.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:404`
  ```haskell
  updateCostModels (CostModels oldValid oldUnk) (CostModelsUpdate (CostModels modValid modUnk)) =
    CostModels newValid (Map.union modUnk oldUnk Map.\\ Map.mapKeys languageToWord8 newValid)
    where newValid = Map.union modValid oldValid
  ```
- **Consequence if wrong**: divergent protocol parameters after a hard fork that introduces a
  new Plutus version.
- **Test vector**: old = `{0: [..166..], 9: [7,7]}`; update = `{9: [1,2]}` where `9` is not a
  known language → result unknown = `{9: [1,2]}`. If `9` later becomes `PlutusV…`, the update
  makes it valid and the unknown entry disappears.
- **Existing golden data**: `eras/alonzo/impl/testlib/.../CostModelsSpec.hs:91-110`.

### SCR-13: per-language parameter counts and the language-availability gate
- **Severity**: VALIDITY
- **Applies to**: all eras
- **Behaviour**: `costModelInitParamCount`: PlutusV1 = 166, PlutusV2 = 175, PlutusV3 = 251,
  PlutusV4 = 251 (provisional). These are only the *initial* counts (used by genesis parsing
  and by the pre-PV9 decoder); the on-chain length may drift (SCR-10/11).
  Separately, `guardPlutus` refuses to *decode* a script of a language before its protocol
  version: V1 ≥ 5, V2 ≥ 7, V3 ≥ 9, V4 ≥ 12.
- **Naive-implementation trap**: hard-coding 166/175/251 as a validation rule in Conway;
  or allowing a PlutusV3 script witness in Babbage.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:233`
  ```haskell
  costModelInitParamCount lang =
    case lang of
      PlutusV1 -> 166
      PlutusV2 -> 175
      PlutusV3 -> 251
  ```
  and `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:643`
  ```haskell
  guardPlutus lang =
    let v = case lang of
          PlutusV1 -> natVersion @5
          PlutusV2 -> natVersion @7
          PlutusV3 -> natVersion @9
          PlutusV4 -> natVersion @12
     in unlessDecoderVersionAtLeast v $ fail (...)
  ```
- **Consequence if wrong**: transactions accepted/rejected differently across the HF boundary.
- **Test vector**: a witness script `[2, h'...']` (PlutusV3) decoded at protocol version 8 →
  `"PlutusV3 is not supported until Version 9 major protocol version"`.
- **Existing golden data**: `eras/*/impl/golden/translations.cbor` include per-era language sets.

---

## C. ExUnits

### SCR-14: `ExUnits` has **no total order**; all limit checks are pointwise
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo onwards
- **Behaviour**: `pointWiseExUnits (<=) a b` is `a.mem <= b.mem && a.steps <= b.steps`.
  Both `maxTxExUnits` (UTXO rule) and `maxBlockExUnits` (BBODY rule) use it. `ExUnits` is
  deliberately without an `Ord` instance; `OrdExUnits` (used only so predicate failures can
  derive `Ord`) compares mem first then steps and is *not* the validation semantics.
- **Naive-implementation trap**: comparing `mem + steps`, or comparing lexicographically, or
  using the `OrdExUnits` order for the limit check.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:148`
  ```haskell
  -- | It is deliberate that there is no `Ord` instance for `ExUnits`. Use this function to
  --   compare if one `ExUnit` is pointwise compareable to another.
  pointWiseExUnits f ex1 ex2 = getAll (zipSemiExUnits (\x y -> All (f x y)) ex1 ex2)
  ```
  Uses: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:472-476`,
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Bbody.hs:167-176`.
- **Consequence if wrong**: transactions/blocks wrongly accepted or rejected → chain divergence.
- **Test vector**: `maxTxExUnits = {mem: 14000000, steps: 10000000000}`, tx total
  `{mem: 14000001, steps: 1}` → `ExUnitsTooBigUTxO`. Sum-based comparison would pass.
- **Existing golden data**: NONE.

### SCR-15: `totExUnits` sums the redeemer-declared budgets, **not** measured usage; block total includes phase-2-invalid transactions
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo onwards
- **Behaviour**: `totExUnits tx = foldMap snd (redeemers)` — the values the *builder* wrote
  into the redeemer entries. `ExUnits`'s `Semigroup` is pointwise addition (via `Measure`).
  The BBODY check folds `totExUnits` over **every** transaction in the block, including
  transactions whose `isPhase2Valid` flag is `Phase2Invalid` (whose scripts never run to
  completion). The same declared budgets also feed `txscriptfee`, hence the minimum fee.
- **Naive-implementation trap**: summing the *actual* budget consumed by the evaluator, or
  skipping invalid transactions in the block total.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:460`
  ```haskell
  totExUnits tx = foldMap snd $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL
  ```
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Bbody.hs:167`
  ```haskell
  validateExUnits txs ppMax =
    let txTotal = foldMap totExUnits txs
     in pointWiseExUnits (<=) txTotal ppMax ?! injectFailure (TooManyExUnits ...)
  ```
- **Consequence if wrong**: divergent block validity.
- **Test vector**: block with two txs, redeemer budgets `{mem 5, steps 5}` each, one flagged
  invalid; `maxBlockExUnits = {mem 9, steps 100}` → `TooManyExUnits` (supplied `{10,10}`).
- **Existing golden data**: NONE.

### SCR-16: `ExUnits` fields are `Natural` on the wire but bounded by `maxBound :: Int64`
- **Severity**: VALIDITY
- **Applies to**: decoder; the bound check is unconditional, the record-length check tightens at PV12
- **Behaviour**: both fields decode as `Word64` and are rejected with
  `DecoderErrorCustom "ExUnits field" "values must not exceed maxBound :: Int64"` when
  `> 2^63 - 1`. They are then held as unbounded `Natural`, so **addition never overflows** —
  a block of many transactions can total more than `2^64` and the comparison still works on
  big integers. From PV12 the decoder also enforces a definite 2-element record.
- **Naive-implementation trap**: using Java `long` for accumulation (overflow wraps and a block
  over the limit passes), or rejecting values above `2^63-1` at accumulation time rather than
  at decode time.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:208`
  ```haskell
  instance DecCBOR ExUnits where
    decCBOR = ifDecoderVersionAtLeast (natVersion @12) decodeExUnits $ ...
      decNat = do
        x <- decCBOR
        when (x > fromIntegral (Prelude.maxBound :: Int64))
          (cborError $ DecoderErrorCustom "ExUnits field" "values must not exceed maxBound :: Int64")
  ```
- **Consequence if wrong**: overflow → a block exceeding `maxBlockExUnits` is accepted.
- **Test vector**: redeemer exUnits `[9223372036854775808, 0]` → decode failure.
  Two redeemers each `[9223372036854775807, 0]` → total `18446744073709551614`, which must
  compare greater than any plausible `maxBlockExUnits` (a `uint64` accumulator wraps to `-2`).
- **Existing golden data**: NONE.

### SCR-17: `txscriptfee` rounds **up** on the sum, not per component
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo onwards
- **Behaviour**: `ceiling (mem * priceMemory + steps * priceSteps)` on exact rationals.
  `Prices` are `NonNegativeInterval`s, i.e. exact `Rational`s decoded from CBOR tag-30
  rationals — not floating point.
- **Naive-implementation trap**: `ceil(mem*pm) + ceil(steps*ps)`, or `double` arithmetic.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:198`
  ```haskell
  txscriptfee Prices {prMem, prSteps} ExUnits {exUnitsMem = m, exUnitsSteps = s} =
    Coin $ ceiling $ (fromIntegral m * unboundRational prMem)
          + (fromIntegral s * unboundRational prSteps)
  ```
- **Consequence if wrong**: `FeeTooSmallUTxO` divergence.
- **Test vector**: mainnet prices `priceMemory = 577/10000`, `priceSteps = 721/10000000`,
  `ExUnits {mem = 1, steps = 1}` → `577/10000 + 721/10000000 = 577721/10000000` → `ceiling` = `1`.
  Per-component ceiling gives `1 + 1 = 2`.
- **Existing golden data**: NONE.

---

## D. Script context / `TxInfo` translation

### SCR-18: Alonzo PlutusV1 **silently drops** Byron inputs and Byron outputs from the context; every later era raises a translation error
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: AlonzoEra + PlutusV1 (the bug); Babbage/Conway raise `ByronTxOutInContext`
- **Behaviour**: in `AlonzoEra`, `toPlutusTxInfo @PlutusV1` builds
  `txInfoInputs = catMaybes txInsMaybes` and `txInfoOutputs = mapMaybe transTxOut …`, where
  `transTxOut` returns `Nothing` for a bootstrap (Byron) address. So a Byron input/output is
  invisible to the script — the input list is *shorter* than the tx's inputs, and the indices
  the script sees shift. From Babbage on, `transTxOutV1`/`transTxOutV2` return
  `Left (ByronTxOutInContext src)`, a **translation failure**, which is a phase-2 failure.
  The type family even encodes this: `PlutusTxInInfo AlonzoEra PlutusV1 = Maybe PV1.TxInInfo`.
- **Naive-implementation trap**: erroring in Alonzo, or filtering in Babbage.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:151`
  ```haskell
          { -- A mistake was made in Alonzo of filtering out Byron addresses, so we need to
            -- preserve this behavior by only retaining the Just case:
            PV1.txInfoInputs = catMaybes txInsMaybes
          , PV1.txInfoOutputs = mapMaybe transTxOut $ F.toList (txBody ^. outputsTxBodyL)
  ```
  Type family: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Context.hs:277-284`.
  Babbage: `eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:126-133`.
- **Consequence if wrong**: script wrongly succeeds/fails on historical Alonzo blocks.
- **Test vector**: Alonzo tx spending one Byron UTxO and one Shelley UTxO, with a PlutusV1
  spending script on the Shelley one. `txInfoInputs` must have length **1**.
- **Existing golden data**: `cardano-ledger/eras/alonzo/impl/golden/translations.cbor`
  (`(ProtVer, SupportedLanguage, UTxO, Tx, PlutusPurpose AsIx) -> TxInfo`; see
  `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Translation/TranslationInstance.hs:52-59`).
  **This is the single most reusable artefact for TxInfo conformance** — 2.8 MB Alonzo,
  3.8 MB Babbage, 5.9 MB Conway, 5.7 MB Dijkstra.

### SCR-19: PlutusV1/V2 in **Babbage**: reference inputs, inline datums and reference scripts are translation *failures*, with distinct error constructors
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: BabbageEra
- **Behaviour**: for PlutusV1 in Babbage:
  - any non-empty `referenceInputs` → `ReferenceInputsNotSupported (Set TxIn)` (tag 6)
  - any spent/created output with an inline datum → `InlineDatumsNotSupported TxOutSource` (tag 4)
  - any spent/created output with a reference script → `ReferenceScriptsNotSupported TxOutSource` (tag 5)
  - Byron address → `ByronTxOutInContext TxOutSource` (tag 0)
  The `TxOutSource` is `TxOutFromInput txIn` or `TxOutFromOutput txIx` and is part of the
  serialised failure. PlutusV2 in Babbage tolerates all of these.
- **Naive-implementation trap**: treating "V1 can't see it" as "omit the field". The whole
  script context construction fails, which makes the *transaction* fail phase 2 (not just the
  one script), and the error must carry the exact source.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:126`
  ```haskell
  transTxOutV1 txOutSource txOut = do
    when (isSJust (txOut ^. referenceScriptTxOutL)) $
      Left $ inject $ ReferenceScriptsNotSupported @era txOutSource
    when (isSJust (txOut ^. dataTxOutL)) $
      Left $ inject $ InlineDatumsNotSupported @era txOutSource
  ```
  and `TxInfo.hs:345`
  ```haskell
        refInputs = txBody ^. referenceInputsTxBodyL
      unless (Set.null refInputs) $ Left (ReferenceInputsNotSupported refInputs)
  ```
  Tags: `TxInfo.hs:292-307`.
- **Consequence if wrong**: script wrongly succeeds; wrong node-to-client failure.
- **Test vector**: Babbage tx, one PlutusV1 spending script, one reference input →
  `BadTranslation (ReferenceInputsNotSupported {txin})`, CBOR `[3, [6, <set>]]`
  (`CollectError` tag 3 wrapping `BabbageContextError` tag 6).
- **Existing golden data**: `eras/babbage/impl/golden/translations.cbor`.

### SCR-20: PlutusV1 in **Conway** drops the reference-script restriction but keeps the inline-datum one, and *validates* reference inputs it does not expose
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: ConwayEra + PlutusV1
- **Behaviour**: Conway's own `transTxOutV1` checks **only** the inline datum (no
  `ReferenceScriptsNotSupported`). And the V1 `toPlutusTxInfo` runs
  `mapM_ (transTxInInfoV1 ltiUTxO) (Set.toList referenceInputs)` — the reference inputs are
  translated purely for their *side effects* (so a Byron or inline-datum reference input still
  fails translation) but are **not** placed in `PV1.TxInfo`, which has no such field.
- **Naive-implementation trap**: reusing the Babbage V1 translation in Conway (a V1 script
  spending a UTxO that carries a reference script would then wrongly fail); or skipping
  reference inputs entirely for V1 in Conway (a Byron reference input would then wrongly pass).
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:331`
  ```haskell
  transTxOutV1 txOutSource txOut = do
    when (isSJust (txOut ^. dataTxOutL)) $ do
      Left $ inject $ InlineDatumsNotSupported @era txOutSource
    case Alonzo.transTxOut txOut of
      Nothing -> Left $ inject $ ByronTxOutInContext @era txOutSource
  ```
  and `TxInfo.hs:426`
  ```haskell
      inputs <- mapM (transTxInInfoV1 ltiUTxO) (Set.toList (txBody ^. inputsTxBodyL))
      mapM_ (transTxInInfoV1 ltiUTxO) (Set.toList (txBody ^. referenceInputsTxBodyL))
  ```
- **Consequence if wrong**: V1 scripts succeed/fail differently in Conway than in Babbage.
- **Test vector**: Conway tx with a PlutusV1 spending script and a reference input whose output
  has a reference script but no inline datum → translation **succeeds** (in Babbage it would
  have failed). Same with an inline datum on the reference input → `InlineDatumsNotSupported`.
- **Existing golden data**: `eras/conway/impl/golden/translations.cbor`.

### SCR-21: PlutusV1/V2 in Conway reject Conway-only *body fields*, with one error each and a fixed check order
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: ConwayEra + PlutusV1/PlutusV2
- **Behaviour**: `guardConwayFeaturesForPlutusV1V2` runs before anything else and fails, in this
  order, on: non-empty voting procedures (`VotingProceduresFieldNotSupported`, tag 12),
  non-empty proposal procedures (tag 13), `treasuryDonation /= Coin 0` (tag 14), and
  `currentTreasuryValue = SJust _` (tag 11). A Conway-only **certificate** in a V1/V2 context
  fails separately with `CertificateNotSupported txCert` (tag 9) from `transTxCertV1V2`, and a
  Conway-only **purpose** (voting/proposing) with `PlutusPurposeNotSupported` (tag 10).
  Note `RegDepositTxCert`/`UnRegDepositTxCert` *are* translated for V1/V2 — as
  `DCertDelegRegKey`/`DCertDelegDeRegKey`, dropping the deposit.
- **Naive-implementation trap**: one generic "Conway feature" error; or reporting the checks in
  a different order (the first failure is the one reported, `Either` short-circuits here).
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:376`
  ```haskell
  guardConwayFeaturesForPlutusV1V2 tx = do
    ...
    unless (null $ unVotingProcedures votingProcedures) $ Left $ inject $ VotingProceduresFieldNotSupported @era votingProcedures
    unless (null proposalProcedures) $ Left $ inject $ ProposalProceduresFieldNotSupported @era proposalProcedures
    unless (treasuryDonation == Coin 0) $ Left $ inject $ TreasuryDonationFieldNotSupported @era treasuryDonation
  ```
  and `TxInfo.hs:406-413` (`transTxCertV1V2`), `TxInfo.hs:765-770` (`transPlutusPurposeV1V2`).
- **Consequence if wrong**: V1/V2 scripts succeed in a tx the reference node fails.
- **Test vector**: Conway tx with a V2 spending script and `treasuryDonation = 1` →
  `BadTranslation (TreasuryDonationFieldNotSupported (Coin 1))` = CBOR `[3, [14, 1]]`.
- **Existing golden data**: `eras/conway/impl/golden/translations.cbor`.

### SCR-22: PlutusV3 in Conway: certificate deposits are **omitted during the bootstrap phase** (`pvMajor == 9` exactly)
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: ConwayEra + PlutusV3, protocol major version 9 only
- **Behaviour**: `hardforkConwayBootstrapPhase pv = pvMajor pv == natVersion @9` — an
  *equality*, not `<=`. During PV9 `RegDepositTxCert`/`UnRegDepositTxCert` translate to
  `TxCertRegStaking cred Nothing` / `TxCertUnRegStaking cred Nothing`; from PV10 the deposit is
  included. This reproduces a bug that was exercised on mainnet and can never be removed.
  (`RegTxCert`/`UnRegTxCert` — the deposit-less patterns — always translate to `Nothing`.)
- **Naive-implementation trap**: `pv < 10` (equivalent here but wrong if PV8 were ever passed),
  or omitting the special case altogether.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:581`
  ```haskell
  -- | In protocol version 9, a bug in `RegTxCert` and `UnRegTxCert` pattern definitions was causing
  -- the deposit in `RegDepositTxCert` and `UnRegDepositTxCert` to be omitted.  We need to keep this
  -- behavior for version 9, ... It has been confirmed that this buggy behavior for protocol
  -- version 9 has been exercised on Mainnet, therefore this conditional translation can never be
  -- removed for Conway era (#4863)
  ```
  Definition: `eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:257-258`.
- **Consequence if wrong**: script wrongly succeeds/fails on PV9 Conway history.
- **Test vector**: `RegDepositTxCert cred (Coin 2000000)` at `ProtVer 9 0` →
  `TxCertRegStaking cred Nothing`; at `ProtVer 10 0` →
  `TxCertRegStaking cred (Just (Lovelace 2000000))`.
- **Existing golden data**: `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/TxInfoSpec.hs:43-59`.

### SCR-23: PlutusV3 in Conway rejects a reference input that is also a spending input — but only from PV11
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: ConwayEra + PlutusV3, `pvMajor >= 11`
- **Behaviour**: `checkReferenceInputsNotDisjointFromInputs` fails with
  `ReferenceInputsNotDisjointFromInputs (NonEmpty TxIn)` (tag 15) if `inputs ∩ referenceInputs`
  is non-empty. Critically it runs **after** both input lists have already been translated, so a
  missing-UTxO error wins over it. In PV9/PV10 the overlap is legal in the V3 context — and the
  *UTXO*-level check `disjointRefInputs` (Babbage `BabbageNonDisjointRefInputs`) is active
  exactly for `Babbage < pv < 11`, i.e. PV9 and PV10, and is switched **off** again at PV11.
- **Naive-implementation trap**: a single "inputs and reference inputs must be disjoint" rule
  applied uniformly. The rule moves from the UTXO rule (PV9–10, phase 1) to the V3 context
  translation (PV11+, phase 2) — different failure, different collateral consequences.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:521`
  ```haskell
      when (pvMajor ltiProtVer >= natVersion @11) $ checkReferenceInputsNotDisjointFromInputs txBody
  ```
  and `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:222`
  ```haskell
  disjointRefInputs pp inputs refInputs =
    when ( pvMajor (pp ^. ppProtocolVersionL) > eraProtVerHigh @BabbageEra
             && pvMajor (pp ^. ppProtocolVersionL) < natVersion @11 )
      (failureOnNonEmpty common BabbageNonDisjointRefInputs)
  ```
- **Consequence if wrong**: at PV11 a tx that should fail phase 2 (collateral forfeited) either
  passes, or fails phase 1 (no collateral taken) — different UTxO outcome, chain divergence.
- **Test vector**: PV10 Conway tx with `inputs = {i}`, `referenceInputs = {i}` →
  `BabbageNonDisjointRefInputs [i]` (phase 1). Same tx at PV11 with a V3 script →
  `CollectErrors [BadTranslation (ReferenceInputsNotDisjointFromInputs (i :| []))]`.
  With no V3 script at PV11 → **accepted**.
- **Existing golden data**: `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:146`.

### SCR-24: `txInfoMint` carries an explicit **zero-lovelace** entry
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras, PlutusV1/V2 (`transMintValue`); PlutusV3 uses `MintValue` from the
  same `Value` and drops the ada entry only via `PV1.getValue`
- **Behaviour**: `transMintValue m = transCoinToValue zero <> transMultiAsset m` — the ledger
  mint field is a `MultiAsset` (no ada), but the Plutus `Value` handed to V1/V2 scripts is
  prefixed with an ada entry of quantity **0**, because the field used to be a `MaryValue`.
  Scripts that enumerate the mint map see `{"": {"": 0}, policy: {...}}`.
- **Naive-implementation trap**: building the mint `Value` from the multi-asset map only —
  `Value.flattenValue`, `AssocMap.toList` and `length` on the mint map then differ, and
  real-world minting policies do inspect it.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:369`
  ```haskell
  -- | Hysterical raisins:
  -- Previously transaction body contained a mint field with MaryValue instead of a
  -- MultiAsset, ... However, if we don't preserve previous translation, scripts that
  -- previously succeeded will fail.
  transMintValue m = transCoinToValue zero <> transMultiAsset m
  ```
  V3: `eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:573-574`
  (`transMintValue = PV3.UnsafeMintValue . PV1.getValue . Alonzo.transMultiAsset` — **no** zero entry).
- **Consequence if wrong**: minting scripts wrongly succeed/fail.
- **Test vector**: mint `{policy P: {token T: 5}}`. V1/V2 `txInfoMint` =
  `Value [( "", [("",0)] ), (P, [(T,5)])]`; V3 `txInfoMint` = `MintValue [(P,[(T,5)])]`.
- **Existing golden data**: `eras/*/impl/golden/translations.cbor`.

### SCR-25: `validityInterval` → POSIX range: the **upper bound is inclusive** when there is no lower bound, in Alonzo and Babbage only
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo + Babbage (all languages) vs Conway onwards (all languages)
- **Behaviour**:
  | `(invalidBefore, invalidHereafter)` | Alonzo/Babbage POSIX range | Conway+ POSIX range |
  |---|---|---|
  | `(◇, ◇)` | `always` = `[-∞, +∞]` both inclusive | same |
  | `(i, ◇)` | `[t(i), +∞]`, lower **closed** | same |
  | `(◇, j)` | `PV1.to t(j)` = `[-∞, t(j)]`, upper **CLOSED** | `[-∞, t(j))`, upper **open** |
  | `(i, j)` | `[t(i), t(j))`, lower closed, upper open | same |
  The Alonzo/Babbage `(◇, j)` case is asymmetric with the `(i, j)` case; Conway fixed it.
- **Naive-implementation trap**: using one formula for all four cases (`from`/`to`
  interval combination), which is what any sane implementation does — and it is wrong for
  Alonzo and Babbage history, and wrong for Conway if you copy the Alonzo code.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:291`
  ```haskell
  transValidityInterval _ epochInfo systemStart = \case
    ValidityInterval SNothing SNothing -> pure PV1.always
    ValidityInterval (SJust i) SNothing -> PV1.from <$> transSlotToPOSIXTime i
    ValidityInterval SNothing (SJust i) -> PV1.to <$> transSlotToPOSIXTime i
    ValidityInterval (SJust i) (SJust j) -> do
      ...
      pure $ PV1.Interval (PV1.lowerBound t1) (PV1.strictUpperBound t2)
  ```
  vs `eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:834`
  ```haskell
    ValidityInterval SNothing (SJust i) -> do
      t <- transSlotToPOSIXTime i
      pure $ PV1.Interval (PV1.LowerBound PV1.NegInf True) (PV1.strictUpperBound t)
  ```
  (Babbage reuses the Alonzo function: `eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:349,391`.)
- **Consequence if wrong**: any script doing `contains (to deadline) txInfoValidRange` or
  `before deadline range` changes result at the boundary slot → script wrongly succeeds/fails.
- **Test vector**: `systemStart = 0`, `slotLength = 1s`, `ValidityInterval SNothing (SJust 40)`:
  - Conway: `Interval (LowerBound NegInf True) (UpperBound (Finite (POSIXTime 40000)) False)`
  - Alonzo/Babbage: `Interval (LowerBound NegInf True) (UpperBound (Finite (POSIXTime 40000)) True)`
- **Existing golden data**: `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/TxInfoSpec.hs:83-99`
  (Conway case, exact); `eras/alonzo/impl/golden/translations.cbor` and
  `eras/babbage/impl/golden/translations.cbor` for the legacy case.

### SCR-26: slot → POSIX time is `truncate(seconds * 1000)` on an exact rational, via `epochInfoSlotToUTCTime`
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras
- **Behaviour**: `slotToPOSIXTime ei sysStart s =
  POSIXTime (truncate (nominalDiffTimeToSeconds (utcTimeToPOSIXSeconds t) * 1000))` where
  `t = epochInfoSlotToUTCTime ei sysStart s`. The intermediate is `NominalDiffTime`
  (pico-second `Fixed E12`), so the arithmetic is exact rational, and the final conversion
  **truncates toward zero**, it does not round. The epoch info is the *forecast-extended*
  one; a slot past the forecast horizon yields `Left`, translated to
  `TimeTranslationPastHorizon Text` (`AlonzoContextError` tag 7).
- **Naive-implementation trap**: `Math.round`, or `double` seconds, or ignoring the fact that
  slot lengths can be fractional seconds in an era (Byron era slot length 20s vs Shelley 1s
  means the sum over eras must be computed per-era, not `systemStart + slot * slotLength`).
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/TxInfo.hs:164`
  ```haskell
  slotToPOSIXTime ei sysS s = do
    PV1.POSIXTime . (truncate . (* 1000)) . nominalDiffTimeToSeconds . utcTimeToPOSIXSeconds
      <$> epochInfoSlotToUTCTime ei sysS s
  ```
  Horizon failure surface: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:302-305`
  and the phase-1 guard `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:390-398`
  (`OutsideForecast`, only checked when the tx has redeemers **and** an `invalidHereafter`).
- **Consequence if wrong**: every time-locked script off by 1 ms; or a past-horizon
  transaction is accepted.
- **Test vector**: `systemStart = 0`, `EpochSize 100`, `slotLength = 1s`, slot `40` →
  `POSIXTime 40000`. With `slotLength = 0.1s` and slot `7` → `700`.
  Mainnet: `systemStart = 1506203091s`, Byron 21600 slots/epoch at 20 s for 208 epochs,
  Shelley 1 s → slot 4492800 (Shelley start) → `POSIXTime 1596059091000`.
- **Existing golden data**: `eras/conway/impl/testlib/.../TxInfoSpec.hs:95-99`.

### SCR-27: required signers appear in the context in **key-hash byte order**, and are also witness-required
- **Severity**: VALIDITY
- **Applies to**: Alonzo onwards, all languages
- **Behaviour**: `txInfoSignatories = transKeyHash <$> Set.toList (reqSignerHashes)` — a
  `Set (KeyHash Guard)`, so the list is sorted by the raw 28-byte Blake2b-224 hash,
  ascending, deduplicated. This is *not* the order they appear in the CBOR set on the wire
  (although the wire form is also a set, a decoder must not preserve wire order). Separately,
  `getAlonzoWitsVKeyNeeded` unions the required signers into the needed-VKey-witness set, so
  every required signer must actually sign.
- **Naive-implementation trap**: preserving the CBOR array order, or including duplicates.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:344`
  ```haskell
  transTxBodyReqSignerHashes txBody = transKeyHash <$> Set.toList (txBody ^. reqSignerHashesTxBodyG)
  ```
  and `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:426`
  ```haskell
  getAlonzoWitsVKeyNeeded certState utxo txBody =
    getShelleyWitsVKeyNeeded certState utxo txBody
      `Set.union` Set.map asWitness (txBody ^. reqSignerHashesTxBodyG)
  ```
- **Consequence if wrong**: `txSignedBy`-style checks and index-based signature checks in
  scripts break.
- **Test vector**: `reqSignerHashes` encoded on the wire as `[hB, hA]` with `hA < hB` →
  `txInfoSignatories = [hA, hB]`.
- **Existing golden data**: `eras/*/impl/golden/translations.cbor`.

### SCR-28: `txInfoData` and `txInfoWdrl` are ordered by ledger `Ord`, not by wire order
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras and languages
- **Behaviour**: `txInfoData = transDataPair <$> Map.toList (datsTxWits)` — ordered by
  **datum hash** ascending. `txInfoWdrl = Map.toList (transWithdrawals withdrawals)` — the
  ledger builds an intermediate `Map PV1.StakingCredential Integer` and lists it in
  *Plutus* `StakingCredential` order (which for `StakingHash` follows the Plutus `Credential`
  constructor order: `PubKeyCredential` before `ScriptCredential`) — note this is the
  **opposite** of the ledger's own `Credential` ordering used for redeemer indices (SCR-32).
- **Naive-implementation trap**: emitting datums in the order they appear in the witness set,
  or reusing the ledger withdrawal ordering for the Plutus withdrawal list.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:332`
  ```haskell
  transWithdrawals (Withdrawals mp) = Map.foldlWithKey' accum Map.empty mp
    where accum ans accountAddress (Coin n) =
            Map.insert (PV1.StakingHash (transAccountAddress accountAddress)) n ans
  transTxBodyWithdrawals txBody = Map.toList (transWithdrawals (txBody ^. withdrawalsTxBodyL))
  ```
  and `TxInfo.hs:348-349` (`transTxWitsDatums`).
- **Consequence if wrong**: scripts that index into `txInfoWdrl`/`txInfoData` (a common
  "withdraw-zero" trick) read the wrong element.
- **Test vector**: withdrawals for a script credential `S` and a key credential `K` on the
  same network: the *ledger* redeemer index sorts `S` first (SCR-32), while `txInfoWdrl`
  lists `K` first.
- **Existing golden data**: `eras/*/impl/golden/translations.cbor`.

### SCR-29: PlutusV2/V3 `txInfoRedeemers` is built from **all** redeemers, and an unresolvable pointer fails the whole context
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Babbage onwards, PlutusV2/V3
- **Behaviour**: `transTxRedeemers` maps every entry of the tx's redeemer map through
  `redeemerPointerInverse`; if any pointer does not resolve to an item in the body the result
  is `Left (RedeemerPointerPointsToNothing ptr)` (Babbage tag 2), failing the V2/V3 context
  construction for *every* script in the transaction. PlutusV1 has no redeemer map
  (`transRedeemerPointerV1 _ _ _ _ _ = Right ()`), so the same transaction can be fine for V1.
  The resulting Plutus map is in `PlutusPurpose AsIx` `Ord` order:
  Spending(0) < Minting(1) < Certifying(2) < Withdrawing(3) < Voting(4) < Proposing(5), then by index.
- **Naive-implementation trap**: only translating redeemers that correspond to a needed script;
  or skipping unresolvable pointers.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:211`
  ```haskell
  transRedeemerPointerV2V3 proxy pv txBody _ (ptr, (d, _)) =
    case redeemerPointerInverse txBody ptr of
      SNothing -> Left $ inject $ RedeemerPointerPointsToNothing ptr
      SJust sp -> do ...
  ```
  and `TxInfo.hs:232-236` (`transTxRedeemers` over `Map.toList` of all redeemers).
  Purpose order: `eras/conway/impl/src/Cardano/Ledger/Conway/Scripts.hs:202-208`.
- **Consequence if wrong**: script wrongly succeeds; the entire transaction should have
  failed phase 2 and forfeited collateral.
- **Test vector**: Babbage tx with 1 input and a redeemer at `Spending 5` → V2 context fails
  with `RedeemerPointerPointsToNothing (AlonzoSpending (AsIx 5))`; a V1-only version of the
  same tx translates fine (but is still rejected in phase 1 by `ExtraRedeemers`, SCR-33).
- **Existing golden data**: `eras/babbage/impl/golden/translations.cbor`.

### SCR-30: reference inputs are in the V2/V3 context but their *outputs* go through the V2 translator (Byron reference input ⇒ failure)
- **Severity**: VALIDITY
- **Applies to**: Babbage onwards, PlutusV2/PlutusV3
- **Behaviour**: `txInfoReferenceInputs = mapM transTxInInfoV2 (Set.toList referenceInputs)`
  (V3 uses `transTxInInfoV3`, which also calls `transTxOutV2`). A Byron address on a
  *reference* input therefore fails the context; a missing reference input in the UTxO yields
  `TranslationLogicMissingInput txIn` (Alonzo tag 1).
- **Naive-implementation trap**: assuming reference inputs are "read-only" and therefore
  exempt from validation.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:393`
  ```haskell
      refInputs <- mapM (transTxInInfoV2 ltiUTxO) (Set.toList (txBody ^. referenceInputsTxBodyL))
  ```
  Conway V3: `eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:520`.
- **Consequence if wrong**: phase-2 outcome differs.
- **Test vector**: Babbage tx, V2 script, reference input pointing at a Byron output →
  `BadTranslation (ByronTxOutInContext (TxOutFromInput txIn))` (CBOR `[3,[0,[0,txIn]]]`).
- **Existing golden data**: `eras/babbage/impl/golden/translations.cbor`.

### SCR-31: `TxInfo` is memoised per language per transaction, but the *script purpose* is per script
- **Severity**: COSMETIC (performance/architecture), VALIDITY at the Dijkstra boundary
- **Applies to**: all eras
- **Behaviour**: `TxInfoResult era` holds one lazily-computed `PlutusTxInfoResult l era` per
  supported language, shared by every script of that language in the transaction. From
  Dijkstra the result is a *function* of `PlutusPurpose AsPurpose` because the top-level
  transaction has a different `TxInfo` for the "Guarding" purpose. Within Alonzo–Conway that
  function ignores its argument (`Right $ \_ -> Right txInfo`).
- **Naive-implementation trap**: recomputing `TxInfo` per script (correct but slow), or
  assuming a single `TxInfo` per transaction across all languages.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Context.hs:183`
  ```haskell
  newtype PlutusTxInfoResult l era
    = PlutusTxInfoResult
    { unPlutusTxInfoResult ::
        Either (ContextError era)
          (PlutusPurpose AsPurpose era -> Either (ContextError era) (PlutusTxInfo l)) }
  ```
- **Consequence if wrong**: none for Alonzo–Conway correctness; large performance loss.
- **Test vector**: n/a.
- **Existing golden data**: NONE.

---

## E. Redeemer pointers

### SCR-32: redeemer indices are indices into **ledger-sorted** collections, and the withdrawal order puts **script credentials first** — the opposite of the serialised address order
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras
- **Behaviour**: `getAlonzoScriptsNeeded`/`getConwayScriptsNeeded` enumerate:
  - **Spending**: `zipAsIxItem (txBody ^. inputsTxBodyL)` — a `Set TxIn`, sorted by
    `(TxId, TxIx)` where `TxId` is the raw 32-byte hash, ascending.
  - **Minting**: `zipAsIxItem (txBody ^. mintedTxBodyF)` — `Set PolicyID`, i.e. the *key set*
    of the `MultiAsset` map, sorted by the 28-byte script hash.
  - **Certifying**: order of appearance in `certsTxBodyL` (see SCR-34).
  - **Withdrawing**: `Map.keys (unWithdrawals …)` — `Map AccountAddress Coin`, sorted by
    `AccountAddress = (Network, AccountId (Credential Staking))`.
    `Credential` derives `Ord` with `ScriptHashObj` declared **before** `KeyHashObj`, so
    **all script-credential reward accounts sort before all key-credential ones**, regardless
    of hash bytes. The serialised reward account, by contrast, has header `0xE0|net` for key
    and `0xF0|net` for script, so sorting the raw bytes gives the **opposite** order.
  - **Voting** (Conway): `Map.keys (unVotingProcedures …)` — `Map Voter …`.
  - **Proposing** (Conway): order of appearance in the `OSet ProposalProcedure`.
  Indices are `Word32`, assigned by `zipAsIxItem` starting at 0, **including** entries that
  need no script (an input paying to a key hash still consumes an index).
- **Naive-implementation trap**: (a) sorting withdrawals by the serialised reward-account bytes
  (an extremely natural choice, and exactly backwards for mixed script/key withdrawals);
  (b) numbering only the script-locked entries; (c) sorting inputs by their CBOR encoding.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:389`
  ```haskell
  getWithdrawingScriptsNeeded txBody =
    AlonzoScriptsNeeded $ catMaybes $
      zipAsIxItem (Map.keys (unWithdrawals $ txBody ^. withdrawalsTxBodyL)) $
        \asIxItem@(AsIxItem _ accountAddress) -> (WithdrawingPurpose asIxItem,) <$> credScriptHash (...)
  ```
  Ordering: `libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:98`
  ```haskell
  data Credential (kr :: KeyRole)
    = ScriptHashObj !ScriptHash
    | KeyHashObj !(KeyHash kr)
    deriving (Show, Eq, Generic, Ord)
  ```
  Serialisation (opposite order): `libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:306-315`
  (`accountAddressPrefix = 0xE0`, `setBit … payCredIsScript` where `payCredIsScript = 4`).
  Index assignment: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:364-368`.
- **Consequence if wrong**: `ExtraRedeemers`/`MissingRedeemers`, or — worse — the *wrong*
  redeemer is handed to a script that still succeeds. Chain divergence.
- **Test vector**: withdrawals for mainnet reward accounts
  `A = script credential 0xFF…FF` and `B = key credential 0x00…00`.
  Ledger order: `[A (script), B (key)]` → `Withdrawing 0` refers to `A`.
  Raw-byte order of the serialised accounts: `E1 00…00` (B) < `F1 FF…FF` (A) → naive
  implementations give `Withdrawing 0 = B`.
- **Existing golden data**: NONE directly; `eras/*/impl/golden/tx.cbor` exercise the encoding.

### SCR-33: an out-of-range or unmatched redeemer pointer is `ExtraRedeemers` (phase 1), computed by *symmetric difference*
- **Severity**: VALIDITY
- **Applies to**: Alonzo onwards
- **Behaviour**: `hasExactSetOfRedeemers` builds `redeemersNeeded` from every
  `(purpose, scriptHash)` in `scriptsNeeded` whose script is **provided and non-native**, then
  takes the symmetric difference against `Map.keys redeemers`:
  extras → `ExtraRedeemers (NonEmpty (PlutusPurpose AsIx era))`, missing →
  `MissingRedeemers (NonEmpty (PlutusPurpose AsItem era, ScriptHash))`. Note that a needed
  script that is *not provided* contributes to neither list (it is caught by
  `MissingScriptWitnessesUTXOW`), and a native script never needs a redeemer.
- **Naive-implementation trap**: rejecting an out-of-range pointer at decode time, or treating
  "extra redeemer" as harmless. Also: a redeemer for a *native*-script input is an extra
  redeemer, not a missing script.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:258`
  ```haskell
  hasExactSetOfRedeemers tx (ScriptsProvided scriptsProvided) (AlonzoScriptsNeeded scriptsNeeded) = do
    let redeemersNeeded =
          [ (hoistPlutusPurpose toAsIx sp, (hoistPlutusPurpose toAsItem sp, sh))
          | (sp, sh) <- scriptsNeeded
          , Just script <- [Map.lookup sh scriptsProvided]
          , not (isNativeScript script) ]
  ```
  and `Utxow.hs:390-395` (`extSymmetricDifference`).
- **Consequence if wrong**: tx wrongly accepted/rejected.
- **Test vector**: tx with 1 script input, redeemers `{Spending 0: …, Spending 1: …}` →
  `ExtraRedeemers [AlonzoSpending (AsIx 1)]`.
- **Existing golden data**: NONE.

### SCR-34: **duplicate certificates** get the index of their first occurrence — in Alonzo and Babbage only
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: AlonzoEra, BabbageEra (Conway forbids duplicates via `OSet`)
- **Behaviour**: `getAlonzoScriptsNeeded` folds the certificate sequence maintaining a
  `Map TxCert Word32` of first-seen indices. The running counter still advances for *every*
  certificate, but a repeated certificate reuses the index of its first occurrence. So for
  `certs = [c0, c1, c2, c3, c4, c5]` with `c1 == c4` and `c3` not script-locked, the purposes
  are `[(0,c0),(1,c1),(2,c2),(1,c4),(5,c5)]` — index 4 is never produced.
  Conway uses a plain `zipAsIxItem` over the ordered set, so every index is distinct.
- **Naive-implementation trap**: `for (i, cert) : certs` with `i` as the index — which is
  what Conway does and Alonzo/Babbage do *not*.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:328`
  ```haskell
  -- We need to do this funny index manipulation here because we've allowed
  -- duplicate certificates all the way until Conway. This prevented second
  -- occurance of a duplicate certificate in the sequence to be used. In order to
  -- preserve this behavior we need to use the index of the first occurrence of a
  -- duplicate certificate.
  ...
  -- plutusPurpose = [(0, c0), (1, c1), (2, c2), (1, c4), (5, c5)]
  ```
  Conway: `eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:75-80`.
  Matching inverse: `alonzoRedeemerPointer` uses `StrictSeq.findIndexL (== n)` — also
  first occurrence (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxBody.hs:560-563`).
- **Consequence if wrong**: `ExtraRedeemers`/`MissingRedeemers` on historical Alonzo/Babbage
  transactions with duplicate certificates → chain divergence on replay.
- **Test vector**: Babbage tx, `certs = [regA, regB, regA]` where `regA` is script-locked →
  needed purposes `[(Certifying 0, hA), (Certifying 1, hB), (Certifying 0, hA)]`;
  the redeemer set must be exactly `{Certifying 0, Certifying 1}` (index 2 is an
  `ExtraRedeemer`).
- **Existing golden data**: NONE.

### SCR-35: `PlutusPurpose` CBOR group tags are fixed and shared between the redeemer key and the failure encodings
- **Severity**: INTEROP
- **Applies to**: Alonzo onwards
- **Behaviour**: `AlonzoPlutusPurpose` encodes as a 2-element group `<tag> <payload>`:
  Spending 0, Minting 1, Certifying 2, Withdrawing 3. Conway extends with Voting 4,
  Proposing 5. In the redeemer *map* form (PV9+) the key is the 2-element **array**
  `[tag, index]`; in the pre-PV9 list form the group is spliced into a 4-element array
  `[tag, index, data, exUnits]`. `listLen _ = 2` for `AsIx`, so both cases are consistent.
- **Naive-implementation trap**: encoding the purpose as a bare integer key, or using
  Conway's numbering in Alonzo (they coincide for 0–3, so this only bites for 4/5).
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:390`
  ```haskell
    listLen _ = 2
    encCBORGroup = \case
      AlonzoSpending p -> encodeWord8 0 <> encCBOR p
      AlonzoMinting p -> encodeWord8 1 <> encCBOR p
      AlonzoCertifying p -> encodeWord8 2 <> encCBOR p
      AlonzoWithdrawing p -> encodeWord8 3 <> encCBOR p
  ```
  Conway: `eras/conway/impl/src/Cardano/Ledger/Conway/Scripts.hs:273-282`.
- **Consequence if wrong**: transaction fails to decode / different script integrity hash.
- **Test vector**: PV9 redeemer for `Minting 2` with datum `d87980` and units `[1000,2000]`:
  `a1 82 01 02 82 d87980 82 1903e8 1907d0`.
- **Existing golden data**: `eras/conway/impl/golden/tx.cbor`.

---

## F. Datums

### SCR-36: a datum witness is required only for **PlutusV1/V2** spending scripts; PlutusV3 needs none (CIP-69) and an inline datum satisfies the requirement
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo onwards; the `lang < PlutusV3` condition is Conway-era relevant
- **Behaviour**: `getInputDataHashesTxBody` scans the *spending* inputs' resolved outputs:
  - `NoDatum` **and** the payment credential resolves to a **Plutus** script **and**
    `lang < PlutusV3` ⇒ the input goes into the "unspendable" set →
    `UnspendableUTxONoDatumHash (NonEmptySet TxIn)`.
  - `DatumHash dh` and the credential is a Plutus script ⇒ `dh` is a **required** datum hash
    (must be in `txdats`), else `MissingRequiredDatums missing received`.
  - `Datum _` (inline) ⇒ **nothing is required** (falls into the `_ -> ans` case).
  - A **native**-script or key-locked input contributes nothing even if it has a datum hash
    ("somewhat odd to allow native scripts to include a datum … dapp developers see this as a
    helpful feature").
- **Naive-implementation trap**: requiring a datum for every script input (breaks V3), or
  requiring a datum witness whose hash matches an inline datum.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:266`
  ```haskell
    accum ans@(!hashSet, !inputSet) txIn txOut =
      let addr = txOut ^. addrTxOutL
       in case txOut ^. datumTxOutF of
            NoDatum
              | Just lang <- spendingPlutusScriptLanguage addr
              , -- Spending Datums are no longer required with PlutusV3. See: CIP-0069
                lang < PlutusV3 -> (hashSet, Set.insert txIn inputSet)
            DatumHash dataHash
              | isSpendingPlutusScript addr -> (Set.insert dataHash hashSet, inputSet)
            _ -> ans
  ```
- **Consequence if wrong**: `UnspendableUTxONoDatumHash` on valid V3 transactions, or
  acceptance of a V1 tx with no datum.
- **Test vector**: Conway tx spending a UTxO at a PlutusV3 script address with `NoDatum`
  → accepted, and `scriptContextScriptInfo = SpendingScript ref Nothing`.
  Same UTxO at a PlutusV2 address → `UnspendableUTxONoDatumHash {txIn}`.
- **Existing golden data**: NONE.

### SCR-37: the set of **allowed supplemental datums** widened in Babbage to include reference inputs and the collateral-return output
- **Severity**: VALIDITY
- **Applies to**: Alonzo vs Babbage/Conway
- **Behaviour**: any datum in `txdats` that is not *required* must be "allowed", else
  `NotAllowedSupplementalDatums notOk ok`.
  - Alonzo: allowed = datum hashes of the transaction's **own outputs** only.
  - Babbage/Conway: allowed = datum hashes of `allSizedOutputsTxBodyF` (own outputs **plus the
    collateral return output**) **plus** the datum hashes of the outputs resolved by the
    transaction's **reference inputs**.
- **Naive-implementation trap**: keeping the Alonzo rule in Babbage — supplying the datum for a
  reference input (the standard way to satisfy an inline-datum-free reference script pattern)
  then fails.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:220`
  ```haskell
  getAlonzoSupplementalDataHashes txBody =
    Set.fromList [ dh | txOut <- toList $ txBody ^. outputsTxBodyL, SJust dh <- [txOut ^. dataHashTxOutL] ]
  ```
  vs `eras/babbage/impl/src/Cardano/Ledger/Babbage/UTxO.hs:79`
  ```haskell
  getBabbageSupplementalDataHashes (UTxO utxo) txBody =
    Set.fromList [dh | txOut <- outs, SJust dh <- [txOut ^. dataHashTxOutL]]
    where
      newOuts = map sizedValue $ toList $ txBody ^. allSizedOutputsTxBodyF
      referencedOuts = Map.elems $ Map.restrictKeys utxo (txBody ^. referenceInputsTxBodyL)
  ```
  `allSizedOutputsTxBodyF` includes the collateral return:
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/TxBody.hs:244-248`.
- **Consequence if wrong**: valid Babbage transactions rejected.
- **Test vector**: Babbage tx, `referenceInputs = {r}` where `utxo[r]` has `DatumHash h`,
  `txdats = {h ↦ d}`, no script input needing `h` → accepted. In Alonzo semantics:
  `NotAllowedSupplementalDatums {h} {}`.
- **Existing golden data**: NONE.

### SCR-38: the datum handed to a spending script prefers the **inline** datum over a witness datum
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Babbage onwards
- **Behaviour**: `getBabbageSpendingDatum` is
  `strictMaybeToMaybe (txOut ^. dataTxOutL) <|> txOutDataFromWits` — the inline datum wins.
  In Alonzo there is no inline datum, so the witness lookup by hash is the only path.
  For PlutusV1/V2 the datum becomes the mandatory third argument
  (`LegacyPlutusArgs3 datum redeemer ctx`); when absent, only two arguments are passed
  (`LegacyPlutusArgs2`). For PlutusV3 it becomes `SpendingScript ref (Just datum)`.
- **Naive-implementation trap**: always looking the datum up by hash; or always passing three
  arguments to a V1/V2 script (an argument-count mismatch is a *different* failure from a
  script returning false).
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/UTxO.hs:96`
  ```haskell
  getBabbageSpendingDatum (UTxO utxo) tx sp = do
    AsItem txIn <- toSpendingPurpose sp
    txOut <- Map.lookup txIn utxo
    let txOutDataFromWits = do
          dataHash <- strictMaybeToMaybe (txOut ^. dataHashTxOutL)
          Map.lookup dataHash (tx ^. witsTxL . datsTxWitsL . unTxDatsL)
    strictMaybeToMaybe (txOut ^. dataTxOutL) <|> txOutDataFromWits
  ```
  Argument shape: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:220-225`.
- **Consequence if wrong**: script receives the wrong number/kind of arguments → wrongly fails.
- **Test vector**: Babbage V2 spending script on an output that has an inline datum `d87980`
  *and* a witness datum in `txdats` — the script must receive `d87980`.
- **Existing golden data**: `eras/babbage/impl/golden/translations.cbor`.

---

## G. Reference scripts and reference inputs

### SCR-39: reference scripts are resolved from **spending ∪ reference** inputs, keyed by recomputed `hashScript`
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Babbage onwards
- **Behaviour**: `getBabbageScriptsProvided` =
  `getReferenceScripts utxo (referenceInputs ∪ inputs) \`Map.union\` witnessScripts`.
  `Map.union` is **left-biased**, so a reference script shadows an identically-hashed witness
  script (immaterial, since the key is the hash). Collateral inputs are **not** consulted.
  The hash is recomputed from the script bytes with the era prefix tag
  (`0x00` native, `0x01` V1, `0x02` V2, `0x03` V3, `0x04` V4), so a reference script whose
  bytes do not hash to the address's payment credential simply never resolves.
- **Naive-implementation trap**: only looking at reference inputs (missing a reference script
  sitting on a spending input), or including collateral inputs.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/UTxO.hs:143`
  ```haskell
  getBabbageScriptsProvided utxo tx = ScriptsProvided ans
    where
      txBody = tx ^. bodyTxL
      ins = (txBody ^. referenceInputsTxBodyL) `Set.union` (txBody ^. inputsTxBodyL)
      ans = getReferenceScripts utxo ins `Map.union` (tx ^. witsTxL . scriptTxWitsL)
  ```
  Prefix tags: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:578-583`,
  `libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:609-614`.
- **Consequence if wrong**: `MissingScriptWitnessesUTXOW` on valid transactions.
- **Test vector**: Babbage tx whose *spending* input's UTxO entry carries the very script that
  locks it (`referenceScript` on the same output being spent) → the script resolves, no
  witness needed.
- **Existing golden data**: NONE.

### SCR-40: a script supplied **both** as a reference script and as a witness is an `ExtraneousScriptWitnessesUTXOW` failure
- **Severity**: VALIDITY
- **Applies to**: Babbage onwards
- **Behaviour**: `babbageMissingScripts` computes
  `neededNonRefs = sNeeded \ sRefs`, `missing = neededNonRefs \ sReceived`,
  `extra = sReceived \ neededNonRefs`. If a needed script hash is available as a reference
  script it is removed from `neededNonRefs`, so also including it in the witness set makes it
  "extra" and the transaction is **rejected**.
- **Naive-implementation trap**: `extra = sReceived \ sNeeded` (harmless duplication), which
  accepts a transaction the reference node rejects. Note `sRefs` here is computed over
  `referenceInputs ∪ inputs` — the same set as `getBabbageScriptsProvided`.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:215`
  ```haskell
  babbageMissingScripts _ sNeeded sRefs sReceived =
    sequenceA_
      [ failureOnNonEmptySet extra Shelley.ExtraneousScriptWitnessesUTXOW
      , failureOnNonEmptySet missing Shelley.MissingScriptWitnessesUTXOW ]
    where
      neededNonRefs = sNeeded `Set.difference` sRefs
      missing = neededNonRefs `Set.difference` sReceived
      extra = sReceived `Set.difference` neededNonRefs
  ```
- **Consequence if wrong**: transaction wrongly accepted → chain divergence.
- **Test vector**: Babbage tx spending a script UTxO, with the locking script both as a
  reference script on a reference input **and** in `scriptTxWits` →
  `ExtraneousScriptWitnessesUTXOW {h}`.
- **Existing golden data**: NONE.

### SCR-41: the reference-script **size** used for fees counts duplicates, and the block-level accounting changes at PV10→PV11
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Conway onwards
- **Behaviour**: `txNonDistinctRefScriptsSize` sums `originalBytesSize` over
  `getReferenceScriptsNonDistinct utxo (referenceInputs ∪ inputs)` — a **list**, so the same
  script referenced from two different inputs is counted twice; but an input that appears in
  both sets is only counted once (the union de-duplicates the *input*, not the script).
  At block level, `totalRefScriptSizeInBlock` for `pvMajor <= 10` simply sums per transaction
  against the *pre-block* UTxO; from PV11 it threads an accumulating UTxO so that outputs
  created earlier in the block (or the collateral-return output of a phase-2-invalid tx)
  become visible to later transactions.
- **Naive-implementation trap**: de-duplicating by script hash; or using the same accumulation
  strategy on both sides of PV11.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:160`
  ```haskell
  -- | Calculate the total size of reference scripts used by the transactions. Duplicate
  -- scripts will be counted as many times as they occur, since there is never a reason to
  -- include an input with the same reference script.
  --
  -- Any input that appears in both regular inputs and reference inputs of a transaction is
  -- only used once in this computation.
  ```
  Block level: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:366-379`.
- **Consequence if wrong**: `FeeTooSmallUTxO` divergence / block-level ref-script-size
  divergence.
- **Test vector**: tx with two reference inputs whose outputs carry the *same* 1000-byte
  reference script → size 2000, not 1000. Tx with `inputs = {i}` and `referenceInputs = {i}`
  where `utxo[i]` carries a 1000-byte script → size 1000.
- **Existing golden data**: NONE.

---

## H. Collateral and the `IsValid` flag

### SCR-42: phase-2 failure keeps different state in Alonzo vs Babbage/Conway
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo vs Babbage onwards
- **Behaviour**: when `isPhase2Valid == Phase2Invalid`:
  - **Alonzo**: remove the collateral inputs from the UTxO; add their *entire* ada value to
    `utxosFees`; produce no outputs. Deposits/refunds/certificates are **not** applied.
  - **Babbage/Conway**: remove the collateral inputs; **add the collateral return output**
    (at `TxIn (txid, |outputs|)`); add `collAdaBalance = sum(collateral ada) - collateralReturn ada`
    to `utxosFees`; adjust the instant stake by deleting the collateral inputs and adding the
    collateral output.
  In both cases the *ordinary* outputs, certificates, withdrawals, deposits, and the governance
  state are **not** applied — but the PPUP/GOV portion is still executed as a separate rule and
  its result is discarded in Alonzo (`pure pup`) / not reached in Babbage.
- **Naive-implementation trap**: applying the collateral return in Alonzo (there is none), or
  crediting the full collateral value as fee in Babbage (the return is subtracted).
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:489`
  ```haskell
        Phase2Invalid ->
          let !(utxoKeep, utxoDel) = extractKeys (unUTxO utxo) (txBody ^. collateralInputsTxBodyL)
              UTxO collouts = collOuts txBody
              DeltaCoin collateralFees = collAdaBalance txBody utxoDel -- NEW to Babbage
           in pure $! utxoState
                  { utxosUtxo = UTxO (Map.union utxoKeep collouts) -- NEW to Babbage
                  , utxosFees = utxosFees utxoState <> Coin collateralFees -- NEW to Babbage
  ```
  Alonzo: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:789-797`.
- **Consequence if wrong**: divergent UTxO set and fee pot.
- **Test vector**: Babbage tx, collateral input worth 10 ada, `collateralReturn` = 7 ada,
  `totalCollateral = 3` → UTxO loses the collateral input, gains `(txid, |outputs|) ↦ 7 ada`,
  fee pot grows by 3 ada.
- **Existing golden data**: NONE.

### SCR-43: the collateral return output's `TxIx` is the **number of outputs**, saturating at `maxBound :: Word16`
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Babbage onwards
- **Behaviour**: `mkCollateralTxIn txBody = TxIn (txIdTxBody txBody) (TxIx (length outputs))`,
  and if that does not fit in a `Word16` the index is `maxBound = 65535`. The `txId` is the
  hash of the transaction body, i.e. the same id the ordinary outputs would have used.
- **Naive-implementation trap**: using index 0, or `|outputs| - 1`, or throwing on overflow.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Collateral.hs:52`
  ```haskell
  mkCollateralTxIn txBody = TxIn (txIdTxBody txBody) txIx
    where
      txIx = case txIxFromIntegral (length (txBody ^. outputsTxBodyL)) of
        Just i -> i
        -- In the impossible event that there are more transaction outputs
        -- ... we give the collateral return output an index of maxBound.
        Nothing -> TxIx (maxBound :: Word16)
  ```
- **Consequence if wrong**: the collateral return UTxO entry has the wrong key → permanently
  divergent UTxO set.
- **Test vector**: tx with 3 outputs and a collateral return → the return lands at
  `TxIn (txid, 3)`.
- **Existing golden data**: NONE.

### SCR-44: the "collateral must be ada-only" check is **relaxed** in Babbage and its failure order differs from Alonzo
- **Severity**: VALIDITY
- **Applies to**: Alonzo vs Babbage onwards
- **Behaviour**: the checks run only when the redeemer map is non-empty
  (`unless (null redeemers)` in `feesOK`). Alonzo's `validateCollateral` order is
  [scriptsNotPaid, insufficientCollateral, containsNonADA, noCollateralInputs].
  Babbage's `validateTotalCollateral` order is
  [scriptsNotPaid, containsNonADA, insufficientCollateral, **collateralEqBalance**, noCollateralInputs]
  — the second and third swapped, plus a new check. `sequenceA_` over `Validation`
  **accumulates all** failures in that order, so the reported failure list order differs.
  Semantically, Babbage allows multi-asset collateral inputs provided the non-ada part is
  fully returned via `collateralReturn`.
- **Naive-implementation trap**: keeping the Alonzo "collateral inputs must be ada-only" rule
  in Babbage (rejects valid txs), or reporting failures in the wrong order.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:325`
  ```haskell
  validateCollateral pp txb utxoCollateral =
    sequenceA_
      [ validateScriptsNotPaidUTxO utxoCollateral
      , validateInsufficientCollateral pp txb bal
      , validateCollateralContainsNonADA utxoCollateral
      , failureIf (null utxoCollateral) NoCollateralInputs ]
  ```
  vs `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:268`
  ```haskell
  -- 2. Collateral inputs can contain multi-assets, as long all of them are returned to the
  -- `collateralReturnTxBodyL`. This design decision was also intentional, in order to
  -- simplify utxo selection for collateral.
  ```
  (`validateCollateralContainsNonADA` at `Babbage/Rules/Utxo.hs:274-307`).
- **Consequence if wrong**: valid Babbage transactions rejected; different failure lists.
- **Test vector**: Babbage tx, collateral input `{5 ada, 1 TOKEN}`, `collateralReturn`
  `{2 ada, 1 TOKEN}`, `totalCollateral = 3` → **valid**. In Alonzo semantics:
  `CollateralContainsNonADA`.
- **Existing golden data**: NONE.

### SCR-45: `totalCollateral`, when present, must equal the balance **exactly**, and the collateral-percentage check is `100 * balance >= collPerc * fee`
- **Severity**: VALIDITY
- **Applies to**: Babbage onwards (`totalCollateral`); Alonzo onwards (percentage)
- **Behaviour**: `validateCollateralEqBalance bal txcoll` fails with
  `IncorrectTotalCollateralField bal tc` unless `bal == toDeltaCoin tc`, where
  `bal = sum(collateral inputs' ada) - collateralReturn ada` — a `DeltaCoin`, so it can be
  negative and the comparison is on signed values. The percentage check is
  `Val.scale 100 bal >= Val.scale collPerc (toDeltaCoin txfee)`, with the reported "required"
  amount computed as `ceiling (collPerc * fee / 100)`.
- **Naive-implementation trap**: `>=` instead of `==` on `totalCollateral`; or computing the
  requirement as `ceiling(fee * pct / 100)` and comparing `bal >= that` — arithmetically
  equivalent here but the *reported* value in the failure differs if you round differently.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:312`
  ```haskell
  validateCollateralEqBalance bal txcoll =
    case txcoll of
      SNothing -> pure ()
      SJust tc -> failureUnless (bal == toDeltaCoin tc) (IncorrectTotalCollateralField bal tc)
  ```
  and `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:356`
  ```haskell
  validateInsufficientCollateral pp txBody bal =
    failureUnless (Val.scale (100 :: Int) bal >= Val.scale collPerc (toDeltaCoin txfee)) $
      InsufficientCollateral bal $
        rationalToCoinViaCeiling $ (fromIntegral collPerc * unCoin txfee) %. knownNonZero @100
  ```
- **Consequence if wrong**: transactions wrongly accepted/rejected.
- **Test vector**: `collateralPercentage = 150`, `fee = 200000`, collateral balance `300000`
  → `100*300000 = 30000000 >= 150*200000 = 30000000` → **passes** (boundary is inclusive).
  Balance `299999` → fails with required = `ceiling(150*200000/100) = 300000`.
- **Existing golden data**: NONE.

### SCR-46: `IsValid` semantics — a tag that disagrees with evaluation is a **phase-1** failure, and Alonzo silently skips evaluation on translation errors
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo (the skip); Babbage onwards (the fail)
- **Behaviour**:
  - Tag `Phase2Valid` but scripts fail → `ValidationTagMismatch (IsValid True) (FailedUnexpectedly …)`.
  - Tag `Phase2Invalid` but scripts pass → `ValidationTagMismatch (IsValid False) PassedUnexpectedly`.
  Both are ordinary predicate failures (transaction rejected, **no** collateral taken).
  In **Alonzo**, `scriptsTransition` filters `BadTranslation` out of the collect errors
  (the constructor did not exist in Alonzo), and then `mapM_ … scriptsWithContext` over a
  `Left` does nothing — so a translation failure means the scripts are **not run at all** and
  no tag-mismatch failure is raised. In **Babbage/Conway**, `expectScriptsToPass` uses `?!:`
  and the collect errors (including `BadTranslation`) become `CollectErrors`, failing the tx.
  Additionally, Babbage runs the **PPUP rule before** script evaluation (deliberate), whereas
  Alonzo runs scripts first.
- **Naive-implementation trap**: treating a tag mismatch as a phase-2 failure (taking
  collateral); or raising `CollectErrors` for a translation failure in Alonzo.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:175`
  ```haskell
  scriptsTransition stAnnTx action = do
    let scriptsWithContext = plutusScriptsWithContextStAnnTx stAnnTx
    failOnNonEmpty
      (either (NonEmpty.filter isNotBadTranslation) (const []) scriptsWithContext)
      CollectErrors
    when2Phase $ whenFailureFree $ mapM_ (action . evalPlutusScripts) scriptsWithContext
    where
      -- BadTranslation was introduced in Babbage, thus we need to filter those failures out.
  ```
  Babbage: `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:139-155` and
  `Utxos.hs:179-184` (`-- We intentionally run the PPUP rule before evaluating any Plutus scripts.`).
- **Consequence if wrong**: divergent transaction validity and divergent collateral handling.
- **Test vector**: Alonzo tx whose PlutusV1 spending script references a UTxO missing from the
  ledger UTxO — impossible in practice, but the equivalent `TimeTranslationPastHorizon` case
  must **not** produce `CollectErrors` in Alonzo.
- **Existing golden data**: `eras/alonzo/test-suite/golden/TagMismatchDescription.json`,
  `eras/alonzo/test-suite/golden/IsValid.json`,
  `eras/alonzo/test-suite/golden/FailureDescription.json`.

### SCR-47: the `IsValid` field is **optional** in the transaction CBOR (3- or 4-element record), and excluded from the size computation
- **Severity**: INTEROP
- **Applies to**: Alonzo onwards
- **Behaviour**: the mempool/N2N transaction decoder peeks at the token after `wits`; if it is
  a `bool` it is the `IsValid` flag and the record has 4 fields, otherwise the flag defaults to
  `True` and the record has 3 fields (backwards compatibility with Mary). Separately,
  `toCBORForSizeComputation` emits a 3-element list **without** the flag, so the size used for
  `minFee` is the Mary-compatible size. Also note `IsValid`'s `Semigroup` is
  `Phase2Invalid <> _ = Phase2Invalid` with `mempty = Phase2Valid`.
- **Naive-implementation trap**: including the `IsValid` byte in the fee size, or requiring a
  4-element array.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:544`
  ```haskell
          (isValidFlagSupplied, isValid) <-
            peekTokenType >>= \case
              TypeBool -> do isValid <- decCBOR; pure (True, isValid)
              _ -> pure (False, IsValid True)
          auxData <- decodeNullStrictMaybe decCBOR
          ...
          pure (if isValidFlagSupplied then 4 else 3, tx)
  ```
  and `Tx.hs:432-443` (`-- | This ensures that the size of transactions from Mary is unchanged.`).
- **Consequence if wrong**: `FeeTooSmallUTxO` off by 1 byte on every Alonzo+ transaction.
- **Test vector**: a 4-field tx `[body, wits, true, null]` and the equivalent
  `[body, wits, null]` must yield the same `sizeTxF`.
- **Existing golden data**: `eras/alonzo/test-suite/golden/hex-block-node-issue-4228.cbor`.

---

## I. Native scripts

### SCR-48: `Timelock` time predicates are **inclusive** and are `False` when the transaction omits the corresponding bound
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Allegra onwards (Alonzo/Babbage/Conway reuse `validateTimelock`)
- **Behaviour**: given the transaction's `ValidityInterval (txStart, txExp)`:
  - `RequireTimeStart lockStart` (CBOR tag **4**, "invalid_before" in the CDDL) holds iff
    `lockStart <= txStart`, and is **False** when `txStart` is absent (`-∞`).
  - `RequireTimeExpire lockExp` (CBOR tag **5**, "invalid_hereafter") holds iff
    `txExp <= lockExp`, and is **False** when `txExp` is absent (`+∞`).
  Both comparisons are non-strict `<=`. Note the naming is inverted relative to intuition:
  `RequireTimeStart` constrains the transaction's *lower* bound and `RequireTimeExpire`
  its *upper* bound. Note also `inInterval` (used for the phase-1 validity check) is the
  half-open `[bottom, top)`, a different relation.
- **Naive-implementation trap**: treating a missing transaction bound as "unconstrained,
  therefore satisfied" — the opposite of the ledger; or using strict `<`.
- **Evidence**: `cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:467`
  ```haskell
  -- | less-than-equal comparison, where Nothing is negative infinity
  lteNegInfty :: SlotNo -> StrictMaybe SlotNo -> Bool
  lteNegInfty _ SNothing = False -- i > -∞
  lteNegInfty i (SJust j) = i <= j

  -- | less-than-equal comparison, where Nothing is positive infinity
  ltePosInfty :: StrictMaybe SlotNo -> SlotNo -> Bool
  ltePosInfty SNothing _ = False -- ∞ > j
  ltePosInfty (SJust i) j = i <= j
  ```
  used at `Scripts.hs:490-492`:
  ```haskell
      RequireTimeStart lockStart -> lockStart `lteNegInfty` txStart
      RequireTimeExpire lockExp -> txExp `ltePosInfty` lockExp
  ```
  Encoding tags: `Scripts.hs:223-231`.
- **Consequence if wrong**: native scripts wrongly succeed/fail → chain divergence.
- **Test vector**: script `RequireTimeStart 100`:
  - tx `ValidityInterval (SJust 100) SNothing` → **True**
  - tx `ValidityInterval (SJust 99) SNothing` → False
  - tx `ValidityInterval SNothing SNothing` → **False**
  Script `RequireTimeExpire 200`:
  - tx `ValidityInterval SNothing (SJust 200)` → **True**
  - tx `ValidityInterval SNothing (SJust 201)` → False
  - tx `ValidityInterval SNothing SNothing` → **False**
- **Existing golden data**: `eras/alonzo/test-suite/golden/ValidityInterval.json` (encoding only).

### SCR-49: `RequireMOf` takes a **signed** `Int`; `M <= 0` is vacuously true and `M > n` is false, with early exit
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Shelley (`MultiSig`) and Allegra onwards (`Timelock`)
- **Behaviour**: `isValidMOf n Empty = n <= 0`; `isValidMOf n (x :<| xs) = n <= 0 || …`.
  So `RequireMOf 0 []` is **True**, and a *negative* `M` (which the CBOR decoder accepts,
  because the field decodes as `Int`) makes the script unconditionally True. `M > length xs`
  is False. The evaluator stops as soon as the count is reached — irrelevant for the result
  but relevant if you are counting evaluations. Nesting depth is unbounded in the evaluator
  (only the script size limit and the decoder's recursion bound it).
- **Naive-implementation trap**: parsing `M` as an unsigned integer and rejecting negatives, or
  returning False for `RequireMOf 0 []`.
- **Evidence**: `cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:183`
  ```haskell
  | TimelockMOf !Int !(StrictSeq (Timelock era))
  | -- Note that the Int may be negative in which case (TimelockMOf (-2) [..]) is always True
  ```
  and the evaluator `Scripts.hs:487-489`
  ```haskell
      isValidMOf n SSeq.Empty = n <= 0
      isValidMOf n (ts SSeq.:<| tss) =
        n <= 0 || if go ts then isValidMOf (n - 1) tss else isValidMOf n tss
  ```
  Shelley equivalent: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Scripts.hs:305-307`.
- **Consequence if wrong**: native script wrongly succeeds/fails; a "always true" script
  encoded as `[3, -1, []]` must be accepted and must evaluate to True.
- **Test vector**: `[3, 0, []]` → True. `[3, -1, [[0, <keyhash>]]]` with no signature → True.
  `[3, 2, [[0, kh]]]` with `kh` signing → False (M > n).
- **Existing golden data**: NONE.

### SCR-50: `MultiSig` and `Timelock` share tags 0–3 so Shelley scripts deserialise unchanged in Allegra+, but the **script hash prefix differs by nothing** — the hash is stable across eras
- **Severity**: VALIDITY
- **Applies to**: Shelley → Allegra/Mary/Alonzo/Babbage/Conway
- **Behaviour**: `TimelockRaw` uses the same summand tags as `MultiSigRaw`
  (0 signature, 1 all-of, 2 any-of, 3 m-of-n) and adds 4/5 for the time bounds — the comment
  "These coding choices are chosen so that a MultiSig script can be deserialised as a Timelock
  script" is load-bearing. The native-script prefix tag is `"\x00"` in every era
  (`nativeMultiSigTag`), so a Shelley `MultiSig` and the corresponding Allegra `Timelock`
  produce the **same script hash** and the same UTxO remains spendable across the hard fork.
  Shelley's evaluator has no time constructors and errors on them
  (`_ -> error "Impossible: All NativeScripts should have been accounted for"`), so a Shelley
  ledger must reject scripts with tags 4/5 at decode time.
- **Naive-implementation trap**: giving `Timelock` a different prefix tag, or accepting tags
  4/5 in a Shelley-era script.
- **Evidence**: `cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:220`
  ```haskell
  -- These coding choices are chosen so that a MultiSig script
  -- can be deserialised as a Timelock script
  ```
  Prefix: `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:336`
  (`scriptPrefixTag _script = nativeMultiSigTag -- "\x00"`) and
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:578-583`.
  Hash: `libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:609-614`
  (`hashWith (\x -> scriptPrefixTag @era x <> originalBytes x)`).
- **Consequence if wrong**: Shelley-era UTxOs become unspendable after the Allegra fork.
- **Test vector**: script `82 00 <28-byte keyhash>` (RequireSignature).
  `hashScript = blake2b224(0x00 || 8200<kh>)` — identical in Shelley, Allegra, Alonzo, Conway.
  Plutus script hashes use prefixes `0x01`(V1), `0x02`(V2), `0x03`(V3), `0x04`(V4)
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:525,545,565,586`).
- **Existing golden data**: NONE.

### SCR-51: native scripts are validated **only when needed**, and only against the transaction's VKey witnesses
- **Severity**: VALIDITY
- **Applies to**: Babbage onwards (the "only when needed" part)
- **Behaviour**: Alonzo validates every native script in `scriptsProvided`
  (`Shelley.validateFailedNativeScripts`); from Babbage, `validateFailedBabbageScripts` filters
  to scripts whose hash is in `scriptHashesNeeded`. So in Babbage+ an *unneeded* native script
  supplied as a reference script (a common accident when a reference input carries an
  unrelated script) does not have to validate. The key-hash set is
  `Set.map witVKeyHash (tx ^. witsTxL . addrTxWitsL)` — the **VKey witnesses only**, not the
  bootstrap witnesses and not `reqSignerHashes`.
- **Naive-implementation trap**: validating all provided native scripts in Babbage (rejects
  valid txs), or including bootstrap witnesses / required signers in the signature set.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:232`
  ```haskell
  validateFailedBabbageScripts tx (ScriptsProvided scriptsProvided) neededHashes =
    let failedScripts = Map.filterWithKey
          ( \scriptHash script -> case getNativeScript script of
              Nothing -> False
              Just nativeScript ->
                let scriptIsNeeded = scriptHash `Set.member` neededHashes
                    scriptDoesNotValidate = not (validateNativeScript tx nativeScript)
                 in scriptIsNeeded && scriptDoesNotValidate ) scriptsProvided
  ```
  Witness set: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Scripts.hs:321-322`,
  `eras/allegra/impl/src/Cardano/Ledger/Allegra/Tx.hs:104-110`.
- **Consequence if wrong**: valid Babbage transactions rejected.
- **Test vector**: Babbage tx whose reference input carries a `RequireTimeExpire 5` native
  script that no credential in the tx needs, and the tx has no `invalidHereafter` →
  **accepted** (in Alonzo semantics it would be `ScriptWitnessNotValidatingUTXOW`).
- **Existing golden data**: NONE.

---

## J. The set of "languages used"

### SCR-52: the language set is derived from the **needed and provided** Plutus scripts, which includes reference scripts
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo onwards (Babbage onwards for the reference-script part)
- **Behaviour**: `asatPlutusLanguagesUsed =
  Set.fromList [plutusLanguage spr | (_, SupportedPlutusRunnable spr) <- plutusScriptsUsed]`
  where `plutusScriptsUsed` comes from `resolveNeededPlutusScriptsWithPurpose`, which walks
  `scriptsNeeded` and looks each hash up in `scriptsProvided` — and `scriptsProvided` in
  Babbage+ contains reference scripts from spending ∪ reference inputs. Consequences:
  - A Plutus script supplied as a witness or reference script but **not needed** contributes
    **no** language, so it does **not** appear in the script integrity hash.
  - A needed hash with **no** provided script contributes no language either.
  - A native script never contributes.
  - This set is what `mkScriptIntegrity` maps through `getLanguageView`.
- **Naive-implementation trap**: taking the set of languages of the `scriptTxWits` map (misses
  reference scripts → wrong hash in Babbage+), or the set of languages that *have* cost models.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:157`
  ```haskell
      , asatPlutusLanguagesUsed =
          Set.fromList [plutusLanguage spr | (_, SupportedPlutusRunnable spr) <- plutusScriptsUsed]
  ```
  Resolution: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:442-465`;
  provided set: `eras/babbage/impl/src/Cardano/Ledger/Babbage/UTxO.hs:143-147`.
- **Consequence if wrong**: wrong script integrity hash → tx rejected / chain divergence.
- **Test vector**: Babbage tx spending a script UTxO whose locking PlutusV2 script is supplied
  only as a reference script on a reference input, plus a PlutusV1 minting witness script.
  The language view set is `{PlutusV1, PlutusV2}` and (per SCR-03) the map is
  `a2 01 <V2 params> 4100 <V1 params>`.
- **Existing golden data**: NONE.

---

## Reusable ground-truth artefacts

| Artefact | Path | Contents |
|---|---|---|
| TxInfo translation goldens | `cardano-ledger/eras/alonzo/impl/golden/translations.cbor` (2.8 MB) | `(ProtVer, SupportedLanguage, UTxO, Tx, PlutusPurpose AsIx) -> TxInfo` |
| " | `cardano-ledger/eras/babbage/impl/golden/translations.cbor` (3.8 MB) | V1 + V2 |
| " | `cardano-ledger/eras/conway/impl/golden/translations.cbor` (5.9 MB) | V1 + V2 + V3 |
| " | `cardano-ledger/eras/dijkstra/impl/golden/translations.cbor` (5.7 MB) | V1–V4 |
| Format / decoder | `cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Translation/TranslationInstance.hs` | `Codec.Serialise` instances for every Plutus type |
| Regeneration | `cabal run cardano-ledger-alonzo:gen-golden` | see `eras/alonzo/impl/test/GenerateGoldenFileMain.hs` |
| Whole-tx goldens | `cardano-ledger/eras/{alonzo,babbage,conway}/impl/golden/tx.cbor` | script integrity hash field exercised |
| Alonzo genesis cost models | `cardano-ledger/eras/alonzo/test-suite/golden/mainnet-alonzo-genesis.json`, `cardano-node/configuration/cardano/mainnet-alonzo-genesis.json` | V1 (166) + V2 (175), map form with legacy names |
| Positional cost-model arrays | `cardano-node/cardano-testnet/test/cardano-testnet-test/files/golden/queries/protocolParametersFileOut.json` | V1 166, V2 175, V3 251 as lists |
| LangDepView canonicity property | `cardano-ledger/eras/alonzo/impl/test/Test/Cardano/Ledger/Alonzo/Binary/CanonicalSpec.hs` | prints base16 of `encodeLangViews`; use as an oracle |
| Cost model decode/length props | `cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/CostModelsSpec.hs` | too-few / too-many / unknown-language behaviour |
| Validity-interval + cert deposit | `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/TxInfoSpec.hs` | exact expected `POSIXTimeRange`, PV9 vs PV10 deposits |
| Predicate-failure JSON | `cardano-ledger/eras/alonzo/test-suite/golden/{IsValid,TagMismatchDescription,FailureDescription,ValidityInterval}.json` | phase-2 failure shapes |
