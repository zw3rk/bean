---
type: Plan
title: "M5 phase-2 Plutus enforcement — staged plan"
---

# M5 phase-2 Plutus enforcement — staged plan

> **Status 2026-06-14.** CBOR-DEPTH: **done** (master `6f1af87` — iterative
> `CborReader.skipValue` + `NativeScriptDecoder`, `MAX_NESTING_DEPTH=1<<16`; audit
> remediation table confirms). ex-unit budget: **done** (`#12` — restricting `CostModel`
> + per-redeemer ceiling). This plan covers the remainder: byte-exact `ScriptContext`
> construction, datum resolution, redeemer pairing, `script_data_hash`, and the
> evidence-gated enforce-flip.

## The shape of the problem

bean's **evaluator** (CEK + builtins + cost model) is proven: UPLC conformance 999/999;
`OnChainScriptDifferentialTest` runs *real* on-chain scripts whose `ScriptContext` is
**baked into the term**. The gap is bean **constructing** the `ScriptContext` from a tx +
resolved UTxO — `ScriptDataBuilder` was a stub (ignored validity interval, empty
certs/wdrl/signatories/datums, inputs as bare `TxOutRef` not `TxInInfo`, `TxId` wrongly
`Constr 0 [B]`, no V2 ref-inputs, no V3 shape). The byte-exact target is in
[scriptcontext-encoding.md](../research/plutus/scriptcontext-encoding.md).

**Two independently-verifiable layers:**
1. **The encoder** — a *pure* function `(tx, witnesses, resolvedUtxo, purpose, lang) → applied UPLC term`. Verifiable **offline** by **decode-back**: re-decode bean's emitted `Data` CBOR and assert exact Constr tags / field order / map-ordering / values vs the spec. Catches transcription errors. **Safe** (monitor-only). ← *do first*.
2. **The data feeding it** — bean's ledger model must *supply* every field byte-exact. Several fields are not modelled yet (full outputs incl. datum/refScript, withdrawal maps, ordered cert lists, governance). These touch the tx decoder, the UTxO model, the snapshot loader, and the off-heap store — i.e. the **soak-critical follow path**, so each lands as a small, separately-tested increment.

**Verification of byte-exactness** (layer 2 vs the network) is the **live differential**:
`BlockValidator.phase2Divergences` compares bean's verdict to the chain's `is_valid` on
real followed blocks. **Monitor-only until a soak shows zero divergence**, then — and only
then — enforcement flips on (M3.5/M4.5/soak gate discipline). An unverified *enforced*
encoder halts the node on a valid block: the one mistake to avoid.

## Measured 2026-06-14 — first live differential (re-prioritizes the below)

Deployed stage A to darwin-1, followed Preview, ran `BlockValidator.phase2Divergences`
(monitor-only). Results in [phase2-live-differential.md](../research/plutus/phase2-live-differential.md).
The data re-orders the work — a blind B1→B5 build would have missed the top gap:

1. **CBOR indefinite-length strings** crash `BlockView.decode` → gating blocker for any soak.
2. **Reference scripts** (`findScript` only searches witness scripts) — the #1 phase-2 gap; needs
   B2 (resolved output carries its reference script) + `findScript` over reference inputs.
3. **Peel double-CBOR-wrapped scripts** before flat decode (hash stays over the witness bytes).
4. Then the remaining B-stage field shapes, each re-measured to zero.

Also fixed: `run-node.sh` now uses `gradle --no-daemon` so the libsodium `-D` survives (a reused
daemon cached `System.getProperty`).

## Stages

### A — Encoder (pure, offline-testable, SAFE) — *this session*
- **A1** Rewrite `ScriptDataBuilder` to byte-exact `Data` primitives + shared types per the
  spec: Bool/Maybe tags, bare `TxId`/hashes/`Lovelace`, `Credential`/`StakingCredential`,
  `Address`, `Value` with ada-first + ascending policy/name, `Interval` honouring the real
  validity bounds (lower incl., Conway upper excl.), `OutputDatum`, `TxOutRef`, `TxInInfo`,
  `TxOut` (V1 vs V2 shape).
- **A2** `ScriptContextBuilder`: assemble **V1** (10-field), **V2** (12-field, ref-inputs +
  maps), **V3** (16-field + `[txInfo, redeemer, scriptInfo]`) from the current model, with
  every supplied field correct and model-limited fields clearly marked.
- **A3** Datum resolution (spending datum from the witness `plutusDatums` by Blake2b-256
  hash) + redeemer↔purpose pairing for SPEND/MINT/CERT/REWARD (and VOTE/PROPOSE once
  modelled) + the **3/2/1-arg calling convention** (V1/V2 spend=3, mint/cert/reward=2; V3=1).
- **A4** Decode-back tests: re-decode emitted CBOR, assert Constr tags / field order /
  ordering vs the spec; calling-convention tests.
- Wire `Phase2Validator` to the new builder; keep `BlockValidator.phase2Divergences` **monitor-only**.

### B — Model extensions (feed byte-exact data) — *increments, soak-tested*
- **B1** `Transaction.Output`: model datum (`NoOutputDatum`/hash/inline) + reference script;
  parse in the tx decoder. (Needed for `txInfoOutputs` and reused for resolved `TxOut`.)
- **B2** Resolved-input `TxOut`: carry the **full** output (address incl. staking cred,
  value+assets, datum, refScript) — extend `UtxoEntry`/the resolved view + the snapshot
  loader + off-heap projection. (Needed for `txInInfoResolved`, ref-inputs, V3 spending datum.)
- **B3** Withdrawals **map** (cred→amount, ascending) — decoder + `Transaction`.
- **B4** Ordered **cert list** with V3 `TxCert` details (+ index) — decoder + `Certificates`/new type.
- **B5** V3 governance: votes + proposal procedures.
- **B6** `Redeemer.Tag` += VOTE/PROPOSE; drop the synthetic `datum`.

### C — script_data_hash + cost models
- **C1** (`#8`) cost-model **language views** from protocol params (per-language, canonical CBOR).
- **C2** (`#13`) validate `script_data_hash` (tx_body idx 11) = Blake2b-256 of
  `[redeemers, datums, language_views]` (the exact Alonzo/Conway encoding).

### D — Enforce-flip (evidence-gated)
- **D1** Live differential soak on Preview+PreProd (deploy unblocked by the libsodium
  abs-path loader, `5d80193`); iterate B/C until **zero** phase-2 divergence over a soak.
- **D2 — split into its safe + soak-gated halves:**
  - **MEMPOOL — DONE (`2decd55c`, default-on, reversible).** `Mempool.validate` now runs
    `Phase2Validator.evaluateScripts` against the working UTxO (full-validation mode) instead of
    blanket-refusing every Plutus tx; admits only passing scripts. **Safe by construction** —
    rejecting from a mempool cannot halt the chain (a false reject is recoverable liveness; a false
    accept is caught by the network's own block validation), so it is *not* soak-gated. Disable with
    `-Dcardano.bean.phase2.enforce=false` / `Mempool.setPhase2Enforce`. Relaxed (witness-only) mode
    still refuses Plutus txs (no resolved UTxO to build a `ScriptContext`).
  - **BLOCK-FOLLOW — still soak-gated.** Flipping `BlockValidator` to *reject* a followed block on a
    phase-2 disagreement would halt the follower on a bean false-reject, so it stays monitor-only
    until D1 shows zero divergence over a soak. This is the genuinely multi-session half.

## TODO (live)
- [x] CBOR-DEPTH (master `6f1af87`)
- [x] ex-unit budget enforcement (`#12`)
- [x] libsodium abs-path loader — unblock deploy on macOS (`5d80193`)
- [x] capture byte-exact spec (`scriptcontext-encoding.md`)
- [x] **A1–A4** byte-exact encoder + datum resolution + calling convention (`083d8dc`) —
  `ScriptDataBuilder`/`ScriptContextBuilder`; decode-back tests green; fixed the success
  criterion (success = no error within budget, not Bool-True)
- [x] **B1–B4, B5a, B6** model extensions (withdrawals, V3 TxCert list, redeemers map, votes map,
  resolved TxOut, output datum) — each upstream-verified + decode-back tested; the new decoder paths
  validated on 100 real Conway txs (`TranslationGoldenTest`). Remaining: **B5b** proposal procedures
  (needs the full `GovernanceAction` model), the V1/V2 `DCert` subset, VOTE/PROPOSE redeemer tags.
- [ ] **C1–C2** language views + `script_data_hash`
- [x] **D2 mempool half** — phase-2 enforcement ACTIVE in the mempool (`2decd55c`, default-on,
  reversible, safe-by-construction)
- [ ] **D1** zero-divergence soak → **D2 block-follow half** (the soak-gated, multi-session part)
