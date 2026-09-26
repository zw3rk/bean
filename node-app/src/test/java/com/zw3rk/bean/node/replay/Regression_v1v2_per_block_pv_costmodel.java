/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for the from-genesis phase-2 soak's V1/V2 completion (ADR-0027 G4 — the two fixes that
 * drive the V1/V2 safe-direction residual to ~0). The per-epoch re-run cut the residual to 3%, all
 * V1/V2-dominated with a systematic delta, from two root causes:
 *
 * <ol>
 *   <li><b>FIX 1 — deployed V1/V2 seeded.</b> {@link Phase2CostModelTracker#baseWithV3CostModel}
 *       seeded only V3 (conway-genesis carries only {@code plutusV3CostModel}), so V1/V2 fell back
 *       to {@link ConwayProtocolParams}'s <em>empty</em> cost_models → the variant-E default. The fix
 *       merges the Conway snapshot's deployed V1/V2 vectors into the base alongside the per-epoch
 *       V3, so {@code costModelFor(V1/V2)} folds the real deployed coefficients (G4).
 *   <li><b>FIX 2 — per-block protocol version.</b> {@link Phase2GenesisSoak} called {@code
 *       evaluateScripts} without a protocol major → V1/V2 folded onto variant D (the PV-11
 *       default). For a pv9/10 Conway block the correct variant is B (B↔D differ on the legacy
 *       division builtins) → a division-using V1/V2 script diverged. The fix sources the protocol
 *       major from the Conway block <em>header</em> ({@code header_body}'s {@code protocol_version
 *       = [major, minor]}) — the from-genesis staking replay has no HFC enactment, so the header is
 *       the PV source — and threads it to {@code evaluateScripts(..., protocolMajor)}.
 * </ol>
 *
 * <p>Together they make a V1/V2 division script costed under exactly the variant + coefficients its
 * protocol version dictated, so it stops false-"budget-exhausted" against the variant-E fallback.
 */
final class Regression_v1v2_per_block_pv_costmodel {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");

  // A V2 SPEND validator that ignores its three args (datum, redeemer, context) and evaluates a
  // legacy integer-division builtin on multi-word operands BELOW the diagonal (small dividend, huge
  // divisor). This is exactly where variant B and variant D diverge: B's divideInteger cpu is
  // `const_above_diagonal` (a constant below the diagonal), D's is `above_and_below_diagonal` (a
  // linear term) — so the SAME script costs cpu=165948 under variant B (pv9/10) but cpu=309419
  // under variant D (pv11). The per-block protocol version (FIX 2) is what selects between them.
  private static final String HUGE_DIVISOR =
      "987654321098765432109876543210987654321098765432109876543210"
          + "987654321098765432109876543210987654321098765432109876543210";
  private static final String V2_DIV_SPEND =
      "(program 1.0.0"
          + " (lam d (lam r (lam c [ [ (builtin divideInteger) (con integer 3) ] (con integer "
          + HUGE_DIVISOR
          + ") ]))))";

  // The byte-exact bare-division cost under each deployed variant (the B↔D split). divideInteger
  // 3 <huge> is below the diagonal, where B (const_above_diagonal) and D (above_and_below_diagonal)
  // diverge: cpu 165948 (B) vs 309419 (D); memory is identical across both.
  private static final long V2_DIV_CPU_VARIANT_B = 165_948L; // pv9/10
  private static final long V2_DIV_CPU_VARIANT_D = 309_419L; // pv11

  // The byte-exact phase-2 budget the V2 SPEND validator uses once the script is APPLIED to its 3
  // ScriptContext args (datum, redeemer, context) — the bare-division cost plus the fixed
  // application overhead. Pinned from the production Phase2Validator.evaluateScripts path.
  private static final long V2_DIV_CPU_PV9_APPLIED = 309_948L; // variant B + apply overhead
  private static final long V2_DIV_CPU_PV11_APPLIED = 453_419L; // variant D + apply overhead
  private static final long V2_DIV_MEM_APPLIED = 1_501L; // identical across B↔D

  /** Flat-encode the textual UPLC to the on-chain wire form the soak's decode path consumes. */
  private static WitnessSet.PlutusScript v2DivideValidator() {
    byte[] flat = UplcFlatEncoder.encode(UplcParser.parse(V2_DIV_SPEND));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V2,
        new com.zw3rk.bean.cbor.CborWriter().writeBytes(flat).toByteArray());
  }

  // ── FIX 1: the deployed V1/V2 vectors are seeded (not ConwayProtocolParams' empty cost_models) ──────

  @Test
  void baseSeedsTheSnapshotDeployedV1V2AlongsidePerEpochV3() {
    // A synthetic Conway snapshot pparams carrying the real upstream deployed V1/V2/V3 cost vectors
    // (variant B/D coefficients; the same canonical model the byte-exact G4 unit test pins). FIX 1
    // must merge its V1/V2 into the base, while V3 stays the per-epoch conway-genesis seed.
    long[] deployedV1 =
        CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V1, CostModelTemplate.VARIANT_D);
    long[] deployedV2 =
        CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_B);
    long[] snapshotV3 = flatV3(999_999); // a DISTINCT V3 marker — must NOT win over conway-genesis
    byte[] snapshotPParams = snapshotPParamsWith(deployedV1, deployedV2, snapshotV3);

    long[] genesisV3 = flatV3(100_788);
    String conwayGenesis = "{ \"plutusV3CostModel\": [" + csv(genesisV3) + "] }";

    // With the snapshot: V1/V2 come from the snapshot's deployed vectors; V3 from conway-genesis.
    byte[] base = Phase2CostModelTracker.baseWithV3CostModel(conwayGenesis, snapshotPParams);
    CostModels seeded = SnapshotLoader.protocolParamsFromArray(base).costModels();

    assertArrayEquals(
        deployedV1,
        seeded.forLanguage(CostModels.PLUTUS_V1).orElseThrow(),
        "FIX 1: the base carries the snapshot's deployed PlutusV1 cost model");
    assertArrayEquals(
        deployedV2,
        seeded.forLanguage(CostModels.PLUTUS_V2).orElseThrow(),
        "FIX 1: the base carries the snapshot's deployed PlutusV2 cost model");
    assertArrayEquals(
        genesisV3,
        seeded.forLanguage(CostModels.PLUTUS_V3).orElseThrow(),
        "V3 stays the per-epoch conway-genesis seed (NOT the static snapshot value) — the gov fold"
            + " evolves it across epochs");

    // The minus case (the pre-FIX-1 bug): with NO snapshot, V1/V2 are ABSENT from the base, so
    // costModelFor(V1/V2) would fall back to ConwayProtocolParams → the over-strict variant-E default.
    byte[] noSnapshot = Phase2CostModelTracker.baseWithV3CostModel(conwayGenesis, null);
    CostModels v3Only = SnapshotLoader.protocolParamsFromArray(noSnapshot).costModels();
    assertTrue(
        v3Only.forLanguage(CostModels.PLUTUS_V1).isEmpty(),
        "without a snapshot, PlutusV1 is absent (the ConwayProtocolParams fallback — the pre-fix path)");
    assertTrue(
        v3Only.forLanguage(CostModels.PLUTUS_V2).isEmpty(),
        "without a snapshot, PlutusV2 is absent (the ConwayProtocolParams fallback — the pre-fix path)");
    // And ConwayProtocolParams itself genuinely has no V1/V2 (the empty cost_models the fallback uses).
    assertTrue(
        SnapshotLoader.protocolParamsFromArray(ConwayProtocolParams.pparams())
            .costModels()
            .forLanguage(CostModels.PLUTUS_V2)
            .isEmpty(),
        "ConwayProtocolParams carries an empty cost_models map (so V1/V2 fall to the variant-E default)");
  }

  // ── FIX 2: a V2 division script is byte-exact under the per-block PV variant (B at pv9/10) ─────

  @Test
  void v2DivisionScriptByteExactUnderTheProtocolVersionVariant() {
    // The production phase-2 entry point (public): evaluate the V2 below-diagonal division script
    // through Phase2Validator.evaluateScripts at an explicit protocol major — the seam FIX 2 wires
    // the per-block header PV into. The deployed V2 coefficients are seeded (FIX 1) into the model.
    long[] deployedV2 =
        CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_B);
    ProtocolParams model = paramsWithV2(deployedV2);

    com.zw3rk.bean.plutus.uplc.ExBudget atPv9 = phase2Budget(model, /* pv */ 9);
    com.zw3rk.bean.plutus.uplc.ExBudget atPv11 = phase2Budget(model, /* pv */ 11);

    // pv9/10 ⇒ variant B vs pv11 ⇒ variant D: the per-block PV selects the cost-model variant,
    // byte-exactly — so the two budgets differ by EXACTLY the B↔D below-diagonal division delta
    // (309419 − 165948 = 143471 cpu), with identical memory + everything else (the application
    // overhead of the 3-arg ScriptContext apply is the same under both).
    assertEquals(V2_DIV_CPU_PV9_APPLIED, atPv9.cpu(), "FIX 2: pv9 ⇒ variant B byte-exact cpu");
    assertEquals(V2_DIV_CPU_PV11_APPLIED, atPv11.cpu(), "pv11 ⇒ variant D byte-exact cpu");
    assertEquals(atPv9.memory(), atPv11.memory(), "memory is identical across the B↔D division");
    assertEquals(
        V2_DIV_CPU_VARIANT_D - V2_DIV_CPU_VARIANT_B,
        atPv11.cpu() - atPv9.cpu(),
        "the per-block PV is exactly what moves the cost by the B↔D division delta (143471 cpu)");
  }

  @Test
  void soakThreadsThePerBlockPvSoTheWrongPvSafeDirects() {
    // The soak path itself (FIX 2 threading): the SAME deployed V2 model, the SAME script — but a
    // declared budget that fits variant B and NOT variant D (between the two applied costs). At the
    // block's true PV 9 (variant B) the script is VALID ⇒ matches is_valid=true; at the PV-11
    // default (variant D, what the soak folded onto before FIX 2) it budget-exhausts ⇒ bean INVALID
    // where the chain accepted: a SAFE-DIRECTION divergence — exactly the residual FIX 2 removes.
    long declaredCpu = V2_DIV_CPU_PV9_APPLIED; // fits variant B exactly, not variant D
    long declaredMem = V2_DIV_MEM_APPLIED;

    // pv9 ⇒ variant B ⇒ within budget ⇒ MATCH.
    Phase2GenesisSoak atPv9 = soakWithDeployedV2(CostModelTemplate.VARIANT_B);
    WitnessSet.PlutusScript validator = v2DivideValidator();
    long slot = PREVIEW.firstSlotOf(3) + 10;
    seedScriptInput(atPv9, new byte[] {1}, validator);
    atPv9.checkConwayBlockAtSlot(
        scriptBlock(new byte[] {1, 2}, validator, declaredCpu, declaredMem), slot, /* pv */ 9);
    assertEquals(
        1, atPv9.matched(), "FIX 2: at the block's true pv9 (variant B) the script is VALID");
    assertEquals(0, atPv9.safeDirection(), "no divergence at the correct PV");
    assertEquals(0, atPv9.dangerous(), "no dangerous divergence");

    // pv11 (the pre-FIX-2 default) ⇒ variant D ⇒ exceeds the variant-B-sized budget ⇒ exhausted.
    Phase2GenesisSoak atPv11 = soakWithDeployedV2(CostModelTemplate.VARIANT_D);
    seedScriptInput(atPv11, new byte[] {1}, validator);
    atPv11.checkConwayBlockAtSlot(
        scriptBlock(new byte[] {1, 2}, validator, declaredCpu, declaredMem), slot, /* pv */ 11);
    assertEquals(
        1,
        atPv11.safeDirection(),
        "at the wrong PV (11 → variant D) the division over-budgets ⇒ safe-direction (the"
            + " residual)");
    assertEquals(0, atPv11.matched(), "verdicts disagree at the wrong PV variant");
    assertEquals(0, atPv11.dangerous(), "still 0 dangerous — the safety property holds throughout");
  }

  /**
   * The phase-2 budget the V2 division script uses at {@code pv}, with a huge ceiling so it never
   * exhausts.
   */
  private static com.zw3rk.bean.plutus.uplc.ExBudget phase2Budget(
      ProtocolParams model, int pv) {
    WitnessSet.PlutusScript validator = v2DivideValidator();
    Transaction.Input in = new Transaction.Input(Blake2b.hash256(new byte[] {1}), 0);
    byte[] scriptAddr = new byte[29];
    scriptAddr[0] = 0x50;
    System.arraycopy(validator.scriptHash(), 0, scriptAddr, 1, 28);
    java.util.Map<Transaction.Input, com.zw3rk.bean.ledger.conway.UtxoEntry> utxo =
        new java.util.HashMap<>();
    utxo.put(
        in,
        LedgerValidator.entryOf(
            new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000))));
    Transaction tx =
        new Transaction(
            Blake2b.hash256(new byte[] {2}),
            List.of(in),
            List.of(new Transaction.Output(new byte[29], Transaction.Value.ada(1_000_000))),
            0);
    WitnessSet ws = plutusWitnessSet(validator, 100_000_000_000L, 100_000_000_000L); // huge ceiling
    com.zw3rk.bean.ledger.conway.Phase2Validator.Result r =
        com.zw3rk.bean.ledger.conway.Phase2Validator.evaluateScripts(
            tx, ws, model, utxo, null, pv);
    assertTrue(
        r.valid(), "the division script evaluates VALID within the huge ceiling at pv=" + pv);
    return r.budgetUsed();
  }

  /** A soak wired with the deployed V2 model for {@code template} as its per-epoch source. */
  private static Phase2GenesisSoak soakWithDeployedV2(CostModelTemplate template) {
    ProtocolParams model =
        paramsWithV2(CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V2, template));
    return new Phase2GenesisSoak(model, null, slot -> model, null, 0);
  }

  // ── fixtures (mirrors Regression_from_genesis_phase2_per_epoch_cost_model /
  // Phase2GenesisSoakTest)

  private static long[] flatV3(long v) {
    long[] a = new long[233];
    Arrays.fill(a, v);
    return a;
  }

  /** A ProtocolParams carrying only a (possibly-absent) V2 cost model. */
  private static ProtocolParams paramsWithV2(long[] v2) {
    CostModels cm =
        v2 == null ? CostModels.EMPTY : new CostModels(java.util.Map.of(CostModels.PLUTUS_V2, v2));
    return new ProtocolParams(
        44,
        155_381,
        0,
        0,
        16_384,
        4_310,
        Ratio.ZERO,
        150,
        5_000,
        3,
        14_000_000,
        10_000_000_000L,
        100_000_000_000L,
        cm);
  }

  /** A synthetic Conway snapshot pparams array whose idx-15 carries the given V1/V2/V3 vectors. */
  private static byte[] snapshotPParamsWith(long[] v1, long[] v2, long[] v3) {
    CostModels cm =
        new CostModels(
            java.util.Map.of(
                CostModels.PLUTUS_V1, v1, CostModels.PLUTUS_V2, v2, CostModels.PLUTUS_V3, v3));
    byte[] ppUpdate =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(18)
            .writeEncoded(cm.encodeCbor())
            .toByteArray();
    return Enact.applyParameterChange(ConwayProtocolParams.pparams(), ppUpdate);
  }

  /**
   * A one-tx Conway block spending the seeded script-locked input (mirrors the per-epoch reg), the
   * SPEND redeemer declaring exactly {@code cpu}/{@code mem} exUnits — so a script costing ≤ that
   * is VALID, more is budget-exhausted.
   */
  private static ConwayBlockBody scriptBlock(
      byte[] seed, WitnessSet.PlutusScript validator, long cpu, long mem) {
    Transaction.Input in = new Transaction.Input(Blake2b.hash256(new byte[] {seed[0]}), 0);
    Transaction tx =
        new Transaction(
            Blake2b.hash256(new byte[] {seed[1]}),
            List.of(in),
            List.of(new Transaction.Output(new byte[29], Transaction.Value.ada(1_000_000))),
            0);
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx,
                new byte[10],
                plutusWitnessSet(validator, cpu, mem),
                new byte[10],
                null,
                true)));
  }

  /**
   * A witness set carrying the V2 validator + one SPEND redeemer declaring {@code cpu}/{@code mem}.
   */
  private static WitnessSet plutusWitnessSet(
      WitnessSet.PlutusScript validator, long cpu, long mem) {
    WitnessSet.Redeemer redeemer =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.SPEND,
            0,
            new byte[] {0x00}, // the spending datum (V2 spend = 3 args)
            new byte[] {0x00},
            mem, // declared exUnitsMem
            cpu); // declared exUnitsSteps (cpu)
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(validator), // plutusV2
        List.of(),
        List.of(),
        List.of(redeemer));
  }

  /**
   * Seed the soak's carried UTxO with the script-locked 2-ada input the {@link #scriptBlock}
   * spends.
   */
  private static void seedScriptInput(
      Phase2GenesisSoak soak, byte[] seed, WitnessSet.PlutusScript validator) {
    byte[] scriptAddr = new byte[29];
    scriptAddr[0] = 0x50; // enterprise, script-payment, testnet → payment credential = script hash
    System.arraycopy(validator.scriptHash(), 0, scriptAddr, 1, 28);
    soak.seed(
        new Transaction.Input(Blake2b.hash256(new byte[] {seed[0]}), 0),
        LedgerValidator.entryOf(
            new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000))));
  }

  /**
   * Render a {@code long[]} as a comma-separated body (no brackets) for the conway-genesis JSON.
   */
  private static String csv(long[] v) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < v.length; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(v[i]);
    }
    return sb.toString();
  }
}
