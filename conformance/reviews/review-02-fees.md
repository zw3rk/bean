# Adversarial review — `02-fees-value-arithmetic.md`

Reviewed against:
- `<L>` = `/Users/angerman/Projects/iohk/cardano-ledger` @ `a8202cd7f36e7be1029a581c21c75ed85ecabc55` (2026-09-02, verified with `git log -1`).

Method. Every `file:line` below was opened at that commit. Every number was recomputed with
Python `fractions.Fraction` and integer `quot`/`div` emulations (script kept in the session
scratchpad as `recompute.py`; the expressions are reproduced inline so the reader can re-run
them). Rounding directions were checked against the Haskell operator actually used
(`quot`, `div`, `floor`, `ceiling`, `%`). No GHC is available in this environment, so nothing
was *executed* in Haskell; where a claim depends on runtime data-structure shape (FEE-44) that
is stated explicitly.

Two things were taken as already verified by the coordinator and only spot-checked here:
FEE-02's golden values (both recomputed anyway, they hold) and FEE-35's nine golden values
(recomputed, they hold).

---

## Verdict summary

| Category | Count | IDs |
|---|---|---|
| Total reviewed | 45 | FEE-01 .. FEE-45 |
| CONFIRMED | 32 | 05, 06, 08, 10, 12, 14, 15, 16, 17, 19, 20, 21, 22, 23, 25, 26, 27, 28, 29, 30, 31, 32, 34, 35, 36, 37, 38, 39, 41, 42, 43, 45 |
| CORRECTED | 12 | 01, 02, 03, 04, 07, 09, 11, 13, 18, 24, 40, 44 |
| REFUTED | 0 | — (FEE-44's concrete two-key vector is refuted, the finding itself survives; see Corrections) |
| UNVERIFIABLE | 0 | — (one sub-claim of FEE-44 is verified by case analysis only, not by execution; flagged in Corrections) |
| DUPLICATE | 1 | 33 (→ 22) |

A CONFIRMED finding may still appear under *Severity re-grades*, *Vector quality* or *Missing
golden data*; those sections are independent of the verdict.

The corrections that matter most, in order:

1. **FEE-03 / gap G2** — the min-UTxO size of a Babbage+ output that arrived on the wire is
   the *decoded byte span* (`decodeSized`, `Sized.hs:64-68`), not a re-serialisation; and the
   comment's 67/39-byte figures are sizes of the **map-form** TxOut encoding, whereas the
   ledger's own encoder emits the **array form** for such outputs (65/37 bytes,
   `Babbage/TxOut.hs:505-510`). A port that re-encodes and measures gets 969,750 / 849,070,
   not 978,370 / 857,690.
2. **FEE-13 (and FEE-11)** — `valueFromList` cannot produce a stored zero
   (`Mary/Value.hs:845-869` drops zeros); the only way to get a non-canonical map is the raw
   constructor. More importantly FEE-13 is mis-graded: a `Map.unionWith (+)` port that keeps
   zero entries fails the `consumed == produced` equality on every full burn and fails
   `Val.isAdaOnly` on every fully-returned multi-asset collateral — that is CONSENSUS-CRITICAL,
   not VALIDITY.
3. **FEE-04** — the second conversion path (`...InTx`) does **no division at all**: it copies
   the per-*word* number into the per-*byte* field verbatim (`toCompactPartial`,
   `Babbage/PParams.hs:403-404`), and it lives in `cardano-ledger-api` tx translation
   (`Api/Era.hs:508-523`), not in a Babbage-era PPU. The catalogue describes it as merely "a
   different rounding path".

And one **gap** that outranks all three for a from-scratch port: the current Allegra/Mary
`validateOutputTooSmallUTxO` (`Allegra/Rules/Utxo.hs:283`) uses `Val.pointwise (<)`, which can
never be true for an output carrying a positive token quantity, so the Mary min-ada rule is
**not enforced for multi-asset outputs in this checkout**. That is a 2022 refactoring
regression (`3c1740839c`), fixed for Alonzo (`312d551a34`) but never for ShelleyMA; the
mainnet-era code was `not (Val.pointwise (>=))`. See gap G1.

---

## Recomputed arithmetic

Notation: `quot` = Haskell `quot` (truncate toward zero), `div` = Haskell `div` (floor),
`roundup(b)` = `quot(b+7, 8)`, `repsize(triples)` = `12·n + 28·|pids| + Σ|unique names|`,
`size(v)` = `2` if ada-only else `roundup(repsize)+6`.

| ID | Claimed value | Expression evaluated | My value | Agree |
|---|---|---|---|---|
| FEE-01 | `utxoEntrySizeWithoutVal = 27` | `6 + 14 + 7` (`Mary/TxOut.hs:63-71`) | 27 | yes |
| FEE-01 | `coinsPerUTxOWord = quot(1000000,27) = 37037` | `1000000 // 27`, remainder 1 | 37037 (27·37037 = 999,999) | yes |
| FEE-01 | (golden, uncited) one policy, empty name → 1,407,406 | `repsize=40, roundup=5, size=11, 37037·(27+11)` | 1,407,406 | yes (`shelley-ma/.../Mary/Golden.hs:87-94`) |
| FEE-01 | (golden) one 1-byte name → 1,444,443 | `repsize=41 → 6 → size 12, 37037·39` | 1,444,443 | yes (`Golden.hs:95-104`) |
| FEE-01 | (golden) "ATADAcoin" (9 bytes) → 1,481,480 | `repsize=49 → 7 → 13, 37037·40` | 1,481,480 | yes (`Golden.hs:105-114`) |
| FEE-01 | (golden) three 1-byte names → 1,555,554 | `repsize=67 → 9 → 15, 37037·42` | 1,555,554 | yes (`:115-129`) |
| FEE-01 | (golden) one 32-byte name → 1,555,554 | `repsize=72 → 9 → 15, 37037·42` | 1,555,554 | yes (`:130-139`) |
| FEE-01 | (golden) three 32-byte names → 1,962,961 | `repsize=160 → 20 → 26, 37037·53` | 1,962,961 | yes (`:140-154`) |
| FEE-01 | (golden) two policies, empty name → 1,592,591 | `repsize=80 → 10 → 16, 37037·43` | 1,592,591 | yes (`:155-171`) |
| FEE-01 | (golden) two policies, two 1-byte names → 1,629,628 | `repsize=82 → 11 → 17, 37037·44` | 1,629,628 | yes (`:172-188`) |
| FEE-01 | (golden) three policies, 96 names → 7,407,400 | `repsize=1152+84+96=1332 → 167 → 173, 37037·200` | 7,407,400 | yes (`:189-215`) |
| FEE-02 | `coinsPerUTxOWordLocal = quot(1000000,29) = 34482` | `1000000 // 29` | 34482 (29·34482 = 999,978) | yes |
| FEE-02 | `size v = ceil(40/8)+6 = 11` | `roundup(12+28+0)+6` | 11 | yes |
| FEE-02 | `utxoEntrySize = 27+11+10 = 48` | | 48 | yes |
| FEE-02 | `48·34482 = 1,655,136` | | 1,655,136 | yes (`Alonzo/Golden.hs:95-100`) |
| FEE-02 | 1,310,316 (no datum hash) | `38·34482` | 1,310,316 | yes (`:101-104`) |
| FEE-02/06 | (golden) one 1-byte name → 1,344,798 | `size 12, 39·34482` | 1,344,798 | yes (`:105-108`) |
| FEE-02/06 | (golden) three 1-byte names → 1,448,244 | `size 15, 42·34482` | 1,448,244 | yes (`:109-121`) |
| FEE-02/06 | (golden) one 32-byte name → 1,448,244 | `size 15, 42·34482` | 1,448,244 | yes (`:122-125`) |
| FEE-02/06 | (golden) three 32-byte names + hash → 2,172,366 | `size 26, (27+26+10)·34482` | 2,172,366 | yes (`:126-139`) |
| FEE-02/06 | (golden) two policies, empty name → 1,482,726 | `size 16, 43·34482` | 1,482,726 | yes (`:140-146`) |
| FEE-02/06 | (golden) same + hash → 1,827,546 | `53·34482` | 1,827,546 | yes (`:147-154`) |
| FEE-02/06 | (golden) two policies, two 1-byte names → 1,517,208 | `size 17, 44·34482` | 1,517,208 | yes (`:155-158`) |
| FEE-02/06 | (golden) three policies, 96 names → 6,896,400 | `size 173, 200·34482` | 6,896,400 | yes (`:159-173`) |
| FEE-02 | (uncited) ada-only Alonzo entry = 29 words | `27 + size(ada-only) = 27 + 2` | 29, asserted at `Alonzo/Golden.hs:179` | yes — this is why 29 exists (see Corrections) |
| FEE-03 | `(160+67)·4310 = 978,597` | `227·4310` | **978,370** | **no** (already corrected in `vectors/fees/FEE-03.json`) |
| FEE-03 | `(160+39)·4310 = 857,690` | `199·4310` | 857,690 | yes |
| FEE-03 | 978597 impossible | `978597/4310 = 227.0527…` | not an integer multiple | confirms |
| FEE-03 (json) | "overhead 27 words (216 bytes) would give 1098810" | `(216+39)·4310` | **1,099,050** (1098810/4310 = 254.95, not integral) | **no** — vector text error |
| FEE-03 (json) | "overhead 0 would give 168090" | `39·4310` | 168,090 | yes |
| FEE-03 | 160 = 20 words · 8 bytes | `20·8` | 160 | yes |
| FEE-04 | `34482 div 8 = 4310`, remainder 2 | `34482 // 8`, `34482 % 8` | 4310, 2 | yes |
| FEE-04 | `4310·8 = 34480` (not round-trip stable) | | 34480 | yes |
| FEE-04 | mainnet consistency (uncited) | Alonzo `34482 == quot(10^6,29)`; Babbage `4310 == 34482 div 8` | both true | consistent |
| FEE-05 | ada-only `size = 2` | `Mary/Value.hs:240` literal | 2 | yes |
| FEE-06 | `repOverhead = 4+1+1 = 6` | `Value.hs:273-286` | 6 | yes |
| FEE-06 | `abc=24, pid=28, aname=8 → 60 → quot(67,8)=8 → size 14` | | 60, 8, 14 | yes |
| FEE-06 | `roundup(56) = 7`, `roundup(57) = 8` | `quot(63,8)`, `quot(64,8)` | 7, 8 | yes |
| FEE-06 | 12 bytes per triple = 8+2+2 | `Value.hs:731` (`len*12`) | 12 | yes |
| FEE-06 | 28 = Blake2b-224 | `Hash.hashSize ADDRHASH` (`Value.hs:734`) | 28 | yes |
| FEE-07 | `maxValSize = 4000 :: Int64` | `Allegra/Rules/Utxo.hs:258` literal | 4000 | yes |
| FEE-09 | `44 = 8+2+2+32`, `28·p` | `Value.hs:723` literals | 44, 28 | yes |
| FEE-09 | `p=1: n ≤ 1488.79`, `n=1488 → 65500 ≤ 65535`, `n=1489 → 65544 > 65535` | `(65535-28)/44`, `44·1488+28`, `44·1489+28` | 1488.79…, 65500, 65544 | yes |
| FEE-09 | (added) `p=2` boundary | `44·1488+56 = 65528` pass, `44·1489+56 = 65572` fail | | — |
| FEE-11 | `size v2 = roundup(12+28+len)+6 > 2` | minimum is `roundup(40)+6 = 11` | 11 > 2 | yes |
| FEE-12 | `2^63 = 9223372036854775808` = maxBound Int64 + 1 | `2**63` | 9,223,372,036,854,775,808 | yes |
| FEE-22 | `150·333 = 49950`, `/100 = 499.5`, ceiling 500 | `Fraction(49950,100)` = 999/2 | 500 | yes |
| FEE-22 | `bal=499`: `49900 < 49950` → reject | | reject | yes |
| FEE-23 | required `ceiling(150·10^6/100) = 1,500,000`; net `10,000,000 − 8,500,000` | | 1,500,000; 1,500,000 | yes |
| FEE-25 | `10 − 8.5 = 1.5 ADA` to fees | | 1.5 ADA | yes |
| FEE-26 | `Coin 5 <-> Coin 8 = −3`; `toCompact (Coin (−3)) = Nothing` | `integerToWord64` guard `c < 0` (`Coin.hs:178-179`) | −3; Nothing | yes |
| FEE-27 | `3 − 10` in Word64 = 18446744073709551609 | `(3-10) % 2**64` | 18,446,744,073,709,551,609 | yes |
| FEE-29 | `floor(3/1000 · 13·10^15)` (value not stated) | `Fraction(3,1000)·13_000_000_000_000_000` | 39,000,000,000,000 (exact, integral) | — (note: FEE-30 uses 39·10^9, a different scenario) |
| FEE-29 | `reserves=500, rho=11/1000 → 5.5 → floor 5, round-half-even 6` | `Fraction(11,1000)·500 = 11/2` | 5 vs 6 | yes |
| FEE-30 | `rPot = 200,000,000 + 39,000,000,000 = 39,200,000,000` | | 39,200,000,000 | yes |
| FEE-30 | `deltaT1 = floor(1/5 · rPot) = 7,840,000,000`; `_R = 31,360,000,000` | | 7,840,000,000; 31,360,000,000 | yes |
| FEE-30 | `rPot=5, tau=3/10 → 1.5 → floor 1, half-even 2` | `Fraction(3,10)·5 = 3/2` | 1 vs 2 | yes |
| FEE-31 | `maxDecimalsWord64 = 19`, epsilon `1 % 10^19` | `BaseTypes.hs:209-210, 509-510` | 19 | yes |
| FEE-31 | `1 % (2^64+1)` → `Nothing` | `2^64+1 = 18446744073709551617 > 18446744073709551615` (`d > maxVal`, `BaseTypes.hs:355`) | Nothing | yes |
| FEE-33 | `150·200003 = 30,000,450 → 300,004.5 → 300,005` | `Fraction(30000450,100) = 600009/2` | 300,005 | yes |
| FEE-35 | golden table for `(1.5, 25600, 15)` | tier loop with `Fraction(3,2)` | `[0, 384000, 960000, 1824000, 3120000, 5064000, 7980000, 12354000, 18915000]` | yes, all nine (`conway/impl/test/Main.hs:60-63`) |
| FEE-35 | `n=51200: 384000 + 25600·22.5 = 960000` | | 960,000 | yes |
| FEE-35 | (json) `(1.2, 25600, 15)`: 25599 → 383985, 25600 → 384000, 25601 → 384018 | `25599·15`; `25600·15`; `384000 + 1·18` | 383,985; 384,000; 384,018 | yes |
| FEE-35 | (json) `(1, 10, 1/3, 25)` → exact 25/3, floor 8; per-tier floors 3+3+1 = 7 | | 8 vs 7 | yes |
| FEE-35 | (added) per-tier-floor discriminator at mainnet params, `n = 153600` | exact `95327232/25 = 3813089.28`; single floor 3,813,089; per-tier floors 3,813,088 | differ by 1 | — (see Vector quality) |
| FEE-36 | `1.2` as `Rational` | Haskell literal `1.2 :: Rational` = `12 % 10` | `6/5` exactly | yes |
| FEE-36 | `minFeeRefScriptCostPerByte` is PPU tag 33 | `Conway/PParams.hs:1345` (`PParamUpdate 33`) | 33 | yes; no tag for multiplier/stride anywhere in 1273-1345 |
| FEE-37 | `200·1024 = 204,800`; `1024·1024 = 1,048,576` | | 204,800; 1,048,576 | yes |
| FEE-37 | 204800 passes, 204801 fails | `<=` at `Conway/Rules/Ledger.hs:481` | | yes |
| FEE-38 | two identical 10,000-byte scripts → 20,000 | list comprehension, no dedup (`Conway/UTxO.hs:162-166`) | 20,000 | yes |
| FEE-40 | mempool vs size encodings differ by "at least" 1 byte | list header 1 byte for both len-3 and len-4; `IsValid` bool = 1 byte | exactly 1 byte | yes (tighter) |
| FEE-41 | `memCost = 1731/10000`, `stepCost = 721/10^7`, sum `0.1731721`, ceiling 1 | `3·Fraction(577,10000) + 1·Fraction(721,10^7) = 1731721/10^7` | 1 | yes |
| FEE-41 | `2.3 + 0.3`: ceiling-of-sum 3 vs sum-of-ceilings 4 | `ceil(26/10)`; `ceil(23/10)+ceil(3/10)` | 3 vs 4 | yes |
| FEE-42 | `6 · 9,000,000 = 54,000,000 > 50,000,000` | | 54,000,000 | yes |
| FEE-42 | `mem 10,000,001 > 10,000,000` rejects regardless of steps | `pointWiseExUnits (<=)` = `All` over both (`ExUnits.hs:152-157`) | reject | yes |
| FEE-43 | `numColl <= maxColl`, Word16 | `Alonzo/Rules/Utxo.hs:489-495` | inclusive | yes |
| FEE-10 | version gates 9 and 12 | `Value.hs:330-335` | 9, 12 | yes |
| FEE-21 / FEE-39 | gate `pvMajor pv > 10` / `<= 10` | `Conway/Era.hs:267`; `Conway/Rules/Bbody.hs:369` | | yes |

Rounding-operator audit (each checked against the source line):

| ID | Catalogue says | Operator in source | OK |
|---|---|---|---|
| FEE-01 | integer division, rounds down | `quot` (`Mary/TxOut.hs:76`) — truncation; equals floor for non-negative `mv` | yes (operands never negative: `Coin` from PParams decodes as Word64) |
| FEE-04 | floor by 8 | `div` (`Babbage/PParams.hs:392`) | yes |
| FEE-06 | ceiling division | `quot (b+7) 8` (`Value.hs:290`) | yes for `b ≥ 0` |
| FEE-22/33 | ceiling for the reported figure; cross-multiplication for the test | `rationalToCoinViaCeiling` = `Coin . ceiling` (`Coin.hs:144-145`); `Val.scale 100 bal >= Val.scale collPerc fee` (`Alonzo/Rules/Utxo.hs:357`) | yes |
| FEE-29 | floor | `rationalToCoinViaFloor` = `Coin . floor` (`Coin.hs:141-142`, used at `PulsingReward.hs:122`); `expectedBlocks` also `floor` (`:128`) | yes |
| FEE-30 | floor | bare `floor` (`PulsingReward.hs:140`) | yes |
| FEE-35 | single `floor` at the end | `Coin $ floor (acc + toRational n * curTierPrice)` (`Conway/Tx.hs:139`) | yes |
| FEE-41 | ceiling once over the sum | `ceiling $ (…) + (…)` (`ExUnits.hs:200-203`) | yes |
| FEE-31 | `Ord` via promotion to `Rational` | `compare (promoteRatio a) (promoteRatio b)` (`BaseTypes.hs:300-301`) | yes |

---

## Numbers sourced only from comments

| Where | Figure | Survives recomputation? |
|---|---|---|
| `Babbage/TxOut.hs:684-691` (FEE-03) | **978597** lovelace for a 67-byte TxOut | **No.** `(160+67)·4310 = 978,370`. Already corrected in the vector file. |
| same comment | 857690 for a 39-byte TxOut | Yes: `199·4310`. |
| same comment | **67 bytes** ("simple TxOut with staking and payment credentials") and **39 bytes** ("no staking address") | **Only under the map-form encoding.** `{0: addr, 1: coin}` = 1 (map hdr) + 1 (key) + 2+57 (addr) + 1 (key) + 5 (coin 65536 ≤ c < 2^32) = **67**; enterprise addr: 1+1+(2+29)+1+5 = **39**. The ledger's own encoder for an output with no datum/script emits the **array** form `[addr, coin]` (`Babbage/TxOut.hs:505-510`, `encodeListLen 2`): 1+59+5 = **65** and 1+31+5 = **37** bytes, i.e. min-ada 969,750 / 849,070. Both forms decode, and each is priced by its own `decodeSized` byte span. The comment's figures are therefore internally consistent but describe the shape the ledger does not itself produce. |
| same comment | "160 = 20 words * 8 bytes" | Trivially yes; the code uses the literal 160. |
| `Alonzo/Golden.hs:71-76, 174-179` (FEE-02) | `utxoEntrySizeWithoutValLocal = 29` | Yes: it is **not** an alternative to 27; it is `27 + size(ada-only value) = 27 + 2` — the full `utxoEntrySize` of an ada-only, no-datum-hash output, asserted by the test at `Golden.hs:179`. The test derives `quot minUTxO 29 = 34482` so that ada-only outputs keep costing ≈1 ADA (`29·34482 = 999,978`); mainnet's Alonzo `lovelacePerUTxOWord = 34482` was chosen the same way (`34482 == quot(10^6, 29)` holds). Mary's derivation uses 27 because Mary's `coinSize = 0` (`Mary/TxOut.hs:67-68`) treats the ada slot as costing nothing in the scaling formula; Alonzo's `size` charges 2 words for it (`Mary/Value.hs:236-240`, the "!WARNING!" branch, FEE-05). So: 27 = entry without value; 29 = entry with an ada-only value; both are correct in their own era. |
| `Mary/Value.hs:716-720` (FEE-09) | `44 = 8+2+2+32`, worst-case 32-byte names | Yes; the code literal is 44 and 28. |
| `Mary/TxOut.hs:60-64` (FEE-01) | `txoutLenNoVal = 14`, `txinLen = 7` "obtained experimentally" | Code constants; nothing to recompute. Sum 27 holds. |
| `Conway/impl/CHANGELOG.md:251-260` (FEE-36) | fields removed / getters added (release 1.20.0.0) | Consistent with `Conway/PParams.hs:195-198, 982-985`; a changelog is documentation, and the code is the ground truth here. |

Tally: 1 comment-sourced number fails outright (978597); 2 comment-sourced byte counts (67, 39)
hold only for an encoding shape the reference encoder does not emit.

---

## Corrections

### FEE-01 — CORRECTED
- **Catalogue claim**: "Applies to: Allegra, Mary (pre-Alonzo)"; golden data only `Golden.hs:80-81` (`minUTxO`).
- **Actual truth**: Allegra's `getMinCoinTxOut pp _txOut = pp ^. ppMinUTxOValueL` is the flat Shelley rule (`eras/allegra/impl/src/Cardano/Ledger/Allegra/TxOut.hs:31`); only Mary wires `scaledMinDeposit` (`eras/mary/impl/src/Cardano/Ledger/Mary/TxOut.hs:33`). Allegra has no multi-asset `Value`, so the scaling formula cannot apply there. Nine exact golden values exist at `eras/shelley-ma/test-suite/src/Test/Cardano/Ledger/Mary/Golden.hs:83-215` (all recomputed above).
- **Replacement text**: "Applies to: Mary only (Allegra uses the flat `minUTxOValue`, `Allegra/TxOut.hs:31`). Existing golden data: `eras/shelley-ma/test-suite/src/Test/Cardano/Ledger/Mary/Golden.hs:83-215` — nine exact values, e.g. one policy / empty name / 1,000,000 → 1,407,406 (= 37037 · 38)."
- Also see gap **G1**: the *rule* that consumes this minimum is currently miswired for token outputs.

### FEE-02 — CORRECTED (clarification)
- **Catalogue claim**: `coinsPerUTxOWordLocal = quot(1_000_000,29) = 34482 (test-derived, see golden file)` — the 29 is left unexplained, and `vectors/fees/FEE-02.json` calls it "the test's own constant".
- **Actual truth**: 29 = `utxoEntrySizeWithoutVal (27) + size (ada-only) (2)`, i.e. the `utxoEntrySize` of an ada-only output, asserted at `eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/Golden.hs:174-179`. Mainnet's Alonzo parameter 34482 satisfies `34482 == quot(1_000_000, 29)`. See the comment-sourced table above.
- **Replacement text**: "`coinsPerUTxOWordLocal = quot(minUTxO, 29)` where 29 is the Alonzo `utxoEntrySize` of an ada-only output (27 + the constant 2-word ada-only `size`, FEE-05; asserted `Golden.hs:179`). This mirrors how mainnet's 34482 was derived so that ada-only outputs keep costing ≈1 ADA (29 · 34482 = 999,978)."

### FEE-03 — CORRECTED (beyond the 978597 fix already applied)
- **Catalogue claim**: "`sizedSize` … computed once via `mkSized` at construction"; test vector 67 / 39 bytes.
- **Actual truth**: outputs in a decoded Babbage/Conway tx body are `Sized (TxOut era)` decoded with `From` (`Babbage/TxBody.hs:544-545`, `Conway/TxBody.hs:191, 234`) → `instance DecCBOR (Sized a)` → `decodeSized` (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Sized.hs:64-72`), which records the **on-wire byte span** of the output. `mkSized` re-serialises only for locally constructed outputs (`Core.hs:399-402`), and the doc at `Sized.hs:52-56` explicitly warns the two need not agree. Because the ledger's encoder uses the array form for outputs without datum/script (`Babbage/TxOut.hs:505-510`), the comment's 67/39 are map-form sizes; an encoder-derived measurement gives 65/37.
- **Replacement text**: "`sizedSize` is the byte length of the output *as it appeared on the wire* (`decodeSized`, `Sized.hs:64-68`); a re-serialisation (`mkSized`) is used only for outputs that were never decoded. Two CBOR encodings of the same logical output (array form `[addr, value]` vs map form `{0: addr, 1: value}`) pay different minimums — a Java implementation must measure the received bytes, never re-encode. Worked example at `coinsPerUTxOByte = 4310`: map form 67 bytes → 978,370; the same output in the array form the reference encoder emits is 65 bytes → 969,750; enterprise-address output: 39 → 857,690 (map) vs 37 → 849,070 (array)."

### FEE-04 — CORRECTED
- **Catalogue claim**: "a second, distinct function … goes through `toCompactPartial` instead of plain `fromIntegral (… div 8)`"; applies to "any protocol-parameter update embedded in a Babbage-era tx that touches this param"; "`PParams.hs:340-344` picks between them based on context".
- **Actual truth**: `coinsPerUTxOWordToCoinsPerUTxOByteInTx (CoinPerWord (Coin c)) = CoinPerByte . toCompactPartial $ Coin c` (`Babbage/PParams.hs:403-404`) performs **no division**: the per-word amount becomes the per-byte amount unchanged (34482 per word → 34482 per byte), which the caller documents as "semantically incorrect" but required so that a translated transaction stays byte-identical/valid (`libs/cardano-ledger-api/src/Cardano/Ledger/Api/Era.hs:522-525`). The `True` (`div 8`) path is the era upgrade `upgradePParamsHKD () = upgradeBabbagePParams True` (`Babbage/PParams.hs:181`); the `False` path is called **only** from `cardano-ledger-api` when translating an *Alonzo-era* transaction carrying an Alonzo `Update` into Babbage (`Api/Era.hs:508-523`). A Babbage-era transaction cannot "touch this param": `BabbagePParams` has no `coinsPerUTxOWord` field (`PParams.hs:307`). `toCompactPartial` errors on negative/oversize (`Compactible.hs:43-46`).
- **Replacement text**: "Two conversions exist. (a) Era upgrade (`upgradePParamsHKD`, `PParams.hs:181`): `coinsPerUTxOByte = coinsPerUTxOWord div 8` (`:392`). (b) Transaction translation (`cardano-ledger-api`, `Api/Era.hs:508-523`, used when an Alonzo tx containing an Alonzo PPU is re-targeted at Babbage, e.g. mempool era transition): the number is copied **verbatim** with no division (`:403-404`). Only (a) affects chain state; (b) preserves the transaction's bytes and is not a rounding variant."

### FEE-07 — CORRECTED (wording)
- **Catalogue claim**: test vector "Any Allegra/Mary `Value` whose Alonzo-CDDL-version CBOR serialization exceeds exactly 4000 bytes must be rejected".
- **Actual truth**: the value is serialised at the *current* major protocol version, `version = pvMajor (pp ^. ppProtocolVersionL)` (`Allegra/Rules/Utxo.hs:257, 263`) — i.e. PV 3/4 in Allegra/Mary, not "Alonzo-CDDL". In Allegra the `Value` is a bare `Coin` (≤ 9 bytes), so the 4000-byte check is vacuous there; it only bites in Mary. Mary reuses the Allegra rule wholesale (`eras/mary/impl/src/Cardano/Ledger/Mary/Rules/Utxo.hs:14-22`; no Mary-specific `validateOutputTooBigUTxO`).
- **Replacement text**: "serialised at the era's current `pvMajor` (`Allegra/Rules/Utxo.hs:257`); effectively a Mary-only check (Allegra values are `Coin`)."

### FEE-09 — CORRECTED
- **Catalogue claim**: "Checked on CBOR decode (`decodeMultiAsset`) and asserted on construction (`valueFromList`)".
- **Actual truth**: `valueFromList` (`Mary/Value.hs:915-916`) and `multiAssetFromList` (`:912-913`) contain no size check. The `assert` sits in compaction `to` (`:599`) and decompaction `from` (`:744-745`); it is a Haskell `assert` kept live by `-fno-ignore-asserts` (`eras/mary/impl/cardano-ledger-mary.cabal:104`) and throws `AssertionFailed`, not a decode error (`eras/mary/impl/test/Test/Cardano/Ledger/Mary/ValueSpec.hs:129-133`). At PV < 9 the check runs on the map *after* zero-pruning (`:341-342` then `:337`). A dedicated golden exists: `ValueSpec.hs:117-124` "Too many assets should fail".
- **Replacement text**: "Checked on CBOR decode (`decodeMultiAsset`, `Value.hs:337`, after pruning at PV<9) and `assert`ed when compacting/decompacting (`to`/`from`, `Value.hs:599, 745`); `valueFromList` does not check."

### FEE-11 — CORRECTED
- **Catalogue claim**: "Genuine 'Eq-equal-but-different-size' pairs require direct in-memory construction (e.g. `valueFromList` with an explicit `0` quantity)".
- **Actual truth**: `valueFromList → multiAssetFromList → insertMultiAsset (+)`, and `insertMultiAsset` never stores a zero: `if new == 0 then m2 else Map.insert …` (`Mary/Value.hs:858-860`), `if new == 0 then link2 l1 l2 …` (`:867-869`), and a merged zero is deleted (`:845-850`). The only route to a stored zero is the raw constructor `MultiAsset (Map.singleton pid (Map.singleton name 0))` — which is what the test vector already uses, so the vector stands.
- **Replacement text**: "… require the raw `MultiAsset`/`Map` constructors; every smart constructor (`valueFromList`, `insertMultiAsset`, `filterMultiAsset`, `mapMaybeMultiAsset`, `<>`, `invert`, `scale`) is canonical."

### FEE-13 — CORRECTED
- **Catalogue claim**: "only a value directly constructed with a zero (e.g. via `valueFromList` without going through `<>`) can produce the non-canonical state".
- **Actual truth**: as for FEE-11 — `valueFromList` cannot. Also note the singleton fast paths `canonicalMapUnion f t1 (Bin _ k x Tip Tip) = canonicalInsert f k x t1` (`CanonicalMaps.hs:47-50`) which prune via `canonicalInsert` (`:75-85`); the snippet quoted (`:51-62`) is the general case. A property test exists: `ValueSpec.hs:48-49` `propCanonicalConstructionAgrees` (10,000 cases).
- Severity is wrong (see re-grades): the observable consequence is not "overstated size" but a failed `consumed == produced` on every full burn (`Eq MaryValue` is `pointwise (==)`, `Value.hs:193-194`, and a structural Java equality on `{x: 0}` vs `{}` differs) and a failed `Val.isAdaOnly` (`Map.null`, `Value.hs:254`) on every multi-asset collateral fully returned (`Babbage/Rules/Utxo.hs:287`).

### FEE-18 — CORRECTED
- **Catalogue claim**: "it requires an explicit signed transaction from anyone (nothing in this code checks *who* submits `UnRegDRep`, only that the refund amount matches)".
- **Actual truth**: GOVCERT does not check the signer, but UTXOW does: `getScriptWitnessConwayTxCert` / `getVKeyWitnessConwayTxCert` require a witness for the DRep credential of `ConwayUnRegDRep` (`eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:828` script hash, `:848` key hash). "Anyone" cannot deregister a DRep.
- **Replacement text**: "The GOVCERT rule checks only the refund amount; the DRep credential must witness the transaction (UTXOW via `getScriptWitnessConwayTxCert`/`getVKeyWitnessConwayTxCert`, `Conway/TxCert.hs:828, 848`)."
- Golden: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovCertSpec.hs:97-119` ("invalid refund provided with DRep deregistration cert").

### FEE-24 — CORRECTED (scope)
- **Catalogue claim**: "All collateral validation … is skipped entirely when the transaction has zero redeemers".
- **Actual truth**: `validateTotalCollateral` (Parts 3–7) is skipped (`Babbage/Rules/Utxo.hs:209-211`), but collateral inputs are still part of `allInputs` and must exist in the UTxO (`Shelley.validateBadInputsUTxO utxo allInputs`, `:389-390`), and the collateral-return output is part of `allSizedOutputsTxBodyF`, so it is still subject to min-UTxO, `maxValSize` and bootstrap-attribute checks (`:398-407`). The catalogue's vector (empty collateral set + garbage `totalCollateral`) still passes, because there is nothing to resolve.
- **Replacement text**: "Parts 3–7 of `validateTotalCollateral` (script-locked, non-ADA, sufficiency, `totalCollateral` equality, non-empty) are skipped without redeemers. Collateral inputs must still resolve (`BadInputsUTxO`, `:390`) and a collateral-return output is still an output for min-UTxO/max-value-size purposes (`:399-404`)."

### FEE-40 — CORRECTED
- **Catalogue claim**: the size encoding "re-serializes body+wits+auxdata … at a fixed low protocol version, which can differ in byte length from both the segwit block encoding and the mempool-submission encoding", with `eraProtVerLow` "relevant whenever an era spans multiple protocol versions with different CBOR encoding rules for body/wits/auxdata internals".
- **Actual truth**: body, witnesses and aux data are `MemoBytes` (`Alonzo/TxBody.hs:217`, `Alonzo/TxWits.hs:269`, `Alonzo/TxAuxData.hs:329`, `Conway/TxBody.hs:320, 624`), whose `encCBOR` emits the **original bytes**; the comment at `Alonzo/Tx.hs:430-431` says so ("the only work we do in this function is concatenating"). `eraProtVerLow` therefore cannot change any component's length. `sizeTxF = 1 + |body| + |wits| + (|aux| or 1 for null)`; the mempool encoding is exactly that plus 1 byte for `IsValid` (list header stays 1 byte for lengths 3 and 4); the block's segwit sequences carry the same component bytes. The PV-9/PV-12 `MultiAsset` decode gating (FEE-10) is a *decoder* property and has no effect on this size.
- **Replacement text**: "`sizeTxF` is `1 + |body bytes| + |witness bytes| + |aux-data bytes or 0xf6|`, using each component's stored wire bytes (MemoBytes); the Alonzo+ mempool encoding is exactly one byte longer (the `IsValid` boolean). The version argument to `serialize` only affects the synthetic wrapper and is irrelevant to the components."
- The core claim (do not use raw mempool/block bytes; drop `IsValid`) is correct and stays CONSENSUS-CRITICAL.

### FEE-44 — CORRECTED
- **Catalogue claim**: "`m1 = {A: {x: 5}}` vs `m2 = {A: {x: 5}, B: {y: 0}}` … evaluates `m1 == m2` as `False`".
- **Actual truth**: `pointwise p m (Bin _ k v2 ls rs)` destructures the **second** operand at its root (`CanonicalMaps.hs:107`) and swaps operand order in the recursion (`pointwise p ls lm`, `:109`). The result for the two-key vector depends on which key is the root of `m2`'s tree:
  - root `B` (e.g. `Map.insert A … (Map.singleton B …)`): `splitLookup B m1` → `Nothing` → `False` (as the catalogue says);
  - root `A` (e.g. `Map.fromList [(A,…),(B,…)]`, ascending input builds via `insertMax`, root = first key): `splitLookup A m1` finds `{x:5}`, then `pointwise p rs rm = pointwise p {B:{y:0}} Tip` → `all (`p` zeroC)` → `pointwise (==) {y:0} Map.empty` → `all (== 0)` → **`True`**.
  Both 2-node shapes are weight-balanced, so both occur in practice; `Eq` on a non-canonical map is thus not even a function of the map's contents. (The `fromList` root claim is from `containers`' `fromList`/`insertMax` algorithm and the balance invariant `size l + size r <= 1 || …`; it was verified by case analysis, not executed — no GHC here.) `m2 == m1` is `True` for either shape.
- **Replacement vector** (shape-independent, because any 3-node weight-balanced tree has the middle key at the root): `m1 = {A:{x:5}, C:{z:7}}`, `m2 = {A:{x:5}, B:{y:0}, C:{z:7}}`, `A < B < C`. Then `m1 == m2` is **`False`** (root `B` missing from `m1`, `:110`) while `m2 == m1` is **`True`** (whichever of `A`/`C` roots `m1`, the stray `B` ends up compared against `Tip` via `:105-106`). Keep `{} == {A:{x:0}}` → `True` as the base-case contrast.
- Severity: see re-grades (COSMETIC — unreachable in consensus paths, FEE-13).

---

## Refutations

None outright. Sub-claims refuted and folded into Corrections: FEE-11/FEE-13 (`valueFromList`
produces zeros — it does not, `Mary/Value.hs:845-869`); FEE-44 (two-key vector result is
construction-dependent, and `True` for `Map.fromList`); FEE-40 (protocol-version affects
component encoding — it does not, MemoBytes); FEE-18 ("from anyone" — DRep witness required,
`Conway/TxCert.hs:828, 848`); FEE-24 ("all collateral validation" — inputs must still resolve
and the return output is still checked, `Babbage/Rules/Utxo.hs:390, 399-404`); FEE-03's
`vectors/fees/FEE-03.json` discriminator text "1098810" (should be 1,099,050).

---

## Severity re-grades

| ID | Current | Correct | Why |
|---|---|---|---|
| FEE-05 | COSMETIC / INTEROP | CONSENSUS-CRITICAL | The `size = 2` branch **is** consensus in Alonzo: every ada-only output must hold ≥ `29 · coinsPerUTxOWord` (= 999,978 on mainnet). A port that "fixes" it to 0 words accepts outputs between 931,014 and 999,977 that the chain rejects. `Alonzo/TxOut.hs:508-509`, `Mary/Value.hs:240`, asserted `Alonzo/Golden.hs:179`. |
| FEE-07 | INTEROP | CONSENSUS-CRITICAL | Same class as FEE-36/37 (hard-coded era constant with no parameter to read). Any other value diverges on Mary-era replay. `Allegra/Rules/Utxo.hs:258`. |
| FEE-09 | VALIDITY | CONSENSUS-CRITICAL | A hard decode failure of the whole transaction/block, version-independent, and the *only* bound on the `Mint` field (which `maxValSize` never sees). A 1,489-asset mint fits in `maxTxSize` (~6 KB) and is rejected solely by `Value.hs:337`. |
| FEE-11 | VALIDITY | COSMETIC | Non-canonical zeros cannot arise through decode (pruned/rejected, FEE-10) or arithmetic (FEE-13); the actionable rule is "keep maps canonical". |
| FEE-13 | VALIDITY | CONSENSUS-CRITICAL | A port using `unionWith (+)` without pruning fails `consumed == produced` on every full burn (`Eq MaryValue` = `pointwise (==)`, `Value.hs:193-194`) and fails `Val.isAdaOnly totalCollateralBalance` on every fully-returned multi-asset collateral (`Babbage/Rules/Utxo.hs:287`, `isAdaOnly = Map.null`, `Value.hs:254`). |
| FEE-15 | VALIDITY | CONSENSUS-CRITICAL | The finding's own consequence is a wrong `consumed == produced` (deposit total); that is a validity divergence identical in kind to FEE-14. `Shelley/TxCert.hs:611-630`. |
| FEE-27 | CONSENSUS-CRITICAL | COSMETIC | Reachable only if a caller invariant is already broken (`Coin.hs:208-210` documents it as the caller's responsibility); no valid chain state exercises the wrap. A checked-arithmetic port cannot be observed diverging. |
| FEE-34 | INTEROP | CONSENSUS-CRITICAL | Same class as FEE-12 (decode-time acceptance of bytes the reference rejects); a block containing a negative/bignum `Coin` is invalid. `Coin.hs:108-109`. |
| FEE-42 | VALIDITY | CONSENSUS-CRITICAL | The block-level `TooManyExUnits` is a BBODY (block validity) check; missing it accepts blocks the chain rejects. `Alonzo/Rules/Bbody.hs:167-176`. |
| FEE-44 | VALIDITY | COSMETIC | As FEE-11; additionally the vector is shape-dependent. |
| FEE-45 | CONSENSUS-CRITICAL | VALIDITY | Only reachable with a hand-built `{pid: {}}`; every decode path (`:341-342` `filterMultiAsset` drops empty inner maps at PV<9; `:339-340` reject them at PV≥9) and every combinator is canonical. |
| FEE-17, 20, 22, 24 | VALIDITY | (normalise) | These are accept/reject checks of the same kind as FEE-23 (CONSENSUS-CRITICAL). The catalogue's VALIDITY/CONSENSUS-CRITICAL boundary is applied inconsistently; pick one rule (e.g. "any accept/reject or state divergence = CONSENSUS-CRITICAL; VALIDITY = only the *shape* of the failure differs") and apply it across 01–45. |

---

## Duplicates

| Group | Keep | Fold in |
|---|---|---|
| FEE-22, FEE-33 | FEE-22 | FEE-33 restates the same predicate (`Alonzo/Rules/Utxo.hs:347-363`) with a second numeric example (200003 → 300005) and a Java-side "never use `double`" caution; both graded differently (VALIDITY vs CONSENSUS-CRITICAL). Move the second example and the `double` caution into FEE-22's trap paragraph and delete FEE-33. |
| FEE-11, FEE-44 (soft) | FEE-44 | Both are "non-canonical zero vs `Eq`"; FEE-11's `size` remark is a one-line addendum to FEE-44 (or to FEE-13, which is where the actionable invariant lives). |
| FEE-36, FEE-37 (soft) | both | Same mechanism, different constants and different consumers; acceptable as two findings but they should cross-reference. |

---

## Vector quality

Vectors that pass under both correct and naive implementations, with a concrete replacement:

| ID | Problem | Improved vector |
|---|---|---|
| FEE-01 | Vector states only `coinsPerUTxOWord = 37037`, no final amount, and `1_000_000/27 = 37037.037…` rounds the same way under floor and round-half-even. | Use `minUTxOValue = 1_000_013`: `quot(1000013, 27) = 37037` (exact 37037.52…, so `round` gives 37038). One policy, empty name → correct `37037 · 38 = 1,407,406`; a rounding implementation gives `37038 · 38 = 1,407,444`. Add the golden `1_000_000 → 1,407,406` (`shelley-ma/.../Golden.hs:87-94`) as the anchor. |
| FEE-02 (json) | Fine for the datum-hash surcharge; nothing pins the ada-only branch of FEE-05. | Add `ada-only, no datum hash, coinsPerUTxOWord 34482 → 29 · 34482 = 999,978` (asserted shape at `Alonzo/Golden.hs:174-179`); a "size(ada-only) = 0" port answers 931,014. |
| FEE-03 (json) | (a) `discriminates` text says overhead 216 gives 1098810 — the value is **1,099,050**; (b) byte counts 67/39 are map-form sizes, the reference encoder emits 65/37 (array form) for these outputs. | Keep 978,370 / 857,690 but label them "map-form encoding (67/39 bytes)" and add the array-form pair "65 → 969,750; 37 → 849,070", both to be confirmed by decoding real outputs; state explicitly that the byte count is the decoded span, not a re-encoding. |
| FEE-06 | The word-boundary case (56 vs 57) is good. But **no vector and no golden exercises cross-policy name deduplication**: the goldens use either identical *empty* names (dedup contributes 0) or distinct names, and my first attempt (two policies, one 4-byte name) gives 84 vs 88 bytes → both 11 words. | Two policies, the **same 8-byte** name: dedup `24 + 56 + 8 = 88 → quot(95,8) = 11 → size 17`; per-triple counting `24 + 56 + 16 = 96 → quot(103,8) = 12 → size 18`. At `34482/word`, Alonzo min-ada 1,517,208 vs 1,551,690. |
| FEE-29 | Boundary 5.5 → 5 is discriminating for floor vs round. `min 1 eta` and the `d ≥ 0.8` branch have no vector. | `blocksMade = 1200, expectedBlocks = 1000, rho = 3/1000, reserves = 10^12`: correct `deltaR1 = floor(min(1, 6/5) · 3/1000 · 10^12) = 3,000,000,000`; uncapped gives 3,600,000,000. `d = 4/5` exactly: `eta = 1` regardless of blocks (the branch is `>=`, `PulsingReward.hs:134`). Also reconcile with FEE-30, which uses `deltaR1 = 39·10^9` while FEE-29's example yields `39·10^12`. |
| FEE-35 | The 1.5/25600/15 golden **cannot** detect per-tier flooring: every full-tier contribution `25600 · 15 · 1.5^k` is an integer (384000, 576000, 864000, 1296000, 1944000, 2916000, …). The JSON's `(1, 10, 1/3, 25)` case does discriminate (8 vs 7). The JSON's "tier-boundary" note claims `n > sizeIncrement` yields 384015 — it does not: `>` and `>=` produce identical results for every `n` (the boundary byte costs the same either way); the 384018 value still discriminates a port that prices byte 25601 at the old tier. The catalogue's "floating-point drift compounds" claim is not demonstrable at mainnet parameters: for base 15, multiplier 6/5 and every size 0..204800 a `double` accumulator floors to the same integer (exhaustively checked). | Add the mainnet-parameter per-tier-floor case: multiplier `6/5`, stride 25600, base 15, size 153600 → exact `95327232/25 = 3,813,089.28`, correct **3,813,089**; per-tier flooring gives **3,813,088** (tier 5 contributes `3981312/5`, tier 6 `23887872/25`). Size 204800 → 6,335,648 vs 6,335,646. Reword the JSON boundary note. Keep the `double` warning as hygiene, not as a demonstrated divergence. |
| FEE-41 | Boundary is stated abstractly ("choose m, prMem so that m·prMem = 2.3"). | `prMem = 1/10, m = 23, prSteps = 1/10, s = 3` → sum `26/10`, ceiling **3**; sum-of-ceilings 4; floor 2. |
| FEE-44 | Two-key vector is construction-dependent (see Corrections). | Three-key vector above. |
| FEE-14 | The cited golden (`DelegSpec.hs:135-175`) sets `keyDeposit = 2` once and never changes it between registration and deregistration, so it does not exercise stored-vs-current. | Imp scenario: register at `ppKeyDeposit = 2_000_000`; `modifyPParams (ppKeyDepositL .~ 3_000_000)`; deregister with `UnRegDepositTxCert cred (Coin 2_000_000)` → accepted; with `Coin 3_000_000` → `RefundIncorrectDELEG` (PV≥11) / `IncorrectDepositDELEG` (PV≤10) (`Conway/Rules/Deleg.hs:245-262`). |
| FEE-09 | Fine; add the `p = 2` boundary (`44·1488 + 56 = 65528` pass, `44·1489 + 56 = 65572` fail) to pin the `28·p` term. | as stated |
| FEE-22, 23, 30, 31, 42, 43 | Discriminating as written. | — |

---

## Missing golden data

| ID | Claimed | Actual |
|---|---|---|
| FEE-01 | `shelley-ma/.../Mary/Golden.hs:80-81` (only `minUTxO`) | Exists, but the real goldens are `:83-215` (nine values, all recomputed). |
| FEE-03 | "NONE … comment-only" | Correct: no automated test asserts 978370/857690 (or 978597). |
| FEE-09 | "generator enforces this bound" (`Mary/Arbitrary.hs:131`) | Exists (`:124-133`). A real negative golden also exists: `eras/mary/impl/test/Test/Cardano/Ledger/Mary/ValueSpec.hs:117-124` ("Too many assets should fail") and `:129-133` (compaction assertion). |
| FEE-10 | "NONE found as a dedicated round-trip golden test" | **Exists**: `ValueSpec.hs:56-70` (MultiAsset: zero fails for Conway, empty nested fails Conway+Dijkstra, completely empty succeeds Conway / fails Dijkstra) and `:71-100` (MaryValue variants), `:102-116` (pre-Conway accepts all). |
| FEE-12 | "NONE found" | Partial: `ValueSpec.hs:74-77` "Negative MaryValue fails for all eras" (output side). No test pins the mint side's `Int64` bound message. |
| FEE-13 | "zero-preservation coverage not individually confirmed" | `ValueSpec.hs:48-49` `propCanonicalConstructionAgrees` (10,000 cases). |
| FEE-14 | `DelegSpec.hs:135` | Exists but non-discriminating for stored-vs-current (see Vector quality). |
| FEE-16 | "`eras/shelley/impl/test` POOLREAP spec files (search `unclaimed`)" | `grep -rl unclaimed eras/shelley/impl/test` → **no hits**. The unclaimed→treasury model is in `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/Combinators.hs:356-394` (`reapPool`: unregistered account → `casTreasury <+> unclaimed`, `:381-394`). |
| FEE-17 | "conway Imp GovCert test suite (not line-verified)" | `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovCertSpec.hs:80-96`. |
| FEE-18 | "NONE located precisely" | `GovCertSpec.hs:97-119` (refund mismatch). |
| FEE-19 | "NONE located by exact line" | `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/EpochSpec.hs:416-418` → `depositMovesToTreasuryWhenStakingAddressUnregisters` (`:452-`). |
| FEE-22 | "NONE located" | `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:92` "Insufficient collateral". |
| FEE-25 | "NONE located" | Alonzo-level only: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxosSpec.hs:190` ("Invalid plutus script fails in phase 2"); no Babbage Imp test named for the collateral-return UTxO (`babbage/impl/testlib/.../Imp/UtxosSpec.hs` has no such `it`). |
| FEE-29 | "`eras/shelley/impl/testlib` / shelley-test-suite … `Test/Cardano/Ledger/Shelley/Rewards.hs:403,567`" | File is `eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/Rewards.hs` (`:403`, `:566-579`). These re-implement the formula (`createRUpdOld_`) for a property comparison; they are not fixed numeric goldens. |
| FEE-32 | `eras/mary/impl/cddl-files/mary.cddl` | Path does not exist. Actual: `eras/mary/impl/cddl/data/mary.cddl` (Conway: `eras/conway/impl/cddl/data/conway.cddl`). |
| FEE-34 | "NONE found" | `ValueSpec.hs:54-55` "Negative Coin fails to deserialise for all eras". |
| FEE-37 | "NONE found as a dedicated boundary test" | `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/LedgerSpec.hs:56-75` (`TxRefScriptsSizeTooBig`, builds `maxRefScriptSizePerTx div size + 1` scripts) and `Imp/BbodySpec.hs:43` (`BodyRefScriptsSizeTooBig`). |
| FEE-39 | "NONE located precisely" | `Imp/BbodySpec.hs:86` "BodyRefScriptsSizeTooBig with reference scripts in the same block" and `:122` "totalRefScriptSizeInBlock". |
| FEE-45 | "`eras/mary/impl/test-suite`" | Path does not exist; the MA golden/round-trip suite is `eras/shelley-ma/test-suite`. |

---

## Gaps

**G1 — Mary min-UTxO rule is miswired for multi-asset outputs in the current source (replay-safe regression).**
`eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:283`:
`Val.pointwise (<) v (Val.inject $ getMinCoinTxOut pp txOut)`. `pointwise` is an *all* over
components; for a `MaryValue` with any positive token the token component is compared with
`(< 0)` and the whole predicate is `False`, so such an output is **never** reported
`OutputTooSmallUTxO`. This form was introduced by the validation-style refactor
`3c1740839c` (2022-02-11); the code it replaced was `not $ Val.pointwise (>=) v (inject …)`
(diff of that commit, removed lines). The same mistake in Alonzo was fixed by `312d551a34`
(2022-04-04, "Fix 'UTxO entry too small' check": "these checks are not equivalent … `[0,0]
[0,1]`") — Alonzo only, 1 file changed; ShelleyMA was not fixed and Mary reuses the Allegra
rule (`Mary/Rules/Utxo.hs:14-22`). No test covers it (`grep OutputTooSmallUTxO` outside
`impl/src` in `eras/shelley-ma`, `eras/allegra`, `eras/mary` → nothing). Risk: a port copied
from the current source under-enforces the Mary min-ada rule for token outputs; a port that
follows the spec/history (`≥`, i.e. `not (pointwise (>=))`, which also enforces non-negative
token quantities) matches every historical block. Both are replay-safe, but only the second
is the mainnet Mary behaviour. Shelley's rule is coin-only by design (`Shelley/Rules/Utxo.hs:539-545`).

**G2 — Babbage+ output size is the decoded byte span, and the two TxOut shapes price differently.**
`Sized.hs:64-68` (`decodeSized`), `Babbage/TxBody.hs:544-545`, `Babbage/TxOut.hs:505-510`
(encoder chooses array form when no datum/script; map form otherwise, `:595-599`). Risk: a
port that re-encodes an output to measure it disagrees with the chain whenever the sender used
the other shape, indefinite-length containers, or non-minimal integers. Folded into the FEE-03
correction; deserves its own finding.

**G3 — Babbage collateral inputs may carry non-ADA if the return output takes all of it.**
`Babbage/Rules/Utxo.hs:259-307`: `onlyAdaInCollateral = utxoCollateralAndReturnHaveOnlyAda ||
Val.isAdaOnly (collateralBalance <-> returnValue)`. FEE-23 covers the ADA balance only. Risk:
rejecting valid transactions (Alonzo's stricter "collateral must be ada-only" applied to
Babbage), or accepting a return output that does not consume every token.

**G4 — Conway deposits in the balance equation beyond stake keys/pools.**
DRep deposits: `nDReps <×> ppDRepDeposit` (`Conway/TxCert.hs:873-881`, added to the Shelley
total at `:869-871`); proposal deposits: `numProposals <×> ppGovActionDeposit`
(`Conway/TxBody.hs:378-388`, into `getTotalDepositsTxBody`); treasury donation in `produced`
(`Conway/UTxO.hs:113-117`). Each uses the *current* parameter times a count (the per-cert
amount is checked separately). Risk: `ValueNotConservedUTxO` divergence on any Conway tx with
a DRep registration, a proposal, or a donation. (May belong to the governance catalogue;
cross-reference either way.)

**G5 — Base fee formula is never stated.** `shelleyMinFeeTx = sizeTxF <×> txFeePerByte <+>
txFeeFixed` (`Shelley/Tx.hs:265-267`), `alonzoMinFeeTx` adds `txscriptfee`
(`Alonzo/Tx.hs:453-458`), `getConwayMinFeeTx` adds the tier fee (`Conway/Tx.hs:109-118`);
`txFeePerByte` is a `CoinPerByte` (`CompactForm Coin`). FEE-40 and FEE-41 each cover one
term; the composition and the `<×>` on a `Word32` size are not written down anywhere.

**G6 — Zero-redeemer collateral caveats** (folded into FEE-24): collateral inputs must exist
(`Babbage/Rules/Utxo.hs:389-390`), collateral-return output is an output for min-UTxO /
`maxValSize` / bootstrap checks (`:398-407`).

**G7 — Pool-reap refund aggregation.** `Map.fromListWith (<>)` merges several pools retiring
into the same reward account (`PoolReap.hs:181-184`); registration is tested once per account,
so all-or-nothing per account. The deposit pot is reduced by the *stored* deposits
(`:216`), while the Shelley example model reduces it by the *current* parameter
(`Examples/Combinators.hs:396`) — harmless there because the parameter never changes, but a
port must follow the rule, not the example.

**G8 — `isMultiAssetSmallEnough` counts post-pruning at PV<9** (`Value.hs:328-337`): a
pre-Conway map with 1,600 zero-quantity entries decodes (pruned to nothing), the same bytes at
PV≥9 fail on zeros first. Fold into FEE-09/FEE-10.

**G9 — Alonzo ada-only floor.** Every Alonzo ada-only output needs ≥ `29 · coinsPerUTxOWord`
(999,978 lovelace on mainnet) — a direct, checkable number that the catalogue never states
(it is the consequence of FEE-05 + FEE-02).

---

### Appendix — line-range slop (non-blocking)

Cited ranges that are off by a few lines but point at the right code: FEE-15 (`Pool.hs:262-303`
→ `:262-306`; `TxCert.hs:610-627` → `:611-630`), FEE-16 (`PoolReap.hs:179-215` → `:179-217`),
FEE-19 (`Epoch.hs:182-196` → `:183-197`), FEE-20 (`TxCert.hs:477-491` → `:475-488`), FEE-29
(`PulsingReward.hs:108-133` → `:117-138`), FEE-30 (`:134-137` → `:139-141`), FEE-37
(`Ledger.hs:471-486` → `:472-487`; `Bbody.hs:339-362` → `:339-364`), FEE-38
(`UTxO.hs:147-167` → `:160-170`), FEE-39 (`Bbody.hs:363-379` → `:366-379`), FEE-43
(`:484-494` → `:484-495`), FEE-07 (`Allegra/Utxo.hs:246-264` → `:246-265`;
`Alonzo/Utxo.hs:419-436` → `:420-444`), FEE-12 (`Value.hs:360-386` → `:360-389`; the snippet
also omits the `TypeUInt64`/`TypeNInt`/`TypeNInt64` arms at `:369-372`).
