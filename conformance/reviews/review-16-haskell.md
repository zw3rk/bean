# Review of catalogue 16 — Haskell language and library semantics that leak into consensus (HSK-01 .. HSK-25)

Adversarial review of `conformance/catalogue/16-haskell-semantics-leaks.md`, a single agent's
first pass, never previously reviewed.

Ground truth, all read-only and all at the commits the catalogue names:

| repo | commit | used for |
|---|---|---|
| `cardano-ledger` | `a8202cd7f36e7be1029a581c21c75ed85ecabc55` | every ledger citation |
| `ouroboros-consensus` | `0ce94ef215312633d44d049ea1a7e30eb4b3deb6` | `EpochInfo`/`Globals` construction, mempool, `Semigroup ApplyTxError` |
| `cardano-base` | `5d20803c1354d5f89cb3bc70c29f9981127bae2e` | `PackedBytes`, `Hash`, `cardano-slotting`, `cardano-strict-containers` |

The catalogue's `PackedBytes` citations point at the vendored checkout under
`cardano-ledger/dist-newstyle/src/cardano-b_-c0de99f0ccd585cd/cardano-crypto-class/`. That
directory **does exist** and its line numbers are exact as cited; the same instance in the
`cardano-base` working tree is four lines later. Both were read.

Every `file:line` in all 25 findings was opened. Method for each finding was two-part: confirm
the instance/type at the cited line, then trace the path from that Haskell detail to the claimed
observable outcome hop by hop, independently of the finding's own reasoning.

## Verdict summary

| Bucket | Count | Ids |
|---|---:|---|
| Total reviewed | 25 | HSK-01 .. HSK-25 |
| CONFIRMED | 6 | HSK-04, HSK-11, HSK-15, HSK-17, HSK-22, HSK-25 |
| CORRECTED | 16 | HSK-01, HSK-02, HSK-03, HSK-05, HSK-06, HSK-07, HSK-09, HSK-10, HSK-12, HSK-13, HSK-16, HSK-18, HSK-19, HSK-20, HSK-21, HSK-23, HSK-24 |
| REFUTED (whole finding) | 1 | HSK-08 |
| UNVERIFIABLE | 0 | partial items listed in the last section |
| DUPLICATE of an existing finding | 2 | HSK-08 (of SCR-46), HSK-12 (of FEE-38 / UTX-16 / RUL-03) |

Note: HSK-24 appears in CORRECTED, and HSK-14's *headline observable* is refuted while the
finding as a whole is corrected rather than deleted; counts above put each id in exactly one
bucket, with HSK-14 under CORRECTED.

**Chains that broke: 7.** HSK-02 (one of two cited consumers), HSK-08 (entirely), HSK-09
(the verdict-change half), HSK-14 (the headline observable), HSK-16 (the zero-`sigma` and
`deleteFindMin` halves), HSK-18 (the `MonadFail Maybe` half), HSK-20 (the reachable-underflow
half). In each case the Haskell detail is real and the path from it to an observable outcome
does not survive tracing.

**HSK-01's reach held**, with one correction and one addition — see the reach audit. Every
claimed consumer of the hash ordering inherits it. The consequence paragraph over-states one
link (`TxId` of a *received* transaction is not affected) and under-states another (the
overlay-schedule genesis-key selection is the sharpest consensus consumer and is cited
without a `file:line`).

The three most important corrections:

1. **HSK-08 is refuted and is a duplicate.** `SCR-46`
   (`05-plutus-ledger-integration.md:1716-1717`) already documents the identical mechanism,
   was verified on 2026-09-03, and was explicitly **re-graded to COSMETIC because the
   observable is unreachable**. HSK-08 reverses that re-grading without engaging with it, and
   the re-grading is right: `validateOutsideForecast` (`Alonzo/Rules/Utxo.hs:390-397`, run at
   `:539`) pre-empts `TimeTranslationPastHorizon` using the *same* extended `EpochInfo` the
   translation uses, and `BadInputsUTxO` pre-empts `TranslationLogicMissingInput`. HSK-08's
   own test vector is rejected by the reference node with `OutsideForecast`, not accepted.
   Its claim that this "re-grades `UTX-30` from INTEROP to a verdict change" is therefore
   wrong — though `UTX-30`'s test vector does contain a separate factual error (below).
2. **HSK-09's accept/reject claim breaks at the last hop.** The STS interpreter really does
   thread mutated state past failed predicates, but `applySTSOptsEither`
   (`libs/small-steps/src/Control/State/Transition/Extended.hs:604, 608`) and
   `applyBlockEither` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Validation.hs:157-158`)
   both **discard the state whenever the failure list is non-empty**. The half-applied state
   never escapes the transition. Only the failure *list* is observable, so the severity is
   INTEROP, not CONSENSUS-CRITICAL.
3. **HSK-02's cited Ratify consumer does not use the instance, and its test vector does not
   discriminate at the only consumer that does.** `Ratify.hs:130/175/235` all compare
   `acceptedRatio >= unboundRational r` — a `Ratio Integer` comparison; the hand-written
   `Ord (BoundedRatio b Word64)` never runs there. The one real consumer is
   `Map (PParamsUpdate era) Word64` in `Ppup.hs:218`, where only *equality* is observable
   (order is never read). The catalogue's vector shows an inverted ordering, which changes
   nothing there. A **collision** vector is needed and is supplied below.

---

## Path verification

Legend for "path holds": ✔ every hop holds; ◑ the mechanism holds but at least one claimed
consumer or consequence does not; ✘ the path does not reach an observable outcome.

| id | Haskell detail (confirmed at) | claimed observable | path | shortest input that exhibits it |
|---|---|---|---|---|
| HSK-01 | `instance Ord (PackedBytes n)` compares `Word64`s loaded big-endian — unsigned (`cardano-base/cardano-crypto-class/src/Cardano/Crypto/PackedBytes.hs:84-91`; vendored copy `:80-87`) | wire order of hash-keyed `Set`/`Map`; redeemer indices; overlay genesis key | ◑ | two `TxIn`s, `TxId = 0x7f00…00` and `0x8000…00`, both `TxIx 0`: `getSpendingScriptsNeeded` gives `Spending 0` to the `0x7f…` input. A signed comparator swaps them. |
| HSK-02 | `instance Integral a => Ord (BoundedRatio b a)` promotes to `Rational` (`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:295-304`) | PPUP vote tally / governance threshold | ◑ | two genesis PPUP proposals with `ppuD = 1 % 3` and `ppuD = 9223372036854775809 % 9223372036854775811`. Cross-products differ by exactly `2^64`, so a `long` cross-multiply reports EQ and merges two proposals into one tally key. |
| HSK-03 | `Ord Reward` ignores `rewardAmount` and inverts `Ord RewardType` (`libs/cardano-ledger-core/src/Cardano/Ledger/Rewards.hs:69-83`) | `Set Reward` collapses; `RewardUpdate` element order | see cluster note | `Set.fromList [Reward MemberReward P (Coin 10), Reward MemberReward P (Coin 20)]` has size 1 and carries `Coin 20`. |
| HSK-04 | `ExUnits` has no `Ord`; `OrdExUnits`'s is lexicographic (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:104-106, 145-168`) | `ExUnitsTooBigUTxO` accept/reject | ✔ | `maxTxExUnits = {mem 14_000_000, steps 10_000_000_000}`, tx total `{mem 1, steps 10_000_000_001}`. Pointwise rejects; lexicographic accepts. |
| HSK-05 | `Eq`/`Ord CostModel` skip `cmEvalCtx` (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:105-131`) | PPUP quorum on `Map (PParamsUpdate era) Word64` | see cluster note | two genesis keys submitting the same `cmValues` list with quorum 2. |
| HSK-06 | `DRep` derives `Ord` key-hash-first; `Credential` script-first (`libs/cardano-ledger-core/src/Cardano/Ledger/DRep.hs:67-72` vs `Credential.hs:98-101`) | `reDRepDistr` byte order; `GetDRepStakeDistr` reply | see cluster note | `Set.toList (Set.fromList [DRepScriptHash h, DRepKeyHash h'])` = `[DRepKeyHash h', DRepScriptHash h]` for any `h, h'`. |
| HSK-07 | `Data.Map.union` is left-biased; `Ppup.hs:58` imports the lazy module | PPUP proposal supersession; genesis delegation; cost models | see cluster note | genesis key `G` proposes `minFeeA = 44` then `45` in the same epoch; `sgsCurProposals ! G` must carry 45. |
| HSK-08 | `Foldable (Either e)` makes `mapM_ f (Left …)` a no-op (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:175-187`) | Alonzo accepts a tx with zero scripts run | ✘ | none exists — see Broken chains. |
| HSK-09 | `runClause (Predicate …)` returns the placeholder on failure; `SubTrans` returns `next ss` regardless (`libs/small-steps/src/Control/State/Transition/Extended.hs:703-708, 713-723, 744-757`) | different failure set *and* verdict | ◑ | Shelley `RetirePool` for an unregistered pool with an out-of-range epoch → both `StakePoolNotRegisteredOnKeyPOOL` and `StakePoolRetirementWrongEpochPOOL`. Verdict identical. |
| HSK-10 | failures prepended two different ways (`Extended.hs:708` vs `:721`, `concatMap snd` at `:753`); CERTS right-recursion (`Conway/Rules/Certs.hs:251-255`) | `ApplyTxError` byte order in `MsgRejectTx` | ◑ | Shelley tx failing `ValueNotConservedUTxO` then `OutputTooSmallUTxO` → wire list `[OutputTooSmallUTxO, ValueNotConservedUTxO]`. |
| HSK-11 | `ConwayTxInfoResult` fields carry no bang, comment "Fields must be kept lazy" (`Conway/TxInfo.hs:159-163`, `mkTxInfoResult` `:176-180`) | Conway governance tx rejected by an eager port | ✔ | Conway tx with one PlutusV3 spending script and one `VotingProcedure`, no V1/V2 scripts. |
| HSK-12 | `getMinFeeTxUtxo` discards the `UTxO` in five eras, uses it in Conway/Dijkstra (`libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:285`; `Conway/UTxO.hs:134, 149-170`) | `FeeTooSmallUTxO` divergence | ✔ | Conway tx with one reference input carrying a 1000-byte reference script, `minFeeRefScriptCostPerByte = 15`. |
| HSK-13 | Conway's instance is `getWitsVKeyNeeded _ = getConwayWitsVKeyNeeded` (`Conway/UTxO.hs:132, 172-194`) | missing/spurious `MissingVKeyWitnessesUTXOW` | ◑ | Conway tx with one `DRepVoter (KeyHashObj kh)` vote and no certificates; omit `kh`'s witness. |
| HSK-14 | `type instance EraRule "UTXO" MaryEra = Allegra.UTXO MaryEra` (`Mary/Era.hs:71`) with differing `EraUTxO` instances | unchecked minting in Mary | ✘ | none in Haskell — the check *is* era-parameterised. See Broken chains. |
| HSK-15 | `ExUnits` wraps `ExUnits' Natural`; decoder bounds each field at `maxBound :: Int64` (`Plutus/ExUnits.hs:104-106, 208-230`) | per-tx/per-block ExUnits limit bypassed | ✔ | Conway tx, two Plutus-locked inputs, redeemers `ConwaySpending (AsIx 0)` and `ConwaySpending (AsIx 1)`, each `ExUnits 9223372036854775807 1`. Sum is `2^64 − 2`; a Java `long` gives `mem = −2`. |
| HSK-16 | `error` inside lens bodies; forcing is deferred (`libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:428, 437, 456-458, 681`) | eager throw vs deferred throw | ◑ | `TxOut` with `coinTxOutL .~ Coin (2^64)` on the already-compact branch: assignment succeeds, `seq` throws. |
| HSK-17 | `merge` is a left fold that conses (`Alonzo/Plutus/Evaluate.hs:175-185`) | `FailedUnexpectedly` list order on the wire | ✔ | Conway tx with two failing V3 scripts, `Spending 0` and `Minting 0` → failure list is **minting first**. |
| HSK-18 | `F.find` over `Map` folds values in ascending key order (`Shelley/Rules/Ppup.hs:170-175`) | which `ProtVer` appears in `PVCannotFollowPPUP` | ◑ | two genesis keys `G₁ < G₂` proposing `ProtVer 9 0` and `ProtVer 7 0` against current `ProtVer 2 0` → Haskell reports `9 0`. |
| HSK-19 | policy offsets ascending, asset-name offsets **descending**, entries `sortOn` (stable) by asset-name offset (`Mary/Value.hs:591-712`, `from` at `:741-796`) | `from . to` lossy; on-disk UTxO bytes | ◑ | `MaryValue (Coin 0)` with `{P ↦ {"" ↦ 1, "\xff" ↦ 2}}`; assert `from (fromJust (to v)) == v`. Plus a second vector for the `sortOn` half (below). |
| HSK-20 | `CompactForm Coin` derives `Semigroup` via `Sum Word64` (`libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:147-154`, `via Sum Word64` at `:151`) | wrapping vs exception on underflow | ◑ | `subtractCompactCoin (CompactCoin 5) (CompactCoin 3) = CompactCoin 18446744073709551614` (arithmetic correct as written); no *reachable* consumer outside Dijkstra SUBENTITIES. |
| HSK-21 | `NonZero` derives `EncCBOR` from the wrapped type but hand-writes `DecCBOR` (`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes/NonZero.hs:76-78, 102-110`) | Dijkstra `PParamsUpdate` decode divergence | ✔ | Dijkstra `PParamsUpdate` CBOR `a1 18 24 00` (`{36: 0}`) — reference node fails to decode. |
| HSK-22 | `ApplyTxError` derives `Semigroup` from `NonEmpty` (`Shelley/API/Mempool.hs:326-328`) | `MsgRejectTx` failure-list length and order | ✔ | an Alonzo+ tx exceeding both `maxTxSize` and `maxTxExUnits` → 2-element list via `txMeasureAlonzo`'s `<*>` (`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:602`). |
| HSK-23 | `Duration` derives `Num, Integral, Real, Enum`; `(-*)` absolute, `(+*)` wraps, `(*-)` clamps (`libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:46-64`) | slot/epoch boundary arithmetic | ◑ | `SlotNo 3 -* SlotNo 10 = Duration 7`; `SlotNo 3 *- Duration 10 = SlotNo 0`; `SlotNo maxBound +* Duration 1 = SlotNo 0`. The one reachable divergence is `Deleg.hs:442-445` on a short-epoch network. |
| HSK-24 | `fromIntegral @Word32 @Int` is a widening on 64-bit (`Alonzo/TxBody.hs:550-577`) | `RedeemerPointerPointsToNothing` vs a negative array index | ◑ | Babbage/Conway tx with redeemer key `[0, 3000000000]` (`82 00 1a b2d05e00`). Java `int` reaches `elemAt(-1294967296)`. |
| HSK-25 | `RequireMOf`'s `M` is a 64-bit `Int`; `isValidMOf n Empty = n <= 0` (`Allegra/Scripts.hs:183-184, 242, 483-497`) | unsatisfiable script becomes always-true | ✔ | script `[3, 4294967296, [[0, <keyhash>]]]` with **no** witnesses. Haskell False; a Java `int` field truncates to `0` and returns True. |

---

## Broken chains

Findings whose Haskell detail is real and whose path does not survive tracing.

### HSK-08 — the whole chain, and it is already catalogued as unreachable

The mechanism is exact. `plutusScriptsWithContextStAnnTx` returns
`Either (NonEmpty (CollectError era)) [PlutusWithContext]` (`Alonzo/Tx.hs:563`); the filter and
the `mapM_` are verbatim at `Alonzo/Rules/Utxos.hs:175-187` (the catalogue cites `:174-186`,
one line early); `AlonzoContextError` has exactly the two constructors claimed, at
`Alonzo/Plutus/TxInfo.hs:244-247` (exact); Babbage's contrasting `?!:` is at
`Babbage/Rules/Utxos.hs:143` (exact). `Foldable (Either e)` does make `mapM_ f (Left …)` a no-op.

The path breaks at the last hop: *can a transaction reach `UTXOS` with an all-`BadTranslation`
collect-error list and otherwise pass?*

- `TranslationLogicMissingInput txIn` requires an input outside the UTxO, which
  `validateBadInputsUTxO` rejects in the same `UTXO` rule. The transaction is never accepted.
- `TimeTranslationPastHorizon` requires the validity interval's upper bound to fail
  `epochInfoSlotToUTCTime`. That is exactly what `validateOutsideForecast` tests:

  ```haskell
  -- eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:390-397
  validateOutsideForecast ei slotNo sysSt tx =
    case tx ^. bodyTxL . vldtTxBodyL of
      ValidityInterval _ (SJust ifj)
        | not . null $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL ->
            let ei' = unsafeLinearExtendEpochInfo slotNo ei
             in failureUnless (isRight (epochInfoSlotToUTCTime ei' sysSt ifj)) $ OutsideForecast ifj
      _ -> pure ()
  ```

  run unconditionally at `Alonzo/Rules/Utxo.hs:539`. Crucially the two use the **same**
  `EpochInfo`: `ltiEpochInfo` is populated with `unsafeLinearExtendEpochInfo slot ei` at
  `Alonzo/Rules/Ledgers.hs:129` and `Alonzo.hs:88`, and `slotToPOSIXTime` is
  `… <$> epochInfoSlotToUTCTime ei sysS s`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/TxInfo.hs:169-171`) — the same primitive
  `validateOutsideForecast` calls. Any transaction whose upper bound fails to translate has a
  `SJust` upper bound and non-empty redeemers (it has a Plutus script), so `OutsideForecast`
  fires and the transaction is rejected.

The catalogue's own test vector ("an Alonzo transaction with `IsValid True`, one Plutus V1
spending script, and a validity interval whose upper bound is beyond the epoch forecast
horizon") therefore yields `OutsideForecast`, not a successful `UTXOS` transition.

**This is also a duplicate.** `SCR-46` (`05-plutus-ledger-integration.md:1716`) documents the
same `mapM_`-over-`Left` mechanism, cites the same `Utxos.hs:175`, and its severity line reads:

> COSMETIC for the "Alonzo silently skips" half (re-graded by the 2026-09-03 review: that half
> is unreachable — both `AlonzoContextError` constructors are pre-empted by phase-1 checks,
> `TranslationLogicMissingInput` by `BadInputsUTxO` and `TimeTranslationPastHorizon` by
> `OutsideValidityIntervalUTxO`/`OutsideForecast`, `Alonzo/Rules/Utxo.hs:379-398`)

HSK-08 reverses a completed re-grading without citing it. Recommendation: delete HSK-08, or
reduce it to a cross-reference to SCR-46 recording only the `Foldable (Either e)` language fact
as a porting note with COSMETIC severity.

### HSK-09 — the verdict-change half

Hops 1-6 all hold (see the corrections section for exact lines). Hop 7 breaks:

```haskell
-- libs/small-steps/src/Control/State/Transition/Extended.hs:601-608
        EPDiscard -> r1 <&> \case
            (st, []) -> Right st
            (_, pf : pfs) -> Left $ pf :| pfs
        EPReturn -> r1 <&> \case
            ((st, []), evts) -> Right (st, evts)
            ((_, pf : pfs), _) -> Left $ pf :| pfs
```

The state is discarded whenever the failure list is non-empty, in both event modes, and
`applySTS = applySTSOptsEither defaultOpts` (`:610-616`). The block path is the same:
`applyBlockEither` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Validation.hs:157-158`)
returns `Left $ BlockTransitionError …` on any failure. So the half-applied state never leaves
the transition, and a non-empty failure list is a rejection in any implementation. What differs
is the failure *list*, which is CBOR-visible — INTEROP, not CONSENSUS-CRITICAL.

The Conway `RegDRepTxCert`-plus-vote vector is additionally vacuous: if the registration fails
because the DRep is *already* registered, the DRep is present in the unmodified state too, so
`GOV` accepting the vote demonstrates nothing about half-applied state.

### HSK-14 — the headline observable

Every citation is exact, including the five `VoidEraRule` lines at `Conway/Era.hs:72, 78, 84,
90, 96`. But hop 5 breaks: `validateValueNotConservedUTxO` is parametric in `era`
(`Shelley/Rules/Utxo.hs:513-527`), so at `era ~ MaryEra` the dictionary supplies
`getConsumedMaryValue`/`getProducedMaryValue` and the `==` is a pointwise `MaryValue`
comparison. **The value-conservation check is genuinely era-parameterised.** There is no
Haskell input that produces "unchecked minting in Mary"; the claim is a hypothesis about a Java
`extends` port, which is a porting-design warning, not a language-semantics leak. The finding
concedes as much ("the Haskell is right").

One genuinely observable corollary the finding misses and which would justify keeping it:
because Mary's UTXO rule *is* Allegra's, Mary's `PredicateFailure` type is
`AllegraUtxoPredFailure MaryEra` (`Allegra/Rules/Utxo.hs:74`, encoder `:352`, decoder `:372`).
Mary's ledger errors therefore serialise with Allegra's constructor tags — Mary reports
`OutsideValidityIntervalUTxO` and never Shelley's `ExpiredUTxO`. That is wire-visible over the
mempool and local-state-query protocols.

### HSK-16 — the zero-`sigma` and `deleteFindMin` halves

Both call sites of the unguarded division are dominated by `f <= cost`:
`calcStakePoolOperatorReward` is reached only from `Rewards.hs:366`, where
`sigma = poolTotalStake %? totalStake` (`:393`); a zero `poolTotalStake` makes
`mkApparentPerformance` return `0` on its *first* guard (`:93`), so `poolR = Coin 0`, so
`f <= cost` fires at `:123` and `:125` is dead. `calcStakePoolMemberReward` is reached from
`:321` with the same `Coin 0`. Independently, a zero-stake pool cannot appear in `BlocksMade`.
The only unguarded caller is `PoolRank.hs:430` (`calcNonMyopicMemberReward`), which is query
code.

`Set.deleteFindMin ∅` in `containers` returns a *lawful pair* whose first component is `error`,
so `Data.Map.Strict.map` at `Rewards.hs:180` forces only the pair constructor and does not
throw. The throw is one line later, at `:181`. And `filterRewards`'s input is built only from
non-empty sets (`LedgerState/IncrementalStake.hs:169`), so neither is reachable.

### HSK-18 — the `MonadFail Maybe` half

The `do` block is in `Maybe` and the pattern is failable, as claimed. But the branch is
unreachable:

```haskell
-- eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:313-318
hasLegalProtVerUpdate pp ppu =
  case ppu ^. ppuProtocolVersionL of
    SNothing -> True
    SJust newProtVer -> pvCanFollow (pp ^. ppProtocolVersionL) newProtVer
```

`not . hasLegalProtVerUpdate pp` is `False` for every proposal whose `ppuProtocolVersion` is
`SNothing`, so `F.find` can never return one, so the `SJust` pattern cannot fail. The
catalogue's test vector requires "Construct `hasLegalProtVerUpdate` to be `False` for both",
which is impossible — it is a total function, not a parameter. The iteration-order half of the
finding is confirmed; the "raised failure where the reference node raises none" half is refuted.

### HSK-20 — the reachable-underflow half

`subtractCompactCoin` has exactly one consumer in either repo: `applyWithdrawals`
(`libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:291`). Its two non-test call
sites are both Dijkstra. `Dijkstra/Rules/Entities.hs:294` is pre-guarded at `:288` by
`validateWithdrawals`, which runs `withdrawalsThatExceedAccountBalance` (`Account.hs:228`) and
fails the rule first, so `amount <= source` is established. All pre-Dijkstra eras use
`drainAccounts` (`Account.hs:278 = \_ _ -> mempty`), which never subtracts — there is **no
deposit-refund call site at all**. The one unguarded site is `Dijkstra/Rules/SubEntities.hs:263`,
in a future era, and it maps `ExceededBalancesInWithdrawals _ -> impossible` at `:325`.

### HSK-02 — the Ratify consumer

`Ratify.hs:259-283` is the body of `dRepAcceptedRatio`, which returns `Rational`. Every
threshold comparison in that module is `acceptedRatio >= unboundRational r`
(`Ratify.hs:130`, `:175`, `:235`), i.e. `Ord (Ratio Integer)` after promotion; and `r == minBound`
uses the derived structural `Eq`. The hand-written `Ord (BoundedRatio b Word64)` is never
exercised there. Grep over `libs/*/src` and `eras/*/impl/src` finds **no** `Map` or `Set` keyed
on any interval type, and the only use of `Ord (PParamsUpdate era)` is
`Ppup.hs:218`. That single consumer survives, but only through equality — see Corrections.

---

## HSK-01 reach audit

Each claimed consumer, checked to the leaf comparator.

**The base instance.** `instance Ord (PackedBytes n)` at
`cardano-base/cardano-crypto-class/src/Cardano/Crypto/PackedBytes.hs:84-91` (vendored copy
`:80-87` — the catalogue's citation, exact). `PackedBytes28` holds three `Word64` and one
`Word32`; `PackedBytes32` holds four `Word64` (`PackedBytes.hs:58-71`) — the catalogue's
description is exact. Big-endian load confirmed: `packBytes28` at `:209-217`
(`indexWord64BE ×3`, `indexWord32BE ×1`) and `packBytes32` at `:219-227` (vendored `:168-176`
and `:178-186`, as cited). `packBytes` (`:229-247`) dispatches sizes 8/28/32 to the packed
constructors and only falls through to `PackedBytes#` for other sizes — so **every Cardano hash
takes the word-wise path**: `type HASH = Blake2b_256` (`Hashes.hs:119`, `SizeHash = 32`,
`cardano-base/.../Hash/Blake2b.hs:32`) and `ADDRHASH = Blake2b_224` (`SizeHash = 28`, `:27`).
The `PackedBytes#` fallback compares `unpackBytes`, i.e. `Ord ShortByteString`, which is
`memcmp` semantics and therefore unsigned — stated here as a `bytestring` library fact, not
verified against its source (see the caveat at the end).

| claimed consumer | inherits the ordering? | `file:line` |
|---|---|---|
| `Hash h a` | **yes** — `newtype Hash h a = UnsafeHashRep (PackedBytes (SizeHash h))` `deriving (Eq, Ord, …)` | `cardano-base/.../Crypto/Hash/Class.hs:112-113` (vendored `:110-111`, as cited) |
| `SafeHash i` | **yes** — `newtype SafeHash i = SafeHash (Hash.Hash HASH i)` with `Ord` in the deriving list | `libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:303-307` |
| `TxId` | **yes** — `newtype TxId = TxId {unTxId :: SafeHash EraIndependentTxBody}` `deriving (Show, Eq, Ord, Generic)` | `libs/cardano-ledger-core/src/Cardano/Ledger/TxIn.hs:64-65` |
| `TxIn` | **yes** — `data TxIn = TxIn !TxId !TxIx deriving (Generic, Eq, Ord, Show)`; `TxId` first | `TxIn.hs:69-70` |
| `ScriptHash` | **yes** — `newtype ScriptHash = ScriptHash (Hash.Hash ADDRHASH …) deriving (Show, Eq, Ord, Generic)` | `Hashes.hs:169-171` |
| `KeyHash r` | **yes** — `newtype KeyHash (r :: KeyRole) = KeyHash {unKeyHash :: Hash.Hash ADDRHASH (VerKeyDSIGN DSIGN)} deriving (Show, Eq, Ord)` | `libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Internal.hs:135-137` |
| `PolicyID` | **yes** — `newtype PolicyID = PolicyID {policyID :: ScriptHash}` with `Ord` in the deriving list | `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:137-151` |
| `DataHash` | **yes** — `type DataHash = SafeHash EraIndependentData` | `Hashes.hs:144` |
| `TxAuxDataHash` | **yes** — `newtype TxAuxDataHash = TxAuxDataHash {unTxAuxDataHash :: SafeHash …} deriving (Show, Eq, Ord, …)` | `Hashes.hs:222-225` |
| `VRFVerKeyHash r` | **yes** — `deriving (Show, Eq, Ord)` over `Hash.Hash HASH KeyRoleVRF` | `Hashes.hs:196-198` |
| `GenDelegPair` | **yes** — `deriving (Show, Eq, Ord, Generic)` over `(KeyHash GenesisDelegate, VRFVerKeyHash GenDelegVRF)` | `Hashes.hs:232-236` |
| `Credential kr` | **yes** — `deriving (Show, Eq, Generic, Ord)` over `ScriptHashObj \| KeyHashObj`; constructor rank first, hash as tiebreaker | `libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:98-101` (exact) |
| `AccountAddress` | **yes** — `deriving (Show, Eq, Generic, Ord, …)` over `(Network, AccountId)`, `AccountId` wrapping `Credential Staking` | `libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:183-191` |
| `Voter` | **yes** — `deriving (Generic, Eq, Ord, Show)` over two `Credential`s and a `KeyHash StakePool` | `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:351-355` |
| `DRep` | **yes** — `deriving (Show, Eq, Ord, Generic, …)`; `KeyHash \| ScriptHash \| AlwaysAbstain \| AlwaysNoConfidence` | `libs/cardano-ledger-core/src/Cardano/Ledger/DRep.hs:67-72` (exact) |
| `GovActionId` | **yes** — `deriving (Generic, Show, Eq, Ord)` over `(TxId, GovActionIx)`, `TxId` first | `Conway/Governance/Procedures.hs:174-178` |
| `Reward` | **yes, as tiebreaker** — hand-written `Ord` compares `rewardType` first, then `rewardPool :: KeyHash StakePool` | `libs/cardano-ledger-core/src/Cardano/Ledger/Rewards.hs:69-83` |

**The four claimed consequences.**

1. *"the byte order of every `Set` and `Map` field on the wire"* — **holds.**
   `encodeMap encodeKey encodeValue m = let mapEncoding = Map.foldMapWithKey … m` at
   `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:402-403`, and
   `encodeSet encodeValue f = let foldableEncoding = foldMap' encodeValue f` at `:479-481`.
   Both fold in ascending `Ord` order.
2. *"every redeemer pointer index assigned by `zipAsIxItem`"* — **holds.**
   `zipAsIxItem xs f = zipWith … (toList xs) [0 ..]` at `Alonzo/UTxO.hs:364-367` (cited
   `:364-368`), applied to `Set TxIn` at `:378`, `Map.keys` of withdrawals at `:392`, and
   `Set PolicyID` (`mintedTxBodyF`, `Mary/TxBody.hs:74-75`) at `:409` — all three cited lines
   exact. `Set.lookupIndex`/`Map.lookupIndex`/`Set.elemAt`/`Map.elemAt` in the `Indexable`
   instances are at `Alonzo/TxBody.hs:550-577`, exactly the cited range.
3. *"`Set.elemAt` in the Shelley overlay-schedule genesis-key selection"* — **holds, and is the
   sharpest consumer.** The catalogue asserts this with **no `file:line`**. It is
   `libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:331`:
   `getAtIndex gs i = if i < length gs then ActiveSlot (Set.elemAt i gs) else NonActiveSlot`,
   inside `classifyOverlaySlot` (`:314-332`) whose `gkeys :: Set (KeyHash GenesisRole)` is
   `Map.keysSet genDelegs` (`:256`). The index is a slot arithmetic result, so the *set order*
   decides which genesis key is expected to sign an overlay slot. A wrong comparator rejects
   valid OBFT blocks throughout the decentralisation period. This deserves its own citation and
   a dedicated test vector.
4. *"the ordering of every Plutus `txInfo` list built from `Set.toList` / `Map.toList`"* —
   **holds**, e.g. `forM (Set.toList (txBody ^. inputsTxBodyL)) …` at
   `Alonzo/Plutus/TxInfo.hs:145`.

**One correction to the consequence paragraph.** The finding says "every `Set`/`Map` field
re-encodes in a different order → a different TxBody hash → a different `TxId` → a different
block body hash". For a *received* transaction that is false: `txIdTxBody = TxId . hashAnnotated`
(`libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:667`) and `hashAnnotated` hashes
`originalBytes` (`Hashes.hs:348-352, 371-375`), i.e. the bytes as they arrived — the
`MemoBytes` behaviour that `JAVA-TRAPS.md` §6 already governs. A wrong comparator changes the
`TxId` only of transactions the node *constructs* (forging, mempool assembly, era translation).
The consequences that do bite on the validation path are the redeemer indices, the overlay
genesis key, the `txInfo` list order, and ledger-state / query serialisation.

**JAVA-TRAPS §0.** Its snippet cites
`cardano-base/cardano-crypto-class/src/Cardano/Crypto/PackedBytes.hs:85-92`. The instance head
is at **84**; 85-90 is the body, 91 is the `INLINE` pragma and 92 is blank. Should read
`:84-91`. Its "50.3% of 200 000 random pairs" is consistent with the closed form
`2·128·128 / (256·255) = 50.196%` (sampling s.e. ≈ 0.11%). No change needed there.

---

## Corrections

### HSK-01 — the consequence over-states the `TxId` link

- **Claim** (Consequence if wrong): "every `Set`/`Map` field re-encodes in a different order →
  a different TxBody hash → a different `TxId` → a different block body hash."
- **Truth**: `Core.hs:667` `txIdTxBody = TxId . hashAnnotated`; `Hashes.hs:352`
  `makeHashWithExplicitProxys _ x = SafeHash $ Hash.castHash (Hash.hashWith originalBytes x)`.
  For a decoded transaction the hash is over the received bytes.
- **Replacement text**:
  > **Consequence if wrong**: every `Set`/`Map` field re-encodes in a different order. For a
  > transaction the node *constructs* (forging, mempool assembly, era translation) that is a
  > different TxBody hash → a different `TxId` → a different block body hash. For a
  > *received* transaction it is not: `txIdTxBody = TxId . hashAnnotated` (`Core.hs:667`) hashes
  > `originalBytes` (`Hashes.hs:348-352`), the bytes as they arrived (`JAVA-TRAPS.md` §6).
  > Independently, and on the validation path: redeemer indices shift → `MissingRedeemers` /
  > `ExtraRedeemers`, or the wrong redeemer is handed to the right script and phase-2 validity
  > flips; the overlay-schedule genesis key changes, so valid OBFT blocks are rejected; and the
  > Plutus `txInfo` input/withdrawal lists are handed to scripts in a different order.

### HSK-01 — the overlay-schedule reach needs a citation and a vector

- **Claim**: "`Set.elemAt` in the Shelley overlay-schedule genesis-key selection" — no
  `file:line` given.
- **Truth**: `libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:331`,
  reached from `:263` via `lookupInOverlaySchedule` with
  `gkeys = Map.keysSet genDelegs` (`:256`).
- **Replacement text** (add to Evidence):
  > Overlay-schedule site:
  > `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:321-332`
  > ```haskell
  > classifyOverlaySlot firstSlotNo gkeys dval ascValue slot =
  >   if isActive
  >     then let genesisIdx = (position `div` ascInv) `mod` fromIntegral (length gkeys)
  >           in gkeys `getAtIndex` genesisIdx
  >     else NonActiveSlot
  >   where getAtIndex gs i = if i < length gs then ActiveSlot (Set.elemAt i gs) else NonActiveSlot
  > ```
  > with `gkeys = Map.keysSet genDelegs :: Set (KeyHash GenesisRole)` at `:256`. A third test
  > vector: two genesis keys `G_a = 0x7f00…`, `G_b = 0x8000…` and an active overlay slot whose
  > `genesisIdx` is 0 — Haskell expects `G_a` to sign; a signed comparator expects `G_b`, so
  > every overlay block in that slot is rejected with `WrongGenesisColdKeyOVERLAY`.

### HSK-02 — the Ratify citation points at a function that does not use the instance

- **Claim**: "A site where the order decides an outcome: `…/Conway/Rules/Ratify.hs:259-283`
  (accepted-ratio compared against a `UnitInterval` threshold)".
- **Truth**: `Ratify.hs:259-283` is the body of `dRepAcceptedRatio :: … -> Rational`. The
  comparisons are `Ratify.hs:130` (`acceptedRatio >= unboundRational r`), `:175`, `:235` — all
  after promotion to `Rational`, so `Ord (Ratio Integer)` decides them.
- **Replacement text**:
  > A site where the order decides an outcome:
  > `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:214-224`
  > (`Map (PParamsUpdate era) Word64`, whose key `Ord` reaches these fields). Note the
  > *non*-site: Conway's ratification thresholds are **not** compared through this instance —
  > `Ratify.hs:130`, `:175` and `:235` all read
  > `acceptedRatio >= unboundRational r`, promoting the threshold to `Rational` first, so the
  > comparison there is `Ord (Ratio Integer)` and cannot overflow. Grep over `libs/*/src` and
  > `eras/*/impl/src` finds no `Map` or `Set` keyed on any interval type, and `Ppup.hs:218` is
  > the only use of `Ord (PParamsUpdate era)` in the tree.

### HSK-02 — the test vector does not discriminate at the surviving consumer

- **Claim**: "`a = 9223372036854775807 % 18446744073709551615` … and
  `b = 9223372036854775806 % 18446744073709551615`. Correct: `a > b`." and "Simpler boundary
  that still overflows: `a = 1 % 3`, `b = 6148914691236517204 % 18446744073709551611`."
- **Truth**: the first pair does invert under a wrapping cross-multiply (products
  `2^63+1` and `2^63+2` mod `2^64`), but an inversion is unobservable at `Ppup.hs:218`: the map's
  key *order* is never read (`Map.keys consensus` is pattern-matched to exactly one element at
  `Ppup.hs:225`), so only an EQ **collision** changes the tally. The second pair does not even
  invert: products are `18446744073709551611` and `18446744073709551612`, and the true order is
  also `a < b`. A collision vector is needed.
- **Replacement text**:
  > **Test vector**: `a = 1 % 3` and `b = 9223372036854775809 % 9223372036854775811`
  > (`(2^63+1) / (2^63+3)`, coprime, in `[0,1]`, so both are decodable in-range
  > `UnitInterval`s). Cross-products: `1 × (2^63+3) = 9223372036854775811` and
  > `(2^63+1) × 3 = 27670116110564327427`. Their difference is exactly `2^64`, so a `long`
  > cross-multiplication yields **identical** bit patterns and reports `EQ`, while the ledger
  > reports `LT`. Put those two values in `ppuD` on two different genesis keys' PPUP proposals
  > with `quorum = 2`: Haskell sees two distinct `Map (PParamsUpdate era) Word64` keys, each
  > with tally 1, and enacts nothing; a `long` cross-multiplying implementation merges them into
  > one key with tally 2 and **enacts a parameter update that never reached quorum**.
  > An ordering-only vector — e.g. `a = 9223372036854775807 % 18446744073709551615` versus
  > `b = 9223372036854775806 % 18446744073709551615`, which a wrapping multiply inverts — is
  > *not* observable at this consumer, because `votedFuturePParams` reads only key identity, not
  > key order (`Ppup.hs:225`, `[ppu] <- Just $ Map.keys consensus`).

### HSK-07 — two rules import the lazy `Data.Map`, not one

- **Claim**: "Note that `Ppup.hs:58` imports `qualified Data.Map as Map` — the **lazy** module —
  unlike almost every other rule".
- **Truth**: `Shelley/Rules/Pool.hs:68` does too. 38 rule modules import
  `Data.Map.Strict as Map`; exactly two import the lazy one.
- **Replacement text**:
  > Note that `Ppup.hs:58` and `Shelley/Rules/Pool.hs:68` import `qualified Data.Map as Map` —
  > the **lazy** module. They are the only two of the 40 rule modules that do; the other 38
  > import `Data.Map.Strict as Map`. `union` has the same bias either way, but the stored values
  > are thunks (see HSK-16).

### HSK-09 — severity and the verdict claim

- **Claim** (Naive-implementation trap): "It produces one failure where Haskell produces
  several, and, far worse, it never constructs the intermediate mutated state, so the *set* of
  downstream failures differs and, through the CERTS→GOV environment path, so can the
  accept/reject verdict for rules that read that state."
- **Truth**: `Extended.hs:604, 608` and `Shelley/API/Validation.hs:157-158` discard the state on
  any failure.
- **Replacement text**:
  > It produces one failure where Haskell produces several, and it never constructs the
  > intermediate mutated state, so the *set* of downstream failures differs — including, through
  > the CERTS→GOV environment path, which `GOV` failures appear. The transaction- or
  > block-level accept/reject verdict does **not** change: `applySTSOptsEither`
  > (`Extended.hs:604, 608`) and `applyBlockEither`
  > (`eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Validation.hs:157-158`) both discard the
  > resulting state whenever the failure list is non-empty, so the half-applied state never
  > escapes the transition and a non-empty failure list is a rejection either way. The
  > observable difference is the failure list only.

  Severity should read **INTEROP**, not CONSENSUS-CRITICAL. The Conway `RegDRepTxCert` vector
  should be dropped as vacuous (an already-registered DRep is present in the unmodified state
  too); the Shelley `RetirePool` vector is correct and should be kept as the only vector.

### HSK-10 — the certificate-order characterisation and the "no sub-rule" claim

- **Claim 1**: "So for certificates `[c₁ … cₙ]`, `cₙ`'s failures end up near the head of the
  list and `c₁`'s near the tail."
- **Truth**: with `Aₙ = reverse(F_cₙ) ++ reverse(Aₙ₋₁)`: `A₂=[f₂,f₁]`, `A₃=[f₃,f₁,f₂]`,
  `A₄=[f₄,f₂,f₁,f₃]`, `A₅=[f₅,f₃,f₁,f₂,f₄]`. `c₁` lands in the *middle*.
- **Replacement text**:
  > So for certificates `[c₁ … cₙ]` the CERTS-local list obeys
  > `Aₙ = reverse(F_cₙ) ++ reverse(Aₙ₋₁)`, giving `A₂=[f₂,f₁]`, `A₃=[f₃,f₁,f₂]`,
  > `A₄=[f₄,f₂,f₁,f₃]`, `A₅=[f₅,f₃,f₁,f₂,f₄]`: `cₙ`'s failures are at the head and `c₁`'s land
  > in the *middle*, not at the tail. Each enclosing `trans` boundary reverses the whole list
  > again, so the wire order depends on the nesting depth to the top rule — Conway's is
  > MEMPOOL → LEDGER → CERTS (`Cardano/Ledger/Conway.hs:57`, `Conway/Rules/Mempool.hs:96-144`),
  > two further reversals, which restores `Aₙ`.

- **Claim 2**: "with no sub-rule between them".
- **Truth**: `trans @(EraRule "PPUP" era)` sits between them at `Shelley/Rules/Utxo.hs:396-398`.
- **Replacement text**:
  > with a `trans @(EraRule "PPUP")` sub-rule between them (`Shelley/Rules/Utxo.hs:396-398`)
  > that raises no failure of its own, and two `trans` hops (UTXO → UTXOW → LEDGER) to the wire.

- **Claim 3**: "The `Validation` applicative used by `runTest`/`sequenceA_` accumulates
  left-to-right and is then reversed at `:708`; see `Babbage/Rules/Utxo.hs:202-212`." — true in
  general, but not the mechanism for the cited Shelley vector, where the two failures come from
  two separate `runTest` calls (`Shelley/Rules/Utxo.hs:394` and `:401`), each a singleton, so
  the order comes from repeated prepending rather than from the reversal. Restrict the sentence
  to the Babbage citation.

- **Line number**: `Conway/Rules/Certs.hs:246-251` → **`:251-255`**.

### HSK-12 — the Conway `UTXO` rule is not an alias, and the golden data exists

- **Claim 1**: "Conway's `UTXO` rule reuses Babbage's rule body verbatim
  (`type instance EraRule "UTXO" ConwayEra` chains through)."
- **Truth**: `Conway/Era.hs:216` is `type instance EraRule "UTXO" ConwayEra = UTXO ConwayEra`
  and `Conway/Rules/Utxo.hs:297` is `transitionRules = [conwayUtxoTransition]`. Conway has its
  own rule type and body, which *calls* `Babbage.babbageUtxoValidation` (`:253`).
- **Replacement text**:
  > The call site is a single line in `feesOK` (`Babbage/Rules/Utxo.hs:201`), which Conway
  > reaches by *calling* Babbage's validation function rather than by aliasing the rule:
  > `EraRule "UTXO" ConwayEra = UTXO ConwayEra` (`Conway/Era.hs:216`) with
  > `transitionRules = [conwayUtxoTransition]` (`Conway/Rules/Utxo.hs:297`), and
  > `conwayUtxoTransition` invokes `Babbage.babbageUtxoValidation` (`Conway/Rules/Utxo.hs:253`).

- **Claim 2**: "**Existing golden data**: NONE for the dispatch".
- **Truth**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxoSpec.hs:143-192`
  asserts `getMinFeeTxUtxo pp tx utxo <-> getShelleyMinFeeTxUtxo pp tx` equals the
  reference-script term, in three cases including repeated reference scripts (`:154`).
- **Replacement text**:
  > **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxoSpec.hs:143-192`
  > asserts `getMinFeeTxUtxo pp tx utxo <-> getShelleyMinFeeTxUtxo pp tx` equals the
  > reference-script term exactly, in three cases (required, unrequired, and
  > repeatedly-referenced scripts). The tiered formula itself is FEE-35.

  Also: the dispatch is two-level, not one. The measured size is handed to `getMinFeeTx`, itself
  an `EraTx` method (`libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:216`), whose
  pre-Conway instances also discard the size argument — so the reference-script term is disabled
  twice over. And **this finding largely duplicates FEE-38 / UTX-16 / RUL-03** (see
  Contradictions and duplicates).

### HSK-13 — the `CertState` term is protocol-parameter-update witnesses, not MIR or genesis-delegation

- **Claim**: "Shelley/Allegra/Mary → `getShelleyWitsVKeyNeeded`, which reads `dsGenDelegs` out
  of the `CertState` to add genesis-delegate witnesses for MIR and genesis-key-delegation
  certificates".
- **Truth**: `witsVKeyNeededGenDelegs` (`Shelley/UTxO.hs:188-201`) is about update proposals
  only:
  ```haskell
  witsVKeyNeededGenDelegs txBody (GenDelegs genDelegs) =
    asWitness `Set.map` proposedUpdatesWitnesses (txBody ^. updateTxBodyL)
    where
      proposedUpdatesWitnesses = \case
        SNothing -> Set.empty
        SJust (Update (ProposedPPUpdates pup) _) ->
          Set.fromList $ map (asWitness . genDelegKeyHash) $ Map.elems $ Map.intersection genDelegs pup
  ```
  `GenesisDelegCert` witnesses come from the certificate
  (`Shelley/TxCert.hs:597`, inside `getShelleyWitsVKeyNeededNoGov`, which Conway also runs), and
  MIR certificates need no vkey witness there at all (`Shelley/TxCert.hs:598`
  `ShelleyTxCertMir {} -> Nothing`) — their genesis quorum is the separate
  `validateMIRInsufficientGenesisSigs` (`Shelley/Rules/Utxow.hs:460-482`, called at `:335`).
- **Replacement text**:
  > Shelley/Allegra/Mary → `getShelleyWitsVKeyNeeded`, which reads `dsGenDelegs` out of the
  > `CertState` and, **for a protocol-parameter update proposal only**, requires the genesis
  > *delegate* key hash of every genesis key appearing in the proposal's `ProposedPPUpdates` map
  > (`witsVKeyNeededGenDelegs`, `Shelley/UTxO.hs:188-201`). Genesis-delegation certificates carry
  > their own witness through `getVKeyWitnessTxCert` inside `getShelleyWitsVKeyNeededNoGov`
  > (`Shelley/TxCert.hs:597`), and MIR certificates need no vkey witness there at all
  > (`:598`) — their genesis quorum is the separate `validateMIRInsufficientGenesisSigs`
  > (`Shelley/Rules/Utxow.hs:460-482`).
- **Mirror vector replacement**:
  > Mirror vector: a Shelley transaction carrying `Update (ProposedPPUpdates {gk ↦ ppu}) e`
  > where the state's `dsGenDelegs` maps `gk ↦ GenDelegPair d vrf`. The needed set must contain
  > `asWitness d` — read from the *state*, not from the transaction. (`GenesisDelegCert` is the
  > wrong mirror: its witness comes from the certificate, which Conway computes too.)
- The title's "genesis-delegate witnesses vanish" is vacuous — Conway has no `updateTxBodyL`, so
  the dropped term is identically `Set.empty` there. Suggested title: *"`getWitsVKeyNeeded` —
  Conway pattern-matches the `CertState` away; the state-derived PPU genesis-delegate term is
  dropped (vacuously) and `voterWitnesses` is added"*.
- Missing from the call-site list: Conway itself, which routes through Babbage `:384` because
  `Conway/Rules/Utxow.hs:209` is `transitionRules = [Babbage.babbageUtxowTransition @era]`; and
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxow.hs:249`.

### HSK-14 — the "Applies to" list and the Conway UTXO claim

- **Claim**: "**Applies to**: Mary (UTXO), Babbage (BBODY), Conway (LEDGERS, UTXO) …
  Conway reuses Babbage's `LEDGERS` and Babbage's `UTXO` body".
- **Truth**: Conway's `LEDGERS` is aliased (`Conway/Era.hs:244`); its `UTXO` is not
  (`Conway/Era.hs:216`, own body at `Conway/Rules/Utxo.hs:297`). What Conway *does* reuse
  wholesale is Babbage's UTXOW **body**: `Conway/Era.hs:208` declares its own `UTXOW ConwayEra`
  but `Conway/Rules/Utxow.hs:209` is `transitionRules = [Babbage.babbageUtxowTransition @era]`.
- **Replacement text**:
  > **Applies to**: Mary (UTXO, UTXOW), Babbage (BBODY), Conway (LEDGERS, UTXOW), Dijkstra
  > (nine rules) … Conway reuses Babbage's `LEDGERS` by aliasing (`Conway/Era.hs:244`) and
  > Babbage's **UTXOW body** by delegation — `Conway/Era.hs:208` declares its own
  > `UTXOW ConwayEra` but `Conway/Rules/Utxow.hs:209` is
  > `transitionRules = [Babbage.babbageUtxowTransition @era]`. Conway's UTXO is neither: it has
  > its own rule type and body (`Conway/Rules/Utxo.hs:250, 297`) that *calls*
  > `Babbage.babbageUtxoValidation` and `Babbage.updateUTxOState` (`:253`, `:256`).

  See also Broken chains: the "unchecked minting in Mary" observable does not exist in Haskell.
  The finding should be re-pointed at the one thing that *is* observable — Mary's
  `PredicateFailure` type being `AllegraUtxoPredFailure MaryEra` (`Allegra/Rules/Utxo.hs:74`,
  encoder `:352`), so Mary reports `OutsideValidityIntervalUTxO` and never `ExpiredUTxO`.

### HSK-16 — three corrections

- **Claim 1**: "`coinTxOutL` and `compactCoinTxOutL` set through `toCompactPartial`."
- **Truth**: `coinTxOutL`'s **setter** does (`Core.hs:428`); `compactCoinTxOutL`'s **getter**
  does, on the non-compact branch (`Core.hs:437`).
- **Replacement text**:
  > `coinTxOutL`'s **setter** goes through `toCompactPartial` (`Core.hs:428`), and
  > `compactCoinTxOutL`'s **getter** does (`Core.hs:437`, on the non-compact `Left` branch).

- **Claim 2**: "Reward arithmetic: `calcStakePoolOperatorReward` and `calcStakePoolMemberReward`
  divide by `sigma` guarded only by `f <= cost`, not by `sigma /= 0`; a zero `sigma` throws
  `Ratio has zero denominator` from inside a lazily-consumed reward map. `mkApparentPerformance`
  *does* guard `sigma == 0` but only on one branch, and `beta` is a `where` binding evaluated
  only on the other."
- **Truth**: unreachable; see Broken chains.
- **Replacement text**:
  > Reward arithmetic: `calcStakePoolOperatorReward` (`Shelley/Rewards.hs:122-125`) and
  > `calcStakePoolMemberReward` (`:152-155`) divide by `sigma` with no `sigma /= 0` guard — only
  > `f <= cost`. In the ledger's own reward path this is *not* reachable:
  > `mkApparentPerformance` (`:92-97`) returns `0` on its **first** guard when `sigma == 0`, so
  > `poolR` is `Coin 0`, so `f <= cost` fires and the division is dead; and a zero-stake pool
  > cannot appear in `BlocksMade`. The `f <= cost` guard is what makes these functions total —
  > a Java port that reorders or drops it divides by zero where Haskell does not.

- **Claim 3**: "`Set.deleteFindMin` in `filterRewards` is applied through `Data.Map.Strict.map`,
  which **does** force to WHNF — so this one throws eagerly if a reward set is empty."
- **Truth**: `Set.deleteFindMin ∅` returns a lawful pair with `error` in its first component, so
  `:180` forces only the pair constructor.
- **Replacement text**:
  > `Map.map Set.deleteFindMin rewards` (`Shelley/Rewards.hs:180`) is `Data.Map.Strict.map`, but
  > `Set.deleteFindMin ∅` returns a lawful pair with `error` in its *first component*, so `:180`
  > forces only the pair constructor. The throw happens at `:181`,
  > `Map.map (Set.singleton . fst) mp`, because `Data.Set`'s element field is strict. Both are
  > unreachable on the ledger path: the input reward map is built only from non-empty sets
  > (`LedgerState/IncrementalStake.hs:169`).

- The `unsafePerformIO` claim is **confirmed** by independent grep: zero hits in
  `eras/*/impl/src` and `libs/cardano-ledger-core/src`; the only two files repo-wide are
  `libs/cardano-ledger-test/src/…/WitnessUniverse.hs` and `…/LedgerTypes/Specs.hs`.
- Test-vector caveat: `coinTxOutL .~ Coin (2^64)` reaches `toCompactPartial` only on the
  already-compact (`Right`) branch of the setter (`Core.hs:427-428`).

### HSK-18 — the `MonadFail Maybe` note, consequence and test vector

- **Claim**: "if `find` locates an illegal proposal whose `ppuProtocolVersion` is `SNothing`,
  the pattern-match failure makes the whole block `Nothing` and **no failure is raised at all**
  … `MonadFail Maybe` is doing load-bearing work here."
- **Truth**: unreachable (`Shelley/PParams.hs:313-318`).
- **Replacement text**:
  > The `do` block is in `Maybe`, so `SJust newBadProtVer <- Just (ppu ^. ppuProtocolVersionL)`
  > is a failable pattern that would yield `Nothing` via `MonadFail Maybe`. That branch is
  > **unreachable**: `hasLegalProtVerUpdate` (`Shelley/PParams.hs:313-318`) returns `True`
  > whenever `ppuProtocolVersion` is `SNothing`, so `F.find (not . hasLegalProtVerUpdate pp)`
  > can never select such a proposal. The pattern is defensive; the only real leak here is the
  > iteration order of `find`.
- **Consequence replacement**:
  > **Consequence if wrong**: a different `PVCannotFollowPPUP` payload when two genesis keys
  > propose two different illegal versions in one transaction. Reporting only; no validity
  > difference.
- **Test-vector replacement**:
  > **Test vector**: two genesis keys `G₁ < G₂` (unsigned byte order) proposing in one
  > transaction, both with `SJust` protocol versions that fail `pvCanFollow` against the current
  > version — e.g. current `ProtVer 2 0`, `G₁` proposing `ProtVer 9 0` and `G₂` proposing
  > `ProtVer 7 0`. Haskell raises `PVCannotFollowPPUP (ProtVer 9 0)` — `G₁`'s, because
  > `Foldable (Map k)` visits ascending keys. A `LinkedHashMap` in wire order, or a `HashMap`,
  > can report `ProtVer 7 0` instead.
- **Line number**: `Ppup.hs:169-174` → **`:170-175`**.
- Severity should stay INTEROP (it already is).

### HSK-19 — the ascending counter-example arithmetic is wrong

- **Claim**: "Ascending assignment gives `""` the lower offset and computes
  `length("\xff") = offset("") + 0 - offset("\xff")`, which is negative."
- **Truth**: under ascending assignment both names get the **same** offset. With
  `assetNames = ["", "\xff"]`, lengths `[0, 1]`, `offsets = scanl (+) 52 [0,1] = [52, 52, 53]`
  → `{"" ↦ 52, "\xff" ↦ 52}`. `nubOrd` collapses them.
- **Replacement text**:
  > Ascending assignment gives the empty name and `"\xff"` the **same** offset 52 — the empty
  > name contributes length 0 to the running `scanl`. Both prepared entries then carry offset
  > 52, `nubOrd` collapses them to `ixs = [52]`, the only pair is `(52, 53)`
  > (53 = `SBS.length rep`), and `assetLen 52 = 1`. Both entries decode as `AssetName "\xff"`,
  > and `multiAssetFromList`'s `insertMultiAsset (+)` (`Mary/Value.hs:912-916`) merges them:
  > `from (to v) = MaryValue (Coin 0) {P ↦ {"\xff" ↦ 3}}` — one asset where there were two,
  > quantities silently summed. A *negative* length arises only from the other naive error:
  > skipping the `sortOn`, which leaves the entry offsets non-monotone, so `b - a` underflows
  > `Word16`.
- **Consequence replacement**:
  > **Consequence if wrong**: a wrong *layout* alone is invisible to `Eq`, `Ord` and `EncCBOR`
  > on `CompactValue`, which all route through `from` (`Mary/Value.hs:416-417, 475-479`). What
  > breaks is `from . to`: a layout that violates the decoder's non-decreasing-offset assumption
  > makes the round-trip lossy, so every balance and every `ValueNotConservedUTxO` check on a
  > compacted entry diverges. Separately, `MemPack` packs the raw `rep` bytes verbatim
  > (`Mary/Value.hs:440-470`), so a differently-but-self-consistently laid-out store is
  > byte-incompatible with the reference node's on-disk UTxO even when its own round-trip is
  > lossless.
- A **second** vector is needed for the `sortOn` half, which `Eq` cannot see:
  `{P1 ↦ {"A" ↦ 1}, P2 ↦ {"A" ↦ 2}}` with `P1 < P2` — assert the raw `rep` bytes match, not the
  `MaryValue`.
- **Line numbers**: `to` starts at **`:591`**, not `:600`; `flattenMultiAsset` is
  **`:935-940`**.

### HSK-20 — the reachable-underflow consequence

- **Claim**: "the wrap is unreachable for real balances — but `subtractCompactCoin`'s underflow
  is reachable wherever a refund exceeds a deposit, and a Java `Math.subtractExact` throws where
  Haskell produces a very large `Word64` that then fails a later `<=` check. The observable
  difference is 'block rejected with a specific failure' versus 'node crashed'."
- **Truth**: see Broken chains.
- **Replacement text**:
  > the wrap is unreachable for real balances. `subtractCompactCoin` has exactly one consumer,
  > `applyWithdrawals` (`libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:291`), and
  > it is not a deposit-refund path at all. Pre-Dijkstra eras never reach it — they use
  > `drainAccounts` (`Account.hs:278`), which sets the balance to `mempty` without subtracting.
  > Dijkstra's ENTITIES rule reaches it but pre-guards at `Dijkstra/Rules/Entities.hs:288` with
  > `withdrawalsThatExceedAccountBalance`, so `amount <= source` is established before the call.
  > The one unguarded call site is Dijkstra's SUBENTITIES sub-transaction rule
  > (`Dijkstra/Rules/SubEntities.hs:263`), which checks only account existence and balance
  > intervals — and which treats `ExceededBalancesInWithdrawals` as `impossible` (`:325`). Treat
  > this finding as a *type-shape* obligation (two distinct arithmetics, one wrapping and one
  > exact) rather than a currently reachable divergence.
- **Line numbers**: `via Sum Integer` is at **`:105`** (`:104` is `deriving (Show) via Quiet
  Coin`); the `Compactible` instance is **`:147-154`** with `via Sum Word64` at `:151`; the
  quoted `subtractCompactCoin` body is at **`:217-218`**, outside the cited `:202-215`.
- The test vector's arithmetic is **correct as written**: `subtract amount source = source -
  amount`, so `subtractCompactCoin (CompactCoin 5) (CompactCoin 3) = 3 - 5 :: Word64 =
  18446744073709551614`.
- Note also that `02-fees-value-arithmetic.md:608-624` already covers `subtractCompactCoin`'s
  wrap with its own vector; HSK-20's genuinely new content is the `via Sum Word64` deriving and
  the `EncCBOR`/`DecCBOR` asymmetry.

### HSK-21 — the downstream failure is an `error`, not a division by zero, and the CDDL states the constraint

- **Claim**: "which accepts a `refScriptCostStride = 0` protocol-parameter update that the
  reference node rejects — and which would then divide by zero in the tiered reference-script
  fee."
- **Truth**: `tierRefScriptFee` takes the stride as a loop decrement and guards it explicitly.
- **Replacement text**:
  > which accepts a `refScriptCostStride = 0` protocol-parameter update that the reference node
  > rejects. Note the downstream failure is *not* a division by zero: `tierRefScriptFee`
  > (`eras/conway/impl/src/Cardano/Ledger/Conway/Tx.hs:133-141`) takes the stride as a loop
  > decrement, not a divisor, and guards it at `:134` with
  > `| multiplier <= 0 || sizeIncrement <= 0 = error "Size increment and multiplier must be
  > positive"` — so a zero stride that slipped past the decoder would crash the node via
  > `error`, not produce a wrong fee. The Dijkstra CDDL does state the constraint
  > (`eras/dijkstra/impl/cddl/data/dijkstra.cddl:714` `? 36 : positive_word32`, `:778`
  > `positive_word32 = 1 .. max_word32`), so this trap catches only implementations that do not
  > follow the CDDL.
- Every other citation in HSK-21 is exact, and the wire path is confirmed end to end:
  `Dijkstra/PParams.hs:689-701` registers tag 36 with `ppEraDecoder = Nothing`, so
  `Core/PParams.hs:283-297`'s `mkField Nothing` decodes at `NonZero Word32` via the hand-written
  `DecCBOR`.

### HSK-23 — `EpochNo` has no `Num`, and `SlotNo` has no `Integral`

- **Claim (title)**: "`SlotNo`, `EpochNo` and `Duration` newtype-derive `Num`, `Integral` and
  `Enum` from `Word64`".
- **Claim (body)**: "`SlotNo` and `EpochNo` (from `cardano-slotting`) are the same shape."
- **Truth**, verified directly in `cardano-base/cardano-slotting/src/Cardano/Slotting/Slot.hs`:
  ```haskell
  -- :36-40
  newtype SlotNo = SlotNo {unSlotNo :: Word64}
    deriving stock (Eq, Ord, Generic)
    deriving (Show) via Quiet SlotNo
    deriving newtype (Enum, Bounded, Num, NFData, Serialise, NoThunks, ToJSON, FromJSON)
  -- :116-120
  newtype EpochNo = EpochNo {unEpochNo :: Word64}
    deriving stock (Eq, Ord, Generic)
    deriving (Show) via Quiet EpochNo
    deriving newtype (Enum, Serialise, ToCBOR, FromCBOR, NoThunks, ToJSON, FromJSON, NFData)
  ```
  `SlotNo` has `Num`/`Enum`/`Bounded` but **not** `Integral` or `Real`. `EpochNo` has **no
  `Num` at all**; the only `Num EpochNo` in the three repos is a testlib orphan
  (`cardano-slotting/testlib/Test/Cardano/Slotting/Numeric.hs:13`). Production epoch arithmetic
  goes through `binOpEpochNo` (`Slot.hs:135-136`) and `addEpochInterval` (`:139-140`), which
  still wrap on `Word64` but are opt-in.
- **Title replacement**:
  > ### HSK-23: `Duration` newtype-derives `Num`/`Integral`/`Enum` and `SlotNo` derives
  > `Num`/`Enum`/`Bounded` from `Word64` — arithmetic wraps, and the three helper operators each
  > treat the boundary differently
- **Body replacement** for "`SlotNo` and `EpochNo` (from `cardano-slotting`) are the same shape.":
  > `SlotNo` (`cardano-base/cardano-slotting/src/Cardano/Slotting/Slot.hs:36-40`) derives
  > `(Enum, Bounded, Num, …)` — but **not** `Integral` or `Real`. `EpochNo` (`:116-120`) derives
  > **no `Num` at all**; the only `Num EpochNo` is a test-only orphan at
  > `cardano-slotting/testlib/Test/Cardano/Slotting/Numeric.hs:13`. Production epoch arithmetic
  > therefore goes through explicit `Word64` helpers — `binOpEpochNo` (`Slot.hs:135-136`) and
  > `addEpochInterval` (`:139-140`) — which still wrap, but are opt-in rather than inherited.
  > Only `Duration` (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:46-47`)
  > derives the full `Num, Integral, Real, Enum` set.
- Reachability of the three operators: `(-*)` has two use sites
  (`Overlay.hs:329`, `Slot.hs:127`), both with `slot >= firstSlotNo`, so the absolute-value
  branch is not reachable. `(+*)` has six, all adding a stability window to a current slot — the
  wrap is not reachable on a real chain. `(*-)` is the one with live boundary behaviour:
  `Shelley/Rules/Deleg.hs:442` `tooLate = firstSlot *- Duration sp`, consumed at `:445`; on a
  short-epoch network the clamp makes `tooLate = SlotNo 0`, so `slot < tooLate` is always False
  and **every MIR certificate in that epoch is rejected**. That should be the finding's headline
  vector; the three arithmetic identities are correct as written but not by themselves
  observable.
- All three test-vector results are **correct as written**.

### HSK-24 — the reference node reports two failures, not one

- **Claim** (Test vector): "`transTxRedeemers` returns
  `Left (RedeemerPointerPointsToNothing (AlonzoSpending (AsIx 3000000000)))`, the context
  translation fails, and `CollectErrors [BadTranslation …]` rejects the transaction."
- **Truth**: an index that resolves to nothing is also not in `scriptsNeeded`, so
  `hasExactSetOfRedeemers` raises `ExtraRedeemers` in UTXOW first
  (`Alonzo/Rules/Utxow.hs:356`; Babbage `Babbage/Rules/Utxow.hs:376`). Because the STS does not
  short-circuit (HSK-09), `trans @UTXO` still runs and `CollectErrors` is raised too in
  Babbage+, so the reference node's `ApplyTxError` carries **both**.
- **Replacement text**:
  > `redeemerPointerInverse` returns `SNothing`, so `transTxRedeemers` returns
  > `Left (RedeemerPointerPointsToNothing (AlonzoSpending (AsIx 3000000000)))`. Note the
  > reference node reports **two** failures for this transaction: the same index is absent from
  > `scriptsNeeded`, so `hasExactSetOfRedeemers` raises `ExtraRedeemers` in UTXOW
  > (`Alonzo/Rules/Utxow.hs:356`, Babbage `:376`), and because the STS does not short-circuit
  > (HSK-09) `UTXO`→`UTXOS` still runs and adds `CollectErrors [BadTranslation …]` in Babbage
  > onward. A Java `int` implementation reaches `elemAt(-1294967296)` on the second of those,
  > and crashes instead of producing the second failure.
- Everything else in HSK-24 is **exact**: `AsIx` at `Alonzo/Scripts.hs:283-285`, `Word32`
  instantiation at `:344-349`, the group decoder with no range check at `:405-413`, `fromIndex`
  at `Alonzo/TxBody.hs:550-577`, the `Word32 → Int` widening (GHC's `Int` is 64-bit on every
  platform the node ships on), `alonzoRedeemerPointerInverse` at `:531-544`,
  `transRedeemerPointerV2V3` at `Babbage/TxInfo.hs:198-217` and `transTxRedeemers` at
  `:220-239`, and the CDDL `index : uint .size 4` at `conway.cddl:56`.

---

## Refutations

### HSK-08 — REFUTED

Proof in Broken chains. Summary of the two independent grounds:

1. **The observable does not exist.** `validateOutsideForecast` (`Alonzo/Rules/Utxo.hs:390-397`,
   run unconditionally at `:539`) tests `epochInfoSlotToUTCTime ei' sysSt ifj` with
   `ei' = unsafeLinearExtendEpochInfo slotNo ei`, and `ltiEpochInfo` is populated with the *same*
   `unsafeLinearExtendEpochInfo slot ei` (`Alonzo/Rules/Ledgers.hs:129`, `Alonzo.hs:88`), and
   `slotToPOSIXTime` is a thin wrapper on the same primitive
   (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/TxInfo.hs:169-171`). So
   `TimeTranslationPastHorizon` implies `OutsideForecast`. `TranslationLogicMissingInput` implies
   `BadInputsUTxO`. `AlonzoContextError` has no third constructor
   (`Alonzo/Plutus/TxInfo.hs:244-247`).
2. **It duplicates SCR-46**, which reached exactly this conclusion in the 2026-09-03 review and
   recorded it in its severity line (`05-plutus-ledger-integration.md:1717`).

The `Foldable (Either e)` fact itself is real and worth one sentence somewhere as a porting
note, but the finding as written asserts a CONSENSUS-CRITICAL historical-replay divergence
across "mainnet epochs 290-364" that cannot occur.

### HSK-14 — the headline observable is REFUTED (finding kept as CORRECTED)

Proof in Broken chains: `validateValueNotConservedUTxO` is parametric in `era`
(`Shelley/Rules/Utxo.hs:513-527`) and Mary's `EraUTxO` dictionary supplies
`getConsumedMaryValue`/`getProducedMaryValue` (`Mary/UTxO.hs:42-44`). No Haskell input produces
unchecked minting in Mary.

### HSK-18 — the `MonadFail Maybe` half is REFUTED

Proof: `hasLegalProtVerUpdate pp ppu` returns `True` for `SNothing`
(`Shelley/PParams.hs:313-318`), so `F.find (not . hasLegalProtVerUpdate pp)` cannot return a
proposal whose `ppuProtocolVersion` is `SNothing`, so the failable pattern at `Ppup.hs:173`
cannot fail. The finding's test vector is unconstructible.

---

## Contradictions and duplicates (both ids)

| ids | issue |
|---|---|
| **HSK-08** vs **SCR-46** (`05-plutus-ledger-integration.md:1716-1717`) | Direct contradiction. SCR-46 documents the same `mapM_`-over-`Left` mechanism, cites the same `Utxos.hs:175`, and its severity line records a 2026-09-03 re-grading to COSMETIC on unreachability grounds. HSK-08 grades it CONSENSUS-CRITICAL. SCR-46 is right (proof above). Resolve by deleting HSK-08. |
| **HSK-08** vs **UTX-30** (`06-utxo-witness-rules.md:1133-1156`) | HSK-08 claims UTX-30's INTEROP grading "is too low". It is not — but **UTX-30's own test vector is wrong** and should be corrected independently. It says "the collect-error list is **empty**, so the rule proceeds and *the scripts are evaluated with the successfully collected subset*". There is no subset: `scriptsWithContext` is a single `Either`, and `merge`'s `Left e -> Left [e]` (`Alonzo/Plutus/Evaluate.hs:182`) discards every success already accumulated. Zero scripts are evaluated. HSK-17 in this same file states this correctly, so the catalogue currently contradicts itself. |
| **HSK-12** vs **FEE-38** (`02-fees-value-arithmetic.md:825`), **UTX-16** (`06-utxo-witness-rules.md:607-658`), **RUL-03** (`19-rule-boundaries.md:112`) | Duplicate. All three already cover `txNonDistinctRefScriptsSize`'s "count once per input, dedup the union" semantics, with the same code block; UTX-16 also has the golden data HSK-12 says does not exist. Reduce HSK-12 to the genuinely new part: the two-level `getMinFeeTxUtxo` → `getMinFeeTx` dispatch and the discarded size argument. |
| **HSK-04** vs **UTX-23** (`06-utxo-witness-rules.md:871`), **RUL-\*** (`19-rule-boundaries.md:1350-1361`), `05-plutus-ledger-integration.md:628-631` | Overlapping but not duplicate. The existing findings state `pointWiseExUnits (<=)` is componentwise; HSK-04's new content is the *existence and shape of `OrdExUnits`* and why it exists (to make `deriving instance Ord (BabbagePParams …)` typecheck). Keep, with a cross-reference. |
| **HSK-20** vs `02-fees-value-arithmetic.md:608-624` | Overlapping. The existing finding already covers `subtractCompactCoin`'s wrap with its own vector. HSK-20's new content is the `via Sum Word64` deriving and the `EncCBOR`/`DecCBOR` asymmetry. Keep, narrowed. |
| **HSK-25** vs **SCR-49** (`05-plutus-ledger-integration.md:1837`) | Not a duplicate; HSK-25 explicitly scopes itself to the *width* half and SCR-49 to the *sign* half. Both verified. |
| Catalogue header vs `JAVA-TRAPS.md` | The file's preamble says JAVA-TRAPS has "eleven entries" and lists eleven. It now has **twelve** (§0 through §11), because HSK-01 was promoted to §0. Update the sentence. |

---

## Promote to JAVA-TRAPS

`JAVA-TRAPS.md` currently has twelve entries (§0-§11). Nothing in this file duplicates one.
Three findings are general enough to belong there; the rest are single-site.

### 1. HSK-09 — a rule accumulates failures; it never returns early

Governs `HSK-09`, `HSK-10`, `HSK-17`, `HSK-24`, and every finding in the catalogue that pins a
failure list. The rule is cross-cutting in a way no individual finding is: the *shape of every
validator in the codebase* depends on it, and a short-circuiting validator gets the failure list
wrong everywhere at once rather than in one place.

> *Rule:* a rule body is a fold over predicates with an explicit failure accumulator and a state
> that keeps being threaded, plus an explicit `whenFailureFree` guard at exactly the places the
> Haskell has one — not "everywhere" and not "nowhere". No `return fail(...)` inside a rule
> body. The accept/reject verdict is "the accumulator is non-empty", decided once at the end.

### 2. HSK-04 — withhold the convenient API where the reference implementation withholds it

Governs `HSK-04` and, by the same shape, `HSK-09`. `ExUnits` has no `Ord` *on purpose*, and the
natural Java `Comparable` accepts blocks the network rejects. This is the only entry-worthy
statement of "make the wrong thing unrepresentable" that is not already covered by §1's
numeric-type rule.

> *Rule:* where the Haskell deliberately omits an instance, the Java type must omit the
> corresponding interface. `ExUnits` must not implement `Comparable`; the limit check is a named
> `fitsWithin(ExUnits limit)` returning `mem <= limit.mem && steps <= limit.steps`. Before adding
> a `compareTo` to any ledger type, check whether the Haskell has an `Ord` for it.

### 3. HSK-11 — laziness is part of the contract, and eager construction rejects valid blocks

Governs `HSK-11` and `HSK-16`. The `TxInfoResult` case is the sharpest instance of a general
rule: several ledger records name computations that fail for values that are never demanded.
This is the single most likely way to reject valid mainnet Conway blocks, and it is not a
special case of any existing entry (§10 is about `error` as a *decode* failure mode, §11 about
`assert`).

> *Rule:* a record field whose Haskell declaration carries no bang, and especially one whose
> source comment says "must be kept lazy", is a `Supplier`/memoised holder in Java — never a
> constructor-time computation. Compute on first demand; let translation errors surface only
> when the matching language or field is actually needed.

Not promoted: HSK-01 is already §0. HSK-02/15/20/23/24/25 are all instances of §1's
numeric-type-identity rule and are better served by strengthening §1's *Governs* list than by
new entries — suggested addition to §1: "`ExUnits` sums are unbounded (`Natural`);
`CompactForm Coin` addition wraps; rational comparison must promote to `BigInteger`; a `Word32`
redeemer index must widen, not narrow; `RequireMOf`'s threshold is 64-bit signed."

---

## Gaps

Leaks this file misses. All verified against source.

### G1. `Foldable (StrictMaybe)` is the same trap as HSK-08 and *is* reachable

`StrictMaybe` derives `Foldable`
(`cardano-base/cardano-strict-containers/src/Data/Maybe/Strict.hs:35-47`), so `forM_` over
`SNothing` is a no-op exactly as `mapM_` over `Left` is. Unlike HSK-08's case, both rule sites
are reachable and in production:

- `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:246`
  `forM_ sppMetadata $ \pmd -> …` — when a pool registers with no metadata, the
  `PoolMedataHashTooBig` check is skipped entirely. Every era.
- `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:237`
  `forM_ sMayDeposit checkDepositAgainstPParams` — a `ConwayRegCert` with `SNothing` deposit
  skips the deposit check and takes the deposit from `PParams`.

A Java `Optional` used the same way behaves identically, but a Java implementation that models
these as a plain nullable field and writes `if (metadata.hashSize() > 32) fail(...)` inherits an
NPE or, worse, an unconditional check. This is a better instance of the `Foldable`-as-empty
-container leak than HSK-08 and should replace it.

### G2. `Ord (StrictMaybe a)` puts `SNothing` first, and that is what makes `Ord (PParamsUpdate era)` total

Same declaration, `Data/Maybe/Strict.hs:35-40`: `SNothing < SJust x` for every `x`. Every
`PParamsUpdate` field is a `StrictMaybe`, so this is the outermost comparator in HSK-05's own
tally and in HSK-02's only surviving consumer, and neither finding names it. A Java comparator
that treats "absent" as *greater* (the `Comparator.nullsLast` default in several idioms) inverts
the whole key ordering.

### G3. `Data.Map.insertWith f k new old` applies `f new old` — argument order, with a
left-biased combining function

`Map.insertWith Set.union account (packageLeaderReward poolRI) acc`
(`eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:182`) composes two
library facts: `insertWith` passes the *new* value first, and `Set.union` is left-biased, so on
an `Ord`-equal-but-`Eq`-different `Reward` (HSK-03) the **new** element wins. The Java idiom
`map.merge(k, v, (a, b) -> union(a, b))` passes `(old, new)` — the opposite order — so the
*stale* reward survives. HSK-03 and HSK-07 each touch half of this and neither states the rule.
The same applies to `Map.unionWith f left right` at `PulsingReward.hs:262-263`.

### G4. `MonadFail Maybe` pattern-match failure is an idiom in the codebase, not a one-off

HSK-18 presents it as a single site and (wrongly) as load-bearing there. It appears at least
twice more, where it *is* meaningful:
`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:246`
`SJust suppliedRefund <- Just sMayRefund` inside a `Maybe` do-block — "no supplied refund means
no failure". A Java port that reads this as "unwrap the optional" throws where Haskell returns
`Nothing`. Worth a finding of its own on the idiom rather than on one instance.

### G5. `mapM` in the `Either` monad short-circuits, so only the *first* context error is reported

`transTxRedeemers` is
`PV2.unsafeFromList <$> mapM (toPlutusRedeemerPointer …) (Map.toList $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL)`
(`eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:232-236`). With two bad redeemer
pointers, the reported `ContextError` is the one at the smallest key under
`Ord (PlutusPurpose AsIx era)` — a derived constructor-then-`Word32` order
(`Alonzo/Scripts.hs:344-349`, `Conway/Scripts.hs:202-208`). A Java implementation that collects
all errors, or that iterates a `LinkedHashMap` in wire order, reports a different one. The order
is wire-visible through `CollectErrors` in Babbage onward.

### G6. Two rules import the lazy `Data.Map`; the file names only one

Covered in Corrections under HSK-07, but worth stating as a gap in its own right:
`Shelley/Rules/Pool.hs:68` also imports `qualified Data.Map as Map`, so `psRetiring` insertions
in the POOL rule store thunks too.

---

## UNVERIFIABLE / bounded

Stated here rather than only in working notes.

- **`Ord ShortByteString` unsignedness.** HSK-01's `PackedBytes#` fallback compares
  `unpackBytes`, i.e. `Ord ShortByteString`. Neither `bytestring` nor `containers` is checked
  out under `/Users/angerman/Projects/iohk`; I did not search `/nix/store`. The claim that this
  ordering is unsigned (`compareByteArrays`/`memcmp` semantics) is stated here as a known
  library fact, not as something read at a `file:line`. It does not affect the conclusion,
  because sizes 28 and 32 never reach that branch (`PackedBytes.hs:229-247`).
- **`Data.Map.union` left-bias, `Data.Set.insert` replace-on-equal, `Data.List.sortOn`
  stability, `Data.Map.mapKeys` greatest-key-wins.** Same bound: `containers` is not in any of
  the three repositories and I did not search `/nix/store`. These are documented `containers`
  guarantees and the findings that rest on them (HSK-03, HSK-07, HSK-19) are graded on that
  basis. If any of them is to be turned into a conformance test, the `containers` version the
  node pins should be read directly.
- **Mainnet epoch ranges.** HSK-08's "mainnet epochs 290-364" and similar historical claims are
  not checkable in these three repositories. The claim is moot given the refutation, but the
  general point stands for `17-historical-replay.md`-style assertions elsewhere.
- **Repositories searched.** Every "does this exist / is this reachable" negative in this review
  was checked across all four of `cardano-bean`, `cardano-ledger`, `ouroboros-consensus` and
  `cardano-base` — specifically including `cardano-slotting` and `cardano-strict-containers`
  inside `cardano-base`, which is where HSK-23's `SlotNo`/`EpochNo` and G1/G2's `StrictMaybe`
  live and where a `cardano-ledger`-only search would have produced a false negative. Not
  searched: `plutus`, `cardano-crypto`, `/nix/store`, and any package not vendored into those
  four trees.
