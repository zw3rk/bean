---
type: ADR
title: "ADR-0027: From-genesis phase-2 validation soak"
---

# ADR-0027: From-genesis phase-2 validation soak

- **Status:** Accepted — design; implementation staged
  ([../plan/from-genesis-phase2-soak.md](../plan/from-genesis-phase2-soak.md)).
  Conway-first increment, then all-era backfill.
- **Date:** 2026-06-25
- **Related:** [ADR-0018](0018-genesis-sync-full-historical-validation.md) (sync
  from genesis — this extends it to phase-2), [ADR-0022](0022-layered-utxo-storage-engine.md)
  (the off-heap UTxO this resolves inputs from at genesis scale),
  [ADR-0006](0006-off-heap-storage.md) (genesis-scale storage). Grounded in the
  HE-C5 windowed differential + the bench SlotTime fix
  ([../reports/2026-06-24-hec5-windowed-phase2-differential.md](../reports/2026-06-24-hec5-windowed-phase2-differential.md),
  commit `8b228174`) and the A4 per-PV cost model.

## Context

phase-2 (Plutus script) byte-exactness is, today, evidenced only on **windowed**
spans: the HE-C5 differential (Preview A6, 4246 blocks) and the preprod catch-up
(12247 blocks) — both **0 divergences** after the SlotTime fix, but each spans
**< ~1 epoch**.

Every *other* consensus gate is already **synthesized from genesis** over the full
settled history, at disk speed:

- `GenesisVrfReplay` — every block's VRF cert + nonce chain from η₀ (HE-A4 ran the
  whole ~4.85M-block preprod history, ~296 epoch boundaries).
- `MultiEraReplay` — UTXOW witnesses (Ed25519 batch) Byron→Conway.
- `UtxoReplay` / `GenesisUtxo` — the UTxO state transition from genesis.
- `MultiEraStakingReplay` / `GenesisStakingReplay` — staking ledger + recurring-RATIFY,
  every boundary.

phase-2 is the **one gate not wired into the from-genesis path** — 0 phase-2
references across all the multi-era replays. The CLAUDE.md soak principle says to
replay settled history through the **production** path over far more boundaries
(a CI-able artifact) rather than a multi-week wall-clock live run. A from-genesis
phase-2 replay is the comprehensive form of the windowed gate: re-check **every
script in history vs the chain's `is_valid`**, across every era and epoch boundary.

## Decision

Build a **from-genesis phase-2 replay**: over the full settled immutable, evaluate
every script-bearing tx through the production `Phase2Validator` and compare the
recomputed `is_valid` to the chain's flag. Reuse the from-genesis machinery; add
**only** the phase-2 wiring. Stage it **Conway-first** (V3 — the deployed scripts;
directly gates the A7 enforce flip), then **all-era backfill** (V2 Babbage, V1
Alonzo), which surfaces and forces the byte-exact V1/V2 cost model.

> **G3 — all-era backfill wired (2026-06-26).** `Phase2GenesisSoak.observeChunk`
> now routes the **Alonzo** (block-arm 5, PlutusV1) and **Babbage** (arm 6,
> PlutusV1/V2) block arms through the same era-agnostic per-era phase-2 check
> (`checkBlock`) as Conway — they no longer fall to the carry-only path. Alonzo is
> still TPraos, so its slot + protocol version come from the 15-field `TPraosHeader`
> (the existing decode already exposed both). The pre-Conway cost-model coefficients
> + the real pv5/6/7/8 enacted-PV boundaries were captured from koios and vendored:
> `EpochCostModelTable` (preprod `cost_models` change points e7/e13/e51 prepended to
> the Conway e163/e180/e289) and `EnactedProtocolVersion` (the lumped "≤162 = pv8"
> placeholder refined to the real Shelley→vanRossem boundaries). **preprod era/PV
> boundary epochs (koios-verified):** Shelley(pv2)=e4, Allegra(pv3)=e5, Mary(pv4)=e6,
> Alonzo(pv5)=e7–8, Alonzo(pv6)=e9–11, Babbage(pv7)=e12–50, Babbage(pv8)=e51–162,
> Conway(pv9)=e163+. PlutusV1 activates at the Alonzo HF (e7); PlutusV2 is first
> reported by koios at **e13** (one epoch after the Babbage HF at e12). The V1/V2/V3
> `ScriptContext` builders are used as-is — the all-era soak run will surface any
> era-specific TxInfo differences for follow-up RCA cycles (the same loop the Conway
> bugs went through). Regressions: `Regression_g3_preconway_phase2_eval` (Alonzo V1 +
> Babbage V2 blocks evaluate, not skip) and the extended
> `Regression_koios_exact_per_epoch_cost_model` (the pre-Conway segments + enacted-PV
> boundaries are byte-exact koios ground truth).

> **G6 — chain-derived per-epoch cost models (2026-06-27).** The vendored koios
> table (`EpochCostModelTable`) is a per-network artifact: a Preview/mainnet soak
> needed its own vendored table before its pre-Conway phase-2 was oracle-grade. The
> principled replacement: **fold the cost models out of the chain the soak already
> replays from genesis** — they are *on the chain* (its genesis config + on-chain
> governance/PPUs). `ChainDerivedCostModels` (a `Phase2GenesisSoak.PerEpochCostModelFold`)
> composes the chain's mechanisms, discovering the era boundaries from the observed
> block arms: **PlutusV1** from `alonzo-genesis.json` (the Alonzo-HF seed — flattened
> into the canonical wire order, byte-exact vs koios e7); the deployed **stable V1/V2**
> from an optional Conway snapshot (chain state, not a vendored table); **PlutusV3** +
> every Conway `cost_models` change from the on-chain governance fold (`Phase2CostModelTracker`);
> and any pre-Conway on-chain `update` (`protocol_param_update` key 6) carrying a
> `cost_models` (key 18, confirmed against the upstream Alonzo/Babbage CDDL), applied at
> the UPEC quorum boundary. `GenesisReplayMain`'s per-epoch branch now uses it, so
> `--network preview`/`mainnet` are phase-2 soakable **without** vendoring a table; the
> vendored table stays as the optional byte-exact cross-check.
>
> **Empirical finding (the honest scope).** Scanning the preprod from-genesis immutable,
> the pre-Conway `update` field carries **no `cost_models` entry** anywhere — only the
> hard-fork trigger (key 14) and the `d` parameter (key 12). preprod's pre-Conway
> cost-model changes (Babbage-pv7 V1/V2 at e13, the pv8 "Valentine" V1/V2 at e51) are
> **hard-fork-config constants in the node binary**, *not* on-chain txs; likewise the
> Conway V3 growths (e180 251→297, e289 vanRossem) are HF-config, *not* on-chain gov
> `ParameterChange` (the gov fold cannot reconstruct them either — see
> `EpochCostModelTable`'s class doc). So the chain-derived fold is **byte-exact** for the
> genuinely-on-chain parts (Alonzo V1, Conway-initial V3, stable V1/V2 via a snapshot,
> any real on-chain cost-model update) and **approximates** the HF-config coefficient
> growths with the stable/initial value. That residue can only **over-strict
> (safe-direction), never dangerous** — so the soak's HARD safety gate is unaffected on
> any network; reaching the byte-exact TARGET over the HF-config windows still needs the
> snapshot (stable V1/V2) or the vendored koios table (the growths). Cross-check:
> `PreprodChainDerivedCostModelsIT` (fold == koios on the real preprod immutable for the
> derivable parts; the residue proven real). The `update`-PPU `cost_models` fold is the
> correct mechanism regardless — it engages on any network whose pre-Conway updates do
> carry key 18.
>
> **G7 — authoritative cost-model sources, koios dropped where covered (task #128,
> 2026-06-27).** The owner prefers authoritative upstream (IOG config / ledger source)
> over the third-party koios API. We mapped every per-epoch cost-model vector to its
> authoritative source and made `AuthoritativeCostModels` assemble those, slimming the
> koios `EpochCostModelTable` to *references* (`alonzo-genesis`/`conway-genesis`/
> `v3-growth-297`/`vanRossem-V1/-V2/-V3`) resolved at load:
> - **Alonzo V1 (166)** ← cardano-playground `alonzo-genesis.json` (commit `e18bf63`);
>   **Conway V3-251** ← cardano-playground `conway-genesis.json`.
> - **vanRossem V1/V2 (332)** ← plutus `builtinCostModelD.json` flatten; **vanRossem V3
>   (350)** ← `builtinCostModelE.json` flatten (`CostModelFromFlat.flatten`, mirroring
>   upstream `defaultCostModelParamsForVariant`); **V3-297** = conway-genesis-251 ++
>   variant-E[251:296].
> - All six verified **byte-identical to the koios ground truth** at every change point
>   (`AuthoritativeCostModelsTest`); the live slimmed table reproduces the frozen koios
>   oracle byte-exact (`SlimmedCostModelTableEqualsKoiosOracleTest`).
> - **Irreducible koios residue (kept inline):** exactly **7 distinct** genuinely
>   historical pre-vanRossem V1/V2 vectors — Babbage-pv7 V1/V2 (Vasil), pv8 "Valentine"
>   V1/V2, Conway-pv9 (Chang) V1/V2, + preview's intra-pv8 V2 — which **no current
>   upstream source carries** (the variant JSONs hold only the latest defaults;
>   cardano-ledger sources cost models as `costModelParamsForTesting`, *not* deployed
>   values; the cardano-node bench fixtures are next-fork-leaning and carry V2 at length
>   185, not the historical 175). See `cost-model/README-koios.md`.
> - `ChainDerivedCostModels` (the non-vendored-network fallback) now overlays the
>   authoritative vanRossem V1/V2 once the enacted PV reaches vanRossem, so its V1/V2 are
>   byte-exact at PV11 on any network; only the pre-vanRossem historical V1/V2 stay
>   safe-approximated.

**Acceptance predicate (the gate):**
- **HARD:** 0 *dangerous* divergences (`VALID but is_valid=false`) across the full
  history — bean never accepts a tx the chain rejected (the enforce-safety property).
- **TARGET:** 0 divergences (byte-exact) — the recomputed `is_valid` matches the
  chain on every script, every era, every boundary.

## Design

**Input:** the settled `ImmutableDb` (the full local history the multi-era replay
already reads) + the genesis configs (Byron/Shelley/Alonzo/Conway).

**Per block, in chain order:**
1. Decode the era-tagged block; apply phase-1 (produce/consume) to the **off-heap**
   UTxO (ADR-0022 — the on-heap `UtxoReplay` `Map` does not scale to the genesis
   UTxO of millions of entries; reuse the `RawUtxoStore`/`LsmUtxo` path the bench
   uses).
2. For each script-bearing tx (has redeemers): resolve inputs from the off-heap
   UTxO, select the **per-PV cost model** from the *current* pparams (the A4
   selection — deployed for V3; the byte-exact V1/V2 model once vendored, else the
   variant-E fallback, flagged), build the `ScriptContext` with the network
   `SlotTime` (validRange→POSIX — the `8b228174` fix), evaluate via
   `Phase2Validator`, and compare the recomputed `is_valid` to the block's flag.
   Classify divergences (dangerous vs safe-direction).
3. At each **epoch boundary**: advance pparams via enacted governance (the
   `GovernanceTracker`/`Enactor` the bench already wires). At each **era boundary**:
   switch the cost-model set (V1 from Alonzo, V2 from Babbage, V3 from Conway) and
   the `ScriptContext` shape (V1/V2/V3 differ).

**Reuse:** `MultiEraReplay` (block iteration, era tagging, UTXOW), the off-heap
UTxO (ADR-0022), the `GovernanceTracker` (pparam evolution), the A4 cost-model
machinery, `Phase2Validator` + `ScriptContextBuilder` + the SlotTime fix.

**Performance:** disk speed — witness + script eval dominate (~160 blocks/s serial
in the A6 bench). ~4.85M blocks ⇒ ~8 h serial; the ed25519-dalek batch (settled
history) + parallel witness-verify + the off-heap UTxO keep it bounded. Output is
a reusable, CI-able artifact (a from-genesis phase-2 result).

## Risks / open questions

- **V1/V2 cost model.** From-genesis V1/V2 scripts require the byte-exact V1/V2 cost
  model (the A4 follow-up); the variant-E fallback may diverge (memory precision /
  the legacy integer-division leaves). This soak **surfaces and gates** that work —
  Conway-first defers it.
- **Genesis-scale UTxO** must be off-heap (ADR-0022), not the on-heap `UtxoReplay`
  `Map`.
- **Era-boundary cost-model sourcing.** The cost model active at each Plutus
  version's activation must come from the tracked pparams, correct across era +
  gov updates.
- **Per-era `ScriptContext` shape.** V1/V2/V3 differ; the builder handles this and
  the soak exercises all three.
- **Resolved-input datums / reference scripts** must be available from the off-heap
  UTxO (the B2 fields) at genesis scale.
