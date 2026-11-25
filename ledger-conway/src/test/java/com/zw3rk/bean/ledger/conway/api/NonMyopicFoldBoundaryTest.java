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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.NonMyopicFold;
import com.zw3rk.bean.ledger.conway.NonMyopicLikelihoods;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * DEBUG-EPOCHSTATE live assembly: the reward-boundary hook ({@link
 * LedgerAccountingProvider#advanceNonMyopicFold}) folds the computed update's fresh likelihoods
 * and spendable pot into the NonMyopic histories. Positive: a seeded fold advances (histories +
 * pot). Negative: an unseeded fold is left alone — a boundary without the snapshot seed never
 * fabricates a history (tag 8 refuses there instead).
 */
final class NonMyopicFoldBoundaryTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] pool(int b) {
    byte[] id = new byte[28];
    java.util.Arrays.fill(id, (byte) b);
    return id;
  }

  /** A computed update: empty rewards, the fold inputs only. */
  private static RewardsCalculator.Result update(
      Map<String, List<Float>> fresh, long availableRewards) {
    return new RewardsCalculator.Result(
        Map.of(), 0L, 0L, 0L, Map.of(), List.of(), availableRewards, fresh);
  }

  @Test
  void seededFoldAdvancesAcrossABoundary() {
    byte[] a = pool(0xAA);
    List<Float> oldA = NonMyopicLikelihoods.makeLikelihood(2, 0.001, 0.05, 0.0, 432000L);
    NonMyopicFold fold = new NonMyopicFold();
    fold.seed(new NonMyopicLikelihoods.Decoded(Map.of(a, oldA), 111L));

    List<Float> freshA = NonMyopicLikelihoods.makeLikelihood(1, 0.0011, 0.05, 0.0, 432000L);
    Map<String, List<Float>> fresh = new LinkedHashMap<>();
    fresh.put(HEX.formatHex(a), freshA);
    LedgerAccountingProvider.advanceNonMyopicFold(fold, update(fresh, 222L));

    assertTrue(fold.seeded());
    assertEquals(222L, fold.rewardPot(), "the pot is the update's availableRewards");
    List<Float> got = null;
    for (Map.Entry<byte[], List<Float>> e : fold.histories().entrySet()) {
      if (java.util.Arrays.equals(e.getKey(), a)) {
        got = e.getValue();
      }
    }
    assertTrue(got != null, "pool A survives its own advance");
    // Independent fold step: 0.9 * old + fresh, min-shifted.
    List<Float> sum = new java.util.ArrayList<>(oldA.size());
    for (int i = 0; i < oldA.size(); i++) {
      sum.add(0.9f * oldA.get(i) + freshA.get(i));
    }
    float min = Float.MAX_VALUE;
    for (float v : sum) {
      min = Math.min(min, v);
    }
    for (int i = 0; i < sum.size(); i++) {
      assertEquals(sum.get(i) - min, got.get(i), 0.0f, "weight " + i);
    }
  }

  @Test
  void unseededFoldIsLeftAlone() {
    NonMyopicFold fold = new NonMyopicFold();
    byte[] a = pool(0xAA);
    Map<String, List<Float>> fresh =
        Map.of(HEX.formatHex(a), NonMyopicLikelihoods.zeroHistory());
    LedgerAccountingProvider.advanceNonMyopicFold(fold, update(fresh, 333L));
    assertFalse(fold.seeded(), "no fabricated history on a boundary without the seed");
  }

}
