# Review — `catalogue/19-rule-boundaries.md` (RUL-01 … RUL-86)

Adversarial first review. Every cited `file:line` was opened in
`/Users/angerman/Projects/iohk/cardano-ledger` at `a8202cd7f36e7be1029a581c21c75ed85ecabc55`
(verified with `git log -1 --format=%H`; matches the file header's `a8202cd7f3`). Every
version gate was read from its `hardfork*` / `SoftForks` / `natVersion` definition. Every
predicate was traced to the era transition that calls it, and every arithmetic test vector
was recomputed by hand or with exact rational arithmetic.

Repositories and dependencies searched, and to what depth:

| Repository / package | Path | What was read |
|---|---|---|
| cardano-ledger | `/Users/angerman/Projects/iohk/cardano-ledger` @ `a8202cd7f36e` | all cited files, every `Rules/*.hs` transition body in `eras/{shelley,allegra,mary,alonzo,babbage,conway,dijkstra}/impl/src`, plus repo-wide greps over `eras/` and `libs/` |
| small-steps | `libs/small-steps/src/Control/State/Transition/Extended.hs` | `runClause`, `applyRuleInternal`, `IsFailing` propagation, `ValidationPolicy`, assertion policy |
| cardano-slotting (**pinned**) | CHaP 0.2.1.0 = `IntersectMBO/cardano-base` rev `a02ed49194501620f03b2f868aabd5a48ebde937`, subdir `cardano-slotting` | `Cardano/Slotting/Slot.hs`, `EpochInfo/Extend.hs`, `EpochInfo/API.hs` — read out of the pinned git object, and independently re-fetched from `https://chap.intersectmbo.org/package/cardano-slotting-0.2.1.0.tar.gz` |
| cardano-base (working copy) | `/Users/angerman/Projects/iohk/cardano-base` @ `5d20803c1354` | `cardano-slotting` 0.2.0.0, used only as a cross-check |
| measures | `…/cardano-ledger/dist-newstyle/src/cardano-b_-c0de99f0ccd585cd/measures/src/Data/Measure/Class.hs` (0.1.0.1) | `Measure Natural`, `checkedPlus`, `Semigroup (InstantiatedAt Measure a)`, `GMeasure (l :*: r)` |
| ouroboros-consensus | `/Users/angerman/Projects/iohk/ouroboros-consensus` | `Ouroboros/Consensus/Shelley/Ledger/Ledger.hs` only (`mkShelleyGlobals` / `hoistEpochInfo`) |
| cardano-node | `/Users/angerman/Projects/iohk/cardano-node` | not needed; no finding depends on it |

**Integrity.** This review was read-only. `cardano-ledger` is clean (`git status --short`
empty, HEAD unchanged). `cardano-base` shows working-tree modifications, but they are **not**
review artifacts: `flake.lock`/`flake.nix` are dated May 2025 and `closure.zstd`/`fetch.sh`
March 2023 — over a year before this session. Nothing was edited in any source repository.

---

## Verdict summary

| Verdict | Count | Ids |
|---|---|---|
| **Total** | 86 | RUL-01 … RUL-86 |
| **CONFIRMED** | 24 | RUL-01, 05, 10, 12, 22, 27, 29, 30, 35, 42, 43, 48, 49, 52, 55, 56, 58, 63, 71, 72, 76, 77, 78, 79 |
| **CORRECTED** | 60 | RUL-02, 03, 04, 06, 07, 08, 09, 11, 13, 14, 15, 16, 17, 18, 19, 20, 21, 23, 24, 25, 26, 28, 31, 32, 33, 34, 36, 37, 38, 39, 40, 41, 44, 45, 46, 47, 51, 53, 54, 57, 59, 60, 61, 62, 64, 65, 66, 67, 68, 69, 70, 73, 74, 80, 81, 82, 83, 84, 85, 86 |
| **REFUTED** | 2 (whole findings) | RUL-50, RUL-75 |
| **UNVERIFIABLE** | 0 | — |

**Citation quality is high.** Of roughly 300 `path:LINE` citations opened, every path
resolves to an existing file and the great majority are exact to the line. Only four
citation ranges are wrong (RUL-07, RUL-15 and RUL-08 are off by one at the front; RUL-25
truncates before the constant it relies on; RUL-51's *path* was wrong while its line
numbers were right). The defects are almost entirely in **chains, cross-references,
test-vector arithmetic and golden-data claims**, not in the code quotes.

Two systematic patterns run through the file:

1. **Dijkstra is under-checked.** Five findings (RUL-13, 16, 17, 37, 81) state a Conway fact
   as though it carried to pv 12, and it does not — Dijkstra omits the `IsPhase2Valid` byte
   from its mempool encoding, and parameterises the reference-script constants that Conway
   hardcodes.
2. **Golden-data fields are unreliable in both directions.** Ten "NONE / only a trace
   property" claims are false, and three "Existing golden data" claims point at tests that
   do not assert what is claimed.

A third, file-wide defect: **all 86 `Verified` lines read `NEW 2026-09-04, from the
rule-boundary pass`** — a provenance note, not the required
`<verdict> by review <date> — <clause>`. No finding carried an independent verification
verdict, which is why 62 of 86 needed correcting or refuting.

---

## Per-finding verdicts

| id | verdict | reason |
|---|---|---|
| RUL-01 | CONFIRMED | `Account.hs:213-217` + `Ledger.hs:366-374` exact; pre-CERTS read confirmed at `Shelley/Rules/Ledger.hs:338` |
| RUL-02 | CORRECTED | Misses Dijkstra SUBLEDGER, which runs the same check per sub-transaction (`SubLedger.hs:263`); "not after any withdrawal enacted this epoch" is backwards |
| RUL-03 | CORRECTED | Cross-ref "(RUL-82)" should be RUL-81; vector never exercises the `originalBytesSize` trap it names |
| RUL-04 | CORRECTED | Field is `Maybe DRep` (`Conway/State/Account.hs:295`), not `StrictMaybe`; "any `SJust`" should read "any `Just`" |
| RUL-05 | CONFIRMED | Both gates and both rule bodies exact; wire tags addable |
| RUL-06 | CORRECTED | Golden data mischaracterised — the existing test already pins the tight reject boundary; half the Haddock agrees with the code |
| RUL-07 | CORRECTED | Citation off by one at the front (504 is the type signature); one vector row is self-contradictory; "no test anywhere" over-strong |
| RUL-08 | CORRECTED | Cites the wrong decoder; both implementations reject, so severity is a grade too high |
| RUL-09 | CORRECTED | **Chain BROKEN**: `unsafeLinearExtendEpochInfo` extends to infinity, so `OutsideForecast` is unreachable and the vector's reject row does not exist |
| RUL-10 | CONFIRMED | `:439-442`, Dijkstra `:383`, SubUtxo `:243` all exact; vector discriminates |
| RUL-11 | CORRECTED | Two wrong cross-references; the self-spend vector is not constructible (`txouts` keys on the body hash) |
| RUL-12 | CONFIRMED | All three citations exact (Shelley `:453-459`, Alonzo `:309-311`, Babbage `:204-208`) |
| RUL-13 | CORRECTED | "wire = ledger + 1 for every Alonzo-and-later transaction" is **false for Dijkstra** (`OmitC`) |
| RUL-14 | CORRECTED | Citations exact; the "single-rounding trap" vector gives the same number under correct and wrong implementations; golden-data field false |
| RUL-15 | CORRECTED | Citation off by one (198 is the type signature); no vector row catches the `double` trap it names |
| RUL-16 | CORRECTED | "hardcoded, not governance-updatable" is **Conway-only**; vector cannot catch the per-tier-floor trap |
| RUL-17 | CORRECTED | Predicate and SUBUTXO gap exact; the Dijkstra cross-check row inherits RUL-13's error |
| RUL-18 | CORRECTED | Cross-ref "(RUL-81)" should be RUL-77; Dijkstra runs conservation **twice**, second under a different constructor |
| RUL-19 | CORRECTED | `TxCert.hs:643-660` exact; golden-data pointer needs a line and a non-discriminating caveat |
| RUL-20 | CORRECTED | `TxCert.hs:625-630` exact; the cited test name does not exist |
| RUL-21 | CORRECTED | Title **false**: `proposalProceduresTxBodyL` is an `OSet` and duplicates are a **decoder rejection**, not a double charge |
| RUL-22 | CONFIRMED | `:542-545` and `Shelley/TxOut.hs:94` exact |
| RUL-23 | CORRECTED | Core `pointwise` claim survives; **Allegra is not affected**; golden path `eras/mary/test-suite` does not exist |
| RUL-24 | CORRECTED | Semantics and arithmetic confirmed; "Existing golden data" is **false** — no Alonzo assertion exists |
| RUL-25 | CORRECTED | Citation `674-681` truncates before `constantOverhead = 160` at `:692` |
| RUL-26 | CORRECTED | `isMultiAssetSmallEnough` is a **decoder failure**, not an `assert`; Mary has no `maxValSize` parameter to ignore |
| RUL-27 | CONFIRMED | `:558-565` exact; `bootstrapAddressAttrsSize` verified; NONE confirmed by exhaustive grep |
| RUL-28 | CORRECTED | Breaks at Dijkstra: seven network predicates across four rules; the withdrawal one moves to ENTITIES and is **non-static** there |
| RUL-29 | CONFIRMED | `:312-314` exact; Dijkstra gate widening exact |
| RUL-30 | CONFIRMED | Cross-multiplication and `ceiling` verified; the `fee = 1` bullet genuinely discriminates |
| RUL-31 | CORRECTED | "negative-net case is NONE" is **false** — `Conway/Binary/Regression.hs:84-136` covers it |
| RUL-32 | CORRECTED | Vector pins no fee or percentage, so its "Accepted" bullet does not exclude a co-firing `InsufficientCollateral` |
| RUL-33 | CORRECTED | "Absent from Alonzo" confirmed (deleted by `546b83dd5`); the duplicate-`TxIn` bullet is **undecodable from pv 9** |
| RUL-34 | CORRECTED | Heading says "*two* failures"; body, deviation and vector all say three — three is right |
| RUL-35 | CONFIRMED | All three reported-value branches verified |
| RUL-36 | CORRECTED | "a *regular* output to a pointer address is still fine" is **false** under PlutusV4 |
| RUL-37 | CORRECTED | `pointWiseExUnits` exact; Dijkstra sums only the **top-level** transaction — the batch scope is wrong |
| RUL-38 | CORRECTED | The pv-9/10 window is right, but at pv ≥ 11 the check **moved** into PlutusV3+ script-context translation |
| RUL-39 | CORRECTED | `validateTxAuxData` is `const True` only in Shelley; golden data covers three arms, not one |
| RUL-40 | CORRECTED | "no unit assertion" is **false** — `Examples/Mir.hs:188-200` asserts the constructor |
| RUL-41 | CORRECTED | Babbage **reverses** the emission order; the Alonzo-vs-Babbage split is already tested |
| RUL-42 | CONFIRMED | `:294-298` exact; `originalBytes` payload verified |
| RUL-43 | CONFIRMED | `:258-274` exact; `extSymmetricDifference` verified |
| RUL-44 | CORRECTED | Vector arithmetic wrong by one epoch length — it demonstrates the very bug it warns against |
| RUL-45 | CORRECTED | Mechanism and all four arithmetic bullets right; "only a trace property" is **false** |
| RUL-46 | CORRECTED | "Existing golden data: NONE" is **false** for three of four constructors |
| RUL-47 | CORRECTED | Conway's constructor is `StakeKeyHasNonZeroAccountBalanceDELEG` (different name, tag 4) and the refund check runs **first** |
| RUL-48 | CONFIRMED | All three citations exact, including the inclusive `choose (0, unCoin minPoolCost)` |
| RUL-49 | CONFIRMED | Two-sided bound, both mismatches and the `Word64` wrap all verified |
| RUL-50 | **REFUTED** | The gate is `pv > ProtVer (natVersion @4) 0`, not `@5`. The check is **ON** at `(5,0)` |
| RUL-51 | CORRECTED | Provenance **RESOLVED** (line numbers were right); the "reachable early" claim is wrong |
| RUL-52 | CONFIRMED | Both ranges exact; gate `> natVersion @10` verified |
| RUL-53 | CORRECTED | Mechanism right; the "registered under an older deposit" accept case **is** tested |
| RUL-54 | CORRECTED | "pool first" holds only for a single-certificate transaction |
| RUL-55 | CONFIRMED | `GovCert.hs:210-219` exact; both predicates run |
| RUL-56 | CONFIRMED | `GovCert.hs:234-242` exact; `drepDepositL :: Lens' DRepState Coin` verified |
| RUL-57 | CORRECTED | `cgceCommitteeProposals` is committee-purpose-only **and pre-GOV**; a same-transaction proposal does not authorise |
| RUL-58 | CONFIRMED | `:522-530` and `:568-570` exact |
| RUL-59 | CORRECTED | Reject side **is** covered (`GovSpec.hs:100-118`), just far from the boundary |
| RUL-60 | CORRECTED | The UNVERIFIED is **settled**: a negative `Coin` is not decodable; all four vectors already tested |
| RUL-61 | CORRECTED | **Twelve** `/= 0` clauses (10 ungated + 2 gated), not ten |
| RUL-62 | CORRECTED | `preceedingHardFork` does **not** always walk ancestry — two overrides use the live `pp` version |
| RUL-63 | CONFIRMED | `:360-362` and `:409-418` exact; `gasExpiresAfter` never mutated |
| RUL-64 | CORRECTED | "Accepted at pv 9/10" omits the MEMPOOL twin, which **rejects the same transaction on submission** |
| RUL-65 | CORRECTED | The SPO vector bullet is wrong: `isBootstrapAction (ParameterChange{})` is unconditionally `True` |
| RUL-66 | CORRECTED | The `NewConstitution` vector is not constructible — that constructor has no policy field |
| RUL-67 | CORRECTED | Self-contradiction resolved **against** the leading claim: `certDState` is `certStateAfterCERTS` |
| RUL-68 | CORRECTED | The zero-threshold short circuit is a **redundant optimisation**, not the semantic rule described |
| RUL-69 | CORRECTED | All three comparisons confirmed; the cited golden data is boundary-blind |
| RUL-70 | CORRECTED | `RatifySpec.hs:873-916` is the wrong test (DRep active-voting-stake) |
| RUL-71 | CONFIRMED | Everything verified including `ensTreasury .~ Coin 0`; one material gap (`not rsDelayed`) noted below |
| RUL-72 | CONFIRMED | `:293-295` exact; cumulative decrement verified in ENACT |
| RUL-73 | CORRECTED | Accumulator quote faithful; the two named divergence causes are **both wrong** |
| RUL-74 | CORRECTED | Accumulator exact, arithmetic right, but **no vector discriminates** the stated trap |
| RUL-75 | **REFUTED** | `languagesUsed` derives from the **top-level transaction's needed scripts only** |
| RUL-76 | CONFIRMED | Both citations exact; the collateral asymmetry verified |
| RUL-77 | CONFIRMED | Both citations exact |
| RUL-78 | CONFIRMED | `Entities.hs:336-354` exact |
| RUL-79 | CONFIRMED | `:273-294` exact to the line; all arithmetic checks out |
| RUL-80 | CORRECTED | All four citations exact; the trailing UNVERIFIED is **settled** |
| RUL-81 | CORRECTED | "still the hardcoded 204 800" is **false for Dijkstra** — it is a real protocol parameter there |
| RUL-82 | CORRECTED | Inclusion list exact; omission list incomplete and "every omitted check maps to `error`" is **false** |
| RUL-83 | CORRECTED | "No predicate short-circuits" is **false**; bullets 3 and 4 mis-stated |
| RUL-84 | CORRECTED | The parenthetical "(except RUL-01 pre-Conway)" is **wrong for Alonzo and Babbage** |
| RUL-85 | CORRECTED | The Dijkstra sentence is wrong on **both** constructors it names; severity/label contradict the vector |
| RUL-86 | CORRECTED | "via DELEGS" mis-describes the mechanism; the vector does not apply to Dijkstra |

---

## Corrections

Exact replacement text, per finding, per field. Fields not listed are unchanged.

### RUL-02

**Applies to** →

> LEDGER, Conway (pv 9–11) and Dijkstra (pv 12); in Dijkstra also SUBLEDGER, per sub-transaction.

**Behaviour** — replace the clause *"not after this transaction's donation or after any treasury withdrawal enacted this epoch"* with:

> …i.e. the treasury pot as it stands for the whole block, not after this transaction's `treasuryDonation`. The value **does** already include every withdrawal enacted at the boundary *into* this epoch: `casTreasuryL %~ (<-> fromCompact (fold successfulWithdrawls))` runs in EPOCH (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:239`), and donations plus unclaimed deposits are added back at `:354`. Within an epoch `casTreasury` is constant: `LedgersEnv`'s `account` is threaded to every LEDGER call unchanged (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledgers.hs:209-222`), so every transaction in a block sees the same figure.

**Behaviour** — append:

> Dijkstra runs the identical check per sub-transaction: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubLedger.hs:263` — `runTest $ Conway.validateTreasuryValue txBody (chainAccountState ^. casTreasuryL)` — against the same `chainAccountState`, inside the same `topIsPhase2Valid == Phase2Valid` guard (`:261`). Every member of a batch may therefore carry its own `currentTreasuryValue`, and all of them must equal the same chain figure.

**Test vector** — append:

> - Dijkstra: a batch whose top-level transaction sets `currentTreasuryValue = SJust (Coin 1_000_000_000)` and whose sub-transaction sets `SJust (Coin 1_000_500_000)` is **rejected**, with `ConwayTreasuryValueMismatch` raised from SUBLEDGER, not LEDGER.

### RUL-03

**Applies to** — replace the cross-reference:

> LEDGER, Conway (pv 9–11); Dijkstra uses `batchNonDistinctRefScriptsSize` against a governance-updatable bound (RUL-81).

(The file currently says "(RUL-82)". RUL-82 is the SUBUTXO subset finding; the batch reference-script size is RUL-81.)

**Test vector** — append two rows:

> - Non-canonical-encoding case: the same script stored on a UTxO entry whose CBOR uses a non-minimal encoding. `txNonDistinctRefScriptsSize` sums `originalBytesSize` (`eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:167`) — the bytes as they arrived — so an implementation that re-serialises measures fewer bytes and accepts a batch the network rejects. This is the only row that exercises the second trap the finding names.
> - Constructibility note: the three rows above are realisable only by constructing the UTxO directly. A transaction creating an output that carries a 204 800-byte reference script would itself exceed `maxTxSize`, so this boundary cannot be reached through a chain of otherwise-valid transactions at mainnet parameters.

### RUL-04

**Behaviour** — replace *"any `SJust` in `dRepDelegationAccountStateL` satisfies the check"* with:

> any `Just` in `dRepDelegationAccountStateL` satisfies the check — the field is `Maybe DRep`, not `StrictMaybe DRep` (`dRepDelegationAccountStateL :: Lens' (AccountState era) (Maybe DRep)`, `eras/conway/impl/src/Cardano/Ledger/Conway/State/Account.hs:295`, instantiated for Conway at `:297-299`). The quoted `isNothing $ do …` block is the `Maybe` monad, consistent with that type.

### RUL-06

**Behaviour** — replace *"the Haddock immediately above says … treat the comment as wrong"* with:

> The Haddock immediately above is `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:417-420`. Its prose half is wrong — "The ttl field marks the top of an open interval, so it must be strictly less than the slot, so fail if it is (>=)" describes neither the code nor the intent, and the interval is in fact closed at the top. But its **formal line, `:420`, `> txttl txb ≥ slot`, matches the code exactly**. Treat the prose as wrong and the formal line as right; do not discard the whole block.

**Existing golden data** →

> `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:446-464` (`testExpiredTx`) already pins the **tight reject boundary**: `ttl = SlotNo 0` (`:460`) against `ledgerEnv' = LedgerEnv (SlotNo 1) …` (`:463`), asserting `ExpiredUTxO $ Mismatch (SlotNo 0) (SlotNo 1)` (`:449`) — that is `ttl = slot - 1`, the largest rejected value, not a "clearly-past ttl". The gap is the **accept** side only: `ttl == slot` has no test. Bounded search: `grep -rn --include='*.hs' 'ExpiredUTxO' .` over the whole repository yields exactly one hit outside `*/impl/src/`, that line 449.

### RUL-07

**Evidence** — correct the range:

> `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:505-509` (line 504 is the type signature and is not part of the quoted block). Cite `:502-509` if you want the confirming comment: `-- | Test if a slot is in the Validity interval. Recall that a ValidityInterval is a half Open interval, that is why we use (slot < top)`.

**Test vector** — replace the second row, which is self-contradictory as written ("largest rejected below / smallest accepted"):

> - Accepted: slot 1 000 000 (**smallest accepted** — the inclusive lower bound; slot 999 999 above is the largest rejected below it).

**Existing golden data** →

> NONE for the accept/reject boundary. Bounded search `grep -rn --include='*.hs' 'OutsideValidityIntervalUTxO' .` over the whole repository: every hit is under `eras/*/impl/src/` (definition, encoder, decoder, injection). The constructor *is* exercised generically by CBOR round-trip properties via `instance Arbitrary (AllegraUtxoPredFailure era)` at `eras/allegra/impl/testlib/Test/Cardano/Ledger/Allegra/Arbitrary.hs:104-106` (`arbitrary = genericArbitraryU`), so "the constructor has no test anywhere in the repository" is over-strong — say "no boundary test".

### RUL-08

**Evidence** →

> `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:505-509` (no guard in `inInterval`); the **transaction-body** decoders build the interval from two independent optional map keys with no cross-field check — `eras/allegra/impl/src/Cardano/Ledger/Allegra/TxBody.hs:199-207` (key 3, `invalidHereafter`) and `:212-220` (key 8, `invalidBefore`), and at HEAD `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:358` and `:374`. The standalone `instance DecCBOR ValidityInterval` (`Scripts.hs:153-159`) likewise has no cross-field check in either decoder-version branch, but it is **not** the path a transaction takes and should not be the primary citation.

**Severity** → `INTEROP` (was VALIDITY).

**Deviation** →

> INTEROP — a decode-time `invalidBefore <= invalidHereafter` check replaces `OutsideValidityIntervalUTxO` with a decoder error. Both implementations reject the transaction, and both therefore reject any block containing it; only the reported reason differs, which clients read.

**Consequence if wrong** →

> Same verdict, different reported reason. A wrongly-strict decoder produces a decode error where the ledger produces `OutsideValidityIntervalUTxO`. The transaction is rejected either way, and the block is rejected either way, because no valid block can contain such a transaction. The finding's earlier claim that this is "the difference between 'invalid block' and 'invalid transaction reason X'" is wrong.

### RUL-09

**Behaviour** — replace everything after *"only then is `epochInfoSlotToUTCTime …` required to be `Right`"* with:

> **That call always succeeds, so the predicate is unreachable.** `unsafeLinearExtendEpochInfo slotNo ei` extends the epoch info **to infinity** from the current slot — its own Haddock says so (`cardano-slotting-0.2.1.0/src/Cardano/Slotting/EpochInfo/Extend.hs:16-18`, "Given a basis point, use it and its slot length to impute a linear relationship between slots and time in order to extend an 'EpochInfo' to infinity") — and its `goTime` (`:54-66`) is
>
> ```haskell
> goTime = \sn ->
>   if sn <= basisSlot
>     then epochInfoSlotToRelativeTime_ underlyingEI sn
>     else do
>       let SlotNo slotDiff = sn - basisSlot
>       a1   <- epochInfoSlotToRelativeTime_ underlyingEI basisSlot
>       lgth <- epochInfoSlotLength_          underlyingEI basisSlot
>       pure $ addRelativeTime (multNominalDiffTime (getSlotLength lgth) slotDiff) a1
> ```
>
> `epochInfoSlotToUTCTime ei start sl = fromRelativeTime start <$> epochInfoSlotToRelativeTime ei sl` (`EpochInfo/API.hs:94-95`, with `epochInfoSlotToRelativeTime = epochInfoSlotToRelativeTime_` at `:114`). For `ifj > slotNo` the only lookups are at `basisSlot = slotNo`, the current slot, which is always translatable when a block is being applied at it; for `ifj <= slotNo` it delegates to the underlying `EpochInfo`, which handles past slots. So `isRight (…)` is `True` for **every** `invalidHereafter`, and `OutsideForecast` cannot fire. **The correct implementation of this predicate is a no-op.**
>
> This is deliberate. Before commit `3c602e12b` the extension was the *permissive* branch, applied only at pv 5 and 6 behind `allowOutsideForecastTTL`; that commit removed the switch, with the message that removing it "creates the same ledger state, proving the switch unnecessary". The extension is now unconditional in every era.
>
> The gate itself is still real and must be inherited: an `SNothing` upper bound, or an empty redeemer map, means the call is not made at all.

**Consequence if wrong** →

> Rejects a transaction the network accepts, if you implement a finite forecast horizon or run the check with the un-extended epoch info.

**Test vector** →

> Current slot `s`.
> - **Accepted (discriminating):** redeemers present, `invalidHereafter = SJust (SlotNo (s + 10_000_000_000))` — far beyond any forecast horizon. An implementation that consults the un-extended consensus `EpochInfo` fires `OutsideForecast (SlotNo (s + 10000000000))` here and rejects a transaction the network accepts. This is the only row that separates a correct implementation from the specific wrong one.
> - Accepted: **zero** redeemers, `invalidHereafter = SJust (SlotNo (s + 10_000_000_000))` — gate closed, no call.
> - Accepted: redeemers present, `invalidHereafter = SNothing` — gate closed.
> - Accepted: redeemers present, `invalidHereafter = SJust (SlotNo (s + 1))` — the ordinary case; also passes `OutsideValidityIntervalUTxO`, since `s < s+1`.
> - **There is no rejecting value of `invalidHereafter`.** Delete the `s + H + 1` row; `H = 3k/f = 129 600` is arithmetically right for mainnet but is not this predicate's boundary after linear extension.

**Severity** → `COSMETIC` (was CONSENSUS-CRITICAL). The predicate cannot change a verdict; the trap is a reimplementation hazard only.

**Deviation** →

> MECHANISM-FREE — every reachable input gives the same verdict (accept), so Bean may omit the check entirely. What Bean must **not** do is implement a finite forecast horizon, which would reject transactions the network accepts.

**Existing golden data** →

> NONE, and consistent with unreachability. Bounded search `grep -rn --include='*.hs' 'OutsideForecast' .` from the repository root returns 24 hits, **all** under `/src/` — zero test assertions anywhere.

### RUL-11

**Behaviour** — correct the cross-reference:

> …Dijkstra checks `allInputs` against the *original* UTxO **and, separately, spending inputs against the current UTxO** (RUL-76).

(The file currently says "(RUL-83)". RUL-83 is the no-short-circuit finding.)

**Behaviour** — append:

> The "cannot spend an output it creates" clause is true but **unreachable**: `txouts` keys every produced entry on the body hash — `txouts txBody = UTxO $ Map.fromList [ (TxIn transId idx, out) | … ] where transId = txIdTxBody txBody` (`libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:151-158`) — so a body whose input is `TxIn (txId T) 0` requires a hash fixpoint, which no adversary can construct. The source ordering is real; the divergence is not.

**Naive-implementation trap** →

> The load-bearing trap is checking the wrong *input set* for the era: Shelley/Allegra/Mary check `inputsTxBodyL` alone, Alonzo checks `inputsAndCollateral` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:526-529,549`), Babbage/Conway check `allInputs`, Dijkstra checks `allInputs` twice against two different UTxOs. Using Alonzo's set in Babbage accepts a transaction the network rejects. The "compute `txouts` first and union it into the UTxO" trap is **not** reachable — see above — and should be marked COSMETIC rather than dropped, so a reader does not re-derive it.

**Test vector** →

> Transaction `T` with one pre-existing input.
> - Rejected (**discriminating, Babbage/Conway/Dijkstra**): `inputs = {aPreExistingUtxoEntry}`, `referenceInputs = {TxIn h 0}` where `h` is any tx id absent from the UTxO → `BadInputsUTxO {TxIn h 0}`. Alonzo with the same shape **accepts**, because it checks `inputsAndCollateral` only. This row pins the era boundary.
> - Rejected: `inputs = {TxIn someUnknownId 0}` and nothing else in the UTxO → `BadInputsUTxO {TxIn someUnknownId 0}` **and** `ValueNotConservedUTxO` (both fire; failures accumulate — see RUL-83).
> - Accepted: `inputs = {aPreExistingUtxoEntry}`, size 1, present in the UTxO.
> - Dijkstra: an input present in `originalUtxo` but already consumed by an earlier sub-transaction passes the first check (`Rules/Utxo.hs:389`) and fails the second (`:392`).
> - **Not testable:** "a transaction spends an output it creates" — `txouts` keys on `txIdTxBody txBody`, so such an input needs a hash fixpoint.

(The file currently says "see RUL-84 for the interaction" on the co-firing row; the co-firing interaction is RUL-83.)

**Existing golden data** →

> `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:322-338` (`testSpendNonexistentInput`), whose assertion list is `:322-327` and whose input is `mkGenesisTxIn 42`, a nonexistent input — **not** a self-reference. It asserts both `ValueNotConservedUTxO` and `BadInputsUTxO`, which is also the file's proof that failures accumulate.

### RUL-13

**Applies to** →

> UTXO, Shelley → Dijkstra; the size/wire discrepancy exists at Alonzo (pv 5) through Conway (pv 11) only.

**Behaviour** — replace *"Therefore `ledgerSize = wireSize - 1` for every Alonzo-and-later transaction. For Shelley, Allegra and Mary the two coincide."* with:

> Therefore `ledgerSize = mempoolWireSize - 1` for every **Alonzo-, Babbage- and Conway-era** transaction: the mempool encoder is `toCBORForMempoolSubmission = … Rec AlonzoTx !> To atBody !> To atWits !> To atIsPhase2Valid !> E (encodeNullStrictMaybe encCBOR) atAuxData` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:496-503`, wired as `encCBOR` at `:513`), a four-element array, and `instance EncCBOR IsPhase2Valid where encCBOR = encCBOR . isPhase2Valid` (`:178-179`) emits one byte.
>
> For Shelley, Allegra and Mary the two coincide — the size encoder is `encodeListLen 3` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Tx.hs:158-162`) and the wire `EncCBOR` is `Rec ShelleyTx` with three fields (`:251-256`); Allegra and Mary reuse `sizeShelleyTxF` (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Tx.hs:79`, `eras/mary/impl/src/Cardano/Ledger/Mary/Tx.hs:70`).
>
> **In Dijkstra they coincide again.** Dijkstra's mempool encoder omits the flag:
>
> ```haskell
> -- eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:391-398
> toCBORForMempoolSubmission = \case
>   DijkstraTx {dtBody, dtWits, dtAuxData, dtIsPhase2Valid} ->
>     encode $ Rec DijkstraTx !> To dtBody !> To dtWits !> OmitC dtIsPhase2Valid
>              !> E (encodeNullStrictMaybe encCBOR) dtAuxData
> ```
>
> and `OmitC` emits nothing **and does not count toward the array length** — `gsize (OmitC _) = 0` (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Coders.hs:185`), `encodeClosed (OmitC _) = mempty` (`:218`). Dijkstra's size encoder is also `encodeListLen 3` (`Tx.hs:293-297`), so ledger size equals Dijkstra mempool wire size. The `+1` appears only in Dijkstra's **block** encoding, `toCBORForBlockInclusion tx = encodeListLen 4 <> body <> wits <> auxData <> isPhase2Valid` (`Tx.hs:411-417`), used at `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:185`. Alonzo through Conway have no per-transaction block array at all — blocks are segwit (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:485-488`).

**Behaviour** — also correct the assertion aside:

> …and a `PreCondition` assertion asserts the two agree (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:673-678`). It is compiled out by default: `globalAssertionPolicy` is `AssertionsOff` unless the `STS_ASSERT` cabal flag is set (`libs/small-steps/src/Control/State/Transition/Extended.hs:624-629`).

**Test vector** — append:

> - Dijkstra control: the same transaction shape has ledger size == mempool wire size, but block-inclusion size == ledger size + 1. An implementation that hard-codes "wire − 1" for all post-Alonzo eras is one byte low on Dijkstra's mempool path and correct only against the block encoding.

### RUL-14

**Naive-implementation trap** — replace the second sentence:

> The second trap is `int size * int feePerByte` in Java, which overflows silently at 2^31. `int * long` is **not** a hazard: Java's binary numeric promotion widens the `int` to `long` before the multiply, so the finding's original wording ("`int size * long feePerByte` … overflowing 32-bit before the widening") is wrong.

**Test vector** — replace the whole "Single-rounding trap" paragraph with two rows that actually separate `ceiling(script) + floor(refScript)` from a single rounding. Conway, `txFeePerByte = 44`, `txFeeFixed = 155381`, `prMem = 577/10000`, `prSteps = 721/10_000_000`, `minFeeRefScriptCostPerByte = 15`, stride 25 600, multiplier 6/5, ledger size 500:

> Fixed terms: size `44 × 500 = 22_000`; flat `155_381`; sum `177_381`.
> Ref-script term at `refScriptsSize = 51_201` (two full tiers, remainder 1): `acc = 25600×15 + 25600×18 = 384_000 + 460_800 = 844_800`, next tier price `21.6`, exact rational `844_821.6`, single terminal `floor` ⇒ **`844_821`**. (`51_201 < ppMaxRefScriptSizePerTxG = 204_800`, so it is a legal size.)
>
> - **Case A — catches floor-at-the-end.** `exUnits = (mem 1, steps 1)`. Script term `ceiling(0.0577 + 0.0000721) = ceiling(0.0577721) = 1`.
>   `minFee = 177_381 + 1 + 844_821 = 1_022_203`. Accepted at `fee = 1_022_203`; rejected at `1_022_202`.
>   A single-`floor`-at-the-end implementation computes `floor(177_381 + 0.0577721 + 844_821.6) = floor(1_022_202.6577721) = 1_022_202` and **accepts a transaction the network rejects**.
> - **Case B — catches ceiling-at-the-end.** `exUnits = (mem 8, steps 0)`. Script term `ceiling(8 × 577/10000) = ceiling(0.4616) = 1`.
>   `minFee = 177_381 + 1 + 844_821 = 1_022_203`. Accepted at `1_022_203`.
>   A single-`ceiling`-at-the-end implementation computes `ceiling(177_381 + 0.4616 + 844_821.6) = ceiling(1_022_203.0616) = 1_022_204` and **rejects a transaction the network accepts**.
>
> Cases A and B together pin `ceiling(script) + floor(refScript)` against both single-rounding variants; neither case alone can. The original rows (`refScriptsSize = 1`, `exUnits = (mem 1, steps 1)`) give `177_397` under the correct implementation *and* under single-ceiling-at-the-end, so they cannot detect the trap the finding names — they only re-test RUL-15's ceiling.

**Existing golden data** →

> `eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/Golden.hs:230-268` (`goldenMinFee`, wired in at `:86`) is a **real assertion**, not a comment. It decodes a mainnet block (`golden/hex-block-node-issue-4228.cbor`, `:243-251`), builds `pp` with `txFeePerByte = 44`, `txFeeFixed = 155381`, `priceMemory = 0.0577`, `priceSteps = 0.0000721` (`:259-266`), and asserts
>
> ```haskell
> :268   Coin 1006053 `shouldBe` alonzoMinFeeTx pp firstTx
> ```
>
> pinning the whole composition (size term + flat term + `txscriptfee`) end to end against the historical node bug that computed 1 001 829 (`:237-242`). It does **not** cover the Conway reference-script tier, nor the acceptance boundary of RUL-12.

### RUL-15

**Evidence** — correct the range:

> `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:199-203` (line 198 is the type signature and is not part of the quoted block).

**Behaviour** — append the supporting types, all verified:

> `prMem, prSteps :: NonNegativeInterval` (`ExUnits.hs:172-174`), and `newtype NonNegativeInterval = NonNegativeInterval (BoundedRatio NonNegativeInterval Word64)` (`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:469-470`) — exact rational, `Word64`-backed. `newtype ExUnits = WrapExUnits {unWrapExUnits :: ExUnits' Natural}` (`ExUnits.hs:104`), so `m` and `s` are unbounded.

**Test vector** — append the row that catches the `double` trap the finding names (none of the existing three do):

> - `exUnits = (mem 0, steps 110_000_000)`: the exact value is `110_000_000 × 721/10_000_000 = 11 × 721 = 7931` **exactly**, so the ledger's `ceiling` is **7 931**. A `double` implementation computes `110000000 * (721.0/1e7) = 7931.000000000001` and returns **7 932** — one lovelace high, rejecting a transaction paying the true minimum. This is the only row that separates exact rational arithmetic from IEEE-754; the `(1,1)` and `(1_000_000, 500_000_000)` rows agree under `double`.

**Existing golden data** →

> NONE for the rounding boundary. Bounded search `grep -rn --include='*.hs' 'txscriptfee' .`: the only use outside `libs/cardano-ledger-core/src/` and `eras/alonzo/impl/src/` is a generator, `eras/alonzo/test-suite/src/Test/Cardano/Ledger/Alonzo/AlonzoEraGen.hs:496`. The function *is* pinned indirectly by `eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/Golden.hs:268` through `alonzoMinFeeTx`.

### RUL-16

**Applies to** →

> UTXO fee, Conway (pv 9–11) with the hardcoded stride and multiplier; Dijkstra (pv 12) runs the **same algorithm** but with **governance-updatable** `refScriptCostStride` and `refScriptCostMultiplier`. Every number in the test vector below is Conway-specific.

**Behaviour** — replace *"both `L.to . const`, i.e. hardcoded and not governance-updatable (`FEE-36`)"* with:

> …both `L.to . const` in Conway (`eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:984-985`), i.e. hardcoded and not governance-updatable there (`FEE-36`). **This is Conway-only.** In Dijkstra they are first-class protocol parameters:
>
> ```haskell
> -- eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:942-943
> ppRefScriptCostMultiplierG = ppLensHKD . hkdRefScriptCostMultiplierL
> ppRefScriptCostStrideG     = ppLensHKD . hkdRefScriptCostStrideL
> ```
>
> with real fields `dppRefScriptCostStride :: !(THKD ('PPGroups 'NetworkGroup 'SecurityGroup) f (NonZero Word32))` and `dppRefScriptCostMultiplier :: … PositiveInterval` (`:197-198`), `PParamsUpdate` fields (`:340-341`), update application (`:296-297`), CBOR (`:437-438`), JSON keys `"refScriptCostStride"` / `"refScriptCostMultiplier"` (`:365-366`, `:385-386`), and `PParam` registry entries (`:646-647`, lenses at `:689-713`).

**Naive-implementation trap** →

> Flooring each tier's contribution separately (the natural loop body `total += floor(stride * price)`). With Conway's stride 25 600 and base 15 the first **four** tier contributions — `384 000`, `460 800`, `552 960`, `663 552` — are integers, so this only bites from the fifth tier on: the first size at which the two disagree is **128 002**, and per-tier flooring is wrong for **61 442** of the 204 801 legal sizes.
>
> Two claims from the earlier draft are retracted: "every tier after the first is fractional, 4 times out of 5" is false (tier 1's price is exactly 18 and the first four *contributions* are integral); and "using `double` for `1.2^k × basePrice` drifts after a handful of tiers" is not demonstrated — swept over all 204 801 legal Conway sizes with base 15, `double` never diverges from the exact rational. It may still drift for other base prices or for Dijkstra's parameterisations, but that is not shown here.

**Test vector** — append the discriminating rows (every value recomputed exactly):

> - size `128_001` ⇒ `acc = 25 600 × (15 + 18 + 21.6 + 25.92 + 31.104) = 2 857 574.4`, tier price now `37.3248`, so `floor(2 857 574.4 + 37.3248) = **2_857_611**`. A per-tier-floor implementation also gives 2 857 611 — still agrees.
> - size `128_002` ⇒ `floor(2 857 574.4 + 74.6496) = floor(2 857 649.0496) = **2_857_649**`. A per-tier-floor implementation gives **2 857 648**. **This is the smallest size at which the trap is observable.**
> - size `204_800` (Conway's `ppMaxRefScriptSizePerTx`) ⇒ exact `6 335 648.5632`, ledger **6 335 648**; per-tier floor gives **6 335 646**, two lovelace low.

**Test vector** — fix the reason on the last existing row:

> - size `0` ⇒ `Coin 0`. Note the term *is* computed and evaluates to `floor(0 + 0 × 15) = 0`; it is not skipped. "no reference scripts ⇒ no term" is the wrong reason for the right number.

### RUL-17

**Test vector** — replace the third row:

> - Alonzo/Babbage/Conway cross-check: the **mempool** encoding of the accepted transaction is 16 385 bytes, so an implementation comparing `serialise(tx).length` fires `MaxTxSizeUTxO (Mismatch 16385 16384)` on a transaction the network accepts.
> - Dijkstra cross-check: the mempool encoding is **also 16 384** bytes — the `IsPhase2Valid` flag is `OmitC`-omitted (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:397`) — so the wire-size confusion does **not** appear on Dijkstra's mempool path. It appears only against the block encoding `toCBORForBlockInclusion` (`Tx.hs:411-417`), which is 16 385.

**Existing golden data** →

> NONE, confirmed exhaustively: `grep -rn --include='*.hs' 'MaxTxSizeUTxO' .` over the whole repository returns **zero** hits outside `eras/*/impl/src/` — no test, golden or otherwise. `SubMaxTxSizeUTxO` is declared (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:79`), encoded (`:277`), decoded (`:297`) and injected (`:313`), but never produced — see RUL-82.

### RUL-18

**Applies to** →

> UTXO, all eras; Dijkstra evaluates it batch-wide and adds a second, legacy-mode-only per-transaction pass reporting `ValueNotConservedInLegacyMode` (RUL-77).

(The file currently says "(RUL-81)". RUL-81 is the batch reference-script size.)

### RUL-19

**Existing golden data** →

> `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/DelegSpec.hs:209-216` (registration/deregistration round trip). Accept-side only, and **non-discriminating**: ImpTest computes the transaction's change with the same `shelleyConsumed`/`produced` pair the rule uses (`eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/ImpTest.hs:1198-1199`), so a wrong refund formula cancels on both sides and the test still passes. The ordering-reversed case is NONE.

### RUL-20

**Existing golden data** →

> `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:39` (`describe "Register and re-register pools"`, e.g. `:186`, `:195`). The test name `"re-register a pool"` cited in the catalogue does not exist. Accept-side only and non-discriminating for the same reason as RUL-19. The duplicate-in-one-transaction case is NONE.

**Behaviour** — append the counterpart asymmetry, which the finding does not state:

> The stake-key half of the same function has **no** deduplication: `numKeys = getSum @Int $ foldMap' (\x -> if isRegStakeTxCert x then 1 else 0) certs` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:624`) — a plain count. Two `RegTxCert` for the same credential in one transaction are charged **twice**, even though DELEG rejects the second. The source comment at `:601-610` states the pool rule and its rationale explicitly.

### RUL-21

**Title** →

> RUL-21: Conway's deposit total adds `numProposals × ppGovActionDeposit` and `numRegDRep × ppDRepDeposit`; the proposal container is an `OSet`, so the count is of **distinct** proposals and a duplicate proposal is a **decoder rejection**, not a double charge

**Deviation** →

> MUST-INHERIT — the two extra deposit terms decide the total that conservation must balance, and the proposal count is a count of distinct proposals.

**Behaviour** — replace *"The proposal container is an `OSet`, so structurally identical proposals are already deduplicated by the *decoder*"* with:

> The proposal container is `proposalProceduresTxBodyL :: Lens' (TxBody l era) (OSet.OSet (ProposalProcedure era))` (`eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:638`), whose `length` is the number of **distinct** elements. Two structurally identical proposals are not deduplicated and do not pay twice — the transaction **fails to decode**: `decodeOSet = decodeSetLikeEnforceNoDuplicates (flip snoc) (\oset -> (size oset, oset))` (`libs/cardano-data/src/Data/OSet/Strict.hs:109-110`), which reaches `decodeListLikeEnforceNoDuplicates` and fails when the decoded element count differs from the final size (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1057-1076`). This is ungated by decoder version, so it holds from Conway on.

**Test vector** — append:

> - Undecodable: two structurally identical `ProposalProcedure`s in one transaction. This is a deserialisation failure, not `ValueNotConservedUTxO` and not a doubled deposit.

### RUL-23

**Title** — replace "Allegra/Mary" with "Mary":

> RUL-23: Mary uses `Val.pointwise (<)`, which for any output holding a positive token is **always false** — the min-ada check silently does not apply to multi-asset outputs in the current source

**Applies to** →

> UTXO, Mary (pv 4). Allegra (pv 3) runs the same predicate body but with `type instance Value AllegraEra = Coin` (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Era.hs:41`) and a flat `getMinCoinTxOut pp _txOut = pp ^. ppMinUTxOValueL` (`eras/allegra/impl/src/Cardano/Ledger/Allegra/TxOut.hs:31`), so for Allegra it reduces to `c < ppMinUTxOValue` and behaves exactly as RUL-22. Only Mary has a `MultiAsset` component for the conjunct to be vacuous over.

**Behaviour** — append:

> The Allegra rule's own comments at `eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:213` and `:269` both refer to `scaledMinDeposit`; that is true only for Mary (`eras/mary/impl/src/Cardano/Ledger/Mary/TxOut.hs:33`). The ungated refactor that introduced the current form is `3c1740839cd7fcf20c3841ff57786f5cc451e412` (2022-02-11), which replaced `not (Val.pointwise (>=) …)` with `Val.pointwise (<) …`.

**Existing golden data** →

> `eras/shelley-ma/test-suite/src/Test/Cardano/Ledger/Mary/Golden.hs:83-215` (`goldenScaledMinDeposit`, wired at `eras/shelley-ma/test-suite/test/Tests.hs:81`) pins `Coin 1407406` for exactly the vector's value at `:87-94`. That is a test of `scaledMinDeposit`, **not** of the rule — nothing exercises the predicate. The path `eras/mary/test-suite` cited in the catalogue **does not exist**; only `eras/mary/impl` does. The `shelley-ma` test-suite is the right home.

### RUL-24

**Existing golden data** →

> NONE for Alonzo. The only `OutputTooSmallUTxO` assertion in the repository is Shelley's `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:546` (`testOutputTooSmall`), which exercises RUL-22's predicate, not Alonzo's. `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs` asserts only `WrongNetworkInTxBody` (`:44`) and `ExUnitsTooBigUTxO` (`:88`). Bounded search: `grep -rn --include='*.hs' 'OutputTooSmallUTxO' .` over the whole repository — two test hits total, neither Alonzo. The catalogue's "reject side only" is therefore wrong in the other direction: there is no Alonzo test at all.

**Test vector** — append the non-obvious ordering, which the existing rows do not surface:

> - Ordering cross-check: a multi-asset output with **no** datum hash (`utxoEntrySize = 27 + 11 = 38`, `minCoin = 1_310_316`) costs **less** than an ada-only output **with** a datum hash (`27 + 2 + 10 = 39`, `minCoin = 1_344_798`). An implementation that treats the datum-hash surcharge as smaller than one asset entry gets both boundaries wrong in opposite directions.

### RUL-25

**Evidence** — correct the range:

> `eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:674-692`. The cited `674-681` stops before the constant the finding relies on: `constantOverhead = 160` is at `:692`, and the source's own worked example — "the absolute minimum value will be 857690, because TxOut without staking address can't be less than 39 bytes" — is at `:685-691`, which independently corroborates the test vector's `857 690`.

### RUL-26

**Behaviour** — replace the `isMultiAssetSmallEnough` sentence in the Test vector's "Independent hard cap" bullet, and restate it as a decoder fact:

> Independent hard cap, enforced by the **decoder**, not by an assertion: `decodeMultiAsset` ends with `ma <$ unless (isMultiAssetSmallEnough ma) (fail "MultiAsset is too big to compact")` (`eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:337`), ungated by decoder version. The same predicate also appears as `Control.Exception.assert` at `:599` and `:745`, both compiled out under `-O`, so the assertion is not what enforces it. With one policy and `n` assets, `n = 1488` gives `44 × 1488 + 28 = 65 500 <= 65 535` (accepted) and `n = 1489` gives `65 544 > 65 535`, at which point the transaction **fails to decode** — it is never an `OutputTooBigUTxO`.

**Test vector** — replace the Mary bullet:

> - Mary: the identical `Value` at 4 000 bytes is accepted, at 4 001 rejected. There is **no `maxValSize` protocol parameter in Allegra or Mary at all** — `ppMaxValSizeL` is `AlonzoEraPParams`-only (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:143`) — so "set it to 100 000 and the bound is still 4 000" is not constructible; the 4 000 is an `Int64` literal in the rule body (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:258`).

**Existing golden data** →

> `eras/shelley-ma/test-suite/test/Test/Cardano/Ledger/Mary/Examples/MultiAssets.hs:121-124`. The catalogue's `eras/mary/test-suite` path does not exist. No boundary test at 4 000/4 001 or at `ppMaxValSize`/`+1`.

### RUL-28

**Applies to** →

> UTXO, Shelley → Conway (the third check from Alonzo). In Dijkstra only (1) and (2) remain in UTXO.

**Behaviour** — append:

> From Dijkstra the withdrawal check leaves UTXO entirely. It runs in ENTITIES (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:284`, `runTest $ Shelley.validateWrongNetworkWithdrawal network (tx ^. bodyTxL)`) and in SUBENTITIES (`.../Rules/SubEntities.hs:257`), reported as `WrongNetworkInWithdrawals` / `SubWrongNetworkInWithdrawals` (`Entities.hs:374`, `SubEntities.hs:317`); the old constructor is dead in Dijkstra's UTXO — `Conway.WrongNetworkWithdrawal _ _ -> error "Impossible: \`WrongNetworkWithdrawal\` for UTXO"` (`.../Rules/Utxo.hs:610`). Dijkstra additionally introduces `WrongNetworkInDirectDeposits`, `WrongNetworkInAccountBalanceIntervals` and `WrongNetworkInStartingAccountBalanceIntervals` (`Entities.hs:116-130`, run at `:285-287`). That is **seven** network predicates across four rules, not three. Note also that the ENTITIES checks use `runTest`, so unlike their UTXO ancestors they are **not** static and are **not** skipped on mempool re-application.

**Test vector** — append:

> - Dijkstra: one Mainnet withdrawal on a Testnet node ⇒ `WrongNetworkInWithdrawals`, raised from ENTITIES, **not** `WrongNetworkWithdrawal` from UTXO. A harness that expects the Conway constructor sees a different `ApplyTxError` for the same verdict.

### RUL-31

**Existing golden data** →

> `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:154-178` asserts `IncorrectTotalCollateralField (DeltaCoin 3_000_000) (Coin 1_000_000)` from collateral inputs of 5 000 000 minus a return of 2 000 000 — direct confirmation of the net semantics. The **negative-net case is covered**, contrary to the catalogue: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Binary/Regression.hs:84-136`, `it "InsufficientCollateral is not encoded with negative coin #4198"`, round-trips the failure through CBOR at version 11. The accepted net-boundary case (net exactly equal to the required amount) is NONE.

### RUL-32

**Test vector** — replace the preamble line so the "Accepted" row is unambiguous:

> `collateralPercentage = 150`, `fee = 200_000` (so the required collateral is 300 000 and `validateInsufficientCollateral` passes throughout), collateral inputs summing to `Coin 5_000_000`, return `Coin 4_000_000` ⇒ net `Coin 1_000_000`.

Without pinning the fee and percentage, the "Accepted: `totalCollateral = SJust (Coin 1_000_000)`" row does not exclude a co-firing `InsufficientCollateral`, and a reader cannot tell whether the transaction is accepted for the reason the finding is about.

### RUL-33

**Applies to** →

> UTXO. Runs in Babbage (pv 7–8), Conway (pv 9–11) and Dijkstra (pv 12). **Absent from the current Alonzo transition** — the call was deleted by `546b83dd5` (2022-12-12, "Redo how we manage deposits (#3127)"), leaving only the specification comment at `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:584` with no `runTest` beneath it. The predicate function itself still exists at `:484-495`. It was enforced throughout mainnet's Alonzo, so a replay of pv 5–6 must still apply it (`UTX-17`).

**Deviation** →

> MUST-INHERIT + REPORT-UPSTREAM — the `<=` bound and the set-size count must be copied; the Alonzo omission is a regression with a named commit and should be reported.

**Severity** → `CONSENSUS-CRITICAL` (was VALIDITY).

**Test vector** — replace the third row:

> - Accepted **at pv 7–8 only**: 4 collateral entries on the wire of which two are identical ⇒ set size 3. At decoder version ≥ 9 (Conway) the same bytes are a **deserialisation failure** — `decodeSet` routes through `decodeSetLikeEnforceNoDuplicates` from version 9 (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:942-952`, enforcement at `:1057-1076`) — so this row is unreachable in the eras where the predicate actually runs alongside it, and cannot be used as a general "set, not list" probe.
> - Word16 typing: `maxCollateralInputs = 3`, 3 distinct accepted, 4 distinct rejected — this is the row that pins `<=` and the `Word16` width.

### RUL-34

**Title** →

> RUL-34: `NoCollateralInputs` tests the **UTxO-restricted** collateral map, so a collateral input that is not in the UTxO produces *three* failures

(The body, the Deviation clause and the test vector already say three; only the heading says two.)

**Behaviour** — sharpen the `ScriptsNotPaidUTxO` sentence:

> …`ScriptsNotPaidUTxO` reports the same map filtered by `not . vKeyLocked` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:344-345`). `vKeyLocked` is `isKeyHashAddr` / `isKeyHashCompactAddr` (`:275-279`), and `isKeyHashCompactAddr cAddr = isBootstrapCompactAddr cAddr || not (isPayCredScriptCompactAddr cAddr)` (`:271-273`) — so a **Byron bootstrap address also passes**. "the address must be a key hash" is too narrow; the test is "not a script payment credential".

**Severity / Deviation** — split, since the two halves differ:

> **Severity**: CONSENSUS-CRITICAL for the `ScriptsNotPaidUTxO` half (a script-locked collateral input is rejected). INTEROP for the `NoCollateralInputs` half.
> **Deviation**: MUST-INHERIT for `ScriptsNotPaidUTxO`; CLIENT-CONTRACT for `NoCollateralInputs` — testing the declared set instead of the resolved map never flips a verdict, because `BadInputsUTxO` rejects the transaction anyway; only the failure list differs, and that list is CBOR-serialised to node-to-client clients.

### RUL-36

**Behaviour** — replace *"A *regular* output to a pointer address is still fine — the restriction is on the collateral return alone"* with:

> A *regular* output to a pointer address is still fine **at the UTXO level** — the restriction is on the collateral return alone. It is **not** fine end to end: in Dijkstra a pointer address in any output that reaches a **PlutusV4** script context fails translation with `PointerPresentInOutput` — `StakeRefPtr _ -> Left . inject . PointerPresentInOutput @era $ NES.singleton txOutSource` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:734`, reached from `toPlutusTxOut` at `:682`) — surfacing as `CollectErrors [BadTranslation …]`, not as a UTXO failure. PlutusV1–V3 contexts carry no such check (bounded search: `StakeRefPtr` in `eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs` and `eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs` — zero hits).

**Severity** → `CONSENSUS-CRITICAL` (was VALIDITY). It runs under `ValidateAll` in block validation; `failOnJustStatic` only removes it from mempool re-application.

### RUL-37

**Behaviour** — append the Dijkstra scope, which the finding gets wrong by omission:

> In Dijkstra the sum is **not** batch-wide. `totExUnits` reads only the top-level transaction's redeemer map (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxWits.hs:36`); SUBUTXO runs no execution-unit check at all (`.../Rules/SubUtxo.hs:322` is `ExUnitsTooBigUTxO _ -> error "Impossible: \`ExUnitsTooBigUTxO\` for SUBUTXO"`); and the block-level bound folds over top-level transactions alone (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Bbody.hs:167-176`, called from `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Bbody.hs:370`). A sub-transaction's declared units are therefore bounded by nothing. Contrast RUL-29, where the collateral gate *does* widen to the batch. Whether this is intended is **UNVERIFIABLE** from this tree; the Dijkstra sub-transaction specification would settle it.

**Evidence** — replace the second line (`ExUnits.hs:152-157`) with:

> `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:152-157` (`pointWiseExUnits` / `zipSemiExUnits`); `:166-167` (`instance Ord OrdExUnits where compare = coerce (zipSemiExUnits compare)` — exactly the lexicographic ordering on `(mem, steps)` that the trap warns against, with the source's own comment at `:86`, "It is deliberate that there is no Ord instance, use `pointWiseExUnits` instead"); and `:90-92, 104-106` for the summation. `ExUnits` is `ExUnits' Natural` whose `Semigroup` is derived `via InstantiatedAt Measure`, which is `plus` — `instance Measure a => Prelude.Semigroup (InstantiatedAt Measure a) where (<>) = coerce $ plus @a` (`measures:src/Data/Measure/Class.hs:196-198`) — applied componentwise through the Generic instance, `gplus (l1 :*: r1) (l2 :*: r2) = gplus l1 l2 :*: gplus r1 r2` (`:261-263`; the `Measure (InstantiatedAt Generic a)` instance is at `:216-218`), bottoming out in `instance Measure Natural where … plus = (Prelude.+)` (`:98-100`) — **unbounded**. The fixed-width `Measure` instances instead use `checkedPlus`, which *throws* `DataMeasureClassOverflowException` (`:130-163`, exception at `:181`); `ExUnits` never takes that branch. A Java port holding execution units in `long` therefore **wraps silently** where the ledger either sums exactly or throws.

### RUL-38

**Title** →

> RUL-38: `BabbageNonDisjointRefInputs` is a phase-1 UTXO predicate only at protocol majors 9 and 10; from pv 11 the same disjointness requirement **moves** into PlutusV3-and-later script-context translation

**Behaviour** — append:

> The requirement does not disappear at pv 11 — it relocates. `when (pvMajor ltiProtVer >= natVersion @11) $ checkReferenceInputsNotDisjointFromInputs txBody` (`eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:521`, in the PlutusV3 context builder), with the check itself at `:852-863`:
>
> ```haskell
> checkReferenceInputsNotDisjointFromInputs txBody =
>   case toList (txInputs `Set.intersection` refInputs) of
>     (x : xs) -> Left . inject $ ReferenceInputsNotDisjointFromInputs @era $ x :| xs
>     []       -> Right ()
> ```
>
> In Dijkstra it is unconditional in both the V3 and V4 context builders (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:450` and `:620`). It surfaces as `CollectErrors [BadTranslation (ReferenceInputsNotDisjointFromInputs …)]` from UTXOS, not as a UTXO predicate failure.

**Test vector** — replace the last row:

> - At pv 11 and pv 12 the UTXO predicate is off, but the verdict depends on the script language: **accepted** with no Plutus script and with PlutusV1/V2; **rejected** with PlutusV3 or later, as `CollectErrors [BadTranslation (ReferenceInputsNotDisjointFromInputs [i])]`. An implementation that simply drops the check at pv 11 accepts a PlutusV3 transaction the network rejects.

**Existing golden data** →

> `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxosSpec.hs:107-130` and `:133-150` cover **both** sides of the pv-11 split, including the language dependence. The catalogue's "reject side at pv 9/10" understates it.

### RUL-39

**Behaviour** — correct the pre-Alonzo claim:

> `validateTxAuxData` is `const True` only in **Shelley** (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxAuxData.hs:97`). Allegra and Mary use ``\_ _ as -> as `deepseq` True`` (`eras/allegra/impl/src/Cardano/Ledger/Allegra/TxAuxData.hs:104`, `eras/mary/impl/src/Cardano/Ledger/Mary/TxAuxData.hs:34`) — it forces the auxiliary data but cannot fail, so `InvalidMetadata` is still unreachable in Shelley, Allegra and Mary. From Alonzo it examines only the **Plutus** scripts in the auxiliary data; native scripts pass unconditionally (`UTX-70`).

**Existing golden data** →

> `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/UtxowSpec.hs:93-105` (`MissingTxMetadata`), `:108-115` (`MissingTxBodyMetadataHash`) and `:118-131` (`ConflictingMetadataHash`) — **three** of the four arms, not one. The two-failure arm (`ConflictingMetadataHash` together with `InvalidMetadata`) and `InvalidMetadata` on its own are genuinely NONE.

### RUL-40

**Existing golden data** →

> `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/Mir.hs:188-200` (`mirFailWits`) asserts `MIRInsufficientGenesisSigsUTXOW` with a concrete 4-element genesis-delegate set. "only a trace property; no unit assertion" is **false**. The accept-side boundary (exactly a quorum) is NONE.

### RUL-41

**Behaviour** — append the ordering flip:

> The emission order changes at Babbage. Shelley and Alonzo emit Missing then Extraneous (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:393-396`); Babbage, Conway and Dijkstra emit **Extraneous first**:
>
> ```haskell
> -- eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:215-223
> babbageMissingScripts _ sNeeded sRefs sReceived =
>   sequenceA_
>     [ failureOnNonEmptySet extra   Shelley.ExtraneousScriptWitnessesUTXOW
>     , failureOnNonEmptySet missing Shelley.MissingScriptWitnessesUTXOW
>     ]
>   where
>     neededNonRefs = sNeeded `Set.difference` sRefs
>     missing       = neededNonRefs `Set.difference` sReceived
>     extra         = sReceived `Set.difference` neededNonRefs
> ```
>
> Note also that Babbage subtracts `sRefs` from `sNeeded` first, so a needed script supplied *only* as a reference script is neither missing nor extraneous.

**Evidence** — replace the Babbage line:

> `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:215-223` (`babbageMissingScripts`, reversed order and the `sRefs` subtraction) and `:232-244` (`validateFailedBabbageScripts`, which filters `scriptsProvided` by `scriptIsNeeded && scriptDoesNotValidate` — needed only).

**Existing golden data** →

> `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/UtxowSpec.hs:133-147` already asserts the Alonzo-versus-Babbage native-script-scope split directly. `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:379-405` (not `379-403`) asserts the two-failure set for the vkey analogue.

### RUL-44

**Test vector** — the arithmetic is wrong by one epoch length, and as written it demonstrates the very bug the finding's trap field warns against. Replace the whole vector:

> Epoch length 432 000 with epoch 0 starting at slot 0, `stabilityWindow = 129_600`, current epoch 300. First slot of epoch **301** = `432_000 × 301 = 130_032_000`; `tooLate = 130_032_000 - 129_600 = 129_902_400`.
> - Accepted: `slot = 129_902_399` (largest accepted).
> - Rejected: `slot = 129_902_400` → `MIRCertificateTooLateinEpochDELEG (Mismatch (SlotNo 129902400) (SlotNo 129902400))` — supplied equal to expected is not a contradiction; the relation is `RelLT`.
> - Rejected: `slot = 129_902_401`.
>
> The catalogue's figures (first slot of epoch 301 = 129 600 000, `tooLate` = 129 470 400) are `432_000 × 300`, i.e. the **current** epoch's first slot — exactly the trap named in "Naive-implementation trap". An implementation with that bug reproduces the catalogue's expected values, so the vector as written cannot detect it.
>
> Delete the "Degenerate: at chain slot 0" row. `*-` clamps to 0 only when `epochLength × (curEpoch + 1) <= stabilityWindow`, which requires `stabilityWindow >= epochLength` — false for mainnet (129 600 < 432 000) and for `testGlobals` (33 < 100). The clamp is unreachable.

### RUL-45

**Behaviour** — sharpen the two negativity checks, which are applied to different maps:

> …At pv > 4 the union is `Map.unionWith (<>)` and `all (>= mempty)` is checked on the **combined** map `cm` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:394-395`), so an existing positive entry can absorb a negative delta. At pv <= 4 `all (>= mempty)` is checked on the **raw certificate map** `credCoinMap` before any union (`:398`), so a single negative entry is rejected regardless of what is already accumulated. Same operator, two different operands.

**Existing golden data** →

> `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/MirTransfer.hs:159-183` asserts `InsufficientForInstantaneousRewardsDELEG` four times with concrete pots; `:140` and `:148` assert `MIRProducesNegativeUpdate`; `:191` and `:199` the pv-4 counterparts; `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/Mir.hs:205-221` covers the epoch-boundary side. "only a trace property (`UTX-80`)" is **false**. The pv-4-versus-pv-5 union-semantics boundary is NONE.

### RUL-46

**Existing golden data** →

> `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/MirTransfer.hs:223` and `:231` assert `InsufficientForTransferDELEG`; `:124` and `:132` assert `MIRTransferNotCurrentlyAllowed` at pv 4. "NONE" is **false** for three of the four constructors. Only `MIRNegativeTransfer` is genuinely uncovered, and so is the `Coin 0` accept boundary.

### RUL-47

**Behaviour** — replace the last sentence (*"Conway's form is identical in shape"*):

> Conway's form is **not** identical. The constructor is renamed — `StakeKeyHasNonZeroAccountBalanceDELEG Coin` (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:110`, CBOR tag 4 at `:137-138` and `:153`) rather than Shelley's `StakeKeyNonZeroAccountBalanceDELEG` — and one further failure runs **ahead** of it: `failOnJust checkInvalidRefund id` at `:268`, then `failOnJust checkStakeKeyHasZeroRewardBalance (injectFailure . StakeKeyHasNonZeroAccountBalanceDELEG)` at `:269-271`, then `StakeKeyNotRegisteredDELEG` at `:272-275`. The Conway order is refund → balance → not-registered, three deep, not two.

**Test vector** — append:

> - Conway, credential `c` registered with balance `Coin 1` and stored deposit `Coin 2_000_000`, certificate `ConwayUnRegCert c (SJust (Coin 999_999))` ⇒ **two** failures in order: `RefundIncorrectDELEG (Mismatch (Coin 999999) (Coin 2000000))` then `StakeKeyHasNonZeroAccountBalanceDELEG (Coin 1)`. A port that emits Shelley's constructor name, or that orders balance before refund, produces a different `ApplyTxError`.

### RUL-51

**Evidence** — replace the whole block, including the UNVERIFIED paragraph, which is now settled:

> `cardano-slotting-0.2.1.0`, `src/Cardano/Slotting/Slot.hs:136-141`:
>
> ```haskell
> -- | Convenience function for doing binary operations on two `EpochNo`s
> binOpEpochNo :: (Word64 -> Word64 -> Word64) -> EpochNo -> EpochNo -> EpochNo
> binOpEpochNo op en1 en2 = EpochNo $ op (unEpochNo en1) (unEpochNo en2)
>
> -- | Add a EpochInterval (a positive change) to an EpochNo to get a new EpochNo
> addEpochInterval :: EpochNo -> EpochInterval -> EpochNo
> addEpochInterval (EpochNo n) (EpochInterval m) = EpochNo (n + fromIntegral @Word32 @Word64 m)
> ```
>
> The catalogue's quote is byte-identical and its line numbers were right; only the path was wrong (it cited a `/private/var/tmp/...` `dist-newstyle` copy). Provenance: `cabal.project:36-38` pins `index-state: cardano-haskell-packages 2026-08-07T15:03:01Z`, and no `cardano-ledger` cabal file bounds `cardano-slotting` above `>=0.2`; CHaP pins 0.2.1.0 to `IntersectMBO/cardano-base` rev `a02ed49194501620f03b2f868aabd5a48ebde937`, subdir `cardano-slotting` (`cardano-haskell-packages/_sources/cardano-slotting/0.2.1.0/meta.toml`). Verified by reading that git object directly, and independently by fetching `https://chap.intersectmbo.org/package/cardano-slotting-0.2.1.0.tar.gz`. Version 0.2.0.0 has the same two functions at `:135-140` with a plain `fromIntegral` — semantically identical — so the conclusion is robust across both. **Delete the UNVERIFIED paragraph.**
>
> Consumers: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:303-306`, `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:294` and `:334`, `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:443`, `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:310`.

**Behaviour** — replace the reachability sentence (*"On a chain that starts at epoch 0 and accumulates dormant epochs before any proposal, this is reachable early with a small `ppDRepActivity`"*):

> This is **not reachable through the STS**. `vsNumDormantEpochs` starts at 0 (`eras/conway/impl/src/Cardano/Ledger/Conway/State/VState.hs:76`), is incremented by at most one per epoch (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:204`) and is reset to 0 on any proposal (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:327`), so `numDormantEpochs <= currentEpoch` is invariant and the subtraction cannot underflow; at pv 9 the subtraction is skipped entirely (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:286-292`). The wrap remains a hard contract on the arithmetic primitive — a fuzzer driving `computeDRepExpiry` directly, or any future caller without that invariant, hits it — but it is not reachable from a valid chain.

**Test vector** — relabel:

> Function-level vector, driven against `computeDRepExpiry` directly rather than through the rule (the state-machine invariant above rules it out end to end): `ppDRepActivity = EpochInterval 20`, `currentEpoch = 5`, `vsNumDormantEpochs = 100` ⇒ `(5 + 20) - 100` in `Word64` = `2^64 - 75` = `18_446_744_073_709_551_541`. (2^64 = 18 446 744 073 709 551 616.) Java's signed `long` gives `-75` instead, and every subsequent `<=`/`<` comparison flips.

**Applies to** — append `POOL retirement (`Pool.hs:310`), CERTS dormant-expiry bumps (`Certs.hs:294`, `:334`), DELEG MIR deadline (`Deleg.hs:443`)`.

### RUL-53

**Existing golden data** →

> `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/LedgerSpec.hs:134-153` **is** the "registered under an older `keyDeposit`" case: it registers, changes `ppKeyDeposit` by governance, then unregisters with the *stored* amount and expects success. Note it is marked `disableInConformanceIt`, so the Agda conformance suite does not run it. The catalogue's "that case is NONE" is wrong. `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/DelegSpec.hs` covers the reject side at both protocol versions.

### RUL-54

**Behaviour** — append the ordering caveat:

> `DelegStakeVote` runs both checks, pool first, within a single certificate's `case` arm. That the **reported** failure list shows pool before DRep holds only when the certificate is the sole certificate in the transaction: small-steps prepends within a rule (`libs/small-steps/src/Control/State/Transition/Extended.hs:708`) and re-reverses on every sub-rule lift (`:721`), and CERTS self-recurses once per certificate (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:251-255`), so with more than one certificate the pairwise order alternates with the certificate's index. This ordering is DERIVED from the accumulator, not observed — no ImpTest in the repository produces two failures from one certificate.

**Test vector** — qualify the last row:

> - Rejected at pv 10 with **two** failures, pool first: `ConwayDelegCert c (DelegStakeVote P (DRepCredential d))` **as the transaction's only certificate**. With other certificates present the relative order in the reported list depends on this certificate's index — see the Behaviour note.

### RUL-57

**Behaviour** — replace the `isPotentialFutureMember` sentence:

> …`isPotentialFutureMember` scans `cgceCommitteeProposals`, which is **committee-purpose only** — it is built as `proposalsWithPurpose grCommitteeL proposals` (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:386`) and passed into `CertsEnv` at `:413`, reaching `GovCert.hs:87`. That is behaviourally equivalent to "every proposal", since only `UpdateCommittee` can name a cold credential, but it is not literally every proposal. More importantly, the proposal set is read from `govState` **before** GOV runs (`Ledger.hs:385`), and CERTS precedes GOV, so an `UpdateCommittee` proposed in the **same transaction** does **not** authorise a hot key in that transaction — the proposal must already be in the state.

**Test vector** — append:

> - Rejected: `k` appears only in an `UpdateCommittee` proposed by **this same transaction** → `ConwayCommitteeIsUnknown k`. The proposal set GOVCERT sees is the pre-GOV one.

**Existing golden data** →

> `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovCertSpec.hs:196-209` covers the accept-via-pending-proposal case directly, not just the reject side.

**Severity** → `CONSENSUS-CRITICAL` (was VALIDITY). It decides certificate validity and therefore transaction validity, exactly like RUL-52 through RUL-56.

### RUL-59

**Existing golden data** →

> `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs:146` uses `addEpochInterval curEpochNo (EpochInterval 1)` — the smallest **accepted** value. The reject side is **not** NONE: `GovSpec.hs:100-118` asserts `ExpirationEpochTooSmall`, but with `EpochNo 1` against a current epoch in the 900–1100 range, i.e. nowhere near the boundary. The gap is a reject case at exactly `currentEpoch`, not the reject side as such.

### RUL-60

**Behaviour** — replace the hedged UNVERIFIED clause:

> `Coin` wraps `Integer`, so a negative amount is representable in the Haskell type — but it is **not decodable from CBOR**. `instance FromCBOR Coin where fromCBOR = Coin . toInteger <$> Plain.decodeWord64` (`libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:108-113`), reached from `TreasuryWithdrawals` through the `Map AccountAddress Coin` decoder (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:879-881`, `:941`, `:959`). `decodeWord64` rejects CBOR major type 1, so every entry lies in `[0, 2^64 - 1]` and `{a ↦ 5, b ↦ -5}` cannot reach this predicate. **The UNVERIFIED marker is settled; delete it.**

**Existing golden data** →

> `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs:1108-1135` covers **all four** of the vector's rows — the empty map, a single zero entry, two zero entries, and the mixed zero/non-zero accept. "reject side, empty map" understates it.

### RUL-61

**Title** →

> RUL-61: `MalformedProposal` is a conjunction of **twelve** `/= 0` well-formedness clauses on a `PParamsUpdate`, two of them version-gated, plus "the update is not empty"

**Deviation** →

> MUST-INHERIT — the ten ungated `/= 0` clauses, the two version-gated ones, and the non-empty test decide proposal acceptance.

**Behaviour** — correct the count:

> The `and` list at `eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:936-955` has **thirteen** elements: ten ungated `/= 0`-shaped clauses (`:939-949` — `maxBBSize`, `maxTxSize`, `maxBHSize`, `maxValSize`, `collateralPercentage`, `committeeMaxTermLength`, `govActionLifetime`, `poolDeposit`, `govActionDeposit`, `drepDeposit`), two version-gated `/= 0` clauses (`:950-951` `coinsPerUTxOByte`, skipped at pv 9; `:953-954` `nOpt`, enforced only from pv 11), and one non-emptiness clause (`:952`). That is twelve `/= 0` clauses in total, not ten.

**Behaviour** — append the Dijkstra divergence:

> Dijkstra has its own `ppuWellFormed _pv ppu` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:895-921`) which **ignores the version argument**, drops both gates, and adds `isValid (/= EpochInterval 0) ppuEMaxL` (`:912`). A port that reuses Conway's clause set at pv 12 accepts an `eMax = 0` proposal the network rejects.

### RUL-62

**Behaviour** — replace *"The 'previous' version is `preceedingHardFork`, which walks the proposal ancestry, so a chain of hard-fork proposals in one transaction is validated link by link"*:

> The "previous" version comes from `preceedingHardFork` (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:680-695`), which walks the proposal ancestry via `proposalsLookupId` **only** in its `otherwise` branch (`:691-694`). Two conditions short-circuit that walk and compare against the **live** `pp ^. ppProtocolVersionL` instead (`:681-690`): when the proposal's parent equals the current hard-fork root, and when `Just (pvMajor newProtVer) > succVersion (pvMajor (pp ^. ppProtocolVersionL))`. So a chain of hard-fork proposals in one transaction cannot skip a major version, and the reference version is not always the ancestor's.

**Test vector** — split into the two branches:

> Ancestry branch: previous hard-fork proposal declares `ProtVer 10 3`, live `pp` version is `ProtVer 10 0`.
> - Accepted: `(11, 0)`. Accepted: `(10, 4)`.
> - Rejected: `(11, 1)` → `ProposalCantFollow prevGaid (Mismatch (ProtVer 11 1) (ProtVer 10 3))`.
> - Rejected: `(10, 5)`, `(10, 3)`.
>
> Live-version branch: no prior hard-fork proposal, live `pp` version `ProtVer 10 0`.
> - Rejected: `(12, 0)` → the mismatch names `ProtVer 10 0`, the **live** version, not `ProtVer 10 3`.

**Existing golden data** →

> `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs:1190-1204` and `:1205-1219` exercise both branches.

### RUL-64

**Behaviour** — append the mempool twin, which changes the practical verdict at pv 9/10:

> The same predicate is enforced at pv <= 10 by the **MEMPOOL** rule as a soft rejection:
>
> ```haskell
> -- eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Mempool.hs:128-140
> unless (hardforkConwayDisallowUnelectedCommitteeFromVoting protVer) $
>   let addPrefix = ("Unelected committee members are not allowed to cast votes: " <>)
>    in failOnNonEmpty
>         (unelectedCommitteeVoters
>            (ledgerState ^. lsUTxOStateL . utxosGovStateL . committeeGovStateL)
>            (ledgerState ^. lsCertStateL . certVStateL . vsCommitteeStateL)
>            (tx ^. bodyTxL . votingProceduresTxBodyL))
>         (ConwayMempoolFailure . addPrefix . T.pack . show . NE.toList)
> ```
>
> with the source comment "This check can completely be removed once mainnet switches to protocol version 11, since the same check has been implemented in the GOV rule" (`:129-130`). So at pv 9 and pv 10 such a transaction is **valid inside a block but refused on submission**, with a `ConwayMempoolFailure` carrying Haskell `show` output rather than `UnelectedCommitteeVoters`.

**Test vector** — replace the first row:

> - At pv 9 and pv 10: **accepted in a block**, but **rejected by the mempool** with `ConwayMempoolFailure "Unelected committee members are not allowed to cast votes: [CommitteeVoter …]"`. The two paths disagree, and a reimplementation must reproduce both.
> - At pv 11: rejected in both paths, from GOV, as `UnelectedCommitteeVoters [CommitteeVoter h]`.

**Existing golden data** →

> `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/LedgerSpec.hs:288-325`, `.../Imp/GovCertSpec.hs:229-263`, `.../Imp/GovSpec.hs:748-760`.

### RUL-65

**Test vector** — replace the SPO row, which is wrong as written:

> - An SPO voting on the same `ParameterChange` at pv 9 is **accepted** by `checkBootstrapVotes` unconditionally: `isBootstrapAction (ParameterChange {}) = True` with no inspection of the update (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:633-639`). Whether the vote survives is decided by a *different* predicate, `checkVotersAreValid` → `isStakePoolVotingAllowed`, which yields `VotingThreshold pvtPPSecurityGroup` iff the update touches a `SecurityGroup` parameter and `NoVotingAllowed` otherwise (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:350-355`, `:387-404`), reported as `DisallowedVoters`. The catalogue's "accepted iff `isBootstrapAction (ParameterChange …)` — which depends on the specific update" is wrong on both halves.

**Existing golden data** →

> `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs:1290-1297` shows the SPO and committee votes succeeding at pv 9 while the DRep vote on the same action fails — the exact discriminating shape.

### RUL-66

**Test vector** — replace the `NewConstitution` row, which is not constructible:

> - Accepted: `HardForkInitiation SNothing (ProtVer 11 0)` while the constitution's guardrails hash is `SJust g` — the check is never reached because `HardForkInitiation` **has no policy field**. Only `ParameterChange` and `TreasuryWithdrawals` carry a `StrictMaybe ScriptHash` (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:864-903`; `NewConstitution` is `StrictMaybe (GovPurposeId 'ConstitutionPurpose)` plus `Constitution era`, `:898-902`). "`NewConstitution …` with any policy field" cannot be written.

### RUL-67

**Behaviour** — the finding contradicts itself; replace everything from *"— so an account registered by a certificate **in the same transaction** does **not** count"* to the end of the paragraph:

> From pv 10 both are checked with `isAccountRegistered` against `certDState ^. accountsL`, where `certDState = certState ^. certDStateL` and `certState` is GOV's environment field (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:462`, `:470`). Conway's LEDGER binds that field to **`certStateAfterCERTS`** — the state after every certificate in this transaction has been applied:
>
> ```haskell
> -- eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:425-437
> proposalsState <- trans @(EraRule "GOV" era) $ TRC
>   ( GovEnv (txIdTxBody txBody) curEpochNo pp
>       (govState ^. constitutionGovStateL . constitutionGuardrailsScriptHashL)
>       certStateAfterCERTS                     -- :433
>       (govState ^. committeeGovStateL)
>   , proposals, govSignal )
> ```
>
> with `certStateAfterCERTS` produced at `:410-416`. So an account registered by a certificate **in the same transaction does count**. Dijkstra wires it identically, with `certStateAfterENTITIES` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:457`) and `certStateAfterSubEntities` (`.../Rules/SubLedger.hs:283`). Do not conflate this with UTXOW, which *is* handed the pre-CERTS `certState` (`Conway/Rules/Ledger.hs:444-455`, RUL-86) — the two environments are deliberately different.

**Test vector** — remove the ordering claim, which has no meaning here:

> - Accepted at pv 10 when the same transaction carries `RegCert (credential of r)`. Certificates and proposals are separate `TxBody` fields and are not interleaved; CERTS runs to completion before GOV, so there is no "before the proposal" ordering to arrange.

### RUL-68

**Behaviour** — replace the short-circuit sentence:

> …`minBound :: UnitInterval` is `0`, and the `r == minBound` disjunct is an **optimisation, not a semantic rule**: the ledger's own comments say "Short circuit on zero threshold in order to avoid redundant computation" (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:173`, and again at `:233`). Because `%?` returns `0` on a zero denominator (`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes/NonZero.hs:150-153`) and `0 >= 0` holds, a zero threshold accepts with or without the disjunct — including the `0/0` case. An implementation that omits it is bit-for-bit conformant.

**Behaviour** — append two omissions:

> Two further facts the finding does not state. At pv 9 **every** DRep threshold is reset to `def = minBound`, not just the ones for actions DReps may not vote on: `| hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL) = def` (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:515-520`), with the comment "We reset all (except InfoAction) DRep thresholds to 0 during bootstrap phase". And `NoVotingAllowed` is not committee-specific: SPOs get it for `NewConstitution`, `TreasuryWithdrawals` and non-security `ParameterChange` (`Internal.hs:387-405`).

**Deviation** — split:

> MUST-INHERIT for the inclusive `>=`, for `%?` returning `0` on a zero denominator, and for `SNothing` meaning "never ratifiable". MECHANISM-FREE for the `r == minBound` short circuit, which is a pure optimisation.

**Test vector** — replace the abstain row so it discriminates (see "Vectors that do not discriminate" below):

> - Committee threshold **7/10**, five members: 3 yes, 1 abstain, 1 no ⇒ abstain is removed from the denominator (`Ratify.hs:160`, `Just Abstain -> (yes, tot)`), ratio `3/4 = 0.75 >= 0.7` ⇒ **accepted**. An implementation that leaves abstainers in the denominator gets `3/5 = 0.6 < 0.7` ⇒ rejected. At the catalogue's threshold of 3/5 both readings accept, so that row cannot detect the error.

### RUL-69

**Test vector** — add the missing preconditions and mark the discriminating row:

> `currentEpoch = 500`, committee threshold `1/2`, `ppCommitteeMinSize = 0` (so the min-size path does not interfere), two members `a` (expiry 500) and `b` (expiry 600), **both registered in `csCommitteeCreds` with a `CommitteeHotCredential` and neither resigned** — otherwise `accumVotes` drops them for a different reason (`Ratify.hs:154-156`). `a` votes yes, `b` votes no.
> - Correct: both count ⇒ `1/2 >= 1/2` ⇒ **accepted**.
> - With `>=` as the exclusion test: `a` is dropped ⇒ `0/1` ⇒ **rejected**. This is the discriminating row.
> - `currentEpoch = 501`: `a` is dropped under both readings ⇒ rejected. The divergence exists in exactly one epoch.

**Existing golden data** →

> `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs` exercises the accumulators, but **cannot** catch a `>` → `>=` mutation. `CommitteeRatifySpec.hs:287-294` draws the current epoch from `choose (100, 1000)` and non-expired member expiries from `choose (1000, maxBound)`, so `currentEpoch == expiry` has probability about `1/901 × 2^-64`; `DRepRatifySpec.hs:112-157` uses expiry/epoch pairs `(9,10)`, `(10,5)`, `(3,5)`, all of which agree under both operators. The equality boundary is NONE.

### RUL-70

**Existing golden data** →

> `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs:1758-1821` (`it "proposals to update the committee get delayed if the expiration exceeds the max term"`) and the `committeeMaxTermLengthSpec` block at `:1823-2023`. The cited `:873-916` is a **different test** — it constructs `newCommitteMembers` with `addEpochInterval curEpochNo (EpochInterval 10)` as scaffolding for a DRep active-voting-stake scenario and asserts nothing about `validCommitteeTerm`.

### RUL-71 — CONFIRMED, additions only (not one of the 60 CORRECTED)

Everything RUL-71 asserts is verified. The two items below are **omissions to fill**, not
errors to fix; the applier should add them without changing the finding's verdict.

**Behaviour** — append the conjunct the finding omits, which can *cause* the expiry it describes:

> Ratification requires **five** conjuncts, not the acceptance test alone (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:337-341`): `prevActionAsExpected gas ensPrevGovActionIds && validCommitteeTerm govAction ensCurPParams reCurrentEpoch && not rsDelayed && withdrawalCanWithdraw govAction ensTreasury && acceptedByEveryone env st gas`. `rsDelayed` is set by `& rsDelayedL .~ delayingAction govAction` on every enactment (`:350`), with
>
> ```haskell
> -- :283-290
> delayingAction NoConfidence {}        = True
> delayingAction HardForkInitiation {}  = True
> delayingAction UpdateCommittee {}     = True
> delayingAction NewConstitution {}     = True
> delayingAction TreasuryWithdrawals {} = False
> delayingAction ParameterChange {}     = False
> delayingAction InfoAction {}          = False
> ```
>
> Once a delaying action is enacted, **every later action in the same signal fails the conjunction** — and if such an action is past its expiry it is then swept into `rsExpired` on the way out. A delaying action can therefore cause a later action to expire that would otherwise have been ratified.

**Behaviour** — qualify the base case:

> The empty-signal base case is `SSeq.Empty -> pure $ st & rsEnactStateL . ensTreasuryL .~ Coin 0` (`:360`). This is a bookkeeping reset, not a treasury drain: EPOCH overwrites the field immediately afterwards via `applyEnactedWithdrawals` (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:245`). It is observable only if `EnactState` is serialised or hashed; treat it as MECHANISM-FREE otherwise.

### RUL-73

**Naive-implementation trap** — both named causes are wrong; replace:

> Computing the denominator as `Σ stake − Σ abstain` from one traversal. That is arithmetically the same *only if* `totalActiveStake` equals the sum of `individualTotalPoolStake`. The two come from different computations: `pdTotalActiveStake` is `sumAllActiveStake` over every active-stake credential (`libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:423-425`, `:486`; `libs/cardano-ledger-core/src/Cardano/Ledger/State/Stake.hs:157-159`), while each `individualTotalPoolStake` is `sumCredentialsCompactActiveStake activeStake spsDelegators` over one pool's delegator set (`SnapShots.hs:237`). They agree only if the delegator sets partition the active stake.
>
> Two causes named in the earlier draft are **retracted**: "rounding in the compact representation" is wrong — both are exact `Word64` sums; and "a pool present with zero stake" is wrong — such a pool contributes 0 to both accumulators and is in any case dropped by `guard (spssNumDelegators spss > 0)` (`SnapShots.hs:475`).

**Behaviour** — append the sharpest boundary, which the finding misses entirely:

> `pv` in this accumulator is **not** the epoch's protocol version. It is `rs ^. rsEnactStateL . ensProtVerL` (`Ratify.hs:175`), the version in the `EnactState` being built, which ENACT overwrites on a hard fork (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:93-96`). Since `actionPriority HardForkInitiation = 3` is lower than `ParameterChange = 4` (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:534-544`), a hard fork out of pv 9 enacted **earlier in the same signal** flips the SPO non-voter default for every action processed after it, within one epoch boundary.

**Test vector** — add the missing precondition and correct the wording:

> Three pools with stake 40, 30, 30 (total 100), action `ParameterChange` **whose update modifies a `SecurityGroup` parameter**, with `pvtPPSecurityGroup = 1/2`. Without that precondition `votingStakePoolThreshold` returns `NoVotingAllowed → SJust minBound` and the SPO body accepts unconditionally, making all three rows vacuous.
> - pv 10, A yes (40), B no (30), C does not vote and has no default: ratio `40 / (100 − 0) = 2/5`; `2/5 >= 1/2` false ⇒ the SPO body does not accept.
> - pv 9, same votes: C's non-vote counts as abstain ⇒ ratio `40 / (100 − 30) = 4/7 ≈ 0.571`; `4/7 >= 1/2` true ⇒ the SPO body accepts. Same votes, opposite outcome across pv 9/10.
> - `HardForkInitiation` with the same votes at pv 9: C's non-vote counts as **no** (it stays in the denominator) ⇒ `40/100` ⇒ does not accept.
>
> Read "the SPO body accepts" rather than "ratified" throughout: ratification needs all five conjuncts of RUL-71 plus the committee and DRep bodies.

### RUL-74

**Test vector** — none of the five rows discriminates at threshold `1/2`; replace with rows that do:

> `reDRepDistr = {DRepCredential d₁ ↦ 50, DRepCredential d₂ ↦ 30, DRepAlwaysAbstain ↦ 20}`, action `ParameterChange`, current epoch 500.
> - **Expired-DRep row, threshold 7/10.** `d₁` votes yes, `d₂` is expired (`drepExpiry = 499`): correct ratio `50/50 = 1 >= 0.7` ⇒ accepted. An implementation that leaves expired DReps in the denominator as implicit "no" gets `50/80 = 0.625 < 0.7` ⇒ rejected. At the catalogue's `1/2` both readings accept.
> - **Unregistered-DRep row, threshold 1/4.** `d₁` votes **no**, `d₂` votes yes but is absent from `reDRepState`: correct ratio `0/50 = 0 < 0.25` ⇒ not accepted. An implementation that counts the unregistered yes vote gets `30/80 = 0.375 >= 0.25` ⇒ accepted. At the catalogue's `1/2` both readings reject.
> - **`DRepAlwaysNoConfidence` row** — the finding's headline claim currently has no vector at all. Distribution `{DRepCredential d₁ ↦ 50, DRepAlwaysNoConfidence ↦ 50}`, `d₁` votes yes, threshold 6/10: on `ParameterChange` the ratio is `50/100 = 0.5 < 0.6` ⇒ not accepted; on `NoConfidence` it is `100/100 = 1 >= 0.6` ⇒ accepted. Same distribution, same votes, opposite outcome by action type.
> - `DRepAlwaysAbstain`'s 20 is never in the denominator in any row above.
> - Degenerate: only `DRepAlwaysAbstain` in the distribution ⇒ `0 %? 0 = 0` ⇒ not accepted unless the threshold is `minBound`.

### RUL-80

**Existing golden data** — the trailing UNVERIFIED is settled:

> `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/EntitiesSpec.hs:287-309` asserts all four boundary shapes, including the pair the catalogue flagged: `bal == hi - 1` accepted (`:305`) and `bal == hi` rejected (`:306`). `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Examples.hs` is a CBOR golden only. **Delete the UNVERIFIED sentence.**

**Title** — the superlative survives, but scope it:

> The "only place in the ledger" claim holds within a bounded search: `grep -rn --include='*.hs' 'Inclusive|Exclusive' libs/ eras/`, excluding `testlib/` and `test/`, finds the `newtype Inclusive` / `newtype Exclusive` definitions at `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:817` and `:820` and no consumers other than `AccountBalanceInterval` and its conformance translation. State the scope in the finding rather than asserting it unconditionally.

### RUL-81

**Behaviour** — replace *"compared `<= ppMaxRefScriptSizePerTxG` (still the hardcoded 204 800)"*:

> …compared `<= ppMaxRefScriptSizePerTxG`. In Dijkstra that is **not** the hardcoded 204 800 — it is a real, governance-updatable protocol parameter: `ppMaxRefScriptSizePerTxG = ppLensHKD . hkdMaxRefScriptSizePerTxL` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:940`), backed by the field `dppMaxRefScriptSizePerTx :: !(THKD ('PPGroups 'NetworkGroup 'SecurityGroup) f Word32)` (`:195`), with a `PParamsUpdate` field (`:339`), update application (`:295`), CBOR (`:436`), the JSON key `"maxRefScriptSizePerTx"` (`:364`, `:384`) and a `PParam` registry entry (`:645`). Conway's `L.to . const $ 200 * 1024` (`eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:982`) does not carry to Dijkstra. The 204 800 in the vector below is the Conway-inherited *default*, not a constant.

**Test vector** — add the smallest rejected total and the parameter caveat:

> All figures assume `maxRefScriptSizePerTx = 204_800`; in Dijkstra this is a protocol parameter and governance can change it.
> - Accepted: top-level references a 102 400-byte script, one sub-transaction references a second 102 400-byte script ⇒ total 204 800 (largest accepted).
> - Rejected (**smallest rejected**): top-level references a 102 400-byte script, one sub-transaction references a 102 401-byte script ⇒ total 204 801 → `DijkstraTxRefScriptsSizeTooBig (Mismatch 204801 204800)`. The catalogue's 204 802 row sits two above the bound and cannot detect an off-by-one.
> - Rejected (double-count): both the top-level transaction **and** a sub-transaction reference the *same* 102 401-byte entry ⇒ total 204 802, even though only 102 401 distinct bytes exist.
> - Conway control: the same top-level transaction alone measures 102 401 and is accepted.

### RUL-82

**Behaviour** — replace the omission sentence:

> It is **not** checked for fee, value conservation (either constructor), execution units, any collateral predicate, `PtrPresentInCollateralReturn`, `WithdrawalsExceedAccountBalance` or `BabbageNonDisjointRefInputs` — fourteen `error "Impossible"` arms at `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:310-333`. Transaction size is the **exception** to "every omitted check maps to `error`": `MaxTxSizeUTxO m -> SubMaxTxSizeUTxO m` (`:313`) is a live mapping, but SUBUTXO never calls `validateMaxTxSizeUTxO`, so `SubMaxTxSizeUTxO` is dead code that nonetheless has a constructor (`:79`) and CBOR tag 2 (`:277`, `:297`).
>
> One further asymmetry the finding does not state: SUBUTXO's empty-input check is **non-static** (`runTest $ Shelley.validateInputSetEmptyUTxO txBody`, `:243`) where the top-level one is static (`runTestOnSignal`, `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:383`), and SUBUTXO's `BabbageOutputTooSmallUTxO` is **static** (`runTestOnSignal`, `:252`) where the top-level one is not (`runTest`, `Rules/Utxo.hs:427`). The same two predicates have opposite staticness at the two levels.

**Evidence** — correct the characterisation:

> `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:233-265` (the transition body, which is the authoritative inclusion list) and `:307-333` (`dijkstraUtxoToDijkstraSubUtxoPredFailure` — fourteen `error "Impossible"` arms and eleven live mappings, one of which, `SubMaxTxSizeUTxO`, is unreachable).

**Test vector** — make it self-contained:

> Preconditions: `ppCoinsPerUTxOByte = 4_310` and an ada-only enterprise output whose decode span is 39 bytes, so `(160 + 39) × 4310 = 857_690` (RUL-25).
> - Accepted: sub-transaction `S` has zero fee — SUBUTXO never checks a fee.
> - Rejected: `S` has an empty spending input set → `SubInputSetEmptyUTxO`, even though the top-level transaction has inputs.
> - Rejected: `S`'s output is `Coin 857_689` → `SubBabbageOutputTooSmallUTxO`.
> - Rejected: `S`'s validity interval excludes the current slot → `SubOutsideValidityIntervalUTxO`.
> - Phase-2-invalid batch: `S`'s output does not appear in the UTxO and its `treasuryDonation` is not accumulated.

### RUL-83

**Title** →

> RUL-83: Predicates almost never short-circuit, so a transaction on one boundary is routinely rejected for a *second*, unexpected reason — with three exceptions that suppress whole blocks of checks

**Behaviour** — replace the first sentence and add the exceptions:

> `runClause (Predicate cond orElse val)` records the failure and returns a dummy value (`libs/small-steps/src/Control/State/Transition/Extended.hs:703-708`), and `runClause (SubTrans …)` accumulates the sub-rule's failures and **continues with the state the failing sub-rule returned** (`:713-723`). So a CERTS, GOVCERT or GOV failure does not abort the transaction, and UTXOW still runs in full.
>
> There are **three exceptions**, and they matter. `IfFailureFree` (`:699-702`), reached through `whenFailureFree` / `whenFailureFreeDefault` (`:479-487`), branches on whether any failure has already accumulated — and the `Failing` flag is **inherited from every ancestor rule**, not just the current one (`:689-695` and `:713-715`, where `runClause (SubTrans …)` passes `isFailingNow` into `goSTS`; `applySTSOpts` seeds it with `NotFailing` at `:583-590`). Consequences:
>
> 1. Any earlier LEDGER or UTXO failure suppresses **all Plutus evaluation**, and therefore `ValidationTagMismatch`, because UTXOS runs last (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:586-588`) and its script step is `when2Phase $ whenFailureFree $ mapM_ (action . evalPlutusScripts) scriptsWithContext` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:180-182`; Babbage `Rules/Utxos.hs:145-146` and `:208-209`; Conway inherits Babbage's).
> 2. A Conway or Dijkstra **mempool** submission whose inputs are all spent produces exactly one failure and never enters LEDGER at all (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Mempool.hs:121-126`; `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Mempool.hs:202-207`).
> 3. `ValidationPolicy = ValidateNone` skips **every** predicate, not only the static ones (`:705`).

**Behaviour** — fix the co-firing bullets:

> - a nonexistent input ⇒ `BadInputsUTxO` **and** `ValueNotConservedUTxO` — but **not** for a nonexistent *collateral* input from Alonzo on, which `validateBadInputsUTxO` covers (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:549`) yet which contributes nothing to `consumed`;
> - a fee one lovelace short ⇒ `FeeTooSmallUTxO` **and** `ValueNotConservedUTxO`, unless the outputs were adjusted to match;
> - an output below the minimum ⇒ `OutputTooSmallUTxO`; the "and, if the shortfall was taken from the fee, `FeeTooSmallUTxO`" reading is wrong — taking value *from* an output and giving it to the fee **raises** the fee and cannot trigger `FeeTooSmallUTxO`. State the construction explicitly if the pair is wanted: reduce the output and leave the fee unchanged, so conservation breaks instead.
> - a collateral input missing from the UTxO ⇒ `BadInputsUTxO`, `NoCollateralInputs` **and** `InsufficientCollateral` (RUL-34), **provided the transaction carries redeemers** — the whole collateral block is gated on a non-empty redeemer map (`Alonzo/Rules/Utxo.hs:313`, RUL-29);
> - a `RegDRepTxCert` with a wrong deposit ⇒ `ConwayDRepIncorrectDeposit` **and** `ValueNotConservedUTxO`. This pair is reachable: the GOVCERT failure does not abort, because `runClause (SubTrans …)` accumulates and continues, so UTXOW and UTXO still run and `conwayDRepDepositsTxCerts` still charges `ppDRepDeposit` regardless of what the certificate declared (RUL-21).

**Behaviour** — add the ordering parity, which the finding states too simply:

> The accumulator is built in reverse execution order *within one rule*, and each `SubTrans` hop re-reverses (`:721` prepends each sub-failure individually). So "newest first" is only true at depth 0; at depth two or more, with a self-recursive rule such as CERTS, the reported order is neither execution order nor its reverse, and must be derived per shape.

**Severity / Deviation** →

> **Severity**: INTEROP (unchanged).
> **Deviation**: CLIENT-CONTRACT — nothing about consensus forces this ordering; the obligation is that `ApplyTxError` is CBOR-serialised to node-to-client clients and compared by conformance harnesses. MUST-INHERIT overstates it.

**Existing golden data** →

> `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:322-327` and `:379-405`. Both cited ranges in the catalogue truncate before the closing bracket of the assertion list.

**Test vector** — the four-failure list is correct and verified; annotate it:

> Verified against Shelley's `utxoInductive` execution order — `validateTimeToLive` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:374`), `validateInputSetEmptyUTxO` (`:377`), `validateFeeTooSmallUTxO` (`:380`), `validateBadInputsUTxO` (`:383`, which produces nothing for an empty input set), `validateValueNotConservedUTxO` (`:394`) — reversed by the accumulator to `[ValueNotConservedUTxO, FeeTooSmallUTxO, InputSetEmptyUTxO, ExpiredUTxO]`.

### RUL-84

**Behaviour** — replace the parenthetical, which is wrong for two eras:

> So *every* boundary in sections A, K, L and M is **unreachable** for a transaction whose `IsValid` flag is `False`. The exception noted in the catalogue — "(except RUL-01 pre-Conway)" — is wrong for Alonzo and Babbage and vacuous before them. Shelley, Allegra and Mary have no `IsValid` flag at all, so nothing is skipped there; from **Alonzo** the withdrawal check of RUL-01 **is** skipped, because `Alonzo/Rules/Ledger.hs:122-133` wraps both `testIncompleteAndMissingWithdrawals` and the DELEGS call in `if tx ^. isPhase2ValidTxL == Phase2Valid`, and Babbage reuses that transition verbatim (the instance is constrained `AtMostEra "Babbage" era`, `Alonzo/Rules/Ledger.hs:155`).

**Behaviour** — append the Dijkstra asymmetry:

> Dijkstra differs in shape: SUBLEDGERS runs **outside** the phase-2 guard (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:401-414`), receiving `isPhase2ValidTxL` in its environment and applying it internally — SUBLEDGER guards its own treasury/SUBENTITIES/SUBGOV block at `.../Rules/SubLedger.hs:261`, and SUBUTXO guards only the UTxO update at `.../Rules/SubUtxo.hs:258-265`.

**Existing golden data** →

> `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxosSpec.hs` exercises phase-2-invalid transactions (`submitPhase2Invalid_` at `:477`, `:485`, `:518`), and `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/BbodySpec.hs:195-238` is the closest structural coverage. **No test asserts that a phase-2-invalid transaction's certificates, withdrawals, proposals or treasury declaration go unvalidated** — the whole point of this finding is uncovered.

### RUL-85

**Behaviour** — replace the Dijkstra sentence, which is wrong on both constructors:

> Dijkstra's static sets **differ between levels**, and neither matches the catalogue's sentence. Top-level UTXO adds `PtrPresentInCollateralReturn` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:445`, via `failOnJustStatic`) and drops `WrongNetworkWithdrawal`, which moves to ENTITIES and is **non-static** there (`.../Rules/Entities.hs:284`, `runTest`). SUBUTXO adds `BabbageOutputTooSmallUTxO` as static (`runTestOnSignal`, `.../Rules/SubUtxo.hs:252`) — a predicate that is **non**-static at top level (`runTest`, `Rules/Utxo.hs:427`) — never runs `PtrPresentInCollateralReturn` at all (`SubUtxo.hs:331` is `error "Impossible"`), and makes `InputSetEmptyUTxO` **non**-static (`runTest`, `:243`) where the top level makes it static (`Rules/Utxo.hs:383`).

**Behaviour** — append the missing static member:

> Plutus evaluation is itself static: `when2Phase = labeled $ lblStatic NE.:| [lbl2Phase]` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:417-418`), so `ValidationTagMismatch` and all script execution are skipped on mempool re-application. The catalogue's static set omits this, and it is the largest member of the set by far.

**Evidence** — append:

> `libs/cardano-ledger-core/src/Cardano/Ledger/Rules/ValidationMode.hs:103-104` (`runTestOnSignal = validateTransLabeled injectFailure $ lblStatic NE.:| []`) and `:106-109` (`failOnJustStatic`); `eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs:313-323` for the actual re-application policy, `ValidateSuchThat (notElem lblStatic)` at `:318`; `eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:97-108`, which applies that policy only when the validated slot equals the ledger slot. Also `libs/small-steps/src/Control/State/Transition/Extended.hs:705`: `ValidateNone` skips **every** predicate, not only static ones.

**Deviation** →

> CLIENT-CONTRACT — MECHANISM-FREE contradicts the finding's own test vector and its "a conformance harness will see it" trap paragraph. The block verdict is fixed either way, but the mempool verdict and the reported `ApplyTxError` are not, and both are observable to clients over node-to-client.

### RUL-86

**Behaviour** — replace *"Shelley through Babbage do the same via DELEGS."*:

> Shelley through Babbage run DELEGS **first** but still hand UTXOW the original `certState` binding taken from the judgment context — `Shelley/Rules/Ledger.hs:339-353` (DELEGS at `:339-345` with the drained state, UTXOW at `:347-353` with `UtxoEnv slot pp certState`) and `Alonzo/Rules/Ledger.hs:122-141` (`Shelley.UtxoEnv @era slot pp certState` at `:138`). The ordering is not what achieves it; the choice of variable is. Conway states the intent explicitly in a comment at `Conway/Rules/Ledger.hs:447-451`.

**Behaviour** — append the Dijkstra shape:

> Dijkstra passes **three** things: the post-sub-ledger `PState`, the original `CertState`, and the original UTxO —
>
> ```haskell
> -- eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:471-482
> utxoStateFinal <- trans @(EraRule "UTXOW" era) $ TRC
>   ( UtxoEnv slot pp (certStateAfterSubLedgers ^. certPStateL) (lsCertState ledgerState) originalUtxo
>   , utxoStateBeforeUtxow, stAnnTx )
> ```

**Test vector** — scope it:

> The vector is Shelley-through-Conway only. It does not apply to Dijkstra, where `dijkstraConsumed pp = getConsumedValue pp (const Nothing)` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:76`) makes the deposit-refund term identically zero (RUL-77) — refunds come from the certificates instead. For Dijkstra, restate the vector on the witness-resolution half: a transaction that deregisters a stake credential and relies on `validateNeededWitnesses` resolving that credential's key hash.

---

## Refutations

### RUL-50 — REFUTED: the gate is `natVersion @4`, not `@5`

`eras/shelley/impl/src/Cardano/Ledger/Shelley/SoftForks.hs` is fourteen lines long in total.
The whole module is:

```haskell
module Cardano.Ledger.Shelley.SoftForks (
  restrictPoolMetadataHash,
) where

import Cardano.Ledger.BaseTypes (ProtVer (..), natVersion)

restrictPoolMetadataHash ::
  ProtVer ->
  Bool
restrictPoolMetadataHash pv = pv > ProtVer (natVersion @4) 0
```

The equation is **line 14**. `ProtVer`'s `Ord` is derived field-order lexicographic —
`data ProtVer = ProtVer {pvMajor :: !Version, pvMinor :: !Word32} deriving (Show, Eq, Generic, Ord, NFData)`
(`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:212-213`) — so `(5,0) > (4,0)` is
**True**.

Four consequences, each contradicting the finding:

1. **Citation wrong.** `SoftForks.hs:9-12` is cited; line 9 is the `import`. The correct range
   is `:11-14`.
2. **The boundary is wrong.** "off at exactly `(5,0)` and on at `(5,1)`" is false — the check is
   **ON** at `(5,0)`. The real boundary is `(4,0)`: off at `(4,0)` and below, on at `(4,1)` and
   at every version from `(5,0)` upward.
3. **Applies-to wrong.** "POOL, Alonzo (pv 5, minor > 0) → Dijkstra" should read
   **"POOL, Mary (pv 4, minor >= 1) → Dijkstra"**.
4. **The trap is inverted.** "gating on `pvMajor >= 5`, which turns the check on one minor
   version early" is backwards: `pvMajor >= 5` turns it on one minor version **late**, and
   false-accepts a 33-byte pool metadata hash at protocol version `(5,0)`.

The consumer is unchanged and correct: `when (SoftForks.restrictPoolMetadataHash pv) $ forM_ sppMetadata $ \pmd -> let s = sizeofByteArray $ pmHash pmd in s <= fromIntegral (hashSize ([] @HASH)) ?! injectFailure (PoolMedataHashTooBig sppId s)`
(`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:245-250`), and the 32-byte bound
is right (`type HASH = Blake2b_256`, `libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:119`).

The existing test cannot catch this: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:89`
gates on `pvMajor pv < natVersion @5`, which cannot distinguish `@4` from `@5`, because ImpTest
always sets minor 0 (`eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/ImpTest.hs:646`, `:732`).

**Severity**: VALIDITY → **CONSENSUS-CRITICAL**. Implementing the catalogue as written
false-accepts a transaction the network rejects at pv `(5,0)`.

**Replacement test vector**:

> - Accepted at any protocol version: metadata hash of exactly 32 bytes.
> - Accepted at `(4,0)` and below: 33 bytes, or 1 000 bytes — the check does not run.
> - **Rejected at `(4,1)`** (smallest version at which it runs): 33 bytes → `PoolMedataHashTooBig kh 33`. This is the discriminating row; a `pvMajor >= 5` port accepts here.
> - **Rejected at `(5,0)`**: 33 bytes. A port that reads the catalogue's "off at exactly (5,0)" accepts here.
> - Accepted: `sppMetadata = SNothing` at any size (vacuous).

### RUL-75 — REFUTED: `legacyMode` is not batch-wide

`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:119-153`:

```haskell
mkDijkstraStAnnTopTx ei sysStart pp utxo stAnnTxCache tx =
  let
    txBody = tx ^. bodyTxL                              -- :121
    scriptsNeeded  = getScriptsNeeded  utxo txBody      -- :123   top-level body only
    scriptsProvided = getScriptsProvided utxo tx        -- :124   batch-wide (recursive)
    (newStAnnTxCache, plutusScriptsUsed) =
      resolveNeededPlutusScriptsWithPurpose protVer scriptsProvided scriptsNeeded stAnnTxCache
    ...
    languagesUsed =
      Set.fromList [plutusLanguage spr | (_, SupportedPlutusRunnable spr) <- plutusScriptsUsed]
   in DijkstraStAnnTopTx
        { ...
        , dsattPlutusLegacyMode = not $ Set.null $ Set.filter (<= PlutusV3) languagesUsed   -- :153
```

Three links break the claim that `languagesUsed` "spans the top-level transaction **and every
sub-transaction**":

1. **`resolveNeededPlutusScriptsWithPurpose` enumerates *needed*, not *provided*.**
   `neededPlutusScriptsWithPurpose = [ (sp, s) | (sp, sh) <- unAlonzoScriptsNeeded scriptsNeeded, Just s <- [lookupPlutusScriptRunnable sh] ]`
   (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:446-450`). The batch-wide
   `scriptsProvided` only supplies the *bodies*; the *set* is fixed by `scriptsNeeded`.
2. **`getScriptsNeeded` does not recurse.**
   `getDijkstraScriptsNeeded utxo txb = getConwayScriptsNeeded utxo txb <> guardingScriptsNeeded`
   (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:190-197`), both terms reading the
   *same* body. Bounded search: `grep -n "subTransactions" eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs`
   → no matches. Contrast `getDijkstraScriptsProvided` (`Dijkstra/UTxO.hs:174-185`), which *is*
   recursive — and the in-source comment at `Dijkstra.hs:127-128` scopes that recursion to the
   **cache**: "We do not need to fold over sub-transactions in order to get updated cache, since
   `getScriptsProvided` is recursive and will collect all scripts from sub-transactions".
3. **Sub-transaction languages land in a different field that no consumer of legacy mode reads.**
   `dsastPlutusLanguagesUsed = Set.fromList [plutusLanguage spr | …]` is computed per
   sub-transaction from *its* `scriptsNeeded` (`Dijkstra.hs:178-180`, `:198-199`). Complete
   consumer set (`grep -rn "dsattPlutusLegacyMode\|plutusLegacyModeStAnnTxG\|dsastPlutusLanguagesUsed"`
   over `eras/` and `libs/`): set at `Dijkstra.hs:153`; read at `Dijkstra/UTxO.hs:267`; consumed
   at `Dijkstra/Rules/Utxo.hs:416` and `Dijkstra/Rules/Entities.hs:277`. `dsastPlutusLanguagesUsed`
   is never folded in — outside the conformance `deepseq`/`toExpr` plumbing it has no reader.

So the finding's own "naive-implementation trap" — *"keying legacy mode off … the top-level
transaction alone"* — is **exactly what the ledger does**, and the vector row
*"`languagesUsed = {PlutusV1}` from the sub-transaction only ⇒ legacy mode **on**"* is backwards.

**Replacement Behaviour**:

> `dsattPlutusLegacyMode = not $ Set.null $ Set.filter (<= PlutusV3) languagesUsed`, where
> `languagesUsed` is the set of languages of the Plutus scripts **needed by the top-level
> transaction** (`Dijkstra.hs:123`, `:146-147`), resolved against the scripts **provided by the
> whole batch** (`:124`, recursive). A sub-transaction's own needed scripts are recorded in
> `dsastPlutusLanguagesUsed` (`:198-199`) and never influence legacy mode. A batch whose
> top-level transaction needs no Plutus script is **not** in legacy mode, however many PlutusV3
> scripts its sub-transactions run. A script *provided* by a sub-transaction but *needed* by the
> top-level transaction does count.

**Replacement test vector**:

> - Top-level needs no script, sub-transaction needs a PlutusV3 script ⇒ legacy mode **off**. This is the discriminating row; the catalogue says "on".
> - Top-level needs a PlutusV3 script ⇒ legacy mode **on**, whatever the sub-transactions do.
> - Top-level needs a script whose body is supplied as a reference script reachable only through a sub-transaction's outputs ⇒ legacy mode **on** (`scriptsProvided` is batch-wide).
> - No Plutus anywhere ⇒ legacy mode **off**.

**Reachability of the non-legacy branch** — the finding's argument is too strong.
`eraMaxLanguage @DijkstraEra = PlutusV3` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:469`)
is consulted by no decoder and no predicate. A PlutusV4 script cannot appear in a witness set
(there is no key 8, `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:649`) but it **can**
appear as a reference script (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:742`;
`Dijkstra/Scripts.hs:476` returns `DijkstraPlutusV4` where Conway calls `eraUnsupportedLanguage`).
So the non-legacy branch is reachable for a batch needing only a PlutusV4 reference script, not
merely for script-free batches.

---

## Severity and deviation re-grades

| id | current | proposed | reason |
|---|---|---|---|
| RUL-08 | VALIDITY / MUST-INHERIT | **INTEROP / MUST-INHERIT** | Both a decode-time check and the rule reject the transaction, and therefore any block containing it. No verdict differs; only the reported reason does. |
| RUL-09 | CONSENSUS-CRITICAL / MUST-INHERIT | **COSMETIC / MECHANISM-FREE** | The predicate cannot fire; every reachable input gives "accept", so Bean may omit it. It must not implement a finite horizon. |
| RUL-27 | VALIDITY | **CONSENSUS-CRITICAL** | A `UtxoFailure` invalidates the transaction and therefore any block carrying it. |
| RUL-28 | VALIDITY | **CONSENSUS-CRITICAL** | Same. |
| RUL-33 | VALIDITY / MUST-INHERIT | **CONSENSUS-CRITICAL / MUST-INHERIT + REPORT-UPSTREAM** | `failureUnless (numColl <= maxColl)` rejects; the Alonzo omission is a regression with a named commit (`546b83dd5`). |
| RUL-34 | VALIDITY / MUST-INHERIT | **CONSENSUS-CRITICAL / MUST-INHERIT** for `ScriptsNotPaidUTxO`; **INTEROP / CLIENT-CONTRACT** for `NoCollateralInputs` | Resolved-vs-declared never flips a verdict — `BadInputsUTxO` rejects anyway; only the failure list differs. The script-address half does decide acceptance. |
| RUL-35 | VALIDITY | **CONSENSUS-CRITICAL** | The finding's own "Consequence if wrong" is "accepts a transaction the network rejects". |
| RUL-36 | VALIDITY | **CONSENSUS-CRITICAL** | Runs under `ValidateAll` in block validation; `failOnJustStatic` only removes it from mempool re-application. |
| RUL-50 | VALIDITY | **CONSENSUS-CRITICAL** | Implementing the catalogue as written false-accepts at pv `(5,0)`. |
| RUL-57 | VALIDITY | **CONSENSUS-CRITICAL** | Decides certificate and hence transaction validity, exactly like RUL-52…56. |
| RUL-68 | — / MUST-INHERIT | short-circuit clause **MECHANISM-FREE**; the rest MUST-INHERIT | Omitting `r == minBound` is bit-identical, because `%?` returns 0 on a zero denominator and `0 >= 0`. |
| RUL-71 | — / MUST-INHERIT | `ensTreasury .~ Coin 0` clause **MECHANISM-FREE** unless `EnactState` is serialised or hashed | `applyEnactedWithdrawals` overwrites it at `Conway/Rules/Epoch.hs:245`. |
| RUL-83 | INTEROP / MUST-INHERIT | **INTEROP / CLIENT-CONTRACT** | Nothing about consensus forces the failure order; `ApplyTxError` over node-to-client does. |
| RUL-85 | INTEROP / MECHANISM-FREE | **INTEROP / CLIENT-CONTRACT** | The finding's own vector and trap paragraph say a conformance harness sees the difference — that is not mechanism-free. |

**Systemic grading problem.** The file offers no legend, and the RUL-58/62/64/65
(CONSENSUS-CRITICAL) versus RUL-59/60/61/63/66 (VALIDITY) split is not derivable from the
findings — every one of them decides whether a whole transaction is valid in a block. The
apparent working convention is "false-accept ⇒ CONSENSUS-CRITICAL, false-reject ⇒ VALIDITY",
which is not what the labels say. Either add a definition to the header or re-grade the GOV
block uniformly.

---

## Vectors that do not discriminate

Each entry says what the existing vector fails to separate, and gives a concrete replacement
with real numbers. Full replacement text is in the per-finding Corrections above; this section
is the index.

1. **RUL-44 — arithmetic wrong; the vector demonstrates the bug it warns against.**
   `432_000 × 300 = 129_600_000` is the first slot of epoch **300**, not 301. Correct:
   first slot of epoch 301 = `432_000 × 301 = 130_032_000`; `tooLate = 129_902_400`;
   largest accepted `129_902_399`; smallest rejected `129_902_400`. An implementation with the
   named bug ("computing `tooLate` from the current epoch's first slot") reproduces the
   catalogue's expected values exactly.

2. **RUL-14 — the "single-rounding trap" row gives `177_397` under both readings.**
   Replace with two rows at `refScriptsSize = 51_201` (ref-script term `floor(844_821.6) = 844_821`),
   ledger size 500, `txFeePerByte = 44`, `txFeeFixed = 155_381`:
   `exUnits = (mem 1, steps 0)` → `minFee = 1_022_203`; a floor-at-the-end implementation gives
   `1_022_202` and **accepts one lovelace short**.
   `exUnits = (mem 8, steps 0)` → `minFee = 1_022_203`; a ceiling-at-the-end implementation gives
   `1_022_204` and **rejects the true minimum**.

3. **RUL-16 — no row separates per-tier flooring from the ledger.** Conway's first four tier
   contributions (`384_000`, `460_800`, `552_960`, `663_552`) are integers, so the trap is
   invisible below size 128 002. Add: size `128_001` → both give `2_857_611` (agrees);
   size `128_002` → ledger `2_857_649`, per-tier floor `2_857_648` (**smallest observable
   divergence**); size `204_800` → ledger `6_335_648`, per-tier floor `6_335_646`. Swept over all
   204 801 legal sizes: 61 442 diverge.

4. **RUL-15 — no row catches the `double` trap the finding names.** Add
   `exUnits = (mem 0, steps 110_000_000)`: exact `11 × 721 = 7931`, ledger `ceiling = 7931`;
   `double` computes `110000000 * (721.0/1e7) = 7931.000000000001` → `7932`, one lovelace high.
   The `(1,1)` and `(1_000_000, 500_000_000)` rows agree under `double`.

5. **RUL-09 — the reject row does not exist.** `invalidHereafter = s + H + 1` is **accepted**.
   Replace with `invalidHereafter = SJust (SlotNo (s + 10_000_000_000))`, accepted, which is the
   row that catches an implementation consulting the un-extended `EpochInfo`.

6. **RUL-68 — "3 yes, 1 abstain, 1 no ⇒ 3/4" is arithmetically right but non-discriminating.**
   At threshold 3/5 a wrong implementation gets `3/5` and `3/5 >= 3/5` accepts too. Use
   threshold **7/10**: correct `3/4 = 0.75 >= 0.7` accepts; leaving abstainers in the denominator
   gives `3/5 = 0.6 < 0.7` and rejects.

7. **RUL-74 — none of the five rows discriminates at threshold 1/2.** Use:
   expired `d₂` at threshold **7/10** (correct `50/50 = 1` accepts; counting expired DReps gives
   `50/80 = 0.625` and rejects); `d₁` votes **no** with unregistered `d₂` voting yes at threshold
   **1/4** (correct `0/50 = 0` rejects; counting the unregistered vote gives `30/80 = 0.375` and
   accepts). Add a `DRepAlwaysNoConfidence` row — the headline claim currently has none:
   `{d₁ ↦ 50, DRepAlwaysNoConfidence ↦ 50}`, `d₁` yes, threshold 6/10 → `ParameterChange`
   `50/100 = 0.5 < 0.6` not accepted; `NoConfidence` `100/100 = 1 >= 0.6` accepted.

8. **RUL-73 — all three rows are vacuous without a precondition.** Pin that the
   `ParameterChange` modifies a `SecurityGroup` parameter and that `pvtPPSecurityGroup = 1/2`;
   otherwise `votingStakePoolThreshold` returns `NoVotingAllowed → SJust minBound` and the SPO
   body accepts regardless of the ratio. The ratios themselves (`2/5`, `4/7`) are correct.

9. **RUL-69 — the vector discriminates, but the cited golden data cannot.**
   `CommitteeRatifySpec.hs:287-294` draws current epochs from `choose (100,1000)` and non-expired
   expiries from `choose (1000, maxBound)`, so `currentEpoch == expiry` has probability about
   `1/901 × 2^-64`; `DRepRatifySpec.hs:112-157` uses `(9,10)`, `(10,5)`, `(3,5)`, all agreeing
   under both `>` and `>=`. Add `ppCommitteeMinSize = 0` and "both members registered and
   unresigned" as explicit preconditions, or `accumVotes` drops them for a different reason.

10. **RUL-33 — the duplicate-`TxIn` row is unreachable in the eras where the predicate runs.**
    From decoder version 9 a repeated `TxIn` in the collateral set is a deserialisation failure.
    Keep it only as a pv 7–8 row, and add the `Word16` typing row (`maxCollateralInputs = 3`,
    3 distinct accepted, 4 distinct rejected) as the primary discriminator.

11. **RUL-30 — the first row does not discriminate.** `200_000 × 150 / 100 = 300_000` exactly,
    so floor and ceiling agree. The `fee = 1` row (`ceil(1.5) = 2`; Java integer division gives 1
    and accepts) is the load-bearing one; label the first as a regression anchor.

12. **RUL-32 — pins no fee or collateral percentage**, so the "Accepted" row does not exclude a
    co-firing `InsufficientCollateral`. Add `collateralPercentage = 150`, `fee = 200_000`.

13. **RUL-03 — never exercises the `originalBytesSize` trap it names.** Add a reference script
    stored with a non-canonical CBOR encoding, so that re-serialising measures fewer bytes.

14. **RUL-24 — sound and discriminating, but misses the non-obvious ordering.** Add: a
    multi-asset output with no datum hash (38 words, `1_310_316`) costs **less** than an ada-only
    output with a datum hash (39 words, `1_344_798`).

15. **RUL-81 — the reject row sits two above the bound.** Add the smallest rejected total:
    top-level 102 400 plus a sub-transaction referencing a 102 401-byte script ⇒ 204 801.

16. **RUL-62 — never pins the live `pp` version, and the `(12,0)` row reuses the `(11,1)`
    payload.** Split into an ancestry-branch vector and a live-version-branch vector; see the
    RUL-62 correction.

17. **RUL-66 — the `NewConstitution` accept row is not constructible** (that constructor has no
    policy field). Replace with `HardForkInitiation SNothing (ProtVer 11 0)`.

18. **RUL-82 — `857_690` is unexplained.** Add `ppCoinsPerUTxOByte = 4_310` and an ada-only
    enterprise output with a 39-byte decode span.

19. **RUL-51 — the first row violates a state-machine invariant.** Relabel it a function-level
    vector driven against `computeDRepExpiry` directly; `numDormantEpochs <= currentEpoch` is
    invariant through the STS.

20. **RUL-54 — the two-failure ordering row holds only for a single-certificate transaction.**
    Add that precondition, or the reported order flips with the certificate index.

---

## Gaps

Findings that should exist and do not. Ordered as they should become `RUL-87` onward. Every one
is cited and would change what a reimplementer builds.

**RUL-87 (G-1). The entire MEMPOOL rule is missing from the catalogue.**
Conway (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Mempool.hs`) and Dijkstra
(`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Mempool.hs`) have a rule *above* LEDGER,
used by `internalApplyTxWithValidation = defaultApplyTxWithValidation @"MEMPOOL"`
(`Conway.hs:57`, `Dijkstra.hs:86`). Boundary:
`notAllSpent = any (\`Map.member\` utxo) inputs; notAllSpent ?! ConwayMempoolFailure "All inputs are spent. Transaction has probably already been included"`
(`Mempool.hs:118-123`). Note `any` over an **empty** input set is `False`, so a zero-input
transaction submitted to the mempool yields **only** that failure — `whenFailureFreeDefault
ledgerState` at `:126` means LEDGER never runs, so `InputSetEmptyUTxO` is never produced.
Dijkstra's payload-free `AllInputsAreSpent` (`Mempool.hs:203`) replaces the Conway string.
Severity: CONSENSUS-CRITICAL for the mempool contract (INTEROP for blocks).

**RUL-88 (G-2). Conway's mempool failure payload is Haskell `show` output.**
`ConwayMempoolFailure . addPrefix . T.pack . show . NE.toList`
(`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Mempool.hs:133-140`) — the only place in the
ledger where a derived `Show` instance reaches the wire. Byte-matching an `ApplyTxError` here
means reproducing GHC's `Show` for `[Voter]`. Severity: INTEROP.

**RUL-89 (G-3). PPUP's `PPUpdateWrongEpoch` uses 2 × `stabilityWindow`**, not the 1× of RUL-44's
MIR deadline: `pointOfNoReturn = firstSlotNextEpoch *- Duration (2 * stabilityWindow)`
(`libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:113`), consumed at
`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:180-195` with a strict `slot < tooLate`
and then an **exact** `curEpochNo == targetEpochNo` (`:182-183`) or
`succ curEpochNo == targetEpochNo` (`:194-195`). Severity: CONSENSUS-CRITICAL, Shelley→Babbage.

**RUL-90 (G-4). PPUP's other two predicates have unobvious shapes.**
`NonGenesisUpdatePPUP` is `Map.isSubmapOfBy (\_ _ -> True) pup genDelegs` (`Ppup.hs:163-168`) —
a **subset** test, not equality; the empty map passes. `PVCannotFollowPPUP` reports only the
**first** offender (`F.find`, `:170-175`), and an `SNothing` protocol version is legal.
Severity: CONSENSUS-CRITICAL.

**RUL-91 (G-5). `votedFuturePParams` silently discards a ratified update.**
`guard $ maxTxSize + maxBHSize < maxBBSize` (`Ppup.hs:214-239`) — strict `<`, no predicate
failure, and the source comment calls the check incorrect. Quorum is `>=`, and consensus
requires **exactly one** distinct `PParamsUpdate` reaching it. Severity: CONSENSUS-CRITICAL.

**RUL-92 (G-6). NEWPP's `updatePpup` is all-or-nothing.** One illegal future proposal discards
**every** future proposal (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Newpp.hs:106-110`),
silently — `NEWPP` and `UPEC` both have `PredicateFailure = Void`. Severity: CONSENSUS-CRITICAL.

**RUL-93 (G-7). The epoch-boundary MIR rule is a second, different check.**
`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Mir.hs:116-152`: the pots are checked *after*
`Map.intersection` with the current accounts (so payouts to credentials deregistered since the
certificate are dropped from both the sum and the payout); the two pots are checked
**independently**, so an over-draw on treasury cancels the reserves payout too; and either branch
clears `dsIRewards`. `PredicateFailure (MIR era) = Void` (`:79`). RUL-45 catalogues only the
certificate-time check. Severity: CONSENSUS-CRITICAL.

**RUL-94 (G-8). `VRFKeyHashAlreadyRegistered` — settles the catalogue's own UNVERIFIED row, and
adds a counter asymmetry it misses.** `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:262-306`,
gate `hardforkConwayDisallowDuplicatedVRFKeys pv` = `pvMajor pv > natVersion @10`. Because `||`
binds tighter than `?!`, the re-registration clause reads
`(sppVrf == stakePoolState ^. spsVrfL || Map.notMember sppVrf psVRFKeyHashes) ?! injectFailure (VRFKeyHashAlreadyRegistered sppId sppVrf)`
(`:279-282`) — a pool may keep its own VRF, or take one nobody holds. The asymmetry: the hard
fork seeds an occurrence **count** (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/HardFork.hs:121-125`)
and POOLREAP **decrements** it (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs:235-237`),
but POOL always inserts the literal `knownNonZeroBounded @1` (`Pool.hs:269`, `:289`, `:292`). A
pre-fork duplicate pair can therefore be reduced to two live pools sharing one VRF at pv 11.
Severity: CONSENSUS-CRITICAL.

**RUL-95 (G-9). POOLREAP retires on `v == e`, not `v <= e`.**
`retired = Set.fromDistinctAscList [k | (k, v) <- Map.toAscList (psRetiring ps), v == e]`
(`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs:172`). A stale entry with
`v < e` is never reaped and its deposit never returned. Severity: CONSENSUS-CRITICAL.

**RUL-96 (G-10). Ten rules have `PredicateFailure = Void`** — `Tick`, `Snap`, `Rupd`, `Mir`,
`PoolReap`, `Upec`, `Newpp`, `Ratify`, `Enact`, `HardFork`. Every epoch-boundary defect is either
silently absorbed (G-5, G-6, G-7) or raised as an `AssertionViolation` **exception**
(`libs/small-steps/src/Control/State/Transition/Extended.hs:587-589`), never a predicate failure.
Severity: CONSENSUS-CRITICAL (it fixes what a reimplementation may and may not report).

**RUL-97 (G-11). Alonzo runs PPUP *after* script evaluation; Babbage runs it *before*.**
`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:210` then `:220-221`, versus
`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:179-187` with the explicit comment
"We intentionally run the PPUP rule before evaluating any Plutus scripts. We do not want to waste
computation running plutus scripts if the transaction will fail due to `PPUP`". Combined with
`whenFailureFree`, the same transaction yields two failures in Alonzo and one in Babbage.
Severity: INTEROP.

**RUL-98 (G-12). Plutus evaluation is `lblStatic`.**
`when2Phase = labeled $ lblStatic NE.:| [lbl2Phase]`
(`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:417-418`), so `ValidationTagMismatch`
and all script execution are skipped on mempool re-application. RUL-85's static set omits this,
and it is by far the largest member. Severity: INTEROP.

**RUL-99 (G-13). Shelley, Allegra and Mary UTXO have no static predicates at all** — every call
is `runTest` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:374-407`;
`eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:183-224`). The static set first
appears in Alonzo. Severity: INTEROP.

**RUL-100 (G-14). UTXO predicate-failure CBOR tags shift +1 at Conway and −1 again at Dijkstra**,
with a hole at Dijkstra tag 8 and two constructors deleted behind `error`
(`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:567-591`, `:610-611`). Examples:
`BadInputsUTxO` 0 → 1 → 1; `WrongNetwork` 8 → 7 → 7; `OutputTooSmallUTxO` 6 → 9 → removed;
`BabbageOutputTooSmallUTxO` → 21 in Conway (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxo.hs:347`).
Severity: INTEROP.

**RUL-101 (G-15). Dijkstra flips every `Mismatch` from group-spliced to nested while keeping the
tag.** Conway `Sum MaxTxSizeUTxO 3 !> ToGroup mm` (`Conway/Rules/Utxo.hs:329`) versus Dijkstra
`… 3 !> To mm` (`Dijkstra/Rules/Utxo.hs:537`); `swapMismatch` disappears with it. On the wire:
Conway `[3, 16385, 16384]`, Dijkstra `[3, [16385, 16384]]`. Severity: INTEROP.

**RUL-102 (G-16). `DijkstraLedgerPredFailure` reuses Conway tag 2 for a different rule**
(`ConwayCertsFailure` → `DijkstraEntitiesFailure`) and drops three Conway constructors:
`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:247-256` versus
`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:250-255`. Tag 2 decodes silently
into the wrong sub-rule's type. Severity: INTEROP.

**RUL-103 (G-17). Tag holes and a missing tag 0.** `ShelleyDelegPredFailure` has no 10;
`ShelleyPoolPredFailure` no 2; `AlonzoUtxowPredFailure` no 5; seven types have no tag 0.
`ShelleyLedgersPredFailure` encodes with **no tag and no array** (`Ledgers.hs:164`, `:172`) while
`ShelleyDelegsPredFailure` uses tag **1** for its single constructor (`Delegs.hs:157-176`).
Severity: INTEROP.

**RUL-104 (G-18). Dijkstra BBODY reuses Conway tag 5 for a different constructor with different
arity** — `HeaderProtVerTooHigh` (2 elements, `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:141`)
becomes `PerasCertValidationFailed` (3 elements,
`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Bbody.hs:118-119`). Severity: INTEROP.

**RUL-105 (G-19). `error "Impossible"` translations outside SUBUTXO.**
`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxow.hs:321-322` (MIR removed — safe only
because Conway drops `babbageUtxowMirTransition`, which Babbage does run at
`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:439`);
`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:201` (DELEGS removed); nineteen arms
across `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:356-386`. These are the
only points where an implementation choice is enforced by a crash rather than a rejection.
Severity: COSMETIC (for Bean) / REPORT-UPSTREAM.

**RUL-106 (G-20). `computeDRepExpiry` in GOVCERT has no finding.** RUL-51's "Applies to" cites
RUL-57 for "GOVCERT DRep expiry", but RUL-57 is about committee hot-key authorisation — a
dangling cross-reference. The consumer at
`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:303-306` (and
`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:294`, `:334`) is uncovered.
Severity: CONSENSUS-CRITICAL.

**RUL-107 (G-21). Stake-key deposits are counted per certificate with no deduplication.**
`numKeys = getSum @Int $ foldMap' (\x -> if isRegStakeTxCert x then 1 else 0) certs`
(`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:624`) — the exact opposite of the pool
rule in RUL-20, and charged even for certificates DELEG will reject (mirroring RUL-21's DRep
note). Neither RUL-19 nor RUL-20 states it. Severity: CONSENSUS-CRITICAL.

**RUL-108 (G-22). `ExUnits` gained a version-branched decoder at Dijkstra.**
`decCBOR = ifDecoderVersionAtLeast (natVersion @12) decodeExUnits $ …`
(`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:208-210`). Severity: INTEROP.

**RUL-109 (G-23). The RATIFY committee electorate is the running `EnactState`.**
`members = foldMap' committeeMembers (rs ^. rsEnactStateL . ensCommitteeL)`
(`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:134`) — not the epoch's committee.
A committee update enacted earlier in the same signal changes the electorate for every action
processed after it. Severity: CONSENSUS-CRITICAL.

**RUL-110 (G-24). `pv` in the SPO ratio is `ensProtVerL` from the running `EnactState`**
(`Ratify.hs:175`), overwritten by ENACT on a hard fork
(`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:93-96`). Since
`actionPriority HardForkInitiation = 3 < ParameterChange = 4`
(`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:534-544`), a hard fork out of
pv 9 flips the SPO non-voter default mid-recursion, within one epoch boundary.
Severity: CONSENSUS-CRITICAL.

**RUL-111 (G-25). Four summary-table rows attribute claims to evidence blocks that do not
contain them** — coverage inflation, not a code error. (a) `rsDelayed`/`delayingAction`, marked
"established (table quoted) | RUL-71 evidence" — RUL-71's evidence quotes only
`Ratify.hs:353-360`, no table. (b) `MissingRequiredDatums` / `NotAllowedSupplementalDatums` /
`UnspendableUTxONoDatumHash`, "the three-way partition is quoted in RUL-43's evidence" — RUL-43
quotes only `redeemersNeeded`. (c) `WrongNetworkPOOL`, "RUL-50 evidence" — not mentioned there.
(d) `TreasuryWithdrawalsNetworkIdMismatch` / `ProposalProcedureNetworkIdMismatch`, "RUL-58
evidence" — not mentioned there. Fix by writing the missing evidence or by demoting the rows.

**RUL-112 (G-26). The Count section contradicts its own tables.** Six table rows carry an
UNVERIFIED verdict (file lines 3309, 3342, 3377, 3379, 3415, 3416), not five; and three
in-finding UNVERIFIED markers exist (RUL-51 at 1876, RUL-60 at 2192, RUL-80 at 2986), not one.
All of RUL-51, RUL-60 and RUL-80 are settled by this review, as is `VRFKeyHashAlreadyRegistered`
(RUL-94 above).

**RUL-113 (G-27). Every one of the 86 `Verified` lines reads `NEW 2026-09-04, from the
rule-boundary pass`** — a provenance note, not the required
`<verdict> by review <date> — <clause>`. No finding carried an independent verification verdict.

---

## Settled UNVERIFIED items

The catalogue carried six UNVERIFIED table rows and three in-finding UNVERIFIED markers. Five are
now settled; three remain open and belong to other files.

| Item | Where it was flagged | What settled it |
|---|---|---|
| **RUL-09** — the `OutsideForecast` boundary (settled as a **refuted sub-claim**, not merely doubted) | Not flagged by the catalogue; found by this review | `unsafeLinearExtendEpochInfo`'s Haddock ("extend an 'EpochInfo' **to infinity**", `cardano-slotting-0.2.1.0/src/Cardano/Slotting/EpochInfo/Extend.hs:16-18`) and its `goTime` (`:54-66`), whose `sn > basisSlot` branch only ever looks up `basisSlot` itself; `epochInfoSlotToUTCTime ei start sl = fromRelativeTime start <$> epochInfoSlotToRelativeTime ei sl` (`EpochInfo/API.hs:94-95`, `:114`). Corroborated by git history: the pv-5/6-only `allowOutsideForecastTTL` switch was removed in `3c602e12b` with the message that removing it "creates the same ledger state, proving the switch unnecessary". Corroborated again by a bounded search: `grep -rn --include='*.hs' 'OutsideForecast' .` returns 24 hits, **all** under `/src/` — zero test assertions. Derived independently twice, by two different routes. |
| **RUL-51** — provenance of `addEpochInterval` / `binOpEpochNo` | In-finding, catalogue line 1876 ("**UNVERIFIED** that this is byte-identical to the `cardano-base` revision pinned by `a8202cd7f3`") | The pinned package is `cardano-slotting-0.2.1.0` from **CHaP**, not Hackage. `cabal.project:36-38` pins `index-state: cardano-haskell-packages 2026-08-07T15:03:01Z`; no `cardano-ledger` cabal file bounds `cardano-slotting` above `>=0.2`; CHaP pins 0.2.1.0 to `IntersectMBO/cardano-base` rev `a02ed49194501620f03b2f868aabd5a48ebde937`, subdir `cardano-slotting` (`cardano-haskell-packages/_sources/cardano-slotting/0.2.1.0/meta.toml`). Read out of that git object directly, and independently re-fetched from `https://chap.intersectmbo.org/package/cardano-slotting-0.2.1.0.tar.gz`. The quote is **byte-identical** and the line numbers `136-141` were **right**; only the `/private/var/tmp/...` path was wrong. Version 0.2.0.0 has the same functions at `:135-140` with plain `fromIntegral`, so the conclusion is robust across both. |
| **RUL-60** — whether a negative `Coin` is decodable in a `TreasuryWithdrawals` map | In-finding, catalogue line 2192 ("whether the CBOR decoder … admits one is a decoder question … **UNVERIFIED** here") | It is **not** decodable. `instance FromCBOR Coin where fromCBOR = Coin . toInteger <$> Plain.decodeWord64` (`libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:108-113`), reached from `TreasuryWithdrawals` through the `Map AccountAddress Coin` decoder (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:879-881`, `:941`, `:959`). `decodeWord64` rejects CBOR major type 1, so every entry is in `[0, 2^64-1]` and `{a ↦ 5, b ↦ -5}` cannot reach the predicate. |
| **RUL-80** — whether the `bal == hi - 1` / `bal == hi` pair is asserted | In-finding, catalogue line 2986 ("whether the exact `bal == hi - 1` / `bal == hi` pair is asserted is **UNVERIFIED** — read the `AccountBalanceUpperBound` cases") | It **is**. `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/EntitiesSpec.hs:287-309` asserts all four boundary shapes, with `bal == hi - 1` accepted at `:305` and `bal == hi` rejected at `:306`. |
| **`VRFKeyHashAlreadyRegistered`** (POOL) | Summary table row, catalogue line 3342 ("**UNVERIFIED** — read `.../Rules/Pool.hs:265-295`; the re-registration arm's `sppVrf == stored \|\| notMember` disjunction needs its own vector") | Settled as **RUL-94 / G-8** above. Gate `pvMajor pv > natVersion @10`; `||` binds tighter than `?!`, so the re-registration arm reads `(sppVrf == stakePoolState ^. spsVrfL \|\| Map.notMember sppVrf psVRFKeyHashes) ?! …` (`Pool.hs:279-282`). The new finding also records the count/insert asymmetry between HARDFORK (`Conway/Rules/HardFork.hs:121-125`), POOLREAP (`PoolReap.hs:235-237`) and POOL (`Pool.hs:269`, `:289`, `:292`). |

**RUL-37 evidence upgrade** (not an UNVERIFIED item in the catalogue, but an evidence gap this
review closed). The claim "added as `Natural` with no saturation" was previously supported only
indirectly. It is now direct: `ExUnits` is `ExUnits' Natural` (`ExUnits.hs:104`) whose
`Semigroup` is derived `via InstantiatedAt Measure` (`:90-92`), which is
`instance Measure a => Prelude.Semigroup (InstantiatedAt Measure a) where (<>) = coerce $ plus @a`
(`measures:src/Data/Measure/Class.hs:196-198`), applied componentwise through
`gplus (l1 :*: r1) (l2 :*: r2) = gplus l1 l2 :*: gplus r1 r2` (`:261-263`), bottoming out in
`instance Measure Natural where … plus = (Prelude.+)` (`:98-100`) — unbounded. The fixed-width
instances instead use `checkedPlus`, which **throws** `DataMeasureClassOverflowException`
(`:130-163`, exception type at `:181`); `ExUnits` never takes that branch. This names the precise
Java hazard: a port holding execution units in `long` **wraps silently** where the ledger either
sums exactly or throws.

**Citation nit on that upgrade.** The componentwise `gplus` is at `measures:Data/Measure/Class.hs:261-263`.
`:216-218` is the `Measure (InstantiatedAt Generic a)` instance, not the `:*:` case; an earlier
draft cited `:216-218` for the componentwise behaviour. Cite **both** — `:216-218` for the
`via InstantiatedAt Generic` derivation of `Measure (ExUnits' a)`, `:261-263` for the
componentwise `plus`.

**Still open, and out of this file's scope.** Three of the six UNVERIFIED table rows are not
settled here because they belong to other catalogues:

| Item | Where it belongs | Smallest next check |
|---|---|---|
| `ValidationTagMismatch` (UTXOS) | `05-plutus-ledger-integration.md` | Read `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:201-221` together with the `whenFailureFree` suppression documented in RUL-83's correction — the two interact, and the interaction is the finding. |
| `DisallowedVoters` (GOV) | `04-conway-governance.md` | `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:452-532`; one vector per (voter role × action type) cell, with the pv-9 `def` reset of RUL-68's correction applied. |
| `InvalidPrevGovActionId` (GOV) | `04-conway-governance.md` | `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Proposals.hs`; the `Nothing` case of `proposalsAddAction` has several distinct causes and needs one vector each. |

The Dijkstra SUBENTITIES and SUBCERT/SUBDELEG/SUBGOVCERT/SUBPOOL rows (catalogue lines 3415-3416)
are partly addressed — SUBENTITIES' relocated network checks are covered by the RUL-28 correction
and its withdrawal validators by RUL-78 — but the two-lookup boundary
(`validateMissingOriginalAccountsInWithdrawals` versus `validateMissingAccountsInWithdrawals`,
`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubEntities.hs:257-294`) still has no
vector, and the SUBCERT family was not read in this pass either. Both remain open.

---

## Bucket counts

**24 CONFIRMED · 60 CORRECTED · 2 REFUTED · 0 UNVERIFIABLE = 86.**

- **CONFIRMED (24)**: RUL-01, 05, 10, 12, 22, 27, 29, 30, 35, 42, 43, 48, 49, 52, 55, 56, 58, 63,
  71, 72, 76, 77, 78, 79.
  (RUL-71 carries *additions* — the `not rsDelayed` conjunct and the `ensTreasury` qualification —
  but nothing it asserts is wrong, so it stays CONFIRMED and is **not** one of the 60.)
- **CORRECTED (60)**: RUL-02, 03, 04, 06, 07, 08, 09, 11, 13, 14, 15, 16, 17, 18, 19, 20, 21, 23,
  24, 25, 26, 28, 31, 32, 33, 34, 36, 37, 38, 39, 40, 41, 44, 45, 46, 47, 51, 53, 54, 57, 59, 60,
  61, 62, 64, 65, 66, 67, 68, 69, 70, 73, 74, 80, 81, 82, 83, 84, 85, 86.
  Each has a `### RUL-nn` block in **Corrections** above; there are exactly 60 such blocks.
- **REFUTED (2)**: RUL-50, RUL-75.
- **UNVERIFIABLE (0)**.

Proposed new findings: **RUL-87 … RUL-113** (27), listed in **Gaps** in the order they should be
assigned.

---

## Caveats that survive into the verdicts

1. **RUL-09's `Globals.epochInfo` assumption.** The refutation of RUL-09's boundary claim shows
   that `epochInfoSlotToUTCTime (unsafeLinearExtendEpochInfo slotNo ei) sysSt ifj` is `Right`
   *provided the underlying `EpochInfo` can translate `slotNo` itself and report its slot length*.
   That underlying value is consensus-supplied — `Globals.epochInfo :: EpochInfo (Either Text)`
   (`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:768-769`), built by
   `SL.mkShelleyGlobals genesis (hoistEpochInfo (left (Text.pack . show) . runExcept) epochInfo)`
   (`ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:211-213`),
   from the hard-fork combinator's bounded-horizon summary. That the current slot is always inside
   that horizon when a block or transaction is applied at it is a **consensus-side invariant I did
   not prove from source**. If it can fail, `OutsideForecast` becomes reachable — for the current
   slot, not for a future `invalidHereafter`. This hedge is in RUL-09's replacement Behaviour text
   and must stay there.
2. **Version resolution of `cardano-slotting`.** 0.2.1.0 was identified from the CHaP source index
   and this machine's nix store, and confirmed by fetching the CHaP tarball — not from a
   `cabal build` plan. The conclusion is robust because 0.2.0.0 and 0.2.1.0 differ only by a type
   application on `addEpochInterval`, and `Extend.hs` is byte-identical across both.
3. **`measures` version.** The `Measure` instances were read at 0.1.0.1 from this checkout's own
   `dist-newstyle`, and cross-checked against 0.1.0.0 and 0.1.0.2 elsewhere on disk — all
   byte-identical on both instances. The nix closure builds **0.1.0.3**, for which no source
   exists on this machine. `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:78`
   pins the actually-linked version's behaviour, so the risk is low, but the version gap is real.
4. **Scope of every "NONE" / "no test exists" claim.** All rest on
   `grep -rn --include='*.hs' '<Constructor>' .` from the repository root, which covers
   `eras/*/{impl,test-suite}`, `libs/` and `semantics/`. It does **not** cover the Agda conformance
   specification (a `source-repository-package`) or the CDDL and binary golden fixtures. Absence
   claims hold only within that scope.
5. **RUL-37's Dijkstra batch-ExUnits gap is UNVERIFIABLE from this tree.** That `totExUnits`
   covers the top-level transaction only, that SUBUTXO has no ExUnits check, and that the block
   bound folds over top-level transactions alone are all verified facts. Whether that is intended
   or an omission cannot be settled from the ledger source; the Dijkstra sub-transaction
   specification would settle it.
6. **Failure-ordering claims are derived, not observed.** The orderings stated in the RUL-54 and
   RUL-83 corrections follow from `runClause`'s prepend (`Extended.hs:708`) and the per-`SubTrans`
   re-reversal (`:721`). No ImpTest in the repository asserts a two-failure list from a single
   certificate, so the parity argument is unexercised by any test.
