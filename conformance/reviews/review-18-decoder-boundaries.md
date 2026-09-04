# Review — `catalogue/18-decoder-boundaries.md` (BND-01 … BND-47)

Adversarial first review. Every hex string in the file was decoded with
`conformance/tools/cbor_inspect.py`; every cited `file:line` was opened in
`/Users/angerman/Projects/iohk/cardano-ledger` at `a8202cd7f36e7be1029a581c21c75ed85ecabc55`;
every version gate was read from its `ifDecoderVersionAtLeast`/`whenDecoderVersionAtLeast`.

Repositories searched, and to what depth:

| Repository | Path | What was read |
|---|---|---|
| cardano-ledger | `/Users/angerman/Projects/iohk/cardano-ledger` @ `a8202cd7f36e` | all cited files, plus repo-wide greps over `eras/` and `libs/` |
| cardano-base (working copy) | `/Users/angerman/Projects/iohk/cardano-base` @ `5d20803c1354` | `cardano-slotting` 0.2.0.0 only |
| cardano-base (**pinned source**, newly located) | `/nix/store/yzqj6sgyalax2cph19cz05nzmw5jv7s1-source-repository-package/` | `cardano-slotting` **0.2.1.0**, `cardano-binary`, `cardano-crypto-class`, `cardano-base/src/Cardano/Base/Typeable.hs` |
| cborg 0.2.10.0 | `/nix/store/gvzkyn181zfnyzi63c8yfrak4x54w6cw-cborg-0.2.10.0-doc/…/Codec.CBOR.Read.html` | re-rendered to text (12 040 lines, matching the file's 12 039) and grepped |
| plutus-core | `…/cardano-ledger/dist-newstyle/src/plutus-3b55de0732f6b166/…/PlutusCore/Data.hs` | read in full — **but see UNVERIFIABLE: this copy is dated 2022-11-08** |

---

## Verdict summary

| Verdict | Count | Ids |
|---|---|---|
| **Total** | 47 | BND-01 … BND-47 |
| **CONFIRMED** | 33 | BND-02, 06, 07, 08, 09, 10, 13, 15, 16, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 36, 37, 38, 39, 40, 41, 43, 45 |
| **CORRECTED** | 14 | BND-01, 03, 04, 05, 11, 12, 14, 17, 34, 35, 42, 44, 46, 47 |
| **REFUTED** | 0 (whole findings) — 7 *sub-claims* refuted, listed below | within BND-01, 03, 04, 05, 14, 17, 42, 47 |
| **UNVERIFIABLE** | 0 (whole findings) — 2 provenance items | BND-36/37/38 (plutus copy age); BND-25 (scope of the absence grep) |

Hex pairs that carry a **wrong verdict**: **10** of the 168 distinct byte strings decoded.
Two of them (`BND-47`) are wrong at *every* protocol version — they name the wrong
protocol-parameter key. The other eight are the set-tag family in BND-03/04/05.
Every other hex string in the file is well-formed and decodes exactly as claimed.

The two items the review brief said were flagged unverified — `packByteString`'s 32-byte
check and the exhaustiveness of "no `OSet` decode path sorts" — **do not appear anywhere in
this file**, nor anywhere under `conformance/catalogue/` (`grep -rn packByteString
conformance/catalogue/` → no match). The only self-flagged item in this file is the
cardano-slotting 0.2.1.0 provenance caveat at lines 2317-2321 / 2327-2330, and that one is
now **settled** (see BND-47).

---

## Hex verification

Legend: **A** = the finding says ACCEPTED, **R** = REJECTED. "Agree" means the decode is
well-formed, has the claimed shape, and the claimed verdict survives source inspection.
`H28` = 28 zero bytes, `H32` = 32 zero bytes.

| Id | Hex | Decodes to | Claim | Agree? |
|---|---|---|---|---|
| BND-01 | `825820`+H32+`00` | array(2) def [bytes32, uint 0] | A `TxIn` | ✅ |
| BND-01 | `825820`+H32+`1a00000000` | array(2) def [bytes32, uint 0 in 5-byte head] | A, same `TxIn` | ✅ |
| BND-01 | `9802`+`5820`+H32+`00` | array(2) **1-byte-length head**, same contents | A, same `TxIn` | ✅ |
| BND-02 | `82d8185821 83581caa53…a000 1a32dc988e` | array(2) [tag24(bytes33), uint 853317774 = 0x32dc988e] | A (golden verbatim) | ✅ byte-for-byte equal to `golden/cbor/common/Address1`; CRC32 of the 33 body bytes recomputed = **0x32dc988e** |
| BND-02 | `9802d818…` (same, 1-byte outer head) | array(2) 1-byte head, tag24 at @2 | A | ✅ |
| BND-02 | `82d8185822 83581caa53…a01800 1a5a2b056b` | array(2) [tag24(bytes**34**), uint 1512768875 = 0x5a2b056b] | R `"non-canonical word8"` | ✅ CRC32 of the 34 body bytes recomputed = **0x5a2b056b**; inner tail is `1800` (non-minimal `AddrType`) |
| BND-03 | `d9010281581c`+H28 | tag(258) array(1) [bytes28] | A **"at every PV"** | ❌ **rejected at PV 2–8** — `decodeSet`'s middle branch is `Set.fromList <$> decodeCollection decodeListLenOrIndef` (Decoder.hs:943-951), no `allowTag` |
| BND-03 | `d9010282581c`+H28+`59001c`+H28 | tag(258) array(2) [bytes28, bytes28 with 2-byte length head] | R from PV 9 / A at PV 5–8 | ❌ the PV 5–8 half; PV 9+ half ✅ |
| BND-03 | `d9010282581c`+H28+`581c`+…`ff` | tag(258) array(2), two *distinct* 28-byte strings | A "at every PV" | ❌ same tag problem at PV 2–8 |
| BND-04 | `a4 00 IN 01 80 02 00 03 00`, `IN=d9010281825820`+H32+`00` | map(4) keys [0,1,2,3] | A as a **Shelley** body | ❌ Shelley decodes at PV 2; the tag-258 input set is rejected |
| BND-04 | `a5 00 IN 1800 IN 01 80 02 00 03 00` | map(5) keys [0,**0**,1,2,3]; second key is uint 0 in a 2-byte head | R duplicate key | ❌ same; and the PV-12 error label (below) |
| BND-04 | `a5 00 IN 01 80 02 00 03 00 1863 00` | map(5) keys [0,1,2,3,**99**] | R unknown key | ❌ same |
| BND-05 | `d9010282 01 02` | tag(258) array(2) [1,2] | A **PV 2–13** | ❌ A only PV 9–13 |
| BND-05 | `d9010282 02 01` | tag(258) array(2) [2,1] | A PV 2–13, R at PV 0/1 | ❌ A only PV 9–13; the PV 0/1 rejection ✅ |
| BND-06 | `d9010281581c`+H28 | tag(258) array(1) | A | ✅ |
| BND-06 | `db0000000000000102 81581c`+H28 | tag(258) via an 8-byte tag head, array(1) | A | ✅ `TypeTag64 → decodeTag64` (Plain.hs:186-192) |
| BND-06 | `d9010381581c`+H28 | tag(**259**) array(1) | R `"Expecteg tag 258 but got tag 259"` | ✅ typo verified at Decoder.hs:1338-1344 |
| BND-07 | `9b7fffffffffffffff` | array header, len 2^63−1, no elements | header A, then "end of input" | ✅ (bare header; inspector correctly reports truncation) |
| BND-07 | `9b8000000000000000` | array header, len 2^63 | R at the header | ✅ `word64ToInt … Nothing → DecodeFailure`, cborg 9789-9795 |
| BND-07 | `9bffffffffffffffff` | array header, len 2^64−1 | R | ✅ |
| BND-08 | `1bffffffffffffffff` | uint 18446744073709551615 | A `Coin` | ✅ |
| BND-08 | `c249010000000000000000` | tag(2) bytes[9] `010000000000000000` = 2^64 | R | ✅ `Plain.decodeWord64` (Coin.hs:108-110) |
| BND-08 | `20` | nint −1 | R | ✅ |
| BND-08 | `1b0000000000000000` | uint 0, 9-byte head | A | ✅ |
| BND-09 | `8200a1`+CRED+`1bffffffffffffffff` | [0, {[0,bytes28] : uint 2^64−1}] | A `DeltaCoin` | ✅ |
| BND-09 | `8200a1`+CRED+`c249010000000000000000` | …: tag(2) bytes[9] | A `DeltaCoin 2^64` | ✅ `deriving newtype DecCBOR` off `Integer` (Coin.hs:115-119) |
| BND-09 | `8200a1`+CRED+`3903e7` | …: nint −1000 | A | ✅ |
| BND-09 | `8201c249010000000000000000` | [1, tag(2) bytes[9]] | R (`Coin` position) | ✅ `MIRTarget` non-map branch → `Coin` (TxCert.hs:347-353) |
| BND-10 | `d81e820203` | tag(30) [2, 3] | A at PV 2–13 | ✅ |
| BND-10 | `d81e822122` | tag(30) [**−2**, **−3**] | A PV 2–11, R PV 12 | ✅ |
| BND-10 | `d81e8202c249010000000000000000` | tag(30) [2, tag(2) 2^64] | A PV 2–11, R PV 12 | ✅ |
| BND-11 | `d81e8202c249010000000000000000` | tag(30) [2, 2^64] | A (reduces to 1/2^63) | ✅ |
| BND-11 | `d81e8201c249010000000000000000` | tag(30) [1, 2^64] | R | ✅ |
| BND-11 | `d81e82011bffffffffffffffff` | tag(30) [1, 2^64−1] | A as `UnitInterval` | ✅ (but see BND-42: **R** as a `PositiveUnitInterval`) |
| BND-12 | `825820`+H32+`00` | array(2) def | A | ✅ |
| BND-12 | `9f5820`+H32+`00ff` | array(?) **indefinite**, 2 items | A at PV 2 | ✅ `decodeListLikeT` (Decoder.hs:690-698) |
| BND-12 | `835820`+H32+`0000` | array(3) def | R `SizeMismatch "Record TxIn" **2 3**` | ❌ arguments swapped — it is `3 2`; see Corrections |
| BND-12 | `9f0102ff` | array(?) indefinite [1,2] | R at PV 11 as `ExUnits`, `"Excess terms in array"` | ✅ |
| BND-13 | `825820`+H32+`19ffff` | array(2) [bytes32, uint 65535] | A `TxIx 65535` | ✅ |
| BND-13 | `825820`+H32+`1a00010000` | …uint 65536 | R `"expected word16"` | ✅ |
| BND-13 | `825820`+H32+`1a00000000` | …uint 0, 5-byte head | A `TxIx 0` | ✅ |
| BND-14 | `01` / `190001` | uint 1 / uint 1 in a 3-byte head | A `Mainnet` | ✅ |
| BND-14 | `02` / `190100` | uint 2 / uint 256 | R `"Unknown network id"` / R `"expected word8"` | ✅ |
| BND-14 | `02` / `1802` | uint 2 / uint 2 in a 2-byte head | A `Abstain` | ✅ |
| BND-14 | `03` / `20` | uint 3 / nint −1 | R `"Failed to decode an Enum: 3"` / `… -1` | ✅ |
| BND-14 | `03` (as `Language`) at PV 12 | uint 3 | A `PlutusV4` | ✅ |
| BND-14 | `03` (as `Language`) at PV 11 | uint 3 | R `"PlutusV4 is not supported until Version 12…"` | ❌ **`instance DecCBOR Language = decodeEnumBounded`, no `guardPlutus`** (Language.hs:332-334) — accepted at every PV |
| BND-14 | `04` | uint 4 | R `"Failed to decode an Enum: 4"` | ✅ |
| BND-15 | `8301f6820c00` | [1, null, [12, 0]] | A in Conway | ✅ `ProtVerHigh ConwayEra = 11`, `succVersion` → 12 |
| BND-15 | `8301f6820d00` | [1, null, [13, 0]] | R in Conway, A in Dijkstra | ✅ `ProtVerHigh DijkstraEra = 12` |
| BND-15 | `8301f6820e00` | [1, null, [14, 0]] | R everywhere, `"Expected value in bounds: [0, 13]"` | ✅ `MaxVersion = 13` at Version.hs:63 |
| BND-16 | `7840`+`61`×64 | text(64) "aaaa…" | A at PV 8 | ✅ |
| BND-16 | `7841`+`61`×65 | text(65) | R at PV 8, A at PV 9 | ✅ `textDecCBOR 128 / 64` at BaseTypes.hs:679-686 |
| BND-16 | `61ff` | text(1) whose single byte is 0xFF | R `"invalid UTF8"` | ✅ cborg `T.decodeUtf8'` at rendered lines 2047/2073 |
| BND-17 | `a0` | map(0) definite | A as `AlonzoTxWits` / `PParamsUpdate` | ✅ (`[]` required-field lists at TxWits.hs:613-614, PParams.hs:266-267) |
| BND-17 | `bfff` | map(?) **indefinite**, empty | A | ✅ `getSparseBlockIndef` |
| BND-17 | `a0` as a Shelley `TxBody` | map(0) | R `"Missing required field(s): inputs: 0, …"` | ❌ wrong error text — see Corrections |
| BND-18 | `a3008001800200` | map(3) keys [0,1,2]: [], [], 0 | A by the decoder | ✅ keys 0/1 are plain `field … From` (Conway/TxBody.hs:190-191) |
| BND-18 | `a4 00 IN 01 80 02 00 04 80` | map(4) keys [0,1,2,**4**], key 4 → array(0) | R `"TxBody: 'Certificates' must be non-empty when supplied"` | ✅ message assembled at Conway/TxBody.hs:266-267 |
| BND-18 | `a4 00 IN 01 80 02 00 16 00` | map(4) keys [0,1,2,**22**], key 22 → uint 0 | R `"… 'Treasury Donation' must be non-zero …"` | ✅ |
| BND-19 | `80` / `8101` | array(0) / array(1)[1] | A `SNothing` / `SJust` | ✅ |
| BND-19 | `9fff` / `9f01ff` | indefinite array, 0 / 1 items | A | ✅ `decodeStrictMaybe = … decodeMaybeVarLen`, ungated (Decoder.hs:617-618) |
| BND-19 | `820102` | array(2)[1,2] | R `"too many elements in length-style…"` | ✅ |
| BND-19 | `9f0102ff` | indefinite array, 2 items | R `"too many elements in break-style…"` | ✅ |
| BND-20 | `581de1`+H28 / `581df0`+H28 | bytes[29] starting `e1` / `f0` | A | ✅ `header .&. 0b11101110 == 0b11100000` (Address.hs:930) |
| BND-20 | `581de2`+H28 | bytes[29] starting `e2` | R `"Invalid header for the account address"` | ✅ (`e2 & 0xEE = 0xE2 ≠ 0xE0`) |
| BND-20 | `581ce1`+27 zeros | bytes[**28**] | R `"Not enough bytes supplied: 27. Expected: 28"` | ✅ |
| BND-20 | `581ee1`+H28+`00` | bytes[**30**] | R `"Left over bytes: 1"` | ✅ `ensureBufIsConsumed` (Address.hs:686-691) |
| BND-21 | `a1`+RA+`00`, `RA=581de1`+H28 | map(1), key = definite bytes[29] | A every PV | ✅ |
| BND-21 | `a1`+RAI+`00`, `RAI=5f41e1581c`+H28+`ff` | map(1), key = **indefinite** bytes[29], chunks 1+28, same content | A at PV 12 | ✅ chunk concat at Decoder.hs:1593-1602 |
| BND-21 | `a2`+RA+`00`+RAI+`01` | map(2), the two keys decode to **identical** 29 bytes | R at PV 12, `"Final number of elements: 1 … count … 2"` | ✅ `decodeMapLikeEnforceNoDuplicatesInternal` (Decoder.hs:834-846) |
| BND-22 | `8200a1`+PID+`a14001` | [0, {bytes28: {"": 1}}] | A every PV | ✅ |
| BND-22 | `8200a0` | [0, map(0)] | A PV 4–11, R PV 12 | ✅ `decodeDijkstra = MultiAsset <$> decodeNonEmptyMap (…)` (Value.hs:340) |
| BND-22 | `8200a1`+PID+`a0` | [0, {bytes28: map(0)}] | A PV 4–8, R PV 9+ | ✅ `decodeConway` wraps only the inner map (Value.hs:339) |
| BND-22 | `8200a1`+PID+`a14000` | [0, {bytes28: {"": 0}}] | A PV 4–8, R PV 9+ `"MultiAsset cannot contain zeros"` | ✅ |
| BND-23 | `40` / `5820`+H32 / `5821`+H32+`00` | bytes[0] / bytes[32] / bytes[33] | A / A / R `"asset name exceeds 32 bytes:"` | ✅ Value.hs:126-135 |
| BND-23 | `5f 50 …16B… 51 …17B… ff` | **indefinite** bytes[33] | R, same message, at PV 12 | ✅ (the file gives this as a sketch, not a literal string — see Gaps) |
| BND-24 | `4401020304` | bytes[4] `01020304` | A, IPv4 4.3.2.1 | ✅ `getWord32le` → 0x04030201 |
| BND-24 | `43010203` | bytes[3] | R `DecoderErrorCustom "decodeIPv4" …` | ✅ |
| BND-24 | `450102030405` | bytes[5] | R `DecoderErrorLeftover "decodeIPv4" "\x05"` | ✅ DecCBOR.hs:219-233 |
| BND-24 | `50`+16 bytes / `4f`+15 bytes | bytes[16] / bytes[15] | A / R | ✅ |
| BND-25 | `9f`×1000 + `00` + `ff`×1000 | **2001 bytes**, nesting depth 1001, no trailing | A | ✅ byte count exact |
| BND-25 | `9f`×8191 + `00` + `ff`×8191 | **16383 bytes**, depth 8192 | A | ✅ byte count exact |
| BND-25 | `8201`+(`818201`)×1000+`80` | 3003 bytes, well-formed, depth 2002 | A | ✅ |
| BND-26 | `8102` / `811802` | array(1)[2] / array(1)[uint 2, 2-byte head] | A `DRepAlwaysAbstain` | ✅ |
| BND-26 | `8202f6` | array(2)[2, null] | R `SizeMismatch "Sum DRep" **1 2**` | ✅ **correct order** — `decodeRecordSum` passes (declared, wire) |
| BND-26 | `8104` | array(1)[4] | R `"DRep not a valid key: 4"` | ✅ `invalidKey` at the `DRep` type (Plain.hs:95-98) |
| BND-26 | `81c24104` | array(1)[tag(2) bytes[1] `04`] | R at the token | ✅ `decodeWord` on a tag |
| BND-27 | `89`+HEAD+TAIL | array(9), slot 3 = uint 0 | A, `sppBlsKey = SNothing` | ✅ |
| BND-27 | `8a`+HEAD+`f6`+TAIL | array(10), slot 3 = **null** | A, `SNothing` | ✅ `TypeNull → (1, SNothing)` (StakePool.hs:711-713) |
| BND-27 | `8a`+HEAD+TAIL+`00` | array(10), slot 3 = uint 0 | R `SizeMismatch "Record StakePoolParams" **10 9**` | ✅ **correct order** (wire 10, computed 9) |
| BND-28 | `821b7fffffffffffffff00` | array(2)[uint 2^63−1, 0] | A | ✅ |
| BND-28 | `821b800000000000000000` | array(2)[uint 2^63, 0] | R `"values must not exceed maxBound :: Int64"` | ✅ ExUnits.hs:208-229 |
| BND-28 | `822000` | array(2)[nint −1, 0] | R at the token | ✅ |
| BND-28 | `9f0102ff` | indefinite array | R PV 11 / A PV 12 | ✅ |
| BND-29 | `d9010280` | tag(258) array(0) | R (two distinct messages) | ✅ the vkey-witness path *does* `allowTag setTag` at every PV (TxWits.hs:618-624) — unlike BND-03/05 |
| BND-30 | `d81e820102` | tag(30)[1,2] | A `1 % 2` | ✅ |
| BND-30 | `820102` | array(2), **no tag** | R `"Expected tag"` | ✅ |
| BND-30 | `c249010000000000000000` | tag(2) bytes[9] | R `"Expected tag"` (not a wrong-tag error) | ✅ cborg maps `6|2` to `TypeInteger` (rendered line ~7428) |
| BND-30 | `d81f820102` | tag(**31**)[1,2] | R `"Expecteg tag 30 but got tag 31"` | ✅ |
| BND-31 | `8200581c`+H28 / `8204581c`+H28 | array(2)[0, bytes28] / [4, bytes28] | A | ✅ Procedures.hs:384-392 |
| BND-31 | `8205581c`+H28 | array(2)[5, bytes28] | R `"Script objects are not allowed for StakePool votes"` | ✅ fires before `matchSize` |
| BND-31 | `8206581c`+H28 | array(2)[6, bytes28] | R `"Voter not a valid key: 6"` | ✅ |
| BND-31 | `82008200581c`+H28 | array(2)[0, array(2)[0, bytes28]] | R | ✅ payload is a bare hash |
| BND-32 | `d9010282`+CERT0+CERT1 | tag(258) array(2), two distinct `[7,[0,h],0]` certs | A, `CertIx 0` = CERT0 | ✅ |
| BND-32 | `d9010282`+CERT1+CERT0 | same two, reversed | A, `CertIx 0` = CERT1 | ✅ `snoc` preserves wire order (OSet/Strict.hs:170-175) |
| BND-32 | `d9010282`+CERT0+CERT0 | tag(258) array(2), identical elements | R `"Final number of elements: 1 …"` | ✅ ungated: no `natVersion` anywhere in `Data/OSet/Strict.hs` |
| BND-33 | `d9010281581c`+H28 | tag(258) array(1)[bytes28] | A | ✅ |
| BND-33 | `d90102818200581c`+H28 | tag(258) array(1)[array(2)[0,bytes28]] | A | ✅ |
| BND-33 | `d9010280` | tag(258) array(0) | A in Dijkstra; R at Conway key 14 | ✅ Dijkstra key 14 has **no** `failOnNull` (TxBody.hs:391-393); CDDL says `nonempty` at `dijkstra.cddl:643` |
| BND-33 | `d9010282581c`+H28+`8200581c`+H28 | tag(258) array(2)[bytes28, array(2)] | R (mixed) | ✅ `STRef` latch (TxBody.hs:1422-1438) |
| BND-33 | `d90102828200581c`+H28+`581c`+H28 | tag(258) array(2)[array(2), bytes28] | R (mixed) | ✅ |
| BND-34 | `a10000` | map(1) {0: 0} | A every era | ✅ |
| BND-34 | `a10e820a00` | map(1) {**14**: [10, 0]} | R in Conway, A in Babbage | ✅ verdict; ❌ the claimed PV 9–11 error string — see Corrections |
| BND-34 | `a0` | map(0) | A | ✅ |
| BND-35 | `981f` + 31 elements | array(31) header | A Conway | ✅ **empirically**: `golden/conway/cbor/queryCurrentPParams.cbor` begins `82 981f 00…`; `eraPParams @ConwayEra` has 31 entries (Conway/PParams.hs:863-895) |
| BND-35 | `981e` + 30 elements | array(30) header | R `SizeMismatch "Record PParams" **31 30**` | ❌ order swapped — it is `30 31` |
| BND-35 | `982e` (46) | array(46) header | A Dijkstra | ✅ `golden/dijkstra/…` begins `82 982e 00…`; 46 entries (Dijkstra/PParams.hs:613-658) |
| BND-36 | `d87980` / `d87f80` | tag(121)[] / tag(127)[] | A `Constr 0 []` / `Constr 6 []` | ✅ |
| BND-36 | `d88080` | tag(**128**)[] | R `"Unrecognized tag 128"` | ✅ |
| BND-36 | `d9050080` / `d9057880` | tag(1280)[] / tag(1400)[] | A `Constr 7` / `Constr 127` | ✅ |
| BND-36 | `d9057980` | tag(**1401**)[] | R `"Unrecognized tag 1401"` | ✅ |
| BND-36 | `d866820080` | tag(102)[0, []] | A `Constr 0 []` | ✅ index read with `decodeWord64` |
| BND-36 | `d866830080`+`00` | tag(102)[0, [], 0] — array(**3**) | R `"Expected exactly two elements"` | ✅ verbatim in `decodeConstrExtended` |
| BND-37 | `c25840`+64 bytes | tag(2) bytes[64] definite | A | ✅ |
| BND-37 | `c25841`+65 bytes | tag(2) bytes[65] definite | R `"ByteString exceeds 64 bytes"` | ✅ |
| BND-37 | `c25f5840`+64B+`41`+1B+`ff` | tag(2) bytes[65] **indefinite**, chunks 64+1 | A | ✅ per-chunk cap only |
| BND-37 | `c24100` | tag(2) bytes[1] `00` | A `I 0` | ✅ |
| BND-37 | `c200` | tag(2) uint 0 | R `"Bignum must contain a byte string, got: TypeUInt"` | ✅ verbatim |
| BND-38 | `a10001` | map(1) {0: 1} | A `Map [(I 0, I 1)]` | ✅ `Map [(Data, Data)]` is an assoc list |
| BND-38 | `a200010002` | map(2) keys **[0, 0]** | A, both retained | ✅ |
| BND-38 | `a20100 0001` | map(2) keys [1, 0] | A, order preserved | ✅ |
| BND-39 | `d8184100` | tag(24) bytes[1] `00` | A | ✅ |
| BND-39 | `d81840` | tag(24) bytes[0] | R `"Invalid CBOR for Data: …"` | ✅ |
| BND-39 | `d818420000` | tag(24) bytes[2] `0000` | R `DecoderErrorLeftover` | ✅ `decodeFull'` (Data.hs:236-239) |
| BND-39 | `4100` | bytes[1], **no tag** | R `DecoderErrorUnknownTag "decodeNestedCborTag"` | ✅ Decoding.hs:212-215 |
| BND-39 | `d8194100` | tag(**25**) bytes[1] | R, same error | ✅ |
| BND-40 | `82001affffffff` | array(2)[0, uint 4294967295] | A | ✅ `AsIx` over `Word32` (Scripts.hs:283-285, 344-348) |
| BND-40 | `82001b0000000100000000` | array(2)[0, uint 4294967296] | R `"expected word32"` | ✅ |
| BND-40 | `820600` | array(2)[6, 0] | A Dijkstra, R Conway `"Unexpected tag for ConwayPlutusPurpose: 6"` | ✅ both verified (Conway/Scripts.hs:293-300; Dijkstra/Scripts.hs:170-178) |
| BND-41 | `5820`+H32 | bytes[32] of zeros | A as Ed25519 vkey (not a curve point) | ✅ length-only path |
| BND-41 | `5821`+H32+`00` | bytes[33] | R `"PinnedSizedBytes 32: wrong length, expected 32 bytes but got 33"` | ✅ **verbatim** — `guardFixedSized`, `cardano-binary/src/Cardano/Binary/FixedSizeCodec.hs:35-48` |
| BND-41 | `5860 c0`+95 zeros | bytes[96] = canonical compressed G2 infinity | R `"VerKeyDSIGN BLS12381DSIGN: deserialisation failed (infinity point)"` | ✅ **verbatim** — `failDecodeBLS` at `…/BLS12381/Internal.hs:112-114`, use at :407-411 |
| BND-42 | `d81e820001` | tag(30)[0, 1] | A as `UnitInterval`; R as `PositiveUnitInterval` | ✅ |
| BND-42 | `d81e820201` | tag(30)[2, 1] | R as `UnitInterval`; A as `NonNegativeInterval` | ✅ |
| BND-42 | `d81e821bffffffffffffffff01` | tag(30)[2^64−1, 1] | A as `NonNegativeInterval` | ✅ |
| BND-43 | `a118ff80` | map(1) {**255**: []} | A from PV 9, stored unvalidated | ✅ |
| BND-43 | `a119010080` | map(1) {**256**: []} | R `"expected word8"` | ✅ |
| BND-43 | `a10080` | map(1) {0: []} | A PV 9+, R PV 5–8 `"Expected array with 166 entries, but encoded array has 0 entries"` | ✅ 166 at CostModels.hs:236 |
| BND-43 | `a10280` | map(1) {2: []} | R PV 5–8 `"Legacy CostModel decoding is not supported for PlutusV3 language version"` | ✅ — and correct *because* `DecCBOR Language` has no `guardPlutus` (contrast BND-14) |
| BND-44 | `00` | uint 0 | A `AccountBalanceExact` | ✅ |
| BND-44 | `8200f6` / `82f600` | array(2)[0, null] / [null, 0] | A lower / upper bound | ✅ |
| BND-44 | `82f6f6` | array(2)[null, null] | R `"Both interval bounds cannot be nil."` | ✅ verbatim, Dijkstra/Scripts.hs:668-681 |
| BND-44 | `830000f6` | array(3)[0, 0, null] | R `SizeMismatch "Record AccountBalanceInterval" **2 3**` | ❌ order swapped — it is `3 2` |
| BND-45 | `5820`+H32 / `581f`+31B / `40` | bytes[32] / [31] / [0] | A every PV / A≤11 R@12 / A≤11 R@12 | ✅ Bootstrap.hs:79-85 |
| BND-45 | `590400`+1024 zeros | bytes[1024] | A as `bwAttributes`, no outside | ✅ grep over `libs/` + `eras/`: `bwAttributes` appears only in the record, the encoder, `Arbitrary`, and one test |
| BND-45 | `5840`+64B / `583f`+63B | bytes[64] / bytes[63] | A / A≤11, R@12 `"OutputVRF is expected to be 64 bytes, but received 63"` | ✅ DecCBOR.hs:619-629 |
| BND-46 | `8f` + 15 elements | array(15) header | A | ✅ `bhBodySize = 9 + 4 + 2` (BlockHeader.hs:194, 221; OCert.hs:110) |
| BND-46 | `8b` + 11 elements | array(11) header | R `SizeMismatch "Record BHBody" **15 11**` | ❌ order swapped — it is `11 15` |
| BND-46 | `84 5820`+H32+`00 00 5840`+64B | array(4)[bytes32, 0, 0, bytes64] | A standalone `OCert` | ✅ |
| BND-46 | same with `83` | array(3) + 66 trailing bytes | R `SizeMismatch "Record CBORGroup" **4 3**` | ❌ order swapped — it is `3 4` |
| BND-47 | `a1071affffffff` | map(1) {**7**: uint 4294967295} | A `EpochInterval` | ✅ key 7 = `ppEMax` (Shelley/PParams.hs:462-465 region) |
| BND-47 | `a1071b0000000100000000` | map(1) {7: uint 4294967296} | R `"expected word32"` | ✅ |
| BND-47 | `a1071a00000000` | map(1) {7: uint 0, 5-byte head} | A | ✅ |
| BND-47 | `a1181a1affffffff` | map(1) {**26**: uint 4294967295} | claimed `{32: …}`, `dRepActivity`, A | ❌ **`181a` is 26, not 32.** Conway key 26 is `ppDRepVotingThresholds` (Conway/PParams.hs:1282); key 32 is `dRepActivity` (:1336) and encodes as `1820` |
| BND-47 | `a1181a1b0000000100000000` | map(1) {26: uint 4294967296} | claimed `{32: …}`, R | ❌ same; it *is* rejected, but for the wrong reason (a 10-element array is expected at key 26) |
| BND-47 | `1b0000000100000000` | uint 4294967296 | A as `SlotNo` (`ttl`) | ✅ |
| §widths | `1bffffffffffffffff` / `c249…` / `20` / `1b0000000000000001` | uint 2^64−1 / tag(2) / nint −1 / uint 1 | A / R / R / A as `SlotNo` | ✅ |

---

## Malformed or mis-shaped vectors

No hex string in the file fails to parse as CBOR. Three groups are *mis-shaped for the claimed
context* rather than malformed:

1. **BND-03, BND-04, BND-05 — the `d90102` set-tag prefix at PV 2–8.**
   The eight vectors listed above are well-formed CBOR and are exactly what the finding says
   structurally, but every one of them is fed to a decoder that at PV 2–8 calls
   `decodeListLenOrIndef` **directly** and therefore refuses the tag:
   ```haskell
   -- libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:942-951
   decodeSet valueDecoder =
     ifDecoderVersionAtLeast (natVersion @2)
       ( ifDecoderVersionAtLeast (natVersion @9)
           (decodeSetEnforceNoDuplicates valueDecoder)
           (Set.fromList <$> decodeCollection decodeListLenOrIndef valueDecoder) )
       (decodeSetSkel Set.fromDistinctDescList valueDecoder)
   ```
   `decodeCollection` (`Decoder.hs:758-759`) has no `allowTag`. The haddock immediately above
   says so in words: "*[>= 2, < 9] … set tag 258 is **not permitted***".
   A test built on BND-03's "ACCEPTED at PV 5–8" would assert acceptance where the Haskell
   node rejects.

2. **BND-47's two `dRepActivity` vectors** name protocol-parameter key 26, not 32. `181a` is
   the 2-byte encoding of 26; 32 is `1820`. Key 26 in Conway is `ppDRepVotingThresholds`,
   whose value is a 10-element array — so `a1181a1affffffff` is a *rejection* at both
   versions, and the "inside/outside" pair collapses.

3. **BND-23's chunked 33-byte vector** is given as a prefix plus an ellipsis
   (`5f5010101010101010101010101010101010` …), not a complete byte string. The prefix is
   correct (`5f` `50` + 16 bytes) but the vector cannot be used as written. See Gaps.

---

## Wrong version gate

| Id | Claimed gate | Actual | Impact |
|---|---|---|---|
| BND-03 | duplicate-set vectors "ACCEPTED at PV 5–8" | at PV 5–8 the tag-258 wrapper is itself a decode failure; the duplicate question is never reached | test asserts A where the node gives R |
| BND-04 | Shelley tx body, `IN` carries tag 258 | Shelley's decoder version is `eraProtVerLow @ShelleyEra = 2` (`Era.hs`, `ProtVerLow ShelleyEra = 2`); tag 258 forbidden | vector rejected before the duplicate-key check |
| BND-04 | "`TxBody: Duplicate field key 0` (PV 12)" for a **Shelley** body | Shelley uses `SparseKeyed`/`decodeSparse` unconditionally (`Shelley/TxBody.hs:134-142`); the PV-12 engine (`decodeSparseKeyed`) is reached only by `PParamsUpdate`, `AlonzoTxWits`, Alonzo `AuxData`, Babbage `TxOut` and the Dijkstra tx body | the PV-12 branch of this vector is unreachable |
| BND-05 | "From PV 2 both order **and the tag** become free" | order becomes free at PV 2; the tag becomes *permitted* only at PV 9 and is *forbidden* at PV 2–8 | contradicts CBOR-02 (see below) |
| BND-14 | `Language` "gated by `guardPlutus` on the protocol version" | `instance DecCBOR Language where decCBOR = decodeEnumBounded` (`Plutus/Language.hs:332-334`) — no gate. `guardPlutus` is called only from `Alonzo/TxAuxData.hs:284, 296-299` (and the test annotator) | a bare `Language` token (e.g. a pre-PV-9 cost-model key) accepts `03` at every version |
| BND-42 | `PositiveUnitInterval` lower bound "(0, 1]" | `minBound = positiveIntervalEpsilon = 1 % 10^19` (`BaseTypes.hs:530-531`, `maxDecimalsWord64 = 19` at `:210`) | `d81e82011bffffffffffffffff` (≈5.4 × 10⁻²⁰) is **rejected** as a `PositiveUnitInterval` although it is strictly positive |

No finding confuses the live protocol version with the decoder version. Every
`ifDecoderVersionAtLeast` cited was opened and matches; `eraProtVerLow` is the threading
point at all wire entry points, as the file's preamble says.

---

## Corrections

Each entry gives the claim, the truth, the `file:line`, and replacement text.

### C-1 — BND-01: the canonical call-site list is not the whole tree
- **Claim** (line 44): "The `*Canonical` bindings exist in `Decoder.hs` but a repo-wide grep shows **zero** call sites in any Shelley-or-later era. The complete set of canonical call sites in the whole tree is: …" followed by seven Byron sites.
- **Truth**: `libs/cardano-ledger-canonical-state/` — a non-test, non-Byron library — uses canonical decoders at at least ten sites:
  `conway/Cardano/Ledger/CanonicalState/Conway.hs:142,227,337`,
  `src/Cardano/Ledger/CanonicalState/BasicTypes.hs:216,365`,
  `…/Namespace/EntitiesCommittee/V0.hs:100`, `…/EntitiesDReps/V0.hs:108`,
  `…/EntitiesStakePools/V0.hs:145,184,261`, `…/EntitiesAccounts/V0.hs:108`
  (`decodeListLenCanonicalOf`, `decodeMapLenCanonicalOf`, `decodeWordCanonicalOf`, defined at
  `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1483,1700`).
  These are canonical *ledger-state* codecs, not wire codecs — which is why the finding's
  conclusion still holds for the network surface — but the sentence as written is false.
- **Replacement**: "…a repo-wide grep shows **zero** call sites on any wire-reachable path
  from Shelley onwards. The complete set of canonical call sites reachable from the network is:
  … [the seven Byron sites]. Outside the wire path, `libs/cardano-ledger-canonical-state/`
  uses `decodeListLenCanonicalOf` / `decodeMapLenCanonicalOf` / `decodeWordCanonicalOf`
  throughout for the canonical ledger-state representation; that library is not reachable from
  a block or transaction."

### C-2 — BND-01: two source citations
- `Address.hs:135` / `:136` → the `decodeListLenCanonical` is at
  `eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:136` and the
  `matchSize "Address'" 3` at `:137`.
- "`isWordCanonical sz w | sz == 2 = w > 0x17 …` (`.../Codec.CBOR.Read.txt:~9250`)" — line 9250
  is a *use* site inside `tryConsumeInteger`. The definition is at rendered line **7693**.
- `tryConsumeListLen` — the function head is at **9606** (as claimed), but the `0x98`/`0x99`/
  `0x9a`/`0x9b` branches the finding quotes are at **9755-9795**, not 9606-9700.

### C-3 — BND-03: PV 5–8 vectors carry the forbidden set tag
- **Claim** (lines 177-182): `d9010281581c`+H28 "**ACCEPTED** at every PV"; the duplicate
  vector "**ACCEPTED** at PV 5–8"; the control "must stay accepted at every PV".
- **Truth**: at PV 2–8 `decodeSet` rejects a leading tag 258
  (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:942-951`).
- **Replacement**:
  - inside: `d9010281581c` ++ H28 → a 1-element set, **ACCEPTED at PV 9–13**;
    the untagged form `81581c` ++ H28 is the one accepted at **every** PV
  - outside: `d9010282581c` ++ H28 ++ `59001c` ++ H28 → **REJECTED from PV 9** with
    `"Final number of elements: 1 does not match the total count that was decoded: 2"`;
    the untagged `82581c` ++ H28 ++ `59001c` ++ H28 is **ACCEPTED at PV 5–8** as the same
    1-element set (the tagged form is rejected there for the unrelated reason that tag 258
    is not permitted before PV 9 — CBOR-02)
  - control: `82581c` ++ H28 ++ `581c000…ff` at PV 5–8, `d9010282…` at PV 9–13

### C-4 — BND-04: the Shelley test vector cannot decode
- **Claim** (lines 219-227): `IN` = `d9010281825820` ++ H32 ++ `00` inside "a Shelley
  transaction body".
- **Truth**: `boxBody 0 = field (… stbrInputs …) From` → `DecCBOR (Set TxIn)` → `decodeSet`
  at PV 2 (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxBody.hs:156`,
  `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:469-470`).
- **Replacement**: `Write IN for 81825820 ++ H32 ++ 00 (a one-element input set; the
  d90102 tag prefix is only legal from PV 9 — CBOR-02, BND-03)`.
  Additionally replace the PV-12 error clause: a Shelley body never reaches the PV-12 engine.
  Use `` `"Duplicate key:"` / `"0 while decoding type TxBody"` `` for the Shelley body
  (`Coders.hs:634-639`, name `"TxBody"` from `SparseKeyed "TxBody"` at `Shelley/TxBody.hs:139`),
  and move the PV-12 form to a Dijkstra body, where it reads
  `<show (typeRep (Proxy @(DijkstraTxBodyRaw 'TopTx DijkstraEra))): Duplicate field key 0>`
  (`Decoder.hs:1249, 1268-1270`; `TypeName`'s `Show` is `show (typeRep t)` —
  `/nix/store/yzqj6sgyalax2cph19cz05nzmw5jv7s1-source-repository-package/cardano-base/src/Cardano/Base/Typeable.hs:20-23`).

### C-5 — BND-05: the tag is forbidden at PV 2–8, not free
- **Claim** (lines 238-240): "From PV 2 both order and the tag become free."
- **Truth**: `Decoder.hs:932-941` (the haddock) and `:942-951` (the code).
- **Replacement**: "From PV 2 the *order* becomes free. The *tag* does not: at PV 2–8 tag 258
  is a decode failure (CBOR-02), and only from PV 9 is it permitted-but-not-required
  (`allowTag setTag` inside `decodeSetLikeEnforceNoDuplicates`, `Decoder.hs:1073-1074`)."
  Test vector: use `8201 02` / `8202 01` for PV 2–8 and `d9010282…` for PV 9–13; the PV 0/1
  `DecoderErrorCanonicityViolation` case is correct as written.

### C-6 — BND-11: wrong function cited
- **Claim** (line 474): "`.../BaseTypes.hs:365-379`" for `fromRationalBoundedRatio`.
- **Truth**: `fromRationalBoundedRatio` is at
  `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:349-361`; `:366-379` is
  `fromRatioBoundedRatio` (which BND-42 cites correctly). The quoted code is
  `fromRationalBoundedRatio`'s.
- **Replacement**: `.../BaseTypes.hs:349-361`.

### C-7 — BND-12, BND-35, BND-44, BND-46: `DecoderErrorSizeMismatch` arguments are in the other order
- **Claim**: `DecoderErrorSizeMismatch "Record TxIn" 2 3`, `"Record PParams" 31 30`,
  `"Record AccountBalanceInterval" 2 3`, `"Record BHBody" 15 11`, `"Record CBORGroup" 4 3`.
- **Truth**: `decodeRecordNamedT` passes the **wire** length first and the computed arity second:
  ```haskell
  -- libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:653-657
  decodeRecordNamedT name getRecordSize decoder =
    decodeListLikeT name decoder $ \result n ->
      lift $ matchSize ("Record " <> name) n (getRecordSize result)
  ```
  and `matchSize lbl requestedSize actualSize = … DecoderErrorSizeMismatch lbl requestedSize actualSize`
  (`Decoder.hs:1358-1365`). The constructor is documented
  `DecoderErrorSizeMismatch label expectedSize actualSize`
  (`…/cardano-binary/src/Cardano/Binary/FromCBOR.hs:112-113`) and renders as
  "Size mismatch when decoding <label>.\nExpected <first>, but found <second>." — so for a
  record the *wire* length lands in the "Expected" slot. `decodeRecordSum` uses the **opposite**
  order (`matchSize ("Sum " <> name) size n`, `Decoder.hs:660-664`), which is why BND-26's
  `"Sum DRep" 1 2` and BND-27's `"Record StakePoolParams" 10 9` are both already right.
- **Replacements**:
  - BND-12: `DecoderErrorSizeMismatch "Record TxIn" 3 2`
  - BND-35: `DecoderErrorSizeMismatch "Record PParams" 30 31`
  - BND-44: `DecoderErrorSizeMismatch "Record AccountBalanceInterval" 3 2`
  - BND-46: `DecoderErrorSizeMismatch "Record BHBody" 11 15` and
    `DecoderErrorSizeMismatch "Record CBORGroup" 3 4`
  - Worth adding as a trap in BND-12: *the two record helpers pass the pair in opposite
    orders, and for `decodeRecordNamed` the number in the "Expected" slot is the one that came
    off the wire.*

### C-8 — BND-14: `Language` is not version-gated
- **Claim** (lines 605-608, 646-649): "`Language` — `decodeEnumBounded` … and then each language
  is separately gated by `guardPlutus`"; "`03` at PV 11 → **REJECTED**".
- **Truth**:
  ```haskell
  -- libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:332-334
  instance DecCBOR Language where
    decCBOR = decodeEnumBounded
  ```
  `guardPlutus` (`Language.hs:643-651`) is invoked only at
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:284` and `:296-299`
  (the aux-data Plutus-script fields), plus the test annotator.
- **Replacement**: "`Language` — `decodeEnumBounded` over `PlutusV1 .. PlutusV4`, range `[0, 3]`,
  **with no protocol-version gate of its own**. The per-language minimum version is enforced by
  `guardPlutus`, which is applied at the *script* decode sites (Alonzo aux-data keys 2–5), not
  by the `Language` decoder. So `03` decodes as `PlutusV4` at every version wherever a bare
  `Language` token is read — including the pre-PV-9 cost-model map key, which is exactly why
  `a10280` at PV 5–8 fails with the *legacy-cost-model* message and not a `guardPlutus`
  message (BND-43)."
  Test vector: replace the PV-11 `03` line with a `PlutusV4` script in Alonzo aux-data key 5,
  which is where `"PlutusV4 is not supported until Version 12 major protocol version"` is raised.

### C-9 — BND-17: wrong required-field error text
- **Claim** (lines 751-752, 781-782): an empty Shelley body fails with
  `"Missing required field(s): inputs: 0, outputs: 1, fee: 2, ttl: 3"`.
- **Truth**: Shelley uses the `SparseKeyed`/`decodeSparse` engine at every version
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxBody.hs:134-142`), whose failure is
  ```haskell
  -- libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:642-654
  unusedRequiredKeys used required name =
    cborError $ DecoderErrorCustom (Text.pack ("value of type " ++ name)) (Text.pack (message …))
    where report (k, f) = "field " ++ f ++ " with key " ++ show k
          message (pair : more) = report pair ++ ", and " ++ message more
          message [] = ", not decoded."
  ```
  i.e. `DecoderErrorCustom "value of type <show (typeOf initial)>" "field inputs with key 0,
  and field outputs with key 1, and field fee with key 2, and field ttl with key 3, not decoded."`
  `"Missing required field(s): …"` exists only in `decodeSparseKeyed` (`Decoder.hs:1240-1247`),
  the PV-12 engine, and there it is prefixed by the Haskell type name and quotes the field
  names: `<Type>: Missing required field(s): "inputs": 0, …`.
- **Replacement**: use the `unusedRequiredKeys` wording for the Shelley case and note that the
  `"Missing required field(s)"` wording belongs to the PV-12 engine only.

### C-10 — BND-34: wrong unknown-key error text
- **Claim** (lines 1538-1540): `"PParamsUpdate ConwayEra not a valid key: 14"` at PV 9–11 and
  `"PParamsUpdate: Unknown field key 14"` at PV 12.
- **Truth**: the PV 9–11 path goes `updateField k → invalidField k → Invalid k → invalidKey k`
  at the type `(Int, Void)` (`Coders.hs:159-160, 486`; `Plain.hs:95-98`). The ledger's own golden
  test asserts the string verbatim:
  `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/Golden.hs:85` —
  `"An error occured while decoding (Int,Void) not a valid key:."`
  The PV-12 path is `failMsg $ "Unknown field key " <> show key` prefixed by `show name`, where
  `name = TypeName @(PParamsUpdate era)` → `PParamsUpdate ConwayEra`.
- **Replacement**: `DecoderErrorCustom "(Int,Void) not a valid key:" "14"` at PV 9–11, and
  `"PParamsUpdate ConwayEra: Unknown field key 14"` at PV 12.

### C-11 — BND-42: `PositiveUnitInterval`'s lower bound is 10⁻¹⁹, not "just above zero"
- **Claim** (line 1886): `| PositiveUnitInterval | (0, 1] | rejected | accepted | rejected |`.
- **Truth**:
  ```haskell
  -- libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:530-532
  instance Bounded (BoundedRatio PositiveUnitInterval Word64) where
    minBound = positiveIntervalEpsilon
    maxBound = BoundedRatio (1 % 1)
  ```
  with `positiveIntervalEpsilon = BoundedRatio (1 % 10 ^ maxDecimalsWord64)` (`:508-510`) and
  `maxDecimalsWord64 = 19` (`:210`). Since a `Word64` denominator reaches 1.8 × 10¹⁹, values
  strictly between 0 and 10⁻¹⁹ *are* representable and *are* rejected.
- **Replacement**: `| PositiveUnitInterval | [10^-19, 1] | **rejected** | accepted | rejected |`,
  and add the vector: `d81e82011bffffffffffffffff` (`1 / (2^64−1)` ≈ 5.4 × 10⁻²⁰) →
  **ACCEPTED** as a `UnitInterval` (BND-11), **REJECTED** as a `PositiveUnitInterval` —
  a value that is strictly positive and still below the floor.

### C-12 — BND-47: the two `dRepActivity` vectors name key 26
- **Claim** (lines 2186-2187):
  `a1181a1affffffff` (`{32: 4294967295}`) → ACCEPTED;
  `a1181a1b0000000100000000` → REJECTED.
- **Truth**: `181a` encodes **26**. Conway key 26 is `ppDRepVotingThresholds`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:1282`,
  `ppUpdate = Just $ PParamUpdate 26 ppuDRepVotingThresholdsL`), whose value is a 10-element
  array (`decodeRecordNamed "DRepVotingThresholds" (const 10)`, `Conway/PParams.hs:522`).
  `dRepActivity` is key 32 (`:1336`), which encodes as `1820`.
- **Replacement**:
  - inside, Conway `dRepActivity`: `a118201affffffff` (`{32: 4294967295}`) → **ACCEPTED**
  - outside: `a118201b0000000100000000` → **REJECTED**, `"expected word32"`

### C-13 — BND-47: the provenance caveat is now settled, and one half of it is wrong
- **Claim** (lines 2317-2321, 2327-2330): 0.2.1.0 "was not read"; the declarations "are
  identical in the 0.1.0.1 copy".
- **Truth**: the pinned cardano-base (`cabal.project:29-33`, tag `242f1ebde40b…`) is unpacked at
  `/nix/store/yzqj6sgyalax2cph19cz05nzmw5jv7s1-source-repository-package/`, and
  `…/cardano-slotting/src/Cardano/Slotting/Slot.hs` is **version 0.2.1.0**:
  `newtype SlotNo = SlotNo {unSlotNo :: Word64}` with `deriving newtype (… Serialise …)` at
  `:38-41`; `newtype EpochNo = EpochNo {unEpochNo :: Word64}` at `:118-121`;
  `newtype EpochInterval = EpochInterval { unEpochInterval :: Word32 }` at `:128-133`.
  Separately, the 0.1.0.1 copy at
  `/Users/angerman/Projects/iohk/foliage/_cache/cardano-slotting/0.1.0.1/…/Slot.hs` contains
  **no `EpochInterval` at all** (`grep EpochInterval` → no match), so "identical in the 0.1.0.1
  copy" is false for that type.
- **Replacement**: delete both caveats and cite
  `/nix/store/yzqj6sgyalax2cph19cz05nzmw5jv7s1-source-repository-package/cardano-slotting/src/Cardano/Slotting/Slot.hs:38-41, 118-121, 128-133`
  (cardano-slotting 0.2.1.0, the exact pin) as the primary evidence.

### C-14 — line-number and citation nits (verdict unaffected)
| Id | Cited | Actual |
|---|---|---|
| BND-04 | `Coders.hs:565-573` | `applyField` at `:564-571` |
| BND-04 | `Decoder.hs:1267-1277` | `step seen acc` at `:1268-1276` |
| BND-13 | `BaseTypes.hs:924-928` | `newtype TxIx` at `:925-929` |
| BND-18 | `Conway/TxBody.hs:189-198` | the quoted block is `:190-202`; required list `:261-265` |
| BND-26 | `Plain.hs:93-96` | `invalidKey` at `:95-98` |
| BND-30 | `Codec.CBOR.Read.txt:7440-7452` | the tag/`TypeInteger` table is at rendered `:7422-7433` |
| BND-34 | `Conway/PParams.hs:1345-1352` | `ppGovProtocolVersion` at `:1348-1355` |
| BND-41 | "the ledger's `BlsKey` **record** at `State/StakePool.hs:515-519`" | `:515-519` is the `DecCBOR BlsKey` instance; the record is at `:467-470` |
| BND-47 | `Shelley/PParams.hs:416` | `PParamUpdate 7 ppuEMaxL` region; `protocol_version` is `PParamUpdate 14` at `:480`, not `:479` |
| BND-47 | `Conway/PParams.hs:1300, 1310, 1336` | 28 at `:1300`, 29 at `:**1309**`, 32 at `:1336` |
| §widths | `conway.cddl:729` for `epoch_interval = uint .size 4` | `eras/conway/impl/cddl/data/conway.cddl:**694**` |
| BND-27 | "outside at PV 11: `8a` ++ HEAD ++ `f6` ++ TAIL → **REJECTED**, arity 10 where 9 is expected" | the verdict is right, the reason is not: at PV 11 `decodeBlsKeyBackwardsCompatible` is not run, so `sppPledge <- decCBOR` reads the `f6` and fails at the token before any arity check |

---

## Refutations

Seven sub-claims are outright false. Proof for each is in Corrections; summarised here with the
one-line disproof.

| Sub-claim | Where | Disproof |
|---|---|---|
| "The complete set of canonical call sites in the whole tree is [7 Byron sites]" | BND-01 | `grep -rn 'CanonicalOf' libs/cardano-ledger-canonical-state` → 10 non-test, non-Byron sites |
| tag-258 sets decode at PV 5–8 | BND-03, BND-04, BND-05 | `Decoder.hs:942-951`; and its own haddock at `:932-941`: "set tag 258 is **not permitted**" |
| "From PV 2 … the tag become[s] free" | BND-05 | same |
| `Language` is PV-gated by `guardPlutus` | BND-14 | `Language.hs:332-334` is a bare `decodeEnumBounded`; `guardPlutus` has exactly two production call sites, both in `Alonzo/TxAuxData.hs` |
| an empty Shelley body fails `"Missing required field(s): …"` | BND-17 | that string exists only in `decodeSparseKeyed` (`Decoder.hs:1246`), which Shelley never uses; Shelley gets `unusedRequiredKeys` (`Coders.hs:642-654`) |
| unknown Conway update key 14 fails `"PParamsUpdate ConwayEra not a valid key: 14"` | BND-34 | the ledger's own golden asserts `(Int,Void) not a valid key:` — `Alonzo/Binary/Golden.hs:85` |
| `PositiveUnitInterval` accepts everything in `(0, 1]` | BND-42 | `minBound = positiveIntervalEpsilon = 1 % 10^19` (`BaseTypes.hs:508-510, 530-531`) |
| `a1181a…` is protocol-parameter key 32 | BND-47 | `181a` = 26; key 32 is `1820` (`Conway/PParams.hs:1282` vs `:1336`) |

---

## Absence claims

### BND-25 — "there is no nesting-depth limit anywhere"
**Verified, with the boundary of verification stated exactly.**

- **cborg**: I re-rendered
  `/nix/store/gvzkyn181zfnyzi63c8yfrak4x54w6cw-cborg-0.2.10.0-doc/…/src/Codec.CBOR.Read.html`
  to plain text (12 040 lines, versus the catalogue's 12 039 — the same artefact).
  `grep -ci depth` → **0**. `grep -n 'nesting\|maxDepth\|recursion limit'` → **0**.
  This covers `Codec.CBOR.Read` **only**. It does **not** cover `Codec.CBOR.Decoding`,
  `Codec.CBOR.Term`, or `Codec.CBOR.Magic`, whose sources are not present on this machine
  (only `.drv` files and built libraries are in the store). Verification stops there.
- **ledger**: `decodeMetadatum`'s recursion through `decodeListN` / `decodeListIndefLen` /
  `decodeMapN` carries no accumulator
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:223-245`); `TimelockRaw`'s
  `decRaw 1/2/3` recurse through `decCBOR` with no bound
  (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:239-244`). Confirmed by reading.
- **the vectors**: I generated all three and parsed them. `9f`×1000+`00`+`ff`×1000 is exactly
  **2001** bytes and nests 1001 deep; `9f`×8191+`00`+`ff`×8191 is exactly **16383** bytes and
  nests 8192 deep; `8201`+(`818201`)×1000+`80` is 3003 bytes. The arithmetic in the finding
  (2 bytes/level ⇒ ~8000 levels, 3 bytes/level ⇒ ~5400 levels in 16 384) is right.
- **not verified**: that GHC actually completes the 8191-deep decode at runtime. Nothing was
  executed; the claim rests on reading, not on running the Haskell node.

### BND-45 — "`bwAttributes` has no length or structural check at any version"
**Verified within `libs/` and `eras/`.** `grep -rn bwAttributes --include=*.hs libs eras`
returns exactly five hits: the record field
(`libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs:91`), the encoder (`:107`),
`Arbitrary` (`testlib/Test/Cardano/Ledger/Core/Arbitrary.hs:366-367`) and one test
(`test/Test/Cardano/Ledger/AddressSpec.hs:70`). No decoder-side check exists. Verification
stops at the ledger repository; `cardano-ledger-api` consumers were not swept.

### BND-32 — "the duplicate rejection is not version-gated"
**Verified.** `grep -n 'natVersion\|ifDecoderVersion' libs/cardano-data/src/Data/OSet/Strict.hs`
→ no match; `decodeOSet = decodeSetLikeEnforceNoDuplicates (flip snoc) …` (`:109-110`) and the
count check lives in `decodeListLikeEnforceNoDuplicates` (`Decoder.hs:1043-1054`), which is
itself ungated.

### BND-01 — "zero canonical call sites in any Shelley-or-later era"
**Refuted as stated** (see C-1); true if restricted to the wire path.

---

## Contradictions with other catalogues

| This file | Other file | Nature |
|---|---|---|
| **BND-03** test vector ("`d9010281…` ACCEPTED at every PV"; "`d9010282…` ACCEPTED at PV 5–8") | **CBOR-02** (`01-cbor-serialisation.md:104-106, 131`, verdict "CONFIRMED by review 2026-09-03"): "*PV 2..8 … Because the decoder calls `decodeListLenOrIndef` directly, an incoming tag 258 is a **decode failure***" and "Decoding `d9 0102 83 01 02 03` at PV8 **must fail**" | Direct contradiction. **CBOR-02 is right**; BND-03 is wrong. |
| **BND-04** test vector (`IN` = `d9010281825820…` in a Shelley body) | same CBOR-02 | Direct contradiction; CBOR-02 is right. |
| **BND-05** Behaviour ("From PV 2 both order and the tag become free") and its two "inside" vectors at "PV 2–13" | same CBOR-02 ("tag 258 is forbidden in the middle one" — the finding's own title) | Direct contradiction; CBOR-02 is right. |
| **BND-05** cross-reference table (line 2203): "Set encoding regimes and the forbidden middle-regime tag 258 → three regimes → CBOR-02" | — | The file *cites* CBOR-02 correctly in its "already documented" table while contradicting it in three test vectors. Whoever writes the tests will hit both. |

No other contradiction was found. BND-12's "third group" genuinely extends CBOR-44 rather than
contradicting it (`decodeRecordNamed` bodies run before the break check; `RecD` passes `pure` as
the body — `Coders.hs:482`), and BND-28's `ExUnits` framing note is consistent with it.

---

## Gaps

Edges this file does not reach, ordered by how likely they are to bite a Java reimplementation.

1. **No vector for the sparse-map *indefinite* form on a real type.** BND-17 gives `bfff` for an
   empty witness set, but there is no vector for a *populated* `bf … ff` transaction body, which
   exercises `getSparseBlockIndef` (`Coders.hs:585-593`) and, at PV 12, `indefLoop`
   (`Decoder.hs:1258-1265`). Those are different code paths from the definite ones and have
   different duplicate/required-field interactions.
2. **BND-23's chunked-33-byte vector is an ellipsis, not a byte string.** Give it in full, e.g.
   `5f` `50` + 16 bytes + `51` + 17 bytes + `ff` (37 bytes total), which I verified parses as a
   33-byte indefinite byte string.
3. **`decodeRationalWithTag` accepts an indefinite array and any arity.** It uses
   `decodeCollectionWithLen decodeListLenOrIndef decodeInteger` (`Plain.hs:158-166`) and fails
   with `DecoderErrorSizeMismatch "Rational" 2 n` for any n ≠ 2. Neither BND-10 nor BND-30 gives
   `d81e9f0102ff` (indefinite, accepted) or `d81e83010203` (arity 3, `SizeMismatch "Rational" 2 3`).
   At PV 12 the shape is `decodeList (decCBOR @Word64)` (`DecCBOR.hs:263-273`), which also
   accepts indefinite. This is a live "reject the indefinite form" trap.
4. **`d == 0` is checked before the range test** in both codecs, and the message differs from
   the range message: `"Denominator cannot be zero"` vs `DecoderErrorCustom "BoundedRatio" …`.
   The summary table's `BoundedRatio | Empty | R (d = 0)` row asserts it, but no vector exists.
   `d81e820100` would be the pair.
5. **`decodeMaybeExactLen` below PV 2** (`Decoder.hs:572-582`) has a *third* message,
   `"too many elements while decoding Maybe."` (note "while", not "in length-style"), which
   BND-19 does not list. Only reachable at PV 0/1, but a differential harness matching text
   will trip on it.
6. **No vector for a tag on a `Map`.** `decodeMap`/`decodeMapByKey` never calls `allowTag`
   at any version (`Decoder.hs:805-819`), so `d90102a0` is a failure even at PV 12 — the
   asymmetry with sets is exactly the kind of thing BND-06 is about, and it is unstated.
7. **`decodeSetSkel`'s tag is mandatory at PV 0/1** (`Decoder.hs:896-899`, `decodeSetTag` fails
   with `DecoderErrorUnknownTag "Set"`), so the untagged `8201 02` is *rejected* below PV 2 —
   the mirror of BND-05's PV 2–8 case and equally absent.
8. **`Word` vs `Word64` on a 32-bit build.** BND-04 and BND-26 both say the key/tag is a
   64-bit `Word`; `KESPeriod` is likewise `Word` (`OCert.hs:80`). On a 32-bit target these are
   32-bit. Irrelevant to the JVM but worth one sentence, since the file otherwise states widths
   precisely.
9. **The redeemer *map* key group is a `CBORGroup`, not an array**, in the PV-9+ map form —
   BND-40's vector `82001affffffff` is written as a 2-element array, which is right for the
   list form; the map-key form should be cross-checked against CBOR-61.
10. **No vector for `decodeNullMaybe` versus the array convention on the same field.** BND-44
    relies on `decodeNullMaybe` (bare `f6`), BND-19 on the `80`/`81 x` array convention, and
    CBOR-43/CBOR-91 say the choice is per-site. A single side-by-side pair — `f6` accepted at
    a `null`-convention site and rejected at an array-convention site, and vice versa — would
    close the axis.

---

## UNVERIFIABLE

| Item | Why | Smallest next check |
|---|---|---|
| BND-36 / BND-37 / BND-38: the `plutus-core` `Data` codec | The only source copy on this machine is `…/dist-newstyle/src/plutus-3b55de0732f6b166/…/PlutusCore/Data.hs`, **file mtime 2022-11-08**. The current build resolves `plutus-core` **1.65.0.0 / 1.67.0.0** (`/nix/store/*plutus-core-lib-plutus-core-1.6*`), and no realised source tarball for those exists in the store (only `.drv`). Every claim in these three findings matches the 2022 copy verbatim, and the tag ranges are corroborated tag-for-tag by `eras/conway/impl/cddl/data/conway.cddl:215-344` and the 64-byte note at `:350-360`. | `nix build` the `plutus-core-1.6x.0.0.tar.gz` derivation, or read `plutus-core/src/PlutusCore/Data.hs` at the pinned plutus tag, and re-confirm `decodeConstr`, `decodeBoundedBytes` and `data Data`'s `Map [(Data, Data)]`. The file should say which plutus version its quotes are from. |
| BND-25's "not in `cborg`" for modules other than `Codec.CBOR.Read` | Only the `Codec.CBOR.Read` Haddock is present as a doc output. | Same: realise a `cborg-0.2.10.0` source output and grep `Codec.CBOR.Decoding` and `Codec.CBOR.Magic`. |
| Any claim about runtime behaviour (GHC stack growth on an 8191-deep decode; libsodium rejecting a non-curve Ed25519 point at `verifyDSIGN`) | Nothing was executed. | `cabal repl cardano-ledger-binary` and evaluate `decodeFull' (natVersion @9) …` on the generated vectors. |
