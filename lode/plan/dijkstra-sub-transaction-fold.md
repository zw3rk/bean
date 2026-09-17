---
type: Plan
title: "Dijkstra sub_transactions — the cross-module apply increment (D-series)"
---

# Dijkstra `sub_transactions` (body key 23) — the fold

The increment `DijkstraLedgerValidator.validateWithSubTransactions` names when it says
*"the view is read-only throughout — this validator only decides; applying the aggregate
UTxO change is the cross-module D-series increment"*
(`ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:478-480`).

bean **decides** key 23 and **folds** it nowhere. Every apply path in the tree is
parent-only, and `ConwayTx.java:533` hard-throws on the key. Previously catalogued as
**AR3-08** (`lode/reports/2026-08-19-full-codebase-adversarial-review-third-pass-4847b3415.md:200-217`,
High) and as the documented gap at `node-app/.../replay/MultiEraReplay.java:75`; deferred at
`lode/plan/ledger-dijkstra-plan.md:131`. This document is the specification that closes it.

**Scope:** design only. Containment (stopping the live wedge) is a separate, concurrent
change and owns `ledger-conway/.../ConwayBlockBody.java`.

---

## 0. Executive summary

1. **Sub outputs key under the SUB body's own TxId** — proven, not inferred, from
   `txouts` / `txIdTxBody` (§1.2). Attributing them to the parent would silently diverge the
   chain the first time anyone spends a sub output.
2. **Sub levels run before the parent, sequentially, in wire order** (§1.1).
3. **Only the parent carries a fee**; conservation is **aggregate**, checked once at the
   parent, never per level (§1.4, §1.5).
4. **The seam already exists and needs no new dependency edge.** `consensus` and
   `ledger-dijkstra` are both **layer 4** and the ADR-0009 gate forbids equal-layer edges in
   *any* scope, so option (a) is out. The projection type is a `ledger-conway` (layer 3)
   type both sides already depend on, so options (b) and (c) collapse into one design (§2).
5. **Nine apply surfaces** must learn the rule; four of them are on a live producer's
   consensus fold (§3).
6. The pinned-divergence test flips by **naming the sub level's own id independently** —
   not by relaxing an assertion (§4.2).

---

## 1. The fold semantics, pinned to upstream

**Authority.** `IntersectMBO/cardano-ledger` @ `9edd1c664054803348e5f9edfa13529e4e844284`
(2026-07-05) — the commit `PinnedCddl.COMMIT` already names
(`ledger-dijkstra/.../PinnedCddl.java:61`) and, per `lode/plan/ledger-dijkstra-plan.md:14-16`,
**the deployed Musashi `cabal.project` pin**. So these are the semantics magic-164 itself runs.

The source is available locally at `/Users/angerman/Projects/iohk/cardano-ledger`
(the pin is a real object there; it is *not* an ancestor of that checkout's HEAD, so read it
with `git show <pin>:<path>`). Every claim below is **measured** from that tree unless it is
explicitly labelled *inference*.

Paths are relative to the cardano-ledger root;
`D/` abbreviates `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra`.

### 1.1 Ordering — sub levels first, sequential, wire order

`D/Rules/Ledger.hs:362-387` (`dijkstraLedgerTransition`):

```haskell
  let originalUtxo = utxosUtxo (ledgerState ^. lsUTxOStateL)      -- :370
      subStAnnTxs  = subTransactionsStAnnTx stAnnTx
  -- Process all subtransactions first                             -- :373 (upstream comment)
  LedgerState utxoStateAfterSubLedgers certStateAfterSubLedgers <-
    trans @(EraRule "SUBLEDGERS" era) $ TRC (SubLedgerEnv … originalUtxo (tx ^. isValidTxL)
                                            , ledgerState, subStAnnTxs)              -- :375-387
```

The parent's own CERTS / GOV / UTXOW run strictly after, at `:393` onward.

`D/Rules/SubLedgers.hs:128-135` is the fold itself:

```haskell
dijkstraSubLedgersTransition = do
  TRC (env, ledgerState, subTxs) <- judgmentContext
  foldM (\ls subTx -> trans @(EraRule "SUBLEDGER" era) $ TRC (env, ls, subTx)) ledgerState subTxs
```

`type Signal (SUBLEDGERS era) = [StAnnTx SubTx era]` (`:113`) and
`type State (SUBLEDGERS era) = LedgerState era` (`:112`) — the **whole** LedgerState is
threaded level to level, so the fold is genuinely sequential, not a parallel union.

**Order is the wire order.** The parent body's field is
`dtbrSubTransactions :: !(OMap TxId (Tx SubTx era))` (`D/TxBody.hs:184`), and
`libs/cardano-data/src/Data/OMap/Strict.hs:83` documents `OMap` as *"a general-purpose
finite, **insert-ordered**, map"* (`data OMap k v = OMap { omSSeq :: !(StrictSeq k), omMap :: !(Map k v) }`,
`:92-95`). bean's `SubTransaction.decodeOrderedSet` already returns the wire-ordered list
and already rejects duplicates, matching the `OSet`/`OMap` distinctness rule
(`ledger-dijkstra/.../SubTransaction.java:82-110`).

**Depth is exactly two.** `DijkstraSubTxBodyRaw` (`D/TxBody.hs:189-209`) has **no**
`subTransactions` field — sub bodies cannot nest. bean already pins this
(`DijkstraTxTest#rejectsNestedSubTransaction`, `:686`).

### 1.2 TxId — **sub outputs key under the SUB body's own id** (decisive; proven)

This is the question that, answered wrong, silently diverges the chain. It is settled by a
four-link chain, each link read at the pin:

1. `D/Rules/SubUtxo.hs:265-276` — the sub level's UTxO write:

   ```haskell
   if isValid
     then do
       newState <- Shelley.updateUTxOStateNoFees pp utxoState txBody certState …   -- :268
       pure $ newState & utxosDonationL <>~ txBody ^. treasuryDonationTxBodyL      -- :276
     else pure utxoState                                                           -- :278
   ```

   where `txBody = tx ^. bodyTxL` of the **sub** transaction (`:235-237`).

2. `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:604-621` — note the signature
   is level-polymorphic (`TxBody l era`, `:613`), unlike `updateUTxOState`'s `TxBody TopTx era` (`:592`):

   ```haskell
   updateUTxOStateNoFees pp utxos txBody certState govState … = do
     let … !utxoAdd = txouts txBody   -- These will be inserted into the UTxO   -- :621
   ```

3. `libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:146-158`:

   ```haskell
   txouts :: forall era l. EraTxBody era => TxBody l era -> UTxO era
   txouts txBody = UTxO $ Map.fromList
       [ (TxIn transId idx, out) | (out, idx) <- zip (toList $ txBody ^. outputsTxBodyL) [minBound ..] ]
     where transId = txIdTxBody txBody           -- :158
   ```

4. `libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:655-656`:

   ```haskell
   txIdTxBody :: EraTxBody era => TxBody l era -> TxId
   txIdTxBody = TxId . hashAnnotated
   ```

`hashAnnotated` over the **sub body's own annotated bytes**. There is no parent id anywhere
on this path.

**Independent corroboration.** The parent's field is an `OMap` *keyed by* `TxId`
(`D/TxBody.hs:184`) whose key function is `toOKey = txIdTxBody` (`Core.hs:718`) — upstream's
own identity for a sub-transaction is its own body hash. And `TotalDeposits` is emitted under
`hashAnnotated txBody` of the sub body (`SubUtxo.hs:273`).

**Stability across drift.** `Ledger.hs` / `SubLedger.hs` / `SubUtxo.hs` have all moved
substantially between the pin and that checkout's HEAD (212 / 189 / 58 changed lines), but
`State/UTxO.hs:158` still reads `transId = txIdTxBody txBody` at HEAD. The keying convention
is not a pin artefact.

**bean already computes this id correctly.** `DijkstraTx.decodeBody` sets
`byte[] txId = Blake2b.hash256(body)` over the original bytes (`DijkstraTx.java:270`), and
each `SubTransaction.body()` is decoded from its own `rawBody`. The **hazard** is the
re-projection: `DijkstraTx.java:388-391` warns that the Conway-shaped remainder handed to
`ConwayTx.decodeBody` has a *different* hash and that *"its own txid is over this
re-projection and is NOT authoritative — `DijkstraTransaction.txId()` overrides it."* Any
fold that reaches for `ConwayTx.txId(...)` of a projected body gets the wrong id.

### 1.3 Which effects a sub level may carry

Measured from `D/TxBody.hs:189-209` (`DijkstraSubTxBodyRaw`) — the exhaustive field list:

| Effect | Sub level? | Evidence |
|---|---|---|
| spend inputs, reference inputs, outputs | **yes** | `dstbrSpendInputs`, `dstbrReferenceInputs`, `dstbrOutputs` |
| **certificates** | **yes**, and they apply | `dstbrCerts`; folded by SUBCERTS, `SubLedger.hs:259-267` |
| **withdrawals** | field present, **never drained** | `dstbrWithdrawals`; see §1.6 |
| **mint** | **yes** | `dstbrMint`; enters aggregate conservation via `burnedMultiAssets` (`D/UTxO.hs:256-259`) |
| **governance** (votes + proposals) | **yes**, and they apply | `dstbrVotingProcedures`, `dstbrProposalProcedures`; SUBGOV at `SubLedger.hs:268-287` |
| **treasury donation** | **yes** | `dstbrTreasuryDonation`; `SubUtxo.hs:276` |
| current treasury value | yes (a check, not an effect) | `dstbrCurrentTreasuryValue`; `SubLedger.hs:255` |
| guards / required-top-level-guards | yes | `dstbrGuards`, `dstbrRequiredTopLevelGuards` |
| direct deposits, account balance intervals | yes (network-id check only at the pin) | `dstbrDirectDeposits`, `dstbrAccountBalanceIntervals` |
| **fee** | **NO** | no `Fee` field at sub level; `dtbrFee` is top-only (`:173`) |
| collateral (inputs / return / total) | **NO** | `dtbrCollateralInputs/Return/TotalCollateral` top-only (`:166-170`) |
| nested `sub_transactions` | **NO** | top-only (`:184`) |

bean's decoder already matches this set exactly, key for key
(`ledger-dijkstra/.../DijkstraTx.java:63-64` — *"sub level (SSubTx): keys
0,1,3,4,5,7,8,9,11,14,15,18,19,20,21,22, 24, 25, 26 — NO 2 (fee), NO 13/16/17 (collateral),
NO 23"*). **The claim in the task is verified.**

**Sub-level GovActionIds key under the sub body's id too**: `SubLedger.hs:270` builds
`Conway.GovEnv (txIdTxBody txBody) …` from the sub body. Same rule as §1.2.

**The SUBLEDGER sub-order is CERTS → GOV → UTXOW** (`SubLedger.hs:259, 268, 288`), and
SUBUTXO is handed the **pre-SUBCERTS** `certState` (`:291`), which is what its deposit/refund
arithmetic (`certsTotalDepositsTxBody` / `certsTotalRefundsTxBody`, `Utxo.hs:627-629`) reads.

### 1.4 The fee lives only at the parent

`Shelley/Rules/Utxo.hs:602-603` is explicit:

> `-- | Like 'updateUTxOState', but does not collect fees. This is used for sub-transactions where fees are not applicable.`

`updateUTxOState` (the parent's, via `Babbage.updateUTxOStateByTxValidity` at
`D/Rules/Utxo.hs:421`) adds `txBody ^. feeTxBodyL` to `utxosFees` (`Utxo.hs:597-600`);
`updateUTxOStateNoFees` does not (`:634`, `utxosFees = utxosFees`). A sub body cannot even
carry key 2. In bean's projection a sub level's `conway.fee()` is 0, so the rule is
**"do not sum a level's fee; take the parent's"** — and the safest implementation is to take
the fee from the parent level explicitly rather than rely on the 0 default.

### 1.5 Conservation is aggregate, and checked exactly once

`D/Rules/Utxo.hs:381` — in the **parent's** UTXO rule:

```haskell
  {- consumed pp utxo₀ txb = produced pp certState txb -}
  runTest $ Shelley.validateValueNotConservedUTxO pp originalUtxo certState txBody
```

For `l ~ TopTx` the era's `getConsumedValue` / `getProducedValue` resolve to the **aggregate**
forms (`D/UTxO.hs:128-130`):

```haskell
getConsumedDijkstraValue … = withBothTxLevels txBody
    (\top -> txBodyConsumedValue top <> subTransactionsConsumedValue top)   -- :77-90
    txBodyConsumedValue
dijkstraProducedValue pp isRegPoolId txBody =
    conwayProducedValue pp isRegPoolId txBody
      <> foldMap' (getProducedValue pp isRegPoolId . view bodyTxL) (txBody ^. subTransactionsTxBodyL)  -- :101-105
dijkstraSubTxProducedValue pp isRegPoolId txBody =           -- :256-259, FEE-FREE
    sumAllValue (txBody ^. outputsTxBodyL)
      <> inject (getTotalDepositsTxBody pp isRegPoolId txBody <> txBody ^. treasuryDonationTxBodyL)
      <> burnedMultiAssets txBody
```

Note there is **no** conservation check inside `dijkstraSubUtxoTransition` at all.
`DijkstraLedgerValidator`'s javadoc description of this is accurate and its
`requireAggregateConservation` already implements it.

**Consequence for the fold, and it is the trap:** an individual level does **not** conserve.
Any fold site that asserts per-transaction conservation (e.g. `MultiEraReplay`'s Phase 4,
`ValueConservation.isConserved`, `node-app/.../replay/MultiEraReplay.java:378-381`) must be
taught to check the hierarchy as one unit, or it will reject every legal hierarchy.

### 1.6 Interaction between per-level transitions and the aggregate

Four rules, all measured:

- **Existence is checked against the constant pre-hierarchy view.**
  `SubUtxo.hs:252` — `validateBadInputsUTxO originalUtxo (inputs ∪ refInputs)`, where
  `originalUtxo` is captured once at `Ledger.hs:370` and passed unchanged to every level and
  to the parent's UTXOW (`Ledger.hs:452`). So **no level may spend another level's output** —
  not a sibling's, and not, in the parent's case, a sub's (`D/Rules/Utxo.hs:367`).
- **Double-spend is blocked against the threaded view.** `SubUtxo.hs:253` —
  `validateBadInputsUTxO (utxosUtxo utxoState) inputs`, and the parent's mirror at
  `D/Rules/Utxo.hs:370`, `validateBadInputsUTxO (utxosUtxo utxos) inputs`.
- bean already reproduces both exactly, and pins them
  (`DijkstraSubLedgerOrderingTest`, `Regression_dijkstra_subledger_ordering`,
  `DijkstraLedgerValidatorTest#rejectsCrossLevelDoubleSpend`).
- **Therefore the UTxO half of the fold is order-independent** *given* that DECIDE has already
  rejected chaining and double-spend: each level removes inputs that existed pre-block and adds
  outputs under its own fresh id, and the sets are disjoint. *This is an inference, but a
  narrow and checkable one — and it is not a licence to fold out of order:* the **cert and
  governance halves are order-dependent** (`certState` is threaded through `foldM`), so the
  fold must still run sub levels in wire order, then the parent.

**`is_valid` gates the sub levels' UTxO effects on the PARENT's flag.**
`Ledger.hs:384` passes `(tx ^. isValidTxL)` into `SubLedgerEnv`; `SubLedger.hs:291` forwards it
to `SubUtxoEnv`; `SubUtxo.hs:265-278` returns the state unchanged when it is false. So a
parent with `is_valid = false` produces **no** UTxO or donation effect at any level, and only
the parent's collateral is consumed (`D/Rules/Utxo.hs:421`, `Babbage.updateUTxOStateByTxValidity`).

**Two upstream asymmetries that bean must NOT reproduce blind — see §6.**

1. **Sub-level withdrawals are validated but never drained.** At the pin, `drainAccounts`
   occurs exactly once in the entire Dijkstra era — `Ledger.hs:417`, the parent
   (`git grep -n drainAccounts <pin> -- eras/dijkstra/` returns that single line).
   `SubLedger.hs:257` runs `Conway.validateWithdrawalsDelegated` but the rule's result is
   `& lsCertStateL .~ certStateAfterSubCerts` (`:298`) with no drain, and
   `testIncompleteAndMissingWithdrawals` appears only at `Ledger.hs:408`. Yet a sub level's
   withdrawal **does** count toward aggregate `consumed` (via `getConsumedMaryValue`). bean
   already refuses sub-level withdrawals fail-closed
   (`DijkstraLedgerValidator.java:524`, `Regression_204_subtx_withdrawal_fails_closed`).
   **Keep that refusal.** Do not fold sub withdrawals.
2. **Sub-level certs and governance survive an `is_valid = false` parent.** `SubLedger.hs`
   runs SUBCERTS (`:259`) and SUBGOV (`:268`) unconditionally — `topIsValid` reaches only
   SUBUTXO — and `Ledger.hs`'s invalid branch returns
   `(utxoStateAfterSubLedgers, certStateAfterSubLedgers)`, carrying both forward. This is
   cited, not inferred, but it reads like an upstream defect. It is **currently unreachable in
   bean** (a hierarchy needing phase-2 carries a guarding redeemer or Plutus V4, which
   `DijkstraLedgerValidator` defers wholesale), so it must stay in the explicit deferral set,
   not be implemented from this reading.

---

## 2. The seam

### 2.1 Option (a) — `consensus → ledger-dijkstra`: **rejected, and it is not close**

`config/architecture/module-layers.tsv` places **`consensus` at layer 4** and
**`ledger-dijkstra` at layer 4**. The rule in that file's header is explicit: *"For every
direct PRODUCTION project edge a -> b: layer(a) > layer(b), strictly. **Equal layers may not
depend on each other.**"* `scripts/check-dependency-direction.sh` rule **R4** enforces it, and
`runtimeOnly` does not help — R4 classifies a scope as "test" only if the configuration name
matches `*[Tt]est*`, so a `runtimeOnly` edge is a production edge.

The gate is green today (`PASS: dependency direction (18 projects, 71 edges: 53 production,
13 test) — ADR-0009`). Adding the edge means renumbering: `consensus` 4→5, which collides with
`node-diagnostics` at 5, cascading to `node-app` 6→7 and `benchmark` 7→8 — a table-wide
re-layering of published family artefacts, recorded against ADR-0009. And it is wrong on the
merits: it makes the era-agnostic consensus layer depend on one specific era, which is what
ADR-0012 §Decision-2 exists to prevent (*"Conway and Dijkstra are sibling implementations of
the same interfaces"*, `lode/decisions/0012-era-agnostic-architecture.md`).

The plan's phrase about "consensus depends on it" was **not** found; what the plan actually
records is the opposite arrangement — `LeiosEbApplicator.TxApplier<S>`'s javadoc
(`consensus/.../leios/LeiosEbApplicator.java:29-31`) says it exists so it *"composes with the
real validator (`S` = the UTxO store, applier = the Dijkstra phase-1 validator) once
`ledger-dijkstra` lands — without a rewrite."*

### 2.2 Options (b) and (c) are the same design — **recommended**

The projection the fold needs is expressible entirely in **`ledger-conway`** types
(layer 3). Both `consensus` (4) and `ledger-dijkstra` (4) already depend on it downward
(`api(project(":ledger-conway"))` in both build files). So "a narrow interface in
`ledger-conway` that `ledger-dijkstra` implements" (c) and "inject a per-level projection from
node-app" (b) are one thing: **the interface lives in `ledger-conway`, the implementation in
`ledger-dijkstra`, the injection happens in `node-app` (layer 6), and `consensus` consumes it
through the interface.** Zero new edges. The gate stays green with no table change.

This is exactly the `AdmissionRules` precedent, which is the newest and most on-point seam in
the tree (uncommitted, `ledger-conway/.../AdmissionRules.java`, implemented by
`LedgerValidator`, consumed by `DijkstraLedgerValidator.requireLevelAdmissionRules`). Its own
javadoc states the rationale verbatim: *"the seam lives here, in the module that owns the
rules and that `ledger-dijkstra` already depends on; no new module, no new dependency edge."*

### 2.3 The interface

The shape is dictated by what the consumers already take.
`UtxoBlockDiff.ofValidTx(byte[] txId, List<Transaction.Input> inputs, List<byte[]> rawOutputs)`
(`consensus/.../utxo/UtxoBlockDiff.java:216`) is **already the per-level form** — its javadoc
even says *"for a Dijkstra tx pass `DijkstraTransaction.txId()`"* (`:202`). The seam is that
triple, plus the typed `Transaction` the σ / cert / gov folds need.

```java
// ledger-conway (layer 3) — new file, no new dependency
public interface TxLevelProjection {

  /**
   * The fold-ordered levels of one transaction body: sub levels first, in wire order,
   * then the parent last. Never empty. A transaction with no sub-transactions — every
   * Conway transaction, and every Dijkstra transaction without body key 23 — projects
   * to exactly one level: itself.
   */
  List<TxLevel> levelsOf(byte[] rawBody);

  /**
   * One level. {@code txId} is the canonical Blake2b-256 over THAT level's own original
   * body bytes (cardano-ledger State/UTxO.hs:158 + Core.hs:656 — a sub level's outputs
   * key under the sub body's id, never the parent's). {@code feeBearing} is true for the
   * parent only (Shelley Rules/Utxo.hs:602 — sub levels use updateUTxOStateNoFees).
   */
  record TxLevel(byte[] txId, Transaction tx, List<byte[]> rawOutputs, boolean feeBearing) {}

  /** The Conway identity: one level, the transaction itself. The default everywhere. */
  TxLevelProjection CONWAY = …;
}
```

Notes on the shape:

- **`CONWAY` is the inert default**, following the `ClosureResolver.NONE` idiom
  (`node-app/.../EbFoldingBlockSink.java:181-186`, defaulted at `:505`). Every existing
  construction site keeps working with zero wiring, and a fold site that is never handed the
  Dijkstra projection behaves exactly as it does today. This is what makes the rollout
  incremental rather than a flag day.
- **`rawOutputs` must be raw CBOR**, not `tx.outputs()`: `UtxoBlockDiff` stores verbatim bytes
  so a served entry is byte-identical (`UtxoBlockDiff.java:208-210`).
- **`feeBearing` is explicit** rather than inferred from `tx.fee() == 0`, so a fold site can
  never accidentally double-count or drop a fee (§1.4).
- The implementation is a two-line delegation to code that already exists:
  `DijkstraLedgerValidator.conwayProjection` is `withGuards(decoded.body())`
  (`DijkstraLedgerValidator.java:345-347`), and `withGuards` already rebuilds the Conway
  `Transaction` **with `body.txId()`** — the correct Dijkstra id — at `:975-1007`. Applied to
  `sub.body()` it yields the sub level's own id for free. The public entry point becomes
  `conwayLevels(DecodedTransaction) → List<TxLevel>`, and the existing
  `conwayProjection` stays as the parent-only accessor its current callers want.

### 2.4 Precondition the containment change must satisfy

`ConwayTx.java:533` is a bare `default -> throw new IllegalStateException("unknown
transaction_body key " + key)` — there is no `case 23`. The fold cannot be reached at all
until the decode stops throwing, and `ConwayBlockBody.decodeNonSegregated` (`:362`) routes
Dijkstra bodies straight into that strict Conway decoder.

The contract the fold needs is minimal: **each block transaction's original body bytes must
survive decode**. They already do (`bt.bodyBytes()`), so the projection can re-derive levels
without Conway learning anything about key 23.

Two ways to get there, and the choice belongs to the containment owner:

- **Preferred (structural).** Era-dispatch the body decode. `decodeNonSegregated` is only ever
  used for Dijkstra blocks (`ConwayShapedBody.java:65`), so routing it through a Dijkstra-aware
  body decoder keeps Conway strict — which is the ADR-0012 arrangement and preserves the
  property that a genuine Conway block carrying key 23 is still rejected.
- **Acceptable (tactical).** Teach `ConwayTx.decodeBody` to tolerate-and-preserve key 23 under
  an explicit era/prototype flag, the way it already threads `preConway`.

**Do not** make Conway silently skip unknown keys. That would turn every future era key into
an accept-what-the-network-rejects hazard, which is precisely the failure
`DijkstraTx.java:63-64` reasons about.

---

## 3. The apply-surface inventory

Nine production surfaces. **P** = on a live producer's consensus fold.

| # | Surface | Today | Must change to | If missed |
|---|---|---|---|---|
| 1 **P** | `consensus/.../utxo/UtxoBlockDiff.applyTx(bt, diff)` `:237`, and `applyEndorserTx(ebTx, diff)` `:157` | reads `bt.tx().inputs()` + `ConwayTx.rawOutputs(bodyBytes)`; `ConwayTx.txId` at `:176` | iterate `levelsOf(bodyBytes)`; per level tombstone inputs, create outputs under **that level's** `txId`; parent's `is_valid=false` suppresses **all** levels and applies parent collateral only | the served/settled UTxO loses sub spends and creates. Sub inputs stay live → a later tx double-spends them and bean's ENFORCE gate folds a chain-invalid EB (AR3-08's re-derived attack); sub outputs never appear → a legal spend of one is a false `BadInputsUTxO` and the node parks a chain-valid block |
| 2 **P** | `consensus/.../utxo/SnapshotUtxoLsm` `:565` | consumes #1's diff | nothing, once #1 is fixed | inherits #1 |
| 3 **P** | `consensus/.../runtime/LedgerStateTracker.applyTxBody` `:452` (decode `:472`/`:488`) | `ConwayTx.decodeBody` → throws → caught at `:495` → **silent σ drop** | per level: `applyTransaction`; **fee from the parent level only** (`accrueFees` `:476`); donation per level; `applyStakeCerts` per level | σ / incremental stake drift. This drives **leadership** — a wrong σ is a wrong VRF threshold. Worse than a crash: it is censused and silent |
| 4 **P** | `node-app/.../replay/MultiEraReplay` — `decodeOne` `:269`, `serialFold` `:382` / `shardParallelFold` `:413`, conservation `:378-381` | hard-throws (parallel stream, no catch) — the fail-closed `ImmutableDb` gate | per-level spend/produce into `ShardedCoinUtxoMap`; **conservation checked per hierarchy, not per level** (§1.5) | today: refuses to admit any block with key 23 → the node cannot advance. After a naive fix: per-level conservation rejects every legal hierarchy |
| 5 | `node-app/.../localclient/LedgerHandleTxApplier.apply` `:185` — the one path that already decodes and *validates* key 23 | `UtxoBlockDiff.ofValidTx(decoded.body().txId(), decoded.body().inputs(), ConwayTx.rawOutputs(decoded.rawBody()))` `:231`; cert/gov from parent-only `conwayProjection` `:217` | emit one diff per level, sub levels first; cert (`:220`) and gov (`:224`) per level, threaded | **AR3-08 verbatim** — the Leios EB closure double-spend, both directions |
| 6 | `node-app/.../CertStateTracker.applyBlock` `:79` (`applyCertificates` `:108`) | parent certs only | sub-level certs too, in fold order | cert/deposit state diverges; pool + DRep registration silently lost |
| 7 | `consensus/.../runtime/GovernanceTracker.applyBlock` `:233` | **returns early for non-Conway blocks** (`:235`) — Dijkstra governance is skipped wholesale today | sub-level votes/proposals, with GovActionIds keyed under the **sub** body's id (`SubLedger.hs:270`) | governance state diverges. Note this surface is already broken for Dijkstra independent of key 23 — worth a separate issue |
| 8 | `node-app/.../replay/MultiEraStakingReplay.applyTxBody` `:252` (decode `:257`), `applyInvalidTxCollateral` `:200` | throws → caught → `SigmaFoldCensus` drop | per level, mirroring #3 | from-genesis σ replay diverges from the live fold — the two halves stop agreeing, which is exactly what `MultiEraReplayPathEquivalenceTest` is meant to catch |
| 9 | `node-app/.../replay/UtxoProjection.applyBlock` `:75` | raw-key reader; **silently omits** sub levels (does not throw) | either teach it the levels, or keep it quarantined and say so | this is the surface the pinned-divergence test names. It is already marked *"QUARANTINE — off the production path (T11/F3)"* |

**Also verify, lower priority:** `node-app/.../LedgerDbBlockSink.applyBlock:46` (calls
`ConwayBlockBody.decode` directly, not `ConwayShapedBody` — it does not even handle
non-segregated Dijkstra bodies); `node-app/.../MempoolPruneBlockSink:217`
(`ConwayTx.decodeBody(body).inputs()` for the prune set — needs the **union** of level inputs,
or it leaves mined sub inputs in the mempool); `ledger-conway/.../Mempool:4331`
(`validator.applyTransaction`, parent-only by construction);
`ledger-conway/.../api/LedgerAccountingProvider:700-744`.

**Not affected** (deliberately body-agnostic, keep them that way):
`consensus/.../leios/DijkstraBlock:124`, `consensus/.../NonSegregatedBlockBody:143`.

**Harness-only:** `node-app/.../replay/UtxoReplay:69`, `consensus/.../leios/LeiosEbTx:101`
(demo, retired from live use).

---

## 4. Test strategy

### 4.1 There are no upstream fold goldens to port

This was checked, not assumed. `eras/dijkstra/impl/golden/` at the pin holds exactly one CBOR
transaction vector (`tx.cbor` — already ported byte-identically as
`ledger-dijkstra/src/test/resources/golden/dijkstra-tx.cbor`, sha-pinned in
`PinnedCddl.GOLDEN_TX_SHA256`, consumed by `DijkstraTxTest#decodesGoldenSubTransaction:599`);
the rest are `translations.cbor` + JSON pparams, and the `Rules`-level tests are roundtrip
**property** tests (`CddlSpec.hs`), not fixed vectors. `lode/plan/m9.2-authoritative-leios-eb-validation.md:283-295`
records the same verdict for the DECIDE side. There is **no directory named `eras/dijkstra`
in this repo** — that string is an upstream provenance coordinate only.

So the oracle must be built, in three layers.

### 4.2 Flipping the pinned divergence — and the trap inside it

`node-app/src/test/java/com/zw3rk/bean/node/replay/UtxoProjectionLedgerDifferentialTest.java`
(untracked, created today). Case 3,
`theProjectionSilentlyOmitsDijkstraSubTransactionLevels()` at `:240-288`, is titled
**"PINNED DIVERGENCE"** and instructs: *"the day sub-transaction application lands, this test
FAILS — and it fails pointing at every fold that still has to be taught the rule. Update it
then; do not delete it."* Its four assertions at `:274-288` are:

```java
assertFalse(utxo.containsKey(new Transaction.Input(parentInputTxId, 0)), …);
assertTrue (utxo.containsKey(new Transaction.Input(parentTxId, 0)), …);
assertTrue (utxo.containsKey(new Transaction.Input(subInputTxId, 0)),
    "DIVERGENCE: the SUB level's input survives the fold — its spend was never applied");
assertEquals(2, utxo.size(),
    "DIVERGENCE: the fold produced only the parent's output; the sub level's output is missing");
```

**The flip is not "relax the last two".** Note what happens if you only invert the third:
after a correct fold the map holds the parent output and the sub output, so
`utxo.size()` is **still 2**. The size assertion passes *both* before and after, and would
also pass for a fold that keyed the sub output under the **parent's** id. That is the exact
wrong answer §1.2 exists to prevent, and the current test cannot see it.

The flipped case must therefore:

1. `assertFalse(utxo.containsKey(new Transaction.Input(subInputTxId, 0)))` — the sub spend applied.
2. `assertTrue(utxo.containsKey(new Transaction.Input(subBodyId, 0)))` where **`subBodyId` is
   computed independently in the test** as `Blake2b.hash256(subTransactionBody(...))` over the
   fixture's own bytes — *not* read back from `SubTransaction.body().txId()`. Reading it from
   the decoder makes the test tautological: a fold and a decoder that agree on a wrong id both
   pass.
3. `assertFalse(utxo.containsKey(new Transaction.Input(parentTxId, 1)))` — a **negative** that
   fails if the sub output were attributed to the parent (the parent has one output at index
   0, so a parent-keyed sub output lands at index 1).
4. Keep the size floor, raised to the post-fold count, as non-vacuity only.

Retitle the javadoc from "PINNED DIVERGENCE" to "PINNED AGREEMENT", and keep the
inverted-teeth paragraph pointed the other way: *delete the level loop from any one fold and
this fails.*

Case 3 currently exercises only `UtxoProjection` (surface #9). **Extend it to the full
matrix**: the same synthetic arm-8 Dijkstra block through `UtxoProjection`, `UtxoBlockDiff`,
`LedgerValidator`, and `MultiEraReplay`, asserting all four agree. That is the "every fold
that still has to be taught the rule" the javadoc promises, and it is the single highest-value
test in this increment. The existing helpers are already there:
`foldThroughProjection` `:301`, `foldThroughLedgerValidator` `:322`, `conservingSeed` `:342`.

### 4.3 Fixture reuse across the module boundary

The sub-transaction wire builders live in
`ledger-dijkstra/src/test/java/.../DijkstraTestWire.java` — **test-scoped inside
`ledger-dijkstra`**, so a `consensus` test cannot reach them, and consensus cannot import
`ledger-dijkstra` in any scope. The differential test gets away with it only because it lives
in `node-app`, which depends on both (`:37-38`).

**Promote the builders to `testkit`** (layer 1; `consensus` already has
`testImplementation(project(":testkit"))`). Without this, every consensus-side test of
surfaces #1–#3 has to hand-roll its own arm-8 block, and the fixtures drift apart — which is
the failure mode `AdmissionRules` was created to end.

### 4.4 The layers

**L1 — unit, per surface (red→green).** One `+` (a two-level hierarchy folds all levels,
sub outputs under the sub id) and one `−` (the sub output is *not* at the parent id) for each
of surfaces #1, #3, #4, #5, #6, #8. Plus the rule-specific negatives:

- fee is taken once, from the parent (a hierarchy's fee-pot delta equals the parent's `fee`);
- a hierarchy with `is_valid=false` at the parent produces **no** UTxO effect at any level;
- per-level conservation is **not** asserted (a legal hierarchy whose parent alone does not
  conserve must fold — this is the `MultiEraReplay` Phase-4 trap, §1.5);
- fold order is wire order (two sub levels with order-dependent certs);
- the existing refusals hold: intra-parent chaining stays rejected
  (`Regression_dijkstra_subledger_ordering`), cross-level double-spend stays rejected, and
  sub-level withdrawals stay refused (`Regression_204_subtx_withdrawal_fails_closed`). These
  are the ones most at risk of being "fixed" into permissiveness by someone aligning the fold
  to a naive sequential reading.

**L2 — cross-fold differential.** §4.2's four-way agreement matrix. This is the regression
that makes the halves stop diverging, and it replaces hand-maintained mirrors the way
`AdmissionRulesSeamTest` + `AdmissionSeamWiringTest` replaced the 494-line
`Phase1RuleMirrorAgreementTest`.

**L3 — chain-as-oracle, the only real oracle available.** Capture a magic-164 block containing
a genuine key-23 transaction, fold it, and compare the resulting UTxO against what the network
serves for those outpoints. This is the method the repo's own `lode/reports/2026-06-16-oracle-match-validation.md`
established and the lesson recorded from the G5 phase-2 work — *diff against ground truth, not
against captured fixtures*. It is also the only test that can catch a wrong TxId convention
end to end.

None of the existing Dijkstra block fixtures carry sub-transactions
(`rb-81117-dijkstra.cbor`, `rb-67555-dijkstra-nonseg-330tx.cbor`, `rb-17247-dijkstra-nonseg.cbor`),
so this capture has to be made. **It is a prerequisite for the enforce flip, not for the
merge.**

**L4 — pin drift.** `PinnedCddlDriftTest` already sha-guards the CDDL and the golden. Add a
plain-language assertion of the four fold rules (order / id / fee / aggregate conservation)
naming their upstream line numbers, so a pin bump that moves them is a test failure rather
than a silent semantic change. The pin has already drifted substantially against that
checkout's HEAD (§1.2) — `SubLedger.hs` alone moved 189 lines and SUBCERTS became SUBENTITIES.

---

## 5. Sequencing

| Step | What | Touches the live producer fold? | Gate |
|---|---|---|---|
| **0** | Containment (separate owner) — the decode stops throwing; body bytes preserved (§2.4) | yes | producer advances again |
| **1** | `TxLevelProjection` in `ledger-conway` + `CONWAY` identity + `conwayLevels` in `ledger-dijkstra`. **No fold site changes.** | no | `check-dependency-direction.sh` green; membership + wiring pins (the `AdmissionRules` pattern) |
| **2** | Promote the sub-tx wire builders to `testkit`; extend differential case 3 to the four-way matrix, **still asserting the divergence** | no | matrix red on exactly the surfaces not yet taught |
| **3** | Surface #5, `LedgerHandleTxApplier` — AR3-08. Already decodes and validates key 23; smallest correct change; off the RB consensus fold | no (Leios EB closure path) | AR3-08 attack test red→green |
| **4** | Surface #1, `UtxoBlockDiff` (+ #2 free) | **yes** | four-way matrix green for UTxO |
| **5** | Surface #4, `MultiEraReplay` — including the **per-hierarchy** conservation fix | **yes** (fail-closed ImmutableDb gate) | `MultiEraReplayPathEquivalenceTest`; a legal hierarchy is admitted |
| **6** | Surfaces #3 and #8 together — σ / staking. **Never one without the other**: they are the two halves `MultiEraReplayPathEquivalenceTest` compares, and splitting them makes the live fold and the from-genesis replay disagree | **yes — σ drives leadership** | equivalence test; `SigmaFoldCensus` shows zero drops on a key-23 block |
| **7** | Surfaces #6 and #7 — cert + governance, also together and also including the pre-existing Dijkstra skip at `GovernanceTracker:235` | **yes** | cert/gov state matches the oracle |
| **8** | Surface #9 — `UtxoProjection`: teach it or formally retire it. Flip the differential case to PINNED AGREEMENT | no (quarantined) | case 3 green as agreement |
| **9** | L3 chain-as-oracle capture from magic-164 | — | prerequisite for any enforce flip |

### What must never ship half-done

- **σ (#3) and staking replay (#8) are one change.** One without the other splits the live
  fold from the from-genesis replay. σ feeds the leadership threshold; a producer with a wrong
  σ forges at the wrong rate and cannot tell.
- **The TxId convention is all-or-nothing.** A fold that keys sub outputs under the parent id
  is worse than no fold at all: no fold produces a *loud* absent-input rejection, while a
  wrong-id fold produces a *quiet* wrong UTxO that only surfaces when someone spends a sub
  output — by which point the node has been building on a divergent state for an unknown
  number of blocks. §4.2's independently-computed `subBodyId` assertion is the guard, and it
  must land before step 4, not after.
- **Do not fold sub-level withdrawals** (§1.6). The refusal is correct at the pin and the
  aggregate-conservation interaction looks like an upstream defect. Folding them means
  crediting an account upstream never debits.
- **Do not implement the `is_valid=false` cert/gov survival** (§1.6). It is cited, it is
  reachable only through a path bean defers wholesale, and it should be raised with upstream
  before anyone reproduces it.
- **Keep the three refusals** — intra-parent chaining, cross-level double-spend, sub
  withdrawals. The fold is the complement of DECIDE, not a relaxation of it.

### Risk on the live producer

Steps 4–7 all change what a producing node folds. Each must go out behind the same posture
discipline the repo already uses for enforcement changes (monitor-only first, then flip), and
the flip is gated on the L3 oracle (step 9) — not on unit tests, which cannot distinguish a
consistent-but-wrong TxId convention from a correct one.

---

## 6. What could not be determined

1. **Whether sub-level withdrawals are drained anywhere upstream.** At the pin, `drainAccounts`
   appears exactly once in the whole Dijkstra era, at the parent (`Ledger.hs:417`), while the
   sub level's withdrawal still counts toward aggregate `consumed`. I could not find a
   compensating debit. At upstream HEAD the accounting has moved into a new `SUBENTITIES` rule
   and `grep drainAccounts` over `eras/dijkstra/` returns nothing at all, so I could not
   resolve it there either. **Open question for upstream.** bean's existing fail-closed
   refusal is the right posture until it is answered.
2. **Whether the `is_valid=false` sub-cert/sub-gov survival is intended** (§1.6). Cited from
   `SubLedger.hs:259/268` + `Ledger.hs:393-445`, but it reads like a defect and I could not
   find a test or comment upstream confirming intent.
3. **What magic-164's deployed node actually runs right now.** `lode/plan/ledger-dijkstra-plan.md:14-16`
   states the pin *is* the deployed Musashi `cabal.project` pin, which is why the semantics
   above are the right target. I did not independently verify that against a running node, and
   given the drift measured in §1.2 this is worth confirming before the enforce flip.
4. **Whether `LeiosPrototype` w35 vs w36 changes any of this.** The generation gates key 27 and
   the non-segregated body arity, and I found nothing suggesting it touches key 23 semantics —
   but I did not exhaustively check the w36 grammar against the pin's rules.
5. **The exact cost of the per-level fold at magic-164 throughput.** Per the project's
   performance rule, this is a measurement, not an estimate; it should be instrumented in
   step 4 rather than guessed at now.
6. **Whether a Dijkstra block can carry a hierarchy in its `invalid_transactions` list at all**,
   and how `ConwayBlockBody`'s two shapes represent that. Relevant to the `is_valid` rule in
   surfaces #1 and #3; it intersects the file the containment owner holds, so I did not read
   it closely.
