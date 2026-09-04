# Adversarial review — `catalogue/15-cddl-vs-code.md`

Reviewed 2026-09-04 against `/Users/angerman/Projects/iohk/cardano-ledger` @ `a8202cd7f36e7be1029a581c21c75ed85ecabc55`
(HEAD verified to match the commit the catalogue names).

Method: for each of `CDL-01`..`CDL-40` I opened the cited CDDL line **and** the cited decoder line,
checked that each artefact says what the finding claims, then checked separately whether the two
actually disagree. Every `file:line` in the file's Evidence blocks was re-derived by reading that
line range, not by trusting the quote. Test-vector hex was decoded by hand and, where it encodes a
number, checked arithmetically.

Adjacent files consulted for contradictions: `01-cbor-serialisation.md` (CBOR-11, -27, -33, -35, -41,
-60, -80, -83, -92, -93) and `18-decoder-boundaries.md` (BND-02, -09, -10, -11, -15, -20, -22, -25,
-27, -30, -32, -33, -43, -45). `18` is under concurrent review; where I cite it I have independently
verified the underlying code myself, and I say so.

---

## Verdict summary

| Verdict | Count | Ids |
|---|---|---|
| **CONFIRMED** — both halves correct, disagreement real (or correctly labelled CDDL-SILENT), citations sound | 27 | CDL-01, CDL-03, CDL-04, CDL-05, CDL-06, CDL-07, CDL-08, CDL-09, CDL-10, CDL-11, CDL-12, CDL-14, CDL-16, CDL-17, CDL-18, CDL-19, CDL-20, CDL-21, CDL-25, CDL-26, CDL-29, CDL-31, CDL-33, CDL-35, CDL-36, CDL-37, CDL-38 |
| **CORRECTED** — substance stands, but a citation, a direction label, a test vector or a sub-claim is wrong and must change before a test is built from it | 13 | CDL-02, CDL-13, CDL-15, CDL-22, CDL-23, CDL-24, CDL-27, CDL-28, CDL-30, CDL-32, CDL-34, CDL-39, CDL-40 |
| **REFUTED** — finding is wholly wrong | 0 | — |
| **UNVERIFIABLE** — finding cannot be settled on this machine | 0 whole findings; **5 sub-claims** | CDL-15, CDL-16, CDL-18, CDL-35, CDL-40 (see *Citation provenance*) |
| **Total** | **40** | |

Headline result: the file is substantively **very accurate**. Its three headline conclusions
(`CDL-04`, `CDL-05`, `CDL-21`/`CDL-22`) are all correct in both halves. The failure mode is not bad
analysis, it is **bad transcription**: five test vectors do not encode what their prose says, three
`file:line` ranges do not contain the text quoted under them, one CDDL line number is off by 88, and
one code claim about Byron address canonicity is simply false and contradicts `BND-02`.

Seven "disagreements" **dissolve** on inspection — the grammar and the decoder agree exactly and the
finding is really an *encoder* or *post-decode* trap. None of the seven is wrong; all seven are
mislabelled as codec disagreements, and a test author who builds a decoder differential from them
will find nothing.

The orientation section (test wiring, `xdescribe` inventory, per-era coverage table) is **fully
verified and correct**, including all 13 `xdescribe` line numbers, the "Babbage genValidate covers
only `block`" claim, and the "`noTwiddle` everywhere except Dijkstra" claim.

---

## Disagreement verification

`D?` = do the two artefacts genuinely disagree? `V` = my verdict on the finding.

| Id | What the CDDL actually says | What the code actually does | D? | V |
|---|---|---|---|---|
| CDL-01 | `major_protocol_version` = `0..3/4/5/7/9/12/13` per era (`shelley.cddl:55`, `allegra:55`, `mary:55`, `alonzo:61`, `babbage:61`, `conway:105`, `dijkstra:102`) — all verified, all equal `ProtVerHigh+1` | header bodies use plain `decCBOR`/`decCBORGroup` (`TPraos/BlockHeader.hs:205`, `Praos/BlockHeader.hs:206,217`), bounded only by `MaxVersion = 13` (`Version.hs:63`, `mkVersion32` `:111-127`). `decodeProtVer` exists (`BaseTypes.hs:254-265`) and a tree-wide grep finds it at **exactly two** non-testlib sites: `Shelley/PParams.hs:479`, `Conway/…/Procedures.hs:940,956` | **Yes** | CONFIRMED |
| CDL-02 | `shelley.cddl:284` `script_n_of_k = (3, n : int32, …)`, `:286` `int32 = -2^31 .. 2^31-1`, comment `:275`. Allegra+ say `int64` (`allegra:293`, `dijkstra:417`) | `MultiSigMOf !Int` (`Shelley/Scripts.hs:103`), decoded at `:274-277` by `decCBOR :: Int = decodeInt` (`DecCBOR.hs:174-176`) — 64-bit | **Yes** | CORRECTED (citation) |
| CDL-03 | `allegra.cddl:59-70` — body keys `0..8`, no `? 9` | `Allegra/TxBody.hs:221` `bodyFields 9 = field … From` over `ma ~ ()` (`:255`), `DecCBOR () = decodeNull` (`DecCBOR.hs:134-136`) | **Yes** | CONFIRMED |
| CDL-04 | `unit_interval = #6.30([uint, uint])` at `shelley:176`, `conway:472`, `dijkstra:492`; `nonnegative_interval = #6.30([uint, positive_int])`. RFC 8610 `uint` is major type 0 **only** — it excludes major type 1 and tags 2/3 | PV 2–11: `Plain.decodeRationalWithTag` (`Plain.hs:159-168`) → `decodeInteger` (cborg, accepts type 1 and bignums), only `d == 0` fails, then `%` reduces and normalises sign. PV 12: `decodeIntegralRational @Word64` (`DecCBOR.hs:263-273`) | **Yes** | CONFIRMED |
| CDL-05 | `multiasset<a0> = {* policy_id => {+ asset_name => a0}}` at `mary:116`, `alonzo:126`, `babbage:133`, `conway:178` — inner map non-empty in **every** era | `decodeWithPrunning` at PV<9 (`Mary/Value.hs:341-342`) is plain nested `decodeMap`; `pruneZeroMultiAsset` → `filterMultiAsset` drops the policy via `guard (not (null newAssetMap))` (`Value.hs:884-890`). PV 9 adds the inner check, PV 12 both | **Yes** | CONFIRMED |
| CDL-06 | `dijkstra.cddl:641` `nonempty_set<a0> = #6.258([+ a0])/ [+ a0]`, `:643` `guards = nonempty_set<addr_keyhash>/ nonempty_oset<credential>` | `Dijkstra/TxBody.hs:391-393` — key 14 has **no** `failOnNull`, unlike `:359-365`, `:401-407`. `decodeGuards` (`:1422-1438`) → `decodeOSet` (`OSet/Strict.hs:109-110`) → `decodeSetLikeEnforceNoDuplicates` (`Decoder.hs:1073-1076`), no emptiness check. Conway's key 14 **is** guarded (`Conway/TxBody.hs:227-232`) | **Yes** | CONFIRMED |
| CDL-07 | `shelley.cddl:221,224` — `delta_coin = int` (major type 0/1, no bignum) | `newtype DeltaCoin = DeltaCoin Integer … deriving newtype DecCBOR` (`Coin.hs:115-119`) → `decodeInteger` (`DecCBOR.hs:146-148`, `Decoder.hs:1459-1461`), unbounded, bignums accepted | **Yes** | CONFIRMED |
| CDL-08 | `shelley.cddl:168-176` — the `d > 0` rule is in a **comment**; `unit_interval` is `#6.30([uint, uint])`, `uint` includes 0 | `Plain.hs:165` `when (d == 0) (fail …)`; PV-12 path identical at `DecCBOR.hs:269` | **Yes** | CONFIRMED |
| CDL-09 | `conway.cddl:178` — no `.size`, no cap | `Mary/Value.hs:337` `unless (isMultiAssetSmallEnough ma) (fail …)`, `:721-723` `44n + 28p <= 65535`. Reached by both `value` and `mint` (`DecCBOR MultiAsset` at `Value.hs:181-182`) | **Yes** | CONFIRMED |
| CDL-10 | `conway.cddl:431`, `:621`, `:771` are byte-identical rule bodies; `certificates` `:429`, `required_signers` `:623`, witness keys 0/1/2/4 `:761-765` | `OSet` encoder tags 258 unconditionally (`OSet/Strict.hs:112-116`); `encodeSet` tags only at PV<2 or PV>=9 (`Encoder.hs:479-491`); witness keys 0/1/2 reject duplicates only from PV 12 (`Alonzo/TxWits.hs:616-627`), key 4 likewise (`TxWits.hs:337-350`), script keys from PV 9 (`:744-754`) | **Yes** (three semantics, one grammar) | CONFIRMED |
| CDL-11 | `alonzo.cddl:3-7` — the two constraints are a **comment**; CDDL has no cross-field length operator | `Shelley/BlockBody/Internal.hs:265-273` and `:230-238`; `Alonzo/BlockBody/Internal.hs:232-245` adds the `IsValid` range check — all `fail` inside `DecCBOR` | No accept/reject divergence (the finding says so); error **class** differs | CONFIRMED |
| CDL-12 | `babbage.cddl:159` `datum_option = [0, hash32// 1, data]` | decoder has branches 0 and 1 only (`Plutus/Data.hs:303-318`) — **matches the grammar exactly**. `EncCBOR` has a third case `NoDatum -> OmitC NoDatum` (`:297-301`); omission is via `Omit (== NoDatum) (Key 2 …)` (`Babbage/TxOut.hs:598`) | **No** — encoder-side trap | CONFIRMED (dissolves as a disagreement) |
| CDL-13 | `dijkstra.cddl:466-477` — `? bls_key : bls_key/ nil`, three forms | `StakePool.hs:712-720` implements all three; encoder (`:672-678`) emits only two | **No** — encoder/decoder asymmetry | CORRECTED (range) |
| CDL-14 | `alonzo.cddl:289` `{* language => cost_model}`, `:293` `language = 0` | `decodeCostModelsFailing` (`CostModels.hs:306-309`) uses `decCBOR :: Language = decodeEnumBounded` (`Language.hs:332-333`) over a 4-constructor enum; `decodeCostModelLegacy` (`:320-324`) fails only for `lang > PlutusV2`. Key 1 decodes in Alonzo | **Yes** | CONFIRMED |
| CDL-15 | `alonzo.cddl:300` `[166*166 int64]`; `babbage.cddl:513` `{? 0 : [166*166 …], ? 1 : [175*175 …]}`; `conway.cddl:703-709` says V3 = **223** | `costModelInitParamCount` = 166/175/**251**/251 (`CostModels.hs:233-241`); exact check at `:327`; `decodeCostModelsLenient` (`:302-304`) has none | **Yes** (all three sub-parts) | CORRECTED (test-coverage sub-claim false) |
| CDL-16 | `conway.cddl:24` `language = 0 .. 2`, `:708-709` `* 3 .. 255 => [* int64]` | `mkLanguageEnum 3 = Just PlutusV4` (`Language.hs:296-302`, enum at `:273-278`); `addRawCostModel` (`CostModels.hs:429-438`) routes key 3 into `costModelsValid`; `firstUnknownLang = 4` (`CostModelsSpec.hs:114`); `PlutusV4 -> PV3.mkEvaluationContext` (`:289`) | **Yes** (same bytes, different value) | CONFIRMED |
| CDL-17 | `dijkstra.cddl:782` `positive_interval = #6.30([positive_int, positive_int])`, `:733` `positive_int = 1 .. max_word64` → min 1/(2⁶⁴−1) ≈ 5.42e-20 | `Bounded (BoundedRatio PositiveInterval Word64)` `minBound = 1 % 10^19` (`BaseTypes.hs:504-510`, `maxDecimalsWord64 = 19` at `:209-210`); key 37 is a `PositiveInterval` (`Dijkstra/PParams.hs:198,1091`) | **Yes** | CONFIRMED |
| CDL-18 | `alonzo.cddl:269` and `babbage.cddl:495` are byte-identical: `? 17 : coin ; ada per utxo byte` | Alonzo key 17 = `ppCoinsPerUTxOWord`, `ppName = "utxoCostPerByte"` (`Alonzo/PParams.hs:647-654`); Babbage key 17 = `ppCoinsPerUTxOByte` (`Babbage/PParams.hs:406-413`) | **No codec divergence** — a false comment plus an era-dependent semantic | CONFIRMED (dissolves as a disagreement) |
| CDL-19 | `shelley.cddl:232-250` — every key `?`, so `{}` is valid | `Core/PParams.hs:262-267` — required-field list is literally `[]` on both paths; `ppu /= emptyPParamsUpdate` is a **rule** check (`Conway/PParams.hs:952`), absent in Shelley `Ppup.hs` | **No** (they agree); CDDL cannot express the rule-level check | CONFIRMED |
| CDL-20 | `byron.cddl` — `encoded-cbor` used at `:60,70,129`, `bigint` at `:128,132-136`, neither defined (grep for `^encoded-cbor\|^bigint` returns nothing); `addrdistr:50`, `certificateid:28`, `voteid:29` each appear exactly once; `lwdlg/lwdlgsig:116-122` | `MempoolPayload.hs:85-93` (4 tags), `TxAux.hs:110-114`; 100 golden CBOR files, 4 under `mempoolpayload/`; `byronProtVer = natVersion @1` (`Version.hs:162-163`) | n/a — grammar-quality finding | CONFIRMED |
| CDL-21 | `byron.cddl:67-70` — four `twit` alternatives | `TxWitness.hs:118-128` — tags 0 and 2 only, else `DecoderErrorUnknownTag "TxInWitness"` | **Yes** | CONFIRMED |
| CDL-22 | `byron.cddl:52` `addrtype = &("PubKey":0,"Script":1,"Redeem":2) / (u64 .gt 2)` | `AddrSpendingData.hs:108-113` (AddrType) and `:73-80` (AddrSpendingData) — `decodeWord8Canonical`, tags 0 and 2 only | **Yes** | CORRECTED (vector label, citation) |
| CDL-23 | `byron.cddl:60`, `:18` `u32 = uint` (unbounded) | `TxInUtxo TxId Word16` (`Tx.hs:143`), decoder `:172-177` rejects every tag ≠ 0 | **Yes** (both halves) | CORRECTED (vector) |
| CDL-24 | `byron.cddl:61` `txout = [address, u64]`, `:19` `u64 = uint`; `:137-142` thresholds | `Lovelace.hs:107-112` + `mkLovelace`/`maxLovelaceVal = 45e15` (`:179-186`); `LovelacePortion.hs:78-83` + `1e15` (`:103-104`); the five threshold fields are `LovelacePortion` (`ProtocolParametersUpdate.hs:42-45,47`, `SoftforkRule.hs:42-46`) | **Yes** | CORRECTED (both vectors) |
| CDL-25 | `byron.cddl:172-174` — three `blocksig` alternatives | `Block/Header.hs:691-700` — tag 2 only | **Yes** | CONFIRMED |
| CDL-26 | `byron.cddl:46` `attributes = {* any => any}`, used at `:8`, `:153`, `:180`; `addrattr` `:53-55` | `dropEmptyAttributes` (`Attributes.hs:241-244`) at `Block.hs:334`, `Header.hs:395`, `Proposal.hs:168`; retaining decoder `Attributes.hs:218-220` (`Map Word8 LBS.ByteString`); key 2 → `decodeWord32Canonical`+`decodeFullDecoder` (`AddrAttributes.hs:139-143`); `decodeMapSkel` at PV<2 (`Decoder.hs:813`) | **Yes**, in both directions | CONFIRMED |
| CDL-27 | `byron.cddl:87,94` — tag pinned to 258 | `dropSet` (`Drop.hs:45-49`) `void decodeTag` — any tag; then `decodeListLen` — definite only. Call sites `Ssc.hs:194-195,240-241` | **Yes** | CORRECTED (direction incomplete) |
| CDL-28 | `byron.cddl:93` `ssccert = [vsspubkey, pubkey, epochid, signature]`; `:91` `sscshares = {* addressid => [addressid, [* vssdec]]}` | `Ssc.hs:243-253` drops **bytes, word64, bytes, bytes**; `:230-234` `dropMap dropBytes (dropMap dropBytes (dropList dropBytes))` | **Yes**, in **both** directions | CORRECTED (direction wrong) |
| CDL-29 | `byron.cddl:63`, `:197` render everything as `[* …]` / `[+ …]` | `decodeList` at PV<2 → `decodeListWith` → `decodeListLenIndef` (`Decoder.hs:537-543,554-558`), reached via `DecCBOR (NonEmpty a)` (`DecCBOR.hs:447-449`); `TxWitness = Vector TxInWitness` (`TxWitness.hs:60`) → `decodeVector` → `decodeListLen` (`Decoder.hs:1130-1136`, `DecCBOR.hs:495-497`) | **Yes** (grammar cannot express framing) | CONFIRMED |
| CDL-30 | `byron.cddl:56` `address = [ #6.24(…), u64 ]` | `decodeCrcProtected` (`Common/CBOR.hs:126-140`) — CRC32 over the received tag-24 payload bytes, `Word32`, then `decodeFull' byronProtVer body`. **But** that body is a 3-tuple decoded by `decodeTuple 3` → `decodeListLenOf 3` (`DecCBOR.hs:289-295,307-312`), i.e. **non-canonical** | **Yes** for the CRC; **no** for the canonicity sub-claim | CORRECTED (false sub-claim) |
| CDL-31 | `byron.cddl:40-41` `pubkey/signature = bytes`; `:181` `"extraProof" : hash` (= `bytes .size 32`); `:207` `"protocolMagic" : u32` | `decCBORXPub = … =<< decodeBytesCanonical` (`VerificationKey.hs:94-97`), `decCBORXSignature` (`Signature.hs:129-130`); lax side `Header.hs:395` (`dropBytes`), `:617,621` (`dropInt32`/`dropBytes`); `Drop.hs:28-32` | **Yes**, both directions | CONFIRMED |
| CDL-32 | `voting_procedures = {+ voter => {+ gov_action_id => voting_procedure}}` at **`conway.cddl:627`** (not `:539`); `withdrawals` `:541`, `mint` `:545` | `VotingProcedures` derives `EncCBOR` newtype-wise (`Procedures.hs:431-435`); decoder enforces the inner non-emptiness (`:439-447`); workaround generators `Conway/Arbitrary.hs:902-905`, `Alonzo/Arbitrary.hs:130-132`, used at `Dijkstra/CddlSpec.hs:94,102` | **No** — decoder matches the grammar; the encoder does not | CORRECTED (wrong line) |
| CDL-33 | `shelley.cddl:78-108` (`:107` `1001-1101: future formats`, `:108` `address = bytes`); `conway:169-172`, `dijkstra:182-185` | `headerByron = 0b10000010` = 0x82 (`Address.hs:546-560`), `headerNonShelleyBits = 0b10001110`, check at `:663-666`, network id = bit 0 only | **Yes** — the rule is `bytes`, the decoder rejects nearly all of it | CONFIRMED |
| CDL-34 | `shelley.cddl:178` `reward_account = bytes`; `:108` `address = bytes` | `decodeAccountAddressT` (`Address.hs:941-953`) — `ensureBufIsConsumed` **unconditional**; `address` is version-gated (`:461-469`, `:672-673`) | **Yes** | CORRECTED (vector) |
| CDL-35 | `conway.cddl:818` (metadatum) and `:360` `bounded_bytes` — identical text, `:350-359` admits the per-chunk rule for plutus | `decodeMetadatum` (`Metadata.hs:154-175`) concatenates then compares, gated on `dv > natVersion @2` (`:156`). Plutus side is in `plutus-core` (`cardano-ledger-core.cabal:142-143`), not vendored | **Yes**, in both directions | CONFIRMED |
| CDL-36 | `conway.cddl:810` `metadata = {* metadatum_label => metadatum}`; `:815` `{* metadatum => metadatum}` | outer → `Map Word64 Metadatum` (`Shelley/TxAuxData.hs:52-54`) via `decodeMapByKey` (`Decoder.hs:805-813`), `Map.fromList` last-wins below PV 9, rejection from PV 9; inner → `Map ![(Metadatum, Metadatum)]` (`Metadata.hs:60-66`) | **Yes** (grammar cannot express the difference) | CONFIRMED |
| CDL-37 | `dijkstra.cddl:907-916`, `:914` `? 5 : [* plutus_v4_script]` | `auxDataField 5` exists (`Alonzo/TxAuxData.hs:299`), `guardPlutus PlutusV4 = natVersion @12` (`Language.hs:643-651`) so it passes; `eraMaxLanguage @DijkstraEra = PlutusV3` (`Dijkstra/Scripts.hs:469`); consumers enumerate `[PlutusV1 .. eraMaxLanguage]` (`TxAuxData.hs:197-208`); pattern builder errors (`:459-468`) | **No** — grammar and decoder agree; the ledger then ignores the value | CONFIRMED (dissolves as a disagreement) |
| CDL-38 | `babbage.cddl:91-93` — the "interchangeable" comment | `mkTxOut` (`Babbage/TxOut.hs:455-460`) discards the wire shape; encoders emit list form (`:505-510`); `decodeSized` records received span (`Sized.hs:52-68`); `babbageMinUTxOValue` (`Babbage/TxOut.hs:674-677`) | **No codec divergence** — a false comment plus two observable consequences | CONFIRMED (dissolves as a disagreement) |
| CDL-39 | `conway.cddl:132` / `babbage.cddl:93` — one and two CBOR shapes | `DecShareCBOR TxIn` (`TxIn.hs:133-138`) and `BabbageTxOut` (`Babbage/TxOut.hs:525-530`) peek and switch to `decodeMemPack`. **Babbage** also downgrades to `fromCborBackwardsBothAddr`; **Alonzo** (`Alonzo/TxOut.hs:415-422`) falls back to plain `decCBOR`, which uses the version-gated `fromCborBothAddr` (`Alonzo/TxOut.hs:390,404,408`) | **Yes** for MemPack; **no** for the Alonzo address downgrade | CORRECTED (over-generalised) |
| CDL-40 | `conway.cddl:208-213`, `:350-360`; `constr<a0>` tags are exactly `102`, `121..127`, `1280..1400` (`:215-345`) — the finding's tag claim is right | `Plutus/Data.hs:220-223`, `:111`; the ledger adds no depth or size counter | **No** — grammar and decoder agree; the gap is a resource bound | CORRECTED (arithmetic + vector) |

---

## Dissolved disagreements

Seven findings claim or imply a grammar-versus-decoder conflict that does not exist. All seven are
still *useful*, but a differential test written against the decoder will find nothing, and the file's
own framing sentence ("where the written grammar and the running decoder disagree") does not cover
them. They should be re-headed as **encoder** or **post-decode** traps.

| Id | Why it dissolves | Proof |
|---|---|---|
| **CDL-11** | The finding itself says "**Consequence if wrong**: neither — the verdict matches". Grammar (a comment) and decoder produce the same accept/reject answer; only the error *class* differs. | `alonzo.cddl:3-7` is a comment, not a rule; `Shelley/BlockBody/Internal.hs:265-273` `fail`s. |
| **CDL-12** | The `datum_option` decoder has branches 0 and 1 and nothing else — **exactly** the grammar. The finding is about `EncCBOR (Datum era)`'s third constructor. | `babbage.cddl:159` vs `Plutus/Data.hs:303-318` (branches 0, 1 only) and `:297-301` (`NoDatum -> OmitC NoDatum`). |
| **CDL-13** | The grammar lists three forms and the decoder implements three forms. The asymmetry is encoder-only. | `dijkstra.cddl:469` `? bls_key : bls_key/ nil` vs `StakePool.hs:712-720` (list / null / absent) — a one-to-one match. |
| **CDL-18** | Key 17 is `coin` in both grammars and both decoders read a `coin`. Nothing on the wire differs; the finding is a false *comment* plus an era-indexed semantic. Its own test-vector line says "not a codec vector". | `alonzo.cddl:269` and `babbage.cddl:495` are byte-identical. |
| **CDL-32** | The decoders enforce every non-emptiness the CDDL states — the finding says so explicitly ("The decoders enforce all of these"). The gap is that the *encoders* do not. | `conway.cddl:627` vs `Procedures.hs:439-447` (`fail "VotingProcedures require votes…"`). |
| **CDL-37** | `dijkstra.cddl:914` lists key 5 and `Alonzo/TxAuxData.hs:299` accepts key 5 at PV 12. They agree. The divergence is between the decoder and the *rest of the ledger*. | `guardPlutus PlutusV4 = natVersion @12` (`Language.hs:649`) passes; `eraMaxLanguage @DijkstraEra = PlutusV3` (`Dijkstra/Scripts.hs:469`). |
| **CDL-40** | The finding concedes the tag ranges match ("there is nothing to fix in the tag list"). Grammar and decoder accept the same language; the missing thing is a resource bound neither expresses. | `conway.cddl:215-345` lists `102`, `121..127`, `1280..1400`; verified against `BND-36`'s independent enumeration. |

**CDL-38** is a borderline eighth: the two `transaction_output` shapes really are both accepted by
the decoder, so the grammar is right; what is wrong is the *comment* claiming interchangeability, and
the two consequences (lossy re-encode, different `sizedSize`) are real. I left it CONFIRMED because
its `Direction: CDDL-SILENT` label is honest about this.

---

## Wrong direction

| Id | Labelled | Should be | Why |
|---|---|---|---|
| **CDL-28** | `CDDL-SILENT` | **`CODE-STRICTER + CODE-LAXER`** | `CDDL-SILENT` is defined in the file's own summary as "a decoder rule the grammar cannot express". Here the grammar *can* express the rule perfectly well — it is simply **wrong**. A CDDL-valid `ssccert` (`[bstr, bstr, uint, bstr]`) is **rejected** by the decoder (position 2 is a `bstr` where `dropWord64` runs) → CODE-STRICTER; a decoder-accepted `ssccert` (`[bstr, uint, bstr, bstr]`) is **CDDL-invalid** → CODE-LAXER. Same for `sscshares`: the grammar demands an array header where the decoder demands a map header. The finding's own body calls them "two independent grammar errors", which contradicts its Direction line. Evidence: `byron.cddl:91,93` vs `Ssc.hs:230-234,243-253`. |
| **CDL-27** | `CODE-LAXER` | **`CODE-LAXER + CODE-STRICTER`** | The tag half is CODE-LAXER (`dropSet` `void decodeTag` accepts any tag where `byron.cddl:87,94` pin 258). But the same `dropSet` reads `decodeListLen` — **definite only** — where CDDL `[* ssccomm]` is framing-agnostic. The finding's own test vector states this second half ("`d901029fff` (indefinite inner list) must be **rejected**") but the Direction line and the summary table both omit it. Evidence: `Drop.hs:45-49`. |

No finding has CODE-LAXER and CODE-STRICTER *swapped*; the direction errors are all omissions.

---

## CDDL-SILENT audit

The file labels 15 findings `CDDL-SILENT` and 1 more (`CDL-15`) partly so. The test is: **can RFC 8610
CDDL express the rule at all**, and **does the code really depend on it**?

| Id | Rule | Truly inexpressible? | Code really depends? | Verdict |
|---|---|---|---|---|
| CDL-10 | "these three identically-bodied rules have three different in-memory semantics" | **Yes** — CDDL describes a language, not an order/duplicate/identity discipline. There is no control operator for "order is semantic". | Yes — `OSet` order is applied order; `Set` order is `Ord` order | **Sound** |
| CDL-11 | cross-segment length equality; `transaction_index < len(bodies)` | **Yes** — CDDL has no cross-field predicate and no length introspection | Yes — both are `fail`s inside `DecCBOR` | **Sound** |
| CDL-12 | "absence is the empty encoding" | **Yes** — CDDL cannot name a zero-byte production | Yes, but on the **encoder** | **Sound label, wrong file section** (see *Dissolved*) |
| CDL-13 | "the encoder emits only two of the three legal forms" | **Yes** — CDDL cannot describe a canonical encoder | Encoder only | **Sound label, dissolves as a disagreement** |
| CDL-18 | "key 17 means per-word in Alonzo and per-byte in Babbage" | **Yes** — a units semantics, not a shape | Yes, at the UTXO rule, not the codec | **Sound** |
| CDL-19 | "`{}` is legal here and a rule failure there" | **Yes** — CDDL cannot reach into the ledger rules | Yes | **Sound** |
| CDL-20 | "this file does not parse / has no test wiring / omits a wire format" | n/a — meta-finding about the artefact, not about expressiveness | n/a | **Sound but miscategorised**; it is not a "rule the grammar cannot express", it is a grammar-quality finding. Consider a fourth direction label. |
| CDL-28 | "the field order and the map/array shape are wrong" | **No** — both are trivially expressible; the grammar is simply incorrect | Yes | **Wrong label** (see *Wrong direction*) |
| CDL-29 | "definite here, indefinite there" | **Yes** — RFC 8610 arrays are framing-agnostic by design; `[* x]` says nothing about the head | Yes — `decodeListWith` vs `decodeVector` | **Sound** |
| CDL-30 | "the trailing `u64` is a CRC32 over the received payload bytes" | **Yes** — CDDL has no checksum or self-reference operator | Yes (`Common/CBOR.hs:126-140`) | **Sound** (but the finding's canonicity sub-claim is false, see *Refutations*) |
| CDL-32 | "the encoders do not enforce what the decoders do" | **Yes** | Encoder only | **Sound label, dissolves as a disagreement** |
| CDL-36 | "one is a `Map`, the other an association list" | **Yes** — CDDL `{* k => v}` says nothing about duplicate handling or order retention | Yes — `Metadatum.Map ![(Metadatum, Metadatum)]` | **Sound** |
| CDL-37 | "decoded and then dropped by every consumer" | **Yes** | Post-decode only | **Sound label, dissolves as a disagreement** |
| CDL-38 | "re-encoding is lossy; the two forms cost different ada" | **Yes** — byte preservation and `Sized` spans are outside CDDL | Yes | **Sound** |
| CDL-40 | "no depth or accumulated-size bound" | **Yes** — CDDL has no recursion-depth operator | The *absence* is what matters | **Sound** |
| CDL-15 (part 3) | "the real V3 parameter count is 251, not the comment's 223" | Partly — `[251*251 int64]` **is** expressible; the grammar deliberately uses `[* int64]` because the rule became lenient at PV 9 | Yes | **Sound for PV 9+, but the 223-vs-251 mismatch is a false comment, not silence** |

Net: 13 of 16 `CDDL-SILENT` labels are sound. `CDL-28` is wrong. `CDL-20` and `CDL-15`'s third
sub-part are miscategorised (false/absent grammar rather than inexpressible rule).

---

## Corrections

### C1 — `CDL-02`: `MultiSigMOf !Int` is at `Scripts.hs:103`, not `:257-263`

- **Claim**: "with `MultiSigMOf !Int` (`Scripts.hs:257-263` via the `RequireMOf` pattern, `:247-251`)"
- **Truth**: `Shelley/Scripts.hs:257-263` is the `{-# COMPLETE RequireSignature, RequireAllOf, RequireAnyOf, RequireMOf :: ShelleyEra #-}` pragma. The constructor is at `:103`.
- **Artefacts**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Scripts.hs:103` (`    MultiSigMOf !Int !(StrictSeq (MultiSig era))`), inside `data MultiSigRaw era` at `:94-105`. The `RequireMOf` pattern citation `:247-251` **is** correct.
- **Replacement**: `with `MultiSigMOf !Int` (`Scripts.hs:94-105`, the constructor at `:103`) surfaced by the `RequireMOf` pattern (`:247-251`)`

### C2 — `CDL-13`: the quoted decoder lines fall outside the cited range

- **Claim**: cites `State/StakePool.hs:694-716` and quotes through `TypeNull -> …` and `_ -> pure (0, SNothing)`.
- **Truth**: `:694` is `decodeStakePoolParamsFlat ::`; `decodeBlsKeyBackwardsCompatible` is at `:712-720`. The quoted `TypeNull` branch is `:717-719` and `_ -> pure (0, SNothing)` is `:720` — both outside `694-716`. `CBOR-83` in `01-cbor-serialisation.md` cites `:694-720`, which is right.
- **Artefacts**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:712-720`
- **Replacement**: `.../State/StakePool.hs:694-720` (the peek itself at `:712-720`)`

### C3 — `CDL-15`: only the **short** direction of the exact-length check is tested

- **Claim**: "`alonzo.cddl`'s `[166*166 int64]` … describe this correctly, and **both directions of the check** are exercised at `.../CostModelsSpec.hs:76-80`."
- **Truth**: `underspecifiedCostModelProp` generates `count <- choose (0, validCount - 1)` (`CostModelsSpec.hs:88`) — strictly **shorter** lists only. `validCostModelProp` generates exactly `costModelInitParamCount` (`:60`). `unknownCostModelProp` uses an unknown *language*, not a long list. Nothing in the file generates a cost model **longer** than the expected count for a known language. `:76-80` is only the pre-Conway failure branch of the short case.
- **Artefacts**: CDDL `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/cddl/data/alonzo.cddl:300`; code `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/CostModelsSpec.hs:85-89` (the generator) and `:327-334` of `CostModels.hs` (the `/=` check, which is genuinely two-sided).
- **Replacement**: `… describe this correctly. The `/=` check is two-sided (`CostModels.hs:327`), but only the **short** side is exercised in-tree: `underspecifiedCostModelProp` draws `count <- choose (0, validCount - 1)` (`.../CostModelsSpec.hs:86-89`) and asserts the pre-Conway failure at `:76-80`. **No in-tree property submits a cost-model list longer than the expected count for a known language** — build that vector yourself.`

### C4 — `CDL-22`: the test vector is an `Address` body, not an `Address'`

- **Claim**: "an `Address'` payload `83 <addressid> a0 01` — `[addressid, {}, 1]`"
- **Truth**: `Address'` is `(AddrType, AddrSpendingData, Attributes AddrAttributes)` — **`addrtype` first**, and it carries the full spending data, not a hash. It is the hash pre-image and never appears on the wire in a transaction. The bytes shown are the **tag-24 body of an `Address`**: `(AddressHash Address', Attributes AddrAttributes, AddrType)`, which is what `decodeCrcProtected` reads and what `byron.cddl:56` describes. The bytes and the verdict are right; only the type name is wrong.
- **Artefacts**: CDDL `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:56`; code `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:119-120` (`Address'`) and `:172-179` (`Address`, via `decodeCrcProtected`).
- **Replacement**: `the tag-24 body of an `Address` — `83 <addressid> a0 01` = `[addressid, {}, 1]`, i.e. `(addrRoot, attributes, addrType)`. (Note this is **not** an `Address'`, whose triple is `(addrtype, spendingdata, attributes)` and which is only ever hashed, never transmitted.) To exercise it end to end, wrap it in `#6.24` and append the CRC32 of those payload bytes.`
- **Secondary**: the AddrType instance citation `AddrSpendingData.hs:108-112` should be `:108-113` — the quoted `tag -> cborError …` line is `:113`.

### C5 — `CDL-23`: the tag-24 length header in the test vector is wrong

- **Claim**: "`8200d8184b8258200000…0000 1a00010000` — a `txin` whose inner index is `65536`"
- **Truth**: `d818 4b` declares an **11-byte** nested byte string. The payload shown (`82` + `5820` + 32 bytes + `1a00010000`) is **40 bytes**, so the header must be `d818 5828`. As written the vector fails at the byte-string length, not at the `Word16` bound, so it does not test what it claims.
- **Artefacts**: CDDL `.../cddl-spec/byron.cddl:60`; code `.../src/Cardano/Chain/UTxO/Tx.hs:143,172-177`.
- **Replacement**: `8200d8185828825820<32 zero bytes>1a00010000` — a `txin` whose inner index is `65536`.`

### C6 — `CDL-24`: **both** test-vector constants are wrong

- **Claim**: "a `txout` of `82 <address> 1b 00a1887c9e6cd200` (45 000 000 000 000 001) … `1b 00a1887c9e6cd000` (exactly 45e15) must be **accepted**"
- **Truth**: `0x00a1887c9e6cd200` = **45 467 540 065 669 632** and `0x00a1887c9e6cd000` = **45 467 540 065 669 120**. Both are ~467 trillion **above** `maxLovelaceVal`, so the vector's "must be accepted" case would in fact be **rejected**. `45e15` = `0x009FDF42F6E48000`.
- **Artefacts**: CDDL `.../cddl-spec/byron.cddl:61`; code `.../src/Cardano/Chain/Common/Lovelace.hs:179-186` (`maxLovelaceVal = 45e15`, `mkLovelace c | c <= maxLovelaceVal`).
- **Replacement**: `a `txout` of `82 <address> 1b 009fdf42f6e48001` (45 000 000 000 000 001). CDDL: **valid**. Haskell: **reject** (`DecoderErrorCustom "Lovelace"`). Required verdict: **reject**; `1b 009fdf42f6e48000` (exactly 45e15) must be **accepted**.`

### C7 — `CDL-27`: direction is `CODE-LAXER + CODE-STRICTER`

- See *Wrong direction*. Replace the `- **Direction**: CODE-LAXER` line with `- **Direction**: CODE-LAXER + CODE-STRICTER`, and add to the Behaviour paragraph: `The definite-length requirement is the mirror half: CDDL `[* ssccert]` is framing-agnostic, `dropSet`'s `decodeListLen` is not.` Update the summary tables (`CODE-LAXER` count 11→10, `Both directions` 4→5).

### C8 — `CDL-28`: direction is `CODE-STRICTER + CODE-LAXER`, not `CDDL-SILENT`

- See *Wrong direction*. Replace `- **Direction**: CDDL-SILENT` with `- **Direction**: CODE-STRICTER + CODE-LAXER`. Update the summary tables (`CDDL-SILENT` 15→14, `Both directions` → +1).

### C9 — `CDL-30`: the `Address` body is **not** read with `decodeListLenCanonical`

- **Claim**: "The inner payload is additionally read with `decodeListLenCanonical`, and it must be *fully* consumed (`decodeFull' byronProtVer body`)."
- **Truth**: `decodeCrcProtected` decodes the body at type `(AddressHash Address', Attributes AddrAttributes, AddrType)`. That 3-tuple's `DecCBOR` is `decodeTuple 3` (`DecCBOR.hs:307-312`), and at `byronProtVer` `decodeTuple` is `decodeListLenOf n *> body` (`DecCBOR.hs:289-295`) — **permissive**. The outer 2-element array uses `enforceSize … 2` → `decodeListLen` (`Decoder.hs:1353-1355`), also permissive. `decodeListLenCanonical` appears only in `DecCBOR Address'` (`Address.hs:134-138`) and `DecCBOR AddrSpendingData` (`AddrSpendingData.hs:75`) — the **hash pre-image**, which is never on the wire in a transaction output. The only canonicity reachable from a wire `Address` is on `AddrType` (`decodeWord8Canonical`) and the attribute values (`decodeWord32Canonical` / `decodeBytesCanonical`). The full-consumption half of the claim **is** correct.
- **Contradiction**: this directly conflicts with **`BND-02`** in `18-decoder-boundaries.md`, which states "the body 3-tuple uses `decodeTuple 3` → `decodeListLenOf 3`, **permissive**" and names "assuming the canonicity rule applies to the *whole* Byron address, and so rejecting the (legal) non-minimal outer array header" as the trap. I verified the code myself: **`BND-02` is right and `CDL-30` is wrong.**
- **Artefacts**: CDDL `.../cddl-spec/byron.cddl:56`; code `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:289-295` and `:307-312`.
- **Replacement**: `The inner payload must be *fully* consumed (`decodeFull' byronProtVer body`), but its list headers are **not** canonicity-checked: the 3-tuple goes through `decodeTuple 3` → `decodeListLenOf 3` (`DecCBOR.hs:289-295,307-312`) and the outer 2-array through `enforceSize` → `decodeListLen`, so a non-minimal `9803`/`9802` header is accepted. Canonicity inside a wire `Address` is confined to `AddrType` and the attribute values — see **BND-02**. (`decodeListLenCanonical` at `Address.hs:136` governs `Address'`, the hash pre-image, which is never transmitted.)`

### C10 — `CDL-32`: `voting_procedures` is at `conway.cddl:627`, not `:539`

- **Claim**: Evidence cites "`eras/conway/impl/cddl/data/conway.cddl:539` — `voting_procedures = {+ voter => {+ gov_action_id => voting_procedure}}`", and the test vector repeats "`conway.cddl:539`: **invalid**".
- **Truth**: `conway.cddl:539` is `drep_update_cert = (18, drep_credential, anchor/ nil)`. `voting_procedures` is at **`:627`**. (`withdrawals` is at `:541`, `mint` at `:545`.)
- **Artefacts**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:627`; decoder `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:439-447`.
- **Replacement**: both occurrences of `conway.cddl:539` → `conway.cddl:627`.

### C11 — `CDL-34`: the test vector's byte-string length is one short

- **Claim**: "a `withdrawals` key of `581de0<28 bytes>00` — a 30-byte reward account with one trailing zero"
- **Truth**: `58 1d` declares **29** bytes. `e0` + 28 bytes is exactly 29, i.e. a **valid** account address; the `00` then sits outside the CBOR item entirely. A 30-byte value needs `58 1e`. `BND-20` in `18-decoder-boundaries.md` has this right (`581ee1 ++ H28 ++ 00 → REJECTED, "Left over bytes: 1"`), so the two files currently disagree on the bytes while agreeing on the verdict.
- **Artefacts**: CDDL `.../eras/shelley/impl/cddl/data/shelley.cddl:178`; code `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:952` (`ensureBufIsConsumed "AccountAddress" buf`).
- **Replacement**: `a `withdrawals` key of `581ee0<28 bytes>00` — a 30-byte reward account with one trailing zero.`
- **Secondary**: the citation `Address.hs:930-931,946-953` should be `:929-931,941-953` — `headerIsAccountAddress`'s signature is `:929` and the quoted `unless` is `:945`.

### C12 — `CDL-39`: the lenient-address downgrade is **Babbage-only**

- **Claim**: "The `TxOut` variant additionally passes `fromCborBackwardsBothAddr` **unconditionally** … (mirrored at `.../Alonzo/TxOut.hs:415-422`)", under `Applies to: Alonzo..Dijkstra for TxOut`.
- **Truth**: `BabbageTxOut`'s `decShareCBOR` falls back to `decodeBabbageTxOut fromCborBackwardsBothAddr` (`Babbage/TxOut.hs:530`) — lenient. `AlonzoTxOut`'s falls back to plain `decCBOR` (`Alonzo/TxOut.hs:422`), whose `DecCBOR (AlonzoTxOut era)` instance uses `fromCborBothAddr` (`Alonzo/TxOut.hs:390,404,408`) — the **version-gated** decoder, identical to the wire path. Alonzo mirrors only the MemPack peek, not the leniency.
- **Artefacts**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxOut.hs:390-422`; `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:525-530`.
- **Replacement**: `The **Babbage** `TxOut` variant additionally passes `fromCborBackwardsBothAddr` unconditionally, i.e. the *lenient* address decoder, so an address with trailing garbage that CDL-34/**CBOR-38** rejects inside a Babbage transaction is accepted when the same output is read back from state. The **Alonzo** variant mirrors only the MemPack peek: its non-bytestring branch is plain `decCBOR`, which uses the version-gated `fromCborBothAddr` (`.../Alonzo/TxOut.hs:390,404,408,415-422`). Conway and Dijkstra reuse `BabbageTxOut`, so the downgrade applies from Babbage on.`

### C13 — `CDL-40`: the nesting arithmetic and the test vector are inconsistent

- **Claim**: "`9f 9f 9f … ff ff ff` nested 100 000 deep, wrapped in a `#6.24` datum. Required verdict: **accept** (it is legal) … The realistic ceiling is `maxTxSize`, currently 16 384 bytes, which still permits ~16 000 levels of nesting."
- **Truth**: three problems. (1) 100 000 levels of `9f`/`ff` costs 200 000 bytes — over 12× `maxTxSize` — so the vector cannot occur in a legal transaction; the finding's own ceiling note contradicts it. (2) The indefinite form costs **2** bytes per level, so 16 384 bytes buys ~8 190 levels, not ~16 000. The ~16 000 figure only holds for the **definite** one-element form `81 81 81 … 00`, which costs 1 byte per level. (3) This contradicts **`BND-25`** in `18-decoder-boundaries.md`, which computes "roughly 8,000 levels fit" for the same `9f`/`ff` construction and offers a usable regression pair (`9f`×1000 and `9f`×8191).
- **Artefacts**: CDDL `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:208-213`; code `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:220-223`.
- **Replacement**: `**Test vector**: two forms, both wrapped in a `#6.24` datum. Indefinite: `9f` × N ++ `00` ++ `ff` × N costs 2 bytes per level, so `maxTxSize` = 16 384 admits N ≈ 8 190 (cf. **BND-25**). Definite one-element arrays: `81` × N ++ `00` costs 1 byte per level, so N ≈ 16 380. Required verdict for both: **accept**, without exhausting the stack. Use N = 1 000 and N at the size ceiling as a regression pair — an implementation that accepts the first and throws `StackOverflowError` on the second is non-conformant.`

---

## Refutations

Two claims are false as written; both are sub-claims of otherwise-sound findings, so no whole finding
is refuted.

### R1 — `CDL-30`: "The inner payload is additionally read with `decodeListLenCanonical`"

**Proof.** `decodeCrcProtected` ends `toCborError $ decodeFull' byronProtVer body`
(`/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/CBOR.hs:140`).
For `DecCBOR Address` the target type is the triple `(AddressHash Address', Attributes AddrAttributes, AddrType)`
(`.../Chain/Common/Address.hs:172-179`). Its instance is

```haskell
-- libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:307-312
instance (DecCBOR a, DecCBOR b, DecCBOR c) => DecCBOR (a, b, c) where
  decCBOR = decodeTuple 3 $ do …
```

and

```haskell
-- libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:289-295
decodeTuple n body =
  ifDecoderVersionAtLeast
    (natVersion @12)
    (decodeRecordNamed "Tuple" (const n) body)
    (decodeListLenOf n *> body)          -- byronProtVer = 1 takes this branch
```

`decodeListLenOf` wraps cborg's `decodeListLen`, which accepts any well-formed list head including a
non-minimal one. The only `decodeListLenCanonical` in the Byron address path is in
`instance DecCBOR Address'` (`.../Chain/Common/Address.hs:134-138`), and `Address'` is the *hash
pre-image* — `newtype Address' = Address' { unAddress' :: (AddrType, AddrSpendingData, Attributes AddrAttributes) }`
(`:119-120`) — which is constructed locally for hashing and never appears on the wire. Corroborated
independently by **`BND-02`**.

### R2 — `CDL-15`: "both directions of the check are exercised at `CostModelsSpec.hs:76-80`"

**Proof.** The only in-tree generator for a wrong-length cost model is

```haskell
-- eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/CostModelsSpec.hs:86-89
    genUnderspecifiedCostModelEnc lang = do
      let validCount = costModelInitParamCount lang
      count <- choose (0, validCount - 1)
      genCostModelEncForLanguage lang count
```

`choose (0, validCount - 1)` cannot produce a list longer than the expected count. The other two
properties in the file, `validCostModelProp` (`:44-60`) and `unknownCostModelProp` (`:91-120`), use
the exact count and an unknown language respectively. The `/=` in the decoder
(`.../Plutus/CostModels.hs:327`) is two-sided, but the **over-length** side has no in-tree coverage.

---

## Citation provenance

**Every `file:line` in the file that points at the pinned ledger tree was read.** All of them resolve
to a real line; the discrepancies are the four ranges listed under *Corrections* (C1, C2, C10, C11)
plus these minor ones, which I did **not** raise to Corrections because the cited range still
overlaps the intended text:

| Id | Cited | Actual | Note |
|---|---|---|---|
| CDL-08 | `BaseTypes.hs:424-426` for `boundRational` enforcing `numerator <= denominator` | that is the **PV-12** call site only; the PV 2–11 call site is `:400-402`, and the predicate itself is `fromRationalBoundedRatio` at `:365-379` | the claim is version-independent, so cite both call sites or the predicate |
| CDL-13 | `StakePool.hs:672-678` (encoder) | `:670-688` covers the whole helper | fine |
| CDL-16 | `CostModels.hs:430-437` | `addRawCostModel` is `:429-438`; the quoted `Right cm -> …` is `:438` | one line short |
| CDL-22 | `AddrSpendingData.hs:108-112` | the quoted block is `:108-113` | one line short |
| CDL-24 | `Lovelace.hs:179-184` | `maxLovelaceVal` `:179-180`, `mkLovelace` `:184-187` | end of range short |
| CDL-15 | `CostModels.hs:324-331` for the exact-length check | the check is `:325-334` | partial overlap |
| CDL-22, CDL-30 | "5 `Address` variants" in `.../golden/cbor/common/` | there are **6**: `Address`, `Address0`..`Address4` | count off by one |
| Orientation | `Cuddle.hs:133-186`, `:200-255`, `:107-131` | the functions start at `:147`/`:175`, `:245`, `:120` | ranges start early but contain the functions |

**Every "Existing golden data" path was checked and exists**, including
`eras/alonzo/test-suite/golden/block.cbor`, all seven `eras/*/impl/golden/tx.cbor`,
`eras/alonzo/impl/golden/translations.cbor`, `libs/cardano-ledger-api/golden/{conway,dijkstra}/cbor/`,
`eras/alonzo/test-suite/golden/mainnet-alonzo-genesis.json`, and the Byron `golden/cbor/*`
directories. The counts are right too: 100 Byron CBOR goldens, 4 under `mempoolpayload/`, 18 under
`ssc/`.

**The `plutus-core` caveat is applied consistently within this file.** `CDL-35` and `CDL-40` are the
only two findings that reach into `plutus-core`, and both cite by symbol and both carry the
"not vendored" note; `CDL-40` additionally carries the ⚠ marker on its depth-counter sub-claim. **No
other finding cites a line it could not have read.**

Three things remain **UNVERIFIABLE on this machine**:

1. **`CDL-35`** — the exact text `unless (BS.length b <= 64) $ fail "ByteString exceeds 64 bytes"` in
   `PlutusCore.Data`'s `decodeBoundedBytes`/`decodeBoundedBytesIndefLen`, at the version the build
   resolves (`plutus-ledger-api >=1.67`, `cardano-ledger-core.cabal:143`). A `plutus` checkout exists
   at `/Users/angerman/Projects/iohk/plutus` (`d42f3e6897`), but I did not confirm it is the resolved
   revision, and the file's own instruction is not to cite it by line. **The behaviour is
   independently pinned by `CBOR-92`/`CBOR-93`.**
2. **`CDL-40`** — whether the resolved `plutus-core` carries a depth counter. The file already flags
   this. Note that `BND-25` in `18-decoder-boundaries.md` establishes the absence for *cborg* and the
   *ledger*, not for `plutus-core`'s `Data` decoder, so it does not close the gap.
3. **`CDL-15` part 2** — that a **zero-length** cost model for a known language builds a valid
   `CostModel` at PV 9+ depends on `plutus`'s `mkEvaluationContext` accepting a short parameter list
   (`CostModels.hs:270-292`). The in-tree property asserts it (`CostModelsSpec.hs:83-84`, with
   `count` drawn from `[0, validCount-1]`), which is strong indirect evidence, but I could not
   evaluate `mkEvaluationContext` itself.

Two further sub-claims are outside this file's remit and were not re-derived:
**`CDL-16`**'s "`queryCurrentPParams` reports the two buckets separately" (I confirmed
`costModelsValid`/`costModelsUnknown` and `updateCostModels` exist at `CostModels.hs:386-396`, not the
query wiring), and **`CDL-18`**'s factor-of-8 min-UTxO consequence, which belongs to
`02-fees-value-arithmetic.md`.

---

## Cross-file contradictions

Reported, not edited, per instructions.

| This file | Other file | Conflict | Who is right |
|---|---|---|---|
| **CDL-30** | **BND-02** (`18-decoder-boundaries.md`) | `CDL-30`: "The inner payload is additionally read with `decodeListLenCanonical`." `BND-02`: "the body 3-tuple uses `decodeTuple 3` → `decodeListLenOf 3`, **permissive**", and calls the canonical reading a trap. | **`BND-02`.** Verified at `DecCBOR.hs:289-295,307-312`. See R1. |
| **CDL-34** | **BND-20** (`18`) | `CDL-34`'s vector is `581de0<28 bytes>00`; `BND-20`'s is `581ee1 ++ H28 ++ 00`. `581d` = 29 bytes, so `CDL-34`'s hex does not encode the 30-byte value its prose describes. | **`BND-20`.** See C11. |
| **CDL-40** | **BND-25** (`18`) | `CDL-40`: `maxTxSize` "still permits ~16 000 levels" of `9f…ff` nesting. `BND-25`: "roughly 8,000 levels fit". | **`BND-25`** for the indefinite form (2 bytes/level). `CDL-40`'s figure is only right for definite one-element arrays. See C13. |
| **CDL-35** | **CBOR-93** (`01-cbor-serialisation.md`) | `CDL-35` says of `plutus-core`: "Cite it by symbol, **never** by line". `CBOR-93` cites `/Users/angerman/Projects/iohk/plutus/plutus-core/plutus-core/src/PlutusCore/Data.hs:87-96,98-142,145-166,168-177,193-198,201-205`. | Policy conflict, not a factual one. `CBOR-93` caveats it ("supporting source outside the pinned ground-truth set… Pin the exact `plutus` revision"). One of the two files should adopt the other's rule; I recommend `CDL-35`'s, since the resolved version is `>=1.67` and the checkout is not pinned. |

No factual contradiction was found between `CDL-04`/`BND-10`, `CDL-05`/`BND-22`, `CDL-06`/`BND-33`,
`CDL-07`/`BND-09`, `CDL-13`/`BND-27`/`CBOR-83`, `CDL-03`/`CBOR-11`, `CDL-09`/`CBOR-35`,
`CDL-33`/`CBOR-60`, `CDL-38`/`CBOR-27`/`CBOR-80`, or `CDL-36`/`CBOR-33`. `CDL-04` is independently
confirmed three times over (here, `BND-10`, and the adversarial sweep's `ADV-L-03`).

---

## Gaps

Disagreements or traps in the same axis that this file does not carry.

### G1 — Dijkstra `guards` in key-hash form re-encodes as credentials, changing the transaction id

`dijkstra.cddl:643` offers two shapes: `nonempty_set<addr_keyhash>` (bare 28-byte strings) and
`nonempty_oset<credential>` (2-element arrays). The decoder collapses **both** into
`OSet (Credential Guard)`, wrapping the key-hash form in `KeyHashObj`
(`.../Dijkstra/TxBody.hs:1437`, `Just False -> KeyHashObj <$> decCBOR`). The encoder is
`Omit null (Key 14 (To dtbrGuards))` (`.../Dijkstra/TxBody.hs:497`) over `EncCBOR (OSet a)`
(`Data/OSet/Strict.hs:112-113`), which emits **tag 258 plus a credential array per element**.

So `14: [h'<28 bytes>']` decodes fine and re-encodes as `14: d9 0102 81 82 00 h'<28 bytes>'` — a
different byte string, a different `TxBody` hash, a different transaction id. That is exactly the
class of finding `CDL-13` and `CDL-38` document for other fields, and it is missing here. `CDL-06`
covers the *emptiness* of key 14 and `CDL-10` mentions "the credential form of `guards`", but neither
states the normalisation. `BND-33` in `18` records "the FIRST element fixes the element type" but not
the re-encode asymmetry either. **Severity: CONSENSUS-CRITICAL on the construction path.**

### G2 — `bootstrap_witness`'s `chain_code` is `bytes` in every CDDL and exactly 32 bytes from PV 12

`shelley.cddl:288-293` and `conway.cddl:775-780` both write `chain_code : bytes` with **no** `.size`.
The decoder is unbounded below PV 12 and enforces 32 bytes from PV 12:

```haskell
-- libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs:79-84
instance DecCBOR ChainCode where
  decCBOR = do
    chainCode <- decCBOR
    whenDecoderVersionAtLeast (natVersion @12) $ do
      unless (BA.sizeofByteArray chainCode == 32) $ …
```

This is a clean CODE-STRICTER-at-PV-12 case and, better, an instance of the file's own thesis that
"anything that varies with the protocol version inside a single era's grammar" is invisible — the
Dijkstra CDDL says `bytes` while the Dijkstra decoder says 32. It is covered by `BND-45` in `18`, so
a cross-reference would do.

### G3 — the summary's "narrower in seven places" list contains at least two exact matches

`## How much of the CDDL can a reimplementer trust?` claims: "in seven places the decoder is narrower
(Byron's `Lovelace`, `LovelacePortion`, `TxIn` index; Dijkstra's `positive_interval` epsilon;
`ex_units`; `MultiAsset`'s compact bound; `AssetName`)". Two of those seven are exact matches, not
narrowings:

- **`AssetName`**: `asset_name = bytes .size (0 .. 32)` (`conway.cddl:52`, and identically in
  `mary:133`, `alonzo:143`, `babbage:150`, `dijkstra:208`) versus
  `instance DecCBOR AssetName` (`.../Mary/Value.hs:126-135`), which rejects `> 32` and accepts
  everything from 0 to 32. **Identical languages.**
- **`ex_units`**: `ex_units = [mem : 0 .. max_int64, steps : 0 .. max_int64]`
  (`alonzo:311`, `babbage:518`, `conway:714`, `dijkstra:755`) versus `decNat`
  (`.../Plutus/ExUnits.hs:217-226`), which is `decCBOR :: Word64` followed by
  `when (x > maxBound :: Int64) …`. **Identical languages** — this is also `BND-28`'s reading.

Replace those two with the genuine narrowings this review turned up: `ChainCode` at PV 12 (G2) and
the `Datum`/`AccountAddress` full-consumption rules. Count becomes five verified narrowings, or seven
with the two substitutions.

### G4 — `CDL-06` should carry the element-type-fixing behaviour

`decodeGuards` reads the first element's token type into an `STRef` and forces every later element
through the same branch (`.../Dijkstra/TxBody.hs:1426-1437`). The CDDL's `A / B` alternation is
per-list too, so the accept/reject verdict happens to agree — but the *error* for a mixed list
depends on which type came first, and an implementation that retries per element accepts mixed lists
the node rejects. `BND-33` has it; `CDL-06` does not.

### G5 — Byron `TxAux` and the transaction-list framing inside a block are undescribed

`CDL-29` covers `[+ txin]`, `[+ txout]`, `txPayload`, `dlgPayload`, `votes` and the witness `Vector`.
It does not cover `TxAux` itself (`enforceSize "TxAux" 2` → `decodeListLen`, `.../UTxO/TxAux.hs:111`,
definite-only) sitting **inside** an indefinite `txPayload` list — an implementer choosing framing per
container needs the whole map, and `byron.cddl:197` renders the pair as `[tx, [* twit]]` with no
hint that the outer list is indefinite-only while the pair is definite-only.

---

## What I would not change

For the record, these looked suspicious on a first pass and survived checking:

- `CDL-04`'s claim that `30([-1, -2])` decodes to exactly `1/2`. It does, but only because
  `fromRationalBoundedRatio` range-checks the **reduced** numerator and denominator
  (`BaseTypes.hs:365-379`), by which point `%` has normalised the sign. `30([-1, 2])` would be
  rejected. The finding's chosen example is the right one; adding a sentence pointing at `BND-11`
  would make it safer to build a test from.
- `CDL-09`'s arithmetic: `44 × 1489 + 28 = 65 544 > 65 535` and `44 × 1488 + 28 = 65 500`. Both exact.
- `CDL-17`'s `0x8ac7230489e80000 = 10^19`. Exact, and `10^19 < 2^64 - 1`, so the boundary vector is
  representable.
- `CDL-01`'s error text `"Unsupported version value: 14. Expected value in bounds: [0, 13]"` is
  byte-exact against `mkVersion32` (`Version.hs:112-126`).
- `CDL-02`'s `83031a8000000080` = `[3, 2147483648, []]`. `0x80000000` = 2 147 483 648. Exact.
- The whole orientation section, including `noTwiddle` coverage, the two `decodeProtVer` call sites,
  and all thirteen `xdescribe` line numbers (Shelley `:47,54,59,65,68,71,75`; Conway
  `:66,97,106,119,129,134`) with their verbatim labels and the types they suppress.
