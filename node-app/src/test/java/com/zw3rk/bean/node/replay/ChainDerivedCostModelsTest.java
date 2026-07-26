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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.internal.phase2.AuthoritativeCostModels;
import com.zw3rk.bean.diagnostics.internal.phase2.EpochCostModelTable;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The chain-derived per-epoch cost-model source (ADR-0027 G2.5/G4) — the principled,
 * network-agnostic replacement for the vendored koios table ({@link EpochCostModelTable}). The cost
 * models are on the chain (genesis config + on-chain governance/PPUs); the soak replays the chain
 * from genesis, so it folds them rather than vendoring a per-network table.
 *
 * <p>This covers the parts testable without a real immutable (the from-genesis construction + the
 * cross-check vs the vendored table on the real chain are {@code PreprodChainDerivedCostModelsIT}):
 * the {@code cost_models}→{@link ProtocolParams} overlay the per-epoch selection feeds the
 * production phase-2 path. The V1 seed flattening from {@code alonzo-genesis.json} is covered
 * byte-exactly by {@link AlonzoGenesisCostModelsTest}; the pre-Conway PPU {@code cost_models} (key
 * 18) decode + the UPEC quorum by {@link PreConwayCostModelsDeltaTest} + {@link
 * PreConwayPParamUpdateTest}.
 */
final class ChainDerivedCostModelsTest {

  @Test
  void overlayFeedsTheProductionParamsTheExactCostModels() {
    // The per-epoch selection overlays a derived cost_models map onto the deployed-Conway base and
    // re-parses to ProtocolParams (the same overlay EpochCostModelTable uses) — so a V1+V2 model
    // the
    // fold derives reaches the production phase-2 path byte-exactly.
    long[] v1 = v1(205665);
    long[] v2 = v2(100788);
    ProtocolParams p =
        ChainDerivedCostModels.paramsForCostModels(
            Map.of(CostModels.PLUTUS_V1, v1, CostModels.PLUTUS_V2, v2));
    assertArrayEquals(
        v1,
        p.costModels().forLanguage(CostModels.PLUTUS_V1).orElseThrow(),
        "the overlaid V1 reaches ProtocolParams byte-exact");
    assertArrayEquals(
        v2,
        p.costModels().forLanguage(CostModels.PLUTUS_V2).orElseThrow(),
        "the overlaid V2 reaches ProtocolParams byte-exact");
    assertTrue(
        p.costModels().forLanguage(CostModels.PLUTUS_V3).isEmpty(), "no V3 in a pre-Conway model");
  }

  @Test
  void vanRossemV1V2OverlayFlowsTheAuthoritativeVectorsByteExact() {
    // The PV11 overlay path (forSlot, enacted PV ≥ vanRossem): the authoritative variant-D V1/V2
    // (332) flatten + a gov-tracked V3 reach ProtocolParams byte-exact through the SAME overlay
    // (paramsForCostModels) ChainDerivedCostModels.withVanRossemV1V2 uses. So at the vanRossem
    // boundary the chain-derived fold serves the byte-exact PV11 V1/V2 on any network — no koios
    // table. (The full enacted-PV gating over a real Conway tracker is exercised by the soak IT;
    // here we pin that the authoritative vectors compose into the production params unchanged.)
    long[] v3 = v3Marker(); // a stand-in gov-tracked V3 (its exact value is the tracker's concern)
    ProtocolParams p =
        ChainDerivedCostModels.paramsForCostModels(
            new java.util.LinkedHashMap<>(
                Map.of(
                    CostModels.PLUTUS_V1, AuthoritativeCostModels.VAN_ROSSEM_V1.clone(),
                    CostModels.PLUTUS_V2, AuthoritativeCostModels.VAN_ROSSEM_V2.clone(),
                    CostModels.PLUTUS_V3, v3)));
    assertArrayEquals(
        AuthoritativeCostModels.VAN_ROSSEM_V1,
        p.costModels().forLanguage(CostModels.PLUTUS_V1).orElseThrow(),
        "PV11 V1 (variant-D flatten, 332) reaches ProtocolParams byte-exact");
    assertArrayEquals(
        AuthoritativeCostModels.VAN_ROSSEM_V2,
        p.costModels().forLanguage(CostModels.PLUTUS_V2).orElseThrow(),
        "PV11 V2 (variant-D flatten, 332) reaches ProtocolParams byte-exact");
    assertArrayEquals(
        v3,
        p.costModels().forLanguage(CostModels.PLUTUS_V3).orElseThrow(),
        "the gov-tracked V3 is preserved alongside the overlaid vanRossem V1/V2");
  }

  // ── helpers ──────────────────────────────────────────────────────────────

  /**
   * A 350-length V3 sentinel (the gov tracker's concern; here just preserved across the overlay).
   */
  private static long[] v3Marker() {
    long[] a = new long[350];
    java.util.Arrays.fill(a, 7);
    return a;
  }

  private static long[] v1(long v) {
    long[] a = new long[166];
    Arrays.fill(a, v);
    return a;
  }

  private static long[] v2(long v) {
    long[] a = new long[175];
    Arrays.fill(a, v);
    return a;
  }
}
