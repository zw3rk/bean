# Conformance edge cases: fees, Coin/Value arithmetic, size accounting, deposits and refunds

Scope: `cardano-ledger/eras/*/impl/src/**` and `cardano-ledger/libs/cardano-ledger-core`, read-only research for the Java reimplementation "cardano-bean". All evidence below was read directly from the Haskell source at the cited `file:line`.

---

### FEE-01: Shelley-MA `scaledMinDeposit` derives `coinsPerUTxOWord` at runtime, not from a protocol parameter
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — Mary only, not Allegra; nine exact goldens exist at `Mary/Golden.hs:83-215`; the vector now discriminates floor from round
- **Deviation**: MUST-INHERIT — the floor-divided per-word price is the exact min-ada a Mary multi-asset output must hold
- **Applies to**: **Mary only.** Allegra's `getMinCoinTxOut pp _txOut = pp ^. ppMinUTxOValueL` is the flat Shelley rule (`cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/TxOut.hs:31`); only Mary wires `scaledMinDeposit` (`cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/TxOut.hs:33`). Allegra has no multi-asset `Value`, so the scaling formula cannot apply there at all.
- **Behaviour**: `scaledMinDeposit v (Coin mv)`: if `isAdaOnly v`, result is exactly `Coin mv` (the raw `minUTxOValue` param). Otherwise `Coin $ max mv (coinsPerUTxOWord * (utxoEntrySizeWithoutVal + size v))` where `utxoEntrySizeWithoutVal = 6 + 14 + 7 = 27` and `coinsPerUTxOWord = quot mv (utxoEntrySizeWithoutVal + coinSize)` with `coinSize = 0`, i.e. `coinsPerUTxOWord = quot mv 27` — **integer division, rounds down**, recomputed from `minUTxOValue` on every call, not a stored/separate protocol parameter.
- **Naive-implementation trap**: Treating `minUTxOValue` as a flat per-output minimum (as in pure Shelley) instead of re-deriving a per-word price via floor division by 27 and then rescaling by `(27 + size v)`.
- **Evidence**: `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/TxOut.hs:53-76`
```haskell
scaledMinDeposit v (Coin mv)
  | isAdaOnly v = Coin mv
  | otherwise = Coin $ max mv (coinsPerUTxOWord * (utxoEntrySizeWithoutVal + size v))
  where
    utxoEntrySizeWithoutVal :: Integer
    utxoEntrySizeWithoutVal = 6 + txoutLenNoVal + txinLen
    coinsPerUTxOWord :: Integer
    coinsPerUTxOWord = quot mv (utxoEntrySizeWithoutVal + coinSize)
```
- **Consequence if wrong**: Wrong min-ada threshold -> valid outputs rejected or sub-minimum outputs wrongly accepted. NOTE: in the current checkout the *rule* that consumes this minimum is miswired for multi-asset outputs — see FEE-46 (and UTX-13 in `06-utxo-witness-rules.md`).
- **Test vector**: `minUTxOValue = 1_000_000`, ada-only output -> min = `1_000_000` exactly (fast path, no scaling). Golden anchor: one policy, empty (smallest) asset name, qty 1 -> `coinsPerUTxOWord = quot(1000000,27) = 37037`, `size v = roundupBytesToWords(12+28+0)+6 = 11`, min = `37037 * (27+11) = 1,407,406` (`Mary/Golden.hs:87-94`). Floor-vs-round discriminator: use `minUTxOValue = 1_000_013` -> `quot(1000013,27) = 37037` (exact value 37037.52..., so a `round`-based port yields 37038); the same output must then still give `37037 * 38 = 1,407,406`, whereas a rounding port gives `37038 * 38 = 1,407,444`.
- **Existing golden data**: `cardano-ledger/eras/shelley-ma/test-suite/src/Test/Cardano/Ledger/Mary/Golden.hs:83-215` (`goldenScaledMinDeposit`) — nine exact values, all recomputed and confirmed by review: one policy / empty name -> 1,407,406 (`:87-94`); one 1-byte name -> 1,444,443 (`:95-104`); "ATADAcoin" (9 bytes) -> 1,481,480 (`:105-114`); three 1-byte names -> 1,555,554 (`:115-129`); one 32-byte name -> 1,555,554 (`:130-139`); three 32-byte names -> 1,962,961 (`:140-154`); two policies / empty name -> 1,592,591 (`:155-171`); two policies / two 1-byte names -> 1,629,628 (`:172-188`); three policies / 96 names -> 7,407,400 (`:189-215`). (`:80-81` is only the `minUTxO = Coin 1000000` input, not a golden result.)

### FEE-02: Alonzo `coinsPerUTxOWord` is a real protocol param, and `utxoEntrySize` adds a flat `dataHashSize` surcharge
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the test's "29" is now explained (27 + the 2-word ada-only `size`), and the same derivation is shown to produce mainnet's 34482
- **Deviation**: MUST-INHERIT — the flat 10-word datum-hash surcharge moves the Alonzo min-ada threshold for every output carrying one
- **Applies to**: Alonzo
- **Behaviour**: `getMinCoinTxOut pp txOut = Coin (utxoEntrySize txOut * cpw)` where `cpw` comes straight from `pp ^. ppCoinsPerUTxOWordL` (now a genuine, upgradable protocol parameter). `utxoEntrySize txOut = 27 + size v + dataHashSize dh`, with `dataHashSize SNothing = 0`, `dataHashSize (SJust _) = 10` (constant 10 words regardless of actual hash length).
- **Naive-implementation trap**: Reusing the Mary/Allegra "derive coinsPerUTxOWord from minUTxOValue" logic instead of reading the dedicated param; forgetting the flat +10 word datum-hash surcharge.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxOut.hs:372-374,507-519`; `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:263-265`
```haskell
getMinCoinTxOut pp txOut =
  case pp ^. ppCoinsPerUTxOWordL of
    CoinPerWord (Coin cpw) -> Coin $ utxoEntrySize txOut * cpw
utxoEntrySize txOut = utxoEntrySizeWithoutVal + size v + dataHashSize dh
  where utxoEntrySizeWithoutVal = 27
```
- **Consequence if wrong**: Fee/min-ada mismatch on any Alonzo output carrying a datum hash.
- **The 29-versus-27 constant, resolved**: the two numbers are not competing values for the same quantity. `27` is `utxoEntrySizeWithoutVal` — the entry cost *excluding* the value (`6 + txoutLenNoVal(14) + txinLen(7)`). `29` is the full `utxoEntrySize` of an **ada-only, no-datum-hash** Alonzo output: `27 + size(ada-only value)`, and `size` of an ada-only value is the hardcoded constant `2` (FEE-05, `Mary/Value.hs:240`). The ledger asserts exactly this: `utxoEntrySize @AlonzoEra (mkBasicTxOut aliceAddr mempty) `shouldBe` 29` (`cardano-ledger/eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/Golden.hs:174-179`). The golden file therefore derives its price as `coinsPerUTxOWordLocal = quot(minUTxO, 29)` so that an ada-only output keeps costing about 1 ADA: `29 * 34482 = 999,978`. Mainnet's Alonzo `lovelacePerUTxOWord = 34482` was chosen the same way — `34482 == quot(1_000_000, 29)` holds exactly (remainder 22). Mary's derivation (FEE-01) divides by 27 instead, because Mary's `coinSize = 0` (`Mary/TxOut.hs:67-68`) charges nothing for the ada slot in the scaling formula, while Alonzo's `size` charges 2 words for it. Both constants are correct in their own era.
- **Test vector**: (a) datum-hash surcharge: `coinsPerUTxOWordLocal = quot(1_000_000,29) = 34482`; output = ada `1407406` + one asset (`pid1`, empty-name, qty 1) + datum hash present. `size v = roundupBytesToWords(12+28+0) + 6 = ceil(40/8)+6 = 5+6 = 11`. `utxoEntrySize = 27+11+10 = 48`. `48 * 34482 = 1,655,136` — matches golden exactly. The same output *without* the datum hash gives `38 * 34482 = 1,310,316`. (b) ada-only branch (pins FEE-05, absent from the previous vector): ada-only output, no datum hash, `coinsPerUTxOWord = 34482` -> `29 * 34482 = 999,978`; a port that computes `size(ada-only) = 0` answers `27 * 34482 = 931,014` and wrongly accepts every output in `[931_014, 999_977]`.
- **Existing golden data**: `cardano-ledger/eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/Golden.hs:71-100` (`goldenUTxOEntryMinAda`, expects `Coin 1655136`; `:101-104` expects `Coin 1310316`) and `:174-179` (the `utxoEntrySize ... shouldBe 29` assertion). Ten exact Alonzo min-ada values live at `:95-173`, all recomputed and confirmed by review (see FEE-06).

### FEE-03: Babbage/Conway/Dijkstra min-UTxO measures the WHOLE `TxOut` as it arrived on the wire (not just the `Value`, and not a re-serialisation)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the size is the `decodeSized` on-wire byte span, not a re-serialisation; the 978597 figure is arithmetically impossible (correct: 978370); and the 67/39 byte counts hold only for the map form, while the reference encoder emits the array form (65/37)
- **Deviation**: MUST-INHERIT — the priced byte count is the sender's wire span, so a re-encoding port mis-prices ordinary outputs in both directions
- **Applies to**: Babbage, Conway, Dijkstra (Conway/Dijkstra reuse `babbageMinUTxOValue` unchanged)
- **Behaviour**: `babbageMinUTxOValue pp sizedTxOut = Coin $ fromIntegral (constantOverhead + sizedSize sizedTxOut) * fromIntegral cpb` with `constantOverhead = 160` and `cpb` from `ppCoinsPerUTxOByteL`. **`sizedSize` is the byte length of the output as it appeared on the wire, not a re-encoding of it.** Outputs in a decoded Babbage/Conway tx body are `Sized (TxOut era)` decoded with `From` (`cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxBody.hs:544-545`; `Conway/TxBody.hs:191, 234`), which resolves to `instance DecCBOR (Sized a)` -> `decodeSized`, and `decodeSized` records the decoder's own `ByteSpan`:
```haskell
-- libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Sized.hs:64-68
decodeSized decoder = do
  Annotated v (ByteSpan start end) <- annotatedDecoder decoder
  pure $! Sized v $! end - start
```
  `mkSized version a = Sized a (BSL.length (serialize version a))` (`Sized.hs:57-62`) is used only for outputs the node constructed itself and never decoded (`getMinCoinTxOut` delegates through it — `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:399-402`). The haddock at `Sized.hs:52-56` warns explicitly that the two need not agree: *"CBOR serialization is not canonical, therefore it is NOT a requirement that `sizedSize (mkSized a) === sizedSize (unsafeDeserialize (serialize a))`"*. Consequently **two valid CBOR encodings of the same logical output are priced differently**, and the price follows the sender's bytes.
- **Naive-implementation trap**: Two distinct traps. (a) Porting the Alonzo formula (`size v` word-count of just the *value*) forward instead of switching to real byte-length of the *complete* output including inline datums and reference scripts — a large inline datum or ref-script materially raises the required min-ada, which the value-only formula would never reflect. (b) **Measuring by re-encoding the decoded output.** A Java port that deserialises a `TxOut` into its own object model and then re-serialises it to obtain a byte count will disagree with the chain whenever the sender used the other of the two legal `TxOut` shapes, an indefinite-length container, or a non-minimal integer encoding. The reference encoder emits the two-element **array** form `[addr, value]` for any output with no inline datum and no reference script (`encodeListLen 2`, `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:505-510`), and the sparse **map** form `{0: addr, 1: value, ...}` otherwise (`encodeTxOut`, `:593-599`); both decode. Measure the received bytes.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:669-692`
```haskell
babbageMinUTxOValue pp sizedTxOut =
  Coin $ fromIntegral (constantOverhead + sizedSize sizedTxOut) * fromIntegral cpb
  where
    CoinPerByte (CompactCoin cpb) = pp ^. ppCoinsPerUTxOByteL
    -- 160 = 20 words * 8bytes
    constantOverhead = 160
```
- **Consequence if wrong**: Reference-script-bearing or big-inline-datum outputs get an under-computed min-ada -> chain divergence (accepting outputs the real ledger rejects). A re-encoding measurement diverges on ordinary outputs too, in either direction, depending on which shape the sender chose.
- **Test vector**: At `coinsPerUTxOByte = 4310` (mainnet Babbage), with `constantOverhead = 160` (= 20 words * 8 bytes, a literal in the code):
  - **map form**, simple TxOut with staking + payment credentials, `{0: addr, 1: coin}` = 1 (map hdr) + 1 (key) + 2+57 (addr) + 1 (key) + 5 (coin) = **67 bytes** -> `(160+67)*4310 = 978,370`.
  - **array form** for that same logical output, which is what the reference encoder emits (no inline datum, no reference script): `[addr, coin]` = 1 + 59 + 5 = **65 bytes** -> `(160+65)*4310 = 969,750`.
  - **map form**, enterprise address (no staking part): 1+1+(2+29)+1+5 = **39 bytes** -> `(160+39)*4310 = 857,690`.
  - **array form**, enterprise address: 1+31+5 = **37 bytes** -> `(160+37)*4310 = 849,070`.
  All four are `4310 * k` for integral `k` (227, 225, 199, 197). The in-source comment's headline figure **978597 is wrong and impossible**: `978597 / 4310 = 227.0527...`, not an integer. Discriminators: a port that keeps the Alonzo 27-word (216-byte) overhead instead of 160 answers `(216+39)*4310 = 1,099,050` for the 39-byte case; a port that drops the overhead answers `39*4310 = 168,090`. The byte count itself must come from the decoded span — feed the vector real CBOR bytes in both shapes and require the two different answers.
- **Existing golden data**: NONE. No automated test asserts 978370 / 857690 (or the erroneous 978597); the numbers exist only in the comment at `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:684-691`. The two wire shapes are covered from the CBOR side by CBOR-80 in `01-cbor-serialisation.md`. See also FEE-47.

### FEE-04: Word<->byte `coinsPerUTxOWord`/`coinsPerUTxOByte` conversion floors on the era upgrade — and the *other* conversion does no division at all
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — the `...InTx` path performs NO division (it copies the per-word value into the per-byte field verbatim) and lives in `cardano-ledger-api` transaction translation, not in a Babbage-era protocol-parameter update
- **Deviation**: MUST-INHERIT — path (a) fixes `coinsPerUTxOByte` for every Babbage min-ada, and path (b) decides the bytes of a translated Alonzo transaction
- **Applies to**: (a) the Alonzo->Babbage era upgrade of `PParams`; (b) `cardano-ledger-api`'s translation of an **Alonzo-era** transaction that carries an Alonzo `Update` into Babbage (e.g. a mempool era transition). A *Babbage-era* transaction cannot touch this parameter at all: `BabbagePParams` has no `coinsPerUTxOWord` field (`cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:307`).
- **Behaviour**: Two conversions exist, and only one of them is a conversion.
  - **(a) Era upgrade.** `upgradePParamsHKD () = upgradeBabbagePParams True` (`PParams.hs:181`) selects `coinsPerUTxOWordToCoinsPerUTxOByte (CoinPerWord (Coin c)) = CoinPerByte . CompactCoin $ fromIntegral (c \`div\` 8)` (`:392`) — **floor** division by 8 (a word is 8 bytes). This is the path that affects chain state.
  - **(b) Transaction translation.** `coinsPerUTxOWordToCoinsPerUTxOByteInTx (CoinPerWord (Coin c)) = CoinPerByte . toCompactPartial $ Coin c` (`:403-404`) **performs no division whatsoever** — the per-*word* number becomes the per-*byte* number unchanged (34482 per word -> 34482 per byte). Its only caller is `cardano-ledger-api`'s Alonzo->Babbage tx translation (`cardano-ledger/libs/cardano-ledger-api/src/Cardano/Ledger/Api/Era.hs:508-523`), which documents the result as semantically incorrect but required so that the translated transaction stays byte-identical and therefore still valid (`:522-525`). `toCompactPartial` `error`s on a negative or oversized value (`Compactible.hs:43-46`).
- **Naive-implementation trap**: Describing (b) as "a different rounding path" and implementing it as some variant of division. It is not a rounding variant — it is a verbatim copy whose purpose is byte preservation, not arithmetic. The complementary trap is assuming a single canonical conversion exists and applying `div 8` in the translation path, which changes the translated transaction's bytes.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:181,390-404`; caller of the second form at `cardano-ledger/libs/cardano-ledger-api/src/Cardano/Ledger/Api/Era.hs:508-525`
```haskell
-- | A word is 8 bytes, so convert from coinsPerUTxOWord to coinsPerUTxOByte, rounding down.
coinsPerUTxOWordToCoinsPerUTxOByte :: CoinPerWord -> CoinPerByte
coinsPerUTxOWordToCoinsPerUTxOByte (CoinPerWord (Coin c)) = CoinPerByte . CompactCoin $ fromIntegral (c `div` 8)
-- no division: the per-word number is copied into the per-byte field
coinsPerUTxOWordToCoinsPerUTxOByteInTx :: CoinPerWord -> CoinPerByte
coinsPerUTxOWordToCoinsPerUTxOByteInTx (CoinPerWord (Coin c)) = CoinPerByte . toCompactPartial $ Coin c
```
- **Consequence if wrong**: Mis-derived `coinsPerUTxOByte` at the Alonzo->Babbage hard fork -> every downstream min-ada calculation shifts (path (a)). On path (b), dividing would alter the bytes of a translated Alonzo transaction and invalidate it.
- **Test vector**: (a) `CoinPerWord (Coin 34482) -> coinsPerUTxOWordToCoinsPerUTxOByte -> CoinPerByte 4310` (`34482 \`div\` 8 = 4310`, remainder 2, dropped). Reverse: `coinsPerUTxOByteToCoinsPerUTxOWord (CoinPerByte 4310) = CoinPerWord (Coin 34480)` (`4310*8`) — **not round-trip stable** (34482 -> 4310 -> 34480). This is the mainnet-consistent chain: Alonzo's `34482 == quot(10^6, 29)` (FEE-02) and Babbage's `4310 == 34482 div 8`. (b) `CoinPerWord (Coin 34482) -> coinsPerUTxOWordToCoinsPerUTxOByteInTx -> CoinPerByte 34482` — the same number, undivided. A port that applies `div 8` here answers 4310 and is wrong.
- **Existing golden data**: NONE found; construct via `PParams.hs:390-404` directly.

### FEE-05: `Val.size` ada-only fast path is a hardcoded constant `2`, documented as WRONG for Mary
- **Severity**: CONSENSUS-CRITICAL (re-graded from "COSMETIC / INTEROP" by review 2026-09-03: the `size = 2` branch **is** consensus in Alonzo — it is the branch `utxoEntrySize` takes for every ada-only output, so each must hold at least `29 * coinsPerUTxOWord` = 999,978 lovelace on mainnet, asserted at `Alonzo/Golden.hs:179`; a port that "fixes" it to 0 words accepts ada-only outputs in `[931_014, 999_977]` that the chain rejects)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the hardcoded `2` is Alonzo's ada-only floor, 999,978 lovelace rather than 931,014
- **Applies to**: Mary onward (`MaryValue` is reused as the `Value` type through Dijkstra)
- **Behaviour**: `size vv@(MaryValue _ (MultiAsset m)) | Map.null m = 2` — for any ada-only value, `size` unconditionally returns `2`, annotated in-source as an approximation that is only valid for Alonzo's compact representation, not Mary's. In practice this branch is unreachable from Mary's own min-ada formula because `scaledMinDeposit` short-circuits on `isAdaOnly` before ever calling `size` (see FEE-01), but it IS reached directly by Alonzo's `utxoEntrySize` (FEE-02).
- **Naive-implementation trap**: Assuming `size` is always semantically meaningful/consistent across eras just because it has one shared implementation; missing that its ada-only branch is explicitly flagged incorrect for the era whose module it lives in.
- **Evidence**: `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:233-251`
```haskell
  size vv@(MaryValue _ (MultiAsset m))
    -- !WARNING! This branch is INCORRECT in the Mary era and should ONLY be
    -- used in the Alonzo ERA.
    | Map.null m = 2
    | otherwise =
        fromIntegral
          ( roundupBytesToWords (representationSize (snd $ gettriples vv))
              + repOverhead
          )
```
- **Consequence if wrong**: In Mary, none (unreachable — `scaledMinDeposit` short-circuits first). In **Alonzo it is a live accept/reject divergence**: a reimplementer who "fixes" this branch to compute a real Mary-shaped size for an empty map (0 words) drops Alonzo's ada-only floor from `29 * cpw` to `27 * cpw`, i.e. from 999,978 to 931,014 lovelace on mainnet, and accepts every output in between.
- **Test vector**: `size (inject (Coin 5)) = 2` for any ada quantity, always, regardless of era. Consequence vector: Alonzo, `coinsPerUTxOWord = 34482`, ada-only no-datum-hash output -> `utxoEntrySize = 27 + 2 = 29`, min-ada `999_978`; an output holding `999_977` must be rejected. See FEE-54.
- **Existing golden data**: `cardano-ledger/eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/Golden.hs:174-179` — `utxoEntrySize @AlonzoEra (mkBasicTxOut aliceAddr mempty) \`shouldBe\` 29` asserts precisely this branch (27 + the constant 2). The `calcMinUTxO` goldens at `:95-173` all carry assets and so never exercise it.

### FEE-06: Exact `Value` representation-size formula (bytes) and its magic constants
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — cross-policy name deduplication and ceiling rounding move min-ada by whole words
- **Applies to**: Mary onward, wherever `Val.size` is used (Alonzo min-ada, etc.)
- **Behaviour**: For a non-ada-only value with triples `[(PolicyID, AssetName, Integer)]`:
  `representationSize = abcRegionSize + pidBlockSize + anameBlockSize` where
  `abcRegionSize = numTriples * 12` (8 bytes qty + 2 bytes pid-index + 2 bytes name-index per asset entry),
  `pidBlockSize = numUniquePolicyIds * 28` (28 = Blake2b-224 hash size),
  `anameBlockSize = sum of BYTE LENGTHS of the set of UNIQUE asset names` (deduplicated **across all policies**, not per-policy!).
  Then `size = roundupBytesToWords(representationSize) + repOverhead`, `roundupBytesToWords b = quot(b+7,8)` (ceiling division), `repOverhead = 4 + adaWords(1) + numberMulAssets(1) = 6`.
- **Naive-implementation trap**: (a) using `floor` instead of `quot(b+7,8)` ceiling rounding; (b) counting asset-name bytes per-triple instead of deduplicating identical asset-name strings that recur under different policy IDs; (c) forgetting the flat `+6` word overhead.
- **Evidence**: `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:281-290,725-739`
```haskell
representationSize xs = abcRegionSize + pidBlockSize + anameBlockSize
  where
    len = length xs
    abcRegionSize = len * 12
    numPids = Set.size . Set.fromList $ (\(pid, _, _) -> pid) <$> xs
    pidBlockSize = numPids * pidSize   -- pidSize = 28 (ADDRHASH size)
    assetNames = Set.fromList $ (\(_, an, _) -> an) <$> xs
    anameBlockSize = getSum $ foldMap' (Sum . SBS.length . assetNameBytes) assetNames
roundupBytesToWords b = quot (b + wordLength - 1) wordLength   -- wordLength = 8
repOverhead = 4 + adaWords + numberMulAssets   -- 4 + 1 + 1 = 6
```
- **Consequence if wrong**: Wrong min-ada for any multi-asset output -> chain divergence.
- **Test vector**: (a) Two triples, same policy, two DIFFERENT 4-byte asset names -> `abc=24, pid=28, aname=8` -> `repSize=60` -> `roundupBytesToWords(60)=quot(67,8)=8` -> `size = 8+6=14`. (b) Ceiling boundary: representationSize exactly `56` (multiple of 8) -> `roundupBytesToWords(56)=quot(63,8)=7` exactly, no rounding; `representationSize=57` -> `quot(64,8)=8` (rounds up by 1 word) — this ceiling-vs-floor boundary distinguishes trap (a). (c) **Cross-policy name deduplication** (trap (b); nothing in the goldens exercises it, because they use either identical *empty* names, where dedup contributes 0, or wholly distinct names): two policies sharing **one 8-byte** asset name, one triple each. Correct, deduplicated: `abc = 2*12 = 24`, `pid = 2*28 = 56`, `aname = 8` (the name counted once) -> `repSize = 88` -> `quot(95,8) = 11` -> `size = 17`. Per-triple name counting: `aname = 16` -> `repSize = 96` -> `quot(103,8) = 12` -> `size = 18`. At Alonzo `coinsPerUTxOWord = 34482` that is min-ada `(27+17)*34482 = 1,517,208` correct versus `(27+18)*34482 = 1,551,690` for the non-deduplicating port. (Note a two-policy/one-4-byte-name variant does *not* discriminate: 84 vs 88 bytes both round to 11 words.)
- **Existing golden data**: `cardano-ledger/eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/Golden.hs:95-173` — ten exact `calcMinUTxO` cases with varying asset-name lengths and counts, all recomputed and confirmed by review: 1,655,136 (`:95-100`); 1,310,316 (`:101-104`); one 1-byte name 1,344,798 (`:105-108`); three 1-byte names 1,448,244 (`:109-121`); one 32-byte name 1,448,244 (`:122-125`); three 32-byte names + datum hash 2,172,366 (`:126-139`); two policies / empty name 1,482,726 (`:140-146`); the same + datum hash 1,827,546 (`:147-154`); two policies / two 1-byte names 1,517,208 (`:155-158`); three policies / 96 names 6,896,400 (`:159-173`). Mary's nine goldens (FEE-01) exercise the same formula at `coinsPerUTxOWord = 37037`.

### FEE-07: `maxValSize` is a HARDCODED CONSTANT (4000) in Allegra/Mary, only becomes a real protocol parameter from Alonzo
- **Severity**: CONSENSUS-CRITICAL (re-graded from INTEROP by review 2026-09-03: this is the same class as FEE-36/FEE-37 — a hard-coded era constant with no parameter to read; any other value diverges on Mary-era replay, `Allegra/Rules/Utxo.hs:258`)
- **Verified**: CORRECTED by review 2026-09-03 — the `Value` is serialised at the era's *current* `pvMajor`, not "the Alonzo CDDL version", and the check is effectively Mary-only because an Allegra `Value` is a bare `Coin`
- **Deviation**: MUST-INHERIT — the hardcoded 4000 is the only output-size bound Mary has, and sourcing it from a parameter diverges on Mary replay
- **Applies to**: Allegra, Mary vs. Alonzo+. In Allegra the check is vacuous: the era's `Value` is `Coin`, at most 9 CBOR bytes. Mary reuses the Allegra rule wholesale (`cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Rules/Utxo.hs:14-22`; there is no Mary-specific `validateOutputTooBigUTxO`), so 4000 bites only in Mary.
- **Behaviour**: `validateOutputTooBigUTxO` in Allegra/Mary uses `maxValSize = 4000 :: Int64` as a literal constant baked into the code — it cannot be changed by any protocol-parameter update in these eras. Starting Alonzo, `ppMaxValSizeL` becomes a genuine, updatable `PParams` field (`Word32`), read via `pp ^. ppMaxValSizeL`.
- **Naive-implementation trap**: Modeling `maxValSize` as a protocol parameter uniformly from genesis, or looking it up in Shelley/Allegra/Mary genesis JSON (it isn't one there) — a reimplementer must hardcode 4000 for those eras specifically.
- **Evidence**: `cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:246-265` vs `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:420-444`
```haskell
-- Allegra/Mary (Allegra/Rules/Utxo.hs:257-258):
    version = pvMajor (pp ^. ppProtocolVersionL)
    maxValSize = 4000 :: Int64
-- Alonzo+:
    maxValSize = pp ^. ppMaxValSizeL
```
- **Consequence if wrong**: Tx wrongly accepted (output too big) or wrongly rejected, in Mary specifically, if `maxValSize` is sourced from a param instead of the constant. Mary-era replay diverges.
- **Test vector**: Any Mary `Value` whose CBOR serialization **at the era's current `pvMajor`** (`Allegra/Rules/Utxo.hs:257`, i.e. PV 4 for Mary and PV 3 for Allegra — *not* an "Alonzo CDDL version") exceeds 4000 bytes must be rejected; exactly 4000 bytes is still valid (`>` strict, not `>=`). In Allegra the same predicate can never fire, since the value is a `Coin`.
- **Existing golden data**: NONE found as a dedicated boundary test; construct directly from the predicate.

### FEE-08: `maxValSize` check uses real CBOR byte length, NOT the `Val.size` word-count formula — two unrelated "size" concepts
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the cap is measured in CBOR bytes, so a word-count port rejects and accepts at the wrong point
- **Applies to**: All eras from Allegra onward
- **Behaviour**: The `OutputTooBigUTxO` check computes `serSize = BSL.length (serialize protVer v)` — the literal CBOR-encoded byte length of the `Value` — and compares against `maxValSize` (bytes). This is entirely separate machinery from `Val.size` (word-count formula, FEE-06) used for min-ada. A reimplementer who computes one "value size" and reuses it for both min-ada and max-value-size checks will get both wrong.
- **Naive-implementation trap**: Believing "size of a value" is one number; conflating the compact in-memory word-count heuristic (`Val.size`, used for pricing/min-ada) with the actual serialized-bytes ceiling (`maxValSize`, used as a DoS/blob-size guard).
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:419-440`
```haskell
-- We use serialized length of `Value` because this Value
-- size is being limited inside a serialized `Tx`.
    maxValSize = pp ^. ppMaxValSizeL
    accum ans txOut =
      let v = txOut ^. valueTxOutL
          serSize = fromIntegral $ BSL.length $ serialize (pvMajor protVer) v
       in if serSize > maxValSize then ... else ans
```
- **Consequence if wrong**: Chain divergence — a value could pass a reimplementer's word-count-based "size" check while actually exceeding the real CBOR byte cap (or vice versa), since the two metrics grow at different rates (e.g. long asset names inflate byte-length faster than the word-rounded formula).
- **Test vector**: Any Value whose `Val.size` (words) is small but whose actual CBOR bytes (many small-quantity assets, e.g. one-byte CBOR-encoded quantities repeated) exceed `ppMaxValSizeL` — must be rejected on byte length even if the word formula looks fine.
- **Existing golden data**: NONE dedicated found; test both metrics independently against `eras/alonzo/test-suite/.../Golden.hs` fixtures.

### FEE-09: `isMultiAssetSmallEnough` (Word16 compact-offset limit, 65535) is a SEPARATE hard cap from `maxValSize`
- **Severity**: CONSENSUS-CRITICAL (re-graded from VALIDITY by review 2026-09-03: it is a hard decode failure of the whole transaction/block, version-independent, and the *only* bound on the `Mint` field, which `maxValSize` never sees — a 1,489-asset mint fits comfortably inside `maxTxSize` and is rejected solely by `Value.hs:337`)
- **Verified**: CORRECTED by review 2026-09-03 — `valueFromList` contains no size check; the `assert` sits in compaction/decompaction, and a dedicated negative golden exists
- **Deviation**: MUST-INHERIT — the 65535 predicate decides whether the transaction decodes at all, and it is the only bound on the mint field
- **Applies to**: Mary onward, enforced at decode time. Corrected 2026-09-07: the `assert` at compaction/decompaction is **not** live in a release build — `-fno-ignore-asserts` sits inside `if flag(asserts)` (`cardano-ledger/eras/mary/impl/cardano-ledger-mary.cabal:103-104`), and that flag defaults off. The decode-time bound is the whole enforcement; an earlier reading of this finding quoted line 104 without its guard and treated the assert as a second live check. See entry 11 of `JAVA-TRAPS.md`, which is about exactly this class of misreading.
- **Behaviour**: Independent of the protocol-parameter-governed `maxValSize`, every `MultiAsset` must satisfy `44 * totalAssetEntries + 28 * numUniquePolicyIds <= 65535` (derives from the compact representation's Word16 offset table, worst-case 32-byte asset names, coefficient 44 = 8+2+2+32). It is enforced in two places, and `valueFromList` is **not** one of them: (a) on CBOR decode, as the last step of `decodeMultiAsset` (`Mary/Value.hs:337`) — and at PV < 9 that check runs on the map *after* zero-pruning (`:341-342` prunes, then `:337` measures; see FEE-53); (b) as a Haskell `assert` inside the compact `to` (`:599`) and `from` (`:744-745`). The `assert` is kept live in release builds by `-fno-ignore-asserts` (`cardano-ledger/eras/mary/impl/cardano-ledger-mary.cabal:104`) and throws `AssertionFailed`, which is a crash, not a decoder error (`ValueSpec.hs:129-133` asserts exactly that). `valueFromList` (`:915-916`) and `multiAssetFromList` (`:912-913`) contain no size check at all. Not parameterizable, independent of `ppMaxValSizeL`.
- **Naive-implementation trap**: Relying solely on `maxValSize` (protocol param) as "the" value-size limit and missing this second, protocol-version-independent, non-configurable structural cap baked into the compact CBOR/memory representation.
- **Evidence**: `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:337,715-722`
```haskell
-- compact form inequality:
--   8n (Word64) + 2n (Word16) + 2n (Word16) + 28p (policy ids) + sum of lengths of unique asset names <= 65535
-- 8n + 2n + 2n + 28p + 32n <= 65535
isMultiAssetSmallEnough (MultiAsset ma) =
  44 * getSum (foldMap' (Sum . length) ma) + 28 * length ma <= 65535
  where -- n = total assets, p = number of unique policy ids
ma <$ unless (isMultiAssetSmallEnough ma) (fail "MultiAsset is too big to compact")
```
- **Consequence if wrong**: A tx could be wrongly accepted (missing this decode-time hard fail) or wrongly rejected (applying it where not required).
- **Test vector**: `n` assets under `p=1` policy: boundary solve `44n <= 65507` -> `n <= 1488.79` -> `n=1488` passes (`44*1488+28=65500<=65535`), `n=1489` fails (`44*1489+28=65544>65535`). Add the `p=2` boundary to pin the `28*p` term independently: `44*1488+56 = 65528` passes, `44*1489+56 = 65572` fails. Verify precisely by evaluating the exact predicate, not by approximation.
- **Existing golden data**: `cardano-ledger/eras/mary/impl/test/Test/Cardano/Ledger/Mary/ValueSpec.hs:117-124` — `it "Too many assets should fail"`, a real negative decode golden (`roundTripCborRangeFailureExpectation @MaryValue` over `genMultiAssetToFail True`) — and `:129-133`, which pins the compaction path's `AssertionFailed` behaviour. Generator side: `cardano-ledger/eras/mary/impl/testlib/Test/Cardano/Ledger/Mary/Arbitrary.hs:124-133` (`genMultiAssetToFail`, usable as a property-based cross-check).

### FEE-10: Zero-quantity `MultiAsset` entries: decode behaviour is PROTOCOL-VERSION-GATED (silently pruned -> hard rejected)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the same bytes must decode-and-prune before PV 9 and fail decode from PV 9 on
- **Applies to**: pre-Conway (protocol version < 9): silently pruned; Conway (v9-11): hard rejected; Dijkstra (v12+): additionally rejects an explicit empty outer map
- **Behaviour**: `decodeMultiAsset` branches on protocol version:
  - `< v9`: `decodeWithPrunning` — decodes zero entries and then calls `pruneZeroMultiAsset` (`filterMultiAsset (\_ _ -> (/= 0))`) to silently strip them post-hoc. A zero-quantity asset entry on the wire is accepted and silently dropped.
  - `v9`-`v11` (Conway): `decodeConway` — `decodeNonZeroAmount` fails decode outright with `"MultiAsset cannot contain zeros"` if any amount is `0`; also fails with `"Empty Assets are not allowed"` if an inner (per-policy) map is empty.
  - `v12+` (Dijkstra): `decodeDijkstra` — same zero/empty-inner-map rejection, PLUS the outer policy-map must also be non-empty (`decodeNonEmptyMap` wraps both levels).
- **Naive-implementation trap**: Implementing one fixed decode policy for all eras — either always-prune (breaks Conway+ by silently accepting on-wire data the real node would reject) or always-reject (breaks replay of historical pre-Conway blocks that legitimately contain zero entries that must be pruned, not rejected).
- **Evidence**: `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:319-348`
```haskell
decodeMultiAsset decodeAmount = do
  ma <- ifDecoderVersionAtLeast (natVersion @12) decodeDijkstra $
          ifDecoderVersionAtLeast (natVersion @9) decodeConway decodeWithPrunning
  ma <$ unless (isMultiAssetSmallEnough ma) (fail "MultiAsset is too big to compact")
  where
    decodeConway = MultiAsset <$> decodeMap decCBOR (decodeNonEmptyMap decodeNonZeroAmount)
    decodeDijkstra = MultiAsset <$> decodeNonEmptyMap (decodeNonEmptyMap decodeNonZeroAmount)
    decodeWithPrunning =
      pruneZeroMultiAsset . MultiAsset <$> decodeMap decCBOR (decodeMap decCBOR decodeAmount)
    decodeNonZeroAmount = do
      amount <- decodeAmount
      amount <$ when (amount == 0) (fail "MultiAsset cannot contain zeros")
```
- **Consequence if wrong**: Chain divergence when validating/replaying blocks around the Conway hard fork boundary — same bytes must be accepted-and-pruned before v9 and rejected from v9 on.
- **Test vector**: CBOR bytes encoding a `MultiAsset` with one policy, one asset, quantity `0`: decoded under protocol version 8 -> succeeds, `MultiAsset` ends up empty (`Map.null m == True`); decoded under protocol version 9 -> decode FAILS with `"MultiAsset cannot contain zeros"`. Ground truth: run `decodeMultiAsset` (or full `decCBOR @MaryValue`) via `decodeFullDecoder` at both `natVersion @8` and `natVersion @9`.
- **Existing golden data**: **EXISTS** — `cardano-ledger/eras/mary/impl/test/Test/Cardano/Ledger/Mary/ValueSpec.hs:56-70` covers `MultiAsset` directly (zero quantity fails from Conway; an empty nested map fails Conway and Dijkstra; a completely empty outer map succeeds in Conway and fails in Dijkstra), `:71-100` covers the same variants through `MaryValue`, and `:102-116` (`"All MultiAsset types succeed for pre-Conway eras"`, looping `natVersion @4 .. @8`) pins the pre-Conway accept-and-prune side. The earlier "NONE found" was wrong.

### FEE-11: `MultiAsset` equality treats a stored zero as equal to "absent" — but `Val.size` counts it as a real entry
- **Severity**: COSMETIC (re-graded from VALIDITY by review 2026-09-03: a non-canonical zero cannot arise through decode — pruned or rejected, FEE-10 — nor through arithmetic — FEE-13; the actionable rule is simply "keep maps canonical")
- **Verified**: CORRECTED by review 2026-09-03 — `valueFromList` cannot produce a stored zero; only the raw `MultiAsset`/`Map` constructors can
- **Deviation**: MAY-HARDEN — the `Eq`-versus-`size` asymmetry is reachable only through the raw constructors, which Bean need never expose; canonicity itself is pinned by FEE-10 and FEE-13
- **Applies to**: All eras (structural property of `MultiAsset`/`MaryValue`)
- **Behaviour**: `instance Eq MultiAsset where MultiAsset x == MultiAsset y = CM.pointwise (CM.pointwise (==)) x y` — `pointwise` (from `Data.CanonicalMaps`) treats any key missing on one side as implicitly holding `zeroC`, so a map with an explicit `{pid -> {name -> 0}}` entry compares `==` to a map lacking that key entirely, **as long as one whole side of the comparison has already been fully consumed down to an empty map (`Tip`)** — see FEE-44 for a deeper, asymmetric-recursion subtlety in this same function that breaks even that guarantee once BOTH sides are non-empty. But `Val.size` (FEE-06) computes `representationSize` from the literal list of triples returned by `gettriples`, which **includes** the zero-quantity entry, adding a full 12-byte slot (+ policy/name-dedup contribution) to the size — inflating min-ada even though the value is `==` to a strictly smaller one. Genuine "Eq-equal-but-different-size" pairs require the **raw `MultiAsset`/`Map` constructors** — e.g. `MultiAsset (Map.singleton pid (Map.singleton name 0))`. `valueFromList` cannot produce one: it routes through `multiAssetFromList` -> `insertMultiAsset (+)`, and `insertMultiAsset` never stores a zero (`if new == 0 then m2 else Map.insert ...` at `Mary/Value.hs:858-860`, `if new == 0 then link2 l1 l2 ...` at `:867-869`, and a merged zero is deleted at `:845-850`). Every smart constructor and combinator — `valueFromList`, `multiAssetFromList`, `insertMultiAsset`, `filterMultiAsset`, `mapMaybeMultiAsset`, `<>`, `invert`, `scale` — is canonical, and decode prunes or rejects (FEE-10).
- **Naive-implementation trap**: Assuming `Eq`-equal `Value`s must have identical `size`/min-ada — they don't, if either side carries a non-canonical explicit zero.
- **Evidence**: `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:162-163`; `cardano-ledger/libs/cardano-data/src/Data/CanonicalMaps.hs:98-111`
```haskell
instance Eq MultiAsset where
  MultiAsset x == MultiAsset y = CM.pointwise (CM.pointwise (==)) x y
-- CanonicalMaps.hs:
pointwise p Tip m@Bin {} = all (zeroC `p`) m
pointwise p m (Bin _ k v2 ls rs) = case Map.splitLookup k m of
  (lm, Just v1, rm) -> p v1 v2 && pointwise p ls lm && pointwise p rs rm
  _ -> False
```
- **Consequence if wrong**: A reimplementer using `Eq`/hash-based dedup on `Value` for e.g. UTxO-set diffing while separately computing min-ada from raw map contents could accept/reject outputs inconsistently with the real ledger, which always recomputes `size` from the actual stored map (zero entries and all).
- **Test vector**: `v1 = inject (Coin 5)`, `v2 = MaryValue (Coin 5) (MultiAsset (Map.singleton pid (Map.singleton name 0)))` — note `v2` must use the raw constructors, since `valueFromList` would drop the zero. `v1 == v2 == True` (this hits the `Tip`-vs-`Bin` base case, so the "missing ~ zero" rule applies correctly here), but `size v1 = 2` (FEE-05 fast path) while `size v2 = roundupBytesToWords(12+28+len(name)) + 6 >= 11` — a minimum of `roundupBytesToWords(40)+6 = 11` even for an empty asset name, so always `> 2`.
- **Existing golden data**: NONE found for the size asymmetry itself; the canonicity invariant it depends on is covered by `cardano-ledger/eras/mary/impl/test/Test/Cardano/Ledger/Mary/ValueSpec.hs:48-49` (`propCanonicalConstructionAgrees`, 10,000 cases).

### FEE-12: A negative asset quantity CANNOT be decoded into a `TxOut`'s `Value` at all — the decoder itself is unsigned (`Word64`-based); only the `Mint` field's decoder is signed (`Int64`-bounded)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — an output value decodes unsigned and a mint signed, so one shared decoder accepts or rejects the wrong transactions
- **Applies to**: All eras from Mary onward
- **Behaviour**: A `TxOut`'s `Value` (`MaryValue`) has its own dedicated `DecCBOR` instance, `decCBOR = decodeMaryValue`, which for the multi-asset case calls `decodeValuePair (toInteger <$> decodeWord64)` — i.e. every asset quantity inside an output's `Value` is decoded via `decodeWord64`, an UNSIGNED decoder that only accepts CBOR major-type-0 (non-negative) integers; a CBOR-encoded negative integer (major type 1) in this position fails to decode outright, before any semantic validation rule ever runs. This is a *different* decoder from the generic `instance DecCBOR MultiAsset where decCBOR = decodeMultiAsset decodeIntegerBounded64` used for the `Mint` field (`mintTxBodyL :: Lens' (TxBody l era) MultiAsset`, decoded via the bare `MultiAsset` instance): `decodeIntegerBounded64` explicitly accepts CBOR major-type 0 OR 1 (unsigned or negative) integers within `[minBound::Int64, maxBound::Int64]`, deliberately avoiding `cborg`'s own `decodeInt64` because of a documented overflow bug in that library function. So the SAME `MultiAsset`/quantity machinery is wired to two structurally different amount-decoders depending on whether it's reached through `TxOut`'s `Value` (unsigned `Word64`) or through the bare `MultiAsset` `Mint` field (signed, `Int64`-bounded) — both then separately subject to the zero-rejection gating of FEE-10.
- **Naive-implementation trap**: Sharing one decoder/bound-check for both mint and output-value amounts (plausible, since both are nominally "MultiAsset quantities" of the same Haskell type) will either (a) wrongly allow negative amounts to decode in transaction outputs — breaking the entire multi-asset accounting model, since nothing downstream expects to need to reject an already-impossible-to-decode value — or (b) wrongly reject legitimate negative mint amounts (burns) if the output's stricter unsigned rule is mistakenly applied to mint.
- **Evidence**: `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:181-182,295-312,360-389` (the snippet below elides the `TypeUInt64`/`TypeNInt`/`TypeNInt64` arms at `:369-372`)
```haskell
instance DecCBOR MultiAsset where
  decCBOR = decodeMultiAsset decodeIntegerBounded64
...
decodeMaryValue = do
  tt <- peekTokenType
  case tt of
    TypeUInt -> inject . Coin . toInteger <$> decodeWord64
    TypeListLen -> decodeValuePair (toInteger <$> decodeWord64)
    ...
decodeValuePair decodeMultiAssetAmount = ... decodeMultiAsset decodeMultiAssetAmount ...
-- Note: we do not use `decodeInt64` from the cborg library here because the
-- implementation contains "-- TODO FIXME: overflow"
decodeIntegerBounded64 :: Decoder s Integer
decodeIntegerBounded64 = do
  ...
  x <- decodeInteger
  if minval <= x && x <= maxval then pure x else fail "overflow when decoding mint field. ..."
  where
    maxval = fromIntegral (maxBound :: Int64)
    minval = fromIntegral (minBound :: Int64)
```
- **Consequence if wrong**: Either invalid transactions wrongly accepted (a negative token quantity sitting in a UTxO, breaking multi-asset accounting) or valid burn transactions wrongly rejected, depending on which direction the reimplementation gets wrong.
- **Test vector**: A `Mint` field entry with quantity `-1` (burn one token) must decode successfully (within `Int64` range, non-zero). The identical `-1` appearing in a `TxOut`'s `Value` map must FAIL TO DECODE (major-type-1 negative integer is not accepted by the `decodeWord64`-based output-value decoder at all — this is a hard parse failure, not a downstream `pointwise (>=)` semantic rejection). A mint quantity of `9223372036854775808` (`2^63`, one past `maxBound::Int64`) must fail decode with the explicit overflow message. Ground truth: exercise `decodeIntegerBounded64` and `decodeMaryValue`/`decodeValuePair` directly against this exact checkout.
- **Existing golden data**: PARTIAL — `cardano-ledger/eras/mary/impl/test/Test/Cardano/Ledger/Mary/ValueSpec.hs:74-77` (`"Negative MaryValue fails for all eras"`) pins the output side. No test pins the mint side's `Int64` bound or its overflow message; that half still has to be constructed.

### FEE-13: `canonicalMapUnion` (MultiAsset's `<>`) self-prunes results that sum to exactly zero
- **Severity**: CONSENSUS-CRITICAL (re-graded from VALIDITY by review 2026-09-03: a port that keeps zero entries fails the `consumed == produced` equality on **every full burn** and fails `Val.isAdaOnly` on **every fully-returned multi-asset collateral** — both are accept/reject divergences, not size approximations)
- **Verified**: CORRECTED by review 2026-09-03 — `valueFromList` cannot produce the non-canonical state either (only the raw constructors can), the singleton fast paths prune too, and the severity is re-graded to CONSENSUS-CRITICAL
- **Deviation**: MUST-INHERIT — an unpruned zero fails `consumed == produced` on every full burn and `isAdaOnly` on every fully-returned multi-asset collateral
- **Applies to**: All eras — governs every `Value`/`MultiAsset` addition (`<+>`/`<>`), including mint-application to balances
- **Behaviour**: `MultiAsset`'s `Semigroup` instance is `canonicalMapUnion (canonicalMapUnion (+))`. `canonicalMapUnion` checks, at every merged key, whether the combined value equals `zeroC`; if so, the key is dropped (`link2 l1l2 r1r2`, no re-insertion) rather than retained. The general case is `CanonicalMaps.hs:51-62` (quoted below); the singleton fast paths `canonicalMapUnion f t1 (Bin _ k x Tip Tip) = canonicalInsert f k x t1` (`:47-50`) prune through `canonicalInsert` (`:75-85`) instead, with the same result. So arithmetic on `MultiAsset`/`MaryValue` (e.g. minting then burning the same asset within balance-tracking) never produces a lingering explicit-zero entry. **Nor can any smart constructor**: `valueFromList` routes through `insertMultiAsset`, which never stores a zero (`Mary/Value.hs:845-869`, FEE-11). The only way to reach the non-canonical state exploited in FEE-11/FEE-44 is the raw `MultiAsset`/`Map` constructor.
- **Naive-implementation trap**: Implementing `Value` addition as a naive `Map.unionWith (+)` (which retains zero results) rather than pruning the result. This is not a cosmetic size difference — it breaks two consensus predicates directly, because both are written against the *structure* of the map rather than its arithmetic meaning:
  - `consumed == produced` uses `Eq MaryValue`, which is `pointwise (==)` (`Mary/Value.hs:193-194`). A Java structural equality on `{pid: {name: 0}}` versus `{}` says "different", so **every transaction that burns a token down to exactly zero** fails `ValueNotConservedUTxO`.
  - `Val.isAdaOnly` is `Map.null` on the outer map (`Mary/Value.hs:254`). Babbage's collateral rule accepts multi-asset collateral only when the return output consumes all of it: `allNonAdaIsConsumedByReturn = Val.isAdaOnly totalCollateralBalance` (`Babbage/Rules/Utxo.hs:287`, computed as `collateralBalance <-> returnValue`). With unpruned zeros that balance is `{pid: {name: 0}}`, `Map.null` is `False`, and **every fully-returned multi-asset collateral** is rejected with `CollateralContainsNonADA`.
- **Evidence**: `cardano-ledger/libs/cardano-data/src/Data/CanonicalMaps.hs:41-66`; `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:170-172`
```haskell
canonicalMapUnion f (Bin _ k1 x1 l1 r1) t2 = case Map.splitLookup k1 t2 of
  (l2, mb, r2) -> case mb of
    Nothing -> if x1 == zeroC then link2 l1l2 r1r2 else link k1 x1 l1l2 r1r2
    Just x2 -> if new == zeroC then link2 l1l2 r1r2 else link k1 new l1l2 r1r2
      where new = f x1 x2
-- Value.hs:
instance Semigroup MultiAsset where
  MultiAsset m1 <> MultiAsset m2 = MultiAsset (canonicalMapUnion (canonicalMapUnion (+)) m1 m2)
```
- **Consequence if wrong**: Not merely an overstated `Val.size`/min-ada. Every full burn is rejected as unbalanced, and every fully-returned multi-asset collateral is rejected as containing non-ADA — a reimplementation with an unpruned `unionWith (+)` diverges on real, common mainnet traffic.
- **Test vector**: `v1 = MaryValue 0 {pidA/nameX -> 5}`, `v2 = MaryValue 0 {pidA/nameX -> -5}` -> `v1 <> v2` must yield `MultiAsset` with `pidA` entirely absent (not `{pidA/nameX -> 0}` or `{pidA -> {}}`), i.e. `isAdaOnly (v1<>v2) == True`, `(v1<>v2) == mempty` under `Eq MaryValue`, and `size (v1<>v2) == 2` (FEE-05 fast path). Consequence vectors: (a) a transaction that mints `-5` of `pidA/nameX` while spending an input holding exactly `5` of it must satisfy `consumed == produced`; (b) a Babbage phase-2 transaction whose collateral inputs carry `pidA/nameX -> 5` and whose `collateralReturn` output carries exactly `pidA/nameX -> 5` must be **accepted** (no `CollateralContainsNonADA`).
- **Existing golden data**: `cardano-ledger/eras/mary/impl/test/Test/Cardano/Ledger/Mary/ValueSpec.hs:48-49` — `prop "Canonical construction agrees"` (`propCanonicalConstructionAgrees`, run at 10,000 cases) is exactly the zero-preservation property. The earlier "not individually confirmed" note was wrong.

### FEE-14: Deposit refunds always use the amount stored at registration time, never the current PParam — true since Shelley, not a Conway novelty
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the refund amount enters the balance equation, so stored-versus-current deposit flips conservation
- **Applies to**: All eras Shelley through Dijkstra (stake key deposits)
- **Behaviour**: `shelleyTotalRefundsTxCerts` takes a `lookupDeposit :: Credential Staking -> Maybe Coin` function, not the current `PParams`. On deregistration it uses `lookupDeposit cred` (the *stored* deposit) unless the same credential was registered earlier in the same transaction, in which case it uses the current `pp ^. ppKeyDepositL` (correct, since nothing is stored yet). The lookup function is `lookupDepositDState`, which reads `accountState ^. depositAccountStateL` from the per-credential `dsAccounts` map — i.e. the deposit amount is stored per-credential at registration and never recomputed from current params.
- **Naive-implementation trap**: A reimplementer who only tracks "is this credential registered" (boolean) and computes refunds as `currentPParams.keyDeposit` will be wrong the instant `keyDeposit` changes via a parameter update between a key's registration and its deregistration.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:633-660`
```haskell
shelleyTotalRefundsTxCerts pp lookupDeposit = snd . F.foldl' accum (mempty, Coin 0)
  where
    keyDeposit = pp ^. ppKeyDepositL
    accum (!regCreds, !totalRefunds) cert =
      ...
            Just cred
              | Set.member cred regCreds -> (Set.delete cred regCreds, totalRefunds <+> keyDeposit)
              | Just deposit <- lookupDeposit cred -> (regCreds, totalRefunds <+> deposit)
```
  and `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/CertState.hs:220-223`
```haskell
lookupDepositDState DState {dsAccounts} cred = do
  accountState <- Map.lookup cred (dsAccounts ^. accountsMapL)
  Just $! fromCompact (accountState ^. depositAccountStateL)
```
- **Consequence if wrong**: Fee/balance mismatch on any tx that deregisters a key whose deposit param has since changed -> tx wrongly accepted/rejected, chain divergence.
- **Test vector**: Register stake key when `keyDeposit=2_000_000`; `modifyPParams $ ppKeyDepositL .~ 3_000_000`; deregister the same key in a later tx with `UnRegDepositTxCert cred (Coin 2_000_000)` -> **accepted**, refund = 2,000,000 (stored value). The same tx with `Coin 3_000_000` (the current param) -> **rejected** with `RefundIncorrectDELEG (Mismatch 3_000_000 2_000_000)` at PV>=11, or `IncorrectDepositDELEG 3_000_000` at PV<=10 (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:243-262`; see FEE-21). The param bump between registration and deregistration is what makes the vector discriminating; without it, stored and current agree.
- **Existing golden data**: `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/DelegSpec.hs:135-175` ("Deregistering returns the deposit") exists but is **non-discriminating** for this finding: it sets `keyDeposit = 2` once and never changes it between registration and deregistration, so stored-vs-current cannot be told apart. The vector above must be written as a new Imp scenario.

### FEE-15: Pool re-registration never re-charges or refunds the deposit — deposit is fixed at first registration
- **Severity**: CONSENSUS-CRITICAL (re-graded from VALIDITY by review 2026-09-03: the finding's own stated consequence is a wrong deposit total in `consumed == produced`, which is the same class of divergence as FEE-14; `Shelley/TxCert.hs:611-630`)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — re-charging or refunding on re-registration changes the deposit total the transaction must balance
- **Applies to**: All eras with `POOL`/`DELEG` rule (Shelley onward)
- **Behaviour**: On `RegPool` for a pool already in `psStakePools`, the code takes the "re-register" branch, which only updates `psFutureStakePoolParamsL` and clears `psRetiringL` — the stored `spsDeposit` in `StakePoolState` is left untouched. `mkStakePoolState (pp ^. ppPoolDepositCompactL) ...` (storing the current deposit param) only happens on first registration (`Nothing` branch). Additionally, `shelleyTotalDepositsTxCerts` explicitly excludes pools that are `isRegPoolRegistered` from the deposit sum, so a re-registration certificate costs zero deposit even if `poolDeposit` param has since increased.
- **Naive-implementation trap**: Charging a deposit on every `RegPool` cert regardless of prior registration status, or updating the stored deposit to the current param on re-registration.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:262-306`
```haskell
      case Map.lookup sppId psStakePools of
        Nothing -> do
          ...
          pure $ ps & psStakePoolsL %~ Map.insert sppId (mkStakePoolState (pp ^. ppPoolDepositCompactL) mempty stakePoolParams)
        Just stakePoolState -> do
          ...
          -- The deposit does not change.
          pure $ ps & psFutureStakePoolParamsL %~ Map.insert sppId stakePoolParams
                     & psRetiringL %~ Map.delete sppId
```
  and `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:611-630` (`shelleyTotalDepositsTxCerts`, `isRegPoolRegistered` filter).
- **Consequence if wrong**: Wrong total-deposits computation -> wrong tx balance requirement -> tx wrongly accepted/rejected.
- **Test vector**: Pool registered with `poolDeposit=500_000_000`. Param later updated to `poolDeposit=600_000_000`. Submit a `RegPool` cert re-registering the same `sppId` (e.g. updating pledge/cost) with zero extra deposit in the tx's balance. Correct: tx balances with zero additional deposit charged; stored deposit for eventual refund remains 500_000_000. A naive implementation charging 600_000_000 again would make a genuinely balanced real-chain tx look imbalanced, or vice versa.
- **Existing golden data**: NONE found (no dedicated golden re-registration-deposit test located; property tests only, e.g. `cardano-ledger/libs/cardano-ledger-test/src/Test/Cardano/Ledger/Constrained/Conway/TxBodySpec.hs:92-100`)

### FEE-16: Pool deposit refund at retirement uses the stored per-pool deposit; if reward account is unregistered, refund goes to treasury instead of being lost
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides the treasury and reward-account balances produced at POOLREAP
- **Applies to**: All eras with `POOLREAP` (Shelley onward)
- **Behaviour**: At epoch boundary, for each pool retiring this epoch, `spsDeposit sps` (the value stored in `StakePoolState` at registration — see FEE-15) is looked up. Pools are split via `Map.partitionWithKey (\stakeCred _ -> isAccountRegistered stakeCred accounts)` into `refunds` (credited to the reward account balance) and `unclaimedDeposits`. The `unclaimed` sum is added to `casTreasury`, not returned to the pool operator by any other means and not burned.
- **Naive-implementation trap**: Assuming pool deposit refund always succeeds (goes to the pool's reward account) — a pool operator can deregister their stake key before pool retirement completes, causing the deposit to permanently go to the treasury instead of their wallet.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs:179-217`
```haskell
    accountRefunds =
      Map.fromListWith (<>)
        [(unAccountId $ spsAccountId sps, spsDeposit sps) | sps <- Map.elems retiringPools]
    (refunds, unclaimedDeposits) =
      Map.partitionWithKey (\stakeCred _ -> isAccountRegistered stakeCred accounts) accountRefunds
    refunded = fold refunds
    unclaimed = fold unclaimedDeposits
  ...
  pure $ PoolreapState
    us {utxosDeposited = utxosDeposited us <-> fromCompact (unclaimed <> refunded)}
    a {casTreasury = casTreasury a <+> fromCompact unclaimed}
```
  Stored deposit source: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:209-210` (`spsDepositL`).
- **Consequence if wrong**: Wrong treasury balance and wrong reward-account balance at epoch boundary -> chain divergence in `NewEpoch`/`POOLREAP`.
- **Test vector**: Pool `p1` registered with deposit 500_000_000, reward account `c1`. Before `p1`'s retirement epoch, deregister `c1` (its own stake key). At `p1`'s retirement epoch: correct behaviour = `casTreasury += 500_000_000`, `c1`'s reward balance unaffected (it doesn't exist). Ground truth: run through `cardano-ledger-test`/`imp-spec` `POOLREAP` tests or reference `db-sync`.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/Combinators.hs:356-394` — `reapPool`, the executable model of this rule: `:381-394` sends the deposit to `casTreasury` when `lookupAccountState` finds no account and to the account balance otherwise. There are **no** hits for `unclaimed` under `eras/shelley/impl/test`; the earlier pointer was wrong. See also FEE-52 for two behaviours the model does not reproduce (per-account `Map.fromListWith (<>)` aggregation, and the deposit-pot reduction using *stored* deposits rather than the current parameter).

### FEE-17: Conway DRep deposit is validated with EXACT equality, not "at least"
- **Severity**: VALIDITY (review 2026-09-03 flags the catalogue's VALIDITY/CONSENSUS-CRITICAL boundary as inconsistently applied here: this is an accept/reject check of the same kind as FEE-23, which is graded CONSENSUS-CRITICAL. Grade preserved pending a catalogue-wide normalisation across 01-45; treat it as accept/reject-divergent.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — exact equality against `ppDRepDeposit` is the accept/reject test for every DRep registration
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `ConwayRegDRep` requires `deposit == ppDRepDeposit` (current param at time of registration) exactly — over- or under-paying both fail with `ConwayDRepIncorrectDeposit`. This differs from the general UTxO balance rule's usual "at least" semantics elsewhere in the ledger, and from the stake-key deposit which is optional to even specify in Conway (see FEE-20).
- **Naive-implementation trap**: Treating DRep deposit like fee/collateral checks (`>=`) rather than strict equality; or treating it as optional like the stake key deposit field.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:210-218`
```haskell
    ConwayRegDRep cred deposit mAnchor -> do
      Map.notMember cred (certState ^. certVStateL . vsDRepsL)
        ?! (injectFailure . ConwayDRepAlreadyRegistered) cred
      deposit
        == ppDRepDeposit
          ?! (injectFailure . ConwayDRepIncorrectDeposit)
            Mismatch { mismatchSupplied = deposit, mismatchExpected = ppDRepDeposit }
```
- **Consequence if wrong**: Tx wrongly accepted (if naive checks `>=`) or wrongly rejected (if naive uses old/rounded param). Also, `drepDeposit = ppDRepDepositCompact` (the *compact* current param) is what's stored — the refund reference value.
- **Test vector**: `ppDRepDeposit = 500_000_000`. Submit `RegDRep` cert with `deposit = 500_000_001`. Correct: rejected with `ConwayDRepIncorrectDeposit`. Ground truth: `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovCert*.hs`.
- **Existing golden data**: `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovCertSpec.hs:80-96` — `it "invalid deposit provided with DRep registration cert"`, which submits `expectedDRepDeposit <+> Coin 10` and expects `ConwayDRepIncorrectDeposit (Mismatch supplied expected)`.

### FEE-18: DRep deposit is never auto-refunded on expiry/inactivity — requires an explicit `UnRegDRep` cert whose refund value must exactly match the stored deposit
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — "an explicit signed transaction from anyone" is wrong: UTXOW requires a witness for the DRep credential itself
- **Deviation**: MUST-INHERIT — auto-refunding an expired DRep changes `VState` contents and account balances
- **Applies to**: Conway, Dijkstra
- **Behaviour**: DRep "expiry" (`drepExpiry`, tracked via `vsNumDormantEpochsL`/`computeDRepExpiryVersioned`) only affects whether the DRep is counted in ratification — an expired/inactive DRep's registration and deposit remain in `vsDReps` indefinitely. The deposit is returned only by submitting `ConwayUnRegDRep cred refund`, and `refund` is checked to equal exactly `drepState ^. drepDepositL` (the stored value), else `ConwayDRepIncorrectRefund`.
- **Naive-implementation trap**: Modelling DRep expiry like a governance-action's automatic epoch-boundary "removed->refunded" lifecycle (FEE-19) — assuming an inactive DRep's deposit is swept back automatically. It is not; it requires an explicit `UnRegDRep` certificate in a transaction. **The GOVCERT rule alone checks only the refund amount, but the DRep credential must still witness the transaction**, enforced one rule up in UTXOW: `getScriptWitnessConwayTxCert` requires the script hash of `ConwayUnRegDRep`'s credential (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:828`) and `getVKeyWitnessConwayTxCert` requires its key hash (`:848`). "Anyone" cannot deregister a DRep; a port that reads GOVCERT in isolation and concludes otherwise would accept a deposit theft.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:234-243`
```haskell
    ConwayUnRegDRep cred refund -> do
      let mDRepState = Map.lookup cred (certState ^. certVStateL . vsDRepsL)
          drepRefundMismatch = do
            drepState <- mDRepState
            let paidDeposit = drepState ^. drepDepositL
            guard (refund /= paidDeposit)
            pure paidDeposit
      isJust mDRepState ?! (injectFailure . ConwayDRepNotRegistered) cred
      failOnJust drepRefundMismatch $ injectFailure . ConwayDRepIncorrectRefund . Mismatch refund
```
- **Consequence if wrong**: A reimplementation that "cleans up" expired DReps and refunds them automatically will diverge on VState contents and on treasury/account balances the moment any DRep goes inactive.
- **Test vector**: Register DRep with 500_000_000 deposit; let `drepActivity` epochs pass with no votes so it expires. Correct: `vsDReps` entry and its stored deposit remain until an explicit `UnRegDRep` with `refund = 500_000_000`. Ground truth: `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovCert*.hs` / `RatifySpec.hs` DRep-expiry tests.
- **Existing golden data**: `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovCertSpec.hs:97-119` — `it "invalid refund provided with DRep deregistration cert"`, the refund-mismatch case. The expiry half (deposit survives inactivity) is still uncovered by an exact golden.

### FEE-19: Governance-action deposit refund at epoch boundary is conditional on the return account still being registered; unclaimed amounts go to treasury
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — decides whether a governance-action deposit returns to the account or falls to the treasury
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `returnProposalDeposits`, run in the `EPOCH` rule over `removedProposals` (enacted or expired governance actions), refunds `gasDeposit gas` to the account keyed by `gasReturnAddr gas`'s credential only if `updateLookupAccountState` finds that credential currently registered in `Accounts`; otherwise the `GovActionId -> Coin` pair is collected into an `unclaimed` map that later flows into the treasury.
- **Naive-implementation trap**: Assuming the deposit-return address in a `ProposalProcedure` is always paid — a proposer can deregister their stake credential between proposing and the action's enactment/expiry, causing the deposit to be silently redirected to the treasury rather than failing or reverting.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:183-197`
```haskell
returnProposalDeposits removedProposals oldAccounts =
  foldr' processProposal (oldAccounts, mempty) removedProposals
  where
    processProposal gas (!accounts, !unclaimed)
      | (Just _accountState, newAccounts) <- updateLookupAccountState addRefund cred accounts =
          (newAccounts, unclaimed)
      | otherwise = (accounts, Map.insert (gasId gas) (gasDeposit gas) unclaimed)
      where
        addRefund = balanceAccountStateL <>~ compactCoinOrError (gasDeposit gas)
        cred = gasReturnAddr gas ^. accountAddressCredentialL
```
  Deposit/return-address storage: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:259-269` (`gasDepositL`, `gasReturnAddrL`, both read off the original `ProposalProcedure`, i.e. fixed at proposal-submission time — same "stored, not current-param" pattern as FEE-14).
- **Consequence if wrong**: Wrong account balances and wrong treasury value at every epoch boundary that enacts or expires a governance action whose proposer deregistered — chain divergence.
- **Test vector**: Submit a `TreasuryWithdrawals` action with `govActionDeposit = 100_000_000_000` and return address credential `c1`. Deregister `c1`'s stake key before the action expires (do not re-register). At expiry epoch: correct = treasury increases by 100_000_000_000 (on top of whatever else moves to treasury that epoch), `c1` balance unaffected. Ground truth: conway `EpochSpec`/`Imp` tests around proposal expiry.
- **Existing golden data**: `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/EpochSpec.hs:416-418` — `it "deposit is moved to treasury when the reward address is not registered"`, whose body is `depositMovesToTreasuryWhenStakingAddressUnregisters` (`:452-`). This is exactly the scenario in the test vector below.

### FEE-20: Conway stake-key registration/deregistration deposit fields are OPTIONAL (`StrictMaybe Coin`) for Shelley-cert backward compatibility — only checked when present
- **Severity**: VALIDITY (review 2026-09-03 flags the catalogue's VALIDITY/CONSENSUS-CRITICAL boundary as inconsistently applied here, alongside FEE-17/22/24; grade preserved pending a catalogue-wide normalisation across 01-45)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — whether the optional deposit field is checked decides acceptance of Shelley-shaped certificates in Conway
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `ConwayRegCert :: Credential Staking -> StrictMaybe Coin -> ConwayDelegCert` and `ConwayUnRegCert` similarly. If `SNothing`, no deposit/refund check runs at all — `forM_ sMayDeposit checkDepositAgainstPParams` simply does nothing on `SNothing`; the account is still registered with deposit = current `ppKeyDepositCompact` regardless (`registerConwayAccount stakeCred ppKeyDepositCompact Nothing`). Only `ConwayRegDelegCert` (register+delegate in one cert) makes the deposit mandatory (a plain `Coin`, not `StrictMaybe`).
- **Naive-implementation trap**: Assuming every Conway registration certificate carries an explicit, always-checked deposit value equal to what's charged. In fact the CBOR-encoded amount is optional (old-style Shelley cert encoding is preserved via `SNothing`), and when omitted the ledger silently uses the current param with no on-cert value to cross-check.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:475-488`
```haskell
data ConwayDelegCert
  = ConwayRegCert !(Credential Staking) !(StrictMaybe Coin)
  | ConwayUnRegCert !(Credential Staking) !(StrictMaybe Coin)
  | ConwayDelegCert !(Credential Staking) !Delegatee
  | ConwayRegDelegCert !(Credential Staking) !Delegatee !Coin
```
  and `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:236-242`
```haskell
    ConwayRegCert stakeCred sMayDeposit -> do
      forM_ sMayDeposit checkDepositAgainstPParams
      Shelley.checkAccountAlreadyRegistered accounts stakeCred
      pure $ certState & certDStateL . accountsL
               %~ registerConwayAccount stakeCred ppKeyDepositCompact Nothing
```
- **Consequence if wrong**: A reimplementer requiring the deposit field to always be present/checked will reject valid Shelley-style certs re-encoded/still-produced in Conway; one that ignores this and always charges a fixed amount could miscompute total deposits if it doesn't separately track that `ConwayRegDelegCert`'s deposit is mandatory and must equal the param too (`checkDepositAgainstPParams deposit` at `Deleg.hs:297`).
- **Test vector**: Submit `ConwayRegCert cred SNothing` in Conway. Correct: registration succeeds, deposit charged = current `ppKeyDepositL`, no on-cert amount to validate. Submit `ConwayRegCert cred (SJust wrongAmount)`: correct = reject with `DepositIncorrectDELEG`/`IncorrectDepositDELEG` (see FEE-21).
- **Existing golden data**: `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/DelegSpec.hs:89` (uses `RegDepositTxCert` with `wrongDeposit`, implying the deposit-present path)

### FEE-21: Protocol-version-gated predicate-failure constructor swap at PV>=11 for incorrect deposits/refunds (same validation, different error type)
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03; deviation re-graded to CLIENT-CONTRACT 2026-09-07 by the consistency sweep
- **Deviation**: CLIENT-CONTRACT — the predicate (`deposit == ppKeyDeposit`, `refund == expectedRefund`) is unchanged across the gate, so the transaction is rejected at both protocol versions and the resulting ledger state is identical; what the gate selects is the constructor inside `ApplyTxError`, which `ConwayApplyTxError` derives `EncCBOR` for and consensus serialises only through `SerialiseNodeToClient`, so a wallet reading the wrong shape is the whole cost.
- **Applies to**: Conway, protocol version boundary at major version 11 (`pvMajor pv > natVersion @10`)
- **Behaviour**: The underlying check (`deposit == ppKeyDeposit`, `refund == expectedRefund`) is unchanged across the boundary, but the predicate failure reported differs: PV <= 10 emits `IncorrectDepositDELEG deposit` (just the bad value, no mismatch structure); PV >= 11 emits `DepositIncorrectDELEG (Mismatch {mismatchSupplied, mismatchExpected})` / `RefundIncorrectDELEG (Mismatch ...)` with richer info. Gated by `hardforkConwayDELEGIncorrectDepositsAndRefunds`.
- **Naive-implementation trap**: A reimplementer building only one error-reporting path (e.g. always the richer `Mismatch` form) will emit CBOR-serialised rejection reasons (in local mempool diagnostics / `ApplyTxError`) that don't match cardano-node's for a still-supported protocol version — mostly a client-tooling/diagnostics mismatch, not a chain-validity mismatch, since both forms reject the tx (this is why severity is INTEROP not CONSENSUS-CRITICAL — accept/reject outcome is identical, only the failure's shape differs).
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:265-267`
```haskell
-- | Starting with protocol version 11, we report incorrect deposit and refunds better
hardforkConwayDELEGIncorrectDepositsAndRefunds :: ProtVer -> Bool
hardforkConwayDELEGIncorrectDepositsAndRefunds pv = pvMajor pv > natVersion @10
```
  and usage at `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:205-217,245-262`.
- **Consequence if wrong**: Only affects code/tooling that pattern-matches on specific predicate-failure constructors (e.g. a reimplemented mempool diagnostic API); does not cause a valid/invalid disagreement.
- **Test vector**: At PV10, submit `RegDepositTxCert` with wrong deposit -> expect `IncorrectDepositDELEG wrongDeposit`. At PV11, identical tx -> expect `DepositIncorrectDELEG (Mismatch wrongDeposit expectedDeposit)`.
- **Existing golden data**: `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/DelegSpec.hs:89-131` (exact PV-conditional expected-failure tests)

### FEE-22: Alonzo collateral sufficiency check is done by cross-multiplication (no division); the reported required-collateral figure uses ceiling division
- **Severity**: VALIDITY (review 2026-09-03 flags the catalogue's VALIDITY/CONSENSUS-CRITICAL boundary as inconsistently applied here — the now-folded FEE-33 stated the same predicate at CONSENSUS-CRITICAL; grade preserved pending a catalogue-wide normalisation across 01-45)
- **Verified**: CONFIRMED by review 2026-09-03; FEE-33 folded in here as a duplicate
- **Deviation**: MUST-INHERIT — the cross-multiplied comparison fixes the collateral boundary wherever `fee * collateralPercentage` is not a multiple of 100
- **Applies to**: Alonzo onward (collateral-percentage check)
- **Behaviour**: The actual pass/fail test is `Val.scale 100 bal >= Val.scale collPerc txfee` — i.e. `bal*100 >= fee*collateralPercentage`, done in Integer, no division at all. Only the informational value embedded in the `InsufficientCollateral` failure computes `rationalToCoinViaCeiling ((collPerc * fee) % 100)` — i.e. `ceiling(fee*collateralPercentage / 100)` — as "the minimum you needed." These two are mathematically equivalent (`bal >= ceil(a/b) <=> bal*b >= a` for integer `b>0`), so the accept/reject boundary itself is correct either way if a reimplementer uses ceiling division consistently — but floor division or a Double-based computation of the reported minimum will produce the wrong number in the rejection message and, if that miscomputed value is then used as the actual comparison target (a natural refactor: "compute required, then compare"), can flip the accept/reject boundary at the exact tie value.
- **Naive-implementation trap**: Implementing "required collateral" via `floor` or `Double` division, and/or performing the boolean check as `bal >= requiredCollateral` computed with floor rounding instead of the ledger's exact cross-multiplication or ceiling — off-by-one at exact tie fractions. **Never use `double`/`float` anywhere in this computation, not even "just for the error message"** (folded in from FEE-33): the reference predicate `100 * balance >= collateralPercentage * fee` is pure integer multiplication with no division and no rational rounding at all, so a port that instead computes `required = ceil(fee * collateralPercentage / 100.0)` in IEEE-754 double precision loses exactness once `fee * collateralPercentage` passes 2^53 (about 9 quadrillion lovelace — far above any real fee, but a real correctness boundary). Use `BigInteger`/exact-rational ceiling division, and prefer reproducing the cross-multiplication for the gating check so the diagnostic path can never become the gate.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:347-363`
```haskell
-- > balance ∗ 100 ≥ txfee txb ∗ (collateralPercent pp)
validateInsufficientCollateral pp txBody bal =
  failureUnless (Val.scale (100 :: Int) bal >= Val.scale collPerc (toDeltaCoin txfee)) $
    InsufficientCollateral bal $
      rationalToCoinViaCeiling $
        (fromIntegral collPerc * unCoin txfee) %. knownNonZero @100
  where
    txfee = txBody ^. feeTxBodyL
    collPerc = pp ^. ppCollateralPercentageL
```
- **Consequence if wrong**: Tx wrongly accepted or rejected at the exact boundary where `fee x collateralPercentage` is not a multiple of 100.
- **Test vector**: `collateralPercentage = 150`, `fee = 333` lovelace. `150 x 333 = 49950`; `49950 / 100 = 499.5` -> correct minimum collateral = 500 (ceiling). `bal = 499`: correct = REJECTED (`499x100=49900 < 49950`). A floor-based reimplementation computing `required = floor(499.5) = 499` and checking `bal >= 499` would WRONGLY ACCEPT this tx. Second tie case (folded in from FEE-33): `collateralPercentage = 150`, `fee = 200_003` -> `150 * 200003 = 30_000_450`, `/100 = 300_004.5` -> reported minimum = **300,005** (ceiling), not 300,004. Ground truth: run these exact `(fee, collateralPercentage, bal)` triples through `cardano-ledger`'s `ALONZO`/`BABBAGE` `UTXO` STS, and cross-check the reported figure against `rationalToCoinViaCeiling` (`Coin.hs:144-145`).
- **Existing golden data**: `cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:92` — `it "Insufficient collateral"`. It is an Imp scenario rather than a fixed numeric golden, so the two tie values above still need vectors of their own.

### FEE-23: Babbage+ collateral sufficiency/equality checks use NET collateral (inputs minus collateral-return output), not gross collateral input sum
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — gross versus net collateral shifts the sufficiency boundary on every Babbage collateral-return transaction
- **Applies to**: Babbage, Conway, Dijkstra
- **Behaviour**: `collAdaBalance` computes `sumAllCoin(collateralInputs) - coin(collateralReturnTxOut)` when a `collateralReturn` output is present (else just the input sum). This net value `bal` is what's used for (a) the `>= ceiling(fee*collPerc/100)` sufficiency check, and (b) the equality check against the optional `totalCollateral` field (`bal == totalCollateral`). Both checks operate on money that will actually leave the collateral inputs, i.e. what's left after subtracting whatever the collateral return sends back to the spender.
- **Naive-implementation trap**: Computing collateral sufficiency/equality against the raw sum of collateral-input coin values, ignoring `collateralReturn`. This is the single most natural mistake once someone adds collateral-return-output support, since Alonzo's model (which has no return output) is `bal = sumAllCoin(collateralInputs)` directly.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Collateral.hs:30-41`
```haskell
collAdaBalance txBody utxoCollateral = toDeltaCoin $
  case txBody ^. collateralReturnTxBodyL of
    SNothing -> colbal
    SJust txOut -> colbal <-> (txOut ^. coinTxOutL @era)
  where
    colbal = sumAllCoin utxoCollateral
```
  used at `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:231-256` for both `validateInsufficientCollateral` and `validateCollateralEqBalance`.
- **Consequence if wrong**: Chain divergence — a reimplementation using gross collateral would require more collateral input value than necessary and reject transactions cardano-node accepts, or accept transactions with insufficient net collateral.
- **Test vector**: `collateralPercentage=150`, `fee=1_000_000`. Required net collateral = `ceiling(150*1_000_000/100) = 1_500_000`. Provide one collateral input worth `10_000_000` ADA-only, with a `collateralReturn` output of `8_500_000` back to the spender. Net = `10_000_000 - 8_500_000 = 1_500_000` = exactly required -> ACCEPTED. A gross-sum implementation would see `10_000_000 >= 1_500_000` (trivially true) but if `totalCollateral` field is also set to `1_500_000`, a gross implementation checking `sum(inputs) == totalCollateral` (`10_000_000 == 1_500_000`) would WRONGLY REJECT a valid tx.
- **Existing golden data**: NONE by exact path found; covered by `eras/babbage/impl/testlib` Utxo specs (not individually confirmed). Note this finding covers the ADA balance only — the *non-ADA* half of Babbage collateral validation is FEE-48.

### FEE-24: `validateTotalCollateral` (script-locked address, non-ADA, sufficiency, totalCollateral/return checks) is skipped entirely when the transaction has zero redeemers — but collateral inputs and the return output are still checked elsewhere
- **Severity**: VALIDITY (review 2026-09-03 flags the catalogue's VALIDITY/CONSENSUS-CRITICAL boundary as inconsistently applied here, alongside FEE-17/20/22; grade preserved pending a catalogue-wide normalisation across 01-45)
- **Verified**: CORRECTED by review 2026-09-03 — "all collateral validation" is too broad: collateral inputs must still resolve in the UTxO, and a collateral-return output is still an output for min-UTxO, max-value-size and bootstrap-attribute purposes
- **Deviation**: MUST-INHERIT — the zero-redeemer gate decides which collateral checks run at all, in both directions
- **Applies to**: Alonzo onward
- **Behaviour**: In `feesOK`, `validateTotalCollateral pp txBody utxoCollateral` (Parts 3-7: the script-locked-address check, the non-ADA check, the sufficiency check, the `totalCollateral`-equality check, and the non-empty-collateral-inputs check) is only invoked `unless (null $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL)` (`Babbage/Rules/Utxo.hs:209-211`). A transaction that sets `collateralInputsTxBodyL`, `collateralReturnTxBodyL`, and/or `totalCollateralTxBodyL` but carries no redeemers (e.g. it only spends native-script or vkey-locked UTxOs) skips those five checks — even a nonsensical `totalCollateral` field that does not match the actual collateral input sum is not validated. **What is not skipped**: collateral inputs are part of `allInputs` and must still resolve in the UTxO (`Shelley.validateBadInputsUTxO utxo allInputs`, `:389-390`, failing with `BadInputsUTxO`), and a collateral-return output is part of `allSizedOutputsTxBodyF`, so it is still subject to min-UTxO (`:399`), `maxValSize` (`:404`) and the bootstrap-attribute size cap (`:407`). See FEE-51.
- **Naive-implementation trap**: Two symmetric mistakes. Applying the five bundled checks unconditionally whenever the fields are present in the tx body, rather than gating on the presence of redeemers — and, having learned that, concluding that a redeemer-less transaction's collateral fields are unvalidated altogether and skipping input resolution or the return output's min-UTxO check.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:203-212`
```haskell
   in sequenceA_
        [ failureUnless (minFee <= theFee) ( ... )
        , -- Part 2: (txrdmrs tx != {} => validateCollateral)
          unless (null $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL) $
            validateTotalCollateral pp txBody utxoCollateral
        ]
```
- **Consequence if wrong**: In one direction, a tx that cardano-node accepts (garbage/inconsistent collateral fields on a redeemer-less tx) is wrongly rejected by a reimplementation that always validates those fields. In the other, a tx cardano-node rejects (`BadInputsUTxO` on an unresolvable collateral input, or `OutputTooSmallUTxO` on an underfunded collateral-return output) is wrongly accepted by one that skips too much.
- **Test vector**: (a) Build a tx with only vkey inputs (no Plutus spends, no redeemers), set `totalCollateral = 999_999_999` and `collateralInputs = {}` (empty!) — normally `NoCollateralInputs` would fire, but since there are no redeemers, `validateTotalCollateral` never even runs, so this passes. The vector holds precisely because an empty set leaves nothing to resolve. (b) The complement: the same redeemer-less tx with `collateralInputs = {someTxIn}` where `someTxIn` is not in the UTxO must still be REJECTED with `BadInputsUTxO`. (c) The same tx with a `collateralReturn` output holding less than its min-UTxO must still be REJECTED with `OutputTooSmallUTxO`. Ground truth: construct all three in `cardano-ledger-test`/Imp.
- **Existing golden data**: NONE located precisely.

### FEE-25: On Phase-2 script failure, the fee actually collected equals net collateral (`collAdaBalance`), added to the fee pot; the return output becomes a real UTxO entry
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the fee actually collected and the collateral-return UTxO entry are ledger state
- **Applies to**: Babbage, Conway, Dijkstra
- **Behaviour**: When a transaction fails Plutus (phase-2) validation, `UTXOS` deletes the collateral inputs from the UTxO set, inserts the `collateralReturn` output (via `collOuts`) as a new UTxO entry at a synthetic `TxIn` (`mkCollateralTxIn`), and adds `collAdaBalance txBody utxoDel` (the net collateral, i.e. gross collateral inputs minus the return output's coin — same quantity as FEE-23) to `utxosFees`. This is explicitly commented `-- NEW to Babbage`.
- **Naive-implementation trap**: Crediting the gross collateral-input sum to fees and discarding the return output, or crediting `totalCollateral` field value instead of independently recomputing net collateral from inputs/return.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:490-501`
```haskell
          let !(utxoKeep, utxoDel) = extractKeys (unUTxO utxo) (txBody ^. collateralInputsTxBodyL)
              UTxO collouts = collOuts txBody
              DeltaCoin collateralFees = collAdaBalance txBody utxoDel -- NEW to Babbage
           in pure $! utxoState
                { utxosUtxo = UTxO (Map.union utxoKeep collouts) -- NEW to Babbage
                , utxosFees = utxosFees utxoState <> Coin collateralFees -- NEW to Babbage
                , ...
                }
```
- **Consequence if wrong**: Wrong post-failure UTxO set (missing the collateral-return UTxO entry, or wrong fee pot total) -> chain divergence on every phase-2-failing transaction with a collateral return.
- **Test vector**: Collateral inputs sum to 10 ADA, collateralReturn output = 8.5 ADA back to spender. On phase-2 failure: correct post-state = new UTxO entry worth 8.5 ADA at the synthetic collateral TxIn, `utxosFees += 1.5 ADA` (not 10 ADA), collateral inputs removed from UTxO. Ground truth: `cardano-ledger-test`/Imp phase-2-failure specs, or `cardano-cli` submit a deliberately-failing Plutus tx on a testnet/emulator and inspect resulting UTxO+fee pot.
- **Existing golden data**: Alonzo-level only — `cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxosSpec.hs:190` (`it "Invalid plutus script fails in phase 2"`). There is **no** Babbage Imp test naming the collateral-return UTxO entry or the net-collateral fee credit (`eras/babbage/impl/testlib/.../Imp/UtxosSpec.hs` has no such `it`), so the Babbage-specific half of this finding is uncovered.

### FEE-26: `Coin` is unbounded signed `Integer`, but the on-chain `CompactForm Coin` is `Word64`
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a uniformly bounded Coin type rejects legitimate negative intermediates and mis-rejects at the `Word64` compaction boundary
- **Applies to**: all eras
- **Behaviour**: `newtype Coin = Coin {unCoin :: Integer}` — arbitrary precision, can go negative via `Val`'s `(<->)` (`x <+> ((-1) <x> y)`) and the `Group`/`Abelian` instance derived via `Sum Integer`. The serialized/in-memory-compact representation `CompactForm Coin = CompactCoin Word64` is bounded; `toCompact`/`integerToWord64` reject negative or >maxBound::Word64 values by returning `Nothing`, and `compactCoinOrError` calls `error` on failure.
- **Naive-implementation trap**: a reimplementer choosing `long`/`Word64`/`BigInteger` uniformly for "Coin" will miss that intermediate ledger-state arithmetic (deltas, MIR, reward calc) is deliberately signed/unbounded `Integer`, while final on-chain values must fit unsigned 64-bit. Using a single bounded type everywhere either panics on legitimate negative intermediates or silently loses the negative-value semantics used for `DeltaCoin`.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:93,148,177-188`
```haskell
newtype Coin = Coin {unCoin :: Integer}
  deriving (Eq, Ord, Enum, NoThunks, Generic, ToJSON, FromJSON, NFData)
  deriving (Show) via Quiet Coin
  deriving (Semigroup, Monoid, Group, Abelian) via Sum Integer
  deriving newtype (PartialOrd, ToCBOR, EncCBOR)
...
instance Compactible Coin where
  newtype CompactForm Coin = CompactCoin {unCompactCoin :: Word64}
  toCompact (Coin c) = CompactCoin <$> integerToWord64 c
...
integerToWord64 c
  | c < 0 = Nothing
  | c > fromIntegral (maxBound :: Word64) = Nothing
  | otherwise = Just $ fromIntegral c
```
- **Consequence if wrong**: incorrect handling of negative intermediate accounting values (e.g. MIR/reward deltas) — either spurious rejection or wraparound.
- **Test vector**: `unCoin (Coin 5 <-> Coin 8) == -3` must hold at the `Coin`/`Val` level; but `toCompact (Coin (-3)) == Nothing`. Ground truth: run in GHCi against `cardano-ledger-core`.
- **Existing golden data**: NONE found.

### FEE-27: `CompactForm Coin` addition/subtraction silently wraps on `Word64` overflow/underflow — no bounds checking
- **Severity**: COSMETIC (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: the wrap is reachable only when a caller invariant is already broken — `Coin.hs:208-210` documents that as the caller's responsibility — and no valid chain state exercises it, so a checked-arithmetic port cannot be observed diverging)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — no valid chain state reaches the wrap, so Bean may bound arithmetic the Haskell leaves unbounded without ever disagreeing on a verdict
- **Applies to**: all eras (account balances, governance-proposal deposit summation)
- **Behaviour**: `addCompactCoin (CompactCoin x) (CompactCoin y) = CompactCoin (x + y)` and `subtractCompactCoin (CompactCoin amount) (CompactCoin source) = CompactCoin $ subtract amount source` operate directly on `Word64` with no overflow/underflow check. The doc comment explicitly warns about this. Used for reward/deposit account balance updates in `Cardano.Ledger.State.Account` and governance-proposal deposit accumulation in `Cardano.Ledger.Conway.Governance.Proposals`.
- **Naive-implementation trap**: a reimplementer who adds bounds-checking (throwing on overflow) where the reference silently wraps (or vice versa) will diverge only in adversarial/edge states — but since ledger code deliberately omits the check and documents it as the caller's responsibility, any code path that can reach these functions with an unchecked subtraction amount larger than the source is a latent divergence point if callers' invariants ever differ between implementations.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:202-218`
```haskell
addCompactCoin :: CompactForm Coin -> CompactForm Coin -> CompactForm Coin
addCompactCoin (CompactCoin x) (CompactCoin y) = CompactCoin (x + y)
...
-- | /Warning/ - Be careful about integer overflow.
-- Amount to be subtracted must be smaller or equal to the value that is being adjusted.
-- This function does not protect against this.
subtractCompactCoin ::
  CompactForm Coin -> CompactForm Coin -> CompactForm Coin
subtractCompactCoin (CompactCoin amount) (CompactCoin source) =
  CompactCoin $ subtract amount source
```
- **Consequence if wrong**: silent wraparound producing a huge `CompactForm Coin` (underflow) or wrapped-small value (overflow) instead of an error — could corrupt account balances if a bean reimplementation's caller invariants ever diverge from the Haskell callers'.
- **Test vector**: `subtractCompactCoin (CompactCoin 10) (CompactCoin 3)` -> wraps to `CompactCoin (3 - 10 :: Word64) = CompactCoin 18446744073709551609`. Ground truth: GHCi, `Data.Word.Word64` wraparound semantics.
- **Existing golden data**: NONE found.

### FEE-28: `DeltaCoin` is a distinct signed newtype used for reserves/treasury/fee deltas each epoch boundary
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the four epoch deltas must sum to exactly zero, so a wrong signed type breaks epoch accounting
- **Applies to**: Shelley onward, `RewardUpdate`, `InstantaneousRewards` (MIR), `CertState`
- **Behaviour**: `newtype DeltaCoin = DeltaCoin Integer`, separate from `Coin`. `fromDeltaCoin (DeltaCoin x) | x < 0 = Nothing | otherwise = Just (Coin x)` — converting a negative `DeltaCoin` to a `Coin` is explicitly rejected. `RewardUpdate` carries `deltaT`, `deltaR`, `deltaF :: DeltaCoin` representing signed movements between treasury/reserves/fee pot at epoch boundary; `StakeAddressesMIR :: Map (Credential Staking) DeltaCoin` lets an MIR certificate move a negative amount out of a stake account. `IncrementalStake.hs:121-122` applies these via `addDeltaCoin (Coin x) (DeltaCoin y) = Coin (x + y)` (unchecked signed add).
- **Naive-implementation trap**: modeling reward-pot/treasury/reserves deltas as unsigned `Coin` (since "money" feels non-negative) will fail to represent legitimate negative deltas (e.g., `deltaR` is negative when reserves shrink after monetary expansion is applied and pool rewards exceed what returns unclaimed — see `deltaR = invert (toDeltaCoin deltaR1) <> toDeltaCoin deltaR2`) and will fail to represent MIR certificates that debit a stake account.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:115-133`; `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:273-276`
```haskell
newtype DeltaCoin = DeltaCoin Integer
  deriving (Eq, Ord, Generic, Enum, NoThunks)
  deriving (Semigroup, Monoid, Group, Abelian) via Sum Integer
...
fromDeltaCoin :: DeltaCoin -> Maybe Coin
fromDeltaCoin (DeltaCoin x)
  | x < 0 = Nothing
  | otherwise = Just $ Coin x
...
{ deltaT = DeltaCoin deltaT1
, deltaR = invert (toDeltaCoin deltaR1) <> toDeltaCoin deltaR2
, deltaF = invert (toDeltaCoin feesSS)
}
```
- **Consequence if wrong**: incorrect reserves/treasury bookkeeping at epoch boundary -> chain divergence in `NewEpoch` accounting invariant (checked via `assert (Val.isZero (dt <> dr <> toDeltaCoin totRs <> df))`, `Shelley/Rules/NewEpoch.hs:235` and `Conway/Rules/NewEpoch.hs:206` — the four deltas must sum to exactly zero every epoch).
- **Test vector**: construct a `RewardUpdate` where `deltaR = DeltaCoin (-1000)` (reserves losing 1000 lovelace) and confirm `deltaT + deltaR + toDeltaCoin totalRewards + deltaF == DeltaCoin 0` is the enforced invariant. Ground truth: `cardano-ledger-core` test suite / `NewEpoch` STS trace tests.
- **Existing golden data**: `cardano-ledger/eras/shelley-test-suite` epoch-boundary reward tests (not individually located in this pass).

### FEE-29: monetary expansion (`rho`) formula — floor rounding, `min 1 eta` cap, and a `d >= 0.8` short-circuit
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — floor rounding and the `min 1 eta` cap fix `rPot` and therefore every reward in the epoch
- **Applies to**: Shelley onward (decentralization param `d` is forced to 0 post-Shelley but the branch remains live code)
- **Behaviour**: `startStep` computes:
```haskell
deltaR1 =
  rationalToCoinViaFloor $
    min 1 eta
      * unboundRational (pr ^. ppRhoL)
      * fromIntegral reserves
d = unboundRational (pr ^. ppDG)
expectedBlocks =
  floor $
    (1 - d) * unboundRational (activeSlotVal asc) * fromIntegral (unEpochSize slotsPerEpoch)
blocksMade = fromIntegral $ Map.foldr (+) 0 b' :: Integer
eta
  | d >= 0.8 = 1
  | otherwise =
      -- We use unsafe division here, because any sane configuration
      -- should never have expectedBlocks anywhere close to zero
      blocksMade % expectedBlocks
```
  `rationalToCoinViaFloor = Coin . floor` — floor, not round or ceiling. `eta` (pool-performance/"actual vs expected blocks" ratio) is capped at 1 via `min 1 eta`, so above-expected block production never inflates monetary expansion beyond the nominal `rho * reserves`. When `d >= 0.8` (high centralization, effectively only relevant to early Shelley/pre-decentralization configs), `eta` is hardcoded to `1` regardless of actual blocks produced, to avoid the "unsafe division" by a near-zero `expectedBlocks`.
- **Naive-implementation trap**: (1) using `round` instead of `floor`; (2) forgetting the `min 1` cap on eta, which matters whenever a pool/network overproduces blocks relative to `expectedBlocks`; (3) missing the `d >= 0.8` branch entirely (harmless once `d=0` post-Shelley in practice, but present in the live formula and exercised by protocol-version/param-set tests).
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:117-138` (`rationalToCoinViaFloor` is `Coin . floor`, `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:141-142`; `expectedBlocks` uses a bare `floor` at `PulsingReward.hs:128`; the `d >= 0.8` test is `>=`, `:134`)
- **Consequence if wrong**: wrong `deltaR1` -> wrong `rPot` -> every downstream pool/leader/member reward for the epoch is wrong -> reward-account balances diverge from the real chain.
- **Test vector**: (a) scale check: `reserves = 13_000_000_000_000_000` lovelace, `rho = 3/1000`, `eta = 1` -> `deltaR1 = floor(3/1000 * 13_000_000_000_000_000) = 39_000_000_000_000` (exact, integral). Note this is 39 * 10^12; FEE-30's worked example uses `deltaR1 = 39 * 10^9`, a different scenario — do not read the two as the same numbers. (b) floor-vs-round boundary: `reserves = 500`, `rho = 11 % 1000` -> exact product `5500/1000 = 5.5` -> floor = 5, naive round-half-even = 6. (c) **`min 1 eta` cap** (previously unpinned): `blocksMade = 1200`, `expectedBlocks = 1000`, `rho = 3/1000`, `reserves = 10^12` -> `eta = 6/5`, correct `deltaR1 = floor(min(1, 6/5) * 3/1000 * 10^12) = 3_000_000_000`; a port that omits the cap gets `3_600_000_000`. (d) **`d >= 0.8` branch** (previously unpinned): `d = 4/5` exactly -> `eta = 1` regardless of `blocksMade`/`expectedBlocks`, because the test is `>=`, not `>`. Ground truth: reproduce via `cardano-ledger-core`'s own `Coin.rationalToCoinViaFloor`.
- **Existing golden data**: NONE as fixed numeric goldens. `cardano-ledger/eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/Rewards.hs:403` and `:566-579` re-implement the formula (`createRUpdOld_`) so a property test can compare two implementations; they assert no concrete number. The path in the previous entry (`eras/shelley/impl/testlib`) was wrong — the file is under `eras/shelley/test-suite/src`.

### FEE-30: treasury cut (`tau`) formula — floor rounding applied to `(fees + deltaR1)`, not to `fees` alone
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the treasury/reward-pot split is ledger state carried forward every epoch
- **Applies to**: Shelley onward
- **Behaviour**: Immediately after `deltaR1` is computed (FEE-29), `startStep` does:
```haskell
Coin rPot = ssFee ss <> deltaR1
deltaT1 = floor $ unboundRational (pr ^. ppTauL) * fromIntegral rPot
_R = Coin $ rPot - deltaT1
```
  The treasury cut `tau` is applied to the combined reward pot `rPot = fees + deltaR1` (fees collected this epoch plus the monetary-expansion amount just floored), not to `fees` alone and not to `reserves`. `deltaT1` uses a bare `floor` (semantically identical to `rationalToCoinViaFloor`). `_R` (funds actually available for pool/member rewards) is `rPot - deltaT1`, a plain `Integer` subtraction (never negative since `tau <= 1` by `UnitInterval` bounds and `deltaT1 <= rPot`).
- **Naive-implementation trap**: computing `treasuryCut` from `reserves * tau` or from `fees * tau` alone (skipping the just-computed `deltaR1` monetary-expansion contribution) is a very natural mistake given the CDDL/spec prose describes rho and tau as "separate" parameters — but they are sequentially dependent: tau's cut is taken from the sum.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:139-141`
- **Consequence if wrong**: wrong treasury/reward-pot split -> treasury balance and every pool/member reward for the epoch diverge from the real chain.
- **Test vector**: `fees = 200_000_000`, `deltaR1 = 39_000_000_000` -> `rPot = 39_200_000_000`; `tau = 1 % 5` -> `deltaT1 = floor(0.2 * 39_200_000_000) = 7_840_000_000`; `_R = 31_360_000_000`. Boundary case: `rPot = 5`, `tau = 3 % 10` -> `1.5` -> floor = 1, round-half-even = 2. Ground truth: reproduce with exact `Ratio`/`floor` directly.
- **Existing golden data**: shelley-test-suite reward tests (same directory as FEE-29); not individually confirmed with exact numbers in this pass.

### FEE-31: `UnitInterval`/`NonNegativeInterval`/`PositiveUnitInterval`/`PositiveInterval` are backed by `Ratio Word64`, not arbitrary-precision `Rational`, and construction can fail with `Nothing`
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the `Word64` bound decides which protocol-parameter updates decode, and the promotion to `Rational` decides their ordering
- **Applies to**: all eras (protocol parameters: `rho`, `tau`, pool margins, `a0`, decentralization `d`, Plutus cost-model interval params, etc.)
- **Behaviour**: `newtype BoundedRatio b a = BoundedRatio (Ratio a)` and all four interval types are `BoundedRatio <Tag> Word64`. `fromRationalBoundedRatio` checks `n < minVal || d < minVal || n > maxVal || d > maxVal = Nothing` after reducing to lowest terms (numerator/denominator of a Haskell `Ratio` are always coprime, denominator > 0), where minVal/maxVal are the bounds of the underlying type (0 and `maxBound::Word64`). `PositiveInterval`/`PositiveUnitInterval` additionally have `minBound = positiveIntervalEpsilon = BoundedRatio (1 % 10^19)` (`maxDecimalsWord64 = 19`) — strictly greater than the smallest representable positive quantity, not a mathematical "> 0" test against arbitrary precision. `Ord` is deliberately implemented by promoting to arbitrary-precision `Rational` first: `instance Integral a => Ord (BoundedRatio b a) where compare (BoundedRatio a) (BoundedRatio b) = compare (promoteRatio a) (promoteRatio b)` with the comment "Deriving Ord instance can lead to integer overflow. We must go through Rational."
- **Naive-implementation trap**: (a) using an unbounded rational/BigDecimal/double for these parameter types will silently accept protocol-parameter values that the real ledger's CBOR decoder would reject as out-of-range, causing divergence on which parameter updates are valid; (b) implementing comparison via straightforward cross-multiplication in a fixed-width type (the same bug the Haskell code explicitly guards against) risks overflow-driven incorrect comparisons for adversarial-but-decodable values close to `maxBound::Word64`.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:295-361,469-557`
```haskell
newtype BoundedRatio b a = BoundedRatio (Ratio a)
instance Integral a => Ord (BoundedRatio b a) where
  -- Deriving Ord instance can lead to integer overflow. We must go through Rational.
  compare (BoundedRatio a) (BoundedRatio b) = compare (promoteRatio a) (promoteRatio b)
fromRationalBoundedRatio r
  | n < minVal || d < minVal || n > maxVal || d > maxVal = Nothing -- protect against overflow
  | otherwise = fromRatioBoundedRatio $ fromInteger n % fromInteger d
  where minVal = toInteger (minBound :: a); maxVal = toInteger (maxBound :: a)
        n = numerator r; d = denominator r
```
- **Consequence if wrong**: chain divergence on protocol-parameter-update validity, and potential incorrect ordering/comparison of interval-typed parameters near the `Word64` boundary.
- **Test vector**: `boundRational @UnitInterval (2 % 3)` -> `Just (2 % 3)`; `boundRational @PositiveUnitInterval 0` -> `Nothing` (doctest at `BaseTypes.hs:324-332`, already an existing golden assertion). Boundary: a rational whose reduced denominator exceeds `maxBound::Word64` (e.g. `1 % (2^64 + 1)`, coprime) -> `boundRational @UnitInterval` must return `Nothing`.
- **Existing golden data**: doctests embedded in `BaseTypes.hs:322-332` (`boundRational @UnitInterval $ 2 % 3` etc.) — runnable via `cabal test --test-options=--doctest` or `doctest` directly on this module.

### FEE-32: ada cannot be minted — enforced structurally by the `Mint` field's type, not by a runtime check
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the mint field's type is what rejects an ada-minting encoding at decode time, before any rule runs
- **Applies to**: Mary era onward (introduction of multi-asset/mint field)
- **Behaviour**: `newtype MultiAsset = MultiAsset (Map PolicyID (Map AssetName Integer))` (`cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:159`), where `PolicyID` is `newtype PolicyID = PolicyID {policyID :: ScriptHash}` — a script hash. The transaction body's mint field is typed `mintTxBodyL :: Lens' (TxBody l era) MultiAsset` (`Mary/TxBody.hs:71`) and in Conway `ctbrMint :: MultiAsset` (`Conway/TxBody.hs:399`). Ada/lovelace is represented exclusively by the separate `Coin` component of `Value`/`MaryValue` (`MaryValue Coin MultiAsset` — ada amount is never keyed by a `PolicyID`, and ada has no associated script/policy at all). There is consequently no bit pattern in a validly-typed `Mint` field that represents "mint N ada" — it is excluded by the type's structure (no ada slot exists in `MultiAsset`), not by a validation rule that could in principle be forgotten or mis-implemented. The CDDL grammar for `multiasset<...>` requires each key to be a `policy_id = script_hash`, giving no encoding for "no policy / ada" either, so this is excluded at the schema level too.
- **Naive-implementation trap**: a reimplementer might look for (and fail to find, or worse, invent) an explicit "ada policy ID" sentinel/guard in transaction validation. There is none to port — the invariant is enforced entirely by the mint field's type (`MultiAsset`, not `Value`/`MaryValue`), so getting this right just means giving the mint field the correctly restrictive type, not adding a runtime check. A reimplementer who instead designs their own `Mint` representation as a general `Value`-like type (coin + assets) "for symmetry" makes ada-minting representable in-memory and must then invent the missing runtime rejection rule themselves, with no reference predicate-failure/protocol-version-gating to copy.
- **Evidence**: `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:138,159`; `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/TxBody.hs:71`; `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:399`
```haskell
newtype PolicyID = PolicyID {policyID :: ScriptHash}
newtype MultiAsset = MultiAsset (Map PolicyID (Map AssetName Integer))
...
mintTxBodyL :: Lens' (TxBody l era) MultiAsset
```
- **Consequence if wrong**: if a Java reimplementation instead types the mint field as a general `Value` (allowing an ada component) and merely adds a runtime check to reject non-zero ada mint, a malformed/malicious CBOR blob that would fail to decode against the real ledger's CDDL (mint field has no ada slot at all) might successfully decode in the reimplementation and require an extra explicit check to reject — a decode-time vs validate-time discrepancy, and a possible DoS/parsing divergence surface.
- **Test vector**: attempt to CBOR-decode a mint field CBOR map that includes a top-level ada-like entry outside the `PolicyID -> AssetName -> Integer` structure — must fail to decode under the real CDDL, not merely fail semantic validation. Ground truth: the mint-field CDDL under `cardano-ledger/eras/*/impl/cddl/data/`, and the `cuddle`/CDDL conformance tests in the repo.
- **Existing golden data**: `cardano-ledger/eras/mary/impl/cddl/data/mary.cddl` (Conway: `cardano-ledger/eras/conway/impl/cddl/data/conway.cddl`) — the `multiasset` grammar itself is the "golden" proof of this structural exclusion. The previously cited `eras/mary/impl/cddl-files/mary.cddl` does not exist.

### FEE-33: Folded into FEE-22
- **Severity**: FOLDED
- **Verified**: REFUTED by review 2026-09-03
- **Deviation**: n/a — folded into FEE-22
- **Applies to**: n/a — see FEE-22.
- **Behaviour**: This was not a distinct rule: it restated FEE-22's predicate (`Alonzo/Rules/Utxo.hs:347-363`) with a second numeric example and a "never use `double`" caution. Both now live in FEE-22 — the `fee = 200_003 -> 300,005` tie in its test vector, the floating-point caution in its trap paragraph.
- **Naive-implementation trap**: see FEE-22.
- **Evidence**: see FEE-22.
- **Consequence if wrong**: see FEE-22.
- **Test vector**: see FEE-22.
- **Existing golden data**: see FEE-22.

### FEE-34: `Coin` CBOR decode of the base type only ever reads `Word64`, never arbitrary-precision — a decoded `Coin` is implicitly bounded even though the type is `Integer`
- **Severity**: CONSENSUS-CRITICAL (re-graded from INTEROP by review 2026-09-03: this is the same class as FEE-12 — decode-time acceptance of bytes the reference rejects; a block containing a negative or bignum `Coin` is invalid, `Coin.hs:108-109`)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a negative or bignum `Coin` must fail to decode rather than reach validation
- **Applies to**: all eras
- **Behaviour**: `instance FromCBOR Coin where fromCBOR = Coin . toInteger <$> Plain.decodeWord64` and `instance DecCBOR Coin` delegates to the same. Despite `Coin`'s Haskell representation being unbounded `Integer` (allowing negative/huge intermediate values in-memory, FEE-26/FEE-28), any `Coin` value that arrives over the wire (transaction outputs, fee field, deposits, etc.) is decoded strictly as a CBOR-encoded `Word64` — so on-chain/wire `Coin` values are always in `[0, 2^64-1]`; negative or >`Word64::maxBound` values are simply not decodable at the CBOR layer, independent of any later semantic/business-rule check.
- **Naive-implementation trap**: a reimplementer who models the wire `Coin` decoder as "read a CBOR bignum/arbitrary integer, then separately validate range" instead of "read exactly a CBOR unsigned integer (major type 0)" may accept CBOR encodings (e.g. CBOR negative integers, major type 1, or CBOR bignums) that the reference decoder rejects outright as a parse error rather than a semantic validation error — a decode-time vs validate-time divergence.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:108-113`
```haskell
instance FromCBOR Coin where
  fromCBOR = Coin . toInteger <$> Plain.decodeWord64

instance DecCBOR Coin where
  decCBOR = fromPlainDecoder fromCBOR
  {-# INLINE decCBOR #-}
```
- **Consequence if wrong**: a malformed transaction (e.g., ada amount encoded as CBOR negative integer or bignum) that should fail to even parse might parse successfully in the reimplementation, shifting a hard decode failure into a semantic-validation code path (or worse, being silently accepted if validation logic doesn't defend against it).
- **Test vector**: CBOR bytes for the negative integer `-5` (major type 1) in a `Coin` position must fail to decode entirely, not decode to `Coin (-5)` or get clamped to `Coin 0`. Ground truth: `Plain.decodeWord64`/`cardano-ledger-binary`'s CBOR decoder behavior on major-type-1 input where a `Word64` (major type 0) is expected.
- **Existing golden data**: `cardano-ledger/eras/mary/impl/test/Test/Cardano/Ledger/Mary/ValueSpec.hs:54-55` — `prop "Negative Coin fails to deserialise for all eras"` (`roundTripCborRangeFailureExpectation (natVersion @0) maxBound (Coin i)` over `Negative i`). The earlier "NONE found" was wrong. No test pins the CBOR-bignum case specifically.

### FEE-35: Conway reference-script fee tiering — exact exponential formula, per-tier `floor`, hardcoded 25,600-byte tier and 1.2x multiplier
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03 (the finding stands; its coverage claim and its floating-point claim did not — see the test vector)
- **Deviation**: MUST-INHERIT — the per-tier floor sets the exact minimum fee for any transaction above 25,600 reference-script bytes
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `getConwayMinFeeTx pp tx refScriptsSize = alonzoMinFeeTx pp tx <+> refScriptsFee`, where `refScriptsFee = tierRefScriptFee multiplier sizeIncrement refScriptCostPerByte refScriptsSize`. `tierRefScriptFee` walks tiers of `sizeIncrement` bytes each, multiplying the per-byte price by `multiplier` at every tier boundary, and takes a single `floor` only at the very end for the currently-partial (final) tier:
```haskell
tierRefScriptFee multiplier sizeIncrement
  | multiplier <= 0 || sizeIncrement <= 0 = error "Size increment and multiplier must be positive"
  | otherwise = go 0
  where
    go !acc !curTierPrice !n
      | n < sizeIncrement =
          Coin $ floor (acc + toRational n * curTierPrice)
      | otherwise =
          go (acc + sizeIncrementRational * curTierPrice) (multiplier * curTierPrice) (n - sizeIncrement)
    sizeIncrementRational = toRational sizeIncrement
```
  `multiplier = 1.2`, `sizeIncrement = 25_600` bytes (both hardcoded — see FEE-36). Each full tier's *exact* Rational contribution (`sizeIncrement * curTierPrice`) is accumulated in `acc` (never individually rounded); only the running total for the final, partial tier is floored, once, at the end. `refScriptCostPerByte` (the base/tier-0 price) is the one genuinely updatable parameter, `ppMinFeeRefScriptCostPerByteL`.
- **Naive-implementation trap**: rounding (flooring) the fee contribution of *each* tier separately before summing, instead of accumulating exact Rationals across all completed tiers and flooring only once at the very end for the partial final tier. Also: computing `multiplier^tierIndex * basePrice` via floating point instead of exact `Rational` repeated multiplication. NOTE (review 2026-09-03): the previous claim that "floating-point drift compounds tier over tier" is **not demonstrable at mainnet parameters** — for base 15, multiplier 6/5 and every size in `0..204800`, a `double` accumulator floors to the same integer as the exact rational (checked exhaustively). Keep exact rational arithmetic as hygiene and as protection against non-mainnet parameter choices, not as a demonstrated divergence; the per-tier flooring error below is the one that actually bites.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Tx.hs:100-141`
- **Consequence if wrong**: Fee mismatch on any Conway/Dijkstra tx using more than one tier's worth (>25,600 bytes) of total reference-script size -> tx wrongly accepted (fee too low, chain divergence) or wrongly rejected (fee computed too high).
- **Test vector**: The existing 3/2 golden anchors the formula but **cannot detect per-tier flooring**, because at those parameters every full-tier contribution `25600 * 15 * (3/2)^k` is a whole number (384000, 576000, 864000, 1296000, 1944000, 2916000, ...), so flooring each tier changes nothing. Use it as the anchor and add a discriminating case:
  - **Anchor (existing golden).** `multiplier = 1.5`, `sizeIncrement = 25_600`, `basePrice = 15`: sizes `[0, 25600, 51200, 76800, 102400, 128000, 153600, 179200, 204800]` -> fees `[0, 384000, 960000, 1824000, 3120000, 5064000, 7980000, 12354000, 18915000]`. Hand-check at `n = 51200` (exactly 2 tiers): tier 1 = `25600*15 = 384000`; tier 2 price = `1.5*15 = 22.5`, contributing `25600*22.5 = 576000`; total `960000`.
  - **Per-tier-flooring discriminator, at mainnet-shaped parameters.** `multiplier = 6/5` (the real constant, FEE-36), `sizeIncrement = 25_600`, `basePrice = 15`, `size = 153_600` (exactly 6 tiers): the exact sum is `95327232/25 = 3,813,089.28`, so a single final floor gives **3,813,089**, while flooring each tier gives **3,813,088** (tier 5 contributes `3981312/5`, tier 6 contributes `23887872/25`; both have fractional parts that a per-tier floor discards). At `size = 204_800`: **6,335,648** correct versus **6,335,646** per-tier.
  - **Tier-boundary pricing.** `multiplier = 1.2`, `sizeIncrement = 25_600`, `basePrice = 15`: `n = 25599 -> 383,985`; `n = 25600 -> 384,000`; `n = 25601 -> 384,018` (byte 25601 is priced at the *second* tier's `18` per byte, not the first tier's `15`). Note the loop's `n < sizeIncrement` guard makes `>` and `>=` produce identical results for every `n`, so 384,018 discriminates tier-price advance, not the comparison operator.
  - **Degenerate case (existing property).** With `multiplier = 1`, `tierRefScriptFee 1 sizeIncrement baseFee size === Coin (floor (fromIntegral size * baseFee))` — pure linear, no tiering effect. A fractional base makes it discriminating too: `multiplier = 1`, `sizeIncrement = 10`, `basePrice = 1/3`, `size = 25` -> exact `25/3`, single floor **8**, per-tier floors `3+3+1 = 7`.
  Ground truth: `tierRefScriptFee` itself, directly runnable.
- **Existing golden data**: `cardano-ledger/eras/conway/impl/test/Main.hs:60-63` — `it "tierRefScriptFee"`, the exact nine-value table above (all nine recomputed and confirmed by review), plus the linear-growth QuickCheck property at `:57-59`. Nothing in the tree exercises per-tier flooring or the 6/5 multiplier.

### FEE-36: `ppRefScriptCostMultiplierG` (1.2x) and `ppRefScriptCostStrideG` (25,600 bytes) are HARDCODED CONSTANTS disguised as protocol-parameter accessors — not updatable via governance
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the 1.2x multiplier and 25,600-byte stride are inputs to that minimum fee, and no CBOR field can change them
- **Applies to**: Conway, Dijkstra (same mechanism as FEE-37, different constants and different consumers — read the two together)
- **Behaviour**: Despite living in the `ConwayEraPParams` typeclass alongside genuinely updatable fields, `ppRefScriptCostMultiplierG` and `ppRefScriptCostStrideG` are `SimpleGetter`s (read-only, `...G` suffix, not `...L` Lens suffix) whose instance implementation *ignores the actual `PParams` value entirely* and returns a compile-time constant:
```haskell
ppRefScriptCostMultiplierG = L.to . const . fromJust $ boundRational 1.2
ppRefScriptCostStrideG = L.to . const $ knownNonZeroBounded @25_600
```
  `L.to . const` means: no matter what `PParams` instance is passed in, always return `1.2` / `25_600`. There is no `PParamsUpdate` field, no CBOR encoding, and no `ppUpdate` entry for either — they cannot be changed by any protocol-parameter-update governance action, ever, for the life of the Conway/Dijkstra era. Confirmed by the CHANGELOG: earlier field names `refScriptCostMultiplier`/`refScriptCostStride` (which read like real fields) were explicitly *removed* and replaced with the `...G`-suffixed hardcoded getters.
- **Naive-implementation trap**: A reimplementer who sees these values are read via `pp ^. ppRefScriptCostMultiplierG` (lens-application syntax identical to every other, genuinely-updatable, protocol parameter) will naturally model them as real fields in their own `PParams`/`ProtocolParamUpdate` structure and CBOR-decode them from a governance `ParameterChange` action — silently accepting a protocol-parameter update that the real ledger's CDDL has no slot for, and diverging the moment any such (illegitimate) update is ever attempted, or simply carrying dead/unused mutable state that could drift from the real hardcoded values.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:197-198,984-985`; the `PParamUpdate` table at `:1273-1345` contains no tag for either (the only reference-script fee entry is `minFeeRefScriptCostPerByte` at `PParamUpdate 33`, `:1345`); changelog confirmation `cardano-ledger/eras/conway/impl/CHANGELOG.md:251-260` (release 1.20.0.0: "Removed: `refScriptCostMultiplier`, `refScriptCostStride` ... Added: `ppRefScriptCostMultiplierG`, `ppRefScriptCostStrideG`") — the changelog is documentation, the code above is the ground truth. Haskell's `1.2 :: Rational` is exactly `6/5`, not a binary float.
- **Consequence if wrong**: If a reimplementer treats these as governance-updatable and a legitimate cardano-node network somehow signals a change to them (impossible on real cardano-node, since there's no CBOR field for it), OR more realistically if the reimplementer's hardcoded defaults ever drift from `1.2`/`25_600` due to a copy-paste/config error, every Conway+ reference-script fee calculation involving more than one tier diverges — see FEE-35.
- **Test vector**: Attempt to CBOR-decode a `ParameterChange` governance action whose `PParamsUpdate` map contains an entry for "refScriptCostMultiplier" or "refScriptCostStride" (by analogy with the CBOR key index used for `minFeeRefScriptCostPerByte`, index 33) — must fail to decode / must be ignored, since no such `ppUpdate` mapping exists for these two fields. Ground truth: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs` `PParamUpdate` table (search for `ppUpdate = Just` entries — neither multiplier nor stride appears).
- **Existing golden data**: NONE found as a dedicated negative-decode test; the absence of a `PParamUpdate` entry is itself the evidence.

### FEE-37: `ppMaxRefScriptSizePerTxG` (204,800 bytes) and `ppMaxRefScriptSizePerBlockG` (1,048,576 bytes) are ALSO hardcoded constants, not real protocol parameters
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the 204,800 and 1,048,576 caps are the accept/reject boundary for a transaction and a block
- **Applies to**: Conway, Dijkstra (same mechanism as FEE-36 — read the two together)
- **Behaviour**: Same pattern as FEE-36 — `ppMaxRefScriptSizePerTxG = L.to . const $ 200 * 1024` (= 204,800 bytes) and `ppMaxRefScriptSizePerBlockG = L.to . const $ 1024 * 1024` (= 1,048,576 bytes), both `SimpleGetter`s that ignore the actual `PParams` argument. These bound `txNonDistinctRefScriptsSize` per-transaction (`ConwayTxRefScriptsSizeTooBig` check in the `LEDGER` rule) and the cumulative reference-script size across an entire block (`BodyRefScriptsSizeTooBig` check in `BBODY`), respectively.
- **Naive-implementation trap**: Same as FEE-36 — modeling these as genesis-configurable or governance-updatable protocol parameters (their naming convention and typeclass placement strongly suggest this) rather than fixed constants baked into the Conway/Dijkstra era implementation.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:195-196,982-983`; usage at `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:472-487` (`validateRefScriptSize`, `ConwayTxRefScriptsSizeTooBig`; the comparison is `<=` at `:481`) and `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:339-364` (`validateBodyRefScriptsSizeTooBig`, `BodyRefScriptsSizeTooBig`)
- **Consequence if wrong**: A tx or block just over/under either hardcoded threshold would be wrongly accepted or rejected if a reimplementer sources these from a config file that could ever diverge from the true constants, or if they mistakenly wire them to a governance-updatable parameter path.
- **Test vector**: A transaction whose `txNonDistinctRefScriptsSize` (FEE-38) is exactly `204800` bytes must PASS (`<=` inclusive, `Mismatch {mismatchSupplied = totalRefScriptSize, mismatchExpected = maxRefScriptSizePerTx}`); `204801` bytes must FAIL with `ConwayTxRefScriptsSizeTooBig`. Ground truth: `validateRefScriptSize` directly.
- **Existing golden data**: `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/LedgerSpec.hs:56-75` — `it "TxRefScriptsSizeTooBig"`, which reads `pp ^. ppMaxRefScriptSizePerTxG` and builds `maxRefScriptSizePerTx \`div\` size + 1` reference scripts, then expects the `Mismatch`. Block level: `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/BbodySpec.hs:43` (`it "BodyRefScriptsSizeTooBig"`). Neither sits exactly on the `204800`/`204801` boundary, so the boundary vector above is still worth writing; the earlier "NONE found" was wrong.

### FEE-38: `txNonDistinctRefScriptsSize` double-counts a reference script used by two different UTxO entries, but dedups an input that is both a spending input and a reference input
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the non-distinct sum feeds both `minFee` and the size cap, so deduplicating changes the fee owed
- **Applies to**: Conway, Dijkstra (reference-script size accounting for fees, FEE-35, and for the size caps, FEE-37)
- **Behaviour**: `txNonDistinctRefScriptsSize utxo tx = getSum $ foldMap (Sum . originalBytesSize . snd) refScripts`, where `refScripts` is computed from `getReferenceScriptsNonDistinct utxo inputs` and `inputs = referenceInputsTxBodyL \`Set.union\` inputsTxBodyL`. The name is explicit and there is an in-source doc comment: "Duplicate scripts will be counted as many times as they occur, since there is never a reason to include an input with the same reference script." So if two distinct `TxIn`s (whether in the spending-inputs set or the reference-inputs set) both happen to carry the *same* script (byte-identical or otherwise), that script's byte size is counted TWICE toward both the fee (FEE-35) and the size caps (FEE-37). The `Set.union` of `referenceInputsTxBodyL` and `inputsTxBodyL` DOES deduplicate the case where the exact same `TxIn` appears in both sets (as reference input and again as a spending input) — that specific overlap is counted only once.
- **Naive-implementation trap**: Assuming reference-script size accounting deduplicates by script hash/content (the "obviously correct" thing to do, since there's no reason to pay twice for the same bytes) — the real ledger deliberately does NOT do this dedup (beyond the input-set-overlap case), so a reimplementer's "smarter" deduplicated total would be systematically lower than the real ledger's for any tx referencing the same script from two different UTxOs, both underpricing the fee and under-counting toward the size caps.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:160-170`
```haskell
-- | Calculate the total size of reference scripts used by the transactions. Duplicate
-- scripts will be counted as many times as they occur, since there is never a reason to
-- include an input with the same reference script.
--
-- Any input that appears in both regular inputs and reference inputs of a transaction is
-- only used once in this computation.
txNonDistinctRefScriptsSize :: (EraTx era, BabbageEraTxBody era) => UTxO era -> Tx l era -> Int
txNonDistinctRefScriptsSize utxo tx = getSum $ foldMap (Sum . originalBytesSize . snd) refScripts
  where
    inputs = (tx ^. bodyTxL . referenceInputsTxBodyL) `Set.union` (tx ^. bodyTxL . inputsTxBodyL)
    refScripts = getReferenceScriptsNonDistinct utxo inputs
```
- **Consequence if wrong**: Fee underpayment (tx wrongly accepted with too-low a fee, or wrongly rejected as `FeeTooSmallUTxO` if a reimplementer's own minFee is computed with dedup and it's cross-checked against a correctly-computed real fee) and incorrect size-cap enforcement (FEE-37) for any tx that references the same script bytes from two distinct UTxO entries.
- **Test vector**: Two different UTxO entries (`TxIn1`, `TxIn2`, distinct), each holding an identical 10,000-byte reference script; tx spends/references both. Correct `txNonDistinctRefScriptsSize = 20,000` (counted twice), NOT `10,000` (deduplicated). Ground truth: `txNonDistinctRefScriptsSize` directly.
- **Existing golden data**: NONE found as a dedicated unit test; property-testable directly against the function.

### FEE-39: Block-level reference-script size accounting is protocol-version-gated: independent per-tx sums (PV<=10) vs. a running intra-block UTxO accumulator (PV>10)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the PV10/PV11 accounting switch decides BBODY validity for a block whose transaction references a UTxO created earlier in it
- **Applies to**: Conway (PV 9-10 vs PV 11+), Dijkstra
- **Behaviour**: `totalRefScriptSizeInBlock` computes the block-wide reference-script total used against `ppMaxRefScriptSizePerBlockG` (FEE-37) differently depending on protocol version:
```haskell
totalRefScriptSizeInBlock protVer txs (UTxO utxo)
  | pvMajor protVer <= natVersion @10 =
      getSum $ foldMap' (Monoid.Sum . txNonDistinctRefScriptsSize (UTxO utxo)) txs
  | otherwise =
      snd $ F.foldl' accum (utxo, 0) txs
  where
    accum (!accUtxo, !accSum) tx =
      let updatedUtxo = accUtxo `Map.union` unUTxO toAdd
          toAdd
            | Phase2Valid <- tx ^. isPhase2ValidTxL = txouts $ tx ^. bodyTxL
            | otherwise = collOuts $ tx ^. bodyTxL
       in (updatedUtxo, accSum + txNonDistinctRefScriptsSize (UTxO accUtxo) tx)
```
  At PV<=10, every transaction's `txNonDistinctRefScriptsSize` is computed against the SAME starting-of-block `utxo` snapshot, independently, then summed — a tx cannot reference a script created by an earlier tx *within the same block* for this size accounting (that output wouldn't exist in the starting `utxo` yet, so referencing it would actually fail resolution elsewhere; this branch is effectively a simple sum over independently-evaluated per-tx sizes). At PV>10, the accumulator `accUtxo` is updated after each tx with that tx's outputs (`txouts` if phase-2-valid, else its `collOuts`/collateral-return output if phase-2 invalid — mirroring the real post-tx UTxO state, FEE-25), so `txNonDistinctRefScriptsSize` for a later tx in the block sees a UTxO that includes earlier same-block txs' outputs, allowing correct sizing when a later tx references a script that only came into existence earlier in the same block.
- **Naive-implementation trap**: Implementing only one of the two accounting strategies uniformly across all protocol versions — using the static-snapshot approach at PV11+ would under/over-count (or crash on lookup failure) reference scripts created earlier in the same block; using the accumulating approach at PV<=10 would (if such same-block chaining were even possible pre-PV11) diverge from the historically-validated chain state at that protocol version.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:366-379` (the version gate is `pvMajor protVer <= natVersion @10` at `:369`)
- **Consequence if wrong**: Chain divergence in `BBODY` rule block validation, specifically for blocks containing a transaction that references (as a reference input) a UTxO created earlier in the very same block by another transaction, at protocol versions straddling this PV10/PV11 boundary.
- **Test vector**: Block with two transactions: `tx1` creates an output holding a reference script; `tx2` (later in the block) references that exact output as a reference input. At PV11+: correct `totalRefScriptSizeInBlock` includes `tx2`'s use of that script (found via the accumulated `accUtxo`). At PV<=10: same block structure evaluated against the pattern above (verify whether `tx2` can even validly reference `tx1`'s output at this PV — if resolution fails elsewhere, this size-accounting difference is moot for that specific case, but the code path itself is real and version-gated). Ground truth: `cardano-ledger/eras/conway/impl/testlib` `Bbody`/`Imp` specs bracketing the PV10->11 hard fork boundary (not located by exact file/line in this pass).
- **Existing golden data**: `cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/BbodySpec.hs:86` — `it "BodyRefScriptsSizeTooBig with reference scripts in the same block"`, guarded by `whenMajorVersionAtLeast @11`, which is exactly the PV11 accumulator branch — and `:122` (`it "totalRefScriptSizeInBlock"`). The earlier "NONE located precisely" was wrong.

### FEE-40: The transaction "size" used for both `minFeeTx` and `maxTxSize` is a synthetic re-serialization — distinct from the real on-chain (segwit) encoding AND from the mempool-submission encoding
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the protocol version does NOT change any component's encoding (body, witnesses and aux data are `MemoBytes`, which re-emit their stored bytes), and the mempool encoding is longer by exactly one byte, not "at least" one
- **Deviation**: MUST-INHERIT — the synthetic re-serialisation is the size that both `minFeeTx` and `maxTxSize` key off
- **Applies to**: All eras from Shelley onward (Alonzo+ additionally drops the `IsValid` byte)
- **Behaviour**: `sizeTxF` (used by both `shelleyMinFeeTx`/`alonzoMinFeeTx`'s `<×>` term, FEE-01-equivalent formula, AND by `validateMaxTxSizeUTxO`'s `txSize <= maxTxSize` check) is defined as:
```haskell
sizeShelleyTxF = to $ errorFail . integralToBounded . LBS.length . serialize (eraProtVerLow @era) . toCBORForSizeComputation
toCBORForSizeComputation ShelleyTx {stBody, stWits, stAuxData} =
  encodeListLen 3 <> encCBOR stBody <> encCBOR stWits <> encodeNullStrictMaybe encCBOR stAuxData
```
  (Alonzo/Babbage/Conway/Dijkstra versions are structurally identical, explicitly omitting the `atIsPhase2Valid`/`IsValid` field "for compatibility with Mary" — see `toCBORForSizeComputation`'s haddock at `Alonzo/Tx.hs:488`.) This is a THIRD, distinct CBOR shape from (a) the actual on-chain block encoding, where transactions are "deconstructed using segwit" (bodies, witness sets, and aux data stored in three separate block-level segregated sequences, not as a per-tx 3-tuple), and (b) `toCBORForMempoolSubmission`, the encoding used "for transmission from node to node, or from wallet to node" — the in-source comment states explicitly: "this serialisation is neither the serialisation used on-chain... nor the serialisation used for computing the transaction size."
  **The components' bytes never change, so the difference is purely the wrapper.** Body, witnesses and aux data are all `MemoBytes` (`Alonzo/TxBody.hs:217`, `Alonzo/TxWits.hs:269`, `Alonzo/TxAuxData.hs:329`, `Conway/TxBody.hs:320, 624`), whose `EncCBOR` instance emits the **original stored bytes**; the comment at `Alonzo/Tx.hs:430-431` says as much ("the only work we do in this function is concatenating"). Consequently the `eraProtVerLow` argument passed to `serialize` affects only the synthetic wrapper and **cannot change any component's length** — the earlier claim that it matters "whenever an era spans multiple protocol versions with different CBOR encoding rules for body/wits/auxdata internals" is wrong, and the PV9/PV12 `MultiAsset` gating of FEE-10 is a *decoder* property with no effect on this size. Arithmetically: `sizeTxF = 1 (list header) + |body bytes| + |witness bytes| + (|aux-data bytes| or 1 for the `0xf6` null)`; the Alonzo+ mempool encoding is **exactly one byte longer** (the `IsValid` boolean; the CBOR list header stays one byte for both length 3 and length 4); the block's segwit sequences carry the very same component bytes, differently framed.
- **Naive-implementation trap**: Computing "transaction size" for fee/maxTxSize purposes as `len(raw tx bytes as received from the network or as stored in the block)` — this is the single most natural implementation choice, and it is WRONG: the reference re-serializes body+wits+auxdata into a synthetic 3-element list, dropping `IsValid`. Take the size from the component byte spans plus the synthetic wrapper, not from the received frame. Do **not**, however, try to model a protocol-version-dependent component encoding here: there is none.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Tx.hs:151-173`; `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:432-490` (`toCBORForSizeComputation`, `toCBORForMempoolSubmission` comment); `cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:286-309`; `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core/Era.hs:182-183` (`eraProtVerLow`); consumers at `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:570-583` (`validateMaxTxSizeUTxO`, using the same `tx ^. sizeTxF`)
- **Consequence if wrong**: Systematic fee/size-limit divergence on every single transaction with a non-empty `IsValid`-carrying encoding difference (Alonzo+) or any transaction near the `maxTxSize` boundary — since both `minFeeTx` and `maxTxSize` key off exactly this same synthetic byte count, an off-by-a-few-bytes discrepancy here corrupts the two most fundamental validity checks in the entire ledger.
- **Test vector**: Construct a minimal Alonzo+ transaction and compare its `toCBORForMempoolSubmission` length (4-element list, `IsValid` included) against `tx ^. sizeTxF` (3-element list, `IsValid` omitted). The two must differ by **exactly 1 byte** — the `IsValid` boolean — because the list header is one byte at both lengths 3 and 4 and the three components contribute identical bytes to both encodings. `sizeTxF`'s (smaller) value is the one that determines both the minimum fee and the `maxTxSize` boundary. A port whose two numbers differ by anything other than 1 has mis-modelled a component encoding.
- **Existing golden data**: NONE found as a dedicated size-discrepancy test; `eras/alonzo/impl/test`/`eras/shelley/impl/test` roundtrip/serialization tests exercise both encodings separately but not their length difference.

### FEE-41: Plutus script execution-unit fee (`txscriptfee`) rounds with CEILING on the combined mem+step cost — opposite rounding direction from the reference-script tier fee (FEE-35, floor) and monetary expansion (floor)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — ceiling of the combined mem+step cost sets the script fee to the lovelace
- **Applies to**: Alonzo onward (part of every `minFeeTx` calculation once any redeemer exists)
- **Behaviour**: `txscriptfee Prices {prMem, prSteps} ExUnits {exUnitsMem = m, exUnitsSteps = s} = Coin $ ceiling $ (fromIntegral m * unboundRational prMem) + (fromIntegral s * unboundRational prSteps)`. The memory-unit cost and step-unit cost are each computed as exact `Rational` products (`ExUnits` count times the `UnitInterval`-typed price-per-unit), SUMMED as exact Rationals, and only THEN rounded — with `ceiling`, not `floor` — exactly once, at the very end. This directly parallels the collateral formula's ceiling (FEE-22/FEE-33) but is the OPPOSITE rounding direction from `tierRefScriptFee` (FEE-35, floor) and from `monetaryExpansion`/`treasuryCut` (FEE-29/FEE-30, floor) — there is no single, uniform "ledger rounds down" or "ledger rounds up" rule; each formula's rounding direction must be individually verified against source.
- **Naive-implementation trap**: (a) assuming a single project-wide rounding convention (e.g. "the ledger always floors monetary amounts," which is true for FEE-29/FEE-30/FEE-35 but false here); (b) rounding `mem`-cost and `step`-cost SEPARATELY (e.g. `ceiling(m*prMem) + ceiling(s*prSteps)`) instead of summing the two exact Rationals first and rounding once — these two approaches differ whenever both fractional parts are non-zero but their sum crosses (or doesn't cross) an integer boundary differently than the two individually-ceilinged parts would.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:198-204`
```haskell
txscriptfee :: Prices -> ExUnits -> Coin
txscriptfee Prices {prMem, prSteps} ExUnits {exUnitsMem = m, exUnitsSteps = s} =
  Coin $
    ceiling $
      (fromIntegral m * unboundRational prMem)
        + (fromIntegral s * unboundRational prSteps)
```
- **Consequence if wrong**: Fee mismatch (too low if a naive floor is used, too high if per-component ceiling is used instead of ceiling-of-sum) on every transaction that runs a Plutus script -> tx wrongly accepted (underpriced) or wrongly rejected (overpriced, causing a wallet's fee estimate to never match what the node demands).
- **Test vector**: `prMem = 577 % 10000`, `prSteps = 721 % 10000000`, `m = 3`, `s = 1` -> `memCost = 1731 % 10000 = 0.1731`, `stepCost = 721 % 10000000 = 0.0000721`, `sum = 0.1731721` -> `ceiling(0.1731721) = 1`. Boundary case distinguishing sum-then-ceiling from ceiling-then-sum, with concrete operands: `prMem = 1 % 10`, `m = 23` -> `23/10`; `prSteps = 1 % 10`, `s = 3` -> `3/10`. Sum `26/10`, correct result `ceiling(2.6) = 3`. Individually-ceilinged-and-summed gives `ceiling(2.3) + ceiling(0.3) = 3 + 1 = 4`; a floor-of-sum port gives `2`. All three answers differ, so this single vector pins the operator and the order at once. Ground truth: `txscriptfee` directly, or mainnet `Prices` values (`prMem`, `prSteps`) from a Conway genesis/params dump.
- **Existing golden data**: NONE found as a dedicated boundary golden test in this pass; likely covered indirectly by Alonzo/Babbage fee property tests.

### FEE-42: `maxTxExUnits` (per-transaction, pointwise) and `maxBlockExUnits` (block-wide sum, pointwise) are two structurally separate checks enforced in two different STS rules
- **Severity**: CONSENSUS-CRITICAL (re-graded from VALIDITY by review 2026-09-03: the block-level `TooManyExUnits` is a BBODY check, so missing it accepts blocks the chain rejects; `Alonzo/Rules/Bbody.hs:167-176`)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the block-wide ExUnits sum is a BBODY check, so missing it accepts blocks the chain rejects
- **Applies to**: Alonzo onward
- **Behaviour**: `validateExUnitsTooBigUTxO` (in `UTXO`/`UTXOS`) checks a single transaction's total redeemer `ExUnits` (`totExUnits tx = foldMap snd $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL`) against `pp ^. ppMaxTxExUnitsL`, using `pointWiseExUnits (<=)` — an independent `<=` comparison on BOTH the `mem` and `steps` components (`zipSemiExUnits`, `All`-combined), i.e. a tx can be rejected on the memory bound alone even if steps are far under budget, or vice versa. Separately, in `BBODY`, `validateExUnits txs (pp ^. ppMaxBlockExUnitsL)` sums `totExUnits` over EVERY transaction in the block (`foldMap totExUnits txs`) and applies the same pointwise `<=` check against `ppMaxBlockExUnitsL` — a block-level aggregate cap independent of (and checked in a different STS rule from) the per-tx cap.
- **Naive-implementation trap**: Implementing only the per-tx `maxTxExUnits` check and assuming a block of individually-valid transactions is automatically block-valid (missing that a block full of transactions each just under `maxTxExUnits` can still collectively exceed `maxBlockExUnits`, and must be checked in `BBODY`, separately, as a sum); or implementing the pointwise mem/steps comparison as a single combined scalar (e.g. weighted sum) instead of two independent AND'd inequalities.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:461-477` (`validateExUnitsTooBigUTxO`); `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Bbody.hs:158-176` (`validateExUnits`); `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:152-157` (`pointWiseExUnits`, `zipSemiExUnits`)
- **Consequence if wrong**: A reimplementation checking only the per-tx cap would wrongly accept an over-budget block; one that treats mem/steps as a single combined resource would reject/accept transactions at the wrong boundary whenever mem and step usage trade off differently than the reference's independent per-dimension caps.
- **Test vector**: `maxTxExUnits = ExUnits {mem=10_000_000, steps=10_000_000_000}`. A tx with `ExUnits {mem=10_000_001, steps=1}` -> REJECTED (`ExUnitsTooBigUTxO`) purely on the mem dimension despite steps being trivially small. Block-level: `maxBlockExUnits = ExUnits {mem=50_000_000, steps=40_000_000_000}`; 6 individually-valid transactions each using `ExUnits {mem=9_000_000, steps=1_000_000}` (each under the 10M per-tx mem cap) sum to `mem=54_000_000 > 50_000_000` -> block REJECTED (`TooManyExUnits`) even though every individual tx passed its own check. Ground truth: `validateExUnitsTooBigUTxO` and `validateExUnits` directly.
- **Existing golden data**: NONE found as a dedicated boundary test in this pass; likely covered by Alonzo `Bbody`/`Utxo` property test suites.

### FEE-43: `maxCollateralInputs` is checked with inclusive `<=` against a `Word16`-typed parameter; the input count is a `Set TxIn` size, so no duplicate-input trap exists here
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `<=` accepts exactly `maxColl` collateral inputs, and `<` rejects a transaction the chain accepts
- **Applies to**: Alonzo onward
- **Behaviour**: `validateTooManyCollateralInputs pp txBody = failureUnless (numColl <= maxColl) $ TooManyCollateralInputs ...` where `numColl = fromIntegral . Set.size $ txBody ^. collateralInputsTxBodyL` and `maxColl = pp ^. ppMaxCollateralInputsL :: Word16`. Because `collateralInputsTxBodyL` is typed as a `Set TxIn` (not a list), structural duplicate `TxIn`s are impossible to submit in the first place — there is no separate dedup step needed, unlike the reference-script size accounting of FEE-38. The comparison is inclusive (`<=`, exactly `maxColl` collateral inputs is allowed).
- **Naive-implementation trap**: Using a signed/narrower integer type than `Word16` (e.g. `byte`/`Int8`) for the max-collateral-inputs parameter, or implementing collateral inputs as a `List`/`Vec` in the reimplementation (permitting duplicates) and then needing an explicit, easy-to-forget dedup step before comparing against the cap that the Haskell type system makes structurally unnecessary.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:484-495`
```haskell
validateTooManyCollateralInputs pp txBody =
  failureUnless (numColl <= maxColl) $
    TooManyCollateralInputs Mismatch {mismatchSupplied = numColl, mismatchExpected = maxColl}
  where
    maxColl, numColl :: Word16
    maxColl = pp ^. ppMaxCollateralInputsL
    numColl = fromIntegral . Set.size $ txBody ^. collateralInputsTxBodyL
```
- **Consequence if wrong**: Minor — an off-by-one on the boundary (`<` instead of `<=`) would wrongly reject a tx with exactly `maxColl` collateral inputs.
- **Test vector**: `maxCollateralInputs = 3`. A tx with exactly 3 distinct collateral `TxIn`s -> ACCEPTED (boundary inclusive). 4 distinct collateral inputs -> `TooManyCollateralInputs`.
- **Existing golden data**: NONE found as a dedicated boundary test.

### FEE-44: `MultiAsset`'s canonical-map `pointwise` equality has an asymmetric recursion bug: a non-canonical zero entry is treated inconsistently depending on which side of the comparison it's on
- **Severity**: COSMETIC (re-graded from VALIDITY by review 2026-09-03: as FEE-11, non-canonical values are unreachable through decode or arithmetic; additionally the original vector was tree-shape-dependent)
- **Verified**: CORRECTED by review 2026-09-03 — the two-key vector's result depends on which key roots `m2`'s tree and is `True` for `Map.fromList`; replaced with a shape-independent three-key vector
- **Deviation**: MAY-HARDEN — the recursion asymmetry is visible only on values no decoder or combinator can build, so ordinary structural equality over canonical maps agrees everywhere Bean can reach
- **Applies to**: All multi-asset eras (library-level, `Data.CanonicalMaps` + `Cardano.Ledger.Mary.Value`) — a deeper subtlety within the same mechanism as FEE-11/FEE-13
- **Behaviour**: `CM.pointwise`'s recursive case, when a key from the second map is missing from a **non-empty** first map, returns `False` immediately without checking whether the corresponding value would compare equal to zero — it only performs the "missing key ~ zero" comparison in the base cases where one whole side has already been fully consumed down to `Tip` (empty):
```haskell
pointwise _ Tip Tip = True
pointwise p Tip m@Bin {} = all (zeroC `p`) m
pointwise p m@Bin {} Tip = all (`p` zeroC) m
pointwise p m (Bin _ k v2 ls rs) =
  case Map.splitLookup k m of
    (lm, Just v1, rm) -> p v1 v2 && pointwise p ls lm && pointwise p rs rm
    _ -> False   -- does NOT check v2 == zeroC here, even though the "missing ~ zero" semantics apply everywhere else in this function
```
  Worse, the recursion is **not symmetric in its operands and not a function of the maps' contents alone**. `pointwise p m (Bin _ k v2 ls rs)` destructures the *second* operand at its tree root (`CanonicalMaps.hs:107`) and then swaps operand order in the recursive calls (`pointwise p ls lm`, `:109`). So for a **two**-key second operand the answer depends on which key happens to root that operand's weight-balanced tree, and both shapes occur in practice:
  - root `B` (e.g. `Map.insert A ... (Map.singleton B ...)`): `splitLookup B m1` finds nothing -> `False`;
  - root `A` (e.g. `Map.fromList [(A,...),(B,...)]`, whose ascending-input `insertMax` construction roots at the first key): `splitLookup A m1` finds `{x:5}`, then `pointwise p rs rm = pointwise p {B:{y:0}} Tip` -> the `m@Bin{}`-vs-`Tip` base case -> `all (\`p\` zeroC)` -> **`True`**.
  A comparison whose result depends on tree shape rather than content is a stronger hazard than a merely asymmetric one. The base case is stable: `m3 = MultiAsset {}` (fully empty) vs `m4 = MultiAsset {A: {x: 0}}` evaluates `m3 == m4` as `True`, because that comparison hits the `Tip`-vs-`Bin` case, which DOES check against `zeroC`.
- **Naive-implementation trap**: Assuming `MultiAsset`/`Value` equality treats "missing" and "present-but-zero" identically and uniformly (a natural simplification, and correct whenever the canonical-arithmetic invariant of FEE-13 holds) — but the reference's own equality function only enforces this uniformly when one side is entirely empty; once BOTH sides are non-empty, a stray non-canonical zero entry on either side breaks equality outright rather than being ignored. A reimplementer who writes their own recursive/hash-based equality "the obviously correct way" (treat missing-or-zero as always equivalent, symmetric in both operands) will disagree with the reference on this specific asymmetric case.
- **Evidence**: `cardano-ledger/libs/cardano-data/src/Data/CanonicalMaps.hs:98-111`; consumed by `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:162-163` (`instance Eq MultiAsset`)
- **Consequence if wrong**: A reimplementation's own equality/dedup logic could disagree with the reference `Eq MultiAsset`/`Eq MaryValue` instance on adversarially- or bug-constructed (non-canonical) values — most concretely relevant to comparing a freshly-decoded pre-PV9 `MultiAsset` (before pruning, FEE-10) against a post-arithmetic canonical one in any code path that does so before pruning runs.
- **Test vector**: Use a **three**-key second operand, which is shape-independent because every 3-node weight-balanced tree has the middle key at its root. With `A < B < C`: `m1 = {A:{x:5}, C:{z:7}}`, `m2 = {A:{x:5}, B:{y:0}, C:{z:7}}` -> reference `m1 == m2` is **`False`** (the root key `B` is missing from `m1`, `CanonicalMaps.hs:110`), while the reversed comparison `m2 == m1` is **`True`** (whichever of `A`/`C` roots `m1`, the stray `B` ends up compared against `Tip` via `:105-106`). Keep the base-case contrast: `m3 = {}` vs `m4 = {A: {x: 0}}` -> `m3 == m4` is `True`. The inconsistency across these cases — a spurious zero sometimes ignored, sometimes not, depending only on the *other* operand and on operand order — is the crux of the trap.
  **Do not use the two-key form** `m1 = {A:{x:5}}` vs `m2 = {A:{x:5}, B:{y:0}}`: its result is construction-dependent (`False` if `B` roots `m2`, `True` if `A` does, e.g. under `Map.fromList`), so it is not a valid conformance vector. Ground truth: evaluate `(==)` on hand-constructed `MultiAsset` values (bypassing the smart constructors) directly against this exact `cardano-ledger` checkout. (The `fromList`/`insertMax` root behaviour was established by case analysis over `containers`' balance invariant, not by execution — no GHC was available to the review.)
- **Existing golden data**: NONE — this is a library-internal edge case unlikely to be covered by ledger-level golden tests, since normal code paths never produce non-canonical values (FEE-13).

### FEE-45: The ada-only `Value` CBOR ENCODING fast path is a structural `Map.null` check, not a semantic "worth only ada" check — the encode-side counterpart to the decode-side pruning of FEE-10
- **Severity**: VALIDITY (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: the divergent branch is reachable only with a hand-built `{pid: {}}` — every decode path is canonical (`Mary/Value.hs:341-342` prunes empty inner maps at PV<9, `:339-340` rejects them at PV>=9) and every combinator is canonical (FEE-13))
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the encoder's structural `Map.null` branch decides the `Value`'s bytes and therefore every hash taken over them
- **Applies to**: All multi-asset eras
- **Behaviour**: `instance EncCBOR MaryValue where encCBOR (MaryValue c ma@(MultiAsset m)) = if Map.null m then encCBOR c else encode (Rec MaryValue !> To c !> To ma)`. When the `MultiAsset` map is structurally empty, `Value` encodes as a bare CBOR integer (the ada `Coin`, matching the pre-Mary `Value = Coin` wire format); otherwise it encodes as a 2-element array `[coin, multiasset]`. This is a purely structural check (`Map.null`), identical in shape to `isAdaOnly`, not a semantic "are all quantities zero" check.
- **Naive-implementation trap**: Given the self-pruning invariant normally holds (FEE-13), `Map.null` and "semantically ada-only" coincide in practice for values produced entirely through the canonical arithmetic combinators. But any code path that constructs a `MaryValue` directly (bypassing `mempty`/`canonicalMapUnion`) and leaves a residual empty-inner-map policy entry (e.g. `MultiAsset (Map.fromList [(pid, Map.empty)])` — an outer map that is non-null but whose value is an empty inner map) will NOT take the ada-only encoding path, producing a materially different (larger) CBOR encoding — and therefore a different `TxOut`/`TxBody` hash — than the "equivalent" true-ada-only value, even though a hand-rolled reimplementation's own "is ada only" predicate might check "all quantities are zero" instead of "outer map is empty" and disagree with the reference encoder's actual branch condition.
- **Evidence**: `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:350-358`
```haskell
instance EncCBOR MaryValue where
  encCBOR (MaryValue c ma@(MultiAsset m)) =
    if Map.null m
      then encCBOR c
      else encode $ Rec MaryValue !> To c !> To ma
```
- **Consequence if wrong**: A different serialized byte representation for a "logically ada-only" `Value` than the reference ledger for the same logical content -> signature/hash verification failures, chain divergence, if a reimplementation's own encoder branches on a different (semantic rather than structural) predicate.
- **Test vector**: Value A: `MaryValue (Coin 5) (MultiAsset Map.empty)` -> encodes as bare `5` (1-3 bytes depending on CBOR int width). Value B: `MaryValue (Coin 5) (MultiAsset (Map.singleton pid Map.empty))` (non-canonical, outer map has one entry mapping to an empty inner map) -> encodes as a 2-element array `[5, {pid: {}}]`, a different (larger) byte sequence, even though both arguably "mean" 5 ada and nothing else. Reference code never produces value B through normal arithmetic (canonical combinators prune the empty inner map away, dropping the outer key too, per FEE-13), so this is a trap primarily for hand-constructed test/golden data or a reimplementation's own value-normalization logic. Ground truth: `Cardano.Ledger.Mary.Value.encCBOR` directly.
- **Existing golden data**: NONE targeting this specific non-canonical-encoding edge case. The MA golden and round-trip suite is `cardano-ledger/eras/shelley-ma/test-suite` (with `MaryValue` CBOR round-trip properties at `cardano-ledger/eras/mary/impl/test/Test/Cardano/Ledger/Mary/ValueSpec.hs:71-100`); the previously cited `eras/mary/impl/test-suite` does not exist.

### FEE-46: The Allegra/Mary min-UTxO RULE is miswired in the current source — `pointwise (<)` can never fire for an output holding a positive token, so Mary's min-ada is unenforced for multi-asset outputs
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: REPORT-UPSTREAM — an ungated 2022 refactor to `Val.pointwise (<)` left Mary's min-ada unenforceable for multi-asset outputs, so current source no longer describes the Mary chain; implement the historical `not (Val.pointwise (>=))` and report the missing gate
- **Applies to**: Allegra (PV 3) and Mary (PV 4). Mary has no UTXO rule of its own — `type instance EraRule "UTXO" MaryEra = Allegra.UTXO MaryEra` (`cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Era.hs:71`), so the Allegra predicate *is* the Mary predicate. FEE-01 gives the minimum this rule is supposed to enforce; this finding is about the rule that consumes it.
- **Behaviour**: `validateOutputTooSmallUTxO` flags an output when `Val.pointwise (<) v (Val.inject (getMinCoinTxOut pp txOut))`. For `MaryValue`, `Val.pointwise` is an **all** over every component — the ada coin *and* every token quantity — and the right-hand side is `inject minCoin`, whose `MultiAsset` is empty. So the token clause reads *"every token quantity is `< 0`"*, which is false for any output carrying a positive token. **In this checkout a Mary output holding one lovelace plus one token is never reported `OutputTooSmallUTxO`, no matter how far below `scaledMinDeposit` it sits.** Only pure-ada outputs are still checked (a single component, `coin < minCoin`).
  This is a refactoring regression, not the historical rule. Commit `3c1740839c` (2022-02-11, "Switch Utxo rule for ShelleyMA to new reusable Validation style") replaced `not $ Val.pointwise (>=) v (Val.inject $ scaledMinDeposit v minUTxOValue)` with `Val.pointwise (<) ...`. The two are not equivalent: `not (all (>=))` fires when *any* component is short, whereas `all (<)` requires *every* component to be short. Commit `312d551a34` (2022-04-04, "Fix 'UTxO entry too small' check") restored the strict form — **in Alonzo only**, one file changed — with the message "since `pointwise` is basically acting as `all` here, these checks are not equivalent. The former will return `True` on e.g. `[0, 0] [0, 1]`, but the latter will not". ShelleyMA was never fixed. Mainnet's Mary era ran 2021-03 to 2021-09, a year before the regression, so the code that actually validated mainnet Mary blocks was `not (Val.pointwise (>=) ...)`.
- **Naive-implementation trap**: Copying the current Haskell source. **A port must implement the historical form** — `not (Val.pointwise (>=) v (inject minCoin))`, i.e. reject when `coin < minCoin` **or** any token quantity is negative — because that is what mainnet Mary enforced and what every historical Mary block was validated against. This is replay-safe only in the sense that the *current* form is strictly more permissive (`coin < m && all tokens < 0` is a subset of `coin < m || any token < 0`), so no mainnet block distinguishes them; a port choosing the strict form replays mainnet correctly. The reverse trap is real too: if you are differentially testing against a *current* cardano-node build rather than against history, you must reproduce the lenient form to agree with it. Pick one, and write down which. Shelley's own rule is coin-only by design and unaffected (`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:539-545`, with an in-source comment saying the ShelleyMA rule additionally checks non-negativity).
- **Evidence**: `cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:275-284` (called at `:214`)
```haskell
validateOutputTooSmallUTxO pp (UTxO outputs) =
  failureOnNonEmpty outputsTooSmall OutputTooSmallUTxO
  where
    outputsTooSmall =
      filter
        ( \txOut ->
            let v = txOut ^. valueTxOutL
             in Val.pointwise (<) v (Val.inject $ getMinCoinTxOut pp txOut)  -- :282
        )
        (Map.elems outputs)
```
  versus Alonzo's restored form, `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:416` (`not $ Val.pointwise (>=) v (Val.inject $ getMinCoinTxOut pp txOut)`, with the comment "pointwise is used because non-ada amounts must be >= 0 too") and Babbage's, `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:327-338` (same `not (pointwise (>=))` against `getMinCoinSizedTxOut`).
- **Consequence if wrong**: Choosing the lenient current form means accepting Mary-era transactions with grossly underfunded multi-asset outputs — which mainnet rejected — so a from-scratch replay of the Mary chain would accept a block history the real chain never had, and a state snapshot built from it could differ from any node's. Choosing the strict form and then differentially fuzzing against a current node produces false-positive disagreements on synthetic transactions no mainnet block contains.
- **Test vector**: Mary, `minUTxOValue = 1_000_000`. Output = `MaryValue (Coin 1) (MultiAsset {pid1: {"": 1}})`. `scaledMinDeposit` requires 1,407,406 (FEE-01), so the output is short by more than six orders of magnitude. **Historical/mainnet answer: REJECTED with `OutputTooSmallUTxO`. Current-source answer: ACCEPTED.** Second vector, pinning the non-negativity half that only the `>=` form carries: `MaryValue (Coin 2_000_000) (MultiAsset {pid1: {"": -1}})`, whose `scaledMinDeposit` is 1,407,406. The ada clause is satisfied (`2_000_000 >= 1_407_406`) but the token quantity is negative, so `pointwise (>=)` is `False` and the historical form REJECTS; the current form evaluates `2_000_000 < 1_407_406` as `False` and ACCEPTS. (This value is not reachable through decoding — an output's `Value` decoder is unsigned, FEE-12 — so the `>=` form is defence in depth, exactly as its in-source comment says.) Third vector (control, to show the pure-ada path is unaffected): a Mary output of `MaryValue (Coin 999_999) mempty` at `minUTxOValue = 1_000_000` must be REJECTED under both forms.
- **Existing golden data**: NONE. `grep OutputTooSmallUTxO` across `eras/shelley-ma`, `eras/allegra` and `eras/mary` returns only the rule's own definition — no test anywhere exercises it. The same regression is catalogued from the rules side as **UTX-13** in `06-utxo-witness-rules.md`; read the two together (this entry is scoped to the fee/min-ada consequence, UTX-13 to the predicate and its era wiring).

### FEE-47: Babbage+ `TxOut` has two legal wire shapes and each is priced by its own decoded byte span
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — each of the two legal wire shapes is priced by its own decoded byte span, and wallets emit both
- **Applies to**: Babbage, Conway, Dijkstra (`TxBody` output fields 1 and 16)
- **Behaviour**: The encoder chooses between two shapes based only on the output's constructor: `TxOutCompact addr val` (no datum, no reference script) emits the two-element **array** `encodeListLen 2 <> encCBOR addr <> encCBOR cv`; `TxOutCompactDH addr val dh` (datum hash, no script) emits a three-element array; and only `TxOutCompactDatum` (inline datum) or `TxOutCompactRefScript` emit the sparse **map** form via `encodeTxOut` (keys 0, 1, optional 2, optional 3). Both array and map forms decode. The min-UTxO price is `(160 + sizedSize) * coinsPerUTxOByte` (FEE-03), and `sizedSize` for a decoded output is the `decodeSized` byte span — the sender's bytes — so **the same logical output costs a different minimum depending on the shape it was sent in**, and there is no canonicalisation step anywhere that would remove the difference. The same is true of any other encoding freedom the sender exercises: indefinite-length containers, non-minimal integer widths, or map-key order.
- **Naive-implementation trap**: Building the min-UTxO check as "deserialise the output into my `TxOut` class, then serialise it back and measure". That is the natural Java shape, and it silently substitutes *your* encoder's choice for the sender's. It disagrees with the chain in both directions: an output the sender wrote in the map form gets priced 2 bytes cheaper (8,620 lovelace at `coinsPerUTxOByte = 4310`) if you re-encode it as an array, and vice versa. Keep the received byte span alongside the decoded object — the ledger's `Sized` wrapper exists for exactly this reason — and never recompute it.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:505-510` (the encoder's four-way branch) and `:585-600` (`encodeTxOut`, the map form); decode side `cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Sized.hs:64-72` and the warning at `:52-56`; wiring at `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxBody.hs:541,544-545` (fields 1 and 16 decoded `From`, i.e. through `instance DecCBOR (Sized a)`).
```haskell
instance (EraScript era, Val (Value era)) => EncCBOR (BabbageTxOut era) where
  encCBOR = \case
    TxOutCompactRefScript addr cv d rs -> encodeTxOut addr cv d (SJust rs)
    TxOutCompactDatum addr cv d -> encodeTxOut addr cv (Datum d) SNothing
    TxOutCompactDH addr cv dh -> encodeListLen 3 <> encCBOR addr <> encCBOR cv <> encCBOR dh
    TxOutCompact addr cv -> encodeListLen 2 <> encCBOR addr <> encCBOR cv
```
- **Consequence if wrong**: Every ordinary payment output is mispriced by a re-encoding port, in whichever direction its encoder differs from the sender's — accepting outputs the chain rejects as `OutputTooSmallUTxO`, or rejecting ones it accepts. This is not an adversarial edge case: wallets differ in which shape they emit.
- **Test vector**: Take one logical output — payment + staking credential, `Coin 969_750`, no datum, no reference script — and encode it both ways. Array form `[addr, coin]` = 65 bytes -> min-ada `(160+65)*4310 = 969,750`, so the output is exactly at its minimum and must be ACCEPTED. Map form `{0: addr, 1: coin}` = 67 bytes -> min-ada `(160+67)*4310 = 978,370`, so the identical value must be REJECTED. A port that re-encodes gives the same answer to both. Enterprise-address pair for the same test: 37 bytes -> 849,070 (array) versus 39 bytes -> 857,690 (map).
- **Existing golden data**: NONE for the pricing consequence. The two shapes themselves are catalogued as CBOR-80 in `01-cbor-serialisation.md`; the vector file `conformance/vectors/fees/FEE-03.json` carries the four min-ada figures.

### FEE-48: Babbage collateral inputs MAY carry native tokens, provided the collateral-return output takes every one of them back
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — decides whether ordinary token-bearing collateral is accepted or rejected as `CollateralContainsNonADA`
- **Applies to**: Babbage, Conway, Dijkstra. In Alonzo the rule is unconditional: collateral must be ada-only.
- **Behaviour**: `validateCollateralContainsNonADA` passes when **either** disjunct holds: `utxoCollateralAndReturnHaveOnlyAda` (the cheap short-circuit — every collateral input and the return output are ada-only) **or** `allNonAdaIsConsumedByReturn = Val.isAdaOnly totalCollateralBalance`, where `totalCollateralBalance = sumAllValue utxoCollateral <-> (retTxOut ^. valueTxOutL)` — the full multi-asset balance, not just the coin. The in-source comment states the intent: *"Collateral inputs can contain multi-assets, as long all of them are returned to the `collateralReturnTxBodyL`. This design decision was also intentional, in order to simplify utxo selection for collateral."* The failure value reported in `CollateralContainsNonADA` is itself conditional: the return output's value when only the return carries non-ada, otherwise the collateral input balance.
  Note the dependency on FEE-13: `Val.isAdaOnly` is `Map.null` on the outer map, so this predicate is only correct if the subtraction prunes assets that net to zero. An unpruned `unionWith (+)` fails **every** fully-returned multi-asset collateral here.
- **Naive-implementation trap**: Porting Alonzo's simpler rule ("collateral inputs must be ada-only") forward into Babbage and rejecting valid transactions — this is the likelier error, because Alonzo's version is the one most descriptions quote. The opposite error is checking only the ADA balance (FEE-23) and never verifying that the return output consumes every token, which accepts a transaction that would strand tokens in the fee pot on phase-2 failure.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:259-307`
```haskell
    onlyAdaInCollateral =
      utxoCollateralAndReturnHaveOnlyAda || allNonAdaIsConsumedByReturn
    utxoCollateralAndReturnHaveOnlyAda =
      utxoCollateralHasOnlyAda && areAllAdaOnly (txBody ^. collateralReturnTxBodyL)
    allNonAdaIsConsumedByReturn = Val.isAdaOnly totalCollateralBalance
    totalCollateralBalance = case txBody ^. collateralReturnTxBodyL of
      SNothing -> collateralBalance
      SJust retTxOut -> collateralBalance <-> (retTxOut ^. valueTxOutL @era)
```
- **Consequence if wrong**: An Alonzo-style port rejects perfectly ordinary Babbage transactions whose collateral UTxO happens to hold a token — a very common wallet situation, since collateral selection is often just "any small UTxO". A balance-only port accepts transactions the chain rejects with `CollateralContainsNonADA`.
- **Test vector**: Collateral input holds `MaryValue (Coin 10_000_000) {pidA: {nameX: 7}}`. (a) `collateralReturn` = `MaryValue (Coin 8_500_000) {pidA: {nameX: 7}}` — every token returned -> `totalCollateralBalance = MaryValue (Coin 1_500_000) {}` -> `isAdaOnly` is `True` -> **ACCEPTED**. (b) The same tx with `collateralReturn` = `MaryValue (Coin 8_500_000) {pidA: {nameX: 6}}` (one token retained) -> balance carries `{pidA: {nameX: 1}}` -> **REJECTED** with `CollateralContainsNonADA`. (c) No `collateralReturn` at all -> balance is the whole input value, tokens included -> **REJECTED**. In every case the ADA sufficiency check of FEE-23 is satisfied, so only this predicate distinguishes them.
- **Existing golden data**: NONE located; construct directly against the Babbage `UTXO` STS.

### FEE-49: Conway's deposit total in the balance equation includes DRep deposits and proposal deposits, and `produced` includes the treasury donation
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the DRep, proposal and donation terms decide conservation on the three most common Conway transaction shapes
- **Applies to**: Conway, Dijkstra (Shelley through Babbage have only the stake-key and pool deposits of FEE-14/FEE-15)
- **Behaviour**: Three Conway additions feed `consumed == produced`, and each takes the **current** protocol parameter multiplied by a *count* — the per-certificate amount is checked separately, by the rules of FEE-17 and FEE-20, and is not what enters the balance:
  - **DRep deposits.** `conwayTotalDepositsTxCerts pp isRegPoolRegistered certs = shelleyTotalDepositsTxCerts pp isRegPoolRegistered certs <+> conwayDRepDepositsTxCerts pp certs`, with `conwayDRepDepositsTxCerts pp certs = nDReps <×> depositPerDRep` where `nDReps` counts `RegDRepTxCert` occurrences and `depositPerDRep = pp ^. ppDRepDepositL`.
  - **Proposal deposits.** `conwayTotalDepositsTxBody pp isPoolRegisted txBody = getTotalDepositsTxCerts pp isPoolRegisted (txBody ^. certsTxBodyL) <+> conwayProposalsDeposits pp txBody`, with `conwayProposalsDeposits pp txBody = numProposals <×> depositPerProposal`, `numProposals = length (txBody ^. proposalProceduresTxBodyL)`, `depositPerProposal = pp ^. ppGovActionDepositL`.
  - **Treasury donation.** `conwayProducedValue pp isStakePool txBody = getProducedMaryValue pp isStakePool txBody <+> inject (txBody ^. treasuryDonationTxBodyL)` — the donation is money *leaving* the transaction, so it belongs on the produced side.
- **Naive-implementation trap**: Carrying a Babbage-shaped balance equation into Conway. Nothing about the failure points at the missing term: the transaction simply fails `ValueNotConservedUTxO` with a discrepancy equal to the DRep deposit, the proposal deposit, or the donation. Two sub-traps: counting proposal deposits from the per-proposal `pProcDeposit` fields (which are validated separately) instead of `numProposals * ppGovActionDeposit`, and putting the treasury donation on the consumed side.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:869-881`; `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:378-390`; `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:115-117`
```haskell
conwayTotalDepositsTxCerts pp isRegPoolRegistered certs =
  shelleyTotalDepositsTxCerts pp isRegPoolRegistered certs
    <+> conwayDRepDepositsTxCerts pp certs
conwayDRepDepositsTxCerts pp certs = nDReps <×> depositPerDRep
conwayProposalsDeposits pp txBody = numProposals <×> depositPerProposal
conwayProducedValue pp isStakePool txBody =
  getProducedMaryValue pp isStakePool txBody <+> inject (txBody ^. treasuryDonationTxBodyL)
```
- **Consequence if wrong**: `ValueNotConservedUTxO` on every Conway transaction that registers a DRep, submits a governance proposal, or makes a treasury donation — three of the most common Conway-specific transaction shapes.
- **Test vector**: `ppDRepDeposit = 500_000_000`, `ppGovActionDeposit = 100_000_000_000`. (a) A transaction with two `RegDRepTxCert`s must balance with `2 * 500_000_000 = 1_000_000_000` on the produced side. (b) A transaction with three `ProposalProcedure`s must balance with `3 * 100_000_000_000 = 300_000_000_000`, taken from the current parameter and the count — *not* from summing the procedures' own `pProcDeposit` fields (which are separately required to equal the parameter). (c) A transaction with `treasuryDonation = 7_000_000` must balance with that amount on the produced side; putting it on the consumed side is off by `2 * 7_000_000`.
- **Existing golden data**: NONE located in the fees domain. Conway governance deposit lifecycle is covered in `04-conway-governance.md`; cross-reference rather than duplicate when writing the vector.

### FEE-50: The minimum-fee formula is a three-term composition that grows by one term per era — and the size term multiplies a `Word32`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the minimum-fee formula is the accept/reject boundary applied to every transaction in every block
- **Applies to**: All eras from Shelley onward. FEE-40 covers the size term's byte count and FEE-41 the script-fee term's rounding; neither states the composition, and nothing else in this catalogue did either.
- **Behaviour**: Each era's `getMinFeeTx` is the previous era's plus one addend, and the result is compared against the transaction's declared fee by `feesOK` Part 1 (`minFee <= theFee`, else `FeeTooSmallUTxO`, `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:203-208`):
  - **Shelley..Mary**: `shelleyMinFeeTx pp tx = (tx ^. sizeTxF <×> (fromCompact . unCoinPerByte) (pp ^. ppTxFeePerByteL)) <+> pp ^. ppTxFeeFixedL`.
  - **Alonzo, Babbage**: `alonzoMinFeeTx` = the same two terms `<+> txscriptfee (pp ^. ppPricesL) (totExUnits tx)` (FEE-41).
  - **Conway, Dijkstra**: `getConwayMinFeeTx pp tx refScriptsSize = alonzoMinFeeTx pp tx <+> refScriptsFee` (FEE-35), where `refScriptsSize` is supplied by `getConwayMinFeeTxUtxo pparams tx utxo = getMinFeeTx pparams tx $ txNonDistinctRefScriptsSize utxo tx` (FEE-38) — so the reference-script term is a function of the **UTxO**, not of the transaction alone.
  Type detail that matters for a port: `sizeTxF :: SimpleGetter (Tx l era) Word32` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:199`) and `txFeePerByte` is a `CoinPerByte`, i.e. a `CompactForm Coin` (`Word64`). The `<×>` is `Val`'s scale, computed in `Integer`; there is no intermediate truncation and no rounding anywhere in the first two terms.
- **Naive-implementation trap**: Three separate ones. (a) Assuming a single era-independent fee formula and omitting the script or reference-script term — the transaction then looks overpaid to your validator and underpaid to the node. (b) Computing the reference-script term from the transaction alone; it needs the UTxO to resolve reference and spending inputs. (c) Performing the size multiplication in 32- or 64-bit fixed width: `sizeTxF` is a `Word32` and the per-byte price a `Word64`, so a 64-bit product is representable in practice but a port that narrows either operand, or that stores the fee in an `int`, can overflow on adversarial parameter values. Do the whole computation in exact integers.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Tx.hs:265-267`; `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:453-458`; `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Tx.hs:109-118`; `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:157-158`
```haskell
shelleyMinFeeTx pp tx =
  (tx ^. sizeTxF <×> (fromCompact . unCoinPerByte) (pp ^. ppTxFeePerByteL)) <+> pp ^. ppTxFeeFixedL
alonzoMinFeeTx pp tx =
  (tx ^. sizeTxF <×> (fromCompact . unCoinPerByte) (pp ^. ppTxFeePerByteL))
    <+> (pp ^. ppTxFeeFixedL)
    <+> txscriptfee (pp ^. ppPricesL) allExunits
getConwayMinFeeTx pp tx refScriptsSize = alonzoMinFeeTx pp tx <+> refScriptsFee
```
- **Consequence if wrong**: `FeeTooSmallUTxO` on valid transactions, or acceptance of underpaid ones — the single most frequently exercised check in the ledger, applied to every transaction in every block.
- **Test vector**: `txFeePerByte = 44`, `txFeeFixed = 155_381` (mainnet). A 500-byte Shelley transaction: `500 * 44 + 155_381 = 177_381`. The same transaction in Alonzo with one redeemer costing `ExUnits {mem = 3, steps = 1}` at `prMem = 577 % 10000`, `prSteps = 721 % 10^7`: add `ceiling(1731721/10^7) = 1` -> `177_382` (FEE-41). The same in Conway with 25,600 bytes of reference scripts at `minFeeRefScriptCostPerByte = 15`: add `25_600 * 15 = 384_000` -> `561_382` (FEE-35). Each step must be checkable independently, and a transaction declaring `fee = minFee` exactly must be ACCEPTED (`<=`, not `<`).
- **Existing golden data**: NONE stating the composition. The individual terms have partial coverage: `cardano-ledger/eras/conway/impl/test/Main.hs:57-63` for the reference-script term (FEE-35), and nothing numeric for `txscriptfee` or the size term.

### FEE-51: A redeemer-less transaction still has its collateral inputs resolved and its collateral-return output size-checked
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — a redeemer-less transaction's collateral inputs still resolve and its return output is still size-checked, which decides acceptance
- **Applies to**: Babbage, Conway, Dijkstra (Alonzo has no collateral-return output; its collateral inputs are likewise part of `allInputs`)
- **Behaviour**: FEE-24 establishes that `validateTotalCollateral` — the script-locked-address check, the non-ADA check (FEE-48), the sufficiency check (FEE-22/FEE-23), the `totalCollateral`-equality check and the non-empty-collateral-inputs check — is gated on the transaction having at least one redeemer. That gate is narrow, and two other checks see the same fields unconditionally:
  - **Collateral inputs must resolve.** `allInputs` is the union of spending, collateral and reference inputs, and `Shelley.validateBadInputsUTxO utxo allInputs` runs for every transaction (`Babbage/Rules/Utxo.hs:389-390`). A collateral input naming a non-existent `TxIn` fails with `BadInputsUTxO` whether or not there are redeemers.
  - **The collateral-return output is an output.** `allSizedOutputsTxBodyF` includes it, so it is subject to `validateOutputTooSmallUTxO` (`:398-399`), `Alonzo.validateOutputTooBigUTxO` / `maxValSize` (`:402-404`) and `validateOutputBootAddrAttrsTooBig` (`:406-407`) — again unconditionally.
- **Naive-implementation trap**: Over-correcting after reading FEE-24. "Collateral validation is skipped without redeemers" is true only of the five bundled checks; a port that skips the whole collateral apparatus accepts transactions the node rejects. The clean way to model this is to keep collateral inputs in the resolution set and the collateral-return output in the output set at all times, and gate only `validateTotalCollateral`.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:385-407` (the unconditional checks) and `:203-212` (`feesOK`, where the gate lives)
```haskell
  runTest $ Shelley.validateBadInputsUTxO utxo allInputs
  ...
  let allSizedOutputs = txBody ^. allSizedOutputsTxBodyF
  runTest $ validateOutputTooSmallUTxO pp allSizedOutputs
  let allOutputs = fmap sizedValue allSizedOutputs
  runTest $ Alonzo.validateOutputTooBigUTxO pp allOutputs
  runTestOnSignal $ Shelley.validateOutputBootAddrAttrsTooBig allOutputs
```
- **Consequence if wrong**: A transaction with no redeemers and an unresolvable collateral input, or with an underfunded collateral-return output, is accepted by the port and rejected by the node — divergence on a transaction shape that is trivially constructible.
- **Test vector**: Build a transaction with only vkey inputs and no redeemers, then vary the collateral fields. (a) `collateralInputs = {}`, `totalCollateral = 999_999_999` -> ACCEPTED (FEE-24's vector; nothing to resolve, and the five gated checks never run). (b) `collateralInputs = {txInNotInUtxo}` -> REJECTED with `BadInputsUTxO`. (c) `collateralInputs = {}` but `collateralReturn` = an output holding one lovelace below its min-UTxO -> REJECTED with `OutputTooSmallUTxO`. (d) `collateralReturn` carrying a `Value` whose CBOR exceeds `maxValSize` -> REJECTED with `OutputTooBigUTxO`. Cases (b)-(d) are what distinguish a correct port from one that read FEE-24 too broadly.
- **Existing golden data**: NONE located.

### FEE-52: POOLREAP aggregates refunds per reward account before the registered/unregistered split, and reduces the deposit pot by the STORED deposits
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — `utxosDeposited` is ledger state and feeds the total-ada invariant, so the error propagates to every later epoch
- **Applies to**: All eras with `POOLREAP` (Shelley onward). FEE-16 covers the treasury redirection; this covers two details of the same rule that FEE-16 leaves implicit.
- **Behaviour**: Two things happen in a specific order, and both matter.
  - **Aggregation precedes partition.** `accountRefunds = Map.fromListWith (<>) [(unAccountId $ spsAccountId sps, spsDeposit sps) | sps <- Map.elems retiringPools]` merges every retiring pool that names the *same* reward account into one entry, and only then is `Map.partitionWithKey (\stakeCred _ -> isAccountRegistered stakeCred accounts)` applied. Registration is therefore tested **once per account, not once per pool**: if three pools sharing a reward account retire in the same epoch and that account is unregistered, all three deposits go to the treasury together; if it is registered, all three are refunded together. There is no partial outcome.
  - **The deposit pot is reduced by stored deposits.** `utxosDeposited us <-> fromCompact (unclaimed <> refunded)` (`PoolReap.hs:216`) subtracts the sum of the `spsDeposit` values recorded at each pool's first registration (FEE-15), not the current `ppPoolDeposit` times a count.
- **Naive-implementation trap**: Following the Shelley example model instead of the rule. `Test/Cardano/Ledger/Shelley/Examples/Combinators.hs:396` reduces the pot by `pp ^. ppPoolDepositL` — the *current* parameter — which is harmless in that model because the parameter never changes there, and wrong in general. The example is also written one pool at a time, so it does not exhibit the per-account aggregation at all. A second trap is testing `isAccountRegistered` per pool before merging, which produces the same answer only because the predicate is per-account anyway — but the natural per-pool loop then also emits per-pool treasury movements, and any port that reports or events them will differ.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs:179-217`
```haskell
    accountRefunds =
      Map.fromListWith
        (<>)
        [(unAccountId $ spsAccountId sps, spsDeposit sps) | sps <- Map.elems retiringPools]
    (refunds, unclaimedDeposits) =
      Map.partitionWithKey
        (\stakeCred _ -> isAccountRegistered stakeCred accounts)
        accountRefunds
  ...
      us {utxosDeposited = utxosDeposited us <-> fromCompact (unclaimed <> refunded)}
```
  contrast the example model at `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/Combinators.hs:396`.
- **Consequence if wrong**: Wrong `utxosDeposited` after any epoch in which `poolDeposit` changed between a pool's registration and its retirement — and `utxosDeposited` participates in the ledger's total-ada invariant, so the error propagates to every subsequent epoch's accounting check rather than staying local.
- **Test vector**: Three pools `p1`, `p2`, `p3`, all naming reward account `c1`, registered when `poolDeposit = 500_000_000` and retiring in the same epoch. Bump `poolDeposit` to `600_000_000` before the retirement epoch. (a) `c1` registered: `c1`'s balance increases by `1_500_000_000` in a single credit, and `utxosDeposited` decreases by `1_500_000_000` (stored), not `1_800_000_000` (current). (b) `c1` deregistered before the epoch boundary: `casTreasury` increases by the whole `1_500_000_000`, all-or-nothing — there is no per-pool split.
- **Existing golden data**: NONE for the aggregation or the stored-deposit reduction. `Combinators.hs:356-394` (`reapPool`) models the single-pool case and, as noted, reduces the pot by the current parameter.

### FEE-53: At PV < 9 the `MultiAsset` size cap is measured AFTER zero-pruning, so the same bytes can pass at PV 8 and fail at PV 9 for a different reason
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — prune-then-measure ordering decides whether a pre-Conway transaction decodes at all
- **Applies to**: Mary onward, at the PV 8 / PV 9 boundary. Combines FEE-09 (the cap) with FEE-10 (the zero gating); neither states the ordering.
- **Behaviour**: `decodeMultiAsset` runs the version-gated shape decoder first and the size check last: the `isMultiAssetSmallEnough ma` test at `Mary/Value.hs:337` measures whatever the branch produced. At PV < 9 that branch is `decodeWithPrunning = pruneZeroMultiAsset . MultiAsset <$> ...` (`:341-342`), so zero-quantity entries are dropped **before** they are counted and never contribute to `44n + 28p`. At PV >= 9 the zero entries fail the decode outright (`decodeNonZeroAmount`, `:343-345`) before the size check is ever reached. The consequence is that the same byte string can be rejected at both versions **for entirely different reasons**, or accepted at one and rejected at the other, and the reason matters to anything that surfaces decoder errors.
- **Naive-implementation trap**: Implementing the size cap as a pre-check on the raw decoded map at every protocol version — the natural "validate as you parse" ordering. At PV < 9 that counts entries the reference has already discarded, so a historical pre-Conway transaction whose zero entries push the raw count over the cap is rejected by the port and accepted by the node. The mirror-image trap is pruning at PV >= 9, which accepts what the node rejects (FEE-10).
- **Evidence**: `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:327-348`
```haskell
decodeMultiAsset decodeAmount = do
  ma <-
    ifDecoderVersionAtLeast (natVersion @12) decodeDijkstra $
      ifDecoderVersionAtLeast (natVersion @9) decodeConway decodeWithPrunning
  ma <$ unless (isMultiAssetSmallEnough ma) (fail "MultiAsset is too big to compact")   -- :337
  where
    decodeWithPrunning =
      pruneZeroMultiAsset . MultiAsset <$> decodeMap decCBOR (decodeMap decCBOR decodeAmount)
```
- **Consequence if wrong**: Divergence on historical pre-Conway blocks (a transaction wrongly rejected as "MultiAsset is too big to compact") and, in the other direction, a wrong error surface at Conway+ where the zero rejection must come first.
- **Test vector**: One policy, 1,600 asset entries, **all with quantity 0**. At PV 8: the prune runs first, the map becomes empty, `44*0 + 28*0 = 0 <= 65535`, and the decode SUCCEEDS yielding an empty `MultiAsset`. A pre-check port computes `44*1600 + 28 = 70_428 > 65535` and wrongly fails. At PV 9: the decode FAILS with `"MultiAsset cannot contain zeros"` — not with the size message. Second vector, mixing the two: one policy, 1,488 non-zero entries plus 100 zero entries. PV 8: prunes to 1,488, `44*1488+28 = 65_500 <= 65535`, ACCEPTED. PV 9: rejected on the zeros.
- **Existing golden data**: `cardano-ledger/eras/mary/impl/test/Test/Cardano/Ledger/Mary/ValueSpec.hs:102-116` covers pre-Conway acceptance of zero-bearing maps (looping `natVersion @4 .. @8`) and `:117-124` covers the size cap, but nothing combines them — the interaction above is untested.

### FEE-54: Every Alonzo ada-only output must hold at least 999,978 lovelace on mainnet — a directly checkable number the min-ada formula never states
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — 999,978 lovelace is the accept/reject boundary for every ada-only Alonzo output on mainnet
- **Applies to**: Alonzo (PV 5-6). Babbage onward replaces the word formula with the byte formula of FEE-03, and Mary's ada-only path short-circuits to the flat `minUTxOValue` (FEE-01).
- **Behaviour**: The consequence of FEE-02 plus FEE-05, made concrete. For an ada-only output with no datum hash, `utxoEntrySize = utxoEntrySizeWithoutVal (27) + size v (2) + dataHashSize SNothing (0) = 29`, so `getMinCoinTxOut` returns `29 * coinsPerUTxOWord`. With mainnet's Alonzo `lovelacePerUTxOWord = 34482` that is exactly **999,978 lovelace** — the reason the parameter was chosen as `quot(1_000_000, 29)` in the first place, so that an ada-only output would keep costing about one ada across the Mary-to-Alonzo transition. Adding a datum hash raises it to `39 * 34482 = 1,344,798`.
- **Naive-implementation trap**: Computing `size` of an empty `MultiAsset` as 0 rather than the hardcoded 2 (FEE-05 explains why the constant looks wrong and is nonetheless load-bearing). That gives a floor of `27 * 34482 = 931_014` and silently accepts every ada-only output in `[931_014, 999_977]` — a 68,964-lovelace-wide band that ordinary change outputs land in constantly. The error is invisible in any test whose fixtures carry assets, which is all ten of the ledger's own `calcMinUTxO` goldens.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxOut.hs:372-374,507-519` (`utxoEntrySize`, `getMinCoinTxOut`); `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:233-251` (the `Map.null m = 2` branch); asserted at `cardano-ledger/eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/Golden.hs:174-179`
```haskell
    it "utxo entry size of ada-only" $
      -- This value, 29, is helpful for comparing the alonzo protocol parameter utxoCostPerWord
      -- with the old parameter minUTxOValue.
      utxoEntrySize @AlonzoEra (mkBasicTxOut aliceAddr mempty) `shouldBe` 29
```
- **Consequence if wrong**: Alonzo-era replay accepts outputs the chain rejected with `OutputTooSmallUTxO`, on ordinary ada-only payments.
- **Test vector**: Alonzo, `coinsPerUTxOWord = 34482`. (a) Ada-only output, no datum hash, `Coin 999_978` -> ACCEPTED (exactly at the floor). (b) The same at `Coin 999_977` -> REJECTED. (c) The same at `Coin 931_014` -> REJECTED (this is the value a `size = 0` port would accept). (d) Ada-only output *with* a datum hash: floor is `(27+2+10) * 34482 = 1_344_798`.
- **Existing golden data**: `cardano-ledger/eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/Golden.hs:174-179` asserts the 29, and `:71-76` derives `coinsPerUTxOWordLocal = quot(minUTxO, 29)` from it, but no test asserts the resulting 999,978 lovelace as a min-ada answer.
