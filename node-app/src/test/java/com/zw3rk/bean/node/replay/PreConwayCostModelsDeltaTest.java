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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.CostModels;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The {@code cost_models} (key 18) extraction from a pre-Conway {@code protocol_param_update} — the
 * narrow gap in the from-genesis PPU fold (the chain-derived cost-model source, ADR-0027 G2.5/G4
 * principled replacement for the vendored koios table).
 *
 * <p>Grounding (upstream IntersectMBO/cardano-ledger CDDL, {@code eras/{alonzo,babbage}}): the
 * Alonzo/Babbage {@code protocol_param_update} carries {@code ? 18 : cost_models} (the {@code
 * costmdls} field, the cost models for the script languages). The {@code cost_models} CBOR is a map
 * {@code { language_id => [int64...] }} — Alonzo {@code {* language => cost_model}} with {@code
 * language = 0} (PlutusV1, {@code [166*166 int64]}); Babbage {@code {? 0 : [166], ? 1 : [175]}} (V1
 * + V2). This is byte-identically the shape {@link CostModels#decode} already reads, so the
 * extraction reuses it — exactly as {@link Phase2CostModelTracker} folds the Conway gov {@code
 * ParameterChange}.
 */
final class PreConwayCostModelsDeltaTest {

  /** A V1 cost vector with every parameter set to {@code v} (a marker; 166 params per Alonzo). */
  private static long[] flatV1(long v) {
    long[] a = new long[166];
    java.util.Arrays.fill(a, v);
    return a;
  }

  /** A V2 cost vector with every parameter set to {@code v} (175 params per Babbage). */
  private static long[] flatV2(long v) {
    long[] a = new long[175];
    java.util.Arrays.fill(a, v);
    return a;
  }

  /** Encode a {@code protocol_param_update} map carrying ONLY {@code 18 : cost_models}. */
  private static byte[] ppUpdateWithCostModels(CostModels cm) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(18)
        .writeEncoded(Phase2CostModelTracker.encodeCostModels(cm))
        .toByteArray();
  }

  @Test
  void extractsTheBabbageV1V2CostModelsFromKey18() {
    // A Babbage ppupdate proposing both V1 and V2 cost models (the e13 Babbage hard-fork shape).
    CostModels proposed =
        new CostModels(
            Map.of(CostModels.PLUTUS_V1, flatV1(205665), CostModels.PLUTUS_V2, flatV2(100788)));
    byte[] ppu = ppUpdateWithCostModels(proposed);

    Optional<CostModels> got = PreConwayPParamUpdate.costModelsDelta(ppu);
    assertTrue(got.isPresent(), "key 18 (cost_models) is extracted from the ppupdate");
    assertArrayEquals(
        flatV1(205665),
        got.get().forLanguage(CostModels.PLUTUS_V1).orElseThrow(),
        "the V1 cost vector is decoded byte-exact from key 18");
    assertArrayEquals(
        flatV2(100788),
        got.get().forLanguage(CostModels.PLUTUS_V2).orElseThrow(),
        "the V2 cost vector is decoded byte-exact from key 18");
  }

  @Test
  void extractsTheAlonzoV1OnlyCostModel() {
    // Alonzo's cost_models = {* language => cost_model} with language = 0 (PlutusV1 only).
    CostModels proposed = new CostModels(Map.of(CostModels.PLUTUS_V1, flatV1(197209)));
    Optional<CostModels> got =
        PreConwayPParamUpdate.costModelsDelta(ppUpdateWithCostModels(proposed));
    assertTrue(got.isPresent());
    assertArrayEquals(flatV1(197209), got.get().forLanguage(CostModels.PLUTUS_V1).orElseThrow());
    assertTrue(
        got.get().forLanguage(CostModels.PLUTUS_V2).isEmpty(),
        "Alonzo carries no PlutusV2 cost model (V2 activates in Babbage)");
  }

  @Test
  void emptyWhenTheUpdateHasNoCostModelsKey() {
    // A scalar-only ppupdate (e.g. {0: 50, 3: 16000}) — no key 18 ⇒ no cost-model delta.
    byte[] scalarOnly =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeUInt(50)
            .writeUInt(3)
            .writeUInt(16000)
            .toByteArray();
    assertFalse(
        PreConwayPParamUpdate.costModelsDelta(scalarOnly).isPresent(),
        "a scalar-only update carries no cost_models");
  }

  @Test
  void skipsScalarKeysBeforeAndAfterKey18() {
    // A realistic mixed update: {0: minFeeA, 18: cost_models, 24: maxCollateralInputs} — the decode
    // must skip the scalars on either side and isolate just the cost_models entry.
    CostModels cm = new CostModels(Map.of(CostModels.PLUTUS_V2, flatV2(42)));
    byte[] ppu =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeUInt(44)
            .writeUInt(18)
            .writeEncoded(Phase2CostModelTracker.encodeCostModels(cm))
            .writeUInt(24)
            .writeUInt(3)
            .toByteArray();
    Optional<CostModels> got = PreConwayPParamUpdate.costModelsDelta(ppu);
    assertTrue(got.isPresent(), "cost_models isolated from among scalar keys");
    assertArrayEquals(flatV2(42), got.get().forLanguage(CostModels.PLUTUS_V2).orElseThrow());
  }
}
