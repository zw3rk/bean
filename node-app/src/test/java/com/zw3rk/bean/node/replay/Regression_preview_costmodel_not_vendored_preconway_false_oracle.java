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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Regression (RCA 2026-06-27): the from-genesis phase-2 replay is a TRUE oracle for ALL eras only
 * on a network with a <b>vendored exact per-epoch cost-model table</b>. A Preview from-genesis soak
 * reported a Babbage V2 SPEND "safe-direction" divergence (bean INVALID / chain valid) — a CPU
 * over-count of ~11k. That was <b>not</b> a bean bug: Preview has no vendored table, so the soak
 * fell back to the gov-derived {@code Phase2CostModelTracker}, which folds Conway {@code
 * ParameterChange} actions but CANNOT reconstruct PRE-CONWAY (Alonzo/Babbage) cost-model history —
 * those updates predate on-chain governance. So the pre-Conway cost model used was wrong and the
 * edge-of-budget script crossed the limit: a cost-model-table artifact, identical in spirit to the
 * original HE-C5 "from-genesis is a false oracle" lesson, here on the network axis.
 *
 * <p>This pins {@link EpochCostModelTable#isVendored} so the oracle-grade set of networks is
 * explicit (only those with a vendored table) and a future Preview/mainnet soak cannot silently
 * mistake a pre-Conway fallback divergence for a bug. The live follower is unaffected — it
 * validates Conway only and uses the chain's deployed cost models (correct by construction).
 *
 * <p>To make a Preview/mainnet from-genesis replay oracle-grade for all eras, vendor a koios
 * per-epoch {@code cost_models} table (as {@code preprod-epoch-cost-models.json} was) and add the
 * network to {@code EpochCostModelTable#resourceFor}.
 */
final class Regression_preview_costmodel_not_vendored_preconway_false_oracle {

  @Test
  void onlyVendoredNetworksAreFullHistoryOracleGrade() {
    // preprod IS vendored ⇒ from-genesis is a true oracle for all eras (the byte-exact soak
    // network).
    assertTrue(
        EpochCostModelTable.isVendored("preprod"),
        "preprod has a vendored exact per-epoch cost-model table");
    // preview is NOT vendored ⇒ pre-Conway phase-2 divergences are fallback artifacts, not bugs.
    assertFalse(
        EpochCostModelTable.isVendored("preview"),
        "preview has no vendored table — pre-Conway from-genesis phase-2 is a false oracle");
    // mainnet likewise needs a vendored table before its pre-Conway replay is oracle-grade.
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
    assertFalse(EpochCostModelTable.forNetwork("preview") != null, "preview loads no table");
  }
}
