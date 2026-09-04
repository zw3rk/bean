# 19 — Rule boundaries: the exact accept/reject edge of every STS predicate

Systematic boundary map for a from-scratch Java reimplementation (cardano-bean).

Source tree examined: `/Users/angerman/Projects/iohk/cardano-ledger` at
`a8202cd7f3` (`Merge pull request #6002 from IntersectMBO/koslambrou/leios-pparams`).
All paths are relative to that repository root. Era ⇄ protocol-major mapping used
throughout: Byron 0–1, Shelley 2, Allegra 3, Mary 4, Alonzo 5–6, Babbage 7–8,
**Conway 9–11**, Dijkstra 12.

**What this file is.** Every predicate in LEDGER, UTXO, UTXOS, UTXOW, CERT, DELEG,
GOVCERT, GOV, RATIFY and the Dijkstra sub-transaction rules, with:

- the comparison operator *exactly as written*, and which side is inclusive;
- the **largest accepted** and **smallest rejected** input as concrete numbers;
- the quantity that is *actually* compared, which is very often not the one the
  predicate's name suggests;
- the arithmetic that runs *before* the comparison (rounding, saturation, truncation),
  because that is where a natural Java expression silently diverges.

**What this file is not.** It does not re-report findings already catalogued in
`06-utxo-witness-rules.md` (`UTX-nn`) or `02-fees-value-arithmetic.md` (`FEE-nn`).
Where a finding here sharpens one of those, the id is cited in **Behaviour**.

**Conventions for test vectors.** Boundaries are stated against *named parameter
values*, so the two straddling numbers are self-contained and checkable without a
mainnet snapshot. Where a mainnet-current value is quoted it is labelled as such and
is **not** claimed to be verified from this repository.

**Reading `Mismatch`.** Almost every failure carries
`Mismatch {mismatchSupplied, mismatchExpected}`. `mismatchSupplied` is the value the
transaction offered; `mismatchExpected` is the bound. Several constructors *swap* the
two on the wire (`swapMismatch` in the CBOR instances); that is a serialisation
concern, catalogued in `01-cbor-serialisation.md`, not a boundary concern.

---

## A. LEDGER — Shelley through Babbage

### RUL-01: Shelley/Allegra/Mary/Alonzo/Babbage withdrawals must drain the account **exactly**, and the comparison is `==` against the pre-CERTS balance
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: LEDGER, Shelley (pv 2) through Babbage (pv 8); Conway pv 9–10 via CERTS; Conway pv 11+ back in LEDGER (RUL-05)
- **Behaviour**: `testIncompleteAndMissingWithdrawals` splits the withdrawal map into
  two classes and reports each with its own constructor. The predicate is
  `withdrawalAmount == fromCompact (account ^. balanceAccountStateL)` — **equality**,
  not `<=`. There is no inclusive side: any amount other than the exact stored balance
  is rejected. The balance read is the one *before* any certificate in this transaction
  is applied, and before `drainAccounts`. An account that is absent from `Accounts`, or
  whose `AccountAddress` carries the wrong network id, is classified `missing`
  (`ShelleyWithdrawalsMissingAccounts`) rather than `incomplete`
  (`ShelleyIncompleteWithdrawals`) — two different failures for what a naive
  implementation treats as one. Sharpens `UTX-41`, `UTX-42`.
- **Naive-implementation trap**: writing `if (withdrawal > balance) reject;`. That
  accepts a partial withdrawal, which Haskell rejects. The second trap is evaluating
  the balance *after* applying this transaction's `UnRegCert`, which makes a
  "deregister and withdraw everything in one transaction" pattern fail.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:213-217`
  ```haskell
  withdrawalsThatDoNotDrainAccounts =
    categorizeWithdrawals
      ( \withdrawalAmount account ->
          withdrawalAmount == fromCompact (account ^. balanceAccountStateL)
      )
  ```
  and `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledger.hs:366-374`.
- **Consequence if wrong**: accepts a transaction the network rejects (partial
  withdrawal), and the ada accounting then diverges permanently because
  `drainAccounts` zeroes the account regardless.
- **Test vector**: account balance = 1 000 000 lovelace, registered, correct network.
  - Accepted: withdrawal of exactly `1_000_000`.
  - Rejected: withdrawal of `999_999` → `ShelleyIncompleteWithdrawals` with
    `Mismatch {mismatchSupplied = Coin 999999, mismatchExpected = Coin 1000000}`.
  - Rejected: withdrawal of `1_000_001` → the same constructor, same shape.
  - Accepted (degenerate): balance = 0, withdrawal of exactly `Coin 0`.
  - Rejected (degenerate): withdrawal of `Coin 0` from an **unregistered** account →
    `ShelleyWithdrawalsMissingAccounts`, *not* `ShelleyIncompleteWithdrawals`.
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/LedgerSpec.hs` covers the reject side; the zero-from-unregistered case is NONE.

### RUL-02: Conway `ConwayTreasuryValueMismatch` is exact equality against the **chain-account** treasury, and is skipped entirely for a phase-2-invalid transaction
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: LEDGER, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `currentTreasuryValue` is a `StrictMaybe Coin`. `SNothing` → no check
  at all. `SJust v` → `v == actualTreasuryValue` where `actualTreasuryValue` is
  `chainAccountState ^. casTreasuryL`, i.e. the treasury pot *at the start of the
  block's LEDGER application*, not after this transaction's donation or after any
  treasury withdrawal enacted this epoch. The whole block including this check sits
  inside `if tx ^. isPhase2ValidTxL == Phase2Valid`, so a phase-2-invalid transaction
  may declare any treasury value it likes. Sharpens `UTX-85`.
- **Naive-implementation trap**: comparing against a treasury value that already
  includes this transaction's `treasuryDonation`, or one recomputed after the epoch
  boundary's `RATIFY`/`ENACT` withdrawals. Both give an off-by-one-transaction value.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:460-470`
  ```haskell
  case txBody ^. currentTreasuryValueTxBodyL of
    SNothing -> pure ()
    SJust submittedTreasuryValue ->
      failureUnless (submittedTreasuryValue == actualTreasuryValue) $
        ConwayTreasuryValueMismatch (Mismatch {...})
  ```
- **Consequence if wrong**: rejects a transaction the network accepts (if you compare
  post-donation), or accepts one it rejects (if you skip the check).
- **Test vector**: chain treasury = `1_000_000_000` lovelace, tx donates `500_000`.
  - Accepted: `currentTreasuryValue = SJust (Coin 1_000_000_000)`.
  - Accepted: `currentTreasuryValue = SNothing` (no check).
  - Rejected: `SJust (Coin 1_000_500_000)` (post-donation figure) →
    `ConwayTreasuryValueMismatch (Mismatch 1000500000 1000000000)`.
  - Rejected: `SJust (Coin 999_999_999)`.
- **Existing golden data**: NONE — no test asserts this constructor (`UTX-85`).

### RUL-03: `ConwayTxRefScriptsSizeTooBig` compares `<=` against a **hardcoded** 204 800, and the size double-counts a script shared by two UTxO entries
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: LEDGER, Conway (pv 9–11); Dijkstra uses `batchNonDistinctRefScriptsSize` (RUL-82)
- **Behaviour**: `totalRefScriptSize <= maxRefScriptSizePerTx` — **inclusive accept at
  equality**. `maxRefScriptSizePerTx` is `pp ^. ppMaxRefScriptSizePerTxG`, which is
  `L.to . const $ 200 * 1024` = `204_800` — a getter that *looks* like a protocol
  parameter but is a constant and cannot be changed by governance (`FEE-37`). The
  measured quantity is `txNonDistinctRefScriptsSize utxo tx`: the sum of
  `originalBytesSize` over the reference scripts attached to
  `referenceInputs ∪ inputs` (union of *sets of TxIn*, so an input that is both a
  spending input and a reference input is counted once), but with **no deduplication by
  script hash** — the same 100 kB script sitting on two different UTxO entries counts
  200 kB (`FEE-38`). Both sides are `Int`.
- **Naive-implementation trap**: deduplicating by script hash (the natural
  `Set<ScriptHash>` in Java), which under-counts and accepts a transaction the network
  rejects. The second trap is measuring the *re-serialised* script rather than
  `originalBytesSize`, which for a script decoded from a non-canonical encoding differs.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:478-487`
  ```haskell
    let totalRefScriptSize = txNonDistinctRefScriptsSize utxo tx
        maxRefScriptSizePerTx = fromIntegral @Word32 @Int $ pp ^. ppMaxRefScriptSizePerTxG
     in failureUnless (totalRefScriptSize <= maxRefScriptSizePerTx) $
  ```
  `eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:166-170`;
  `eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:982` (`ppMaxRefScriptSizePerTxG = L.to . const $ 200 * 1024`).
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**: one reference input carrying a reference script of exactly 204 800
  original bytes, no other reference scripts.
  - Accepted: total 204 800.
  - Rejected: total 204 801 →
    `ConwayTxRefScriptsSizeTooBig (Mismatch {mismatchSupplied = 204801, mismatchExpected = 204800})`.
  - Sharp case: two *distinct* reference inputs, each carrying the **same** script of
    102 401 bytes. Deduped size 102 401 (would be accepted); actual size 204 802 →
    **rejected**.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxoSpec.hs` (reject side only); the duplicate-script case is NONE.

### RUL-04: `ConwayWdrlNotDelegatedToDRep` fires only at pv ≥ 10, is keyed on **key-hash** accounts only, and reads the pre-CERTS account state
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: LEDGER, Conway pv 10 and 11, Dijkstra
- **Behaviour**: the check is guarded by
  `unless (hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL))`, and
  `hardforkConwayBootstrapPhase pv = pvMajor pv == natVersion @9`. So it is **off at
  pv 9 exactly** and **on at pv 10 and above** — note this is an equality test, not a
  `<`, so it would also be off at pv 8 (unreachable). Only withdrawal accounts whose
  credential is a `KeyHashObj` are examined (`credKeyHash` returns `Nothing` for a
  script credential); a **script-credential account with no DRep delegation is always
  fine**. The account state consulted is `certState ^. certDStateL . accountsL` taken
  *before* CERTS, deliberately, so that "unregister the account and withdraw in the same
  transaction" still works. Sharpens `UTX-43`.
- **Naive-implementation trap**: applying the check to script accounts too, which
  rejects a transaction the network accepts; or reading the account state after the
  certificates, which rejects the deregister-and-withdraw pattern.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:494-504`
  ```haskell
    wdrlsKeyHashes =
      [ kh | (ra, _) <- Map.toList wdrls, Just kh <- [credKeyHash $ ra ^. accountAddressCredentialL] ]
    isNotDRepDelegated keyHash = isNothing $ do
      accountState <- lookupAccountState (KeyHashObj keyHash) accounts
      accountState ^. dRepDelegationAccountStateL
  ```
  gate at `eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:257-258`.
- **Consequence if wrong**: rejects a transaction the network accepts (script accounts),
  or accepts one it rejects (missing the check at pv 10).
- **Test vector**: a registered key-hash account with balance 1 000 000, **not**
  delegated to any DRep, withdrawing exactly 1 000 000.
  - Accepted at `pv = 9`.
  - Rejected at `pv = 10` → `ConwayWdrlNotDelegatedToDRep [kh]`.
  - Accepted at `pv = 10` if the same account is delegated to `DRepAlwaysAbstain`
    (any `SJust` in `dRepDelegationAccountStateL` satisfies the check — the DRep need
    not be registered, and need not be a credential DRep).
  - Accepted at `pv = 10` if the account credential is a `ScriptHashObj` with no
    delegation at all.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/LedgerSpec.hs`; the script-credential accept case is NONE.

### RUL-05: At pv 11 the withdrawal check, the drain and the DRep-expiry bumps move from CERTS to LEDGER — the failure constructor changes, and so does the order relative to the certificates
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: LEDGER/CERTS, Conway pv 10 → pv 11 transition, and Dijkstra
- **Behaviour**: `hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule pv =
  pvMajor pv > natVersion @10`, i.e. **false at pv 10, true at pv 11**. Below the gate,
  CERTS' `Empty` base case runs `withdrawalsThatDoNotDrainAccounts` and reports *both*
  classes fused into one constructor:
  `WithdrawalsNotInRewardsCERTS (Withdrawals (unWithdrawals invalid <> fmap mismatchSupplied incomplete))`.
  At and above the gate, LEDGER runs `testIncompleteAndMissingWithdrawals` and reports
  them as two constructors, `ConwayWithdrawalsMissingAccounts` and
  `ConwayIncompleteWithdrawals`. The *predicate itself is identical*; only the reporting
  and the rule that hosts it change. Sharpens `UTX-64`.
- **Naive-implementation trap**: emitting one constructor for both eras. A conformance
  harness that compares failure sets will diverge at exactly pv 11.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:233-250` (pre-gate)
  and `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:399-408` (post-gate);
  gate at `eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:283-284`.
- **Consequence if wrong**: same accept/reject verdict, different `ApplyTxError` — an
  interop break over node-to-client, and a conformance-test failure.
- **Test vector**: registered account balance 1 000 000, withdrawal of 999 999.
  - `pv = 10`: rejected with `ConwayCertsFailure (WithdrawalsNotInRewardsCERTS (Withdrawals {ra ↦ Coin 999999}))`.
  - `pv = 11`: rejected with `ConwayIncompleteWithdrawals {ra ↦ Mismatch 999999 1000000}`.
  - Both accept a withdrawal of exactly 1 000 000.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/LedgerSpec.hs` — reject side at both versions.

---

## B. UTXO — validity interval and time

### RUL-06: Shelley `ttl` is `ttl >= slot` — **inclusive**, and the source comment says the opposite
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: UTXO, Shelley only (pv 2); the `ttl` field disappears at Allegra
- **Behaviour**: `failureUnless (ttl >= slot)`. A transaction whose `ttl` **equals** the
  current slot is **valid**. The Haddock immediately above says "it must be strictly less
  than the slot, so fail if it is (>=)", which describes neither the code nor the
  intent — treat the comment as wrong. Contrast RUL-07: from Allegra on the upper bound
  is exclusive, so the same numeric bound flips meaning across the Allegra hard fork.
  Sharpens `UTX-07`.
- **Naive-implementation trap**: porting the *comment* rather than the code, or reusing
  the Allegra `slot < top` convention for Shelley. Both reject a transaction the network
  accepts at exactly one slot.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:426-430`
  ```haskell
  validateTimeToLive txb slot =
    failureUnless (ttl >= slot) $
      ExpiredUTxO Mismatch {mismatchSupplied = ttl, mismatchExpected = slot}
  ```
- **Consequence if wrong**: rejects a transaction the network accepts. A wallet that
  sets `ttl = currentSlot` (a legal, minimal choice) is silently unable to transact.
- **Test vector**: current slot = 1 000 000.
  - Accepted: `ttl = 1_000_000` (equality).
  - Accepted: `ttl = 1_000_001`.
  - Rejected: `ttl = 999_999` →
    `ExpiredUTxO (Mismatch {mismatchSupplied = SlotNo 999999, mismatchExpected = SlotNo 1000000})`.
- **Existing golden data**: NONE for the equality case; `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs` covers only a clearly-past ttl.

### RUL-07: Allegra-and-later `ValidityInterval` — lower bound **inclusive**, upper bound **exclusive**, `SNothing` on either side is ±∞
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: UTXO and SUBUTXO, Allegra (pv 3) through Dijkstra (pv 12)
- **Behaviour**: four explicit cases. `(SNothing, SNothing)` → always true.
  `(SNothing, SJust top)` → `slot < top`. `(SJust bottom, SNothing)` → `bottom <= slot`.
  `(SJust bottom, SJust top)` → `bottom <= slot && slot < top`. So the interval is
  `[invalidBefore, invalidHereafter)`. `invalidHereafter == currentSlot` is
  **rejected**; `invalidBefore == currentSlot` is **accepted**. Sharpens `UTX-08`, `UTX-72`.
- **Naive-implementation trap**: writing `slot <= top` (the symmetric-looking form), or
  carrying the Shelley `ttl >= slot` convention forward. Either accepts a transaction
  the network rejects at exactly the upper-bound slot — and fee-minimising wallets set
  `invalidHereafter` as tightly as they dare, so this slot is hit constantly.
- **Evidence**: `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:504-509`
  ```haskell
  inInterval _slot (ValidityInterval SNothing SNothing) = True
  inInterval slot (ValidityInterval SNothing (SJust top)) = slot < top
  inInterval slot (ValidityInterval (SJust bottom) SNothing) = bottom <= slot
  inInterval slot (ValidityInterval (SJust bottom) (SJust top)) =
    bottom <= slot && slot < top
  ```
- **Consequence if wrong**: accepts a transaction the network rejects (with `<=`), or
  rejects one it accepts (if the lower bound is made exclusive).
- **Test vector**: `ValidityInterval (SJust 1_000_000) (SJust 1_000_010)`.
  - Rejected: slot 999 999 → `OutsideValidityIntervalUTxO vi (SlotNo 999999)`.
  - Accepted: slot 1 000 000 (largest rejected below / smallest accepted).
  - Accepted: slot 1 000 009 (largest accepted).
  - Rejected: slot 1 000 010 (smallest rejected above) → `OutsideValidityIntervalUTxO`.
- **Existing golden data**: NONE (`UTX-72` — the constructor has no test anywhere in the repository).

### RUL-08: A validity interval whose lower bound exceeds its upper bound is **not** a structural error — it is simply unsatisfiable, and the degenerate empty interval `[n, n)` rejects at every slot
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: UTXO and SUBUTXO, Allegra through Dijkstra
- **Behaviour**: there is no well-formedness check on `ValidityInterval` at decode time
  or in the rule. `inInterval` evaluates `bottom <= slot && slot < top`, which for
  `bottom >= top` is false for every `slot`. Such a transaction is therefore *decodable,
  mempool-submittable, and permanently invalid* — never a decoder failure, always
  `OutsideValidityIntervalUTxO`. The same holds for `bottom == top`.
- **Naive-implementation trap**: validating `invalidBefore <= invalidHereafter` at parse
  time and throwing a decode error. That produces a different failure class (and, in a
  block context, a different rejection reason for the whole block).
- **Evidence**: `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:504-509` (no
  guard); the decoder in `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs`
  builds `ValidityInterval` from two independent `StrictMaybe SlotNo` fields with no
  cross-field check.
- **Consequence if wrong**: rejects at the wrong layer — a decode error where the
  network produces a rule failure. In a block, that is the difference between "invalid
  block" and "invalid transaction reason X".
- **Test vector**:
  - `ValidityInterval (SJust 100) (SJust 100)`: rejected at slot 99, 100 and 101 —
    every slot — with `OutsideValidityIntervalUTxO`. Decoding succeeds.
  - `ValidityInterval (SJust 200) (SJust 100)`: identical behaviour.
  - `ValidityInterval SNothing SNothing`: accepted at every slot including slot 0.
- **Existing golden data**: NONE.

### RUL-09: `OutsideForecast` fires only when the transaction has **at least one redeemer** *and* an `SJust invalidHereafter`; the epoch info is linearly extended first
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: UTXO (Alonzo pv 5 → Dijkstra pv 12) and SUBUTXO (Dijkstra)
- **Behaviour**: a three-way gate before any comparison happens.
  `vldt` must be `ValidityInterval _ (SJust ifj)`; the redeemer map must be non-empty
  (`not . null $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL`); only then is
  `epochInfoSlotToUTCTime (unsafeLinearExtendEpochInfo slotNo ei) sysSt ifj` required to
  be `Right`. An `SNothing` upper bound, or an empty redeemer map, means *no check at
  all* — a script transaction with zero redeemers is exempt. The boundary is not
  numeric: it is "the slot is inside the forecast range that the hard-fork combinator
  can convert", and `unsafeLinearExtendEpochInfo` widens that range by extrapolating the
  current era's slot length forward from `slotNo`. Sharpens `UTX-24`, `UTX-76`.
- **Naive-implementation trap**: running the check unconditionally (rejects a
  redeemer-less transaction the network accepts), or using the un-extended epoch info
  (rejects a transaction whose `invalidHereafter` sits in the extrapolated tail).
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:390-398`
  ```haskell
  case tx ^. bodyTxL . vldtTxBodyL of
    ValidityInterval _ (SJust ifj)
      | not . null $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL ->
          let ei' = unsafeLinearExtendEpochInfo slotNo ei
           in failureUnless (isRight (epochInfoSlotToUTCTime ei' sysSt ifj)) $ OutsideForecast ifj
    _ -> pure ()
  ```
- **Consequence if wrong**: rejects a transaction the network accepts (unconditional
  check), or accepts one it rejects.
- **Test vector**: with a stable forecast horizon of `H` slots from the current slot
  `s` (mainnet: `H = 3 * k / f = 129600` slots at `k = 2160`, `f = 0.05`):
  - Accepted: redeemers present, `invalidHereafter = s + H` (the last convertible slot).
  - Rejected: redeemers present, `invalidHereafter = s + H + 1` → `OutsideForecast (SlotNo (s+H+1))`.
  - Accepted: **zero** redeemers, `invalidHereafter = s + H + 1_000_000` — no check runs.
  - Accepted: redeemers present, `invalidHereafter = SNothing`.
- **Existing golden data**: NONE (`UTX-76`).

---

## C. UTXO — inputs

### RUL-10: `InputSetEmptyUTxO` tests the **spending** input set only, `/= Set.empty`, and is never relaxed
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: UTXO, all eras Shelley → Dijkstra; SUBUTXO in Dijkstra (per sub-transaction)
- **Behaviour**: `failureUnless (inputs /= Set.empty) InputSetEmptyUTxO` where `inputs`
  is `txb ^. inputsTxBodyL` — the *spending* inputs. Reference inputs and collateral
  inputs do **not** count. A transaction with zero spending inputs, one reference input
  and one collateral input is still rejected. The boundary is degenerate: 0 rejected,
  1 accepted. Sharpens `UTX-09`.
- **Naive-implementation trap**: testing `allInputsTxBodyF` (the union with reference
  and collateral inputs) instead, which accepts a transaction the network rejects.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:439-442`
  ```haskell
  validateInputSetEmptyUTxO txb =
    failureUnless (inputs /= Set.empty) InputSetEmptyUTxO
    where
      inputs = txb ^. inputsTxBodyL
  ```
  Dijkstra top level: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:383`;
  Dijkstra sub-transaction: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:243`.
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**:
  - Rejected: `inputs = {}`, `referenceInputs = {aRealRefInput}`,
    `collateralInputs = {aRealCollateralInput}` → `InputSetEmptyUTxO`.
  - Accepted: `inputs = {oneRealInput}` (size 1).
  - Dijkstra: a sub-transaction with `inputs = {}` is rejected with
    `SubInputSetEmptyUTxO` even when the top-level transaction has inputs (`UTX-68`).
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs` (reject side).

### RUL-11: `BadInputsUTxO` is a set difference against the UTxO, and a transaction **cannot** spend an output it creates
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: UTXO, all eras
- **Behaviour**: `Set.filter (`Map.notMember` unUTxO utxo) inputs` — the UTxO consulted
  is the one *before* this transaction's outputs are added (`updateUTxOAndInstantStake`
  runs strictly after every predicate). So a self-referential transaction whose input is
  `TxIn (txIdTxBody txBody) 0` and whose output 0 is the corresponding entry is
  **rejected**. Which set of inputs is checked widens per era: Shelley/Allegra/Mary
  check `inputsTxBodyL` alone; Alonzo checks `inputsAndCollateral`; Babbage/Conway check
  `allInputs` (spending ∪ collateral ∪ reference); Dijkstra checks `allInputs` against
  the *original* UTxO **and, separately, spending inputs against the current UTxO**
  (RUL-83). Sharpens `UTX-53`.
- **Naive-implementation trap**: computing `txouts` first and unioning it into the UTxO
  before validating inputs — the "obvious" ordering — which accepts a self-spending
  transaction the network rejects.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:472-476`
  ```haskell
  validateBadInputsUTxO utxo inputs =
    failureOnNonEmptySet badInputs BadInputsUTxO
    where
      badInputs = Set.filter (`Map.notMember` unUTxO utxo) inputs
  ```
  UTxO update at `:620-635` (after all predicates).
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**: transaction `T` produces two outputs at indices 0 and 1.
  - Rejected: `inputs = {TxIn (txId T) 0}` and nothing else in the UTxO →
    `BadInputsUTxO {TxIn (txId T) 0}` **and** `ValueNotConservedUTxO` (both fire;
    see RUL-84 for the interaction).
  - Accepted: `inputs = {aPreExistingUtxoEntry}`, size 1, present in the UTxO.
  - Babbage+ degenerate: a **reference** input that is not in the UTxO is also a
    `BadInputsUTxO` (Alonzo would not have caught it — Alonzo checks
    `inputsAndCollateral` only).
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:322-326` (`testSpendNonexistentInput`) — asserts both `ValueNotConservedUTxO` and `BadInputsUTxO`.

---

## D. UTXO — the fee predicate and the arithmetic that feeds it

### RUL-12: `FeeTooSmallUTxO` is `minFee <= txFee` — **equality is accepted**, and it is the only comparison in the fee block
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: UTXO, all eras Shelley → Dijkstra
- **Behaviour**: `failureUnless (minFee <= txFee)`, with
  `minFee = getMinFeeTxUtxo pp tx utxo` and `txFee = txBody ^. feeTxBodyL`. Paying
  exactly the minimum is valid; paying one lovelace less is not. Both sides are `Coin`,
  which is `Integer`-backed, so there is no overflow at the comparison — but every term
  that *builds* `minFee` has its own rounding (RUL-14, RUL-15, RUL-16). The identical
  form appears three times: Shelley `validateFeeTooSmallUTxO`, Alonzo `feesOK` Part 1,
  Babbage `feesOK` Part 1. Fee minimisation drives real transactions to sit exactly on
  this boundary, so a one-lovelace disagreement in any term is immediately fatal.
- **Naive-implementation trap**: none in the comparison itself; every trap is upstream,
  in the size (RUL-13), the script fee (RUL-15) or the reference-script tier (RUL-16).
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:453-459`
  ```haskell
  validateFeeTooSmallUTxO pp tx utxo =
    failureUnless (minFee <= txFee) $
      FeeTooSmallUTxO Mismatch { mismatchSupplied = txFee, mismatchExpected = minFee }
  ```
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:309-311`;
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:204-208`.
- **Consequence if wrong**: accepts a transaction the network rejects (fee one lovelace
  short), or rejects one it accepts.
- **Test vector**: Shelley with `txFeePerByte = 44`, `txFeeFixed = 155381`, ledger size
  1 000 bytes ⇒ `minFee = 44 * 1000 + 155381 = 199_381`.
  - Accepted: `fee = 199_381` (exact equality — the fee-minimising choice).
  - Rejected: `fee = 199_380` →
    `FeeTooSmallUTxO (Mismatch {mismatchSupplied = Coin 199380, mismatchExpected = Coin 199381})`.
  - Accepted: `fee = 199_382`.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:433` — `FeeTooSmallUTxO $ Mismatch (Coin 1) (Coin 279)`; reject side only.

### RUL-13: The size that feeds **both** `minFee` and `maxTxSize` is `body + wits + auxData + 1`, which is the wire size **minus one byte** from Alonzo on
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: UTXO, Shelley → Dijkstra; the discrepancy exists only from Alonzo (pv 5) on
- **Behaviour**: `sizeTxF` serialises `toCBORForSizeComputation`, which for Alonzo and
  later is `encodeListLen 3 <> body <> wits <> encodeNullStrictMaybe auxData` — a
  **three**-element array. The on-the-wire and mempool encodings use
  `encodeListLen 4` and additionally emit the `IsValid` boolean (one byte, `0xF4`/`0xF5`).
  The array header is one byte in both cases (`0x83` vs `0x84`). Therefore
  `ledgerSize = wireSize - 1` for every Alonzo-and-later transaction. For Shelley,
  Allegra and Mary the two coincide. The independent
  `sizeTxForFeeCalculation` reimplements the same number as
  `originalBytesSize body + originalBytesSize wits + strictMaybe 1 originalBytesSize auxData + 1`
  and a `PreCondition` assertion (compiled out by default) asserts the two agree.
  Sharpens `UTX-15`, `UTX-74`, `FEE-40`.
- **Naive-implementation trap**: the natural Java expression is
  `serialise(tx).length`. That is the wire size and over-counts by exactly one byte from
  Alonzo on. It inflates `minFee` by `txFeePerByte` lovelace (44 on mainnet) — so a
  transaction paying the true minimum is rejected — **and** it shifts the `maxTxSize`
  boundary down by one byte. One mistake, two divergent predicates.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:439-443`
  ```haskell
  toCBORForSizeComputation AlonzoTx {atBody, atWits, atAuxData} =
    encodeListLen 3
      <> encCBOR atBody
      <> encCBOR atWits
      <> encodeNullStrictMaybe encCBOR atAuxData
  ```
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:324-332` (`sizeAlonzoTxF`);
  `libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:204-210`
  (`sizeTxForFeeCalculation … + 1 -- account for the top-level CBOR encoding tag`);
  assertion at `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:673-678`.
- **Consequence if wrong**: rejects a transaction the network accepts (fee appears one
  `txFeePerByte` short), and separately rejects a transaction that is exactly at
  `maxTxSize`.
- **Test vector**: an Alonzo/Babbage/Conway transaction whose wire encoding is exactly
  16 385 bytes, with `maxTxSize = 16384` and `txFeePerByte = 44`, `txFeeFixed = 155381`.
  - Ledger size = 16 384. `MaxTxSizeUTxO` does **not** fire (`16384 <= 16384`).
    `minFee = 44 * 16384 + 155381 = 876_277`.
  - A Java implementation using `serialise(tx).length = 16385` computes
    `minFee = 876_321` (44 more) and additionally fires
    `MaxTxSizeUTxO (Mismatch 16385 16384)`. Both verdicts are wrong.
  - Shelley control: the same transaction shape in Shelley has ledger size == wire size,
    so the two agree; the bug appears only at the Alonzo boundary.
- **Existing golden data**: NONE for the exact-boundary case (`UTX-74`).

### RUL-14: The size term of `minFee` multiplies a `Word32` by a `Coin`, and both era formulas add the flat term **after** the multiplication with no rounding
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: UTXO, Shelley → Dijkstra
- **Behaviour**: `shelleyMinFeeTx pp tx = (tx ^. sizeTxF <×> (fromCompact . unCoinPerByte) (pp ^. ppTxFeePerByteL)) <+> pp ^. ppTxFeeFixedL`.
  `sizeTxF` is `Word32`; `<×>` is `Val.scale`, which for `Coin` is
  `Coin (fromIntegral i * c)` over `Integer`. There is **no rounding and no
  saturation** — `Coin` is unbounded `Integer` internally (`FEE-26`). `alonzoMinFeeTx`
  appends `<+> txscriptfee prices (totExUnits tx)`; `getConwayMinFeeTx` appends
  `<+> tierRefScriptFee …`. The three terms are summed exactly, each rounded
  independently *inside* its own function (RUL-15 ceiling, RUL-16 floor), never at the
  end.
- **Naive-implementation trap**: computing the whole fee as one `Rational` and rounding
  once at the end. `ceil(a) + floor(b)` is not `round(a + b)`; the two differ by up to
  one lovelace, and that lands exactly on RUL-12's boundary. The second trap is
  `int size * long feePerByte` in Java overflowing 32-bit before the widening.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Tx.hs:265-267`
  ```haskell
  shelleyMinFeeTx pp tx =
    (tx ^. sizeTxF <×> (fromCompact . unCoinPerByte) (pp ^. ppTxFeePerByteL)) <+> pp ^. ppTxFeeFixedL
  ```
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:453-458`;
  `eras/conway/impl/src/Cardano/Ledger/Conway/Tx.hs:109-118`.
- **Consequence if wrong**: rejects a transaction the network accepts (fee one lovelace
  short by a rounding difference).
- **Test vector**: Conway, `txFeePerByte = 44`, `txFeeFixed = 155381`, ledger size 500,
  `prMem = 577/10000`, `prSteps = 721/10_000_000`, `exUnits = (mem 1, steps 0)`,
  `minFeeRefScriptCostPerByte = 15`, refScriptsSize = 1.
  - Size term: `44 * 500 = 22_000`; flat: `155_381`.
  - Script term: `ceiling (1 * 577/10000 + 0) = ceiling 0.0577 = 1`.
  - Ref-script term: `floor (0 + 1 * 15) = 15`.
  - `minFee = 22000 + 155381 + 1 + 15 = 177_397`. Accepted at `fee = 177_397`.
  - Rejected at `fee = 177_396`.
  - Single-rounding trap: `ceiling(22000 + 155381 + 0.0577 + 15) = 177_397` here, but
    with `exUnits = (mem 1, steps 1)` the true value is
    `22000 + 155381 + ceiling(0.0577 + 0.0000721) + 15 = 177_397`, while
    `floor` of the sum of the two fractional terms would give `177_396` if the
    implementation floors the script fee. Reject/accept flips on the rounding direction.
- **Existing golden data**: `eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/Golden.hs:238` mentions `FeeTooSmallUTxO (Coin 1006053) (Coin 1001829)` in a comment; no assertion.

### RUL-15: `txscriptfee` rounds with **ceiling** on the combined mem+steps cost, never on each term separately
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: UTXO fee, Alonzo (pv 5) → Dijkstra (pv 12)
- **Behaviour**:
  `Coin $ ceiling ((fromIntegral m * unboundRational prMem) + (fromIntegral s * unboundRational prSteps))`.
  One `ceiling`, applied to the **sum**. `prMem` and `prSteps` are
  `NonNegativeInterval`, backed by `Ratio Word64` (`FEE-31`), so the arithmetic is exact
  rational, not floating point. `m` and `s` are `Natural` (unbounded). The `ExUnits`
  summed are `foldMap snd $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL` — the
  *declared* units in the redeemer map, not the units actually consumed. Sharpens `FEE-41`.
- **Naive-implementation trap**: `ceil(m*prMem) + ceil(s*prSteps)`, which can be one
  lovelace higher than the ledger's value and rejects a minimally-fee'd transaction. Or
  computing in `double`, where `577.0/10000.0 * 1e9` is not exactly representable.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:198-203`
  ```haskell
  txscriptfee Prices {prMem, prSteps} ExUnits {exUnitsMem = m, exUnitsSteps = s} =
    Coin $
      ceiling $
        (fromIntegral m * unboundRational prMem)
          + (fromIntegral s * unboundRational prSteps)
  ```
- **Consequence if wrong**: rejects a transaction the network accepts (per-term ceiling
  over-charges), or accepts one it rejects (floor instead of ceiling).
- **Test vector**: `prMem = 577/10000`, `prSteps = 721/10_000_000`.
  - `exUnits = (mem 0, steps 0)` ⇒ `ceiling 0 = 0`. Zero redeemers ⇒ zero script fee.
  - `exUnits = (mem 1, steps 1)`: exact value `0.0577 + 0.0000721 = 0.0577721`;
    ledger `ceiling = 1`. Per-term ceiling would give `1 + 1 = 2` — one lovelace too
    many, and the transaction that pays the true minimum is then rejected.
  - `exUnits = (mem 1_000_000, steps 500_000_000)`: `57700 + 36050 = 93750` exactly;
    `ceiling = 93750` (no rounding). Largest accepted script fee contribution 93 750;
    a transaction paying a total fee one lovelace below the resulting `minFee` is
    rejected with `FeeTooSmallUTxO`.
- **Existing golden data**: NONE for the rounding boundary.

### RUL-16: Conway's reference-script fee is a per-tier **floor** with a hardcoded 25 600-byte stride and a 1.2× multiplier — the price jumps at exactly 25 601 bytes
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: UTXO fee, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `tierRefScriptFee multiplier sizeIncrement basePrice n` accumulates
  `sizeIncrement * curTierPrice` per whole stride, multiplying the price by
  `multiplier` each time, and applies **one** `floor` at the end over
  `acc + toRational n * curTierPrice`. The stride is
  `ppRefScriptCostStrideG = knownNonZeroBounded @25_600` and the multiplier is
  `ppRefScriptCostMultiplierG = boundRational 1.2` — both `L.to . const`, i.e. hardcoded
  and not governance-updatable (`FEE-36`). The recursion terminates when `n < sizeIncrement`,
  so a size that is an exact multiple of 25 600 pays **nothing** for the final tier.
  Sharpens `FEE-35`.
- **Naive-implementation trap**: flooring each tier's contribution separately (the
  natural loop body `total += floor(stride * price)`), which differs whenever a tier
  price is fractional — and every tier after the first is, because 1.2× of an integer
  price is fractional 4 times out of 5. The second trap is using `double` for
  `1.2^k * basePrice`, which drifts after a handful of tiers.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Tx.hs:133-142`
  ```haskell
  tierRefScriptFee multiplier sizeIncrement
    | multiplier <= 0 || sizeIncrement <= 0 = error "Size increment and multiplier must be positive"
    | otherwise = go 0
    where
      go !acc !curTierPrice !n
        | n < sizeIncrement = Coin $ floor (acc + toRational n * curTierPrice)
        | otherwise = go (acc + sizeIncrementRational * curTierPrice) (multiplier * curTierPrice) (n - sizeIncrement)
  ```
  constants at `eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:984-985`.
- **Consequence if wrong**: rejects a transaction the network accepts, or accepts one it
  rejects — and the error grows with reference-script size, so large-script transactions
  diverge worst.
- **Test vector**: `minFeeRefScriptCostPerByte = 15`, stride 25 600, multiplier 6/5.
  - size `25_599` ⇒ `floor (0 + 25599 * 15) = 383_985`.
  - size `25_600` ⇒ one full tier, then `n = 0`: `floor (25600*15 + 0) = 384_000`.
    **This is the last byte priced at 15.**
  - size `25_601` ⇒ `floor (384000 + 1 * 18) = 384_018`. The marginal byte costs **18**,
    not 15 — a naive linear formula gives 384 015, three lovelace low, and the
    transaction paying the true minimum is then rejected.
  - size `51_200` ⇒ `floor (384000 + 25600*18) = 844_800`.
  - size `51_201` ⇒ `floor (844800 + 21.6) = 844_821` — note **floor**, so 844 821 and
    not 844 822.
  - size `0` ⇒ `Coin 0` (no reference scripts ⇒ no term).
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxoSpec.hs` exercises tiering; no assertion at exactly 25 600/25 601.

---

## E. UTXO — transaction size

### RUL-17: `MaxTxSizeUTxO` is `txSize <= maxTxSize` with both sides `Word32`, and the compared size is the one from RUL-13
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: UTXO, all eras; Dijkstra checks it only on the **top-level** transaction
- **Behaviour**: `failureUnless (txSize <= maxTxSize)` — inclusive accept at equality.
  `txSize = tx ^. sizeTxF :: Word32`; `maxTxSize = pp ^. ppMaxTxSizeL :: Word32`. In
  Dijkstra the sub-transaction rule has a `SubMaxTxSizeUTxO` constructor but the SUBUTXO
  transition never calls `validateMaxTxSizeUTxO`, so a sub-transaction is bounded only
  by the top-level transaction that contains it. Sharpens `UTX-15`, `UTX-74`.
- **Naive-implementation trap**: comparing the wire size (RUL-13). Also: representing
  the size as a signed `int` in Java is fine for `maxTxSize <= 2^31-1`, but the ledger's
  `integralToBounded @Int64 @Word32` **throws** for a transaction over 4 294 967 295
  bytes rather than failing the predicate — an unreachable case on-chain, but a
  different failure mode for a fuzzer.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:575-584`
  ```haskell
  validateMaxTxSizeUTxO pp tx =
    failureUnless (txSize <= maxTxSize) $
      MaxTxSizeUTxO Mismatch { mismatchSupplied = txSize, mismatchExpected = maxTxSize }
  ```
  Dijkstra top level: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:448`;
  absent from `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:226-265`.
- **Consequence if wrong**: rejects a transaction the network accepts (off-by-one on the
  size), or accepts one it rejects.
- **Test vector**: `maxTxSize = 16384`.
  - Accepted: ledger size 16 384 (largest accepted).
  - Rejected: ledger size 16 385 →
    `MaxTxSizeUTxO (Mismatch {mismatchSupplied = 16385, mismatchExpected = 16384})`.
  - Alonzo+ cross-check: the wire encoding of the accepted transaction is 16 385 bytes.
- **Existing golden data**: NONE (`UTX-74`).

---

## F. UTXO — value conservation

### RUL-18: `ValueNotConservedUTxO` is **equality of two `Value`s**, and the mint is split — positive quantities join `consumed`, negative quantities join `produced` as their absolute value
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: UTXO, all eras; Dijkstra evaluates it batch-wide (RUL-81)
- **Behaviour**: `failureUnless (consumedValue == producedValue)`. There is no
  inclusive side — the two `Value`s must be *equal*, ada component and every asset
  quantity. The terms, from Mary on:
  - `consumed = sumUTxO(inputs ◁ utxo) + inject(refunds + withdrawals) + mint⁺`
    where `mint⁺ = filterMultiAsset (\_ _ -> (> 0)) mint` — **strictly greater than
    zero**, so a zero-quantity mint entry contributes nothing to either side.
  - `produced = sumAllValue(outputs) + inject(fee + totalDeposits) + mint⁻`
    where `mint⁻ = mapMaybeMultiAsset (\_ _ v -> if v < 0 then Just (negate v) else Nothing) mint`.
  Conway adds `<+> inject (txBody ^. treasuryDonationTxBodyL)` to `produced`, and
  `totalDeposits` gains DRep deposits and `numProposals × ppGovActionDeposit`.
  Sharpens `UTX-10`, `FEE-49`.
- **Naive-implementation trap**: adding the whole signed mint to `consumed` (so burns
  appear as negative consumption). The two forms agree on the *ada* balance and on
  totals, but they differ in the `MultiAsset` equality because `MaryValue`'s canonical
  map prunes entries that sum to zero (`FEE-13`) at different points. The second trap is
  forgetting the Conway `treasuryDonation` term on the `produced` side.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:520-526`;
  `eras/mary/impl/src/Cardano/Ledger/Mary/UTxO.hs:72-81`
  ```haskell
  getConsumedMaryValue pp lookupStakingDeposit utxo txBody =
    consumedValue <> MaryValue mempty mintedMultiAsset
    where
      mintedMultiAsset = filterMultiAsset (\_ _ -> (> 0)) $ txBody ^. mintTxBodyL
  ```
  `eras/mary/impl/src/Cardano/Ledger/Mary/UTxO.hs:93-97` (`burnedMultiAssets`);
  `eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:115-117`.
- **Consequence if wrong**: accepts a transaction the network rejects — the worst class
  of divergence, because it mints or destroys ada.
- **Test vector**: one input worth `Coin 10_000_000`, no withdrawals, no certificates,
  fee `200_000`, one output.
  - Accepted: output value `Coin 9_800_000` (`10_000_000 == 9_800_000 + 200_000`).
  - Rejected: output `9_800_001` →
    `ValueNotConservedUTxO (Mismatch {mismatchSupplied = <consumed 10000000>, mismatchExpected = <produced 10000001>})`.
  - Rejected: output `9_799_999`.
  - Mint sign case: same transaction with `mint = {P.A ↦ +5, P.B ↦ -3}` and an input
    holding 3 of `P.B`. Consumed gains `{P.A ↦ 5}`; produced gains `{P.B ↦ 3}`. The
    output must therefore hold `{P.A ↦ 5}` and **no** `P.B` for the equality to hold.
  - Degenerate: `mint = {P.A ↦ 0}` — contributes to neither side. In Conway (pv ≥ 9) a
    zero-quantity mint entry is a **decoder** rejection, not a rule failure (`FEE-10`).
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:322-326`; Conway donation term only in Dijkstra (`UTX-83`).

### RUL-19: A stake credential registered **and** deregistered in the same transaction refunds `ppKeyDeposit`, not the stored deposit — and the fold is order-sensitive
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: value conservation, all eras Shelley → Dijkstra
- **Behaviour**: `shelleyTotalRefundsTxCerts` folds left over the certificate list
  carrying a set `regCreds` of credentials registered *by an earlier certificate in this
  same transaction*. On an unregistration certificate it checks `regCreds` **first**: if
  the credential is there, the refund is the *current* `pp ^. ppKeyDepositL` and the
  credential is removed from the set; only otherwise does it fall through to
  `lookupDeposit cred`, the amount stored at the original registration. So a
  register-then-deregister pair inside one transaction is a no-op on the deposit pot at
  the current parameter, while a deregistration of a previously-registered credential
  refunds whatever was paid then — which can differ if `keyDeposit` changed by
  governance. Sharpens `UTX-11`, `FEE-14`.
- **Naive-implementation trap**: always using the stored deposit. For the same-tx
  register/deregister pair there *is* no stored deposit yet, so the natural
  `Optional.orElse(0)` refunds zero, `produced` exceeds `consumed` by `keyDeposit`, and
  a valid transaction is rejected with `ValueNotConservedUTxO`.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:643-660`
  ```haskell
  accum (!regCreds, !totalRefunds) cert =
    case lookupRegStakeTxCert cert of
      Just k -> (Set.insert k regCreds, totalRefunds)
      Nothing -> case lookupUnRegStakeTxCert cert of
        Just cred
          | Set.member cred regCreds -> (Set.delete cred regCreds, totalRefunds <+> keyDeposit)
          | Just deposit <- lookupDeposit cred -> (regCreds, totalRefunds <+> deposit)
        _ -> (regCreds, totalRefunds)
  ```
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: `ppKeyDeposit = 2_000_000`; credential `c` **not** previously registered.
  - Certificates `[RegTxCert c, UnRegTxCert c]`: deposits `= 2_000_000`,
    refunds `= 2_000_000`, net deposit change `0`. Accepted with input == output + fee.
  - Certificates `[UnRegTxCert c, RegTxCert c]` (reversed): refunds `= 0` (the
    `regCreds` set is still empty when the unregistration is seen, and `lookupDeposit c`
    is `Nothing`), deposits `= 2_000_000`. The transaction must supply 2 000 000 more —
    and DELEG separately rejects it with `StakeKeyNotRegisteredDELEG`.
  - Credential `d` registered in an earlier epoch when `keyDeposit` was `1_000_000`,
    now `ppKeyDeposit = 2_000_000`, certificate `[UnRegTxCert d]`: refund `1_000_000`,
    not 2 000 000.
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/DelegSpec.hs`; the ordering-reversed case is NONE.

### RUL-20: The pool deposit is charged **once per distinct pool id per transaction**, and not at all for a pool already in `psStakePools`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: value conservation, all eras
- **Behaviour**: `numNewRegPoolCerts = Set.size (foldl' addNewPoolIds Set.empty certs)`,
  where a pool id is added only if `not (isRegPoolRegistered sppId || Set.member sppId regPoolIds)`.
  Two `RegPoolTxCert` for the *same* id in one transaction cost one deposit; a
  re-registration of an already-registered pool costs **zero**. There is no refund path
  in this function — pool deposits are returned at POOLREAP, not here (`FEE-15`, `FEE-52`).
  Sharpens `UTX-12`.
- **Naive-implementation trap**: `certs.stream().filter(isRegPool).count() * poolDeposit`,
  which over-charges for duplicates and for re-registrations, so `produced` exceeds
  `consumed` and a valid transaction is rejected.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:625-630`
  ```haskell
  numNewRegPoolCerts = Set.size (F.foldl' addNewPoolIds Set.empty certs)
  addNewPoolIds regPoolIds = \case
    RegPoolTxCert (StakePoolParams {sppId})
      | not (isRegPoolRegistered sppId || Set.member sppId regPoolIds) -> Set.insert sppId regPoolIds
    _ -> regPoolIds
  ```
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: `ppPoolDeposit = 500_000_000`, pool `P` not yet registered.
  - Certificates `[RegPool P]`: deposit 500 000 000. Certificates
    `[RegPool P, RegPool P]` (two registrations, different parameters, same id): deposit
    **still 500 000 000**, not 1 000 000 000.
  - Pool `Q` already in `psStakePools`, certificates `[RegPool Q]`: deposit **0**.
  - The value equation therefore accepts `consumed = outputs + fee + 500_000_000` in the
    first two cases and `consumed = outputs + fee` in the third.
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs` "re-register a pool"; the duplicate-in-one-tx case is NONE.

### RUL-21: Conway's deposit total adds `numProposals × ppGovActionDeposit` and `numRegDRep × ppDRepDeposit`; the proposal count is a **list** length, so duplicate proposals each pay
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Applies to**: value conservation, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `conwayTotalDepositsTxBody = getTotalDepositsTxCerts … <+> conwayProposalsDeposits pp txBody`
  with `conwayProposalsDeposits pp txBody = length (txBody ^. proposalProceduresTxBodyL) <×> pp ^. ppGovActionDepositL`,
  and `conwayDRepDepositsTxCerts pp certs = nDReps <×> depositPerDRep` counting
  `RegDRepTxCert` occurrences. The proposal container is an `OSet`, so structurally
  identical proposals are already deduplicated by the *decoder*; a duplicate certificate,
  by contrast, makes the transaction undecodable from Conway on (`UTX-69`). Sharpens `FEE-49`.
- **Naive-implementation trap**: forgetting either term (the transaction is then
  rejected for `ValueNotConservedUTxO` even though the proposal itself is fine), or
  counting `RegDRep` certificates that the DELEG/GOVCERT rule will reject — the deposit
  is charged regardless of whether GOVCERT accepts the certificate, because both
  predicates run.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:378-391`
  ```haskell
  conwayTotalDepositsTxBody pp isPoolRegisted txBody =
    getTotalDepositsTxCerts pp isPoolRegisted (txBody ^. certsTxBodyL)
      <+> conwayProposalsDeposits pp txBody
  conwayProposalsDeposits pp txBody = numProposals <×> depositPerProposal
  ```
  `eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:878-881`.
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: `ppGovActionDeposit = 100_000_000_000`, `ppDRepDeposit = 500_000_000`,
  one input worth `Coin 300_000_000_000`, fee `200_000`, one output.
  - Two distinct proposals and one `RegDRepTxCert`: deposits
    `= 2 * 100_000_000_000 + 500_000_000 = 200_500_000_000`. Accepted with output
    `= 300_000_000_000 - 200_500_000_000 - 200_000 = 99_499_800_000`.
  - Rejected with output `99_499_800_001` → `ValueNotConservedUTxO`.
  - Degenerate: zero proposals and zero certificates ⇒ deposit term `Coin 0`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs` (accept side, indirectly).
