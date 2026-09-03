# Review of catalogue 05 — Plutus / ledger integration (SCR-01 .. SCR-52)

Reviewed against `cardano-ledger` at `a8202cd7f36e7be1029a581c21c75ed85ecabc55` (2026-09-02) and
`plutus` tag `1.67.0.0` (the ledger pins `plutus-ledger-api >= 1.67`,
`libs/cardano-ledger-core/cardano-ledger-core.cabal:143`). The local `plutus` working tree is
1.19.0.0; every Plutus-side claim below was checked against the 1.67.0.0 tag via `git show`,
except where stated. All byte vectors and hashes were recomputed independently in Python.

Paths are relative to `cardano-ledger/` unless prefixed with `plutus/` or `cardano-node/`.

## Verdict summary

| Bucket | Count | IDs |
|---|---|---|
| Total reviewed | 52 | SCR-01 .. SCR-52 |
| CONFIRMED | 43 | 01, 02, 03, 04, 05, 06, 08, 10, 11, 12, 14, 15, 17, 19, 20, 21, 22, 23, 24, 25, 26, 27, 29, 30, 31, 32, 33, 35, 36, 37, 38, 39, 40, 41, 43, 44, 45, 46, 47, 48, 49, 51, 52 |
| CORRECTED | 9 | 07, 09, 13, 16, 18, 28, 34, 42, 50 |
| REFUTED (whole finding) | 0 | — (sub-claims of 09, 13, 16, 28 are refuted; see below) |
| UNVERIFIABLE (whole finding) | 0 | partial: 22 (mainnet history), 24 (AssocMap order checked at plutus 1.19 only), 26 (Shelley start epoch 208 is not in either repo) |
| DUPLICATE | 0 removed | overlap groups listed; keep all |

Every cited `file:line` was opened. Line numbers are accurate to within 1–4 lines in all 52
findings (the catalogue usually cites the signature line; the body starts 1–5 lines later).
No cited snippet was misquoted. The claims that turned out wrong are precise-sounding
sub-claims, which is exactly the class a test-vector author would copy verbatim.

The three highest-impact corrections:

1. **SCR-28** — PlutusV3 `txInfoWdrl` is in *ledger* order (script credentials first), not
   the Plutus `StakingCredential` order the catalogue asserts for "all eras and languages".
2. **SCR-09** — the cost-model positional order is the `ParamName` *declaration* order, which
   is alphabetical only for the initial 166 / 175 parameters; every parameter added since is
   appended. "Sort by the modern name" is the wrong rule and breaks on current mainnet lists.
3. **SCR-13** — `guardPlutus` gates only auxiliary-data scripts. Witness-set and `[tag, bytes]`
   scripts are gated by *era* via `mkPlutusScript`, and the catalogue's `[2, h'…']` is a
   PlutusV2 script, not V3.

## Corrections

### SCR-07 — mismatch-failure encoding
- **Catalogue claim**: "at PV10 expect CBOR `[4, mismatch]`; at PV11 `[8, mismatch, bytes]` in
  Alonzo numbering, `[18, …]` in `ConwayUtxowPredFailure`".
- **Actual**: PV10 only exists in the Conway era, and Conway does not use Alonzo numbering.
  - Conway `PPViewHashesDontMatch` is tag **13** and splices the `Mismatch` as a *group*:
    `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxow.hs:251`
    `Sum PPViewHashesDontMatch 13 !> ToGroup mm` → `[13, supplied, expected]` (3 elements).
    `EncCBORGroup (Mismatch r a)`: `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:875-877`.
  - Conway `ScriptIntegrityHashMismatch` is tag **18** with the `Mismatch` *nested*:
    `Conway/Rules/Utxow.hs:256` `Sum ScriptIntegrityHashMismatch 18 !> To x !> To y` →
    `[18, [supplied, expected], preimage]`; `EncCBOR (Mismatch r a)` is a 2-list
    (`BaseTypes.hs:861-866`). Field types: `Conway/Rules/Utxow.hs:112-116`.
  - `supplied`/`expected` are `StrictMaybe ScriptIntegrityHash` and `preimage` is
    `StrictMaybe ByteString`; `StrictMaybe` encodes as `80` (SNothing) or `81 <x>` (SJust):
    `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:331-334`.
  - Alonzo `[4, [supplied, expected]]` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:185`)
    only appears in the Alonzo era (PV5–6). Babbage wraps it:
    `[1, [4, [supplied, expected]]]` (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:168`).
  - Alonzo tag 8 (`Alonzo/Rules/Utxow.hs:188`) and Babbage tag 5
    (`Babbage/Rules/Utxow.hs:172`) are unreachable on chain: those eras end at PV6 / PV8
    (`libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:115-127`).
- **Replacement text**: "Below PV11 the failure is `PPViewHashesDontMatch (Mismatch supplied expected)`;
  from PV11 it is `ScriptIntegrityHashMismatch (Mismatch …) (StrictMaybe preimageBytes)`.
  Wire form depends on the era's failure type: Alonzo `[4, [s, e]]`; Babbage `[1, [4, [s, e]]]`;
  Conway PV9–10 `[13, s, e]` (group-spliced); Conway PV11 `[18, [s, e], p]`. `s`, `e`, `p` are
  `StrictMaybe`: `80` or `81 <value>`. Test vector: Conway PV10, supplied hash `H1`, expected
  `H2` → `83 0d 81 5820<H1> 81 5820<H2>`; Conway PV11 → `83 12 82 81 5820<H1> 81 5820<H2> 81 <preimage bytes>`."

### SCR-09 — cost-model parameter order
- **Catalogue claim**: "The positional order is `P.showParamName <$> [minBound .. maxBound]` — the
  Plutus enum, which is alphabetical in the *current* parameter names" and the trap text "the
  *rule* is 'sort by the modern Plutus name, look up by the legacy name'".
- **Actual**: the order is the **declaration order** of the `ParamName` enum. It is alphabetical
  only for the initial segment (166 for V1, 175 for V2); every parameter added afterwards is
  appended in introduction order. At `plutus/` tag 1.67.0.0:
  - `plutus-ledger-api/src/PlutusLedgerApi/V1/ParamName.hs`: 332 constructors; #1–#166 are
    byte-identical to the 1.19 list (diffed) and end with `VerifyEd25519Signature'memory'arguments`;
    #167 is `SerialiseData'cpu'arguments'intercept`, then `VerifyEcdsaSecp256k1Signature…`,
    `VerifySchnorr…`, `CekConstrCost…`, `CekCaseCost…`, `Bls12_381_G1_add…` — none in alphabetical position.
  - `V2/ParamName.hs`: 332 constructors; #176 is `IntegerToByteString'cpu'arguments'c0`
    (alphabetically it would precede `LengthOfByteString`).
  - The ledger only relies on the prefix: `costModelInitParamNames lang = take (costModelInitParamCount lang) …`
    (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:227-228`).
  - For the 166-entry mainnet Alonzo genesis V1 map the catalogue's equality does hold; I recomputed:
    enum order == sorted legacy names == sorted modern names, first 12 values
    `[197209, 0, 1, 1, 396231, 621, 0, 1, 150000, 1000, 0, 1]`.
- **Replacement text**: "The positional order is the declaration order of the Plutus
  `ParamName` enum for that language (`plutusVXParamNames`, `CostModels.hs:262-266`). This is
  alphabetical (ASCII, on the `showParamName` form) only for the first 166 (V1) / 175 (V2) /
  251 (V3) entries; later additions are appended. An implementation must carry the ordered
  name list per language and Plutus release, never sort. Genesis parsing takes the first
  `costModelInitParamCount lang` names (`CostModels.hs:227-241`) and maps six V1 names to
  their legacy spellings (`CostModels.hs:247-260`)."
- Also: the catalogue's "positional arrays" reference
  `cardano-node/cardano-testnet/test/cardano-testnet-test/files/golden/queries/protocolParametersFileOut.json`
  is a *testnet* parameter dump (V1 first value 205665, not the mainnet-genesis 197209). Say so.

### SCR-13 — language-availability gate
- **Catalogue claim**: "`guardPlutus` refuses to *decode* a script of a language before its
  protocol version: V1 ≥ 5, V2 ≥ 7, V3 ≥ 9, V4 ≥ 12"; vector "a witness script `[2, h'...']`
  (PlutusV3) decoded at protocol version 8 → `\"PlutusV3 is not supported until Version 9 major protocol version\"`".
- **Actual**:
  - `guardPlutus` (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:643-651`) is
    invoked **only** by the auxiliary-data decoder, for aux-data map keys 2/3/4/5:
    `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:284` and `:296-299`.
  - Witness-set Plutus scripts (keys 3/6/7, `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:673-677`)
    are decoded by `decodePlutusScript slang` → `mkPlutusScript`
    (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:695-702`), which fails by **era**,
    not by decoder version: Alonzo accepts only V1 (`Alonzo/Scripts.hs:610-613`), Babbage V1–V2
    (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Scripts.hs:65-69`), Conway V1–V3
    (`eras/conway/impl/src/Cardano/Ledger/Conway/Scripts.hs:100-105`), via `eraUnsupportedLanguage`.
    The whole witness set fails to decode.
  - The standalone `AlonzoScript` encoding is `[tag, bytes]` with tags 0 native, 1 V1, 2 V2,
    3 V3, 4 V4 (`Alonzo/Scripts.hs:723-726`, decoder `:738-742`, `:751-756`), also gated by
    `mkPlutusScript`. So `[2, h'…']` is a **PlutusV2** script.
  - Witness-set scripts are *not* `[tag, bytes]`; keys 3/6/7 hold raw byte strings
    (`TxWits.hs:531-533`, `:743-751`).
  - The message text is right for the aux-data path: `Show Version` is derived
    (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Version.hs:55-56`) so it prints
    `Version 9`.
- **Replacement text**: "Two different gates. (1) Auxiliary data: `guardPlutus` rejects aux-data
  key 2/3/4/5 (V1/V2/V3/V4) below decoder version 5/7/9/12 with `\"<lang> is not supported until Version <v> major protocol version\"`
  (`TxAuxData.hs:284,296-299`). (2) Witness set and `[tag, bytes]` scripts: rejected by era via
  `mkPlutusScript` (Alonzo: V1 only; Babbage: V1–V2; Conway: V1–V3), independent of the
  protocol version inside the era. Vector: Babbage witness set with key 7 → decode failure of
  the witness set; Babbage aux data with key 4 at decoder version 8 → the `guardPlutus` message;
  `[3, h'…']` (a V3 `AlonzoScript`) in a Babbage reference-script field → decode failure;
  `[2, h'…']` is V2 and decodes in Babbage."

### SCR-16 — ExUnits decoder at PV12
- **Catalogue claim**: "From PV12 the decoder also enforces a definite 2-element record";
  applies-to line "the record-length check tightens at PV12".
- **Actual**: both branches are `decodeRecordNamed` with expected size 2.
  Pre-12: `decode $ RecD ExUnits <! D decNat <! D decNat` → `decodeCount (RecD cn) n = decodeRecordNamed "RecD" (const n) …`
  (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:482`, n = 2).
  ≥12: `decodeRecordNamed "ExUnits" (const 2)` (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:208-216`).
  `decodeRecordNamed` → `decodeListLikeT` → `decodeListLenOrIndef`
  (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:644-657`, `:681-693`):
  indefinite-length arrays are accepted in both branches. Only the error label differs.
- **Replacement text**: delete the PV12 sentence; replace with "Both fields decode as `Word64`
  and are rejected with `DecoderErrorCustom \"ExUnits field\" \"values must not exceed maxBound :: Int64\"`
  when `> 2^63-1` (`ExUnits.hs:217-225`), at every protocol version; the 2-element record check
  and acceptance of `9f … ff` are the same at every version."

### SCR-18 — golden corpus description (finding body confirmed)
- **Catalogue claim**: golden = "`(ProtVer, SupportedLanguage, UTxO, Tx, PlutusPurpose AsIx) -> TxInfo`",
  "5.7 MB Dijkstra", table row "Dijkstra V1–V4".
- **Actual**: a record is a 6-element array `[ProtVer, Language, UTxO, Tx, PlutusPurpose AsIx, VersionedTxInfo]`
  (`eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Translation/TranslationInstance.hs:203-210`,
  `:220-228`). The Dijkstra file has **5-element** records, ProtVer majors 0–11 (outside
  Dijkstra's range), languages V1–V3 only (counts 43/25/32), and was added on 2025-07-11
  (`b4980a4d6d`) in the pre-2026 Conway format; it was not regenerated when the 6th field was
  introduced (`13627aba75`, 2026-03-08). There is no `TranslatableGen DijkstraEra`
  (instances exist only for Alonzo/Babbage/Conway), no Dijkstra `gen-golden` executable, and no
  Dijkstra golden-translation test. `deserializeTranslationInstances` cannot read it.
- **Replacement text**: "`TranslationInstance` = `[ProtVer, Language, UTxO, Tx, PlutusPurpose AsIx, VersionedTxInfo]`
  … Alonzo 2.86 MB (V1), Babbage 3.82 MB (V1+V2), Conway 5.85 MB (V1+V2+V3). The Dijkstra file
  is a stale 5-field copy of the old Conway corpus: do not use."

### SCR-28 — `txInfoWdrl` ordering
- **Catalogue claim**: "`txInfoWdrl = Map.toList (transWithdrawals withdrawals)` … in *Plutus*
  `StakingCredential` order (`PubKeyCredential` before `ScriptCredential`) — the opposite of the
  ledger's own `Credential` ordering used for redeemer indices. Applies to: all eras and languages."
- **Actual**: true for PlutusV1 and PlutusV2 only.
  - V1: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:332-340` (intermediate
    `Map PV1.StakingCredential`); Babbage/Conway V1 reuse it (`Babbage/TxInfo.hs:366`, `Conway/TxInfo.hs:443`).
  - V2: `PV2.unsafeFromList $ Alonzo.transTxBodyWithdrawals txBody`
    (`eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:411`, `eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:489`).
  - **V3**: `transTxBodyWithdrawals = transMap transAccountAddress transCoinToLovelace (unWithdrawals …)`
    (`Conway/TxInfo.hs:577-579`, used at `:538`), and `transMap = PV3.unsafeFromList . map … . Map.toList`
    (`Conway/TxInfo.hs:726-728`). The order is therefore the ledger's `Map AccountAddress Coin`
    order: `AccountAddress` derives `Ord` on `(aaNetworkId, aaId)`
    (`libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:183-190`) and `Credential` derives
    `Ord` with `ScriptHashObj` first (`libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:98-101`).
    So for V3 **script credentials come first**, the same order as the redeemer index (SCR-32).
  - Plutus side (checked at 1.67.0.0): `Credential` derives `Ord` with `PubKeyCredential` first
    (`plutus/plutus-ledger-api/src/PlutusLedgerApi/V1/Credential.hs:30-37`); `PV3.Map` is an
    association list, so V3 keeps the ledger order.
- **Replacement text**: "PlutusV1/V2: `txInfoWdrl` is listed in Plutus `StakingCredential`
  order (key credentials before script credentials, then by hash). PlutusV3: `txInfoWdrl` is
  listed in ledger `AccountAddress` order (network, then script credentials before key
  credentials, then by hash), identical to the withdrawal redeemer-index order. Vector: script
  credential `S`, key credential `K`, same network → V1/V2 `[K, S]`; V3 `[S, K]`; redeemer
  index `Withdrawing 0 = S` in every language."

### SCR-34 — test vector uses a certificate that needs no witness
- **Catalogue claim**: vector "`certs = [regA, regB, regA]` where `regA` is script-locked →
  needed purposes `[(Certifying 0, hA), (Certifying 1, hB), (Certifying 0, hA)]`".
- **Actual**: in Alonzo/Babbage certificates are `ShelleyTxCert`; `getScriptWitnessShelleyTxCert`
  returns `Nothing` for `ShelleyRegCert` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:580-586`),
  so registration certificates never produce a `Certifying` purpose
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:351-352` uses `getScriptWitnessTxCert`).
  Only `ShelleyUnRegCert cred` and `ShelleyDelegCert cred _` yield `credScriptHash cred`.
- **Replacement vector**: "`certs = [delegA, delegB, delegA]` (all `ShelleyDelegCert`, `delegA`
  delegating script credential `hA`, `delegB` script credential `hB`) → needed purposes
  `[(Certifying 0, hA), (Certifying 1, hB), (Certifying 0, hA)]`; redeemer keys must be exactly
  `{Certifying 0, Certifying 1}`; a `Certifying 2` redeemer is `ExtraRedeemers`."

### SCR-42 — PPUP in the phase-2-invalid path
- **Catalogue claim**: "the PPUP/GOV portion is still executed as a separate rule and its result
  is discarded in Alonzo (`pure pup`) / not reached in Babbage".
- **Actual**: PPUP is not executed at all for a `Phase2Invalid` transaction in any era.
  Alonzo `alonzoEvalScriptsTxInvalid` ends with `pure pup`, returning the *input* governance
  state (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:230-245`); Babbage
  `utxosTransition` does `babbageEvalScriptsTxInvalid @era stAnnTx; pure pup`
  (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:104-127`); Conway delegates to
  Babbage (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxos.hs:228-231`).
- **Replacement text**: "In every era the PPUP/GOV rule is not run for a `Phase2Invalid`
  transaction; the governance state passes through unchanged."

### SCR-50 — native script hash vector
- **Catalogue claim**: "script `82 00 <28-byte keyhash>` (RequireSignature). `hashScript = blake2b224(0x00 || 8200<kh>)`".
- **Actual**: the key hash is a CBOR byte string, so the memoised script bytes are
  `82 00 58 1c <28 bytes>` (32 bytes). `hashScript = ScriptHash . castHash . hashWith (\x -> scriptPrefixTag x <> originalBytes x)`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:609-614`); `ADDRHASH = Blake2b_224`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Internal.hs:132`).
- **Replacement vector**: "`kh = 00…00` (28 zero bytes). Script bytes
  `8200581c00000000000000000000000000000000000000000000000000000000`.
  `hashScript = blake2b-224(00 ‖ script bytes) = 9dcfe5a661b6bc3af0999d06416d95842ba7c693dc0e246f5e0a5e33`,
  identical in Shelley (`MultiSig`) and Allegra+ (`Timelock`)."

### Precision notes on CONFIRMED findings (no verdict change)
- **SCR-01**: the pre-encoded `tag`/`params` are serialised at `version = pvMajor (pp ^. ppProtocolVersionL)`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:574`), whereas the enclosing
  `encodeLangViews` is serialised at `eraProtVerLow @era` (`Alonzo/Tx.hs:394`). No byte effect
  (enum, int-list, bytes and null encodings are version-independent), but state it.
- **SCR-02**: the source comment (`PParams.hs:542-544`) says "indefinite CBOR map"; the code is
  an indefinite *list* (`encodeFoldableAsIndefLenList`, `:548`). The catalogue is right; the
  comment is wrong — do not copy the comment.
- **SCR-04**: "pre-PV9 empty redeemers `80`" — the empty `Redeemers` bytes come from
  `mkMemoizedEra` at `eraProtVerLow @era` (`Alonzo/TxWits.hs:206-214`,
  `libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:296-300`), so it is
  "Alonzo/Babbage era → `80`, Conway era → `a0`", fixed per era, not per protocol version.
- **SCR-05**: at PV9+ the wire form must be *non-empty* (see Gaps 1); the "as-received bytes"
  rule only applies to non-empty redeemers/datums.
- **SCR-19 / SCR-21 / SCR-30**: the vectors quote the inner `CollectError`. On the wire the UTXOS
  failure is `CollectErrors` tag 1 carrying a *list*: `[1, [[3, <ContextError>]]]`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:354-355`); `CollectError` tags
  0 `NoRedeemer`, 1 `NoWitness`, 2 `NoCostModel`, 3 `BadTranslation`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Context.hs:427-431`). In Conway the
  Babbage-level errors are wrapped again under tag 8 (`Conway/TxInfo.hs:248-250`).
- **SCR-10**: confirmed against plutus 1.67.0.0 `tagWithParamNames`
  (`plutus/plutus-ledger-api/src/PlutusLedgerApi/Common/ParamName.hs:96-112`): too few →
  `CMTooFewParamsWarn` and `ledgerParams ++ repeat maxBound`; too many → `CMTooManyParamsWarn`
  and truncation by `zip`. The ADR (`docs/adr/2022-12-05_006-cost-model-serialization.md`,
  "Decision" bullet: "it will return an error message") **is stale**, as the catalogue says.
  Note that plutus 1.19 (the local checkout) still threw `CMTooFewParamsError`; the padding
  behaviour is a plutus-version fact, so pin it in the vector.
- **SCR-46**: the "Alonzo silently skips" half is unreachable, as the catalogue admits; both
  `AlonzoContextError` constructors are pre-empted by phase-1 checks (`BadInputsUTxO`;
  `OutsideValidityIntervalUTxO` / `OutsideForecast`). See severity re-grade.

## Refutations

None of the 52 findings is wrong in its entirety. Four sub-claims are false:

1. **SCR-13** "`guardPlutus` refuses to decode a script of a language before its protocol
   version" — false for witness-set and `[tag, bytes]` scripts. Proof: the only call sites are
   `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:284,296-299`; the witness decoder
   path `TxWits.hs:673-677 → :737-741 → Scripts.hs:695-702 → mkPlutusScript` never consults the
   decoder version.
2. **SCR-16** "From PV12 the decoder also enforces a definite 2-element record" — false: the
   pre-PV12 path already enforces size 2 (`Coders.hs:482`) and neither path requires
   definite length (`Decoder.hs:690-693` uses `decodeListLenOrIndef`).
3. **SCR-28** "Applies to: all eras and languages" — false for PlutusV3
   (`eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:577-579`, `:726-728`).
4. **SCR-09** "the rule is 'sort by the modern Plutus name'" — false beyond the initial
   segment; plutus 1.67.0.0 V1 `ParamName` #167 is `SerialiseData'cpu'arguments'intercept`,
   after `VerifyEd25519Signature'memory'arguments` (#166).

## Severity re-grades

| ID | Current | Correct | Why |
|---|---|---|---|
| SCR-16 | VALIDITY | CONSENSUS-CRITICAL | Its own consequence is "a block exceeding `maxBlockExUnits` is accepted" via `validateExUnits` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Bbody.hs:167-176`); that is block-validity divergence, same class as SCR-14/15. |
| SCR-27 | VALIDITY | CONSENSUS-CRITICAL | `txInfoSignatories` order is script-visible (`Alonzo/Plutus/TxInfo.hs:344-345`); a wrong order changes script results exactly like SCR-28, which is CONSENSUS-CRITICAL. |
| SCR-30 | VALIDITY | CONSENSUS-CRITICAL | A Byron reference input makes V2/V3 context construction fail (`Babbage/TxInfo.hs:393`, `:161`), i.e. phase-2 failure with collateral forfeited vs. a passing script: UTxO divergence. |
| SCR-46 (Alonzo-skip half) | CONSENSUS-CRITICAL | COSMETIC | Unreachable: `TranslationLogicMissingInput` is pre-empted by `BadInputsUTxO`, `TimeTranslationPastHorizon` by `OutsideValidityIntervalUTxO`/`OutsideForecast` (`Alonzo/Rules/Utxo.hs:379-398`). Keep CONSENSUS-CRITICAL for the `ValidationTagMismatch` half. |
| SCR-33 vs SCR-34 | VALIDITY vs CONSENSUS-CRITICAL | align | Both produce `ExtraRedeemers`/`MissingRedeemers` (`Alonzo/Rules/Utxow.hs:258-273`); the catalogue grades the same consequence two ways. Either is defensible; pick one. |

## Duplicates

No finding should be removed. Overlap groups, with the entry to keep as canonical:

| Group | Overlap | Keep as canonical |
|---|---|---|
| SCR-04, SCR-06 | empty-datum omission and empty-redeemer bytes in the preimage | SCR-04 for bytes; SCR-06 for the presence predicate; merge the two vectors into one table |
| SCR-03, SCR-52 (vector) | `a2 01 <V2> 4100 <V1>` map order | SCR-03; SCR-52 should reference it |
| SCR-39, SCR-52 | `scriptsProvided` = reference scripts from spending ∪ reference inputs | SCR-39 (`Babbage/UTxO.hs:143-147`) |
| SCR-39, SCR-50 | script prefix tags 00/01/02/03/04 | SCR-50 (`Language.hs:525,545,565,586`) |
| SCR-19, SCR-20 | V1 restrictions in Babbage vs Conway | both; they are the two halves of one table |
| SCR-28, SCR-32 | withdrawal orders | both; after the SCR-28 correction they describe V1/V2 vs V3+redeemer order |

## Vector quality

Vectors that were not byte-precise or not discriminating, each with a concrete replacement.
All hashes below are Blake2b-256 unless stated; all were computed from the stated bytes.

- **SCR-05** ("same content, definite vs indefinite map must yield different hashes" — no bytes).
  Replacement, Conway era, no datums, languages `{PlutusV2}` with cost model `[1,2,3]`
  (langviews `a10183010203`), redeemer `Spending 0`, data `d87980`, ExUnits `[1000, 2000]`:
  - (a) wire `a1 82 00 00 82 d87980 82 1903e8 1907d0` → preimage
    `a182000082d87980821903e81907d0a10183010203` → hash
    `41ec9beb9f8db43e8eca3051e7880fd17d459d82ede97ca16189eb2a0604c253`
  - (b) wire `bf 82 00 00 82 d87980 82 1903e8 1907d0 ff` → preimage
    `bf82000082d87980821903e81907d0ffa10183010203` → hash
    `4cfdfcaa9d8b530307f8877a9156f9657078d002eade1b359b68734053b73d2f`
  Both decode at PV9–11 (`TxWits.hs:552-560`, `TypeMapLenIndef`/`TypeMapLen`).
- **SCR-06** (preimage given, no hash; and the described tx is not valid as stated because a
  supplemental datum must be "allowed", SCR-37). Replacement: add an output carrying datum hash
  `h = hashData(d8799f80ff)`; preimage `a0 d9010281d8799f80ff a0` → hash
  `01b7c3594db7a3525bd50c7a106cdf42d39749b682b3f3e70bc3700dc8cb9a58`. Discriminator: the same
  datum sent without the optional 258 tag (`81 d8799f80ff`, accepted at PV9–11 by
  `allowTag setTag`, `TxWits.hs:344`) hashes to
  `988ac3f7bb48cc5e2a963e4d4a895b113d85ea20d6aa2ba6abcfd9595607f27f`.
- **SCR-03**: add the hash of the stated map so the vector is a single number:
  `blake2b256(a2 01 83010203 4100 459f010203ff) = 8faa258c412ab0e54d22415b95aa6a19bed7656e7ad3c72b61803a328788b9ab`.
- **SCR-07**: replace with the byte-level vectors in the correction above.
- **SCR-13**: replace with the four-case vector in the correction above.
- **SCR-34**: replace `regA/regB` with `ShelleyDelegCert` certificates (correction above).
- **SCR-46**: the vector is self-declared impossible. Replace with a checkable type-level
  characterization: "In Alonzo the `CollectErrors` list can never contain `BadTranslation`
  (`Alonzo/Rules/Utxos.hs:177-187`); a conformance harness should assert that a Conway/Babbage
  `BadTranslation` case produces `CollectErrors` and that an Alonzo harness has no such case."
- **SCR-50**: replace with the byte-level vector in the correction above.
- **SCR-04**: fine as a pure-function vector, but note that "V1 language used, no redeemers" is
  not a valid transaction (`MissingRedeemers`); the hash is still computed and checked by
  `checkScriptIntegrityHash` (`Alonzo/Rules/Utxow.hs:383-384`) because `runTest` accumulates.
- **SCR-18**: "`txInfoInputs` must have length 1" is discriminating and checkable; fine.
- **SCR-24**: the Plutus-level vector is fine; Plutus `unionWith (+)` / `AssocMap.union` keep
  left-operand order and zero entries (`plutus/plutus-ledger-api/src/PlutusLedgerApi/V1/Value.hs:213-215,297-304`,
  `plutus/plutus-tx/src/PlutusTx/AssocMap.hs:202-214`, checked at 1.19 — see UNVERIFIABLE).
- **SCR-35**: bytes verified: key is `82 01 02` (group-derived `EncCBOR` via `CBORGroup`,
  `Conway/Scripts.hs:236-240`, `listLen 2` at `:275`), value `82 d87980 82 1903e8 1907d0`
  (`ExUnits` = `[mem, steps]`, `ExUnits.hs:205-206`).
- **SCR-11**: `98 B0` (176), `98 AF` (175), `98 FB` (251) are correct 1-byte-length headers.
- **SCR-17**: arithmetic verified against `cardano-node/configuration/cardano/mainnet-alonzo-genesis.json`
  (`prMem 577/10000`, `prSteps 721/10000000`).
- **SCR-26**: `1506203091 + 4492800·20 = 1596059091` verified; `startTime`, `slotDuration 20000`,
  `k 2160` (epoch = 10k = 21600 slots) are in `cardano-node/configuration/cardano/mainnet-byron-genesis.json:14517,14534,14539`;
  the 208-epoch Byron length is chain history, not in either repo.

## Missing golden data

Every path the catalogue names exists (checked with `ls`):

| Path | Size | Note |
|---|---|---|
| `eras/alonzo/impl/golden/translations.cbor` | 2 858 748 | usable |
| `eras/babbage/impl/golden/translations.cbor` | 3 819 818 | usable |
| `eras/conway/impl/golden/translations.cbor` | 5 853 264 | usable |
| `eras/dijkstra/impl/golden/translations.cbor` | 5 729 755 | **stale, wrong shape, no reader** (see SCR-18 correction) |
| `eras/{alonzo,babbage,conway,dijkstra}/impl/golden/tx.cbor` | 2 276 / 2 982 / 6 947 / 15 134 | not inspected in this review |
| `eras/alonzo/test-suite/golden/mainnet-alonzo-genesis.json` | 10 405 | `PlutusV1` (166) + `PlutusV2` (175) maps, as the catalogue says |
| `cardano-node/configuration/cardano/mainnet-alonzo-genesis.json` | 9 459 | **`PlutusV1` only**; its V1 map is identical to the ledger copy's |
| `cardano-node/cardano-testnet/test/cardano-testnet-test/files/golden/queries/protocolParametersFileOut.json` | 12 081 | testnet values, V1 166 / V2 175 / V3 251 |
| `eras/alonzo/test-suite/golden/{IsValid,TagMismatchDescription,FailureDescription,ValidityInterval}.json` | 24 / 391 / 103 / 181 | JSON shapes only; `IsValid.json` is `[true,false]` |
| `eras/alonzo/test-suite/golden/hex-block-node-issue-4228.cbor` | 139 322 | exists |
| `docs/adr/2022-12-05_006-cost-model-serialization.md` | 4 431 | exists; stale on "too few → error" |
| spec/test files cited (CanonicalSpec, CostModelsSpec, TxInfoSpec, UtxosSpec, TranslationInstance, GenerateGoldenFileMain) | — | all exist; `gen-golden` executables exist for alonzo/babbage/conway only |

Correction to the artefact table: only the ledger copy carries "V1 (166) + V2 (175)"; the
`cardano-node` copy has `PlutusV1` alone (verified by loading both JSON files). The two V1 maps
are identical, so either copy is valid input for the SCR-02/04 vectors.

## Golden corpus notes

### `eras/{alonzo,babbage,conway}/impl/golden/translations.cbor`

Producer: `generateGoldenFile` (`eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Translation/Golden.hs:42-46`)
= `serialize (eraProtVerHigh @era) (translationInstances @era 100 100000)`; generator
`translationInstances size seed = runGen seed 30 $ vectorOf size genTranslationInstance`
(`…/TranslatableGen.hs:63-69`). Consumer/oracle: `assertTranslationResultsMatchGolden`
(`Golden.hs:56-72`), run by `eras/{babbage,conway}/impl/test/Test/Cardano/Ledger/{Babbage,Conway}/GoldenTranslation.hs`.

Serialisation version: `eraProtVerHigh` — Alonzo **6**, Babbage **8**, Conway **11**
(`Definition/Era.hs:115-127`). Decode every field with the era decoder at that version
(`deserializeTranslationInstances = decodeFull (eraProtVerHigh @era)`, `TranslationInstance.hs:230-239`).

Top level: an **indefinite-length** CBOR array (`9f … ff`) of exactly **100** records.

Record (`TranslationInstance.hs:203-210`, `:220-228`): a 6-element array `86`:

| # | Field | Encoding | Observed |
|---|---|---|---|
| 0 | `ProtVer` | `82 <major> <minor>` | majors within the era (Alonzo 5–6, Babbage 7–8, Conway 9–11); minors arbitrary 0–30 |
| 1 | `SupportedLanguage` | `Language` enum as uint (`Context.hs:374-375`, `Language.hs:350-351`) | Alonzo: 0 ×100; Babbage: 0 ×47, 1 ×53; Conway: 0 ×40, 1 ×34, 2 ×26 |
| 2 | `UTxO` | CBOR map `TxIn → TxOut` in the era's encoding | both definite (`b4`) and indefinite (`bf`) headers occur |
| 3 | `Tx TopTx era` | the era's 4-element tx `[body, wits, isValid, auxData]` | body maps with 11–14 keys; Conway bodies use `d90102` set tags |
| 4 | `PlutusPurpose AsIx` | `82 <tag> <ix>` (tags: 0 Spending … 3 Withdrawing; Conway adds 4 Voting, 5 Proposing) | e.g. `82 02 197549` |
| 5 | `VersionedTxInfo` | cborg **generic** `Serialise` (`TranslationInstance.hs:70-194`) | see below |

Field 5 uses `Codec.Serialise` generic encoding, not the ledger's. Rules a consumer must
implement (all observed in the Alonzo file, first record):
- every constructor value — sum types, single-constructor records **and newtypes** — is an
  array `[ctorIndex, field…]`; e.g. `TxId` is `82 00 5820<32 bytes>`, `TxOutRef` is
  `83 00 <TxId> <uint ix>`, `TxInInfo` is `83 00 <TxOutRef> <TxOut>`;
- outer `VersionedTxInfo` tag: 0 = `TxInfoPV1`, 1 = `TxInfoPV2`, 2 = `TxInfoPV3`, 3 = `TxInfoPV4`;
  `PV1.TxInfo` appears as `8b 00 <10 fields>`;
- lists are indefinite (`9f … ff`);
- `Maybe` is `80` (Nothing) / `81 <x>` (Just);
- `AssocMap`/`PV3.Map` is `[0, <indefinite list of [k, v]>]`, so `Value` is `[0, [0, 9f [k, [0, 9f [tok, n] ff]] … ff]]`;
- `BuiltinByteString` is a CBOR byte string; `Integer` is CBOR int/bignum; `POSIXTime` etc. are `[0, int]`.

Environment fixed by the generator (`TranslatableGen.hs:120-124`):
`epochInfo = fixedEpochInfo (EpochSize 100) (mkSlotLength 1)` and
`systemStart = posixSecondsToUTCTime 1684445839000` — note the argument is **seconds** (the
comment "18/05/2023" suggests milliseconds were intended), so `POSIXTime(slot) = (1684445839000 + slot) · 1000`.
`ltiMemoizedSubTransactions = mempty`. The expected value is
`toPlutusTxInfoForPurpose slang lti (hoistPlutusPurpose toAsPurpose purpose)`
(`TranslatableGen.hs:113-118`); in Alonzo–Conway the purpose argument is ignored (`Right $ \_ -> Right txInfo`).

Generator constraints matter: `mkPlutusTxInfo` calls `error` on a translation failure
(`TranslatableGen.hs:116-118`), so every record is a *successful* translation; the corpus
contains no negative cases (no `ReferenceInputsNotSupported`, no Byron-address failures, no
`RedeemerPointerPointsToNothing`). Negative behaviour must be tested separately.

Regeneration: `cabal run cardano-ledger-{alonzo,babbage,conway}:gen-golden` from the repo root
(`eras/*/impl/test/GenerateGoldenFileMain.hs`).

### `eras/dijkstra/impl/golden/translations.cbor`
Do not use. 5-field records (`85`), ProtVer majors 0–11, languages 0/1/2, generated before
`13627aba75`; no `TranslatableGen DijkstraEra`, no reader, no `gen-golden`.

### Cost-model inputs
`mainnet-alonzo-genesis.json` (either copy) is the ground truth for the SCR-02/04 hashes; both
recomputed exactly: `params` 472 bytes `5901d5 9f 1a00030259 00 01 01 1a00060bc7 …`, ending
`… 1a00330da7 01 01 ff`; `encodeLangViews {V1}` 475 bytes; hashes
`06cdc7fb…ad736`, `e7a07cfc…adb1`, `6c5f384a…7347` all match the catalogue.

## Gaps

1. **Empty redeemers / datums / script sets present on the wire are decode failures at PV9+.**
   `decodeMapRedeemers` fails with "Expected redeemers map to be non-empty"
   (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:558-560`); the list form uses
   `decodeNonEmptyList` (`:562`); `TxDats` uses `decodeNonEmptyList` at PV9–11 (`:344-347`);
   witness script sets fail with "Empty list of scripts is not allowed" (`:750`). Pre-PV9 all
   three accept empty (`:565-567`, `:350`, `:757-760`). Risk: a decoder that accepts `a0`/`80`
   at PV9+ admits transactions the node rejects; the catalogue's SCR-05/06 imply empty wire
   forms are possible.
2. **Duplicate redeemer keys collapse, last one wins, while the hashed bytes keep both.**
   Map form: elements are accumulated then `Map.fromList` (`TxWits.hs:556-560`, `:566`); list
   form likewise (`:566-567`). This holds at PV12 too (only the *list* form is rejected at 12,
   `:561-564`). Risk: a strict-duplicate rejecting decoder diverges; a re-encoding hasher
   diverges from the memoised bytes.
3. **`TxDats` duplicate and tag handling by version.** PV9–11: tag 258 optional
   (`allowTag setTag`, `TxWits.hs:344`), duplicates collapse via `Map.fromElems` (`:347`);
   PV12+: `noDuplicateNonEmptySetAsMapDecoderAnn` rejects duplicates (`:352-354`). Not in SCR-05.
4. **Block-level reference-script accumulator never removes consumed inputs.**
   `totalRefScriptSizeInBlock` (PV11+) only unions outputs (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:374-379`).
   A later transaction referencing an input consumed earlier in the block still has its script
   size counted here; the block fails in LEDGERS anyway, but the *reported* failure differs.
   SCR-41 does not say this.
5. **Two different `EpochInfo` objects.** Phase-1 `OutsideForecast` uses
   `unsafeLinearExtendEpochInfo slotNo ei` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:395`),
   while `TxInfo` uses the caller-supplied `ltiEpochInfo`. SCR-26 treats them as one; a
   reimplementation must reproduce both, and their disagreement window is a divergence source.
6. **Redeemer entry record accepts indefinite-length arrays.** `decodeRecordNamed "Redeemer"`
   with length 4 (`TxWits.hs:580-586`) and `ExUnits` (`ExUnits.hs:208-216`) both go through
   `decodeListLenOrIndef`; every vector in the catalogue is definite-length only.
7. **Voting-purpose index order is unspecified.** `zipAsIxItem (Map.keys (unVotingProcedures …))`
   (`eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:85`) depends on `Ord Voter`, which the
   catalogue (SCR-32) does not state. Not verified in this review; needs its own vector.
8. **Residual `mkCostModel` failure at decode ≥ PV9.** `mkCostModelsLenient` still `fail`s when
   plutus returns an error (`CostModels.hs:438-440`); SCR-10 says "any `[int]` is accepted".
   Which `CostModelApplyError` constructors survive in plutus 1.67 was not established here.
9. **Language set vs. cached scripts.** `resolveNeededPlutusScriptsWithPurpose` prefers a
   block-level cache entry by hash (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:452-462`);
   the language of a cached script must equal that of the provided one (same hash ⇒ same
   prefix tag, so it does), but SCR-52 should say the set is computed per transaction from
   `scriptsProvided`, not from the cache.
10. **Conway `ConwayUtxowPredFailure` renumbers every Alonzo/Babbage UTXOW failure**
    (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxow.hs:240-283`); SCR-07 only covers
    the hash-mismatch pair. Any node-to-client vector for other failures needs the Conway tags.

## UNVERIFIABLE (partial)

- **SCR-22** "This reproduces a bug that was exercised on mainnet" — source comment only
  (`Conway/TxInfo.hs:581-586`); the code gate `pvMajor pv == 9` (`Conway/Era.hs:257-258`) and
  the test (`TxInfoSpec.hs:43-59`) are verified; the mainnet history is not verifiable from
  the repositories.
- **SCR-24** Plutus `Value` `<>` / `AssocMap.union` ordering verified at plutus 1.19.0.0 only
  (`unionWith`, `union` unchanged in spirit but not diffed at 1.67.0.0).
- **SCR-26** the 208-epoch Byron length (Shelley start slot 4 492 800) is chain history.
- **Gap 8** plutus 1.67 residual `CostModelApplyError` constructors not enumerated.
