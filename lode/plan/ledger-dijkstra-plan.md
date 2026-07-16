---
type: Plan
title: "ledger-dijkstra — byte-exact Dijkstra phase-1 validator (build plan, latest-CDDL)"
---

# ledger-dijkstra — Dijkstra phase-1 validator

The D1+ unblocker for the Leios speculative-handles handoff
([multi-fork-leios-handoff.md](multi-fork-leios-handoff.md), tasks D1–D5).
**Owner decision (2026-06-24): build against the _latest_ Dijkstra CDDL, do not
wait for the M7 freeze; re-sync periodically (§3c).** Supersedes the "gated on
the M7 CDDL freeze" note here and in `dijkstra-hardfork.md`.

**CDDL pinned:** `input-output-hk/cardano-ledger` @
`9edd1c664054803348e5f9edfa13529e4e844284` (2026-07-05 — the deployed Musashi
`cabal.project` pin; reconciled from `29c7e30…` (2026-06-20) in M9.2 P0). Wire
artifact: `eras/dijkstra/impl/cddl/data/dijkstra.cddl` (CDDL sha-256
`0b74bfffc8f21cb317f82d0edb015f2ad6afcbf701a035f7ddabd31132676d47`); semantics:
`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/{Tx,TxBody,TxCert,TxOut,UTxO,PParams,Rules}.hs`.

> **P0 re-sync verdict (2026-07-16):** the fragile *transaction-level* grammar is
> **byte-stable** across `29c7e30…`→`9edd1c664…`. The `git diff` of `dijkstra.cddl`
> touches **only** the consensus-level header/block-body/certificate region
> (`header_body` gained `leios_certified` (l.63) + `leios_announcement` (l.64-65,99);
> `block_body` 3-tuple→4-tuple with `leios_certificate` (l.102-106); a real
> `leios_certificate` (l.897-903) landed) — all already decoded by the `consensus`
> module. The `transaction_body` keys the validator decodes — 14 (l.127) / 23 (l.136) /
> 25 (l.137) / 26 (l.138), and the sub-body's 24 (l.810) — are **identical** at both
> pins, and the golden `tx.cbor` is byte-identical (same sha-256). So the bump is a
> re-verification, not a decode change. Drift is now caught by `PinnedCddlDriftTest`
> (unit-level sha detector) + `SyntheticLeiosEbDivergenceIT` (integration).

## 0. Status (2026-06-26) — increments 1–4 done; phase-1-enforceable subset complete

Increments 1a (decode), 1b (single-level validation), 2 (guards), 3 (sub-tx
aggregation) and 4 (direct_deposits + account_balance_intervals) are **all
implemented and green** (`:ledger-dijkstra:test` = 51 tests, 0 failures). The
golden `tx.cbor` is ported **byte-identical** to upstream @ `29c7e30` and decoded
as a parameterised positive vector. Two `accept-what-the-node-rejects` bugs were
found vs the level-aware upstream body decoder (`Dijkstra/TxBody.hs`; an
out-of-level map key hits `Coders.hs` `invalidKey` → reject, not skip) and fixed
red→green:

- a **top-level** body carrying key 24 (`required_top_level_guards`, sub-tx-only)
  was accepted → now rejected (`Regression_top_level_required_top_level_guards`);
- a **sub-tx** body carrying an explicit `2: 0` fee (or empty collateral) was
  accepted (the old check tested the decoded value, not key presence) → now
  rejected by key presence (`Regression_sub_tx_forbidden_keys_by_presence`).

The body decode is now **level-aware** (`DijkstraTx.decodeBody(byte[], boolean)`)
and `SubTransaction.requireStrictSubset` was retired (subsumed). Additionally the
`SubMalformedGuardDatums` **key-hash subset** of `validateGuardDatums`
(`Rules/SubUtxow.hs`) is enforced (a key-hash guard credential in key 24 must
carry a nil datum); the native-vs-Plutus script-credential branch stays with the
deferred Plutus guard path.

**Deferred (verified against the pinned CDDL, not a false-reject risk):** Plutus
V4 — at `29c7e30` the `transaction_witness_set` has **no** V4 key (keys 0–7, as
Conway); a `plutus_v4_script` appears only in the `script` rule arm 4 (reference /
aux-data script), already phase-1-deferred. PParams 34–37 ref-script fee tiering —
affects min-fee only when non-default; bean reuses Conway `ProtocolParams`
(defaults). Guarding redeemer / guarding-script *evaluation* — phase-2/M5. All
carry a `// CLAUDE: adapt on CDDL freeze` marker in source.

## 1. Phase-1 delta vs Conway

- **Standalone tx is 3-element** `[body, wits, aux/nil]` — top-level `is_valid`
  gone (carried block-level via `invalid_transactions`). Bean already decodes
  this (`ConwayTx.decodeTransaction`, array-length branch).
- **New `transaction_body` keys** (0–22 identical to Conway): **14 `guards`**
  (`nonempty_set<addr_keyhash>/nonempty_oset<credential>` — new witness source),
  **23 `sub_transactions`** (`nonempty_oset<sub_transaction>` — the Leios nested-tx
  mechanism), **25 `direct_deposits`** (`{+ reward_account => coin}` — new
  conservation term), **26 `account_balance_intervals`** (per-account bound).
- **sub_transaction** `= [sub_transaction_body, wits, aux/nil]`; `sub_transaction_body`
  is a strict subset of the body (no fee/collateral/nested sub-txs) + key **24
  `required_top_level_guards`**. `UTxO.hs` aggregates consumed/produced/scripts
  across the hierarchy (Conway balance semantics via `withBothTxLevels`).
- **Outputs/value/multiasset UNCHANGED** (`TxOut = BabbageTxOut`); bean's
  `ConwayOutputCodec`/`MaryValue*` reuse directly.
- **Certs: removals only** — drop tags **0 and 1** (deposit-free reg/dereg no
  longer supported); surviving 2–4,7–18 same wire shape as Conway. Delta: bean
  must **reject tags 0/1** (currently accepts them).
- **New witnessing**: guards (key 14) → required vkey/script witnesses
  (`getDijkstraScriptsNeeded` = Conway ∪ guarding); `native_script` 7th arm
  `script_require_guard = [6, credential]`; `redeemer_tag` 6 (guarding). **Plutus
  V4** (`script` arm `[4, plutus_v4_script]`, `language` 0..3, aux/witness keys)
  — phase-1 decode/skip only (eval is M5).
- **PParams +4**: keys **34** maxRefScriptSizePerBlock, **35** maxRefScriptSizePerTx,
  **36** refScriptCostStride, **37** refScriptCostMultiplier (ref-script fee
  tiering; affects min-fee when non-default — deferrable if vectors use defaults).
- **Era constants** already modelled (`Era.DIJKSTRA` idx7/arm8/major12). `Rules.hs`
  overrides BBODY/GOV/LEDGER/UTXO/UTXOW + adds Sub-rules; inherits CERT/DELEG/POOL/UTXOS.

### ⚠ Block-envelope drift (out of scope for phase-1, but TRACK)
Canonical CDDL: `block = [header, block_body]` with a **map-shaped** `block_body`
(inline `transactions` + `peras_certificate`). bean's live `DijkstraBlock`
decodes the **testnet-prototype segwit** form `#6.24([8,[praos_header, tx_bodies,
tx_witness_sets, auxiliary_data_set, invalid_transactions, leios_cert,
peras_cert]])`. They disagree; the canonical form is newer. magic-164 + the
demo-devnet ship the prototype form (bean is correct there). Resolve against the
live network's actual block form at integration time. The **tx** form (3-element)
is consistent across both, so `ledger-dijkstra` (tx-level phase-1) is unaffected.

## 2. Reuse — new `ledger-dijkstra` module depending on `ledger-conway`
Keep Conway byte-exact + its regression net pristine (era-per-module shape).
Reuse directly: `ConwayOutputCodec`, `MaryValue*`, `MultiAsset`, `UtxoEntry`,
`Credential`, `WitnessSet`, `Witnessing` (Ed25519 batch), `NativeScript`,
`ValueConservation`, and the `LedgerValidator` core checks (balance equation is
identical). Override/extend: tx decode (keys 14/23/25/26, reject cert 0/1, sub-tx
+ key 24), conservation (+direct_deposits, +sub-tx aggregation), witnessing
(+guards, +script_require_guard, +guarding redeemer), new checks
(account_balance_intervals, sub-tx UTXOW), PParams (+34–37), Plutus V4 decode/skip.

## 3. Build plan
**3a. Module:** new `ledger-dijkstra` (`api(:cbor)`, `api(:ledger-conway)`,
`implementation(:crypto, :plutus-uplc)`, `testImplementation(:testkit)`); add to
`settings.gradle.kts`; `consensus` depends on it. Package
`com.zw3rk.bean.ledger.dijkstra`: `DijkstraTx`, `SubTransaction(Body)`,
`DijkstraLedgerValidator`, `DijkstraPParams`.

**3b. Increment 1 (D1 unblocker = `TxApplier<LedgerHandle>`):**
1. `DijkstraTx.decodeTransaction` — 3-element tx, body keys 0–22, **reject cert
   tags 0/1** (TDD: + Conway-shaped Dijkstra tx, − tags 0/1; port a golden from
   `eras/dijkstra/impl/golden/`).
2. `DijkstraLedgerValidator.applyTx(handleView, txBytes)` reusing Conway
   UTXO (inputs-exist) + UTXOW (vkey/native witnesses) + value conservation.
3. `TxApplier<LedgerHandle>` adapter: decode → validate against the handle view →
   `handle.apply(UtxoBlockDiff.of(tx))` — the literal D1 deliverable
   (`LeiosEbApplicator.TxApplier`, `LedgerHandle`, `UtxoBlockDiff`).
Defer to Increment 2+: sub_transactions (23) + aggregation, guards (14/24) +
guarding scripts, direct_deposits (25), account_balance_intervals (26), PParams
34–37 ref-script fee, Plutus V4 eval. Gate every increment with +/− tests +
ported goldens (Apache-2.0 era repo — port, don't reinvent).

**3c. Periodic CDDL re-sync ritual** (run ~every 50-commit tech-debt ritual):
1. `gh api repos/input-output-hk/cardano-ledger/commits/master --jq .sha`.
2. diff `eras/dijkstra/impl/cddl/data/dijkstra.cddl` old→new SHA.
3. for each changed rule: failing test → update decoder → bump the pinned SHA.
4. cross-check vs `HuddleSpec.hs` (grammar) + `TxBody.hs`/`Rules.hs` (semantics).
5. note the drift in CLAUDE.md / memory.
Pin constant lives in `ledger-dijkstra` package Javadoc + this doc.
