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

**Scope of every "NONE" / "no test exists" claim.** All such claims in this file rest on
`grep -rn --include='*.hs' '<Constructor>' .` from the `cardano-ledger` repository root,
which covers `eras/*/{impl,test-suite}`, `libs/` and `semantics/`. They do **not** cover the
Agda conformance specification (a `source-repository-package`) or the CDDL and binary golden
fixtures. Absence claims hold only within that scope. This caveat survives into every
`Existing golden data` verdict below (see RUL-111).

**Reading `Mismatch`.** Almost every failure carries
`Mismatch {mismatchSupplied, mismatchExpected}`. `mismatchSupplied` is the value the
transaction offered; `mismatchExpected` is the bound. Several constructors *swap* the
two on the wire (`swapMismatch` in the CBOR instances); that is a serialisation
concern, catalogued in `01-cbor-serialisation.md`, not a boundary concern.

---

## A. LEDGER — Shelley through Babbage

### RUL-01: Shelley/Allegra/Mary/Alonzo/Babbage withdrawals must drain the account **exactly**, and the comparison is `==` against the pre-CERTS balance
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — `Account.hs:213-217` and `Ledger.hs:366-374` are exact to the line, and the pre-CERTS read is confirmed at `Shelley/Rules/Ledger.hs:338`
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
- **Verified**: CORRECTED by review 2026-09-07 — Dijkstra SUBLEDGER runs the same check per sub-transaction (`SubLedger.hs:263`), and the "not after any treasury withdrawal enacted this epoch" clause was backwards
- **Deviation**: MUST-INHERIT — whether the treasury is compared pre- or post-donation decides acceptance of every Conway donation transaction
- **Applies to**: LEDGER, Conway (pv 9–11) and Dijkstra (pv 12); in Dijkstra also
  SUBLEDGER, per sub-transaction
- **Behaviour**: `currentTreasuryValue` is a `StrictMaybe Coin`. `SNothing` → no check
  at all. `SJust v` → `v == actualTreasuryValue` where `actualTreasuryValue` is
  `chainAccountState ^. casTreasuryL`, i.e. the treasury pot as it stands for the whole
  block, not after this transaction's `treasuryDonation`. The value **does** already
  include every withdrawal enacted at the boundary *into* this epoch:
  `casTreasuryL %~ (<-> fromCompact (fold successfulWithdrawls))` runs in EPOCH
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:239`), and donations plus
  unclaimed deposits are added back at `:354`. Within an epoch `casTreasury` is constant:
  `LedgersEnv`'s `account` is threaded to every LEDGER call unchanged
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledgers.hs:209-222`), so every
  transaction in a block sees the same figure. The whole block including this check sits
  inside `if tx ^. isPhase2ValidTxL == Phase2Valid`, so a phase-2-invalid transaction
  may declare any treasury value it likes. Dijkstra runs the identical check per
  sub-transaction: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubLedger.hs:263`
  — `runTest $ Conway.validateTreasuryValue txBody (chainAccountState ^. casTreasuryL)`
  — against the same `chainAccountState`, inside the same
  `topIsPhase2Valid == Phase2Valid` guard (`:261`). Every member of a batch may therefore
  carry its own `currentTreasuryValue`, and all of them must equal the same chain figure.
  Sharpens `UTX-85`.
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
  - Dijkstra: a batch whose top-level transaction sets
    `currentTreasuryValue = SJust (Coin 1_000_000_000)` and whose sub-transaction sets
    `SJust (Coin 1_000_500_000)` is **rejected**, with `ConwayTreasuryValueMismatch`
    raised from SUBLEDGER, not LEDGER.
- **Existing golden data**: NONE — no test asserts this constructor (`UTX-85`).

### RUL-03: `ConwayTxRefScriptsSizeTooBig` compares `<=` against a **hardcoded** 204 800, and the size double-counts a script shared by two UTxO entries
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the Dijkstra cross-reference was RUL-82 and should be RUL-81, and the vector never exercised the `originalBytesSize` trap it names
- **Deviation**: MUST-INHERIT — the hardcoded 204,800 and the double-counted shared script decide acceptance at exactly one byte
- **Applies to**: LEDGER, Conway (pv 9–11); Dijkstra uses `batchNonDistinctRefScriptsSize`
  against a governance-updatable bound (RUL-81)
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
  - Non-canonical-encoding case: the same script stored on a UTxO entry whose CBOR uses a
    non-minimal encoding. `txNonDistinctRefScriptsSize` sums `originalBytesSize`
    (`eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:167`) — the bytes as they
    arrived — so an implementation that re-serialises measures fewer bytes and accepts a
    batch the network rejects. This is the only row that exercises the second trap the
    finding names.
  - Constructibility note: the three rows above are realisable only by constructing the
    UTxO directly. A transaction creating an output that carries a 204 800-byte reference
    script would itself exceed `maxTxSize`, so this boundary cannot be reached through a
    chain of otherwise-valid transactions at mainnet parameters.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/LedgerSpec.hs:56-77` (`it "TxRefScriptsSizeTooBig"`) — it builds `n = maxRefScriptSizePerTx `div` size + 1` reference inputs, so it lands *past* the bound, not one byte over it; the exactly-204 800 accept side and the duplicate-script case are NONE.

### RUL-04: `ConwayWdrlNotDelegatedToDRep` fires only at pv ≥ 10, is keyed on **key-hash** accounts only, and reads the pre-CERTS account state
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the field is `Maybe DRep`, not `StrictMaybe DRep`, so "any `SJust`" must read "any `Just`"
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
    (any `Just` in `dRepDelegationAccountStateL` satisfies the check — the field is
    `Maybe DRep`, not `StrictMaybe DRep`
    (`dRepDelegationAccountStateL :: Lens' (AccountState era) (Maybe DRep)`,
    `eras/conway/impl/src/Cardano/Ledger/Conway/State/Account.hs:295`, instantiated for
    Conway at `:297-299`), and the quoted `isNothing $ do …` block is the `Maybe` monad,
    consistent with that type. The DRep need not be registered, and need not be a
    credential DRep).
  - Accepted at `pv = 10` if the account credential is a `ScriptHashObj` with no
    delegation at all.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/LedgerSpec.hs` and `.../Imp/CertsSpec.hs` (`ConwayWdrlNotDelegatedToDRep`); the script-credential accept case is NONE.

### RUL-05: At pv 11 the withdrawal check, the drain and the DRep-expiry bumps move from CERTS to LEDGER — the failure constructor changes, and so does the order relative to the certificates
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — both gates and both rule bodies are exact to the line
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
- **Verified**: CORRECTED by review 2026-09-07 — the existing test already pins the tight reject boundary, and the Haddock's formal line agrees with the code even though its prose does not
- **Deviation**: MUST-INHERIT — `ttl == slot` is accepted, so an exclusive port rejects the legal minimal `ttl` a wallet sets
- **Applies to**: UTXO, Shelley only (pv 2); the `ttl` field disappears at Allegra
- **Behaviour**: `failureUnless (ttl >= slot)`. A transaction whose `ttl` **equals** the
  current slot is **valid**. The Haddock immediately above is
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:417-420`. Its prose half is
  wrong — "The ttl field marks the top of an open interval, so it must be strictly less
  than the slot, so fail if it is (>=)" describes neither the code nor the intent, and the
  interval is in fact closed at the top. But its **formal line, `:420`,
  `> txttl txb ≥ slot`, matches the code exactly**. Treat the prose as wrong and the
  formal line as right; do not discard the whole block.
  Contrast RUL-07: from Allegra on the upper bound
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
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:446-464` (`testExpiredTx`) already pins the **tight reject boundary**: `ttl = SlotNo 0` (`:460`) against `ledgerEnv' = LedgerEnv (SlotNo 1) …` (`:463`), asserting `ExpiredUTxO $ Mismatch (SlotNo 0) (SlotNo 1)` (`:449`) — that is `ttl = slot - 1`, the largest rejected value, not a "clearly-past ttl". The gap is the **accept** side only: `ttl == slot` has no test. Bounded search: `grep -rn --include='*.hs' 'ExpiredUTxO' .` over the whole repository yields exactly one hit outside `*/impl/src/`, that line 449.

### RUL-07: Allegra-and-later `ValidityInterval` — lower bound **inclusive**, upper bound **exclusive**, `SNothing` on either side is ±∞
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the citation is off by one at the front, one vector row was self-contradictory, and "no test anywhere" is over-strong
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
- **Evidence**: `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:505-509`
  (line 504 is the type signature and is not part of the quoted block; cite `:502-509`
  for the confirming comment, `-- | Test if a slot is in the Validity interval. Recall
  that a ValidityInterval is a half Open interval, that is why we use (slot < top)`)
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
  - Accepted: slot 1 000 000 (**smallest accepted** — the inclusive lower bound; slot
    999 999 above is the largest rejected below it).
  - Accepted: slot 1 000 009 (largest accepted).
  - Rejected: slot 1 000 010 (smallest rejected above) → `OutsideValidityIntervalUTxO`.
- **Existing golden data**: NONE **for the accept/reject boundary** (`UTX-72`). Bounded search `grep -rn --include='*.hs' 'OutsideValidityIntervalUTxO' .` over the whole repository: every hit is under `eras/*/impl/src/` (definition, encoder, decoder, injection). The constructor *is* exercised generically by CBOR round-trip properties via `instance Arbitrary (AllegraUtxoPredFailure era)` at `eras/allegra/impl/testlib/Test/Cardano/Ledger/Allegra/Arbitrary.hs:104-106` (`arbitrary = genericArbitraryU`), so "the constructor has no test anywhere in the repository" would be over-strong — the accurate claim is "no boundary test".

### RUL-08: A validity interval whose lower bound exceeds its upper bound is **not** a structural error — it is simply unsatisfiable, and the degenerate empty interval `[n, n)` rejects at every slot
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — the wrong decoder was cited, and because both implementations reject the transaction the severity was a grade too high
- **Deviation**: CLIENT-CONTRACT — a decode-time `invalidBefore <= invalidHereafter` check replaces `OutsideValidityIntervalUTxO` with a decoder error. Both implementations reject the transaction, and both therefore reject any block containing it; only the reported reason differs, which clients read. (Relabelled 2026-09-07: this bullet read `INTEROP`, which is a *severity* value and not on the deviation axis. The clause was already describing `CLIENT-CONTRACT`.)
- **Applies to**: UTXO and SUBUTXO, Allegra through Dijkstra
- **Behaviour**: there is no well-formedness check on `ValidityInterval` at decode time
  or in the rule. `inInterval` evaluates `bottom <= slot && slot < top`, which for
  `bottom >= top` is false for every `slot`. Such a transaction is therefore *decodable,
  mempool-submittable, and permanently invalid* — never a decoder failure, always
  `OutsideValidityIntervalUTxO`. The same holds for `bottom == top`.
- **Naive-implementation trap**: validating `invalidBefore <= invalidHereafter` at parse
  time and throwing a decode error. That produces a different failure class (and, in a
  block context, a different rejection reason for the whole block).
- **Evidence**: `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:505-509` (no
  guard in `inInterval`); the **transaction-body** decoders build the interval from two
  independent optional map keys with no cross-field check —
  `eras/allegra/impl/src/Cardano/Ledger/Allegra/TxBody.hs:199-207` (key 3,
  `invalidHereafter`) and `:212-220` (key 8, `invalidBefore`), and at HEAD
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:358` and `:374`. The
  standalone `instance DecCBOR ValidityInterval` (`Scripts.hs:153-159`) likewise has no
  cross-field check in either decoder-version branch, but it is **not** the path a
  transaction takes and should not be the primary citation.
- **Consequence if wrong**: same verdict, different reported reason. A wrongly-strict
  decoder produces a decode error where the ledger produces
  `OutsideValidityIntervalUTxO`. The transaction is rejected either way, and the block is
  rejected either way, because no valid block can contain such a transaction. The earlier
  claim that this is "the difference between 'invalid block' and 'invalid transaction
  reason X'" is wrong.
- **Test vector**:
  - `ValidityInterval (SJust 100) (SJust 100)`: rejected at slot 99, 100 and 101 —
    every slot — with `OutsideValidityIntervalUTxO`. Decoding succeeds.
  - `ValidityInterval (SJust 200) (SJust 100)`: identical behaviour.
  - `ValidityInterval SNothing SNothing`: accepted at every slot including slot 0.
- **Existing golden data**: NONE.

### RUL-09: `OutsideForecast` fires only when the transaction has **at least one redeemer** *and* an `SJust invalidHereafter`; the epoch info is linearly extended first
- **Severity**: COSMETIC
- **Verified**: CORRECTED by review 2026-09-07 — the redeemer-and-`SJust` gate is real, reachable and must be inherited, but the boundary sub-claim and the `invalidHereafter = s + H + 1` reject row are REFUTED: `unsafeLinearExtendEpochInfo` extends the epoch info to infinity, so `OutsideForecast` is unreachable — a conclusion that assumes the consensus-supplied `Globals.epochInfo` never fails on the current slot, which was NOT proven from the ledger tree alone
- **Deviation**: MECHANISM-FREE — every reachable input gives the same verdict (accept), so Bean may omit the check entirely. What Bean must **not** do is implement a finite forecast horizon, which would reject transactions the network accepts.
- **Applies to**: UTXO (Alonzo pv 5 → Dijkstra pv 12) and SUBUTXO (Dijkstra)
- **Behaviour**: a three-way gate before any comparison happens.
  `vldt` must be `ValidityInterval _ (SJust ifj)`; the redeemer map must be non-empty
  (`not . null $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL`); only then is
  `epochInfoSlotToUTCTime (unsafeLinearExtendEpochInfo slotNo ei) sysSt ifj` required to
  be `Right`.

  **That call always succeeds, so the predicate is unreachable.**
  `unsafeLinearExtendEpochInfo slotNo ei` extends the epoch info **to infinity** from the
  current slot — its own Haddock says so
  (`cardano-slotting-0.2.1.0/src/Cardano/Slotting/EpochInfo/Extend.hs:16-18`, "Given a
  basis point, use it and its slot length to impute a linear relationship between slots
  and time in order to extend an 'EpochInfo' to infinity") — and its `goTime` (`:54-66`)
  is

  ```haskell
  goTime = \sn ->
    if sn <= basisSlot
      then epochInfoSlotToRelativeTime_ underlyingEI sn
      else do
        let SlotNo slotDiff = sn - basisSlot
        a1   <- epochInfoSlotToRelativeTime_ underlyingEI basisSlot
        lgth <- epochInfoSlotLength_          underlyingEI basisSlot
        pure $ addRelativeTime (multNominalDiffTime (getSlotLength lgth) slotDiff) a1
  ```

  `epochInfoSlotToUTCTime ei start sl = fromRelativeTime start <$> epochInfoSlotToRelativeTime ei sl`
  (`EpochInfo/API.hs:94-95`, with `epochInfoSlotToRelativeTime = epochInfoSlotToRelativeTime_`
  at `:114`). For `ifj > slotNo` the only lookups are at `basisSlot = slotNo`, the current
  slot, which is always translatable when a block is being applied at it; for
  `ifj <= slotNo` it delegates to the underlying `EpochInfo`, which handles past slots. So
  `isRight (…)` is `True` for **every** `invalidHereafter`, and `OutsideForecast` cannot
  fire. **The correct implementation of this predicate is a no-op.**

  This is deliberate. Before commit `3c602e12b` the extension was the *permissive* branch,
  applied only at pv 5 and 6 behind `allowOutsideForecastTTL`; that commit removed the
  switch, with the message that removing it "creates the same ledger state, proving the
  switch unnecessary". The extension is now unconditional in every era.

  **Surviving caveat.** The argument above holds *provided the underlying `EpochInfo` can
  translate `slotNo` itself and report its slot length*. That value is consensus-supplied
  — `Globals.epochInfo :: EpochInfo (Either Text)`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:768-769`), built by
  `SL.mkShelleyGlobals genesis (hoistEpochInfo (left (Text.pack . show) . runExcept) epochInfo)`
  (`ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:211-213`)
  from the hard-fork combinator's bounded-horizon summary. That the current slot is always
  inside that horizon when a block or transaction is applied at it is a **consensus-side
  invariant that was NOT proven from the ledger tree alone**. If it can fail,
  `OutsideForecast` becomes reachable — for the current slot, not for a future
  `invalidHereafter`.

  The gate itself is still real and must be inherited: an `SNothing` upper bound, or an
  empty redeemer map, means the call is not made at all. An `SNothing` upper bound, or an
  empty redeemer map, means *no check at all* — a script transaction with zero redeemers
  is exempt. Sharpens `UTX-24`, `UTX-76`.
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
- **Consequence if wrong**: rejects a transaction the network accepts, if you implement a
  finite forecast horizon or run the check with the un-extended epoch info.
- **Test vector**: current slot `s`.
  - **Accepted (discriminating):** redeemers present,
    `invalidHereafter = SJust (SlotNo (s + 10_000_000_000))` — far beyond any forecast
    horizon. An implementation that consults the un-extended consensus `EpochInfo` fires
    `OutsideForecast (SlotNo (s + 10000000000))` here and rejects a transaction the
    network accepts. This is the only row that separates a correct implementation from
    the specific wrong one.
  - Accepted: **zero** redeemers, `invalidHereafter = SJust (SlotNo (s + 10_000_000_000))`
    — gate closed, no call.
  - Accepted: redeemers present, `invalidHereafter = SNothing` — gate closed.
  - Accepted: redeemers present, `invalidHereafter = SJust (SlotNo (s + 1))` — the
    ordinary case; also passes `OutsideValidityIntervalUTxO`, since `s < s+1`.
  - **There is no rejecting value of `invalidHereafter`.** The old
    `invalidHereafter = s + H + 1` reject row is deleted: `H = 3k/f = 129 600` is
    arithmetically right for mainnet but is not this predicate's boundary after linear
    extension, and that row is in fact **accepted**.
- **Existing golden data**: NONE, and consistent with unreachability (`UTX-76`). Bounded search `grep -rn --include='*.hs' 'OutsideForecast' .` from the repository root returns 24 hits, **all** under `/src/` — zero test assertions anywhere.

---

## C. UTXO — inputs

### RUL-10: `InputSetEmptyUTxO` tests the **spending** input set only, `/= Set.empty`, and is never relaxed
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — `:439-442`, Dijkstra `:383` and SubUtxo `:243` are all exact, and the vector discriminates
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
- **Verified**: CORRECTED by review 2026-09-07 — two cross-references were wrong and the self-spend vector is not constructible, because `txouts` keys every produced entry on the body hash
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
  (RUL-76). The "cannot spend an output it creates" clause is true but **unreachable**:
  `txouts` keys every produced entry on the body hash —
  `txouts txBody = UTxO $ Map.fromList [ (TxIn transId idx, out) | … ] where transId = txIdTxBody txBody`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:151-158`) — so a body whose
  input is `TxIn (txId T) 0` requires a hash fixpoint, which no adversary can construct.
  The source ordering is real; the divergence is not. Sharpens `UTX-53`.
- **Naive-implementation trap**: the load-bearing trap is checking the wrong *input set*
  for the era: Shelley/Allegra/Mary check `inputsTxBodyL` alone, Alonzo checks
  `inputsAndCollateral`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:526-529,549`),
  Babbage/Conway check `allInputs`, Dijkstra checks `allInputs` twice against two
  different UTxOs. Using Alonzo's set in Babbage accepts a transaction the network
  rejects. The "compute `txouts` first and union it into the UTxO" trap is **not**
  reachable — see the Behaviour note — and is retained as COSMETIC only, so a reader does
  not re-derive it.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:472-476`
  ```haskell
  validateBadInputsUTxO utxo inputs =
    failureOnNonEmptySet badInputs BadInputsUTxO
    where
      badInputs = Set.filter (`Map.notMember` unUTxO utxo) inputs
  ```
  UTxO update at `:620-635` (after all predicates).
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**: transaction `T` with one pre-existing input.
  - Rejected (**discriminating, Babbage/Conway/Dijkstra**): `inputs = {aPreExistingUtxoEntry}`,
    `referenceInputs = {TxIn h 0}` where `h` is any tx id absent from the UTxO →
    `BadInputsUTxO {TxIn h 0}`. Alonzo with the same shape **accepts**, because it checks
    `inputsAndCollateral` only. This row pins the era boundary.
  - Rejected: `inputs = {TxIn someUnknownId 0}` and nothing else in the UTxO →
    `BadInputsUTxO {TxIn someUnknownId 0}` **and** `ValueNotConservedUTxO` (both fire;
    failures accumulate — see RUL-83 for the interaction).
  - Accepted: `inputs = {aPreExistingUtxoEntry}`, size 1, present in the UTxO.
  - Dijkstra: an input present in `originalUtxo` but already consumed by an earlier
    sub-transaction passes the first check (`Rules/Utxo.hs:389`) and fails the second
    (`:392`).
  - **Not testable:** "a transaction spends an output it creates" — `txouts` keys on
    `txIdTxBody txBody`, so such an input needs a hash fixpoint.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:322-338` (`testSpendNonexistentInput`), whose assertion list is `:322-327` and whose input is `mkGenesisTxIn 42`, a nonexistent input — **not** a self-reference. It asserts both `ValueNotConservedUTxO` and `BadInputsUTxO`, which is also this file's proof that failures accumulate.

---

## D. UTXO — the fee predicate and the arithmetic that feeds it

### RUL-12: `FeeTooSmallUTxO` is `minFee <= txFee` — **equality is accepted**, and it is the only comparison in the fee block
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — all three citations are exact (Shelley `:453-459`, Alonzo `:309-311`, Babbage `:204-208`)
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
- **Verified**: CORRECTED by review 2026-09-07 — "wire = ledger + 1 for every Alonzo-and-later transaction" is false for Dijkstra, whose mempool encoder omits the flag with `OmitC`
- **Deviation**: MUST-INHERIT — the one-byte gap from the wire size shifts both the fee boundary and the `maxTxSize` boundary
- **Applies to**: UTXO, Shelley → Dijkstra; the size/wire discrepancy exists at Alonzo
  (pv 5) through Conway (pv 11) only
- **Behaviour**: `sizeTxF` serialises `toCBORForSizeComputation`, which for Alonzo and
  later is `encodeListLen 3 <> body <> wits <> encodeNullStrictMaybe auxData` — a
  **three**-element array. The on-the-wire and mempool encodings use
  `encodeListLen 4` and additionally emit the `IsValid` boolean (one byte, `0xF4`/`0xF5`).
  The array header is one byte in both cases (`0x83` vs `0x84`). Therefore
  `ledgerSize = mempoolWireSize - 1` for every **Alonzo-, Babbage- and Conway-era**
  transaction: the mempool encoder is
  `toCBORForMempoolSubmission = … Rec AlonzoTx !> To atBody !> To atWits !> To atIsPhase2Valid !> E (encodeNullStrictMaybe encCBOR) atAuxData`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:496-503`, wired as `encCBOR` at
  `:513`), a four-element array, and
  `instance EncCBOR IsPhase2Valid where encCBOR = encCBOR . isPhase2Valid` (`:178-179`)
  emits one byte.

  For Shelley, Allegra and Mary the two coincide — the size encoder is `encodeListLen 3`
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Tx.hs:158-162`) and the wire `EncCBOR` is
  `Rec ShelleyTx` with three fields (`:251-256`); Allegra and Mary reuse `sizeShelleyTxF`
  (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Tx.hs:79`,
  `eras/mary/impl/src/Cardano/Ledger/Mary/Tx.hs:70`).

  **In Dijkstra they coincide again.** Dijkstra's mempool encoder omits the flag:

  ```haskell
  -- eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:391-398
  toCBORForMempoolSubmission = \case
    DijkstraTx {dtBody, dtWits, dtAuxData, dtIsPhase2Valid} ->
      encode $ Rec DijkstraTx !> To dtBody !> To dtWits !> OmitC dtIsPhase2Valid
               !> E (encodeNullStrictMaybe encCBOR) dtAuxData
  ```

  and `OmitC` emits nothing **and does not count toward the array length** —
  `gsize (OmitC _) = 0`
  (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Coders.hs:185`),
  `encodeClosed (OmitC _) = mempty` (`:218`). Dijkstra's size encoder is also
  `encodeListLen 3` (`Tx.hs:293-297`), so ledger size equals Dijkstra mempool wire size.
  The `+1` appears only in Dijkstra's **block** encoding,
  `toCBORForBlockInclusion tx = encodeListLen 4 <> body <> wits <> auxData <> isPhase2Valid`
  (`Tx.hs:411-417`), used at
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:185`. Alonzo
  through Conway have no per-transaction block array at all — blocks are segwit
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:485-488`).

  The independent `sizeTxForFeeCalculation` reimplements the same number as
  `originalBytesSize body + originalBytesSize wits + strictMaybe 1 originalBytesSize auxData + 1`
  and a `PreCondition` assertion asserts the two agree
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:673-678`). It is compiled
  out by default: `globalAssertionPolicy` is `AssertionsOff` unless the `STS_ASSERT` cabal
  flag is set
  (`libs/small-steps/src/Control/State/Transition/Extended.hs:624-629`).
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
  - Dijkstra control: the same transaction shape has ledger size == mempool wire size, but
    block-inclusion size == ledger size + 1. An implementation that hard-codes "wire − 1"
    for all post-Alonzo eras is one byte low on Dijkstra's mempool path and correct only
    against the block encoding.
- **Existing golden data**: NONE for the exact-boundary case (`UTX-74`).

### RUL-14: The size term of `minFee` multiplies a `Word32` by a `Coin`, and both era formulas add the flat term **after** the multiplication with no rounding
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the "single-rounding trap" row gave the same number under the correct and the wrong implementation, and the golden-data field was false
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
  `int size * int feePerByte` in Java, which overflows silently at 2^31. `int * long` is
  **not** a hazard: Java's binary numeric promotion widens the `int` to `long` before the
  multiply, so the earlier wording ("`int size * long feePerByte` … overflowing 32-bit
  before the widening") was wrong.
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
  - The original single-rounding rows do **not** discriminate: at `refScriptsSize = 1`
    with `exUnits = (mem 1, steps 1)` both the correct implementation and a
    single-ceiling-at-the-end implementation give `177_397`, so they only re-test RUL-15's
    ceiling. Use instead the two rows below, at `refScriptsSize = 51_201` (two full tiers,
    remainder 1): `acc = 25600×15 + 25600×18 = 384_000 + 460_800 = 844_800`, next tier
    price `21.6`, exact rational `844_821.6`, single terminal `floor` ⇒ **`844_821`**
    (`51_201 < ppMaxRefScriptSizePerTxG = 204_800`, so it is a legal size). Fixed terms
    stay `44 × 500 = 22_000` plus `155_381`, sum `177_381`.
  - **Case A — catches floor-at-the-end.** `exUnits = (mem 1, steps 1)`. Script term
    `ceiling(0.0577 + 0.0000721) = ceiling(0.0577721) = 1`.
    `minFee = 177_381 + 1 + 844_821 = 1_022_203`. Accepted at `fee = 1_022_203`; rejected
    at `1_022_202`. A single-`floor`-at-the-end implementation computes
    `floor(177_381 + 0.0577721 + 844_821.6) = floor(1_022_202.6577721) = 1_022_202` and
    **accepts a transaction the network rejects**.
  - **Case B — catches ceiling-at-the-end.** `exUnits = (mem 8, steps 0)`. Script term
    `ceiling(8 × 577/10000) = ceiling(0.4616) = 1`.
    `minFee = 177_381 + 1 + 844_821 = 1_022_203`. Accepted at `1_022_203`. A
    single-`ceiling`-at-the-end implementation computes
    `ceiling(177_381 + 0.4616 + 844_821.6) = ceiling(1_022_203.0616) = 1_022_204` and
    **rejects a transaction the network accepts**.
  - Cases A and B together pin `ceiling(script) + floor(refScript)` against both
    single-rounding variants; neither case alone can.
- **Existing golden data**: `eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/Golden.hs:230-268` (`goldenMinFee`, wired in at `:86`) is a **real assertion**, not a comment. It decodes a mainnet block (`golden/hex-block-node-issue-4228.cbor`, `:243-251`), builds `pp` with `txFeePerByte = 44`, `txFeeFixed = 155381`, `priceMemory = 0.0577`, `priceSteps = 0.0000721` (`:259-266`), and asserts

  ```haskell
  :268   Coin 1006053 `shouldBe` alonzoMinFeeTx pp firstTx
  ```

  pinning the whole composition (size term + flat term + `txscriptfee`) end to end against the historical node bug that computed 1 001 829 (`:237-242`). It does **not** cover the Conway reference-script tier, nor the acceptance boundary of RUL-12.

### RUL-15: `txscriptfee` rounds with **ceiling** on the combined mem+steps cost, never on each term separately
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the citation is off by one at the front, and no vector row caught the `double` trap the finding names
- **Deviation**: MUST-INHERIT — ceiling on the combined mem+steps cost, not per term, sets the script fee exactly
- **Applies to**: UTXO fee, Alonzo (pv 5) → Dijkstra (pv 12)
- **Behaviour**:
  `Coin $ ceiling ((fromIntegral m * unboundRational prMem) + (fromIntegral s * unboundRational prSteps))`.
  One `ceiling`, applied to the **sum**. `prMem` and `prSteps` are
  `NonNegativeInterval`, backed by `Ratio Word64` (`FEE-31`), so the arithmetic is exact
  rational, not floating point. `m` and `s` are `Natural` (unbounded). The `ExUnits`
  summed are `foldMap snd $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL` — the
  *declared* units in the redeemer map, not the units actually consumed. The supporting
  types are all verified: `prMem, prSteps :: NonNegativeInterval` (`ExUnits.hs:172-174`),
  and `newtype NonNegativeInterval = NonNegativeInterval (BoundedRatio NonNegativeInterval Word64)`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:469-470`) — exact rational,
  `Word64`-backed; `newtype ExUnits = WrapExUnits {unWrapExUnits :: ExUnits' Natural}`
  (`ExUnits.hs:104`), so `m` and `s` are unbounded. Sharpens `FEE-41`.
- **Naive-implementation trap**: `ceil(m*prMem) + ceil(s*prSteps)`, which can be one
  lovelace higher than the ledger's value and rejects a minimally-fee'd transaction. Or
  computing in `double`, where `577.0/10000.0 * 1e9` is not exactly representable.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:199-203`
  (line 198 is the type signature and is not part of the quoted block)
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
  - `exUnits = (mem 0, steps 110_000_000)`: the exact value is
    `110_000_000 × 721/10_000_000 = 11 × 721 = 7931` **exactly**, so the ledger's
    `ceiling` is **7 931**. A `double` implementation computes
    `110000000 * (721.0/1e7) = 7931.000000000001` and returns **7 932** — one lovelace
    high, rejecting a transaction paying the true minimum. This is the only row that
    separates exact rational arithmetic from IEEE-754; the `(1,1)` and
    `(1_000_000, 500_000_000)` rows agree under `double`.
- **Existing golden data**: NONE for the rounding boundary. Bounded search `grep -rn --include='*.hs' 'txscriptfee' .`: the only use outside `libs/cardano-ledger-core/src/` and `eras/alonzo/impl/src/` is a generator, `eras/alonzo/test-suite/src/Test/Cardano/Ledger/Alonzo/AlonzoEraGen.hs:496`. The function *is* pinned indirectly by `eras/alonzo/test-suite/test/Test/Cardano/Ledger/Alonzo/Golden.hs:268` through `alonzoMinFeeTx`.

### RUL-16: Conway's reference-script fee is a per-tier **floor** with a hardcoded 25 600-byte stride and a 1.2× multiplier — the price jumps at exactly 25 601 bytes
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — "hardcoded, not governance-updatable" is Conway-only, and the vector could not catch the per-tier-floor trap
- **Deviation**: MUST-INHERIT — the per-tier floor makes the price jump at exactly 25,601 bytes
- **Applies to**: UTXO fee, Conway (pv 9–11) with the hardcoded stride and multiplier;
  Dijkstra (pv 12) runs the **same algorithm** but with **governance-updatable**
  `refScriptCostStride` and `refScriptCostMultiplier`. Every number in the test vector
  below is Conway-specific.
- **Behaviour**: `tierRefScriptFee multiplier sizeIncrement basePrice n` accumulates
  `sizeIncrement * curTierPrice` per whole stride, multiplying the price by
  `multiplier` each time, and applies **one** `floor` at the end over
  `acc + toRational n * curTierPrice`. The stride is
  `ppRefScriptCostStrideG = knownNonZeroBounded @25_600` and the multiplier is
  `ppRefScriptCostMultiplierG = boundRational 1.2` — both `L.to . const` in Conway
  (`eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:984-985`), i.e. hardcoded and
  not governance-updatable there (`FEE-36`). **This is Conway-only.** In Dijkstra they are
  first-class protocol parameters:

  ```haskell
  -- eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:942-943
  ppRefScriptCostMultiplierG = ppLensHKD . hkdRefScriptCostMultiplierL
  ppRefScriptCostStrideG     = ppLensHKD . hkdRefScriptCostStrideL
  ```

  with real fields
  `dppRefScriptCostStride :: !(THKD ('PPGroups 'NetworkGroup 'SecurityGroup) f (NonZero Word32))`
  and `dppRefScriptCostMultiplier :: … PositiveInterval` (`:197-198`), `PParamsUpdate`
  fields (`:340-341`), update application (`:296-297`), CBOR (`:437-438`), JSON keys
  `"refScriptCostStride"` / `"refScriptCostMultiplier"` (`:365-366`, `:385-386`) and
  `PParam` registry entries (`:646-647`, lenses at `:689-713`).
  The recursion terminates when `n < sizeIncrement`,
  so a size that is an exact multiple of 25 600 pays **nothing** for the final tier.
  Sharpens `FEE-35`.
- **Naive-implementation trap**: flooring each tier's contribution separately (the
  natural loop body `total += floor(stride * price)`). With Conway's stride 25 600 and
  base 15 the first **four** tier contributions — `384 000`, `460 800`, `552 960`,
  `663 552` — are integers, so this only bites from the fifth tier on: the first size at
  which the two disagree is **128 002**, and per-tier flooring is wrong for **61 442** of
  the 204 801 legal sizes. Two claims from the earlier draft are retracted: "every tier
  after the first is fractional, 4 times out of 5" is false (tier 1's price is exactly 18
  and the first four *contributions* are integral); and "using `double` for
  `1.2^k × basePrice` drifts after a handful of tiers" is not demonstrated — swept over
  all 204 801 legal Conway sizes with base 15, `double` never diverges from the exact
  rational. It may still drift for other base prices or for Dijkstra's parameterisations,
  but that is not shown here.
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
  - size `128_001` ⇒ `acc = 25 600 × (15 + 18 + 21.6 + 25.92 + 31.104) = 2 857 574.4`,
    tier price now `37.3248`, so `floor(2 857 574.4 + 37.3248) = ` **`2_857_611`**. A
    per-tier-floor implementation also gives 2 857 611 — still agrees.
  - size `128_002` ⇒ `floor(2 857 574.4 + 74.6496) = floor(2 857 649.0496) = ` **`2_857_649`**.
    A per-tier-floor implementation gives **2 857 648**. **This is the smallest size at
    which the trap is observable.**
  - size `204_800` (Conway's `ppMaxRefScriptSizePerTx`) ⇒ exact `6 335 648.5632`, ledger
    **6 335 648**; per-tier floor gives **6 335 646**, two lovelace low.
  - size `0` ⇒ `Coin 0`. Note the term *is* computed and evaluates to
    `floor(0 + 0 × 15) = 0`; it is not skipped. "no reference scripts ⇒ no term" is the
    wrong reason for the right number.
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
- **Verified**: CORRECTED by review 2026-09-07 — the Dijkstra cross-check row inherited RUL-13's error; Dijkstra's mempool encoding is the same size, not one byte larger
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
  - Alonzo/Babbage/Conway cross-check: the **mempool** encoding of the accepted
    transaction is 16 385 bytes, so an implementation comparing `serialise(tx).length`
    fires `MaxTxSizeUTxO (Mismatch 16385 16384)` on a transaction the network accepts.
  - Dijkstra cross-check: the mempool encoding is **also 16 384** bytes — the
    `IsPhase2Valid` flag is `OmitC`-omitted
    (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:397`) — so the wire-size
    confusion does **not** appear on Dijkstra's mempool path. It appears only against the
    block encoding `toCBORForBlockInclusion` (`Tx.hs:411-417`), which is 16 385.
- **Existing golden data**: NONE (`UTX-74`), confirmed exhaustively: `grep -rn --include='*.hs' 'MaxTxSizeUTxO' .` over the whole repository returns **zero** hits outside `eras/*/impl/src/` — no test, golden or otherwise. `SubMaxTxSizeUTxO` is declared (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:79`), encoded (`:277`), decoded (`:297`) and injected (`:313`), but never produced — see RUL-82.

---

## F. UTXO — value conservation

### RUL-18: `ValueNotConservedUTxO` is **equality of two `Value`s**, and the mint is split — positive quantities join `consumed`, negative quantities join `produced` as their absolute value
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the cross-reference was RUL-81 and should be RUL-77, and Dijkstra runs conservation twice, the second time under a different constructor
- **Deviation**: MUST-INHERIT — the mint split decides value conservation, which is where ada is created or destroyed
- **Applies to**: UTXO, all eras; Dijkstra evaluates it batch-wide and adds a second,
  legacy-mode-only per-transaction pass reporting `ValueNotConservedInLegacyMode` (RUL-77)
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
- **Verified**: CORRECTED by review 2026-09-07 — the golden-data pointer needed a line number and a non-discriminating caveat, because ImpTest computes change with the same `consumed`/`produced` pair the rule uses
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
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/DelegSpec.hs:209-216` (registration/deregistration round trip). Accept-side only, and **non-discriminating**: ImpTest computes the transaction's change with the same `shelleyConsumed`/`produced` pair the rule uses (`eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/ImpTest.hs:1198-1199`), so a wrong refund formula cancels on both sides and the test still passes. The ordering-reversed case is NONE.

### RUL-20: The pool deposit is charged **once per distinct pool id per transaction**, and not at all for a pool already in `psStakePools`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the cited test name does not exist, and the stake-key counterpart of this deduplication has none at all
- **Deviation**: MUST-INHERIT — charging once per distinct pool id decides the deposit total the transaction must balance
- **Applies to**: value conservation, all eras
- **Behaviour**: `numNewRegPoolCerts = Set.size (foldl' addNewPoolIds Set.empty certs)`,
  where a pool id is added only if `not (isRegPoolRegistered sppId || Set.member sppId regPoolIds)`.
  Two `RegPoolTxCert` for the *same* id in one transaction cost one deposit; a
  re-registration of an already-registered pool costs **zero**. There is no refund path
  in this function — pool deposits are returned at POOLREAP, not here (`FEE-15`, `FEE-52`).
  The stake-key half of the same function has **no** deduplication:
  `numKeys = getSum @Int $ foldMap' (\x -> if isRegStakeTxCert x then 1 else 0) certs`
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:624`) — a plain count. Two
  `RegTxCert` for the same credential in one transaction are charged **twice**, even
  though DELEG rejects the second (RUL-107). The source comment at `:601-610` states the
  pool rule and its rationale explicitly. Sharpens `UTX-12`.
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
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:39` (`describe "Register and re-register pools"`, e.g. `:186`, `:195`). The test name `"re-register a pool"` cited in earlier drafts does not exist. Accept-side only and non-discriminating for the same reason as RUL-19. The duplicate-in-one-transaction case is NONE.

### RUL-21: Conway's deposit total adds `numProposals × ppGovActionDeposit` and `numRegDRep × ppDRepDeposit`; the proposal container is an `OSet`, so the count is of **distinct** proposals and a duplicate proposal is a **decoder rejection**, not a double charge
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the title was false: `proposalProceduresTxBodyL` is an `OSet` and a duplicate proposal is a decoder rejection, not a double charge
- **Deviation**: MUST-INHERIT — the proposal count decides the deposit total in conservation. Corrected 2026-09-07: this clause used to end "so duplicates each pay", which cannot happen. `proposalProceduresTxBodyL` is a `Lens' (TxBody l era) (OSet.OSet (ProposalProcedure era))` (`eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:638`), so a duplicate makes the transaction undecodable rather than paying twice. What must be inherited is that the count comes from the *decoded* `OSet`, not from a wire list length.
- **Applies to**: value conservation, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `conwayTotalDepositsTxBody = getTotalDepositsTxCerts … <+> conwayProposalsDeposits pp txBody`
  with `conwayProposalsDeposits pp txBody = length (txBody ^. proposalProceduresTxBodyL) <×> pp ^. ppGovActionDepositL`,
  and `conwayDRepDepositsTxCerts pp certs = nDReps <×> depositPerDRep` counting
  `RegDRepTxCert` occurrences. The proposal container is
  `proposalProceduresTxBodyL :: Lens' (TxBody l era) (OSet.OSet (ProposalProcedure era))`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:638`), whose `length` is the
  number of **distinct** elements. Two structurally identical proposals are not
  deduplicated and do not pay twice — the transaction **fails to decode**:
  `decodeOSet = decodeSetLikeEnforceNoDuplicates (flip snoc) (\oset -> (size oset, oset))`
  (`libs/cardano-data/src/Data/OSet/Strict.hs:109-110`), which reaches
  `decodeListLikeEnforceNoDuplicates` and fails when the decoded element count differs
  from the final size
  (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1057-1076`).
  This is ungated by decoder version, so it holds from Conway on. A duplicate certificate,
  likewise, makes the transaction undecodable from Conway on (`UTX-69`). Sharpens `FEE-49`.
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
  - Undecodable: two structurally identical `ProposalProcedure`s in one transaction. This
    is a deserialisation failure, not `ValueNotConservedUTxO` and not a doubled deposit.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs` (accept side, indirectly).

---

## G. UTXO — outputs

### RUL-22: Shelley `OutputTooSmallUTxO` is a strict `<` on the **ada component only**, against a flat `ppMinUTxOValue`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — `:542-545` and `Shelley/TxOut.hs:94` are exact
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

### RUL-23: Mary uses `Val.pointwise (<)`, which for any output holding a positive token is **always false** — the min-ada check silently does not apply to multi-asset outputs in the current source
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the core `pointwise` claim survives but Allegra is not affected, and the cited `eras/mary/test-suite` golden path does not exist
- **Deviation**: REPORT-UPSTREAM — the ungated 2022 refactor to `Val.pointwise (<)` left the Allegra/Mary min-ada check unable to fire for multi-asset outputs, so current source no longer describes the Mary chain (see FEE-46); implement the historical form and report the missing gate
- **Applies to**: UTXO, Mary (pv 4). Allegra (pv 3) runs the same predicate body but with
  `type instance Value AllegraEra = Coin` (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Era.hs:41`)
  and a flat `getMinCoinTxOut pp _txOut = pp ^. ppMinUTxOValueL`
  (`eras/allegra/impl/src/Cardano/Ledger/Allegra/TxOut.hs:31`), so for Allegra it reduces
  to `c < ppMinUTxOValue` and behaves exactly as RUL-22. Only Mary has a `MultiAsset`
  component for the conjunct to be vacuous over.
- **Behaviour**: `Val.pointwise (<) v (Val.inject (getMinCoinTxOut pp txOut))` expands,
  for `MaryValue`, to `p c d && CM.pointwise (CM.pointwise p) x y` with `y = Map.empty`.
  `CanonicalMaps.pointwise p m@Bin{} Tip = all (`p` zeroC) m`, so the multi-asset part
  requires **every asset quantity to be `< 0`**. Quantities inside a decoded `TxOut`
  value are `Word64`-derived and hence non-negative (`FEE-12`), so the conjunct is false
  and the failure never fires for a multi-asset output. For an *ada-only* output both
  maps are `Tip` and `pointwise _ Tip Tip = True`, so the check reduces to `c < mv` and
  works. Sharpens `UTX-13`, `FEE-46`; that entry records that mainnet's Mary ran the
  strict form, so this is a source-tree/historical divergence. The Allegra rule's own
  comments at `eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:213` and `:269`
  both refer to `scaledMinDeposit`; that is true only for Mary
  (`eras/mary/impl/src/Cardano/Ledger/Mary/TxOut.hs:33`). The ungated refactor that
  introduced the current form is `3c1740839cd7fcf20c3841ff57786f5cc451e412` (2022-02-11),
  which replaced `not (Val.pointwise (>=) …)` with `Val.pointwise (<) …`.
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
- **Existing golden data**: `eras/shelley-ma/test-suite/src/Test/Cardano/Ledger/Mary/Golden.hs:83-215` (`goldenScaledMinDeposit`, wired at `eras/shelley-ma/test-suite/test/Tests.hs:81`) pins `Coin 1407406` for exactly the vector's value at `:87-94`. That is a test of `scaledMinDeposit`, **not** of the rule — nothing exercises the predicate. The path `eras/mary/test-suite` cited in earlier drafts **does not exist**; only `eras/mary/impl` does. The `shelley-ma` test-suite is the right home (`UTX-79`).

### RUL-24: Alonzo `OutputTooSmallUTxO` is `not (Val.pointwise (>=) v (inject minCoin))`, which is `coin(v) < minCoin` for any decodable value — and `minCoin = utxoEntrySize × coinsPerUTxOWord`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — semantics and arithmetic confirmed, but "Existing golden data" was false: no Alonzo assertion exists anywhere in the repository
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
  - Ordering cross-check: a multi-asset output with **no** datum hash
    (`utxoEntrySize = 27 + 11 = 38`, `minCoin = 1_310_316`) costs **less** than an ada-only
    output **with** a datum hash (`27 + 2 + 10 = 39`, `minCoin = 1_344_798`). An
    implementation that treats the datum-hash surcharge as smaller than one asset entry
    gets both boundaries wrong in opposite directions.
  - Degenerate: `Coin 0` output is rejected at any positive `coinsPerUTxOWord`;
    accepted when `coinsPerUTxOWord = 0`.
- **Existing golden data**: NONE for Alonzo. The only `OutputTooSmallUTxO` assertion in the repository is Shelley's `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:546` (`testOutputTooSmall`), which exercises RUL-22's predicate, not Alonzo's. `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs` asserts only `WrongNetworkInTxBody` (`:44`) and `ExUnitsTooBigUTxO` (`:88`). Bounded search: `grep -rn --include='*.hs' 'OutputTooSmallUTxO' .` over the whole repository — two test hits total, neither Alonzo. The earlier "reject side only" claim is therefore wrong in the other direction: there is no Alonzo test at all.

### RUL-25: Babbage/Conway/Dijkstra min-UTxO is `(160 + sizedSize txOut) × coinsPerUTxOByte`, where `sizedSize` is the byte span of the output **as it arrived on the wire**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the cited range `674-681` truncates before `constantOverhead = 160` at `:692`, the constant the finding relies on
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
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:674-692`
  (the narrower `674-681` stops before the constant the finding relies on:
  `constantOverhead = 160` is at `:692`, and the source's own worked example — "the
  absolute minimum value will be 857690, because TxOut without staking address can't be
  less than 39 bytes" — is at `:685-691`, which independently corroborates the test
  vector's `857 690`)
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
- **Verified**: CORRECTED by review 2026-09-07 — `isMultiAssetSmallEnough` is a decoder failure, not an `assert`, and Allegra/Mary have no `maxValSize` parameter to ignore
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
  - Mary: the identical `Value` at 4 000 bytes is accepted, at 4 001 rejected. There is
    **no `maxValSize` protocol parameter in Allegra or Mary at all** — `ppMaxValSizeL` is
    `AlonzoEraPParams`-only (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:143`)
    — so "set it to 100 000 and the bound is still 4 000" is not constructible; the 4 000
    is an `Int64` literal in the rule body
    (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:258`).
  - Independent hard cap, enforced by the **decoder**, not by an assertion:
    `decodeMultiAsset` ends with
    `ma <$ unless (isMultiAssetSmallEnough ma) (fail "MultiAsset is too big to compact")`
    (`eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:337`), ungated by decoder version.
    The same predicate also appears as `Control.Exception.assert` at `:599` and `:745`,
    both compiled out under `-O`, so the assertion is not what enforces it (`FEE-09`).
    With one policy and `n` assets, `n = 1488` gives `44 × 1488 + 28 = 65 500 <= 65 535`
    (accepted) and `n = 1489` gives `65 544 > 65 535`, at which point the transaction
    **fails to decode** — it is never an `OutputTooBigUTxO`.
- **Existing golden data**: `eras/shelley-ma/test-suite/test/Test/Cardano/Ledger/Mary/Examples/MultiAssets.hs:121-124` (`UTX-79`). The `eras/mary/test-suite` path cited in earlier drafts does not exist. No boundary test at 4 000/4 001 or at `ppMaxValSize`/`+1`.

### RUL-27: `OutputBootAddrAttrsTooBig` measures the derivation-path plus **unknown** attribute bytes and rejects at `> 64`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — `:558-565` is exact, `bootstrapAddressAttrsSize` verified, and the NONE claim confirmed by exhaustive grep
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
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — it breaks at Dijkstra, which has seven network predicates across four rules, with the withdrawal one moved to ENTITIES and non-static there
- **Deviation**: MUST-INHERIT — an absent `txNetworkId` must be accepted, and each of the three checks reports its own client-visible constructor
- **Applies to**: UTXO, Shelley → Conway (the third check from Alonzo). In Dijkstra only
  (1) and (2) remain in UTXO.
- **Behaviour**: (1) `validateWrongNetwork` filters outputs by `getNetwork a /= netId`
  and reports `WrongNetwork netId [addrs]`; (2) `validateWrongNetworkWithdrawal` filters
  withdrawal keys by `aaNetworkId a /= netId` and reports `WrongNetworkWithdrawal netId [accountAddrs]`;
  (3) `validateWrongNetworkInTxBody` is `SNothing -> pure ()` / `SJust bid -> netId == bid`,
  reporting `WrongNetworkInTxBody (Mismatch bid netId)`. A transaction with **no**
  `networkId` field is fine at any network. The `netId` itself comes from the STS reader
  environment (`asks networkId`), not from the protocol parameters. All three are
  `runTestOnSignal` from Alonzo on, so they are **skipped on mempool re-application**
  (`UTX-05`).

  From Dijkstra the withdrawal check leaves UTXO entirely. It runs in ENTITIES
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:284`,
  `runTest $ Shelley.validateWrongNetworkWithdrawal network (tx ^. bodyTxL)`) and in
  SUBENTITIES (`.../Rules/SubEntities.hs:257`), reported as `WrongNetworkInWithdrawals` /
  `SubWrongNetworkInWithdrawals` (`Entities.hs:374`, `SubEntities.hs:317`); the old
  constructor is dead in Dijkstra's UTXO —
  `Conway.WrongNetworkWithdrawal _ _ -> error "Impossible: \`WrongNetworkWithdrawal\` for UTXO"`
  (`.../Rules/Utxo.hs:610`). Dijkstra additionally introduces
  `WrongNetworkInDirectDeposits`, `WrongNetworkInAccountBalanceIntervals` and
  `WrongNetworkInStartingAccountBalanceIntervals` (`Entities.hs:116-130`, run at
  `:285-287`). That is **seven** network predicates across four rules, not three. Note
  also that the ENTITIES checks use `runTest`, so unlike their UTXO ancestors they are
  **not** static and are **not** skipped on mempool re-application.
  Sharpens `UTX-25`, `UTX-78`.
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
  - Dijkstra: one Mainnet withdrawal on a Testnet node ⇒ `WrongNetworkInWithdrawals`,
    raised from ENTITIES, **not** `WrongNetworkWithdrawal` from UTXO. A harness that
    expects the Conway constructor sees a different `ApplyTxError` for the same verdict.
- **Existing golden data**: NONE before Dijkstra for (1) and (2) (`UTX-78`).

---

## H. UTXO — collateral

### RUL-29: The whole collateral block is gated on a **non-empty redeemer map**, and in Dijkstra on the redeemers of the *batch*
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — `:312-314` is exact and the Dijkstra gate widening is exact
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
- **Verified**: CONFIRMED by review 2026-09-07 — the cross-multiplication and the `ceiling` are verified, and the `fee = 1` bullet genuinely discriminates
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
  - **Regression anchor, not a discriminator**: `fee = 200_000` ⇒ required
    `ceil(300_000) = 300_000`. Accepted: collateral balance `300_000`
    (`30_000_000 >= 30_000_000`). Rejected: `299_999` →
    `InsufficientCollateral (DeltaCoin 299999) (Coin 300000)`. Note
    `200_000 × 150 / 100 = 300_000` exactly, so floor and ceiling agree and this row cannot
    separate a correct implementation from the Java-integer-division one.
  - **Rounding-sensitive case — the load-bearing row**: `fee = 1` ⇒ `ceil(1.5) = 2`.
    Accepted: balance `2` (`200 >= 150`).
    Rejected: balance `1` (`100 >= 150` is false) → `InsufficientCollateral (DeltaCoin 1) (Coin 2)`.
    Java integer division `1 * 150 / 100 = 1` would **accept** balance 1. This is the
    single most likely place for a Java implementation to diverge on a script transaction.
  - Degenerate: `fee = 0` ⇒ required 0; balance `0` accepted (`0 >= 0`), but
    `NoCollateralInputs` still fires if the collateral set is empty.
- **Existing golden data**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:117` — `InsufficientCollateral (toDeltaCoin collateral) expectedCollateral`; reject side only.

### RUL-31: From Babbage the collateral balance is **net of the collateral return**, and the same net figure is both the sufficiency input and the fee taken on a phase-2 failure
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — "the negative-net case is NONE" is false; `Conway/Binary/Regression.hs:84-136` covers it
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
- **Existing golden data**: `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:154-178` asserts `IncorrectTotalCollateralField (DeltaCoin 3_000_000) (Coin 1_000_000)` from collateral inputs of 5 000 000 minus a return of 2 000 000 — direct confirmation of the net semantics. The **negative-net case is covered**, contrary to earlier drafts: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Binary/Regression.hs:84-136`, `it "InsufficientCollateral is not encoded with negative coin #4198"`, round-trips the failure through CBOR at version 11. The accepted net-boundary case (net exactly equal to the required amount) is NONE.

### RUL-32: `IncorrectTotalCollateralField` is exact equality between the **net** balance and the declared `totalCollateral`; an absent field skips the check
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the vector pinned no fee or collateral percentage, so its "Accepted" row did not exclude a co-firing `InsufficientCollateral`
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
- **Test vector**: `collateralPercentage = 150`, `fee = 200_000` (so the required
  collateral is 300 000 and `validateInsufficientCollateral` passes throughout),
  collateral inputs summing to `Coin 5_000_000`, return `Coin 4_000_000` ⇒ net
  `Coin 1_000_000`. Without pinning the fee and percentage, the "Accepted" row below does
  not exclude a co-firing `InsufficientCollateral`, and a reader cannot tell whether the
  transaction is accepted for the reason this finding is about.
  - Accepted: `totalCollateral = SJust (Coin 1_000_000)`.
  - Accepted: `totalCollateral = SNothing`.
  - Rejected: `SJust (Coin 5_000_000)` (the gross figure) →
    `IncorrectTotalCollateralField (DeltaCoin 1000000) (Coin 5000000)`.
  - Rejected: `SJust (Coin 999_999)` and `SJust (Coin 1_000_001)` alike.
- **Existing golden data**: `eras/babbage/impl/testlib/Test/Cardano/Ledger/Babbage/Imp/UtxosSpec.hs:178` — `IncorrectTotalCollateralField (DeltaCoin 3_000_000) (Coin 1_000_000)`; reject side only.

### RUL-33: `TooManyCollateralInputs` is `<=` on a `Word16` count of a **`Set TxIn`**, so duplicate collateral inputs cannot inflate it, and the check runs even with zero redeemers
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the Alonzo omission is confirmed with a named commit, but the duplicate-`TxIn` row is undecodable from decoder version 9
- **Deviation**: REPORT-UPSTREAM — the `<=` bound and the set-size count must be copied exactly, and the Alonzo omission is a regression with a named commit that should be reported. (Relabelled 2026-09-07 from `MUST-INHERIT + REPORT-UPSTREAM`: the axis takes one value, and `REPORT-UPSTREAM` already means *reproduce the historical behaviour and tell the ledger team*, so the compound said the inheriting half twice.)
- **Applies to**: UTXO. Runs in Babbage (pv 7–8), Conway (pv 9–11) and Dijkstra (pv 12).
  **Absent from the current Alonzo transition** — the call was deleted by `546b83dd5`
  (2022-12-12, "Redo how we manage deposits (#3127)"), leaving only the specification
  comment at `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:584` with no
  `runTest` beneath it. The predicate function itself still exists at `:484-495`. It was
  enforced throughout mainnet's Alonzo, so a replay of pv 5–6 must still apply it
  (`UTX-17`).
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
  - Accepted **at pv 7–8 only**: 4 collateral entries on the wire of which two are
    identical ⇒ set size 3. At decoder version ≥ 9 (Conway) the same bytes are a
    **deserialisation failure** — `decodeSet` routes through
    `decodeSetLikeEnforceNoDuplicates` from version 9
    (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:942-952`,
    enforcement at `:1057-1076`) — so this row is unreachable in the eras where the
    predicate actually runs alongside it, and cannot be used as a general "set, not list"
    probe.
  - Word16 typing (**the primary discriminator**): `maxCollateralInputs = 3`, 3 distinct
    accepted, 4 distinct rejected — this is the row that pins `<=` and the `Word16` width.
  - Degenerate: 0 collateral inputs is accepted by *this* predicate (`0 <= 3`);
    `NoCollateralInputs` catches it separately, and only when redeemers are present.
- **Existing golden data**: NONE (`UTX-73`).

### RUL-34: `NoCollateralInputs` tests the **UTxO-restricted** collateral map, so a collateral input that is not in the UTxO produces *three* failures
- **Severity**: CONSENSUS-CRITICAL for the `ScriptsNotPaidUTxO` half (a script-locked collateral input is rejected); INTEROP for the `NoCollateralInputs` half
- **Verified**: CORRECTED by review 2026-09-07 — the heading said *two* failures where the body, the deviation and the vector all say three; three is right
- **Deviation**: MUST-INHERIT — `ScriptsNotPaidUTxO` must be reproduced exactly. The free half, named rather than split off: `NoCollateralInputs` is only `CLIENT-CONTRACT`, because testing the declared set instead of the resolved map never flips a verdict — `BadInputsUTxO` rejects the transaction anyway — and only the failure list differs, which is CBOR-serialised to node-to-client clients. (Relabelled 2026-09-07: the axis takes one value, and the convention is to keep the stronger label and name the free half here.)
- **Applies to**: UTXO, Alonzo (pv 5) → Dijkstra (pv 12)
- **Behaviour**: `failureIf (null utxoCollateral) NoCollateralInputs`, where
  `utxoCollateral = Map.restrictKeys utxo collateral`. It is the *resolved* collateral
  that must be non-empty, not the declared set. A transaction declaring one collateral
  input that does not exist in the UTxO gets `NoCollateralInputs` from here **and**
  `BadInputsUTxO` from RUL-11 (Alonzo checks `inputsAndCollateral`; Babbage+ check
  `allInputs`) **and** `InsufficientCollateral (DeltaCoin 0) …`. Three failures, one
  cause. `ScriptsNotPaidUTxO` reports the same map filtered by `not . vKeyLocked`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:344-345`), so a script-locked
  collateral input is rejected. `vKeyLocked` is `isKeyHashAddr` / `isKeyHashCompactAddr`
  (`:275-279`), and
  `isKeyHashCompactAddr cAddr = isBootstrapCompactAddr cAddr || not (isPayCredScriptCompactAddr cAddr)`
  (`:271-273`) — so a **Byron bootstrap address also passes**. "the address must be a key
  hash" is too narrow; the test is "not a script payment credential".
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
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — all three reported-value branches are verified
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
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — "a *regular* output to a pointer address is still fine" is false end to end under PlutusV4
- **Deviation**: MUST-INHERIT — a pointer staking reference in the collateral return is rejected in Dijkstra and accepted before it
- **Applies to**: UTXO, Dijkstra (pv 12) only
- **Behaviour**: `failOnJustStatic` on the pattern
  `SJust collateralReturn` with `Addr _ _ (StakeRefPtr {})`. The boundary is
  categorical, not numeric: a collateral return to an address with `StakeRefPtr` is
  rejected; `StakeRefBase` and `StakeRefNull` are accepted, as is `SNothing`.
  Because it is `failOnJustStatic` it is skipped on mempool re-application (`UTX-62`).
  A *regular* output to a pointer address is still fine **at the UTXO level** — the
  restriction is on the collateral return alone. It is **not** fine end to end: in
  Dijkstra a pointer address in any output that reaches a **PlutusV4** script context
  fails translation with `PointerPresentInOutput` —
  `StakeRefPtr _ -> Left . inject . PointerPresentInOutput @era $ NES.singleton txOutSource`
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:734`, reached from
  `toPlutusTxOut` at `:682`) — surfacing as `CollectErrors [BadTranslation …]`, not as a
  UTXO failure. PlutusV1–V3 contexts carry no such check (bounded search: `StakeRefPtr` in
  `eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs` and
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs` — zero hits). Note the severity
  above: this predicate runs under `ValidateAll` in block validation, and
  `failOnJustStatic` only removes it from mempool re-application.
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
- **Verified**: CORRECTED by review 2026-09-07 — `pointWiseExUnits` is exact, but Dijkstra sums only the top-level transaction, so the batch scope was wrong; whether that is intended is UNVERIFIABLE from this tree, and the `measures` instances were read at 0.1.0.1 while the nix closure builds 0.1.0.3
- **Deviation**: MUST-INHERIT — componentwise `<=` accepts `ExUnits` that any scalar comparison rejects
- **Applies to**: UTXO, Alonzo (pv 5) → Dijkstra (pv 12)
- **Behaviour**: `pointWiseExUnits (<=) totalExUnits maxTxExUnits`, which is
  `(mem₁ <= mem₂) && (steps₁ <= steps₂)`. Both components must be within bound; either
  alone over the bound rejects. The summed units are the **declared** ones in the
  redeemer map (`foldMap snd … unRedeemersL`), added as `Natural` with no saturation.

  In Dijkstra the sum is **not** batch-wide. `totExUnits` reads only the top-level
  transaction's redeemer map
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxWits.hs:36`); SUBUTXO runs no
  execution-unit check at all (`.../Rules/SubUtxo.hs:322` is
  `ExUnitsTooBigUTxO _ -> error "Impossible: \`ExUnitsTooBigUTxO\` for SUBUTXO"`); and the
  block-level bound folds over top-level transactions alone
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Bbody.hs:167-176`, called from
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Bbody.hs:370`). A sub-transaction's
  declared units are therefore bounded by nothing. Contrast RUL-29, where the collateral
  gate *does* widen to the batch. **Whether this is intended is UNVERIFIABLE from this
  tree**; the Dijkstra sub-transaction specification would settle it.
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
  `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:152-157`
  (`pointWiseExUnits` / `zipSemiExUnits`); `:166-167`
  (`instance Ord OrdExUnits where compare = coerce (zipSemiExUnits compare)` — exactly the
  lexicographic ordering on `(mem, steps)` that the trap warns against, with the source's
  own comment at `:86`, "It is deliberate that there is no Ord instance, use
  `pointWiseExUnits` instead"); and `:90-92, 104-106` for the summation. `ExUnits` is
  `ExUnits' Natural` whose `Semigroup` is derived `via InstantiatedAt Measure`, which is
  `plus` —
  `instance Measure a => Prelude.Semigroup (InstantiatedAt Measure a) where (<>) = coerce $ plus @a`
  (`measures:src/Data/Measure/Class.hs:196-198`) — applied componentwise through the
  Generic instance, `gplus (l1 :*: r1) (l2 :*: r2) = gplus l1 l2 :*: gplus r1 r2`
  (`measures:src/Data/Measure/Class.hs:261-263`; the `Measure (InstantiatedAt Generic a)`
  instance that carries the `via InstantiatedAt Generic` derivation of
  `Measure (ExUnits' a)` is at `:216-218` — cite **both**, since `:216-218` is not the
  `:*:` case), bottoming out in `instance Measure Natural where … plus = (Prelude.+)`
  (`:98-100`) — **unbounded**. The fixed-width `Measure` instances instead use
  `checkedPlus`, which *throws* `DataMeasureClassOverflowException` (`:130-163`, exception
  type at `:181`); `ExUnits` never takes that branch. A Java port holding execution units
  in `long` therefore **wraps silently** where the ledger either sums exactly or throws.
  Caveat: these `Measure` instances were read at `measures` 0.1.0.1 from this checkout's
  own `dist-newstyle` and cross-checked against 0.1.0.0 and 0.1.0.2 (all byte-identical on
  both instances); the nix closure builds **0.1.0.3**, for which no source exists on this
  machine. `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:78` pins
  the actually-linked version's behaviour, so the risk is low, but the version gap is real.
- **Consequence if wrong**: accepts a transaction the network rejects.
- **Test vector**: `maxTxExUnits = ExUnits {exUnitsMem = 14_000_000, exUnitsSteps = 10_000_000_000}`.
  - Accepted: total `(14_000_000, 10_000_000_000)` — exactly the bound in both components.
  - Rejected: `(14_000_001, 0)` → `ExUnitsTooBigUTxO (Mismatch (OrdExUnits (14000001,0)) (OrdExUnits (14000000,10000000000)))`.
  - Rejected: `(0, 10_000_000_001)`.
  - Degenerate: total `(0, 0)` — a redeemer declaring zero units — is accepted here but
    still switches on the collateral block (RUL-29).
- **Existing golden data**: `eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Imp/UtxoSpec.hs:88` (reject side).

### RUL-38: `BabbageNonDisjointRefInputs` is a phase-1 UTXO predicate only at protocol majors 9 and 10; from pv 11 the same disjointness requirement **moves** into PlutusV3-and-later script-context translation
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the pv-9/10 window is right, but at pv ≥ 11 the check moved into PlutusV3-and-later script-context translation rather than disappearing
- **Deviation**: MUST-INHERIT — the majors-9-and-10-only window decides whether overlapping reference inputs are accepted
- **Applies to**: UTXO, Conway pv 9 and pv 10; off at pv ≤ 8 and pv ≥ 11
- **Behaviour**: the check is wrapped in
  `when (pvMajor pv > eraProtVerHigh @BabbageEra && pvMajor pv < natVersion @11)`.
  `eraProtVerHigh @BabbageEra = 8`, so the window is `8 < pv < 11`, i.e. **exactly 9 and
  10**. Inside the window, `inputs ∩ referenceInputs` must be empty. Outside it, an input
  may be both spent and referenced — and `txNonDistinctRefScriptsSize` deliberately
  counts such an input only once (RUL-03).

  The requirement does not disappear at pv 11 — it relocates.
  `when (pvMajor ltiProtVer >= natVersion @11) $ checkReferenceInputsNotDisjointFromInputs txBody`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:521`, in the PlutusV3 context
  builder), with the check itself at `:852-863`:

  ```haskell
  checkReferenceInputsNotDisjointFromInputs txBody =
    case toList (txInputs `Set.intersection` refInputs) of
      (x : xs) -> Left . inject $ ReferenceInputsNotDisjointFromInputs @era $ x :| xs
      []       -> Right ()
  ```

  In Dijkstra it is unconditional in both the V3 and V4 context builders
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:450` and `:620`). It surfaces
  as `CollectErrors [BadTranslation (ReferenceInputsNotDisjointFromInputs …)]` from UTXOS,
  not as a UTXO predicate failure. Sharpens `UTX-22`.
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
  - At `pv = 11` and `pv = 12` the UTXO predicate is off (the Dijkstra transition does not
    call `disjointRefInputs` at all), but the verdict depends on the script language:
    **accepted** with no Plutus script and with PlutusV1/V2; **rejected** with PlutusV3 or
    later, as `CollectErrors [BadTranslation (ReferenceInputsNotDisjointFromInputs [i])]`.
    An implementation that simply drops the check at pv 11 accepts a PlutusV3 transaction
    the network rejects.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxosSpec.hs:107-130` and `:133-150` cover **both** sides of the pv-11 split, including the language dependence. The earlier "reject side at pv 9/10" understated it.

---

## J. UTXOW

### RUL-39: The auxiliary-data check is a strict four-way case on `(auxDataHash, auxData)`, and each arm has its own constructor
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — `validateTxAuxData` is `const True` only in Shelley, and the golden data covers three arms, not one
- **Deviation**: MUST-INHERIT — each arm's constructor, and the arm that fires two failures, are what `ApplyTxError` carries
- **Applies to**: UTXOW, all eras Shelley → Dijkstra
- **Behaviour**: `(SNothing, SNothing) -> pure ()`; `(SJust mdh, SNothing) -> MissingTxMetadata mdh`;
  `(SNothing, SJust md) -> MissingTxBodyMetadataHash (hashTxAuxData md)`;
  `(SJust mdh, SJust md) ->` *both* `hashTxAuxData md == mdh` (else `ConflictingMetadataHash`)
  *and* `validateTxAuxData cache pv md` (else `InvalidMetadata`). Note the last arm runs
  **both** predicates — a transaction with a wrong hash *and* malformed Plutus scripts in
  its auxiliary data produces two failures. `validateTxAuxData` is `const True` only in
  **Shelley** (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxAuxData.hs:97`); Allegra and
  Mary use ``\_ _ as -> as `deepseq` True``
  (`eras/allegra/impl/src/Cardano/Ledger/Allegra/TxAuxData.hs:104`,
  `eras/mary/impl/src/Cardano/Ledger/Mary/TxAuxData.hs:34`) — it forces the auxiliary data
  but cannot fail, so `InvalidMetadata` is still unreachable in Shelley, Allegra and Mary.
  From Alonzo it examines only the **Plutus** scripts in the auxiliary data — native
  scripts pass unconditionally (`UTX-70`). Sharpens `UTX-37`.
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
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/UtxowSpec.hs:93-105` (`MissingTxMetadata`), `:108-115` (`MissingTxBodyMetadataHash`) and `:118-131` (`ConflictingMetadataHash`) — **three** of the four arms, not one. The two-failure arm (`ConflictingMetadataHash` together with `InvalidMetadata`) and `InvalidMetadata` on its own are genuinely NONE.

### RUL-40: `MIRInsufficientGenesisSigsUTXOW` requires `|genSig| >= quorum` and only when at least one MIR certificate is present
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — "only a trace property; no unit assertion" is false: `Examples/Mir.hs:188-200` asserts the constructor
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
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/Mir.hs:188-200` (`mirFailWits`) asserts `MIRInsufficientGenesisSigsUTXOW` with a concrete 4-element genesis-delegate set. "only a trace property; no unit assertion" (`UTX-80`) is **false**. The accept-side boundary (exactly a quorum) is NONE.

### RUL-41: Missing vs. extraneous scripts are two separate set differences, and which scripts are validated changes at Babbage
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — Babbage reverses the emission order and subtracts reference scripts first, and the Alonzo-vs-Babbage split is already tested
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
  reachable as a reference script is `ExtraneousScriptWitnessesUTXOW`.

  The emission order changes at Babbage. Shelley and Alonzo emit Missing then Extraneous
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:393-396`); Babbage, Conway
  and Dijkstra emit **Extraneous first**:

  ```haskell
  -- eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:215-223
  babbageMissingScripts _ sNeeded sRefs sReceived =
    sequenceA_
      [ failureOnNonEmptySet extra   Shelley.ExtraneousScriptWitnessesUTXOW
      , failureOnNonEmptySet missing Shelley.MissingScriptWitnessesUTXOW
      ]
    where
      neededNonRefs = sNeeded `Set.difference` sRefs
      missing       = neededNonRefs `Set.difference` sReceived
      extra         = sReceived `Set.difference` neededNonRefs
  ```

  Note also that Babbage subtracts `sRefs` from `sNeeded` first, so a needed script
  supplied *only* as a reference script is neither missing nor extraneous. Sharpens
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
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:215-223`
  (`babbageMissingScripts`, reversed order and the `sRefs` subtraction) and `:232-244`
  (`validateFailedBabbageScripts`, which filters `scriptsProvided` by
  `scriptIsNeeded && scriptDoesNotValidate` — needed only).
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
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/UtxowSpec.hs:133-147` already asserts the Alonzo-versus-Babbage native-script-scope split directly. `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:379-405` (not `379-403`, which truncates before the closing bracket) asserts the two-failure set for the vkey analogue.

### RUL-42: `PPViewHashesDontMatch` becomes `ScriptIntegrityHashMismatch` at exactly pv 11 — same predicate, different constructor and payload
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07 — `:294-298` is exact and the `originalBytes` payload is verified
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
- **Verified**: CONFIRMED by review 2026-09-07 — `:258-274` is exact and `extSymmetricDifference` is verified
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
- **Verified**: CORRECTED by review 2026-09-07 — the vector's arithmetic was wrong by one epoch length and reproduced the very bug the trap field warns against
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
- **Test vector**: epoch length 432 000 with epoch 0 starting at slot 0,
  `stabilityWindow = 129_600`, current epoch 300. First slot of epoch **301** =
  `432_000 × 301 = 130_032_000`; `tooLate = 130_032_000 - 129_600 = 129_902_400`.
  - Accepted: `slot = 129_902_399` (largest accepted).
  - Rejected: `slot = 129_902_400` →
    `MIRCertificateTooLateinEpochDELEG (Mismatch (SlotNo 129902400) (SlotNo 129902400))`
    — supplied == expected is *not* a contradiction: the relation is `RelLT`.
  - Rejected: `slot = 129_902_401`.
  - The earlier figures (first slot of epoch 301 = 129 600 000, `tooLate` = 129 470 400)
    were `432_000 × 300`, i.e. the **current** epoch's first slot — exactly the trap named
    in "Naive-implementation trap". An implementation with that bug reproduces those
    expected values, so the vector as previously written could not detect it.
  - The "Degenerate: at chain slot 0" row is deleted. `*-` clamps to 0 only when
    `epochLength × (curEpoch + 1) <= stabilityWindow`, which requires
    `stabilityWindow >= epochLength` — false for mainnet (129 600 < 432 000) and for
    `testGlobals` (33 < 100). The clamp is unreachable.
- **Existing golden data**: only a trace property (`UTX-80`).

### RUL-45: `InsufficientForInstantaneousRewardsDELEG` is `<=` against a pot that includes the pending delta from **earlier MIR certificates in the same transaction**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the mechanism and all four arithmetic bullets are right, but "only a trace property" is false and the two negativity checks apply to different maps
- **Deviation**: MUST-INHERIT — the pot includes the pending delta from earlier MIR certificates in the same transaction, moving the boundary
- **Applies to**: DELEG, Shelley (pv 2) → Babbage (pv 8)
- **Behaviour**: `requiredForRewards <= available` — inclusive accept at equality, where
  `requiredForRewards = fold combinedMap` is the sum over the **union** of this
  certificate's map with the already-accumulated `dsIRewards` map. At pv > 4 the union
  is `Map.unionWith (<>)` (values *added*, negatives allowed provided every sum stays
  `>= 0`, else `MIRProducesNegativeUpdate`) and `available = potAmount + delta`; at
  pv ≤ 4 it is `Map.union` (left-biased *override*), negatives are rejected outright with
  `MIRNegativesNotCurrentlyAllowed`, and `available = potAmount` with no delta. The two
  negativity checks are applied to **different maps**: at pv > 4 the union is
  `Map.unionWith (<>)` and `all (>= mempty)` is checked on the **combined** map `cm`
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:394-395`), so an existing
  positive entry can absorb a negative delta; at pv ≤ 4 `all (>= mempty)` is checked on
  the **raw certificate map** `credCoinMap` before any union (`:398`), so a single
  negative entry is rejected regardless of what is already accumulated. Same operator, two
  different operands.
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
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/MirTransfer.hs:159-183` asserts `InsufficientForInstantaneousRewardsDELEG` four times with concrete pots; `:140` and `:148` assert `MIRProducesNegativeUpdate`; `:191` and `:199` the pv-4 counterparts; `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/Mir.hs:205-221` covers the epoch-boundary side. "only a trace property (`UTX-80`)" is **false**. The pv-4-versus-pv-5 union-semantics boundary is NONE.

### RUL-46: `SendToOppositePotMIR` has a **two-sided** bound: `coin >= 0` and `coin <= availableAfterMIR`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — "Existing golden data: NONE" is false for three of the four constructors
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
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/MirTransfer.hs:223` and `:231` assert `InsufficientForTransferDELEG`; `:124` and `:132` assert `MIRTransferNotCurrentlyAllowed` at pv 4. "NONE" is **false** for three of the four constructors. Only `MIRNegativeTransfer` is genuinely uncovered, and so is the `Coin 0` accept boundary.

### RUL-47: `StakeKeyNonZeroAccountBalanceDELEG` fires **before** `StakeKeyNotRegisteredDELEG`, and an unregistered credential produces only the latter
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — Conway's constructor is `StakeKeyHasNonZeroAccountBalanceDELEG` with CBOR tag 4, and the refund check runs ahead of it
- **Deviation**: MUST-INHERIT — which of the two failures fires, and that only one does, is what `ApplyTxError` carries
- **Applies to**: DELEG, all eras (Shelley form and Conway form both)
- **Behaviour**: `unregisterShelleyAccount` returns `(mAccountState, accounts)`; the
  balance check is a `Maybe` computation that requires `mAccountState` to be `Just`, so
  for an unregistered credential it yields `Nothing` and **no** balance failure. The
  registration check runs afterwards and adds `StakeKeyNotRegisteredDELEG`. The balance
  predicate is `guard (accountBalance /= mempty)` — **any** non-zero balance rejects; the
  boundary is 0 accepted, 1 rejected. Conway's form is **not** identical. The constructor
  is renamed — `StakeKeyHasNonZeroAccountBalanceDELEG Coin`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:110`, CBOR tag 4 at
  `:137-138` and `:153`) rather than Shelley's `StakeKeyNonZeroAccountBalanceDELEG` — and
  one further failure runs **ahead** of it: `failOnJust checkInvalidRefund id` at `:268`,
  then
  `failOnJust checkStakeKeyHasZeroRewardBalance (injectFailure . StakeKeyHasNonZeroAccountBalanceDELEG)`
  at `:269-271`, then `StakeKeyNotRegisteredDELEG` at `:272-275`. The Conway order is
  refund → balance → not-registered, three deep, not two. Sharpens `UTX-81`.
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
  - Conway, credential `c` registered with balance `Coin 1` and stored deposit
    `Coin 2_000_000`, certificate `ConwayUnRegCert c (SJust (Coin 999_999))` ⇒ **two**
    failures in order: `RefundIncorrectDELEG (Mismatch (Coin 999999) (Coin 2000000))` then
    `StakeKeyHasNonZeroAccountBalanceDELEG (Coin 1)`. A port that emits Shelley's
    constructor name, or that orders balance before refund, produces a different
    `ApplyTxError`.
- **Existing golden data**: NONE (`UTX-81`).

### RUL-48: `StakePoolCostTooLowPOOL` is `sppCost >= minPoolCost` — equality accepted; the existing ImpTest can generate the accepted value
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07 — all three citations are exact, including the inclusive `choose (0, unCoin minPoolCost)`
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
- **Verified**: CONFIRMED by review 2026-09-07 — the two-sided bound, both mismatches and the `Word64` wrap are all verified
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

### RUL-50: `PoolMedataHashTooBig` is `sizeofByteArray <= 32` and only at pv > **(4,0)** — a **`ProtVer` comparison including the minor version**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: REFUTED by review 2026-09-07 — the gate is `pv > ProtVer (natVersion @4) 0`, not `@5`, so the check is **ON** at pv `(5,0)` and the catalogue's original text would have made Bean false-accept a 33-byte pool metadata hash
- **Deviation**: MUST-INHERIT — the gate is `pv > ProtVer (natVersion @4) 0`, i.e. **`> (4,0)`**, minor version included, and it decides when the 32-byte cap applies at all. Corrected 2026-09-07: this clause said `> (5,0)`, which is the refuted claim the body above now disproves, and it is the line a reader skimming the deviation column would have acted on. Getting it wrong **false-accepts** a 33-byte pool metadata hash at pv (5,0) — a transaction the Haskell node rejects.
- **Applies to**: POOL, Mary (pv 4, minor ≥ 1) → Dijkstra
- **Behaviour**: **REFUTED as previously written.** The gate is
  `restrictPoolMetadataHash pv = pv > ProtVer (natVersion @4) 0`, not `@5`.
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/SoftForks.hs` is fourteen lines long in
  total and the equation is **line 14**; the whole module is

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

  `ProtVer`'s `Ord` is derived field-order lexicographic —
  `data ProtVer = ProtVer {pvMajor :: !Version, pvMinor :: !Word32} deriving (Show, Eq, Generic, Ord, NFData)`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:212-213`) — so `(5,0) > (4,0)`
  is **True**: the check is **ON** at protocol version `(5,0)`. The real boundary is
  `(4,0)`: off at `(4,0)` and below, on at `(4,1)` and at every version from `(5,0)`
  upward. The earlier claim "off at exactly `(5,0)` and on at `(5,1)`" is false, and
  implementing this finding as it was written would make Bean **FALSE-ACCEPT a 33-byte
  pool metadata hash at pv `(5,0)`** — a transaction the Haskell node rejects.

  It remains true that this is a comparison of the whole `ProtVer`, **minor version
  included**, unlike the other gates in this file which compare `pvMajor` only. Inside the
  gate, `sizeofByteArray (pmHash pmd) <= fromIntegral (hashSize ([] @HASH))` where
  `HASH = Blake2b_256`, so the bound is **32** and equality is accepted. The check runs
  only when `sppMetadata` is `SJust`. The consumer is unchanged and was correctly quoted.
- **Naive-implementation trap**: gating on `pvMajor >= 5`. The earlier text called this
  "one minor version early"; it is **inverted** — `pvMajor >= 5` turns the check on one
  minor version **late**, and false-accepts a 33-byte pool metadata hash at protocol
  version `(5,0)`. The second trap is using 28 (`ADDRHASH`, Blake2b_224) as the bound.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:245-250`
  ```haskell
  when (SoftForks.restrictPoolMetadataHash pv) $
    forM_ sppMetadata $ \pmd ->
      let s = sizeofByteArray $ pmHash pmd
       in s <= fromIntegral (hashSize ([] @HASH)) ?! injectFailure (PoolMedataHashTooBig sppId s)
  ```
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/SoftForks.hs:11-14` (the earlier citation
  `:9-12` is wrong — line 9 is the `import`);
  `libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:119` (`type HASH = Hash.Blake2b_256`);
  consumer `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:245-250`.
- **Consequence if wrong**: **accepts a transaction the network rejects** — a 33-byte pool
  metadata hash at pv `(5,0)`, and at every `(4, minor ≥ 1)`.
- **Test vector**:
  - Accepted at any protocol version: metadata hash of exactly 32 bytes.
  - Accepted at `(4,0)` and below: 33 bytes, or 1 000 bytes — the check does not run.
  - **Rejected at `(4,1)`** (smallest version at which it runs): 33 bytes →
    `PoolMedataHashTooBig kh 33`. This is the discriminating row; a `pvMajor >= 5` port
    accepts here.
  - **Rejected at `(5,0)`**: 33 bytes. A port that reads the earlier "off at exactly
    (5,0)" text accepts here.
  - Accepted: `sppMetadata = SNothing` at any size (vacuous).
- **Existing golden data**: `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:79-93` — reject side, drawn from `choose (33, 82)`; marked `disableInConformanceIt`. **It cannot catch this defect**: `:89` gates on `pvMajor pv < natVersion @5`, which cannot distinguish `@4` from `@5`, because ImpTest always sets minor 0 (`eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/ImpTest.hs:646`, `:732`).

### RUL-51: `addEpochInterval` is unchecked `Word64` addition and `binOpEpochNo (-)` is unchecked `Word64` subtraction — both **wrap**, and `computeDRepExpiry` can underflow to a huge epoch
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the provenance UNVERIFIED is RESOLVED (CHaP `cardano-slotting-0.2.1.0` = `IntersectMBO/cardano-base` rev `a02ed49194501620f03b2f868aabd5a48ebde937`; the quote was byte-identical and the line numbers right, only the path was wrong) and the "reachable early" claim is wrong; caveat: that version was resolved from the CHaP source index and tarball, not from a `cabal build` plan
- **Deviation**: MUST-INHERIT — the wrapped epoch becomes the stored DRep expiry, and a signed Java `long` wraps the other way
- **Applies to**: every epoch-arithmetic boundary — POOL retirement (RUL-49, `Pool.hs:310`),
  GOVCERT DRep expiry (RUL-106, `GovCert.hs:303-306`), CERTS dormant-expiry bumps
  (`Certs.hs:294`, `:334`), DELEG MIR deadline (`Deleg.hs:443`), GOV action expiry
  (RUL-63), RATIFY committee terms (RUL-70)
- **Behaviour**: `addEpochInterval (EpochNo n) (EpochInterval m) = EpochNo (n + fromIntegral @Word32 @Word64 m)`
  — modular `Word64` arithmetic with **no saturation and no bounds check**.
  `binOpEpochNo op en1 en2 = EpochNo $ op (unEpochNo en1) (unEpochNo en2)`, so
  `computeDRepExpiry ppDRepActivity currentEpoch numDormantEpochs =
   binOpEpochNo (-) (addEpochInterval currentEpoch ppDRepActivity) numDormantEpochs`
  underflows to a value near `2^64` whenever
  `numDormantEpochs > currentEpoch + ppDRepActivity`. That underflow is **not reachable
  through the STS**: `vsNumDormantEpochs` starts at 0
  (`eras/conway/impl/src/Cardano/Ledger/Conway/State/VState.hs:76`), is incremented by at
  most one per epoch (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:204`) and
  is reset to 0 on any proposal
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:327`), so
  `numDormantEpochs <= currentEpoch` is invariant and the subtraction cannot underflow; at
  pv 9 the subtraction is skipped entirely
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:286-292`). The wrap remains
  a hard contract on the arithmetic primitive — a fuzzer driving `computeDRepExpiry`
  directly, or any future caller without that invariant, hits it — but it is not reachable
  from a valid chain.
- **Naive-implementation trap**: Java's `long` is signed, so `n + m` past `Long.MAX_VALUE`
  goes **negative** rather than wrapping to a large unsigned value, and every subsequent
  `<=`/`<` comparison flips. An implementation that saturates at `Long.MAX_VALUE`
  diverges from Haskell in the opposite direction.
- **Evidence**: `cardano-slotting-0.2.1.0`, `src/Cardano/Slotting/Slot.hs:136-141`:
  ```haskell
  -- | Convenience function for doing binary operations on two `EpochNo`s
  binOpEpochNo :: (Word64 -> Word64 -> Word64) -> EpochNo -> EpochNo -> EpochNo
  binOpEpochNo op en1 en2 = EpochNo $ op (unEpochNo en1) (unEpochNo en2)

  -- | Add a EpochInterval (a positive change) to an EpochNo to get a new EpochNo
  addEpochInterval :: EpochNo -> EpochInterval -> EpochNo
  addEpochInterval (EpochNo n) (EpochInterval m) = EpochNo (n + fromIntegral @Word32 @Word64 m)
  ```
  Provenance is **RESOLVED**. The earlier draft quoted this correctly and cited the right
  line numbers, but pointed at a `/private/var/tmp/...` `dist-newstyle` copy and marked the
  provenance UNVERIFIED; that marker is now deleted. `cabal.project:36-38` pins
  `index-state: cardano-haskell-packages 2026-08-07T15:03:01Z`, and no `cardano-ledger`
  cabal file bounds `cardano-slotting` above `>=0.2`; CHaP pins 0.2.1.0 to
  `IntersectMBO/cardano-base` rev `a02ed49194501620f03b2f868aabd5a48ebde937`, subdir
  `cardano-slotting` (`cardano-haskell-packages/_sources/cardano-slotting/0.2.1.0/meta.toml`).
  Verified by reading that git object directly, and independently by fetching
  `https://chap.intersectmbo.org/package/cardano-slotting-0.2.1.0.tar.gz`. Version 0.2.0.0
  has the same two functions at `:135-140` with a plain `fromIntegral` — semantically
  identical — so the conclusion is robust across both. **Surviving caveat:** the version
  was identified from the CHaP source index, this machine's nix store and the CHaP tarball,
  **not** from a `cabal build` plan.
  Consumers: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:303-306`,
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:294` and `:334`,
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:443`,
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:310`.
- **Consequence if wrong**: accepts a transaction the network rejects, or the reverse, in
  the extreme-epoch cases; on a fuzzer, an immediate divergence.
- **Test vector**: function-level, driven against `computeDRepExpiry` **directly** rather
  than through the rule — the state-machine invariant in **Behaviour** rules the first row
  out end to end. `ppDRepActivity = EpochInterval 20`, `currentEpoch = 5`,
  `vsNumDormantEpochs = 100`.
  - `computeDRepExpiry = (5 + 20) - 100 = 25 - 100` in `Word64`
    `= 2^64 - 75 = 18_446_744_073_709_551_541` (2^64 = 18 446 744 073 709 551 616). Java's
    signed `long` gives `-75` instead, and every subsequent `<=`/`<` comparison flips. The
    DRep would then be effectively immortal, and `reCurrentEpoch > drepExpiry` (RUL-69)
    never holds for it.
  - Non-degenerate control: `numDormantEpochs = 10` ⇒ expiry `15`.
  - `addEpochInterval (EpochNo (2^64 - 1)) (EpochInterval 1) = EpochNo 0`.
- **Existing golden data**: NONE.

---

## L. Conway DELEG and GOVCERT

### RUL-52: Conway `RegCert`/`RegDelegCert` deposits are **exact equality** against `ppKeyDeposit`, and the field is optional — `SNothing` skips the check entirely
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — both ranges are exact and the gate `> natVersion @10` is verified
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
- **Verified**: CORRECTED by review 2026-09-07 — the mechanism is right, but the "registered under an older deposit" accept case **is** tested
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
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/LedgerSpec.hs:134-153` **is** the "registered under an older `keyDeposit`" case: it registers, changes `ppKeyDeposit` by governance, then unregisters with the *stored* amount and expects success. Note it is marked `disableInConformanceIt`, so the Agda conformance suite does not run it. The earlier "that case is NONE" is wrong. `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/DelegSpec.hs` covers the reject side at both protocol versions.

### RUL-54: `DelegateeDRepNotRegisteredDELEG` is suppressed at pv 9 exactly, and the two predefined DReps are **never** checked
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — "pool first" holds only for a single-certificate transaction, and that ordering is DERIVED from the small-steps accumulator, not observed by any test in the repository
- **Deviation**: MUST-INHERIT — the pv-9 suppression and the two never-checked predefined DReps decide acceptance
- **Applies to**: DELEG, Conway (pv 9–11) and Dijkstra
- **Behaviour**: `checkDRepRegistered` matches `DRepAlwaysAbstain -> pure ()` and
  `DRepAlwaysNoConfidence -> pure ()` before any lookup; only `DRepCredential targetDRep`
  reaches `targetDRep `Map.member` dReps`, and that is wrapped in
  `unless (hardforkConwayBootstrapPhase pv)` — off at pv 9, on from pv 10.
  `checkPoolRegistered` has **no** version gate: `targetPool `Map.member` pools` is always
  enforced. `DelegStakeVote` runs both checks, pool first, within a single certificate's
  `case` arm. That the **reported** failure list shows pool before DRep holds only when the
  certificate is the sole certificate in the transaction: small-steps prepends within a
  rule (`libs/small-steps/src/Control/State/Transition/Extended.hs:708`) and re-reverses on
  every sub-rule lift (`:721`), and CERTS self-recurses once per certificate
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:251-255`), so with more than
  one certificate the pairwise order alternates with the certificate's index. **This
  ordering is DERIVED from the accumulator, not observed** — no ImpTest in the repository
  produces two failures from one certificate.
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
    `ConwayDelegCert c (DelegStakeVote P (DRepCredential d))` **as the transaction's only
    certificate**. With other certificates present the relative order in the reported list
    depends on this certificate's index — see the Behaviour note.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/DelegSpec.hs`.

### RUL-55: `ConwayDRepIncorrectDeposit` is exact equality against `ppDRepDeposit`, and `ConwayDRepAlreadyRegistered` is checked **first** so both can fire
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — `GovCert.hs:210-219` is exact and both predicates run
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
- **Verified**: CONFIRMED by review 2026-09-07 — `GovCert.hs:234-242` is exact and `drepDepositL :: Lens' DRepState Coin` is verified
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
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — `cgceCommitteeProposals` is committee-purpose-only and read pre-GOV, so a proposal made in the same transaction does not authorise
- **Deviation**: MUST-INHERIT — accepting a cold credential that appears only in a pending proposal decides acceptance of the authorisation
- **Applies to**: GOVCERT, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `checkAndOverwriteCommitteeMemberState` runs two predicates in order.
  First, `coldCredResigned` — if `csCommitteeCreds` maps the cold credential to
  `CommitteeMemberResigned{}` the certificate fails with
  `ConwayCommitteeHasPreviouslyResigned`; a `CommitteeHotCredential{}` mapping is fine
  (re-authorisation overwrites). Second,
  `isCurrentMember || isPotentialFutureMember ?! ConwayCommitteeIsUnknown`, where
  `isPotentialFutureMember` scans `cgceCommitteeProposals`, which is **committee-purpose
  only** — it is built as `proposalsWithPurpose grCommitteeL proposals`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:386`) and passed into
  `CertsEnv` at `:413`, reaching `GovCert.hs:87`. That is behaviourally equivalent to
  "every proposal", since only `UpdateCommittee` can name a cold credential, but it is not
  literally every proposal. More importantly, the proposal set is read from `govState`
  **before** GOV runs (`Ledger.hs:385`), and CERTS precedes GOV, so an `UpdateCommittee`
  proposed in the **same transaction** does **not** authorise a hot key in that transaction
  — the proposal must already be in the state. It need not be ratified, or even ratifiable.
  Both predicates run, so a resigned non-member yields two failures. The same code path
  serves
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
  - Rejected: `k` appears only in an `UpdateCommittee` proposed by **this same
    transaction** → `ConwayCommitteeIsUnknown k`. The proposal set GOVCERT sees is the
    pre-GOV one.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovCertSpec.hs:196-209` covers the accept-via-pending-proposal case directly, not just the reject side.

---

## M. GOV

### RUL-58: `ProposalDepositIncorrect` is exact equality against `ppGovActionDeposit`, and it is checked **per proposal** inside a left fold, so a later proposal sees the earlier ones' state
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — `:522-530` and `:568-570` are exact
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
- **Verified**: CORRECTED by review 2026-09-07 — the reject side is covered by `GovSpec.hs:100-118`, just nowhere near the boundary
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
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs:146` uses `addEpochInterval curEpochNo (EpochInterval 1)` — the smallest **accepted** value. The reject side is **not** NONE: `GovSpec.hs:100-118` asserts `ExpirationEpochTooSmall`, but with `EpochNo 1` against a current epoch in the 900–1100 range, i.e. nowhere near the boundary. The gap is a reject case at exactly `currentEpoch`, not the reject side as such.

### RUL-60: `ZeroTreasuryWithdrawals` tests the **sum**, so `{a ↦ 0, b ↦ 0}` is rejected but `{a ↦ 5, b ↦ -5}` is unrepresentable
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the UNVERIFIED is settled (a negative `Coin` is not decodable) and all four vector rows are already tested
- **Deviation**: MUST-INHERIT — testing the sum rejects an all-zero withdrawal map that a per-entry test accepts
- **Applies to**: GOV, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `F.fold wdrls /= mempty ?! ZeroTreasuryWithdrawals pProcGovAction` — the
  predicate is on `fold` over the `Map AccountAddress Coin`, i.e. the **total**, compared
  to `Coin 0`. A withdrawal map that is empty, or one whose entries are all zero, both
  fold to `Coin 0` and are rejected with the same constructor. Individual amounts are
  never examined, so a single non-zero entry rescues an otherwise all-zero map.
  `Coin` wraps `Integer`, so a negative amount is representable in the Haskell type — but
  it is **not decodable from CBOR**.
  `instance FromCBOR Coin where fromCBOR = Coin . toInteger <$> Plain.decodeWord64`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:108-113`), reached from
  `TreasuryWithdrawals` through the `Map AccountAddress Coin` decoder
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:879-881`, `:941`,
  `:959`). `decodeWord64` rejects CBOR major type 1, so every entry lies in
  `[0, 2^64 - 1]` and `{a ↦ 5, b ↦ -5}` cannot reach this predicate. The earlier
  UNVERIFIED marker is settled and deleted.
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
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs:1108-1135` covers **all four** of the vector's rows — the empty map, a single zero entry, two zero entries, and the mixed zero/non-zero accept. "reject side, empty map" understated it.

### RUL-61: `MalformedProposal` is a conjunction of **twelve** `/= 0` well-formedness clauses on a `PParamsUpdate`, two of them version-gated, plus "the update is not empty"
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — there are **twelve** `/= 0` clauses (ten ungated plus two version-gated), not ten, and Dijkstra's `ppuWellFormed` differs
- **Deviation**: MUST-INHERIT — the **twelve** `/= 0` clauses (ten ungated plus two version-gated), plus the non-empty test, decide proposal acceptance. Corrected 2026-09-07: this clause said ten, counting only the ungated ones and then describing two of *those* as gated.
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

  The `and` list at `eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:936-955` has
  **thirteen** elements: ten ungated `/= 0`-shaped clauses (`:939-949` — `maxBBSize`,
  `maxTxSize`, `maxBHSize`, `maxValSize`, `collateralPercentage`,
  `committeeMaxTermLength`, `govActionLifetime`, `poolDeposit`, `govActionDeposit`,
  `drepDeposit`), two version-gated `/= 0` clauses (`:950-951` `coinsPerUTxOByte`, skipped
  at pv 9; `:953-954` `nOpt`, enforced only from pv 11), and one non-emptiness clause
  (`:952`). That is **twelve** `/= 0` clauses in total, not ten.

  Dijkstra diverges: it has its own `ppuWellFormed _pv ppu`
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:895-921`) which **ignores the
  version argument**, drops both gates, and adds `isValid (/= EpochInterval 0) ppuEMaxL`
  (`:912`). A port that reuses Conway's clause set at pv 12 accepts an `eMax = 0` proposal
  the network rejects.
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
- **Verified**: CORRECTED by review 2026-09-07 — `preceedingHardFork` does not always walk the ancestry: two overrides compare against the live `pp` version instead
- **Deviation**: MUST-INHERIT — exactly two successors are accepted, which decides acceptance of every hard-fork proposal
- **Applies to**: GOV, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `pvCanFollow (ProtVer curMajor curMinor) (ProtVer newMajor newMinor) =
  (succVersion curMajor, 0) == (Just newMajor, newMinor) || (curMajor, curMinor + 1) == (newMajor, newMinor)`.
  Two accepted successors and nothing else — not `(major+2, 0)`, not `(major+1, 1)`, not
  a repeat of the current version. `succVersion` returns `Nothing` past the maximum known
  major version, in which case only the minor-bump arm can succeed. The "previous" version
  comes from `preceedingHardFork`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:680-695`), which walks the
  proposal ancestry via `proposalsLookupId` **only** in its `otherwise` branch
  (`:691-694`). Two conditions short-circuit that walk and compare against the **live**
  `pp ^. ppProtocolVersionL` instead (`:681-690`): when the proposal's parent equals the
  current hard-fork root, and when
  `Just (pvMajor newProtVer) > succVersion (pvMajor (pp ^. ppProtocolVersionL))`. So a
  chain of hard-fork proposals in one transaction cannot skip a major version, and the
  reference version is **not** always the ancestor's.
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
- **Test vector**: split into the two branches.
  Ancestry branch: previous hard-fork proposal declares `ProtVer 10 3`, live `pp` version
  is `ProtVer 10 0`.
  - Accepted: `(11, 0)`. Accepted: `(10, 4)`.
  - Rejected: `(11, 1)` → `ProposalCantFollow prevGaid (Mismatch (ProtVer 11 1) (ProtVer 10 3))`.
  - Rejected: `(10, 5)`, `(10, 3)`.

  Live-version branch: no prior hard-fork proposal, live `pp` version `ProtVer 10 0`.
  - Rejected: `(12, 0)` → the mismatch names `ProtVer 10 0`, the **live** version, not
    `ProtVer 10 3`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs:1190-1204` and `:1205-1219` exercise both branches.

### RUL-63: `VotingOnExpiredGovAction` is `curEpoch <= gasExpiresAfter` — voting **in** the expiry epoch is still allowed
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07 — `:360-362` and `:409-418` are exact and `gasExpiresAfter` is never mutated after proposal time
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
- **Verified**: CORRECTED by review 2026-09-07 — "Accepted at pv 9/10" omits the MEMPOOL twin, which rejects the same transaction on submission
- **Deviation**: MUST-INHERIT — the pv-11 gate decides whether an unelected committee member's vote is accepted
- **Applies to**: GOV, Conway pv 11 and Dijkstra
- **Behaviour**: `when (hardforkConwayDisallowUnelectedCommitteeFromVoting $ pp ^. ppProtocolVersionL)`
  with `hardforkConwayDisallowUnelectedCommitteeFromVoting pv = pvMajor pv > natVersion @10`
  — off at pv 9 and 10, on at pv 11. It runs **before** the proposal fold and reports
  `UnelectedCommitteeVoters`. The pre-existing `checkVotersAreValid` /
  `DisallowedVoters` predicate is about which *action types* a voter role may vote on,
  and is unaffected. `VotersDoNotExist` is yet a third predicate, about whether the voter
  credential is known at all (`internVoter` failing).

  The same predicate is enforced at pv ≤ 10 by the **MEMPOOL** rule as a soft rejection:

  ```haskell
  -- eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Mempool.hs:128-140
  unless (hardforkConwayDisallowUnelectedCommitteeFromVoting protVer) $
    let addPrefix = ("Unelected committee members are not allowed to cast votes: " <>)
     in failOnNonEmpty
          (unelectedCommitteeVoters
             (ledgerState ^. lsUTxOStateL . utxosGovStateL . committeeGovStateL)
             (ledgerState ^. lsCertStateL . certVStateL . vsCommitteeStateL)
             (tx ^. bodyTxL . votingProceduresTxBodyL))
          (ConwayMempoolFailure . addPrefix . T.pack . show . NE.toList)
  ```

  with the source comment "This check can completely be removed once mainnet switches to
  protocol version 11, since the same check has been implemented in the GOV rule"
  (`:129-130`). So at pv 9 and pv 10 such a transaction is **valid inside a block but
  refused on submission**, with a `ConwayMempoolFailure` carrying Haskell `show` output
  rather than `UnelectedCommitteeVoters` (RUL-87, RUL-88).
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
  - At pv 9 and pv 10: **accepted in a block**, but **rejected by the mempool** with
    `ConwayMempoolFailure "Unelected committee members are not allowed to cast votes: [CommitteeVoter …]"`.
    The two paths disagree, and a reimplementation must reproduce both.
  - At pv 11: rejected in both paths, from GOV, as `UnelectedCommitteeVoters [CommitteeVoter h]`.
  - Control: the same voter, once the committee update is enacted, is accepted at pv 11.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/LedgerSpec.hs:288-325`, `.../Imp/GovCertSpec.hs:229-263`, `.../Imp/GovSpec.hs:748-760`.

### RUL-65: `checkBootstrapVotes` at pv 9 allows DRep votes **only** on `InfoAction`, and all other voters only on "bootstrap" actions
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the SPO vector row was wrong on both halves: `isBootstrapAction (ParameterChange{})` is unconditionally `True` and a different predicate decides the vote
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
  - An SPO voting on the same `ParameterChange` at pv 9 is **accepted** by
    `checkBootstrapVotes` unconditionally: `isBootstrapAction (ParameterChange {}) = True`
    with no inspection of the update
    (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:633-639`). Whether the vote
    survives is decided by a *different* predicate, `checkVotersAreValid` →
    `isStakePoolVotingAllowed`, which yields `VotingThreshold pvtPPSecurityGroup` iff the
    update touches a `SecurityGroup` parameter and `NoVotingAllowed` otherwise
    (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:350-355`,
    `:387-404`), reported as `DisallowedVoters`. The earlier row — "accepted iff
    `isBootstrapAction (ParameterChange …)` — which depends on the specific update" — was
    wrong on both halves. A `HardForkInitiation` is likewise always a bootstrap action.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs:1290-1297` shows the SPO and committee votes succeeding at pv 9 while the DRep vote on the same action fails — the exact discriminating shape.

### RUL-66: `InvalidGuardrailsScriptHash` is equality of two `StrictMaybe ScriptHash`, so "no constitution script and no proposal policy" is accepted and either one alone is not
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the `NewConstitution` accept row is not constructible, because that constructor has no policy field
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
  - Accepted: `HardForkInitiation SNothing (ProtVer 11 0)` while the constitution's
    guardrails hash is `SJust g` — the check is never reached because
    `HardForkInitiation` **has no policy field**. Only `ParameterChange` and
    `TreasuryWithdrawals` carry a `StrictMaybe ScriptHash`
    (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:864-903`;
    `NewConstitution` is `StrictMaybe (GovPurposeId 'ConstitutionPurpose)` plus
    `Constitution era`, `:898-902`). The earlier row, "`NewConstitution …` with any policy
    field", cannot be written.
  - With no guardrails script (`SNothing` in the constitution): `SNothing` accepted,
    `SJust g` rejected.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs`.

### RUL-67: `ProposalReturnAccountDoesNotExist` and `TreasuryWithdrawalReturnAccountsDoNotExist` are both suppressed at pv 9
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the finding's self-contradiction resolves **against** its leading claim: `certDState` is `certStateAfterCERTS`
- **Deviation**: MUST-INHERIT — the pv-9 suppression decides acceptance of a proposal whose return account is unregistered
- **Applies to**: GOV, Conway pv 10 and 11, Dijkstra
- **Behaviour**: both live inside `unless (hardforkConwayBootstrapPhase $ pp ^. ppProtocolVersionL)`.
  At pv 9 a proposal may name a return account that does not exist, and a
  `TreasuryWithdrawals` action may name unregistered withdrawal accounts. From pv 10 both
  are checked with `isAccountRegistered` against `certDState ^. accountsL`, where
  `certDState = certState ^. certDStateL` and `certState` is GOV's environment field
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:462`, `:470`). Conway's LEDGER
  binds that field to **`certStateAfterCERTS`** — the state after every certificate in this
  transaction has been applied:

  ```haskell
  -- eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:425-437
  proposalsState <- trans @(EraRule "GOV" era) $ TRC
    ( GovEnv (txIdTxBody txBody) curEpochNo pp
        (govState ^. constitutionGovStateL . constitutionGuardrailsScriptHashL)
        certStateAfterCERTS                     -- :433
        (govState ^. committeeGovStateL)
    , proposals, govSignal )
  ```

  with `certStateAfterCERTS` produced at `:410-416`. So an account registered by a
  certificate **in the same transaction does count**. Dijkstra wires it identically, with
  `certStateAfterENTITIES` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:457`)
  and `certStateAfterSubEntities` (`.../Rules/SubLedger.hs:283`). Do not conflate this with
  UTXOW, which *is* handed the pre-CERTS `certState`
  (`Conway/Rules/Ledger.hs:444-455`, RUL-86) — the two environments are deliberately
  different. Verified from the wiring, not from a test.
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
  - Accepted at pv 10 when the same transaction carries `RegCert (credential of r)`.
    Certificates and proposals are separate `TxBody` fields and are not interleaved; CERTS
    runs to completion before GOV, so there is no "before the proposal" ordering to
    arrange.
  - `TreasuryWithdrawals {r ↦ Coin 1}` follows the same pattern with
    `TreasuryWithdrawalReturnAccountsDoNotExist [r]`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/GovSpec.hs`; the same-transaction registration case is NONE.

---

## N. RATIFY

### RUL-68: Every acceptance test is `ratio >= threshold` with a **zero-threshold short circuit**, and `SNothing` means "never ratifiable"
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the zero-threshold short circuit is a redundant optimisation, not the semantic rule described, and the abstain vector row did not discriminate
- **Deviation**: MUST-INHERIT — the inclusive `>=`, `%?` returning `0` on a zero denominator, and `SNothing` meaning "never ratifiable" must all be reproduced exactly. The free half, named rather than split off: the `r == minBound` short circuit is `MECHANISM-FREE`, a pure optimisation that changes no verdict. (Relabelled 2026-09-07: the axis takes one value, and the convention is to keep the stronger label and name the free half here.)
- **Applies to**: RATIFY, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: all three bodies share one shape:
  `case threshold of SJust r -> r == minBound || acceptedRatio >= unboundRational r; SNothing -> False`.
  Inclusive accept at equality. `minBound :: UnitInterval` is `0`, and the
  `r == minBound` disjunct is an **optimisation, not a semantic rule**: the ledger's own
  comments say "Short circuit on zero threshold in order to avoid redundant computation"
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:173`, and again at `:233`).
  Because `%?` returns `0` on a zero denominator
  (`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes/NonZero.hs:150-153`) and
  `0 >= 0` holds, a zero threshold accepts with or without the disjunct — including the
  `0/0` case. An implementation that omits it is bit-for-bit conformant.
  `toRatifyVotingThreshold` maps `NoVotingAllowed -> SJust minBound`
  (so the committee automatically "accepts" `NoConfidence` and `UpdateCommittee`, on
  which it may not vote) and `NoVotingThreshold -> SNothing` (so `InfoAction` can
  **never** be ratified by anybody — it has no threshold for any body). `RATIFY` has
  `PredicateFailure = Void`: nothing here produces a failure, only acceptance or not.

  Two further facts. At pv 9 **every** DRep threshold is reset to `def = minBound`, not
  just the ones for actions DReps may not vote on:
  `| hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL) = def`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:515-520`), with the
  comment "We reset all (except InfoAction) DRep thresholds to 0 during bootstrap phase".
  And `NoVotingAllowed` is not committee-specific: SPOs get it for `NewConstitution`,
  `TreasuryWithdrawals` and non-security `ParameterChange` (`Internal.hs:387-405`).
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
  - Discriminating abstain row — committee threshold **7/10**, five members: 3 yes,
    1 abstain, 1 no ⇒ abstain is removed from the denominator (`Ratify.hs:160`,
    `Just Abstain -> (yes, tot)`), ratio `3/4 = 0.75 >= 0.7` ⇒ **accepted**. An
    implementation that leaves abstainers in the denominator gets `3/5 = 0.6 < 0.7` ⇒
    rejected. At the threshold of 3/5 used elsewhere in this vector both readings accept,
    so that shape cannot detect the error.
  - Degenerate: all five abstain ⇒ `0 %? 0 = 0`; `0 >= 3/5` is false ⇒ **not** accepted.
  - Degenerate: threshold `0/1` and all five abstain ⇒ short circuit ⇒ **accepted**.
  - `InfoAction`: committee, DRep and SPO thresholds are all `SNothing` ⇒ never ratified,
    regardless of votes.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs`.

### RUL-69: A committee member or DRep whose expiry epoch **equals** the current epoch is still counted; the exclusion test is strict `>`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — all three comparisons are confirmed, but the vector lacked its preconditions and the cited golden data is boundary-blind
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
- **Test vector**: `currentEpoch = 500`, committee threshold `1/2`,
  `ppCommitteeMinSize = 0` (so the min-size path does not interfere), two members `a`
  (expiry 500) and `b` (expiry 600), **both registered in `csCommitteeCreds` with a
  `CommitteeHotCredential` and neither resigned** — otherwise `accumVotes` drops them for a
  different reason (`Ratify.hs:154-156`). `a` votes yes, `b` votes no.
  - Correct: both count ⇒ ratio `1/2 >= 1/2` ⇒ **accepted**.
  - With `>=` as the exclusion test: `a` is dropped ⇒ ratio `0/1` ⇒ **rejected**. This is
    the discriminating row; one off-by-one in an inequality flips the epoch's outcome.
  - `currentEpoch = 501`: `a` is dropped under both readings ⇒ rejected. The divergence
    exists in exactly one epoch.
  - `isActive` cross-check: with `ppCommitteeMinSize = 2`, at epoch 500 the active size
    is 2 and the threshold applies; at epoch 501 it is 1, below the minimum, so
    `votingCommitteeThresholdInternal` returns `NoVotingThreshold` ⇒ `SNothing` ⇒ the
    committee is treated as **absent** and `committeeAccepted` is `False`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs` exercises the accumulators, but **cannot** catch a `>` → `>=` mutation. `CommitteeRatifySpec.hs:287-294` draws the current epoch from `choose (100, 1000)` and non-expired member expiries from `choose (1000, maxBound)`, so `currentEpoch == expiry` has probability about `1/901 × 2^-64`; `DRepRatifySpec.hs:112-157` uses expiry/epoch pairs `(9,10)`, `(10,5)`, `(3,5)`, all of which agree under both operators. The equality boundary is NONE.

### RUL-70: `validCommitteeTerm` is `all (<= addEpochInterval currentEpoch ppCommitteeMaxTermLength)` — inclusive, and re-checked at **enactment** time, not proposal time
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — `RatifySpec.hs:873-916` is the wrong test; it is a DRep active-voting-stake scenario that asserts nothing about `validCommitteeTerm`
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
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs:1758-1821` (`it "proposals to update the committee get delayed if the expiration exceeds the max term"`) and the `committeeMaxTermLengthSpec` block at `:1823-2023`. The previously cited `:873-916` is a **different test** — it constructs `newCommitteMembers` with `addEpochInterval curEpochNo (EpochInterval 10)` as scaffolding for a DRep active-voting-stake scenario and asserts nothing about `validCommitteeTerm`.

### RUL-71: The expiry sweep is `gasExpiresAfter < reCurrentEpoch` and runs **only on the not-ratified branch**, after the recursive call
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — everything asserted is verified, including `ensTreasury .~ Coin 0`; the `not rsDelayed` conjunct and the `ensTreasury` qualification below are **additions only**, not corrections
- **Deviation**: MUST-INHERIT — the expiry sweep decides which actions are dropped, and it runs only on the not-ratified branch
- **Applies to**: RATIFY, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: an action that *is* ratified never reaches the expiry test, so an action
  can be ratified in the very epoch after its expiry epoch would have removed it, provided
  every other condition holds — ratification wins over expiry. On the not-ratified branch
  the recursion processes the *rest* of the signal first and only then adds this action to
  `rsExpired` if `gasExpiresAfter < reCurrentEpoch`. Strict `<`, so an action whose
  `gasExpiresAfter == reCurrentEpoch` survives the epoch — matching GOV's inclusive
  `curEpoch <= gasExpiresAfter` (RUL-63).

  Two additions the original finding omitted (neither contradicts it). First, ratification
  requires **five** conjuncts, not the acceptance test alone
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:337-341`):
  `prevActionAsExpected gas ensPrevGovActionIds && validCommitteeTerm govAction ensCurPParams reCurrentEpoch && not rsDelayed && withdrawalCanWithdraw govAction ensTreasury && acceptedByEveryone env st gas`.
  `rsDelayed` is set by `& rsDelayedL .~ delayingAction govAction` on every enactment
  (`:350`), with

  ```haskell
  -- :283-290
  delayingAction NoConfidence {}        = True
  delayingAction HardForkInitiation {}  = True
  delayingAction UpdateCommittee {}     = True
  delayingAction NewConstitution {}     = True
  delayingAction TreasuryWithdrawals {} = False
  delayingAction ParameterChange {}     = False
  delayingAction InfoAction {}          = False
  ```

  Once a delaying action is enacted, **every later action in the same signal fails the
  conjunction** — and if such an action is past its expiry it is then swept into
  `rsExpired` on the way out. A delaying action can therefore cause a later action to
  expire that would otherwise have been ratified.

  Second, the empty-signal base case is
  `SSeq.Empty -> pure $ st & rsEnactStateL . ensTreasuryL .~ Coin 0` (`:360`). This is a
  bookkeeping reset, not a treasury drain: EPOCH overwrites the field immediately
  afterwards via `applyEnactedWithdrawals`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:245`). It is observable only
  if `EnactState` is serialised or hashed; treat that clause as MECHANISM-FREE otherwise.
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
- **Verified**: CONFIRMED by review 2026-09-07 — `:293-295` is exact and the cumulative decrement is verified in ENACT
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
- **Verified**: CORRECTED by review 2026-09-07 — the accumulator quote is faithful, but the two named divergence causes are both wrong and the vector was vacuous without a precondition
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

  The sharpest boundary is the version itself: `pv` in this accumulator is **not** the
  epoch's protocol version. It is `rs ^. rsEnactStateL . ensProtVerL` (`Ratify.hs:175`),
  the version in the `EnactState` being built, which ENACT overwrites on a hard fork
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:93-96`). Since
  `actionPriority HardForkInitiation = 3` is lower than `ParameterChange = 4`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:534-544`), a hard
  fork out of pv 9 enacted **earlier in the same signal** flips the SPO non-voter default
  for every action processed after it, within one epoch boundary (RUL-110).
- **Naive-implementation trap**: computing the denominator as `Σ stake − Σ abstain` from
  one traversal. That is arithmetically the same *only if* `totalActiveStake` equals the
  sum of `individualTotalPoolStake`. The two come from different computations:
  `pdTotalActiveStake` is `sumAllActiveStake` over every active-stake credential
  (`libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:423-425`, `:486`;
  `libs/cardano-ledger-core/src/Cardano/Ledger/State/Stake.hs:157-159`), while each
  `individualTotalPoolStake` is `sumCredentialsCompactActiveStake activeStake spsDelegators`
  over one pool's delegator set (`SnapShots.hs:237`). They agree only if the delegator sets
  partition the active stake. Two causes named in an earlier draft are **retracted**:
  "rounding in the compact representation" is wrong — both are exact `Word64` sums; and
  "a pool present with zero stake" is wrong — such a pool contributes 0 to both
  accumulators and is in any case dropped by `guard (spssNumDelegators spss > 0)`
  (`SnapShots.hs:475`).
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
- **Test vector**: three pools with stake 40, 30, 30 (total 100), action `ParameterChange`
  **whose update modifies a `SecurityGroup` parameter**, with `pvtPPSecurityGroup = 1/2`.
  Without that precondition `votingStakePoolThreshold` returns
  `NoVotingAllowed → SJust minBound` and the SPO body accepts unconditionally, making all
  three rows vacuous.
  - pv 10, A yes (40), B no (30), C does not vote and has no default: ratio
    `40 / (100 − 0) = 2/5`; `2/5 >= 1/2` false ⇒ the SPO body does not accept.
  - pv 9, same votes: C's non-vote counts as abstain ⇒ ratio `40 / (100 − 30) = 4/7 ≈ 0.571`;
    `4/7 >= 1/2` true ⇒ the SPO body accepts. Same votes, opposite outcome across pv 9/10.
  - `HardForkInitiation` with the same votes at pv 9: C's non-vote counts as **no** (it
    stays in the denominator) ⇒ `40/100` ⇒ does not accept.
  - Degenerate: every pool abstains ⇒ denominator `0` ⇒ `%?` yields `0` ⇒ does not accept
    unless the threshold is `minBound`.
  - Read "the SPO body accepts" rather than "ratified" throughout: ratification needs all
    five conjuncts of RUL-71 plus the committee and DRep bodies.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs`.

### RUL-74: The DRep denominator excludes both abstain kinds, and `DRepAlwaysNoConfidence` contributes **yes** on a `NoConfidence` action and **no** on every other
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the accumulator is exact and the arithmetic right, but no vector row discriminated the stated trap at threshold `1/2`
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
  action `ParameterChange`, current epoch 500. At the threshold `1/2` used in an earlier
  draft **none** of the rows discriminated; each row below names the threshold that makes
  it discriminate.
  - **Expired-DRep row, threshold 7/10.** `d₁` votes yes, `d₂` is expired
    (`drepExpiry = 499`): correct ratio `50/50 = 1 >= 0.7` ⇒ accepted. An implementation
    that leaves expired DReps in the denominator as implicit "no" gets
    `50/80 = 0.625 < 0.7` ⇒ rejected. At `1/2` both readings accept.
  - **Unregistered-DRep row, threshold 1/4.** `d₁` votes **no**, `d₂` votes yes but is
    absent from `reDRepState`: correct ratio `0/50 = 0 < 0.25` ⇒ not accepted. An
    implementation that counts the unregistered yes vote gets `30/80 = 0.375 >= 0.25` ⇒
    accepted. At `1/2` both readings reject.
  - **`DRepAlwaysNoConfidence` row** — the headline claim of this finding. Distribution
    `{DRepCredential d₁ ↦ 50, DRepAlwaysNoConfidence ↦ 50}`, `d₁` votes yes, threshold
    6/10: on `ParameterChange` the ratio is `50/100 = 0.5 < 0.6` ⇒ not accepted; on
    `NoConfidence` it is `100/100 = 1 >= 0.6` ⇒ accepted. Same distribution, same votes,
    opposite outcome by action type.
  - `DRepAlwaysAbstain`'s 20 is never in the denominator in any row above.
  - Degenerate: only `DRepAlwaysAbstain` in the distribution ⇒ `0 %? 0 = 0` ⇒ not accepted
    unless the threshold is `minBound`.
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/RatifySpec.hs`.

---

## O. Dijkstra — sub-transactions and the new predicates

### RUL-75: `legacyMode` is set by the **languages used**, not by a protocol version — but only by the languages the **top-level transaction needs**, not by anything anywhere in the batch
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: REFUTED by review 2026-09-07 — `legacyMode` is derived from the **top-level transaction's needed scripts only**; a sub-transaction's languages land in `dsastPlutusLanguagesUsed`, which no consumer of legacy mode ever reads
- **Deviation**: MUST-INHERIT — `legacyMode` selects which withdrawal and conservation rules apply to the whole batch. Corrected 2026-09-07: the *selection* is batch-wide, but the *derivation* is not, and this clause used to run the two together. `languagesUsed` comes from `getScriptsNeeded utxo txBody` — the **top-level body only** — resolved against batch-wide `scriptsProvided`; sub-transaction languages land in `dsastPlutusLanguagesUsed`, which no consumer of legacy mode reads. That is the refutation recorded in the body above.
- **Applies to**: UTXO and ENTITIES, Dijkstra (pv 12)
- **Behaviour**: **REFUTED as previously written.**
  `dsattPlutusLegacyMode = not $ Set.null $ Set.filter (<= PlutusV3) languagesUsed`, where
  `languagesUsed` is the set of languages of the Plutus scripts **needed by the top-level
  transaction** (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:123`, `:146-147`),
  resolved against the scripts **provided by the whole batch** (`:124`, recursive). A
  sub-transaction's own needed scripts are recorded in `dsastPlutusLanguagesUsed`
  (`:198-199`) and **never influence legacy mode**. A batch whose top-level transaction
  needs no Plutus script is **not** in legacy mode, however many PlutusV3 scripts its
  sub-transactions run. A script *provided* by a sub-transaction but *needed* by the
  top-level transaction does count.

  Three links break the earlier claim that `languagesUsed` "spans the top-level
  transaction **and every sub-transaction**":

  1. `resolveNeededPlutusScriptsWithPurpose` enumerates *needed*, not *provided* —
     `neededPlutusScriptsWithPurpose = [ (sp, s) | (sp, sh) <- unAlonzoScriptsNeeded scriptsNeeded, Just s <- [lookupPlutusScriptRunnable sh] ]`
     (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:446-450`). The batch-wide
     `scriptsProvided` only supplies the *bodies*; the *set* is fixed by `scriptsNeeded`.
  2. `getScriptsNeeded` does not recurse —
     `getDijkstraScriptsNeeded utxo txb = getConwayScriptsNeeded utxo txb <> guardingScriptsNeeded`
     (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:190-197`), both terms reading
     the *same* body. Bounded search:
     `grep -n "subTransactions" eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs` → no
     matches. Contrast `getDijkstraScriptsProvided` (`Dijkstra/UTxO.hs:174-185`), which *is*
     recursive — and the in-source comment at `Dijkstra.hs:127-128` scopes that recursion to
     the **cache**.
  3. Sub-transaction languages land in a different field that no consumer of legacy mode
     reads. Complete consumer set (`grep -rn "dsattPlutusLegacyMode\|plutusLegacyModeStAnnTxG\|dsastPlutusLanguagesUsed"`
     over `eras/` and `libs/`): set at `Dijkstra.hs:153`; read at `Dijkstra/UTxO.hs:267`;
     consumed at `Dijkstra/Rules/Utxo.hs:416` and `Dijkstra/Rules/Entities.hs:277`.
     `dsastPlutusLanguagesUsed` is never folded in — outside the conformance
     `deepseq`/`toExpr` plumbing it has no reader.

  It remains true that legacy mode is read by both `dijkstraUtxoTransition` (for the
  second, per-transaction value-conservation check — RUL-77) and
  `dijkstraEntitiesTransition` (for the exact-drain-vs-`<=` withdrawal choice — RUL-78),
  and that it is computed once when the annotated transaction is built.

  **Reachability of the non-legacy branch.** The earlier claim that
  `eraMaxLanguage @DijkstraEra = PlutusV3` (`UTX-67`) makes every Plutus batch legacy is
  too strong. `eraMaxLanguage` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:469`)
  is consulted by no decoder and no predicate. A PlutusV4 script cannot appear in a witness
  set (there is no key 8,
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:649`) but it **can** appear as a
  reference script (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:742`;
  `Dijkstra/Scripts.hs:476` returns `DijkstraPlutusV4` where Conway calls
  `eraUnsupportedLanguage`). So the non-legacy branch is reachable for a batch needing only
  a PlutusV4 reference script, not merely for script-free batches.
- **Naive-implementation trap**: keying legacy mode off the protocol version. Note that the
  earlier text also named "keying legacy mode off … the top-level transaction alone" as a
  trap — that is **exactly what the ledger does**, and is the correct behaviour. The real
  trap is the opposite: folding sub-transaction languages into the set.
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
  - **Discriminating row:** top-level needs no script, sub-transaction needs a PlutusV3
    script ⇒ legacy mode **off**. The earlier vector said "on" — it was backwards.
  - Top-level needs a PlutusV3 script ⇒ legacy mode **on**, whatever the sub-transactions
    do.
  - Top-level needs a script whose body is supplied as a reference script reachable only
    through a sub-transaction's outputs ⇒ legacy mode **on** (`scriptsProvided` is
    batch-wide).
  - No Plutus anywhere ⇒ legacy mode **off**.
  - A batch needing only a PlutusV4 **reference** script ⇒ legacy mode **off**, and this is
    constructible.
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs` (`ValueNotConservedInLegacyMode` exercises the legacy path); the top-level-needs-nothing / sub-transaction-needs-PlutusV3 case, which is the discriminating one, is NONE.

### RUL-76: Dijkstra checks inputs against the UTxO **twice** — `allInputs` against the original UTxO and spending `inputs` against the current one
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — both citations are exact and the collateral asymmetry between the two levels is verified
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
- **Verified**: CONFIRMED by review 2026-09-07 — both citations are exact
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
- **Verified**: CONFIRMED by review 2026-09-07 — `Entities.hs:336-354` is exact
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
- **Verified**: CONFIRMED by review 2026-09-07 — `:273-294` is exact to the line and all the arithmetic checks out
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

### RUL-80: `AccountBalanceInterval` is, within a bounded search of `libs/` and `eras/` outside test code, the only place in the ledger with an **explicitly named** inclusive lower bound and exclusive upper bound
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — all four citations are exact and the trailing UNVERIFIED is settled; the "only place in the ledger" superlative survives only within a bounded search, now stated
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
  `ValidityInterval` (RUL-07). Scope of the "only place in the ledger" claim:
  `grep -rn --include='*.hs' 'Inclusive|Exclusive' libs/ eras/`, excluding `testlib/` and
  `test/`, finds the `newtype Inclusive` / `newtype Exclusive` definitions at
  `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:817` and `:820` and no
  consumers other than `AccountBalanceInterval` and its conformance translation. The
  superlative holds within that scope and is not asserted unconditionally.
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
- **Existing golden data**: `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/EntitiesSpec.hs:287-309` asserts all four boundary shapes, including the pair previously flagged as UNVERIFIED: `bal == hi - 1` accepted (`:305`) and `bal == hi` rejected (`:306`). That marker is settled and deleted. `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Examples.hs` is a CBOR golden only.

### RUL-81: Dijkstra's reference-script size bound is **batch-wide** — the top-level transaction plus every sub-transaction, each measured non-distinctly
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — "still the hardcoded 204 800" is false for Dijkstra, where `maxRefScriptSizePerTx` is a real, governance-updatable protocol parameter
- **Deviation**: MUST-INHERIT — the batch-wide, non-distinct size decides acceptance against the reference-script cap
- **Applies to**: LEDGER, Dijkstra (pv 12)
- **Behaviour**: `batchNonDistinctRefScriptsSize utxo tx = txNonDistinctRefScriptsSize utxo tx + Σ over subTransactions`,
  compared `<= ppMaxRefScriptSizePerTxG`. In Dijkstra that is **not** the hardcoded
  204 800 — it is a real, governance-updatable protocol parameter:
  `ppMaxRefScriptSizePerTxG = ppLensHKD . hkdMaxRefScriptSizePerTxL`
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:940`), backed by the field
  `dppMaxRefScriptSizePerTx :: !(THKD ('PPGroups 'NetworkGroup 'SecurityGroup) f Word32)`
  (`:195`), with a `PParamsUpdate` field (`:339`), update application (`:295`), CBOR
  (`:436`), the JSON key `"maxRefScriptSizePerTx"` (`:364`, `:384`) and a `PParam` registry
  entry (`:645`). Conway's `L.to . const $ 200 * 1024`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:982`) does not carry to Dijkstra.
  The 204 800 in the test vector below is the Conway-inherited *default*, not a constant.
  Because each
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
- **Test vector**: all figures assume `maxRefScriptSizePerTx = 204_800`; in Dijkstra this
  is a protocol parameter and governance can change it.
  - Accepted: top-level references a 102 400-byte script, one sub-transaction references a
    second 102 400-byte script ⇒ total 204 800 (largest accepted).
  - Rejected (**smallest rejected**): top-level references a 102 400-byte script, one
    sub-transaction references a 102 401-byte script ⇒ total 204 801 →
    `DijkstraTxRefScriptsSizeTooBig (Mismatch 204801 204800)`. The earlier 204 802 row sits
    two above the bound and cannot detect an off-by-one.
  - Rejected (double-count): both the top-level transaction **and** a sub-transaction
    reference the *same* 102 401-byte entry ⇒ total 204 802, even though only 102 401
    distinct bytes exist.
  - Conway control: the same top-level transaction alone measures 102 401 and is accepted.
- **Existing golden data**: NONE — no test in the repository mentions `DijkstraTxRefScriptsSizeTooBig`.

### RUL-82: SUBUTXO repeats a **subset** of the top-level checks per sub-transaction, and the omissions are as load-bearing as the inclusions
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the omission list was incomplete and "every omitted check maps to `error`" is false, `SubMaxTxSizeUTxO` being a live but unreachable mapping
- **Deviation**: MUST-INHERIT — which top-level checks SUBUTXO omits decides what a sub-transaction may get away with
- **Applies to**: SUBUTXO, Dijkstra (pv 12)
- **Behaviour**: each sub-transaction is checked for validity interval, forecast,
  `OutputTooBigUTxO`, empty input set, both bad-input checks, boot-address attributes,
  `BabbageOutputTooSmallUTxO`, output network and body network. It is **not** checked for
  fee, value conservation (either constructor), execution units, any collateral predicate,
  `PtrPresentInCollateralReturn`, `WithdrawalsExceedAccountBalance` or
  `BabbageNonDisjointRefInputs` — fourteen `error "Impossible"` arms at
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:310-333`.
  `WrongNetworkWithdrawal` moves to SUBENTITIES. Transaction size is the **exception** to
  "every omitted check maps to `error`": `MaxTxSizeUTxO m -> SubMaxTxSizeUTxO m` (`:313`)
  is a live mapping, but SUBUTXO never calls `validateMaxTxSizeUTxO`, so
  `SubMaxTxSizeUTxO` is dead code that nonetheless has a constructor (`:79`) and CBOR tag 2
  (`:277`, `:297`).

  One further asymmetry: SUBUTXO's empty-input check is **non-static**
  (`runTest $ Shelley.validateInputSetEmptyUTxO txBody`, `:243`) where the top-level one is
  static (`runTestOnSignal`,
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:383`), and SUBUTXO's
  `BabbageOutputTooSmallUTxO` is **static** (`runTestOnSignal`, `:252`) where the top-level
  one is not (`runTest`, `Rules/Utxo.hs:427`). The same two predicates have opposite
  staticness at the two levels. On `Phase2Invalid` at the **top level**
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
  `:233-265` is the transition body and is the authoritative inclusion list; `:307-333` is
  `dijkstraUtxoToDijkstraSubUtxoPredFailure` — **fourteen** `error "Impossible: … for
  SUBUTXO"` arms and eleven live mappings, one of which, `SubMaxTxSizeUTxO`, is
  unreachable.
- **Consequence if wrong**: rejects a batch the network accepts, or applies state a
  phase-2-invalid batch must not apply.
- **Test vector**: preconditions `ppCoinsPerUTxOByte = 4_310` and an ada-only enterprise
  output whose decode span is 39 bytes, so `(160 + 39) × 4310 = 857_690` (RUL-25). Batch
  with one sub-transaction `S` producing one output of `Coin 857_690` and consuming an
  input of `Coin 857_690`, and a top-level transaction paying the whole batch's fee.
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

### RUL-83: Predicates almost never short-circuit, so a transaction on one boundary is routinely rejected for a *second*, unexpected reason — with three exceptions that suppress whole blocks of checks
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — "No predicate short-circuits" is false (three exceptions suppress whole blocks of checks) and two co-firing bullets were mis-stated; every ordering claim here is DERIVED from `runClause`, and no test in the repository exercises it
- **Deviation**: CLIENT-CONTRACT — nothing about consensus forces this ordering; the obligation is that `ApplyTxError` is CBOR-serialised to node-to-client clients and compared by conformance harnesses. MUST-INHERIT overstates it.
- **Applies to**: every rule, all eras
- **Behaviour**: `runClause (Predicate cond orElse val)` records the failure and returns a
  dummy value (`libs/small-steps/src/Control/State/Transition/Extended.hs:703-708`), and
  `runClause (SubTrans …)` accumulates the sub-rule's failures and **continues with the
  state the failing sub-rule returned** (`:713-723`). So a CERTS, GOVCERT or GOV failure
  does not abort the transaction, and UTXOW still runs in full (`UTX-01`). Consequently a
  boundary probe almost never yields a single-element failure list, and the *first* failure
  in the list is frequently not the one the test was aiming at.

  There are **three exceptions**, and they matter. `IfFailureFree` (`:699-702`), reached
  through `whenFailureFree` / `whenFailureFreeDefault` (`:479-487`), branches on whether any
  failure has already accumulated — and the `Failing` flag is **inherited from every
  ancestor rule**, not just the current one (`:689-695` and `:713-715`, where
  `runClause (SubTrans …)` passes `isFailingNow` into `goSTS`; `applySTSOpts` seeds it with
  `NotFailing` at `:583-590`). Consequences:

  1. Any earlier LEDGER or UTXO failure suppresses **all Plutus evaluation**, and therefore
     `ValidationTagMismatch`, because UTXOS runs last
     (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:586-588`) and its script
     step is
     `when2Phase $ whenFailureFree $ mapM_ (action . evalPlutusScripts) scriptsWithContext`
     (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:180-182`; Babbage
     `Rules/Utxos.hs:145-146` and `:208-209`; Conway inherits Babbage's).
  2. A Conway or Dijkstra **mempool** submission whose inputs are all spent produces exactly
     one failure and never enters LEDGER at all
     (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Mempool.hs:121-126`;
     `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Mempool.hs:202-207`; RUL-87).
  3. `ValidationPolicy = ValidateNone` skips **every** predicate, not only the static ones
     (`:705`).

  The accumulator is built in reverse execution order *within one rule*, and each
  `SubTrans` hop re-reverses (`:721` prepends each sub-failure individually). So "newest
  first" is only true at depth 0; at depth two or more, with a self-recursive rule such as
  CERTS, the reported order is neither execution order nor its reverse, and must be derived
  per shape (`UTX-02`). **Every ordering claim in this finding is DERIVED from `runClause`,
  not observed: no ImpTest in the repository asserts a two-failure list from a single
  certificate.** Concretely, these co-fire:
  - a nonexistent input ⇒ `BadInputsUTxO` **and** `ValueNotConservedUTxO` (the input
    contributes nothing to `consumed`) — but **not** for a nonexistent *collateral* input
    from Alonzo on, which `validateBadInputsUTxO` covers
    (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:549`) yet which contributes
    nothing to `consumed`;
  - a fee one lovelace short ⇒ `FeeTooSmallUTxO` **and** `ValueNotConservedUTxO`, unless
    the outputs were adjusted to match;
  - an output below the minimum ⇒ `OutputTooSmallUTxO`. The reading "and, if the shortfall
    was taken from the fee, `FeeTooSmallUTxO`" is **wrong** — taking value *from* an output
    and giving it to the fee **raises** the fee and cannot trigger `FeeTooSmallUTxO`. To get
    the pair, reduce the output and leave the fee unchanged, so conservation breaks instead;
  - a collateral input missing from the UTxO ⇒ `BadInputsUTxO`, `NoCollateralInputs`
    **and** `InsufficientCollateral` (RUL-34), **provided the transaction carries
    redeemers** — the whole collateral block is gated on a non-empty redeemer map
    (`Alonzo/Rules/Utxo.hs:313`, RUL-29);
  - a `RegDRepTxCert` with a wrong deposit ⇒ `ConwayDRepIncorrectDeposit` **and**
    `ValueNotConservedUTxO`. This pair is reachable: the GOVCERT failure does not abort,
    because `runClause (SubTrans …)` accumulates and continues, so UTXOW and UTXO still run
    and `conwayDRepDepositsTxCerts` still charges `ppDRepDeposit` regardless of what the
    certificate declared (RUL-21).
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
  failures for three defects, because the empty input set also breaks conservation. This
  list is verified against Shelley's `utxoInductive` execution order —
  `validateTimeToLive` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:374`),
  `validateInputSetEmptyUTxO` (`:377`), `validateFeeTooSmallUTxO` (`:380`),
  `validateBadInputsUTxO` (`:383`, which produces nothing for an empty input set),
  `validateValueNotConservedUTxO` (`:394`) — reversed by the accumulator.
  Contrast the single-defect probe: fee one lovelace short **with outputs reduced by one
  lovelace to keep the balance** yields exactly `[FeeTooSmallUTxO]`. Every boundary test
  vector in this file assumes the value equation has been re-balanced; if it has not, add
  `ValueNotConservedUTxO` to the expected set.
- **Existing golden data**: `eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:322-327` and `:379-405` (two-failure assertions). The ranges `:322-326` and `:379-403` cited in earlier drafts both truncate before the closing bracket of the assertion list.

### RUL-84: A phase-2-invalid transaction skips **certificates, withdrawals, GOV, the treasury check, the reference-script check and the donation** — so a boundary violation in any of those is not reachable
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the parenthetical "(except RUL-01 pre-Conway)" is wrong for Alonzo and Babbage and vacuous before them
- **Deviation**: MUST-INHERIT — the rules skipped for a phase-2-invalid transaction decide what such a transaction may contain
- **Applies to**: LEDGER, Alonzo (pv 5) → Dijkstra (pv 12)
- **Behaviour**: Conway's LEDGER wraps CERTS, GOV, `validateTreasuryValue`,
  `validateRefScriptSize` and `validateWithdrawalsDelegated` in
  `if tx ^. isPhase2ValidTxL == Phase2Valid`, and `updateTreasuryDonation` is a
  no-op on `Phase2Invalid`. Dijkstra does the same around ENTITIES and GOV. From Alonzo
  on, the certificate rule and the withdrawal check are likewise skipped (`UTX-28`,
  `UTX-66`). So *every* boundary in sections A, K, L and M is **unreachable** for a
  transaction whose `IsValid` flag is `False` — the transaction is accepted into the block,
  only the collateral is taken, and the offending certificate has no effect. UTXOW and UTXO
  still run in full.

  The exception noted in earlier drafts — "(except RUL-01 pre-Conway)" — is **wrong for
  Alonzo and Babbage and vacuous before them**. Shelley, Allegra and Mary have no `IsValid`
  flag at all, so nothing is skipped there; from **Alonzo** the withdrawal check of RUL-01
  **is** skipped, because `Alonzo/Rules/Ledger.hs:122-133` wraps both
  `testIncompleteAndMissingWithdrawals` and the DELEGS call in
  `if tx ^. isPhase2ValidTxL == Phase2Valid`, and Babbage reuses that transition verbatim
  (the instance is constrained `AtMostEra "Babbage" era`, `Alonzo/Rules/Ledger.hs:155`).

  Dijkstra differs in shape: SUBLEDGERS runs **outside** the phase-2 guard
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:401-414`), receiving
  `isPhase2ValidTxL` in its environment and applying it internally — SUBLEDGER guards its
  own treasury/SUBENTITIES/SUBGOV block at `.../Rules/SubLedger.hs:261`, and SUBUTXO guards
  only the UTxO update at `.../Rules/SubUtxo.hs:258-265`.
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
- **Existing golden data**: `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxosSpec.hs` exercises phase-2-invalid transactions (`submitPhase2Invalid_` at `:477`, `:485`, `:518`), and `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/BbodySpec.hs:195-238` is the closest structural coverage. **No test asserts that a phase-2-invalid transaction's certificates, withdrawals, proposals or treasury declaration go unvalidated** — the whole point of this finding is uncovered.

### RUL-85: `runTestOnSignal` checks are **skipped on mempool re-application**, so a boundary probe replayed from a block can pass a check that a freshly-submitted transaction fails
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — the Dijkstra sentence is wrong on both constructors it names, the static set omitted Plutus evaluation, and the deviation label contradicted the vector
- **Deviation**: CLIENT-CONTRACT — the block verdict is fixed either way, but the mempool verdict and the reported `ApplyTxError` are not, and both are observable to clients over node-to-client; MECHANISM-FREE would contradict this finding's own test vector and its "a conformance harness will see it" trap paragraph
- **Applies to**: every rule, Alonzo → Dijkstra
- **Behaviour**: `runTestOnSignal` marks a predicate "static" — a function of the
  transaction alone, not of the ledger state — and the `ValidationPolicy` used for
  mempool *re*-application skips those (`UTX-05`). In Alonzo/Babbage/Conway UTXO the
  static set is: `InputSetEmptyUTxO`, `OutputBootAddrAttrsTooBig`, all three network
  checks, `MaxTxSizeUTxO`. Native-script validation is static in Alonzo and
  **non**-static from Babbage (`UTX-61`).

  Plutus evaluation is itself static — `when2Phase = labeled $ lblStatic NE.:| [lbl2Phase]`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:417-418`) — so
  `ValidationTagMismatch` and all script execution are skipped on mempool re-application.
  That is by far the largest member of the static set (RUL-98).

  Dijkstra's static sets **differ between levels**, and neither matches the earlier
  sentence about `PtrPresentInCollateralReturn` and `BabbageOutputTooSmallUTxO` being added
  "in SUBUTXO". Top-level UTXO adds `PtrPresentInCollateralReturn`
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:445`, via
  `failOnJustStatic`) and drops `WrongNetworkWithdrawal`, which moves to ENTITIES and is
  **non-static** there (`.../Rules/Entities.hs:284`, `runTest`). SUBUTXO adds
  `BabbageOutputTooSmallUTxO` as static (`runTestOnSignal`, `.../Rules/SubUtxo.hs:252`) — a
  predicate that is **non**-static at top level (`runTest`, `Rules/Utxo.hs:427`) — never
  runs `PtrPresentInCollateralReturn` at all (`SubUtxo.hs:331` is `error "Impossible"`), and
  makes `InputSetEmptyUTxO` **non**-static (`runTest`, `:243`) where the top level makes it
  static (`Rules/Utxo.hs:383`) (`UTX-62`). Every boundary in this file for a static
  predicate is therefore only observable on first application.
- **Naive-implementation trap**: running every predicate in every mode. That is *safe*
  for consensus (a block's transactions were all first-applied somewhere) but produces
  different mempool behaviour and different `ApplyTxError` on re-application, which a
  conformance harness will see.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:542, 565, 570, 573, 576, 579`
  (the `runTestOnSignal` call sites);
  `libs/small-steps/src/Control/State/Transition/Extended.hs` (`ValidationPolicy`);
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:250-256`;
  `libs/cardano-ledger-core/src/Cardano/Ledger/Rules/ValidationMode.hs:103-104`
  (`runTestOnSignal = validateTransLabeled injectFailure $ lblStatic NE.:| []`) and
  `:106-109` (`failOnJustStatic`);
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs:313-323` for the actual
  re-application policy, `ValidateSuchThat (notElem lblStatic)` at `:318`;
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:97-108`, which applies that policy only
  when the validated slot equals the ledger slot. Also
  `libs/small-steps/src/Control/State/Transition/Extended.hs:705`: `ValidateNone` skips
  **every** predicate, not only static ones.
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
- **Verified**: CORRECTED by review 2026-09-07 — "via DELEGS" mis-describes the mechanism (the choice of variable achieves it, not the ordering) and the vector does not apply to Dijkstra
- **Deviation**: MUST-INHERIT — the pre-CERTS `CertState` is the state refund and witness computations read, and it decides acceptance
- **Applies to**: LEDGER, all eras; the comment is explicit in Conway
- **Behaviour**: Conway's LEDGER runs CERTS first, producing `certStateAfterCERTS`, but
  then calls UTXOW with `Shelley.UtxoEnv slot pp certState` — the **unmodified**
  `certState` — precisely so that `validateValueNotConservedUTxO` can still find the
  deposit of a credential that CERTS just deregistered, and so
  `validateNeededWitnesses` can still resolve its key hash. Shelley through Babbage run
  DELEGS **first** but still hand UTXOW the original `certState` binding taken from the
  judgment context — `Shelley/Rules/Ledger.hs:339-353` (DELEGS at `:339-345` with the
  drained state, UTXOW at `:347-353` with `UtxoEnv slot pp certState`) and
  `Alonzo/Rules/Ledger.hs:122-141` (`Shelley.UtxoEnv @era slot pp certState` at `:138`).
  The ordering is not what achieves it; the choice of variable is. Conway states the intent
  explicitly in a comment at `Conway/Rules/Ledger.hs:447-451`.

  Dijkstra passes **three** things: the post-sub-ledger `PState`, the original `CertState`,
  and the original UTxO —

  ```haskell
  -- eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:471-482
  utxoStateFinal <- trans @(EraRule "UTXOW" era) $ TRC
    ( UtxoEnv slot pp (certStateAfterSubLedgers ^. certPStateL) (lsCertState ledgerState) originalUtxo
    , utxoStateBeforeUtxow, stAnnTx )
  ```

  Sharpens `UTX-60`.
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
- **Test vector**: Shelley through Conway only. It does **not** apply to Dijkstra, where
  `dijkstraConsumed pp = getConsumedValue pp (const Nothing)`
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:76`) makes the deposit-refund
  term identically zero (RUL-77) and refunds come from the certificates instead; for
  Dijkstra, restate the vector on the witness-resolution half — a transaction that
  deregisters a stake credential and relies on `validateNeededWitnesses` resolving that
  credential's key hash. `ppKeyDeposit = 2_000_000`; credential `c` registered in an earlier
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

## Q. Gaps closed by the 2026-09-07 review

Findings that should have existed in the first pass and did not. Every one is cited and
would change what a reimplementer builds. Their ids follow the review's own ordering, so
`RUL-87` is gap 1 and `RUL-94` is gap 8.

### RUL-87: The whole MEMPOOL rule sits **above** LEDGER and rejects an all-spent transaction before LEDGER ever runs
- **Severity**: CONSENSUS-CRITICAL for the mempool contract (INTEROP for blocks)
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 1) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: MUST-INHERIT — a node that omits MEMPOOL accepts submissions the network refuses, and reports a different failure for the ones it does refuse
- **Applies to**: MEMPOOL, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: Conway and Dijkstra have a rule *above* LEDGER, used by
  `internalApplyTxWithValidation = defaultApplyTxWithValidation @"MEMPOOL"`
  (`eras/conway/impl/src/Cardano/Ledger/Conway.hs:57`,
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:86`). The boundary is
  `notAllSpent = any (`Map.member` utxo) inputs`, and
  `notAllSpent ?! ConwayMempoolFailure "All inputs are spent. Transaction has probably already been included"`.
  Note `any` over an **empty** input set is `False`, so a zero-input transaction submitted
  to the mempool yields **only** that failure — `whenFailureFreeDefault ledgerState` means
  LEDGER never runs, so `InputSetEmptyUTxO` (RUL-10) is never produced on this path.
  Dijkstra's payload-free `AllInputsAreSpent` replaces the Conway string.
- **Naive-implementation trap**: implementing submission as "run LEDGER and report its
  failures". A resubmitted, already-included transaction then yields the LEDGER failure set
  instead of the single mempool failure, and a zero-input submission yields
  `InputSetEmptyUTxO` where the node yields the all-spent message.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Mempool.hs:118-123` and
  `:126` (`whenFailureFreeDefault ledgerState`);
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Mempool.hs:202-207` and `:203`
  (`AllInputsAreSpent`).
- **Consequence if wrong**: same block verdict, different submission verdict and a
  different `ApplyTxError` — visible to every wallet over node-to-client.
- **Test vector**: UTxO contains entry `i`.
  - Accepted on submission: a transaction spending `i`.
  - Rejected on submission: the same transaction resubmitted after `i` is spent ⇒ exactly
    one failure, `ConwayMempoolFailure "All inputs are spent. Transaction has probably
    already been included"` (Conway) or `AllInputsAreSpent` (Dijkstra), and **no** LEDGER
    failures at all.
  - Rejected on submission: a transaction with `inputs = {}` ⇒ the same single failure, not
    `InputSetEmptyUTxO`.
  - Block application: the same all-spent transaction inside a block is rejected by
    `BadInputsUTxO`, not by MEMPOOL.
- **Existing golden data**: not analysed in this pass; the review did not open the MEMPOOL
  test files.

### RUL-88: Conway's mempool failure payload is Haskell `show` output — the only place a derived `Show` instance reaches the wire
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 2) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: CLIENT-CONTRACT — the bytes are client-visible and byte-matching them means reproducing GHC's `Show`, but no consensus verdict depends on them
- **Applies to**: MEMPOOL, Conway (pv 9–10) — the producing check is removed at pv 11
- **Behaviour**: `ConwayMempoolFailure . addPrefix . T.pack . show . NE.toList` builds the
  failure text from the derived `Show` instance of `[Voter]`, prefixed with
  `"Unelected committee members are not allowed to cast votes: "`. Every other failure in
  the ledger carries structured CBOR; this one carries a Haskell rendering. Byte-matching an
  `ApplyTxError` here means reproducing GHC's `Show` for `[Voter]` exactly — bracket
  placement, constructor names, `KeyHash "…"` quoting and all.
- **Naive-implementation trap**: emitting a structured payload, or a differently-formatted
  string. The verdict agrees; every byte-comparing conformance assertion fails.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Mempool.hs:133-140`, with
  the gate `unless (hardforkConwayDisallowUnelectedCommitteeFromVoting protVer)` at `:128`
  and the source comment at `:129-130`.
- **Consequence if wrong**: same verdict, different reported reason.
- **Test vector**: at pv 9 or pv 10, one unelected committee hot credential `h` voting.
  - Rejected on submission with the text
    `"Unelected committee members are not allowed to cast votes: [CommitteeVoter (KeyHashObj (KeyHash \"…\"))]"`
    — the list brackets and the nested constructor spellings are part of the contract.
  - At pv 11 the mempool check does not run; GOV rejects with the structured
    `UnelectedCommitteeVoters [CommitteeVoter h]` instead (RUL-64).
- **Existing golden data**: not analysed in this pass.

### RUL-89: PPUP's `PPUpdateWrongEpoch` uses **2 ×** `stabilityWindow`, and then an *exact* epoch equality
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 3) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: MUST-INHERIT — the `2 ×` factor and the strict `<` decide acceptance of every protocol-parameter update
- **Applies to**: PPUP, Shelley (pv 2) → Babbage (pv 8)
- **Behaviour**: `pointOfNoReturn = firstSlotNextEpoch *- Duration (2 * stabilityWindow)` —
  **twice** the window, not the 1× of RUL-44's MIR deadline. The consumer applies a strict
  `slot < tooLate`, and then an **exact** epoch equality: either
  `curEpochNo == targetEpochNo` (before the point of no return) or
  `succ curEpochNo == targetEpochNo` (after it). An update targeting any other epoch is
  rejected, in both directions — "some future epoch" is not accepted.
- **Naive-implementation trap**: reusing RUL-44's single stability window, which accepts an
  update a whole window too late; or treating the epoch test as `>=` rather than `==`,
  which accepts an update aimed two epochs out.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:113`
  (`pointOfNoReturn = firstSlotNextEpoch *- Duration (2 * stabilityWindow)`);
  `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:180-195`, with the exact
  equalities at `:182-183` and `:194-195`.
- **Consequence if wrong**: accepts a parameter update the network rejects, which then
  changes the parameters at the wrong epoch boundary — a permanent divergence.
- **Test vector**: epoch length 432 000, `stabilityWindow = 129_600`, current epoch 300, so
  the first slot of epoch 301 is `130_032_000` and
  `tooLate = 130_032_000 - 259_200 = 129_772_800`.
  - Accepted at `slot = 129_772_799` with `targetEpochNo = 300`.
  - Rejected at `slot = 129_772_799` with `targetEpochNo = 301` → `PPUpdateWrongEpoch`.
  - Accepted at `slot = 129_772_800` with `targetEpochNo = 301`.
  - Rejected at `slot = 129_772_800` with `targetEpochNo = 300`.
  - Rejected at any slot with `targetEpochNo = 302`.
- **Existing golden data**: not analysed in this pass.

### RUL-90: PPUP's other two predicates are a **subset** test and a first-offender report, and an `SNothing` protocol version is legal
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 4) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: MUST-INHERIT — the subset test decides which update bundles are accepted, and the first-offender payload is what clients read
- **Applies to**: PPUP, Shelley (pv 2) → Babbage (pv 8)
- **Behaviour**: `NonGenesisUpdatePPUP` is
  `Map.isSubmapOfBy (\_ _ -> True) pup genDelegs` — a **subset** test on the key set, not an
  equality, so an update signed by a proper subset of the genesis delegates passes, and the
  **empty** map passes vacuously. `PVCannotFollowPPUP` reports only the **first** offender
  it finds (`F.find`), not the whole offending set, and an `SNothing` protocol version in
  the update is legal — the predicate only fires for an `SJust` that fails `pvCanFollow`.
- **Naive-implementation trap**: writing the first as `Map.keysSet pup == Map.keysSet genDelegs`,
  which rejects every partial update; or collecting all offenders into the failure, which
  produces a different `ApplyTxError`.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:163-168`
  (`NonGenesisUpdatePPUP`, `Map.isSubmapOfBy`) and `:170-175` (`PVCannotFollowPPUP`,
  `F.find`).
- **Consequence if wrong**: rejects an update the network accepts (equality instead of
  subset), or reports a different failure payload.
- **Test vector**: seven genesis delegates.
  - Accepted: an update map keyed by three of them.
  - Accepted: the empty update map (vacuous subset).
  - Rejected: an update map containing one key that is not a genesis delegate →
    `NonGenesisUpdatePPUP`.
  - Accepted: `ppuProtocolVersion = SNothing` in every entry.
  - Rejected: two entries both proposing `(12, 0)` from a live `(10, 0)` ⇒ **one**
    `PVCannotFollowPPUP` naming the first, not two failures.
- **Existing golden data**: not analysed in this pass.

### RUL-91: `votedFuturePParams` silently **discards** a ratified update whose sizes are inconsistent — no predicate failure
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 5) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: REPORT-UPSTREAM — the silent discard is load-bearing state and must be reproduced, and the source itself calls the check incorrect. (Relabelled 2026-09-07 from the `MUST-INHERIT + REPORT-UPSTREAM` compound; `REPORT-UPSTREAM` already carries the obligation to reproduce.)
- **Applies to**: PPUP / epoch boundary, Shelley (pv 2) → Babbage (pv 8)
- **Behaviour**: `guard $ maxTxSize + maxBHSize < maxBBSize` — a **strict** `<`, in a `Maybe`
  guard. When it fails the whole voted update is dropped with **no** predicate failure and
  no trace: the epoch boundary simply does not change the parameters. The source comment on
  this guard says the check is incorrect. Quorum is `>=`, and reaching the guard at all
  requires **exactly one** distinct `PParamsUpdate` among the votes — two different updates,
  however many votes each has, produce nothing.
- **Naive-implementation trap**: raising an error, or applying the update anyway. Either
  diverges the parameter state at the epoch boundary while the network stays silent. The
  second trap is `<=` instead of `<`, which admits the exactly-equal case the ledger drops.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:214-239`.
- **Consequence if wrong**: the protocol parameters differ from the network's from that
  epoch on — an unrecoverable divergence.
- **Test vector**: quorum reached on a single update.
  - Applied: `maxTxSize = 16_384`, `maxBHSize = 1_100`, `maxBBSize = 17_485` (`17_484 < 17_485`).
  - **Silently discarded**: `maxBBSize = 17_484` (`17_484 < 17_484` is false) — no failure,
    parameters unchanged.
  - Silently discarded: two distinct `PParamsUpdate`s each reaching quorum.
  - Applied: exactly quorum votes (the test is `>=`).
- **Existing golden data**: not analysed in this pass.

### RUL-92: NEWPP's `updatePpup` is **all-or-nothing** — one illegal future proposal discards every future proposal, silently
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 6) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: MUST-INHERIT — which future proposals survive the epoch boundary is ledger state
- **Applies to**: NEWPP, Shelley (pv 2) → Babbage (pv 8)
- **Behaviour**: the future-proposal set is kept only if *every* member is legal; a single
  illegal one discards **all** of them. There is no partial application and no failure:
  `NEWPP` and `UPEC` both have `PredicateFailure = Void`, so the only observable is the
  resulting `PParams` and the emptied proposal set.
- **Naive-implementation trap**: filtering the proposals and keeping the legal ones, which
  applies an update the network drops.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Newpp.hs:106-110`.
- **Consequence if wrong**: the parameters and the future-proposal set both diverge at the
  epoch boundary.
- **Test vector**: two future proposals `A` and `B` for the next epoch.
  - Both legal ⇒ both applied.
  - `A` legal, `B` illegal ⇒ **neither** is applied and the set is emptied; no failure is
    produced.
  - Empty proposal set ⇒ no change, no failure.
- **Existing golden data**: not analysed in this pass.

### RUL-93: The epoch-boundary MIR rule is a **second, different** check from the certificate-time one of RUL-45
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 7) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: MUST-INHERIT — it decides how much leaves the reserves and the treasury at every epoch boundary
- **Applies to**: MIR, Shelley (pv 2) → Babbage (pv 8)
- **Behaviour**: three differences from RUL-45's certificate-time check. (1) The pots are
  checked *after* `Map.intersection` with the current accounts, so payouts to credentials
  that were deregistered since the certificate was accepted are dropped from **both** the
  sum and the payout. (2) The two pots are checked **independently**, so an over-draw on
  the treasury side cancels the reserves payout too. (3) Either branch clears `dsIRewards`.
  `PredicateFailure (MIR era) = Void`, so none of this is reported.
- **Naive-implementation trap**: assuming the certificate-time check of RUL-45 is
  sufficient, and paying out every accumulated MIR entry at the boundary. Credentials
  deregistered in between must be dropped, and their share must not be paid to anyone.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Mir.hs:116-152`, with
  `PredicateFailure (MIR era) = Void` at `:79`.
- **Consequence if wrong**: the reserves, the treasury and the reward accounts all diverge
  at an epoch boundary.
- **Test vector**: `dsIRewards` holds `{c ↦ 100, e ↦ 50}` against reserves, `e` deregistered
  since.
  - `c` is paid 100; `e`'s 50 is dropped from both the sum and the payout, and the reserves
    fall by 100, not 150.
  - With the treasury side over-drawn in the same boundary, **neither** pot pays out, and
    `dsIRewards` is cleared regardless.
- **Existing golden data**: not analysed in this pass.

### RUL-94: `VRFKeyHashAlreadyRegistered` is gated on `pvMajor pv > natVersion @10`, and `||` binds tighter than `?!` so a pool may keep its own VRF
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 8) — this also settles the catalogue's own `VRFKeyHashAlreadyRegistered` summary-table UNVERIFIED row; the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: REPORT-UPSTREAM — the disjunction decides pool registration from pv 11 and must be reproduced, and the count/insert asymmetry is a defect worth reporting. (Relabelled 2026-09-07 from the `MUST-INHERIT + REPORT-UPSTREAM` compound; `REPORT-UPSTREAM` already carries the obligation to reproduce.)
- **Applies to**: POOL, Conway pv 11 and Dijkstra (pv 12)
- **Behaviour**: gate `hardforkConwayDisallowDuplicatedVRFKeys pv = pvMajor pv > natVersion @10`.
  Because `||` binds tighter than `?!`, the re-registration clause reads
  `(sppVrf == stakePoolState ^. spsVrfL || Map.notMember sppVrf psVRFKeyHashes) ?! injectFailure (VRFKeyHashAlreadyRegistered sppId sppVrf)`
  — a pool may keep its own VRF key, or take one nobody holds; only taking a *different*
  pool's live VRF key fails. The asymmetry: the hard fork seeds an occurrence **count** and
  POOLREAP **decrements** it, but POOL always inserts the literal `knownNonZeroBounded @1`.
  A pre-fork duplicate pair can therefore be reduced to two live pools sharing one VRF at
  pv 11.
- **Naive-implementation trap**: reading the disjunction as
  `sppVrf == stored || (Map.notMember sppVrf psVRFKeyHashes ?! …)`, which is not what the
  fixity gives; or maintaining the VRF map as a `Set` rather than a decrementing count,
  which diverges from POOLREAP.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:262-306`, with
  the re-registration clause at `:279-282` and the literal inserts at `:269`, `:289`,
  `:292`; `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/HardFork.hs:121-125` (seeding
  the count); `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs:235-237`
  (decrement).
- **Consequence if wrong**: accepts a pool registration the network rejects, or the reverse.
- **Test vector**: pools `P` and `Q`, `Q` holding VRF key `v`.
  - Accepted at every pv: `P` re-registers with its own existing VRF key.
  - Accepted at pv ≤ 10: `P` registers with `v`.
  - Rejected at pv 11 and 12: `P` registers with `v` → `VRFKeyHashAlreadyRegistered P v`.
  - Accepted at pv 11: `P` registers with a VRF key present in no pool.
  - Asymmetry case: a pre-fork pair `(P, Q)` both on `v` survives the hard fork with count
    2; reaping one leaves count 1 and two live pools once `P` re-registers on `v`.
- **Existing golden data**: not analysed in this pass; the previous UNVERIFIED summary row
  pointed at `.../Rules/Pool.hs:265-295` and is now settled from the source.

### RUL-95: POOLREAP retires on `v == e`, not `v <= e`, so a stale retirement entry is never reaped and its deposit never returned
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 9) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: MUST-INHERIT — which pools are reaped, and which deposits return, is ada-moving state
- **Applies to**: POOLREAP, Shelley (pv 2) → Dijkstra (pv 12)
- **Behaviour**: `retired = Set.fromDistinctAscList [k | (k, v) <- Map.toAscList (psRetiring ps), v == e]`
  — an **equality**, not `<=`. An entry whose retirement epoch is already in the past
  (`v < e`) is never reaped: the pool stays registered, its deposit is never returned, and
  the entry persists.
- **Naive-implementation trap**: `v <= e`, the natural "retire everything due" reading,
  which reaps stale entries the network leaves in place and returns deposits the network
  does not.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs:172`.
- **Consequence if wrong**: the pool set, the deposit pot and the reward accounts all
  diverge.
- **Test vector**: `psRetiring = {P ↦ 500, Q ↦ 499}` at epoch boundary into `e = 500`.
  - `P` is reaped and its deposit returned.
  - `Q` is **not** reaped; it stays registered with its entry intact and its deposit held.
  - At `e = 501` neither is reaped.
- **Existing golden data**: not analysed in this pass.

### RUL-96: Ten rules have `PredicateFailure = Void`, so every epoch-boundary defect is either silently absorbed or thrown as an exception — never reported
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 10) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: MUST-INHERIT — it fixes what a reimplementation may and may not report at an epoch boundary
- **Applies to**: TICK, SNAP, RUPD, MIR, POOLREAP, UPEC, NEWPP, RATIFY, ENACT, HARDFORK — every era
- **Behaviour**: none of these ten rules can produce a predicate failure. Every
  epoch-boundary defect is therefore either silently absorbed (RUL-91, RUL-92, RUL-93) or
  raised as an `AssertionViolation` **exception**, which is a crash, not a failure value.
  There is no `ApplyTxError`-shaped output from an epoch boundary at all.
- **Naive-implementation trap**: inventing failure constructors for epoch-boundary problems
  and reporting them. Nothing on the wire carries them, and a conformance harness comparing
  epoch-boundary output sees a value where the node has none.
- **Evidence**: `libs/small-steps/src/Control/State/Transition/Extended.hs:587-589`
  (`AssertionViolation` is thrown, not accumulated); the ten `PredicateFailure = Void`
  instances, e.g. `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Mir.hs:79`.
- **Consequence if wrong**: a reimplementation reports epoch-boundary failures the node
  cannot express, and every conformance comparison at a boundary fails.
- **Test vector**: any of RUL-91's silently-discarded update, RUL-92's all-or-nothing
  discard and RUL-93's cancelled MIR payout.
  - Expected output in every case: **no failure value**, only a changed (or unchanged)
    ledger state.
  - An assertion-triggering state under `STS_ASSERT` produces an *exception*, not a
    failure.
- **Existing golden data**: not analysed in this pass.

### RUL-97: Alonzo runs PPUP **after** script evaluation; Babbage runs it **before** — the same transaction yields two failures in one era and one in the other
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 11) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: CLIENT-CONTRACT — the verdict is the same in both eras; the failure list is not, and it is CBOR-serialised to clients
- **Applies to**: UTXOS, Alonzo (pv 5–6) versus Babbage (pv 7) onward
- **Behaviour**: Alonzo evaluates the Plutus scripts and *then* runs PPUP; Babbage runs PPUP
  first, with the explicit source comment "We intentionally run the PPUP rule before
  evaluating any Plutus scripts. We do not want to waste computation running plutus scripts
  if the transaction will fail due to `PPUP`". Combined with the `whenFailureFree` gating of
  RUL-83, a transaction that fails both a script and PPUP yields **two** failures in Alonzo
  and **one** in Babbage.
- **Naive-implementation trap**: sharing one ordering across the two eras. The verdict is
  right either way; the reported list is wrong in one of them.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:210` then
  `:220-221`; `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:179-187` with the
  comment.
- **Consequence if wrong**: same verdict, different reported reason.
- **Test vector**: a transaction with a failing PlutusV1 script and a PPUP update proposal
  signed by a non-genesis key.
  - Alonzo (pv 5): **two** failures — the script failure and `NonGenesisUpdatePPUP`.
  - Babbage (pv 7): **one** failure — `NonGenesisUpdatePPUP`; the script is never evaluated,
    because PPUP has already made the rule `Failing`.
- **Existing golden data**: not analysed in this pass.

### RUL-98: Plutus evaluation is itself `lblStatic`, so `ValidationTagMismatch` and all script execution are skipped on mempool re-application
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 12) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: CLIENT-CONTRACT — the block verdict is unaffected, but the mempool verdict and the reported failure are
- **Applies to**: UTXOS, Alonzo (pv 5) → Dijkstra (pv 12)
- **Behaviour**: `when2Phase = labeled $ lblStatic NE.:| [lbl2Phase]` — the two-phase label
  set *includes* `lblStatic`, so the mempool's re-application policy
  (`ValidateSuchThat (notElem lblStatic)`, RUL-85) skips **all** script execution and
  therefore `ValidationTagMismatch` as well. This is by far the largest member of the static
  set, and RUL-85's enumeration omitted it.
- **Naive-implementation trap**: re-running the scripts on re-application. It is safe for
  consensus and wrong for the mempool, and it is also the most expensive possible way to be
  wrong.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:417-418`;
  re-application policy at `eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs:318`.
- **Consequence if wrong**: same block verdict, different mempool behaviour and different
  reported reason — plus wasted script execution on every re-application.
- **Test vector**: a transaction whose `IsValid` flag is `True` but whose script fails.
  - First application: rejected with `ValidationTagMismatch`.
  - Re-application under the mempool's re-apply policy: **accepted** — no script runs.
  - Contrast `FeeTooSmallUTxO` (plain `runTest`), which fires in both modes.
- **Existing golden data**: not analysed in this pass.

### RUL-99: Shelley, Allegra and Mary UTXO have **no static predicates at all** — the static set first appears in Alonzo
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 13) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: CLIENT-CONTRACT — it changes mempool re-application behaviour and nothing else
- **Applies to**: UTXO, Shelley (pv 2), Allegra (pv 3) and Mary (pv 4)
- **Behaviour**: every predicate call in the Shelley and Allegra UTXO transitions is
  `runTest`; not one is `runTestOnSignal`. So *nothing* is skipped on mempool re-application
  in those eras, and RUL-85's static set — `InputSetEmptyUTxO`,
  `OutputBootAddrAttrsTooBig`, the network checks, `MaxTxSizeUTxO` — is an Alonzo-and-later
  phenomenon only.
- **Naive-implementation trap**: applying Alonzo's static set to a Shelley replay, which
  makes a re-applied Shelley transaction skip checks the node runs.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:374-407`;
  `eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:183-224`.
- **Consequence if wrong**: a re-applied Shelley/Allegra/Mary transaction is accepted where
  the node rejects it.
- **Test vector**: a Shelley transaction of ledger size `maxTxSize + 1`, otherwise valid.
  - First application: rejected with `MaxTxSizeUTxO`.
  - Re-application under the mempool's re-apply policy: **still rejected** — unlike the
    Conway case in RUL-85, where it is accepted.
- **Existing golden data**: not analysed in this pass.

### RUL-100: UTXO predicate-failure CBOR tags shift **+1 at Conway and −1 again at Dijkstra**, with a hole at Dijkstra tag 8
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 14) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: CLIENT-CONTRACT — the tags are the wire format of `ApplyTxError`
- **Applies to**: UTXO failure serialisation, Shelley (pv 2) → Dijkstra (pv 12)
- **Behaviour**: the tag assignment is not stable across eras. `BadInputsUTxO` is 0 in
  Shelley, 1 in Conway, 1 in Dijkstra; `WrongNetwork` is 8 → 7 → 7; `OutputTooSmallUTxO` is
  6 → 9 → removed; `BabbageOutputTooSmallUTxO` is 21 in Conway. Dijkstra leaves a hole at
  tag 8 and deletes two constructors behind `error`.
- **Naive-implementation trap**: hard-coding one tag table for all eras, or deriving the tag
  from the constructor's declaration order.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:567-591` and
  `:610-611`; `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxo.hs:347`
  (`BabbageOutputTooSmallUTxO` at 21).
- **Consequence if wrong**: a decoded `ApplyTxError` names the wrong failure — silently, if
  the arities happen to match.
- **Test vector**: encode `BadInputsUTxO {i}` in each era.
  - Shelley: tag 0. Conway: tag 1. Dijkstra: tag 1.
  - `WrongNetwork`: Shelley 8, Conway 7, Dijkstra 7.
  - `OutputTooSmallUTxO`: Shelley 6, Conway 9, and it does not exist in Dijkstra.
  - Dijkstra tag 8 decodes to nothing.
- **Existing golden data**: not analysed in this pass.

### RUL-101: Dijkstra flips every `Mismatch` from **group-spliced** to **nested** while keeping the tag
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 15) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: CLIENT-CONTRACT — the bytes differ for the same failure with the same tag
- **Applies to**: UTXO failure serialisation, Conway (pv 9–11) versus Dijkstra (pv 12)
- **Behaviour**: Conway encodes `Sum MaxTxSizeUTxO 3 !> ToGroup mm`, splicing the two
  `Mismatch` fields into the enclosing array; Dijkstra encodes `… 3 !> To mm`, nesting them
  in an array of their own. `swapMismatch` disappears with the change. On the wire the same
  failure is `[3, 16385, 16384]` in Conway and `[3, [16385, 16384]]` in Dijkstra — same tag,
  different shape and different length.
- **Naive-implementation trap**: keying the decoder on the tag alone. A Conway decoder
  reading Dijkstra bytes sees an array where it expects an integer.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxo.hs:329` (`ToGroup mm`);
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:537` (`To mm`).
- **Consequence if wrong**: the failure fails to decode, or decodes to the wrong values.
- **Test vector**: `MaxTxSizeUTxO (Mismatch 16385 16384)`.
  - Conway bytes: `[3, 16385, 16384]`.
  - Dijkstra bytes: `[3, [16385, 16384]]`.
  - The Conway form additionally applies `swapMismatch`; the Dijkstra form does not.
- **Existing golden data**: not analysed in this pass.

### RUL-102: `DijkstraLedgerPredFailure` **reuses Conway tag 2 for a different rule** and drops three Conway constructors
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 16) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: CLIENT-CONTRACT — tag 2 decodes silently into the wrong sub-rule's type
- **Applies to**: LEDGER failure serialisation, Conway (pv 9–11) versus Dijkstra (pv 12)
- **Behaviour**: Conway's tag 2 is `ConwayCertsFailure`; Dijkstra's tag 2 is
  `DijkstraEntitiesFailure`. The two payloads are different types, so a decoder that keeps
  Conway's table does not error — it decodes tag 2 into the wrong sub-rule and only fails, if
  at all, deeper in. Dijkstra also drops three Conway constructors.
- **Naive-implementation trap**: a single `LedgerPredFailure` decoder shared across eras.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:247-256` versus
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:250-255`.
- **Consequence if wrong**: a silently mis-decoded `ApplyTxError`.
- **Test vector**: encode a CERTS failure in Conway and an ENTITIES failure in Dijkstra.
  - Both carry tag 2.
  - Decoding the Dijkstra bytes with Conway's table yields a `ConwayCertsFailure`-shaped
    value built from ENTITIES bytes.
  - The three Conway constructors absent from Dijkstra have no Dijkstra tag at all.
- **Existing golden data**: not analysed in this pass.

### RUL-103: Predicate-failure tag spaces have **holes**, and seven types have no tag 0 at all
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 17) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: CLIENT-CONTRACT — the tag space is the wire format, and it is not dense
- **Applies to**: predicate-failure serialisation, all eras
- **Behaviour**: `ShelleyDelegPredFailure` has no tag 10; `ShelleyPoolPredFailure` has no
  tag 2; `AlonzoUtxowPredFailure` has no tag 5; seven types have no tag 0. Two shapes are
  irregular in a further way: `ShelleyLedgersPredFailure` encodes with **no tag and no
  array**, while `ShelleyDelegsPredFailure` uses tag **1** for its single constructor.
- **Naive-implementation trap**: generating the tag from the constructor index, or assuming
  a dense `0..n` space and an array wrapper on every failure type.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledgers.hs:164` and
  `:172` (no tag, no array); `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Delegs.hs:157-176`
  (single constructor at tag 1).
- **Consequence if wrong**: every failure after the hole is mis-tagged.
- **Test vector**: round-trip each failure type's full constructor set.
  - `ShelleyDelegPredFailure`: tag 10 must not decode.
  - `ShelleyPoolPredFailure`: tag 2 must not decode.
  - `AlonzoUtxowPredFailure`: tag 5 must not decode.
  - `ShelleyLedgersPredFailure`: the encoding is the payload alone — no tag, no array.
  - `ShelleyDelegsPredFailure`: its one constructor is tag 1, not tag 0.
- **Existing golden data**: not analysed in this pass.

### RUL-104: Dijkstra BBODY reuses Conway tag 5 for a **different constructor with different arity**
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 18) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: CLIENT-CONTRACT — the tag is the wire format and the arity change is the only signal of the collision
- **Applies to**: BBODY failure serialisation, Conway (pv 9–11) versus Dijkstra (pv 12)
- **Behaviour**: Conway's tag 5 is `HeaderProtVerTooHigh`, a 2-element payload; Dijkstra's
  tag 5 is `PerasCertValidationFailed`, a 3-element payload. Unlike RUL-102's collision this
  one is at least detectable, because the arities differ.
- **Naive-implementation trap**: a shared BBODY failure decoder across the Conway/Dijkstra
  boundary.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:141`;
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Bbody.hs:118-119`.
- **Consequence if wrong**: a decode error at best, a mis-decoded failure at worst.
- **Test vector**: encode `HeaderProtVerTooHigh` in Conway and `PerasCertValidationFailed`
  in Dijkstra.
  - Both carry tag 5.
  - The Conway payload has 2 elements; the Dijkstra payload has 3.
- **Existing golden data**: not analysed in this pass.

### RUL-105: `error "Impossible"` translations exist **outside SUBUTXO** — the only points where an implementation choice is enforced by a crash
- **Severity**: COSMETIC (for Bean)
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 19) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: REPORT-UPSTREAM — Bean need not reproduce a crash, but the crash sites document assumptions worth reporting
- **Applies to**: failure injection, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: three families beyond RUL-82's SUBUTXO arms. Conway's UTXOW drops the MIR
  arm behind `error` — safe only because Conway also drops `babbageUtxowMirTransition`,
  which Babbage *does* run. Conway's LEDGER drops the DELEGS arm behind `error`. Dijkstra's
  ENTITIES has nineteen such arms. These are the only points in the ledger where an
  implementation choice is enforced by a crash rather than a rejection.
- **Naive-implementation trap**: reproducing the crash. A Java port should treat these as
  unreachable-branch assertions, not as behaviour to match; a divergence here shows up as an
  exception rather than a failure value.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxow.hs:321-322` (MIR),
  with the Babbage counterpart it depends on at
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:439`;
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:201` (DELEGS);
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:356-386` (nineteen arms).
- **Consequence if wrong**: a node crash instead of a rejection, if the branch is ever
  reached.
- **Test vector**: none of these branches is reachable from a valid or invalid transaction —
  that is the claim.
  - Conway UTXOW: no MIR certificate can exist, so the arm cannot fire.
  - Conway LEDGER: DELEGS does not exist in Conway, so the arm cannot fire.
  - Dijkstra ENTITIES: each of the nineteen arms corresponds to a Conway constructor the
    Dijkstra rule never produces.
- **Existing golden data**: NONE, and necessarily so — a test that reached one of these
  would crash the suite.

### RUL-106: `computeDRepExpiry` in GOVCERT sets the stored DRep expiry, and its `Word64` subtraction is the RUL-51 primitive
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 20) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: MUST-INHERIT — the computed expiry is stored ledger state and decides DRep activity in RATIFY
- **Applies to**: GOVCERT and CERTS, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `computeDRepExpiry ppDRepActivity currentEpoch numDormantEpochs = binOpEpochNo (-) (addEpochInterval currentEpoch ppDRepActivity) numDormantEpochs`
  is applied at DRep registration and update, and again when CERTS bumps expiries out of
  dormancy. At pv 9 the dormant-epoch subtraction is skipped entirely. The stored result is
  what RUL-69's and RUL-74's `reCurrentEpoch > drepExpiry` tests read. RUL-51 fixes the
  arithmetic; this finding fixes the *consumer*, which the earlier RUL-51 "Applies to"
  mis-cited as RUL-57 (a dangling cross-reference — RUL-57 is committee hot-key
  authorisation).
- **Naive-implementation trap**: recomputing the expiry at read time from the current epoch
  rather than reading the stored value, which silently un-expires every DRep; or applying
  the dormant-epoch subtraction at pv 9.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:303-306`, with
  the pv-9 skip at `:286-292`; `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:294`
  and `:334`.
- **Consequence if wrong**: a DRep counts in the ratification denominator when the network
  excludes it, or the reverse — an epoch-boundary divergence.
- **Test vector**: `ppDRepActivity = EpochInterval 20`, `currentEpoch = 100`.
  - `vsNumDormantEpochs = 0` ⇒ stored expiry `120`.
  - `vsNumDormantEpochs = 10` ⇒ stored expiry `110` at pv ≥ 10.
  - The same registration at **pv 9** ⇒ stored expiry `120`; the subtraction is skipped.
  - RATIFY at epoch 120 still counts the DRep (RUL-69's `>` is strict); at 121 it does not.
- **Existing golden data**: not analysed in this pass.

### RUL-107: Stake-key deposits are counted **per certificate with no deduplication**, the exact opposite of the pool rule
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 21) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: MUST-INHERIT — the count decides the deposit total that value conservation must balance
- **Applies to**: value conservation, all eras Shelley → Dijkstra
- **Behaviour**: `numKeys = getSum @Int $ foldMap' (\x -> if isRegStakeTxCert x then 1 else 0) certs`
  — a plain count of certificates, with **no** `Set` and no deduplication. Two `RegTxCert`
  for the same credential in one transaction are charged **twice**, and the charge stands
  even for the certificate DELEG will reject (mirroring RUL-21's DRep note). Contrast
  RUL-20, where pool deposits *are* deduplicated by pool id. Neither RUL-19 nor RUL-20
  stated this.
- **Naive-implementation trap**: reusing RUL-20's distinct-set counting for stake keys,
  which under-charges and rejects a valid transaction with `ValueNotConservedUTxO`.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:624`, with the pool
  counterpart and its rationale comment at `:601-610` and `:625-630`.
- **Consequence if wrong**: rejects a transaction the network accepts.
- **Test vector**: `ppKeyDeposit = 2_000_000`, credential `c` not yet registered.
  - Certificates `[RegTxCert c]`: deposit `2_000_000`.
  - Certificates `[RegTxCert c, RegTxCert c]`: deposit **`4_000_000`**, not `2_000_000` —
    even though DELEG rejects the second certificate.
  - Contrast `[RegPool P, RegPool P]`, which costs one pool deposit (RUL-20).
- **Existing golden data**: not analysed in this pass.

### RUL-108: `ExUnits` gained a **version-branched decoder** at Dijkstra
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 22) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: MUST-INHERIT — a decoder branch on the protocol version changes which byte strings are accepted
- **Applies to**: `ExUnits` deserialisation, decoder version ≥ 12
- **Behaviour**: `decCBOR = ifDecoderVersionAtLeast (natVersion @12) decodeExUnits $ …` — from
  decoder version 12 a different decoder runs. Before Dijkstra there was one unconditional
  decoder.
- **Naive-implementation trap**: one `ExUnits` decoder for all versions, which accepts or
  rejects the wrong byte strings on one side of the pv-12 boundary.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:208-210`.
- **Consequence if wrong**: a transaction decodes in one era and not the other, or decodes
  to different values.
- **Test vector**: the same `ExUnits` bytes at decoder version 11 and 12.
  - At version 11: the pre-Dijkstra decoder runs.
  - At version 12: `decodeExUnits` runs.
  - Any byte string the two treat differently is the boundary; the branch itself is the
    finding.
- **Existing golden data**: not analysed in this pass.

### RUL-109: The RATIFY committee electorate is the **running `EnactState`**, not the epoch's committee
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 23) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: MUST-INHERIT — it decides who votes on every action processed after a committee update in the same signal
- **Applies to**: RATIFY, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: `members = foldMap' committeeMembers (rs ^. rsEnactStateL . ensCommitteeL)`
  reads the committee from the `EnactState` **being built**, not the committee the epoch
  started with. A committee update enacted earlier in the same signal therefore changes the
  electorate for every action processed after it. The ordering is `reorderActions`
  priority order, not proposal order.
- **Naive-implementation trap**: snapshotting the committee once per epoch boundary and
  using it for the whole signal, which computes the wrong ratios for every action after an
  enacted `UpdateCommittee`.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:134`; ordering at
  `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:534-544`.
- **Consequence if wrong**: an action is ratified when the network does not, or the reverse
  — an epoch-boundary divergence.
- **Test vector**: one signal containing an `UpdateCommittee` (priority 2) that adds member
  `m`, followed by a `ParameterChange` (priority 4) on which `m` has voted yes.
  - Correct: the `UpdateCommittee` is enacted first, so `m` is in the electorate for the
    `ParameterChange` — and note `rsDelayed` is then set (RUL-71), which independently
    blocks the later action in the same signal.
  - With a per-epoch snapshot: `m` is not in the electorate and the ratio differs.
- **Existing golden data**: not analysed in this pass.

### RUL-110: `pv` in the SPO ratio is `ensProtVerL` from the **running `EnactState`**, so a hard fork flips the non-voter default mid-recursion
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 24) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: MUST-INHERIT — it decides the SPO denominator for every action processed after an enacted hard fork
- **Applies to**: RATIFY, Conway (pv 9–11) and Dijkstra (pv 12)
- **Behaviour**: the `hardforkConwayBootstrapPhase pv` test in RUL-73's SPO accumulator reads
  `rs ^. rsEnactStateL . ensProtVerL`, which ENACT overwrites on a hard fork. Since
  `actionPriority HardForkInitiation = 3` is lower than `ParameterChange = 4`, a hard fork
  out of pv 9 enacted **earlier in the same signal** flips the SPO non-voter default from
  "abstain" to "whatever `defaultStakePoolVote` says" for every action processed after it —
  within one epoch boundary.
- **Naive-implementation trap**: reading the protocol version from the epoch's `PParams`
  rather than from the `EnactState` being built.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:175`;
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:93-96`;
  `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:534-544`.
- **Consequence if wrong**: an action is ratified when the network does not, or the reverse.
- **Test vector**: one signal at pv 9 containing a `HardForkInitiation` to pv 10 (priority 3)
  followed by a `ParameterChange` (priority 4), three pools with stake 40/30/30, A yes, B
  no, C silent.
  - Correct: after the hard fork is enacted, `pv` reads 10 for the `ParameterChange`, so C's
    non-vote is **not** an abstain ⇒ ratio `40/100`.
  - With the epoch's `PParams` version: `pv` reads 9, C abstains ⇒ ratio `40/70`. Same votes,
    different outcome.
- **Existing golden data**: not analysed in this pass.

### RUL-111: Four summary-table rows attribute claims to evidence blocks that do not contain them
- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 25) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: MECHANISM-FREE — this is catalogue hygiene, not ledger behaviour; nothing a reimplementation does depends on it
- **Applies to**: this file's own summary tables
- **Behaviour**: four rows claim coverage their cited evidence does not provide.
  (a) `rsDelayed`/`delayingAction`, marked "established (table quoted) | RUL-71 evidence" —
  RUL-71's evidence block quotes only `Ratify.hs:353-360`, no table (the table is now
  supplied in RUL-71's corrected Behaviour). (b) `MissingRequiredDatums` /
  `NotAllowedSupplementalDatums` / `UnspendableUTxONoDatumHash`, "the three-way partition is
  quoted in RUL-43's evidence" — RUL-43 quotes only `redeemersNeeded`.
  (c) `WrongNetworkPOOL`, "RUL-50 evidence" — not mentioned there. (d)
  `TreasuryWithdrawalsNetworkIdMismatch` / `ProposalProcedureNetworkIdMismatch`, "RUL-58
  evidence" — not mentioned there. This is coverage inflation, not a code error.
- **Naive-implementation trap**: trusting a summary row's "established" verdict without
  opening the finding it points at.
- **Evidence**: `conformance/catalogue/19-rule-boundaries.md` — its own `### RATIFY`,
  `### UTXOW`, `### CERT / DELEG / POOL` and `### GOV` summary tables, read against the
  `- **Evidence**:` blocks of RUL-71, RUL-43, RUL-50 and RUL-58 respectively.
- **Consequence if wrong**: a reimplementer believes a boundary is pinned when it is not.
  The same hazard applies to every `NONE` claim in this file: see the header note on the
  scope of absence claims — they rest on `grep -rn --include='*.hs'` from the
  `cardano-ledger` root and cover neither the Agda conformance specification nor the CDDL
  and binary golden fixtures.
- **Test vector**: none — this is a documentation defect. The fix is to write the missing
  evidence or demote the four rows; the rows are marked below.
- **Existing golden data**: not applicable.

### RUL-112: The Count section contradicted its own tables, and three of the counted UNVERIFIED items are now settled
- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 26) — the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: MECHANISM-FREE — bookkeeping, not ledger behaviour
- **Applies to**: this file's own Count section
- **Behaviour**: before this pass, **six** table rows carried an UNVERIFIED verdict where the
  Count section said five, and **three** in-finding UNVERIFIED markers existed (RUL-51,
  RUL-60, RUL-80) where it said one. All of RUL-51, RUL-60 and RUL-80 are now settled, as is
  the `VRFKeyHashAlreadyRegistered` summary row (settled by RUL-94). Three summary rows
  remain open and belong to other catalogues: `ValidationTagMismatch` (UTXOS) →
  `05-plutus-ledger-integration.md`; `DisallowedVoters` (GOV) and `InvalidPrevGovActionId`
  (GOV) → `04-conway-governance.md`. The Dijkstra SUBENTITIES row is partly addressed —
  its relocated network checks by RUL-28 and its withdrawal validators by RUL-78 — but the
  two-lookup boundary still has no vector, and the SUBCERT family was not read.
- **Naive-implementation trap**: treating the Count section as authoritative over the tables.
- **Evidence**: this file's `### Count` section and the UNVERIFIED rows in the tables above
  it; for the still-open items,
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:201-221`,
  `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:452-532`,
  `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Proposals.hs` and
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubEntities.hs:257-294`.
- **Consequence if wrong**: a reader under-counts the open work.
- **Test vector**: none — this is a bookkeeping defect, corrected in the Count section below.
- **Existing golden data**: not applicable.

### RUL-113: Every `Verified` line in the first pass was a provenance note, not a verification verdict
- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-07, from the review's Gaps (gap 27) — this finding records the defect that the rest of this pass repairs; the Deviation label below was assigned by the applier to keep the bullet counts equal and has **not** been graded by the deviation pass
- **Deviation**: MECHANISM-FREE — process hygiene, not ledger behaviour
- **Applies to**: this file's own `- **Verified**:` field, RUL-01 … RUL-86 as first written
- **Behaviour**: all 86 `Verified` lines read `NEW 2026-09-04, from the rule-boundary pass` —
  a provenance note, not the required `<verdict> by review <date> — <clause>`. No finding
  carried an independent verification verdict, which is why 62 of the 86 needed correcting
  or refuting when one was finally applied: 24 CONFIRMED, 60 CORRECTED, 2 REFUTED.
- **Naive-implementation trap**: reading an authored-in provenance stamp as evidence that a
  second reader checked the claim.
- **Evidence**: `conformance/catalogue/19-rule-boundaries.md` — its own `- **Verified**:`
  bullets, which now carry per-finding verdicts dated 2026-09-07;
  `conformance/reviews/review-19-rule-boundaries.md` records the defect and the verdicts.
- **Consequence if wrong**: unverified findings are treated as verified, and defects such as
  RUL-50's inverted version gate — which would have made Bean false-accept a 33-byte pool
  metadata hash — reach an implementation.
- **Test vector**: none — this is a process defect.
- **Existing golden data**: not applicable.

---

## Summary

113 findings, `RUL-01` … `RUL-113`. **Established** means the operator, the inclusive side
and both straddling values are read directly from the code quoted in the finding.
**Partial** means the operator and inclusivity are established but one side of the
boundary is categorical (a set membership, a hash equality) rather than numeric, so
"largest accepted / smallest rejected" degenerates to two adjacent cases.
**UNVERIFIED** is used only where the finding says so.

Every finding carries an independent verification verdict dated 2026-09-07 in its
`Verified` field. The tally is **24 CONFIRMED · 60 CORRECTED · 2 REFUTED** over
`RUL-01 … RUL-86`, plus **27 NEW** findings `RUL-87 … RUL-113` raised by the same review.
The two REFUTED findings are RUL-50 (the `PoolMedataHashTooBig` gate is `natVersion @4`, so
the check is ON at pv `(5,0)` and the original text would have made Bean false-accept a
33-byte hash) and RUL-75 (`legacyMode` is derived from the top-level transaction's needed
scripts only). RUL-09 is CORRECTED at finding level — its gate is real and must be
inherited — with its boundary sub-claim refuted in place.

### LEDGER

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| `ShelleyIncompleteWithdrawals` | `==` balance | neither | established | RUL-01 |
| `ShelleyWithdrawalsMissingAccounts` | set membership | — | partial | RUL-01 |
| `ConwayTreasuryValueMismatch` | `==` treasury (also per sub-transaction in Dijkstra SUBLEDGER) | neither | established | RUL-02 |
| `ConwayTxRefScriptsSizeTooBig` | `<=` 204 800 | accept | established | RUL-03 |
| `ConwayWdrlNotDelegatedToDRep` | key-hash ∧ pv ≥ 10, field is `Maybe DRep` | — | partial | RUL-04 |
| `ConwayIncompleteWithdrawals` / `WithdrawalsNotInRewardsCERTS` split | pv > 10 | — | established | RUL-05 |
| `DijkstraTxRefScriptsSizeTooBig` | `<=` `maxRefScriptSizePerTx`, batch-wide (a real protocol parameter in Dijkstra; 204 800 is only the inherited default) | accept | established | RUL-81 |
| UTXOW receives pre-CERTS `CertState` | ordering | — | established | RUL-86 |
| Phase-2-invalid skip set | `IsValid` flag | — | established | RUL-84 |

### UTXO — time, inputs, size, fee

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| `ExpiredUTxO` (Shelley `ttl`) | `ttl >= slot` | accept at equality | established | RUL-06 |
| `OutsideValidityIntervalUTxO` | `lo <= slot && slot < hi` | lower only | established | RUL-07 |
| MEMPOOL all-spent gate (above LEDGER) | `any (member utxo) inputs` | — | established (empty input set ⇒ rejected here, never reaches `InputSetEmptyUTxO`) | RUL-87 |
| degenerate / inverted interval | — | — | established | RUL-08 |
| `OutsideForecast` | unreachable — the epoch info is extended to infinity, so the predicate always accepts | — | established (no rejecting input exists) | RUL-09 |
| `InputSetEmptyUTxO` | `/= ∅` | — | established (0 / 1) | RUL-10 |
| `BadInputsUTxO` | set difference | — | established | RUL-11 |
| Dijkstra double bad-input check | two set differences | — | established | RUL-76 |
| `FeeTooSmallUTxO` | `minFee <= txFee` | accept at equality | established | RUL-12 |
| tx size = mempool wire − 1 (Alonzo–Conway); **equal** in Shelley–Mary and in Dijkstra's mempool encoding | — | — | established | RUL-13 |
| min-fee size term | `Word32 × Coin`, no rounding | — | established | RUL-14 |
| `txscriptfee` | one `ceiling` on the sum | — | established | RUL-15 |
| `tierRefScriptFee` | per-tier accumulation, one `floor`; stride and multiplier hardcoded in Conway, governance-updatable in Dijkstra | — | established | RUL-16 |
| `MaxTxSizeUTxO` | `<=` `Word32` | accept at equality | established | RUL-17 |

### UTXO — value conservation

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| `ValueNotConservedUTxO` | `==` of two `Value`s | neither | established | RUL-18 |
| same-tx register/deregister refund | uses `ppKeyDeposit` | — | established | RUL-19 |
| pool deposit deduplication | distinct-id set size | — | established | RUL-20 |
| stake-key deposit count | per-certificate count, **no** deduplication | — | established | RUL-107 |
| Conway proposal + DRep deposits | `count × parameter`, count of **distinct** `OSet` members; a duplicate proposal is a decoder rejection | — | established | RUL-21 |
| Dijkstra batch-wide conservation | `==`, batch-wide | neither | established | RUL-77 |
| Dijkstra legacy-mode second check | `==`, post-subs `PState` | neither | established | RUL-77 |

### UTXO — outputs

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| Shelley `OutputTooSmallUTxO` | `coin < minUTxOValue` | accept at equality | established | RUL-22 |
| Mary `OutputTooSmallUTxO` | `pointwise (<)` — vacuous for multi-asset; Allegra reduces to RUL-22 | accept at equality (ada-only) | established | RUL-23 |
| Alonzo `OutputTooSmallUTxO` | `not (pointwise (>=))` | accept at equality | established | RUL-24 |
| Babbage+ `BabbageOutputTooSmallUTxO` | `not (pointwise (>=))`, `(160+size)×cpb` | accept at equality | established | RUL-25 |
| `OutputTooBigUTxO` | `serSize > maxValSize` | accept at equality | established | RUL-26 |
| `isMultiAssetSmallEnough` | `44a + 28p <= 65535`, enforced by the **decoder** | accept at equality | established | RUL-26 |
| `OutputBootAddrAttrsTooBig` | `> 64` | accept at equality | established | RUL-27 |
| `WrongNetwork` / `WrongNetworkWithdrawal` / `WrongNetworkInTxBody` | `/=` / `==`; **seven** network predicates across four rules in Dijkstra | — | established | RUL-28 |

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
| `ExUnitsTooBigUTxO` | `pointwise (<=)`, both components; **top-level only** in Dijkstra | accept at equality | established | RUL-37 |
| `ExUnits` decoder | version-branched from decoder version 12 | — | established | RUL-108 |
| `BabbageNonDisjointRefInputs` | `∩ = ∅`, phase-1 at pv 9–10 only; from pv 11 the same requirement moves into PlutusV3+ context translation | — | established | RUL-38 |

### UTXOS

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| `ValidationTagMismatch` | script result vs `IsValid` flag | — | **UNVERIFIED**, and out of this file's scope — belongs to `05-plutus-ledger-integration.md`. Smallest next check: read `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:201-221` together with the `whenFailureFree` suppression of RUL-83 — the two interact, and the interaction is the finding | RUL-83, RUL-98 |
| `CollectErrors` / `BadTranslation` filtering | Alonzo filters, Babbage+ does not | — | covered by `UTX-30` | — |
| phase-2-invalid fee = net collateral | — | — | established | RUL-31 |
| `whenFailureFree` gating of script evaluation | — | — | covered by `UTX-04`; the inherited-`Failing` mechanics are established | RUL-83 |
| Plutus evaluation is `lblStatic` | skipped on mempool re-application | — | established | RUL-98 |
| PPUP before vs. after script evaluation | Alonzo after, Babbage before | — | established | RUL-97 |

### UTXOW

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| metadata four-way case | `==` hash, `validateTxAuxData` | — | established | RUL-39 |
| `MIRInsufficientGenesisSigsUTXOW` | `|genSig| >= quorum` | accept at equality | established | RUL-40 |
| `MissingScriptWitnessesUTXOW` / `ExtraneousScriptWitnessesUTXOW` | set differences; emission order **reverses** at Babbage | — | established | RUL-41 |
| native-script validation scope (all vs needed) | era-dependent | — | established | RUL-41 |
| `PPViewHashesDontMatch` → `ScriptIntegrityHashMismatch` | `==`, pv < 11 vs ≥ 11 | — | established | RUL-42 |
| `ExtraRedeemers` / `MissingRedeemers` | symmetric difference, non-native only | — | established | RUL-43 |
| `MissingRequiredDatums` / `NotAllowedSupplementalDatums` / `UnspendableUTxONoDatumHash` | set differences | — | **not analysed** — RUL-43's evidence quotes only `redeemersNeeded`, not the three-way partition; this row previously over-claimed (RUL-111 b) | — |
| `InvalidWitnessesUTXOW` / `MissingVKeyWitnessesUTXOW` | signature verification / set difference | — | covered by `UTX-31`, `UTX-32`, `UTX-33` | — |

### CERT / DELEG / POOL

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| `MIRCertificateTooLateinEpochDELEG` | `slot < tooLate` | reject at equality | established | RUL-44 |
| `InsufficientForInstantaneousRewardsDELEG` | `required <= available` | accept at equality | established | RUL-45 |
| `MIRProducesNegativeUpdate` / `MIRNegativesNotCurrentlyAllowed` | `all (>= 0)` | accept at 0 | established | RUL-45 |
| `MIRNegativeTransfer` | `coin >= 0` | accept at 0 | established | RUL-46 |
| `InsufficientForTransferDELEG` | `coin <= available` | accept at equality | established | RUL-46 |
| `StakeKeyNonZeroAccountBalanceDELEG` (Conway: `StakeKeyHasNonZeroAccountBalanceDELEG`, tag 4, runs **after** the refund check) | `balance /= 0`, only if registered | accept at 0 | established | RUL-47 |
| `StakeKeyNotRegisteredDELEG` | account membership | — | established | RUL-47 |
| `StakePoolCostTooLowPOOL` | `cost >= minPoolCost` | accept at equality | established | RUL-48 |
| `StakePoolRetirementWrongEpochPOOL` | `cEpoch < e && e <= limit` | upper only | established (both sides) | RUL-49 |
| `PoolMedataHashTooBig` | `<= 32`, pv > **(4,0)** | accept at equality | established (REFUTED and corrected: the gate is `natVersion @4`) | RUL-50 |
| `WrongNetworkPOOL` | `==`, pv > 4 | — | **not analysed** — it is not mentioned in RUL-50's evidence; this row previously over-claimed (RUL-111 c) | — |
| `VRFKeyHashAlreadyRegistered` | map membership, pv > 10; `||` binds tighter than `?!` | — | established — **settled**, was UNVERIFIED | RUL-94 |
| epoch arithmetic wraps (`addEpochInterval`, `binOpEpochNo`) | `Word64`, modular | — | established; provenance **settled** (CHaP `cardano-slotting-0.2.1.0`) | RUL-51 |
| `computeDRepExpiry` consumer | stored expiry, dormant-epoch subtraction skipped at pv 9 | — | established | RUL-106 |
| POOLREAP retirement | `v == e`, not `v <= e` | — | established | RUL-95 |
| PPUP `PPUpdateWrongEpoch` | `slot < firstSlotNextEpoch − 2 × stabilityWindow`, then an exact epoch `==` | reject at equality | established | RUL-89 |
| PPUP `NonGenesisUpdatePPUP` / `PVCannotFollowPPUP` | subset test / first offender | — | established | RUL-90 |
| `votedFuturePParams` size guard | strict `<`, silent discard | — | established | RUL-91 |
| NEWPP `updatePpup` | all-or-nothing, silent | — | established | RUL-92 |
| epoch-boundary MIR | intersect-then-check, pots independent | — | established | RUL-93 |
| ten rules with `PredicateFailure = Void` | no failure is expressible | — | established | RUL-96 |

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
| `MalformedProposal` (`ppuWellFormed`) | **twelve** `/= 0` clauses (ten ungated, two version-gated) plus non-emptiness; Dijkstra's set differs | reject at 0 | established | RUL-61 |
| `ProposalCantFollow` (`pvCanFollow`) | exactly two successors; `preceedingHardFork` has two live-version overrides | — | established | RUL-62 |
| `VotingOnExpiredGovAction` | `curEpoch <= gasExpiresAfter` | accept at equality | established | RUL-63 |
| `UnelectedCommitteeVoters` | pv > 10 in GOV; the same check is a MEMPOOL soft rejection at pv ≤ 10 | — | established | RUL-64 |
| `DisallowedVotesDuringBootstrap` / `DisallowedProposalDuringBootstrap` | pv == 9 | — | established | RUL-65 |
| `InvalidGuardrailsScriptHash` | `==` of `StrictMaybe ScriptHash` | — | established | RUL-66 |
| `ProposalReturnAccountDoesNotExist` | account membership, pv ≥ 10 | — | established | RUL-67 |
| `TreasuryWithdrawalReturnAccountsDoNotExist` | account membership, pv ≥ 10 | — | established | RUL-67 |
| `TreasuryWithdrawalsNetworkIdMismatch` / `ProposalProcedureNetworkIdMismatch` | `/=` / `==` network | — | **not analysed** — they are not mentioned in RUL-58's evidence; this row previously over-claimed (RUL-111 d) | — |
| `DisallowedVoters` (`isDRepVotingAllowed` etc.) | action-type table | — | **UNVERIFIED**, and out of this file's scope — belongs to `04-conway-governance.md`. Smallest next check: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:452-532`, one vector per (voter role × action type) cell, with the pv-9 `def` reset of RUL-68 applied | RUL-65, RUL-68 |
| `VotersDoNotExist` | `internVoter` failure | — | partial | RUL-64 |
| `InvalidPrevGovActionId` | `proposalsAddAction` ancestry | — | **UNVERIFIED**, and out of this file's scope — belongs to `04-conway-governance.md`. Smallest next check: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Proposals.hs`; the `Nothing` case of `proposalsAddAction` has several distinct causes and needs one vector each | RUL-58 |

### RATIFY

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| committee / DRep / SPO acceptance | `ratio >= threshold`; the zero short circuit is a redundant optimisation | accept at equality | established | RUL-68 |
| RATIFY committee electorate | the running `EnactState`, not the epoch's committee | — | established | RUL-109 |
| `pv` in the SPO ratio | `ensProtVerL` of the running `EnactState` | — | established | RUL-110 |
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
| `rsDelayed` / `delayingAction` | boolean table, one of five ratification conjuncts | — | established (the table is now quoted in RUL-71's Behaviour; it was **not** in its evidence block — RUL-111 a) | RUL-71 |
| action ordering (`reorderActions`) | `actionPriority` 0…6 | — | established | RUL-72 |

### Dijkstra sub-transaction rules

| Predicate / failure | Comparison | Inclusive side | Boundary | Finding |
| --- | --- | --- | --- | --- |
| `legacyMode` | any language `<= PlutusV3` among the **top-level transaction's needed** scripts | — | established (REFUTED and corrected: it is not batch-wide) | RUL-75 |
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
| SUBENTITIES withdrawal checks | `originalAccounts` **and** current accounts | — | **UNVERIFIED**, partly addressed — the relocated network checks are covered by RUL-28 and the withdrawal validators by RUL-78, but the two-lookup boundary at `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubEntities.hs:257-294` (`validateMissingOriginalAccountsInWithdrawals` versus `validateMissingAccountsInWithdrawals`) still has no vector | RUL-28, RUL-78 |
| SUBCERT / SUBDELEG / SUBGOVCERT / SUBPOOL | delegate to the Conway forms | — | **UNVERIFIED** — `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubCert.hs`, `SubDeleg.hs`, `SubGovCert.hs`, `SubPool.hs`; assumed identical to RUL-44 … RUL-57 but read in neither the first pass nor the 2026-09-07 review | — |

### Cross-cutting

| Concern | Boundary | Finding |
| --- | --- | --- |
| almost no short-circuiting, with three `IfFailureFree` exceptions; multi-failure sets | established (orderings DERIVED, not observed) | RUL-83 |
| phase-2-invalid skip set | established | RUL-84 |
| static (`runTestOnSignal`) checks skipped on re-application | established | RUL-85, RUL-98, RUL-99 |
| UTXOW sees pre-CERTS `CertState` | established | RUL-86 |
| `Word64` epoch arithmetic wraps | established (provenance settled) | RUL-51 |
| predicate-failure CBOR tag drift across eras | established | RUL-100, RUL-101, RUL-102, RUL-103, RUL-104 |
| `error "Impossible"` translation arms outside SUBUTXO | established | RUL-105 |
| catalogue hygiene: over-claimed summary rows, count drift, provenance-only `Verified` lines | established | RUL-111, RUL-112, RUL-113 |

### Count

- **113 findings**, `RUL-01` … `RUL-113`, contiguous and without duplicates.
- Verification verdicts, all dated 2026-09-07: **24 CONFIRMED**, **60 CORRECTED**,
  **2 REFUTED** (RUL-50, RUL-75) over `RUL-01 … RUL-86`; **27 NEW** (`RUL-87 … RUL-113`)
  raised by the same review from its Gaps section. RUL-71 is CONFIRMED with additions only.
  Every `Deviation` label on `RUL-87 … RUL-113` was assigned by the applier to keep the
  bullet counts equal and has **not** been graded by the deviation pass; each such finding
  says so in its `Verified` field.
- Of `RUL-01 … RUL-86`, **81** carry both straddling values as concrete numbers or as two
  adjacent categorical cases. RUL-09 is the exception created by this review: it has no
  rejecting input at all, because the predicate is unreachable.
- **UNVERIFIED, still open: 4 table rows.** `ValidationTagMismatch` (UTXOS) belongs to
  `05-plutus-ledger-integration.md`; `DisallowedVoters` (GOV) and `InvalidPrevGovActionId`
  (GOV) belong to `04-conway-governance.md`; the Dijkstra SUBENTITIES two-lookup boundary
  and the SUBCERT/SUBDELEG/SUBGOVCERT/SUBPOOL family remain unread. Each row names the
  smallest next check.
- **UNVERIFIED, settled by this review: 5 items.** The `VRFKeyHashAlreadyRegistered` table
  row (now RUL-94); the provenance of `addEpochInterval` inside RUL-51 (CHaP
  `cardano-slotting-0.2.1.0` = `IntersectMBO/cardano-base` rev
  `a02ed49194501620f03b2f868aabd5a48ebde937`); the negative-`Coin` decodability question
  inside RUL-60; the `bal == hi - 1` / `bal == hi` assertion question inside RUL-80; and
  RUL-09's `OutsideForecast` boundary, settled as a refuted sub-claim. **No in-finding
  UNVERIFIED marker remains.** RUL-37's Dijkstra batch-ExUnits question is recorded as
  UNVERIFIABLE from this tree, not UNVERIFIED.
- **4 table rows were demoted** from "established"/"partial" to "not analysed" because they
  attributed claims to evidence blocks that do not contain them: the
  `MissingRequiredDatums` trio, `WrongNetworkPOOL`,
  `TreasuryWithdrawalsNetworkIdMismatch`/`ProposalProcedureNetworkIdMismatch`, and — now
  repaired rather than demoted — `rsDelayed`/`delayingAction`. See RUL-111.
- **6 caveats survive into the verdicts** and are recorded in the findings they belong to,
  not only here: RUL-09's consensus-supplied `Globals.epochInfo` assumption (not proven from
  the ledger tree); RUL-51's `cardano-slotting` version resolution (from CHaP and the nix
  store, not from a `cabal build` plan); RUL-37's `measures` version gap (read at 0.1.0.1,
  nix builds 0.1.0.3); the scope of every "NONE" claim (header note, and RUL-111); RUL-37's
  Dijkstra batch-ExUnits gap (UNVERIFIABLE from this tree); and the derived-not-observed
  status of every failure-ordering claim (RUL-54, RUL-83).
