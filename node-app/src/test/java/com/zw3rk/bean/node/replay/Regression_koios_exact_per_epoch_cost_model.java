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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.phase2.EpochCostModelTable;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for the from-genesis phase-2 soak's <b>EXACT</b> per-epoch cost-model source (ADR-0027
 * G2.5/G4): the soak feeds each block the precise on-chain {@code cost_models} for that block's
 * epoch, captured from koios {@code epoch_params} (ground truth), instead of the gov-derived
 * <em>approximation</em>. The approximation left a systematic safe-direction residual (V2/V1/V3,
 * all the safe direction, mem exact, a tiny cpu over-charge) because it could not reconstruct the
 * hard-fork-introduced coefficient changes; the exact table removes it.
 *
 * <p>The two halves of the property:
 *
 * <ol>
 *   <li><b>The loaded per-epoch cost_models match koios.</b> {@link EpochCostModelTable} loaded
 *       from the vendored {@code preprod-epoch-cost-models.json} selects, for a sample pv9 epoch
 *       and a sample pv10 epoch, exactly the V1/V2/V3 vectors koios reports — verified against the
 *       <em>full</em> on-chain PlutusV2 vector transcribed verbatim from koios for the pv9 segment,
 *       plus the lengths + sentinel coefficients that distinguish the change points (preprod e180:
 *       V3 251→297; e289: V1/V2/V3 grow ahead of the pv11 hard fork).
 *   <li><b>A V2 division script is byte-exact at that epoch.</b> A PlutusV2 {@code divideInteger}
 *       validator evaluated through the production {@link Phase2Validator} against the table's
 *       per-epoch V2 model costs <em>byte-exactly</em> the same budget (cpu + mem) as the same
 *       script folded directly onto the koios V2 flat at the deployed variant (B for pv9/pv10) — so
 *       the table genuinely feeds the production phase-2 path the real on-chain model.
 * </ol>
 */
final class Regression_koios_exact_per_epoch_cost_model {

  private static final EpochSchedule PREPROD = EpochSchedule.forNetwork("preprod");

  // ── koios ground truth (preprod, captured 2026-06-25; see preprod-epoch-cost-models.json) ──────
  //
  // The FULL on-chain PlutusV2 cost vector for the pv9 cost-model segment (epochs 163-179),
  // transcribed verbatim from koios epoch_params?_epoch_no=170. 175 coefficients. The pv10-early
  // segment (180-288) carries an IDENTICAL V1/V2 (only V3 grows 251→297), so this V2 vector is also
  // the model at e200.
  private static final long[] KOIOS_V2_PV9_SEGMENT = {
    100788, 420, 1, 1, 1000, 173, 0, 1, 1000, 59957, 4, 1, 11183, 32, 201305, 8356, 4, 16000, 100,
    16000, 100, 16000, 100, 16000, 100, 16000, 100, 16000, 100, 100, 100, 16000, 100, 94375, 32,
    132994, 32, 61462, 4, 72010, 178, 0, 1, 22151, 32, 91189, 769, 4, 2, 85848, 228465, 122, 0, 1,
    1, 1000, 42921, 4, 2, 24548, 29498, 38, 1, 898148, 27279, 1, 51775, 558, 1, 39184, 1000, 60594,
    1, 141895, 32, 83150, 32, 15299, 32, 76049, 1, 13169, 4, 22100, 10, 28999, 74, 1, 28999, 74, 1,
    43285, 552, 1, 44749, 541, 1, 33852, 32, 68246, 32, 72362, 32, 7243, 32, 7391, 32, 11546, 32,
    85848, 228465, 122, 0, 1, 1, 90434, 519, 0, 1, 74433, 32, 85848, 228465, 122, 0, 1, 1, 85848,
    228465, 122, 0, 1, 1, 955506, 213312, 0, 2, 270652, 22588, 4, 1457325, 64566, 4, 20467, 1, 4, 0,
    141992, 32, 100788, 420, 1, 1, 81663, 32, 59498, 32, 20142, 32, 24588, 32, 20744, 32, 25933, 32,
    24623, 32, 43053543, 10, 53384111, 14333, 10, 43574283, 26308, 10
  };

  // The expected per-segment lengths + sentinel coefficients (koios ground truth). The pv10-late
  // segment (289-297) is the vanRossem coefficient set deployed under pv10 ahead of the pv11 HF.
  private static final int V1_LEN_PV9 = 166;
  private static final int V2_LEN_PV9 = 175;
  private static final int V3_LEN_PV9 = 251; // grows to 297 at e180 (still pv10), 350 at e289
  private static final int V3_LEN_PV10_EARLY = 297; // e180-288
  private static final int V1_LEN_LATE = 332; // e289+
  private static final int V2_LEN_LATE = 332;
  private static final int V3_LEN_LATE = 350;

  // Sample epochs in each segment + a slot inside each (PREPROD shelley-onward: firstSlotOf + 10).
  private static final long E170_PV9 = 170; // segment 163-179
  private static final long E200_PV10 = 200; // segment 180-288
  private static final long E289_PV10_LATE = 289; // segment 289-297

  @Test
  void loadedPerEpochCostModelsMatchKoios() {
    EpochCostModelTable table = EpochCostModelTable.forNetwork("preprod");
    assertNotNull(
        table, "the vendored preprod per-epoch cost-model table loads from the classpath");
    // ADR-0027 G3 extended the table to the pre-Conway phase-2 eras: 3 Alonzo/Babbage change points
    // (e7 Alonzo V1, e13 Babbage V1+V2, e51 pv8) prepended to the 3 Conway ones (e163/e180/e289).
    assertEquals(
        6,
        table.segmentCount(),
        "preprod has 6 cost_models change points (3 pre-Conway + 3 Conway)");
    assertEquals(
        7, table.firstEpoch(), "the table starts at the Alonzo hard fork (preprod e7 — PlutusV1)");
    assertTrue(table.lastEpoch() >= 297, "the table covers through the captured tip");

    // pv9 segment (e170): the table selects exactly the koios on-chain vectors.
    CostModels pv9 = costModelsAtEpoch(table, E170_PV9);
    assertArrayEquals(
        KOIOS_V2_PV9_SEGMENT,
        pv9.forLanguage(CostModels.PLUTUS_V2).orElseThrow(),
        "pv9 epoch: the loaded PlutusV2 cost model is byte-exact koios ground truth");
    assertEquals(
        V1_LEN_PV9,
        pv9.forLanguage(CostModels.PLUTUS_V1).orElseThrow().length,
        "pv9 epoch: PlutusV1 length matches koios");
    assertEquals(
        V3_LEN_PV9,
        pv9.forLanguage(CostModels.PLUTUS_V3).orElseThrow().length,
        "pv9 epoch: PlutusV3 length matches koios (251, before the e180 growth)");

    // pv10-early segment (e200): V1/V2 unchanged from pv9, V3 grown to 297 (the e180 change).
    CostModels pv10 = costModelsAtEpoch(table, E200_PV10);
    assertArrayEquals(
        KOIOS_V2_PV9_SEGMENT,
        pv10.forLanguage(CostModels.PLUTUS_V2).orElseThrow(),
        "pv10-early epoch: PlutusV2 is unchanged from pv9 (only V3 grew at e180)");
    assertEquals(
        V3_LEN_PV10_EARLY,
        pv10.forLanguage(CostModels.PLUTUS_V3).orElseThrow().length,
        "pv10-early epoch: PlutusV3 grew to 297 at e180 (the intra-pv10 governance update)");

    // pv10-late segment (e289): the vanRossem coefficient set (V1/V2/V3 all grow ahead of pv11).
    CostModels late = costModelsAtEpoch(table, E289_PV10_LATE);
    assertEquals(
        V1_LEN_LATE,
        late.forLanguage(CostModels.PLUTUS_V1).orElseThrow().length,
        "e289: PlutusV1 grew to 332 (the vanRossem builtins, deployed under pv10)");
    assertEquals(
        V2_LEN_LATE,
        late.forLanguage(CostModels.PLUTUS_V2).orElseThrow().length,
        "e289: PlutusV2 grew to 332");
    assertEquals(
        V3_LEN_LATE,
        late.forLanguage(CostModels.PLUTUS_V3).orElseThrow().length,
        "e289: PlutusV3 grew to 350");
    // The change is REAL — the pv10-late V2 differs from the pv9/pv10-early V2 (which the
    // gov-derivation could not reconstruct → the residual the exact table removes).
    assertTrue(
        V2_LEN_PV9 != V2_LEN_LATE,
        "the e289 cost_models genuinely differ from the earlier segments — the residual source");
  }

  @Test
  void preConwayAlonzoBabbageSegmentsMatchKoios() {
    // ADR-0027 G3: the table now resolves the pre-Conway phase-2 eras. The three prepended segments
    // (koios ground truth, captured 2026-06-26): Alonzo e7-12 carries ONLY PlutusV1 (no V2 yet);
    // Babbage e13-50 carries V1 (a DIFFERENT vector) + V2; Babbage pv8 e51-162 carries yet another
    // V1/V2. Verified by the sentinel head/tail coefficients + the V1/V2 lengths + V2 presence.
    EpochCostModelTable table = EpochCostModelTable.forNetwork("preprod");
    assertNotNull(table);

    // Alonzo (e7-12, pv5): PlutusV1 present (the Alonzo coefficients), PlutusV2 ABSENT.
    CostModels alonzo = costModelsAtEpoch(table, 10);
    long[] alonzoV1 = alonzo.forLanguage(CostModels.PLUTUS_V1).orElseThrow();
    assertEquals(166, alonzoV1.length, "Alonzo PlutusV1 length");
    assertEquals(197209, alonzoV1[0], "Alonzo V1 head coefficient (the Alonzo-era vector)");
    assertEquals(3345831, alonzoV1[alonzoV1.length - 3], "Alonzo V1 tail sentinel");
    assertTrue(
        alonzo.forLanguage(CostModels.PLUTUS_V2).isEmpty(),
        "Alonzo has no PlutusV2 (V2 activates in Babbage)");

    // Babbage pv7 (e13-50): V1 changes to the Babbage vector + V2 appears.
    CostModels babbage7 = costModelsAtEpoch(table, 30);
    long[] b7v1 = babbage7.forLanguage(CostModels.PLUTUS_V1).orElseThrow();
    long[] b7v2 = babbage7.forLanguage(CostModels.PLUTUS_V2).orElseThrow();
    assertEquals(166, b7v1.length, "Babbage pv7 PlutusV1 length");
    assertEquals(175, b7v2.length, "Babbage pv7 PlutusV2 length");
    assertEquals(
        205665, b7v1[0], "Babbage V1 head coefficient (the Babbage-era vector ≠ Alonzo's)");
    assertEquals(9462713, b7v1[b7v1.length - 3], "Babbage pv7 V1 tail sentinel");
    assertEquals(20000000000L, b7v2[b7v2.length - 1], "Babbage pv7 V2 tail sentinel");
    assertTrue(b7v1[0] != alonzoV1[0], "V1 genuinely changed at the Babbage hard fork");

    // Babbage pv8 (e51-162, 'Valentine'): V1 + V2 both change again.
    CostModels babbage8 = costModelsAtEpoch(table, 100);
    long[] b8v1 = babbage8.forLanguage(CostModels.PLUTUS_V1).orElseThrow();
    long[] b8v2 = babbage8.forLanguage(CostModels.PLUTUS_V2).orElseThrow();
    assertEquals(57996947, b8v1[b8v1.length - 3], "Babbage pv8 V1 tail sentinel (≠ pv7)");
    assertEquals(38887044, b8v2[b8v2.length - 3], "Babbage pv8 V2 tail sentinel (≠ pv7)");
    assertTrue(
        b8v1[b8v1.length - 3] != b7v1[b7v1.length - 3], "V1 changed again at the pv8 boundary");
  }

  @Test
  void enactedProtocolVersionCoversPreConwayBoundaries() {
    // ADR-0027 G3: the enacted-PV table refined from the lumped "≤162 = pv8" placeholder to the
    // real preprod pv2..pv11 boundaries (koios protocol_major per epoch). The pre-Chang PVs
    // (Alonzo pv5/6, Babbage pv7/8) are all < 9, so they select V1/V2 cost-model variant A.
    EnactedProtocolVersion pv = EnactedProtocolVersion.forNetwork("preprod");
    assertNotNull(pv, "preprod enacted-PV is vendored");
    assertEquals(2, pv.forEpoch(4), "Shelley pv2 from e4");
    assertEquals(3, pv.forEpoch(5), "Allegra pv3 from e5");
    assertEquals(4, pv.forEpoch(6), "Mary pv4 from e6");
    assertEquals(5, pv.forEpoch(7), "Alonzo pv5 from e7");
    assertEquals(5, pv.forEpoch(8), "Alonzo pv5 through e8");
    assertEquals(6, pv.forEpoch(9), "Alonzo pv6 from e9");
    assertEquals(6, pv.forEpoch(11), "Alonzo pv6 through e11");
    assertEquals(7, pv.forEpoch(12), "Babbage pv7 from e12");
    assertEquals(7, pv.forEpoch(50), "Babbage pv7 through e50");
    assertEquals(8, pv.forEpoch(51), "Babbage pv8 from e51");
    assertEquals(8, pv.forEpoch(162), "Babbage pv8 through e162");
    assertEquals(9, pv.forEpoch(163), "Conway pv9 from e163");
    assertEquals(10, pv.forEpoch(181), "intra-Conway pv10 from e181");
    assertEquals(11, pv.forEpoch(294), "vanRossem pv11 from e294");
    // All pre-Conway PVs select cost-model variant A (the pv < 9 arm).
    assertTrue(pv.forEpoch(7) < 9 && pv.forEpoch(100) < 9, "Alonzo/Babbage PVs are pre-Chang");
  }

  @Test
  void v2DivisionScriptByteExactUnderTheTablesPerEpochModel() {
    EpochCostModelTable table = EpochCostModelTable.forNetwork("preprod");
    assertNotNull(table);

    // The reference: the koios V2 flat folded DIRECTLY onto variant B (pv9/pv10) — the exact model
    // a V2 script at this epoch must be costed under. Evaluate a divideInteger validator against
    // the
    // table's per-epoch model and against this reference; the budgets must be byte-identical.
    long slotPv9 = PREPROD.firstSlotOf(E170_PV9) + 10;
    ProtocolParams tableModel = table.forSlot(slotPv9);

    // Sanity: the table's V2 at this slot IS the koios V2 vector (so the comparison is meaningful).
    assertArrayEquals(
        KOIOS_V2_PV9_SEGMENT,
        tableModel.costModels().forLanguage(CostModels.PLUTUS_V2).orElseThrow(),
        "the table's V2 model at the pv9 slot is the koios ground-truth vector");

    // pv9/pv10 ⇒ variant B (B↔D differ only on the legacy division builtins). Evaluate the V2
    // division script through the PRODUCTION Phase2Validator at pv9 against the table's model.
    ExBudget viaTable = phase2Budget(tableModel, /* pv */ 9);

    // (a) byte-exact vs a model built directly from the koios V2 flat (the table's overlay must
    // feed
    // exactly the on-chain coefficients — no fallback, no padding).
    ProtocolParams refModel = paramsWithV2(KOIOS_V2_PV9_SEGMENT);
    ExBudget viaReference = phase2Budget(refModel, /* pv */ 9);
    assertEquals(
        viaReference.cpu(),
        viaTable.cpu(),
        "byte-exact cpu: the table feeds the production path the real on-chain V2 coefficients");
    assertEquals(
        viaReference.memory(),
        viaTable.memory(),
        "byte-exact memory under the table's per-epoch V2 model");

    // (b) the absolute byte-exact budget the koios V2 model + variant-B division costs, pinned as a
    // regression guard (would change if the vendored coefficients or the variant selection
    // drifted).
    // 309948 cpu / 1501 mem is the bare below-diagonal divideInteger (variant B = 165948) plus the
    // fixed 3-arg ScriptContext-apply overhead — identical to the upstream-canonical variant-B
    // model
    // (Regression_v1v2_per_block_pv_costmodel), since the deployed on-chain V2 division
    // coefficients
    // ARE the upstream ones. NOT the variant-E maxBound-padded over-charge the pre-fix fallback
    // gave.
    assertEquals(309_948L, viaTable.cpu(), "koios V2 (variant B) division cpu, byte-exact");
    assertEquals(1_501L, viaTable.memory(), "koios V2 (variant B) division memory, byte-exact");
  }

  // ── helpers ────────────────────────────────────────────────────────────────

  /** The {@link CostModels} the table selects at the first slot of {@code epoch}. */
  private static CostModels costModelsAtEpoch(EpochCostModelTable table, long epoch) {
    return table.forEpoch(epoch).costModels();
  }

  // A V2 SPEND validator running a legacy integer-division builtin BELOW the diagonal (mirrors
  // Regression_v1v2_per_block_pv_costmodel) — the leaf where variant B and D diverge, and where the
  // V1/V2 cost-model residual lived.
  private static final String HUGE_DIVISOR =
      "987654321098765432109876543210987654321098765432109876543210"
          + "987654321098765432109876543210987654321098765432109876543210";
  private static final String V2_DIV_SPEND =
      "(program 1.0.0"
          + " (lam d (lam r (lam c [ [ (builtin divideInteger) (con integer 3) ] (con integer "
          + HUGE_DIVISOR
          + ") ]))))";

  private static WitnessSet.PlutusScript v2DivideValidator() {
    byte[] flat = UplcFlatEncoder.encode(UplcParser.parse(V2_DIV_SPEND));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V2,
        new com.zw3rk.bean.cbor.CborWriter().writeBytes(flat).toByteArray());
  }

  /** The phase-2 budget the V2 division SPEND script uses at {@code pv}, with a huge ceiling. */
  private static ExBudget phase2Budget(ProtocolParams model, int pv) {
    WitnessSet.PlutusScript validator = v2DivideValidator();
    Transaction.Input in = new Transaction.Input(Blake2b.hash256(new byte[] {1}), 0);
    byte[] scriptAddr = new byte[29];
    scriptAddr[0] = 0x50; // enterprise, script-payment, testnet → payment cred = script hash
    System.arraycopy(validator.scriptHash(), 0, scriptAddr, 1, 28);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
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
    WitnessSet ws = plutusWitnessSet(validator); // huge declared ceiling
    Phase2Validator.Result r = Phase2Validator.evaluateScripts(tx, ws, model, utxo, null, pv);
    assertTrue(
        r.valid(), "the division script evaluates VALID under the koios V2 model at pv=" + pv);
    return r.budgetUsed();
  }

  /** A witness set with the V2 validator + one SPEND redeemer declaring a huge exUnits ceiling. */
  private static WitnessSet plutusWitnessSet(WitnessSet.PlutusScript validator) {
    WitnessSet.Redeemer redeemer =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.SPEND,
            0,
            new byte[] {0x00},
            new byte[] {0x00},
            100_000_000_000L,
            100_000_000_000L);
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(validator), // plutusV2
        List.of(),
        List.of(),
        List.of(redeemer));
  }

  /** A ProtocolParams carrying only the given PlutusV2 cost model (the koios flat). */
  private static ProtocolParams paramsWithV2(long[] v2) {
    CostModels cm = new CostModels(Map.of(CostModels.PLUTUS_V2, v2));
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
}
