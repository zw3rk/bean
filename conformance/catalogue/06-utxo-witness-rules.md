# 06 — Transaction-level STS rules (LEDGER/LEDGERS/UTXO/UTXOS/UTXOW/CERT/DELEG)

Conformance edge cases for a from-scratch Java reimplementation (cardano-bean).

Source tree examined: `/Users/angerman/Projects/iohk/cardano-ledger` at
`a8202cd7f3` (`vector-map-1.2.1.0-190-ga8202cd7f3`). All paths below are relative to that
repository root unless stated otherwise. Era ⇄ protocol-major mapping used throughout
(`libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:87-141`):
Byron 0–1, Shelley 2, Allegra 3, Mary 4, Alonzo 5–6, Babbage 7–8, **Conway 9–11**, Dijkstra 12.
Note Conway spans **three** protocol majors; several checks change *inside* Conway.

`HardForks.hs` no longer exists — the version gates now live in each era's `Era.hs`
(commit `91ecd56d83` "Move HardFork triggers to respective Era modules"). The two index
files are `eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:231-262` and
`eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:256-284`.

---

## A. small-steps: failure accumulation, ordering, short-circuiting

### UTX-01: STS rules never short-circuit — every predicate in a rule is evaluated
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03; deviation re-graded to CLIENT-CONTRACT 2026-09-07 by the consistency sweep
- **Deviation**: CLIENT-CONTRACT — a rule that stops at its first failure and one that runs every predicate reject exactly the same transactions, and `applySTSOptsEither` discards the state whenever the failure list is non-empty, so the verdict and the resulting ledger state are identical; what continuing produces is a longer `ApplyTxError` list, which reaches only a local submitter and a conformance harness. (The `whenFailureFree` gates named here are the exception and are graded separately at UTX-04 and UTX-63.)
- **Applies to**: all eras, all rules
- **Behaviour**: `applyRuleInternal` folds the whole free-monad rule program. A failing
  `Predicate` clause records the failure in a `StateT` and **returns the dummy value**, so
  execution continues into every later predicate and every later `SubTrans`. There is no
  early exit. The only conditional constructs are `IfFailureFree`/`whenFailureFree`
  (`Extended.hs:479-487`) — used inside UTXOS to gate Plutus evaluation and, from Conway
  on, in the MEMPOOL rule to skip LEDGER for a probable duplicate (UTX-63) — and
  `Label`/`ValidationPolicy`.
- **Naive-implementation trap**: returning the first failure and stopping. That yields a
  single-element failure list where Haskell yields many, and — worse — it changes *which*
  failure is reported first for a tx that violates several predicates.
- **Evidence**: `libs/small-steps/src/Control/State/Transition/Extended.hs:703-708`
  ```haskell
    runClause (Predicate cond orElse val) =
      case vp of
        ValidateNone -> pure val
        _ -> case cond of
          Success x -> pure x
          Failure errs -> modify (first (map orElse (reverse (NE.toList errs)) <>)) >> pure val
  ```
- **Consequence if wrong**: `ApplyTxError` over node-to-client differs; cardano-cli and
  wallets show a different reason. Not chain-divergent by itself (a block is rejected
  either way), but it breaks any conformance test that compares failure sets.
- **Test vector**: Shelley tx with an empty input set **and** fee 0 **and** ttl in the past.
  Expected: four failures accumulated, in exactly this order —
  `[ValueNotConservedUTxO, FeeTooSmallUTxO, InputSetEmptyUTxO, ExpiredUTxO]`
  (predicates 7, 3, 2, 1 of UTX-06, newest first; the two `SubTrans` reversals on the way
  out through UTXOW and LEDGER cancel, so the UTXO accumulator's own order survives).
  Ground truth: run `applySTSIndifferently @(EraRule "LEDGER" ShelleyEra)` in GHCi and
  print the list.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:322-326`
  (`testSpendNonexistentInput` expects *both* `ValueNotConservedUTxO` and `BadInputsUTxO`);
  `:379-403` expects both `InvalidWitnessesUTXOW` and `MissingVKeyWitnessesUTXOW`.

### UTX-02: The predicate-failure list is in **reverse** execution order, and sub-rule failures are re-reversed
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — the ImpTest helpers compare ordered lists, so order goldens already exist; deviation re-graded to CLIENT-CONTRACT 2026-09-07 by the consistency sweep
- **Deviation**: CLIENT-CONTRACT — permuting a failure list cannot make a non-empty list empty, so the transaction is rejected and the state discarded whatever the order; the order is only ever read out of the `ApplyTxError` a client decodes and out of the ordered-equality goldens (`ImpTest.hs:1374-1380`), never by a rule.
- **Applies to**: all eras
- **Behaviour**: each failing `Predicate` **prepends** its (already reversed) batch to the
  accumulator, so a rule's own failures come out newest-first. A `SubTrans` (`trans @...`)
  takes the sub-rule's list and prepends each element one at a time, which reverses it
  again — so sub-rule failures come out oldest-first, but the whole block is prepended
  ahead of everything the outer rule produced earlier. Concretely: outer predicate `p1`,
  then a sub-rule producing `q1` then `q2`, then outer predicate `p3` yields the final list
  `[p3, q1, q2, p1]`.
- **Naive-implementation trap**: appending failures in execution order. Every multi-failure
  vector then differs.
- **Evidence**: `libs/small-steps/src/Control/State/Transition/Extended.hs:713-723`
  ```haskell
    runClause (SubTrans (subCtx :: RuleContext _rtype sub) next) = do
      isFailingNow <- isFailing
      s <- lift $ goSTS isFailingNow subCtx
      ...
      traverse_ (\a -> modify (first (a :))) $ wrapFailed @sub @s <$> sfails
  ```
- **Consequence if wrong**: node-to-client `ApplyTxError` ordering mismatch; conformance
  test failures.
- **Test vector**: Conway tx that (a) withdraws the wrong amount (CERTS/LEDGER failure) and
  (b) has a bad input (UTXO failure, reached through UTXOW). Compare the exact list order.
- **Existing golden data**: every multi-failure `submitFailingTx` is an order golden —
  `submitFailingTxM` ends in `expectExprEqualWithMessage "…" predFailures expectedFailures`
  on a `NonEmpty` (`eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/ImpTest.hs:1374-1380`),
  and `expectExprEqualWithMessage` is `if actual == expected …`
  (`libs/cardano-ledger-binary/testlib/Test/Cardano/Ledger/Binary/TreeDiff.hs:233-234`), i.e.
  ordered list equality. Direct examples:
  `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxoSpec.hs:134-141`
  (`[UTXOW/UTXO ValueNotConservedUTxO, CERTS ConwayDRepNotRegistered]` — the UTXOW-derived
  failure first even though CERTS ran first, exactly as the prepend model predicts) and
  `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:322-326`
  (`[ValueNotConservedUTxO, BadInputsUTxO]` — predicate 7 before predicate 4, newest first).
  The set-comparing helper is the separate `submitFailingSubsetTx` (`ImpTest.hs:1384-1391`);
  use it only when order is not under test.

### UTX-03: Multiple `transitionRules` are a disjunction; a success discards all other rules' failures
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — no production rule declares alternative transitions, so Bean may implement each rule as a single deterministic path provided the verdict matches
- **Applies to**: all eras (matters wherever `transitionRules` has more than one entry —
  **no production STS does**, see below)
- **Behaviour**: `applySTSInternal` runs **every** transition rule, then picks the first one
  with an empty failure list. If one succeeds, the whole STS succeeds with that rule's
  state and *no* failures. If none succeeds, the resulting **state** is taken from the
  **first** rule while the **failures** are `concatMap` of *all* rules.
  **No STS under `eras/` or `libs/` declares more than one `transitionRules` entry.** The
  case that looks like two is Babbage UTXOW,
  `transitionRules = [babbageUtxowMirTransition @era >> babbageUtxowTransition @era]`
  (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:439`) — one entry whose body
  sequences two rule fragments with `>>`, so both always run and both sets of failures
  accumulate; it is not a disjunction. The only genuine multi-entry lists in the tree are
  the small-steps test examples (`CommitReveal.hs:156-182`, `Sum.hs:33-`). This item is
  therefore a framework note: there is nothing to implement, only something not to invent.
- **Naive-implementation trap**: implementing a rule as a single `if/else` chain. Also,
  assuming the returned state matches the returned failures — it does not.
- **Evidence**: `libs/small-steps/src/Control/State/Transition/Extended.hs:744-757`
  ```haskell
    successOrFirstFailure xs =
      case find (\x -> null $ snd (discardEvents ep @s x :: (State s, [PredicateFailure s]))) xs of
        Nothing ->
          case xs of
            [] -> error "applySTSInternal was called with an empty set of rules"
            s' : _ -> case ep of
              EPDiscard -> (fst s', concatMap snd xs)
  ```
- **Consequence if wrong**: chain divergence if a Java implementation makes a rule
  deterministic where Haskell has an alternative-rule disjunction.
- **Test vector**: N/A directly in-scope (all tx-level rules currently list exactly one
  transition rule), but the reimplementation must not *introduce* alternatives.
- **Existing golden data**: NONE

### UTX-04: `whenFailureFree` gating means Plutus scripts are not run when an earlier UTXOS predicate failed
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the gating decides both whether the scripts run and whether `ValidationTagMismatch` is additionally reported
- **Applies to**: Alonzo onwards
- **Behaviour**: in UTXOS, script evaluation is wrapped in `when2Phase $ whenFailureFree $ …`.
  If `CollectErrors` already fired (e.g. a missing cost model), the scripts are **not**
  evaluated, so `ValidationTagMismatch` is *not* additionally reported. `IsFailing` is
  threaded across nested STS invocations, so a failure in an enclosing rule that already ran
  also suppresses evaluation.
- **Naive-implementation trap**: always evaluating scripts and reporting both
  `CollectErrors` and `ValidationTagMismatch`.
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:139-155`
  ```haskell
  expectScriptsToPass stAnnTx = do
    let tx = stAnnTx ^. txStAnnTxG
    let scriptsWithContextEither = plutusScriptsWithContextStAnnTx stAnnTx
    (() <$ scriptsWithContextEither) ?!: (injectFailure . Alonzo.CollectErrors)
    Alonzo.when2Phase $
      whenFailureFree $
        forM_ scriptsWithContextEither $ \scriptsWithContext -> …
  ```
- **Consequence if wrong**: extra/absent predicate failures; also wasted CPU on a tx that is
  already invalid (DoS-relevant).
- **Test vector**: Conway tx spending a PlutusV3-locked output while PlutusV3 has **no**
  cost model in the pparams. Expected: exactly `CollectErrors [NoCostModel PlutusV3]`, no
  `ValidationTagMismatch`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxosSpec.hs:520-538`.

### UTX-05: Mempool re-application skips every `runTestOnSignal` ("static") check
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — mempool re-application only; block application always runs the full policy, so re-checking the skipped predicates can at worst drop a transaction Bean would have kept
- **Applies to**: all eras
- **Behaviour**: `defaultReapplyValidatedTx` runs the LEDGER/MEMPOOL rule with
  `ValidateSuchThat (notElem lblStatic)`. Every check written with `runTestOnSignal` /
  `?!#` / `failOnJustStatic` is therefore **not re-run**. Which checks are static differs by
  era: in Shelley/Allegra `validateWrongNetwork`, `validateWrongNetworkWithdrawal`,
  `validateOutputBootAddrAttrsTooBig` and `validateMaxTxSizeUTxO` are *non*-static
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:388-407`), whereas in
  Alonzo+ they are static (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:565-579`).
- **Naive-implementation trap**: revalidating everything, or nothing, on re-application.
  Also: `ValidateNone` (used by `reapplySTS`) skips *all* predicates including value
  conservation — that is intentional for chain replay of already-validated blocks.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs:313-323`
  ```haskell
  defaultReapplyValidatedTx wrap globals env state vtx =
    fst <$> first wrap
      ( ruleApplyTxValidation @rule
          (ValidateSuchThat (notElem lblStatic)) globals env state (vtStAnnTx vtx) )
  ```
  and `libs/cardano-ledger-core/src/Cardano/Ledger/Rules/ValidationMode.hs:100-104`.
- **Consequence if wrong**: mempool behaviour divergence (not chain divergence), plus a
  performance gap.
- **Test vector**: validate a tx, then re-apply it with `internalReapplyValidatedTx`
  against a state where only static properties would have failed. Ground truth: the
  Haskell node accepts.
- **Existing golden data**: NONE

---

## B. UTXO: order of checks and exact predicates

### UTX-06: Shelley UTXO check order — a tx with several defects fails for a *specific* reason set
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03; deviation re-graded to CLIENT-CONTRACT 2026-09-07 by the consistency sweep
- **Deviation**: CLIENT-CONTRACT — all eleven are `runTest` predicates in one accumulating rule, so the set of transactions Shelley `UTXO` accepts is the same under any permutation and the state update is reached only when all eleven pass; the source order fixes only the sequence of failures inside the `ApplyTxError` a client decodes for a transaction with several defects.
- **Applies to**: Shelley (era rule reused by nothing else)
- **Behaviour**: exact source order is
  1 `ExpiredUTxO` (ttl), 2 `InputSetEmptyUTxO`, 3 `FeeTooSmallUTxO`, 4 `BadInputsUTxO`,
  5 `WrongNetwork` (outputs), 6 `WrongNetworkWithdrawal`, 7 `ValueNotConservedUTxO`,
  8 PPUP sub-rule, 9 `OutputTooSmallUTxO`, 10 `OutputBootAddrAttrsTooBig`,
  11 `MaxTxSizeUTxO`, then the state update.
  Note `FeeTooSmallUTxO` is checked **before** `BadInputsUTxO`, and `ValueNotConservedUTxO`
  **before** `OutputTooSmallUTxO`.
- **Naive-implementation trap**: the "natural" order (resolve inputs first, then everything
  else) puts `BadInputsUTxO` before `FeeTooSmallUTxO`; combined with UTX-02 the reported
  list differs.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:373-407`
  ```haskell
    runTest $ validateTimeToLive txBody slot
    runTest $ validateInputSetEmptyUTxO txBody
    runTest $ validateFeeTooSmallUTxO pp tx utxo
    runTest $ validateBadInputsUTxO utxo $ txBody ^. inputsTxBodyL
    netId <- liftSTS $ asks networkId
    runTest $ validateWrongNetwork netId outputs
    runTest $ validateWrongNetworkWithdrawal netId txBody
    runTest $ validateValueNotConservedUTxO pp utxo certState txBody
  ```
- **Consequence if wrong**: reported failure set/order mismatch.
- **Test vector**: Shelley tx with a **valid** `ttl`, one non-existent input, fee 0 and
  otherwise well formed. Expect exactly
  `[ValueNotConservedUTxO (Mismatch consumed produced), BadInputsUTxO {i}, FeeTooSmallUTxO (Mismatch (Coin 0) minFee)]`
  — predicates 7, 4, 3, newest first. Keeping `ttl` and the input set valid isolates the
  "fee before bad-inputs" ordering from the four-failure UTX-01 vector.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:322-326`
  (the fee is sufficient there, so it asserts the two-element prefix
  `[ValueNotConservedUTxO, BadInputsUTxO]` — still an ordering golden, see UTX-02).

### UTX-07: Shelley `ttl` is **inclusive** — `ttl == currentSlot` is valid (and the source comment is misleading)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — an exclusive `ttl` rejects, one slot early, Shelley transactions that are on chain
- **Applies to**: Shelley (pv 2) only; replaced by `ValidityInterval` from Allegra
- **Behaviour**: the check succeeds iff `ttl >= slot`. So a tx with `ttl = s` is still valid
  in slot `s` and only becomes invalid at slot `s+1`. The haddock immediately above says
  "the ttl field marks the top of an *open* interval, so it must be strictly less than the
  slot, so fail if it is (>=)" — which describes the opposite of the code.
- **Naive-implementation trap**: implementing `slot < ttl` (exclusive upper bound) as the
  comment suggests, or as `invalidHereafter` behaves in Allegra+. Off by exactly one slot.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:417-430`
  ```haskell
  -- | The ttl field marks the top of an open interval, so it must be strictly
  -- less than the slot, so fail if it is (>=).
  validateTimeToLive txb slot =
    failureUnless (ttl >= slot) $
      ExpiredUTxO Mismatch {mismatchSupplied = ttl, mismatchExpected = slot}
  ```
- **Consequence if wrong**: chain divergence when replaying Shelley-era blocks (a tx with
  `ttl == slot` would be rejected).
- **Test vector**: Shelley tx with `ttl = 1000`. At slot 1000 → **accept**. At slot 1001 →
  reject with `ExpiredUTxO (Mismatch {mismatchSupplied = SlotNo 1000, mismatchExpected = SlotNo 1001})`.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:446-449`
  (`ExpiredUTxO (Mismatch (SlotNo 0) (SlotNo 1))`) — only the failing side.

### UTX-08: Allegra+ `ValidityInterval` — inclusive lower bound, **exclusive** upper bound; `SNothing` is ±∞
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the inclusive/exclusive asymmetry decides acceptance at the interval boundary in every era from Allegra
- **Applies to**: Allegra onwards
- **Behaviour**: `inInterval slot (ValidityInterval lo hi)` is `lo <= slot` (when `lo` is
  `SJust`) and `slot < hi` (when `hi` is `SJust`). `SNothing` on either side removes that
  bound. Note the asymmetry: `invalidBefore` is inclusive, `invalidHereafter` is exclusive —
  and this is *different* from the Shelley `ttl` semantics (UTX-07). An interval with
  `lo > hi` is simply always empty; there is **no** dedicated predicate failure and no
  well-formedness check — the tx just fails `OutsideValidityIntervalUTxO` at every slot.
  A fully unbounded interval `(SNothing, SNothing)` is always valid.
- **Naive-implementation trap**: making `invalidHereafter` inclusive (matching Shelley
  `ttl`), or rejecting `lo > hi` as malformed at decode time.
- **Evidence**: `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:502-503`
  (`-- | Test if a slot is in the Validity interval. Recall that a ValidityInterval / is a half Open interval, that is why we use (slot < top)`)
  and `eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:242-244`
  ```haskell
  validateOutsideValidityIntervalUTxO slot txb =
    failureUnless (inInterval slot (txb ^. vldtTxBodyL)) $
      OutsideValidityIntervalUTxO (txb ^. vldtTxBodyL) slot
  ```
- **Consequence if wrong**: chain divergence — off-by-one at the interval boundary.
- **Test vector**: `ValidityInterval (SJust 100) (SJust 200)`. slot 99 → reject; slot 100 →
  accept; slot 199 → accept; **slot 200 → reject** with
  `OutsideValidityIntervalUTxO (ValidityInterval (SJust 100) (SJust 200)) (SlotNo 200)`.
  Also test `ValidityInterval (SJust 200) (SJust 100)` → reject at every slot, and
  `ValidityInterval SNothing SNothing` → accept at every slot.
- **Existing golden data**: NONE — a repo-wide grep finds no test asserting
  `OutsideValidityIntervalUTxO` outside `src/`. This is a **coverage gap** worth filling.

### UTX-09: `InputSetEmptyUTxO` is never relaxed — Conway and Dijkstra both keep it
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — relaxing it would accept a transaction whose only inputs are reference inputs
- **Applies to**: Shelley through Dijkstra
- **Behaviour**: the spend-input set must be non-empty in every era. Conway and Dijkstra call
  the same Shelley helper. Dijkstra applies it to the **top-level** tx's own `inputs`
  (`spendInputs ≠ ∅`); sub-transactions are checked by SUBUTXO separately, which repeats
  this check and both bad-input checks per sub-transaction (UTX-68). Reference inputs
  and collateral inputs do **not** count.
- **Naive-implementation trap**: assuming Conway relaxed this (it did not), or counting
  reference/collateral inputs as satisfying it.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:382-383`
  ```haskell
    {- SpendInputs ≠ ∅ -}
    runTestOnSignal $ Shelley.validateInputSetEmptyUTxO txBody
  ```
  and `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:439-442`.
- **Consequence if wrong**: a tx with only reference inputs would be wrongly accepted.
- **Test vector**: Babbage/Conway tx with `inputs = {}`, `referenceInputs = {someTxIn}`,
  balanced. Expect `InputSetEmptyUTxO` (plus `ValueNotConservedUTxO`).
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:407-428`.

### UTX-10: `ValueNotConservedUTxO` — the exact consumed/produced split, including the mint-sign convention
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — Conway `produced` includes the treasury donation
- **Deviation**: MUST-INHERIT — the consumed/produced split is the ada-preservation equation and every term decides acceptance
- **Applies to**: all eras (details differ per era)
- **Behaviour**: the predicate is a plain `consumed == produced` on the era's `Value`.
  * Shelley/Allegra (`getConsumedCoin`): `consumed = Σ coin(inputs ◁ utxo) + refunds + Σ withdrawals`;
    `produced = Σ coin(outputs) + fee + deposits`.
  * Mary/Alonzo/Babbage/Conway: additionally the **positive** part of `mint` is added to
    *consumed* and the **negated negative** part is added to *produced*.
  * Conway: `produced` also includes `numProposals × govActionDeposit`, and `getTotalDepositsTxCerts`
    also includes `nRegDRep × ppDRepDeposit`; `consumed` also includes `Σ (UnRegDRepTxCert _ refund)`
    (the refund stated **in the certificate**, not looked up).
  * Conway: `produced` **additionally includes `treasuryDonation`** —
    `conwayProducedValue pp isStakePool txBody = getProducedMaryValue pp isStakePool txBody <+> inject (txBody ^. treasuryDonationTxBodyL)`
    (`eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:115-117`), wired in by
    `getProducedValue = conwayProducedValue` (`:124`). The same coin is *then* moved into
    `utxosDonation` by `updateTreasuryDonation`
    (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxo.hs:216-223`), which is the state
    update and runs only for phase-2-**valid** transactions. Dijkstra keeps the donation in
    `produced` too.
- **Naive-implementation trap**: writing `consumed - produced == 0` with a signed mint is
  numerically equivalent, but the reported `Mismatch` values differ; forgetting the
  Conway proposal/DRep deposit terms silently accepts unbalanced governance txs; and
  treating `treasuryDonation` as a post-hoc state update only (it is on the **produced**
  side of the equation) accepts Conway transactions that do not balance.
- **Evidence**: `eras/mary/impl/src/Cardano/Ledger/Mary/UTxO.hs:72-97`
  ```haskell
  getConsumedMaryValue pp lookupStakingDeposit utxo txBody =
    consumedValue <> MaryValue mempty mintedMultiAsset
    where
      mintedMultiAsset = filterMultiAsset (\_ _ -> (> 0)) $ txBody ^. mintTxBodyL
  ...
  burnedMultiAssets txBody =
    MaryValue mempty $
      mapMaybeMultiAsset (\_ _ v -> if v < 0 then Just (negate v) else Nothing) $ txBody ^. mintTxBodyL
  ```
  plus `eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:378-391`.
- **Consequence if wrong**: chain divergence / ADA not preserved.
- **Test vector**: Conway tx with 1 proposal procedure, `ppGovActionDeposit = 100 000 000`,
  one `RegDRepTxCert` with `ppDRepDeposit = 500 000 000`, one `UnRegDRepTxCert cred (Coin 500000000)`,
  mint `{P.A: +5, P.B: -3}`, fee 200 000, `treasuryDonation = 7 000 000`. Balance must satisfy
  `inputs + wdrls + refunds + {P.A:5} + 500000000 == outputs + fee + 100000000 + 500000000 + {P.B:3} + 7000000`.
  Dropping the donation from the right-hand side must produce
  `ValueNotConservedUTxO` with the two sides differing by exactly 7 000 000.
  Ground truth: `Cardano.Ledger.Api.Tx.Body.evalBalanceTxBody`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxoSpec.hs:46-112`.
  (`libs/cardano-ledger-api/test/Test/Cardano/Ledger/Api/Tx/Body.hs:172-182` carries
  `evalBalanceTxBody` properties for Shelley..Babbage only — the file ends at line 182 with
  no Conway case, so it is not a golden for any of the Conway terms.) The donation term is
  covered only in Dijkstra, at
  `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs:118`
  ("sums outputs, fee, treasury donations and deposits across the batch") — see UTX-83.

### UTX-11: Key-deregistration refunds use the **stored** deposit, not the current `keyDeposit` pparam
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the refund enters value conservation, so any account registered under a different `keyDeposit` flips the verdict
- **Applies to**: Shelley through Conway
- **Behaviour**: `shelleyTotalRefundsTxCerts` folds over the certs keeping a running set of
  credentials registered *within this tx*. For an unregistration:
  * if the credential was registered earlier **in the same tx**, the refund is the current
    `pp ^. ppKeyDepositL` and the credential is removed from the tracking set;
  * otherwise the refund is `lookupDeposit cred` — the amount actually recorded in the
    account when it was registered, which can differ from today's `keyDeposit`;
  * a deregistration of an unregistered credential contributes **zero** refund (and the
    tx additionally fails DELEG with `StakeKeyNotRegisteredDELEG`).
  Note the deposit side (`shelleyTotalDepositsTxCerts`) always charges the *current*
  `ppKeyDeposit`, so register-then-deregister in one tx nets to exactly zero.
- **Naive-implementation trap**: refunding `ppKeyDeposit` unconditionally. This is wrong for
  every account registered while `keyDeposit` had a different value — which is the normal
  case after any parameter change.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:640-660`
  ```haskell
  shelleyTotalRefundsTxCerts pp lookupDeposit = snd . F.foldl' accum (mempty, Coin 0)
    where
      keyDeposit = pp ^. ppKeyDepositL
      accum (!regCreds, !totalRefunds) cert =
        case lookupRegStakeTxCert cert of
          Just k -> (Set.insert k regCreds, totalRefunds)
          Nothing -> case lookupUnRegStakeTxCert cert of
            Just cred
              | Set.member cred regCreds -> (Set.delete cred regCreds, totalRefunds <+> keyDeposit)
              | Just deposit <- lookupDeposit cred -> (regCreds, totalRefunds <+> deposit)
            _ -> (regCreds, totalRefunds)
  ```
- **Consequence if wrong**: `ValueNotConservedUTxO` computed differently → chain divergence.
- **Test vector**: register credential `c` while `keyDeposit = 2 000 000`; change
  `keyDeposit` to `1 000 000`; submit a tx deregistering `c`. Consumed must include
  **2 000 000**, not 1 000 000. Boundary: a tx containing `[RegTxCert c, UnRegTxCert c]`
  nets zero regardless of the stored deposit.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxoSpec.hs:46`
  ("Reg/UnReg collect and refund correct amounts");
  `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/DelegSpec.hs:209`
  ("Register and unregister in the same transaction").

### UTX-12: Pool deposits — none for a re-registration, and none for a duplicate within one tx
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the deposit count enters value conservation
- **Applies to**: all eras
- **Behaviour**: `shelleyTotalDepositsTxCerts` counts *distinct* pool ids that are neither
  already registered in `PState` nor already seen earlier in the same certificate list.
  A pool re-registration therefore adds **zero** to `produced`. Key registrations, by
  contrast, are counted with a plain `foldMap'` — duplicates *would* be counted, but a
  duplicate registration fails DELEG anyway.
- **Naive-implementation trap**: charging `poolDeposit` for every `RegPoolTxCert`.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:618-630`
  ```haskell
  shelleyTotalDepositsTxCerts pp isRegPoolRegistered certs =
    numKeys <×> (pp ^. ppKeyDepositL) <+> numNewRegPoolCerts <×> (pp ^. ppPoolDepositL)
    where
      numKeys = getSum @Int $ foldMap' (\x -> if isRegStakeTxCert x then 1 else 0) certs
      numNewRegPoolCerts = Set.size (F.foldl' addNewPoolIds Set.empty certs)
      addNewPoolIds regPoolIds = \case
        RegPoolTxCert (StakePoolParams {sppId})
          | not (isRegPoolRegistered sppId || Set.member sppId regPoolIds) -> Set.insert sppId regPoolIds
        _ -> regPoolIds
  ```
- **Consequence if wrong**: chain divergence.
- **Test vector**: Shelley–Babbage: one tx containing two **identical** `RegPoolTxCert` for
  the same fresh pool id → `produced` includes `poolDeposit` **once**. Conway and later
  cannot express that vector — `ctbrCerts` is an `OSet`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:130`) decoded with
  `decodeSetLikeEnforceNoDuplicates` (`libs/cardano-data/src/Data/OSet/Strict.hs:109-116`),
  so a duplicate certificate is a **decode** failure (UTX-69). Use two `RegPoolTxCert` for
  the same `sppId` with different `sppCost` instead: still charged once, because
  `addNewPoolIds` keys on `sppId` alone (`Shelley/TxCert.hs:626-630`). In every era, a tx
  re-registering an already-registered pool → `produced` includes `0`.
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs:66-118`
  (batch-level versions of exactly this).

### UTX-13: **Mary/Allegra `OutputTooSmallUTxO` uses `pointwise (<)` in the current source, so any multi-asset output escapes the min-UTxO check — but mainnet's Mary ran the strict form**
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — the lenient Allegra/Mary form is a 2022 regression, mainnet Mary ran the strict form, severity re-graded to INTEROP
- **Deviation**: REPORT-UPSTREAM — the lenient `pointwise (<)` form is an ungated February 2022 refactor regression; mainnet's Mary era ran the strict form, so implement that and tell the ledger team
- **Applies to**: Allegra (pv 3), Mary (pv 4) — the Allegra UTXO rule is also the Mary UTXO rule
  (`eras/mary/impl/src/Cardano/Ledger/Mary/Era.hs:71`)
- **Behaviour**: the predicate flags an output when
  `Val.pointwise (<) v (Val.inject (getMinCoinTxOut pp txOut))`. For `MaryValue`,
  `pointwise p (MaryValue c x) (MaryValue d y) = p c d && CM.pointwise (CM.pointwise p) x y`
  and the right-hand `MultiAsset` is empty, so the asset clause becomes
  *"every token quantity is `< 0`"*. A `TxOut` with any positive token quantity therefore
  **never** trips the check in the current source, no matter how little ada it holds.
  Alonzo uses `not (Val.pointwise (>=) v (inject minCoin))`, with the comment
  "pointwise is used because non-ada amounts must be >= 0 too". Babbage uses the same
  `not (pointwise (>=) …)` form against `getMinCoinSizedTxOut`.
  **The lenient Allegra/Mary form is a regression, not the historical rule.** It was
  introduced by commit `3c1740839c` (2022-02-11, "Switch Utxo rule for ShelleyMA to new
  reusable Validation style", PR #2644), which replaced
  `not $ Val.pointwise (>=) v (Val.inject $ scaledMinDeposit v minUTxOValue)` — a check that
  flags `coin < minCoin || any token < 0`. Commit `312d551a34` (2022-04-04, "Fix 'UTxO entry
  too small' check") restored the strict form **in Alonzo only** (one file changed), its
  message stating that the two forms are not equivalent. Mainnet's Mary era ran from
  2021-03 to 2021-09, a year before the regression, so **mainnet Mary rejected
  `(Coin 1, {tok:1})` outputs**; the current Allegra/Mary source is lenient and the current
  Alonzo source is strict.
- **Naive-implementation trap**: implementing `coin(v) < minCoin` for Mary matches what
  mainnet actually enforced and replays every mainnet block; it disagrees with the *current*
  Haskell Allegra/Mary rule only on a transaction no mainnet block contains (the current
  form is strictly more lenient: `coin < m && all tokens < 0` ⊂ `coin < m || any token < 0`).
  Pick one and document it; for differential testing against the current node you must
  reproduce the lenient form.
- **Evidence**: `eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:275-284`
  ```haskell
  validateOutputTooSmallUTxO pp (UTxO outputs) =
    failureOnNonEmpty outputsTooSmall OutputTooSmallUTxO
    where
      outputsTooSmall =
        filter
          ( \txOut ->
              let v = txOut ^. valueTxOutL
               in Val.pointwise (<) v (Val.inject $ getMinCoinTxOut pp txOut)
          )
          (Map.elems outputs)
  ```
  versus `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:411-418`
  ```haskell
      outputsTooSmall =
        filter
          ( \txOut ->
              let v = txOut ^. valueTxOutL
               in -- pointwise is used because non-ada amounts must be >= 0 too
                  not $ Val.pointwise (>=) v (Val.inject $ getMinCoinTxOut pp txOut)
          )
  ```
  Semantics of `pointwise`: `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:230-231` and
  `libs/cardano-data/src/Data/CanonicalMaps.hs:98-111`
  (`n p m@Bin {} Tip = all (`p` zeroC) m`).
- **Consequence if wrong**: **not** a replay hazard in either direction — no mainnet Mary
  block contains a dust-token output, so both forms replay history identically. The
  divergence is observable only against the current Haskell node on a synthetic
  transaction, i.e. in differential testing and in `ApplyTxError` reporting.
- **Test vector**: Mary tx producing `TxOut addr (MaryValue (Coin 1) {policy.tok: 1})` with
  `minUTxOValue = 1_000_000`. Expected **against the current Haskell source**: accept (no
  `OutputTooSmallUTxO`). A node built before `3c1740839c` — i.e. the one that validated
  mainnet's Mary era — rejects it with `OutputTooSmallUTxO`; encode both expectations in the
  harness and select on which behaviour is under test. The ada-only boundary case
  `TxOut addr (MaryValue (Coin 999999) mempty)` → reject in both. The same first tx in
  **Alonzo** → reject. Ground truth: run the Allegra `UTXO` rule for `MaryEra` in GHCi.
- **Existing golden data**: NONE for the Mary escape case;
  `eras/shelley-ma/test-suite/test/Test/Cardano/Ledger/Mary/Examples/MultiAssets.hs:653-658`
  is the only test file naming `OutputTooBigUTxO` and covers only that failure.

### UTX-14: `OutputBootAddrAttrsTooBig` measures only the derivation path + *unknown* attributes, the bound is `> 64`, and **only Shelley reports that constructor**
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — the failure is reported as `OutputTooBigUTxO` in every era after Shelley, and UTX-58 is folded in here
- **Deviation**: MUST-INHERIT — the `> 64` bound decides whether a Byron output is accepted, and the per-era constructor and CBOR tag are what a client decodes
- **Applies to**: all eras (Shelley through Dijkstra); the reported failure differs per era
- **Behaviour**: `bootstrapAddressAttrsSize` = `length (HDAddressPayload of aaVKDerivationPath)`
  (0 if absent) **+** `Byron.unknownAttributesLength attrs`. The network-magic attribute
  (`aaNetworkMagic`) and the CBOR map framing are **not** counted. The failure fires when the
  value is strictly greater than 64. Shelley/Allegra/Mary/Alonzo run it over
  `outputsTxBodyL`; Babbage onwards run it over `allSizedOutputsTxBodyF`, which **includes
  the collateral return** (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:399-407`).
  **The reported failure is `OutputTooBigUTxO` in every era but Shelley** (this folds in the
  former UTX-58). Every era calls the same `Shelley.validateOutputBootAddrAttrsTooBig`
  (Shelley `Rules/Utxo.hs:404`; Allegra `:221`; Alonzo `:565`; Babbage `:407`; Conway through
  `Babbage.babbageUtxoValidation` at `Conway/Rules/Utxo.hs:253`; Dijkstra `:434`; Dijkstra
  SUBUTXO also at `Rules/SubUtxo.hs:250`) and injects the Shelley failure through
  `shelleyToAllegraUtxoPredFailure`, whose last clause is
  `Shelley.OutputBootAddrAttrsTooBig outs -> OutputTooBigUTxO outs`
  (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:394`). Injection chains:
  Allegra `:97-98`; Mary `eras/mary/impl/src/Cardano/Ledger/Mary/Rules/Utxo.hs:18-19`;
  Alonzo `allegraToAlonzoUtxoPredFailure . shelleyToAllegraUtxoPredFailure`
  (`Alonzo/Rules/Utxo.hs:188-189`), where `Allegra.OutputTooBigUTxO xs -> OutputTooBigUTxO (fmap (0,0,) xs)`
  (`:763`) rewraps each output as an `(Int, Int, TxOut)` triple with **both sizes zero**;
  Babbage `Babbage/Rules/Utxo.hs:115-119`, which additionally wraps every inherited Alonzo
  failure in `AlonzoInBabbageUtxoPredFailure` (CBOR tag 1, `:568`, `:586`), so in Babbage the
  value is *nested* one level deeper than in Alonzo; Conway `Conway/Rules/Utxo.hs:163-166` with the same
  `(0,0,)` clause at `:441`; Dijkstra `Dijkstra/Rules/Utxo.hs:193-197`. The era-specific
  `OutputBootAddrAttrsTooBig` constructors still exist (e.g. `Alonzo/Rules/Utxo.hs:762`) but
  are unreachable from this rule. CBOR tags therefore differ as well: Allegra and Alonzo
  `OutputTooBigUTxO` = 12 vs `OutputBootAddrAttrsTooBig` = 10 (`Allegra/Rules/Utxo.hs:377-378`,
  `Alonzo/Rules/Utxo.hs:680-683`); Conway 11 vs 10 (`Conway/Rules/Utxo.hs:336-337`); Dijkstra
  10 vs 9 (`Dijkstra/Rules/Utxo.hs:542-543`). The remap dates from `b31c8ac22b` (2023-12-06)
  and `aac1381ed5` (2024-02-07) and has no test.
- **Naive-implementation trap**: measuring the serialized size of the whole attributes map
  (which includes the network magic on testnets), or using `>= 64`. And, on the reporting
  side, emitting `OutputBootAddrAttrsTooBig` outside Shelley, or emitting the bare
  `NonEmpty (TxOut era)` in Alonzo+ where the value is a `(0, 0, txOut)` triple.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:334-341`
  ```haskell
  bootstrapAddressAttrsSize :: BootstrapAddress -> Int
  bootstrapAddressAttrsSize (BootstrapAddress addr) =
    maybe 0 payloadLen derivationPath + Byron.unknownAttributesLength attrs
    where
      payloadLen = BS.length . Byron.getHDAddressPayload
      derivationPath = Byron.aaVKDerivationPath (Byron.attrData attrs)
      attrs = Byron.addrAttributes addr
  ```
  and `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:555-565` (`> 64`).
- **Consequence if wrong**: a Byron output wrongly rejected/accepted → chain divergence.
- **Test vector**: output to a Byron address with a 64-byte HD payload and no unknown
  attributes → **accept** in every era (the boundary is `> 64`). 65-byte payload → reject,
  with the failure named per era:
  * Shelley: `OutputBootAddrAttrsTooBig [txOut]` (tag 10);
  * Allegra/Mary: `OutputTooBigUTxO [txOut]` (tag 12);
  * Alonzo: `OutputTooBigUTxO [(0, 0, txOut)]` (tag 12);
  * Babbage: the same value, wrapped —
    `AlonzoInBabbageUtxoPredFailure (OutputTooBigUTxO [(0, 0, txOut)])`, outer tag 1, inner
    tag 12;
  * Conway: `OutputTooBigUTxO [(0, 0, txOut)]` (tag 11);
  * Dijkstra: `OutputTooBigUTxO [(0, 0, txOut)]` (tag 10).
  On testnet the address also carries a network-magic attribute — it must not count.
  From Babbage on, run the same vector against the **collateral return** as well.
- **Existing golden data**: NONE — repo-wide grep finds no test asserting either the
  predicate or the remap (see UTX-71).

### UTX-15: `MaxTxSizeUTxO` compares against a size that **omits the `IsValid` flag** (Alonzo+)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the size difference is exactly one byte
- **Deviation**: MUST-INHERIT — the size that omits the `IsValid` byte sets both the min fee and the max-size boundary
- **Applies to**: Alonzo onwards (fee and max-size both use this size)
- **Behaviour**: `sizeAlonzoTxF` serialises with `toCBORForSizeComputation`, a **3-element**
  list `[body, wits, auxData]`, deliberately dropping the `IsValid` field "to keep the size
  of transactions from Mary unchanged". The wire encoding is 4 elements. So
  `tx ^. sizeTxF` is **not** the number of bytes on the wire; both `MaxTxSizeUTxO`
  (`txSize <= maxTxSize`) and `minfee` use this reduced size.
  The generic fallback `sizeTxForFeeCalculation` in Core is
  `|body| + |wits| + (|auxData| or 1) + 1`, and an (assertion-only) precondition asserts the
  two agree.
- **Naive-implementation trap**: using `tx.serialize().length`. That over-counts by
  **exactly 1 byte** — the `IsValid` boolean, which encodes as a single byte (`0xf4`/`0xf5`),
  while the 3- and 4-element CBOR list headers are both one byte — shifting both the min fee
  and the max-size boundary by one. Wire size = `tx ^. sizeTxF + 1`.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:432-441`
  ```haskell
  toCBORForSizeComputation AlonzoTx {atBody, atWits, atAuxData} =
    encodeListLen 3
      <> encCBOR atBody
  ```
  and `libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:203-211`
  ```haskell
    sizeTxForFeeCalculation tx =
      errorFail $ integralToBounded @Int @Word32 $
        originalBytesSize (tx ^. bodyTxL)
          + originalBytesSize (tx ^. witsTxL)
          + strictMaybe 1 originalBytesSize (tx ^. auxDataTxL)
          + 1 -- account for the top-level CBOR encoding tag
  ```
- **Consequence if wrong**: fee and size boundaries shift by a byte or two → chain divergence
  for txs at the boundary.
- **Test vector**: build an Alonzo tx whose wire size is exactly `maxTxSize + 1` but whose
  3-element size is `maxTxSize` → **accept**. Ground truth: `tx ^. sizeTxF` in GHCi.
- **Existing golden data**: `eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/Golden.hs:232`
  ("golden tests - minimum fee calculation"); no `MaxTxSizeUTxO` test exists.

### UTX-16: Min-fee formulas differ per era; Conway adds a **tiered, exponentially growing** reference-script fee
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — stride and multiplier are era constants, not protocol parameters
- **Deviation**: MUST-INHERIT — the computed min fee is what `FeeTooSmallUTxO` compares against
- **Applies to**: Shelley (linear), Alonzo/Babbage (+ ExUnits price), Conway/Dijkstra (+ ref scripts)
- **Behaviour**:
  * Shelley: `size × txFeePerByte + txFeeFixed`.
  * Alonzo/Babbage: `+ txscriptfee prices (Σ ExUnits over all redeemers)`.
  * Conway+: `+ tierRefScriptFee multiplier stride basePerByte refScriptsSize`, where
    `refScriptsSize` is the **non-distinct** total `originalBytesSize` of reference scripts
    reachable from `referenceInputs ∪ inputs` (an input appearing in both sets counts once,
    but the *same script* reachable from several inputs counts once **per input**).
    `tierRefScriptFee` charges `stride` bytes at price `p`, the next `stride` at `p×m`, etc.,
    then `floor`s the accumulated rational.
    **`stride = 25 600` bytes and `multiplier = 1.2` are hard-coded in the era**, as the
    constant getters `ppRefScriptCostStrideG` and `ppRefScriptCostMultiplierG`
    (`eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:984-985`), consumed by
    `getConwayMinFeeTx` (`eras/conway/impl/src/Cardano/Ledger/Conway/Tx.hs:102-113`). Only
    `minFeeRefScriptCostPerByte` (the base per-byte price) is a governable protocol
    parameter — there are not three knobs, there is one.
- **Naive-implementation trap**: (a) deduplicating reference scripts by hash; (b) charging a
  flat `minFeeRefScriptCostPerByte × size`; (c) rounding instead of flooring; (d) forgetting
  that scripts attached to *spend* inputs also count.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:157-170`
  ```haskell
  getConwayMinFeeTxUtxo pparams tx utxo =
    getMinFeeTx pparams tx $ txNonDistinctRefScriptsSize utxo tx
  -- | ... Duplicate scripts will be counted as many times as they occur ...
  txNonDistinctRefScriptsSize utxo tx = getSum $ foldMap (Sum . originalBytesSize . snd) refScripts
    where
      inputs = (tx ^. bodyTxL . referenceInputsTxBodyL) `Set.union` (tx ^. bodyTxL . inputsTxBodyL)
      refScripts = getReferenceScriptsNonDistinct utxo inputs
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Tx.hs:133-142`
  ```haskell
  tierRefScriptFee multiplier sizeIncrement
    | multiplier <= 0 || sizeIncrement <= 0 = error "Size increment and multiplier must be positive"
    | otherwise = go 0
    where
      go !acc !curTierPrice !n
        | n < sizeIncrement = Coin $ floor (acc + toRational n * curTierPrice)
        | otherwise = go (acc + sizeIncrementRational * curTierPrice) (multiplier * curTierPrice) (n - sizeIncrement)
  ```
- **Consequence if wrong**: `FeeTooSmallUTxO` fires (or fails to fire) → chain divergence.
- **Test vector**: Conway tx referencing the *same* 1 000-byte reference script from three
  different inputs, with `minFeeRefScriptCostPerByte = 15` (the only tunable input; the
  era-constant `stride = 25 600` and `multiplier = 1.2` are fixed). Expected
  ref-script fee = `floor(3000 × 15) = 45000`. Boundary: `refScriptsSize = stride` exactly →
  the first tier is fully consumed and the loop recurses with `n = 0`, returning
  `floor(stride × p)`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxoSpec.hs:143-192`
  (three cases: required ref script, unrequired ref script, script referenced several times).

### UTX-17: **`TooManyCollateralInputs` is absent from the *current* Alonzo rule — but it was enforced for the whole of mainnet's Alonzo era**
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — the check was enforced for mainnet's entire Alonzo era, severity re-graded to INTEROP
- **Deviation**: REPORT-UPSTREAM — the Alonzo call site was deleted in December 2022 with no version gate, after mainnet had already left Alonzo, so enforce the bound mainnet's Alonzo ran and tell the ledger team
- **Applies to**: Alonzo (pv 5–6) — omitted in the current source, enforced historically;
  Babbage onwards — enforced
- **Behaviour**: `validateTooManyCollateralInputs` exists in `Alonzo/Rules/Utxo.hs:484-495`
  and the Alonzo transition even carries the spec comment
  `{- ‖collateral tx‖ ≤ maxCollInputs pp -}` at line 584, but **no `runTest` follows it**.
  Only Babbage (`Babbage/Rules/Utxo.hs:427`) and Dijkstra (`Dijkstra/Rules/Utxo.hs:454`)
  call it in this revision.
  **The call was present in Alonzo until commit `546b83dd5f`** (2022-12-12, "Redo how we
  manage deposits (#3127)"), which deleted the single `runTest $ validateTooManyCollateralInputs pp txBody`
  line with no replacement. It had been there since the check was introduced (`a1b0edc2d7`,
  2021-05-06) and survived `ccc9931379` (2022-02-11) and `acd88e8a76` (2022-07-06). Mainnet
  had been in Babbage since 2022-09-22, so **no Alonzo-era block on mainnet, preprod or
  preview was ever validated without this check**; it was dropped, apparently by accident,
  after the Babbage hard fork.
- **Naive-implementation trap**: enforcing the bound in Alonzo replays every historical
  block (all of them satisfied it) but disagrees with the current Haskell rule on a
  transaction no historical block contains. Match the current source for differential
  testing; either choice is safe for replay.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:581-590`
  ```haskell
    {-   totExunits tx ≤ maxTxExUnits pp    -}
    runTest $ validateExUnitsTooBigUTxO pp tx

    {-   ‖collateral tx‖  ≤  maxCollInputs pp   -}

    updatedGovState <-
      trans @(EraRule "UTXOS" era) $ …
  ```
  versus `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:426-427`
  ```haskell
    {-   ‖collateral tx‖  ≤  maxCollInputs pp   -}
    runTest $ Alonzo.validateTooManyCollateralInputs pp txBody
  ```
- **Consequence if wrong**: **not** a replay hazard — both behaviours replay every
  historical block. The difference is observable only against the current Haskell node on a
  synthetic Alonzo-era chain, i.e. in differential testing.
- **Test vector**: Alonzo tx with `maxCollateralInputs = 3` and 4 collateral inputs (all
  key-locked, ada-only, sufficient) → **accept** against the current source; a node built
  before `546b83dd5f` — the one that validated mainnet's Alonzo era — rejects it. The
  identical Babbage tx →
  reject with `TooManyCollateralInputs (Mismatch {mismatchSupplied = 4, mismatchExpected = 3})`.
  Note the count is `Set.size` over `collateralInputsTxBodyL` (`Alonzo/Rules/Utxo.hs:495`),
  so duplicate `TxIn`s collapse.
- **Existing golden data**: NONE — no test in the repo asserts `TooManyCollateralInputs`
  (see UTX-73).

### UTX-18: The whole collateral block is skipped when the redeemer map is empty
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — the cited golden asserts only `InsufficientCollateral`
- **Deviation**: MUST-INHERIT — the redeemer-map trigger decides whether a redeemer-free transaction with unpayable collateral is accepted
- **Applies to**: Alonzo onwards
- **Behaviour**: `feesOK` = part 1 (`minFee <= txFee`) **plus**, *only when*
  `tx ^. witsTxL . rdmrsTxWitsL` is non-empty, the collateral validations
  (`ScriptsNotPaidUTxO`, `InsufficientCollateral`, `CollateralContainsNonADA`,
  `IncorrectTotalCollateralField` in Babbage+, `NoCollateralInputs`). A tx with collateral
  inputs but **no redeemers** has its collateral completely unvalidated — and, because the tx
  is phase-2 valid, the collateral inputs are simply ignored (they are not spent).
  Dijkstra generalises the trigger to "any tx in the batch has redeemers".
- **Naive-implementation trap**: keying the collateral checks off "the tx has Plutus scripts"
  or "collateral is non-empty" rather than "the redeemer map is non-empty".
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:307-315`
  ```haskell
     in sequenceA_
          [ failureUnless
              (minFee <= theFee)
              (FeeTooSmallUTxO Mismatch {mismatchSupplied = theFee, mismatchExpected = minFee})
          , -- Part 2: (txrdmrs tx ≠ ∅ ⇒ validateCollateral)
            unless (null $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL) $
              validateCollateral pp txBody utxoCollateral
          ]
  ```
  and `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:308-316`.
- **Consequence if wrong**: a redeemer-free tx with script-locked collateral would be wrongly
  rejected.
- **Test vector**: Babbage tx, no redeemers, `collateral = {a script-locked, token-bearing
  UTxO}`, `totalCollateral = SJust (Coin 1)` (wrong) → **accept**. Add one redeemer →
  reject with `ScriptsNotPaidUTxO`, `CollateralContainsNonADA`,
  `IncorrectTotalCollateralField`.
- **Existing golden data**: NONE for the skip case. Of the positive cases, only two are
  covered: `InsufficientCollateral` at
  `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:92-117` (a single
  test, "Insufficient collateral", asserting that constructor alone) and
  `IncorrectTotalCollateralField` at
  `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:154-178`
  (`disableInConformanceIt "Incorrect collateral total"`). `ScriptsNotPaidUTxO`,
  `CollateralContainsNonADA` and `NoCollateralInputs` are asserted by **no** test file under
  `test/`, `testlib/` or `test-suite/` anywhere in the repo (see UTX-75, UTX-77).

### UTX-19: `InsufficientCollateral` uses `balance × 100 >= fee × collateralPercentage` (no division)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the trap is floor/round, not ceiling
- **Deviation**: MUST-INHERIT — the scaled-integer comparison decides acceptance at the collateral boundary
- **Applies to**: Alonzo onwards
- **Behaviour**: the comparison is done in scaled integers, so no rounding occurs in the
  *predicate*. Rounding (`ceiling`) is used only to build the *reported* value in the
  failure. In Babbage+ the balance is `Σ coin(collateral ◁ utxo) − coin(collateralReturn)`,
  i.e. the collateral return is subtracted before the comparison.
- **Naive-implementation trap**: computing `required = floor(fee × pct / 100)` (or `round`)
  and then `balance >= required`. Example: `pct = 150`, `fee = 3`, balance `4` — Haskell
  rejects, because `400 >= 450` is false, and reports
  `InsufficientCollateral (DeltaCoin 4) (Coin 5)`; a floor-based check accepts, because
  `floor(4.5) = 4 <= 4`. A **`ceiling`**-based check is *not* a trap: for integral `balance`,
  `balance >= ceil(x) ⇔ balance >= x ⇔ 100 × balance >= fee × pct`, which is exactly the
  Haskell predicate — this is why the ImpTest builds its expectation with `ceiling`
  (`eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:116-117`).
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:356-363`
  ```haskell
  validateInsufficientCollateral pp txBody bal =
    failureUnless (Val.scale (100 :: Int) bal >= Val.scale collPerc (toDeltaCoin txfee)) $
      InsufficientCollateral bal $
        rationalToCoinViaCeiling $ (fromIntegral collPerc * unCoin txfee) %. knownNonZero @100
  ```
  and `eras/babbage/impl/src/Cardano/Ledger/Babbage/Collateral.hs:36-41`.
- **Consequence if wrong**: chain divergence at the collateral boundary.
- **Test vector**: `collateralPercentage = 150`, `fee = 2`, collateral balance `3` →
  `300 >= 300` → **accept** (exact boundary). Balance `2` → reject with
  `InsufficientCollateral (DeltaCoin 2) (Coin 3)`.
- **Existing golden data**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:92-117`;
  `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Binary/Regression.hs:126-136`
  (the `DeltaCoin` may be **negative** and must round-trip through CBOR).

### UTX-20: Babbage collateral may hold multi-assets **iff** the collateral return absorbs them
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — `CollateralContainsNonADA` has no golden; the cited test is the ada-only total-collateral case
- **Deviation**: MUST-INHERIT — carrying the Alonzo ada-only rule into Babbage rejects valid transactions
- **Applies to**: Babbage onwards (Alonzo forbids any non-ada in collateral)
- **Behaviour**: `CollateralContainsNonADA` fires unless either (a) the collateral UTxOs and
  the collateral return are all ada-only, or (b)
  `Σ value(collateral) − value(collateralReturn)` is ada-only. The **reported** value is
  chosen three ways depending on where the non-ada lives.
- **Naive-implementation trap**: porting the Alonzo rule ("collateral must be ada-only") into
  Babbage. Also, reporting the wrong side of the mismatch.
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:274-307`
  ```haskell
  validateCollateralContainsNonADA txBody utxoCollateral =
    failureUnless onlyAdaInCollateral $ Alonzo.CollateralContainsNonADA valueWithNonAda
    where
      onlyAdaInCollateral = utxoCollateralAndReturnHaveOnlyAda || allNonAdaIsConsumedByReturn
      …
      allNonAdaIsConsumedByReturn = Val.isAdaOnly totalCollateralBalance
  ```
- **Consequence if wrong**: valid Babbage txs rejected.
- **Test vector**: collateral = one UTxO worth `5 ada + {P.T: 7}`, collateralReturn =
  `2 ada + {P.T: 7}` → accept, collateral balance = `Coin 3`. Change the return to
  `{P.T: 6}` → reject with `CollateralContainsNonADA (5 ada + {P.T:7})` — the reported value
  is the gross collateral balance, because `utxoCollateralHasOnlyAda` is false and therefore
  `valueWithNonAda = collateralBalance` (`Babbage/Rules/Utxo.hs:294-299`).
- **Existing golden data**: NONE — `CollateralContainsNonADA` is asserted by no test in the
  repo (see UTX-75). The only nearby test,
  `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:154-178`
  (`disableInConformanceIt "Incorrect collateral total"`), uses **ada-only** collateral and
  asserts `IncorrectTotalCollateralField` instead.

### UTX-21: `IncorrectTotalCollateralField` compares against the **net** balance including the return
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — comparing `totalCollateral` against the gross rather than the net balance flips the verdict
- **Applies to**: Babbage onwards
- **Behaviour**: when `totalCollateral` is `SJust tc`, the check is
  `collAdaBalance txBody utxoCollateral == toDeltaCoin tc`, where `collAdaBalance` is
  `Σ coin(collateral ◁ utxo) − coin(collateralReturn)`. This is a `DeltaCoin`, so it can be
  negative (and the failure serialises a negative coin — see the regression test).
- **Naive-implementation trap**: comparing `totalCollateral` against the gross collateral sum.
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:310-315`
  ```haskell
  validateCollateralEqBalance bal txcoll =
    case txcoll of
      SNothing -> pure ()
      SJust tc -> failureUnless (bal == toDeltaCoin tc) (IncorrectTotalCollateralField bal tc)
  ```
- **Consequence if wrong**: valid txs rejected / invalid accepted.
- **Test vector**: collateral 5 ada, return 2 ada, `totalCollateral = SJust (Coin 3)` →
  accept; `SJust (Coin 5)` → reject with `IncorrectTotalCollateralField (DeltaCoin 3) (Coin 5)`.
- **Existing golden data**: `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:154-178`
  — `disableInConformanceIt "Incorrect collateral total"`, asserting
  `IncorrectTotalCollateralField (DeltaCoin 3_000_000) (Coin 1_000_000)` at `:176-178`. Being
  `disableInConformanceIt`, it is excluded from the conformance run.

### UTX-22: `BabbageNonDisjointRefInputs` is enforced **only** at protocol versions 9 and 10
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the pv 9–10 window decides acceptance at both the 8→9 and the 10→11 boundary
- **Applies to**: Conway pv 9 and pv 10 only — **not** Babbage (pv 7–8), **not** Conway pv 11,
  **not** Dijkstra
- **Behaviour**: the guard is `pvMajor > eraProtVerHigh @BabbageEra (= 8) && pvMajor < 11`.
  The haddock says "in Conway and later Eras", which contradicts the code. In Babbage an
  input may appear in both `inputs` and `referenceInputs`; in Conway pv 9–10 that is a
  predicate failure; from Conway pv 11 it is allowed again in UTXO but surfaces as a Plutus
  *context* error (`BadTranslation ReferenceInputsNotDisjointFromInputs`) when a script is
  present. Dijkstra never calls `disjointRefInputs`.
- **Naive-implementation trap**: enforcing disjointness "from Conway onwards" or "from
  Babbage onwards".
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:214-229`
  ```haskell
  -- | Test that inputs and refInpts are disjoint, in Conway and later Eras.
  disjointRefInputs pp inputs refInputs =
    when
      ( pvMajor (pp ^. ppProtocolVersionL) > eraProtVerHigh @BabbageEra
          && pvMajor (pp ^. ppProtocolVersionL) < natVersion @11
      )
      (failureOnNonEmpty common BabbageNonDisjointRefInputs)
    where
      common = inputs `Set.intersection` refInputs
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:521`
  (`when (pvMajor ltiProtVer >= natVersion @11) $ checkReferenceInputsNotDisjointFromInputs txBody`).
- **Consequence if wrong**: chain divergence at the pv 8→9 and pv 10→11 boundaries.
- **Test vector**: Babbage tx with `inputs = referenceInputs = {i}` → accept. Same tx at
  Conway pv 9 → reject with `BabbageNonDisjointRefInputs [i]`. Same tx at Conway pv 11 →
  accept in UTXO, but a PlutusV2/V3 script in the tx → `CollectErrors [BadTranslation
  ReferenceInputsNotDisjointFromInputs]`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxosSpec.hs:107-129`
  — two branches, gated `whenMajorVersionAtMost @10` and `whenMajorVersionAtLeast @11`.

### UTX-23: `ExUnitsTooBigUTxO` is componentwise (`pointWiseExUnits (<=)`), not a scalar comparison
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the componentwise comparison decides acceptance at the ExUnits boundary
- **Applies to**: Alonzo onwards
- **Behaviour**: both `exUnitsMem` and `exUnitsSteps` must be `<=` their limits.
  `totExUnits` sums the ExUnits of **all** redeemers (`foldMap snd` over the redeemer map) —
  including redeemers that turn out to be extraneous.
- **Naive-implementation trap**: comparing only one dimension, or summing only the redeemers
  that are actually needed.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:472-479`
  ```haskell
  validateExUnitsTooBigUTxO pp tx =
    failureUnless (pointWiseExUnits (<=) totalExUnits maxTxExUnits) $
      ExUnitsTooBigUTxO
        Mismatch {mismatchSupplied = OrdExUnits totalExUnits, mismatchExpected = OrdExUnits maxTxExUnits}
    where
      maxTxExUnits = pp ^. ppMaxTxExUnitsL
      totalExUnits = totExUnits tx
  ```
- **Consequence if wrong**: valid tx rejected / invalid accepted.
- **Test vector**: `maxTxExUnits = ExUnits 100 100`; redeemers summing to `ExUnits 100 100`
  → accept (boundary); `ExUnits 100 101` → reject.
- **Existing golden data**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:74-88`.

### UTX-24: `OutsideForecast` only fires when the tx has **redeemers** and a `SJust invalidHereafter`
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the trigger conditions and the linearly extended epoch info decide which transactions are rejected as unforecastable
- **Applies to**: Alonzo onwards
- **Behaviour**: the check translates `invalidHereafter` to a UTC time using an epoch-info
  *linearly extended* from the current slot (`unsafeLinearExtendEpochInfo`). It is skipped
  entirely when the redeemer map is empty or `invalidHereafter` is `SNothing`.
- **Naive-implementation trap**: forecasting for every tx, or using the un-extended epoch
  info (which fails much earlier).
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:390-398`
  ```haskell
  validateOutsideForecast ei slotNo sysSt tx =
    case tx ^. bodyTxL . vldtTxBodyL of
      ValidityInterval _ (SJust ifj)
        | not . null $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL ->
            let ei' = unsafeLinearExtendEpochInfo slotNo ei
             in failureUnless (isRight (epochInfoSlotToUTCTime ei' sysSt ifj)) $ OutsideForecast ifj
      _ -> pure ()
  ```
- **Consequence if wrong**: valid txs rejected far from the forecast horizon.
- **Test vector**: Conway tx with a redeemer and `invalidHereafter` far beyond the stability
  window → `OutsideForecast slotNo`. The same tx with the redeemer map emptied → accept.
- **Existing golden data**: NONE.

### UTX-25: Network-ID checks are three **separate** predicates, and an absent `txNetworkId` is always fine
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — the LEDGER-side withdrawal failure has three names by era and protocol version
- **Deviation**: MUST-INHERIT — an absent `txNetworkId` must never fail, and both withdrawal failures are part of the reported value
- **Applies to**: Shelley+ for outputs/withdrawals; Alonzo+ for the body field
- **Behaviour**:
  * `WrongNetwork netId addrs` — every output address whose `getNetwork` differs. `AddrBootstrap`
    addresses are included (their network is derived from the Byron network-magic attribute).
    In Babbage+ this runs over **all** outputs including the collateral return.
  * `WrongNetworkWithdrawal netId accts` — every withdrawal key whose `aaNetworkId` differs.
  * `WrongNetworkInTxBody (Mismatch supplied expected)` — only when `txNetworkId` is `SJust`.
    `SNothing` **never** fails.
  A wrong-network withdrawal fails **twice**: `WrongNetworkWithdrawal` in UTXO *and* a
  missing-account failure in LEDGER, because the account lookup filters on network id first.
  The LEDGER-side constructor has **three** names, by era and protocol version:
  `ShelleyWithdrawalsMissingAccounts` in Shelley–Babbage
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledger.hs:366-374`);
  `CertsFailure (WithdrawalsNotInRewardsCERTS …)` at Conway pv 9–10, raised from the CERTS
  base case, which also swallows the incomplete-amount case
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:232-245`); and
  `ConwayWithdrawalsMissingAccounts` at Conway pv 11, where the check moved back into LEDGER
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:398-407` →
  `shelleyToConwayLedgerPredFailure`, `:202`).
  Note also that the UTXO-side network checks are `runTestOnSignal` (static) from Alonzo on
  (`Alonzo/Rules/Utxo.hs:565-579`, `Babbage/Rules/Utxo.hs:407-415`), so they are skipped on
  mempool re-application (UTX-05) while the LEDGER-side failure still fires.
- **Naive-implementation trap**: (a) treating a missing `txNetworkId` as "must equal the
  current network"; (b) reporting only one of the two withdrawal failures.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:454-459`
  ```haskell
  validateWrongNetworkInTxBody netId txBody =
    case txBody ^. networkIdTxBodyL of
      SNothing -> pure ()
      SJust bid ->
        failureUnless (netId == bid) $
          WrongNetworkInTxBody Mismatch {mismatchSupplied = bid, mismatchExpected = netId}
  ```
  and `libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:262-264`
  ```haskell
      lookupAccount (AccountAddress aaNetworkId (AccountId credential))
        | aaNetworkId == networkId = lookupAccountState credential accounts
        | otherwise = Nothing
  ```
- **Consequence if wrong**: cross-network txs accepted, or valid txs rejected.
- **Test vector**: mainnet node, tx withdrawing 0 from a **testnet** reward account that is
  registered on mainnet with balance 0 → expect **both** `WrongNetworkWithdrawal Mainnet {acct}`
  from UTXO **and** the LEDGER-side failure under its version-correct name:
  `ShelleyWithdrawalsMissingAccounts` (Shelley–Babbage),
  `CertsFailure (WithdrawalsNotInRewardsCERTS {acct → 0})` (Conway pv 9–10), or
  `ConwayWithdrawalsMissingAccounts` (Conway pv 11).
  Second vector: `txNetworkId = SNothing` with a testnet output address → only `WrongNetwork`.
- **Existing golden data**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:40-44`
  (`WrongNetworkInTxBody`); no test for `WrongNetworkWithdrawal` (UTX-78). For the Conway
  version split of the LEDGER-side failure:
  `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/CertsSpec.hs:100-149`, which
  branches on `hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule` at `:123-131`.

---

## C. UTXOS and the phase-2 (`IsValid False`) path

### UTX-26: On `IsValid False` in **Alonzo**, the fee taken is the **entire ada content of the collateral inputs**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the fee taken from a phase-2-invalid transaction is ledger state
- **Applies to**: Alonzo (pv 5–6)
- **Behaviour**: `updateUTxOState` for `Phase2Invalid` removes the collateral inputs from the
  UTxO, adds their **full** `sumAllCoin` to `utxosFees`, and updates the instant stake. The
  transaction's declared `fee` is **not** added. The tx's own inputs, outputs, withdrawals,
  deposits, certificates and PPUP updates are **all discarded**. There is no collateral
  return in Alonzo, so the whole collateral is burned into the fee pot.
- **Naive-implementation trap**: taking `txfee` (or the collateral *percentage*) instead of
  the whole collateral; or also applying the deposit changes.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:789-798`
  ```haskell
        Phase2Invalid ->
          let !(utxoKeep, utxoDel) = extractKeys (unUTxO utxo) (txBody ^. collateralInputsTxBodyL)
           in pure $!
                utxoState
                  { utxosUtxo = UTxO utxoKeep
                  , utxosFees = utxosFees utxoState <> sumAllCoin utxoDel
                  , utxosInstantStake = deleteInstantStake (UTxO utxoDel) (utxoState ^. instantStakeL)
                  }
  ```
- **Consequence if wrong**: fee pot and UTxO diverge → chain divergence.
- **Test vector**: Alonzo tx, `IsValid False`, `fee = 1_000_000`, collateral = one UTxO worth
  `10_000_000`. After application: `utxosFees += 10_000_000`, the collateral UTxO is gone,
  the tx's inputs/outputs are untouched.
- **Existing golden data**: partial only —
  `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxosSpec.hs:190-198`
  ("Invalid plutus script fails in phase 2") exercises the path, but its helper
  `impAlonzoExpectTxSuccess` (`eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/ImpTest.hs:545-561`)
  only checks UTxO membership of the collateral, inputs and outputs. **The fee-pot claim
  itself — `utxosFees += sumAllCoin collateral` — is asserted by no test.**

### UTX-27: On `IsValid False` in **Babbage+**, the collateral return becomes a new UTxO entry at index `|outputs|`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the collateral return's `TxIx` is a UTxO key a later transaction may spend
- **Applies to**: Babbage onwards
- **Behaviour**: fee taken = `Σ coin(collateral ◁ utxo) − coin(collateralReturn)`. The
  collateral return output is inserted into the UTxO under
  `TxIn (txIdTxBody txBody) (TxIx (length (txBody ^. outputsTxBodyL)))` — i.e. the index
  immediately after the last regular output (and `maxBound` in the impossible overflow case).
  The instant stake is updated with the collateral return added and the collateral inputs
  deleted.
- **Naive-implementation trap**: using index 0, or the number of outputs *plus* one, or not
  adding the collateral return to the stake distribution at all.
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:489-502`
  ```haskell
        Phase2Invalid ->
          let !(utxoKeep, utxoDel) = extractKeys (unUTxO utxo) (txBody ^. collateralInputsTxBodyL)
              UTxO collouts = collOuts txBody
              DeltaCoin collateralFees = collAdaBalance txBody utxoDel -- NEW to Babbage
           in pure $!
                utxoState
                  { utxosUtxo = UTxO (Map.union utxoKeep collouts) -- NEW to Babbage
                  , utxosFees = utxosFees utxoState <> Coin collateralFees -- NEW to Babbage
  ```
  and `eras/babbage/impl/src/Cardano/Ledger/Babbage/Collateral.hs:52-60`
  ```haskell
  mkCollateralTxIn txBody = TxIn (txIdTxBody txBody) txIx
    where
      txIx = case txIxFromIntegral (length (txBody ^. outputsTxBodyL)) of
        Just i -> i
        Nothing -> TxIx (maxBound :: Word16)
  ```
- **Consequence if wrong**: the UTxO set diverges → chain divergence.
- **Test vector**: Babbage tx with 3 outputs and a collateral return, `IsValid False`.
  The new UTxO entry must be at `TxIn txid 3`. The tx's own 3 outputs must **not** appear.
- **Existing golden data**: `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxowSpec/Invalid.hs:114-149`
  ("Inline datum with a failing script", via `submitPhase2Invalid_`). Its helper
  `impBabbageExpectTxSuccess` (`eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/ImpTest.hs:110-121`)
  **does** assert the collateral return is in the UTxO at `collOuts`, i.e. the
  `TxIx |outputs|` placement — but it does not assert the `utxosFees` delta.

### UTX-28: `IsValid False` skips the certificate rule and the withdrawal check in **every** era from Alonzo on; Conway additionally skips GOV, the treasury-value check, the ref-script-size check and the donation
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: REFUTED by review 2026-09-03
- **Deviation**: MUST-INHERIT — running the certificate rule for a phase-2-invalid transaction applies that transaction's certificate effects to the chain state
- **Applies to**: Alonzo onwards. Alonzo/Babbage gate `DELEGS` and the withdrawal check;
  Conway/Dijkstra gate the same and more.
- **Behaviour**: in Conway's LEDGER rule the whole `if tx ^. isPhase2ValidTxL == Phase2Valid`
  block — `validateTreasuryValue`, `validateRefScriptSize`, `validateWithdrawalsDelegated`,
  the withdrawal drain, the DRep expiry updates, CERTS and GOV — is skipped when the tx is
  phase-2 invalid; the *original* `utxoState` and `certState` are passed through. UTXOW/UTXO
  still run. `updateTreasuryDonation` also does nothing for an invalid tx.
  **Alonzo and Babbage behave the same way.** They do not use the Shelley LEDGER transition:
  `type instance EraRule "LEDGER" AlonzoEra = LEDGER AlonzoEra`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Era.hs:79`) and Babbage's
  `transitionRules = [Alonzo.ledgerTransition @LEDGER]`
  (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Ledger.hs:111`). `Alonzo.ledgerTransition`
  gates **both** the withdrawal check and `DELEGS` on `Phase2Valid` and returns the untouched
  `certState` otherwise (`Alonzo/Rules/Ledger.hs:122-133`). So for `IsValid False` from Alonzo
  on: no withdrawal check, no certificate rule, original `certState`, UTXOW/UTXO still run.
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledger.hs:332-354` is unconditional only
  because Shelley–Mary have no `IsValid` at all — that file is **not** on the Alonzo/Babbage
  path.
- **Naive-implementation trap**: running the certificate rule, or the withdrawal check, for a
  phase-2-invalid transaction in any era from Alonzo on.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Ledger.hs:122-133`
  ```haskell
    certState' <-
      if tx ^. isPhase2ValidTxL == Phase2Valid
        then do
          let withdrawals = tx ^. bodyTxL . withdrawalsTxBodyL
          Shelley.testIncompleteAndMissingWithdrawals (certState ^. certDStateL . accountsL) withdrawals
          trans @(EraRule "DELEGS" era) $
            TRC
              ( Shelley.DelegsEnv slot curEpochNo txIx pp tx account
              , certState & certDStateL . accountsL %~ drainAccounts withdrawals
              , StrictSeq.fromStrict $ txBody ^. certsTxBodyL
              )
        else pure certState
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:376-442`
  ```haskell
      (utxoState', certStateAfterCERTS) <-
        if tx ^. isPhase2ValidTxL == Phase2Valid
          then do … runTest $ validateTreasuryValue … trans @(EraRule "CERTS" era) … trans @(EraRule "GOV" era) …
          else pure (utxoState, certState)
  ```
- **Consequence if wrong**: chain divergence. The certificate rule returns the new
  `certState`, which is placed into the resulting `LedgerState`, so an implementation that
  runs it for an invalid transaction applies that transaction's certificate effects to the
  chain state — and reports failures the Haskell node does not report.
- **Test vector**: Conway tx with `IsValid False`, a `currentTreasuryValue` that does **not**
  match the actual treasury, and a `UnRegDepositTxCert` with a wrong refund. Expect: neither
  `ConwayTreasuryValueMismatch` nor `RefundIncorrectDELEG`; only the collateral is consumed.
  Babbage analogue: tx with `IsValid False` and an `UnRegTxCert` for an unregistered
  credential → **no** `StakeKeyNotRegisteredDELEG`; only the collateral is consumed.
- **Existing golden data**: NONE that isolates this; closest is
  `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxosSpec.hs:190-198`.

### UTX-29: Alonzo runs PPUP **after** script evaluation; Babbage+ runs it **before**
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03; deviation re-graded to CLIENT-CONTRACT 2026-09-07 by the consistency sweep
- **Deviation**: CLIENT-CONTRACT — both orders run both steps and both return the PPUP-updated governance state as the new `UTXOS` state (`alonzoEvalScriptsTxValid` ends in `trans @PPUP`; `babbageEvalScriptsTxValid` ends in `pure updatedGovState`), so a transaction is accepted or rejected identically in either era and the state on acceptance is the same; the order decides only whether the `whenFailureFree` gate inside `expectScriptsToPass` suppresses `ValidationTagMismatch` alongside the PPUP failure, which a client reads out of `ApplyTxError`.
- **Applies to**: Alonzo vs Babbage
- **Behaviour**: `alonzoEvalScriptsTxValid` evaluates the Plutus scripts and *then* calls the
  PPUP sub-rule; `babbageEvalScriptsTxValid` deliberately calls PPUP first. Combined with
  `whenFailureFree`, this changes whether a tx with both a bad update proposal and a failing
  script reports `ValidationTagMismatch` in addition to the PPUP failure.
- **Naive-implementation trap**: using one order for both eras.
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:179-188`
  ```haskell
    -- We intentionally run the PPUP rule before evaluating any Plutus scripts.
    -- We do not want to waste computation running plutus scripts if the
    -- transaction will fail due to `PPUP`
    updatedGovState <- trans @(EraRule "PPUP" era) $ …
    expectScriptsToPass stAnnTx
  ```
  versus `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:210-221`.
- **Consequence if wrong**: different reported failures for such a tx.
- **Test vector**: Alonzo tx with an invalid PPUP proposal *and* `IsValid True` but a failing
  script → in Alonzo, both `ValidationTagMismatch` and `UpdateFailure`; in Babbage, only
  `UpdateFailure`.
- **Existing golden data**: NONE.

### UTX-30: Alonzo filters `BadTranslation` out of `CollectErrors`; Babbage+ does not
- **Severity**: INTEROP
- **Verified**: CORRECTED 2026-09-07 — the filter and the era split are confirmed; the *test vector* was wrong (there is no "successfully collected subset"). A 2026-09-07 attempt to re-grade this to CONSENSUS-CRITICAL on the strength of the no-op `mapM_` was itself wrong and is recorded as such: **`HSK-08` refutes that re-grade by name.** The branch is unreachable.
- **Deviation**: MECHANISM-FREE — the mechanism is real but no transaction can reach it (`HSK-08`), so an implementation that raises `CollectErrors` here agrees with the reference on every input either can actually be given. Match the filter for reporting fidelity, not for a verdict.
- **Applies to**: Alonzo only
- **Behaviour**: `scriptsTransition` keeps only collect errors for which `isNotBadTranslation`
  holds, because the `BadTranslation` constructor was introduced in Babbage. Note what the
  filtered path would do *if* it were reachable, because it is not what the old test vector said:
  `scriptsWithContext` is `Either (NonEmpty CollectError) [PlutusWithContext]`, so on a translation
  failure it is `Left`; the filter empties the error list so `failOnNonEmpty` does not fail; and the
  following `mapM_ (action . evalPlutusScripts) scriptsWithContext` folds over `Either`, whose
  `Foldable` instance treats `Left` as empty. **Zero** scripts run — there is no "successfully
  collected subset", both because nothing is evaluated and because `merge`'s `Left e -> Left [e]`
  (`Alonzo/Plutus/Evaluate.hs:182`) discards every success already accumulated.
  **But the path is unreachable.** `ContextError AlonzoEra` has exactly two constructors and each is
  pre-empted inside the same `UTXO` rule — `TranslationLogicMissingInput` by `validateBadInputsUTxO`,
  `TimeTranslationPastHorizon` by `validateOutsideForecast` on the same `EpochInfo`. See `HSK-08`,
  which carries the full disproof, and `SCR-46`, re-graded COSMETIC on the same grounds.
  Babbage onward has no filter at all.
- **Naive-implementation trap**: reporting the same `CollectError` set across eras.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:177-187`
  ```haskell
    failOnNonEmpty
      (either (NonEmpty.filter isNotBadTranslation) (const []) scriptsWithContext)
      CollectErrors
    …
      -- BadTranslation was introduced in Babbage, thus we need to filter those failures out.
      isNotBadTranslation = \case
        BadTranslation {} -> False
        _ -> True
  ```
- **Consequence if wrong**: none on any reachable input. Reporting fidelity only: a client that
  compares predicate-failure sets across eras would see `CollectErrors` where Alonzo emits nothing.
- **Test vector**: **negative** — assert the path cannot be built. Construct an Alonzo tx whose
  script context fails to translate and show it is rejected *earlier*: a missing input yields
  `BadInputsUTxO`, an out-of-forecast upper bound yields `OutsideForecast`, in both cases before
  `UTXOS` is entered. A vector asserting the tx is accepted with scripts unrun would encode the
  refuted claim and must not be written. The era difference itself is exercised by the Babbage
  golden below.
- **Existing golden data**: `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:76-113`
  (Babbage side).

---

## D. UTXOW: witnesses, scripts, datums, metadata

### UTX-31: `witsVKeyNeeded` **silently ignores** inputs that are not in the UTxO
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — treating a missing input as witness-requiring adds a failure the reference never reports
- **Applies to**: all eras
- **Behaviour**: `getShelleyWitsVKeyNeededNoGov` walks `spendableInputsTxBodyF` and, for each
  input, `case txinLookup txin utxo' of … Nothing -> ans`. A tx spending a non-existent input
  therefore requires **no** witness for it and fails only with `BadInputsUTxO` in UTXO —
  never with `MissingVKeyWitnessesUTXOW`. Script-locked inputs contribute no vkey witness.
  Only `Addr _ (KeyHashObj pay) _` and `AddrBootstrap` contribute.
  Collateral and reference inputs contribute **nothing** (`spendableInputsTxBodyF` is only
  the spend inputs — but see UTX-32).
- **Naive-implementation trap**: treating a missing input as "witness required", producing a
  spurious `MissingVKeyWitnessesUTXOW`.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:216-227`
  ```haskell
      inputAuthors = foldr' accum Set.empty (txBody ^. spendableInputsTxBodyF)
        where
          accum txin !ans =
            case txinLookup txin utxo' of
              Just txOut ->
                case txOut ^. addrTxOutL of
                  Addr _ (KeyHashObj pay) _ -> Set.insert (asWitness pay) ans
                  AddrBootstrap bootAddr -> Set.insert (asWitness (bootstrapKeyHash bootAddr)) ans
                  _ -> ans
              Nothing -> ans
  ```
- **Consequence if wrong**: extra predicate failure reported.
- **Test vector**: Shelley tx spending `TxIn h 0` which is not in the UTxO, with no witnesses.
  Expect exactly `BadInputsUTxO`, `ValueNotConservedUTxO`, `FeeTooSmallUTxO` — **no**
  `MissingVKeyWitnessesUTXOW`.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:322-326`.

### UTX-32: Collateral inputs **do** need vkey witnesses (via `spendableInputsTxBodyF`)
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — otherwise unwitnessed collateral is accepted
- **Applies to**: Alonzo onwards
- **Behaviour**: `babbageSpendableInputsTxBodyF` (used by Babbage/Conway) is
  `inputs ∪ collateralInputs`, so collateral inputs require their payment-key witness — this
  is why `validateScriptsNotPaidUTxO` can insist that collateral be key-locked. Reference
  inputs are **never** included.
- **Naive-implementation trap**: only requiring witnesses for the spend inputs.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:341-342`
  ```haskell
    spendableInputsTxBodyF = to (`withTopTxLevelOnly` (^. babbageSpendableInputsTxBodyF))
  ```
  used by `eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:217`.
- **Consequence if wrong**: unsigned collateral accepted.
- **Test vector**: Babbage tx with a redeemer, collateral input owned by Bob, witnessed only
  by Alice → `MissingVKeyWitnessesUTXOW {bob}`.
- **Existing golden data**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxowSpec/Invalid.hs:190-205`.

### UTX-33: A bootstrap witness's key hash is `blake2b-224(SHA3-256(prefix ‖ vkey ‖ chainCode ‖ **raw attribute bytes**))`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the preimage uses the witness's raw attribute bytes, so re-serialising them canonically rejects Byron-funded transactions that are on chain
- **Applies to**: all eras
- **Behaviour**: `bootstrapWitKeyHash` rebuilds the Byron address root from the witness's own
  `bwAttributes` field, which holds the **original CBOR bytes** of the address attributes.
  The constant prefix is `0x83 0x00 0x82 0x00 0x58 0x40`. If the witness's attribute bytes
  differ in *any* byte from those in the address being spent (different encoding of the same
  logical attributes counts), the derived hash differs and the tx fails with
  `MissingVKeyWitnessesUTXOW`. Signature verification is over the **tx body hash directly**
  (no prefix, no re-hashing) — `verifyBootstrapWit` calls `verifySignedDSIGN` on the
  32-byte body hash.
- **Naive-implementation trap**: re-serialising the attributes canonically before hashing, or
  taking the attributes from the address rather than from the witness.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs:158-192`
  ```haskell
  bootstrapWitKeyHash (BootstrapWitness (VKey key) _ (ChainCode cc) attributes) =
    KeyHash . hash_crypto . hash_SHA3_256 $ bytes
    where
      prefix :: SBS.ShortByteString
      prefix = "\131\00\130\00\88\64"
      keyBytes = rawEncodeFixedSized key
      bytes = BSL.toStrict $ B.toLazyByteString $
          B.shortByteString prefix <> B.byteString keyBytes
            <> B.shortByteString (byteArrayToShortByteString cc)
            <> B.shortByteString (byteArrayToShortByteString attributes)
  ```
- **Consequence if wrong**: Byron-funded txs wrongly rejected → chain divergence.
- **Test vector**: spend a mainnet Byron address with no attributes. The witness's
  `attributes` field must be `0xa0` (empty CBOR map). Using `0xbf 0xff` (indefinite empty
  map) → different hash → `MissingVKeyWitnessesUTXOW`. On testnet the attribute map contains
  the network magic and must be reproduced byte for byte.
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/UtxowSpec.hs:37-65`
  (`describe "Bootstrap Witness"`, `InvalidWitnessesUTXOW`).

### UTX-34: Extraneous **script** witnesses are a failure; extraneous **vkey** witnesses are not
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — an extraneous script witness is a rejection and an extraneous vkey witness is not
- **Applies to**: all eras
- **Behaviour**: `validateMissingScripts` fires **both** directions:
  `MissingScriptWitnessesUTXOW (needed \ provided)` and
  `ExtraneousScriptWitnessesUTXOW (provided \ needed)`. In contrast,
  `validateNeededWitnesses` only checks `needed \ provided` for vkeys, so surplus vkey
  witnesses are always accepted (they only cost fee bytes). Surplus *bootstrap* witnesses
  are likewise accepted, but each must still verify against the body hash
  (`validateVerifiedWits` checks **all** supplied witnesses).
- **Naive-implementation trap**: allowing extra scripts "for convenience", or rejecting extra
  vkey witnesses.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:393-399`
  ```haskell
  validateMissingScripts (ShelleyScriptsNeeded sNeeded) scriptsprovided =
    sequenceA_
      [ failureOnNonEmptySet (sNeeded `Set.difference` sProvided) MissingScriptWitnessesUTXOW
      , failureOnNonEmptySet (sProvided `Set.difference` sNeeded) ExtraneousScriptWitnessesUTXOW
      ]
  ```
- **Consequence if wrong**: tx wrongly accepted.
- **Test vector**: Shelley tx supplying one unnecessary multi-sig script → reject with
  `ExtraneousScriptWitnessesUTXOW {sh}` **and** (pre-Babbage) `ScriptWitnessNotValidatingUTXOW`
  if that script does not validate (see UTX-35). Adding an unnecessary correct vkey witness →
  accept.
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/UtxowSpec.hs:133-146`.

### UTX-35: Shelley/Alonzo validate **all** provided native scripts; Babbage+ validates only the **needed** ones
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — before Babbage an extraneous failing native script rejects the transaction; from Babbage it does not
- **Applies to**: Shelley–Alonzo vs Babbage onwards
- **Behaviour**: `Shelley.validateFailedNativeScripts` filters over *every* provided script;
  `Babbage.validateFailedBabbageScripts` additionally requires
  `scriptHash ∈ neededHashes`. So an extraneous *failing* native script produces
  `ScriptWitnessNotValidatingUTXOW` **plus** `ExtraneousScriptWitnessesUTXOW` before Babbage,
  but only `ExtraneousScriptWitnessesUTXOW` from Babbage.
- **Naive-implementation trap**: using one implementation for all eras.
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:232-244`
  ```haskell
  validateFailedBabbageScripts tx (ScriptsProvided scriptsProvided) neededHashes =
    let failedScripts =
          Map.filterWithKey
            ( \scriptHash script ->
                case getNativeScript script of
                  Nothing -> False
                  Just nativeScript ->
                    let scriptIsNeeded = scriptHash `Set.member` neededHashes
                        scriptDoesNotValidate = not (validateNativeScript tx nativeScript)
                     in scriptIsNeeded && scriptDoesNotValidate
  ```
- **Consequence if wrong**: different failure sets across the Alonzo→Babbage boundary.
- **Test vector**: a tx carrying an unrelated `RequireAllOf [RequireSignature bob]` script
  with no Bob signature. Alonzo → `{ScriptWitnessNotValidatingUTXOW, ExtraneousScriptWitnessesUTXOW}`;
  Babbage → `{ExtraneousScriptWitnessesUTXOW}`.
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/UtxowSpec.hs:133-146`
  (branches on `Babbage+`).

### UTX-36: Babbage+ — supplying a script in the witness set that is *also* available as a reference script is `ExtraneousScriptWitnessesUTXOW`
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the `sNeeded \ sRefs` subtraction rejects a transaction the naive difference accepts
- **Applies to**: Babbage onwards
- **Behaviour**: `babbageMissingScripts` computes `neededNonRefs = sNeeded \ sRefs` and then
  `extra = sReceived \ neededNonRefs`. `sRefs` is the set of reference scripts reachable from
  `referenceInputs ∪ inputs` (not collateral). So once a needed script is available as a
  reference script, including it in `scriptTxWitsL` is a **failure**, not redundancy.
- **Naive-implementation trap**: `extra = sReceived \ sNeeded` (which would allow it).
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:215-223`
  ```haskell
  babbageMissingScripts _ sNeeded sRefs sReceived =
    sequenceA_
      [ failureOnNonEmptySet extra Shelley.ExtraneousScriptWitnessesUTXOW
      , failureOnNonEmptySet missing Shelley.MissingScriptWitnessesUTXOW
      ]
    where
      neededNonRefs = sNeeded `Set.difference` sRefs
      missing = neededNonRefs `Set.difference` sReceived
      extra = sReceived `Set.difference` neededNonRefs
  ```
- **Consequence if wrong**: tx wrongly accepted.
- **Test vector**: Babbage tx spending a script output, with the script both attached as a
  reference script on a reference input **and** in `scriptTxWitsL` → reject with
  `ExtraneousScriptWitnessesUTXOW {sh}`.
- **Existing golden data**: `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxowSpec/Invalid.hs:150-175`.

### UTX-37: The auxiliary-data check is a strict four-way case; `InvalidMetadata` is unreachable before Alonzo
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `validateTxAuxData` is a constant `True` before Alonzo, so a metadata shape check there rejects Shelley transactions that are on chain
- **Applies to**: all eras
- **Behaviour**:
  * `(SNothing, SNothing)` → OK.
  * `(SJust mdh, SNothing)` → `MissingTxMetadata mdh` (hash in body, no body-level aux data).
  * `(SNothing, SJust md)` → `MissingTxBodyMetadataHash (hashTxAuxData md)` (aux data present,
    no hash in the body).
  * `(SJust mdh, SJust md)` → **both** `ConflictingMetadataHash (Mismatch mdh (hash md))`
    *and* `InvalidMetadata` are evaluated (`sequenceA_`), so a tx can report both.
  `validateTxAuxData` is `const (const (const True))` in Shelley and
  `as \`deepseq\` True` in Allegra/Mary — i.e. `InvalidMetadata` can only fire from Alonzo
  onwards, where it checks that the scripts embedded in the aux data are well formed for the
  protocol version. **Native scripts are exempt** from that check: only Plutus scripts must
  decode (UTX-70).
- **Naive-implementation trap**: implementing a metadata size/shape check for Shelley
  (mainnet accepted "malformed" metadata there), or short-circuiting after the hash mismatch.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:439-454`
  ```haskell
     in case (txBody ^. auxDataHashTxBodyL, tx ^. auxDataTxL) of
          (SNothing, SNothing) -> pure ()
          (SJust mdh, SNothing) -> failure $ MissingTxMetadata mdh
          (SNothing, SJust md') -> failure $ MissingTxBodyMetadataHash (hashTxAuxData md')
          (SJust mdh, SJust md') ->
            sequenceA_
              [ failureUnless (hashTxAuxData md' == mdh) $ ConflictingMetadataHash $ …
              , failureUnless (validateTxAuxData (stAnnTx ^. cacheStAnnTxG) pv md') InvalidMetadata
              ]
  ```
  and `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxAuxData.hs:97`
  (`validateTxAuxData _ _ _ = True`).
- **Consequence if wrong**: valid Shelley txs rejected.
- **Test vector**: Shelley tx with a metadatum containing a 100-byte text string (over the
  documented 64-byte limit) and a matching hash → **accept**. Same tx in Alonzo → accept too
  (only scripts are checked). Hash present, aux data absent → `MissingTxMetadata mdh`.
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/UtxowSpec.hs:93-148`
  (including `"A malformed metadatum does nothing"`).

### UTX-38: `PPViewHashesDontMatch` becomes `ScriptIntegrityHashMismatch` at Conway pv 11
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03; deviation re-graded to CLIENT-CONTRACT 2026-09-07 by the consistency sweep
- **Deviation**: CLIENT-CONTRACT — the entry's own reading is that "the *predicate* is unchanged", including the `SNothing == SNothing` case, so the same transactions are rejected at pv 10 and pv 11 and nothing in a block or in the ledger state differs; only the constructor and its tag (13 versus 18) change, and those exist solely inside the `ApplyTxError` a client decodes. See SCR-07 for the full per-era tag table.
- **Applies to**: Alonzo–Conway pv ≤ 10 vs Conway pv 11 and Dijkstra
- **Behaviour**: the *predicate* is unchanged (supplied `scriptIntegrityHash` must equal the
  recomputed one, including the `SNothing == SNothing` case), but the **failure constructor**
  changes at `pvMajor >= 11`, and the new one carries the original bytes of the reconstructed
  `ScriptIntegrity` for debugging.
- **Naive-implementation trap**: emitting one constructor for all versions; the CBOR tag
  differs (13 vs 18 in `ConwayUtxowPredFailure`).
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:294-298`
  ```haskell
    failureUnless
      (suppliedScriptIntegrityHash == computedScriptIntegrityHash)
      $ if pvMajor (pp ^. ppProtocolVersionL) < natVersion @11
        then PPViewHashesDontMatch mismatch
        else ScriptIntegrityHashMismatch mismatch expectedScriptIntegrity
  ```
- **Consequence if wrong**: `ApplyTxError` decoding failures on clients.
- **Test vector**: Conway tx with a wrong `scriptIntegrityHash`, run at pv 10 and pv 11.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxowSpec.hs:57-97`
  — the pre-11 case at `:57` is a plain `it`; the pv ≥ 11 case at `:74` is
  `disableInConformanceIt`, i.e. excluded from the conformance run.

### UTX-39: Redeemer indices for **duplicate** certificates use the index of the *first* occurrence
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the first-occurrence index fixes the redeemer pointer set and therefore the script integrity hash
- **Applies to**: Alonzo through Conway (from Conway on a duplicate certificate makes the
  body **undecodable** — `ctbrCerts` is an `OSet`, see UTX-69 — so this only matters
  pre-Conway; but the code is shared)
- **Behaviour**: `getAlonzoScriptsNeeded` builds the certifying purposes with a running
  counter that always advances, but when a certificate equal to an earlier one is seen, the
  purpose is emitted with the **earlier** index. Example from the source: certs
  `[c0,c1,c2,c3,c4,c5]` with `c1 == c4` and `c3` key-locked gives purposes
  `[(0,c0),(1,c1),(2,c2),(1,c4),(5,c5)]`.
- **Naive-implementation trap**: using the positional index for every certificate. That
  changes the redeemer pointer set, producing spurious `ExtraRedeemers`/`MissingRedeemers`
  and a different `scriptIntegrityHash`.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:351-361`
  ```haskell
          addUniqueTxCertPurpose (!seenTxCerts, !ix, !certPurposes) txCert =
            fromMaybe (seenTxCerts, ix + 1, certPurposes) $ do
              scriptHash <- getScriptWitnessTxCert txCert
              case Map.lookup txCert seenTxCerts of
                Nothing -> do
                  let !purpose = CertifyingPurpose (AsIxItem ix txCert)
                      !certScriptHashes' = Map.insert txCert ix seenTxCerts
                  pure (certScriptHashes', ix + 1, (purpose, scriptHash) : certPurposes)
                Just ix' -> do
                  let !purpose = CertifyingPurpose (AsIxItem ix' txCert)
                  pure (seenTxCerts, ix + 1, (purpose, scriptHash) : certPurposes)
  ```
- **Consequence if wrong**: chain divergence on Alonzo/Babbage replay.
- **Test vector**: Alonzo tx with certs `[regCert(scriptCred), regCert(scriptCred)]`
  (identical) → the redeemer map must contain **only** `CertifyingPurpose (AsIx 0)`;
  supplying `AsIx 1` too → `ExtraRedeemers [CertifyingPurpose (AsIx 1)]`.
- **Existing golden data**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxowSpec/Invalid.hs:264-285`.
  Corrected 2026-09-03 while writing the vector: that test's certificate list is
  `[RegTxCert scriptCred, DelegStakeTxCert, DelegStakeTxCert]` — one registration and two
  identical delegations — not two identical registrations. A registration needs no script
  witness even for a script credential, so the purpose the test exercises is `AsIx 1`, not
  `AsIx 0`. See `conformance/vectors/utxo/UTX-39.json`, whose cases are built on the real shape.
  ("Multiple equal plutus-locked certs" → `ExtraRedeemers [CertifyingPurpose (AsIx 2)]`).

### UTX-40: Genesis-key witnesses are only required for update proposals whose key is **already** a known genesis delegate
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — `MIRInsufficientGenesisSigsUTXOW` does have a golden, and Babbage still runs the MIR quorum check
- **Deviation**: MUST-INHERIT — the `Map.intersection` with `genDelegs` and the MIR quorum both decide acceptance
- **Applies to**: Shelley through Babbage (PPUP eras)
- **Behaviour**: `witsVKeyNeededGenDelegs` takes `Map.intersection genDelegs pup` — a proposal
  keyed by a genesis key that is *not* in `dsGenDelegs` requires no witness from UTXOW, and
  the PPUP rule rejects it separately. Also, the required key hash is the **delegate**'s
  (`genDelegKeyHash`), not the genesis key itself.
  Separately, `MIRInsufficientGenesisSigsUTXOW` requires `|genDelegates ∩ witsKeyHashes| >= quorum`
  whenever the tx contains **any** MIR certificate — this lives in UTXOW, not DELEG, and is
  removed entirely in Conway (`shelleyToConwayUtxowPredFailure` `error`s on it).
  **Babbage still runs the MIR quorum check.** Its UTXOW is
  `transitionRules = [babbageUtxowMirTransition @era >> babbageUtxowTransition @era]`
  (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:439`), whose first half calls
  `Shelley.validateMIRInsufficientGenesisSigs` (`:310-320`). Alonzo runs it from
  `Alonzo/Rules/Utxow.hs:371`. Conway keeps only the second half —
  `transitionRules = [Babbage.babbageUtxowTransition @era]`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxow.hs:209`) — so the check is gone
  from Conway on, together with MIR certificates themselves.
- **Naive-implementation trap**: requiring a witness by the genesis key hash, or putting the
  MIR quorum check in the certificate rule.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:194-201`
  ```haskell
  witsVKeyNeededGenDelegs txBody (GenDelegs genDelegs) =
    asWitness `Set.map` proposedUpdatesWitnesses (txBody ^. updateTxBodyL)
    where
      proposedUpdatesWitnesses = \case
        SNothing -> Set.empty
        SJust (Update (ProposedPPUpdates pup) _) -> Set.fromList $ map (asWitness . genDelegKeyHash) $ Map.elems $ Map.intersection genDelegs pup
  ```
  and `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:469-482`.
- **Consequence if wrong**: valid update proposals rejected.
- **Test vector**: Shelley tx proposing a pparam update signed only by an unrelated key, keyed
  by a genesis key not in `genDelegs` → `MissingVKeyWitnessesUTXOW` must be **empty**; the
  failure comes from PPUP instead. Second vector: any tx carrying a MIR certificate with
  fewer than `quorum` genesis-delegate witnesses → `MIRInsufficientGenesisSigsUTXOW` in
  Shelley through Babbage.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/Mir.hs:197`
  asserts `MIRInsufficientGenesisSigsUTXOW`. NONE for the
  `Map.intersection genDelegs pup` witness rule (`Shelley/UTxO.hs:194-201`).

---

## E. Withdrawals

### UTX-41: A withdrawal must be **exactly** the full account balance; `0` from a zero-balance registered account is valid
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — Conway constructor names are version-dependent
- **Deviation**: MUST-INHERIT — "exactly the balance" rather than "at most the balance" decides acceptance of every withdrawal
- **Applies to**: Shelley through Conway (Dijkstra changes this — UTX-48)
- **Behaviour**: `withdrawalsThatDoNotDrainAccounts` classifies each withdrawal as
  (a) *missing* — the account address's network id differs from the current network, or the
  credential is not registered; or (b) *incomplete* — the amount differs from the account's
  exact balance. Withdrawing `Coin 0` from a registered account whose balance is `Coin 0` is
  **valid**; withdrawing `Coin 0` from an account with a non-zero balance is *incomplete*.
  Map ordering is irrelevant (a `Map AccountAddress Coin`, so at most one entry per account
  and duplicates are impossible after decoding).
- **Naive-implementation trap**: implementing `amount <= balance`, or rejecting zero-amount
  withdrawals outright.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:213-217`
  ```haskell
  withdrawalsThatDoNotDrainAccounts =
    categorizeWithdrawals
      ( \withdrawalAmount account ->
          withdrawalAmount == fromCompact (account ^. balanceAccountStateL)
      )
  ```
- **Consequence if wrong**: chain divergence.
- **Test vector**: registered account with balance `Coin 0`. Withdrawal `Coin 0` → accept
  (and it contributes 0 to `consumed`). Balance `Coin 10`: withdrawal `Coin 10` → accept;
  `Coin 11` → `ShelleyIncompleteWithdrawals {acct → Mismatch 11 10}`; `Coin 0` →
  `ShelleyIncompleteWithdrawals {acct → Mismatch 0 10}`. Unregistered account, any amount →
  `ShelleyWithdrawalsMissingAccounts`. Those constructor names hold for **Shelley–Babbage**
  (`eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:537`). Conway
  pv 9–10 reports every one of these cases from the CERTS base case as a single
  `WithdrawalsNotInRewardsCERTS (Withdrawals {acct → suppliedAmount})` — no `Mismatch`, so the
  expected balance is not reported (`Conway/Rules/Certs.hs:238-245`). Conway pv 11 splits them
  again into `ConwayIncompleteWithdrawals {acct → Mismatch …}` and
  `ConwayWithdrawalsMissingAccounts`.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:514-540`;
  `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/CertsSpec.hs:100-149`, which
  branches on exactly this version split at `:123-131`.

### UTX-42: Withdrawals are validated and drained **before** the certificates, against the pre-CERTS account state
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — draining before the certificates is what makes withdraw-and-deregister in one transaction valid
- **Applies to**: Shelley through Conway
- **Behaviour**: in Shelley's LEDGER, `testIncompleteAndMissingWithdrawals` runs first, then
  DELEGS receives `certState & certDStateL . accountsL %~ drainAccounts withdrawals`.
  In Conway pv ≤ 10 the same happens inside the CERTS **base case** (the empty-certificate
  case of the right-fold recursion), so it also precedes every certificate. At Conway pv 11
  it moved back up into LEDGER (`hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule`)
  and the failure was split into `ConwayWithdrawalsMissingAccounts` /
  `ConwayIncompleteWithdrawals` instead of the combined `WithdrawalsNotInRewardsCERTS`.
  The two DRep-expiry updates moved with it (UTX-64).
  Consequence: **withdraw-and-then-deregister in the same tx is valid** in every era.
- **Naive-implementation trap**: applying certificates first (then the account is gone and
  the withdrawal becomes "missing"), or draining after the certificates.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:231-250`
  ```haskell
    case certificates of
      Empty ->
        if hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule $ pp ^. ppProtocolVersionL
          then pure certState
          else do
            …
            failOnJust (withdrawalsThatDoNotDrainAccounts withdrawals network accounts) …
            pure $ certState & … & certDStateL . accountsL %~ drainAccounts withdrawals
      gamma :|> txCert -> do
        certState' <- trans @(CERTS era) $ TRC (env, certState, gamma)
        trans @(EraRule "CERT" era) $ TRC (…, certState', txCert)
  ```
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:398-408`.
- **Consequence if wrong**: a very common wallet pattern (withdraw + deregister) breaks →
  chain divergence.
- **Test vector**: Conway tx with `withdrawals = {acct → balance}` and
  `certs = [UnRegDepositTxCert cred deposit]` → **accept**, and the tx must also pass
  `StakeKeyHasNonZeroAccountBalanceDELEG` because the balance was already drained.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/LedgerSpec.hs:134`
  ("Withdraw and unregister staking credential in the same transaction") — a
  `disableInConformanceIt`, so a plain `it` grep misses it and the conformance run skips it.

### UTX-43: Conway ≥ pv 10 additionally requires every key-hash withdrawal account to be delegated to *some* DRep
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the pv 10 gate decides acceptance of every key-credential withdrawal
- **Applies to**: Conway pv 10 and 11 (skipped during the pv 9 "bootstrap phase")
- **Behaviour**: `validateWithdrawalsDelegated` collects the key-hash credentials among the
  withdrawal accounts, and fails with `ConwayWdrlNotDelegatedToDRep` for each one whose
  account state either does not exist or has `dRepDelegationAccountStateL == Nothing`.
  **Script**-credential accounts are exempt. The DRep need not be registered or unexpired —
  only the delegation record must be present. The check uses the **pre-CERTS** account state.
- **Naive-implementation trap**: applying it in pv 9, applying it to script credentials, or
  requiring the DRep to still be registered.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:494-504`
  ```haskell
  validateWithdrawalsDelegated accounts tx =
    let wdrls = unWithdrawals $ tx ^. bodyTxL . withdrawalsTxBodyL
        wdrlsKeyHashes =
          [ kh | (ra, _) <- Map.toList wdrls, Just kh <- [credKeyHash $ ra ^. accountAddressCredentialL] ]
        isNotDRepDelegated keyHash = isNothing $ do
          accountState <- lookupAccountState (KeyHashObj keyHash) accounts
          accountState ^. dRepDelegationAccountStateL
        nonExistentDelegations = filter isNotDRepDelegated wdrlsKeyHashes
     in failureOnNonEmpty nonExistentDelegations ConwayWdrlNotDelegatedToDRep
  ```
  gated by `unless (hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL))` at `:395-396`.
- **Consequence if wrong**: chain divergence at the pv 9→10 boundary.
- **Test vector**: Conway pv 9: withdrawal from a registered, non-DRep-delegated key account →
  accept. Same at pv 10 → `ConwayWdrlNotDelegatedToDRep [kh]`. Script-credential account at
  pv 10 → accept. Delegated to a DRep that has since expired → accept.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/LedgerSpec.hs:79-223`
  — four cases, starting at `:79`, `:107`, `:155` and `:207`, including the expired-DRep one.

---

## F. Certificates

### UTX-44: Certificates are applied in list order via a right-fold, and each one sees the state after all earlier ones
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the effective left-to-right order decides which certificates succeed and what state results
- **Applies to**: all eras
- **Behaviour**: both `delegsTransition` (Shelley) and `conwayCertsTransition` recurse on
  `gamma :|> txCert`: the sub-rule for the prefix runs **first**, so the effective order is
  left-to-right. A registration followed by a de-registration of the same credential in one
  tx therefore both succeed. A duplicate registration in one tx fails the second one with
  `AccountAlreadyRegistered` / `DelegAccountAlreadyRegistered`. In Shelley the certificate
  index used to build the `Ptr` is `length gamma`, i.e. the 0-based position.
- **Naive-implementation trap**: processing certificates as an unordered set, or right-to-left.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Delegs.hs:197-206`
  ```haskell
    case certificates of
      Empty -> pure certState
      gamma :|> txCert -> do
        certState' <- trans @(DELEGS era) $ TRC (env, certState, gamma)
        -- It is impossible to have 65535 number of certificates in a transaction.
        let certIx = CertIx (fromIntegral @Int @Word16 $ length gamma)
            ptr = Ptr (SlotNo32 (fromIntegral @Word64 @Word32 slot64)) txIx certIx
        trans @(EraRule "DELPL" era) $
          TRC (DelplEnv slot epochNo ptr pp chainAccountState, certState', txCert)
  ```
- **Consequence if wrong**: chain divergence.
- **Test vector**: Shelley tx with `[RegTxCert c, DelegStakeTxCert c pool, UnRegTxCert c]` →
  accept, net deposit change 0. Reordered to `[UnRegTxCert c, RegTxCert c]` on an
  unregistered `c` → `StakeKeyNotRegisteredDELEG c` from the first cert.
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/DelegSpec.hs:42-50`,
  `:209`, `:234`, `:303`.

### UTX-45: Conway DELEG — the *deposit* is checked against `ppKeyDeposit` but the *refund* against the **stored** deposit, and both checks have version-gated constructors
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the refund comparison decides acceptance, and the constructor changes at pv 11
- **Applies to**: Conway (constructor change at pv 11)
- **Behaviour**:
  * `ConwayRegCert cred sMayDeposit`: `forM_ sMayDeposit checkDepositAgainstPParams` — the
    **legacy** form `ConwayRegCert c SNothing` (the Shelley-compatible `RegTxCert`) has **no**
    deposit check at all. The account is always registered with `ppKeyDeposit`.
  * `ConwayUnRegCert cred sMayRefund`: the supplied refund is compared with
    `accountState ^. depositAccountStateL` (the *stored* deposit), and the check is **skipped
    entirely** when the account is not registered. Legacy `UnRegTxCert` (`SNothing`) has no
    refund check.
  * Failure constructor: `IncorrectDepositDELEG deposit` at pv ≤ 10, versus
    `DepositIncorrectDELEG (Mismatch supplied expected)` /
    `RefundIncorrectDELEG (Mismatch supplied expected)` at pv 11
    (`hardforkConwayDELEGIncorrectDepositsAndRefunds pv = pvMajor pv > natVersion @10`).
  * Order inside `ConwayUnRegCert`: refund check, then non-zero-balance check, then
    "not registered".
- **Naive-implementation trap**: comparing the refund against `ppKeyDeposit`; or reporting
  `StakeKeyNotRegisteredDELEG` instead of silently skipping the refund check.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:243-274`
  ```haskell
      ConwayUnRegCert stakeCred sMayRefund -> do
        let (mAccountState, newAccounts) = unregisterConwayAccount stakeCred accounts
            checkInvalidRefund = do
              SJust suppliedRefund <- Just sMayRefund
              accountState <- mAccountState
              let expectedRefund = fromCompact $ accountState ^. depositAccountStateL
              guard (suppliedRefund /= expectedRefund)
              …
        failOnJust checkInvalidRefund id
        failOnJust checkStakeKeyHasZeroRewardBalance (injectFailure . StakeKeyHasNonZeroAccountBalanceDELEG)
        case mAccountState of
          Nothing -> do
            failBecause $ injectFailure (StakeKeyNotRegisteredDELEG stakeCred)
  ```
- **Consequence if wrong**: chain divergence, and the `ApplyTxError` CBOR tag differs across pv 11.
- **Test vector**: register `c` while `keyDeposit = 2 000 000`; lower `keyDeposit` to
  `1 000 000`; submit `UnRegDepositTxCert c (Coin 1000000)` → reject with
  `RefundIncorrectDELEG (Mismatch 1000000 2000000)` (pv 11) / `IncorrectDepositDELEG 1000000`
  (pv 10). Submitting `UnRegDepositTxCert unregisteredCred (Coin 999)` → **only**
  `StakeKeyNotRegisteredDELEG`, no refund failure.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/DelegSpec.hs:78-131`.

### UTX-46: The Conway DRep-delegation bug is deliberately preserved below pv 10
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the stale reverse delegation feeds the DRep stake distribution and hence ratification; the bug is load-bearing below pv 10
- **Applies to**: Conway pv 9 (buggy) vs pv 10+ (fixed)
- **Behaviour**: `processDelegationInternal` takes a `preserveIncorrectDelegation` flag set to
  `pvMajor pv < natVersion @10`. When true, re-delegating an existing account to a new DRep
  adds the new reverse delegation **without removing** the old one, so the previous DRep keeps
  a stale delegator in `drepDelegs`. This affects the DRep stake distribution.
  A second pv-9 gate, `hardforkConwayBootstrapPhase`, disables the
  `DelegateeDRepNotRegisteredDELEG` check entirely, so during pv 9 you may delegate to an
  unregistered DRep.
- **Naive-implementation trap**: implementing the correct behaviour for all Conway versions.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs` — the flag is
  passed as `pvMajor pv < natVersion @10` at the two delegation call sites `:290` and `:301`
  (documented at `:325`, "Preserve the buggy behavior where DRep delegations are not updated
  correctly (See #4772)"), and consumed at `:358-368`
  ```haskell
                  -- 2) in the bootstrap phase, in order to preserve the incorrect behavior, where old reverse
                  --   delegation for the prior DRep was wrongfully retained. …
                  --   https://github.com/IntersectMBO/cardano-ledger/issues/4772
                  | isNothing mAccountState || preserveIncorrectDelegation ->
                      certVStateL . vsDRepsL
                        %~ Map.adjust (drepDelegsL %~ Set.insert stakeCred) dRepCred
  ```
  and `:228-229` (`unless (hardforkConwayBootstrapPhase …) $ targetDRep \`Map.member\` dReps ?! …`).
- **Consequence if wrong**: DRep stake distributions diverge → governance outcomes diverge →
  chain divergence.
- **Test vector**: at pv 9, delegate `c` to DRep `d1`, then to `d2`. `d1.drepDelegs` must
  **still contain** `c`. At pv 10, `d1.drepDelegs` must not.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/DelegSpec.hs:311-377`
  ("Redelegate vote"), `:273-295` (unregistered DRep).

### UTX-47: Shelley genesis delegation checks the delegate and VRF hashes against **current and future** delegations, excluding the same genesis key
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the duplicate sets and the future-delegation placement decide acceptance and the genesis-delegate map
- **Applies to**: Shelley through Babbage
- **Behaviour**: `GenesisDelegTxCert gkh vkh vrf` fails with `GenesisKeyNotInMappingDELEG` if
  `gkh ∉ dsGenDelegs`; with `DuplicateGenesisDelegateDELEG` if `vkh` is used by *another*
  genesis key now or in `dsFutureGenDelegs`; with `DuplicateGenesisVRFDELEG` likewise for the
  VRF hash. The new delegation lands in `dsFutureGenDelegs` at
  `slot + stabilityWindow`, **not** in `dsGenDelegs` — it only takes effect via TICK
  (note at `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Tick.hs:216`: "the genesis
  delegates are updated not only on the epoch boundary"). MIR certificates are handled in the
  same rule but are rejected after `firstSlotOfNextEpoch − stabilityWindow`.
- **Naive-implementation trap**: applying the genesis delegation immediately, or checking
  duplicates against `dsGenDelegs` including the key being updated.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:343-370`
  ```haskell
      GenesisDelegTxCert gkh vkh vrf -> do
        sp <- liftSTS $ asks stabilityWindow
        let s' = slot +* Duration sp
            GenDelegs genDelegs = dsGenDelegs ds
        isJust (Map.lookup gkh genDelegs) ?! GenesisKeyNotInMappingDELEG gkh
        let cod = Set.fromList $ Map.elems $ Map.delete gkh genDelegs
        …
        pure $ certState & certDStateL . dsFutureGenDelegsL
            .~ Map.insert (FutureGenDeleg s' gkh) (GenDelegPair vkh vrf) (dsFutureGenDelegs ds)
  ```
  and `:426-445` (`checkSlotNotTooLate`, `slot < tooLate`).
- **Consequence if wrong**: divergence in the genesis-delegation map → block header validation
  diverges.
- **Test vector**: re-delegate genesis key `g` to the **same** delegate key it already uses →
  accept (because `Map.delete gkh` removes it from the duplicate set). Delegate `g1` to the
  delegate key already used by `g2` → `DuplicateGenesisDelegateDELEG`.
- **Existing golden data**: effectively NONE.
  `eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/Rules/Deleg.hs:70-71` is
  `testProperty "properties of the DELEG STS"`, a chain-trace property that never names
  `GenesisKeyNotInMappingDELEG`, `DuplicateGenesisDelegateDELEG` or `DuplicateGenesisVRFDELEG`;
  treat those constructors as untested (UTX-80). The "same delegate key" accept case in the
  vector above is a genuine edge with no coverage at all.

---

## G. Pointer addresses and Byron addresses

### UTX-48: Pointer addresses stop contributing stake in **Conway**, but remain spendable
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — pointer stake feeds the stake distribution, so dropping it in Conway is a ledger-state change
- **Applies to**: Shelley–Babbage (pointer stake tracked) vs Conway onwards (dropped)
- **Behaviour**: `ShelleyInstantStake` has two maps, `sisCredentialStake` and `sisPtrStake`;
  a `StakeRefPtr` output's coin goes into `sisPtrStake` and is resolved at snapshot time via
  `saPtrs` (the `Ptr → Credential` map built by `RegTxCert` in DELEG).
  `ConwayInstantStake` has **only** `cisCredentialStake`; a `StakeRefPtr` output falls into
  the `_other -> ans` branch and contributes **nothing**. The payment credential still works,
  so such UTxOs remain spendable, and `Ptr`s are no longer created (Conway's `ConwayRegCert`
  does not take a `Ptr`).
- **Naive-implementation trap**: keeping the pointer-stake map in Conway, or making pointer
  outputs unspendable.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/State/Stake.hs:134-145`
  ```haskell
      accum ans@(ShelleyInstantStake {sisCredentialStake, sisPtrStake}) out =
        let cc = out ^. compactCoinTxOutL
         in case out ^. addrTxOutL of
              Addr _ _ (StakeRefPtr stakingPtr) -> ans { sisPtrStake = Map.alter … }
  ```
  versus `eras/conway/impl/src/Cardano/Ledger/Conway/State/Stake.hs:113-120`
  ```haskell
      accum ans@(ConwayInstantStake {cisCredentialStake}) out =
        let cc = out ^. compactCoinTxOutL
         in case out ^. addrTxOutL of
              Addr _ _ (StakeRefBase stakingKeyHash) -> ConwayInstantStake { … }
              _other -> ans
  ```
- **Consequence if wrong**: stake distribution diverges → leader schedule and rewards diverge.
- **Test vector**: fund a pointer address whose `Ptr` resolves to a delegated credential. In
  Babbage the pool's stake must include that coin; in Conway it must not. Spending the output
  must succeed in both.
- **Existing golden data**: NONE at the rule level; `libs/ledger-state/src/Cardano/Ledger/State/UTxO.hs:642, 761`.

### UTX-49: `Ptr` construction truncates the slot to `Word32`, and the *lenient* decoder clamps out-of-range pointers to `(0,0,0)`
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a stricter parser cannot decode pointer addresses that are already on chain, so Bean cannot sync
- **Applies to**: Shelley–Babbage
- **Behaviour**: DELEGS builds `Ptr (SlotNo32 (fromIntegral @Word64 @Word32 slot64)) txIx certIx`
  with a silent truncation. Address **decoding** has three regimes:
  * decoder version < 7 (Shelley–Alonzo): pointers decoded with `decodePtrLenient`
    (`Word64` fields normalized via `mkPtrNormalized`, i.e. clamped to `Ptr 0 0 0` if any
    field overflows) **and** trailing garbage after the address is tolerated (the stored
    compact address is cropped to the consumed bytes);
  * decoder version 7–8 (Babbage): no trailing garbage, but pointers still lenient/normalized;
  * decoder version ≥ 9 (Conway+): strict — an out-of-range pointer is a decode **failure**.
  In all versions a decoded pointer address is **re-serialised canonically**
  (`cAddrNormalized = compactAddr addr`), so the stored bytes may differ from the wire bytes.
  These three regimes are keyed on the **CBOR decoder version**, not on the live protocol
  version: `ifDecoderVersionAtLeast (natVersion @7)` / `@9`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:462-469`). The decoder version is
  the `eraProtVerLow` of the codec decoding the block — Babbage 7, Conway 9, Dijkstra 12 —
  and is therefore never 8, 10 or 11. A Conway-era block at pv 11 still decodes with
  version 9.
- **Naive-implementation trap**: rejecting garbage-tailed addresses in Shelley-era blocks, or
  failing on overflowing pointers instead of clamping. Both make historical blocks unreplayable.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:460-475`
  ```haskell
    (addr, cAddr) <-
      ifDecoderVersionAtLeast (natVersion @7)
        ( ifDecoderVersionAtLeast (natVersion @9)
            (fromCborRigorousBothAddr False)
            (fromCborRigorousBothAddr True) )
        fromCborBackwardsBothAddr
    let cAddrNormalized = case addr of
          Addr _ _ (StakeRefPtr _) -> compactAddr addr
          _ -> cAddr
  ```
  and `libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:279-285`
  ```haskell
  mkPtrNormalized slotNo txIx certIx =
    fromMaybe (Ptr (SlotNo32 0) (TxIx 0) (CertIx 0)) $ do
      slotNo32 <- integralToBounded slotNo
      …
  ```
- **Consequence if wrong**: historical blocks fail to decode → the node cannot sync.
- **Test vector**: a Shelley-era TxOut whose address bytes are a valid pointer address
  followed by three junk bytes → must decode (and the stored compact address must be the
  cropped/canonical form). A pointer with `slot = 2^33` → decodes as `Ptr 0 0 0` at decoder
  versions below 9 (Shelley through Babbage codecs), and is a decode **error** at decoder
  version ≥ 9 (Conway and Dijkstra codecs).
- **Existing golden data**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:548-550`
  (backwards-compatible TxOut decoder, "to get rid of bogus pointers from the ledger state in
  Conway").

### UTX-50: Byron outputs and Byron inputs are silently **dropped** from the PlutusV1 script context in Alonzo
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — dropping Byron entries from the PlutusV1 context is what mainnet's Alonzo scripts actually saw
- **Applies to**: Alonzo (PlutusV1); a hard error in Babbage+ (`ByronTxOutInContext`)
- **Behaviour**: `toPlutusTxInfo` for Alonzo/PlutusV1 uses `catMaybes txInsMaybes` and
  `mapMaybe transTxOut`, so a Byron input or output simply disappears from `txInfoInputs` /
  `txInfoOutputs`. Babbage introduced `ByronTxOutInContext` and fails instead. The Alonzo
  behaviour is preserved deliberately.
- **Naive-implementation trap**: raising a translation error in Alonzo → scripts that
  succeeded on mainnet would now fail.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:150-154`
  ```haskell
          txInfo =
            PV1.TxInfo
              { -- A mistake was made in Alonzo of filtering out Byron addresses, so we need to
                -- preserve this behavior by only retaining the Just case:
                PV1.txInfoInputs = catMaybes txInsMaybes
              , PV1.txInfoOutputs = mapMaybe transTxOut $ F.toList (txBody ^. outputsTxBodyL)
  ```
- **Consequence if wrong**: chain divergence on Alonzo replay.
- **Test vector**: Alonzo tx spending one script input and one Byron input, with a PlutusV1
  script that asserts `length txInfoInputs == 2` → the script must **fail** (it sees 1 input).
  Same tx in Babbage → `CollectErrors [BadTranslation (ByronTxOutInContext …)]`.
- **Existing golden data**: `eras/alonzo/impl/test/Test/Cardano/Ledger/Alonzo/Imp/TxInfoSpec.hs:25-55`;
  `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:117-129`.

### UTX-51: Conway pv 9 omits the deposit from `RegDepositTxCert`/`UnRegDepositTxCert` in the script context
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the cited ImpTests are PlutusV1/V2 translation tests, not the pv-9 omission
- **Deviation**: MUST-INHERIT — the pv 9 omission was exercised on mainnet and decides PlutusV3 script results there
- **Applies to**: Conway pv 9 only
- **Behaviour**: a pattern-synonym overlap bug in pv 9 caused the deposit to be dropped when
  translating the deposit-carrying registration/deregistration certificates to
  `PV3.TxCert…Staking … Nothing`. The behaviour is now explicitly reproduced for pv 9 and can
  never be removed.
- **Naive-implementation trap**: always including the deposit.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:581-586`
  ```haskell
  -- | In protocol version 9, a bug in `RegTxCert` and `UnRegTxCert` pattern definitions was causing
  -- the deposit in `RegDepositTxCert` and `UnRegDepositTxCert` to be omitted.  We need to keep this
  -- behavior for version 9, so, now that the bug in the patterns has been fixed, we are explicitly
  -- omitting the deposit in these cases. It has been confirmed that this buggy behavior for protocol
  -- version 9 has been exercised on Mainnet, therefore this conditional translation can never be
  -- removed for Conway era (#4863)
  ```
- **Consequence if wrong**: Plutus script results differ → chain divergence.
- **Test vector**: Conway pv 9 tx with `RegDepositTxCert c (Coin 2000000)` and a PlutusV3
  script inspecting `txInfoTxCerts` → the deposit field must be `Nothing`. Same at pv 10 →
  `Just 2000000`.
- **Existing golden data**: NONE that asserts the pv-9 `Nothing`.
  `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxosSpec.hs:256-291` is
  `describe "Certificates" / "Translated"` over `RegDepositTxCert` and `UnRegDepositTxCert` in
  **PlutusV1 and V2** contexts; it never inspects the V3 deposit field and never pins pv 9.
  `eras/conway/impl/golden/translations.cbor` *may* contain pv-9 instances — the generator
  picks `version <- choose (eraProtVerLow, eraProtVerHigh)`, i.e. 9..11 at random
  (`eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Translation/TranslatableGen.hs:84`) —
  so decode the committed file and check before relying on it as a golden.

---

## H. Dijkstra (pv 12) — every confirmed change relative to Conway

### UTX-52: Dijkstra introduces **sub-transactions**; LEDGER runs SUBLEDGERS first, then ENTITIES, GOV, UTXOW
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — ENTITIES wraps Conway's CERTS; only DELEGS is `VoidEraRule` in Dijkstra
- **Deviation**: MUST-INHERIT — the rule order and the five-field `UtxoEnv` decide every Dijkstra verdict
- **Applies to**: Dijkstra
- **Behaviour**: the top-level tx body has a `subTransactions` field (an `OMap` of
  `Tx SubTx era`). `dijkstraLedgerTransition` (a) captures `originalUtxo` and
  `originalAccounts` **before** anything is applied, (b) runs `SUBLEDGERS` over all
  sub-transactions, (c) if phase-2 valid, runs `validateTreasuryValue`,
  `validateAllRefScriptSize`, then `ENTITIES` and `GOV`, (d) runs `UTXOW` with a
  **five-field** `UtxoEnv` carrying
  `(slot, pp, pStateAfterSubLedgers, originalCertState, originalUtxo)`.
  A whole family of new rules exists: SUBLEDGER(S), SUBUTXO, SUBUTXOW, SUBCERT(S),
  SUBDELEG, SUBENTITIES, SUBGOV, SUBGOVCERT, SUBPOOL, plus top-level ENTITIES.
  **ENTITIES does not replace CERTS — it wraps it.** `ENTITIES` validates and applies the
  withdrawals, then invokes `trans @(EraRule "CERTS" era)`
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:296`), then validates and
  applies the direct deposits (`:300-303`); it additionally owns the account-balance
  intervals. Of the Conway rule names, only `DELEGS` is void
  (`EraRule "DELEGS" DijkstraEra = VoidEraRule`,
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Era.hs:106`): `CERTS` is
  `Conway.CERTS DijkstraEra` (`:236`), `DELEG` is `Conway.DELEG DijkstraEra` (`:246`), and
  only `CERT` is Dijkstra's own (`:244`).
- **Naive-implementation trap**: modelling Dijkstra as "Conway plus a few checks".
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:396-482`
  ```haskell
    let originalUtxo = utxosUtxo (ledgerState ^. lsUTxOStateL)
        subStAnnTxs = subTransactionsStAnnTx stAnnTx
        originalAccounts = lsCertState ledgerState ^. certDStateL . accountsL
    LedgerState utxoStateAfterSubLedgers certStateAfterSubLedgers <-
      trans @(EraRule "SUBLEDGERS" era) $ …
    …
    utxoStateFinal <-
      trans @(EraRule "UTXOW" era) $
        TRC ( UtxoEnv slot pp (certStateAfterSubLedgers ^. certPStateL) (lsCertState ledgerState) originalUtxo, … )
  ```
- **Consequence if wrong**: total divergence.
- **Test vector**: a batch where the top-level tx spends an output produced by one of its own
  sub-transactions → reject with `BadInputsUTxO` **twice**, once from each of the two input
  checks at `Dijkstra/Rules/Utxo.hs:389` and `:392` (UTX-53).
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/LedgerSpec.hs:23-83`
  (the double-failure case is at `:25-45`).

### UTX-53: Dijkstra checks inputs against the UTxO **twice** — original and current
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a single input-existence check permits a double spend inside a batch
- **Applies to**: Dijkstra
- **Behaviour**: `validateBadInputsUTxO originalUtxo allInputs` (spend ∪ collateral ∪
  reference must exist in the *pre-batch* UTxO) **and**
  `validateBadInputsUTxO (utxosUtxo utxos) inputs` (the spend inputs must still be
  unconsumed after the sub-transactions ran) — the latter prevents double-spends between a
  sub-tx and the top-level tx and prevents spending sub-tx outputs. SUBUTXO repeats the same
  pair of checks for every sub-transaction (UTX-68).
- **Naive-implementation trap**: a single input-existence check.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:388-392`
  ```haskell
    {- SpendInputsOf txTop ∪ RefInputsOf txTop ∪ CollInputsOf txTop ⊆ dom(utxo₀) -}
    runTest $ Shelley.validateBadInputsUTxO originalUtxo allInputs

    {- SpendInputsOf txTop ⊆ dom(utxo_s) — prevents double-spend with subtxs -}
    runTest $ Shelley.validateBadInputsUTxO (utxosUtxo utxos) inputs
  ```
- **Consequence if wrong**: double-spend inside a batch.
- **Test vector**: top-level tx and a sub-tx that both spend `i` → `BadInputsUTxO {i}` reported
  twice (once per check).
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/LedgerSpec.hs:25-71`.
  Corrected 2026-09-03: the sub-to-sub case **is** tested there, and it asserts
  `SubBadInputsUTxO`, not `BadInputsUTxO`. SUBUTXO has its own failure type
  `DijkstraSubUtxoPredFailure` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:71-73`)
  with `Sub`-prefixed constructors and its own CBOR tag numbering. An implementation that
  reuses the top-level constructors reports the wrong failure for every sub-transaction..

### UTX-54: Dijkstra value conservation is **batch-wide**, plus a second "legacy mode" top-level check
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — legacy mode keys on the scripts needed by the top-level transaction
- **Deviation**: MUST-INHERIT — both conservation equations, and what switches legacy mode on, decide acceptance
- **Applies to**: Dijkstra
- **Behaviour**: `consumed`/`produced` aggregate the top-level body **and every
  sub-transaction body**; fee and certificate deposits are counted **once per batch** (over
  the concatenated cert list, so a pool registered by a sub-tx and re-registered by the top
  tx is charged once). Additionally, when *legacy mode* is on, the top-level tx alone
  (with `subTransactions` cleared) must also balance, reported as
  `ValueNotConservedInLegacyMode`. Legacy mode is set by
  `dsattPlutusLegacyMode = not $ Set.null $ Set.filter (<= PlutusV3) languagesUsed`
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:153`), where `languagesUsed` (`:146-147`)
  comes from `plutusScriptsUsed` =
  `resolveNeededPlutusScriptsWithPurpose protVer scriptsProvided scriptsNeeded` with
  `scriptsNeeded = getScriptsNeeded utxo txBody` for the **top-level body only** (`:123-125`).
  `getDijkstraScriptsNeeded` is Conway's needs of that body plus its guards
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:187-197`) and does not descend into
  sub-transactions; sub-transactions compute their own `dsastPlutusLanguagesUsed`
  (`Dijkstra.hs:198-199`) and nothing folds those back into the top-level flag. So **legacy
  mode is set iff a Plutus script of version ≤ V3 is needed by the top-level transaction**;
  a script needed only by a sub-transaction does not set it. Since `eraMaxLanguage = PlutusV3`
  at this revision (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:469`, UTX-67),
  that currently means *any* Plutus script needed by the top-level tx.
  Refunds no longer need the ledger state:
  `dijkstraConsumed pp = getConsumedValue pp (const Nothing)`.
- **Naive-implementation trap**: one conservation equation; or keying legacy mode off the
  presence of a Plutus script anywhere in the batch rather than off the scripts *needed by
  the top-level transaction*.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:411-423`
  ```haskell
    {- legacyMode ≡ true → consumedLegacy ≡ producedLegacy -}
    -- The `PState` has to be the one with all the sub-transactions already applied,
    -- because if a sub-transaction registered a pool, then the top-transaction
    -- must not add to the `produced` value if it registers the same pool,
    -- since it will count as a re-registration.
    when (stAnnTx ^. plutusLegacyModeStAnnTxG) $
      runTest $
        first (fmap ValueNotConservedInLegacyMode) $
          validateValueNotConservedUTxO pp originalUtxo postSubsPState (txBody & subTransactionsTxBodyL .~ mempty)
  ```
  and `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:153`,
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:70-127`.
- **Consequence if wrong**: chain divergence.
- **Test vector**: a batch balanced overall but *not* at the top level. (a) No Plutus script
  at all → **accept**. (b) A PlutusV3 script needed **only by a sub-transaction** →
  **accept** (normal mode — this is the discriminating case). (c) The same V3 script needed by
  the **top-level** tx → reject with
  `ValueNotConservedInLegacyMode (Mismatch topConsumed topProduced)`. Dijkstra is still in
  flux: re-verify against the tree before cutting these vectors.
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs:235-390`
  (an eight-case matrix of balanced/unbalanced × normal/legacy); it enables legacy mode by
  adding a PlutusV3-locked input to the **top-level** tx (`:264-266`), never to a sub-tx.

### UTX-55: Dijkstra relaxes withdrawals from "drain exactly" to "≤ balance" (except in legacy mode), and adds a batch-wide cap
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the relaxed bound, the per-account batch cap and the moved network check each decide acceptance
- **Applies to**: Dijkstra
- **Behaviour**:
  * ENTITIES: in **normal** mode uses `withdrawalsThatExceedAccountBalance` (`amount <= balance`),
    failing with `ExceededBalancesInWithdrawals`; in **legacy** mode uses
    `withdrawalsThatDoNotDrainAccounts` (`amount == balance`), failing with
    `IncompleteWithdrawals`. Missing accounts (unregistered or wrong network) always give
    `MissingAccountsInWithdrawals`.
  * The account is updated with `applyWithdrawals` (subtract) instead of `drainAccounts`
    (zero).
  * UTXO adds `validateBatchWithdrawals`: for each account the **sum** of the withdrawals
    across the top tx and all sub-txs must not exceed the *original* balance, failing with
    `WithdrawalsExceedAccountBalance`. Unregistered accounts count as balance 0.
  * `WrongNetworkWithdrawal` moved **out of UTXO** into ENTITIES, renamed
    `WrongNetworkInWithdrawals` (the Conway→Dijkstra translation function `error`s on the
    UTXO constructor).
- **Naive-implementation trap**: keeping the exact-drain rule, or checking only per-tx totals.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:336-354`
  ```haskell
  validateWithdrawals legacyMode network withdrawals accounts = do
    missingWithdrawals <-
      if legacyMode
        then do … failOnNonEmptyMap incompleteWithdrawals IncompleteWithdrawals; pure missingWithdrawals
        else do
          let (missingWithdrawals, exceededWithdrawals) =
                case withdrawalsThatExceedAccountBalance withdrawals network accounts of …
          failOnNonEmptyMap exceededWithdrawals ExceededBalancesInWithdrawals
          pure missingWithdrawals
    failOnNonEmptyMap missingWithdrawals $ MissingAccountsInWithdrawals . Withdrawals . NEM.toMap
  ```
  and `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:273-294`, `:610`.
- **Consequence if wrong**: chain divergence.
- **Test vector**: account balance 10. Normal mode, withdrawal 4 → accept, balance becomes 6.
  Legacy mode, withdrawal 4 → `IncompleteWithdrawals {acct → Mismatch 4 10}`.
  Batch with top-tx withdrawal 6 and sub-tx withdrawal 6 from the same account →
  `WithdrawalsExceedAccountBalance {acct → Mismatch 12 10}`.
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/EntitiesSpec.hs:116-190`.

### UTX-56: Dijkstra certificate refunds come from the **certificate**, not the ledger state
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the refund the certificate states enters the batch's conservation equation
- **Applies to**: Dijkstra
- **Behaviour**: `dijkstraTotalRefundsTxCerts` is a plain fold summing the `Coin` written in
  `UnRegDepositTxCert _ deposit` and `UnRegDRepTxCert _ deposit`. There is no
  `lookupDeposit`, and — unlike `shelleyTotalRefundsTxCerts` — **no** special handling for
  register-then-unregister within one tx. The legacy no-deposit certificate forms are gone:
  Dijkstra's `lookupRegStakeTxCert`/`lookupUnRegStakeTxCert` match only the deposit-carrying
  constructors. Deposits are still `conwayTotalDepositsTxCerts` (charging `ppKeyDeposit`).
- **Naive-implementation trap**: reusing the Conway refund logic.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxCert.hs:260-271`
  ```haskell
  -- | Unlike previous eras, we no longer need to lookup refunds from the ledger state, since all of
  -- the certificates specify the actual refund and ledger rules will validate that they are accurate.
  dijkstraTotalRefundsTxCerts = foldMap' $ \case
    UnRegDepositTxCert _ deposit -> deposit
    UnRegDRepTxCert _ deposit -> deposit
    _ -> zero
  ```
- **Consequence if wrong**: chain divergence.
- **Test vector**: Dijkstra tx `[RegDepositTxCert c d, UnRegDepositTxCert c d]` where
  `d == ppKeyDeposit` → deposits `d`, refunds `d`, net 0. With a stale `d' ≠ ppKeyDeposit`
  in the unreg cert → `RefundIncorrectDELEG` from the (Conway-shared) DELEG rule *and* the
  conservation equation uses `d'`.
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/CertSpec.hs:22-53`
  — **both tests are `xit` (pending)** (`:22` "Subtransaction consumes correct refund after
  keyDeposit is changed", `:53` "Multiple subtransactions cannot get the same refund"), so
  this is currently untested (UTX-84).

### UTX-57: Dijkstra — other confirmed rule changes relative to Conway
- **Severity**: VALIDITY (each), CONSENSUS-CRITICAL collectively
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — each numbered item is an acceptance or ledger-state change in Dijkstra
- **Applies to**: Dijkstra
- **Behaviour**: each item below verified in the source —
  1. `PtrPresentInCollateralReturn` — a collateral return output at a pointer address is a
     new predicate failure (`Rules/Utxo.hs:250-261`). It is raised with `failOnJustStatic`
     (`:261`), i.e. **skipped on mempool re-application** (UTX-05).
  2. `disjointRefInputs` is **not** called — reference inputs may overlap spend inputs again.
     Covered by UTX-22; do not write a second vector for it.
  3. `TooManyCollateralInputs` **is** checked (`Rules/Utxo.hs:454`). Covered by UTX-17.
  4. Collateral validation triggers when **any** tx in the batch has redeemers
     (`Rules/Utxo.hs:308-316`). Covered by UTX-18.
  5. `FeeTooSmallUTxO` is a standalone check against `originalUtxo`, no longer bundled in
     `feesOK` (`Rules/Utxo.hs:395`).
  6. New body fields validated in ENTITIES: `directDeposits`
     (`WrongNetworkInDirectDeposits`, `MissingAccountsInDirectDeposits`, applied *after* the
     certificates), `accountBalanceIntervals` and `startingAccountBalanceIntervals`
     (`WrongNetworkIn…`, `MissingAccountsIn…`, `BalancesOutside…`). Interval bounds are
     **lower-inclusive, upper-exclusive**, with an `AccountBalanceExact` variant
     (`Rules/Entities.hs:398-403`).
  7. UTXOW: missing/extraneous scripts are computed **aggregated across the batch**, while
     phase-1 native-script validation, datum checks, redeemer indexing and the script
     integrity hash stay **per level**; all UTxO lookups use `originalUtxo`
     (`Rules/Utxow.hs:244-306`).
  8. New UTXOW failures: `MissingRequiredGuards` (a guard required by any level must appear
     in the top-level `guards` set) and `MalformedGuardDatums`
     (`Rules/Utxow.hs:308-317`). The two differ in staticness:
     `MissingRequiredGuards` is `runTestOnSignal` (`:314`) and so is **skipped** on mempool
     re-application, while `MalformedGuardDatums` is `runTest` (`:317`) and is re-run.
- **Naive-implementation trap**: assuming Dijkstra = Conway pv 12.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:256-261`
  ```haskell
  validateNoPtrInCollateralReturn txBody = do
    let hasCollateralTxOut = do
          SJust collateralReturn <- pure $ txBody ^. collateralReturnTxBodyL
          Addr _ _ (StakeRefPtr {}) <- pure $ collateralReturn ^. addrTxOutL
          Just collateralReturn
    failOnJustStatic hasCollateralTxOut (injectFailure . PtrPresentInCollateralReturn)
  ```
  and `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:398-403`
  ```haskell
  accountBalanceIntervalContains bal = \case
    AccountBalanceLowerBound (Inclusive lo) -> lo <= bal
    AccountBalanceUpperBound (Exclusive hi) -> bal < hi
    AccountBalanceBothBounds (Inclusive lo) (Exclusive hi) -> lo <= bal && bal < hi
    AccountBalanceExact n -> bal == n
  ```
- **Consequence if wrong**: chain divergence in Dijkstra.
- **Test vector**: for (6), an `AccountBalanceUpperBound (Exclusive 10)` with balance exactly
  10 → reject with `BalancesOutsideAccountBalanceIntervals`; balance 9 → accept.
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs:49-63`,
  `.../Imp/EntitiesSpec.hs:192-332` (the interval boundary case is `:287`, "Interval bounds are
  checked at their boundaries"), `.../Imp/UtxowSpec.hs:47-213`.

---

## I. Smaller but sharp-edged items

### UTX-58: Folded into UTX-14
- **Severity**: FOLDED
- **Verified**: FOLDED by review 2026-09-03 — merged into UTX-14; nothing in it was wrong
- **Deviation**: n/a — folded
- **Applies to**: n/a — see UTX-14
- **Behaviour**: this finding described the `OutputBootAddrAttrsTooBig → OutputTooBigUTxO`
  remap as an Allegra/Mary translation quirk; it is in fact the live reporting path for
  **every era after Shelley**, including Alonzo+ with the `(0, 0, txOut)` triple, and is now
  stated in full under **UTX-14** (behaviour, injection chain, CBOR tags, per-era vector).
- **Naive-implementation trap**: see UTX-14.
- **Evidence**: see UTX-14 (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:394`).
- **Consequence if wrong**: see UTX-14.
- **Test vector**: see UTX-14 — do not cut a second, Allegra/Mary-only vector for this.
- **Existing golden data**: NONE (UTX-71).

### UTX-59: The UTXO rule's assertions are compiled out by default and must **not** be treated as validation
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the assertions never run in a production node, so Bean may keep them as internal invariants provided one never becomes a rejection
- **Applies to**: all eras
- **Behaviour**: `globalAssertionPolicy` is `AssertionsOff` unless the `STS_ASSERT` CPP flag is
  set. The UTXO rule declares four assertions ("Deposit pot must not be negative",
  "UTxO must increase fee pot", "Should preserve value in the UTxO state",
  `validSizeComputationCheck`) which never run in a production node. They are useful as
  **self-checks** for a reimplementation, not as validation rules.
- **Naive-implementation trap**: turning an assertion into a predicate failure (which would
  reject blocks the Haskell node accepts) — or, conversely, assuming the ledger enforces
  "fees never decrease".
- **Evidence**: `libs/small-steps/src/Control/State/Transition/Extended.hs:624-630`
  ```haskell
  globalAssertionPolicy :: AssertionPolicy
  #ifdef STS_ASSERT
  globalAssertionPolicy = AssertionsAll
  #else
  globalAssertionPolicy = AssertionsOff
  #endif
  ```
  and `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:321-341`.
- **Consequence if wrong**: spurious block rejections, or an assertion-violation exception
  (Haskell `throw`s `AssertionException`, it is not a predicate failure).
- **Test vector**: N/A — build the Java implementation with these as debug-only invariants.
- **Existing golden data**: NONE

### UTX-60: `LEDGERS`/`LEDGER` order — UTXOW receives the certificate state from **before** the certificates were applied
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — passing the post-certificate state to UTXO makes every deregistration refund evaluate to zero
- **Applies to**: Shelley through Dijkstra
- **Behaviour**: in every era the certificate rule runs **first** and UTXOW is then given the
  **original** `certState` in its `UtxoEnv`, deliberately, so that
  `validateValueNotConservedUTxO` and `updateUTxOStateDeposits` can still see the accounts
  that the certificates de-registered (and so compute their refunds). The returned
  `LedgerState` pairs the *new* UTxO state with the *new* cert state.
- **Naive-implementation trap**: passing the post-certificate state to the UTXO rule. Every
  de-registration refund then evaluates to zero → `ValueNotConservedUTxO`.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:444-456`
  ```haskell
    utxoState'' <-
      trans @(EraRule "UTXOW" era) $
        TRC
          -- Pass to UTXOW the unmodified CertState in its Environment,
          -- so it can process refunds of deposits for deregistering
          -- stake credentials and DReps. The modified CertState
          -- (certStateAfterCERTS) has these already removed from its
          -- AccountState.
          ( Shelley.UtxoEnv @era slot pp certState
          , utxoState'
          , stAnnTx )
  ```
  and `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledger.hs:339-354`.
- **Consequence if wrong**: every deregistration transaction fails → total divergence.
- **Test vector**: Conway tx deregistering `c` (stored deposit 2 000 000) whose outputs
  include that refund. Must be accepted; the deposit pot must decrease by 2 000 000.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxoSpec.hs:46`
  ("Reg/UnReg collect and refund correct amounts").

---

## J. Notable coverage gaps in the Haskell test suite (things you must generate yourself)

A repo-wide grep found **no test outside `src/`** asserting any of:
`OutsideValidityIntervalUTxO`, `MaxTxSizeUTxO`, `TooManyCollateralInputs`,
`CollateralContainsNonADA`, `NoCollateralInputs`, `WrongNetworkWithdrawal`, `OutsideForecast`,
`ScriptsNotPaidUTxO`, `OutputBootAddrAttrsTooBig`.
`OutputTooBigUTxO` is covered only in the legacy Mary examples
(`eras/shelley-ma/test-suite/test/Test/Cardano/Ledger/Mary/Examples/MultiAssets.hs:653-658`).
The constrained-generator UTXO/UTXOW/UTXOS properties are **disabled**: `utxoTests`
(`libs/cardano-ledger-test/src/Test/Cardano/Ledger/STS.hs:417-422`) does enable
`prop_UTXOW` (`:421`) and `prop_UTXOS` (`:422`), but its only call site is the commented-out
`-- utxoTests` at `:399`, and `prop_UTXO` is separately commented at `:420` — so none of the
three run. The Dijkstra CERT deposit/refund specs are `xit`-pending
(`eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/CertSpec.hs:22`, `:53`).
Each individually uncovered predicate failure is written up as its own finding in
**section L (UTX-71 .. UTX-85)**, ranked by how likely a reimplementation is to get the
behaviour wrong.

Ground-truth sources that *do* exist and are worth wiring into a differential harness:
* per-era golden transactions: `eras/{shelley,allegra,mary,alonzo,babbage,conway,dijkstra}/impl/golden/tx.cbor`
* Plutus-context translation goldens: `eras/{alonzo,babbage,conway,dijkstra}/impl/golden/translations.cbor`
* CDDL: `eras/*/impl/cddl/data/*.cddl`
* real mainnet tx + ledger state: `libs/cardano-ledger-test/bench/resources/{0,1}_tx.cbor`,
  `{0,1}_ledgerstate.cbor`
* the conformance package `libs/cardano-ledger-conformance` (agda spec cross-check)

---

## K. Behaviours the catalogue did not state (added by the review of 2026-09-03)

### UTX-61: Native-script validation is **static** in Alonzo and **non-static** from Babbage
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — staticness decides only what is re-checked on mempool re-application; block application runs the full policy either way
- **Applies to**: Alonzo (pv 5–6) vs Babbage onwards
- **Behaviour**: Alonzo's UTXOW runs `Shelley.validateFailedNativeScripts` under
  `runTestOnSignal` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:338`), whereas
  Babbage and later run `validateFailedBabbageScripts` under a plain `runTest`
  (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:364`). Because mempool
  re-application skips every `lblStatic` check (UTX-05), **Alonzo does not re-validate
  timelocks on re-application and Babbage+ does**. The predicate itself also differs across
  that boundary (UTX-35), so the two changes land together.
- **Naive-implementation trap**: giving native-script validation one staticness for all eras.
  A tx whose `RequireTimeExpire` window closes between validation and re-application is
  rejected on re-application from Babbage on, and silently kept in Alonzo.
- **Evidence**: the two call sites above, plus
  `libs/cardano-ledger-core/src/Cardano/Ledger/Rules/ValidationMode.hs:100-104` (the
  `lblStatic` label attached by `runTestOnSignal`) and
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs:313-323`
  (`ValidateSuchThat (notElem lblStatic)`).
- **Consequence if wrong**: mempool divergence at a slot boundary — a tx accepted into one
  node's mempool and dropped by another. Not chain divergence: block application uses the
  full policy.
- **Test vector**: tx witnessed by a `RequireAllOf [RequireTimeExpire s]` native script.
  Validate at slot `< s`, then re-apply at slot `>= s`. Alonzo → accept; Babbage, Conway and
  Dijkstra → `ScriptWitnessNotValidatingUTXOW`.
- **Existing golden data**: NONE.

### UTX-62: Dijkstra's own checks are split between static and non-static
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — Dijkstra's static/non-static split governs mempool re-application only, never a block's verdict
- **Applies to**: Dijkstra
- **Behaviour**: in Dijkstra's UTXO the static (`runTestOnSignal` / `failOnJustStatic`, hence
  skipped on mempool re-application) checks are `PtrPresentInCollateralReturn`
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:261`), `InputSetEmptyUTxO`
  (`:383`), `OutputBootAddrAttrsTooBig` (`:434`), `WrongNetwork` (`:439`),
  `WrongNetworkInTxBody` (`:442`) and `MaxTxSizeUTxO` (`:448`); in UTXOW they are
  `validateVerifiedWits` (`Rules/Utxow.hs:290`), `validateMetadata` (`:297`),
  `validateScriptsWellFormed` (`:301`) and `MissingRequiredGuards` (`:314`).
  `MalformedGuardDatums` (`:317`) and both `BadInputsUTxO` checks (`Rules/Utxo.hs:389`, `:392`)
  are **non**-static. Note `InputSetEmptyUTxO` became static here — Shelley runs the same
  helper under `runTest` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:380`).
- **Naive-implementation trap**: carrying the Conway staticness table into Dijkstra, or
  assuming the two new guard failures share a policy — they do not.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:261,383,434,439,442,448`
  and `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs:290,297,301,314,317`; the
  mechanism is UTX-05. All seven of the following re-verified 2026-09-07 — the contrast at
  `Utxow.hs:314` vs `:317` is the whole finding, and it is one word:
  ```haskell
  Utxo.hs:261    failOnJustStatic hasCollateralTxOut (injectFailure . PtrPresentInCollateralReturn)
  Utxo.hs:383    runTestOnSignal $ Shelley.validateInputSetEmptyUTxO txBody
  Utxo.hs:434    runTestOnSignal $ Shelley.validateOutputBootAddrAttrsTooBig allOutputs
  Utxo.hs:448    runTestOnSignal $ Shelley.validateMaxTxSizeUTxO pp tx
  Utxow.hs:290   runTestOnSignal $ Shelley.validateVerifiedWits tx
  Utxow.hs:314   runTestOnSignal $ failureOnNonEmptySet missingGuards MissingRequiredGuards
  Utxow.hs:317   runTest $ validateGuardDatums scriptsProvided txBody
  ```
  and `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:380` for the Shelley
  `runTest` that `InputSetEmptyUTxO` was promoted away from.
- **Consequence if wrong**: mempool divergence only, but across a set of checks large enough
  to be visible in any re-application test.
- **Test vector**: build a batch that fails only `MissingRequiredGuards`, validate it against
  a state where it passes, then re-apply → accept. The same construction for
  `MalformedGuardDatums` → still rejected on re-application.
- **Existing golden data**: NONE for the re-application behaviour.

### UTX-63: `whenFailureFree` is also used outside UTXOS — the Conway/Dijkstra MEMPOOL rule uses it
- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-03, added from review gap analysis; deviation re-graded to CLIENT-CONTRACT 2026-09-07 by the consistency sweep
- **Deviation**: CLIENT-CONTRACT — `MEMPOOL` is not part of block application, so the duplicate is refused either way and no block contains anything different; but `ApplyTxError ConwayEra` is the `MEMPOOL` rule's own failure list (`internalApplyTxWithValidation = defaultApplyTxWithValidation @"MEMPOOL"`, `Cardano/Ledger/Conway.hs:57`), so skipping or not skipping `LEDGER` is exactly the difference between the one-failure and the many-failure `SubmitFail` a submitter receives.
- **Applies to**: Conway onwards (mempool path only)
- **Behaviour**: `whenFailureFreeDefault ledgerState` wraps the remainder of the MEMPOOL rule
  in Conway (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Mempool.hs:126`) and Dijkstra
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Mempool.hs:206`). Both first raise a
  duplicate-transaction failure when any input is still unspent — `ConwayMempoolFailure "All
  inputs are spent…"` in Conway, `AllInputsAreSpent` in Dijkstra — and then skip the rest
  (in Dijkstra, the whole LEDGER sub-rule) rather than piling further failures onto a
  transaction that has probably already been included.
- **Naive-implementation trap**: assuming the `IfFailureFree` construct only ever gates Plutus
  evaluation inside UTXOS (UTX-01), and therefore reporting a full LEDGER failure list for a
  duplicate transaction where Haskell reports one mempool failure.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Mempool.hs:198-207`
  ```haskell
    notAllSpent
      ?! AllInputsAreSpent

    -- Continue with LEDGER rules if the transaction is not a duplicate,
    whenFailureFreeDefault ledgerState $ do
      trans @(EraRule "LEDGER" era) $ TRC trc
  ```
- **Consequence if wrong**: differing mempool failure sets; no chain effect (MEMPOOL is not
  part of block application).
- **Test vector**: submit a transaction, then submit it again unchanged. Expect exactly the
  duplicate failure, with **no** LEDGER-level failures appended.
- **Existing golden data**: NONE identified at the rule level.

### UTX-64: Conway pv 11 moves the **DRep expiry updates** out of CERTS along with the withdrawals
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — DRep expiries decide ratification, and running them after the certificates shifts them by one transaction
- **Applies to**: Conway pv ≤ 10 vs Conway pv 11
- **Behaviour**: `updateDormantDRepExpiries` and `updateVotingDRepExpiries` are applied to the
  `certState` **before** the certificates run. At pv ≤ 10 that happens in the CERTS base case,
  next to the withdrawal drain (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:246-250`);
  at pv 11 the same two updates happen in LEDGER, inside the
  `hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule` branch
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:398-407`). The gate is the same
  one that moves the withdrawals (UTX-42), so the two must be ported together.
- **Naive-implementation trap**: porting only the withdrawal move at pv 11 and leaving the
  expiry updates in the certificate rule. The updates then run *after* the certificates of the
  transaction instead of before them, so a DRep registered or voting in this very transaction
  sees a different expiry — off by one transaction.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:398-407`
  ```haskell
          certState' <-
            if hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule $ pp ^. ppProtocolVersionL
              then do
                let withdrawals = tx ^. bodyTxL . withdrawalsTxBodyL
                Shelley.testIncompleteAndMissingWithdrawals (certState ^. certDStateL . accountsL) withdrawals
                pure $
                  certState
                    & updateDormantDRepExpiries tx curEpochNo
                    & updateVotingDRepExpiries tx curEpochNo (pp ^. ppDRepActivityL)
                    & certDStateL . accountsL %~ drainAccounts withdrawals
              else pure certState
  ```
- **Consequence if wrong**: DRep expiries — and therefore DRep activity, ratification and
  governance outcomes — diverge at the pv 10 → 11 boundary.
- **Test vector**: at pv 10 and again at pv 11, submit one transaction that both casts a DRep
  vote and registers a new DRep. Compare `drepExpiry` for both DReps after application; the
  two versions must agree, which they only do if the updates run before CERTS in both.
- **Existing golden data**: NONE that isolates the move; the withdrawal half is covered by
  `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/CertsSpec.hs:100-149`.

### UTX-65: The three address-decoding regimes key on the **CBOR decoder version**, not the live protocol version
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — keying the decoder regime on the live protocol version instead of the era constant flips strictness mid-era
- **Applies to**: all eras (address decoding)
- **Behaviour**: `fromCborBothAddr` selects its regime with
  `ifDecoderVersionAtLeast (natVersion @7)` and `@9`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:462-469`). That version is the
  **decoder's** version — the `eraProtVerLow` of the codec decoding the bytes, i.e. Shelley 2,
  Allegra 3, Mary 4, Alonzo 5, Babbage 7, Conway 9, Dijkstra 12 — and is therefore never 6, 8,
  10 or 11. A Conway-era block running at protocol version 10 or 11 still decodes its
  addresses with decoder version 9.
- **Naive-implementation trap**: switching decoder behaviour on the *current* protocol major
  (`pvMajor pp`). Inside Conway that is 9, 10 or 11 and inside Babbage 7 or 8, so a
  pv-keyed implementation happens to agree — until someone writes the boundary the other way
  round and a pv-8 Babbage block is decoded with Conway's strict rules.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:459-469`
  ```haskell
  fromCborBothAddr = do
    (addr, cAddr) <-
      ifDecoderVersionAtLeast
        (natVersion @7)
        ( ifDecoderVersionAtLeast
            (natVersion @9)
            (fromCborRigorousBothAddr False)
            (fromCborRigorousBothAddr True)
        )
        fromCborBackwardsBothAddr
  ```
- **Consequence if wrong**: historical blocks fail to decode, or malformed addresses are
  accepted in the wrong era — the node cannot sync.
- **Test vector**: decode the same pointer address with an out-of-range slot using each era's
  codec. Shelley/Allegra/Mary/Alonzo (decoder < 7) and Babbage (7): `Ptr 0 0 0`; Conway (9)
  and Dijkstra (12): decode error. Re-run the Conway case with the ledger at pv 10 and pv 11 —
  the result must not change.
- **Existing golden data**: NONE that varies the decoder version explicitly; see UTX-49.

### UTX-66: A phase-2-invalid transaction also skips the **withdrawal** check, from Alonzo on
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — a drained account is ledger state, and the skipped check is a failure the reference never reports
- **Applies to**: Alonzo onwards
- **Behaviour**: `Alonzo.ledgerTransition` puts `Shelley.testIncompleteAndMissingWithdrawals`
  **inside** the `Phase2Valid` branch, immediately before DELEGS
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Ledger.hs:125-126`), and the account
  drain happens in the same branch. Conway does the same at pv 11
  (`Conway/Rules/Ledger.hs:400-407`) and, at pv ≤ 10, inside the CERTS base case which is
  itself only reached for a valid transaction. So a transaction with `IsValid False` and a
  wrong withdrawal amount reports **no** withdrawal failure at all, and no account is drained.
- **Naive-implementation trap**: gating only the certificate rule on `IsValid` and leaving the
  withdrawal check outside it. Withdrawals are far more common than script-locked certificates,
  so this is the more likely way to hit the UTX-28 divergence.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Ledger.hs:122-133`, quoted
  under UTX-28.
- **Consequence if wrong**: extra predicate failures for phase-2-invalid transactions and — if
  the drain is also applied — account balances diverge from the Haskell node.
- **Test vector**: Babbage or Conway tx with `IsValid False` and `withdrawals = {acct → balance + 1}`
  for a registered account. Expect **no** `ShelleyIncompleteWithdrawals` /
  `ConwayIncompleteWithdrawals`, and the account balance unchanged after application; only the
  collateral is consumed.
- **Existing golden data**: NONE.

### UTX-67: Dijkstra's `eraMaxLanguage` is `PlutusV3` even though `DijkstraPlutusV4` exists
- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — `eraMaxLanguage` decides which script languages a transaction may use and feeds Dijkstra's legacy-mode predicate
- **Applies to**: Dijkstra, at this revision only
- **Behaviour**: `PlutusScript DijkstraEra` has four constructors, including
  `DijkstraPlutusV4` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:464`), but
  `eraMaxLanguage = PlutusV3` (`:469`). No PlutusV4 script can therefore be used in this
  revision, and since legacy mode is "some needed language ≤ V3" (UTX-54), **every**
  top-level Plutus script currently switches legacy mode on.
- **Naive-implementation trap**: writing a Dijkstra vector that relies on a "non-legacy"
  Plutus script to keep legacy mode off. It cannot be built at this revision — use a batch
  with no top-level Plutus script instead.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:460-469`
  ```haskell
    data PlutusScript DijkstraEra
      = DijkstraPlutusV1 !(Plutus 'PlutusV1)
      | DijkstraPlutusV2 !(Plutus 'PlutusV2)
      | DijkstraPlutusV3 !(Plutus 'PlutusV3)
      | DijkstraPlutusV4 !(Plutus 'PlutusV4)
    …
    eraMaxLanguage = PlutusV3
  ```
- **Consequence if wrong**: none on chain today; it invalidates test vectors that assume V4 is
  usable. Re-check this line whenever the Dijkstra branch is re-synced — enabling V4 changes
  the legacy-mode predicate's meaning.
- **Test vector**: attempt to attach a PlutusV4 script to a Dijkstra transaction → it must be
  unusable at this revision.
- **Existing golden data**: N/A.

### UTX-68: Dijkstra SUBUTXO repeats the empty-input and both bad-input checks **per sub-transaction**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — without the per-sub-transaction checks a batch can double-spend or carry an empty-input sub-transaction
- **Applies to**: Dijkstra
- **Behaviour**: the sub-transaction rule performs the same input checks as the top-level UTXO
  rule, against the same two UTxOs: `Shelley.validateInputSetEmptyUTxO`
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:243`), then
  `validateBadInputsUTxO originalUtxo (inputs ∪ refInputs)` (`:247`) and
  `validateBadInputsUTxO (utxosUtxo utxoState) inputs` (`:248`). It also repeats
  `validateOutsideForecast` (`:237`), `validateOutputTooBigUTxO` (`:241`),
  `validateOutputBootAddrAttrsTooBig` (`:250`), `validateOutputTooSmallUTxO` (`:252`) and
  `validateWrongNetwork` (`:255`). So **every** sub-transaction must have a non-empty spend
  input set of its own, and each sub-transaction's inputs must be unspent at the point it runs.
- **Naive-implementation trap**: checking the inputs once for the batch (UTX-09, UTX-53
  describe the top-level checks only). A batch whose sub-transaction has an empty input set,
  or which double-spends between two sub-transactions, is then wrongly accepted.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:243-248`
  ```haskell
    runTest $ Shelley.validateInputSetEmptyUTxO txBody

    let inputs = txBody ^. inputsTxBodyL
    let refInputs = txBody ^. referenceInputsTxBodyL
    runTest $ Shelley.validateBadInputsUTxO originalUtxo (inputs `Set.union` refInputs)
    runTest $ Shelley.validateBadInputsUTxO (utxosUtxo utxoState) inputs
  ```
- **Consequence if wrong**: double-spend inside a batch → chain divergence.
- **Test vector**: batch with two sub-transactions spending the same input `i` → the second
  reports `BadInputsUTxO {i}` from the second (current-UTxO) check. Batch with one
  sub-transaction whose `inputs = {}` → `InputSetEmptyUTxO` for that sub-transaction even
  though the top-level tx has inputs.
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/LedgerSpec.hs:25-71`
  covers the top-level/sub-tx conflict; the sub-tx/sub-tx and empty-sub-tx cases are untested.

### UTX-69: From Conway on, a duplicate certificate makes the transaction **undecodable** — it is not a rule failure
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MECHANISM-FREE — the duplicate certificate must be rejected in Conway either way; whether Bean rejects at the decoder or in a rule changes no block's verdict
- **Applies to**: Conway onwards
- **Behaviour**: `ctbrCerts` is an `OSet (TxCert era)`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:130`) and `OSet`'s decoder is
  `decodeOSet = decodeSetLikeEnforceNoDuplicates (flip snoc) …`
  (`libs/cardano-data/src/Data/OSet/Strict.hs:109-116`). A body carrying the same certificate
  twice therefore fails **CBOR decoding**; it never reaches the LEDGER rule and produces no
  `ApplyTxError` at all. Pre-Conway bodies hold a `StrictSeq` and do reach the rules, where
  duplicates are handled by the deposit fold (UTX-12) and the redeemer indexing (UTX-39).
- **Naive-implementation trap**: modelling the Conway restriction as a predicate failure. The
  observable is a decoder error, and a conformance vector for it must be expressed at the
  CBOR level, not as an expected `ApplyTxError`.
- **Evidence**: `libs/cardano-data/src/Data/OSet/Strict.hs:109-116`
  ```haskell
  decodeOSet :: Ord a => Decoder s a -> Decoder s (OSet a)
  decodeOSet = decodeSetLikeEnforceNoDuplicates (flip snoc) (\oset -> (size oset, oset))

  instance (Show a, Ord a, DecCBOR a) => DecCBOR (OSet a) where
    decCBOR = decodeOSet decCBOR
  ```
- **Consequence if wrong**: a transaction the Haskell node cannot even deserialise is accepted
  into the mempool, or is rejected with the wrong error class over node-to-client.
- **Test vector**: hand-encode a Conway body whose `certs` array contains the same
  `RegPoolTxCert` twice → decoding must fail. The same bytes in a Babbage body → decodes, and
  the deposit is charged once (UTX-12).
- **Existing golden data**: NONE at the rule level; the decoder itself is covered by the
  `cardano-data` test suite.

### UTX-70: `InvalidMetadata` checks only the **Plutus** scripts in the auxiliary data — native scripts pass unconditionally
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — rejecting an aux-data timelock that the ledger accepts rejects valid transactions
- **Applies to**: Alonzo onwards
- **Behaviour**: `validateAlonzoTxAuxData` folds `isValidScript` over every script in the aux
  data (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:363-373`). `isValidScript`
  (`:494-510`) decodes a **Plutus** script for the given protocol major — using the cached
  `SupportedPlutusRunnable` when one is present, otherwise `isValidPlutusScript (pvMajor pv)` —
  and for a **native** script merely forces it with `deepseq timelockScript True`, which is
  always `True` for a value that decoded at all. So a timelock in aux data can never trigger
  `InvalidMetadata`, and a Plutus script only does so when its language is not yet enabled or
  its bytes do not decode at that protocol version.
- **Naive-implementation trap**: reading UTX-37's "well formed for the protocol version" as a
  check on all scripts, and rejecting an aux-data timelock that the ledger accepts.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:505-510`
  ```haskell
        Nothing ->
          case getNativeScript script of
            Just timelockScript -> deepseq timelockScript True
            Nothing -> error "Impossible: There are only Native and Plutus scripts available"
  ```
- **Consequence if wrong**: valid transactions rejected with a spurious `InvalidMetadata`.
- **Test vector**: Alonzo tx whose aux data carries a native script and a matching
  `auxDataHash` → accept. Same tx with a PlutusV3 script in the aux data at a protocol version
  where V3 is not yet available → `InvalidMetadata` (alongside nothing else, since the hash
  matches).
- **Existing golden data**: partial — `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/UtxowSpec.hs:93-148`
  ("A malformed metadatum does nothing") covers the metadatum side, not the script side.

---

## L. Uncovered predicate failures — no Haskell test to lean on

Verified by searching every `test/`, `testlib/` and `test-suite/` tree under `eras/` and
`libs/`, excluding `Arbitrary.hs`, `Binary/`, the CDDL trees, `TreeDiff` and `Golden.hs`.
These are ranked by how likely a from-scratch implementation is to get the *behaviour* wrong,
and they are where a Java implementation must generate its own ground truth.

### UTX-71: `OutputBootAddrAttrsTooBig` has no test in the entire repository
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — same bound and same per-era constructor as UTX-14; only the Haskell coverage is missing
- **Applies to**: all eras
- **Behaviour**: the predicate (`bootstrapAddressAttrsSize addr > 64`, over the derivation
  path plus *unknown* attributes only) and the whole per-era reporting table of UTX-14 are
  asserted by no test. That is precisely why the `OutputBootAddrAttrsTooBig → OutputTooBigUTxO`
  remap went unnoticed from its introduction in December 2023 until this review.
- **Naive-implementation trap**: see UTX-14 — the size definition, the strict `> 64` bound, and
  the era-dependent reported constructor are three independent ways to get this wrong, with no
  Haskell test to catch any of them.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:334-341` (the size)
  and `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:555-565` (the bound);
  call sites and injections listed under UTX-14.
- **Consequence if wrong**: a Byron output wrongly accepted or rejected → chain divergence.
- **Test vector**: as UTX-14, generated by hand for all seven eras.
- **Existing golden data**: NONE.

### UTX-72: `OutsideValidityIntervalUTxO` has no *boundary* test — and the upper bound is exclusive
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED 2026-09-07 — the mechanism and the exclusive bound are confirmed; the absence claim was over-strong and is narrowed (see Behaviour), and the evidence range was off by one at the front
- **Deviation**: MUST-INHERIT — the exclusive upper bound decides acceptance at `slot == invalidHereafter`
- **Applies to**: Allegra onwards
- **Behaviour**: `inInterval` is `bottom <= slot && slot < top`, with `SNothing` removing the
  respective bound (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:505-509`; the
  comment at `:502-503` states the half-open convention outright, and `:504` is the signature).
  Corrected 2026-09-07: this finding used to say "no test outside `src/` asserts
  `OutsideValidityIntervalUTxO`", which is too strong. The **constructor** is exercised
  generically, by CBOR round-trip properties reaching it through
  `instance Arbitrary (AllegraUtxoPredFailure era)` / `arbitrary = genericArbitraryU`
  (`eras/allegra/impl/testlib/Test/Cardano/Ledger/Allegra/Arbitrary.hs:104-106`). What is
  uncovered is the **boundary**: nothing asserts the verdict at `slot == invalidHereafter`, in
  any era from Allegra to Dijkstra. That is the gap worth a vector, and round-trip coverage of
  the constructor does not close it.
- **Naive-implementation trap**: making `invalidHereafter` inclusive, by analogy with the
  Shelley `ttl` (UTX-07), which is the opposite convention.
- **Evidence**: `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:502-509`
  ```haskell
  -- | Test if a slot is in the Validity interval. Recall that a ValidityInterval
  --   is a half Open interval, that is why we use (slot < top)
  inInterval :: SlotNo -> ValidityInterval -> Bool
  inInterval _slot (ValidityInterval SNothing SNothing) = True
  inInterval slot (ValidityInterval SNothing (SJust top)) = slot < top
  inInterval slot (ValidityInterval (SJust bottom) SNothing) = bottom <= slot
  inInterval slot (ValidityInterval (SJust bottom) (SJust top)) =
    bottom <= slot && slot < top
  ```
- **Consequence if wrong**: chain divergence at the interval boundary.
- **Test vector**: the four-case vector of UTX-08, run in every era from Allegra on; the
  decisive case is `slot == top` → reject.
- **Existing golden data**: NONE.

### UTX-73: `TooManyCollateralInputs` has no test
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the `Set.size` bound decides acceptance in Babbage and Dijkstra
- **Applies to**: Babbage and Dijkstra (enforced); Alonzo historically (UTX-17)
- **Behaviour**: `numColl <= maxColl` where `numColl = fromIntegral . Set.size $ txBody ^. collateralInputsTxBodyL`
  and `maxColl = pp ^. ppMaxCollateralInputsL`, both `Word16`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:489-495`). Asserted by no test,
  in any era.
- **Naive-implementation trap**: counting list length rather than `Set.size` (duplicate `TxIn`s
  collapse), and the era-dependent presence of the call at all (UTX-17).
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:489-495`
  ```haskell
  validateTooManyCollateralInputs pp txBody =
    failureUnless (numColl <= maxColl) $
      TooManyCollateralInputs Mismatch {mismatchSupplied = numColl, mismatchExpected = maxColl}
    where
      maxColl = pp ^. ppMaxCollateralInputsL
      numColl = fromIntegral . Set.size $ txBody ^. collateralInputsTxBodyL
  ```
- **Consequence if wrong**: valid Babbage/Dijkstra transactions rejected, or over-large
  collateral sets accepted.
- **Test vector**: `maxCollateralInputs = 3`; 3 distinct collateral inputs → accept; 4 → reject
  with `TooManyCollateralInputs (Mismatch 4 3)`; 4 entries of which two are the same `TxIn` →
  accept, because the set has 3 elements.
- **Existing golden data**: NONE.

### UTX-74: `MaxTxSizeUTxO` has no test — and the size it compares is not the wire size
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the size compared is not the wire size, so the boundary sits one byte away from the obvious one
- **Applies to**: all eras
- **Behaviour**: `validateMaxTxSizeUTxO` compares `tx ^. sizeTxF` with `pp ^. ppMaxTxSizeL`
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:575-584`). From Alonzo on that
  size omits the `IsValid` byte (UTX-15), so it is exactly one less than the serialised
  transaction. No test asserts `MaxTxSizeUTxO`.
- **Naive-implementation trap**: using the wire length. Every transaction within one byte of
  `maxTxSize` then flips.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:575-584`
  ```haskell
  validateMaxTxSizeUTxO pp tx =
    failureUnless (txSize <= maxTxSize) $
      MaxTxSizeUTxO Mismatch {mismatchSupplied = txSize, mismatchExpected = maxTxSize}
    where
      maxTxSize = pp ^. ppMaxTxSizeL
      txSize = tx ^. sizeTxF
  ```
- **Consequence if wrong**: chain divergence for transactions at the size boundary.
- **Test vector**: Alonzo transaction whose wire size is `maxTxSize + 1` and whose
  three-element size is exactly `maxTxSize` → **accept**; add one more byte → reject with
  `MaxTxSizeUTxO (Mismatch (maxTxSize + 1) maxTxSize)`. Note the check is static from Alonzo
  on, so it does not re-run on mempool re-application (UTX-05).
- **Existing golden data**: NONE.

### UTX-75: `CollateralContainsNonADA` has no test, and its reported value is chosen three ways
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the two-way predicate decides acceptance and the three-way reported value is what a client decodes
- **Applies to**: Alonzo onwards (Babbage relaxes the rule — UTX-20)
- **Behaviour**: Babbage's `validateCollateralContainsNonADA` succeeds when either the
  collateral UTxOs **and** the collateral return are ada-only, or the net balance
  `Σ value(collateral) − value(collateralReturn)` is ada-only; the value carried in the failure
  is picked from the collateral, the return or the net balance depending on where the non-ada
  lives (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:274-307`). Alonzo's
  version simply requires ada-only collateral
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:334` via `validateCollateral`).
  No test asserts the constructor in either era.
- **Naive-implementation trap**: reporting the wrong one of the three values — the predicate
  can be right while the `ApplyTxError` is wrong, and nothing in the repo would notice.
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:290-299`
  (the three-way choice of `valueWithNonAda`).
- **Consequence if wrong**: valid Babbage transactions rejected (if the Alonzo rule is
  carried forward), or a mismatched failure value over node-to-client.
- **Test vector**: the UTX-20 vector, plus the two other reported-value shapes: non-ada only in
  the return, and non-ada in both.
- **Existing golden data**: NONE.

### UTX-76: `OutsideForecast` has no test, and depends on a *linearly extended* epoch info
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the un-extended epoch info rejects transactions the ledger accepts
- **Applies to**: Alonzo onwards
- **Behaviour**: the check fires only when the redeemer map is non-empty **and**
  `invalidHereafter` is `SJust`; it then converts that slot to UTC with
  `unsafeLinearExtendEpochInfo slotNo ei` and fails if the conversion is not `Right`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:390-398`). Asserted by no test.
- **Naive-implementation trap**: using the un-extended epoch info, which fails much earlier and
  rejects transactions the ledger accepts; or forecasting for redeemer-free transactions.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:390-398`, quoted
  under UTX-24.
- **Consequence if wrong**: valid transactions rejected well inside the forecast horizon.
- **Test vector**: as UTX-24 — a transaction with a redeemer and `invalidHereafter` beyond the
  extended horizon → `OutsideForecast ifj`; the same transaction with an empty redeemer map →
  accept; and one just inside the horizon → accept.
- **Existing golden data**: NONE.

### UTX-77: `ScriptsNotPaidUTxO` and `NoCollateralInputs` have no test
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — both predicates decide acceptance, and `NoCollateralInputs` keys on the resolved UTxO restriction rather than the body's set
- **Applies to**: Alonzo onwards
- **Behaviour**: both are parts of `validateCollateral`, which only runs when the redeemer map
  is non-empty (UTX-18). `ScriptsNotPaidUTxO` fails on
  `Map.filter (not . vKeyLocked) utxoCollateral`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:344-345`) and reports the
  offending map; `NoCollateralInputs` is `failureIf (null utxoCollateral) NoCollateralInputs`
  (`:334`) — note it tests the **resolved** collateral UTxOs, so collateral inputs that do not
  exist in the UTxO make it fire as well. Neither is asserted anywhere.
- **Naive-implementation trap**: raising `NoCollateralInputs` from the *body's* collateral set
  rather than from the resolved UTxO restriction, and running either check when the redeemer
  map is empty.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:329-337`
  ```haskell
  validateCollateral pp txb utxoCollateral =
    sequenceA_
      [ validateScriptsNotPaidUTxO utxoCollateral
      , validateInsufficientCollateral pp txb bal
      , validateCollateralContainsNonADA utxoCollateral
      , failureIf (null utxoCollateral) NoCollateralInputs
      ]
  ```
- **Consequence if wrong**: script-locked collateral accepted, or a redeemer-free transaction
  wrongly rejected.
- **Test vector**: tx with one redeemer and collateral pointing at a script-locked output →
  `ScriptsNotPaidUTxO {txin → txout}` (plus `InsufficientCollateral` if the balance is short).
  Tx with one redeemer and `collateral = {}` → `NoCollateralInputs` **and**
  `InsufficientCollateral (DeltaCoin 0) …`. Both with the redeemer removed → accept.
- **Existing golden data**: NONE.

### UTX-78: `WrongNetworkWithdrawal` and `WrongNetwork` (outputs) have no test before Dijkstra
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — a wrong-network output or withdrawal must be rejected, with both the UTXO and the version-correct LEDGER failure
- **Applies to**: Shelley onwards
- **Behaviour**: `validateWrongNetwork` filters the output addresses on `getNetwork a /= netId`
  and `validateWrongNetworkWithdrawal` filters the withdrawal accounts on
  `aaNetworkId a /= netId`
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:486-508`). A repo-wide search
  for `WrongNetwork\b` finds an assertion only in
  `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/EntitiesSpec.hs`; Shelley
  through Conway have none. Both checks are static from Alonzo on, and a wrong-network
  withdrawal additionally trips a version-dependent LEDGER failure (UTX-25).
- **Naive-implementation trap**: reporting only one of the two failures for a wrong-network
  withdrawal, or deriving a bootstrap address's network from something other than its Byron
  network-magic attribute.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:502-508`
  ```haskell
  validateWrongNetworkWithdrawal netId txb =
    failureOnNonEmptySet withdrawalsWrongNetwork (WrongNetworkWithdrawal netId)
    where
      withdrawalsWrongNetwork =
        filter
          (\a -> aaNetworkId a /= netId)
          (Map.keys . unWithdrawals $ txb ^. withdrawalsTxBodyL)
  ```
- **Consequence if wrong**: cross-network transactions accepted, or valid ones rejected.
- **Test vector**: the two vectors of UTX-25, run per era so the LEDGER-side constructor is
  pinned as well.
- **Existing golden data**: NONE for Shelley–Conway;
  `.../Dijkstra/Imp/EntitiesSpec.hs` for the Dijkstra `WrongNetworkIn…` family.

### UTX-79: `OutputTooBigUTxO` is covered only by the legacy Mary example — and its shape changed twice
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the bound, the encoding it is measured in and the reported shape all decide acceptance or the client-visible value
- **Applies to**: Allegra onwards
- **Behaviour**: in Allegra/Mary the bound is a **hard-coded** `maxValSize = 4000` bytes on the
  serialised value, and the failure carries the offending `TxOut`s
  (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:254-262`). From Alonzo the bound
  is the protocol parameter `ppMaxValSize` and each entry becomes a triple
  `(serialisedSize, maxValSize, txOut)`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:433-444`). The only test naming
  the constructor is the legacy
  `eras/shelley-ma/test-suite/test/Test/Cardano/Ledger/Mary/Examples/MultiAssets.hs:653-658`,
  i.e. the Allegra/Mary shape only. Note this constructor is *also* where oversized Byron
  attributes surface from Allegra on (UTX-14).
- **Naive-implementation trap**: keeping the 4000-byte constant after Alonzo, or emitting the
  bare `TxOut` list where Alonzo+ emit triples. The value is serialised with the *protocol
  version's* encoder (`serialize (pvMajor protVer) v`), so the measured size is version-
  dependent too.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:433-444`
  ```haskell
  validateOutputTooBigUTxO pp outputs =
    failureOnNonEmpty outputsTooBig OutputTooBigUTxO
    where
      maxValSize = pp ^. ppMaxValSizeL
      protVer = pp ^. ppProtocolVersionL
      accum ans txOut =
        let v = txOut ^. valueTxOutL
            serSize = fromIntegral $ BSL.length $ serialize (pvMajor protVer) v
         in if serSize > maxValSize then (fromIntegral serSize, fromIntegral maxValSize, txOut) : ans else ans
  ```
- **Consequence if wrong**: chain divergence at the value-size boundary.
- **Test vector**: value serialising to exactly `maxValSize` bytes → accept; one byte more →
  reject, reported as `[txOut]` in Allegra/Mary and `[(serSize, maxValSize, txOut)]` from
  Alonzo on.
- **Existing golden data**: `eras/shelley-ma/test-suite/test/Test/Cardano/Ledger/Mary/Examples/MultiAssets.hs:653-658`
  (Mary shape only); nothing for the Alonzo+ triple.

### UTX-80: The Shelley genesis-delegation and MIR-timing failures have only a trace property
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the duplicate sets and the MIR deadline decide acceptance and the genesis-delegate map
- **Applies to**: Shelley through Babbage
- **Behaviour**: `GenesisKeyNotInMappingDELEG`, `DuplicateGenesisDelegateDELEG`,
  `DuplicateGenesisVRFDELEG` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:343-370`)
  and `MIRCertificateTooLateinEpochDELEG` (`checkSlotNotTooLate`, `:438-446`:
  `slot < tooLate ?! MIRCertificateTooLateinEpochDELEG (Mismatch slot tooLate)` where
  `tooLate = firstSlotOfNextEpoch − stabilityWindow`) are asserted by no unit or ImpTest; the
  only coverage is the chain-trace property `testProperty "properties of the DELEG STS"`
  (`eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/Rules/Deleg.hs:70-71`), which never
  names them.
- **Naive-implementation trap**: checking the duplicate-delegate and duplicate-VRF sets
  *including* the genesis key being updated — `Map.delete gkh genDelegs` removes it, so
  re-delegating a genesis key to the key it already uses must be **accepted** (UTX-47). Also,
  forgetting `dsFutureGenDelegs` when computing the duplicate sets.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:438-446`
  ```haskell
  checkSlotNotTooLate slot curEpochNo = do
    sp <- liftSTS $ asks stabilityWindow
    ei <- liftSTS $ asks epochInfoPure
    let firstSlot = epochInfoFirst ei newEpoch
        tooLate = firstSlot *- Duration sp
        newEpoch = addEpochInterval curEpochNo (EpochInterval 1)
    tellEvent (DelegNewEpoch newEpoch)
    slot < tooLate ?! MIRCertificateTooLateinEpochDELEG (Mismatch slot tooLate)
  ```
- **Consequence if wrong**: the genesis-delegation map diverges → block header validation
  diverges; MIR certificates accepted in the wrong part of the epoch.
- **Test vector**: the two cases of UTX-47, plus a MIR certificate at
  `slot = tooLate - 1` → accept and at `slot = tooLate` → reject with
  `MIRCertificateTooLateinEpochDELEG (Mismatch slot tooLate)`.
- **Existing golden data**: NONE for the constructors.

### UTX-81: `StakeKeyHasNonZeroAccountBalanceDELEG` has no test, and its position in the check order is untested
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the check decides acceptance, and its position fixes the reported failure order
- **Applies to**: Conway onwards
- **Behaviour**: inside `ConwayUnRegCert` the checks run in a fixed order: the refund
  comparison first, then the non-zero-balance check, then "not registered"
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:263-275`). The balance test is
  `guard (balanceCompact /= mempty)` on the account's compact balance, so an account with any
  remaining balance cannot be de-registered — which is exactly why the withdrawal must be
  drained first (UTX-42). No test names the constructor.
- **Naive-implementation trap**: checking the balance before the refund (the failure list order
  then differs, UTX-02), or comparing against a `Coin 0` built by hand instead of the compact
  zero.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:263-271`
  ```haskell
            checkStakeKeyHasZeroRewardBalance = do
              accountState <- mAccountState
              let balanceCompact = accountState ^. balanceAccountStateL
              guard (balanceCompact /= mempty)
              Just $ fromCompact balanceCompact
        failOnJust checkInvalidRefund id
        failOnJust
          checkStakeKeyHasZeroRewardBalance
          (injectFailure . StakeKeyHasNonZeroAccountBalanceDELEG)
  ```
- **Consequence if wrong**: an account is de-registered while still holding a balance → the
  ada disappears from the accounting → chain divergence.
- **Test vector**: registered account with balance 10 and stored deposit `d`. Submit
  `UnRegDepositTxCert c d` with no withdrawal → `StakeKeyHasNonZeroAccountBalanceDELEG (Coin 10)`.
  Add `withdrawals = {acct → 10}` to the same transaction → accept. Submit with a wrong refund
  *and* a non-zero balance → both failures, refund first.
- **Existing golden data**: the *constructor* is untested by name, but the **behaviour** is
  covered — `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/DelegSpec.hs:190-207`
  asserts `StakeKeyNonZeroAccountBalanceDELEG` and runs in Conway through the `injectFailure`
  at `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/ImpTest.hs:1919`. Corrected
  2026-09-03: what is genuinely untested is this check's **position in the order**, not the
  check itself. See `conformance/vectors/utxo/UTX-81.json`.

### UTX-82: `ShelleyWithdrawalsMissingAccounts` has no test
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the predicate decides acceptance, and the split into two failures and their order is part of the reported value
- **Applies to**: Shelley through Babbage
- **Behaviour**: `testIncompleteAndMissingWithdrawals` splits
  `withdrawalsThatDoNotDrainAccounts` into the *missing* map (unregistered credential, or an
  account address whose network id differs) and the *incomplete* map (amount ≠ balance), and
  raises `ShelleyWithdrawalsMissingAccounts` and `ShelleyIncompleteWithdrawals` in that order
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledger.hs:366-374`). The Conway
  successors are covered in `CertsSpec.hs`; the Shelley-era constructor is not asserted
  anywhere.
- **Naive-implementation trap**: merging the two maps into one failure, or raising them in the
  reverse order — the list order is part of the observable (UTX-02).
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledger.hs:366-374`
  ```haskell
  testIncompleteAndMissingWithdrawals accounts withdrawals = do
    network <- liftSTS $ asks networkId
    let (missingWithdrawals, incompleteWithdrawals) = …
    failOnNonEmptyMap missingWithdrawals $
      injectFailure . ShelleyWithdrawalsMissingAccounts . Withdrawals . NEM.toMap
    failOnNonEmptyMap incompleteWithdrawals $ injectFailure . ShelleyIncompleteWithdrawals
  ```
- **Consequence if wrong**: withdrawals from unregistered accounts accepted → ada created from
  nothing.
- **Test vector**: Shelley/Babbage tx withdrawing from an unregistered account **and** the
  wrong amount from a registered one → both failures, missing before incomplete.
- **Existing golden data**: NONE for the Shelley constructor.

### UTX-83: `ValueNotConservedUTxO` with a Conway `treasuryDonation` is covered only in Dijkstra
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the donation sits on the produced side of the conservation equation
- **Applies to**: Conway onwards
- **Behaviour**: the donation is part of `produced` from Conway on
  (`eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:115-117`, UTX-10), but the only test
  that exercises a donation inside the conservation equation is Dijkstra's
  `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs:118` ("sums outputs,
  fee, treasury donations and deposits across the batch"). Conway itself has no such test —
  which is how the catalogue came to state the opposite of the code.
- **Naive-implementation trap**: implementing the donation as a state update only. Every
  Conway transaction carrying a donation then appears to balance when it does not, and the
  node accepts transactions that create ada.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:113-124`
  ```haskell
  conwayProducedValue pp isStakePool txBody =
    getProducedMaryValue pp isStakePool txBody
      <+> inject (txBody ^. treasuryDonationTxBodyL)

  instance EraUTxO ConwayEra where
    …
    getProducedValue = conwayProducedValue
  ```
- **Consequence if wrong**: ada is not preserved → chain divergence.
- **Test vector**: the UTX-10 vector, in Conway: a transaction with
  `treasuryDonation = 7_000_000` balances only if the donation is on the produced side; drop it
  and expect `ValueNotConservedUTxO` with the sides differing by exactly that amount. Repeat
  with `IsValid False`: the donation must **not** reach `utxosDonation`
  (`Conway/Rules/Utxo.hs:216-223`).
- **Existing golden data**: NONE in Conway;
  `.../Dijkstra/Imp/UtxoSpec.hs:118` for the batch-level Dijkstra version.

### UTX-84: Dijkstra `RefundIncorrectDELEG` across sub-transactions is pending (`xit`)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the refund a sub-transaction states enters the batch's conservation equation and can otherwise refund one deposit twice
- **Applies to**: Dijkstra
- **Behaviour**: Dijkstra refunds come from the certificate rather than the ledger state
  (UTX-56), so a stale refund in a sub-transaction's `UnRegDepositTxCert` must be caught by the
  (Conway-shared) DELEG rule. The two tests that would pin this are both `xit`:
  `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/CertSpec.hs:22`
  ("Subtransaction consumes correct refund after keyDeposit is changed") and `:53`
  ("Multiple subtransactions cannot get the same refund"). The second names a real hazard:
  two sub-transactions unregistering the same credential.
- **Naive-implementation trap**: assuming a pending test means an unimplemented rule. The rule
  is live; only the coverage is missing.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxCert.hs:260-271`
  (`dijkstraTotalRefundsTxCerts`, quoted under UTX-56) and the two `xit`s above.
- **Consequence if wrong**: the conservation equation of a batch uses the wrong refund, or the
  same deposit is refunded twice → ada created → chain divergence.
- **Test vector**: register `c` with `keyDeposit = d`, raise `keyDeposit` to `d'`, then submit a
  batch whose sub-transaction carries `UnRegDepositTxCert c d` → accept, refund `d`; the same
  with `UnRegDepositTxCert c d'` → `RefundIncorrectDELEG (Mismatch d' d)`. Second vector: two
  sub-transactions each carrying `UnRegDepositTxCert c d` → the second must fail
  (`StakeKeyNotRegisteredDELEG`), and the batch must not refund `d` twice.
- **Existing golden data**: NONE that runs — both cases are `xit`-pending.

### UTX-85: `ConwayTreasuryValueMismatch` is not asserted by any test
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — `SNothing` must never fail and a stale value must, both decisions about acceptance
- **Applies to**: Conway onwards
- **Behaviour**: `validateTreasuryValue` compares the body's optional `currentTreasuryValue`
  against the actual treasury and fails with
  `ConwayTreasuryValueMismatch (Mismatch supplied expected)`; `SNothing` never fails
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:458-470`). The check sits inside
  the `Phase2Valid` branch, so a phase-2-invalid transaction never trips it (UTX-28). The
  constructor's name appears only in `Conway/Imp/UtxosSpec.hs`, `Conway/Examples.hs` and the
  translation generator; no test was found asserting it as an expected failure.
- **Naive-implementation trap**: treating `SNothing` as "must equal the treasury", or running
  the check for a phase-2-invalid transaction.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:460-470`
  ```haskell
  validateTreasuryValue txBody actualTreasuryValue =
    case txBody ^. currentTreasuryValueTxBodyL of
      SNothing -> pure ()
      SJust submittedTreasuryValue ->
        failureUnless (submittedTreasuryValue == actualTreasuryValue) $
          ConwayTreasuryValueMismatch
            ( Mismatch
                { mismatchSupplied = submittedTreasuryValue
                , mismatchExpected = actualTreasuryValue
                }
            )
  ```
- **Consequence if wrong**: transactions that assert a stale treasury value are accepted, or
  every transaction that omits the field is rejected.
- **Test vector**: Conway tx with `currentTreasuryValue = SJust t` where `t` is the real
  treasury → accept; `SJust (t + 1)` → `ConwayTreasuryValueMismatch (Mismatch (t+1) t)`;
  `SNothing` → accept. Repeat the middle case with `IsValid False` → no failure (UTX-28).
- **Existing golden data**: NONE confirmed.
