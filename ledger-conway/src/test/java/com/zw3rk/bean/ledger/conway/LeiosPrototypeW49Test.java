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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * {@code rc-2026w49}: both W42 and W49 carry 24 top-level keys — the ref-inputs cost-basis key
 * tells them apart ({@code refInputsCostPerMultiAssetPolicy} vs {@code
 * refInputsCostPerMultiAssetByte}, cardano-ledger #6263). The count alone still answers W42, so
 * count-only callers (banners, old tests) keep working.
 */
final class LeiosPrototypeW49Test {

  private static final Set<String> W42_KEYS =
      Set.of(
          "leiosAnnouncementPeriodLength",
          "leiosCommitteeSize",
          "leiosDiffusionPeriodLength",
          "leiosQuorumStakeThreshold",
          "leiosVotePeriodLength",
          "maxEndorserBlockExecutionUnits",
          "maxEndorserBlockReferencesSize",
          "maxEndorserBlockTxsSize",
          "maxPledgeLeverage",
          "maxRefScriptSizePerBlock",
          "maxRefScriptSizePerEndorserBlock",
          "maxRefScriptSizePerTx",
          "minPoolMargin",
          "perasBootstrapRound",
          "perasCertBoost",
          "perasHealingFactor",
          "perasMinCandidateBlockAge",
          "perasQuorumThresholdSafetyMargin",
          "perasTargetCommitteeSize",
          "plutusV4CostModel",
          "refInputsCostPerDatumByte",
          "refInputsCostPerMultiAssetPolicy",
          "refScriptCostMultiplier",
          "refScriptCostStride");

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  /** (+) A 24-key document with the per-multi-asset-byte key is W49. */
  @Test
  void documentWithByteBasisIsW49() {
    Set<String> keys = new HashSet<>(W42_KEYS);
    keys.remove("refInputsCostPerMultiAssetPolicy");
    keys.add("refInputsCostPerMultiAssetByte");
    assertEquals(24, keys.size());
    assertEquals(LeiosPrototype.W49, LeiosPrototype.forDijkstraDocument(keys));
  }

  /** (+) A 24-key document with the per-policy key is W42. */
  @Test
  void documentWithPolicyBasisIsW42() {
    assertEquals(LeiosPrototype.W42, LeiosPrototype.forDijkstraDocument(W42_KEYS));
  }

  /** (−) Both, neither, or a partial group is refused — never guessed. */
  @Test
  void ambiguousOrPartialDocumentIsRefused() {
    Set<String> both = new HashSet<>(W42_KEYS);
    both.add("refInputsCostPerMultiAssetByte");
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraDocument(both));
    Set<String> neither = new HashSet<>(W42_KEYS);
    neither.remove("refInputsCostPerMultiAssetPolicy");
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraDocument(neither));
    Set<String> partial = new HashSet<>(neither);
    partial.add("refInputsCostPerMultiAssetByte");
    partial.remove("plutusV4CostModel");
    assertEquals(23, partial.size());
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraDocument(partial));
    assertThrows(
        IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraDocument(Set.of()));
  }

  /** (+) The count alone still answers W42, as before. */
  @Test
  void countAloneStillAnswersW42() {
    assertEquals(LeiosPrototype.W42, LeiosPrototype.forDijkstraKeyCount(24));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraKeyCount(16));
  }

  /** (+) w49 and its aliases assert W49; the retired names still throw. */
  @Test
  void w49OverrideAssertsW49() {
    assertEquals(Optional.of(LeiosPrototype.W49), LeiosPrototype.resolveOverride("w49"));
    assertEquals(Optional.of(LeiosPrototype.W49), LeiosPrototype.resolveOverride("2026w49"));
    assertEquals(Optional.of(LeiosPrototype.W49), LeiosPrototype.resolveOverride("rc-2026w49"));
    assertEquals(Optional.empty(), LeiosPrototype.resolveOverride(null));
    assertEquals(Optional.empty(), LeiosPrototype.resolveOverride("  "));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("w35"));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("w50"));
  }

  /** (+) W49 arms, contradicts W42, and orders above it. */
  @Test
  void w49ArmsAndOrdersAboveW42() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    assertEquals(LeiosPrototype.W49, LeiosPrototype.active());
    assertTrue(LeiosPrototype.W49.atLeast(LeiosPrototype.W42));
    assertTrue(LeiosPrototype.active().atLeast(LeiosPrototype.W49));
    assertThrows(IllegalStateException.class, () -> LeiosPrototype.arm(LeiosPrototype.W42));
  }
}
