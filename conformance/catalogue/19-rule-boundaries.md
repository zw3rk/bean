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
- **Deviation**: MUST-INHERIT — exact-equality withdrawal decides acceptance, and `drainAccounts` zeroes the account either way, so a partial withdrawal diverges the ada total permanently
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
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs` (`ShelleyIncompleteWithdrawals`), reject side only; the zero-from-unregistered case is NONE.

### RUL-02: Conway `ConwayTreasuryValueMismatch` is exact equality against the **chain-account** treasury, and is skipped entirely for a phase-2-invalid transaction
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — whether the treasury is compared pre- or post-donation decides acceptance of every Conway donation transaction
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
- **Deviation**: MUST-INHERIT — the hardcoded 204,800 and the double-counted shared script decide acceptance at exactly one byte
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
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/LedgerSpec.hs:56-77` (`it "TxRefScriptsSizeTooBig"`) — it builds `n = maxRefScriptSizePerTx `div` size + 1` reference inputs, so it lands *past* the bound, not one byte over it; the exactly-204 800 accept side and the duplicate-script case are NONE.

### RUL-04: `ConwayWdrlNotDelegatedToDRep` fires only at pv ≥ 10, is keyed on **key-hash** accounts only, and reads the pre-CERTS account state
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the pv-10 gate and the key-hash-only keying decide whether a withdrawal is accepted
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
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/LedgerSpec.hs` and `.../Imp/CertsSpec.hs` (`ConwayWdrlNotDelegatedToDRep`); the script-credential accept case is NONE.

### RUL-05: At pv 11 the withdrawal check, the drain and the DRep-expiry bumps move from CERTS to LEDGER — the failure constructor changes, and so does the order relative to the certificates
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the pv-11 constructor split is CBOR-serialised into `ApplyTxError` and read by node-to-client clients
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
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/CertsSpec.hs` (both `WithdrawalsNotInRewardsCERTS` and `ConwayIncompleteWithdrawals`) — reject side at both versions.

---

## B. UTXO — validity interval and time

### RUL-06: Shelley `ttl` is `ttl >= slot` — **inclusive**, and the source comment says the opposite
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — `ttl == slot` is accepted, so an exclusive port rejects the legal minimal `ttl` a wallet sets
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
- **Deviation**: MUST-INHERIT — the inclusive lower and exclusive upper end decide acceptance at the two boundary slots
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
- **Deviation**: MUST-INHERIT — rejecting an unsatisfiable interval at decode time replaces `OutsideValidityIntervalUTxO` with a decoder error, which clients read and which rejects a whole block as malformed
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
- **Deviation**: MUST-INHERIT — the redeemer-and-`SJust` gate decides whether `OutsideForecast` fires at all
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
- **Deviation**: MUST-INHERIT — the empty-spending-input test is the accept/reject boundary, and it is never relaxed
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
- **Deviation**: MUST-INHERIT — the set difference decides which inputs resolve, and an output the transaction creates must not be spendable by it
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
- **Deviation**: MUST-INHERIT — `minFee <= txFee` accepts equality, so a strict port rejects an exactly-funded transaction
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
- **Deviation**: MUST-INHERIT — the one-byte gap from the wire size shifts both the fee boundary and the `maxTxSize` boundary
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
- **Deviation**: MUST-INHERIT — the `Word32` multiply and the flat term added after it fix `minFee` to the lovelace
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
- **Deviation**: MUST-INHERIT — ceiling on the combined mem+steps cost, not per term, sets the script fee exactly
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
- **Deviation**: MUST-INHERIT — the per-tier floor makes the price jump at exactly 25,601 bytes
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
- **Existing golden data**: `eras/conway/impl/test/Main.hs:60-63`
  ```haskell
  let step = 25600
  map (tierRefScriptFee 1.5 step 15) [0, step .. 204800]
    `shouldBe` map Coin [0, 384000, 960000, 1824000, 3120000, 5064000, 7980000, 12354000, 18915000]
  ```
  — a golden list at **multiples of the stride only** (and with multiplier 1.5, not the
  production 1.2). It confirms `25_600 ↦ 384_000`; the `25_599` and `25_601` neighbours,
  where the floor and the tier switch actually bite, are NONE. `:57-59` additionally
  pins the multiplier-1 case to `Coin (floor (size * baseFee))`.

---

## E. UTXO — transaction size

### RUL-17: `MaxTxSizeUTxO` is `txSize <= maxTxSize` with both sides `Word32`, and the compared size is the one from RUL-13
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — `<=` on two `Word32` sizes decides acceptance at exactly `maxTxSize`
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
- **Deviation**: MUST-INHERIT — the mint split decides value conservation, which is where ada is created or destroyed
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
- **Deviation**: MUST-INHERIT — the order-sensitive fold decides which refund amount enters the balance equation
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
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/DelegSpec.hs` (registration/deregistration round trip); the ordering-reversed case is NONE.

### RUL-20: The pool deposit is charged **once per distinct pool id per transaction**, and not at all for a pool already in `psStakePools`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — charging once per distinct pool id decides the deposit total the transaction must balance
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
- **Deviation**: MUST-INHERIT — the list-length proposal count decides the deposit total in conservation, so duplicates each pay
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

---

## G. UTXO — outputs

### RUL-22: Shelley `OutputTooSmallUTxO` is a strict `<` on the **ada component only**, against a flat `ppMinUTxOValue`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — strict `<` on the ada component decides acceptance at exactly `ppMinUTxOValue`
- **Applies to**: UTXO, Shelley only (pv 2)
- **Behaviour**: `filter (\txOut -> txOut ^. coinTxOutL < getMinCoinTxOut pp txOut)`, and
  for Shelley `getMinCoinTxOut pp _ = pp ^. ppMinUTxOValueL`. The comparison reads
  `coinTxOutL`, so it is a plain `Coin` comparison; equality is **accepted**. The value
  is a constant that does not depend on the output at all. A zero-value output is
  rejected whenever `ppMinUTxOValue > 0`, and **accepted** when `ppMinUTxOValue == 0`.
- **Naive-implementation trap**: `<=`, which rejects an output sitting exactly at the
  minimum — precisely where wallets place change.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:542-545`
  ```haskell
  outputsTooSmall =
    filter
      (\txOut -> txOut ^. coinTxOutL < getMinCoinTxOut pp txOut)
      (toList outputs)
  ```
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxOut.hs:94`.
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: `ppMinUTxOValue = 1_000_000`.
  - Accepted: output of exactly `Coin 1_000_000` (largest rejected is one below).
  - Rejected: `Coin 999_999` → `OutputTooSmallUTxO [txOut]`.
  - Degenerate: `ppMinUTxOValue = 0` ⇒ an output of `Coin 0` is accepted.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:546` — `OutputTooSmallUTxO [mkBasicTxOut bobAddr (Coin 1)]`; reject side only, far from the boundary.

### RUL-23: Allegra/Mary use `Val.pointwise (<)`, which for any output holding a positive token is **always false** — the min-ada check silently does not apply to multi-asset outputs in the current source
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: REPORT-UPSTREAM — the ungated 2022 refactor to `Val.pointwise (<)` left the Allegra/Mary min-ada check unable to fire for multi-asset outputs, so current source no longer describes the Mary chain (see FEE-46); implement the historical form and report the missing gate
- **Applies to**: UTXO, Allegra (pv 3) and Mary (pv 4)
- **Behaviour**: `Val.pointwise (<) v (Val.inject (getMinCoinTxOut pp txOut))` expands,
  for `MaryValue`, to `p c d && CM.pointwise (CM.pointwise p) x y` with `y = Map.empty`.
  `CanonicalMaps.pointwise p m@Bin{} Tip = all (`p` zeroC) m`, so the multi-asset part
  requires **every asset quantity to be `< 0`**. Quantities inside a decoded `TxOut`
  value are `Word64`-derived and hence non-negative (`FEE-12`), so the conjunct is false
  and the failure never fires for a multi-asset output. For an *ada-only* output both
  maps are `Tip` and `pointwise _ Tip Tip = True`, so the check reduces to `c < mv` and
  works. Sharpens `UTX-13`, `FEE-46`; that entry records that mainnet's Mary ran the
  strict form, so this is a source-tree/historical divergence.
- **Naive-implementation trap**: implementing the *documented* semantics
  ("value ≥ scaledMinDeposit"), which rejects multi-asset outputs the current source
  accepts. Which behaviour is correct depends on whether you are replaying mainnet
  history or matching this source tree — decide explicitly and record it.
- **Evidence**: `eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:278-284`
  ```haskell
  outputsTooSmall =
    filter
      ( \txOut ->
          let v = txOut ^. valueTxOutL
           in Val.pointwise (<) v (Val.inject $ getMinCoinTxOut pp txOut)
      )
      (Map.elems outputs)
  ```
  `libs/cardano-data/src/Data/CanonicalMaps.hs:104-110`;
  `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:230-231`.
- **Consequence if wrong**: rejects a transaction this source tree accepts (if you
  implement the intended rule), or accepts one mainnet's Mary rejected (if you copy the
  current source and replay history).
- **Test vector**: Mary, `ppMinUTxOValue = 1_000_000`, output holding
  `MaryValue (Coin 1) (MultiAsset {P ↦ {"" ↦ 1}})`.
  - `scaledMinDeposit` for that value: `representationSize = 1*12 + 1*28 + 0 = 40`;
    `roundupBytesToWords 40 = 5`; `repOverhead = 4 + 1 + 1 = 6`; `size v = 11`;
    `utxoEntrySizeWithoutVal = 6 + 14 + 7 = 27`;
    `coinsPerUTxOWord = quot 1_000_000 27 = 37_037`;
    `max 1_000_000 (37_037 * (27 + 11)) = 1_407_406`.
  - **Current source**: the output holding `Coin 1` is **accepted** — the predicate
    cannot fire.
  - **Intended/mainnet-historical rule**: largest rejected `Coin 1_407_405`, smallest
    accepted `Coin 1_407_406`.
  - Ada-only control: output of `Coin 999_999` is rejected in both readings; `Coin 1_000_000` accepted.
- **Existing golden data**: `eras/mary/test-suite` legacy examples only (`UTX-79`).

### RUL-24: Alonzo `OutputTooSmallUTxO` is `not (Val.pointwise (>=) v (inject minCoin))`, which is `coin(v) < minCoin` for any decodable value — and `minCoin = utxoEntrySize × coinsPerUTxOWord`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — `not (Val.pointwise (>=))` reduces to `coin(v) < minCoin` and sets the Alonzo boundary exactly
- **Applies to**: UTXO, Alonzo (pv 5–6)
- **Behaviour**: the multi-asset conjunct is `all (>= 0)` over every asset quantity,
  which always holds, so the effective predicate is `coin v < minCoin` — equality
  accepted. `minCoin = utxoEntrySize txOut * cpw` where
  `utxoEntrySize = 27 + Val.size v + dataHashSize dh`, `dataHashSize SNothing = 0`,
  `dataHashSize (SJust _) = 10`, and `Val.size` for an ada-only `MaryValue` is the
  hardcoded `2` (documented as *wrong for Mary*, correct only from Alonzo — `FEE-05`).
  All arithmetic is `Integer`. Sharpens `FEE-02`, `FEE-54`.
- **Naive-implementation trap**: computing `utxoEntrySize` from the serialised output
  length (the Babbage formula), which gives a completely different number in Alonzo.
  The second trap is omitting the flat `+10` for an output that carries a datum **hash**
  — a 10-word surcharge, `344_820` lovelace at `coinsPerUTxOWord = 34482`.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:411-418`
  ```haskell
  outputsTooSmall =
    filter
      ( \txOut ->
          let v = txOut ^. valueTxOutL
           in not $ Val.pointwise (>=) v (Val.inject $ getMinCoinTxOut pp txOut)
      )
  ```
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxOut.hs:372-374, 508-519`;
  `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:263-265`.
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: `coinsPerUTxOWord = 34_482` (Alonzo mainnet).
  - Ada-only output, no datum hash: `utxoEntrySize = 27 + 2 + 0 = 29`;
    `minCoin = 29 * 34_482 = 999_978`.
    Accepted: `Coin 999_978`. Rejected: `Coin 999_977` → `OutputTooSmallUTxO [txOut]`.
  - Ada-only output **with** a datum hash: `27 + 2 + 10 = 39`;
    `minCoin = 39 * 34_482 = 1_344_798`. Accepted at 1 344 798, rejected at 1 344 797.
  - One policy, one empty-named asset, no datum hash: `Val.size = 11`;
    `utxoEntrySize = 27 + 11 = 38`; `minCoin = 38 * 34_482 = 1_310_316`.
  - Degenerate: `Coin 0` output is rejected at any positive `coinsPerUTxOWord`;
    accepted when `coinsPerUTxOWord = 0`.
- **Existing golden data**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs`, reject side only.

### RUL-25: Babbage/Conway/Dijkstra min-UTxO is `(160 + sizedSize txOut) × coinsPerUTxOByte`, where `sizedSize` is the byte span of the output **as it arrived on the wire**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the wire byte span times `coinsPerUTxOByte` is the exact minimum the output must hold
- **Applies to**: UTXO (Babbage pv 7 → Dijkstra pv 12) and SUBUTXO (Dijkstra)
- **Behaviour**: `babbageMinUTxOValue pp sizedTxOut = Coin $ fromIntegral (160 + sizedSize sizedTxOut) * fromIntegral cpb`.
  The rule receives `f (Sized (TxOut era))` and uses `getMinCoinSizedTxOut`, so the size
  is the **recorded decode span**, never a re-serialisation — two byte-different but
  semantically equal encodings of the same output therefore have different minimums
  (`FEE-03`, `FEE-47`). `160` is a hardcoded memory-overhead approximation, not a
  parameter. The comparison is again `not (Val.pointwise (>=) v (inject minSize))`,
  i.e. `coin v < minCoin`, equality accepted. Note the failure constructor is
  `BabbageOutputTooSmallUTxO`, a **different** constructor from Alonzo's
  `OutputTooSmallUTxO`, and it carries `[(TxOut, Coin)]` rather than `[TxOut]`.
- **Naive-implementation trap**: re-serialising the `TxOut` to measure it. For a
  canonically-encoded output this coincides; for one that arrived with a non-minimal
  integer encoding, an indefinite-length map, or a legacy Babbage array shape, it does
  not — and the transaction is then accepted or rejected on the wrong number. The
  second trap: raising the output's ada value to satisfy the bound can itself grow the
  output's byte length and raise the bound (a 5-byte uint becoming a 9-byte uint adds
  4 bytes ⇒ `4 × cpb` more), so the fixpoint must be iterated.
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:674-681`
  ```haskell
  babbageMinUTxOValue pp sizedTxOut =
    Coin $ fromIntegral (constantOverhead + sizedSize sizedTxOut) * fromIntegral cpb
    where
      CoinPerByte (CompactCoin cpb) = pp ^. ppCoinsPerUTxOByteL
      -- 160 = 20 words * 8bytes
  ```
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:323-338`.
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: `coinsPerUTxOByte = 4_310`, a simple key-address ada-only output whose
  decode span is 39 bytes.
  - `minCoin = (160 + 39) * 4_310 = 199 * 4_310 = 857_690`.
  - Accepted: `Coin 857_690` (largest rejected is one below; both values encode as the
    same 5-byte CBOR uint, so the span stays 39).
  - Rejected: `Coin 857_689` →
    `BabbageOutputTooSmallUTxO [(txOut, Coin 857690)]`.
  - Fixpoint case: an output whose ada value is `4_294_967_295` (5-byte uint, span 39)
    needs 857 690; raising it to `4_294_967_296` makes the uint 9 bytes, span 43,
    minimum `(160+43)*4310 = 874_930` — still satisfied, but an implementation that
    computes the minimum from the *old* span and then writes a larger value must
    re-check.
  - Degenerate: `coinsPerUTxOByte = 0` ⇒ every output including `Coin 0` is accepted.
- **Existing golden data**: `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxoSpec.hs:52` — `BabbageOutputTooSmallUTxO [(txOut, getMinCoinTxOut pp txOut)]`; reject side only.

### RUL-26: `OutputTooBigUTxO` is `serialisedValueSize > maxValSize` — **strictly greater** rejects; Allegra/Mary use a hardcoded 4 000 and Alonzo+ the protocol parameter
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — strictly-greater rejection means exactly `maxValSize` is still accepted
- **Applies to**: UTXO, Allegra (pv 3) → Dijkstra (pv 12); SUBUTXO in Dijkstra
- **Behaviour**: Allegra/Mary: `BSL.length (serialize version v) > maxValSize` with
  `maxValSize = 4000 :: Int64` **written into the rule**, not a parameter (`FEE-07`).
  Alonzo and later: `serSize > pp ^. ppMaxValSizeL`, where `serSize = BSL.length (serialize (pvMajor protVer) v)`.
  In both cases the measured thing is the **re-serialised `Value` alone** — not the
  whole `TxOut`, and not `Val.size` (the word-count used for min-UTxO), which is a
  completely unrelated notion of "size" (`FEE-08`). Equality is **accepted**. Allegra/
  Mary report `[TxOut]`; Alonzo+ report `[(Int, Int, TxOut)]` (actual, limit, output);
  the Allegra→Conway injection pads with `(0,0,_)`.
- **Naive-implementation trap**: measuring the `TxOut` rather than the `Value`, or
  reusing `Val.size`. Also: the serialisation uses the **current protocol major**, so a
  `Value` containing a zero-quantity asset is pruned before encoding at pv < 9 and
  rejected outright at pv ≥ 9 — the same bytes can pass at pv 8 and fail at pv 9 for a
  different reason (`FEE-53`).
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:438-444`
  ```haskell
  accum ans txOut =
    let v = txOut ^. valueTxOutL
        serSize = fromIntegral $ BSL.length $ serialize (pvMajor protVer) v
     in if serSize > maxValSize then (fromIntegral serSize, fromIntegral maxValSize, txOut) : ans else ans
  ```
  `eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:257-265`
  (`maxValSize = 4000 :: Int64`).
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**: Alonzo+, `ppMaxValSize = 5_000`.
  - Accepted: a `Value` whose CBOR encoding is exactly 5 000 bytes.
  - Rejected: 5 001 bytes → `OutputTooBigUTxO [(5001, 5000, txOut)]`.
  - Mary: the identical `Value` at 4 000 bytes is accepted, at 4 001 rejected, and
    **`ppMaxValSize` is ignored entirely** — set it to 100 000 and the bound is still
    4 000.
  - Independent hard cap: `isMultiAssetSmallEnough` requires
    `44 * (total asset entries) + 28 * (number of policies) <= 65535`, asserted at
    `CompactValue` construction (`FEE-09`). With one policy and `n` assets, the largest
    accepted `n` is `⌊(65535 - 28)/44⌋ = 1488`; `n = 1489` gives `65_544 > 65_535`.
- **Existing golden data**: `eras/mary/test-suite` legacy example (`UTX-79`); no boundary test.

### RUL-27: `OutputBootAddrAttrsTooBig` measures the derivation-path plus **unknown** attribute bytes and rejects at `> 64`
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the `> 64` boundary on derivation-path plus unknown attribute bytes decides acceptance of a Byron output
- **Applies to**: UTXO, all eras (Shelley reports it directly; Allegra+ inject it)
- **Behaviour**: `bootstrapAddressAttrsSize addr > 64`. The measured quantity is *not*
  the full Byron address attribute map: the network-magic attribute is excluded, and
  only the derivation path and any unrecognised attributes are counted. Equality at 64
  is **accepted**. Non-bootstrap outputs are skipped by the `case … of Just addr / _ -> False`.
  Sharpens `UTX-14`, `UTX-71`.
- **Naive-implementation trap**: measuring the whole serialised attribute map, which
  includes the 2–5 byte network magic on testnets and therefore rejects addresses the
  network accepts on testnet while agreeing on mainnet — a divergence that only shows up
  off mainnet.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:558-565`
  ```haskell
  outputsAttrsTooBig =
    filter
      ( \txOut -> case txOut ^. bootAddrTxOutF of
          Just addr -> bootstrapAddressAttrsSize addr > 64
          _ -> False
      )
  ```
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: a Byron output address with a derivation path of exactly 64 counted
  bytes and no unknown attributes.
  - Accepted: 64.
  - Rejected: 65 → `OutputBootAddrAttrsTooBig [txOut]`.
  - Skipped: a Shelley-era output at any size — the predicate returns `False` for
    non-bootstrap addresses.
- **Existing golden data**: NONE anywhere in the repository (`UTX-71`).

### RUL-28: The three network-id checks are **separate predicates** with different constructors, and an absent `txNetworkId` is always accepted
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — an absent `txNetworkId` must be accepted, and each of the three checks reports its own client-visible constructor
- **Applies to**: UTXO, all eras (the third from Alonzo)
- **Behaviour**: (1) `validateWrongNetwork` filters outputs by `getNetwork a /= netId`
  and reports `WrongNetwork netId [addrs]`; (2) `validateWrongNetworkWithdrawal` filters
  withdrawal keys by `aaNetworkId a /= netId` and reports `WrongNetworkWithdrawal netId [accountAddrs]`;
  (3) `validateWrongNetworkInTxBody` is `SNothing -> pure ()` / `SJust bid -> netId == bid`,
  reporting `WrongNetworkInTxBody (Mismatch bid netId)`. A transaction with **no**
  `networkId` field is fine at any network. The `netId` itself comes from the STS reader
  environment (`asks networkId`), not from the protocol parameters. All three are
  `runTestOnSignal` from Alonzo on, so they are **skipped on mempool re-application**
  (`UTX-05`). Sharpens `UTX-25`, `UTX-78`.
- **Naive-implementation trap**: fusing them into one check, which changes the reported
  failure set; or defaulting an absent `txNetworkId` to the node's network and then
  comparing, which is a no-op here but diverges if the default is ever wrong.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:486-492`,
  `:502-508`; `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:454-459`
  ```haskell
  validateWrongNetworkInTxBody netId txBody =
    case txBody ^. networkIdTxBodyL of
      SNothing -> pure ()
      SJust bid -> failureUnless (netId == bid) $ WrongNetworkInTxBody Mismatch {...}
  ```
- **Consequence if wrong**: rejects a transaction the network accepts (an absent field
  treated as a mismatch), or reports the wrong constructor.
- **Test vector**: node on `Testnet`.
  - Accepted: `txNetworkId = SNothing`, all outputs and withdrawals on Testnet.
  - Accepted: `txNetworkId = SJust Testnet`.
  - Rejected: `txNetworkId = SJust Mainnet` → `WrongNetworkInTxBody (Mismatch Mainnet Testnet)`
    — **and nothing else**, if outputs and withdrawals are on Testnet.
  - Rejected: one Mainnet output plus one Mainnet withdrawal, `txNetworkId = SNothing` ⇒
    **two** failures, `WrongNetwork Testnet [addr]` and `WrongNetworkWithdrawal Testnet [acct]`.
- **Existing golden data**: NONE before Dijkstra for (1) and (2) (`UTX-78`).

---

## H. UTXO — collateral

### RUL-29: The whole collateral block is gated on a **non-empty redeemer map**, and in Dijkstra on the redeemers of the *batch*
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the non-empty-redeemer gate decides whether collateral is demanded at all
- **Applies to**: UTXO, Alonzo (pv 5) → Dijkstra (pv 12)
- **Behaviour**: `feesOK` Part 2 is
  `unless (null $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL) $ validateCollateral …`.
  Zero redeemers ⇒ `ScriptsNotPaidUTxO`, `InsufficientCollateral`,
  `CollateralContainsNonADA`, `IncorrectTotalCollateralField` and `NoCollateralInputs`
  are **all skipped** — even if the transaction supplies collateral inputs. The
  boundary is the *count of redeemers*: 0 skips, 1 enforces. Note the gate is on the
  redeemer **map being non-empty**, not on the execution units being non-zero, so a
  redeemer with `ExUnits 0 0` still turns the block on. `TooManyCollateralInputs`
  (RUL-33) is outside the gate and always runs. In Dijkstra the gate widens to
  `hasRedeemers tx || any hasRedeemers (subTransactions)`. Sharpens `UTX-18`, `FEE-24`, `FEE-51`.
- **Naive-implementation trap**: gating on `totExUnits /= 0` (the comment in the Alonzo
  source says "If the total ExUnits are 0 in both Memory and Steps, no further part
  needs to be checked", which the code does **not** do), or gating on
  "the transaction has Plutus scripts". Both change the verdict for a transaction with a
  zero-cost redeemer and no collateral.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:312-314`
  ```haskell
  , -- Part 2: (txrdmrs tx ≠ ∅ ⇒ validateCollateral)
    unless (null $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL) $
      validateCollateral pp txBody utxoCollateral
  ```
  Dijkstra: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:308-316`.
- **Consequence if wrong**: accepts a transaction the network rejects (missing
  collateral on a script transaction), or rejects one it accepts (demanding collateral
  from a redeemer-less transaction).
- **Test vector**: transaction with `collateralInputs = {}` and `fee = 200_000`.
  - Accepted: redeemer map empty. No collateral failure of any kind.
  - Rejected: redeemer map `{ Spending 0 ↦ (datum, ExUnits 0 0) }` ⇒
    `NoCollateralInputs` **and** `InsufficientCollateral (DeltaCoin 0) (Coin 300000)`
    (at `collateralPercentage = 150`) — two failures from one added redeemer.
  - Dijkstra: top-level transaction with zero redeemers but one sub-transaction with one
    redeemer ⇒ the collateral block runs on the **top-level** transaction's collateral.
- **Existing golden data**: NONE for the zero-`ExUnits` redeemer case.

### RUL-30: `InsufficientCollateral` is a **cross-multiplication** `balance × 100 >= fee × collateralPercentage`, and the number in the failure is a *ceiling division* that agrees with it
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — cross-multiplication fixes the collateral boundary where a divided figure would round
- **Applies to**: UTXO, Alonzo (pv 5) → Dijkstra (pv 12)
- **Behaviour**: `Val.scale (100 :: Int) bal >= Val.scale collPerc (toDeltaCoin txfee)`.
  No division, therefore no rounding, therefore no lost lovelace. The reported required
  amount is `rationalToCoinViaCeiling ((fromIntegral collPerc * unCoin txfee) %. knownNonZero @100)`
  — `Coin . ceiling`. The two agree exactly: `bal*100 >= fee*p` ⟺ `bal >= ceil(fee*p/100)`
  for integers. `bal` is a `DeltaCoin`, i.e. **signed**; the Alonzo form uses the gross
  collateral input sum, the Babbage+ form uses the net balance (RUL-31). Sharpens
  `UTX-19`, `FEE-22`.
- **Naive-implementation trap**: `bal >= fee * collPerc / 100` with Java integer
  division, which **floors** and therefore accepts a collateral one lovelace short.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:356-363`
  ```haskell
  validateInsufficientCollateral pp txBody bal =
    failureUnless (Val.scale (100 :: Int) bal >= Val.scale collPerc (toDeltaCoin txfee)) $
      InsufficientCollateral bal $
        rationalToCoinViaCeiling $ (fromIntegral collPerc * unCoin txfee) %. knownNonZero @100
  ```
  `libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:144-145`.
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**: `collateralPercentage = 150`.
  - `fee = 200_000` ⇒ required `ceil(300_000) = 300_000`.
    Accepted: collateral balance `300_000` (`30_000_000 >= 30_000_000`).
    Rejected: `299_999` → `InsufficientCollateral (DeltaCoin 299999) (Coin 300000)`.
  - **Rounding-sensitive case**: `fee = 1` ⇒ `ceil(1.5) = 2`.
    Accepted: balance `2` (`200 >= 150`).
    Rejected: balance `1` (`100 >= 150` is false) → `InsufficientCollateral (DeltaCoin 1) (Coin 2)`.
    Java integer division `1 * 150 / 100 = 1` would **accept** balance 1. This is the
    single most likely place for a Java implementation to diverge on a script transaction.
  - Degenerate: `fee = 0` ⇒ required 0; balance `0` accepted (`0 >= 0`), but
    `NoCollateralInputs` still fires if the collateral set is empty.
- **Existing golden data**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:117` — `InsufficientCollateral (toDeltaCoin collateral) expectedCollateral`; reject side only.

### RUL-31: From Babbage the collateral balance is **net of the collateral return**, and the same net figure is both the sufficiency input and the fee taken on a phase-2 failure
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the net figure is both the sufficiency input and the fee taken on a phase-2 failure, so it moves the ada pot
- **Applies to**: UTXO/UTXOS, Babbage (pv 7) → Dijkstra (pv 12)
- **Behaviour**: `collAdaBalance txBody utxoCollateral = toDeltaCoin (colbal <-> collateralReturn.coin)`
  when the return is `SJust`, otherwise `colbal`. This single `DeltaCoin`:
  (a) feeds `validateInsufficientCollateral` (RUL-30); (b) is compared for equality with
  `totalCollateral` (RUL-32); (c) becomes the fee actually collected on
  `Phase2Invalid` — `utxosFees <> Coin collateralFees`. `<->` on `Coin` is exact
  subtraction over `Integer`, so a return larger than the collateral inputs yields a
  **negative** balance, which then fails RUL-30 rather than wrapping. Sharpens `UTX-21`,
  `UTX-27`, `FEE-23`, `FEE-25`.
- **Naive-implementation trap**: using the gross collateral sum (the Alonzo semantics),
  which accepts a transaction whose return output takes back too much. In Java, holding
  the balance in an unsigned type turns the negative case into a huge positive and
  accepts it.
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/Collateral.hs:36-41`
  ```haskell
  collAdaBalance txBody utxoCollateral = toDeltaCoin $
    case txBody ^. collateralReturnTxBodyL of
      SNothing -> colbal
      SJust txOut -> colbal <-> (txOut ^. coinTxOutL @era)
    where colbal = sumAllCoin utxoCollateral
  ```
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:492-502`.
- **Consequence if wrong**: accepts a transaction the network rejects, and on phase-2
  failure collects the wrong fee, which diverges the ada pot permanently.
- **Test vector**: `collateralPercentage = 150`, `fee = 200_000`, collateral inputs
  summing to `Coin 5_000_000`.
  - Accepted: `collateralReturn = SJust (txOut with Coin 4_700_000)` ⇒ net `300_000`
    (largest return that still passes).
  - Rejected: return `Coin 4_700_001` ⇒ net `299_999` →
    `InsufficientCollateral (DeltaCoin 299999) (Coin 300000)`.
  - Rejected: return `Coin 5_000_001` ⇒ net `DeltaCoin (-1)`; `-100 >= 30_000_000` is
    false → the same constructor with a **negative** supplied value.
  - On `Phase2Invalid` with the accepted case, the fee pot grows by `300_000`, not by
    `5_000_000`, and a new UTxO entry appears at `TxIn (txId) (fromIntegral |outputs|)`.
- **Existing golden data**: `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:178` (`IncorrectTotalCollateralField`); the negative-net case is NONE.

### RUL-32: `IncorrectTotalCollateralField` is exact equality between the **net** balance and the declared `totalCollateral`; an absent field skips the check
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — exact equality against the declared `totalCollateral` decides acceptance, and an absent field skips it
- **Applies to**: UTXO, Babbage (pv 7) → Dijkstra (pv 12)
- **Behaviour**: `SNothing -> pure ()`, `SJust tc -> failureUnless (bal == toDeltaCoin tc)`.
  There is no inclusive side. The compared `bal` is the *net* figure of RUL-31, so the
  declared value must equal `collateralInputs − collateralReturn`, not the gross sum.
- **Naive-implementation trap**: comparing against the gross collateral sum; or treating
  `SNothing` as "0" and then requiring the balance to be zero.
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:312-315`
  ```haskell
  validateCollateralEqBalance bal txcoll =
    case txcoll of
      SNothing -> pure ()
      SJust tc -> failureUnless (bal == toDeltaCoin tc) (IncorrectTotalCollateralField bal tc)
  ```
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: collateral inputs `5_000_000`, return `4_000_000` ⇒ net `1_000_000`.
  - Accepted: `totalCollateral = SJust (Coin 1_000_000)`.
  - Accepted: `totalCollateral = SNothing`.
  - Rejected: `SJust (Coin 5_000_000)` (the gross figure) →
    `IncorrectTotalCollateralField (DeltaCoin 1000000) (Coin 5000000)`.
  - Rejected: `SJust (Coin 999_999)` and `SJust (Coin 1_000_001)` alike.
- **Existing golden data**: `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:178` — `IncorrectTotalCollateralField (DeltaCoin 3_000_000) (Coin 1_000_000)`; reject side only.

### RUL-33: `TooManyCollateralInputs` is `<=` on a `Word16` count of a **`Set TxIn`**, so duplicate collateral inputs cannot inflate it, and the check runs even with zero redeemers
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — `<=` accepts exactly `maxCollateralInputs`, and the check runs even with zero redeemers
- **Applies to**: UTXO, Alonzo (pv 5) → Dijkstra (pv 12). **Absent from the current Alonzo transition** — see `UTX-17`; it is called from Babbage's `babbageUtxoValidation` and Dijkstra's transition, and was enforced throughout mainnet's Alonzo.
- **Behaviour**: `failureUnless (numColl <= maxColl)` with
  `numColl = fromIntegral . Set.size $ txBody ^. collateralInputsTxBodyL :: Word16` and
  `maxColl = pp ^. ppMaxCollateralInputsL :: Word16`. Inclusive accept at equality. The
  count is a **set** size — the CBOR decoder for the collateral field yields a `Set TxIn`,
  so a repeated `TxIn` on the wire collapses and there is no duplicate-inflation trap
  here (`FEE-43`). This predicate sits outside the redeemer gate of RUL-29.
- **Naive-implementation trap**: counting the decoded *list* length in Java rather than
  the distinct set, which rejects a transaction the network accepts.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:489-495`
  ```haskell
  validateTooManyCollateralInputs pp txBody =
    failureUnless (numColl <= maxColl) $
      TooManyCollateralInputs Mismatch {mismatchSupplied = numColl, mismatchExpected = maxColl}
    where
      maxColl, numColl :: Word16
      maxColl = pp ^. ppMaxCollateralInputsL
      numColl = fromIntegral . Set.size $ txBody ^. collateralInputsTxBodyL
  ```
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: `maxCollateralInputs = 3`.
  - Accepted: 3 distinct collateral `TxIn`s.
  - Rejected: 4 distinct → `TooManyCollateralInputs (Mismatch {mismatchSupplied = 4, mismatchExpected = 3})`.
  - Accepted: 4 collateral entries on the wire of which two are identical ⇒ set size 3.
  - Degenerate: 0 collateral inputs is accepted by *this* predicate (`0 <= 3`);
    `NoCollateralInputs` catches it separately, and only when redeemers are present.
- **Existing golden data**: NONE (`UTX-73`).

### RUL-34: `NoCollateralInputs` tests the **UTxO-restricted** collateral map, so a collateral input that is not in the UTxO produces *two* failures
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — testing the resolved map rather than the declared set produces the three-failure `ApplyTxError` clients read
- **Applies to**: UTXO, Alonzo (pv 5) → Dijkstra (pv 12)
- **Behaviour**: `failureIf (null utxoCollateral) NoCollateralInputs`, where
  `utxoCollateral = Map.restrictKeys utxo collateral`. It is the *resolved* collateral
  that must be non-empty, not the declared set. A transaction declaring one collateral
  input that does not exist in the UTxO gets `NoCollateralInputs` from here **and**
  `BadInputsUTxO` from RUL-11 (Alonzo checks `inputsAndCollateral`; Babbage+ check
  `allInputs`) **and** `InsufficientCollateral (DeltaCoin 0) …`. Three failures, one
  cause. `ScriptsNotPaidUTxO` reports the same map filtered by `not . vKeyLocked`, so a
  script-locked collateral input is rejected — the address must be a key hash, checked
  via `isKeyHashAddr` / `isKeyHashCompactAddr`.
- **Naive-implementation trap**: testing `collateralInputs.isEmpty()` instead of the
  resolved map, which reports a different (smaller) failure set.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:300-304, 333-335`
  ```haskell
  utxoCollateral = Map.restrictKeys utxo collateral
  …
  , failureIf (null utxoCollateral) NoCollateralInputs
  ```
  `:344-345` (`ScriptsNotPaidUTxO`), `:275-279` (`vKeyLocked`).
- **Consequence if wrong**: different `ApplyTxError` for the same verdict — an interop
  break, and a conformance-test failure on ordered failure lists.
- **Test vector**: redeemers present, `collateralPercentage = 150`, `fee = 200_000`.
  - Accepted: one collateral input, present in the UTxO, key-locked, holding `Coin 300_000`.
  - Rejected: one collateral input **not** in the UTxO ⇒
    `{BadInputsUTxO, NoCollateralInputs, InsufficientCollateral (DeltaCoin 0) (Coin 300000)}`.
  - Rejected: one collateral input present in the UTxO but at a **script** address
    holding `Coin 300_000` ⇒ `ScriptsNotPaidUTxO` only; the sufficiency check passes.
- **Existing golden data**: NONE (`UTX-77`).

### RUL-35: `CollateralContainsNonADA` accepts non-ada collateral from Babbage **iff** the return output absorbs every token exactly, and the reported value is chosen three different ways
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — decides whether token-bearing collateral is accepted, and which value the failure reports
- **Applies to**: UTXO; Alonzo form (pv 5–6) forbids all non-ada; Babbage+ (pv 7–12) allows it conditionally
- **Behaviour**: Alonzo: `failureUnless (areAllAdaOnly collateralTxOuts)` — any token at
  all rejects. Babbage+: accept if
  `(collateralIsAdaOnly && returnIsAdaOnly) || Val.isAdaOnly (collateralBalance <-> returnValue)`.
  So the tokens must net to **exactly zero**, not merely be ≤ the return. The reported
  value is: the collateral balance when there is no return; the *return output's* value
  when the collateral inputs are ada-only but the return is not; and the collateral
  balance otherwise. Sharpens `UTX-20`, `FEE-48`, `UTX-75`.
- **Naive-implementation trap**: checking `returnTokens >= collateralTokens` rather than
  equality; the surplus case is rejected by Haskell.
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:274-307`
  ```haskell
  onlyAdaInCollateral = utxoCollateralAndReturnHaveOnlyAda || allNonAdaIsConsumedByReturn
  allNonAdaIsConsumedByReturn = Val.isAdaOnly totalCollateralBalance
  totalCollateralBalance = case txBody ^. collateralReturnTxBodyL of
    SNothing -> collateralBalance
    SJust retTxOut -> collateralBalance <-> (retTxOut ^. valueTxOutL @era)
  ```
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**: collateral inputs holding `MaryValue (Coin 5_000_000) {P.A ↦ 7}`.
  - Accepted: return output holding `MaryValue (Coin 4_700_000) {P.A ↦ 7}` — net
    `{P.A ↦ 0}`, pruned to empty by the canonical map, so `isAdaOnly` holds.
  - Rejected: return holding `{P.A ↦ 6}` ⇒ net `{P.A ↦ 1}` →
    `CollateralContainsNonADA (MaryValue (Coin 5000000) {P.A ↦ 7})` (the *collateral*
    balance is reported, because the inputs are not ada-only).
  - Rejected: return holding `{P.A ↦ 8}` ⇒ net `{P.A ↦ -1}`; `isAdaOnly` is false for a
    negative entry too.
  - Alonzo control: the accepted case above is **rejected** in Alonzo, which has no
    return output and demands `areAllAdaOnly` of the inputs.
- **Existing golden data**: NONE (`UTX-75`).

### RUL-36: Dijkstra adds `PtrPresentInCollateralReturn` — a *static* check on the collateral return address's staking reference
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — a pointer staking reference in the collateral return is rejected in Dijkstra and accepted before it
- **Applies to**: UTXO, Dijkstra (pv 12) only
- **Behaviour**: `failOnJustStatic` on the pattern
  `SJust collateralReturn` with `Addr _ _ (StakeRefPtr {})`. The boundary is
  categorical, not numeric: a collateral return to an address with `StakeRefPtr` is
  rejected; `StakeRefBase` and `StakeRefNull` are accepted, as is `SNothing`.
  Because it is `failOnJustStatic` it is skipped on mempool re-application (`UTX-62`).
  A *regular* output to a pointer address is still fine — the restriction is on the
  collateral return alone.
- **Naive-implementation trap**: extending the restriction to all outputs, which rejects
  transactions the network accepts. Pointer addresses remain spendable and constructible
  (`UTX-48`).
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:256-261`
  ```haskell
  validateNoPtrInCollateralReturn txBody = do
    let hasCollateralTxOut = do
          SJust collateralReturn <- pure $ txBody ^. collateralReturnTxBodyL
          Addr _ _ (StakeRefPtr {}) <- pure $ collateralReturn ^. addrTxOutL
          Just collateralReturn
    failOnJustStatic hasCollateralTxOut (injectFailure . PtrPresentInCollateralReturn)
  ```
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**:
  - Accepted: `collateralReturn = SNothing`.
  - Accepted: `collateralReturn = SJust (txOut at Addr net pay StakeRefNull)`.
  - Accepted: `collateralReturn = SJust (txOut at Addr net pay (StakeRefBase cred))`.
  - Rejected: `collateralReturn = SJust (txOut at Addr net pay (StakeRefPtr (Ptr 0 0 0)))`
    → `PtrPresentInCollateralReturn txOut`. Note the all-zero pointer, which the lenient
    decoder produces for out-of-range pointers (`UTX-49`), is still a `StakeRefPtr`.
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs:63` — `submitFailingTx tx [injectFailure $ PtrPresentInCollateralReturn ptrOutput]`; reject side only.

---

## I. UTXO — execution units and reference inputs

### RUL-37: `ExUnitsTooBigUTxO` is **componentwise** `<=`, not a comparison of a scalar cost
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — componentwise `<=` accepts `ExUnits` that any scalar comparison rejects
- **Applies to**: UTXO, Alonzo (pv 5) → Dijkstra (pv 12)
- **Behaviour**: `pointWiseExUnits (<=) totalExUnits maxTxExUnits`, which is
  `(mem₁ <= mem₂) && (steps₁ <= steps₂)`. Both components must be within bound; either
  alone over the bound rejects. The summed units are the **declared** ones in the
  redeemer map (`foldMap snd … unRedeemersL`), added as `Natural` with no saturation.
  Sharpens `UTX-23`, `FEE-42`.
- **Naive-implementation trap**: comparing `OrdExUnits` (which exists for the failure
  payload and has a lexicographic-ish ordering) or comparing a derived scalar fee.
  Either accepts a transaction over the bound in one component.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:472-479`
  ```haskell
  validateExUnitsTooBigUTxO pp tx =
    failureUnless (pointWiseExUnits (<=) totalExUnits maxTxExUnits) $
      ExUnitsTooBigUTxO Mismatch {mismatchSupplied = OrdExUnits totalExUnits, mismatchExpected = OrdExUnits maxTxExUnits}
  ```
  `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:152-157`.
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**: `maxTxExUnits = ExUnits {exUnitsMem = 14_000_000, exUnitsSteps = 10_000_000_000}`.
  - Accepted: total `(14_000_000, 10_000_000_000)` — exactly the bound in both components.
  - Rejected: `(14_000_001, 0)` → `ExUnitsTooBigUTxO (Mismatch (OrdExUnits (14000001,0)) (OrdExUnits (14000000,10000000000)))`.
  - Rejected: `(0, 10_000_000_001)`.
  - Degenerate: total `(0, 0)` — a redeemer declaring zero units — is accepted here but
    still switches on the collateral block (RUL-29).
- **Existing golden data**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:88` (reject side).

### RUL-38: `BabbageNonDisjointRefInputs` is enforced at **protocol majors 9 and 10 only** — not in Babbage, not from pv 11
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the majors-9-and-10-only window decides whether overlapping reference inputs are accepted
- **Applies to**: UTXO, Conway pv 9 and pv 10; off at pv ≤ 8 and pv ≥ 11
- **Behaviour**: the check is wrapped in
  `when (pvMajor pv > eraProtVerHigh @BabbageEra && pvMajor pv < natVersion @11)`.
  `eraProtVerHigh @BabbageEra = 8`, so the window is `8 < pv < 11`, i.e. **exactly 9 and
  10**. Inside the window, `inputs ∩ referenceInputs` must be empty. Outside it, an input
  may be both spent and referenced — and `txNonDistinctRefScriptsSize` deliberately
  counts such an input only once (RUL-03). Sharpens `UTX-22`.
- **Naive-implementation trap**: enforcing it "from Conway on", which rejects at pv 11
  a transaction the network accepts. Or enforcing it in Babbage, where the module lives.
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:222-229`
  ```haskell
  disjointRefInputs pp inputs refInputs =
    when
      ( pvMajor (pp ^. ppProtocolVersionL) > eraProtVerHigh @BabbageEra
          && pvMajor (pp ^. ppProtocolVersionL) < natVersion @11 )
      (failureOnNonEmpty common BabbageNonDisjointRefInputs)
    where common = inputs `Set.intersection` refInputs
  ```
- **Consequence if wrong**: rejects a transaction the network accepts (at pv 11), or
  accepts one it rejects (at pv 9/10).
- **Test vector**: `inputs = {i}`, `referenceInputs = {i}` for the same `TxIn i`.
  - Accepted at `pv = 8` (Babbage).
  - Rejected at `pv = 9` and `pv = 10` → `BabbageNonDisjointRefInputs [i]`.
  - Accepted at `pv = 11` and at `pv = 12` (Dijkstra — the Dijkstra transition does not
    call `disjointRefInputs` at all).
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxosSpec.hs` (`BabbageNonDisjointRefInputs`), reject side at pv 9/10.

---

## J. UTXOW

### RUL-39: The auxiliary-data check is a strict four-way case on `(auxDataHash, auxData)`, and each arm has its own constructor
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — each arm's constructor, and the arm that fires two failures, are what `ApplyTxError` carries
- **Applies to**: UTXOW, all eras Shelley → Dijkstra
- **Behaviour**: `(SNothing, SNothing) -> pure ()`; `(SJust mdh, SNothing) -> MissingTxMetadata mdh`;
  `(SNothing, SJust md) -> MissingTxBodyMetadataHash (hashTxAuxData md)`;
  `(SJust mdh, SJust md) ->` *both* `hashTxAuxData md == mdh` (else `ConflictingMetadataHash`)
  *and* `validateTxAuxData cache pv md` (else `InvalidMetadata`). Note the last arm runs
  **both** predicates — a transaction with a wrong hash *and* malformed Plutus scripts in
  its auxiliary data produces two failures. `validateTxAuxData` is `const True` before
  Alonzo, so `InvalidMetadata` is unreachable in Shelley/Allegra/Mary, and from Alonzo it
  examines only the **Plutus** scripts in the auxiliary data — native scripts pass
  unconditionally (`UTX-70`). Sharpens `UTX-37`.
- **Naive-implementation trap**: collapsing the two `SJust`/`SNothing` mismatch arms into
  one "metadata mismatch" failure, or short-circuiting after the hash check.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:443-454`
  ```haskell
  case (txBody ^. auxDataHashTxBodyL, tx ^. auxDataTxL) of
    (SNothing, SNothing) -> pure ()
    (SJust mdh, SNothing) -> failure $ MissingTxMetadata mdh
    (SNothing, SJust md') -> failure $ MissingTxBodyMetadataHash (hashTxAuxData md')
    (SJust mdh, SJust md') -> sequenceA_
      [ failureUnless (hashTxAuxData md' == mdh) $ ConflictingMetadataHash $ Mismatch {...}
      , failureUnless (validateTxAuxData (stAnnTx ^. cacheStAnnTxG) pv md') InvalidMetadata ]
  ```
- **Consequence if wrong**: same verdict, different `ApplyTxError`.
- **Test vector**:
  - Accepted: both absent.
  - Accepted: `auxDataHash = SJust h`, `auxData = SJust d` with `hashTxAuxData d == h`.
  - Rejected: hash present, data absent → `MissingTxMetadata h` (one failure).
  - Rejected: data present, hash absent → `MissingTxBodyMetadataHash (hash d)` (one failure).
  - Rejected: both present, `h` wrong **and** `d` containing a malformed PlutusV3 script
    ⇒ **two** failures, `ConflictingMetadataHash` and `InvalidMetadata`.
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/UtxowSpec.hs` (`MissingTxMetadata`); the two-failure arm is NONE.

### RUL-40: `MIRInsufficientGenesisSigsUTXOW` requires `|genSig| >= quorum` and only when at least one MIR certificate is present
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the `>= quorum` comparison, and firing only when a MIR certificate is present, decide acceptance
- **Applies to**: UTXOW, Shelley (pv 2) → Babbage (pv 8); MIR certificates do not exist from Conway
- **Behaviour**: `not (null mirCerts) ==> Set.size genSig >= fromIntegral coreNodeQuorum`,
  where `genSig = genDelegates ∩ witsKeyHashes` and `genDelegates` are the *delegate*
  key hashes from `dsGenDelegs` (not the genesis keys themselves). Inclusive accept at
  equality. `coreNodeQuorum` is a `Word64` from the reader environment (Shelley genesis
  `updateQuorum`), not a protocol parameter. With zero MIR certificates the implication
  is vacuously true regardless of witnesses.
- **Naive-implementation trap**: counting genesis **keys** rather than their current
  delegates, or using `>` instead of `>=`, which rejects a transaction witnessed by
  exactly a quorum.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:469-482`
  ```haskell
  genDelegates = Set.fromList $ asWitness . genDelegKeyHash <$> Map.elems genMapping
  genSig = Set.intersection genDelegates khAsSet
  … failureUnless (not (null mirCerts) ==> Set.size genSig >= fromIntegral coreNodeQuorum)
      $ MIRInsufficientGenesisSigsUTXOW genSig
  ```
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: 7 genesis delegates, `coreNodeQuorum = 5`, one `MIRCert`.
  - Accepted: exactly 5 distinct genesis-delegate vkey witnesses.
  - Rejected: 4 → `MIRInsufficientGenesisSigsUTXOW <the 4-element set>`.
  - Accepted: 0 genesis witnesses and **no** MIR certificate.
  - Trap case: 5 witnesses by genesis *keys* whose delegates are different hashes ⇒
    `genSig` is empty ⇒ rejected.
- **Existing golden data**: only a trace property (`UTX-80`); no unit assertion.

### RUL-41: Missing vs. extraneous scripts are two separate set differences, and which scripts are validated changes at Babbage
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — which scripts are validated changes at Babbage, and the two set differences decide acceptance
- **Applies to**: UTXOW, all eras
- **Behaviour**: Shelley/Alonzo: `sNeeded \\ sProvided → MissingScriptWitnessesUTXOW`
  and `sProvided \\ sNeeded → ExtraneousScriptWitnessesUTXOW`, both emitted from the same
  `sequenceA_`, so a transaction that is simultaneously missing one script and supplying
  a superfluous one produces **two** failures. Native-script *validation* differs: Shelley
  and Alonzo validate **every** provided native script (`validateFailedNativeScripts`
  filters `scriptsProvided` with no reference to what is needed); Babbage and later
  validate only the **needed** ones (`validateFailedBabbageScripts` intersects with
  `neededHashes`). From Babbage a script supplied in the witness set that is *also*
  reachable as a reference script is `ExtraneousScriptWitnessesUTXOW`. Sharpens
  `UTX-34`, `UTX-35`, `UTX-36`.
- **Naive-implementation trap**: validating all provided native scripts in Babbage,
  which rejects a transaction the network accepts when a supplied-but-unneeded timelock
  happens to be unsatisfied.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:393-396`
  ```haskell
  [ failureOnNonEmptySet (sNeeded `Set.difference` sProvided) MissingScriptWitnessesUTXOW
  , failureOnNonEmptySet (sProvided `Set.difference` sNeeded) ExtraneousScriptWitnessesUTXOW ]
  ```
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:379-384` (all provided);
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:232-244` (needed only).
- **Consequence if wrong**: rejects a transaction the network accepts (Babbage), or
  reports a different failure set.
- **Test vector**: one script input needing hash `h₁`.
  - Accepted: witness set provides exactly `{h₁}`.
  - Rejected: provides `{}` ⇒ `MissingScriptWitnessesUTXOW {h₁}` (one failure).
  - Rejected: provides `{h₂}` ⇒ **two** failures,
    `MissingScriptWitnessesUTXOW {h₁}` and `ExtraneousScriptWitnessesUTXOW {h₂}`.
  - Babbage-only: provides `{h₁, h₂}` where `h₂` is an unneeded timelock requiring a slot
    in the future ⇒ `ExtraneousScriptWitnessesUTXOW {h₂}` only; Alonzo would additionally
    report `ScriptWitnessNotValidatingUTXOW {h₂}`.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:379-403` asserts a two-failure set for the vkey analogue.

### RUL-42: `PPViewHashesDontMatch` becomes `ScriptIntegrityHashMismatch` at exactly pv 11 — same predicate, different constructor and payload
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the pv-11 constructor and its extra payload are CBOR-serialised to clients
- **Applies to**: UTXOW, Alonzo (pv 5) → Dijkstra (pv 12)
- **Behaviour**: the predicate is `suppliedScriptIntegrityHash == computedScriptIntegrityHash`
  — equality of two `StrictMaybe ScriptHash`, so "both absent" is accepted and
  "supplied absent, computed present" is rejected. The constructor is selected by
  `if pvMajor pv < natVersion @11 then PPViewHashesDontMatch mismatch else ScriptIntegrityHashMismatch mismatch expectedScriptIntegrity`,
  and the pv-11 form carries the **original bytes** of the script integrity so a client
  can see what was hashed. Sharpens `UTX-38`.
- **Naive-implementation trap**: emitting one constructor for all versions.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:294-298`
  ```haskell
  failureUnless (suppliedScriptIntegrityHash == computedScriptIntegrityHash) $
    if pvMajor (pp ^. ppProtocolVersionL) < natVersion @11
      then PPViewHashesDontMatch mismatch
      else ScriptIntegrityHashMismatch mismatch expectedScriptIntegrity
  ```
- **Consequence if wrong**: same verdict, different `ApplyTxError`.
- **Test vector**: a transaction with one redeemer, correct datums, `scriptIntegrityHash`
  set to a wrong 32-byte hash `h'`.
  - `pv = 10`: `PPViewHashesDontMatch (Mismatch (SJust h') (SJust h))`.
  - `pv = 11`: `ScriptIntegrityHashMismatch (Mismatch (SJust h') (SJust h)) (SJust <bytes>)`.
  - Accepted at both when `h' == h`.
  - Accepted at both when the transaction has no redeemers, no datums and no cost models
    in play, so both sides are `SNothing`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxowSpec.hs` — both `PPViewHashesDontMatch` and `ScriptIntegrityHashMismatch` appear; reject side only.

### RUL-43: `hasExactSetOfRedeemers` is a **symmetric difference**, so a redeemer for a native script is "extra" and a missing one is reported by pointer
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the symmetric difference rejects a redeemer pointing at a native script, which a subset test accepts
- **Applies to**: UTXOW, Alonzo (pv 5) → Dijkstra (pv 12)
- **Behaviour**: `redeemersNeeded` is built only from needed script hashes that resolve
  to a **non-native** provided script (`not (isNativeScript script)`); a needed hash with
  no provided script contributes no redeemer requirement (it will be caught by
  `MissingScriptWitnessesUTXOW` instead). `extSymmetricDifference` then splits the
  supplied redeemer pointers into `extraRdmrs` (`ExtraRedeemers`) and `missingRdmrs`
  (`MissingRedeemers`), both emitted. Redeemer *indices* for duplicate certificates use
  the index of the first occurrence (`UTX-39`).
- **Naive-implementation trap**: requiring a redeemer for every needed script hash,
  including native ones, which rejects a transaction the network accepts.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:258-274`
  ```haskell
  redeemersNeeded =
    [ (hoistPlutusPurpose toAsIx sp, (hoistPlutusPurpose toAsItem sp, sh))
    | (sp, sh) <- scriptsNeeded, Just script <- [Map.lookup sh scriptsProvided], not (isNativeScript script) ]
  ```
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: two script inputs, one locked by a native timelock `n`, one by a
  PlutusV3 script `p`; both scripts supplied.
  - Accepted: exactly one redeemer, `Spending (index of p's input)`.
  - Rejected: two redeemers (one also for `n`'s input) ⇒ `ExtraRedeemers [that pointer]`.
  - Rejected: zero redeemers ⇒ `MissingRedeemers [(purpose, hash of p)]`.
  - Rejected: one redeemer pointing at `n`'s input ⇒ **both** `ExtraRedeemers` and
    `MissingRedeemers`.
- **Existing golden data**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxowSpec/Invalid.hs` (`ExtraRedeemers`), `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxowSpec/Invalid.hs`.

---

## K. DELEG and POOL — Shelley through Babbage

### RUL-44: `MIRCertificateTooLateinEpochDELEG` is `slot < firstSlotOfNextEpoch - stabilityWindow` — **strictly less**, so the boundary slot itself is rejected
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — strict `<` rejects the boundary slot itself
- **Applies to**: DELEG, Shelley (pv 2) → Babbage (pv 8)
- **Behaviour**: `tooLate = epochInfoFirst ei (curEpochNo + 1) *- Duration stabilityWindow`,
  and the predicate is `slot < tooLate`. Equality is **rejected**. `*-` is saturating
  slot subtraction (it clamps at 0), so in the first `stabilityWindow` slots of the chain
  `tooLate` is `SlotNo 0` and every MIR certificate is rejected. The check runs for
  **every** MIR certificate regardless of pot or target, before any amount arithmetic.
- **Naive-implementation trap**: `slot <= tooLate`, which accepts a MIR certificate one
  slot too late; or computing `tooLate` from the *current* epoch's first slot.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:438-445`
  ```haskell
  let firstSlot = epochInfoFirst ei newEpoch
      tooLate = firstSlot *- Duration sp
      newEpoch = addEpochInterval curEpochNo (EpochInterval 1)
  … slot < tooLate ?! MIRCertificateTooLateinEpochDELEG (Mismatch slot tooLate)
  ```
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**: epoch length 432 000, `stabilityWindow = 129_600`, current epoch 300
  ⇒ first slot of epoch 301 = 129 600 000; `tooLate = 129_470_400`.
  - Accepted: `slot = 129_470_399` (largest accepted).
  - Rejected: `slot = 129_470_400` →
    `MIRCertificateTooLateinEpochDELEG (Mismatch (SlotNo 129470400) (SlotNo 129470400))`
    — note supplied == expected in the reported mismatch, which is *not* a contradiction:
    the relation is `RelLT`.
  - Degenerate: at chain slot 0 with epoch 0, `tooLate = 0 *- 129600 = SlotNo 0`, and
    `0 < 0` is false ⇒ every MIR certificate in the first stability window is rejected.
- **Existing golden data**: only a trace property (`UTX-80`).

### RUL-45: `InsufficientForInstantaneousRewardsDELEG` is `<=` against a pot that includes the pending delta from **earlier MIR certificates in the same transaction**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the pot includes the pending delta from earlier MIR certificates in the same transaction, moving the boundary
- **Applies to**: DELEG, Shelley (pv 2) → Babbage (pv 8)
- **Behaviour**: `requiredForRewards <= available` — inclusive accept at equality, where
  `requiredForRewards = fold combinedMap` is the sum over the **union** of this
  certificate's map with the already-accumulated `dsIRewards` map. At pv > 4 the union
  is `Map.unionWith (<>)` (values *added*, negatives allowed provided every sum stays
  `>= 0`, else `MIRProducesNegativeUpdate`) and `available = potAmount + delta`; at
  pv ≤ 4 it is `Map.union` (left-biased *override*), negatives are rejected outright with
  `MIRNegativesNotCurrentlyAllowed`, and `available = potAmount` with no delta.
- **Naive-implementation trap**: using `Map.union` semantics at pv 5+ (silently dropping
  an accumulated amount) or `unionWith (+)` at pv ≤ 4 (double-counting a repeated
  credential). Both change the sum that is compared.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:391-400, 454-463`
  ```haskell
  if hardforkAlonzoAllowMIRTransfer pv
    then do let cm = Map.unionWith (<>) credCoinMap' instantaneousRewards
            all (>= mempty) cm ?! MIRProducesNegativeUpdate
            pure (cm, potAmount `addDeltaCoin` delta)
    else do all (>= mempty) credCoinMap ?! MIRNegativesNotCurrentlyAllowed
            pure (Map.union credCoinMap' instantaneousRewards, potAmount)
  …
  requiredForRewards <= available ?! InsufficientForInstantaneousRewardsDELEG targetPot Mismatch {...}
  ```
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**: reserves pot `1_000_000_000`, `deltaReserves = 0`, `dsIRewards` empty.
  - Accepted: a MIR to reserves totalling exactly `1_000_000_000`.
  - Rejected: totalling `1_000_000_001` →
    `InsufficientForInstantaneousRewardsDELEG ReservesMIR (Mismatch (Coin 1000000001) (Coin 1000000000))`.
  - pv ≥ 5, credential `c` already at `Coin 400_000_000` in `iRReserves`, this
    certificate adds `{c ↦ +600_000_000}` ⇒ combined `1_000_000_000` — accepted;
    `{c ↦ +600_000_001}` — rejected.
  - pv ≤ 4, same starting state, certificate `{c ↦ 600_000_000}` ⇒ the union
    **overrides** to `600_000_000` — accepted with far more headroom. Same input, two
    different verdicts across pv 4/5.
- **Existing golden data**: only a trace property (`UTX-80`).

### RUL-46: `SendToOppositePotMIR` has a **two-sided** bound: `coin >= 0` and `coin <= availableAfterMIR`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the two-sided bound decides acceptance at both ends of the MIR amount
- **Applies to**: DELEG, Alonzo (pv 5) → Babbage (pv 8); at pv ≤ 4 the whole construct is `MIRTransferNotCurrentlyAllowed`
- **Behaviour**: two separate predicates, both inclusive:
  `coin >= mempty ?! MIRNegativeTransfer targetPot coin` and
  `coin <= available ?! InsufficientForTransferDELEG targetPot (Mismatch coin available)`.
  `available = availableAfterMIR targetPot chainAccountState (dsIRewards ds)`, i.e. the
  pot **after** subtracting everything already committed by earlier MIR certificates.
  A transfer of exactly `Coin 0` is accepted and is a no-op. At pv ≤ 4 the whole
  construct fails with `MIRTransferNotCurrentlyAllowed` before either bound is examined.
- **Naive-implementation trap**: allowing negative transfers (the type is `Coin`, which
  is signed `Integer`, so a negative value is representable and *decodable* — the check
  is a runtime one), or comparing against the raw pot rather than `availableAfterMIR`.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:401-419`
  ```haskell
  let available = availableAfterMIR targetPot chainAccountState (dsIRewards ds)
  coin >= mempty ?! MIRNegativeTransfer targetPot coin
  coin <= available ?! InsufficientForTransferDELEG targetPot (Mismatch coin available)
  ```
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**: `availableAfterMIR ReservesMIR = 1_000_000_000`.
  - Accepted: `Coin 0` (lower boundary, no-op), `Coin 1_000_000_000` (upper boundary).
  - Rejected: `Coin (-1)` → `MIRNegativeTransfer ReservesMIR (Coin (-1))` **and**
    (both predicates run) the `<=` check passes, so exactly one failure.
  - Rejected: `Coin 1_000_000_001` →
    `InsufficientForTransferDELEG ReservesMIR (Mismatch (Coin 1000000001) (Coin 1000000000))`.
  - pv = 4: any of the above → `MIRTransferNotCurrentlyAllowed`, a single failure.
- **Existing golden data**: NONE.

### RUL-47: `StakeKeyNonZeroAccountBalanceDELEG` fires **before** `StakeKeyNotRegisteredDELEG`, and an unregistered credential produces only the latter
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — which of the two failures fires, and that only one does, is what `ApplyTxError` carries
- **Applies to**: DELEG, all eras (Shelley form and Conway form both)
- **Behaviour**: `unregisterShelleyAccount` returns `(mAccountState, accounts)`; the
  balance check is a `Maybe` computation that requires `mAccountState` to be `Just`, so
  for an unregistered credential it yields `Nothing` and **no** balance failure. The
  registration check runs afterwards and adds `StakeKeyNotRegisteredDELEG`. The balance
  predicate is `guard (accountBalance /= mempty)` — **any** non-zero balance rejects; the
  boundary is 0 accepted, 1 rejected. Conway's form is identical in shape. Sharpens
  `UTX-81`.
- **Naive-implementation trap**: reporting a zero-balance failure for a missing account
  (a Java `map.getOrDefault(cred, ZERO)` reads 0 and passes, which is right by accident),
  or ordering the two so that the registration failure comes first — the accumulator
  order is observable (`UTX-02`).
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:310-321`
  ```haskell
  let !(!mAccountState, !accounts) = unregisterShelleyAccount cred (ds ^. accountsL)
      checkStakeKeyHasZeroRewardBalance = do
        accountState <- mAccountState
        let accountBalance = accountState ^. balanceAccountStateL
        guard (accountBalance /= mempty)
        Just $ fromCompact accountBalance
  failOnJust checkStakeKeyHasZeroRewardBalance StakeKeyNonZeroAccountBalanceDELEG
  case mAccountState of
    Nothing -> do failBecause $ StakeKeyNotRegisteredDELEG cred; pure certState
  ```
- **Consequence if wrong**: different `ApplyTxError` for the same verdict.
- **Test vector**:
  - Accepted: `UnRegTxCert c` where `c` is registered with balance exactly `Coin 0`.
  - Rejected: balance `Coin 1` → `StakeKeyNonZeroAccountBalanceDELEG (Coin 1)` **only**.
  - Rejected: `c` unregistered → `StakeKeyNotRegisteredDELEG c` **only** (no balance failure).
  - Composite: within one transaction, `[Withdrawal draining c to 0, UnRegTxCert c]` is
    accepted because withdrawals are drained before CERTS (`UTX-42`).
- **Existing golden data**: NONE (`UTX-81`).

### RUL-48: `StakePoolCostTooLowPOOL` is `sppCost >= minPoolCost` — equality accepted; the existing ImpTest can generate the accepted value
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — `>=` accepts a pool cost exactly equal to `minPoolCost`
- **Applies to**: POOL, all eras Shelley → Dijkstra
- **Behaviour**: `sppCost >= minPoolCost ?! StakePoolCostTooLowPOOL (Mismatch sppCost minPoolCost)`.
  Inclusive accept at equality. It applies to registration **and** re-registration alike.
  Worth noting: the ImpTest draws the "too low" cost with
  `Coin <$> choose (0, unCoin minPoolCost)` — an **inclusive** QuickCheck range that
  includes `minPoolCost` itself, which is accepted. With the ImpTest default
  `ppMinPoolCost = 340_000_000` the collision probability is ~1/3.4×10⁸, so the test is
  effectively but not formally sound; it is direct evidence that the boundary is inclusive.
- **Naive-implementation trap**: `>` , which rejects a pool declaring exactly the minimum
  cost — a common configuration.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:252-261`
  ```haskell
  let minPoolCost = pp ^. ppMinPoolCostL
  sppCost >= minPoolCost ?! injectFailure (StakePoolCostTooLowPOOL Mismatch {...})
  ```
  Test range at `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:43`;
  default at `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/ImpTest.hs:877`.
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: `ppMinPoolCost = 170_000_000`.
  - Accepted: `sppCost = 170_000_000` (smallest accepted).
  - Rejected: `sppCost = 169_999_999` →
    `StakePoolCostTooLowPOOL (Mismatch {mismatchSupplied = Coin 169999999, mismatchExpected = Coin 170000000})`.
  - Degenerate: `ppMinPoolCost = 0` ⇒ `sppCost = 0` accepted.
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:40-58` — reject side ("register a pool with too low cost", "re-register a pool with too low cost"); accept side at equality is NONE.

### RUL-49: `StakePoolRetirementWrongEpochPOOL` is a genuinely **two-sided** bound: `cEpoch < e && e <= limitEpoch`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the two-sided epoch bound decides acceptance of a retirement certificate at both ends
- **Applies to**: POOL, all eras Shelley → Dijkstra
- **Behaviour**: one predicate with two conjuncts and **one** failure constructor
  carrying **two** mismatches. Lower bound **exclusive**: retiring in the current epoch
  is rejected. Upper bound **inclusive**: `e == currentEpoch + ppEMax` is accepted.
  `limitEpoch = addEpochInterval cEpoch (pp ^. ppEMaxL)`. Both mismatches are populated
  even when only one conjunct fails, so the failure payload does not identify which side
  was violated — the reader must compare the numbers.
- **Naive-implementation trap**: making the lower bound inclusive (`cEpoch <= e`), which
  accepts a same-epoch retirement the network rejects; or the upper bound exclusive,
  which rejects the maximum-horizon retirement.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:307-322`
  ```haskell
  let maxEpoch = pp ^. ppEMaxL
      limitEpoch = addEpochInterval cEpoch maxEpoch
  (cEpoch < e && e <= limitEpoch)
    ?! injectFailure (StakePoolRetirementWrongEpochPOOL (Mismatch e cEpoch) (Mismatch e limitEpoch))
  ```
- **Consequence if wrong**: accepts a transaction the network rejects (same-epoch
  retirement), or rejects one it accepts (max-horizon retirement).
- **Test vector**: `currentEpoch = 500`, `ppEMax = EpochInterval 18` ⇒ `limitEpoch = 518`.
  - Rejected: `e = 500` (largest rejected below) →
    `StakePoolRetirementWrongEpochPOOL (Mismatch 500 500) (Mismatch 500 518)`.
  - Accepted: `e = 501` (smallest accepted).
  - Accepted: `e = 518` (largest accepted).
  - Rejected: `e = 519` (smallest rejected above) →
    `StakePoolRetirementWrongEpochPOOL (Mismatch 519 500) (Mismatch 519 518)`.
  - Overflow: `addEpochInterval (EpochNo n) (EpochInterval m) = EpochNo (n + fromIntegral m)`
    is plain **`Word64` addition and wraps** (see RUL-51). With
    `currentEpoch = 2^64 - 1` and `ppEMax = EpochInterval 18`, `limitEpoch` wraps to 17,
    so `e <= limitEpoch` holds only for `e <= 17` while `cEpoch < e` demands
    `e >= 2^64`; every retirement epoch is then rejected. Unreachable on a real chain,
    but a fuzzer will find it.
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:282-312` — **both** reject sides (`EpochInterval 0` and `ppEMax + 1`); the two accept sides at 501 and 518 are NONE (line 318 uses `EpochInterval 10`, well inside).

### RUL-50: `PoolMedataHashTooBig` is `sizeofByteArray <= 32` and only at pv > (5,0) — a **`ProtVer` comparison including the minor version**
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the `> (5,0)` `ProtVer` comparison, minor version included, decides when the 32-byte cap applies at all
- **Applies to**: POOL, Alonzo (pv 5, minor > 0) → Dijkstra
- **Behaviour**: `restrictPoolMetadataHash pv = pv > ProtVer (natVersion @5) 0` — a
  comparison of the whole `ProtVer`, **minor version included**. So it is off at exactly
  `(5,0)` and on at `(5,1)`, unlike the other gates in this file which compare
  `pvMajor` only. Inside the gate, `sizeofByteArray (pmHash pmd) <= fromIntegral (hashSize ([] @HASH))`
  where `HASH = Blake2b_256`, so the bound is **32** and equality is accepted. The check
  runs only when `sppMetadata` is `SJust`.
- **Naive-implementation trap**: gating on `pvMajor >= 5`, which turns the check on one
  minor version early; or using 28 (`ADDRHASH`, Blake2b_224) as the bound.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:245-250`
  ```haskell
  when (SoftForks.restrictPoolMetadataHash pv) $
    forM_ sppMetadata $ \pmd ->
      let s = sizeofByteArray $ pmHash pmd
       in s <= fromIntegral (hashSize ([] @HASH)) ?! injectFailure (PoolMedataHashTooBig sppId s)
  ```
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/SoftForks.hs:9-12`;
  `libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:119` (`type HASH = Hash.Blake2b_256`).
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**:
  - Accepted: metadata hash of exactly 32 bytes at any protocol version.
  - Rejected at `pv = (5,1)` and above: 33 bytes → `PoolMedataHashTooBig kh 33`.
  - Accepted at `pv = (5,0)` and below: 33 bytes, or 1 000 bytes — no check runs.
  - Accepted: `sppMetadata = SNothing` at any size (vacuous).
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:79-93` — reject side, drawn from `choose (33, 82)`; marked `disableInConformanceIt`.

### RUL-51: `addEpochInterval` is unchecked `Word64` addition and `binOpEpochNo (-)` is unchecked `Word64` subtraction — both **wrap**, and `computeDRepExpiry` can underflow to a huge epoch
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the wrapped epoch becomes the stored DRep expiry, and a signed Java `long` wraps the other way
- **Applies to**: every epoch-arithmetic boundary — POOL retirement (RUL-49), GOVCERT DRep expiry (RUL-57), GOV action expiry (RUL-63), RATIFY committee terms (RUL-70)
- **Behaviour**: `addEpochInterval (EpochNo n) (EpochInterval m) = EpochNo (n + fromIntegral @Word32 @Word64 m)`
  — modular `Word64` arithmetic with **no saturation and no bounds check**.
  `binOpEpochNo op en1 en2 = EpochNo $ op (unEpochNo en1) (unEpochNo en2)`, so
  `computeDRepExpiry ppDRepActivity currentEpoch numDormantEpochs =
   binOpEpochNo (-) (addEpochInterval currentEpoch ppDRepActivity) numDormantEpochs`
  underflows to a value near `2^64` whenever
  `numDormantEpochs > currentEpoch + ppDRepActivity`. On a chain that starts at epoch 0
  and accumulates dormant epochs before any proposal, this is reachable early with a
  small `ppDRepActivity`.
- **Naive-implementation trap**: Java's `long` is signed, so `n + m` past `Long.MAX_VALUE`
  goes **negative** rather than wrapping to a large unsigned value, and every subsequent
  `<=`/`<` comparison flips. An implementation that saturates at `Long.MAX_VALUE`
  diverges from Haskell in the opposite direction.
- **Evidence**: `Cardano/Slotting/Slot.hs:136-141` in the `cardano-slotting` source
  cached under a sibling `cardano-ledger` build tree
  (`/private/var/tmp/cabol-d04-r2-ledger-review-833dba0d5/dist-newstyle/src/cardano-b_-5338fb66…/cardano-slotting/src/Cardano/Slotting/Slot.hs`)
  ```haskell
  binOpEpochNo :: (Word64 -> Word64 -> Word64) -> EpochNo -> EpochNo -> EpochNo
  binOpEpochNo op en1 en2 = EpochNo $ op (unEpochNo en1) (unEpochNo en2)

  addEpochInterval :: EpochNo -> EpochInterval -> EpochNo
  addEpochInterval (EpochNo n) (EpochInterval m) = EpochNo (n + fromIntegral @Word32 @Word64 m)
  ```
  Consumer: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:303-306`.
  **UNVERIFIED** that this is byte-identical to the `cardano-base` revision pinned by
  `a8202cd7f3` — that tree's own `dist-newstyle` holds an older `cardano-slotting` with
  no `EpochInterval` at all. Settle it by resolving the `cardano-base` input of
  `flake.lock` and re-reading `Cardano.Slotting.Slot`.
- **Consequence if wrong**: accepts a transaction the network rejects, or the reverse, in
  the extreme-epoch cases; on a fuzzer, an immediate divergence.
- **Test vector**: `ppDRepActivity = EpochInterval 20`, `currentEpoch = 5`,
  `vsNumDormantEpochs = 100`.
  - `computeDRepExpiry = (5 + 20) - 100 = 25 - 100` in `Word64`
    `= 18_446_744_073_709_551_541`. The DRep is then effectively immortal, and
    `reCurrentEpoch > drepExpiry` (RUL-69) never holds for it.
  - Non-degenerate control: `numDormantEpochs = 10` ⇒ expiry `15`.
  - `addEpochInterval (EpochNo (2^64 - 1)) (EpochInterval 1) = EpochNo 0`.
- **Existing golden data**: NONE.

---

## L. Conway DELEG and GOVCERT

### RUL-52: Conway `RegCert`/`RegDelegCert` deposits are **exact equality** against `ppKeyDeposit`, and the field is optional — `SNothing` skips the check entirely
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — exact equality against `ppKeyDeposit`, and `SNothing` skipping the check, decide acceptance
- **Applies to**: DELEG, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `checkDepositAgainstPParams deposit = deposit == ppKeyDeposit ?! …`.
  For `ConwayRegCert stakeCred sMayDeposit` the check is applied under `forM_ sMayDeposit`,
  so the legacy Shelley-shaped `RegCert` with `SNothing` **is not deposit-checked** — and
  the account is still registered with `ppKeyDepositCompact`, i.e. the current parameter
  (`FEE-20`). For `ConwayRegDelegCert` the deposit is a plain `Coin`, not optional, and is
  always checked. There is no inclusive side: over-paying by one lovelace is rejected just
  as hard as under-paying.
- **Naive-implementation trap**: `deposit >= ppKeyDeposit`, the natural "at least"
  reading, which accepts an over-payment the network rejects — and the value equation
  (RUL-18) would then not balance either, so the transaction is doubly wrong.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:205-217, 236-242`
  ```haskell
  checkDepositAgainstPParams deposit =
    deposit == ppKeyDeposit ?! if hardforkConwayDELEGIncorrectDepositsAndRefunds pv
        then injectFailure (DepositIncorrectDELEG Mismatch {mismatchSupplied = deposit, mismatchExpected = ppKeyDeposit})
        else injectFailure $ IncorrectDepositDELEG deposit
  …
  ConwayRegCert stakeCred sMayDeposit -> do
    forM_ sMayDeposit checkDepositAgainstPParams
  ```
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**: `ppKeyDeposit = 2_000_000`, credential not yet registered.
  - Accepted: `ConwayRegCert c (SJust (Coin 2_000_000))`.
  - Accepted: `ConwayRegCert c SNothing` (no check; deposit charged at 2 000 000 anyway).
  - Rejected: `SJust (Coin 1_999_999)` and `SJust (Coin 2_000_001)` alike →
    at pv ≤ 10, `IncorrectDepositDELEG (Coin 1999999)`;
    at pv ≥ 11, `DepositIncorrectDELEG (Mismatch (Coin 1999999) (Coin 2000000))`.
  - Degenerate: `ppKeyDeposit = 0` ⇒ `SJust (Coin 0)` accepted, `SJust (Coin 1)` rejected.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/DelegSpec.hs` (reject side at both versions).

### RUL-53: Conway `UnRegCert` refunds are checked against the **stored** deposit, not `ppKeyDeposit`, and the check is suppressed for an unregistered credential
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the stored deposit is the refund reference for every account registered under an older `keyDeposit`
- **Applies to**: DELEG, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `checkInvalidRefund` is a `Maybe` computation that requires **both**
  `sMayRefund` to be `SJust` **and** `mAccountState` to be `Just`, then
  `guard (suppliedRefund /= expectedRefund)` where
  `expectedRefund = fromCompact (accountState ^. depositAccountStateL)` — the amount
  actually paid at registration, which may differ from the current `ppKeyDeposit` if
  governance changed it. So the deposit check uses the **parameter** and the refund check
  uses the **stored value** — asymmetric by design (`UTX-45`, `FEE-14`). An
  unregistered credential produces `StakeKeyNotRegisteredDELEG` and **no** refund failure.
- **Naive-implementation trap**: checking the refund against `ppKeyDeposit`. It agrees
  until the first `keyDeposit` governance change, then diverges silently for every
  account registered before it.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:243-262`
  ```haskell
  checkInvalidRefund = do
    SJust suppliedRefund <- Just sMayRefund
    accountState <- mAccountState
    let expectedRefund = fromCompact $ accountState ^. depositAccountStateL
    guard (suppliedRefund /= expectedRefund)
    Just $ if hardforkConwayDELEGIncorrectDepositsAndRefunds pv
      then injectFailure (RefundIncorrectDELEG Mismatch {mismatchSupplied = suppliedRefund, mismatchExpected = expectedRefund})
      else injectFailure $ IncorrectDepositDELEG suppliedRefund
  ```
- **Consequence if wrong**: rejects a transaction the network accepts, for every account
  registered under an older `keyDeposit`.
- **Test vector**: credential `c` registered when `keyDeposit` was `1_000_000`; the
  current `ppKeyDeposit` is `2_000_000`; account balance `Coin 0`.
  - Accepted: `ConwayUnRegCert c (SJust (Coin 1_000_000))`.
  - Accepted: `ConwayUnRegCert c SNothing` (no check).
  - Rejected: `SJust (Coin 2_000_000)` (the current parameter) →
    pv ≥ 11: `RefundIncorrectDELEG (Mismatch (Coin 2000000) (Coin 1000000))`;
    pv ≤ 10: `IncorrectDepositDELEG (Coin 2000000)`.
  - Rejected: `SJust (Coin 999_999)`.
  - Unregistered `d`: `ConwayUnRegCert d (SJust (Coin 42))` ⇒
    `StakeKeyNotRegisteredDELEG d` only — the refund mismatch is **not** reported.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/DelegSpec.hs`; the "registered under an older deposit" case is NONE.

### RUL-54: `DelegateeDRepNotRegisteredDELEG` is suppressed at pv 9 exactly, and the two predefined DReps are **never** checked
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the pv-9 suppression and the two never-checked predefined DReps decide acceptance
- **Applies to**: DELEG, Conway (pv 9–11) and Dijkstra
- **Behaviour**: `checkDRepRegistered` matches `DRepAlwaysAbstain -> pure ()` and
  `DRepAlwaysNoConfidence -> pure ()` before any lookup; only `DRepCredential targetDRep`
  reaches `targetDRep `Map.member` dReps`, and that is wrapped in
  `unless (hardforkConwayBootstrapPhase pv)` — off at pv 9, on from pv 10.
  `checkPoolRegistered` has **no** version gate: `targetPool `Map.member` pools` is always
  enforced. `DelegStakeVote` runs both, pool first, so a certificate naming both an
  unregistered pool and an unregistered DRep produces two failures in that order.
- **Naive-implementation trap**: applying the registration check to the predefined DReps
  (they are not keys in `vsDReps`), which rejects the common
  "delegate to always-abstain" certificate.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:218-234`
  ```haskell
  checkDRepRegistered = \case
    DRepAlwaysAbstain -> pure ()
    DRepAlwaysNoConfidence -> pure ()
    DRepCredential targetDRep -> do
      let dReps = certState ^. certVStateL . vsDRepsL
      unless (hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL)) $
        targetDRep `Map.member` dReps ?! injectFailure (DelegateeDRepNotRegisteredDELEG targetDRep)
  ```
- **Consequence if wrong**: rejects a transaction the network accepts, or accepts one it
  rejects at pv 10+.
- **Test vector**: registered credential `c`; DRep credential `d` **not** in `vsDReps`;
  pool `P` **not** in `psStakePools`.
  - Accepted at every pv: `ConwayDelegCert c (DelegVote DRepAlwaysAbstain)`.
  - Accepted at pv 9, rejected at pv 10 and 11:
    `ConwayDelegCert c (DelegVote (DRepCredential d))` → `DelegateeDRepNotRegisteredDELEG d`.
  - Rejected at every pv: `ConwayDelegCert c (DelegStake P)` →
    `DelegateeStakePoolNotRegisteredDELEG P`.
  - Rejected at pv 10 with **two** failures, pool first:
    `ConwayDelegCert c (DelegStakeVote P (DRepCredential d))`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/DelegSpec.hs`.

### RUL-55: `ConwayDRepIncorrectDeposit` is exact equality against `ppDRepDeposit`, and `ConwayDRepAlreadyRegistered` is checked **first** so both can fire
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — exact equality against `ppDRepDeposit` decides acceptance, and the ordering lets both failures fire
- **Applies to**: GOVCERT, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: two independent predicates in sequence, neither short-circuiting:
  `Map.notMember cred vsDReps ?! ConwayDRepAlreadyRegistered cred`, then
  `deposit == ppDRepDeposit ?! ConwayDRepIncorrectDeposit (Mismatch deposit ppDRepDeposit)`.
  `ppDRepDeposit` is read via `ppDRepDepositCompactL` and un-compacted, so it is a
  `Word64`-bounded value even though `Coin` is `Integer` (`FEE-26`). Sharpens `FEE-17`.
- **Naive-implementation trap**: `>=`, or returning after the first failure.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:210-219`
  ```haskell
  ConwayRegDRep cred deposit mAnchor -> do
    Map.notMember cred (certState ^. certVStateL . vsDRepsL) ?! (injectFailure . ConwayDRepAlreadyRegistered) cred
    deposit == ppDRepDeposit ?! (injectFailure . ConwayDRepIncorrectDeposit) Mismatch {mismatchSupplied = deposit, mismatchExpected = ppDRepDeposit}
  ```
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**: `ppDRepDeposit = 500_000_000`, credential `d` not yet a DRep.
  - Accepted: `RegDRepTxCert d (Coin 500_000_000) anchor`.
  - Rejected: `Coin 499_999_999` →
    `ConwayDRepIncorrectDeposit (Mismatch (Coin 499999999) (Coin 500000000))`.
  - Rejected: `Coin 500_000_001` — same constructor.
  - Two failures: `d` **already** a DRep and deposit `Coin 1` ⇒
    `{ConwayDRepAlreadyRegistered d, ConwayDRepIncorrectDeposit (Mismatch (Coin 1) (Coin 500000000))}`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovCertSpec.hs` (reject side).

### RUL-56: `ConwayDRepIncorrectRefund` compares against the **stored** `drepDeposit`, and is suppressed when the DRep is not registered
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the stored `drepDeposit` is the refund reference after any governance change to the parameter
- **Applies to**: GOVCERT, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `drepRefundMismatch` requires `mDRepState` to be `Just`; then
  `guard (refund /= paidDeposit)` with `paidDeposit = drepState ^. drepDepositL`, the
  amount stored at registration. `ConwayDRepNotRegistered` is emitted separately when the
  DRep is absent, and in that case no refund failure is produced. Both predicates run.
  There is no automatic refund on DRep expiry — an explicit `UnRegDRep` whose refund
  matches exactly is the only way to recover the deposit (`FEE-18`).
- **Naive-implementation trap**: comparing against the current `ppDRepDeposit`.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:234-242`
  ```haskell
  drepRefundMismatch = do
    drepState <- mDRepState
    let paidDeposit = drepState ^. drepDepositL
    guard (refund /= paidDeposit)
    pure paidDeposit
  isJust mDRepState ?! (injectFailure . ConwayDRepNotRegistered) cred
  failOnJust drepRefundMismatch $ injectFailure . ConwayDRepIncorrectRefund . Mismatch refund
  ```
- **Consequence if wrong**: rejects a transaction the network accepts after a
  `dRepDeposit` governance change.
- **Test vector**: DRep `d` registered when `ppDRepDeposit` was `500_000_000`; the
  parameter is now `1_000_000_000`.
  - Accepted: `UnRegDRepTxCert d (Coin 500_000_000)`.
  - Rejected: `Coin 1_000_000_000` →
    `ConwayDRepIncorrectRefund (Mismatch (Coin 1000000000) (Coin 500000000))`.
  - Rejected: `Coin 499_999_999`.
  - Unregistered `e`: `UnRegDRepTxCert e (Coin 42)` ⇒ `ConwayDRepNotRegistered e` only.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovCertSpec.hs` (reject side).

### RUL-57: Committee hot-key authorisation accepts a cold credential that is a current member **or** appears in any pending `UpdateCommittee` proposal; a resigned member is rejected first
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — accepting a cold credential that appears only in a pending proposal decides acceptance of the authorisation
- **Applies to**: GOVCERT, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `checkAndOverwriteCommitteeMemberState` runs two predicates in order.
  First, `coldCredResigned` — if `csCommitteeCreds` maps the cold credential to
  `CommitteeMemberResigned{}` the certificate fails with
  `ConwayCommitteeHasPreviouslyResigned`; a `CommitteeHotCredential{}` mapping is fine
  (re-authorisation overwrites). Second,
  `isCurrentMember || isPotentialFutureMember ?! ConwayCommitteeIsUnknown`, where
  `isPotentialFutureMember` scans **every** proposal in `cgceCommitteeProposals` for an
  `UpdateCommittee` whose `newMembers` map contains the cold credential — the proposal
  need not be ratified, or even ratifiable. Both predicates run, so a resigned
  non-member yields two failures. The same code path serves
  `ConwayAuthCommitteeHotKey` and `ConwayResignCommitteeColdKey`.
- **Naive-implementation trap**: requiring current membership only, which rejects the
  legitimate "authorise ahead of an in-flight committee update" pattern.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:190-208`
  ```haskell
  failOnJust coldCredResigned $ injectFailure . ConwayCommitteeHasPreviouslyResigned
  let isCurrentMember = strictMaybe False (Map.member coldCred . committeeMembers) cgceCurrentCommittee
      committeeUpdateContainsColdCred GovActionState {gasProposalProcedure} =
        case pProcGovAction gasProposalProcedure of
          UpdateCommittee _ _ newMembers _ -> Map.member coldCred newMembers
          _ -> False
      isPotentialFutureMember = any committeeUpdateContainsColdCred cgceCommitteeProposals
  isCurrentMember || isPotentialFutureMember ?! (injectFailure . ConwayCommitteeIsUnknown) coldCred
  ```
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: cold credential `k`.
  - Accepted: `k ∈ committeeMembers` of the current committee, no prior resignation.
  - Accepted: `k ∉` the current committee but present in the `newMembers` of one pending
    `UpdateCommittee` proposal.
  - Rejected: `k` in neither → `ConwayCommitteeIsUnknown k` (one failure).
  - Rejected: `k` a current member who previously resigned →
    `ConwayCommitteeHasPreviouslyResigned k` (one failure — the membership check passes).
  - Rejected: `k` resigned **and** no longer a member and in no proposal ⇒ **two**
    failures.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovCertSpec.hs`.

---

## M. GOV

### RUL-58: `ProposalDepositIncorrect` is exact equality against `ppGovActionDeposit`, and it is checked **per proposal** inside a left fold, so a later proposal sees the earlier ones' state
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the per-proposal left fold lets a later proposal see the earlier ones' state, moving the boundary
- **Applies to**: GOV, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `pProcDeposit == expectedDeposit ?! ProposalDepositIncorrect (Mismatch pProcDeposit expectedDeposit)`
  with `expectedDeposit = pp ^. ppGovActionDepositL`. No inclusive side. `processProposal`
  is folded with `foldlM'` over `indexedGovProps (OSet.toStrictSeq gsProposalProcedures)`,
  so proposal *n* sees the `Proposals` state after proposals 0…*n−1* have been added —
  which matters for the ancestry check (`proposalsAddAction`) but not for the deposit.
  Each proposal's `GovActionId` is `GovActionId txid idx` with `idx` the position in the
  ordered set.
- **Naive-implementation trap**: `>=`; or validating all proposals against the *initial*
  `Proposals` state, which breaks a transaction that proposes a chain of two actions
  where the second's `prevGovActionId` points at the first.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:522-530`
  ```haskell
  let expectedDeposit = pp ^. ppGovActionDepositL
   in pProcDeposit == expectedDeposit
        ?! (injectFailure . ProposalDepositIncorrect) Mismatch {mismatchSupplied = pProcDeposit, mismatchExpected = expectedDeposit}
  ```
  fold at `:568-570`.
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**: `ppGovActionDeposit = 100_000_000_000`.
  - Accepted: `pProcDeposit = Coin 100_000_000_000`.
  - Rejected: `Coin 99_999_999_999` →
    `ProposalDepositIncorrect (Mismatch (Coin 99999999999) (Coin 100000000000))`.
  - Rejected: `Coin 100_000_000_001` — same constructor.
  - Chained proposals: proposals `[A, B]` in one transaction where
    `B.prevGovActionId = SJust (GovActionId txid 0)` is **accepted**; the same pair
    submitted with `B` first is rejected with `InvalidPrevGovActionId B`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs` (reject side).

### RUL-59: `ExpirationEpochTooSmall` rejects a new committee member whose expiry is `<= currentEpoch` — the current epoch itself is **rejected**
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — `<=` rejects an expiry equal to the current epoch
- **Applies to**: GOV, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `Map.filter (<= currentEpoch) membersToAdd`, and any non-empty result is
  `ExpirationEpochTooSmall`. So an expiry equal to the current epoch is **too small**;
  `currentEpoch + 1` is the smallest accepted. Contrast RUL-69: a *sitting* member whose
  `validUntil == currentEpoch` is still **active** for voting. Two adjacent predicates,
  opposite inclusivity, both about a committee expiry epoch. The conflicting-update check
  (`Set.intersection (Map.keysSet membersToAdd) membersToRemove`) runs first and does not
  short-circuit.
- **Naive-implementation trap**: `< currentEpoch`, which accepts a member who expires
  immediately.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:551-556`
  ```haskell
  UpdateCommittee _mPrevGovActionId membersToRemove membersToAdd _qrm -> do
    let conflicting = Set.intersection (Map.keysSet membersToAdd) membersToRemove
     in failOnNonEmptySet conflicting (injectFailure . ConflictingCommitteeUpdate)
    let invalidMembers = Map.filter (<= currentEpoch) membersToAdd
     in failOnNonEmptyMap invalidMembers (injectFailure . ExpirationEpochTooSmall)
  ```
- **Consequence if wrong**: accepts a proposal the network rejects.
- **Test vector**: `currentEpoch = 500`.
  - Accepted: `membersToAdd = {k ↦ EpochNo 501}`.
  - Rejected: `{k ↦ EpochNo 500}` → `ExpirationEpochTooSmall {k ↦ EpochNo 500}`.
  - Rejected: `{k ↦ EpochNo 499}`.
  - Two failures: `membersToAdd = {k ↦ EpochNo 500}` and `membersToRemove = {k}` ⇒
    `{ConflictingCommitteeUpdate {k}, ExpirationEpochTooSmall {k ↦ 500}}`.
  - Note this is *proposal-time* validity; RATIFY separately re-checks the term against
    `ppCommitteeMaxTermLength` at enactment time (RUL-70), and the two epochs differ.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs:146` uses `addEpochInterval curEpochNo (EpochInterval 1)` — the smallest **accepted** value; the reject side at `EpochInterval 0` is NONE.

### RUL-60: `ZeroTreasuryWithdrawals` tests the **sum**, so `{a ↦ 0, b ↦ 0}` is rejected but `{a ↦ 5, b ↦ -5}` is unrepresentable
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — testing the sum rejects an all-zero withdrawal map that a per-entry test accepts
- **Applies to**: GOV, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `F.fold wdrls /= mempty ?! ZeroTreasuryWithdrawals pProcGovAction` — the
  predicate is on `fold` over the `Map AccountAddress Coin`, i.e. the **total**, compared
  to `Coin 0`. A withdrawal map that is empty, or one whose entries are all zero, both
  fold to `Coin 0` and are rejected with the same constructor. Individual amounts are
  never examined, so a single non-zero entry rescues an otherwise all-zero map.
  `Coin` is signed, so a negative withdrawal amount is representable in the type; whether
  the CBOR decoder for a `TreasuryWithdrawals` map admits one is a decoder question
  (see `01-cbor-serialisation.md`), not a rule question — **UNVERIFIED** here. If it does,
  `{a ↦ 5, b ↦ -5}` would fold to zero and be rejected by this predicate.
- **Naive-implementation trap**: rejecting each zero-valued entry individually (a
  different, larger rejection set), or testing `map.isEmpty()` only.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:549-550`
  ```haskell
  -- The sum of all withdrawals must be positive
  F.fold wdrls /= mempty ?! (injectFailure . ZeroTreasuryWithdrawals) pProcGovAction
  ```
- **Consequence if wrong**: accepts a proposal the network rejects.
- **Test vector**:
  - Accepted: `{a ↦ Coin 1}` (smallest accepted total).
  - Rejected: `{}` → `ZeroTreasuryWithdrawals (TreasuryWithdrawals {} policy)`.
  - Rejected: `{a ↦ Coin 0}` — same constructor.
  - Rejected: `{a ↦ Coin 0, b ↦ Coin 0}` — one failure, not two.
  - Accepted: `{a ↦ Coin 0, b ↦ Coin 1}` — the zero entry does not fail on its own.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs` (reject side, empty map).

### RUL-61: `MalformedProposal` is a conjunction of ten `/= 0` well-formedness clauses on a `PParamsUpdate`, two of them version-gated, plus "the update is not empty"
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the ten `/= 0` clauses, two of them version-gated, plus the non-empty test decide proposal acceptance
- **Applies to**: GOV, Conway (pv 9–11); Dijkstra has its own `ppuWellFormed` with a different clause set
- **Behaviour**: `actionWellFormed pv ga = failureUnless isWellFormed (MalformedProposal ga)`
  and for `ParameterChange _ ppd _` that is `ppuWellFormed pv ppd`. Every clause has the
  shape `isValid (/= 0) lens`, which is **vacuously true when the field is `SNothing`** —
  the check applies only to fields the update actually sets. The bound is a single
  forbidden value, 0, so the largest rejected input is 0 and the smallest accepted is 1
  for each of: `maxBBSize`, `maxTxSize`, `maxBHSize`, `maxValSize`,
  `collateralPercentage`; `EpochInterval 0` for `committeeMaxTermLength` and
  `govActionLifetime`; `CompactCoin 0` for `poolDeposit`, `govActionDeposit`,
  `drepDeposit`. Two gated clauses: `coinsPerUTxOByte /= 0` is **skipped at pv 9**
  (`hardforkConwayBootstrapPhase pv ||`), and `nOpt /= 0` is enforced only from
  **pv 11** (`pvMajor pv < natVersion @11 ||`). A final clause requires
  `ppu /= emptyPParamsUpdate`, so an update that sets nothing at all is malformed.
  Non-`ParameterChange` actions are always well-formed.
- **Naive-implementation trap**: enforcing all clauses at every version — the
  `coinsPerUTxOByte` clause at pv 9 and the `nOpt` clause at pv 9/10 both reject
  proposals the network accepts. The second trap is applying the clauses to `SNothing`
  fields, treated as 0 by a Java `Optional.orElse(0)`, which rejects almost every partial
  update.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:936-963`
  ```haskell
  ppuWellFormed pv ppu = and
    [ isValid (/= 0) ppuMaxBBSizeL , isValid (/= 0) ppuMaxTxSizeL , isValid (/= 0) ppuMaxBHSizeL
    , isValid (/= 0) ppuMaxValSizeL , isValid (/= 0) ppuCollateralPercentageL
    , isValid (/= EpochInterval 0) ppuCommitteeMaxTermLengthL , isValid (/= EpochInterval 0) ppuGovActionLifetimeL
    , isValid (/= CompactCoin 0) ppuPoolDepositCompactL , isValid (/= CompactCoin 0) ppuGovActionDepositCompactL
    , isValid (/= CompactCoin 0) ppuDRepDepositCompactL
    , hardforkConwayBootstrapPhase pv || isValid ((/= CompactCoin 0) . unCoinPerByte) ppuCoinsPerUTxOByteL
    , ppu /= emptyPParamsUpdate
    , pvMajor pv < natVersion @11 || isValid (/= 0) ppuNOptL ]
    where isValid p l = case ppu ^. l of SJust x -> p x; SNothing -> True
  ```
- **Consequence if wrong**: rejects a proposal the network accepts.
- **Test vector**:
  - Accepted: `ppu = {maxTxSize ↦ SJust 1}` (smallest accepted for that field).
  - Rejected: `ppu = {maxTxSize ↦ SJust 0}` → `MalformedProposal (ParameterChange … ppu …)`.
  - Accepted: `ppu = {maxTxSize ↦ SNothing, keyDeposit ↦ SJust (CompactCoin 0)}` —
    `keyDeposit` has **no** zero clause, so zero is legal for it.
  - Rejected: `ppu = emptyPParamsUpdate` (nothing set) — one failure.
  - Version-gated: `ppu = {coinsPerUTxOByte ↦ SJust (CoinPerByte (CompactCoin 0))}` is
    **accepted at pv 9** and rejected at pv 10 and 11.
  - Version-gated: `ppu = {nOpt ↦ SJust 0}` is accepted at pv 9 and pv 10, rejected at pv 11.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs` covers some clauses; the two version-gated clauses at their boundaries are NONE.

### RUL-62: `ProposalCantFollow` uses `pvCanFollow`, which accepts **exactly two** successors: `(major+1, 0)` and `(major, minor+1)`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — exactly two successors are accepted, which decides acceptance of every hard-fork proposal
- **Applies to**: GOV, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `pvCanFollow (ProtVer curMajor curMinor) (ProtVer newMajor newMinor) =
  (succVersion curMajor, 0) == (Just newMajor, newMinor) || (curMajor, curMinor + 1) == (newMajor, newMinor)`.
  Two accepted successors and nothing else — not `(major+2, 0)`, not `(major+1, 1)`, not
  a repeat of the current version. `succVersion` returns `Nothing` past the maximum known
  major version, in which case only the minor-bump arm can succeed. The "previous"
  version is `preceedingHardFork`, which walks the proposal ancestry, so a chain of
  hard-fork proposals in one transaction is validated link by link.
- **Naive-implementation trap**: `newProtVer > prevProtVer`, which accepts a skipped
  major version.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:307-309`
  ```haskell
  pvCanFollow (ProtVer curMajor curMinor) (ProtVer newMajor newMinor) =
    (succVersion curMajor, 0) == (Just newMajor, newMinor)
      || (curMajor, curMinor + 1) == (newMajor, newMinor)
  ```
  consumer at `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:489-499`.
- **Consequence if wrong**: accepts a proposal the network rejects.
- **Test vector**: previous protocol version `(10, 3)`.
  - Accepted: `(11, 0)`.
  - Accepted: `(10, 4)`.
  - Rejected: `(11, 1)` → `ProposalCantFollow prevGaid (Mismatch (ProtVer 11 1) (ProtVer 10 3))`.
  - Rejected: `(12, 0)`, `(10, 5)`, `(10, 3)`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs` (reject side).

### RUL-63: `VotingOnExpiredGovAction` is `curEpoch <= gasExpiresAfter` — voting **in** the expiry epoch is still allowed
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — `curEpoch <= gasExpiresAfter` still accepts a vote cast in the expiry epoch
- **Applies to**: GOV, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `checkDisallowedVotes votes VotingOnExpiredGovAction $ \GovActionState {gasExpiresAfter} _ -> curEpoch <= gasExpiresAfter`.
  Inclusive: a vote cast in epoch `gasExpiresAfter` is accepted. RATIFY's expiry sweep
  uses the complementary strict form `gasExpiresAfter < reCurrentEpoch` (RUL-71), so the
  two agree: the action lives through epoch `gasExpiresAfter` inclusive and is removed
  in `gasExpiresAfter + 1`. `gasExpiresAfter = addEpochInterval curEpoch (pp ^. ppGovActionLifetimeL)`
  at proposal time, so an action proposed in epoch `e` with lifetime `L` accepts votes in
  epochs `e … e+L` and expires in `e+L+1`, i.e. `L+1` epochs of voting.
- **Naive-implementation trap**: `curEpoch < gasExpiresAfter`, which rejects a vote in
  the last legal epoch — and the last epoch is when contested votes land.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:360-362`
  ```haskell
  checkVotesAreNotForExpiredActions curEpoch votes =
    checkDisallowedVotes votes VotingOnExpiredGovAction $ \GovActionState {gasExpiresAfter} _ ->
      curEpoch <= gasExpiresAfter
  ```
  `:409-418` (`mkGovActionState … gasExpiresAfter = addEpochInterval curEpoch expiryInterval`).
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: action proposed in epoch 500 with `ppGovActionLifetime = EpochInterval 6`
  ⇒ `gasExpiresAfter = 506`.
  - Accepted: a vote in epoch 506 (largest accepted).
  - Rejected: a vote in epoch 507 → `VotingOnExpiredGovAction [(voter, gaid)]`.
  - Accepted: a vote in epoch 500, the proposal epoch itself.
  - Cross-check with RATIFY: in epoch 506 the action is still in the signal (not expired);
    in epoch 507 `506 < 507` holds and it is swept into `rsExpired`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs` (reject side).

### RUL-64: `UnelectedCommitteeVoters` is enforced only from **pv 11**, and is a separate predicate from `DisallowedVoters`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the pv-11 gate decides whether an unelected committee member's vote is accepted
- **Applies to**: GOV, Conway pv 11 and Dijkstra
- **Behaviour**: `when (hardforkConwayDisallowUnelectedCommitteeFromVoting $ pp ^. ppProtocolVersionL)`
  with `hardforkConwayDisallowUnelectedCommitteeFromVoting pv = pvMajor pv > natVersion @10`
  — off at pv 9 and 10, on at pv 11. It runs **before** the proposal fold and reports
  `UnelectedCommitteeVoters`. The pre-existing `checkVotersAreValid` /
  `DisallowedVoters` predicate is about which *action types* a voter role may vote on,
  and is unaffected. `VotersDoNotExist` is yet a third predicate, about whether the voter
  credential is known at all (`internVoter` failing).
- **Naive-implementation trap**: folding the three into one "bad voter" failure, or
  applying the new one before pv 11.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:478-481`
  ```haskell
  when (hardforkConwayDisallowUnelectedCommitteeFromVoting $ pp ^. ppProtocolVersionL) $
    failOnNonEmpty
      (unelectedCommitteeVoters committee committeeState gsVotingProcedures)
      (injectFailure . UnelectedCommitteeVoters)
  ```
  gate at `eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:262-263`.
- **Consequence if wrong**: accepts a vote the network rejects at pv 11.
- **Test vector**: a hot credential `h` authorised by a cold credential that is present in
  a pending `UpdateCommittee` proposal but **not** in the current committee (legal to
  authorise — RUL-57), voting on an `InfoAction`.
  - Accepted at pv 9 and pv 10.
  - Rejected at pv 11 → `UnelectedCommitteeVoters [CommitteeVoter h]`.
  - Control: the same voter, once the committee update is enacted, is accepted at pv 11.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs` (reject side at pv 11).

### RUL-65: `checkBootstrapVotes` at pv 9 allows DRep votes **only** on `InfoAction`, and all other voters only on "bootstrap" actions
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the pv-9 bootstrap rule decides which voter/action pairs are accepted
- **Applies to**: GOV, Conway pv 9 only
- **Behaviour**: gated by `hardforkConwayBootstrapPhase pv` (`pvMajor pv == 9`, an
  equality). Inside: `DRepVoter{} | gasAction gas == InfoAction -> True`;
  `DRepVoter{} -> False`; `_ -> isBootstrapAction (gasAction gas)`. So at pv 9 a DRep may
  vote on nothing but `InfoAction`, while committee and SPO voters may vote on any
  bootstrap-permitted action. At pv 10 and above the whole predicate is `pure ()`.
  `checkBootstrapProposal` is the proposal-side twin, also equality-gated on pv 9.
- **Naive-implementation trap**: gating with `pvMajor pv <= 9`, which is equivalent here
  but diverges if the gate is ever reused; or, worse, `>= 9`, which keeps the bootstrap
  restrictions forever.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:384-391`
  ```haskell
  checkBootstrapVotes pp votes
    | hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL) =
        checkDisallowedVotes votes DisallowedVotesDuringBootstrap $ \gas -> \case
          DRepVoter {} | gasAction gas == InfoAction -> True
          DRepVoter {} -> False
          _ -> isBootstrapAction $ gasAction gas
    | otherwise = pure ()
  ```
- **Consequence if wrong**: accepts a vote the network rejects at pv 9.
- **Test vector**: a registered DRep `d` voting on a `ParameterChange` action.
  - Rejected at pv 9 → `DisallowedVotesDuringBootstrap [(DRepVoter d, gaid)]`.
  - Accepted at pv 10 (subject to the threshold rules, which are a RATIFY concern).
  - Accepted at pv 9 if the action is `InfoAction`.
  - An SPO voting on the same `ParameterChange` at pv 9: accepted iff
    `isBootstrapAction (ParameterChange …)` — which depends on the specific update; a
    `HardForkInitiation` is always a bootstrap action.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs` bootstrap section.

### RUL-66: `InvalidGuardrailsScriptHash` is equality of two `StrictMaybe ScriptHash`, so "no constitution script and no proposal policy" is accepted and either one alone is not
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — equality of two `StrictMaybe ScriptHash` decides proposal acceptance, and both-absent is accepted
- **Applies to**: GOV, Conway (pv 9–11) and Dijkstra (pv 12); only for `TreasuryWithdrawals` and `ParameterChange`
- **Behaviour**: `failureUnless (actualHash == expectedHash) (InvalidGuardrailsScriptHash actualHash expectedHash)`
  where `expectedHash` is the constitution's guardrails script hash from `GovEnv` and
  `actualHash` is the policy field on the proposal. Both are `StrictMaybe`, and the
  comparison is on the whole `StrictMaybe`, so all four combinations resolve cleanly:
  `(SNothing, SNothing)` accepted; `(SJust h, SJust h)` accepted; the two mixed cases and
  `(SJust h, SJust h')` rejected. It is run **only** for `TreasuryWithdrawals` and
  `ParameterChange`; every other action type skips it.
- **Naive-implementation trap**: treating `SNothing` on the proposal side as "no policy
  required", which accepts a `ParameterChange` that omits the mandatory guardrails hash
  when the constitution has one.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:424-426, 546-558`
  ```haskell
  checkGuardrailsScriptHash expectedHash actualHash =
    failureUnless (actualHash == expectedHash) $ InvalidGuardrailsScriptHash actualHash expectedHash
  ```
- **Consequence if wrong**: accepts a proposal the network rejects.
- **Test vector**: constitution guardrails hash `SJust g`.
  - Accepted: `ParameterChange _ ppu (SJust g)`.
  - Rejected: `ParameterChange _ ppu SNothing` →
    `InvalidGuardrailsScriptHash SNothing (SJust g)`.
  - Rejected: `ParameterChange _ ppu (SJust g')` with `g' /= g`.
  - Accepted: `NewConstitution …` with any policy field — the check is not run for it.
  - With no guardrails script (`SNothing` in the constitution): `SNothing` accepted,
    `SJust g` rejected.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs`.

### RUL-67: `ProposalReturnAccountDoesNotExist` and `TreasuryWithdrawalReturnAccountsDoNotExist` are both suppressed at pv 9
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the pv-9 suppression decides acceptance of a proposal whose return account is unregistered
- **Applies to**: GOV, Conway pv 10 and 11, Dijkstra
- **Behaviour**: both live inside `unless (hardforkConwayBootstrapPhase $ pp ^. ppProtocolVersionL)`.
  At pv 9 a proposal may name a return account that does not exist, and a
  `TreasuryWithdrawals` action may name unregistered withdrawal accounts. From pv 10 both
  are checked with `isAccountRegistered` against the pre-CERTS `certDState ^. accountsL`
  — so an account registered by a certificate **in the same transaction** does **not**
  count, because CERTS runs before GOV but GOV is handed `certStateAfterCERTS`… with one
  exception: `processProposal` closes over `certDState`, which is bound from the `GovEnv`'s
  `certState`, and Conway's LEDGER passes `certStateAfterCERTS` into `GovEnv`. So an
  account registered earlier in the same transaction **does** count. Verified from the
  wiring, not from a test.
- **Naive-implementation trap**: checking against the pre-certificate account set, which
  rejects the common "register the reward account and propose in one transaction" pattern
  at pv 10+.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:504-520`
  ```haskell
  unless (hardforkConwayBootstrapPhase $ pp ^. ppProtocolVersionL) $ do
    isAccountRegistered (refundAddress ^. accountAddressCredentialL) (certDState ^. accountsL)
      ?! (injectFailure . ProposalReturnAccountDoesNotExist) refundAddress
  ```
  `GovEnv` construction with `certStateAfterCERTS` at
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:425-437`.
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: reward account `r` not registered anywhere.
  - Accepted at pv 9: a proposal with `pProcReturnAddr = r`.
  - Rejected at pv 10 → `ProposalReturnAccountDoesNotExist r`.
  - Accepted at pv 10 when the same transaction carries `RegCert (credential of r)`
    **before** the proposal (certificates are applied by CERTS first).
  - `TreasuryWithdrawals {r ↦ Coin 1}` follows the same pattern with
    `TreasuryWithdrawalReturnAccountsDoNotExist [r]`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs`; the same-transaction registration case is NONE.

---

## N. RATIFY

### RUL-68: Every acceptance test is `ratio >= threshold` with a **zero-threshold short circuit**, and `SNothing` means "never ratifiable"
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the threshold comparison and the zero-threshold short circuit decide ratification, an epoch-boundary state change
- **Applies to**: RATIFY, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: all three bodies share one shape:
  `case threshold of SJust r -> r == minBound || acceptedRatio >= unboundRational r; SNothing -> False`.
  Inclusive accept at equality. `minBound :: UnitInterval` is `0`, and the short circuit
  makes a zero threshold accept **even when the ratio is 0/0** (`%?` returns `0` on a zero
  denominator). `toRatifyVotingThreshold` maps `NoVotingAllowed -> SJust minBound`
  (so the committee automatically "accepts" `NoConfidence` and `UpdateCommittee`, on
  which it may not vote) and `NoVotingThreshold -> SNothing` (so `InfoAction` can
  **never** be ratified by anybody — it has no threshold for any body). `RATIFY` has
  `PredicateFailure = Void`: nothing here produces a failure, only acceptance or not.
- **Naive-implementation trap**: `>` instead of `>=`, which stalls an action that hits its
  threshold exactly — the normal outcome for a threshold like 1/2 with an even
  electorate. The second trap is treating an absent threshold as 0 (accept) rather than
  "never", which would ratify `InfoAction`.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:128-130`
  ```haskell
  SJust r ->
    -- short circuit on zero threshold, in which case the committee vote is `yes`
    r == minBound || acceptedRatio >= unboundRational r
  ```
  `:174-176` (SPO), `:232-236` (DRep);
  `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:338-342`;
  `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes/NonZero.hs:150-153`
  ```haskell
  x %? y | y == 0 = 0 | otherwise = x % y
  ```
- **Consequence if wrong**: an action is ratified when the network does not ratify it, or
  the reverse — an epoch-boundary divergence, which is a chain split.
- **Test vector**: committee threshold `3/5`, five registered unexpired unresigned members.
  - Accepted: 3 yes, 2 no ⇒ ratio `3/5`; `3/5 >= 3/5` — the exact boundary.
  - Rejected: 2 yes, 3 no ⇒ `2/5 >= 3/5` is false.
  - Accepted: 3 yes, 1 abstain, 1 no ⇒ abstain leaves the denominator, ratio `3/4`.
  - Degenerate: all five abstain ⇒ `0 %? 0 = 0`; `0 >= 3/5` is false ⇒ **not** accepted.
  - Degenerate: threshold `0/1` and all five abstain ⇒ short circuit ⇒ **accepted**.
  - `InfoAction`: committee, DRep and SPO thresholds are all `SNothing` ⇒ never ratified,
    regardless of votes.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs`.

### RUL-69: A committee member or DRep whose expiry epoch **equals** the current epoch is still counted; the exclusion test is strict `>`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — strict `>` keeps a member expiring this epoch in the denominator, changing the ratio
- **Applies to**: RATIFY, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: in `committeeAcceptedRatio`,
  `| currentEpoch > expiry = (yes, tot)` — the member is dropped only when the current
  epoch is **strictly** past the expiry, so `currentEpoch == expiry` still counts, in
  both numerator and denominator. In `dRepAcceptedRatio`,
  `| reCurrentEpoch > drepExpiry drepState -> (yes, tot)` — identical. And in
  `votingCommitteeThresholdInternal`'s `isActive`, `Just _ -> currentEpoch <= validUntil`
  — again inclusive. All three agree. Contrast RUL-59, where a *proposed* new member with
  expiry equal to the current epoch is rejected at proposal time.
- **Naive-implementation trap**: `>=`, which drops a member one epoch early and shifts
  both the numerator and the denominator — a ratio change that can flip a close vote.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:151-152`
  ```haskell
  accumVotes (!yes, !tot) member expiry
    | currentEpoch > expiry = (yes, tot) -- member is expired, vote "abstain" (don't count it)
  ```
  `:266-267` (DRep);
  `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:472-476`
  ```haskell
  isActive coldKey validUntil = case Map.lookup coldKey hotKeys of
    Just (CommitteeMemberResigned _) -> False
    Just _ -> currentEpoch <= validUntil
    Nothing -> False
  ```
- **Consequence if wrong**: an action is ratified when the network does not, or the
  reverse.
- **Test vector**: `currentEpoch = 500`, threshold `1/2`, two members `a` (expiry 500) and
  `b` (expiry 600); `a` votes yes, `b` votes no.
  - Correct: both count ⇒ ratio `1/2 >= 1/2` ⇒ **accepted**.
  - With `>=` as the exclusion test: `a` is dropped ⇒ ratio `0/1` ⇒ **rejected**. One
    off-by-one in an inequality flips the epoch's outcome.
  - `currentEpoch = 501`: `a` is dropped ⇒ ratio `0/1` ⇒ rejected. Correct in both
    implementations, so the divergence shows up in exactly one epoch.
  - `isActive` cross-check: with `ppCommitteeMinSize = 2`, at epoch 500 the active size
    is 2 and the threshold applies; at epoch 501 it is 1, below the minimum, so
    `votingCommitteeThresholdInternal` returns `NoVotingThreshold` ⇒ `SNothing` ⇒ the
    committee is treated as **absent** and `committeeAccepted` is `False`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs`.

### RUL-70: `validCommitteeTerm` is `all (<= addEpochInterval currentEpoch ppCommitteeMaxTermLength)` — inclusive, and re-checked at **enactment** time, not proposal time
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the inclusive term bound, re-checked at enactment, decides whether a committee update is enacted
- **Applies to**: RATIFY, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: for an `UpdateCommittee _ _ newMembers _`, every proposed expiry epoch
  must satisfy `<= addEpochInterval currentEpoch committeeMaxTermLength`, with
  `currentEpoch` the epoch in which ratification is **attempted**. A proposal that was
  well within the term when submitted therefore silently becomes unratifiable as epochs
  pass, and it stalls (no failure — RATIFY has none) until it expires by RUL-71. All other
  action types return `True`.
- **Naive-implementation trap**: validating the term once at proposal time and caching
  the verdict. The predicate is time-varying and must be re-evaluated each epoch.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:375-381`
  ```haskell
  validCommitteeTerm govAction pp currentEpoch =
    case govAction of
      UpdateCommittee _ _ newMembers _ -> withinMaxTermLength newMembers
      _ -> True
    where
      committeeMaxTermLength = pp ^. ppCommitteeMaxTermLengthL
      withinMaxTermLength = all (<= addEpochInterval currentEpoch committeeMaxTermLength)
  ```
- **Consequence if wrong**: enacts a committee update the network does not enact — an
  epoch-boundary state divergence.
- **Test vector**: `ppCommitteeMaxTermLength = EpochInterval 73`, proposal submitted in
  epoch 500 with `newMembers = {k ↦ EpochNo 573}`.
  - Ratification attempted in epoch 500: limit `573`; `573 <= 573` ⇒ **valid**.
  - Ratification attempted in epoch 501: limit `574`; still valid.
  - Same proposal with `{k ↦ EpochNo 574}` in epoch 500: limit `573`; `574 <= 573` is
    false ⇒ **not ratified this epoch**, silently, and retried next epoch when it becomes
    valid.
  - Empty `newMembers`: `all` over an empty map is `True` ⇒ valid.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs:873-916`.

### RUL-71: The expiry sweep is `gasExpiresAfter < reCurrentEpoch` and runs **only on the not-ratified branch**, after the recursive call
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the expiry sweep decides which actions are dropped, and it runs only on the not-ratified branch
- **Applies to**: RATIFY, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: an action that *is* ratified never reaches the expiry test, so an action
  can be ratified in the very epoch after its expiry epoch would have removed it, provided
  every other condition holds — ratification wins over expiry. On the not-ratified branch
  the recursion processes the *rest* of the signal first and only then adds this action to
  `rsExpired` if `gasExpiresAfter < reCurrentEpoch`. Strict `<`, so an action whose
  `gasExpiresAfter == reCurrentEpoch` survives the epoch — matching GOV's inclusive
  `curEpoch <= gasExpiresAfter` (RUL-63). The empty-signal base case sets
  `ensTreasury .~ Coin 0`.
- **Naive-implementation trap**: sweeping expired actions before attempting
  ratification, which drops an action the network ratifies. Or `<=`, which expires it an
  epoch early.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:353-360`
  ```haskell
  else do
    st' <- trans @(RATIFY era) $ TRC (env, st, RatifySignal sigs)
    if gasExpiresAfter < reCurrentEpoch
      then pure $ st' & rsExpiredL %~ Set.insert gasId
      else pure st'
  ```
- **Consequence if wrong**: an action is dropped that the network enacts.
- **Test vector**: action with `gasExpiresAfter = 506`.
  - `reCurrentEpoch = 506`: not expired (`506 < 506` false); still eligible.
  - `reCurrentEpoch = 507`: expired; added to `rsExpired` **if** it was not ratified.
  - `reCurrentEpoch = 507` and the action meets every acceptance condition: it is
    **ratified**, not expired — the expiry branch is unreachable.
  - Cross-check with GOV (RUL-63): a vote at epoch 507 is rejected, so a stale action can
    only be ratified on votes cast at or before 506.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs`.

### RUL-72: `withdrawalCanWithdraw` is `sum <= treasury` — inclusive, and it is the **only** treasury bound in RATIFY
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the inclusive treasury bound decides whether a withdrawal is enacted
- **Applies to**: RATIFY, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `withdrawalCanWithdraw (TreasuryWithdrawals m _) treasury = Map.foldr' (<+>) zero m <= treasury`,
  and `True` for every other action. Inclusive: a withdrawal that empties the treasury
  exactly is ratified. The `treasury` compared is `ensTreasury` from the `EnactState`,
  which is decremented by each withdrawal already enacted **this same epoch** (RATIFY
  recurses with the updated `EnactState`), so a sequence of withdrawals is checked
  cumulatively, in `reorderActions` priority order — `TreasuryWithdrawals` has
  `actionPriority 5`, so it is processed after `ParameterChange` and before `InfoAction`.
- **Naive-implementation trap**: `<` (rejects the exact-drain case), or checking each
  withdrawal against the epoch's *initial* treasury, which over-enacts when two
  withdrawals together exceed it.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:292-295`
  ```haskell
  withdrawalCanWithdraw (TreasuryWithdrawals m _) treasury =
    Map.foldr' (<+>) zero m <= treasury
  withdrawalCanWithdraw _ _ = True
  ```
  ordering at `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:534-544`.
- **Consequence if wrong**: enacts a withdrawal the network does not, draining the
  treasury below zero in your state.
- **Test vector**: `ensTreasury = 1_000_000_000`.
  - Ratified: one `TreasuryWithdrawals` totalling exactly `1_000_000_000`.
  - Not ratified: totalling `1_000_000_001` — the action stalls, no failure is produced,
    and it is retried next epoch.
  - Two withdrawals of `600_000_000` each, both otherwise acceptable: the first is
    enacted (`600_000_000 <= 1_000_000_000`), the second sees
    `ensTreasury = 400_000_000` and is **not** ratified.
  - Degenerate: `ensTreasury = 0` and a withdrawal of `Coin 0` — but GOV already
    rejected the zero-sum proposal (RUL-60), so this is unreachable from a valid chain.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs`.

### RUL-73: The SPO ratio's denominator is `totalActiveStake − abstainStake`, taken from **two different sources**, and non-voting SPOs default differently per action type and per version
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the denominator's two sources and the per-action, per-version defaults decide ratification
- **Applies to**: RATIFY, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `toInteger yesStake %? (unCoin (unNonZero totalActiveStake) - toInteger abstainStake)`.
  `totalActiveStake` is the `PoolDistr`'s recorded total; `abstainStake` is accumulated by
  folding `individualTotalPoolStake` over `individualPoolStake`. The two are not
  guaranteed to be derived from the same sum in a hand-rolled implementation. A
  non-voting SPO is treated as:
  - `HardForkInitiation`: **no** (contributes to neither accumulator, so it stays in the
    denominator);
  - at pv 9 (`hardforkConwayBootstrapPhase`): **abstain** for every other action;
  - from pv 10: whatever `defaultStakePoolVote` says — `DefaultNoConfidence` counts as
    **yes** on a `NoConfidence` action, `DefaultAbstain` counts as abstain, anything else
    counts as no.
  `VoteNo` adds to neither accumulator, so it stays in the denominator; `Abstain` is
  subtracted from it.
- **Naive-implementation trap**: computing the denominator as `Σ stake − Σ abstain` from
  one traversal. That is arithmetically the same *only if* `totalActiveStake` equals the
  sum of `individualTotalPoolStake`; if the `PoolDistr`'s recorded total ever differs
  (rounding in the compact representation, a pool present with zero stake), the ratios
  differ and a close vote flips.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:207-226`
  ```haskell
  toInteger yesStake %? (unCoin (unNonZero totalActiveStake) - toInteger abstainStake)
    where
      accumStake (!yes, !abstain) poolId distr =
        let CompactCoin stake = individualTotalPoolStake distr
            vote = Map.lookup poolId gasStakePoolVotes
         in case vote of
              Nothing
                | HardForkInitiation {} <- pProcGovAction -> (yes, abstain)
                | hardforkConwayBootstrapPhase pv -> (yes, abstain + stake)
                | otherwise -> case defaultStakePoolVote poolId reStakePools reAccounts of
                    DefaultNoConfidence | NoConfidence {} <- pProcGovAction -> (yes + stake, abstain)
                    DefaultAbstain -> (yes, abstain + stake)
                    _ -> (yes, abstain)
  ```
- **Consequence if wrong**: an action is ratified when the network does not.
- **Test vector**: three pools with stake 40, 30, 30 (total 100), threshold `1/2`,
  action `ParameterChange`.
  - pv 10, pool A votes yes (40), pool B votes no (30), pool C does not vote and has no
    default: ratio `40 / (100 − 0) = 2/5`; `2/5 >= 1/2` false ⇒ not ratified.
  - pv 9, same votes: C's non-vote counts as abstain ⇒ ratio `40 / (100 − 30) = 4/7`;
    `4/7 >= 1/2` true ⇒ **ratified**. Same votes, opposite outcome across pv 9/10.
  - `HardForkInitiation` with the same votes at pv 9: C's non-vote counts as **no**
    (denominator keeps it) ⇒ ratio `40/100` ⇒ not ratified.
  - Degenerate: every pool abstains ⇒ denominator `0` ⇒ `%?` yields `0` ⇒ not ratified
    unless the threshold is `minBound`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs`.

### RUL-74: The DRep denominator excludes both abstain kinds, and `DRepAlwaysNoConfidence` contributes **yes** on a `NoConfidence` action and **no** on every other
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the excluded abstain kinds and `DRepAlwaysNoConfidence`'s per-action side decide ratification
- **Applies to**: RATIFY, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: folding over `reDRepDistr`:
  - `DRepCredential cred` unregistered, or expired (`reCurrentEpoch > drepExpiry`) ⇒
    contributes to neither accumulator (effectively abstain).
  - registered and unexpired: no vote ⇒ `(yes, tot + stake)`; `VoteYes` ⇒ `(yes + stake, tot + stake)`;
    `Abstain` ⇒ `(yes, tot)`; `VoteNo` ⇒ `(yes, tot + stake)`.
  - `DRepAlwaysNoConfidence` ⇒ `(yes + stake, tot + stake)` for `NoConfidence`,
    `(yes, tot + stake)` otherwise.
  - `DRepAlwaysAbstain` ⇒ `(yes, tot)`.
  So "did not vote" and "voted no" are indistinguishable in the ratio, while
  "abstained", "unregistered" and "expired" are all removed from the denominator.
- **Naive-implementation trap**: putting unregistered or expired DReps in the denominator
  as implicit "no" votes, which lowers every ratio and stalls actions the network enacts.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:261-281`
  ```haskell
  accumStake (!yes, !tot) drep (CompactCoin stake) = case drep of
    DRepCredential cred -> case Map.lookup cred reDRepState of
      Nothing -> (yes, tot)
      Just drepState
        | reCurrentEpoch > drepExpiry drepState -> (yes, tot)
        | otherwise -> case Map.lookup cred gasDRepVotes of
            Nothing -> (yes, tot + stake)
            Just VoteYes -> (yes + stake, tot + stake)
            Just Abstain -> (yes, tot)
            Just VoteNo -> (yes, tot + stake)
    DRepAlwaysNoConfidence -> case govAction of
      NoConfidence _ -> (yes + stake, tot + stake)
      _ -> (yes, tot + stake)
    DRepAlwaysAbstain -> (yes, tot)
  ```
- **Consequence if wrong**: an action is ratified when the network does not, or the
  reverse.
- **Test vector**: `reDRepDistr = {DRepCredential d₁ ↦ 50, DRepCredential d₂ ↦ 30, DRepAlwaysAbstain ↦ 20}`,
  threshold `1/2`, action `ParameterChange`, current epoch 500.
  - `d₁` votes yes, `d₂` does not vote, both unexpired: ratio `50/80`;
    `50/80 >= 1/2` ⇒ ratified.
  - `d₂` expired (`drepExpiry = 499`): ratio `50/50 = 1` ⇒ ratified.
  - `d₁` votes yes, `d₂` votes yes but is **unregistered** (absent from `reDRepState`
    though present in the distribution): ratio `50/50` ⇒ ratified — the yes vote of an
    unregistered DRep is discarded, not counted.
  - `DRepAlwaysAbstain`'s 20 is never in the denominator, in any of the above.
  - Degenerate: only `DRepAlwaysAbstain` in the distribution ⇒ `0 %? 0 = 0` ⇒ not
    ratified unless the threshold is `minBound`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs`.

---

## O. Dijkstra — sub-transactions and the new predicates

### RUL-75: `legacyMode` is set by the **languages used**, not by a protocol version: any Plutus language `<= PlutusV3` anywhere in the batch turns it on
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the language-derived `legacyMode` selects which withdrawal and conservation rules apply to the whole batch
- **Applies to**: UTXO and ENTITIES, Dijkstra (pv 12)
- **Behaviour**: `dsattPlutusLegacyMode = not $ Set.null $ Set.filter (<= PlutusV3) languagesUsed`,
  computed once when the annotated transaction is built and then read by both
  `dijkstraUtxoTransition` (for the second, per-transaction value-conservation check —
  RUL-77) and `dijkstraEntitiesTransition` (for the exact-drain-vs-`<=` withdrawal
  choice — RUL-78). `languagesUsed` spans the top-level transaction **and every
  sub-transaction**. So a batch is in legacy mode if *any* member uses PlutusV1, V2 or
  V3; only a batch that is entirely native-script or entirely PlutusV4-and-above escapes
  it. Note that `eraMaxLanguage` for Dijkstra is `PlutusV3` (`UTX-67`), so in practice
  every Plutus batch is currently in legacy mode.
- **Naive-implementation trap**: keying legacy mode off the protocol version, or off the
  top-level transaction alone. A batch whose top-level transaction has no scripts but
  whose sub-transaction uses PlutusV2 **is** in legacy mode.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:146-153`
  ```haskell
  languagesUsed = Set.fromList [plutusLanguage spr | (_, SupportedPlutusRunnable spr) <- plutusScriptsUsed]
  …
  , dsattPlutusLegacyMode = not $ Set.null $ Set.filter (<= PlutusV3) languagesUsed
  ```
  consumers at `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:416` and
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:277`.
- **Consequence if wrong**: applies the wrong withdrawal rule and the wrong conservation
  rule to an entire batch — accepts transactions the network rejects, and vice versa.
- **Test vector**: a batch with one top-level transaction and one sub-transaction.
  - `languagesUsed = {}` (no Plutus at all) ⇒ legacy mode **off**.
  - `languagesUsed = {PlutusV3}` ⇒ legacy mode **on** (`PlutusV3 <= PlutusV3`).
  - `languagesUsed = {PlutusV1}` from the sub-transaction only ⇒ legacy mode **on**.
  - `languagesUsed = {DijkstraPlutusV4}` only ⇒ legacy mode **off** — but such a script
    cannot currently be used, since `eraMaxLanguage @DijkstraEra = PlutusV3`.
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs` (`ValueNotConservedInLegacyMode` exercises the legacy path); the sub-transaction-only case is NONE.

### RUL-76: Dijkstra checks inputs against the UTxO **twice** — `allInputs` against the original UTxO and spending `inputs` against the current one
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the two input checks against two different UTxOs are what prevent a batch double-spend
- **Applies to**: UTXO and SUBUTXO, Dijkstra (pv 12)
- **Behaviour**: the top-level rule runs
  `validateBadInputsUTxO originalUtxo allInputs` and then
  `validateBadInputsUTxO (utxosUtxo utxos) inputs`. `originalUtxo` is the UTxO at the
  start of the block's LEDGER application for this transaction; `utxosUtxo utxos` is the
  UTxO after every sub-transaction in this batch has been applied. The second check is
  what prevents a top-level transaction from double-spending an input that one of its own
  sub-transactions already consumed. SUBUTXO does the same, with `inputs ∪ refInputs`
  against `originalUtxo` and `inputs` against the running UTxO — note the sub-transaction
  form unions in **reference** inputs but not collateral inputs, while the top-level form
  uses `allInputsTxBodyF`. Sharpens `UTX-53`, `UTX-68`.
- **Naive-implementation trap**: performing one check against a single UTxO. Against the
  original, a double-spend inside the batch is accepted; against the current, a legitimate
  reference input that a sub-transaction consumed is rejected.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:385-392`
  ```haskell
  let allInputs = txBody ^. allInputsTxBodyF
      inputs = txBody ^. inputsTxBodyL
  runTest $ Shelley.validateBadInputsUTxO originalUtxo allInputs
  runTest $ Shelley.validateBadInputsUTxO (utxosUtxo utxos) inputs
  ```
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:245-248`.
- **Consequence if wrong**: accepts a batch that double-spends, which mints ada.
- **Test vector**: UTxO contains entry `i`. Batch = one sub-transaction `S` spending `i`,
  plus a top-level transaction `T`.
  - Accepted: `T` spends a different pre-existing entry `j`.
  - Rejected: `T` also spends `i` ⇒ the first check passes (`i` **is** in
    `originalUtxo`), the second fails ⇒ `BadInputsUTxO {i}`.
  - Rejected: `T` spends `k`, which is in neither UTxO ⇒ **two** `BadInputsUTxO {k}`
    failures, one per check.
  - Accepted: `T` *references* `i` without spending it — `allInputs` includes it and it is
    in `originalUtxo`; the second check looks only at spending inputs.
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs`.

### RUL-77: Dijkstra value conservation is **batch-wide**, plus a second per-transaction check that runs only in legacy mode and uses the post-sub-transaction `PState`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — batch-wide conservation plus the legacy per-transaction check is where a batch can mint ada
- **Applies to**: UTXO, Dijkstra (pv 12)
- **Behaviour**: the primary check is
  `validateValueNotConservedUTxO pp originalUtxo originalPState txBody` where
  `dijkstraConsumed = getConsumedValue pp (const Nothing)` — note the **`const Nothing`**
  refund lookup, so deposit refunds contribute nothing to the batch-wide `consumed`
  (they come from the certificates instead, `UTX-56`), and `getConsumedDijkstraValue`
  sums the top-level body **plus every sub-transaction body**. The second check is
  `when (stAnnTx ^. plutusLegacyModeStAnnTxG)` and evaluates the *same* function on
  `txBody & subTransactionsTxBodyL .~ mempty` against **`postSubsPState`** — the pool
  state after the sub-transactions have run, so that a pool registered by a
  sub-transaction and re-registered by the top-level transaction is not charged twice.
  Its failure constructor is `ValueNotConservedInLegacyMode`, distinct from
  `ValueNotConservedUTxO`. Sharpens `UTX-54`.
- **Naive-implementation trap**: running the second check with the *original* `PState`,
  which double-charges the pool deposit and rejects a valid batch; or running it outside
  legacy mode, which rejects a batch that deliberately balances only across its members.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:402-423`
  ```haskell
  runTest $ first (fmap Shelley.ValueNotConservedUTxO) $
    validateValueNotConservedUTxO pp originalUtxo originalPState txBody
  when (stAnnTx ^. plutusLegacyModeStAnnTxG) $
    runTest $ first (fmap ValueNotConservedInLegacyMode) $
      validateValueNotConservedUTxO pp originalUtxo postSubsPState (txBody & subTransactionsTxBodyL .~ mempty)
  ```
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:76, 90-100`.
- **Consequence if wrong**: accepts a batch the network rejects, minting ada.
- **Test vector**: `ppPoolDeposit = 500_000_000`. Batch: sub-transaction `S` registers
  pool `P`; top-level `T` registers pool `P` again (a re-registration once `S` has run).
  - Batch-wide check with `originalPState` (where `P` is unregistered): the *whole batch*
    charges one deposit — `shelleyTotalDepositsTxCerts` dedups by pool id across the
    combined certificate list. Balanced input covers `500_000_000`.
  - Legacy-mode check on `T` alone with `postSubsPState` (where `P` **is** registered):
    `T`'s deposit contribution is `0`, so `T` in isolation must balance without a
    deposit. With `originalPState` it would be `500_000_000` and the check would fail
    with `ValueNotConservedInLegacyMode`.
  - Non-legacy batch (PlutusV4-only or script-free): the second check is skipped entirely,
    so `T` alone need not balance.
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs` (`UTX-83` notes the donation term is covered only here).

### RUL-78: Dijkstra ENTITIES chooses between **exact drain** and **`<=` balance** on `legacyMode`, and the two paths report different constructors
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — `legacyMode` selects exact drain or `<=` balance, two different acceptance sets
- **Applies to**: ENTITIES and SUBENTITIES, Dijkstra (pv 12)
- **Behaviour**: `validateWithdrawals legacyMode network withdrawals accounts`:
  - `legacyMode = True` ⇒ `withdrawalsThatDoNotDrainAccounts` (`==`) and the incomplete
    class is `IncompleteWithdrawals`;
  - `legacyMode = False` ⇒ `withdrawalsThatExceedAccountBalance` (`<=`, inclusive) and
    the over-drawn class is `ExceededBalancesInWithdrawals`.
  In both paths the `missing` class (account absent or wrong network) is reported as
  `MissingAccountsInWithdrawals`. So the *same* partial withdrawal is rejected in legacy
  mode and accepted otherwise. Sharpens `UTX-55`.
- **Naive-implementation trap**: implementing only one of the two, or fusing the two
  reject constructors.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:336-354`
  ```haskell
  validateWithdrawals legacyMode network withdrawals accounts = do
    missingWithdrawals <-
      if legacyMode
        then do let (missingWithdrawals, incompleteWithdrawals) = case withdrawalsThatDoNotDrainAccounts … 
                failOnNonEmptyMap incompleteWithdrawals IncompleteWithdrawals
                pure missingWithdrawals
        else do let (missingWithdrawals, exceededWithdrawals) = case withdrawalsThatExceedAccountBalance …
                failOnNonEmptyMap exceededWithdrawals ExceededBalancesInWithdrawals
                pure missingWithdrawals
    failOnNonEmptyMap missingWithdrawals $ MissingAccountsInWithdrawals . Withdrawals . NEM.toMap
  ```
  `libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:225-229`.
- **Consequence if wrong**: rejects a batch the network accepts (partial withdrawal
  outside legacy mode), or accepts one it rejects.
- **Test vector**: registered account balance `1_000_000`.
  - legacy mode **on**: accepted at exactly `1_000_000`; rejected at `999_999` →
    `IncompleteWithdrawals {ra ↦ Mismatch 999999 1000000}`; rejected at `1_000_001`.
  - legacy mode **off**: accepted at `999_999`, at `1_000_000` (the largest accepted) and
    at `Coin 0`; rejected at `1_000_001` →
    `ExceededBalancesInWithdrawals {ra ↦ Mismatch 1000001 1000000}`.
  - Both modes: withdrawal from an unregistered account →
    `MissingAccountsInWithdrawals`, whatever the amount, including `Coin 0`.
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/EntitiesSpec.hs` (`IncompleteWithdrawals`, `ExceededBalancesInWithdrawals`).

### RUL-79: `validateBatchWithdrawals` caps the **summed** withdrawals per account across the whole batch at the *original* balance, with a strict `>` rejection
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the summed cap against the original balance is what stops a batch creating ada
- **Applies to**: UTXO, Dijkstra (pv 12)
- **Behaviour**: `Map.unionsWith (<>)` over the top-level withdrawal map and every
  sub-transaction's, then reject any account where `withdrawn > balance`. Equality is
  accepted. The balance is looked up in `originalCertState ^. certDStateL . accountsL`
  — the accounts **before any transaction in the batch ran** — and an unregistered
  account is treated as balance `mempty`, i.e. `Coin 0`, *without* a separate "missing
  account" failure here (ENTITIES reports that, RUL-78). So a withdrawal of `Coin 0` from
  an unregistered account passes this predicate (`0 > 0` is false) and is caught only by
  ENTITIES; a withdrawal of `Coin 1` from an unregistered account fails **both**.
- **Naive-implementation trap**: checking each member's withdrawals independently, which
  lets a batch of `n` sub-transactions each withdraw the full balance; or treating an
  unregistered account as an error here.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:273-294`
  ```haskell
  let allWithdrawals = Map.unionsWith (<>) $ unWithdrawals (tx ^. bodyTxL . withdrawalsTxBodyL)
        : [ unWithdrawals $ subTx ^. bodyTxL . withdrawalsTxBodyL | subTx <- OMap.elems $ tx ^. bodyTxL . subTransactionsTxBodyL ]
      badWithdrawals = Map.mapMaybeWithKey (\acctAddr withdrawn ->
        let balance = getAccountBalance acctAddr
         in if withdrawn > balance then Just Mismatch {mismatchSupplied = withdrawn, mismatchExpected = balance} else Nothing) allWithdrawals
  …
  getAccountBalance (AccountAddress _ (AccountId cred)) = case lookupAccountState cred accounts of
    Nothing -> mempty -- unregistered account, 0 balance
  ```
- **Consequence if wrong**: accepts a batch the network rejects, creating ada.
- **Test vector**: registered account `r` with original balance `1_000_000`.
  - Accepted: top-level withdraws `600_000`, sub-transaction withdraws `400_000` ⇒
    sum `1_000_000` (the largest accepted).
  - Rejected: `600_000` + `400_001` ⇒ sum `1_000_001` →
    `WithdrawalsExceedAccountBalance {r ↦ Mismatch (Coin 1000001) (Coin 1000000)}`.
  - Rejected: two sub-transactions each withdrawing `1_000_000` ⇒ sum `2_000_000`.
  - Degenerate: `Coin 0` from an unregistered account ⇒ **passes** this predicate;
    `Coin 1` from an unregistered account ⇒ `Mismatch (Coin 1) (Coin 0)`.
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/EntitiesSpec.hs` (`WithdrawalsExceedAccountBalance`), reject side.

### RUL-80: `AccountBalanceInterval` is the only place in the ledger with an **explicitly named** inclusive lower bound and exclusive upper bound
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the inclusive lower and exclusive upper end decide acceptance at exactly the upper bound
- **Applies to**: ENTITIES and SUBENTITIES, Dijkstra (pv 12)
- **Behaviour**: four constructors, four boundary shapes:
  `AccountBalanceLowerBound (Inclusive lo) -> lo <= bal`;
  `AccountBalanceUpperBound (Exclusive hi) -> bal < hi`;
  `AccountBalanceBothBounds (Inclusive lo) (Exclusive hi) -> lo <= bal && bal < hi`;
  `AccountBalanceExact n -> bal == n`.
  The `Inclusive`/`Exclusive` wrappers are part of the on-wire type, so the inclusivity is
  not inferable from the rule alone. `validateAccountBalanceIntervals` reads the accounts
  **as of the ENTITIES call** (after sub-ledgers, before this transaction's certificates);
  `validateStartingAccountBalanceIntervals` reads `originalAccounts`, the state before the
  whole batch. Both split failures three ways: wrong network, missing account, out of
  range. An unregistered account is `MissingAccountsIn…`, never "balance 0".
- **Naive-implementation trap**: making the upper bound inclusive, which is the natural
  reading of "balance must be at most X". The interval is half-open, exactly like
  `ValidityInterval` (RUL-07).
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:398-403`
  ```haskell
  accountBalanceIntervalContains bal = \case
    AccountBalanceLowerBound (Inclusive lo) -> lo <= bal
    AccountBalanceUpperBound (Exclusive hi) -> bal < hi
    AccountBalanceBothBounds (Inclusive lo) (Exclusive hi) -> lo <= bal && bal < hi
    AccountBalanceExact n -> bal == n
  ```
  `:414-426` (`categorizeAccountBalanceIntervals`), `:428-460`.
- **Consequence if wrong**: accepts a transaction the network rejects at exactly the
  upper bound.
- **Test vector**: registered account `r` with balance `Coin 1_000_000`.
  - `AccountBalanceLowerBound (Inclusive 1_000_000)` ⇒ accepted; `Inclusive 1_000_001` ⇒
    rejected → `BalancesOutsideAccountBalanceIntervals {r ↦ (Coin 1000000, interval)}`.
  - `AccountBalanceUpperBound (Exclusive 1_000_001)` ⇒ accepted (largest accepted
    exclusive bound is balance + 1); `Exclusive 1_000_000` ⇒ **rejected**.
  - `AccountBalanceBothBounds (Inclusive 1_000_000) (Exclusive 1_000_001)` ⇒ accepted —
    the tightest interval that admits exactly this balance.
  - `AccountBalanceExact (Coin 1_000_000)` ⇒ accepted; `Coin 999_999` ⇒ rejected.
  - Unregistered account with any interval ⇒
    `MissingAccountsInAccountBalanceIntervals`, not a range failure.
  - Wrong network in the `AccountAddress` ⇒
    `WrongNetworkInAccountBalanceIntervals`, and the account is **not** also reported as
    missing (the categorisation is a three-way partition).
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/EntitiesSpec.hs` (both `AccountBalanceUpperBound` and `BalancesOutsideAccountBalanceIntervals` appear) and `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Examples.hs`; whether the exact `bal == hi - 1` / `bal == hi` pair is asserted is **UNVERIFIED** — read the `AccountBalanceUpperBound` cases in `EntitiesSpec.hs` to settle it.

### RUL-81: Dijkstra's reference-script size bound is **batch-wide** — the top-level transaction plus every sub-transaction, each measured non-distinctly
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the batch-wide, non-distinct size decides acceptance against the reference-script cap
- **Applies to**: LEDGER, Dijkstra (pv 12)
- **Behaviour**: `batchNonDistinctRefScriptsSize utxo tx = txNonDistinctRefScriptsSize utxo tx + Σ over subTransactions`,
  compared `<= ppMaxRefScriptSizePerTxG` (still the hardcoded 204 800). Because each
  member is measured with `txNonDistinctRefScriptsSize` *independently*, the **same**
  reference script used by the top-level transaction and by a sub-transaction is counted
  **twice** — the per-transaction dedup of "an input that is both spending and reference"
  does not extend across batch members. The failure is
  `DijkstraTxRefScriptsSizeTooBig`, a distinct constructor from Conway's
  `ConwayTxRefScriptsSizeTooBig`.
- **Naive-implementation trap**: measuring only the top-level transaction (Conway's
  formula), which accepts a batch the network rejects; or deduplicating across members.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:282-288`
  ```haskell
  batchNonDistinctRefScriptsSize utxo tx =
    txNonDistinctRefScriptsSize utxo tx
      + getSum (foldMap' (Sum . txNonDistinctRefScriptsSize utxo) (tx ^. bodyTxL . subTransactionsTxBodyL))
  ```
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:350-358`.
- **Consequence if wrong**: accepts a batch the network rejects.
- **Test vector**: one UTxO entry carrying a reference script of 102 400 bytes.
  - Accepted: the top-level transaction alone references it, plus one sub-transaction
    referencing a second 102 400-byte script ⇒ total 204 800.
  - Rejected: both the top-level transaction **and** a sub-transaction reference the
    *same* 102 401-byte entry ⇒ total 204 802 →
    `DijkstraTxRefScriptsSizeTooBig (Mismatch 204802 204800)` — even though only 102 401
    distinct bytes exist.
  - Conway control: the same top-level transaction alone measures 102 401 and is accepted.
- **Existing golden data**: NONE — no test in the repository mentions `DijkstraTxRefScriptsSizeTooBig`.

### RUL-82: SUBUTXO repeats a **subset** of the top-level checks per sub-transaction, and the omissions are as load-bearing as the inclusions
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — which top-level checks SUBUTXO omits decides what a sub-transaction may get away with
- **Applies to**: SUBUTXO, Dijkstra (pv 12)
- **Behaviour**: each sub-transaction is checked for validity interval, forecast,
  `OutputTooBigUTxO`, empty input set, both bad-input checks, boot-address attributes,
  `BabbageOutputTooSmallUTxO`, output network and body network. It is **not** checked for
  fee (`FeeTooSmallUTxO` is `error "Impossible"` in the injection), value conservation,
  transaction size, execution units, collateral, `WrongNetworkWithdrawal` (that moves to
  SUBENTITIES) or `BabbageNonDisjointRefInputs`. On `Phase2Invalid` at the **top level**
  the sub-transaction's UTxO update is skipped entirely — `pure utxoState` — so a
  sub-transaction's outputs never materialise when the batch is phase-2 invalid, and its
  treasury donation is dropped with them. Sharpens `UTX-68`.
- **Naive-implementation trap**: running the full UTXO rule per sub-transaction, which
  rejects every batch (no sub-transaction pays a fee or balances on its own); or applying
  a sub-transaction's outputs on the phase-2-invalid path.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:233-265`
  ```haskell
  case topTxIsPhase2Valid of
    Phase2Valid -> Shelley.updateUTxOAndInstantStake txBody (\a b -> tellEvent $ TxUTxODiff a b)
                     (utxoState & utxosDonationL <>~ txBody ^. treasuryDonationTxBodyL)
    Phase2Invalid -> pure utxoState
  ```
  omission list at `:307-333` (`dijkstraUtxoToDijkstraSubUtxoPredFailure` — every omitted
  check maps to `error "Impossible: … for SUBUTXO"`).
- **Consequence if wrong**: rejects a batch the network accepts, or applies state a
  phase-2-invalid batch must not apply.
- **Test vector**: batch with one sub-transaction `S` producing one output of
  `Coin 857_690` and consuming an input of `Coin 857_690`, and a top-level transaction
  paying the whole batch's fee.
  - Accepted: `S` has zero fee — SUBUTXO never checks a fee.
  - Rejected: `S` has an empty spending input set → `SubInputSetEmptyUTxO`, even though
    the top-level transaction has inputs.
  - Rejected: `S`'s output is `Coin 857_689` → `SubBabbageOutputTooSmallUTxO`.
  - Rejected: `S`'s validity interval excludes the current slot →
    `SubOutsideValidityIntervalUTxO` — the interval is checked **per member**, so every
    member must be valid at the same slot.
  - Phase-2-invalid batch: `S`'s output does **not** appear in the UTxO, and its
    `treasuryDonation` is not accumulated.
- **Existing golden data**: NONE — no test in the repository mentions `SubInputSetEmptyUTxO` or `SubBabbageOutputTooSmallUTxO`.

---

## P. Predicate interaction — when two checks could both fire

### RUL-83: No predicate short-circuits, so a transaction on one boundary is routinely rejected for a *second*, unexpected reason
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the accumulated failure list, in its exact order, is what `ApplyTxError` carries to clients
- **Applies to**: every rule, all eras
- **Behaviour**: `runClause (Predicate cond orElse val)` records the failure and returns a
  dummy value, so execution continues into every later predicate and every later
  `SubTrans` (`UTX-01`). Consequently a boundary probe almost never yields a
  single-element failure list, and the *first* failure in the list is frequently not the
  one the test was aiming at. The accumulator is built in reverse execution order and
  sub-rule failures are re-reversed on the way out (`UTX-02`). Concretely, these pairs
  always co-fire:
  - a nonexistent input ⇒ `BadInputsUTxO` **and** `ValueNotConservedUTxO` (the input
    contributes nothing to `consumed`);
  - a fee one lovelace short ⇒ `FeeTooSmallUTxO` **and** `ValueNotConservedUTxO`, unless
    the outputs were adjusted to match;
  - an output below the minimum ⇒ `OutputTooSmallUTxO` **and**, if the shortfall was
    taken from the fee, `FeeTooSmallUTxO`;
  - a collateral input missing from the UTxO ⇒ `BadInputsUTxO`, `NoCollateralInputs`
    **and** `InsufficientCollateral` (RUL-34);
  - a `RegDRepTxCert` with a wrong deposit ⇒ `ConwayDRepIncorrectDeposit` **and**
    `ValueNotConservedUTxO`, because `conwayDRepDepositsTxCerts` charges
    `ppDRepDeposit` regardless of what the certificate declared (RUL-21).
- **Naive-implementation trap**: returning the first failure and stopping. The verdict
  agrees, the `ApplyTxError` does not, and every ordered-list conformance assertion fails.
- **Evidence**: `libs/small-steps/src/Control/State/Transition/Extended.hs:703-708`
  ```haskell
  runClause (Predicate cond orElse val) =
    case vp of
      ValidateNone -> pure val
      _ -> case cond of
        Success x -> pure x
        Failure errs -> modify (first (map orElse (reverse (NE.toList errs)) <>)) >> pure val
  ```
- **Consequence if wrong**: same accept/reject verdict, different reported reason —
  breaks any conformance test that compares failure sets, and misleads operators.
- **Test vector**: Shelley transaction with an empty input set, fee 0, and `ttl` in the
  past. Expected accumulated list, newest first:
  `[ValueNotConservedUTxO, FeeTooSmallUTxO, InputSetEmptyUTxO, ExpiredUTxO]` — four
  failures for three defects, because the empty input set also breaks conservation.
  Contrast the single-defect probe: fee one lovelace short **with outputs reduced by one
  lovelace to keep the balance** yields exactly `[FeeTooSmallUTxO]`. Every boundary test
  vector in this file assumes the value equation has been re-balanced; if it has not, add
  `ValueNotConservedUTxO` to the expected set.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:322-326`, `:379-403` (two-failure assertions).

### RUL-84: A phase-2-invalid transaction skips **certificates, withdrawals, GOV, the treasury check, the reference-script check and the donation** — so a boundary violation in any of those is not reachable
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the rules skipped for a phase-2-invalid transaction decide what such a transaction may contain
- **Applies to**: LEDGER, Alonzo (pv 5) → Dijkstra (pv 12)
- **Behaviour**: Conway's LEDGER wraps CERTS, GOV, `validateTreasuryValue`,
  `validateRefScriptSize` and `validateWithdrawalsDelegated` in
  `if tx ^. isPhase2ValidTxL == Phase2Valid`, and `updateTreasuryDonation` is a
  no-op on `Phase2Invalid`. Dijkstra does the same around ENTITIES and GOV. From Alonzo
  on, the certificate rule and the withdrawal check are likewise skipped (`UTX-28`,
  `UTX-66`). So *every* boundary in sections A (except RUL-01 pre-Conway), K, L, M is
  **unreachable** for a transaction whose `IsValid` flag is `False` — the transaction is
  accepted into the block, only the collateral is taken, and the offending certificate has
  no effect. UTXOW and UTXO still run in full.
- **Naive-implementation trap**: validating certificates before consulting the `IsValid`
  flag, which rejects a phase-2-invalid transaction the network accepts — and a
  phase-2-invalid transaction with a deliberately malformed certificate is a cheap way to
  probe exactly this.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:376-442`
  ```haskell
  (utxoState', certStateAfterCERTS) <-
    if tx ^. isPhase2ValidTxL == Phase2Valid
      then do … runTest $ validateTreasuryValue …; runTest $ validateRefScriptSize …; … trans @(EraRule "CERTS" era) …
      else pure (utxoState, certState)
  ```
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxo.hs:221-224` (donation);
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:418-467`.
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: a transaction whose Plutus script fails, with `IsValid = False`,
  carrying `UnRegCert c` for an unregistered `c`, a withdrawal of the wrong amount, a
  proposal with a wrong deposit, `currentTreasuryValue = SJust (Coin 1)` (wrong), and
  400 kB of reference scripts.
  - **Accepted**: none of `StakeKeyNotRegisteredDELEG`,
    `ConwayIncompleteWithdrawals`, `ProposalDepositIncorrect`,
    `ConwayTreasuryValueMismatch` or `ConwayTxRefScriptsSizeTooBig` is produced.
  - The same transaction with `IsValid = True` produces **all five**.
  - The collateral is still taken (RUL-31), and the transaction's outputs are **not**
    created — only the collateral return is.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxosSpec.hs`.

### RUL-85: `runTestOnSignal` checks are **skipped on mempool re-application**, so a boundary probe replayed from a block can pass a check that a freshly-submitted transaction fails
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MECHANISM-FREE — the block verdict is fixed either way, so Bean may run the static predicates in both modes; only mempool re-application behaviour differs
- **Applies to**: every rule, Alonzo → Dijkstra
- **Behaviour**: `runTestOnSignal` marks a predicate "static" — a function of the
  transaction alone, not of the ledger state — and the `ValidationPolicy` used for
  mempool *re*-application skips those (`UTX-05`). In Alonzo/Babbage/Conway UTXO the
  static set is: `InputSetEmptyUTxO`, `OutputBootAddrAttrsTooBig`, all three network
  checks, `MaxTxSizeUTxO`. Native-script validation is static in Alonzo and
  **non**-static from Babbage (`UTX-61`). Dijkstra adds
  `PtrPresentInCollateralReturn` and `BabbageOutputTooSmallUTxO` to the static set in
  SUBUTXO (`UTX-62`). Every boundary in this file for a static predicate is therefore
  only observable on first application.
- **Naive-implementation trap**: running every predicate in every mode. That is *safe*
  for consensus (a block's transactions were all first-applied somewhere) but produces
  different mempool behaviour and different `ApplyTxError` on re-application, which a
  conformance harness will see.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:542, 565, 570, 573, 576, 579`
  (the `runTestOnSignal` call sites);
  `libs/small-steps/src/Control/State/Transition/Extended.hs` (`ValidationPolicy`);
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:250-256`.
- **Consequence if wrong**: same verdict for a block, different mempool behaviour and
  different reported reason.
- **Test vector**: a Conway transaction of ledger size `maxTxSize + 1` that is otherwise
  valid.
  - First application: rejected with `MaxTxSizeUTxO (Mismatch (maxTxSize+1) maxTxSize)`.
  - Re-application with the mempool's re-apply policy: **accepted** — the static checks
    do not run.
  - Contrast `FeeTooSmallUTxO` (plain `runTest`), which fires in both modes.
- **Existing golden data**: NONE that distinguishes the two modes.

### RUL-86: UTXOW is handed the **pre-CERTS** `CertState`, so refund and witness computations see accounts that CERTS has already removed
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the rule-boundary pass
- **Deviation**: MUST-INHERIT — the pre-CERTS `CertState` is the state refund and witness computations read, and it decides acceptance
- **Applies to**: LEDGER, all eras; the comment is explicit in Conway
- **Behaviour**: Conway's LEDGER runs CERTS first, producing `certStateAfterCERTS`, but
  then calls UTXOW with `Shelley.UtxoEnv slot pp certState` — the **unmodified**
  `certState` — precisely so that `validateValueNotConservedUTxO` can still find the
  deposit of a credential that CERTS just deregistered, and so
  `validateNeededWitnesses` can still resolve its key hash. Shelley through Babbage do
  the same via DELEGS. Dijkstra passes `originalCertState` plus a separately-threaded
  `postSubsPState`. Sharpens `UTX-60`.
- **Naive-implementation trap**: passing the post-certificate state into the UTxO checks.
  A transaction that deregisters a stake credential then relies on its refund to balance
  is rejected with `ValueNotConservedUTxO` — a failure that names none of the parts the
  implementer changed.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:444-456`
  ```haskell
  utxoState'' <-
    trans @(EraRule "UTXOW" era) $
      TRC -- Pass to UTXOW the unmodified CertState in its Environment,
          -- so it can process refunds of deposits for deregistering
          -- stake credentials and DReps.
        ( Shelley.UtxoEnv @era slot pp certState , utxoState' , stAnnTx )
  ```
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: `ppKeyDeposit = 2_000_000`; credential `c` registered in an earlier
  transaction with a stored deposit of `2_000_000`, balance `Coin 0`. This transaction
  carries `UnRegCert c (SJust (Coin 2_000_000))`, one input of `Coin 3_000_000`, fee
  `200_000`, one output.
  - Accepted: output `Coin 4_800_000` — `consumed = 3_000_000 + 2_000_000 refund`,
    `produced = 4_800_000 + 200_000`.
  - With a post-CERTS state: `lookupAccountDeposit c` returns `Nothing`, refund `0`,
    `consumed = 3_000_000` ⇒ **rejected** with
    `ValueNotConservedUTxO (Mismatch 3000000 5000000)`, a failure that mentions neither
    the certificate nor the deposit.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/DelegSpec.hs`, `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/DelegSpec.hs`.

---

## Summary

86 findings, `RUL-01` … `RUL-86`. **Established** means the operator, the inclusive side
and both straddling values are read directly from the code quoted in the finding.
**Partial** means the operator and inclusivity are established but one side of the
boundary is categorical (a set membership, a hash equality) rather than numeric, so
"largest accepted / smallest rejected" degenerates to two adjacent cases.
**UNVERIFIED** is used only where the finding says so.

### LEDGER

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| `ShelleyIncompleteWithdrawals` | `==` balance | neither | established | RUL-01 |
| `ShelleyWithdrawalsMissingAccounts` | set membership | — | partial | RUL-01 |
| `ConwayTreasuryValueMismatch` | `==` treasury | neither | established | RUL-02 |
| `ConwayTxRefScriptsSizeTooBig` | `<=` 204 800 | accept | established | RUL-03 |
| `ConwayWdrlNotDelegatedToDRep` | key-hash ∧ pv ≥ 10 | — | partial | RUL-04 |
| `ConwayIncompleteWithdrawals` / `WithdrawalsNotInRewardsCERTS` split | pv > 10 | — | established | RUL-05 |
| `DijkstraTxRefScriptsSizeTooBig` | `<=` 204 800, batch-wide | accept | established | RUL-81 |
| UTXOW receives pre-CERTS `CertState` | ordering | — | established | RUL-86 |
| Phase-2-invalid skip set | `IsValid` flag | — | established | RUL-84 |

### UTXO — time, inputs, size, fee

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| `ExpiredUTxO` (Shelley `ttl`) | `ttl >= slot` | accept at equality | established | RUL-06 |
| `OutsideValidityIntervalUTxO` | `lo <= slot && slot < hi` | lower only | established | RUL-07 |
| degenerate / inverted interval | — | — | established | RUL-08 |
| `OutsideForecast` | forecast-range membership | — | partial | RUL-09 |
| `InputSetEmptyUTxO` | `/= ∅` | — | established (0 / 1) | RUL-10 |
| `BadInputsUTxO` | set difference | — | established | RUL-11 |
| Dijkstra double bad-input check | two set differences | — | established | RUL-76 |
| `FeeTooSmallUTxO` | `minFee <= txFee` | accept at equality | established | RUL-12 |
| tx size = wire − 1 (Alonzo+) | — | — | established | RUL-13 |
| min-fee size term | `Word32 × Coin`, no rounding | — | established | RUL-14 |
| `txscriptfee` | one `ceiling` on the sum | — | established | RUL-15 |
| `tierRefScriptFee` | per-tier accumulation, one `floor` | — | established | RUL-16 |
| `MaxTxSizeUTxO` | `<=` `Word32` | accept at equality | established | RUL-17 |

### UTXO — value conservation

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| `ValueNotConservedUTxO` | `==` of two `Value`s | neither | established | RUL-18 |
| same-tx register/deregister refund | uses `ppKeyDeposit` | — | established | RUL-19 |
| pool deposit deduplication | distinct-id set size | — | established | RUL-20 |
| Conway proposal + DRep deposits | `count × parameter` | — | established | RUL-21 |
| Dijkstra batch-wide conservation | `==`, batch-wide | neither | established | RUL-77 |
| Dijkstra legacy-mode second check | `==`, post-subs `PState` | neither | established | RUL-77 |

### UTXO — outputs

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| Shelley `OutputTooSmallUTxO` | `coin < minUTxOValue` | accept at equality | established | RUL-22 |
| Allegra/Mary `OutputTooSmallUTxO` | `pointwise (<)` — vacuous for multi-asset | accept at equality (ada-only) | established | RUL-23 |
| Alonzo `OutputTooSmallUTxO` | `not (pointwise (>=))` | accept at equality | established | RUL-24 |
| Babbage+ `BabbageOutputTooSmallUTxO` | `not (pointwise (>=))`, `(160+size)×cpb` | accept at equality | established | RUL-25 |
| `OutputTooBigUTxO` | `serSize > maxValSize` | accept at equality | established | RUL-26 |
| `isMultiAssetSmallEnough` | `44a + 28p <= 65535` | accept at equality | established | RUL-26 |
| `OutputBootAddrAttrsTooBig` | `> 64` | accept at equality | established | RUL-27 |
| `WrongNetwork` / `WrongNetworkWithdrawal` / `WrongNetworkInTxBody` | `/=` / `==` | — | established | RUL-28 |

### UTXO — collateral and execution units

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| collateral block gate | redeemer count `0` vs `1` | — | established | RUL-29 |
| `InsufficientCollateral` | `bal×100 >= fee×pct` | accept at equality | established | RUL-30 |
| net collateral balance (Babbage+) | `inputs − return` | — | established | RUL-31 |
| `IncorrectTotalCollateralField` | `==` net balance | neither | established | RUL-32 |
| `TooManyCollateralInputs` | `<=` `Word16` set size | accept at equality | established | RUL-33 |
| `NoCollateralInputs` / `ScriptsNotPaidUTxO` | resolved-map emptiness / key-hash address | — | established | RUL-34 |
| `CollateralContainsNonADA` | net tokens `== 0` | — | established | RUL-35 |
| `PtrPresentInCollateralReturn` | `StakeRefPtr` present | — | established | RUL-36 |
| `ExUnitsTooBigUTxO` | `pointwise (<=)`, both components | accept at equality | established | RUL-37 |
| `BabbageNonDisjointRefInputs` | `∩ = ∅`, pv 9–10 only | — | established | RUL-38 |

### UTXOS

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| `ValidationTagMismatch` | script result vs `IsValid` flag | — | **UNVERIFIED** — this pass did not open the Plutus evaluation path; settle it from `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs` and `05-plutus-ledger-integration.md` | — |
| `CollectErrors` / `BadTranslation` filtering | Alonzo filters, Babbage+ does not | — | covered by `UTX-30` | — |
| phase-2-invalid fee = net collateral | — | — | established | RUL-31 |
| `whenFailureFree` gating of script evaluation | — | — | covered by `UTX-04` | — |

### UTXOW

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| metadata four-way case | `==` hash, `validateTxAuxData` | — | established | RUL-39 |
| `MIRInsufficientGenesisSigsUTXOW` | `|genSig| >= quorum` | accept at equality | established | RUL-40 |
| `MissingScriptWitnessesUTXOW` / `ExtraneousScriptWitnessesUTXOW` | set differences | — | established | RUL-41 |
| native-script validation scope (all vs needed) | era-dependent | — | established | RUL-41 |
| `PPViewHashesDontMatch` → `ScriptIntegrityHashMismatch` | `==`, pv < 11 vs ≥ 11 | — | established | RUL-42 |
| `ExtraRedeemers` / `MissingRedeemers` | symmetric difference, non-native only | — | established | RUL-43 |
| `MissingRequiredDatums` / `NotAllowedSupplementalDatums` / `UnspendableUTxONoDatumHash` | set differences | — | partial — the three-way partition is quoted in RUL-43's evidence block but no numeric boundary exists | RUL-43 |
| `InvalidWitnessesUTXOW` / `MissingVKeyWitnessesUTXOW` | signature verification / set difference | — | covered by `UTX-31`, `UTX-32`, `UTX-33` | — |

### CERT / DELEG / POOL

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| `MIRCertificateTooLateinEpochDELEG` | `slot < tooLate` | reject at equality | established | RUL-44 |
| `InsufficientForInstantaneousRewardsDELEG` | `required <= available` | accept at equality | established | RUL-45 |
| `MIRProducesNegativeUpdate` / `MIRNegativesNotCurrentlyAllowed` | `all (>= 0)` | accept at 0 | established | RUL-45 |
| `MIRNegativeTransfer` | `coin >= 0` | accept at 0 | established | RUL-46 |
| `InsufficientForTransferDELEG` | `coin <= available` | accept at equality | established | RUL-46 |
| `StakeKeyNonZeroAccountBalanceDELEG` | `balance /= 0`, only if registered | accept at 0 | established | RUL-47 |
| `StakeKeyNotRegisteredDELEG` | account membership | — | established | RUL-47 |
| `StakePoolCostTooLowPOOL` | `cost >= minPoolCost` | accept at equality | established | RUL-48 |
| `StakePoolRetirementWrongEpochPOOL` | `cEpoch < e && e <= limit` | upper only | established (both sides) | RUL-49 |
| `PoolMedataHashTooBig` | `<= 32`, pv > (5,0) | accept at equality | established | RUL-50 |
| `WrongNetworkPOOL` | `==`, pv > 4 | — | partial | RUL-50 evidence |
| `VRFKeyHashAlreadyRegistered` | map membership, pv > 10 | — | **UNVERIFIED** — read `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:265-295`; the re-registration arm's `sppVrf == stored || notMember` disjunction needs its own vector | — |
| epoch arithmetic wraps (`addEpochInterval`, `binOpEpochNo`) | `Word64`, modular | — | established, provenance **UNVERIFIED** | RUL-51 |

### Conway DELEG / GOVCERT

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| `DepositIncorrectDELEG` / `IncorrectDepositDELEG` (deposit) | `== ppKeyDeposit`, optional field | neither | established | RUL-52 |
| `RefundIncorrectDELEG` / `IncorrectDepositDELEG` (refund) | `==` **stored** deposit | neither | established | RUL-53 |
| `DelegateeDRepNotRegisteredDELEG` | map membership, pv ≥ 10, predefined DReps exempt | — | established | RUL-54 |
| `DelegateeStakePoolNotRegisteredDELEG` | map membership, no version gate | — | established | RUL-54 |
| `ConwayDRepIncorrectDeposit` | `== ppDRepDeposit` | neither | established | RUL-55 |
| `ConwayDRepAlreadyRegistered` | map non-membership | — | established | RUL-55 |
| `ConwayDRepIncorrectRefund` | `==` **stored** deposit | neither | established | RUL-56 |
| `ConwayDRepNotRegistered` | map membership | — | established | RUL-56 |
| `ConwayCommitteeHasPreviouslyResigned` / `ConwayCommitteeIsUnknown` | resigned-state / member-or-proposed | — | established | RUL-57 |
| `DelegAccountAlreadyRegistered` | map non-membership | — | partial — same shape as RUL-55; no separate vector | RUL-52 |

### GOV

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| `ProposalDepositIncorrect` | `== ppGovActionDeposit` | neither | established | RUL-58 |
| `ExpirationEpochTooSmall` | `<= currentEpoch` rejects | reject at equality | established | RUL-59 |
| `ConflictingCommitteeUpdate` | `∩ /= ∅` | — | established | RUL-59 |
| `ZeroTreasuryWithdrawals` | `fold /= 0` | reject at 0 | established | RUL-60 |
| `MalformedProposal` (`ppuWellFormed`) | ten `/= 0` clauses, two version-gated | reject at 0 | established | RUL-61 |
| `ProposalCantFollow` (`pvCanFollow`) | exactly two successors | — | established | RUL-62 |
| `VotingOnExpiredGovAction` | `curEpoch <= gasExpiresAfter` | accept at equality | established | RUL-63 |
| `UnelectedCommitteeVoters` | pv > 10 | — | established | RUL-64 |
| `DisallowedVotesDuringBootstrap` / `DisallowedProposalDuringBootstrap` | pv == 9 | — | established | RUL-65 |
| `InvalidGuardrailsScriptHash` | `==` of `StrictMaybe ScriptHash` | — | established | RUL-66 |
| `ProposalReturnAccountDoesNotExist` | account membership, pv ≥ 10 | — | established | RUL-67 |
| `TreasuryWithdrawalReturnAccountsDoNotExist` | account membership, pv ≥ 10 | — | established | RUL-67 |
| `TreasuryWithdrawalsNetworkIdMismatch` / `ProposalProcedureNetworkIdMismatch` | `/=` / `==` network | — | partial — same shape as RUL-28 | RUL-58 evidence |
| `DisallowedVoters` (`isDRepVotingAllowed` etc.) | action-type table | — | **UNVERIFIED** — the per-action permission table is at `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:452-532`; it needs one vector per (voter role × action type) cell | — |
| `VotersDoNotExist` | `internVoter` failure | — | partial | RUL-64 |
| `InvalidPrevGovActionId` | `proposalsAddAction` ancestry | — | **UNVERIFIED** — read `Cardano/Ledger/Conway/Governance/Proposals.hs`; the `Nothing` case has many causes | RUL-58 |

### RATIFY

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| committee / DRep / SPO acceptance | `ratio >= threshold`, zero short circuit | accept at equality | established | RUL-68 |
| `SNothing` threshold (`InfoAction`) | never ratifiable | — | established | RUL-68 |
| `NoVotingAllowed` → threshold 0 | always accepts | — | established | RUL-68 |
| committee/DRep expiry exclusion | `currentEpoch > expiry` | member counts at equality | established | RUL-69 |
| `activeCommitteeSize >= ppCommitteeMinSize` | `>=` | accept at equality | established | RUL-69 |
| `validCommitteeTerm` | `<= currentEpoch + maxTermLength` | accept at equality | established | RUL-70 |
| expiry sweep | `gasExpiresAfter < reCurrentEpoch` | survives at equality | established | RUL-71 |
| `withdrawalCanWithdraw` | `sum <= treasury`, cumulative | accept at equality | established | RUL-72 |
| SPO ratio denominator & defaults | `total − abstain`, per-action, per-version | — | established | RUL-73 |
| DRep ratio denominator & defaults | excludes abstain / unregistered / expired | — | established | RUL-74 |
| `prevActionAsExpected` | `==` of `GovRelation` parent | — | partial — categorical; see `04-conway-governance.md` | RUL-71 |
| `rsDelayed` / `delayingAction` | boolean table | — | established (table quoted) | RUL-71 evidence |
| action ordering (`reorderActions`) | `actionPriority` 0…6 | — | established | RUL-72 |

### Dijkstra sub-transaction rules

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| `legacyMode` | any language `<= PlutusV3`, batch-wide | — | established | RUL-75 |
| SUBUTXO input checks | two set differences per sub-transaction | — | established | RUL-76, RUL-82 |
| `ValueNotConservedInLegacyMode` | `==`, post-subs `PState` | neither | established | RUL-77 |
| `IncompleteWithdrawals` (legacy) | `==` balance | neither | established | RUL-78 |
| `ExceededBalancesInWithdrawals` (non-legacy) | `<=` balance | accept at equality | established | RUL-78 |
| `MissingAccountsInWithdrawals` | account membership | — | established | RUL-78 |
| `WithdrawalsExceedAccountBalance` | `>` original balance, batch sum | accept at equality | established | RUL-79 |
| `BalancesOutsideAccountBalanceIntervals` | `lo <= bal && bal < hi` | lower only | established | RUL-80 |
| `BalancesOutsideStartingAccountBalanceIntervals` | same, `originalAccounts` | lower only | established | RUL-80 |
| `MissingAccountsInAccountBalanceIntervals` / `WrongNetworkInAccountBalanceIntervals` | three-way partition | — | established | RUL-80 |
| `MissingAccountsInDirectDeposits` / `WrongNetworkInDirectDeposits` | account membership / `/=` network | — | partial — categorical; checked against `accountsAfterCerts` | RUL-80 evidence |
| SUBUTXO omissions (fee, size, conservation, ExUnits, collateral) | not run per sub-transaction | — | established | RUL-82 |
| SUBENTITIES withdrawal checks | `originalAccounts` **and** current accounts | — | **UNVERIFIED** — `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubEntities.hs:257-294` runs both `validateMissingOriginalAccountsInWithdrawals` and `validateMissingAccountsInWithdrawals`; the two-lookup boundary needs its own vector | — |
| SUBCERT / SUBDELEG / SUBGOVCERT / SUBPOOL | delegate to the Conway forms | — | **UNVERIFIED** — `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubCert.hs`, `SubDeleg.hs`, `SubGovCert.hs`, `SubPool.hs`; assumed identical to RUL-44 … RUL-57 but not read in this pass | — |

### Cross-cutting

| Concern | Boundary | Finding |
| --- | --- | --- |
| no short-circuiting; multi-failure sets | established | RUL-83 |
| phase-2-invalid skip set | established | RUL-84 |
| static (`runTestOnSignal`) checks skipped on re-application | established | RUL-85 |
| UTXOW sees pre-CERTS `CertState` | established | RUL-86 |
| `Word64` epoch arithmetic wraps | established (provenance UNVERIFIED) | RUL-51 |

### Count

- 86 findings; **81** carry both straddling values as concrete numbers or as two adjacent
  categorical cases.
- 5 rows in the tables above are marked **UNVERIFIED** with the file and line range that
  would settle them: `ValidationTagMismatch` (UTXOS), `VRFKeyHashAlreadyRegistered`
  (POOL), `DisallowedVoters` (GOV), `InvalidPrevGovActionId` (GOV), and the Dijkstra
  SUBENTITIES / SUBCERT family. One further item, the provenance of
  `addEpochInterval`'s definition, is UNVERIFIED inside RUL-51.
