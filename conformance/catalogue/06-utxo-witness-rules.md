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
- **Applies to**: all eras, all rules
- **Behaviour**: `applyRuleInternal` folds the whole free-monad rule program. A failing
  `Predicate` clause records the failure in a `StateT` and **returns the dummy value**, so
  execution continues into every later predicate and every later `SubTrans`. There is no
  early exit. The only conditional constructs are `IfFailureFree`/`whenFailureFree`
  (`Extended.hs:479-487`), used only inside UTXOS to gate Plutus evaluation, and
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
  Expected: three failures accumulated — `ExpiredUTxO`, `InputSetEmptyUTxO`,
  `FeeTooSmallUTxO` (plus `ValueNotConservedUTxO`). Ground truth: run
  `applySTSIndifferently @(EraRule "LEDGER" ShelleyEra)` in GHCi and print the list.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:322-326`
  (`testSpendNonexistentInput` expects *both* `ValueNotConservedUTxO` and `BadInputsUTxO`);
  `:379-403` expects both `InvalidWitnessesUTXOW` and `MissingVKeyWitnessesUTXOW`.

### UTX-02: The predicate-failure list is in **reverse** execution order, and sub-rule failures are re-reversed
- **Severity**: INTEROP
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
- **Existing golden data**: NONE that asserts order explicitly; the ImpTest helpers compare
  *sets*, e.g. `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxoSpec.hs:113-141`.

### UTX-03: Multiple `transitionRules` are a disjunction; a success discards all other rules' failures
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all eras (matters wherever `transitionRules` has more than one entry)
- **Behaviour**: `applySTSInternal` runs **every** transition rule, then picks the first one
  with an empty failure list. If one succeeds, the whole STS succeeds with that rule's
  state and *no* failures. If none succeeds, the resulting **state** is taken from the
  **first** rule while the **failures** are `concatMap` of *all* rules.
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
- **Test vector**: Shelley tx spending a non-existent input with fee 0: expect **both**
  `BadInputsUTxO {ins}` and `ValueNotConservedUTxO (Mismatch (Coin 0) (Coin 10000))` and
  `FeeTooSmallUTxO`.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:322-326`.

### UTX-07: Shelley `ttl` is **inclusive** — `ttl == currentSlot` is valid (and the source comment is misleading)
- **Severity**: CONSENSUS-CRITICAL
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
- **Applies to**: Shelley through Dijkstra
- **Behaviour**: the spend-input set must be non-empty in every era. Conway and Dijkstra call
  the same Shelley helper. Dijkstra applies it to the **top-level** tx's own `inputs`
  (`spendInputs ≠ ∅`); sub-transactions are checked by SUBUTXO separately. Reference inputs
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
- **Applies to**: all eras (details differ per era)
- **Behaviour**: the predicate is a plain `consumed == produced` on the era's `Value`.
  * Shelley/Allegra (`getConsumedCoin`): `consumed = Σ coin(inputs ◁ utxo) + refunds + Σ withdrawals`;
    `produced = Σ coin(outputs) + fee + deposits`.
  * Mary/Alonzo/Babbage/Conway: additionally the **positive** part of `mint` is added to
    *consumed* and the **negated negative** part is added to *produced*.
  * Conway: `produced` also includes `numProposals × govActionDeposit`, and `getTotalDepositsTxCerts`
    also includes `nRegDRep × ppDRepDeposit`; `consumed` also includes `Σ (UnRegDRepTxCert _ refund)`
    (the refund stated **in the certificate**, not looked up).
  * Conway `treasuryDonation` is **not** in this equation — it is added to `utxosDonation`
    in `updateTreasuryDonation` after the fact.
- **Naive-implementation trap**: writing `consumed - produced == 0` with a signed mint is
  numerically equivalent, but the reported `Mismatch` values differ; and forgetting the
  Conway proposal/DRep deposit terms silently accepts unbalanced governance txs.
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
  mint `{P.A: +5, P.B: -3}`, fee 200 000. Balance must satisfy
  `inputs + wdrls + refunds + {P.A:5} + 500000000 == outputs + fee + 100000000 + 500000000 + {P.B:3}`.
  Ground truth: `Cardano.Ledger.Api.Tx.Body.evalBalanceTxBody`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxoSpec.hs:46-141`;
  `libs/cardano-ledger-api/test/Test/Cardano/Ledger/Api/Tx/Body.hs:172-182`.

### UTX-11: Key-deregistration refunds use the **stored** deposit, not the current `keyDeposit` pparam
- **Severity**: CONSENSUS-CRITICAL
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
- **Test vector**: one tx containing two `RegPoolTxCert` for the same fresh pool id →
  `produced` includes `poolDeposit` **once**. A tx re-registering an already-registered pool
  → `produced` includes `0`.
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs:66-118`
  (batch-level versions of exactly this).

### UTX-13: **Mary/Allegra `OutputTooSmallUTxO` uses `pointwise (<)`, so any multi-asset output escapes the min-UTxO check**
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Allegra (pv 3), Mary (pv 4) — the Allegra UTXO rule is also the Mary UTXO rule
  (`eras/mary/impl/src/Cardano/Ledger/Mary/Era.hs:71`)
- **Behaviour**: the predicate flags an output when
  `Val.pointwise (<) v (Val.inject (getMinCoinTxOut pp txOut))`. For `MaryValue`,
  `pointwise p (MaryValue c x) (MaryValue d y) = p c d && CM.pointwise (CM.pointwise p) x y`
  and the right-hand `MultiAsset` is empty, so the asset clause becomes
  *"every token quantity is `< 0`"*. A `TxOut` with any positive token quantity therefore
  **never** trips the check, no matter how little ada it holds.
  Alonzo fixed this to `not (Val.pointwise (>=) v (inject minCoin))`, with the comment
  "pointwise is used because non-ada amounts must be >= 0 too". Babbage uses the same
  `not (pointwise (>=) …)` form against `getMinCoinSizedTxOut`.
- **Naive-implementation trap**: implementing the obvious `coin(v) < minCoin` for all eras.
  That rejects Mary-era token outputs that mainnet accepted → the node cannot replay history.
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
- **Consequence if wrong**: chain divergence on Mary-era block replay.
- **Test vector**: Mary tx producing `TxOut addr (MaryValue (Coin 1) {policy.tok: 1})` with
  `minUTxOValue = 1_000_000`. **Expect accept** (no `OutputTooSmallUTxO`). The ada-only
  boundary case `TxOut addr (MaryValue (Coin 999999) mempty)` → reject with
  `OutputTooSmallUTxO`. The same first tx in **Alonzo** → reject. Ground truth: run the
  Allegra `UTXO` rule for `MaryEra` in GHCi, or replay a mainnet Mary block containing a
  dust-token output.
- **Existing golden data**: NONE for the Mary escape case;
  `eras/shelley-ma/test-suite/test/Test/Cardano/Ledger/Mary/Examples/MultiAssets.hs:653-658`
  covers only `OutputTooBigUTxO`.

### UTX-14: `OutputBootAddrAttrsTooBig` measures only the derivation path + *unknown* attributes, and the bound is `> 64`
- **Severity**: VALIDITY
- **Applies to**: all eras (Shelley through Dijkstra)
- **Behaviour**: `bootstrapAddressAttrsSize` = `length (HDAddressPayload of aaVKDerivationPath)`
  (0 if absent) **+** `Byron.unknownAttributesLength attrs`. The network-magic attribute
  (`aaNetworkMagic`) and the CBOR map framing are **not** counted. The failure fires when the
  value is strictly greater than 64. Shelley/Allegra/Mary/Alonzo run it over
  `outputsTxBodyL`; Babbage onwards run it over `allSizedOutputsTxBodyF`, which **includes
  the collateral return** (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:399-407`).
- **Naive-implementation trap**: measuring the serialized size of the whole attributes map
  (which includes the network magic on testnets), or using `>= 64`.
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
  attributes → **accept**; 65-byte payload → reject with `OutputBootAddrAttrsTooBig [txOut]`.
  On testnet the address also carries a network-magic attribute — it must not count.
- **Existing golden data**: NONE (repo-wide grep finds no test asserting this failure).

### UTX-15: `MaxTxSizeUTxO` compares against a size that **omits the `IsValid` flag** (Alonzo+)
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo onwards (fee and max-size both use this size)
- **Behaviour**: `sizeAlonzoTxF` serialises with `toCBORForSizeComputation`, a **3-element**
  list `[body, wits, auxData]`, deliberately dropping the `IsValid` field "to keep the size
  of transactions from Mary unchanged". The wire encoding is 4 elements. So
  `tx ^. sizeTxF` is **not** the number of bytes on the wire; both `MaxTxSizeUTxO`
  (`txSize <= maxTxSize`) and `minfee` use this reduced size.
  The generic fallback `sizeTxForFeeCalculation` in Core is
  `|body| + |wits| + (|auxData| or 1) + 1`, and an (assertion-only) precondition asserts the
  two agree.
- **Naive-implementation trap**: using `tx.serialize().length`. That over-counts by ~1–2
  bytes, shifting both the min fee and the max-size boundary.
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
  different inputs, `stride = 25600`, `multiplier = 1.2`, `basePerByte = 15`. Expected
  ref-script fee = `floor(3000 × 15) = 45000`. Boundary: `refScriptsSize = stride` exactly →
  the first tier is fully consumed and the loop recurses with `n = 0`, returning
  `floor(stride × p)`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxoSpec.hs:143-192`
  (three cases: required ref script, unrequired ref script, script referenced several times).

### UTX-17: **`TooManyCollateralInputs` is not checked at all in the Alonzo era**
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo (pv 5–6) — omitted; Babbage onwards — enforced
- **Behaviour**: `validateTooManyCollateralInputs` exists in `Alonzo/Rules/Utxo.hs` and the
  Alonzo transition even carries the spec comment `{- ‖collateral tx‖ ≤ maxCollInputs pp -}`
  at line 584, but **no `runTest` follows it**. The check is first *called* in
  `Babbage.babbageUtxoValidation` and again in Dijkstra.
- **Naive-implementation trap**: enforcing `maxCollateralInputs` uniformly from Alonzo.
  A mainnet Alonzo block containing a tx with more collateral inputs than
  `maxCollateralInputs` would then be rejected.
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
- **Consequence if wrong**: chain divergence on Alonzo-era replay.
- **Test vector**: Alonzo tx with `maxCollateralInputs = 3` and 4 collateral inputs (all
  key-locked, ada-only, sufficient) → **accept** in Alonzo. The identical Babbage tx →
  reject with `TooManyCollateralInputs (Mismatch {mismatchSupplied = 4, mismatchExpected = 3})`.
  Note the count is `Set.size`, so duplicate `TxIn`s collapse.
- **Existing golden data**: NONE (grep finds no test asserting `TooManyCollateralInputs`).

### UTX-18: The whole collateral block is skipped when the redeemer map is empty
- **Severity**: VALIDITY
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
- **Existing golden data**: NONE for the skip case; the positive cases are
  `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:92-117`.

### UTX-19: `InsufficientCollateral` uses `balance × 100 >= fee × collateralPercentage` (no division)
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo onwards
- **Behaviour**: the comparison is done in scaled integers, so no rounding occurs in the
  *predicate*. Rounding (`ceiling`) is used only to build the *reported* value in the
  failure. In Babbage+ the balance is `Σ coin(collateral ◁ utxo) − coin(collateralReturn)`,
  i.e. the collateral return is subtracted before the comparison.
- **Naive-implementation trap**: computing `required = ceil(fee * pct / 100)` and then
  `balance >= required`. For `fee × pct` not divisible by 100 this rejects a balance that
  Haskell accepts (`balance = 1_000_000`, `fee = 1_000_001`, `pct = 100`:
  `100_000_000 >= 100_000_100` is False either way — but e.g. `fee = 3`, `pct = 150`,
  `balance = 4`: `400 >= 450` False; `ceil(4.5) = 5 > 4` False — pick a case where scaled and
  rounded disagree, e.g. `balance × 100 == fee × pct` exactly).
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
  `{P.T: 6}` → reject with `CollateralContainsNonADA (5 ada + {P.T:7})`.
- **Existing golden data**: `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:154-178`.

### UTX-21: `IncorrectTotalCollateralField` compares against the **net** balance including the return
- **Severity**: VALIDITY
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
- **Existing golden data**: `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:154-178`.

### UTX-22: `BabbageNonDisjointRefInputs` is enforced **only** at protocol versions 9 and 10
- **Severity**: CONSENSUS-CRITICAL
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
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxosSpec.hs:107-129`.

### UTX-23: `ExUnitsTooBigUTxO` is componentwise (`pointWiseExUnits (<=)`), not a scalar comparison
- **Severity**: VALIDITY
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
- **Applies to**: Shelley+ for outputs/withdrawals; Alonzo+ for the body field
- **Behaviour**:
  * `WrongNetwork netId addrs` — every output address whose `getNetwork` differs. `AddrBootstrap`
    addresses are included (their network is derived from the Byron network-magic attribute).
    In Babbage+ this runs over **all** outputs including the collateral return.
  * `WrongNetworkWithdrawal netId accts` — every withdrawal key whose `aaNetworkId` differs.
  * `WrongNetworkInTxBody (Mismatch supplied expected)` — only when `txNetworkId` is `SJust`.
    `SNothing` **never** fails.
  A wrong-network withdrawal fails **twice**: `WrongNetworkWithdrawal` in UTXO *and*
  `ShelleyWithdrawalsMissingAccounts`/`ConwayWithdrawalsMissingAccounts` in LEDGER, because
  the account lookup filters on network id first.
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
- **Test vector**: mainnet node, Conway tx withdrawing 0 from a **testnet** reward account
  that is registered on mainnet with balance 0 → expect **both**
  `WrongNetworkWithdrawal Mainnet {acct}` and `ConwayWithdrawalsMissingAccounts`.
  Second vector: `txNetworkId = SNothing` with a testnet output address → only `WrongNetwork`.
- **Existing golden data**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:40-44`
  (`WrongNetworkInTxBody`); no test for `WrongNetworkWithdrawal`.

---

## C. UTXOS and the phase-2 (`IsValid False`) path

### UTX-26: On `IsValid False` in **Alonzo**, the fee taken is the **entire ada content of the collateral inputs**
- **Severity**: CONSENSUS-CRITICAL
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
- **Existing golden data**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxosSpec.hs:186-198`.

### UTX-27: On `IsValid False` in **Babbage+**, the collateral return becomes a new UTxO entry at index `|outputs|`
- **Severity**: CONSENSUS-CRITICAL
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
- **Existing golden data**: `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxowSpec/Invalid.hs:125-149`.

### UTX-28: `IsValid False` skips CERTS, GOV, the treasury-value check, the ref-script-size check and the treasury donation
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Conway onwards (Alonzo/Babbage: CERTS did not exist; DELEGS still ran —
  see below)
- **Behaviour**: in Conway's LEDGER rule the whole `if tx ^. isPhase2ValidTxL == Phase2Valid`
  block — `validateTreasuryValue`, `validateRefScriptSize`, `validateWithdrawalsDelegated`,
  the withdrawal drain, the DRep expiry updates, CERTS and GOV — is skipped when the tx is
  phase-2 invalid; the *original* `utxoState` and `certState` are passed through. UTXOW/UTXO
  still run. `updateTreasuryDonation` also does nothing for an invalid tx.
  In Alonzo/Babbage, by contrast, `LEDGER` runs `DELEGS` **unconditionally** — see
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledger.hs:332-354`, which has no
  `IsValid` test at all. The certificates are still not *applied* to the chain state in a
  meaningful way because UTXOS/UTXO discard the tx's effects, but DELEGS **does** produce
  predicate failures for a phase-2-invalid Alonzo/Babbage tx.
- **Naive-implementation trap**: skipping certificate processing for phase-2-invalid txs in
  Alonzo/Babbage (Haskell does not), or running it in Conway (Haskell does not).
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:376-442`
  ```haskell
      (utxoState', certStateAfterCERTS) <-
        if tx ^. isPhase2ValidTxL == Phase2Valid
          then do … runTest $ validateTreasuryValue … trans @(EraRule "CERTS" era) … trans @(EraRule "GOV" era) …
          else pure (utxoState, certState)
  ```
- **Consequence if wrong**: chain divergence (Conway) or different failure sets (Alonzo/Babbage).
- **Test vector**: Conway tx with `IsValid False`, a `currentTreasuryValue` that does **not**
  match the actual treasury, and a `UnRegDepositTxCert` with a wrong refund. Expect: neither
  `ConwayTreasuryValueMismatch` nor `RefundIncorrectDELEG`; only the collateral is consumed.
  The Babbage analogue with a bad certificate **does** report the DELEGS failure.
- **Existing golden data**: NONE that isolates this; closest is
  `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxosSpec.hs:186-198`.

### UTX-29: Alonzo runs PPUP **after** script evaluation; Babbage+ runs it **before**
- **Severity**: INTEROP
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
- **Applies to**: Alonzo only
- **Behaviour**: `scriptsTransition` keeps only collect errors for which `isNotBadTranslation`
  holds, because the `BadTranslation` constructor was introduced in Babbage.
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
- **Consequence if wrong**: extra failures reported in Alonzo.
- **Test vector**: an Alonzo tx whose context translation fails (e.g. a Byron output that
  cannot be translated) → the collect-error list is **empty**, so the rule proceeds and the
  scripts are evaluated with the successfully collected subset.
- **Existing golden data**: `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:76-113`
  (Babbage side).

---

## D. UTXOW: witnesses, scripts, datums, metadata

### UTX-31: `witsVKeyNeeded` **silently ignores** inputs that are not in the UTxO
- **Severity**: VALIDITY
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
  protocol version.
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
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxowSpec.hs:57-97`.

### UTX-39: Redeemer indices for **duplicate** certificates use the index of the *first* occurrence
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Alonzo through Conway (Conway forbids duplicate certificates in the body via
  the `OSet`, so this only matters pre-Conway — but the code is shared)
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
- **Existing golden data**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxowSpec/Invalid.hs:264-285`
  ("Multiple equal plutus-locked certs" → `ExtraRedeemers [CertifyingPurpose (AsIx 2)]`).

### UTX-40: Genesis-key witnesses are only required for update proposals whose key is **already** a known genesis delegate
- **Severity**: VALIDITY
- **Applies to**: Shelley through Babbage (PPUP eras)
- **Behaviour**: `witsVKeyNeededGenDelegs` takes `Map.intersection genDelegs pup` — a proposal
  keyed by a genesis key that is *not* in `dsGenDelegs` requires no witness from UTXOW, and
  the PPUP rule rejects it separately. Also, the required key hash is the **delegate**'s
  (`genDelegKeyHash`), not the genesis key itself.
  Separately, `MIRInsufficientGenesisSigsUTXOW` requires `|genDelegates ∩ witsKeyHashes| >= quorum`
  whenever the tx contains **any** MIR certificate — this lives in UTXOW, not DELEG, and is
  removed entirely in Conway (`shelleyToConwayUtxowPredFailure` `error`s on it).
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
  failure comes from PPUP instead.
- **Existing golden data**: NONE.

---

## E. Withdrawals

### UTX-41: A withdrawal must be **exactly** the full account balance; `0` from a zero-balance registered account is valid
- **Severity**: CONSENSUS-CRITICAL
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
  `ShelleyWithdrawalsMissingAccounts`.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:514-540`;
  `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/CertsSpec.hs:100-149`.

### UTX-42: Withdrawals are validated and drained **before** the certificates, against the pre-CERTS account state
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Shelley through Conway
- **Behaviour**: in Shelley's LEDGER, `testIncompleteAndMissingWithdrawals` runs first, then
  DELEGS receives `certState & certDStateL . accountsL %~ drainAccounts withdrawals`.
  In Conway pv ≤ 10 the same happens inside the CERTS **base case** (the empty-certificate
  case of the right-fold recursion), so it also precedes every certificate. At Conway pv 11
  it moved back up into LEDGER (`hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule`)
  and the failure was split into `ConwayWithdrawalsMissingAccounts` /
  `ConwayIncompleteWithdrawals` instead of the combined `WithdrawalsNotInRewardsCERTS`.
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
  ("Withdraw and unregister staking credential in the same transaction").

### UTX-43: Conway ≥ pv 10 additionally requires every key-hash withdrawal account to be delegated to *some* DRep
- **Severity**: CONSENSUS-CRITICAL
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
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/LedgerSpec.hs:79-206`
  (four cases including the expired-DRep one).

---

## F. Certificates

### UTX-44: Certificates are applied in list order via a right-fold, and each one sees the state after all earlier ones
- **Severity**: CONSENSUS-CRITICAL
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
- **Applies to**: Conway pv 9 (buggy) vs pv 10+ (fixed)
- **Behaviour**: `processDelegationInternal` takes a `preserveIncorrectDelegation` flag set to
  `pvMajor pv < natVersion @10`. When true, re-delegating an existing account to a new DRep
  adds the new reverse delegation **without removing** the old one, so the previous DRep keeps
  a stale delegator in `drepDelegs`. This affects the DRep stake distribution.
  A second pv-9 gate, `hardforkConwayBootstrapPhase`, disables the
  `DelegateeDRepNotRegisteredDELEG` check entirely, so during pv 9 you may delegate to an
  unregistered DRep.
- **Naive-implementation trap**: implementing the correct behaviour for all Conway versions.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:291` and `:325`,
  `:354-368`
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
- **Existing golden data**: `eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/Rules/Deleg.hs:71`
  (property test only).

---

## G. Pointer addresses and Byron addresses

### UTX-48: Pointer addresses stop contributing stake in **Conway**, but remain spendable
- **Severity**: CONSENSUS-CRITICAL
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
  cropped/canonical form). A pointer with `slot = 2^33` → decodes as `Ptr 0 0 0` before pv 9,
  and is a decode error at pv ≥ 9.
- **Existing golden data**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:548-550`
  (backwards-compatible TxOut decoder, "to get rid of bogus pointers from the ledger state in
  Conway").

### UTX-50: Byron outputs and Byron inputs are silently **dropped** from the PlutusV1 script context in Alonzo
- **Severity**: CONSENSUS-CRITICAL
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
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxosSpec.hs:257-291`;
  `eras/conway/impl/golden/translations.cbor`.

---

## H. Dijkstra (pv 12) — every confirmed change relative to Conway

### UTX-52: Dijkstra introduces **sub-transactions**; LEDGER runs SUBLEDGERS first, then ENTITIES, GOV, UTXOW
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Dijkstra
- **Behaviour**: the top-level tx body has a `subTransactions` field (an `OMap` of
  `Tx SubTx era`). `dijkstraLedgerTransition` (a) captures `originalUtxo` and
  `originalAccounts` **before** anything is applied, (b) runs `SUBLEDGERS` over all
  sub-transactions, (c) if phase-2 valid, runs `validateTreasuryValue`,
  `validateAllRefScriptSize`, then `ENTITIES` (which replaces Conway's CERTS and also owns
  withdrawals/direct deposits) and `GOV`, (d) runs `UTXOW` with a **five-field** `UtxoEnv`
  carrying `(slot, pp, pStateAfterSubLedgers, originalCertState, originalUtxo)`.
  A whole family of new rules exists: SUBLEDGER(S), SUBUTXO, SUBUTXOW, SUBCERT(S),
  SUBDELEG, SUBENTITIES, SUBGOV, SUBGOVCERT, SUBPOOL, plus top-level ENTITIES.
  Conway's `CERTS`/`DELEGS` rule names are `VoidEraRule` in Dijkstra.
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
  sub-transactions → reject with `BadInputsUTxO` (twice — see the ImpTest).
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/LedgerSpec.hs:23-83`.

### UTX-53: Dijkstra checks inputs against the UTxO **twice** — original and current
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Dijkstra
- **Behaviour**: `validateBadInputsUTxO originalUtxo allInputs` (spend ∪ collateral ∪
  reference must exist in the *pre-batch* UTxO) **and**
  `validateBadInputsUTxO (utxosUtxo utxos) inputs` (the spend inputs must still be
  unconsumed after the sub-transactions ran) — the latter prevents double-spends between a
  sub-tx and the top-level tx and prevents spending sub-tx outputs.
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

### UTX-54: Dijkstra value conservation is **batch-wide**, plus a second "legacy mode" top-level check
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Dijkstra
- **Behaviour**: `consumed`/`produced` aggregate the top-level body **and every
  sub-transaction body**; fee and certificate deposits are counted **once per batch** (over
  the concatenated cert list, so a pool registered by a sub-tx and re-registered by the top
  tx is charged once). Additionally, when *legacy mode* is on, the top-level tx alone
  (with `subTransactions` cleared) must also balance, reported as
  `ValueNotConservedInLegacyMode`. Legacy mode is set by
  `dsattPlutusLegacyMode = not $ Set.null $ Set.filter (<= PlutusV3) languagesUsed` — i.e.
  the mere presence of a PlutusV1/V2/V3 script anywhere in the batch changes the balancing
  rule for the entire batch. Refunds no longer need the ledger state:
  `dijkstraConsumed pp = getConsumedValue pp (const Nothing)`.
- **Naive-implementation trap**: one conservation equation; or keying legacy mode off the
  top-level tx only.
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
- **Test vector**: a batch balanced overall but *not* at the top level. Without any PlutusV≤3
  script → **accept**. With a PlutusV3 script anywhere in the batch → reject with
  `ValueNotConservedInLegacyMode (Mismatch topConsumed topProduced)`.
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs:235-390`
  (an eight-case matrix of balanced/unbalanced × normal/legacy).

### UTX-55: Dijkstra relaxes withdrawals from "drain exactly" to "≤ balance" (except in legacy mode), and adds a batch-wide cap
- **Severity**: CONSENSUS-CRITICAL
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
  — **both tests are `xit` (pending)**, so this is currently untested.

### UTX-57: Dijkstra — other confirmed rule changes relative to Conway
- **Severity**: VALIDITY (each), CONSENSUS-CRITICAL collectively
- **Applies to**: Dijkstra
- **Behaviour**, each verified in the source:
  1. `PtrPresentInCollateralReturn` — a collateral return output at a pointer address is a
     new predicate failure (`Rules/Utxo.hs:250-261`).
  2. `disjointRefInputs` is **not** called — reference inputs may overlap spend inputs again.
  3. `TooManyCollateralInputs` **is** checked (`Rules/Utxo.hs:454`).
  4. Collateral validation triggers when **any** tx in the batch has redeemers
     (`Rules/Utxo.hs:308-316`).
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
     (`Rules/Utxow.hs:308-317`).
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
  `.../Imp/EntitiesSpec.hs:192-332`, `.../Imp/UtxowSpec.hs:47-213`.

---

## I. Smaller but sharp-edged items

### UTX-58: `shelleyToAllegraUtxoPredFailure` maps `OutputBootAddrAttrsTooBig` to `OutputTooBigUTxO` — **looks like a bug**
- **Severity**: INTEROP
- **Applies to**: Allegra/Mary translation of Shelley UTXO failures
- **Behaviour**: the injection function used by
  `instance InjectRuleFailure "UTXO" Shelley.ShelleyUtxoPredFailure MaryEra`
  translates `Shelley.OutputBootAddrAttrsTooBig outs` into
  `OutputTooBigUTxO outs` even though `AllegraUtxoPredFailure` has its own
  `OutputBootAddrAttrsTooBig` constructor. The types line up only because both carry a
  `NonEmpty (TxOut era)` in this version. Reachability: the Allegra/Mary UTXO rule calls
  `Shelley.validateOutputBootAddrAttrsTooBig` through `runTest`, whose failures go through
  `injectFailure`, so this path **is** live for Allegra/Mary.
- **Naive-implementation trap**: emitting `OutputBootAddrAttrsTooBig` (CBOR tag 10) for
  Allegra/Mary where Haskell emits `OutputTooBigUTxO` (CBOR tag 12).
- **Evidence**: `eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:381-394`
  ```haskell
  shelleyToAllegraUtxoPredFailure = \case
    …
    Shelley.OutputTooSmallUTxO x -> OutputTooSmallUTxO x
    Shelley.UpdateFailure x -> UpdateFailure x
    Shelley.OutputBootAddrAttrsTooBig outs -> OutputTooBigUTxO outs
  ```
- **Consequence if wrong**: `ApplyTxError` mismatch on n2c for Allegra/Mary txs with oversized
  Byron attributes.
- **Test vector**: Mary tx with a Byron output whose attributes exceed 64 bytes → the reported
  failure must be `OutputTooBigUTxO [txOut]` (tag 12), **not** `OutputBootAddrAttrsTooBig`.
- **Existing golden data**: NONE.

### UTX-59: The UTXO rule's assertions are compiled out by default and must **not** be treated as validation
- **Severity**: COSMETIC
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
The constrained-generator UTXO/UTXOW/UTXOS properties are **disabled**
(`libs/cardano-ledger-test/src/Test/Cardano/Ledger/STS.hs:400`, `:421`), and the Dijkstra
CERT deposit/refund specs are `xit`-pending
(`eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/CertSpec.hs:22`, `:53`).

Ground-truth sources that *do* exist and are worth wiring into a differential harness:
* per-era golden transactions: `eras/{shelley,allegra,mary,alonzo,babbage,conway,dijkstra}/impl/golden/tx.cbor`
* Plutus-context translation goldens: `eras/{alonzo,babbage,conway,dijkstra}/impl/golden/translations.cbor`
* CDDL: `eras/*/impl/cddl/data/*.cddl`
* real mainnet tx + ledger state: `libs/cardano-ledger-test/bench/resources/{0,1}_tx.cbor`,
  `{0,1}_ledgerstate.cbor`
* the conformance package `libs/cardano-ledger-conformance` (agda spec cross-check)
