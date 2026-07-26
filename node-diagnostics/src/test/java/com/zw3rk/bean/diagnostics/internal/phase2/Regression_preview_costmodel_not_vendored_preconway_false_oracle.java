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
package com.zw3rk.bean.diagnostics.internal.phase2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import org.junit.jupiter.api.Test;

/**
 * Regression (RCA 2026-06-27): the from-genesis phase-2 replay is a TRUE oracle for ALL eras only
 * on a network with a <b>vendored exact per-epoch cost-model table</b>. A Preview from-genesis soak
 * reported a Babbage V2 SPEND "safe-direction" divergence (bean INVALID / chain valid) — tx {@code
 * 1689b017…} in epoch 10, a CPU over-count of ~11k. That was <b>not</b> a bean bug: at the time
 * Preview had no vendored table, so the soak fell back to the gov-derived {@code
 * Phase2CostModelTracker}, which folds Conway {@code ParameterChange} actions but CANNOT
 * reconstruct PRE-CONWAY (Alonzo/Babbage) cost-model history — those updates predate on-chain
 * governance. So the pre-Conway cost model used was wrong and the edge-of-budget script crossed the
 * limit: a cost-model-table artifact, identical in spirit to the original HE-C5 "from-genesis is a
 * false oracle" lesson, here on the network axis.
 *
 * <p><b>Fixed (2026-06-27): Preview is now vendored.</b> {@code preview-epoch-cost-models.json} was
 * captured from koios {@code epoch_params} across the full Preview history (e0-1341) — 7
 * cost_models change-point segments — and wired into {@code EpochCostModelTable#resourceFor},
 * exactly as preprod was. So this test's central assertion legitimately FLIPPED: {@link
 * EpochCostModelTable#isVendored}{@code ("preview")} is now {@code true} (it was {@code false}
 * before the vendoring; the divergence-as-artifact rationale above is the <em>reason</em> it had to
 * change). mainnet remains un-vendored, so the oracle-grade set stays explicit and a future mainnet
 * soak cannot silently mistake a pre-Conway fallback divergence for a bug. The live follower is
 * unaffected — it validates Conway only and uses the chain's deployed cost models (correct by
 * construction).
 *
 * <p>This now also pins the vendored Preview table itself: it parses, has the expected 7 segments,
 * and the Babbage segment that covers epoch 10 carries the exact koios V2 cost model — so the tx
 * {@code 1689b017…} that originally over-counted is now costed against the ground-truth
 * coefficients.
 */
final class Regression_preview_costmodel_not_vendored_preconway_false_oracle {

  @Test
  void vendoredNetworksAreFullHistoryOracleGrade() {
    // preprod IS vendored ⇒ from-genesis is a true oracle for all eras (the original soak network).
    assertTrue(
        EpochCostModelTable.isVendored("preprod"),
        "preprod has a vendored exact per-epoch cost-model table");
    // preview IS NOW vendored (2026-06-27): this assertion FLIPPED from assertFalse. Before the
    // vendoring, a pre-Conway Preview divergence was a fallback artifact (not a bug); now the exact
    // koios per-epoch table is present, so the pre-Conway phase-2 replay is oracle-grade too.
    assertTrue(
        EpochCostModelTable.isVendored("preview"),
        "preview now has a vendored exact per-epoch cost-model table (was a false oracle before)");
    // mainnet still needs a vendored table before its pre-Conway replay is oracle-grade.
    assertFalse(EpochCostModelTable.isVendored("mainnet"), "mainnet not yet vendored");
  }

  @Test
  void nullNetworkIsNotVendored() {
    assertFalse(
        EpochCostModelTable.isVendored(null),
        "a null network has no vendored table (the genesis-files/snapshot fallback is used)");
  }

  @Test
  void forNetworkAgreesWithIsVendored() {
    // The cheap predicate must agree with the actual loader: vendored ⇒ a table loads; else null.
    assertTrue(
        EpochCostModelTable.isVendored("preprod")
            == (EpochCostModelTable.forNetwork("preprod") != null),
        "isVendored(preprod) matches whether forNetwork actually returns a table");
    assertTrue(
        EpochCostModelTable.isVendored("preview")
            == (EpochCostModelTable.forNetwork("preview") != null),
        "isVendored(preview) matches whether forNetwork actually returns a table");
  }

  @Test
  void previewTableParsesWithSevenChangePoints() {
    EpochCostModelTable table = EpochCostModelTable.forNetwork("preview");
    assertNotNull(table, "preview table loads from the classpath");
    // koios sweep e0-1341 found 7 cost_models change-points: Alonzo e0; Babbage e9/e22/e107;
    // Conway e646/e736/e1270 — see the vendored file's provenance.notes.
    assertEquals(7, table.segmentCount(), "preview has 7 cost_models change-point segments");
    assertEquals(0, table.firstEpoch(), "preview cost models start at genesis epoch 0 (Alonzo)");
    assertEquals(
        1341, table.lastEpoch(), "preview table captured through epoch 1341 (the koios tip)");
  }

  @Test
  void previewBabbageEpoch10CarriesExactKoiosV2CostModel() {
    // The original divergence: tx 1689b017… is in Preview epoch 10 (abs_slot 884789), which the
    // EpochSchedule maps to the Babbage e9-21 segment. Pin that segment's V2 cost model to the
    // exact
    // koios epoch_params values so a future drift (or a wrong segment) is caught here, not as a
    // soak
    // divergence. Coefficients verified byte-identical to
    // https://preview.koios.rest/api/v1/epoch_params?_epoch_no=10 .cost_models.PlutusV2 (175
    // entries).
    long divergentTxSlot = 884789L; // koios tx_info for 1689b017… abs_slot
    long epoch = EpochSchedule.forNetwork("preview").epochOf(divergentTxSlot);
    assertEquals(10, epoch, "the divergent tx falls in epoch 10 (the Babbage e9-21 segment)");

    EpochCostModelTable table = EpochCostModelTable.forNetwork("preview");
    ProtocolParams params = table.forSlot(divergentTxSlot);
    assertNotNull(params, "a ProtocolParams is resolved for the divergent tx's slot");
    CostModels cm = params.costModels();
    assertNotNull(cm, "the resolved params carry cost models");
    long[] v2 =
        cm.forLanguage(CostModels.PLUTUS_V2)
            .orElseThrow(
                () ->
                    new AssertionError(
                        "the Babbage epoch-10 segment carries a PlutusV2 cost model"));
    assertEquals(175, v2.length, "Babbage PlutusV2 has 175 coefficients");
    // Pinned koios ground-truth coefficients (cheaper than embedding all 175): the leading two and
    // the trailing one — the entries that bracket the vector and would shift on any wrong segment.
    assertEquals(205665L, v2[0], "Babbage V2[0] matches koios epoch 10");
    assertEquals(812L, v2[1], "Babbage V2[1] matches koios epoch 10");
    assertEquals(20000000000L, v2[174], "Babbage V2[last] matches koios epoch 10");
  }
}
