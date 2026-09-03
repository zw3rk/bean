# Adversarial review — `06-utxo-witness-rules.md` (UTX-01 .. UTX-60)

Reviewed against `cardano-ledger` at `a8202cd7f36e7be1029a581c21c75ed85ecabc55` (the revision the
catalogue names). Every `file:line` below is relative to `/Users/angerman/Projects/iohk/cardano-ledger`
and was read, not recalled. Test names were checked with `rg`; paths with `ls`/`wc`. Where a claim
depends on what ran on mainnet, `git log -S` / `git show` on this clone was used and the commit is cited.

## Verdict summary

| Verdict | Count | IDs |
|---|---|---|
| Total reviewed | 60 | UTX-01 .. UTX-60 |
| CONFIRMED | 42 | 01 03 04 05 06 07 08 09 11 12 21 22 23 24 26 27 29 30 31 32 33 34 35 36 37 38 39 42 43 44 45 46 47 48 49 50 53 55 56 57 59 60 |
| CORRECTED | 17 | 02 10 13 14 15 16 17 18 19 20 25 40 41 51 52 54 58 |
| REFUTED | 1 | 28 (the Alonzo/Babbage half; the Conway half stands) |
| UNVERIFIABLE | 0 findings; 3 sub-claims | see "Unverified sub-claims" below |
| DUPLICATE | 0 counted; 2 merge groups | 14+58; 57(2)(3)(4) ⊂ 22/17/18 |

The three corrections that matter most, in order:

1. **UTX-10** — Conway's `produced` **does** include `treasuryDonation`
   (`eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:115-117`). The catalogue says it does not.
   A reimplementation that follows the catalogue accepts unbalanced Conway transactions.
2. **UTX-28** — Alonzo/Babbage LEDGER **does** gate withdrawals + DELEGS on `Phase2Valid`
   (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Ledger.hs:122-132`). The catalogue says the
   opposite and cites the Shelley file, which Alonzo/Babbage do not use.
3. **UTX-14 / UTX-58** — the `OutputBootAddrAttrsTooBig → OutputTooBigUTxO` remap is the live
   injection path in **every era from Allegra to Dijkstra**, not just Allegra/Mary, and from Alonzo
   on the reported value is `OutputTooBigUTxO [(0,0,txOut)]`
   (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:188-189,762-763`).

Close behind: **UTX-13** and **UTX-17** are right about the *current* code but wrong about mainnet
history, and their CONSENSUS-CRITICAL grade does not survive that; **UTX-02**'s claim that ImpTests
compare failure *sets* is false — `submitFailingTx` is ordered list equality, so order goldens already
exist.

### Unverified sub-claims (kept out of the buckets)

- UTX-51: whether the committed `eras/conway/impl/golden/translations.cbor` contains a PV-9 instance
  carrying a `RegDepositTxCert`. The generator picks `version <- choose (eraProtVerLow, eraProtVerHigh)`
  (`eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Translation/TranslatableGen.hs:84-85`), i.e.
  9..11 at random; the CBOR was not decoded.
- UTX-46: the `Rules/Deleg.hs:325` citation — nothing distinctive at that line was checked; the
  substantive lines (`:228-229`, `:290-291`, `:301`, `:366`) are confirmed.
- UTX-01/06: whether `testLEDGER` in `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs`
  compares the failure list with ordered equality (`@?=`). Not read. The ImpTest path *is* ordered
  (see UTX-02).

---

## Corrections

### UTX-02 — ImpTests compare ordered lists, and an order golden already exists
- **Catalogue says**: "Existing golden data: NONE that asserts order explicitly; the ImpTest helpers compare *sets*".
- **Actually**: `submitFailingTxM` ends in `expectExprEqualWithMessage "…" predFailures expectedFailures`
  on a `NonEmpty` (`eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/ImpTest.hs:1374-1380`), which is
  `if actual == expected …` (`libs/cardano-ledger-binary/testlib/Test/Cardano/Ledger/Binary/TreeDiff.hs:233-234`).
  That is ordered list equality. The subset variant is a separate helper, `submitFailingSubsetTx`
  (`ImpTest.hs:1384-1391`). Consequently every multi-failure `submitFailingTx` in the repo is an order
  golden. Concrete example: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxoSpec.hs:134-141`
  expects `[ValueNotConservedUTxO …, ConwayDRepNotRegistered …]` — the UTXOW-derived failure first
  even though CERTS ran first, exactly as the prepend model predicts. The Shelley unit test at
  `UnitTests.hs:322-326` expects `[ValueNotConservedUTxO, BadInputsUTxO]` (VNC is predicate 7, BadInputs
  predicate 4 — newest first).
- **Replacement (Existing golden data)**: "Every multi-failure `submitFailingTx` is an order golden
  (`Shelley/ImpTest.hs:1374-1380` uses `==` on the `NonEmpty`). Direct examples:
  `.../Conway/Imp/UtxoSpec.hs:134-141` (`[UTXOW/UTXO ValueNotConservedUTxO, CERTS ConwayDRepNotRegistered]`)
  and `.../Shelley/UnitTests.hs:322-326` (`[ValueNotConservedUTxO, BadInputsUTxO]`). Use
  `submitFailingSubsetTx` only when order is not under test."

### UTX-10 — Conway `produced` includes the treasury donation
- **Catalogue says**: "Conway `treasuryDonation` is **not** in this equation — it is added to `utxosDonation` in `updateTreasuryDonation` after the fact."
- **Actually**: `conwayProducedValue pp isStakePool txBody = getProducedMaryValue pp isStakePool txBody <+> inject (txBody ^. treasuryDonationTxBodyL)`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:115-117`), wired in by `getProducedValue = conwayProducedValue` (`:124`).
  `updateTreasuryDonation` (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxo.hs:216-223`) is the
  *state* update and runs in addition, only for `Phase2Valid`. Dijkstra keeps it in `produced` too
  (the ImpTest at `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs:118` is named
  "sums outputs, fee, treasury donations and deposits across the batch").
  Also: `libs/cardano-ledger-api/test/Test/Cardano/Ledger/Api/Tx/Body.hs:172-182` has `evalBalanceTxBody`
  properties for Shelley..Babbage only; the file ends at line 182 with no Conway case.
- **Replacement (Behaviour, 4th bullet)**: "Conway: `produced` additionally includes
  `treasuryDonation` (`Conway/UTxO.hs:115-117`); the same coin is then moved into `utxosDonation` by
  `updateTreasuryDonation` (`Conway/Rules/Utxo.hs:216-223`) for phase-2-valid txs only."
- **Replacement (Test vector)**: add `treasuryDonation = 7 000 000` and require
  `inputs + wdrls + refunds + {P.A:5} + 500000000 == outputs + fee + 100000000 + 500000000 + {P.B:3} + 7000000`.
- **Replacement (Existing golden data)**: drop the `Body.hs:172-182` cite for Conway (no Conway
  property exists there); keep `.../Conway/Imp/UtxoSpec.hs:46-112`.

### UTX-13 — the lenient Mary check is a 2022 regression; mainnet Mary ran the strict form
- **Catalogue says**: (a) "A `TxOut` with any positive token quantity therefore never trips the check"; (b) "Alonzo fixed this"; (c) trap: "That rejects Mary-era token outputs that mainnet accepted → the node cannot replay history"; severity CONSENSUS-CRITICAL.
- **Actually**: (a) is true of the *current* source (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:275-283`;
  `pointwise` semantics `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:230-231`,
  `libs/cardano-data/src/Data/CanonicalMaps.hs:104-111`; TxOut amounts decode via `decodeWord64` so are
  non-negative, `Mary/Value.hs:300-303`). But the `Val.pointwise (<)` form was introduced by commit
  `3c1740839c` (2022-02-11, "Switch Utxo rule for ShelleyMA to new reusable Validation style", PR #2644).
  The removed code was `not $ Val.pointwise (>=) v (Val.inject $ scaledMinDeposit v minUTxOValue)`
  (`git show 3c1740839c -- eras/shelley-ma/impl/src/Cardano/Ledger/ShelleyMA/Rules/Utxo.hs`, removed
  lines around 184-195). Commit `312d551a34` (2022-04-04, "Fix 'UTxO entry too small' check") restored
  the original form **in Alonzo only** (1 file changed: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs`);
  its message states the two forms are not equivalent. Mary was mainnet's era from 2021-03 to 2021-09,
  a year before the regression, so mainnet Mary rejected `(Coin 1, {tok:1})` outputs. (b) is therefore
  wrong: Alonzo always had the strict form except for the Feb–Apr 2022 window. (c) is wrong: no
  mainnet Mary block contains such an output; both forms replay mainnet identically, because the
  current form is strictly more lenient (`c < m && all tokens < 0` ⊂ `c < m || any token < 0`).
- **Replacement (Behaviour, last two sentences)**: "This is a regression from PR #2644 (commit
  `3c1740839c`, 2022-02-11); the pre-refactor Mary rule was `not $ Val.pointwise (>=) …`, which flags
  `coin < minCoin || any token < 0`. Commit `312d551a34` (2022-04-04) restored the strict form for
  Alonzo only, so the Allegra/Mary rule in the current source is lenient while the Alonzo rule is strict.
  Mainnet's Mary era (pv 4, 2021) ran the strict form."
- **Replacement (Naive-implementation trap)**: "Implementing `coin(v) < minCoin` for Mary matches
  what mainnet actually enforced and replays every mainnet block; it disagrees with the *current*
  Haskell Allegra/Mary rule only on a transaction no mainnet block contains. Pick one and document
  it; for differential testing against the current node you must reproduce the lenient form."
- **Replacement (Test vector)**: keep, but label: "Expected **against the current Haskell source**:
  accept. A node built before `3c1740839c` rejects with `OutputTooSmallUTxO`."
- Severity: see re-grades.

### UTX-14 — the failure reported is `OutputTooBigUTxO` in every era after Shelley
- **Catalogue says**: vector "65-byte payload → reject with `OutputBootAddrAttrsTooBig [txOut]`", applies "all eras (Shelley through Dijkstra)".
- **Actually**: the predicate is checked in every era (Shelley `Rules/Utxo.hs:404`; Allegra `:221`;
  Alonzo `:565`; Babbage `:407`; Conway via `Babbage.babbageUtxoValidation` at `Conway/Rules/Utxo.hs:253`;
  Dijkstra `:434`), but it is always `Shelley.validateOutputBootAddrAttrsTooBig` injected through
  `shelleyToAllegraUtxoPredFailure`, whose last clause is
  `Shelley.OutputBootAddrAttrsTooBig outs -> OutputTooBigUTxO outs`
  (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:394`). Injection chains:
  Allegra `:97-98`; Mary `eras/mary/impl/src/Cardano/Ledger/Mary/Rules/Utxo.hs:18-19`;
  Alonzo `allegraToAlonzoUtxoPredFailure . shelleyToAllegraUtxoPredFailure` (`Alonzo/Rules/Utxo.hs:188-189`)
  where `Allegra.OutputTooBigUTxO xs -> OutputTooBigUTxO (fmap (0,0,) xs)` (`:763`);
  Babbage `Babbage/Rules/Utxo.hs:115-119`; Conway `Conway/Rules/Utxo.hs:163-166` with the same
  `(0,0,)` clause (`:441`); Dijkstra `Dijkstra/Rules/Utxo.hs:193-197`. Only Shelley reports
  `OutputBootAddrAttrsTooBig`. CBOR tags: Allegra/Alonzo `OutputTooBigUTxO` = 12 vs
  `OutputBootAddrAttrsTooBig` = 10 (`Allegra:377,379`; `Alonzo:680-683`); Conway 11 vs 10
  (`Conway/Rules/Utxo.hs:336-337`); Dijkstra 10 vs 9 (`Dijkstra/Rules/Utxo.hs:542-543`).
  The mapping dates from `b31c8ac22b` (2023-12-06) / `aac1381ed5` (2024-02-07) and has no test.
- **Replacement (Test vector)**: "65-byte payload → Shelley: `OutputBootAddrAttrsTooBig [txOut]`
  (tag 10). Allegra/Mary: `OutputTooBigUTxO [txOut]` (tag 12). Alonzo/Babbage: `OutputTooBigUTxO [(0,0,txOut)]`
  (tag 12). Conway: `OutputTooBigUTxO [(0,0,txOut)]` (tag 11). Dijkstra: same value, tag 10.
  Babbage+ also check the collateral return."

### UTX-15 — the size difference is exactly one byte
- **Catalogue says**: "using `tx.serialize().length` … over-counts by ~1–2 bytes".
- **Actually**: the wire form is `[body, wits, isValid, auxData]` and `IsValid` encodes as one byte
  (`0xf4`/`0xf5`); the 3- and 4-element list headers are both one byte. `sizeTxForFeeCalculation`
  = `|body| + |wits| + (|aux| or 1) + 1` (`libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:203-211`),
  so wire size = `sizeTxF + 1` exactly. `alonzoMinFeeTx` uses `tx ^. sizeTxF`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:453-457`).
- **Replacement**: "over-counts by exactly 1 byte (the `IsValid` boolean)".

### UTX-16 — stride and multiplier are constants, not parameters
- **Catalogue says**: vector "`stride = 25600`, `multiplier = 1.2`, `basePerByte = 15`" as if three knobs.
- **Actually**: only `minFeeRefScriptCostPerByte` is a protocol parameter. `ppRefScriptCostMultiplierG`
  and `ppRefScriptCostStrideG` are constant getters `1.2` and `25_600`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:984-985`), consumed by `getConwayMinFeeTx`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Tx.hs:102-113`). Everything else in the finding is confirmed
  (`Conway/UTxO.hs:157-170`, `Conway/Tx.hs:133-142`).
- **Replacement (Behaviour)**: "`stride = 25 600` bytes and `multiplier = 1.2` are hard-coded in the era
  (`Conway/PParams.hs:984-985`); only `minFeeRefScriptCostPerByte` is governable."

### UTX-17 — enforced on mainnet for the whole Alonzo era; dropped from the Alonzo rule in Dec 2022
- **Catalogue says**: "A mainnet Alonzo block containing a tx with more collateral inputs than `maxCollateralInputs` would then be rejected"; severity CONSENSUS-CRITICAL; "first *called* in Babbage".
- **Actually**: the current Alonzo rule indeed has the comment at `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:584`
  and no call (only Babbage `:427` and Dijkstra `:454` call `validateTooManyCollateralInputs`). But the
  check was live in Alonzo from its introduction (`a1b0edc2d7`, 2021-05-06: `numColl <= maxColl ?! TooManyCollateralInputs maxColl numColl`)
  through `ccc9931379` (2022-02-11) and `acd88e8a76` (2022-07-06, still `runTest $ validateTooManyCollateralInputs pp txBody`),
  and was removed by `546b83dd5f` (2022-12-12, "Redo how we manage deposits (#3127)") — a deletion of
  the single `runTest` line with no replacement. Mainnet had been in Babbage since 2022-09-22, so no
  Alonzo-era block on mainnet (or on preprod/preview) was ever validated without this check. Both
  behaviours replay history identically; the difference is observable only against the current node on
  a synthetic Alonzo-era chain.
- **Replacement (Behaviour, last sentence)**: "The call was present in Alonzo until commit `546b83dd5f`
  (2022-12-12), i.e. for mainnet's entire Alonzo era; it was dropped, apparently by accident, after the
  Babbage hard fork. Babbage (`:427`) and Dijkstra (`:454`) call it."
- **Replacement (Naive-implementation trap / Consequence)**: "Enforcing the bound in Alonzo replays
  every historical block (all of them satisfied it) but disagrees with the current Haskell rule on a
  transaction no historical block contains. Match the current source for differential testing; either
  choice is safe for replay."
- Severity: see re-grades.

### UTX-18 — golden cite is only `InsufficientCollateral`
- **Catalogue says**: "the positive cases are `.../Alonzo/Imp/UtxoSpec.hs:92-117`" (for `ScriptsNotPaidUTxO`, `CollateralContainsNonADA`, `IncorrectTotalCollateralField`).
- **Actually**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:92-117` is one
  test, "Insufficient collateral", asserting `InsufficientCollateral` only. `ScriptsNotPaidUTxO`,
  `CollateralContainsNonADA` and `NoCollateralInputs` are asserted by no test file under
  `test/`, `testlib/` or `test-suite/` (repo-wide `rg -l`). `IncorrectTotalCollateralField` is asserted at
  `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:154-178` (`disableInConformanceIt "Incorrect collateral total"`).
  The behaviour itself is confirmed (`Alonzo/Rules/Utxo.hs:300-315`; Dijkstra `:308-316`).
- **Replacement (Existing golden data)**: "NONE for the skip case. Positive cases: `InsufficientCollateral`
  at `.../Alonzo/Imp/UtxoSpec.hs:92-117`; `IncorrectTotalCollateralField` at
  `.../Babbage/Imp/UtxosSpec.hs:154-178`. `ScriptsNotPaidUTxO`, `CollateralContainsNonADA`,
  `NoCollateralInputs` have no test."

### UTX-19 — the "naive trap" is not a trap; the real one is floor/round
- **Catalogue says**: "computing `required = ceil(fee * pct / 100)` and then `balance >= required` … rejects a balance that Haskell accepts", followed by an admission that it could not find a case.
- **Actually**: for integer `balance`, `balance >= ceil(x)` ⇔ `balance >= x` ⇔ `100·balance >= fee·pct`.
  The ceiling form is *equivalent* to the scaled comparison (`Alonzo/Rules/Utxo.hs:356-363`), which is why
  the ImpTest computes the expectation with `ceiling` (`.../Alonzo/Imp/UtxoSpec.hs:116-117`). The only
  wrong implementations are `floor` or round-half-down.
- **Replacement (Naive-implementation trap)**: "computing `required = floor(fee × pct / 100)` (or
  `round`). Example: `pct = 150`, `fee = 3`, balance `4`: Haskell rejects (`400 >= 450` is false);
  a floor-based check accepts (`floor(4.5) = 4 <= 4`). Reported failure:
  `InsufficientCollateral (DeltaCoin 4) (Coin 5)`. A `ceiling`-based check is equivalent to the
  Haskell predicate."

### UTX-20 — golden cite does not test `CollateralContainsNonADA`
- **Catalogue says**: "Existing golden data: `.../Babbage/Imp/UtxosSpec.hs:154-178`".
- **Actually**: that range is `disableInConformanceIt "Incorrect collateral total"` (`eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:154`)
  asserting `IncorrectTotalCollateralField (DeltaCoin 3_000_000) (Coin 1_000_000)` (`:176-178`); the
  collateral is ada-only. `CollateralContainsNonADA` is asserted nowhere. Behaviour confirmed
  (`Babbage/Rules/Utxo.hs:274-307`); the vector's expected reported value `5 ada + {P.T:7}` is right
  (`utxoCollateralHasOnlyAda` is false ⇒ `valueWithNonAda = collateralBalance`, `:294-299`).
- **Replacement (Existing golden data)**: "NONE — `CollateralContainsNonADA` is not asserted by any
  test; the only nearby test is the ada-only `IncorrectTotalCollateralField` case at
  `.../Babbage/Imp/UtxosSpec.hs:154-178`."

### UTX-25 — the second withdrawal failure has three names, by version
- **Catalogue says**: vector expects "`WrongNetworkWithdrawal Mainnet {acct}` and `ConwayWithdrawalsMissingAccounts`".
- **Actually**: `ConwayWithdrawalsMissingAccounts` exists only at Conway pv 11 (LEDGER path,
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:398-404` →
  `shelleyToConwayLedgerPredFailure`, `:202`). At pv 9–10 the same condition is reported from the CERTS
  base case as `CertsFailure (WithdrawalsNotInRewardsCERTS …)` (`Conway/Rules/Certs.hs:233-244`), which
  also swallows the incomplete-amount case. Shelley–Babbage report `ShelleyWithdrawalsMissingAccounts`
  (`Shelley/Rules/Ledger.hs:369-374`). Also note the UTXO-side check is static (`runTestOnSignal`) from
  Alonzo on (`Alonzo/Rules/Utxo.hs:573`, `Babbage:415`), i.e. skipped on mempool re-application.
- **Replacement (Test vector, first case)**: "expect **both** `WrongNetworkWithdrawal Mainnet {acct}`
  (UTXO) and, in LEDGER: `ShelleyWithdrawalsMissingAccounts` (Shelley–Babbage),
  `CertsFailure (WithdrawalsNotInRewardsCERTS {acct→0})` (Conway pv 9–10), or
  `ConwayWithdrawalsMissingAccounts` (Conway pv 11)." Golden for the Conway split:
  `.../Conway/Imp/CertsSpec.hs:100-149` (gated on `hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule`).

### UTX-40 — the MIR quorum failure does have a golden
- **Catalogue says**: "Existing golden data: NONE".
- **Actually**: `MIRInsufficientGenesisSigsUTXOW` is asserted at
  `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/Mir.hs:197`. Babbage still runs it:
  `transitionRules = [babbageUtxowMirTransition @era >> babbageUtxowTransition @era]`
  (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:439`, body `:310-323`); Alonzo at
  `Alonzo/Rules/Utxow.hs:371`; Conway drops it (`Conway/Rules/Utxow.hs:209`). The genesis-delegate
  witness part (`Shelley/UTxO.hs:194-201`) has no test.
- **Replacement (Existing golden data)**: "`.../Shelley/Examples/Mir.hs:197` for
  `MIRInsufficientGenesisSigsUTXOW`; NONE for the `Map.intersection genDelegs pup` witness rule."

### UTX-41 — Conway constructor names are version-dependent
- **Catalogue says**: vector uses `ShelleyIncompleteWithdrawals` / `ShelleyWithdrawalsMissingAccounts` and cites `.../Conway/Imp/CertsSpec.hs:100-149` as if the names carried over.
- **Actually**: predicate confirmed (`libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:213-217`,
  `lookupAccount` network filter `:262-264`). Names: Shelley–Babbage `ShelleyIncompleteWithdrawals {acct → Mismatch supplied expected}`
  (`eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:537`); Conway pv 9–10 a single
  `CertsFailure (WithdrawalsNotInRewardsCERTS (Withdrawals {acct → supplied}))` with no `Mismatch`
  (`Conway/Rules/Certs.hs:238-244`); Conway pv 11 `ConwayIncompleteWithdrawals {acct → Mismatch …}` /
  `ConwayWithdrawalsMissingAccounts`. `CertsSpec.hs:100-149` branches on exactly this (`:123-131`).
- **Replacement (Test vector)**: append "Conway pv 9–10 reports every case as
  `WithdrawalsNotInRewardsCERTS (Withdrawals {acct → suppliedAmount})`; pv 11 uses
  `ConwayIncompleteWithdrawals` / `ConwayWithdrawalsMissingAccounts`."

### UTX-51 — the cited ImpTests are V1/V2 translation tests, not the PV-9 omission
- **Catalogue says**: "Existing golden data: `.../Conway/Imp/UtxosSpec.hs:257-291`; `eras/conway/impl/golden/translations.cbor`".
- **Actually**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxosSpec.hs:256-291` is
  `describe "Certificates" / "Translated" / RegDepositTxCert {V1, V2} / UnRegDepositTxCert {V1, V2}` —
  it checks that deposit-carrying certs translate in PlutusV1/V2 contexts and never inspects the V3
  deposit field or pv 9. The behaviour is confirmed (`eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:601-610`,
  gated by `hardforkConwayBootstrapPhase`). The golden CBOR is produced with a random major version
  in 9..11 (`.../Alonzo/Translation/TranslatableGen.hs:84-85`); whether a pv-9 `RegDepositTxCert` instance
  is in the committed file was not verified.
- **Replacement (Existing golden data)**: "NONE that asserts the pv-9 `Nothing`.
  `.../Conway/Imp/UtxosSpec.hs:256-291` covers PlutusV1/V2 translation of the same certs;
  `translations.cbor` may contain pv-9 instances (random pv, `TranslatableGen.hs:84-85`) — decode and
  check before relying on it."

### UTX-52 — CERTS is not void in Dijkstra; ENTITIES calls it
- **Catalogue says**: "Conway's `CERTS`/`DELEGS` rule names are `VoidEraRule` in Dijkstra" and ENTITIES "replaces Conway's CERTS".
- **Actually**: `EraRule "DELEGS" DijkstraEra = VoidEraRule` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Era.hs:106`)
  but `EraRule "CERTS" DijkstraEra = Conway.CERTS DijkstraEra` (`:236`), `CERT` is Dijkstra's own (`:244`),
  `DELEG` is `Conway.DELEG` (`:246`). ENTITIES invokes `trans @(EraRule "CERTS" era)`
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:296`) between applying withdrawals
  (`:294`) and validating direct deposits (`:301`). Everything else in the finding is confirmed
  (`Dijkstra/Rules/Ledger.hs:396-482`; five-field `UtxoEnv slot pp pState certState utxo`).
- **Replacement**: "ENTITIES wraps Conway's CERTS (`Entities.hs:296`) and additionally owns
  withdrawals, direct deposits and balance intervals. `DELEGS` is `VoidEraRule`; `CERTS` and `DELEG` are
  Conway's rules instantiated at Dijkstra (`Era.hs:106,236,246`)."

### UTX-54 — legacy mode is keyed on the top-level tx's Plutus scripts, not "anywhere in the batch"
- **Catalogue says**: "the mere presence of a PlutusV1/V2/V3 script anywhere in the batch changes the balancing rule for the entire batch"; vector "With a PlutusV3 script anywhere in the batch → reject".
- **Actually**: `dsattPlutusLegacyMode = not $ Set.null $ Set.filter (<= PlutusV3) languagesUsed`
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:153`) where `languagesUsed` (`:146-147`) is derived
  from `plutusScriptsUsed`, which is `resolveNeededPlutusScriptsWithPurpose protVer scriptsProvided scriptsNeeded`
  with `scriptsNeeded = getScriptsNeeded utxo txBody` for the **top-level body** (`:124-127`).
  `getDijkstraScriptsNeeded` is Conway's needs of that body plus its guards
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:187-197`); it does not descend into
  sub-transactions. Sub-transactions compute their own `dsastPlutusLanguagesUsed`
  (`Dijkstra.hs:198-199`) and nothing folds those into the top-level flag. The ImpTest enables legacy
  mode by adding a PlutusV3-locked input to the **top** tx (`.../Dijkstra/Imp/UtxoSpec.hs:264-266`).
  Note also `eraMaxLanguage = PlutusV3` for Dijkstra (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:469`),
  so at this revision any Plutus script needed by the top-level tx turns legacy mode on.
- **Replacement (Behaviour)**: "Legacy mode is set iff a Plutus script of version ≤ V3 is *needed by
  the top-level transaction* (`Dijkstra.hs:124-127,146-153`). Scripts needed only by sub-transactions
  do not set it. Since `eraMaxLanguage = PlutusV3` (`Dijkstra/Scripts.hs:469`), at this revision that
  means any top-level Plutus script."
- **Replacement (Test vector)**: add the discriminating case: "Batch balanced overall but not at the top
  level, with a PlutusV3 script needed **only by a sub-transaction** → **accept** (normal mode). Same
  batch with the V3 script needed by the top-level tx → `ValueNotConservedInLegacyMode`." Flag as
  Dijkstra-in-flux: re-verify before cutting vectors.

### UTX-58 — scope is every era after Shelley, including Alonzo+ with the `(0,0,)` triple
- **Catalogue says**: "Applies to: Allegra/Mary translation of Shelley UTXO failures".
- **Actually**: see UTX-14. The chain is live in Allegra, Mary, Alonzo, Babbage, Conway and Dijkstra;
  in Alonzo+ the value becomes `OutputTooBigUTxO [(0,0,txOut)]` (`Alonzo/Rules/Utxo.hs:763`,
  `Conway/Rules/Utxo.hs:441`). Origin: `b31c8ac22b` (2023-12-06) / `aac1381ed5` (2024-02-07).
- **Replacement (Applies to)**: "Allegra through Dijkstra (every era whose UTXO rule injects
  `ShelleyUtxoPredFailure` through `shelleyToAllegraUtxoPredFailure`). Alonzo+ report
  `OutputTooBigUTxO [(0,0,txOut)]`."
- Recommend merging into UTX-14 (see Duplicates).

---

## Refutations

### UTX-28 — Alonzo/Babbage LEDGER does skip withdrawals and DELEGS for a phase-2-invalid tx
- **Catalogue says**: "In Alonzo/Babbage, by contrast, `LEDGER` runs `DELEGS` **unconditionally** — see
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledger.hs:332-354`, which has no `IsValid` test at
  all … DELEGS **does** produce predicate failures for a phase-2-invalid Alonzo/Babbage tx"; trap:
  "skipping certificate processing for phase-2-invalid txs in Alonzo/Babbage (Haskell does not)";
  vector: "The Babbage analogue with a bad certificate **does** report the DELEGS failure."
- **Proof**: Alonzo and Babbage do not use the Shelley LEDGER transition.
  `type instance EraRule "LEDGER" AlonzoEra = LEDGER AlonzoEra` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Era.hs:79`);
  Babbage: `transitionRules = [Alonzo.ledgerTransition @LEDGER]` (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Ledger.hs:111`).
  `Alonzo.ledgerTransition` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Ledger.hs:114-142`):
  ```haskell
    certState' <-
      if tx ^. isPhase2ValidTxL == Phase2Valid
        then do
          let withdrawals = tx ^. bodyTxL . withdrawalsTxBodyL
          Shelley.testIncompleteAndMissingWithdrawals (certState ^. certDStateL . accountsL) withdrawals
          trans @(EraRule "DELEGS" era) $ TRC (…, certState & certDStateL . accountsL %~ drainAccounts withdrawals, …)
        else pure certState
  ```
  So for `IsValid False` in Alonzo/Babbage: no withdrawal check, no DELEGS, original `certState`
  returned, UTXOW/UTXO still run — the same shape as Conway. Had the catalogue been followed, a
  reimplementation would apply certificate state changes (DELEGS returns the new `certState'`, which
  is placed into the resulting `LedgerState`) for invalid transactions — chain divergence.
- **Replacement (Behaviour, second paragraph)**: "Alonzo and Babbage behave the same way: `Alonzo.ledgerTransition`
  gates both the withdrawal check and `DELEGS` on `Phase2Valid` (`Alonzo/Rules/Ledger.hs:122-132`) and
  passes the untouched `certState` through otherwise. Shelley–Mary have no `IsValid`, so
  `Shelley/Rules/Ledger.hs:332-354` is unconditional only because every tx is phase-2 valid there."
- **Replacement (Naive-implementation trap)**: "running the certificate rule (or the withdrawal check)
  for a phase-2-invalid transaction in any era from Alonzo on."
- **Replacement (Test vector)**: "Conway tx with `IsValid False`, wrong `currentTreasuryValue`, and an
  `UnRegDepositTxCert` with a wrong refund → neither `ConwayTreasuryValueMismatch` nor
  `RefundIncorrectDELEG`; only the collateral is consumed. Babbage tx with `IsValid False` and a
  `UnRegTxCert` for an unregistered credential → **no** `StakeKeyNotRegisteredDELEG`; only the
  collateral is consumed." The Conway half of the finding (`Conway/Rules/Ledger.hs:376-442`) is confirmed.

---

## Severity re-grades

| ID | Current | Correct | Why |
|---|---|---|---|
| UTX-03 | CONSENSUS-CRITICAL | COSMETIC | No production STS in `eras/` or `libs/` has more than one `transitionRules` entry (multiline `rg` over the repo: the only comma hits are inside single `do` blocks of small-steps test examples `CommitReveal.hs:156-182`, `Sum.hs:33-`). There is nothing to implement; keep as a framework note. |
| UTX-13 | CONSENSUS-CRITICAL | INTEROP | Mainnet's Mary era ran the strict form (commit history above); no historical block is affected. Observable only in differential tests against the current node. |
| UTX-17 | CONSENSUS-CRITICAL | INTEROP | Check was enforced for mainnet's whole Alonzo era (removed 2022-12-12, after the Babbage HF). Both behaviours replay history. |
| UTX-10 | CONSENSUS-CRITICAL | keep | But note the finding as written is *wrong* on the donation, which is the consensus-critical part. |
| UTX-28 | CONSENSUS-CRITICAL | keep | Direction inverted for Alonzo/Babbage (see Refutations). |

---

## Duplicates

1. **UTX-14 + UTX-58** — after correction both describe the same observable: predicate
   `bootstrapAddressAttrsSize > 64`, reported as `OutputTooBigUTxO` in every era but Shelley. Keep
   UTX-14 (behaviour + vector table by era); fold UTX-58's commit history and tag table into it.
2. **UTX-57 items (2), (3), (4)** restate UTX-22 ("Dijkstra never calls `disjointRefInputs`"), UTX-17
   ("first enforced in Babbage … and again in Dijkstra") and UTX-18 ("Dijkstra generalises the trigger").
   Keep UTX-57 as the Dijkstra index but replace those three items with cross-references so a vector
   author does not write the same case twice.
3. **UTX-01, UTX-06, UTX-31** all use the `UnitTests.hs:322-326` vector (non-existent input, fee 0).
   Not duplicates in claim, but the vectors should differ — see Vector quality.

---

## Vector quality

- **UTX-01** — vector is fine but non-checkable without the order. Per UTX-02's (confirmed) model the
  Shelley UTXO accumulator ends `[ValueNotConservedUTxO, FeeTooSmallUTxO, InputSetEmptyUTxO, ExpiredUTxO]`;
  the two `SubTrans` reversals (UTXOW, LEDGER) cancel. State the expected list in that order.
- **UTX-06** — identical to UTX-01/UTX-31. Improved vector: valid `ttl`, non-existent input, fee 0,
  otherwise well-formed ⇒ exactly `[ValueNotConservedUTxO (Mismatch consumed produced), BadInputsUTxO {i}, FeeTooSmallUTxO (Mismatch 0 minFee)]`
  (predicates 7, 4, 3 — newest first). This isolates "fee before bad-inputs" from the UTX-01 set.
- **UTX-10** — add `treasuryDonation` to the produced side (see Corrections).
- **UTX-12** — "one tx containing two `RegPoolTxCert` for the same fresh pool id" is undecodable from
  Conway on: `ctbrCerts` is an `OSet` (`eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:130`) whose
  decoder is `decodeSetLikeEnforceNoDuplicates` (`libs/cardano-data/src/Data/OSet/Strict.hs:109-116`).
  Improved: Shelley–Babbage keep the identical pair; Conway+ use two `RegPoolTxCert` for the same id
  with different `sppCost` → still charged once (`Shelley/TxCert.hs:626-630` keys on `sppId`).
- **UTX-13** — label the expected result as "current Haskell source" and add the historical
  expectation (reject) so the harness can encode both (see Corrections).
- **UTX-14** — expected failure must be per era (see Corrections). The 64-byte accept / 65-byte reject
  boundary is right (`Shelley/Rules/Utxo.hs:562`).
- **UTX-17** — vector is right against the current source; label it "current source; historical node
  rejects in Alonzo".
- **UTX-19** — replace the trap example (see Corrections). The boundary case (`300 >= 300`) is a good
  vector; keep it.
- **UTX-25 / UTX-41** — constructor names by version (see Corrections).
- **UTX-28** — Babbage half of the vector inverted (see Refutations).
- **UTX-54** — add the sub-tx-only Plutus case (see Corrections).
- **UTX-52/53** — "reject with `BadInputsUTxO` (twice)": correct; the ImpTest at
  `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/LedgerSpec.hs:25-45` is the golden and
  the two checks are `Dijkstra/Rules/Utxo.hs:389` and `:392`.
- **UTX-57(6)** — `AccountBalanceUpperBound (Exclusive 10)` with balance 10 → reject; balance 9 →
  accept: confirmed by `Entities.hs:398-403`; golden `.../Dijkstra/Imp/EntitiesSpec.hs:287` ("Interval
  bounds are checked at their boundaries").
- **UTX-03** — "N/A" is acceptable given the re-grade.

---

## Missing golden data

Paths: all 29 cited files exist (`ls`/`wc -l` on every path in the catalogue); `eras/*/impl/golden/tx.cbor`
exists for all seven eras, `translations.cbor` for alonzo/babbage/conway/dijkstra, `eras/*/impl/cddl/data`
for all seven, `libs/cardano-ledger-conformance/` exists. Era-specific `UtxoSpec.hs`/`UtxosSpec.hs` cites
were checked against the named era's copy; no wrong-era cite was found. Items that are wrong or weaker
than claimed:

| ID | Claimed | Actual |
|---|---|---|
| UTX-02 | "NONE" asserts order | Ordered goldens exist: `Conway/Imp/UtxoSpec.hs:134-141`; `Shelley/UnitTests.hs:322-326`; every multi-failure `submitFailingTx`. |
| UTX-10 | `Api/Tx/Body.hs:172-182` | Shelley..Babbage only; no Conway `evalBalanceTxBody` property (file ends at 182). |
| UTX-18 | `Alonzo/Imp/UtxoSpec.hs:92-117` positive cases | Only `InsufficientCollateral`. |
| UTX-20 | `Babbage/Imp/UtxosSpec.hs:154-178` | Asserts `IncorrectTotalCollateralField` on ada-only collateral; `CollateralContainsNonADA` untested. Test is `disableInConformanceIt`. |
| UTX-26 | `Alonzo/Imp/UtxosSpec.hs:186-198` | "Invalid plutus script fails in phase 2" at `:190-198`; the helper `impAlonzoExpectTxSuccess` (`Alonzo/ImpTest.hs:545-561`) checks only UTxO membership of collateral/inputs/outputs — **not** `utxosFees`. The fee-pot claim has no golden. |
| UTX-27 | `Babbage/Imp/UtxowSpec/Invalid.hs:125-149` | "Inline datum with a failing script" `:114-149` via `submitPhase2Invalid_`; `impBabbageExpectTxSuccess` (`Babbage/ImpTest.hs:110-121`) checks the collateral return is in the UTxO at `collOuts` (i.e. the `TxIx |outputs|` placement) — good — but not `utxosFees`. |
| UTX-38 | `Conway/Imp/UtxowSpec.hs:57-97` | Pre-11 case at `:57`; the pv ≥ 11 case at `:74` is `disableInConformanceIt`. |
| UTX-40 | NONE | `Shelley/Examples/Mir.hs:197` asserts `MIRInsufficientGenesisSigsUTXOW`. |
| UTX-42 | `Conway/Imp/LedgerSpec.hs:134` | Exists, as `disableInConformanceIt` (plain `it` grep misses it). |
| UTX-43 | `LedgerSpec.hs:79-206` | Four cases at `:79, :107, :155, :207` — range should be `79-223`. |
| UTX-47 | `Shelley/Rules/Deleg.hs:71` | `testProperty "properties of the DELEG STS"` at `:70-71`; a chain-trace property that never names `GenesisKeyNotInMappingDELEG`/`DuplicateGenesis*` — treat as no golden for those constructors. |
| UTX-51 | `Conway/Imp/UtxosSpec.hs:257-291` | V1/V2 translation tests; pv-9 omission not asserted (see Corrections). |
| UTX-56 | `Dijkstra/Imp/CertSpec.hs:22-53` xit | Confirmed: both `xit` (`:22`, `:53`). |
| §J | "constrained-generator UTXO/UTXOW/UTXOS properties are disabled (`STS.hs:400`, `:421`)" | Correct in effect with a nuance: `utxoTests` (`libs/cardano-ledger-test/src/Test/Cardano/Ledger/STS.hs:418-423`) enables `prop_UTXOW`/`prop_UTXOS` but is itself referenced only from the commented line `:400`; `prop_UTXO` is commented at `:421`. |
| UTX-13 | `Mary/Examples/MultiAssets.hs:653-658` | File exists and is the only test file naming `OutputTooBigUTxO`; the exact lines were not read. |

Confirmed as cited (path, era and line range all check out): UTX-01 (`UnitTests.hs:322-326`, `:400`,
`:403`), UTX-04 (`UtxosSpec.hs:520-538`, expects `CollectErrors [NoCostModel PlutusV3]`), UTX-07 (`:448`),
UTX-09 (`:428`), UTX-11 (`Conway/Imp/UtxoSpec.hs:46-112` — it sets `ppKeyDepositL .~ Coin 1` at `:81`
between registration and deregistration, so it *does* exercise stored-vs-current; `Shelley/Imp/DelegSpec.hs:209`),
UTX-12, UTX-16 (`:143-192`, three cases `:170,174,179`), UTX-19 (`Regression.hs:126-136`), UTX-22
(`UtxosSpec.hs:107-129`, gated `whenMajorVersionAtMost @10` / `AtLeast @11`), UTX-23 (`:74-88`),
UTX-30, UTX-32, UTX-33, UTX-34/35 (`:133-146` branches on Babbage), UTX-36, UTX-37, UTX-39
(`ExtraRedeemers [AsIx 2]` at `:285`), UTX-41 (`UnitTests.hs:514-540`; `CertsSpec.hs:100-149`),
UTX-44, UTX-45, UTX-46, UTX-50, UTX-52/53, UTX-54 (`:235-390`), UTX-55, UTX-57.

---

## Uncovered predicate failures

Verified by `rg -l` over `eras/**/{test,testlib,test-suite}` and `libs/**/{test,testlib}` excluding
`Arbitrary.hs`, `Binary/`, CDDL, `TreeDiff` and `Golden.hs`. Ranked by how likely a reimplementation
is to get the *behaviour* wrong, given what this review found.

| # | Failure | Why it ranks here |
|---|---|---|
| 1 | `OutputBootAddrAttrsTooBig` | No test at all; and the constructor remap (UTX-14/58) has gone unnoticed since 2023-12 precisely because of this. Size = HD payload + unknown attrs only (`Address.hs:334-341`). |
| 2 | `OutsideValidityIntervalUTxO` | No test; exclusive upper bound (`Allegra/Scripts.hs:504-509`) is the classic off-by-one. |
| 3 | `TooManyCollateralInputs` | No test; era-dependent presence (UTX-17) and `Set.size` semantics. |
| 4 | `MaxTxSizeUTxO` | No test; size excludes `IsValid` (UTX-15). |
| 5 | `CollateralContainsNonADA` | No test; Babbage's three-way reported value (`Babbage/Rules/Utxo.hs:290-299`). |
| 6 | `OutsideForecast` | No test; depends on `unsafeLinearExtendEpochInfo` (`Alonzo/Rules/Utxo.hs:390-398`). |
| 7 | `ScriptsNotPaidUTxO`, `NoCollateralInputs` | No test; both gated by the non-empty-redeemers trigger (UTX-18). |
| 8 | `WrongNetworkWithdrawal`, `WrongNetwork` (outputs) | No test in Shelley–Conway (`WrongNetwork\b` matches only `Dijkstra/Imp/EntitiesSpec.hs`); static from Alonzo on; pairs with a version-dependent LEDGER failure (UTX-25). |
| 9 | `OutputTooBigUTxO` (genuine 4000-byte case) | Only the legacy Mary example. Note Alonzo+ carry `(Int, Int, TxOut)` triples. |
| 10 | `GenesisKeyNotInMappingDELEG`, `DuplicateGenesisDelegateDELEG`, `DuplicateGenesisVRFDELEG`, `MIRCertificateTooLateinEpochDELEG` | No unit/Imp test; only the DELEG trace property. UTX-47's "same delegate key" accept case is a real edge. |
| 11 | `StakeKeyHasNonZeroAccountBalanceDELEG` | No test naming it; order inside `ConwayUnRegCert` (refund check first) is untested. |
| 12 | `ShelleyWithdrawalsMissingAccounts` | No test (Conway's `ConwayWithdrawalsMissingAccounts` is covered in `CertsSpec.hs`). |
| 13 | `ValueNotConservedUTxO` with `treasuryDonation` (Conway) | Covered only in Dijkstra (`Dijkstra/Imp/UtxoSpec.hs:118`); given UTX-10's error, add a Conway vector. |
| 14 | Dijkstra `RefundIncorrectDELEG` across sub-txs | `CertSpec.hs:22,53` pending (`xit`). |
| 15 | `ConwayTreasuryValueMismatch` | `rg` finds the name only in `Conway/Imp/UtxosSpec.hs`, `Conway/Examples.hs` and the translation generator; not verified that any test asserts it. |

Covered (for the record): `InsufficientCollateral`, `IncorrectTotalCollateralField` (conformance-disabled),
`BabbageNonDisjointRefInputs`, `ExUnitsTooBigUTxO`, `WrongNetworkInTxBody`, `InputSetEmptyUTxO`,
`ExpiredUTxO`, `FeeTooSmallUTxO`, `OutputTooSmallUTxO`, `MIRInsufficientGenesisSigsUTXOW`,
`PPViewHashesDontMatch`/`ScriptIntegrityHashMismatch`, `Missing/ExtraRedeemers`,
`MissingRequiredDatums`, `NotAllowedSupplementalDatums`, `UnspendableUTxONoDatumHash`,
`RedeemerPointerPointsToNothing`, `MalformedScriptWitnesses`, `MalformedReferenceScripts`,
`ValidationTagMismatch`, `Missing/ExtraneousScriptWitnessesUTXOW`, `ScriptWitnessNotValidatingUTXOW`,
`InvalidWitnessesUTXOW`, `MissingVKeyWitnessesUTXOW`, `MissingTxMetadata`, `MissingTxBodyMetadataHash`,
`ConflictingMetadataHash`, `StakeKeyNotRegisteredDELEG`, `AccountAlreadyRegistered` (via injection),
`Delegatee*NotRegisteredDELEG`, `Deposit/Refund/IncorrectDepositDELEG`, `ConwayWdrlNotDelegatedToDRep`,
`ConwayTxRefScriptsSizeTooBig`, `WithdrawalsNotInRewardsCERTS`, `ConwayIncompleteWithdrawals`,
and the Dijkstra set `PtrPresentInCollateralReturn`, `WithdrawalsExceedAccountBalance`,
`ValueNotConservedInLegacyMode`, `MissingRequiredGuards`, `MalformedGuardDatums`,
`ExceededBalancesInWithdrawals`, `IncompleteWithdrawals`, `MissingAccountsInWithdrawals`,
`BalancesOutsideAccountBalanceIntervals`.

---

## Gaps

Behaviours the catalogue does not state, each with the risk.

1. **Static/non-static drift for native-script validation** — Alonzo runs
   `Shelley.validateFailedNativeScripts` under `runTestOnSignal` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:338`)
   while Babbage+ run `validateFailedBabbageScripts` under `runTest` (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:364`).
   On mempool re-application (UTX-05) Alonzo skips timelock re-validation and Babbage+ re-run it.
   Risk: mempool divergence at a slot-boundary for `RequireTimeExpire` scripts.
2. **Dijkstra static checks** — `PtrPresentInCollateralReturn` is `failOnJustStatic`
   (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:261`) and `MissingRequiredGuards` is
   `runTestOnSignal` (`Dijkstra/Rules/Utxow.hs:314`); `MalformedGuardDatums` is `runTest` (`:317`).
   UTX-57 should say which are skipped on re-apply.
3. **`whenFailureFree` is also used outside UTXOS** — `whenFailureFreeDefault ledgerState` in the
   Conway and Dijkstra MEMPOOL rules (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Mempool.hs:126`,
   `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Mempool.hs:206`). UTX-01's "used only inside
   UTXOS" is slightly too strong; affects mempool failure sets only.
4. **Conway pv 11 LEDGER also mutates DRep expiries before CERTS** —
   `updateDormantDRepExpiries` / `updateVotingDRepExpiries` at `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:401-405`
   moved with the withdrawals (UTX-42). At pv ≤ 10 the same updates live in the CERTS base case
   (`Conway/Rules/Certs.hs:246-248`). Risk: DRep expiry off by one tx at the pv 10→11 boundary if only
   the withdrawal move is ported.
5. **Decoder version, not live protocol version, drives UTX-49's three regimes** —
   `ifDecoderVersionAtLeast (natVersion @7)` / `@9` (`libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:462-468`)
   is the CBOR decoder version, i.e. the `eraProtVerLow` of the codec decoding the block (Babbage 7,
   Conway 9, Dijkstra 12), never 8, 10 or 11. A Conway-era block at pv 11 still decodes with version 9.
   The catalogue's "before pv 9 / at pv ≥ 9" wording should say "decoder version".
6. **Alonzo phase-2-invalid also skips the withdrawal check** — not only DELEGS
   (`Alonzo/Rules/Ledger.hs:123-126`); follows from the refutation of UTX-28 but is worth its own line
   because withdrawals are the more common case.
7. **Dijkstra `eraMaxLanguage = PlutusV3`** (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:469`)
   while `DijkstraPlutusV4` exists as a constructor (`:464`). Any vector that relies on a "non-legacy"
   Plutus script (UTX-54) cannot be built at this revision; re-check when V4 is enabled.
8. **Dijkstra SUBUTXO repeats the input checks per sub-transaction** —
   `validateInputSetEmptyUTxO` and both `validateBadInputsUTxO` calls (`originalUtxo`, then current)
   at `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:243-248`. UTX-09/UTX-53 mention
   SUBUTXO but not that the double-check applies there too.
9. **Conway duplicate certificates are a decode failure, not a rule failure** — `ctbrCerts :: OSet`
   (`Conway/TxBody.hs:130`, `OSet/Strict.hs:109-116`). UTX-39's "Conway forbids duplicate certificates
   in the body via the `OSet`" is right but should say the tx is *undecodable*, which matters for how a
   vector is expressed (CBOR-level, not `ApplyTxError`).
10. **`InvalidMetadata` from Alonzo on checks aux-data scripts via `isValidScript`**
    (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:363-373`, `:494-510`) — native scripts
    pass unconditionally, Plutus scripts must decode for the protocol version. UTX-37 says "well formed
    for the protocol version" without saying native scripts are exempt.
