# Script integration: the ledger side of Plutus and native scripts

Conformance edge cases for a from-scratch Java reimplementation (`cardano-bean`).

Scope: `cardano-ledger/eras/{alonzo,babbage,conway}/impl/src/**` (Scripts, TxInfo,
Plutus/*, Rules/Utxo(s|w)) and `cardano-ledger/libs/cardano-ledger-core/src/**/Plutus/*`.
Repository read at `master` (Conway `ProtVerLow=9`, `ProtVerHigh=11`;
Babbage 7–8; Alonzo 5–6 — `libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:95-133`).

Hash function throughout is **Blake2b-256** applied to raw bytes with **no CBOR wrapper**
(`libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:341-352`).

Conventions used below: all byte strings are hex; "PV" = major protocol version.

**Review status**: every finding carries a `- **Verified**:` stamp recording the outcome of the
adversarial review of 2026-09-03 (`conformance/reviews/review-05-scripts.md`), which re-opened
every cited `file:line` against `cardano-ledger` at `a8202cd7f36e7be1029a581c21c75ed85ecabc55`.

**Plutus version assumed by the cost-model findings**: `plutus-ledger-api` **1.67.0.0** — the
version `cardano-ledger` pins (`libs/cardano-ledger-core/cardano-ledger-core.cabal:143`,
`plutus-ledger-api >=1.67`). SCR-09, SCR-10, SCR-11, SCR-13 and SCR-60 all depend on it: the
`ParamName` declaration order, the per-language parameter counts, and the too-few / too-many
parameter behaviour are properties of the **linked Plutus release**, not of the ledger. At
1.67.0.0 `tagWithParamNames` pads a short list with `maxBound` and only *warns*
(`CMTooFewParamsWarn`; `plutus/plutus-ledger-api/src/PlutusLedgerApi/Common/ParamName.hs:96-112`),
while at 1.19.0.0 the same input still **errors** with `CMTooFewParamsError`. Any vector that
turns on this behaviour must pin the Plutus version it assumes.

---

## A. Script integrity hash and language views

### SCR-01: `LangDepView` for PlutusV1 double-encodes BOTH the tag and the cost model
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the double-bagged tag and params are in the script-integrity preimage; the source calls it compatibility with a past bug and every V1 transaction depends on it
- **Applies to**: all eras from Alonzo on; PlutusV1 only
- **Behaviour**: `getLanguageView` produces a `LangDepView {tag, params}` pair of *pre-encoded*
  byte strings. For PlutusV1 the tag is `serialize(serialize(PlutusV1))`, i.e. the CBOR
  byte-string wrapping of the 1-byte CBOR encoding of the language enum, and the params are
  `serialize(costModelEncoding)`, i.e. the CBOR byte-string wrapping of the encoded cost model.
  For V2/V3/V4 both are plain (single) encodings.
  - PlutusV1 `tag` = `4100` (bytes(1) `0x41`, then `encodeInt 0` = `0x00`).
  - PlutusV1 `params` = `bytes(n)` header + `9f <ints…> ff`.
  - PlutusV2 `tag` = `01`; PlutusV3 `tag` = `02`; PlutusV4 `tag` = `03`.
  - The two levels use **different serialisation versions**: the pre-encoded `tag`/`params` are
    produced at `version = pvMajor (pp ^. ppProtocolVersionL)`
    (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:574`), whereas the enclosing
    `encodeLangViews` is serialised at `eraProtVerLow @era`
    (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:394`). There is no byte-level
    consequence — enum, int-list, byte-string and `null` encodings are all version-independent
    — but an implementation that threads one version through both levels should know they are
    not the same version.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the indefinite-length V1 cost-model array is in the hash preimage; the source calls it a mistake, and it must stay one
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
  **Do not copy the source comment**: `PParams.hs:542-544` says "indefinite CBOR map", but the
  code one line below (`PParams.hs:548`, `encodeFoldableAsIndefLenList`) emits an indefinite
  **list** `9f … ff`, not a map. The behaviour described above is the code's, and the code wins.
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
  The two files differ: only the **ledger** copy carries both `PlutusV1` (166) and `PlutusV2`
  (175); the `cardano-node` copy carries `PlutusV1` alone. Their V1 maps are byte-identical, so
  either copy is a valid input for the SCR-02 / SCR-04 vectors.

### SCR-03: `encodeLangViews` sorts by **tag length first**, so PlutusV1 sorts *last*
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the tag-length sort fixes the language-view map order, hence the script-integrity hash of any mixed-language transaction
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
- **Test vector**: *canonical for the mixed-language map order — SCR-52 points here instead of
  restating it.* With cost models `[1,2,3]` for both V1 and V2,
  `encodeLangViews {V1,V2}` = `a2 01 83010203 4100 459f010203ff`
  (note V2 first). The "obvious" wrong answer is `a2 4100 459f010203ff 01 83010203`.
  Reduce the vector to a single number with
  `blake2b256(a2 01 83010203 4100 459f010203ff) =
  8faa258c412ab0e54d22415b95aa6a19bed7656e7ad3c72b61803a328788b9ab`
  (the wrong ordering hashes to something else, so one comparison decides the test).
- **Existing golden data**: `eras/alonzo/impl/test/Test/Cardano/Ledger/Alonzo/Binary/CanonicalSpec.hs`
  (property: the encoding is canonical CBOR).

### SCR-04: the script-integrity preimage is a bare **concatenation**, and empty `TxDats` contributes zero bytes
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the bare concatenation and the omitted empty datum set *are* the hash preimage
- **Applies to**: Alonzo onwards
- **Behaviour**: `originalBytes (ScriptIntegrity redeemers dats langViews) =
  originalBytes redeemers <> (if dats is empty then "" else originalBytes dats) <> serialize (encodeLangViews langViews)`.
  There is no list/array/map wrapper around the three parts. An **empty** datum witness set
  contributes *nothing* — not `80`, not `a0`, not `d9010280`. An empty *redeemer* set, by
  contrast, still contributes its encoding (see SCR-05/SCR-06). Those empty-redeemer bytes are
  produced by `mkMemoizedEra` at `eraProtVerLow @era`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:206-214`,
  `libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:296-300`), so they are
  fixed **per era**, not per protocol version: Alonzo/Babbage era → `80`, Conway era → `a0`.
  An empty redeemer, datum or script set can only be *constructed* this way; from PV9 it can
  never arrive on the wire (SCR-53).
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
- **Test vector**: *canonical preimage/hash table — SCR-06 owns the presence predicate and
  points here for its bytes.* All hashes are Blake2b-256 of the preimage, no CBOR wrapper:

  | # | Redeemers bytes | Datums bytes | Langviews bytes | Preimage | `blake2b256` |
  |---|---|---|---|---|---|
  | 1 | `a0` (Conway-era empty) | omitted | 475-byte V1 langviews from SCR-02 | `a0` ‖ langviews | `e7a07cfc7aba1cc927837866ac77b931d10955199c8766587df24a8f2575adb1` |
  | 2 | `80` (Alonzo/Babbage-era empty) | omitted | 475-byte V1 langviews from SCR-02 | `80` ‖ langviews | `6c5f384a73bacc120b6b78c55d1078d0e422898b75b5434127ba028479747347` |
  | 3 | `a0` (Conway-era empty) | `d9010281d8799f80ff` | `a0` (empty map) | `a0d9010281d8799f80ffa0` | `01b7c3594db7a3525bd50c7a106cdf42d39749b682b3f3e70bc3700dc8cb9a58` |
  | 4 | `a0` (Conway-era empty) | `81d8799f80ff` (same datum, no `258` tag) | `a0` (empty map) | `a081d8799f80ffa0` | `988ac3f7bb48cc5e2a963e4d4a895b113d85ea20d6aa2ba6abcfd9595607f27f` |

  Rows 1–2 isolate the language-view half and the era-dependent empty-redeemer bytes. Note that
  "V1 language used, no redeemers" is not a *valid* transaction (it is `MissingRedeemers`), but
  the hash is still computed and compared, because `checkScriptIntegrityHash`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:383-384`) runs under a `runTest`
  that accumulates failures instead of short-circuiting — so rows 1–2 remain valid as
  pure-function vectors. Rows 3–4 are the SCR-06 case together with its discriminator: the same
  datum with and without the optional `258` set tag, both accepted at PV9–11 by
  `allowTag setTag` (`TxWits.hs:344`), hash differently — which is exactly the memoised-bytes
  property of SCR-05.
- **Existing golden data**: NONE at the hash level; `eras/*/impl/golden/tx.cbor` contain
  full transactions that exercise the field.

### SCR-05: the redeemers and datums fed into the hash are the **as-received wire bytes** (memoised), not a re-encoding
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — hashing the as-received bytes makes two wire forms of the same value hash differently, so a re-encoder rejects blocks the network accepts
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
  The as-received-bytes rule only ever applies to **non-empty** redeemer/datum sets: from PV9 an
  empty redeemer map, datum set or script set on the wire is a decode failure, so the only empty
  bytes that exist are the ones the ledger constructs itself (SCR-04, SCR-53).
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
- **Test vector**: Conway era, no datums, languages `{PlutusV2}` with cost model `[1,2,3]`
  (langviews `a10183010203`), one redeemer `Spending 0` with data `d87980` and
  ExUnits `[1000, 2000]`. The same content in a definite and an indefinite map must give
  **different** script integrity hashes:
  - (a) wire `a1 820000 82 d87980 82 1903e8 1907d0` → preimage
    `a182000082d87980821903e81907d0a10183010203` → hash
    `41ec9beb9f8db43e8eca3051e7880fd17d459d82ede97ca16189eb2a0604c253`
  - (b) wire `bf 820000 82 d87980 82 1903e8 1907d0 ff` → preimage
    `bf82000082d87980821903e81907d0ffa10183010203` → hash
    `4cfdfcaa9d8b530307f8877a9156f9657078d002eade1b359b68734053b73d2f`

  Both forms decode at PV9–11 (`TxWits.hs:552-560`: `TypeMapLenIndef` and `TypeMapLen` both
  route to `decodeMapRedeemers`), so a re-encoding implementation produces one hash for two
  transactions that the node distinguishes.
  Ground truth: decode both with `decodeFullAnnotator` and compare `originalBytes`.
- **Existing golden data**: `eras/alonzo/impl/golden/tx.cbor`, `eras/babbage/impl/golden/tx.cbor`,
  `eras/conway/impl/golden/tx.cbor`.

### SCR-06: the script integrity hash is absent iff **all three** of redeemers, datums and languages are empty
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the presence predicate decides whether `PPViewHashesDontMatch` fires on an otherwise valid transaction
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
- **Test vector**: Conway tx with one datum witness `d8799f80ff`, no redeemers, no scripts, and
  an output carrying the datum hash `h = hashData(d8799f80ff)` so that the datum is an *allowed*
  supplemental datum (SCR-37 — without the output the transaction is
  `NotAllowedSupplementalDatums` and never reaches the hash comparison).
  Conway wire redeemers absent → memoised empty redeemers bytes `a0`; langviews `a0`.
  Preimage = `a0` ‖ `d9010281 d8799f80ff` (the datum set) ‖ `a0`, hash
  `01b7c3594db7a3525bd50c7a106cdf42d39749b682b3f3e70bc3700dc8cb9a58` — rows 3–4 of the
  SCR-04 table, which is the canonical byte/hash source; this entry owns only the *presence*
  predicate (the script integrity hash must be `SJust`, not `SNothing`).
- **Existing golden data**: NONE.

### SCR-07: the "hash mismatch" predicate failure changes constructor at PV11
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — Conway uses its own UTXOW tag numbering (13 group-spliced at PV9–10, 18 nested at PV11), not Alonzo's; deviation re-graded to CLIENT-CONTRACT 2026-09-07 by the consistency sweep
- **Deviation**: CLIENT-CONTRACT — the predicate is one `failureUnless (suppliedScriptIntegrityHash == computedScriptIntegrityHash)` at every version, so the transaction is rejected identically at PV10 and PV11 and no block byte moves; the version gate picks only which constructor, and therefore which tag and shape, a client decodes out of `ApplyTxError`.
- **Applies to**: Alonzo onwards; behaviour switches at `pvMajor < 11`
- **Behaviour**: below PV11 the failure is `PPViewHashesDontMatch (Mismatch supplied expected)`;
  from PV11 it is `ScriptIntegrityHashMismatch (Mismatch …) (StrictMaybe ByteString)`, where the
  extra field is the **expected preimage bytes** (`originalBytes <$> scriptIntegrity`).
  The *wire* form depends on which era's failure type is carrying it, and the tag numbers are
  **not** shared between eras:
  - **Alonzo** (PV5–6): `PPViewHashesDontMatch` is tag 4 with the `Mismatch` **nested**
    (`Sum … 4 !> To m`) → `[4, [s, e]]`.
    Alonzo's own tag 8 `ScriptIntegrityHashMismatch` is unreachable on chain: the era ends at PV6.
  - **Babbage** (PV7–8): the Alonzo failure is wrapped —
    `[1, [4, [s, e]]]` (`AlonzoInBabbageUtxowPredFailure` is tag 1). Babbage's own tag 5
    `ScriptIntegrityHashMismatch` is likewise unreachable: the era ends at PV8.
  - **Conway PV9–10**: `PPViewHashesDontMatch` is tag **13** and splices the `Mismatch` as a
    CBOR **group** (`ToGroup mm`, `listLen _ = 2`) → a 3-element array `[13, s, e]`.
  - **Conway PV11**: `ScriptIntegrityHashMismatch` is tag **18** with the `Mismatch` nested and
    the preimage as a third field → `[18, [s, e], p]`.

  `s`, `e` are `StrictMaybe ScriptIntegrityHash` and `p` is `StrictMaybe ByteString`;
  `StrictMaybe` encodes as `80` (`SNothing`) or `81 <value>` (`SJust`).
- **Naive-implementation trap**: emitting one shape for all protocol versions; omitting the
  preimage; or — the trap the previous version of this entry fell into — reusing Alonzo's tag
  numbering for Conway. PV10 exists only in the Conway era, and Conway renumbers *every* UTXOW
  failure (SCR-62). Note also that tag 13 is group-spliced (3 elements at the top level) while
  tag 18 nests the mismatch (3 elements, the second of which is a 2-element array).
  `ledger-state`/node-to-client consumers decode by tag.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:294`
  ```haskell
  failureUnless
    (suppliedScriptIntegrityHash == computedScriptIntegrityHash)
    $ if pvMajor (pp ^. ppProtocolVersionL) < natVersion @11
      then PPViewHashesDontMatch mismatch
      else ScriptIntegrityHashMismatch mismatch expectedScriptIntegrity
  ```
  Wire tags: Alonzo `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:185` (tag 4),
  `:188` (tag 8); Babbage `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:168`
  (tag 1 wrapper), `:172` (tag 5); Conway
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxow.hs:251` (tag 13, `ToGroup mm`) and
  `:256` (tag 18, `To x !> To y`); field types at `Conway/Rules/Utxow.hs:112-116`.
  `EncCBORGroup (Mismatch r a)` (2-element group):
  `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:875-877`; `EncCBOR (Mismatch r a)`
  (2-element array): `BaseTypes.hs:861-866`. `StrictMaybe` as `80`/`81 <x>`:
  `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:331-334`.
  Era protocol-version ranges: `libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:115-127`.
- **Consequence if wrong**: node-to-client protocol divergence (not chain divergence).
- **Test vector**: supplied hash `H1`, expected hash `H2`, preimage bytes `P`, both hashes
  present (`SJust`):
  - Conway PV10 → `83 0d 81 5820<H1> 81 5820<H2>`
  - Conway PV11 → `83 12 82 81 5820<H1> 81 5820<H2> 81 <P>`
  - Alonzo PV6 → `82 04 82 81 5820<H1> 81 5820<H2>`
  - Babbage PV8 → `82 01 82 04 82 81 5820<H1> 81 5820<H2>`

  A missing hash is `80` in place of the `81 5820<…>`.
- **Existing golden data**: NONE.

### SCR-08: a language with **no cost model** still produces a language view, encoded as CBOR `null`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the `null` cost model is in the hash preimage for a language used before its cost model exists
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
- **Verified**: CORRECTED by review 2026-09-03 — the positional order is the `ParamName` *declaration* order, alphabetical only for the initial 166/175/251 entries; "sort by the modern name" was wrong
- **Deviation**: MUST-INHERIT — the positional order sets both the hashed cost-model bytes and every script's cost
- **Applies to**: all eras
- **Behaviour**: on the wire and in the language view a cost model is just `[int]`. The
  positional order is the **declaration order of the Plutus `ParamName` enum** for that
  language (`plutusV1ParamNames` / `plutusV2ParamNames` / …,
  `CostModels.hs:262-266`). That order is alphabetical (ASCII, on the `showParamName` form)
  **only for the initial segment** — the first 166 entries for V1, 175 for V2, 251 for V3.
  Every parameter added to Plutus after those cut-offs is *appended* in introduction order and
  therefore sits out of alphabetical position. At `plutus` 1.67.0.0 both `V1/ParamName.hs` and
  `V2/ParamName.hs` declare **332** constructors: V1 entry #167 is
  `SerialiseData'cpu'arguments'intercept`, appended after the `VerifyEd25519Signature'*` group
  that ends the alphabetical prefix at #166, and is followed by
  `VerifyEcdsaSecp256k1Signature…`, `VerifySchnorr…`, `CekConstrCost…`, `CekCaseCost…`,
  `Bls12_381_G1_add…` — none of them in alphabetical position. V2 entry #176 is
  `IntegerToByteString'cpu'arguments'c0`, which alphabetically would precede
  `LengthOfByteString`.
  An implementation must therefore **carry the ordered name list per language and per Plutus
  release** and never sort. Genesis parsing only ever consumes the alphabetical prefix:
  `costModelInitParamNames lang = take (costModelInitParamCount lang) …`
  (`CostModels.hs:227-241`). Within that prefix, genesis files express the PlutusV1 model as a
  **map** keyed by six **legacy** names, which the ledger maps back
  (`CostModels.hs:247-260`): `blake2b-*` ↔ `blake2b_256-*`,
  `verifySignature-*` ↔ `verifyEd25519Signature-*`.
- **Naive-implementation trap**: sorting the genesis JSON keys and taking the values. For the
  166-entry mainnet PlutusV1 genesis map this happens to give the right list — enum order,
  sorted legacy names and sorted modern names all coincide there, and all three yield the same
  first twelve values `[197209, 0, 1, 1, 396231, 621, 0, 1, 150000, 1000, 0, 1]` — but that is
  a coincidence of the alphabetical prefix, **not the rule**. Sorting breaks on every current
  mainnet cost-model list, which is longer than the prefix. Also: the ledger stores `cmValues`
  verbatim and hashes those, so an off-by-one in the order silently changes the script integrity
  hash *and* the script costs.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:243`
  ```haskell
  -- | There is a difference in 6 parameter names between the ones appearing alonzo genesis
  -- files and the values returned by plutus via `P.showParamName` on the `ParamName` enum.
  plutusV1ParamNames =
    map (\newName -> Map.findWithDefault newName newName oldNewMapping) newNames
  ```
  and `CostModels.hs:205-215` (`costModelFromMap` traverses `costModelInitParamNames lang`),
  `CostModels.hs:227-228` (`take (costModelInitParamCount lang)` — the ledger relies on the
  prefix only), `CostModels.hs:262-266` (`plutusVXParamNames`).
  Plutus side, tag 1.67.0.0: `plutus/plutus-ledger-api/src/PlutusLedgerApi/V1/ParamName.hs`
  (332 constructors, #167 `SerialiseData'cpu'arguments'intercept`) and
  `plutus/plutus-ledger-api/src/PlutusLedgerApi/V2/ParamName.hs`
  (332 constructors, #176 `IntegerToByteString'cpu'arguments'c0`).
- **Consequence if wrong**: wrong script integrity hash and wrong ExUnits accounting → chain divergence.
- **Test vector**: mainnet Alonzo genesis PlutusV1 map → 166-element list beginning
  `[197209, 0, 1, 1, 396231, 621, 0, 1, 150000, 1000, 0, 1, …]` (addInteger cpu intercept/slope,
  addInteger mem intercept/slope, appendByteString cpu intercept/slope, …).
  Ground truth: `costModelFromMap PlutusV1 <map>` then `getCostModelParams`.
  The *discriminating* vector is beyond the prefix: with `plutus` 1.67.0.0, V1 position 167
  must be `serialiseData-cpu-arguments-intercept` and V2 position 176 must be
  `integerToByteString-cpu-arguments-c0`. Sorting by name puts something else there.
  Pin the Plutus version in any such vector — see the note at the top of this file.
- **Existing golden data**: `cardano-ledger/eras/alonzo/test-suite/golden/mainnet-alonzo-genesis.json`;
  positional arrays in `cardano-node/cardano-testnet/test/cardano-testnet-test/files/golden/queries/protocolParametersFileOut.json`
  (166/175/251 elements for V1/V2/V3). **Note**: that node file is a *testnet* parameter dump —
  its V1 list begins `205665`, not the mainnet-genesis `197209` — so use it for lengths and
  ordering, never as a mainnet value oracle.

### SCR-10: **too few** parameters — hard decode failure before PV9, silently accepted from PV9 (missing params default to `maxBound`)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides whether a cost-model update decodes, and the short list is what gets hashed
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
  ("it will return an error message") — the ADR is stale; the code and test win. Confirmed
  against `plutus` 1.67.0.0 `tagWithParamNames`
  (`plutus/plutus-ledger-api/src/PlutusLedgerApi/Common/ParamName.hs:96-112`): too few →
  `CMTooFewParamsWarn` plus `ledgerParams ++ repeat maxBound`; too many → `CMTooManyParamsWarn`
  plus truncation by `zip`.)
- **⚠ Plutus-version caveat**: the padding behaviour is a property of the **linked Plutus
  release**, not of the ledger. It holds at 1.67.0.0, the version `cardano-ledger` pins. At
  1.19.0.0 the same short list still raises `CMTooFewParamsError`, and `mkCostModelsLenient`
  would then `fail` (SCR-60). Any vector built on this finding must state the Plutus version it
  assumes; see the note at the top of this file.
- **Consequence if wrong**: pparams-update rejected/accepted differently → chain divergence at
  the epoch boundary.
- **Test vector**: assumes `plutus-ledger-api` 1.67.0.0. `{0: [1,2,3]}` as `costModels` in a
  PParamsUpdate. At decoder version 8 → decode failure `"CostModels"`. At decoder version 9 →
  `costModelsValid = {PlutusV1: [1,2,3]}`, `costModelsUnknown = {}`; and `getLanguageView` for
  V1 then yields `params = 459f010203ff`. Under `plutus` 1.19.0.0 the decoder-version-9 case
  instead fails with `"CostModel construction failure: CMTooFewParamsError …"`.
- **Existing golden data**: `eras/alonzo/impl/testlib/.../CostModelsSpec.hs` (property tests).

### SCR-11: **extra** parameters are stored verbatim, hashed, and ignored by the evaluator
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the retained extra parameters are re-serialised into the protocol parameters and hashed into the language view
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
- **⚠ Plutus-version caveat**: "longer than expected" is measured against the linked Plutus
  release's parameter list, so the threshold at which `CMTooManyParamsWarn` appears moves with
  that release. The *ledger* behaviour — store and re-serialise `cmValues` verbatim — does not.
- **Consequence if wrong**: divergent language view after a "new builtin" pparams update.
- **Test vector**: PlutusV2 with 176 params → `costModelsValid` contains all 176;
  `getLanguageView pp PlutusV2` emits `98 B0 <176 ints>`, not `98 AF <175 ints>`
  (`98 B0` = 176, `98 AF` = 175, `98 FB` = 251 are the correct 1-byte-length array headers).
- **Existing golden data**: NONE.

### SCR-12: cost models for **unknown** languages round-trip through `costModelsUnknown`, and an update erases the unknown entry for a language that becomes valid
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — unknown-language models are part of the serialised protocol parameters and of their hash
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
- **Verified**: CORRECTED by review 2026-09-03 — `guardPlutus` gates auxiliary-data scripts only; witness-set and `[tag, bytes]` scripts are gated by era, and `[2, h'…']` is PlutusV2, not V3
- **Deviation**: MUST-INHERIT — the two availability gates decide whether a transaction decodes at all, per era and per decoder version
- **Applies to**: all eras
- **Behaviour**: `costModelInitParamCount`: PlutusV1 = 166, PlutusV2 = 175, PlutusV3 = 251,
  PlutusV4 = 251 (provisional). These are only the *initial* counts (used by genesis parsing
  and by the pre-PV9 decoder); the on-chain length may drift (SCR-10/11), and the counts
  themselves track the linked Plutus release (see the note at the top of this file).

  Separately, language availability is enforced by **two different gates**, not one:
  1. **Auxiliary data** — `guardPlutus` refuses to *decode* an aux-data Plutus script before a
     given **decoder** version: aux-data map key 2 = V1 ≥ 5, key 3 = V2 ≥ 7, key 4 = V3 ≥ 9,
     key 5 = V4 ≥ 12, failing with
     `"<lang> is not supported until Version <v> major protocol version"`. This is the *only*
     place `guardPlutus` is called (`TxAuxData.hs:284` and `:296-299`).
  2. **Witness set and standalone `[tag, bytes]` scripts** — gated by **era**, not by decoder
     version, through `mkPlutusScript`/`eraUnsupportedLanguage`: Alonzo accepts V1 only,
     Babbage V1–V2, Conway V1–V3. A too-new language fails the decode of the whole witness set,
     with an era-based message, at every protocol version inside that era.

  Note the shapes involved. Witness-set Plutus scripts are **not** `[tag, bytes]`: keys 3/6/7 of
  the witness map hold plain arrays of raw byte strings, one key per language. The `[tag, bytes]`
  form is the standalone `AlonzoScript` encoding used for reference scripts and aux-data
  entries, with tags **0 native, 1 V1, 2 V2, 3 V3, 4 V4** — so `[2, h'…']` is a **PlutusV2**
  script, not V3.
- **Naive-implementation trap**: hard-coding 166/175/251 as a validation rule in Conway;
  allowing a PlutusV3 script witness in Babbage; assuming one uniform "language available from
  protocol version N" gate (the aux-data gate is per decoder version, the script gate is per
  era); or reading the `[tag, bytes]` tag as a `Language` ordinal (it is offset by one, because
  tag 0 is the native script).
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
  Call sites of `guardPlutus` — **only** the auxiliary-data decoder:
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:284` (the token-type-dispatched
  `decodeAddPlutus`) and `:296-299` (`auxDataField 2/3/4/5`).
  Witness-set path, which never consults the decoder version:
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:673-677` (keys 3/6/7) →
  `alonzoPlutusScriptDecoder` (`:737-741`) → `decodePlutusScript slang` → `mkPlutusScript`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:695-702`); raw byte-string shape at
  `TxWits.hs:531-533` and `:743-751`. Era language limits via `eraUnsupportedLanguage`:
  Alonzo `Alonzo/Scripts.hs:610-613`, Babbage
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/Scripts.hs:65-69`, Conway
  `eras/conway/impl/src/Cardano/Ledger/Conway/Scripts.hs:100-105`.
  Standalone `[tag, bytes]` encoding and decoders: `Alonzo/Scripts.hs:723-726`, `:738-742`,
  `:751-756`. The message text prints `Version 9` because `Show Version` is derived
  (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Version.hs:55-56`).
- **Consequence if wrong**: transactions accepted/rejected differently across the HF boundary.
- **Test vector**: four cases, because the two gates behave differently.
  1. Babbage witness set carrying key **7** (PlutusV3) → the whole witness set fails to decode,
     via `mkPlutusScript` / `eraUnsupportedLanguage`, at PV7 *and* PV8.
  2. Babbage auxiliary data carrying key **4** (PlutusV3) at decoder version 8 → the
     `guardPlutus` message `"PlutusV3 is not supported until Version 9 major protocol version"`.
  3. `[3, h'…']` — a PlutusV3 `AlonzoScript` — in a Babbage reference-script field → decode
     failure (era gate).
  4. `[2, h'…']` is a **PlutusV2** script and decodes successfully in Babbage.
- **Existing golden data**: `eras/*/impl/golden/translations.cbor` include per-era language sets.

---

## C. ExUnits

### SCR-14: `ExUnits` has **no total order**; all limit checks are pointwise
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the pointwise comparison decides whether a transaction or block is within its ExUnits limit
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the declared budgets set the block total and the minimum fee, including for phase-2-invalid transactions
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
- **Severity**: CONSENSUS-CRITICAL (re-graded from VALIDITY by the 2026-09-03 review: the stated consequence — a block exceeding `maxBlockExUnits` accepted via `validateExUnits`, `Alonzo/Rules/Bbody.hs:167-176` — is block-validity divergence, the same class as SCR-14/SCR-15)
- **Verified**: CORRECTED by review 2026-09-03 — no PV12 tightening — both branches are `decodeRecordNamed` size 2 and both accept indefinite arrays; severity re-graded to CONSENSUS-CRITICAL
- **Deviation**: MUST-INHERIT — the decode bound and the unbounded accumulation decide whether a block exceeding `maxBlockExUnits` is rejected
- **Applies to**: decoder, at **every** protocol version — nothing about `ExUnits` decoding
  changes at PV12 except the error label
- **Behaviour**: both fields decode as `Word64` and are rejected with
  `DecoderErrorCustom "ExUnits field" "values must not exceed maxBound :: Int64"` when
  `> 2^63 - 1`. They are then held as unbounded `Natural`, so **addition never overflows** —
  a block of many transactions can total more than `2^64` and the comparison still works on
  big integers. The bound check and the 2-element record check apply at every version:
  pre-PV12 `decode $ RecD ExUnits <! D decNat <! D decNat` goes through
  `decodeCount (RecD cn) n = decodeRecordNamed "RecD" (const n) …` with `n = 2`, and PV12+ uses
  `decodeRecordNamed "ExUnits" (const 2)` directly. Both spell the same size-2 check, and both
  reach `decodeListLenOrIndef`, so an **indefinite-length** `9f … ff` pair is accepted at every
  version too. Only the error label differs (`"RecD"` vs `"ExUnits"`).
- **Naive-implementation trap**: using Java `long` for accumulation (overflow wraps and a block
  over the limit passes); rejecting values above `2^63-1` at accumulation time rather than
  at decode time; or refusing an indefinite-length `ExUnits` array — the ledger accepts it
  (SCR-58).
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:208`
  ```haskell
  instance DecCBOR ExUnits where
    decCBOR = ifDecoderVersionAtLeast (natVersion @12) decodeExUnits $ ...
      decNat = do
        x <- decCBOR
        when (x > fromIntegral (Prelude.maxBound :: Int64))
          (cborError $ DecoderErrorCustom "ExUnits field" "values must not exceed maxBound :: Int64")
  ```
  Bound check at `ExUnits.hs:217-225`; the pre-PV12 record-length check at
  `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:482`; both paths
  reach `decodeListLenOrIndef` through `decodeRecordNamed` → `decodeListLikeT`
  (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:644-657`, `:681-693`).
- **Consequence if wrong**: overflow → a block exceeding `maxBlockExUnits` is accepted.
- **Test vector**: redeemer exUnits `[9223372036854775808, 0]` → decode failure
  (`"ExUnits field"`), at PV11 and at PV12 alike.
  Two redeemers each `[9223372036854775807, 0]` → total `18446744073709551614`, which must
  compare greater than any plausible `maxBlockExUnits` (a `uint64` accumulator wraps to `-2`).
  `9f 01 02 ff` in place of `82 01 02` decodes to `ExUnits 1 2` at every protocol version;
  `83 01 02 03` and `81 01` fail at every protocol version.
- **Existing golden data**: NONE.

### SCR-17: `txscriptfee` rounds **up** on the sum, not per component
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the single ceiling over the sum is the script fee, hence `FeeTooSmallUTxO`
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
- **Verified**: CORRECTED by review 2026-09-03 — a golden record is a 6-element array ending in `VersionedTxInfo`, and the Dijkstra corpus is a stale 5-field copy with no reader
- **Deviation**: MUST-INHERIT — silently dropping Byron inputs shifts the indices a V1 script sees; the source calls it a mistake made in Alonzo whose behaviour must be preserved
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
- **Existing golden data**: `cardano-ledger/eras/alonzo/impl/golden/translations.cbor`.
  A `TranslationInstance` record is a **6**-element array
  `[ProtVer, Language, UTxO, Tx, PlutusPurpose AsIx, VersionedTxInfo]` — the expected `TxInfo`
  is the sixth field, stored in the file, not something the reader recomputes
  (`eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Translation/TranslationInstance.hs:203-210`,
  `:220-228`).
  **This is the single most reusable artefact for TxInfo conformance** — Alonzo 2.86 MB (V1),
  Babbage 3.82 MB (V1+V2), Conway 5.85 MB (V1+V2+V3).
  **Do not use `eras/dijkstra/impl/golden/translations.cbor`.** It is a stale 5-field copy of
  the pre-2026 Conway corpus: records are `85` (no `VersionedTxInfo` field), `ProtVer` majors
  run 0–11 (outside Dijkstra's range), languages are V1–V3 only (43/25/32), it was written on
  2025-07-11 (`b4980a4d6d`) and never regenerated when the sixth field was added
  (`13627aba75`, 2026-03-08). There is no `TranslatableGen DijkstraEra`, no Dijkstra
  `gen-golden` executable and no Dijkstra golden-translation test, so
  `deserializeTranslationInstances` cannot read it at all.
  Full format notes for the three usable files are in the appendix at the end of this file.

### SCR-19: PlutusV1/V2 in **Babbage**: reference inputs, inline datums and reference scripts are translation *failures*, with distinct error constructors
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — each translation failure fails phase 2 for the whole transaction, and its identity reaches clients
- **Applies to**: BabbageEra (this entry and SCR-20 are the two halves of one table: Babbage
  here, Conway there; read them together)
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
  **Wire framing** (the same for SCR-21 and SCR-30, which also quote the inner value): a
  `CollectError` never appears alone. The UTXOS predicate failure is `CollectErrors`, tag 1,
  carrying a **list** of them — `[1, [[3, <ContextError>]]]`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:354-355`). `CollectError` tags are
  0 `NoRedeemer`, 1 `NoWitness`, 2 `NoCostModel`, 3 `BadTranslation`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Context.hs:427-431`). In Conway the
  Babbage-level context errors are wrapped once more, under tag 8
  (`eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:248-250`).
- **Existing golden data**: `eras/babbage/impl/golden/translations.cbor`.

### SCR-20: PlutusV1 in **Conway** drops the reference-script restriction but keeps the inline-datum one, and *validates* reference inputs it does not expose
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides whether a Conway V1 script's context builds, hence the phase-2 outcome
- **Applies to**: ConwayEra + PlutusV1 (the Conway half of the table whose Babbage half is
  SCR-19; read them together)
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the guard decides whether a V1/V2 context builds, and `Either` short-circuits, so the check order fixes the reported error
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
  On the wire this is wrapped as the UTXOS `CollectErrors` list — see the framing note in
  SCR-19.
- **Existing golden data**: `eras/conway/impl/golden/translations.cbor`.

### SCR-22: PlutusV3 in Conway: certificate deposits are **omitted during the bootstrap phase** (`pvMajor == 9` exactly)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the omitted deposit changes the PV9 script-context bytes; the source says the bug was exercised on mainnet and can never be removed
- **Applies to**: ConwayEra + PlutusV3, protocol major version 9 only
- **Behaviour**: `hardforkConwayBootstrapPhase pv = pvMajor pv == natVersion @9` — an
  *equality*, not `<=`. During PV9 `RegDepositTxCert`/`UnRegDepositTxCert` translate to
  `TxCertRegStaking cred Nothing` / `TxCertUnRegStaking cred Nothing`; from PV10 the deposit is
  included. **UNVERIFIED**: "this reproduces a bug that was exercised on mainnet and can never
  be removed" rests on the source comment at `Conway/TxInfo.hs:581-586` alone; mainnet history
  is not checkable from either repository. The *code* gate (`pvMajor pv == natVersion @9`,
  `Conway/Era.hs:257-258`) and the test that pins both sides of it
  (`TxInfoSpec.hs:43-59`) are verified.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the rule moves from phase 1 to phase 2 at PV11, which changes whether collateral is forfeited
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the zero-lovelace mint entry is what V1/V2 minting policies enumerate; the source calls it hysterical raisins and scripts depend on it
- **Applies to**: all eras, PlutusV1/V2 (`transMintValue`); PlutusV3 uses `MintValue` from the
  same `Value` and drops the ada entry only via `PV1.getValue`
- **Behaviour**: `transMintValue m = transCoinToValue zero <> transMultiAsset m` — the ledger
  mint field is a `MultiAsset` (no ada), but the Plutus `Value` handed to V1/V2 scripts is
  prefixed with an ada entry of quantity **0**, because the field used to be a `MaryValue`.
  Scripts that enumerate the mint map see `{"": {"": 0}, policy: {...}}`.
- **Naive-implementation trap**: building the mint `Value` from the multi-asset map only —
  `Value.flattenValue`, `AssocMap.toList` and `length` on the mint map then differ, and
  real-world minting policies do inspect it. The trap depends on Plutus `Value`'s `<>` being
  `unionWith (+)` over an association list that keeps left-operand order and retains zero
  entries (`plutus/plutus-ledger-api/src/PlutusLedgerApi/V1/Value.hs:213-215,297-304`,
  `plutus/plutus-tx/src/PlutusTx/AssocMap.hs:202-214`) — **UNVERIFIED** beyond `plutus`
  1.19.0.0: that ordering was read at 1.19.0.0 and not diffed against the pinned 1.67.0.0.
  The ledger side (`transMintValue = transCoinToValue zero <> transMultiAsset m`) is verified.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the inclusive upper bound is asymmetric and wrong, but Alonzo and Babbage scripts were validated against it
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the truncation sets the boundary millisecond of every time-locked script
- **Applies to**: all eras
- **Behaviour**: `slotToPOSIXTime ei sysStart s =
  POSIXTime (truncate (nominalDiffTimeToSeconds (utcTimeToPOSIXSeconds t) * 1000))` where
  `t = epochInfoSlotToUTCTime ei sysStart s`. The intermediate is `NominalDiffTime`
  (pico-second `Fixed E12`), so the arithmetic is exact rational, and the final conversion
  **truncates toward zero**, it does not round. A slot past the forecast horizon yields `Left`,
  translated to `TimeTranslationPastHorizon Text` (`AlonzoContextError` tag 7).
  Note that *two different* `EpochInfo` objects are in play — the phase-1 `OutsideForecast`
  guard extends its own, while `TxInfo` uses the caller-supplied one. See SCR-57.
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
  The arithmetic `1506203091 + 4492800·20 = 1596059091` is verified, as are `startTime`,
  `slotDuration = 20000` ms and `k = 2160` (epoch = 10k = 21600 slots) in
  `cardano-node/configuration/cardano/mainnet-byron-genesis.json:14517,14534,14539`.
  **UNVERIFIED**: the *208-epoch* Byron length — equivalently the Shelley start slot 4 492 800 —
  is chain history and appears in neither repository. Take it from a chain source before
  relying on the mainnet row.
- **Existing golden data**: `eras/conway/impl/testlib/.../TxInfoSpec.hs:95-99`.

### SCR-27: required signers appear in the context in **key-hash byte order**, and are also witness-required
- **Severity**: CONSENSUS-CRITICAL (re-graded from VALIDITY by the 2026-09-03 review: `txInfoSignatories` is script-visible, `Alonzo/Plutus/TxInfo.hs:344-345`, so a wrong order changes script results exactly as SCR-28 does)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `txInfoSignatories` is script-visible, so its order changes script results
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

### SCR-28: `txInfoData` and `txInfoWdrl` are ordered by ledger `Ord`, not by wire order — and the withdrawal order differs between PlutusV1/V2 and PlutusV3
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the Plutus `StakingCredential` withdrawal order holds for PlutusV1/V2 only; PlutusV3 uses ledger `AccountAddress` order (script credentials first)
- **Deviation**: MUST-INHERIT — scripts index into `txInfoWdrl` and `txInfoData`, so the two orders decide what a script reads
- **Applies to**: `txInfoData` — all eras and languages. `txInfoWdrl` — **the orders differ by
  language**: Alonzo/Babbage/Conway PlutusV1 and PlutusV2 use the Plutus order; Conway PlutusV3
  uses the ledger order.
- **Behaviour**: `txInfoData = transDataPair <$> Map.toList (datsTxWits)` — ordered by
  **datum hash** ascending, in every era and language.

  `txInfoWdrl` splits:
  - **PlutusV1 and PlutusV2**: the ledger builds an intermediate
    `Map PV1.StakingCredential Integer` and lists it in *Plutus* `StakingCredential` order,
    which for `StakingHash` follows the Plutus `Credential` constructor order —
    `PubKeyCredential` **before** `ScriptCredential`, then by hash. This is the **opposite** of
    the ledger's own `Credential` ordering used for redeemer indices (SCR-32).
    Babbage and Conway reuse the Alonzo function for V1, and V2 wraps its result unchanged.
  - **PlutusV3**: no intermediate Plutus map exists. `transTxBodyWithdrawals` is
    `transMap transAccountAddress transCoinToLovelace (unWithdrawals …)`, and `transMap` is
    `PV3.unsafeFromList . map … . Map.toList` — so the list is in the ledger's
    `Map AccountAddress Coin` order. `AccountAddress` derives `Ord` on `(aaNetworkId, aaId)`
    and `Credential` derives `Ord` with `ScriptHashObj` first, so for V3 **script credentials
    come first**, which is the *same* order as the withdrawal redeemer index (SCR-32).
    `PV3.Map` is an association list, so nothing re-sorts it on the Plutus side.
- **Naive-implementation trap**: emitting datums in the order they appear in the witness set;
  reusing the ledger withdrawal ordering for the V1/V2 Plutus withdrawal list; or — the trap
  the previous version of this entry set — applying the V1/V2 Plutus ordering to **V3** as
  well. The two orders are exact reverses for a mixed script/key withdrawal set.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:332`
  ```haskell
  transWithdrawals (Withdrawals mp) = Map.foldlWithKey' accum Map.empty mp
    where accum ans accountAddress (Coin n) =
            Map.insert (PV1.StakingHash (transAccountAddress accountAddress)) n ans
  transTxBodyWithdrawals txBody = Map.toList (transWithdrawals (txBody ^. withdrawalsTxBodyL))
  ```
  (`Alonzo/Plutus/TxInfo.hs:332-340`; reused for V1 by `Babbage/TxInfo.hs:366` and
  `Conway/TxInfo.hs:443`, and wrapped for V2 by
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:411`
  (`PV2.unsafeFromList $ Alonzo.transTxBodyWithdrawals txBody`) and
  `eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:489`.)
  and `TxInfo.hs:348-349` (`transTxWitsDatums`).

  PlutusV3, a different code path:
  `eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:577-579` (used at `:538`)
  ```haskell
  transTxBodyWithdrawals txBody =
    transMap transAccountAddress transCoinToLovelace (unWithdrawals (txBody ^. withdrawalsTxBodyL))
  ```
  with `transMap = PV3.unsafeFromList . map … . Map.toList` (`Conway/TxInfo.hs:726-728`).
  Ledger orderings: `libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:183-190`
  (`AccountAddress` derives `Ord` on `(aaNetworkId, aaId)`),
  `libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:98-101` (`ScriptHashObj` first).
  Plutus ordering (checked at 1.67.0.0):
  `plutus/plutus-ledger-api/src/PlutusLedgerApi/V1/Credential.hs:30-37`
  (`PubKeyCredential` first).
- **Consequence if wrong**: scripts that index into `txInfoWdrl`/`txInfoData` (a common
  "withdraw-zero" trick) read the wrong element.
- **Test vector**: withdrawals for a script credential `S` and a key credential `K` on the
  same network:
  - PlutusV1 and PlutusV2 `txInfoWdrl` = `[K, S]`
  - PlutusV3 `txInfoWdrl` = `[S, K]`
  - the withdrawal **redeemer index** is `Withdrawing 0 = S` in every language (SCR-32)

  So V3 agrees with the redeemer index and V1/V2 do not; SCR-32 remains the canonical
  statement of the redeemer-index order, and this entry the canonical statement of the
  context order.
- **Existing golden data**: `eras/*/impl/golden/translations.cbor`.

### SCR-29: PlutusV2/V3 `txInfoRedeemers` is built from **all** redeemers, and an unresolvable pointer fails the whole context
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — an unresolvable pointer fails the whole V2/V3 context, hence phase 2 for every script in the transaction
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
- **Severity**: CONSENSUS-CRITICAL (re-graded from VALIDITY by the 2026-09-03 review: a Byron reference input fails V2/V3 context construction, `Babbage/TxInfo.hs:393`, `:161`, so the outcome is a phase-2 failure with collateral forfeited where a passing script was expected — UTxO divergence, not merely a wrong error)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a Byron reference input fails the context, so collateral is forfeited where a passing script was expected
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
  `BadTranslation (ByronTxOutInContext (TxOutFromInput txIn))` (CBOR `[3,[0,[0,txIn]]]`),
  carried on the wire inside the UTXOS `CollectErrors` list — see the framing note in SCR-19.
- **Existing golden data**: `eras/babbage/impl/golden/translations.cbor`.

### SCR-31: `TxInfo` is memoised per language per transaction, but the *script purpose* is per script
- **Severity**: COSMETIC (performance/architecture), VALIDITY at the Dijkstra boundary
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — the `TxInfo` a script sees is fixed (and from Dijkstra varies by purpose), but whether Bean memoises it per language or recomputes it per script is its own choice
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the index order decides which redeemer a script receives, and script credentials sorting first is the opposite of the serialised byte order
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
  - **Voting** (Conway): `Map.keys (unVotingProcedures …)` — `Map Voter …`, so the order is
    `Ord Voter`; spelled out in SCR-59.
  - **Proposing** (Conway): order of appearance in the `OSet ProposalProcedure`.
  Indices are `Word32`, assigned by `zipAsIxItem` starting at 0, **including** entries that
  need no script (an input paying to a key hash still consumes an index).
  This entry is the canonical statement of the **redeemer-index** order. The order in which
  withdrawals appear inside the *script context* is a separate question with a different
  answer for PlutusV1/V2 — see SCR-28.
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
- **Severity**: CONSENSUS-CRITICAL (re-graded from VALIDITY by the 2026-09-03 review, which observed that this entry and SCR-34 produce the identical consequence — `ExtraRedeemers`/`MissingRedeemers` from `Alonzo/Rules/Utxow.hs:258-273` — and asked for one grade; SCR-34's is the one kept)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the symmetric difference decides whether the transaction is accepted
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
- **Verified**: CORRECTED by review 2026-09-03 — the vector's registration certificates need no witness in Alonzo/Babbage; replaced with `ShelleyDelegCert` certificates
- **Deviation**: MUST-INHERIT — the first-occurrence index is deliberately preserved for Alonzo and Babbage history; a plain enumeration diverges on replay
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
- **Test vector**: Babbage tx, `certs = [delegA, delegB, delegA]` — all three are
  `ShelleyDelegCert`, `delegA` delegating script credential `hA` and `delegB` script credential
  `hB` → needed purposes `[(Certifying 0, hA), (Certifying 1, hB), (Certifying 0, hA)]`;
  the redeemer set must be exactly `{Certifying 0, Certifying 1}` (a `Certifying 2` redeemer is
  an `ExtraRedeemers` failure).
  **The certificate type matters.** In Alonzo and Babbage the certificates are `ShelleyTxCert`,
  and `getScriptWitnessShelleyTxCert` returns `Nothing` for `ShelleyRegCert`
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:580-586`), so a **registration**
  certificate never yields a `Certifying` purpose at all
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:351-352`). Only `ShelleyUnRegCert cred`
  and `ShelleyDelegCert cred _` produce `credScriptHash cred`. A vector built from
  registration certificates exercises nothing.
- **Existing golden data**: NONE.

### SCR-35: `PlutusPurpose` CBOR group tags are fixed and shared between the redeemer key and the failure encodings
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the purpose tags are in the redeemer map key, hence in the script-integrity preimage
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
  `a1 82 01 02 82 d87980 82 1903e8 1907d0`. Byte-for-byte: the key `82 01 02` is the
  group-derived `EncCBOR` via `CBORGroup` (`Conway/Scripts.hs:236-240`, `listLen 2` at `:275`),
  the value `82 d87980 82 1903e8 1907d0` is the `(Data, ExUnits)` pair with
  `ExUnits = [mem, steps]` (`ExUnits.hs:205-206`).
- **Existing golden data**: `eras/conway/impl/golden/tx.cbor`.

---

## F. Datums

### SCR-36: a datum witness is required only for **PlutusV1/V2** spending scripts; PlutusV3 needs none (CIP-69) and an inline datum satisfies the requirement
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides whether a script input is spendable without a datum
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides whether a Babbage transaction carrying a reference input's datum is accepted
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the inline datum decides the argument list a script receives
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — which inputs contribute reference scripts decides whether the witness set is complete
- **Applies to**: Babbage onwards
- **Behaviour**: `getBabbageScriptsProvided` =
  `getReferenceScripts utxo (referenceInputs ∪ inputs) \`Map.union\` witnessScripts`.
  `Map.union` is **left-biased**, so a reference script shadows an identically-hashed witness
  script (immaterial, since the key is the hash). Collateral inputs are **not** consulted.
  The hash is recomputed from the script bytes with the era prefix tag — SCR-50 is the
  canonical statement of the prefix tags and the hash function — so a reference script whose
  bytes do not hash to the address's payment credential simply never resolves.
  This entry is the canonical statement of *which inputs* contribute to `scriptsProvided`;
  SCR-52 points here rather than restating it.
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
  Prefix tags and the hash function are stated once, in SCR-50
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:525,545,565,586`,
  `libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:609-614`).
- **Consequence if wrong**: `MissingScriptWitnessesUTXOW` on valid transactions.
- **Test vector**: Babbage tx whose *spending* input's UTxO entry carries the very script that
  locks it (`referenceScript` on the same output being spent) → the script resolves, no
  witness needed.
- **Existing golden data**: NONE.

### SCR-40: a script supplied **both** as a reference script and as a witness is an `ExtraneousScriptWitnessesUTXOW` failure
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — supplying a script both ways is a rejection, so a laxer `extra` set accepts transactions the chain rejects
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the duplicate-counting size sets the minimum fee and the block-level limit
- **Applies to**: Conway onwards
- **Behaviour**: `txNonDistinctRefScriptsSize` sums `originalBytesSize` over
  `getReferenceScriptsNonDistinct utxo (referenceInputs ∪ inputs)` — a **list**, so the same
  script referenced from two different inputs is counted twice; but an input that appears in
  both sets is only counted once (the union de-duplicates the *input*, not the script).
  At block level, `totalRefScriptSizeInBlock` for `pvMajor <= 10` simply sums per transaction
  against the *pre-block* UTxO; from PV11 it threads an accumulating UTxO so that outputs
  created earlier in the block (or the collateral-return output of a phase-2-invalid tx)
  become visible to later transactions. That accumulator only ever **unions** outputs in; it
  never deletes inputs the block has already consumed — see SCR-56.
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
- **Verified**: CORRECTED by review 2026-09-03 — the PPUP/GOV rule is not run at all for a `Phase2Invalid` transaction in any era
- **Deviation**: MUST-INHERIT — the phase-2-invalid path decides the resulting UTxO set and fee pot
- **Applies to**: Alonzo vs Babbage onwards
- **Behaviour**: when `isPhase2Valid == Phase2Invalid`:
  - **Alonzo**: remove the collateral inputs from the UTxO; add their *entire* ada value to
    `utxosFees`; produce no outputs. Deposits/refunds/certificates are **not** applied.
  - **Babbage/Conway**: remove the collateral inputs; **add the collateral return output**
    (at `TxIn (txid, |outputs|)`); add `collAdaBalance = sum(collateral ada) - collateralReturn ada`
    to `utxosFees`; adjust the instant stake by deleting the collateral inputs and adding the
    collateral output.
  In both cases the *ordinary* outputs, certificates, withdrawals, deposits, and the governance
  state are **not** applied. In **every** era the PPUP/GOV rule is not run at all for a
  `Phase2Invalid` transaction: the governance state passes straight through unchanged. Alonzo's
  `alonzoEvalScriptsTxInvalid` ends with `pure pup`, returning the *input* governance state
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:230-245`); Babbage's
  `utxosTransition` does `babbageEvalScriptsTxInvalid @era stAnnTx; pure pup`
  (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:104-127`); Conway delegates to
  Babbage (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxos.hs:228-231`).
- **Naive-implementation trap**: applying the collateral return in Alonzo (there is none);
  crediting the full collateral value as fee in Babbage (the return is subtracted); or running
  the PPUP/GOV rule on the invalid path and then discarding its result — it is never run, so
  its *side effects* (events, failures) must not appear either.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the collateral return's `TxIx` is a permanent UTxO key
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — Babbage accepts multi-asset collateral that Alonzo rejects, and the accumulated failure order reaches clients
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the exact equality and the inclusive percentage boundary decide transaction validity, and the reported required amount reaches clients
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
- **Severity**: CONSENSUS-CRITICAL for the `ValidationTagMismatch` half; COSMETIC for the "Alonzo silently skips" half (re-graded by the 2026-09-03 review: that half is unreachable — both `AlonzoContextError` constructors are pre-empted by phase-1 checks, `TranslationLogicMissingInput` by `BadInputsUTxO` and `TimeTranslationPastHorizon` by `OutsideValidityIntervalUTxO`/`OutsideForecast`, `Alonzo/Rules/Utxo.hs:379-398`)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a tag mismatch is a phase-1 rejection with no collateral taken, a different UTxO outcome from a phase-2 failure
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
- **Test vector**: the tag-mismatch half is directly testable — a Babbage tx tagged
  `Phase2Valid` whose script returns false → `ValidationTagMismatch (IsValid True)
  (FailedUnexpectedly …)`, transaction rejected, **no collateral taken**; tagged
  `Phase2Invalid` with a passing script → `ValidationTagMismatch (IsValid False)
  PassedUnexpectedly`.
  The Alonzo-skip half has **no reachable transaction-level vector** — every input that could
  trigger it is pre-empted in phase 1. Test it at the type level instead: assert that an Alonzo
  harness has no case in which the `CollectErrors` list contains a `BadTranslation`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:177-187` filters it out), and
  that the corresponding Babbage/Conway case *does* produce `CollectErrors`.
- **Existing golden data**: `eras/alonzo/test-suite/golden/TagMismatchDescription.json`,
  `eras/alonzo/test-suite/golden/IsValid.json`,
  `eras/alonzo/test-suite/golden/FailureDescription.json`.

### SCR-47: the `IsValid` field is **optional** in the transaction CBOR (3- or 4-element record), and excluded from the size computation
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the optional flag decides decodability, and its exclusion from the size decides the minimum fee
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a missing transaction bound makes the predicate False, which decides whether a native script passes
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a negative `M` makes the script unconditionally true, so rejecting it rejects a script the chain accepts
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
- **Verified**: CORRECTED by review 2026-09-03 — the script bytes include the `581c` byte-string header; hash vector recomputed
- **Deviation**: MUST-INHERIT — the shared tags and the `0x00` prefix are what keep Shelley UTxOs spendable after the Allegra fork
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
- **Test vector**: `RequireSignature` over the all-zero key hash `kh = 00…00` (28 bytes). The
  key hash is a CBOR **byte string**, so the memoised script bytes are 32 bytes, not 30 — the
  `58 1c` length header is part of them:
  `8200581c00000000000000000000000000000000000000000000000000000000`.
  `hashScript = blake2b-224(00 ‖ script bytes) =
  9dcfe5a661b6bc3af0999d06416d95842ba7c693dc0e246f5e0a5e33`, identical in Shelley (`MultiSig`)
  and Allegra onwards (`Timelock`).
  This entry is the canonical statement of the script prefix tags: `0x00` native,
  `0x01` PlutusV1, `0x02` PlutusV2, `0x03` PlutusV3, `0x04` PlutusV4
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:525,545,565,586`); SCR-39
  points here. The prefix is prepended to the raw bytes, with no CBOR wrapper around the
  concatenation, and `ADDRHASH = Blake2b_224`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Internal.hs:132`).
- **Existing golden data**: NONE.

### SCR-51: native scripts are validated **only when needed**, and only against the transaction's VKey witnesses
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — validating an unneeded native script rejects transactions the chain accepts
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the language set is exactly what `mkScriptIntegrity` hashes
- **Applies to**: Alonzo onwards (Babbage onwards for the reference-script part)
- **Behaviour**: `asatPlutusLanguagesUsed =
  Set.fromList [plutusLanguage spr | (_, SupportedPlutusRunnable spr) <- plutusScriptsUsed]`
  where `plutusScriptsUsed` comes from `resolveNeededPlutusScriptsWithPurpose`, which walks
  `scriptsNeeded` and looks each hash up in `scriptsProvided` — whose membership rule is stated
  once, in SCR-39 (reference scripts from spending ∪ reference inputs, unioned with the witness
  scripts). Consequences:
  - A Plutus script supplied as a witness or reference script but **not needed** contributes
    **no** language, so it does **not** appear in the script integrity hash.
  - A needed hash with **no** provided script contributes no language either.
  - A native script never contributes.
  - This set is what `mkScriptIntegrity` maps through `getLanguageView`.
  - The set is computed **per transaction from `scriptsProvided`**, never from the block-level
    Plutus script cache. `resolveNeededPlutusScriptsWithPurpose` does consult that cache, but
    only to reuse an already-deserialised `PlutusRunnable` for a hash it has *already* found in
    `scriptsProvided`; a cached script that this transaction does not provide contributes no
    language. Since the hash determines the prefix tag, a cache hit can never change the
    language either (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:452-462`).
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
  The language view set is `{PlutusV1, PlutusV2}`; the resulting map bytes and their hash are
  in SCR-03, which owns that vector — this entry's assertion is only that the *set* is
  `{PlutusV1, PlutusV2}` and not `{PlutusV1}`.
- **Existing golden data**: NONE.

---

## K. Witness-set decoding, block accounting and failure numbering

Findings SCR-53 … SCR-62 come from the gap analysis of the 2026-09-03 adversarial review and
were written from the ledger source directly.

### SCR-53: empty redeemer, datum and script sets **cannot appear on the wire** from decoder version 9
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — an empty collection is a decode failure from PV9, so accepting it accepts a block the chain rejects
- **Applies to**: the Alonzo transaction witness set (keys 1, 3, 4, 5, 6, 7); the split is at
  decoder version 9 (Conway)
- **Behaviour**: from decoder version 9 every collection in the witness set is decoded by a
  **non-empty** decoder, and an empty encoding is a hard decode failure of the whole witness set:
  - **key 5, redeemers, map form** — entries are accumulated and then
    `fail "Expected redeemers map to be non-empty"` if none were read.
  - **key 5, redeemers, list form** — `decodeNonEmptyList decodeAnnElement`. (At PV12 the list
    form is rejected outright: `"List encoding of redeemers not supported starting with PV 12"`.)
  - **key 4, `TxDats`** — PV9–11 `decodeNonEmptyList decCBOR`; PV12+
    `noDuplicateNonEmptySetAsMapDecoderAnn`, also non-empty.
  - **key 1, native scripts** — PV9–11 `decodeNonEmptyList hashedNativeSciptDecoder`; PV12+
    `noDuplicateNativeScriptsDecoder`.
  - **keys 3/6/7, Plutus scripts** — `scriptDecoderV9` ends with
    `when (Map.null scriptMap) $ fail "Empty list of scripts is not allowed"`.

  Below decoder version 9 all five accept the empty form (`decodeList …`, `scriptDecoder`).
  The encoder never produces one at any version, because each key is written under
  `Omit null` — an empty collection means the key is **absent**, not present-and-empty. So the
  only empty redeemer/datum bytes that exist anywhere are the ones the ledger constructs itself
  for the script integrity preimage (SCR-04).
- **Naive-implementation trap**: round-tripping "key absent" as "key present, empty"; or writing
  one lenient decoder for all versions, which then admits `{5: a0}`, `{4: 80}` and `{3: 80}` —
  transactions the reference node rejects. SCR-05/SCR-06 discuss empty-set *bytes* and are
  easily misread as implying empty *wire* forms are legal.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:574-581`
  ```haskell
      decodeMapRedeemers = decodeRedeemersWith $ do
        (_, xs) <- decodeListLikeWithCount decodeMapLenOrIndef (:) $ \_ -> do ...
        case NE.nonEmpty xs of
          Nothing -> fail "Expected redeemers map to be non-empty"
          Just neList -> pure $ NE.reverse neList
  ```
  and `TxWits.hs:748-752`
  ```haskell
  scriptDecoderV9 decodeScript = do
    allowTag setTag
    scriptMap <- decodeMapLikeEnforceNoDuplicates decodeListLenOrIndef $ ...
    when (Map.null scriptMap) $ fail "Empty list of scripts is not allowed"
  ```
  Other sites: redeemers list form `TxWits.hs:582-583`, pre-PV9 `:565-567`;
  `TxDats` `:337-350` (PV9–11) and `:352-354` (PV12+); native scripts `:689-704`;
  Plutus script keys `:643-649`, `:673-677`, `:733-742`.
  Encoder `Omit null`: `TxWits.hs:527-546`.
- **Consequence if wrong**: a transaction — and therefore a block — accepted that the reference
  node rejects: chain divergence.
- **Test vector**: Conway (decoder version 9) witness sets, each of which must **fail** to
  decode:
  - `a1 05 a0` → `"Expected redeemers map to be non-empty"`
  - `a1 04 80` and `a1 04 d9010280` → non-empty-list failure
  - `a1 03 80` → `"Empty list of scripts is not allowed"`
  - `a1 01 80` → non-empty-list failure

  The same four at decoder version 8 (Babbage) all decode successfully, to empty collections.
- **Existing golden data**: NONE.

### SCR-54: **duplicate redeemer keys collapse, last one wins** — and the hashed bytes keep both
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — last-wins on duplicate redeemer keys sets the redeemer a script receives and the declared ExUnits, while the hash covers both entries
- **Applies to**: Alonzo onwards, every protocol version, both the map and the list encoding
- **Behaviour**: neither redeemer decoder checks for duplicate keys. The map form accumulates
  `(purpose, (data, exUnits))` pairs into a list and hands them to `Map.fromList`; the list form
  does the same. `Map.fromList` retains the **last** occurrence of a repeated key, so a wire map
  with two entries for `Spending 0` decodes to a single entry holding the *second* one — and the
  first entry's `ExUnits` vanish from `totExUnits` (SCR-15) and from the fee.
  This is unchanged at PV12: PV12 rejects the *list encoding*, not duplicate keys.
  Redeemers are the outlier here. `TxDats` rejects duplicates from PV12 (SCR-55), and the
  witness script sets reject them from PV9 (`decodeMapLikeEnforceNoDuplicates`).
  Because `Redeemers` is a `MemoBytes` (SCR-05), `originalBytes` still contains **both**
  entries, so the script integrity hash is computed over the duplicated wire bytes while the
  ledger model holds one.
- **Naive-implementation trap**: rejecting duplicate CBOR map keys as malformed (the node
  accepts them); keeping the *first* occurrence, which is the other natural choice; or
  re-encoding the parsed map to compute the script integrity hash, which emits one entry where
  the wire had two.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:570-583`
  ```haskell
      decodeRedeemersWith nonEmptyDecoder =
        mapTraverseableDecoderA nonEmptyDecoder (RedeemersRaw . Map.fromList . NE.toList)
  ```
  (the map branch at `:574-581`, the list branch at `:582-583`, the pre-PV9 branch at
  `:565-567`, all funnelling into `Map.fromList`); PV12 rejects only the list form, `:561-563`.
  Contrast `decodeMapLikeEnforceNoDuplicates` for scripts, `TxWits.hs:750`.
- **Consequence if wrong**: divergent `totExUnits` (hence divergent minimum fee and block
  ExUnits total), divergent redeemer contents handed to the script, or a transaction rejected
  that the node accepts.
- **Test vector**: Conway PV9, a 2-entry CBOR map with the **same** key:
  `a2 820000 82 d87980 82 01 01 820000 82 d87981 82 02 02`.
  Must decode. The resulting `Redeemers` has exactly one entry,
  `Spending 0 ↦ (d87981, ExUnits {mem = 2, steps = 2})` — the second. `totExUnits` is
  `{mem 2, steps 2}`, **not** `{mem 3, steps 3}`. The script integrity preimage is the full
  25-byte two-entry wire encoding, not a re-encoded single entry.
- **Existing golden data**: NONE.

### SCR-55: `TxDats` set-tag and duplicate handling changes twice — at PV9 and again at PV12
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the two switches decide decodability, and the received bytes decide the script-integrity hash
- **Applies to**: witness-set key 4, decoder versions < 9, 9–11, and ≥ 12
- **Behaviour**: three distinct decoders:
  - **< 9**: `decodeList decCBOR` then `Map.fromElems hashData`. A plain CBOR array; the `258`
    tag is **not** accepted; empty is accepted; duplicates collapse silently.
  - **9–11**: `allowTag setTag` — the `258` tag is **optional**, both `d9 0102 81 …` and
    `81 …` decode — then `decodeNonEmptyList decCBOR` and `Map.fromElems hashData`. Empty is
    rejected (SCR-53); duplicates still collapse silently.
  - **≥ 12**: `noDuplicateNonEmptySetAsMapDecoderAnn`, keyed by `hashData`. Duplicates are a
    **decode failure**.

  At every version `TxDats` is a `MemoBytes`, so the script integrity hash is over the received
  bytes — including a duplicate that the model collapsed, and including or excluding the `258`
  tag exactly as received (SCR-04 rows 3–4, SCR-05).
- **Naive-implementation trap**: requiring the `258` tag at PV9–11 (it is optional), accepting
  it before PV9 (it is not allowed), or rejecting duplicates before PV12 (they are legal and
  collapse). Note that a duplicate datum is *semantically* harmless — identical datums hash
  identically — but it changes the bytes and therefore the script integrity hash.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:337-354`
  ```haskell
  instance Era era => DecCBOR (Annotator (TxDatsRaw era)) where
    decCBOR =
      ifDecoderVersionAtLeast (natVersion @9)
        ( ifDecoderVersionAtLeast (natVersion @12)
            noDuplicatesDatsDecoder
            ( allowTag setTag
                >> mapTraverseableDecoderA
                     (decodeNonEmptyList decCBOR)
                     (TxDatsRaw . Map.fromElems hashData . NE.toList) ) )
        (mapTraverseableDecoderA (decodeList decCBOR) (TxDatsRaw . Map.fromElems hashData))
  ```
  `noDuplicateNonEmptySetAsMapDecoderAnn` at `TxWits.hs:327-335`.
- **Consequence if wrong**: transactions accepted or rejected differently across PV9 and PV12
  boundaries; or a wrong script integrity hash for a transaction carrying a duplicated datum.
- **Test vector**: `d9010282 d87980 d87980` (tagged set, same datum twice):
  - decoder version 8 → **fails** (the `258` tag is not allowed)
  - decoder version 9–11 → decodes to a 1-element `TxDats`
  - decoder version 12 → **fails** (duplicate)

  `82 d87980 d87980` (untagged) → decodes at versions 8 and 9–11, fails at 12.
  `d9010281 d8799f80ff` and `81 d8799f80ff` both decode at 9–11 and produce **different**
  script integrity hashes (SCR-04 rows 3 and 4).
- **Existing golden data**: NONE.

### SCR-56: the PV11 block-level reference-script accumulator adds outputs but never removes consumed inputs
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis; re-graded INTEROP -> CONSENSUS-CRITICAL on 2026-09-03 after re-reading `totalRefScriptSizeInBlock`. The review graded this reporting-only, which holds for the specific already-spent-input case it considered, but the accumulator rule sets the total for *every* PV11 block: modelling `accUtxo` as a real UTxO that deletes spent inputs yields a strictly smaller total, so such an implementation accepts blocks the node rejects with `BodyRefScriptsSizeTooBig`. That is a block-validity divergence, not a reporting difference.
- **Deviation**: MUST-INHERIT — the never-shrinking accumulator sets every PV11 block's reference-script total, hence `BodyRefScriptsSizeTooBig`
- **Applies to**: Conway, `pvMajor >= 11`, the BBODY reference-script size check
- **Behaviour**: `totalRefScriptSizeInBlock` folds `(accUtxo, accSum)` over the block's
  transactions. For each transaction it (a) computes `txNonDistinctRefScriptsSize (UTxO accUtxo)`
  against the accumulator **as it stands before that transaction**, then (b) `Map.union`s in
  that transaction's outputs — `txouts` when `Phase2Valid`, `collOuts` otherwise. It never
  deletes the inputs the transaction consumed. Two consequences:
  - a transaction cannot see its **own** outputs (the size is computed before the union);
  - a transaction *can* still see an output that an **earlier** transaction in the block already
    spent, and its reference-script size is counted from that stale entry.
- **Naive-implementation trap**: modelling `accUtxo` as a faithfully applied UTxO — deleting
  spent inputs as well as inserting new outputs. That gives a **smaller** block total, so a
  block the reference node rejects with `BodyRefScriptsSizeTooBig` may be accepted. Also
  performing the union *before* the size computation, which lets a transaction reference its own
  outputs.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:366-379`
  ```haskell
  totalRefScriptSizeInBlock protVer txs (UTxO utxo)
    | pvMajor protVer <= natVersion @10 =
        getSum $ foldMap' (Monoid.Sum . txNonDistinctRefScriptsSize (UTxO utxo)) txs
    | otherwise = snd $ F.foldl' accum (utxo, 0) txs
    where
      accum (!accUtxo, !accSum) tx =
        let updatedUtxo = accUtxo `Map.union` unUTxO toAdd
            toAdd | Phase2Valid <- tx ^. isPhase2ValidTxL = txouts $ tx ^. bodyTxL
                  | otherwise = collOuts $ tx ^. bodyTxL
         in (updatedUtxo, accSum + txNonDistinctRefScriptsSize (UTxO accUtxo) tx)
  ```
  Consumer: `Bbody.hs:352-364` (`BodyRefScriptsSizeTooBig`, `ppMaxRefScriptSizePerBlockG`).
- **Consequence if wrong**: a block accepted or rejected differently at the
  `maxRefScriptSizePerBlock` boundary. The specific "references an already-spent input" case is
  invalid in LEDGERS anyway, so there the divergence is only in *which* predicate failure is
  reported — but the accumulator rule affects every block's total, not only that case.
  SCR-41 states the per-transaction half of this rule.
- **Test vector**: a PV11 Conway block of two transactions. Tx A spends `i`, where `utxo[i]`
  carries a 1000-byte reference script. Tx B has `referenceInputs = {i}`. The block total is
  **2000**, not 1000: `i` is still present in `accUtxo` when tx B is measured.
  Second case: tx A creates an output carrying a 1000-byte reference script and *also* names it
  in its own `referenceInputs` — it contributes **0** to tx A's own measurement.
- **Existing golden data**: NONE.

### SCR-57: two different `EpochInfo` objects govern slot → time, and only one of them is extended
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the two horizons decide whether a transaction fails in phase 1 or phase 2, which changes whether collateral is taken
- **Applies to**: Alonzo onwards
- **Behaviour**: the phase-1 `OutsideForecast` guard and the script-context time translation do
  **not** use the same `EpochInfo`.
  - Phase 1: `validateOutsideForecast` builds `ei' = unsafeLinearExtendEpochInfo slotNo ei` and
    checks only that `epochInfoSlotToUTCTime ei' sysSt ifj` is `Right`. It runs **only** when
    the transaction has a non-empty redeemer map **and** an `invalidHereafter` bound.
  - Phase 2: `toPlutusTxInfo` translates the validity interval with the caller-supplied
    `ltiEpochInfo`, unextended.

  The two have different horizons. A transaction can therefore pass the phase-1 forecast guard
  and still fail context translation with `TimeTranslationPastHorizon`, and a transaction with
  no redeemers or no upper bound skips the phase-1 guard entirely.
- **Naive-implementation trap**: threading one `EpochInfo` through both, or treating the phase-1
  guard as a proof that the phase-2 translation cannot fail on time. Also: applying the phase-1
  guard to transactions that have an `invalidHereafter` but **no** redeemers — the ledger does
  not.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:390-398`
  ```haskell
  validateOutsideForecast ei slotNo sysSt tx =
    case tx ^. bodyTxL . vldtTxBodyL of
      ValidityInterval _ (SJust ifj)
        | not . null $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL ->
            let ei' = unsafeLinearExtendEpochInfo slotNo ei
             in failureUnless (isRight (epochInfoSlotToUTCTime ei' sysSt ifj)) $ OutsideForecast ifj
      _ -> pure ()
  ```
  Phase-2 side: `ltiEpochInfo` in
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Context.hs:107` and its use at
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:140,144`; the translation itself
  is SCR-26.
- **Consequence if wrong**: a transaction wrongly rejected in phase 1 (no collateral taken) or
  wrongly failing phase 2 (collateral forfeited) — different UTxO outcomes for the same
  transaction.
- **Test vector**: a transaction with redeemers and `invalidHereafter = s`, where `s` lies past
  the supplied `EpochInfo`'s horizon but inside `unsafeLinearExtendEpochInfo slotNo`'s: phase 1
  must **pass**, and the V1/V2/V3 context translation must still be attempted with the
  unextended info. The same transaction with the redeemer map removed must skip the phase-1
  check altogether.
- **Existing golden data**: NONE.

### SCR-58: the `Redeemer` record and the `ExUnits` pair both accept **indefinite-length** arrays
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — indefinite-length forms decode to the same value but hash differently, and rejecting them rejects transactions the chain accepts
- **Applies to**: Alonzo onwards, every protocol version
- **Behaviour**: `decodeRecordNamed "Redeemer"` (expected length `listLen purpose + 2` = 4 for
  `AsIx`) and `decodeRecordNamed "ExUnits"` (length 2) both reach `decodeListLenOrIndef` through
  `decodeListLikeT`, so `9f … ff` is accepted wherever `84 …` / `82 …` is. Only the element
  count is enforced, never the header form. The same is true of the redeemer *map* itself, which
  accepts `bf … ff` as well as `a1 …` (SCR-05).
  Combined with the memoised-bytes rule, this means an indefinite-length redeemer entry or
  `ExUnits` pair decodes to the identical value while producing a **different** script integrity
  hash.
- **Naive-implementation trap**: a decoder that requires definite-length arrays, which then
  rejects transactions the node accepts. Every other vector in this catalogue is written in
  definite-length form, so the case is easy to miss entirely.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:590-597`
  ```haskell
      decodeElement = do
        let redeemerLen (redeemerPtr, _, _) = listLenInt (Just redeemerPtr) + 2
        decodeRecordNamed "Redeemer" redeemerLen do
          !redeemerPtr <- decCBORGroup
          !redeemerData <- decCBOR
          !redeemerExUnits <- decCBOR
  ```
  `ExUnits`: `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:208-216`;
  `decodeRecordNamed` → `decodeListLikeT` → `decodeListLenOrIndef`:
  `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:644-657`, `:681-693`.
- **Consequence if wrong**: valid transactions rejected; or, for an implementation that
  normalises to definite length before hashing, a wrong script integrity hash.
- **Test vector**: pre-PV9 list-form redeemer entry
  `9f 00 00 d87980 82 1903e8 1907d0 ff` decodes to the same value as
  `84 00 00 d87980 82 1903e8 1907d0`, and `9f 1903e8 1907d0 ff` decodes to the same `ExUnits` as
  `82 1903e8 1907d0` — at every protocol version, PV12 included. The two forms of the same
  transaction hash differently (SCR-05).
- **Existing golden data**: NONE.

### SCR-59: the Voting redeemer index follows `Ord Voter` — committee, then DRep, then stake pool
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — `Ord Voter` decides which redeemer a voting script receives
- **Applies to**: Conway onwards, `VotingPurpose`
- **Behaviour**: voting purposes are `zipAsIxItem (Map.keys (unVotingProcedures …))` over a
  `Map Voter …`, so the index order is the derived `Ord Voter`. `Voter` declares
  `CommitteeVoter (Credential HotCommitteeRole)`, then `DRepVoter (Credential DRepRole)`, then
  `StakePoolVoter (KeyHash StakePool)`, so **all** committee voters precede **all** DRep voters,
  which precede **all** stake-pool voters, regardless of hash bytes. Within the first two
  constructors the derived `Ord Credential` puts `ScriptHashObj` before `KeyHashObj` (SCR-32).
  A stake-pool voter can never be script-credentialled — `getVoterScriptHash` returns `Nothing`
  for it — so it consumes an index without ever needing a redeemer.
- **Naive-implementation trap**: sorting voters by credential hash across constructors, or
  numbering only the voters that need a script. SCR-32 lists `Voting` as "`Map.keys` of a
  `Map Voter …`" without saying what `Ord Voter` is; this entry says it.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:82-93`
  ```haskell
    votingScriptsNeeded =
      AlonzoScriptsNeeded $ catMaybes $
        zipAsIxItem (Map.keys (unVotingProcedures (txBody ^. votingProceduresTxBodyL))) $
          \asIxItem@(AsIxItem _ voter) -> (VotingPurpose asIxItem,) <$> getVoterScriptHash voter
      where
        getVoterScriptHash = \case
          CommitteeVoter cred -> credScriptHash cred
          DRepVoter cred -> credScriptHash cred
          StakePoolVoter _ -> Nothing
  ```
  `Voter` constructor order: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:351-355`
  (`deriving (Generic, Eq, Ord, Show)`).
  `Credential` `Ord`: `libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:98-101`.
- **Consequence if wrong**: `ExtraRedeemers`/`MissingRedeemers` on valid Conway governance
  transactions, or — worse — the wrong redeemer handed to a voting script that still succeeds.
- **Test vector**: `votingProcedures` keyed by
  `{DRepVoter (KeyHashObj kD), CommitteeVoter (ScriptHashObj hC), StakePoolVoter kP}` →
  index order `[CommitteeVoter hC, DRepVoter kD, StakePoolVoter kP]`, so `Voting 0` is the
  committee voter, `Voting 1` the DRep voter, and `Voting 2` (the stake pool) needs no redeemer
  — a `Voting 2` redeemer is `ExtraRedeemers`.
  This vector is derived from the `Ord` derivations above; it has not yet been checked against a
  byte-level golden and should be pinned against one.
- **Existing golden data**: NONE.

### SCR-60: the Conway cost-model decoder still **fails** when Plutus rejects a known language's model
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — a Plutus construction failure aborts the whole `CostModels` decode, deciding whether a parameter update applies
- **Applies to**: `mkCostModelsLenient`, decoder version ≥ 9
- **Behaviour**: SCR-10's "from PV9 any `[int]` is accepted" holds only to the extent that
  Plutus accepts it. `mkCostModelsLenient` folds over the `Map Word8 [Int64]`; for every byte
  that `mkLanguageEnum` recognises it calls `mkCostModel lang cmIds`, and on `Left err` it
  `fail`s with `"CostModel construction failure: " ++ show err`, aborting the **whole**
  `CostModels` decode — not just that one language. Only bytes that are *not* a known language
  bypass Plutus entirely and land in `costModelsUnknown` (SCR-12).
  Which `CostModelApplyError` constructors remain reachable is a property of the linked Plutus
  release: at 1.67.0.0 the too-few and too-many cases are downgraded to warnings (SCR-10), so
  what survives are the other construction failures.
  **UNVERIFIED**: the exact set of `CostModelApplyError` constructors still reachable at
  `plutus` 1.67.0.0 was not enumerated by the 2026-09-03 review, and should be before any
  negative vector is written.
- **Naive-implementation trap**: reading SCR-10 as "the Conway cost-model decoder never fails",
  and therefore never modelling a decode failure for a known language; or failing only the
  offending language rather than the entire `CostModels` value.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:425-440`
  ```haskell
  mkCostModelsLenient = Map.foldrWithKey addRawCostModel (pure (CostModels mempty mempty))
    where
      addRawCostModel langW8 cmIds costModelsM = do
        CostModels validCostModels unknownCostModels <- costModelsM
        case mkLanguageEnum (fromIntegral langW8) of
          Just lang ->
            case mkCostModel lang cmIds of
              Right cm -> pure $ CostModels (Map.insert lang cm validCostModels) unknownCostModels
              Left err -> fail $ "CostModel construction failure: " ++ show err
          Nothing -> pure $ CostModels validCostModels (Map.insert langW8 cmIds unknownCostModels)
  ```
- **Consequence if wrong**: a protocol-parameter update decoded where the reference node fails,
  or the reverse → divergent protocol parameters at the epoch boundary.
- **Test vector**: **pin the Plutus version** (see the note at the top of this file).
  - `{0: [1,2,3]}` at decoder version 9 → decodes under `plutus` 1.67.0.0
    (`CMTooFewParamsWarn`, padded with `maxBound`); **fails** under `plutus` 1.19.0.0 with
    `"CostModel construction failure: CMTooFewParamsError …"`.
  - `{9: [1,2]}` — `9` is not a known language — decodes under both, into
    `costModelsUnknown = {9: [1,2]}`, with no Plutus call at all.
  - `{0: [1,2,3], 9: [1,2]}` under `plutus` 1.19.0.0 → the **whole** value fails to decode; the
    unknown entry does not survive.
- **Existing golden data**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/CostModelsSpec.hs`.

### SCR-61: the block-level Plutus script cache is a **deserialisation** cache, never a source of provided scripts
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — resolving only from `scriptsProvided` decides the transaction's language set, hence its script-integrity hash
- **Applies to**: Alonzo onwards, `resolveNeededPlutusScriptsWithPurpose`
- **Behaviour**: the resolver takes both this transaction's `scriptsProvided` and a block-level
  `plutusScriptsCache` carried across transactions. `lookupPlutusScriptRunnable sh` looks in
  **`plutusScriptsProvided`** — derived from `scriptsProvided` alone — and only *after* a hit
  there does it consult the cache, to reuse an already-deserialised `PlutusRunnable` for the
  same hash. A hash present only in the cache resolves to `Nothing`. So the cache can never add
  a script, a purpose, or a language; it only avoids re-deserialising one. Since the key is the
  script hash and the hash covers the language prefix tag (SCR-50), a cache hit can never change
  a script's language either. The returned `updatedPlutusScriptCache` is
  `plutusScriptsCache \`Map.union\` plutusScriptsProvided` — left-biased, so an existing cache
  entry wins.
  Consequently the "languages used" set of SCR-52 is computed **per transaction** from
  `scriptsProvided`, never from the cache.
- **Naive-implementation trap**: treating the cache as a block-scoped "provided scripts" set —
  a later transaction would then resolve a script it never supplied, gaining a language it
  should not have and therefore a wrong script integrity hash; or making the union
  right-biased and re-deserialising, which is merely slower.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:442-465`
  ```haskell
      updatedPlutusScriptCache = plutusScriptsCache `Map.union` plutusScriptsProvided
      lookupPlutusScriptRunnable sh =
        -- We must look into `plutusScriptsProvided`, before we can look for the same script in the
        -- `plutusScriptsCache`, since that cache can contain scripts from prior transactions in a block
        Map.lookup sh plutusScriptsProvided <&> \case
          SupportedPlutusRunnable plutusRunnable ->
            case Map.lookup sh plutusScriptsCache of
              Just cachedPlutusRunnable -> cachedPlutusRunnable
              Nothing -> SupportedPlutusRunnable $ plutusRunnable {plutusRunnableScriptHash = sh}
  ```
- **Consequence if wrong**: a wrong "languages used" set → wrong script integrity hash → chain
  divergence; or scripts resolved that the transaction never witnessed.
- **Test vector**: a Conway block of two transactions. Tx A witnesses a PlutusV2 script `s` and
  spends an input locked by `hash(s)`. Tx B spends a *different* input locked by the same
  `hash(s)` but supplies no script and holds no reference input carrying it. Tx B must fail with
  `MissingScriptWitnessesUTXOW`, and tx B's language set must be **empty** — its script
  integrity hash is over empty langviews `a0` — even though `s` sits in the block-level cache.
- **Existing golden data**: NONE.

### SCR-62: Conway renumbers **every** UTXOW predicate failure, and flattens the Alonzo/Babbage nesting
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis; deviation re-graded to CLIENT-CONTRACT 2026-09-07 by the consistency sweep
- **Deviation**: CLIENT-CONTRACT — this is purely the `EncCBOR`/`DecCBOR` instance of `ConwayUtxowPredFailure` and its Alonzo/Babbage counterparts (`Conway/Rules/Utxow.hs:236-283`); the rules that produce those failures are untouched, so every transaction is accepted or rejected exactly as before and nothing on chain is encoded with these tags. They reach a client only as `ApplyTxError` over local-tx-submission, so a shared codec breaks wallets without moving Bean off the chain.
- **Applies to**: node-to-client / `ledger-state` consumers, Conway onwards
- **Behaviour**: the three eras use three different tag sets, and two different *shapes*.
  Alonzo nests the Shelley failure under tag 0; Babbage nests the whole Alonzo failure under
  tag 1; Conway is **flat** — it has its own constructor for each failure and no wrapper.

  | Failure | Shelley | Alonzo | Babbage | Conway |
  |---|---|---|---|---|
  | wrapper constructor | — | 0 → Shelley | 1 → Alonzo | — (flat) |
  | `InvalidWitnessesUTXOW` | 0 | via 0 | via 1→0 | **1** |
  | `MissingVKeyWitnessesUTXOW` | 1 | via 0 | via 1→0 | **2** |
  | `MissingScriptWitnessesUTXOW` | 2 | via 0 | via 1→0 | **3** |
  | `ScriptWitnessNotValidatingUTXOW` | 3 | via 0 | via 1→0 | **4** |
  | `UtxoFailure` | 4 | via 0 | **2** (own) | **0** |
  | `MIRInsufficientGenesisSigsUTXOW` | 5 | via 0 | via 1→0 | — (no Conway constructor) |
  | `MissingTxBodyMetadataHash` | 6 | via 0 | via 1→0 | **5** |
  | `MissingTxMetadata` | 7 | via 0 | via 1→0 | **6** |
  | `ConflictingMetadataHash` | 8 (nested) | via 0 | via 1→0 | **7** (**group-spliced**) |
  | `InvalidMetadata` | 9 (1-element array) | via 0 | via 1→0 | **8** (1-element array) |
  | `ExtraneousScriptWitnessesUTXOW` | 10 | via 0 | via 1→0 | **9** |
  | `MissingRedeemers` | — | 1 | via 1 | **10** |
  | `MissingRequiredDatums` | — | 2 | via 1 | **11** |
  | `NotAllowedSupplementalDatums` | — | 3 | via 1 | **12** |
  | `PPViewHashesDontMatch` | — | 4 (nested `Mismatch`) | via 1 | **13** (**group-spliced**) |
  | `UnspendableUTxONoDatumHash` | — | 6 | via 1 | **14** |
  | `ExtraRedeemers` | — | 7 | via 1 | **15** |
  | `MalformedScriptWitnesses` | — | — | 3 | **16** |
  | `MalformedReferenceScripts` | — | — | 4 | **17** |
  | `ScriptIntegrityHashMismatch` | — | 8 (unreachable) | 5 (unreachable) | **18** |

  Alonzo tag **5** is unused in both the encoder and the decoder. "Unreachable" means the era
  ends before PV11, the version at which that constructor is produced (SCR-07).
  Two Conway tags change *shape*, not just number: 7 and 13 splice their `Mismatch` as a CBOR
  group (3-element top-level array), where the Shelley and Alonzo equivalents nest it as a
  2-element array.
- **Naive-implementation trap**: writing one failure codec and reusing it across eras. SCR-07
  covers only the hash-mismatch pair; every other UTXOW failure moves too, and the Conway
  encoding is not merely renumbered but *unwrapped*.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxow.hs:236-283`
  (encoder `:236-256`, decoder `:263-283`);
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:180-189` and `:206-216`;
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:166-172`;
  Shelley `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:187-219`.
- **Consequence if wrong**: node-to-client protocol divergence — a client decodes the wrong
  failure or none at all. Not chain divergence.
- **Test vector**: the same `ExtraRedeemers` failure is tag **7** in `AlonzoUtxowPredFailure`,
  tag 7 nested under tag **1** in `BabbageUtxowPredFailure` (`[1, [7, …]]`), and tag **15** at
  the top level in `ConwayUtxowPredFailure`. The same `MissingScriptWitnessesUTXOW` is a Shelley
  failure reached through *two* wrappers in Babbage — `[1, [0, [2, …]]]`, because its Shelley
  tag is 2 — and a top-level tag **3** in Conway.
- **Existing golden data**: NONE.

---

## Reusable ground-truth artefacts

Every path below was confirmed to exist. Sizes are exact bytes as of the reviewed commit.

| Artefact | Path | Contents |
|---|---|---|
| TxInfo translation goldens | `cardano-ledger/eras/alonzo/impl/golden/translations.cbor` (2 858 748 B) | 100 × `[ProtVer, Language, UTxO, Tx, PlutusPurpose AsIx, VersionedTxInfo]`; V1 only. See the appendix for the byte format |
| " | `cardano-ledger/eras/babbage/impl/golden/translations.cbor` (3 819 818 B) | same shape; V1 ×47 + V2 ×53 |
| " | `cardano-ledger/eras/conway/impl/golden/translations.cbor` (5 853 264 B) | same shape; V1 ×40 + V2 ×34 + V3 ×26 |
| " — **UNUSABLE** | `cardano-ledger/eras/dijkstra/impl/golden/translations.cbor` (5 729 755 B) | stale 5-field copy of the pre-2026 Conway corpus; no `TranslatableGen DijkstraEra`, no reader, no `gen-golden`. **Do not use** (SCR-18) |
| Format / decoder | `cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Translation/TranslationInstance.hs` | `Codec.Serialise` instances for every Plutus type |
| Regeneration | `cabal run cardano-ledger-{alonzo,babbage,conway}:gen-golden` | see `eras/*/impl/test/GenerateGoldenFileMain.hs`; `gen-golden` exists for those three eras only |
| Whole-tx goldens | `cardano-ledger/eras/{alonzo,babbage,conway,dijkstra}/impl/golden/tx.cbor` (2 276 / 2 982 / 6 947 / 15 134 B) | script integrity hash field exercised; contents not yet inspected |
| Alonzo genesis cost models | `cardano-ledger/eras/alonzo/test-suite/golden/mainnet-alonzo-genesis.json` (10 405 B) | `PlutusV1` (166) **+** `PlutusV2` (175), map form with legacy names |
| " | `cardano-node/configuration/cardano/mainnet-alonzo-genesis.json` (9 459 B) | **`PlutusV1` only** — its V1 map is byte-identical to the ledger copy's, so either works for the SCR-02/SCR-04 vectors |
| Positional cost-model arrays | `cardano-node/cardano-testnet/test/cardano-testnet-test/files/golden/queries/protocolParametersFileOut.json` (12 081 B) | V1 166, V2 175, V3 251 as lists — **testnet** values (V1 starts `205665`), not a mainnet oracle |
| LangDepView canonicity property | `cardano-ledger/eras/alonzo/impl/test/Test/Cardano/Ledger/Alonzo/Binary/CanonicalSpec.hs` | prints base16 of `encodeLangViews`; use as an oracle |
| Cost model decode/length props | `cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/CostModelsSpec.hs` | too-few / too-many / unknown-language behaviour |
| Validity-interval + cert deposit | `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/TxInfoSpec.hs` | exact expected `POSIXTimeRange`, PV9 vs PV10 deposits |
| Predicate-failure JSON | `cardano-ledger/eras/alonzo/test-suite/golden/{IsValid,TagMismatchDescription,FailureDescription,ValidityInterval}.json` | phase-2 failure shapes |

---

## Appendix: reading the `translations.cbor` golden corpora

Not a finding — reference material for anyone reaching for the TxInfo golden files. Established
by the adversarial review of 2026-09-03; every statement below was read out of the files
themselves or the generator that writes them.

#### Producer, consumer, and serialisation version

Producer: `generateGoldenFile`
(`eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Translation/Golden.hs:42-46`) =
`serialize (eraProtVerHigh @era) (translationInstances @era 100 100000)`, where
`translationInstances size seed = runGen seed 30 $ vectorOf size genTranslationInstance`
(`…/Translation/TranslatableGen.hs:63-69`).

Consumer / oracle: `assertTranslationResultsMatchGolden` (`Golden.hs:56-72`), driven by
`eras/{babbage,conway}/impl/test/Test/Cardano/Ledger/{Babbage,Conway}/GoldenTranslation.hs`.

**Serialisation version is `eraProtVerHigh`** — Alonzo **6**, Babbage **8**, Conway **11**
(`libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:115-127`).
Every field must be decoded with that era's decoder *at that version*:
`deserializeTranslationInstances = decodeFull (eraProtVerHigh @era)`
(`TranslationInstance.hs:230-239`). This matters — at version 11 the Conway file's transactions
use PV9+ wire forms (redeemer maps, `258` set tags) that a version-8 decoder would reject.

#### File and record layout

Top level: an **indefinite-length** CBOR array (`9f … ff`) of exactly **100** records.

Each record is a 6-element array `86` (`TranslationInstance.hs:203-210`, `:220-228`):

| # | Field | Encoding | Observed in the files |
|---|---|---|---|
| 0 | `ProtVer` | `82 <major> <minor>` | majors within the era (Alonzo 5–6, Babbage 7–8, Conway 9–11); minors arbitrary 0–30 |
| 1 | `SupportedLanguage` | the `Language` enum as a uint (`Plutus/Context.hs:374-375`, `Plutus/Language.hs:350-351`) | Alonzo `0` ×100; Babbage `0` ×47, `1` ×53; Conway `0` ×40, `1` ×34, `2` ×26 |
| 2 | `UTxO` | CBOR map `TxIn → TxOut` in the era's encoding | **both** definite (`b4`) and indefinite (`bf`) map headers occur |
| 3 | `Tx TopTx era` | the era's 4-element tx `[body, wits, isValid, auxData]` | bodies have 11–14 keys; Conway bodies carry `d90102` set tags |
| 4 | `PlutusPurpose AsIx` | `82 <tag> <ix>` (0 Spending … 3 Withdrawing; Conway adds 4 Voting, 5 Proposing) | e.g. `82 02 197549` |
| 5 | `VersionedTxInfo` | cborg **generic** `Serialise`, *not* the ledger encoding (`TranslationInstance.hs:70-194`) | see below |

Field 5 is the expected answer: the corpus stores it, the reader does not recompute it.

#### Field 5 is cborg generic encoding

`Codec.Serialise`'s generic derivation, which is a different encoding scheme from the ledger's.
The rules a consumer must implement — all observed in the first record of the Alonzo file:

- **every** constructor value is an array `[ctorIndex, field…]` — sum types, single-constructor
  records **and newtypes** alike. `TxId` is `82 00 5820<32 bytes>`; `TxOutRef` is
  `83 00 <TxId> <uint ix>`; `TxInInfo` is `83 00 <TxOutRef> <TxOut>`.
- outer `VersionedTxInfo` tag: `0` = `TxInfoPV1`, `1` = `TxInfoPV2`, `2` = `TxInfoPV3`,
  `3` = `TxInfoPV4`. A `PV1.TxInfo` therefore appears as `8b 00 <10 fields>`.
- lists are **indefinite** (`9f … ff`).
- `Maybe` is `80` (`Nothing`) or `81 <x>` (`Just`).
- `AssocMap` / `PV3.Map` is `[0, <indefinite list of [k, v]>]`, so a `Value` is
  `[0, [0, 9f [k, [0, 9f [tok, n] ff]] … ff]]`.
- `BuiltinByteString` is a CBOR byte string; `Integer` is a CBOR int or bignum; `POSIXTime` and
  friends are `[0, int]`.

#### Generator environment — fixed, and one value is surprising

`TranslatableGen.hs:120-124` fixes `epochInfo = fixedEpochInfo (EpochSize 100) (mkSlotLength 1)`
and `systemStart = posixSecondsToUTCTime 1684445839000`. **The argument is seconds**, not
milliseconds — the neighbouring comment "18/05/2023" suggests milliseconds were intended — so
for these files

```
POSIXTime(slot) = (1684445839000 + slot) * 1000
```

`ltiMemoizedSubTransactions = mempty`. The expected value is
`toPlutusTxInfoForPurpose slang lti (hoistPlutusPurpose toAsPurpose purpose)`
(`TranslatableGen.hs:113-118`); in Alonzo–Conway the purpose argument is ignored
(`Right $ \_ -> Right txInfo`), so field 4 does not affect field 5 in these three files.

#### The corpus is positive-only

`mkPlutusTxInfo` calls `error` on a translation failure (`TranslatableGen.hs:116-118`), so every
one of the 100 records is a **successful** translation. The corpus contains no negative cases:
no `ReferenceInputsNotSupported`, no Byron-address failures, no `RedeemerPointerPointsToNothing`.
Everything in SCR-19, SCR-20, SCR-21, SCR-29 and SCR-30 that describes a *failure* must be
tested separately — these files cannot cover it.

Regeneration: `cabal run cardano-ledger-{alonzo,babbage,conway}:gen-golden` from the repo root
(`eras/*/impl/test/GenerateGoldenFileMain.hs`).

#### `eras/dijkstra/impl/golden/translations.cbor` — do not use

5 729 755 bytes of stale data. Records are **5**-element arrays (`85`) — the
`VersionedTxInfo` field is missing — `ProtVer` majors run 0–11 (outside Dijkstra's range) and
languages are V1/V2/V3 only. It was generated on 2025-07-11 (`b4980a4d6d`) in the pre-2026
Conway format and was never regenerated when the sixth field was introduced (`13627aba75`,
2026-03-08). There is no `TranslatableGen DijkstraEra` (instances exist for Alonzo, Babbage and
Conway only), no Dijkstra `gen-golden` executable, and no Dijkstra golden-translation test.
`deserializeTranslationInstances` cannot read the file at all. See SCR-18.

#### Cost-model inputs

`mainnet-alonzo-genesis.json` (either copy — see the artefact table) is the ground truth for the
SCR-02 and SCR-04 hashes. Both were recomputed exactly: the V1 `params` byte string is 472 bytes,
`5901d5 9f 1a00030259 00 01 01 1a00060bc7 …` ending `… 1a00330da7 01 01 ff`;
`encodeLangViews {PlutusV1}` is 475 bytes; and the three hashes `06cdc7fb…ad736`,
`e7a07cfc…adb1` and `6c5f384a…7347` all match the values quoted in those findings.
